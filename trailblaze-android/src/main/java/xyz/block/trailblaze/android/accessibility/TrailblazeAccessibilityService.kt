package xyz.block.trailblaze.android.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.UiAutomation
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.Path
import android.graphics.Point
import android.graphics.Rect
import android.hardware.HardwareBuffer
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.text.Spanned
import android.text.style.ClickableSpan
import android.view.Display
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.datetime.Clock
import maestro.TreeNode
import xyz.block.trailblaze.AdbCommandUtil
import xyz.block.trailblaze.InstrumentationUtil
import xyz.block.trailblaze.android.AndroidSdkVersion
import xyz.block.trailblaze.api.stripLocalizationKeyMarkers
import xyz.block.trailblaze.api.CaptureCoverage
import xyz.block.trailblaze.devices.TrailblazeAndroidDeviceCategory
import xyz.block.trailblaze.devices.TrailblazeDeviceId
import xyz.block.trailblaze.devices.TrailblazeDevicePlatform
import xyz.block.trailblaze.devices.TrailblazeDriverType
import xyz.block.trailblaze.tracing.TrailblazeTracer
import xyz.block.trailblaze.util.Console
import xyz.block.trailblaze.util.PollingUtils

/**
 * Category for every span this file records — the accessibility framework operations underneath the
 * driver. Kept distinct from the driver's own category so a profile can separate "the framework took
 * this long" from "the driver asked for it this many times".
 */
private const val ACCESSIBILITY_TRACE_CAT = "androidAccessibility"

/**
 * Accessibility service for Trailblaze.
 *
 * This service is used to interact with the Android accessibility framework. It provides methods to
 * perform gestures, capture screenshots, and manage the accessibility state.
 */
class TrailblazeAccessibilityService : AccessibilityService() {

  override fun onServiceConnected() {
    super.onServiceConnected()
    Console.log("${this::class.simpleName} onServiceConnected")
    accessibilityServiceInstance = this
    // Reset per-bind diagnostic gates so a re-bind (e.g., user toggles accessibility off/on)
    // gets its own breadcrumb if the new bind also lacks window enumeration. Without this,
    // a debug session where someone disables and re-enables the service would never see
    // the fallback warning twice — even if the second bind is also broken.
    windowsFallbackLogged.set(false)
    lastStableTree = null
    val intent = Intent().apply { action = ACTION_SERVICE_READY }
    applicationContext.sendBroadcast(intent)
  }

  override fun onCreate() {
    super.onCreate()
    Console.log("${this::class.simpleName} onCreate")
  }

  override fun onAccessibilityEvent(event: AccessibilityEvent) {
    // Track the timestamp of meaningful UI events for settle detection.
    // Only event types that indicate actual UI mutations — not noise like announcements.
    when (event.eventType) {
      AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
        lastUiEventTimestampMs = Clock.System.now().toEpochMilliseconds()
        uiEventCount.incrementAndGet()
        // Track the foreground activity class from window state changes — but ONLY when the
        // event is confirmed to come from a TYPE_APPLICATION window. IMEs, System UI,
        // toasts, and accessibility overlays all fire TYPE_WINDOW_STATE_CHANGED with their
        // own className; if any of those overwrites currentActivityClass the V3 verifier
        // sees the wrong "Activity:" in its screen state header and refuses to mark
        // text-entry steps complete (the LLM thinks input isn't finalized and loops).
        val cls = event.className?.toString() ?: return
        if (!cls.contains('.')) return
        when (applicationWindowVerdict(event)) {
          WindowVerdict.APPLICATION -> synchronized(activityLock) {
            currentActivityClass = cls
            pendingActivity = null
          }
          // A new activity's window can announce itself before the window list includes it. Keep
          // the class and decide once the window is listed, instead of dropping it: dropping it
          // left the previous activity's name on the screen until some later event.
          WindowVerdict.NOT_LISTED_YET -> {
            Console.log("[activity] ${cls.substringAfterLast('.')} announced before its window was listed; pending")
            synchronized(activityLock) { pendingActivity = PendingActivity(event.windowId, cls) }
          }
          WindowVerdict.OTHER -> Unit
        }
      }
      AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
      AccessibilityEvent.TYPE_VIEW_SCROLLED,
      AccessibilityEvent.TYPE_WINDOWS_CHANGED,
      AccessibilityEvent.TYPE_VIEW_CLICKED -> {
        // TYPE_VIEW_CLICKED is the only settle signal canvas widgets emit on the ACTION_CLICK
        // route (ExploreByTouchHelper virtual views) — gesture-path clicks emit nothing.
        lastUiEventTimestampMs = Clock.System.now().toEpochMilliseconds()
        uiEventCount.incrementAndGet()
      }
      AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
        // Not a settle signal, but the stability signature reads only a text's length, so an
        // equal-length edit is invisible to it. Counting it keeps [StableTreeMemo] from reusing
        // a verdict across the edit.
        uiEventCount.incrementAndGet()
      }
    }
  }

  override fun onDestroy() {
    super.onDestroy()
    restoreSoftKeyboardIfPending()
    accessibilityServiceInstance = null
  }

  /**
   * Outcome of [waitForChangeSince]. Distinguishes "the UI was already quiet at entry" from
   * "the UI was in flux, then changed and settled" so the caller doesn't treat an already-settled
   * reaction as a missed change.
   */
  enum class WaitForChangeOutcome {
    /** The UI was already settled at entry (last event older than the quiet window). */
    ALREADY_SETTLED,

    /** The UI was in flux at entry, then changed and settled within the timeout. */
    CHANGED_AND_SETTLED,

    /** The UI never changed-and-settled within the timeout. */
    TIMED_OUT,
  }

  companion object {

    /**
     * When running in accessibility, the concept of instanceId doesn't apply as we're running on a
     * single device and cannot differentiate ourselves. We could consider the device serial number,
     * but this value is the adb name which we don't have access to.
     */
    internal val DEFAULT_TRAILBLAZE_ACCESSIBILITY_DEVICE_ID: TrailblazeDeviceId =
      TrailblazeDeviceId(
        instanceId = TrailblazeDriverType.ANDROID_ONDEVICE_ACCESSIBILITY.name,
        trailblazeDevicePlatform = TrailblazeDevicePlatform.ANDROID,
      )
    const val ACTION_SERVICE_READY = "xyz.block.trailblaze.SERVICE_READY"

    /**
     * Post-gesture settle time in milliseconds. Set to 0 because event-based settling
     * via [waitForSettled] handles this — the old 200ms blind sleep is redundant when
     * [AccessibilityDeviceManager] calls waitForSettled after every action.
     */
    @Volatile var postGestureSettleTimeMs: Long = 0L

    /**
     * Timestamp of the last meaningful UI accessibility event. Updated by [onAccessibilityEvent]
     * for event types that indicate actual UI mutations (window/content changes, scrolls).
     *
     * Volatile since it's written on the main thread (accessibility events) and read from worker
     * threads (settle detection).
     */
    @Volatile internal var lastUiEventTimestampMs: Long = 0L

    /**
     * How many events have moved [lastUiEventTimestampMs]. A count rather than the timestamp,
     * because two events in the same millisecond must still read as a change.
     */
    internal val uiEventCount = AtomicLong(0)

    /** See [StableTreeMemo]. Cleared on every service bind and by [forgetStableTree]. */
    @Volatile private var lastStableTree: StableTreeMemo<CaptureCoverage>? = null

    /**
     * Drops the remembered stable tree, so the next capture waits out the full quiet window. Called
     * before the driver dispatches input: an action's effect can reach the tree before any event
     * reports it (gesture clicks raise none, and content events are throttled), and the capture
     * straight after an action is the one the settle gate exists for.
     */
    fun forgetStableTree() {
      lastStableTree = null
      lastQuietVerdictEventCount = null
    }

    /**
     * [uiEventCount] when [waitForSettled] last found the screen quiet, or null once this driver has
     * dispatched input since. Read only when [SettleSwitches.REUSE_QUIET_VERDICT_SYSPROP] is on.
     */
    @Volatile private var lastQuietVerdictEventCount: Long? = null

    /**
     * [uiEventCount] when the last post-action settle went quiet AFTER seeing the action's own
     * events, or null when it saw none. Good for the next [waitForSettled] only, which consumes it.
     * Read only when [SettleSwitches.REUSE_QUIET_VERDICT_SYSPROP] is on.
     */
    @Volatile private var postActionQuietEventCount: Long? = null

    /** [waitForSettled]'s default grace; a caller passing more is a post-action settle. */
    private const val DEFAULT_SETTLE_GRACE_MS = 50L

    /** The class name of the current foreground activity, tracked from accessibility events. */
    @Volatile internal var currentActivityClass: String? = null

    /**
     * A window-state change whose window was not in the window list yet when it arrived. See
     * [resolvePendingActivity].
     */
    internal data class PendingActivity(val windowId: Int, val className: String)

    @Volatile private var pendingActivity: PendingActivity? = null

    /**
     * Guards [currentActivityClass] and [pendingActivity] together: a capture thread resolving a
     * pending activity must not overwrite a newer one the event thread recorded meanwhile.
     */
    private val activityLock = Any()

    /** Returns the short name of the current foreground activity (e.g., "HomeActivity"). */
    fun getCurrentActivity(): String? {
      resolvePendingActivity()
      return currentActivityClass?.substringAfterLast('.')?.takeIf { it.isNotBlank() }
    }

    /**
     * Settles a [pendingActivity] against the window list as it is now: adopted when its window
     * turned out to be an application window, dropped when it turned out to be anything else, and
     * kept while the window is still not listed.
     */
    private fun resolvePendingActivity() {
      val pending = pendingActivity ?: return
      // Read the window list outside the lock; it is a binder call.
      val windows = getServiceWindows()
      val verdict = pendingActivityVerdict(pending.windowId, windows?.map { it.id to it.type })
      synchronized(activityLock) {
        // A newer window-state change replaced or cleared this one while the list was read.
        if (pendingActivity !== pending) return
        when (verdict) {
          WindowVerdict.APPLICATION -> {
            Console.log("[activity] ${pending.className.substringAfterLast('.')} adopted once its window was listed")
            currentActivityClass = pending.className
            pendingActivity = null
          }
          WindowVerdict.OTHER -> pendingActivity = null
          WindowVerdict.NOT_LISTED_YET -> Unit
        }
      }
    }

    /**
     * Package of the foreground application window, or null when it cannot be established.
     *
     * The same fact [captureMergedScreenTrees] reports as `foregroundAppId`, read on its own: one
     * window-root resolve and one `packageName`, no tree walk and no refresh. Cheap enough for
     * [InProcessIdleForegroundGate] to consult on every settle gate.
     *
     * Null means "unknown", never "no app" — the service not being bound, an unreadable window
     * list mid-transition and a blank package all collapse to it, and every caller must treat
     * unknown as "do not change behaviour" rather than as evidence about which app is in front.
     */
    fun foregroundAppIdOrNull(): String? {
      if (!isServiceRunning()) return null
      return try {
        val root = getApplicationWindowRoot() ?: return null
        try {
          root.packageName?.toString()?.takeIf { it.isNotBlank() }
        } finally {
          root.recycle()
        }
      } catch (t: Throwable) {
        null
      }
    }

    @Volatile private var accessibilityServiceInstance: TrailblazeAccessibilityService? = null

    /** Returns true if the accessibility service is currently running and available. */
    fun isServiceRunning(): Boolean = accessibilityServiceInstance != null

    private fun requireService(): TrailblazeAccessibilityService =
      accessibilityServiceInstance
        ?: error(
          "TrailblazeAccessibilityService is not running. " +
            "Ensure it is enabled in Settings → Accessibility."
        )

    val appContext: Context
      get() = requireService().applicationContext

    /**
     * Waits for the UI to settle by monitoring accessibility events. Uses an adaptive debounce:
     *
     * 1. Records the event timestamp at call time.
     * 2. Polls rapidly — if new events have arrived (UI is actively updating), skips the grace
     *    period entirely since the OS is clearly processing.
     * 3. If no events have arrived yet, waits up to [maxGracePeriodMs] for the first event before
     *    starting quiet-window detection. This prevents false "already settled" when called
     *    immediately after dispatching a gesture.
     * 4. Once events stop flowing, waits for [quietWindowMs] of silence before declaring settled.
     *
     * @param quietWindowMs Duration of silence (no UI events) required to consider the UI settled.
     * @param maxGracePeriodMs Maximum time to wait for the first event if none have arrived yet.
     *   Skipped entirely if events are already flowing.
     * @param timeoutMs Maximum total time to wait before giving up. Returns false if exceeded.
     * @return true if the UI settled within the timeout, false if timed out.
     */
    fun waitForSettled(
      quietWindowMs: Long = 100L,
      maxGracePeriodMs: Long = 50L,
      timeoutMs: Long = 5_000L,
      // Cooperative cancellation for callers that race this wait against another settle signal
      // (see [InProcessIdleSettleClient.raceIdleAgainstHeuristic]) — a lost race must stop polling
      // instead of running to [timeoutMs]. Returns false; the winner already settled.
      earlyExit: () -> Boolean = { false },
    ): Boolean {
      val startTime = Clock.System.now().toEpochMilliseconds()
      val eventTimestampAtEntry = lastUiEventTimestampMs
      // EXPERIMENTAL, off by default — see [SettleSwitches.REUSE_QUIET_VERDICT_SYSPROP]. Only a
      // pre-action wait (the default grace) may reuse; the post-action settle passes a longer grace
      // and always waits, and any input this driver dispatches drops the verdict first.
      if (maxGracePeriodMs <= DEFAULT_SETTLE_GRACE_MS) {
        // One-shot: only the wait straight after an action may use that action's verdict.
        val afterAction = postActionQuietEventCount
        postActionQuietEventCount = null
        if (SettleSwitches.reuseQuietVerdictEnabled()) {
          val proven = lastQuietVerdictEventCount
          if (proven != null && proven == uiEventCount.get()) {
            Console.log("UI settled after 0ms (quiet verdict reused; no UI events or input since)")
            return true
          }
          if (afterAction != null && afterAction == uiEventCount.get()) {
            Console.log("UI settled after 0ms (the action's settle saw it react and go quiet; no UI events since)")
            return true
          }
        }
      }

      if (maxGracePeriodMs > DEFAULT_SETTLE_GRACE_MS) postActionQuietEventCount = null
      val pollIntervalMs = 16L // ~1 frame at 60fps for responsive polling
      var sawNewEvent = false

      while (true) {
        if (earlyExit()) return false

        val now = Clock.System.now().toEpochMilliseconds()
        val elapsed = now - startTime

        if (elapsed >= timeoutMs) {
          Console.log("waitForSettled timed out after ${elapsed}ms")
          return false
        }

        val eventCountBeforeCheck = uiEventCount.get()
        val currentEventTimestamp = lastUiEventTimestampMs
        val timeSinceLastEvent = now - currentEventTimestamp

        // Check if new events have arrived since we started waiting.
        if (!sawNewEvent && currentEventTimestamp > eventTimestampAtEntry) {
          sawNewEvent = true
        }

        // If no events have arrived yet and we're still within the grace period, keep waiting
        // for the OS to start processing. This prevents false "already settled" on fast dispatch.
        if (!sawNewEvent && elapsed < maxGracePeriodMs) {
          Thread.sleep(pollIntervalMs)
          continue
        }

        // Once we've seen events (or grace period expired), check for quiet window.
        if (timeSinceLastEvent >= quietWindowMs) {
          Console.log("UI settled after ${elapsed}ms (quiet for ${timeSinceLastEvent}ms)")
          // A post-action settle can return before the action's first event, which is the case the
          // next capture's own grace is there for. So its verdict is never kept as a pre-action one,
          // and it is offered to the next wait only when it saw the action's events first.
          if (maxGracePeriodMs <= DEFAULT_SETTLE_GRACE_MS) {
            lastQuietVerdictEventCount = eventCountBeforeCheck
          } else {
            postActionQuietEventCount = if (sawNewEvent) eventCountBeforeCheck else null
          }
          return true
        }

        Thread.sleep(pollIntervalMs)
      }
    }

    /**
     * Two-phase "wait for the screen to change" against the live accessibility event stream.
     *
     * Fast path: if the UI is already settled at entry (the last UI event is older than
     * [quietWindowMs]), returns [WaitForChangeOutcome.ALREADY_SETTLED] immediately — the reaction
     * already happened and went quiet before this ran.
     *
     * Otherwise, Phase 1 (change): polls [lastUiEventTimestampMs] until it advances past
     * [baselineEventTs] — i.e. a real TYPE_WINDOW_CONTENT_CHANGED / WINDOW_STATE_CHANGED /
     * VIEW_SCROLLED / VIEW_CLICKED event fired after entry. Phase 2 (settle): once changed, waits
     * for [quietWindowMs] of no further events before returning [WaitForChangeOutcome.CHANGED_AND_SETTLED].
     * The whole thing is bounded by [timeoutMs]; if the tree never changes within the budget this
     * returns [WaitForChangeOutcome.TIMED_OUT] and the caller decides whether that's an error.
     *
     * [baselineEventTs] is captured at the agent/tool layer at call entry (NOT here) so the
     * baseline reflects the moment the step started, not the moment this method first runs.
     */
    fun waitForChangeSince(
      baselineEventTs: Long,
      quietWindowMs: Long,
      timeoutMs: Long,
    ): WaitForChangeOutcome {
      val entryNow = Clock.System.now().toEpochMilliseconds()
      if (entryNow - lastUiEventTimestampMs >= quietWindowMs) {
        Console.log("waitForChangeSince: UI already settled at entry; returning immediately")
        return WaitForChangeOutcome.ALREADY_SETTLED
      }

      val startTime = entryNow
      val pollIntervalMs = 16L // ~1 frame at 60fps for responsive polling
      var sawChange = false

      while (true) {
        val now = Clock.System.now().toEpochMilliseconds()
        val elapsed = now - startTime
        if (elapsed >= timeoutMs) {
          Console.log("waitForChangeSince timed out after ${elapsed}ms (sawChange=$sawChange)")
          return WaitForChangeOutcome.TIMED_OUT
        }

        val currentEventTs = lastUiEventTimestampMs
        if (!sawChange) {
          if (currentEventTs > baselineEventTs) {
            sawChange = true
            Console.log("waitForChangeSince observed change after ${elapsed}ms")
          }
        } else if (now - currentEventTs >= quietWindowMs) {
          Console.log("waitForChangeSince settled after ${elapsed}ms (quiet for ${now - currentEventTs}ms)")
          return WaitForChangeOutcome.CHANGED_AND_SETTLED
        }

        Thread.sleep(pollIntervalMs)
      }
    }

    fun getViewHierarchy(): TreeNode? = captureMergedScreenTrees().treeNode

    /**
     * Returns the raw [AccessibilityNodeInfo] root for direct, high-fidelity tree capture.
     *
     * Two layered mitigations cover post-gesture freshness:
     *
     * 1. **`UiDevice.waitForIdle()`** inside
     *    `AccessibilityDeviceManager.dispatchAndAwaitSettle` waits for the platform's
     *    accessibility-event quiet window (~500ms in UiAutomation) so we don't query a
     *    tree mid-animation. Handles the general "events still firing" case.
     *
     * 2. **`refreshTreeInPlace`** here forces `AccessibilityNodeInfo.refresh()` on every
     *    reachable node so subsequent text/state reads see the source view's current
     *    values rather than the platform's cached ones. Some Compose `Text` widgets
     *    (notably the sample app's `SwipeScreen` page-indicator header that reads
     *    "Page 1 of 5") don't fire a cache-invalidating accessibility event when they
     *    recompose — `waitForIdle()` returns cleanly but the cached text is stale.
     *    The refresh walk busts that cache.
     *
     * Both are needed. Empirical: dropping the refresh while keeping `waitForIdle`
     * regressed the swipe-directions test (body labels updated, header stayed stale
     * through the full 5s assertion poll). Measured per-test cost of the refresh walk
     * was within noise across before/after CI runs.
     */
    fun getRootNodeInfo(awaitStable: Boolean = true): AccessibilityNodeInfo? =
      TrailblazeTracer.traceDetail("getRootNodeInfo", ACCESSIBILITY_TRACE_CAT) {
        if (awaitStable) traceAwaitTreeStable()
        val root = getApplicationWindowRoot() ?: return@traceDetail null
        traceRefreshTreesInPlace(listOf(root))
        root
      }

    /**
     * Both shapes of the captured screen tree, built from the same single enumeration of window
     * roots so the Maestro-shape [treeNode] and the accessibility-shape [accessibilityNode] never
     * desync across two reads. [foregroundAppId] is the package of the primary (first/base)
     * window root.
     */
    class MergedScreenTrees(
      val treeNode: TreeNode?,
      val accessibilityNode: AccessibilityNode?,
      val foregroundAppId: String?,
      /**
       * Last [CaptureCoverage] the settle gate computed against the live accessibility tree.
       * Null when the gate is disabled (`TRAILBLAZE_DISABLE_SETTLE_TREE_STABILITY=1`), the
       * application window root wasn't readable, or the screen dimensions were unknown — i.e.
       * any state where the detector couldn't form an opinion. Otherwise carries the same
       * verdict (`looksTruncated`, coverage fractions, reason) that the `[capture-coverage]`
       * log line reports, so downstream session-log emitters can surface it as structured data.
       */
      val captureCoverage: CaptureCoverage?,
      /**
       * How many nodes [accessibilityNode] asked the app for and did not get back — window roots
       * that resolved to null plus children whose fetch returned null during the accessibility
       * walk (see [TreeCaptureTally]). Zero means that tree holds every node the app advertised.
       * Anything else means a subtree is missing, typically because the app's main thread was
       * blocked and the fetch timed out, and a consumer must not read "not in this tree" as "not
       * on screen".
       */
      val droppedFetchesForAccessibilityNode: Int = 0,
      /**
       * The same count for [treeNode]. Tracked SEPARATELY from
       * [droppedFetchesForAccessibilityNode] rather than as one tally for the capture, because
       * the two projections are built by independent walks of the same roots and every node is a
       * live fetch — so one walk can lose a child the other gets. Sharing one number let a drop
       * in the Maestro walk mark a genuinely complete accessibility tree as untrustworthy, which
       * made `assertNotVisible` refuse to conclude absence from a tree that was in fact whole.
       *
       * Unresolvable window roots are counted in BOTH, since a window missing from the capture is
       * missing from both shapes of it.
       */
      val droppedFetchesForTreeNode: Int = 0,
    ) {
      /** True when every node the app advertised is in [accessibilityNode]. */
      val isAccessibilityNodeComplete: Boolean get() = droppedFetchesForAccessibilityNode == 0

      /** True when every node the app advertised is in [treeNode]. */
      val isTreeNodeComplete: Boolean get() = droppedFetchesForTreeNode == 0

      /**
       * True when NEITHER projection lost anything. For diagnostics that describe the capture as
       * a whole — a consumer deciding whether to trust one tree must ask about that tree.
       */
      val isComplete: Boolean get() = isAccessibilityNodeComplete && isTreeNodeComplete
    }

    /**
     * Captures the screen as merged trees that include secondary windows (dialogs, popups,
     * sub-panels) in addition to the active application window — see [getCaptureWindowRoots].
     *
     * Resolves every contributing window root once, refreshes each in place for text/state
     * freshness (parity with [getRootNodeInfo]), then converts that single root list into both the
     * Maestro [TreeNode] and the high-fidelity [AccessibilityNode] shapes. In the common
     * single-window case both trees are identical to the historical single-root capture. Every
     * resolved root is recycled before returning.
     */
    fun captureMergedScreenTrees(awaitStable: Boolean = true): MergedScreenTrees =
      TrailblazeTracer.traceDetail(
        name = "captureMergedScreenTrees",
        cat = ACCESSIBILITY_TRACE_CAT,
        args = mapOf("awaitStable" to awaitStable.toString()),
      ) {
        captureMergedScreenTreesUntraced(awaitStable)
      }

    /**
     * The capture itself. Split out so the span above wraps every caller — [getViewHierarchy] and
     * [AccessibilityDeviceManager.getAccessibilityTree] capture through here too, and a phase that
     * is only named on one of three paths is worse than one that is never named.
     */
    private fun captureMergedScreenTreesUntraced(awaitStable: Boolean): MergedScreenTrees {
      val coverage = if (awaitStable) traceAwaitTreeStable() else null
      // Freshness: every node must come from the app, not from the accessibility client's cache.
      // Dropping the cache makes the root fetch below re-read the window in a handful of prefetching
      // round trips; the per-node refresh it replaces is one round trip PER NODE and was the largest
      // cost in every capture.
      val cacheDropped = dropAccessibilityCache()
      // A window whose root would not resolve is missing from BOTH projections, so its drops are
      // tallied once here and added to each. The per-walk child drops are NOT shared — see
      // MergedScreenTrees.droppedFetchesForTreeNode.
      val rootTally = TreeCaptureTally()
      val roots = TrailblazeTracer.traceDetail("getCaptureWindowRoots", ACCESSIBILITY_TRACE_CAT) {
        getCaptureWindowRoots(rootTally)
      }
      // A verdict from awaitTreeStable() describes a tree it sampled; if no roots resolve here we
      // had nothing to merge and the verdict no longer corresponds to a captured tree. Drop it so
      // downstream consumers never see a non-null CaptureCoverage paired with a null treeNode.
      if (roots.isEmpty()) {
        return MergedScreenTrees(
          null,
          null,
          null,
          captureCoverage = null,
          droppedFetchesForAccessibilityNode = rootTally.total,
          droppedFetchesForTreeNode = rootTally.total,
        )
      }
      return try {
        if (!cacheDropped) traceRefreshTreesInPlace(roots)
        val treeNodeTally = TreeCaptureTally()
        val accessibilityTally = TreeCaptureTally()
        val trees = MergedScreenTrees(
          // Two spans, not one: the two shapes are built by separate walks of the same roots, and
          // a capture where only one of them is expensive is the thing worth being able to see.
          treeNode = TrailblazeTracer.traceDetail("buildMaestroTree", ACCESSIBILITY_TRACE_CAT) {
            roots.toMergedTreeNode(treeNodeTally)
          },
          accessibilityNode = TrailblazeTracer.traceDetail("buildAccessibilityTree", ACCESSIBILITY_TRACE_CAT) {
            roots.toMergedAccessibilityNode(accessibilityTally)
          },
          // packageName must be read before recycle() invalidates the node.
          foregroundAppId = roots.first().packageName?.toString(),
          captureCoverage = coverage,
          droppedFetchesForAccessibilityNode = rootTally.total + accessibilityTally.total,
          droppedFetchesForTreeNode = rootTally.total + treeNodeTally.total,
        )
        if (!trees.isComplete) {
          // With the cache dropped every node is a live fetch, so a busy app answers with nulls
          // instead of stale data. Say so where a session log reader will see it: a smaller tree
          // is otherwise indistinguishable from a smaller screen. Per projection, because a walk
          // that lost nothing is still trustworthy and its consumers are told so.
          Console.log(
            "[capture-fetch] PARTIAL capture: ${rootTally.droppedWindowRoots} window root(s), " +
              "${accessibilityTally.droppedNodes} accessibility-tree child fetch(es) and " +
              "${treeNodeTally.droppedNodes} Maestro-tree child fetch(es) returned null " +
              "(app not answering — busy main thread or nodes removed mid-read); " +
              "absence checks will not trust the projection that lost nodes",
          )
        }
        trees
      } finally {
        roots.forEach { it.recycle() }
      }
    }

    /**
     * Drops the accessibility client's node cache so the next root fetch re-reads the window from
     * the app. Returns false where that is not possible (API < 34, service not bound, cache
     * disabled) and the caller must refresh node by node instead.
     *
     * Spanned even though it is normally a single cheap call: this is the phase that REPLACED
     * [traceRefreshTreesInPlace] as the way a capture gets fresh nodes, and an unspanned
     * replacement would leave the freshness step missing from a profile entirely. The span records
     * on both paths, so a profile always names how the capture tried to get fresh.
     */
    private fun dropAccessibilityCache(): Boolean =
      TrailblazeTracer.traceDetail("dropAccessibilityCache", ACCESSIBILITY_TRACE_CAT) {
        if (!AndroidSdkVersion.isAtLeast(34)) return@traceDetail false
        val service = accessibilityServiceInstance ?: return@traceDetail false
        try {
          service.clearCache()
        } catch (t: Throwable) {
          false
        }
      }

    /**
     * [refreshTreeInPlace] over every root, in ONE span covering the whole set.
     *
     * The walk itself stays unspanned — it recurses once per node, and a span per node would cost
     * more than the `refresh()` it measures on a tree of any size. Takes the list so both callers
     * (one root, or every window root) report the same span rather than one of them inlining it.
     */
    private fun traceRefreshTreesInPlace(roots: List<AccessibilityNodeInfo>) {
      TrailblazeTracer.traceDetail("refreshTree", ACCESSIBILITY_TRACE_CAT) {
        roots.forEach { refreshTreeInPlace(it) }
      }
    }

    /**
     * [awaitTreeStable] in a span — usually the largest single slice of a capture, since it can
     * hold for up to [STABILITY_MAX_WAIT_MS] waiting for the screen to stop moving.
     *
     * A wrapper rather than a span around the body, for two reasons: it has three call sites, and
     * the gate's loop is a `while (true)` that only leaves by returning, which cannot be the tail
     * of a lambda.
     */
    private fun traceAwaitTreeStable(): CaptureCoverage? =
      TrailblazeTracer.traceDetail("awaitTreeStable", ACCESSIBILITY_TRACE_CAT) { awaitTreeStable() }

    /**
     * Pre-order walk that calls [AccessibilityNodeInfo.refresh] on every node reachable from
     * [root], recycling each child after recursion. Refresh updates the visited copy rather
     * than the platform cache. On API < 29, downstream conversion also refreshes each node
     * it reads because subtree invalidation can leave stale children in that cache (AOSP
     * b/111554539). Android 10 includes the cache-clearing fix restored by:
     * https://android.googlesource.com/platform/frameworks/base/+/b2499c55
     *
     * Refresh bypasses cache insertion by design; see AOSP's "Bypass a11y cache when requested":
     * https://android.googlesource.com/platform/frameworks/base/+/c140fdc34263caaa021d5c4ec438384de484420d
     *
     * Bounded by [MAX_REFRESH_DEPTH] to guard against StackOverflowError on pathological
     * Compose semantics trees — typical Android UIs stay well under this depth.
     */
    private fun refreshTreeInPlace(root: AccessibilityNodeInfo, depth: Int = 0) {
      if (depth >= MAX_REFRESH_DEPTH) {
        Console.log(
          "refreshTreeInPlace: stopped descending at depth $depth (>= MAX_REFRESH_DEPTH); " +
            "deeper subtree will use last-cached data",
        )
        return
      }
      // Refresh returning false means the source view is gone — leave the cached fields as
      // a last-known-good fallback rather than aborting the capture.
      root.refresh()
      for (i in 0 until root.childCount) {
        val child = root.getChild(i) ?: continue
        try {
          refreshTreeInPlace(child, depth + 1)
        } finally {
          child.recycle()
        }
      }
    }

    /**
     * Maximum recursion depth for [refreshTreeInPlace]. 200 is far above any realistic
     * Android UI tree (typical screens are under 50 levels); the cap exists purely to
     * keep a pathological Compose layout from turning the screen-state build into a
     * StackOverflowError that's hard to attribute back to this path.
     */
    private const val MAX_REFRESH_DEPTH = 200

    /**
     * Returns the foreground application window's root, bypassing the IME's `SoftInputWindow`.
     *
     * `AccessibilityService.getRootInActiveWindow` returns the IME's tree when the keyboard is
     * up — which broke the V3 verifier (it only saw the keyboard's keys, not the form). This
     * helper iterates [getServiceWindows] in z-order and prefers a TYPE_APPLICATION window
     * whose `getRoot()` is currently non-null (active first, then any). Falls back to
     * `rootInActiveWindow` when no application window is enumerable at all.
     *
     * Requires `flagRetrieveInteractiveWindows` in `accessibility_service_config.xml`; without
     * it the platform returns an empty list and we lose the IME-bypass.
     */
    private fun getApplicationWindowRoot(): AccessibilityNodeInfo? {
      val service = requireService()
      val windows = getServiceWindows() ?: return service.rootInActiveWindow
      if (windows.isEmpty()) return service.rootInActiveWindow

      // Two-pass selection: prefer an active app window with a resolvable root, then any.
      // `getRoot()` can transiently return null during window transitions; falling through to
      // `rootInActiveWindow` mid-transition would land us on the IME's tree exactly during
      // the transitions this helper exists to handle.
      val applicationWindows = windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
      applicationWindows.firstOrNull { it.isActive }?.root?.let { return it }
      applicationWindows.firstNotNullOfOrNull { it.root }?.let { return it }

      return service.rootInActiveWindow
    }

    /**
     * Lightweight, framework-free description of an accessibility window used by
     * [orderCaptureWindows] so the selection/ordering policy can be unit-tested without standing
     * up an [AccessibilityWindowInfo] (which can't be constructed off-device). Mirrors the IME
     * pure-function test seam ([isImeClassName], [parseDumpsysInputMethodShown]).
     */
    internal data class CaptureWindowInfo(
      val id: Int,
      val type: Int,
      val layer: Int,
      val isActive: Boolean,
    )

    /**
     * Selects and orders the windows whose accessibility content should be merged into a single
     * capture, given a snapshot of all enumerated windows.
     *
     * Policy:
     * - **Include** every `TYPE_APPLICATION` window, active and non-active. Android exposes
     *   dialogs, popups, sub-panels, spinner dropdowns, and companion/secondary app windows as
     *   their own `TYPE_APPLICATION` windows — there is no separate sub-panel window type at the
     *   [AccessibilityWindowInfo] level — so the non-active ones the previous single-window
     *   capture dropped are exactly the dialog/popover content this merge needs to surface.
     * - **Exclude** chrome that today's single-window capture never showed: the IME
     *   (`TYPE_INPUT_METHOD`), status/nav System UI (`TYPE_SYSTEM`), accessibility overlays,
     *   magnification, split-divider, and window-control windows. Keeping those out preserves
     *   the existing IME-bypass behavior — the form, not the keyboard's keys.
     * - **Order** by ascending `layer` (z-order), so the base application window comes first and
     *   higher (dialog/popup) windows are appended after it. The active window is placed first
     *   among equal layers so the primary app root stays the tree's first child, matching the
     *   single-window shape callers see today.
     *
     * Pure function on plain ints/booleans so it's unit-testable without Robolectric.
     */
    internal fun orderCaptureWindows(windows: List<CaptureWindowInfo>): List<CaptureWindowInfo> =
      windows
        .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
        .sortedWith(compareBy({ it.layer }, { !it.isActive }))

    /**
     * Resolves the ordered list of window roots to merge into a single capture tree.
     *
     * Enumerates [getServiceWindows], runs the [orderCaptureWindows] policy to choose which
     * windows contribute content, resolves each `getRoot()` with per-window null-safety (a root
     * can transiently be null during a window transition — that window is simply skipped), and
     * de-duplicates by node identity so a window that resolves to the same root as another isn't
     * walked twice. Falls back to the single [getApplicationWindowRoot] when window enumeration
     * is unavailable (older OEMs, `flagRetrieveInteractiveWindows` not honored) or yields no
     * content window — preserving today's exact behavior in the common single-window case.
     *
     * The caller owns every returned [AccessibilityNodeInfo] and must recycle each one.
     *
     * An application window whose root does not resolve is skipped AND counted on [tally]: its
     * content (a dialog, a popup) is on screen but absent from the capture, which is the same
     * hole a dropped child leaves — see [TreeCaptureTally].
     */
    fun getCaptureWindowRoots(tally: TreeCaptureTally = TreeCaptureTally()): List<AccessibilityNodeInfo> {
      val windows = getServiceWindows()
      if (windows.isNullOrEmpty()) {
        return listOfNotNull(getApplicationWindowRoot())
      }

      val byId = windows.associateBy { it.id }
      val ordered = orderCaptureWindows(
        windows.map {
          CaptureWindowInfo(id = it.id, type = it.type, layer = it.layer, isActive = it.isActive)
        },
      )

      val roots = ArrayList<AccessibilityNodeInfo>(ordered.size)
      for (windowInfo in ordered) {
        val root = byId[windowInfo.id]?.root
        if (root == null) {
          tally.recordDroppedWindowRoot()
          continue
        }
        if (roots.any { it == root }) {
          root.recycle()
          continue
        }
        roots.add(root)
      }

      // Window enumeration is non-empty but no application window had a resolvable root
      // (mid-transition, or only chrome enumerated) — fall back so capture never goes blank.
      return roots.ifEmpty { listOfNotNull(getApplicationWindowRoot()) }
    }

    /**
     * Single source of truth for accessibility window enumeration. Wraps the platform call
     * with the SecurityException guard every caller used to inline, and emits a one-time
     * breadcrumb when the platform returns null/empty so the symptom is observable in user
     * reports. Returns null when the call throws or the service hasn't been bound yet —
     * distinct from an empty list, which the platform returns when window enumeration is
     * disabled (older OEMs, or `flagRetrieveInteractiveWindows` not yet honored).
     *
     * The one-time log lives here rather than in [getApplicationWindowRoot] alone so all
     * three callers ([getApplicationWindowRoot], [isKeyboardVisible], [isEventFromImeWindow])
     * share the same breadcrumb. The `windowsFallbackLogged` guard is reset in
     * [onServiceConnected] so each service bind gets its own warning.
     */
    private fun getServiceWindows(): List<AccessibilityWindowInfo>? {
      val windows = try {
        accessibilityServiceInstance?.windows
      } catch (_: SecurityException) {
        null
      }
      if (windows.isNullOrEmpty() && windowsFallbackLogged.compareAndSet(false, true)) {
        Console.log(
          "TrailblazeAccessibilityService: service.windows is unavailable on this device " +
            "(empty or threw SecurityException). Falling back to rootInActiveWindow / " +
            "focused-editable heuristics. If the soft keyboard is showing during a screen " +
            "capture, the IME's view hierarchy may resurface as the captured tree.",
        )
      }
      return windows
    }

    /** Sample cadence (~2 frames @60Hz) while waiting for the captured tree to stop changing. */
    private const val STABILITY_FRAME_MS = 32L

    /**
     * The tree signature must stay UNCHANGED for at least this long before the screen counts as
     * settled. A quiet WINDOW (not a single matching sample interval) is required because a slow or
     * janky transition — e.g. ~30fps, or any animation advancing less often than once per
     * [STABILITY_FRAME_MS] under load — can leave the tree momentarily identical across one interval
     * and then move again. Measuring elapsed quiet rather than a sample count keeps this
     * frame-rate-independent. Spans ~2.5 sample intervals.
     */
    private const val STABILITY_QUIET_MS = 80L

    /**
     * The quiet window after a window transition the gate held for has ended. The system batches
     * accessibility window updates while windows move, and publishes the final bounds tens of
     * milliseconds after the animation's last frame (an API 34 emulator logged ~100 ms), so the
     * normal [STABILITY_QUIET_MS] could accept the tree just before its bounds move.
     */
    private const val STABILITY_POST_TRANSITION_QUIET_MS = 160L

    /**
     * A transition probe slower than this means the shell is struggling (a probe normally reads in
     * ~10-20 ms), so the capture stops asking. A read that times out also drops the cached
     * UiAutomation connection, so retrying it every sample would make things worse.
     */
    private const val SLOW_TRANSITION_PROBE_MS = 250L

    /** Hard cap on the stability wait — a perpetually-animating screen proceeds instead of blocking. */
    private const val STABILITY_MAX_WAIT_MS = 1000L

    /** Max tree depth walked when hashing the structural signature. */
    private const val STABILITY_MAX_DEPTH = 60

    /** Non-zero FNV-style seed for the rolling tree signature. */
    private const val SIGNATURE_SEED = 1125899906842597L

    /**
     * Capture-time settle gate. Before a snapshot is built, briefly wait (hard-capped) for the
     * captured accessibility tree to stop changing, so the snapshot the runtime reasons about and
     * resolves selectors against carries final bounds — not the mid-transition coordinates that
     * drop nodes or land taps off-target during a Compose bottom-sheet / dialog / screen animation.
     *
     * Unlike a window-level signal, this works for Compose single-activity (intra-window)
     * navigation: it folds every node's bounds + class + text length into a cheap structural
     * [sampleTree] signature and waits until it stays unchanged for [STABILITY_QUIET_MS] — the
     * out-of-process analog of Playwright's "same bounding box across consecutive animation frames"
     * actionability gate. Requiring a quiet window (not a single matching interval) keeps a slow or
     * janky transition from reading as stable while a frame merely hasn't advanced yet. A fresh
     * window root is read per sample, so bounds reflect the live on-screen position.
     *
     * Hard-capped by [STABILITY_MAX_WAIT_MS] so a perpetual animation (e.g. an infinite spinner)
     * proceeds rather than blocking forever. Disable with `TRAILBLAZE_DISABLE_SETTLE_TREE_STABILITY=1`
     * (read per-call, flippable on a running daemon). The event-quiet [waitForSettled] path stays
     * intact as a complementary first-pass signal.
     *
     * **Completeness, not just stability.** A quiet signature alone isn't enough on heavily-Compose
     * apps: Compose commits its accessibility semantics asynchronously, so capture can land on a
     * *partial* tree whose visible content is squished into one slice of the screen (the rest still
     * reporting `(0,0,0,0)`) — and that partial tree is itself perfectly quiet. Before declaring the
     * screen settled we run [HierarchyCoverageAssessor] over the content-bearing node bounds; if the
     * quiet tree looks truncated we force a [refreshTreeInPlace] re-fetch from the source view and
     * keep waiting (still bounded by [STABILITY_MAX_WAIT_MS]) for a tree that's both quiet *and*
     * covers the screen. Diagnostic lines are prefixed `[capture-coverage]`. This completeness check
     * is part of the gate, so `TRAILBLAZE_DISABLE_SETTLE_TREE_STABILITY=1` disables it along with the
     * rest of the settle wait.
     */
    private fun awaitTreeStable(): CaptureCoverage? {
      if (treeStabilityGateDisabled()) return null
      val (screenWidth, screenHeight) = getScreenDimensions()
      // Without real screen dimensions the assessor has nothing to compare bounds against and
      // emits a sentinel "skipping coverage check" verdict (looksTruncated=false, zero coverage).
      // Returning that downstream would lie to consumers — the [MergedScreenTrees.captureCoverage]
      // kdoc, the per-capture log field, and the report aggregator all treat null as "not
      // measured" and a present object as a real verdict. Bail out null so a degraded device
      // (the only time this happens in practice) doesn't get counted in `captures_total`.
      if (screenWidth <= 0 || screenHeight <= 0) {
        Console.log(
          "[capture-coverage] skipping coverage check — screen dimensions unreadable " +
            "(${screenWidth}x${screenHeight}); captureCoverage will be null on this capture",
        )
        return null
      }
      // EXPERIMENTAL inprocess-idle race (see [InProcessIdleSettleClient]): a background probe asks
      // the in-process idle detector for true main-thread idle. When it answers IDLE, the source UI is
      // final — the only staleness risk left is the accessibility client cache, which
      // [refreshTreeInPlace] re-fetches directly, so one refreshed sample + the coverage check
      // replaces the double-sample quiet window (a [STABILITY_QUIET_MS] floor on every capture).
      // The probe only ever SHORTENS the gate: while the idle detector is silent (app busy, idle detector
      // missing, TIMEOUT verdict) the standard stability loop below runs unchanged, and a
      // truncated detector-path tree also falls back to it (probe consumed, no retry).
      //
      // The probe is withheld — not merely ignored — when the foreground app is not the app the
      // detector lives in ([InProcessIdleForegroundGate.treeProbeArmed]): a backgrounded app is idle
      // instantly and truthfully, about the wrong screen, and would accept a tree of the app that
      // just left. The standard loop below then judges the screen that is really there.
      val inProcessIdleIdle = java.util.concurrent.atomic.AtomicBoolean(false)
      val probeArmed = InProcessIdleForegroundGate.treeProbeArmed()
      if (probeArmed) {
        Thread {
          val reply = InProcessIdleSettleClient.awaitIdle(STABILITY_MAX_WAIT_MS)
          if (reply != null && reply.startsWith("IDLE")) inProcessIdleIdle.set(true)
        }.apply {
          name = "trailblaze-inprocess-idle-tree-probe"
          isDaemon = true
          start()
        }
      }
      var inProcessIdleProbeConsumed = false
      val startUptimeMs = SystemClock.uptimeMillis()
      if (probeArmed) {
        // Give the probe one round-trip's grace (~10-20ms typical) so an already-idle app takes
        // the fast path on the first loop iteration instead of paying a wasted sample + frame
        // sleep first. Bounded well below one STABILITY_FRAME_MS; a busy app loses nothing.
        val probeGraceDeadline = startUptimeMs + 30
        while (!inProcessIdleIdle.get() && SystemClock.uptimeMillis() < probeGraceDeadline) {
          Thread.sleep(5)
        }
      }
      val deadlineUptimeMs = startUptimeMs + STABILITY_MAX_WAIT_MS
      var previousSignature: Long? = null
      var lastChangeUptimeMs = startUptimeMs
      var loggedTruncated = false
      val transitionGateOn = WindowTransitionProbe.enabled()
      var heldForTransition = false
      var quietRequiredMs = STABILITY_QUIET_MS
      val transitionProbe = CaptureTransitionProbe(
        enabled = transitionGateOn,
        deadlineUptimeMs = deadlineUptimeMs,
        slowReadMs = SLOW_TRANSITION_PROBE_MS,
        nowUptimeMs = SystemClock::uptimeMillis,
        read = { budgetMs -> WindowTransitionProbe.isTransitionPlaying(budgetMs = budgetMs) },
      )
      fun probeTransition(): Boolean? = transitionProbe.ask()
      while (true) {
        val root = getApplicationWindowRoot() ?: return null
        try {
          if (!inProcessIdleProbeConsumed && inProcessIdleIdle.get()) {
            inProcessIdleProbeConsumed = true
            // The arm was decided before the probe started waiting, so re-check the identity now,
            // against THIS tree's own root. A foreground change during the wait is what makes a
            // backgrounded detector answer at all, and spending its verdict here would accept the
            // incoming app's tree on the outgoing app's idle signal — see
            // [InProcessIdleForegroundGate.idleVerdictAppliesTo].
            val treeAppId = root.packageName?.toString()?.takeIf { it.isNotBlank() }
            if (!InProcessIdleForegroundGate.idleVerdictAppliesToTree(treeAppId)) {
              Console.log(
                "[turbo] discarding the inprocess-idle verdict — the tree is now $treeAppId, " +
                  "not the turbo app; judging this screen with the stability loop",
              )
            } else if (probeTransition() == true) {
              // The outgoing app can go idle before the incoming window exists, and its tree is
              // still the foreground root then, so the identity check above passes it.
              Console.log(
                "[settle] inprocess-idle answered but a window transition is playing; " +
                  "judging this screen with the stability loop",
              )
              heldForTransition = true
            } else {
              // No refresh here: the capture this gate fronts re-reads every node from the app
              // before it builds anything, so a refresh in the gate would be paid twice. The sample
              // below only feeds the coverage check, and a stale cache that looks truncated just
              // falls through to the stability gate — the same degradation the standard path takes.
              val inProcessIdleSample = sampleTree(root)
              val assessment =
                HierarchyCoverageAssessor.assess(inProcessIdleSample.bounds, screenWidth, screenHeight)
              if (!assessment.looksTruncated) {
                Console.log(
                  "[settle] tree accepted via inprocess-idle after " +
                    "${SystemClock.uptimeMillis() - startUptimeMs}ms",
                )
                return assessment
              }
              Console.log(
                "[capture-coverage] in-process-idle tree looks truncated (${assessment.reason}) — " +
                  "falling back to the stability gate",
              )
            }
          }
          val uiEventCountBeforeSample = uiEventCount.get()
          var sample = sampleTree(root)
          val now = SystemClock.uptimeMillis()
          if (previousSignature == null) {
            val reused = lastStableTree.reusableFor(sample.signature, uiEventCountBeforeSample, uiEventCount.get())
            if (reused != null) {
              Console.log("[settle] tree unchanged since it was last proven stable; no UI events since")
              return reused
            }
            // Something moved since the proof. A looping animation can come back to the proven
            // frame on a later capture, so the proof must not outlive this mismatch.
            lastStableTree = null
            // Ask once up front too, not only when the tree goes quiet. A transition that ends
            // while the tree is still changing is never seen by the quiet-tree check, and its
            // final bounds still arrive ~100 ms after its last frame.
            if (probeTransition() == true) {
              Console.log("[settle] window transition playing at capture start")
              heldForTransition = true
            }
          }
          if (sample.signature != previousSignature) {
            // A change after a held transition ended is the late window update the longer quiet
            // window was waiting for; from here the normal quiet window applies.
            if (previousSignature != null) quietRequiredMs = STABILITY_QUIET_MS
            previousSignature = sample.signature
            lastChangeUptimeMs = now
          } else if (now - lastChangeUptimeMs >= quietRequiredMs) {
            var assessment = HierarchyCoverageAssessor.assess(sample.bounds, screenWidth, screenHeight)
            if (assessment.looksTruncated) {
              // Signature is quiet but only a slice of the screen's content is present — likely a
              // partial Compose semantics snapshot whose client-side node cache hasn't caught up.
              // Force a fresh re-fetch from the source view and re-assess before trusting it; if the
              // tree is genuinely complete now, we proceed, otherwise we keep waiting (re-confirming
              // quiet on the refreshed signature) until the screen fills in or we hit the hard cap.
              refreshTreeInPlace(root)
              sample = sampleTree(root)
              previousSignature = sample.signature
              // Re-anchor the quiet window to a timestamp taken AFTER the refresh+resample, so the
              // time the re-fetch itself took isn't mistaken for the refreshed tree having been quiet.
              lastChangeUptimeMs = SystemClock.uptimeMillis()
              assessment = HierarchyCoverageAssessor.assess(sample.bounds, screenWidth, screenHeight)
            }
            // A quiet tree can still be a window mid-transition: the system animates the window's
            // surface, not its views, and the bounds jump only when the animation ends. See
            // [WindowTransitionProbe]. Asked only here, once the tree already looks settled.
            val quietVerdict = if (assessment.looksTruncated) {
              null
            } else {
              decideQuietTree(
                transitionPlaying = probeTransition(),
                heldForTransition = heldForTransition,
              )
            }
            when (quietVerdict) {
              QuietTreeVerdict.HOLD -> {
                if (!heldForTransition) {
                  Console.log("[settle] tree quiet after ${now - startUptimeMs}ms but a window transition is playing — holding")
                }
                heldForTransition = true
              }
              QuietTreeVerdict.RESTART_QUIET_WINDOW -> {
                Console.log("[settle] window transition finished after ${SystemClock.uptimeMillis() - startUptimeMs}ms")
                heldForTransition = false
                lastChangeUptimeMs = SystemClock.uptimeMillis()
                quietRequiredMs = STABILITY_POST_TRANSITION_QUIET_MS
              }
              QuietTreeVerdict.ACCEPT, null -> Unit
            }
            if (quietVerdict == QuietTreeVerdict.ACCEPT) {
              Console.log("[settle] tree stable after ${now - startUptimeMs}ms")
              lastStableTree = StableTreeMemo(sample.signature, uiEventCountBeforeSample, assessment)
              return assessment
            }
            if (quietVerdict == null && !loggedTruncated) {
              Console.log(
                "[capture-coverage] settled tree looks truncated (${assessment.reason}); " +
                  "holding for the full tree",
              )
              loggedTruncated = true
            }
          }
          // Read fresh: the coverage refresh and the transition probe above take time of their own.
          if (SystemClock.uptimeMillis() >= deadlineUptimeMs) {
            val finalAssessment =
              HierarchyCoverageAssessor.assess(sample.bounds, screenWidth, screenHeight)
            if (finalAssessment.looksTruncated) {
              Console.log(
                "[capture-coverage] proceeding after ${STABILITY_MAX_WAIT_MS}ms with a TRUNCATED " +
                  "tree (${finalAssessment.reason}). The screen may render fully but only that " +
                  "slice is reachable via accessibility — this could be an accessibility bug in " +
                  "the app under test (e.g. incomplete Compose semantics, a custom view that " +
                  "doesn't populate AccessibilityNodeInfo); selectors may miss visible elements",
              )
            } else if (heldForTransition) {
              Console.log("[settle] window transition still playing after ${STABILITY_MAX_WAIT_MS}ms — proceeding")
            } else {
              Console.log("[settle] tree still changing after ${STABILITY_MAX_WAIT_MS}ms — proceeding")
            }
            return finalAssessment
          }
        } finally {
          root.recycle()
        }
        Thread.sleep(STABILITY_FRAME_MS)
      }
    }

    /**
     * Result of one [sampleTree] walk: the structural [signature] (for the quiet check) and the
     * per-node [HierarchyCoverageAssessor.NodeBounds] (for the completeness check), produced in a
     * single tree traversal.
     */
    private data class TreeSample(
      val signature: Long,
      val bounds: List<HierarchyCoverageAssessor.NodeBounds>,
    )

    /**
     * One cheap walk of the live tree under [root], bounded by [STABILITY_MAX_DEPTH], producing both:
     * - a rolling-hash [TreeSample.signature] over each reachable node's screen bounds + class name +
     *   text length — two equal consecutive signatures mean the UI stopped moving (an animating node
     *   shifts its bounds and so changes the hash frame-to-frame); and
     * - the per-node bounds (+ visibility + whether the node carries text/contentDescription) the
     *   [HierarchyCoverageAssessor] reads to tell a full screen from a partial slice.
     */
    private fun sampleTree(root: AccessibilityNodeInfo): TreeSample {
      var signature = SIGNATURE_SEED
      val bounds = ArrayList<HierarchyCoverageAssessor.NodeBounds>()
      fun visit(node: AccessibilityNodeInfo, depth: Int) {
        val rect = Rect()
        node.getBoundsInScreen(rect)
        val text = node.text
        val contentDescription = node.contentDescription
        signature = mixNodeIntoSignature(
          signature,
          rect.left,
          rect.top,
          rect.right,
          rect.bottom,
          node.className,
          text,
        )
        // Only content-bearing nodes affect the coverage verdict, so only allocate a NodeBounds for
        // those — non-content containers are the bulk of a large tree and would be pure GC churn in
        // this hot capture-time walk. (The signature above still folds in every node.)
        if (!text.isNullOrBlank() || !contentDescription.isNullOrBlank()) {
          bounds.add(
            HierarchyCoverageAssessor.NodeBounds(
              left = rect.left,
              top = rect.top,
              right = rect.right,
              bottom = rect.bottom,
              isVisibleToUser = node.isVisibleToUser,
              hasText = true,
            ),
          )
        }
        if (depth >= STABILITY_MAX_DEPTH) return
        for (i in 0 until node.childCount) {
          val child = node.getChild(i) ?: continue
          try {
            visit(child, depth + 1)
          } finally {
            child.recycle()
          }
        }
      }
      visit(root, 0)
      return TreeSample(signature, bounds)
    }

    private fun treeStabilityGateDisabled(): Boolean {
      val raw = System.getenv("TRAILBLAZE_DISABLE_SETTLE_TREE_STABILITY")?.lowercase()
      return raw == "1" || raw == "true"
    }

    /**
     * IME-window class-name suffix shared by the standard `SoftInputWindow` across all common
     * Android IMEs (Gboard, SwiftKey, Samsung Keyboard, Fleksy, etc.) — they all subclass
     * `android.inputmethodservice.SoftInputWindow` and inherit the suffix.
     *
     * Match is case-sensitive — Android class names are case-sensitive per the JLS, and IMEs
     * always use this exact casing. Don't lowercase before comparing.
     */
    private const val IME_SOFT_INPUT_WINDOW_SUFFIX = ".SoftInputWindow"

    /**
     * IME package fragment, anchored on both sides by dots so it matches a real package
     * boundary like `com.google.android.inputmethod.latin.Foo` but not legitimate app classes
     * that happen to contain `inputmethod` as a substring (e.g. `com.example.inputmethods.X`,
     * `com.foo.inputmethod_helpers.Y`). Anchoring on the trailing dot is the load-bearing
     * piece of correctness here.
     *
     * Match is case-sensitive — Android package names are lowercase by convention. OEM
     * keyboards that ship under unrelated package roots (e.g., `com.lge.ime.`) won't match
     * this fragment; the windows-list path ([getServiceWindows]) is the primary detection
     * for those, with this heuristic only used as a last-resort fallback.
     */
    private const val IME_PACKAGE_FRAGMENT = ".inputmethod."

    /**
     * Returns true if [className] looks like an IME window class.
     *
     * Visibility note: `internal` rather than `private` so the unit-test seam can call this
     * without instantiating an AccessibilityService — the function is otherwise module-private
     * by intent, not API. Treat as if it were `private` from a design standpoint; the relaxed
     * scope is for testability.
     */
    internal fun isImeClassName(className: String): Boolean =
      className.endsWith(IME_SOFT_INPUT_WINDOW_SUFFIX) ||
        className.contains(IME_PACKAGE_FRAGMENT)

    /** Where a window-state change came from, as far as the window list can tell right now. */
    internal enum class WindowVerdict { APPLICATION, NOT_LISTED_YET, OTHER }

    /**
     * Whether [event] comes from a foreground application window (TYPE_APPLICATION). Looks up the
     * window type via [getServiceWindows] when possible; on devices where window enumeration is
     * unavailable, falls back to a negative IME class-name check — accept anything that doesn't
     * look like an IME, which preserves activity tracking on degraded devices rather than dropping
     * it entirely.
     *
     * Used to gate `currentActivityClass` updates so System UI / IME / toast / overlay
     * events don't overwrite the foreground app's class.
     */
    private fun applicationWindowVerdict(event: AccessibilityEvent): WindowVerdict {
      val windowId = event.windowId
      // AccessibilityEvent.getWindowId() returns a non-negative window id, or a negative
      // value when not associated with a window. Anything < 0 means we can't look up the
      // window — fall back to the class-name heuristic below.
      if (windowId >= 0) {
        val windows = getServiceWindows()
        if (!windows.isNullOrEmpty()) {
          return pendingActivityVerdict(windowId, windows.map { it.id to it.type })
        }
      }
      // Fallback when windows enumeration is unavailable (older OEMs, pre-init): we can't
      // confirm the type, so accept anything that doesn't *look* like an IME by class name.
      // This loses precision on degraded devices but preserves the activity-tracking
      // feature there rather than nulling it out entirely.
      val cls = event.className?.toString() ?: return WindowVerdict.OTHER
      return if (isImeClassName(cls)) WindowVerdict.OTHER else WindowVerdict.APPLICATION
    }

    /**
     * The verdict for window [windowId] given the window list as `(id, type)` pairs. Strict
     * positive: ONLY TYPE_APPLICATION counts. System UI is TYPE_SYSTEM, toasts TYPE_TOAST, IME
     * TYPE_INPUT_METHOD, overlays TYPE_ACCESSIBILITY_OVERLAY — none of those are real activities.
     * An unreadable list (null) can no longer confirm anything, so a pending class is dropped.
     */
    internal fun pendingActivityVerdict(windowId: Int, windows: List<Pair<Int, Int>>?): WindowVerdict {
      if (windows.isNullOrEmpty()) return WindowVerdict.OTHER
      val type = windows.firstOrNull { it.first == windowId }?.second ?: return WindowVerdict.NOT_LISTED_YET
      return if (type == AccessibilityWindowInfo.TYPE_APPLICATION) WindowVerdict.APPLICATION else WindowVerdict.OTHER
    }

    /**
     * One-time guard for the `service.windows unavailable` breadcrumb in [getServiceWindows].
     * Reset in [onServiceConnected] so each service bind gets its own warning if applicable;
     * the gate prevents log spam on devices where window enumeration genuinely doesn't work.
     */
    private val windowsFallbackLogged = AtomicBoolean(false)

    /**
     * Strict IME-window detection: only returns true when [getServiceWindows] enumerates an
     * actual `TYPE_INPUT_METHOD` window. Unlike [isKeyboardVisible], does **not** fall back
     * to the focused-editable heuristic — that heuristic produces false positives when focus
     * lingers on an editable after the IME has been dismissed. Use this when the cost of a
     * false positive matters (e.g., asserting that a hideKeyboard call actually dismissed
     * the IME).
     */
    fun isImeWindowVisible(): Boolean {
      val windows = getServiceWindows() ?: return false
      return windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
    }

    /**
     * Returns the screen-space bounds of the currently-visible soft IME window, or `null`
     * if no IME window is enumerated. Used by [AccessibilityDeviceManager]'s pre-tap
     * occlusion check to detect when a resolved tap coordinate is going to land on the
     * keyboard instead of the intended target — the silent-mis-tap scenario that occurs
     * on screens where the IME refuses to dismiss (e.g. Compose modals that consume BACK).
     */
    fun imeWindowBoundsInScreen(): android.graphics.Rect? =
      (lookupImeWindow() as? ImeWindowLookup.Found)?.bounds

    /**
     * One IME-window lookup that keeps "no keyboard window" apart from "cannot enumerate windows".
     *
     * [imeWindowBoundsInScreen] folds both into `null`, and a caller that treats `null` as
     * "degraded, fall back to `dumpsys input_method`" then shells out on every tap where the
     * keyboard simply is not up — the common case. Only [ImeWindowLookup.Unavailable] warrants the
     * fallback: enumeration threw or returned nothing (a foreground app always has a window). An
     * IME window present without laid-out bounds is [ImeWindowLookup.Undrawn], so each caller can
     * choose how much to trust it.
     *
     * ## Scope: the default display only
     *
     * `AccessibilityService.getWindows()` enumerates the DEFAULT display. An IME on a secondary
     * display is therefore not in [windows], so this returns [ImeWindowLookup.Absent] — an
     * authoritative "no keyboard" — and the caller skips the dumpsys gate. That is deliberate,
     * and it is safe because of where taps go: this service dispatches gestures on the display it
     * is bound to, and the captured tree only ever holds default-display content, so a resolved
     * tap coordinate is always a default-display coordinate. A keyboard on another display cannot
     * cover it.
     *
     * Widening to `getWindowsOnAllDisplays()` (API 30+) would make this WORSE, not better: another
     * display's window bounds are in that display's coordinate space, so comparing them against a
     * default-display tap point invents occlusions that aren't there.
     */
    internal fun lookupImeWindow(): ImeWindowLookup {
      val windows = getServiceWindows()
      if (windows.isNullOrEmpty()) return ImeWindowLookup.Unavailable
      val imeWindow = windows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        ?: return ImeWindowLookup.Absent
      val rect = android.graphics.Rect()
      imeWindow.getBoundsInScreen(rect)
      return if (rect.isEmpty) ImeWindowLookup.Undrawn else ImeWindowLookup.Found(rect)
    }

    /**
     * Companion check for [imeWindowBoundsInScreen] — returns true when the soft IME is
     * currently up according to the authoritative `dumpsys input_method` signal, even
     * when [getServiceWindows] is degraded (returns `null` under certain accessibility
     * service flags). This is the same dumpsys gate [waitForImeDismissed] uses; exposing
     * it here lets the pre-tap occlusion check fail conservatively when we can't measure
     * the IME's bounds but know it's present.
     */
    fun isImeShownAuthoritative(): Boolean = isImeShownViaDumpsys()

    /**
     * The show mode in force before [hideKeyboard] switched to `SHOW_MODE_HIDDEN`, or null when no
     * hide is pending. Kept rather than assumed to be `SHOW_MODE_AUTO`, so a device set to
     * `SHOW_MODE_IGNORE_HARD_KEYBOARD` gets that back. Cleared on the next dispatched action (via
     * [restoreSoftKeyboardIfPending]) so the suppression is scoped to "the moment after
     * hideKeyboard" rather than sticking globally until the service unbinds.
     */
    private val showModeBeforeHide = AtomicReference<Int?>(null)

    /**
     * Puts back the show mode a prior [hideKeyboard] replaced with `SHOW_MODE_HIDDEN`. Called at
     * the start of [AccessibilityDeviceManager]'s next dispatch, when the host drains the
     * session, and from [onDestroy]. No-op when no hide is pending or the service is gone.
     */
    fun restoreSoftKeyboardIfPending() {
      val showMode = showModeBeforeHide.getAndSet(null) ?: return
      val service = accessibilityServiceInstance ?: return
      try {
        service.softKeyboardController.setShowMode(showMode)
      } catch (e: Exception) {
        Console.log("[hideKeyboard] restore to show mode $showMode failed: ${e.message}")
      }
    }

    fun hideKeyboard(): HideKeyboardOutcome {
      // Gate dismissal on whether a keyboard is actually on screen — see [imeNeedsDismissal]
      // for why `dumpsys input_method` is consulted only when windows can't be enumerated.
      // Intentionally does NOT consider the focused-editable signal: that lingers on the
      // editable after the IME is dismissed and would cause back-to-back hideKeyboard
      // calls to navigate back out of the current screen.
      if (!imeNeedsDismissal(imeWindowOnScreen(lookupImeWindow()), ::isImeShownViaDumpsys)) {
        return HideKeyboardOutcome.NOTHING_TO_DISMISS
      }
      val service = requireService()
      // SHOW_MODE_HIDDEN, not BACK: BACK is not a keyboard-only key. On API 35 a BACK with the
      // keyboard up also closes the screen underneath (the stock Contacts editor exits or shows
      // "Discard changes?"), and a modal's BackHandler / OnBackPressedCallback can swallow it
      // before the IME sees it. Show mode sends no KeyEvent at all. Sticky until restored;
      // [restoreSoftKeyboardIfPending] flips it back on the next dispatch or session drain.
      // Both controller calls go over the accessibility binder and can throw; either failure
      // takes the BACK fallback below rather than escaping hideKeyboard.
      val showModeBefore =
        try {
          val controller = service.softKeyboardController
          val before = controller.showMode
          if (controller.setShowMode(AccessibilityService.SHOW_MODE_HIDDEN)) before else null
        } catch (e: Exception) {
          Console.log("[hideKeyboard] show-mode call threw: ${e.message}")
          null
        }
      if (showModeBefore != null) {
        // A second hide before any restore must not record HIDDEN as the mode to go back to.
        showModeBeforeHide.compareAndSet(null, showModeBefore)
        return HideKeyboardOutcome.DISMISSAL_SENT
      }
      Console.log("[hideKeyboard] SHOW_MODE_HIDDEN rejected — falling back to GLOBAL_ACTION_BACK")
      return if (service.performGlobalAction(GLOBAL_ACTION_BACK)) {
        HideKeyboardOutcome.DISMISSAL_SENT
      } else {
        HideKeyboardOutcome.REJECTED
      }
    }

    /**
     * Polls [isImeWindowVisible] for fast-fail, then always confirms with the authoritative
     * [isImeShownViaDumpsys] signal before returning. Returns true once the IME is confirmed
     * dismissed, false otherwise.
     *
     * Why this is needed: the IME dismissal animation can outlast the accessibility-event
     * settle wait. On Compose `EditText` + emulator runs, `onFinishInputView` fires ~20ms
     * after `dispatchAndAwaitSettleBlocking` returns from a GLOBAL_ACTION_BACK, so the
     * TYPE_INPUT_METHOD window is still enumerated when the post-check first runs. Polling
     * the cheap in-process check absorbs that transition; the final dumpsys gate closes
     * two gaps that the windows-only check leaves open:
     *   1. Timeout-but-actually-dismissed — enumeration stale at deadline, dumpsys confirms.
     *   2. Windows-null bypass — [isImeWindowVisible] returns false whenever
     *      `getServiceWindows()` is null (degraded under FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES),
     *      so without this gate the loop could exit "successfully" without ever observing
     *      the IME leave on a genuinely-stuck keyboard.
     */
    fun waitForImeDismissed(timeoutMs: Long): Boolean {
      PollingUtils.tryUntilSuccessOrTimeout(
        maxWaitMs = timeoutMs,
        intervalMs = 50,
        conditionDescription = "IME window absent from enumeration",
        condition = { !isImeWindowVisible() },
      )
      // Authoritative gate — one shell call per hideKeyboard regardless of poll outcome.
      return !isImeShownViaDumpsys()
    }

    private fun isImeShownViaDumpsys(): Boolean = try {
      parseDumpsysInputMethodShown(AdbCommandUtil.execShellCommand("dumpsys input_method"))
    } catch (e: Exception) {
      Console.log("[hideKeyboard] dumpsys input_method failed: ${e.message}")
      false
    }

    /**
     * Parses `dumpsys input_method` output and returns true when the WindowManager-recorded
     * IME visibility flag (`mInputShown=true`) is set on any line. Extracted from
     * [isImeShownViaDumpsys] so the parser can be exercised with captured fixture output
     * in unit tests without standing up the shell wrapper.
     *
     * Matching is line-anchored after trimming so we don't accidentally hit a substring
     * occurrence inside an unrelated diagnostic line.
     */
    internal fun parseDumpsysInputMethodShown(rawOutput: String): Boolean =
      rawOutput.lineSequence().any { it.trim().startsWith("mInputShown=true") }

    fun getCurrentLocale(): Locale = appContext.resources.configuration.getLocales().get(0)

    fun getScreenDimensions(): Pair<Int, Int> {
      val windowManager = requireService().getSystemService(WINDOW_SERVICE) as WindowManager

      return if (AndroidSdkVersion.isAtLeast(30)) {
        val metrics = windowManager.currentWindowMetrics
        val bounds = metrics.bounds
        Pair(bounds.width(), bounds.height())
      } else {
        val display = windowManager.defaultDisplay
        val size = Point()
        display.getRealSize(size)
        Pair(size.x, size.y)
      }
    }

    private fun internalDispatchGesture(gesture: GestureDescription): Boolean = TrailblazeTracer.traceDetail(
      "dispatchGesture",
      ACCESSIBILITY_TRACE_CAT,
    ) {
      if (Looper.myLooper() == Looper.getMainLooper()) {
        throw IllegalStateException("Cannot dispatch a gesture from the main thread")
      }

      val latch = CountDownLatch(1)
      val success = AtomicBoolean(false)

      val accepted = requireService()
        .dispatchGesture(
          gesture,
          object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
              success.set(true)
              latch.countDown()
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
              Console.log("Gesture was cancelled or failed.")
              success.set(false)
              latch.countDown()
            }
          },
          null,
        )
      // A rejected dispatch never gets a callback, so waiting out the timeout would only delay
      // the same failure.
      if (!accepted) {
        Console.log("Gesture was rejected by the system.")
        return@traceDetail false
      }

      val timeoutMs = gestureCompletionTimeoutMs(gestureLengthMs(gesture))
      try {
        if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
          Console.log("Gesture timed out after ${timeoutMs}ms.")
          success.set(false)
        }
      } catch (e: InterruptedException) {
        Console.log("Gesture wait interrupted: ${e.message}")
        success.set(false)
      }

      Thread.sleep(postGestureSettleTimeMs)
      success.get()
    }

    /**
     * How long a gesture may take to report completion beyond its own length before it counts as
     * not dispatched. A cancelled gesture reports `onCancelled` promptly, so this only matters when
     * the completion callback is LATE — and a late callback is not a failed gesture. On a slow
     * device-farm emulator the system can take several seconds to report a tap that already
     * landed: one run's tap stayed visibly pressed for ~7s before the screen it opened appeared,
     * and the old flat 2s wait failed that tap. The cost is only paid when a callback never
     * arrives at all.
     */
    private const val GESTURE_COMPLETION_SLACK_MS = 10_000L

    /** End of the gesture's last stroke, in ms from dispatch. */
    private fun gestureLengthMs(gesture: GestureDescription): Long =
      (0 until gesture.strokeCount).maxOfOrNull { i ->
        gesture.getStroke(i).let { it.startTime + it.duration }
      } ?: 0L

    /**
     * How long to wait for a gesture of [gestureLengthMs] to report completion. Scales with the
     * gesture: a flat timeout fails every long-press or swipe longer than itself, however healthy
     * the device.
     */
    internal fun gestureCompletionTimeoutMs(gestureLengthMs: Long): Long =
      gestureLengthMs + GESTURE_COMPLETION_SLACK_MS

    fun tap(x: Int, y: Int): Boolean {
      val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
      val gesture =
        GestureDescription.Builder()
          .addStroke(GestureDescription.StrokeDescription(path, 0, 100))
          .build()
      return internalDispatchGesture(gesture)
    }

    /**
     * Taps ([x], [y]) [count] times inside ONE gesture (2 = double-tap): each tap is its own
     * stroke, [MULTI_TAP_GAP_MS] apart, so the sequence lands well inside the platform's
     * double-tap timeout, which separate [tap] dispatches would not reliably do.
     */
    fun multiTap(x: Int, y: Int, count: Int): Boolean {
      val builder = GestureDescription.Builder()
      repeat(count) { i ->
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        builder.addStroke(
          GestureDescription.StrokeDescription(
            path,
            i * (MULTI_TAP_STROKE_MS + MULTI_TAP_GAP_MS),
            MULTI_TAP_STROKE_MS,
          ),
        )
      }
      return internalDispatchGesture(builder.build())
    }

    /**
     * Dispatches `ACTION_CLICK` on the live accessibility node whose screen bounds equal
     * [targetBounds], whose `className` matches [targetClassName] (when supplied), whose
     * `viewIdResourceName` matches [targetResourceId] (when supplied), and which advertises
     * `ACTION_CLICK` in its action list. Returns `true` when such a node was located AND
     * `performAction` returned true; `false` otherwise (caller should fall back to coordinate
     * gesture dispatch).
     *
     * Identity matching is by exact bounds + className + resourceId, not by coordinate
     * hit-test: callers pass the identity of the already-resolved selector node, so this
     * routine looks up that same node by identity rather than re-running a "what's at (x, y)"
     * walk. The className tiebreaker disambiguates merged-semantics trees where a clickable
     * wrapper and a non-clickable child share bounds (e.g. `android.view.View` clickable
     * wrapper over an `android.widget.Button` inner — same rect, different classes); the
     * resourceId tiebreaker disambiguates the equivalent in Compose merged-semantics trees.
     */
    fun tapByActionClickOnBounds(
      targetBounds: Rect,
      targetClassName: String? = null,
      targetResourceId: String? = null,
    ): Boolean {
      val root = getRootNodeInfo()
      if (root == null) {
        // Service has no active window root (transient — service rebinding, permission
        // hiccup, or the window we resolved against has been torn down). Log so an oncall
        // can grep for repeated occurrences without drowning normal runs.
        Console.log("[tapByActionClickOnBounds] no live root, caller will gesture-fall-back")
        return false
      }
      return root.useRecycling { rootNode ->
        findClickableNodeWithBounds(rootNode, targetBounds, targetClassName, targetResourceId)
          ?.useRecycling { it.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
          ?: false
      }
    }

    /**
     * Finds the **unique** node in the subtree rooted at [node] whose `getBoundsInScreen`
     * equals [targetBounds], whose `className` matches [targetClassName] (when supplied),
     * whose `viewIdResourceName` matches [targetResourceId] (when supplied), and which
     * advertises `ACTION_CLICK`. Returns null when no such node exists — or when more than
     * one does.
     *
     * Returns an independent [AccessibilityNodeInfo.obtain] copy on success so the caller
     * owns a handle that's lifecycle-independent from [node] and its descendants — the
     * recursive frames can then unconditionally recycle every `getChild` reference,
     * including the one whose subtree contained the match, without invalidating the returned
     * handle. This sidesteps both the leaked-ancestor and the double-recycle failure modes
     * the must-recycle contract is prone to with tree-walk patterns.
     *
     * Matching policy:
     * - Bounds equality is **exact** by design. A 1px shift between resolve and dispatch
     *   (mid-scroll, animation tick) means the resolved identity is stale and we want to
     *   miss + fall back to gesture rather than tap a different node whose bounds happen
     *   to overlap.
     * - `(bounds, className, resourceId)` is **not** unique in general, and both tiebreakers
     *   collapse for the shape that needs them most: a textless `android.view.View` with a
     *   null `resourceId` matches on bounds alone (null is a wildcard here), so an
     *   identical-bounds clickable ancestor is indistinguishable from the intended node.
     *   That is reachable rather than theoretical, because the selector resolves against the
     *   `filterImportantForAccessibility` view — which drops label-less clickable nodes —
     *   while this walk runs on the raw live tree where they still advertise `ACTION_CLICK`.
     *   So the whole subtree is searched and **more than one match is a miss**: ambiguity
     *   returns null and the caller gesture-falls-back, which is what the node would have
     *   gotten anyway before it qualified for this route. Picking a winner would tap a
     *   silently-wrong node and report success, since `performAction` returning true is
     *   never checked against any post-tap state.
     */
    private fun findClickableNodeWithBounds(
      node: AccessibilityNodeInfo,
      targetBounds: Rect,
      targetClassName: String?,
      targetResourceId: String?,
    ): AccessibilityNodeInfo? = findUniqueNodeWithBounds(
      node = node,
      targetBounds = targetBounds,
      targetClassName = targetClassName,
      targetResourceId = targetResourceId,
      logTag = "tapByActionClickOnBounds",
      ambiguityConsequence = "caller will gesture-fall-back",
      qualifies = { it.actionList?.any { action -> action.id == AccessibilityNodeInfo.ACTION_CLICK } == true },
    )

    /**
     * Dispatches `ACTION_FOCUS` on the live editable node whose identity matches
     * [targetBounds]/[targetClassName]/[targetResourceId], so a subsequent [inputText] finds it
     * as the focused editable. Returns `true` only when such a node was uniquely located AND
     * `performAction` returned true.
     *
     * Same identity-lookup contract as [tapByActionClickOnBounds] (see
     * [findUniqueNodeWithBounds]), with two differences that follow from what focus is:
     * - the node must be `isEditable`, because typing is the only reason we focus. A focus
     *   dispatched at a non-editable node would return true while leaving the previously focused
     *   field to receive the text.
     * - it must advertise `ACTION_FOCUS`. The platform swaps that action for `ACTION_CLEAR_FOCUS`
     *   once a view holds focus, so an already-focused field is handled by the caller
     *   ([planActionFocusRoute] short-circuits it) and never reaches this walk.
     *
     * Unlike the tap route there is no coordinate fallback: a caller that cannot focus the named
     * field must fail rather than type into whichever field happened to be focused.
     */
    fun focusByActionFocusOnBounds(
      targetBounds: Rect,
      targetClassName: String? = null,
      targetResourceId: String? = null,
    ): Boolean {
      val root = getRootNodeInfo()
      if (root == null) {
        Console.log("[focusByActionFocusOnBounds] no live root, cannot focus target field")
        return false
      }
      return root.useRecycling { rootNode ->
        findUniqueNodeWithBounds(
          node = rootNode,
          targetBounds = targetBounds,
          targetClassName = targetClassName,
          targetResourceId = targetResourceId,
          logTag = "focusByActionFocusOnBounds",
          ambiguityConsequence = "caller will fail the step",
          qualifies = { candidate ->
            candidate.isEditable &&
              candidate.actionList?.any { it.id == AccessibilityNodeInfo.ACTION_FOCUS } == true
          },
        )?.useRecycling { it.performAction(AccessibilityNodeInfo.ACTION_FOCUS) } ?: false
      }
    }

    /**
     * Finds the **unique** node in the subtree rooted at [node] whose identity matches and for
     * which [qualifies] holds. Returns null when no such node exists — or when more than one
     * does, logging the ambiguity under [logTag] with [ambiguityConsequence] naming what the
     * caller will do about it.
     *
     * Returns an independent [AccessibilityNodeInfo.obtain] copy on success so the caller owns a
     * handle that's lifecycle-independent from [node] and its descendants.
     */
    private fun findUniqueNodeWithBounds(
      node: AccessibilityNodeInfo,
      targetBounds: Rect,
      targetClassName: String?,
      targetResourceId: String?,
      logTag: String,
      ambiguityConsequence: String,
      qualifies: (AccessibilityNodeInfo) -> Boolean,
    ): AccessibilityNodeInfo? {
      val matches = mutableListOf<AccessibilityNodeInfo>()
      collectNodesWithBounds(node, targetBounds, targetClassName, targetResourceId, qualifies, matches)
      if (matches.size == 1) return matches.single()
      if (matches.size > 1) {
        Console.log(
          "[$logTag] ambiguous identity: ${matches.size} live nodes match " +
            "bounds=$targetBounds className=$targetClassName resourceId=$targetResourceId, " +
            "$ambiguityConsequence",
        )
      }
      matches.forEach { it.recycle() }
      return null
    }

    /**
     * Appends an [AccessibilityNodeInfo.obtain] copy of every node in the subtree rooted at
     * [node] whose identity matches and for which [qualifies] holds, to [into]. Descends past a
     * match on purpose — an identical-bounds ancestor and descendant both matching is exactly
     * the ambiguity [findUniqueNodeWithBounds] needs to see. Ownership of each appended copy
     * passes to the caller.
     */
    private fun collectNodesWithBounds(
      node: AccessibilityNodeInfo,
      targetBounds: Rect,
      targetClassName: String?,
      targetResourceId: String?,
      qualifies: (AccessibilityNodeInfo) -> Boolean,
      into: MutableList<AccessibilityNodeInfo>,
    ) {
      val nodeBounds = Rect().also(node::getBoundsInScreen)
      val classMatches = targetClassName == null || node.className?.toString() == targetClassName
      val resourceMatches = targetResourceId == null || node.viewIdResourceName == targetResourceId
      if (nodeBounds == targetBounds && classMatches && resourceMatches && qualifies(node)) {
        into += AccessibilityNodeInfo.obtain(node)
      }
      for (i in 0 until node.childCount) {
        node.getChild(i)?.useRecycling { child ->
          collectNodesWithBounds(
            child,
            targetBounds,
            targetClassName,
            targetResourceId,
            qualifies,
            into,
          )
        }
      }
    }

    /**
     * Fully qualified names of the framework's parceled ClickableSpan replacements. When a
     * node's text crosses the accessibility IPC boundary, the platform substitutes each
     * ClickableSpan/URLSpan with `AccessibilityClickableSpan`/`AccessibilityURLSpan`, whose
     * `onClick` performs the click on the owning app's real span through the node's
     * connection. Both classes are `@hide` (absent from the public SDK), so the span-click
     * dispatch gates on the runtime class name and calls through the public base-class
     * `ClickableSpan.onClick` virtually.
     */
    private val REMOTE_CLICKABLE_SPAN_CLASSES = setOf(
      "android.text.style.AccessibilityClickableSpan",
      "android.text.style.AccessibilityURLSpan",
    )

    /**
     * Activates the in-text link whose span substring equals [linkText] and whose owning
     * text node contains ([targetX], [targetY]) — the resolved synthetic child's center —
     * by invoking the parceled span's own click transport, the same activation path
     * TalkBack uses (see [REMOTE_CLICKABLE_SPAN_CLASSES]). No coordinate gesture is
     * involved, so this survives the layout reflow and scroll drift that can move a link
     * between capture and dispatch. The point constraint
     * preserves the resolved node's identity when the same link text appears in several
     * text nodes; same-text spans within one node are told apart by their per-char bounds
     * (see [pickTextLinkSpanIndex]). Searches the same merged window roots the capture
     * walked (see [getCaptureWindowRoots]), so a link child resolved from a non-active
     * secondary application window can still dispatch. Returns `false` when no live node
     * carries a matching span, or when the frontmost window covering the tap point carries
     * none (caller should fall back to coordinate gesture dispatch, which obeys z-order).
     */
    fun clickTextLinkSpan(linkText: String, targetX: Int, targetY: Int): Boolean {
      traceAwaitTreeStable()
      val roots = TrailblazeTracer.traceDetail("getCaptureWindowRoots", ACCESSIBILITY_TRACE_CAT) {
        getCaptureWindowRoots()
      }
      if (roots.isEmpty()) {
        Console.log("[clickTextLinkSpan] no live window roots, caller will gesture-fall-back")
        return false
      }
      // Search front-to-back: capture order is ascending layer (base window first), but a
      // physical tap lands in the frontmost window, so when an overlay and the base window
      // both carry the same link text at the tap point, z-order must pick the overlay's span.
      // A frontmost root that covers the tap point but carries no matching span STOPS the
      // search rather than letting it continue into lower roots: `ClickableSpan.onClick`
      // bypasses pointer hit-testing, so dispatching below that root would activate a link a
      // physical tap could not reach — miss instead and let the caller's gesture fallback
      // obey real z-order. The short-circuit still recycles every root (getCaptureWindowRoots'
      // caller-owns contract).
      var clicked = false
      var coveredByFrontWindow = false
      for (root in roots.asReversed()) {
        root.useRecycling { rootNode ->
          if (!clicked && !coveredByFrontWindow) {
            refreshTreeInPlace(rootNode)
            clicked = clickTextLinkSpanInSubtree(rootNode, linkText, targetX, targetY)
            if (!clicked && rootNode.boundsContain(targetX, targetY)) {
              coveredByFrontWindow = true
              Console.log(
                "[clickTextLinkSpan] frontmost root covering ($targetX, $targetY) has no " +
                  "matching span, caller will gesture-fall-back",
              )
            }
          }
        }
      }
      return clicked
    }

    /**
     * DFS for a node containing ([targetX], [targetY]) whose text carries a ClickableSpan
     * whose substring equals [linkText]; clicks that span and returns true. Children are
     * walked last-to-first because later siblings paint on top (the same same-window z-order
     * convention `TapOcclusionGuard` relies on), so when a covering later child and a covered
     * earlier one both carry a matching span at the point, the visible one wins. A covering
     * child WITHOUT a matching span cannot stop the walk the way a covering window root does:
     * transparent full-bleed containers (scroll views, constraint layouts) "cover" every
     * point in their subtree, so stop-on-cover here would break span lookup everywhere; the
     * window-level stop plus the plan-time `isVisibleToUser` gate handle opaque overlays.
     */
    private fun clickTextLinkSpanInSubtree(
      node: AccessibilityNodeInfo,
      linkText: String,
      targetX: Int,
      targetY: Int,
    ): Boolean {
      val spanned = node.text as? Spanned
      if (spanned != null && node.boundsContain(targetX, targetY)) {
        // Only the parceled accessibility variants carry the remote-click transport. A plain
        // ClickableSpan here would mean same-process text, whose onClick contract we can't
        // rely on — such spans are not candidates, and the caller's gesture fallback handles
        // a candidate-less tree.
        val candidates = spanned.getSpans(0, spanned.length, ClickableSpan::class.java).filter { span ->
          val start = spanned.getSpanStart(span)
          val end = spanned.getSpanEnd(span)
          start >= 0 && end > start &&
            spanned.subSequence(start, end).toString().stripLocalizationKeyMarkers() == linkText &&
            span.javaClass.name in REMOTE_CLICKABLE_SPAN_CLASSES
        }
        if (candidates.isNotEmpty()) {
          val match = if (candidates.size == 1) {
            candidates.single()
          } else {
            // Same link text more than once in one paragraph: re-derive each span's on-screen
            // bounds (IPC per candidate, duplicate case only) and take the one the resolved
            // child's center falls in. When no candidate contains the point, the duplicates
            // are positionally indistinguishable — clicking an arbitrary one could activate
            // the wrong link, so miss instead and let the caller's gesture fallback aim at
            // the resolved child's own coordinates.
            val candidateBounds = candidates.map { span ->
              val start = spanned.getSpanStart(span)
              node.charRangeBounds(start, spanned.getSpanEnd(span) - start)
            }
            val index = pickTextLinkSpanIndex(candidateBounds, targetX, targetY)
            if (index == null) {
              Console.log(
                "[clickTextLinkSpan] ${candidates.size} same-text spans but none contain " +
                  "($targetX, $targetY), caller will gesture-fall-back",
              )
              return false
            }
            candidates[index]
          }
          // The throwaway View satisfies onClick's non-null parameter; the parceled variants
          // ignore it entirely.
          match.onClick(View(requireService()))
          return true
        }
      }
      return (node.childCount - 1 downTo 0).any { i ->
        node.getChild(i)?.useRecycling { child ->
          clickTextLinkSpanInSubtree(child, linkText, targetX, targetY)
        } == true
      }
    }

    private fun AccessibilityNodeInfo.boundsContain(x: Int, y: Int): Boolean {
      val rect = Rect()
      getBoundsInScreen(rect)
      return rect.contains(x, y)
    }

    /**
     * Runs [block] with this node, then recycles it. The node must not be referenced after
     * this returns. Mirrors `AutoCloseable.use()` semantics — [AccessibilityNodeInfo] does
     * not implement `AutoCloseable`, so this gives us the same "scoped resource" idiom
     * without the nested try/finally noise.
     */
    private inline fun <R> AccessibilityNodeInfo.useRecycling(
      block: (AccessibilityNodeInfo) -> R,
    ): R {
      try {
        return block(this)
      } finally {
        recycle()
      }
    }

    fun pressBack() {
      requireService().performGlobalAction(GLOBAL_ACTION_BACK)
    }

    fun pressHome() {
      requireService().performGlobalAction(GLOBAL_ACTION_HOME)
    }

    /**
     * Launches an app by package ID using the service's [Context].
     *
     * Uses [Intent.FLAG_ACTIVITY_NEW_TASK] and [Intent.FLAG_ACTIVITY_CLEAR_TASK] to clear
     * the activity task stack, giving a fresh UI start without needing shell permissions.
     */
    fun launchApp(appId: String) {
      val service = requireService()
      val intent = service.packageManager.getLaunchIntentForPackage(appId)
        ?: error("No launcher intent found for package: $appId")
      intent.addFlags(
        android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
          android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK,
      )
      service.startActivity(intent)
    }

    fun setClipboard(text: String) {
      val clipboardManager =
        requireService().getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
      val clip = android.content.ClipData.newPlainText("Trailblaze", text)
      clipboardManager.setPrimaryClip(clip)
    }

    fun getClipboardText(): String? {
      val clipboardManager =
        requireService().getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
      return clipboardManager.primaryClip?.getItemAt(0)?.text?.toString()
    }

    /**
     * Scrolls in the given direction using a swipe gesture.
     *
     * @param forward true to scroll forward (swipe up), false to scroll backward (swipe down)
     */
    fun scroll(forward: Boolean): Boolean {
      val (width, height) = getScreenDimensions()
      val centerX = width / 2
      val startY: Int
      val endY: Int
      if (forward) {
        startY = (height * 0.7).toInt()
        endY = (height * 0.3).toInt()
      } else {
        startY = (height * 0.3).toInt()
        endY = (height * 0.7).toInt()
      }
      return directionalSwipe(
        durationMs = 300,
        startX = centerX,
        startY = startY,
        endX = centerX,
        endY = endY,
      )
    }

    /**
     * Captures a screenshot, preferring the fast UiAutomation path when instrumentation is
     * available and falling back to the native AccessibilityService API otherwise.
     *
     * - **UiAutomation path**: No rate limit, no overhead. Requires an active instrumentation
     *   test context (e.g., AndroidJUnitRunner). Routed through
     *   [InstrumentationUtil.withUiAutomation], which always requests
     *   [UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES] (so reconnection can't destroy
     *   our running accessibility service) and transparently recovers a stale / half-connected
     *   handle (e.g. one left over from a cancelled prior session) by clearing the cached handle,
     *   reconnecting, and retrying the screenshot once before this method falls back to native.
     *   See [InstrumentationUtil.withUiAutomation] for the exact handle signatures it recovers
     *   from. Without that recovery a single wedged handle would silently degrade every
     *   subsequent screenshot to the slower native path until the next reconnect.
     *
     * - **Native fallback** ([captureScreenshotNative]): Uses the AccessibilityService's own
     *   [takeScreenshot] API (API 30+), which enforces a 333ms minimum interval. Used when
     *   the accessibility service runs standalone without instrumentation, or when UiAutomation
     *   recovery itself could not restore a working handle.
     *
     * **Important**: All code paths that obtain a [UiAutomation] reference must use
     * [UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES]. Calling `getUiAutomation()`
     * without this flag (or with flags=0) will reconnect UiAutomation and destroy the running
     * accessibility service. Going through [InstrumentationUtil.withUiAutomation] is how this
     * path guarantees the flag (and the shared stale-handle recovery) without re-deriving the
     * signature list or reflection logic here.
     *
     * [onGrabOrdered] runs once nothing can overtake the grab: holding the UiAutomation lock, so a
     * shell-dispatched action queues behind the grab, or after the native fallback has its frame,
     * since that path first sleeps out its rate limit. It may run more than once.
     */
    fun captureScreenshot(onGrabOrdered: () -> Unit = {}): Bitmap? = TrailblazeTracer.traceDetail(
      "captureScreenshot",
      ACCESSIBILITY_TRACE_CAT,
    ) {
      try {
        InstrumentationUtil.withUiAutomation {
          onGrabOrdered()
          takeScreenshot()
        }
      } catch (e: Exception) {
        Console.log(
          "captureScreenshot: UiAutomation unavailable (${e.message}), " +
            "falling back to native accessibility screenshot"
        )
        // Its own span: the native path is rate-limited to one capture every 333ms, so a run that
        // silently degraded onto it looks like "screenshots got slow" and nothing else.
        TrailblazeTracer.traceDetail("captureScreenshot.nativeFallback", ACCESSIBILITY_TRACE_CAT) {
          captureScreenshotNativeBlocking()
        }
      }.also { onGrabOrdered() }
    }

    /**
     * Captures a screenshot using the AccessibilityService's native [takeScreenshot] API.
     *
     * This API (available on API 30+) enforces a 333ms minimum interval between captures
     * (`ACCESSIBILITY_TAKE_SCREENSHOT_REQUEST_INTERVAL_TIMES_MS` in the framework). This
     * method respects that rate limit by tracking the last capture timestamp and sleeping
     * if needed.
     *
     * Prefer [captureScreenshot] which auto-selects the fastest available path. This method
     * is exposed for callers that need the native path explicitly, or for contexts where
     * UiAutomation is unavailable (e.g., standalone accessibility service without
     * instrumentation).
     */
    suspend fun captureScreenshotNative(): Bitmap? {
      if (!AndroidSdkVersion.isAtLeast(30)) {
        Console.log("captureScreenshotNative: API Level too low, screenshot not supported")
        return null
      }

      val currTimeMs = Clock.System.now().toEpochMilliseconds()
      val timeElapsedSinceLastScreenshot: Long = currTimeMs - lastNativeScreenshotTimestampMs.get()
      if (timeElapsedSinceLastScreenshot < NATIVE_SCREENSHOT_MIN_INTERVAL_MS) {
        val remainingTime = NATIVE_SCREENSHOT_MIN_INTERVAL_MS - timeElapsedSinceLastScreenshot
        if (remainingTime > 0) {
          delay(remainingTime)
        }
      }

      return suspendCancellableCoroutine { continuation ->
        requireService()
          .takeScreenshot(
            Display.DEFAULT_DISPLAY,
            { runnable: Runnable -> Thread(runnable).start() },
            object : TakeScreenshotCallback {
              override fun onSuccess(screenshotResult: ScreenshotResult) {
                lastNativeScreenshotTimestampMs.set(Clock.System.now().toEpochMilliseconds())
                val hardwareBuffer: HardwareBuffer = screenshotResult.hardwareBuffer
                val colorSpace: ColorSpace = screenshotResult.colorSpace
                val bitmap = Bitmap.wrapHardwareBuffer(hardwareBuffer, colorSpace)
                hardwareBuffer.close()
                continuation.resume(bitmap)
              }

              override fun onFailure(errorCode: Int) {
                Console.log("captureScreenshotNative failed with errorCode: $errorCode")
                continuation.resume(null)
              }
            },
          )
      }
    }

    /**
     * Framework-enforced minimum interval between native accessibility screenshots.
     * See: AccessibilityService.ACCESSIBILITY_TAKE_SCREENSHOT_REQUEST_INTERVAL_TIMES_MS
     */
    private const val NATIVE_SCREENSHOT_MIN_INTERVAL_MS = 333L

    /** Per-tap press length and the pause between presses for [multiTap]. */
    private const val MULTI_TAP_STROKE_MS = 50L
    private const val MULTI_TAP_GAP_MS = 50L

    private val lastNativeScreenshotTimestampMs =
      AtomicLong(Clock.System.now().toEpochMilliseconds() - NATIVE_SCREENSHOT_MIN_INTERVAL_MS)

    /** Blocking wrapper around [captureScreenshotNative] for use from non-coroutine contexts. */
    private fun captureScreenshotNativeBlocking(): Bitmap? = kotlinx.coroutines.runBlocking {
      captureScreenshotNative()
    }

    fun longPress(x: Int, y: Int, durationMs: Long = 500): Boolean {
      val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }

      val gesture =
        GestureDescription.Builder()
          .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
          .build()

      return internalDispatchGesture(gesture)
    }

    fun directionalSwipe(
      durationMs: Long,
      startX: Int,
      startY: Int,
      endX: Int,
      endY: Int,
    ): Boolean {
      val start = Point(startX, startY)
      val end = Point(endX, endY)

      val path =
        Path().apply {
          moveTo(start.x.toFloat(), start.y.toFloat())
          lineTo(end.x.toFloat(), end.y.toFloat())
        }

      val gesture =
        GestureDescription.Builder()
          .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
          .build()
      return internalDispatchGesture(gesture)
    }

    /**
     * Reports keyboard visibility by checking for an IME window in the window list — a stronger
     * signal than the previous "focused editable node" heuristic, which produced false positives
     * when focus lingered after dismissal. Falls back to the focused-editable check if windows
     * aren't enumerable (e.g., older OEMs or pre-init).
     */
    fun isKeyboardVisible(): Boolean {
      val windows = getServiceWindows()
      if (!windows.isNullOrEmpty()) {
        return windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
      }
      val root = requireService().rootInActiveWindow ?: return false
      val focusedNode = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
      val visible = focusedNode?.isEditable == true
      focusedNode?.recycle()
      root.recycle()
      return visible
    }

    fun inputText(text: String): Boolean = TrailblazeTracer.traceDetail(
      name = "inputText",
      cat = ACCESSIBILITY_TRACE_CAT,
      args = mapOf("length" to text.length.toString()),
    ) {
      if (Looper.myLooper() == Looper.getMainLooper()) {
        throw IllegalStateException("Cannot run from main thread")
      }
      // Empty input is a no-op; verifying via focused-text-changed would never succeed.
      if (text.isEmpty()) return@traceDetail true

      val initialFocusedText = awaitFocusedEditableText() ?: run {
        Console.log(
          "No editable, focused node found in hierarchy " +
            "(waited ${FOCUSED_EDITABLE_WAIT_TIMEOUT_MS}ms for one to take focus)"
        )
        return@traceDetail false
      }

      // Fast ACTION_SET_TEXT path first; its verify reads the dispatched node directly.
      when (val outcome = tryDispatchActionSetText(text)) {
        SetTextOutcome.Landed -> return@traceDetail true
        SetTextOutcome.NotDispatched -> Unit
        is SetTextOutcome.Unconfirmed -> {
          when (outcome.plan) {
            UnconfirmedSetTextPlan.TYPE_KEYSTROKES -> Unit
            UnconfirmedSetTextPlan.AWAIT_WEBVIEW_READBACK -> {
              Console.log(
                "inputText (length=${text.length}) ACTION_SET_TEXT did not take effect in " +
                  "WebView (no change read back within ${WEBVIEW_READBACK_TIMEOUT_MS}ms, or the " +
                  "field went away); not synthesizing keystrokes to avoid duplicate entry."
              )
              return@traceDetail false
            }
            UnconfirmedSetTextPlan.ACCEPT_UNREADABLE -> {
              Console.log(
                "inputText (length=${text.length}) ACTION_SET_TEXT dispatched to a WebView " +
                  "password field; its value is not exposed to accessibility, so the entry " +
                  "could not be confirmed."
              )
              return@traceDetail true
            }
          }
        }
      }

      // Fall back to keystroke synthesis. Some masked EditTexts (e.g., payment-form
      // MM/YY, CVV, ZIP fields) silently reject ACTION_SET_TEXT in their TextWatcher
      // pipeline and only accept real per-character KeyEvents.
      Console.log(
        "inputText (length=${text.length}) ACTION_SET_TEXT did not land; " +
          "falling back to keystroke synthesis."
      )
      return@traceDetail performInputTextWithVerifyAndRetry(text, initialFocusedText)
    }

    /**
     * Appends [text] to the focused editable node's existing content via `ACTION_SET_TEXT`.
     * Returns the action's boolean result (or false when no focused editable exists). Callers
     * must verify the field actually changed via [focusedTextChangedFrom] — many masked
     * EditTexts return true here while silently rejecting the CharSequence.
     *
     * **Why we append rather than set-only.** `ACTION_SET_TEXT` REPLACES the entire field, so
     * dispatching just [text] clears whatever was already there. The instrumentation (Maestro/
     * UiAutomator) and iOS drivers insert at the cursor and never clear, and the keystroke-
     * synthesis fallback below (`inputTextByTyping`) also appends — so a set-only fast path made
     * the accessibility driver the odd one out (it wiped the field before typing). We read the
     * node's current text and set `existing + text` to match the other drivers' additive
     * behavior. (This appends at the end; it does not honor a mid-field cursor position — the
     * common focus-then-type flow puts the caret at the end, and the reported divergence was
     * purely the clearing, not caret placement.)
     *
     * **Hint text is not content.** For an empty editable displaying its placeholder,
     * `AccessibilityNodeInfo.getText()` returns the hint string itself while `isShowingHintText()`
     * is true. Concatenating that would prepend the placeholder to the input (e.g. "Enter amount"
     * + "1234"). [resolveExistingEditableText] gates the read on `isShowingHintText` so a
     * hint-showing field reads as empty — we append to real content only.
     */
    private fun tryDispatchActionSetText(text: String): SetTextOutcome {
      val root = getApplicationWindowRoot() ?: return SetTextOutcome.NotDispatched
      return try {
        val editableNode = findFocusedEditableNode(root) ?: return SetTextOutcome.NotDispatched
        try {
          val existing =
            resolveExistingEditableText(
              editableNode.text?.toString(),
              editableNode.isShowingHintText,
            )
          val expected = existing + text
          if (!dispatchSetTextValue(editableNode, expected)) return SetTextOutcome.NotDispatched
          // Every input comes from the dispatched node, not a re-find of whatever holds focus
          // after the wait.
          confirmSetText(
            inWebView = { isInWebView(editableNode) },
            isPassword = editableNode.isPassword,
            awaitChange = { timeoutMs -> awaitNodeTextChangedFrom(editableNode, existing, timeoutMs) },
          )
        } finally {
          editableNode.recycle()
        }
      } finally {
        root.recycle()
      }
    }

    /**
     * Polls [node] until its own text differs from [before], calling
     * [AccessibilityNodeInfo.refresh] before each read. A failed refresh means the node is gone (the
     * page navigated, the field re-rendered), so no later read can succeed and the poll stops.
     *
     * **The refresh is the point** (and the reason [findFocusedEditableNode] refreshes too). A node
     * from a tree walk is served from the accessibility client's cache, which is invalidated by
     * accessibility events — and a Compose field frequently emits none for a programmatic
     * `ACTION_SET_TEXT`. The read is then not slow but pinned: it reports the pre-dispatch text
     * forever, so no wait length can ride it out. That is what sent fields whose set-text had
     * visibly landed down the keystroke path, entering the input a second and third time.
     *
     * **Changed, not equal**, because fields normalize: an all-caps filter, a card number gaining
     * spaces. Equality would read those as failed writes and type over them, leaving a state
     * [resolveDoubledInputCorrection] cannot repair (the field no longer starts with the raw
     * expected value). Moving off the pre-dispatch value is what proves the dispatch landed; a
     * field that silently rejects it does not move and still falls through.
     */
    private fun awaitNodeTextChangedFrom(
      node: AccessibilityNodeInfo,
      before: String,
      timeoutMs: Long,
    ): Readback = TrailblazeTracer.traceDetail("awaitNodeTextChanged", ACCESSIBILITY_TRACE_CAT) {
      val deadline = Clock.System.now().toEpochMilliseconds() + timeoutMs
      do {
        if (!node.refresh()) return@traceDetail Readback.NODE_GONE
        val current = resolveExistingEditableText(node.text?.toString(), node.isShowingHintText)
        if (current != before) return@traceDetail Readback.CHANGED
        Thread.sleep(VERIFY_POLL_INTERVAL_MS)
      } while (Clock.System.now().toEpochMilliseconds() < deadline)
      Readback.UNCHANGED
    }

    /** Dispatches `ACTION_SET_TEXT` with [value] (the FULL field content — SET_TEXT replaces). */
    private fun dispatchSetTextValue(editableNode: AccessibilityNodeInfo, value: String): Boolean {
      val args =
        Bundle().apply {
          putCharSequence(
            AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
            value,
          )
        }
      return editableNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    /**
     * Read-only access to the currently focused editable field's text. Returns null when no
     * focused editable exists in the application window. Returns "" for an empty/hint-state
     * field (via [resolveExistingEditableText], so a placeholder never leaks in as the baseline)
     * — the caller distinguishes by treating the initial text as the baseline to compare
     * post-input.
     */
    private fun readFocusedEditableText(): String? {
      val root = getApplicationWindowRoot() ?: run {
        Console.log("getApplicationWindowRoot returned null")
        return null
      }
      return try {
        val editableNode = findFocusedEditableNode(root) ?: return null
        try {
          resolveExistingEditableText(editableNode.text?.toString(), editableNode.isShowingHintText)
        } finally {
          editableNode.recycle()
        }
      } finally {
        root.recycle()
      }
    }

    /**
     * [readFocusedEditableText], but polls for up to [FOCUSED_EDITABLE_WAIT_TIMEOUT_MS] for a
     * focused editable to appear before answering null.
     *
     * A tap returns once its click is dispatched and the tree settles, which is not the instant the
     * field holds input focus with a live IME connection — a Compose field publishes that a
     * readback later. An `inputText` firing into that window found no focused editable and typed
     * nothing (observed 30ms after the tap), and the no-selector caller discards this result, so
     * the trail passed and failed downstream on an unrelated selector. Waiting changes neither
     * answer: a slow field now gets typed into, and one with no editable at all (`inputText` aimed
     * at a PIN pad) still answers null, just later.
     */
    private fun awaitFocusedEditableText(): String? =
      TrailblazeTracer.traceDetail("awaitFocusedEditable", ACCESSIBILITY_TRACE_CAT) {
        val deadline =
          Clock.System.now().toEpochMilliseconds() + FOCUSED_EDITABLE_WAIT_TIMEOUT_MS
        do {
          readFocusedEditableText()?.let { return@traceDetail it }
          Thread.sleep(VERIFY_POLL_INTERVAL_MS)
        } while (Clock.System.now().toEpochMilliseconds() < deadline)
        null
      }

    /**
     * Makes sure [text] lands in the focused field via [InstrumentationUtil.inputTextByTyping],
     * preferring the cheapest path that can prove it: each attempt first re-reads the field and
     * returns true WITHOUT typing when an earlier dispatch has visibly landed late. Retries once if
     * the first was swallowed by an IME-not-ready race (seen on payment-form postal fields).
     *
     * Every true return runs [correctDoubledInputIfVisible], since "the field changed" can mean two
     * dispatches both landed — as does falling out of the loop, where a readback slower than the
     * whole loop hides that same duplication. Returns false only when nothing could be shown to
     * have landed, or the keystroke loop threw.
     */
    private fun performInputTextWithVerifyAndRetry(text: String, baselineText: String): Boolean {
      val attempts = 2
      for (attempt in 1..attempts) {
        // A dispatch whose verify window already expired (the ACTION_SET_TEXT fast path, or this
        // loop's own previous attempt) can still land late — a busy emulator's accessibility
        // readback lags the real field by upwards of a second. Typing over that late-landing
        // dispatch enters a SECOND copy of [text], so re-read immediately before synthesizing
        // keystrokes and treat any change from the baseline as the input having landed. The
        // change can itself already be the doubled state (attempt 1's keystrokes AND the
        // fast-path SET_TEXT both landing after their verify windows), so this early return
        // still goes through the duplication check.
        val preTypeText = readFocusedEditableText() ?: return false
        if (preTypeText != baselineText) {
          correctDoubledInputIfVisible(baselineText, text)
          return true
        }
        try {
          InstrumentationUtil.inputTextByTyping(text)
        } catch (t: Throwable) {
          Console.log(
            "inputText (length=${text.length}) via inputTextByTyping failed " +
              "(attempt $attempt/$attempts): ${t::class.java.simpleName}: ${t.message}"
          )
          return false
        }
        if (focusedTextChangedFrom(baselineText, VERIFY_POLL_TIMEOUT_MS)) {
          correctDoubledInputIfVisible(baselineText, text)
          return true
        }
        if (attempt < attempts) {
          Console.log(
            "inputText (length=${text.length}) first dispatch did not change focused text; " +
              "redispatching once."
          )
        }
      }

      // Every verify window missing is not the same as nothing landing: if the readback trails the
      // whole loop, each dispatch did reach the field and the duplication is only now visible.
      // Repair before answering, and report success when it fires — a field holding the input three
      // times cannot honestly be called "not typed".
      if (correctDoubledInputIfVisible(baselineText, text)) return true
      return false
    }

    /**
     * Repairs the "typed twice" end state the pre-type re-read above cannot close: the earlier
     * `ACTION_SET_TEXT` lands while the keystrokes are still being synthesized, leaving the field
     * as `baseline + text + text` (observed on farm emulators as a search box reading
     * "BagelBagel", which filters the list to nothing and fails the following tap).
     *
     * The judgment waits for the readback to SETTLE first ([awaitFocusedEditableTextSettled]):
     * the callers' change-verify returns on the FIRST non-baseline snapshot, which on the lagging
     * readback this path exists for can be a mid-keystroke partial ("BagelBag") or the
     * not-yet-doubled intermediate ("Bagel") — a single immediate read would miss the duplication
     * that surfaces one readback later. The gate on the settled value still requires the expected
     * value to be intact at the front, with everything after it explainable as re-entered copies
     * of [text] (see [resolveDoubledInputCorrection]) — so a masked field (readback is dots) or an
     * app-transformed field never matches and is left untouched. The corrective dispatch re-reads
     * the node it is about to rewrite and refuses if the content moved after the settle. Best-
     * effort: a field that rejects the corrective `ACTION_SET_TEXT` keeps its current content,
     * which is no worse than before this correction existed.
     *
     * Returns whether the field was actually rewritten — which is also the caller's proof that the
     * input landed, since a field can only read as duplicated if the dispatches reached it.
     */
    private fun correctDoubledInputIfVisible(baselineText: String, text: String): Boolean {
      val settled = awaitFocusedEditableTextSettled() ?: return false
      val corrected = resolveDoubledInputCorrection(baselineText, text, settled) ?: return false
      val root = getApplicationWindowRoot() ?: return false
      try {
        val editableNode = findFocusedEditableNode(root) ?: return false
        try {
          val current =
            resolveExistingEditableText(
              editableNode.text?.toString(),
              editableNode.isShowingHintText,
            )
          // The field moved between the settle and this dispatch — correcting now could clobber
          // newer content, so leave it alone.
          if (current != settled) return false
          Console.log(
            "inputText (length=${text.length}) detected duplicated input " +
              "(field length ${current.length}); correcting to the expected value."
          )
          // `performAction` answering true does not prove the field took the value, and a caller
          // turns this Boolean into `inputText` success — so read back before claiming the repair.
          if (!dispatchSetTextValue(editableNode, corrected)) return false
          return awaitNodeTextChangedFrom(editableNode, settled, SET_TEXT_VERIFY_TIMEOUT_MS) ==
            Readback.CHANGED
        } finally {
          editableNode.recycle()
        }
      } finally {
        root.recycle()
      }
    }

    /**
     * Polls the focused editable field until two consecutive reads
     * [DOUBLED_INPUT_SETTLE_INTERVAL_MS] apart agree, returning that settled value. Returns the
     * last read (still-moving) value if [DOUBLED_INPUT_SETTLE_TIMEOUT_MS] expires first — the
     * caller's exact-duplication gate makes judging a still-moving value safe (a partial never
     * matches) — and null when no focused editable exists. Only the duplication-repair path pays
     * this wait; it is already the slow recovery path.
     */
    private fun awaitFocusedEditableTextSettled(): String? =
      TrailblazeTracer.traceDetail("awaitFocusedEditableTextSettled", ACCESSIBILITY_TRACE_CAT) {
        val deadline =
          Clock.System.now().toEpochMilliseconds() + DOUBLED_INPUT_SETTLE_TIMEOUT_MS
        var previous = readFocusedEditableText() ?: return@traceDetail null
        while (Clock.System.now().toEpochMilliseconds() < deadline) {
          Thread.sleep(DOUBLED_INPUT_SETTLE_INTERVAL_MS)
          val current = readFocusedEditableText() ?: return@traceDetail null
          if (current == previous) return@traceDetail current
          previous = current
        }
        previous
      }

    /**
     * Polls the focused editable field's text for up to [timeoutMs], returning true as soon as
     * its text differs from [baselineText]. Returns false if the timeout expires with no
     * change, or if the focused editable disappears (e.g., field lost focus to a navigation).
     * The disappearance case returns false because we can't safely redispatch — there's no
     * field to type into.
     */
    private fun focusedTextChangedFrom(baselineText: String, timeoutMs: Long): Boolean =
      // Spanned separately from [inputText] because on the WebView recovery path this poll can run
      // for seconds while everything around it is milliseconds — which reads as "inputText is slow"
      // unless the wait is visible as its own block.
      TrailblazeTracer.traceDetail("awaitFocusedTextChanged", ACCESSIBILITY_TRACE_CAT) {
        val deadline = Clock.System.now().toEpochMilliseconds() + timeoutMs
        while (Clock.System.now().toEpochMilliseconds() < deadline) {
          val current = readFocusedEditableText() ?: return@traceDetail false
          if (current != baselineText) return@traceDetail true
          Thread.sleep(VERIFY_POLL_INTERVAL_MS)
        }
        false
      }

    /**
     * How long [focusedTextChangedFrom] polls before declaring the keystrokes unlanded.
     * 500ms covers the worst observed dispatch-to-text-applied latency on a slow payment-form
     * postal field (a first dispatch took ~515ms before the field accepted the next try)
     * without padding the success path noticeably — text changes normally land within one
     * or two poll intervals.
     */
    private const val VERIFY_POLL_TIMEOUT_MS = 500L

    /**
     * Poll cadence inside [focusedTextChangedFrom]. 50ms gives ~10 reads inside the timeout
     * window — enough for fast detection of a successful first burst while keeping the cost
     * of each read (a tree walk via [findFocusedEditableNode]) bounded.
     */
    private const val VERIFY_POLL_INTERVAL_MS = 50L

    /**
     * How long [awaitFocusedEditableText] waits for a field to take input focus before reporting
     * that there is nothing to type into. 2s covers the focus-and-IME-connection lag a Compose
     * field shows on a loaded farm emulator (the observed miss was a mere 30ms after the focusing
     * tap) with room to spare. It is only ever paid in full by a call that had no editable to type
     * into at all, which was already going to accomplish nothing.
     */
    private const val FOCUSED_EDITABLE_WAIT_TIMEOUT_MS = 2000L

    /**
     * Read spacing inside [awaitFocusedEditableTextSettled]. Wider than [VERIFY_POLL_INTERVAL_MS]
     * on purpose: the lagging readback this settle exists for updates on the order of hundreds of
     * milliseconds, so two reads 50ms apart would routinely agree on the SAME stale intermediate
     * value and judge it settled.
     */
    private const val DOUBLED_INPUT_SETTLE_INTERVAL_MS = 250L

    /**
     * Upper bound on [awaitFocusedEditableTextSettled]. Covers the ~1s readback lag observed on
     * busy farm emulators (the "BagelBagel" doubling) with headroom, while bounding the wait on a
     * field that never stops changing (e.g. an app-driven ticker). Only the duplication-repair
     * recovery path pays it.
     */
    private const val DOUBLED_INPUT_SETTLE_TIMEOUT_MS = 2000L

    /**
     * Upper bound on the editable's ancestor walk in [isInWebView]. Any real
     * WebView host sits a handful of levels above the focused input; this cap only guards against a
     * pathological or cyclic tree making the walk unbounded.
     */
    private const val MAX_WEBVIEW_ANCESTOR_WALK = 40

    /**
     * Searches the tree rooted at [node] for a focused, editable node.
     *
     * Non-matching child references are recycled to avoid resource leaks.
     * The matching node is returned un-recycled — the caller must recycle
     * it (or its root) when done.
     */
    private fun findFocusedEditableNode(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
      if (node.isEditable && node.isFocused) {
        // Re-fetch here, at the one place every caller gets its node, so none of them can read a
        // cached value by forgetting to. The cache behind a tree walk can stay un-invalidated
        // indefinitely on a Compose field (see [awaitNodeTextChangedFrom]), and the reads taken
        // from this node decide what gets written: a stale `existing` in [tryDispatchActionSetText]
        // both corrupts the value it sets AND makes the changed-check pass against a baseline that
        // was never current, reporting a write as landed when nothing was entered. Best-effort — a
        // node that has gone away answers false and keeps its last known values.
        node.refresh()
        return node
      }

      for (i in 0 until node.childCount) {
        val child = node.getChild(i) ?: continue
        val result = findFocusedEditableNode(child)
        if (result != null) return result
        // Recycle children that didn't contain the match
        child.recycle()
      }
      return null
    }

    /**
     * Whether [editable] lives inside a Chromium `WebView`.
     *
     * Detected by walking up [editable]'s ancestor chain for an `android.webkit.WebView` node —
     * Chromium reports the focused input itself as a plain `EditText`, so the WebView host only
     * appears above it. Bounded by [MAX_WEBVIEW_ANCESTOR_WALK] so a pathological tree can't make
     * this walk unbounded. Does not recycle [editable].
     *
     * [tryDispatchActionSetText] uses this so an unconfirmed WebView write never falls back to
     * keystroke synthesis (which can't clear a Chromium input and would double the entered text).
     */
    private fun isInWebView(editable: AccessibilityNodeInfo): Boolean {
      var ancestor: AccessibilityNodeInfo? = editable.parent
      var depth = 0
      while (ancestor != null && depth < MAX_WEBVIEW_ANCESTOR_WALK) {
        val isWebView = ancestor.className?.toString() == "android.webkit.WebView"
        val next = if (isWebView) null else ancestor.parent
        ancestor.recycle()
        if (isWebView) return true
        ancestor = next
        depth++
      }
      return false
    }

    /**
     * Empties the focused editable field, for `inputText`'s `clearFirst`. Returns whether the field
     * then reads back empty.
     *
     * `ACTION_SET_TEXT` with nothing comes first because it replaces the whole field without
     * needing to know what is in it — a password field in a WebView reads back `""` whatever it
     * holds, so a clear that counted characters would erase none there. A field that ignores the
     * set (masked fields that only take key events) is then emptied from its end one delete key per
     * character it reads back; a native password field reads back one mask character per real
     * one, so the count holds there too. A WebView password field that refuses the set fails:
     * its empty readback can't tell an emptied field from one still holding the old secret.
     */
    fun clearFocusedText(): Boolean = TrailblazeTracer.traceDetail(
      name = "clearFocusedText",
      cat = ACCESSIBILITY_TRACE_CAT,
    ) {
      if (Looper.myLooper() == Looper.getMainLooper()) {
        throw IllegalStateException("Cannot run from main thread")
      }
      // Dispatch even when the field reads empty: the WebView password field above does too.
      awaitFocusedEditableText() ?: run {
        Console.log(
          "clearFocusedText: no editable, focused node found in hierarchy " +
            "(waited ${FOCUSED_EDITABLE_WAIT_TIMEOUT_MS}ms for one to take focus)"
        )
        return@traceDetail false
      }
      val dispatch = dispatchClearOnFocusedEditable() ?: return@traceDetail false
      val readsEmpty =
        awaitFocusedEditableEmpty(if (dispatch.accepted) SET_TEXT_VERIFY_TIMEOUT_MS else 0L)
      when (planClearAfterSetText(dispatch.accepted, readsEmpty, dispatch.unreadable)) {
        ClearPlan.CLEARED -> return@traceDetail true
        ClearPlan.UNVERIFIABLE -> {
          Console.log(
            "clearFocusedText: the focused WebView password field refused ACTION_SET_TEXT, and " +
              "its value can't be read back, so there is no telling whether it still holds text."
          )
          return@traceDetail false
        }
        ClearPlan.DELETE_KEYS -> Unit
      }
      val remaining = readFocusedEditableText() ?: return@traceDetail false
      if (remaining.isEmpty()) return@traceDetail true
      Console.log(
        "clearFocusedText: ACTION_SET_TEXT left ${remaining.length} characters; deleting them " +
          "one key at a time."
      )
      InstrumentationUtil.withUiDevice {
        pressKeyCode(KeyEvent.KEYCODE_MOVE_END)
        repeat(remaining.length) { pressKeyCode(KeyEvent.KEYCODE_DEL) }
      }
      val cleared = awaitFocusedEditableEmpty(VERIFY_POLL_TIMEOUT_MS)
      if (!cleared) {
        Console.log("clearFocusedText: the field still holds text after deleting it key by key.")
      }
      cleared
    }

    /** What dispatching an empty `ACTION_SET_TEXT` to the focused editable found. */
    private class ClearDispatch(val accepted: Boolean, val unreadable: Boolean)

    /** Dispatches an empty `ACTION_SET_TEXT` on the focused editable; null when there is none. */
    private fun dispatchClearOnFocusedEditable(): ClearDispatch? {
      val root = getApplicationWindowRoot() ?: return null
      return try {
        val editableNode = findFocusedEditableNode(root) ?: return null
        try {
          ClearDispatch(
            accepted = dispatchSetTextValue(editableNode, ""),
            unreadable = editableNode.isPassword && isInWebView(editableNode),
          )
        } finally {
          editableNode.recycle()
        }
      } finally {
        root.recycle()
      }
    }

    /**
     * Polls the focused editable until it reads back empty (a hint-showing field counts as empty),
     * for up to [timeoutMs]. False when the time runs out or the focused editable goes away.
     */
    private fun awaitFocusedEditableEmpty(timeoutMs: Long): Boolean =
      TrailblazeTracer.traceDetail("awaitFocusedEditableEmpty", ACCESSIBILITY_TRACE_CAT) {
        val deadline = Clock.System.now().toEpochMilliseconds() + timeoutMs
        do {
          val current = readFocusedEditableText() ?: return@traceDetail false
          if (current.isEmpty()) return@traceDetail true
          Thread.sleep(VERIFY_POLL_INTERVAL_MS)
        } while (Clock.System.now().toEpochMilliseconds() < deadline)
        false
      }

    fun eraseText(charactersToErase: Int): Boolean {
      // Same window-routing fix as [inputText]: the EditText is in the app window, not the IME.
      val root = getApplicationWindowRoot() ?: return false
      return try {
        val editableNode =
          findFocusedEditableNode(root)
            ?: run {
              Console.log("No editable, focused node found in hierarchy")
              return false
            }

        try {
          with(editableNode) {
            val currentText = text?.toString() ?: return false
            if (!isEditable) return false
            if (!isFocused) {
              performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            }

            val newText = currentText.dropLast(charactersToErase.coerceAtMost(currentText.length))
            val args =
              Bundle().apply {
                putCharSequence(
                  AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                  newText,
                )
              }
            performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
          }
        } finally {
          editableNode.recycle()
        }
      } finally {
        root.recycle()
      }
    }
  }

  override fun onInterrupt() {}
}

/**
 * Resolves the existing content of a focused editable field for the additive `inputText` path,
 * treating a hint-showing field as empty.
 *
 * For an empty editable displaying its placeholder, `AccessibilityNodeInfo.getText()` returns the
 * hint string itself while `isShowingHintText()` is true. Callers that append onto this (the
 * `ACTION_SET_TEXT` fast path, the change-verify baseline) must not treat the placeholder as real
 * content, or they'd prepend it to the input (e.g. "Enter amount" + "1234"). When
 * [isShowingHintText] is true we return "" so the field reads as empty; otherwise the raw text
 * (null coalesced to ""). Side-effect-free so it is unit-testable without an
 * `AccessibilityNodeInfo` (see [ResolveExistingEditableTextTest]).
 */
internal fun resolveExistingEditableText(rawText: String?, isShowingHintText: Boolean): String =
  if (isShowingHintText) "" else rawText.orEmpty()

/** What `inputText` does after an accepted `ACTION_SET_TEXT` never read back as changed. */
internal enum class UnconfirmedSetTextPlan {
  /** Fall back to keystroke synthesis, which verifies on its own. */
  TYPE_KEYSTROKES,

  /**
   * Keep reading back for the WebView readback window, because Chromium's accessibility tree can
   * trail the page by seconds. Still unchanged at the end means not entered.
   */
  AWAIT_WEBVIEW_READBACK,

  /**
   * Report the input as entered: the field's value cannot be read, so there is nothing to wait for.
   * The unreadable value also means the dispatch could not append, so it REPLACED whatever the
   * field held; a populated field ends up holding only the new text.
   */
  ACCEPT_UNREADABLE,
}

/**
 * Decides what `inputText` does when the field accepted `ACTION_SET_TEXT` but its text never moved
 * off the pre-dispatch value. Side-effect-free so it is unit-testable without an
 * `AccessibilityNodeInfo` (see [PlanUnconfirmedSetTextTest]).
 *
 * - **Outside a WebView**, fall back to keystrokes: masked native fields silently reject
 *   `ACTION_SET_TEXT` and only take key events. A native password field reads back its masked
 *   characters, so it is verifiable and stays on this path.
 * - **Inside a WebView**, never type: keystroke synthesis cannot clear a Chromium input, so it could
 *   only add a second copy. A plain field keeps being read back, because Chromium can report a
 *   field's new value seconds after the page shows it; one that never changes was not entered.
 * - **A WebView password field** never exposes its value (it reads back empty whatever it holds),
 *   so "did not change" proves nothing. The dispatch was accepted, which is the most that can be
 *   known, and it counts as entered — the no-selector path always reported it that way.
 */
internal fun planUnconfirmedSetText(
  inWebView: Boolean,
  isPassword: Boolean,
): UnconfirmedSetTextPlan =
  when {
    !inWebView -> UnconfirmedSetTextPlan.TYPE_KEYSTROKES
    isPassword -> UnconfirmedSetTextPlan.ACCEPT_UNREADABLE
    else -> UnconfirmedSetTextPlan.AWAIT_WEBVIEW_READBACK
  }

/** What `clearFocusedText` does once its empty `ACTION_SET_TEXT` was dispatched or refused. */
internal enum class ClearPlan {
  /** The field is empty. */
  CLEARED,

  /** The field still reads as holding text: delete it one key at a time. */
  DELETE_KEYS,

  /** The set was refused and the field's value can't be read, so nothing proves it is empty. */
  UNVERIFIABLE,
}

/**
 * Decides what `clearFocusedText` does after dispatching `ACTION_SET_TEXT` with nothing. A field
 * reading empty proves it is empty, except a WebView password field ([unreadable]), which reads
 * back empty whatever it holds: there, only an [accepted] set proves the clear. Side-effect-free
 * so it is unit-testable without an `AccessibilityNodeInfo` (see [PlanClearAfterSetTextTest]).
 */
internal fun planClearAfterSetText(
  accepted: Boolean,
  readsEmpty: Boolean,
  unreadable: Boolean,
): ClearPlan =
  when {
    unreadable -> if (accepted) ClearPlan.CLEARED else ClearPlan.UNVERIFIABLE
    readsEmpty -> ClearPlan.CLEARED
    else -> ClearPlan.DELETE_KEYS
  }

/** What one poll of a dispatched node's text observed. */
internal enum class Readback {
  /** The text moved off its pre-dispatch value. */
  CHANGED,

  /** The text never moved within the poll's window. */
  UNCHANGED,

  /** The node stopped existing (the page navigated, the field re-rendered), so no read can succeed. */
  NODE_GONE,
}

/** What `tryDispatchActionSetText` could prove about its `ACTION_SET_TEXT` dispatch. */
internal sealed interface SetTextOutcome {
  /** No focused editable, or the node refused the action outright. Nothing was entered. */
  data object NotDispatched : SetTextOutcome

  /** The node read back as changed, so the write reached the field. */
  data object Landed : SetTextOutcome

  /**
   * Accepted, but the node's text never moved off its pre-dispatch value — silently rejected
   * (masked payment fields do this), the app is holding the write, or the value is unreadable.
   * [plan] is decided from the dispatched node.
   */
  data class Unconfirmed(val plan: UnconfirmedSetTextPlan) : SetTextOutcome
}

/**
 * How long `tryDispatchActionSetText` polls the refreshed dispatch node before deciding the
 * write is unconfirmed. Waiting does not resolve the stale-cache read described on
 * `awaitNodeTextChangedFrom` (the refresh does); what is left to wait for is the app applying
 * the write. Kept short because it sits in front of the keystroke fallback a masked field
 * needs. A WebView field keeps reading for [WEBVIEW_READBACK_TIMEOUT_MS].
 */
internal const val SET_TEXT_VERIFY_TIMEOUT_MS = 1000L

/**
 * How long, counted from the dispatch, an unconfirmed write to a WebView field (not a password
 * field) keeps being read back before it is reported as not entered.
 *
 * Chromium's accessibility tree trails the page: the renderer serializes it to the browser
 * asynchronously, so on a busy page (one that has just loaded) a refreshed node can report the
 * old value for seconds after the field already shows the new one. A refresh cannot help,
 * because the stale value is Chromium's own. On CI replays of a web sign-in page the readback
 * caught up at 4 to 4.6s, was still empty at 4.5s while the screenshot showed the text, and
 * once arrived about 7s after the write (the video showed the text at 1.4s). 15s is about
 * twice the worst seen. The poll returns as soon as the change appears, so only a write that
 * never lands pays the full window, and nothing cheaper is safe: a WebView field gets no
 * keystroke fallback.
 */
internal const val WEBVIEW_READBACK_TIMEOUT_MS = 15_000L

/**
 * Confirms an accepted `ACTION_SET_TEXT` by reading the dispatched node back through [awaitChange],
 * which polls for up to the given milliseconds. Side-effect-free so the two-stage wait is
 * unit-testable without an `AccessibilityNodeInfo` (see [ConfirmSetTextTest]).
 *
 * Every field gets [SET_TEXT_VERIFY_TIMEOUT_MS]. A plain WebView field still unchanged then keeps
 * reading until [WEBVIEW_READBACK_TIMEOUT_MS] from the dispatch, because Chromium reports a value
 * seconds after the page shows it ([planUnconfirmedSetText]). A node that is gone ends the wait at
 * once. [inWebView] is only consulted for an unconfirmed write, because it walks the ancestors.
 */
internal fun confirmSetText(
  inWebView: () -> Boolean,
  isPassword: Boolean,
  awaitChange: (timeoutMs: Long) -> Readback,
): SetTextOutcome {
  val first = awaitChange(SET_TEXT_VERIFY_TIMEOUT_MS)
  if (first == Readback.CHANGED) return SetTextOutcome.Landed
  val plan = planUnconfirmedSetText(inWebView = inWebView(), isPassword = isPassword)
  val caughtUp =
    plan == UnconfirmedSetTextPlan.AWAIT_WEBVIEW_READBACK &&
      first == Readback.UNCHANGED &&
      awaitChange(WEBVIEW_READBACK_TIMEOUT_MS - SET_TEXT_VERIFY_TIMEOUT_MS) == Readback.CHANGED
  return if (caughtUp) SetTextOutcome.Landed else SetTextOutcome.Unconfirmed(plan)
}

/**
 * Decides whether a post-`inputText` field reading [currentText] is the expected
 * `baselineText + text` followed by EXTRA re-entered copies of [text] — the end state left behind
 * when a late-landing dispatch (the `ACTION_SET_TEXT` fast path, or a retried keystroke burst) and
 * the keystroke synthesis both enter [text]. Returns the corrected value (`baselineText + text`)
 * when that is what the field holds, and null for anything else — already-correct content, masked
 * readback and app-side transformations all read as "not a duplication" and must not be rewritten.
 * Side-effect-free so it is unit-testable without an `AccessibilityNodeInfo` (see
 * [ResolveDoubledInputCorrectionTest]).
 *
 * **An extra copy need not be intact**, so each is matched as a SUBSEQUENCE of [text] (via
 * [extraIsReenteredCopiesOf]) rather than a whole copy: an email typed into a field already holding
 * one comes back with the `@` of each extra copy stripped by the app's own filter, which whole-copy
 * matching read as "no duplication" while a tripled address was stored. Characters the field
 * rejected may be missing; anything that isn't re-entered input may not be present.
 *
 * Bounded on both sides: `startsWith(expected)` keeps a reformatted field (`4242 4242 4242 4242`
 * from `4242424242424242`) away from the subsequence test, and the remainder must fit inside
 * [MAX_REENTERED_INPUT_COPIES] copies so app-appended content isn't explained away.
 */
internal fun resolveDoubledInputCorrection(
  baselineText: String,
  text: String,
  currentText: String,
): String? {
  if (text.isEmpty()) return null
  val expected = baselineText + text
  if (currentText.length <= expected.length || !currentText.startsWith(expected)) return null
  val extra = currentText.substring(expected.length)
  if (!extraIsReenteredCopiesOf(extra, text)) return null
  return expected
}

/**
 * Whether [extra] is explainable purely as re-entered copies of [text] — that is, whether it is a
 * subsequence of [text] repeated up to [MAX_REENTERED_INPUT_COPIES] times.
 *
 * Each dispatch that can pile onto the field re-enters the same input, so the concatenation of
 * those copies is what [extra] should be; matching as a subsequence rather than an exact string
 * tolerates the characters an app's input filter refused (see [resolveDoubledInputCorrection]).
 */
private fun extraIsReenteredCopiesOf(extra: String, text: String): Boolean {
  if (extra.isEmpty()) return false
  if (extra.length > text.length * MAX_REENTERED_INPUT_COPIES) return false
  val reentered = text.repeat(MAX_REENTERED_INPUT_COPIES)
  var searchFrom = 0
  for (char in extra) {
    val found = reentered.indexOf(char, searchFrom)
    if (found < 0) return false
    searchFrom = found + 1
  }
  return true
}

/**
 * How many EXTRA copies of the input [resolveDoubledInputCorrection] is willing to explain as
 * duplication, beyond the one copy that belongs there.
 *
 * Two, because only three dispatches can each enter the input once — the `ACTION_SET_TEXT` fast
 * path plus both keystroke attempts of `performInputTextWithVerifyAndRetry` — so at most two are
 * extra. This used to be three "with one to spare", which bought nothing: no path can produce a
 * fourth copy, and every copy of slack widens the tail of app-appended content the subsequence
 * match will absorb and overwrite.
 */
private const val MAX_REENTERED_INPUT_COPIES = 2

private const val FNV_PRIME = 1099511628211L

/**
 * Pure per-node mixing for the capture-time tree-stability gate (see the service's
 * `sampleTree` / `awaitTreeStable`). Folds one node's screen bounds + class + text length into
 * a rolling FNV-style hash. Bounds-sensitive: any change to a node's position or size changes the
 * result, so an animating tree yields a different signature frame-to-frame and a settled tree
 * yields a stable one. Side-effect-free so it is unit-testable without a device (see
 * [TreeSignatureTest]).
 */
internal fun mixNodeIntoSignature(
  accumulator: Long,
  left: Int,
  top: Int,
  right: Int,
  bottom: Int,
  className: CharSequence?,
  text: CharSequence?,
): Long {
  var hash = accumulator
  for (edge in intArrayOf(left, top, right, bottom)) {
    hash = (hash xor edge.toLong()) * FNV_PRIME
  }
  hash = (hash xor (className?.toString()?.hashCode()?.toLong() ?: 0L)) * FNV_PRIME
  hash = (hash xor (text?.length?.toLong() ?: 0L)) * FNV_PRIME
  return hash
}


/**
 * Verdict of [TrailblazeAccessibilityService.lookupImeWindow].
 *
 * `internal`: this is plumbing for the pre-tap occlusion check in [AccessibilityDeviceManager], not
 * part of the driver's published surface. [TrailblazeAccessibilityService.imeWindowBoundsInScreen]
 * stays public for callers that only need the bounds.
 */
internal sealed interface ImeWindowLookup {
  /** An IME window is up, with these screen bounds. */
  data class Found(val bounds: android.graphics.Rect) : ImeWindowLookup

  /** Windows enumerated fine and none of them is an IME window. */
  object Absent : ImeWindowLookup

  /** An IME window is enumerated but has empty bounds, so it draws nothing. */
  object Undrawn : ImeWindowLookup

  /** Windows could not be enumerated; consult another signal. */
  object Unavailable : ImeWindowLookup
}

/** What [TrailblazeAccessibilityService.hideKeyboard] did. */
enum class HideKeyboardOutcome {
  /** No keyboard was on screen, so nothing was sent. */
  NOTHING_TO_DISMISS,

  /** A dismissal was sent: `SHOW_MODE_HIDDEN`, or `GLOBAL_ACTION_BACK` when that was rejected. */
  DISMISSAL_SENT,

  /** The accessibility service rejected `GLOBAL_ACTION_BACK`. */
  REJECTED,
}

/**
 * Whether [lookup] shows a keyboard on screen, for [imeNeedsDismissal]: `null` only when windows
 * could not be enumerated. An [ImeWindowLookup.Undrawn] window counts as no keyboard — it draws
 * nothing, so nothing would consume a BACK. If it is a keyboard caught mid-layout instead, skipping
 * the BACK leaves it up, which the pre-tap occlusion check handles; a BACK the app receives instead
 * closes the screen.
 */
internal fun imeWindowOnScreen(lookup: ImeWindowLookup): Boolean? = when (lookup) {
  is ImeWindowLookup.Found -> true
  ImeWindowLookup.Absent, ImeWindowLookup.Undrawn -> false
  ImeWindowLookup.Unavailable -> null
}

/**
 * Whether `hideKeyboard` has a keyboard to dismiss, given [imeWindowOnScreen] — `true` for an IME
 * window with bounds, `false` when no enumerated IME window draws anything, `null` when windows
 * could not be enumerated.
 *
 * `dumpsys input_method` is consulted only in the `null` case. Its `mInputShown=true` means the
 * framework considers an input method shown, not that anything is drawn: on an emulator image
 * with a hardware keyboard the IME reports shown with no input view, so no window appears and
 * nothing would consume a BACK. Trusting dumpsys over an enumeration that came back without an
 * IME window sent that BACK to the app, which closed the screen the text had just been typed into.
 * This is the same rule the pre-tap occlusion check applies to [ImeWindowLookup.Absent].
 */
internal fun imeNeedsDismissal(imeWindowOnScreen: Boolean?, imeShownViaDumpsys: () -> Boolean): Boolean =
  imeWindowOnScreen ?: imeShownViaDumpsys()
