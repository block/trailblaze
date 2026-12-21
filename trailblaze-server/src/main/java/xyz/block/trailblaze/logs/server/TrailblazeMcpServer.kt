package xyz.block.trailblaze.logs.server

import ai.koog.agents.core.tools.Tool
import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.agents.core.tools.annotations.InternalAgentToolsApi
import ai.koog.agents.core.tools.reflect.asTools
import ai.koog.serialization.kotlinx.KotlinxSerializer
import ai.koog.serialization.kotlinx.toKoogJSONObject
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.uri
import io.ktor.server.response.respondText
import io.ktor.server.routing.delete
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE
import io.ktor.server.sse.sse
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.server.ServerSession
import io.modelcontextprotocol.kotlin.sdk.server.StdioServerTransport
import io.modelcontextprotocol.kotlin.sdk.server.StreamableHttpServerTransport
import io.modelcontextprotocol.kotlin.sdk.types.McpJson
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.RequestId
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.io.asSink
import kotlinx.io.asSource
import kotlinx.io.buffered
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import xyz.block.trailblaze.history.ToolCallHistory
import xyz.block.trailblaze.history.recordExecution
import xyz.block.trailblaze.devices.TrailblazeDeviceClassifier
import xyz.block.trailblaze.devices.TrailblazeDeviceId
import xyz.block.trailblaze.devices.TrailblazeDevicePort
import xyz.block.trailblaze.logs.client.TrailblazeJsonInstance
import xyz.block.trailblaze.logs.server.ServerEndpoints.logsServerKtorEndpoints
import xyz.block.trailblaze.logs.server.SslConfig.configureForSelfSignedSsl
import xyz.block.trailblaze.logs.server.endpoints.CliRunRequest
import xyz.block.trailblaze.logs.server.endpoints.CliRunResponse
import xyz.block.trailblaze.logs.server.endpoints.CliStatusResponse
import xyz.block.trailblaze.logs.server.endpoints.ScriptingCallbackEndpoint
import xyz.block.trailblaze.mcp.DeviceUnavailableException
import xyz.block.trailblaze.mcp.DeviceClaimRegistry
import xyz.block.trailblaze.mcp.DeviceClaimHooks
import xyz.block.trailblaze.mcp.DisplacedSessionStillClosingException
import xyz.block.trailblaze.mcp.HostLocalToolDispatchingBridge
import xyz.block.trailblaze.mcp.HostLocalToolFailure
import xyz.block.trailblaze.mcp.InFlightToolCall
import xyz.block.trailblaze.mcp.McpDeviceContext
import xyz.block.trailblaze.mcp.McpToolNames
import xyz.block.trailblaze.mcp.TRAILBLAZE_CLI_CLIENT_NAME
import xyz.block.trailblaze.mcp.TrailblazeMcpBridge
import xyz.block.trailblaze.mcp.TrailblazeMcpMode
import xyz.block.trailblaze.mcp.TrailblazeMcpSessionContext
import xyz.block.trailblaze.mcp.models.McpSessionId
import xyz.block.trailblaze.api.ScreenState
import xyz.block.trailblaze.mcp.newtools.ConfigToolSet
import xyz.block.trailblaze.mcp.newtools.DeviceClassifiersProvider
import xyz.block.trailblaze.mcp.newtools.platformOnlyDeviceClassifiers
import xyz.block.trailblaze.mcp.newtools.LogcatToolSet
import xyz.block.trailblaze.mcp.newtools.ToolDiscoveryToolSet
import xyz.block.trailblaze.mcp.newtools.SessionToolSet
import xyz.block.trailblaze.mcp.newtools.StepToolSet
import xyz.block.trailblaze.mcp.resources.registerResources
import xyz.block.trailblaze.mcp.newtools.DeviceManagerToolSet
import xyz.block.trailblaze.mcp.newtools.MultiDeviceToolSet
import xyz.block.trailblaze.mcp.newtools.TrailMcpTool
import xyz.block.trailblaze.mcp.agent.BridgeUiActionExecutor
import xyz.block.trailblaze.mcp.utils.JvmLLMProvidersUtil
import xyz.block.trailblaze.mcp.utils.ScreenStateCaptureUtil
import xyz.block.trailblaze.agent.InnerLoopScreenAnalyzer
import xyz.block.trailblaze.mcp.sampling.LocalLlmSamplingSource
import xyz.block.trailblaze.mcp.toolsets.ToolSetCategory
import xyz.block.trailblaze.mcp.toolsets.ToolSetCategoryMapping
import xyz.block.trailblaze.mcp.utils.KoogToMcpExt.toMcpJsonSchemaObject
import xyz.block.trailblaze.mcp.utils.filterNonNullableRequired
import xyz.block.trailblaze.mcp.utils.simplifyNullableAnyOf
import xyz.block.trailblaze.model.TrailblazeConfig
import xyz.block.trailblaze.toolcalls.toKoogToolDescriptor
import xyz.block.trailblaze.toolcalls.TrailblazeKoogTool.Companion.toTrailblazeToolDescriptor
import xyz.block.trailblaze.toolcalls.HostLocalExecutableTrailblazeTool
import xyz.block.trailblaze.toolcalls.toTrailblazeToolDescriptorWithSource
import xyz.block.trailblaze.toolcalls.TrailblazeTool
import xyz.block.trailblaze.toolcalls.TrailblazeToolDescriptor
import xyz.block.trailblaze.toolcalls.TrailblazeToolRepo
import xyz.block.trailblaze.mcp.utils.McpToolArgumentValidationException
import xyz.block.trailblaze.mcp.utils.McpToolExecutionException
import xyz.block.trailblaze.mcp.utils.TrailblazeToolToMcpBridge
import xyz.block.trailblaze.scripting.callback.JsScriptingCallbackArgumentValidator
import kotlinx.serialization.SerializationException
import xyz.block.trailblaze.model.ResolvedTarget
import xyz.block.trailblaze.model.TrailblazeHostAppTarget
import xyz.block.trailblaze.model.toCustomTrailblazeTools
import xyz.block.trailblaze.model.toTrailblazeToolRepo
import xyz.block.trailblaze.toolcalls.ResolvedAgentToolbox
import xyz.block.trailblaze.toolcalls.ResolvedTargetToolScope
import xyz.block.trailblaze.toolcalls.ResolvedToolExclusions
import xyz.block.trailblaze.toolcalls.getExcludedToolSurfaceForDriver
import xyz.block.trailblaze.toolcalls.resetDeclaredToolSetProblemReporting
import xyz.block.trailblaze.toolcalls.resolveToolScopeForDriver
import xyz.block.trailblaze.report.utils.LogsRepo
import xyz.block.trailblaze.toolcalls.ToolName
import xyz.block.trailblaze.toolcalls.TrailblazeToolSetCatalog
import xyz.block.trailblaze.toolcalls.toolName
import xyz.block.trailblaze.scripting.InProcessScriptedToolLauncher
import xyz.block.trailblaze.scripting.LazyYamlScriptedToolRegistration
import xyz.block.trailblaze.scripting.callback.JsScriptingCallbackBaseUrl
import xyz.block.trailblaze.scripting.callback.JsScriptingCallbackDispatcher
import xyz.block.trailblaze.scripting.fetch.OkHttpFetchExtension
import xyz.block.trailblaze.scripting.subprocess.InlineScriptToolServerSynthesizer
import xyz.block.trailblaze.scripting.subprocess.LaunchedSubprocessRuntime
import xyz.block.trailblaze.scripting.subprocess.McpSubprocessRuntimeLauncher
import xyz.block.trailblaze.scripting.subprocess.SubprocessToolRegistrar
import xyz.block.trailblaze.tracing.TrailblazeTracer
import xyz.block.trailblaze.util.Console
import java.io.File
import kotlin.reflect.KClass
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import ai.koog.prompt.executor.clients.LLMClient
import xyz.block.trailblaze.llm.TrailblazeLlmModel
import xyz.block.trailblaze.llm.TrailblazeLlmModelList
import xyz.block.trailblaze.AgentMemory
import xyz.block.trailblaze.logs.client.LogEmitter
import xyz.block.trailblaze.logs.client.NoOpLogEmitter
import xyz.block.trailblaze.logs.client.ScreenStateLogger
import xyz.block.trailblaze.logs.client.TrailblazeLog
import xyz.block.trailblaze.logs.client.TrailblazeLogger
import xyz.block.trailblaze.logs.client.TrailblazeSession
import xyz.block.trailblaze.toolcalls.TrailblazeToolExecutionContext
import xyz.block.trailblaze.toolcalls.TrailblazeToolResult
import xyz.block.trailblaze.logs.model.SessionId
import xyz.block.trailblaze.logs.client.SessionSecrets
import xyz.block.trailblaze.toolcalls.REDACTED_TOOL_ARG_PLACEHOLDER
import xyz.block.trailblaze.toolcalls.withCredentialFieldsMasked
import xyz.block.trailblaze.toolcalls.toolsYamlWithSecretsMasked
import xyz.block.trailblaze.yaml.TrailblazeYaml
import xyz.block.trailblaze.logs.model.TraceId
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import xyz.block.trailblaze.devices.TrailblazeDevicePlatform
import xyz.block.trailblaze.devices.TrailblazeDriverType
import kotlin.coroutines.EmptyCoroutineContext

/**
 * Snapshot of a single MCP session for debug UI display.
 */
data class McpSessionSnapshot(
  val sessionId: String,
  val mode: TrailblazeMcpMode,
  val associatedDeviceId: TrailblazeDeviceId?,
  val clientName: String?,
  val isRecording: Boolean,
  val currentTrailName: String?,
  val createdAtMillis: Long?,
)

/**
 * Observable state of the MCP server for debug UI.
 */
data class McpServerDebugState(
  val isRunning: Boolean = false,
  val serverStartTimeMillis: Long = 0L,
  val sessions: List<McpSessionSnapshot> = emptyList(),
)

/** Read the build version from the classpath (same properties file TrailblazeVersion uses). */
private fun readVersionFromClasspath(): String? {
  return try {
    val props = java.util.Properties()
    TrailblazeMcpServer::class.java.getResourceAsStream("/version.properties")?.use { props.load(it) }
    val version = props.getProperty("version") ?: return null
    val variant = props.getProperty("variant")
    val base = "v$version"
    if (variant != null) "$base ($variant)" else base
  } catch (_: Exception) {
    null
  }
}

class TrailblazeMcpServer(
  val logsRepo: LogsRepo,
  val mcpBridge: TrailblazeMcpBridge,
  val trailsDirProvider: () -> File,
  val targetTestAppProvider: () -> TrailblazeHostAppTarget,
  val homeCallbackHandler: ((parameters: Map<String, List<String>>) -> Result<String>)? = null,
  val additionalToolsProvider: (TrailblazeMcpSessionContext, Server) -> ToolRegistry = { _, _ -> ToolRegistry {} },
  /** Optional callback to handle CLI run requests (for CLI integration) */
  var onRunRequest: (suspend (CliRunRequest, onProgress: (String) -> Unit) -> CliRunResponse)? = null,
  /**
   * Optional callback for the daemon-side CLI fast path. When set,
   * `POST /cli/exec` routes incoming argv through this callback so the daemon can
   * run a whitelisted subcommand in-process and skip the CLI's JVM cold start.
   */
  var onCliExecRequest: (suspend (xyz.block.trailblaze.logs.server.endpoints.CliExecRequest) -> xyz.block.trailblaze.logs.server.endpoints.CliExecResponse)? = null,
  /** Additional daemon-owned workloads that make automatic restart unsafe. */
  var additionalActiveRunSummaries: () -> List<String> = { emptyList() },

  /**
   * Optional provider for the LLM client to use for local sampling.
   * When provided, enables the Koog agent to use Trailblaze's configured LLM
   * instead of requiring MCP client sampling support.
   *
   * If null, the agent will only work with MCP clients that support sampling.
   */
  val llmClientProvider: (() -> LLMClient?)? = null,
  /**
   * Optional provider for the LLM model configuration.
   * Required alongside [llmClientProvider] for local LLM sampling.
   */
  val llmModelProvider: (() -> TrailblazeLlmModel?)? = null,
  /** Provider for all supported LLM model lists (for the trailblaze://llm/providers resource). */
  val llmModelListsProvider: () -> Set<TrailblazeLlmModelList>,
  /**
   * Resolves the bound device's classifiers when the `trail` tool lowers a unified trail's
   * per-classifier recordings. The default knows only the device's platform, which cannot resolve a
   * step recorded under a sub-category key (`android-phone:`) — and the deterministic MCP executor
   * has no LLM fallback, so such a step just fails. A host wires in the real device probe (see
   * `HostProbedDeviceClassifiers`); embedders without a host keep the platform-only default.
   */
  val deviceClassifiersProvider: DeviceClassifiersProvider = platformOnlyDeviceClassifiers,
  /** Told as devices are claimed and released; a host uses it to lease remote devices. */
  val deviceClaimHooks: DeviceClaimHooks? = null,
  private val additionalCliCapabilities: Set<String> = emptySet(),
) {
  /**
   * Default operating mode for new MCP sessions.
   *
   * - [TrailblazeMcpMode.TRAILBLAZE_AS_AGENT]: Trailblaze handles LLM reasoning internally.
   *   Appropriate when Trailblaze is running with a provider/model already configured.
   * - [TrailblazeMcpMode.MCP_CLIENT_AS_AGENT]: MCP client handles all LLM reasoning.
   *   Recommended when no Trailblaze-side LLM is configured — the connected MCP client
   *   (Claude Code, Goose, etc.) supplies the model.
   */
  var defaultMode: TrailblazeMcpMode = TrailblazeMcpMode.TRAILBLAZE_AS_AGENT

  /** Tracks exclusive device claims across MCP sessions. */
  val deviceClaimRegistry = DeviceClaimRegistry(
    inFlightLookup = { sessionId -> sessionContexts[sessionId]?.currentToolCall },
    clientInfoLookup = { sessionId ->
      sessionContexts[sessionId]?.let { ctx ->
        DeviceClaimRegistry.ClaimingClientInfo(
          mcpClientName = ctx.mcpClientName,
          origin = ctx.origin,
        )
      }
    },
    hooks = deviceClaimHooks,
  )

  companion object {
    /**
     * Slack between the nested-callback budget and the per-call cap below. Has to cover the two
     * 2s buffers `McpSubprocessSpawner` stacks on that budget (the subprocess's client fetch
     * timeout, then the daemon's outer `tools/call`) plus the transport hops between them, so
     * the innermost deadline is always the one that fires and names the slow tool.
     */
    private const val CALLBACK_LADDER_HEADROOM_MS: Long = 10_000L

    /**
     * Maximum time an MCP tool call can execute before being cancelled.
     * Prevents indefinite hangs when a device session crashes mid-execution
     * (broken driver connection, dead Maestro session, etc.), so the MCP client
     * always gets a response.
     *
     * Derived rather than chosen, because a scripted tool that composes other tools runs
     * *inside* this cap: it holds the daemon for the whole nested-callback budget
     * ([ScriptingCallbackEndpoint.DEFAULT_CALLBACK_TIMEOUT_MS]) plus the buffers the subprocess
     * ladder stacks above it. A cap below that ladder makes the longer budget unreachable over
     * MCP, and expires as a bare coroutine cancellation — so the caller is told its run was
     * cancelled instead of being told which tool ran long. [CALLBACK_LADDER_HEADROOM_MS] keeps
     * this above the ladder; `McpProxyForwardTimeoutOutlastsCallbackBudgetTest` keeps it below
     * the proxy hop that encloses it.
     */
    const val MCP_TOOL_EXECUTION_TIMEOUT_MS: Long =
      ScriptingCallbackEndpoint.DEFAULT_CALLBACK_TIMEOUT_MS + CALLBACK_LADDER_HEADROOM_MS

    /**
     * [MCP_TOOL_EXECUTION_TIMEOUT_MS] for the budget actually in effect, which is what a tool call
     * is bounded by.
     *
     * The constant above can only be derived from the *default* callback budget, because it is a
     * `const`. Every other rung of the ladder reads
     * [JsScriptingCallbackDispatcher.CALLBACK_TIMEOUT_MS_PROPERTY] at runtime, so a raised property
     * used to move the callback dispatch and the subprocess buffers while this cap stayed put — and
     * the cap is the innermost of the three, so it cancelled the call first and the longer budget
     * the operator asked for was unreachable over MCP. Resolved per call for the same reason the
     * dispatcher resolves per dispatch: a test can flip the property without rebuilding the server.
     *
     * Raising the property past the caller's own deadline is still the operator's problem —
     * `TRAILBLAZE_MCP_REQUEST_TIMEOUT_MS` has to be raised alongside it. That is documented with
     * the property, not enforced here. Both callers honour that variable: a CLI command and the
     * MCP proxy's forwarding client. The proxy used to pin the compile-time default instead, which
     * left an external agent no way to follow a raised cap.
     */
    fun resolveMcpToolExecutionTimeoutMs(): Long =
      JsScriptingCallbackDispatcher.resolveTimeoutMs() + CALLBACK_LADDER_HEADROOM_MS

    /** Timeout for ending a session during disconnect cleanup to prevent blocking the close callback. */
    private const val SESSION_END_TIMEOUT_MS = 5_000L

    /**
     * Deadline for the scripted descriptor collection inside [registerTools]. The cold
     * runtime build (device discovery, in-process QuickJS launches, per-inline-tool `bun`
     * subprocess MCP handshakes) has no internal deadline of its own, and it runs inside
     * `runBlocking` — a separate job tree the per-call [MCP_TOOL_EXECUTION_TIMEOUT_MS]
     * cancellation cannot reach (the dispatcher thread is parked, never at a suspension
     * point). Generous enough for a healthy cold build on a slow emulator; on expiry the
     * session degrades to its class-backed surface and the next refresh retries.
     */
    private const val DESCRIPTOR_COLLECTION_TIMEOUT_MS = 3 * 60 * 1000L

    /** Interval between SSE keepalive comments to prevent idle connection timeouts. */
    private val SSE_HEARTBEAT_PERIOD = 15.seconds

    /**
     * How long a session whose notification stream closed may stay silent before it is closed as
     * abandoned. Long enough for a client to reconnect a dropped stream.
     */
    private const val ABANDONED_SESSION_GRACE_MS = 60_000L

    /** How long a session's scripted-tool runtime may go unused before its subprocesses are shut down. */
    private const val SCRIPT_TOOL_RUNTIME_IDLE_MS = 10 * 60_000L

    /** Bounds a device takeover's wait for another closer, so a hung teardown can't hang the takeover too. */
    private const val TERMINATE_WAIT_FOR_CLOSE_MS = 30_000L

    /**
     * Thread-local to track the current MCP session ID during request processing.
     * This allows tools to look up the correct session context for sending notifications.
     *
     * NOTE: This is the MCP HTTP session ID, NOT the Trailblaze automation session ID.
     *
     * Propagated across coroutine context switches via [asContextElement] in the POST handler.
     */
    val currentMcpSessionId = ThreadLocal<String>()

    /**
     * Tracks the most recent active MCP session ID for STDIO transport only.
     * For HTTP multi-session, the thread-local [currentMcpSessionId] is authoritative.
     * This must NOT be used as a fallback in multi-session HTTP mode because it would
     * route tool execution to the wrong session under concurrency.
     *
     * NOTE: This is the MCP HTTP session ID, NOT the Trailblaze automation session ID.
     */
    @Volatile
    var lastActiveMcpSessionId: String? = null
  }

  /**
   * Result of [pinMostRecentUnboundMcpSession]. A non-error signal — callers
   * (CLI side) print a one-line confirmation for `Pinned`, stay quiet on
   * `NoCandidates`, log on `DeviceNotFound`, and report a typo on
   * `ExplicitSessionNotFound`.
   */
  sealed class PinResult {
    /** The named session has been pinned to [deviceId]. */
    data class Pinned(
      val sessionId: String,
      val mcpClientName: String?,
      val deviceId: TrailblazeDeviceId,
    ) : PinResult()

    /**
     * No real-MCP-client sessions (`mcpClientName != "TrailblazeCLI"`) were
     * found that hadn't already bound a device. This is the common case when
     * nobody has Claude Desktop / Cursor open — completely silent on the CLI.
     */
    data object NoCandidates : PinResult()

    /** [deviceSpec] couldn't be resolved to a known device. */
    data class DeviceNotFound(val deviceSpec: String) : PinResult()

    /**
     * The caller passed an explicit `--mcp-session <id>` that does not match
     * any current unbound real-MCP-client session. Distinct from
     * [NoCandidates] because the user did something deliberate — staying
     * silent would mask a typo'd id.
     */
    data class ExplicitSessionNotFound(val explicitSessionId: String) : PinResult()
  }

  // Per-session progress token tracking - use String keys for reliable ConcurrentHashMap behavior
  private val sessionContexts = ConcurrentHashMap<String, TrailblazeMcpSessionContext>()

  // Track sessions by their MCP server session object (needed for per-session notifications)
  private val sessionServerSessions = ConcurrentHashMap<String, ServerSession>()

  // Track the SDK [Server] instance per MCP session. Each Streamable-HTTP / STDIO
  // client gets its own [Server] (created in [createSessionForClient] /
  // [startStdioMcpServer]); we cache it so out-of-band events (target changes,
  // mid-session re-registration) can locate the right [Server] without having
  // to thread the closure variable through every callsite. Cleaned up alongside
  // [sessionContexts] in the session-close paths.
  private val sessionMcpServers = ConcurrentHashMap<String, Server>()

  // Custom SSE notification channels per session - bypasses SDK transport limitations
  // When client opens GET /mcp for notifications, we store the SSE session here
  // and forward notifications directly to it (in addition to SDK's notification())
  private val sseNotificationChannels = ConcurrentHashMap<String, Channel<String>>()

  // Track session creation time for timing diagnostics
  private val sessionCreationTimes = ConcurrentHashMap<String, Long>()

  // Track server startup time for uptime reporting
  private var serverStartTimeMillis: Long = 0L

  // Observable debug state for the Dev Debug UI
  private val _mcpServerDebugStateFlow = MutableStateFlow(McpServerDebugState())
  val mcpServerDebugStateFlow: StateFlow<McpServerDebugState> =
    _mcpServerDebugStateFlow.asStateFlow()

  private fun emitDebugState() {
    val sessions =
      sessionContexts.map { (id, ctx) ->
        McpSessionSnapshot(
          sessionId = id,
          mode = ctx.mode,
          associatedDeviceId = ctx.associatedDeviceId,
          clientName = ctx.mcpClientName,
          isRecording = ctx.isRecordingActive(),
          currentTrailName = ctx.getCurrentTrailName(),
          createdAtMillis = sessionCreationTimes[id],
        )
      }
    val newState =
      McpServerDebugState(
        isRunning = serverStartTimeMillis > 0,
        serverStartTimeMillis = serverStartTimeMillis,
        sessions = sessions,
      )
    _mcpServerDebugStateFlow.value = newState
    Console.log(
      "[MCP DEBUG] State updated: running=${newState.isRunning}, " +
        "sessions=${sessions.size} [${sessions.joinToString { "${it.clientName ?: "?"} -> ${it.associatedDeviceId?.instanceId ?: "no-device"}" }}]"
    )
  }

  /**
   * Resolves the in-scope device for a registration callback. Prefers the
   * per-call [McpDeviceContext.currentDeviceId] ThreadLocal (set on each
   * `tools/call` dispatch via `asContextElement`) so multi-device MCP
   * sessions hit the device that's about to run the tool — and falls back
   * to the session's bound device when called outside a dispatched tool
   * (registration time, lambdas evaluated lazily, etc.).
   *
   * Shared by every register-side lambda that needs the active device.
   * Keeping the resolution in one place means any future change (e.g.
   * adding a third tier, swapping the ThreadLocal key, threading more
   * context through) lands once, not at every callsite.
   */
  private fun activeDeviceId(
    sessionContext: TrailblazeMcpSessionContext,
  ): TrailblazeDeviceId? = sessionContext.dispatchedDeviceId()

  /**
   * Resolves the effective target app for the bound device. Prefers the
   * per-device session override (set via `--target` / setSessionTargetForBoundDevice)
   * when [deviceId] is supplied; otherwise falls back to the daemon-wide
   * setting.
   *
   * Pass `null` only from surfaces that genuinely have no device context —
   * callers building a per-device tool list MUST pass the bound device, or
   * the daemon-wide setting will silently shadow the override and YAML-
   * defined tools (only included via the resolved target's trailmap
   * toolsets) will be dropped from the dispatch gate.
   *
   * Visibility is `internal` (not `private`) so a same-module test can pin
   * the per-device override → daemon-wide fallback → null chain end-to-end
   * without spinning up the full registerTools pipeline.
   */
  internal fun findCurrentTarget(deviceId: TrailblazeDeviceId? = null): TrailblazeHostAppTarget? {
    // When [deviceId] is supplied, the bridge's `getSessionTargetAppIdForDevice`
    // contract already returns per-device override OR daemon-wide fallback —
    // see `TrailblazeMcpBridgeImpl.getSessionTargetAppIdForDevice` and the
    // interface KDoc on `TrailblazeMcpBridge`. So the device-scoped resolver
    // is the single source of truth for any caller with a device context.
    // No device → genuinely no per-device context; the daemon-wide setting is
    // the only thing we can read.
    val targetId = if (deviceId != null) {
      mcpBridge.getSessionTargetAppIdForDevice(deviceId)
    } else {
      mcpBridge.getCurrentAppTargetId()
    }
    // Hoist availableTargets once: it's used both for the resolution lookup
    // below AND for the diagnostic log on null resolution. The bridge impl
    // can rebuild discovery on this call (walks `trailblazeDeviceManager.
    // availableAppTargets`), so double-fetching on the no-resolution path
    // adds work to the very state — empty / unresolvable target — that's
    // already the unhappy path.
    val available = mcpBridge.getAvailableAppTargets()
    val resolved = targetId?.let { id -> available.firstOrNull { it.id == id } }
    // Diagnostic for the "Tool not valid for the current device/target"
    // case — when the gate rejects a tool, the only existing signal is
    // `target=null` in the inner-agent log, which doesn't tell oncall
    // whether the deviceId was missing, the resolver returned null, or
    // the resolved id wasn't registered. Emitted only on null resolution
    // so the happy path stays quiet.
    if (resolved == null) {
      Console.log(
        "[findCurrentTarget] no resolution: deviceId=${deviceId?.instanceId} " +
          "targetId=$targetId available=${available.map { it.id }}",
      )
    }
    return resolved
  }

  /**
   * Target-collection failures already reported, so [collectBoundTargetTools] doesn't repeat one.
   *
   * Same reason the `tool_sets:` problems are deduped, and the same cadence: this collector runs
   * per request — once per `blaze()` pre-validation and again whenever the session repo recomposes
   * — so a target that stays malformed would print on every step, at a severity quiet mode does not
   * suppress. Cleared with the tool-scope reporter when a session is created, so the next client
   * hears about it.
   */
  private val reportedTargetToolFailures = ConcurrentHashMap.newKeySet<String>()

  private fun reportTargetToolFailureOnce(key: String, message: String) {
    if (reportedTargetToolFailures.add(key)) {
      Console.info(message)
    }
  }

  /**
   * One pass over every bound target, producing both halves of [BoundTargetTools].
   *
   * A daemon session can have several targets bound at once. The declared set has to stay full: it
   * becomes `registeredAppSpecific*` on [CustomTrailblazeTools], which also backs
   * `allForSerializationTools()` — the YAML *decoder* registry. Subtracting exclusions there turns
   * "declared but not advertised" into "recorded trail fails to parse". So opt-outs travel
   * separately, and only narrow the dispatchable surface.
   *
   * Per-target `runCatching` rather than one `try` around the whole loop: a single malformed target
   * used to zero out every other target's contribution, silently.
   */
  private fun collectBoundTargetTools(driverType: TrailblazeDriverType): BoundTargetTools {
    val allClasses = mutableSetOf<KClass<out TrailblazeTool>>()
    val allScripted = mutableSetOf<ToolName>()
    val keptClasses = mutableSetOf<KClass<out TrailblazeTool>>()
    val keptScripted = mutableSetOf<ToolName>()
    val targets = runCatching { mcpBridge.getAvailableAppTargets() }.getOrElse {
      reportTargetToolFailureOnce(
        key = "list-targets|$it",
        message = "[TrailblazeMcpServer] Could not list app targets for custom tools: $it",
      )
      emptySet()
    }
    for (target in targets) {
      runCatching {
        val classes = target.getCustomToolsForDriver(driverType)
        val scripted = target.getCustomScriptedToolNamesForDriver(driverType)
        val excluded = target.getExcludedToolSurfaceForDriver(driverType)
        allClasses += classes
        allScripted += scripted
        keptClasses += classes - excluded.toolClasses
        keptScripted += scripted - excluded.scriptedToolNames
      }.onFailure {
        reportTargetToolFailureOnce(
          key = "${target.id}|${driverType.yamlKey}|$it",
          message = "[TrailblazeMcpServer] Custom tool loading failed for '${target.id}': $it",
        )
      }
    }
    return BoundTargetTools(
      declared = ResolvedAgentToolbox(allClasses, allScripted),
      excluded = ResolvedToolExclusions(
        toolClasses = allClasses - keptClasses,
        scriptedToolNames = allScripted - keptScripted,
      ),
    )
  }

  /**
   * What the session's bound targets contribute, split into what they DECLARE and what they've
   * opted OUT of — the two answers have different destinations, so they're computed together in one
   * pass over the targets rather than by walking them twice.
   */
  private data class BoundTargetTools(
    /**
     * Every bound target's tools, unioned, with NO exclusions applied. Stays full because it
     * becomes `registeredAppSpecific*`, which backs the YAML decoder registry — see
     * [collectBoundTargetTools].
     */
    val declared: ResolvedAgentToolbox,
    /**
     * Tools some bound target opted out of and **no** bound target still declares.
     *
     * Not a flat union of every target's `excluded_tools:` — that would let one target's opt-out
     * delete a tool another target legitimately declares. Computing "declared by someone who
     * didn't exclude it" first and reporting only the remainder keeps both halves true.
     */
    val excluded: ResolvedToolExclusions,
  )

  /**
   * Resolves the TrailblazeTool classes advertised to a session as first-class MCP
   * tools: the CURRENT target's driver-filtered surface — the same resolution the
   * inner-agent tools provider uses (bridge-supplied driver replacements for
   * WEB/Playwright-style drivers; otherwise the target's declared trailmap toolsets
   * via [TrailblazeToolSetCatalog.resolveForDriver], plus the target's custom tools,
   * minus its excluded surface).
   *
   * Returns empty when no driver is bound yet — the device/driver is what determines
   * which tools can run, so nothing is advertised until a device connects (the
   * device-connect hook re-registers and fires `tools/list_changed`).
   *
   * Visible as `internal` so a same-module unit test can pin the scoping without
   * spinning up the full registerTools pipeline.
   */
  internal fun resolveTargetScopedToolClasses(
    sessionContext: TrailblazeMcpSessionContext,
    /**
     * The scope the caller already resolved for this same (target, driver), when it has one.
     * The inner-agent tools provider resolves it a few lines before calling this, and re-deriving
     * it here repeated the whole catalog merge on every request. Null means "resolve it here",
     * which is what the `tools/list` path does.
     */
    preResolvedScope: ResolvedTargetToolScope? = null,
  ): Set<KClass<out TrailblazeTool>> = try {
    val driverType = mcpBridge.getDriverType()
    if (driverType == null) {
      // The most common "client sees no target-scoped tools" cause — no device bound
      // yet, so the driver (which determines runnable tools) is unknown. Logged so it's
      // distinguishable from a genuine "resolved 0 tools" outcome.
      Console.log(
        "[TrailblazeMcpServer] No driver bound (no device connected) — advertising no target-scoped tools",
      )
      emptySet()
    } else {
      val activeTarget = findCurrentTarget(activeDeviceId(sessionContext))
      // Same scope every session repo resolves from, so what external MCP clients are offered
      // matches what the session can dispatch.
      // Accept the caller's scope only if it is for the target and driver this call just resolved.
      // The provider that passes one is re-evaluated per request to pick up mid-session device and
      // target changes, so the two can disagree: if the target is deselected or switched between
      // the caller resolving and this running, a stale scope would advertise the OLD target's tools
      // while the log line below names the new one. Falling back to a fresh resolve is always safe.
      val scope = preResolvedScope
        ?.takeIf { it.targetId == activeTarget?.id && it.driverType == driverType }
        ?: activeTarget?.resolveToolScopeForDriver(driverType)
      val resolved = targetToolClasses(driverType, scope, withExclusions = true)
      Console.log(
        "[TrailblazeMcpServer] Target-scoped MCP tool surface: ${resolved.size} tools " +
          "(driver=$driverType, target=${activeTarget?.id}, " +
          "toolSets=${scope?.declaredToolSetIds}, custom=${scope?.customToolClasses?.size ?: 0}, " +
          "excluded=${scope?.excluded?.toolClasses?.size ?: 0})",
      )
      resolved
    }
  } catch (e: Exception) {
    // Degrade to an empty surface rather than failing registration, but log the whole
    // throwable (not just the message, which is often null) — silently advertising zero
    // tools is otherwise indistinguishable from a legitimately empty target.
    Console.log("[TrailblazeMcpServer] Target-scoped tool resolution failed, advertising no target-scoped tools: $e")
    emptySet()
  }

  /**
   * Every tool name a direct call may run on this session's device: what the current target and
   * driver register, with neither the `surfaceToLlm` filter nor the target's `excluded_tools:`
   * applied. Both of those trim only the LLM's menu; recordings, `ctx.tools` and direct calls
   * (`step(tools=…)`, `trailblaze tool`) still run the tools they hide.
   *
   * Same resolution as [resolveTargetScopedToolClasses], read before exclusions, plus whatever the
   * session's tool repo has registered (its scripted and dynamic tools). Empty when no driver is
   * bound. A [xyz.block.trailblaze.toolcalls.TrailblazeToolClass.callableOnlyFromTools] tool may appear here when a target lists
   * it; trail YAML refuses it at decode, before this set is read.
   */
  internal fun resolveDirectlyCallableToolNames(
    sessionContext: TrailblazeMcpSessionContext,
    sessionToolRepo: TrailblazeToolRepo?,
  ): Set<String> = try {
    val driverType = mcpBridge.getDriverType()
    if (driverType == null) {
      emptySet()
    } else {
      val scope = findCurrentTarget(activeDeviceId(sessionContext))?.resolveToolScopeForDriver(driverType)
      buildSet {
        targetToolClasses(driverType, scope, withExclusions = false).mapTo(this) { it.toolName().toolName }
        // Excluded scripted tools stay out: the session never launches them, so they could not run.
        scope?.let {
          (it.fromTrailmap.scriptedToolNames + it.customScriptedToolNames - it.excluded.scriptedToolNames)
            .mapTo(this) { name -> name.toolName }
        }
        sessionToolRepo?.let { repo ->
          repo.getRegisteredTrailblazeTools().mapTo(this) { it.toolName().toolName }
          repo.getRegisteredDynamicTools().keys.mapTo(this) { it.toolName }
        }
      }
    }
  } catch (e: Exception) {
    // The step gate also accepts the LLM's menu, so a failure here only loses the hidden tools.
    Console.log("[TrailblazeMcpServer] Directly-callable tool resolution failed: $e")
    emptySet()
  }

  /**
   * The class-backed tools [scope] gives [driverType], with or without the target's
   * `excluded_tools:`. A driver-specific replacement set (Playwright-native for WEB) stands in for
   * the trailmap's class-backed tools; the target's own customs still apply around it.
   */
  private fun targetToolClasses(
    driverType: TrailblazeDriverType,
    scope: ResolvedTargetToolScope?,
    withExclusions: Boolean,
  ): Set<KClass<out TrailblazeTool>> {
    // Empty for Android/iOS, where the trailmap-declared toolsets apply.
    val bridgeToolClasses = mcpBridge.getInnerAgentBuiltInToolClasses()
    return when {
      bridgeToolClasses.isNotEmpty() -> (scope?.customToolClasses.orEmpty() + bridgeToolClasses) -
        (if (withExclusions) scope?.excluded?.toolClasses.orEmpty() else emptySet())
      scope == null -> alwaysEnabledSurfaceForDriver(driverType).toolClasses
      withExclusions -> scope.toolClasses
      else -> scope.fromTrailmap.toolClasses + scope.customToolClasses
    }
  }

  private fun buildSyntheticDeviceInfo(
    deviceId: TrailblazeDeviceId,
    driverType: TrailblazeDriverType,
    classifiers: List<TrailblazeDeviceClassifier> = emptyList(),
  ): xyz.block.trailblaze.devices.TrailblazeDeviceInfo {
    val (width, height) = when (driverType.platform) {
      TrailblazeDevicePlatform.WEB -> 1440 to 900
      else -> 1080 to 2400
    }
    return xyz.block.trailblaze.devices.TrailblazeDeviceInfo(
      trailblazeDeviceId = deviceId,
      trailblazeDriverType = driverType,
      widthPixels = width,
      heightPixels = height,
      classifiers = classifiers,
      initialLocale = (mcpBridge as? HostLocalToolDispatchingBridge)?.initialLocale(deviceId),
    )
  }

  private fun daemonToolSessionId(
    mcpSessionId: String,
    deviceId: TrailblazeDeviceId,
  ): SessionId = SessionId.sanitized("mcp_${mcpSessionId}_${deviceId.instanceId}")

  private suspend fun clearSessionScriptToolRuntime(sessionId: String) {
    shutDownSessionScriptToolRuntime(sessionScriptToolRuntimeBySession.remove(sessionId) ?: return, sessionId)
  }

  private suspend fun shutDownSessionScriptToolRuntime(state: SessionScriptToolRuntimeState, sessionId: String) {
    runCatching { state.runtime?.shutdownAll() }
      .onFailure {
        Console.log("[TrailblazeMcpServer] Failed to shut down scripted runtime for $sessionId: ${it.message}")
      }
    disposeInProcessRegistrations(state.inProcessRegistrations, sessionId)
  }

  /**
   * Free each in-process QuickJS engine (idempotent; otherwise the engine + its retained JS
   * allocations leak for the daemon's lifetime).
   *
   * `NonCancellable` because a cancelled caller is one of the ways this is reached, and
   * [LazyYamlScriptedToolRegistration.dispose] suspends — in a cancelled context it would throw
   * before freeing anything, and the `runCatching` would file that away as a disposal that failed.
   */
  private suspend fun disposeInProcessRegistrations(
    registrations: List<LazyYamlScriptedToolRegistration>,
    sessionId: String,
  ) = withContext(NonCancellable) {
    for (reg in registrations) {
      runCatching { reg.dispose() }
        .onFailure {
          Console.log(
            "[TrailblazeMcpServer] Failed to dispose in-process scripted tool " +
              "'${reg.name.toolName}' for $sessionId: ${it.message}",
          )
        }
    }
  }

  private suspend fun ensureSessionScriptToolRuntime(sessionId: String): SessionScriptToolRuntimeState? {
    if (closingMcpSessionIds.containsKey(sessionId)) return null
    val mutex = sessionScriptToolRuntimeMutexes.getOrPut(sessionId) { Mutex() }
    return mutex.withLock {
      if (closingMcpSessionIds.containsKey(sessionId)) return@withLock null
      val sessionContext = sessionContexts[sessionId] ?: return@withLock null
      val deviceId = sessionContext.associatedDeviceId ?: return@withLock null
      val target = findCurrentTarget(deviceId) ?: run {
        clearSessionScriptToolRuntime(sessionId)
        return@withLock null
      }
      // Inline scripted tools (target.tools:) — synthesized as a subprocess below. We no longer bail
      // when this is empty: a session with NO inline tools can still need the catalog/framework
      // scripted tools (e.g. openUrl) launched in-process. The combined-empty check happens after we
      // know what the catalog can deliver.
      val inlineTools = target.getInlineScriptTools()

      val driverType = resolveDriverTypeForDevice(deviceId) ?: return@withLock null

      // The device's classifiers gate tools that declare `trailblaze/requiredClassifiers`. Probed
      // once per (session, device) and re-checked in the background; a changed answer rebuilds
      // this runtime through the same ensure-then-refresh a target switch uses, with none of the
      // session's calls running. See [SessionDeviceClassifications].
      val sessionClassifiers = sessionDeviceClassifications.resolve(
        sessionId = sessionId,
        deviceId = deviceId,
        scope = sessionContext.sendProgressNotificationsScope,
        gate = runtimeRebuildGate(sessionId),
        onChanged = { rebuildForChangedClassifiers(sessionId, deviceId) },
      )

      val existing = sessionScriptToolRuntimeBySession[sessionId]
      if (
        existing != null &&
        existing.deviceId == deviceId &&
        existing.targetId == target.id &&
        existing.driverType == driverType &&
        existing.classifiers == sessionClassifiers
      ) {
        existing.lastUsedAtMs = System.currentTimeMillis()
        return@withLock existing
      }
      if (existing != null) {
        clearSessionScriptToolRuntime(sessionId)
      }

      // Resolve the active target's declared toolsets (e.g. the `wikipedia` trailmap's
      // `platforms.android.tool_sets: [wikipedia_extras]`) so tool names that arrive via a
      // toolset reference — not via the trailmap's `target.tools:` array — end up registered in
      // the session's dispatch repo. Without this, such a tool is visible in the toolbox and the
      // inner-agent descriptor list but `StepToolSet` rejects it with "Unknown tool". Same
      // catalog + driverType + toolSetIds inputs the inner-agent provider uses, plumbed through
      // to the dispatch repo too.
      //
      // Workspace-authored toolset ids resolve correctly here because
      // `AppTargetDiscovery.discover()` registers the workspace-aware merged toolset map
      // into `TrailblazeToolSetCatalog`'s overlay (see `registerWorkspaceToolSets` on the
      // catalog). `resolveForDriver` reads `defaultEntries()`, which merges the classpath
      // cache with that overlay — so both classpath-bundled and workspace toolsets are
      // visible at session-init time. Pinned by
      // toolset resolution tests in `AppTargetDiscoveryTest`.
      val scope = target.resolveToolScopeForDriver(driverType)
      // Scripted tools the active targets declare via `platforms.<p>.tools:` / a toolset, beyond the
      // trailmap-resolved set. So a scripted name surfaced
      // by `getAgentToolboxForDriver` / discovery is also REGISTERED for dispatch here (the dispatch
      // repo classifies it as scripted instead of "Unknown tool") AND handed to the launcher below so
      // its bundle actually loads. Closes the inclusion-side advertise≠execute gap for scripted tools.
      val boundTools = collectBoundTargetTools(driverType)
      val customSurface = boundTools.declared
      // A sibling's opt-out only removes what the ACTIVE target's own scope doesn't already supply.
      // Without this subtraction a sibling declaring and excluding, say, `eraseText` stripped it
      // from this session even though the active target gets it from the always-enabled
      // `core_interaction` toolset — one target's config deleting another's tool, which is exactly
      // what `BoundTargetTools.excluded` is constructed to avoid. Being declared by a bound target
      // is not the only way a tool legitimately reaches the session; the active trailmap is.
      val siblingExcluded = ResolvedToolExclusions(
        toolClasses = boundTools.excluded.toolClasses - scope.toolClasses,
        scriptedToolNames = boundTools.excluded.scriptedToolNames - scope.scriptedToolNames,
      )
      // Scripted names to launch: what the bound targets declare, minus what they opted out of.
      // No point bundling a tool the session won't dispatch.
      val customScriptedToolNames = customSurface.scriptedToolNames - siblingExcluded.scriptedToolNames
      // Same composer on-device rules and the host runner use, so this target resolves to the same
      // tools on the daemon as it does on device. Previously this passed the trailmap-resolved names
      // as ADDITIONS to the whole catalog, which is the shape that over-included on device.
      val toolRepo = scope.toCustomTrailblazeTools(
        // A daemon session can have several targets bound. The OTHER targets' tools ride in here,
        // across both backings — dropping the scripted ones makes them dispatch as
        // "Unknown tool", and leaving scripted names launched-but-unregistered makes
        // `advertisedDynamic()` advertise them unconditionally.
        //
        // Full declared set, exclusions NOT pre-subtracted: this becomes the decoder registry as
        // well as the dispatch surface, and a recorded trail naming an excluded tool must still
        // parse. The opt-outs ride separately, below.
        additional = ResolvedAgentToolbox(
          toolClasses = customSurface.toolClasses +
            // The driver-specific replacement set (Revyl and Playwright — NOT Compose, whose
            // trailmaps declare their own `compose_*` toolsets and whose inner agent is served by
            // `getInnerAgentToolClasses` instead; see McpDriverToolSurfaces). The trailmap's own
            // toolsets are filtered out for those drivers, so without these the agent has nothing
            // to drive the device with — no `revyl_tap`, no `revyl_type`. The non-runtime advertise
            // path already folds them in; this is the dispatch side of the same thing.
            mcpBridge.getInnerAgentBuiltInToolClasses(),
          scriptedToolNames = customSurface.scriptedToolNames,
        ),
        // Narrows what the session can DISPATCH without narrowing what it can DECODE.
        additionalExclusions = siblingExcluded,
      ).toTrailblazeToolRepo()
      val launchSessionId = SessionId.sanitized("${sessionId}_${target.id}_${driverType.yamlKey}_script_tools")
      val sessionDir = logsRepo.getSessionDir(launchSessionId)
      // Catalog/framework scripted tools (e.g. openUrl) the catalog could deliver, PLUS the active
      // targets' custom scripted names. Launch them in-process through the SHARED QuickJS launcher —
      // the SAME path the host runner uses — so a scripted tool dispatches host-local (its nested
      // framework `client.callTool(...)` calls route back through the driver agent) instead of through
      // a `bun` subprocess. This is the unification that makes "in-process by default" (#3819) hold on
      // the daemon, not just the host. Inline tools (target.tools:) are excluded here and synthesized
      // as a subprocess below; tools that opt into `runtime: subprocess` are skipped by the launcher
      // itself. Custom names that have no resolvable in-process bundle (e.g. a workspace-only tool not
      // on the classpath) are logged + skipped by the launcher — graceful, no rollback.
      //
      // Subtract the target's `excluded_tools:` scripted opt-outs from the CUSTOM names before
      // launching. `withDynamicToolSets` already drops them from the repo's advertised set, but a
      // non-catalog custom name registered here would otherwise be advertised UNCONDITIONALLY by
      // `TrailblazeToolRepo.advertisedDynamic()` (its active-set gate only applies to catalog names),
      // re-surfacing an excluded tool — so a target that both declares and excludes a scripted tool
      // would see "exclusion wins over custom" violated on the daemon. We deliberately do NOT subtract
      // from `allCatalogScriptedToolNames`: catalog tools are all launched and gated at advertisement
      // time by the active set, so an excluded catalog tool stays launched-but-not-advertised.
      val inProcessRegistrations = InProcessScriptedToolLauncher.launch(
        toolRepo = toolRepo,
        sessionId = launchSessionId,
        sessionDir = sessionDir,
        toolNames = toolRepo.allCatalogScriptedToolNames +
          (customScriptedToolNames - scope.excluded.scriptedToolNames),
        drivers = listOf(driverType),
        preferHostAgent = TrailblazeConfig.DEFAULT.preferHostAgent,
        classifiers = sessionClassifiers,
        skipNames = inlineTools.map { ToolName(it.name) }.toSet(),
        logPrefix = "[TrailblazeMcpServer]",
        // Install a real (unrestricted) `fetch` so scripted tools can make HTTP calls without
        // shelling curl — matches the host run path. See `:trailblaze-scripting-fetch`.
        engineExtension = OkHttpFetchExtension(),
      )

      // Inline scripted tools (target.tools:) keep going through the subprocess synthesizer, minus
      // the ones this session's driver/platform would discard at `tools/list` anyway — those must
      // not cost a fork and a `script:` resolution to reject (see
      // [SubprocessToolRegistrar.applicableInlineTools]).
      val spawnableInlineTools = SubprocessToolRegistrar.applicableInlineTools(
        tools = inlineTools,
        driver = driverType,
        preferHostAgent = TrailblazeConfig.DEFAULT.preferHostAgent,
        logPrefix = "[TrailblazeMcpServer]",
        classifiers = sessionClassifiers,
      )
      val runtime = if (spawnableInlineTools.isNotEmpty()) {
        val inlineToolServers = InlineScriptToolServerSynthesizer.synthesize(
          tools = spawnableInlineTools,
          outputDir = File(sessionDir, "inline-script-tools"),
        )
        try {
          McpSubprocessRuntimeLauncher.launchAll(
            mcpServers = inlineToolServers,
            deviceInfo = buildSyntheticDeviceInfo(deviceId, driverType, sessionClassifiers),
            config = TrailblazeConfig.DEFAULT,
            sessionId = launchSessionId,
            sessionLogDir = sessionDir,
            toolRepo = toolRepo,
            baseUrl = JsScriptingCallbackBaseUrl.get(),
          )
        } catch (t: Throwable) {
          // The engines above are already live but not yet owned by a SessionScriptToolRuntimeState,
          // so nothing downstream can reach them to free them. Every failure mode of `launchAll` is
          // retryable at the next tool-surface refresh, so leaving them behind leaks one QuickJS
          // engine per catalog tool per attempt, for the daemon's lifetime.
          disposeInProcessRegistrations(inProcessRegistrations, sessionId)
          throw t
        }
      } else {
        null
      }

      // Nothing to run — don't cache an empty runtime; let the caller fall back to the static
      // class-backed descriptor path.
      if (inProcessRegistrations.isEmpty() && runtime == null) {
        clearSessionScriptToolRuntime(sessionId)
        return@withLock null
      }

      val state = SessionScriptToolRuntimeState(
        deviceId = deviceId,
        targetId = target.id,
        driverType = driverType,
        toolRepo = toolRepo,
        runtime = runtime,
        inProcessRegistrations = inProcessRegistrations,
        classifiers = sessionClassifiers,
      )
      // Published under the admission lock that a close claims under, so either the close's drain
      // finds this runtime or this build sees the claim and shuts the runtime down itself. A close
      // never waits on a build, which can stall for minutes.
      val published = synchronized(sessionAdmissionLock) {
        (!closingMcpSessionIds.containsKey(sessionId) && sessionContexts[sessionId] === sessionContext).also { open ->
          if (open) sessionScriptToolRuntimeBySession[sessionId] = state
        }
      }
      if (!published) {
        shutDownSessionScriptToolRuntime(state, sessionId)
        return@withLock null
      }
      releaseScriptToolRuntimeWhenIdle(sessionId, state, sessionContext)
      state
    }
  }

  /**
   * Shuts [state] down after [SCRIPT_TOOL_RUNTIME_IDLE_MS] unused: CLI sessions are never ended, so
   * otherwise their `bun` subprocesses live as long as the daemon. The next use rebuilds it.
   */
  private fun releaseScriptToolRuntimeWhenIdle(
    sessionId: String,
    state: SessionScriptToolRuntimeState,
    sessionContext: TrailblazeMcpSessionContext,
  ) {
    val idleMs = scriptToolRuntimeIdleMsForTest ?: SCRIPT_TOOL_RUNTIME_IDLE_MS
    sessionContext.sendProgressNotificationsScope.launch {
      while (sessionScriptToolRuntimeBySession[sessionId] === state) {
        val unusedForMs = System.currentTimeMillis() - state.lastUsedAtMs
        if (unusedForMs < idleMs) {
          delay(idleMs - unusedForMs)
          continue
        }
        // Through the rebuild gate, so a tool call still using the runtime finishes first.
        runtimeRebuildGate(sessionId).rebuild {
          sessionScriptToolRuntimeMutexes.getOrPut(sessionId) { Mutex() }.withLock {
            val unusedForMsNow = System.currentTimeMillis() - state.lastUsedAtMs
            if (sessionScriptToolRuntimeBySession[sessionId] === state && unusedForMsNow >= idleMs) {
              Console.log("[TrailblazeMcpServer] Releasing scripted-tool runtime for $sessionId, unused for ${unusedForMsNow}ms")
              clearSessionScriptToolRuntime(sessionId)
            }
          }
        }
      }
    }
  }

  /**
   * Rebuilds [sessionId]'s scripted-tool runtime and re-registers its tools after its device's
   * classifiers changed. Runs in the background, so it binds [deviceId] itself — without it, the
   * bridge resolves the daemon's last-selected device, which may be another session's. The
   * session's calls wait for it, so both halves are bounded: the rebuild by the descriptor-refresh
   * deadline; the refresh, which blocks and can't be cancelled from here, by its own deadline inside
   * [registerTools]. Either half failing throws, so the caller keeps the old answer and retries; the
   * next call's ensure then rebuilds the runtime back to that answer. A session that has since moved
   * to another device is left alone: its tools are that device's, not [deviceId]'s.
   */
  private suspend fun rebuildForChangedClassifiers(sessionId: String, deviceId: TrailblazeDeviceId) {
    if (sessionContexts[sessionId]?.associatedDeviceId != deviceId) return
    withContext(McpDeviceContext.currentDeviceId.asContextElement(deviceId)) {
      // A rebuild that leaves no scripted tools returns null; only the timeout is a failure.
      val rebuilt = withTimeoutOrNull(descriptorCollectionTimeoutMsForTest ?: DESCRIPTOR_COLLECTION_TIMEOUT_MS) {
        ensureSessionScriptToolRuntime(sessionId)
        true
      }
      check(rebuilt != null) { "timed out rebuilding the scripted-tool runtime" }
      check(refreshToolsForSession(sessionId)) { "the session's scripted tools failed to register" }
    }
  }

  /** Runs [block] as one of [sessionId]'s tool calls; see [RuntimeRebuildGate]. */
  private suspend fun <T> asSessionToolCall(sessionId: String?, block: suspend () -> T): T =
    if (sessionId == null) {
      block()
    } else {
      runtimeRebuildGate(sessionId).call {
        try {
          block()
        } finally {
          // Inside the gate, so an idle release waiting on this call sees it as just used.
          sessionScriptToolRuntimeBySession[sessionId]?.lastUsedAtMs = System.currentTimeMillis()
        }
      }
    }

  private fun runtimeRebuildGate(sessionId: String): RuntimeRebuildGate =
    runtimeRebuildGates.getOrPut(sessionId) { RuntimeRebuildGate() }

  /**
   * The bound device's driver type: the connected-device summary's driver when the device is
   * live, else the bridge's session-wide driver. Shared by every session-target tool-surface
   * computation ([ensureSessionScriptToolRuntime], [collectSessionTargetDescriptorTools],
   * [executeHostLocalToolInline]) so the resolution chain can't drift between them.
   */
  private suspend fun resolveDriverTypeForDevice(deviceId: TrailblazeDeviceId): TrailblazeDriverType? =
    mcpBridge.getDeviceDriverType(deviceId) ?: mcpBridge.getDriverType()


  /**
   * The surface a session sees when no target is bound: the driver's `always_enabled` toolsets
   * only, never the cross-target catalog — an MCP client shouldn't be offered every app's tools
   * before it has picked one. Shared by the class and scripted paths so a target-less session can't
   * end up with one backing and not the other. Pinned by `TrailblazeMcpServerTargetScopedToolsTest`.
   *
   * Deliberately NARROWER than `toSessionToolRepo(null)`, which keeps the whole driver catalog.
   * That is not drift to be unified away: this is the EXTERNAL MCP `tools/list` an outside client
   * calls directly, and it is gated on the client having picked a target. The inner agent's session
   * repo is the other surface, and it composes off [resolveToolScopeForDriver] like every runtime.
   * Once a target IS bound, both go through the scope and agree — including for a target that
   * declares no `tool_sets:`, which resolves to the whole driver catalog on both.
   */
  private fun alwaysEnabledSurfaceForDriver(driverType: TrailblazeDriverType) =
    TrailblazeToolSetCatalog.resolveForDriver(driverType, emptyList())

  /**
   * The bound target's scripted (`.ts`) tool descriptors for the session's driver — the
   * descriptor-backed surface [registerTools] registers as first-class MCP tools (parity with
   * class-backed tools on the MCP surface).
   *
   * Scoped to the CURRENT target + bound device's driver, not all targets: names come from the
   * target's trailmap-declared toolsets ([TrailblazeToolSetCatalog.resolveForDriver]) plus its
   * per-platform `tools:` declarations, minus its `excluded_tools:` surface. Scripted descriptors
   * are read off the session's scripted-tool runtime repo (so they carry the analyzer-extracted
   * full JSON Schema on [TrailblazeToolDescriptor.inputSchema]); class-backed descriptors come from the
   * global tool registry (flat parameter schemas).
   *
   * Empty when no device is bound, no target resolves, or the driver is unknown — the
   * descriptor surface appears once `device connect` + target selection complete (the
   * runtime-rebuild callbacks chain a [refreshToolsForSession] so the client hears about it).
   */
  internal suspend fun collectSessionTargetDescriptorTools(
    sessionContext: TrailblazeMcpSessionContext,
  ): List<TrailblazeToolDescriptor> {
    val deviceId = sessionContext.associatedDeviceId ?: return emptyList()
    val target = findCurrentTarget(deviceId) ?: return emptyList()
    val driverType = resolveDriverTypeForDevice(deviceId) ?: return emptyList()

    // Same scope the session's tool repo was built from, so the MCP descriptor surface and the
    // dispatch repo can't drift. The scope already unions all three scripted sources (toolset,
    // `platforms.<p>.tools:`, and root `tools:` inline scripts) and subtracts `excluded_tools:`.
    val scope = target.resolveToolScopeForDriver(driverType)
    val scriptedNames = scope.scriptedToolNames

    val runtimeRepo = ensureSessionScriptToolRuntime(sessionContext.mcpSessionId.sessionId)?.toolRepo
    return if (runtimeRepo != null && scriptedNames.isNotEmpty()) {
      // The repo's descriptor view already applies the `surfaceToLlm` + exclusion gates for
      // dynamic registrations; the name filter scopes it down to the CURRENT target's scripted
      // names (the repo also aggregates other targets' custom names for dispatch).
      runtimeRepo.getCurrentTrailblazeToolDescriptors().filter { ToolName(it.name) in scriptedNames }
    } else {
      emptyList()
    }
  }

  /**
   * Executes a descriptor-backed (scripted) tool for a first-class MCP
   * `tools/call`, through the SAME dispatch path recorded replay and the inner agent use:
   * schema validation via [JsScriptingCallbackArgumentValidator], name→tool resolution via
   * [TrailblazeToolRepo.toolCallToTrailblazeTool], host-local scripted dispatch via
   * [HostLocalToolDispatchingBridge.executeHostLocalTool], everything else via
   * [TrailblazeMcpBridge.executeTrailblazeTool].
   *
   * Contract violations (unknown keys, missing required keys, undecodable arguments, unknown
   * tool name) throw [McpToolArgumentValidationException]; the bridge surfaces those as clean
   * MCP errors rather than raw Kotlin exceptions.
   */
  internal suspend fun executeDescriptorBackedTool(
    sessionId: String,
    toolName: String,
    arguments: JsonObject,
  ): String {
    // Resolve against the live runtime repo so a mid-session target switch dispatches against
    // the CURRENT surface, not the one captured at registration. No runtime at call time means
    // the device/target was torn down between registration and this call.
    val repo = ensureSessionScriptToolRuntime(sessionId)?.toolRepo
      ?: throw McpToolArgumentValidationException(
        "Tool '$toolName' is a scripted tool but its runtime is not available for this " +
          "session — connect a device and select a target, then retry.",
      )
    val argumentsJson = arguments.toString()
    JsScriptingCallbackArgumentValidator.validate(repo, toolName, argumentsJson)?.let { validationError ->
      throw McpToolArgumentValidationException(validationError)
    }
    val tool = try {
      repo.toolCallToTrailblazeTool(toolName = toolName, toolContent = argumentsJson)
    } catch (e: IllegalStateException) {
      // toolCallToTrailblazeTool's "no tool for name" error — the message already lists the
      // registered tools, which is exactly the directed hint an MCP client needs.
      throw McpToolArgumentValidationException(e.message ?: "Unknown tool: $toolName")
    } catch (e: SerializationException) {
      throw McpToolArgumentValidationException(
        "Arguments for '$toolName' don't match its inputSchema: ${e.message}",
      )
    }
    // Bind this session's device into the coroutine context so device-bound dispatch resolves
    // the CALLING session's device, not the global last-selected one. Without this, a descriptor
    // tool call on session A (device X) can land on session B's device Y, because
    // TrailblazeMcpBridgeImpl.getEffectiveDeviceId() falls back to the shared selectedDeviceId when
    // the McpDeviceContext ThreadLocal is unset. Mirrors the Koog tool path's
    // `withContext(Dispatchers.IO + deviceIdContext)`. Null (unbound session) → EmptyCoroutineContext,
    // preserving the single-session/STDIO fallback.
    val deviceIdContext = sessionContexts[sessionId]?.associatedDeviceId?.let { deviceId ->
      McpDeviceContext.currentDeviceId.asContextElement(deviceId)
    } ?: EmptyCoroutineContext
    return withContext(deviceIdContext) {
      if (tool is HostLocalExecutableTrailblazeTool) {
        // The bridge's host-local dispatch is a full driver-specific replacement on Playwright;
        // on every other driver it returns null. A host-local tool must still run on the HOST
        // JVM regardless — its runtime (subprocess MCP server, in-process QuickJS engine) only
        // exists here, so shipping it to the device via executeTrailblazeTool fails with
        // "Unknown tool" (the device repo has no dynamic registration for it).
        (mcpBridge as? HostLocalToolDispatchingBridge)?.executeHostLocalTool(tool, repo)
          ?: executeHostLocalToolInline(sessionId, tool, repo)
      } else {
        mcpBridge.executeTrailblazeTool(tool, blocking = true)
      }
    }
  }

  /**
   * Executes a [HostLocalExecutableTrailblazeTool] on the daemon JVM for a first-class MCP
   * `tools/call`, mirroring the short-circuit `BaseTrailblazeAgent.runTrailblazeTools` applies
   * on the trail-run path: host-local tools go straight to `execute(context)`, never to the
   * device driver. Nested framework calls the scripted tool makes (`client.callTool(...)`)
   * route back through [TrailblazeMcpBridge.executeTrailblazeToolForResult], which dispatches
   * them to the bound device and returns their typed result — the string-rendering twin would
   * flatten `structuredContent` into JSON text (#6653).
   */
  private suspend fun executeHostLocalToolInline(
    sessionId: String,
    tool: HostLocalExecutableTrailblazeTool,
    toolRepo: TrailblazeToolRepo,
  ): String {
    val sessionContext = sessionContexts[sessionId]
    val deviceId = sessionContext?.associatedDeviceId
      ?: error("No device bound to MCP session — connect a device before calling ${tool.advertisedToolName}")
    val driverType = resolveDriverTypeForDevice(deviceId)
      ?: error("No driver attached for device ${deviceId.instanceId}")
    // Target identity: scripted tools read `ctx.target.{id, appIds, appId}` off
    // `context.resolvedTarget` (see TrailblazeContextEnvelope.buildMetaTrailblaze) — a null here
    // hands a target-scoped tool `ctx.target === undefined`, diverging from the trail-run path.
    // `context.appId` (the device-resolved installed app id) stays null here: the barrier is the
    // installed-app *picker* that selects one id from the target's declared appIds — it lives in a
    // host-only module unreachable from this (server) module. The bridge can list installed ids
    // (`getInstalledAppIds()`) but not run that selection, so we leave appId null and rely on the
    // documented TS fallback (`ctx.target.appIds[0]`). Unifying the two paths (moving the picker to
    // common / injecting a resolver seam) is tracked with the host-local consolidation in #4752.
    val resolvedTarget = findCurrentTarget(deviceId)?.let { target ->
      ResolvedTarget(target = target, deviceId = deviceId)
    }
    // Key the synthetic session by the MCP session id (unique per connection), not just the
    // device — two MCP sessions sharing one device would otherwise collide on this identity if
    // inline execution ever grows real logging. The device is retained for readability.
    val syntheticSession = TrailblazeSession(
      sessionId = daemonToolSessionId(sessionId, deviceId),
      startTime = Clock.System.now(),
    )
    // One trace id for this dispatch AND everything nested under it: letting each nested
    // dispatch mint its own scatters a single logical tool call across the report. Mirrors
    // `TrailblazeMcpBridgeImpl.executeHostLocalToolOnDaemon`.
    val dispatchTraceId = TraceId.generate(origin = TraceId.Companion.TraceOrigin.MCP)
    val context = TrailblazeToolExecutionContext(
      screenState = null,
      traceId = dispatchTraceId,
      trailblazeDeviceInfo = buildSyntheticDeviceInfo(deviceId, driverType),
      sessionProvider = { syntheticSession },
      trailblazeLogger = TrailblazeLogger(
        logEmitter = NoOpLogEmitter,
        screenStateLogger = ScreenStateLogger { "" },
      ),
      memory = AgentMemory(),
      resolvedTarget = resolvedTarget,
      toolRepo = toolRepo,
      nestedToolExecutor = { nested ->
        try {
          // Typed dispatch, not the string-rendering twin: that one serializes the nested tool's
          // `structuredContent` to JSON text, and re-wrapping the text as `Success(message = ...)`
          // leaves a composing tool destructuring a typed result with `undefined` (#6653).
          mcpBridge.executeTrailblazeToolForResult(
            tool = nested,
            blocking = true,
            traceId = dispatchTraceId,
          )
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          TrailblazeToolResult.Error.ExceptionThrown.fromThrowable(e, nested)
        }
      },
      sessionDirProvider = logsRepo::getSessionDir,
    )
    val result = try {
      // Run here, outside any agent's dispatch, so recorded here.
      ToolCallHistory.recordExecution(context, tool) { tool.execute(context) }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      // A scripted tool that THROWS (rather than returning a typed Error) is still a tool-side
      // failure — surface it as one so the MCP handler shows the tool's message, not the generic
      // "check device connection" envelope (which would misdirect: the dispatch worked).
      //
      // Described, like the bridge's nested dispatches: a `tools/call` on a tool that calls other
      // tools arrives here, so skipping it would hand the caller the per-level SDK wrapper and
      // every accumulated stack on exactly the deep chains this formatting is for.
      throw McpToolExecutionException(
        e.message?.let { HostLocalToolFailure.describe(it) }
          ?: "Tool ${tool.advertisedToolName} threw ${e::class.simpleName}",
      )
    }
    return when (result) {
      is TrailblazeToolResult.Success ->
        result.message
          ?: result.structuredContent?.toString()
          ?: "Executed ${tool.advertisedToolName} on ${deviceId.instanceId}"
      // The tool's own failure — typed so the MCP handler surfaces the tool's message instead
      // of the generic "check device connection" envelope.
      is TrailblazeToolResult.Error ->
        throw McpToolExecutionException(HostLocalToolFailure.describe(result.errorMessage))
    }
  }

  private val hostMcpToolRegistryBySession = ConcurrentHashMap<String, ToolRegistry>()

  // Track registered TrailblazeTool names per MCP session so mode changes can clean up expanded toolsets
  private val registeredTrailblazeToolNamesBySession = ConcurrentHashMap<String, MutableSet<String>>()

  private data class SessionScriptToolRuntimeState(
    val deviceId: TrailblazeDeviceId,
    val targetId: String,
    val driverType: TrailblazeDriverType,
    val toolRepo: TrailblazeToolRepo,
    // Subprocess runtime for inline `target.tools:` (and `runtime: subprocess`) tools. Null when a
    // session has only in-process catalog/framework scripted tools (e.g. openUrl) and no inline ones.
    val runtime: LaunchedSubprocessRuntime?,
    // In-process QuickJS registrations for catalog/framework scripted tools, disposed at session end.
    val inProcessRegistrations: List<LazyYamlScriptedToolRegistration> = emptyList(),
    // The device classifiers the tools above were gated against.
    val classifiers: List<TrailblazeDeviceClassifier> = emptyList(),
  ) {
    @Volatile var lastUsedAtMs: Long = System.currentTimeMillis()
  }

  private val sessionScriptToolRuntimeBySession = ConcurrentHashMap<String, SessionScriptToolRuntimeState>()
  private val sessionDeviceClassifications by lazy {
    SessionDeviceClassifications(
      probe = { deviceClassifiersProvider(it) },
      recheckGapsMs = classifierRecheckGapsMsForTest ?: SessionDeviceClassifications.DEFAULT_RECHECK_GAPS_MS,
    )
  }
  private val runtimeRebuildGates = ConcurrentHashMap<String, RuntimeRebuildGate>()
  private val sessionScriptToolRuntimeMutexes = ConcurrentHashMap<String, Mutex>()
  /** Each session being torn down, with a latch released when its teardown finishes. */
  private val closingMcpSessionIds = ConcurrentHashMap<String, CountDownLatch>()

  /**
   * Serializes a device changing hands without its holder being ended (auto-connect, pinning)
   * against a close deciding whether the device is still its own and cleaning it up, so the
   * cleanup can't land on work the new owner started after the check.
   */
  private val deviceHandoffLocks = ConcurrentHashMap<String, Any>()

  private fun deviceHandoffLock(deviceId: TrailblazeDeviceId): Any = deviceHandoffLocks.getOrPut(deviceId.instanceId) { Any() }

  /**
   * Claims [deviceId] for [sessionId] the way auto-connect and pinning do, leaving its idle holder
   * open. Returns false, claiming nothing, when [sessionId] has closed or begun closing (it may have
   * waited here behind another close): its close would never release the claim.
   *
   * The claim hook runs first, outside both locks, since it may block on the network.
   */
  internal fun claimDeviceFromIdleHolder(deviceId: TrailblazeDeviceId, sessionId: String): Boolean {
    deviceClaimRegistry.prepareClaim(deviceId)
    return synchronized(deviceHandoffLock(deviceId)) {
      synchronized(sessionAdmissionLock) {
        if (sessionContexts[sessionId] == null || closingMcpSessionIds.containsKey(sessionId)) return false
        deviceClaimRegistry.claimPrepared(deviceId, sessionId, fromIdleHolder = true)
      }
      true
    }
  }

  /**
   * Undoes [claimDeviceFromIdleHolder] when connecting the device then fails. A recording handed to
   * [sessionId] with the device would otherwise be left with no session to end it. An open session
   * that has since claimed the device from [sessionId] is driving it, so it takes the recording over.
   */
  internal fun releaseIdleClaim(deviceId: TrailblazeDeviceId, sessionId: String) {
    synchronized(deviceHandoffLock(deviceId)) {
      val adopted = sessionContexts[sessionId]?.takeAdoptedRecordingOn(deviceId)
      if (adopted != null && activeRecordingOn(deviceId) == adopted) {
        if (isYieldedToAnotherSession(deviceId, sessionId)) {
          claimantContext(deviceId)?.adoptRecordingOn(deviceId)
        } else {
          endRecordingOn(deviceId)
        }
      }
      deviceClaimRegistry.release(deviceId, sessionId)
    }
  }

  /**
   * A claimant whose own close has begun may already be past this device and can take nothing over,
   * so the device stays the closing session's to clean. Read under the device's handoff lock, which
   * the claimant's close also takes for it after claiming its close.
   */
  private fun isYieldedToAnotherSession(deviceId: TrailblazeDeviceId, sessionId: String): Boolean =
    deviceClaimRegistry.getClaim(deviceId)?.let {
      it.mcpSessionId != sessionId && it.fromIdleHolder && !closingMcpSessionIds.containsKey(it.mcpSessionId)
    } ?: false

  /** Runs [block] holding the handoff lock of every device in [deviceIds], taken in one order so closes can't deadlock. */
  private fun <T> withDeviceHandoffLocks(deviceIds: List<TrailblazeDeviceId>, block: () -> T): T =
    deviceIds.distinctBy { it.instanceId }.sortedBy { it.instanceId }
      .foldRight(block) { deviceId, inner -> { synchronized(deviceHandoffLock(deviceId)) { inner() } } }()

  /**
   * Runs [clean] on each device a close of [sessionId] must clean: the devices it addresses, plus any
   * it still claims without addressing (an unnamed switch keeps the old claim), since a recording
   * handed to it can be there. A device auto-connect or pinning has since given another session is
   * left to that session instead.
   */
  private fun cleanDevicesOnClose(
    sessionId: String,
    sessionContext: TrailblazeMcpSessionContext,
    clean: (TrailblazeDeviceId) -> Unit,
  ) {
    val deviceIds = (sessionContext.addressedDeviceIds() + deviceClaimRegistry.devicesClaimedBy(sessionId)).distinct()
    // Every member's lock, not just the one being cleaned: ending a cast's recording ends it on
    // all of them, so no member may change hands between the checks and the cleanup.
    withDeviceHandoffLocks(deviceIds) {
      // Read before any is ended: a cast's members share one recording.
      val recordingByDevice = deviceIds.associateWith { activeRecordingOn(it) }
      val castRecordings = recordingByDevice.values.filterNotNull().groupingBy { it }.eachCount().filterValues { it > 1 }.keys
      deviceIds.forEach { deviceId ->
        // Auto-connect and pinning take an idle session's device without ending the session, so a
        // device one of them gave another session is that session's: its automation and connection
        // are not this close's to end. An explicit takeover wants them ended.
        if (isYieldedToAnotherSession(deviceId, sessionId)) {
          // The claimant found this session's recording running, so without taking it over it would
          // never end it either. One found running anywhere in the cast is another client's, and a
          // cast's own recording ends with the cast, even when every member has a claimant.
          when {
            sessionContext.recordingFoundRunningOnAnyDevice(deviceId) != null -> Unit
            recordingByDevice[deviceId] in castRecordings -> endRecordingOn(deviceId)
            else -> claimantContext(deviceId)?.adoptRecordingOn(deviceId)
          }
          Console.log("Leaving device ${deviceId.instanceId} to the MCP session that claimed it from $sessionId")
        } else {
          clean(deviceId)
        }
      }
    }
  }

  private fun claimantContext(deviceId: TrailblazeDeviceId): TrailblazeMcpSessionContext? =
    deviceClaimRegistry.getClaim(deviceId)?.let { sessionContexts[it.mcpSessionId] }

  /**
   * Orders a close claim against a request or stream admitted for the same session: the abandoned-
   * session reaper reads a session's activity and claims its close as one step, and an admission
   * refuses a claimed session and records its activity as one step, so neither can slip between
   * the other's check and act.
   */
  private val sessionAdmissionLock = Any()

  /**
   * Returns false when another closer is already tearing [sessionId] down, so only the first of the
   * transport callback, [terminateSession], and the abandoned-session reaper runs the teardown.
   */
  internal fun markSessionClosing(sessionId: String): Boolean {
    synchronized(sessionAdmissionLock) {
      if (closingMcpSessionIds.putIfAbsent(sessionId, CountDownLatch(1)) != null) return false
    }
    sessionDeviceClassifications.forget(sessionId)
    runtimeRebuildGates.remove(sessionId)
    return true
  }

  private fun finishSessionClosing(sessionId: String) {
    closingMcpSessionIds.remove(sessionId)?.countDown()
  }

  /**
   * Test seam: directly install a fully-formed session context under
   * [sessionId]. Bypasses the normal `initialize` → transport callback path
   * used in production, so unit tests can exercise session-registry behavior
   * (e.g. [pinMostRecentUnboundMcpSession]) without spinning up a Netty +
   * StreamableHttp pipeline. Production code paths never call this.
   */
  internal fun installSessionContextForTest(
    sessionId: String,
    sessionContext: TrailblazeMcpSessionContext,
  ) {
    sessionContexts[sessionId] = sessionContext
  }

  /**
   * Test seam: register a per-session MCP [Server] under [sessionId], as the transport
   * callbacks do in production. Lets unit tests drive [refreshToolsForSession] past its
   * server lookup to the real re-register + notify effect. Production never calls this.
   */
  internal fun installSessionMcpServerForTest(sessionId: String, mcpServer: Server) {
    sessionMcpServers[sessionId] = mcpServer
  }

  /**
   * Test seam: install a pre-built scripted-tool runtime repo for [sessionId], as if
   * [ensureSessionScriptToolRuntime] had launched it for ([targetId], [driverType]). Lets unit
   * tests exercise [collectSessionTargetDescriptorTools]'s runtime-repo descriptor path (e.g.
   * inline `target.tools:` registrations) without spawning a real QuickJS engine or `bun`
   * subprocess. Production code paths never call this.
   */
  internal fun installSessionScriptToolRuntimeForTest(
    sessionId: String,
    targetId: String,
    driverType: TrailblazeDriverType,
    toolRepo: TrailblazeToolRepo,
    classifiers: List<TrailblazeDeviceClassifier> = emptyList(),
    recheckClassifiers: Boolean = false,
    /** A launched subprocess runtime for the session to own, for tests of when it is shut down. */
    runtime: LaunchedSubprocessRuntime? = null,
  ) {
    val deviceId = requireNotNull(sessionContexts[sessionId]?.associatedDeviceId) {
      "Test session $sessionId must bind a device before installing a scripted runtime"
    }
    // Recorded alongside, so a later ensure sees the classifiers this runtime was "built" with and
    // reuses it instead of probing and rebuilding. [recheckClassifiers] also starts the background
    // re-checks a real probe would, for tests of what a changed answer does to this runtime.
    if (recheckClassifiers) {
      val sessionContext = requireNotNull(sessionContexts[sessionId])
      sessionDeviceClassifications.track(
        sessionId = sessionId,
        deviceId = deviceId,
        classifiers = classifiers,
        scope = sessionContext.sendProgressNotificationsScope,
        gate = runtimeRebuildGate(sessionId),
        onChanged = { rebuildForChangedClassifiers(sessionId, deviceId) },
      )
    } else {
      sessionDeviceClassifications.install(sessionId, deviceId, classifiers)
    }
    val state = SessionScriptToolRuntimeState(
      deviceId = deviceId,
      targetId = targetId,
      driverType = driverType,
      toolRepo = toolRepo,
      runtime = runtime,
      classifiers = classifiers,
    )
    sessionScriptToolRuntimeBySession[sessionId] = state
    releaseScriptToolRuntimeWhenIdle(sessionId, state, requireNotNull(sessionContexts[sessionId]))
  }

  /** Test seam: the tool repo of [sessionId]'s current scripted-tool runtime, if one is kept. */
  internal fun sessionScriptToolRepoForTest(sessionId: String): TrailblazeToolRepo? =
    sessionScriptToolRuntimeBySession[sessionId]?.toolRepo

  /** Test seam: the lock [sessionId]'s scripted-tool runtime builds under, for holding a build open. */
  internal fun sessionScriptToolRuntimeBuildLockForTest(sessionId: String): Mutex =
    sessionScriptToolRuntimeMutexes.getOrPut(sessionId) { Mutex() }

  /** Test seam: runs [block] as one of [sessionId]'s tool calls. */
  internal suspend fun <T> asSessionToolCallForTest(sessionId: String, block: suspend () -> T): T =
    asSessionToolCall(sessionId, block)

  /** Test seam: [sessionId]'s context, or null once the session is closed. */
  internal fun sessionContextForTest(sessionId: String): TrailblazeMcpSessionContext? = sessionContexts[sessionId]

  /** Test seam: replaces [TERMINATE_WAIT_FOR_CLOSE_MS]. */
  internal var terminateWaitForCloseMsForTest: Long? = null

  /** Test seam: replaces [ABANDONED_SESSION_GRACE_MS]; set before the server starts. */
  internal var abandonedSessionGraceMsForTest: Long? = null

  /** Test seam: replaces [SCRIPT_TOOL_RUNTIME_IDLE_MS]; set before a runtime is installed. */
  internal var scriptToolRuntimeIdleMsForTest: Long? = null

  /**
   * Test seam: replaces [SSE_HEARTBEAT_PERIOD]. A dropped stream is only noticed when a heartbeat
   * fails to write, so this bounds how fast a test sees a client leave.
   */
  internal var sseHeartbeatPeriodForTest: Duration? = null

  /** Test seam: replaces the classifier re-check schedule; set before the server's first session. */
  internal var classifierRecheckGapsMsForTest: List<Long>? = null

  /**
   * Test seam: fires every time [refreshToolsForSession] is *invoked* with a
   * known session id that isn't a TrailblazeCLI session. It fires *before*
   * the per-session [Server] lookup, so a fixture session that hasn't gone
   * through `createSessionForClient` still triggers the probe — that's the
   * desired behavior, because the thing under test is the *caller's*
   * decision to refresh, not the SDK's notification dispatch (which is
   * pinned by the SDK's own tests).
   *
   * Production code leaves this null. The actual
   * `notifications/tools/list_changed` dispatch happens after
   * [registerTools] via
   * [TrailblazeMcpSessionContext.sendToolListChangedNotification] (the
   * custom SSE channel — the SDK's own dispatch is unreachable with
   * `enableJsonResponse = true`); this seam exists solely to make the
   * caller decision observable.
   */
  internal var onToolsRefreshedForTest: ((sessionId: String) -> Unit)? = null

  /**
   * Test seam: overrides [DESCRIPTOR_COLLECTION_TIMEOUT_MS] for the descriptor-collection
   * deadline inside [registerTools]. The production value is minutes (a healthy cold runtime
   * build is slow); a unit test simulating a wedged build needs the expiry in milliseconds.
   */
  internal var descriptorCollectionTimeoutMsForTest: Long? = null

  /**
   * Re-registers every tool against the existing per-session [Server] so the
   * SDK emits `notifications/tools/list_changed`. Used after an out-of-band
   * mutation that changes which tools the session should expose — device
   * connects (the driver becomes known, unlocking the target-scoped
   * TrailblazeTool surface), per-session target changes (via
   * [DeviceManagerToolSet.setSessionTargetForBoundDevice], target-app
   * switches, and the optional `target` arg of
   * [pinMostRecentUnboundMcpSession]), and daemon-wide config changes that
   * shift the surface (see [refreshToolsForAllSessions]). Without this call
   * the daemon updates its routing immediately but a connected MCP client
   * (Claude Desktop, Cursor, Goose, …) keeps serving stale tool definitions
   * cached from `initialize`, so `myapp_launchSignedIn` style target-scoped
   * tools never appear in the agent's view.
   *
   * **Caller is responsible for only invoking this when the underlying state
   * actually changed.** The helper does not re-detect "did the target really
   * change" — calling it on a no-op write would still fire `tools/list_changed`
   * and force every connected client to refetch for nothing. The two
   * production callsites already gate on a real change (the `appTargetId`
   * cleared-vs-set branch in [DeviceManagerToolSet], and the `normalizedTarget
   * != null` branch in [pinMostRecentUnboundMcpSession]).
   *
   * **TrailblazeCLI sessions re-register but skip the notification.** The
   * CLI's MCP client is one-shot per command, so there is no connected parent
   * for `tools/list_changed` to reach — but the re-registration itself IS
   * observable: the session's [Server] tool table is the routing table for
   * the CLI's next one-shot `tools/call`, and roster-gated tools (the
   * `switchDevice` surface unlocked by a second `device(action=BIND)`) only
   * appear when the gate is re-evaluated here. Skipping the whole refresh
   * left a CLI session that bound its second device with `switchDevice`
   * permanently unregistered. Reachability caveat: today only an MCP client
   * attached to the session can call the newly-registered tool — the
   * `trailblaze tool` command's validity gate checks the target-scoped
   * [xyz.block.trailblaze.mcp.newtools.StepToolSet] surface, which never
   * unions the handover toolset, and `step`'s inner agent has the same
   * surface. Closing that gate is follow-up work; see "Driving the same
   * pair by hand" in docs/guides/multi-device-demo.md for the user-facing
   * statement of the gap.
   *
   * Silently no-ops when [sessionId] is unknown (the session was torn down
   * between the target-change write and our refresh attempt). That's the
   * same shape every other lifecycle helper here uses — production callers
   * never branch on the outcome, except a classifier rebuild: it retries while this returns false,
   * because the target-scoped scripted tools failed to register.
   */
  internal fun refreshToolsForSession(sessionId: String): Boolean {
    if (closingMcpSessionIds.containsKey(sessionId)) return true
    val sessionContext = sessionContexts[sessionId] ?: return true
    // Probe fires here — before the [Server] lookup — so tests with fixture
    // sessions that bypass `createSessionForClient` can still observe the
    // caller's decision to refresh. Production deployments always have a
    // [Server] registered, so the re-registration below is the real effect;
    // the probe is purely a unit-test seam.
    onToolsRefreshedForTest?.invoke(sessionId)
    val mcpServer = sessionMcpServers[sessionId] ?: return true
    val isCliSession = sessionContext.mcpClientName == TRAILBLAZE_CLI_CLIENT_NAME
    Console.log(
      "[MCP SESSION] Tool surface changed for session $sessionId — re-registering tools" +
        if (isCliSession) " (CLI session: no tools/list_changed emitted)" else " to fire tools/list_changed",
    )
    val descriptorToolsRegistered = registerTools(mcpServer, sessionContext.mcpSessionId, sessionContext)
    if (!isCliSession) {
      // The SDK's own ToolListChangedNotification never reaches the client in this deployment:
      // with `enableJsonResponse = true` the StreamableHttp transport routes server-initiated
      // notifications to its standalone GET stream, which the daemon never registers (the custom
      // `sse("/mcp")` endpoint replaces the SDK's handleGetRequest — see the route comment).
      // Emit the notification through the same custom channel progress notifications use.
      // CLI sessions skip it: their one-shot client has no listener, and each fresh CLI
      // invocation reads the (now-updated) tool table directly.
      sessionContext.sendToolListChangedNotification()
    }
    emitDebugState()
    return descriptorToolsRegistered
  }

  /**
   * Re-registers tools for every live session (each firing its own
   * `tools/list_changed`). Used after a daemon-wide change that shifts the
   * advertised surface for all sessions at once — the daemon-wide target app
   * or LLM configuration changing via the `config` MCP tool. Per-session
   * rules (unknown ids no-op; CLI sessions re-register without the
   * notification) apply via [refreshToolsForSession].
   */
  internal fun refreshToolsForAllSessions() {
    sessionContexts.keys.toList().forEach { sessionId ->
      // Isolate per session: a throw re-registering one session must not abort the
      // fan-out (leaving the rest stale) nor propagate into the `config` tool call
      // whose value change already applied — the caller sees a spurious SET failure.
      runCatching { refreshToolsForSession(sessionId) }
        .onFailure { e ->
          Console.log("[TrailblazeMcpServer] Tool refresh failed for session $sessionId: $e")
        }
    }
  }

  /**
   * Finalize the [TrailblazeMcpSessionContext.mcpClientName] for a session whose
   * `initialize` POST has just been processed by the SDK transport, but whose
   * `setOnSessionInitialized` callback fired BEFORE the server-side
   * `serverSessionHolder` reference was assigned (the SDK fires the callback
   * synchronously inside `mcpServer.createSession()`, which returns the holder
   * only after the callback completes). The lazy-populate inside the tool
   * dispatcher (`registerTools`) only fires on the FIRST `tools/call`, leaving
   * an initialize-only session with `mcpClientName = null` — which the
   * `pinMostRecentUnboundMcpSession` filter excludes, breaking the OOBE flow
   * where the user opens an MCP client and immediately runs
   * `trailblaze device connect` in a terminal BEFORE the agent has done anything.
   *
   * By the time this helper is invoked (right after `transport.handlePostRequest`
   * returns for an initialize POST), the SDK has populated
   * `serverSession.clientVersion` and we can safely read it.
   *
   * Returns true when the client name was newly set, false otherwise (already
   * set, no server session, or no client name on the server session). The
   * boolean is purely for testability — the production caller doesn't branch on it.
   *
   * Visible as `internal` for direct unit-test coverage; production caller is
   * the new-session branch of the `POST /mcp` handler.
   */
  internal fun finalizeNewSessionClientName(sessionId: String): Boolean {
    val ctx = sessionContexts[sessionId] ?: return false
    if (ctx.mcpClientName != null) return false
    val name = ctx.mcpServerSession?.clientVersion?.name ?: return false
    ctx.mcpClientName = name
    Console.log(
      "[MCP SESSION] Client identified (post-handlePost): $name (session=$sessionId)",
    )
    emitDebugState()
    return true
  }

  /**
   * Terminates an MCP session and releases all its resources.
   *
   * Called when force-claiming a device from another session to ensure the displaced
   * session is properly cleaned up instead of lingering indefinitely.
   *
   * @return the client name of the terminated session, or null if session not found
   * @throws DisplacedSessionStillClosingException when another closer is still ending the session
   *   after [TERMINATE_WAIT_FOR_CLOSE_MS], so the caller must not use its device yet.
   */
  fun terminateSession(sessionId: String): String? {
    if (!markSessionClosing(sessionId)) {
      // The caller is taking this session's device, so it must not start using it while another
      // closer is still ending the session's Trailblaze session on it.
      val closing = closingMcpSessionIds[sessionId]
      val waitMs = terminateWaitForCloseMsForTest ?: TERMINATE_WAIT_FOR_CLOSE_MS
      if (closing != null && !closing.await(waitMs, TimeUnit.MILLISECONDS)) {
        throw DisplacedSessionStillClosingException(sessionId, waitMs)
      }
      return null
    }
    val sessionContext = sessionContexts[sessionId] ?: run {
      finishSessionClosing(sessionId)
      return null
    }
    val clientName = sessionContext.mcpClientName

    Console.log("Terminating MCP session $sessionId (client: ${clientName ?: "unknown"})")

    // Finalizers dispatch through the session's live tool repo and execution context. Drain them
    // before cancelling automation, releasing devices, or closing/removing session state.
    runBlocking { clearSessionScriptToolRuntime(sessionId) }

    // Cancel any running automation on every device the session addresses — a named bind warms each
    // one, not just the active one — unless the recording there is one this session found running,
    // whose automation is its owner's (see "Recording ownership" on TrailblazeMcpSessionContext).
    cleanDevicesOnClose(sessionId, sessionContext) { deviceId ->
      if (sessionContext.recordingFoundRunningOn(deviceId) != null) return@cleanDevicesOnClose
      // Cancelling ends the whole session the device is on, so a cast member on a recording found
      // running on another device is not cancelled: the dissolved cast below takes it off instead.
      if (sessionContext.recordingFoundRunningOnAnyDevice(deviceId) == null) {
        try {
          mcpBridge.cancelAutomation(deviceId)
        } catch (e: Exception) {
          Console.error("Error cancelling automation during session termination: ${e.message}")
        }
      }
      // Match the platform-aware policy from
      // [DeviceManagerToolSet.connectToDeviceUnified]: only iOS Maestro drivers
      // need to be released across MCP sessions (XCTest connections go stale).
      // Android drivers handle reconnection at the driver layer, so releasing
      // the persistent connection here forces an unnecessary teardown that can
      // race with the displacing session's own selectDevice() and leave the
      // on-device RPC server in a broken state under rapid takeover cycles.
      if (deviceId.trailblazeDevicePlatform == TrailblazeDevicePlatform.IOS) {
        mcpBridge.releasePersistentDeviceConnection(deviceId)
      }
    }

    // The transport's close callback short-circuits once this removes the context, so the cast
    // is forgotten here too — left behind, it pulls the next session on any member onto it.
    forgetBoundDeviceRoster(sessionId)

    // Release device claims
    deviceClaimRegistry.releaseAllForSession(sessionId)

    // Run custom cleanup and close coroutine scope
    sessionContext.onSessionClosed?.invoke()
    sessionContext.close()

    // Remove from tracking maps
    sessionContexts.remove(sessionId)
    sessionCreationTimes.remove(sessionId)
    sessionServerSessions.remove(sessionId)
    sessionMcpServers.remove(sessionId)
    sseNotificationChannels.remove(sessionId)?.close()
    registeredTrailblazeToolNamesBySession.remove(sessionId)
    hostMcpToolRegistryBySession.remove(sessionId)
    sessionScriptToolRuntimeMutexes.remove(sessionId)
    finishSessionClosing(sessionId)

    emitDebugState()
    return clientName
  }

  /**
   * Pins a real-MCP-client session (Claude Desktop, Cursor, Goose, etc.) that
   * hasn't bound a device yet to [deviceSpec] (and optionally [target]), so the
   * client's next tool call routes against the same device + target the shell
   * just connected to.
   *
   * **Filter for "real MCP client":** `mcpClientName != null && mcpClientName != "TrailblazeCLI"`.
   * CLI one-shot sessions are excluded because they create-and-destroy a session
   * per command — they aren't long-lived editor/agent sessions that benefit from
   * being adopted into a freshly-connected device.
   *
   * **Filter for "unbound":** `associatedDeviceId == null`. A session that
   * already chose a device is left alone — we never silently re-pin an active
   * client.
   *
   * **Tie-break:** highest [TrailblazeMcpSessionContext.lastActive] wins. If
   * [explicitSessionId] is non-null we pin THAT session (when it matches the
   * filter), bypassing the recency ranking.
   *
   * Pinning writes [TrailblazeMcpSessionContext.associatedDeviceId], records
   * a claim against [deviceClaimRegistry] on the pinned session's behalf, and
   * when [target] is non-blank calls [mcpBridge.setSessionTargetForDevice] —
   * the same three writes the CLI's own `device(action=PLATFORM)` +
   * `setSessionTargetForBoundDevice` pair does in
   * [xyz.block.trailblaze.mcp.newtools.DeviceManagerToolSet.connectToDeviceUnified].
   * The claim entry is what lets the registry detect device-busy conflicts
   * the next time another session tries to grab the same device — without it
   * the pinned client could drive a device the registry believes is free.
   * No driver init happens here; the client's next tool call performs that
   * lazily when it touches the device.
   *
   * `suspend` so [resolveDeviceSpec] can call [mcpBridge.getAvailableDevices]
   * directly instead of via `runBlocking`. Bridge failures (timeouts, IO
   * errors) propagate up — the CLI's `device connect` flow already catches
   * exceptions and falls back to a quiet log.
   */
  suspend fun pinMostRecentUnboundMcpSession(
    deviceSpec: String,
    target: String? = null,
    explicitSessionId: String? = null,
  ): PinResult {
    // Normalize the target once — both the bridge call and the diagnostic
    // log line use the same value, so a `"  "` target doesn't get skipped by
    // the bridge call but still leak `(target=  )` into the log.
    val normalizedTarget = target?.takeIf { it.isNotBlank() }

    // Resolve deviceSpec to a TrailblazeDeviceId. We accept the same forms the
    // CLI's --device flag accepts: `<platform>` (defer instance resolution to
    // the bridge), `<platform>/<instance>` (verified against available devices
    // for ANDROID/IOS/DESKTOP — WEB instance ids are virtual and skipped),
    // or a bare instance id we look up in the available-devices list.
    val resolvedDeviceId = resolveDeviceSpec(deviceSpec)
      ?: return PinResult.DeviceNotFound(deviceSpec)

    // Snapshot the registry — ConcurrentHashMap's entries() is weakly
    // consistent, which is what we want: a session that's racing to bind
    // itself elsewhere may not be visible, but that's fine (we'll just skip
    // pinning it; the shell user can re-run `device connect`).
    val candidates = sessionContexts.entries
      .filter { (_, ctx) ->
        val name = ctx.mcpClientName
        name != null &&
          name != TRAILBLAZE_CLI_CLIENT_NAME &&
          ctx.associatedDeviceId == null
      }

    if (candidates.isEmpty()) return PinResult.NoCandidates

    val winner = if (explicitSessionId != null) {
      candidates.firstOrNull { it.key == explicitSessionId }
        ?: return PinResult.ExplicitSessionNotFound(explicitSessionId)
    } else {
      candidates.maxByOrNull { it.value.lastActive }
        ?: return PinResult.NoCandidates
    }

    val (winnerId, winnerCtx) = winner

    // Re-check the unbound invariant under the session-context lock right
    // before we write. Between the filter snapshot above and this point the
    // session may have raced through its own `device()` call and bound itself
    // to a different device — in that case silently overwriting would be the
    // exact "never silently re-pin an active client" behavior the doc
    // promises NOT to do. Lock on the context object so concurrent writes
    // from the request handler serialize against ours.
    synchronized(winnerCtx) {
      if (winnerCtx.associatedDeviceId != null) {
        return PinResult.NoCandidates
      }
      winnerCtx.setAssociatedDevice(resolvedDeviceId)
    }

    // Now that we've recorded the binding on the session context, register
    // the claim so the device-claim registry knows this session owns this
    // device. Without this step, a competing session calling `device()` on
    // the same instance would see "no holder" and silently take over while
    // the pinned client thinks it still owns the device. We use the same
    // claim() call connectToDeviceUnified uses; same-session re-claims are
    // idempotent so the pinned client's eventual `device()` call (if it ever
    // makes one) just refreshes the timestamp.
    try {
      if (!claimDeviceFromIdleHolder(resolvedDeviceId, winnerId)) {
        Console.log("[MCP PIN] Not pinning: session ${winnerId.take(8)}… closed before it could claim ${resolvedDeviceId.instanceId}")
        return PinResult.DeviceNotFound(deviceSpec)
      }
    } catch (e: DeviceUnavailableException) {
      // Another session is actively driving this device, or it can't be claimed. Roll back the
      // pin we just wrote — leaving associatedDeviceId set would route the
      // pinned client's next tool call to a device it doesn't own.
      synchronized(winnerCtx) {
        if (winnerCtx.associatedDeviceId == resolvedDeviceId) {
          winnerCtx.clearAssociatedDevice()
        }
      }
      Console.log(
        "[MCP PIN] Rolled back pin: device ${resolvedDeviceId.instanceId} can't be claimed: ${e.message}"
      )
      return PinResult.DeviceNotFound(deviceSpec)
    }

    if (normalizedTarget != null) {
      // Track whether the bridge actually accepted the target write. We only
      // fire `tools/list_changed` when the pinned session's effective toolset
      // truly changed — a thrown exception or a null return (unknown target
      // id, per the bridge contract) leaves the session's tools unchanged, so
      // forcing every connected client to refetch in those cases is pure
      // churn. Mirrors the success-gated callback in
      // [DeviceManagerToolSet.setSessionTargetForBoundDevice] (which throws on
      // null return; here we catch + log, so we have to check explicitly).
      val targetApplied = try {
        mcpBridge.setSessionTargetForDevice(resolvedDeviceId, normalizedTarget) != null
      } catch (e: Exception) {
        // Surfacing the failure here would leave the session pinned to the
        // device but with no target. Log + continue — the shell session that
        // just connected has already pinned the target on the *daemon* level
        // for its own bound device, and the next time the MCP client touches
        // the device the bridge will report whatever target is active.
        Console.log(
          "[MCP PIN] setSessionTargetForDevice failed for ${resolvedDeviceId.toFullyQualifiedDeviceId()}: ${e.message}"
        )
        false
      }
      if (targetApplied) {
        // The pinned session's exposed toolset just changed (target-specific
        // tools like `myapp_launchSignedIn` may have appeared or disappeared).
        // Re-register so the SDK fires `notifications/tools/list_changed` and
        // the MCP client refetches. Refresh is a no-op for sessions without a
        // registered [Server] (e.g. test fixtures that bypass
        // `createSessionForClient`) — guarded inside [refreshToolsForSession].
        refreshToolsForSession(winnerId)
      }
    }

    Console.log(
      "[MCP PIN] Pinned session $winnerId (client=${winnerCtx.mcpClientName}) to " +
        "${resolvedDeviceId.toFullyQualifiedDeviceId()}" +
        (normalizedTarget?.let { " (target=$it)" } ?: ""),
    )
    emitDebugState()
    return PinResult.Pinned(
      sessionId = winnerId,
      mcpClientName = winnerCtx.mcpClientName,
      deviceId = resolvedDeviceId,
    )
  }

  /**
   * Resolves a CLI-style device spec (`android`, `android/emulator-5554`, or a
   * bare instance id) to a [TrailblazeDeviceId] using the same heuristics the
   * CLI uses on the host side. Returns `null` when nothing matches.
   *
   * For `<platform>/<instance>` specs on validated platforms (ANDROID, IOS,
   * DESKTOP) the instance id is checked against [mcpBridge.getAvailableDevices]
   * so a typo'd spec returns null rather than producing a synthetic device id
   * that points nowhere. WEB instance ids are virtual (e.g. `web/checkout`
   * names a browser session that may not exist yet), so we accept them
   * unconditionally — same policy the CLI's own `--device` flag uses.
   */
  private suspend fun resolveDeviceSpec(deviceSpec: String): TrailblazeDeviceId? {
    val parts = deviceSpec.split("/", limit = 2)
    val platform = TrailblazeDevicePlatform.fromString(parts[0])
    if (platform != null) {
      val instanceId = parts.getOrNull(1)?.takeIf { it.isNotBlank() }
      if (instanceId != null) {
        // WEB instance ids are virtual; don't validate. Other platforms must
        // point to a known device, otherwise we'd silently accept typos like
        // `android/does-not-exist` and pin a session to a non-existent target.
        if (platform == TrailblazeDevicePlatform.WEB) {
          return TrailblazeDeviceId(instanceId = instanceId, trailblazeDevicePlatform = platform)
        }
        val available = mcpBridge.getAvailableDevices()
        return available.firstOrNull {
          it.trailblazeDeviceId.trailblazeDevicePlatform == platform &&
            it.trailblazeDeviceId.instanceId == instanceId
        }?.trailblazeDeviceId
      }
      // Platform-only spec (e.g. `android`) — defer to the bridge: pick the
      // currently-bound device if it matches, otherwise the first available
      // device on that platform.
      mcpBridge.getCurrentlySelectedDeviceId()
        ?.takeIf { it.trailblazeDevicePlatform == platform }
        ?.let { return it }
      val available = mcpBridge.getAvailableDevices()
      return available.firstOrNull { it.trailblazeDeviceId.trailblazeDevicePlatform == platform }
        ?.trailblazeDeviceId
    }
    // Not a known platform — treat the whole spec as an instance id and look
    // it up in the available-devices list.
    val available = mcpBridge.getAvailableDevices()
    return available.firstOrNull { it.trailblazeDeviceId.instanceId == deviceSpec }
      ?.trailblazeDeviceId
  }

  @OptIn(InternalAgentToolsApi::class)
  fun configureMcpServer(): Server {
    val server = Server(
      Implementation(
        name = "Trailblaze MCP server",
        version = "0.1.0",
      ),
      ServerOptions(
        capabilities = ServerCapabilities(
          prompts = ServerCapabilities.Prompts(listChanged = true),
          resources = ServerCapabilities.Resources(subscribe = true, listChanged = true),
          tools = ServerCapabilities.Tools(listChanged = true),
          logging = ServerCapabilities.Logging, // Enable logging notifications
        ),
      ),
    )

    return server
  }

  fun addToolsAsMcpToolsFromRegistry(
    newToolRegistry: ToolRegistry,
    mcpServer: Server,
    mcpSessionId: McpSessionId,
  ) {
    // On re-registration (mode/target/config refresh), remove host tools that the new
    // registry no longer contains — e.g. `runPrompt` after the daemon LLM is unconfigured
    // via `config(SET llmProvider=none)`. `addTool` below only ever adds (it's idempotent
    // by name for surviving tools), so without this diff the SDK server keeps serving a
    // tool the refreshed registry dropped, and a client refetching after
    // `tools/list_changed` still sees and can call it. TrailblazeTools are diffed the same
    // way, at the end of `registerTools`, against the prior per-session name set.
    val previousHostToolNames = hostMcpToolRegistryBySession[mcpSessionId.sessionId]
      ?.tools?.map { it.descriptor.name }?.toSet() ?: emptySet()
    val newHostToolNames = newToolRegistry.tools.map { it.descriptor.name }.toSet()
    val droppedHostToolNames = previousHostToolNames - newHostToolNames
    if (droppedHostToolNames.isNotEmpty()) {
      mcpServer.removeTools(droppedHostToolNames.toList())
      Console.log("[MCP] Removed ${droppedHostToolNames.size} host tool(s) no longer in registry: ${droppedHostToolNames.joinToString()}")
    }

    hostMcpToolRegistryBySession[mcpSessionId.sessionId] = newToolRegistry

    Console.log("[MCP] Registering ${newToolRegistry.tools.size} tools from Koog registry")
    newToolRegistry.tools.forEach { tool ->
      // Koog 1.0.0 broadened the iteration type from Tool<*, *> to ToolBase<*, *>
      // (super-type that no-metadata Tool and metadata-aware ToolBase implementations
      // both extend). Capture as `tool` and read `.descriptor` / `.name` through ToolBase.
      try {
      // Build properties JsonObject directly (following Koog pattern).
      // Post-process each property to simplify nullable anyOf patterns for broad
      // MCP client compatibility (see simplifyNullableAnyOf).
      val properties = buildJsonObject {
        (tool.descriptor.requiredParameters + tool.descriptor.optionalParameters).forEach { param ->
          put(param.name, param.toMcpJsonSchemaObject().simplifyNullableAnyOf())
        }
      }

      val required = tool.descriptor.requiredParameters.filterNonNullableRequired()

      // Always provide properties (even if empty) - Goose client expects properties to be present
      // Previously we used ToolSchema() for empty tools, but this omits the "properties" field
      // which causes Goose to fail with "Cannot convert undefined or null to object"
      val inputSchema = ToolSchema(properties = properties, required = required)

      mcpServer.addTool(
        name = tool.descriptor.name,
        description = tool.descriptor.description,
        inputSchema = inputSchema,
      ) { request: CallToolRequest ->

        // Extract MCP progress token from request metadata (_meta.progressToken)
        // This token is sent by the client to correlate progress notifications with the request
        val mcpProgressToken = request.meta?.get("progressToken")?.let { progressTokenValue ->
          when (progressTokenValue) {
            is JsonPrimitive -> RequestId.StringId(progressTokenValue.content)
            else -> null
          }
        }

        // Look up the correct MCP session context using the current MCP session ID.
        // This is set by the HTTP handler when a request comes in via asContextElement().
        // For STDIO transport, the thread-local may not be set, so we fall back to
        // lastActiveMcpSessionId (safe because STDIO has exactly one session).
        // We do NOT use lastActiveMcpSessionId for HTTP multi-session because it could
        // route to the wrong session under concurrency.
        val threadLocalSession = currentMcpSessionId.get()
        val currentMcpSession = threadLocalSession ?: lastActiveMcpSessionId
        val activeMcpSessionContext = currentMcpSession?.let { sessionContexts[it] }

        // Store MCP progress token for this session (used for notifications/progress)
        activeMcpSessionContext?.mcpProgressToken = mcpProgressToken

        // Also update the mcpServerSession if it's not set (race condition fix)
        if (activeMcpSessionContext?.mcpServerSession == null && currentMcpSession != null) {
          val serverSession = sessionServerSessions[currentMcpSession]
          if (serverSession != null) {
            activeMcpSessionContext?.mcpServerSession = serverSession
          }
        }

        // Lazily populate client name from SDK handshake (covers STDIO path
        // and any HTTP race conditions where onSessionInitialized fires
        // before handleInitialize sets clientVersion)
        if (activeMcpSessionContext?.mcpClientName == null) {
          activeMcpSessionContext?.mcpServerSession?.clientVersion?.name?.let { name ->
            activeMcpSessionContext.mcpClientName = name
            Console.log("[MCP] Client identified: $name (session=$currentMcpSession)")
            emitDebugState()
          }
        }

        // Build a coroutine context element that propagates the per-session device ID
        // to the IO thread during tool execution. asContextElement sets the ThreadLocal when
        // the coroutine resumes on the IO thread and restores it on suspension/completion,
        // preventing races between concurrent HTTP sessions.
        // NOTE: Do NOT call mcpBridge.selectDeviceForSession() here — that would set the
        // ThreadLocal on the handler thread (Netty event loop), which races with other sessions.
        val associatedDevice = activeMcpSessionContext?.associatedDeviceId
        val deviceIdContext = associatedDevice?.let { deviceId ->
          McpDeviceContext.currentDeviceId.asContextElement(deviceId)
        } ?: EmptyCoroutineContext

        val toolName = tool.descriptor.name

        @Suppress("UNCHECKED_CAST")
        val koogTool = newToolRegistry.getTool(toolName)
          ?: return@addTool CallToolResult(
            content = mutableListOf(TextContent("Error: Tool '$toolName' not found in registry")),
            isError = true,
          )

        // Convert request arguments to JsonObject
        val argumentsJsonObject = when (val args = request.arguments) {
          null -> JsonObject(emptyMap())
          else -> args
        }

        // ════════════════════════════════════════════════════════════════════════════════
        // MCP TOOL CALL LOGGING - Separate request/response for full trace visibility
        // TraceId correlates: request → inner loop activity → response
        // This maps cleanly to OpenTelemetry spans when we add that later
        // ════════════════════════════════════════════════════════════════════════════════
        val startTime = System.currentTimeMillis()
        val traceId = TraceId.generate(TraceId.Companion.TraceOrigin.MCP)
        val mcpSessionIdForLog = currentMcpSession ?: "unknown"

        // Resolve the Trailblaze session ID used for logging (must precede request log).
        // Wrap in deviceIdContext so ensureSessionAndGetId resolves the correct device
        // for this MCP session (the ThreadLocal isn't set yet on the handler thread).
        // Resolving may create the session: the ownership observations bracket it, so a recording
        // this call starts is the session's own (see "Recording ownership" on the session context).
        activeMcpSessionContext?.noteRecordingsBeforeOwnToolCall()
        val sessionIdForLog = withContext(deviceIdContext) {
          resolveSessionIdForLog(
            toolName = toolName,
            args = argumentsJsonObject,
            fallbackMcpSessionId = mcpSessionIdForLog,
          )
        }
        activeMcpSessionContext?.noteRecordingsAfterOwnToolCall()

        // Log REQUEST immediately (before any processing). The request is written before its tool
        // runs, so before the tool can register what it declares secret: credential-named fields,
        // what a `step`'s `tools` declare secret, and the session's known secrets are masked here.
        val loggableArgs = mcpRequestArgsForLog(argumentsJsonObject, sessionIdForLog)
        val argsPreview = loggableArgs.toString().take(500)
        Console.log("[MCP] -> $toolName (trace=${traceId.traceId}, session=$mcpSessionIdForLog) args=$argsPreview${if (loggableArgs.toString().length > 500) "..." else ""}")


        // Save REQUEST log to disk (before processing starts)
        saveToolCallRequestLog(
          toolName = toolName,
          toolArgs = loggableArgs,
          mcpSessionId = mcpSessionIdForLog,
          sessionIdForLog = sessionIdForLog,
          traceId = traceId,
        )

        // Mark this tool call as in-flight on the session — DeviceClaimRegistry
        // reads currentToolCall to decide whether a competing claim should
        // yield (idle holder) or fail with a busy error (active holder).
        activeMcpSessionContext?.beginToolCall(
          InFlightToolCall(
            toolName = toolName,
            argsSummary = summarizeToolArgs(toolName, argumentsJsonObject),
            traceId = traceId.traceId,
          ),
        )
        try {
          val koogToolArgs = koogTool.decodeArgs(
            argumentsJsonObject.toKoogJSONObject(),
            KotlinxSerializer(TrailblazeJsonInstance),
          )

          // Execute tool in background thread to prevent UI blocking.
          // deviceIdContext propagates the per-session device ID ThreadLocal across
          // the coroutine context switch, preventing cross-session device races.
          // Timeout prevents indefinite hangs when a device session crashes mid-execution
          // (e.g., device driver dies, Maestro session fails). Without this, a broken device
          // connection can leave the MCP call blocked forever, confusing the MCP client.
          // The action only: other arguments carry objectives, typed text and selectors.
          val spanArgs = buildMap {
            put("tool", toolName)
            (argumentsJsonObject["action"] as? JsonPrimitive)?.contentOrNull?.let { put("action", it) }
          }
          // A session tool call: a background classifier rebuild can't swap the runtime under it.
          val toolResponse = asSessionToolCall(currentMcpSession) {
            TrailblazeTracer.traceSuspend("handleToolCall", "mcp", spanArgs) {
              withTimeout(resolveMcpToolExecutionTimeoutMs()) {
                withContext(Dispatchers.IO + deviceIdContext) {
                  @OptIn(InternalAgentToolsApi::class)
                  koogTool.executeUnsafe(args = koogToolArgs)
                }
              }
            }
          }

          // Koog 1.0.0 removed the `ToolResult` interface (tools now carry their own TResult
          // generic and override `encodeResultToString` for serialization). Fall back to
          // toString() for all tool response shapes.
          val toolResponseMessage = toolResponse.toString()

          val durationMs = System.currentTimeMillis() - startTime

          // Detect error responses from tools that return error strings
          // rather than throwing exceptions (e.g., "Error: No Android device available")
          // Also detect structured JSON errors (e.g., {"success":false,"error":"..."})
          val isToolError = toolResponseMessage.startsWith("Error:") ||
            toolResponseMessage.startsWith("Failed:") ||
            hasJsonErrorField(toolResponseMessage)

          // Log RESPONSE (after processing complete)
          val resultPreview = toolResponseMessage.take(200)
          val statusTag = if (isToolError) "TOOL_ERROR" else "OK"
          Console.log("[MCP] <- $toolName $statusTag (${durationMs}ms, trace=${traceId.traceId}) $resultPreview${if (toolResponseMessage.length > 200) "..." else ""}")

          // Save RESPONSE log to disk
          saveToolCallResponseLog(
            toolName = toolName,
            mcpSessionId = mcpSessionIdForLog,
            sessionIdForLog = sessionIdForLog,
            traceId = traceId,
            successful = !isToolError,
            resultSummary = toolResponseMessage.take(2000).toJsonElement(),
            errorMessage = if (isToolError) toolResponseMessage else null,
            durationMs = durationMs,
          )

          CallToolResult(
            content = mutableListOf(
              TextContent(toolResponseMessage),
            ),
            isError = isToolError,
          )
        } catch (e: Throwable) {
          // Catch Throwable (not just Exception) to also handle Error subclasses
          // (OutOfMemoryError, StackOverflowError, etc.) that would otherwise
          // propagate to the MCP SDK and close the transport connection.
          val durationMs = System.currentTimeMillis() - startTime

          // Log CancellationException specifically — these can indicate the STDIO
          // transport died or the coroutine scope was cancelled externally.
          if (e is kotlinx.coroutines.CancellationException) {
            Console.error("[MCP] ← $toolName CANCELLED (${durationMs}ms, trace=${traceId.traceId}) — coroutine was cancelled. Cause: ${e.cause?.let { "${it::class.simpleName}: ${it.message}" } ?: "no cause"}")
            Console.error("[MCP]   Stack: ${e.stackTraceToString().take(1000)}")
          }

          // Unwrap reflection wrappers (InvocationTargetException) to surface the
          // actual root cause. Koog's ToolSet.executeUnsafe uses Kotlin reflection
          // (KCallables.callSuspendBy) which wraps thrown exceptions.
          // Log the full exception chain for debugging
          Console.error("[MCP] Exception chain: ${generateSequence(e) { it.cause }.joinToString(" -> ") { "${it::class.qualifiedName ?: it::class.simpleName}: ${it.message}" }}")
          Console.error("[MCP] Stack trace: ${e.stackTraceToString().take(2000)}")
          val rootCause = generateSequence(e) { it.cause }
            .firstOrNull { it::class.simpleName != "InvocationTargetException" }
            ?: e

          // Return error result instead of throwing - allows LLM to see the error
          // Include exception class name for better debugging when message is null
          val errorMessage = rootCause.message?.takeIf { it.isNotBlank() }
            ?: "${rootCause::class.simpleName ?: "Unknown exception"} (no message)"

          // Log RESPONSE (error case) — log both wrapper and root cause for full picture
          Console.error("[MCP] ← $toolName ERROR (${durationMs}ms, trace=${traceId.traceId}) ${e::class.simpleName}: ${e.message}" +
            if (rootCause !== e) " [caused by ${rootCause::class.simpleName}: ${rootCause.message}]" else "")

          // Save RESPONSE log to disk (error case)
          saveToolCallResponseLog(
            toolName = toolName,
            mcpSessionId = mcpSessionIdForLog,
            sessionIdForLog = sessionIdForLog,
            traceId = traceId,
            successful = false,
            resultSummary = JsonPrimitive("Error: $errorMessage"),
            errorMessage = errorMessage,
            durationMs = durationMs,
          )

          CallToolResult(
            content = mutableListOf(
              TextContent("Error: $errorMessage"),
            ),
            isError = true,
          )
        } finally {
          activeMcpSessionContext?.noteRecordingsAfterOwnToolCall()
          activeMcpSessionContext?.endToolCall()
        }
      }
      Console.log("[MCP] Registered tool: ${tool.descriptor.name}")
      } catch (e: Exception) {
        Console.error("[MCP] FAILED to register tool '${tool.descriptor.name}': ${e::class.simpleName}: ${e.message}")
      }
    }
  }

  /**
   * MCP Server using Streamable HTTP transport with multi-session support.
   *
   * This replaces the previous SSE-based implementation with a simpler HTTP-based approach:
   * - Client sends JSON-RPC requests via HTTP POST to /mcp
   * - Server creates session on-demand when clients connect (not pre-created at startup)
   * - Session management via Mcp-Session-Id header
   * - Optional GET /mcp for server-to-client streaming (notifications)
   *
   * Multi-session architecture:
   * - Each MCP client (Firebender, Claude Desktop, etc.) gets its own transport + session
   * - The StreamableHttpServerTransport SDK is single-session, so we create one per client
   * - When a request arrives without a session ID, a new transport is created
   * - Subsequent requests with a session ID are routed to the correct transport
   *
   * @param port The HTTP port to listen on
   * @param httpsPort The HTTPS port to listen on
   * @param wait Whether to block until server stops (default: false)
   * @return The embedded server instance
   */
  fun startStreamableHttpMcpServer(
    port: Int = TrailblazeDevicePort.TRAILBLAZE_DEFAULT_HTTP_PORT,
    httpsPort: Int = TrailblazeDevicePort.TRAILBLAZE_DEFAULT_HTTPS_PORT,
    wait: Boolean = false,
    /** Trail Runner route registered by [additionalRouteRegistration], or null when unavailable. */
    trailRunnerPath: String? = null,
    /**
     * Optional hook to register additional Ktor routes alongside the daemon's
     * built-ins. Used by host-layer modules (e.g. trailblaze-host's waypoint graph
     * endpoint) that need to surface UIs on the same server but live in a higher
     * module than this one. Invoked inside the routing block, before the catchall.
     */
    additionalRouteRegistration: (io.ktor.server.routing.Routing.() -> Unit)? = null,
    /** [LendingPort], when this daemon also serves its device leases on one. */
    lendingPort: Int? = null,
  ): EmbeddedServer<*, *> {
    // Refuse a port a device could be allocated. `adb forward` would take it from us silently,
    // and the daemon would go unreachable rather than fail loudly here.
    TrailblazeDevicePort.requireDaemonPortsOutsideDeviceAllocationRange(port, httpsPort)
    if (lendingPort != null) {
      check(lendingPort != port && lendingPort != httpsPort) {
        "${LendingPort.ENV_VAR} ($lendingPort) must differ from the daemon's HTTP and HTTPS ports"
      }
      check(lendingPort !in TrailblazeDevicePort.DEVICE_ALLOCATION_PORT_RANGE) {
        "${LendingPort.ENV_VAR} ($lendingPort) is inside the device port range " +
          "${TrailblazeDevicePort.DEVICE_ALLOCATION_PORT_RANGE.first}-${TrailblazeDevicePort.DEVICE_ALLOCATION_PORT_RANGE.last}, " +
          "where a device's adb forward would take it"
      }
    }
    // Before the first client connects: its `initialize` lists LLM providers, and the Ollama one
    // is a PATH search the CLI's handshake bound should not wait on.
    JvmLLMProvidersUtil.warmUpInBackground()

    serverStartTimeMillis = System.currentTimeMillis()
    emitDebugState()
    Console.log("═══════════════════════════════════════════════════════════")
    Console.log("Starting Trailblaze MCP Server (Streamable HTTP)")
    Console.log("  HTTP Port:  $port")
    Console.log("  HTTPS Port: $httpsPort")
    Console.log("  MCP endpoint: http://localhost:$port/mcp")
    Console.log("")
    Console.log("  Transport: Streamable HTTP (MCP Spec 2025-11-25)")
    Console.log("  - POST /mcp → SSE stream with JSON-RPC responses")
    Console.log("  - GET /mcp  → SSE stream for progress notifications (custom)")
    Console.log("  - DELETE /mcp → Session termination")
    Console.log("")
    Console.log("Connection flow:")
    Console.log("  1. Client sends POST to /mcp with JSON-RPC request")
    Console.log("  2. Server creates session (if new) and returns Mcp-Session-Id header")
    Console.log("  3. Client includes Mcp-Session-Id header in subsequent requests")
    Console.log("  4. Optional: GET /mcp for server-to-client streaming")
    Console.log("")
    Console.log("  ✅ Progress notifications SUPPORTED via custom SSE channel!")
    Console.log("═══════════════════════════════════════════════════════════")
    Console.log("Will Wait: $wait")

    // Track active transports by session ID - one transport per client
    val activeTransports = ConcurrentHashMap<String, StreamableHttpServerTransport>()

    /**
     * Releases everything [closedSessionId] holds: its scripted-tool runtime, device claims and
     * recordings, and its transport. Runs when the client ends the session with `DELETE`, and when
     * [closeIfAbandoned] decides a client left without one, having already claimed the close
     * ([closeClaimed]).
     */
    fun closeSession(closedSessionId: String, closeClaimed: Boolean = false) {
      Console.log("MCP session closed: $closedSessionId")

      // If terminateSession() or the reaper already cleaned up this session, or is doing so now,
      // short-circuit. This prevents double-cleanup when a device is force-claimed (terminateSession
      // runs first, then the transport closes and fires this callback). Claiming the close before
      // reading the context means a closer that just finished can't be mistaken for a live session.
      val ownsClose = closeClaimed || markSessionClosing(closedSessionId)
      val sessionContext = sessionContexts[closedSessionId]
      if (!ownsClose || sessionContext == null) {
        if (ownsClose) finishSessionClosing(closedSessionId)
        Console.log("Session $closedSessionId already cleaned up or closing (e.g., by terminateSession)")
        activeTransports.remove(closedSessionId)
        emitDebugState()
        return
      }

      // Finalizers may call ctx.tools, so the scripted runtime must drain while devices and the
      // session execution context are still registered and usable.
      runBlocking { clearSessionScriptToolRuntime(closedSessionId) }

      // End the Trailblaze session gracefully and cancel running automation. Every device the
      // session addresses, not just the active one: a named bind warms that device's driver, so
      // stopping at `associatedDeviceId` would leave the rest of the roster connected.
      cleanDevicesOnClose(closedSessionId, sessionContext) { deviceId ->
        cleanupDeviceOnSessionClose(deviceId, "MCP session closure", closedSessionId, sessionContext)
      }
      // A cast is not handed over, even with a member another session now drives: each member can
      // have a different claimant, so no one session could own it.
      forgetBoundDeviceRoster(closedSessionId)

      // Release device claims for this session
      deviceClaimRegistry.releaseAllForSession(closedSessionId)

      // Invoke session closed callback for any custom cleanup
      sessionContext.onSessionClosed?.invoke()

      // Cancel the session's coroutine scope to prevent leaks
      sessionContext.close()

      // Clean up remaining session state
      sessionContexts.remove(closedSessionId)
      sessionCreationTimes.remove(closedSessionId)
      sessionServerSessions.remove(closedSessionId)
      sessionMcpServers.remove(closedSessionId)
      activeTransports.remove(closedSessionId)
      sseNotificationChannels.remove(closedSessionId)?.close()
      registeredTrailblazeToolNamesBySession.remove(closedSessionId)
      hostMcpToolRegistryBySession.remove(closedSessionId)
      sessionScriptToolRuntimeMutexes.remove(closedSessionId)
      finishSessionClosing(closedSessionId)

      emitDebugState()
    }

    /**
     * Closes [sessionId] when its client left without ending it. Claude Code ends a session by
     * dropping its connections rather than sending `DELETE`, so the only sign it is gone is its
     * notification stream closing for good. Left open, the session keeps its device claim and the
     * scripted-tool runtime its device bound, one `bun` subprocess per inline tool, for the
     * daemon's lifetime. A client still there reopens the stream or sends a request within the
     * grace period, and a request still running is waited for. An open stream is checked
     * directly, because a client can reopen it before the server notices the old one died.
     */
    suspend fun closeIfAbandoned(
      sessionId: String,
      sessionContext: TrailblazeMcpSessionContext,
      streamClosedAt: Instant,
    ) {
      val graceMs = abandonedSessionGraceMsForTest ?: ABANDONED_SESSION_GRACE_MS
      do {
        delay(graceMs)
        // null: a request is still running, so check again after another grace period.
        val claimed: Boolean? = synchronized(sessionAdmissionLock) {
          when {
            sessionContexts[sessionId] !== sessionContext ||
              sessionContext.lastActive > streamClosedAt ||
              sessionContext.openNotificationStreams.get() > 0 -> false
            sessionContext.inFlightRequests.get() > 0 -> null
            else -> markSessionClosing(sessionId)
          }
        }
        if (claimed == false) return
      } while (claimed == null)
      Console.log("[MCP GET/SSE] Session $sessionId did not return within ${graceMs}ms; closing it as abandoned")
      closeSession(sessionId, closeClaimed = true)
    }

    /**
     * Creates a new MCP server, transport, and session for a connecting client.
     * Each client gets its own server + transport combination to enable multi-session support.
     */
    suspend fun createSessionForClient(
      origin: String? = null,
    ): StreamableHttpServerTransport {
      // Create a fresh MCP server for this client
      val mcpServer: Server = configureMcpServer()

      // Create a fresh transport for this client
      // enableJsonResponse = true means POST returns JSON responses directly.
      //
      // Per MCP Spec: "the server MUST either return Content-Type: text/event-stream,
      // to initiate an SSE stream, or Content-Type: application/json"
      // We're choosing JSON for POST responses (simpler, more compatible).
      //
      // GET/SSE for server-to-client notifications is handled separately.
      val transport = StreamableHttpServerTransport(
        StreamableHttpServerTransport.Configuration(enableJsonResponse = true),
      )

      // Variable to hold the ServerSession after createSession returns.
      // The callback fires asynchronously when the client sends 'initialize', so we need to
      // make the ServerSession available to the callback via this captured variable.
      var serverSessionHolder: ServerSession? = null

      // Set up session callbacks for this transport
      transport.setOnSessionInitialized { generatedSessionId ->
        Console.log("[MCP SESSION] onSessionInitialized callback fired for: $generatedSessionId")

        // Store the transport so subsequent requests can find it
        activeTransports[generatedSessionId] = transport

        // Store the ServerSession (captured from createSession result)
        serverSessionHolder?.let { serverSession ->
          sessionServerSessions[generatedSessionId] = serverSession
        }

        val mcpSessionId = McpSessionId(generatedSessionId)
        // Create session context WITH the mcpServerSession (available via serverSessionHolder)
        val sessionContext = TrailblazeMcpSessionContext(
          mcpServerSession = serverSessionHolder,
          mcpSessionId = mcpSessionId,
          mode = defaultMode,
          origin = origin,
        )
        sessionContext.activeRecordingOnDevice = ::activeRecordingOn

        // Populate client name from the SDK's initialize handshake.
        // clientVersion is set by handleInitialize() before onSessionInitialized fires.
        serverSessionHolder?.clientVersion?.name?.let { name ->
          sessionContext.mcpClientName = name
          Console.log("[MCP SESSION] Client identified: $name")
        }

        sessionContexts[generatedSessionId] = sessionContext
        sessionCreationTimes[generatedSessionId] = System.currentTimeMillis()
        // New session, new audience: re-arm both misconfiguration reporters so a broken
        // `tool_sets:` or an unloadable target is reported to whoever just connected. Both dedupes
        // are process-wide, which on a daemon that stays up for days would otherwise mean only the
        // first session ever hears about it.
        resetDeclaredToolSetProblemReporting()
        reportedTargetToolFailures.clear()
        // Cache the per-session [Server] so out-of-band events (mode change,
        // target change) can locate it via [refreshToolsForSession] without
        // threading the closure variable through every downstream callsite.
        sessionMcpServers[generatedSessionId] = mcpServer

        // Wire up mode change callback for this session — re-register tools when mode changes
        sessionContext.onModeChanged = { newMode ->
          Console.log("[MCP SESSION] Mode changed to ${newMode.name} for session $generatedSessionId — re-registering tools")
          registerTools(mcpServer, mcpSessionId, sessionContext)
          emitDebugState()
        }

        // Register tools with the REAL per-session context.
        // This ensures DeviceManagerToolSet, StepToolSet, and TrailTool all operate on
        // the actual session (device association, recording, cleanup) rather than a
        // throwaway placeholder. Safe to call here because the client can only invoke
        // tools after the initialize handshake completes.
        registerTools(mcpServer, mcpSessionId, sessionContext)

        // Auto-connect to single mobile device (non-blocking)
        sessionContext.sendProgressNotificationsScope.launch {
          autoConnectSingleDevice(sessionContext)
          emitDebugState()
        }

        emitDebugState()
      }

      transport.setOnSessionClosed { closedSessionId -> closeSession(closedSessionId) }

      // Connect the server to the transport — this enables the transport to process requests.
      // The onSessionInitialized callback fires when the client sends 'initialize',
      // at which point tools are registered with the real session context.
      val serverSession = mcpServer.createSession(transport)

      // Store the ServerSession so the callback can access it when it fires
      serverSessionHolder = serverSession

      return transport
    }

    val server = embeddedServer(
      factory = Netty,
      configure = {
        // Increase from 8KB default to handle large proxy headers (e.g. X-Forwarded-Client-Cert)
        maxHeaderSize = 65536
        configureForSelfSignedSsl(
          requestedHttpPort = port,
          requestedHttpsPort = httpsPort,
          lendingPort = lendingPort,
        )
      },
    ) {
      if (lendingPort != null) {
        // Ahead of every route: a call on the lending port reaches the lease routes or nothing.
        intercept(io.ktor.server.application.ApplicationCallPipeline.Setup) {
          val call = context
          if (call.request.local.localPort == lendingPort && !LendingPort.serves(call.request.uri)) {
            call.respondText(
              "port $lendingPort serves only device leases",
              status = io.ktor.http.HttpStatusCode.NotFound,
            )
            finish()
          }
        }
      }
      // Install ContentNegotiation with McpJson for MCP type serialization
      install(ContentNegotiation) {
        json(McpJson)
      }

      // Install SSE plugin for the legacy SSE transport (supports notifications!)
      install(SSE)

      logsServerKtorEndpoints(
        logsRepo = logsRepo,
        homeCallbackHandler = homeCallbackHandler,
        trailRunnerPath = trailRunnerPath,
        installContentNegotiation = false,
        // Always register CLI callbacks
        cliCallbacks = CliEndpointCallbacks(
          onRunRequest = { request, onProgress ->
            onRunRequest?.invoke(request, onProgress)
              ?: CliRunResponse(success = false, error = "Run handler not configured")
          },
          onShutdownRequest = {
            // This runs on the request's event-loop thread, where a direct System.exit deadlocks
            // against Ktor's shutdown hook (see DaemonExit) — the port closes but the JVM and its
            // subprocesses never die.
            DaemonExit.exitOffCallerThread()
          },
          onCliExecRequest = onCliExecRequest?.let { handler ->
            { request -> handler(request) }
          },
          additionalActiveRunSummaries = additionalActiveRunSummaries,
          statusProvider = {
            // Bounded and suspend on purpose: the device scan walks live adb/RPC channels and
            // can hang indefinitely when a device wedges. An unbounded (or runBlocking) call
            // here turns every status poll into a permanently parked Netty worker until the
            // whole daemon stops answering - status must degrade to 0 devices instead.
            val deviceCount = try {
              kotlinx.coroutines.withTimeoutOrNull(5.seconds) {
                mcpBridge.getAvailableDevices().size
              } ?: 0
            } catch (_: Exception) {
              0
            }
            val uptimeSeconds = if (serverStartTimeMillis > 0) {
              (System.currentTimeMillis() - serverStartTimeMillis) / 1000
            } else {
              0
            }
            val anchorFile = try {
              xyz.block.trailblaze.config.project.TrailblazeWorkspaceConfigResolver
                .resolveConfigFile(java.nio.file.Paths.get(""))
            } catch (_: Exception) {
              null
            }
            CliStatusResponse(
              running = true,
              port = port,
              connectedDevices = deviceCount,
              uptimeSeconds = uptimeSeconds,
              version = readVersionFromClasspath(),
              workspaceAnchor = anchorFile?.absolutePath,
              // Captured by WorkspaceCompileBootstrap.bootstrap() at daemon startup;
              // null if the daemon's running scratch (no workspace) or hasn't
              // bootstrapped yet. Reading the in-memory snapshot instead of an on-disk
              // hash file means the value reflects exactly the state the daemon
              // loaded — no chance of a stale file misrepresenting the daemon.
              workspaceContentHash =
                xyz.block.trailblaze.config.project.WorkspaceContentHasher.lastCapturedHash,
              servedTrailmaps =
                xyz.block.trailblaze.config.ServedTrailmaps.of(mcpBridge.getAvailableAppTargets()),
              pid = ProcessHandle.current().pid(),
              capabilities = additionalCliCapabilities,
            )
          },
        ),
        additionalRouteRegistration = additionalRouteRegistration,
      )
      routing {
        // STREAMABLE HTTP TRANSPORT ENDPOINT (at /mcp)
        // STREAMABLE HTTP TRANSPORT (per MCP Spec 2025-11-25)
        // https://modelcontextprotocol.io/specification/2025-11-25/basic/transports
        // - POST /mcp: Returns JSON responses (per spec: server chooses JSON or SSE)
        // - GET /mcp: Returns SSE stream for server-to-client notifications
        //
        // POST /mcp - JSON-RPC request endpoint with JSON response
        post("/mcp") {
          withContext(Dispatchers.IO) {
            // Check for existing session
            val sessionIdHeader = call.request.headers["mcp-session-id"]
            val admittedContext = sessionIdHeader?.let { sessionContexts[it] }

            val transport = if (sessionIdHeader != null) {
              // Existing session — single atomic lookup avoids TOCTOU race with DELETE/close.
              val existingTransport = activeTransports[sessionIdHeader]
              // Also checked against the live maps: a close that finished after the lookups above
              // has already dropped its claim, and only the removed entries show it.
              val admitted = existingTransport != null && synchronized(sessionAdmissionLock) {
                (
                  !closingMcpSessionIds.containsKey(sessionIdHeader) &&
                    activeTransports[sessionIdHeader] === existingTransport &&
                    sessionContexts[sessionIdHeader] === admittedContext
                  ).also { open ->
                  if (open) {
                    admittedContext?.inFlightRequests?.incrementAndGet()
                    // Refresh per-session liveness signal so MCP-session-pinning
                    // (`pinMostRecentUnboundMcpSession`) picks the freshest real
                    // MCP client when a shell `device connect` fires.
                    admittedContext?.lastActive = kotlinx.datetime.Clock.System.now()
                  }
                }
              }
              existingTransport?.takeIf { admitted } ?: run {
                Console.log(
                  "[MCP] Unknown session ID: $sessionIdHeader - returning 404 per MCP spec. " +
                    "Client should re-initialize. If using Firebender/Cursor, click 'Refresh All'.",
                )
                call.response.status(HttpStatusCode.NotFound)
                call.respondText(
                  """{"jsonrpc":"2.0","error":{"code":-32000,"message":"Session not found. Please re-initialize (Firebender/Cursor: click Refresh All)."}}""",
                  ContentType.Application.Json,
                )
                return@withContext
              }
            } else {
              // No session ID - new client, create session
              // Origin header lets the CLI/desktop tell us *where* a session
              // came from (e.g. argv `snapshot -d android`, or `desktop-ui`).
              // Surfaced in the device-busy error so users can see what's
              // currently driving the device.
              val origin = call.request.headers["X-Trailblaze-Origin"]
                ?.takeIf { it.isNotBlank() }
                ?.take(200)
              Console.log("[MCP] Creating new session for client (origin=$origin)...")
              createSessionForClient(origin = origin)
            }

            // Set the current MCP session ID for tools to look up the correct session context.
            // asContextElement() propagates the ThreadLocal across coroutine context switches.
            // NOTE: We do NOT set lastActiveMcpSessionId here — that's only for STDIO transport.
            // In HTTP multi-session mode, the thread-local is the only safe mechanism.
            val effectiveMcpSessionId = sessionIdHeader ?: transport.sessionId ?: "unknown"

            try {
              withContext(currentMcpSessionId.asContextElement(effectiveMcpSessionId)) {
                // Process the request - SDK handles JSON response
                transport.handlePostRequest(null, call)
              }
            } finally {
              admittedContext?.inFlightRequests?.decrementAndGet()
            }

            // Finalize the just-created session's `mcpClientName`. The SDK's
            // `setOnSessionInitialized` callback fires INSIDE `mcpServer.createSession()`
            // BEFORE `serverSessionHolder` is assigned, so the synchronous write inside
            // that callback no-ops and we land here with `mcpClientName = null`. The
            // lazy-populate inside the tool dispatcher only fires on the FIRST
            // `tools/call`, so a brand-new MCP client that hasn't called a tool yet has
            // `mcpClientName = null` — which `pinMostRecentUnboundMcpSession` excludes,
            // breaking the OOBE flow where the user opens an MCP client and immediately
            // runs `trailblaze device connect` in a terminal BEFORE the agent has done
            // anything. See [finalizeNewSessionClientName] for the full rationale.
            if (sessionIdHeader == null) {
              transport.sessionId?.let { finalizeNewSessionClientName(it) }
            }
          }
        }

        // GET /mcp - SSE stream for server-to-client notifications
        // Per spec: "The client MAY issue an HTTP GET to the MCP endpoint. This can be
        // used to open an SSE stream, allowing the server to communicate to the client,
        // without the client first sending data via HTTP POST."
        //
        // GET /mcp - Custom SSE stream for server-to-client notifications
        // The SDK's handleGetRequest rejects GET with enableJsonResponse=true,
        // so we implement our own SSE endpoint that bypasses the SDK.
        //
        // Note: sse() handler is defined first but Ktor may still route to get() for non-SSE
        sse("/mcp") {
          val sessionIdHeader = call.request.headers["mcp-session-id"]
          if (sessionIdHeader == null) {
            Console.log("[MCP GET/SSE] No session ID header - closing SSE")
            close()
            return@sse
          }

          val sessionContext = sessionContexts[sessionIdHeader]
          if (sessionContext == null) {
            Console.log("[MCP GET/SSE] No active session for: $sessionIdHeader - closing SSE")
            close()
            return@sse
          }

          Console.log("[MCP GET/SSE] Opening custom notification stream for session: $sessionIdHeader")

          // Create a channel for this SSE connection.
          // DROP_OLDEST keeps the latest events when buffer is full (newest are most relevant).
          // onUndeliveredElement logs drops so operators have visibility.
          //
          // Known tradeoff: tools/list_changed shares this channel with progress notifications,
          // so a progress burst that overflows the buffer can evict a queued list_changed — and
          // unlike progress it has no follow-up, so the client keeps a stale tool list until its
          // next tools/list. Accepted for now: refreshes fire on connect/target-switch, which
          // rarely coincides with a progress burst, and every drop is logged. If it bites,
          // coalesce a "tools dirty" flag re-emitted on channel drain.
          val notificationChannel = Channel<String>(
            capacity = 256,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
            onUndeliveredElement = { dropped ->
              Console.log("[MCP GET/SSE] Dropped notification for session $sessionIdHeader (buffer full): ${dropped.take(100)}...")
            },
          )
          // Also checked against the live map, as in the POST handler.
          val admitted = synchronized(sessionAdmissionLock) {
            (!closingMcpSessionIds.containsKey(sessionIdHeader) && sessionContexts[sessionIdHeader] === sessionContext).also { open ->
              if (open) {
                // Refresh liveness signal: opening the notification stream is a clear
                // sign the client is alive. Mirrors the POST-handler touch above so
                // pinMostRecentUnboundMcpSession sees the latest of either signal.
                sessionContext.lastActive = kotlinx.datetime.Clock.System.now()
                sessionContext.openNotificationStreams.incrementAndGet()
                sseNotificationChannels[sessionIdHeader] = notificationChannel
              }
            }
          }
          if (!admitted) {
            Console.log("[MCP GET/SSE] Session $sessionIdHeader is closing - closing SSE")
            close()
            return@sse
          }

          // Register the sender callback on the session context
          sessionContext.customSseNotificationSender = { jsonRpcMessage ->
            notificationChannel.trySend(jsonRpcMessage)
          }

          // Send periodic SSE comment keepalives to prevent idle connection timeouts
          // (Ktor's default ~45s) from killing the stream. The heartbeat sends `: heartbeat`
          // comments which are ignored by SSE clients but keep the TCP connection alive.
          // A failed heartbeat write is how a dropped client shows up. Ktor's own `heartbeat {}`
          // just stops on that failure and leaves the stream open, so closing the channel here is
          // what ends the stream and lets the reaper run.
          val heartbeats = launch(CoroutineName("sse-heartbeat")) {
            val period = sseHeartbeatPeriodForTest ?: SSE_HEARTBEAT_PERIOD
            try {
              while (true) {
                send(comments = "heartbeat")
                delay(period)
              }
            } catch (e: CancellationException) {
              throw e
            } catch (e: Exception) {
              Console.log("[MCP GET/SSE] Heartbeat failed for session $sessionIdHeader (${e.message}) - closing SSE")
            } finally {
              notificationChannel.close()
            }
          }

          try {
            // Stream notifications as SSE events
            // Note: Using default event type (no explicit "event:" field) for broader compatibility
            // Some clients only parse "data:" lines and ignore/mishandle event types
            for (message in notificationChannel) {
              send(data = message)
            }
          } finally {
            // Before anything else, so a request racing this cleanup still counts as the client returning.
            val streamClosedAt = Clock.System.now()
            heartbeats.cancel()
            // Cleanup when SSE connection closes
            Console.log("[MCP GET/SSE] Closing notification stream for session: $sessionIdHeader")
            // Only if this is still the session's stream: a client can reopen it before the server
            // notices this one died, and the newer stream's channel and sender must survive.
            if (sseNotificationChannels.remove(sessionIdHeader, notificationChannel)) {
              sessionContext.customSseNotificationSender = null
            }
            notificationChannel.close()
            sessionContext.openNotificationStreams.decrementAndGet()
            sessionContext.sendProgressNotificationsScope.launch {
              closeIfAbandoned(sessionIdHeader, sessionContext, streamClosedAt)
            }
          }
        }

        // DELETE /mcp - Session termination
        delete("/mcp") {
          withContext(Dispatchers.IO) {
            val sessionIdHeader = call.request.headers["mcp-session-id"]
            val transport = sessionIdHeader?.let { activeTransports[it] }

            if (transport != null) {
              transport.handleDeleteRequest(call)
            } else {
              call.response.status(HttpStatusCode.NotFound)
              call.respondText("{\"error\": \"Session not found\"}")
            }
          }
        }
      }
    }.start(wait = wait)

    Console.log("MCP server started - ready for connections")
    return server
  }

  /**
   * Registers all tools with the MCP server.
   *
   * Every session gets one uniform surface: the core session tools (device, trail,
   * trailEdit, session, toolbox, config, logcat, step, ask) plus the CURRENT target's
   * driver-filtered TrailblazeTools registered as first-class MCP tools. The only
   * LLM-dependent tool is `runPrompt` (it runs the daemon-side agent loop) — it's
   * advertised only when the daemon has an LLM configured, since external MCP clients
   * (Claude Code, Codex) bring their own model and advertising a tool that can't work
   * is a footgun. `step` and `ask` have no-LLM modes and are always advertised.
   *
   * The target-scoped TrailblazeTool surface is re-resolved (and clients notified via
   * `tools/list_changed`) whenever the device, target, or daemon LLM config changes —
   * see [refreshToolsForSession] / [refreshToolsForAllSessions].
   *
   * (Re-)registration is serialized per session via [synchronized] on [sessionContext]:
   * the all-sessions fan-out ([refreshToolsForAllSessions]) can re-register session B
   * off session A's request thread while B is dispatching on another thread, and the
   * per-session tracking set + SDK tool map are not otherwise thread-safe. The lock is
   * reentrant, so the in-handler refresh path (config/device tool → refresh same session)
   * is unaffected.
   *
   * Visible as `internal` so out-of-band events (mode changes via
   * [TrailblazeMcpSessionContext.onModeChanged], device/target changes via
   * [refreshToolsForSession]) can re-invoke it without going through the
   * `createSessionForClient` closure.
   */
  internal fun registerTools(
    mcpServer: Server,
    mcpSessionId: McpSessionId,
    sessionContext: TrailblazeMcpSessionContext,
  ): Boolean = synchronized(sessionContext) {
    registerToolsLocked(mcpServer, mcpSessionId, sessionContext)
  }

  /** Returns false when the target-scoped scripted tools failed to register. */
  @OptIn(InternalAgentToolsApi::class)
  private fun registerToolsLocked(
    mcpServer: Server,
    mcpSessionId: McpSessionId,
    sessionContext: TrailblazeMcpSessionContext,
  ): Boolean {
    Console.log("[MCP] registerTools called for session ${mcpSessionId.sessionId}")

    // Whether the daemon has an LLM configured. Gates the advertisement of the one
    // genuinely LLM-dependent tool (runPrompt — it runs the daemon-side agent loop over
    // natural-language prompts). step() and ask() are NOT gated: both have no-LLM modes.
    // Evaluated per registration, so a runtime `config(SET llmProvider/llmModel)` followed
    // by a refresh picks it up.
    val llmClient = llmClientProvider?.invoke()
    val llmModel = llmModelProvider?.invoke()
    val llmConfigured = llmClient != null && llmModel != null

    // Get or create the per-session set of registered TrailblazeTool names.
    // Using instance-scoped tracking ensures mode changes can clean up previously expanded toolsets.
    // Concurrent set: registerTools is reachable for the same session from the async
    // device-connect / target-change callbacks, so the per-session name set must tolerate
    // concurrent clear/addAll without ConcurrentModificationException or lost removals.
    val registeredTrailblazeToolNames = registeredTrailblazeToolNamesBySession
      .getOrPut(mcpSessionId.sessionId) { ConcurrentHashMap.newKeySet() }

    // On re-registration (mode / device / target change) the prior TrailblazeTools are
    // diffed away at the END of this method, not here — same shape as the host-tool diff
    // in addToolsAsMcpToolsFromRegistry. Removing up front instead left the session
    // advertising NO target-scoped tools for the whole body of this method, and that gap
    // is client-visible: the device-connect refresh runs asynchronously AFTER
    // connectToDevice has already returned, so a client that calls tools/list right after
    // connecting can land inside the window and see only the session tools — no `tap`, no
    // `tapOnPoint` — and conclude the device has none. Re-registering in place is safe
    // because the SDK's tool registry is keyed by name and addTool atomically replaces an
    // existing entry, so a surviving tool is never duplicated and never momentarily absent.
    val previouslyRegisteredToolNames = registeredTrailblazeToolNames.toSet()
    val newlyRegisteredToolNames = mutableSetOf<String>()

    // Create the TrailblazeTool bridge for device control tools
    val trailblazeToolBridge = TrailblazeToolToMcpBridge(
      mcpBridge = mcpBridge,
      sessionContext = sessionContext,
      // Class-backed and descriptor-backed (scripted) calls count as session calls, so a
      // background classifier rebuild never swaps the runtime under one.
      runAsSessionCall = { id, call -> asSessionToolCall(id.sessionId, call) },
    )

    val initialToolRegistry = ToolRegistry {
      // Minimal default tools: device management and session control only
      // ObservationToolSet (getScreenState, viewHierarchy) NOT registered by default
      // to keep large screen payloads out of the primary context window.
      // Add via additionalToolsProvider if needed for manual inspection.
      // Device connection tool (quick connect for device control persona)
      val deviceManagerTools = DeviceManagerToolSet(
        sessionContext = sessionContext,
        mcpBridge = mcpBridge,
        deviceClaimRegistry = deviceClaimRegistry,
        onTerminateSession = ::terminateSession,
        onDeviceConnected = {
          ensureSessionScriptToolRuntime(mcpSessionId.sessionId)
          // The driver is only known once a device is bound — re-register so the
          // target-scoped TrailblazeTools for the new driver are advertised and the
          // client sees a tools/list_changed. Closes the stale-snapshot gap where a
          // device connected after registration kept the pre-connect surface.
          refreshToolsForSession(mcpSessionId.sessionId)
        },
        onTargetAppChanged = {
          ensureSessionScriptToolRuntime(mcpSessionId.sessionId)
          refreshToolsForSession(mcpSessionId.sessionId)
        },
        onSessionTargetChanged = ::refreshToolsForSession,
        onPinMostRecentUnboundMcpSession = ::pinMostRecentUnboundMcpSession,
      ).asTools()
      // runPrompt drives the daemon-side agent loop, so it's LLM-dependent.
      tools(
        if (llmConfigured) deviceManagerTools
        else deviceManagerTools.filter { it.descriptor.name != DeviceManagerToolSet.TOOL_RUN_PROMPT },
      )

      // switchDevice, advertised only once the session has bound a SECOND device under a
      // name — with fewer than two there is nothing to switch between, and a single-device
      // session shouldn't pay context for a tool whose only argument it can't satisfy.
      // The gate is re-evaluated on every registration and every bind/unbind chains a
      // refreshToolsForSession, so the tool appears when the roster reaches two and is
      // diffed away again by addToolsAsMcpToolsFromRegistry when it drops below.
      if (sessionContext.advertisesMultiDeviceTools()) {
        tools(
          MultiDeviceToolSet(
            sessionContext = sessionContext,
            mcpBridge = mcpBridge,
            // The devices can differ in driver and per-device target, so the whole
            // target-scoped surface is resolved against the newly-active one.
            onActiveDeviceChanged = { refreshToolsForSession(mcpSessionId.sessionId) },
          ).asTools(),
        )
      }

      // Trail management tool (for test authoring persona)
      val trailLogEmitter = LogEmitter { log ->
        try {
          logsRepo.saveLogToDisk(log)
        } catch (e: Exception) {
          Console.log("[MCP] Warning: Failed to save trail objective log: ${e.message}")
        }
      }
      val activeSessionIdProvider = { mcpBridge.getActiveSessionId() }
      tools(
        TrailMcpTool(
          sessionContext = sessionContext,
          mcpBridge = mcpBridge,
          logEmitter = trailLogEmitter,
          logsRepo = logsRepo,
          sessionIdProvider = activeSessionIdProvider,
          deviceClassifiersProvider = deviceClassifiersProvider,
        ).asTools(),
      )

      // Configuration tool (query/update settings via MCP)
      tools(
        ConfigToolSet(
          sessionContext = sessionContext,
          mcpBridge = mcpBridge,
          // Target/LLM config changes shift the advertised tool surface for every
          // session (target-scoped TrailblazeTools; LLM-gated ask/runPrompt), so
          // re-register them all and fire tools/list_changed.
          onToolSurfaceConfigChanged = ::refreshToolsForAllSessions,
        ).asTools(),
      )

      // Tool discovery (available even without a device or LLM configured)
      tools(
        ToolDiscoveryToolSet(
          sessionContext = sessionContext,
          allTargetAppsProvider = { mcpBridge.getAvailableAppTargets() },
          currentTargetProvider = {
            // Device-scoped so `--target` set via `device connect` shows up
            // in toolbox/discovery for the bound device, not the daemon-wide
            // default. Without this, the LLM/CLI sees a tool list built
            // against the daemon-wide target instead of the one the user
            // actually bound.
            findCurrentTarget(activeDeviceId(sessionContext))
          },
          currentDriverTypeProvider = {
            mcpBridge.getDriverType()
          },
          // The classifiers the session's scripted tools are gated against, kept even when the
          // gate rejected every tool, so the listing matches what dispatch accepts. Not probed
          // yet = unknown, which lists gated tools.
          currentDeviceClassifiersProvider = {
            sessionDeviceClassifications.known(mcpSessionId.sessionId, activeDeviceId(sessionContext))
          },
          // resourceSourceProvider intentionally omitted — its default
          // `platformConfigResourceSource()` is workspace-aware, so workspace-authored
          // `*.trailhead.yaml` files surface in role lists with no
          // explicit wiring. The workspace dir is resolved through `WorkspaceConfigDirHolder`,
          // installed by `TrailblazeWorkspaceConfigBootstrap` at CLI startup — same
          // `TrailblazeWorkspaceConfigResolver.resolve(...)` that `AppTargetDiscovery` uses.
        ).asTools(),
      )

      // Session management tool (start/stop with capture, save, browse)
      tools(
        SessionToolSet(
          sessionContext = sessionContext,
          mcpBridge = mcpBridge,
          logsRepo = logsRepo,
          sessionIdProvider = activeSessionIdProvider,
          deviceClassifiersProvider = deviceClassifiersProvider,
        ).asTools(),
      )

      // Logcat query/assert tool (for verifying internal app state: analytics, UJ signals)
      tools(
        LogcatToolSet(
          sessionContext = sessionContext,
          deviceIdProvider = { sessionContext.associatedDeviceId },
        ).asTools(),
      )

      // Two-tier agent MCP tools: step(), ask()
      // step(tools=...) works without an LLM (direct tool execution mode).
      // step() without tools and ask() require an LLM for screen analysis.
      val dynamicToolRepoProvider = suspend { ensureSessionScriptToolRuntime(mcpSessionId.sessionId)?.toolRepo }
      val uiActionExecutor = BridgeUiActionExecutor(
        mcpBridge = mcpBridge,
        dynamicToolRepoProvider = dynamicToolRepoProvider,
      )

      // Build inner agent components only when an LLM is available
      val screenAnalyzer = if (llmClient != null && llmModel != null) {
        val innerSamplingSource = LocalLlmSamplingSource(
          llmClient = llmClient,
          llmModel = llmModel,
          logsRepo = logsRepo,
          sessionIdProvider = { mcpBridge.getActiveSessionId() },
        )
        InnerLoopScreenAnalyzer(
          samplingSource = innerSamplingSource,
          model = llmModel,
        )
      } else null

      // Resolves custom (target-specific) tool classes for the current app target and driver.
      // Evaluated per call so it picks up target/device changes mid-session.
      // Hoisted outside the screenAnalyzer check so direct tool execution (no LLM)
      // can also resolve custom tools for YAML parsing.
      // Always aggregates tools from ALL available targets so that tools from any
      // target can be used regardless of which target is currently selected.
      val customToolClassesProvider: () -> Set<KClass<out TrailblazeTool>> = {
        try {
          val driverType = mcpBridge.getDriverType()
          // Full declared set, exclusions NOT applied: this provider backs YAML *parsing*, so a
          // recorded step naming an excluded tool must still decode. Dispatch is gated elsewhere.
          val tools = if (driverType != null) {
            collectBoundTargetTools(driverType).declared.toolClasses
          } else emptySet()
          Console.log("[TrailblazeMcpServer] Custom tools for $driverType: ${tools.map { it.simpleName }}")
          tools
        } catch (e: Exception) {
          Console.log("[TrailblazeMcpServer] Custom tool loading failed: ${e.message}")
          emptySet()
        }
      }

      val innerAgentToolsProvider = if (screenAnalyzer != null) {
        // Primary automation tools - step, verify, ask (with recording support)
        // Note: Inner agent ALWAYS needs tools, even when includePrimitiveTools=false.
        // For WEB/Playwright devices, the bridge returns Playwright-native tool classes
        // (navigate, click, type, etc.) instead of the Maestro-based toolset. This lambda
        // is evaluated per blaze() call so it picks up device changes mid-session.
        {
          val runtimeState = runBlocking { ensureSessionScriptToolRuntime(mcpSessionId.sessionId) }
          if (runtimeState != null) {
            runtimeState.toolRepo.getCurrentTrailblazeToolDescriptors()
          } else {
          val driverType = mcpBridge.getDriverType()
          // Resolve the active device the same way every register-side
          // callback does (ThreadLocal → session) so multi-device MCP
          // sessions resolve the tool list against the device that's about
          // to run.
          val activeTarget = findCurrentTarget(activeDeviceId(sessionContext))
          // The one scope — same resolution the session repo and `tools/list` read, so the inner
          // agent can never be offered something the session can't dispatch.
          val scope = if (driverType != null && activeTarget != null) {
            activeTarget.resolveToolScopeForDriver(driverType)
          } else null
          val trailmapToolSets = scope?.declaredToolSetIds ?: emptyList()
          // Class-level tool surface: resolved by the SAME helper that advertises tools to
          // external MCP clients, so what the inner agent runs never drifts from what
          // tools/list shows. Custom tools sort first (see the helper) so the LLM sees
          // app-specific tools before generic alternatives.
          // Threading the scope resolved just above, rather than letting this re-derive it: same
          // (target, driver), so re-resolving repeated the catalog merge on every request.
          val classDescriptors = resolveTargetScopedToolClasses(sessionContext, preResolvedScope = scope)
            .mapNotNull { it.toTrailblazeToolDescriptorWithSource() }
          val allTools = classDescriptors
          Console.log(
            "[TrailblazeMcpServer] Inner agent total tools: ${allTools.size} (driver=$driverType, " +
              "target=${activeTarget?.id}, trailmapToolSets=$trailmapToolSets, " +
              "class=${classDescriptors.size})"
          )
          allTools
          }
        }
      } else {
        { emptyList<TrailblazeToolDescriptor>() }
      }
      if (screenAnalyzer != null) {
        Console.log("[TrailblazeMcpServer] Inner agent tools provider registered")
      }

      val stepTools = StepToolSet(
          screenAnalyzer = screenAnalyzer,
          executor = uiActionExecutor,
          screenStateProvider = { fast, includeAnnotated, includeAllElements ->
            // Capture the device ID from the current thread's context before entering
            // runBlocking, which creates a new coroutine scope that doesn't inherit
            // the parent's ThreadLocal-based context element.
            val deviceId = activeDeviceId(sessionContext)
            try {
              runBlocking(
                deviceId?.let { McpDeviceContext.currentDeviceId.asContextElement(it) }
                  ?: EmptyCoroutineContext
              ) {
                ScreenStateCaptureUtil.captureScreenState(
                  mcpBridge,
                  fast = fast,
                  includeAnnotatedScreenshot = includeAnnotated,
                  includeAllElements = includeAllElements,
                )
              }
            } catch (e: Throwable) {
              Console.error("[MCP] screenStateProvider: FAILED — ${e::class.simpleName}: ${e.message}")
              null
            }
          },
          sessionContext = sessionContext,
          availableToolsProvider = innerAgentToolsProvider,
          registeredToolNamesProvider = {
            val sessionToolRepo = runBlocking { ensureSessionScriptToolRuntime(mcpSessionId.sessionId) }?.toolRepo
            resolveDirectlyCallableToolNames(sessionContext, sessionToolRepo)
          },
          logEmitter = trailLogEmitter,
          sessionIdProvider = activeSessionIdProvider,
          driverStatusProvider = { mcpBridge.getDriverConnectionStatus() },
          deviceConnectedProvider = { mcpBridge.getCurrentlySelectedDeviceId() != null },
          toolClassesOverrideProvider = { mcpBridge.getInnerAgentToolClasses() },
          rawToolExecutor = { tool, traceId ->
            val dynamicRepo = dynamicToolRepoProvider()
            if (tool is HostLocalExecutableTrailblazeTool && dynamicRepo != null) {
              (mcpBridge as? HostLocalToolDispatchingBridge)?.executeHostLocalTool(tool, dynamicRepo, traceId)
                ?: mcpBridge.executeTrailblazeTool(tool, blocking = true, traceId = traceId)
            } else {
              mcpBridge.executeTrailblazeTool(tool, blocking = true, traceId = traceId)
            }
          },
          screenSummaryProvider = { details -> uiActionExecutor.getScreenSummary(details) },
          screenshotSaver = { bytes ->
            val sessionId = activeSessionIdProvider()
              ?: mcpBridge.ensureSessionAndGetId(null)
            if (logsRepo != null && sessionId != null) {
              // saveScreenshotBytes sniffs the byte payload via [ImageFormatDetector]
              // and picks the right extension internally — caller doesn't supply it.
              val filename = logsRepo.saveScreenshotBytes(sessionId, bytes)
              val sessionDir = logsRepo.getSessionDir(sessionId)
              java.io.File(sessionDir, filename).absolutePath
            } else null
          },
          customToolClassesProvider = customToolClassesProvider,
          dynamicToolRepoProvider = dynamicToolRepoProvider,
          // Driver and device both come from this session's own device, never the bridge's
          // daemon-wide selection, which another session may have moved.
          currentDeviceProvider = {
            activeDeviceId(sessionContext)?.let { deviceId ->
              resolveDriverTypeForDevice(deviceId)?.let { driverType -> driverType to deviceId }
            }
          },
        ).asTools()
      // Both step() and ask() are always advertised — neither requires the daemon LLM.
      // step()'s direct-execution mode (`tools:` arg) drives the device without an LLM, and
      // ask() falls back to returning raw screen state when no LLM is configured (its whole
      // point for external agents that bring their own reasoning — StepToolSet.ask). The
      // only LLM-gated tool is runPrompt (it runs the daemon-side agent loop over prompts);
      // it's filtered out of the device-manager toolset above when no LLM is configured.
      tools(stepTools)
      Console.log("[TrailblazeMcpServer] step(), ask() tools registered${if (screenAnalyzer == null) " (direct-tools-only mode, no LLM)" else ""}")
    } + additionalToolsProvider(sessionContext, mcpServer)

    addToolsAsMcpToolsFromRegistry(
      newToolRegistry = initialToolRegistry,
      mcpServer = mcpServer,
      mcpSessionId = mcpSessionId,
    )

    // Register the CURRENT target's driver-filtered TrailblazeTools as first-class MCP
    // tools — the same driver-aware, target-scoped resolution the inner-agent tools
    // provider uses, so what an external MCP client can call directly matches what the
    // daemon-side agent would use. NOT the whole catalog: advertising every target's
    // tools was a token bomb for tools/list and surfaced tools the bound app can't run.
    // Before a device is bound the driver is unknown and no TrailblazeTools are
    // advertised yet; device connect, target change, and auto-connect all re-invoke this
    // registration (firing tools/list_changed) so clients refetch the new surface.
    val targetScopedToolClasses = resolveTargetScopedToolClasses(sessionContext)
    trailblazeToolBridge.registerTrailblazeTools(
      toolClasses = targetScopedToolClasses,
      mcpServer = mcpServer,
      mcpSessionId = mcpSessionId,
    )
    newlyRegisteredToolNames.addAll(targetScopedToolClasses.map { it.toolName().toolName })

    // Scripted (.ts) tools become first-class MCP tools too — registered from
    // their TrailblazeToolDescriptor with real JSON Schemas, so an external MCP client
    // (Claude Code, Codex, Goose) can call them directly without going through the `step`
    // tool's inner agent. Scoped to the CURRENT target + bound driver (same scoping model as
    // the class-backed registration above); re-registered (with a `tools/list_changed`)
    // whenever the session's device or target changes. Tracked in the same per-session name
    // set so the end-of-method stale-tool diff covers them.
    // runBlocking: registerTools is a non-suspend API reached from several non-coroutine
    // callers. The blocking cost is normally bounded — collectSessionTargetDescriptorTools
    // launches engines/subprocesses only on a cold target switch (cached per target+driver
    // after) — but the cold build (device discovery, per-inline-tool `bun` subprocess MCP
    // handshakes, on-device session launch) has no internal deadline, and a wedged device can
    // park this dispatcher thread indefinitely while holding the session's runtime mutex
    // (observed live: a cancelled client left the build stuck >25min and every later refresh
    // for the session queued behind it). withTimeout bounds the damage: on expiry the
    // TimeoutCancellationException lands in the catch below and the session keeps its
    // class-backed surface. If refresh paths ever become hot, make this chain suspend
    // end-to-end instead.
    // Degrade gracefully: a single broken scripted tool (QuickJS launch / `bun` synth / schema
    // parse failure inside collectSessionTargetDescriptorTools) must NOT abort the whole refresh
    // — the class-backed tool surface is already registered above and must stay usable. Mirrors
    // the try/catch → empty degradation the class-backed collect* helpers use. The next refresh
    // (device-connect / target-switch, or a classifier re-check) retries the descriptor surface.
    var descriptorToolsRegistered = true
    try {
      val descriptorTools = runBlocking {
        withTimeout(descriptorCollectionTimeoutMsForTest ?: DESCRIPTOR_COLLECTION_TIMEOUT_MS) {
          collectSessionTargetDescriptorTools(sessionContext)
        }
      }
        .filter { it.name !in newlyRegisteredToolNames }
      if (descriptorTools.isNotEmpty()) {
        trailblazeToolBridge.registerTrailblazeToolDescriptors(
          descriptors = descriptorTools,
          mcpServer = mcpServer,
          mcpSessionId = mcpSessionId,
          executeDescriptorTool = { toolName, arguments ->
            executeDescriptorBackedTool(mcpSessionId.sessionId, toolName, arguments)
          },
        )
        newlyRegisteredToolNames.addAll(descriptorTools.map { it.name })
        Console.log(
          "[MCP] Registered ${descriptorTools.size} target-scoped scripted MCP tools: " +
            descriptorTools.joinToString { it.name },
        )
      }
    } catch (e: Exception) {
      Console.error(
        "[MCP] Failed to register target-scoped scripted MCP tools for session " +
          "${mcpSessionId.sessionId}: ${e.message} — continuing with the class-backed surface",
      )
      descriptorToolsRegistered = false
    }

    // The new surface is fully registered, so now drop only what it no longer contains.
    // Logged (like the host-tool diff) so a target switch that drops custom tools leaves a
    // trace — otherwise "my tool disappeared" is invisible.
    val liveHostToolNames = hostMcpToolRegistryBySession[mcpSessionId.sessionId]
      ?.tools?.map { it.descriptor.name }?.toSet() ?: emptySet()
    val staleTrailblazeToolNames = computeStaleToolNamesToRemove(
      previouslyRegisteredToolNames = previouslyRegisteredToolNames,
      newlyRegisteredToolNames = newlyRegisteredToolNames,
      liveHostToolNames = liveHostToolNames,
    )
    if (staleTrailblazeToolNames.isNotEmpty()) {
      Console.log(
        "[TrailblazeMcpServer] Removing ${staleTrailblazeToolNames.size} target-scoped tool(s) " +
          "no longer in the resolved surface: ${staleTrailblazeToolNames.joinToString()}",
      )
      mcpServer.removeTools(staleTrailblazeToolNames.toList())
    }
    registeredTrailblazeToolNames.retainAll(newlyRegisteredToolNames)
    registeredTrailblazeToolNames.addAll(newlyRegisteredToolNames)

    // Register MCP resources. Threading our own `findCurrentTarget` through
    // so the `currentAppTarget` field on the connected-device resource
    // resolves through the SAME per-device → daemon-wide → validity-check
    // chain that tool dispatch uses — one resolver, one place to evolve.
    registerResources(
      mcpServer = mcpServer,
      sessionContext = sessionContext,
      mcpBridge = mcpBridge,
      trailsDirProvider = trailsDirProvider,
      llmModelListsProvider = llmModelListsProvider,
      currentTargetResolver = ::findCurrentTarget,
    )

    mcpServer.onClose { }
    return descriptorToolsRegistered
  }

  /**
   * Auto-connects to a device if there is exactly one Android or iOS device available.
   * Called during session initialization to skip the manual device() handshake.
   *
   * Web browser is always available but not auto-connected — it's a fallback the LLM
   * can choose explicitly via device(action=WEB).
   */
  private suspend fun autoConnectSingleDevice(
    sessionContext: TrailblazeMcpSessionContext,
  ) {
    // Skip if the session already has a device (explicit device() call won the race)
    if (sessionContext.associatedDeviceId != null) {
      Console.log("[MCP] Auto-connect skipped: session already has device ${sessionContext.associatedDeviceId?.instanceId}")
      return
    }
    try {
      val devices = mcpBridge.getAvailableDevices()
      val mobileDevices = devices
        .filter {
          it.platform == TrailblazeDevicePlatform.ANDROID ||
            it.platform == TrailblazeDevicePlatform.IOS
        }
        // Deduplicate by instanceId+platform (multiple driver types for same device)
        .groupBy { it.instanceId to it.platform }
        .map { (_, variants) ->
          val platform = variants.first().platform
          val configuredType = mcpBridge.getConfiguredDriverType(platform)
          if (configuredType != null) {
            variants.find { it.trailblazeDriverType == configuredType } ?: variants.first()
          } else {
            variants.first()
          }
        }

      if (mobileDevices.size == 1) {
        val device = mobileDevices.first()
        Console.log("[MCP] Auto-connecting to single ${device.platform.displayName} device: ${device.instanceId}")

        val deviceId = device.trailblazeDeviceId
        val mcpSessionId = sessionContext.mcpSessionId.sessionId
        if (!claimDeviceFromIdleHolder(deviceId, mcpSessionId)) {
          Console.log("[MCP] Auto-connect skipped: session $mcpSessionId closed while waiting for ${device.instanceId}")
          return
        }

        try {
          mcpBridge.selectDevice(deviceId)
        } catch (e: Exception) {
          releaseIdleClaim(deviceId, mcpSessionId)
          throw e
        }

        sessionContext.setAssociatedDevice(deviceId)
        // Session creation deferred to first blaze/ask call for meaningful naming.
        sessionContext.startImplicitRecording()
        Console.log("[MCP] Auto-connected to ${device.instanceId} (${device.platform.displayName})")
        // Same chain as the explicit connect tool (DeviceManagerToolSet.onDeviceConnected):
        // build the scripted-tool runtime for the newly-bound device, then re-register so the
        // target-scoped TrailblazeTools AND the descriptor-backed scripted tools for it
        // are advertised. For HTTP sessions this fires tools/list_changed; for the stdio path
        // (auto-connect runs before the transport goes live) it's a plain registry update the
        // client sees on its first tools/list.
        ensureSessionScriptToolRuntime(mcpSessionId)
        refreshToolsForSession(mcpSessionId)
      } else {
        Console.log("[MCP] Auto-connect skipped: ${mobileDevices.size} mobile devices found (need exactly 1)")
      }
    } catch (e: Exception) {
      Console.log("[MCP] Auto-connect failed (non-fatal): ${e::class.simpleName}: ${e.message}")
    }
  }

  /**
   * Build a short, human-readable description of what a tool call is doing,
   * embedded in the device-busy error message so users can see what's running.
   *
   * The summary is best-effort: we lift `objective` (blaze/ask/verify), `name`
   * (trail/session start), and `action` (device) out of the args because those
   * are the natural descriptions for those tools. Everything else falls
   * through to a truncated args dump so the message still says *something*
   * meaningful instead of nothing.
   */
  private fun summarizeToolArgs(toolName: String, args: JsonObject): String? {
    fun stringField(key: String): String? =
      (args[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    stringField("objective")?.let { return "\"${it.take(80)}\"" }
    stringField("name")?.let { return "\"${it.take(80)}\"" }
    stringField("action")?.let { return "action=$it" }

    val rendered = args.toString()
    return rendered.take(80).takeIf { rendered.isNotEmpty() }
  }

  /**
   * Saves an MCP tool call REQUEST log to disk.
   *
   * Logged IMMEDIATELY when a request arrives, before any processing.
   * The traceId correlates this with the response and any inner loop activity.
   */
  private fun saveToolCallRequestLog(
    toolName: String,
    toolArgs: JsonObject,
    mcpSessionId: String,
    sessionIdForLog: SessionId,
    traceId: TraceId,
  ) {
    val log = TrailblazeLog.McpToolCallRequestLog(
      toolName = toolName,
      toolArgs = toolArgs,
      mcpSessionId = mcpSessionId,
      traceId = traceId,
      session = sessionIdForLog,
      timestamp = Clock.System.now(),
    )

    try {
      logsRepo.saveLogToDisk(SessionSecrets.scrub(sessionIdForLog, log) ?: return)
    } catch (e: Exception) {
      Console.log("[MCP] Warning: Failed to save request log: ${e.message}")
    }
  }

  /**
   * Saves an MCP tool call RESPONSE log to disk.
   *
   * Logged AFTER processing completes, capturing what we sent back.
   * The traceId correlates this with the original request and inner loop activity.
   * Duration captures the full request→response time (like an OTel span).
   */
  private fun saveToolCallResponseLog(
    toolName: String,
    mcpSessionId: String,
    sessionIdForLog: SessionId,
    traceId: TraceId,
    successful: Boolean,
    resultSummary: JsonElement,
    errorMessage: String?,
    durationMs: Long,
  ) {
    val log = TrailblazeLog.McpToolCallResponseLog(
      toolName = toolName,
      mcpSessionId = mcpSessionId,
      traceId = traceId,
      successful = successful,
      resultSummary = resultSummary,
      errorMessage = errorMessage,
      durationMs = durationMs,
      session = sessionIdForLog,
      timestamp = Clock.System.now(),
    )

    try {
      logsRepo.saveLogToDisk(SessionSecrets.scrub(sessionIdForLog, log) ?: return)
    } catch (e: Exception) {
      Console.log("[MCP] Warning: Failed to save response log: ${e.message}")
    }
  }

  /**
   * MCP Server using STDIO transport (stdin/stdout for JSON-RPC).
   *
   * This is the preferred transport for MCP client integrations (e.g., Claude Desktop,
   * Firebender, Goose) where the MCP client launches Trailblaze as a subprocess and
   * communicates via stdin/stdout.
   *
   * **Important:** Call [Console.useStdErr] before this method to redirect all console
   * output to stderr, keeping stdout clean for the JSON-RPC protocol stream. Because
   * [Console.useStdErr] redirects `System.out` to stderr, callers must capture the
   * original stdout **before** that call and pass it as [stdout].
   *
   * Usage in MCP client configuration:
   * ```json
   * {
   *   "mcpServers": {
   *     "trailblaze": {
   *       "command": "./trailblaze",
   *       "args": ["mcp"]
   *     }
   *   }
   * }
   * ```
   *
   * @param stdout The output stream for JSON-RPC responses. Pass the original
   *   `System.out` captured **before** [Console.useStdErr] was called, so that
   *   the transport writes to the real stdout (fd 1) rather than the redirected stderr.
   *
   * This method blocks until the session is closed by the client.
   */
  suspend fun startStdioMcpServer(
    stdout: OutputStream = System.out,
  ) {
    Console.log("Starting Trailblaze MCP Server (STDIO)")

    val mcpServer: Server = configureMcpServer()

    val mcpSessionId = McpSessionId("stdio-${System.currentTimeMillis()}")
    val sessionContext = TrailblazeMcpSessionContext(
      mcpServerSession = null,
      mcpSessionId = mcpSessionId,
      mode = defaultMode,
    )
    sessionContext.activeRecordingOnDevice = ::activeRecordingOn
    sessionContexts[mcpSessionId.sessionId] = sessionContext
    sessionCreationTimes[mcpSessionId.sessionId] = System.currentTimeMillis()
    sessionMcpServers[mcpSessionId.sessionId] = mcpServer

    // Register tools BEFORE creating the session/transport to avoid a race condition.
    // The MCP client can send tool calls immediately after the initialize handshake,
    // so tools must already be registered when the session goes live.
    // (The HTTP server avoids this by registering in onSessionInitialized, which fires
    // after handshake but before tool calls are accepted.)
    lastActiveMcpSessionId = mcpSessionId.sessionId
    try {
      registerTools(mcpServer, mcpSessionId, sessionContext)
    } catch (e: Exception) {
      Console.error("[MCP STDIO] FATAL: Failed to register tools: ${e::class.simpleName}: ${e.message}")
      throw e
    }

    // Auto-connect to single mobile device before going live
    autoConnectSingleDevice(sessionContext)

    val transport = StdioServerTransport(
      System.`in`.asSource().buffered(),
      stdout.asSink().buffered(),
    )

    val session = mcpServer.createSession(transport)
    sessionContext.mcpServerSession = session

    Console.log("STDIO MCP server ready — waiting for JSON-RPC on stdin")

    val done = Job()
    session.onClose {
      Console.error("[MCP STDIO] Session closing — STDIO transport connection ended")
      Console.error("[MCP STDIO]   Session: ${mcpSessionId.sessionId}")
      Console.error("[MCP STDIO]   Associated device: ${sessionContext.associatedDeviceId?.instanceId ?: "none"}")
      Thread.currentThread().let { t ->
        Console.error("[MCP STDIO]   Close triggered on thread: ${t.name} (id=${t.id})")
      }
      markSessionClosing(mcpSessionId.sessionId)
      // Keep the session and addressed devices live until opaque resource callbacks finish.
      runBlocking { clearSessionScriptToolRuntime(mcpSessionId.sessionId) }
      // End session gracefully and cancel running automation for this STDIO session — for every
      // addressed device, since each named bind warmed its own driver.
      sessionContext.addressedDeviceIds().forEach { deviceId ->
        cleanupDeviceOnSessionClose(deviceId, "STDIO session closure", mcpSessionId.sessionId, sessionContext)
      }
      forgetBoundDeviceRoster(mcpSessionId.sessionId)
      deviceClaimRegistry.releaseAllForSession(mcpSessionId.sessionId)

      sessionContext.onSessionClosed?.invoke()
      sessionContext.close()

      sessionContexts.remove(mcpSessionId.sessionId)
      sessionCreationTimes.remove(mcpSessionId.sessionId)
      sessionMcpServers.remove(mcpSessionId.sessionId)
      registeredTrailblazeToolNamesBySession.remove(mcpSessionId.sessionId)
      hostMcpToolRegistryBySession.remove(mcpSessionId.sessionId)
      sessionScriptToolRuntimeMutexes.remove(mcpSessionId.sessionId)
      finishSessionClosing(mcpSessionId.sessionId)
      done.complete()
    }
    done.join()
  }

  /**
   * Converts a string to a JsonElement for log storage.
   * If the string is valid JSON, returns the parsed JsonElement.
   * Otherwise, returns the string wrapped in a JsonPrimitive.
   */
  private fun String.toJsonElement(): JsonElement {
    return try {
      TrailblazeJsonInstance.parseToJsonElement(this)
    } catch (e: Exception) {
      JsonPrimitive(this)
    }
  }

  /**
   * Drops the named cast [mcpSessionId] declared to the host. After the devices' sessions are
   * ended, so it only forgets bookkeeping — left behind, the cast would pull the next session
   * opened on any of its devices, by any MCP session, onto the whole roster.
   */
  private fun forgetBoundDeviceRoster(mcpSessionId: String) {
    try {
      mcpBridge.setBoundDeviceRoster(mcpSessionId, emptyList())
    } catch (e: Exception) {
      Console.error("Error forgetting the device roster of $mcpSessionId: ${e.message}")
    }
  }

  private fun endRecordingOn(deviceId: TrailblazeDeviceId) {
    // Bind the per-session device ID so getActiveSessionId/endSession target the right device.
    val deviceContextElement = McpDeviceContext.currentDeviceId.asContextElement(deviceId)
    try {
      runBlocking(deviceContextElement) {
        // Only end the session if one was actually created (session creation is deferred
        // to the first blaze/ask call, so a connect-then-disconnect has no session to end).
        if (mcpBridge.getActiveSessionId() != null) {
          withTimeout(SESSION_END_TIMEOUT_MS) { mcpBridge.endSession() }
        }
      }
    } catch (e: Exception) {
      Console.error("Error ending session: ${e.message}")
    }
  }

  internal fun cleanupDeviceOnSessionClose(
    deviceId: TrailblazeDeviceId,
    closeReason: String,
    closingMcpSessionId: String,
    closingSessionContext: TrailblazeMcpSessionContext,
  ) {
    // A recording the closing session found running is not its to end — nor is the automation
    // driving it, nor the device connection its owner is still using. See "Recording ownership" on
    // TrailblazeMcpSessionContext.
    val foundRunning = closingSessionContext.recordingFoundRunningOn(deviceId)
    if (foundRunning != null) {
      Console.log(
        "Leaving session ${foundRunning.value} running on device ${deviceId.instanceId}: MCP session " +
          "$closingMcpSessionId found it running rather than started it ($closeReason)",
      )
      return
    }

    // A cast member on the recording another member was found running joined it through the cast.
    // Ending it — or cancelling its automation, which ends the whole session it is on — would end the
    // other client's work. The dissolved cast takes the member off it; its connection is still ours.
    val joinedFoundRunning = closingSessionContext.recordingFoundRunningOnAnyDevice(deviceId)
    if (joinedFoundRunning != null) {
      Console.log(
        "Leaving session ${joinedFoundRunning.value} running: device ${deviceId.instanceId} joined it " +
          "through MCP session $closingMcpSessionId's cast, which found it running ($closeReason)",
      )
    } else {
      Console.log("Ending session and cancelling automation on device ${deviceId.instanceId} due to $closeReason")
      // End the Trailblaze session first so it gets a clean Ended status in the report.
      endRecordingOn(deviceId)
      try {
        mcpBridge.cancelAutomation(deviceId)
      } catch (e: Exception) {
        Console.error("Error cancelling automation: ${e.message}")
      }
    }

    if (shouldReleasePersistentDeviceConnectionOnSessionClose(deviceId, closingMcpSessionId)) {
      mcpBridge.releasePersistentDeviceConnection(deviceId)
    }
  }

  /**
   * The recording running on [deviceId] right now. [TrailblazeMcpBridge.getActiveSessionId] answers
   * for the device bound in [McpDeviceContext.currentDeviceId], so this binds it for the one call and
   * puts the caller's binding back.
   */
  private fun activeRecordingOn(deviceId: TrailblazeDeviceId): SessionId? {
    val prior = McpDeviceContext.currentDeviceId.get()
    McpDeviceContext.currentDeviceId.set(deviceId)
    return try {
      mcpBridge.getActiveSessionId()
    } catch (e: Exception) {
      Console.log("[MCP] Could not read the active session on ${deviceId.instanceId}: ${e.message}")
      null
    } finally {
      McpDeviceContext.currentDeviceId.set(prior)
    }
  }

  internal fun shouldReleasePersistentDeviceConnectionOnSessionClose(
    deviceId: TrailblazeDeviceId,
    closingMcpSessionId: String,
  ): Boolean {
    // Android: releasing while a yielded-to session still claims the device
    // tears down the on-device RPC server and wedges system_server.
    if (deviceId.trailblazeDevicePlatform != TrailblazeDevicePlatform.ANDROID) {
      return true
    }
    val currentClaim = deviceClaimRegistry.getClaim(deviceId)
    return currentClaim == null || currentClaim.mcpSessionId == closingMcpSessionId
  }

  private suspend fun resolveSessionIdForLog(
    toolName: String,
    args: JsonObject,
    fallbackMcpSessionId: String,
  ): SessionId {
    // Defer session creation to the first blaze/ask call so the session is named
    // after the first objective (e.g., "Tap the login button") rather than a generic name.
    val shouldEnsureSession = toolName == McpToolNames.TOOL_STEP ||
      toolName == McpToolNames.TOOL_ASK

    val sessionId = if (shouldEnsureSession) {
      val testName = when (toolName) {
        McpToolNames.TOOL_STEP ->
          (args["objective"] as? JsonPrimitive)?.content?.trim()?.take(80)
        McpToolNames.TOOL_ASK ->
          (args["question"] as? JsonPrimitive)?.content?.trim()?.take(80)
        else -> null
      }?.takeIf { it.isNotBlank() }
      // This must run BEFORE the request log so the session start log is first.
      mcpBridge.ensureSessionAndGetId(testName)
    } else {
      mcpBridge.getActiveSessionId()
    }

    return sessionId ?: SessionId(fallbackMcpSessionId)
  }

  /**
   * Detects structured JSON error payloads from tools that return JSON with an "error" field
   * (e.g., ConfigToolSet returns `{"success":false,"error":"Unknown config key"}`).
   * Returns false for non-JSON strings or JSON without a non-null "error" field.
   */
  private fun hasJsonErrorField(message: String): Boolean {
    if (!message.startsWith("{")) return false
    return try {
      val obj = Json.parseToJsonElement(message) as? JsonObject ?: return false
      val errorValue = obj["error"]?.jsonPrimitive?.contentOrNull
      !errorValue.isNullOrEmpty()
    } catch (_: Exception) {
      false
    }
  }

  private suspend fun preselectDeviceForSession(action: String?, args: JsonObject) {
    val devices = mcpBridge.getAvailableDevices()
    if (devices.isEmpty()) return

    val targetDevice = when (action) {
      "CONNECT" -> {
        val deviceId = (args["deviceId"] as? JsonPrimitive)?.content
        devices.find { it.instanceId == deviceId }
      }
      "ANDROID" -> devices.find { it.platform == TrailblazeDevicePlatform.ANDROID }
      "IOS" -> devices.find { it.platform == TrailblazeDevicePlatform.IOS }
      "WEB" -> devices.find { it.platform == TrailblazeDevicePlatform.WEB }
      else -> null
    }

    if (targetDevice != null) {
      mcpBridge.selectDevice(targetDevice.trailblazeDeviceId)
    }
  }
}

/**
 * The target-scoped tool names a re-registration should un-advertise: what the session
 * advertised before, minus what the freshly-resolved surface still contains, minus every
 * tool name the host registry is currently serving.
 *
 * Subtracting [liveHostToolNames] is the part that isn't obvious. Host tools are registered
 * earlier in the same re-registration pass, and MCP tools live in one flat name-keyed map —
 * so a stale target-scoped name that happens to equal a live host tool's name would remove
 * the host tool that had just taken that name. The host surface runs its own diff in
 * `addToolsAsMcpToolsFromRegistry`; this removal must not reach into it.
 */
internal fun computeStaleToolNamesToRemove(
  previouslyRegisteredToolNames: Set<String>,
  newlyRegisteredToolNames: Set<String>,
  liveHostToolNames: Set<String>,
): Set<String> = previouslyRegisteredToolNames - newlyRegisteredToolNames - liveHostToolNames

/**
 * [args] as the session's MCP request log keeps them: credential-named fields masked, then the
 * session's known secrets. A `step`'s `tools` YAML has what each of its tools declares secret
 * masked too, since the request is written before any of them runs to register it.
 */
internal fun mcpRequestArgsForLog(args: JsonObject, sessionId: SessionId): JsonObject {
  val named = args.withToolsYamlSecretsMasked().withCredentialFieldsMasked(REDACTED_TOOL_ARG_PLACEHOLDER) as JsonObject
  val secrets = SessionSecrets.valuesFor(sessionId)
  if (secrets.isEmpty()) return named
  return runCatching {
    Json.parseToJsonElement(SessionSecrets.scrubText(sessionId, named.toString())) as JsonObject
  }.getOrElse { JsonObject(mapOf("redacted" to JsonPrimitive(REDACTED_TOOL_ARG_PLACEHOLDER))) }
}

/** The `step` argument holding a YAML tool sequence to run directly. */
private const val STEP_TOOLS_ARG = "tools"

private fun JsonObject.withToolsYamlSecretsMasked(): JsonObject {
  val tools = (this[STEP_TOOLS_ARG] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return this
  val masked = TrailblazeYaml.Default.toolsYamlWithSecretsMasked(tools)
  return if (masked == tools) this else JsonObject(this + (STEP_TOOLS_ARG to JsonPrimitive(masked)))
}
