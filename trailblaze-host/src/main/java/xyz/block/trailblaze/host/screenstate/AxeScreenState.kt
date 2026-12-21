package xyz.block.trailblaze.host.screenstate

import xyz.block.trailblaze.capture.video.IosLitScreenRegistry
import xyz.block.trailblaze.api.AnnotationElement
import xyz.block.trailblaze.api.CompactScreenElements
import xyz.block.trailblaze.api.ScreenState
import xyz.block.trailblaze.api.TrailblazeNode
import xyz.block.trailblaze.api.ViewHierarchyTreeNode
import xyz.block.trailblaze.api.toViewHierarchyTreeNode
import xyz.block.trailblaze.devices.TrailblazeDeviceClassifier
import xyz.block.trailblaze.devices.TrailblazeDevicePlatform
import xyz.block.trailblaze.host.axe.AxeCli
import xyz.block.trailblaze.host.axe.AxeJsonMapper
import xyz.block.trailblaze.host.axe.AxeScreen
import xyz.block.trailblaze.host.axe.LitScreenSize
import xyz.block.trailblaze.host.axe.AxeViewportClamp
import xyz.block.trailblaze.util.Console
import xyz.block.trailblaze.util.CoreSimulatorTempFiles

/**
 * [ScreenState] for iOS Simulators driven by the AXe CLI.
 *
 * Parallel to [HostMaestroDriverScreenState] for the Maestro/XCUITest path. Captures the
 * accessibility tree via `axe describe-ui` (JSON is AXe's default output), parses it into
 * a [TrailblazeNode] tree with [xyz.block.trailblaze.api.DriverNodeDetail.IosAxe] detail,
 * and (lazily) captures a PNG screenshot via `simctl io screenshot`. Everything is lazy so CLI
 * flows that only need the tree (snapshot / `fast` mode) never pay for the screenshot.
 */
class AxeScreenState(
  private val udid: String,
  /** The screen size to assume when the capture carries none (a failed read, a tree without an app frame). */
  private val fallbackWidth: Int,
  private val fallbackHeight: Int,
  // Injectable for tests only — production always shells out to the AXe CLI.
  private val describeUi: () -> AxeCli.Result = { AxeCli.describeUi(udid) },
  /**
   * Source of the raw tree. [xyz.block.trailblaze.host.axe.AxeDeviceManager] passes either a fresh
   * read or its shared one (see [xyz.block.trailblaze.host.ios.IosDeviceManager.sharedScreenState]).
   */
  private val readTree: () -> TrailblazeNode? = {
    parseDescribeUi(describeUi(), "AxeScreenState")?.let { tree ->
      val lit = LitScreenSize.default.screen(udid)
      AxeScreen.onScreen(tree, lit?.size, lit?.hinge) { AxeCli.coverSizeOf(udid) }
    }
  },
  /**
   * True when [readTree] may change the screen (it answers a notification alert): the screenshot
   * is then taken after the tree, so both show the screen the read left behind.
   */
  private val readTreeBeforeScreenshot: () -> Boolean = { false },
  // Injectable for tests only — production always shells out to the AXe CLI.
  private val captureScreenshot: () -> ByteArray? = { captureAxeScreenshot(udid) },
  /** The lit screen's size on a multi-screen simulator, the way up it is now; null on one screen. */
  private val litScreenSize: () -> AxeScreen.Size? = { LitScreenSize.default.of(udid) },
) : ScreenState {

  companion object {
    /** Parses one `describe-ui` result; null (with a log line tagged [source]) when it is unusable. */
    internal fun parseDescribeUi(res: AxeCli.Result, source: String): TrailblazeNode? {
      if (!res.success) {
        Console.log("[$source] axe describe-ui failed: ${res.stderr.trim()}")
        return null
      }
      return try {
        AxeJsonMapper.parse(res.stdout)
      } catch (e: Exception) {
        Console.log("[$source] axe describe-ui produced unparseable JSON: ${e.message}")
        null
      }
    }
  }

  override val trailblazeDevicePlatform: TrailblazeDevicePlatform = TrailblazeDevicePlatform.IOS
  override val deviceClassifiers: List<TrailblazeDeviceClassifier> = emptyList()

  /** Raw TrailblazeNode tree straight from AXe — no refs yet. */
  private val parsedTree: TrailblazeNode? by lazy { readTree() }

  /**
   * The screen as THIS capture saw it (see [AxeScreen.sizeOf]): the size changes mid-session with a
   * rotation or a fold, so it is never taken from before the capture.
   */
  private val screenSize: AxeScreen.Size by lazy {
    parsedTree?.let { AxeScreen.sizeOf(it, litScreenSize()) } ?: AxeScreen.Size(fallbackWidth, fallbackHeight)
  }

  override val deviceWidth: Int get() = screenSize.width
  override val deviceHeight: Int get() = screenSize.height

  /**
   * [parsedTree] with off-viewport nodes pruned — the ONLY tree this screen state exposes.
   * `axe describe-ui` spans the whole scroll content, while the Maestro/XCUITest path never
   * sees below-fold content in the first place (XCTest doesn't materialize it) and filters
   * the stragglers via `filterOutOfBounds`. Every consumer of this state — the compact
   * element list and its refs, `findSelectorMatches` / waypoint matching over [trailblazeNodeTree],
   * the Maestro-shaped [viewHierarchy] — must therefore see only on-screen content, or
   * off-viewport elements match on IOS_AXE in exactly the flows the clamp exists to fix
   * (e.g. a sub-10%-visible edge straddler earning a ref whose tap falls back to a blind
   * off-screen coordinate tap).
   *
   * When the clamp prunes EVERY node (transient zero-size frames, a synthetic multi-app
   * root with no bounds), fall back to the unclamped tree — Maestro parity again:
   * `ViewHierarchy.from` keeps the unfiltered tree when `filterOutOfBounds` filters
   * everything (`filtered ?: it`).
   */
  private val clampedTree: TrailblazeNode? by lazy {
    val parsed = parsedTree ?: return@lazy null
    val clamped = AxeViewportClamp.clamp(parsed, screenSize.width, screenSize.height)
    if (clamped == null) {
      System.err.println(
        "[AxeScreenState] viewport clamp pruned every node — falling back to the unclamped tree (Maestro parity)",
      )
    }
    clamped ?: parsed
  }

  /**
   * Compact element list built once over [clampedTree]. Feeds both the text representation
   * (for LLM prompts and snapshot output) and the ref mapping that gets stamped onto
   * [trailblazeNodeTree] so tools like `tap ref=e964` can find their target.
   *
   * Baseline rendering — no bounds / offscreen / all-elements detail, matching the default
   * [CompactScreenElements.buildForIos] / [CompactScreenElements.buildForAndroid] behavior.
   * Callers that need those details (e.g. `trailblaze snapshot --bounds`) re-render the tree
   * externally via [CompactScreenElements.buildForIosAxe] with the desired
   * [xyz.block.trailblaze.api.SnapshotDetail] set.
   */
  private val compactElements: CompactScreenElements? by lazy {
    val tree = clampedTree ?: return@lazy null
    CompactScreenElements.buildForIosAxe(
      tree = tree,
      screenHeight = screenSize.height,
      screenWidth = screenSize.width,
    )
  }

  /**
   * [clampedTree] with refs applied from [compactElements]. Consumers (e.g.
   * `TapTrailblazeTool`) look up nodes by ref — without the refs stamped on, `tap ref=e964`
   * can't find the element even though the snapshot output shows the ref. Selector
   * consumers (`findSelectorMatches`, waypoint matching) resolve against this tree too, so it must
   * be the clamped one: the host driver's equivalent carries no below-fold content, and an
   * unclamped tree here would let off-viewport elements match on IOS_AXE only.
   *
   * Lazy because `applyRefsToTree` is O(n) over the tree and multiple consumers
   * (tool dispatch, logging, SoM annotation) all read this on the hot path.
   */
  override val trailblazeNodeTree: TrailblazeNode? by lazy {
    val tree = clampedTree ?: return@lazy null
    compactElements?.applyRefsToTree(tree) ?: tree
  }

  /**
   * The Maestro-shaped tree, built from the same clamped tree: on the Maestro/XCUITest
   * path this hierarchy comes pre-filtered to on-screen nodes (maestro-client's
   * `ViewHierarchy.from` applies `filterOutOfBounds`), and consumers rely on that — e.g.
   * `scrollUntilTextIsVisible`'s manual loop picks the first match from this tree, so an
   * unclamped below-fold duplicate would hijack the scroll target.
   */
  override val viewHierarchy: ViewHierarchyTreeNode by lazy {
    trailblazeNodeTree?.toViewHierarchyTreeNode()
      ?: error("AxeScreenState: axe describe-ui did not produce a usable view hierarchy")
  }

  override val viewHierarchyTextRepresentation: String? by lazy { compactElements?.text }

  override val annotationElements: List<AnnotationElement>? by lazy {
    compactElements?.buildAnnotationElements()
  }

  override val screenshotBytes: ByteArray? by lazy {
    if (readTreeBeforeScreenshot()) parsedTree
    captureScreenshot()
  }
}

/**
 * One screenshot (taken with `simctl`, see [AxeCli.screenshot]) as PNG bytes; null (with a log line)
 * when it fails. The file `simctl` writes lives where CoreSimulator can write it, see
 * [CoreSimulatorTempFiles]. [capture] takes the UDID and that path.
 */
internal fun captureAxeScreenshot(
  udid: String,
  capture: (udid: String, outputPath: String) -> AxeCli.Result = { id, path -> AxeCli.screenshot(id, path) },
): ByteArray? {
  val tmp = CoreSimulatorTempFiles.createTempFile("axe-screen-", ".png")
  try {
    val startedAtMs = System.currentTimeMillis()
    val res = capture(udid, tmp.absolutePath)
    if (!res.success) {
      System.err.println("[AxeScreenState] screenshot failed: ${res.stderr.trim()}")
      return null
    }
    return tmp.readBytes().also { IosLitScreenRegistry.captured(udid, it, startedAtMs) }
  } finally {
    tmp.delete()
  }
}
