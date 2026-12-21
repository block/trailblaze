package xyz.block.trailblaze.mcp.newtools

import ai.koog.agents.core.tools.annotations.LLMDescription
import ai.koog.agents.core.tools.annotations.Tool
import ai.koog.agents.core.tools.reflect.ToolSet
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import xyz.block.trailblaze.capture.logcat.LogcatParser
import xyz.block.trailblaze.devices.TrailblazeDevicePlatform
import xyz.block.trailblaze.devices.compoundClassifier
import xyz.block.trailblaze.logs.client.TrailblazeJsonInstance
import xyz.block.trailblaze.logs.model.SessionId
import xyz.block.trailblaze.logs.model.SessionInfo
import xyz.block.trailblaze.logs.model.SessionStatus
import xyz.block.trailblaze.logs.model.getSessionStartedInfo
import xyz.block.trailblaze.mcp.McpToolNames
import xyz.block.trailblaze.mcp.TrailblazeMcpBridge
import xyz.block.trailblaze.mcp.TrailblazeMcpSessionContext
import xyz.block.trailblaze.report.utils.LogsRepo
import xyz.block.trailblaze.recordings.UnifiedRecordingWriter
import xyz.block.trailblaze.report.utils.TrailblazeYamlSessionRecording.generateUnifiedRecordedYaml
import xyz.block.trailblaze.toolcalls.SessionDeviceBindings
import xyz.block.trailblaze.yaml.TrailYamlItem
import xyz.block.trailblaze.yaml.toRecordingTrailConfig
import xyz.block.trailblaze.util.Console
import xyz.block.trailblaze.yaml.TrailConfig
import xyz.block.trailblaze.yaml.createTrailblazeYaml
import xyz.block.trailblaze.yaml.generateRecordedTrailItems as generateRecordedTrailItemsCommon
import xyz.block.trailblaze.yaml.unified.TrailblazeDeviceDefinition
import java.io.File

/**
 * Session lifecycle management tool.
 *
 * Handles:
 * - START: Create a session with automatic video + device log capture
 * - STOP: Stop capture, optionally save as trail, end session
 * - SAVE: Save current session as a reusable trail YAML
 * - INFO: Get info about the current or a specific session
 * - LIST: List recent sessions
 * - ARTIFACTS: List artifacts in a session
 */
@Suppress("unused")
class SessionToolSet(
  private val sessionContext: TrailblazeMcpSessionContext?,
  private val mcpBridge: TrailblazeMcpBridge,
  private val logsRepo: LogsRepo? = null,
  private val sessionIdProvider: (() -> SessionId?)? = null,
  private val trailsDirectory: String = "./trails",
  /** Keys a saved recording on the classifier replay resolves for the session's device. */
  private val deviceClassifiersProvider: DeviceClassifiersProvider = platformOnlyDeviceClassifiers,
) : ToolSet {

  enum class SessionAction {
    /** Start a new session with automatic capture */
    START,
    /** Stop the current session and finalize captures */
    STOP,
    /** Save the current session as a reusable trail */
    SAVE,
    /** Get info about the current or a specific session */
    INFO,
    /** List recent sessions */
    LIST,
    /** List artifacts in a session */
    ARTIFACTS,
    /** Delete a session's logs and artifacts */
    DELETE,
    /** Generate and return the recording YAML for a session */
    RECORDING,
    /** Read device logs (logcat / iOS log stream) from a session */
    DEVICE_LOGS,
  }

  @LLMDescription(
    """
    Manage sessions — start, stop, save, and inspect.

    session(action=START) → start session with video + log capture
    session(action=START, title="Login flow") → named session
    session(action=STOP) → stop capture, print artifacts
    session(action=STOP, save=true) → stop + save as trail
    session(action=SAVE, title="Login flow") → save session as trail YAML
    session(action=INFO) → current session info
    session(action=INFO, id="abc123") → specific session info
    session(action=LIST) → recent sessions
    session(action=ARTIFACTS, id="abc123") → list artifacts
    session(action=DELETE, id="abc123") → delete a session
    session(action=RECORDING) → return recording YAML for current session
    session(action=RECORDING, id="abc123") → return recording YAML for a specific session
    session(action=SAVE, id="abc123", title="Login") → save a specific session as trail
    session(action=SAVE, title="Handover", configuration="pos-pair") → name the multi-device
      configuration synthesized from the session's named-device roster (bound via
      device(action=BIND)); defaults to the bound names joined with '-'
    session(action=DEVICE_LOGS) → read device logs from current session
    session(action=DEVICE_LOGS, id="abc123", limit=200) → last 200 lines
    session(action=DEVICE_LOGS, id="abc123", filter="Exception") → search device logs
    session(action=DEVICE_LOGS, startMs=1772846521000, endMs=1772846525000) → logs in time window

    Video is captured by default when a session starts; device log capture (Android
    logcat, iOS Simulator system logs, and web browser console) is also on by default,
    scoped to the app under test, and can be disabled per-platform via the --no-capture-*
    flags or the desktop app's settings.
    """
  )
  @Tool(McpToolNames.TOOL_SESSION)
  suspend fun session(
    @LLMDescription("Action: START, STOP, SAVE, INFO, LIST, ARTIFACTS, RECORDING, DELETE, or DEVICE_LOGS")
    action: SessionAction,
    @LLMDescription("Session title (for START or SAVE)")
    title: String? = null,
    @LLMDescription("Session ID for INFO, ARTIFACTS, SAVE, RECORDING, DEVICE_LOGS (defaults to current session)")
    id: String? = null,
    @LLMDescription("Disable video capture (default: false)")
    noVideo: Boolean = false,
    @LLMDescription("Disable device log and Android network capture (default: false)")
    noLogs: Boolean = false,
    @LLMDescription("Save as trail when stopping (default: false)")
    save: Boolean = false,
    @LLMDescription("Max results for LIST, or max lines for DEVICE_LOGS (default: 20 for LIST, 100 for DEVICE_LOGS)")
    limit: Int? = null,
    @LLMDescription("Filter pattern for DEVICE_LOGS — only return lines containing this string (case-insensitive)")
    filter: String? = null,
    @LLMDescription("For DEVICE_LOGS: start of time window (epoch millis). Use with endMs to get logs for a specific event.")
    startMs: Long? = null,
    @LLMDescription("For DEVICE_LOGS: end of time window (epoch millis). Use with startMs to get logs for a specific event.")
    endMs: Long? = null,
    @LLMDescription(
      "For SAVE (or STOP with save=true): name of the multi-device configuration to save the " +
        "session's named-device roster under. Only meaningful for a session with named bindings " +
        "(device(action=BIND)); defaults to the bound names joined with '-'.",
    )
    configuration: String? = null,
  ): String {
    return when (action) {
      SessionAction.START -> handleStart(title, noVideo, noLogs)
      SessionAction.STOP -> handleStop(save, title, configuration)
      SessionAction.SAVE -> handleSave(title, id, configuration)
      SessionAction.INFO -> handleInfo(id)
      SessionAction.LIST -> handleList(limit ?: 20)
      SessionAction.ARTIFACTS -> handleArtifacts(id)
      SessionAction.DELETE -> handleDelete(id)
      SessionAction.RECORDING -> handleRecording(id)
      SessionAction.DEVICE_LOGS -> handleLogcat(id, limit ?: 100, filter, startMs, endMs)
    }
  }

  // ─────────────────────────────────────────────────────────────────────────────
  // START / STOP
  // ─────────────────────────────────────────────────────────────────────────────

  private suspend fun handleStart(
    title: String?,
    noVideo: Boolean,
    noLogs: Boolean,
  ): String {
    // Create the Trailblaze session
    val sessionId = try {
      mcpBridge.startSession(title, noVideo = noVideo, noLogs = noLogs)
    } catch (e: Exception) {
      return SessionResult(error = "Failed to create session: ${e.message}").toJson()
    }

    if (sessionId == null) {
      return SessionResult(
        error =
          "No active device. Use device(action=ANDROID), device(action=IOS), or device(action=WEB) first.",
      )
        .toJson()
    }

    sessionContext?.sessionTitle = title
    if (noLogs) mcpBridge.disableNetworkCaptureFor(sessionId)

    // Start recording
    if (title != null) {
      sessionContext?.startTrailRecording(title)
    } else {
      sessionContext?.startImplicitRecording()
    }

    val (effectiveTarget, targetSource) = resolveTargetForSession(sessionId)
    val targetLine = renderTargetLine(effectiveTarget, targetSource)

    Console.log("")
    Console.log("┌──────────────────────────────────────────────────────────────────────────────")
    Console.log("│ [session] Started: ${title ?: "(unnamed)"}")
    Console.log("│ Session ID: ${sessionId.value}")
    if (targetLine != null) Console.log("│ Target: $targetLine")
    Console.log("└──────────────────────────────────────────────────────────────────────────────")

    return SessionResult(
      sessionId = sessionId.value,
      title = title,
      status = "started",
      target = effectiveTarget,
      targetSource = targetSource,
      message = buildString {
        append("Session started")
        if (title != null) append(": $title")
        append(".")
        if (targetLine != null) append(" Target: $targetLine.")
      },
    ).toJson()
  }

  /**
   * Resolves the effective target for a session and returns `(target?, source?)`.
   * Source values are documented as [TARGET_SOURCE_SESSION_OVERRIDE],
   * [TARGET_SOURCE_DAEMON_WIDE], or `null` (no target configured anywhere).
   * Surfaced to users in session-start / session-info so they don't lose
   * track of which target a recording is running under — especially
   * important after `session stop` because the per-session override dies
   * and a fresh session falls back to daemon-wide.
   */
  private fun resolveTargetForSession(sessionId: SessionId): Pair<String?, String?> {
    val sessionTarget = mcpBridge.getTargetForSession(sessionId)
    if (sessionTarget != null) return sessionTarget to TARGET_SOURCE_SESSION_OVERRIDE
    val daemonWide = mcpBridge.getCurrentAppTargetId()
    if (daemonWide != null) return daemonWide to TARGET_SOURCE_DAEMON_WIDE
    return null to null
  }

  private fun renderTargetLine(target: String?, source: String?): String? {
    if (target == null) return null
    return "$target ($source)"
  }

  private suspend fun handleStop(save: Boolean, title: String?, configuration: String? = null): String {
    // Capture sessionId before clearing state — endSession/clear will make it unavailable
    val sessionId = sessionIdProvider?.invoke()

    // Save first if requested — before the roster/recording state below is cleared, so a
    // stop-with-save of a named-bindings session still synthesizes its multi-device cast.
    val saveResult = if (save) {
      handleSave(title, configuration = configuration)
    } else null

    // Check if save actually succeeded by parsing the JSON result. Keep the saved path and the
    // error so the stop message can say where the trail went, or why it didn't.
    val saveJson = saveResult?.let {
      try {
        TrailblazeJsonInstance.parseToJsonElement(it).jsonObject
      } catch (_: Exception) {
        null
      }
    }
    val saveError = saveJson?.get("error")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
    val saveSucceeded = saveJson != null && saveError == null
    val savedFile = saveJson?.get("file")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }

    // Capture whether this session had a per-session target override BEFORE
    // `endSession` clears the registry entry. Used below to gate the cleared-
    // override hint so we don't add noise to stops on sessions that never had
    // a `--target` set in the first place.
    val hadTargetOverride = sessionId?.let { mcpBridge.getTargetForSession(it) } != null

    // Stop capture
    val artifacts = stopCapture()

    // End the session. A failure is reported on the stop rather than failing it; the session's
    // end status tells whether it was only the capture that failed after the session ended.
    val endFailure = try {
      mcpBridge.endSession()
      null
    } catch (e: Exception) {
      Console.error("[session] Failed to end session: ${e.message}")
      e
    }
    val captureWarning = endFailure?.let {
      val endStatus = sessionId?.let { id -> logsRepo?.getSessionInfoDirect(id)?.latestStatus }
      (endStatus as? SessionStatus.Ended.Succeeded)?.captureWarning
    }
    sessionContext?.clearRecording()
    sessionContext?.clearAssociatedDevice()
    sessionContext?.sessionTitle = null
    sessionContext?.stopCaptureCallback = null

    Console.log("")
    Console.log("┌──────────────────────────────────────────────────────────────────────────────")
    Console.log("│ [session] Stopped")
    Console.log("│ Artifacts: ${artifacts.size}")
    Console.log("└──────────────────────────────────────────────────────────────────────────────")

    return SessionResult(
      sessionId = sessionId?.value,
      status = "stopped",
      artifacts = artifacts.map { ArtifactEntry(it.name, it.type, it.sizeBytes) },
      message = buildString {
        append("Session stopped.")
        if (artifacts.isNotEmpty()) {
          append(
            " Artifacts: ${artifacts.joinToString { "${it.name} (${it.sizeBytes / 1024}KB)" }}"
          )
        }
        if (save && saveSucceeded) {
          append(if (savedFile != null) " Trail saved: $savedFile" else " Trail saved.")
        } else if (save && !saveSucceeded) {
          append(if (saveError != null) " Trail save failed: $saveError" else " Trail save failed.")
        }
        if (captureWarning != null) {
          append(" Warning: captured data may be incomplete ($captureWarning).")
        } else if (endFailure != null) {
          append(" Warning: ending the session failed (${endFailure.message ?: endFailure::class.simpleName}).")
        }
        // Only emit the cleared-override hint when an override actually
        // existed on this session — `hadTargetOverride` is captured above,
        // before `endSession` clears the registry entry. Stops on sessions
        // that never had a target stay quiet.
        if (hadTargetOverride) {
          append(
            " Note: the `--target` override set on this session is cleared. " +
              "The next command on this device will use the daemon-wide default " +
              "unless you pass `--target=<id>` to set a fresh per-session override.",
          )
        }
      },
      saveResult = saveResult,
    ).toJson()
  }

  private fun stopCapture(): List<TrailblazeMcpSessionContext.CaptureArtifactInfo> {
    val callback = sessionContext?.stopCaptureCallback ?: return emptyList()
    return try {
      callback()
    } catch (e: Exception) {
      Console.error("[session] Failed to stop capture: ${e.message}")
      emptyList()
    }
  }

  // ─────────────────────────────────────────────────────────────────────────────
  // SAVE
  // ─────────────────────────────────────────────────────────────────────────────

  private suspend fun handleSave(title: String?, id: String? = null, configuration: String? = null): String {
    // Resolve target session — explicit id, or current session
    val targetSessionId = if (id != null) {
      resolveSessionId(id)
        ?: return SessionResult(error = "Session not found: $id").toJson()
    } else {
      sessionIdProvider?.invoke()
    }

    val trailName = title
      ?: sessionContext?.sessionTitle
      ?: sessionContext?.getCurrentTrailName()
    if (trailName == null) {
      // Render a CLI-shaped hint by default; MCP callers see the same string but it's
      // still actionable (the `--title` flag maps 1:1 to the tool's `title` arg in
      // every CLI client). The previous wording exposed the raw MCP tool signature,
      // which CLI users can't type.
      return SessionResult(
        error = "Trail title is required. Pass `--title '<your title>'` to " +
          "`trailblaze session save` (or set a session title via " +
          "`trailblaze session start --title '…'`).",
      ).toJson()
    }

    if (title != null) {
      sessionContext?.setTrailName(title)
    }

    val platform = sessionContext?.associatedDeviceId?.let { deviceId ->
      mcpBridge.getAvailableDevices().find { it.trailblazeDeviceId == deviceId }?.platform
    }

    // Blank counts as absent everywhere below, so a caller that passes "" gets today's behavior.
    val requestedConfiguration = configuration?.takeIf { it.isNotBlank() }

    // The named-device roster lives on THIS session's daemon-side context, so it only describes the
    // CURRENT session — saving another session by id must never inherit this one's cast.
    val isCurrentSession = targetSessionId != null && targetSessionId == sessionIdProvider?.invoke()

    // Try log-based trail generation first (preferred)
    if (logsRepo != null && targetSessionId != null) {
      return saveFromLogs(
        trailName = trailName,
        sessionId = targetSessionId,
        platform = platform,
        requestedConfiguration = requestedConfiguration,
        roster = if (isCurrentSession) sessionContext?.namedDeviceBindings else null,
        isCurrentSession = isCurrentSession,
      )
    }

    // Fallback: in-memory RecordedStep path (only for the current session). It has no configuration
    // keying at all, so it CANNOT represent a multi-device save: a caller-supplied name would be
    // dropped, and — the case that matters more — a roster session taking the DEFAULT name would
    // save a cast-less single-device trail and report a pass. Refuse both.
    val fallbackRoster = if (id == null) sessionContext?.namedDeviceBindings else null
    if (requestedConfiguration != null || fallbackRoster != null) {
      return SessionResult(
        error = "This session's ${if (fallbackRoster != null) "named-device roster" else "`configuration`"} " +
          "needs the log-backed save path to write a multi-device cast, and this daemon has no " +
          "session logs configured. Saving now would write a single-device trail with no " +
          "`config.devices:` cast.",
      ).toJson()
    }
    return saveFromRecordedSteps(trailName, platform)
  }

  private suspend fun saveFromLogs(
    trailName: String,
    sessionId: SessionId,
    platform: TrailblazeDevicePlatform?,
    requestedConfiguration: String? = null,
    roster: SessionDeviceBindings? = null,
    isCurrentSession: Boolean = false,
  ): String {
    val logs = logsRepo!!.getLogsForSession(sessionId)
    if (logs.isEmpty()) {
      return SessionResult(
        error = "No logs found for session. Run a step first: the `step` MCP tool, or `trailblaze step` / `trailblaze tool <name> -s \"<step>\"` from the CLI.",
      ).toJson()
    }

    val startedStatus = logs.getSessionStartedInfo()
    val baseTrailConfig = startedStatus?.toRecordingTrailConfig(titleOverride = trailName)
      ?: TrailConfig(title = trailName, platform = platform?.name?.lowercase())
    val singleDevice = roster == null && startedStatus?.selectedDeviceConfiguration.isNullOrBlank()
    // The session's target lives only in the live daemon, not in its logs, and a replay without it
    // can't run the target's tools. A multi-device cast carries per-member targets instead.
    val sessionTarget = if (singleDevice) {
      mcpBridge.getTargetForSession(sessionId)
        ?: if (isCurrentSession) mcpBridge.getCurrentAppTargetId() else null
    } else {
      null
    }
    val sessionTrailConfig = baseTrailConfig.copy(target = baseTrailConfig.target ?: sessionTarget)

    // A failed step replays as a failure with no LLM, so a new trail leaves it out. Merging into an
    // existing trail keeps it: the merge pairs steps by position.
    val trailDir = File(trailsDirectory, trailNameToDirSlug(trailName))
    val isNewTrail = !UnifiedRecordingWriter.unifiedTrailPresent(trailDir)
    val recordedItems = try {
      logs.generateRecordedTrailItemsCommon(
        trailblazeYaml = createTrailblazeYaml(),
        sessionTrailConfig = sessionTrailConfig,
        successfulObjectivesOnly = isNewTrail,
      )
    } catch (e: Exception) {
      return SessionResult(error = "Failed to generate trail: ${e.message}").toJson()
    }

    if (recordedItems.none { it is TrailYamlItem.PromptsTrailItem }) {
      return SessionResult(
        error = "No recordable steps found. Run a step first: the `step` MCP tool, or `trailblaze step` / `trailblaze tool <name> -s \"<step>\"` from the CLI.",
      ).toJson()
    }

    // Prefer the SAVED session's own SessionStarted record over the live `platform`
    // arg, which is sourced from sessionContext.associatedDeviceId (= the
    // most-recently-touched device, not necessarily the one this session is for).
    // Without this, `session save --id <ios-session>` after an Android command in
    // the same daemon writes <name>/android.trail.yaml — file content correctly
    // marked `platform: ios`, but the filename lies. Falls back to the live-context
    // platform only when the session predates SessionStarted (very old logs).
    val effectivePlatform = startedStatus?.trailblazeDeviceInfo?.platform ?: platform
    // Same reason, one level up: a multi-device session's legs are keyed by the configuration it
    // bound, which only the session's own Started record names.
    val sessionConfiguration = startedStatus?.selectedDeviceConfiguration?.takeIf { it.isNotBlank() }

    // A TRAIL-DECLARED configuration (the session bound one at start) is canon: no synthesis, and a
    // caller-supplied name may only restate it — the same rule
    // MultiDeviceConfigurationResolver.selectConfigurationName applies at run time, where naming a
    // configuration the trail doesn't declare is a hard error, never a silent fallback.
    if (sessionConfiguration != null) {
      if (requestedConfiguration != null && requestedConfiguration != sessionConfiguration) {
        return SessionResult(
          error = "`configuration` selects '$requestedConfiguration', but this session bound the " +
            "trail-declared configuration '$sessionConfiguration' — its legs are keyed by that " +
            "name. Drop the selection, or pass '$sessionConfiguration'.",
        ).toJson()
      }
      return writeTrailFile(
        trailName = trailName,
        recordedItems = recordedItems,
        platform = effectivePlatform,
        selectedDeviceConfiguration = sessionConfiguration,
      )
    }

    // An interactive roster session (devices bound by name, no trail-declared configuration):
    // synthesize the multi-device cast from the roster so the saved trail is replayable as
    // multi-device — legs keyed by the configuration name, `config.devices:` declaring one entry
    // per bound name in bind order.
    if (roster != null) {
      val configurationName = requestedConfiguration ?: roster.names.joinToString("-")
      unsafeConfigurationKeyReason(configurationName)?.let { reason ->
        return SessionResult(
          error = "Can't save this session's cast under configuration name " +
            "'$configurationName': $reason. The name becomes a YAML key for both the " +
            "`config.devices:` entry and every recording leg. " +
            if (requestedConfiguration != null) {
              "Pass a different `configuration`."
            } else {
              "It defaults to the bound names joined with '-' — pass `configuration` to name it, " +
                "or re-bind the devices under key-safe names."
            },
        ).toJson()
      }
      return writeTrailFile(
        trailName = trailName,
        recordedItems = recordedItems,
        platform = effectivePlatform,
        selectedDeviceConfiguration = configurationName,
        castToDeclare = roster.toConfigurationDefinition(),
      )
    }

    // No configuration anywhere — naming one is the same misuse the run-time resolver throws on.
    if (requestedConfiguration != null) {
      return SessionResult(
        error = "`configuration` selects '$requestedConfiguration', but this session bound no " +
          "multi-device configuration — neither a trail-declared `config.devices:` entry nor a " +
          "named-device roster (session start --bind / device(action=BIND)). Drop the selection.",
      ).toJson()
    }

    return writeTrailFile(
      trailName = trailName,
      recordedItems = recordedItems,
      platform = effectivePlatform,
      selectedDeviceConfiguration = null,
      // The daemon's probe sees distribution classifiers the Started log lacks. It reads the device
      // connected now, so only the current session's device is still the one that recorded.
      deviceClassifier = startedStatus?.trailblazeDeviceId?.takeIf { isCurrentSession }
        ?.let { deviceClassifiersProvider(it).compoundClassifier() },
    )
  }

  private fun saveFromRecordedSteps(
    trailName: String,
    platform: TrailblazeDevicePlatform?,
  ): String {
    val steps = sessionContext?.getRecordedSteps() ?: emptyList()
    if (steps.isEmpty()) {
      return SessionResult(
        error = "No steps recorded yet. Run a step first: the `step` MCP tool, or `trailblaze step` / `trailblaze tool <name> -s \"<step>\"` from the CLI.",
      ).toJson()
    }

    val trailFileManager = TrailFileManager(trailsDirectory)
    val saveResult = trailFileManager.saveTrail(
      name = trailName,
      steps = steps,
      platform = platform,
    )

    return if (saveResult.success) {
      SessionResult(
        status = "saved",
        file = saveResult.filePath,
        message = "Trail saved with ${steps.size} steps: ${saveResult.filePath}",
      ).toJson()
    } else {
      SessionResult(error = saveResult.error ?: "Unknown error saving trail").toJson()
    }
  }

  private fun handleRecording(id: String?): String {
    val repo = logsRepo
      ?: return SessionResult(error = "Recording not available (no logs configured)").toJson()

    val sessionId = if (id != null) {
      resolveSessionId(id)
        ?: return SessionResult(error = "Session not found: $id").toJson()
    } else {
      sessionIdProvider?.invoke()
        ?: return SessionResult(error = "No active session. Specify id parameter.").toJson()
    }

    val logs = repo.getLogsForSession(sessionId)
    if (logs.isEmpty()) {
      return SessionResult(error = "No logs found for session ${sessionId.value}").toJson()
    }

    val startedStatus = logs.getSessionStartedInfo()
    // Session title from the live context is only a fallback — a title the trail itself declared
    // wins (toRecordingTrailConfig keeps the original title when the override is null).
    val sessionTrailConfig = startedStatus?.let { started ->
      started.toRecordingTrailConfig(
        titleOverride = started.trailConfig?.title ?: sessionContext?.sessionTitle,
      )
    }

    // A device that logged no classifiers still has a platform. Key the preview on it — the same
    // slot `session save` writes — instead of rendering nothing.
    val platformSlot = startedStatus?.trailblazeDeviceInfo
      ?.takeIf { it.classifiers.isEmpty() }
      ?.platform?.name?.lowercase()

    val yamlContent = try {
      logs.generateUnifiedRecordedYaml(sessionTrailConfig = sessionTrailConfig, classifierOverride = platformSlot)
    } catch (e: Exception) {
      return SessionResult(error = "Failed to generate recording: ${e.message}").toJson()
    }

    if (yamlContent.isBlank()) {
      // Blank covers more than "nothing recorded" — a session with no device classifier has no
      // unified slot to key its tools under, and a shape the format can't hold renders nothing too.
      return SessionResult(
        error = "No recording could be generated for session ${sessionId.value}: it has no " +
          "recordable steps, no device classifier to key them under, or a shape a trail can't hold.",
      ).toJson()
    }

    return SessionResult(
      sessionId = sessionId.value,
      status = "recording_generated",
      yaml = yamlContent,
      message = "Recording generated for session ${sessionId.value}",
    ).toJson()
  }

  private fun writeTrailFile(
    trailName: String,
    recordedItems: List<TrailYamlItem>,
    platform: TrailblazeDevicePlatform?,
    selectedDeviceConfiguration: String? = null,
    castToDeclare: TrailblazeDeviceDefinition? = null,
    deviceClassifier: String? = null,
  ): String {
    // Route through the shared file manager so this log-backed save (the daemon-default session-save
    // path) honors the same refusal/merge routing as every other surface.
    // Items go straight in — no YAML encode/decode round-trip, so save-back never touches the v1 parser.
    val saveResult = TrailFileManager(trailsDirectory)
      .saveTrailItems(trailName, recordedItems, platform, selectedDeviceConfiguration, castToDeclare, deviceClassifier)
    return if (saveResult.success) {
      // A synthesized configuration name is a DEFAULTED, renameable value the caller never typed,
      // so the save reports it and its members — otherwise the one thing the user has to know to
      // replay (or rename) the trail is the one thing the output omits.
      val castNote = castToDeclare?.devices?.keys?.takeIf { it.isNotEmpty() }?.let { names ->
        " Multi-device cast saved as configuration `$selectedDeviceConfiguration` " +
          "(${names.joinToString()}) — rename it in the file if you prefer."
      }.orEmpty()
      Console.log("[session] Trail saved to: ${saveResult.filePath}$castNote")
      SessionResult(
        status = "saved",
        file = saveResult.filePath,
        message = "Trail saved: ${saveResult.filePath}$castNote",
      ).toJson()
    } else {
      SessionResult(error = saveResult.error ?: "Failed to write trail file").toJson()
    }
  }

  // ─────────────────────────────────────────────────────────────────────────────
  // INFO / LIST / ARTIFACTS
  // ─────────────────────────────────────────────────────────────────────────────

  private fun handleInfo(id: String?): String {
    if (id != null && logsRepo == null) {
      return SessionResult(error = "Session browsing not available (no logs configured)").toJson()
    }
    val sessionId = if (id != null) {
      resolveSessionId(id)
        ?: return SessionResult(error = "Session not found: $id").toJson()
    } else {
      sessionIdProvider?.invoke()
        ?: return SessionResult(error = "No active session").toJson()
    }

    // Every CLI tool call asks for INFO, and a full read deserializes every log the session has
    // written, so its cost grew with the session.
    val info = logsRepo?.getSessionInfoAtLeastCost(sessionId)
    val sessionDir = logsRepo?.getSessionDir(sessionId)
    val statusStr = info?.let { formatStatus(it) } ?: "unknown"
    val displayTitle = info?.displayName ?: sessionContext?.sessionTitle

    // Include recorded steps for the current session
    val currentSessionId = sessionIdProvider?.invoke()
    val stepEntries = if (sessionId == currentSessionId) {
      sessionContext?.getRecordedSteps()?.mapIndexed { idx, step ->
        SessionStepEntry(index = idx + 1, type = step.type.name, input = step.input)
      }
    } else null

    // Historical sessions: the override was cleared when the session ended,
    // so the resolver would fall through to the *current* daemon-wide
    // default — misleading because the session probably ran under a different
    // target. Skip the resolver and surface null so consumers render "n/a"
    // (a `SessionStarted` log-based lookup is the right answer for the
    // forensic case, but that's a bigger change — punt to a follow-up).
    val isHistoricalSession = info?.latestStatus is SessionStatus.Ended
    val (effectiveTarget, targetSource) = if (isHistoricalSession) {
      null to null
    } else {
      resolveTargetForSession(sessionId)
    }
    val targetLine = renderTargetLine(effectiveTarget, targetSource)
    return SessionResult(
      sessionId = sessionId.value,
      title = displayTitle,
      status = statusStr,
      device = info?.trailblazeDeviceId?.instanceId
        ?: sessionContext?.associatedDeviceId?.instanceId,
      platform = info?.trailblazeDeviceId?.trailblazeDevicePlatform?.name
        ?: sessionContext?.associatedDeviceId?.trailblazeDevicePlatform?.name,
      path = sessionDir?.absolutePath,
      steps = stepEntries,
      target = effectiveTarget,
      targetSource = targetSource,
      message = buildString {
        append("Session: ${sessionId.value}")
        if (displayTitle != null) append(" ($displayTitle)")
        append(" — $statusStr")
        if (targetLine != null) append(" — Target: $targetLine")
      },
    ).toJson()
  }

  private fun handleList(limit: Int): String {
    val repo = logsRepo
      ?: return SessionResult(error = "Session listing not available").toJson()

    val sessions = repo.sessionInfoFlow.value
    if (sessions.isEmpty()) {
      return SessionResult(message = "No sessions found.").toJson()
    }

    val entries = sessions
      .sortedByDescending { it.timestamp }
      .take(limit)
      .map { info ->
        SessionListEntry(
          id = info.sessionId.value,
          title = info.displayName,
          status = formatStatus(info),
          startedAt = info.timestamp.toString(),
          durationMs = info.durationMs,
          device = info.trailblazeDeviceId?.instanceId,
          platform = info.trailblazeDeviceId?.trailblazeDevicePlatform?.name,
        )
      }

    return SessionListResult(
      sessions = entries,
      total = entries.size,
    ).toJson()
  }

  private fun handleArtifacts(id: String?): String {
    if (logsRepo == null) {
      return SessionResult(error = "Session browsing not available (no logs configured)").toJson()
    }
    val sessionId = if (id != null) {
      resolveSessionId(id)
        ?: return SessionResult(error = "Session not found: $id").toJson()
    } else {
      sessionIdProvider?.invoke()
        ?: return SessionResult(error = "No active session").toJson()
    }

    val sessionDir = logsRepo?.getSessionDir(sessionId)
    if (sessionDir == null || !sessionDir.exists()) {
      return SessionResult(error = "Session directory not found").toJson()
    }

    val artifactFiles = sessionDir.listFiles()?.filter { it.isFile }?.map { file ->
      ArtifactEntry(
        name = file.name,
        type = categorizeArtifact(file.name),
        sizeBytes = file.length(),
      )
    } ?: emptyList()

    return SessionResult(
      sessionId = sessionId.value,
      path = sessionDir.absolutePath,
      artifacts = artifactFiles,
      message = "${artifactFiles.size} artifacts in ${sessionDir.absolutePath}",
    ).toJson()
  }

  private fun handleDelete(id: String?): String {
    val repo = logsRepo
      ?: return SessionResult(error = "Session deletion not available (no logs configured)").toJson()

    if (id == null) {
      return SessionResult(error = "Session ID required. Use session(action=DELETE, id=\"...\")").toJson()
    }

    val sessionId = resolveSessionId(id)
      ?: return SessionResult(error = "Session not found: $id").toJson()

    repo.deleteLogsForSession(sessionId)
    return SessionResult(
      sessionId = sessionId.value,
      status = "deleted",
      message = "Session deleted: ${sessionId.value}",
    ).toJson()
  }

  // ─────────────────────────────────────────────────────────────────────────────
  // LOGCAT
  // ─────────────────────────────────────────────────────────────────────────────

  private fun handleLogcat(
    id: String?,
    maxLines: Int,
    filter: String?,
    startMs: Long? = null,
    endMs: Long? = null,
  ): String {
    if (logsRepo == null) {
      return SessionResult(error = "Session browsing not available (no logs configured)").toJson()
    }
    val sessionId = if (id != null) {
      resolveSessionId(id)
        ?: return SessionResult(error = "Session not found: $id").toJson()
    } else {
      sessionIdProvider?.invoke()
        ?: return SessionResult(error = "No active session").toJson()
    }

    val sessionDir = logsRepo?.getSessionDir(sessionId)
    if (sessionDir == null || !sessionDir.exists()) {
      return SessionResult(error = "Session directory not found").toJson()
    }

    val logcatFile = LogcatParser.findDeviceLogFile(sessionDir)

    if (logcatFile == null || !logcatFile.exists()) {
      return SessionResult(
        sessionId = sessionId.value,
        error = "No device logs found. Logcat capture may not have been enabled for this session.",
      ).toJson()
    }

    // Validate time-range parameters: both must be provided together
    if ((startMs != null) != (endMs != null)) {
      return SessionResult(
        sessionId = sessionId.value,
        error = "Both startMs and endMs must be provided together for time-range filtering.",
      ).toJson()
    }
    if (startMs != null && endMs != null && startMs > endMs) {
      return SessionResult(
        sessionId = sessionId.value,
        error = "startMs ($startMs) must be <= endMs ($endMs).",
      ).toJson()
    }

    // If time range is specified, use LogcatParser for timestamp-based slicing
    val baseLines: List<String> = if (startMs != null && endMs != null) {
      LogcatParser.sliceByTimeRange(logcatFile, startMs, endMs)
        .map { it.text }
    } else {
      logcatFile.readLines()
    }

    val filteredLines = if (filter != null) {
      baseLines.filter { it.contains(filter, ignoreCase = true) }
    } else {
      baseLines
    }

    val totalLines = baseLines.size
    val matchedLines = filteredLines.size
    val safeMaxLines = maxLines.coerceAtLeast(0)
    val outputLines = filteredLines.takeLast(safeMaxLines)
    val truncated = matchedLines > safeMaxLines

    val content = outputLines.joinToString("\n")

    return DeviceLogsResult(
      sessionId = sessionId.value,
      file = logcatFile.name,
      totalLines = totalLines,
      matchedLines = matchedLines,
      returnedLines = outputLines.size,
      truncated = truncated,
      filter = filter,
      timeRange = if (startMs != null && endMs != null) "${startMs}-${endMs}" else null,
      content = content,
    ).toJson()
  }

  // ─────────────────────────────────────────────────────────────────────────────
  // Helpers
  // ─────────────────────────────────────────────────────────────────────────────

  /**
   * Resolves a session ID, supporting prefix matching.
   */
  private fun resolveSessionId(idOrPrefix: String): SessionId? {
    val repo = logsRepo ?: return SessionId(idOrPrefix)
    val allIds = repo.getSessionIds()
    // Exact match first
    allIds.find { it.value == idOrPrefix }?.let { return it }
    // Prefix match
    val matches = allIds.filter { it.value.startsWith(idOrPrefix) }
    return when (matches.size) {
      1 -> matches.first()
      0 -> null
      else -> matches.first() // Most recent (already sorted)
    }
  }

  // The duration comes from the SessionInfo, not the end status: an interactive session's end
  // status carries no duration of its own (0), and SessionInfo falls back to the session's span.
  private fun formatStatus(info: SessionInfo): String {
    val status = info.latestStatus
    val durationSuffix = if (status is SessionStatus.Ended) {
      val seconds = info.durationMs / 1000.0
      if (seconds < 60) " (%.1fs)".format(seconds)
      else " (%dm %ds)".format((seconds / 60).toLong(), (seconds % 60).toLong())
    } else ""
    return when (status) {
      is SessionStatus.Unknown -> "Unknown"
      is SessionStatus.Started -> "In Progress"
      is SessionStatus.Ended.Succeeded ->
        "Succeeded$durationSuffix" + if (status.captureWarning != null) ", captured data incomplete" else ""
      is SessionStatus.Ended.Failed -> "Failed$durationSuffix"
      is SessionStatus.Ended.Cancelled -> "Cancelled$durationSuffix"
      is SessionStatus.Ended.TimeoutReached -> "Timeout$durationSuffix"
      is SessionStatus.Ended.SucceededWithSelfHeal -> "Succeeded (with self-heal)$durationSuffix"
      is SessionStatus.Ended.FailedWithSelfHeal -> "Failed (with self-heal)$durationSuffix"
      is SessionStatus.Ended.MaxCallsLimitReached -> "Max calls reached$durationSuffix"
    }
  }

  private fun categorizeArtifact(fileName: String): String {
    return when {
      fileName.endsWith(".mp4") || fileName.endsWith(".webm") -> "video"
      LogcatParser.isDeviceLogFile(fileName) -> "device_log"
      fileName.endsWith(".trail.yaml") -> "trail"
      fileName.endsWith(".json") -> "metadata"
      fileName.endsWith(".png") || fileName.endsWith(".jpg") || fileName.endsWith(".webp") -> "screenshot"
      else -> "other"
    }
  }

  companion object {
    /**
     * Wire values for [SessionResult.targetSource]. Defined here so producer
     * (this class) and any future consumer share a single source of truth —
     * a typo in either site would otherwise be silent across the MCP boundary.
     */
    const val TARGET_SOURCE_SESSION_OVERRIDE = "session-override"
    const val TARGET_SOURCE_DAEMON_WIDE = "daemon-wide"
  }
}

/**
 * The multi-device configuration entry an interactive roster synthesizes for `session save` — the
 * `config.devices:` cast the saved trail declares so its configuration-keyed legs are replayable.
 *
 * One named device per binding, in bind order (the first bound name is the start device, matching
 * the ordered-map semantics of a trail's `config.devices:`). Each member's `classifier:` comes from
 * the bound device's probed [SessionDeviceBindings.BoundDevice.trailblazeDeviceInfo] classifiers —
 * the same derivation the single-device save path keys its recording slot by — degrading to the
 * device's platform name when the bind carried no probe (an interactive BIND stores identity only).
 */
internal fun SessionDeviceBindings.toConfigurationDefinition(): TrailblazeDeviceDefinition {
  // A member's `target:` is an explicit OVERRIDE of the trail's session target, and a bound
  // device's `targetId` is its EFFECTIVE target — its own override when it has one, otherwise the
  // daemon-wide target every other member resolved to as well. Writing that effective value on
  // every member would turn a shared target into N per-device overrides, and the run-time resolver
  // hard-errors on an override naming a target the replaying installation doesn't carry (where an
  // absent one inherits). So the overrides are written only when the roster actually DISAGREES —
  // the paired-display session whose two devices run different apps, the one case where dropping
  // them replays both members against one app and calls it a pass.
  val targetsById = names.associateWith { deviceFor(it)!!.targetId }
  val membersDisagreeOnTarget = targetsById.values.distinct().size > 1
  return TrailblazeDeviceDefinition(
    devices = names.associateWith { name ->
      val bound = deviceFor(name)!!
      TrailblazeDeviceDefinition(
        classifier = bound.recordingClassifier(),
        target = bound.targetId?.takeIf { membersDisagreeOnTarget },
        description = bound.description,
      )
    },
  )
}

/**
 * The classifier slot this bound device would record under: its probed classifier segments folded
 * by the shared [compoundClassifier] rule the recording save keys its slot by, or the platform name
 * when nothing was probed. Never blank: platform is always known from the device id.
 */
private fun SessionDeviceBindings.BoundDevice.recordingClassifier(): String =
  trailblazeDeviceInfo?.classifiers.orEmpty().compoundClassifier()
    .ifBlank { trailblazeDeviceId.trailblazeDevicePlatform.name.lowercase() }

/**
 * Why [name] can't be used as a synthesized configuration name, or null when it is safe.
 *
 * The name lands in the saved YAML as a bare KEY twice — the `config.devices:` entry and every
 * step's recording leg — and the unified emitter writes a leg key unquoted, so a name carrying YAML
 * punctuation produces a file that either fails to parse or parses as something else. Every name on
 * this path is arbitrary operator text (a `--configuration` value, or bound `--bind NAME=…` names
 * joined with '-'), unlike a declared configuration's name, which came from YAML that already
 * parsed. Deliberately narrow: it accepts every classifier and configuration name this repo's
 * trails use, and refuses loudly rather than emitting an unreadable trail.
 */
internal fun unsafeConfigurationKeyReason(name: String): String? = when {
  name.isBlank() -> "it is blank"
  !name[0].isLetterOrDigit() -> "it must start with a letter or digit"
  else -> name.firstOrNull { !it.isLetterOrDigit() && it !in "-_." }
    ?.let { "'$it' is not allowed — use letters, digits, '-', '_' or '.'" }
}

// ─────────────────────────────────────────────────────────────────────────────
// Result types
// ─────────────────────────────────────────────────────────────────────────────

@Serializable
data class SessionResult(
  val sessionId: String? = null,
  val title: String? = null,
  val status: String? = null,
  val device: String? = null,
  val platform: String? = null,
  val path: String? = null,
  val file: String? = null,
  val message: String? = null,
  val error: String? = null,
  val yaml: String? = null,
  val artifacts: List<ArtifactEntry>? = null,
  val saveResult: String? = null,
  val steps: List<SessionStepEntry>? = null,
  /**
   * Target app id effective for this session. Resolved as: per-session
   * override → daemon-wide default → null. The [targetSource] field
   * disambiguates the three.
   */
  val target: String? = null,
  /**
   * Where [target] came from. One of:
   *  - [SessionToolSet.TARGET_SOURCE_SESSION_OVERRIDE] (`"session-override"`)
   *  - [SessionToolSet.TARGET_SOURCE_DAEMON_WIDE] (`"daemon-wide"`)
   *  - `null` (no target configured anywhere — historical session with the
   *    override already cleared, or a daemon with no `selectedTargetAppId` set).
   */
  val targetSource: String? = null,
) {
  fun toJson(): String = TrailblazeJsonInstance.encodeToString(serializer(), this)
}

@Serializable
data class SessionStepEntry(
  val index: Int,
  val type: String,
  val input: String,
)

@Serializable
data class ArtifactEntry(
  val name: String,
  val type: String,
  val sizeBytes: Long,
)

@Serializable
data class SessionListEntry(
  val id: String,
  val title: String? = null,
  val status: String,
  val startedAt: String? = null,
  val durationMs: Long? = null,
  val device: String? = null,
  val platform: String? = null,
)

@Serializable
data class SessionListResult(
  val sessions: List<SessionListEntry>,
  val total: Int,
) {
  fun toJson(): String = TrailblazeJsonInstance.encodeToString(serializer(), this)
}

@Serializable
data class DeviceLogsResult(
  val sessionId: String,
  val file: String,
  val totalLines: Int,
  val matchedLines: Int,
  val returnedLines: Int,
  val truncated: Boolean,
  val filter: String? = null,
  val timeRange: String? = null,
  val content: String,
) {
  fun toJson(): String = TrailblazeJsonInstance.encodeToString(serializer(), this)
}
