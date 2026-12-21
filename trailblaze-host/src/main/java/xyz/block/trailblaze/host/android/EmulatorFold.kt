package xyz.block.trailblaze.host.android

import java.util.concurrent.TimeUnit
import xyz.block.trailblaze.cli.DeviceClassifierResolver
import xyz.block.trailblaze.devices.TrailblazeDeviceId
import xyz.block.trailblaze.devices.TrailblazeDevicePlatform
import xyz.block.trailblaze.exception.TrailblazeException
import xyz.block.trailblaze.host.axe.FoldState
import xyz.block.trailblaze.host.axe.SimulatorFold.Outcome
import xyz.block.trailblaze.mobile.tools.SetOrientationTrailblazeTool
import xyz.block.trailblaze.toolcalls.TrailblazeTool
import xyz.block.trailblaze.util.AdbPathResolver
import xyz.block.trailblaze.util.AndroidHostAdbUtils
import xyz.block.trailblaze.util.Console

/**
 * Folds a foldable Android emulator: moves its hinge with the emulator console's `posture`
 * command (`adb emu posture <n>`), then waits for Android's device state to say it got there.
 *
 * | [FoldState] | `adb emu posture` | `cmd device_state` | Lit display        |
 * |-------------|-------------------|--------------------|--------------------|
 * | CLOSED      | 1                 | CLOSED             | cover              |
 * | TABLETOP    | 2 (half open)     | HALF_OPENED        | inner, hinge at 90 |
 * | OPEN        | 3                 | OPENED             | inner, flat        |
 *
 * Android keeps one logical display (0) and swaps the physical screen behind it, so screenshots,
 * the view hierarchy and the scrcpy video follow the lit screen with no display id of their own;
 * the app gets a configuration change, as for a turn.
 *
 * Only an emulator's hinge can be moved from the host: a physical foldable has no emulator console
 * to take the posture, and is folded by hand. A
 * device whose `cmd device_state print-states` lists no CLOSED and OPENED states has no hinge, and
 * one with no HALF_OPENED state cannot stand half open; both are said, not faked.
 */
object EmulatorFold {

  /** The calls a fold needs, so tests run it without an emulator. */
  internal interface Adb {
    /** Output of `adb -s <serial> shell <command>`. */
    fun shell(serial: String, command: String): String

    /** Output of `adb -s <serial> emu <args>`; the console answers `OK` or `KO: <why>`. */
    fun emu(serial: String, args: List<String>): String

    /** Waits between polls of the device state; tests skip the wait. */
    fun pause(millis: Long) = Thread.sleep(millis)
  }

  private val realAdb = object : Adb {
    override fun shell(serial: String, command: String): String =
      // Checked, so a query that fails is reported as a failure, not read as "no fold states".
      AndroidHostAdbUtils.execAdbShellCommandChecked(
        TrailblazeDeviceId(serial, TrailblazeDevicePlatform.ANDROID),
        command.split(' '),
        SHELL_TIMEOUT_MS,
      )

    override fun emu(serial: String, args: List<String>): String {
      val process = ProcessBuilder(listOf(AdbPathResolver.ADB_COMMAND, "-s", serial, "emu") + args)
        .redirectErrorStream(true)
        .start()
      if (!process.waitFor(EMU_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
        process.destroyForcibly()
        return "KO: adb emu ${args.joinToString(" ")} did not answer in ${EMU_TIMEOUT_SECONDS}s"
      }
      return process.inputStream.bufferedReader().readText()
    }
  }

  /** Moves emulator [serial]'s hinge to [state] and confirms Android reached it. */
  fun set(serial: String, state: FoldState): Outcome = set(serial, state, realAdb)

  internal fun set(serial: String, state: FoldState, adb: Adb): Outcome = try {
    move(serial, state, adb)
  } catch (e: Exception) {
    Outcome.Failed("Could not fold $serial to $state: ${e.message}")
  }

  /**
   * Closes a foldable emulator onto its cover screen, whatever the last session left open, so a
   * session starts on the phone-sized screen it is classified and recorded by. Done only when it
   * moved the hinge. Null, changing nothing, for a foldable already closed, for a device that does
   * not fold (an Android without device states included, at the cost of one shell call) and for a
   * physical foldable, whose hinge only moves by hand. Failed when the emulator cannot be told apart
   * from a physical phone, or will not close.
   */
  fun closeForSessionStart(serial: String): Outcome? = closeForSessionStart(serial, realAdb)

  internal fun closeForSessionStart(serial: String, adb: Adb): Outcome? {
    val states = runCatching { parseStates(adb.shell(serial, "cmd device_state print-states")) }.getOrNull()
    if (states == null || CLOSED !in states || OPENED !in states) return null
    // The open screens follow the sensor (see [tilt]), so a session that opens the phone starts upright
    // whichever way the last session left it.
    if (serial.startsWith(EMULATOR_SERIAL_PREFIX)) tilt(serial, rotation = 0, adb)
    val now = runCatching { parseCurrent(adb.shell(serial, "cmd device_state print-state")) }.getOrNull()
    if (now == states[CLOSED]) return null
    // A failed read is not a physical phone: starting it open would replay phone recordings on the
    // inner screen.
    val qemu = try {
      adb.shell(serial, "getprop $EMULATOR_PROP").trim()
    } catch (e: Exception) {
      return Outcome.Failed("Could not tell whether foldable $serial is an emulator: ${e.message}")
    }
    if (qemu != "1") {
      Console.log("[fold] $serial is an open physical foldable; it starts as it is, folded only by hand.")
      return null
    }
    Console.log("[fold] Emulator $serial is not closed on its cover screen; closing the hinge.")
    return set(serial, FoldState.CLOSED, adb)
  }

  /**
   * Tilts emulator [serial]'s accelerometer to match a turn to [rotation] (0 upright, 1 the top
   * turned left, 2 upside down, 3 the top turned right). An open foldable emulator's screen
   * auto-rotates whatever lock is written: two parts of Android keep rewriting its per-fold-state
   * rotation lock (`device_state_rotation_lock`) back to auto-rotate, in two different formats. So
   * on that screen only the sensor turns it. A locked screen ignores the sensor, so tilting it costs
   * nothing on any other emulator. Only an `emulator-<port>` serial reaches the console; a serial
   * that does not is left alone, and the turn on the device says whether the screen moved.
   */
  fun tilt(serial: String, rotation: Int) {
    if (serial.startsWith(EMULATOR_SERIAL_PREFIX)) tilt(serial, rotation, realAdb)
  }

  /**
   * Tilts the sensor before a `mobile_setOrientation` reaches an Android device, wherever the host
   * sends it from: the trail runner's host agent and the MCP bridge's direct tool calls alike. Any
   * other tool, or a device that is not an Android emulator, is left alone.
   */
  fun tiltFor(tool: TrailblazeTool, device: TrailblazeDeviceId) {
    val rotation = rotationOf(tool) ?: return
    if (device.trailblazeDevicePlatform == TrailblazeDevicePlatform.ANDROID) tilt(device.instanceId, rotation)
  }

  /** The rotation a `mobile_setOrientation` turns to, numbered as the on-device turn numbers it; null for any other tool. */
  internal fun rotationOf(tool: TrailblazeTool): Int? = when ((tool as? SetOrientationTrailblazeTool)?.orientation) {
    null -> null
    SetOrientationTrailblazeTool.Orientation.PORTRAIT -> 0
    SetOrientationTrailblazeTool.Orientation.LANDSCAPE_LEFT -> 1
    SetOrientationTrailblazeTool.Orientation.UPSIDE_DOWN -> 2
    SetOrientationTrailblazeTool.Orientation.LANDSCAPE_RIGHT -> 3
  }

  internal fun tilt(serial: String, rotation: Int, adb: Adb) {
    val answer = runCatching { adb.emu(serial, listOf("sensor", "set", "acceleration", gravityFor(rotation))) }
      .getOrElse { it.message.orEmpty() }
    if (!answer.lines().any { it.trim() == "OK" }) {
      Console.log("[fold] Could not tilt $serial's sensor for rotation $rotation: ${answer.trim().ifEmpty { "no answer" }}")
    }
  }

  /** The default display's rotation (0 to 3) in `dumpsys window displays`, as the on-device turn reads it. */
  internal fun windowRotation(dump: String): Int? =
    WINDOW_ROTATION.find(dump)?.groupValues?.get(1)?.toInt()?.div(90)

  /** Earth's gravity along the sensor axis that points down when the screen is at [rotation]. */
  internal fun gravityFor(rotation: Int): String = when (rotation.mod(4)) {
    0 -> "0:$GRAVITY:0"
    1 -> "$GRAVITY:0:0"
    2 -> "0:-$GRAVITY:0"
    else -> "-$GRAVITY:0:0"
  }

  private fun move(serial: String, state: FoldState, adb: Adb): Outcome {
    val states = parseStates(adb.shell(serial, "cmd device_state print-states"))
    if (CLOSED !in states || OPENED !in states) {
      return Outcome.DoesNotFold("This Android device does not fold: it reports no CLOSED and OPENED device states.")
    }
    val target = deviceStateOf(state)
    val targetId = states[target]
      ?: return Outcome.DoesNotFold("This foldable cannot stand half open: it reports no $HALF_OPENED device state.")
    // Android reaches the new device state before it moves the display to the screen that state
    // lights, so a fold between the cover and the inner screen also waits for the display size to
    // change: whatever reads the screen next (the host's classification, the next tap) reads the
    // lit one.
    val before = runCatching { parseCurrent(adb.shell(serial, "cmd device_state print-state")) }.getOrNull()
    val sizeBefore = if (before != null && (before == states[CLOSED]) != (target == CLOSED)) displaySize(serial, adb) else null
    // The emulator puts its accelerometer back upright on every posture, whichever way the screen is
    // turned. Tilted back to the screen's rotation, the sensor neither swings an open screen upright
    // on its own nor leaves the next turn upright with nothing to change.
    val rotation = if (serial.startsWith(EMULATOR_SERIAL_PREFIX)) {
      runCatching { windowRotation(adb.shell(serial, "dumpsys window displays")) }.getOrNull()
    } else {
      null
    }
    val answer = adb.emu(serial, listOf("posture", postureOf(state).toString())).trim()
    if (answer.lines().any { it.trim() == "OK" } && rotation != null) tilt(serial, rotation, adb)
    if (!answer.lines().any { it.trim() == "OK" }) {
      return Outcome.Failed(
        "The emulator console did not take posture ${postureOf(state)} for $state: ${answer.ifEmpty { "no answer" }}. " +
          "The hinge moves only through an emulator's console, which adb reaches from an emulator-<port> serial, " +
            "not one attached over TCP; a physical foldable is folded by hand.",
      )
    }
    var now: Int? = null
    repeat(POLLS) { poll ->
      now = parseCurrent(adb.shell(serial, "cmd device_state print-state"))
      if (now == targetId) {
        if (sizeBefore != null) awaitDisplaySwitch(serial, state, sizeBefore, adb)
        return Outcome.Done("Hinge $state: Android is $target, the ${litOf(state)} screen is lit.")
      }
      if (poll < POLLS - 1) adb.pause(POLL_MS)
    }
    val reached = states.entries.firstOrNull { it.value == now }?.key ?: now?.toString() ?: "unknown"
    return Outcome.Failed("The emulator took posture ${postureOf(state)}, but Android stayed $reached instead of $target.")
  }

  /**
   * Waits for `wm size` to move off [sizeBefore]. A foldable whose screens are the same size never
   * changes it, so running out of time is logged, not failed: the device state already moved.
   */
  private fun awaitDisplaySwitch(serial: String, state: FoldState, sizeBefore: String, adb: Adb) {
    repeat(POLLS) { poll ->
      val size = displaySize(serial, adb) ?: return
      if (size != sizeBefore) return
      if (poll < POLLS - 1) adb.pause(POLL_MS)
    }
    Console.log("[fold] $serial is $state, but its display size stayed ${sizeBefore.lines().first()}.")
  }

  private fun displaySize(serial: String, adb: Adb): String? =
    runCatching { adb.shell(serial, "wm size").trim() }.getOrNull()?.takeIf { it.isNotEmpty() }

  /** `DeviceState{identifier=1, name='HALF_OPENED', ...}` lines, by name. */
  internal fun parseStates(output: String): Map<String, Int> =
    STATE_LINE.findAll(output).associate { it.groupValues[2] to it.groupValues[1].toInt() }

  /** The state id `print-state` prints: a bare number, or a `DeviceState{identifier=n, ...}`. */
  internal fun parseCurrent(output: String): Int? =
    STATE_LINE.find(output)?.groupValues?.get(1)?.toIntOrNull() ?: output.trim().toIntOrNull()

  private fun postureOf(state: FoldState) = when (state) {
    FoldState.CLOSED -> 1
    FoldState.TABLETOP -> 2
    FoldState.OPEN -> 3
  }

  private fun deviceStateOf(state: FoldState) = when (state) {
    FoldState.CLOSED -> CLOSED
    FoldState.TABLETOP -> HALF_OPENED
    FoldState.OPEN -> OPENED
  }

  private fun litOf(state: FoldState) = if (state == FoldState.CLOSED) "cover" else "inner"

  private const val CLOSED = "CLOSED"
  private const val HALF_OPENED = "HALF_OPENED"
  private const val OPENED = "OPENED"
  private const val EMULATOR_PROP = "ro.boot.qemu"
  private const val EMULATOR_SERIAL_PREFIX = "emulator-"
  private const val GRAVITY = "9.80665"
  private const val SHELL_TIMEOUT_MS = 15_000L
  private const val EMU_TIMEOUT_SECONDS = 15L
  private const val POLLS = 20
  private const val POLL_MS = 250L
  private val WINDOW_ROTATION = Regex("""mCurrentRotation=ROTATION_(0|90|180|270)\b""")
  private val STATE_LINE = Regex("""identifier=(\d+),\s*name='([A-Z_]+)'""")
}

/**
 * Closes a foldable Android emulator before a run classifies or connects to it, so the screen the
 * run measures, the classifier it reads and the video it records are the cover's: the same start as
 * an iPhone Duo's (see `startFoldableClosed`). Runs for every Android device a run connects, launch
 * device and companions alike; any other device costs one shell call. A close that moved the hinge
 * drops the host's cached classification of the device, which was read from the screen it left.
 *
 * An emulator that cannot be closed fails the run with the reason, rather than replaying phone
 * recordings on its inner screen.
 */
internal fun startEmulatorFoldableClosed(
  serial: String,
  label: String = serial,
  close: (serial: String) -> Outcome? = EmulatorFold::closeForSessionStart,
) {
  when (val outcome = close(serial)) {
    is Outcome.Failed -> throw TrailblazeException(
      "Could not close $label${if (label == serial) "" else " ($serial)"} before the session: ${outcome.message}",
    )
    is Outcome.Done -> DeviceClassifierResolver.forget(TrailblazeDevicePlatform.ANDROID, serial)
    else -> Unit
  }
}
