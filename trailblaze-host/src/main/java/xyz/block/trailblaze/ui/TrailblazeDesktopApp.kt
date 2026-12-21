package xyz.block.trailblaze.ui

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import xyz.block.trailblaze.cli.CliReportGenerator
import xyz.block.trailblaze.cli.CliRunDeviceResolution
import xyz.block.trailblaze.cli.CliRunDeviceResolver
import xyz.block.trailblaze.cli.CliRunDriverResolution
import xyz.block.trailblaze.cli.CliRunDriverResolver
import xyz.block.trailblaze.cli.DaemonClient
import xyz.block.trailblaze.cli.DaemonSettingsBridge
import xyz.block.trailblaze.cli.TrailblazeCli
import xyz.block.trailblaze.desktop.TrailblazeDesktopAppConfig
import xyz.block.trailblaze.devices.TrailDeviceSelector
import xyz.block.trailblaze.devices.TrailblazeDevicePort
import xyz.block.trailblaze.devices.TrailblazePortRangeConflictException
import xyz.block.trailblaze.host.yaml.DesktopYamlRunner
import xyz.block.trailblaze.llm.RunYamlRequest
import xyz.block.trailblaze.llm.TrailblazeReferrer
import xyz.block.trailblaze.logs.model.SessionId
import xyz.block.trailblaze.report.trace.SessionTraceFile
import xyz.block.trailblaze.logs.model.SessionStatus
import xyz.block.trailblaze.logs.server.TrailblazeMcpServer
import xyz.block.trailblaze.logs.server.endpoints.CliRunRequest
import xyz.block.trailblaze.logs.server.endpoints.CliRunResponse
import xyz.block.trailblaze.model.DesktopAppRunYamlParams
import xyz.block.trailblaze.model.DeviceConnectionStatus
import xyz.block.trailblaze.model.TrailExecutionResult
import xyz.block.trailblaze.model.TrailblazeConfig
import xyz.block.trailblaze.model.findById
import xyz.block.trailblaze.tracing.TraceLevel
import xyz.block.trailblaze.tracing.TrailblazeTracer
import xyz.block.trailblaze.exception.TrailblazeException
import xyz.block.trailblaze.util.Console
import xyz.block.trailblaze.yaml.TrailblazeYaml
import xyz.block.trailblaze.yaml.createTrailblazeYaml
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference

/**
 * Central Interface for The Trailblaze Desktop App
 */
abstract class TrailblazeDesktopApp(
  protected val desktopAppConfig: TrailblazeDesktopAppConfig,
) {

  abstract val desktopYamlRunner: DesktopYamlRunner

  abstract val trailblazeMcpServer: TrailblazeMcpServer

  abstract val deviceManager: TrailblazeDeviceManager

  /**
   * Runs the daemon HTTP server in this process, blocking until it stops — or returns at once
   * when [daemonAlreadyRunning] and that daemon still answers.
   *
   * @param daemonAlreadyRunning true when a daemon for this port was already running when the
   *   caller checked. When false, this process must win the port bind or exit.
   */
  abstract fun startTrailblazeDesktopApp(daemonAlreadyRunning: Boolean = false)

  /**
   * Creates the CLI report generator used by `trailblaze run`.
   *
   * The base implementation uses [CliReportGenerator] backed by `trailblaze-report`.
   * Subclasses can override this to return a customized report generator.
   */
  open fun createCliReportGenerator(): CliReportGenerator = CliReportGenerator()

  /** Shortcut to the port manager owned by the settings repo. */
  val portManager: TrailblazePortManager
    get() = desktopAppConfig.trailblazeSettingsRepo.portManager

  /**
   * Applies CLI port overrides as **transient, in-memory** values.
   *
   * The overrides are NOT written to the settings file, so multiple
   * concurrent instances (each started with different `-p` flags or
   * `TRAILBLAZE_PORT` env vars) won't race on the shared config.
   */
  fun applyPortOverrides(httpPort: Int, httpsPort: Int) {
    portManager.setRuntimeOverrides(httpPort, httpsPort)
    // Update the callback-endpoint URL subprocess MCP tools hit. Must mirror port-override changes
    // or subprocesses spawned after an override would see the pre-override URL.
    xyz.block.trailblaze.scripting.callback.JsScriptingCallbackBaseUrl.set(portManager.serverUrl)
  }

  /**
   * Ensures the MCP server is running.
   *
   * This is called automatically when operations that need the server are performed
   * (e.g., OAuth callbacks, log collection). If the server is already running
   * (either from this app instance or a daemon), this is a no-op.
   *
   * @return `true` if this call started a new server (this process owns the daemon),
   *   `false` if a daemon was already running (another process owns it).
   */
  open fun ensureServerRunning(): Boolean {
    val serverPort = portManager.httpPort
    val serverHttpsPort = portManager.httpsPort
    // Before the probe, not after: a device's `adb forward` on the configured port answers /ping,
    // and this would report "already running" for a port no daemon can ever bind.
    TrailblazeDevicePort.requireDaemonPortsOutsideDeviceAllocationRange(serverPort, serverHttpsPort)
    val daemon = DaemonClient(port = serverPort)
    if (daemon.isRunningBlocking()) {
      return false // Server already running — we don't own it
    }

    Console.log("Starting Trailblaze server...")
    installRunHandler()
    // Pin the ports this process is about to bind, so live device routing (`adb reverse`, the
    // on-device log endpoint) can never follow a settings patch to a port nothing listens on.
    portManager.pinBoundPorts(httpPort = serverPort, httpsPort = serverHttpsPort)
    try {
      runBlocking {
        trailblazeMcpServer.startStreamableHttpMcpServer(
          port = serverPort,
          httpsPort = serverHttpsPort,
          wait = false,
          additionalRouteRegistration = {
            xyz.block.trailblaze.health.DeviceHealthEndpoint.register(routing = this)
          },
        )
      }
    } catch (e: Exception) {
      // A port inside the device-allocation range is a configuration error, not a lost bind race.
      // Probing for a rival would let a device's `adb forward` answer and turn this into a bogus
      // "attaching to it".
      if (e is TrailblazePortRangeConflictException) throw e
      // Lost the bind race with another process between the isRunning check and the bind.
      // If a rival daemon answers, this is the documented "another process owns it" outcome.
      if (daemon.waitForDaemon(maxWaitMs = RIVAL_DAEMON_WAIT_MS)) {
        Console.log("Daemon already running on port $serverPort — attaching to it.")
        return false
      }
      throw e
    }
    // Advertise the live daemon URL to subprocess MCP plumbing so session spawns can
    // populate `_meta.trailblaze.baseUrl`. Set AFTER the server binds so the URL is
    // actually reachable when a consumer reads the holder.
    xyz.block.trailblaze.scripting.callback.JsScriptingCallbackBaseUrl.set(portManager.serverUrl)

    // Wait for server to be ready
    var attempts = 0
    while (!daemon.isRunningBlocking() && attempts < 30) {
      Thread.sleep(200)
      attempts++
    }

    if (daemon.isRunningBlocking()) {
      Console.log("Server started on port $serverPort")
      return true
    } else {
      Console.error("Warning: Server may not have started properly")
      return false
    }
  }

  /**
   * Installs the `/cli/run` handler on the MCP server so that CLI processes
   * can delegate trail execution to a running daemon.
   *
   * Called automatically by [ensureServerRunning] and [startTrailblazeDesktopApp].
   */
  fun installRunHandler() {
    trailblazeMcpServer.onRunRequest = { request, onProgress -> handleCliRunRequest(request, onProgress) }
    // CLI-via-daemon IPC fast path. Runs whitelisted subcommands
    // in-process on the daemon thread, eliminating the CLI's JVM cold start.
    // Offloaded to Dispatchers.IO because `executeForDaemon` runs picocli which
    // blocks on `runBlocking` inside the cli*WithDevice helpers — we must not park a Ktor
    // HTTP server thread on that.
    // Forwarded commands read this daemon's config and live target set. The captured
    // `configProvider` is a factory: left to it, every forwarded `config show` built a new config
    // and re-ran app-target discovery, which is most of what made that command slow.
    trailblazeMcpServer.onCliExecRequest = { request ->
      withContext(Dispatchers.IO) {
        TrailblazeCli.executeForDaemon(
          request,
          providers = TrailblazeCli.daemonProviders(
            config = desktopAppConfig,
            appTargets = { deviceManager.availableAppTargets },
          ),
          traceFileFor = { sessionId ->
            File(deviceManager.logsRepo.getSessionDir(SessionId(sessionId)), SessionTraceFile.FILE_NAME)
          },
          servingPort = portManager.httpPort,
        )
      }
    }
    // Forwarded `config` subcommands need to mutate the daemon's in-memory
    // settings — not the on-disk file directly — so the daemon's auto-save
    // doesn't clobber the change with its (now-stale) cached copy.
    DaemonSettingsBridge.settingsRepo = desktopAppConfig.trailblazeSettingsRepo
  }

  /**
   * Handles a CLI run request by resolving device/LLM, executing the trail,
   * and returning the result synchronously.
   */
  private suspend fun handleCliRunRequest(request: CliRunRequest, onProgress: (String) -> Unit): CliRunResponse =
    if (request.handlesUnsafeDeviceVerdict) {
      preserveCliRunFinalizationFailure { reportFailure -> runCliTrail(request, onProgress, reportFailure) }
    } else {
      runCliTrail(request, onProgress)
    }

  private suspend fun runCliTrail(
    request: CliRunRequest,
    onProgress: (String) -> Unit,
    reportFinalizationFailure: ((CliRunResponse) -> Unit)? = null,
  ): CliRunResponse = withContext(Dispatchers.IO) {
    // Determine YAML content
    val yamlContent = request.yamlContent
      ?: request.runYamlRequest?.yaml
      ?: return@withContext cliRunNoYamlResponse()

    // ONE read of the device manager's LIVE target set for the whole setup: a workspace switch
    // replaces it, and every target this run resolves must come from the same set.
    val appTargets = deviceManager.availableAppTargets

    // Resolve templates up front so device selection and execution read the same trail content.
    // Unconditional: bare submissions (no trailFilePath) resolve against the daemon's environment;
    // CLI-delegated ones arrive pre-resolved so this is a no-op — see [resolveSubmittedTrailYaml].
    val resolvedYaml = resolveSubmittedTrailYaml(yamlContent, request.trailFilePath)
    // Preserve the immutable source permalink across both CLI/daemon request shapes. Older
    // callers may put it on the fully-resolved request, while raw CLI requests carry it beside
    // the trail path.
    val trailSourceUrl = request.trailSourceUrl ?: request.runYamlRequest?.trailSourceUrl

    // Resolve driver type from request or trail config
    val trailConfig = try {
      TrailblazeYaml().extractTrailConfig(resolvedYaml)
    } catch (_: Exception) {
      null
    }
    val driverString = request.driverType ?: request.runYamlRequest?.driverType?.name ?: trailConfig?.driver
    // Fail loud on an unrecognized driver name — same contract as the CLI's --driver
    // validation (shared seam: CliRunDriverResolver). Silently falling back to the default
    // driver here let a typo'd driver in a CI script keep its step green while replaying
    // on a different driver entirely.
    val trailDriverType = when (val resolution = CliRunDriverResolver.resolve(driverString)) {
      is CliRunDriverResolution.Resolved -> resolution.driverType
      is CliRunDriverResolution.Unrecognized ->
        return@withContext cliRunMisuseResponse(resolution.message)
    }

    // Resolve device
    // Fully-resolved mode hands this request object straight to the runner, so the resolved
    // YAML must be copied in — otherwise execution would read the original unresolved text
    // while config parsing above read the resolved one. Fully-resolved submissions are bare
    // submissions too (DaemonClient's RunYamlRequest overload — the CLI's file-run delegate
    // uses raw yamlContent mode instead and pre-resolves); for a caller that did pre-resolve,
    // the copy is byte-identical.
    val resolvedRunRequest = request.runYamlRequest?.copy(
      yaml = resolvedYaml,
      trailSourceUrl = trailSourceUrl,
    )
    val targetDevice = if (resolvedRunRequest != null) {
      // Fully resolved mode — find the device matching the request's device ID
      val devices = deviceManager.loadDevicesSuspend(applyDriverFilter = false)
      devices.find { it.trailblazeDeviceId == resolvedRunRequest.trailblazeDeviceId }
        ?: devices.firstOrNull()
        ?: return@withContext CliRunResponse(success = false, error = "No devices connected")
    } else {
      // Version-aware read of the trail's declared platforms (v1 `platform:`/`driver:` AND
      // unified classifier slots) — so a unified web trail routes to the browser here the same
      // way the CLI routes it, instead of landing on whatever device happens to be listed first.
      val trailPlatforms = TrailDeviceSelector.supportedPlatformsForTrail(createTrailblazeYaml(), resolvedYaml)
      val devices = deviceManager.loadDevicesSuspend(applyDriverFilter = false)
      val requestedDeviceId = request.deviceId?.takeIf { it.isNotBlank() }
      when (
        val resolution = CliRunDeviceResolver.resolve(devices, requestedDeviceId, trailDriverType, trailPlatforms)
      ) {
        is CliRunDeviceResolution.Selected -> {
          // Trace the pick like the CLI's [device-select] lines — this default path is hit by
          // callers that did NOT pre-resolve a device (deferred CLI runs, MCP/HTTP clients), so
          // the daemon log is the only place "which device ran this and why" is answerable.
          Console.log(
            "[device-select] /cli/run: deviceId=${requestedDeviceId ?: "<none>"} " +
              "driver=${trailDriverType ?: "<none>"} trailPlatforms=$trailPlatforms → " +
              resolution.device.platform.toFullyQualifiedDeviceId(resolution.device.instanceId),
          )
          resolution.device
        }
        is CliRunDeviceResolution.MultipleDevices -> {
          val specs = resolution.candidates.map { it.platform.toFullyQualifiedDeviceId(it.instanceId) }
          Console.log("[device-select] /cli/run: ambiguous among $specs; requiring an explicit device")
          return@withContext cliRunMultipleDevicesResponse(specs)
        }
        is CliRunDeviceResolution.NoMatch -> {
          Console.log("[device-select] /cli/run: no device (${resolution.reason})")
          return@withContext CliRunResponse(success = false, error = resolution.reason)
        }
      }
    }

    // Resolve LLM model
    val llmModel = resolvedRunRequest?.trailblazeLlmModel ?: run {
      if (request.llmProvider != null || request.llmModel != null) {
        desktopAppConfig.resolveLlmModel(request.llmProvider, request.llmModel)
      } else {
        try {
          desktopAppConfig.getCurrentLlmModel()
        } catch (e: Exception) {
          null
        }
      }
    } ?: return@withContext CliRunResponse(success = false, error = "No LLM configured")

    // Derive test name
    val testName = request.testName
      ?: resolvedRunRequest?.testName
      ?: request.trailFilePath?.let { File(it).parentFile?.name }
      ?: "daemon-run"

    // Three-way: caller can force replay (`true`), force AI (`false`), or send `null`
    // to defer to daemon-side auto-detect via `hasRecordedSteps`. CLI's
    // `--no-use-recorded-steps` sends `false` and MUST be honored here — an earlier
    // version used `||` and silently re-resolved false back to true via auto-detect.
    val effectiveUseRecordedSteps = request.useRecordedSteps
      ?: TrailblazeYaml().hasRecordedSteps(resolvedYaml)

    // request.selfHeal is the client's --self-heal flag or TRAILBLAZE_SELF_HEAL_ENABLED (this
    // daemon never sees the client's env); only when both are unset does the persisted
    // `trailblaze config self-heal` decide.
    val effectiveSelfHeal = xyz.block.trailblaze.cli.resolveSelfHeal(request.selfHeal)

    // Pin a SessionId per delegated trail run so the post-completion status check
    // can target THIS run's session. See SessionId.pinnedFor for the parallel-safety
    // rationale (a reproduction surfaced cross-attribution without it).
    val pinnedSessionId = runSessionId(request.sessionId, testName, deviceManager.logsRepo.logsDir)

    val runYamlRequest = resolvedRunRequest ?: RunYamlRequest(
      testName = testName,
      yaml = resolvedYaml,
      trailFilePath = request.trailFilePath,
      trailSourceUrl = trailSourceUrl,
      targetAppName = trailConfig?.target,
      useRecordedSteps = effectiveUseRecordedSteps,
      trailblazeDeviceId = targetDevice.trailblazeDeviceId,
      trailblazeLlmModel = llmModel,
      driverType = trailDriverType,
      config = TrailblazeConfig(
        browserHeadless = !request.showBrowser,
        selfHeal = effectiveSelfHeal,
        overrideSessionId = pinnedSessionId,
        // Honor an explicit CLI --capture-network / --no-capture-network override
        // (true/false). When the request leaves it unset (null), fall back to the
        // daemon's saved app config (the desktop "Capture Network Traffic" toggle),
        // so a CLI invocation behaves the same as a desktop-app run started by the
        // same user. Using ?: (not ||) keeps an explicit --no-capture-network from
        // being overridden by an app config that defaults capture on.
        captureNetworkTraffic = request.captureNetworkTraffic
          ?: deviceManager.settingsRepo.serverStateFlow.value.appConfig.captureNetworkTraffic,
        // Honor the desktop app's "agent execution location" toggle (Settings →
        // preferHostAgent) so a delegated CLI run replays the same way the desktop
        // app and CI do. Without this the model default (true = host-driven via RPC)
        // always won, ignoring a user who chose on-device execution.
        preferHostAgent = deviceManager.settingsRepo.serverStateFlow.value.appConfig.preferHostAgent,
        trailheadReuse = request.trailheadReuse,
      ),
      // Use "cli" referrer (not "cli-daemon") so DesktopYamlRunner's shared-scope set
      // matches and parallel CLI delegations don't cancel each other.
      referrer = TrailblazeReferrer(id = "cli", display = "CLI"),
      maxLlmCalls = request.maxLlmCalls,
      initialMemorySeeds = request.initialMemorySeeds,
      initialMemorySensitiveSeeds = request.initialMemorySensitiveSeeds,
      initialArgs = request.initialArgs,
      deviceClassifierOverride = request.deviceClassifierOverride,
      // Per-run multi-device selection from `run --configuration` / `run --bind`. Carried on the
      // request instead of read from the daemon's environment so two multi-device runs can bind
      // different device sets on one daemon.
      deviceConfiguration = request.deviceConfiguration,
      deviceBindings = request.deviceBindings,
    )

    // Execute and wait for completion
    val completionLatch = CountDownLatch(1)
    var success = false
    var errorMessage: String? = null
    // A passed trail whose session could not be finalized: kept apart from errorMessage because
    // the on-disk end overrides a connect/teardown error, and must not override this.
    var finalizationError: String? = null
    // An AtomicReference, not a captured `var`: the session poll below reads this from the
    // handler's coroutine while the runner writes it from its own thread, and the read is no
    // longer fenced by `completionLatch.await()`. `onConnectionStatus` can release that latch
    // before `onComplete` fires, so a plain field write could stay invisible to the poll for
    // its whole window — the hang this guard exists to end.
    val completionResult = AtomicReference<TrailExecutionResult?>(null)

    val logsRepo = deviceManager.logsRepo
    fun unsafeDeviceResponse(error: String?) = CliRunResponse(
      success = false,
      sessionId = pinnedSessionId.value.takeUnless { request.noLogging },
      error = error,
      errorKind = CliRunResponse.ERROR_KIND_INFRA,
      logsDir = logsRepo.logsDir.absolutePath,
      deviceUnsafeToReuse = true,
    )
    fun missingRunnerResult() =
      unsafeDeviceResponse(errorMessage ?: "Trail runner exited without reporting a result")

    // Warnings raised while assembling this run fire before any session exists, so they can't be
    // logged to the session directly here. Collected and handed to the runner, which lands them in
    // the session log once the session is created — see
    // [DesktopAppRunYamlParams.sessionStartAdvisories].
    val sessionStartAdvisories = mutableListOf<String>()
    // Set by the resolver when `config.target` named no loaded target, so turbo can decline rather
    // than attach to the fallback's app — see [DesktopAppRunYamlParams.unresolvedDeclaredTarget].
    var unresolvedDeclaredTarget: String? = null

    // Resolved BEFORE the params are built, not inline in the argument list: read inline, this
    // would depend on `targetTestApp` being written above `unresolvedDeclaredTarget` in the
    // argument list, and reordering two named arguments would silently pass null here — which is
    // exactly the bug this flag exists to prevent, with no test to catch the reorder.
    //
    // `config.target` first; else fall back to the workspace-resolved target (rungs 2-3) anchored
    // at the RUN CALLER's cwd, not this daemon's launch dir — so a daemon-dispatched run targets
    // the same app that `config get target` reports from that cwd. Forwarded via
    // CliRunRequest.callerWorkspaceDir; null (older CLI / non-CLI submission) keeps the
    // daemon-anchored behavior. Precedence + caller-cwd threading are unit-tested via
    // resolveRunTargetApp (CliRunTargetResolutionTest).
    val resolvedTargetTestApp = resolveRunTargetApp(
      configTarget = trailConfig?.target,
      callerWorkspaceDir = request.callerWorkspaceDir,
      // The device manager's LIVE set (read once above), not `desktopAppConfig.availableAppTargets`
      // (the frozen startup seed) — a workspace switch reloads the former, so reading the seed here
      // would reject a target the picker is already offering.
      findTargetById = { appTargets.findById(it) },
      resolveForCallerCwd = { deviceManager.getCurrentSelectedTargetAppForCallerCwd(it) },
      onDeclaredTargetUnresolved = { declared, fallback ->
        val message = unresolvedDeclaredTargetWarning(declared, fallback)
        Console.error(message)
        onProgress(message)
        sessionStartAdvisories += message
        unresolvedDeclaredTarget = declared
      },
    )

    // The caller's own trailmaps win over every other copy: refuse rather than run this target from
    // the bundled copy or another checkout's.
    cliRunShadowedTrailmapsResponse(request.callerWorkspaceDir, resolvedTargetTestApp, request.callerConfigDir)?.let {
      Console.error(it.error.orEmpty())
      return@withContext it
    }

    val params = DesktopAppRunYamlParams(
      forceStopTargetApp = request.forceStopTargetApp,
      runYamlRequest = runYamlRequest,
      targetTestApp = resolvedTargetTestApp,
      unresolvedDeclaredTarget = unresolvedDeclaredTarget,
      // A multi-device configuration's per-device `target:` override resolves against the same
      // LIVE registry as the session target above. Unlike `config.target`, an unresolved id here
      // is a hard error rather than a fallback — see [DesktopAppRunYamlParams.findTargetById] — and
      // so is one the caller's workspace has its own copy of.
      findTargetById = { id ->
        appTargets.findById(id)?.also { target ->
          shadowedTrailmapsRefusal(request.callerWorkspaceDir, target, request.callerConfigDir)?.let {
            throw TrailblazeException(it)
          }
        }
      },
      sessionStartAdvisories = sessionStartAdvisories,
      noLogging = request.noLogging,
      captureVideo = request.captureVideo,
      turbo = request.turbo,
      captureLogcat = request.captureLogcat,
      captureIosLogs = request.captureIosLogs,
      captureMemory = request.captureMemory,
      snapshotBaselineRef = request.snapshotBaseline,
      snapshotBaselineThresholdPercent = request.snapshotBaselineThresholdPercent,
      onProgressMessage = { message ->
        Console.info(message)
        onProgress(message)
      },
      onConnectionStatus = { status ->
        if (status is DeviceConnectionStatus.DeviceConnectionError.ConnectionFailure) {
          errorMessage = status.errorMessage
          completionLatch.countDown()
        }
      },
      additionalInstrumentationArgs = { runCanReachLlm ->
        desktopAppConfig.additionalInstrumentationArgs(runCanReachLlm, llmModel.trailblazeLlmProvider)
      },
      onComplete = { result ->
        completionResult.set(result)
        when (result) {
          is TrailExecutionResult.Success -> success = true
          is TrailExecutionResult.Failed -> {
            errorMessage = result.errorMessage
            if (result.sessionFinalizationFailed) {
              finalizationError = result.errorMessage ?: "Session finalization failed"
              if (result.infrastructure) {
                reportFinalizationFailure?.invoke(unsafeDeviceResponse(finalizationError))
              }
            }
          }
          is TrailExecutionResult.Cancelled -> errorMessage = "Cancelled"
        }
        completionLatch.countDown()
      },
    )

    // Record this run at the level its caller asked for, then hand the daemon its own level back.
    // Null (an older CLI, or an MCP/HTTP submission) leaves the daemon's level untouched.
    val traceLevel = TraceLevel.parse(request.traceLevel)
    if (reportFinalizationFailure != null) {
      awaitCliTrailExecution(traceLevel) { onExecutionFinished ->
        desktopYamlRunner.runYaml(params, reportsUnverifiedCleanup = true, onExecutionFinished = {
          if (completionResult.get() == null) reportFinalizationFailure(missingRunnerResult())
          onExecutionFinished()
        })
      }
      val result = completionResult.get() ?: return@withContext missingRunnerResult()
      if (result is TrailExecutionResult.Failed && result.sessionFinalizationFailed && result.infrastructure) {
        return@withContext unsafeDeviceResponse(finalizationError)
      }
    } else {
      blockUntilTrailEndsOrCancelIt { onTrailStarted ->
        TrailblazeTracer.withLevel(traceLevel) {
          onTrailStarted(desktopYamlRunner.runYaml(params))
          completionLatch.await()
        }
      }
    }

    // A run the runner rejected as invalid before attempting it (e.g. an unrecognized
    // unified-trail driver pin, which is only concrete against the connected device and so is
    // validated runner-side — see [DesktopYamlRunner.trailPinnedDriverResolution]). Return the
    // misuse rejection immediately so the delegated CLI exits MISUSE: no session was created,
    // so the session-log poll below would stall its full window on a session that never existed.
    completionResult.get()?.let { cliRunRunnerRejectionResponse(it) }?.let { return@withContext it }

    // When --no-logging is active, no session files are written so there is nothing to poll.
    // Return the success/failure result from the latch directly.
    if (request.noLogging) {
      return@withContext CliRunResponse(
        success = success && errorMessage == null,
        error = errorMessage,
      )
    }

    // Wait for THIS run's session logs to appear and reach a terminal state.
    // For on-device instrumentation, the RPC returns before the trail finishes executing
    // on-device, so we poll until the pinned session reaches Ended status. Looking at
    // sibling sessions in the repo would block forever when one of them hits
    // MaxCallsLimit / Timeout while ours has already cleanly Ended.
    // Read disk-truth (getSessionInfoDirect), not the cached flow: this run's pinned session
    // has no active per-session watcher, so the cache never sees the on-disk Ended log.
    // The first read happens immediately: a host-driven run has already written Ended by the time
    // the latch releases, and a session still being created is covered by the guard's grace window.
    val maxWaitMs = 600_000L
    val pollIntervalMs = 500L
    val waitStart = System.currentTimeMillis()
    var sessionSeen = false
    val sessionWaitGuard = PinnedSessionWaitGuard()
    var abandonedWithoutSession = false
    while (System.currentTimeMillis() - waitStart < maxWaitMs) {
      val sessionInfo = logsRepo.getSessionInfoDirect(pinnedSessionId)
      if (sessionInfo != null) {
        sessionSeen = true
        if (sessionInfo.latestStatus is SessionStatus.Ended) break
      }
      val runnerResult = completionResult.get()
      // A failed run that never opened a session has nothing to poll for, and waiting out the
      // full window turns an error the runner already reported into ten minutes of silence.
      // See [PinnedSessionWaitGuard] for why `misuse` alone doesn't cover this.
      if (
        sessionWaitGuard.shouldAbandon(
          runnerResult = runnerResult,
          sessionSeen = sessionSeen,
          nowMs = System.currentTimeMillis(),
        )
      ) {
        val outcome = when (runnerResult) {
          is TrailExecutionResult.Cancelled -> "was cancelled"
          is TrailExecutionResult.Failed -> "failed: ${runnerResult.errorMessage ?: "no message"}"
          else -> "is over"
        }
        Console.log(
          "[cli-run] $pinnedSessionId never opened a session and the run already $outcome; " +
            "returning that instead of waiting out the ${maxWaitMs / 1000}s session poll",
        )
        abandonedWithoutSession = true
        break
      }
      delay(pollIntervalMs)
    }
    // Let trailing files (screenshots, etc.) land after Ended — until the session dir goes quiet,
    // capped at the three seconds this used to sleep unconditionally. Skipped when the wait was
    // abandoned: that path is defined by no session ever existing, so there are no trailing files.
    if (!abandonedWithoutSession) awaitSessionDirQuiet(File(logsRepo.logsDir, pinnedSessionId.value))

    // Reconcile against the pinned session's on-disk status (source of truth for pass/fail).
    // Inspect ONLY the pinned session — sibling sessions belong to parallel trail runs and have
    // no bearing on this one's success. A session that ended Succeeded must not be demoted by a
    // post-run connect/teardown ConnectionFailure (the on-device-agent dead-server case).
    val pinnedSessionInfo = logsRepo.getSessionInfoDirect(pinnedSessionId)
    val reconciled = reconcileRunOutcome(
      latchSuccess = success,
      latchError = errorMessage,
      diskStatus = pinnedSessionInfo?.latestStatus,
      sessionDescription = pinnedSessionId.toString(),
      finalizationError = finalizationError,
    )
    success = reconciled.success
    errorMessage = reconciled.error

    // Recording generation for on-device runs is handled by the CLI after
    // receiving the response, to avoid blocking the HTTP server thread.
    // The CLI calls generateRecordingForSession() which polls for trailing
    // log files (TrailblazeToolLog) that arrive after session Ended status.

    // Extract device classifiers from the pinned session for recording filename
    val classifiers = pinnedSessionInfo?.trailblazeDeviceInfo?.classifiers?.map { it.classifier }
      ?: emptyList()

    CliRunResponse(
      success = success,
      sessionId = pinnedSessionId.value,
      error = errorMessage,
      deviceClassifiers = classifiers,
      selectedDeviceConfiguration = pinnedSessionInfo?.selectedDeviceConfiguration,
      // Where this session actually landed. The CLI generates and saves the recording from it,
      // rather than re-resolving a logs dir that may not be the one this daemon pinned at boot.
      logsDir = logsRepo.logsDir.absolutePath,
    )
  }

}

/**
 * The caller's [requested] session id, so it can watch the run, unless a session already has it:
 * a retried request must not append to the run before it.
 */
internal fun runSessionId(requested: String?, testName: String, logsDir: File): SessionId =
  requested?.takeIf { it.isNotBlank() }?.let { SessionId.sanitized(it) }
    ?.takeIf { !File(logsDir, it.value).exists() }
    ?: SessionId.pinnedFor(testName)
