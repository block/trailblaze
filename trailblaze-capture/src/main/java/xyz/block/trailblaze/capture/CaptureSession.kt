package xyz.block.trailblaze.capture

import java.io.File
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import xyz.block.trailblaze.capture.model.CaptureArtifact
import xyz.block.trailblaze.capture.model.CaptureFilenames
import xyz.block.trailblaze.capture.model.CaptureType
import xyz.block.trailblaze.devices.TrailblazeDevicePlatform
import xyz.block.trailblaze.util.Console
import xyz.block.trailblaze.logs.model.SessionFiles

/**
 * Orchestrates multiple [CaptureStream]s for a single test session.
 *
 * Start all streams before test execution, stop all after. Artifacts are saved alongside session
 * logs.
 */
class CaptureSession internal constructor(
  private val streams: List<CaptureStream>,
  private val options: CaptureOptions,
  private val platform: TrailblazeDevicePlatform?,
  /**
   * Builds the [DeviceClockSampler] for a started session; null takes no clock readings.
   * [fromOptions] supplies one for Android.
   */
  private val clockSamplerFactory: ((sessionDir: File, deviceId: String) -> DeviceClockSampler)? =
    null,
) {

  constructor(streams: List<CaptureStream>, options: CaptureOptions) : this(streams, options, null)

  /**
   * Measures the device clock against the host's for the life of an Android capture, so readers can
   * put device-stamped records on the host timeline. See [DeviceClockSampler].
   */
  private var clockSampler: DeviceClockSampler? = null

  /**
   * Starts every stream and returns once each has started, so a caller that runs its first step
   * after this returns has every stream recording through it.
   *
   * The streams start in parallel: each one's start is its own device round trips and subprocess
   * spawn (the video recorder waits for its first picture), and none depends on another. A stream
   * whose start fails is logged and the rest still record.
   */
  fun startAll(sessionDir: File, deviceId: String, appId: String?) {
    // First, so the readings bracket every stream.
    clockSampler = clockSamplerFactory?.invoke(sessionDir, deviceId)?.also { it.start() }
    val startedAtMs = System.currentTimeMillis()
    concurrently("start") { stream ->
      try {
        Console.log("Starting ${stream.type} capture...")
        stream.start(sessionDir, deviceId, appId)
      } catch (e: Exception) {
        Console.log("Failed to start ${stream.type} capture: ${e.message}")
      }
    }
    for (stream in streams) {
      try {
        stream.confirmRecording()
      } catch (e: Exception) {
        Console.log("Failed to confirm ${stream.type} capture: ${e.message}")
      }
    }
    if (streams.isNotEmpty()) {
      Console.log("Started ${streams.joinToString { it.type.name }} capture in ${System.currentTimeMillis() - startedAtMs}ms")
    }
  }

  /** True when one of this session's video streams is recording right now. */
  fun isRecordingVideo(): Boolean =
    streams.any { (it.type == CaptureType.VIDEO || it.type == CaptureType.VIDEO_WEBM) && it.isRecording }

  /**
   * Tells every [ToolCallAwareCaptureStream] that a top-level tool is about to run / has just
   * returned. Failures are logged, never propagated: a capture must not fail a tool call.
   */
  fun onToolCall(phase: ToolCallPhase, toolName: String, traceId: String? = null) {
    for (stream in streams) {
      if (stream !is ToolCallAwareCaptureStream) continue
      try {
        stream.onToolCall(phase, toolName, traceId)
      } catch (e: Exception) {
        Console.log("Failed to sample ${stream.type} capture ${phase.name.lowercase()} $toolName: ${e.message}")
      }
    }
  }

  /**
   * Stops every stream and returns what they captured.
   *
   * @param writeMetadata whether to publish the artifacts in `capture_metadata.json` here. The
   *   default is what a session with one capture wants. A coordinator that runs several capture
   *   sessions into ONE session directory — one per device of a multi-device session — passes
   *   `false` and writes the merged list itself with [CaptureMetadata.write], because each session
   *   writing its own would leave whichever stopped last as the only one on record.
   */
  /**
   * Marks the moment the session takes the device over, when its recording started earlier (while
   * the device connected). A crash logged before it stays in the log but does not fail the run.
   */
  fun markSessionStart() {
    streams.filterIsInstance<AppScopedCaptureStream>().forEach { it.markSessionStart() }
  }

  /**
   * Tells every stream the device rebooted and the host is connected to it again. Failures are
   * logged, never propagated: a capture must not fail the step that survived the reboot.
   */
  fun onDeviceReconnected() {
    for (stream in streams) {
      try {
        stream.onDeviceReconnected()
      } catch (e: Exception) {
        Console.log("Failed to resume ${stream.type} capture after reboot: ${e.message}")
      }
    }
  }

  fun stopAll(writeMetadata: Boolean = true): List<CaptureArtifact> {
    // In parallel, as at start: each stream's stop is its own finalize (the video muxer flushing,
    // a log reader draining), and the session waits for the slowest one rather than their sum.
    val stoppedAtMs = System.currentTimeMillis()
    val stopped = concurrently("stop") { stream -> stream to stopStream(stream) }
    if (streams.isNotEmpty()) {
      Console.log("Stopped ${streams.joinToString { it.type.name }} capture in ${System.currentTimeMillis() - stoppedAtMs}ms")
    }
    // Listed in stream order, whichever finished first.
    val artifacts = mutableListOf<CaptureArtifact>()
    var appScopedDeviceLog: CaptureArtifact? = null
    var appProcessName: String? = null
    var bytesBeforeSessionStart = 0L
    for ((stream, artifact) in stopped) {
      if (artifact == null) continue
      artifacts.add(artifact)
      if (
        artifact.type == xyz.block.trailblaze.capture.model.CaptureType.LOGCAT &&
        stream is AppScopedCaptureStream &&
        (stream.isAppScoped || stream.appProcessName != null)
      ) {
        appScopedDeviceLog = artifact
        appProcessName = stream.appProcessName
        bytesBeforeSessionStart = stream.bytesBeforeSessionStart
      }
    }
    // After the streams, so the final clock read never holds up finalizing a recording.
    clockSampler?.stop()
    clockSampler = null
    // Write metadata for timeline integration
    if (artifacts.isNotEmpty()) {
      if (writeMetadata) {
        artifacts.first().file.parentFile?.let { CaptureMetadata.write(it, artifacts) }
      }
      writeCrashEvents(appScopedDeviceLog, appProcessName, bytesBeforeSessionStart)
    }
    return artifacts
  }

  /** Stops one stream: its artifact, or null when it failed or captured nothing. */
  private fun stopStream(stream: CaptureStream): CaptureArtifact? =
    try {
      Console.log("Stopping ${stream.type} capture...")
      stream.stop(options)?.let { artifact ->
        // A stream can finalize a file and still have captured nothing — the recorder's output
        // is created when it is spawned, not when the first byte arrives. Registering an empty
        // file gives the report a clip it cannot decode and ships a dead artifact in the session
        // zip, so the file goes and the artifact is never listed. The session keeps its
        // screenshots, which is what a session with no footage should show.
        if (!artifact.file.isFile || artifact.file.length() == 0L) {
          Console.log("${stream.type} captured nothing; discarding empty ${artifact.file.name}")
          artifact.file.delete()
          null
        } else {
          Console.log("${stream.type} captured: ${artifact.file.name} (${artifact.file.length() / 1024}KB)")
          artifact
        }
      }
    } catch (e: Exception) {
      Console.log("Failed to stop ${stream.type} capture: ${e.message}")
      null
    }

  /**
   * Runs [action] for every stream at once and returns when all have returned, with the results in
   * stream order. A single stream runs on the calling thread.
   *
   * An interrupt of the calling thread is passed on to every stream's thread, and this still waits
   * for them: a stop's interrupted waits are what kill its subprocesses (see the session
   * coordinator's `shutdownAll`), so returning first would leave them running.
   */
  private fun <R> concurrently(phase: String, action: (CaptureStream) -> R): List<R> {
    if (streams.size <= 1) return streams.map(action)
    val results = arrayOfNulls<Any?>(streams.size)
    val failures = arrayOfNulls<Throwable>(streams.size)
    val threads = streams.mapIndexed { index, stream ->
      Thread(
        { runCatching { action(stream) }.onSuccess { results[index] = it }.onFailure { failures[index] = it } },
        "capture-$phase-${stream.type.name.lowercase()}",
      ).apply { isDaemon = true; start() }
    }
    var interrupted = false
    for (thread in threads) {
      while (true) {
        try {
          thread.join()
          break
        } catch (e: InterruptedException) {
          if (!interrupted) threads.forEach { it.interrupt() }
          interrupted = true
        }
      }
    }
    if (interrupted) Thread.currentThread().interrupt()
    // What escaped [action] is thrown here, as it would have been had the streams run in turn.
    failures.firstOrNull { it != null }?.let { throw it }
    @Suppress("UNCHECKED_CAST")
    return results.toList() as List<R>
  }

  private fun writeCrashEvents(
    deviceLogArtifact: CaptureArtifact?,
    appProcessName: String?,
    bytesBeforeSessionStart: Long,
  ) {
    val devicePlatform = platform ?: return
    if (devicePlatform != TrailblazeDevicePlatform.ANDROID && devicePlatform != TrailblazeDevicePlatform.IOS) {
      return
    }
    val deviceLog = deviceLogArtifact?.file ?: return
    val sessionDir = deviceLog.parentFile ?: return
    xyz.block.trailblaze.capture.logcat.CrashEventArtifactWriter.write(
      sessionDir = sessionDir,
      deviceLog = deviceLog,
      platform = devicePlatform,
      appProcessName = appProcessName,
      bytesBeforeSessionStart = bytesBeforeSessionStart,
    )
  }

  companion object {
    /**
     * Creates a [CaptureSession] from [CaptureOptions], building the appropriate platform-specific
     * streams.
     *
     * @param platform The device platform, used to select the correct platform-specific
     *   capture implementation. Pass `null` for platforms that don't support capture.
     * @param iosVideoStreamOverride Replaces the default iOS video recorder
     *   ([xyz.block.trailblaze.capture.video.IosLitScreenVideoCapture], simctl, which follows the
     *   lit screen of an iPhone Duo) when non-null. An override records whatever it records: it
     *   does not follow a fold or a turn. The host module injects a baguette-stream recorder here — it can't
     *   be built in this module because it depends on host-only baguette plumbing. Ignored on
     *   non-iOS platforms and when video capture is off.
     * @param androidMemoryProbeOverride Replaces the adb-based memory probe on Android when
     *   non-null. The host module injects a probe that asks the on-device instrumentation runner
     *   first (no adb round trips) and falls back to adb — it can't be built here because the RPC
     *   client lives in the host. Ignored on non-Android platforms and when memory capture is off.
     * @param videoBasename Basename of the recording this session writes — `video` for a session's
     *   own device, `video-<name>` ([CaptureFilenames.companionVideoBasename]) for a companion
     *   device recorded into the same session directory. Honoured by the Android, iOS (simctl) and
     *   web screencast recorders; an [iosVideoStreamOverride] names its own file.
     * @param deviceLogFilename The Android logcat this session writes: `device.log`, or
     *   `device-<name>.log` ([CaptureFilenames.companionDeviceLog]) for a companion.
     * @param webPlaywrightFallback whether a web recorder that finds no live screencast for its
     *   browser falls back to Playwright's own recorder. Pass false for a browser already in use —
     *   a companion of a multi-device session: that recorder is a context-creation option, so it
     *   would rebuild the context mid-run. Without it the recorder follows the browser's screencast
     *   instead, however late the browser comes up.
     * @param sampleDeviceClock whether the session measures an Android device's clock into
     *   `session_device_clock.json` ([DeviceClockSampler]). Pass false for a companion recording,
     *   whose device the session coordinator already samples whether or not it records video. When
     *   true, an Android session is returned even with every stream off, to take those readings.
     */
    fun fromOptions(
      options: CaptureOptions,
      platform: TrailblazeDevicePlatform?,
      iosVideoStreamOverride: CaptureStream? = null,
      androidMemoryProbeOverride: xyz.block.trailblaze.capture.memory.MemoryProbe? = null,
      videoBasename: String = CaptureFilenames.VIDEO_BASENAME,
      deviceLogFilename: String = CaptureFilenames.DEVICE_LOG,
      webPlaywrightFallback: Boolean = true,
      sampleDeviceClock: Boolean = true,
    ): CaptureSession? {
      val clockSamplerFactory: ((File, String) -> DeviceClockSampler)? =
        if (sampleDeviceClock && platform == TrailblazeDevicePlatform.ANDROID) {
          { dir, deviceId -> DeviceClockSampler(dir, deviceId) }
        } else {
          null
        }
      val streams = mutableListOf<CaptureStream>()
      if (options.captureVideo) {
        when (platform) {
          TrailblazeDevicePlatform.ANDROID ->
            streams.add(xyz.block.trailblaze.capture.video.AndroidVideoCapture(basename = videoBasename))
          TrailblazeDevicePlatform.IOS ->
            streams.add(
              iosVideoStreamOverride
                ?: xyz.block.trailblaze.capture.video.IosLitScreenVideoCapture(
                  outputFileName = xyz.block.trailblaze.capture.video.RecordingFormat.preferred.filename(videoBasename),
                ),
            )
          TrailblazeDevicePlatform.WEB ->
            // Record from the live CDP screencast (Android's one-encoder model), falling back to
            // Playwright's setRecordVideoDir recorder when no screencast feed is registered for the
            // device (e.g. the report-export path) and the caller allows it.
            streams.add(
              xyz.block.trailblaze.capture.video.WebScreencastVideoCapture(
                fallback = if (webPlaywrightFallback) xyz.block.trailblaze.capture.video.PlaywrightVideoCapture() else null,
                basename = videoBasename,
              ),
            )
          else -> Unit
        }
      }
      if (options.captureLogcat && platform == TrailblazeDevicePlatform.ANDROID) {
        streams.add(xyz.block.trailblaze.capture.logcat.AndroidLogcatCapture(filename = deviceLogFilename))
      }
      if (options.captureIosLogs && platform == TrailblazeDevicePlatform.IOS) {
        streams.add(xyz.block.trailblaze.capture.logcat.IosLogCapture())
      }
      // The environment kill-switch is read here, where memory capture actually starts, so it
      // covers every route in — see [CaptureOptions.ENV_CAPTURE_MEMORY].
      val memoryOffInEnv = options.captureMemory && CaptureOptions.memoryCaptureDisabledInEnv()
      if (memoryOffInEnv) {
        Console.log("[memory-capture] off: ${CaptureOptions.ENV_CAPTURE_MEMORY} is set to a falsey value")
      }
      if (options.captureMemory && !memoryOffInEnv) {
        when (platform) {
          TrailblazeDevicePlatform.ANDROID ->
            streams.add(
              xyz.block.trailblaze.capture.memory.MemoryCapture(
                probe = androidMemoryProbeOverride ?: xyz.block.trailblaze.capture.memory.AdbMemoryProbe(),
                forceGc = options.memoryDiagnostics,
                synchronousToolSamples = options.memoryDiagnostics,
              ),
            )
          TrailblazeDevicePlatform.IOS ->
            streams.add(
              xyz.block.trailblaze.capture.memory.MemoryCapture(
                probe = xyz.block.trailblaze.capture.memory.IosSimulatorMemoryProbe(),
                synchronousToolSamples = options.memoryDiagnostics,
              ),
            )
          else -> Unit
        }
      }
      // An Android session with every stream off still measures its clock: app events are stamped
      // on the device clock whether or not anything is recorded, and need it to reach the host's.
      if (streams.isEmpty() && clockSamplerFactory == null) return null
      return CaptureSession(streams, options, platform, clockSamplerFactory)
    }
  }
}

/**
 * `capture_metadata.json`: what a session directory's capture artifacts are and the wall-clock
 * window each covers, which is how the report puts a recording on the session's clock.
 */
@Serializable
data class CaptureMetadata(val artifacts: List<ArtifactEntry>) {
  @Serializable
  data class ArtifactEntry(
    val filename: String,
    val type: String,
    val startTimestampMs: Long,
    val endTimestampMs: Long?,
    /**
     * Which named device of a multi-device session this came from (`seller`, `buyer`, …). Absent
     * or null in a single-device session and in files written before the field existed — readers
     * treat that as "the session's device", never as a particular name.
     */
    val deviceName: String? = null,
    /** The device itself (`emulator-5554`, a simulator UDID), when known. */
    val deviceId: String? = null,
  )

  companion object {
    const val FILENAME = SessionFiles.CAPTURE_METADATA_FILE_NAME

    /** Publishes [artifacts] as [sessionDir]'s `capture_metadata.json`, replacing any earlier list. */
    fun write(sessionDir: File, artifacts: List<CaptureArtifact>) {
      val metadata = CaptureMetadata(
        artifacts = artifacts.map { artifact ->
          ArtifactEntry(
            filename = artifact.file.name,
            type = artifact.type.name,
            startTimestampMs = artifact.startTimestampMs,
            endTimestampMs = artifact.endTimestampMs,
            deviceName = artifact.deviceName,
            deviceId = artifact.deviceId,
          )
        },
      )
      File(sessionDir, FILENAME).writeText(JSON.encodeToString(serializer(), metadata))
    }

    private val JSON = Json { prettyPrint = true }
  }
}
