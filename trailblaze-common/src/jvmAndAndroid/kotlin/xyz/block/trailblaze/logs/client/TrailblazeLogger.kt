package xyz.block.trailblaze.logs.client

import ai.koog.agents.core.tools.ToolDescriptor
import java.util.concurrent.ConcurrentHashMap
import ai.koog.prompt.message.AttachmentContent
import ai.koog.prompt.message.AttachmentSource
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.MessagePart
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import xyz.block.trailblaze.agent.ProgressEventListener
import xyz.block.trailblaze.agent.TokenUsage
import xyz.block.trailblaze.agent.TrailblazeProgressEvent
import xyz.block.trailblaze.agent.model.PromptRecordingResult
import xyz.block.trailblaze.agent.model.PromptStepStatus
import xyz.block.trailblaze.api.ImageFormatDetector
import xyz.block.trailblaze.api.ScreenState
import xyz.block.trailblaze.http.CachedTokenCaptureInterceptor
import xyz.block.trailblaze.llm.CachedTokenExtractor
import xyz.block.trailblaze.llm.LlmRequestUsageAndCost
import xyz.block.trailblaze.llm.LlmTokenBreakdownEstimator
import xyz.block.trailblaze.llm.TrailblazeLlmModel
import xyz.block.trailblaze.logs.client.TrailblazeLog.TrailblazeLlmRequestLog.Action
import xyz.block.trailblaze.logs.model.SessionId
import xyz.block.trailblaze.logs.model.TraceId
import xyz.block.trailblaze.logs.model.TrailblazeLlmMessage
import xyz.block.trailblaze.toolcalls.TrailblazeKoogTool.Companion.toTrailblazeToolDescriptor
import xyz.block.trailblaze.toolcalls.TrailblazeToolDescriptor
import xyz.block.trailblaze.toolcalls.sensitiveValues
import xyz.block.trailblaze.toolcalls.withRecordingSecretsMasked
import xyz.block.trailblaze.toolcalls.withToolsMasked
import xyz.block.trailblaze.util.Console
import xyz.block.trailblaze.yaml.PromptStep

/**
 * Stateless logger that emits log events for a specific session.
 * All methods require an explicit [TrailblazeSession] parameter.
 *
 * This implementation separates session management from logging.
 * Use [TrailblazeSessionManager] to manage session lifecycle.
 *
 * ## Key Features
 * - **No session state**: Session is passed as parameter to each method
 * - **Immutability**: Returns updated session when state changes (e.g., fallback)
 * - **Thread-safe**: Stateless design eliminates synchronization needs
 * - **Testable**: Easy to test with explicit session parameter
 *
 * ## Usage
 * ```kotlin
 * val logEmitter = LogEmitterBuilder()
 *     .add { log -> sendToServer(log) }
 *     .build()
 * val logger = TrailblazeLogger(logEmitter, screenStateLogger)
 *
 * val session = sessionManager.startSession("MyTest")
 * logger.log(session, someLog)
 * ```
 *
 * @param logEmitter The emitter for delivering logs to backends
 * @param screenStateLogger The logger for storing screenshot data
 */
class TrailblazeLogger(
  private val logEmitter: LogEmitter,
  private val screenStateLogger: ScreenStateLogger,
) {

  /**
   * Writes each session's tool descriptors once instead of once per LLM request.
   *
   * The MCP sampling producer keeps its own instance of the same type — deliberately, since the
   * two write through different sinks. Each therefore emits its own copy of a catalog they both
   * see, which costs a duplicate log and nothing else: readers key catalogs by id, and the id is
   * a content hash, so both copies resolve identically.
   */
  private val toolCatalogEmitter = TrailblazeToolCatalogEmitter()

  /** Sessions whose failure screenshot is already logged; see [logFailureSnapshot]. */
  private val failureSnapshotSessions: MutableSet<SessionId> = ConcurrentHashMap.newKeySet()

  /**
   * Logs [screenState] as [session]'s failure screenshot. A failed trail's teardown runs before
   * the session ends and can change the screen, so the runner takes this first and the
   * end-of-run capture skips it ([hasFailureSnapshot]).
   */
  fun logFailureSnapshot(session: TrailblazeSession, screenState: ScreenState): String? =
    logSnapshot(session, screenState, displayName = FAILURE_SNAPSHOT_NAME)
      ?.also { failureSnapshotSessions += session.sessionId }

  fun hasFailureSnapshot(sessionId: SessionId): Boolean = sessionId in failureSnapshotSessions

  /**
   * Emits a log event for the given session.
   *
   * @param session The session this log belongs to
   * @param log The log event to emit
   */
  fun log(session: TrailblazeSession, log: TrailblazeLog) {
    // Every session log is written through here, so this is where a secret a tool handled is kept
    // out of the session wherever it travelled — see [SessionSecrets].
    val safe = SessionSecrets.scrub(session.sessionId, log) ?: return
    SessionStartRecords.observe(safe)
    logEmitter.emit(safe)
  }

  /**
   * Saves a screenshot file and logs the screen state.
   *
   * @param session The session this screenshot belongs to
   * @param screenState The screen state containing screenshot bytes
   * @param capturedAt When [screenState] was captured, for a caller that logs it later than that.
   *   Names the file. Defaults to now.
   * @return The filename where the screenshot was stored, or null if no screenshot
   */
  fun logScreenState(
    session: TrailblazeSession,
    screenState: ScreenState,
    capturedAt: Instant? = null,
  ): String? {
    val screenshotBytes = screenState.screenshotBytes ?: return null
    // A degraded device can return non-null empty/sub-header bytes; reject them so no 0-byte
    // image and no screenshot-less log is written.
    if (screenshotBytes.size < MIN_IMAGE_HEADER_BYTES) return null

    val imageFormat = ImageFormatDetector.detectFormat(screenshotBytes)
    val timestamp = capturedAt ?: Clock.System.now()
    val screenshotFileName = buildScreenshotFileName(
      sessionId = session.sessionId.value,
      epochMs = timestamp.toEpochMilliseconds(),
      ext = imageFormat.fileExtension,
    )

    val screenStateLog = TrailblazeScreenStateLog(
      fileName = screenshotFileName,
      sessionId = session.sessionId,
      screenState = screenState,
    )
    screenStateLogger.logScreenState(screenStateLog)

    return screenshotFileName
  }

  /**
   * Logs a snapshot with clean screenshot and view hierarchy.
   *
   * @param session The session this snapshot belongs to
   * @param screenState The screen state containing clean screenshot and view hierarchy
   * @param displayName Optional human-readable name for this snapshot (e.g., "login_screen").
   *                    Shown in the snapshot viewer UI. Does not affect the actual filename.
   * @param capturedAt When [screenState] was captured, for a caller that logs it later than that.
   *   Becomes the snapshot's timestamp and names its file, so the report still places it before
   *   the tool it shows the screen for. Defaults to now.
   * @return The filename where the snapshot was stored, or null if no screenshot available
   */
  fun logSnapshot(
    session: TrailblazeSession,
    screenState: ScreenState,
    displayName: String? = null,
    traceId: TraceId? = null,
    capturedAt: Instant? = null,
  ): String? {
    val screenshotFileName = logScreenState(session, screenState, capturedAt) ?: return null

    // If the screenState was captured in migration mode, the producer wraps it in
    // [MigrationScreenState] (the decorator delegates everything else to the primary
    // state, so runtime tools and reports are unaffected). Pull the side-channel
    // accessibility tree off the decorator here so it lands on the snapshot log without
    // any interface change to ScreenState. Null for every non-migration capture.
    val driverMigrationTreeNode =
      (screenState as? xyz.block.trailblaze.api.MigrationScreenState)?.driverMigrationTreeNode
    log(
      session,
      TrailblazeLog.TrailblazeSnapshotLog(
        displayName = displayName,
        screenshotFile = screenshotFileName,
        viewHierarchy = screenState.viewHierarchy,
        trailblazeNodeTree = screenState.trailblazeNodeTree,
        driverMigrationTreeNode = driverMigrationTreeNode,
        viewHierarchyText = screenState.viewHierarchyTextRepresentation,
        captureCoverage = screenState.captureCoverage,
        deviceWidth = screenState.deviceWidth,
        deviceHeight = screenState.deviceHeight,
        session = session.sessionId,
        timestamp = capturedAt ?: Clock.System.now(),
        traceId = traceId,
      )
    )

    return screenshotFileName
  }

  /**
   * Logs an attempt to use self-heal.
   * Returns a new session with self-heal marked as used.
   *
   * ## Important
   * This method returns an **updated session** with the fallback flag set.
   * You must use the returned session for subsequent operations:
   *
   * ```kotlin
   * var currentSession = session
   * currentSession = logger.logSelfHealInvoked(currentSession, promptStep, recordingResult)
   * // Use currentSession from now on, not the original session
   * ```
   *
   * @param session The current session
   * @param promptStep The prompt step that failed
   * @param recordingResult The recording failure result
   * @return A new session with self-heal marked as used
   */
  fun logSelfHealInvoked(
    session: TrailblazeSession,
    promptStep: PromptStep,
    recordingResult: PromptRecordingResult.Failure,
    stepIndex: Int,
  ): TrailblazeSession {
    // The failure result can repeat a call's values (its command, an error message). They are
    // masked by value here, short ones too: session-wide scrubbing skips values under 8 chars.
    val declared = (promptStep.recording?.tools.orEmpty() + recordingResult.successfulTools + recordingResult.failedTool)
      .sensitiveValues()
    val masked = recordingResult.withToolsMasked()
    val selfHeal = TrailblazeLog.SelfHealInvokedLog(
      promptStep = promptStep.withRecordingSecretsMasked(),
      session = session.sessionId,
      timestamp = Clock.System.now(),
      recordingResult = masked.copy(failureResult = SessionSecrets.scrubValues(masked.failureResult, declared)),
      stepIndex = stepIndex,
    )
    log(session, selfHeal)
    return session.withSelfHealUsed()
  }

  /**
   * Logs an LLM request with all associated metadata.
   *
   * This includes:
   * - LLM messages (request and response)
   * - Tool descriptors and actions
   * - Token usage and cost
   * - Screenshot
   * - View hierarchy
   * - Timing information
   *
   * @param session The current session
   * @param koogLlmRequestMessages The request messages sent to the LLM
   * @param stepStatus The current prompt step status
   * @param trailblazeLlmModel The LLM model used
   * @param response The LLM response messages
   * @param startTime When the request started
   * @param traceId The trace ID for this request
   * @param toolDescriptors The tools available to the LLM
   */
  fun logLlmRequest(
    session: TrailblazeSession,
    koogLlmRequestMessages: List<Message>,
    stepStatus: PromptStepStatus,
    trailblazeLlmModel: TrailblazeLlmModel,
    response: Message.Assistant,
    startTime: Instant,
    traceId: TraceId,
    toolDescriptors: List<ToolDescriptor>,
    requestContext: TrailblazeLog.LlmRequestContext,
    tokenUsage: TokenUsage? = null, // Optional: pass directly from SamplingResult
    llmRequestLabel: String? = null,
  ) {
    val toolCalls = response.parts.filterIsInstance<MessagePart.Tool.Call>()
    // The raw screenshot, never the set-of-mark variant the model was sent: a log is read as what
    // the screen showed (reports, string crops, waypoint examples), and the marks cover the UI.
    val screenshotFilename = logScreenState(session, stepStatus.currentScreenState)

    val toolOptions = toolDescriptors
      .map { it.toTrailblazeToolDescriptor() }
      .sortedBy { it.name }
    // Sorted above, so the id tracks the tool SET and not the registry's enumeration order.
    val toolCatalogId = emitToolCatalogIfNew(session, toolOptions, startTime)
    val endTime = Clock.System.now()

    // Use provided token usage, or extract from response metaInfo
    val usage = response.metaInfo
    val inputTokens = tokenUsage?.inputTokens ?: usage?.inputTokensCount?.toLong() ?: 0L
    val outputTokens = tokenUsage?.outputTokens ?: usage?.outputTokensCount?.toLong() ?: 0L
    // Try Koog's native metadata first (future KG-656 support), then fall back to
    // our OkHttp interceptor which captures cached token data from raw API responses.
    // The interceptor correlates by (inputTokens, outputTokens) so concurrent sessions
    // don't mix up each other's data.
    val cachedTokenMetadata = usage?.metadata
      ?: CachedTokenCaptureInterceptor.getByTokenCounts(inputTokens, outputTokens)
    val cacheReadTokens = CachedTokenExtractor.extractCacheReadTokens(cachedTokenMetadata)
    val cacheCreationTokens = CachedTokenExtractor.extractCacheCreationTokens(cachedTokenMetadata)

    val promptCost = LlmRequestUsageAndCost.calculatePromptCost(
      inputTokens = inputTokens,
      cacheReadInputTokens = cacheReadTokens,
      model = trailblazeLlmModel,
    )
    val completionCost = outputTokens * trailblazeLlmModel.outputCostPerOneMillionTokens / 1_000_000.0
    Console.log(
      "[LLM Cost] input=$inputTokens cached=$cacheReadTokens " +
        "model=${trailblazeLlmModel.modelId} " +
        "inputRate=${trailblazeLlmModel.inputCostPerOneMillionTokens} " +
        "cachedRate=${trailblazeLlmModel.cachedInputCostPerOneMillionTokens} " +
        "promptCost=$promptCost completionCost=$completionCost " +
        "totalCost=${promptCost + completionCost}"
    )

    val (scaledWidth, scaledHeight) = trailblazeLlmModel.screenshotScalingConfig.computeScaledDimensions(
      originalWidth = stepStatus.currentScreenState.deviceWidth,
      originalHeight = stepStatus.currentScreenState.deviceHeight,
    )
    val tokenBreakdown = if (inputTokens > 0) {
      LlmTokenBreakdownEstimator.estimateBreakdown(
        messages = koogLlmRequestMessages,
        toolDescriptors = toolDescriptors,
        totalInputTokens = inputTokens,
        imageTokenFormula = trailblazeLlmModel.imageTokenFormula,
        imageWidth = scaledWidth,
        imageHeight = scaledHeight,
      )
    } else {
      null
    }

    // Always create usage and cost - even with 0 tokens (e.g., MCP sampling with unknown usage).
    // MCP_SAMPLING provider has 0 cost, so this correctly shows $0.00 for those requests.
    val usageAndCost = LlmRequestUsageAndCost(
      trailblazeLlmModel = trailblazeLlmModel,
      inputTokens = inputTokens,
      outputTokens = outputTokens,
      cacheReadInputTokens = cacheReadTokens,
      cacheCreationInputTokens = cacheCreationTokens,
      promptCost = promptCost,
      completionCost = completionCost,
      inputTokenBreakdown = tokenBreakdown,
    )

    // Side-channel migration tree (see MigrationScreenState). Same logic as logSnapshot —
    // when the screen state was captured in migration mode the decorator carries the
    // accessibility-shape tree alongside the canonical primary; pull it off here so
    // migrate-trail's cursor-scan fallback can read accessibility selectors out of LLM
    // request logs too. Null on every non-migration capture.
    val migrationTree =
      (stepStatus.currentScreenState as? xyz.block.trailblaze.api.MigrationScreenState)
        ?.driverMigrationTreeNode
    log(
      session,
      TrailblazeLog.TrailblazeLlmRequestLog(
        agentTaskStatus = stepStatus.currentStatus.value,
        viewHierarchy = stepStatus.currentScreenState.viewHierarchy,
        trailblazeNodeTree = stepStatus.currentScreenState.trailblazeNodeTree,
        driverMigrationTreeNode = migrationTree,
        instructions = stepStatus.promptStep.prompt,
        trailblazeLlmModel = trailblazeLlmModel,
        llmMessages = (koogLlmRequestMessages + response).toTrailblazeLlmMessages(),
        screenshotFile = screenshotFilename,
        screenshotIsAnnotated = screenshotFilename?.let { false },
        llmResponse = listOf(response),
        llmRequestUsageAndCost = usageAndCost,
        actions = toolCalls.map {
          Action(
            it.tool,
            if (it.args.trim() == "null") {
              JsonObject(emptyMap())
            } else {
              try {
                TrailblazeJsonInstance.decodeFromString(JsonObject.serializer(), it.args)
              } catch (e: Exception) {
                JsonObject(emptyMap())
              }
            },
          )
        },
        timestamp = startTime,
        durationMs = endTime.toEpochMilliseconds() - startTime.toEpochMilliseconds(),
        traceId = traceId,
        deviceWidth = stepStatus.currentScreenState.deviceWidth,
        deviceHeight = stepStatus.currentScreenState.deviceHeight,
        session = session.sessionId,
        // `toolOptions` deliberately left empty — the descriptors live in the catalog log this
        // request points at. Populating both would reintroduce the per-request copy the split removed.
        toolCatalogId = toolCatalogId,
        toolNames = toolOptions.map { it.name },
        requestContext = requestContext,
        llmRequestLabel = llmRequestLabel,
      ),
    )
  }

  /**
   * Emits a [TrailblazeLog.TrailblazeToolCatalogLog] the first time [session] uses [toolOptions],
   * and returns the catalog's id either way.
   *
   * Emitted BEFORE the request log that references it, so the catalog always has a lower log
   * number than its first consumer and a reader streaming the session in order never meets an id
   * it cannot resolve.
   */
  private fun emitToolCatalogIfNew(
    session: TrailblazeSession,
    toolOptions: List<TrailblazeToolDescriptor>,
    timestamp: Instant,
  ): String? = toolCatalogEmitter.emitIfNew(
    sessionId = session.sessionId,
    toolOptions = toolOptions,
    timestamp = timestamp,
  ) { catalogLog -> log(session, catalogLog) }

  /**
   * Tells this logger a catalog it emitted did not reach the place its requests will, so the next
   * request offering that toolset writes it again.
   *
   * A [LogEmitter] reports nothing back, so the sink has to say so: without this, one failed
   * upload leaves every later request in the session naming a catalog the host never received.
   * Call it on the emitting thread — see [TrailblazeToolCatalogEmitter.forget].
   */
  fun toolCatalogNotDelivered(catalogLog: TrailblazeLog.TrailblazeToolCatalogLog) {
    toolCatalogEmitter.forget(catalogLog.session, catalogLog.toolCatalogId)
  }

  /**
   * Helper method to convert Koog messages to Trailblaze format.
   *
   * Koog 1.0.0 collapsed tool-role messages into [MessagePart.Tool] parts that live inside
   * an enclosing [Message.User] (tool results) or [Message.Assistant] (tool calls), so a single
   * inbound message can produce N outbound log entries — one per tool part plus one for any
   * remaining text/attachment content.
   */
  internal fun List<Message>.toTrailblazeLlmMessages(): List<TrailblazeLlmMessage> = flatMap { messageFromHistory ->
    val toolParts = messageFromHistory.parts.filterIsInstance<MessagePart.Tool>()
    val toolEntries = toolParts.map { tool ->
      val (toolRole, body) = when (tool) {
        is MessagePart.Tool.Call -> "tool_use" to tool.args
        is MessagePart.Tool.Result -> "tool_result" to tool.output
      }
      TrailblazeLlmMessage(
        role = toolRole,
        message = buildString {
          appendLine("**${tool.tool}**")
          appendLine("")
          appendLine("```json")
          appendLine(body)
          appendLine("```")
        },
        toolName = tool.tool,
      )
    }

    val attachmentParts = messageFromHistory.parts.filterIsInstance<MessagePart.Attachment>()
    val textParts = messageFromHistory.parts.filterIsInstance<MessagePart.Text>()
    val hasNonToolContent = textParts.isNotEmpty() || attachmentParts.isNotEmpty()
    // Only emit a content entry when there is actual text or attachment content. Previously we
    // also emitted one when `toolParts.isEmpty()`, which produced an empty-body entry for
    // assistant messages whose parts were entirely `MessagePart.Reasoning` (Reasoning is
    // neither Text nor Attachment, so `hasNonToolContent` is false). Reasoning-only entries
    // showed up as blank rows in the log viewer; dropping them is safer than wrapping
    // reasoning text in an entry shape the viewer doesn't know how to render.
    val contentEntry = if (hasNonToolContent) {
      TrailblazeLlmMessage(
        role = messageFromHistory.role.name.lowercase(),
        message = buildString {
          appendLine(textParts.joinToString(separator = "\n") { it.text })
          if (attachmentParts.isNotEmpty()) {
            appendLine("")
            appendLine("Attachments:")
            attachmentParts.forEach { attachment ->
              val source = attachment.source
              val attachmentType = when (source) {
                is AttachmentSource.Audio -> "Audio"
                is AttachmentSource.File -> "File"
                is AttachmentSource.Image -> "Image"
                is AttachmentSource.Video -> "Video"
              }

              val attachmentContentKind = when (val attachmentContent = source.content) {
                is AttachmentContent.Binary.Base64 -> "Binary, ${attachmentContent.base64.length} Base64 Encoded Characters"
                is AttachmentContent.Binary.Bytes -> "Binary, ${attachmentContent.data.size} Bytes"
                is AttachmentContent.PlainText -> "Plain Text, ${attachmentContent.text}"
                is AttachmentContent.URL -> "Url, ${attachmentContent.url}"
              }

              appendLine("- $attachmentType (${source.format}), $attachmentContentKind")
            }
          }
        },
      )
    } else {
      null
    }

    listOfNotNull(contentEntry) + toolEntries
  }

  // region Progress Event Logging (Phase 6)

  /**
   * Logs a progress event for the given session.
   *
   * This converts [TrailblazeProgressEvent] to [TrailblazeLog.TrailblazeProgressLog]
   * and emits it through the log pipeline.
   *
   * ## Usage
   *
   * ```kotlin
   * val event = TrailblazeProgressEvent.StepStarted(
   *   timestamp = System.currentTimeMillis(),
   *   sessionId = session.sessionId.value,
   *   stepIndex = 0,
   *   stepPrompt = "Open the Settings app",
   *   totalSteps = 5,
   * )
   * logger.logProgressEvent(session, event)
   * ```
   *
   * @param session The session this event belongs to
   * @param event The progress event to log
   */
  fun logProgressEvent(session: TrailblazeSession, event: TrailblazeProgressEvent) {
    val (eventType, description, success, stepIndex, totalSteps, progressPercent, durationMs, eventData) =
      extractProgressEventData(event)

    log(
      session,
      TrailblazeLog.TrailblazeProgressLog(
        eventType = eventType,
        description = description,
        success = success,
        stepIndex = stepIndex,
        totalSteps = totalSteps,
        progressPercent = progressPercent,
        durationMs = durationMs,
        eventData = eventData,
        session = session.sessionId,
        timestamp = Instant.fromEpochMilliseconds(event.timestamp),
      ),
    )
  }

  /**
   * Creates a [ProgressEventListener] that logs events for a specific session.
   *
   * This is useful for integrating with [xyz.block.trailblaze.agent.DefaultProgressReporter]
   * or any other component that emits progress events.
   *
   * ## Usage
   *
   * ```kotlin
   * val listener = logger.createProgressListener(session)
   * val reporter = DefaultProgressReporter(listener)
   * // reporter will now log all events to the session
   * ```
   *
   * @param session The session to log events for
   * @return A listener that logs events to this logger
   */
  fun createProgressListener(session: TrailblazeSession): ProgressEventListener {
    return object : ProgressEventListener {
      override fun onProgressEvent(event: TrailblazeProgressEvent) {
        logProgressEvent(session, event)
      }
    }
  }

  /**
   * Extracts structured data from a progress event for logging.
   *
   * @return A tuple of (eventType, description, success, stepIndex, totalSteps, progressPercent, durationMs, eventData)
   */
  private fun extractProgressEventData(
    event: TrailblazeProgressEvent
  ): ProgressEventLogData = when (event) {
    is TrailblazeProgressEvent.ExecutionStarted -> ProgressEventLogData(
      eventType = "ExecutionStarted",
      description = "Started execution: ${event.objective}",
      success = null,
      stepIndex = null,
      totalSteps = null,
      progressPercent = 0,
      durationMs = 0L,
      eventData = buildJsonObject {
        put("objective", event.objective)
        put("agentImplementation", event.agentImplementation.name)
        put("hasTaskPlan", event.hasTaskPlan)
      },
    )

    is TrailblazeProgressEvent.ExecutionCompleted -> ProgressEventLogData(
      eventType = "ExecutionCompleted",
      description = if (event.success) "Execution completed successfully" else "Execution failed: ${event.errorMessage}",
      success = event.success,
      stepIndex = null,
      totalSteps = null,
      progressPercent = if (event.success) 100 else null,
      durationMs = event.totalDurationMs,
      eventData = buildJsonObject {
        put("totalActions", event.totalActions)
        event.errorMessage?.let { put("errorMessage", it) }
      },
    )

    is TrailblazeProgressEvent.StepStarted -> ProgressEventLogData(
      eventType = "StepStarted",
      description = "Step ${event.stepIndex + 1}/${event.totalSteps}: ${event.stepPrompt}",
      success = null,
      stepIndex = event.stepIndex,
      totalSteps = event.totalSteps,
      progressPercent = ((event.stepIndex.toFloat() / event.totalSteps) * 100).toInt(),
      durationMs = 0L,
      eventData = buildJsonObject {
        put("stepPrompt", event.stepPrompt)
        put("estimatedDurationMs", event.estimatedDurationMs)
      },
    )

    is TrailblazeProgressEvent.StepCompleted -> ProgressEventLogData(
      eventType = "StepCompleted",
      description = "Completed step ${event.stepIndex + 1}${if (event.usedRecording) " (recording)" else " (AI)"}",
      success = event.success,
      stepIndex = event.stepIndex,
      totalSteps = null,
      progressPercent = null,
      durationMs = event.durationMs,
      eventData = buildJsonObject {
        put("usedRecording", event.usedRecording)
        event.errorMessage?.let { put("errorMessage", it) }
      },
    )

    is TrailblazeProgressEvent.SubtaskProgress -> ProgressEventLogData(
      eventType = "SubtaskProgress",
      description = "Subtask ${event.subtaskIndex + 1}/${event.totalSubtasks}: ${event.subtaskName} (${event.percentComplete}%)",
      success = null,
      stepIndex = event.subtaskIndex,
      totalSteps = event.totalSubtasks,
      progressPercent = event.percentComplete,
      durationMs = 0L,
      eventData = buildJsonObject {
        put("subtaskName", event.subtaskName)
        put("actionsInSubtask", event.actionsInSubtask)
      },
    )

    is TrailblazeProgressEvent.SubtaskCompleted -> ProgressEventLogData(
      eventType = "SubtaskCompleted",
      description = "Completed subtask: ${event.subtaskName}",
      success = true,
      stepIndex = event.subtaskIndex,
      totalSteps = null,
      progressPercent = null,
      durationMs = event.durationMs,
      eventData = buildJsonObject {
        put("subtaskName", event.subtaskName)
        put("actionsTaken", event.actionsTaken)
      },
    )

    is TrailblazeProgressEvent.TaskReplanned -> ProgressEventLogData(
      eventType = "TaskReplanned",
      description = "Replanned due to: ${event.blockReason}",
      success = null,
      stepIndex = null,
      totalSteps = event.newSubtasksCount,
      progressPercent = null,
      durationMs = 0L,
      eventData = buildJsonObject {
        put("originalSubtask", event.originalSubtask)
        put("blockReason", event.blockReason)
        put("replanNumber", event.replanNumber)
      },
    )

    is TrailblazeProgressEvent.ReflectionTriggered -> ProgressEventLogData(
      eventType = "ReflectionTriggered",
      description = "Reflection: ${event.reason}",
      success = event.isOnTrack,
      stepIndex = null,
      totalSteps = null,
      progressPercent = null,
      durationMs = 0L,
      eventData = buildJsonObject {
        put("reason", event.reason)
        put("assessment", event.assessment)
        event.suggestedAction?.let { put("suggestedAction", it) }
        put("isOnTrack", event.isOnTrack)
      },
    )

    is TrailblazeProgressEvent.BacktrackPerformed -> ProgressEventLogData(
      eventType = "BacktrackPerformed",
      description = "Backtracked ${event.stepsBacktracked} steps: ${event.reason}",
      success = null,
      stepIndex = null,
      totalSteps = null,
      progressPercent = null,
      durationMs = 0L,
      eventData = buildJsonObject {
        put("stepsBacktracked", event.stepsBacktracked)
        put("reason", event.reason)
      },
    )

    is TrailblazeProgressEvent.ExceptionHandled -> ProgressEventLogData(
      eventType = "ExceptionHandled",
      description = "Handled ${event.exceptionType}: ${event.recoveryAction}",
      success = event.success,
      stepIndex = null,
      totalSteps = null,
      progressPercent = null,
      durationMs = 0L,
      eventData = buildJsonObject {
        put("exceptionType", event.exceptionType)
        put("recoveryAction", event.recoveryAction)
      },
    )

    is TrailblazeProgressEvent.FactStored -> ProgressEventLogData(
      eventType = "FactStored",
      description = "Stored fact: ${event.key}",
      success = true,
      stepIndex = null,
      totalSteps = null,
      progressPercent = null,
      durationMs = 0L,
      eventData = buildJsonObject {
        put("key", event.key)
        put("valuePreview", event.valuePreview)
      },
    )

    is TrailblazeProgressEvent.FactRecalled -> ProgressEventLogData(
      eventType = "FactRecalled",
      description = "Recalled fact: ${event.key}${if (event.found) "" else " (not found)"}",
      success = event.found,
      stepIndex = null,
      totalSteps = null,
      progressPercent = null,
      durationMs = 0L,
      eventData = buildJsonObject {
        put("key", event.key)
        put("found", event.found)
      },
    )
  }

  /**
   * Data class for extracted progress event log data.
   */
  private data class ProgressEventLogData(
    val eventType: String,
    val description: String,
    val success: Boolean?,
    val stepIndex: Int?,
    val totalSteps: Int?,
    val progressPercent: Int?,
    val durationMs: Long,
    val eventData: JsonObject?,
  )

  // endregion

  companion object {
    /**
     * Minimum bytes any real image carries — the magic-number header [ImageFormatDetector]
     * keys on. A byte array shorter than this can't be a valid PNG/JPEG/WEBP, so we treat it
     * as a failed capture rather than writing a 0-byte file.
     */
    private const val MIN_IMAGE_HEADER_BYTES = 4

    /**
     * Builds the screenshot filename for a session at a given timestamp.
     *
     * Default form is `<sessionId>_<epochMs>.<ext>` — preserves all session context in
     * the filename — falling back to a hashed session prefix when that would not fit. See
     * [BoundedLogFileName], which the on-device log names share.
     *
     * Shared with [xyz.block.trailblaze.report.utils.LogsRepo.saveScreenshotBytes] (and
     * its MCP/LLM-sampling callers) so every code path that materializes a screenshot
     * filename uses the same bounded builder.
     */
    fun buildScreenshotFileName(
      sessionId: String,
      epochMs: Long,
      ext: String,
    ): String = BoundedLogFileName.of(sessionId = sessionId, suffix = "_$epochMs.$ext")

    /**
     * Creates a logger with no-op emitter (for testing).
     *
     * ## Usage
     * ```kotlin
     * val logger = TrailblazeLogger.createNoOp()
     * // Logs will be discarded
     * ```
     */
    const val FAILURE_SNAPSHOT_NAME: String = "failure_screenshot"

    fun createNoOp(): TrailblazeLogger {
      return TrailblazeLogger(
        logEmitter = NoOpLogEmitter,
        screenStateLogger = ScreenStateLogger { "" },
      )
    }
  }
}
