package xyz.block.trailblaze.host.ios

import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.lang.reflect.Proxy
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import maestro.DeviceInfo
import maestro.Driver
import maestro.Point
import maestro.SwipeDirection
import maestro.TreeNode
import maestro.device.DeviceOrientation
import maestro.device.Platform
import okio.Buffer
import xyz.block.trailblaze.device.DeviceScreenChanges
import xyz.block.trailblaze.devices.TrailblazeDeviceId
import xyz.block.trailblaze.devices.TrailblazeDevicePlatform
import xyz.block.trailblaze.host.axe.AxeScreen
import xyz.block.trailblaze.host.axe.FoldState
import xyz.block.trailblaze.host.axe.LitScreenSize

class InnerScreenIosDriverTest {

  /** What the XCUITest driver was asked to do. */
  private val xcuitest = mutableListOf<String>()

  /** How many times the XCUITest driver was asked for the window size. */
  private var deviceInfoReads = 0

  /** The app's window in points, as XCUITest reports it. */
  private var window = 375 to 667

  /** The tree XCUITest reports. */
  private var tree = TreeNode()

  /** Trees XCUITest reports first, one per read, before [tree]. */
  private val trees = ArrayDeque<TreeNode>()

  /** How many times the XCUITest driver was asked for the tree. */
  private var treeReads = 0

  /** The XCUITest driver, with the window an app built before the iOS 27 SDK keeps: 375x667 points. */
  private val delegate = Proxy.newProxyInstance(Driver::class.java.classLoader, arrayOf(Driver::class.java)) { _, method, args ->
    when (method.name) {
      "deviceInfo" -> DeviceInfo(Platform.IOS, window.first * 3, window.second * 3, window.first, window.second).also { deviceInfoReads++ }
      "contentDescriptor" -> (trees.removeFirstOrNull() ?: tree).also { treeReads++ }
      "takeScreenshot" -> (args[0] as okio.Sink).use { it.write(Buffer().writeUtf8("cover"), 5) }.let { null }
      "waitUntilScreenIsStatic" -> true.also { xcuitest += "${method.name}(${args?.joinToString().orEmpty()})" }
      else -> null.also { xcuitest += "${method.name}(${args?.joinToString().orEmpty()})" }
    }
  } as Driver

  private class FakeAxe(private val png: ByteArray? = null) : InnerScreenIosDriver.Axe {
    val calls = mutableListOf<String>()

    override fun tap(udid: String, x: Int, y: Int) {
      calls += "tap $x,$y"
    }

    override fun touchHold(udid: String, x: Int, y: Int, durationMs: Long) {
      calls += "hold $x,$y"
    }

    override fun swipe(udid: String, startX: Int, startY: Int, endX: Int, endY: Int, durationMs: Long) {
      calls += "swipe $startX,$startY -> $endX,$endY"
    }

    override fun multiTap(udid: String, x: Int, y: Int, count: Int) {
      calls += "tap $x,$y x$count"
    }

    override fun screenshot(udid: String): ByteArray? = png
  }

  private val innerLandscape = LitScreenSize.LitScreen(AxeScreen.Size(951, 669), inner = true)
  private val cover = LitScreenSize.LitScreen(AxeScreen.Size(466, 678), inner = false)

  /** Each angle the Duo was asked to turn to: 0 portrait, 270 LANDSCAPE_LEFT, 90 LANDSCAPE_RIGHT. */
  private val turns = mutableListOf<Int>()

  /** A clock that moves on 250ms each time it is read, about a hierarchy read's cost. */
  private var clockMs = 0L

  /** When each turn of a simulator other than a Duo began, as the session video is told. */
  private val videoTurns = mutableListOf<Long>()

  private fun driver(lit: LitScreenSize.LitScreen?, axe: FakeAxe) =
    InnerScreenIosDriver(
      delegate,
      "duo",
      litScreen = { lit },
      axe = axe,
      rotate = { turns += it },
      coverSize = { cover.size },
      nowMs = { clockMs.also { clockMs += 250 } },
      screenTurned = { videoTurns += it },
    )

  /** A list row at [y], as a gliding list reports it. */
  private fun rowAt(y: Int) = TreeNode(children = listOf(node("[0,$y][375,${y + 56}]")))

  @Test
  fun `after a swipe on the inner screen a settle waits until two reads of the hierarchy agree, not XCUITest's cover`() {
    val axe = FakeAxe()
    val driver = driver(innerLandscape, axe)
    driver.swipe(SwipeDirection.UP, 300)
    // A list gliding to a stop: a row moves, then holds.
    trees += listOf(rowAt(400), rowAt(330), rowAt(300), rowAt(300))

    val settled = driver.waitUntilScreenIsStatic(3_000)

    assertEquals(true, settled)
    assertEquals(0, trees.size)
    assertEquals(emptyList(), xcuitest)
  }

  @Test
  fun `a list that keeps moving is not still once the wait runs out`() {
    val driver = driver(innerLandscape, FakeAxe())
    driver.swipe(Point(187, 500), Point(187, 100), 300)
    trees += (0 until 40).map { rowAt(100 + it * 10) }

    assertEquals(false, driver.waitUntilScreenIsStatic(3_000))
  }

  @Test
  fun `without a swipe, or on the cover, a settle is XCUITest's own`() {
    driver(innerLandscape, FakeAxe()).waitUntilScreenIsStatic(3_000)
    val cover = driver(cover, FakeAxe())
    cover.swipe(SwipeDirection.UP, 300)
    cover.waitUntilScreenIsStatic(3_000)

    assertEquals(0, treeReads)
    assertEquals(listOf("waitUntilScreenIsStatic(3000)", "swipe(UP, 300)", "waitUntilScreenIsStatic(3000)"), xcuitest)
  }


  @Test
  fun `on the inner screen a tap goes through AXe, at the point on the screen`() {
    val axe = FakeAxe()

    // Measured on an app built before the iOS 27 SDK: the box is at (288, 1), so a row at (187, 349) in the app is at (475, 350).
    driver(innerLandscape, axe).tap(Point(475, 350))

    assertEquals(listOf("tap 475,350"), axe.calls)
    assertEquals(emptyList(), xcuitest)
  }

  @Test
  fun `on the cover screen, or a simulator with one screen, XCUITest taps as before`() {
    val axe = FakeAxe()

    driver(cover, axe).tap(Point(10, 20))
    driver(null, axe).longPress(Point(30, 40))

    assertEquals(emptyList(), axe.calls)
    assertEquals(listOf("tap(Point(x=10, y=20))", "longPress(Point(x=30, y=40))"), xcuitest)
  }

  @Test
  fun `an app that fills the inner screen is tapped where it says`() {
    val axe = FakeAxe()
    val fills = LitScreenSize.LitScreen(AxeScreen.Size(375, 667), inner = true)

    driver(fills, axe).tap(Point(100, 200))

    assertEquals(listOf("tap 100,200"), axe.calls)
  }

  @Test
  fun `swipes and long presses on the inner screen go where the screen has them, a swipe by direction across the box`() {
    val axe = FakeAxe()
    val driver = driver(innerLandscape, axe)

    driver.longPress(Point(288, 1))
    driver.swipe(Point(298, 601), Point(298, 101), 400)
    driver.swipe(SwipeDirection.UP, 400)
    driver.swipe(Point(338, 301), SwipeDirection.LEFT, 400)

    assertEquals(
      listOf(
        "hold 288,1",
        "swipe 298,601 -> 298,101",
        "swipe 476,468 -> 476,201",
        "swipe 338,301 -> 293,301",
      ),
      axe.calls,
    )
  }

  @Test
  fun `a swipe from an element near the edge still goes towards it`() {
    val axe = FakeAxe()

    // The top row, 20 points down: a swipe up ends above it, not back down the window.
    driver(innerLandscape, axe).swipe(Point(388, 21), SwipeDirection.UP, 400)

    assertEquals(listOf("swipe 388,21 -> 388,3"), axe.calls)
  }

  @Test
  fun `when the lit screen cannot be read after the inner screen was lit, a tap fails rather than tapping the cover`() {
    val axe = FakeAxe()
    var lit: LitScreenSize.LitScreen? = innerLandscape
    val driver = InnerScreenIosDriver(delegate, "duo", litScreen = { lit }, axe = axe, coverSize = { cover.size })
    driver.tap(Point(300, 10))

    lit = null
    assertFailsWith<IllegalStateException> { driver.tap(Point(300, 20)) }

    assertEquals(listOf("tap 300,10"), axe.calls)
    assertEquals(emptyList(), xcuitest)
  }

  @Test
  fun `when the lit screen cannot be read after a tap on the cover, a tap fails rather than guessing the cover`() {
    // An unfold between the two taps leaves the cover dark; the failed read cannot say so.
    val axe = FakeAxe()
    var lit: LitScreenSize.LitScreen? = cover
    val driver = InnerScreenIosDriver(delegate, "duo", litScreen = { lit }, axe = axe, coverSize = { cover.size })
    driver.tap(Point(1, 1))
    val coverTaps = xcuitest.toList()

    lit = null
    assertFailsWith<IllegalStateException> { driver.tap(Point(10, 20)) }

    assertEquals(coverTaps, xcuitest)
    assertEquals(emptyList(), axe.calls)
  }

  @Test
  fun `a double tap on the inner screen is one AXe session, and Maestro's repeat is skipped`() {
    val axe = FakeAxe()
    val driver = driver(innerLandscape, axe)

    // Maestro repeats the tap one call at a time; both calls still reach the driver, and so its loggers.
    driver.repeatingTaps(Point(475, 350), 2) { repeat(2) { driver.tap(Point(475, 350)) } }
    driver.tap(Point(475, 350))

    assertEquals(listOf("tap 475,350 x2", "tap 475,350"), axe.calls)
  }

  @Test
  fun `a double tap on the cover screen is left to XCUITest`() {
    val axe = FakeAxe()
    val driver = driver(cover, axe)

    driver.repeatingTaps(Point(10, 20), 2) { repeat(2) { driver.tap(Point(10, 20)) } }

    assertEquals(emptyList(), axe.calls)
    assertEquals(listOf("tap(Point(x=10, y=20))", "tap(Point(x=10, y=20))"), xcuitest)
  }

  @Test
  fun `a window measured on the cover screen is never used for the inner screen`() {
    val axe = FakeAxe()
    var lit: LitScreenSize.LitScreen = innerLandscape
    tree = TreeNode(children = listOf(node("[0,0][375,667]")))
    val driver = InnerScreenIosDriver(delegate, "duo", litScreen = { lit }, axe = axe, coverSize = { cover.size })
    val before = driver.contentDescriptor(false).allBounds()

    // Folded: the first cover capture reads the window, which is the cover's size.
    lit = cover
    window = 382 to 644
    driver.deviceInfo()
    driver.tap(Point(0, 0))

    // Unfolded again: the app is back in its 375x667 window, centred at (288, 1).
    lit = innerLandscape
    window = 375 to 667

    assertEquals(listOf(null, "[288,1][663,668]"), before)
    assertEquals(before, driver.contentDescriptor(false).allBounds())
  }

  @Test
  fun `the window size is read once per screen, not once per gesture`() {
    val axe = FakeAxe()
    var lit = innerLandscape
    val driver = InnerScreenIosDriver(delegate, "duo", litScreen = { lit }, axe = axe, coverSize = { cover.size })

    repeat(3) { driver.swipe(SwipeDirection.UP, 400) }
    assertEquals(1, deviceInfoReads)

    // Turned upright: the screen changed, so the window is read again.
    lit = LitScreenSize.LitScreen(AxeScreen.Size(669, 951), inner = true)
    driver.swipe(SwipeDirection.UP, 400)

    assertEquals(2, deviceInfoReads)
    assertEquals(List(3) { "swipe 476,468 -> 476,201" } + "swipe 335,609 -> 335,342", axe.calls)
  }

  @Test
  fun `another app launched on the inner screen is measured afresh, and the screen is said to have changed`() {
    val axe = FakeAxe()
    val driver = InnerScreenIosDriver(delegate, "duo-launch", litScreen = { innerLandscape }, axe = axe, coverSize = { cover.size })
    val device = TrailblazeDeviceId("duo-launch", TrailblazeDevicePlatform.IOS)
    driver.swipe(SwipeDirection.UP, 400)
    assertEquals(375, driver.knownBox()?.width)
    val before = DeviceScreenChanges.epoch(device)

    // A boxed app gives way to one that fills the inner screen.
    window = 951 to 669
    driver.launchApp("com.example.full", emptyMap())
    assertEquals(null, driver.knownBox(), "the boxed app's window is forgotten")
    driver.swipe(SwipeDirection.UP, 400)

    assertEquals(2, deviceInfoReads)
    assertEquals(951, driver.knownBox()?.width)
    assertEquals(before + 1, DeviceScreenChanges.epoch(device))
  }

  @Test
  fun `the inner screen's screenshot is the whole screen, as its video records it`() {
    // A 3x capture of the landscape inner screen: black, with the app's box white.
    val screen = BufferedImage(951 * 3, 669 * 3, BufferedImage.TYPE_INT_RGB)
    screen.createGraphics().apply { color = Color.WHITE; fillRect(288 * 3, 1 * 3, 375 * 3, 667 * 3); dispose() }
    val png = ByteArrayOutputStream().also { ImageIO.write(screen, "png", it) }.toByteArray()
    val out = Buffer()

    driver(innerLandscape, FakeAxe(png)).takeScreenshot(out, compressed = false)

    val shot = ImageIO.read(ByteArrayInputStream(out.readByteArray()))
    assertEquals(951 * 3 to 669 * 3, shot.width to shot.height)
    assertEquals(Color.BLACK.rgb, shot.getRGB(0, 0))
    assertEquals(Color.WHITE.rgb, shot.getRGB(300 * 3, 300 * 3))
  }

  @Test
  fun `the cover screen's screenshot is XCUITest's own`() {
    val out = Buffer()

    driver(cover, FakeAxe()).takeScreenshot(out, compressed = false)

    assertEquals("cover", out.readUtf8())
  }

  @Test
  fun `an iPhone Duo is turned with AXe on either screen, each landscape to its own side, and any other simulator with XCUITest`() {
    driver(innerLandscape, FakeAxe()).setOrientation(DeviceOrientation.PORTRAIT)
    driver(cover, FakeAxe()).setOrientation(DeviceOrientation.LANDSCAPE_LEFT)
    driver(innerLandscape, FakeAxe()).setOrientation(DeviceOrientation.LANDSCAPE_RIGHT)
    driver(null, FakeAxe()).setOrientation(DeviceOrientation.LANDSCAPE_LEFT)

    assertEquals(listOf(0, 270, 90), turns)
    assertEquals(listOf("setOrientation(LANDSCAPE_LEFT)"), xcuitest)
  }

  @Test
  fun `any other simulator's video starts a new piece at each turn XCUITest makes, from when it began`() {
    val plain = driver(null, FakeAxe())

    plain.setOrientation(DeviceOrientation.PORTRAIT)
    plain.setOrientation(DeviceOrientation.LANDSCAPE_LEFT)
    plain.setOrientation(DeviceOrientation.LANDSCAPE_LEFT)
    plain.setOrientation(DeviceOrientation.LANDSCAPE_RIGHT)
    plain.setOrientation(DeviceOrientation.PORTRAIT)

    // A first turn of an unknown way up, a turn, a repeat, the other side, and back: four turns.
    assertEquals(listOf(0L, 250L, 750L, 1000L), videoTurns)
    assertEquals(5, xcuitest.count { it.startsWith("setOrientation") })
  }

  @Test
  fun `the way up before the first turn is unknown, so an upright window turned upright still starts a new piece`() {
    // An upright window may be upside down, and turning that upright is a half turn.
    driver(null, FakeAxe()).setOrientation(DeviceOrientation.PORTRAIT)

    assertEquals(listOf(0L), videoTurns)
    assertEquals(listOf("setOrientation(PORTRAIT)"), xcuitest, "the turn reads nothing else from XCUITest")
  }

  @Test
  fun `an iPhone Duo is not turned upside down`() {
    assertFailsWith<IllegalArgumentException> { driver(innerLandscape, FakeAxe()).setOrientation(DeviceOrientation.UPSIDE_DOWN) }

    assertEquals(emptyList(), turns)
    assertEquals(emptyList(), xcuitest)
  }

  @Test
  fun `a boxed app is centred on the inner screen except in tabletop landscape, where it sits beside the status column`() {
    // Measured on an iPhone Duo with a 375x667 app built before the iOS 27 SDK, both landscape sides alike.
    val app = AxeScreen.Size(375, 667)
    fun at(width: Int, height: Int, hinge: FoldState) =
      InnerScreenIosDriver.boxOf(LitScreenSize.LitScreen(AxeScreen.Size(width, height), inner = true, hinge = hinge), app).let { it.x to it.y }

    assertEquals(147 to 142, at(669, 951, FoldState.OPEN))
    assertEquals(288 to 1, at(951, 669, FoldState.OPEN))
    assertEquals(147 to 142, at(669, 951, FoldState.TABLETOP))
    assertEquals(496 to 1, at(951, 669, FoldState.TABLETOP))
    // A hinge AXe did not report is placed as open.
    assertEquals(288 to 1, InnerScreenIosDriver.boxOf(innerLandscape, app).let { it.x to it.y })
  }

  @Test
  fun `an app filling the inner screen in tabletop landscape is not moved`() {
    val screen = AxeScreen.Size(951, 669)
    val box = InnerScreenIosDriver.boxOf(LitScreenSize.LitScreen(screen, inner = true, hinge = FoldState.TABLETOP), screen)

    assertEquals(0 to 0, box.x to box.y)
  }

  @Test
  fun `in tabletop landscape a boxed app's tree and taps land where iOS draws it`() {
    // A row at (187, 148) in the window: measured, a raw axe tap at (683, 149) opened it, the centred (475, 149) did nothing.
    tree = TreeNode(children = listOf(node("[0,0][375,667]", node("[167,128][207,168]"))))
    val tabletop = LitScreenSize.LitScreen(AxeScreen.Size(951, 669), inner = true, hinge = FoldState.TABLETOP)
    val axe = FakeAxe()
    val driver = driver(tabletop, axe)

    assertEquals(listOf(null, "[496,1][871,668]", "[663,129][703,169]"), driver.contentDescriptor(false).allBounds())
    driver.tap(Point(683, 149))

    assertEquals(listOf("tap 683,149"), axe.calls)
  }

  @Test
  fun `in tabletop landscape a swipe from the screen's centre, left of the app, is put at the same place in the app`() {
    val tabletop = LitScreenSize.LitScreen(AxeScreen.Size(951, 669), inner = true, hinge = FoldState.TABLETOP)
    val axe = FakeAxe()
    val driver = driver(tabletop, axe)

    // A relative swipe from 50%,50% to 50%,30% of the screen, and Maestro's scroll from the screen's centre.
    driver.swipe(Point(475, 334), Point(475, 200), 400)
    driver.swipe(Point(475, 334), SwipeDirection.UP, 400)
    // A swipe that starts on the app keeps its points.
    driver.swipe(Point(683, 500), Point(683, 100), 400)

    assertEquals(listOf("swipe 683,334 -> 683,200", "swipe 683,334 -> 683,34", "swipe 683,500 -> 683,100"), axe.calls)
  }

  @Test
  fun `a tap or long press outside a boxed app's window on the inner screen fails rather than touching the black around it`() {
    val axe = FakeAxe()
    val driver = driver(innerLandscape, axe)

    val tap = assertFailsWith<IllegalStateException> { driver.tap(Point(100, 300)) }
    assertFailsWith<IllegalStateException> { driver.longPress(Point(700, 300)) }
    assertFailsWith<IllegalStateException> { driver.repeatingTaps(Point(900, 10), 2) { driver.tap(Point(900, 10)) } }
    driver.tap(Point(288, 1))
    driver.tap(Point(663, 668))

    assertEquals(true, "outside the app's 375x667 window at (288, 1)" in tap.message.orEmpty(), tap.message)
    assertEquals(listOf("tap 288,1", "tap 663,668"), axe.calls)
    assertEquals(emptyList(), xcuitest)
  }

  @Test
  fun `the miss check is the box, edges included, and never fails an app that fills the screen`() {
    val box = InnerScreenIosDriver.Box(496, 1, 375, 667, AxeScreen.Size(951, 669))

    assertEquals(null, InnerScreenIosDriver.missing(box, Point(683, 149)))
    assertEquals(null, InnerScreenIosDriver.missing(box, Point(871, 668)))
    assertEquals(true, InnerScreenIosDriver.missing(box, Point(475, 149)) != null)
    assertEquals(true, InnerScreenIosDriver.missing(box, Point(683, 669)) != null)
    val full = InnerScreenIosDriver.Box(0, 0, 951, 669, AxeScreen.Size(951, 669))
    assertEquals(null, InnerScreenIosDriver.missing(full, Point(2000, 2000)))
  }

  @Test
  fun `on the cover a tap in the strip beside a zoomed app fails rather than reaching XCUITest`() {
    // A 375x667 app zoomed 678/667 is drawn 381 points wide; x 420 is in the black strip beside it.
    val driver = driver(cover, FakeAxe())
    driver.deviceInfo()

    assertFailsWith<IllegalStateException> { driver.tap(Point(420, 300)) }
    driver.tap(Point(381, 678))

    assertEquals(listOf("tap(Point(x=375, y=667))"), xcuitest)
  }

  private fun node(bounds: String, vararg children: TreeNode) = TreeNode(mutableMapOf("bounds" to bounds), children.toList())

  private fun TreeNode.allBounds(): List<String?> = listOf(attributes["bounds"]) + children.flatMap { it.allBounds() }

  @Test
  fun `XCUITest's tree for an app filling the inner screen is moved from the cover's corner to the window`() {
    // Measured on the Duo test app: the 669x951 app at (-203, -273), its Corner button at (365, 585).
    window = 669 to 951
    val statusBar = node("[0,0][669,951]")
    tree = TreeNode(children = listOf(node("[-203,-273][466,678]", node("[365,585][442,620]")), statusBar))
    val upright = LitScreenSize.LitScreen(AxeScreen.Size(669, 951), inner = true)

    val moved = driver(upright, FakeAxe()).contentDescriptor(false)

    assertEquals(listOf(null, "[0,0][669,951]", "[568,858][645,893]", "[0,0][669,951]"), moved.allBounds())
  }

  @Test
  fun `on the inner screen a boxed app's tree is moved into its box, and what lies outside the box is dropped`() {
    // An in-app driver's tree is in its window's points, like this one; a row scrolled below the window is not on screen.
    tree = TreeNode(children = listOf(node("[0,0][375,667]", node("[10,20][30,40]"), node("[0,700][375,756]"))))
    val driver = driver(innerLandscape, FakeAxe())

    val info = driver.deviceInfo()

    assertEquals(951 to 669, info.widthGrid to info.heightGrid)
    assertEquals(951 * 3 to 669 * 3, info.widthPixels to info.heightPixels)
    assertEquals(listOf(null, "[288,1][663,668]", "[298,21][318,41]"), driver.contentDescriptor(false).allBounds())
  }

  @Test
  fun `the tree of an app filling the cover screen is left as it is`() {
    window = 466 to 678
    tree = TreeNode(children = listOf(node("[0,0][466,678]", node("[10,20][30,40]"))))
    assertEquals(tree, driver(cover, FakeAxe()).contentDescriptor(false))
  }

  @Test
  fun `on the cover an app built before the iOS 27 SDK is given in the cover's points, zoomed to fit from the left edge`() {
    // Measured on an app built before the iOS 27 SDK: the cover draws its 375x667 window 678/667 larger, from (0,0); XCUITest
    // reports and taps it at 375x667, and its screenshot is the whole 466x678 cover.
    tree = TreeNode(children = listOf(node("[0,0][375,667]", node("[187,176][219,196]"))))
    val axe = FakeAxe()
    val driver = driver(cover, axe)

    val info = driver.deviceInfo()
    val zoomed = driver.contentDescriptor(false)
    driver.tap(Point(206, 189))
    driver.swipe(Point(190, 474), Point(190, 203), 300)

    assertEquals(466 to 678, info.widthGrid to info.heightGrid)
    assertEquals(466 * 3 to 678 * 3, info.widthPixels to info.heightPixels)
    assertEquals(listOf(null, "[0,0][381,678]", "[190,179][223,199]"), zoomed.allBounds())
    assertEquals(listOf("tap(Point(x=203, y=186))", "swipe(Point(x=187, y=466), Point(x=187, y=200), 300)"), xcuitest)
    assertEquals(emptyList(), axe.calls)
  }

  @Test
  fun `on the cover a control scrolled out of the app's view is not zoomed into the strip beside it`() {
    // At 375x667 zoomed 678/667, a button at x 400..440 would land at 407..447: past the 381 points
    // the app is drawn in, but inside the 466-point cover, so it would read as on screen.
    // One straddling the edge at 350..400 keeps only its part inside the app, so its centre is drawn.
    tree = TreeNode(
      children = listOf(node("[0,0][375,667]", node("[187,176][219,196]"), node("[400,200][440,244]"), node("[350,300][400,344]"))),
    )
    val driver = driver(cover, FakeAxe())
    driver.deviceInfo()

    assertEquals(
      listOf(null, "[0,0][381,678]", "[190,179][223,199]", "[356,305][381,350]"),
      driver.contentDescriptor(false).allBounds(),
    )
  }

  @Test
  fun `after an AXe turn XCUITest still reports the window upright, so the lit screen's size is used`() {
    // Measured on the Duo test app turned to landscape: XCUITest reports 669x951 and the app's frame
    // upright at (-203, -273), with Corner laid out sideways at (563, 303); AXe has it at (766, 577).
    window = 669 to 951
    tree = TreeNode(children = listOf(node("[-203,-273][466,678]", node("[563,303][640,338]"))))
    val axe = FakeAxe()
    val driver = driver(innerLandscape, axe)

    val info = driver.deviceInfo()
    val moved = driver.contentDescriptor(false)
    driver.tap(Point(804, 594))

    assertEquals(951 to 669, info.widthGrid to info.heightGrid)
    assertEquals(951 * 3 to 669 * 3, info.widthPixels to info.heightPixels)
    assertEquals(listOf(null, "[0,0][669,951]", "[766,576][843,611]"), moved.allBounds())
    assertEquals(listOf("tap 804,594"), axe.calls)
  }

  @Test
  fun `an app filling the inner screen but reported at the cover's size gets the lit screen as its window`() {
    // Measured on an app built with the iOS 27 SDK and an in-app driver: its device info stays 466x678
    // on the inner screen, while its own tree and AXe both have the window at 951x669.
    window = 466 to 678
    val axe = FakeAxe()
    val driver = driver(innerLandscape, axe)

    val info = driver.deviceInfo()
    driver.tap(Point(100, 200))
    val upright = driver(LitScreenSize.LitScreen(AxeScreen.Size(669, 951), inner = true), FakeAxe())

    assertEquals(951 to 669, info.widthGrid to info.heightGrid)
    assertEquals(951 * 3 to 669 * 3, info.widthPixels to info.heightPixels)
    assertEquals(listOf("tap 100,200"), axe.calls)
    assertEquals(669 to 951, upright.deviceInfo().let { it.widthGrid to it.heightGrid })
  }
}
