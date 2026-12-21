package xyz.block.trailblaze.maestro

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.datetime.Clock
import maestro.DeviceInfo
import maestro.Driver
import maestro.TreeNode
import maestro.device.DeviceOrientation
import maestro.device.Platform
import xyz.block.trailblaze.api.AgentActionType
import xyz.block.trailblaze.api.AgentDriverAction
import xyz.block.trailblaze.logs.client.TrailblazeLog
import xyz.block.trailblaze.logs.client.TrailblazeLogger
import xyz.block.trailblaze.logs.client.TrailblazeSession
import xyz.block.trailblaze.logs.client.TrailblazeSessionProvider
import xyz.block.trailblaze.logs.model.SessionId
import xyz.block.trailblaze.viewmatcher.matching.ViewHierarchyOnlyDriver

class LoggingDriverOrientationTest {
  @Test
  fun `a turn reaches the device and is logged as a rotation`() {
    val turned = mutableListOf<DeviceOrientation>()
    val logs = mutableListOf<TrailblazeLog>()
    val delegate = object : Driver by ViewHierarchyOnlyDriver(
      rootTreeNode = TreeNode(),
      deviceInfo = DeviceInfo(platform = Platform.IOS, widthPixels = 390, heightPixels = 844, widthGrid = 390, heightGrid = 844),
    ) {
      override fun setOrientation(orientation: DeviceOrientation) {
        turned += orientation
      }
    }
    val driver = LoggingDriver(
      delegate = delegate,
      screenStateProvider = { error("A turn does not capture the screen") },
      trailblazeLogger = TrailblazeLogger(logEmitter = { logs += it }, screenStateLogger = { "" }),
      sessionProvider = TrailblazeSessionProvider { TrailblazeSession(SessionId("fixture"), Clock.System.now()) },
    )

    driver.setOrientation(DeviceOrientation.LANDSCAPE_LEFT)

    assertEquals(listOf(DeviceOrientation.LANDSCAPE_LEFT), turned)
    assertEquals(
      listOf<AgentDriverAction>(AgentDriverAction.OtherAction(type = AgentActionType.ROTATE)),
      logs.filterIsInstance<TrailblazeLog.AgentDriverLog>().map { it.action },
    )
  }
}
