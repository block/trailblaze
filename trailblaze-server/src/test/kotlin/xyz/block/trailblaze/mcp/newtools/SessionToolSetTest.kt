package xyz.block.trailblaze.mcp.newtools

import kotlinx.coroutines.test.runTest
import kotlinx.datetime.Clock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test
import xyz.block.trailblaze.api.ScreenState
import xyz.block.trailblaze.api.ScreenshotScalingConfig
import xyz.block.trailblaze.devices.TrailblazeConnectedDeviceSummary
import xyz.block.trailblaze.devices.TrailblazeDeviceId
import xyz.block.trailblaze.devices.TrailblazeDeviceInfo
import xyz.block.trailblaze.devices.TrailblazeDevicePlatform
import xyz.block.trailblaze.devices.TrailblazeDriverType
import xyz.block.trailblaze.logs.client.TrailblazeLog
import xyz.block.trailblaze.logs.client.temp.OtherTrailblazeTool
import xyz.block.trailblaze.logs.model.SessionId
import xyz.block.trailblaze.logs.model.SessionStatus
import xyz.block.trailblaze.logs.model.TrailblazeClockDomain
import xyz.block.trailblaze.logs.model.TraceId
import xyz.block.trailblaze.mcp.TrailblazeMcpBridge
import xyz.block.trailblaze.mcp.TrailblazeMcpMode
import xyz.block.trailblaze.mcp.TrailblazeMcpSessionContext
import xyz.block.trailblaze.mcp.android.ondevice.rpc.GetScreenStateResponse
import xyz.block.trailblaze.mcp.models.McpSessionId
import xyz.block.trailblaze.model.TrailblazeHostAppTarget
import xyz.block.trailblaze.report.utils.LogsRepo
import xyz.block.trailblaze.toolcalls.TrailblazeTool
import xyz.block.trailblaze.toolcalls.commands.TapOnPointTrailblazeTool
import xyz.block.trailblaze.toolcalls.toLogPayload
import java.io.File
import xyz.block.trailblaze.yaml.createTrailblazeYaml
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Tests for [SessionToolSet].
 *
 * Verifies that the session tool correctly:
 * - Starts sessions and invokes capture
 * - Stops sessions and collects artifacts
 * - Returns error when no device is connected
 * - Saves sessions as trail YAML (fallback path)
 * - Lists sessions when LogsRepo is available
 * - Fails early when LogsRepo is null for browse operations
 * - Captures sessionId before clearing state on stop
 */
class SessionToolSetTest {

  private val testSessionId = McpSessionId("test-session")
  private val trailblazeSessionId = SessionId("2026_03_25_14_30_45_test_abc123")

  private fun createSessionContext() =
    TrailblazeMcpSessionContext(
      mcpServerSession = null,
      mcpSessionId = testSessionId,
      mode = TrailblazeMcpMode.MCP_CLIENT_AS_AGENT,
    )

  private val androidDevice =
    TrailblazeConnectedDeviceSummary(
      trailblazeDriverType = TrailblazeDriverType.ANDROID_ONDEVICE_INSTRUMENTATION,
      instanceId = "emulator-5554",
      description = "Pixel 6 API 34",
    )

  // ── START action ───────────────────────────────────────────────────────────

  @Test
  fun `session START returns error when no session ID (no device)`() = runTest {
    val bridge = SessionTestBridge()
    val toolSet =
      SessionToolSet(
        sessionContext = createSessionContext(),
        mcpBridge = bridge,
        sessionIdProvider = { null },
      )

    val result = toolSet.session(action = SessionToolSet.SessionAction.START)
    val json = Json.parseToJsonElement(result).jsonObject

    assertNotNull(json["error"]?.jsonPrimitive?.content)
    assertContains(json["error"]!!.jsonPrimitive.content, "No active device")
  }

  @Test
  fun `session START succeeds`() = runTest {
    val bridge = SessionTestBridge(activeSessionId = trailblazeSessionId)
    val toolSet =
      SessionToolSet(
        sessionContext = createSessionContext(),
        mcpBridge = bridge,
        sessionIdProvider = { trailblazeSessionId },
      )

    val result =
      toolSet.session(
        action = SessionToolSet.SessionAction.START,
        title = "Login test",
      )
    val json = Json.parseToJsonElement(result).jsonObject

    assertEquals("started", json["status"]?.jsonPrimitive?.content)
    assertEquals("Login test", json["title"]?.jsonPrimitive?.content)
  }

  @Test
  fun `session START starts implicit recording when no title`() = runTest {
    val bridge = SessionTestBridge(activeSessionId = trailblazeSessionId)
    val sessionContext = createSessionContext()
    val toolSet =
      SessionToolSet(
        sessionContext = sessionContext,
        mcpBridge = bridge,
        sessionIdProvider = { trailblazeSessionId },
      )

    toolSet.session(action = SessionToolSet.SessionAction.START)

    kotlin.test.assertTrue(sessionContext.isRecordingActive())
  }

  @Test
  fun `session START starts named recording when title provided`() = runTest {
    val bridge = SessionTestBridge(activeSessionId = trailblazeSessionId)
    val sessionContext = createSessionContext()
    val toolSet =
      SessionToolSet(
        sessionContext = sessionContext,
        mcpBridge = bridge,
        sessionIdProvider = { trailblazeSessionId },
      )

    toolSet.session(
      action = SessionToolSet.SessionAction.START,
      title = "My trail",
    )

    kotlin.test.assertTrue(sessionContext.isRecordingActive())
    assertEquals("My trail", sessionContext.getCurrentTrailName())
  }

  // ── STOP action ────────────────────────────────────────────────────────────

  @Test
  fun `session STOP captures sessionId before clearing state`() = runTest {
    val bridge = SessionTestBridge(activeSessionId = trailblazeSessionId)
    val sessionContext = createSessionContext()
    val toolSet =
      SessionToolSet(
        sessionContext = sessionContext,
        mcpBridge = bridge,
        sessionIdProvider = { trailblazeSessionId },
      )

    val result = toolSet.session(action = SessionToolSet.SessionAction.STOP)
    val json = Json.parseToJsonElement(result).jsonObject

    assertEquals(trailblazeSessionId.value, json["sessionId"]?.jsonPrimitive?.content)
    assertEquals("stopped", json["status"]?.jsonPrimitive?.content)
  }

  @Test
  fun `session STOP invokes capture stop callback and returns artifacts`() = runTest {
    val sessionContext = createSessionContext()
    sessionContext.stopCaptureCallback = {
      listOf(
        TrailblazeMcpSessionContext.CaptureArtifactInfo("video.mp4", "VIDEO", 1024000),
        TrailblazeMcpSessionContext.CaptureArtifactInfo("device.log", "LOGCAT", 50000),
      )
    }

    val bridge = SessionTestBridge(activeSessionId = trailblazeSessionId)
    val toolSet =
      SessionToolSet(
        sessionContext = sessionContext,
        mcpBridge = bridge,
        sessionIdProvider = { trailblazeSessionId },
      )

    val result = toolSet.session(action = SessionToolSet.SessionAction.STOP)
    val json = Json.parseToJsonElement(result).jsonObject

    assertContains(json["message"]!!.jsonPrimitive.content, "video.mp4")
    assertContains(json["message"]!!.jsonPrimitive.content, "device.log")
  }

  @Test
  fun `session STOP reports incomplete captured data as a warning on a successful stop`() = runTest {
    // What the release leaves behind when its capture fails: the session ended, with a warning.
    val logsDir = logsDirWithInteractiveSessionLasting(
      trailblazeSessionId,
      durationMs = 12_500L,
      endStatus = SessionStatus.Ended.Succeeded(
        durationMs = 12_500L,
        captureWarning = "Network capture for 'com.example' ended without evidence",
      ),
    )
    try {
      val toolSet =
        SessionToolSet(
          sessionContext = createSessionContext(),
          mcpBridge = SessionTestBridge(
            activeSessionId = trailblazeSessionId,
            endSessionFailure = IllegalStateException(
              "1 host session finalizer(s) failed for $trailblazeSessionId; artifacts may be incomplete.",
            ),
          ),
          sessionIdProvider = { trailblazeSessionId },
          logsRepo = LogsRepo(logsDir = logsDir, watchFileSystem = false),
        )

      val json = Json.parseToJsonElement(toolSet.session(action = SessionToolSet.SessionAction.STOP)).jsonObject

      assertNull(json["error"])
      assertEquals("stopped", json["status"]!!.jsonPrimitive.content)
      assertContains(
        json["message"]!!.jsonPrimitive.content,
        "Warning: captured data may be incomplete (Network capture for 'com.example' ended without evidence).",
      )
    } finally {
      logsDir.deleteRecursively()
    }
  }

  @Test
  fun `session STOP does not blame capture when the session could not be ended at all`() = runTest {
    // The session is still in progress on disk: the release never got as far as ending it.
    val logsDir = logsDirWithInteractiveSessionLasting(trailblazeSessionId, durationMs = 0L)
    File(logsDir, trailblazeSessionId.value).resolve("002_TrailblazeSessionStatusChangeLog.json").delete()
    try {
      val toolSet =
        SessionToolSet(
          sessionContext = createSessionContext(),
          mcpBridge = SessionTestBridge(
            activeSessionId = trailblazeSessionId,
            endSessionFailure = IllegalStateException("No device selected"),
          ),
          sessionIdProvider = { trailblazeSessionId },
          logsRepo = LogsRepo(logsDir = logsDir, watchFileSystem = false),
        )

      val message = Json.parseToJsonElement(toolSet.session(action = SessionToolSet.SessionAction.STOP))
        .jsonObject["message"]!!.jsonPrimitive.content

      assertContains(message, "Warning: ending the session failed (No device selected).")
      assertFalse(message.contains("captured data"), message)
    } finally {
      logsDir.deleteRecursively()
    }
  }

  @Test
  fun `session STOP with save=true but no steps reports save failed`() = runTest {
    val sessionContext = createSessionContext()
    val bridge = SessionTestBridge(activeSessionId = trailblazeSessionId)
    val toolSet =
      SessionToolSet(
        sessionContext = sessionContext,
        mcpBridge = bridge,
        sessionIdProvider = { trailblazeSessionId },
      )

    val result =
      toolSet.session(
        action = SessionToolSet.SessionAction.STOP,
        save = true,
        title = "empty trail",
      )
    val json = Json.parseToJsonElement(result).jsonObject

    // The reason, not just the verdict: without it the caller can't tell what to fix.
    assertContains(json["message"]!!.jsonPrimitive.content, "Trail save failed: No steps recorded yet.")
  }

  @Test
  fun `session STOP clears recording and device state`() = runTest {
    val sessionContext = createSessionContext()
    sessionContext.startTrailRecording("test")
    sessionContext.setAssociatedDevice(androidDevice.trailblazeDeviceId)
    sessionContext.sessionTitle = "My session"

    val bridge = SessionTestBridge(activeSessionId = trailblazeSessionId)
    val toolSet =
      SessionToolSet(
        sessionContext = sessionContext,
        mcpBridge = bridge,
        sessionIdProvider = { trailblazeSessionId },
      )

    toolSet.session(action = SessionToolSet.SessionAction.STOP)

    kotlin.test.assertFalse(sessionContext.isRecordingActive())
    assertNull(sessionContext.associatedDeviceId)
    assertNull(sessionContext.sessionTitle)
    assertNull(sessionContext.stopCaptureCallback)
  }

  // ── SAVE action ────────────────────────────────────────────────────────────

  @Test
  fun `session SAVE returns error when no title and no session title`() = runTest {
    val bridge = SessionTestBridge(activeSessionId = trailblazeSessionId)
    val toolSet =
      SessionToolSet(
        sessionContext = createSessionContext(),
        mcpBridge = bridge,
        sessionIdProvider = { trailblazeSessionId },
      )

    val result = toolSet.session(action = SessionToolSet.SessionAction.SAVE)
    val json = Json.parseToJsonElement(result).jsonObject

    // Asserts the user-actionable CLI hint, not the MCP tool-name shape.
    // The previous "No title" substring also matched the old (worse) wording
    // — pinning the new phrasing here so a regression away from CLI-shaped
    // guidance trips this test loudly instead of silently passing.
    val err = json["error"]!!.jsonPrimitive.content
    assertContains(err, "Trail title is required")
    assertContains(err, "trailblaze session save")
  }

  @Test
  fun `session SAVE for an iOS session writes ios-trail-yaml even when live context is Android`() = runTest {
    // Regression guard for the OOBE-sweep bug: when `session save --id <ios-id>`
    // fired after an Android command had touched the daemon, the filename
    // platform came from the live `sessionContext.associatedDeviceId` (Android,
    // last-touched) instead of the saved session's own SessionStarted log.
    // Result: an iOS session's YAML — which correctly contained `platform: ios`
    // inside — was written to a path ending `/android.trail.yaml`, contradicting
    // the file content. Now the filename is keyed off the session's own log.

    val logsDir = java.nio.file.Files.createTempDirectory("session-save-platform-").toFile()
    val trailsDir = java.nio.file.Files.createTempDirectory("session-save-trails-").toFile()
    try {
      val logsRepo = LogsRepo(logsDir = logsDir, watchFileSystem = false)

      // Persist a SessionStarted log for an iOS session (the source of truth `saveFromLogs` should
      // consult — not the live sessionContext) and one recorded step.
      val iosSessionId = SessionId("2026_05_31_21_22_12_yaml_ios")
      seedIosSessionWithOneStep(logsRepo, iosSessionId)

      // Live context points at an ANDROID device — this is the "last-touched
      // device" state that the buggy code path keyed off. The mock bridge
      // returns Android as the available device. If the fix regresses, the
      // recording lands under the `android` classifier slot.
      val androidDeviceId = TrailblazeDeviceId(
        instanceId = "emulator-5554",
        trailblazeDevicePlatform = TrailblazeDevicePlatform.ANDROID,
      )
      val sessionContext = createSessionContext()
      sessionContext.setAssociatedDevice(androidDeviceId)

      val bridge = SessionTestBridge(activeSessionId = iosSessionId)

      val toolSet = SessionToolSet(
        sessionContext = sessionContext,
        mcpBridge = bridge,
        logsRepo = logsRepo,
        sessionIdProvider = { iosSessionId },
        trailsDirectory = trailsDir.absolutePath,
      )

      val result = toolSet.session(
        action = SessionToolSet.SessionAction.SAVE,
        id = iosSessionId.value,
        title = "iOS pause test",
      )
      val json = Json.parseToJsonElement(result).jsonObject

      val errMsg = json["error"]?.jsonPrimitive?.content
      assertNull(
        errMsg,
        "save should succeed against the seeded session, got error: $errMsg",
      )
      val file = json["file"]?.jsonPrimitive?.content
      assertNotNull(file, "save result should include a file path")
      val saved = createTrailblazeYaml().decodeUnifiedTrail(File(file).readText())
      assertEquals(
        setOf("ios"),
        saved.trail.flatMap { it.recordings.keys }.toSet(),
        "the recording must be keyed to the SESSION's platform, not the last-touched device; got: ${File(file).readText()}",
      )
      assertEquals(
        "iOS pause test",
        saved.config.title,
        "the caller-supplied save title must override into the saved config",
      )
    } finally {
      logsDir.deleteRecursively()
      trailsDir.deleteRecursively()
    }
  }

  private val cliSessionId = SessionId("2026_11_24_10_00_00_cli_kiosk")
  private var cliClock = Clock.System.now()
  private fun nextCliTimestamp() = cliClock.also { cliClock += kotlin.time.Duration.parse("1s") }
  private val cliDeviceInfo = TrailblazeDeviceInfo(
    trailblazeDeviceId = TrailblazeDeviceId(
      instanceId = "emulator-5556",
      trailblazeDevicePlatform = TrailblazeDevicePlatform.ANDROID,
    ),
    trailblazeDriverType = TrailblazeDriverType.ANDROID_ONDEVICE_ACCESSIBILITY,
    widthPixels = 1080,
    heightPixels = 1920,
    classifiers = emptyList(),
  )

  /** A CLI session: a successful tap, a failed tap, a passing step with no tools, then a tap. */
  private fun seedCliSession(logsRepo: LogsRepo) {
    logsRepo.saveLogToDisk(
      TrailblazeLog.TrailblazeSessionStatusChangeLog(
        sessionStatus = SessionStatus.Started(
          trailConfig = null,
          trailFilePath = null,
          hasRecordedSteps = false,
          testMethodName = "mcp_session",
          testClassName = "MCP",
          trailblazeDeviceInfo = cliDeviceInfo,
          trailblazeDeviceId = cliDeviceInfo.trailblazeDeviceId,
          rawYaml = null,
        ),
        session = cliSessionId,
        timestamp = nextCliTimestamp(),
      ),
    )
    seedToolStep(logsRepo, cliSessionId, "Tap the order button", toolSucceeded = true)
    seedToolStep(logsRepo, cliSessionId, "Tap the missing button", toolSucceeded = false)
    seedToolStep(logsRepo, cliSessionId, "Check the total", toolSucceeded = null)
    seedToolStep(logsRepo, cliSessionId, "Tap pay", toolSucceeded = true)
  }

  private fun cliSaveToolSet(
    logsRepo: LogsRepo,
    trailsDir: File,
    bridge: SessionTestBridge,
    currentSessionId: SessionId? = cliSessionId,
  ) = SessionToolSet(
    sessionContext = createSessionContext(),
    mcpBridge = bridge,
    logsRepo = logsRepo,
    sessionIdProvider = { currentSessionId },
    trailsDirectory = trailsDir.absolutePath,
    deviceClassifiersProvider = {
      listOf(
        xyz.block.trailblaze.devices.TrailblazeDeviceClassifier("acme"),
        xyz.block.trailblaze.devices.TrailblazeDeviceClassifier("kiosk"),
      )
    },
  )

  private fun savedFile(result: String): File {
    val json = Json.parseToJsonElement(result).jsonObject
    assertNull(json["error"]?.jsonPrimitive?.content, "save should succeed, got: $result")
    return File(json["file"]!!.jsonPrimitive.content)
  }

  @Test
  fun `session SAVE of a CLI session keeps its target, keys on the probed classifier and drops failed steps`() = runTest {
    val logsDir = java.nio.file.Files.createTempDirectory("session-save-cli-logs-").toFile()
    val trailsDir = java.nio.file.Files.createTempDirectory("session-save-cli-trails-").toFile()
    try {
      val logsRepo = LogsRepo(logsDir = logsDir, watchFileSystem = false)
      seedCliSession(logsRepo)
      val toolSet = cliSaveToolSet(
        logsRepo,
        trailsDir,
        SessionTestBridge(activeSessionId = cliSessionId, sessionTargets = mutableMapOf(cliSessionId to "example")),
      )

      val file = savedFile(toolSet.session(action = SessionToolSet.SessionAction.SAVE, title = "Order flow"))
      val saved = createTrailblazeYaml().decodeUnifiedTrail(file.readText())

      assertEquals("example", saved.config.target, file.readText())
      assertEquals(setOf("acme-kiosk"), saved.config.devices?.keys, file.readText())
      assertEquals(
        listOf("Tap the order button", "Check the total", "Tap pay"),
        saved.trail.map { it.step },
        file.readText(),
      )
      assertEquals(
        listOf(setOf("acme-kiosk"), emptySet(), setOf("acme-kiosk")),
        saved.trail.map { it.recordings.keys },
        file.readText(),
      )
    } finally {
      logsDir.deleteRecursively()
      trailsDir.deleteRecursively()
    }
  }

  @Test
  fun `session SAVE of the current session falls back to the daemon-wide target`() = runTest {
    val logsDir = java.nio.file.Files.createTempDirectory("session-save-cli-logs-").toFile()
    val trailsDir = java.nio.file.Files.createTempDirectory("session-save-cli-trails-").toFile()
    try {
      val logsRepo = LogsRepo(logsDir = logsDir, watchFileSystem = false)
      seedCliSession(logsRepo)
      val toolSet = cliSaveToolSet(
        logsRepo,
        trailsDir,
        SessionTestBridge(activeSessionId = cliSessionId, daemonWideTarget = "example"),
      )

      val file = savedFile(toolSet.session(action = SessionToolSet.SessionAction.SAVE, title = "Order flow"))

      assertEquals("example", createTrailblazeYaml().decodeUnifiedTrail(file.readText()).config.target)
    } finally {
      logsDir.deleteRecursively()
      trailsDir.deleteRecursively()
    }
  }

  @Test
  fun `session SAVE by id of a past session uses neither the live device probe nor the daemon-wide target`() = runTest {
    val logsDir = java.nio.file.Files.createTempDirectory("session-save-cli-logs-").toFile()
    val trailsDir = java.nio.file.Files.createTempDirectory("session-save-cli-trails-").toFile()
    try {
      val logsRepo = LogsRepo(logsDir = logsDir, watchFileSystem = false)
      seedCliSession(logsRepo)
      val toolSet = cliSaveToolSet(
        logsRepo,
        trailsDir,
        SessionTestBridge(activeSessionId = trailblazeSessionId, daemonWideTarget = "example"),
        currentSessionId = trailblazeSessionId,
      )

      val file = savedFile(
        toolSet.session(action = SessionToolSet.SessionAction.SAVE, id = cliSessionId.value, title = "Order flow"),
      )
      val saved = createTrailblazeYaml().decodeUnifiedTrail(file.readText())

      assertNull(saved.config.target, file.readText())
      assertEquals(setOf("android"), saved.trail.flatMap { it.recordings.keys }.toSet(), file.readText())
    } finally {
      logsDir.deleteRecursively()
      trailsDir.deleteRecursively()
    }
  }

  @Test
  fun `session SAVE into an existing trail keeps failed steps so the merge stays aligned`() = runTest {
    val logsDir = java.nio.file.Files.createTempDirectory("session-save-cli-logs-").toFile()
    val trailsDir = java.nio.file.Files.createTempDirectory("session-save-cli-trails-").toFile()
    try {
      val logsRepo = LogsRepo(logsDir = logsDir, watchFileSystem = false)
      seedCliSession(logsRepo)
      File(trailsDir, "order-flow").mkdirs()
      File(trailsDir, "order-flow/trail.yaml").writeText(
        """
        |config:
        |  title: Order flow
        |trail:
        |  - step: "Tap the order button"
        |  - step: "Tap the missing button"
        |  - step: "Check the total"
        |  - step: "Tap pay"
        |
        """.trimMargin(),
      )
      val toolSet = cliSaveToolSet(logsRepo, trailsDir, SessionTestBridge(activeSessionId = cliSessionId))

      val file = savedFile(toolSet.session(action = SessionToolSet.SessionAction.SAVE, title = "Order flow"))
      val saved = createTrailblazeYaml().decodeUnifiedTrail(file.readText())

      assertEquals(
        mapOf(
          "Tap the order button" to setOf("acme-kiosk"),
          "Tap the missing button" to emptySet(),
          "Check the total" to emptySet(),
          "Tap pay" to setOf("acme-kiosk"),
        ),
        saved.trail.associate { it.step to it.recordings.keys },
        file.readText(),
      )
    } finally {
      logsDir.deleteRecursively()
      trailsDir.deleteRecursively()
    }
  }

  /** [toolSucceeded] null records no tool call at all; the objective passes unless the tool failed. */
  private fun seedToolStep(logsRepo: LogsRepo, sessionId: SessionId, prompt: String, toolSucceeded: Boolean?) {
    val step = xyz.block.trailblaze.yaml.DirectionStep(step = prompt)
    logsRepo.saveLogToDisk(
      TrailblazeLog.ObjectiveStartLog(promptStep = step, session = sessionId, timestamp = nextCliTimestamp()),
    )
    if (toolSucceeded != null) {
      logsRepo.saveLogToDisk(
        TrailblazeLog.TrailblazeToolLog(
          trailblazeTool = TapOnPointTrailblazeTool(x = 10, y = 20).toLogPayload(),
          toolName = "tapOnPoint",
          successful = toolSucceeded,
          traceId = null,
          durationMs = 1L,
          session = sessionId,
          timestamp = nextCliTimestamp(),
          isRecordable = true,
        ),
      )
    }
    val statusData = xyz.block.trailblaze.agent.model.AgentTaskStatusData(
      taskId = xyz.block.trailblaze.logs.model.TaskId.generate(),
      prompt = prompt,
      callCount = 1,
      taskStartTime = Clock.System.now(),
      totalDurationMs = 50,
    )
    logsRepo.saveLogToDisk(
      TrailblazeLog.ObjectiveCompleteLog(
        promptStep = step,
        objectiveResult = if (toolSucceeded == false) {
          xyz.block.trailblaze.agent.model.AgentTaskStatus.Failure.ObjectiveFailed(
            statusData = statusData,
            llmExplanation = prompt,
          )
        } else {
          xyz.block.trailblaze.agent.model.AgentTaskStatus.Success.ObjectiveComplete(
            statusData = statusData,
            llmExplanation = prompt,
          )
        },
        session = sessionId,
        timestamp = nextCliTimestamp(),
      ),
    )
  }

  @Test
  fun `session STOP with save says where the trail was written`() = runTest {
    val logsDir = java.nio.file.Files.createTempDirectory("session-stop-save-logs-").toFile()
    val trailsRoot = java.nio.file.Files.createTempDirectory("session-stop-save-trails-").toFile()
    try {
      val logsRepo = LogsRepo(logsDir = logsDir, watchFileSystem = false)
      val iosSessionId = SessionId("2026_09_24_22_00_00_stop_save_ios")
      seedIosSessionWithOneStep(logsRepo, iosSessionId)
      val toolSet = SessionToolSet(
        sessionContext = createSessionContext(),
        mcpBridge = SessionTestBridge(activeSessionId = iosSessionId),
        logsRepo = logsRepo,
        sessionIdProvider = { iosSessionId },
        // A trails directory spelled with `.` (the default is `./trails`) must still print clean.
        trailsDirectory = "${trailsRoot.absolutePath}/./trails",
      )

      val result = toolSet.session(
        action = SessionToolSet.SessionAction.STOP,
        save = true,
        title = "iOS pause test",
      )
      val message = Json.parseToJsonElement(result).jsonObject["message"]!!.jsonPrimitive.content

      val savedPath = Regex("Trail saved: (\\S+)").find(message)?.groupValues?.get(1)
      assertNotNull(savedPath, "the stop message must name the saved trail file, got: $message")
      assertTrue(File(savedPath).isFile, "the named file must be the trail on disk: $savedPath")
      assertEquals(
        File(trailsRoot, "trails/ios-pause-test").absolutePath,
        File(savedPath).parent,
        "the path must be normalized, with no `/./`",
      )
    } finally {
      logsDir.deleteRecursively()
      trailsRoot.deleteRecursively()
    }
  }

  @Test
  fun `session RECORDING for a session with no device classifiers keys it on the platform like SAVE`() = runTest {
    val logsDir = java.nio.file.Files.createTempDirectory("session-recording-logs-").toFile()
    try {
      val logsRepo = LogsRepo(logsDir = logsDir, watchFileSystem = false)
      val iosSessionId = SessionId("2026_09_24_22_00_00_recording_ios")
      seedIosSessionWithOneStep(logsRepo, iosSessionId)
      val toolSet = SessionToolSet(
        sessionContext = createSessionContext(),
        mcpBridge = SessionTestBridge(activeSessionId = null),
        logsRepo = logsRepo,
        sessionIdProvider = { null },
      )

      val result = toolSet.session(action = SessionToolSet.SessionAction.RECORDING, id = iosSessionId.value)
      val json = Json.parseToJsonElement(result).jsonObject

      assertNull(json["error"]?.jsonPrimitive?.content, "recording should render, got: $result")
      val yaml = json["yaml"]!!.jsonPrimitive.content
      assertEquals(
        setOf("ios"),
        createTrailblazeYaml().decodeUnifiedTrail(yaml).trail.flatMap { it.recordings.keys }.toSet(),
        yaml,
      )
    } finally {
      logsDir.deleteRecursively()
    }
  }

  /**
   * An iOS session whose device logged no classifiers (as the IOS_HOST driver does), with one
   * recorded step: a `Started` log plus an objective around one recordable tool.
   */
  private fun seedIosSessionWithOneStep(logsRepo: LogsRepo, iosSessionId: SessionId) {
    val iosDeviceInfo = TrailblazeDeviceInfo(
      trailblazeDeviceId = TrailblazeDeviceId(
        instanceId = "E5BDD6FB-1C7C-46B7-A479-E8A772C3922D",
        trailblazeDevicePlatform = TrailblazeDevicePlatform.IOS,
      ),
      trailblazeDriverType = TrailblazeDriverType.IOS_HOST,
      widthPixels = 1170,
      heightPixels = 2532,
      classifiers = emptyList(),
    )
    val sessionStartedLog = TrailblazeLog.TrailblazeSessionStatusChangeLog(
      sessionStatus =
        SessionStatus.Started(
          trailConfig = null,
          trailFilePath = null,
          hasRecordedSteps = false,
          testMethodName = "Pause the splash video",
          testClassName = "MCP",
          trailblazeDeviceInfo = iosDeviceInfo,
          trailblazeDeviceId = iosDeviceInfo.trailblazeDeviceId,
          rawYaml = null,
        ),
      session = iosSessionId,
      timestamp = Clock.System.now(),
    )
    logsRepo.saveLogToDisk(sessionStartedLog)

    // Need at least one recordable step in the session log for
    // `saveFromLogs` to clear its "no recordable steps" guard: an ObjectiveStart /
    // ObjectiveComplete pair around one recordable tool, which becomes the step's recording.
    val pauseStep = xyz.block.trailblaze.yaml.DirectionStep(step = "Tap the pause button")
    logsRepo.saveLogToDisk(
      TrailblazeLog.ObjectiveStartLog(
        promptStep = pauseStep,
        session = iosSessionId,
        timestamp = Clock.System.now(),
      ),
    )
    logsRepo.saveLogToDisk(
      TrailblazeLog.TrailblazeToolLog(
        trailblazeTool = TapOnPointTrailblazeTool(x = 10, y = 20).toLogPayload(),
        toolName = "tapOnPoint",
        successful = true,
        traceId = null,
        durationMs = 1L,
        session = iosSessionId,
        timestamp = Clock.System.now(),
        isRecordable = true,
      ),
    )
    logsRepo.saveLogToDisk(
      TrailblazeLog.ObjectiveCompleteLog(
        promptStep = pauseStep,
        objectiveResult =
          xyz.block.trailblaze.agent.model.AgentTaskStatus.Success.ObjectiveComplete(
            llmExplanation = "Tapped pause",
            statusData =
              xyz.block.trailblaze.agent.model.AgentTaskStatusData(
                taskId = xyz.block.trailblaze.logs.model.TaskId.generate(),
                prompt = pauseStep.prompt,
                callCount = 1,
                taskStartTime = Clock.System.now(),
                totalDurationMs = 50,
              ),
          ),
        session = iosSessionId,
        timestamp = Clock.System.now(),
      ),
    )
  }

  @Test
  fun `session SAVE returns error when no steps recorded`() = runTest {
    val bridge = SessionTestBridge(activeSessionId = trailblazeSessionId)
    val toolSet =
      SessionToolSet(
        sessionContext = createSessionContext(),
        mcpBridge = bridge,
        sessionIdProvider = { trailblazeSessionId },
      )

    val result =
      toolSet.session(
        action = SessionToolSet.SessionAction.SAVE,
        title = "empty trail",
      )
    val json = Json.parseToJsonElement(result).jsonObject

    assertNotNull(json["error"]?.jsonPrimitive?.content)
  }

  // ── INFO / LIST / ARTIFACTS — logsRepo null ────────────────────────────────

  @Test
  fun `session INFO by id returns error when logsRepo is null`() = runTest {
    val bridge = SessionTestBridge()
    val toolSet =
      SessionToolSet(
        sessionContext = createSessionContext(),
        mcpBridge = bridge,
        logsRepo = null,
      )

    val result =
      toolSet.session(
        action = SessionToolSet.SessionAction.INFO,
        id = "some-session-id",
      )
    val json = Json.parseToJsonElement(result).jsonObject

    assertContains(json["error"]!!.jsonPrimitive.content, "not available")
  }

  @Test
  fun `session ARTIFACTS returns error when logsRepo is null`() = runTest {
    val bridge = SessionTestBridge()
    val toolSet =
      SessionToolSet(
        sessionContext = createSessionContext(),
        mcpBridge = bridge,
        logsRepo = null,
      )

    val result = toolSet.session(action = SessionToolSet.SessionAction.ARTIFACTS)
    val json = Json.parseToJsonElement(result).jsonObject

    assertContains(json["error"]!!.jsonPrimitive.content, "not available")
  }

  @Test
  fun `session LIST returns error when logsRepo is null`() = runTest {
    val bridge = SessionTestBridge()
    val toolSet =
      SessionToolSet(
        sessionContext = createSessionContext(),
        mcpBridge = bridge,
        logsRepo = null,
      )

    val result = toolSet.session(action = SessionToolSet.SessionAction.LIST)
    val json = Json.parseToJsonElement(result).jsonObject

    assertContains(json["error"]!!.jsonPrimitive.content, "not available")
  }

  // ── INFO / LIST — duration ─────────────────────────────────────────────────

  /**
   * An interactive session is ended by releasing its device, which writes an end status with no
   * duration of its own (0). Rendering that raw value made every interactive session read "0.0s".
   * Writes the logs straight to disk before the repo is built, so its first read primes the list.
   */
  private fun logsDirWithInteractiveSessionLasting(
    sessionId: SessionId,
    durationMs: Long,
    endStatus: SessionStatus.Ended = SessionStatus.Ended.Succeeded(durationMs = 0L),
  ): File {
    val logsDir = java.nio.file.Files.createTempDirectory("session-duration-").toFile()
    val startedAt = kotlinx.datetime.Instant.parse("2026-09-24T10:00:00Z")
    val deviceInfo = TrailblazeDeviceInfo(
      trailblazeDeviceId = TrailblazeDeviceId(
        instanceId = "emulator-5554",
        trailblazeDevicePlatform = TrailblazeDevicePlatform.ANDROID,
      ),
      trailblazeDriverType = TrailblazeDriverType.ANDROID_ONDEVICE_INSTRUMENTATION,
      widthPixels = 1080,
      heightPixels = 2400,
      classifiers = emptyList(),
    )
    val logs = listOf(
      TrailblazeLog.TrailblazeSessionStatusChangeLog(
        sessionStatus = SessionStatus.Started(
          trailConfig = null,
          trailFilePath = null,
          hasRecordedSteps = false,
          testMethodName = "Tap the login button",
          testClassName = "MCP",
          trailblazeDeviceInfo = deviceInfo,
          trailblazeDeviceId = deviceInfo.trailblazeDeviceId,
        ),
        session = sessionId,
        timestamp = startedAt,
      ),
      TrailblazeLog.TrailblazeSessionStatusChangeLog(
        sessionStatus = endStatus,
        session = sessionId,
        timestamp = kotlinx.datetime.Instant.fromEpochMilliseconds(
          startedAt.toEpochMilliseconds() + durationMs,
        ),
      ),
    )
    val sessionDir = File(logsDir, sessionId.value).apply { mkdirs() }
    logs.forEachIndexed { index, log ->
      sessionDir.resolve("00${index + 1}_TrailblazeSessionStatusChangeLog.json")
        .writeText(xyz.block.trailblaze.logs.client.TrailblazeJsonInstance.encodeToString<TrailblazeLog>(log))
    }
    return logsDir
  }

  @Test
  fun `session LIST shows how long an interactive session ran, not the zero its end status carries`() = runTest {
    val logsDir = logsDirWithInteractiveSessionLasting(trailblazeSessionId, durationMs = 12_500L)
    try {
      val toolSet = SessionToolSet(
        sessionContext = createSessionContext(),
        mcpBridge = SessionTestBridge(),
        logsRepo = LogsRepo(logsDir = logsDir, watchFileSystem = false),
      )

      val result = toolSet.session(action = SessionToolSet.SessionAction.LIST)
      val session = Json.parseToJsonElement(result).jsonObject["sessions"]!!.jsonArray.single().jsonObject

      assertEquals("Succeeded (12.5s)", session["status"]!!.jsonPrimitive.content)
    } finally {
      logsDir.deleteRecursively()
    }
  }

  @Test
  fun `session LIST flags a session whose captured data is incomplete without calling it failed`() = runTest {
    val logsDir = logsDirWithInteractiveSessionLasting(
      trailblazeSessionId,
      durationMs = 12_500L,
      endStatus = SessionStatus.Ended.Succeeded(
        durationMs = 0L,
        captureWarning = "Network capture ended without evidence",
      ),
    )
    try {
      val toolSet = SessionToolSet(
        sessionContext = createSessionContext(),
        mcpBridge = SessionTestBridge(),
        logsRepo = LogsRepo(logsDir = logsDir, watchFileSystem = false),
      )

      val result = toolSet.session(action = SessionToolSet.SessionAction.LIST)
      val session = Json.parseToJsonElement(result).jsonObject["sessions"]!!.jsonArray.single().jsonObject

      assertEquals("Succeeded (12.5s), captured data incomplete", session["status"]!!.jsonPrimitive.content)
    } finally {
      logsDir.deleteRecursively()
    }
  }

  @Test
  fun `session INFO shows how long an interactive session ran, not the zero its end status carries`() = runTest {
    val logsDir = logsDirWithInteractiveSessionLasting(trailblazeSessionId, durationMs = 95_000L)
    try {
      val toolSet = SessionToolSet(
        sessionContext = createSessionContext(),
        mcpBridge = SessionTestBridge(),
        logsRepo = LogsRepo(logsDir = logsDir, watchFileSystem = false),
      )

      val result = toolSet.session(
        action = SessionToolSet.SessionAction.INFO,
        id = trailblazeSessionId.value,
      )

      assertEquals("Succeeded (1m 35s)", Json.parseToJsonElement(result).jsonObject["status"]!!.jsonPrimitive.content)
    } finally {
      logsDir.deleteRecursively()
    }
  }

  @Test
  fun `session INFO reads an on-device session's end even when the device clock runs ahead`() = runTest {
    // The device writes Started on its own clock, 10 minutes ahead; the host writes the cancel.
    // Raw stamps put Started after the cancel, so a reader that skips clock correction reports a
    // session the host already cancelled as still in progress.
    val skewMs = 10 * 60_000L
    val hostStartMs = kotlinx.datetime.Instant.parse("2026-09-24T10:00:00Z").toEpochMilliseconds()
    val ms = kotlinx.datetime.Instant::fromEpochMilliseconds
    val logsDir = java.nio.file.Files.createTempDirectory("session-skew-").toFile()
    try {
      val logs = listOf(
        TrailblazeLog.TrailblazeSessionStatusChangeLog(
          sessionStatus = SessionStatus.Started(
            trailConfig = null,
            trailFilePath = null,
            hasRecordedSteps = false,
            testMethodName = "Tap the login button",
            testClassName = "OnDevice",
            trailblazeDeviceInfo = TrailblazeDeviceInfo(
              trailblazeDeviceId = TrailblazeDeviceId(
                instanceId = "emulator-5554",
                trailblazeDevicePlatform = TrailblazeDevicePlatform.ANDROID,
              ),
              trailblazeDriverType = TrailblazeDriverType.ANDROID_ONDEVICE_INSTRUMENTATION,
              widthPixels = 1080,
              heightPixels = 2400,
              classifiers = emptyList(),
            ),
            trailblazeDeviceId = null,
          ),
          session = trailblazeSessionId,
          timestamp = ms(hostStartMs + skewMs),
          clock = TrailblazeClockDomain.DEVICE,
        ),
        // The tool log that anchors the device clock: device-stamped, received by the host 1 s on.
        TrailblazeLog.TrailblazeToolLog(
          trailblazeTool = OtherTrailblazeTool(toolName = "tapOn"),
          toolName = "tapOn",
          successful = true,
          traceId = null,
          durationMs = 1_000L,
          session = trailblazeSessionId,
          timestamp = ms(hostStartMs + 5_000L + skewMs),
          clock = TrailblazeClockDomain.DEVICE,
          hostReceivedAt = ms(hostStartMs + 6_000L),
        ),
        TrailblazeLog.TrailblazeSessionStatusChangeLog(
          sessionStatus = SessionStatus.Ended.Cancelled(durationMs = 30_000L, cancellationMessage = null),
          session = trailblazeSessionId,
          timestamp = ms(hostStartMs + 30_000L),
          clock = TrailblazeClockDomain.HOST,
        ),
      )
      val sessionDir = File(logsDir, trailblazeSessionId.value).apply { mkdirs() }
      logs.forEachIndexed { index, log ->
        sessionDir.resolve("00${index + 1}_${log::class.simpleName}.json")
          .writeText(xyz.block.trailblaze.logs.client.TrailblazeJsonInstance.encodeToString<TrailblazeLog>(log))
      }
      val toolSet = SessionToolSet(
        sessionContext = createSessionContext(),
        mcpBridge = SessionTestBridge(),
        logsRepo = LogsRepo(logsDir = logsDir, watchFileSystem = false),
      )

      val result = toolSet.session(action = SessionToolSet.SessionAction.INFO, id = trailblazeSessionId.value)

      assertEquals("Cancelled (30.0s)", Json.parseToJsonElement(result).jsonObject["status"]!!.jsonPrimitive.content)
    } finally {
      logsDir.deleteRecursively()
    }
  }

  @Test
  fun `session INFO reports a copied session left at Started as timed out, not in progress`() = runTest {
    // Importing, a farm download or an unzip rewrites every file, so file times say "just now" even
    // though the session's own logs stopped half an hour ago. No import marker: the farm download
    // writes none.
    val startMs = kotlinx.datetime.Clock.System.now().toEpochMilliseconds() - 30 * 60_000L
    val ms = kotlinx.datetime.Instant::fromEpochMilliseconds
    val logsDir = java.nio.file.Files.createTempDirectory("session-imported-").toFile()
    try {
      val logs = listOf(
        TrailblazeLog.TrailblazeSessionStatusChangeLog(
          sessionStatus = SessionStatus.Started(
            trailConfig = null,
            trailFilePath = null,
            hasRecordedSteps = false,
            testMethodName = "Tap the login button",
            testClassName = "Imported",
            trailblazeDeviceInfo = TrailblazeDeviceInfo(
              trailblazeDeviceId = TrailblazeDeviceId(
                instanceId = "emulator-5554",
                trailblazeDevicePlatform = TrailblazeDevicePlatform.ANDROID,
              ),
              trailblazeDriverType = TrailblazeDriverType.ANDROID_ONDEVICE_INSTRUMENTATION,
              widthPixels = 1080,
              heightPixels = 2400,
              classifiers = emptyList(),
            ),
            trailblazeDeviceId = null,
          ),
          session = trailblazeSessionId,
          timestamp = ms(startMs),
        ),
        TrailblazeLog.TrailblazeToolLog(
          trailblazeTool = OtherTrailblazeTool(toolName = "tapOn"),
          toolName = "tapOn",
          successful = true,
          traceId = null,
          durationMs = 1_000L,
          session = trailblazeSessionId,
          timestamp = ms(startMs + 60_000L),
        ),
      )
      val sessionDir = File(logsDir, trailblazeSessionId.value).apply { mkdirs() }
      logs.forEachIndexed { index, log ->
        sessionDir.resolve("00${index + 1}_${log::class.simpleName}.json")
          .writeText(xyz.block.trailblaze.logs.client.TrailblazeJsonInstance.encodeToString<TrailblazeLog>(log))
      }
      val toolSet = SessionToolSet(
        sessionContext = createSessionContext(),
        mcpBridge = SessionTestBridge(),
        logsRepo = LogsRepo(logsDir = logsDir, watchFileSystem = false),
      )

      val result = toolSet.session(action = SessionToolSet.SessionAction.INFO, id = trailblazeSessionId.value)

      val status = Json.parseToJsonElement(result).jsonObject["status"]!!.jsonPrimitive.content
      assertTrue(status.startsWith("Timeout"), "expected a timed-out session, got: $status")
    } finally {
      logsDir.deleteRecursively()
    }
  }

  @Test
  fun `session INFO never reports a negative duration for an older log whose stamp runs ahead of its files`() = runTest {
    // Logs written before status logs carried a clock field: the device stamped Started 10 minutes
    // ahead of the host, with no `clock` to say so, and the files were written 5 minutes ago. The
    // summary read dates last activity from file times, so it put the start after the last activity
    // and reported a negative timeout. INFO must answer what the full read answers instead.
    val skewMs = 10 * 60_000L
    val hostStartMs = kotlinx.datetime.Clock.System.now().toEpochMilliseconds() - 5 * 60_000L
    val ms = kotlinx.datetime.Instant::fromEpochMilliseconds
    val logsDir = java.nio.file.Files.createTempDirectory("session-legacy-skew-").toFile()
    try {
      val logs = listOf(
        TrailblazeLog.TrailblazeSessionStatusChangeLog(
          sessionStatus = SessionStatus.Started(
            trailConfig = null,
            trailFilePath = null,
            hasRecordedSteps = false,
            testMethodName = "Tap the login button",
            testClassName = "OnDevice",
            trailblazeDeviceInfo = TrailblazeDeviceInfo(
              trailblazeDeviceId = TrailblazeDeviceId(
                instanceId = "emulator-5554",
                trailblazeDevicePlatform = TrailblazeDevicePlatform.ANDROID,
              ),
              trailblazeDriverType = TrailblazeDriverType.ANDROID_ONDEVICE_INSTRUMENTATION,
              widthPixels = 1080,
              heightPixels = 2400,
              classifiers = emptyList(),
            ),
            trailblazeDeviceId = null,
          ),
          session = trailblazeSessionId,
          timestamp = ms(hostStartMs + skewMs),
        ),
        TrailblazeLog.TrailblazeToolLog(
          trailblazeTool = OtherTrailblazeTool(toolName = "tapOn"),
          toolName = "tapOn",
          successful = true,
          traceId = null,
          durationMs = 1_000L,
          session = trailblazeSessionId,
          timestamp = ms(hostStartMs + 5_000L + skewMs),
          hostReceivedAt = ms(hostStartMs + 6_000L),
        ),
      )
      val sessionDir = File(logsDir, trailblazeSessionId.value).apply { mkdirs() }
      logs.forEachIndexed { index, log ->
        sessionDir.resolve("00${index + 1}_${log::class.simpleName}.json").apply {
          writeText(xyz.block.trailblaze.logs.client.TrailblazeJsonInstance.encodeToString<TrailblazeLog>(log))
          setLastModified(hostStartMs + index * 6_000L)
        }
      }
      val toolSet = SessionToolSet(
        sessionContext = createSessionContext(),
        mcpBridge = SessionTestBridge(),
        logsRepo = LogsRepo(logsDir = logsDir, watchFileSystem = false),
      )

      val result = toolSet.session(action = SessionToolSet.SessionAction.INFO, id = trailblazeSessionId.value)

      val status = Json.parseToJsonElement(result).jsonObject["status"]!!.jsonPrimitive.content
      assertFalse(status.contains("(-"), "expected no negative duration, got: $status")
    } finally {
      logsDir.deleteRecursively()
    }
  }

  @Test
  fun `session INFO reads a session whose log files are named the on-device way`() = runTest {
    // On-device logs are named by session, time and sequence, with no class name in the file name.
    val startMs = kotlinx.datetime.Clock.System.now().toEpochMilliseconds() - 60_000L
    val ms = kotlinx.datetime.Instant::fromEpochMilliseconds
    val logsDir = java.nio.file.Files.createTempDirectory("session-ondevice-names-").toFile()
    try {
      val logs = listOf(
        TrailblazeLog.TrailblazeSessionStatusChangeLog(
          sessionStatus = SessionStatus.Started(
            trailConfig = null,
            trailFilePath = null,
            hasRecordedSteps = false,
            testMethodName = "Tap the login button",
            testClassName = "OnDevice",
            trailblazeDeviceInfo = TrailblazeDeviceInfo(
              trailblazeDeviceId = TrailblazeDeviceId(
                instanceId = "emulator-5554",
                trailblazeDevicePlatform = TrailblazeDevicePlatform.ANDROID,
              ),
              trailblazeDriverType = TrailblazeDriverType.ANDROID_ONDEVICE_INSTRUMENTATION,
              widthPixels = 1080,
              heightPixels = 2400,
              classifiers = emptyList(),
            ),
            trailblazeDeviceId = null,
          ),
          session = trailblazeSessionId,
          timestamp = ms(startMs),
        ),
        TrailblazeLog.TrailblazeSessionStatusChangeLog(
          sessionStatus = SessionStatus.Ended.Succeeded(durationMs = 12_500L),
          session = trailblazeSessionId,
          timestamp = ms(startMs + 12_500L),
        ),
      )
      val sessionDir = File(logsDir, trailblazeSessionId.value).apply { mkdirs() }
      logs.forEachIndexed { index, log ->
        val fileName = xyz.block.trailblaze.logs.client.OnDeviceLogFileName.forLog(
          trailblazeSessionId,
          log.timestamp.toEpochMilliseconds(),
        )
        assertFalse(fileName.contains("TrailblazeSessionStatusChangeLog"), "fixture must use the on-device name")
        sessionDir.resolve(fileName)
          .writeText(xyz.block.trailblaze.logs.client.TrailblazeJsonInstance.encodeToString<TrailblazeLog>(log))
      }
      val toolSet = SessionToolSet(
        sessionContext = createSessionContext(),
        mcpBridge = SessionTestBridge(),
        logsRepo = LogsRepo(logsDir = logsDir, watchFileSystem = false),
      )

      val result = toolSet.session(action = SessionToolSet.SessionAction.INFO, id = trailblazeSessionId.value)

      assertEquals("Succeeded (12.5s)", Json.parseToJsonElement(result).jsonObject["status"]!!.jsonPrimitive.content)
    } finally {
      logsDir.deleteRecursively()
    }
  }

  @Test
  fun `session INFO for current session returns error when no active session`() = runTest {
    val bridge = SessionTestBridge()
    val toolSet =
      SessionToolSet(
        sessionContext = createSessionContext(),
        mcpBridge = bridge,
        sessionIdProvider = { null },
      )

    val result = toolSet.session(action = SessionToolSet.SessionAction.INFO)
    val json = Json.parseToJsonElement(result).jsonObject

    assertContains(json["error"]!!.jsonPrimitive.content, "No active session")
  }

  // ── target / targetSource fields ────────────────────────────────────────
  //
  // These pin the visibility plumbing the PR added — session-start, session-
  // info and session-stop must surface the effective target (or report "none")
  // so users / agents don't lose track of which target a recording is running
  // under. Foot-gun closer: after `session stop`, the override is gone; the
  // hint reminds the user.

  @Test
  fun `session START reports session-override when a per-session target is set`() = runTest {
    val bridge = SessionTestBridge(
      activeSessionId = trailblazeSessionId,
      sessionTargets = mutableMapOf(trailblazeSessionId to "myapp"),
      daemonWideTarget = "default",
    )
    val toolSet = SessionToolSet(
      sessionContext = createSessionContext(),
      mcpBridge = bridge,
      sessionIdProvider = { trailblazeSessionId },
    )

    val result = toolSet.session(action = SessionToolSet.SessionAction.START)
    val json = Json.parseToJsonElement(result).jsonObject

    assertEquals("myapp", json["target"]?.jsonPrimitive?.content)
    assertEquals(
      SessionToolSet.TARGET_SOURCE_SESSION_OVERRIDE,
      json["targetSource"]?.jsonPrimitive?.content,
    )
    assertContains(json["message"]!!.jsonPrimitive.content, "Target: myapp (session-override)")
  }

  @Test
  fun `session START reports daemon-wide when no override is set`() = runTest {
    val bridge = SessionTestBridge(
      activeSessionId = trailblazeSessionId,
      daemonWideTarget = "default",
      // sessionTargets intentionally empty — fall through to daemon-wide.
    )
    val toolSet = SessionToolSet(
      sessionContext = createSessionContext(),
      mcpBridge = bridge,
      sessionIdProvider = { trailblazeSessionId },
    )

    val result = toolSet.session(action = SessionToolSet.SessionAction.START)
    val json = Json.parseToJsonElement(result).jsonObject

    assertEquals("default", json["target"]?.jsonPrimitive?.content)
    assertEquals(
      SessionToolSet.TARGET_SOURCE_DAEMON_WIDE,
      json["targetSource"]?.jsonPrimitive?.content,
    )
  }

  @Test
  fun `session START reports null target when nothing is configured`() = runTest {
    val bridge = SessionTestBridge(
      activeSessionId = trailblazeSessionId,
      // No session override, no daemon-wide default.
    )
    val toolSet = SessionToolSet(
      sessionContext = createSessionContext(),
      mcpBridge = bridge,
      sessionIdProvider = { trailblazeSessionId },
    )

    val result = toolSet.session(action = SessionToolSet.SessionAction.START)
    val json = Json.parseToJsonElement(result).jsonObject

    // kotlinx-serialization omits null fields, so the keys are absent (not
    // present-with-JsonNull). Use containsKey to distinguish "absent" from
    // "null literal" — they're both rendered the same way over the wire
    // but the assertion's intent is clearer.
    kotlin.test.assertNull(json["target"])
    kotlin.test.assertNull(json["targetSource"])
  }

  @Test
  fun `session STOP includes cleared-override hint only when an override existed`() = runTest {
    val bridge = SessionTestBridge(
      activeSessionId = trailblazeSessionId,
      sessionTargets = mutableMapOf(trailblazeSessionId to "myapp"),
    )
    val toolSet = SessionToolSet(
      sessionContext = createSessionContext(),
      mcpBridge = bridge,
      sessionIdProvider = { trailblazeSessionId },
    )

    val result = toolSet.session(action = SessionToolSet.SessionAction.STOP)
    val json = Json.parseToJsonElement(result).jsonObject

    assertContains(
      json["message"]!!.jsonPrimitive.content,
      "the `--target` override set on this session is cleared",
    )
  }

  @Test
  fun `session STOP omits cleared-override hint when no override was set`() = runTest {
    val bridge = SessionTestBridge(
      activeSessionId = trailblazeSessionId,
      // sessionTargets empty — no override on this session.
    )
    val toolSet = SessionToolSet(
      sessionContext = createSessionContext(),
      mcpBridge = bridge,
      sessionIdProvider = { trailblazeSessionId },
    )

    val result = toolSet.session(action = SessionToolSet.SessionAction.STOP)
    val json = Json.parseToJsonElement(result).jsonObject

    kotlin.test.assertFalse(
      "override is cleared" in json["message"]!!.jsonPrimitive.content,
      "stops on sessions without an override should not mention overrides — got: ${json["message"]}",
    )
  }
}

/** Mock bridge for session tool tests. */
class SessionTestBridge(
  private val activeSessionId: SessionId? = null,
  /**
   * Per-session target overrides — keyed by session id. Mirrors the
   * production registry on `TrailblazeDeviceManager`. Tests populate this
   * to drive the resolver in `SessionToolSet.resolveTargetForSession`.
   */
  private val sessionTargets: MutableMap<SessionId, String> = mutableMapOf(),
  /** Returned by [getCurrentAppTargetId] — the daemon-wide fallback. */
  private val daemonWideTarget: String? = null,
  /** Thrown by [endSession], as a failed capture finalization does after ending the session. */
  private val endSessionFailure: Throwable? = null,
) : TrailblazeMcpBridge {
  override suspend fun getAvailableDevices(): Set<TrailblazeConnectedDeviceSummary> = emptySet()

  override suspend fun selectDevice(
    trailblazeDeviceId: TrailblazeDeviceId,
  ): TrailblazeConnectedDeviceSummary = throw NotImplementedError()

  override suspend fun executeTrailblazeTool(
    tool: TrailblazeTool,
    blocking: Boolean,
    traceId: TraceId?,
  ): String =
    "[OK]"

  override suspend fun getInstalledAppIds(): Set<String> = emptySet()

  override fun getAvailableAppTargets(): Set<TrailblazeHostAppTarget> = emptySet()

  override suspend fun runYaml(
    yaml: String,
    startNewSession: Boolean,
  ) = ""

  override fun getCurrentlySelectedDeviceId(): TrailblazeDeviceId? = null

  override suspend fun getCurrentScreenState(): ScreenState? = null

  override fun getDirectScreenStateProvider(skipScreenshot: Boolean): ((ScreenshotScalingConfig) -> ScreenState)? = null

  override suspend fun endSession(): Boolean {
    endSessionFailure?.let { throw it }
    return true
  }

  override fun isOnDeviceInstrumentation(): Boolean = false

  override fun getDriverType(): TrailblazeDriverType? = null

  override suspend fun getScreenStateViaRpc(
    includeScreenshot: Boolean,
    screenshotScalingConfig: ScreenshotScalingConfig,
    includeAnnotatedScreenshot: Boolean,
    includeAllElements: Boolean,
  ): GetScreenStateResponse? = null

  override fun getActiveSessionId(): SessionId? = activeSessionId

  override suspend fun ensureSessionAndGetId(testName: String?): SessionId? = activeSessionId

  override fun cancelAutomation(deviceId: TrailblazeDeviceId) {}

  override fun selectAppTarget(appTargetId: String): String? = null

  override fun getCurrentAppTargetId(): String? = daemonWideTarget

  override fun getTargetForSession(sessionId: SessionId): String? = sessionTargets[sessionId]
}
