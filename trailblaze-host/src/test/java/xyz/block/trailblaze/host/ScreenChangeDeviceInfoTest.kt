package xyz.block.trailblaze.host

import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import maestro.DeviceInfo
import maestro.Driver
import maestro.TreeNode
import maestro.device.Platform
import org.junit.Test
import xyz.block.trailblaze.device.DeviceScreenChanges
import xyz.block.trailblaze.devices.TrailblazeDeviceClassifier
import xyz.block.trailblaze.devices.TrailblazeDeviceOrientation
import xyz.block.trailblaze.devices.TrailblazeDriverType
import xyz.block.trailblaze.host.axe.AxeScreen
import xyz.block.trailblaze.host.devices.AxeConnectedDevice
import xyz.block.trailblaze.host.devices.HostDeviceProfile
import xyz.block.trailblaze.host.devices.MaestroConnectedDevice
import xyz.block.trailblaze.host.devices.TrailblazeConnectedDevice
import xyz.block.trailblaze.viewmatcher.matching.ViewHierarchyOnlyDriver

/**
 * What an iOS trail run reports as its device when the screen changes size mid-run (a rotation, a
 * fold): the current size, but the same classifiers it started with.
 */
class ScreenChangeDeviceInfoTest {

  private val phone = listOf(TrailblazeDeviceClassifier("ios"), TrailblazeDeviceClassifier("iphone"))

  private fun deviceInfoOf(device: TrailblazeConnectedDevice) =
    TrailblazeHostYamlRunner.ProbedDevice(
      device = TrailblazeHostYamlRunner.DeviceConnection.IosSimulator(device.trailblazeDeviceId, device),
      profile = AtomicReference(HostDeviceProfile(emptyList(), widthPixels = 1, heightPixels = 1)),
      classifiers = phone,
      resolvedTarget = null,
      appId = null,
    ).deviceInfo()

  @Test
  fun `an AXe trail run reports the latest capture's size and keeps its start-of-session classifiers`() {
    val device = AxeConnectedDevice(udid = "device-info-axe-sim", connectWidth = 466, connectHeight = 678)
    assertEquals(466 to 678, deviceInfoOf(device).let { it.widthPixels to it.heightPixels })

    // The device unfolded: a capture shows the inner screen, which on its own would classify as a tablet.
    AxeScreen.forSimulator("device-info-axe-sim")
      .observe(AxeScreen.Size(951, 669), AxeScreen.epochOf("device-info-axe-sim"))
    val info = deviceInfoOf(device)

    assertEquals(951 to 669, info.widthPixels to info.heightPixels)
    assertEquals(TrailblazeDeviceOrientation.LANDSCAPE, info.orientation)
    assertEquals(phone, info.classifiers)
  }

  /** A Maestro driver whose device rotates: [info] is what it reports next. */
  private class RotatingDriver(
    inner: Driver,
    var info: DeviceInfo,
    var infoReads: Int = 0,
    var fails: Boolean = false,
  ) : Driver by inner {
    override fun deviceInfo(): DeviceInfo {
      infoReads++
      if (fails) error("driver gone")
      return info
    }
  }

  private fun deviceInfo(width: Int, height: Int) =
    DeviceInfo(Platform.IOS, widthPixels = width, heightPixels = height, widthGrid = width, heightGrid = height)

  @Test
  fun `an iOS host trail run reports the rotated size once a tool signals it, and asks the driver only then`() {
    val driver = RotatingDriver(
      inner = ViewHierarchyOnlyDriver(TreeNode(), deviceInfo(402, 874)),
      info = deviceInfo(402, 874),
    )
    val device = MaestroConnectedDevice(driver, TrailblazeDriverType.IOS_HOST, instanceId = "device-info-host-sim")
    val readsAtConnect = driver.infoReads

    assertEquals(402 to 874, deviceInfoOf(device).let { it.widthPixels to it.heightPixels })
    driver.info = deviceInfo(874, 402) // rotated, but no tool has said so yet
    assertEquals(402 to 874, deviceInfoOf(device).let { it.widthPixels to it.heightPixels })
    assertEquals(readsAtConnect, driver.infoReads, "a device that never signals is never re-measured")

    DeviceScreenChanges.signal(device.trailblazeDeviceId)
    val info = deviceInfoOf(device)

    assertEquals(874 to 402, info.widthPixels to info.heightPixels)
    assertEquals(phone, info.classifiers)
    assertEquals(402 to 874, device.initialMaestroDeviceInfo.let { it.widthPixels to it.heightPixels })
  }

  @Test
  fun `a failed re-read after a signal keeps the last size for now and reports the rotated size once the driver answers`() {
    val driver = RotatingDriver(
      inner = ViewHierarchyOnlyDriver(TreeNode(), deviceInfo(402, 874)),
      info = deviceInfo(402, 874),
    )
    var now = 0L
    val device = MaestroConnectedDevice(
      driver,
      TrailblazeDriverType.IOS_HOST,
      instanceId = "device-info-host-fail-sim",
      nanoTime = { now },
    )
    driver.info = deviceInfo(874, 402) // rotated
    driver.fails = true

    DeviceScreenChanges.signal(device.trailblazeDeviceId)
    assertEquals(402 to 874, device.deviceWidth to device.deviceHeight)
    val readsAfterFailure = driver.infoReads
    assertEquals(402 to 874, device.deviceWidth to device.deviceHeight)
    assertEquals(readsAfterFailure, driver.infoReads, "a driver that just failed is not asked on every lookup")

    driver.fails = false
    now += java.util.concurrent.TimeUnit.SECONDS.toNanos(3)

    assertEquals(874 to 402, device.deviceWidth to device.deviceHeight, "the rotated size, with no second signal")
  }
}
