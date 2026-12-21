package xyz.block.trailblaze.host.axe

import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.math.roundToInt
import xyz.block.trailblaze.util.Console
import xyz.block.trailblaze.util.IosHostSimctlUtils
import xyz.block.trailblaze.util.SimctlCommand

/**
 * Thin wrapper around the [AXe CLI](https://github.com/cameroncooke/AXe).
 *
 * Shells out to the `axe` binary and captures stdout/stderr. This is the POC path for
 * driving iOS Simulators directly through Apple's Accessibility APIs instead of going
 * through Maestro → XCUITest. Runs exactly the AXe version [AxePin] names, a separately installed
 * program, that version or newer: when the `axe` it finds is missing or older and `AXE_BIN` did not
 * choose it, [availability] installs the pinned one from AXe's own release, once per daemon.
 *
 * AXe is fire-and-forget — it dispatches HID events and returns immediately without
 * waiting for the UI to settle. [AxeDeviceManager] waits for the screen to settle after
 * every action by re-reading the tree, so nothing here adds a delay of its own.
 *
 * Each `axe` process that opens a render-server connection leaks it (see [screenshot]). `tap`,
 * `swipe` and `touch` each read the UI orientation through a connection of their own, so each call
 * leaks about three ports.
 */
object AxeCli {

  private const val AXE_BIN_DEFAULT = "/opt/homebrew/bin/axe"

  private val availabilityCheck = AvailabilityCheck(
    axeBinEnv = System.getenv("AXE_BIN"),
    initialBin = resolveAxeBin(envBin = System.getenv("AXE_BIN"), installed = AxePin.installedBin()),
    exists = ::binaryExists,
    probeVersion = ::probeVersionOutput,
    install = { AxeInstaller.installPinned() },
  )

  /** The `axe` every command runs: [resolveAxeBin]'s pick, or the pinned AXe once [availability] installed it. */
  private val axeBin: String get() = availabilityCheck.bin

  /**
   * The `axe` to run: `AXE_BIN` when set, else the one `trailblaze axe install` put in place, else
   * Homebrew's. With none there, the install path, so a missing axe is reported where it belongs.
   * Whichever it is, [availability] still checks its version.
   */
  internal fun resolveAxeBin(envBin: String?, installed: File, homebrew: File = File(AXE_BIN_DEFAULT)): String =
    envBin?.takeIf { it.isNotBlank() }
      ?: installed.takeIf { it.canExecute() }?.path
      ?: homebrew.takeIf { it.canExecute() }?.path
      ?: installed.path

  /**
   * How long a dispatched Cmd+V gets before [type] releases the pasteboard lock (see
   * [settleAfterPaste]). Guards the shared simulator pasteboard, not the screen.
   */
  private const val PASTE_SETTLE_MS: Long = 300L

  /**
   * `describe-ui` flag that also returns content rendered by another process (`WKWebView` and
   * `SFSafariViewController` page content). iOS renders web content in a separate WebContent
   * process, which the in-process accessibility walk cannot reach at all, so without this the
   * whole page is simply absent from the tree (a web view appears as an empty scroll area).
   */
  private const val WEB_CONTENT_FLAG = "--include-web-content"

  /**
   * Grid spacing for the hit-test probes that find web content. Pinned rather than left to AXe's
   * default so our tree doesn't shift under us if that default is ever retuned upstream.
   *
   * 25pt is the coarsest spacing measured to find every element on a page of ordinary web controls:
   * at 50pt the ~17pt bands between probe rows swallowed a standard-height link while the tree still
   * looked complete. Cost grows with the square of the probe count, so this is also the cheapest
   * spacing that is actually correct.
   */
  private const val WEB_CONTENT_GRID_STEP = "25"

  /**
   * Runaway guard on the probe count, not a tuning knob: a phone screen needs ~500 probes at
   * [WEB_CONTENT_GRID_STEP] and the largest iPad ~2,120, so no device Trailblaze drives reaches this
   * cap. It exists so an implausibly large screen can't turn one capture into an unbounded stall.
   *
   * Kept deliberately far above real usage because the cap truncates *spatially*: probing stops
   * partway down the screen, which would silently drop the bottom of a page rather than degrade
   * resolution evenly. Lower the grid step, never this, to trade accuracy for speed.
   */
  private const val WEB_CONTENT_MAX_POINTS = "6000"

  private const val LEFT_COMMAND_KEYCODE = 227
  private const val V_KEYCODE = 25
  private const val A_KEYCODE = 4
  private const val PROCESS_CLEANUP_MAX_MS = 250L
  private val keypadDigitHidCodes = mapOf(
    '0' to 98,
    '1' to 89,
    '2' to 90,
    '3' to 91,
    '4' to 92,
    '5' to 93,
    '6' to 94,
    '7' to 95,
    '8' to 96,
    '9' to 97,
    '/' to 84,
  )

  data class Result(val exitCode: Int, val stdout: String, val stderr: String) {
    val success: Boolean get() = exitCode == 0
  }

  /**
   * Captures the Simulator's full accessibility tree as raw AXe JSON: through the simulator's
   * long-lived `axe serve` (see [AxeServe]) when it answers, otherwise with a `describe-ui` process
   * of its own. Both get the same arguments, so they return the same tree. [timeoutSeconds] bounds
   * the whole read; `serve` gets at most [serveBudgetMillis] of it, so a stuck `serve` always leaves
   * the fallback process most of the read's time.
   */
  fun describeUi(udid: String, timeoutSeconds: Long = 10): Result {
    val args = describeUiArgs(udid)
    val budget = TimeoutBudget(timeoutSeconds)
    val bin = axeBin
    val session = AxeServe.forSimulator(udid, bin) { ProcessBuilder(bin, "serve", "--udid", udid).start() }
    AxeServe.describeUi(session, serveCommand(args, udid), serveBudgetMillis(budget.remainingMillis()))
      ?.let { return it }
    return runWithTimeoutMillis(args, budget.remainingMillis(), timeoutDescription = "describe-ui")
  }

  /** The part of a read's [remainingMillis] `serve` may spend: half of it, and never more than [SERVE_BUDGET_MAX_MS]. */
  internal fun serveBudgetMillis(remainingMillis: Long): Long = minOf(remainingMillis / 2, SERVE_BUDGET_MAX_MS)

  /** A `serve` reply takes well under a second; one this late means `serve` is stuck. */
  private const val SERVE_BUDGET_MAX_MS = 3_000L

  /** A command line as `serve` takes it: [args] without the binary and the `--udid` it already has. */
  internal fun serveCommand(args: List<String>, udid: String): String {
    val rest = args.drop(1).toMutableList()
    val udidAt = rest.indexOf("--udid")
    if (udidAt >= 0 && rest.getOrNull(udidAt + 1) == udid) {
      rest.removeAt(udidAt + 1)
      rest.removeAt(udidAt)
    }
    return rest.joinToString(" ")
  }

  /**
   * Builds the `describe-ui` argv, appending the web-content descent when the installed AXe
   * supports it and the kill-switch is unset. Separated from [describeUi] so the routing decision
   * is unit-testable without spawning a process.
   */
  internal fun describeUiArgs(
    udid: String,
    webContentSupported: Boolean = supportsWebContentDescent(),
    webContentDisabled: Boolean = isWebContentDescentDisabled(),
  ): List<String> {
    val base = listOf(axeBin, "describe-ui", "--udid", udid)
    if (!webContentSupported || webContentDisabled) return base
    return base + listOf(
      WEB_CONTENT_FLAG,
      "--web-content-grid-step", WEB_CONTENT_GRID_STEP,
      "--web-content-max-points", WEB_CONTENT_MAX_POINTS,
    )
  }

  /**
   * Reads the `TRAILBLAZE_DISABLE_AXE_WEB_CONTENT` kill-switch on every capture (not memoized) so
   * it can be flipped against a running daemon. Set it to `1`/`true` to restore the exact argv
   * Trailblaze emitted before the descent existed.
   */
  internal fun isWebContentDescentDisabled(): Boolean =
    System.getenv("TRAILBLAZE_DISABLE_AXE_WEB_CONTENT")?.trim()?.lowercase() in setOf("1", "true")

  /**
   * Whether the installed `axe` accepts [WEB_CONTENT_FLAG], detected by looking for the flag in
   * `describe-ui --help`.
   *
   * Deliberately a capability probe rather than another version floor: the descent has not shipped
   * in a release yet, so a version gate would have to guess the release number and would silently
   * mis-fire if that guess were wrong in either direction. Asking the binary what it supports is
   * exact, and an older `axe` (or a build where the flag was renamed) correctly reads as
   * unsupported and keeps the previous behavior.
   *
   * Memoized per `axe` path, because this is consulted on every screen capture: an install that
   * replaces an older axe is asked again rather than answered for the old one. With no usable axe
   * in place the answer is not memoized, since an install may yet put one at that same path.
   */
  internal fun supportsWebContentDescent(): Boolean = webContentSupport.get(axeBin) ?: false

  private val webContentSupport = PerBinary(::computeWebContentSupport)

  /**
   * Memoizes [compute] by `axe` path, so a fact about one axe never answers for another. A null
   * answer (nothing usable to ask) is asked again.
   */
  internal class PerBinary<T : Any>(private val compute: (String) -> T?) {
    @Volatile private var cached: Pair<String, T>? = null

    fun get(bin: String): T? =
      cached?.takeIf { it.first == bin }?.second ?: compute(bin)?.also { cached = bin to it }
  }

  private fun computeWebContentSupport(bin: String): Boolean? {
    if (availabilityCheck.peek() != Availability.AVAILABLE) return null
    val help = run(listOf(bin, "describe-ui", "--help"), timeoutSeconds = 5)
    if (!help.success) return false
    val supported = (help.stdout + help.stderr).contains(WEB_CONTENT_FLAG)
    if (!supported) {
      Console.log(
        "[AxeCli] this axe build has no $WEB_CONTENT_FLAG, so WKWebView and SFSafariViewController " +
          "page content will be missing from the accessibility tree.",
      )
    }
    return supported
  }

  /**
   * Captures a PNG of the Simulator's screen to [outputPath] with `simctl io screenshot`.
   *
   * `axe screenshot` is avoided: every `axe` process that captures a frame attaches a framebuffer
   * consumer to Apple's SimRenderServer that the server never frees, about two Mach ports per
   * capture until the simulator reboots, enough over a long run to pin a CPU core in the render
   * server. `simctl` takes the same frame without that cost.
   *
   * [outputPath] is written by CoreSimulator, so it must be somewhere CoreSimulator can write
   * (see `CoreSimulatorTempFiles`).
   */
  fun screenshot(udid: String, outputPath: String, timeoutSeconds: Long = 10): Result =
    screenshotNamingTheScreen(udid, outputPath) { args ->
      run(args, timeoutSeconds, timeoutDescription = "simctl screenshot")
    }

  /** Simulators known to have more than one screen, so every capture names one up front. */
  private val multiScreenUdids: MutableSet<String> = ConcurrentHashMap.newKeySet()

  /** Records that [udid] has more than one screen, as `axe displays` showed. */
  fun markMultiScreen(udid: String) {
    multiScreenUdids += udid
  }

  /** Whether [udid] is known to have more than one screen (the iPhone Duo). */
  fun isMultiScreen(udid: String): Boolean = udid in multiScreenUdids

  private val coverSizes = ConcurrentHashMap<String, AxeScreen.Size>()

  /**
   * [udid]'s cover screen size from `axe displays`, kept once read: a screen's size never changes.
   * Null on a one-screen simulator, or when AXe cannot say; a null is not kept.
   */
  fun coverSizeOf(udid: String): AxeScreen.Size? = coverSizes[udid] ?: runCatching {
    val read = displays(udid, COVER_READ_TIMEOUT_SECONDS)
    if (!read.success) return null
    val outer = AxeDisplays.parse(read.stdout)?.screens?.firstOrNull { it.role == "outer" } ?: return null
    AxeScreen.Size(outer.widthPt.roundToInt(), outer.heightPt.roundToInt()).also { coverSizes[udid] = it }
  }.getOrNull()

  private const val COVER_READ_TIMEOUT_SECONDS = 5L

  /**
   * The lit screen last read for each multi-screen simulator, so captures between hinge moves name it
   * without spawning `axe displays` each time. [SimulatorFold] forgets it around every hinge move and
   * at session start, so the capture after a fold or unfold reads it again. A failed read is not kept, so the next capture asks again.
   */
  private val litScreens = ConcurrentHashMap<String, AxeDisplay>()

  /** Simulators whose lit screen could not be read, so each says why once, not once per capture. */
  private val loggedNoLitScreen: MutableSet<String> = ConcurrentHashMap.newKeySet()

  private fun logNoLitScreenOnce(udid: String, reason: String) {
    if (loggedNoLitScreen.add(udid)) {
      Console.log("[AxeCli] could not tell which screen of $udid is lit ($reason); capturing its cover screen.")
    }
  }

  /**
   * A simulator with more than one screen (the iPhone Duo) refuses a bare `simctl io screenshot`, so
   * the device is remembered and every later capture names the lit screen, read from `axe displays`
   * ([litScreen]) once per hinge position ([litScreens]). `simctl` captures it upright, the open
   * inner screen as landscape. When the lit screen cannot be read (no AXe on the machine, `axe
   * displays` failing or naming no display) the capture falls back to the cover, see
   * [SimctlCommand.COVER_DISPLAY_ARG]. A one-screen simulator only ever pays the bare `simctl` call.
   */
  internal fun screenshotNamingTheScreen(
    udid: String,
    outputPath: String,
    litScreen: (udid: String) -> AxeDisplay? = ::litScreen,
    capture: (List<String>) -> Result,
  ): Result {
    if (udid !in multiScreenUdids) {
      val bare = capture(screenshotArgs(udid, outputPath))
      if (bare.success || !SimctlCommand.asksForDisplay(bare.stdout + bare.stderr)) return bare
      multiScreenUdids += udid
    }
    val lit = litScreens[udid]
      ?: litScreen(udid)?.takeIf { it.displayId != null }?.also { litScreens[udid] = it }
    if (lit == null) logNoLitScreenOnce(udid, "axe displays named no lit display")
    val display = lit?.displayId?.let(SimctlCommand::displayArg) ?: SimctlCommand.COVER_DISPLAY_ARG
    return capture(screenshotArgs(udid, outputPath, display))
  }

  /** The lit screen of [udid] from `axe displays`, or null if AXe is not already installed or cannot say. Never installs AXe. */
  internal fun litScreen(udid: String, timeoutSeconds: Long = 20): AxeDisplay? {
    if (!isAvailable()) return null.also { logNoLitScreenOnce(udid, "AXe is not installed") }
    // A failed spawn falls back to the cover like a failed read, rather than failing the capture.
    val read = try {
      displays(udid, timeoutSeconds)
    } catch (e: Exception) {
      return null.also { logNoLitScreenOnce(udid, "axe displays could not start: ${e.message}") }
    }
    if (!read.success) {
      val detail = read.stderr.ifBlank { read.stdout }.trim().take(300).ifBlank { "exit code ${read.exitCode}" }
      return null.also { logNoLitScreenOnce(udid, "axe displays failed: $detail") }
    }
    return AxeDisplays.parse(read.stdout)?.litScreen
  }

  internal fun screenshotArgs(udid: String, outputPath: String, display: String? = null): List<String> =
    SimctlCommand.argv(listOf("io", udid, "screenshot") + listOfNotNull(display) + listOf("--type=png", outputPath))

  /** Tap at screen coordinates. Returns once the tap is dispatched. */
  fun tapXy(
    udid: String,
    x: Int,
    y: Int,
    preDelaySeconds: Double = 0.0,
    postDelaySeconds: Double = 0.0,
    timeoutSeconds: Long = 10,
  ): Result {
    val args = listOf(
      axeBin, "tap",
      "-x", x.toString(),
      "-y", y.toString(),
      "--pre-delay", preDelaySeconds.toString(),
      "--post-delay", postDelaySeconds.toString(),
      "--udid", udid,
    )
    return run(args, timeoutSeconds)
  }

  /**
   * Taps ([x], [y]) [count] times in one `axe batch` HID session, so the taps land back-to-back
   * (a double-tap when [count] is 2) rather than a process-spawn apart, which is slower than the
   * system's double-tap window.
   */
  fun multiTapXy(
    udid: String,
    x: Int,
    y: Int,
    count: Int,
    postDelaySeconds: Double = 0.0,
    timeoutSeconds: Long = 10,
  ): Result = run(multiTapArgs(udid, x, y, count, postDelaySeconds), timeoutSeconds)

  internal fun multiTapArgs(
    udid: String,
    x: Int,
    y: Int,
    count: Int,
    postDelaySeconds: Double = 0.0,
  ): List<String> {
    require(count >= 2) { "multiTapXy needs count >= 2, got $count" }
    // Only the last tap carries a post-delay; the earlier ones fire immediately.
    val steps = (1..count).flatMap { i ->
      val delay = if (i == count) postDelaySeconds else 0.0
      listOf("--step", "tap -x $x -y $y --post-delay $delay")
    }
    return listOf(axeBin, "batch") + steps + listOf("--udid", udid)
  }

  /**
   * Presses and holds a touch at ([x], [y]) for [durationMs] before releasing — the real
   * iOS long-press gesture. Uses AXe's `touch` primitive (`--down` → sleep → `--up`) rather
   * than a tap with post-delay, which just waits after a tap and does NOT trigger
   * long-press-specific UI (context menus, drag handles, etc.).
   */
  fun touchHold(
    udid: String,
    x: Int,
    y: Int,
    durationMs: Long,
    timeoutSeconds: Long = 10,
  ): Result = run(
    listOf(
      axeBin, "touch",
      "-x", x.toString(),
      "-y", y.toString(),
      "--down",
      "--up",
      "--delay", (durationMs / 1000.0).toString(),
      "--udid", udid,
    ),
    timeoutSeconds,
  )

  /** Swipe from (startX, startY) to (endX, endY). */
  fun swipe(
    udid: String,
    startX: Int,
    startY: Int,
    endX: Int,
    endY: Int,
    durationMs: Long = 400L,
    timeoutSeconds: Long = 10,
  ): Result = run(
    listOf(
      axeBin, "swipe",
      "--start-x", startX.toString(),
      "--start-y", startY.toString(),
      "--end-x", endX.toString(),
      "--end-y", endY.toString(),
      "--duration", (durationMs / 1000.0).toString(),
      "--udid", udid,
    ),
    timeoutSeconds,
  )

  /** Named gesture preset (scroll-up/scroll-down/swipe-from-left-edge/etc.). */
  fun gesture(udid: String, preset: String, timeoutSeconds: Long = 10): Result =
    run(listOf(axeBin, "gesture", preset, "--udid", udid), timeoutSeconds)

  /**
   * Inserts [text] into the focused field without layout-sensitive character remapping.
   *
   * AXe's `type` command converts characters to US-keyboard HID chords. iOS then interprets those
   * physical chords through the active hardware-keyboard layout, so symbols change under localized
   * layouts (`@` becomes `"` on Spanish, for example), and characters outside the US layout cannot
   * be entered at all. Staging the UTF-8 text with `simctl pbcopy` and sending Cmd+V preserves the
   * string independently of the active keyboard language. Numeric strings (including `/`
   * separators) use USB numeric-
   * keypad usages instead, preserving support for protected payment fields that disable paste.
   *
   * The staged text intentionally remains on the simulator pasteboard. AXe only tells us that the
   * Cmd+V event was dispatched, not that UIKit consumed it; restoring after a fixed delay can make
   * the field receive the old clipboard value while this action reports success. `simctl`
   * `pbcopy`/`pbpaste` also cannot round-trip rich pasteboard items. Preserving deterministic text
   * entry is therefore preferable to claiming unsafe or lossy clipboard restoration.
   * As with every AXe HID action, success means the input event was dispatched; apps that reject
   * paste for a non-numeric field need a follow-up field assertion because AXe does not expose a
   * focused-field value or set-value API. An app that reads the pasteboard itself would get iOS's
   * "paste from CoreSimulatorBridge" alert, so every launch allows it first (see
   * [xyz.block.trailblaze.host.ios.IosPasteFromOtherApps]).
   */
  fun type(udid: String, text: String, timeoutSeconds: Long = 30): Result {
    if (text.isEmpty()) return Result(0, "", "")

    keypadDigitKeycodes(text)?.let { keycodes ->
      return typeViaKeypad(udid, keycodes, timeoutSeconds)
    }

    val budget = TimeoutBudget(timeoutSeconds)
    val safetyReserveMillis = PASTE_SETTLE_MS + PROCESS_CLEANUP_MAX_MS
    return withPasteboardLock(budget, safetyReserveMillis) {
      typeViaPasteboard(
        udid = udid,
        text = text,
        writePasteboard = { deviceId, value ->
          budget.run("simctl pbcopy", safetyReserveMillis) { remaining ->
            stagePasteboard(deviceId, value, remaining)
          }
        },
        paste = { deviceId ->
          budget.run("axe key-combo", safetyReserveMillis) { remaining ->
            pasteFromPasteboard(deviceId, remaining)
          }
        },
        waitForSettle = ::settleAfterPaste,
      )
    }
  }

  /** Cancellation must not release the clipboard lock while a dispatched paste is still pending. */
  private fun settleAfterPaste() {
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(PASTE_SETTLE_MS)
    var interrupted = Thread.interrupted()
    while (true) {
      val remaining = deadline - System.nanoTime()
      if (remaining <= 0) break
      try {
        TimeUnit.NANOSECONDS.sleep(remaining)
      } catch (_: InterruptedException) {
        interrupted = true
      }
    }
    if (interrupted) throw InterruptedException("Paste settling was interrupted")
  }

  /**
   * Payment fields such as card expiration reject paste but accept hardware-keyboard digits.
   * Numeric-keypad HID usages are layout-independent, unlike AXe's US number-row mapping (`1`
   * becomes `&` on French AZERTY), so this path works for both protected and paste-capable fields.
   */
  internal fun keypadDigitKeycodes(text: String): List<Int>? =
    text.takeIf { it.isNotEmpty() }?.map { keypadDigitHidCodes[it] ?: return null }

  private fun typeViaKeypad(udid: String, keycodes: List<Int>, timeoutSeconds: Long): Result =
    run(
      typeViaKeypadArgs(udid, keycodes),
      timeoutSeconds,
      timeoutDescription = "axe key-sequence",
    )

  internal fun typeViaKeypadArgs(udid: String, keycodes: List<Int>): List<String> =
    listOf(axeBin, "key-sequence", "--keycodes", keycodes.joinToString(","), "--udid", udid)

  internal fun withPasteboardLock(
    budget: TimeoutBudget,
    reserveMillis: Long = 0,
    operation: () -> Result,
  ): Result {
    val remainingMillis = budget.remainingMillis(reserveMillis)
    if (remainingMillis <= 0) return budget.timeoutResult("pasteboard lock")
    return IosHostSimctlUtils.withPasteboardLock(
      timeoutMillis = remainingMillis,
      onTimeout = { budget.timeoutResult("pasteboard lock") },
      action = operation,
    )
  }

  internal fun typeViaPasteboard(
    udid: String,
    text: String,
    writePasteboard: (String, String) -> Result,
    paste: (String) -> Result,
    waitForSettle: () -> Unit = {},
  ): Result {
    val stageResult = writePasteboard(udid, text)
    if (!stageResult.success) return stageResult

    // A timed-out AXe process may already have posted Cmd+V, so settling belongs to every attempt.
    val pasteAttempt = runCatching { paste(udid) }
    val settleAttempt = runCatching { waitForSettle() }
    val pasteFailure = pasteAttempt.exceptionOrNull()
    val settleFailure = settleAttempt.exceptionOrNull()

    if (pasteFailure != null) {
      settleFailure?.let(pasteFailure::addSuppressed)
      if (pasteFailure is InterruptedException || settleFailure is InterruptedException) {
        Thread.currentThread().interrupt()
      }
      throw pasteFailure
    }
    if (settleFailure is InterruptedException) {
      Thread.currentThread().interrupt()
      return Result(
        -1,
        pasteAttempt.getOrThrow().stdout,
        "Interrupted while waiting for the paste event to settle",
      )
    }
    if (settleFailure != null) throw settleFailure
    return pasteAttempt.getOrThrow()
  }

  /**
   * Stages [text] with [IosHostSimctlUtils.writePasteboardVerified], which confirms the simulator
   * reads it back: a bare `simctl pbcopy` is silently dropped while Xcode's DeviceHub.app mirrors
   * the Mac pasteboard, and Cmd+V would then paste whatever was already there.
   */
  private fun stagePasteboard(udid: String, text: String, timeoutMillis: Long): Result =
    try {
      IosHostSimctlUtils.setPasteboard(udid, text, timeoutMillis)
      Result(0, "", "")
    } catch (e: InterruptedException) {
      throw e
    } catch (e: Exception) {
      Result(-1, "", "simctl pbcopy: ${e.message}")
    }

  private fun pasteFromPasteboard(udid: String, timeoutMillis: Long): Result = runWithTimeoutMillis(
    pasteFromPasteboardArgs(udid),
    timeoutMillis,
  )

  internal fun pasteFromPasteboardArgs(udid: String): List<String> =
    listOf(
      axeBin,
      "key-combo",
      "--modifiers", LEFT_COMMAND_KEYCODE.toString(),
      "--key", V_KEYCODE.toString(),
      "--udid", udid,
    )

  internal class TimeoutBudget(
    private val timeoutSeconds: Long,
    private val nanoTime: () -> Long = System::nanoTime,
  ) {
    private val deadlineNanos = nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)

    internal fun remainingMillis(reserveMillis: Long = 0): Long {
      val remainingNanos = deadlineNanos - nanoTime() - TimeUnit.MILLISECONDS.toNanos(reserveMillis)
      if (remainingNanos <= 0) return 0
      val nanosPerMilli = TimeUnit.MILLISECONDS.toNanos(1)
      return (remainingNanos + nanosPerMilli - 1) / nanosPerMilli
    }

    internal fun timeoutResult(description: String): Result =
      Result(-1, "", "$description exceeded the ${timeoutSeconds}s inputText timeout")

    fun run(
      description: String,
      reserveMillis: Long = 0,
      operation: (Long) -> Result,
    ): Result {
      val remainingMillis = remainingMillis(reserveMillis)
      if (remainingMillis <= 0) return timeoutResult(description)
      val result = operation(remainingMillis)
      return if (remainingMillis(reserveMillis) <= 0) timeoutResult(description) else result
    }
  }

  /** Presses a hardware button (home, lock, side-button, siri, apple-pay). */
  fun button(udid: String, button: String, timeoutSeconds: Long = 10): Result =
    run(listOf(axeBin, "button", button, "--udid", udid), timeoutSeconds)

  /**
   * Selects all of the focused field's text with Cmd+A — AXe's HID events arrive as a hardware
   * keyboard, which UIKit answers with the standard select-all, secure fields included.
   */
  fun selectAll(udid: String, timeoutSeconds: Long = 10): Result = run(selectAllArgs(udid), timeoutSeconds)

  internal fun selectAllArgs(udid: String): List<String> =
    listOf(
      axeBin,
      "key-combo",
      "--modifiers", LEFT_COMMAND_KEYCODE.toString(),
      "--key", A_KEYCODE.toString(),
      "--udid", udid,
    )

  /** Presses a single HID keycode (e.g. 40 = Enter, 42 = Backspace). */
  fun key(udid: String, keycode: Int, timeoutSeconds: Long = 10): Result =
    run(listOf(axeBin, "key", keycode.toString(), "--udid", udid), timeoutSeconds)

  /** The simulator's screens, which one is lit, and its hinge, as `axe displays` prints them (see [AxeDisplays]). */
  fun displays(udid: String, timeoutSeconds: Long = 20): Result =
    run(displaysArgs(udid), timeoutSeconds, timeoutDescription = "axe displays")

  internal fun displaysArgs(udid: String): List<String> = listOf(axeBin, "displays", "--udid", udid)

  /**
   * Moves an iPhone Duo's hinge to [state] and returns once it reaches the angle, before the screens
   * settle ([hingeSetArgs] passes `--no-wait`). The lit screen captures remember is not forgotten
   * here: [SimulatorFold] forgets it around every hinge move it makes.
   */
  fun hingeSet(udid: String, state: FoldState, timeoutSeconds: Long = 30): Result =
    run(hingeSetArgs(udid, state), timeoutSeconds, timeoutDescription = "axe hinge set")

  /** Drops [udid]'s remembered lit screen, so the next capture reads it from `axe displays` again. */
  internal fun forgetLitScreen(udid: String) {
    litScreens.remove(udid)
  }

  /** The way to turn [udid] next: back toward upright ([QuarterTurns]). */
  internal fun nextTurn(udid: String): QuarterTurns.Direction = quarterTurns.next(udid, litScreenAngle(udid))

  /** The lit screen's angle from upright in degrees ([AxeDisplays.angleOf]); null when AXe cannot say. */
  internal fun litScreenAngle(udid: String, timeoutSeconds: Long = 5): Int? {
    val read = try {
      run(displaysArgs(udid) + "--verbose", timeoutSeconds, timeoutDescription = "axe displays --verbose")
    } catch (e: Exception) {
      return null
    }
    return if (read.success) AxeDisplays.angleOf(read.stdout) else null
  }

  /**
   * Turns the simulator a quarter turn [direction] and records it ([QuarterTurns]). AXe can turn
   * only the iPhone Duo (and physical devices), and the app on screen can refuse to follow.
   */
  internal fun rotate(udid: String, direction: QuarterTurns.Direction, timeoutSeconds: Long = 20): Result =
    run(rotateArgs(udid, direction), timeoutSeconds, timeoutDescription = "axe rotate")
      .also { if (it.success) quarterTurns.record(udid, direction) }

  internal fun rotateArgs(udid: String, direction: QuarterTurns.Direction): List<String> =
    listOf(axeBin, "rotate", direction.axeArgument, "--udid", udid)

  private val quarterTurns = QuarterTurns()

  internal fun hingeSetArgs(udid: String, state: FoldState): List<String> =
    // `--no-wait`: return once the hinge reaches the angle. AXe's own wait for the screens can fail
    // with `screensDidNotSettle` after the hinge has moved; [SimulatorFold] reads the screens back
    // itself and reads again while they settle.
    listOf(axeBin, "hinge", "set", state.axeArgument, "--no-wait", "--udid", udid)

  /**
   * Whether the axe in place right now is [AxePin.version] or newer, without ever installing one:
   * for callers that only use AXe when it is already there, such as the Maestro recording overlay
   * and dual-tree capture. It never waits on an install in flight. Only the AXe driver's connect,
   * through [unavailableReason], installs; nothing this records stops that from installing later.
   */
  fun isAvailable(): Boolean = availabilityWithoutInstall() == Availability.AVAILABLE

  /** [availability] without ever installing: see [isAvailable] and [AvailabilityCheck.peek]. */
  fun availabilityWithoutInstall(): Availability = availabilityCheck.peek()

  /**
   * Whether the AXe driver can connect, and whether the answer can change. The first check that finds a
   * missing or too-old axe installs the pinned one (see [AvailabilityCheck]), and a check that
   * comes while that install runs waits for it. [Availability.MISSING] and
   * [Availability.WRONG_VERSION] are memoized for the JVM lifetime, so a failed install is never
   * tried again; this is called on every connect. Device listing never calls it, so listing never
   * waits on a download. A user who fixes AXe by hand mid-daemon can restart the daemon to pick it up.
   *
   * [Availability.UNKNOWN] is never memoized: a `--version` probe that timed out, exited non-zero
   * or threw on a binary that IS there says nothing about the next probe, and caching it would
   * report a working axe as missing for the rest of the daemon's life.
   */
  fun availability(): Availability = availabilityCache.get()

  enum class Availability {
    AVAILABLE,

    /** No executable at [axeBin] (absolute) or on `PATH` (bare name). */
    MISSING,

    /** Present, but older than [AxePin.version], or reporting no recognizable version. */
    WRONG_VERSION,

    /** Present, but the `--version` probe timed out, exited non-zero or threw. */
    UNKNOWN,
  }

  private val availabilityCache = AvailabilityCache(::computeAvailability)

  /** Memoizes [compute]'s answer once it is definitive; [Availability.UNKNOWN] is asked again. */
  internal class AvailabilityCache(private val compute: () -> Availability) {
    @Volatile private var cached: Availability? = null

    fun get(): Availability = cached ?: compute().also { if (it != Availability.UNKNOWN) cached = it }
  }

  /**
   * Why AXe can't be used, with the command that fixes it, or null when [availability] is
   * [Availability.AVAILABLE]. What a refused connection reports to the user.
   */
  fun unavailableReason(): String? =
    if (availability() == Availability.AVAILABLE) null else unavailableMessage ?: "axe is unavailable"

  @Volatile private var unavailableMessage: String? = null

  private fun computeAvailability(): Availability {
    val answer = availabilityCheck.check()
    unavailableMessage = answer.message
    // UNKNOWN is not logged: it is asked again on every check until it answers.
    if (answer.availability == Availability.MISSING || answer.availability == Availability.WRONG_VERSION) {
      Console.error("[AxeCli] ${answer.message}")
    }
    return answer.availability
  }

  /**
   * Decides [Availability] for one daemon. [AxePin.version] or newer is used, and the first check
   * logs the version and path it chose, as a warning when it is newer. Missing, older, or a version
   * that won't parse, with `AXE_BIN` unset: installs the pinned AXe with [install], once, and checks
   * again on what it installed. A failed install is refused with the installer's own error and never
   * tried again. An axe `AXE_BIN` chose is never installed over: it is refused as it is. Checks run
   * one at a time, so one that comes while the install runs waits for it, bounded by the
   * installer's own deadlines.
   */
  internal class AvailabilityCheck(
    private val axeBinEnv: String?,
    initialBin: String,
    private val exists: (String) -> Boolean,
    private val probeVersion: (String) -> String?,
    private val install: () -> AxeInstaller.Outcome,
    private val log: (String) -> Unit = Console::log,
  ) {
    data class Answer(val availability: Availability, val message: String?)

    /** The `axe` to run: the one first resolved, until an install replaces it. */
    @Volatile var bin: String = initialBin
      private set

    private var installTried = false
    private var installError: String? = null
    private var announced = false

    private val userChose: Boolean get() = !axeBinEnv.isNullOrBlank()

    @Synchronized
    fun check(): Answer = decide().also { if (it.availability == Availability.AVAILABLE) announce() }

    /**
     * What the axe at [bin] is right now, never installing and never waiting: it takes no lock, so
     * a [check] mid-install doesn't hold it up, and it reads as the old axe until the install
     * replaces [bin]. Memoized apart from [check]'s answer, so a MISSING recorded here never stops
     * [check] from installing, and forgotten when an install lands, so the installed axe is probed.
     * [Availability.UNKNOWN] is asked again, as in [AvailabilityCache].
     */
    fun peek(): Availability {
      val at = bin
      peeked?.takeIf { it.first == at }?.let { return it.second }
      return probe(at).availability.also { if (it != Availability.UNKNOWN) peeked = at to it }
    }

    @Volatile private var peeked: Pair<String, Availability>? = null

    /** Once per daemon: which AXe runs, and a warning when it is not the version Trailblaze is tested on. */
    private fun announce() {
      if (announced) return
      announced = true
      val found = foundVersion ?: return
      if (AxePin.compareVersions(found, AxePin.version) == 0) {
        log("[AxeCli] Using AXe $found at $bin")
      } else {
        log("⚠️ [AxeCli] Using AXe $found at $bin: Trailblaze is tested on AXe ${AxePin.version}, not this version.")
      }
    }

    /** The version [check]'s last probe found. */
    private var foundVersion: String? = null

    private fun decide(): Answer {
      val first = probe(bin).also { foundVersion = it.found }
      if (first.availability == Availability.AVAILABLE || first.availability == Availability.UNKNOWN || userChose) {
        return first.answer
      }
      if (!installTried) {
        installTried = true
        log("[AxeCli] Installing AXe ${AxePin.version} (pinned) from AXe's own release: ${first.why} …")
        val outcome = install()
        val axe = outcome.axe
        installError = outcome.error ?: if (axe == null) "the installer named no axe" else null
        if (installError == null && axe != null) {
          bin = axe.path
          // It may land at the very path peeked as missing.
          peeked = null
          log("[AxeCli] Installed AXe ${AxePin.version} at ${axe.path}")
        }
      }
      // Checked again even at the same path: with no axe anywhere, the one reported missing is the one installed.
      val error = installError ?: return probe(bin).also { foundVersion = it.found }.answer
      return Answer(first.availability, "${first.answer.message} Installing it automatically failed: $error")
    }

    private class Probe(val answer: Answer, val why: String? = null, val found: String? = null) {
      val availability: Availability get() = answer.availability
    }

    private fun probe(at: String): Probe {
      if (!exists(at)) {
        return Probe(Answer(Availability.MISSING, missingMessage(at, axeBinEnv)), "there is no axe at $at")
      }
      val output = probeVersion(at)
        ?: return Probe(Answer(Availability.UNKNOWN, "$at did not answer `axe --version` (timed out, failed or threw)"))
      val found = parseAxeVersion(output)
      val mismatch = versionMismatchMessage(at, found, axeBinEnv)
        ?: return Probe(Answer(Availability.AVAILABLE, null), found = found)
      val why = "$at is ${found?.let { "AXe $it" } ?: "an axe of no known version"}"
      return Probe(Answer(Availability.WRONG_VERSION, mismatch), why, found)
    }
  }

  internal fun missingMessage(bin: String, axeBinEnv: String? = System.getenv("AXE_BIN")): String =
    "Trailblaze needs AXe ${AxePin.version} or newer for the iOS AXe driver, and there is no axe at $bin. " +
      installHint(axeBinEnv)

  /** Null when [found] is [AxePin.version] or newer; otherwise what's wrong and how to fix it. */
  internal fun versionMismatchMessage(
    bin: String,
    found: String?,
    axeBinEnv: String? = System.getenv("AXE_BIN"),
  ): String? {
    if (found != null && AxePin.compareVersions(found, AxePin.version) >= 0) return null
    val what = found?.let { "AXe $it" } ?: "an axe that reports no version"
    return "Trailblaze needs AXe ${AxePin.version} or newer for the iOS AXe driver, but $bin is $what. " +
      installHint(axeBinEnv)
  }

  /**
   * How to get a usable AXe. `AXE_BIN` outranks the install folder, so while it is set, installing
   * changes nothing until it is unset or repointed.
   */
  private fun installHint(axeBinEnv: String?): String =
    if (!axeBinEnv.isNullOrBlank()) {
      "AXE_BIN chose that axe, so point AXE_BIN at AXe ${AxePin.version} or newer, or unset AXE_BIN and run: " +
        AxePin.INSTALL_COMMAND
    } else {
      "Install it with: ${AxePin.INSTALL_COMMAND}"
    }

  /**
   * Whether an executable exists where the probe would run it. Resolved here rather than read off a
   * failed `ProcessBuilder.start`, because a start can also fail transiently (fd or process-table
   * pressure), and only a binary that isn't there may be memoized as missing.
   */
  private fun binaryExists(path: String): Boolean {
    val bin = File(path)
    if (bin.isAbsolute || path.contains(File.separatorChar)) return bin.canExecute()
    return System.getenv("PATH").orEmpty()
      .split(File.pathSeparatorChar)
      .filter { it.isNotEmpty() }
      .any { File(it, path).canExecute() }
  }

  private fun probeVersionOutput(path: String): String? = try {
    val proc = ProcessBuilder(path, "--version").redirectErrorStream(true).start()
    val finished = proc.waitFor(2, TimeUnit.SECONDS)
    if (!finished) {
      proc.destroyForcibly()
      null
    } else if (proc.exitValue() != 0) {
      null
    } else {
      proc.inputStream.bufferedReader().readText()
    }
  } catch (_: Exception) {
    null
  }

  /**
   * Extracts a dotted version number (e.g. "1.8.0") from raw `axe --version` output, tolerating
   * a leading "v" and surrounding text (e.g. "axe version v1.8.0"). Null when no version-shaped
   * token is found — callers treat that as a version they can't accept.
   */
  internal fun parseAxeVersion(rawOutput: String): String? =
    Regex("""v?(\d+(?:\.\d+){1,2})""").find(rawOutput)?.groupValues?.get(1)

  /**
   * Drains stdout + stderr concurrently with the process wait. `describe-ui` on a complex UI
   * can emit well over the OS pipe buffer (~64 KB on macOS); if we called `waitFor` before
   * reading, the child would block on pipe backpressure and we'd time out spuriously.
   *
   * [stdin] is optional for commands such as `simctl pbcopy`; keeping those payloads off argv
   * preserves whitespace/symbols and avoids exposing typed values in the process list.
   */
  private fun run(
    args: List<String>,
    timeoutSeconds: Long,
    stdin: String? = null,
    timeoutDescription: String = "axe command",
  ): Result = runWithTimeoutMillis(
    args = args,
    timeoutMillis = TimeUnit.SECONDS.toMillis(timeoutSeconds),
    stdin = stdin,
    timeoutDescription = timeoutDescription,
  )

  internal fun runWithTimeoutMillis(
    args: List<String>,
    timeoutMillis: Long,
    stdin: String? = null,
    timeoutDescription: String = "axe command",
  ): Result {
    if (timeoutMillis <= 0) {
      return Result(-1, "", "$timeoutDescription timed out after ${timeoutMillis}ms")
    }

    val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
    val cleanupDeadlineNanos = deadlineNanos + TimeUnit.MILLISECONDS.toNanos(PROCESS_CLEANUP_MAX_MS)
    val proc = ProcessBuilder(args)
      .redirectErrorStream(false)
      .start()
    val executor = Executors.newFixedThreadPool(if (stdin == null) 2 else 3) { task ->
      Thread(task, "axe-process-io").apply { isDaemon = true }
    }
    val stdoutFuture = executor.submit<String> { proc.inputStream.bufferedReader(Charsets.UTF_8).readText() }
    val stderrFuture = executor.submit<String> { proc.errorStream.bufferedReader(Charsets.UTF_8).readText() }
    val stdinFuture = stdin?.let { value ->
      executor.submit<Unit> {
        proc.outputStream.use { it.write(value.toByteArray(Charsets.UTF_8)) }
      }
    }
    executor.shutdown()

    try {
      val finished = proc.waitFor(remainingMillis(deadlineNanos), TimeUnit.MILLISECONDS)
      if (!finished) {
        terminateProcess(proc, cleanupDeadlineNanos)
        return Result(-1, "", "$timeoutDescription timed out after ${timeoutMillis}ms")
      }

      val stdout = await(stdoutFuture, deadlineNanos)
      val stderr = await(stderrFuture, deadlineNanos)
      stdinFuture?.let { await(it, deadlineNanos) }
      return Result(exitCode = proc.exitValue(), stdout = stdout, stderr = stderr)
    } catch (_: TimeoutException) {
      terminateProcess(proc, cleanupDeadlineNanos)
      return Result(-1, "", "$timeoutDescription timed out after ${timeoutMillis}ms")
    } catch (e: ExecutionException) {
      terminateProcess(proc, cleanupDeadlineNanos)
      val cause = e.cause ?: e
      return Result(-1, "", "$timeoutDescription failed: ${cause.message ?: cause.javaClass.simpleName}")
    } catch (_: InterruptedException) {
      terminateProcess(proc, cleanupDeadlineNanos)
      Thread.currentThread().interrupt()
      return Result(-1, "", "$timeoutDescription was interrupted")
    } finally {
      executor.shutdownNow()
    }
  }

  private fun remainingMillis(deadlineNanos: Long): Long {
    val remainingNanos = deadlineNanos - System.nanoTime()
    if (remainingNanos <= 0) return 0
    val nanosPerMilli = TimeUnit.MILLISECONDS.toNanos(1)
    return (remainingNanos + nanosPerMilli - 1) / nanosPerMilli
  }

  private fun <T> await(future: Future<T>, deadlineNanos: Long): T {
    val remainingMillis = remainingMillis(deadlineNanos)
    if (remainingMillis <= 0) throw TimeoutException()
    return future.get(remainingMillis, TimeUnit.MILLISECONDS)
  }

  private fun terminateProcess(proc: Process, deadlineNanos: Long) {
    // Closing stdin before killing can wait on the blocked writer's stream monitor.
    // Kill first so pipe backpressure cannot defeat the process deadline.
    val handles = proc.descendants().toList().asReversed() + proc.toHandle()
    handles.filter { it.isAlive }.forEach { it.destroyForcibly() }

    var interrupted = false
    for (handle in handles) {
      if (!handle.isAlive) continue
      val remainingMillis = minOf(PROCESS_CLEANUP_MAX_MS, remainingMillis(deadlineNanos))
      if (remainingMillis <= 0) break
      try {
        handle.onExit().get(remainingMillis, TimeUnit.MILLISECONDS)
      } catch (_: ExecutionException) {
        // The process is already being discarded; a failed exit future has no useful result.
      } catch (_: TimeoutException) {
        break
      } catch (_: InterruptedException) {
        interrupted = true
        break
      }
    }
    handles.filter { it.isAlive }.forEach { it.destroyForcibly() }
    if (interrupted) Thread.currentThread().interrupt()
  }
}
