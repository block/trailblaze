package xyz.block.trailblaze.host.ios

import ai.koog.agents.core.tools.annotations.LLMDescription
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import xyz.block.trailblaze.device.DeviceScreenChanges
import xyz.block.trailblaze.devices.TrailblazeDeviceInfo
import xyz.block.trailblaze.devices.TrailblazeDevicePlatform
import xyz.block.trailblaze.devices.TrailblazeDriverType
import xyz.block.trailblaze.host.android.EmulatorFold
import xyz.block.trailblaze.host.axe.FoldState
import xyz.block.trailblaze.host.axe.SimulatorFold
import xyz.block.trailblaze.toolcalls.HostLocalExecutableTrailblazeTool
import xyz.block.trailblaze.toolcalls.ToolAvailabilityMessages
import xyz.block.trailblaze.toolcalls.TrailblazeToolClass
import xyz.block.trailblaze.toolcalls.TrailblazeToolExecutionContext
import xyz.block.trailblaze.toolcalls.TrailblazeToolResult

/**
 * Folds or unfolds an iPhone Duo simulator or a foldable Android emulator, and keeps it there until
 * the next `mobile_setFold`.
 *
 * ```yaml
 * - mobile_setFold:
 *     state: OPEN
 * ```
 *
 * Runs `axe hinge set` through [SimulatorFold], then checks the screen that should be lit is lit,
 * and signals [DeviceScreenChanges] so the next capture is read at the new screen's size. An Android
 * emulator folds through [EmulatorFold] (`adb emu posture`). A device with one screen and web have
 * nothing to fold, and the tool says so rather than reporting a fold that never happened.
 *
 * Under IOS_AXE, screenshots and the view hierarchy follow the lit screen. Under
 * [TrailblazeDriverType.IOS_HOST], whose XCUITest runner only taps the cover screen, the inner screen
 * is tapped and captured through AXe (see `InnerScreenIosDriver`). The simctl video follows the lit
 * screen under both (a new piece per screen). Every iOS session starts closed (see
 * [SimulatorFold.closeForSessionStart]). After unfolding, the home screen's icon positions do not
 * match what it draws: reopen an app with `launchApp` and its bundle id, not by tapping its icon.
 */
@Serializable
@TrailblazeToolClass(name = "mobile_setFold", requiresHost = true)
@LLMDescription(
  "Move a foldable's hinge (an iPhone Duo simulator or a foldable Android emulator) to CLOSED " +
    "(cover screen lit), TABLETOP (half open) or OPEN (inner screen lit). The app moves to the lit " +
    "screen. On an iPhone Duo, after unfolding, reopen an app by launching its bundle id, not by " +
    "tapping its home-screen icon.",
)
data class SetFoldTrailblazeTool(
  val state: FoldState,
) : HostLocalExecutableTrailblazeTool {

  override val advertisedToolName: String
    get() = "mobile_setFold"

  override suspend fun execute(toolExecutionContext: TrailblazeToolExecutionContext): TrailblazeToolResult {
    val deviceInfo = toolExecutionContext.trailblazeDeviceInfo
    return if (deviceInfo.platform == TrailblazeDevicePlatform.ANDROID) {
      executeAndroid(deviceInfo, EmulatorFold::set)
    } else {
      execute(deviceInfo, SimulatorFold::set)
    }
  }

  /** The Android fold, with the hinge move [fold] replaceable, so tests run without an emulator. */
  internal suspend fun executeAndroid(
    deviceInfo: TrailblazeDeviceInfo,
    fold: (serial: String, state: FoldState) -> SimulatorFold.Outcome,
  ): TrailblazeToolResult {
    // The hinge is moved through this machine's adb, so only a device attached here can fold.
    if (deviceInfo.trailblazeDriverType !in LOCAL_ADB_DRIVERS) {
      return error(
        "Only a foldable Android emulator attached to this machine folds; the " +
          "${deviceInfo.trailblazeDriverType.name} driver runs the device elsewhere.",
      )
    }
    return finish(deviceInfo, fold)
  }

  /** [execute] with the hinge move [fold] replaceable, so tests run without a simulator. */
  internal suspend fun execute(
    deviceInfo: TrailblazeDeviceInfo,
    fold: (udid: String, state: FoldState) -> SimulatorFold.Outcome,
  ): TrailblazeToolResult {
    if (deviceInfo.platform != TrailblazeDevicePlatform.IOS) {
      return error(
        "This device does not fold: " +
          ToolAvailabilityMessages.describeDevice(deviceInfo.platform, deviceInfo.trailblazeDeviceId),
      )
    }
    // The hinge is moved with a local `axe`, so only a simulator on this machine can fold.
    if (deviceInfo.trailblazeDriverType !in LOCAL_SIMULATOR_DRIVERS) {
      return error(
        "Only an iPhone Duo simulator on this machine folds; the ${deviceInfo.trailblazeDriverType.name} " +
          "driver runs the device elsewhere.",
      )
    }
    return finish(deviceInfo, fold)
  }

  private suspend fun finish(
    deviceInfo: TrailblazeDeviceInfo,
    fold: (id: String, state: FoldState) -> SimulatorFold.Outcome,
  ): TrailblazeToolResult {
    val outcome = withContext(Dispatchers.IO) {
      // A hinge that moved, or may have moved before a failure, changes the screen the next capture
      // sees. Signalled inside the blocking call, so a cancelled step cannot drop the signal.
      fold(deviceInfo.trailblazeDeviceId.instanceId, state).also {
        if (it !is SimulatorFold.Outcome.DoesNotFold) DeviceScreenChanges.signal(deviceInfo.trailblazeDeviceId)
      }
    }
    return when (outcome) {
      is SimulatorFold.Outcome.Done -> TrailblazeToolResult.Success(message = outcome.message)
      is SimulatorFold.Outcome.DoesNotFold -> error(outcome.message)
      is SimulatorFold.Outcome.Failed -> error(outcome.message)
    }
  }

  private fun error(message: String) =
    TrailblazeToolResult.Error.ExceptionThrown(errorMessage = message, command = this)
}

/** The drivers that run a simulator on this machine, where `axe` can move its hinge. */
private val LOCAL_SIMULATOR_DRIVERS = setOf(TrailblazeDriverType.IOS_HOST, TrailblazeDriverType.IOS_AXE)

/** The Android drivers whose device is attached to this machine's adb, where its hinge can move. */
private val LOCAL_ADB_DRIVERS = setOf(
  TrailblazeDriverType.ANDROID_ONDEVICE_ACCESSIBILITY,
  TrailblazeDriverType.ANDROID_ONDEVICE_INSTRUMENTATION,
  TrailblazeDriverType.ANDROID_TEST,
)
