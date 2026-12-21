package xyz.block.trailblaze.host.ios

import kotlinx.coroutines.runBlocking
import org.junit.Test
import xyz.block.trailblaze.devices.TrailblazeDeviceId
import xyz.block.trailblaze.devices.TrailblazeDevicePlatform
import xyz.block.trailblaze.devices.TrailblazeDriverType
import xyz.block.trailblaze.host.axe.AxeInstaller
import xyz.block.trailblaze.host.driver.BootedIosSimulator
import xyz.block.trailblaze.host.driver.DeviceListingVisibility
import xyz.block.trailblaze.host.driver.HostDeviceInventory
import xyz.block.trailblaze.host.driver.HostScreenStateDeps
import kotlin.test.assertEquals
import kotlin.test.assertNull

class IosAxeHostDriverDescriptorTest {

  private val inventory = HostDeviceInventory(
    bootedIosSimulators = listOf(
      BootedIosSimulator(udid = "UDID-A", name = "iPhone 16"),
      BootedIosSimulator(udid = "UDID-B", name = "iPad Pro"),
    ),
  )

  private fun discover(inventory: HostDeviceInventory) = runBlocking {
    IosAxeHostDriverDescriptor().discoverDevices(inventory)
  }

  /** AXe offers the same simulators under its own driver type. */
  @Test
  fun `booted simulators are offered under axe`() {
    val devices = discover(inventory)

    assertEquals(listOf("UDID-A", "UDID-B"), devices.map { it.instanceId })
    assertEquals(setOf(TrailblazeDriverType.IOS_AXE), devices.map { it.trailblazeDriverType }.toSet())
  }

  /**
   * Listing never checks AXe, so a missing or wrong-version axe hides no simulator, and listing
   * never waits on the install that connecting starts.
   */
  @Test
  fun `listing never starts an AXe install`() {
    val before = AxeInstaller.installsStarted()

    repeat(3) { discover(inventory) }

    assertEquals(before, AxeInstaller.installsStarted())
  }

  @Test
  fun `no booted simulators yields no devices`() {
    assertEquals(emptyList(), discover(HostDeviceInventory.EMPTY))
  }

  /**
   * Capture returns null rather than throwing. A host-native driver's screen state lives on its
   * live connection in the MCP bridge, which serves it before delegating here; reaching the
   * descriptor means there is no live connection, and "nothing to read" is the honest answer.
   */
  @Test
  fun `capture reports nothing rather than failing when no live connection exists`() {
    val screenState = runBlocking {
      IosAxeHostDriverDescriptor().screenState(
        driverType = TrailblazeDriverType.IOS_AXE,
        deviceId = TrailblazeDeviceId(
          instanceId = "UDID-A",
          trailblazeDevicePlatform = TrailblazeDevicePlatform.IOS,
        ),
        deps = HostScreenStateDeps(activeMaestroDriver = { null }),
      )
    }

    assertNull(screenState)
  }

  @Test
  fun `ios axe is a listed driver covering only its own entry`() {
    val descriptor = IosAxeHostDriverDescriptor()
    assertEquals(setOf(TrailblazeDriverType.IOS_AXE), descriptor.driverTypes)
    assertEquals(DeviceListingVisibility.LISTED, descriptor.listingVisibility)
  }
}
