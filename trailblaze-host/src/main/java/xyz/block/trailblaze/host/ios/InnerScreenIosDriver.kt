package xyz.block.trailblaze.host.ios

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt
import xyz.block.trailblaze.capture.video.IosLitScreenRegistry
import xyz.block.trailblaze.device.DeviceScreenChanges
import xyz.block.trailblaze.devices.TrailblazeDeviceId
import xyz.block.trailblaze.devices.TrailblazeDevicePlatform
import maestro.DeviceInfo
import maestro.Driver
import maestro.Point
import maestro.SwipeDirection
import maestro.TreeNode
import maestro.ViewHierarchy
import maestro.device.DeviceOrientation
import okio.Buffer
import okio.Sink
import okio.buffer
import xyz.block.trailblaze.host.axe.AxeCli
import xyz.block.trailblaze.host.axe.AxeScreen
import xyz.block.trailblaze.host.axe.LitScreenRotation
import xyz.block.trailblaze.host.axe.LitScreenSize
import xyz.block.trailblaze.host.screenstate.captureAxeScreenshot

/**
 * Lets the XCUITest driver ([delegate]) work an iPhone Duo's inner screen. XCUITest only ever taps
 * the cover screen, so while the inner screen is lit taps, swipes and screenshots go through AXe,
 * which follows the lit screen. Everything else, the view hierarchy and typing included, stays with
 * [delegate]. On any other simulator everything goes to [delegate], and only a turn is watched: it
 * starts a new piece of the session video, which keeps the way up it started with ([setOrientation]).
 *
 * The hierarchy, [deviceInfo] and the screenshot are the whole lit screen's, as IOS_AXE gives them
 * and as the session video records it, so a report draws each tap where the screen shows it. An app
 * built before the iOS 27 SDK keeps its iPhone-sized window on the inner screen, centred in a box:
 * its hierarchy, in the window's own points, is cut to the window and moved by the box's offset
 * ([boxOf]: centred, except in tabletop landscape, where iOS puts it beside the status column)
 * ([onScreen]), and AXe taps a point where it is given. An app built for the inner screen fills it,
 * and the offset is zero. XCUITest itself reports the app on the inner screen as if laid out from
 * the cover's corner (a 669x951 app at (-203, -273)), so its tree is moved back to the window's
 * origin first ([toWindowSpace]). A driver that reads the app from inside it can report an app
 * filling the inner screen at the cover's size, so that size means the lit screen ([windowOn]).
 *
 * On the cover screen XCUITest still taps, but an app built before the iOS 27 SDK is zoomed to fit
 * the cover and drawn from its left edge, while XCUITest reports it, and takes taps, at its own
 * iPhone size. Its screenshot and recording are the whole cover, so the hierarchy and [deviceInfo]
 * are given in the cover's points ([zoomOnCover]) and each point is zoomed back before XCUITest
 * taps it. A report then draws a tap where the app shows it, as it does for IOS_AXE.
 *
 * A tap or long press there that falls outside the app's box fails: it would land on the black
 * around the app, touch nothing, and still report success.
 *
 * An iPhone Duo is turned with `axe rotate` on either screen: XCUITest's orientations are the
 * cover's, a quarter turn off the inner screen, and the screen keeps the way up it had when the
 * hinge moves, so one tool must keep count of the turns. Each landscape goes to its own side
 * ([LitScreenRotation.rotateToAngle]).
 */
internal class InnerScreenIosDriver(
  private val delegate: Driver,
  private val udid: String,
  private val litScreen: (udid: String) -> LitScreenSize.LitScreen? = { LitScreenSize.default.screen(it) },
  private val axe: Axe = RealAxe,
  /** Turns the Duo to an angle from upright (0, 90 or 270); see [LitScreenRotation.rotateToAngle]. */
  private val rotate: (angle: Int) -> Unit = { LitScreenRotation(udid).rotateToAngle(it) },
  /** The cover screen's size, read once from `axe displays`; null when AXe cannot say. */
  private val coverSize: (udid: String) -> AxeScreen.Size? = ::coverSizeOf,
  private val nowMs: () -> Long = System::currentTimeMillis,
  /** Tells the session video any other simulator turned, with when the turn began; see [IosLitScreenRegistry.turned]. */
  private val screenTurned: (startedAtMs: Long) -> Unit = { IosLitScreenRegistry.turned(udid, it) },
) : Driver by delegate {

  /** The AXe calls this driver makes, replaceable in tests. */
  internal interface Axe {
    fun tap(udid: String, x: Int, y: Int)

    fun touchHold(udid: String, x: Int, y: Int, durationMs: Long)

    fun swipe(udid: String, startX: Int, startY: Int, endX: Int, endY: Int, durationMs: Long)

    /** [count] taps in one AXe session, so they land inside the double-tap window. */
    fun multiTap(udid: String, x: Int, y: Int, count: Int)

    /** PNG bytes of the lit screen, upright, or null when the capture failed. */
    fun screenshot(udid: String): ByteArray?
  }

  private object RealAxe : Axe {
    override fun tap(udid: String, x: Int, y: Int) = AxeCli.tapXy(udid, x, y).orThrow("tap")

    override fun touchHold(udid: String, x: Int, y: Int, durationMs: Long) =
      AxeCli.touchHold(udid, x, y, durationMs).orThrow("touch")

    override fun swipe(udid: String, startX: Int, startY: Int, endX: Int, endY: Int, durationMs: Long) =
      AxeCli.swipe(udid, startX, startY, endX, endY, durationMs).orThrow("swipe")

    override fun multiTap(udid: String, x: Int, y: Int, count: Int) = AxeCli.multiTapXy(udid, x, y, count).orThrow("batch")

    override fun screenshot(udid: String): ByteArray? = captureAxeScreenshot(udid)

    private fun AxeCli.Result.orThrow(command: String) {
      check(success) { "axe $command failed: ${stderr.ifBlank { stdout }.trim()}" }
    }
  }

  /** Where the app's window sits on the lit inner screen; null while the inner screen is not lit. */
  internal data class Box(val x: Int, val y: Int, val width: Int, val height: Int, val screen: AxeScreen.Size)

  /** The orientation XCUITest last turned a simulator other than a Duo to; null until it has. */
  @Volatile private var turnedTo: DeviceOrientation? = null

  /** The screen last read, so a failed read on a known Duo fails rather than taps a screen that may be dark. */
  @Volatile private var lastRead: LitScreenSize.LitScreen? = null

  /**
   * The app's window size on the lit inner screen, keyed by that screen, so a gesture does not cost
   * an XCUITest round trip. [deviceInfo] refreshes it; a launch or stop forgets it ([forgetApp]), so
   * another app, boxed or full screen, is measured afresh.
   */
  @Volatile private var window: Pair<LitScreenSize.LitScreen, AxeScreen.Size>? = null

  /** The app's size as XCUITest reports it on the lit cover screen, keyed by that screen, refreshed by [deviceInfo]. */
  @Volatile private var coverApp: Pair<LitScreenSize.LitScreen, AxeScreen.Size>? = null

  init {
    drivers[udid] = this
  }

  override fun launchApp(appId: String, launchArguments: Map<String, Any>) {
    try {
      delegate.launchApp(appId, launchArguments)
    } finally {
      forgetApp()
    }
  }

  override fun stopApp(appId: String) {
    try {
      delegate.stopApp(appId)
    } finally {
      forgetApp()
    }
  }

  /**
   * Drops the app's measured window and cover size when the app in front may have changed, and says
   * the screen changed, so a reader that measures only after a fold or turn (the recorder) measures
   * again: a boxed app's window must not clip or move the tree of the full-screen app that replaced it.
   */
  private fun forgetApp() {
    window = null
    coverApp = null
    DeviceScreenChanges.signal(TrailblazeDeviceId(udid, TrailblazeDevicePlatform.IOS))
  }

  override fun deviceInfo(): DeviceInfo {
    // The screen lit now, read before the window: a size measured on the cover never lands under the inner screen's key.
    val read = litScreen(udid)
    val info = delegate.deviceInfo()
    if (read != null && !read.inner) {
      val app = AxeScreen.Size(info.widthGrid, info.heightGrid)
      coverApp = read to app
      if (zoomOnCover(read.size, app) == null) return info
      return info.resizedTo(read.size)
    }
    val lit = read?.takeIf { it.inner } ?: return info
    val reported = AxeScreen.Size(info.widthGrid, info.heightGrid)
    window = lit to windowOn(lit, reported, coverSize(udid))
    if (lit.size == reported) return info
    // A boxed window, a turn made by AXe (which XCUITest does not see), or the cover's size: the lit screen.
    return info.resizedTo(lit.size)
  }

  private fun DeviceInfo.resizedTo(size: AxeScreen.Size): DeviceInfo {
    if (widthGrid == 0) return this
    val scale = widthPixels.toDouble() / widthGrid
    return copy(
      widthPixels = (size.width * scale).roundToInt(),
      heightPixels = (size.height * scale).roundToInt(),
      widthGrid = size.width,
      heightGrid = size.height,
    )
  }

  /**
   * How far the lit cover screen zooms the app ([zoomOnCover]); null on the inner screen, on any
   * other simulator, and for an app that fills the cover.
   */
  internal fun coverZoom(): Double? {
    val lit = litScreen(udid)?.takeIf { !it.inner } ?: return null
    val app = coverApp?.takeIf { it.first == lit }?.second
      ?: delegate.deviceInfo().let { AxeScreen.Size(it.widthGrid, it.heightGrid) }.also { coverApp = lit to it }
    return zoomOnCover(lit.size, app)
  }

  /**
   * [coverZoom] from what is already known, without asking XCUITest: for a reader outside this
   * driver, such as the AXe overlay, which runs after this capture's hierarchy has filled it in.
   */
  internal fun knownCoverZoom(): Double? {
    val lit = litScreen(udid)?.takeIf { !it.inner } ?: return null
    val app = coverApp?.takeIf { it.first == lit }?.second ?: return null
    return zoomOnCover(lit.size, app)
  }

  /**
   * [boxOf] from what is already known, without asking XCUITest: for a reader outside this driver,
   * such as the AXe overlay, which runs after this capture's hierarchy has filled it in.
   */
  internal fun knownBox(): Box? {
    val lit = knownInnerScreen() ?: return null
    return window?.second?.let { boxOf(lit, it) }
  }

  /** The lit inner screen the app's window was measured on, or null on the cover or before a measure. */
  internal fun knownInnerScreen(): LitScreenSize.LitScreen? =
    litScreen(udid)?.takeIf { it.inner && window?.first == it }

  /** [point], in the cover's points, in the app's own, where XCUITest taps it. */
  private fun Point.unzoomed(zoom: Double) = Point((x / zoom).roundToInt(), (y / zoom).roundToInt())

  /** A repeated tap armed by [repeatingTaps]; [skip] counts the repeats AXe already made. */
  private class RepeatedTap(val point: Point, val count: Int) {
    var skip = 0
  }

  @Volatile private var repeatedTap: RepeatedTap? = null

  /**
   * Runs [block], in which Maestro repeats a tap at [point] [count] times, one [tap] call at a time.
   * One AXe process per tap lands them further apart than the double-tap window, so on the lit inner
   * screen the first call makes all [count] taps in one AXe session and the repeats are skipped. The
   * calls still pass through every logging layer above this driver. On the cover screen nothing
   * changes.
   */
  fun <T> repeatingTaps(point: Point, count: Int, block: () -> T): T {
    repeatedTap = RepeatedTap(point, count)
    try {
      return block()
    } finally {
      repeatedTap = null
    }
  }

  internal fun box(): Box? {
    val read = litScreen(udid)
    if (read == null) {
      // Once any read has said this is a Duo, XCUITest might tap the dark cover, even before the inner
      // screen was ever read: fail rather than guess. A one-screen simulator never reads a lit screen.
      check(lastRead == null) { "Could not tell which screen of iPhone Duo $udid is lit (axe displays failed)" }
      return null
    }
    lastRead = read
    val lit = read.takeIf { it.inner } ?: return null
    val size = window?.takeIf { it.first == lit }?.second
      ?: delegate.deviceInfo().let { windowOn(lit, AxeScreen.Size(it.widthGrid, it.heightGrid), coverSize(udid)) }
        .also { window = lit to it }
    return boxOf(lit, size)
  }

  /**
   * [point], in the cover's points, where XCUITest takes it: zoomed back to the app's own points
   * when the cover zooms the app, failing when that is past the app's edge, in the strip beside it.
   */
  private fun onCover(point: Point, gesture: String): Point {
    val zoom = coverZoom() ?: return point
    val unzoomed = point.unzoomed(zoom)
    val app = coverApp?.second ?: return unzoomed
    check(unzoomed.x in 0..app.width && unzoomed.y in 0..app.height) {
      "The $gesture at (${point.x}, ${point.y}) on the cover of iPhone Duo $udid is outside the app, which is drawn " +
        "${(app.width * zoom).roundToInt()}x${(app.height * zoom).roundToInt()} from the left edge: it would touch nothing."
    }
    return unzoomed
  }

  /** Fails when [point] on the lit inner screen is outside the app's [box] ([missing]). */
  private fun checkInside(box: Box, point: Point, gesture: String) {
    missing(box, point)?.let { error("The $gesture on iPhone Duo $udid's inner screen $it") }
  }

  /** [point], on the lit inner screen, in the window's own points. */
  override fun tap(point: Point) {
    val repeat = repeatedTap?.takeIf { it.point == point }
    if (repeat != null && repeat.skip > 0) {
      repeat.skip--
      return
    }
    val box = box() ?: return delegate.tap(onCover(point, "tap"))
    checkInside(box, point, "tap")
    if (repeat != null && repeat.count > 1) {
      axe.multiTap(udid, point.x, point.y, repeat.count)
      repeat.skip = repeat.count - 1
    } else {
      axe.tap(udid, point.x, point.y)
    }
  }

  override fun longPress(point: Point) {
    val box = box() ?: return delegate.longPress(onCover(point, "long press"))
    checkInside(box, point, "long press")
    axe.touchHold(udid, point.x, point.y, LONG_PRESS_MS)
  }

  override fun swipe(start: Point, end: Point, durationMs: Long) {
    val box = box() ?: return coverZoom().let { zoom ->
      if (zoom == null) delegate.swipe(start, end, durationMs) else delegate.swipe(start.unzoomed(zoom), end.unzoomed(zoom), durationMs)
    }
    val (from, to) = swipeInWindow(box, start, end)
    swipeIn(box, from, to, durationMs)
  }

  override fun swipe(swipeDirection: SwipeDirection, durationMs: Long) {
    val box = box() ?: return delegate.swipe(swipeDirection, durationMs)
    val (start, end) = across(box, swipeDirection)
    swipeIn(box, start, end, durationMs)
  }

  override fun swipe(elementPoint: Point, direction: SwipeDirection, durationMs: Long) {
    val box = box() ?: return delegate.swipe(coverZoom()?.let { elementPoint.unzoomed(it) } ?: elementPoint, direction, durationMs)
    val from = swipeInWindow(box, elementPoint, elementPoint).first
    swipeIn(box, from, toEdge(box, from, direction), durationMs)
  }

  override fun scrollVertical() {
    val box = box() ?: return delegate.scrollVertical()
    val (start, end) = across(box, SwipeDirection.UP)
    swipeIn(box, start, end, SCROLL_MS)
  }

  override fun setOrientation(orientation: DeviceOrientation) {
    // Only an iPhone Duo reports a lit screen; any other simulator turns with XCUITest as before.
    if (litScreen(udid) == null) {
      check(lastRead == null) { "Could not tell which screen of iPhone Duo $udid is lit (axe displays failed)" }
      val startedAt = nowMs()
      // The way up before the first turn is unknown (an upright window may be upside down), so the
      // first turn always starts a new piece; only a repeat of the last turn is no turn.
      val was = turnedTo
      delegate.setOrientation(orientation)
      turnedTo = orientation
      // The running recording keeps the way up it started with, so a turn starts the next one.
      if (was != orientation) screenTurned(startedAt)
      return
    }
    require(orientation != DeviceOrientation.UPSIDE_DOWN) {
      "An iPhone Duo is turned with axe rotate, which cannot turn it upside down; use PORTRAIT."
    }
    rotate(
      when (orientation) {
        DeviceOrientation.LANDSCAPE_LEFT -> LitScreenRotation.LANDSCAPE_LEFT
        DeviceOrientation.LANDSCAPE_RIGHT -> LitScreenRotation.LANDSCAPE_RIGHT
        else -> 0
      },
    )
  }

  override fun contentDescriptor(excludeKeyboardElements: Boolean): TreeNode {
    val tree = delegate.contentDescriptor(excludeKeyboardElements)
    val box = box() ?: return coverZoom()?.let { zoom -> zoomed(coverApp?.second?.let { withinApp(tree, it) } ?: tree, zoom) } ?: tree
    return onScreen(toWindowSpace(tree, box), box)
  }

  override fun takeScreenshot(out: Sink, compressed: Boolean) {
    box() ?: return coverScreenshot(out, compressed)
    val png = axe.screenshot(udid) ?: error("Could not capture the inner screen of $udid")
    out.buffer().use { it.write(png) }
  }

  /** XCUITest's screenshot of the cover, its shape told to the video too (see [IosLitScreenRegistry.captured]). */
  private fun coverScreenshot(out: Sink, compressed: Boolean) {
    val startedAtMs = nowMs()
    val png = Buffer().also { delegate.takeScreenshot(it, compressed) }.readByteArray()
    IosLitScreenRegistry.captured(udid, png, startedAtMs)
    out.buffer().use { it.write(png) }
  }

  /** Set by a swipe on the inner screen, which can fling a list on after the finger lifts; see [waitForAppToSettle]. */
  private val swiped = AtomicBoolean(false)

  /**
   * XCUITest judges a still screen from the cover's screenshots, which do not change while the inner
   * screen is lit, so after a fling it answers at once and the next tap lands where the list was
   * still gliding. After a swipe on the inner screen, the app's hierarchy is read until two reads in
   * a row agree ([awaitStill]). Anything else waits as XCUITest does, as before.
   */
  override fun waitUntilScreenIsStatic(timeoutMs: Long): Boolean {
    if (!swiped.getAndSet(false) || box() == null) return delegate.waitUntilScreenIsStatic(timeoutMs)
    return awaitStill(timeoutMs)
  }

  override fun waitForAppToSettle(initialHierarchy: ViewHierarchy?, appId: String?, timeoutMs: Int?): ViewHierarchy? {
    if (!swiped.getAndSet(false) || box() == null) return delegate.waitForAppToSettle(initialHierarchy, appId, timeoutMs)
    awaitStill(SETTLE_TIMEOUT_MS)
    // As XCUITest answers once the screen is still: the caller reads the hierarchy itself.
    return null
  }

  /** Whether two hierarchy reads in a row agree before [timeoutMs] runs out. */
  internal fun awaitStill(timeoutMs: Long): Boolean {
    val deadline = nowMs() + timeoutMs
    var last = delegate.contentDescriptor(false)
    while (nowMs() < deadline) {
      val next = delegate.contentDescriptor(false)
      if (next == last) return true
      last = next
    }
    return false
  }

  private fun swipeIn(box: Box, start: Point, end: Point, durationMs: Long) {
    axe.swipe(udid, box.x + start.x, box.y + start.y, box.x + end.x, box.y + end.y, durationMs)
    swiped.set(true)
  }

  internal companion object {
    private val drivers = ConcurrentHashMap<String, InnerScreenIosDriver>()

    /** The driver last built for simulator [udid], or null when none was. */
    fun forDevice(udid: String): InnerScreenIosDriver? = drivers[udid]

    /** How far simulator [udid]'s cover zooms its app ([knownCoverZoom]); null when it does not, or no driver is built for it. */
    fun coverZoomOf(udid: String): Double? = forDevice(udid)?.knownCoverZoom()

    /** Where simulator [udid]'s app sits on its lit inner screen ([knownBox]); null on the cover, or when no driver is built for it. */
    fun innerBoxOf(udid: String): Box? = forDevice(udid)?.knownBox()

    /** The lit inner screen [innerBoxOf] places simulator [udid]'s app on; null on the cover, or when no driver is built for it. */
    fun innerScreenOf(udid: String): LitScreenSize.LitScreen? = forDevice(udid)?.knownInnerScreen()

    /** Where iOS puts an app's [window] on the [lit] inner screen ([AxeScreen.boxOrigin]). */
    fun boxOf(lit: LitScreenSize.LitScreen, window: AxeScreen.Size): Box {
      val size = AxeScreen.Size(window.width.coerceAtMost(lit.size.width), window.height.coerceAtMost(lit.size.height))
      val (x, y) = AxeScreen.boxOrigin(lit.size, size, lit.hinge)
      return Box(x, y, size.width, size.height, lit.size)
    }

    /**
     * Why a gesture at [point] on the lit inner screen misses the app in [box], or null when it is
     * inside (edges included). An app that fills the screen never misses. Taps come from the app's own
     * tree, so one outside its window is a miscomputed point: it fails, whether it lands on the black
     * around the app or on tabletop landscape's status column, which belongs to iOS, not the app.
     */
    fun missing(box: Box, point: Point): String? {
      if (box.width == box.screen.width && box.height == box.screen.height) return null
      if (point.x in box.x..box.x + box.width && point.y in box.y..box.y + box.height) return null
      return "at (${point.x}, ${point.y}) is outside the app's ${box.width}x${box.height} window at " +
        "(${box.x}, ${box.y}): it would not touch the app."
    }

    /** As long as the XCUITest driver holds on the cover screen, so both legs of a trail match. */
    const val LONG_PRESS_MS = 3_000L
    const val SCROLL_MS = 333L

    /** As long as XCUITest waits for a still screen before an action. */
    const val SETTLE_TIMEOUT_MS = 3_000L


    /** A swipe across the middle of the window, the way [direction] points. */
    fun across(box: Box, direction: SwipeDirection): Pair<Point, Point> {
      fun at(x: Double, y: Double) = Point((box.width * x).roundToInt(), (box.height * y).roundToInt())
      return when (direction) {
        SwipeDirection.UP -> at(0.5, 0.7) to at(0.5, 0.3)
        SwipeDirection.DOWN -> at(0.5, 0.3) to at(0.5, 0.7)
        SwipeDirection.LEFT -> at(0.8, 0.5) to at(0.2, 0.5)
        SwipeDirection.RIGHT -> at(0.2, 0.5) to at(0.8, 0.5)
      }
    }

    /**
     * A swipe from [start] to [end] on the screen, in [box]'s window. A swipe starting on the app keeps
     * its points. One starting outside it would not reach the app (it would touch the black around it, or
     * the status column in tabletop landscape). Such points are fractions of the screen (Maestro's relative swipes, and its scrolls from the screen's centre,
     * which in tabletop landscape is left of the app), so they are put at the same fractions of the window.
     */
    fun swipeInWindow(box: Box, start: Point, end: Point): Pair<Point, Point> {
      if (missing(box, start) == null) return Point(start.x - box.x, start.y - box.y) to Point(end.x - box.x, end.y - box.y)
      fun scaled(point: Point) = Point(
        (point.x.toDouble() * box.width / box.screen.width).roundToInt(),
        (point.y.toDouble() * box.height / box.screen.height).roundToInt(),
      )
      return scaled(start) to scaled(end)
    }

    /** From [from] nine tenths of the way to the window's edge, the way [direction] points, so it never turns back. */
    fun toEdge(box: Box, from: Point, direction: SwipeDirection): Point = when (direction) {
      SwipeDirection.UP -> Point(from.x, (from.y * 0.1).roundToInt())
      SwipeDirection.DOWN -> Point(from.x, from.y + ((box.height - from.y) * 0.9).roundToInt())
      SwipeDirection.LEFT -> Point((from.x * 0.1).roundToInt(), from.y)
      SwipeDirection.RIGHT -> Point(from.x + ((box.width - from.x) * 0.9).roundToInt(), from.y)
    }

    /**
     * The app's window on the lit inner screen, from the [reported] size. XCUITest never sees a turn
     * made with `axe rotate`, so an app that turned with the screen is still reported upright: a
     * window the lit screen's size turned sideways is the lit screen. A driver that reads the app
     * from inside it can report the [cover] screen's size for an app that fills the inner screen; an app built before the iOS 27
     * SDK cannot ask for that Duo-only size (its box is a standard iPhone's), so it is the lit screen too.
     */
    fun windowOn(lit: LitScreenSize.LitScreen, reported: AxeScreen.Size, cover: AxeScreen.Size? = null): AxeScreen.Size =
      if (reported.sameShapeAs(lit.size) || (cover != null && reported.sameShapeAs(cover))) lit.size else reported

    /** The same size either way up. */
    private fun AxeScreen.Size.sameShapeAs(other: AxeScreen.Size) =
      (width == other.width && height == other.height) || (width == other.height && height == other.width)

    /**
     * How far the cover [screen] zooms an [app] of that size: an app built before the iOS 27 SDK
     * keeps an iPhone's size, which the cover scales up to fit and draws from its left edge. Null for
     * an app that fills the screen, or one that does not fit it (turned the other way).
     */
    fun zoomOnCover(screen: AxeScreen.Size, app: AxeScreen.Size): Double? {
      if (app.width <= 0 || app.height <= 0 || app.width > screen.width || app.height > screen.height) return null
      if (screen.width - app.width <= 1 && screen.height - app.height <= 1) return null
      return minOf(screen.width.toDouble() / app.width, screen.height.toDouble() / app.height)
    }

    /** [root] with every bound times [zoom], from the app's points into the cover's. */
    fun zoomed(root: TreeNode, zoom: Double): TreeNode {
      fun z(v: String) = (v.toInt() * zoom).roundToInt()
      val bounds = root.attributes["bounds"]?.let { b ->
        BOUNDS.matchEntire(b)?.destructured?.let { (x1, y1, x2, y2) -> "[${z(x1)},${z(y1)}][${z(x2)},${z(y2)}]" } ?: b
      }
      val attributes = if (bounds == null) root.attributes else root.attributes.toMutableMap().also { it["bounds"] = bounds }
      return root.copy(attributes = attributes, children = root.children.map { zoomed(it, zoom) })
    }

    /**
     * [root] cut to an [app] of that size: subtrees wholly outside it, such as a list's rows scrolled
     * out of view, are dropped, and a node straddling its edge keeps only the part inside. Zoomed onto
     * the cover, anything past the app's edge would land in the black strip beside it, inside the
     * cover's bounds, and be offered as an on-screen tap target the app never draws.
     */
    fun withinApp(root: TreeNode, app: AxeScreen.Size): TreeNode {
      fun keep(node: TreeNode): TreeNode? {
        val children = node.children.mapNotNull { keep(it) }
        val bounds = node.attributes["bounds"]
        val (x1, y1, x2, y2) = BOUNDS.matchEntire(bounds.orEmpty())?.destructured?.toList()?.map { it.toInt() }
          ?: return node.copy(children = children)
        val outside = x2 <= 0 || y2 <= 0 || x1 >= app.width || y1 >= app.height
        if (outside) return if (children.isEmpty()) null else node.copy(children = children)
        val clipped = "[${x1.coerceIn(0, app.width)},${y1.coerceIn(0, app.height)}][${x2.coerceIn(0, app.width)},${y2.coerceIn(0, app.height)}]"
        val attributes = if (clipped == bounds) node.attributes else node.attributes.toMutableMap().also { it["bounds"] = clipped }
        return node.copy(attributes = attributes, children = children)
      }
      return root.copy(children = root.children.mapNotNull { keep(it) })
    }

    /** [udid]'s cover screen size (see [AxeCli.coverSizeOf]). */
    fun coverSizeOf(udid: String): AxeScreen.Size? = AxeCli.coverSizeOf(udid)

    private val BOUNDS = Regex("""\[(-?\d+),(-?\d+)]\[(-?\d+),(-?\d+)]""")

    /**
     * [root] with each app window that XCUITest placed off the window's origin moved back to it: a
     * node the size of [box], either way up, whose bounds start elsewhere, with everything under it.
     * The offset is the same in both orientations (measured against `axe describe-ui`). Other windows
     * (the status bar, the keyboard) are already in screen space and are left alone, as is a tree
     * already in window space, like the one an in-app driver reads.
     */
    fun toWindowSpace(root: TreeNode, box: Box): TreeNode {
      fun offset(node: TreeNode): Pair<Int, Int>? {
        val (x1, y1, x2, y2) = BOUNDS.matchEntire(node.attributes["bounds"].orEmpty())?.destructured ?: return null
        val x = x1.toInt()
        val y = y1.toInt()
        val width = x2.toInt() - x
        val height = y2.toInt() - y
        // XCUITest keeps the app's frame upright after a turn, while laying its children out sideways.
        val isWindow = (width == box.width && height == box.height) || (width == box.height && height == box.width)
        return (x to y).takeIf { isWindow && (x != 0 || y != 0) }
      }
      fun shift(node: TreeNode, dx: Int, dy: Int): TreeNode {
        val bounds = node.attributes["bounds"]?.let { b ->
          BOUNDS.matchEntire(b)?.destructured?.let { (x1, y1, x2, y2) ->
            "[${x1.toInt() - dx},${y1.toInt() - dy}][${x2.toInt() - dx},${y2.toInt() - dy}]"
          } ?: b
        }
        val attributes = if (bounds == null) node.attributes else node.attributes.toMutableMap().also { it["bounds"] = bounds }
        return node.copy(attributes = attributes, children = node.children.map { shift(it, dx, dy) })
      }
      offset(root)?.let { (dx, dy) -> return shift(root, dx, dy) }
      return root.copy(children = root.children.map { child -> offset(child)?.let { (dx, dy) -> shift(child, dx, dy) } ?: child })
    }

    /**
     * [root], in the window's own points, on the lit screen: moved by [box]'s offset. A window smaller
     * than the screen is cut to it first ([withinApp]), or a row scrolled out of the box would land in
     * the black around it and pass as on screen.
     */
    fun onScreen(root: TreeNode, box: Box): TreeNode {
      if (box.width == box.screen.width && box.height == box.screen.height) return root
      return shifted(withinApp(root, AxeScreen.Size(box.width, box.height)), box.x, box.y)
    }

    /** [root] with every bound moved by [dx], [dy]. */
    private fun shifted(root: TreeNode, dx: Int, dy: Int): TreeNode {
      val bounds = root.attributes["bounds"]?.let { b ->
        BOUNDS.matchEntire(b)?.destructured?.let { (x1, y1, x2, y2) ->
          "[${x1.toInt() + dx},${y1.toInt() + dy}][${x2.toInt() + dx},${y2.toInt() + dy}]"
        } ?: b
      }
      val attributes = if (bounds == null) root.attributes else root.attributes.toMutableMap().also { it["bounds"] = bounds }
      return root.copy(attributes = attributes, children = root.children.map { shifted(it, dx, dy) })
    }
  }
}
