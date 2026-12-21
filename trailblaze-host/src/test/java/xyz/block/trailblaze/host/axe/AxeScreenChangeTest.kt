package xyz.block.trailblaze.host.axe

import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import org.junit.Test
import xyz.block.trailblaze.api.DriverNodeMatch
import xyz.block.trailblaze.api.TrailblazeNodeSelector
import xyz.block.trailblaze.host.ios.IosDriverAction

/**
 * The screen can change size mid-session (a rotation, a fold): a manager connected at the cover
 * screen's size must act on the inner screen's once a capture shows it, and must not trust what it
 * kept from before a tool said the screen changed.
 */
class AxeScreenChangeTest {

  private val cover = app(width = 466, height = 678, label = "Cover")
  private val inner = app(width = 951, height = 669, label = "Inner")

  private val ok = AxeCli.Result(exitCode = 0, stdout = "", stderr = "")
  private val taps = mutableListOf<Pair<Int, Int>>()
  private val swipes = mutableListOf<List<Int>>()

  /** What describe-ui shows now, and how many reads it has answered. */
  private var screen = cover
  private var reads = 0

  /** The simulator's screen-change epoch, which a tool moves by signalling. */
  private var epoch = 0L

  private val screenSettle = ScreenSettle()

  private fun manager(
    describeUi: () -> AxeCli.Result = { read() },
    axeScreen: AxeScreen = AxeScreen(),
    litScreen: AxeScreen.Size? = null,
  ) = AxeDeviceManager(
    udid = "screen-change-sim",
    deviceWidth = 466,
    deviceHeight = 678,
    screenSettle = screenSettle,
    screen = axeScreen,
    screenEpoch = { epoch },
    litScreenSize = { litScreen },
    coverSize = { AxeScreen.Size(466, 678) },
    describeUi = describeUi,
    tapXy = { x, y -> taps += x to y; ok },
    swipe = { sx, sy, ex, ey, _ -> swipes += listOf(sx, sy, ex, ey); ok },
  )

  private fun read(): AxeCli.Result {
    reads++
    return AxeCli.Result(exitCode = 0, stdout = screen, stderr = "")
  }

  @Test
  fun `a capture at the inner size reports it, though the device connected at the cover size`() {
    screen = inner

    val state = manager().getScreenState()

    assertEquals(951 to 669, state.deviceWidth to state.deviceHeight)
  }

  @Test
  fun `an element only the inner screen has is on screen, and its label resolves`() {
    screen = inner
    val pay = TrailblazeNodeSelector.withMatch(DriverNodeMatch.IosAxe(labelRegex = "^Pay$"))

    // x = 800..900 is past the cover screen's 466pt width: clamped to it, the button would not exist.
    val result = manager().execute(IosDriverAction.TapOnElement(pay, timeoutMs = 1_000))

    assertEquals(850 to 320, result.resolvedX to result.resolvedY)
    assertEquals(listOf(850 to 320), taps)
  }

  @Test
  fun `percent taps and swipes use the size the capture shows`() {
    screen = inner
    val manager = manager()

    manager.execute(IosDriverAction.TapRelative(percentX = 50.0, percentY = 50.0))
    manager.execute(
      IosDriverAction.SwipeRelative(
        startXPercent = 10.0, startYPercent = 50.0, endXPercent = 90.0, endYPercent = 50.0,
      ),
    )

    assertEquals(listOf(475 to 334), taps)
    assertEquals(listOf(listOf(95, 334, 855, 334)), swipes)
  }

  @Test
  fun `a tool that changes the screen makes the next percent tap read the new size`() {
    val axeScreen = AxeScreen()
    val manager = manager(axeScreen = axeScreen)
    manager.shareScreenReads().use {
      manager.sharedScreenState().deviceWidth // the cover screen, kept for the span
      screen = inner
      epoch++ // the tool that unfolded the device says so

      manager.execute(IosDriverAction.TapRelative(percentX = 50.0, percentY = 50.0))
    }

    assertEquals(listOf(475 to 334), taps)
  }

  @Test
  fun `without a signal a kept capture is shared and the size is not read again`() {
    val manager = manager()
    manager.shareScreenReads().use {
      manager.sharedScreenState().deviceWidth
      screen = inner // changed under us, but no tool said so: the kept capture stands
      val state = manager.sharedScreenState()

      assertEquals(466, state.deviceWidth)
    }

    assertEquals(1, reads)
  }

  @Test
  fun `after a signal a kept capture is not reused`() {
    val manager = manager()
    manager.shareScreenReads().use {
      manager.sharedScreenState().deviceWidth
      screen = inner
      epoch++

      val state = manager.sharedScreenState()

      assertEquals(951, state.deviceWidth)
    }

    assertEquals(2, reads)
  }

  @Test
  fun `a signal clears what the last settle found, and no signal leaves it`() {
    val manager = manager()
    screenSettle.settledOn(listOf("settled-cover"))

    manager.getScreenState().deviceWidth
    assertNotNull(screenSettle.recentSettledSignature(maxAgeMillis = Long.MAX_VALUE))

    epoch++
    manager.getScreenState().deviceWidth
    assertNull(screenSettle.recentSettledSignature(maxAgeMillis = Long.MAX_VALUE))
  }

  @Test
  fun `a signal during a read leaves that read counted as from before it`() {
    val axeScreen = AxeScreen()
    val manager = manager(describeUi = { epoch++; read() }, axeScreen = axeScreen) // the screen changes mid-read

    manager.getScreenState().deviceWidth

    assertNull(axeScreen.sizeSince(epoch), "a capture that raced the change is not trusted as the new size")
    assertEquals(466 to 678, axeScreen.latest()?.let { it.width to it.height })
  }

  @Test
  fun `the screen size is read from the application frame, even under a synthetic multi-root`() {
    val size = AxeScreen.sizeOf(AxeJsonMapper.parse("[$STATUS_BAR_ROOT,${rootJson(951, 669, "Inner")}]"))

    assertEquals(AxeScreen.Size(951, 669), size)
  }

  @Test
  fun `a tree with no application frame has no size`() {
    assertNull(AxeScreen.sizeOf(AxeJsonMapper.parse("[$STATUS_BAR_ROOT,$STATUS_BAR_ROOT]")))
  }

  @Test
  fun `a lone root that is not the app has no size`() {
    assertNull(AxeScreen.sizeOf(AxeJsonMapper.parse(STATUS_BAR_ROOT)))
  }

  @Test
  fun `a capture that finishes after a newer one does not replace its size`() {
    val axeScreen = AxeScreen()
    axeScreen.observe(AxeScreen.Size(951, 669), epoch = 1)

    axeScreen.observe(AxeScreen.Size(466, 678), epoch = 0) // started before the change, finished after

    assertEquals(AxeScreen.Size(951, 669), axeScreen.latest())
    assertEquals(AxeScreen.Size(951, 669), axeScreen.sizeSince(1))
  }

  @Test
  fun `a rotated inner screen whose app frame kept its old shape acts on the screen's new size`() {
    // After a rotation the app's frame still says 669x951 while the screen is 951x669 (measured on
    // a Duo): taken as is, it would prune the button at x = 800 and aim percent gestures off screen.
    screen = app(width = 669, height = 951, label = "Inner")
    val manager = manager(litScreen = AxeScreen.Size(951, 669))
    val pay = TrailblazeNodeSelector.withMatch(DriverNodeMatch.IosAxe(labelRegex = "^Pay$"))

    val state = manager.getScreenState()
    val tap = manager.execute(IosDriverAction.TapOnElement(pay, timeoutMs = 1_000))
    manager.execute(IosDriverAction.TapRelative(percentX = 50.0, percentY = 50.0))

    assertEquals(951 to 669, state.deviceWidth to state.deviceHeight)
    assertEquals(850 to 320, tap.resolvedX to tap.resolvedY)
    assertEquals(listOf(850 to 320, 475 to 334), taps)
  }

  @Test
  fun `an app frame that is the lit screen turned sideways takes the lit screen's size`() {
    val stale = AxeJsonMapper.parse(app(width = 669, height = 951, label = "Inner"))

    assertEquals(AxeScreen.Size(951, 669), AxeScreen.sizeOf(stale, litScreen = AxeScreen.Size(951, 669)))
  }

  @Test
  fun `a turned app frame a point off from the lit screen, from rounding, still takes its size`() {
    val stale = AxeJsonMapper.parse(app(width = 670, height = 951, label = "Inner"))

    assertEquals(AxeScreen.Size(951, 669), AxeScreen.sizeOf(stale, litScreen = AxeScreen.Size(951, 669)))
  }

  @Test
  fun `an app drawn in a box acts on the whole lit screen, where axe taps land`() {
    val boxed = AxeJsonMapper.parse(boxedApp())

    assertEquals(AxeScreen.Size(951, 669), AxeScreen.sizeOf(boxed, litScreen = AxeScreen.Size(951, 669)))
  }

  @Test
  fun `a boxed app's element is tapped where the box sits on the screen, upright and sideways`() {
    // Measured on a Duo with an app built before it: describe-ui puts the box at 0,0, but iOS
    // centres it, and `axe tap` taps the screen. Upright the box is at 147,142; sideways, 288,1.
    val clear = TrailblazeNodeSelector.withMatch(DriverNodeMatch.IosAxe(labelRegex = "^clear$"))
    screen = boxedApp()

    val upright = manager(litScreen = AxeScreen.Size(669, 951))
    val state = upright.getScreenState()
    val uprightTap = upright.execute(IosDriverAction.TapOnElement(clear, timeoutMs = 1_000))
    val sideways = manager(litScreen = AxeScreen.Size(951, 669))
      .execute(IosDriverAction.TapOnElement(clear, timeoutMs = 1_000))

    assertEquals(669 to 951, state.deviceWidth to state.deviceHeight)
    assertEquals(219 to 589, uprightTap.resolvedX to uprightTap.resolvedY)
    assertEquals(360 to 448, sideways.resolvedX to sideways.resolvedY)
  }

  @Test
  fun `on the cover a boxed app's element is tapped where the zoomed box shows it, at the left edge`() {
    // Measured on a Duo: the cover zooms a 375x667 box to its 678-point height and draws it flush
    // left, so a tap at the box's own spot plus a centring offset misses by about 45 points.
    val clear = TrailblazeNodeSelector.withMatch(DriverNodeMatch.IosAxe(labelRegex = "^clear$"))
    screen = boxedApp()

    val cover = manager(litScreen = AxeScreen.Size(466, 678))
    val state = cover.getScreenState()
    val tap = cover.execute(IosDriverAction.TapOnElement(clear, timeoutMs = 1_000))

    assertEquals(466 to 678, state.deviceWidth to state.deviceHeight)
    assertEquals(73 to 455, tap.resolvedX to tap.resolvedY)
  }

  @Test
  fun `a boxed app's row scrolled out of its box is not on screen, though the screen is bigger`() {
    // Below the box (local y 700) would land at screen y 842, inside the 951-point screen.
    val below = TrailblazeNodeSelector.withMatch(DriverNodeMatch.IosAxe(labelRegex = "^below$"))
    screen = boxedApp()

    val tap = runCatching {
      manager(litScreen = AxeScreen.Size(669, 951)).execute(IosDriverAction.TapOnElement(below, timeoutMs = 300))
    }

    assertEquals(emptyList(), taps)
    assertNull(tap.getOrNull()?.resolvedX)
  }

  @Test
  fun `a boxed app's control straddling its bottom edge is tapped inside the box`() {
    // 640..700 in a 667-point box: whole, its centre (local y 670) would land below the box at 812.
    val straddle = TrailblazeNodeSelector.withMatch(DriverNodeMatch.IosAxe(labelRegex = "^straddle$"))
    screen = boxedApp()

    val tap = manager(litScreen = AxeScreen.Size(669, 951)).execute(IosDriverAction.TapOnElement(straddle, timeoutMs = 1_000))

    assertEquals(219 to 795, tap.resolvedX to tap.resolvedY)
  }

  @Test
  fun `a full-screen app the inner screen reports at the cover's size is not taken for a box`() {
    // Measured on a Duo: the home screen on the upright inner screen reads 466x678, the cover's size.
    val home = AxeJsonMapper.parse(cover)
    val inner = AxeScreen.Size(669, 951)
    val coverSize = { AxeScreen.Size(466, 678) }

    assertEquals(home, AxeScreen.onScreen(home, inner, cover = coverSize))
    assertEquals(inner, AxeScreen.sizeOf(home, inner))
  }

  @Test
  fun `a tree that fills the screen, or is on a one-screen simulator, is not moved`() {
    val full = AxeJsonMapper.parse(inner)
    val boxed = AxeJsonMapper.parse(boxedApp())

    assertEquals(full, AxeScreen.onScreen(full, litScreen = AxeScreen.Size(951, 669)))
    assertEquals(boxed, AxeScreen.onScreen(boxed, litScreen = null))
  }

  @Test
  fun `a tree with no app frame has no size, even with a lit screen size`() {
    // The caller's own fallback (the latest capture's size) keeps a boxed app's box.
    assertNull(AxeScreen.sizeOf(AxeJsonMapper.parse(STATUS_BAR_ROOT), litScreen = AxeScreen.Size(951, 669)))
  }

  @Test
  fun `without a lit screen size the app frame is the size`() {
    val tree = AxeJsonMapper.parse(app(width = 669, height = 951, label = "Inner"))

    assertEquals(AxeScreen.Size(669, 951), AxeScreen.sizeOf(tree, litScreen = null))
  }

  private fun app(width: Int, height: Int, label: String) = "[${rootJson(width, height, label)}]"

  /** An iPhone app built before the Duo, as describe-ui shows it on the inner screen: its box at 0,0. */
  private fun boxedApp() = """
    [{
      "role": "AXApplication",
      "type": "Application",
      "AXLabel": "Boxed",
      "frame": {"x": 0, "y": 0, "width": 375, "height": 667},
      "children": [
        {"role": "AXButton", "type": "Button", "AXLabel": "clear", "frame": {"x": 16, "y": 414, "width": 113, "height": 67}},
        {"role": "AXButton", "type": "Button", "AXLabel": "straddle", "frame": {"x": 16, "y": 640, "width": 113, "height": 60}},
        {"role": "AXButton", "type": "Button", "AXLabel": "below", "frame": {"x": 16, "y": 700, "width": 113, "height": 44}}
      ]
    }]
  """.trimIndent()

  private fun rootJson(width: Int, height: Int, label: String) = """
    {
      "role": "AXApplication",
      "type": "Application",
      "AXLabel": "$label",
      "frame": {"x": 0, "y": 0, "width": $width, "height": $height},
      "children": [
        {
          "role": "AXButton",
          "type": "Button",
          "AXLabel": "Pay",
          "frame": {"x": ${if (width > 466) 800 else 16}, "y": 300, "width": ${if (width > 466) 100 else 370}, "height": 40}
        }
      ]
    }
  """.trimIndent()

  private companion object {
    /** A system root that is not the app: no application role, so it says nothing about the screen. */
    const val STATUS_BAR_ROOT =
      """{"role": "AXGroup", "type": "Group", "AXLabel": "Status", "frame": {"x": 0, "y": 0, "width": 951, "height": 24}}"""
  }
}
