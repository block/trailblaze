package xyz.block.trailblaze.host.axe

import org.junit.Test
import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.io.path.createTempDirectory
import kotlin.test.assertTrue
import xyz.block.trailblaze.util.SimctlCommand

/**
 * Unit tests for [AxeCli]'s pure helpers: the exact-version gate in `computeAvailability`, which
 * `axe` runs, and the arguments each command builds. The subprocess-probing path itself needs a
 * real (or stubbed) `axe` binary and isn't covered here.
 */
class AxeCliTest {

  // --- parseAxeVersion ---

  @Test
  fun `parses a bare dotted version`() {
    assertEquals("1.8.0", AxeCli.parseAxeVersion("1.8.0"))
  }

  @Test
  fun `parses a v-prefixed version`() {
    assertEquals("1.8.0", AxeCli.parseAxeVersion("v1.8.0"))
  }

  @Test
  fun `parses a version embedded in surrounding text`() {
    assertEquals("1.8.0", AxeCli.parseAxeVersion("axe version v1.8.0\n"))
  }

  @Test
  fun `parses a 2-segment version`() {
    assertEquals("1.8", AxeCli.parseAxeVersion("axe 1.8"))
  }

  @Test
  fun `malformed output produces no version`() {
    assertNull(AxeCli.parseAxeVersion("command not found"))
  }

  @Test
  fun `blank output produces no version`() {
    assertNull(AxeCli.parseAxeVersion(""))
  }

  // --- the minimum-version gate ---

  @Test
  fun `the pinned version and newer ones are accepted`() {
    for (found in listOf(AxePin.version, "99.0.0", "${AxePin.version.substringBefore('.')}.99")) {
      assertNull(AxeCli.versionMismatchMessage("/bin/axe", found = found, axeBinEnv = null), found)
    }
  }

  @Test
  fun `an older version is refused with the version found, the one required, and the fix`() {
    assertEquals(
      "Trailblaze needs AXe ${AxePin.version} or newer for the iOS AXe driver, but /opt/homebrew/bin/axe is AXe 1.0.0. " +
        "Install it with: trailblaze axe install",
      AxeCli.versionMismatchMessage("/opt/homebrew/bin/axe", found = "1.0.0", axeBinEnv = null),
    )
  }

  @Test
  fun `an axe that reports no version is refused`() {
    val message = AxeCli.versionMismatchMessage("/bin/axe", found = null, axeBinEnv = null)
    assertTrue(message!!.contains("an axe that reports no version"), message)
  }

  @Test
  fun `a missing axe names where it looked and the fix`() {
    assertEquals(
      "Trailblaze needs AXe ${AxePin.version} or newer for the iOS AXe driver, and there is no axe at /x/axe. " +
        "Install it with: trailblaze axe install",
      AxeCli.missingMessage("/x/axe", axeBinEnv = null),
    )
  }

  @Test
  fun `when AXE_BIN chose the refused axe, the fix says to repoint or unset it`() {
    assertEquals(
      "Trailblaze needs AXe ${AxePin.version} or newer for the iOS AXe driver, but /opt/homebrew/bin/axe is AXe 1.0.0. " +
        "AXE_BIN chose that axe, so point AXE_BIN at AXe ${AxePin.version} or newer, or unset AXE_BIN and run: " +
        "trailblaze axe install",
      AxeCli.versionMismatchMessage("/opt/homebrew/bin/axe", found = "1.0.0", axeBinEnv = "/opt/homebrew/bin/axe"),
    )
  }

  // --- which axe runs ---

  @Test
  fun `AXE_BIN wins over everything`() {
    val dir = createTempDirectory().toFile()
    val installed = executable(dir, "installed/axe")
    assertEquals("/custom/axe", AxeCli.resolveAxeBin("/custom/axe", installed, executable(dir, "brew/axe")))
  }

  @Test
  fun `the pinned install wins over Homebrew's`() {
    val dir = createTempDirectory().toFile()
    val installed = executable(dir, "installed/axe")
    assertEquals(installed.path, AxeCli.resolveAxeBin(null, installed, executable(dir, "brew/axe")))
  }

  @Test
  fun `Homebrew's axe is used when nothing is installed`() {
    val dir = createTempDirectory().toFile()
    val brew = executable(dir, "brew/axe")
    assertEquals(brew.path, AxeCli.resolveAxeBin(" ", File(dir, "installed/axe"), brew))
  }

  @Test
  fun `with no axe anywhere, the install path is the one reported missing`() {
    val dir = createTempDirectory().toFile()
    val installed = File(dir, "installed/axe")
    assertEquals(installed.path, AxeCli.resolveAxeBin(null, installed, File(dir, "brew/axe")))
  }

  private fun executable(dir: File, path: String): File =
    File(dir, path).apply {
      parentFile.mkdirs()
      writeText("#!/bin/sh\n")
      setExecutable(true)
    }

  // --- describe-ui web-content descent routing ---

  @Test
  fun `descent flags are appended when axe supports it and the kill-switch is unset`() {
    val args = AxeCli.describeUiArgs("UDID-1", webContentSupported = true, webContentDisabled = false)

    assertEquals(
      listOf(
        "describe-ui",
        "--udid",
        "UDID-1",
        "--include-web-content",
        "--web-content-grid-step",
        "25",
        "--web-content-max-points",
        "6000",
      ),
      args.drop(1),
    )
  }

  @Test
  fun `descent is skipped when axe does not support the flag`() {
    val args = AxeCli.describeUiArgs("UDID-1", webContentSupported = false, webContentDisabled = false)

    assertEquals(listOf("describe-ui", "--udid", "UDID-1"), args.drop(1))
  }

  @Test
  fun `kill-switch restores the argv Trailblaze emitted before the descent existed`() {
    val args = AxeCli.describeUiArgs("UDID-1", webContentSupported = true, webContentDisabled = true)

    assertEquals(listOf("describe-ui", "--udid", "UDID-1"), args.drop(1))
  }

  @Test
  fun `describe-ui targets the requested simulator in both modes`() {
    listOf(true, false).forEach { supported ->
      val args = AxeCli.describeUiArgs("UDID-2", webContentSupported = supported, webContentDisabled = false)
      assertEquals("UDID-2", args[args.indexOf("--udid") + 1])
    }
  }

  @Test
  fun `paste dispatch stages exact symbols and unicode and leaves the staged text available`() {
    val requestedText = "tb+usuario@example.com — español 日本語"
    val pasteboardWrites = mutableListOf<Pair<String, String>>()
    val events = mutableListOf<String>()
    var pasteUdid: String? = null

    val result = AxeCli.typeViaPasteboard(
      udid = "SIM-1",
      text = requestedText,
      writePasteboard = { udid, text ->
        events += "stage"
        pasteboardWrites += udid to text
        AxeCli.Result(0, "", "")
      },
      paste = { udid ->
        events += "paste"
        pasteUdid = udid
        AxeCli.Result(0, "", "")
      },
      waitForSettle = {
        events += "settled"
      },
    )

    assertTrue(result.success)
    assertEquals("SIM-1", pasteUdid)
    assertEquals(
      listOf("SIM-1" to requestedText),
      pasteboardWrites,
    )
    assertEquals(listOf("stage", "paste", "settled"), events)
  }

  @Test
  fun `digit-only input uses layout-independent keypad HID codes for protected fields`() {
    assertEquals(listOf(89, 90, 90, 95), AxeCli.keypadDigitKeycodes("1227"))
    assertEquals(listOf(89, 90, 91, 92, 93, 94), AxeCli.keypadDigitKeycodes("123456"))
    assertEquals(
      listOf("key-sequence", "--keycodes", "89,90,90,95", "--udid", "SIM-HID"),
      AxeCli.typeViaKeypadArgs("SIM-HID", listOf(89, 90, 90, 95)).drop(1),
    )
  }

  @Test
  fun `localized input is not representable as keypad events`() {
    assertNull(AxeCli.keypadDigitKeycodes("tb+usuario@example.com"))
    assertNull(AxeCli.keypadDigitKeycodes("español"))
    assertNull(AxeCli.keypadDigitKeycodes(""))
  }

  @Test
  fun `expiry uses keypad but locale-sensitive decimal punctuation does not`() {
    assertEquals(listOf(89, 90, 84, 90, 95), AxeCli.keypadDigitKeycodes("12/27"))
    assertNull(AxeCli.keypadDigitKeycodes("12.50"))
  }

  @Test
  fun `input text holds the settle interval after a failed paste attempt`() {
    var settled = false

    val result = AxeCli.typeViaPasteboard(
      udid = "SIM-PASTE-FAILURE",
      text = "user@example.com",
      writePasteboard = { _, _ -> AxeCli.Result(0, "", "") },
      paste = { AxeCli.Result(1, "", "key-combo failed") },
      waitForSettle = { settled = true },
    )

    assertFalse(result.success)
    assertTrue(settled)
  }

  @Test
  fun `input text reports an interrupted settle and preserves the interrupt`() {
    try {
      val result = AxeCli.typeViaPasteboard(
        udid = "SIM-INTERRUPTED",
        text = "user@example.com",
        writePasteboard = { _, _ -> AxeCli.Result(0, "", "") },
        paste = { AxeCli.Result(0, "", "") },
        waitForSettle = { throw InterruptedException("stop") },
      )

      assertFalse(result.success)
      assertTrue(result.stderr.contains("Interrupted"))
      assertTrue(Thread.currentThread().isInterrupted)
    } finally {
      Thread.interrupted()
    }
  }

  @Test
  fun `input text still settles when paste dispatch throws`() {
    var settled = false

    assertFailsWith<IllegalStateException> {
      AxeCli.typeViaPasteboard(
        udid = "SIM-THROW",
        text = "user@example.com",
        writePasteboard = { _, _ -> AxeCli.Result(0, "", "") },
        paste = { throw IllegalStateException("dispatch failed") },
        waitForSettle = { settled = true },
      )
    }

    assertTrue(settled)
  }

  @Test
  fun `input text does not paste when staging the requested text fails`() {
    var pasted = false

    val result = AxeCli.typeViaPasteboard(
      udid = "SIM-2",
      text = "user@example.com",
      writePasteboard = { _, _ -> AxeCli.Result(1, "", "pbcopy failed") },
      paste = {
        pasted = true
        AxeCli.Result(0, "", "")
      },
    )

    assertFalse(result.success)
    assertFalse(pasted)
  }

  @Test
  fun `input text serializes pasteboard transactions across simulators`() {
    val firstStaged = CountDownLatch(1)
    val releaseFirst = CountDownLatch(1)
    val secondStarted = CountDownLatch(1)
    val secondWrite = CountDownLatch(1)
    val events = Collections.synchronizedList(mutableListOf<String>())
    val executor = Executors.newFixedThreadPool(2)

    val first = executor.submit<AxeCli.Result> {
      AxeCli.withPasteboardLock(AxeCli.TimeoutBudget(5)) {
        AxeCli.typeViaPasteboard(
          udid = "SIM-ONE",
          text = "first",
          writePasteboard = { _, text ->
            events += "write-$text"
            if (text == "first") {
              firstStaged.countDown()
              releaseFirst.await(5, TimeUnit.SECONDS)
            }
            AxeCli.Result(0, "", "")
          },
          paste = {
            events += "paste-first"
            AxeCli.Result(0, "", "")
          },
        )
      }
    }

    assertTrue(firstStaged.await(5, TimeUnit.SECONDS))
    val second = executor.submit<AxeCli.Result> {
      secondStarted.countDown()
      AxeCli.withPasteboardLock(AxeCli.TimeoutBudget(5)) {
        AxeCli.typeViaPasteboard(
          udid = "SIM-TWO",
          text = "second",
          writePasteboard = { _, text ->
            secondWrite.countDown()
            events += "write-$text"
            AxeCli.Result(0, "", "")
          },
          paste = {
            events += "paste-second"
            AxeCli.Result(0, "", "")
          },
        )
      }
    }

    assertTrue(secondStarted.await(5, TimeUnit.SECONDS))
    assertFalse(secondWrite.await(200, TimeUnit.MILLISECONDS))
    releaseFirst.countDown()
    assertTrue(first.get(5, TimeUnit.SECONDS).success)
    assertTrue(second.get(5, TimeUnit.SECONDS).success)
    executor.shutdownNow()

    assertTrue(events.indexOf("write-second") > events.indexOf("paste-first"))
  }

  @Test
  fun `paste command uses the command modifier and V key for the requested simulator`() {
    assertEquals(
      listOf(
        "key-combo",
        "--modifiers",
        "227",
        "--key",
        "25",
        "--udid",
        "SIM-ARGS",
      ),
      AxeCli.pasteFromPasteboardArgs("SIM-ARGS").drop(1),
    )
  }

  @Test
  fun `screenshot goes through simctl, not axe, so it opens no render-server client`() {
    // See AxeCli.screenshot for why `axe screenshot` is avoided.
    assertEquals(
      SimctlCommand.argv("io", "SIM-ARGS", "screenshot", "--type=png", "/tmp/shot.png"),
      AxeCli.screenshotArgs("SIM-ARGS", "/tmp/shot.png"),
    )
  }

  private val refused = AxeCli.Result(22, "", "Cannot choose between 2 displays. Specify one with --display")

  /** The lit screen as a live Duo reports it: the cover (display 1) portrait, the inner one landscape. */
  private fun duoScreen(displayId: Int?) = AxeDisplay(
    role = if (displayId == 1) "outer" else "inner",
    lit = true,
    widthPt = if (displayId == 1) 466.0 else 951.0,
    heightPt = if (displayId == 1) 678.0 else 669.0,
    orientation = if (displayId == 1) "portrait" else "landscape",
    displayId = displayId,
  )

  /** The `simctl` argv a capture of [udid] to [path] makes, naming [display] when given. */
  private fun shot(udid: String, path: String, display: String? = null) =
    SimctlCommand.argv(listOf("io", udid, "screenshot") + listOfNotNull(display) + listOf("--type=png", path))

  @Test
  fun `a screenshot of a two-screen simulator is retried on its lit screen and named from then on`() {
    val calls = mutableListOf<List<String>>()
    val capture = { args: List<String> ->
      calls += args
      if ("--display=1" in args) AxeCli.Result(0, "", "") else refused
    }

    assertEquals(0, AxeCli.screenshotNamingTheScreen("SIM-DUO", "/tmp/a.png", { duoScreen(1) }, capture).exitCode)
    assertEquals(0, AxeCli.screenshotNamingTheScreen("SIM-DUO", "/tmp/b.png", { duoScreen(1) }, capture).exitCode)

    assertEquals(
      listOf(
        shot("SIM-DUO", "/tmp/a.png"),
        shot("SIM-DUO", "/tmp/a.png", "--display=1"),
        shot("SIM-DUO", "/tmp/b.png", "--display=1"),
      ),
      calls,
    )
  }

  @Test
  fun `a Duo's lit screen is read once until the hinge moves`() {
    var reads = 0
    var lit = 1
    val calls = mutableListOf<List<String>>()
    val shoot = { path: String ->
      AxeCli.screenshotNamingTheScreen("SIM-CACHE", path, { reads++; duoScreen(lit) }) { args ->
        calls += args
        if (args.any { it.startsWith("--display=") }) AxeCli.Result(0, "", "") else refused
      }
    }

    shoot("/tmp/1.png")
    shoot("/tmp/2.png")
    assertEquals(1, reads, "captures between hinge moves reuse the lit screen")

    lit = 3
    AxeCli.forgetLitScreen("SIM-CACHE")
    shoot("/tmp/3.png")

    assertEquals(2, reads)
    assertEquals(shot("SIM-CACHE", "/tmp/3.png", "--display=3"), calls.last(), "after the hinge moved, the newly lit screen")
  }

  @Test
  fun `an open Duo is captured on its inner screen`() {
    val calls = mutableListOf<List<String>>()
    val result = AxeCli.screenshotNamingTheScreen("SIM-OPEN", "/tmp/open.png", { duoScreen(3) }) { args ->
      calls += args
      if ("--display=3" in args) AxeCli.Result(0, "", "") else refused
    }

    assertEquals(0, result.exitCode)
    assertEquals(listOf(shot("SIM-OPEN", "/tmp/open.png"), shot("SIM-OPEN", "/tmp/open.png", "--display=3")), calls)
  }

  @Test
  fun `a Duo whose lit screen cannot be read is captured on its cover`() {
    for ((udid, lit) in listOf("SIM-NOAXE" to null, "SIM-NOID" to duoScreen(null))) {
      val calls = mutableListOf<List<String>>()
      val result = AxeCli.screenshotNamingTheScreen(udid, "/tmp/c.png", { lit }) { args ->
        calls += args
        if ("--display=1" in args) AxeCli.Result(0, "", "") else refused
      }
      assertEquals(0, result.exitCode)
      assertEquals(shot(udid, "/tmp/c.png", "--display=1"), calls.last())
    }
  }

  @Test
  fun `a one-screen simulator is captured with the bare call and never asks which screen is lit`() {
    val calls = mutableListOf<List<String>>()
    var asked = false
    val result = AxeCli.screenshotNamingTheScreen("SIM-PHONE", "/tmp/p.png", { asked = true; null }) { args ->
      calls += args
      AxeCli.Result(0, "", "")
    }

    assertEquals(0, result.exitCode)
    assertEquals(listOf(shot("SIM-PHONE", "/tmp/p.png")), calls)
    assertEquals(false, asked)
  }

  @Test
  fun `a failed screenshot of a one-screen simulator is not retried`() {
    val calls = mutableListOf<List<String>>()
    val result = AxeCli.screenshotNamingTheScreen("SIM-ONE", "/tmp/a.png") { args ->
      calls += args
      AxeCli.Result(1, "", "Invalid device: SIM-ONE")
    }
    assertEquals(1, result.exitCode)
    assertEquals(1, calls.size)
  }

  @Test
  fun `select all is Cmd+A, the key-combo UIKit answers by selecting the whole field`() {
    // HID usage 4 is the A key; with Left Command held, a text field selects everything, secure
    // fields included, so one Backspace after it empties the field whatever its length.
    assertEquals(
      listOf("key-combo", "--modifiers", "227", "--key", "4", "--udid", "SIM-ARGS"),
      AxeCli.selectAllArgs("SIM-ARGS").drop(1),
    )
  }

  @Test
  fun `timeout budget rejects work after its deadline without invoking the operation`() {
    var nowNanos = 0L
    var invoked = false
    val budget = AxeCli.TimeoutBudget(timeoutSeconds = 1, nanoTime = { nowNanos })
    nowNanos = TimeUnit.SECONDS.toNanos(2)

    val result = budget.run("simctl pbcopy") {
      invoked = true
      AxeCli.Result(0, "", "")
    }

    assertFalse(result.success)
    assertFalse(invoked)
    assertTrue(result.stderr.contains("exceeded the 1s inputText timeout"))
  }

  @Test
  fun `timeout budget passes millisecond precision instead of rounding up to a second`() {
    var nowNanos = 0L
    var receivedMillis = -1L
    val budget = AxeCli.TimeoutBudget(timeoutSeconds = 1, nanoTime = { nowNanos })
    nowNanos = TimeUnit.MILLISECONDS.toNanos(999)

    val result = budget.run("simctl pbcopy") { remainingMillis ->
      receivedMillis = remainingMillis
      AxeCli.Result(0, "", "")
    }

    assertTrue(result.success)
    assertEquals(1L, receivedMillis)
  }

  @Test
  fun `timeout budget rejects an operation that returns after its deadline`() {
    var nowNanos = 0L
    val budget = AxeCli.TimeoutBudget(timeoutSeconds = 1, nanoTime = { nowNanos })

    val result = budget.run("simctl pbcopy") {
      nowNanos = TimeUnit.SECONDS.toNanos(2)
      AxeCli.Result(0, "", "")
    }

    assertFalse(result.success)
    assertTrue(result.stderr.contains("exceeded the 1s inputText timeout"))
  }

  @Test(timeout = 60_000)
  fun `process timeout includes a stdin writer blocked by pipe backpressure`() {
    val result = AxeCli.runWithTimeoutMillis(
      args = listOf("/bin/sh", "-c", "sleep 30"),
      timeoutMillis = 100,
      stdin = "x".repeat(1024 * 1024),
      timeoutDescription = "blocked stdin",
    )

    assertFalse(result.success)
    assertTrue(result.stderr.contains("blocked stdin timed out after 100ms"))
  }

  @Test
  fun `expired timeout budget does not wait for or enter the pasteboard lock`() {
    var nowNanos = 0L
    var invoked = false
    val budget = AxeCli.TimeoutBudget(timeoutSeconds = 1, nanoTime = { nowNanos })
    nowNanos = TimeUnit.SECONDS.toNanos(2)

    val result = AxeCli.withPasteboardLock(budget) {
      invoked = true
      AxeCli.Result(0, "", "")
    }

    assertFalse(result.success)
    assertFalse(invoked)
    assertTrue(result.stderr.contains("pasteboard lock exceeded the 1s inputText timeout"))
  }

  @Test
  fun `an unanswered version probe is asked again, a definitive answer is not`() {
    // A one-off probe timeout cached for the daemon's life would report a working axe as missing.
    val answers = ArrayDeque(listOf(AxeCli.Availability.UNKNOWN, AxeCli.Availability.AVAILABLE))
    var probes = 0
    val cache = AxeCli.AvailabilityCache { probes++; answers.removeFirst() }

    assertEquals(AxeCli.Availability.UNKNOWN, cache.get())
    assertEquals(AxeCli.Availability.AVAILABLE, cache.get())
    assertEquals(AxeCli.Availability.AVAILABLE, cache.get())
    assertEquals(2, probes)
  }

  @Test
  fun `a missing axe is cached for the run`() {
    var probes = 0
    val cache = AxeCli.AvailabilityCache { probes++; AxeCli.Availability.MISSING }

    repeat(3) { assertEquals(AxeCli.Availability.MISSING, cache.get()) }
    assertEquals(1, probes)
  }

  // --- installing the pinned AXe ---

  private val brew = "/opt/homebrew/bin/axe"
  private val pinned = "/home/.trailblaze/tools/axe/${AxePin.version}/axe"
  private val older = "1.0.0"
  private val newer = "99.0.0"

  /** A host whose axes print [versions] by path for `--version`; [install] stands in for the real installer. */
  private class Host(
    val versions: MutableMap<String, String>,
    var installs: Int = 0,
    val install: Host.() -> AxeInstaller.Outcome,
  ) {
    val logs = mutableListOf<String>()

    fun check(bin: String, axeBinEnv: String? = null) = AxeCli.AvailabilityCheck(
      axeBinEnv = axeBinEnv,
      initialBin = bin,
      exists = { it in versions },
      probeVersion = { versions[it] },
      install = { installs++; install() },
      log = { logs += it },
    )
  }

  private fun installsPinnedAt(path: String): Host.() -> AxeInstaller.Outcome = {
    versions[path] = "axe ${AxePin.version}"
    AxeInstaller.Outcome(File(path), null)
  }

  @Test
  fun `a newer Homebrew AXe is used without an install, with one warning`() {
    val host = Host(mutableMapOf(brew to "axe $newer"), install = installsPinnedAt(pinned))
    val check = host.check(brew)

    repeat(2) { assertEquals(AxeCli.Availability.AVAILABLE, check.check().availability) }

    assertEquals(brew, check.bin)
    assertEquals(0, host.installs)
    assertEquals(
      listOf("⚠️ [AxeCli] Using AXe $newer at $brew: Trailblaze is tested on AXe ${AxePin.version}, not this version."),
      host.logs,
    )
  }

  @Test
  fun `the pinned AXe logs which one runs, with no warning`() {
    val host = Host(mutableMapOf(brew to "axe ${AxePin.version}"), install = installsPinnedAt(pinned))
    val check = host.check(brew)

    repeat(2) { assertEquals(AxeCli.Availability.AVAILABLE, check.check().availability) }

    assertEquals(0, host.installs)
    assertEquals(listOf("[AxeCli] Using AXe ${AxePin.version} at $brew"), host.logs)
  }

  @Test
  fun `an older Homebrew AXe gets the pinned AXe installed, and that one is used`() {
    val host = Host(mutableMapOf(brew to "axe $older"), install = installsPinnedAt(pinned))
    val check = host.check(brew)

    assertEquals(AxeCli.Availability.AVAILABLE, check.check().availability)

    assertEquals(pinned, check.bin)
    assertEquals(1, host.installs)
    assertTrue(host.logs.first().contains("Installing AXe ${AxePin.version} (pinned)"), host.logs.toString())
    assertTrue(host.logs.first().contains("$brew is AXe $older"), host.logs.toString())
    assertEquals("[AxeCli] Using AXe ${AxePin.version} at $pinned", host.logs.last())
  }

  @Test
  fun `a missing axe gets the pinned AXe installed`() {
    val host = Host(mutableMapOf(), install = installsPinnedAt(pinned))
    val check = host.check(pinned)

    assertEquals(AxeCli.Availability.AVAILABLE, check.check().availability)
    assertEquals(pinned, check.bin)
    assertEquals(1, host.installs)
  }

  @Test
  fun `an axe whose version won't parse gets the pinned AXe installed`() {
    val host = Host(mutableMapOf(brew to "axe (development build)"), install = installsPinnedAt(pinned))
    val check = host.check(brew)

    assertEquals(AxeCli.Availability.AVAILABLE, check.check().availability)
    assertEquals(pinned, check.bin)
    assertEquals(1, host.installs)
  }

  @Test
  fun `a failed install refuses with the installer's error, and is not tried again`() {
    val error = "ERROR: the AXe ${AxePin.version} download does not match its pinned checksum."
    val host = Host(mutableMapOf(brew to "axe $older"), install = { AxeInstaller.Outcome(null, error) })
    val check = host.check(brew)

    val first = check.check()
    val again = check.check()

    assertEquals(AxeCli.Availability.WRONG_VERSION, first.availability)
    assertTrue(first.message!!.contains("$brew is AXe $older"), first.message)
    assertTrue(first.message!!.contains("Installing it automatically failed: $error"), first.message)
    assertEquals(first, again)
    assertEquals(brew, check.bin)
    assertEquals(1, host.installs)
  }

  @Test
  fun `an older or missing axe that AXE_BIN chose is refused, never installed over`() {
    val host = Host(mutableMapOf(brew to "axe $older"), install = installsPinnedAt(pinned))
    val older = host.check(brew, axeBinEnv = brew).check()
    val missing = host.check("/custom/axe", axeBinEnv = "/custom/axe").check()

    assertEquals(AxeCli.Availability.WRONG_VERSION, older.availability)
    assertEquals(AxeCli.Availability.MISSING, missing.availability)
    assertEquals(0, host.installs)
  }

  @Test
  fun `a newer axe that AXE_BIN chose is used`() {
    val host = Host(mutableMapOf("/custom/axe" to "axe $newer"), install = installsPinnedAt(pinned))
    val check = host.check("/custom/axe", axeBinEnv = "/custom/axe")

    assertEquals(AxeCli.Availability.AVAILABLE, check.check().availability)
    assertEquals("/custom/axe", check.bin)
    assertEquals(0, host.installs)
  }

  @Test
  fun `checks during an install all get the AXe it installed, and it runs once`() {
    val installing = CountDownLatch(1)
    val release = CountDownLatch(1)
    val host = Host(Collections.synchronizedMap(mutableMapOf())) {
      installing.countDown()
      release.await(5, TimeUnit.SECONDS)
      installsPinnedAt(pinned).invoke(this)
    }
    val check = host.check(pinned)
    val pool = Executors.newFixedThreadPool(3)
    try {
      val first = pool.submit<AxeCli.AvailabilityCheck.Answer> { check.check() }
      assertTrue(installing.await(5, TimeUnit.SECONDS))
      val waiting = List(2) { pool.submit<AxeCli.AvailabilityCheck.Answer> { check.check() } }
      release.countDown()

      (waiting + first).forEach { assertEquals(AxeCli.Availability.AVAILABLE, it.get(5, TimeUnit.SECONDS).availability) }
      assertEquals(1, host.installs)
    } finally {
      pool.shutdownNow()
    }
  }

  // --- checking without installing (the Maestro overlay and dual-tree capture) ---

  @Test
  fun `a check that never installs leaves a missing AXe alone, and the connect still installs it`() {
    val host = Host(mutableMapOf(), install = installsPinnedAt(pinned))
    val check = host.check(pinned)

    repeat(2) { assertEquals(AxeCli.Availability.MISSING, check.peek()) }
    assertEquals(0, host.installs)

    assertEquals(AxeCli.Availability.AVAILABLE, check.check().availability)
    assertEquals(1, host.installs)
    assertEquals(AxeCli.Availability.AVAILABLE, check.peek())
  }

  @Test
  fun `a check that never installs sees the AXe an install put in place of an older one`() {
    val host = Host(mutableMapOf(brew to "axe $older"), install = installsPinnedAt(pinned))
    val check = host.check(brew)

    assertEquals(AxeCli.Availability.WRONG_VERSION, check.peek())
    assertEquals(AxeCli.Availability.AVAILABLE, check.check().availability)
    assertEquals(AxeCli.Availability.AVAILABLE, check.peek())
  }

  @Test
  fun `a check that never installs answers at once while an install runs`() {
    val installing = CountDownLatch(1)
    val release = CountDownLatch(1)
    val host = Host(Collections.synchronizedMap(mutableMapOf())) {
      installing.countDown()
      release.await(5, TimeUnit.SECONDS)
      installsPinnedAt(pinned).invoke(this)
    }
    val check = host.check(pinned)
    val pool = Executors.newFixedThreadPool(2)
    try {
      val connect = pool.submit<AxeCli.AvailabilityCheck.Answer> { check.check() }
      assertTrue(installing.await(5, TimeUnit.SECONDS))

      assertEquals(AxeCli.Availability.MISSING, pool.submit<AxeCli.Availability> { check.peek() }.get(1, TimeUnit.SECONDS))

      release.countDown()
      assertEquals(AxeCli.Availability.AVAILABLE, connect.get(5, TimeUnit.SECONDS).availability)
      assertEquals(1, host.installs)
    } finally {
      pool.shutdownNow()
    }
  }

  @Test
  fun `a fact read from the old axe's help is asked again of the axe an install put in its place`() {
    val help = mapOf(brew to "describe-ui [--udid <udid>]", pinned to "describe-ui [--udid <udid>] [--include-web-content]")
    var asked = 0
    val webContent = AxeCli.PerBinary { bin -> asked++; help.getValue(bin).contains("--include-web-content") }

    assertEquals(false, webContent.get(brew))
    assertEquals(true, webContent.get(pinned))
    assertEquals(true, webContent.get(pinned))
    assertEquals(2, asked)
  }

  @Test
  fun `no answer while AXe is missing is asked again once AXe is installed at that same path`() {
    val installed = mutableMapOf<String, String>()
    val webContent = AxeCli.PerBinary { bin -> installed[bin]?.contains("--include-web-content") }

    assertNull(webContent.get(pinned))
    installed[pinned] = "describe-ui [--include-web-content]"
    assertEquals(true, webContent.get(pinned))
  }

  // --- multiTapXy ---

  @Test
  fun `a double-tap is one batch session with a tap step per tap, settling only after the last`() {
    val args = AxeCli.multiTapArgs("UDID", x = 100, y = 65, count = 2, postDelaySeconds = 0.3)

    assertEquals(
      listOf(
        "batch",
        "--step", "tap -x 100 -y 65 --post-delay 0.0",
        "--step", "tap -x 100 -y 65 --post-delay 0.3",
        "--udid", "UDID",
      ),
      args.drop(1), // the axe binary path varies by machine
    )
  }

  @Test
  fun `a single tap is not a multi-tap`() {
    assertFailsWith<IllegalArgumentException> { AxeCli.multiTapArgs("UDID", 1, 2, count = 1) }
  }
}
