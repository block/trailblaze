package xyz.block.trailblaze.android.accessibility

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import maestro.device.DeviceOrientation
import maestro.ScrollDirection
import maestro.orchestra.AirplaneValue
import maestro.orchestra.Command
import maestro.orchestra.ElementSelector
import maestro.orchestra.OpenLinkCommand
import maestro.orchestra.ScrollUntilVisibleCommand
import maestro.orchestra.SetAirplaneModeCommand
import maestro.orchestra.SetOrientationCommand
import maestro.orchestra.TakeScreenshotCommand
import maestro.orchestra.ToggleAirplaneModeCommand
import xyz.block.trailblaze.api.DriverNodeMatch
import xyz.block.trailblaze.mobile.tools.SetOrientationTrailblazeTool
import xyz.block.trailblaze.mobile.tools.SetOrientationTrailblazeTool.Orientation

/**
 * Tests [MaestroCommandConverter.convert] handling of device setting, navigation,
 * and scroll commands that achieve parity with the retired on-device UiAutomator driver.
 */
class MaestroCommandConverterDeviceSettingsTest {

  /** Unwraps a supported command's conversion, failing the test if it reads as unsupported. */
  private fun convert(command: Command): List<AccessibilityAction> =
    assertNotNull(MaestroCommandConverter.convert(command))

  @Test
  fun `converts OpenLinkCommand to OpenLink action`() {
    val command = OpenLinkCommand(link = "https://example.com/deep-link")

    val actions = convert(command)

    assertEquals(1, actions.size)
    val action = assertIs<AccessibilityAction.OpenLink>(actions.single())
    assertEquals("https://example.com/deep-link", action.link)
  }

  @Test
  fun `converts SetOrientationCommand portrait to rotation 0`() {
    val command = SetOrientationCommand(orientation = DeviceOrientation.PORTRAIT)

    val actions = convert(command)

    assertEquals(1, actions.size)
    val action = assertIs<AccessibilityAction.SetOrientation>(actions.single())
    assertEquals(0, action.rotation)
  }

  @Test
  fun `a turn goes through the window manager from API 31, so a foldable keeps it while open`() {
    assertEquals(listOf("wm user-rotation lock 1"), AccessibilityDeviceManager.rotationCommands(1, sdkInt = 31))
    // Android 11's wm has no `user-rotation`, so it and older turn through the settings.
    for (sdk in listOf(29, 30)) {
      assertEquals(
        listOf("settings put system accelerometer_rotation 0", "settings put system user_rotation 3"),
        AccessibilityDeviceManager.rotationCommands(3, sdkInt = sdk),
      )
    }
  }

  @Test
  fun `a foldable's auto-rotating fold states are locked before the turn, so the turn holds`() {
    val sent = mutableListOf<String>()
    AccessibilityDeviceManager.turn(1, sdkInt = 35, rotationNow = { 1 }, pause = {}) { command ->
      sent += command
      if (command.startsWith("settings get")) "0:1:1:2:2:0" else ""
    }

    assertEquals(
      listOf(
        "settings get secure device_state_rotation_lock",
        "settings put secure device_state_rotation_lock 0:1:1:1:2:0",
        "wm user-rotation lock 1",
      ),
      sent,
    )
  }

  @Test
  fun `a phone with no fold states only locks its rotation`() {
    val sent = mutableListOf<String>()
    AccessibilityDeviceManager.turn(0, sdkInt = 35, rotationNow = { 0 }, pause = {}) { command ->
      sent += command
      if (command.startsWith("settings get")) "null" else ""
    }

    assertEquals(listOf("settings get secure device_state_rotation_lock", "wm user-rotation lock 0"), sent)
    assertEquals(null, AccessibilityDeviceManager.lockedInEveryFoldState("0:1:1:1:2:0"))
  }

  @Test
  fun `a turn that never reaches the screen, or that Android undoes, fails the step`() {
    val never = assertFailsWith<IllegalStateException> {
      AccessibilityDeviceManager.turn(1, sdkInt = 35, rotationNow = { 0 }, pause = {}) { "" }
    }
    assertTrue("stayed at rotation 0 instead of turning to 1" in never.message.orEmpty(), never.message)

    // Turns once the window manager catches up, then the open screen's lock puts it back.
    val reads = ArrayDeque(listOf(0, 1, 0))
    val undone = assertFailsWith<IllegalStateException> {
      AccessibilityDeviceManager.turn(1, sdkInt = 35, rotationNow = { reads.removeFirst() }, pause = {}) { "" }
    }
    assertTrue("swung back to 0" in undone.message.orEmpty(), undone.message)

    // A display that can't be read is not checked.
    AccessibilityDeviceManager.turn(1, sdkInt = 35, rotationNow = { null }, pause = {}) { "" }
  }

  @Test
  fun `a turn held where it was by a lock that lands after it is locked again until it turns`() {
    // SystemUI locks the screen at rotation 1 just after the first lock to 0, so only a later lock turns it.
    var locks = 0
    var rotation = 1
    AccessibilityDeviceManager.turn(0, sdkInt = 35, pause = {}) { command ->
      when (command) {
        "wm user-rotation lock 0" -> { if (++locks > 1) rotation = 0; "" }
        "dumpsys window displays" -> "mCurrentRotation=ROTATION_${rotation * 90}"
        else -> ""
      }
    }
    assertEquals(2, locks)
  }

  @Test
  fun `the screen's rotation is read from the window manager, and a turn it confirms passes`() {
    val dump = "DisplayRotation\n    mCurrentAppOrientation=SCREEN_ORIENTATION_UNSPECIFIED\n    mCurrentRotation=ROTATION_90\n"
    assertEquals(1, AccessibilityDeviceManager.windowRotation(dump))
    assertEquals(3, AccessibilityDeviceManager.windowRotation("mCurrentRotation=ROTATION_270"))
    assertEquals(null, AccessibilityDeviceManager.windowRotation("an older Android's dump"))

    var locked = 0
    AccessibilityDeviceManager.turn(1, sdkInt = 35, pause = {}) { command ->
      when {
        command == "wm user-rotation lock 1" -> { locked = 1; "" }
        command == "dumpsys window displays" -> "mCurrentRotation=ROTATION_${locked * 90}"
        else -> ""
      }
    }
  }

  @Test
  fun `converts SetOrientationCommand landscape_left to rotation 1`() {
    val command = SetOrientationCommand(orientation = DeviceOrientation.LANDSCAPE_LEFT)

    val actions = convert(command)

    assertEquals(1, actions.size)
    val action = assertIs<AccessibilityAction.SetOrientation>(actions.single())
    assertEquals(1, action.rotation)
  }

  @Test
  fun `the typed mobile_setOrientation tool rotates to each Android rotation`() {
    val rotations = Orientation.entries.associateWith { orientation ->
      val command = SetOrientationTrailblazeTool(orientation).toMaestroCommands().single()
      assertIs<AccessibilityAction.SetOrientation>(convert(command).single()).rotation
    }

    assertEquals(
      mapOf(
        Orientation.PORTRAIT to 0,
        Orientation.LANDSCAPE_LEFT to 1,
        Orientation.UPSIDE_DOWN to 2,
        Orientation.LANDSCAPE_RIGHT to 3,
      ),
      rotations,
    )
  }

  @Test
  fun `converts SetAirplaneModeCommand enable`() {
    val command = SetAirplaneModeCommand(value = AirplaneValue.Enable)

    val actions = convert(command)

    assertEquals(1, actions.size)
    val action = assertIs<AccessibilityAction.SetAirplaneMode>(actions.single())
    assertEquals(true, action.enabled)
  }

  @Test
  fun `converts SetAirplaneModeCommand disable`() {
    val command = SetAirplaneModeCommand(value = AirplaneValue.Disable)

    val actions = convert(command)

    assertEquals(1, actions.size)
    val action = assertIs<AccessibilityAction.SetAirplaneMode>(actions.single())
    assertEquals(false, action.enabled)
  }

  @Test
  fun `converts ToggleAirplaneModeCommand`() {
    val command = ToggleAirplaneModeCommand()

    val actions = convert(command)

    assertEquals(1, actions.size)
    assertIs<AccessibilityAction.ToggleAirplaneMode>(actions.single())
  }

  @Test
  fun `converts ScrollUntilVisibleCommand to ScrollUntilVisible action`() {
    val command = ScrollUntilVisibleCommand(
      selector = ElementSelector(textRegex = "Load More"),
      direction = ScrollDirection.DOWN,
      timeout = "10000",
      scrollDuration = "500",
      visibilityPercentage = 100,
      centerElement = false,
    )

    val actions = convert(command)

    assertEquals(1, actions.size)
    val action = assertIs<AccessibilityAction.ScrollUntilVisible>(actions.single())
    val match = assertIs<DriverNodeMatch.AndroidAccessibility>(action.nodeSelector.driverMatch)
    assertEquals("Load More", match.textRegex)
    assertEquals(AccessibilityAction.Direction.DOWN, action.direction)
    assertEquals(10_000L, action.timeoutMs)
    assertEquals(500L, action.scrollDurationMs)
  }

  @Test
  fun `TakeScreenshotCommand produces no actions`() {
    val command = TakeScreenshotCommand(path = "/tmp/screenshot.png")

    val actions = convert(command)

    assertTrue(actions.isEmpty())
  }
}
