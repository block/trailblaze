package xyz.block.trailblaze.host.devices

import maestro.DeviceInfo
import maestro.Driver
import xyz.block.trailblaze.maestro.LoggingDriver
import xyz.block.trailblaze.api.ScreenState
import xyz.block.trailblaze.api.TargetTemplateContext
import xyz.block.trailblaze.device.DeviceScreenChanges
import xyz.block.trailblaze.devices.TrailblazeDeviceId
import xyz.block.trailblaze.devices.TrailblazeDriverType
import xyz.block.trailblaze.host.axe.AxeDeviceManager
import xyz.block.trailblaze.host.axe.AxeScreen
import xyz.block.trailblaze.host.axe.NotificationAlertAnswers
import xyz.block.trailblaze.host.axe.ScreenSettle
import xyz.block.trailblaze.host.ios.IosDeviceManager
import xyz.block.trailblaze.host.screenstate.HostMaestroDriverScreenState
import xyz.block.trailblaze.host.screenstate.SecondaryTreeResult
import xyz.block.trailblaze.logs.client.TrailblazeLogger
import xyz.block.trailblaze.logs.client.TrailblazeSessionProvider
import xyz.block.trailblaze.logs.model.SessionId
import xyz.block.trailblaze.util.Console

/**
 * A connected device the daemon can drive.
 *
 * Sealed so new driver backends can declare their own native state (e.g. the AXe CLI on
 * iOS Simulator) without being forced through the Maestro-shaped API of
 * [MaestroConnectedDevice]. Screen dimensions are hoisted to the common base because
 * every consumer needs them for layout/classification; driver-specific accessors live on
 * the concrete subclasses and callers cast to reach them.
 */
sealed class TrailblazeConnectedDevice(
  val trailblazeDriverType: TrailblazeDriverType,
  val instanceId: String,
) {
  abstract val deviceWidth: Int
  abstract val deviceHeight: Int

  val trailblazeDeviceId: TrailblazeDeviceId = TrailblazeDeviceId(
    instanceId = instanceId,
    trailblazeDevicePlatform = trailblazeDriverType.platform,
  )
}

/**
 * Maestro-backed connected device — the current default path for iOS Simulator / real
 * devices (via XCUITest) and Android (via UiAutomator). Exposes the raw [Driver] for
 * consumers that still need Maestro-native operations (live screen streaming, Orchestra
 * command execution).
 */
class MaestroConnectedDevice(
  private val maestroDriver: Driver,
  trailblazeDriverType: TrailblazeDriverType,
  instanceId: String,
  /** The actual port supplied when building this iOS driver; null for Android. */
  val driverHostPort: Int? = null,
  /** Clock for spacing out retries of a failed re-read; tests move it by hand. */
  private val nanoTime: () -> Long = System::nanoTime,
) : TrailblazeConnectedDevice(trailblazeDriverType, instanceId) {

  /** The device as it was at connect: what a session classifies it from, and keeps. */
  val initialMaestroDeviceInfo: DeviceInfo = maestroDriver.deviceInfo()

  private class Measured(val info: DeviceInfo, val epoch: Long)

  private class Failed(val epoch: Long, val atNanos: Long)

  @Volatile private var measured = Measured(initialMaestroDeviceInfo, DeviceScreenChanges.epoch(trailblazeDeviceId))

  @Volatile private var lastFailure: Failed? = null

  /**
   * The current size, re-read from the driver only after a tool signalled that the screen changed
   * ([DeviceScreenChanges], e.g. a rotation), so a device that never changes pays nothing.
   */
  override val deviceWidth: Int get() = currentInfo().widthPixels
  override val deviceHeight: Int get() = currentInfo().heightPixels

  private fun currentInfo(): DeviceInfo {
    val epoch = DeviceScreenChanges.epoch(trailblazeDeviceId)
    measured.takeIf { it.epoch == epoch }?.let { return it.info }
    // A failed read keeps the last size rather than failing a device-info lookup. It is not taken as
    // this epoch's size: the next lookup at least RETRY_AFTER_FAILURE_NANOS later asks again, so one
    // failure doesn't leave the pre-rotation size in place until the next change, and a broken driver
    // isn't asked on every lookup.
    val failure = lastFailure?.takeIf { it.epoch == epoch }
    if (failure != null && nanoTime() - failure.atNanos < RETRY_AFTER_FAILURE_NANOS) return measured.info
    return try {
      maestroDriver.deviceInfo().also {
        measured = Measured(it, epoch)
        lastFailure = null
      }
    } catch (e: Exception) {
      if (failure == null) {
        Console.log("[Maestro] Re-reading the screen size after a screen change failed; keeping the last size for now: ${e.message}")
      }
      lastFailure = Failed(epoch, nanoTime())
      measured.info
    }
  }

  /** Returns the underlying Maestro driver for direct access (e.g., live preview streaming). */
  fun getMaestroDriver(): Driver = maestroDriver

  private companion object {
    /** How long a failed re-read is trusted to fail again before the driver is asked once more. */
    val RETRY_AFTER_FAILURE_NANOS = java.util.concurrent.TimeUnit.SECONDS.toNanos(2)
  }

  fun getLoggingDriver(
    trailblazeLogger: TrailblazeLogger,
    sessionProvider: TrailblazeSessionProvider,
    /**
     * Applied to every screen state this driver logs an action with. Identity by default; the
     * iOS host runner passes its dual-tree wrap here, because command logs (tap / swipe / input)
     * come from THIS provider rather than the runner's own — without the decorator a tap log,
     * the one a tap migration reads, would carry no secondary tree.
     */
    screenStateDecorator: (ScreenState) -> ScreenState = { it },
    /**
     * Driver-migration side capture, run inside the screen state build so the secondary tree
     * is read in the same instant as the driver's own tree. Null when capture is off.
     */
    secondaryTreeCapture: (() -> SecondaryTreeResult)? = null,
  ): LoggingDriver = LoggingDriver(
    delegate = maestroDriver,
    screenStateProvider = {
      screenStateDecorator(
        HostMaestroDriverScreenState(
          maestroDriver = maestroDriver,
          trailblazeDeviceId = trailblazeDeviceId,
          secondaryTreeCapture = secondaryTreeCapture,
        ),
      )
    },
    trailblazeLogger = trailblazeLogger,
    sessionProvider = sessionProvider,
  )
}

/**
 * An iOS Simulator driven natively from the host — no Maestro/XCUITest connection is ever
 * opened for it. This is the pluggable seam for iOS drivers: a new driver subclasses this,
 * returns its [IosDeviceManager] from [createDeviceManager], and every wiring site
 * (host test rule, MCP bridge, screen-state capture) works polymorphically without
 * driver-specific branches. The driver's enum entry must be a member of
 * [TrailblazeDriverType.hostNativeSimulatorDriver]; its connection factory lives in
 * [TrailblazeDeviceService.getConnectedDevice].
 */
abstract class IosNativeConnectedDevice(
  trailblazeDriverType: TrailblazeDriverType,
  /** Simulator UDID the driver targets. */
  val udid: String,
) : TrailblazeConnectedDevice(
  trailblazeDriverType = trailblazeDriverType,
  instanceId = udid,
) {

  /**
   * Builds this driver's [IosDeviceManager]. [templateContext] carries the resolved
   * target's `{{target.appId}}` expansion for selector resolution; null on target-agnostic
   * paths (e.g. one-shot MCP tool calls).
   */
  abstract fun createDeviceManager(templateContext: TargetTemplateContext? = null): IosDeviceManager

  /** Fresh [ScreenState] for the current UI. Cheap — expensive members are lazy. */
  open fun screenState(): ScreenState = createDeviceManager().getScreenState()

  /**
   * A trail run is starting session [sessionId] here: drop state an earlier session left for its own
   * use. The device manager may already have moved this device onto [sessionId]; that is not a second start.
   */
  open fun onSessionStart(sessionId: SessionId) {}
}

/**
 * AXe-backed connected device — iOS Simulator only. Drives the simulator by
 * shelling out to the [AXe CLI](https://github.com/cameroncooke/AXe) rather than going
 * through Maestro/XCUITest. What this unlocks vs. the Maestro path:
 *
 *  - **AX role vocabulary** — every node carries an Apple AX `role` string (`AXButton`,
 *    `AXStaticText`, …), a human-readable `role_description`, and optional `subrole`.
 *    Maestro exposes an integer `elementType` enum instead.
 *  - **Custom accessibility actions** (e.g. `Copy name`, `Show other options`) —
 *    not surfaced anywhere on the Maestro path.
 *  - **AXHelp** tooltip text — same story.
 *
 * On snapshot latency, AXe and a warm in-daemon Maestro RPC are comparable (AXe's
 * `describe-ui` forks a subprocess per call; Maestro's XCTest HTTP runner stays warm).
 * This driver is a fidelity play, not a speed play.
 */
class AxeConnectedDevice(
  udid: String,
  /** The screen size when this connection opened; the screen's own size follows it (see [deviceWidth]). */
  private val connectWidth: Int,
  private val connectHeight: Int,
) : IosNativeConnectedDevice(
  trailblazeDriverType = TrailblazeDriverType.IOS_AXE,
  udid = udid,
) {

  /** Shared by every manager on this simulator, across connections: the size the latest capture saw. */
  private val screen = AxeScreen.forSimulator(udid).also {
    it.observe(AxeScreen.Size(connectWidth, connectHeight), AxeScreen.epochOf(udid))
  }

  /** The size the latest capture saw (a rotation or fold changes it mid-session), not the one at connect. */
  override val deviceWidth: Int get() = screen.latest()?.width ?: connectWidth
  override val deviceHeight: Int get() = screen.latest()?.height ?: connectHeight

  /** Shared by every manager on this simulator, across connections — see [NotificationAlertAnswers]. */
  private val notificationAlertAnswers = NotificationAlertAnswers.forSimulator(udid)

  override fun onSessionStart(sessionId: SessionId) = notificationAlertAnswers.announceSession(sessionId.value)

  override fun createDeviceManager(templateContext: TargetTemplateContext?): IosDeviceManager =
    AxeDeviceManager(
      udid = udid,
      deviceWidth = connectWidth,
      deviceHeight = connectHeight,
      templateContext = templateContext,
      notificationAlertAnswers = notificationAlertAnswers,
      screenSettle = ScreenSettle.forSimulator(udid),
      screen = screen,
    )
}
