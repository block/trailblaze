package xyz.block.trailblaze.mcp

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.runBlocking
import xyz.block.trailblaze.devices.TrailblazeDeviceId
import xyz.block.trailblaze.devices.TrailblazeDevicePlatform
import xyz.block.trailblaze.host.driver.HostDriverDescriptorRegistry
import xyz.block.trailblaze.host.networkcapture.AndroidNetworkCaptureActivator
import xyz.block.trailblaze.host.networkcapture.AndroidNetworkCaptureRegistry
import xyz.block.trailblaze.host.yaml.DesktopYamlRunner
import xyz.block.trailblaze.llm.RunYamlRequest
import xyz.block.trailblaze.llm.TrailblazeLlmModel
import xyz.block.trailblaze.llm.TrailblazeLlmProvider
import xyz.block.trailblaze.llm.TrailblazeReferrer
import xyz.block.trailblaze.logs.model.SessionId
import xyz.block.trailblaze.mcp.newtools.SessionToolSet
import xyz.block.trailblaze.model.TrailblazeConfig
import xyz.block.trailblaze.model.TrailblazeHostAppTarget
import xyz.block.trailblaze.report.utils.LogsRepo
import xyz.block.trailblaze.ui.TrailblazeAnalytics
import xyz.block.trailblaze.ui.TrailblazeDeviceManager
import xyz.block.trailblaze.ui.TrailblazeSettingsRepo
import xyz.block.trailblaze.ui.models.TrailblazeServerState.SavedTrailblazeAppConfig

/**
 * `trailblaze session start --no-logs` keeps network traffic out of the session on both Android
 * capture starts: each tool sent to the device, and work the session runs through `runYaml`.
 */
class SessionNoLogsNetworkCaptureTest {

  private val tempDir: File = Files.createTempDirectory("session-no-logs-network").toFile()

  private val started = mutableListOf<String>()
  private val stopped = mutableListOf<String>()

  init {
    AndroidNetworkCaptureRegistry.activator = object : AndroidNetworkCaptureActivator {
      override fun start(
        sessionId: String,
        sessionDir: File,
        deviceId: TrailblazeDeviceId,
        targetAppIds: List<String>?,
        deviceLabel: String?,
        requireTraffic: Boolean,
        targetId: String?,
      ) {
        started += sessionId
      }

      override fun stop(sessionId: String) {
        stopped += sessionId
      }

      // Its own opt-in must not override the session's --no-logs either.
      override fun isSessionCaptureOptedIn(sessionId: String): Boolean = true
    }
  }

  @AfterTest
  fun tearDown() {
    AndroidNetworkCaptureRegistry.activator = null
    McpDeviceContext.currentDeviceId.remove()
    tempDir.deleteRecursively()
  }

  private val logsRepo = LogsRepo(logsDir = File(tempDir, "logs").also { it.mkdirs() }, watchFileSystem = false)

  private val model = TrailblazeLlmModel(
    trailblazeLlmProvider = TrailblazeLlmProvider(id = "test", display = "Test"),
    modelId = "test-model",
    inputCostPerOneMillionTokens = 0.0,
    outputCostPerOneMillionTokens = 0.0,
    contextLength = 1000,
    maxOutputTokens = 1000,
    capabilityIds = emptyList(),
  )

  private val deviceManager = TrailblazeDeviceManager(
    logsRepo = logsRepo,
    settingsRepo = TrailblazeSettingsRepo(
      settingsFile = File(tempDir, "settings.json"),
      initialConfig = SavedTrailblazeAppConfig(
        selectedTrailblazeDriverTypes = emptyMap(),
        captureLogcat = false,
        captureIosLogs = false,
        captureMemory = false,
        captureNetworkTraffic = true,
      ),
      defaultHostAppTarget = TrailblazeHostAppTarget.DefaultTrailblazeHostAppTarget,
      allTargetApps = { emptySet() },
      supportedDriverTypes = emptySet(),
    ),
    defaultHostAppTarget = TrailblazeHostAppTarget.DefaultTrailblazeHostAppTarget,
    currentTrailblazeLlmModelProvider = { model },
    initialAppTargets = emptySet(),
    runYamlLambda = { error("YAML runner not available in tests") },
    installedAppIdsProviderBlocking = { emptySet() },
    appVersionInfoProviderBlocking = { _, _ -> null },
    onDeviceInstrumentationArgsProvider = { emptyMap() },
    trailblazeAnalytics = TrailblazeAnalytics.NoOp,
    hostDriverDescriptors = HostDriverDescriptorRegistry.EMPTY,
  )

  private val bridge = TrailblazeMcpBridgeImpl(
    trailblazeDeviceManager = deviceManager,
    logsRepo = logsRepo,
    dynamicLlmClientProvider = { error("No LLM in tests") },
  )

  private val runner = DesktopYamlRunner(
    trailblazeDeviceManager = deviceManager,
    trailblazeAnalytics = TrailblazeAnalytics.NoOp,
    trailblazeHostAppTargetProvider = { TrailblazeHostAppTarget.DefaultTrailblazeHostAppTarget },
    dynamicLlmClientProvider = { error("No LLM in tests") },
    logsDirProvider = { File(tempDir, "logs") },
  )

  private val device = TrailblazeDeviceId("emulator-5554", TrailblazeDevicePlatform.ANDROID)

  /** `trailblaze session start [--no-logs]`, as the CLI sends it to the daemon's session tool. */
  private fun startSession(noLogs: Boolean): SessionId = runBlocking {
    bridge.selectDeviceForSession(device)
    SessionToolSet(sessionContext = null, mcpBridge = bridge, logsRepo = logsRepo)
      .session(action = SessionToolSet.SessionAction.START, noLogs = noLogs)
    checkNotNull(deviceManager.getCurrentSessionIdForDevice(device)) { "session start created no session" }
  }

  private fun dispatchTool(sessionId: SessionId) = bridge.startAndroidNetworkCaptureIfRequested(
    trailblazeDeviceId = device,
    sessionId = sessionId,
    resolvedTargetAppId = null,
    captureNetworkTraffic = true,
  )

  private fun runYamlInSession(sessionId: SessionId): String? = runner.maybeStartAndroidNetworkCapture(
    runYamlRequest = RunYamlRequest(
      testName = "in-session",
      yaml = "- pressBack",
      trailFilePath = null,
      targetAppName = null,
      useRecordedSteps = true,
      trailblazeDeviceId = device,
      trailblazeLlmModel = model,
      config = TrailblazeConfig(overrideSessionId = sessionId, captureNetworkTraffic = true),
      referrer = TrailblazeReferrer.MCP,
    ),
    deviceId = device,
    sessionIdOverride = sessionId,
    targetTestApp = null,
    unresolvedDeclaredTarget = null,
    onProgressMessage = {},
  )

  @Test
  fun `a session started with no-logs starts no network capture for a tool`() {
    val session = startSession(noLogs = true)

    dispatchTool(session)

    assertEquals(emptyList(), started)
  }

  @Test
  fun `a session started with no-logs starts no network capture for work run through runYaml`() {
    val session = startSession(noLogs = true)

    assertNull(runYamlInSession(session))
    assertEquals(emptyList(), started)
  }

  @Test
  fun `a session started without no-logs captures on both paths`() {
    val session = startSession(noLogs = false)

    dispatchTool(session)
    runYamlInSession(session)

    assertEquals(listOf(session.value, session.value), started)
  }

  @Test
  fun `no-logs on a session already capturing stops that capture`() {
    val session = startSession(noLogs = false)
    dispatchTool(session)

    assertEquals(session, startSession(noLogs = true), "session start joins the device's open session")

    assertEquals(listOf(session.value), stopped)
    dispatchTool(session)
    assertEquals(listOf(session.value), started, "no capture starts again after --no-logs")
  }
}
