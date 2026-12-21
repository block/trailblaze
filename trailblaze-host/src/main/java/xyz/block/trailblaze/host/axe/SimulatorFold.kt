package xyz.block.trailblaze.host.axe

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import xyz.block.trailblaze.host.ios.IosSimulatorScreenSize
import xyz.block.trailblaze.capture.video.IosLitScreenRegistry
import xyz.block.trailblaze.util.Console
import xyz.block.trailblaze.yaml.serializers.CaseInsensitiveEnumSerializer

/** Where an iPhone Duo's hinge can be put, and the screen that is lit there. */
@Serializable(with = FoldState.Serializer::class)
enum class FoldState(internal val axeArgument: String, internal val litScreen: FoldScreen) {
  CLOSED("closed", FoldScreen.COVER),
  TABLETOP("tabletop", FoldScreen.INNER),
  OPEN("open", FoldScreen.INNER),
  ;

  object Serializer : CaseInsensitiveEnumSerializer<FoldState>(FoldState::class, FoldState.entries)
}

/** The two screens of a foldable simulator: the small one on the outside, the large one inside. */
internal enum class FoldScreen(val label: String) {
  COVER("cover"),
  INNER("inner"),
}

/**
 * What `axe displays` reports for a simulator: its screens, which one is lit and whether the hinge
 * is shut.
 *
 * Parsed from AXe's plain-text output (`DeviceStateOutput.swift`, `DisplaysOutput.textLines`), one
 * line per screen and one for the hinge on a foldable:
 * ```
 * iPhone Duo  <udid>
 * Hinge   0°, closed
 *
 * Active  outer  466×678 pt @3x  portrait
 *         id 1   <uuid>
 * Off     inner  669×951 pt @3x
 *         id 3   <uuid>
 * ```
 * The first column is `Active` for the lit screen and its power state (`On`, `Locked`, `Off`, ...)
 * for the others; the second is the screen's role, `outer` or `inner` on a two-screen device and
 * `main` on a one-screen one. The `id` line is the display number `simctl io` takes as `--display`.
 * Only those columns are read, so a size or orientation AXe words differently does not break it.
 */
internal data class AxeDisplays(
  val screenCount: Int,
  /** The lit screen, or null when AXe named no role Trailblaze knows (`main`, or a future one). */
  val lit: FoldScreen?,
  /**
   * Where the `Hinge` line says the hinge is: `closed`, `partially open` (what `hinge set tabletop`
   * leaves, about 95°) or `open`; null when the device reports no hinge.
   */
  val hinge: FoldState?,
  /** Every screen, in the order AXe lists them, each carrying [hinge]. */
  val screens: List<AxeDisplay> = emptyList(),
) {
  /** Whether the `Hinge` line says closed; null when the device reports no hinge. */
  val hingeClosed: Boolean? get() = hinge?.let { it == FoldState.CLOSED }

  /** The lit screen, whatever its role; null when AXe marks none `Active`. */
  val litScreen: AxeDisplay? get() = screens.firstOrNull { it.lit }

  /** The `simctl io --display` number of the lit screen, or null when AXe did not print one. */
  val litDisplayId: Int? get() = litScreen?.displayId

  companion object {
    private val SCREEN_LINE = Regex(
      """^\s*(Active|On|Locked|Off|Starting|Unknown)\s+(\S+)\s+([\d.]+)\s*[×x]\s*([\d.]+)\s*pt""" +
        """(?:[ \t]+@([\d.]+)x)?(?:[ \t]+([A-Za-z]+))?[^\n]*(?:\r?\n\s*id\s+(\d+))?""",
      RegexOption.MULTILINE,
    )
    private val HINGE_LINE = Regex("""^\s*Hinge\s+.*?\b(closed|partially open|open)\s*(?:\(|$)""", RegexOption.MULTILINE)

    /** The displays [output] describes, or null when it has no screen line (not `axe displays` output). */
    fun parse(output: String): AxeDisplays? {
      val screens = SCREEN_LINE.findAll(output).toList()
      if (screens.isEmpty()) return null
      val active = screens.firstOrNull { it.groupValues[1] == "Active" }
      val lit = active?.let {
        when (it.groupValues[2]) {
          "outer" -> FoldScreen.COVER
          "inner" -> FoldScreen.INNER
          else -> null
        }
      }
      val hinge = when (HINGE_LINE.find(output)?.groupValues?.get(1)) {
        "closed" -> FoldState.CLOSED
        "partially open" -> FoldState.TABLETOP
        "open" -> FoldState.OPEN
        else -> null
      }
      return AxeDisplays(
        screenCount = screens.size,
        lit = lit,
        hinge = hinge,
        screens = screens.map { toScreen(it, hinge) },
      )
    }

    /**
     * The lit screen's angle from upright in degrees (0, 90, 180 or 270), from `axe displays
     * --verbose`'s `activePanel.currentOrientation`; null when [verboseOutput] does not say. Measured
     * on a Duo: a turn left takes an upright screen to 270, a turn right to 90, and the cover keeps
     * the angle the inner screen had when the phone folds.
     */
    fun angleOf(verboseOutput: String): Int? {
      val panel = runCatching { Json.parseToJsonElement(verboseOutput) }.getOrNull()
        ?.let { it as? JsonObject }?.get("activePanel") as? JsonObject ?: return null
      val orientation = (panel["currentOrientation"] as? JsonPrimitive)?.contentOrNull ?: return null
      return orientation.removePrefix("rot").toIntOrNull()?.takeIf { it in setOf(0, 90, 180, 270) }
    }

    private fun toScreen(screen: MatchResult, hinge: FoldState?) = AxeDisplay(
      role = screen.groupValues[2],
      lit = screen.groupValues[1] == "Active",
      widthPt = screen.groupValues[3].toDoubleOrNull() ?: 0.0,
      heightPt = screen.groupValues[4].toDoubleOrNull() ?: 0.0,
      orientation = screen.groupValues[6].lowercase().ifEmpty { null },
      displayId = screen.groupValues[7].toIntOrNull(),
      hinge = hinge,
    )
  }
}

/** One screen line of `axe displays`. */
internal data class AxeDisplay(
  /** `outer`, `inner`, `main`, or a role AXe adds later. */
  val role: String,
  /** Whether AXe marks it `Active`, the screen that shows the app. */
  val lit: Boolean,
  val widthPt: Double,
  val heightPt: Double,
  /** `portrait` or `landscape` (lowercased), or null when AXe prints none, as for a screen that is off. */
  val orientation: String?,
  /** The `simctl io --display` number from the `id` line, or null when there is none. */
  val displayId: Int?,
  /** The device's hinge when this was read ([AxeDisplays.hinge]); null on a device with none. */
  val hinge: FoldState? = null,
)

/**
 * Folds and unfolds an iPhone Duo simulator through AXe's `hinge set`, and checks the screen that
 * should be lit is lit with `displays`. The hinge belongs to the simulator, so this works under
 * both iOS drivers; AXe is installed on demand, as the AXe driver does at connect.
 *
 * Closed lights the cover screen; open and tabletop light the inner one, which both drivers can
 * drive: IOS_AXE directly, IOS_HOST through AXe (see `InnerScreenIosDriver`).
 *
 * Which screen is lit is read back from `axe displays`, never assumed from the angle asked for: the
 * hinge angle cannot be trusted to say, because the screen that lights depends on the path the hinge
 * took (0 to 80 to 120 stays on the cover, 0 to 120 switches to the inner screen). So after each
 * move this polls for the expected screen. If it never lights for CLOSED or TABLETOP, it opens the
 * hinge fully and sets the target again before giving up; OPEN has no longer way round. `axe
 * displays` waits for the screens to settle before it answers, so a lit screen read back is ready,
 * and a read that fails while they are still changing is read again.
 *
 * AXe's `hinge set` angles are closed 0, tabletop 90 and open 180; there is no half-open 130.
 *
 * After unfolding, the home screen reports app icon positions that do not match what it draws, so
 * reopen an app with `launchApp` (its bundle id), never by tapping its icon.
 *
 * Folding leaves orientation alone: the screen keeps the way up it had. A trail that needs portrait
 * after a fold sets it with `mobile_setOrientation`, which rotates the Duo through `axe rotate`.
 */
object SimulatorFold {

  sealed interface Outcome {
    val message: String

    /** The simulator is in the asked-for state. */
    data class Done(override val message: String) : Outcome

    /** The simulator has one screen, so there is no hinge to move. Not a failure of the fold itself. */
    data class DoesNotFold(override val message: String) : Outcome

    data class Failed(override val message: String) : Outcome
  }

  /** The `axe` calls fold needs, so tests can run it without a simulator. */
  internal interface Axe {
    /** Why AXe cannot run, or null. Installs the pinned AXe when it is missing. */
    fun unavailableReason(): String?

    fun displays(udid: String): AxeCli.Result

    fun hingeSet(udid: String, state: FoldState): AxeCli.Result

    /** Waits between polls of [displays]; tests skip the wait. */
    fun pause(millis: Long) = Thread.sleep(millis)

    /** Told when [displays] shows [udid] has more than one screen, so its captures read the lit one. */
    fun foundScreens(udid: String) {}

    /**
     * Told which screen is lit once a session start or a hinge move has settled, so video follows it.
     * [movedAtMs] is when the hinge began to move, so video can drop what it recorded of the old
     * screen going dark; null when the hinge did not move.
     */
    fun screenLit(udid: String, displayId: Int, movedAtMs: Long?) {}

    /** The host clock, in epoch milliseconds; tests fix it. */
    fun now(): Long = System.currentTimeMillis()
    /** Drops the lit screen screenshots remember for [udid], so the next capture reads it again. */
    fun forgetLitScreen(udid: String) {}
  }

  private val realAxe = object : Axe {
    override fun unavailableReason() = AxeCli.unavailableReason()

    override fun displays(udid: String) = AxeCli.displays(udid)

    override fun hingeSet(udid: String, state: FoldState) = AxeCli.hingeSet(udid, state)

    override fun foundScreens(udid: String) = AxeCli.markMultiScreen(udid)

    override fun screenLit(udid: String, displayId: Int, movedAtMs: Long?) = IosLitScreenRegistry.observe(udid, displayId, movedAtMs)
    override fun forgetLitScreen(udid: String) = AxeCli.forgetLitScreen(udid)
  }

  /** Moves [udid]'s hinge to [state] and confirms the screen that should be lit is. */
  fun set(udid: String, state: FoldState): Outcome = set(udid, state, realAxe)

  internal fun set(udid: String, state: FoldState, axe: Axe): Outcome = failing {
    if (poll(udid, axe) { true }.screenCount < 2) return@failing Outcome.DoesNotFold(NOT_FOLDABLE)
    move(udid, state, axe)
  }

  /** The device type of the iPhone Duo simulator, Apple's only foldable one. */
  internal const val FOLDABLE_DEVICE_TYPE = "com.apple.CoreSimulator.SimDeviceType.iPhone-Duo"

  /**
   * What a session on simulator [udid] does before it starts: put a Duo's hinge closed so the trail
   * starts on the cover screen, whatever the last session left. Null, with no `axe` call, for any
   * simulator whose device type is known and not the Duo's ([FOLDABLE_DEVICE_TYPE]): the type is
   * read from the simulator's own `device.plist`, so plain iPhones and iPads never pay for AXe,
   * whatever they are named. A simulator whose type cannot be read is asked `axe displays`.
   */
  fun closeForSessionStart(udid: String): Outcome? =
    closeForSessionStart(udid, IosSimulatorScreenSize.deviceTypeOf(udid), realAxe)

  internal fun closeForSessionStart(udid: String, deviceType: String?, axe: Axe): Outcome? {
    if (deviceType != null && deviceType != FOLDABLE_DEVICE_TYPE) return null
    // The hinge may have moved since this process last set it (a reboot, a hand-fold), and the
    // already-closed path below sets nothing, so screenshots must not trust a remembered screen.
    axe.forgetLitScreen(udid)
    return failing {
      val displays = poll(udid, axe) { true }
      when {
        displays.screenCount < 2 -> Outcome.DoesNotFold(NOT_FOLDABLE)
        displays.hingeClosed == true && displays.lit == FoldScreen.COVER -> {
          displays.litDisplayId?.let { axe.screenLit(udid, it, movedAtMs = null) }
          Outcome.Done("The hinge is already closed.")
        }
        else -> {
          Console.log("[fold] Simulator $udid is not closed on its cover screen; closing the hinge.")
          move(udid, FoldState.CLOSED, axe)
        }
      }
    }
  }

  private const val NOT_FOLDABLE = "This simulator has one screen, so it does not fold."

  private fun move(udid: String, state: FoldState, axe: Axe): Outcome {
    var movedAt = axe.now()
    hinge(udid, state, axe)
    var displays = poll(udid, axe) { it.lit == state.litScreen }
    val recovered = displays.lit != state.litScreen && state != FoldState.OPEN
    if (recovered) {
      // Which screen lights depends on the path the hinge took, so go the long way round.
      Console.log("[fold] The ${state.litScreen.label} screen did not light for $state; opening fully and trying again.")
      // The old screen stayed lit through the failed attempt, so its footage is good until now.
      movedAt = axe.now()
      hinge(udid, FoldState.OPEN, axe)
      hinge(udid, state, axe)
      displays = poll(udid, axe) { it.lit == state.litScreen }
    }
    val lit = displays.lit
      ?: return Outcome.Failed("The hinge moved to $state, but axe did not say which screen is lit.")
    if (lit != state.litScreen) {
      val tried = if (recovered) ", even after opening fully and setting $state again" else ""
      return Outcome.Failed(
        "The hinge moved to $state, but the ${lit.label} screen is lit instead of the ${state.litScreen.label} one$tried.",
      )
    }
    displays.litDisplayId?.let { axe.screenLit(udid, it, movedAt) }
    return Outcome.Done("Hinge $state: the ${lit.label} screen is lit.")
  }

  private fun hinge(udid: String, state: FoldState, axe: Axe) {
    // Forgotten before and after, even when the move fails: the hinge may have moved part of the way,
    // and a capture between the two must not keep naming the screen that was lit before.
    axe.forgetLitScreen(udid)
    val moved = try {
      axe.hingeSet(udid, state)
    } finally {
      axe.forgetLitScreen(udid)
    }
    if (!moved.success) throw ReadFailure("axe could not move the hinge to $state: ${detail(moved)}")
  }

  /**
   * Reads the screens until [done] holds or [LIT_POLLS] reads are used, [POLL_MS] apart. A read
   * that fails (AXe answers `screensDidNotSettle` while the screens are still changing) counts as
   * not done; only when no read succeeds does the last failure stand.
   */
  private inline fun poll(udid: String, axe: Axe, done: (AxeDisplays) -> Boolean): AxeDisplays {
    var displays: AxeDisplays? = null
    var failure: ReadFailure? = null
    for (attempt in 1..LIT_POLLS) {
      if (attempt > 1) axe.pause(POLL_MS)
      try {
        displays = readDisplays(udid, axe)
      } catch (e: ReadFailure) {
        if (e.permanent) throw e
        failure = e
        continue
      }
      if (done(displays)) return displays
    }
    return displays ?: throw failure!!
  }

  private const val POLL_MS = 250L

  /** About 3 s, plus AXe's own settle wait per read, for the expected screen to light after the hinge moves. */
  private const val LIT_POLLS = 13

  /**
   * A step that could not run; [failing] turns it into [Outcome.Failed]. A [permanent] one (AXe
   * cannot run at all) is not worth reading again.
   */
  private class ReadFailure(message: String, val permanent: Boolean = false) : Exception(message)

  private inline fun failing(block: () -> Outcome): Outcome =
    try {
      block()
    } catch (e: ReadFailure) {
      Outcome.Failed(e.message.orEmpty())
    }

  private fun readDisplays(udid: String, axe: Axe): AxeDisplays {
    axe.unavailableReason()?.let { throw ReadFailure("Cannot read the simulator's screens: $it", permanent = true) }
    val read = axe.displays(udid)
    if (!read.success) throw ReadFailure("axe displays failed: ${detail(read)}")
    val displays = AxeDisplays.parse(read.stdout)
      ?: throw ReadFailure("axe displays printed nothing Trailblaze could read: ${read.stdout.trim().take(300)}")
    if (displays.screenCount > 1) axe.foundScreens(udid)
    return displays
  }

  private fun detail(result: AxeCli.Result): String =
    (result.stderr.ifBlank { result.stdout }).trim().ifBlank { "exit code ${result.exitCode}" }.take(500)
}
