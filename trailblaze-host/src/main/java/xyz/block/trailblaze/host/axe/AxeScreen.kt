package xyz.block.trailblaze.host.axe

import kotlin.math.abs
import kotlin.math.roundToInt
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import xyz.block.trailblaze.api.DriverNodeDetail
import xyz.block.trailblaze.api.TrailblazeNode
import xyz.block.trailblaze.device.DeviceScreenChanges
import xyz.block.trailblaze.devices.TrailblazeDeviceId
import xyz.block.trailblaze.devices.TrailblazeDevicePlatform

/**
 * The size of one simulator's screen as the latest capture saw it. One per simulator
 * ([forSimulator]), shared by every [AxeDeviceManager] on it: a one-shot MCP or CLI call builds a
 * new manager per tool, and a size kept per manager would be lost with it.
 *
 * The screen can change size mid-session (a rotation, a fold), so the size is read from each
 * capture ([sizeOf]), never fixed at connect. [DeviceScreenChanges] says when what was seen is
 * stale: a size observed before the latest signal is [latest] but not [sizeSince] it.
 */
class AxeScreen {

  /** Screen size in points, the space `describe-ui` frames and `axe tap` use. */
  data class Size(val width: Int, val height: Int)

  private class Observed(val size: Size, val epoch: Long, val app: TrailblazeNode.Bounds?)

  private val observed = AtomicReference<Observed?>(null)

  /**
   * Records [size], read from a capture started in [epoch] (see [DeviceScreenChanges.epoch]). A
   * capture from an older epoch than the one recorded is dropped: it finished late, and its size
   * is from before the screen changed.
   */
  fun observe(size: Size, epoch: Long, app: TrailblazeNode.Bounds? = null) {
    observed.updateAndGet { current -> if (current != null && current.epoch > epoch) current else Observed(size, epoch, app) }
  }

  /**
   * Where the app sits on the screen when a capture in [epoch] or later saw it drawn in a box smaller
   * than the screen (an app built for a smaller iPhone, see [onScreen]); null when it fills the
   * screen, or the screen has changed since.
   */
  fun boxSince(epoch: Long): TrailblazeNode.Bounds? {
    val seen = observed.get()?.takeIf { it.epoch >= epoch } ?: return null
    val app = seen.app ?: return null
    val inside = app.left >= 0 && app.top >= 0 && app.right <= seen.size.width + 1 && app.bottom <= seen.size.height + 1
    val smaller = app.width < seen.size.width - 1 || app.height < seen.size.height - 1
    return app.takeIf { inside && smaller }
  }

  /** The size the latest capture saw, however long ago; null before the first. */
  fun latest(): Size? = observed.get()?.size

  /** The size a capture saw in [epoch] or later, or null when the screen has changed since. */
  fun sizeSince(epoch: Long): Size? = observed.get()?.takeIf { it.epoch >= epoch }?.size

  companion object {
    private val bySimulator = ConcurrentHashMap<String, AxeScreen>()

    /** The one [AxeScreen] for simulator [udid]. */
    fun forSimulator(udid: String): AxeScreen = bySimulator.getOrPut(udid) { AxeScreen() }

    /** The current [DeviceScreenChanges.epoch] of simulator [udid]. */
    fun epochOf(udid: String): Long =
      DeviceScreenChanges.epoch(TrailblazeDeviceId(udid, TrailblazeDevicePlatform.IOS))

    /**
     * The screen size a captured tree reports: the frame of its `AXApplication` root, which is as
     * big as the screen. A capture of several roots (a synthetic root with no bounds of its own)
     * answers with its largest `AXApplication`. Null when the tree carries no usable frame.
     */
    fun sizeOf(root: TrailblazeNode): Size? =
      appFrame(root)?.takeIf { it.width > 0 && it.height > 0 }?.let { Size(it.width, it.height) }

    /**
     * [sizeOf], checked against [litScreen], the lit screen's size the way up it is now (see
     * [LitScreenSize]). After a rotation on the iPhone Duo's inner screen the app's frame keeps its
     * old shape, the screen turned sideways, so a frame that is [litScreen] turned sideways takes
     * [litScreen]'s size. So does a frame no bigger than [litScreen]: either an app built for a
     * smaller screen, drawn in a box that [onScreen] moves to where it sits (`axe tap` taps the
     * screen, not the box; on the cover the box fills the height only), or a full-screen app AXe
     * reports at the cover's size. A tree with no app
     * frame answers null, as [sizeOf] does, so callers keep their own fallback.
     */
    fun sizeOf(root: TrailblazeNode, litScreen: Size?): Size? {
      val app = sizeOf(root) ?: return null
      if (litScreen == null) return app
      return if (turned(app, litScreen) || fitsIn(app, litScreen)) litScreen else app
    }

    /**
     * [root] in screen space. `describe-ui` gives an app drawn in a box (an iPhone app built before
     * the iPhone Duo) frames inside that box, with the box at 0,0, while `axe tap` and `axe
     * screenshot` see the whole screen. Measured on a Duo: the inner screen centres the box at its
     * own size, and the [cover] screen zooms it to fit (upright, to the cover's height) at the left
     * edge. So each frame moves to the box's place on [litScreen], after anything outside the box is
     * dropped, centred unless [hinge] puts it beside the status column ([boxOrigin]). A frame at the cover's size is not a box: on the inner screen AXe can report a
     * full-screen app (the home screen, an app built for the Duo) at the cover's size. That tree, any
     * other, and every tree on a one-screen simulator ([litScreen] null) comes back as it is.
     */
    fun onScreen(root: TrailblazeNode, litScreen: Size?, hinge: FoldState? = null, cover: () -> Size? = { null }): TrailblazeNode {
      if (litScreen == null) return root
      val frame = appFrame(root) ?: return root
      val app = Size(frame.width, frame.height)
      if (frame.left != 0 || frame.top != 0 || !smaller(app, litScreen)) return root
      val coverSize = cover()
      if (coverSize != null && sameEitherWay(app, coverSize)) return root
      // Clipped to the box first: once the screen is the viewport, a row scrolled out of the box would
      // otherwise land in the black around it and pass as on screen. Nothing left keeps the whole tree,
      // as the viewport clamp does. A control straddling the box's edge keeps only its part inside, so
      // its centre, where it is tapped, is inside the box too (as IOS_HOST cuts it).
      val inBox = (AxeViewportClamp.clamp(root, app.width, app.height) ?: root).clippedTo(app)
      if (coverSize != null && sameEitherWay(litScreen, coverSize)) {
        val zoom = minOf(litScreen.width.toDouble() / app.width, litScreen.height.toDouble() / app.height)
        return inBox.placed(dx = 0, dy = 0, zoom = zoom)
      }
      val (dx, dy) = boxOrigin(litScreen, app, hinge)
      return inBox.placed(dx = dx, dy = dy, zoom = 1.0)
    }

    /**
     * Where iOS puts the top-left corner of an [app] window smaller than the [litScreen] inner screen.
     * Measured on an iPhone Duo with a 375x667 app built before the iOS 27 SDK: centred when open,
     * either way up, and in tabletop portrait; in tabletop landscape, either side, against the status
     * column on the screen's right ([TABLETOP_STATUS_COLUMN]), at x 496 of 951 rather than 288. Both
     * landscape sides place it alike, in the points of the way up the screen is. AXe reports no box:
     * its frames are in the window's own points.
     */
    fun boxOrigin(litScreen: Size, app: Size, hinge: FoldState?): Pair<Int, Int> {
      val besideStatusColumn = hinge == FoldState.TABLETOP && litScreen.width > litScreen.height && app.width < litScreen.width
      val x = if (besideStatusColumn) (litScreen.width - TABLETOP_STATUS_COLUMN - app.width).coerceAtLeast(0) else (litScreen.width - app.width) / 2
      return x to (litScreen.height - app.height) / 2
    }

    /** The status column on the right of the inner screen in tabletop landscape, in points (951 - 496 - 375). */
    const val TABLETOP_STATUS_COLUMN = 80

    // Within a point: AXe's sizes are fractional, and each side is rounded on its own.
    private fun turned(app: Size, litScreen: Size) =
      abs(app.width - litScreen.height) <= 1 && abs(app.height - litScreen.width) <= 1

    private fun same(app: Size, other: Size) = abs(app.width - other.width) <= 1 && abs(app.height - other.height) <= 1

    private fun smaller(app: Size, litScreen: Size) =
      app.width < litScreen.width - 1 && app.height < litScreen.height - 1

    private fun fitsIn(app: Size, litScreen: Size) =
      app.width <= litScreen.width + 1 && app.height <= litScreen.height + 1

    private fun sameEitherWay(app: Size, other: Size) = same(app, other) || turned(app, other)

    /** [root] with every bound times [zoom]: a boxed app's frames, from its own points into the cover's. */
    internal fun zoomed(root: TrailblazeNode, zoom: Double): TrailblazeNode = root.placed(dx = 0, dy = 0, zoom = zoom)

    private fun TrailblazeNode.clippedTo(app: Size): TrailblazeNode = copy(
      bounds = bounds?.let {
        TrailblazeNode.Bounds(
          it.left.coerceIn(0, app.width),
          it.top.coerceIn(0, app.height),
          it.right.coerceIn(0, app.width),
          it.bottom.coerceIn(0, app.height),
        )
      },
      children = children.map { it.clippedTo(app) },
    )

    private fun TrailblazeNode.placed(dx: Int, dy: Int, zoom: Double): TrailblazeNode {
      fun Int.on(offset: Int) = (this * zoom).roundToInt() + offset
      return copy(
        bounds = bounds?.let { TrailblazeNode.Bounds(it.left.on(dx), it.top.on(dy), it.right.on(dx), it.bottom.on(dy)) },
        children = children.map { it.placed(dx, dy, zoom) },
      )
    }

    /**
     * The `AXApplication` frame of a captured tree, or of its largest one when the root is a
     * synthetic multi-root. Null when no node says `AXApplication`: another root, such as a status
     * bar alone, is not as big as the screen. May be 0x0.
     */
    fun appFrame(root: TrailblazeNode): TrailblazeNode.Bounds? =
      (listOf(root) + root.children)
        .filter { (it.driverDetail as? DriverNodeDetail.IosAxe)?.role == "AXApplication" }
        .mapNotNull { it.bounds }
        .maxByOrNull { it.width.toLong() * it.height }
  }
}
