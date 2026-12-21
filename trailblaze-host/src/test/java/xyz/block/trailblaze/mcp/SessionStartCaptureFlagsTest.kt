package xyz.block.trailblaze.mcp

import java.io.File
import java.nio.file.Files
import kotlin.reflect.KClass
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlinx.coroutines.runBlocking
import xyz.block.trailblaze.capture.CaptureOptions
import xyz.block.trailblaze.capture.CaptureSession
import xyz.block.trailblaze.devices.TrailblazeDeviceId
import xyz.block.trailblaze.devices.TrailblazeDevicePlatform
import xyz.block.trailblaze.devices.TrailblazeDriverType
import xyz.block.trailblaze.host.capture.SessionCaptureCoordinator
import xyz.block.trailblaze.host.driver.HostDriverDescriptorRegistry
import xyz.block.trailblaze.llm.TrailblazeLlmModel
import xyz.block.trailblaze.llm.TrailblazeLlmProvider
import xyz.block.trailblaze.logs.model.SessionId
import xyz.block.trailblaze.logs.model.SessionStatus
import xyz.block.trailblaze.mcp.newtools.SessionToolSet
import xyz.block.trailblaze.model.TrailblazeHostAppTarget
import xyz.block.trailblaze.report.utils.LogsRepo
import xyz.block.trailblaze.toolcalls.TrailblazeTool
import xyz.block.trailblaze.ui.TrailblazeAnalytics
import xyz.block.trailblaze.ui.TrailblazeDeviceManager
import xyz.block.trailblaze.ui.TrailblazeSettingsRepo
import xyz.block.trailblaze.ui.models.TrailblazeServerState.SavedTrailblazeAppConfig

/** `trailblaze session start --no-logs` records no device logs, and `--no-video` no video, in the session it starts. */
class SessionStartCaptureFlagsTest {

  private val tempDir: File = Files.createTempDirectory("session-start-capture-flags").toFile()

  @AfterTest
  fun tearDown() {
    McpDeviceContext.currentDeviceId.remove()
    tempDir.deleteRecursively()
  }

  private val logsRepo = LogsRepo(logsDir = File(tempDir, "logs").also { it.mkdirs() }, watchFileSystem = false)

  private val pinnedTarget = object : TrailblazeHostAppTarget(id = "pinned", displayName = "Pinned") {
    override fun getPossibleAppIdsForPlatform(platform: TrailblazeDevicePlatform): List<String> = listOf("com.example.pinned")

    override fun internalGetCustomToolsForDriver(driverType: TrailblazeDriverType): Set<KClass<out TrailblazeTool>> =
      emptySet()
  }

  private val coordinator = SessionCaptureCoordinator(
    logsRepo = logsRepo,
    captureSessionFactory = { options, _ -> CaptureSession(emptyList(), options) },
  )

  private val deviceManager = TrailblazeDeviceManager(
    logsRepo = logsRepo,
    settingsRepo = TrailblazeSettingsRepo(
      settingsFile = File(tempDir, "settings.json"),
      // Every stream on, as `trailblaze config capture-video true` leaves a daemon.
      initialConfig = SavedTrailblazeAppConfig(
        selectedTrailblazeDriverTypes = emptyMap(),
        captureVideo = true,
        captureLogcat = true,
        captureIosLogs = true,
        captureMemory = false,
      ),
      defaultHostAppTarget = TrailblazeHostAppTarget.DefaultTrailblazeHostAppTarget,
      allTargetApps = { setOf(pinnedTarget) },
      supportedDriverTypes = emptySet(),
    ),
    defaultHostAppTarget = TrailblazeHostAppTarget.DefaultTrailblazeHostAppTarget,
    currentTrailblazeLlmModelProvider = {
      TrailblazeLlmModel(
        trailblazeLlmProvider = TrailblazeLlmProvider(id = "test", display = "Test"),
        modelId = "test-model",
        inputCostPerOneMillionTokens = 0.0,
        outputCostPerOneMillionTokens = 0.0,
        contextLength = 1000,
        maxOutputTokens = 1000,
        capabilityIds = emptyList(),
      )
    },
    initialAppTargets = setOf(pinnedTarget),
    runYamlLambda = { error("YAML runner not available in tests") },
    installedAppIdsProviderBlocking = { emptySet() },
    appVersionInfoProviderBlocking = { _, _ -> null },
    onDeviceInstrumentationArgsProvider = { emptyMap() },
    trailblazeAnalytics = TrailblazeAnalytics.NoOp,
    hostDriverDescriptors = HostDriverDescriptorRegistry.EMPTY,
    sessionCaptureCoordinator = coordinator,
  )

  private val bridge = TrailblazeMcpBridgeImpl(
    trailblazeDeviceManager = deviceManager,
    logsRepo = logsRepo,
    dynamicLlmClientProvider = { error("No LLM in tests") },
  )

  private val device = TrailblazeDeviceId("emulator-5554", TrailblazeDevicePlatform.ANDROID)

  /** `trailblaze session start`, as the CLI sends it to the daemon's session tool. */
  private fun startSession(noVideo: Boolean = false, noLogs: Boolean = false): SessionId = runBlocking {
    bridge.selectDeviceForSession(device)
    SessionToolSet(sessionContext = null, mcpBridge = bridge, logsRepo = logsRepo)
      .session(action = SessionToolSet.SessionAction.START, noVideo = noVideo, noLogs = noLogs)
    checkNotNull(deviceManager.getCurrentSessionIdForDevice(device)) { "session start created no session" }
  }

  private fun captureOf(sessionId: SessionId): CaptureOptions =
    checkNotNull(coordinator.optionsFor(sessionId)) { "nothing captures $sessionId" }

  @Test
  fun `no-logs records no device logs`() {
    val capture = captureOf(startSession(noLogs = true))

    assertEquals(false, capture.captureLogcat, "Android logcat")
    assertEquals(false, capture.captureIosLogs, "iOS device logs")
    assertEquals(true, capture.captureVideo, "--no-logs leaves video alone")
  }

  @Test
  fun `no-video records no video`() {
    val capture = captureOf(startSession(noVideo = true))

    assertEquals(false, capture.captureVideo)
    assertEquals(true, capture.captureLogcat, "--no-video leaves device logs alone")
  }

  @Test
  fun `without flags the session records what the daemon is configured to`() {
    val capture = captureOf(startSession())

    assertEquals(true, capture.captureVideo)
    assertEquals(true, capture.captureLogcat)
  }

  @Test
  fun `no-logs after a target pin opened the session starts a fresh one that keeps the target`() {
    // `session start --target X` (or a TRAILBLAZE_TARGET shell pin) opens the session before START arrives.
    bridge.selectDeviceForSession(device)
    bridge.setSessionTargetForDevice(device, pinnedTarget.id)
    val pinned = checkNotNull(deviceManager.getCurrentSessionIdForDevice(device))
    assertEquals(true, captureOf(pinned).captureLogcat, "precondition: the pinned session records logs")

    val started = startSession(noLogs = true)

    assertNotEquals(pinned, started, "a session already recording logs cannot become one that records none")
    assertEquals(false, captureOf(started).captureLogcat)
    assertEquals(pinnedTarget.id, deviceManager.getTargetForSession(started))
    assertIs<SessionStatus.Ended.Succeeded>(
      logsRepo.getSessionInfoDirect(pinned)?.latestStatus,
      "the replaced pin session is ended, not left in progress",
    )
  }

  @Test
  fun `session start joins the open session when it records nothing the flags turn off`() {
    val open = startSession(noLogs = true)

    assertEquals(open, startSession(noLogs = true))
    assertEquals(open, startSession(), "no flag, nothing to turn off")
  }
}
