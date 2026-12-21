package xyz.block.trailblaze.host.ios

import xyz.block.trailblaze.api.ScreenState
import xyz.block.trailblaze.devices.TrailblazeConnectedDeviceSummary
import xyz.block.trailblaze.devices.TrailblazeDeviceId
import xyz.block.trailblaze.devices.TrailblazeDriverType
import xyz.block.trailblaze.host.HostYamlRunResult
import xyz.block.trailblaze.host.axe.AxeCli
import xyz.block.trailblaze.host.driver.DeviceListingVisibility
import xyz.block.trailblaze.host.driver.HostDeviceInventory
import xyz.block.trailblaze.host.driver.HostDriverDescriptor
import xyz.block.trailblaze.host.driver.HostRunDeps
import xyz.block.trailblaze.host.driver.HostScreenStateDeps
import xyz.block.trailblaze.host.yaml.RunOnHostParams
import xyz.block.trailblaze.util.Console

/**
 * Plugs the host-native AXe iOS driver into the host: the same booted simulators
 * [IosHostDriverDescriptor] lists, offered under a second execution engine.
 *
 * Separate from [IosHostDriverDescriptor] rather than a two-entry `driverTypes` set: each driver
 * type is its own descriptor. The `simctl` enumeration they'd have shared is already shared,
 * through [HostDeviceInventory].
 *
 * Runs a trail through the shared [runIosSimulatorYaml], same as [IosHostDriverDescriptor].
 */
class IosAxeHostDriverDescriptor : HostDriverDescriptor {

  override val driverTypes: Set<TrailblazeDriverType> = setOf(TrailblazeDriverType.IOS_AXE)

  override val listingVisibility = DeviceListingVisibility.LISTED

  /**
   * Every booted simulator, whatever AXe is on the host. Listing never checks AXe, so it never
   * waits on a download: connecting does, and installs the pinned AXe there when it is missing or
   * another version ([AxeCli.availability]).
   */
  override suspend fun discoverDevices(inventory: HostDeviceInventory): List<TrailblazeConnectedDeviceSummary> =
    inventory.iosSimulatorDevices(TrailblazeDriverType.IOS_AXE)

  override suspend fun runYaml(deps: HostRunDeps, params: RunOnHostParams): HostYamlRunResult =
    runIosSimulatorYaml(
      dynamicLlmClient = deps.dynamicLlmClient,
      runOnHostParams = params,
      deviceManager = deps.deviceManager,
      logsDir = deps.logsDir,
    )

  override suspend fun screenState(
    driverType: TrailblazeDriverType,
    deviceId: TrailblazeDeviceId,
    deps: HostScreenStateDeps,
  ): ScreenState? {
    // A host-native driver's screen state lives on its live IosNativeConnectedDevice in the MCP
    // bridge's persistent-device registry, and the bridge serves it before delegating here.
    // Reaching this point means no live connection exists for the device.
    Console.log("⚠️ $driverType has no live connected device to capture screen state from")
    return null
  }
}
