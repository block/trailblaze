package xyz.block.trailblaze.host

import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import xyz.block.trailblaze.host.devices.DeviceLocaleConfigurator
import xyz.block.trailblaze.host.lease.RemoteDeviceCall
import xyz.block.trailblaze.host.lease.RemoteDeviceReply
import xyz.block.trailblaze.host.lease.RemoteTrailblazeAgent
import kotlinx.datetime.Clock
import xyz.block.trailblaze.AgentMemory
import xyz.block.trailblaze.DeviceSetupToolsMemory
import xyz.block.trailblaze.agent.TrailblazeElementComparator
import xyz.block.trailblaze.agent.TrailblazeSystemPrompt
import xyz.block.trailblaze.api.ScreenState
import xyz.block.trailblaze.api.TrailblazeAgent
import xyz.block.trailblaze.BaseTrailblazeAgent
import xyz.block.trailblaze.KoogRunnableAgent
import xyz.block.trailblaze.devices.AndroidAccessibilityServiceDrivers
import xyz.block.trailblaze.devices.DeviceClassifierKey
import xyz.block.trailblaze.devices.TrailblazeDeviceClassifier
import xyz.block.trailblaze.devices.TrailblazeDeviceId
import xyz.block.trailblaze.devices.TrailblazeDeviceInfo
import xyz.block.trailblaze.devices.TrailblazeDevicePlatform
import xyz.block.trailblaze.devices.TrailblazeDriverType
import xyz.block.trailblaze.exception.TrailblazeException
import xyz.block.trailblaze.exception.TrailblazeSessionCancelledException
import xyz.block.trailblaze.host.android.AndroidSessionReconnector
import xyz.block.trailblaze.host.golden.SnapshotBaselineSource
import xyz.block.trailblaze.host.golden.SnapshotGoldenComparison
import xyz.block.trailblaze.host.ios.MobileDeviceUtils
import xyz.block.trailblaze.host.driver.HostRunDeps
import xyz.block.trailblaze.host.rules.BasePlaywrightNativeTest
import xyz.block.trailblaze.host.rules.HostTrailblazeLoggingRule
import xyz.block.trailblaze.host.yaml.MultiDeviceTargetBinding
import xyz.block.trailblaze.host.yaml.RunOnHostParams
import xyz.block.trailblaze.http.DynamicLlmClient
import xyz.block.trailblaze.http.NoOpLlmClient
import xyz.block.trailblaze.llm.RunYamlRequest
import xyz.block.trailblaze.llm.TrailblazeReferrer
import xyz.block.trailblaze.playwright.PlaywrightBrowserManager
import xyz.block.trailblaze.playwright.PlaywrightPageManager
import xyz.block.trailblaze.playwright.PlaywrightTrailblazeAgent
import xyz.block.trailblaze.logs.client.SessionMetadata
import xyz.block.trailblaze.logs.client.TrailblazeJsonInstance
import xyz.block.trailblaze.logs.client.TrailblazeLog
import xyz.block.trailblaze.logs.client.TrailblazeSession
import xyz.block.trailblaze.logs.model.SessionId
import xyz.block.trailblaze.logs.model.SessionStatus
import xyz.block.trailblaze.logs.model.TraceId
import xyz.block.trailblaze.mcp.agent.KoogTestAgentRunner
import xyz.block.trailblaze.agent.RecordedStepsOnlyRunner
import xyz.block.trailblaze.api.TestAgentRunner
import xyz.block.trailblaze.mcp.android.ondevice.rpc.GetScreenStateRequest
import xyz.block.trailblaze.mcp.android.ondevice.rpc.OnDeviceRpcClient
import xyz.block.trailblaze.mcp.android.ondevice.rpc.RpcResult
import xyz.block.trailblaze.host.devices.HostDeviceProfile
import xyz.block.trailblaze.host.devices.HostProbedDeviceClassifiers
import xyz.block.trailblaze.host.devices.IosNativeConnectedDevice
import xyz.block.trailblaze.host.devices.TrailblazeConnectedDevice
import xyz.block.trailblaze.host.ios.IosDriverTrailRunner
import xyz.block.trailblaze.host.ios.IosDriverTrailblazeAgent
import xyz.block.trailblaze.api.TargetTemplateContext
import xyz.block.trailblaze.logs.client.TrailblazeSessionProvider
import xyz.block.trailblaze.toolcalls.TrailblazeToolSurface
import xyz.block.trailblaze.model.TrailblazeConfig
import xyz.block.trailblaze.model.TrailblazeHostAppTarget
import xyz.block.trailblaze.model.toSessionToolRepo
import xyz.block.trailblaze.playwright.console.WebConsoleCapture
import xyz.block.trailblaze.playwright.tools.WebToolSetIds
import xyz.block.trailblaze.report.utils.TrailblazeYamlSessionRecording.generateUnifiedRecordedYaml
import xyz.block.trailblaze.yaml.toRecordingTrailConfig
import xyz.block.trailblaze.rules.TrailblazeRunnerUtil
import xyz.block.trailblaze.scripting.HostScriptedToolLauncher
import xyz.block.trailblaze.scripting.LaunchedScriptingRuntime
import xyz.block.trailblaze.scripting.finishScriptingRuntimeCleanup
import xyz.block.trailblaze.toolcalls.TrailExecution
import xyz.block.trailblaze.toolcalls.ResolvedAgentToolbox
import xyz.block.trailblaze.toolcalls.SessionDeviceBindings
import xyz.block.trailblaze.toolcalls.renderMultiDevicePromptSection
import xyz.block.trailblaze.toolcalls.TrailblazeTool
import xyz.block.trailblaze.toolcalls.isSuccess
import xyz.block.trailblaze.utils.ElementComparator
import xyz.block.trailblaze.toolcalls.TrailblazeKoogTool.Companion.toTrailblazeToolDescriptor
import xyz.block.trailblaze.toolcalls.TrailblazeToolExecutionContext
import xyz.block.trailblaze.toolcalls.TrailblazeToolRepo
import xyz.block.trailblaze.toolcalls.commands.SwitchDeviceTrailblazeTool
import xyz.block.trailblaze.toolcalls.TrailblazeToolResult
import xyz.block.trailblaze.trailhead.TrailheadRuns
import xyz.block.trailblaze.toolcalls.TrailblazeToolSet
import xyz.block.trailblaze.toolcalls.ResolvedToolSet
import xyz.block.trailblaze.toolcalls.TrailblazeToolSetCatalog
import xyz.block.trailblaze.tracing.TrailblazeTraceExporter
import xyz.block.trailblaze.ui.TrailblazeDeviceManager
import xyz.block.trailblaze.recordings.TrailRecordings
import xyz.block.trailblaze.util.Console
import xyz.block.trailblaze.yaml.TrailArgBinder
import xyz.block.trailblaze.yaml.TrailYamlItem
import xyz.block.trailblaze.yaml.createTrailblazeYaml
import xyz.block.trailblaze.report.otel.SessionOtelExport
import xyz.block.trailblaze.report.trace.SessionTraceFile
import xyz.block.trailblaze.yaml.internal.recordingClassifiersFor

object TrailblazeHostYamlRunner {

  init {
    HostWaypointWiring.ensureInstalled()
  }

  /**
   * Exports trace data after a session ends. Tries posting to the server first;
   * falls back to writing directly to the session logs directory on disk.
   *
   * Wrapped in [NonCancellable] so traces are saved even when the coroutine is
   * cancelled (e.g. trail timeout). Without this, the suspend call inside `finally`
   * would throw [CancellationException] and the trace would be silently lost.
   */
  private suspend fun exportAndSaveTrace(
    sessionId: SessionId,
    loggingRule: HostTrailblazeLoggingRule,
    noLogging: Boolean = false,
  ) {
    if (noLogging) {
      HostRunTraceRecording.end()
      return
    }
    withContext(kotlinx.coroutines.NonCancellable) {
      TrailblazeTraceExporter.exportAndSave(
        sessionId = sessionId,
        // Ends this run in the same step as taking its spans; see [HostRunTraceRecording.endAndDrain].
        drain = HostRunTraceRecording::endAndDrain,
        client = loggingRule.trailblazeLogServerClient,
        isServerAvailable = true, // Host runner always has a server running
        writeToDisk = { traceJson ->
          // The rule's own repo, not a re-derived `<git root>/logs`: this fallback writes the
          // trace for a session whose logs the rule already put in its configured directory, so
          // deriving a second location here filed trace.json away from its own session.
          val sessionDir = loggingRule.logsRepo.getSessionDir(sessionId)
          sessionDir.mkdirs()
          SessionTraceFile.merge(File(sessionDir, SessionTraceFile.FILE_NAME), traceJson)
          SessionOtelExport.pushIfConfigured(sessionId.value, traceJson)
        },
      )
    }
  }

  /**
   * Device-filtered app id for [resolved]: the first of its target's declared candidates that is
   * actually installed on [ResolvedTarget.deviceId]. Null when none is (or when the probe fails),
   * so handlers fall back to `ctx.target?.appIds[0]` and the launch fails downstream with a
   * clearer message than an exception thrown here would give.
   *
   * Per RESOLVED TARGET, not per session: a multi-device session probes each bound device against
   * the target THAT device runs, so two displays running different apps each resolve their own.
   */
  private fun resolveInstalledAppId(resolved: xyz.block.trailblaze.model.ResolvedTarget): String? =
    runCatching {
      MobileDeviceUtils.installedAppIdForTarget(resolved.target, resolved.deviceId) { deviceId ->
        // A failed probe throws and reaches the .onFailure log below, on Android as well as iOS. An
        // EMPTY inventory is the other shape a broken probe can take — a running device always has
        // packages — so it is logged too, or "ctx.target.resolveAppId returned undefined" would
        // arrive with no reason attached.
        MobileDeviceUtils.getInstalledAppIds(deviceId).also { installed ->
          if (installed.isEmpty()) {
            val candidates = resolved.appIds
            Console.log(
              "[TrailblazeHostYamlRunner] getInstalledAppIds returned 0 packages for " +
                "${resolved.deviceId} despite target declaring ${candidates.size} candidate(s) " +
                "[${candidates.joinToString()}] — the probe answered but listed nothing. appId will be null.",
            )
          }
        }
      }
    }.onFailure { e ->
      // Soft-fail (caller falls back to `ctx.target?.appIds[0]`) but log the underlying
      // reason — otherwise operators debugging "ctx.target.resolveAppId returned undefined"
      // have no signal whether the cause is a missing target or a device disconnect
      // mid-call. Android adb failures and bounded timeouts land here too.
      Console.log(
        "[TrailblazeHostYamlRunner] getInstalledAppIds resolution failed for " +
          "${resolved.deviceId}: ${e::class.simpleName}: ${e.message}",
      )
    }.getOrNull()

  /**
   * Spawn target-declared subprocess MCP servers (if any) and register their tools into the
   * session's [TrailblazeToolRepo]. Shared across every runner path so subprocess MCP is wired
   * universally — one spawn model, one stderr-file convention, one teardown shape, independent
   * of driver. Must be called from inside [executeTrailSession]'s session lambda since it
   * needs the live [SessionId].
   *
   * Returns `null` when the target declares no launchable (`script:`) entries — callers can
   * skip appending to their cleanup-tracking list in that case (an empty list in the cleanup
   * lambda is already a no-op, so the return-value check is just an optimization + a hook for
   * progress-message suppression).
   *
   * Cleanup is the caller's responsibility: wrap `runtime.shutdownAll()` in the cleanup lambda
   * inside `withContext(NonCancellable)` so teardown completes even when the surrounding
   * coroutine is cancelled (trail timeout, user abort) — otherwise subprocess + stderr-file
   * handles leak.
   */
  internal suspend fun launchSubprocessMcpServersIfAny(
    targetTestApp: TrailblazeHostAppTarget?,
    config: TrailblazeConfig,
    /** The trail file this session runs, whose workspace `ctx.surveys` loads surveys from. */
    trailFilePath: String? = null,
    sessionId: SessionId,
    deviceInfo: TrailblazeDeviceInfo,
    logsRepo: xyz.block.trailblaze.report.utils.LogsRepo,
    toolRepo: TrailblazeToolRepo,
    /** Extra session drivers beyond [deviceInfo]'s — see [HostScriptedToolLauncher.launch]. */
    additionalDriverTypes: Set<TrailblazeDriverType> = emptySet(),
    /** Drivers of the devices running [targetTestApp] — see [HostScriptedToolLauncher.launch]. */
    targetDriverTypes: Set<TrailblazeDriverType>? = null,
    onProgressMessage: (String) -> Unit,
  ): LaunchedScriptingRuntime? = HostScriptedToolLauncher.launch(
    targetTestApp = targetTestApp,
    config = config,
    trailFilePath = trailFilePath,
    sessionId = sessionId,
    deviceInfo = deviceInfo,
    logsRepo = logsRepo,
    toolRepo = toolRepo,
    classLoader = javaClass.classLoader,
    logPrefix = "[TrailblazeHostYamlRunner]",
    additionalDriverTypes = additionalDriverTypes,
    targetDriverTypes = targetDriverTypes,
    onProgressMessage = onProgressMessage,
  )

  private fun endCancelledSession(
    loggingRule: HostTrailblazeLoggingRule,
    session: TrailblazeSession,
    deviceLabel: String,
    cancellation: Throwable,
  ) {
    try {
      loggingRule.endSession(
        session,
        SessionStatus.Ended.Cancelled(
          durationMs = session.calculateDuration(),
          cancellationMessage = cancellation.message,
        ),
      )
    } catch (sessionEndFailure: Throwable) {
      if (sessionEndFailure !== cancellation) cancellation.addSuppressed(sessionEndFailure)
      Console.log("Ending the cancelled session also failed for $deviceLabel: ${sessionEndFailure.message}")
    }
  }

  /**
   * Common session lifecycle wrapper for trail execution.
   *
   * Handles session creation, standardized exception handling (cancellation,
   * failure screenshots, session end on error), trace export, and cleanup.
   * Each driver-specific method handles its own setup and passes execution
   * logic via [execute], eliminating duplicated try-catch-finally blocks.
   */
  internal suspend fun executeTrailSession(
    loggingRule: HostTrailblazeLoggingRule,
    overrideSessionId: SessionId?,
    testName: String,
    deviceLabel: String,
    sendSessionEndLog: Boolean,
    onProgressMessage: (String) -> Unit,
    screenshotProvider: () -> ScreenState,
    noLogging: Boolean = false,
    metadata: SessionMetadata = SessionMetadata(),
    cleanup: suspend () -> Unit = {},
    execute: suspend (TrailblazeSession) -> SessionId?,
  ): SessionId? = TrailExecution.within(metadata.trailId) {
    val sessionManager = loggingRule.sessionManager
    val session = if (overrideSessionId != null) {
      sessionManager.createSessionWithId(overrideSessionId, metadata)
    } else {
      sessionManager.startSession(testName, metadata)
    }
    loggingRule.setSession(session)

    // A new session is a new recording. The JUnit path resets in `beforeTestExecution`; this path —
    // the CLI and the daemon — had no equivalent, and relied on the trace exporter clearing after it
    // wrote. That coupled "flushed" to "finished", so a mid-run flush renamed the trace. Resetting
    // here is the boundary that actually exists: without it a long-lived daemon files every run it
    // ever serves under one trace id. Conditional, because the recorder is process-wide and this
    // daemon runs trails concurrently — see [HostRunTraceRecording].
    if (!HostRunTraceRecording.begin()) {
      Console.log(
        "📊 Another run is already recording — $deviceLabel shares its trace. " +
          "Its spans land in both sessions' trace.json.",
      )
    }

    var executionFailure: Throwable? = null
    try {
      execute(session)
    } catch (e: TrailblazeSessionCancelledException) {
      executionFailure = e
      Console.log("🚫 Session cancelled for $deviceLabel")
      onProgressMessage("Test session cancelled")
      if (sendSessionEndLog) endCancelledSession(loggingRule, session, deviceLabel, e)
      // Re-throw so DesktopYamlRunner.runYaml sees the cancel rather than a
      // silent null return that the outer layer would interpret as Success.
      // TrailblazeSessionCancelledException extends Exception (not
      // CancellationException), so DesktopYamlRunner catches it explicitly
      // and sets TrailExecutionResult.Cancelled.
      throw e
    } catch (e: CancellationException) {
      executionFailure = e
      Console.log("🚫 Coroutine cancelled for $deviceLabel: ${e.message}")
      onProgressMessage("Test execution cancelled")
      // A cancelled job (the CLI's Ctrl-C reaches the daemon as a run cancel) otherwise leaves the
      // session with only its Started log, and it reads as in progress forever. Trail Runner's Stop
      // writes Cancelled before it cancels; LogsRepo keeps the first Ended, so this can't overwrite
      // that or a Succeeded that already landed.
      if (sendSessionEndLog) endCancelledSession(loggingRule, session, deviceLabel, e)
      throw e
    } catch (t: Throwable) {
      executionFailure = t
      val failureMessage = t.message ?: t::class.java.simpleName
      Console.log("❌ ${t::class.java.simpleName} in $deviceLabel: $failureMessage")
      onProgressMessage("Test execution failed: $failureMessage")
      try {
        loggingRule.captureFailureScreenshot(session, screenshotProvider)
      } catch (screenshotFailure: Throwable) {
        if (screenshotFailure !== t) t.addSuppressed(screenshotFailure)
        Console.log(
          "Failure screenshot also failed for $deviceLabel: ${screenshotFailure.message}; " +
            "preserving the trail failure"
        )
      }
      if (sendSessionEndLog) {
        try {
          loggingRule.endSession(session, isSuccess = false, exception = t)
        } catch (sessionEndFailure: Throwable) {
          if (sessionEndFailure !== t) t.addSuppressed(sessionEndFailure)
          Console.log(
            "Ending the failed session also failed for $deviceLabel: ${sessionEndFailure.message}; " +
              "preserving the trail failure"
          )
        }
      }
      // Re-throw so the failure propagates to DesktopYamlRunner.runYaml's outer catch,
      // which sets executionResult = Failed. Returning null here was the silent-failure
      // bug uncovered while debugging a cached-LLM-model issue: a thrown
      // IllegalStateException inside a Playwright run got swallowed here, the runner
      // saw null and reported Success up the stack, and MCP told the user "✓ Done"
      // while the page was actually blank.
      throw t
    } finally {
      // Also ends this run's share of the trace recording.
      exportAndSaveTrace(session.sessionId, loggingRule, noLogging = noLogging)
      try {
        cleanup()
      } catch (cleanupFailure: Throwable) {
        val primaryFailure = executionFailure
        if (primaryFailure == null) {
          throw cleanupFailure
        }
        if (primaryFailure !== cleanupFailure) primaryFailure.addSuppressed(cleanupFailure)
        Console.log(
          "Cleanup also failed for $deviceLabel: ${cleanupFailure.message}; preserving the trail failure"
        )
      } finally {
        // Scripted resource finalizers reuse the live execution context and its session provider.
        // Clear it only after cleanup, otherwise a callback through ctx.tools runs without the
        // session state that existed when the resource was acquired.
        loggingRule.setSession(null)
      }
    }
  }

  /**
   * Runs a Trailblaze YAML test on a specific host-connected device with the given LLM client.
   *
   * Returns a [HostYamlRunResult] so the iOS simulator drivers can thread the last successful
   * tool's result up to `DesktopYamlRunner` — that's what lets `trailblaze tool <read-tool>` show
   * the tool's real return value. The other descriptors (web / Compose / Revyl) carry a null
   * `lastToolResult`: they surface their payloads to the CLI through their own dispatch branches,
   * not this one, so wrapping their session id is enough.
   *
   * [logsDir] is a JVM-side parameter rather than a [RunOnHostParams] field because that class is
   * `commonMain` and can't carry a [File]. Every host path needs it: each builds its own
   * [HostTrailblazeLoggingRule], whose own resolution lands on `<git root>/logs` regardless of the
   * `logsDirectory` setting, and then reads that same directory back to generate the recording and
   * compare snapshot goldens. Null keeps that fallback.
   */
  suspend fun runHostYaml(
    dynamicLlmClient: DynamicLlmClient,
    runOnHostParams: RunOnHostParams,
    deviceManager: TrailblazeDeviceManager,
    logsDir: File? = null,
  ): HostYamlRunResult {
    val driverType = runOnHostParams.trailblazeDriverType

    // Every driver that reaches this entry point runs through its descriptor. There is no
    // fallback: `DesktopDispatchDecision` sends only drivers whose tools do NOT run on the device
    // here, and each of those is descriptor-backed. `forDriver` throws naming the driver and the
    // remedy, which beats a generic path silently driving something it was never written for.
    // `HostDriverDescriptorRegistryTest` pins that coverage against the enum.
    val descriptor = deviceManager.hostDriverDescriptors.forDriver(driverType)
    return descriptor.runYaml(
      deps = HostRunDeps(
        dynamicLlmClient = dynamicLlmClient,
        deviceManager = deviceManager,
        logsDir = logsDir,
      ),
      params = runOnHostParams,
    )
  }

  /**
   * The directory host-local tools resolve trail-relative paths against — see
   * [xyz.block.trailblaze.MaestroTrailblazeAgent.workingDirectory]. One definition because every
   * agent this file builds must anchor identically: a companion resolving a path differently from
   * the primary would make the same trail-relative `hostPath` valid on one device and missing on
   * another, for no reason a reader could see.
   */
  internal fun RunYamlRequest.trailDirectory(): File? = trailFilePath?.let { File(it).parentFile }

  /**
   * The request a bound Android device's on-device runner is sent, naming THIS device. A
   * `deviceClassifierOverride` names the launch device, so a companion carries none and its own
   * classifiers govern.
   */
  internal fun RunYamlRequest.forBoundAndroidDevice(
    trailblazeDeviceId: TrailblazeDeviceId,
    driverType: TrailblazeDriverType,
    targetAppId: String?,
    isLaunchDevice: Boolean,
    runtimeClassifiers: List<String>? = null,
  ): RunYamlRequest = copy(
    trailblazeDeviceId = trailblazeDeviceId,
    driverType = driverType,
    targetAppName = targetAppId ?: targetAppName,
    deviceClassifierOverride = if (isLaunchDevice) runtimeClassifiers ?: deviceClassifierOverride else emptyList(),
  )

  /**
   * Session metadata naming the trail this request runs, so a tool can tell which trail it serves
   * through [TrailblazeSession.metadata]. Config extraction failing leaves the id null rather than
   * throwing: the run decodes the same YAML again inside the session, where its failure is logged.
   */
  internal fun RunYamlRequest.trailSessionMetadata(): SessionMetadata = SessionMetadata(
    trailId = runCatching { createTrailblazeYaml().extractTrailConfig(yaml)?.id }
      .getOrNull()
      ?.takeIf { it.isNotBlank() },
  )

  /**
   * Runs the agent on the host, dispatching each tool to the device it targets: an Android device
   * over its on-device RPC driver (accessibility or instrumentation), an iOS simulator or a browser
   * in-process. This is the runner for every multi-device session, whatever kind the launch is.
   *
   * The agent loop (LLM calls, tool selection) runs on the host JVM. Each individual tool
   * call to an Android device is serialized as single-step trail YAML and sent to the device,
   * which executes it via that device's driver.
   *
   * @return The host session ID on completion. Failures and cancellations propagate
   *   as exceptions — this function does NOT swallow exceptions and return null.
   *   See [executeTrailSession] re-throw semantics + the silent-failure fix.
   */
  suspend fun runHostAgentWithOnDeviceRpc(
    dynamicLlmClient: DynamicLlmClient,
    /**
     * The device the run launched against, already connected. Its [DeviceConnection.driverType] is
     * the session's driver, and its [DeviceConnection.targetTestApp] the session's target: the
     * capture app ids, recorded `targetAppName` and session-start `targetAppInfo` all follow it.
     */
    launchDevice: DeviceConnection,
    runYamlRequest: RunYamlRequest,
    onProgressMessage: (String) -> Unit,
    /**
     * Fired exactly once after the session is established (after `executeTrailSession` resolves
     * the session id), BEFORE we start dispatching trail items. Caller hooks session-scoped
     * out-of-band infrastructure here — most importantly the host-driven Android network capture
     * bridge, which has to be polling /proc/net/unix before the launch tool's first network
     * call. Defaulted to a no-op so existing callers (CLI, MCP, tests) stay compatible.
     */
    onSessionStarted: (SessionId) -> Unit = {},
    /**
     * The multi-device configuration this session selected and bound, or null for a
     * single-device run — see [MultiDeviceSessionRpc]. The caller (DesktopYamlRunner) resolves
     * the trail's `config.devices:` configuration entry, binds the launch device to the FIRST
     * declared name (the start device), and hands over already-connected, warmed-up devices for
     * the remaining names.
     */
    multiDeviceSession: MultiDeviceSessionRpc? = null,
    /** Directory this run's session logs are written to. See [runHostYaml]. */
    logsDir: File? = null,
    /** The run's `--no-logging` flag: no session files, no trace export. See [runHostYaml]. */
    noLogging: Boolean = false,
    /**
     * Whether a session is recording its launch device's screen. An iOS AXe launch device logs
     * each action without a screenshot while it is; see [IosDriverTrailRunner.shouldScreenshotBeforeAction].
     */
    isRecordingVideo: (SessionId) -> Boolean = { false },
  ): SessionId? {
    val driverType = launchDevice.driverType

    // ---- Per-device targets ----
    // A configuration's named devices may each declare their own `target:` (a paired-display trail
    // whose two displays run different apps), resolved by the caller; a device that declares none
    // inherits the session target.
    val startDeviceTarget: TrailblazeHostAppTarget? = launchDevice.targetTestApp
    val boundTargets: List<TrailblazeHostAppTarget> = MultiDeviceTargetBinding.boundTargets(
      startDeviceTarget = startDeviceTarget,
      companionTargets = multiDeviceSession?.companions?.values.orEmpty().map { it.targetTestApp },
    )
    val customToolClasses = MultiDeviceTargetBinding.customToolClasses(boundTargets, driverType)

    // Drivers a companion brings beyond the launch device's own.
    val companionDriverTypes: Set<TrailblazeDriverType> = multiDeviceSession?.companions.orEmpty().values
      .mapTo(mutableSetOf()) { it.driverType } - driverType
    // A bound browser's recorded tools must decode, its framework tool surface must register on
    // the session repo, and web-only scripted tools must spawn; a target's own scope for the web
    // driver does not carry them. This surface is deliberately NOT merged into `customToolClasses`,
    // which also feeds the Android RPC agents (whose on-device decoder has no web classes).
    val webCompanionToolSurface: ResolvedToolSet? =
      if (TrailblazeDriverType.PLAYWRIGHT_NATIVE !in companionDriverTypes + driverType) null else {
        val framework = TrailblazeToolSetCatalog.resolveForDriver(
          TrailblazeDriverType.PLAYWRIGHT_NATIVE,
          WebToolSetIds.ALL,
        )
        framework.copy(
          toolClasses = framework.toolClasses +
            // Across every bound target, not just the start device's: a per-device `target:` can put
            // a second target in the session, and its web tools have to decode here too.
            MultiDeviceTargetBinding.customToolClasses(boundTargets, TrailblazeDriverType.PLAYWRIGHT_NATIVE),
        )
      }
    val companionDriverToolSurfaces: List<ResolvedAgentToolbox> =
      MultiDeviceTargetBinding.companionDriverToolboxes(boundTargets, companionDriverTypes)
    val decodeToolClasses = customToolClasses + webCompanionToolSurface?.toolClasses.orEmpty() +
      companionDriverToolSurfaces.flatMap { it.toolClasses }

    val trailblazeYaml = createTrailblazeYaml(
      customTrailblazeToolClasses = decodeToolClasses,
    )

    // Probe the launch device up-front so a v3 trail can be lowered with the right closest-wins
    // recording for THIS device. v1 trails ignore the list.
    val selectionProbe = probeDevice(
      device = launchDevice,
      classifierOverride = runYamlRequest.deviceClassifierOverride.map(::TrailblazeDeviceClassifier),
    )
    val classifiers = selectionProbe.classifiers
    val recordingClassifiers: List<TrailblazeDeviceClassifier>

    // Envelope-tolerant decode: single-tool MCP dispatch decodes via decodeTools, not the legacy
    // list-shape parser; trail documents are unaffected.
    val trailItems = try {
      recordingClassifiers = trailblazeYaml.recordingClassifiersFor(
        runYamlRequest.yaml, classifiers,
        selectedDeviceConfiguration = multiDeviceSession?.configurationName,
      ) ?: classifiers
      trailblazeYaml.decodeTrailOrToolEnvelope(
        runYamlRequest.yaml,
        deviceClassifiers = classifiers,
        recordingClassifiers = recordingClassifiers,
        // A selected configuration's recording legs are keyed by its NAME and match exactly —
        // configuration names are invisible to the launch device's classifier chain.
        selectedDeviceConfiguration = multiDeviceSession?.configurationName,
      )
    } catch (e: Exception) {
      Console.log("❌ Failed to decode on-device-RPC trail YAML: ${e::class.simpleName}: ${e.message}")
      onProgressMessage("Failed to decode trail YAML: ${e.message}")
      // Re-throw so DesktopYamlRunner.runYaml's outer catch sets executionResult = Failed.
      // Returning null was the silent-failure pattern previously fixed for executeTrailSession.
      throw e
    }
    val launchProbe = ProbedDevice(selectionProbe.device, selectionProbe.profile, recordingClassifiers,
      selectionProbe.resolvedTarget, selectionProbe.appId, classifiers)
    val trailConfig = trailblazeYaml.extractTrailConfig(trailItems)

    // Honor `config.skip:` before opening any session — matches the CLI's pre-flight
    // `planTrailExecution` planner. This site short-circuits even earlier than the
    // ComposeRpc/Revyl sites because `executeTrailSession` hasn't been called yet here,
    // so the on-device-RPC runner never establishes a session for a skip-marked trail.
    trailblazeYaml.firstSkipReason(trailItems)?.let { skipReason ->
      Console.log(
        "[Trailblaze] Skipping trail" +
          (runYamlRequest.trailFilePath?.let { " ($it)" } ?: "") + ": $skipReason"
      )
      return null
    }

    // A launch browser opens in the trail's or lane's language, as a single-browser run's does. Set
    // before capture and the first navigation, since a context's locale is fixed when it is created.
    val launchBrowser = (launchDevice as? DeviceConnection.WebBrowser)?.pageManager
    if (runYamlRequest.config.sendSessionStartLog) {
      (launchBrowser as? PlaywrightBrowserManager)?.applyContextLocale(
        BasePlaywrightNativeTest.resolveBrowserLocale(
          trailLocale = trailConfig?.locale,
          laneLocale = System.getenv(BasePlaywrightNativeTest.WEB_LOCALE_ENV)?.takeIf { it.isNotBlank() },
        ),
      )
    }

    val loggingRule = HostTrailblazeLoggingRule(
      trailblazeDeviceInfoProvider = launchProbe::deviceInfo,
      logsDir = logsDir,
      noLogging = noLogging,
    )

    val trailblazeLlmModel = runYamlRequest.trailblazeLlmModel
    // ANDROID_TEST replays recordings only (see the runner below), so it builds no authenticated
    // client: a recorded run must not fail on a provider whose credentials it never needs. A step
    // that would reach inference fails fast on the no-op client instead.
    val llmClient = if (driverType == TrailblazeDriverType.ANDROID_TEST) {
      NoOpLlmClient()
    } else {
      dynamicLlmClient.createLlmClient()
    }

    // Same composer the on-device rules and the daemon use, so this target advertises the same
    // tools here as it does on device. Reads the target's `excluded_tools:` itself.
    //
    // The repo is session-scoped while targets are per-device, so a configuration binding more than
    // one target composes: the start device's target is the base and every other bound target's
    // RESOLVED tool scope rides along as additions, keeping each bound device's recorded tools
    // dispatchable. See `MultiDeviceTargetBinding.companionToolAdditions` for why the additions are
    // whole scopes rather than direct custom tools, and for how exclusions land.
    //
    // A web companion widens the same seam along the other axis — a second DRIVER rather than a
    // second target — so its surface joins the additions instead of replacing them. A session with
    // both (a phone and a browser, each on its own target) needs the union or one of them silently
    // loses its recorded tools. The start target's `excluded_tools:` still wins over the whole
    // composition, web surface included.
    val companionToolAdditions = MultiDeviceTargetBinding.companionToolAdditions(
      boundTargets = boundTargets,
      startDeviceTarget = startDeviceTarget,
      driverType = driverType,
    )
    // `switchDevice` is session-bound, not target-declared: a multi-device session adds the
    // `multi_device` toolset to its own surface so the LLM can hand the session over, and no target
    // has to know it might be cast into a pair. Recorded handovers never needed this — they dispatch
    // through the runner-util — so this is purely what makes the tool ADVERTISED.
    val handoverToolSurface = MultiDeviceTargetBinding.handoverToolSurface(
      isMultiDeviceSession = multiDeviceSession != null,
    )
    val toolRepo = startDeviceTarget.toSessionToolRepo(
      driverType = driverType,
      additional = (
        listOfNotNull<TrailblazeToolSurface>(
          companionToolAdditions,
          webCompanionToolSurface,
          handoverToolSurface,
        ) + companionDriverToolSurfaces
        ).let { surfaces ->
        ResolvedAgentToolbox(
          toolClasses = surfaces.flatMapTo(mutableSetOf()) { it.toolClasses },
          scriptedToolNames = surfaces.flatMapTo(mutableSetOf()) { it.scriptedToolNames },
        )
      },
    )

    // An AI-driven step in a multi-device session is now a supported shape: the model is told the
    // device roster and which one is active, and `switchDevice` is advertised to it, so a step
    // without a recording reaches a brain that can both see and address the cast. What remains
    // rejected lives in MultiDeviceSessionPreflight, which decides; this throws.
    //
    // Runs AFTER the repo is composed because one of those rules asks whether `switchDevice`
    // survived the start target's `excluded_tools:` — a question only the composed surface can
    // answer. Still ahead of the agent and the session, which is what "session start" means here.
    if (multiDeviceSession != null) {
      MultiDeviceSessionPreflight.rejectionReason(
        configurationName = multiDeviceSession.configurationName,
        selfHealEnabled = runYamlRequest.config.selfHeal,
        handoverToolAdvertised = SwitchDeviceTrailblazeTool::class in toolRepo.getRegisteredTrailblazeTools(),
        useRecordedSteps = runYamlRequest.useRecordedSteps,
        trailItems = trailItems,
        boundNames = setOf(multiDeviceSession.startDeviceName) + multiDeviceSession.companions.keys,
      )?.let { reason -> throw TrailblazeException(reason) }
    }

    // Shared by every bound agent, so a `remember` on one device resolves on another. Seeded before
    // any tool runs, via [AgentMemory.seedFrom]. An Android agent interpolates `{{var}}` tokens
    // against it at the RPC boundary AND pushes it to the device as each dispatch's
    // `memorySnapshot`, so on-device tools' `ctx.memory` reads the same seeded state.
    val memory = AgentMemory()
    val resolvedInitialMemory = memory.seedFrom(
      yamlDefaults = trailConfig?.memory,
      cliSeeds = runYamlRequest.initialMemorySeeds,
      cliSensitiveSeeds = runYamlRequest.initialMemorySensitiveSeeds,
    )
    // Seed args after memory; the host pushes them to the device via each dispatch's argsSnapshot.
    memory.seedArgs(TrailArgBinder.decodeProvided(runYamlRequest.initialArgs))
    val sensitiveMemoryKeys: Set<String> = memory.sensitiveKeys.toSet()

    // The one place a bound device's agent is built, for the launch device and every companion
    // alike, so two devices of the same kind can't be wired differently by role.
    fun boundAgent(probe: ProbedDevice): BoundSessionAgent {
      val sessionProvider = TrailblazeSessionProvider { loggingRule.session ?: error("Session not available") }
      return when (val device = probe.device) {
        is DeviceConnection.AndroidRpc -> {
          val rpcAgent = HostOnDeviceRpcTrailblazeAgent(
            rpcClient = device.rpcClient,
            // The template's device id feeds per-device concerns like the stream-screenshot source,
            // and its driver and `targetAppName` are THIS device's, so the on-device side agrees.
            runYamlRequestTemplate = runYamlRequest.forBoundAndroidDevice(
              trailblazeDeviceId = device.trailblazeDeviceId,
              driverType = device.driverType,
              targetAppId = device.targetTestApp?.id,
              isLaunchDevice = probe === launchProbe,
              runtimeClassifiers = recordingClassifiers.takeIf { it != classifiers }
                ?.map { it.classifier },
            ),
            trailblazeLogger = loggingRule.logger,
            trailblazeDeviceInfoProvider = probe::deviceInfo,
            sessionProvider = sessionProvider,
            // The union across bound targets: this set is the agent's tool SERIALIZER registry (it
            // builds the single-step YAML each dispatch sends), not an advertisement surface, so
            // narrowing it to this device's target would only make a cross-target call fail to
            // serialize. Keyed on this device's driver, never the launch device's.
            customToolClasses = MultiDeviceTargetBinding.customToolClasses(boundTargets, device.driverType),
            requireAndroidAccessibilityServiceOnRewarm =
              AndroidAccessibilityServiceDrivers.includes(device.driverType),
            trailblazeToolRepo = toolRepo,
            resolvedTarget = probe.resolvedTarget,
            appId = probe.appId,
            // Host-side `requiresHost` tools (e.g. a capture-reading tool) resolve capture artifacts
            // under this session's on-host log dir through the context this agent builds.
            sessionDirProvider = loggingRule.logsRepo::getSessionDir,
            workingDirectory = runYamlRequest.trailDirectory(),
            memory = memory,
            onScreenStateObserved = { response ->
              probe.profile.updateAndGet { it.withMeasuredSizeFrom(response) }
            },
            restartRunnerAfterAppExit = device.restartRunner,
            sessionReconnector = device.sessionReconnector,
          )
          BoundSessionAgent(
            agent = rpcAgent,
            screenStateProvider = rpcAgent.screenStateProvider,
            captureScreenState = { rpcAgent.captureScreenState() },
            closeStreamScreenshotSource = { rpcAgent.closeStreamScreenshotSource() },
          )
        }
        is DeviceConnection.WebBrowser -> {
          val webAgent = PlaywrightTrailblazeAgent(
            browserManager = device.pageManager,
            trailblazeLogger = loggingRule.logger,
            trailblazeDeviceInfoProvider = probe::deviceInfo,
            sessionProvider = sessionProvider,
            trailblazeToolRepo = toolRepo,
            sessionDirProvider = loggingRule.logsRepo::getSessionDir,
            memory = memory,
          ).apply { workingDirectory = runYamlRequest.trailDirectory() }
          BoundSessionAgent(
            agent = webAgent,
            // Self-bridges onto the Playwright thread — safe from the session's routing thread.
            screenStateProvider = webAgent.screenStateProvider,
            // Logging capture, NOT the LLM-facing `getScreenState()` behind `screenStateProvider`.
            // That one settles the page and CONSUMES the browser's pending detail requests, which
            // are reserved for the next snapshot the agent asks for — so routing a screenshot hook
            // through it would silently spend a step's detail request on a log entry, and pay a
            // settle per screenshot. Bridged onto the Playwright thread for the same reason the
            // provider is.
            captureScreenState = {
              device.pageManager.onPlaywrightThread {
                device.pageManager.captureScreenStateForLogging()
              }
            },
            // The browser's lifecycle (slot reuse vs owned launch) belongs to the caller that
            // provisioned it — see [DeviceConnection.WebBrowser].
            closeStreamScreenshotSource = {},
          )
        }
        is DeviceConnection.Remote -> {
          val remoteAgent = RemoteTrailblazeAgent(
            device = device.trailblazeDeviceId,
            driverType = device.driverType,
            call = device.call,
            trailblazeLogger = loggingRule.logger,
            trailblazeDeviceInfoProvider = probe::deviceInfo,
            sessionProvider = sessionProvider,
            customToolClasses = MultiDeviceTargetBinding.customToolClasses(boundTargets, device.driverType),
            trailblazeToolRepo = toolRepo,
            resolvedTarget = probe.resolvedTarget,
            appId = probe.appId,
            sessionDirProvider = loggingRule.logsRepo::getSessionDir,
            workingDirectory = runYamlRequest.trailDirectory(),
            memory = memory,
          )
          BoundSessionAgent(
            agent = remoteAgent,
            screenStateProvider = remoteAgent.screenStateProvider,
            captureScreenState = { withContext(Dispatchers.IO) { runCatching { remoteAgent.screenStateProvider() }.getOrNull() } },
            closeStreamScreenshotSource = {},
          )
        }
        is DeviceConnection.IosSimulator -> when (val iosDevice = device.connectedDevice) {
          is IosNativeConnectedDevice -> {
            val iosAgent = IosDriverTrailblazeAgent(
              deviceManager = iosDevice.createDeviceManager(
                probe.resolvedTarget?.let { TargetTemplateContext(appId = probe.appId, appIds = it.appIds) },
              ),
              trailblazeLogger = loggingRule.logger,
              trailblazeDeviceInfoProvider = probe::deviceInfo,
              sessionProvider = sessionProvider,
              nodeSelectorMode = runYamlRequest.config.nodeSelectorMode,
              trailblazeToolRepo = toolRepo,
              resolvedTarget = probe.resolvedTarget,
              appId = probe.appId,
              sessionDirProvider = loggingRule.logsRepo::getSessionDir,
              // The session's recording is the launch device's; a companion's step is not in it.
              isRecordingVideo = if (probe === launchProbe) isRecordingVideo else { _ -> false },
              memory = memory,
            ).apply { workingDirectory = runYamlRequest.trailDirectory() }
            BoundSessionAgent(
              agent = iosAgent,
              screenStateProvider = { iosDevice.screenState() },
              captureScreenState = { runCatching { iosDevice.screenState() }.getOrNull() },
              closeStreamScreenshotSource = {},
            )
          }
          else -> {
            val hostRunner = MaestroHostRunnerImpl(
              trailblazeDeviceId = device.trailblazeDeviceId,
              trailblazeLogger = loggingRule.logger,
              sessionProvider = sessionProvider,
              appTarget = device.targetTestApp,
              deviceClassifiers = probe.classifiers,
              injectedConnectedDevice = iosDevice,
            )
            val iosAgent = HostMaestroTrailblazeAgent(
              maestroHostRunner = hostRunner,
              trailblazeLogger = loggingRule.logger,
              trailblazeDeviceInfoProvider = probe::deviceInfo,
              sessionProvider = sessionProvider,
              nodeSelectorMode = runYamlRequest.config.nodeSelectorMode,
              trailblazeToolRepo = toolRepo,
              resolvedTarget = probe.resolvedTarget,
              appId = probe.appId,
              sessionDirProvider = loggingRule.logsRepo::getSessionDir,
              memory = memory,
            ).apply { workingDirectory = runYamlRequest.trailDirectory() }
            BoundSessionAgent(
              agent = iosAgent,
              screenStateProvider = hostRunner.screenStateProvider,
              captureScreenState = { runCatching { hostRunner.screenStateProvider() }.getOrNull() },
              closeStreamScreenshotSource = { hostRunner.closeStreamScreenshotSource() },
            )
          }
        }
      }
    }

    val primaryBound = boundAgent(launchProbe)
    val agent = primaryBound.agent

    // ---- Multi-device wiring (a selected `config.devices:` configuration) ----
    // One additional agent per named device, sharing the launch agent's logger, session, and
    // memory. `SessionDeviceBindings` is the single shared switch the `switchDevice`
    // tool flips (through the execution context every agent builds); everything below that
    // must follow the handover — screen capture, element comparison, recorded-tool dispatch —
    // reads the active device through it instead of binding the launch agent directly.
    val companionAgents: Map<String, BoundSessionAgent> =
      multiDeviceSession?.companions.orEmpty().mapValues { (_, companion) ->
        boundAgent(probeDevice(companion))
      }
    val deviceBindings: SessionDeviceBindings? = if (multiDeviceSession == null) {
      null
    } else {
      // The launch device is bound under the configuration's FIRST declared name (the start
      // device — declaration order is the launch marker); the remaining declared names bind
      // the companion agents. `switchDevice` addresses all of them by these names.
      //
      // Every device on this path has been probed, so identity comes from the probed info rather
      // than being passed alongside it — one source, so the binding's agreement invariant holds
      // by construction.
      fun boundDevice(
        deviceInfo: TrailblazeDeviceInfo,
        name: String,
        targetId: String?,
      ) = SessionDeviceBindings.BoundDevice(
        trailblazeDeviceId = deviceInfo.trailblazeDeviceId,
        trailblazeDeviceInfo = deviceInfo,
        description = multiDeviceSession.deviceDescriptions[name],
        targetId = targetId,
      )
      SessionDeviceBindings(
        devices = linkedMapOf(
          multiDeviceSession.startDeviceName to boundDevice(
            deviceInfo = loggingRule.trailblazeDeviceInfoProvider(),
            name = multiDeviceSession.startDeviceName,
            targetId = startDeviceTarget?.id,
          ),
        ).apply {
          companionAgents.forEach { (name, bound) ->
            put(
              name,
              boundDevice(
                deviceInfo = bound.agent.trailblazeDeviceInfoProvider(),
                name = name,
                targetId = multiDeviceSession.companions.getValue(name).targetTestApp?.id,
              ),
            )
          }
        },
      ).also { bindings ->
        agent.deviceBindings = bindings
        companionAgents.values.forEach { it.agent.deviceBindings = bindings }
      }
    }
    // `HostScriptedToolLauncher.launch` skips already-registered names, so the start device's
    // runtime wins a name both targets declare.
    val scriptedToolCompanions: List<Triple<TrailblazeHostAppTarget?, TrailblazeDriverType, () -> TrailblazeDeviceInfo>> =
      multiDeviceSession?.companions.orEmpty().map { (name, companion) ->
        Triple(
          companion.targetTestApp,
          companion.driverType,
          companionAgents.getValue(name).agent.trailblazeDeviceInfoProvider,
        )
      }
    val scriptedToolLaunchPlan: List<Pair<TrailblazeHostAppTarget?, () -> TrailblazeDeviceInfo>> =
      MultiDeviceTargetBinding.scriptedToolLaunchPlan(
        startDeviceTarget = startDeviceTarget,
        startDeviceDriver = driverType,
        startDeviceContext = loggingRule.trailblazeDeviceInfoProvider,
        companions = scriptedToolCompanions,
      )

    val agentsByName: Map<String, BoundSessionAgent> =
      if (multiDeviceSession == null) emptyMap() else companionAgents + (multiDeviceSession.startDeviceName to primaryBound)
    fun activeAgent(): BoundSessionAgent =
      deviceBindings?.let { agentsByName.getValue(it.activeName) } ?: primaryBound
    // Screen capture must follow a `switchDevice` handover, so every screen-state consumer
    // below reads the ACTIVE device through this indirection. Identical to the launch device's
    // provider for single-device sessions.
    val activeScreenStateProvider: () -> ScreenState = { activeAgent().screenStateProvider() }
    // Recorded-tool dispatch must follow the handover too (a step recorded after a `switchDevice`
    // runs on the switched-to device). Both brains take the [KoogRunnableAgent] interface, so a
    // thin router resolves the active agent per dispatch: tool execution, execution-context
    // construction (dynamic tools), and device info all follow a `switchDevice` handover.
    // Logger/session/memory delegate to the launch agent — they're shared across every bound
    // agent by construction. This same router is what AI-driven steps will dispatch through once
    // the LLM-facing wiring lands (multi-device sessions are recorded-only until then).
    val routingAgent: KoogRunnableAgent = if (deviceBindings == null) {
      agent
    } else {
      object : KoogRunnableAgent {
        override val trailblazeLogger get() = agent.trailblazeLogger
        override val trailblazeDeviceInfoProvider: () -> TrailblazeDeviceInfo =
          { activeAgent().agent.trailblazeDeviceInfoProvider() }
        override val sessionProvider get() = agent.sessionProvider
        override val memory get() = agent.memory
        override fun runTrailblazeTools(
          tools: List<TrailblazeTool>,
          traceId: TraceId?,
          screenState: ScreenState?,
          elementComparator: ElementComparator,
          screenStateProvider: (() -> ScreenState)?,
        ): TrailblazeAgent.RunTrailblazeToolsResult = activeAgent().agent.runTrailblazeTools(
          tools = tools,
          traceId = traceId,
          screenState = screenState,
          elementComparator = elementComparator,
          screenStateProvider = screenStateProvider,
        )
        override fun buildKoogToolExecutionContext(
          traceId: TraceId?,
          screenStateProvider: () -> ScreenState,
        ) = activeAgent().agent.buildKoogToolExecutionContext(
          traceId = traceId,
          screenStateProvider = screenStateProvider,
        )
      }
    }

    // Whether the roster also states the handover contract follows the repo's ACTUAL surface rather
    // than the multi-device condition that added it, so a target excluding `switchDevice` can't
    // leave the prompt describing a tool the model was never offered.
    //
    // Read per render, not captured: `addTrailblazeToolSet` can register after this point, and the
    // verify surface reads the same registration live (`TrailblazeToolRepo.handoverVerifyTools`).
    // A snapshot here would let a late registration advertise `switchDevice` on a verify step while
    // the prompt still told the model the session has no handover.
    val multiDevicePromptContextProvider: (() -> String?)? = deviceBindings?.let { bindings ->
      {
        bindings.renderMultiDevicePromptSection(
          handoverToolAdvertised = SwitchDeviceTrailblazeTool::class in toolRepo.getRegisteredTrailblazeTools(),
        )
      }
    }

    val elementComparator = TrailblazeElementComparator(
      screenStateProvider = activeScreenStateProvider,
      llmClient = llmClient,
      trailblazeLlmModel = trailblazeLlmModel,
      toolRepo = toolRepo,
    )

    // The `preferHostAgent` host-driven path: the loop runs on the host and dispatches tools to the
    // device over RPC. Recordings replay via the runner-util; only unrecorded steps reach the agent.
    // ANDROID_TEST is a merge-blocking gate that replays recordings only, wherever it runs: an
    // unrecorded step or a self-heal fails by name here exactly as it does on the device.
    val runner: TestAgentRunner = if (driverType == TrailblazeDriverType.ANDROID_TEST) {
      RecordedStepsOnlyRunner(activeScreenStateProvider)
    } else {
      KoogTestAgentRunner(
        agent = routingAgent,
        toolRepo = toolRepo,
        screenStateProvider = activeScreenStateProvider,
        elementComparator = elementComparator,
        llmClient = llmClient,
        trailblazeLlmModel = trailblazeLlmModel,
        logger = loggingRule.logger,
        sessionProvider = { loggingRule.session ?: error("Session not available") },
        maxLlmCalls = runYamlRequest.maxLlmCalls,
        systemPromptTemplate = TrailblazeSystemPrompt.compose(),
        alwaysShownTools = MultiDeviceTargetBinding.alwaysShownTools(
          boundTargets,
          companionDriverTypes + driverType,
        ),
      ).apply {
        perStepSystemPromptContextProvider = multiDevicePromptContextProvider
      }
    }

    // Per-tool screen capture for driver migration. Read from env var since the host runner
    // doesn't currently surface the on-device instrumentation arg map. The same env var is also
    // bridged to the on-device APK via [BlockTrailblazeDesktopAppConfig.additionalInstrumentationArgs],
    // so both sides see the toggle from a single source of truth — and [MaestroHostRunnerImpl]
    // reads it through the same helper, so the two host-side reads can't drift.
    //
    // captureScreenState() goes through the on-device RPC; the on-device side reads its own
    // `trailblaze.captureSecondaryTree` arg and (when set) returns a screen state with a true
    // UiAutomator viewHierarchy alongside the accessibility-tree trailblazeNodeTree. Both end up
    // in the snapshot log. Suspended directly (not wrapped in runBlocking) so single-thread
    // dispatchers don't deadlock. Reads the ACTIVE device so migration captures follow a
    // switchDevice handover.
    val migrationHooks = HostMigrationCapture.recordedToolHooks(
      // This path drives Android over RPC, where the on-device accessibility driver IS the
      // producer: its screen state carries the UiAutomator tree alongside the accessibility one.
      // Asked per tool against the ACTIVE device, because a `switchDevice` to a companion with no
      // producer (web) would otherwise log single-tree snapshots for the rest of the run.
      hasProducer = {
        activeAgent().agent.trailblazeDeviceInfoProvider().trailblazeDriverType.platform ==
          TrailblazeDevicePlatform.ANDROID
      },
      captureScreenState = { activeAgent().captureScreenState() },
      sessionProvider = { loggingRule.session },
      logSnapshot = { session, screenState, displayName ->
        loggingRule.logger.logSnapshot(
          session = session,
          screenState = screenState,
          displayName = displayName,
        )
      },
    )

    val runnerUtil = TrailblazeRunnerUtil(
      trailblazeRunner = runner,
      runTrailblazeTool = { tools ->
        if (deviceBindings == null) {
          primaryBound.runRecorded {
            agent.runTrailblazeTools(
              tools = tools,
              traceId = runYamlRequest.traceId,
            // No eager capture: tools on this path execute ON DEVICE against the device's own
            // live tree, so a host-side screen state is only ever read by host-local dispatches
            // (subprocess MCP / `requires_host` scripted tools). Passing null defers to the
            // context's lazy capture-on-read — an eager `screenStateProvider()` here was a full
            // screenshot RPC (~0.5-1s) per recorded tool that recorded replay never consumed,
              // the single largest per-action cost in https://github.com/block/trailblaze/issues/210.
              screenState = null,
              elementComparator = elementComparator,
              screenStateProvider = primaryBound.screenStateProvider,
            ).result
          }
        } else {
          // Multi-device: dispatch one tool at a time, resolving the active agent per tool, so
          // a recorded `switchDevice` reroutes the REST of the same recording to the new device
          // (the handover takes effect from the next dispatch). Each recorded tool is its own
          // single-tool RunYamlRequest on this path anyway (see the ToolBatchScope note below),
          // so per-tool dispatch changes routing only, not batching semantics. `screenState =
          // null` for the same lazy-capture reason as the single-device branch.
          var result: TrailblazeToolResult = TrailblazeToolResult.Success()
          for (tool in tools) {
            val active = activeAgent()
            result = active.runRecorded {
              active.agent.runTrailblazeTools(
                tools = listOf(tool),
                traceId = runYamlRequest.traceId,
                screenState = null,
                elementComparator = elementComparator,
                screenStateProvider = activeScreenStateProvider,
              ).result
            }
            if (!result.isSuccess()) break
          }
          result
        }
      },
      trailblazeLogger = loggingRule.logger,
      sessionProvider = { loggingRule.session ?: error("Session not available") },
      sessionUpdater = { loggingRule.setSession(it) },
      onBeforeRecordedTool = migrationHooks?.onBefore,
      onAfterRecordedTool = migrationHooks?.onAfter,
      trailheadReuse = TrailheadRuns.reuseEnabledFor(runYamlRequest.config.trailheadReuse),
      // `sharedToolBatch` is deliberately NOT wired here, unlike the other host runners in this
      // file:
      // 1. `agent.executeToolViaRpc` sends each recorded tool as its own single-tool
      //    `RunYamlRequest`, so the on-device `AndroidDeviceCommandExecutor` (and its
      //    clipboard cache) resets between tools on the DEVICE regardless of what this
      //    host-side context shares — there's no cross-tool device state for this bracket
      //    to preserve, unlike the in-process runners.
      // 2. When migration capture is enabled, the pre/post-tool hooks call
      //    `agent.captureScreenState()`, a suspend RPC call whose continuation is not
      //    guaranteed to resume on the entering thread. `ToolBatchScope` is thread-scoped
      //    (see its kdoc's THREAD_HOP note) and can't recover from that hop — it would leak
      //    the pushed SnapshotCache frame / installed ThreadLocal on the original thread.
    )

    val subprocessRuntimes = mutableListOf<LaunchedScriptingRuntime>()
    return executeTrailSession(
      loggingRule = loggingRule,
      overrideSessionId = runYamlRequest.config.overrideSessionId,
      testName = runYamlRequest.testName,
      deviceLabel = "rpc-runner:${launchDevice.trailblazeDeviceId.instanceId}",
      sendSessionEndLog = runYamlRequest.config.sendSessionEndLog,
      onProgressMessage = onProgressMessage,
      screenshotProvider = {
        runBlocking { activeAgent().captureScreenState() } ?: error("No screen state available")
      },
      noLogging = noLogging,
      metadata = runYamlRequest.trailSessionMetadata(),
      cleanup = {
        withContext(NonCancellable) {
          finishScriptingRuntimeCleanup(subprocessRuntimes) {
            // Detach from the shared H.264 tee (no-op unless TRAILBLAZE_ANDROID_STREAM_SCREENSHOT
            // engaged) so the underlying screenrecord doesn't outlive the session.
            primaryBound.closeStreamScreenshotSource()
            companionAgents.values.forEach { it.closeStreamScreenshotSource() }
            launchBrowser?.let { browser ->
              runCatching { browser.onPlaywrightThread { WebConsoleCapture.stop(browser.currentPage.context()) } }
            }
          }
        }
      },
    ) { session ->
      scriptedToolLaunchPlan.forEach { (planTarget, deviceInfoProvider) ->
        launchSubprocessMcpServersIfAny(
          targetTestApp = planTarget,
          config = runYamlRequest.config,
          trailFilePath = runYamlRequest.trailFilePath,
          sessionId = session.sessionId,
          deviceInfo = deviceInfoProvider(),
          logsRepo = loggingRule.logsRepo,
          toolRepo = toolRepo,
          // A web companion's own subprocess tools (e.g. a web sign-in tool) would otherwise be
          // gated out by the launch device's Android driver and never spawn. A web companion
          // inheriting the session target contributes no plan entry of its own, so the gate has to
          // widen on the entries that DO exist; `HostScriptedToolLauncher.launch` skips names it
          // already registered, so widening every entry spawns each tool once.
          additionalDriverTypes = if (webCompanionToolSurface == null) {
            emptySet()
          } else {
            setOf(TrailblazeDriverType.PLAYWRIGHT_NATIVE)
          },
          targetDriverTypes = MultiDeviceTargetBinding.devicesRunning(
            target = planTarget,
            startDeviceTarget = startDeviceTarget,
            startDeviceContext = loggingRule.trailblazeDeviceInfoProvider,
            companions = scriptedToolCompanions.map { (target, _, context) -> target to context },
          ).mapTo(mutableSetOf()) { it().trailblazeDriverType },
          onProgressMessage = onProgressMessage,
        )?.let { subprocessRuntimes += it }
      }
      if (runYamlRequest.config.sendSessionStartLog) {
        val deviceInfo = loggingRule.trailblazeDeviceInfoProvider()
        // See ComposeRpc site — derive a readable Suite::test identity from the path.
        val derivedTestIdentity = runYamlRequest.trailFilePath?.let {
          TrailRecordings.deriveTestIdentityFromTrailPath(it, fallbackClassName = "HostOnDeviceRpcRunner")
        }
        loggingRule.logger.log(
          session,
          TrailblazeLog.TrailblazeSessionStatusChangeLog(
            sessionStatus = SessionStatus.Started(
              trailConfig = trailConfig,
              trailFilePath = runYamlRequest.trailFilePath,
              testClassName = derivedTestIdentity?.className ?: "HostOnDeviceRpcRunner",
              testMethodName = derivedTestIdentity?.methodName ?: "run",
              trailblazeDeviceInfo = deviceInfo,
              rawYaml = trailblazeYaml.persistedTrailYaml(runYamlRequest.yaml, trailItems),
              hasRecordedSteps = trailblazeYaml.hasRecordedSteps(trailItems),
              trailblazeDeviceId = launchDevice.trailblazeDeviceId,
              trailSourceUrl = runYamlRequest.trailSourceUrl,
              resolvedInitialMemory = resolvedInitialMemory,
              sensitiveMemoryKeys = sensitiveMemoryKeys,
              // The START device's target: a session reports one target, and the start device is
              // the one it launched against. Per-device attribution is separate follow-up work.
              targetAppInfo = MobileDeviceUtils.resolveTargetAppInfo(
                target = startDeviceTarget,
                trailblazeDeviceId = launchDevice.trailblazeDeviceId,
                resolvedAppId = launchProbe.appId,
              ),
              // A configuration session's recording legs are keyed by the configuration NAME —
              // the save path reads it back from this log to key the merge.
              selectedDeviceConfiguration = multiDeviceSession?.configurationName,
            ),
            session = session.sessionId,
            timestamp = Clock.System.now(),
          ),
        )
      }

      onProgressMessage(
        "Starting the agent on host with ${driverType.name.lowercase()} driver via RPC (${trailItems.size} trail items)...",
      )

      requireActionableSteps(
        trailblazeYaml = trailblazeYaml,
        trailItems = trailItems,
        trailName = trailConfig?.title ?: runYamlRequest.trailFilePath,
      )

      // Fire the session-started callback BEFORE dispatching trail items but AFTER
      // [requireActionableSteps] above. Order matters and is intentional:
      // - AFTER requireActionableSteps: a YAML that fails the actionable-steps gate has no
      //   tools to run and would generate no out-of-band traffic, so spinning up session-scoped
      //   infrastructure (e.g. the network capture bridge) just to immediately tear it down
      //   would be wasted work and would confuse the operator with a phantom CONNECTED state
      //   on a session that never actually ran a tool.
      // - BEFORE the trail-item loop: the registered [AndroidNetworkCaptureActivator] has to be
      //   polling for the target's discovery side-channel before the first launch tool's first
      //   network call, otherwise it can miss a freshly-opened socket — see the activator's own
      //   stale-discovery resilience for the race the order avoids.
      // Errors are swallowed so a misbehaving listener can't take down the test.
      (listOf(launchDevice) + multiDeviceSession?.companions?.values.orEmpty()).forEach { device ->
        val iosDevice = (device as? DeviceConnection.IosSimulator)?.connectedDevice
        (iosDevice as? IosNativeConnectedDevice)?.onSessionStart(session.sessionId)
      }
      // The launch browser's console is the session's `device.log`, as in a single-browser run.
      if (launchBrowser != null && !loggingRule.logsRepo.readOnly) {
        runCatching {
          launchBrowser.onPlaywrightThread {
            WebConsoleCapture.start(
              ctx = launchBrowser.currentPage.context(),
              sessionId = session.sessionId.value,
              sessionDir = loggingRule.logsRepo.getSessionDir(session.sessionId),
            )
          }
        }.onFailure { Console.log("Auto-start of web console capture failed: ${it.message}") }
      }
      try {
        onSessionStarted(session.sessionId)
      } catch (t: Throwable) {
        Console.log(
          "[runHostAgentWithOnDeviceRpc] onSessionStarted callback threw — " +
            "continuing test run: ${t::class.java.simpleName}: ${t.message}"
        )
      }

      // One trail: the trailhead's teardown runs after it, whatever the outcome.
      runnerUtil.runTrail {
        // The run's setup tool calls, before anything else in the trail, the trailhead included.
        DeviceSetupToolsMemory.read(memory)?.let { setup ->
          runnerUtil.runDeviceSetup(setup, { trailblazeYaml.decodeTools(it).map { wrapper -> wrapper.trailblazeTool } }, toolRepo)
        }
        for (item in trailItems) {
          val itemResult = when (item) {
            is TrailYamlItem.PromptsTrailItem ->
              // Agent-agnostic: replays recorded steps deterministically and delegates only
              // unrecorded steps to the selected runner (legacy / KOOG). Honor the request's
              // useRecordedSteps (like the Revyl path) so a forced live re-blaze isn't silently
              // replayed here. Default unchanged.
              runnerUtil.runPromptSuspend(
                prompts = item.promptSteps,
                useRecordedSteps = runYamlRequest.useRecordedSteps,
                selfHeal = runYamlRequest.config.selfHeal,
                // The daemon client abandons a run that reports no progress for its watchdog window.
                onStepProgress = { step, total, text -> onProgressMessage("Step $step/$total: $text") },
              )
            is TrailYamlItem.TrailheadTrailItem ->
              runnerUtil.runPromptSuspend(
                prompts = listOf(item.trailhead.toPromptStep()),
                useRecordedSteps = true,
                selfHeal = runYamlRequest.config.selfHeal,
              )
            is TrailYamlItem.ToolTrailItem ->
              runnerUtil.runToolItem(item.tools.map { it.trailblazeTool })
            is TrailYamlItem.ConfigTrailItem ->
              item.config.context?.let { runner.appendToSystemPrompt(it) }
          }
          if (itemResult is TrailblazeToolResult.Error) {
            throw TrailblazeException(itemResult.errorMessage)
          }
        }
      }

      onProgressMessage("Host agent execution completed successfully")

      if (runYamlRequest.config.sendSessionEndLog) {
        // Active device, not the launch device: a trail that ends on a companion should end its
        // session log with that companion's screen. Identical to the launch device's provider for
        // single-device sessions.
        loggingRule.captureFinalScreenshot(session, activeScreenStateProvider)
        loggingRule.endSession(session, isSuccess = true)
      }

      generateAndSaveRecording(
        sessionId = session.sessionId,
        logsDir = loggingRule.logsRepo.logsDir,
        // Same superset the decode used, so a web companion's recorded steps round-trip.
        customToolClasses = decodeToolClasses,
      )

      session.sessionId
    }
  }

  /**
   * Asks the on-device agent to describe itself via a lightweight screen state probe: its
   * classifiers (e.g. ["android", "phone"]) and its pixel dimensions.
   *
   * One probe for both, because the response carries both. The dimensions matter beyond display —
   * `TrailblazeDeviceInfo` derives orientation from them, and scripted tools read them off
   * `ctx.device` — so this used to report every RPC-driven device as an implicitly-portrait 0x0
   * while the true size sat unread in the same response.
   *
   * Degrades rather than throws: an older agent without classifier support, or a failed RPC,
   * yields empty/[HostDeviceProfile.UNMEASURED] on the axis it couldn't answer. Callers supply
   * their own classifier fallback — which recovers classifiers but deliberately not size; see
   * [HostDeviceProfile.unknown] for why borrowing that probe's `wm size` would be worse than
   * reporting nothing.
   */
  private suspend fun queryDeviceProfile(
    onDeviceRpc: OnDeviceRpcClient,
  ): HostDeviceProfile {
    val probe = GetScreenStateRequest(
      includeScreenshot = false,
      includeAnnotatedScreenshot = false,
    )
    return when (val result = onDeviceRpc.rpcCall(probe)) {
      is RpcResult.Success -> HostDeviceProfile.fromScreenState(result.data)
      is RpcResult.Failure -> {
        // Names the RPC cause only. The caller's fallback logs what it recovers with, so
        // stating the recovery here too would be both duplicative and wrong.
        Console.log(
          "[Trailblaze] Failed to query device profile from on-device agent. " +
            "RPC failure: ${result.message}",
        )
        HostDeviceProfile.unknown()
      }
    }
  }

  /**
   * An already-connected device a session binds, the launch device or a companion — see
   * [runHostAgentWithOnDeviceRpc]. The caller owns connect/warm-up; the runner builds
   * a per-device agent around whichever transport the device's platform uses.
   */
  sealed interface DeviceConnection {
    val trailblazeDeviceId: TrailblazeDeviceId

    /** The driver this device runs, whatever the other devices in the session run. */
    val driverType: TrailblazeDriverType

    /**
     * This device's EFFECTIVE target — its own `target:` override when the configuration declares
     * one, else the session target every device inherits. Already resolved by the caller, which
     * owns the target registry. Drives this device's `ctx.target` (app ids resolved against THIS
     * device's installed packages) and its custom tools.
     */
    val targetTestApp: TrailblazeHostAppTarget?

    /**
     * An Android device driven over the on-device RPC transport by [driverType]. The caller runs
     * the connect/readiness flow; the runner builds a [HostOnDeviceRpcTrailblazeAgent] around the
     * client.
     */
    data class AndroidRpc(
      override val trailblazeDeviceId: TrailblazeDeviceId,
      val rpcClient: OnDeviceRpcClient,
      override val driverType: TrailblazeDriverType,
      override val targetTestApp: TrailblazeHostAppTarget? = null,
      /** Starts the on-device runner again; see [HostOnDeviceRpcTrailblazeAgent]'s `restartRunnerAfterAppExit`. */
      val restartRunner: (suspend () -> Unit)? = null,
      /**
       * Re-runs the caller's connect flow on [rpcClient] after the device reboots, for the
       * `android_reconnectSession` step. Null when the caller offers no such path; the step then
       * fails with a clear message rather than relaunching a runner it could never bind.
       */
      val sessionReconnector: AndroidSessionReconnector? = null,
    ) : DeviceConnection

    /**
     * A browser driven in-process against a host-owned Playwright browser (no device, no RPC). The caller owns the browser's lifecycle — reuse of a daemon slot vs a fresh launch,
     * and closing an owned browser at run end; the runner builds a [PlaywrightTrailblazeAgent]
     * around the manager.
     *
     * [targetTestApp] is the target this browser's own tools resolve against; a browser installs
     * no app, so a per-device `target:` here only selects a tool scope. Null means it inherits the
     * session target.
     */
    data class WebBrowser(
      override val trailblazeDeviceId: TrailblazeDeviceId,
      val pageManager: PlaywrightPageManager,
      override val targetTestApp: TrailblazeHostAppTarget? = null,
    ) : DeviceConnection {
      override val driverType: TrailblazeDriverType get() = TrailblazeDriverType.PLAYWRIGHT_NATIVE
    }

    /**
     * An iOS simulator driven host-side by its own simulator driver (IOS_HOST or IOS_AXE, per
     * [connectedDevice]). The caller connects it and releases its hold at run end; the runner
     * builds the matching iOS agent around it.
     */
    data class IosSimulator(
      override val trailblazeDeviceId: TrailblazeDeviceId,
      val connectedDevice: TrailblazeConnectedDevice,
      override val targetTestApp: TrailblazeHostAppTarget? = null,
    ) : DeviceConnection {
      override val driverType: TrailblazeDriverType get() = connectedDevice.trailblazeDriverType
    }

    /**
     * A device borrowed from another machine, of any platform, which runs each of its tools with
     * [driverType] there; see [RemoteTrailblazeAgent]. The caller holds the lease.
     */
    data class Remote(
      override val trailblazeDeviceId: TrailblazeDeviceId,
      override val driverType: TrailblazeDriverType,
      /** Sends one call to the device's lender. */
      val call: (RemoteDeviceCall) -> RemoteDeviceReply,
      override val targetTestApp: TrailblazeHostAppTarget? = null,
    ) : DeviceConnection
  }

  /**
   * What the session knows about one bound device before its agent exists. [profile] is a
   * reference because the device's size changes under the run (`setOrientation` swaps the axes,
   * and orientation is derived from them), so an Android agent refreshes it from every screen state
   * it reports — one per device, so a companion rotating can't rewrite the launch device's size.
   * An iOS simulator's connection reports its current size itself (see [deviceInfo]).
   */
  internal class ProbedDevice(
    val device: DeviceConnection,
    val profile: AtomicReference<HostDeviceProfile>,
    val classifiers: List<TrailblazeDeviceClassifier>,
    /** This device's own target and installed app id, which a tool reads as `ctx.target`. */
    val resolvedTarget: xyz.block.trailblaze.model.ResolvedTarget?,
    val appId: String?,
    val selectionClassifiers: List<TrailblazeDeviceClassifier> = classifiers,
  ) {
    /**
     * The device as a tool or a log sees it now: its current size, with the [classifiers] it was
     * given at session start. A screen that changes size mid-session (rotation, fold) must not
     * change what kind of device it is, or a trail's recorded steps would switch legs mid-run.
     */
    fun deviceInfo(): TrailblazeDeviceInfo {
      val size = profile.get()
      // A simulator's connection reads its own size per capture; the profile is a snapshot from the probe.
      val live = (device as? DeviceConnection.IosSimulator)?.connectedDevice
        ?.takeIf { it.deviceWidth > 0 && it.deviceHeight > 0 }
      return TrailblazeDeviceInfo(
        trailblazeDeviceId = device.trailblazeDeviceId,
        trailblazeDriverType = device.driverType,
        widthPixels = live?.deviceWidth ?: size.widthPixels,
        heightPixels = live?.deviceHeight ?: size.heightPixels,
        classifiers = classifiers,
        metadata = mapOf(DeviceClassifierKey.EXECUTION_DEVICE_CLASS to selectionClassifiers.joinToString("-") { it.classifier }),
        initialLocale = DeviceLocaleConfigurator.appliedLocale(device.trailblazeDeviceId),
      )
    }
  }

  private suspend fun probeDevice(
    device: DeviceConnection,
    classifierOverride: List<TrailblazeDeviceClassifier> = emptyList(),
  ): ProbedDevice {
    val profile = when (device) {
      is DeviceConnection.AndroidRpc -> queryDeviceProfile(device.rpcClient)
      is DeviceConnection.IosSimulator -> HostDeviceProfile(
        classifiers = emptyList(),
        widthPixels = device.connectedDevice.deviceWidth,
        heightPixels = device.connectedDevice.deviceHeight,
      )
      // Unmeasured deliberately: a browser's viewport has no free read (capturing would settle the
      // page and spend a step's pending detail request), and a resize tool can change it anyway.
      is DeviceConnection.WebBrowser -> HostDeviceProfile(
        classifiers = listOf(TrailblazeDevicePlatform.WEB.asTrailblazeDeviceClassifier()),
        widthPixels = HostDeviceProfile.UNMEASURED,
        heightPixels = HostDeviceProfile.UNMEASURED,
      )
      // Measured and classified by its lender, which knows the device.
      is DeviceConnection.Remote -> {
        val state = withContext(Dispatchers.IO) {
          device.call(RemoteDeviceCall(device.trailblazeDeviceId.toFullyQualifiedDeviceId(), RemoteDeviceCall.Op.SCREEN_STATE))
        }.screenState
        HostDeviceProfile(
          classifiers = state?.classifiers.orEmpty().map(::TrailblazeDeviceClassifier)
            .ifEmpty { listOf(device.trailblazeDeviceId.trailblazeDevicePlatform.asTrailblazeDeviceClassifier()) },
          widthPixels = state?.deviceWidth ?: HostDeviceProfile.UNMEASURED,
          heightPixels = state?.deviceHeight ?: HostDeviceProfile.UNMEASURED,
        )
      }
    }
    // A browser installs no app, so its target only selects a tool scope.
    val resolvedTarget = if (device is DeviceConnection.WebBrowser) {
      null
    } else {
      MultiDeviceTargetBinding.agentResolvedTarget(device.targetTestApp, device.trailblazeDeviceId)
    }
    return ProbedDevice(
      device = device,
      profile = AtomicReference(profile),
      classifiers = classifierOverride
        .ifEmpty { profile.classifiers }
        .ifEmpty { HostProbedDeviceClassifiers.forDevice(device.trailblazeDeviceId) },
      resolvedTarget = resolvedTarget,
      appId = resolvedTarget?.let { target ->
        if (device is DeviceConnection.Remote) resolveRemoteAppId(target, device) else resolveInstalledAppId(target)
      },
    )
  }

  /** [resolveInstalledAppId] for a borrowed device, whose apps its lender lists. */
  private suspend fun resolveRemoteAppId(
    resolved: xyz.block.trailblaze.model.ResolvedTarget,
    device: DeviceConnection.Remote,
  ): String? = withContext(Dispatchers.IO) {
    runCatching {
      MobileDeviceUtils.installedAppIdForTarget(resolved.target, resolved.deviceId) {
        device.call(RemoteDeviceCall(device.trailblazeDeviceId.toFullyQualifiedDeviceId(), RemoteDeviceCall.Op.INSTALLED_APPS))
          .installedAppIds.orEmpty()
      }
    }.onFailure { e ->
      Console.log("[TrailblazeHostYamlRunner] listing apps on ${resolved.deviceId} through its lender failed: ${e.message}")
    }.getOrNull()
  }

  /**
   * One bound device's agent plus the per-transport capture/cleanup surface the session loop
   * needs. Multi-device sessions bind heterogeneous agents (Android RPC, in-process Playwright)
   * whose shared supertype [BaseTrailblazeAgent] doesn't carry screen capture or stream-source
   * teardown — this wrapper closes that gap without widening the agent interface.
   */
  private class BoundSessionAgent(
    val agent: BaseTrailblazeAgent,
    val screenStateProvider: () -> ScreenState,
    /** Suspend capture used by the snapshot/screenshot hooks; null when capture failed. */
    val captureScreenState: suspend () -> ScreenState?,
    val closeStreamScreenshotSource: () -> Unit,
  ) {
    /** A browser replays a recorded tool scripted, as a single-browser run does: its captures keep filled secrets out. */
    fun <T> runRecorded(block: () -> T): T = if (agent is PlaywrightTrailblazeAgent) agent.runScripted(block) else block()
  }

  /**
   * A resolved-and-bound multi-device configuration for one session — the runtime counterpart of
   * a `config.devices:` configuration entry (an entry carrying an inner `devices:` map of named
   * devices). The launch device IS the start device: [startDeviceName] is the configuration's
   * FIRST declared name and binds to the device the run launched against; [companions] carries
   * the remaining names in declaration order, each already connected and warmed up.
   */
  data class MultiDeviceSessionRpc(
    /** The selected configuration entry's name (e.g. `pos-pair`) — also the recordings' leg key. */
    val configurationName: String,
    /** The configuration's first declared device name; bound to the launch device. */
    val startDeviceName: String,
    /** The non-start named devices in declaration order. Never contains [startDeviceName]. */
    val companions: Map<String, DeviceConnection>,
    /** Human-readable role descriptions from the selected configuration, including start. */
    val deviceDescriptions: Map<String, String?>,
  ) {
    init {
      require(startDeviceName !in companions) {
        "start device '$startDeviceName' must not also appear in companions ${companions.keys}"
      }
    }
  }

  /**
   * Result of recording generation, containing info needed to copy the recording
   * back to the trail source directory.
   */
  data class RecordingResult(
    val recordingFile: File,
    val deviceClassifiers: List<xyz.block.trailblaze.devices.TrailblazeDeviceClassifier>,
    val driverType: String?,
    /**
     * The multi-device configuration the session selected, or null for a single-device run.
     * When set, the recording's legs are keyed by this name rather than [deviceClassifiers].
     */
    val selectedDeviceConfiguration: String? = null,
  )

  /**
   * Env var naming a baseline run to diff `takeSnapshot` captures against when the run itself
   * carries no [RunOnHostParams.snapshotBaselineRef] — an http(s) URL to a session logs zip, a
   * local zip, or an extracted session directory. Set it on the process that executes the
   * comparison (the daemon / desktop app for delegated runs, the CLI for `--no-daemon` runs).
   */
  const val SNAPSHOT_BASELINE_ENV_VAR = "TRAILBLAZE_SNAPSHOT_BASELINE"

  /** Env-var counterpart of [RunOnHostParams.snapshotBaselineThresholdPercent]. */
  const val SNAPSHOT_BASELINE_THRESHOLD_ENV_VAR = "TRAILBLAZE_SNAPSHOT_BASELINE_THRESHOLD"

  /**
   * Compares each snapshot taken during [sessionId] against its reference image.
   *
   * Two modes:
   *  - **Baseline run** (when [snapshotBaselineRef] or `TRAILBLAZE_SNAPSHOT_BASELINE` is set):
   *    references come from a PREVIOUS run's session artifacts (e.g. CI's `latest_success.zip`),
   *    matched by snapshot name — no golden files in the repo. A baseline that was explicitly
   *    requested but cannot be resolved FAILS the run (via [TrailblazeException]) instead of
   *    silently comparing nothing.
   *  - **Checked-in goldens** (default): resolved from the trail file's directory using the
   *    pattern `{device-classifier}.{snapshot-name}.golden.png`.
   *
   * In both modes a snapshot with no reference is skipped (not a failure) — this allows new
   * trails/snapshots to run before their reference exists.
   */
  internal fun compareSnapshotsAgainstGoldens(
    sessionId: SessionId,
    logsDir: File,
    snapshotBaselineRef: String? = null,
    snapshotBaselineThresholdPercent: Double? = null,
  ): SnapshotGoldenComparison.GoldenComparisonResult? {
    val baselineRef = snapshotBaselineRef?.takeIf { it.isNotBlank() }
      ?: System.getenv(SNAPSHOT_BASELINE_ENV_VAR)?.takeIf { it.isNotBlank() }

    val comparison = try {
      // Plain child join, not LogsRepo.getSessionDir — that would mkdir and defeat this guard.
      val sessionDir = File(logsDir, sessionId.value)
      // No session directory means no snapshot logs and no images to compare — with `--no-logging`
      // that is the normal state, not an empty result. A requested baseline must say so rather
      // than pass having compared nothing.
      if (!sessionDir.exists()) {
        if (baselineRef != null) {
          throw TrailblazeException(
            "Snapshot baseline '$baselineRef' was requested but this run wrote no session logs " +
              "(${sessionDir.absolutePath}); snapshot comparison needs the run's captures, so it " +
              "cannot be combined with logging disabled",
          )
        }
        return null
      }

      val logs = sessionDir.listFiles()
        ?.filter { it.extension == "json" }
        ?.mapNotNull { file ->
          try { TrailblazeJsonInstance.decodeFromString<TrailblazeLog>(file.readText()) }
          catch (_: Exception) { null }
        }
        ?.sortedBy { it.timestamp }
        ?: return null

      if (baselineRef != null) {
        compareAgainstBaselineRun(sessionId, sessionDir, logs, baselineRef, snapshotBaselineThresholdPercent)
      } else {
        SnapshotGoldenComparison.compare(
          sessionId = sessionId,
          sessionDir = sessionDir,
          logs = logs,
        )
      }
    } catch (e: TrailblazeException) {
      // A baseline the caller explicitly asked for could not be resolved/compared — a silent
      // pass here is the false green this feature exists to prevent.
      throw e
    } catch (e: Exception) {
      // Same rule for anything else that goes wrong (temp-dir creation, image decode, IO): with a
      // baseline requested, "comparison error" must not degrade into "compared nothing, passed".
      if (baselineRef != null) {
        throw TrailblazeException(
          "Snapshot baseline '$baselineRef' comparison failed: ${e.message ?: e::class.simpleName}",
        )
      }
      Console.log("[Golden] Comparison error (non-fatal): ${e.message}")
      return null
    }

    val tag = "[${comparison.referenceLabel.replaceFirstChar { it.uppercase() }}]"
    Console.log("$tag ${comparison.summary}")
    comparison.results.forEach { r ->
      if (r.goldenFound && !r.passed) {
        Console.log(
          "$tag ❌ '${r.snapshotName}': ${"%.2f".format(r.diffPercent)}% diff" +
            " (${r.pixelDifferences}/${r.totalPixels} pixels," +
            " threshold ${r.thresholdPercent}%)"
        )
      }
    }
    return comparison
  }

  /**
   * Resolves [baselineRef] (download / unzip as needed) and diffs the session's snapshots
   * against it. Resolution failures throw [TrailblazeException] — the caller asked for this
   * comparison, so "could not fetch the baseline" must fail the run, not skip it.
   */
  /** Default when neither the request nor the environment names a threshold. */
  internal const val DEFAULT_SNAPSHOT_BASELINE_THRESHOLD = 2.0

  /**
   * The threshold to compare at: the request's value, else [SNAPSHOT_BASELINE_THRESHOLD_ENV_VAR],
   * else [DEFAULT_SNAPSHOT_BASELINE_THRESHOLD]. Both sources get the 0..100 check
   * `--snapshot-baseline-threshold` applies, and an unparseable env value fails rather than
   * silently defaulting: `-1` makes nothing pass, `500` makes nothing fail, and `2,0` reads as
   * neither the 2 the author meant nor an error they can see.
   */
  internal fun resolveBaselineThreshold(requested: Double?, envValue: String?): Double {
    fun validated(value: Double, source: String): Double {
      // NaN compares false against both bounds, so an unguarded range test lets it through and then
      // every `diffPercent > threshold` is false — the gate reports differences and passes anyway.
      if (!value.isFinite() || value < 0.0 || value > 100.0) {
        throw TrailblazeException("Snapshot baseline threshold from $source must be between 0 and 100 (got $value)")
      }
      return value
    }
    requested?.let { return validated(it, "the run request") }
    val env = envValue?.takeIf { it.isNotBlank() } ?: return DEFAULT_SNAPSHOT_BASELINE_THRESHOLD
    val parsed = env.toDoubleOrNull()
      ?: throw TrailblazeException("$SNAPSHOT_BASELINE_THRESHOLD_ENV_VAR is not a number: '$env'")
    return validated(parsed, SNAPSHOT_BASELINE_THRESHOLD_ENV_VAR)
  }

  private fun compareAgainstBaselineRun(
    sessionId: SessionId,
    sessionDir: File,
    logs: List<TrailblazeLog>,
    baselineRef: String,
    thresholdPercent: Double?,
  ): SnapshotGoldenComparison.GoldenComparisonResult {
    val resolvedThreshold = resolveBaselineThreshold(
      thresholdPercent,
      System.getenv(SNAPSHOT_BASELINE_THRESHOLD_ENV_VAR),
    )

    val workDir = Files.createTempDirectory("trailblaze-snapshot-baseline").toFile()
    try {
      val baseline = try {
        SnapshotBaselineSource.resolve(baselineRef, workDir)
      } catch (e: Exception) {
        throw TrailblazeException("Snapshot baseline '$baselineRef' could not be resolved: ${e.message}")
      }
      if (baseline.snapshotsByName.isEmpty()) {
        Console.log("[Baseline] Baseline session at '$baselineRef' contains no takeSnapshot captures")
      }
      Console.log("[Baseline] Comparing snapshots against ${baseline.sourceDescription}")
      return SnapshotGoldenComparison.compareToBaseline(
        sessionId = sessionId,
        sessionDir = sessionDir,
        logs = logs,
        baseline = baseline,
        thresholdPercent = resolvedThreshold,
      )
    } finally {
      // Diff images land in the CURRENT session's directory; the downloaded/extracted baseline
      // is no longer needed once the comparison has run.
      workDir.deleteRecursively()
    }
  }

  internal fun requireActionableSteps(
    trailblazeYaml: xyz.block.trailblaze.yaml.TrailblazeYaml,
    trailItems: List<TrailYamlItem>,
    trailName: String?,
  ) {
    if (!trailblazeYaml.hasActionableSteps(trailItems)) {
      throw TrailblazeException(
        "Trail '${trailName ?: "unknown"}' has no executable steps — this would be a false positive pass. " +
          "Add prompts or tool steps to this trail file.",
      )
    }
  }

  /**
   * Whether [logs]' recording should keep only the objective attempts that succeeded: true for a
   * session that self-healed a step and did not fail.
   *
   * A healed step runs as two objective attempts with the same step text — the recorded replay that
   * failed, then the AI's retry that succeeded. Recorded as-is, the failed attempt keeps the step's
   * slot (with the broken tool) and the retry lands as an extra duplicate step, so saving that back
   * into the trail keeps the break and shifts the step count. Keeping only successful attempts
   * folds the retry into the step it healed. In a session that did not fail, every failed attempt
   * was healed, so nothing else is dropped. A failed session is not folded: each attempt keeps its
   * own step. The generator never records a call that failed, in either case.
   *
   * "Did not fail" means no end status the session recorded is a failure — a session with no end
   * status yet counts. Some producers write the recording on their success path BEFORE the session
   * ends (the Compose driver, and any run with `sendSessionEndLog` off), and those must fold too,
   * because the CLI keeps the first recording written. Every status is checked by type rather than
   * by taking the last one: callers read raw log files, whose timestamps are not clock-normalized,
   * so the last one by timestamp need not be the final one.
   *
   * "Self-healed" takes the same evidence the save decision does
   * ([xyz.block.trailblaze.cli.TrailCommand.sessionSelfHealed]): a self-heal hand-off log, or a
   * heal-marked end status. Either one alone is enough, so a run the save counts as healed is
   * always recorded as healed.
   */
  internal fun recordHealedStepsOnly(logs: List<TrailblazeLog>): Boolean {
    val endStatuses = logs.filterIsInstance<TrailblazeLog.TrailblazeSessionStatusChangeLog>()
      .map { it.sessionStatus }
      .filterIsInstance<SessionStatus.Ended>()
    val selfHealed = logs.any { it is TrailblazeLog.SelfHealInvokedLog } ||
      endStatuses.any { it is SessionStatus.Ended.SucceededWithSelfHeal }
    return selfHealed &&
      endStatuses.all { it is SessionStatus.Ended.SucceededWithSelfHeal || it is SessionStatus.Ended.Succeeded }
  }

  internal fun generateAndSaveRecording(
    sessionId: SessionId,
    logsDir: File,
    customToolClasses: Set<kotlin.reflect.KClass<out xyz.block.trailblaze.toolcalls.TrailblazeTool>> = emptySet(),
  ): RecordingResult? {
    try {
      // Plain child join, not LogsRepo.getSessionDir — that would mkdir and defeat this guard.
      val sessionDir = File(logsDir, sessionId.value)
      if (!sessionDir.exists()) {
        Console.log("Session directory not found at ${sessionDir.absolutePath}, skipping recording generation")
        return null
      }

      // By name first so same-millisecond logs keep write order under the stable timestamp sort;
      // listFiles() order is the filesystem's. See TrailCommand.generateRecordingForSession.
      val logFiles = sessionDir.listFiles()?.filter { it.extension == "json" }?.sortedBy { it.name }
        ?: emptyList()
      val logs = logFiles.mapNotNull { file ->
        try {
          TrailblazeJsonInstance.decodeFromString<TrailblazeLog>(file.readText())
        } catch (_: Exception) {
          null
        }
      }.sortedBy { it.timestamp }

      if (logs.isEmpty()) {
        Console.log("No logs found for session, skipping recording generation")
        return null
      }

      // Extract session config from the Started status log to enrich the recording
      val startedStatus = logs
        .filterIsInstance<TrailblazeLog.TrailblazeSessionStatusChangeLog>()
        .map { it.sessionStatus }
        .filterIsInstance<xyz.block.trailblaze.logs.model.SessionStatus.Started>()
        .firstOrNull()

      val sessionTrailConfig = startedStatus?.toRecordingTrailConfig()

      // The on-disk intermediate is a unified trail document; the save-back step re-reads it and
      // merges this device's slot. Blank when the session has no device classifier to key the
      // recording on, or when the recording has a shape a trail can't hold — nothing to write.
      // A configuration session's legs are keyed by the configuration NAME (from the Started
      // log), matched exactly — never by the launch device's classifier chain.
      val recordingYaml = logs.generateUnifiedRecordedYaml(
        sessionTrailConfig = sessionTrailConfig,
        customToolClasses = customToolClasses,
        selectedDeviceConfiguration = startedStatus?.selectedDeviceConfiguration,
        successfulObjectivesOnly = recordHealedStepsOnly(logs),
      )
      if (recordingYaml.isBlank()) {
        // info, not log: no recording artifact is written at all for this session, so the line has
        // to be at least as visible as the "Recording saved" line it stands in for.
        Console.info(
          "No recording written for session ${sessionId.value}: the run produced no unified " +
            "recording (no device classifier, or a shape the trail format can't hold).",
        )
        return null
      }

      // Save to session directory
      val sessionRecordingFile = File(sessionDir, "recording.trail.yaml")
      sessionRecordingFile.writeText(recordingYaml)
      Console.log("Recording saved to: ${sessionRecordingFile.absolutePath}")

      val classifiers = startedStatus?.trailblazeDeviceInfo?.classifiers ?: emptyList()
      val driverType = startedStatus?.trailblazeDeviceInfo?.trailblazeDriverType?.name

      return RecordingResult(
        recordingFile = sessionRecordingFile,
        deviceClassifiers = classifiers,
        driverType = driverType,
        selectedDeviceConfiguration = startedStatus?.selectedDeviceConfiguration,
      )
    } catch (e: Exception) {
      Console.log("Failed to generate recording: ${e.message}")
      return null
    }
  }
}
