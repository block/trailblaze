package xyz.block.trailblaze.mcp.agent

import ai.koog.prompt.executor.clients.LLMClient
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.Clock
import xyz.block.trailblaze.KoogRunnableAgent
import xyz.block.trailblaze.agent.model.AgentTaskStatus
import xyz.block.trailblaze.agent.model.AgentTaskStatusData
import xyz.block.trailblaze.agent.model.PromptRecordingResult
import xyz.block.trailblaze.agent.model.PromptStepStatus
import xyz.block.trailblaze.api.ScreenState
import xyz.block.trailblaze.api.TestAgentRunner
import xyz.block.trailblaze.llm.TrailblazeLlmModel
import xyz.block.trailblaze.logs.client.TrailblazeLog
import xyz.block.trailblaze.logs.client.TrailblazeLogger
import xyz.block.trailblaze.logs.client.TrailblazeSession
import xyz.block.trailblaze.logs.model.TaskId
import xyz.block.trailblaze.logs.model.TraceId
import xyz.block.trailblaze.prompt.withPerStepSystemPromptContext
import xyz.block.trailblaze.prompt.withTrailContext
import xyz.block.trailblaze.toolcalls.TrailblazeToolRepo
import xyz.block.trailblaze.toolcalls.TrailblazeToolResult
import xyz.block.trailblaze.toolcalls.TrailblazeToolSetCatalog
import xyz.block.trailblaze.toolcalls.isVerificationToolInstance
import xyz.block.trailblaze.toolcalls.withRecordingSecretsMasked
import xyz.block.trailblaze.utils.ElementComparator
import xyz.block.trailblaze.yaml.PromptStep
import xyz.block.trailblaze.yaml.VerificationStep

/**
 * Adapter that exposes the Koog strategy-graph agent behind the [TestAgentRunner] interface, so it
 * participates in the per-step trail loop.
 *
 * ## Why this exists — uniform deterministic replay
 *
 * Trailblaze's value prop is "blaze once, trail forever": a recorded prompt step replays its captured
 * tool sequence with **zero LLM calls**, and only unrecorded steps need an agent. That replay lives in
 * [xyz.block.trailblaze.rules.TrailblazeRunnerUtil.runPromptSuspend] and is **agent-agnostic** — it
 * replays when a recording exists and only delegates the *unrecorded* step to whatever [TestAgentRunner]
 * is configured. By implementing that interface, the agent gets deterministic replay for free. The
 * agent is purely the natural-language brain for unrecorded steps.
 *
 * Each call delegates to [runPromptsWithKoogStrategyGraph] with a **single** step — the Koog graph's own
 * minimal-context pruning (latest-screen-only) means there's negligible loss versus running a whole block
 * as one conversation.
 *
 * @param agent the driver agent that executes tools — any [KoogRunnableAgent]; in a multi-device
 *   session this is the host runner's routing agent, so dispatch follows a `switchDevice` handover.
 * @param toolRepo the session tool repo the Koog graph builds its registry from.
 * @param screenStateProvider live screen state (the agent's perception + `{{device_description}}`).
 * @param elementComparator selector/element matching used by the driver dispatch.
 * @param llmClient the Koog LLM client for completions.
 * @param trailblazeLlmModel the model to use (and for cost/token reporting).
 * @param logger session logger for the per-request `TrailblazeLlmRequestLog`.
 * @param sessionProvider resolves the active session at call time (it may not exist at construction).
 * @param maxLlmCalls optional per-step budget, counted in requests sent to the model (not in graph
 *   iterations); null uses [KoogStrategyGraphAgent.DEFAULT_MAX_LLM_CALLS].
 * @param systemPromptTemplate the platform system prompt template (rendered + augmented by the helper);
 *   [appendToSystemPrompt] adds trail `config.context` to it as context, not an instruction (see [withTrailContext]).
 */
class KoogTestAgentRunner(
  private val agent: KoogRunnableAgent,
  private val toolRepo: TrailblazeToolRepo,
  override val screenStateProvider: () -> ScreenState,
  private val elementComparator: ElementComparator,
  private val llmClient: LLMClient,
  private val trailblazeLlmModel: TrailblazeLlmModel,
  private val logger: TrailblazeLogger,
  private val sessionProvider: () -> TrailblazeSession,
  private val maxLlmCalls: Int? = null,
  private val systemPromptTemplate: String,
  /** Where the decision engine's settings are read; see [runPromptsWithKoogStrategyGraph]. */
  private val decisionSettings: (String) -> String? = System::getenv,
  /** Tools the LLM is shown even when the decision engine hides tools; see [runPromptsWithKoogStrategyGraph]. */
  val alwaysShownTools: Set<String> = emptySet(),
) : TestAgentRunner {

  /** Dynamic session context re-read before each step (e.g. roster + active device). */
  var perStepSystemPromptContextProvider: (() -> String?)? = null

  /** Trail `config.context` added via [appendToSystemPrompt], cleared by [resetSystemPrompt]. */
  private var trailContexts: List<String> = emptyList()

  override fun run(
    prompt: PromptStep,
    stepStatus: PromptStepStatus,
  ): AgentTaskStatus = runBlocking { runSuspend(prompt, stepStatus) }

  override suspend fun runSuspend(
    prompt: PromptStep,
    stepStatus: PromptStepStatus,
  ): AgentTaskStatus = blaze(prompt)

  /**
   * Self-heal entry: a recorded replay failed and the trail asked to recover. KOOG simply re-blazes the
   * step against the *current* screen (where the recording left off). The [recordingResult] action
   * history isn't replayed into the prompt — Koog's perception is the live screen, not a transcript.
   * A failed assertion is healed as a verification; see [healObjectiveStep].
   */
  override fun recover(
    promptStep: PromptStep,
    recordingResult: PromptRecordingResult.Failure,
  ): AgentTaskStatus = runBlocking { recoverSuspend(promptStep, recordingResult) }

  override suspend fun recoverSuspend(
    promptStep: PromptStep,
    recordingResult: PromptRecordingResult.Failure,
  ): AgentTaskStatus = blaze(promptStep, healObjectiveStep(promptStep, recordingResult))

  override fun appendToSystemPrompt(context: String) {
    trailContexts = trailContexts + context
  }

  override fun resetSystemPrompt() {
    trailContexts = emptyList()
  }

  /** Runs [objectiveStep] through the graph while the logs name [prompt], the step as written. */
  private suspend fun blaze(prompt: PromptStep, objectiveStep: PromptStep = prompt): AgentTaskStatus {
    val startTime = Clock.System.now()
    // Fresh per objective, and owned HERE rather than inside the graph run: the case worth
    // instrumenting is the one where the run throws, and the record has to survive that.
    val instrumentation = KoogRunInstrumentation()
    // Emit the objective lifecycle logs the AI path is responsible for — the shared per-step loop
    // (TrailblazeRunnerUtil) only emits these on the RECORDED branch and delegates the unrecorded
    // (AI) branch to the agent. Without this pair,
    // report/progress builders (which pair Start↔Complete) and recording-generation step grouping
    // can't segment a KOOG-blazed step.
    val session = sessionProvider()
    logger.log(
      session,
      TrailblazeLog.ObjectiveStartLog(
        promptStep = prompt.withRecordingSecretsMasked(),
        session = session.sessionId,
        timestamp = startTime,
      ),
    )
    // One trace id per step so this step's LLM request and every tool call it triggers share it —
    // otherwise runTrailblazeTools generates a fresh id per dispatch and report/storyboard code that
    // joins LLM + tool activity by traceId can't correlate them (or mark the actions AI-generated).
    val traceId = TraceId.generate(TraceId.Companion.TraceOrigin.TOOL)
    var status: AgentTaskStatus? = null
    var thrown: Throwable? = null
    try {
      val result = runPromptsWithKoogStrategyGraph(
        promptSteps = listOf(objectiveStep),
        agent = agent,
        toolRepo = toolRepo,
        screenStateProvider = screenStateProvider,
        elementComparator = elementComparator,
        llmClient = llmClient,
        trailblazeLlmModel = trailblazeLlmModel,
        logger = logger,
        session = session,
        traceId = traceId,
        maxLlmCalls = maxLlmCalls,
        systemPromptTemplate = systemPromptTemplate.withTrailContext(trailContexts).withPerStepSystemPromptContext(
          perStepSystemPromptContextProvider?.invoke(),
        ),
        instrumentation = instrumentation,
        decisionSettings = decisionSettings,
        alwaysShownTools = alwaysShownTools,
      )
      status = result.toAgentTaskStatus(prompt, startTime, instrumentation)
      return status
    } catch (t: Throwable) {
      // Capture and re-throw unchanged: the caller's handling of an exhausted budget / LLM error is
      // unaffected, but the `finally` below can now name what went wrong instead of guessing.
      thrown = t
      throw t
    } finally {
      // Always close the objective lifecycle so the ObjectiveStartLog above is never left dangling
      // for report/progress builders that pair Start↔Complete — even if the run THREW (e.g.
      // max-iterations or an LLM error). On a throw `status` is still null, so synthesize a failed
      // one. (The legacy AI path skips its complete log on a throw; this is strictly better.)
      // Into the SESSION LOG, not the console: the console line is dropped entirely under
      // `Console.enableQuietMode` (every CLI command that isn't --verbose), and an A/B comparison
      // reads session logs, not stdout. This is the only surface carrying the peak prompt estimate.
      logger.log(
        session,
        TrailblazeLog.TrailblazeProgressLog(
          eventType = KOOG_RUN_EVENT_TYPE,
          description = instrumentation.describeRun(),
          session = session.sessionId,
          timestamp = Clock.System.now(),
        ),
      )
      val completeStatus = status ?: AgentTaskStatus.Failure.ObjectiveFailed(
        statusData = AgentTaskStatusData(
          taskId = TaskId.generate(),
          prompt = prompt.prompt,
          callCount = instrumentation.llmCallsCompleted,
          taskStartTime = startTime,
          totalDurationMs = (Clock.System.now() - startTime).inWholeMilliseconds,
        ),
        // Names the node that threw, so a failed session says which part of the graph broke rather
        // than reporting every failure as the same "ended without reporting a status".
        llmExplanation = instrumentation.describeThrow(thrown),
      )
      logger.log(
        session,
        TrailblazeLog.ObjectiveCompleteLog(
          promptStep = prompt.withRecordingSecretsMasked(),
          objectiveResult = completeStatus,
          session = session.sessionId,
          timestamp = Clock.System.now(),
        ),
      )
    }
  }

  private fun TrailblazeToolResult.toAgentTaskStatus(
    prompt: PromptStep,
    startTime: kotlinx.datetime.Instant,
    instrumentation: KoogRunInstrumentation,
  ): AgentTaskStatus {
    val statusData = AgentTaskStatusData(
      taskId = TaskId.generate(),
      prompt = prompt.prompt,
      // The per-step LLM round count, counted at Koog's own pipeline. This does
      // NOT affect cost/token reporting — those come from the per-request TrailblazeLlmRequestLog
      // the LoggingLlmClient emits inside runPromptsWithKoogStrategyGraph, independent of statusData.
      callCount = instrumentation.llmCallsCompleted,
      taskStartTime = startTime,
      totalDurationMs = (Clock.System.now() - startTime).inWholeMilliseconds,
    )
    return toKoogAgentTaskStatus(statusData)
  }

  companion object {
    /** `eventType` of the per-objective run readout, so an A/B comparison can grep one string. */
    const val KOOG_RUN_EVENT_TYPE = "KoogRun"
  }
}

/**
 * The step a self-heal hands the graph: [promptStep] itself, unless every recorded tool replay didn't
 * get through (the failed one and all after it) is an assertion. Then only checks are left, so the heal
 * runs as a [VerificationStep]: assertion tools only, and no COMPLETED until one passes. With the full
 * surface, healing an asserting `step:` re-drove the flow it was checking: one tapped through the
 * form it was meant to check and submitted it, and another reported COMPLETED from a screenshot alone.
 * An action still left keeps the full surface: a verify-only heal would pass without ever running it.
 * So does a memory assertion (`assertEquals`, `assertMath`, ...): the verify surface doesn't carry the
 * memory toolset, so a verify-only heal could never re-run that check.
 */
private const val MEMORY_TOOLSET_ID = "memory"

internal fun healObjectiveStep(
  promptStep: PromptStep,
  recordingResult: PromptRecordingResult.Failure,
): PromptStep {
  val unreplayed = promptStep.recording?.tools.orEmpty().drop(recordingResult.successfulTools.size)
  val memoryTools = TrailblazeToolSetCatalog.entryToolClasses(MEMORY_TOOLSET_ID)
  val onlyChecksLeft = unreplayed.isNotEmpty() &&
    unreplayed.all { it.trailblazeTool.isVerificationToolInstance() && it.trailblazeTool::class !in memoryTools }
  return if (promptStep !is VerificationStep && onlyChecksLeft) {
    VerificationStep(verify = promptStep.prompt, maxRetries = promptStep.maxRetries)
  } else {
    promptStep
  }
}

/**
 * Pure mapping from a step's [TrailblazeToolResult] to an [AgentTaskStatus], factored out of
 * [KoogTestAgentRunner] so it's unit-testable without running the graph. A [TrailblazeToolResult.Success]
 * becomes [AgentTaskStatus.Success.ObjectiveComplete]; any [TrailblazeToolResult.Error] becomes
 * [AgentTaskStatus.Failure.ObjectiveFailed] carrying the error message. (The Success/Error decision
 * itself is made upstream by `resolveKoogObjectiveResult`.)
 */
internal fun TrailblazeToolResult.toKoogAgentTaskStatus(statusData: AgentTaskStatusData): AgentTaskStatus =
  when (this) {
    is TrailblazeToolResult.Success -> AgentTaskStatus.Success.ObjectiveComplete(
      statusData = statusData,
      llmExplanation = message ?: "Koog strategy graph completed the objective",
    )
    is TrailblazeToolResult.Error -> AgentTaskStatus.Failure.ObjectiveFailed(
      statusData = statusData,
      llmExplanation = errorMessage,
    )
  }
