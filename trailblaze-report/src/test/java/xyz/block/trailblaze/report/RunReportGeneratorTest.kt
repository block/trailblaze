package xyz.block.trailblaze.report

import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.datetime.Instant
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assume.assumeNotNull
import xyz.block.trailblaze.api.AgentDriverAction
import xyz.block.trailblaze.api.ViewHierarchyTreeNode
import xyz.block.trailblaze.capture.CaptureMetadata
import xyz.block.trailblaze.capture.model.CaptureArtifact
import xyz.block.trailblaze.capture.model.CaptureType
import xyz.block.trailblaze.logs.client.TrailblazeLog
import xyz.block.trailblaze.logs.client.temp.OtherTrailblazeTool
import xyz.block.trailblaze.logs.model.SessionFiles
import xyz.block.trailblaze.logs.model.SessionId
import xyz.block.trailblaze.logs.model.SessionInfo
import xyz.block.trailblaze.logs.model.SessionStatus
import xyz.block.trailblaze.devices.TrailblazeDeviceId
import xyz.block.trailblaze.devices.TrailblazeDeviceInfo
import xyz.block.trailblaze.devices.TrailblazeDevicePlatform
import xyz.block.trailblaze.devices.TrailblazeDriverType
import xyz.block.trailblaze.model.TrailblazeTargetAppInfo
import xyz.block.trailblaze.report.models.ExecutionMode
import xyz.block.trailblaze.report.models.RecordingSkipReason
import xyz.block.trailblaze.report.models.SessionRecordingInfo
import xyz.block.trailblaze.report.models.SkippedTrail
import xyz.block.trailblaze.report.utils.LogsRepo
import xyz.block.trailblaze.util.BunBinaryResolver
import xyz.block.trailblaze.yaml.TrailConfig
import xyz.block.trailblaze.yaml.metadataOf
import xyz.block.trailblaze.yaml.TrailMetadataValue

/**
 * Pure-logic tests for the headless report generator's metadata mapping — the contract the viewer's
 * status badge, meta strip, and error banner consume. These don't touch bun, a device, or a logs
 * dir; the subprocess path is exercised by the JS-side run-report-core.test.ts + driver smoke test.
 */
class RunReportGeneratorTest {

  private fun info(
    status: SessionStatus,
    durationMs: Long = 12_345L,
    targetAppInfo: TrailblazeTargetAppInfo? = null,
    deviceInfo: TrailblazeDeviceInfo? = null,
  ) = SessionInfo(
    sessionId = SessionId("sess-1"),
    latestStatus = status,
    timestamp = Instant.fromEpochMilliseconds(1_700_000_000_000L),
    durationMs = durationMs,
    trailFilePath = "trails/Login/login.trail.yaml",
    hasRecordedSteps = true,
    targetAppInfo = targetAppInfo,
    trailblazeDeviceInfo = deviceInfo,
    trailblazeDeviceId = deviceInfo?.trailblazeDeviceId,
  )

  /** What [SessionRecordingInfo.fromLogs] reports for a run that emitted no self-heal log. */
  private val noSelfHeal = SessionRecordingInfo(available = true, skipReason = null, usedSelfHeal = false)

  /** What it reports for a run that did self-heal, whatever status the session ended with. */
  private val selfHealLogged = SessionRecordingInfo(
    available = true,
    skipReason = RecordingSkipReason.EXECUTION_FAILED,
    usedSelfHeal = true,
  )

  @Test
  fun statusLabel_mapsEachTerminalStatusToAViewerBadgeClass() {
    assertEquals("passed", RunReportGenerator.statusLabel(SessionStatus.Ended.Succeeded(1)))
    assertEquals("passed", RunReportGenerator.statusLabel(SessionStatus.Ended.SucceededWithSelfHeal(1)))
    assertEquals("failed", RunReportGenerator.statusLabel(SessionStatus.Ended.Failed(1, "boom")))
    assertEquals("failed", RunReportGenerator.statusLabel(SessionStatus.Ended.FailedWithSelfHeal(1, "boom")))
    assertEquals("failed", RunReportGenerator.statusLabel(SessionStatus.Ended.TimeoutReached(1, "slow")))
    assertEquals("failed", RunReportGenerator.statusLabel(SessionStatus.Ended.MaxCallsLimitReached(1, 5, "do x")))
    assertEquals("cancelled", RunReportGenerator.statusLabel(SessionStatus.Ended.Cancelled(1, "stopped")))
    assertEquals("unknown", RunReportGenerator.statusLabel(SessionStatus.Unknown))
  }

  @Test
  fun formatDuration_isHumanReadableAcrossScales() {
    assertEquals("450ms", RunReportGenerator.formatDuration(450))
    assertEquals("12.3s", RunReportGenerator.formatDuration(12_345))
    assertEquals("2m 5s", RunReportGenerator.formatDuration(125_000))
  }

  private fun skipRecord(
    trailId: String? = "checkout/refund",
    target: String? = "shop",
    metadata: Map<String, TrailMetadataValue>? = null,
    context: String? = null,
  ) = SkippedTrail(
    trail_path = "trails/checkout/refund.trail.yaml",
    title = "Refund an order",
    test_key = "checkout/refund",
    trail_id = trailId,
    target = target,
    reason = "backend outage, see #2194",
    platform = "android",
    device_classifier = "android-phone",
    metadata = metadata,
    context = context,
    recorded_at_epoch_ms = 1_700_000_000_000L,
  )

  @Test
  fun skipSessionJson_sharesTheMatrixIdentityOfTheDevicesThatRan() {
    // The viewer keys a matrix row on trailId + target. If a skip carried neither, or carried a
    // short-name fallback the running sessions don't use, the held-back device would open a row of
    // its own beside the row holding the same trail's runs - and the report would read as two
    // different trails.
    val meta = RunReportGenerator.skipSessionJson(skipRecord())["meta"]!!.jsonObject

    assertEquals("checkout/refund", meta["trailId"]!!.jsonPrimitive.content)
    assertEquals("shop", meta["target"]!!.jsonPrimitive.content)
    assertEquals("android", meta["platform"]!!.jsonPrimitive.content)
    assertEquals("android-phone", meta["deviceClassifier"]!!.jsonPrimitive.content)
    assertEquals("skipped", meta["status"]!!.jsonPrimitive.content)
    assertEquals("backend outage, see #2194", meta["skipReason"]!!.jsonPrimitive.content)
    // A skip is never an error, whatever the viewer would do with one.
    assertNull(meta["error"])
  }

  @Test
  fun skipSessionJson_carriesTheSameConfigMetadataARunWouldCarry() {
    // The report renders `config.metadata` as Info rows and folds it into the index search text,
    // and `owner` gets first-class index treatment. Omitting it here would drop a skipped row out
    // of a search for its own owner while the same trail's runs still matched it.
    val meta = RunReportGenerator.skipSessionJson(
      skipRecord(metadata = metadataOf("owner" to "checkout-team", "testRailCaseId" to "1017")),
    )["meta"]!!.jsonObject

    val emitted = meta["metadata"]!!.jsonObject
    assertEquals("checkout-team", emitted["owner"]!!.jsonPrimitive.content)
    assertEquals("1017", emitted["testRailCaseId"]!!.jsonPrimitive.content)
  }

  @Test
  fun skipSessionJson_carriesTheTrailsContextLikeARun() {
    val meta = RunReportGenerator.skipSessionJson(skipRecord(context = "Refund must reach the card."))["meta"]!!.jsonObject
    assertEquals("Refund must reach the card.", meta["context"]!!.jsonPrimitive.content)
    assertNull(RunReportGenerator.skipSessionJson(skipRecord())["meta"]!!.jsonObject["context"])
  }

  @Test
  fun skipSessionJson_omitsAnIdentityTheTrailNeverDeclared() {
    // `sessionMetaJson` emits trailId only from `config.id`, so a trail without one gives every
    // one of its runs a solo row. Inventing an id for the skip would put it in a row nothing else
    // can ever join.
    val meta = RunReportGenerator.skipSessionJson(skipRecord(trailId = null, target = null))["meta"]!!.jsonObject

    assertNull(meta["trailId"])
    assertNull(meta["target"])
    assertEquals("Refund an order", meta["title"]!!.jsonPrimitive.content)
  }

  @Test
  fun skipSessionJson_isAnInertStubWithNoRunBehindIt() {
    // `linkOut` with no `reportUrl` is what makes the viewer render the row inert. Without it the
    // cell offers a detail view built from an empty payload, which then reports 0 tools and 0 LLM
    // calls as if they were measurements.
    val session = RunReportGenerator.skipSessionJson(skipRecord())

    assertEquals(true, session["meta"]!!.jsonObject["linkOut"]!!.jsonPrimitive.content.toBoolean())
    assertNull(session["meta"]!!.jsonObject["reportUrl"])
    assertEquals(0, session["logs"]!!.jsonArray.size)
    // The driver probes sessionDir on disk; nothing may escape its temp working directory.
    val sessionDir = session["sessionDir"]!!.jsonPrimitive.content
    assertTrue(!sessionDir.contains("/"), "session dir must be a bare name; got $sessionDir")
  }

  /**
   * A logs directory outlives any one run and keeps every skip record ever written into it, so the
   * report has to be TOLD which skips belong to the run it describes. Without that, `trailblaze run
   * one.trail.yaml` produces a report listing trails a batch from last week held back.
   *
   * Skipped (vacuous pass) when bun isn't resolvable, matching the other end-to-end tests here.
   */
  @Test
  fun generateFromSnapshots_listsOnlyTheSkipsTheCallerScopedToThisReport() {
    val bun = BunBinaryResolver.resolveBunBinary() ?: return
    val tmp = Files.createTempDirectory("rrg-skipscope-").toFile()
    try {
      val logsRepo = LogsRepo(logsDir = tmp, watchFileSystem = false)
      val sessionId = SessionId("skipscopesession")
      writePassedSession(logsRepo, sessionId)
      // Left behind by some earlier run against this same logs dir.
      SkippedTrails.record(tmp, skipRecord())
      val snapshots = SessionLogSnapshot.captureAll(logsRepo, listOf(sessionId))

      val scoped = RunReportGenerator(bunBinary = bun).generateFromSnapshots(logsRepo, snapshots)
      assertNotNull(scoped)
      assertTrue(
        !scoped.readText().contains("Refund an order"),
        "a report scoped to one session must not adopt a skip it was never handed",
      )

      val wholeDir = RunReportGenerator(bunBinary = bun)
        .generateFromSnapshots(logsRepo, snapshots, skips = SkippedTrails.read(tmp))
      assertNotNull(wholeDir)
      assertTrue(
        wholeDir.readText().contains("Refund an order"),
        "a caller reporting on the whole logs dir passes its skips and gets them rendered",
      )
    } finally {
      tmp.deleteRecursively()
    }
  }

  /**
   * The all-runs URL has to survive Kotlin -> bun -> the embedded index JSON, and nothing else
   * asserts that hop: a typo in the key name anywhere along it leaves every existing test green
   * and silently costs a single-session report its Compare.
   *
   * Skipped (vacuous pass) when bun isn't resolvable, matching the other end-to-end tests here.
   */
  @Test
  fun generate_carriesTheAllRunsUrlIntoTheReport() {
    val bun = BunBinaryResolver.resolveBunBinary() ?: return
    val tmp = Files.createTempDirectory("rrg-allruns-").toFile()
    try {
      val logsRepo = LogsRepo(logsDir = tmp, watchFileSystem = false)
      val sessionId = SessionId("allrunssession")
      writePassedSession(logsRepo, sessionId)

      val linked = RunReportGenerator(bunBinary = bun)
        .generate(logsRepo, listOf(sessionId), allRunsUrl = "/report?limit=all")
      assertNotNull(linked, "generate(allRunsUrl) should produce a report file")
      assertTrue(
        linked.readText().contains("\"allRunsUrl\":\"/report?limit=all\""),
        "the report should carry the all-runs URL the caller handed it",
      )

      // Absent and blank both mean "this document is the whole report", and neither may leave a
      // key behind for the viewer to build a Compare link out of.
      val standalone = RunReportGenerator(bunBinary = bun).generate(logsRepo, listOf(sessionId))
      assertNotNull(standalone)
      assertTrue(!standalone.readText().contains("\"allRunsUrl\":"), "a standalone report links nowhere")
      val blank = RunReportGenerator(bunBinary = bun).generate(logsRepo, listOf(sessionId), allRunsUrl = "   ")
      assertNotNull(blank)
      assertTrue(!blank.readText().contains("\"allRunsUrl\":"), "a blank all-runs URL is dropped, not rendered")
    } finally {
      tmp.deleteRecursively()
    }
  }

  /**
   * A session pulled back from a device farm has its recording beside its logs but no frames: no
   * Trailblaze code ran on the host to save them. Generating its report is what saves them, so the
   * report and the session dir both carry a picture for every capture.
   *
   * Skipped (vacuous pass) when bun, ffmpeg or ffprobe isn't available.
   */
  @Test
  fun generate_savesAVideoFrameForACaptureWithNoScreenshot() {
    val bun = BunBinaryResolver.resolveBunBinary() ?: return
    if (!onPath("ffmpeg") || !onPath("ffprobe")) return
    val tmp = Files.createTempDirectory("rrg-frames-").toFile()
    try {
      val logsRepo = LogsRepo(logsDir = tmp, watchFileSystem = false)
      val sessionId = SessionId("framessession")
      writePassedSession(logsRepo, sessionId)
      logsRepo.saveLogToDisk(
        TrailblazeLog.AgentDriverLog(
          viewHierarchy = null,
          trailblazeNodeTree = null,
          screenshotFile = null,
          action = AgentDriverAction.BackPress,
          durationMs = 10,
          session = sessionId,
          timestamp = Instant.fromEpochMilliseconds(1_700_000_001_000L),
          deviceHeight = 720,
          deviceWidth = 1280,
          captureId = "capture-no-shot",
        ),
      )
      val sessionDir = logsRepo.getSessionDir(sessionId)
      run(
        "ffmpeg", "-v", "error", "-f", "lavfi", "-i", "color=green:s=128x72:d=4:r=10",
        "-c:v", "mpeg4", "-pix_fmt", "yuv420p", File(sessionDir, "video.mp4").absolutePath,
      )
      File(sessionDir, "capture_metadata.json").writeText(
        """{"artifacts":[{"filename":"video.mp4","type":"VIDEO",""" +
          """"startTimestampMs":1700000000000,"endTimestampMs":1700000004000}]}""",
      )

      val report = RunReportGenerator(bunBinary = bun)
        .generateFromSnapshots(logsRepo, SessionLogSnapshot.captureAll(logsRepo, listOf(sessionId)), imageBaseUrl = "")

      val frame = File(sessionDir, "capture-no-shot.webp")
      assertTrue(frame.isFile, "the frame is saved in the session dir")
      assertNotNull(report)
      assertTrue(report.readText().contains("capture-no-shot.webp"), "the report carries the saved frame")

      // The next report over the same session reuses the frame rather than decoding it again.
      frame.setLastModified(1_000_000L)
      val again = RunReportGenerator(bunBinary = bun)
        .generateFromSnapshots(logsRepo, SessionLogSnapshot.captureAll(logsRepo, listOf(sessionId)), imageBaseUrl = "")
      assertNotNull(again)
      assertEquals(1_000_000L, frame.lastModified(), "a saved frame is not written again")
      assertTrue(again.readText().contains("capture-no-shot.webp"))
    } finally {
      tmp.deleteRecursively()
    }
  }

  /**
   * A report built while a session is still running: the recording is on disk but its window is
   * not, since the recorder publishes capture_metadata.json only once it stops. The report still
   * builds, and saves no frame it could not place.
   *
   * Skipped (vacuous pass) when bun isn't resolvable.
   */
  @Test
  fun generate_ofASessionStillRecording_savesNoFrameAndStillBuilds() {
    val bun = BunBinaryResolver.resolveBunBinary() ?: return
    val tmp = Files.createTempDirectory("rrg-inprogress-").toFile()
    try {
      val logsRepo = LogsRepo(logsDir = tmp, watchFileSystem = false)
      val sessionId = SessionId("inprogresssession")
      writePassedSession(logsRepo, sessionId)
      logsRepo.saveLogToDisk(
        TrailblazeLog.AgentDriverLog(
          viewHierarchy = null,
          trailblazeNodeTree = null,
          screenshotFile = null,
          action = AgentDriverAction.BackPress,
          durationMs = 10,
          session = sessionId,
          timestamp = Instant.fromEpochMilliseconds(1_700_000_001_000L),
          deviceHeight = 720,
          deviceWidth = 1280,
          captureId = "capture-while-recording",
        ),
      )
      val sessionDir = logsRepo.getSessionDir(sessionId)
      File(sessionDir, "video.webm").writeText("still being written")

      val report = RunReportGenerator(bunBinary = bun)
        .generateFromSnapshots(logsRepo, SessionLogSnapshot.captureAll(logsRepo, listOf(sessionId)))

      assertNotNull(report)
      assertTrue(!File(sessionDir, "capture-while-recording.webp").exists())
    } finally {
      tmp.deleteRecursively()
    }
  }

  // Output goes to a file rather than a pipe, so the timeout holds even for a process that never
  // closes its stdout.
  private fun run(vararg command: String) {
    val log = Files.createTempFile("rrg-run-", ".log").toFile()
    try {
      val process = ProcessBuilder(*command).redirectErrorStream(true).redirectOutput(log).start()
      val finished = process.waitFor(60, TimeUnit.SECONDS)
      if (!finished) process.destroyForcibly()
      assertTrue(finished && process.exitValue() == 0, "${command.toList()}: ${log.readText()}")
    } finally {
      log.delete()
    }
  }

  private fun onPath(name: String): Boolean = try {
    val process = ProcessBuilder(name, "-version").redirectErrorStream(true)
      .redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
    // A tool that is installed but slow to answer on a loaded agent must fail the test, not skip it:
    // only a tool that isn't there skips. AssertionError is not an Exception, so it gets out.
    if (!process.waitFor(60, TimeUnit.SECONDS)) {
      process.destroyForcibly()
      throw AssertionError("$name -version did not answer within 60s")
    }
    process.exitValue() == 0
  } catch (_: Exception) {
    false
  }

  /** Minimal started-then-succeeded session: enough for a report to have one row to render. */
  private fun writePassedSession(logsRepo: LogsRepo, sessionId: SessionId) {
    val deviceId = TrailblazeDeviceId("web", TrailblazeDevicePlatform.WEB)
    logsRepo.saveLogToDisk(
      TrailblazeLog.TrailblazeSessionStatusChangeLog(
        sessionStatus = SessionStatus.Started(
          trailConfig = null,
          trailFilePath = "trails/example.trail.yaml",
          hasRecordedSteps = false,
          testMethodName = "report",
          testClassName = "RunReportGeneratorTest",
          trailblazeDeviceInfo = TrailblazeDeviceInfo(
            trailblazeDeviceId = deviceId,
            trailblazeDriverType = TrailblazeDriverType.PLAYWRIGHT_NATIVE,
            widthPixels = 1280,
            heightPixels = 720,
            classifiers = listOf(TrailblazeDevicePlatform.WEB.asTrailblazeDeviceClassifier()),
          ),
          trailblazeDeviceId = deviceId,
          rawYaml = "trail:\n  - step: Open the app",
        ),
        session = sessionId,
        timestamp = Instant.fromEpochMilliseconds(1_700_000_000_000L),
      ),
    )
    logsRepo.saveLogToDisk(
      TrailblazeLog.TrailblazeSessionStatusChangeLog(
        sessionStatus = SessionStatus.Ended.Succeeded(durationMs = 5_000L),
        session = sessionId,
        timestamp = Instant.fromEpochMilliseconds(1_700_000_005_000L),
      ),
    )
  }

  @Test
  fun `the ZIP reader loads Kotlin recordings alongside session sidecars`() {
    val bun = BunBinaryResolver.resolveBunBinary()
    assumeNotNull(bun)
    val tmp = Files.createTempDirectory("zip-report-session-").toFile()
    try {
      val logsRepo = LogsRepo(logsDir = tmp, watchFileSystem = false)
      val root = SessionId("root-recording")
      val sibling = SessionId("sibling-recording")
      writePassedSession(logsRepo, root)
      writePassedSession(logsRepo, sibling)
      val rootDir = logsRepo.getSessionDir(root)
      // A log-shaped name keeps the logless-folder fallback from hiding a directory-name mismatch.
      val sidecarPath = "${SessionFiles.ARTIFACTS_DIR_NAME}/001_evidence.json"
      File(rootDir, sidecarPath).apply {
        parentFile.mkdirs()
        writeText("{")
      }
      val video = File(rootDir, "video.webm").apply { writeBytes(byteArrayOf(1, 2, 3)) }
      val companionLog = File(rootDir, "device-peer.log").apply { writeText("Companion device log\n") }
      val startMs = 1_700_000_000_000L
      val endMs = startMs + 5_000
      CaptureMetadata.write(
        rootDir,
        listOf(
          CaptureArtifact(video, CaptureType.VIDEO_WEBM, startMs, endMs),
          CaptureArtifact(companionLog, CaptureType.LOGCAT, startMs, endMs, deviceName = "checkout-terminal"),
        ),
      )

      val archive = File(tmp, "recordings.zip")
      ZipOutputStream(archive.outputStream()).use { zip ->
        for ((dir, prefix) in listOf(rootDir to "", logsRepo.getSessionDir(sibling) to "${sibling.value}/")) {
          dir.walkTopDown().filter(File::isFile).forEach { file ->
            zip.putNextEntry(ZipEntry(prefix + file.relativeTo(dir).invariantSeparatorsPath))
            file.inputStream().use { it.copyTo(zip) }
            zip.closeEntry()
          }
        }
      }
      val zipReader = File(tmp, "zip-report-core.js")
      checkNotNull(javaClass.getResourceAsStream("/xyz/block/trailblaze/trailrunner/web/app/zip-report-core.js"))
        .use { source -> zipReader.outputStream().use { source.copyTo(it) } }

      run(
        checkNotNull(bun).absolutePath, "-e",
        """
        const assert = require("node:assert/strict");
        const [readerPath, archivePath, sidecar, captureMetadata, startMs, endMs] = process.argv.slice(1);
        const reader = require(readerPath);
        assert.equal(reader.isSessionLogFileName(captureMetadata), false);
        const bytes = new Uint8Array(await Bun.file(archivePath).arrayBuffer());
        const sessions = await reader.loadZipSessions(bytes);
        assert.deepEqual(sessions.map(session => session.sessionId).sort(), ["root-recording", "sibling-recording"]);
        const root = sessions.find(session => session.sessionId === "root-recording");
        const sibling = sessions.find(session => session.sessionId === "sibling-recording");
        assert.ok(root.byFileName[sidecar]);
        assert.equal(sibling.byFileName[sidecar], undefined);
        assert.equal(root.logs.length, 2);
        assert.equal(sibling.logs.length, 2);
        const clip = await reader.sessionVideoClip(bytes, root);
        assert.ok(clip);
        assert.deepEqual([clip.startMs, clip.endMs], [Number(startMs), Number(endMs)]);
        URL.revokeObjectURL(clip.url);
        """.trimIndent(),
        zipReader.absolutePath, archive.absolutePath, sidecarPath, SessionFiles.CAPTURE_METADATA_FILE_NAME,
        startMs.toString(), endMs.toString(),
      )

      val report = RunReportGenerator(bunBinary = bun).generate(
        logsRepo, listOf(root), imageBaseUrl = "/session-media/",
      )
      val html = assertNotNull(report).readText()
      assertTrue(html.contains("/session-media/root-recording/video.webm"), "the report links to the captured video")
      assertTrue(html.contains("checkout-terminal"), "the report uses the companion's name from capture metadata")
    } finally {
      tmp.deleteRecursively()
    }
  }

  @Test
  fun sessionMetaJson_preservesTheCapturedSourceWithoutAFilePath() {
    val passed = SessionStatus.Ended.Succeeded(1)
    val url = "https://github.com/example/trails/blob/${"a".repeat(40)}/case/trail.yaml"
    val meta = RunReportGenerator.sessionMetaJson(info(passed).copy(trailFilePath = null, trailSourceUrl = url), passed, noSelfHeal)
    assertEquals(url, meta["trailSourceUrl"]!!.jsonPrimitive.content)
    assertNull(RunReportGenerator.sessionMetaJson(info(passed), passed, noSelfHeal)["trailSourceUrl"])
  }

  @Test
  fun sessionMetaJson_carriesTitleStatusDurationAndRerunCommand() {
    val meta = RunReportGenerator.sessionMetaJson(info(SessionStatus.Ended.Succeeded(12_345)), SessionStatus.Ended.Succeeded(12_345), noSelfHeal)
    // The run's own id rides along, so another document can name this run stably by id.
    assertEquals("sess-1", meta["sessionId"]!!.jsonPrimitive.content)
    // Title falls back to the trail file's short name when there's no explicit config title.
    assertEquals("Login/login", meta["title"]!!.jsonPrimitive.content)
    assertEquals("passed", meta["status"]!!.jsonPrimitive.content)
    assertEquals("12.3s", meta["duration"]!!.jsonPrimitive.content)
    assertEquals("./trailblaze run trails/Login/login.trail.yaml", meta["cmd"]!!.jsonPrimitive.content)
    // A passing run has no error banner.
    assertNull(meta["error"])
  }

  @Test
  fun sessionMetaJson_carriesTheTrailsAuthoredContext() {
    val passed = SessionStatus.Ended.Succeeded(1)
    val config = TrailConfig(id = "suite/case", title = "Push notification", context = "Setting must persist.\n\nSetup:\nSigned in.")
    val meta = RunReportGenerator.sessionMetaJson(info(passed).copy(trailConfig = config), passed, noSelfHeal)
    assertEquals("Setting must persist.\n\nSetup:\nSigned in.", meta["context"]!!.jsonPrimitive.content)
    // The key is absent when the trail doesn't author it.
    val bare = RunReportGenerator.sessionMetaJson(info(passed), passed, noSelfHeal)
    assertNull(bare["context"])
  }

  @Test
  fun sessionMetaJson_carriesTargetAppIdentityAndComposedVersion() {
    val passed = SessionStatus.Ended.Succeeded(1)
    // Android shape: versionName + versionCode.
    val android = RunReportGenerator.sessionMetaJson(
      info(passed, targetAppInfo = TrailblazeTargetAppInfo(appId = "com.example.pos", versionName = "5.58.0.0", versionCode = "67500009")),
      passed,
      noSelfHeal,
    )
    assertEquals("com.example.pos", android["appId"]!!.jsonPrimitive.content)
    assertEquals("5.58.0.0 (67500009)", android["appVersion"]!!.jsonPrimitive.content)
    // iOS shape: the app-specific buildNumber wins over CFBundleVersion in the display string.
    val ios = RunReportGenerator.sessionMetaJson(
      info(passed, targetAppInfo = TrailblazeTargetAppInfo(appId = "com.example.pos", versionName = "6.94", versionCode = "6940515", buildNumber = "6515")),
      passed,
      noSelfHeal,
    )
    assertEquals("6.94 (6515)", ios["appVersion"]!!.jsonPrimitive.content)
    // App resolved but version probe came up empty: id still carried, no version row.
    val idOnly = RunReportGenerator.sessionMetaJson(
      info(passed, targetAppInfo = TrailblazeTargetAppInfo(appId = "com.example.pos")),
      passed,
      noSelfHeal,
    )
    assertEquals("com.example.pos", idOnly["appId"]!!.jsonPrimitive.content)
    assertNull(idOnly["appVersion"])
    // Sessions without a captured target app carry neither field.
    val none = RunReportGenerator.sessionMetaJson(info(passed), passed, noSelfHeal)
    assertNull(none["appId"])
    assertNull(none["appVersion"])
  }

  @Test
  fun sessionMetaJson_carriesPlatformDeviceAndSpecificDeviceType() {
    val passed = SessionStatus.Ended.Succeeded(1)
    val deviceId = TrailblazeDeviceId("emulator-5554", TrailblazeDevicePlatform.ANDROID)
    val meta = RunReportGenerator.sessionMetaJson(
      info(
        passed,
        deviceInfo = TrailblazeDeviceInfo(
          trailblazeDeviceId = deviceId,
          trailblazeDriverType = TrailblazeDriverType.ANDROID_ONDEVICE_ACCESSIBILITY,
          widthPixels = 1080,
          heightPixels = 2400,
          classifiers = listOf(
            TrailblazeDevicePlatform.ANDROID.asTrailblazeDeviceClassifier(),
            xyz.block.trailblaze.devices.TrailblazeDeviceClassifier("phone"),
          ),
        ),
      ),
      passed,
      noSelfHeal,
    )
    assertEquals("android", meta["platform"]!!.jsonPrimitive.content)
    assertEquals("emulator-5554", meta["device"]!!.jsonPrimitive.content)
    assertEquals("phone", meta["deviceType"]!!.jsonPrimitive.content)
    assertEquals("android-phone", meta["deviceClassifier"]!!.jsonPrimitive.content)
  }

  @Test
  fun sessionMetaJson_deviceClassifierIsTheSpecificCompoundClassifierRecordingsAreFiledUnder() {
    val passed = SessionStatus.Ended.Succeeded(1)
    fun classifierFor(vararg classifiers: String): String? = RunReportGenerator.sessionMetaJson(
      info(
        passed,
        deviceInfo = TrailblazeDeviceInfo(
          trailblazeDeviceId = TrailblazeDeviceId("emulator-5554", TrailblazeDevicePlatform.ANDROID),
          trailblazeDriverType = TrailblazeDriverType.ANDROID_ONDEVICE_ACCESSIBILITY,
          widthPixels = 1080,
          heightPixels = 2400,
          classifiers = classifiers.map { xyz.block.trailblaze.devices.TrailblazeDeviceClassifier(it) },
        ),
      ),
      passed,
      noSelfHeal,
    )["deviceClassifier"]?.jsonPrimitive?.content

    // Two devices from one hardware family, whose platform-stripped classifier tails would BOTH
    // read "tablet", keep distinct classifiers — this is what lets the report give them a column each.
    assertEquals("kiosk-v2", classifierFor("kiosk", "v2"))
    assertEquals("kiosk-v3", classifierFor("kiosk", "v3"))
    assertEquals("ios-ipad", classifierFor("ios", "ipad"))
    // The SPECIFIC classifier, never a broader one from its lineage: a three-segment device stays
    // whole instead of reporting the `android-phone` family it would fall back to for recordings.
    assertEquals("android-phone-api36", classifierFor("android", "phone", "api36"))
    // No classifiers → no classifier at all, rather than an empty one a consumer would treat as present.
    assertNull(classifierFor())
  }

  @Test
  fun reportProvenanceJson_buildsSafeCiAndCommitLinks() {
    val meta = RunReportGenerator.reportProvenanceJson(
      mapOf(
        "BUILDKITE_BUILD_URL" to "https://ci.example/builds/10792",
        "BUILDKITE_BUILD_NUMBER" to "10792",
        "BUILDKITE_COMMIT" to "0123456789abcdef",
        "BUILDKITE_BRANCH" to "feature/report-context",
        "BUILDKITE_REPO" to "git@github.com:example/mobile-app.git",
      ),
    )
    assertEquals("https://ci.example/builds/10792", meta["buildUrl"]!!.jsonPrimitive.content)
    assertEquals("10792", meta["buildNumber"]!!.jsonPrimitive.content)
    assertEquals("0123456789abcdef", meta["commitSha"]!!.jsonPrimitive.content)
    assertEquals(
      "https://github.com/example/mobile-app/commit/0123456789abcdef",
      meta["commitUrl"]!!.jsonPrimitive.content,
    )
    assertEquals("feature/report-context", meta["branch"]!!.jsonPrimitive.content)
  }

  @Test
  fun reportProvenanceJson_preservesCustomActionsCommitHostWithoutCredentials() {
    val meta = RunReportGenerator.reportProvenanceJson(
      mapOf(
        "GITHUB_SERVER_URL" to "https://ci-user:credential@git.example.com:8443/",
        "GITHUB_REPOSITORY" to "team/repo",
        "GITHUB_SHA" to "0123456789abcdef",
      ),
    )
    assertEquals(
      "https://git.example.com:8443/team/repo/commit/0123456789abcdef",
      meta["commitUrl"]!!.jsonPrimitive.content,
    )
    assertNull(GitRepoUrls.webBaseUrl("https://git.example.com/team/repo"))
    assertNull(RunReportGenerator.repositoryWebUrl(mapOf("GITHUB_SERVER_URL" to "javascript:alert(1)", "GITHUB_REPOSITORY" to "team/repo")))
    assertNull(RunReportGenerator.repositoryWebUrl(mapOf("GITHUB_SERVER_URL" to "https://git.example.com", "GITHUB_REPOSITORY" to "team/../repo")))
  }

  @Test
  fun sessionMetaJson_surfacesFailureReasonAsErrorBanner() {
    val failed = SessionStatus.Ended.Failed(900, "Could not find Pay button")
    val meta = RunReportGenerator.sessionMetaJson(info(failed), failed, noSelfHeal)
    assertEquals("failed", meta["status"]!!.jsonPrimitive.content)
    assertTrue(meta["error"]!!.jsonPrimitive.content.contains("Pay button"))
  }

  @Test
  fun sessionMetaJson_liftsTheStructuredFailureCodeBesideTheErrorBanner() {
    val payload = buildJsonObject {
      put("schema", "example-repo/trailhead-error/v1")
      put("code", "account-state")
    }
    val coded = SessionStatus.Ended.Failed(900, "staging account locked out", failurePayload = payload)
    val meta = RunReportGenerator.sessionMetaJson(info(coded), coded, noSelfHeal)
    assertEquals("account-state", meta["failureCode"]!!.jsonPrimitive.content)
    // Payload-less failures (every legacy run) emit no key at all — the viewer renders no chip.
    val uncoded = SessionStatus.Ended.Failed(900, "boom")
    assertNull(RunReportGenerator.sessionMetaJson(info(uncoded), uncoded, noSelfHeal)["failureCode"])
  }

  @Test
  fun sessionMetaJson_forwardsTrailConfigMetadataForConsumerInjection() {
    val passed = SessionStatus.Ended.Succeeded(1)
    val meta = RunReportGenerator.sessionMetaJson(
      info(passed).copy(trailConfig = TrailConfig(metadata = metadataOf("owner" to "payments-team", "accountToken" to "AT_123"))),
      passed,
      noSelfHeal,
    )
    val metadata = meta["metadata"] as JsonObject
    assertEquals("payments-team", metadata["owner"]!!.jsonPrimitive.content)
    assertEquals("AT_123", metadata["accountToken"]!!.jsonPrimitive.content)
    // No metadata (or an empty map) emits no key at all.
    assertNull(RunReportGenerator.sessionMetaJson(info(passed), passed, noSelfHeal)["metadata"])
    assertNull(
      RunReportGenerator.sessionMetaJson(info(passed).copy(trailConfig = TrailConfig(metadata = emptyMap())), passed, noSelfHeal)["metadata"],
    )
  }

  @Test
  fun sessionMetaJson_marksSelfHealRunsWithoutChangingTheirPassFailBadge() {
    val healed = SessionStatus.Ended.SucceededWithSelfHeal(5_000)
    val meta = RunReportGenerator.sessionMetaJson(info(healed), healed, noSelfHeal)
    assertEquals("passed", meta["status"]!!.jsonPrimitive.content)
    assertEquals(true, meta["selfHeal"]!!.jsonPrimitive.content.toBoolean())
    // A plain pass carries no self-heal marker.
    val plain = RunReportGenerator.sessionMetaJson(info(SessionStatus.Ended.Succeeded(1)), SessionStatus.Ended.Succeeded(1), noSelfHeal)
    assertNull(plain["selfHeal"])
  }

  @Test
  fun sessionMetaJson_marksSelfHealEvidencedOnlyByTheLogsNotTheStatus() {
    // A run can self-heal and still end on a plain Succeeded status. Reading the status alone left
    // every self-heal surface in the viewer — index outcome, tally, filter, timeline panel — blank
    // on exactly the runs they exist to flag, while the results JSON reported SELF_HEAL.
    val passed = SessionStatus.Ended.Succeeded(5_000)
    val healed = RunReportGenerator.sessionMetaJson(info(passed), passed, selfHealLogged)
    assertEquals("passed", healed["status"]!!.jsonPrimitive.content)
    assertEquals(true, healed["selfHeal"]!!.jsonPrimitive.content.toBoolean())
    // Negative control: same status, no self-heal log — the key must stay absent, since the viewer
    // reads its presence as "this run needed AI to get through".
    assertNull(RunReportGenerator.sessionMetaJson(info(passed), passed, noSelfHeal)["selfHeal"])
  }

  @Test
  fun sessionMetaJson_selfHealMarkerAgreesWithTheReportedExecutionMode() {
    // The HTML report and the results JSON must never disagree about whether a run self-healed.
    // Both ask ExecutionMode.selfHealed, so this pins them together over every combination that
    // used to diverge rather than trusting them to stay in step.
    val cases = listOf(
      SessionStatus.Ended.Succeeded(1) to noSelfHeal,
      SessionStatus.Ended.Succeeded(1) to selfHealLogged,
      SessionStatus.Ended.SucceededWithSelfHeal(1) to noSelfHeal,
      SessionStatus.Ended.SucceededWithSelfHeal(1) to selfHealLogged,
      SessionStatus.Ended.Failed(1, "boom") to noSelfHeal,
      SessionStatus.Ended.Failed(1, "boom") to selfHealLogged,
      SessionStatus.Ended.FailedWithSelfHeal(1, "boom") to noSelfHeal,
    )
    cases.forEach { (status, recordingInfo) ->
      val marked = RunReportGenerator.sessionMetaJson(info(status), status, recordingInfo)["selfHeal"] != null
      val mode = ExecutionMode.classify(status, hasRecordedSteps = true, recordingInfo = recordingInfo)
      assertEquals(mode == ExecutionMode.SELF_HEAL, marked, "disagreed for $status / $recordingInfo")
    }
  }

  /**
   * Full path: writes a real session to disk, then drives the actual classpath-resource load + bun
   * subprocess to produce the self-contained HTML. Skipped (vacuous pass) when bun isn't resolvable
   * so a bun-less local checkout doesn't fail; CI always has bun (a hard build prerequisite).
   */
  @Test
  fun generate_buildsSelfContainedReport_endToEnd() {
    val bun = BunBinaryResolver.resolveBunBinary() ?: return
    val tmp = Files.createTempDirectory("rrg-e2e-").toFile()
    try {
      val logsRepo = LogsRepo(logsDir = tmp, watchFileSystem = false)
      val sessionId = SessionId("e2etestsession")
      writePassedSession(logsRepo, sessionId)

      // A session dir with a stray log but no session-status log (e.g. a one-shot helper
      // session) must not surface as a GUID-titled "unknown" entry — the legacy report skips
      // these, and the interactive report must match.
      val straySessionId = SessionId("f908d84f-8e31-4bd3-bdfd-defc773bf9c2")
      logsRepo.saveLogToDisk(
        TrailblazeLog.TrailblazeToolLog(
          trailblazeTool = OtherTrailblazeTool(toolName = "tap", raw = JsonObject(emptyMap())),
          toolName = "tap",
          successful = true,
          traceId = null,
          durationMs = 91L,
          session = straySessionId,
          timestamp = Instant.fromEpochMilliseconds(1_700_000_000_000L),
        ),
      )

      // Session events: one stream owned by the test-classpath formatter
      // (event-formatters/test-sample.formatter.ts), one with no formatter (generic fallback).
      val eventsDir = File(logsRepo.getSessionDir(sessionId), "events").apply { mkdirs() }
      File(eventsDir, "com.example.tests.network.ndjson").writeText(
        """{"timeMs":1700000001000,"data":{"request":{"method":"POST","path":"/2.0/pay"}}}""" + "\n",
      )
      File(eventsDir, "com.example.tests.analytics.ndjson").writeText(
        """{"timeMs":1700000002000,"data":{"event":"screen_view"}}""" + "\n",
      )

      val report = RunReportGenerator(bunBinary = bun).generate(logsRepo, listOf(sessionId, straySessionId))

      assertNotNull(report, "generate() should produce a report file")
      assertTrue(report.exists() && report.length() > 0, "report file should be non-empty")
      val html = report.readText()
      assertTrue(html.contains("<!doctype html>"), "should be a full HTML document")
      assertTrue(html.contains("RUN_REPORT_VIEWER"), "should embed the standalone viewer")
      assertTrue(html.contains("example"), "title is derived from the authored trail path")
      assertTrue(html.contains("\"status\":\"passed\""), "succeeded session maps to a passed badge")
      assertTrue(!html.contains(straySessionId.value), "status-less helper session should be excluded")
      assertTrue(html.contains("Open the app"), "authored YAML captured at session start is embedded")
      // The formatter-owned stream embeds rows built by the staged module; the other stays generic.
      assertTrue(html.contains("POST /2.0/pay"), "formatter-produced row label should be embedded")
      assertTrue(html.contains("formatted-by-test-sample"), "formatter-produced badge should be embedded")
      assertTrue(html.contains("screen_view"), "non-formatted stream keeps its generic events")
      // The passed session's outcome reaches the formatter (the size-budget gate)…
      assertTrue(html.contains("ctx-passed:true"), "formatter should see the passed session as passed")

      // …and --full-report-payloads presents the same passed session as not-passed, which is how
      // formatters bypass their REPORT_SIZE_BUDGET caps.
      val fullReport = RunReportGenerator(bunBinary = bun)
        .generate(logsRepo, listOf(sessionId, straySessionId), fullEventPayloads = true)
      assertNotNull(fullReport, "generate(fullEventPayloads = true) should produce a report file")
      val fullHtml = fullReport.readText()
      assertTrue(fullHtml.contains("ctx-passed:false"), "formatter should see budgets opted out")
      assertTrue(fullHtml.contains("\"status\":\"passed\""), "the session's badge still reads passed")
    } finally {
      tmp.deleteRecursively()
    }
  }

  /**
   * The linked-image contract, end to end: the same session rendered twice, once embedding its
   * screenshot and once referencing it off a base URL. What callers depend on is that the second
   * report carries the `<base><sessionId>/<file>` reference and NO base64 image payload — that's
   * what makes a many-session report small enough to serve.
   */
  @Test
  fun generate_referencesScreenshotsOffTheBaseUrl_insteadOfEmbeddingThem() {
    val bun = BunBinaryResolver.resolveBunBinary() ?: return
    val tmp = Files.createTempDirectory("rrg-imgurl-").toFile()
    try {
      val logsRepo = LogsRepo(logsDir = tmp, watchFileSystem = false)
      val sessionId = SessionId("linkedimagesession")
      val deviceId = TrailblazeDeviceId("web", TrailblazeDevicePlatform.WEB)
      logsRepo.saveLogToDisk(
        TrailblazeLog.TrailblazeSessionStatusChangeLog(
          sessionStatus = SessionStatus.Started(
            trailConfig = null,
            trailFilePath = "trails/example.trail.yaml",
            hasRecordedSteps = false,
            testMethodName = "report",
            testClassName = "RunReportGeneratorTest",
            trailblazeDeviceInfo = TrailblazeDeviceInfo(
              trailblazeDeviceId = deviceId,
              trailblazeDriverType = TrailblazeDriverType.PLAYWRIGHT_NATIVE,
              widthPixels = 1280,
              heightPixels = 720,
              classifiers = listOf(TrailblazeDevicePlatform.WEB.asTrailblazeDeviceClassifier()),
            ),
            trailblazeDeviceId = deviceId,
            rawYaml = "trail:\n  - step: Open the app",
          ),
          session = sessionId,
          timestamp = Instant.fromEpochMilliseconds(1_700_000_000_000L),
        ),
      )
      val screenshotFile = "linkedimagesession_1700000001000.png"
      logsRepo.saveLogToDisk(
        TrailblazeLog.TrailblazeSnapshotLog(
          displayName = "final_screenshot",
          screenshotFile = screenshotFile,
          viewHierarchy = ViewHierarchyTreeNode(),
          deviceWidth = 1280,
          deviceHeight = 720,
          session = sessionId,
          timestamp = Instant.fromEpochMilliseconds(1_700_000_001_000L),
        ),
      )
      logsRepo.saveLogToDisk(
        TrailblazeLog.TrailblazeSessionStatusChangeLog(
          sessionStatus = SessionStatus.Ended.Succeeded(durationMs = 5_000L),
          session = sessionId,
          timestamp = Instant.fromEpochMilliseconds(1_700_000_005_000L),
        ),
      )
      // Small enough to skip the ffmpeg recompression path, so the embedded leg is deterministic.
      File(logsRepo.getSessionDir(sessionId), screenshotFile).writeBytes(ByteArray(4_096) { 7 })

      val embedded = RunReportGenerator(bunBinary = bun).generate(logsRepo, listOf(sessionId))
      assertNotNull(embedded, "generate() should produce a report file")
      // Read before the second generate(): the output filename carries a wall-clock SECOND, so two
      // calls this close together land on the same path and the second overwrites the first.
      val embeddedHtml = embedded.readText()
      assertTrue(embeddedHtml.contains("data:image/png;base64,"), "default embeds the screenshot")

      val linked = RunReportGenerator(bunBinary = bun)
        .generate(logsRepo, listOf(sessionId), imageBaseUrl = "/static/")
      assertNotNull(linked, "generate(imageBaseUrl) should produce a report file")
      val linkedHtml = linked.readText()
      assertTrue(
        linkedHtml.contains("/static/${sessionId.value}/$screenshotFile"),
        "linked report should reference the screenshot off the base URL",
      )
      assertTrue(!linkedHtml.contains("data:image/"), "linked report should embed no image payload")
      assertTrue(linkedHtml.length < embeddedHtml.length, "linking should shrink the report")

      // CI's leg: an EMPTY base is a real base (document-relative), not "unset". This is the case a
      // regression to `isNullOrEmpty()` on either side of the Kotlin/driver boundary would silently
      // turn back into embedding, with every CI report quietly re-inflating and no test failing.
      val relative = RunReportGenerator(bunBinary = bun)
        .generate(logsRepo, listOf(sessionId), imageBaseUrl = "")
      assertNotNull(relative, "generate(imageBaseUrl = \"\") should produce a report file")
      val relativeHtml = relative.readText()
      assertTrue(
        relativeHtml.contains("\"${sessionId.value}/$screenshotFile\""),
        "an empty base should leave a document-relative reference",
      )
      assertTrue(!relativeHtml.contains("data:image/"), "an empty base must not fall back to embedding")

      // A linked report references only files it can still see. This is the invariant
      // the CI report step's ordering gate protects: delete the images before
      // generation and the report silently comes out with no screenshots at all.
      File(logsRepo.getSessionDir(sessionId), screenshotFile).delete()
      val afterDelete = RunReportGenerator(bunBinary = bun)
        .generate(logsRepo, listOf(sessionId), imageBaseUrl = "/static/")
      assertNotNull(afterDelete, "generate() should still produce a report file")
      assertTrue(
        !afterDelete.readText().contains("/static/${sessionId.value}/$screenshotFile"),
        "a screenshot missing from disk should be dropped, not referenced",
      )
    } finally {
      tmp.deleteRecursively()
    }
  }

  @Test
  fun discoverEventFormatterResources_findsFormattersAndSupportFilesInDirsAndJars() {
    val tmp = Files.createTempDirectory("rrg-fmt-").toFile()
    try {
      // Directory-shaped classpath entry (dev/test classpath), with a support file in a subdir.
      val dirRoot = File(tmp, "cp-dir")
      val fmtDir = File(dirRoot, RunReportGenerator.EVENT_FORMATTERS_RESOURCE_DIR).apply { mkdirs() }
      File(fmtDir, "dir-sample.formatter.ts").writeText("export default {}")
      File(fmtDir, "notes.txt").writeText("a support file, staged but never require()d")
      File(fmtDir, "lib").mkdirs()
      File(fmtDir, "lib/dir-helpers.ts").writeText("export const x = 1")

      // JAR-shaped classpath entry (packaged distribution). Directory entries included, matching
      // how Gradle packages resource JARs — discovery resolves the dir URL through them.
      val jarFile = File(tmp, "formatters.jar")
      java.util.jar.JarOutputStream(jarFile.outputStream()).use { jar ->
        var path = ""
        for (segment in RunReportGenerator.EVENT_FORMATTERS_RESOURCE_DIR.split('/')) {
          path += "$segment/"
          jar.putNextEntry(java.util.jar.JarEntry(path))
          jar.closeEntry()
        }
        for ((entry, body) in listOf(
          "jar-sample.formatter.js" to "module.exports = {}",
          "lib/jar-helpers.js" to "module.exports.y = 2",
          // Unsafe segments (traversal, hidden dirs) must be ignored, not staged.
          "../escape.formatter.js" to "nope",
          ".hidden/sneaky.js" to "nope",
        )) {
          jar.putNextEntry(java.util.jar.JarEntry("$path$entry"))
          jar.write(body.toByteArray())
          jar.closeEntry()
        }
      }

      val classLoader = java.net.URLClassLoader(
        arrayOf(dirRoot.toURI().toURL(), jarFile.toURI().toURL()),
        null,
      )
      val found = RunReportGenerator.discoverEventFormatterResources(classLoader)

      assertEquals(
        setOf(
          "dir-sample.formatter.ts",
          "notes.txt",
          "lib/dir-helpers.ts",
          "jar-sample.formatter.js",
          "lib/jar-helpers.js",
        ),
        found.keys,
      )
      // Every discovered URL is directly readable (the staging pass streams from it).
      found.values.forEach { url -> url.openStream().use { assertTrue(it.readBytes().isNotEmpty()) } }
    } finally {
      tmp.deleteRecursively()
    }
  }

  @Test
  fun slimViewHierarchyFields_keepsTheFieldTheRendererReadsAndDropsTheRedundantSiblings() {
    val record = buildJsonObject {
      put("type", "AgentDriverLog")
      put("timestamp", "2026-06-26T12:00:00Z")
      put("viewHierarchyFiltered", "…the one the renderer reads…")
      put("trailblazeNodeTree", "…more KB…")
      put("viewHierarchy", "…raw dump…")
      put("screenshotFile", "001.png")
    }

    val slimmed = RunReportGenerator.slimViewHierarchyFields(record) as JsonObject

    // The renderer's first-priority field survives (it feeds the UI Inspector); the redundant
    // siblings are gone; every other field byte-identical and in original order.
    assertEquals(listOf("type", "timestamp", "viewHierarchyFiltered", "screenshotFile"), slimmed.keys.toList())
    assertEquals("…the one the renderer reads…", slimmed["viewHierarchyFiltered"]?.jsonPrimitive?.content)
    assertEquals("AgentDriverLog", slimmed["type"]?.jsonPrimitive?.content)
    assertEquals("001.png", slimmed["screenshotFile"]?.jsonPrimitive?.content)
  }

  @Test
  fun slimViewHierarchyFields_followsTheRendererPriorityWhenTheFilteredFieldIsAbsent() {
    val record = buildJsonObject {
      put("trailblazeNodeTree", "…node tree…")
      put("viewHierarchy", "…raw dump…")
    }

    val slimmed = RunReportGenerator.slimViewHierarchyFields(record) as JsonObject

    assertEquals(listOf("trailblazeNodeTree"), slimmed.keys.toList())
  }

  @Test
  fun slimViewHierarchyFields_keepsTheLegacySiblingBesideAWebNodeTree() {
    // A web record's trailblazeNodeTree carries sparse fuzzy-matched bounds; its legacy
    // viewHierarchy sibling carries the dense ref-resolved bounds the UI Inspector's hit-test
    // needs. The extractor merges the two (mergeWebHierarchyBounds in run-report-extract.ts), so
    // both must survive the slim for web records — and only for web records.
    val webRecord = buildJsonObject {
      put("type", "AgentDriverLog")
      put(
        "trailblazeNodeTree",
        buildJsonObject {
          put("nodeId", 1)
          put("driverDetail", buildJsonObject { put("class", "web"); put("ariaRole", "document") })
        },
      )
      put("viewHierarchy", "…dense legacy bounds…")
      put("screenshotFile", "001.png")
    }

    val slimmed = RunReportGenerator.slimViewHierarchyFields(webRecord)

    // Both hierarchy fields survive; nothing was redundant, so the record is the same instance.
    assertTrue(slimmed === webRecord)

    // An Android accessibility record (non-web driver detail) keeps only the node tree.
    val androidRecord = buildJsonObject {
      put(
        "trailblazeNodeTree",
        buildJsonObject {
          put("nodeId", 1)
          put("driverDetail", buildJsonObject { put("class", "androidAccessibility") })
        },
      )
      put("viewHierarchy", "…raw dump…")
    }
    assertEquals(listOf("trailblazeNodeTree"), (RunReportGenerator.slimViewHierarchyFields(androidRecord) as JsonObject).keys.toList())

    // A web record where the higher-priority viewHierarchyFiltered wins keeps exactly that one —
    // the merge exception applies only when the node tree is the field the renderer reads.
    val filteredRecord = buildJsonObject {
      put("viewHierarchyFiltered", "…filtered…")
      put(
        "trailblazeNodeTree",
        buildJsonObject { put("driverDetail", buildJsonObject { put("class", "web") }) },
      )
      put("viewHierarchy", "…raw dump…")
    }
    assertEquals(listOf("viewHierarchyFiltered"), (RunReportGenerator.slimViewHierarchyFields(filteredRecord) as JsonObject).keys.toList())
  }

  @Test
  fun slimViewHierarchyFields_treatsAJsonNullFieldAsAbsentAndKeepsTheFirstPopulatedOne() {
    // The extractor reads `viewHierarchyFiltered || trailblazeNodeTree || viewHierarchy`, so a
    // JSON-null higher-priority key would have fallen through — keeping it (and deleting the
    // populated tree) would silently lose the inspector for the step.
    val record = buildJsonObject {
      put("type", "AgentDriverLog")
      put("viewHierarchyFiltered", JsonNull)
      put("trailblazeNodeTree", "…the tree the renderer would read…")
      put("viewHierarchy", "…raw dump…")
    }

    val slimmed = RunReportGenerator.slimViewHierarchyFields(record) as JsonObject

    assertEquals(listOf("type", "trailblazeNodeTree"), slimmed.keys.toList())
    assertEquals("…the tree the renderer would read…", slimmed["trailblazeNodeTree"]?.jsonPrimitive?.content)

    // All hierarchy fields null/absent → nothing usable to keep; same instance back.
    val allNull = buildJsonObject {
      put("type", "AgentDriverLog")
      put("viewHierarchyFiltered", JsonNull)
    }
    assertTrue(RunReportGenerator.slimViewHierarchyFields(allNull) === allNull)
  }

  @Test
  fun slimViewHierarchyFields_returnsRecordsWithAtMostOneHierarchyFieldUnchanged() {
    val noHierarchy = buildJsonObject {
      put("type", "TrailblazeSessionStatusChangeLog")
      put("timestamp", "2026-06-26T12:00:00Z")
    }
    // No hierarchy field present → same instance back (no reallocation).
    assertTrue(RunReportGenerator.slimViewHierarchyFields(noHierarchy) === noHierarchy)

    // Exactly one hierarchy field present → also unchanged: it's the one the renderer reads.
    val single = buildJsonObject {
      put("type", "AgentDriverLog")
      put("viewHierarchy", "…raw dump…")
    }
    assertTrue(RunReportGenerator.slimViewHierarchyFields(single) === single)
  }

  @Test
  fun dropViewHierarchyFields_removesEveryHierarchyFieldForTheProfilerPath() {
    // PerformanceAnalysisGenerator reads only timestamps/durations/metadata — even the one field
    // the run report keeps is dead payload on that bun boundary.
    val record = buildJsonObject {
      put("type", "AgentDriverLog")
      put("timestamp", "2026-06-26T12:00:00Z")
      put("viewHierarchyFiltered", "…filtered…")
      put("trailblazeNodeTree", "…tree…")
      put("viewHierarchy", "…raw…")
    }

    val dropped = RunReportGenerator.dropViewHierarchyFields(record) as JsonObject

    assertEquals(listOf("type", "timestamp"), dropped.keys.toList())

    // No hierarchy fields → same instance back (no reallocation).
    val plain = buildJsonObject { put("type", "TrailblazeLlmRequestLog") }
    assertTrue(RunReportGenerator.dropViewHierarchyFields(plain) === plain)
  }

  @Test
  fun slimViewHierarchyFields_leavesNonObjectElementsUntouched() {
    val scalar: JsonPrimitive = JsonPrimitive("not an object")
    assertTrue(RunReportGenerator.slimViewHierarchyFields(scalar) === scalar)

    val array = JsonArray(listOf(JsonPrimitive(1), JsonPrimitive(2)))
    assertTrue(RunReportGenerator.slimViewHierarchyFields(array) === array)
  }

  @Test
  fun subprocessTimeoutSeconds_keepsTheOldFloorForSmallReports() {
    assertEquals(120L, RunReportGenerator.subprocessTimeoutSeconds(0, emptyMap()))
    assertEquals(120L, RunReportGenerator.subprocessTimeoutSeconds(1, emptyMap()))
    assertEquals(120L, RunReportGenerator.subprocessTimeoutSeconds(60, emptyMap()))
  }

  @Test
  fun subprocessTimeoutSeconds_growsWithTheSessionCountPastTheFloor() {
    // A report of several hundred sessions outgrows a flat 120s; it needs room well past that.
    assertEquals(1_200L, RunReportGenerator.subprocessTimeoutSeconds(600, emptyMap()))
    assertTrue(
      RunReportGenerator.subprocessTimeoutSeconds(400, emptyMap()) <
        RunReportGenerator.subprocessTimeoutSeconds(800, emptyMap()),
    )
  }

  @Test
  fun subprocessTimeoutSeconds_anExplicitSettingWinsInEitherDirection() {
    val env = { value: String -> mapOf(RunReportGenerator.SUBPROCESS_TIMEOUT_ENV to value) }
    assertEquals(3_600L, RunReportGenerator.subprocessTimeoutSeconds(10, env("3600")))
    assertEquals(30L, RunReportGenerator.subprocessTimeoutSeconds(600, env(" 30 ")))
  }

  @Test
  fun subprocessTimeoutSeconds_ignoresAnUnusableSettingAndScalesInstead() {
    for (bad in listOf("", "  ", "abc", "0", "-5", "1.5")) {
      assertEquals(
        1_200L,
        RunReportGenerator.subprocessTimeoutSeconds(600, mapOf(RunReportGenerator.SUBPROCESS_TIMEOUT_ENV to bad)),
        "value '$bad'",
      )
    }
  }

  @Test
  fun writeInputJson_encodesTheHeaderAndEverySessionAsOneDocument() {
    val sessions = listOf(
      buildJsonObject { put("sessionDir", "/logs/a"); put("logs", JsonArray(listOf(JsonPrimitive("say \"hi\"\n")))) },
      buildJsonObject { put("sessionDir", "/logs/b"); put("logs", JsonArray(emptyList())) },
      RunReportGenerator.skipSessionJson(skipRecord()),
    )
    val header = buildJsonObject {
      put("generatedAt", "now")
      put("imageBaseUrl", "")
    }

    val out = java.io.StringWriter()
    val count = RunReportGenerator.writeInputJson(out, sessions.asSequence(), header)

    assertEquals(3, count)
    val expected = buildJsonObject {
      put("generatedAt", "now")
      put("imageBaseUrl", "")
      put("sessions", JsonArray(sessions))
    }
    assertEquals(expected, kotlinx.serialization.json.Json.parseToJsonElement(out.toString()))
  }

  @Test
  fun writeInputJson_withNoSessionsStillWritesAnEmptySessionsArray() {
    val out = java.io.StringWriter()
    val count = RunReportGenerator.writeInputJson(out, emptySequence(), buildJsonObject { put("generatedAt", "now") })

    assertEquals(0, count)
    val parsed = kotlinx.serialization.json.Json.parseToJsonElement(out.toString()).jsonObject
    assertEquals(JsonArray(emptyList()), parsed["sessions"])
    assertEquals("now", parsed["generatedAt"]!!.jsonPrimitive.content)
  }
}
