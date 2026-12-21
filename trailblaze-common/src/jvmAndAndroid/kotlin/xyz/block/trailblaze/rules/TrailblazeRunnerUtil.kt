package xyz.block.trailblaze.rules

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.datetime.Clock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import xyz.block.trailblaze.replay.ActionTrace
import xyz.block.trailblaze.agent.model.AgentTaskStatus
import xyz.block.trailblaze.agent.model.AgentTaskStatus.Success.ObjectiveComplete
import xyz.block.trailblaze.agent.model.PromptRecordingResult
import xyz.block.trailblaze.api.TestAgentRunner
import xyz.block.trailblaze.events.SessionEventMarks
import xyz.block.trailblaze.exception.TrailblazeException
import xyz.block.trailblaze.exception.TrailblazeSessionCancelledException
import xyz.block.trailblaze.exception.TrailheadException
import xyz.block.trailblaze.history.HistorySection
import xyz.block.trailblaze.history.HistorySectionKind
import xyz.block.trailblaze.history.ToolCallHistory
import xyz.block.trailblaze.logs.client.ObjectiveLogHelper
import xyz.block.trailblaze.logs.client.TrailblazeJsonInstance
import xyz.block.trailblaze.logs.client.TrailblazeLogger
import xyz.block.trailblaze.logs.client.TrailblazeSession
import xyz.block.trailblaze.logs.client.temp.OtherTrailblazeTool
import xyz.block.trailblaze.logs.model.TaskId
import xyz.block.trailblaze.toolcalls.SessionCleanups
import xyz.block.trailblaze.toolcalls.ToolBatchScope
import xyz.block.trailblaze.toolcalls.TrailExecution
import xyz.block.trailblaze.toolcalls.DispatchCancellation
import xyz.block.trailblaze.toolcalls.TrailblazeTool
import xyz.block.trailblaze.toolcalls.TrailblazeToolRepo
import xyz.block.trailblaze.toolcalls.TrailblazeToolResult
import xyz.block.trailblaze.toolcalls.commands.SwitchDeviceTrailblazeTool
import xyz.block.trailblaze.trailhead.TeardownTrailblazeTool
import xyz.block.trailblaze.trailhead.TeardownWire
import xyz.block.trailblaze.trailhead.TrailOutcome
import xyz.block.trailblaze.trailhead.TrailheadHandoffStore
import xyz.block.trailblaze.trailhead.TrailheadRuns
import xyz.block.trailblaze.util.Console
import xyz.block.trailblaze.yaml.DirectionStep
import xyz.block.trailblaze.yaml.PromptStep
import xyz.block.trailblaze.yaml.TrailblazeToolYamlWrapper

class TrailblazeRunnerUtil(
  val runTrailblazeTool: (tools: List<TrailblazeTool>) -> TrailblazeToolResult,
  private val trailblazeRunner: TestAgentRunner,
  private val trailblazeLogger: TrailblazeLogger? = null,
  private val sessionProvider: (() -> TrailblazeSession)? = null,
  // Writes back the `usedSelfHeal = true` session copy from logSelfHealInvoked.
  // Without it, the mark is dropped and SessionManager can't emit *WithSelfHeal end statuses.
  private val sessionUpdater: ((TrailblazeSession) -> Unit)? = null,
  /**
   * Optional hook invoked immediately BEFORE each recorded tool's `execute()` runs. The
   * intended use is per-tool screen-state capture for the deterministic Maestro→
   * accessibility selector migration: each recorded tool needs its own pre-fire snapshot
   * so the migration tool can resolve the tool's legacy selector against the exact
   * captured trees the runtime saw at that moment.
   *
   * Off by default — the hook is migration-only and would otherwise add a screenshot +
   * view-hierarchy capture per tool, doubling session-log size and adding latency. The
   * platform-side rule wires it (see `AndroidTrailblazeRule.trailblazeRunnerUtil`) when
   * `trailblaze.captureSecondaryTree` is set.
   *
   * `suspend`-typed because the host-side wiring needs to call suspend RPC functions
   * (`agent.captureScreenState()`) — wrapping those in `runBlocking` from inside the
   * already-suspending `runRecordedTools` loop risks dispatcher deadlocks (especially
   * under single-threaded test dispatchers).
   */
  private val onBeforeRecordedTool: (suspend (TrailblazeTool) -> Unit)? = null,
  /**
   * Optional hook invoked immediately AFTER each recorded tool's `execute()` runs
   * successfully. Fires only on success — failures already short-circuit the recording
   * loop and don't need a follow-up capture.
   *
   * Companion to [onBeforeRecordedTool] for tool classes whose pre-tool screen state is
   * unreliable for the Maestro→accessibility migration. Asserts (e.g.
   * `AssertVisibleBySelectorTrailblazeTool`) can wait up to ~30s for an element to become
   * visible; the pre-tool snapshot fires BEFORE that wait and may catch a mid-transition
   * frame where the asserted element isn't yet in the tree. The post-tool snapshot (taken
   * immediately after the assert succeeds) reliably has the element on screen, so
   * `migrate-trail` can prefer it for assert-class tools when both exist.
   *
   * Off by default — same migration-only gating as [onBeforeRecordedTool]. Hook
   * exceptions are caught by the runner; they must not abort the recording.
   */
  private val onAfterRecordedTool: (suspend (TrailblazeTool) -> Unit)? = null,
  /**
   * Optional bracket that runs a recording's per-tool replay loop inside a shared tool-batch
   * scope, so the whole recording dispatches against ONE execution context + ONE snapshot frame
   * (see [xyz.block.trailblaze.BaseTrailblazeAgent.runInSharedToolBatch]). Wired by the on-device
   * Android rule to `agent::runInSharedToolBatch`.
   *
   * Load-bearing for cross-tool device state that lives on the execution context — most visibly
   * the Android clipboard cache, so a `mobile_setClipboard` → `mobile_pasteClipboard` recording
   * replays correctly instead of the paste reading an empty clipboard from a fresh context.
   *
   * When null, each recorded tool dispatches with its own context (the pre-batch behavior), so
   * callers that don't wire it are unchanged. The per-tool loop — failure attribution, capture
   * hooks, cancellation, per-tool logging — is identical either way; only the context/frame
   * lifetime differs.
   */
  private val sharedToolBatch:
    (suspend (block: suspend () -> PromptRecordingResult) -> PromptRecordingResult)? = null,
  /**
   * Whether a trailhead may receive the last trail's hand-off (`ctx.previousRun`). Off
   * by default: the runner turns it on per lane, never the trail. `teardown` runs either way.
   */
  private val trailheadReuse: Boolean = false,
) {
  /**
   * Run one whole trail — every [runPrompt] call for it — so the trailhead's `teardown` runs
   * once after it however it ends, before the session's final status. The trail's own outcome
   * (its return value or exception) is what the caller sees; `teardown` never changes it.
   */
  suspend fun <T> runTrail(block: suspend () -> T): T = TrailExecution.within(
    runCatching { sessionProvider?.invoke()?.metadata?.trailId }.getOrNull(),
  ) {
    var outcome = TrailOutcome.PASSED
    startTrail()
    try {
      // Every tool the trail dispatches (recorded, a `tools:` block, the agent's) is cancelled with it.
      withContext(DispatchCancellation.element(currentCoroutineContext()[Job])) { block() }
    } catch (e: Throwable) {
      outcome = trailOutcomeOf(e)
      throw e
    } finally {
      finishTrailBestEffort(outcome)
    }
  }

  /** [runTrail] for runners whose item loop isn't suspending. */
  fun <T> runTrailBlocking(block: () -> T): T = TrailExecution.withinBlocking(
    runCatching { sessionProvider?.invoke()?.metadata?.trailId }.getOrNull(),
  ) {
    var outcome = TrailOutcome.PASSED
    startTrail()
    try {
      block()
    } catch (e: Throwable) {
      outcome = trailOutcomeOf(e)
      throw e
    } finally {
      runBlocking(TrailExecution.element()) { finishTrailBestEffort(outcome) }
    }
  }

  // The run this trail's first trailhead step opened, so a later trailhead step (one per device)
  // joins it. Outside [runTrail] every trailhead step opens a fresh run.
  @Volatile private var trailheadRun: xyz.block.trailblaze.trailhead.TrailheadRun? = null
  @Volatile private var inTrail = false

  // The `ctx.history` section this trail is in: its trailhead, then the trail. Teardown's section
  // is opened and closed by [finishTrail]. Sections are kept only inside [runTrail], all inside
  // [runSection], so a script reads this run's sections and not an earlier run's.
  @Volatile private var historySection: HistorySection? = null
  @Volatile private var runSection: HistorySection? = null

  // When the last trailhead returned. The trail section opens at that instant, but only once a
  // trail step arrives, so another device's trailhead in a later [runPrompt] call joins the setup.
  @Volatile private var trailStartMs: Long? = null

  private fun startTrail() {
    trailheadRun = null
    historySection = null
    trailStartMs = null
    inTrail = true
    val session = try { sessionProvider?.invoke() } catch (_: Exception) { null }
    runSection = session?.let { ToolCallHistory.openSection(it.sessionId, HistorySectionKind.RUN, HistorySectionKind.RUN) }
  }

  /** [finishTrail] never replaces the trail's own return value or exception. */
  private suspend fun finishTrailBestEffort(outcome: TrailOutcome) {
    try {
      finishTrail(outcome)
    } catch (e: Exception) {
      Console.error("[Teardown] finishing the trail failed: ${e::class.simpleName}: ${e.message}")
    } finally {
      val run = runSection
      runSection = null
      val session = try { sessionProvider?.invoke() } catch (_: Exception) { null }
      if (run != null && session != null) ToolCallHistory.closeSection(session.sessionId, run.id)
      // After teardown, which may still query from them. The next trail starts with none.
      session?.let { SessionEventMarks.clear(it.sessionId) }
    }
  }

  private suspend fun finishTrail(outcome: TrailOutcome) {
    // A trailhead with no trail steps after it still leaves an (empty) trail section.
    trailStartMs?.let { enterHistorySection(HistorySectionKind.TRAIL, HistorySectionKind.TRAIL, it) }
    trailStartMs = null
    inTrail = false
    trailheadRun = null
    val session = try { sessionProvider?.invoke() } catch (_: Exception) { null }
    val trailEndMs = System.currentTimeMillis()
    historySection?.let { section -> session?.let { ToolCallHistory.closeSection(it.sessionId, section.id, trailEndMs) } }
    historySection = null
    val undos = session?.let { SessionCleanups.drain(it.sessionId) }.orEmpty()
    val run = session?.let { TrailheadRuns.current(it.sessionId) }
    // The failure as the trail left it, before an undo or the teardown changes the screen.
    if (session != null && (outcome == TrailOutcome.FAILED || outcome == TrailOutcome.SETUP_FAILED) &&
      (undos.isNotEmpty() || run?.invocations?.isNotEmpty() == true)
    ) {
      captureFailureBeforeTeardown(session)
    }
    // Before the trailhead's teardown: the trailhead set up first, so it cleans up last.
    session?.let { runSessionCleanups(it, undos) }
    if (run == null || run.invocations.isEmpty()) {
      // No teardown follows this trail, so nothing replaces what an earlier one handed on, yet it
      // may have changed the device. The runner doesn't know which device, so drop them all.
      TrailheadHandoffStore.dropAll()
    }
    run ?: return
    var teardownSection: HistorySection? = null
    try {
      run.markTrailEnd(trailEndMs)
      if (run.invocations.isEmpty()) return
      teardownSection = ToolCallHistory.openSection(
        sessionId = session.sessionId,
        kind = HistorySectionKind.TEARDOWN,
        name = run.invocations.joinToString { it.tool.trailheadToolName },
        startedAt = trailEndMs,
      )
      withContext(NonCancellable) {
        val step = DirectionStep(step = TeardownWire.OBJECTIVE_STEP, recordable = false, isTeardown = true)
        val stepStartTime = Clock.System.now()
        val taskId = TaskId.generate()
        // A log write that fails must not cost the cleanup.
        logBestEffort("Teardown start") { emitObjectiveStart(step) }
        val result = try {
          runTrailblazeTool(listOf(TeardownTrailblazeTool(run, outcome)))
        } catch (e: Exception) {
          TrailblazeToolResult.Error.ExceptionThrown(errorMessage = "${e::class.simpleName}: ${e.message}")
        }
        // Dispatch can fail before the step runs, and the trail may still have changed the device.
        if (!run.handoffsDropped) TrailheadHandoffStore.dropAll()
        val failure = (result as? TrailblazeToolResult.Error)?.errorMessage
        if (failure != null) Console.error("[Teardown] $failure")
        logBestEffort("Teardown end") {
          emitObjectiveComplete(step, taskId, stepStartTime, success = failure == null, failureReason = failure)
        }
      }
    } finally {
      teardownSection?.let { ToolCallHistory.closeSection(session.sessionId, it.id) }
      TrailheadRuns.close(run)
    }
  }

  /**
   * Runs the undo calls the trail's tools registered (`ctx.session.addCleanup`), newest first,
   * through normal dispatch so each logs as a step, inside a teardown objective so no recording
   * picks them up. A failed undo is reported and never changes the trail's verdict.
   */
  private suspend fun runSessionCleanups(session: TrailblazeSession, cleanups: List<SessionCleanups.Cleanup>) =
    withContext(NonCancellable) {
      if (cleanups.isEmpty()) return@withContext
      val step = DirectionStep(step = SessionCleanups.OBJECTIVE_STEP, recordable = false, isTeardown = true)
      val stepStartTime = Clock.System.now()
      val taskId = TaskId.generate()
      logBestEffort("undo start") { emitObjectiveStart(step) }
      // Dispatch reaches only the active device, so each undo first hands over to the device that
      // registered it, and the device the trail ended on is handed back before the teardown.
      val bindings = cleanups.firstNotNullOfOrNull { it.deviceBindings }
      val endedOn = bindings?.activeName
      val failures = SessionCleanups.runAll(cleanups) { cleanup ->
        val handover = cleanup.deviceName?.takeIf { it != bindings?.activeName }
          ?.let { runTrailblazeTool(listOf(SwitchDeviceTrailblazeTool(it))) }
        handover as? TrailblazeToolResult.Error ?: runTrailblazeTool(listOf(cleanup.tool))
      }
      // What `switchDevice` does, without a dispatch that could hang or throw past the teardown.
      if (bindings != null && endedOn != null && bindings.activeName != endedOn) {
        bindings.switchTo(endedOn)
        ToolBatchScope.invalidateContext()
      }
      failures.forEach { Console.error("[SessionCleanup] $it") }
      val failure = failures.takeIf { it.isNotEmpty() }?.joinToString("; ")
      logBestEffort("undo end") {
        emitObjectiveComplete(step, taskId, stepStartTime, success = failure == null, failureReason = failure)
      }
    }

  private inline fun logBestEffort(what: String, block: () -> Unit) {
    try {
      block()
    } catch (e: Exception) {
      Console.error("[Lifecycle] logging the $what failed: ${e::class.simpleName}: ${e.message}")
    }
  }

  /** The failure as the trail left it, before teardown can change the screen. Best effort. */
  private fun captureFailureBeforeTeardown(session: TrailblazeSession) {
    val logger = trailblazeLogger ?: return
    try {
      logger.logFailureSnapshot(session, trailblazeRunner.screenStateProvider())
    } catch (e: Exception) {
      Console.log("[Teardown] failure screenshot before teardown failed: ${e::class.simpleName}: ${e.message}")
    } catch (e: AssertionError) {
      // Some drivers' captures assert (Compose with more than one root); cleanup still runs.
      Console.log("[Teardown] failure screenshot before teardown failed: ${e::class.simpleName}: ${e.message}")
    }
  }

  private fun trailOutcomeOf(e: Throwable): TrailOutcome = when (e) {
    is TrailheadException -> TrailOutcome.SETUP_FAILED
    is CancellationException, is TrailblazeSessionCancelledException -> TrailOutcome.CANCELLED
    else -> TrailOutcome.FAILED
  }

  /**
   * Opens this trail's [xyz.block.trailblaze.trailhead.TrailheadRun] as its trailhead step starts,
   * so the trailhead tools it names receive `previous` and `teardown` can follow them. A trailhead
   * with no recorded tools still opens one: it names no tools, so nothing gets a hand-off or a
   * teardown, but its start and the trail's start are still known to event queries.
   */
  private fun openTrailheadRun(prompt: PromptStep) {
    val session = try { sessionProvider?.invoke() } catch (_: Exception) { null } ?: return
    val toolNames = prompt.recording?.tools?.map { it.name }?.toSet().orEmpty()
    val run = TrailheadRuns.open(session.sessionId, toolNames, trailheadReuse, sameTrail = trailheadRun)
    if (inTrail) trailheadRun = run
  }

  private fun markTrailStarted(timeMs: Long) {
    val session = try { sessionProvider?.invoke() } catch (_: Exception) { null } ?: return
    TrailheadRuns.current(session.sessionId)?.markTrailStart(timeMs)
  }

  /**
   * Moves this trail's `ctx.history` section to [kind] at [atMs]: the open section ends and the
   * next starts at the same instant, so no moment of the trail falls between two sections.
   */
  private fun enterHistorySection(kind: String, name: String, atMs: Long = System.currentTimeMillis()) {
    if (!inTrail) return
    val current = historySection
    if (current?.kind == kind) return
    val session = try { sessionProvider?.invoke() } catch (_: Exception) { null } ?: return
    current?.let { ToolCallHistory.closeSection(session.sessionId, it.id, atMs) }
    historySection = ToolCallHistory.openSection(session.sessionId, kind, name, atMs)
  }

  private fun trailheadSectionName(prompt: PromptStep): String =
    prompt.recording?.tools?.joinToString { it.name }?.ifBlank { null } ?: HistorySectionKind.TRAILHEAD

  /**
   * Runs a run's setup tool calls (`trailblaze run --device-setup`, a lane's `execution.deviceSetupTools`):
   * once per trail, before anything else in it, the trailhead included. Call it first inside
   * [runTrail]. The calls get a `deviceSetup` history section (`ctx.history.toolCalls({ section:
   * "deviceSetup" })`) and a "Device setup" objective of their own, so a report shows them apart from the steps, and
   * they are never written into a recording.
   *
   * [setupJson] is the list as [xyz.block.trailblaze.DeviceSetupToolsMemory] carries it, and [decode]
   * turns it into tools the way the runner decodes a trail's `tools:`. A call naming a tool no
   * class backs is looked up in [toolRepo] before any call runs, so a tool this device doesn't have fails the trail before the others
   * change the device; a class-backed call is checked when it runs, as in a trail. A failure is a
   * setup failure, like a trailhead's.
   */
  fun runDeviceSetup(
    setupJson: String,
    decode: (String) -> List<TrailblazeTool>,
    toolRepo: TrailblazeToolRepo?,
    run: (List<TrailblazeTool>) -> TrailblazeToolResult = runTrailblazeTool,
  ) {
    val names = runCatching {
      TrailblazeJsonInstance.parseToJsonElement(setupJson).jsonArray.mapNotNull { (it as? JsonObject)?.keys?.singleOrNull() }
    }.getOrDefault(emptyList()).joinToString().ifEmpty { "tools" }
    enterHistorySection(HistorySectionKind.DEVICE_SETUP, names)
    val step = DirectionStep(step = "Device setup: $names", recordable = false, isSetup = true)
    val stepStartTime = Clock.System.now()
    val taskId = TaskId.generate()
    logBestEffort("setup start") { emitObjectiveStart(step) }
    val failure = try {
      val unavailable = mutableListOf<String>()
      val resolved = decode(setupJson).mapIndexed { index, tool ->
        if (tool !is OtherTrailblazeTool || toolRepo == null) return@mapIndexed tool
        try {
          toolRepo.toolCallToTrailblazeTool(tool.toolName, tool.raw.toString())
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          unavailable += "call ${index + 1}, `${tool.toolName}`: ${e.message?.lineSequence()?.firstOrNull().orEmpty()}"
          tool
        }
      }
      if (unavailable.isNotEmpty()) {
        "This device can't run ${unavailable.size} of the device setup tool calls, so none ran:\n" +
          unavailable.joinToString("\n")
      } else {
        (run(resolved) as? TrailblazeToolResult.Error)?.errorMessage
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      "${e::class.simpleName}: ${e.message}"
    }
    logBestEffort("setup end") {
      emitObjectiveComplete(step, taskId, stepStartTime, success = failure == null, failureReason = failure)
    }
    if (failure != null) throw TrailheadException(headline = "device setup failed", detail = failure)
  }

  /**
   * Runs a trail's bare `tools:` item. Use this rather than [runTrailblazeTool] for one, so its
   * calls land in the trail's `ctx.history` section like a prompt step's do.
   */
  fun runToolItem(tools: List<TrailblazeTool>): TrailblazeToolResult = runToolItem { runTrailblazeTool(tools) }

  /** [runToolItem] for a runner that runs the item's tools its own way. */
  fun <T> runToolItem(run: () -> T): T {
    enterTrailSection()
    return run()
  }

  /** Into the trail section, opened at the instant the last trailhead returned if there was one. */
  private fun enterTrailSection() {
    enterHistorySection(HistorySectionKind.TRAIL, HistorySectionKind.TRAIL, trailStartMs ?: System.currentTimeMillis())
    trailStartMs = null
  }

  fun runPrompt(
    prompts: List<PromptStep>,
    useRecordedSteps: Boolean,
    selfHeal: Boolean,
    onStepProgress: ((stepIndex: Int, totalSteps: Int, stepText: String) -> Unit)? = null,
  ): TrailblazeToolResult = runBlocking {
    runPromptSuspend(prompts, useRecordedSteps, selfHeal, onStepProgress)
  }

  /**
   * Suspend version of runPrompt that properly handles coroutine cancellation.
   *
   * For each prompt step:
   * - If [useRecordedSteps] is true and the step has a usable recording, the recorded tools
   *   are replayed one-at-a-time. On the first failure, [selfHeal] decides whether to hand
   *   off to [trailblazeRunner]'s AI recovery ([TestAgentRunner.recover]) or to throw —
   *   except for a [TrailblazeToolResult.Error.FatalError], which always throws.
   *   FatalError's contract is "abort the test immediately": it marks dead infrastructure
   *   (e.g. a wedged on-device server) or broken tooling — not the UI drift self-heal exists
   *   for — so recorded replay throws rather than routing a known-terminal error through AI
   *   recovery.
   * - A trailhead step (a lowered `trailhead:`, marked via [DirectionStep.isTrailhead]) also
   *   always throws on failure - a [TrailheadException] - regardless of [selfHeal]: the trail
   *   never reached its starting state, so recovery or continuing would only mask the real
   *   failure behind a later step's unrelated error.
   * - Otherwise, the step is run with AI via [TestAgentRunner.runSuspend].
   */
  suspend fun runPromptSuspend(
    prompts: List<PromptStep>,
    useRecordedSteps: Boolean,
    selfHeal: Boolean,
    onStepProgress: ((stepIndex: Int, totalSteps: Int, stepText: String) -> Unit)? = null,
  ): TrailblazeToolResult {
    for ((index, prompt) in prompts.withIndex()) {
      onStepProgress?.invoke(index + 1, prompts.size, prompt.prompt)
      // Rides into every failure message so CI logs can say WHERE the trail died
      // without the reader cross-referencing the trail file.
      val stepLabel = "step ${index + 1} of ${prompts.size}"
      val isTrailhead = prompt.isTrailheadStep()
      if (isTrailhead) openTrailheadRun(prompt)
      if (isTrailhead) {
        trailStartMs = null
        enterHistorySection(HistorySectionKind.TRAILHEAD, trailheadSectionName(prompt))
      } else {
        enterTrailSection()
      }
      if (useRecordedSteps && prompt.canPromptStepUseRecording()) {
        runRecordedPrompt(prompt, selfHeal, stepLabel, index)
      } else {
        runAiPrompt(prompt, stepLabel)
      }
      if (isTrailhead) {
        val returnedAt = System.currentTimeMillis()
        markTrailStarted(returnedAt)
        // The trail starts as the trailhead returns; its section opens with the first trail step.
        if (inTrail) trailStartMs = returnedAt
      }
    }
    return TrailblazeToolResult.Success()
  }

  private suspend fun runRecordedPrompt(
    prompt: PromptStep,
    selfHeal: Boolean,
    stepLabel: String,
    stepIndex: Int,
  ) {
    val stepStartTime = Clock.System.now()
    val stepTaskId = TaskId.generate()
    emitObjectiveStart(prompt)
    ActionTrace.mark(ActionTrace.Boundary.OBJECTIVE_STARTED)
    when (val recordingResult = runRecordedTools(prompt.recording!!.tools)) {
      is PromptRecordingResult.Success -> {
        ActionTrace.mark(ActionTrace.Boundary.RECORDED_TOOLS_DONE)
        emitObjectiveComplete(prompt, stepTaskId, stepStartTime, success = true, failureReason = null)
        ActionTrace.mark(ActionTrace.Boundary.OBJECTIVE_COMPLETED)
      }
      is PromptRecordingResult.Failure -> {
        val failureMessage = recordingResult.failureResult.errorMessageOrToString()
        val failureReason =
          "Recording failed at ${recordingResult.failedTool.name}: $failureMessage"
        // Close the recording-attempt lifecycle with a failed complete BEFORE handing off
        // to self-heal. `trailblazeRunner.recover()` emits its own start/complete pair,
        // so without this every `ObjectiveStartLog` from the recording attempt would be
        // left dangling for downstream progress builders (buildObjectiveProgress pairs
        // completes with the most recent start — a missing complete shows up as a phantom
        // in-progress/failed step in reports).
        emitObjectiveComplete(
          prompt,
          stepTaskId,
          stepStartTime,
          success = false,
          failureReason = failureReason,
        )
        // A trailhead failure is always terminal, even when selfHeal is requested: the trailhead
        // is the deterministic bootstrap that reaches the trail's starting state, so when it
        // fails the trail never began. Routing it into self-heal recovery (or continuing to the
        // next step) only masks the real failure behind a later, unrelated assertion error.
        if (prompt.isTrailheadStep()) {
          throw TrailheadException(
            headline =
              "tool '${recordingResult.failedTool.name}' could not reach the trail's starting state",
            detail = buildTrailheadFailureDetail(prompt, recordingResult, failureMessage),
            payload = (recordingResult.failureResult as? TrailblazeToolResult.Error.ExceptionThrown)
              ?.structuredPayload,
          )
        }
        // A FatalError throws even when selfHeal is requested — see the runPromptSuspend kdoc.
        val fatal = recordingResult.failureResult is TrailblazeToolResult.Error.FatalError
        if (!selfHeal || fatal) {
          throw TrailblazeException(
            buildString {
              appendLine("Failed to run recording for prompt step ($stepLabel):")
              appendLine("  prompt: ${prompt.prompt}")
              appendLine(
                "  recorded tools: ${prompt.recording!!.tools.joinToString(", ") { it.name }}"
              )
              appendLine("  failed tool: ${recordingResult.failedTool.name}")
              appendLine("  failure: $failureMessage")
              if (fatal && selfHeal) {
                appendLine("  (fatal tool error — self-heal skipped)")
              }
            },
          )
        }
        markSelfHealUsed(prompt, recordingResult, stepIndex)
        // Suspending, so the healing agent's tools are cancelled with the trail.
        val status = trailblazeRunner.recoverSuspend(prompt, recordingResult)
        throwIfTerminalFailure(prompt, status, stepLabel)
      }
    }
  }

  private suspend fun runAiPrompt(prompt: PromptStep, stepLabel: String) {
    val status = trailblazeRunner.runSuspend(prompt)
    throwIfTerminalFailure(prompt, status, stepLabel)
  }

  private fun throwIfTerminalFailure(prompt: PromptStep, status: AgentTaskStatus, stepLabel: String) {
    // Assign to a `val` to force expression-context exhaustiveness over the sealed
    // AgentTaskStatus hierarchy. A new subtype will then fail the compile instead of silently
    // falling through here as a (wrong) success.
    @Suppress("UNUSED_VARIABLE")
    val exhaustive: Unit = when (status) {
      is ObjectiveComplete -> Unit
      is AgentTaskStatus.Failure -> {
        val statusDetail = buildString {
          appendLine("Status Type: ${status::class.java.name}")
          appendLine("Status: ${TrailblazeJsonInstance.encodeToString(status)}")
        }
        // Same fail-loudly contract as the recorded path: an NL-only trailhead the AI could not
        // satisfy means the trail never reached its starting state.
        if (prompt.isTrailheadStep()) {
          throw TrailheadException(
            headline = "could not reach the trail's starting state: ${prompt.prompt}",
            detail = statusDetail,
          )
        }
        throw TrailblazeException(
          buildString {
            appendLine("Failed to successfully run prompt with AI ($stepLabel) ${TrailblazeJsonInstance.encodeToString(prompt)}")
            append(statusDetail)
          },
        )
      }
      is AgentTaskStatus.InProgress,
      is AgentTaskStatus.McpScreenAnalysis,
      -> Unit
    }
  }

  private fun markSelfHealUsed(
    prompt: PromptStep,
    recordingResult: PromptRecordingResult.Failure,
    stepIndex: Int,
  ) {
    val logger = trailblazeLogger ?: return
    val session = try { sessionProvider?.invoke() } catch (_: Exception) { null } ?: return
    val updated = logger.logSelfHealInvoked(session, prompt, recordingResult, stepIndex)
    sessionUpdater?.invoke(updated)
  }

  private suspend fun runRecordedTools(
    tools: List<TrailblazeToolYamlWrapper>
  ): PromptRecordingResult {
    // The per-tool loop is unchanged whether or not batching is wired — only the execution-context
    // lifetime differs. When [sharedToolBatch] is wired, the whole loop runs inside one shared
    // tool-batch scope so every `runTrailblazeTool(listOf(tool))` below reuses ONE context + ONE
    // snapshot frame (see [sharedToolBatch]'s docs). When null, it runs as-is (per-tool contexts).
    val replay: suspend () -> PromptRecordingResult = replay@{
      val successfulTools = mutableListOf<TrailblazeToolYamlWrapper>()
      for (tool in tools) {
        // Long recordings should abort promptly on trail cancellation (timeout / user abort).
        currentCoroutineContext().ensureActive()
        // Pre-tool capture hook (off by default; flipped on for Maestro→accessibility migration
        // captures via [InstrumentationArgUtil.shouldCaptureSecondaryTree]). Wrapped in
        // try/catch so a hook failure can't sink the recording — the hook is logging-only.
        // CancellationException is rethrown so trail timeout / user-abort still propagates
        // through the hook layer — the catch is for observability bugs, not flow control.
        try {
          onBeforeRecordedTool?.invoke(tool.trailblazeTool)
        } catch (e: kotlinx.coroutines.CancellationException) {
          throw e
        } catch (e: Exception) {
          // Swallow — hook is observational. Surface in logs, not in test results.
          @Suppress("PrintStackTrace") e.printStackTrace()
        }
        val result = runTrailblazeTool(listOf(tool.trailblazeTool))
        if (result is TrailblazeToolResult.Error) {
          return@replay PromptRecordingResult.Failure(
            successfulTools = successfulTools,
            failedTool = tool,
            failureResult = result,
          )
        }
        // Post-tool capture hook (success path only). Same try/catch shape as the pre-hook:
        // hook is observational, must not abort the recording; cancellation propagates so
        // outer trail-timeout / abort still works.
        try {
          onAfterRecordedTool?.invoke(tool.trailblazeTool)
        } catch (e: kotlinx.coroutines.CancellationException) {
          throw e
        } catch (e: Exception) {
          @Suppress("PrintStackTrace") e.printStackTrace()
        }
        successfulTools.add(tool)
      }
      PromptRecordingResult.Success(tools)
    }
    return sharedToolBatch?.invoke(replay) ?: replay()
  }

  private fun emitObjectiveStart(step: PromptStep) {
    val logger = trailblazeLogger ?: return
    val session = try { sessionProvider?.invoke() } catch (_: Exception) { null } ?: return
    logger.log(session, ObjectiveLogHelper.createStartLog(step, session.sessionId))
  }

  private fun emitObjectiveComplete(
    step: PromptStep,
    taskId: TaskId,
    stepStartTime: kotlinx.datetime.Instant,
    success: Boolean,
    failureReason: String?,
  ) {
    val logger = trailblazeLogger ?: return
    val session = try { sessionProvider?.invoke() } catch (_: Exception) { null } ?: return
    logger.log(
      session,
      ObjectiveLogHelper.createCompleteLog(
        step = step,
        taskId = taskId,
        stepStartTime = stepStartTime,
        sessionId = session.sessionId,
        success = success,
        failureReason = failureReason,
      ),
    )
  }

  private fun PromptStep.canPromptStepUseRecording(): Boolean = recordable && recording != null

  private fun PromptStep.isTrailheadStep(): Boolean = this is DirectionStep && isTrailhead

  /**
   * The detail body under [TrailheadException]'s self-contained first line: the full tool call
   * (name + args) and the underlying failure, for the complete report.
   */
  private fun buildTrailheadFailureDetail(
    prompt: PromptStep,
    recordingResult: PromptRecordingResult.Failure,
    failureMessage: String,
  ): String = buildString {
    appendLine("  trailhead step: ${prompt.prompt}")
    appendLine("  failed tool call: ${recordingResult.failedTool.trailblazeTool}")
    appendLine("  failure: $failureMessage")
    appendLine(
      "The run was aborted before any trail steps ran. Fix the trailhead (or the device state " +
        "it needs) before debugging the trail itself.",
    )
  }

  private fun TrailblazeToolResult.errorMessageOrToString(): String =
    (this as? TrailblazeToolResult.Error)?.errorMessage ?: toString()
}
