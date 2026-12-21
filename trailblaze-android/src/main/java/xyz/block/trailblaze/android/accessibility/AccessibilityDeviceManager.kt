package xyz.block.trailblaze.android.accessibility

import xyz.block.trailblaze.api.resolveImportantForAccessibilityFirst
import android.content.Intent
import android.graphics.Rect
import android.net.Uri
import kotlinx.datetime.Clock
import xyz.block.trailblaze.AdbCommandUtil
import xyz.block.trailblaze.InstrumentationUtil.withInstrumentation
import xyz.block.trailblaze.InstrumentationUtil.withUiDevice
import xyz.block.trailblaze.android.InstrumentationArgUtil
import xyz.block.trailblaze.api.DriverDispatch
import xyz.block.trailblaze.api.DriverNodeDetail
import xyz.block.trailblaze.api.ScreenState
import xyz.block.trailblaze.api.TapDispatchRoute
import xyz.block.trailblaze.api.TargetTypeGuard
import xyz.block.trailblaze.api.TrailblazeNode
import kotlinx.coroutines.delay
import xyz.block.trailblaze.NotVisibleWatchLatch
import xyz.block.trailblaze.NotVisibleWatchProbe
import xyz.block.trailblaze.api.TrailblazeNodeSelector
import xyz.block.trailblaze.api.TrailblazeNodeSelectorResolver
import xyz.block.trailblaze.devices.TrailblazeDeviceClassifier
import xyz.block.trailblaze.model.TapRouteOverride
import xyz.block.trailblaze.toolcalls.commands.NetworkConnectionTrailblazeTool
import xyz.block.trailblaze.tracing.TrailblazeTracer
import xyz.block.trailblaze.util.Console

/** Category for every span this file records — the driver's own operations. */
private const val DRIVER_TRACE_CAT = "driver"

/**
 * Manages device interaction purely through the Android accessibility framework.
 *
 * This is the Android equivalent of `PlaywrightPageManager` — a single entry point for all device
 * operations that completely bypasses Maestro. Each action method dispatches the gesture via
 * [TrailblazeAccessibilityService] and waits for the UI to settle using event-based detection
 * before returning, ensuring the screen is stable for the next operation.
 *
 * Supports two interaction modes:
 * 1. **Action-based** via [execute]: takes [AccessibilityAction] objects for structured dispatch
 * 2. **Direct methods** (tap, swipe, etc.): convenience wrappers for tool implementations
 *
 * Designed for:
 * - **Trail playback** via [AccessibilityTrailRunner]: fast sequential action dispatch
 * - **AI agent tools**: direct device control with built-in settle guarantees
 */
class AccessibilityDeviceManager(
  private val deviceClassifiers: List<TrailblazeDeviceClassifier> = emptyList(),
  // Settle primitive — [defaultAwaitSettle] in production. Exposed as an injectable lambda
  // so unit tests can substitute a counting stub without standing up an instrumentation context.
  // Lambda invocation cost is negligible compared to the settle itself.
  private val awaitSettle: () -> Unit = { defaultAwaitSettle() },
  // Per-session template context surfaced to every internal resolve() call so selectors
  // carrying `{{target.appId}}` placeholders expand correctly. Null when the agent
  // wasn't constructed with a target (target-agnostic rules / unit-test fixtures);
  // selectors authored without templates work either way.
  private val templateContext: xyz.block.trailblaze.api.TargetTemplateContext? = null,
  // Drops the capture gate's stable-tree proof whenever this driver dispatches input — see
  // [dispatchAndAwaitSettleBlocking]. Injectable so a unit test can see when it runs.
  private val forgetStableTree: () -> Unit = { TrailblazeAccessibilityService.forgetStableTree() },
  // Gesture dispatchers for point taps, and the screen size percent taps resolve against.
  // Injectable so a unit test can see which gesture a tap becomes without a running service.
  private val dispatchTap: (x: Int, y: Int) -> Boolean = { x, y ->
    TrailblazeAccessibilityService.tap(x, y)
  },
  private val dispatchMultiTap: (x: Int, y: Int, count: Int) -> Boolean = { x, y, count ->
    TrailblazeAccessibilityService.multiTap(x, y, count)
  },
  private val screenDimensions: () -> Pair<Int, Int> = {
    TrailblazeAccessibilityService.getScreenDimensions()
  },
  // Injectable so a unit test can run an assertion against a fixed tree without a running service.
  private val captureScreenTrees: () -> TrailblazeAccessibilityService.Companion.MergedScreenTrees = {
    TrailblazeAccessibilityService.captureMergedScreenTrees()
  },
) : DriverDispatch {

  init {
    // Lets an opted-in selector wait (`findSelectorMatches(stopWhenSettled = true)`) stop early.
    AccessibilityAppIdleProbe.install()
  }

  companion object {
    /**
     * The shell commands that lock the screen to [rotation] (0-3, quarter turns) on API [sdkInt].
     * From API 31 the window manager does it (`wm user-rotation lock`), which a foldable keeps per
     * fold state: writing the rotation settings directly is reverted there by the foldable's
     * rotation-lock controller while open, so the screen keeps following the sensor and never
     * turns. Before API 31, which has no such command (Android 11 spells it `set-user-rotation`) and
     * no such controller, the settings.
     */
    internal fun rotationCommands(rotation: Int, sdkInt: Int): List<String> =
      if (sdkInt >= WM_USER_ROTATION_SDK) {
        listOf("wm user-rotation lock $rotation")
      } else {
        listOf("settings put system accelerometer_rotation 0", "settings put system user_rotation $rotation")
      }

    /**
     * Locks the screen to [rotation] ([rotationCommands]). A foldable keeps one rotation lock per
     * fold state (`device_state_rotation_lock`, `state:setting` pairs, 1 locked, 2 auto-rotate), and
     * SystemUI puts back the current state's setting the moment a lock changes. The open and
     * half-open screens default to auto-rotate, so a lock there is undone within milliseconds and
     * the screen swings back to the still sensor; every auto-rotate state is set to locked first.
     * An open foldable emulator rewrites even that lock back to auto-rotate, so the host tilts the
     * emulator's sensor to match before the turn reaches the device. Locking the fold state the
     * screen is in makes SystemUI lock it again at the rotation it is at, which can land after this
     * lock and hold the screen where it was, so the lock is sent again while the turn is awaited.
     *
     * Then waits for the display to reach [rotation] and checks it is still there a moment later, so
     * a turn that never happens, or that Android undoes, fails the step instead of passing on a
     * screen the button is found on either way up. A display whose rotation can't be read is not
     * checked.
     */
    internal fun turn(
      rotation: Int,
      sdkInt: Int,
      rotationNow: (() -> Int?)? = null,
      pause: (Long) -> Unit = Thread::sleep,
      shell: (String) -> String,
    ) {
      val read = rotationNow ?: { windowRotation(shell("dumpsys window displays")) }
      if (sdkInt >= WM_USER_ROTATION_SDK) {
        lockedInEveryFoldState(shell("settings get secure $FOLD_ROTATION_LOCK"))
          ?.let { shell("settings put secure $FOLD_ROTATION_LOCK $it") }
      }
      rotationCommands(rotation, sdkInt).forEach { shell(it) }
      var now = read() ?: return
      var waited = 0L
      while (now != rotation && waited < TURN_TIMEOUT_MS) {
        pause(POLL_INTERVAL_MS)
        waited += POLL_INTERVAL_MS
        if (waited % TURN_RELOCK_MS == 0L) rotationCommands(rotation, sdkInt).forEach { shell(it) }
        now = read() ?: return
      }
      check(now == rotation) { "The screen stayed at rotation $now instead of turning to $rotation." }
      pause(TURN_HOLD_MS)
      val held = read() ?: return
      check(held == rotation) { "The screen turned to rotation $rotation, then swung back to $held." }
    }

    /**
     * The rotation the window manager has the screen at, in quarter turns, from `dumpsys window
     * displays`; null when the dump has none. Read there, not from this process's `Display`: the
     * runner draws no window, so its view of the display keeps the rotation it last had.
     */
    internal fun windowRotation(dump: String): Int? =
      Regex("""mCurrentRotation=ROTATION_(0|90|180|270)\b""").find(dump)?.groupValues?.get(1)?.toInt()?.div(90)

    /** [setting] with each auto-rotate state locked, or null when no fold state auto-rotates. */
    internal fun lockedInEveryFoldState(setting: String): String? {
      val values = setting.trim().split(':')
      if (values.size < 2 || values.size % 2 != 0 || values.any { it.toIntOrNull() == null }) return null
      val locked = values.mapIndexed { i, v -> if (i % 2 == 1 && v == ROTATION_UNLOCKED) ROTATION_LOCKED else v }
      return locked.joinToString(":").takeIf { locked != values }
    }

    /** The first API whose `wm` has `user-rotation`. */
    private const val WM_USER_ROTATION_SDK = 31
    private const val FOLD_ROTATION_LOCK = "device_state_rotation_lock"
    /** How long a turn may take to reach the display, and how long it must then hold. */
    private const val TURN_TIMEOUT_MS = 3_000L
    private const val TURN_HOLD_MS = 300L
    /** How often an awaited turn sends its lock again; a multiple of [POLL_INTERVAL_MS]. */
    private const val TURN_RELOCK_MS = 500L
    private const val ROTATION_LOCKED = "1"
    private const val ROTATION_UNLOCKED = "2"

    /** Polling interval for element resolution loops. Balances responsiveness with CPU usage. */
    private const val POLL_INTERVAL_MS = 100L
    private const val WATCH_EVENT_POLL_MS = 10L

    /**
     * Upper bound for the [hideKeyboard] post-check poll. The Compose EditText + emulator
     * dismissal animation completes well under 100ms in practice; 1.5s is a generous
     * ceiling that still fails fast on a genuinely-stuck keyboard.
     */
    private const val HIDE_KEYBOARD_POST_CHECK_TIMEOUT_MS = 1500L

    /**
     * Post-action settle: quiet window required on the service's UI-event stream before the
     * action is considered settled. Matches the capture-time gates' quiet window — the
     * platform's `waitForIdle()` hardcodes 500ms, which was the single largest per-action cost
     * in recorded replay (https://github.com/block/trailblaze/issues/210 — ~400–900ms of every gesture/inputText/pressKey).
     */
    private const val SETTLE_QUIET_WINDOW_MS = 100L

    /**
     * Post-action settle: how long to wait for the action's FIRST UI event before concluding the
     * action produced no reaction. Longer than [waitForSettled]'s 50ms default so a slow-starting
     * transition (activity launch, heavyweight recompose) has room to emit its first event — a
     * grace the legacy `waitForIdle()` never offered.
     */
    private const val SETTLE_GRACE_PERIOD_MS = 150L

    /** Hard cap on the post-action settle (same bound the legacy path used in spirit; the
     *  platform's `waitForIdle()` global timeout is 10s). */
    private const val SETTLE_TIMEOUT_MS = 5_000L

    /**
     * Production settle primitive run after every dispatched action (see
     * [dispatchAndAwaitSettleBlocking]): waits for the accessibility event stream to go quiet via
     * [TrailblazeAccessibilityService.waitForSettled] — the same signal the capture-time gates
     * use — instead of `UiDevice.waitForIdle()`, whose hardcoded 500ms quiet window made every
     * action pay ~½s+ after its last UI event (https://github.com/block/trailblaze/issues/210).
     * Late-arriving UI reactions stay covered: [SETTLE_GRACE_PERIOD_MS] waits for the reaction to
     * *start*, and every subsequent capture re-gates on event-quiet + `awaitTreeStable` before a
     * snapshot is trusted.
     *
     * Kill-switch: `TRAILBLAZE_SETTLE_VIA_WAIT_FOR_IDLE=1` (read per call, flippable on a running
     * daemon) restores the legacy `UiDevice.waitForIdle()` primitive. Also falls back to it when
     * the accessibility service isn't bound — without the service there is no event stream to
     * observe, and [TrailblazeAccessibilityService.waitForSettled] would see a stale
     * `lastUiEventTimestampMs` and return "settled" instantly.
     */
    internal fun defaultAwaitSettle() {
      val heuristic: (earlyExit: () -> Boolean) -> Boolean = heuristic@{ earlyExit ->
        val useLegacy = envFlagEnabled("TRAILBLAZE_SETTLE_VIA_WAIT_FOR_IDLE")
        if (useLegacy || !TrailblazeAccessibilityService.isServiceRunning()) {
          // `UiDevice.waitForIdle()` is a single blocking call that can't honor `earlyExit`
          // mid-flight, so if the idle detector already won by the time this arm runs, skip it entirely
          // rather than start a non-cancellable wait that would keep poking UiAutomator after the
          // race is decided. (Narrows, doesn't eliminate, the window — the idle detector can still win
          // during the call — but the common already-idle case answers in ~10ms.)
          if (earlyExit()) return@heuristic false
          // Log which primitive ran so a triage can tell the branches apart — the event-quiet
          // path emits its own "UI settled after …" line; without this the fallback is silent.
          Console.log(
            "[settle] via UiDevice.waitForIdle() — " +
              if (useLegacy) "TRAILBLAZE_SETTLE_VIA_WAIT_FOR_IDLE set" else "accessibility service not bound",
          )
          withUiDevice { waitForIdle() }
          // waitForIdle() has no timeout verdict — returning IS its "settled".
          true
        } else {
          TrailblazeAccessibilityService.waitForSettled(
            quietWindowMs = SETTLE_QUIET_WINDOW_MS,
            maxGracePeriodMs = SETTLE_GRACE_PERIOD_MS,
            timeoutMs = SETTLE_TIMEOUT_MS,
            earlyExit = earlyExit,
          )
        }
      }
      // EXPERIMENTAL: in-process idle detector (see [InProcessIdleForegroundGate]) — opt-in via
      // `setprop debug.trailblaze.settle.inProcessIdle 1`. Raced against the standard settle so the
      // idle detector can only ever make settling FASTER; a missing/hung idle detector never breaks
      // a run, and a foreground that isn't the detector's app settles by heuristic alone.
      if (InProcessIdleForegroundGate.settleUnderTurbo("post-action", SETTLE_TIMEOUT_MS, heuristic)) {
        return
      }
      heuristic { false }
    }

    /** True when env flag [name] is set to `1`/`true` (case-insensitive). Read per call, never cached. */
    internal fun envFlagEnabled(name: String): Boolean {
      val raw = System.getenv(name)?.lowercase()
      return raw == "1" || raw == "true"
    }
  }

  // --- Screen state ---

  /**
   * Captures the current screen state after waiting for the UI to settle.
   *
   * Follows the same pattern as `PlaywrightBrowserManager.getScreenState()` — calls
   * [waitForReady] before capturing to ensure the snapshot reflects a stable UI.
   */
  fun getScreenState(): ScreenState = TrailblazeTracer.traceDetail("getScreenState", DRIVER_TRACE_CAT) {
    waitForReady()
    AccessibilityServiceScreenState(
      deviceClassifiers = deviceClassifiers,
      captureSecondaryTree = InstrumentationArgUtil.shouldCaptureSecondaryTree(),
    )
  }

  /**
   * Captures screen state for logging without waiting for settle. Useful for recording the
   * immediate state after an action without the settle overhead.
   */
  fun captureScreenStateForLogging(): ScreenState = TrailblazeTracer.traceDetail(
    "captureScreenStateForLogging",
    DRIVER_TRACE_CAT,
  ) {
    AccessibilityServiceScreenState(
      deviceClassifiers = deviceClassifiers,
      captureSecondaryTree = InstrumentationArgUtil.shouldCaptureSecondaryTree(),
      // EXPERIMENTAL (inprocess-idle mode only): honor this method's "immediate state, no settle
      // overhead" contract by skipping the capture-time stability gate too — this snapshot is
      // for the session log, not for selector resolution. NOTE this deliberately couples a
      // capture-side behavior to the settle sysprop: enabling `debug.trailblaze.settle.inProcessIdle`
      // is opting into "extreme speed mode" as a package, and this logging-only path is the one
      // capture spot where a mid-transition tree is acceptable. Selector-resolving captures
      // (via [getScreenState]/[waitForReady]) keep the stability gate in both modes.
      awaitStableTree = !InProcessIdleSettleClient.isEnabled(),
      // Only the WAIT for the screenshot moves off this capture's critical path; the shot is still
      // requested at the same instant. On by default, and every non-logging caller
      // keeps today's behaviour because they do not pass this at all. See [ReplayCaptureOptions].
      asyncScreenshotJoin = ReplayCaptureOptions.asyncLoggingScreenshot(),
    )
  }

  /**
   * Waits for the UI to settle using accessibility event-based detection.
   *
   * Equivalent to `PlaywrightBrowserManager.waitForPageReady()` — uses a debounce on
   * accessibility events rather than DOM mutations.
   */
  fun waitForReady(timeoutMs: Long = 5_000L) {
    TrailblazeTracer.traceDetail("waitForReady", DRIVER_TRACE_CAT) {
      // EXPERIMENTAL inprocess-idle race (see [InProcessIdleForegroundGate]): settle on whichever
      // answers first — true main-thread idle or the standard event-quiet wait — while the
      // detector's own app is in front.
      val handled = InProcessIdleForegroundGate.settleUnderTurbo("waitForReady", timeoutMs) { earlyExit ->
        TrailblazeAccessibilityService.waitForSettled(timeoutMs = timeoutMs, earlyExit = earlyExit)
      }
      if (handled) return@traceDetail
      TrailblazeAccessibilityService.waitForSettled(timeoutMs = timeoutMs)
    }
  }

  /**
   * Waits for the UI tree to change relative to [baselineEventTs] (captured at the caller's
   * entry), then settles for [quietWindowMs]. Returns the change outcome, distinguishing an
   * already-settled entry from a change-then-settle and from a timeout.
   */
  fun waitForChange(
    baselineEventTs: Long,
    quietWindowMs: Long,
    timeoutMs: Long,
  ): TrailblazeAccessibilityService.WaitForChangeOutcome =
    TrailblazeAccessibilityService.waitForChangeSince(
      baselineEventTs = baselineEventTs,
      quietWindowMs = quietWindowMs,
      timeoutMs = timeoutMs,
    )

  // --- Action dispatch ---

  /**
   * Result of executing an accessibility action, containing resolved coordinates
   * for logging and visualization.
   */
  data class ExecutionResult(
    val resolvedX: Int? = null,
    val resolvedY: Int? = null,
    val dispatchRoute: TapDispatchRoute? = null,
  )

  /**
   * Executes an [AccessibilityAction] and waits for the UI to settle.
   *
   * This is the primary entry point for structured action dispatch. The trail runner and tools
   * should use this method rather than calling individual gesture methods directly.
   *
   * Returns an [ExecutionResult] with resolved coordinates for logging/visualization.
   */
  fun execute(action: AccessibilityAction): ExecutionResult {
    Console.log("Executing: ${action.description}")
    // The TYPE, deliberately, not `action.description`. A description that carried a payload
    // would write a typed password or a
    // `rememberSensitive` value into `trace.json` — which is uploaded to the host, packaged into
    // report artifacts, and exported as an OpenTelemetry attribute. Type-only is also fail-safe: a
    // new action that embeds a payload cannot leak through a span that never reads its text.
    //
    // No loss for profiling either way. A profile aggregates by argument value, and a description
    // like "Tap on (417, 1203)" is unique per call, so it groups nothing; "Tap" is the answer to
    // "which kind of action is slow".
    return TrailblazeTracer.traceDetail(
      name = "executeAction",
      cat = DRIVER_TRACE_CAT,
      args = if (TrailblazeTracer.isVerbose) {
        mapOf("action" to (action::class.simpleName ?: "unknown"))
      } else {
        emptyMap()
      },
    ) {
      // The stable-tree proof is dropped where input is dispatched (the dispatch wrappers below),
      // not here. Dropping it before [dispatchAction] made the action's own selector resolution
      // re-prove a screen the tool call had just proven, ~100 ms per tap for nothing: nothing has
      // been dispatched yet at that point. The `finally` still covers any branch that reaches the
      // device without going through a wrapper, so the capture after an action always runs the
      // full gate.
      try {
        dispatchAction(action)
      } finally {
        forgetStableTree()
      }
    }
  }

  /**
   * The dispatch table for [execute], separate only so that wrapping the dispatch in a span
   * does not reindent every branch.
   */
  private fun dispatchAction(action: AccessibilityAction): ExecutionResult =
    when (action) {
      is AccessibilityAction.Tap -> {
        tap(action.x, action.y, action.repeat)
        ExecutionResult(resolvedX = action.x, resolvedY = action.y)
      }
      is AccessibilityAction.TapRelative -> {
        val (width, height) = screenDimensions()
        // 100% is the screen's far edge, one pixel past the last valid coordinate: clamp, as the
        // iOS AXe driver does.
        val resolvedX = (width * action.percentX / 100.0).toInt().coerceIn(0, width - 1)
        val resolvedY = (height * action.percentY / 100.0).toInt().coerceIn(0, height - 1)
        tap(resolvedX, resolvedY, action.repeat)
        ExecutionResult(resolvedX = resolvedX, resolvedY = resolvedY)
      }
      is AccessibilityAction.LongPress -> {
        longPress(action.x, action.y, action.durationMs)
        ExecutionResult(resolvedX = action.x, resolvedY = action.y)
      }
      is AccessibilityAction.Swipe -> {
        swipe(action.startX, action.startY, action.endX, action.endY, action.durationMs)
        ExecutionResult()
      }
      is AccessibilityAction.SwipeDirection -> {
        val (width, height) = getScreenDimensions()
        executeSwipeDirection(action.direction, width, height, action.durationMs)
        ExecutionResult()
      }
      is AccessibilityAction.ScrollForward -> {
        scroll(forward = true)
        ExecutionResult()
      }
      is AccessibilityAction.ScrollBackward -> {
        scroll(forward = false)
        ExecutionResult()
      }
      is AccessibilityAction.InputText -> executeInputText(action)
      is AccessibilityAction.EraseText -> {
        eraseText(action.characters)
        ExecutionResult()
      }
      is AccessibilityAction.ClearText -> {
        clearFocusedText()
        ExecutionResult()
      }
      is AccessibilityAction.PressBack -> {
        pressBack()
        ExecutionResult()
      }
      is AccessibilityAction.PressHome -> {
        pressHome()
        ExecutionResult()
      }
      is AccessibilityAction.PressKey -> {
        AdbCommandUtil.pressKey(action.code)
        ExecutionResult()
      }
      is AccessibilityAction.HideKeyboard -> {
        hideKeyboard()
        ExecutionResult()
      }
      is AccessibilityAction.WaitForSettle -> {
        waitForReady(action.timeoutMs)
        ExecutionResult()
      }
      is AccessibilityAction.LaunchApp -> {
        executeLaunchApp(action)
        ExecutionResult()
      }
      is AccessibilityAction.SetClipboard -> {
        TrailblazeAccessibilityService.setClipboard(action.text)
        ExecutionResult()
      }
      is AccessibilityAction.PasteText -> {
        val text = TrailblazeAccessibilityService.getClipboardText()
        if (text != null) {
          inputText(text)
        }
        ExecutionResult()
      }
      is AccessibilityAction.CopyTextFrom -> executeCopyTextFrom(action)
      is AccessibilityAction.StopApp -> {
        AdbCommandUtil.forceStopApp(action.appId)
        ExecutionResult()
      }
      is AccessibilityAction.KillApp -> {
        AdbCommandUtil.forceStopApp(action.appId)
        ExecutionResult()
      }
      is AccessibilityAction.ClearState -> {
        AdbCommandUtil.clearPackageData(action.appId)
        ExecutionResult()
      }
      is AccessibilityAction.OpenLink -> {
        executeOpenLink(action)
        ExecutionResult()
      }
      is AccessibilityAction.SetOrientation -> {
        turn(action.rotation, android.os.Build.VERSION.SDK_INT) { AdbCommandUtil.execShellCommand(it) }
        ExecutionResult()
      }
      is AccessibilityAction.SetAirplaneMode -> {
        executeSetAirplaneMode(action.enabled)
        ExecutionResult()
      }
      is AccessibilityAction.ToggleAirplaneMode -> {
        // Reads the real airplane-mode flag and writes the radios stand-in. That asymmetry, and
        // why it is the better of the two wrong-in-some-way options, is on
        // [AdbCommandUtil.isAirplaneModeEnabled]. It is documented rather than tested — no trail
        // uses this action today.
        executeSetAirplaneMode(!AdbCommandUtil.isAirplaneModeEnabled())
        ExecutionResult()
      }
      is AccessibilityAction.ScrollUntilVisible -> executeScrollUntilVisible(action)
      is AccessibilityAction.TapOnElement -> executeTapOnElement(action)
      is AccessibilityAction.AssertVisible -> executeAssertVisible(action)
      is AccessibilityAction.AssertNotVisible -> executeAssertNotVisible(action)
    }

  // --- Gestures ---

  /**
   * [DriverDispatch] implementation for the Android accessibility path. Suspend-friendly form
   * for cross-driver polymorphic callers; the per-gesture `fun tap()` / `fun swipe()` / etc.
   * methods below use the private [dispatchAndAwaitSettleBlocking] variant to avoid forcing a
   * coroutine context onto blocking call sites.
   *
   * The body never actually suspends — it invokes [action] (which may suspend), then calls the
   * blocking [awaitSettle] primitive inline. The settle runs whether [action] returns normally
   * or throws (see [DriverDispatch] kdoc for the exception contract).
   */
  override suspend fun <R> dispatchAndAwaitSettle(action: suspend () -> R): R {
    // Same keyboard restore as [dispatchAndAwaitSettleBlocking]: callers through this seam
    // (scripted tools) dispatch too, and must not inherit a hidden keyboard.
    TrailblazeAccessibilityService.restoreSoftKeyboardIfPending()
    forgetStableTree()
    return try {
      action()
    } finally {
      // Again after the action: a scripted tool that reads the tree after its input can set a
      // fresh proof before the screen reacts, which the settle below must not reuse.
      forgetStableTree()
      TrailblazeTracer.traceDetail("awaitSettle", DRIVER_TRACE_CAT) { awaitSettle() }
    }
  }

  /**
   * Blocking variant of [dispatchAndAwaitSettle] for the per-gesture `fun` methods. Same
   * exception-safe shape (`try { action() } finally { awaitSettle() }`) with a non-suspend
   * signature so `tap()` / `swipe()` / etc. and their callers stay outside any coroutine context.
   *
   * Settles via [defaultAwaitSettle] — event-quiet detection on the accessibility service's own
   * stream with a 100ms quiet window, not a blind sleep. See its kdoc for why this replaced the
   * platform `UiDevice.waitForIdle()` (500ms hardcoded quiet window — the largest per-action cost
   * in recorded replay) and for the `TRAILBLAZE_SETTLE_VIA_WAIT_FOR_IDLE=1` kill-switch.
   */
  private inline fun <R> dispatchAndAwaitSettleBlocking(
    looksUpItsTargetFirst: Boolean = false,
    action: () -> R,
  ): R {
    // If a prior hideKeyboard() left the soft IME in SHOW_MODE_HIDDEN, restore the previous show
    // mode before the next dispatch so subsequent inputText/tap actions see a normally-behaving IMF.
    TrailblazeAccessibilityService.restoreSoftKeyboardIfPending()
    // Every gesture, key, text entry and focus change goes through here, so this is where the
    // capture gate's stable-tree proof stops holding: the next capture runs the full gate.
    //
    // A routed tap ([looksUpItsTargetFirst]) reads the live tree to find its node and then sends
    // one input. Its lookup happens before that input, so it may still use the proof; dropping it
    // first made every ACTION_CLICK tap re-prove the screen the tool call had just proven, ~100 ms.
    // Every other caller drops it up front, because its action may read the screen after an input
    // (typing reads its text back).
    if (!looksUpItsTargetFirst) forgetStableTree()
    return try {
      action()
    } finally {
      forgetStableTree()
      TrailblazeTracer.traceDetail("awaitSettle", DRIVER_TRACE_CAT) { awaitSettle() }
    }
  }

  /**
   * Taps at the given coordinates and waits for the UI to settle.
   *
   * Fails loudly (see [failIfGestureNotDispatched]) rather than returning normally when the
   * underlying `dispatchGesture()` was cancelled or timed out, so callers — including
   * [AccessibilityDeviceManager.execute]'s direct [AccessibilityAction.Tap] /
   * [AccessibilityAction.TapRelative] dispatch — can't mistake a no-op gesture for a completed one.
   */
  fun tap(x: Int, y: Int, repeat: Int = 1) = dispatchAndAwaitSettleBlocking {
    if (repeat > 1) {
      failIfGestureNotDispatched(dispatchMultiTap(x, y, repeat), "$repeat taps at ($x, $y)")
    } else {
      failIfGestureNotDispatched(dispatchTap(x, y), "tap at ($x, $y)")
    }
  }

  /** Long-presses at the given coordinates and waits for the UI to settle. Fails loudly on a
   *  cancelled/timed-out gesture — see [tap]'s kdoc. */
  fun longPress(x: Int, y: Int, durationMs: Long = 500L) = dispatchAndAwaitSettleBlocking {
    failIfGestureNotDispatched(
      TrailblazeAccessibilityService.longPress(x, y, durationMs),
      "long-press at ($x, $y)",
    )
  }

  /** Swipes between two points and waits for the UI to settle. Fails loudly on a
   *  cancelled/timed-out gesture — see [tap]'s kdoc. */
  fun swipe(startX: Int, startY: Int, endX: Int, endY: Int, durationMs: Long) =
    dispatchAndAwaitSettleBlocking {
      failIfGestureNotDispatched(
        TrailblazeAccessibilityService.directionalSwipe(durationMs, startX, startY, endX, endY),
        "swipe from ($startX, $startY) to ($endX, $endY)",
      )
    }

  /** Scrolls forward (up) or backward (down) and waits for the UI to settle. Fails loudly on a
   *  cancelled/timed-out gesture — see [tap]'s kdoc. */
  fun scroll(forward: Boolean) = dispatchAndAwaitSettleBlocking {
    failIfGestureNotDispatched(TrailblazeAccessibilityService.scroll(forward), "scroll(forward=$forward)")
  }

  /**
   * Throws when [dispatched] is `false` — i.e. the accessibility service's `dispatchGesture()`
   * was cancelled or didn't report completion within its timeout (see
   * `TrailblazeAccessibilityService.internalDispatchGesture`), meaning nothing happened on
   * screen. Every raw gesture dispatch in this class funnels through here so a cancelled/timed-out
   * gesture surfaces as a real `TrailblazeToolResult.Error` (via `AccessibilityTrailRunner
   * .runActions`'s existing exception handling) instead of silently reporting success with zero
   * device effect — the bug this check exists to catch.
   *
   * `internal` (not `private`) so [FailIfGestureNotDispatchedTest] can exercise this pure
   * boolean-check-and-throw logic directly, without instrumentation — mirrors [planActionClickRoute]'s
   * testability rationale.
   */
  internal fun failIfGestureNotDispatched(dispatched: Boolean, description: String) {
    if (!dispatched) {
      error(
        "Gesture dispatch failed or was cancelled ($description) — the accessibility service's " +
          "dispatchGesture() did not report completion within its timeout.",
      )
    }
  }

  // --- Text input ---

  /** Sets text on the focused editable node and waits for the UI to settle. */
  fun inputText(text: String) = dispatchAndAwaitSettleBlocking {
    TrailblazeAccessibilityService.inputText(text)
  }

  /**
   * Types text into an editable field, optionally naming the field first.
   *
   * With no selector this is [inputText] on whatever already holds input focus — the historical
   * path, unchanged. With a selector, [focusOnElement] settles which field takes the text before the
   * same [inputText] runs, so every downstream behavior (the `ACTION_SET_TEXT` fast path, the WebView
   * readback recovery, the keystroke-synthesis retry) is shared between the two shapes.
   *
   * The two shapes differ in what they do with [inputText]'s result. A selector-bearing action
   * throws when the text never landed: it named the field, so "focused it and typed nothing"
   * cannot be reported as success. So does `clearFirst`: it just emptied the field, so typing
   * nothing would pass a step that only erased. The plain no-selector path keeps discarding the
   * result — that is long-standing replay behavior across every trail on this driver, and flipping
   * it would turn a silent no-op into a failure for trails this change is supposed to leave alone.
   *
   * The focus race this discarded result used to hide is gone:
   * `TrailblazeAccessibilityService.inputText` now waits for a field to take focus, so an
   * `inputText` landing before a tapped Compose field is focused types instead of silently doing
   * nothing. No trail needs an `assertVisibleBySelector` focus barrier to get its text entered.
   */
  private fun executeInputText(action: AccessibilityAction.InputText): ExecutionResult {
    val nodeSelector = action.nodeSelector ?: run {
      if (action.clearFirst) clearFocusedText()
      if (!inputText(action.text) && action.clearFirst) {
        error(
          "Cleared the focused field but the text never landed in it: the field rejected both " +
            "ACTION_SET_TEXT and keystroke synthesis — see the preceding inputText log line.",
        )
      }
      if (action.hideKeyboardAfter) hideKeyboardAfterTyping(::hideKeyboard)
      return ExecutionResult()
    }
    val focused = focusOnElement(nodeSelector, action.timeoutMs)
    // After the focus, so the field emptied is the one the text lands in.
    if (action.clearFirst) clearFocusedText()
    if (!inputText(action.text)) {
      error(
        "Focused ${nodeSelector.description()} but the text never landed in it. The field took " +
          "input focus and then rejected both ACTION_SET_TEXT and keystroke synthesis — see the " +
          "preceding inputText log line for which recovery path gave up.",
      )
    }
    if (action.hideKeyboardAfter) hideKeyboardAfterTyping(::hideKeyboard)
    return focused
  }

  /**
   * Polls until [nodeSelector]'s field holds input focus, returning the center of the field the
   * text will land in for the action log.
   *
   * Each poll asks [planSelectorInputFocus]: an editable match is focused directly; a match that
   * isn't an editable field (a label, a row), or no match at all (a hint the focus just hid),
   * types into the editable field the preceding tap left focused. Every obstacle keeps polling
   * until [timeoutMs] and then throws with the last one observed — a field can resolve while a
   * transition still has it disabled, and focus can land a frame after the tap.
   */
  private fun focusOnElement(
    nodeSelector: TrailblazeNodeSelector,
    timeoutMs: Long,
  ): ExecutionResult {
    val startTime = Clock.System.now().toEpochMilliseconds()
    var lastObstacle = "no element matched the selector"
    while (Clock.System.now().toEpochMilliseconds() - startTime < timeoutMs) {
      val capture = captureAccessibilityTree()
      val root = capture.accessibilityNode?.toTrailblazeNode()
      val resolved = root?.let {
        when (val result = resolveSelectorWithFallback(it, nodeSelector)) {
          is TrailblazeNodeSelectorResolver.ResolveResult.SingleMatch -> result.node
          is TrailblazeNodeSelectorResolver.ResolveResult.MultipleMatches ->
            pickPreferredMatch(result.nodes)
          is TrailblazeNodeSelectorResolver.ResolveResult.NoMatch -> null
        }
      }
      val center = resolved?.centerPoint()
      when (val plan = planSelectorInputFocus(resolved, root, capture.isAccessibilityNodeComplete)) {
        is FocusPlan.AlreadyFocused -> {
          Console.log("[input-focus] ${nodeSelector.description()} already holds input focus")
          return ExecutionResult(resolvedX = center?.first, resolvedY = center?.second)
        }
        is FocusPlan.DispatchActionFocus -> {
          val dispatched = dispatchAndAwaitSettleBlocking(looksUpItsTargetFirst = true) {
            TrailblazeAccessibilityService.focusByActionFocusOnBounds(
              plan.bounds.toAndroidRect(),
              plan.className,
              plan.resourceId,
            )
          }
          if (dispatched) {
            Console.log("[input-focus] ACTION_FOCUS dispatched on ${nodeSelector.description()}")
            return ExecutionResult(resolvedX = center?.first, resolvedY = center?.second)
          }
          lastObstacle =
            "no live editable node answered ACTION_FOCUS at the resolved identity " +
            "(bounds=${plan.bounds} className=${plan.className} resourceId=${plan.resourceId})"
        }
        is FocusPlan.FocusedByTap -> {
          val detail = plan.field.driverDetail as? DriverNodeDetail.AndroidAccessibility
          Console.log(
            "[input-focus] ${nodeSelector.description()}: ${plan.because}; typing into the field " +
              "the tap focused (className=${detail?.className} resourceId=${detail?.resourceId})",
          )
          val fieldCenter = plan.field.centerPoint()
          return ExecutionResult(resolvedX = fieldCenter?.first, resolvedY = fieldCenter?.second)
        }
        is FocusPlan.Declined -> lastObstacle = plan.reason
      }
      Thread.sleep(POLL_INTERVAL_MS)
    }
    error(
      "Cannot type into ${nodeSelector.description()}: $lastObstacle (gave up after " +
        "${timeoutMs}ms). Name the editable field, or something whose tap focuses one.",
    )
  }

  /**
   * Empties the focused editable field and waits for the UI to settle, throwing when the field
   * still holds text: `clearFirst` asked for it to hold only the new text, and typing onto what's
   * left would pass a step whose field reads wrong.
   */
  private fun clearFocusedText() {
    val cleared = dispatchAndAwaitSettleBlocking { TrailblazeAccessibilityService.clearFocusedText() }
    if (!cleared) {
      error(
        "Could not clear the focused text field: there was none, it still holds text, or its " +
          "value can't be read to confirm it is empty — see the preceding clearFocusedText log line.",
      )
    }
  }

  /** Erases characters from the focused editable node and waits for the UI to settle. */
  fun eraseText(charactersToErase: Int) = dispatchAndAwaitSettleBlocking {
    TrailblazeAccessibilityService.eraseText(charactersToErase)
  }

  // --- Navigation ---

  /** Presses the back button via accessibility global action and waits for settle. */
  fun pressBack() = dispatchAndAwaitSettleBlocking {
    TrailblazeAccessibilityService.pressBack()
  }

  /** Presses the home button via accessibility global action and waits for settle. */
  fun pressHome() = dispatchAndAwaitSettleBlocking {
    TrailblazeAccessibilityService.pressHome()
  }

  // --- App lifecycle ---

  /**
   * Launches an app via the accessibility service's Context.
   *
   * Uses [TrailblazeAccessibilityService.launchApp] which starts the app with
   * [Intent.FLAG_ACTIVITY_CLEAR_TASK] for a fresh UI start. Shell commands like
   * `pm clear` and `am force-stop` require shell-level permissions that aren't
   * available from the instrumentation app process, so we rely on intent flags instead.
   */
  private fun executeLaunchApp(action: AccessibilityAction.LaunchApp) = dispatchAndAwaitSettleBlocking {
    Console.log("Launching ${action.appId} via Context.startActivity()")
    TrailblazeAccessibilityService.launchApp(action.appId)
  }

  // --- Clipboard ---

  /**
   * Resolves an element via [TrailblazeNodeSelector], reads its text, and sets the clipboard.
   * Mirrors Maestro Orchestra's [CopyTextFromCommand] behavior.
   */
  private fun executeCopyTextFrom(action: AccessibilityAction.CopyTextFrom): ExecutionResult {
    val startTime = Clock.System.now().toEpochMilliseconds()
    while (Clock.System.now().toEpochMilliseconds() - startTime < action.timeoutMs) {
      val tree = getAccessibilityTree()
      if (tree != null) {
        val result = resolveSelectorWithFallback(tree.toTrailblazeNode(), action.nodeSelector)
        when (result) {
          is TrailblazeNodeSelectorResolver.ResolveResult.SingleMatch -> {
            return copyTextAndSetClipboard(result.node, action.nodeSelector)
          }
          is TrailblazeNodeSelectorResolver.ResolveResult.MultipleMatches -> {
            return copyTextAndSetClipboard(pickPreferredMatch(result.nodes), action.nodeSelector)
          }
          is TrailblazeNodeSelectorResolver.ResolveResult.NoMatch -> { /* keep polling */ }
        }
      }
      Thread.sleep(POLL_INTERVAL_MS)
    }
    error("Copy text failed: ${action.nodeSelector.description()} not found within ${action.timeoutMs}ms")
  }

  private fun copyTextAndSetClipboard(
    node: TrailblazeNode,
    selector: TrailblazeNodeSelector,
  ): ExecutionResult {
    val detail = node.driverDetail as? DriverNodeDetail.AndroidAccessibility
    // Match Maestro Orchestra's resolveText() priority: text > hintText > contentDescription
    val text = detail?.text ?: detail?.hintText ?: detail?.contentDescription
      ?: error("Element matched but has no text: ${selector.description()}")
    TrailblazeAccessibilityService.setClipboard(text)
    Console.log("Copied text \"$text\" to clipboard from ${selector.description()}")
    val center = node.centerPoint()
    return ExecutionResult(resolvedX = center?.first, resolvedY = center?.second)
  }

  // --- Links ---

  /** Opens a URL via Intent.ACTION_VIEW, matching the retired UiAutomator driver's openLink(). */
  private fun executeOpenLink(action: AccessibilityAction.OpenLink) = dispatchAndAwaitSettleBlocking {
    withInstrumentation {
      val intent = Intent(Intent.ACTION_VIEW, Uri.parse(action.link)).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        addCategory(Intent.CATEGORY_BROWSABLE)
      }
      context.startActivity(intent)
    }
  }

  // --- Airplane mode ---

  /**
   * Matches the retired UiAutomator driver's setAirplaneMode(). The radios and the enable/disable
   * polarity both come from
   * [NetworkConnectionTrailblazeTool.maestroSetAirplaneModeRadioCommands], so every Android
   * driver switches the same set. That is the radios-off stand-in, not real airplane mode — see
   * that driver's override for why this surface keeps the stand-in even though the
   * `mobile_networkConnection` tool no longer does.
   *
   * Whether a radio actually switched is not checked, matching this driver's long-standing
   * behavior. `svc` exits 0 either way and what it PRINTS does not answer the question — on API 36
   * `svc bluetooth` prints "disable: Success" on the happy path — so the only real check is reading
   * [NetworkConnectionTrailblazeTool.AndroidRadio.stateSetting] back, as the `mobile_networkConnection`
   * tool does. Adding that poll here would make every toggle on the driver the fleet replays on wait out
   * a radio that did not move, which is a fleet-wide behavior change and not this one.
   */
  private fun executeSetAirplaneMode(enabled: Boolean) {
    NetworkConnectionTrailblazeTool.maestroSetAirplaneModeRadioCommands(enabled).forEach { (_, command) ->
      AdbCommandUtil.execShellCommand(command)
    }
  }

  // --- Scroll until visible ---

  /**
   * Scrolls in [direction] until the element matching [nodeSelector] is visible or timeout.
   * Matches Maestro Orchestra's scrollUntilVisible() behavior.
   */
  private fun executeScrollUntilVisible(action: AccessibilityAction.ScrollUntilVisible): ExecutionResult {
    val (screenWidth, screenHeight) = getScreenDimensions()
    val startTime = Clock.System.now().toEpochMilliseconds()

    while (Clock.System.now().toEpochMilliseconds() - startTime < action.timeoutMs) {
      resolveVisibleTarget(action.nodeSelector)?.let {
        return it
      }
      // action.direction carries *scroll* semantics (what the trail author wrote and what the
      // progress log reports); executeSwipeDirection takes *finger* semantics. Invert here,
      // exactly where Maestro Orchestra does (scrollUntilVisible → direction.toSwipeDirection()).
      executeSwipeDirection(
        scrollToSwipeDirection(action.direction),
        screenWidth,
        screenHeight,
        action.scrollDurationMs,
      )
    }
    // Terminal check: the loop re-tests the deadline before resolving, so a target revealed by
    // the final swipe would otherwise read as a failure.
    resolveVisibleTarget(action.nodeSelector)?.let {
      return it
    }
    error("Scroll until visible failed: ${action.nodeSelector.description()} not found within ${action.timeoutMs}ms")
  }

  /** One resolve pass for [executeScrollUntilVisible]: the target's center, or null if unmatched. */
  private fun resolveVisibleTarget(nodeSelector: TrailblazeNodeSelector): ExecutionResult? {
    val tree = getAccessibilityTree() ?: return null
    return when (val result = resolveSelectorWithFallback(tree.toTrailblazeNode(), nodeSelector)) {
      is TrailblazeNodeSelectorResolver.ResolveResult.SingleMatch -> {
        val center = result.node.centerPoint()
        ExecutionResult(resolvedX = center?.first, resolvedY = center?.second)
      }
      is TrailblazeNodeSelectorResolver.ResolveResult.MultipleMatches -> {
        val center = pickPreferredMatch(result.nodes).centerPoint()
        ExecutionResult(resolvedX = center?.first, resolvedY = center?.second)
      }
      is TrailblazeNodeSelectorResolver.ResolveResult.NoMatch -> null
    }
  }

  // --- Keyboard ---

  /**
   * Dismisses the soft IME via [TrailblazeAccessibilityService.hideKeyboard], which uses
   * `SHOW_MODE_HIDDEN` and only falls back to GLOBAL_ACTION_BACK when the IMF rejects that.
   * The dispatch step is fatal on failure — that means the accessibility service rejected
   * the BACK fallback, which is real framework misuse.
   *
   * The post-check (waiting for the IME window to actually leave) is best-effort: on the
   * BACK fallback a Compose `BackHandler` registered on a modal can consume BACK before the
   * IME framework sees it, and the IME stays up. The framework asked for a hide and did everything it
   * can. Log a warning and return — the caller decides what to do next. The downstream
   * safety net for this is [executeTapOnElement]'s pre-tap IME-occlusion check, which
   * catches the silent-mis-tap case at the actual point of impact (the tap), not at the
   * housekeeping that came before it.
   */
  fun hideKeyboard() {
    dismissKeyboard()
  }

  /** [hideKeyboard], returning whether a dismissal was sent (false: no keyboard was drawn). */
  private fun dismissKeyboard(): Boolean = TrailblazeTracer.traceDetail("hideKeyboard", DRIVER_TRACE_CAT) {
      when (dispatchAndAwaitSettleBlocking { TrailblazeAccessibilityService.hideKeyboard() }) {
        // No keyboard on screen: skip the post-check, whose dumpsys gate would report a
        // hardware-keyboard image's IME as still shown.
        HideKeyboardOutcome.NOTHING_TO_DISMISS -> return@traceDetail false
        HideKeyboardOutcome.REJECTED ->
          error("hideKeyboard failed: GLOBAL_ACTION_BACK was rejected by the accessibility service")
        HideKeyboardOutcome.DISMISSAL_SENT -> Unit
      }
      // Post-check polls the cheap in-process windows enumeration for fast-fail, then
      // gates the final answer on the authoritative `dumpsys input_method` signal —
      // closes both the dismissal-animation race (enumeration stale right after BACK)
      // and the windows-null bypass (getServiceWindows() returning null under
      // FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES would otherwise let a stuck keyboard
      // pass the post-check). See `waitForImeDismissed` for the full rationale.
      if (!TrailblazeAccessibilityService.waitForImeDismissed(timeoutMs = HIDE_KEYBOARD_POST_CHECK_TIMEOUT_MS)) {
        Console.log(
          "[hideKeyboard] IME window still present after dismissal attempt — proceeding. " +
            "If a subsequent tap target falls inside the IME's window bounds, the pre-tap " +
            "occlusion check will fail there with a clear error.",
        )
      }
      true
    }

  /** Returns true if an editable field is currently focused. */
  fun isKeyboardVisible(): Boolean = TrailblazeAccessibilityService.isKeyboardVisible()

  // --- Device info ---

  /** Returns screen dimensions as (width, height) in pixels. */
  fun getScreenDimensions(): Pair<Int, Int> = TrailblazeAccessibilityService.getScreenDimensions()

  // --- Accessibility tree ---

  /**
   * Captures the current accessibility tree as a high-fidelity [AccessibilityNode] model.
   * This bypasses Maestro's `TreeNode` and captures the full richness of `AccessibilityNodeInfo`.
   */
  fun getAccessibilityTree(): AccessibilityNode? = captureAccessibilityTree().accessibilityNode

  /**
   * [getAccessibilityTree] with the capture's completeness attached. Loops that look FOR an
   * element only need the node; a loop that wants to prove an element is NOT there must also know
   * whether the capture dropped any node fetches, because a tree missing a subtree cannot prove
   * anything about what that subtree held — see [AbsenceConfirmation].
   */
  fun captureAccessibilityTree(): TrailblazeAccessibilityService.Companion.MergedScreenTrees =
    // Spanned because this is what a poll loop pays per iteration: every `executeTapOnElement` /
    // `executeAssertVisible` / `focusOnElement` pass re-captures the whole tree, so a step that
    // spends seconds waiting for a selector spends them here.
    TrailblazeTracer.traceDetail("getAccessibilityTree", DRIVER_TRACE_CAT) {
      captureScreenTrees()
    }

  /**
   * Resolves a [TrailblazeNodeSelector] against the live accessibility tree, filtered-first with
   * an unfiltered fallback — see [resolveImportantForAccessibilityFirst], which
   * `trailblaze selector match` shares so a capture answers the way the device does.
   */
  private fun resolveSelectorWithFallback(
    baseTree: TrailblazeNode,
    selector: TrailblazeNodeSelector,
  ): TrailblazeNodeSelectorResolver.ResolveResult = TrailblazeTracer.traceDetail(
    name = "resolveSelector",
    cat = DRIVER_TRACE_CAT,
    // `description()` builds a string, so it is only paid when the span is actually recorded.
    // Which selector a five-second poll was chasing is the first thing you want from the profile.
    args = if (TrailblazeTracer.isVerbose) mapOf("selector" to selector.description()) else emptyMap(),
  ) {
    resolveImportantForAccessibilityFirst(baseTree, selector, templateContext)
  }

  // --- Private helpers ---

  /**
   * Pre-tap safety net for the case where the soft IME refused to dismiss (e.g. a Compose
   * modal that consumes BACK before the IME framework sees it). If the resolved tap
   * coordinate falls inside the live IME window's screen bounds, dispatching the tap there
   * would land the touch on the keyboard instead of the intended target — the silent
   * mis-tap codex correctly worried about when we made [hideKeyboard]'s post-check
   * non-fatal.
   *
   * Two layers of detection:
   * 1. `imeWindowBoundsInScreen()` gives us the IME's bounds when accessibility window
   *    enumeration is healthy. We do a precise contains-point check.
   * 2. When `imeWindowBoundsInScreen()` returns null because window enumeration is
   *    degraded (some accessibility-service flag combinations leak null windows lists),
   *    we fall back to `isImeShownAuthoritative()` (dumpsys): the IME is up but unmeasurable.
   *    That case is treated as occluded *unless* the screen is taller than it is wide and the
   *    point sits above the tallest a bottom-docked keyboard could reach — see
   *    `highestPossibleImeTop`. Clearing a tap that way is logged, because it is the one path
   *    that dispatches a touch the previous behavior would have refused.
   *
   * On detection, try one more dismissal, then re-check. If still occluded (or still
   * indeterminate-but-shown), fail loudly with a message that names the target and the
   * coordinate. That's the actual product failure ("the framework can't reach this
   * target because the keyboard won't get out of the way") surfaced at the point where
   * it actually matters.
   *
   * When no IME signal exists at all (the common case), this is a no-op.
   *
   * [retryDismissal] `false` (a step that set `hideKeyboardBefore: false`) skips the retry and
   * fails at once: that step kept the keyboard up because closing it moves the screen, so
   * dismissing it here would tap at coordinates resolved before the move.
   */
  private fun failIfTapPointOccludedByIme(
    x: Int,
    y: Int,
    targetDescription: String,
    retryDismissal: Boolean = true,
  ) = failIfTapPointOccludedByIme(
    x = x,
    y = y,
    targetDescription = targetDescription,
    retryDismissal = retryDismissal,
    occlusionSignal = { px, py -> imeOcclusionSignal(px, py) },
    dismiss = { dismissKeyboard() },
  )

  /** [failIfTapPointOccludedByIme] with the IME probe and the dismissal injected, for tests. */
  internal fun failIfTapPointOccludedByIme(
    x: Int,
    y: Int,
    targetDescription: String,
    retryDismissal: Boolean,
    occlusionSignal: (x: Int, y: Int) -> String?,
    dismiss: () -> Boolean,
  ) {
    val firstSignal = occlusionSignal(x, y)
    if (firstSignal == null) return
    if (!retryDismissal) {
      error(
        "Tap target '$targetDescription' at ($x, $y) is occluded by the soft IME " +
          "($firstSignal), and the step set hideKeyboardBefore=false, so the keyboard is " +
          "left up. Tap would land on the keyboard instead of the intended target.",
      )
    }
    Console.log(
      "[ime-occlusion] resolved tap target ($x, $y) is occluded by the IME ($firstSignal) " +
        "— re-attempting dismissal before failing.",
    )
    val dismissalSent = try {
      dismiss()
    } catch (e: Exception) {
      // Even GLOBAL_ACTION_BACK refused — propagate so caller sees the real reason.
      error(
        "Tap target '$targetDescription' at ($x, $y) is occluded by the soft IME " +
          "($firstSignal), and the accessibility service refused GLOBAL_ACTION_BACK: ${e.message}",
      )
    }
    val secondSignal = occlusionSignal(x, y)
    if (secondSignal != null) {
      val likelyCause = if (dismissalSent) {
        "a modal screen whose BackHandler consumes GLOBAL_ACTION_BACK before the IME " +
          "framework sees it"
      } else {
        "no BACK was sent, because the keyboard window draws nothing, yet `dumpsys " +
          "input_method` reports the IME shown"
      }
      error(
        "Tap target '$targetDescription' at ($x, $y) is occluded by the soft IME " +
          "($secondSignal), which would not dismiss. Tap would land on the keyboard " +
          "instead of the intended target. (Likely cause: $likelyCause.)",
      )
    }
    Console.log(
      "[ime-occlusion] retry-dismiss cleared the keyboard; resuming tap dispatch.",
    )
  }

  /**
   * Returns a non-null description of the occlusion signal when (x, y) is occluded by the
   * IME, or null when the tap point is clear. Combines the precise window-bounds check
   * (when available) with the authoritative dumpsys fallback (for the degraded-windows
   * case codex correctly flagged).
   */
  private fun imeOcclusionSignal(x: Int, y: Int): String? {
    val lookup = TrailblazeAccessibilityService.lookupImeWindow()
    val rect = (lookup as? ImeWindowLookup.Found)?.bounds
    val imeBounds = rect?.let { TrailblazeNode.Bounds(it.left, it.top, it.right, it.bottom) }
    // dumpsys is a ~300ms shell exec; pay it only when the windows list could not answer at
    // all, not whenever the keyboard happens to be down.
    // An Undrawn IME window keeps the conservative dumpsys answer here: it may be a keyboard
    // mid-layout that is about to cover the point.
    val imeShownAuthoritative =
      (lookup is ImeWindowLookup.Unavailable || lookup is ImeWindowLookup.Undrawn) &&
        TrailblazeAccessibilityService.isImeShownAuthoritative()
    // Only the unmeasurable-but-shown branch consults the screen size, to rule out a tap the
    // bottom-docked keyboard cannot reach — so only read the display in that case rather than on
    // every tap. Null on failure rather than a guessed size, which keeps the conservative answer.
    val screenSize = if (imeShownAuthoritative) {
      runCatching { getScreenDimensions() }
        .onFailure {
          Console.log(
            "[ime-occlusion] screen size unavailable (${it.message}) — keeping the conservative " +
              "answer, so a reachable tap may be refused.",
          )
        }
        .getOrNull()
    } else {
      null
    }
    val signal = imeOcclusionSignal(
      imeBounds = imeBounds,
      imeShownAuthoritative = imeShownAuthoritative,
      x = x,
      y = y,
      screenWidth = screenSize?.first,
      screenHeight = screenSize?.second,
    )
    // The one path that newly dispatches a touch the previous behavior refused. Logged with the
    // inputs the decision rested on, because nothing downstream records that the keyboard was up
    // at all — without this, a mis-tap caused by too loose a bound is not diagnosable after the
    // fact.
    if (signal == null && imeShownAuthoritative && screenSize != null) {
      Console.log(
        "[ime-occlusion] IME reported up but unmeasurable; ($x, $y) cleared as out of reach of a " +
          "bottom-docked keyboard on a ${screenSize.first}x${screenSize.second} screen.",
      )
    }
    return signal
  }

  /**
   * Reports — without changing tap behavior — when the resolved tap point is covered by
   * something drawn on top of the intended target, naming the occluder.
   *
   * This is the generalization of [failIfTapPointOccludedByIme]: that check only ever asks "is
   * the *keyboard* here?", so an in-app overlay (snackbar, banner, bottom-sheet scrim) that
   * absorbs the tap passes it and the tap is reported successful while nothing happens on
   * screen. [assessTapOcclusion] asks the general question against the same tree the selector
   * just resolved against.
   *
   * Warn-only by design for its first cycle: the paint-order heuristic it relies on cannot be
   * validated against any platform signal (see [assessTapOcclusion]), so this earns its
   * fail-vs-warn decision from a nightly's worth of labelled fires rather than from reasoning.
   * Every fire that is followed by a passing step is a false positive; every one followed by a
   * failing step is a true positive.
   *
   * Called before route selection, so it covers both the ACTION_CLICK and gesture paths.
   */
  private fun warnIfTapPointOccluded(
    root: TrailblazeNode,
    target: TrailblazeNode,
    x: Int,
    y: Int,
    targetDescription: String,
  ) {
    // Read per-dispatch (not cached at JVM start) so an oncall can silence a warn-flood on a
    // running daemon without a restart.
    if (envFlagEnabled("TRAILBLAZE_DISABLE_TAP_OCCLUSION_WARN")) return
    val verdict = assessTapOcclusion(root, target, x, y) ?: return
    Console.log(
      "[tap-occlusion] tap target '$targetDescription' at ($x, $y) is covered by " +
        "${verdict.description} — the tap may land on the overlay instead of the target. " +
        "Reporting only; the tap is still being dispatched.",
    )
  }

  /**
   * Reports — without changing behavior — when a selector resolved onto a text input it never
   * asked for, naming the field the match came from.
   *
   * Applies to assertions as much as taps: `assertVisibleBySelector: Pizza` passes off a search
   * box still holding "pizza" with an empty cart, which is a false *success* rather than a
   * failure, so nothing downstream ever surfaces it.
   *
   * Takes the whole [TrailblazeNodeSelectorResolver.ResolveResult] because the ambiguous case is
   * only visible over the match set: when a bare-text selector hits both the search field and
   * the row beneath it, no single resolved node shows the collision.
   */
  private fun warnIfTargetTypeMismatch(
    selector: TrailblazeNodeSelector,
    result: TrailblazeNodeSelectorResolver.ResolveResult,
  ) {
    if (envFlagEnabled("TRAILBLAZE_DISABLE_TARGET_TYPE_WARN")) return
    val warning = when (result) {
      is TrailblazeNodeSelectorResolver.ResolveResult.SingleMatch ->
        TargetTypeGuard.assessUnrequestedTextInput(selector, result.node)
      is TrailblazeNodeSelectorResolver.ResolveResult.MultipleMatches ->
        TargetTypeGuard.assessAmbiguousTextInput(selector, result.nodes)
      is TrailblazeNodeSelectorResolver.ResolveResult.NoMatch -> null
    } ?: return
    Console.log("[tap-target-type] $warning")
  }

  /**
   * Resolves element via [TrailblazeNodeSelector] and taps on the matched element,
   * with fallback to recorded coordinates.
   */
  private fun executeTapOnElement(action: AccessibilityAction.TapOnElement): ExecutionResult {
    // Auto-dismiss keyboard before element resolution (once, not per-retry).
    // During recording playback, there's no LLM to insert hideKeyboard steps,
    // so the keyboard may obscure the target element after inputText.
    // A step can opt out: closing the IME can scroll a form back to its focused field, taking
    // the target off screen. `failIfTapPointOccludedByIme` below still fails a covered target,
    // without dismissing the keyboard either.
    if (isKeyboardVisible()) {
      if (action.hideKeyboardBefore) {
        Console.log("Auto-hiding keyboard before element resolution")
        hideKeyboard()
      } else {
        Console.log("Keyboard is visible; leaving it up (hideKeyboardBefore=false)")
      }
    }

    // --- Poll for element match (mirrors executeAssertVisible pattern) ---
    val startTime = Clock.System.now().toEpochMilliseconds()
    while (Clock.System.now().toEpochMilliseconds() - startTime < action.timeoutMs) {
      val tree = getAccessibilityTree()
      if (tree != null) {
        // Captured fresh each iteration, so the occlusion hit-test below sees the screen as it
        // is at dispatch time. That matters for animating overlays: the snackbar in the
        // motivating repro slid into place over ~3s, so a cached or pre-animation tree would
        // measure it in the wrong position.
        val unfilteredTree = tree.toTrailblazeNode()
        val result = resolveSelectorWithFallback(unfilteredTree, action.nodeSelector)
        // Once per tap, not once per poll: every branch below that resolves a node returns, and
        // the NoMatch case the loop retries on is not reported.
        warnIfTargetTypeMismatch(action.nodeSelector, result)
        when (result) {
          is TrailblazeNodeSelectorResolver.ResolveResult.SingleMatch -> {
            val center = result.node.centerPoint()
              ?: error("Element matched but has no bounds: ${action.nodeSelector.description()}")
            Console.log("Resolved via TrailblazeNode: ${action.nodeSelector.description()} at (${center.first}, ${center.second})")
            failIfTapPointOccludedByIme(
              center.first, center.second, action.nodeSelector.description(), action.hideKeyboardBefore,
            )
            // Against the unfiltered tree: `filterImportantForAccessibility` promotes children of
            // dropped nodes up, collapsing parent/child pairs into siblings, which would weaken
            // the ancestor/descendant exclusion exactly where the tree is most collapsed.
            warnIfTapPointOccluded(
              unfilteredTree, result.node, center.first, center.second, action.nodeSelector.description(),
            )
            val route =
              tapOrLongPressOnResolvedNode(
                result.node, center.first, center.second, action.longPress, action.tapRoute,
              )
            return ExecutionResult(
              resolvedX = center.first,
              resolvedY = center.second,
              dispatchRoute = route,
            )
          }
          is TrailblazeNodeSelectorResolver.ResolveResult.MultipleMatches -> {
            val chosen = pickPreferredMatch(result.nodes)
            val center = chosen.centerPoint()
              ?: error("Matched element has no bounds: ${action.nodeSelector.description()}")
            Console.log(
              "TrailblazeNode selector matched ${result.nodes.size} elements, using preferred (visible) match at (${center.first}, ${center.second})"
            )
            failIfTapPointOccludedByIme(
              center.first, center.second, action.nodeSelector.description(), action.hideKeyboardBefore,
            )
            warnIfTapPointOccluded(
              unfilteredTree, chosen, center.first, center.second, action.nodeSelector.description(),
            )
            val route =
              tapOrLongPressOnResolvedNode(
                chosen, center.first, center.second, action.longPress, action.tapRoute,
              )
            return ExecutionResult(
              resolvedX = center.first,
              resolvedY = center.second,
              dispatchRoute = route,
            )
          }
          is TrailblazeNodeSelectorResolver.ResolveResult.NoMatch -> {
            // Element not found yet, will retry after sleep
          }
        }
      }
      // Brief pause to avoid busy-waiting while the UI updates. The accessibility tree
      // is rebuilt each iteration, so polling too fast wastes CPU without benefit.
      Thread.sleep(POLL_INTERVAL_MS)
    }

    // --- Timeout exhausted ---
    Console.log(
      "TrailblazeNode selector found no match after ${action.timeoutMs}ms: ${action.nodeSelector.description()}"
    )

    return when (val outcome = planUnresolvedTapOutcome(action)) {
      is UnresolvedTapOutcome.TapRecordedCoordinates -> {
        // `[tap-route]`-prefixed for parity with the routing branches below, which is the
        // prefix the runtime docs tell a reader to grep to follow per-tap dispatch.
        Console.log(
          "[tap-route] ${outcome.route} — using recorded coordinates " +
            "(${outcome.x}, ${outcome.y}) for ${action.nodeSelector.description()}",
        )
        // Apply the same pre-tap occlusion check on the coordinate-fallback path that the
        // selector-resolved branches use. Without it, a recorded-coordinate tap on a
        // BackHandler-modal screen would silently land on the still-visible IME.
        failIfTapPointOccludedByIme(
          outcome.x,
          outcome.y,
          "fallback coordinates for ${action.nodeSelector.description()}",
          action.hideKeyboardBefore,
        )
        tapOrLongPress(outcome.x, outcome.y, action.longPress)
        ExecutionResult(
          resolvedX = outcome.x,
          resolvedY = outcome.y,
          dispatchRoute = outcome.route,
        )
      }

      UnresolvedTapOutcome.SkipOptional -> {
        // Maestro `optional: true` — selector wasn't found within the timeout and that's
        // expected for best-effort steps (e.g. dismissing a runtime permission dialog that
        // may or may not be present). Skip rather than fail.
        Console.log("Optional tap: skipping (no match within timeout)")
        ExecutionResult(resolvedX = null, resolvedY = null)
      }

      UnresolvedTapOutcome.Fail -> error(
        "Element not found for selector: ${action.nodeSelector.description()}. " +
          "No fallback coordinates available. " +
          "The element may not be visible on screen or the selector may need adjustment.",
      )
    }
  }

  private fun tapOrLongPress(x: Int, y: Int, longPress: Boolean) {
    // `tap`/`longPress` already fail loudly (via `failIfGestureNotDispatched`) when the
    // accessibility service's `dispatchGesture()` was cancelled or timed out, so this stays a
    // plain pass-through.
    if (longPress) longPress(x, y) else tap(x, y)
  }

  /**
   * Selector-resolved tap dispatch: prefers `ACTION_CLICK` on the live accessibility node
   * matching [resolvedNode]'s identity when [planActionClickRoute] returns a plan, otherwise
   * falls back to coordinate gesture dispatch. Long-press always uses the gesture path.
   *
   * Scoped here (not on raw [tap]) so coordinate-only taps (`AccessibilityAction.Tap`,
   * `TapRelative`) keep physical-touch semantics where they matter — EditText caret
   * placement, custom touch regions, IME keys under non-application overlays, etc. The
   * routing decision uses the same node the selector resolution chose, keeping it aligned
   * with the rest of Trailblaze's hit-test / `resolveFromTap` machinery (no z-order or
   * deepest-clickable heuristic divergence).
   */
  private fun tapOrLongPressOnResolvedNode(
    resolvedNode: TrailblazeNode,
    centerX: Int,
    centerY: Int,
    longPress: Boolean,
    tapRoute: TapRouteOverride?,
  ): TapDispatchRoute {
    if (actionClickRouteDisabled()) {
      Console.log("[tap-route] kill-switch set, using gesture at ($centerX,$centerY)")
      tapOrLongPress(centerX, centerY, longPress)
      return TapDispatchRoute.GESTURE
    }
    planTextLinkClickRoute(resolvedNode, longPress, tapRoute)?.let { linkText ->
      return dispatchAndAwaitSettleBlocking(looksUpItsTargetFirst = true) {
        if (TrailblazeAccessibilityService.clickTextLinkSpan(linkText, centerX, centerY)) {
          Console.log("[tap-route] link-span click dispatched for \"$linkText\"")
          TapDispatchRoute.TEXT_LINK_SPAN
        } else {
          // Live tree no longer carries a matching span (tree mutated between resolve and
          // dispatch, or the span didn't survive the IPC parceling). Gesture at the synthetic
          // child's own bounds center — dispatched directly (not via `tap()`) so it shares
          // the span attempt's single settle-wait, mirroring the ACTION_CLICK miss path.
          Console.log(
            "[tap-route] link-span lookup miss for \"$linkText\", gesture fallback at ($centerX,$centerY)",
          )
          failIfGestureNotDispatched(
            TrailblazeAccessibilityService.tap(centerX, centerY),
            "gesture-fallback tap at ($centerX, $centerY) after a link-span lookup miss",
          )
          TapDispatchRoute.GESTURE_AFTER_TEXT_LINK_SPAN_MISS
        }
      }
    }
    val plan = planActionClickRoute(resolvedNode, longPress, tapRoute)
    if (plan == null) {
      // Surface the gate-relevant fields of the resolved node so an oncall debugging
      // "why did this tap go via gesture?" can map each value to the matching condition
      // in `planActionClickRoute`'s kdoc without re-running the session. The 7-condition
      // gate makes a generic "declined" message uninformative.
      val why = if (tapRoute == TapRouteOverride.GESTURE) {
        "recording pinned gesture"
      } else {
        "gate declined ACTION_CLICK"
      }
      Console.log(
        "[tap-route] gesture at ($centerX,$centerY) — $why " +
          "(${describeNodeForRouteLog(resolvedNode, longPress, tapRoute)})",
      )
      tapOrLongPress(centerX, centerY, longPress)
      return TapDispatchRoute.GESTURE
    }
    return dispatchAndAwaitSettleBlocking(looksUpItsTargetFirst = true) {
      val dispatched = TrailblazeAccessibilityService.tapByActionClickOnBounds(
        plan.bounds.toAndroidRect(),
        plan.className,
        plan.resourceId,
      )
      if (dispatched) {
        Console.log("[tap-route] ACTION_CLICK dispatched on ${plan.className ?: "<no-class>"}")
        TapDispatchRoute.ACTION_CLICK
      } else {
        // Live tree didn't carry a node matching the resolved identity (tree mutated between
        // resolve and dispatch, or node no longer advertises ACTION_CLICK). Fall back to the
        // gesture path at the resolved coordinate.
        Console.log(
          "[tap-route] ACTION_CLICK lookup miss for ${plan.className ?: "<no-class>"}, " +
            "gesture fallback at ($centerX,$centerY)",
        )
        // Dispatched directly (not via the `tap()` wrapper) so this shares the ACTION_CLICK
        // attempt's single settle-wait rather than paying a second one. Still routes through
        // `failIfGestureNotDispatched` so a cancelled/timed-out fallback gesture fails loudly
        // instead of silently reporting success with zero device effect.
        failIfGestureNotDispatched(
          TrailblazeAccessibilityService.tap(centerX, centerY),
          "gesture-fallback tap at ($centerX, $centerY) after an ACTION_CLICK lookup miss",
        )
        TapDispatchRoute.GESTURE_AFTER_ACTION_CLICK_MISS
      }
    }
  }

  private fun actionClickRouteDisabled(): Boolean =
    // Kill-switch for the ACTION_CLICK route: forces every selector-resolved tap back to the
    // gesture path. Read on every dispatch (not cached) so an oncall can flip it via env on a
    // running daemon without a restart.
    envFlagEnabled("TRAILBLAZE_DISABLE_ACTION_CLICK_ROUTE")

  /** Asserts an element matching the selector is visible, polling until timeout. */
  private fun executeAssertVisible(action: AccessibilityAction.AssertVisible): ExecutionResult {
    val startTime = Clock.System.now().toEpochMilliseconds()
    var lastTree: TrailblazeNode? = null
    while (Clock.System.now().toEpochMilliseconds() - startTime < action.timeoutMs) {
      val tree = getAccessibilityTree()?.toTrailblazeNode()
      if (tree != null) {
        lastTree = tree
        val result = resolveSelectorWithFallback(tree, action.nodeSelector)
        warnIfTargetTypeMismatch(action.nodeSelector, result)
        when (result) {
          is TrailblazeNodeSelectorResolver.ResolveResult.SingleMatch -> {
            val center = result.node.centerPoint()
            return ExecutionResult(resolvedX = center?.first, resolvedY = center?.second)
          }
          is TrailblazeNodeSelectorResolver.ResolveResult.MultipleMatches -> {
            val center = pickPreferredMatch(result.nodes).centerPoint()
            return ExecutionResult(resolvedX = center?.first, resolvedY = center?.second)
          }
          is TrailblazeNodeSelectorResolver.ResolveResult.NoMatch -> { /* keep polling */ }
        }
      }
      // Brief pause to avoid busy-waiting while the UI updates.
      Thread.sleep(POLL_INTERVAL_MS)
    }
    val hiddenOnly = lastTree?.let { hiddenOnlyMatchFailure(it, action.nodeSelector) }
    error("Assert visible failed: ${action.nodeSelector.description()} ${hiddenOnly ?: "not found within ${action.timeoutMs}ms"}")
  }

  /**
   * Why an `isVisibleToUser: true` selector failed when dropping that predicate would match, or
   * null. Android can mark on-screen Compose content inside an `AndroidViewHolder` hidden.
   */
  private fun hiddenOnlyMatchFailure(tree: TrailblazeNode, selector: TrailblazeNodeSelector): String? {
    val match = selector.androidAccessibility?.takeIf { it.isVisibleToUser == true } ?: return null
    val relaxed = selector.copy(androidAccessibility = match.copy(isVisibleToUser = null))
    val hidden = when (val result = TrailblazeNodeSelectorResolver.resolve(tree, relaxed, templateContext)) {
      is TrailblazeNodeSelectorResolver.ResolveResult.NoMatch -> return null
      is TrailblazeNodeSelectorResolver.ResolveResult.SingleMatch -> listOf(result.node)
      is TrailblazeNodeSelectorResolver.ResolveResult.MultipleMatches -> result.nodes
    }
    val underInteropHolder = tree.aggregate()
      .filter { (it.driverDetail as? DriverNodeDetail.AndroidAccessibility)?.className?.startsWith(COMPOSE_INTEROP_PACKAGE) == true }
      .any { holder -> holder.children.any { child -> child.aggregate().any { node -> hidden.any { it === node } } } }
    val failure = "matched only elements Android marks hidden (isVisibleToUser=false)"
    return if (underInteropHolder) {
      "$failure. They sit inside a Compose AndroidViewHolder, where Android can mark on-screen content " +
        "hidden: if the screenshot shows the element, drop `isVisibleToUser: true` from the selector"
    } else {
      failure
    }
  }

  /**
   * Asserts no element matching the selector is visible.
   *
   * Absence is only concluded from an accessibility tree that is COMPLETE — every node the app
   * advertised to THAT walk was fetched; a drop in the sibling Maestro walk, which this check
   * never reads, does not count — and only once
   * [AbsenceConfirmation.DEFAULT_CONFIRMATIONS_REQUIRED] consecutive
   * such captures lack the element. A capture that dropped node fetches (the app's main thread
   * was blocked, so fetches timed out and came back null) is missing part of the screen and says
   * nothing about whether the element is on it; the old single-poll release accepted exactly such
   * a tree as "gone" while a loading screen was still up. When the deadline lands mid-streak the
   * loop takes the one confirming poll it is owed rather than failing on evidence that all says
   * "gone".
   * Recovered trees also retain off-screen nodes. Only a matched target that is visible to the
   * user disproves absence; nonempty clipped bounds alone do not make a hidden control visible.
   */
  private fun executeAssertNotVisible(action: AccessibilityAction.AssertNotVisible): ExecutionResult {
    val (screenWidth, screenHeight) = getScreenDimensions()
    val confirmation = AbsenceConfirmation()
    val startTime = Clock.System.now().toEpochMilliseconds()
    var partialCapturesLogged = 0
    while (Clock.System.now().toEpochMilliseconds() - startTime < action.timeoutMs || confirmation.awaitingConfirmation) {
      val capture = captureAccessibilityTree()
      val tree = capture.accessibilityNode
      val observation = when {
        tree == null -> AbsenceConfirmation.Observation.NO_TREE
        hasVisibleAccessibilityMatch(tree.toTrailblazeNode(), action.nodeSelector, templateContext) ->
          AbsenceConfirmation.Observation.PRESENT
        // The projection this check actually read, not the capture as a whole: the Maestro walk
        // can lose a child the accessibility walk got, and a tree that is whole says what it says
        // regardless of what a sibling walk of the same roots managed to fetch.
        capture.isAccessibilityNodeComplete -> AbsenceConfirmation.Observation.ABSENT_IN_COMPLETE_CAPTURE
        else -> AbsenceConfirmation.Observation.ABSENT_IN_PARTIAL_CAPTURE
      }
      if (observation == AbsenceConfirmation.Observation.ABSENT_IN_PARTIAL_CAPTURE && partialCapturesLogged++ < 3) {
        // Say why the check is holding, but not once per 100ms poll for the whole stall.
        Console.log(
          "[assert-not-visible] ${action.nodeSelector.description()} absent from a PARTIAL capture " +
            "(${capture.droppedFetchesForAccessibilityNode} node fetch(es) dropped) — " +
              "not trusting it, polling on",
        )
      }
      if (confirmation.observe(observation)) {
        return ExecutionResult(resolvedX = screenWidth / 2, resolvedY = screenHeight / 2)
      }
      // Brief pause to avoid busy-waiting while the UI updates.
      Thread.sleep(POLL_INTERVAL_MS)
    }
    error(
      "Assert not visible failed: ${action.nodeSelector.description()} — ${confirmation.describeFailure()} " +
        "after ${action.timeoutMs}ms",
    )
  }

  /**
   * Samples [selector] for a not-visible watch: after any accessibility event since the last
   * sample, one capture that skips the settle gate, so a brief flash is caught mid-transition.
   */
  fun notVisibleWatchProbe(selector: TrailblazeNodeSelector): NotVisibleWatchProbe = object : NotVisibleWatchProbe {
    @Volatile private var eventsAtLastSample = Long.MIN_VALUE

    override suspend fun awaitChange() {
      while (TrailblazeAccessibilityService.uiEventCount.get() == eventsAtLastSample) delay(WATCH_EVENT_POLL_MS)
    }

    override suspend fun sample(): NotVisibleWatchLatch.Observation {
      eventsAtLastSample = TrailblazeAccessibilityService.uiEventCount.get()
      val capture = TrailblazeAccessibilityService.captureMergedScreenTrees(awaitStable = false)
      val tree = capture.accessibilityNode ?: return NotVisibleWatchLatch.Observation.INCONCLUSIVE
      return when {
        hasVisibleAccessibilityMatch(tree.toTrailblazeNode(), selector, templateContext) ->
          NotVisibleWatchLatch.Observation.PRESENT
        capture.isAccessibilityNodeComplete -> NotVisibleWatchLatch.Observation.ABSENT_IN_COMPLETE_CAPTURE
        else -> NotVisibleWatchLatch.Observation.INCONCLUSIVE
      }
    }
  }

  /**
   * Resolves a [AccessibilityAction.Direction] to absolute start/end coordinates and dispatches.
   * Uses the same percentages as Maestro's accessibility driver for consistency:
   * UP/DOWN use center-to-edge (50% center to 10%/90%),
   * LEFT/RIGHT use edge-to-edge (90% to 10%) for full-width swipes.
   *
   * Even with identical geometry and duration, content travels ~1.4x LESS here than on the
   * instrumentation driver: `input swipe` injects a MotionEvent stream whose lift-off velocity
   * triggers a fling, while `dispatchGesture` strokes produce no meaningful fling. Don't
   * compensate by lengthening the stroke — that would change the travel of every recorded raw
   * swipe already validated on this driver. Scroll-until-visible compensates at the loop level
   * instead (see `ScrollUntilTextIsVisibleTrailblazeTool.resolveCenterElement`).
   */
  private fun executeSwipeDirection(
    direction: AccessibilityAction.Direction,
    screenWidth: Int,
    screenHeight: Int,
    durationMs: Long,
  ) {
    val centerX = (screenWidth * 0.5f).toInt()
    val centerY = (screenHeight * 0.5f).toInt()
    when (direction) {
      AccessibilityAction.Direction.UP ->
        swipe(centerX, centerY, centerX, (screenHeight * 0.1f).toInt(), durationMs)
      AccessibilityAction.Direction.DOWN ->
        swipe(centerX, centerY, centerX, (screenHeight * 0.9f).toInt(), durationMs)
      AccessibilityAction.Direction.LEFT ->
        swipe((screenWidth * 0.9f).toInt(), centerY, (screenWidth * 0.1f).toInt(), centerY, durationMs)
      AccessibilityAction.Direction.RIGHT ->
        swipe((screenWidth * 0.1f).toInt(), centerY, (screenWidth * 0.9f).toInt(), centerY, durationMs)
    }
  }
}

/**
 * What to do with an [AccessibilityAction.TapOnElement] whose selector never matched before its
 * timeout expired. Pure and `internal` so all three exits are testable without a device, mirroring
 * [planActionClickRoute]'s rationale — the dispatch itself is what needs instrumentation.
 */
internal sealed interface UnresolvedTapOutcome {
  /**
   * Dispatch at the point captured when the trail was recorded, and record [route] so the step
   * reporting success does not read as "the selector resolved".
   *
   * Nothing in production sets [AccessibilityAction.TapOnElement.fallbackX]/`fallbackY` today, so
   * an Android accessibility selector miss takes [Fail] and the trail goes red. Keep this arm
   * wired anyway: it is the arm that would otherwise pass silently, and the marker is what makes a
   * future producer visible on the day it appears.
   */
  data class TapRecordedCoordinates(
    val x: Int,
    val y: Int,
    val route: TapDispatchRoute,
  ) : UnresolvedTapOutcome

  /** Declared `optional: true`: report success having dispatched nothing at all. */
  data object SkipOptional : UnresolvedTapOutcome

  /** No recorded point and not optional: fail the step loudly. */
  data object Fail : UnresolvedTapOutcome
}

/** Decides which [UnresolvedTapOutcome] applies. Recorded coordinates win over `optional`. */
/**
 * Runs [hide] for an `inputText` that already typed its text, so a failed hide says the text went
 * in. The type and the hide are one action and log one row, and without this that row would read
 * as a failed type. The text itself is left out of the message: it may be a password.
 */
internal fun hideKeyboardAfterTyping(hide: () -> Unit) {
  try {
    hide()
  } catch (e: IllegalStateException) {
    error("The text was typed, but closing the keyboard afterwards failed: ${e.message}")
  }
}

internal fun planUnresolvedTapOutcome(
  action: AccessibilityAction.TapOnElement,
): UnresolvedTapOutcome {
  val fallbackX = action.fallbackX
  val fallbackY = action.fallbackY
  return when {
    fallbackX != null && fallbackY != null -> UnresolvedTapOutcome.TapRecordedCoordinates(
      x = fallbackX,
      y = fallbackY,
      route = TapDispatchRoute.RECORDED_COORDINATES_AFTER_SELECTOR_MISS,
    )

    action.optional -> UnresolvedTapOutcome.SkipOptional
    else -> UnresolvedTapOutcome.Fail
  }
}

/**
 * Identity a [tapOrLongPressOnResolvedNode] caller will look up in the live a11y tree when
 * routing via `ACTION_CLICK`. Kept on the cross-platform [TrailblazeNode.Bounds] type rather
 * than an `android.graphics.Rect` so [planActionClickRoute] stays unit-testable on the JVM —
 * `Rect` is a stub on the pure-JVM Android jar (its `equals` throws). The dispatch site
 * converts to `Rect` only when calling the service.
 */
internal data class ActionClickPlan(
  val bounds: TrailblazeNode.Bounds,
  val className: String?,
  val resourceId: String?,
)

/**
 * What [planActionFocusRoute] and [planSelectorInputFocus] decided about where a selector-bearing
 * [AccessibilityAction.InputText] types.
 */
internal sealed interface FocusPlan {
  /**
   * The node already holds input focus, so no dispatch is needed — the existing focused-node
   * input path will find it.
   */
  data object AlreadyFocused : FocusPlan

  /** Dispatch `ACTION_FOCUS` on the live node carrying this identity. */
  data class DispatchActionFocus(
    val bounds: TrailblazeNode.Bounds,
    val className: String?,
    val resourceId: String?,
  ) : FocusPlan

  /**
   * The selector didn't resolve to an editable field ([because]), but [field] holds input focus
   * after the tap that preceded this, so the text goes there — what a separate tap then
   * `inputText` did.
   */
  data class FocusedByTap(val field: TrailblazeNode, val because: String) : FocusPlan

  /** No field to type into yet. [reason] is surfaced in the failure message. */
  sealed interface Declined : FocusPlan {
    val reason: String
  }

  /**
   * The node isn't an editable field. [planSelectorInputFocus] turns this into [FocusedByTap]
   * when the tap left a field focused.
   */
  data class NotEditable(override val reason: String) : Declined

  /** The node is an editable field that can't be given input focus. */
  data class NotFocusable(override val reason: String) : Declined
}

/**
 * Decides where a selector-bearing `inputText` types, given the node [resolved] from its selector
 * (null when nothing matched) in the tree [root], both read after the selector was tapped.
 * [captureComplete] is whether that read fetched every node.
 *
 * An editable match is judged by [planActionFocusRoute] alone: typing anywhere else when the
 * trail named that field would report success with the text in the wrong place. Otherwise — the
 * selector names a label or row whose tap focuses a field, or matched a hint the focus then hid —
 * the field holding input focus takes the text, matching what the tap-then-type pair this step
 * replaces did. With no field focused the step declines, so it fails rather than typing nowhere.
 *
 * No match only counts as a hidden hint in a complete capture. A capture that dropped a subtree
 * may have dropped the named field with it, and typing into a different focused field would then
 * put the text where the trail didn't name, so it declines and the caller polls again.
 */
internal fun planSelectorInputFocus(
  resolved: TrailblazeNode?,
  root: TrailblazeNode?,
  captureComplete: Boolean,
): FocusPlan {
  if (resolved == null && !captureComplete) {
    return FocusPlan.NotEditable("no element matched the selector in a partial capture")
  }
  val named = resolved?.let(::planActionFocusRoute)
  if (named != null && named !is FocusPlan.NotEditable) return named
  val because = named?.reason ?: "no element matched the selector after the tap"
  val focused = root?.let(::findFocusedEditable)
    ?: return FocusPlan.NotEditable("$because, and no editable field holds input focus")
  return FocusPlan.FocusedByTap(focused, because)
}

/**
 * The first node under [root] that is editable and holds input focus — the same test
 * `TrailblazeAccessibilityService.inputText` uses to find where it types.
 */
internal fun findFocusedEditable(root: TrailblazeNode): TrailblazeNode? {
  val detail = root.driverDetail as? DriverNodeDetail.AndroidAccessibility
  if (detail?.isEditable == true && detail.isFocused) return root
  return root.children.firstNotNullOfOrNull(::findFocusedEditable)
}

/**
 * Decides how to give [node] input focus so a selector-bearing `inputText` types into it.
 * Pure function — exposed `internal` so the decision is unit-testable without an
 * instrumentation context, mirroring [planActionClickRoute].
 *
 * This gate is deliberately separate from [planActionClickRoute] and does not relax it: an
 * editable node still routes taps to the coordinate gesture path exactly as before. Focusing is
 * a different dispatch (`ACTION_FOCUS`, not `ACTION_CLICK`) reached only from an `inputText`
 * that named a field.
 *
 * Declines when:
 * - it carries no [DriverNodeDetail.AndroidAccessibility] detail;
 * - it isn't editable ([FocusPlan.NotEditable]). `ACTION_FOCUS` on a non-editable node reports
 *   success without making it the input target, so there is nothing to dispatch;
 *   [planSelectorInputFocus] decides whether a field the tap focused takes the text instead;
 * - it isn't enabled — a disabled field's `requestFocus()` returns false and nothing would be
 *   typed;
 * - the node has no bounds — the live-tree lookup is bounds-keyed;
 * - it advertises neither `ACTION_FOCUS` nor an already-focused state. A view that can't take
 *   input focus offers neither, so there is no dispatch that would make it receive the text.
 *
 * The already-focused check runs before the `ACTION_FOCUS` check because the platform swaps that
 * action for `ACTION_CLEAR_FOCUS` once a view holds focus — a field the previous step focused
 * would otherwise be judged un-focusable.
 */
internal fun planActionFocusRoute(node: TrailblazeNode): FocusPlan {
  val detail = node.driverDetail as? DriverNodeDetail.AndroidAccessibility
    ?: return FocusPlan.NotEditable("resolved node carries no Android accessibility detail")
  if (!detail.isEditable) {
    return FocusPlan.NotEditable(
      "resolved node is not an editable field (className=${detail.className ?: "<unknown>"})",
    )
  }
  if (!detail.isEnabled) return FocusPlan.NotFocusable("resolved field is disabled")
  if (detail.isFocused) return FocusPlan.AlreadyFocused
  val bounds = node.bounds
    ?: return FocusPlan.NotFocusable("resolved field has no bounds to look up in the live tree")
  if (ACTION_FOCUS_NAME !in detail.actions) {
    return FocusPlan.NotFocusable("resolved field does not advertise ACTION_FOCUS")
  }
  return FocusPlan.DispatchActionFocus(bounds, detail.className, detail.resourceId)
}

/**
 * Maps a *scroll* direction to the *finger-swipe* direction that produces it, mirroring Maestro's
 * `ScrollDirection.toSwipeDirection()`: scrolling DOWN (revealing content below the viewport)
 * means the finger swipes UP. Pure function — `internal` so [ScrollToSwipeDirectionTest] can
 * exercise it without instrumentation, mirroring [planActionClickRoute]'s testability rationale.
 *
 * [AccessibilityAction.ScrollUntilVisible.direction] keeps scroll semantics (its description and
 * the [AccessibilityTrailRunner] progress log both read it as "which way the content moves"), so
 * this bridge is applied only at the gesture dispatch point. [AccessibilityAction.Swipe] and
 * [AccessibilityAction.Direction]-based raw swipes are unaffected — their direction is already
 * the finger direction.
 */
internal fun scrollToSwipeDirection(direction: AccessibilityAction.Direction): AccessibilityAction.Direction {
  return when (direction) {
    AccessibilityAction.Direction.UP -> AccessibilityAction.Direction.DOWN
    AccessibilityAction.Direction.DOWN -> AccessibilityAction.Direction.UP
    AccessibilityAction.Direction.LEFT -> AccessibilityAction.Direction.RIGHT
    AccessibilityAction.Direction.RIGHT -> AccessibilityAction.Direction.LEFT
  }
}

/**
 * Returns the [ActionClickPlan] for routing a tap on [node] via `ACTION_CLICK`, or `null`
 * when the gesture path should be used instead. Pure function — exposed `internal` so the
 * routing decision is unit-testable without an instrumentation context.
 *
 * Routes to ACTION_CLICK when ALL hold:
 * - it's a tap (long-press always uses gesture — `ACTION_LONG_CLICK` is its own routing
 *   decision, out of scope for this gate),
 * - [node] has known [TrailblazeNode.bounds] (the live-tree lookup is bounds-keyed),
 * - [node] carries an [DriverNodeDetail.AndroidAccessibility] detail whose `actions`
 *   advertise `ACTION_CLICK`,
 * - the node is enabled — a disabled-but-clickable node's `performAction(ACTION_CLICK)`
 *   returns false silently and the gesture-path fallback is also a no-op, so the caller
 *   would see resolved coords + a "success" outcome with nothing actually tapped. Routing
 *   disabled nodes to gesture from the start lets the caller's normal timeout-retry
 *   surface the un-interactable state,
 * - the node is visible to the user (an `isVisibleToUser=false` selector match is a
 *   background button under an in-app overlay; gesture defers to the OS hit-test which
 *   respects z-order, ACTION_CLICK would bypass that and fire the hidden node directly),
 * - the node is not editable (EditText caret placement requires the touch offset; ACTION_CLICK
 *   merely focuses the field without honoring it),
 * - the node carries its own text or contentDescription, **or** is checkable — distinguishes
 *   interactive **leaf** elements (`ExploreByTouchHelper` virtual buttons that emit a per-button
 *   `contentDescription`, standard `<Button text="Submit"/>`, Compose
 *   `Button { Text("Hello") }` merged-semantics nodes whose accessibility text is the merged
 *   label) from **container wrappers** whose `clickable=true` is set declaratively but whose
 *   real click logic lives elsewhere. Empirically, some downstream apps surface row-shaped
 *   call-to-action buttons as an `android.view.ViewGroup` with `clickable=true` and
 *   `ACTION_CLICK` advertised, but the actual click handler isn't `View.performClick()` —
 *   gesture-path motion injection lands at the right interceptor, `ACTION_CLICK` no-ops
 *   silently. The text/contentDescription requirement filters those wrappers out without
 *   re-introducing the canvas-widget failure mode this routing was originally designed to
 *   fix (virtual views emit their contentDescription as part of the helper's accessibility
 *   contract, so they pass).
 *
 *   A **checkable node that publishes its own checked state** is exempt from that requirement,
 *   because the accessibility contract for such a node is that `ACTION_CLICK` toggles it —
 *   that is how a screen reader activates a checkbox, radio row, or option row, so a stateful
 *   checkable node whose `ACTION_CLICK` did nothing would be unusable with a screen reader.
 *   This exemption is what lets an unmerged-semantics option row route via `ACTION_CLICK` — a
 *   Compose `selectable` row surfaces as a textless `android.view.View` carrying `isCheckable`
 *   plus its state, with the label on a child text node, so it fails the leaf-text check while
 *   being exactly the shape `ACTION_CLICK` handles best. What makes that shape safe is that
 *   `Modifier.selectable` / `toggleable` install the role, the state and the click handler on
 *   the **same** semantics node, so `View.performClick()` reaches the real handler.
 *
 *   The **state** half is load-bearing, not decoration: `isCheckable` alone is a flag any view
 *   may set, and the reasoning above only holds for a node that actually publishes the state
 *   the flag claims. Requiring `isChecked` or a `stateDescription` is what separates the two
 *   populations. Every one of the 12 checkable nodes in the committed downstream android
 *   waypoint fixtures qualifies (each carries `stateDescription` "Selected" or "Not selected";
 *   10 of the 12 are textless, so the exemption is what routes them). A stateless
 *   `isCheckable` container does not, and that shape occurs in the wild: an **accordion option
 *   row** — a textless clickable `android.view.View` with `isCheckable=true` and neither
 *   `isChecked` nor `stateDescription` — answers `ACTION_CLICK` by selecting the option, while
 *   only a real touch expands the row to reveal the sub-options. Routing that semantically
 *   performs a different action than the recording captured, and the recorded follow-up tap on
 *   a sub-option then finds nothing.
 *
 *   Erring toward gesture is the cheap direction here: a stateful node wrongly sent to gesture
 *   still taps correctly, while a stateless container wrongly sent to `ACTION_CLICK` changes
 *   what the tap does. A misrouting node is diagnosable from the `[tap-route]` log and the
 *   whole route is revertible with `TRAILBLAZE_DISABLE_ACTION_CLICK_ROUTE`.
 *
 * [tapRoute] lets a single step pin its own route for the case this gate cannot decide: two rows
 * that need opposite routes presenting identical fields (see [TapRouteOverride]). Trails set it
 * only through `android_accessibilityClick` (ACTION_CLICK) and `android_gestureTap` (GESTURE). A
 * GESTURE pin declines before any other check: a touch needs nothing from the node. The ACTION_CLICK
 * pin reaches only the leaf-vs-container judgement above. Every check before it is a precondition for
 * `ACTION_CLICK` being dispatchable at all, so a step that pins `ACTION_CLICK` on a long-press, an
 * editable field, an invisible node, or a node that doesn't advertise the action still routes to
 * gesture rather than dispatching an action the node can't answer.
 */
internal fun planActionClickRoute(
  node: TrailblazeNode,
  longPress: Boolean,
  tapRoute: TapRouteOverride? = null,
): ActionClickPlan? {
  if (longPress) return null
  if (tapRoute == TapRouteOverride.GESTURE) return null
  val bounds = node.bounds ?: return null
  val detail = node.driverDetail as? DriverNodeDetail.AndroidAccessibility ?: return null
  if (ACTION_CLICK_NAME !in detail.actions) return null
  if (!detail.isEnabled) return null
  if (detail.isEditable) return null
  if (!detail.isVisibleToUser) return null
  if (tapRoute != TapRouteOverride.ACTION_CLICK) {
    val publishesCheckedState =
      detail.isCheckable && (detail.isChecked || !detail.stateDescription.isNullOrBlank())
    if (
      detail.text.isNullOrBlank() &&
      detail.contentDescription.isNullOrBlank() &&
      !publishesCheckedState
    ) {
      return null
    }
  }
  return ActionClickPlan(bounds, detail.className, detail.resourceId)
}

/**
 * Returns the link text to activate via the accessibility span-click route when [node] is a
 * synthetic in-text-link child (see `AccessibilityNodeExt`'s link-span capture), or null when
 * normal tap routing applies. The span, not a coordinate, is the durable activation target:
 * it survives the layout reflow and scroll drift that can move a link between capture and
 * dispatch, and it activates a wrapped link as a whole rather than whichever line fragment
 * the recorded point landed on. Long-press has no span equivalent — gesture handles it. An
 * explicit [tapRoute] pin means the author took manual control of routing for this step, so
 * it disables the span route the same way it overrides the ACTION_CLICK heuristics. Disabled
 * and not-visible-to-user links decline for the same reason [planActionClickRoute] gates on
 * those flags: a real gesture at a hidden link hits the overlay above it, and a real gesture
 * on a disabled control is a no-op — the span transport must not succeed where a physical
 * tap could not.
 * Pure function — `internal` for the same JVM-unit-testability reasons as [planActionClickRoute].
 */
internal fun planTextLinkClickRoute(
  node: TrailblazeNode,
  longPress: Boolean,
  tapRoute: TapRouteOverride? = null,
): String? {
  if (longPress) return null
  if (tapRoute != null) return null
  val detail = node.driverDetail as? DriverNodeDetail.AndroidAccessibility ?: return null
  if (!detail.isTextLink) return null
  if (!detail.isEnabled) return null
  if (!detail.isVisibleToUser) return null
  return detail.text?.takeIf { it.isNotBlank() }
}

internal fun TrailblazeNode.Bounds.toAndroidRect(): Rect = Rect(left, top, right, bottom)

private const val COMPOSE_INTEROP_PACKAGE = "androidx.compose.ui.viewinterop."

/**
 * Chooses which node to act on when a selector matches more than one node.
 *
 * Merged-window capture (see [TrailblazeAccessibilityService.getCaptureWindowRoots]) can surface
 * the same label from two windows at once: a popup/dialog window draws the on-screen control while
 * the base application window still holds an off-screen, occluded node with identical text (e.g. a
 * catalog tile scrolled behind a filter dropdown). The resolver orders matches by `bounds.top`, so
 * the off-screen node — whose top happens to sort first — would win a blind `first()`, and the tap
 * would land off-screen and silently no-op.
 *
 * Prefer the first match the framework reports as visible to the user; fall back to the resolver's
 * first match when none carry that signal (non-Android details, or every match reports not-visible)
 * so single-window behavior is unchanged.
 */
internal fun pickPreferredMatch(nodes: List<TrailblazeNode>): TrailblazeNode =
  nodes.firstOrNull { node ->
    (node.driverDetail as? DriverNodeDetail.AndroidAccessibility)?.isVisibleToUser == true
  } ?: nodes.first()

/**
 * Builds a one-line diagnostic string of the gate-relevant fields on [node] so a `[tap-route]`
 * decline log entry can name the failing condition without re-running the session. Each field
 * lines up with one of the checks in [planActionClickRoute]'s kdoc — `text=null,
 * contentDescription=null, isCheckable=false` → leaf-text gate fired; the same three with
 * `isCheckable=true, isChecked=false, stateDescription=null` → the checkable exemption was
 * declined for want of published state; `isVisibleToUser=false` → overlay gate; etc. Pure
 * function, kept top-level alongside [planActionClickRoute] for the same JVM-unit-testability
 * reasons.
 */
internal fun describeNodeForRouteLog(
  node: TrailblazeNode,
  longPress: Boolean,
  tapRoute: TapRouteOverride? = null,
): String {
  val detail = node.driverDetail as? DriverNodeDetail.AndroidAccessibility
  return "tapRoute=$tapRoute, longPress=$longPress, hasBounds=${node.bounds != null}, " +
    "className=${detail?.className}, text=${detail?.text}, contentDescription=${detail?.contentDescription}, " +
    "isEnabled=${detail?.isEnabled}, isEditable=${detail?.isEditable}, " +
    "isVisibleToUser=${detail?.isVisibleToUser}, isCheckable=${detail?.isCheckable}, " +
    "isChecked=${detail?.isChecked}, stateDescription=${detail?.stateDescription}, " +
    "hasActionClick=${detail?.actions?.contains(ACTION_CLICK_NAME)}"
}
