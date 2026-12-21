package xyz.block.trailblaze.host.recording

import io.ktor.util.encodeBase64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import maestro.DeviceInfo
import maestro.Driver
import maestro.device.Platform
import maestro.filterOutOfBounds
import okio.Buffer
import xyz.block.trailblaze.api.TrailblazeNode
import xyz.block.trailblaze.api.ViewHierarchyTreeNode
import xyz.block.trailblaze.device.DeviceScreenChanges
import xyz.block.trailblaze.devices.TrailblazeDeviceId
import xyz.block.trailblaze.devices.TrailblazeDevicePlatform
import xyz.block.trailblaze.mcp.android.ondevice.rpc.GetScreenStateResponse
import xyz.block.trailblaze.recording.ScreenStateProvider
import xyz.block.trailblaze.utils.Ext.toViewHierarchyTreeNode
import xyz.block.trailblaze.viewmatcher.matching.toTrailblazeNode

/**
 * [ScreenStateProvider] for Maestro-backed devices (today: iOS via XCUITest). Wraps a Maestro
 * [Driver] and packages the same calls the legacy `MaestroDeviceScreenStream` was making —
 * `contentDescriptor`, `takeScreenshot`, `deviceInfo` — into a [GetScreenStateResponse] that
 * matches what the on-device Android server returns. That's the whole point of this layer:
 * after this, the recording surface (and the future WASM client) doesn't care whether the
 * device is iOS or Android.
 *
 * **Concurrency.** The [driverMutex] funnel is essential — Maestro's iOS driver talks to a
 * local XCUITest HTTP server that cannot handle concurrent requests; a tap firing while the
 * frame loop is taking a screenshot reliably crashes the connection ("Failed to connect to
 * /127.0.0.1:55545"). The mutex serializes the contentDescriptor + takeScreenshot pair this
 * provider issues so the frame loop and any external Maestro caller (e.g. a dispatched tap)
 * don't trample each other. Pass the SAME mutex instance to any other component that drives
 * the same Maestro driver — the screen stream's tap handler does this.
 */
class MaestroScreenStateProvider(
  private val driver: Driver,
  /**
   * Shared with the screen stream so its `tap` / `swipe` calls serialize through the same
   * mutex this provider uses for its `contentDescriptor + takeScreenshot` pair. Defaulting to
   * a fresh mutex would let taps race screenshots, which the iOS XCUITest server treats as
   * fatal.
   */
  internal val driverMutex: Mutex,
  /**
   * Simulator UDID for the iOS AXe overlay. When set (and the device is an iOS Simulator with
   * `axe` installed), the record/tree capture is enriched with the accessibility content XCUITest
   * dropped. Null on every other path — the tree is Maestro-only, unchanged.
   */
  private val iosUdid: String? = null,
  // Test seam: a counting double proves the frame path shells zero axe; production folds via AxeTreeOverlay.
  private val axeEnricher: suspend (TrailblazeNode?, String, Int, Int) -> TrailblazeNode? =
    AxeTreeOverlay::enrichIosTree,
) : ScreenStateProvider {

  /** The simulator whose screen changes (a fold, a turn) are signalled in [DeviceScreenChanges]. */
  private val screenChangeId = iosUdid?.takeIf { it.isNotBlank() }?.let { TrailblazeDeviceId(it, TrailblazeDevicePlatform.IOS) }

  private fun screenEpoch(): Long = screenChangeId?.let(DeviceScreenChanges::epoch) ?: 0L

  @Volatile private var measured: Pair<DeviceInfo, Long> = screenEpoch().let { epoch -> driver.deviceInfo() to epoch }

  /**
   * The screen's size as last measured. Read once at connect, and again on the next capture after a
   * fold or turn ([DeviceScreenChanges]): an iPhone Duo's screens differ in size, and every read is a
   * round trip to the XCUITest runner, too costly for each frame.
   */
  internal val deviceInfo: DeviceInfo get() = measured.first

  /**
   * [deviceInfo] with the screen-change epoch it is for, re-read when the screen changed since. Call
   * under [driverMutex]; the caller keeps it only once its capture succeeds, so a read taken while
   * the screen could not be told (a failed `axe displays` just after a fold) is measured again.
   */
  private fun currentDeviceInfo(): Pair<DeviceInfo, Long> {
    val epoch = screenEpoch()
    val last = measured
    return if (last.second == epoch) last else driver.deviceInfo() to epoch
  }

  override suspend fun getScreenState(
    includeScreenshot: Boolean,
    @Suppress("UNUSED_PARAMETER") includeTree: Boolean,
  ): GetScreenStateResponse? = capture(includeScreenshot, enrich = false)

  /**
   * Record-path capture: enriches the iOS tree with the accessibility content XCUITest drops so a
   * recorded selector can target it. The user's record/tree fetch routes here; the 200ms mirror
   * loop uses [getScreenState], which is Maestro-only and never shells `axe` — the frame-loop tree
   * is discarded, so enriching it there was pure cost.
   */
  suspend fun getEnrichedScreenState(includeScreenshot: Boolean): GetScreenStateResponse? =
    capture(includeScreenshot, enrich = true)

  private suspend fun capture(includeScreenshot: Boolean, enrich: Boolean): GetScreenStateResponse? {
    // Maestro's `driver.contentDescriptor(false)` IS the cheap path; skipping it on
    // iOS doesn't materially help. Honor includeTree=false at the interface level but
    // don't bother optimizing the iOS branch separately.
    return try {
      val snapshot = driverMutex.withLock {
        val current = currentDeviceInfo()
        val deviceInfo = current.first
        val rawTree = driver.contentDescriptor(false)
        val viewHierarchy = rawTree
          .filterOutOfBounds(width = deviceInfo.widthGrid, height = deviceInfo.heightGrid)
          ?.toViewHierarchyTreeNode()
          ?: ViewHierarchyTreeNode(nodeId = 0)
        val maestroTree = rawTree.toTrailblazeNode(deviceInfo.platform)
        val screenshotBase64: String? = if (includeScreenshot) {
          Buffer().use { sink ->
            driver.takeScreenshot(sink, compressed = false)
            sink.readByteArray().encodeBase64()
          }
        } else {
          null
        }
        measured = current
        Triple(viewHierarchy, maestroTree, screenshotBase64) to deviceInfo
      }
      val (captured, deviceInfo) = snapshot
      val (viewHierarchy, maestroTree, screenshotBase64) = captured
      GetScreenStateResponse(
        viewHierarchy = viewHierarchy,
        screenshotBase64 = screenshotBase64,
        deviceWidth = deviceInfo.widthGrid,
        deviceHeight = deviceInfo.heightGrid,
        trailblazeNodeTree = if (enrich) overlayAxe(maestroTree) else maestroTree,
      )
    } catch (e: Exception) {
      if (e is CancellationException) throw e
      // Device may be transitioning (orientation change, app backgrounding). Caller in the
      // poll loop will retry on the next tick.
      null
    }
  }

  /**
   * Folds the AXe accessibility nodes XCUITest dropped into an iOS Maestro tree via [axeEnricher]
   * (which runs the subprocess off [driverMutex]). Declines — returns the Maestro-only tree — on
   * non-iOS, a missing/blank UDID, or any `axe` error. Reached only from the record/tree path.
   */
  private suspend fun overlayAxe(maestroTree: TrailblazeNode?): TrailblazeNode? {
    val udid = iosUdid?.takeIf { it.isNotBlank() } ?: return maestroTree
    if (deviceInfo.platform != Platform.IOS) return maestroTree
    return axeEnricher(maestroTree, udid, deviceInfo.widthGrid, deviceInfo.heightGrid)
  }
}
