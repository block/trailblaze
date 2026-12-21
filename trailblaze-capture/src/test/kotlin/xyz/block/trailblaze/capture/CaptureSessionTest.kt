package xyz.block.trailblaze.capture

import java.io.File
import java.nio.file.Files
import java.util.concurrent.BrokenBarrierException
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import xyz.block.trailblaze.capture.logcat.AndroidLogcatCapture
import xyz.block.trailblaze.capture.logcat.IosLogCapture
import xyz.block.trailblaze.capture.memory.MemoryCapture
import xyz.block.trailblaze.capture.model.CaptureArtifact
import xyz.block.trailblaze.capture.model.CaptureType
import xyz.block.trailblaze.capture.video.AndroidVideoCapture
import xyz.block.trailblaze.capture.video.IosLitScreenVideoCapture
import xyz.block.trailblaze.devices.TrailblazeDevicePlatform
import xyz.block.trailblaze.events.SessionEvents
import xyz.block.trailblaze.logs.model.DeviceClockSample
import xyz.block.trailblaze.logs.model.DeviceClockSyncFile
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Verifies the cross-product of capture flags × platforms in [CaptureSession.fromOptions].
 *
 * Uses reflection to peek at the streams list since it's a private val — happy to switch to
 * an exposed test seam if this becomes a maintenance problem.
 */
class CaptureSessionTest {

  @Test
  fun `stopAll indexes a crash only after the app-scoped log stream stops`() {
    val sessionDir = Files.createTempDirectory("capture-session-test").toFile()
    try {
      val logStream = FakeLogStream()
      val session = CaptureSession(
        streams = listOf(logStream),
        options = CaptureOptions.NONE,
        platform = TrailblazeDevicePlatform.ANDROID,
      )

      session.startAll(sessionDir, "emulator-5554", "com.example.store")
      val crashEvents = File(sessionDir, "${SessionEvents.DIR_NAME}/crash.ndjson")
      assertFalse(crashEvents.exists())

      session.stopAll()

      assertTrue(logStream.stopped)
      assertTrue(crashEvents.isFile)
    } finally {
      sessionDir.deleteRecursively()
    }
  }

  @Test
  fun `stopAll ignores crash lines from an unscoped log stream that cannot name the app`() {
    val sessionDir = Files.createTempDirectory("capture-session-test").toFile()
    try {
      val session = CaptureSession(
        streams = listOf(FakeLogStream(isAppScoped = false)),
        options = CaptureOptions.NONE,
        platform = TrailblazeDevicePlatform.ANDROID,
      )

      session.startAll(sessionDir, "emulator-5554", appId = null)
      session.stopAll()

      assertFalse(File(sessionDir, "${SessionEvents.DIR_NAME}/crash.ndjson").exists())
    } finally {
      sessionDir.deleteRecursively()
    }
  }

  @Test
  fun `stopAll indexes crashes from a whole-device log stream that knows the app's process`() {
    val sessionDir = Files.createTempDirectory("capture-session-test").toFile()
    try {
      val session = CaptureSession(
        streams = listOf(FakeLogStream(isAppScoped = false, appProcessName = "com.example.store")),
        options = CaptureOptions.NONE,
        platform = TrailblazeDevicePlatform.ANDROID,
      )

      session.startAll(sessionDir, "emulator-5554", "com.example.store")
      session.stopAll()

      assertTrue(File(sessionDir, "${SessionEvents.DIR_NAME}/crash.ndjson").isFile)
    } finally {
      sessionDir.deleteRecursively()
    }
  }

  @Test
  fun `streams start together and startAll returns once every one is recording`() {
    val sessionDir = Files.createTempDirectory("capture-session-test").toFile()
    try {
      // Each start returns only once every stream is inside its own start: streams started one
      // after another would each wait out the timeout instead.
      val allStarting = CyclicBarrier(3)
      val streams = listOf(CaptureType.VIDEO, CaptureType.LOGCAT, CaptureType.MEMORY).map { type ->
        BarrierStream(type, startBarrier = allStarting)
      }
      val session = CaptureSession(streams, CaptureOptions.NONE)

      session.startAll(sessionDir, "emulator-5554", "com.example.store")

      assertTrue(streams.all { it.recording }, "every stream should be recording when startAll returns")
      assertTrue(streams.none { it.timedOut }, "the streams should have started at the same time")
    } finally {
      sessionDir.deleteRecursively()
    }
  }

  @Test
  fun `a stream another stream's start ended is recording again when startAll returns`() {
    val sessionDir = Files.createTempDirectory("capture-session-test").toFile()
    try {
      val log = EndableStream()
      // Starts last and, like a start that loses the device's connection, ends the log stream.
      val video = object : CaptureStream {
        override val type = CaptureType.VIDEO
        override fun start(sessionDir: File, deviceId: String, appId: String?) {
          while (!log.recording) Thread.sleep(5)
          log.recording = false
        }
        override fun stop(options: CaptureOptions): CaptureArtifact? = null
      }
      val session = CaptureSession(listOf(log, video), CaptureOptions.NONE)

      session.startAll(sessionDir, "emulator-5554", "com.example.store")

      assertTrue(log.recording, "the ended stream should be recording again")
    } finally {
      sessionDir.deleteRecursively()
    }
  }

  @Test
  fun `a device reconnect reaches every stream even when one fails to resume`() {
    val log = EndableStream()
    val failing = object : CaptureStream {
      override val type = CaptureType.VIDEO
      override fun start(sessionDir: File, deviceId: String, appId: String?) {}
      override fun onDeviceReconnected() = throw IllegalStateException("no stream to resume")
      override fun stop(options: CaptureOptions): CaptureArtifact? = null
    }
    // Ended with the old boot; the failing stream is first so its failure would hide the resume.
    log.recording = false
    val session = CaptureSession(listOf(failing, log), CaptureOptions.NONE)

    session.onDeviceReconnected()

    assertTrue(log.recording, "the stream the reboot ended should be recording again")
  }

  /** Records until something ends it, and starts again when told to confirm or the device reconnects. */
  private class EndableStream : CaptureStream {
    override val type = CaptureType.LOGCAT

    @Volatile var recording = false

    override fun start(sessionDir: File, deviceId: String, appId: String?) {
      recording = true
    }

    override fun confirmRecording() {
      recording = true
    }

    override fun onDeviceReconnected() {
      recording = true
    }

    override fun stop(options: CaptureOptions): CaptureArtifact? = null
  }

  @Test
  fun `streams stop together and their artifacts keep the streams' order`() {
    val sessionDir = Files.createTempDirectory("capture-session-test").toFile()
    try {
      val allStopping = CyclicBarrier(2)
      // The video finishes last, as an encoder flushing its muxer does.
      val video = BarrierStream(CaptureType.VIDEO_WEBM, stopBarrier = allStopping, stopDelayMs = 100, sessionDir = sessionDir)
      val logcat = BarrierStream(CaptureType.LOGCAT, stopBarrier = allStopping, sessionDir = sessionDir)
      val session = CaptureSession(listOf(video, logcat), CaptureOptions.NONE)
      session.startAll(sessionDir, "emulator-5554", "com.example.store")

      val artifacts = session.stopAll()

      assertTrue(video.timedOut.not() && logcat.timedOut.not(), "the streams should have stopped at the same time")
      assertEquals(listOf(CaptureType.VIDEO_WEBM, CaptureType.LOGCAT), artifacts.map { it.type })
      val metadata = File(sessionDir, "capture_metadata.json").readText()
      assertTrue(metadata.indexOf("VIDEO_WEBM") < metadata.indexOf("LOGCAT"))
    } finally {
      sessionDir.deleteRecursively()
    }
  }

  @Test
  fun `the recording is listed in capture_metadata so the report can find it`() {
    // The report reads `capture_metadata.json`, not the directory: a recording on disk that isn't
    // listed there is invisible to it.
    val sessionDir = Files.createTempDirectory("capture-session-test").toFile()
    try {
      val stream = FakeRecordingStream(sessionDir)
      val session = CaptureSession(
        streams = listOf(stream),
        options = CaptureOptions.NONE,
        platform = TrailblazeDevicePlatform.ANDROID,
      )

      session.startAll(sessionDir, "emulator-5554", "com.example.store")
      val artifacts = session.stopAll()

      assertEquals(listOf(CaptureType.VIDEO_WEBM), artifacts.map { it.type })
      val metadata = File(sessionDir, "capture_metadata.json").readText()
      assertContains(metadata, "VIDEO_WEBM")
      assertContains(metadata, "video.webm")
    } finally {
      sessionDir.deleteRecursively()
    }
  }

  @Test
  fun `a stream that captured nothing writes no capture_metadata`() {
    val sessionDir = Files.createTempDirectory("capture-session-test").toFile()
    try {
      val stream = FakeRecordingStream(sessionDir, recorded = false)
      val session = CaptureSession(
        streams = listOf(stream),
        options = CaptureOptions.NONE,
        platform = TrailblazeDevicePlatform.ANDROID,
      )

      session.startAll(sessionDir, "emulator-5554", "com.example.store")

      assertTrue(session.stopAll().isEmpty())
      assertFalse(File(sessionDir, "capture_metadata.json").exists())
    } finally {
      sessionDir.deleteRecursively()
    }
  }

  @Test
  fun `a caller that will merge the metadata itself can stop the streams without writing it`() {
    // In a multi-device session the coordinator stops every device's streams and writes ONE
    // capture_metadata.json for all of them; a per-device write here would be overwritten by, or
    // race, that merged file.
    val sessionDir = Files.createTempDirectory("capture-session-test").toFile()
    try {
      val session = CaptureSession(
        streams = listOf(FakeRecordingStream(sessionDir)),
        options = CaptureOptions.NONE,
        platform = TrailblazeDevicePlatform.ANDROID,
      )
      session.startAll(sessionDir, "emulator-5554", "com.example.store")

      val artifacts = session.stopAll(writeMetadata = false)

      assertEquals(listOf(CaptureType.VIDEO_WEBM), artifacts.map { it.type }, "the artifacts still come back to the caller")
      assertFalse(File(sessionDir, "capture_metadata.json").exists())
    } finally {
      sessionDir.deleteRecursively()
    }
  }

  @Test
  fun `capture_metadata names the device each recording came from`() {
    // The report picks the recording for a device lane by this name; without it two recordings in
    // one session are indistinguishable.
    val sessionDir = Files.createTempDirectory("capture-session-test").toFile()
    try {
      val seller = File(sessionDir, "video.webm").apply { writeBytes(ByteArray(8)) }
      val buyer = File(sessionDir, "video-buyer.webm").apply { writeBytes(ByteArray(8)) }
      CaptureMetadata.write(
        sessionDir,
        listOf(
          CaptureArtifact(seller, CaptureType.VIDEO_WEBM, 1_000, 2_000, deviceName = "seller", deviceId = "emulator-5560"),
          CaptureArtifact(buyer, CaptureType.VIDEO_WEBM, 1_100, 2_000, deviceName = "buyer", deviceId = "emulator-5562"),
        ),
      )

      val metadata = File(sessionDir, CaptureMetadata.FILENAME).readText()
      assertContains(metadata, "\"filename\": \"video-buyer.webm\"")
      assertContains(metadata, "\"deviceName\": \"buyer\"")
      assertContains(metadata, "\"deviceId\": \"emulator-5562\"")
      assertContains(metadata, "\"deviceName\": \"seller\"")
    } finally {
      sessionDir.deleteRecursively()
    }
  }

  private fun streamsOf(session: CaptureSession): List<CaptureStream> {
    val field = CaptureSession::class.java.getDeclaredField("streams").apply { isAccessible = true }
    @Suppress("UNCHECKED_CAST")
    return field.get(session) as List<CaptureStream>
  }

  // ──────────────────────────────────────────────────────────────────────────
  // captureLogcat × platform
  // ──────────────────────────────────────────────────────────────────────────

  @Test
  fun `captureLogcat true on ANDROID adds AndroidLogcatCapture`() {
    val session = CaptureSession.fromOptions(
      CaptureOptions(captureVideo = false, captureLogcat = true),
      TrailblazeDevicePlatform.ANDROID,
    )
    assertNotNull(session)
    val streams = streamsOf(session)
    assertTrue(streams.any { it is AndroidLogcatCapture })
    assertTrue(streams.none { it is IosLogCapture })
  }

  @Test
  fun `captureLogcat true on IOS does NOT add AndroidLogcatCapture`() {
    val session = CaptureSession.fromOptions(
      // Explicitly disable iOS logs and memory (both on by default) to isolate the logcat-on-iOS case.
      CaptureOptions(captureVideo = false, captureLogcat = true, captureIosLogs = false, captureMemory = false),
      TrailblazeDevicePlatform.IOS,
    )
    // captureLogcat is Android-only — on iOS with no other streams enabled, fromOptions
    // should refuse to build a session at all.
    assertNull(session)
  }

  // ──────────────────────────────────────────────────────────────────────────
  // captureIosLogs × platform
  // ──────────────────────────────────────────────────────────────────────────

  @Test
  fun `captureIosLogs true on IOS adds IosLogCapture`() {
    val session = CaptureSession.fromOptions(
      CaptureOptions(captureVideo = false, captureIosLogs = true),
      TrailblazeDevicePlatform.IOS,
    )
    assertNotNull(session)
    val streams = streamsOf(session)
    assertTrue(streams.any { it is IosLogCapture })
    assertTrue(streams.none { it is AndroidLogcatCapture })
  }

  @Test
  fun `captureIosLogs true on ANDROID does NOT add IosLogCapture`() {
    val session = CaptureSession.fromOptions(
      // Explicitly disable logcat (now on by default) to isolate the iosLogs-on-Android case.
      CaptureOptions(captureVideo = false, captureLogcat = false, captureIosLogs = true, captureMemory = false),
      TrailblazeDevicePlatform.ANDROID,
    )
    assertNotNull(session, "an Android session still measures the device clock")
    assertTrue(streamsOf(session).isEmpty())
  }

  // ──────────────────────────────────────────────────────────────────────────
  // captureMemory × platform
  // ──────────────────────────────────────────────────────────────────────────

  @Test
  fun `captureMemory true on ANDROID adds MemoryCapture`() {
    val session = CaptureSession.fromOptions(
      CaptureOptions(captureVideo = false, captureLogcat = false, captureIosLogs = false, captureMemory = true),
      TrailblazeDevicePlatform.ANDROID,
    )
    assertNotNull(session)
    assertTrue(streamsOf(session).single() is MemoryCapture)
  }

  @Test
  fun `captureMemory true on IOS adds MemoryCapture`() {
    val session = CaptureSession.fromOptions(
      CaptureOptions(captureVideo = false, captureLogcat = false, captureIosLogs = false, captureMemory = true),
      TrailblazeDevicePlatform.IOS,
    )
    assertNotNull(session)
    assertTrue(streamsOf(session).single() is MemoryCapture)
  }

  @Test
  fun `captureMemory has no stream on WEB`() {
    val session = CaptureSession.fromOptions(
      CaptureOptions(captureVideo = false, captureLogcat = false, captureIosLogs = false, captureMemory = true),
      TrailblazeDevicePlatform.WEB,
    )
    assertNull(session, "a browser has no app process to sample")
  }

  @Test
  fun `default options on ANDROID sample memory alongside logcat`() {
    val session = CaptureSession.fromOptions(CaptureOptions(), TrailblazeDevicePlatform.ANDROID)
    assertNotNull(session)
    val streams = streamsOf(session).map { it::class.simpleName!! }
    assertContains(streams, "AndroidLogcatCapture")
    assertContains(streams, "MemoryCapture")
  }

  @Test
  fun `onToolCall reaches only the streams that sample around tool calls`() {
    val aware = RecordingToolCallStream()
    val plain = object : CaptureStream {
      override val type = CaptureType.VIDEO
      override fun start(sessionDir: java.io.File, deviceId: String, appId: String?) = Unit
      override fun stop(options: CaptureOptions): CaptureArtifact? = null
    }
    val session = CaptureSession(listOf(plain, aware), CaptureOptions())
    session.onToolCall(ToolCallPhase.BEFORE, "tapOnElement", "tool-abc")
    session.onToolCall(ToolCallPhase.AFTER, "tapOnElement", "tool-abc")
    assertEquals(
      listOf("BEFORE tapOnElement tool-abc", "AFTER tapOnElement tool-abc"),
      aware.calls,
      "the dispatch's trace reaches the stream, or a row it writes cannot be joined to the tool's logs",
    )
  }

  @Test
  fun `a stream that throws on a tool call does not stop the others from hearing it`() {
    val throwing = object : CaptureStream, ToolCallAwareCaptureStream {
      override val type = CaptureType.MEMORY
      override fun start(sessionDir: java.io.File, deviceId: String, appId: String?) = Unit
      override fun stop(options: CaptureOptions): CaptureArtifact? = null
      override fun onToolCall(phase: ToolCallPhase, toolName: String, traceId: String?): Unit = error("probe exploded")
    }
    val aware = RecordingToolCallStream()
    CaptureSession(listOf(throwing, aware), CaptureOptions()).onToolCall(ToolCallPhase.BEFORE, "launchApp")
    assertEquals(listOf("BEFORE launchApp null"), aware.calls)
  }

  private class RecordingToolCallStream : CaptureStream, ToolCallAwareCaptureStream {
    val calls = mutableListOf<String>()
    override val type = CaptureType.MEMORY
    override fun start(sessionDir: java.io.File, deviceId: String, appId: String?) = Unit
    override fun stop(options: CaptureOptions): CaptureArtifact? = null
    override fun onToolCall(phase: ToolCallPhase, toolName: String, traceId: String?) {
      calls += "${phase.name} $toolName $traceId"
    }
  }

  // ──────────────────────────────────────────────────────────────────────────
  // captureVideo × platform
  // ──────────────────────────────────────────────────────────────────────────

  @Test
  fun `captureVideo true on ANDROID adds AndroidVideoCapture`() {
    val session = CaptureSession.fromOptions(
      CaptureOptions(captureVideo = true),
      TrailblazeDevicePlatform.ANDROID,
    )
    assertNotNull(session)
    val streams = streamsOf(session)
    assertTrue(streams.any { it is AndroidVideoCapture })
  }

  @Test
  fun `captureVideo true on IOS adds the recorder that follows the lit screen`() {
    val session = CaptureSession.fromOptions(
      // Disable the log streams (now on by default) so this isolates the video-on-iOS case.
      CaptureOptions(captureVideo = true, captureLogcat = false, captureIosLogs = false),
      TrailblazeDevicePlatform.IOS,
    )
    assertNotNull(session)
    assertTrue(streamsOf(session).any { it is IosLitScreenVideoCapture })
  }

  // ──────────────────────────────────────────────────────────────────────────
  // Multiple flags + WEB / null platform
  // ──────────────────────────────────────────────────────────────────────────

  @Test
  fun `Android with video plus logcat enabled produces both streams`() {
    val session = CaptureSession.fromOptions(
      CaptureOptions(captureVideo = true, captureLogcat = true),
      TrailblazeDevicePlatform.ANDROID,
    )
    assertNotNull(session)
    val streams = streamsOf(session).map { it::class.simpleName!! }
    assertContains(streams, "AndroidVideoCapture")
    assertContains(streams, "AndroidLogcatCapture")
  }

  @Test
  fun `WEB platform with captureVideo on adds the screencast video stream only`() {
    val session = CaptureSession.fromOptions(
      CaptureOptions(captureVideo = true, captureLogcat = true, captureIosLogs = true),
      TrailblazeDevicePlatform.WEB,
    )
    // logcat / iOS logs don't apply to web; only the screencast video stream is wired. It records
    // from the live CDP screencast and falls back to Playwright's setRecordVideoDir recorder when
    // no feed is registered for the device (see WebScreencastVideoCapture).
    assertNotNull(session)
    val streams = streamsOf(session).map { it::class.simpleName!! }
    assertContains(streams, "WebScreencastVideoCapture")
    kotlin.test.assertEquals(1, streams.size, "WEB only registers the screencast video stream")
  }

  @Test
  fun `WEB platform with captureVideo off skips all streams`() {
    val session = CaptureSession.fromOptions(
      CaptureOptions(captureVideo = false, captureLogcat = true, captureIosLogs = true),
      TrailblazeDevicePlatform.WEB,
    )
    assertNull(session)
  }

  @Test
  fun `null platform skips all platform-gated streams`() {
    val session = CaptureSession.fromOptions(
      CaptureOptions(captureVideo = true, captureLogcat = true),
      platform = null,
    )
    assertNull(session)
  }

  @Test
  fun `all flags off leaves an Android session that only measures the device clock`() {
    val allOff = CaptureOptions(captureVideo = false, captureLogcat = false, captureIosLogs = false, captureMemory = false)
    val session = CaptureSession.fromOptions(allOff, TrailblazeDevicePlatform.ANDROID)
    assertNotNull(session, "app events are device-stamped with every stream off, so the clock is still measured")
    assertTrue(streamsOf(session).isEmpty())
    assertNull(CaptureSession.fromOptions(allOff, TrailblazeDevicePlatform.ANDROID, sampleDeviceClock = false))
    assertNull(CaptureSession.fromOptions(allOff, TrailblazeDevicePlatform.IOS))
  }

  @Test
  fun `an empty recording is deleted and never listed as an artifact`() {
    val sessionDir = Files.createTempDirectory("capture-session-test").toFile()
    try {
      // A recorder's output file exists from the moment it is spawned, so a stream can hand back
      // a finalized-looking artifact with nothing in it. Listed, it becomes a clip the report
      // cannot decode and a dead file in the session zip.
      val session = CaptureSession(
        streams = listOf(FakeRecordingStream(sessionDir, empty = true)),
        options = CaptureOptions.NONE,
        platform = TrailblazeDevicePlatform.ANDROID,
      )

      session.startAll(sessionDir, "emulator-5554", appId = null)
      val artifacts = session.stopAll()

      assertTrue(artifacts.isEmpty(), "an empty recording is not an artifact")
      assertFalse(File(sessionDir, "video.webm").exists(), "the empty file is removed, not shipped")
      assertFalse(
        File(sessionDir, "capture_metadata.json").exists(),
        "a session whose only stream captured nothing writes no metadata",
      )
    } finally {
      sessionDir.deleteRecursively()
    }
  }

  @Test
  fun `a recording with bytes in it is listed and kept`() {
    val sessionDir = Files.createTempDirectory("capture-session-test").toFile()
    try {
      val session = CaptureSession(
        streams = listOf(FakeRecordingStream(sessionDir)),
        options = CaptureOptions.NONE,
        platform = TrailblazeDevicePlatform.ANDROID,
      )

      session.startAll(sessionDir, "emulator-5554", appId = null)
      val artifacts = session.stopAll()

      assertEquals(1, artifacts.size, "a recording that captured frames survives the empty-file guard")
      assertTrue(File(sessionDir, "video.webm").isFile)
      assertContains(File(sessionDir, "capture_metadata.json").readText(), "video.webm")
    } finally {
      sessionDir.deleteRecursively()
    }
  }

  private class FakeLogStream(
    override val isAppScoped: Boolean = true,
    override val appProcessName: String? = null,
  ) : CaptureStream, AppScopedCaptureStream {
    override val type = CaptureType.LOGCAT
    private lateinit var outputFile: File
    var stopped = false
      private set

    override fun start(sessionDir: File, deviceId: String, appId: String?) {
      outputFile = File(sessionDir, "device.log").apply {
        writeText(
          "1772846522.234  123  123 E AndroidRuntime: FATAL EXCEPTION: main\n" +
            "1772846522.234  123  123 E AndroidRuntime: Process: com.example.store, PID: 123",
        )
      }
    }

    override fun stop(options: CaptureOptions): CaptureArtifact {
      stopped = true
      return CaptureArtifact(
        file = outputFile,
        type = type,
        startTimestampMs = 1772846522234L,
        endTimestampMs = 1772846522234L,
      )
    }
  }

  /** A stream whose start and stop each wait at an optional barrier the other streams share. */
  private class BarrierStream(
    override val type: CaptureType,
    private val startBarrier: CyclicBarrier? = null,
    private val stopBarrier: CyclicBarrier? = null,
    private val stopDelayMs: Long = 0,
    private val sessionDir: File? = null,
  ) : CaptureStream {
    @Volatile var recording = false

    @Volatile var timedOut = false

    override fun start(sessionDir: File, deviceId: String, appId: String?) {
      await(startBarrier)
      recording = true
    }

    override fun stop(options: CaptureOptions): CaptureArtifact? {
      await(stopBarrier)
      Thread.sleep(stopDelayMs)
      recording = false
      val file = File(sessionDir ?: return null, "${type.name.lowercase()}.out").apply { writeText(type.name) }
      return CaptureArtifact(file = file, type = type, startTimestampMs = 1L, endTimestampMs = 2L)
    }

    private fun await(barrier: CyclicBarrier?) {
      try {
        barrier?.await(5, TimeUnit.SECONDS)
      } catch (e: TimeoutException) {
        timedOut = true
      } catch (e: BrokenBarrierException) {
        timedOut = true
      }
    }
  }

  /** A video-shaped stream that writes a WebM recording, as Android does. */
  private class FakeRecordingStream(
    sessionDir: File,
    private val recorded: Boolean = true,
    /** Finalize the file but write no bytes to it — a recorder whose device fed it nothing. */
    private val empty: Boolean = false,
  ) : CaptureStream {
    override val type = CaptureType.VIDEO
    private val webm = File(sessionDir, "video.webm")

    override fun start(sessionDir: File, deviceId: String, appId: String?) = Unit

    override fun stop(options: CaptureOptions): CaptureArtifact? {
      if (!recorded) return null
      if (empty) webm.createNewFile() else webm.writeText("webm")
      return CaptureArtifact(
        file = webm,
        type = CaptureType.VIDEO_WEBM,
        startTimestampMs = 1772846522234L,
        endTimestampMs = 1772846525234L,
      )
    }
  }

  @Test
  fun `an Android session samples the device clock for as long as it runs`() {
    val sessionDir = Files.createTempDirectory("capture-session-clock").toFile()
    try {
      val sample = DeviceClockSample(hostBeforeMs = 1_000, hostAfterMs = 1_010, deviceMs = 6_005)
      val session =
        CaptureSession(
          streams = listOf(FakeLogStream()),
          options = CaptureOptions.NONE,
          platform = TrailblazeDevicePlatform.ANDROID,
          clockSamplerFactory = { dir, deviceId ->
            DeviceClockSampler(dir, deviceId) { DeviceClock.Measurement.Measured(sample, listOf(sample)) }
          },
        )

      session.startAll(sessionDir, "emulator-5554", "com.example.store")
      session.stopAll()

      val samples = DeviceClockSyncFile.read(sessionDir)!!.track("emulator-5554")!!.samples
      assertEquals(2, samples.size, "a sample at start and one at stop")
    } finally {
      sessionDir.deleteRecursively()
    }
  }
}
