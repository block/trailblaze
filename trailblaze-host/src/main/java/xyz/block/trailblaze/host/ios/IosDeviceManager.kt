package xyz.block.trailblaze.host.ios

import xyz.block.trailblaze.api.ScreenState

/**
 * Driver-neutral contract for a host-native iOS device manager — the single interface a new
 * iOS driver implements to plug into Trailblaze (see
 * [xyz.block.trailblaze.devices.TrailblazeDriverType.hostNativeSimulatorDriver]).
 * [xyz.block.trailblaze.host.axe.AxeDeviceManager] is the reference implementation; everything above this seam (the
 * Maestro-command converter, [IosDriverTrailRunner], [IosDriverTrailblazeAgent], selector resolution,
 * toolsets) is transport-agnostic and reused as-is.
 *
 * Behavioral guarantees an implementation must honor, so recorded trails replay identically
 * across drivers:
 *
 *  - **Selector actions poll until timeout.** [IosDriverAction.TapOnElement], [IosDriverAction.AssertVisible]
 *    and [IosDriverAction.AssertNotVisible] re-capture the tree until `timeoutMs` rather than reading
 *    once. On multiple matches, warn and act on the first.
 *  - **Miss handling, in order:** recorded coordinate fallback (`fallbackX/Y`) when present →
 *    `optional` skip (logged no-op) → error. `optional` mirrors Maestro's `optional: true`.
 *  - **Launch flags are load-bearing.** `clearState` must give clean-reinstall semantics and
 *    hard-fail on error; `clearKeychain` must actually reset the keychain (it survives
 *    reinstall) and hard-fail; `stopFirst` is best-effort. Silently dropping any of these
 *    produces trails that "pass" against dirty state.
 *  - **Actions return the screen they led to.** An action that can change the screen returns
 *    only once the screen has settled, so the next read shows the new screen rather than one
 *    mid-transition. Read-only actions (asserts, screenshots) return straight away.
 *  - **Errors throw.** A failed action throws; the runner converts it to a
 *    [xyz.block.trailblaze.toolcalls.TrailblazeToolResult.Error] and short-circuits the batch.
 */
interface IosDeviceManager {

  /**
   * Fresh [ScreenState] for the current UI — must expose a
   * [xyz.block.trailblaze.api.TrailblazeNode] tree (`trailblazeNodeTree`) for selector
   * resolution plus the compact text/screenshot the LLM loop reads. Cheap to construct;
   * expensive members should be lazy.
   */
  fun getScreenState(): ScreenState

  /** Dispatches one action, returning the resolved tap point when one exists. */
  fun execute(action: IosDriverAction): ExecutionResult

  /**
   * Opens a span — one tool call — in which the reads taken before the call acts may share one
   * capture: the call's own [sharedScreenState], the pre-action log capture, and a selector poll's
   * first try see the same tree instead of each paying for a fresh one. Any action that can change
   * the screen ends the sharing, and so does closing the span. Spans nest. The default shares
   * nothing.
   */
  fun shareScreenReads(): AutoCloseable = AutoCloseable {}

  /**
   * [getScreenState], except that inside a [shareScreenReads] span it may return the span's latest
   * capture. Only for reads that describe the screen the call is about to act on. A caller that
   * waits for the screen to change must use [getScreenState]: the screen can change without an
   * action (an app launched through simctl, an animation finishing), and nothing tells the manager.
   */
  fun sharedScreenState(): ScreenState = getScreenState()

  /** The [sharedScreenState] logged as the screen [action] is about to act on. */
  fun sharedScreenStateBefore(action: IosDriverAction): ScreenState = sharedScreenState()

  data class ExecutionResult(
    val resolvedX: Int? = null,
    val resolvedY: Int? = null,
    /** False when the action found nothing to do (a rotation already the asked way up), so no settle is owed. */
    val changedScreen: Boolean = true,
  )
}
