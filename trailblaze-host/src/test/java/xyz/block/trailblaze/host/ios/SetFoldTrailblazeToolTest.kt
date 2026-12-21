package xyz.block.trailblaze.host.ios

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.Clock
import xyz.block.trailblaze.AgentMemory
import xyz.block.trailblaze.device.DeviceScreenChanges
import xyz.block.trailblaze.host.axe.SimulatorFold
import xyz.block.trailblaze.devices.TrailblazeDeviceClassifier
import xyz.block.trailblaze.devices.TrailblazeDeviceId
import xyz.block.trailblaze.devices.TrailblazeDeviceInfo
import xyz.block.trailblaze.devices.TrailblazeDriverType
import xyz.block.trailblaze.host.axe.FoldState
import xyz.block.trailblaze.logs.client.TrailblazeLogger
import xyz.block.trailblaze.logs.client.TrailblazeSession
import xyz.block.trailblaze.logs.client.TrailblazeSessionProvider
import xyz.block.trailblaze.logs.model.SessionId
import xyz.block.trailblaze.toolcalls.TrailblazeToolExecutionContext
import xyz.block.trailblaze.toolcalls.TrailblazeToolResult
import xyz.block.trailblaze.yaml.TrailYamlItem
import xyz.block.trailblaze.yaml.createTrailblazeYaml

/** `mobile_setFold` in a trail, and what it says on a device that cannot fold. */
class SetFoldTrailblazeToolTest {

  private fun run(driver: TrailblazeDriverType): TrailblazeToolResult = runBlocking {
    val sessions = TrailblazeSessionProvider {
      TrailblazeSession(sessionId = SessionId("fixture-session"), startTime = Clock.System.now())
    }
    SetFoldTrailblazeTool(FoldState.OPEN).execute(
      TrailblazeToolExecutionContext(
        screenState = null,
        traceId = null,
        trailblazeDeviceInfo = TrailblazeDeviceInfo(
          trailblazeDeviceId = TrailblazeDeviceId("fixture-device", driver.platform),
          trailblazeDriverType = driver,
          widthPixels = 1080,
          heightPixels = 1920,
        ),
        sessionProvider = sessions,
        trailblazeLogger = TrailblazeLogger.createNoOp(),
        memory = AgentMemory(),
      ),
    )
  }

  @Test
  fun `a recorded call decodes in any case`() {
    val yaml = """
config: {}
trail:
  - step: recorded
    recording:
      ios:
        - mobile_setFold:
            state: open
    """.trimIndent()

    val tool = createTrailblazeYaml()
      .decodeTrail(yaml, deviceClassifiers = listOf(TrailblazeDeviceClassifier("ios")))
      .filterIsInstance<TrailYamlItem.PromptsTrailItem>().single()
      .promptSteps.single().recording!!.tools.single().trailblazeTool

    assertEquals(SetFoldTrailblazeTool(FoldState.OPEN), tool)
  }

  @Test
  fun `web says the device does not fold`() {
    val result = run(TrailblazeDriverType.PLAYWRIGHT_NATIVE)

    assertIs<TrailblazeToolResult.Error>(result)
    assertTrue("does not fold" in result.errorMessage, result.errorMessage)
  }

  @Test
  fun `an Android emulator folds through its own hinge and tells the framework the screen changed`() = runBlocking {
    val device = TrailblazeDeviceInfo(
      trailblazeDeviceId = TrailblazeDeviceId("emulator-5570", TrailblazeDriverType.ANDROID_ONDEVICE_ACCESSIBILITY.platform),
      trailblazeDriverType = TrailblazeDriverType.ANDROID_ONDEVICE_ACCESSIBILITY,
      widthPixels = 1080,
      heightPixels = 2424,
    )
    val moves = mutableListOf<Pair<String, FoldState>>()
    val before = DeviceScreenChanges.epoch(device.trailblazeDeviceId)

    val result = SetFoldTrailblazeTool(FoldState.TABLETOP).executeAndroid(device) { serial, state ->
      moves += serial to state
      SimulatorFold.Outcome.Done("half open")
    }

    assertIs<TrailblazeToolResult.Success>(result)
    assertEquals(listOf("emulator-5570" to FoldState.TABLETOP), moves)
    assertTrue(DeviceScreenChanges.epoch(device.trailblazeDeviceId) > before)
  }

  @Test
  fun `an Android device a cloud driver runs elsewhere is refused before any local adb call`() = runBlocking {
    val device = TrailblazeDeviceInfo(
      trailblazeDeviceId = TrailblazeDeviceId("emulator-5570", TrailblazeDriverType.REVYL_ANDROID.platform),
      trailblazeDriverType = TrailblazeDriverType.REVYL_ANDROID,
      widthPixels = 1080,
      heightPixels = 2424,
    )
    var moved = false

    val result = SetFoldTrailblazeTool(FoldState.OPEN).executeAndroid(device) { _, _ ->
      moved = true
      SimulatorFold.Outcome.Done("open")
    }

    assertIs<TrailblazeToolResult.Error.ExceptionThrown>(result)
    assertTrue("REVYL_ANDROID" in result.errorMessage, result.errorMessage)
    assertEquals(false, moved)
  }

  private fun ios(driver: TrailblazeDriverType, udid: String) = TrailblazeDeviceInfo(
    trailblazeDeviceId = TrailblazeDeviceId(udid, driver.platform),
    trailblazeDriverType = driver,
    widthPixels = 466,
    heightPixels = 678,
  )

  @Test
  fun `IOS_HOST opens and closes the hinge like IOS_AXE, since its taps follow the lit screen`() = runBlocking {
    val moves = mutableListOf<FoldState>()
    val fold = { _: String, state: FoldState -> moves += state; SimulatorFold.Outcome.Done("moved") }
    val device = ios(TrailblazeDriverType.IOS_HOST, "fold-host-sim")

    val open = SetFoldTrailblazeTool(FoldState.OPEN).execute(device, fold)
    val closed = SetFoldTrailblazeTool(FoldState.CLOSED).execute(device, fold)

    assertIs<TrailblazeToolResult.Success>(open)
    assertIs<TrailblazeToolResult.Success>(closed)
    assertEquals(listOf(FoldState.OPEN, FoldState.CLOSED), moves)
  }

  @Test
  fun `a fold tells the framework the screen changed, and a device that does not fold does not`() = runBlocking {
    val device = ios(TrailblazeDriverType.IOS_AXE, "fold-axe-sim")
    val before = DeviceScreenChanges.epoch(device.trailblazeDeviceId)

    SetFoldTrailblazeTool(FoldState.OPEN).execute(device) { _, _ -> SimulatorFold.Outcome.Done("inner lit") }
    val afterFold = DeviceScreenChanges.epoch(device.trailblazeDeviceId)
    SetFoldTrailblazeTool(FoldState.OPEN).execute(device) { _, _ -> SimulatorFold.Outcome.DoesNotFold("one screen") }

    assertTrue(afterFold > before)
    assertEquals(afterFold, DeviceScreenChanges.epoch(device.trailblazeDeviceId))
  }

  @Test
  fun `a failed fold is an error and still tells the framework the screen may have changed`() = runBlocking {
    // The hinge may have moved part of the way before failing.
    val device = ios(TrailblazeDriverType.IOS_AXE, "fold-failed-sim")
    val before = DeviceScreenChanges.epoch(device.trailblazeDeviceId)

    val result = SetFoldTrailblazeTool(FoldState.OPEN).execute(device) { _, _ ->
      SimulatorFold.Outcome.Failed("the cover screen is lit instead of the inner one")
    }

    assertIs<TrailblazeToolResult.Error>(result)
    assertTrue("cover screen is lit" in result.errorMessage, result.errorMessage)
    assertTrue(DeviceScreenChanges.epoch(device.trailblazeDeviceId) > before)
  }

  @Test
  fun `a cloud iOS device is refused without trying to move a hinge`() = runBlocking {
    var moved = false
    val result = SetFoldTrailblazeTool(FoldState.OPEN).execute(ios(TrailblazeDriverType.REVYL_IOS, "fold-cloud")) { _, _ ->
      moved = true
      SimulatorFold.Outcome.Done("moved")
    }

    assertIs<TrailblazeToolResult.Error>(result)
    assertTrue("on this machine" in result.errorMessage, result.errorMessage)
    assertEquals(false, moved)
  }
}
