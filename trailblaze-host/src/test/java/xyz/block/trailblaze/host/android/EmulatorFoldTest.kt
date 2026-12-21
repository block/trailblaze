package xyz.block.trailblaze.host.android

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import xyz.block.trailblaze.exception.TrailblazeException
import xyz.block.trailblaze.host.axe.FoldState
import xyz.block.trailblaze.host.axe.SimulatorFold.Outcome
import xyz.block.trailblaze.host.ios.SetFoldTrailblazeTool
import xyz.block.trailblaze.mobile.tools.SetOrientationTrailblazeTool

/** Folding an Android emulator: what it asks the emulator, and what it reports back. */
class EmulatorFoldTest {

  /** `cmd device_state print-states` on the Pixel 9 Pro Fold emulator (API 35). */
  private val foldableStates = """
    Supported states: [
      DeviceState{identifier=0, name='CLOSED', app_accessible=true, cancel_when_requester_not_on_top=false},
      DeviceState{identifier=1, name='HALF_OPENED', app_accessible=true, cancel_when_requester_not_on_top=false},
      DeviceState{identifier=2, name='OPENED', app_accessible=true, cancel_when_requester_not_on_top=false},
      DeviceState{identifier=3, name='REAR_DISPLAY_MODE', app_accessible=true, cancel_when_requester_not_on_top=false},
    ]
  """.trimIndent()

  /**
   * An emulator whose state follows the posture it is given, after [lag] polls, and whose display
   * follows the state after [displayLag] more `wm size` reads ([switchesDisplay] false: never).
   */
  private class FakeEmulator(
    val states: String,
    var current: Int = 0,
    val lag: Int = 0,
    val answer: String = "OK",
    val qemu: String = "1",
    val displayLag: Int = 0,
    val switchesDisplay: Boolean = true,
    val screenRotation: Int? = null,
  ) : EmulatorFold.Adb {
    val postures = mutableListOf<String>()
    val tilts = mutableListOf<String>()
    private var pending: Int? = null
    private var polls = 0
    var displayed = current
    private var displayReads = 0

    val coverLit get() = displayed == 0

    override fun shell(serial: String, command: String): String = when (command) {
      "cmd device_state print-states" -> states
      "cmd device_state print-state" -> {
        pending?.let { if (polls++ >= lag) current = it }
        "$current\n"
      }
      "getprop ro.boot.qemu" -> "$qemu\n"
      "dumpsys window displays" -> screenRotation?.let { "  mCurrentRotation=ROTATION_${it * 90}\n" } ?: error("no window manager")
      "wm size" -> {
        if (switchesDisplay && displayed != current && displayReads++ >= displayLag) displayed = current
        if (!switchesDisplay || displayed == 0) "Physical size: 1080x2424\n" else "Physical size: 2076x2152\n"
      }
      else -> error("unexpected shell $command")
    }

    override fun emu(serial: String, args: List<String>): String {
      if (args.first() == "sensor") {
        tilts += args.last()
        return "OK\n"
      }
      postures += args.joinToString(" ")
      if (answer == "OK") pending = args.last().toInt() - 1
      return "$answer\n"
    }

    override fun pause(millis: Long) {}
  }

  @Test
  fun `each fold state is its own posture, confirmed by the device state`() {
    val expected = mapOf(FoldState.CLOSED to "posture 1", FoldState.TABLETOP to "posture 2", FoldState.OPEN to "posture 3")
    expected.forEach { (state, posture) ->
      val emulator = FakeEmulator(foldableStates, lag = 2)

      val outcome = EmulatorFold.set("emulator-5570", state, emulator)

      assertIs<Outcome.Done>(outcome, state.name)
      assertEquals(listOf(posture), emulator.postures)
    }
  }

  @Test
  fun `a phone with no hinge does not fold and nothing is asked of the emulator`() {
    val emulator = FakeEmulator("Supported states: [\n  DeviceState{identifier=0, name='DEFAULT', app_accessible=true},\n]")

    val outcome = EmulatorFold.set("emulator-5554", FoldState.OPEN, emulator)

    assertIs<Outcome.DoesNotFold>(outcome)
    assertEquals(emptyList(), emulator.postures)
  }

  @Test
  fun `a foldable with no half-open state says so for TABLETOP rather than faking it`() {
    val emulator = FakeEmulator(foldableStates.lines().filterNot { "HALF_OPENED" in it }.joinToString("\n"))

    val outcome = EmulatorFold.set("emulator-5570", FoldState.TABLETOP, emulator)

    assertIs<Outcome.DoesNotFold>(outcome)
    assertTrue("half open" in outcome.message, outcome.message)
    assertEquals(emptyList(), emulator.postures)
  }

  @Test
  fun `a physical foldable is refused by the console it does not have, so it is folded by hand`() {
    val phone = FakeEmulator(foldableStates, answer = "error: no emulator detected")

    val outcome = EmulatorFold.set("R5CT1234ABC", FoldState.OPEN, phone)

    assertIs<Outcome.Failed>(outcome)
    assertTrue("by hand" in outcome.message && "no emulator detected" in outcome.message, outcome.message)
  }

  @Test
  fun `an emulator attached over TCP has no console to fold it, and is told how to attach it`() {
    // adb finds an emulator's console from its emulator-<port> serial only.
    val emulator = FakeEmulator(foldableStates, answer = "error: no emulator detected")

    val outcome = EmulatorFold.set("127.0.0.1:5555", FoldState.OPEN, emulator)

    assertIs<Outcome.Failed>(outcome)
    assertTrue("emulator-<port> serial" in outcome.message, outcome.message)
  }

  @Test
  fun `a posture the emulator refuses, or one Android never reaches, fails`() {
    val refused = EmulatorFold.set("emulator-5570", FoldState.OPEN, FakeEmulator(foldableStates, answer = "KO: bad posture"))
    val stuck = EmulatorFold.set("emulator-5570", FoldState.OPEN, FakeEmulator(foldableStates, lag = 1_000))

    assertIs<Outcome.Failed>(refused)
    assertTrue("KO: bad posture" in refused.message, refused.message)
    assertIs<Outcome.Failed>(stuck)
    assertTrue("stayed CLOSED instead of OPENED" in stuck.message, stuck.message)
  }

  @Test
  fun `the current state reads as a bare id or a DeviceState`() {
    assertEquals(1, EmulatorFold.parseCurrent("1\n"))
    assertEquals(2, EmulatorFold.parseCurrent("DeviceState{identifier=2, name='OPENED', app_accessible=true}"))
  }

  @Test
  fun `a session starts an open foldable emulator closed on its cover`() {
    val emulator = FakeEmulator(foldableStates, current = 2)

    assertIs<Outcome.Done>(EmulatorFold.closeForSessionStart("emulator-5570", emulator))
    assertEquals(listOf("posture 1"), emulator.postures)
    assertEquals(0, emulator.current)
  }

  @Test
  fun `a close is done only once the cover screen is the one Android draws on`() {
    // Android reports CLOSED before it moves the display, so a classification read then would
    // measure the inner screen.
    val emulator = FakeEmulator(foldableStates, current = 2, displayLag = 3)

    assertIs<Outcome.Done>(EmulatorFold.closeForSessionStart("emulator-5570", emulator))
    assertTrue(emulator.coverLit)
  }

  @Test
  fun `a foldable whose screens are the same size still folds`() {
    val emulator = FakeEmulator(foldableStates, current = 2, switchesDisplay = false)

    assertIs<Outcome.Done>(EmulatorFold.set("emulator-5570", FoldState.CLOSED, emulator))
    assertEquals(0, emulator.current)
  }

  @Test
  fun `a foldable already closed starts as it is, its sensor upright`() {
    val emulator = FakeEmulator(foldableStates, current = 0)

    assertNull(EmulatorFold.closeForSessionStart("emulator-5570", emulator))
    assertEquals(emptyList(), emulator.postures)
    // A session that opens it later starts on an upright inner screen, whatever the last one left.
    assertEquals(listOf(EmulatorFold.gravityFor(0)), emulator.tilts)
  }

  @Test
  fun `only a turn tilts the sensor, to the rotation the device turns to`() {
    val turns = SetOrientationTrailblazeTool.Orientation.entries.associate { it to EmulatorFold.rotationOf(SetOrientationTrailblazeTool(it)) }
    assertEquals(
      mapOf(
        SetOrientationTrailblazeTool.Orientation.PORTRAIT to 0,
        SetOrientationTrailblazeTool.Orientation.LANDSCAPE_LEFT to 1,
        SetOrientationTrailblazeTool.Orientation.UPSIDE_DOWN to 2,
        SetOrientationTrailblazeTool.Orientation.LANDSCAPE_RIGHT to 3,
      ),
      turns,
    )
    assertNull(EmulatorFold.rotationOf(SetFoldTrailblazeTool(FoldState.OPEN)))
  }

  @Test
  fun `a fold tilts the sensor back to the way the screen is turned`() {
    // The emulator resets its accelerometer upright on every posture; a landscape screen keeps its turn.
    val emulator = FakeEmulator(foldableStates, current = 2, screenRotation = 1)

    assertIs<Outcome.Done>(EmulatorFold.set("emulator-5570", FoldState.TABLETOP, emulator))
    assertEquals(listOf("posture 2"), emulator.postures)
    assertEquals(listOf(EmulatorFold.gravityFor(1)), emulator.tilts)
    assertEquals(1, EmulatorFold.windowRotation("    mCurrentRotation=ROTATION_90\n"))
  }

  @Test
  fun `each turn tilts gravity onto the sensor axis that points down`() {
    // Measured on the Pixel 9 Pro Fold emulator's open screen: each tilt lands on its rotation.
    assertEquals(
      listOf("0:9.80665:0", "9.80665:0:0", "0:-9.80665:0", "-9.80665:0:0"),
      (0..3).map(EmulatorFold::gravityFor),
    )
    val emulator = FakeEmulator(foldableStates)
    EmulatorFold.tilt("emulator-5570", 1, emulator)
    assertEquals(listOf("9.80665:0:0"), emulator.tilts)
  }

  @Test
  fun `an open foldable whose emulator property cannot be read fails rather than starting open`() {
    val emulator = object : EmulatorFold.Adb {
      override fun shell(serial: String, command: String): String = when (command) {
        "cmd device_state print-states" -> foldableStates
        "cmd device_state print-state" -> "2\n"
        else -> error("adb: device offline")
      }
      override fun emu(serial: String, args: List<String>): String = error("must not fold")
    }

    val outcome = EmulatorFold.closeForSessionStart("emulator-5570", emulator)

    assertIs<Outcome.Failed>(outcome)
    assertTrue("device offline" in outcome.message, outcome.message)
  }

  @Test
  fun `a session on a device that does not fold changes nothing`() {
    val phone = FakeEmulator("Supported states: [DeviceState{identifier=0, name='DEFAULT', app_accessible=true}]")
    assertNull(EmulatorFold.closeForSessionStart("emulator-5554", phone))
    assertEquals(emptyList(), phone.postures)

    // An Android with no device states at all fails the query.
    val older = object : EmulatorFold.Adb {
      override fun shell(serial: String, command: String): String = error("Can't find service: device_state")
      override fun emu(serial: String, args: List<String>): String = error("must not fold")
    }
    assertNull(EmulatorFold.closeForSessionStart("emulator-5554", older))
  }

  @Test
  fun `an open physical foldable starts as it is, since only a hand folds it`() {
    val phone = FakeEmulator(foldableStates, current = 2, qemu = "")

    assertNull(EmulatorFold.closeForSessionStart("2B061FDH200123", phone))
    assertEquals(emptyList(), phone.postures)
    assertEquals(emptyList(), phone.tilts)
  }

  @Test
  fun `an emulator that cannot be closed stops the run and says why`() {
    startEmulatorFoldableClosed("emulator-5570") { null }
    startEmulatorFoldableClosed("emulator-5570") { Outcome.Done("closed") }

    val failure = assertFailsWith<TrailblazeException> {
      startEmulatorFoldableClosed("emulator-5570", "'phone'") { Outcome.Failed("Android stayed OPENED") }
    }
    assertTrue("Android stayed OPENED" in failure.message.orEmpty(), failure.message)
    assertTrue("'phone' (emulator-5570)" in failure.message.orEmpty(), failure.message)
  }
}
