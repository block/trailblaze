package xyz.block.trailblaze.host.ios

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.containsExactly
import assertk.assertions.doesNotContain
import assertk.assertions.hasSize
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.Clock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import xyz.block.trailblaze.AgentMemory
import xyz.block.trailblaze.api.AgentDriverAction
import xyz.block.trailblaze.api.ScreenState
import xyz.block.trailblaze.api.ViewHierarchyTreeNode
import xyz.block.trailblaze.devices.TrailblazeDeviceClassifier
import xyz.block.trailblaze.devices.TrailblazeDeviceId
import xyz.block.trailblaze.devices.TrailblazeDeviceInfo
import xyz.block.trailblaze.devices.TrailblazeDevicePlatform
import xyz.block.trailblaze.devices.TrailblazeDriverType
import xyz.block.trailblaze.exception.TrailblazeException
import xyz.block.trailblaze.logs.client.TrailblazeLogger
import xyz.block.trailblaze.logs.client.TrailblazeLog
import xyz.block.trailblaze.logs.client.TrailblazeSession
import xyz.block.trailblaze.logs.client.temp.OtherTrailblazeTool
import xyz.block.trailblaze.logs.model.SessionId
import xyz.block.trailblaze.toolcalls.ExecutableTrailblazeTool
import xyz.block.trailblaze.toolcalls.TrailblazeToolClass
import xyz.block.trailblaze.toolcalls.TrailblazeToolExecutionContext
import xyz.block.trailblaze.toolcalls.TrailblazeToolRepo
import xyz.block.trailblaze.toolcalls.TrailblazeToolResult
import xyz.block.trailblaze.toolcalls.TrailblazeToolSet
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * Pins [IosDriverTrailblazeAgent.runTool]'s handling of [OtherTrailblazeTool] placeholders —
 * the unknown-at-decode-time shape callers without their own repo (e.g. the daemon's
 * `BridgeUiActionExecutor` no-repo fallback) forward for the device agent to resolve.
 *
 * Regression coverage for the iOS CLI smoke `verify` failure where a repo-resolvable
 * assertion tool reached the AXe one-shot dispatch as a placeholder and failed with
 * "Tool OtherTrailblazeTool is not a known TrailblazeTool shape" instead of resolving.
 */
class IosDriverTrailblazeAgentRunToolTest {

  @BeforeTest
  fun clearRecordedExecutions() {
    RecordingEchoTool.executedValues.clear()
  }

  private class FakeIosDeviceManager(private val screenState: ScreenState? = null) : IosDeviceManager {
    val executedActions = mutableListOf<IosDriverAction>()
    val actionsInsideSpan = mutableListOf<IosDriverAction>()
    var screenStateReads = 0
      private set
    private var openSpans = 0

    override fun getScreenState(): ScreenState {
      screenStateReads++
      return screenState ?: error("not needed by these tests")
    }

    override fun execute(action: IosDriverAction): IosDeviceManager.ExecutionResult {
      executedActions.add(action)
      if (openSpans > 0) actionsInsideSpan.add(action)
      return IosDeviceManager.ExecutionResult()
    }

    override fun shareScreenReads(): AutoCloseable {
      openSpans++
      return AutoCloseable { openSpans-- }
    }
  }

  private fun buildAgent(
    deviceManager: FakeIosDeviceManager,
    toolRepo: TrailblazeToolRepo?,
    logDriverActions: Boolean = true,
  ): IosDriverTrailblazeAgent = IosDriverTrailblazeAgent(
    deviceManager = deviceManager,
    trailblazeLogger = TrailblazeLogger.createNoOp(),
    trailblazeDeviceInfoProvider = { testDeviceInfo },
    sessionProvider = { TrailblazeSession(sessionId = SessionId("test"), startTime = Clock.System.now()) },
    trailblazeToolRepo = toolRepo,
    logDriverActions = logDriverActions,
  )

  private fun runAssertVisible(deviceManager: FakeIosDeviceManager, logDriverActions: Boolean) {
    val agent = buildAgent(
      deviceManager = deviceManager,
      toolRepo = TrailblazeToolRepo.withDynamicToolSets(
        customToolClasses = TrailblazeToolSet.NonLlmTrailblazeTools,
        driverType = TrailblazeDriverType.IOS_AXE,
      ),
      logDriverActions = logDriverActions,
    )
    val result = runBlocking {
      agent.runTool(
        tool = OtherTrailblazeTool(
          toolName = "assertVisibleBySelector",
          raw = buildJsonObject {
            putJsonObject("nodeSelector") {
              putJsonObject("iosMaestro") { put("textRegex", "Welcome") }
            }
          },
        ),
        context = buildContext(agent),
      )
    }
    assertThat(result).isInstanceOf(TrailblazeToolResult.Success::class)
  }

  @Test
  fun `the driver actions of one tool call run inside one shared-read span`() {
    val deviceManager = FakeIosDeviceManager()
    runAssertVisible(deviceManager, logDriverActions = true)

    assertThat(deviceManager.executedActions).hasSize(1)
    assertThat(deviceManager.actionsInsideSpan).hasSize(1)
  }

  @Test
  fun `with driver-action logging off, no screen is captured for a log`() {
    val logged = FakeIosDeviceManager()
    runAssertVisible(logged, logDriverActions = true)
    assertThat(logged.screenStateReads).isEqualTo(1)

    val unlogged = FakeIosDeviceManager()
    runAssertVisible(unlogged, logDriverActions = false)
    assertThat(unlogged.screenStateReads).isEqualTo(0)
    assertThat(unlogged.executedActions).hasSize(1)
  }

  private fun buildContext(
    agent: IosDriverTrailblazeAgent,
    screenStateProvider: (() -> ScreenState)? = null,
  ): TrailblazeToolExecutionContext =
    TrailblazeToolExecutionContext(
      screenState = null,
      traceId = null,
      trailblazeDeviceInfo = testDeviceInfo,
      sessionProvider = { TrailblazeSession(sessionId = SessionId("test"), startTime = Clock.System.now()) },
      screenStateProvider = screenStateProvider,
      trailblazeLogger = TrailblazeLogger.createNoOp(),
      memory = AgentMemory(),
      maestroTrailblazeAgent = agent,
    )

  @Test
  fun `recorded native scrolling maps content directions to opposite gestures`() {
    assertScrollDispatch(IosDriverAction.ScrollUp) {
      put("direction", "DOWN")
      put("nativeScroll", true)
    }
    assertScrollDispatch(IosDriverAction.ScrollDown) {
      put("direction", "UP")
      put("nativeScroll", true)
    }
  }

  @Test
  fun `recordings without nativeScroll still use a coordinate swipe`() {
    assertScrollDispatch(IosDriverAction.SwipeDirection(IosDriverAction.Direction.UP, 400L)) {}
  }

  @Test
  fun `native gesture logs report the direction through content`() {
    val logged = mutableListOf<AgentDriverAction>()
    val deviceManager = FakeIosDeviceManager(scrollScreen("Details"))
    val logger = TrailblazeLogger(
      logEmitter = { if (it is TrailblazeLog.AgentDriverLog) logged.add(it.action) },
      screenStateLogger = { error("No screenshot to log") },
    )
    IosDriverTrailRunner.runActions(
      actions = listOf(IosDriverAction.ScrollUp, IosDriverAction.ScrollDown),
      traceId = null,
      deviceManager = deviceManager,
      trailblazeLogger = logger,
      sessionProvider = { TrailblazeSession(SessionId("native-scroll-log-test"), Clock.System.now()) },
    )
    IosDriverTrailRunner.flushLogs()
    assertThat(logged).containsExactly(AgentDriverAction.Scroll(forward = true), AgentDriverAction.Scroll(forward = false))
  }

  private fun assertScrollDispatch(
    expectedAction: IosDriverAction,
    options: JsonObjectBuilder.() -> Unit,
  ) {
    val deviceManager = FakeIosDeviceManager()
    val agent = buildAgent(
      deviceManager = deviceManager,
      toolRepo = TrailblazeToolRepo.withDynamicToolSets(
        customToolClasses = TrailblazeToolSet.NonLlmTrailblazeTools,
        driverType = TrailblazeDriverType.IOS_AXE,
      ),
      logDriverActions = false,
    )
    val result = runBlocking {
      agent.runTool(
        tool = OtherTrailblazeTool(
          toolName = "scrollUntilTextIsVisible",
          raw = buildJsonObject {
            put("textRegex", "^Details$")
            options()
          },
        ),
        context = buildContext(agent) {
          val label = if (deviceManager.executedActions.isEmpty()) "Details and help" else "Details"
          scrollScreen(label)
        },
      )
    }
    assertThat(result).isInstanceOf(TrailblazeToolResult.Success::class)
    assertThat(deviceManager.executedActions).contains(expectedAction)
  }

  private fun scrollScreen(label: String): ScreenState = object : ScreenState {
    override val screenshotBytes: ByteArray? = null
    override val deviceWidth = 402
    override val deviceHeight = 874
    override val trailblazeDevicePlatform = TrailblazeDevicePlatform.IOS
    override val deviceClassifiers = emptyList<TrailblazeDeviceClassifier>()
    override val viewHierarchy = ViewHierarchyTreeNode(text = label, x1 = 20, y1 = 300, x2 = 382, y2 = 344)
  }

  @Test
  fun `resolves an OtherTrailblazeTool placeholder through the session repo before dispatch`() {
    val deviceManager = FakeIosDeviceManager()
    val agent = buildAgent(
      deviceManager = deviceManager,
      toolRepo = TrailblazeToolRepo(
        TrailblazeToolSet.DynamicTrailblazeToolSet(
          name = "Test Tools",
          toolClasses = setOf(RecordingEchoTool::class),
        ),
      ),
    )

    val result = runBlocking {
      agent.runTool(
        tool = OtherTrailblazeTool(
          toolName = "recordingEcho",
          raw = buildJsonObject { put("value", "hello") },
        ),
        context = buildContext(agent),
      )
    }

    assertThat(result).isInstanceOf(TrailblazeToolResult.Success::class)
    assertThat(RecordingEchoTool.executedValues).contains("hello")
  }

  @Test
  fun `resolved verify assertion executes through the AXe driver pipeline`() {
    // The exact smoke-failure shape: a built-in verification tool (MapsToMaestroCommands)
    // arriving as a placeholder must resolve via the driver's built-in surface — the repo
    // the MCP bridge now wires — and land on the device manager as an AXe action.
    val deviceManager = FakeIosDeviceManager()
    val agent = buildAgent(
      deviceManager = deviceManager,
      toolRepo = TrailblazeToolRepo.withDynamicToolSets(
        customToolClasses = TrailblazeToolSet.NonLlmTrailblazeTools,
        driverType = TrailblazeDriverType.IOS_AXE,
      ),
    )

    val result = runBlocking {
      agent.runTool(
        tool = OtherTrailblazeTool(
          toolName = "assertVisibleBySelector",
          raw = buildJsonObject {
            putJsonObject("nodeSelector") {
              putJsonObject("iosMaestro") { put("textRegex", "Welcome") }
            }
          },
        ),
        context = buildContext(agent),
      )
    }

    assertThat(result).isInstanceOf(TrailblazeToolResult.Success::class)
    assertThat(deviceManager.executedActions).hasSize(1)
    assertThat(deviceManager.executedActions.single()).isInstanceOf(IosDriverAction.AssertVisible::class)
  }

  @Test
  fun `unresolvable OtherTrailblazeTool fails with an unknown-tool error naming the tool`() {
    val deviceManager = FakeIosDeviceManager()
    val agent = buildAgent(
      deviceManager = deviceManager,
      toolRepo = TrailblazeToolRepo(
        TrailblazeToolSet.DynamicTrailblazeToolSet(
          name = "Test Tools",
          toolClasses = setOf(RecordingEchoTool::class),
        ),
      ),
    )

    val exception = assertFailsWith<TrailblazeException> {
      runBlocking {
        agent.runTool(
          tool = OtherTrailblazeTool(toolName = "noSuchTool", raw = buildJsonObject {}),
          context = buildContext(agent),
        )
      }
    }

    assertThat(exception.message.orEmpty()).contains("Unknown tool 'noSuchTool'")
    // The pre-fix failure mode: the placeholder shape leaking into the error instead of
    // the tool name the caller actually asked for.
    assertThat(exception.message.orEmpty()).doesNotContain("not a known TrailblazeTool shape")
  }

  @Test
  fun `without a repo an OtherTrailblazeTool still fails with the unknown-tool error`() {
    val deviceManager = FakeIosDeviceManager()
    val agent = buildAgent(deviceManager = deviceManager, toolRepo = null)

    val exception = assertFailsWith<TrailblazeException> {
      runBlocking {
        agent.runTool(
          tool = OtherTrailblazeTool(toolName = "anyTool", raw = buildJsonObject {}),
          context = buildContext(agent),
        )
      }
    }

    assertThat(exception.message.orEmpty()).contains("Unknown tool 'anyTool'")
  }

  private companion object {
    val testDeviceInfo = TrailblazeDeviceInfo(
      trailblazeDeviceId = TrailblazeDeviceId(
        instanceId = "test-ios-sim",
        trailblazeDevicePlatform = TrailblazeDevicePlatform.IOS,
      ),
      trailblazeDriverType = TrailblazeDriverType.IOS_AXE,
      widthPixels = 390,
      heightPixels = 844,
    )
  }
}

/**
 * Top-level (not nested in the test class) so its `@Serializable` decode through the repo works —
 * same pattern as `FailingEchoTool` in `ToolDispatchMemoryBoundaryTest`.
 */
@Serializable
@TrailblazeToolClass("recordingEcho")
private data class RecordingEchoTool(val value: String) : ExecutableTrailblazeTool {
  override suspend fun execute(
    toolExecutionContext: TrailblazeToolExecutionContext,
  ): TrailblazeToolResult {
    executedValues.add(value)
    return TrailblazeToolResult.Success()
  }

  companion object {
    val executedValues = mutableListOf<String>()
  }
}
