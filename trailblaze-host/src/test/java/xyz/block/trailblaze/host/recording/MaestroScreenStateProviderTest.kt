package xyz.block.trailblaze.host.recording

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import maestro.DeviceInfo
import maestro.Driver
import maestro.TreeNode
import maestro.device.Platform
import org.junit.Test
import xyz.block.trailblaze.device.DeviceScreenChanges
import xyz.block.trailblaze.devices.TrailblazeDeviceId
import xyz.block.trailblaze.devices.TrailblazeDevicePlatform
import xyz.block.trailblaze.viewmatcher.matching.ViewHierarchyOnlyDriver
import kotlin.test.assertEquals

/**
 * Proves the record/tree path enriches with AXe while the 200ms frame loop does not — the frame
 * loop's tree is discarded, so shelling `axe` there was pure cost (the bug Major #2 fixed).
 */
class MaestroScreenStateProviderTest {

  private fun iosProvider(onEnrich: () -> Unit) = MaestroScreenStateProvider(
    driver = ViewHierarchyOnlyDriver(
      rootTreeNode = TreeNode(),
      deviceInfo = DeviceInfo(
        platform = Platform.IOS,
        widthPixels = 400,
        heightPixels = 800,
        widthGrid = 400,
        heightGrid = 800,
      ),
    ),
    driverMutex = Mutex(),
    iosUdid = "SIM-UDID",
    axeEnricher = { tree, _, _, _ ->
      onEnrich()
      tree
    },
  )

  @Test
  fun `the screen is measured again after a fold or turn, and only then`() = runBlocking {
    fun ios(width: Int, height: Int) = DeviceInfo(Platform.IOS, width * 3, height * 3, width, height)
    var screen = ios(466, 678)
    var reads = 0
    val base = ViewHierarchyOnlyDriver(rootTreeNode = TreeNode(), deviceInfo = screen)
    val driver = object : Driver by base {
      override fun deviceInfo(): DeviceInfo = screen.also { reads++ }
    }
    val udid = "SIM-FOLDS"
    val provider = MaestroScreenStateProvider(driver, Mutex(), iosUdid = udid, axeEnricher = { tree, _, _, _ -> tree })
    provider.getScreenState(includeScreenshot = false, includeTree = true)
    provider.getScreenState(includeScreenshot = false, includeTree = true)
    assertEquals(1, reads, "measured once at connect")
    assertEquals(466, provider.deviceInfo.widthGrid)

    screen = ios(951, 669)
    DeviceScreenChanges.signal(TrailblazeDeviceId(udid, TrailblazeDevicePlatform.IOS))
    val state = provider.getScreenState(includeScreenshot = false, includeTree = true)!!
    provider.getScreenState(includeScreenshot = false, includeTree = true)
    assertEquals(2, reads)
    assertEquals(951 to 669, state.deviceWidth to state.deviceHeight)
    assertEquals(951, provider.deviceInfo.widthGrid)
  }

  @Test
  fun `a size read by a capture that failed is measured again`() = runBlocking {
    fun ios(width: Int, height: Int) = DeviceInfo(Platform.IOS, width * 3, height * 3, width, height)
    var screen = ios(466, 678)
    var reads = 0
    var failNext = false
    val base = ViewHierarchyOnlyDriver(rootTreeNode = TreeNode(), deviceInfo = screen)
    val driver = object : Driver by base {
      override fun deviceInfo(): DeviceInfo = screen.also { reads++ }
      override fun contentDescriptor(excludeKeyboardElements: Boolean): TreeNode {
        if (failNext) {
          failNext = false
          error("capture failed")
        }
        return base.contentDescriptor(excludeKeyboardElements)
      }
    }
    val udid = "SIM-FAILED-CAPTURE"
    val provider = MaestroScreenStateProvider(driver, Mutex(), iosUdid = udid, axeEnricher = { tree, _, _, _ -> tree })
    provider.getScreenState(includeScreenshot = false, includeTree = true)

    screen = ios(951, 669)
    DeviceScreenChanges.signal(TrailblazeDeviceId(udid, TrailblazeDevicePlatform.IOS))
    failNext = true
    runCatching { provider.getScreenState(includeScreenshot = false, includeTree = true) }
    assertEquals(466, provider.deviceInfo.widthGrid, "a failed capture keeps the last good size")

    val state = provider.getScreenState(includeScreenshot = false, includeTree = true)!!
    assertEquals(3, reads, "the size is read again on the next capture")
    assertEquals(951 to 669, state.deviceWidth to state.deviceHeight)
  }

  @Test
  fun `frame-loop getScreenState never shells axe`() = runBlocking {
    var axeCalls = 0
    val provider = iosProvider { axeCalls++ }
    provider.getScreenState(includeScreenshot = false, includeTree = true)
    assertEquals(0, axeCalls)
  }

  @Test
  fun `record-path getEnrichedScreenState enriches with axe`() = runBlocking {
    var axeCalls = 0
    val provider = iosProvider { axeCalls++ }
    provider.getEnrichedScreenState(includeScreenshot = false)
    assertEquals(1, axeCalls)
  }
}
