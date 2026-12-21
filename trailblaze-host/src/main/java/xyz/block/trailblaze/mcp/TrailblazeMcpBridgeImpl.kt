package xyz.block.trailblaze.mcp

import xyz.block.trailblaze.host.android.EmulatorFold
import kotlinx.coroutines.CancellationException
import xyz.block.trailblaze.history.ToolCallHistory
import xyz.block.trailblaze.history.recordExecution
import xyz.block.trailblaze.host.devices.DeviceLocaleConfigurator
import xyz.block.trailblaze.host.util.BufferedImageUtils
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import xyz.block.trailblaze.AgentMemory
import xyz.block.trailblaze.host.lease.LeasedCall
import xyz.block.trailblaze.yaml.TrailArgBinder
import xyz.block.trailblaze.host.mergeDeviceMemory
import xyz.block.trailblaze.toolcalls.yamlWithSecretsMasked
import xyz.block.trailblaze.toolcalls.SensitiveValuesTrailblazeTool
import xyz.block.trailblaze.api.EffectiveScreenshotScalingConfig
import xyz.block.trailblaze.api.ScreenState
import xyz.block.trailblaze.api.ScreenshotScalingConfig
import xyz.block.trailblaze.device.AndroidDeviceCommandExecutor
import xyz.block.trailblaze.devices.AndroidAccessibilityServiceDrivers
import xyz.block.trailblaze.devices.TrailblazeConnectedDeviceSummary
import xyz.block.trailblaze.devices.TrailblazeDeviceId
import xyz.block.trailblaze.devices.TrailblazeDeviceInfo
import xyz.block.trailblaze.devices.TrailblazeDevicePlatform
import xyz.block.trailblaze.devices.TrailblazeDriverType
import xyz.block.trailblaze.exception.TrailblazeException
import xyz.block.trailblaze.host.ios.IosDriverTrailblazeAgent
import xyz.block.trailblaze.host.ios.IosDeviceManager
import xyz.block.trailblaze.host.ios.MobileDeviceUtils
import xyz.block.trailblaze.host.devices.IosNativeConnectedDevice
import xyz.block.trailblaze.host.devices.HostIosDriverFactory
import xyz.block.trailblaze.host.devices.MaestroConnectedDevice
import xyz.block.trailblaze.host.devices.TrailblazeConnectedDevice
import xyz.block.trailblaze.host.devices.TrailblazeDeviceService
import xyz.block.trailblaze.host.devices.TrailblazeHostDeviceClassifier
import xyz.block.trailblaze.host.screenstate.HostMaestroDriverScreenState
import xyz.block.trailblaze.http.DynamicLlmClient
import xyz.block.trailblaze.llm.RunYamlRequest
import xyz.block.trailblaze.llm.RunYamlResponse
import xyz.block.trailblaze.llm.TrailblazeLlmModel
import xyz.block.trailblaze.llm.TrailblazeReferrer
import xyz.block.trailblaze.logs.client.LogEmitter
import xyz.block.trailblaze.logs.client.NoOpLogEmitter
import xyz.block.trailblaze.logs.client.ScreenStateLogger
import xyz.block.trailblaze.logs.client.TrailblazeLog
import xyz.block.trailblaze.logs.client.TrailblazeLogger
import xyz.block.trailblaze.logs.client.TrailblazeSession
import xyz.block.trailblaze.logs.model.MCP_TEST_CLASS_NAME
import xyz.block.trailblaze.logs.model.SessionId
import xyz.block.trailblaze.logs.model.SessionStatus
import xyz.block.trailblaze.logs.model.TraceId
import xyz.block.trailblaze.model.DeviceConnectionStatus
import xyz.block.trailblaze.model.ResolvedTarget
import xyz.block.trailblaze.model.TrailExecutionResult
import xyz.block.trailblaze.model.TrailblazeConfig
import xyz.block.trailblaze.model.findById
import xyz.block.trailblaze.toolcalls.DelegatingTrailblazeTool
import xyz.block.trailblaze.toolcalls.DispatchCancellation
import xyz.block.trailblaze.toolcalls.ExecutableTrailblazeTool
import xyz.block.trailblaze.toolcalls.HostLocalExecutableTrailblazeTool
import xyz.block.trailblaze.toolcalls.CallerArguments
import xyz.block.trailblaze.toolcalls.TrailblazeToolExecutionContext
import xyz.block.trailblaze.toolcalls.requiresHostInstance
import xyz.block.trailblaze.toolcalls.toLogPayload
import xyz.block.trailblaze.transport.AndroidWireTransport
import xyz.block.trailblaze.mcp.android.ondevice.rpc.DrainSessionRequest
import xyz.block.trailblaze.mcp.android.ondevice.rpc.GetScreenStateRequest
import xyz.block.trailblaze.mcp.android.ondevice.rpc.GetScreenStateResponse
import xyz.block.trailblaze.mcp.android.ondevice.rpc.OnDeviceRpcClient
import xyz.block.trailblaze.mcp.android.ondevice.rpc.RpcRequest
import xyz.block.trailblaze.mcp.android.ondevice.rpc.RpcResult
import xyz.block.trailblaze.mcp.utils.RpcScreenStateAdapter
import xyz.block.trailblaze.model.TrailblazeHostAppTarget
import xyz.block.trailblaze.model.TrailblazeOnDeviceInstrumentationTarget
import xyz.block.trailblaze.report.utils.LogsRepo
import xyz.block.trailblaze.toolcalls.TrailblazeTool
import xyz.block.trailblaze.host.lease.RemoteDeviceCall
import xyz.block.trailblaze.toolcalls.TrailblazeToolResult
import xyz.block.trailblaze.ui.TrailblazeDeviceManager
import xyz.block.trailblaze.ui.TrailblazeDeviceManager.DeviceSessionResolution
import xyz.block.trailblaze.util.AccessibilityServiceSetupUtils
import xyz.block.trailblaze.compose.driver.rpc.ExecuteToolsRequest as ComposeExecuteToolsRequest
import xyz.block.trailblaze.compose.driver.rpc.ExecuteToolsResponse as ComposeExecuteToolsResponse
import xyz.block.trailblaze.compose.driver.rpc.GetScreenStateResponse as ComposeGetScreenStateResponse
import xyz.block.trailblaze.devices.TrailblazeDevicePort
import xyz.block.trailblaze.devices.TrailblazeDevicePort.getTrailblazeOnDeviceSpecificPort
import xyz.block.trailblaze.host.OnDeviceRpcClientPool
import xyz.block.trailblaze.host.networkcapture.AndroidNetworkCaptureRegistry
import xyz.block.trailblaze.host.networkcapture.androidCaptureRequiresTraffic
import xyz.block.trailblaze.host.networkcapture.androidCaptureTargetAppIds
import xyz.block.trailblaze.host.networkcapture.androidCaptureTargetId
import xyz.block.trailblaze.host.networkcapture.CompositeAndroidNetworkCaptureActivator
import xyz.block.trailblaze.host.recording.DeviceConnectionService
import xyz.block.trailblaze.host.rules.BasePlaywrightNativeTest
import xyz.block.trailblaze.logs.client.TrailblazeJsonInstance
import xyz.block.trailblaze.mcp.utils.HttpRequestUtils
import xyz.block.trailblaze.playwright.PlaywrightBrowserManager
import xyz.block.trailblaze.playwright.PlaywrightTrailblazeAgent
import xyz.block.trailblaze.playwright.network.WebNetworkCapture
import xyz.block.trailblaze.toolcalls.TrailblazeToolRepo
import xyz.block.trailblaze.toolcalls.TrailblazeToolSet
import xyz.block.trailblaze.utils.NoOpElementComparator
import xyz.block.trailblaze.cli.DeviceClassifierResolver
import xyz.block.trailblaze.util.AndroidHostAdbUtils
import xyz.block.trailblaze.util.Console
import xyz.block.trailblaze.util.HostAndroidDeviceConnectUtils
import xyz.block.trailblaze.yaml.createTrailblazeYaml
import xyz.block.trailblaze.yaml.fromTrailblazeTool
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.reflect.KClass
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private const val DEFAULT_DEVICE_WIDTH = 1080
private const val DEFAULT_DEVICE_HEIGHT = 2400

class TrailblazeMcpBridgeImpl(
  private val trailblazeDeviceManager: TrailblazeDeviceManager,
  /**
   * Optional custom executor for TrailblazeTools.
   * If not provided, tools will be converted to YAML and executed via runYaml().
   */
  private val trailblazeToolExecutor: (suspend (TrailblazeTool, TrailblazeDeviceId) -> String)? = null,
  /**
   * Optional LogsRepo for MCP-specific blocking execution.
   * Required for runYamlBlocking() to wait for completion.
   */
  private val logsRepo: LogsRepo? = null,
  /**
   * Builds a [DynamicLlmClient] for the given model. Used when the bridge eagerly
   * constructs a Playwright-native test instance during async WEB browser init so that
   * the cached test runs through the host app's own dynamic-client factory rather than
   * [BasePlaywrightNativeTest]'s default
   * ([xyz.block.trailblaze.host.rules.TrailblazeHostDynamicLlmClientProvider]), which
   * only knows about built-in providers (OpenAI, Anthropic, Google, Ollama, OpenRouter)
   * plus YAML-configured custom providers — not host-app-specific providers wired in by
   * downstream apps. Required so this trap can't recur silently for a future host app.
   *
   * Implementations must be synchronous: this is invoked from a plain `Thread` during
   * browser init, not a coroutine context.
   */
  private val dynamicLlmClientProvider: (TrailblazeLlmModel) -> DynamicLlmClient,
) : TrailblazeMcpBridge, HostLocalToolDispatchingBridge {

  /**
   * Tracks async Playwright browser initialization for WEB devices.
   *
   * [startTimeMs] — used to report elapsed time on repeated device(action=WEB) calls.
   * [progressMessage] — last status line from the installer (e.g. "67% chromium-...").
   *   Updated by the onBrowserInstallProgress callback during Chromium download.
   * [error] — set on failure so the client sees the reason instead of a generic message.
   *
   * Entry is removed from [webInitJobs] as soon as initialization completes (success or
   * failure) so that [getActivePlaywrightNativeTest] is the canonical "ready" signal.
   */
  private class WebInitState {
    val startTimeMs: Long = System.currentTimeMillis()
    @Volatile var progressMessage: String = "Checking Playwright drivers..."
  }

  /**
   * Where a one-shot tool dispatch has to run. Mirrors the fork the trail-run agents apply
   * (`HostOnDeviceRpcTrailblazeAgent.executeTool`, `BaseTrailblazeAgent.runTrailblazeTools`) so
   * `trailblaze tool <name>` and a trail step that invokes the same tool agree on where it lands.
   */
  internal enum class ToolDispatchRoute {
    /** Expand host-side into executable primitives, then route each child on its own. */
    HOST_EXPAND,

    /** Execute on the daemon JVM. */
    HOST_LOCAL,

    /** Serialize and ship to the device / browser / cloud driver. */
    DEVICE,
  }

  /**
   * Where a host-local tool's live screen reads come from. Verification tools
   * (`assertWaypoint` and friends) refuse to run without one, so which source is picked — and
   * that *a* source is picked at all on the on-device drivers — is the whole contract.
   */
  internal enum class HostLocalScreenStateSource {
    /** A connected host driver (Maestro / iOS-native / Playwright) serves the capture. */
    DIRECT_DRIVER,

    /** No host driver exists; read the tree over the on-device `GetScreenState` RPC. */
    ON_DEVICE_RPC,

    /** Nothing can capture — the context's provider stays null. */
    NONE,
  }

  /** Keeps a terminal runner failure armed until that device has actually been restarted. */
  internal class OnDeviceRunnerRecovery(
    private val onWedged: (TrailblazeDeviceId) -> Unit = {},
  ) {
    private val wedgedDeviceIds: MutableSet<TrailblazeDeviceId> = ConcurrentHashMap.newKeySet()

    fun arm(deviceId: TrailblazeDeviceId) {
      if (wedgedDeviceIds.add(deviceId)) {
        onWedged(deviceId)
      }
    }

    fun requiresRestart(deviceId: TrailblazeDeviceId): Boolean = deviceId in wedgedDeviceIds

    fun markRecovered(deviceId: TrailblazeDeviceId) {
      wedgedDeviceIds.remove(deviceId)
    }
  }

  private val webInitJobs = ConcurrentHashMap<String, WebInitState>()

  /** Persists failure messages after the init thread exits, so the MCP client sees them on the next poll. */
  private val webInitErrors = ConcurrentHashMap<String, String>()

  /**
   * Returns the effective device ID for the current execution context.
   *
   * Precedence: thread-local override (multi-session safe) → shared [selectedDeviceId] (STDIO fallback).
   */
  private fun getEffectiveDeviceId(): TrailblazeDeviceId? {
    return McpDeviceContext.currentDeviceId.get() ?: selectedDeviceId
  }

  private val _selectedDeviceIdFlow = MutableStateFlow<TrailblazeDeviceId?>(null)

  /**
   * Per-device cached screen states from the last tool execution.
   * Keyed by device instanceId. Allows multiple devices to have cached state simultaneously.
   */
  private val cachedScreenStates = ConcurrentHashMap<String, ScreenState>()

  /**
   * Per-device persistent connections for direct screen state capture.
   * Keyed by device instanceId. Each device maintains its own Maestro driver connection,
   * so switching devices doesn't destroy existing connections.
   */
  private val persistentDevices = ConcurrentHashMap<String, TrailblazeConnectedDevice>()

  private val onDeviceRunnerRecovery = OnDeviceRunnerRecovery { deviceId ->
    val key = deviceId.instanceId
    cachedScreenStates.remove(key)
    onDeviceAgentReady.remove(key)
    Console.info(
      "[MCP Bridge] Non-recoverable UiAutomation wedge armed for $key; " +
        "the on-device runner will be force-restarted before its next MCP action.",
    )
  }

  /**
   * One host-to-runner RPC client per Android device. The bridge lives in the daemon, so this
   * keeps its WebSocket open across separate CLI `snapshot`, `tool`, and `step` requests instead
   * of reconnecting once per command.
   */
  private val onDeviceRpcClients = OnDeviceRpcClientPool { deviceId ->
    OnDeviceRpcClient(
      trailblazeDeviceId = deviceId,
      sendProgressMessage = {
        Console.log("[MCP Bridge] [rpc ${deviceId.instanceId}] $it")
      },
      onNonRecoverableWedge = { onDeviceRunnerRecovery.arm(deviceId) },
      // Driver-aware for the same reason every other client construction is: protobuf cannot
      // encode an ANDROID_TEST tree at all, so a pooled client left on the process-wide default
      // fails every tree-bearing call — including `waitForReady`, whose probe asks for the tree.
      // The symptom is a full readiness timeout against a server that is up and answering.
      // Cached per device, so the driver-switch path evicts this client; see [selectDevice].
      wireTransportMode = AndroidWireTransport.modeFor(
        getConfiguredDriverType(deviceId.trailblazeDevicePlatform),
      ),
    )
  }

  /** Per-device locks to prevent two threads from simultaneously opening Maestro connections. */
  private val persistentDeviceLocks = ConcurrentHashMap<String, Any>()

  // Per-session target overrides live on `TrailblazeDeviceManager` keyed by
  // SessionId — see `TrailblazeDeviceManager._sessionTargetOverrides`. The
  // bridge delegates set/clear/read through the manager so the lifetime is
  // tied to the recording session (auto-cleared on session end / cancel).

  /**
   * Per-device latches for callers waiting on in-progress driver creation.
   * When a driver is being created in the background, callers (e.g., getDirectScreenStateProvider)
   * can wait on this latch instead of returning null immediately.
   */
  private val driverCreationLatches = ConcurrentHashMap<String, CountDownLatch>()

  /** Tracks when driver creation started for each device (epoch millis). */
  private val driverCreationStartTimes = ConcurrentHashMap<String, Long>()

  /**
   * Tracks which devices have their on-device agent verified as running.
   * Analogous to [persistentDevices] for HOST mode — used by [getDriverConnectionStatus]
   * to suppress "still initializing" messages once the agent is ready.
   */
  private val onDeviceAgentReady = ConcurrentHashMap.newKeySet<String>()

  /**
   * The Android process that hosts each ready on-device agent (`instrumentationProcessAppId` of
   * the target it was started from), keyed like [onDeviceAgentReady]. A ready flag alone can
   * outlive the runner — `am force-stop`, a crash, or another connect's clean-slate restart ends
   * the process without telling this bridge, and a reboot takes the server down while the
   * process comes back for the accessibility service it hosts — so [getDriverConnectionStatus]
   * confirms the runner still serves before vouching for the agent.
   *
   * Only recorded for targets where `processLivenessProvesInstrumentationAttached` — a
   * self-instrumenting runner, a process of its own that nothing but Trailblaze starts. For
   * an in-process harness the process IS the app under test, so it is running whenever anyone
   * launched it and its death is not the runner's death; an entry here would let the process
   * check speak for a signal its own contract says it cannot carry. Invalidating a stale in-process
   * attachment needs an RPC probe, which this status path does not have.
   *
   * Maintained through [recordRunnerProcessForReadyAgent], which also CLEARS the entry when the
   * new attachment has no such process — otherwise a switch onto an in-process harness would be
   * judged by the package the switch just force-stopped.
   */
  private val onDeviceRunnerProcessIds = ConcurrentHashMap<String, String>()

  /** Runners found dead under a ready agent, reported until the agent is ready again. */
  private val stoppedOnDeviceRunners = StoppedOnDeviceRunners()

  /** Which ready attachment a runner liveness verdict is about; see [ReadyAgentGenerations]. */
  private val readyAgentGenerations = ReadyAgentGenerations()

  /** iOS runners found dead under a persistent driver, reported until the next connect. */
  private val stoppedIosRunners = StoppedIosRunners(HostIosDriverFactory::isRunnerReachable)

  /**
   * Tracks devices whose driver creation failed. Keyed by device instanceId,
   * value is the error message. Cleared when a new connection attempt starts.
   * Used by [getDriverConnectionStatus] to report failures instead of returning null.
   */
  private val driverCreationFailures = ConcurrentHashMap<String, String>()

  /**
   * Tracks the last driver type used to connect each device.
   * Used to detect driver type switches — when the configured driver type changes,
   * we must kill stale instrumentation processes before establishing a new connection.
   * Without this, leftover processes from a previous driver type block the new one
   * (only one instrumentation process can be active per device).
   */
  private val lastConnectedDriverType = ConcurrentHashMap<TrailblazeDeviceId, TrailblazeDriverType>()

  /**
   * Flow for reactively observing the selected device ID.
   */
  val selectedDeviceIdFlow: StateFlow<TrailblazeDeviceId?> = _selectedDeviceIdFlow.asStateFlow()

  /**
   * The currently selected device ID for MCP operations.
   */
  var selectedDeviceId: TrailblazeDeviceId?
    get() = _selectedDeviceIdFlow.value
    set(value) {
      _selectedDeviceIdFlow.value = value
    }

  override fun getAvailableAppTargets(): Set<TrailblazeHostAppTarget> {
    return trailblazeDeviceManager.availableAppTargets
  }

  override suspend fun selectDevice(trailblazeDeviceId: TrailblazeDeviceId): TrailblazeConnectedDeviceSummary {
    assertDeviceIsSelected(trailblazeDeviceId)

    // A borrowed device's driver lives on its lender, which sets it up on the first call.
    if (isBorrowed(trailblazeDeviceId)) {
      return trailblazeDeviceManager.getDeviceState(trailblazeDeviceId)?.device
        ?: error("Device $trailblazeDeviceId is not available.")
    }

    // For WEB devices, kick off async Playwright browser initialization so that blaze()
    // can capture screen state once it completes — without blocking this device() call.
    //
    // Three states:
    //  1. Already ready   — getActivePlaywrightNativeTest() non-null → nothing to do
    //  2. Init in progress — webInitJobs contains the key → return immediately, let
    //                        getDriverConnectionStatus() report elapsed time to the client
    //  3. Not started     — launch a background thread and return immediately
    //
    // If a WebBrowserManager browser is already running (desktop "Launch Browser") the
    // background thread wraps it instead of launching a new one, so no download occurs.
    // Otherwise Playwright drivers/Chromium are downloaded once (~150 MB) and cached.
    val actualDriverType = trailblazeDeviceManager.getDeviceState(trailblazeDeviceId)?.device?.trailblazeDriverType
    if (trailblazeDeviceId.trailblazeDevicePlatform == TrailblazeDevicePlatform.WEB &&
      actualDriverType != TrailblazeDriverType.COMPOSE) {
      val webKey = trailblazeDeviceId.instanceId
      if (trailblazeDeviceManager.getActivePlaywrightNativeTest(trailblazeDeviceId) == null) {
        val job = WebInitState()
        if (webInitJobs.putIfAbsent(webKey, job) != null) {
          // Another thread already started init — skip.
        } else {
          // Clear any previous failure so a retry starts clean.
          webInitErrors.remove(webKey)
          val initThread = Thread {
            // Hoisted out of `try` so the cleanup path in `catch` can reach them and
            // close an orphaned Chromium if BasePlaywrightNativeTest construction
            // throws after we've created the browser. Without this, an init failure
            // would leak the process until daemon shutdown.
            var createdBrowser: PlaywrightBrowserManager? = null
            var registeredTest = false
            try {
              // Reuse an already-running browser for this instance ID (desktop app
              // "Launch Browser" or a prior MCP session) when available — no download
              // needed. Otherwise create a fresh browser, passing a progress callback
              // so the MCP client sees download status. Headless mode honors the
              // caller's recorded preference (e.g. CLI `--headless false`); when no
              // preference has been set, we default to headless = true.
              val existingBrowser = trailblazeDeviceManager.webBrowserManager.getPageManager(webKey)
              val headless = trailblazeDeviceManager.webBrowserManager.getHeadlessPreference(webKey) ?: true
              val browserManager = existingBrowser ?: PlaywrightBrowserManager(
                headless = headless,
                onBrowserInstallProgress = { percent, message ->
                  job.progressMessage = if (percent > 0) "[$percent%] $message" else message
                },
                // The slot key every recorder looks this browser up by, as WebBrowserManager
                // passes it. Without it the browser publishes no screencast feed and ignores a
                // published record dir, and every later run that reuses it records nothing.
                deviceId = webKey,
              ).also { createdBrowser = it }
              // If we just created a new browser, adopt it into WebBrowserManager so it
              // persists across MCP session boundaries. When cancelSessionForDevice is
              // called at session close, BasePlaywrightNativeTest.close() won't kill the
              // browser (ownsTheBrowser=false), and the next device(WEB) call for this
              // instance ID will reuse it via webBrowserManager.getPageManager(webKey)
              // rather than spawning a new instance.
              if (existingBrowser == null) {
                trailblazeDeviceManager.webBrowserManager.adoptManagedBrowser(
                  instanceId = webKey,
                  manager = browserManager as PlaywrightBrowserManager,
                  headless = headless,
                )
              }
              // Update progress to indicate we've moved past driver/browser download.
              job.progressMessage = "Launching browser..."
              // Resolve the configured LLM model + matching client so the cached test
              // doesn't fall back to BasePlaywrightNativeTest's OpenAI defaults — those
              // defaults break every web tool call when the user has configured a
              // provider that the default client doesn't know about.
              val configuredLlmModel = trailblazeDeviceManager.currentTrailblazeLlmModelProvider()
              // Honor the desktop-app "Capture Network Traffic" toggle on the
              // long-lived MCP test so host-local tool dispatches auto-capture.
              val mcpAppConfig =
                trailblazeDeviceManager.settingsRepo.serverStateFlow.value.appConfig
              val test = BasePlaywrightNativeTest(
                config = TrailblazeConfig(
                  captureNetworkTraffic = mcpAppConfig.captureNetworkTraffic,
                ),
                trailblazeDeviceId = trailblazeDeviceId,
                existingBrowserManager = browserManager,
                trailblazeLlmModel = configuredLlmModel,
                dynamicLlmClient = dynamicLlmClientProvider.invoke(configuredLlmModel),
                // Build this long-lived test against the configured logs directory. Its own
                // rule would otherwise default to `<git root>/logs`, and because MCP sessions
                // set `sendSessionEndLog = false`, this instance is the one every subsequent
                // interactive step reuses — one un-configured rule here would misfile a whole
                // authoring session.
                logsDir = logsRepo?.logsDir,
              )
              trailblazeDeviceManager.setActivePlaywrightNativeTest(trailblazeDeviceId, test)
              registeredTest = true
              Console.log("[MCP Bridge] WEB browser ready for ${trailblazeDeviceId.instanceId}")
            } catch (e: Exception) {
              val msg = e.message ?: "Unknown error initializing Playwright browser"
              webInitErrors[webKey] = msg
              Console.log("[MCP Bridge] WEB browser init failed: $msg")
              // Clean up an orphaned browser: we created it but the wrapping test
              // never registered, so no MCP path can reach it. Closing the browser
              // and the slot lets the next device(WEB) call retry from scratch
              // instead of finding a half-broken adopted instance.
              val orphan = createdBrowser
              if (orphan != null && !registeredTest) {
                try {
                  orphan.close()
                } catch (closeErr: Exception) {
                  Console.log("[MCP Bridge] WEB browser cleanup failed (continuing): ${closeErr.message}")
                }
                trailblazeDeviceManager.webBrowserManager.closeBrowser(webKey)
              }
            } finally {
              webInitJobs.remove(webKey)
            }
          }
          initThread.isDaemon = true
          initThread.name = "web-browser-init-$webKey"
          initThread.start()
          Console.log("[MCP Bridge] WEB browser initialization started for ${trailblazeDeviceId.instanceId}")
        }
      }
    }

    // Only create a persistent Maestro HOST driver for host-side driver types.
    // On-device drivers (ACCESSIBILITY, INSTRUMENTATION) have their own on-device agent
    // that provides screen state via RPC — creating a Maestro HOST driver would kill
    // the running on-device service and break screen state capture.
    // WEB (PLAYWRIGHT_NATIVE) also skips this — it has its own Playwright-based connection
    // managed by BasePlaywrightNativeTest, not a Maestro driver.
    val configuredDriverType = getConfiguredDriverType(trailblazeDeviceId.trailblazeDevicePlatform)
    val needsPersistentDriver = configuredDriverType?.requiresHost != false &&
      trailblazeDeviceId.trailblazeDevicePlatform != TrailblazeDevicePlatform.WEB

    val key = trailblazeDeviceId.instanceId

    // Detect first connection or driver type switch.
    // All three Android driver types use an instrumentation process, and only one can
    // be active at a time. When connecting for the first time or switching driver types,
    // we must kill stale instrumentation processes to avoid conflicts (e.g., a leftover
    // accessibility driver blocking the HOST Maestro gRPC connection).
    val previousDriverType = lastConnectedDriverType[trailblazeDeviceId]
    val isFirstConnection = previousDriverType == null
    val isDriverTypeSwitch = previousDriverType != null && previousDriverType != configuredDriverType
    if (isFirstConnection || isDriverTypeSwitch) {
      Console.log("[MCP Bridge] Cleaning up stale instrumentation for $key (first=$isFirstConnection, switch=${isDriverTypeSwitch}, prev=$previousDriverType, new=$configuredDriverType)")
      // All Android driver types (HOST, ACCESSIBILITY, INSTRUMENTATION) use an
      // instrumentation process — HOST uses Maestro's instrumentation, while on-device
      // drivers use the Trailblaze runner. Only one can be active at a time, so we
      // must kill everything when first connecting or switching driver types.
      // Only applies to Android devices — iOS and Web don't use Android instrumentation.
      clearInstrumentationSlot(
        isDriverTypeSwitch = isDriverTypeSwitch,
        isAndroid = trailblazeDeviceId.trailblazeDevicePlatform == TrailblazeDevicePlatform.ANDROID,
        closeOldDriver = {
          Console.log("[MCP Bridge] Closing persistent driver for $key (switching to $configuredDriverType)")
          closePersistentDevice(trailblazeDeviceId)
        },
        forceStopInstrumentation = {
          HostAndroidDeviceConnectUtils.forceStopAllAndroidInstrumentationProcesses(
            trailblazeOnDeviceInstrumentationTargetTestApps = trailblazeDeviceManager.availableAppTargets
              // A declared in-process harness is an instrumentation process like the bundled
              // runner — a stale one holds the instrumentation slot just the same.
              .flatMap { it.allInstrumentationTargets() }
              .toSet(),
            deviceId = trailblazeDeviceId,
          )
        },
      )
      if (isDriverTypeSwitch) {
        // Clear on-device agent ready flag
        Console.log("[MCP Bridge] Clearing on-device agent ready flag for $key (switching to $configuredDriverType)")
        onDeviceAgentReady.remove(key)
        stoppedOnDeviceRunners.clear(key)
        // The pooled RPC client pinned its wire transport from the driver it was created for, so
        // a client cached under the previous driver would keep talking protobuf to (or JSON to)
        // the wrong one. Evicting reconstructs it against $configuredDriverType.
        onDeviceRpcClients.evict(trailblazeDeviceId)
      }
    }

    if (needsPersistentDriver && !persistentDevices.containsKey(key)) {
      // Reuse existing latch if driver creation is already in progress (e.g., preselectDeviceForSession
      // already started it). This prevents spawning redundant daemon threads.
      val existingLatch = driverCreationLatches[key]
      if (existingLatch != null) {
        // Another call already started driver creation — just wait on the existing latch
        if (!existingLatch.await(DEVICE_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
          recordDriverInitTimeout(key, trailblazeDeviceId, configuredDriverType)
        }
      } else {
        val latch = CountDownLatch(1)
        // putIfAbsent returns null if we won the race (we should start the thread),
        // or the existing latch if another thread beat us.
        val raceLatch = driverCreationLatches.putIfAbsent(key, latch)
        if (raceLatch != null) {
          // Another thread created the latch between our check and putIfAbsent — wait on theirs
          if (!raceLatch.await(DEVICE_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            recordDriverInitTimeout(key, trailblazeDeviceId, configuredDriverType)
          }
        } else {
          driverCreationStartTimes[key] = System.currentTimeMillis()
          driverCreationFailures.remove(key)
          // This connect is the recovery; from here its own progress or failure is the status.
          stoppedIosRunners.clear(key)
          val driverThread = Thread {
            try {
              synchronized(persistentDeviceLocks.computeIfAbsent(key) { Any() }) {
                if (!persistentDevices.containsKey(key)) {
                  when (val result = createPersistentDevice(trailblazeDeviceId)) {
                    is PersistentDeviceResult.Success -> {
                      persistentDevices[key] = result.device
                      driverCreationFailures.remove(key)
                    }
                    is PersistentDeviceResult.Failure -> {
                      driverCreationFailures[key] = "Driver initialization failed: ${result.reason}. " +
                        "Try reconnecting with device(action=${trailblazeDeviceId.trailblazeDevicePlatform.name})."
                    }
                    // Verbatim, with no retry suffix: see [PersistentDeviceResult.Refused].
                    is PersistentDeviceResult.Refused -> driverCreationFailures[key] = result.message
                  }
                }
              }
            } finally {
              latch.countDown()
              driverCreationLatches.remove(key)
              driverCreationStartTimes.remove(key)
            }
          }
          driverThread.name = "mcp-driver-init-$key"
          driverThread.isDaemon = true
          driverThread.start()

          if (!latch.await(DEVICE_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            recordDriverInitTimeout(key, trailblazeDeviceId, configuredDriverType)
          }
        }
      }
    } else if (!needsPersistentDriver &&
      trailblazeDeviceId.trailblazeDevicePlatform == TrailblazeDevicePlatform.ANDROID &&
      // A ready flag can outlive its runner; trusting it here would make this connect a no-op.
      (forgetOnDeviceRunnerIfGone(trailblazeDeviceId) != null || !onDeviceAgentReady.contains(key))
    ) {
      // On-device driver (ACCESSIBILITY, INSTRUMENTATION) — ensure the on-device agent is running.
      // This installs the test APK, starts instrumentation, and enables the accessibility service.
      // Analogous to creating a persistent Maestro driver for HOST mode above.
      // WEB devices are excluded: they don't use on-device agents.
      ensureOnDeviceAgentRunning(trailblazeDeviceId, configuredDriverType)
    }

    // Track the driver type used for this connection so we can detect switches later
    if (configuredDriverType != null) {
      lastConnectedDriverType[trailblazeDeviceId] = configuredDriverType
    }

    // First check the device state map (populated by loadDevices with UI-level filter).
    // Fall back to unfiltered available devices — in headless/MCP mode, the UI-level
    // targetDeviceFilter excludes virtual devices (Playwright, Compose) because
    // testingEnvironment is null, but MCP always needs to offer them.
    val resolved = trailblazeDeviceManager.getDeviceState(trailblazeDeviceId)?.device
      ?: getAvailableDevices().find { it.trailblazeDeviceId == trailblazeDeviceId }
    if (resolved != null) return resolved

    // Web devices are virtual: the init thread we just kicked off above provisions
    // the browser asynchronously, so a brand-new `web/<id>` won't appear in the
    // device state map or the available-devices list yet. Synthesize the summary
    // from the device ID so the caller gets a successful claim and can poll
    // `getDriverConnectionStatus` for readiness.
    if (trailblazeDeviceId.trailblazeDevicePlatform == TrailblazeDevicePlatform.WEB) {
      return TrailblazeConnectedDeviceSummary(
        trailblazeDriverType = TrailblazeDriverType.PLAYWRIGHT_NATIVE,
        instanceId = trailblazeDeviceId.instanceId,
        description = "Chrome Browser (${trailblazeDeviceId.instanceId})",
      )
    }

    error("Device $trailblazeDeviceId is not available.")
  }

  /**
   * Records a driver-init timeout in [driverCreationFailures] so that
   * [getDriverConnectionStatus] surfaces the real reason on the next poll, instead of the
   * old "continuing without it" pattern that left the daemon claiming the device while
   * silently bound to a not-ready driver. Also enriches the log line with platform and
   * driver type so on-call has something to debug from when this rare path fires.
   *
   * Re-checks [persistentDevices] before writing because the driver thread can race in
   * between [java.util.concurrent.CountDownLatch.await] returning false and this method
   * running — if the driver actually completed during that window, do not record a
   * spurious failure. Uses [java.util.concurrent.ConcurrentHashMap.putIfAbsent] so a
   * specific failure already recorded by [PersistentDeviceResult.Failure] wins over the
   * generic timeout message.
   */
  private fun recordDriverInitTimeout(
    key: String,
    trailblazeDeviceId: TrailblazeDeviceId,
    configuredDriverType: TrailblazeDriverType?,
  ) {
    val driverLabel = configuredDriverType?.name ?: "driver"
    val platform = trailblazeDeviceId.trailblazeDevicePlatform.name
    val message = "$driverLabel ($platform/$key) did not become ready within " +
      "${DEVICE_CONNECT_TIMEOUT_SECONDS}s. Reconnect with device(action=$platform) to retry."
    Console.log("[MCP Bridge] $message")
    if (!persistentDevices.containsKey(key)) {
      driverCreationFailures.putIfAbsent(key, message)
    }
  }

  companion object {
    /**
     * The tool result in a Compose RPC response [body]. The server answers a failed tool with a
     * successful response that carries the failure, so the failure is returned; a success keeps
     * the raw body as its message. A body that doesn't decode is passed on as before.
     */
    internal fun composeRpcToolResult(body: String): TrailblazeToolResult {
      val results = try {
        TrailblazeJsonInstance.decodeFromString<ComposeExecuteToolsResponse>(body).results
      } catch (_: SerializationException) {
        emptyList()
      }
      return results.firstOrNull { it !is TrailblazeToolResult.Success } ?: TrailblazeToolResult.Success(message = body)
    }

    /**
     * [deviceId]'s driver from the [remembered] scan, running a fresh [scan] when that one didn't
     * see the device under its configured driver — a scan where that driver's discovery failed
     * still lists the device under the others, and answering from it would pick one of those.
     * The [configuredDriverType] is read on every call, so a changed driver setting still takes
     * effect on the next one.
     */
    internal suspend fun rememberedDriverType(
      deviceId: TrailblazeDeviceId,
      remembered: List<TrailblazeConnectedDeviceSummary>,
      scan: suspend () -> List<TrailblazeConnectedDeviceSummary>,
      configuredDriverType: (TrailblazeDevicePlatform) -> TrailblazeDriverType?,
    ): TrailblazeDriverType? {
      fun variantsIn(devices: List<TrailblazeConnectedDeviceSummary>) =
        devices.filter { it.trailblazeDeviceId == deviceId }
      val configured = configuredDriverType(deviceId.trailblazeDevicePlatform)
      val variants = variantsIn(remembered)
        .takeIf { found -> found.isNotEmpty() && (configured == null || found.any { it.trailblazeDriverType == configured }) }
        ?: variantsIn(scan())
      if (variants.isEmpty()) return null
      return configuredVariant(variants, configuredDriverType).trailblazeDriverType
    }

    /** Of one device's per-driver variants, the one for its platform's configured driver. */
    private fun configuredVariant(
      variants: List<TrailblazeConnectedDeviceSummary>,
      configuredDriverType: (TrailblazeDevicePlatform) -> TrailblazeDriverType?,
    ): TrailblazeConnectedDeviceSummary {
      val configured = configuredDriverType(variants.first().platform) ?: return variants.first()
      return variants.find { it.trailblazeDriverType == configured } ?: variants.first()
    }

    /**
     * Builds the [RunYamlRequest] a single on-device MCP tool dispatch puts on the wire.
     * Pure — no bridge instance required, so the wire contract is testable in isolation.
     *
     * [awaitCompletion] is unconditionally true and deliberately NOT derived from the caller's
     * `blocking` flag, which governs only the HOST/Maestro path. A fire-and-forget
     * `RunYamlResponse` returns before any tool runs, so it carries no `success`, no
     * `errorMessage`, and no `nonRecoverableWedge`. The direct-MCP dispatchers
     * (`TrailblazeToolToMcpBridge`, `DirectMcpToolExecutor`, `TrailExecutor`,
     * `BridgeTrailblazeAgent`) all take the `blocking = false` default, so deriving the wait
     * from it made those dispatches report phantom success AND left a terminal UiAutomation
     * wedge unarmed — the poisoned runner then served every following MCP action.
     */
    internal fun buildOnDeviceToolRunYamlRequest(
      tool: TrailblazeTool,
      yaml: String,
      trailblazeDeviceId: TrailblazeDeviceId,
      driverType: TrailblazeDriverType?,
      traceId: TraceId?,
      targetAppId: String?,
      trailblazeLlmModel: TrailblazeLlmModel,
      sessionResolution: DeviceSessionResolution,
      captureNetworkTraffic: Boolean,
      /** What the tool runs against on the device; its sensitive keys stay redacted in the device's logs. */
      memory: AgentMemory? = null,
    ): RunYamlRequest = RunYamlRequest(
      yaml = yaml,
      testName = "tool_${tool::class.simpleName}",
      trailFilePath = null,
      targetAppName = targetAppId,
      useRecordedSteps = false,
      trailblazeLlmModel = trailblazeLlmModel,
      trailblazeDeviceId = trailblazeDeviceId,
      referrer = TrailblazeReferrer.MCP,
      traceId = traceId,
      driverType = driverType,
      awaitCompletion = true,
      memorySnapshot = memory?.variables?.toMap().orEmpty(),
      sensitiveMemoryKeys = memory?.sensitiveKeys?.toList().orEmpty(),
      argsSnapshot = memory?.let { TrailArgBinder.encodeProvided(it.args) }.orEmpty(),
      sensitiveArgNames = memory?.sensitiveArgNames?.toList().orEmpty(),
      config = TrailblazeConfig(
        overrideSessionId = sessionResolution.sessionId,
        // Emit start only when this call created the session. This preserves host-managed
        // MCP sessions (no duplicate start logs) while still initializing direct tool-first sessions.
        sendSessionStartLog = sessionResolution.isNewSession,
        sendSessionEndLog = false,
        // Propagate the toggle so on-device launch tools can do their own capture-aware
        // setup — they may need to seed debug SharedPrefs that survive the launch tool's own
        // clearAppData / clearState=true cycle, and the host can't reach into that window
        // from outside. Today nothing on-device reads this; the host bridge is the only
        // consumer. Wired here so the next iteration can flip launch-tool behavior off this
        // signal without another hop.
        captureNetworkTraffic = captureNetworkTraffic,
        // True because [endSession] drains the runner (via `closePersistentDevice`) before it
        // ends the session, and the drain waits for this dispatch's log uploads. So the reply
        // need not wait for them.
        hostDrainsBeforeSessionEnd = true,
      ),
    )

    internal fun androidDisconnectStatus(
      deviceId: TrailblazeDeviceId,
      connectedDevices: Collection<TrailblazeDeviceId>,
    ): String? {
      if (deviceId.trailblazeDevicePlatform != TrailblazeDevicePlatform.ANDROID) return null
      if (deviceId in connectedDevices) return null
      return "Android device '${deviceId.instanceId}' is no longer connected to adb. Reconnect it and retry."
    }

    /**
     * Record which process's liveness stands for [key]'s freshly-ready on-device agent, or clear
     * the entry when no process can stand for it.
     *
     * The clear is the load-bearing half. Only a self-instrumenting runner leaves a process whose
     * death is the agent's death; for an in-process harness the process IS the app under test, so
     * there is nothing to record. But a driver switch reaches this after force-stopping the
     * previous target's instrumentation, and an entry left over from it names a package that is
     * now deliberately dead — which the status path reads as this agent having vanished, tearing
     * down an attachment that is working.
     */
    internal fun recordRunnerProcessForReadyAgent(
      runnerProcessIds: MutableMap<String, String>,
      key: String,
      target: TrailblazeOnDeviceInstrumentationTarget,
    ) {
      if (target.processLivenessProvesInstrumentationAttached) {
        runnerProcessIds[key] = target.instrumentationProcessAppId
      } else {
        runnerProcessIds.remove(key)
      }
    }

    /**
     * Starts [key]'s on-device agent when it is not ready to take an RPC, returning why the RPC
     * must not be sent, or null once it can be.
     *
     * Every RPC checks, not only a device connect. The ready flag is dropped without a connect
     * following it — `endSession`, a target change, a UiAutomation wedge — and a CLI command
     * reusing an Android session skips the connect entirely. An RPC sent anyway goes to whatever
     * the pooled client's port forward reaches; with the runner gone, every command failed with
     * "Network error during RPC call" until the daemon restarted.
     *
     * [start] returns the setup's failure reason when it ran and threw.
     */
    internal fun startOnDeviceAgentIfNotReady(
      key: String,
      isReady: () -> Boolean,
      awaitingWedgeRestart: () -> Boolean,
      start: () -> String?,
    ): String? {
      if (isReady() && !awaitingWedgeRestart()) return null
      val setupFailure = start()
      return when {
        isReady() && !awaitingWedgeRestart() -> null
        // A failed wedge restart also leaves the wedge flag set; the setup's own error says why.
        setupFailure != null -> "The Trailblaze on-device agent on '$key' could not be started: $setupFailure"
        awaitingWedgeRestart() ->
          "On-device runner recovery failed for $key; the runner will be restarted before the next MCP action."
        else -> "The Trailblaze on-device agent on '$key' is not ready yet. Retry the command, or reconnect " +
          "the device to see why it has not started."
      }
    }

    /**
     * The app whose on-device agent a start uses: the device's active session's own target when it
     * set one, else the daemon's selected target. A session that sets a target sends its RPCs with
     * that target, and under ANDROID_TEST the harness IS that app's build, so starting the daemon
     * default's harness would run the session's tools inside the wrong app.
     */
    internal fun onDeviceAgentTargetApp(
      sessionTargetId: String?,
      findTarget: (String) -> TrailblazeHostAppTarget?,
      selectedTarget: () -> TrailblazeHostAppTarget?,
    ): TrailblazeHostAppTarget? = sessionTargetId?.let(findTarget) ?: selectedTarget()

    /**
     * Clears the instrumentation slot for a first connection or a driver switch. On a switch the
     * old driver is closed first, because closing drains the old runner, and a dispatch sent with
     * `hostDrainsBeforeSessionEnd` left its last action's log uploads for that drain to wait on.
     * A runner killed before its drain loses them.
     */
    internal fun clearInstrumentationSlot(
      isDriverTypeSwitch: Boolean,
      isAndroid: Boolean,
      closeOldDriver: () -> Unit,
      forceStopInstrumentation: () -> Unit,
    ) {
      if (isDriverTypeSwitch) closeOldDriver()
      if (isAndroid) forceStopInstrumentation()
    }

    /**
     * The runner package of [key]'s ready agent when its process has exited, or null when there is
     * no ready agent with a recorded runner (so [isRunning] is not consulted) or the runner is alive.
     */
    internal fun deadRunnerUnderReadyAgent(
      key: String,
      readyAgents: Set<String>,
      runnerProcessIds: Map<String, String>,
      isRunning: (String) -> Boolean,
    ): String? {
      if (key !in readyAgents) return null
      val runnerAppId = runnerProcessIds[key] ?: return null
      return runnerAppId.takeUnless(isRunning)
    }

    /**
     * Asks [forgetIfGone] whether a ready agent's runner still serves after an RPC to it failed at
     * the transport, returning the runner it forgot, if any.
     *
     * The ready flag is otherwise only rechecked by a status read, which a plain MCP client never
     * sends between calls, so a runner that stopped serving took every later RPC down with it —
     * each one "Network error during RPC call", none of them relaunching it. Once forgotten, the
     * next RPC starts the agent first ([startOnDeviceAgentIfNotReady]). A failure the server itself
     * answered proves it is up, so only a transport failure pays for the probe.
     */
    internal fun forgetRunnerAfterTransportFailure(
      failure: RpcResult.Failure,
      forgetIfGone: () -> String?,
      forgetUnverified: (Exception) -> String?,
    ): String? {
      if (failure.errorType != RpcResult.ErrorType.NETWORK_ERROR) return null
      return try {
        forgetIfGone()
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        // The probe could not reach the device either. A runner nobody can confirm is not one to
        // keep vouching for: forget it, so the next RPC relaunches instead of trusting stale state,
        // and let the caller report the RPC's own failure rather than the probe's.
        forgetUnverified(e)
      }
    }

    /** What an RPC to a ready agent returned, and the runner it forgot if the transport failed. */
    internal class ReadyAgentRpc<TResponse : Any>(
      val result: RpcResult<TResponse>,
      val stoppedRunner: String?,
    )

    /**
     * Sends [request] to a ready on-device agent, handing a failure to [forgetStoppedRunner] —
     * [forgetRunnerAfterTransportFailure] against the bridge's state — so a runner that stopped
     * serving is dropped by the call that found out, not left to fail every call after it.
     */
    internal suspend inline fun <reified TResponse : Any, reified TRequest : RpcRequest<TResponse>> rpcToReadyAgent(
      client: OnDeviceRpcClient,
      request: TRequest,
      noinline forgetStoppedRunner: (RpcResult.Failure) -> String?,
    ): ReadyAgentRpc<TResponse> {
      val result: RpcResult<TResponse> = client.rpcCall(request)
      return ReadyAgentRpc(result, (result as? RpcResult.Failure)?.let(forgetStoppedRunner))
    }

    /**
     * Driver status for an Android device whose serial is attached but whose on-device runner
     * no longer serves RPC — it exited, or the device restarted under it. Deliberately does not say
     * "No device connected": the device is there, only the runner is gone, and reconnecting the
     * device is what reinstalls and relaunches it.
     */
    internal fun onDeviceRunnerStoppedStatus(
      deviceId: TrailblazeDeviceId,
      runnerAppId: String,
    ): String = "The Trailblaze on-device runner ($runnerAppId) is no longer serving on " +
      "'${deviceId.instanceId}' (it exited, or the device restarted). " +
      "Reconnect the device to relaunch it and retry."

    /**
     * Routing decision for one resolved tool. Pure — no bridge, device, or daemon required, so
     * the contract is unit-testable with plain inputs.
     *
     * A host-local tool's runtime exists only on the daemon JVM: the in-process QuickJS engine
     * behind a scripted (`.ts`) tool, the stdio client behind a subprocess MCP tool, the
     * host-side registry behind a `requiresHost = true` class-backed tool. Shipping one to the
     * device over RPC fails with "Unknown tool" because the device's repo carries no
     * registration for it — so the [HostLocalExecutableTrailblazeTool] marker AND the
     * `requiresHost` bit both have to be consulted before the device fallback. That ordering is
     * lifted from [xyz.block.trailblaze.host.HostOnDeviceRpcTrailblazeAgent.executeTool], which
     * is what makes a host-local tool behave the same under `trailblaze tool <name>` as it does
     * inside a trail.
     *
     * ### Where this deliberately differs from the agent
     *
     * The agent checks `ExecutableTrailblazeTool` first and expands **every**
     * [DelegatingTrailblazeTool] host-side, with no `requiresHost` gate. This inverts the two
     * arms and gates the delegating one, because a delegating tool without `requiresHost` is
     * decodable on the device and shipping it whole is one round trip instead of one per child —
     * the behavior that was already here, which the tests pin.
     *
     * The residual gap is a delegating tool without `requiresHost` whose children include a
     * host-local one: the agent routes that child to the host, this ships the parent to the
     * device and the child comes back "Unknown tool". Nothing in the shipped set has that shape
     * (the built-in delegating tools expand to device primitives), so closing it would cost every
     * delegating tool an extra round trip to fix a case that doesn't exist yet. Add the
     * child-inspection here if one shows up.
     */
    internal fun resolveToolDispatchRoute(tool: TrailblazeTool): ToolDispatchRoute = when {
      tool is DelegatingTrailblazeTool && tool.requiresHostInstance() -> ToolDispatchRoute.HOST_EXPAND
      tool !is ExecutableTrailblazeTool -> ToolDispatchRoute.DEVICE
      tool is HostLocalExecutableTrailblazeTool || tool.requiresHostInstance() -> ToolDispatchRoute.HOST_LOCAL
      else -> ToolDispatchRoute.DEVICE
    }

    /**
     * Which live-screen source a host-local dispatch should use. Pure — the two inputs are the
     * only things the choice depends on, so the contract is testable without a device.
     *
     * A connected host driver wins when there is one. Otherwise the on-device Android drivers get
     * the RPC path: device setup deliberately skips `createPersistentDevice` for them, so without
     * this branch `getDirectScreenStateProvider` returns null and every verification tool fails
     * with "requires a live screen-state provider". [HostLocalScreenStateSource.NONE] keeps the
     * context field's "no state available" meaning intact for tools that check it.
     */
    internal fun resolveHostLocalScreenStateSource(
      hasDirectProvider: Boolean,
      isOnDeviceInstrumentation: Boolean,
    ): HostLocalScreenStateSource = when {
      hasDirectProvider -> HostLocalScreenStateSource.DIRECT_DRIVER
      isOnDeviceInstrumentation -> HostLocalScreenStateSource.ON_DEVICE_RPC
      else -> HostLocalScreenStateSource.NONE
    }

    /**
     * Device info for a host-local dispatch: the connected driver's real size when it could report
     * one, the standard fallback sizing otherwise. Pure — takes the already-probed dimensions
     * rather than the driver, so the fallback is testable without a device.
     *
     * One nullable pair, not two nullable ints: `maestro.DeviceInfo` declares `widthPixels` /
     * `heightPixels` as non-null primitives, so the only caller derives both from the same
     * nullable probe result. They are present together or absent together, and a per-dimension
     * fallback would be a branch no caller can reach.
     */
    internal fun hostLocalDeviceInfo(
      deviceId: TrailblazeDeviceId,
      driverType: TrailblazeDriverType,
      driverDimensions: Pair<Int, Int>?,
    ): TrailblazeDeviceInfo = TrailblazeDeviceInfo(
      trailblazeDeviceId = deviceId,
      trailblazeDriverType = driverType,
      widthPixels = driverDimensions?.first ?: DEFAULT_DEVICE_WIDTH,
      heightPixels = driverDimensions?.second ?: DEFAULT_DEVICE_HEIGHT,
      initialLocale = DeviceLocaleConfigurator.appliedLocale(deviceId),
    )

    /**
     * The device-resolved app id for a host-local dispatch — which declared candidate is actually
     * installed. Pure over its two lambdas, so both behaviors are testable without a device.
     *
     * Two contracts, both load-bearing:
     *  - A target that declares no app ids on this platform (web targets, pure API packs) must
     *    NOT trigger [probeInstalledAppIds] at all — that probe is a `pm list packages` /
     *    `simctl listapps` round trip per dispatch, and for those targets it can only ever
     *    return null.
     *  - A failing probe or pick yields null rather than throwing, so a scripted tool can fall
     *    back to `ctx.target.appIds[0]` and let the launch fail downstream with a clearer
     *    message. Matches the trail-run resolution in `TrailblazeHostYamlRunner`.
     *
     * [CancellationException] is rethrown rather than swallowed into a null: this runs while the
     * dispatch context is being built, and converting an aborted run into "no app id" would let
     * the dispatch continue against a torn-down session.
     */
    internal fun resolveHostLocalAppId(
      declaredAppIds: List<String>?,
      probeInstalledAppIds: () -> Set<String>,
      pickInstalledAppId: (Set<String>) -> String?,
    ): String? {
      if (declaredAppIds.isNullOrEmpty()) return null
      return try {
        pickInstalledAppId(probeInstalledAppIds())
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Console.log("[executeTrailblazeTool] Installed-app probe failed (${e::class.simpleName}: ${e.message}); ctx.appId will be null")
        null
      }
    }

    /**
     * The nested-dispatch bridge a host-local tool's `ctx.tools.<name>(...)` calls ride.
     *
     * Forwards [traceId] — the PARENT dispatch's effective id — to every nested call so the whole
     * call tree correlates under one trace. Passing the caller's original nullable id instead
     * would let each nested dispatch mint its own and scatter one logical tool call across the
     * report.
     *
     * Failures become a typed [TrailblazeToolResult.Error] so a nested failure surfaces to the
     * calling tool instead of unwinding the host dispatch; [CancellationException] still
     * propagates so session teardown isn't swallowed.
     *
     * [dispatch] returns the nested tool's own [TrailblazeToolResult], which is forwarded
     * verbatim. Taking a rendered string here instead — and re-wrapping it as
     * `Success(message = ...)` — is what dropped
     * [TrailblazeToolResult.Success.structuredContent] on every nested `ctx.tools.<name>(...)`
     * call, so a composite destructuring a typed result got `undefined` (#6653). This matches
     * the trail-run path, where `BaseTrailblazeAgent.nestedToolExecutorFor` also forwards the
     * agent's typed result untouched.
     */
    internal fun hostLocalNestedToolExecutor(
      traceId: TraceId,
      dispatch: suspend (TrailblazeTool, TraceId?) -> TrailblazeToolResult,
    ): suspend (TrailblazeTool) -> TrailblazeToolResult = { nested ->
      try {
        dispatch(nested, traceId)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        TrailblazeToolResult.Error.ExceptionThrown.fromThrowable(e, nested)
      }
    }

    /**
     * Assembles the [TrailblazeToolExecutionContext] a host-local dispatch runs against, from
     * inputs its caller has already resolved. Pure, so the WIRING is testable and not just the
     * individual decisions — a helper that returns the right answer into the wrong field is
     * exactly as broken as a helper that returns the wrong answer, and an earlier bug lived in the
     * wiring rather than in any single decision.
     *
     * [dispatchNested] is threaded through [hostLocalNestedToolExecutor] here rather than by the
     * caller so the parent [traceId] can't be forgotten at the call site.
     *
     * Memory is a fresh [AgentMemory] by construction: a one-shot dispatch has no run to inherit
     * from, which is what the `runYamlInternal` path it replaced gave it too (a new run, a new
     * memory).
     */
    internal fun buildHostLocalToolContext(
      deviceInfo: TrailblazeDeviceInfo,
      session: TrailblazeSession,
      traceId: TraceId,
      screenStateProvider: (() -> ScreenState)?,
      trailblazeLogger: TrailblazeLogger,
      resolvedTarget: ResolvedTarget?,
      appId: String?,
      toolRepo: TrailblazeToolRepo,
      sessionDirProvider: ((SessionId) -> java.io.File)?,
      callerArguments: CallerArguments = CallerArguments(),
      dispatchNested: suspend (TrailblazeTool, TraceId?) -> TrailblazeToolResult,
    ): TrailblazeToolExecutionContext = TrailblazeToolExecutionContext(
      screenState = null,
      traceId = traceId,
      trailblazeDeviceInfo = deviceInfo,
      sessionProvider = { session },
      screenStateProvider = screenStateProvider,
      // Without this every dual-mode primitive routed through
      // `AdbJvmAndAndroidUtil.withAndroidDeviceCommandExecutor` — `android_audioFileToDevice`,
      // `android_sendBroadcast`, `mobile_clearAppData` and their siblings — fails with
      // "AndroidDeviceCommandExecutor is not provided" the moment a host-local scripted tool
      // reaches one, even though the same tool works under `trailblaze run`. Constructed
      // unconditionally, as `MaestroTrailblazeAgent.buildExecutionContext` does: the host actual
      // only records the device id, so there is nothing to gate on a non-Android platform.
      androidDeviceCommandExecutor = AndroidDeviceCommandExecutor(deviceInfo.trailblazeDeviceId),
      trailblazeLogger = trailblazeLogger,
      memory = AgentMemory(),
      resolvedTarget = resolvedTarget,
      appId = appId,
      toolRepo = toolRepo,
      nestedToolExecutor = hostLocalNestedToolExecutor(traceId, dispatchNested),
      // A direct MCP call has no trail file. Anchor its private tool state to the daemon's
      // checkout, while trail runs continue to supply their trail-file directory instead.
      workingDirectory = java.io.File(System.getProperty("user.dir")),
      sessionDirProvider = sessionDirProvider,
      callerArguments = callerArguments,
    )

    /**
     * Pure expansion helper: synthesizes the [TrailblazeToolExecutionContext] needed by
     * `DelegatingTrailblazeTool.toExecutableTrailblazeTools` and returns the flattened
     * list of executable primitives. No bridge instance required — testable in isolation.
     *
     * The API requires a non-null `executionContext`, but expansion only needs structural
     * data, not session-scoped state. Synthesize a minimal one with a no-op logger and a
     * fresh `AgentMemory()`. Standard fallback sizing (1080x2400) mirrors the
     * synthetic-device pattern in `TrailblazeMcpServer.buildSyntheticDeviceInfo`.
     */
    internal fun expandDelegatingToolHostSide(
      tool: DelegatingTrailblazeTool,
      trailblazeDeviceId: TrailblazeDeviceId,
      driverType: TrailblazeDriverType,
      traceId: TraceId?,
    ): List<ExecutableTrailblazeTool> {
      val expansionContext = TrailblazeToolExecutionContext(
        screenState = null,
        traceId = traceId,
        trailblazeDeviceInfo = xyz.block.trailblaze.devices.TrailblazeDeviceInfo(
          trailblazeDeviceId = trailblazeDeviceId,
          trailblazeDriverType = driverType,
          widthPixels = 1080,
          heightPixels = 2400,
        ),
        sessionProvider = {
          TrailblazeSession(
            sessionId = SessionId("host-expand-${trailblazeDeviceId.instanceId}"),
            startTime = Clock.System.now(),
          )
        },
        screenStateProvider = null,
        androidDeviceCommandExecutor = null,
        trailblazeLogger = TrailblazeLogger(
          logEmitter = NoOpLogEmitter,
          screenStateLogger = ScreenStateLogger { "" },
        ),
        memory = AgentMemory(),
      )
      return tool.toExecutableTrailblazeTools(expansionContext)
    }

    /**
     * Maps a blocking [TrailExecutionResult] (delivered by `DesktopYamlRunner`'s onComplete
     * callback) to the string the `trailblaze tool` CLI prints for the HOST/Maestro path.
     *
     * `Success` renders the last successful tool's own payload via [renderToolResultOutput] so a
     * read-oriented tool shows its real return value; `Failed` / `Cancelled` throw so the bridge's
     * error path reports a non-zero exit. Pure — no bridge instance required, so it's unit-tested
     * in isolation (mirrors [expandDelegatingToolHostSide]).
     */
    internal fun renderExecutionResult(
      result: TrailExecutionResult,
      fallback: String,
    ): String = executionResultToToolResult(result, fallback).let {
      renderToolResultOutput(
        message = it.message,
        structuredContent = it.structuredContent,
        fallback = fallback,
      )
    }

    /**
     * Typed sibling of [renderExecutionResult] for the typed dispatch path — same outcome
     * mapping, without collapsing the payload to a string. `Failed` / `Cancelled` throw here too,
     * so the caller's error contract is identical either way.
     */
    internal fun executionResultToToolResult(
      result: TrailExecutionResult,
      fallback: String,
    ): TrailblazeToolResult.Success = when (result) {
      is TrailExecutionResult.Success -> toolResultWithFallbackMessage(
        message = result.toolMessage,
        structuredContent = result.toolStructuredContent,
        fallback = fallback,
      )
      is TrailExecutionResult.Failed -> error("Tool execution failed: ${result.errorMessage}")
      is TrailExecutionResult.Cancelled -> error("Tool execution cancelled")
    }

    /**
     * Renders a tool's own result payload for callers that surface tool output to a
     * human (the `trailblaze tool` CLI) — 1:1 with what the agent sees over MCP.
     *
     * Priority mirrors the [xyz.block.trailblaze.toolcalls.TrailblazeToolResult.Success]
     * contract and the `RunYamlResponse.toolStructuredContent`/`toolMessage` wire fields:
     *  1. [structuredContent] serialized to JSON when present (the typed return value a
     *     scripted tool rides over the MCP `structured_content` field);
     *  2. else the text [message];
     *  3. else the generic [fallback] acknowledgement — so an action tool (tap/swipe)
     *     that produces no payload still reads sensibly and the pre-existing UX for
     *     `executeTrailblazeTool` callers doesn't regress.
     */
    internal fun renderToolResultOutput(
      message: String?,
      structuredContent: JsonElement?,
      fallback: String,
    ): String {
      structuredContent?.let {
        return TrailblazeJsonInstance.encodeToString(JsonElement.serializer(), it)
      }
      message?.takeUnless { it.isBlank() }?.let { return it }
      return fallback
    }

    /**
     * Packs a dispatch branch's outcome into a [TrailblazeToolResult.Success] that renders — via
     * [renderToolResultOutput] — to exactly the string that branch used to return directly.
     *
     * Why the fallback is applied here rather than at the single rendering site: each branch's
     * acknowledgement embeds values only that branch knows (the device instance id, the on-device
     * session id), so it can't be reconstructed later. Substituting it into [message] for a
     * payload-free action tool keeps `trailblaze tool tapOn …` printing
     * "Executed TapTrailblazeTool on device …" while [executeTrailblazeToolForResult] hands
     * nested callers the same acknowledgement they already received before typed dispatch existed.
     *
     * The fallback is NOT substituted when [structuredContent] is present: rendering prefers the
     * structured payload anyway, and a nested caller reading `textContent` should see what the
     * producing tool actually said, not a dispatch acknowledgement.
     */
    internal fun toolResultWithFallbackMessage(
      message: String?,
      structuredContent: JsonElement?,
      fallback: String,
    ): TrailblazeToolResult.Success = TrailblazeToolResult.Success(
      message = message?.takeUnless { it.isBlank() }
        ?: fallback.takeIf { structuredContent == null },
      structuredContent = structuredContent,
    )

    /**
     * How long to wait for the Maestro driver during device connect. Sized to cover the
     * worst real first-connection case: an iOS XCTest setup against a device-farm simulator,
     * which can take 60+ seconds end-to-end. The previous 5s value was the source of the
     * "Device driver is still initializing" cliff users (and CI) hit on first connect — the
     * tool call would return success while the driver was still coming up, and then the
     * very next command would fail because nothing was actually ready.
     *
     * Subsequent connections short-circuit when [persistentDevices] already has the device,
     * so this timeout only applies to the first connect of a session — it does not slow down
     * steady-state operation.
     */
    private const val DEVICE_CONNECT_TIMEOUT_SECONDS = 120L

    /**
     * How long to wait for the on-device agent to start during device connect.
     * Longer than HOST mode because it may need to install APK, start instrumentation,
     * enable accessibility service, and verify the RPC server — including one clean-restart
     * retry when the first readiness probe finds a zombie server on a slow API 36 cold start.
     * Kept below CliMcpClient.DEFAULT_REQUEST_TIMEOUT_MS: this await blocks inside the MCP
     * request, so it must leave headroom for the round-trip or the CLI times out first. If the
     * agent still isn't ready when this elapses, the background setup keeps going and the driver
     * status provider reports progress.
     *
     * Budget math (worst case, zombie path): connect (~5s reuse) + INITIAL_READINESS_PROBE_MS +
     * force-restart connect (~25s) + RESTART_READINESS_PROBE_MS = ~130s, comfortably under both
     * this latch and the MCP request timeout.
     */
    private const val ON_DEVICE_AGENT_TIMEOUT_SECONDS = 150L

    /**
     * First readiness-probe budget. A healthy clean start serves in ~26s (APK install + launch),
     * so this is sized to confirm health fast and detect a zombie server quickly — short enough
     * that a full force-restart + re-probe still fits under the MCP request timeout.
     */
    private const val INITIAL_READINESS_PROBE_MS = 40_000L

    /** Readiness-probe budget after a force-restart; a clean relaunch serves in well under this. */
    private const val RESTART_READINESS_PROBE_MS = 60_000L

    /**
     * How long getDirectScreenStateProvider() waits for an in-progress driver creation
     * before returning null. Set to 0 — no wait.
     *
     * The wait is a BLOCKING call (CountDownLatch.await) inside a non-cooperative
     * runBlocking, so it cannot be cancelled by withTimeoutOrNull. Any non-zero value
     * directly delays blaze/verify/ask responses, causing Claude Code to time out and
     * close the STDIO connection with "Connection closed" (-32000).
     *
     * When the persistent device isn't ready yet, return null immediately and let
     * captureScreenState fall through to session-based capture as a backup.
     */
    private const val DRIVER_READY_WAIT_SECONDS = 0L
  }

  /**
   * Creates a persistent Maestro driver connection for the specified device.
   * This enables direct, fast screen state capture without session overhead.
   *
   * @return The connected device, or a sentinel null that will not be stored by computeIfAbsent.
   */
  /**
   * Result of attempting to create a persistent device connection.
   */
  private sealed class PersistentDeviceResult {
    data class Success(val device: TrailblazeConnectedDevice) : PersistentDeviceResult()
    data class Failure(val reason: String) : PersistentDeviceResult()

    /**
     * Another owner holds the device, so nothing was attempted. Distinct from [Failure] because
     * [message] is already the whole answer - it names who has the device and what to do about it -
     * and the retry advice a failure gets appended would send the user straight back into the same
     * refusal.
     */
    data class Refused(val message: String) : PersistentDeviceResult()
  }

  private fun createPersistentDevice(trailblazeDeviceId: TrailblazeDeviceId): PersistentDeviceResult {
    return try {
      val driverType = getConfiguredDriverType(trailblazeDeviceId.trailblazeDevicePlatform)
        ?: error("No configured driver type for ${trailblazeDeviceId.trailblazeDevicePlatform}")
      // Resolved once and passed to the connect rather than read again inside it, so the binding we
      // check and claim is the target this connection actually gets - the same trap
      // `ConnectToDeviceHandler` documents.
      val appTarget = trailblazeDeviceManager.getCurrentSelectedTargetApp()
      val binding = DeviceConnectionService.connectionBinding(
        platform = trailblazeDeviceId.trailblazeDevicePlatform,
        driverType = driverType,
        target = appTarget,
      )
      val sessionManager = trailblazeDeviceManager.hostDeviceSessionManager
      // Ask before connecting. `TrailblazeDeviceService.getConnectedDevice` is what closes and
      // rebuilds a cached iOS driver whose target wrapper doesn't match, so by the time it returns,
      // a Trail Runner session's driver would already be gone - and it would be the viewer that
      // failed, not this call.
      sessionManager.refusalForClaim(trailblazeDeviceId, binding)?.let { refusal ->
        return PersistentDeviceResult.Refused(
          refusal.explain(trailblazeDeviceId, binding, action = "driving"),
        )
      }
      // Claimed BEFORE the connect, not after it. `HostIosDriverFactory.createIOS` serializes
      // connects to one device, so a viewer connect that has already passed its own refusal check
      // queues on that device's lock for however long this build takes - tens of seconds for a
      // fresh XCUITest driver - and then closes and rebuilds the driver this call just made, without
      // ever rechecking. A claim published after the connect leaves that whole build unprotected;
      // reserving first cuts the window back to the gap between the two checks.
      //
      // Claimed rather than attached: this driver is driven straight from `persistentDevices` with
      // no mutex, so publishing a `MaestroDeviceScreenStream` over it would put a frame loop in a
      // race that `MaestroDeviceScreenStream`'s own contract says crashes XCUITest. The claim records
      // the binding without offering a stream to serve.
      sessionManager.claim(trailblazeDeviceId, binding)
      val connectedDevice = try {
        TrailblazeDeviceService.getConnectedDevice(
          trailblazeDeviceId = trailblazeDeviceId,
          driverType = driverType,
          appTarget = appTarget,
        )
      } catch (e: Exception) {
        // A reservation for a driver that was never built refuses connects on behalf of nothing, and
        // `closePersistentDevice` won't run for a device that never made it into `persistentDevices`.
        sessionManager.releaseClaim(trailblazeDeviceId)
        throw e
      }
      if (connectedDevice != null) {
        PersistentDeviceResult.Success(connectedDevice)
      } else {
        sessionManager.releaseClaim(trailblazeDeviceId)
        PersistentDeviceResult.Failure("Device service returned null for $trailblazeDeviceId")
      }
    } catch (e: Exception) {
      Console.log("[MCP Bridge] Persistent device connection failed: ${e.message}")
      PersistentDeviceResult.Failure(e.message ?: "Unknown error")
    }
  }

  /**
   * Closes the persistent device connection for a specific device.
   */
  private fun closePersistentDevice(deviceId: TrailblazeDeviceId) {
    val key = deviceId.instanceId
    // Cancel any in-progress driver creation latch so waiters don't block forever
    driverCreationLatches.remove(key)?.countDown()
    // Drain on-device UiAutomation cache BEFORE we drop the Maestro driver and (later) the
    // adb forward — otherwise the on-device server keeps a stale Instrumentation.mUiAutomation
    // handle that explodes with DeadObjectException on the next reconnect (the system_server-wedge pattern).
    // Best-effort: any failure (404 on old APK, 2s timeout on already-wedged server, network
    // drop) is logged and swallowed; teardown must not block on a remote that's likely already
    // gone. Skipped on non-Android because the on-device server only ships in the test APK.
    drainOnDeviceSessionBestEffort(deviceId)
    onDeviceRpcClients.evict(deviceId)
    // Synchronize on the same lock used by selectDevice() to prevent a race where
    // another thread creates a new connection between our remove and the lock cleanup.
    // We intentionally never remove from persistentDeviceLocks — they are tiny Any objects
    // and removing them would allow a concurrent selectDevice() to create a new lock,
    // bypassing mutual exclusion.
    val lock = persistentDeviceLocks.computeIfAbsent(key) { Any() }
    synchronized(lock) {
      // Released under the same lock that publishes the claim, and only once the driver it stands
      // for is actually gone. Under the lock, because a driver initialization already inside it
      // claims the device on its way out, so a release taken before the lock would be overtaken and
      // strand a claim for a driver this method then closes. After the close, because a claim is
      // meant to hold for exactly as long as its driver might still be alive; in a `finally` so a
      // throwing close doesn't strand it either.
      try {
        persistentDevices.remove(key)?.let { device ->
          try {
            (device as? MaestroConnectedDevice)?.getMaestroDriver()?.close()
          } catch (e: Exception) {
            Console.log("[MCP Bridge] Exception closing persistent device $key (already closed?): ${e.message}")
          }
        }
      } finally {
        trailblazeDeviceManager.hostDeviceSessionManager.releaseClaim(deviceId)
      }
    }
  }

  /**
   * Sends [DrainSessionRequest] to the on-device server so it can drop its cached
   * `Instrumentation.mUiAutomation` handle before the host tears down. Best-effort: any
   * failure (HTTP 404 from an older APK that lacks the handler, a 2s timeout from an
   * already-wedged server, or a network drop from a stale adb forward) is logged and
   * swallowed — the host must still proceed with teardown because the remote may already
   * be gone.
   *
   * Android-gated because the on-device RPC server only exists in the Trailblaze test APK;
   * iOS/Web have nothing to drain. Runs synchronously inside the existing `closePersistentDevice`
   * call (which is itself called off the request hot path) and is bounded by the request's
   * own [DrainSessionRequest.requestTimeoutMs] so the worst case is 2s of host-side wait.
   */
  private fun drainOnDeviceSessionBestEffort(deviceId: TrailblazeDeviceId) {
    if (deviceId.trailblazeDevicePlatform != TrailblazeDevicePlatform.ANDROID) return
    val rpcClient = onDeviceRpcClients.get(deviceId)
    try {
      runBlocking {
        when (val result = rpcClient.rpcCall(DrainSessionRequest(reason = "host_close_persistent_device"))) {
          is RpcResult.Success -> {
            Console.log(
              "[MCP Bridge] Drain RPC succeeded for ${deviceId.instanceId} " +
                "(uiAutomationCleared=${result.data.uiAutomationCleared})",
            )
            val leftPending = result.data.logUploadsLeftPending
            if (leftPending > 0) {
              Console.log(
                "⚠️ [MCP Bridge] ${deviceId.instanceId} was still uploading $leftPending log(s) when its session " +
                  "ended; the report may be missing the last action's screenshot or hierarchy.",
              )
            }
          }
          is RpcResult.Failure ->
            Console.log(
              "[MCP Bridge] Drain RPC failed for ${deviceId.instanceId} " +
                "(errorType=${result.errorType}, message=${result.message}) — continuing teardown",
            )
        }
      }
    } catch (t: Throwable) {
      Console.log(
        "[MCP Bridge] Drain RPC threw for ${deviceId.instanceId} " +
          "(${t::class.java.simpleName}: ${t.message}) — continuing teardown",
      )
    }
  }

  /**
   * Ensures the on-device agent is running for on-device driver types (ACCESSIBILITY, INSTRUMENTATION).
   *
   * This is the on-device counterpart to creating a persistent Maestro driver for HOST mode.
   * It installs the test APK, starts instrumentation, enables the accessibility service (if needed),
   * and verifies the RPC server is reachable.
   *
   * Uses the same latch/timeout pattern as HOST mode driver creation:
   * - Background thread does the setup
   * - Waits up to [ON_DEVICE_AGENT_TIMEOUT_SECONDS] for completion
   * - If still initializing, [getDriverConnectionStatus] reports progress
   *
   * Returns why the setup failed when this call ran it and it threw, else null. A null does not
   * mean ready: another caller's setup may still be running, or have failed.
   */
  private fun ensureOnDeviceAgentRunning(
    trailblazeDeviceId: TrailblazeDeviceId,
    driverType: TrailblazeDriverType?,
  ): String? {
    val key = trailblazeDeviceId.instanceId

    // Reuse existing latch if setup is already in progress
    val existingLatch = driverCreationLatches[key]
    if (existingLatch != null) {
      if (!existingLatch.await(ON_DEVICE_AGENT_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
        Console.log(
          "[MCP Bridge] On-device agent still initializing for $key " +
              "after ${ON_DEVICE_AGENT_TIMEOUT_SECONDS}s — continuing without it"
        )
      }
      return null
    }

    val latch = CountDownLatch(1)
    val raceLatch = driverCreationLatches.putIfAbsent(key, latch)
    if (raceLatch != null) {
      if (!raceLatch.await(ON_DEVICE_AGENT_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
        Console.log(
          "[MCP Bridge] On-device agent still initializing for $key " +
              "after ${ON_DEVICE_AGENT_TIMEOUT_SECONDS}s — continuing without it"
        )
      }
      return null
    }

    driverCreationStartTimes[key] = System.currentTimeMillis()
    var setupFailure: String? = null
    val agentThread = Thread {
      try {
        val appTarget = onDeviceAgentTargetApp(
          sessionTargetId = trailblazeDeviceManager.getTargetForActiveSession(trailblazeDeviceId),
          findTarget = trailblazeDeviceManager.availableAppTargets::findById,
          selectedTarget = trailblazeDeviceManager::getCurrentSelectedTargetApp,
        )
        // Through the shared resolver rather than a local ANDROID_TEST branch, so a driver added
        // to the RPC set later cannot silently land on the bundled runner here.
        val resolved =
          driverType?.let { appTarget?.getTrailblazeOnDeviceInstrumentationTargetForDriver(it) }
        val target = when {
          resolved != null -> resolved
          // Only ANDROID_TEST resolves to null, and its runner is the app's own build — so there
          // is nothing to fall back to. The outer catch logs this and the bridge continues
          // without an on-device agent.
          driverType == TrailblazeDriverType.ANDROID_TEST -> error(
            appTarget?.missingInProcessHarnessMessage()
              ?: "No target app is selected, so the ANDROID_TEST driver has no in-process test " +
              "harness to start.",
          )
          else -> TrailblazeOnDeviceInstrumentationTarget.DEFAULT_ANDROID_ON_DEVICE
        }

        Console.log("[MCP Bridge] Starting on-device agent for $key (driver=${driverType?.name})")

        // Connect + enable a11y. An IOException here is infra (ADB/install/instrumentation) that a
        // restart would just repeat — let it propagate to the outer catch instead of retrying.
        fun doConnectAndEnable(forceRestart: Boolean) {
          val connectStatus = runBlocking {
            HostAndroidDeviceConnectUtils.connectToInstrumentationAndInstallAppIfNotAvailable(
              sendProgressMessage = { Console.log("[MCP Bridge] [$key] $it") },
              deviceId = trailblazeDeviceId,
              trailblazeOnDeviceInstrumentationTarget = target,
              // The daemon's resolved HTTPS port — on a non-default port (TRAILBLAZE_PORT et al.)
              // the old defaulted value reversed tcp:52526 to a host port nothing listens on.
              httpsPort = trailblazeDeviceManager.settingsRepo.portManager.httpsPort,
              additionalInstrumentationArgs = trailblazeDeviceManager.onDeviceInstrumentationArgsProvider(),
              forceRestart = forceRestart,
              // The same `appTarget` this bridge resolved `target` from — an MCP session has no
              // trail config, so the selection IS this session's target. See
              // HostAndroidDeviceConnectUtils.planConnectForceStop.
              additionalForceStopTargets = appTarget?.allInstrumentationTargets().orEmpty().toSet(),
            )
          }
          // A connect that reports its own failure launched nothing, so the readiness probe below
          // can only time out and the restart retry would repeat the same failing step — turning
          // an error that names the fix (e.g. an uninstalled external test APK) into a generic
          // readiness timeout. Throw so the outer catch reports the actionable message.
          if (connectStatus is DeviceConnectionStatus.DeviceConnectionError) {
            throw TrailblazeException(
              (connectStatus as? DeviceConnectionStatus.DeviceConnectionError.ConnectionFailure)
                ?.errorMessage ?: connectStatus.statusText,
            )
          }
          if (AndroidAccessibilityServiceDrivers.includes(driverType)) {
            AccessibilityServiceSetupUtils.enableAccessibilityService(
              deviceId = trailblazeDeviceId,
              hostPackage = target.testAppId,
              sendProgressMessage = { Console.log("[MCP Bridge] [$key] $it") },
            )
          }
        }

        // Block until the device actually serves GetScreenState (proves the RPC listener is bound,
        // not merely that a PID exists).
        fun awaitReady(timeoutMs: Long) {
          runBlocking {
            onDeviceRpcClients.get(trailblazeDeviceId).waitForReady(
              timeoutMs = timeoutMs,
              requireAndroidAccessibilityService =
                AndroidAccessibilityServiceDrivers.includes(driverType),
            )
          }
        }

        val recoverFromPriorWedge = onDeviceRunnerRecovery.requiresRestart(trailblazeDeviceId)
        if (recoverFromPriorWedge) {
          Console.info(
            "[MCP Bridge] Recovering from a non-recoverable UiAutomation wedge on $key; " +
              "force-restarting the on-device runner before the next MCP action.",
          )
          onDeviceRpcClients.evict(trailblazeDeviceId)
        }

        doConnectAndEnable(forceRestart = recoverFromPriorWedge)
        try {
          // Fail-fast first probe: a healthy clean start serves in ~26s (install + launch), so 40s
          // detects a zombie quickly and leaves room for the full restart+reprobe under the MCP timeout.
          awaitReady(timeoutMs = INITIAL_READINESS_PROBE_MS)
        } catch (probeFailed: IOException) {
          // Process is alive (pidof) so connect reused it, but the RPC server is stuck/dead —
          // force-stop + reinstall + relaunch is the only thing that recovers a zombie. Retry once.
          Console.log("[MCP Bridge] On-device readiness probe failed for $key (${probeFailed.message}); force-restarting once")
          doConnectAndEnable(forceRestart = true)
          awaitReady(timeoutMs = RESTART_READINESS_PROBE_MS)
        }

        readyAgentGenerations.becameReady(key) {
          recordRunnerProcessForReadyAgent(onDeviceRunnerProcessIds, key, target)
          onDeviceAgentReady.add(key)
          stoppedOnDeviceRunners.clear(key)
        }
        if (recoverFromPriorWedge) {
          onDeviceRunnerRecovery.markRecovered(trailblazeDeviceId)
        }
        Console.log("[MCP Bridge] On-device agent ready for $key")
      } catch (e: Exception) {
        Console.log("[MCP Bridge] On-device agent setup failed for $key: ${e.message}")
        val reason = e.message ?: e::class.java.simpleName
        // Read by this function's caller after the latch: countDown/await orders the write.
        setupFailure = reason
        stoppedOnDeviceRunners.relaunchFailed(key, reason)
      } finally {
        latch.countDown()
        driverCreationLatches.remove(key)
        driverCreationStartTimes.remove(key)
      }
    }
    agentThread.name = "mcp-ondevice-init-$key"
    agentThread.isDaemon = true
    agentThread.start()

    if (!latch.await(ON_DEVICE_AGENT_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
      Console.log(
        "[MCP Bridge] On-device agent still initializing for $key " +
            "after ${ON_DEVICE_AGENT_TIMEOUT_SECONDS}s — continuing without it"
      )
    }
    return setupFailure
  }

  /**
   * Forget a ready on-device agent whose process is gone, so the next `connectToDevice` for this
   * serial takes the [ensureOnDeviceAgentRunning] path (install + launch) instead of trusting a
   * runner that no longer exists. The pooled RPC client is evicted with it: its socket points at
   * the dead process.
   *
   * Returns false, forgetting nothing, when the agent became ready again after [generation] was
   * read: the verdict was about the runner that relaunch replaced.
   */
  private fun markOnDeviceRunnerStopped(deviceId: TrailblazeDeviceId, runnerAppId: String, generation: Long): Boolean {
    val key = deviceId.instanceId
    val forgot = readyAgentGenerations.forgetIfStill(key, generation) {
      onDeviceAgentReady.remove(key)
      onDeviceRunnerProcessIds.remove(key)
      stoppedOnDeviceRunners.markStopped(key, runnerAppId)
      cachedScreenStates.remove(key)
      onDeviceRpcClients.evict(deviceId)
    }
    if (!forgot) Console.log("[MCP Bridge] On-device runner on $key relaunched while it was being checked; keeping the relaunch")
    return forgot
  }

  /** [startOnDeviceAgentIfNotReady] against this bridge's state for [deviceId]. */
  private fun startOnDeviceAgentBeforeRpc(deviceId: TrailblazeDeviceId, driverType: TrailblazeDriverType?): String? =
    startOnDeviceAgentIfNotReady(
      key = deviceId.instanceId,
      isReady = { deviceId.instanceId in onDeviceAgentReady },
      awaitingWedgeRestart = { onDeviceRunnerRecovery.requiresRestart(deviceId) },
      start = { ensureOnDeviceAgentRunning(deviceId, driverType) },
    )

  /**
   * Forgets a ready on-device agent whose runner no longer serves RPC, returning the runner
   * package, or null when there is no ready agent to vouch for or its server is still up. One adb
   * round-trip, and only when there is a ready self-instrumenting runner to check.
   *
   * The check is the RPC server's listening socket, not the runner's process: after a reboot the
   * process comes back for the accessibility service it hosts, with nothing listening — see
   * [AndroidHostAdbUtils.isOnDeviceRpcServerUp].
   */
  private fun forgetOnDeviceRunnerIfGone(
    deviceId: TrailblazeDeviceId,
    generation: Long = readyAgentGenerations.current(deviceId.instanceId),
  ): String? {
    val key = deviceId.instanceId
    val runnerAppId = deadRunnerUnderReadyAgent(key, onDeviceAgentReady, onDeviceRunnerProcessIds) {
      AndroidHostAdbUtils.isOnDeviceRpcServerUp(deviceId, it, deviceId.getTrailblazeOnDeviceSpecificPort())
    } ?: return null
    if (!markOnDeviceRunnerStopped(deviceId, runnerAppId, generation)) return null
    Console.log("[MCP Bridge] On-device runner $runnerAppId is not serving on $key; the next connect relaunches it")
    return runnerAppId
  }

  /** [forgetRunnerAfterTransportFailure] against this bridge's state for [deviceId]. */
  private fun forgetOnDeviceRunnerAfterTransportFailure(
    deviceId: TrailblazeDeviceId,
    failure: RpcResult.Failure,
  ): String? {
    val key = deviceId.instanceId
    // Read before the probe, which can outlast another call's relaunch.
    val generation = readyAgentGenerations.current(key)
    return forgetRunnerAfterTransportFailure(
      failure = failure,
      forgetIfGone = { forgetOnDeviceRunnerIfGone(deviceId, generation) },
      forgetUnverified = { probeFailure ->
        deadRunnerUnderReadyAgent(key, onDeviceAgentReady, onDeviceRunnerProcessIds) { false }
          ?.takeIf { markOnDeviceRunnerStopped(deviceId, it, generation) }
          ?.also {
            Console.log(
              "[MCP Bridge] Could not check on-device runner $it on $key after an RPC transport failure " +
                "(${probeFailure.message}); forgot it so the next RPC relaunches it",
            )
          }
      },
    )
  }

  init {
    HostIosDriverFactory.onDiscard(::forgetDiscardedIosDriver)
  }

  /**
   * Drops the persistent connection holding an iOS simulator's discarded driver (a reboot for a
   * language change), so later tools connect to the replacement runner rather than capture through
   * the closed driver, which [iosRunnerStatus] cannot tell apart once the new runner answers. A
   * host-native connection holds no such driver (it builds its device manager per call), so it
   * stays: native tools need it in the registry.
   */
  private fun forgetDiscardedIosDriver(instanceId: String) {
    val device = persistentDevices[instanceId] as? MaestroConnectedDevice ?: return
    if (device.trailblazeDeviceId.trailblazeDevicePlatform != TrailblazeDevicePlatform.IOS) return
    Console.log("[MCP Bridge] iOS driver on $instanceId was discarded; the next connect rebuilds it")
    cachedScreenStates.remove(instanceId)
    closePersistentDevice(device.trailblazeDeviceId)
    trailblazeDeviceManager.forgetActiveDriverForDevice(device.trailblazeDeviceId)
  }

  /**
   * [deviceId]'s stopped-runner status, dropping its persistent iOS driver first if the runner has
   * just been found dead, so the next connect builds a fresh one instead of reusing a driver every
   * call on which fails.
   */
  private fun iosRunnerStatus(deviceId: TrailblazeDeviceId): String? {
    val key = deviceId.instanceId
    val port = (persistentDevices[key] as? MaestroConnectedDevice)?.driverHostPort
    return stoppedIosRunners.check(
      deviceId = deviceId,
      persistentDriverPort = port,
    ) {
      Console.log("[MCP Bridge] iOS XCTest runner on $key stopped answering on port $port; the next connect rebuilds it")
      cachedScreenStates.remove(key)
      closePersistentDevice(deviceId)
      // A run that kept its driver between tool calls still holds this one, and the screen-state
      // fallback would hand it out again.
      trailblazeDeviceManager.forgetActiveDriverForDevice(deviceId)
    }
  }

  override fun releasePersistentDeviceConnection(deviceId: TrailblazeDeviceId) {
    stoppedIosRunners.clear(deviceId.instanceId)
    cachedScreenStates.remove(deviceId.instanceId)
    onDeviceAgentReady.remove(deviceId.instanceId)
    onDeviceRunnerProcessIds.remove(deviceId.instanceId)
    stoppedOnDeviceRunners.clear(deviceId.instanceId)
    driverCreationFailures.remove(deviceId.instanceId)
    // Per-session target overrides clean up on session end / cancel via
    // TrailblazeDeviceManager, so no extra cleanup needed here.
    closePersistentDevice(deviceId)
    Console.log("[MCP Bridge] Released persistent connection for device ${deviceId.instanceId}")
  }

  override suspend fun runYaml(
    yaml: String,
    startNewSession: Boolean,
  ): String = runYamlInternal(yaml, startNewSession)

  /**
   * Internal runYaml that supports an optional [onComplete] callback.
   * The public [runYaml] override delegates here (without onComplete).
   */
  private suspend fun runYamlInternal(
    yaml: String,
    startNewSession: Boolean,
    traceId: TraceId? = null,
    onComplete: ((TrailExecutionResult) -> Unit)? = null,
  ): String {
    val deviceId = assertDeviceIsSelected()

    // Held from before the session resolves until the runner has registered the run itself, so a
    // cast member forcing a new session meanwhile leaves this device on the session it runs in.
    val dispatching = trailblazeDeviceManager.beginRun(deviceId)
    val sessionResolution = try {
      trailblazeDeviceManager.getOrCreateSessionResolution(
        trailblazeDeviceId = deviceId,
        forceNewSession = startNewSession,
        sessionIdPrefix = "yaml",
        callerRun = dispatching,
      ).also { resolution ->
        // A borrower's call runs against the borrower's memory. This runner keeps its own, so
        // what a tool remembers here does not go back (see [LeasedCall]).
        val leased = LeasedCall.current()
        leased?.registerSecrets(resolution.sessionId)
        val (memorySeeds, sensitiveMemorySeeds) = leased?.memorySeeds() ?: (emptyMap<String, String>() to emptyMap())
        trailblazeDeviceManager.runYaml(
          yamlToRun = yaml,
          trailblazeDeviceId = deviceId,
          forceStopTargetApp = false,
          sendSessionStartLog = resolution.isNewSession,
          sendSessionEndLog = false,
          existingSessionId = resolution.sessionId,
          referrer = TrailblazeReferrer.MCP,
          traceId = traceId,
          initialMemorySeeds = memorySeeds,
          initialMemorySensitiveSeeds = sensitiveMemorySeeds,
          onComplete = onComplete,
          // A prompt or tool driving the device by hand, even one that opens a session, runs in the
          // language the device is already in; only a declared `locale:` changes it.
          keepDeviceLanguage = true,
        )
      }
    } finally {
      trailblazeDeviceManager.endRun(dispatching)
    }

    // Return the session ID used for this run so callers can monitor progress
    return sessionResolution.sessionId.value
  }

  override fun getCurrentlySelectedDeviceId(): TrailblazeDeviceId? {
    return getEffectiveDeviceId()
  }

  override suspend fun getCurrentScreenState(): ScreenState? {
    val trailblazeDeviceId = assertDeviceIsSelected()
    val key = trailblazeDeviceId.instanceId

    // Return cached state if available (from last tool execution)
    cachedScreenStates[key]?.let { return it }

    // Host-native iOS drivers (IOS_AXE today, ButtonHeist etc. tomorrow) expose screen state
    // polymorphically on their live connected device — which lives in THIS registry, not in
    // the device manager (its DeviceState holds summaries, not connections).
    (persistentDevices[key] as? xyz.block.trailblaze.host.devices.IosNativeConnectedDevice)?.let { device ->
      return device.screenState().also { cachedScreenStates[key] = it }
    }

    // Otherwise capture fresh state (creates a new session)
    return trailblazeDeviceManager.getCurrentScreenState(trailblazeDeviceId).also {
      if (it != null) cachedScreenStates[key] = it
    }
  }

  override fun getDirectScreenStateProvider(skipScreenshot: Boolean): ((ScreenshotScalingConfig) -> ScreenState)? {
    val deviceId = getEffectiveDeviceId() ?: return null
    val key = deviceId.instanceId

    if (isBorrowed(deviceId)) return { _ -> remoteScreenState(deviceId) }

    // Use persistent device connection if available (preferred - always ready)
    persistentDevices[key]?.let { device ->
      when (device) {
        is MaestroConnectedDevice -> {
          val driver = device.getMaestroDriver()
          return { scalingConfig ->
            HostMaestroDriverScreenState(
              maestroDriver = driver,
              screenshotScalingConfig = scalingConfig,
              skipScreenshot = skipScreenshot,
              trailblazeDeviceId = deviceId,
            )
          }
        }
        is IosNativeConnectedDevice -> {
          return { _ -> device.screenState() }
        }
      }
    }

    // If driver creation is in progress, wait for it rather than returning null.
    // This handles the common case where device(action=ANDROID) returned before the
    // Maestro driver was ready, and now blaze/ask/verify needs it.
    driverCreationLatches[key]?.let { latch ->
      Console.log("[MCP Bridge] Waiting for persistent device driver for $key...")
      if (latch.await(DRIVER_READY_WAIT_SECONDS, TimeUnit.SECONDS)) {
        // Driver creation finished — check if it succeeded
        persistentDevices[key]?.let { device ->
          Console.log("[MCP Bridge] Persistent device driver ready for $key")
          when (device) {
            is MaestroConnectedDevice -> {
              val driver = device.getMaestroDriver()
              return { scalingConfig ->
                HostMaestroDriverScreenState(
                  maestroDriver = driver,
                  screenshotScalingConfig = scalingConfig,
                  skipScreenshot = skipScreenshot,
                  trailblazeDeviceId = deviceId,
                )
              }
            }
            is IosNativeConnectedDevice -> {
              return { _ -> device.screenState() }
            }
          }
        }
        // Driver creation finished but failed (createPersistentDevice returned null)
        Console.log("[MCP Bridge] Persistent device driver creation failed for $key")
      } else {
        Console.log("[MCP Bridge] Timed out waiting for persistent device driver for $key")
      }
    }

    // WEB: COMPOSE uses its own RPC server; Playwright uses the cached test.
    if (deviceId.trailblazeDevicePlatform == TrailblazeDevicePlatform.WEB) {
      val driverType = trailblazeDeviceManager.getDeviceState(deviceId)?.device?.trailblazeDriverType
      if (driverType == TrailblazeDriverType.COMPOSE) {
        return getComposeScreenStateProvider()
      }
      return getPlaywrightScreenStateProvider(deviceId)
    }

    // Fallback: use active driver from device manager (only available during YAML execution)
    val driver = trailblazeDeviceManager.getActiveDriverForDevice(deviceId) ?: return null

    return { scalingConfig ->
      HostMaestroDriverScreenState(
        maestroDriver = driver,
        screenshotScalingConfig = scalingConfig,
        trailblazeDeviceId = deviceId,
      )
    }
  }

  /**
   * Returns a screen state provider backed by the cached [BasePlaywrightNativeTest] for the
   * given WEB device, or null if no test is cached yet (e.g. before the first blaze call).
   *
   * No dispatch wrapper here: `getScreenState()` self-bridges onto the Playwright thread via
   * `onPlaywrightThread`, which runs inline when already on-thread. A plain
   * `runBlocking(playwrightDispatcher)` at this call site would deadlock if the provider were
   * ever invoked from the Playwright thread itself — the exact case the bridge exists for.
   */
  private fun getPlaywrightScreenStateProvider(
    deviceId: TrailblazeDeviceId,
  ): ((ScreenshotScalingConfig) -> ScreenState)? {
    val test = trailblazeDeviceManager.getActivePlaywrightNativeTest(deviceId) ?: return null
    return { _ -> test.browserManager.getScreenState() }
  }

  /**
   * Checks if the currently selected device is using on-device instrumentation.
   */
  override fun isOnDeviceInstrumentation(): Boolean {
    val deviceId = getEffectiveDeviceId() ?: return false
    // Whatever the lender runs it with, nothing here talks to the device directly.
    if (isBorrowed(deviceId)) return false
    // Use the CONFIGURED driver type, not the device state's driver type.
    // The device state map is keyed by TrailblazeDeviceId (instanceId + platform) which
    // doesn't include driver type, so all three Android driver variants map to the same key
    // and the last one (HOST) overwrites the others. The configured driver type from settings
    // is the source of truth for which driver mode is active.
    val driverType = getConfiguredDriverType(deviceId.trailblazeDevicePlatform)
      ?: return false
    return driverType.platform == TrailblazeDevicePlatform.ANDROID && !driverType.requiresHost
  }

  override fun getDriverConnectionStatus(deviceId: TrailblazeDeviceId?): String? {
    val id = deviceId ?: getEffectiveDeviceId() ?: return null
    val key = id.instanceId
    // Its lender reports any trouble with it on the call that meets it.
    if (isBorrowed(id)) return null

    // Session-scoped INFO uses this status to decide whether an Android association is safe to
    // reuse without full device discovery. Querying adb's host:devices service checks the exact
    // serial in one local round-trip and does not touch CoreSimulator. Cached driver/agent maps can
    // outlive a disconnected emulator, so they are not sufficient as a liveness signal.
    if (id.trailblazeDevicePlatform == TrailblazeDevicePlatform.ANDROID) {
      androidDisconnectStatus(id, AndroidHostAdbUtils.listConnectedAdbDevices())?.let { return it }
      // The serial is attached, but the agent process the ready flag stands for may be gone.
      // Without this a dead runner reads as "ready", every screen read fails, and the tools fall
      // back to the generic "No device connected" text. Reported until the runner is back, so the
      // CLI's reuse probe keeps sending it down the reconnect path.
      forgetOnDeviceRunnerIfGone(id)
      // While a relaunch is running, the in-progress status below is the accurate one.
      if (!driverCreationLatches.containsKey(key)) {
        stoppedOnDeviceRunners.status(id)?.let { return it }
      }
    }

    // Same gap on iOS: a persistent driver reads as ready after its runner is killed.
    if (id.trailblazeDevicePlatform == TrailblazeDevicePlatform.IOS) {
      iosRunnerStatus(id)?.let { return it }
    }

    // WEB: check Playwright browser initialization state separately from Maestro drivers.
    if (id.trailblazeDevicePlatform == TrailblazeDevicePlatform.WEB) {
      // Ready — test is cached, nothing more to report.
      if (trailblazeDeviceManager.getActivePlaywrightNativeTest(id) != null) return null
      // Initialization is in progress or failed.
      // Failure from a previous attempt — report it until the user retries.
      webInitErrors[key]?.let {
        return "Playwright browser installation failed: $it"
      }
      val job = webInitJobs[key]
      if (job != null) {
        val elapsedSeconds = (System.currentTimeMillis() - job.startTimeMs) / 1000
        return buildString {
          append("Playwright browser installing (${elapsedSeconds}s elapsed")
          // Downloads are sequential: Playwright driver (~7MB) then Chromium (~150MB).
          // Chromium install subprocess times out at 15 minutes.
          if (elapsedSeconds < 900) append(", timeout in ${900 - elapsedSeconds}s")
          append("): ${job.progressMessage}")
        }
      }
      return null
    }

    // Driver is ready — no status to report (HOST persistent driver or on-device agent)
    if (persistentDevices.containsKey(key) || onDeviceAgentReady.contains(key)) return null

    // Driver creation is in progress — report elapsed time
    val startTime = driverCreationStartTimes[key]
    if (startTime != null && driverCreationLatches.containsKey(key)) {
      val elapsedSeconds = (System.currentTimeMillis() - startTime) / 1000
      return "Device driver is still initializing (${elapsedSeconds}s elapsed). Try again shortly."
    }

    // Driver creation failed — report the error so the LLM doesn't retry device()
    driverCreationFailures[key]?.let { return it }

    return null
  }

  /**
   * Gets the driver type for the currently selected device.
   * Prefers the actual device state driver type (handles COMPOSE vs PLAYWRIGHT_NATIVE
   * distinction) over the configured driver type from settings.
   */
  override fun getDriverType(): TrailblazeDriverType? {
    val deviceId = getEffectiveDeviceId() ?: return null
    return trailblazeDeviceManager.getDeviceState(deviceId)?.device?.trailblazeDriverType
      ?: getConfiguredDriverType(deviceId.trailblazeDevicePlatform)
  }

  private fun isBorrowed(deviceId: TrailblazeDeviceId): Boolean =
    trailblazeDeviceManager.remoteDevicePools.isRemote(deviceId)

  private fun remoteScreenState(deviceId: TrailblazeDeviceId): ScreenState =
    trailblazeDeviceManager.remoteDevicePools.call(
      deviceId,
      RemoteDeviceCall(deviceId.toFullyQualifiedDeviceId(), RemoteDeviceCall.Op.SCREEN_STATE),
    ).screenState?.toScreenState() ?: error("${deviceId.toFullyQualifiedDeviceId()}'s lender sent no screen state")

  private fun remoteInstalledAppIds(deviceId: TrailblazeDeviceId): Set<String> =
    trailblazeDeviceManager.remoteDevicePools.call(
      deviceId,
      RemoteDeviceCall(deviceId.toFullyQualifiedDeviceId(), RemoteDeviceCall.Op.INSTALLED_APPS),
    ).installedAppIds.orEmpty()

  /** Throws on a failed tool, as every other route here does. */
  private suspend fun executeOnLender(tool: TrailblazeTool, deviceId: TrailblazeDeviceId): TrailblazeToolResult {
    val reply = withContext(Dispatchers.IO) {
      trailblazeDeviceManager.remoteDevicePools.call(
        deviceId,
        RemoteDeviceCall(
          device = deviceId.toFullyQualifiedDeviceId(),
          op = RemoteDeviceCall.Op.RUN_TOOL,
          toolYaml = createTrailblazeYaml().encodeTools(listOf(fromTrailblazeTool(tool))),
          // The session's target, as a borrowed trail run sends it, so the lender runs the tool
          // under it rather than under its own default.
          target = getSessionTargetAppIdForDevice(deviceId),
        ),
      )
    }
    val result = reply.toolResult?.toToolResult()
      ?: error("${deviceId.toFullyQualifiedDeviceId()}'s lender sent no tool result")
    if (result is TrailblazeToolResult.Error) error(result.errorMessage)
    return result
  }

  /**
   * Returns a screen state provider that fetches from the Compose RPC server.
   * This is used when the selected device is a COMPOSE driver.
   */
  private fun getComposeScreenStateProvider(): ((ScreenshotScalingConfig) -> ScreenState)? {
    return { _ ->
      ComposeRpcScreenStateAdapter(fetchComposeScreenState())
    }
  }

  /**
   * Fetches the current screen state from the Compose RPC server synchronously.
   */
  private fun fetchComposeScreenState(): ComposeGetScreenStateResponse {
    val httpUtils = HttpRequestUtils("http://localhost:${TrailblazeDevicePort.COMPOSE_DEFAULT_RPC_PORT}")
    return try {
      val json = runBlocking { httpUtils.postRequest("/rpc/GetScreenStateRequest", "{}") }
      TrailblazeJsonInstance.decodeFromString(json)
    } finally {
      httpUtils.close()
    }
  }

  /** Executes a COMPOSE tool by forwarding it to the Compose RPC server. */
  private suspend fun executeComposeToolViaRpc(tool: TrailblazeTool): String {
    val httpUtils = HttpRequestUtils("http://localhost:${TrailblazeDevicePort.COMPOSE_DEFAULT_RPC_PORT}")
    return try {
      val request = ComposeExecuteToolsRequest(tools = listOf(tool))
      val json = TrailblazeJsonInstance.encodeToString(request)
      httpUtils.postRequest("/rpc/ExecuteToolsRequest", json)
    } finally {
      httpUtils.close()
    }
  }

  /**
   * The tool list to hand the inner agent instead of its own, or null to leave it alone.
   *
   * Resolves the driver through [getDriverType] like every other hook here. It previously read the
   * device state directly and so answered null where [getDriverType] would have fallen back to the
   * platform's configured driver — the two hooks could disagree about the same session.
   */
  override fun getInnerAgentToolClasses(): Set<KClass<out TrailblazeTool>>? =
    McpDriverToolSurfaces.innerAgentOverride(
      driverType = getDriverType(),
      descriptors = trailblazeDeviceManager.hostDriverDescriptors,
    )

  override fun getInnerAgentBuiltInToolClasses(): Set<KClass<out TrailblazeTool>> =
    McpDriverToolSurfaces.builtInToolClasses(
      driverType = getDriverType(),
      descriptors = trailblazeDeviceManager.hostDriverDescriptors,
    )

  /**
   * Gets screen state via RPC for on-device instrumentation mode.
   * This calls the GetScreenStateRequest endpoint on the on-device agent.
   *
   * @param includeScreenshot Whether to include screenshot bytes
   * @param screenshotScalingConfig Configuration for scaling/compressing screenshots on-device
   * @return GetScreenStateResponse on success, null on failure
   */
  override suspend fun getScreenStateViaRpc(
    includeScreenshot: Boolean,
    screenshotScalingConfig: ScreenshotScalingConfig,
    includeAnnotatedScreenshot: Boolean,
    includeAllElements: Boolean,
  ): GetScreenStateResponse? = getScreenStateViaRpc(
    includeScreenshot = includeScreenshot,
    screenshotScalingConfig = screenshotScalingConfig,
    includeAnnotatedScreenshot = includeAnnotatedScreenshot,
    includeAllElements = includeAllElements,
    onFailure = { Console.log("[getScreenStateViaRpc] $it") },
  )

  /** [getScreenStateViaRpc], passing why it returned null to [onFailure] when the device was reachable. */
  private suspend fun getScreenStateViaRpc(
    includeScreenshot: Boolean,
    screenshotScalingConfig: ScreenshotScalingConfig,
    includeAnnotatedScreenshot: Boolean,
    includeAllElements: Boolean,
    onFailure: (String) -> Unit,
  ): GetScreenStateResponse? {
    val deviceId = getEffectiveDeviceId() ?: return null

    if (!isOnDeviceInstrumentation()) {
      return null
    }
    startOnDeviceAgentBeforeRpc(deviceId, getConfiguredDriverType(deviceId.trailblazeDevicePlatform))?.let {
      onFailure(it)
      return null
    }

    val request = GetScreenStateRequest(
      includeScreenshot = includeScreenshot,
      screenshotMaxDimension1 = screenshotScalingConfig.maxDimension1,
      screenshotMaxDimension2 = screenshotScalingConfig.maxDimension2,
      screenshotImageFormat = screenshotScalingConfig.imageFormat,
      screenshotCompressionQuality = screenshotScalingConfig.compressionQuality,
      includeAnnotatedScreenshot = includeAnnotatedScreenshot,
      includeAllElements = includeAllElements,
    )

    val rpc = rpcToReadyAgent(onDeviceRpcClients.get(deviceId), request) {
      forgetOnDeviceRunnerAfterTransportFailure(deviceId, it)
    }
    return when (val result = rpc.result) {
      is RpcResult.Success -> result.data
      is RpcResult.Failure -> {
        onFailure(result.message)
        null
      }
    }
  }

  override suspend fun getAvailableDevices(): Set<TrailblazeConnectedDeviceSummary> {
    // Load all devices (unfiltered) — the UI-level targetDeviceFilter may not work correctly
    // in headless/MCP mode (e.g., testingEnvironment=null skips Playwright, but MCP always
    // needs to offer web). Instead, deduplicate here using the configured driver type per platform.
    val allDevices = trailblazeDeviceManager.loadDevicesSuspend(applyDriverFilter = false)
    return allDevices
      .groupBy { it.instanceId to it.platform }
      .map { (_, variants) -> configuredVariant(variants, ::getConfiguredDriverType) }
      .toSet()
  }

  /**
   * Answered from the last device scan when it saw the device, so a tool call on a bound device
   * doesn't rescan every attached device to learn a driver it already knows.
   */
  override suspend fun getDeviceDriverType(trailblazeDeviceId: TrailblazeDeviceId): TrailblazeDriverType? =
    rememberedDriverType(
      trailblazeDeviceId,
      remembered = trailblazeDeviceManager.lastScannedDevices(),
      scan = { trailblazeDeviceManager.loadDevicesSuspend(applyDriverFilter = false) },
      configuredDriverType = ::getConfiguredDriverType,
    )

  override suspend fun getInstalledAppIds(): Set<String> {
    val trailblazeDeviceId = assertDeviceIsSelected()
    // On-demand probe: discovery no longer populates the inventory flows eagerly (OSS issue
    // block/trailblaze#216), and a fresh probe also reflects apps installed/removed since the
    // last enumeration. Version info is skipped — every consumer of this method reads only the
    // ID set, and this is called per agent `launchApp`, where an iOS version fan-out would be
    // one extra `simctl listapps` per relevant target on every launch.
    //
    // A failed probe throws rather than returning empty: callers gate on membership (most
    // sharply `launchApp` validation, which rejects a launch non-recoverably when the app isn't
    // in this set), so a wedged `simctl listapps` must not read as an authoritative "0 apps
    // installed". Every caller either treats the throw as best-effort-validation-unavailable or
    // surfaces the error, both of which beat a confident wrong answer.
    return trailblazeDeviceManager.refreshAppInventory(trailblazeDeviceId, includeVersionInfo = false)
      ?: throw DeviceAppProbeFailedException(trailblazeDeviceId)
  }

  /**
   * Rendering wrapper over [executeTrailblazeToolForResult] — the typed method owns the routing.
   *
   * Every branch bakes its own acknowledgement into the result's message (see
   * [toolResultWithFallbackMessage]), so this renders to the same string each branch used to
   * return directly. The generic fallback below is therefore unreachable in practice; it exists
   * so a future branch that forgets its acknowledgement degrades to a sensible line rather than
   * an empty one.
   */
  override suspend fun executeTrailblazeTool(
    tool: TrailblazeTool,
    blocking: Boolean,
    traceId: TraceId?,
  ): String = when (val result = executeTrailblazeToolForResult(tool, blocking, traceId)) {
    is TrailblazeToolResult.Success -> renderToolResultOutput(
      message = result.message,
      structuredContent = result.structuredContent,
      fallback = "Executed ${tool::class.simpleName}",
    )
    // Unreachable today: every branch throws on failure rather than returning a typed Error.
    // Kept so a branch that starts returning one surfaces it as a failure, not as tool output.
    is TrailblazeToolResult.Error -> error(result.errorMessage)
  }

  override suspend fun executeTrailblazeToolForResult(
    tool: TrailblazeTool,
    blocking: Boolean,
    traceId: TraceId?,
  ): TrailblazeToolResult {
    val trailblazeDeviceId = assertDeviceIsSelected()
    // Registered as a run for the length of the call: most routes below act on the device without
    // going through the runner, and a cast member forcing a new session meanwhile must not take
    // this device off the session the call is logging into (see TrailblazeDeviceManager.beginRun).
    val call = trailblazeDeviceManager.beginRun(trailblazeDeviceId)
    return try {
      executeTrailblazeToolOnDevice(tool, trailblazeDeviceId, blocking, traceId)
    } finally {
      trailblazeDeviceManager.endRun(call)
    }
  }

  private suspend fun executeTrailblazeToolOnDevice(
    tool: TrailblazeTool,
    trailblazeDeviceId: TrailblazeDeviceId,
    blocking: Boolean,
    traceId: TraceId?,
  ): TrailblazeToolResult {
    // A `DelegatingTrailblazeTool` flagged `requiresHost` MUST expand host-side before any
    // per-child dispatch. The default RPC path below ships the whole delegating-tool object to
    // the device, which has no registration for a host-only tool and answers "Unknown tool".
    //
    // Runs BEFORE the `trailblazeToolExecutor` short-circuit so custom executors (test
    // fixtures, OSS desktop callers) ALSO receive expanded primitives instead of the
    // delegating wrapper. The host-expansion is a correctness contract, not an optional
    // behavior — the test path needs the same shape as production.
    //
    // Expansion semantics: call `toExecutableTrailblazeTools(context)` to flatten the
    // composition into a list of primitives, then recurse `executeTrailblazeTool(child)`
    // for each — so per-child routing kicks in. Maestro primitives (`back`, `inputText`,
    // etc.) take the device RPC path; nested host-only children take the local path. The
    // delegating tool's `requiresHostInstance()` is the gate.
    //
    // HOST_LOCAL is the same guard the trail-run agents apply before their own RPC fallback —
    // see [resolveToolDispatchRoute]. Without it a scripted / subprocess / `requiresHost` tool
    // reaching this method was shipped to the device, which has no registration for it and
    // answers "Unknown tool", even though the identical tool dispatches fine inside a trail.
    when (resolveToolDispatchRoute(tool)) {
      ToolDispatchRoute.HOST_EXPAND ->
        return expandDelegatingToolAndDispatch(
          tool = tool as DelegatingTrailblazeTool,
          trailblazeDeviceId = trailblazeDeviceId,
          blocking = blocking,
          traceId = traceId,
        )
      ToolDispatchRoute.HOST_LOCAL ->
        return executeHostLocalToolOnDaemon(
          tool = tool as ExecutableTrailblazeTool,
          trailblazeDeviceId = trailblazeDeviceId,
          traceId = traceId,
        )
      ToolDispatchRoute.DEVICE -> Unit
    }

    // A borrowed device runs the tool on its lender, with the lender's driver.
    if (isBorrowed(trailblazeDeviceId)) {
      val result = ToolCallHistory.recordExecution(historySessionId(trailblazeDeviceId), tool) {
        executeOnLender(tool, trailblazeDeviceId)
      }
      cachedScreenStates.remove(trailblazeDeviceId.instanceId)
      return result
    }

    // Use custom executor if provided, otherwise convert to YAML and run
    if (trailblazeToolExecutor != null) {
      cachedScreenStates.remove(trailblazeDeviceId.instanceId)
      // String-only seam (test fixtures, OSS desktop callers) — nothing typed to preserve.
      return TrailblazeToolResult.Success(
        message = trailblazeToolExecutor.invoke(tool, trailblazeDeviceId),
      )
    }

    // Default implementation: convert tool to YAML and run via runYaml()
    Console.log("Executing TrailblazeTool via YAML conversion: ${tool::class.simpleName}")

    // Single-tool dispatch encodes a bare tool-wrapper envelope (`- <toolName>:`), decoded by the
    // host runners via decodeTrailOrToolEnvelope → decodeTools — never the legacy list-shape trail
    // parser. Same resulting trail item (one ToolTrailItem) the old `- tools:` synthesis produced.
    val yaml = createTrailblazeYaml().encodeTools(listOf(fromTrailblazeTool(tool)))

    val secrets = (tool as? SensitiveValuesTrailblazeTool)?.sensitiveValues.orEmpty()
    Console.log("Generated YAML:\n${yamlWithSecretsMasked(yaml, secrets)}")

    // For Compose driver, send the tool directly to the Compose RPC server.
    if (trailblazeDeviceManager.getDeviceState(trailblazeDeviceId)?.device?.trailblazeDriverType == TrailblazeDriverType.COMPOSE) {
      val result = ToolCallHistory.recordExecution(historySessionId(trailblazeDeviceId), tool) {
        composeRpcToolResult(executeComposeToolViaRpc(tool))
      }
      cachedScreenStates.remove(trailblazeDeviceId.instanceId)
      return result
    }

    // Host-native iOS drivers (e.g. IOS_AXE): dispatch through the driver's IosDeviceManager.
    // Skips the Maestro/XCUITest yaml runner path entirely. The same IosDriverTrailblazeAgent
    // class is also wired into the host-test-rule path (BaseHostTrailblazeTest / `trailblaze
    // run --driver IOS_AXE`), which gets real session logging that this one-shot MCP path
    // still doesn't (see warnIosNativeSessionLoggingGapOnce below).
    if (trailblazeDeviceManager.getDeviceState(trailblazeDeviceId)?.device?.trailblazeDriverType?.hostNativeSimulatorDriver == true) {
      // That driver's agent runs the tool without the dispatch loop that records calls. The record
      // diffs the memory the tool runs against, so both get the same one: a borrower's, for its call.
      val leased = LeasedCall.current()
      leased?.registerSecrets(historySessionId(trailblazeDeviceId))
      val toolMemory = leased?.memory ?: AgentMemory()
      val result = ToolCallHistory.recordExecution(historySessionId(trailblazeDeviceId), tool, memory = toolMemory) {
        executeToolViaIosNativeDriver(tool, trailblazeDeviceId, toolMemory)
      }
      cachedScreenStates.remove(trailblazeDeviceId.instanceId)
      return result
    }

    // For on-device drivers, send the YAML directly via RPC and wait for completion.
    // The standard runYaml() path is fire-and-forget (launches a coroutine and returns
    // as soon as the session is created), so tool actions like taps return "executed"
    // before the on-device agent actually performs them.
    if (isOnDeviceInstrumentation()) {
      // On-device RPC dispatch sends a bare tool-wrapper envelope (`- <toolName>:`), decoded on
      // the device via decodeTrailOrToolEnvelope → decodeTools — never the legacy list-shape trail
      // parser. (The host/Maestro path below keeps the trail-item `yaml` it decodes host-side.)
      val toolEnvelopeYaml = createTrailblazeYaml().encodeTools(listOf(fromTrailblazeTool(tool)))
      // A lock does not hold on an open foldable emulator, so its sensor is tilted to match first.
      withContext(Dispatchers.IO) { EmulatorFold.tiltFor(tool, trailblazeDeviceId) }
      // The device records the call in its own history; this is the host's record of it, so a host
      // script that sent it here sees it among its calls. The session is resolved first, so the
      // call that creates it is recorded in it rather than under the per-device fallback. The
      // daemon keeps no memory between direct calls, so [deviceMemory] only collects what the
      // device changed, for that record; a borrower's call brings the borrower's memory instead.
      val driverType = getConfiguredDriverType(trailblazeDeviceId.trailblazeDevicePlatform)
      val sessionResolution = openOnDeviceSession(trailblazeDeviceId, driverType)
      val leased = LeasedCall.current()
      leased?.registerSecrets(sessionResolution.sessionId)
      val deviceMemory = leased?.memory ?: AgentMemory()
      val result = ToolCallHistory.recordExecution(sessionResolution.sessionId, tool, memory = deviceMemory) {
        executeToolViaRpc(tool, trailblazeDeviceId, toolEnvelopeYaml, driverType, sessionResolution, traceId, deviceMemory)
      }
      cachedScreenStates.remove(trailblazeDeviceId.instanceId)
      return result
    }

    // HOST driver path: clear cache since screen will change
    cachedScreenStates.remove(trailblazeDeviceId.instanceId)

    if (blocking) {
      // Blocking mode: suspend until the Maestro YAML execution finishes.
      // Uses CompletableDeferred bridged to the DesktopYamlRunner's onComplete callback.
      val completion = CompletableDeferred<TrailExecutionResult>()
      runYamlInternal(
        yaml = yaml,
        startNewSession = false,
        traceId = traceId,
        onComplete = { completion.complete(it) },
      )
      val executionResult = withTimeout(300.seconds) { completion.await() }
      // Surface the tool's own result (structured content, else message) so a read-oriented tool
      // run via `trailblaze tool` on a host/Maestro device shows its payload — matching the
      // on-device-RPC, host-local web, and iOS-AXE branches. Falls back to the generic
      // acknowledgement for action tools that emit no payload; Failed / Cancelled throw.
      return executionResultToToolResult(
        result = executionResult,
        fallback = "Executed ${tool::class.simpleName} on device ${trailblazeDeviceId.instanceId}",
      )
    }

    val sessionId = runYamlInternal(yaml, startNewSession = false, traceId = traceId)
    // Fire-and-forget: the run outcome isn't known yet, so there is no payload to carry.
    return TrailblazeToolResult.Success(
      message = "Executed ${tool::class.simpleName} on device ${trailblazeDeviceId.instanceId} (session: $sessionId)",
    )
  }

  override fun initialLocale(deviceId: TrailblazeDeviceId): String? =
    DeviceLocaleConfigurator.appliedLocale(deviceId)

  override suspend fun executeHostLocalTool(
    tool: TrailblazeTool,
    toolRepo: TrailblazeToolRepo,
    traceId: TraceId?,
  ): String? = executeHostLocalToolForResult(tool, toolRepo, traceId)?.let {
    renderToolResultOutput(
      message = it.message,
      structuredContent = it.structuredContent,
      fallback = "Executed ${tool::class.simpleName}",
    )
  }

  /**
   * Typed twin of [executeHostLocalTool], holding the driver routing so the seam's `String?`
   * return doesn't flatten a payload on the way to a nested caller.
   *
   * [executeHostLocalTool] itself stays `String?` because its other call sites (the four in
   * #4752) all surface a string; widening that seam is that issue's job. Nested dispatch inside
   * this bridge calls this method instead, so a web composite composing another web composite
   * keeps its typed result — the same guarantee the mobile branches now give.
   *
   * `null` keeps its existing meaning: this driver has no host-local replacement for the tool.
   */
  private suspend fun executeHostLocalToolForResult(
    tool: TrailblazeTool,
    toolRepo: TrailblazeToolRepo,
    traceId: TraceId?,
  ): TrailblazeToolResult.Success? {
    if (tool !is HostLocalExecutableTrailblazeTool) return null
    val deviceId = getEffectiveDeviceId() ?: return null
    // A borrowed browser lives on its lender, so the generic host context, reading the lender's
    // screen, runs the tool instead of this machine's Playwright agent.
    if (isBorrowed(deviceId)) return null
    return when (getDriverType()) {
      TrailblazeDriverType.PLAYWRIGHT_NATIVE,
      TrailblazeDriverType.PLAYWRIGHT_ELECTRON -> executeHostLocalPlaywrightTool(
        tool = tool,
        toolRepo = toolRepo,
        deviceId = deviceId,
        traceId = traceId,
      )
      else -> null
    }
  }

  /**
   * Runs a [ToolDispatchRoute.HOST_LOCAL] tool on the daemon JVM.
   *
   * Playwright keeps its existing dispatch: [executeHostLocalTool] hands the tool to the
   * browser-bound agent, which carries the live page and screen state. Every other driver runs
   * the tool directly against a context built here.
   *
   * Nested framework calls a scripted tool makes (`ctx.tools.<name>(...)`) go back through
   * [executeTrailblazeToolForResult], so they re-enter this router and land on the device or the
   * host according to their own routing — which is what lets e.g. a staging-seeding tool compose
   * a host-side session resolver while a tap in the same handler still reaches the device. The
   * typed method, not [executeTrailblazeTool]: a nested tool's `structuredContent` has to reach
   * the caller as a value, not as its JSON rendering (#6653).
   *
   * ### What the context carries, and why each piece is load-bearing
   *
   * On a HOST/Maestro driver a `requiresHost = true` tool used to reach `MaestroTrailblazeAgent`
   * through [runYamlInternal] and run against that agent's fully-wired `buildExecutionContext`.
   * This method now intercepts that, so it has to carry the same signals or the reroute would be
   * a regression rather than a fix:
   *
   *  - **[TrailblazeToolExecutionContext.appId]** — `assertWaypoint` feeds it to
   *    `TargetTemplateContext`, and the matcher fail-closes templated selectors when it's
   *    missing, so a waypoint using `{{target.appId}}` would start failing without it.
   *  - **[TrailblazeToolExecutionContext.toolRepo]** — `invokeFrameworkTool` errors out when it's
   *    null, so a Kotlin tool composing other framework tools would throw here while working
   *    inside a trail. Same host-vs-device parity this method exists to close, on the
   *    composition axis.
   *  - **[TrailblazeToolExecutionContext.trailblazeLogger]** — a real emitter keeps the tool's own
   *    log output (screen states, verification diagnostics) in the session directory and therefore
   *    in the report.
   *  - **[TrailblazeToolExecutionContext.screenStateProvider]** — host-local verification tools
   *    poll the live screen through it; see [hostLocalScreenStateProvider] for why the on-device
   *    drivers need their own source.
   *
   * Memory is deliberately a fresh [AgentMemory]: a one-shot dispatch has no run to inherit from,
   * which is what the [runYamlInternal] path gave it too (a new run, a new memory).
   */
  private suspend fun executeHostLocalToolOnDaemon(
    tool: ExecutableTrailblazeTool,
    trailblazeDeviceId: TrailblazeDeviceId,
    traceId: TraceId?,
  ): TrailblazeToolResult.Success {
    val driverType = getDriverType()
      ?: getConfiguredDriverType(trailblazeDeviceId.trailblazeDevicePlatform)
      ?: TrailblazeDriverType.DEFAULT_ANDROID
    // One repo for both the Playwright agent below and the context's `toolRepo`.
    val toolRepo = TrailblazeToolRepo.withDynamicToolSets(
      customToolClasses = TrailblazeToolSet.NonLlmTrailblazeTools,
      driverType = driverType,
    )

    // Driver-specific host-local dispatch (Playwright today) wins when it claims the tool;
    // it returns null for every driver that has no such path.
    if (tool is HostLocalExecutableTrailblazeTool) {
      executeHostLocalToolForResult(tool = tool, toolRepo = toolRepo, traceId = traceId)
        ?.let { return it }
    }

    val toolLabel = (tool as? HostLocalExecutableTrailblazeTool)?.advertisedToolName
      ?: tool::class.simpleName
      ?: "tool"
    Console.log("[executeTrailblazeTool] Executing '$toolLabel' on the host JVM (driver=$driverType)")

    val session = TrailblazeSession(sessionId = historySessionId(trailblazeDeviceId), startTime = Clock.System.now())
    // Scripted tools read `ctx.target.{id, appIds}` off this; a null hands a target-scoped tool
    // `ctx.target === undefined`, diverging from the trail-run path. Resolved through the
    // per-device session override so `trailblaze tool --target <id>` is honored.
    val resolvedTarget = getSessionTargetAppIdForDevice(trailblazeDeviceId)
      ?.let { trailblazeDeviceManager.availableAppTargets.findById(it) }
      ?.let { ResolvedTarget(target = it, deviceId = trailblazeDeviceId) }
    // One trace id for this dispatch AND everything nested under it: passing the original
    // nullable `traceId` down would let each nested dispatch mint its own, scattering one
    // logical tool call across the report.
    val effectiveTraceId = traceId ?: TraceId.generate(origin = TraceId.Companion.TraceOrigin.MCP)
    val context = buildHostLocalToolContext(
      deviceInfo = hostLocalDeviceInfoForDevice(trailblazeDeviceId, driverType),
      session = session,
      traceId = effectiveTraceId,
      screenStateProvider = hostLocalScreenStateProvider(trailblazeDeviceId),
      trailblazeLogger = hostLocalTrailblazeLogger(),
      resolvedTarget = resolvedTarget,
      appId = resolvedTarget?.let { installedAppIdOrNull(it) },
      toolRepo = toolRepo,
      sessionDirProvider = logsRepo?.let { repo -> repo::getSessionDir },
      // A nested call a host-local tool makes lands here with a fresh context; it keeps the
      // origin of the call that tool is running under, so a forwarded tool-only name stays refused.
      callerArguments = CallerArguments.current() ?: CallerArguments(),
    ) { nested, nestedTraceId ->
      // The typed dispatch, deliberately: the string-rendering twin serializes a nested tool's
      // `structuredContent` to JSON text, which then can't be handed back as a typed value (#6653).
      executeTrailblazeToolForResult(nested, blocking = true, traceId = nestedTraceId)
    }

    // A host-local tool can still move the UI through its nested calls, so the cached state is
    // no more trustworthy than after a device dispatch — and no more trustworthy when the tool
    // throws partway through than when it succeeds.
    cachedScreenStates.remove(trailblazeDeviceId.instanceId)
    // Run here rather than through an agent's dispatch, so recorded here; its nested calls are
    // dispatched and name it as their parent.
    val result = ToolCallHistory.recordExecution(context, tool) { tool.execute(context) }
    return when (result) {
      is TrailblazeToolResult.Success -> toolResultWithFallbackMessage(
        message = result.message,
        structuredContent = result.structuredContent,
        fallback = "Executed $toolLabel on the host for device ${trailblazeDeviceId.instanceId}",
      )
      // The message travels back to a scripted caller as its nested failure and up to the user as
      // the step result, so it leads with the cause rather than with one more wrapper per level.
      is TrailblazeToolResult.Error -> error(HostLocalToolFailure.describe(result.errorMessage))
    }
  }

  /**
   * The device-resolved app id for [resolved]. Gathers the inputs (declared candidates, the
   * device probe) and defers the decision to [resolveHostLocalAppId], where both contracts —
   * skip the probe for a target that declares nothing, never throw — are pinned.
   */
  private fun installedAppIdOrNull(resolved: ResolvedTarget): String? = resolveHostLocalAppId(
    declaredAppIds = resolved.target.getPossibleAppIdsForPlatform(resolved.platform),
    probeInstalledAppIds = {
      if (isBorrowed(resolved.deviceId)) {
        remoteInstalledAppIds(resolved.deviceId)
      } else {
        MobileDeviceUtils.getInstalledAppIds(resolved.deviceId)
      }
    },
    pickInstalledAppId = { installed ->
      resolved.target.getAppIdIfInstalled(platform = resolved.platform, installedAppIds = installed)
    },
  )

  /** Probes the connected host driver for real dimensions, then defers to [hostLocalDeviceInfo]. */
  private fun hostLocalDeviceInfoForDevice(
    deviceId: TrailblazeDeviceId,
    driverType: TrailblazeDriverType,
  ): TrailblazeDeviceInfo {
    val maestroDeviceInfo = (persistentDevices[deviceId.instanceId] as? MaestroConnectedDevice)
      ?.let { runCatching { it.getMaestroDriver().deviceInfo() }.getOrNull() }
    return hostLocalDeviceInfo(
      deviceId = deviceId,
      driverType = driverType,
      driverDimensions = maestroDeviceInfo?.let { it.widthPixels to it.heightPixels },
    )
  }

  /**
   * Live screen source for host-local tools that poll the screen (`assertWaypoint` and the other
   * verification tools). [resolveHostLocalScreenStateSource] owns the choice; this binds the
   * chosen source to an actual capture.
   *
   * `runBlocking` around the RPC mirrors `HostOnDeviceRpcTrailblazeAgent.screenStateProvider`.
   */
  private fun hostLocalScreenStateProvider(deviceId: TrailblazeDeviceId): (() -> ScreenState)? {
    val directProvider = getDirectScreenStateProvider(skipScreenshot = false)
    return when (
      resolveHostLocalScreenStateSource(
        hasDirectProvider = directProvider != null,
        isOnDeviceInstrumentation = isOnDeviceInstrumentation(),
      )
    ) {
      HostLocalScreenStateSource.DIRECT_DRIVER -> {
        val provider = directProvider ?: return null
        { provider.invoke(EffectiveScreenshotScalingConfig.effective) }
      }
      HostLocalScreenStateSource.ON_DEVICE_RPC -> {
        {
          var failure: String? = null
          val response = runBlocking {
            getScreenStateViaRpc(
              includeScreenshot = true,
              screenshotScalingConfig = EffectiveScreenshotScalingConfig.effective,
              includeAnnotatedScreenshot = false,
              includeAllElements = false,
              onFailure = { failure = it },
            )
          }
          RpcScreenStateAdapter.from(
            response
              ?: error(
                "Failed to capture screen state from ${deviceId.instanceId} over the on-device RPC" +
                  (failure?.let { ": $it" } ?: ""),
              ),
            BufferedImageUtils::encodeLikeCaptures,
          )
        }
      }
      HostLocalScreenStateSource.NONE -> null
    }
  }

  /**
   * Session-backed logger so a host-local tool's own log output lands in the session directory
   * (and therefore the report) rather than being dropped. Falls back to the no-op logger when the
   * daemon has no logs repo — the same degradation every other artifact-writing path takes.
   *
   * This does NOT emit the tool's own `TrailblazeToolLog`: dispatchers own that emit, and the
   * `trailblaze tool` path already writes one from `StepToolSet.executeDirectTools`. Emitting a
   * second here is the #3818 double-log shape.
   */
  private fun hostLocalTrailblazeLogger(): TrailblazeLogger {
    val repo = logsRepo ?: return noOpTrailblazeLogger()
    return TrailblazeLogger(
      logEmitter = LogEmitter { repo.saveLogToDisk(it) },
      screenStateLogger = ScreenStateLogger { screenStateLog ->
        repo.saveScreenshotToDisk(screenStateLog)
        screenStateLog.fileName
      },
    )
  }

  /**
   * Routes an MCP tool call for a host-native-iOS-configured device (e.g. IOS_AXE) to
   * [IosDriverTrailblazeAgent.runTool].
   *
   * The bridge's job here is to wire up the device manager, agent, screen state, and execution
   * context. The agent handles all the tool-shape dispatch, supporting:
   *
   *   * [ExecutableTrailblazeTool] (e.g. `InputTextTrailblazeTool`) — runs directly; its
   *     internal `runMaestroCommands` calls land on our agent, which routes Maestro commands
   *     through the driver's converter → runner.
   *   * [DelegatingTrailblazeTool] (e.g. `TapTrailblazeTool`) — expands to a list of
   *     `ExecutableTrailblazeTool`s via `toExecutableTrailblazeTools(ctx)`, then each one
   *     runs through the same path.
   *   * `MapsToMaestroCommands` is an `ExecutableTrailblazeTool` whose `execute` just calls
   *     `runMaestroCommands`, so it falls through the first branch.
   *
   * The context carries a fresh [ScreenState] so tools that need to read the current
   * tree (e.g. `tap ref=e964`) can find their target.
   *
   * **Known gap — session logging (#2325):** this one-shot path deliberately
   * short-circuits `runYamlInternal`, so it never gets the per-run `TrailblazeLoggingRule` +
   * session wiring the IOS_HOST path gets; it runs with [noOpTrailblazeLogger] and a synthetic
   * [iosNativeSession]. Tool calls executed here while `trailblaze session start` is active
   * therefore emit no per-tool logs or screen states to the session directory. A one-time
   * stderr warning surfaces this on first call so nobody is surprised by empty session
   * artifacts. Wiring it up is not a local fix — the daemon has no component that knows the
   * currently-active session, so every option requires new session/logger plumbing; the
   * options and acceptance criteria are laid out in #2325.
   */
  private suspend fun executeToolViaIosNativeDriver(
    tool: TrailblazeTool,
    trailblazeDeviceId: TrailblazeDeviceId,
    memory: AgentMemory,
  ): TrailblazeToolResult.Success {
    val persistentDevice = persistentDevices[trailblazeDeviceId.instanceId] as? IosNativeConnectedDevice
      ?: error("Host-native iOS execution requires an IosNativeConnectedDevice in the persistent registry; got ${persistentDevices[trailblazeDeviceId.instanceId]?.let { it::class.simpleName }}")
    val driverType = persistentDevice.trailblazeDriverType
    val deviceManager = persistentDevice.createDeviceManager()
    val agent = buildIosNativeAgent(deviceManager, persistentDevice)
    // One span for the whole call, so the context's screen state below and the tool's own
    // pre-action reads share one capture (see IosDeviceManager.shareScreenReads).
    val result = deviceManager.shareScreenReads().use {
      runIosNativeTool(tool, deviceManager, agent, persistentDevice, memory)
    }
    return when (result) {
      is TrailblazeToolResult.Success ->
        toolResultWithFallbackMessage(
          message = result.message,
          structuredContent = result.structuredContent,
          fallback = "Executed ${tool::class.simpleName} via $driverType on ${persistentDevice.udid}",
        )
      is TrailblazeToolResult.Error -> error("$driverType tool execution failed: ${result.errorMessage}")
    }
  }

  private suspend fun runIosNativeTool(
    tool: TrailblazeTool,
    deviceManager: IosDeviceManager,
    agent: IosDriverTrailblazeAgent,
    persistentDevice: IosNativeConnectedDevice,
    memory: AgentMemory,
  ): TrailblazeToolResult {
    val driverType = persistentDevice.trailblazeDriverType
    // Reuse the manager built above — `persistentDevice.screenState()` constructs a second
    // device manager internally, which is redundant work per tool call and a subtle
    // inconsistency risk if a future driver's manager becomes stateful.
    // Shared: the screen the tool starts from. `screenStateProvider` below stays a fresh read,
    // because tools poll it while waiting for the screen to change (e.g. openApp after a launch).
    val screenState = deviceManager.sharedScreenState()
    // Known gap: no session logging on this path (no-op logger + synthetic session) — see
    // the kdoc above and #2325 for why, and for the wiring options. Surface it loudly
    // once per daemon lifetime so nobody is surprised by empty session artifacts after
    // running against a host-native driver.
    warnIosNativeSessionLoggingGapOnce(driverType)
    Console.log("[$driverType] Executing ${tool::class.simpleName} on ${persistentDevice.udid}")
    val ctx = TrailblazeToolExecutionContext(
      screenState = screenState,
      traceId = xyz.block.trailblaze.logs.model.TraceId.generate(
        origin = xyz.block.trailblaze.logs.model.TraceId.Companion.TraceOrigin.MCP,
      ),
      trailblazeDeviceInfo = iosNativeDeviceInfo(persistentDevice),
      sessionProvider = { iosNativeSession() },
      screenStateProvider = { deviceManager.getScreenState() },
      androidDeviceCommandExecutor = null,
      trailblazeLogger = noOpTrailblazeLogger(),
      memory = memory,
      maestroTrailblazeAgent = agent,
      nodeSelectorMode = agent.nodeSelectorMode,
    )
    return agent.runTool(tool, ctx)
  }

  /**
   * Builds a fresh [IosDriverTrailblazeAgent] around [deviceManager] for a single tool invocation.
   *
   * The repo carries the driver's full built-in tool surface so an [xyz.block.trailblaze.logs.client.temp.OtherTrailblazeTool]
   * placeholder forwarded by callers without their own repo (e.g. `BridgeUiActionExecutor`'s
   * no-repo fallback) resolves to its concrete tool before dispatch — the same contract the
   * Maestro-driver agents honor. Target-specific custom tools are not wired on this one-shot
   * path (a known gap alongside the missing session logging, see [executeToolViaIosNativeDriver]).
   */
  private fun buildIosNativeAgent(
    deviceManager: IosDeviceManager,
    device: IosNativeConnectedDevice,
  ): IosDriverTrailblazeAgent = IosDriverTrailblazeAgent(
    deviceManager = deviceManager,
    trailblazeLogger = noOpTrailblazeLogger(),
    trailblazeDeviceInfoProvider = { iosNativeDeviceInfo(device) },
    sessionProvider = { iosNativeSession() },
    // The no-op logger drops every driver log, so the pre-action screenshot + tree read each
    // one would need is skipped rather than captured and discarded.
    logDriverActions = false,
    trailblazeToolRepo = TrailblazeToolRepo.withDynamicToolSets(
      // The recording/replay surface (assertVisibleBySelector, …) on top
      // of the LLM catalog — same union `CustomTrailblazeTools.allForSerializationTools` uses —
      // because forwarded placeholders carry whatever name the caller's loop advertised,
      // including recording-only assertion tools.
      customToolClasses = TrailblazeToolSet.NonLlmTrailblazeTools,
      driverType = device.trailblazeDriverType,
    ),
  )

  private fun iosNativeDeviceInfo(device: IosNativeConnectedDevice): TrailblazeDeviceInfo = TrailblazeDeviceInfo(
    trailblazeDeviceId = device.trailblazeDeviceId,
    trailblazeDriverType = device.trailblazeDriverType,
    widthPixels = device.deviceWidth,
    heightPixels = device.deviceHeight,
    initialLocale = DeviceLocaleConfigurator.appliedLocale(device.trailblazeDeviceId),
  )

  private fun iosNativeSession(): TrailblazeSession =
    TrailblazeSession(sessionId = SessionId("ios-native"), startTime = Clock.System.now())

  private fun noOpTrailblazeLogger(): TrailblazeLogger =
    TrailblazeLogger(logEmitter = NoOpLogEmitter, screenStateLogger = ScreenStateLogger { "" })

  private suspend fun executeHostLocalPlaywrightTool(
    tool: HostLocalExecutableTrailblazeTool,
    toolRepo: TrailblazeToolRepo,
    deviceId: TrailblazeDeviceId,
    traceId: TraceId?,
  ): TrailblazeToolResult.Success {
    val test = trailblazeDeviceManager.getActivePlaywrightNativeTest(deviceId)
      ?: error("Playwright browser is not ready. Connect WEB first and wait for the browser to finish initializing.")
    val driverType = getDriverType() ?: TrailblazeDriverType.PLAYWRIGHT_NATIVE
    val deviceInfo = TrailblazeDeviceInfo(
      trailblazeDeviceId = deviceId,
      trailblazeDriverType = driverType,
      widthPixels = PlaywrightBrowserManager.DEFAULT_VIEWPORT_WIDTH,
      heightPixels = PlaywrightBrowserManager.DEFAULT_VIEWPORT_HEIGHT,
    )
    val syntheticSession = TrailblazeSession(
      sessionId = getActiveSessionId() ?: SessionId.sanitized("mcp_${deviceId.instanceId}"),
      startTime = Clock.System.now(),
    )
    val agent = PlaywrightTrailblazeAgent(
      browserManager = test.browserManager,
      trailblazeLogger = noOpTrailblazeLogger(),
      trailblazeDeviceInfoProvider = { deviceInfo },
      sessionProvider = { syntheticSession },
      trailblazeToolRepo = toolRepo,
      sessionDirProvider = logsRepo?.let { repo -> repo::getSessionDir },
    )
    // Honor "Capture Network Traffic" on the host-local MCP path. The test
    // doesn't go through runTrailblazeYamlSuspend here (each tool dispatches
    // individually with a synthetic session), so we start capture inline
    // using the same session id the agent will report. WebNetworkCapture.start
    // is idempotent, so calling it on every dispatch is safe — it short-
    // circuits when the existing capture matches the session.
    val resolvedLogsRepo = logsRepo
    if (
      test.config.captureNetworkTraffic && resolvedLogsRepo != null &&
        !resolvedLogsRepo.isLoggingDisabledFor(syntheticSession.sessionId)
    ) {
      runCatching {
        // Bridged: `currentPage` can lazily create the page, and attaching makes a browser round
        // trip that dispatches queued events — both are Playwright API calls, which must run on
        // its thread.
        test.browserManager.onPlaywrightThread {
          WebNetworkCapture.start(
            ctx = test.browserManager.currentPage.context(),
            sessionId = syntheticSession.sessionId.value,
            sessionDir = resolvedLogsRepo.getSessionDir(syntheticSession.sessionId),
            tracker = agent.inflightRequestTracker,
          )
          // With the start, on the one thread: an overlapping dispatch can't start its capture
          // between the two and then lose its pump to this one.
          test.registerEventsWaitPump(syntheticSession.sessionId.value)
        }
      }.onFailure {
        Console.log("MCP: Auto-start of web network capture failed: ${it.message}")
      }
    }
    // Deliberately NOT dispatched on the Playwright thread: this is a HOST-LOCAL tool, so
    // its body runs right here (blocking this caller thread), and a `runtime: subprocess`
    // tool composes Playwright tools via `/scripting/callback`, which bridges onto the
    // Playwright thread through [PlaywrightPageManager.onPlaywrightThread]. Running THIS
    // dispatch on the Playwright thread would park the very thread those nested calls
    // need — each one would hang for the full callback timeout. getScreenState and the
    // per-tool Playwright execution self-bridge.
    val screenState = test.browserManager.getScreenState()
    // No trail installs a Job here, so this MCP call's own Job is what cancels the dispatch — and
    // with it any event wait or nested call the tool is blocked on.
    val result = DispatchCancellation.withTrailJob(currentCoroutineContext()[Job]) {
      agent.runTrailblazeTools(
        tools = listOf(tool),
        traceId = traceId,
        screenState = screenState,
        elementComparator = NoOpElementComparator,
        screenStateProvider = test.browserManager::getScreenState,
      ).result
    }
    return when (result) {
      is TrailblazeToolResult.Success ->
        toolResultWithFallbackMessage(
          message = result.message,
          structuredContent = result.structuredContent,
          fallback = "Executed ${tool.advertisedToolName} on device ${deviceId.instanceId}",
        )
      is TrailblazeToolResult.Error ->
        error(HostLocalToolFailure.describe(result.errorMessage))
    }
  }

  /** One-shot guard — we only want the host-native session-logging warning printed once per daemon. */
  private val iosNativeSessionLoggingWarningEmitted = java.util.concurrent.atomic.AtomicBoolean(false)

  /**
   * Prints a visible warning the first time someone runs a host-native iOS tool through this
   * bridge, so users who have `trailblaze session start` active don't get silently-empty
   * session directories. Goes to stderr (not `Console.log`) so it bypasses quiet-mode
   * suppression.
   */
  private fun warnIosNativeSessionLoggingGapOnce(driverType: TrailblazeDriverType) {
    if (iosNativeSessionLoggingWarningEmitted.compareAndSet(false, true)) {
      System.err.println(
        "⚠️  [$driverType] Session logging is NOT wired on this driver's one-shot MCP path — if you " +
          "have `trailblaze session start` active, tool-call steps executed on $driverType will NOT " +
          "be captured in the session directory. Wire-up is tracked in #2325.",
      )
    }
  }

  /**
   * Host-side expansion + recursive dispatch for a `DelegatingTrailblazeTool` that's
   * flagged `requiresHost`. Extracted from [executeTrailblazeTool] so the
   * expansion contract is testable in isolation without going through the rest of the
   * driver-routing chain.
   *
   * The pure expansion math lives in the companion's [expandDelegatingToolHostSide]
   * (testable without a bridge instance). This method composes it with the
   * device-state lookup and the recursive per-child dispatch.
   */
  internal suspend fun expandDelegatingToolAndDispatch(
    tool: DelegatingTrailblazeTool,
    trailblazeDeviceId: TrailblazeDeviceId,
    blocking: Boolean,
    traceId: TraceId?,
  ): TrailblazeToolResult {
    // On a device route the first child opens the session, so open it here first: the wrapper and
    // its children then share one history instead of the wrapper landing under the fallback.
    val sessionId = if (isOnDeviceInstrumentation()) {
      openOnDeviceSession(trailblazeDeviceId, getConfiguredDriverType(trailblazeDeviceId.trailblazeDevicePlatform)).sessionId
    } else {
      historySessionId(trailblazeDeviceId)
    }
    return ToolCallHistory.recordExecution(sessionId, tool) {
      expandAndDispatch(tool, trailblazeDeviceId, blocking, traceId)
    }
  }

  /** Starts the on-device agent if it isn't running, then returns the device's session, opening one if none is active. */
  private fun openOnDeviceSession(
    trailblazeDeviceId: TrailblazeDeviceId,
    driverType: TrailblazeDriverType?,
  ): DeviceSessionResolution {
    startOnDeviceAgentBeforeRpc(trailblazeDeviceId, driverType)?.let { error(it) }
    return trailblazeDeviceManager.getOrCreateSessionResolution(
      trailblazeDeviceId = trailblazeDeviceId,
      forceNewSession = false,
      sessionIdPrefix = "yaml",
    )
  }

  /**
   * The session a daemon dispatch records its calls under, and a host-local tool's `ctx.history`
   * reads: [trailblazeDeviceId]'s active session, else one per device.
   */
  private fun historySessionId(trailblazeDeviceId: TrailblazeDeviceId): SessionId =
    trailblazeDeviceManager.getCurrentSessionIdForDevice(trailblazeDeviceId)
      ?: SessionId.sanitized("mcp_${trailblazeDeviceId.instanceId}")

  private suspend fun expandAndDispatch(
    tool: DelegatingTrailblazeTool,
    trailblazeDeviceId: TrailblazeDeviceId,
    blocking: Boolean,
    traceId: TraceId?,
  ): TrailblazeToolResult {
    val driverType = trailblazeDeviceManager.getDeviceState(trailblazeDeviceId)
      ?.device?.trailblazeDriverType
      ?: error(
        "DelegatingTrailblazeTool expansion needs the selected device's driver type — " +
          "device state was null for ${trailblazeDeviceId.instanceId}",
      )
    val expanded = TrailblazeMcpBridgeImpl.expandDelegatingToolHostSide(
      tool = tool,
      trailblazeDeviceId = trailblazeDeviceId,
      driverType = driverType,
      traceId = traceId,
    )
    Console.log(
      "[executeTrailblazeTool] Host-expanding DelegatingTrailblazeTool " +
        "'${tool::class.simpleName}' (requiresHost=true) into ${expanded.size} child(ren); " +
        "recursing per-child for routing.",
    )
    // Last child wins, carrying its typed result: a composition whose final child returns a
    // structured payload has to hand that payload — not its JSON rendering — to whoever composed
    // the composition (#6653).
    var lastResult: TrailblazeToolResult = TrailblazeToolResult.Success(
      message = "Host-expanded delegating tool produced 0 children",
    )
    for (child in expanded) {
      lastResult = executeTrailblazeToolForResult(child, blocking, traceId)
    }
    cachedScreenStates.remove(trailblazeDeviceId.instanceId)
    return lastResult
  }

  /**
   * Honors "Capture Network Traffic" on the host-driven Android RPC path, per dispatched tool. The
   * capture lives behind [AndroidNetworkCaptureActivator]; with none registered this is a no-op.
   */
  internal fun startAndroidNetworkCaptureIfRequested(
    trailblazeDeviceId: TrailblazeDeviceId,
    sessionId: SessionId,
    resolvedTargetAppId: String?,
    captureNetworkTraffic: Boolean,
  ) {
    // [resolvedTargetAppId] is a TARGET id (e.g. "square"), not an application id — the capture
    // activator validates its peer against APPLICATION ids, so resolve the target's full
    // platform app-id list for it. No target yields null (nothing to capture); an unknown
    // target yields an empty list, which an identity-validating activator refuses to start on
    // rather than attaching to an unverified peer; see AndroidNetworkCaptureActivator.start.
    val captureTargetAppIds = androidCaptureTargetAppIds(
      targetId = resolvedTargetAppId,
      platform = trailblazeDeviceId.trailblazeDevicePlatform,
      findTarget = trailblazeDeviceManager.availableAppTargets::findById,
    )
    // TRAILBLAZE_ANDROID_PROXY_CAPTURE and the activator's own per-session opt-in are
    // self-contained — each enables Android capture on its own, without also needing the
    // daemon's captureNetworkTraffic toggle. See the twin gate in
    // DesktopYamlRunner.maybeStartAndroidNetworkCapture.
    val androidProxyOptIn = CompositeAndroidNetworkCaptureActivator.proxyCaptureEnabledFromEnv()
    val resolvedLogsRepoForAndroid = logsRepo
    if (
      trailblazeDeviceId.trailblazeDevicePlatform == TrailblazeDevicePlatform.ANDROID &&
        resolvedLogsRepoForAndroid != null &&
        // A session started with `session start --no-logs`: no opt-in below overrides it.
        !trailblazeDeviceManager.isNetworkCaptureDisabledFor(sessionId) &&
        // A borrower's `--no-logging` run, on a device this daemon lends: capture writes nothing.
        !resolvedLogsRepoForAndroid.isLoggingDisabledFor(sessionId)
    ) {
      val activator = AndroidNetworkCaptureRegistry.activator
      if (
        activator != null &&
          (
            captureNetworkTraffic ||
              androidProxyOptIn ||
              activator.isSessionCaptureOptedIn(sessionId.value)
            )
      ) {
        runCatching {
          activator.start(
            sessionId = sessionId.value,
            sessionDir = resolvedLogsRepoForAndroid.getSessionDir(sessionId),
            deviceId = trailblazeDeviceId,
            targetAppIds = captureTargetAppIds,
            // A cast member's streams carry its name, as in a trail's multi-device run.
            deviceLabel = trailblazeDeviceManager.castMemberName(trailblazeDeviceId),
            requireTraffic = androidCaptureRequiresTraffic(TrailblazeReferrer.MCP),
            targetId = androidCaptureTargetId(resolvedTargetAppId),
          )
        }
          .onFailure {
            Console.log("MCP: Auto-start of Android network capture failed: ${it.message}")
          }
      }
    }
  }

  override fun disableNetworkCaptureFor(sessionId: SessionId) {
    trailblazeDeviceManager.disableNetworkCaptureFor(sessionId)
    AndroidNetworkCaptureRegistry.activator?.stop(sessionId.value)
  }

  /**
   * Executes a tool on the on-device agent via direct RPC, waiting for completion.
   */
  private suspend fun executeToolViaRpc(
    tool: TrailblazeTool,
    trailblazeDeviceId: TrailblazeDeviceId,
    yaml: String,
    driverType: TrailblazeDriverType?,
    sessionResolution: DeviceSessionResolution,
    traceId: TraceId? = null,
    deviceMemory: AgentMemory? = null,
  ): TrailblazeToolResult.Success {
    // The caller started the on-device agent and resolved the session, to record under it.
    val rpcClient = onDeviceRpcClients.get(trailblazeDeviceId)

    return run {

      // Honor "Capture Network Traffic" on the host-driven Android RPC path. The MCP bridge
      // doesn't go through BasePlaywrightNativeTest's `ensureWebNetworkCaptureStarted()`, so we
      // wire an analog here: [startAndroidNetworkCaptureIfRequested].
      val captureNetworkTraffic =
        trailblazeDeviceManager.settingsRepo.serverStateFlow.value.appConfig.captureNetworkTraffic
      // Resolve the effective target once for this dispatch so the network-capture
      // activator and the RunYamlRequest see the same value — eliminates a tiny
      // race window where a parallel setSessionTargetForBoundDevice could land
      // between the two reads and the two callers would see different targets.
      val resolvedTargetAppId = getSessionTargetAppIdForDevice(trailblazeDeviceId)
      startAndroidNetworkCaptureIfRequested(
        trailblazeDeviceId = trailblazeDeviceId,
        sessionId = sessionResolution.sessionId,
        resolvedTargetAppId = resolvedTargetAppId,
        captureNetworkTraffic = captureNetworkTraffic,
      )
      val request = buildOnDeviceToolRunYamlRequest(
        tool = tool,
        yaml = yaml,
        trailblazeDeviceId = trailblazeDeviceId,
        driverType = driverType,
        traceId = traceId,
        targetAppId = resolvedTargetAppId,
        trailblazeLlmModel = trailblazeDeviceManager.currentTrailblazeLlmModelProvider(),
        sessionResolution = sessionResolution,
        captureNetworkTraffic = captureNetworkTraffic,
        memory = deviceMemory,
      )

      Console.log("[executeToolViaRpc] Sending ${tool::class.simpleName} to on-device agent")
      // rpcCall returns once the on-device job has reached its terminal state. No host-side log
      // polling is needed — a previous version awaited the resulting TrailblazeToolLog here, but
      // by the time that ran every on-device log was already on disk and `skipExisting=true`
      // filtered them all out, burning a fixed 120s timeout on every tool call.
      val rpc = rpcToReadyAgent(rpcClient, request) {
        forgetOnDeviceRunnerAfterTransportFailure(trailblazeDeviceId, it)
      }
      when (val result: RpcResult<RunYamlResponse> = rpc.result) {
        is RpcResult.Success -> {
          val response = result.data
          // The wire-level `RpcResult.Success` only tells us the device responded — the
          // body's `success` field is the actual on-device outcome. A previous version
          // of this branch returned "Executed …" unconditionally on wire success, which
          // silently masked on-device failures (e.g. the LLM-init crash on `provider=none`,
          // tool exceptions, run timeouts) as success. The other host path
          // ([HostOnDeviceRpcTrailblazeAgent.toToolResult]) correctly inspects `success` — match
          // that.
          //
          // - `success == true`: terminal success. Report executed.
          // - `success == false`: terminal failure. Surface the on-device error message
          //   so the daemon log and the caller see the real cause instead of a phantom OK.
          // - `success == null`: contract violation. We always send `awaitCompletion = true`, so
          //   the runner owes us a terminal outcome; `null` means it returned early (a runner
          //   predating the flag). Reporting "Executed" there would be the same phantom success
          //   this dispatch path exists to remove — and no wedge could be armed from it. Fail,
          //   matching [HostOnDeviceRpcTrailblazeAgent.toToolResult], which already rejects this
          //   shape.
          // What the device's memory held after the call, merged as the host agent merges every
          // reply: a tool that wrote memory and then failed still changed it.
          deviceMemory?.mergeDeviceMemory(response.memorySnapshot, response.memoryDeletions, response.sensitiveMemoryKeys)
          when (response.success) {
            true -> {
              Console.log("[executeToolViaRpc] On-device execution complete: ${response.sessionId}")
              // Carry the tool's own result (structured content AND message) so a read-oriented
              // tool run via `trailblaze tool` shows its payload and a scripted tool composing
              // this one over `ctx.tools` receives the typed value rather than its rendering.
              // Falls back to the generic acknowledgement for action tools that emit neither.
              toolResultWithFallbackMessage(
                message = response.toolMessage,
                structuredContent = response.toolStructuredContent,
                fallback = "Executed ${tool::class.simpleName} on device ${trailblazeDeviceId.instanceId} (session: ${response.sessionId})",
              )
            }
            false -> {
              rpcClient.noteIfNonRecoverableWedge(response)
              val message = response.errorMessage?.takeUnless { it.isBlank() }
                ?: "unknown on-device error"
              Console.log("[executeToolViaRpc] On-device execution failed: $message")
              // Raise the device's own sentence unchanged. The caller already names the tool that
              // failed ("Tool tap failed: …"), and the daemon log line above keeps the dispatch
              // context — a second "On-device execution of TapTrailblazeTool failed:" here only
              // pushes the readable cause further right in the user's terminal.
              error(message)
            }
            null -> {
              val message = "On-device server returned null success inline for " +
                "${tool::class.simpleName} — contract violation for awaitCompletion=true " +
                "(expected true/false, got null). Update the on-device runner APK."
              Console.log("[executeToolViaRpc] $message")
              error(message)
            }
          }
        }
        is RpcResult.Failure -> {
          Console.log("[executeToolViaRpc] RPC failed: ${result.message}")
          error(
            "On-device tool execution failed: ${result.message}" +
              rpc.stoppedRunner?.let { ". " + onDeviceRunnerStoppedStatus(trailblazeDeviceId, it) }.orEmpty(),
          )
        }
      }
    }
  }

  override suspend fun endSession(): Boolean {
    val deviceId = assertDeviceIsSelected()
    // Clear cached screen state, persistent device, and on-device agent status for this device
    cachedScreenStates.remove(deviceId.instanceId)
    onDeviceAgentReady.remove(deviceId.instanceId)
    if (deviceId.trailblazeDevicePlatform == TrailblazeDevicePlatform.WEB) {
      // Clear stale error so the next device(WEB) call starts clean.
      // Intentionally do NOT touch webInitJobs here: removing it while the init
      // thread is still running would let a follow-up selectDevice() win
      // putIfAbsent and spawn a second init thread for the same instanceId,
      // and the two threads' setActivePlaywrightNativeTest() calls would
      // overwrite each other and leak the loser's browser. The init thread's
      // own `finally` block is the single owner of that entry.
      webInitErrors.remove(deviceId.instanceId)
    }
    closePersistentDevice(deviceId)
    // endSessionForDevice runs the full finalization barrier (registered finalizers, the
    // Android network-capture activator, and the capture coordinator) before returning, and
    // rethrows a finalization failure only after the session is consistently ended — so an
    // incomplete-evidence failure surfaces to the MCP caller without leaving a zombie session.
    val endedSessionId = trailblazeDeviceManager.endSessionForDevice(deviceId)
    return endedSessionId != null
  }

  override fun getActiveSessionId(): SessionId? {
    val deviceId = getEffectiveDeviceId() ?: return null
    return trailblazeDeviceManager.getCurrentSessionIdForDevice(deviceId)
  }

  override suspend fun ensureSessionAndGetId(testName: String?): SessionId? =
    startSession(testName, noVideo = false, noLogs = false)

  override suspend fun startSession(testName: String?, noVideo: Boolean, noLogs: Boolean): SessionId? {
    val deviceId = getEffectiveDeviceId() ?: return null
    val startedAt = Clock.System.now()
    val sessionResolution = trailblazeDeviceManager.openSessionForStart(deviceId, noVideo = noVideo, noLogs = noLogs)

    // If this is a new session, emit a TrailblazeSessionStatusChangeLog
    // This is required for the desktop app to recognize the session
    if (sessionResolution.isNewSession) {
      emitSessionStartedLog(
        sessionId = sessionResolution.sessionId,
        deviceId = deviceId,
        testName = testName,
        startedAt = startedAt,
      )
    }

    return sessionResolution.sessionId
  }

  /**
   * Emits a [TrailblazeLog.TrailblazeSessionStatusChangeLog] with [SessionStatus.Started]
   * to initialize an MCP-initiated session. This enables the desktop app to display the session.
   */
  private fun emitSessionStartedLog(
    sessionId: SessionId,
    deviceId: TrailblazeDeviceId,
    testName: String? = null,
    /**
     * When the session began, taken before it existed and before the device probes below, which
     * can take seconds: a session stopped meanwhile writes `Ended`, and status readers take the
     * latest timestamp, so `Started` must sort first.
     */
    startedAt: Instant = Clock.System.now(),
  ) {
    val repo = logsRepo ?: return

    // Get device info from the device state
    val deviceState = trailblazeDeviceManager.getDeviceState(deviceId)
    val device = deviceState?.device
    val driverType = device?.trailblazeDriverType
      ?: getConfiguredDriverType(deviceId.trailblazeDevicePlatform)
      ?: TrailblazeDriverType.DEFAULT_ANDROID

    // Try to get real device dimensions from the Maestro driver
    // Prefer persistent device, then fall back to device manager's active driver
    val maestroDriver = (persistentDevices[deviceId.instanceId] as? MaestroConnectedDevice)?.getMaestroDriver()
      ?: trailblazeDeviceManager.getActiveDriverForDevice(deviceId)

    // Get device dimensions from the driver if available, otherwise use defaults
    val (widthPixels, heightPixels) = if (maestroDriver != null) {
      try {
        val maestroDeviceInfo = maestroDriver.deviceInfo()
        maestroDeviceInfo.widthPixels to maestroDeviceInfo.heightPixels
      } catch (e: Exception) {
        Console.log("[MCP Bridge] Failed to get device info: ${e.message}, using defaults")
        DEFAULT_DEVICE_WIDTH to DEFAULT_DEVICE_HEIGHT
      }
    } else {
      DEFAULT_DEVICE_WIDTH to DEFAULT_DEVICE_HEIGHT // Actual dimensions captured in subsequent screen state logs
    }

    // Compute device classifiers using TrailblazeHostDeviceClassifier
    val classifiers = if (maestroDriver != null) {
      try {
        // Android tablet detection is density-independent (smallestWidthDp); probe density so a
        // low-density tablet (e.g. 1920x1080 @160dpi, min side 1080px = 1080dp) isn't misread as a
        // phone by the raw-pixel fallback. Non-fatal — a failed probe degrades to the pixel rule.
        val androidDensityDpi = if (driverType.platform == TrailblazeDevicePlatform.ANDROID) {
          runCatching {
            AndroidHostAdbUtils.execAdbShellCommandWithTimeout(deviceId, listOf("wm", "density"), 3_000)
              ?.let { DeviceClassifierResolver.parseWmDensity(it) }
          }.getOrNull()
        } else {
          null
        }
        TrailblazeHostDeviceClassifier(
          trailblazeDriverType = driverType,
          maestroDeviceInfoProvider = { maestroDriver.deviceInfo() },
          androidDensityDpi = androidDensityDpi,
        ).getDeviceClassifiers()
      } catch (e: Exception) {
        Console.log("[MCP Bridge] Failed to compute classifiers: ${e.message}")
        emptyList()
      }
    } else {
      emptyList()
    }

    val deviceInfo = TrailblazeDeviceInfo(
      trailblazeDeviceId = deviceId,
      trailblazeDriverType = driverType,
      widthPixels = widthPixels,
      heightPixels = heightPixels,
      classifiers = classifiers,
    )

    val sessionStartedStatus = SessionStatus.Started(
      trailConfig = null, // MCP sessions don't have a trail config
      trailFilePath = null,
      hasRecordedSteps = false,
      testMethodName = testName ?: "mcp_session",
      testClassName = MCP_TEST_CLASS_NAME,
      trailblazeDeviceInfo = deviceInfo,
      trailblazeDeviceId = deviceId,
      rawYaml = null,
    )

    val log = TrailblazeLog.TrailblazeSessionStatusChangeLog(
      sessionStatus = sessionStartedStatus,
      session = sessionId,
      timestamp = startedAt,
    )

    repo.saveLogToDisk(log)
    Console.log("[MCP Bridge] Emitted TrailblazeSessionStatusChangeLog for new session: $sessionId")
  }

  override fun cancelAutomation(deviceId: TrailblazeDeviceId) {
    Console.log("MCP Bridge: Cancelling automation on device ${deviceId.instanceId}")
    trailblazeDeviceManager.cancelSessionForDevice(deviceId)
  }

  override suspend fun runYamlBlocking(
    yaml: String,
    objectives: List<String>,
    onProgress: (String) -> Unit,
    timeoutPerObjective: Duration,
  ): RunYamlBlockingResult {
    val repo = logsRepo ?: return RunYamlBlockingResult.NotImplemented

    try {
      // Get/create session for this execution
      val sessionId = ensureSessionAndGetId()
        ?: return RunYamlBlockingResult.Error("No device selected")

      onProgress("[session] Using session: $sessionId")

      // Start YAML execution (fires background coroutine)
      runYaml(yaml, startNewSession = false)

      // Wait for each objective to complete
      for (objective in objectives) {
        onProgress("[objective] Waiting for: $objective")

        val completeLog = repo.awaitLog<TrailblazeLog.ObjectiveCompleteLog>(
          sessionId = sessionId,
          timeout = timeoutPerObjective,
          skipExisting = false,
        ) { it.promptStep.prompt == objective }

        if (completeLog == null) {
          return RunYamlBlockingResult.Timeout(objective)
        }

        onProgress("[objective] Completed: $objective")
      }

      return RunYamlBlockingResult.Success(objectives.size)
    } catch (e: Exception) {
      return RunYamlBlockingResult.Error(e.message ?: e::class.simpleName ?: "Unknown error")
    }
  }

  override fun selectAppTarget(appTargetId: String): String? {
    val matchingTarget = trailblazeDeviceManager.availableAppTargets.findById(appTargetId)
      ?: return null

    val previousTarget = trailblazeDeviceManager.settingsRepo.getCurrentSelectedTargetApp()
    trailblazeDeviceManager.settingsRepo.targetAppSelected(matchingTarget)

    // When the app target changes and either the old or new target has a custom iOS driver,
    // release the iOS persistent device connection so it gets recreated with the correct
    // driver wrapper (e.g., a downstream app-specific iOS driver with a custom
    // contentDescriptor).
    if (previousTarget?.id != appTargetId) {
      val iosDriverChanged = previousTarget?.hasCustomIosDriver == true || matchingTarget.hasCustomIosDriver
      if (iosDriverChanged) {
        val deviceId = getEffectiveDeviceId()
        if (deviceId != null && deviceId.trailblazeDevicePlatform == TrailblazeDevicePlatform.IOS) {
          // Releasing makes the next connect go through createIOS, which replaces a cached driver
          // whose wrapper no longer matches. Only the selected device is released: another
          // simulator's entry in persistentDevices is reused without calling createIOS, so it keeps
          // its old wrapper after this daemon-wide target switch.
          Console.log("[MCP Bridge] App target changed from ${previousTarget?.id} to $appTargetId (custom iOS driver involved) — releasing iOS persistent device for ${deviceId.instanceId}")
          releasePersistentDeviceConnection(deviceId)
        }
      } else {
        // The kept driver's keyboard check still asks about the old target's apps first.
        val deviceId = getEffectiveDeviceId()
        if (deviceId != null && deviceId.trailblazeDevicePlatform == TrailblazeDevicePlatform.IOS) {
          HostIosDriverFactory.keyboardCheckTargetSelected(deviceId.instanceId, matchingTarget)
        }
      }
      releaseAndroidTestConnectionOnTargetChange(previousTarget?.id, appTargetId)
    }

    return matchingTarget.displayName
  }

  /**
   * Drops a ready ANDROID_TEST connection when the selected target changes.
   *
   * Every other Android driver reaches the same bundled runner whatever the target is, so a warm
   * connection stays correct across a target switch. ANDROID_TEST does not: its RPC server is the
   * target's OWN in-process harness, a different test APK per target. Readiness is cached by
   * device alone, so without this the bridge keeps routing RPC into the previous target's app —
   * answering, plausible, and about the wrong app entirely.
   *
   * Clearing readiness is what forces the next request back through `ensureOnDeviceAgentRunning`,
   * which re-resolves the harness from the now-current target; the pooled client goes with it
   * because it is bound to that server's port forward.
   */
  private fun releaseAndroidTestConnectionOnTargetChange(previousTargetId: String?, newTargetId: String) {
    val deviceId = getEffectiveDeviceId() ?: return
    if (deviceId.trailblazeDevicePlatform != TrailblazeDevicePlatform.ANDROID) return
    if (getConfiguredDriverType(deviceId.trailblazeDevicePlatform) != TrailblazeDriverType.ANDROID_TEST) return
    Console.log(
      "[MCP Bridge] App target changed from $previousTargetId to $newTargetId on the ANDROID_TEST " +
        "driver — dropping the in-process connection for ${deviceId.instanceId} so the next " +
        "request instruments the new target's harness.",
    )
    onDeviceAgentReady.remove(deviceId.instanceId)
    onDeviceRpcClients.evict(deviceId)
  }

  /**
   * Returns the **daemon-wide** target app id only —
   * [TrailblazeServerState.SavedTrailblazeAppConfig.selectedTargetAppId]. Does
   * NOT consult per-device target overrides.
   *
   * Callers with a device-bound context should prefer
   * [getSessionTargetAppIdForDevice], which prefers the per-device session
   * override (set via `setSessionTargetForBoundDevice` / `--target`) before
   * falling back here. Reading this directly from a per-device tool-list /
   * tool-availability path is the bug that drops target-declared tools from the
   * dispatch gate when the daemon-wide setting doesn't match the device's
   * `--target`.
   */
  override fun getCurrentAppTargetId(): String? {
    return trailblazeDeviceManager.settingsRepo.getCurrentSelectedTargetApp()?.id
  }

  /**
   * Set/clear the target on the device's currently-active Trailblaze session.
   * If no session is active, [TrailblazeDeviceManager.setTargetForActiveSession]
   * creates one — setting a target implicitly starts a recording, matching
   * the action-command flow.
   *
   * Pass `null` or blank to clear the override.
   *
   * Return contract:
   *  - non-null target, known id → returns the resolved display name.
   *  - non-null target, unknown id → returns `null` (no mutation, caller
   *    treats as failure).
   *  - null/blank target → returns `null` after clearing the entry.
   */
  override fun setSessionTargetForDevice(
    deviceId: TrailblazeDeviceId,
    appTargetId: String?,
  ): String? {
    if (appTargetId.isNullOrBlank()) {
      trailblazeDeviceManager.setTargetForActiveSession(deviceId, appTargetId = null)
      return null
    }
    val resolved = trailblazeDeviceManager.availableAppTargets.findById(appTargetId)
      ?: return null
    val startedAt = Clock.System.now()
    val assignment = trailblazeDeviceManager.setTargetForActiveSession(deviceId, appTargetId = resolved.id)
    // A session created here gets its Started log here: later commands reuse it, so
    // [ensureSessionAndGetId] never sees it as new, and `session save` needs the device
    // platform that log carries.
    if (assignment.isNewSession) {
      assignment.sessionId?.let { emitSessionStartedLog(sessionId = it, deviceId = deviceId, startedAt = startedAt) }
    }
    return resolved.displayName
  }

  override fun getTargetForSession(sessionId: SessionId): String? =
    trailblazeDeviceManager.getTargetForSession(sessionId)

  override fun setBoundDeviceRoster(rosterId: String, members: List<BoundDeviceRosterMember>): SessionId? =
    trailblazeDeviceManager.setDeviceRoster(rosterId, members)

  /**
   * Resolver used by tool dispatch paths and per-device tool-availability
   * surfaces. Resolution chain: the device's active Trailblaze session's
   * target override (see [TrailblazeDeviceManager.getTargetForActiveSession])
   * → daemon-wide [getCurrentAppTargetId].
   *
   * Override is tied to the recording session — dies on `session stop` /
   * cancel / daemon restart. Per-session lifetime matches how `.trail.yaml`
   * targets are read per run.
   */
  override fun getSessionTargetAppIdForDevice(deviceId: TrailblazeDeviceId): String? =
    trailblazeDeviceManager.getTargetForActiveSession(deviceId) ?: getCurrentAppTargetId()

  override fun getConfiguredDriverType(platform: TrailblazeDevicePlatform): TrailblazeDriverType? {
    // WEB always maps to PLAYWRIGHT_NATIVE for MCP purposes. Even when WEB is stored in
    // selectedTrailblazeDriverTypes (e.g. via applyTestingEnvironment), returning it from
    // settings would make needsPersistentDriver=true (because requiresHost=true), which would
    // incorrectly trigger Maestro driver creation. Returning PLAYWRIGHT_NATIVE directly here
    // is a signal to skip persistent-device setup — WEB uses its own Playwright connection.
    if (platform == TrailblazeDevicePlatform.WEB) return TrailblazeDriverType.PLAYWRIGHT_NATIVE
    return trailblazeDeviceManager.settingsRepo.serverStateFlow.value
      .appConfig.selectedTrailblazeDriverTypes[platform]
  }

  override fun selectDeviceForSession(deviceId: TrailblazeDeviceId) {
    McpDeviceContext.currentDeviceId.set(deviceId)
  }

  override fun setWebBrowserHeadless(instanceId: String, headless: Boolean) {
    trailblazeDeviceManager.webBrowserManager.setHeadlessPreference(instanceId, headless)
  }

  override fun setWebBrowserViewportSpec(instanceId: String, viewportSpec: String?) {
    trailblazeDeviceManager.webBrowserManager.setViewportSpec(instanceId, viewportSpec)
  }

  override suspend fun launchWebBrowserAwait(
    instanceId: String,
    viewportSpec: String?,
    headless: Boolean?,
  ): String? {
    val webBrowserManager = trailblazeDeviceManager.webBrowserManager
    // Apply incoming preferences before checking running-state so the slot's
    // stored intent reflects the caller's wishes even if we end up reusing an
    // already-Running browser (the new spec will apply on the next launch).
    if (viewportSpec != null) {
      webBrowserManager.setViewportSpec(instanceId, viewportSpec)
    }
    if (headless != null) {
      webBrowserManager.setHeadlessPreference(instanceId, headless)
    }
    if (webBrowserManager.isRunning(instanceId)) return null
    val effectiveHeadless = headless ?: webBrowserManager.getHeadlessPreference(instanceId) ?: true
    val stateFlow = webBrowserManager.browserStateFlow(instanceId)
    webBrowserManager.launchBrowser(instanceId = instanceId, headless = effectiveHeadless)
    // Wait for terminal state. The launch coroutine runs on Dispatchers.IO so we
    // don't deadlock the MCP-handler dispatcher by suspending here.
    val terminal: xyz.block.trailblaze.host.devices.WebBrowserState =
      stateFlow.first { state ->
        state is xyz.block.trailblaze.host.devices.WebBrowserState.Running ||
          state is xyz.block.trailblaze.host.devices.WebBrowserState.Error
      }
    // Refresh device list so the just-launched slot becomes visible to subsequent
    // `loadDevicesSuspend` calls — without this, the slot is live in
    // WebBrowserManager but the cached device list (read by the trail-run path)
    // still doesn't include it. `loadDevices()` invalidates the short-TTL discovery
    // cache synchronously and forces a fresh pass, so no stale slot list can leak.
    trailblazeDeviceManager.loadDevices()
    return when (terminal) {
      is xyz.block.trailblaze.host.devices.WebBrowserState.Running -> null
      is xyz.block.trailblaze.host.devices.WebBrowserState.Error -> terminal.message
      else -> "Unexpected terminal state: $terminal"
    }
  }

  // ─────────────────────────────────────────────────────────────────────────────
  // Configuration access (for config MCP tool)
  // ─────────────────────────────────────────────────────────────────────────────

  override fun setConfiguredDriverType(
    platform: TrailblazeDevicePlatform,
    driverType: TrailblazeDriverType,
  ): String? {
    // The name still parses so old pins and logs deserialize, but persisting it would select a
    // driver no run can use and hide every device of this platform from the listing.
    if (driverType in TrailblazeDriverType.RETIRED_DRIVERS) {
      val replacement = TrailblazeDriverType.defaultForPlatform(platform)?.name ?: "the platform default"
      return "Driver ${driverType.name} has been retired and its runtime is gone. Use $replacement instead."
    }
    trailblazeDeviceManager.settingsRepo.updateAppConfig { config ->
      config.copy(
        selectedTrailblazeDriverTypes = config.selectedTrailblazeDriverTypes + (platform to driverType),
      )
    }
    return null
  }

  override fun getLlmConfig(): Pair<String, String>? {
    val config = trailblazeDeviceManager.settingsRepo.serverStateFlow.value.appConfig
    return config.llmProvider to config.llmModel
  }

  override fun setLlmConfig(provider: String?, model: String?): String? {
    val isProviderNone = provider.equals("none", ignoreCase = true)
    val isModelNone = model.equals("none", ignoreCase = true)
    trailblazeDeviceManager.settingsRepo.updateAppConfig { config ->
      config.copy(
        llmProvider = when {
          isProviderNone -> "none"
          provider != null -> provider
          else -> config.llmProvider
        },
        llmModel = when {
          // Clearing provider also clears model
          isProviderNone || isModelNone -> "none"
          model != null -> model
          else -> config.llmModel
        },
      )
    }
    return null
  }

  private suspend fun assertDeviceIsSelected(requestedDeviceId: TrailblazeDeviceId? = null): TrailblazeDeviceId {
    // If a specific device is requested, validate and select it
    if (requestedDeviceId != null) {
      // Check if already selected
      if (getEffectiveDeviceId() == requestedDeviceId) {
        return requestedDeviceId
      }

      // Verify the device is available. WEB instances are virtual — any instance ID
      // is valid because the bridge provisions a Playwright browser on demand for IDs
      // it hasn't seen yet (e.g. `--device web/foo` from the CLI). Mobile/desktop
      // device IDs must already be in the discovered list.
      val isAvailable = trailblazeDeviceManager.getDeviceState(requestedDeviceId) != null
          || getAvailableDevices().any { it.trailblazeDeviceId == requestedDeviceId }
          || requestedDeviceId.trailblazeDevicePlatform == TrailblazeDevicePlatform.WEB

      if (!isAvailable) {
        error("Device $requestedDeviceId is not available.")
      }

      selectedDeviceId = requestedDeviceId
      return requestedDeviceId
    }

    // No specific device requested - use currently selected if available.
    // Capture in a local val to avoid TOCTOU race (another thread could null it between check and use).
    val currentDeviceId = getEffectiveDeviceId()
    if (currentDeviceId != null) {
      return currentDeviceId
    }

    // No device selected - pick the first available one
    val firstDevice = getAvailableDevices().firstOrNull()
      ?: error("No devices are connected, please connect a device to continue.")

    return firstDevice.trailblazeDeviceId.also {
      selectedDeviceId = it
    }
  }
}
