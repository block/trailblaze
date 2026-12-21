package xyz.block.trailblaze.host.axe

import xyz.block.trailblaze.api.DriverNodeDetail
import xyz.block.trailblaze.api.ScreenState
import xyz.block.trailblaze.api.TrailblazeNode
import xyz.block.trailblaze.api.TrailblazeNodeSelector
import xyz.block.trailblaze.api.TrailblazeNodeSelectorResolver
import xyz.block.trailblaze.host.ios.IosDeviceManager
import xyz.block.trailblaze.device.DeviceScreenChanges
import xyz.block.trailblaze.devices.TrailblazeDeviceId
import xyz.block.trailblaze.devices.TrailblazeDevicePlatform
import xyz.block.trailblaze.host.ios.IosDeviceManager.ExecutionResult
import xyz.block.trailblaze.host.ios.IosDriverAction
import xyz.block.trailblaze.host.ios.IosPasteFromOtherApps
import xyz.block.trailblaze.host.ios.IosSimulatorPermissions
import xyz.block.trailblaze.host.ios.SimctlCli
import xyz.block.trailblaze.host.screenstate.AxeScreenState
import xyz.block.trailblaze.host.screenstate.captureAxeScreenshot
import xyz.block.trailblaze.capture.video.IosLitScreenRegistry
import xyz.block.trailblaze.util.Console
import xyz.block.trailblaze.util.SimctlCommand

/**
 * Manages iOS Simulator interaction through the AXe CLI — the reference [IosDeviceManager].
 *
 * iOS-Simulator equivalent of [xyz.block.trailblaze.android.accessibility.AccessibilityDeviceManager]
 * — takes [IosDriverAction] objects and dispatches them via [AxeCli] shell-outs (plus [SimctlCli]
 * for app lifecycle). Handles selector resolution against the cached [AxeScreenState] tree.
 *
 * AXe only dispatches input; it never waits for the app to respond. So after every action that can
 * change the screen, nothing reads or touches the screen until it has settled (see [awaitSettled]).
 * The action itself returns as soon as its input is sent; the next read or action pays the settle,
 * and the capture that proved it is the one it sees: the screen the action led to, never one
 * mid-transition.
 */
class AxeDeviceManager(
  private val udid: String,
  /** The screen size at connect: what to assume until a capture reports the screen's own (see [screen]). */
  private val deviceWidth: Int,
  private val deviceHeight: Int,
  // Per-session template context surfaced to every internal resolve() call so selectors
  // carrying `{{target.appId}}` placeholders expand correctly. Null when the bridge wasn't
  // constructed with a target (target-agnostic ad-hoc paths); selectors authored without
  // templates work either way.
  private val templateContext: xyz.block.trailblaze.api.TargetTemplateContext? = null,
  /**
   * Each app's springboard notification-alert answer, armed by a [IosDriverAction.LaunchApp]'s or
   * [IosDriverAction.SetPermissions]' permissions plan. AXe-path equivalent of Maestro's XCUITest
   * runner remembering `setPermissions` and tapping the alert during hierarchy capture —
   * notifications have no TCC pre-grant (`simctl privacy` doesn't cover them), so runtime
   * dismissal is how Maestro itself keeps them dialog-free. One per simulator; see
   * [NotificationAlertAnswers.forSimulator].
   */
  private val notificationAlertAnswers: NotificationAlertAnswers = NotificationAlertAnswers(),
  /**
   * The settle the last action on this simulator left, and the screen the last settle found. One per
   * simulator ([ScreenSettle.forSimulator]), so the next tool call's manager pays a settle this one
   * left.
   */
  private val screenSettle: ScreenSettle = ScreenSettle(),
  /**
   * The screen size the latest capture on this simulator saw. One per simulator
   * ([AxeScreen.forSimulator]): the screen can change size mid-session, and a new manager per tool
   * call must not start from the size at connect.
   */
  private val screen: AxeScreen = AxeScreen(),
  /** [xyz.block.trailblaze.device.DeviceScreenChanges.epoch] of this simulator; moves when a tool changed its screen. */
  private val screenEpoch: () -> Long = { AxeScreen.epochOf(udid) },
  /** The lit screen's size on a multi-screen simulator, the way up it is now; null on one screen. */
  private val litScreenSize: () -> AxeScreen.Size? = { LitScreenSize.default.of(udid) },
  /** Where the lit screen's hinge is, which moves a boxed app in tabletop landscape ([AxeScreen.boxOrigin]). */
  private val hinge: () -> FoldState? = { LitScreenSize.default.screen(udid)?.hinge },
  /** The iPhone Duo's cover screen size, read only to tell a full-screen app from one drawn in a box. */
  private val coverSize: () -> AxeScreen.Size? = { AxeCli.coverSizeOf(udid) },
  // Injectable for tests only — production always shells out to the AXe CLI.
  private val describeUi: () -> AxeCli.Result = { AxeCli.describeUi(udid) },
  private val tapNotificationAlert: (x: Int, y: Int) -> AxeCli.Result = { x, y -> AxeCli.tapXy(udid, x, y) },
  private val appDisplayName: (bundleId: String) -> String? = { SimctlCli.appDisplayName(udid, it) },
  private val allowPasteFromOtherApps: (bundleId: String) -> SimctlCommand.Result =
    { IosPasteFromOtherApps().allow(udid, it) },
  private val captureScreenshot: () -> ByteArray? = { captureAxeScreenshot(udid) },
  // Injectable for tests only — production always shells out to the AXe CLI.
  private val tapXy: (x: Int, y: Int) -> AxeCli.Result = { x, y -> AxeCli.tapXy(udid, x, y) },
  private val multiTapXy: (x: Int, y: Int, count: Int) -> AxeCli.Result =
    { x, y, count -> AxeCli.multiTapXy(udid, x, y, count) },
  private val swipe: (startX: Int, startY: Int, endX: Int, endY: Int, durationMs: Long) -> AxeCli.Result =
    { startX, startY, endX, endY, durationMs -> AxeCli.swipe(udid, startX, startY, endX, endY, durationMs) },
  // Injectable for tests only — production always shells out to simctl.
  private val openUrl: (url: String) -> SimctlCommand.Result = { SimctlCli.openUrl(udid, it) },
  // Injectable for tests only — production always shells out to the AXe CLI.
  /** Whether the lit screen is landscape now, from `axe displays`; null when AXe cannot say. */
  private val litScreenIsLandscape: () -> Boolean? =
    { AxeCli.litScreen(udid, ROTATE_READ_TIMEOUT_SECONDS)?.let { it.widthPt > it.heightPt } },
  private val nextTurn: () -> QuarterTurns.Direction = { AxeCli.nextTurn(udid) },
  private val rotateScreen: (QuarterTurns.Direction) -> AxeCli.Result = { AxeCli.rotate(udid, it) },
  /** Told once the device has turned, with when the turn began, so the video starts a piece the new way up. */
  private val screenTurned: (startedAtMs: Long) -> Unit = { IosLitScreenRegistry.turned(udid, it) },
  /** Tells [DeviceScreenChanges] this simulator's screen changed, so cached sizes are dropped. */
  private val signalScreenChange: () -> Unit =
    { DeviceScreenChanges.signal(TrailblazeDeviceId(udid, TrailblazeDevicePlatform.IOS)) },
  private val pause: (millis: Long) -> Unit = Thread::sleep,
  /** The lit screen's angle (0, 90, 180 or 270) from `axe displays --verbose`; null when AXe cannot say. */
  private val litScreenAngle: () -> Int? = { AxeCli.litScreenAngle(udid) },
) : IosDeviceManager {

  companion object {
    /**
     * Env knob selecting how `clearState` is satisfied. Default (unset / any other value) is
     * the byte-identical existing behavior: [SimctlCli.clearAppState]'s uninstall + bundle
     * copy + reinstall. `container` routes to [SimctlCli.clearAppDataContainer] — an in-place
     * delete of the data container's children (the host path's `mobile_clearAppData` wipe),
     * measured ~9s cheaper per clear on a 1.3GB app bundle. Read on every clear (not cached
     * at JVM start), so it can be flipped between runs.
     */
    private const val CLEAR_STATE_MODE_ENV = "TRAILBLAZE_IOS_CLEAR_STATE_MODE"

    /** Pure gate for [CLEAR_STATE_MODE_ENV] — `container` (case-insensitive, trimmed) opts in. */
    internal fun useContainerClearState(raw: String?): Boolean =
      raw?.trim()?.equals("container", ignoreCase = true) == true

    /** Reads of `axe displays` a rotation waits for the screen to report its new shape. */
    private const val ROTATE_READ_TIMEOUT_SECONDS = 5L


    /** Polling interval for element-resolution loops. Balances responsiveness with CPU usage. */
    private const val POLL_INTERVAL_MS = 150L

    /**
     * How long [awaitSettled] re-reads for the screen to stop changing, and how long
     * a selector tap waits, once its target is found, for the same (see [executeTapOnElement]). A
     * screen that animates forever, like a ticking timer, is acted on anyway once this runs out.
     */
    private const val SETTLE_TIMEOUT_MS = 2_000L

    /** How recent a settle must be for a selector tap to trust it in place of its own second read. */
    internal const val SETTLED_FRESH_MS = 1_000L

    /**
     * Cap on the post-launch/open-link readiness poll (see [awaitTreeReady]) — past this
     * we proceed regardless rather than block indefinitely on an app that's slow to render.
     * Soft by one in-flight probe: a stalled describe-ui holds the loop until AxeCli's own
     * subprocess timeout fires (bounded, never a hang) — the same overshoot shape as every
     * selector poll in this class, and the stall would be paid by the next capture anyway.
     */
    private const val READINESS_POLL_TIMEOUT_MS = 5_000L

    /**
     * Minimum count of content-bearing nodes (a label, value, or title) below which a captured
     * tree reads as a placeholder/loading screen rather than the app's real UI. Structure alone
     * doesn't count: a mid-render tree of blank containers is exactly the state the readiness
     * gate exists to wait out.
     */
    private const val READINESS_MIN_CONTENT_NODE_COUNT = 3

    /**
     * Whether [action] can change what is on screen, so the next read or action waits for the
     * screen to settle after it (see [execute]). Exhaustive on purpose: a new action must decide. Reads (asserts, screenshots) and
     * actions that only change simulator settings return as soon as they are done.
     */
    internal fun changesScreen(action: IosDriverAction): Boolean = when (action) {
      is IosDriverAction.AssertVisible,
      is IosDriverAction.AssertNotVisible,
      IosDriverAction.TakeScreenshot,
      is IosDriverAction.SetPermissions,
      is IosDriverAction.AnswerNotificationsAlert,
      IosDriverAction.ClearKeychain,
      -> false
      is IosDriverAction.Tap,
      is IosDriverAction.TapRelative,
      is IosDriverAction.TapOnElement,
      is IosDriverAction.LongPress,
      is IosDriverAction.Swipe,
      is IosDriverAction.SwipeDirection,
      is IosDriverAction.SwipeRelative,
      IosDriverAction.ScrollUp,
      IosDriverAction.ScrollDown,
      IosDriverAction.ScrollLeft,
      IosDriverAction.ScrollRight,
      is IosDriverAction.InputText,
      is IosDriverAction.EraseText,
      IosDriverAction.ClearText,
      IosDriverAction.PressHome,
      IosDriverAction.PressLock,
      IosDriverAction.PressSiri,
      is IosDriverAction.PressKey,
      is IosDriverAction.LaunchApp,
      is IosDriverAction.StopApp,
      is IosDriverAction.ClearState,
      is IosDriverAction.OpenLink,
      is IosDriverAction.WaitForSettle,
      is IosDriverAction.SetOrientation,
      -> true
    }

    /** AX roles of the fields a key press types into. */
    private val TEXT_INPUT_ROLES = setOf("AXTextField", "AXSecureTextField", "AXTextArea", "AXSearchField")

    /**
     * The first text input whose value differs between [before] and [after] a delete key, as its
     * two values, or null when none moved. An empty field reports its placeholder and a delete
     * leaves it be, so a moved value is text the clear left behind. Pure so it is unit-testable
     * without stubbing `AxeCli`.
     */
    internal fun textInputsChangedByDelete(before: TrailblazeNode, after: TrailblazeNode): Pair<String?, String?>? {
      fun values(tree: TrailblazeNode) = tree.aggregate()
        .mapNotNull { it.driverDetail as? DriverNodeDetail.IosAxe }
        .filter { it.role in TEXT_INPUT_ROLES }
        .map { it.value }
      val beforeValues = values(before)
      val afterValues = values(after)
      // A field appearing or going away is not a delete's doing; nothing to compare.
      if (beforeValues.size != afterValues.size) return null
      return beforeValues.zip(afterValues).firstOrNull { (b, a) -> b != a }
    }

    /**
     * Pure coord math for a directional swipe — extracted so it's unit-testable without
     * needing to stub `AxeCli`. Returns `[startX, startY, endX, endY]` for a swipe that
     * spans 80% of the relevant dimension, anchored at the center of the other axis.
     */
    internal fun computeDirectionalSwipeCoords(
      direction: IosDriverAction.Direction,
      width: Int,
      height: Int,
    ): IntArray {
      val cx = width / 2
      val cy = height / 2
      return when (direction) {
        IosDriverAction.Direction.UP -> intArrayOf(cx, cy, cx, (height * 0.1).toInt())
        IosDriverAction.Direction.DOWN -> intArrayOf(cx, cy, cx, (height * 0.9).toInt())
        IosDriverAction.Direction.LEFT -> intArrayOf((width * 0.9).toInt(), cy, (width * 0.1).toInt(), cy)
        IosDriverAction.Direction.RIGHT -> intArrayOf((width * 0.1).toInt(), cy, (width * 0.9).toInt(), cy)
      }
    }

    /** [computeDirectionalSwipeCoords] within [app], the app's box on the screen, or the whole [screen]. */
    internal fun computeDirectionalSwipeCoords(
      direction: IosDriverAction.Direction,
      screen: AxeScreen.Size,
      app: TrailblazeNode.Bounds?,
    ): IntArray {
      if (app == null) return computeDirectionalSwipeCoords(direction, screen.width, screen.height)
      val (sx, sy, ex, ey) = computeDirectionalSwipeCoords(direction, app.width, app.height)
      return intArrayOf(sx + app.left, sy + app.top, ex + app.left, ey + app.top)
    }

    /**
     * Pure percent → pixel conversion for relative taps/swipes, clamped to the device bounds —
     * extracted so it's unit-testable without stubbing `AxeCli`. Without the clamp, out-of-range
     * percents (negative, >= 100) produce off-screen coordinates (e.g. `deviceWidth` instead of
     * `deviceWidth - 1`) that `axe` can reject or dispatch unpredictably.
     */
    internal fun pixelFromPercent(percent: Double, dimension: Int): Int =
      (dimension * percent / 100.0).toInt().coerceIn(0, dimension - 1)

    /**
     * Pure readiness check over a captured tree — extracted so it's unit-testable with plain
     * [TrailblazeNode] fixtures rather than stubbing `AxeCli`. A null tree (capture failed) is
     * never ready; otherwise the tree is ready once it carries at least [minContentNodes]
     * content-bearing nodes. A structurally populated tree whose nodes are all blank containers
     * is still mid-render and stays not-ready.
     */
    internal fun isTreeReady(root: TrailblazeNode?, minContentNodes: Int = READINESS_MIN_CONTENT_NODE_COUNT): Boolean {
      if (root == null) return false
      return countContentfulNodes(root) >= minContentNodes
    }

    /**
     * A node counts as content once AXe reports a non-blank text-bearing field
     * (label/value/title). Blank strings are the mid-render empty-container state the
     * readiness gate exists to wait out, so they must not count.
     */
    private fun isContentful(node: TrailblazeNode): Boolean {
      val detail = node.driverDetail as? DriverNodeDetail.IosAxe ?: return false
      return !detail.label.isNullOrBlank() || !detail.value.isNullOrBlank() || !detail.title.isNullOrBlank()
    }

    private fun countContentfulNodes(node: TrailblazeNode): Int =
      (if (isContentful(node)) 1 else 0) + node.children.sumOf(::countContentfulNodes)

    /**
     * Content signature of a captured tree — the per-node (type, label, value, title, bounds)
     * identity in pre-order, deliberately ignoring capture-assigned [TrailblazeNode.nodeId]s
     * so two captures of the same screen compare equal. Used by [isTreeReadyAfterAction] to
     * tell "the screen changed since the action" apart from "the pre-action screen is still up".
     */
    internal fun treeContentSignature(root: TrailblazeNode): List<String> =
      root.aggregate().map { node ->
        val d = node.driverDetail as? DriverNodeDetail.IosAxe
        "${d?.type}|${d?.label}|${d?.value}|${d?.title}|${node.bounds}"
      }

    /** Whether two captures show the same screen: equal [treeContentSignature]s. */
    internal fun sameScreen(a: TrailblazeNode, b: TrailblazeNode): Boolean =
      treeContentSignature(a) == treeContentSignature(b)

    /**
     * Readiness decision for the post-launch/open-link gate, extracted pure for unit testing.
     * A tree is ready-after-action once it [isTreeReady] AND — when a pre-action
     * [baselineSignature] is available — its content differs from that baseline. Without the
     * baseline check, the previous screen's tree is already "ready" the moment the poll starts,
     * so the gate returns immediately and the first selector resolves against a stale screen.
     * A null baseline (pre-action capture failed) falls back to the content-only check.
     */
    internal fun isTreeReadyAfterAction(
      root: TrailblazeNode?,
      baselineSignature: List<String>?,
      minContentNodes: Int = READINESS_MIN_CONTENT_NODE_COUNT,
    ): Boolean {
      if (!isTreeReady(root, minContentNodes)) return false
      if (baselineSignature == null) return true
      return treeContentSignature(root!!) != baselineSignature
    }

    /**
     * Failure-message fragment for a selector that matched the accessibility tree but not the
     * viewport-clamped tree. Distinguishing "in tree" from "on screen" matters
     * because describe-ui spans the whole scroll content: without the distinction, the
     * off-screen case reads as a flaky selector instead of a missing scroll step.
     */
    internal fun offViewportDescription(
      bounds: TrailblazeNode.Bounds?,
      viewportWidth: Int,
      viewportHeight: Int,
    ): String = "is in the accessibility tree but outside the viewport " +
      "(bounds=$bounds, viewport=${viewportWidth}x$viewportHeight). " +
      "It is not visible on screen; scroll it into view first."
  }

  // --- Screen state ---

  override fun getScreenState(): ScreenState = answeringScreenState(::readTree)

  override fun sharedScreenState(): ScreenState = answeringScreenState(::sharedTree)

  /**
   * An action that changes an app's notifications answer is logged against the screen as it
   * stands: answering the alert here would use the answer the action is about to replace, so a
   * `deny` could tap Allow.
   */
  override fun sharedScreenStateBefore(action: IosDriverAction): ScreenState = when {
    changesNotificationAnswer(action) -> axeScreenState(::nonAnsweringSharedTree)
    // The wait is the settle, under its own timeout, and starts from this read (see [waitForSettle]).
    action is IosDriverAction.WaitForSettle -> answeringScreenState(::unsettledSharedTree)
    else -> sharedScreenState()
  }

  /** [sharedTree] that leaves an owed settle to the caller: the screen as it stands, moving or not. */
  private fun unsettledSharedTree(): TrailblazeNode? =
    keptTree() ?: readTree(settleFirst = false)

  /** [sharedTree] whose owed settle, if any, leaves an alert up rather than answering it. */
  private fun nonAnsweringSharedTree(): TrailblazeNode? =
    keptTree() ?: readTree(answerAlerts = false)

  private fun changesNotificationAnswer(action: IosDriverAction): Boolean =
    action is IosDriverAction.SetPermissions ||
      action is IosDriverAction.AnswerNotificationsAlert ||
      action is IosDriverAction.LaunchApp ||
      action is IosDriverAction.ClearState

  /**
   * [read], with an armed notification alert answered first (see [maybeDismissNotificationAlert]):
   * Maestro's runner does this on every hierarchy capture, so a plain screen read, like `openApp`'s
   * readiness poll, sees the app behind the alert rather than the alert. After a tap the screen
   * is read again, so the caller never gets a hierarchy that no longer exists.
   */
  private fun answeringAlert(read: () -> TrailblazeNode?): TrailblazeNode? {
    val tree = read() ?: return null
    if (!maybeDismissNotificationAlert(tree)) return tree
    forgetKeptTree()
    return readTree()
  }

  /** A screenshot taken while a settle is owed could show the screen mid-change: read first. */
  private fun axeScreenState(readTree: () -> TrailblazeNode?) = AxeScreenState(
    udid = udid,
    fallbackWidth = latestSize().width,
    fallbackHeight = latestSize().height,
    readTree = readTree,
    readTreeBeforeScreenshot = { screenSettle.isOwed },
    captureScreenshot = captureScreenshot,
    litScreenSize = litScreenSize,
  )

  /** Like [axeScreenState], for a [read] that answers alerts: its screenshot follows the read. */
  private fun answeringScreenState(read: () -> TrailblazeNode?) = AxeScreenState(
    udid = udid,
    fallbackWidth = latestSize().width,
    fallbackHeight = latestSize().height,
    readTree = { answeringAlert(read) },
    readTreeBeforeScreenshot = { screenSettle.isOwed || !notificationAlertAnswers.isEmpty() },
    captureScreenshot = captureScreenshot,
    litScreenSize = litScreenSize,
  )

  // --- Shared reads (see [IosDeviceManager.shareScreenReads]) ---
  //
  // Every `describe-ui` is a fresh process walking the whole tree, and one tool call used to pay
  // for several of them against a screen nothing had touched: the tool's own read, the pre-action
  // log capture, and the selector poll's first try. Inside a span, those shared reads return the
  // latest capture unless an action that can change the screen ran since. A plain
  // [getScreenState] always reads fresh, and its capture becomes the latest one.

  private val sharedReadLock = Any()
  private var sharedReadDepth = 0
  private var kept: TrailblazeNode? = null

  /** The [screenEpoch] [kept] was read in. */
  private var keptEpoch = 0L

  /**
   * The capture [awaitTreeReady] found the launched or linked-to screen in, taken after the action,
   * so [awaitSettled] can start from it instead of reading twice more. Cleared by every [execute].
   */
  @Volatile private var readyCapture: TrailblazeNode? = null

  /**
   * Pays the settle the last action on this simulator left, if any, and returns the capture it
   * settled on (null when nothing was owed, or the screen kept changing). Every read and every action
   * goes through here first, so nothing ever sees the screen mid-change. [answerAlerts] false leaves
   * an armed notification alert up, for an action about to change its answer.
   */
  private fun settleOwed(answerAlerts: Boolean = true): TrailblazeNode? {
    if (!screenSettle.isOwed) return null
    return screenSettle.settling { owed ->
      owed?.let {
        awaitSettled(
          it.label,
          firstCapture = it.lastCapture,
          answerAlerts = answerAlerts,
          before = it.before,
        )
      }
    }
  }

  override fun shareScreenReads(): AutoCloseable {
    synchronized(sharedReadLock) { sharedReadDepth++ }
    var closed = false
    return AutoCloseable {
      synchronized(sharedReadLock) {
        if (closed) return@AutoCloseable
        closed = true
        if (--sharedReadDepth == 0) kept = null
      }
    }
  }

  /** The kept capture when one is valid, otherwise a fresh read (kept when a span is open). */
  private fun sharedTree(): TrailblazeNode? = keptTree() ?: readTree()

  /** The kept capture, unless a tool has changed the screen since it was read: then it shows another one. */
  private fun keptTree(): TrailblazeNode? = synchronized(sharedReadLock) {
    if (keptEpoch != screenEpoch()) kept = null
    kept
  }

  /**
   * One `describe-ui`, remembered as the latest capture while a span is open. With a settle owed,
   * the settle's last read is the read: the screen has to stop moving before anyone sees it, unless
   * [settleFirst] is false.
   */
  private fun readTree(answerAlerts: Boolean = true, settleFirst: Boolean = true): TrailblazeNode? {
    // Taken before the read: a screen change signalled during it leaves this capture counted as older.
    val epoch = screenEpoch()
    screenSettle.syncTo(epoch)
    if (settleFirst && screenSettle.isOwed) settleOwed(answerAlerts)?.let { return it }
    // In screen space, where `axe tap` lands: an app drawn in a box reads as if the box were at 0,0.
    val tree = AxeScreenState.parseDescribeUi(describeUi(), "AxeDeviceManager")
      ?.let { AxeScreen.onScreen(it, litScreenSize(), hinge(), coverSize) }
    tree?.let {
      screenSettle.seen(treeContentSignature(it))
      AxeScreen.sizeOf(it, litScreenSize())?.let { size -> screen.observe(size, epoch, AxeScreen.appFrame(it)) }
    }
    synchronized(sharedReadLock) {
      if (sharedReadDepth > 0) {
        kept = tree
        keptEpoch = epoch
      }
    }
    return tree
  }

  /**
   * The screen size for a percent tap or swipe: the latest capture's, read afresh when a tool has
   * changed the screen since (a rotation or a fold leaves the size seen before it wrong).
   */
  private fun screenSize(): AxeScreen.Size {
    screen.sizeSince(screenEpoch())?.let { return it }
    readTree(settleFirst = false)
    return latestSize()
  }

  /** The size the latest capture saw, or the one at connect before any capture. */
  private fun latestSize(): AxeScreen.Size = screen.latest() ?: AxeScreen.Size(deviceWidth, deviceHeight)

  /** The viewport [tree] was captured in: its own app frame, else the latest capture's. */
  private fun viewportOf(tree: TrailblazeNode?): AxeScreen.Size =
    tree?.let { AxeScreen.sizeOf(it, litScreenSize()) } ?: latestSize()

  /** Drops the kept capture — called around anything that can change the screen. */
  private fun forgetKeptTree() {
    synchronized(sharedReadLock) { kept = null }
  }

  /** Counts [captureTree]'s alert dismissals, so a poll can tell a changed screen from a failed read. */
  private var alertDismissals = 0

  /**
   * Fresh tree capture without waiting — used for selector resolution loops.
   *
   * Null means "no usable tree this iteration — capture again", covering three cases:
   * describe-ui failed, its JSON was unparseable, or the captured hierarchy was invalidated
   * by a notification-alert auto-dismiss tap (see [maybeDismissNotificationAlert]) taken
   * during this capture. Callers must treat null as a retry signal, never a terminal error —
   * every existing caller is a poll loop that re-captures on the next iteration.
   *
   * [shared] lets a poll's first try reuse the span's kept capture; every later try must pass
   * false, since re-reading the same tree cannot observe the screen changing.
   * [answerAlerts] false leaves an armed notification alert up: it reads as a screen like any other.
   */
  fun captureTree(shared: Boolean = false, answerAlerts: Boolean = true): TrailblazeNode? {
    val tree = if (shared) sharedTree() else readTree()
    if (tree != null && answerAlerts && maybeDismissNotificationAlert(tree)) {
      alertDismissals++
      // The dismiss tap just changed the UI, so this capture is stale — it still shows the
      // alert. Returning it would let the caller resolve selectors against a hierarchy that no
      // longer exists; return null so the poll loop that drove this capture re-captures.
      forgetKeptTree()
      return null
    }
    return tree
  }

  /**
   * Auto-taps the springboard notification-permission alert when the armed intent says so —
   * Maestro parity: its XCUITest runner does exactly this during every hierarchy capture
   * (`SystemPermissionHelper`). Best-effort like the runner: the poll loop that triggered this
   * capture re-captures next iteration and self-corrects either way. Returns true when a
   * dismiss tap landed (i.e. [tree] no longer reflects the screen); false when nothing was
   * tapped or the tap failed (the alert is still up, so [tree] is still accurate).
   *
   * Reads inside the dismissal never wait for an owed settle: a settle being paid can itself reach
   * this dismissal, so waiting for it here, holding the dismissal, would deadlock the two.
   */
  private fun maybeDismissNotificationAlert(tree: TrailblazeNode): Boolean {
    if (notificationAlertAnswers.isEmpty() || alertTap(tree) == null) return false
    return notificationAlertAnswers.dismissing {
      // Another manager may have answered it since [tree] was read: re-read, and treat a gone
      // alert as a changed screen too, since [tree] still shows it.
      val current = readTree(settleFirst = false) ?: return@dismissing true
      val (value, tap) = alertTap(current) ?: return@dismissing true
      tapAlert(value, tap)
    }
  }

  /** The answer and button centre for the armed alert [tree] shows, or null. */
  private fun alertTap(tree: TrailblazeNode): Pair<String, Pair<Int, Int>>? {
    val value = notificationAlertAnswers.answerFor(IosSimulatorPermissions.notificationAlertAppName(tree)) ?: return null
    val tap = IosSimulatorPermissions.findNotificationAlertTap(tree, value) ?: return null
    return value to tap
  }

  private fun tapAlert(value: String, tap: Pair<Int, Int>): Boolean {
    val (x, y) = tap
    Console.log("[AxeDeviceManager] notification permission alert detected — auto-tapping '$value' at ($x, $y)")
    val result = tapNotificationAlert(x, y)
    return if (result.success) {
      awaitAlertGone()
      true
    } else {
      Console.log("[AxeDeviceManager] notification alert auto-tap failed: ${result.stderr.trim()}")
      false
    }
  }

  /**
   * Re-reads until the answered alert has left the tree, so the next capture can't see it fading out
   * and tap it again. Capped at [SETTLE_TIMEOUT_MS]: an alert still up past that is left to the next
   * capture, which answers it again as Maestro's runner would.
   */
  private fun awaitAlertGone() {
    val startTime = System.currentTimeMillis()
    while (System.currentTimeMillis() - startTime < SETTLE_TIMEOUT_MS) {
      val tree = readTree(settleFirst = false)
      if (tree == null) {
        Thread.sleep(POLL_INTERVAL_MS) // a failed read: don't spin on a broken describe-ui
        continue
      }
      if (alertTap(tree) == null) return
    }
    Console.log("[AxeDeviceManager] notification alert still on screen ${SETTLE_TIMEOUT_MS}ms after its answer was tapped")
  }

  /**
   * Re-reads the screen back to back until two captures in a row agree (see [sameScreen]), and
   * returns the second: the screen the last action led to. No sleep between reads: each `describe-ui`
   * takes long enough that two equal captures span a real interval, and a sleep would only add
   * latency to every action.
   *
   * Inside a [shareScreenReads] span the returned capture stays kept, so the rest of the call (the
   * action's own first selector poll) reads nothing more; its signature is
   * remembered ([ScreenSettle.settledOn]) either way. Returns null, logging it, when [timeoutMs] runs
   * out first: the screen is still changing, so nothing is kept and the next read is fresh.
   * [firstCapture], a read already taken after the action, counts as the first of the two, however
   * long ago it was taken. A capture showing [before], the screen from before the action, counts
   * toward neither: AXe returns as soon as the input is sent, and reads taken before the app reacts
   * would agree on the old screen, however fast they come. An action that changes nothing so shows
   * [before] until [timeoutMs], and settles on it then.
   *
   * A capture that answered a notification alert reads as null and restarts the comparison, since
   * the tap changed the screen under it. A failed read restarts it too, after [POLL_INTERVAL_MS] so
   * a broken `describe-ui` isn't respawned in a tight loop.
   */
  private fun awaitSettled(
    label: String,
    timeoutMs: Long = SETTLE_TIMEOUT_MS,
    firstCapture: TrailblazeNode? = null,
    answerAlerts: Boolean = true,
    before: List<String>? = null,
  ): TrailblazeNode? {
    val startTime = System.currentTimeMillis()
    var previous: TrailblazeNode? = firstCapture?.takeIf { treeContentSignature(it) != before }
    // The latest capture, while it still shows the screen from before the action.
    var unchanged: TrailblazeNode? = null
    var reads = 0
    while (true) {
      val dismissalsBefore = alertDismissals
      val tree = captureTree(answerAlerts = answerAlerts)
      reads++
      if (tree != null) {
        val signature = treeContentSignature(tree)
        if (signature == before) {
          unchanged = tree
          previous = null
        } else {
          unchanged = null
          if (previous != null && treeContentSignature(previous) == signature) {
            screenSettle.settledOn(signature)
            return tree
          }
          previous = tree
        }
      } else {
        previous = null
        unchanged = null
        if (alertDismissals == dismissalsBefore) Thread.sleep(POLL_INTERVAL_MS)
      }
      val elapsed = System.currentTimeMillis() - startTime
      if (elapsed >= timeoutMs && unchanged != null) {
        // The screen never left the one from before: the action changed nothing, and that is still.
        Console.log("[AxeDeviceManager] screen unchanged ${elapsed}ms after $label ($reads reads); continuing")
        screenSettle.settledOn(before!!)
        return unchanged
      }
      if (elapsed >= timeoutMs) {
        Console.log("[AxeDeviceManager] screen still changing ${elapsed}ms after $label ($reads reads); continuing")
        forgetKeptTree()
        return null
      }
    }
  }

  // --- Action dispatch ---

  override fun execute(action: IosDriverAction): ExecutionResult {
    Console.log("[AxeDeviceManager] Executing: ${action.description}")
    screenSettle.syncTo(screenEpoch())
    if (action is IosDriverAction.WaitForSettle) return waitForSettle(action)
    // An action acts on a still screen: pay the last action's settle first. Usually the pre-action
    // log capture has already paid it, so this costs nothing. An action about to change an alert's
    // answer must not see it answered with the answer it replaces (see [sharedScreenStateBefore]).
    val paid = settleOwed(answerAlerts = !changesNotificationAnswer(action))
    // Assertions and screenshots only look, so a capture from before them still holds after.
    val readsOnly = action is IosDriverAction.AssertVisible ||
      action is IosDriverAction.AssertNotVisible ||
      action == IosDriverAction.TakeScreenshot
    if (readsOnly) {
      // Time passes while it looks: a later selector tap can't count on the settle from before it.
      screenSettle.forgetSettled()
      return dispatch(action)
    }
    // The span's kept capture shows the screen as it stands, so a launch or link can compare
    // against it instead of reading it again.
    val screenBefore = keptTree()
    // A selector tap resolves against the screen as it stands, so its first poll may still use
    // the kept capture; everything else can change the screen before it reads anything.
    if (action !is IosDriverAction.TapOnElement) forgetKeptTree()
    // Only a settle that ran just now vouches for the screen; one from long ago says nothing about it.
    val settledBefore = screenSettle.recentSettledSignature(SETTLED_FRESH_MS)
    // The screen the action starts from, so its settle can tell the app's reaction from no reaction
    // yet: this call's kept capture, or the settle it just paid. Any older read may be stale (the
    // screen can change while an agent thinks), so the action reads it afresh. A selector tap, a
    // launch and a link read the screen themselves before their input.
    val readsFirst = action is IosDriverAction.TapOnElement ||
      action is IosDriverAction.LaunchApp || action is IosDriverAction.OpenLink
    val seenBefore = (screenBefore ?: paid)?.let(::treeContentSignature)
      ?: if (readsFirst) {
        null
      } else {
        Console.log("[AxeDeviceManager] reading the screen before ${action.description}: no read of it in this call")
        readTree(settleFirst = false)?.let(::treeContentSignature)
      }
    screenSettle.forgetSettled()
    readyCapture = null
    try {
      val result = dispatch(action, settledBefore, screenBefore)
      // An optional selector tap that found nothing, or a rotation already the asked way up,
      // touched nothing.
      val acted = result.changedScreen && (action !is IosDriverAction.TapOnElement || result.resolvedX != null)
      if (changesScreen(action) && acted) {
        // Returning now keeps the action as fast as it was before settling existed; the next read
        // or action waits for two captures in a row to agree before it sees or touches the screen,
        // and captures still showing the screen from before the action don't count. A launch or
        // link's ready capture already differs from it; a selector tap's own last read is the screen
        // it tapped.
        val ready = readyCapture
        val before = when {
          ready != null -> null
          action is IosDriverAction.TapOnElement -> screenSettle.lastSeenSignature()
          else -> seenBefore
        }
        screenSettle.owe(action.description, lastCapture = ready, before = before)
      }
      return result
    } finally {
      forgetKeptTree()
    }
  }

  /**
   * Settles now, under [IosDriverAction.WaitForSettle.timeoutMs], paying any settle the last action
   * left, and keeps the capture it settled on. The latest read (usually the pre-action log capture,
   * which leaves the settle to this) counts as the first of the two, so a still screen costs one read,
   * unless it still shows the screen from before the owed settle's action: the app may not have
   * reacted yet, so it counts toward nothing.
   */
  private fun waitForSettle(action: IosDriverAction.WaitForSettle): ExecutionResult {
    screenSettle.settling { owed ->
      val latest = keptTree() ?: owed?.lastCapture
      forgetKeptTree()
      screenSettle.forgetSettled()
      awaitSettled(
        owed?.label ?: action.description,
        action.timeoutMs,
        firstCapture = latest,
        before = owed?.before,
      )
    }
    return ExecutionResult()
  }

  /**
   * [settledBefore] is the signature of a settle that ran just before [action]; [screenBefore] is the
   * span's kept capture from then, if any.
   */
  private fun dispatch(
    action: IosDriverAction,
    settledBefore: List<String>? = null,
    screenBefore: TrailblazeNode? = null,
  ): ExecutionResult {
    return when (action) {
      is IosDriverAction.Tap -> {
        tapRepeated(action.x, action.y, action.repeat).throwIfError("tap")
        ExecutionResult(action.x, action.y)
      }
      is IosDriverAction.TapRelative -> {
        val size = screenSize()
        val x = pixelFromPercent(action.percentX, size.width)
        val y = pixelFromPercent(action.percentY, size.height)
        tapRepeated(x, y, action.repeat).throwIfError("tapRelative")
        ExecutionResult(x, y)
      }
      is IosDriverAction.LongPress -> {
        AxeCli.touchHold(udid, action.x, action.y, action.durationMs).throwIfError("longPress")
        ExecutionResult(action.x, action.y)
      }
      is IosDriverAction.Swipe -> {
        AxeCli.swipe(udid, action.startX, action.startY, action.endX, action.endY, action.durationMs)
          .throwIfError("swipe")
        ExecutionResult()
      }
      is IosDriverAction.SwipeDirection -> {
        // Within the app: a boxed app's edges are not the screen's, and a swipe started in the black
        // around it moves nothing.
        val size = screenSize()
        val (sx, sy, ex, ey) = computeDirectionalSwipeCoords(action.direction, size, screen.boxSince(screenEpoch()))
        swipe(sx, sy, ex, ey, action.durationMs).throwIfError("swipeDirection")
        ExecutionResult()
      }
      is IosDriverAction.SwipeRelative -> {
        val size = screenSize()
        swipe(
          pixelFromPercent(action.startXPercent, size.width),
          pixelFromPercent(action.startYPercent, size.height),
          pixelFromPercent(action.endXPercent, size.width),
          pixelFromPercent(action.endYPercent, size.height),
          action.durationMs,
        ).throwIfError("swipeRelative")
        ExecutionResult()
      }
      IosDriverAction.ScrollUp -> { AxeCli.gesture(udid, "scroll-up").throwIfError("scroll-up"); ExecutionResult() }
      IosDriverAction.ScrollDown -> { AxeCli.gesture(udid, "scroll-down").throwIfError("scroll-down"); ExecutionResult() }
      IosDriverAction.ScrollLeft -> { AxeCli.gesture(udid, "scroll-left").throwIfError("scroll-left"); ExecutionResult() }
      IosDriverAction.ScrollRight -> { AxeCli.gesture(udid, "scroll-right").throwIfError("scroll-right"); ExecutionResult() }
      is IosDriverAction.InputText -> {
        AxeCli.type(udid, action.text).throwIfError("type")
        ExecutionResult()
      }
      is IosDriverAction.EraseText -> {
        repeat(action.characters) {
          AxeCli.key(udid, IosDriverAction.PressKey.BACKSPACE.keycode).throwIfError("eraseText")
        }
        ExecutionResult()
      }
      IosDriverAction.ClearText -> {
        AxeCli.selectAll(udid).throwIfError("clearText select all")
        AxeCli.key(udid, IosDriverAction.PressKey.BACKSPACE.keycode).throwIfError("clearText delete")
        // A field that ignored Cmd+A lost one character and still holds the rest. One more delete
        // tells them apart: it changes nothing in an emptied field.
        val beforeCheck = readTree() ?: readTree() ?: error("clearText: could not read the screen to check the clear")
        AxeCli.key(udid, IosDriverAction.PressKey.BACKSPACE.keycode).throwIfError("clearText check")
        val afterCheck = readTree() ?: readTree() ?: error("clearText: could not read the screen to check the clear")
        textInputsChangedByDelete(beforeCheck, afterCheck)?.let { (before, after) ->
          error(
            "clearText: select all + delete left text in a field — one more delete changed it from " +
              "'$before' to '$after'. The field may not take Cmd+A, or focus is not in it.",
          )
        }
        ExecutionResult()
      }
      IosDriverAction.PressHome -> { AxeCli.button(udid, "home").throwIfError("press home"); ExecutionResult() }
      IosDriverAction.PressLock -> { AxeCli.button(udid, "lock").throwIfError("press lock"); ExecutionResult() }
      IosDriverAction.PressSiri -> { AxeCli.button(udid, "siri").throwIfError("press siri"); ExecutionResult() }
      is IosDriverAction.PressKey -> {
        AxeCli.key(udid, action.keycode).throwIfError("press ${action.label}")
        ExecutionResult()
      }
      is IosDriverAction.WaitForSettle -> ExecutionResult() // handled by [waitForSettle]
      IosDriverAction.TakeScreenshot -> ExecutionResult() // screenshots captured by logging pipeline
      is IosDriverAction.LaunchApp -> {
        if (action.clearState) {
          // REINSTALL semantics — same clean-state guarantee Maestro's clearAppState gives.
          // Hard-fail on error: silently launching against dirty state is the bug this closes.
          // (clearAppState terminates the app itself, so stopFirst is subsumed.)
          clearStateViaConfiguredMode(action.bundleId)
        } else if (action.stopFirst) {
          // Best-effort: `simctl terminate` exits nonzero when the app isn't running,
          // which is a fine starting state for a force restart.
          SimctlCli.terminate(udid, action.bundleId)
        }
        if (action.clearKeychain) {
          // Keychain entries survive the clearState reinstall — this is what actually signs a
          // user out. Hard-fail like clearState: a silently-preserved session is the bug.
          SimctlCli.keychainReset(udid).throwIfError("keychain reset for ${action.bundleId}")
        }
        // Maestro (re-)applies app permissions before EVERY launch (default all=allow) — after
        // the clearState reinstall wiped prior TCC grants, before the app starts. Hard-fail like
        // Orchestra's UnableToSetPermissions: a silently-missing grant resurfaces as a
        // permission dialog mid-trail.
        applyPermissions(action.bundleId, action.permissions)
        // [AxeCli.type] pastes through the simulator pasteboard: an app that reads it itself would
        // otherwise get a paste alert over the screen, and the typed text would never land.
        allowPasteFromOtherApps(action.bundleId).takeUnless { it.success }?.let {
          Console.info("[AxeDeviceManager] couldn't allow ${action.bundleId} to paste from other apps: ${it.output}")
        }
        // Baseline BEFORE the launch: the pre-launch screen's tree is already "ready", so the
        // readiness poll must additionally see the tree CHANGE — otherwise it returns
        // immediately and the first selector resolves against the stale screen. A stop or
        // reinstall above changed the screen, so only a plain launch may reuse [screenBefore].
        val untouched = !action.clearState && !action.stopFirst
        val baseline = (if (untouched) screenBefore else null) ?: captureTree()
        val launched = SimctlCli.launch(udid, action.bundleId, action.launchArguments)
        if (!launched.success) {
          val container = SimctlCli.getAppContainer(udid, action.bundleId)
          if (!container.success) {
            // A prior clearState whose reinstall failed leaves the app missing for every later
            // trail — surface that directly instead of simctl's opaque POSIX error. The
            // container check can also fail for infra reasons (wedged simulator, timeout), so
            // include its own error output to make a misdiagnosis visible.
            error(
              "launch ${action.bundleId} failed: app is likely not installed on simulator $udid " +
                "(a prior clearState reinstall may have failed) — reinstall the app. " +
                "Launch error: ${launched.stderr.trim()}. " +
                "Container check error: ${container.stderr.trim()}",
            )
          }
        }
        launched.throwIfError("launch ${action.bundleId}")
        awaitTreeReady("launch ${action.bundleId}", baseline)
        ExecutionResult()
      }
      is IosDriverAction.StopApp -> {
        SimctlCli.terminate(udid, action.bundleId).throwIfError("terminate ${action.bundleId}")
        ExecutionResult()
      }
      is IosDriverAction.ClearState -> {
        // Standalone clearState — no launch afterwards, so no tree-readiness wait either.
        clearStateViaConfiguredMode(action.bundleId)
        // Maestro resets permissions to unset on a standalone clearState (Orchestra's
        // clearAppStateCommand, for Android parity). This path is deliberately MORE lenient
        // than Maestro — Orchestra propagates setPermissions failures, but here the wipe
        // above already reset the app's TCC rows (both modes do), so this is redundant
        // hardening not worth failing a completed wipe. Also disarms the notification
        // auto-dismiss.
        val privacyReset = SimctlCli.privacy(udid, "reset", "all", action.bundleId)
        if (!privacyReset.success) {
          Console.log(
            "[AxeDeviceManager] best-effort TCC reset after clearState ${action.bundleId} " +
              "failed (exit ${privacyReset.exitCode}): ${privacyReset.stderr.trim()}",
          )
        }
        notificationAlertAnswers.disarm(action.bundleId, notificationAlertAnswers.generation()) { appDisplayName(action.bundleId) }
        ExecutionResult()
      }
      IosDriverAction.ClearKeychain -> {
        SimctlCli.keychainReset(udid).throwIfError("keychain reset")
        ExecutionResult()
      }
      is IosDriverAction.SetPermissions -> {
        applyPermissions(action.bundleId, action.permissions)
        ExecutionResult()
      }
      is IosDriverAction.AnswerNotificationsAlert -> {
        answerNotifications(action.bundleId, action.allow?.let { if (it) "allow" else "deny" })
        ExecutionResult()
      }
      is IosDriverAction.OpenLink -> {
        val baseline = screenBefore ?: captureTree() // same stale-screen guard as LaunchApp
        openUrl(action.url).throwIfError("openurl ${action.url}")
        awaitTreeReady("open ${action.url}", baseline)
        ExecutionResult()
      }
      is IosDriverAction.SetOrientation -> rotateTo(action.landscape)
      is IosDriverAction.TapOnElement -> executeTapOnElement(action, settledBefore)
      is IosDriverAction.AssertVisible -> executeAssertVisible(action)
      is IosDriverAction.AssertNotVisible -> executeAssertNotVisible(action)
    }
  }

  /** Turns the lit screen to [landscape] or portrait; see [LitScreenRotation.rotateTo]. */
  private fun rotateTo(landscape: Boolean): ExecutionResult =
    ExecutionResult(changedScreen = rotation.rotateTo(landscape))

  private val rotation by lazy {
    LitScreenRotation(udid, litScreenIsLandscape, nextTurn, rotateScreen, screenTurned, signalScreenChange, pause, litScreenAngle)
  }

  /**
   * Applies a launch's or a standalone `setPermissions`' map (see [IosSimulatorPermissions] for the
   * Maestro semantics being matched): `simctl privacy` for every service it can pre-grant, plus
   * arming [notificationAlertAnswers] for the alert-tap the simulator offers no pre-grant for.
   */
  private fun applyPermissions(bundleId: String, permissions: Map<String, String>?) {
    val plan = IosSimulatorPermissions.plan(permissions)
    if (plan.skipped.isNotEmpty()) {
      Console.log(
        "[AxeDeviceManager] permissions with no simctl equivalent (Maestro services them via " +
          "applesimutils) — skipped: ${plan.skipped}",
      )
    }
    plan.privacyCommands.forEach { cmd ->
      SimctlCli.privacy(udid, cmd.action, cmd.service, bundleId)
        .throwIfError("privacy ${cmd.action} ${cmd.service} ${bundleId}")
    }
    answerNotifications(bundleId, plan.notificationsValue)
  }

  /**
   * Arms [answer] ("allow"/"deny") for [bundleId]'s notifications alert, or disarms it when null.
   * Fails when the simulator moved onto another session during the lookup: the answer was for the
   * session that left, and must not reach the next one's alert.
   */
  private fun answerNotifications(bundleId: String, answer: String?) {
    val since = notificationAlertAnswers.generation()
    val applied = if (answer == null) {
      notificationAlertAnswers.disarm(bundleId, since) { appDisplayName(bundleId) }
    } else {
      val displayName = appDisplayName(bundleId)
      if (displayName == null) {
        Console.log(
          "[AxeDeviceManager] couldn't read $bundleId's display name (simctl appinfo); its notifications " +
            "answer applies only while it is the one app with an answer",
        )
      }
      notificationAlertAnswers.arm(bundleId, displayName, answer, since)
    }
    check(applied) { "$bundleId's notifications answer was not applied: the simulator moved onto another session meanwhile" }
  }

  /**
   * Routes a clearState request per [CLEAR_STATE_MODE_ENV] (see [useContainerClearState]):
   * default = uninstall/reinstall via [SimctlCli.clearAppState]; `container` = in-place data
   * container wipe. Both hard-fail on error — silently launching against dirty state is the
   * bug clearState closes.
   */
  private fun clearStateViaConfiguredMode(bundleId: String) {
    if (useContainerClearState(System.getenv(CLEAR_STATE_MODE_ENV))) {
      Console.log("[AxeDeviceManager] clearState via data-container wipe ($CLEAR_STATE_MODE_ENV=container) for $bundleId")
      SimctlCli.clearAppDataContainer(udid, bundleId).throwIfError("clearState(container) $bundleId")
    } else {
      SimctlCli.clearAppState(udid, bundleId).throwIfError("clearState $bundleId")
    }
  }

  /**
   * Polls `describe-ui` until the tree looks like real app content instead of a blind fixed
   * sleep — launch/deep-link render time is app-dependent, so a fixed delay is either too
   * short (flaky) or too long (slow) depending on the target. When a pre-action [baseline]
   * tree is available, the poll also requires the tree to have CHANGED since the action
   * (see [isTreeReadyAfterAction]) so the still-ready pre-action screen can't satisfy the
   * gate. Caps at [READINESS_POLL_TIMEOUT_MS] and proceeds regardless past that; a
   * still-blank (or genuinely unchanged, e.g. launch of an already-frontmost app) tree just
   * means the next selector poll (tap/assert) inherits the remaining wait.
   */
  private fun awaitTreeReady(label: String, baseline: TrailblazeNode?) {
    val baselineSignature = baseline?.let(::treeContentSignature)
    val startTime = System.currentTimeMillis()
    while (System.currentTimeMillis() - startTime < READINESS_POLL_TIMEOUT_MS) {
      val tree = captureTree()
      if (isTreeReadyAfterAction(tree, baselineSignature)) {
        readyCapture = tree
        return
      }
      Thread.sleep(POLL_INTERVAL_MS)
    }
    Console.log(
      "[AxeDeviceManager] readiness poll timed out after ${READINESS_POLL_TIMEOUT_MS}ms for $label; " +
        "proceeding anyway",
    )
  }

  // --- Selector-driven actions ---
  //
  // Selector resolution runs against the viewport-clamped tree (Maestro parity):
  // the Maestro/XCUITest driver filters off-screen nodes out of its hierarchy at capture
  // time, so on IOS_HOST an off-screen element never matches — asserts fail, taps report
  // element-not-found, and scroll loops keep scrolling. The unclamped tree is kept only to
  // tell "in tree but off screen" from "not in tree" in failure messages.
  //
  // One deliberate divergence: Maestro falls back to the unfiltered hierarchy when the
  // filter prunes every node (`filtered ?: it` in ViewHierarchy.from), and AxeScreenState
  // mirrors that for its capture surfaces. These action paths do NOT — a clamp-to-nothing
  // capture is just a no-match poll that retries — because resolving against the unclamped
  // tree here would re-open the blind off-screen tap the clamp exists to prevent.

  /**
   * Taps the selector's match once the screen has stopped changing: two captures in a row must
   * agree (see [treeContentSignature]) before the tap goes out.
   *
   * A pushed screen's rows reach the accessibility tree at their final positions while the push
   * is still running, and iOS drops touches until the transition finishes. Tapping on the first
   * capture that matches therefore loses the tap, silently: AXe reports success. Maestro (and so
   * IOS_HOST) waits for the hierarchy to settle after every action, so it never sees this.
   *
   * The wait is bounded by [SETTLE_TIMEOUT_MS] from the first match and by the action's own
   * timeout; past either, the latest match is tapped as before.
   *
   * [settledSignature], the screen the previous action settled on, counts as the capture before
   * the first: a first read that still shows it is tapped straight away.
   */
  private fun executeTapOnElement(
    action: IosDriverAction.TapOnElement,
    settledSignature: List<String>? = null,
  ): ExecutionResult {
    var lastFullTree: TrailblazeNode? = null
    var firstTry = true
    var previousSignature: List<String>? = settledSignature
    var firstMatchAt: Long? = null
    // The latest capture's match while the screen is still changing; tapped if time runs out.
    var unsettledMatch: TrailblazeNode? = null
    val startTime = System.currentTimeMillis()
    while (System.currentTimeMillis() - startTime < action.timeoutMs) {
      val dismissalsBefore = alertDismissals
      val fullTree = captureTree(shared = firstTry)
      firstTry = false
      if (fullTree == null) {
        previousSignature = null
        // A failed read keeps the last match; a dismissed alert changed the screen under it.
        if (alertDismissals != dismissalsBefore) unsettledMatch = null
      } else {
        lastFullTree = fullTree
        val signature = treeContentSignature(fullTree)
        val settled = signature == previousSignature
        previousSignature = signature
        val matched = pickMatch(clampToViewport(fullTree), action.nodeSelector)
        unsettledMatch = matched
        if (matched != null) {
          val now = System.currentTimeMillis()
          val matchedAt = firstMatchAt ?: now.also { firstMatchAt = it }
          if (settled || now - matchedAt >= SETTLE_TIMEOUT_MS) {
            return tapMatch(matched, action, settled, waitedMs = now - matchedAt)
          }
          // Matched, but the screen moved since the last capture: re-read straight away. The
          // describe-ui itself spaces the two captures apart.
          continue
        }
      }
      Thread.sleep(POLL_INTERVAL_MS)
    }
    // Timed out while the target was on screen but the screen hadn't settled: tap it rather than
    // fail a tap whose target is right there.
    unsettledMatch?.let { matched ->
      return tapMatch(matched, action, settled = false, waitedMs = System.currentTimeMillis() - firstMatchAt!!)
    }
    val offViewport = pickMatch(lastFullTree, action.nodeSelector, logMultipleMatches = false)
    if (offViewport != null) {
      // The element exists below/above the fold — a coordinate fallback here would be
      // exactly the blind off-screen tap this gate exists to prevent, so it is skipped.
      if (action.optional) {
        Console.log("[AxeDeviceManager] optional tap: skipping (match is outside the viewport)")
        return ExecutionResult(null, null)
      }
      error(
        "Tap target ${action.nodeSelector.description()} " +
          viewportOf(lastFullTree).let { offViewportDescription(offViewport.bounds, it.width, it.height) } +
          " Refusing to dispatch a blind off-screen tap.",
      )
    }
    // Fallback to recorded coordinates if provided.
    if (action.fallbackX != null && action.fallbackY != null) {
      Console.log("[AxeDeviceManager] selector miss, using fallback (${action.fallbackX}, ${action.fallbackY})")
      tapOrLongPress(action.fallbackX, action.fallbackY, action.longPress)
      return ExecutionResult(action.fallbackX, action.fallbackY)
    }
    if (action.optional) {
      Console.log("[AxeDeviceManager] optional tap: skipping (no match within ${action.timeoutMs}ms)")
      return ExecutionResult(null, null)
    }
    error(
      "Element not found for selector: ${action.nodeSelector.description()} " +
        "after ${action.timeoutMs}ms. No fallback coordinates available.",
    )
  }

  private fun tapMatch(
    matched: TrailblazeNode,
    action: IosDriverAction.TapOnElement,
    settled: Boolean,
    waitedMs: Long,
  ): ExecutionResult {
    if (!settled) {
      Console.log(
        "[AxeDeviceManager] tapping '${action.nodeSelector.description()}' on a screen " +
          "that is still changing (waited ${waitedMs}ms)",
      )
    }
    val center = matched.centerPoint()
      ?: error("Element matched but has no bounds: ${action.nodeSelector.description()}")
    tapOrLongPress(center.first, center.second, action.longPress)
    return ExecutionResult(center.first, center.second)
  }

  private fun executeAssertVisible(action: IosDriverAction.AssertVisible): ExecutionResult {
    var lastFullTree: TrailblazeNode? = null
    var firstTry = true
    val startTime = System.currentTimeMillis()
    while (System.currentTimeMillis() - startTime < action.timeoutMs) {
      val fullTree = captureTree(shared = firstTry)
      firstTry = false
      if (fullTree != null) {
        lastFullTree = fullTree
        val matched = pickMatch(clampToViewport(fullTree), action.nodeSelector)
        if (matched != null) {
          val center = matched.centerPoint()
          return ExecutionResult(center?.first, center?.second)
        }
      }
      Thread.sleep(POLL_INTERVAL_MS)
    }
    if (action.optional) {
      Console.log("[AxeDeviceManager] optional assert visible: skipping (no match within ${action.timeoutMs}ms)")
      return ExecutionResult(null, null)
    }
    val offViewport = pickMatch(lastFullTree, action.nodeSelector, logMultipleMatches = false)
    if (offViewport != null) {
      error(
        "Assert visible failed: ${action.nodeSelector.description()} " +
          viewportOf(lastFullTree).let { offViewportDescription(offViewport.bounds, it.width, it.height) },
      )
    }
    error("Assert visible failed: ${action.nodeSelector.description()} not found within ${action.timeoutMs}ms")
  }

  private fun executeAssertNotVisible(action: IosDriverAction.AssertNotVisible): ExecutionResult {
    // Unlike assertVisible, a no-match here IS the pass — so a single capture taken against a
    // stale pre-transition tree would be a silent false pass. Require two consecutive
    // non-matching captures to narrow that window (it cannot fully close it: both captures can
    // still land before a slow transition).
    var consecutiveNoMatch = 0
    var firstTry = true
    val startTime = System.currentTimeMillis()
    while (System.currentTimeMillis() - startTime < action.timeoutMs) {
      val tree = captureTree(shared = firstTry)
      firstTry = false
      if (tree != null) {
        // Clamped like the positive assert: an element that scrolled below the fold is
        // "not visible" here too (Maestro parity — its filtered hierarchy drops the node).
        if (pickMatch(clampToViewport(tree), action.nodeSelector, logMultipleMatches = false) == null) {
          consecutiveNoMatch++
          if (consecutiveNoMatch >= 2) {
            val viewport = viewportOf(tree)
            return ExecutionResult(viewport.width / 2, viewport.height / 2)
          }
        } else {
          consecutiveNoMatch = 0
        }
      } else {
        consecutiveNoMatch = 0
      }
      Thread.sleep(POLL_INTERVAL_MS)
    }
    if (action.optional) {
      Console.log("[AxeDeviceManager] optional assert not visible: skipping (still visible after ${action.timeoutMs}ms)")
      return ExecutionResult(null, null)
    }
    error("Assert not visible failed: ${action.nodeSelector.description()} still visible after ${action.timeoutMs}ms")
  }

  /** [tree] clamped to the viewport it was captured in, so a rotation or fold never prunes what is on screen. */
  private fun clampToViewport(tree: TrailblazeNode): TrailblazeNode? =
    viewportOf(tree).let { AxeViewportClamp.clamp(tree, it.width, it.height) }

  /**
   * Resolves [nodeSelector] against [tree] and picks the single element to act on, or null
   * on no match (or a null tree). [logMultipleMatches] is off for the failure-diagnosis
   * resolve against the unclamped tree, where the "picking the first" advice would be noise.
   */
  private fun pickMatch(
    tree: TrailblazeNode?,
    nodeSelector: TrailblazeNodeSelector,
    logMultipleMatches: Boolean = true,
  ): TrailblazeNode? {
    if (tree == null) return null
    return when (val result = TrailblazeNodeSelectorResolver.resolve(tree, nodeSelector, templateContext)) {
      is TrailblazeNodeSelectorResolver.ResolveResult.SingleMatch -> result.node
      is TrailblazeNodeSelectorResolver.ResolveResult.MultipleMatches -> {
        if (logMultipleMatches) {
          Console.log(
            "[AxeDeviceManager] selector '${nodeSelector.description()}' matched " +
              "${result.nodes.size} elements — picking the first; refine the selector to disambiguate",
          )
        }
        result.nodes.first()
      }
      is TrailblazeNodeSelectorResolver.ResolveResult.NoMatch -> null
    }
  }

  private fun tapOrLongPress(x: Int, y: Int, longPress: Boolean) {
    if (longPress) {
      AxeCli.touchHold(udid, x, y, durationMs = 500L).throwIfError("longPress-element")
    } else {
      tapXy(x, y).throwIfError("tap-element")
    }
  }

  private fun computeDirectionalSwipe(
    direction: IosDriverAction.Direction,
    width: Int,
    height: Int,
  ): IntArray = computeDirectionalSwipeCoords(direction, width, height)

  private fun tapRepeated(x: Int, y: Int, repeat: Int): AxeCli.Result =
    if (repeat > 1) multiTapXy(x, y, repeat) else tapXy(x, y)

  private fun AxeCli.Result.throwIfError(label: String) {
    if (!success) error("axe $label failed (exit=$exitCode): ${stderr.trim()}")
  }

  private fun SimctlCommand.Result.throwIfError(label: String) {
    if (!success) error("simctl $label failed (exit=$exitCode): ${stderr.trim()}")
  }

  // Trivial IntArray destructuring (4 components) for the swipe return tuple.
  private operator fun IntArray.component1() = this[0]
  private operator fun IntArray.component2() = this[1]
  private operator fun IntArray.component3() = this[2]
  private operator fun IntArray.component4() = this[3]
}
