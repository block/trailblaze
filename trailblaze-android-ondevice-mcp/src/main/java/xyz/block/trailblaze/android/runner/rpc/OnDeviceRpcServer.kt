package xyz.block.trailblaze.android.runner.rpc

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import kotlinx.coroutines.CoroutineScope
import xyz.block.trailblaze.AgentMemory
import xyz.block.trailblaze.devices.TrailblazeDeviceClassifier
import xyz.block.trailblaze.devices.TrailblazeDeviceId
import xyz.block.trailblaze.devices.TrailblazeDeviceInfo
import xyz.block.trailblaze.llm.RunYamlCallbackResult
import xyz.block.trailblaze.llm.RunYamlRequest
import xyz.block.trailblaze.llm.RunYamlResponse
import xyz.block.trailblaze.logs.client.TrailblazeJsonInstance
import xyz.block.trailblaze.logs.client.TrailblazeSession
import xyz.block.trailblaze.mcp.android.ondevice.rpc.OnDeviceScreenStateCaptor
import xyz.block.trailblaze.mcp.android.ondevice.rpc.RpcResult
import xyz.block.trailblaze.mcp.handlers.DrainSessionRequestHandler
import xyz.block.trailblaze.util.TrailblazeDispatchers
import xyz.block.trailblaze.mcp.handlers.GetExecutionStatusRequestHandler
import xyz.block.trailblaze.mcp.handlers.GetMemoryInfoRequestHandler
import xyz.block.trailblaze.mcp.handlers.GetScreenStateRequestHandler
import xyz.block.trailblaze.mcp.handlers.ListActiveSessionsRequestHandler
import xyz.block.trailblaze.mcp.handlers.RunYamlRequestHandler
import xyz.block.trailblaze.mcp.handlers.SubscribeToProgressRequestHandler
import xyz.block.trailblaze.mcp.progress.ProgressSessionManager
import xyz.block.trailblaze.mcp.RpcHandler
import xyz.block.trailblaze.mcp.registerRpcHandler
import xyz.block.trailblaze.mcp.respondRpcError
import xyz.block.trailblaze.rules.TrailblazeLoggingRule

/**
 * On-device RPC server for MCP.
 * Uses explicit session management via TrailblazeSessionManager. Every [RunYamlRequest] runs
 * through the [runTrailblazeYaml] callback.
 *
 * ## Progress Reporting
 *
 * When [progressManager] is provided, the server enables:
 * - Real-time progress event streaming via `/rpc/SubscribeToProgressRequest`
 * - Execution status queries via `/rpc/GetExecutionStatusRequest`
 * - Active session listing via `/rpc/ListActiveSessionsRequest`
 *
 * @param loggingRule Source of the session manager, logger, and failure-screenshot provider.
 *   The rule's [TrailblazeLoggingRule.failureScreenStateProvider] must be wired by the caller
 *   before the first request so failure snapshots are captured on exceptions.
 * @param runTrailblazeYaml Callback that runs a request's trail YAML on-device
 * @param trailblazeDeviceInfoProvider Provider for device info including classifiers - used in session start logs
 * @param progressManager Optional manager for tracking and emitting progress events
 */
class OnDeviceRpcServer(
  private val loggingRule: TrailblazeLoggingRule,
  private val runTrailblazeYaml: suspend (RunYamlRequest, TrailblazeSession, AgentMemory) -> RunYamlCallbackResult,
  private val trailblazeDeviceInfoProvider: (TrailblazeDeviceId) -> TrailblazeDeviceInfo,
  /**
   * The driver's screen-state capture for `GetScreenStateRequest` — including the host's
   * `waitForReady` readiness probe. The accessibility runner passes
   * `AccessibilityScreenStateCaptor` (trailblaze-android); the in-process ANDROID_TEST driver
   * captures through its own instrumentation-side hierarchy. Required, not defaulted: the server
   * module deliberately depends on no driver.
   */
  private val screenStateCaptor: OnDeviceScreenStateCaptor,
  /**
   * The driver's pre-tool UI-settle gate for `RunYamlRequestHandler` — see that seam's KDoc.
   * The accessibility runner passes `AccessibilitySettleGate.waitForSettled`; a driver whose
   * dispatch is already synchronized passes a no-op.
   */
  private val waitForSettled: suspend () -> Unit,
  private val progressManager: ProgressSessionManager = ProgressSessionManager(),
  private val deviceClassifiers: () -> List<TrailblazeDeviceClassifier> = { emptyList() },
  /**
   * Runs when the host drains this device before tearing its connection down, returning how many
   * log uploads it left pending.
   */
  private val onDrain: () -> Int = { 0 },
) : RpcHandler<RunYamlRequest, RunYamlResponse> {

  private var prepareRunYamlRequest: ((RunYamlRequest) -> Unit)? = null

  /** Installs driver identity preparation without changing the existing server constructor. */
  constructor(
    loggingRule: TrailblazeLoggingRule,
    runTrailblazeYaml: suspend (RunYamlRequest, TrailblazeSession, AgentMemory) -> RunYamlCallbackResult,
    trailblazeDeviceInfoProvider: (TrailblazeDeviceId) -> TrailblazeDeviceInfo,
    screenStateCaptor: OnDeviceScreenStateCaptor,
    waitForSettled: suspend () -> Unit,
    progressManager: ProgressSessionManager = ProgressSessionManager(),
    deviceClassifiers: () -> List<TrailblazeDeviceClassifier> = { emptyList() },
    onDrain: () -> Int = { 0 },
    prepareRunYamlRequest: (RunYamlRequest) -> Unit,
  ) : this(
    loggingRule, runTrailblazeYaml, trailblazeDeviceInfoProvider, screenStateCaptor,
    waitForSettled, progressManager, deviceClassifiers, onDrain,
  ) {
    this.prepareRunYamlRequest = prepareRunYamlRequest
  }

  // Use a dedicated coroutine scope for background jobs
  // Trailblaze-owned threads, never Dispatchers.IO: in-process that is the app's pool. Every
  // handler hops onto them too (RpcHandlerExt, OnDeviceRpcWebSocketRoute). What stays on
  // Dispatchers.IO is CIO's own accept and frame-parse loop, which Ktor does not let a caller move;
  // that is short non-blocking work, so it only waits for a free worker, never for a whole upload.
  private val backgroundScope = CoroutineScope(TrailblazeDispatchers.IO)

  private val runYamlHandler by lazy {
    RunYamlRequestHandler(
      loggingRule = loggingRule,
      backgroundScope = backgroundScope,
      runTrailblazeYaml = runTrailblazeYaml,
      trailblazeDeviceInfoProvider = trailblazeDeviceInfoProvider,
      progressManager = progressManager,
      waitForSettled = waitForSettled,
    ).also { it.prepareRunYamlRequest = prepareRunYamlRequest }
  }

  override suspend fun handle(request: RunYamlRequest): RpcResult<RunYamlResponse> =
    runYamlHandler.handle(request)

  fun startServer(port: Int, wait: Boolean = true) {
    val server = embeddedServer(
      factory = CIO,
      port = port,
      // Loopback only: the host reaches this through an adb forward, which arrives on 127.0.0.1.
      // With no host Ktor binds every interface, and a device on Wi-Fi exposes the port to the
      // whole network.
      host = "127.0.0.1",
    ) {
      install(WebSockets)
      install(ContentNegotiation) {
        json(TrailblazeJsonInstance)
      }

      val screenStateHandler = GetScreenStateRequestHandler(deviceClassifiers, screenStateCaptor)
      val drainSessionHandler = DrainSessionRequestHandler(onDrain)
      val subscribeToProgressHandler = SubscribeToProgressRequestHandler(progressManager)
      val getExecutionStatusHandler = GetExecutionStatusRequestHandler(progressManager)
      val listActiveSessionsHandler = ListActiveSessionsRequestHandler(progressManager)

      routing {
        get("/ping") {
          // Used to make sure the server is available
          call.respondText("""{ "status" : "Running on port $port" }""", ContentType.Application.Json)
        }

        // Register the trail-execution request handler
        registerRpcHandler(this@OnDeviceRpcServer)

        // Register GetScreenState handler for MCP subagent screen state queries.
        // Host readiness polling via OnDeviceRpcClient.waitForReady uses this endpoint —
        // a successful GetScreenState proves HTTP server is up, accessibility service is
        // bound, and the window is populated, subsuming the old EnsureAccessibilityReady RPC.
        // Pass device classifiers so the host can learn the actual device type.
        registerRpcHandler(screenStateHandler)

        // Preferred host transport: one persistent binary channel carrying typed Wire-generated
        // protobuf messages for every RPC. The HTTP/JSON routes remain for compatibility and the
        // explicit rollback mode.
        registerOnDeviceRpcWebSocket(
          handlers = OnDeviceProtoRpcHandlers(
            getScreenState = screenStateHandler::handleBinary,
            runYaml = this@OnDeviceRpcServer::handle,
            drainSession = drainSessionHandler::handle,
            subscribeToProgress = subscribeToProgressHandler::handle,
            getExecutionStatus = getExecutionStatusHandler::handle,
            listActiveSessions = listActiveSessionsHandler::handle,
          ),
        )

        // DrainSession lets the host proactively clear UiAutomation cache before tearing down
        // its persistent driver — prevents the system_server-wedge pattern seen in CI
        // where stale Instrumentation.mUiAutomation kept yielding DeadObjectException across
        // session re-connects. Host-old/APK-new: handler unused. Host-new/APK-old: hits the
        // catch-all 404 below and the host treats it as a no-op.
        registerRpcHandler(drainSessionHandler)

        // GetMemoryInfo lets the host's memory capture read the app under test's heap from the
        // device (GC forced first) instead of over adb. HTTP/JSON only; the host falls back to adb
        // on any failure, including the catch-all 404 from an older runner.
        registerRpcHandler(GetMemoryInfoRequestHandler())

        // Register progress-related handlers for MCP clients (Phase 6)
        registerRpcHandler(subscribeToProgressHandler)
        registerRpcHandler(getExecutionStatusHandler)
        registerRpcHandler(listActiveSessionsHandler)

        // Catch-all for unregistered RPC endpoints
        post("/rpc/{...}") {
          call.respondRpcError(
            status = HttpStatusCode.NotFound,
            errorType = RpcResult.ErrorType.HTTP_ERROR,
            message = "No RPC handler registered for path: ${call.request.local.uri}",
            details = "Available endpoints can be discovered by checking registered handlers."
          )
        }

        // Catch any other unmatched routes
        route("{...}") {
          handle {
            call.respond(HttpStatusCode.NotFound)
          }
        }
      }
    }.start(wait = wait)
  }
}
