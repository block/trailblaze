package xyz.block.trailblaze.capture.video

import java.io.File
import xyz.block.trailblaze.capture.CaptureOptions
import xyz.block.trailblaze.capture.CaptureStream
import xyz.block.trailblaze.capture.model.CaptureArtifact
import xyz.block.trailblaze.capture.model.CaptureFilenames
import xyz.block.trailblaze.capture.model.CaptureType
import xyz.block.trailblaze.devices.TrailblazeDeviceId
import xyz.block.trailblaze.devices.TrailblazeDevicePlatform
import xyz.block.trailblaze.util.AndroidHostAdbUtils
import xyz.block.trailblaze.util.Console

/**
 * Records the device screen by attaching a [WallClockMuxConsumer] to the shared per-device
 * [H264Tee].
 *
 * The tee owns a single screen stream per device — the bundled scrcpy server, or `adb exec-out
 * screenrecord --output-format=h264` where scrcpy cannot run (see [AndroidScreenProducerFactory]) —
 * shared with whatever else (e.g. the live `/devices` viewer) is also watching the device. This
 * avoids the encoder contention that two concurrent encoders would cause on most Android devices.
 *
 * ### What it writes
 * The session recording in the process-wide [RecordingFormat]: `video.webm`, a VP9 WebM encoded
 * **live** as the frames arrive, so it is complete the moment the session stops and the HTML report
 * can embed and play it as the session's timeline. It is the session's only video artifact. On a
 * host whose ffmpeg has no VP9 encoder the recording is `video.mp4` instead (`-c copy`, no encode);
 * the report plays that too.
 *
 * ### Why the live mux (vs [MuxToMp4Consumer])
 * The old [MuxToMp4Consumer] wrote the raw H.264 to `.h264` segments and `-c copy`-concatenated them
 * at stop; the resulting mp4 got synthetic constant-rate PTS (ffmpeg's default 25fps) that a later
 * pass had to *guess back* into wall-clock by spreading frames uniformly. Uniform spreading is wrong
 * whenever the real screen activity isn't uniform (idle stretches, bursts of taps), so the report's
 * Timeline showed frames that didn't match the step at a given timestamp.
 *
 * [WallClockMuxConsumer] instead gives every frame a real time as it is recorded. From scrcpy that
 * is the time the **device** drew it, which scrcpy reports per frame. `screenrecord` reports none,
 * so its frames are stamped with the host clock on arrival — the same technique the iOS baguette
 * capture uses — and land as late as the encode and the adb hop made them.
 *
 * ### Clock alignment
 * The recording window is **host**-clock epochs: arrival times for `screenrecord`, and for scrcpy the
 * device times moved onto the host clock by the smallest arrival delay seen (see
 * [DeviceTimedFlvMuxer]). An Android session mixes clocks — host-stamped runner logs beside
 * device-stamped tool logs, and the device's clock can sit seconds off on an emulator — so every
 * consumer that places an event on the recording (the HTML report, the desktop app) first puts the
 * whole session on the host clock via `normalizedToHostClock`, which derives each device's offset
 * from the `hostReceivedAt` ingestion anchors. The event's epoch and the window it is placed against
 * are therefore both host-clock. (The report maps an event onto the recording by SCALING clip time
 * onto that window — `videoClipTimeAt`, duration/window — not by subtracting its start.)
 *
 * ### How closely the recording tracks the screen
 * With scrcpy, frame spacing is the device's own, so a loaded host no longer drags frames later
 * than the taps that caused them; what remains is the smallest delay any frame had, a constant a
 * few ms to tens of ms. With `screenrecord`, a frame stamped at host time `T` shows the screen as it
 * was 60–100 ms earlier on an idle machine, and up to a second earlier under CI load.
 *
 * ### Turns and folds
 * The recording keeps one frame for the whole session: the display's shape when it starts (for
 * `screenrecord`, which reports no shape, the size it was asked for). When the display changes
 * shape mid-session — a `mobile_setOrientation` turn, a fold — scrcpy restarts its encoder at the new shape, and the [RecordingFormat.WEBM]
 * encode letterboxes every picture onto that frame, so a landscape stretch plays upright with
 * black bars. `screenrecord` does the same fit on the device, inside its fixed-size output. The
 * frame is chosen up front, not by which shape was on screen longest (as [IosVideoStitcher] does),
 * because the WebM is written live and complete at stop; re-encoding it afterwards would cost the
 * session a full pass. [RecordingFormat.MP4] copies the stream and cannot fit it, so there scrcpy
 * stays locked to the session's starting orientation (see [AdbScrcpyProducerFactory]).
 *
 * ### Limitations
 *  - Some images have no `screenrecord` binary at all, and some emulator / GPU configurations
 *    refuse it outright. Without the binary ([AndroidScreenrecordSupport]) the session still
 *    streams from scrcpy when it can, and is handed to [AndroidScreencapVideoCapture] when it
 *    cannot. A refusing encoder is not distinguished here — the mux just reports no bytes captured
 *    and the empty file is discarded.
 *  - The device's AVC encoder is assumed to emit monotonic DTS (no B-frames), which both mux
 *    outputs require; this holds for scrcpy and stock `screenrecord` but is worth validating on
 *    unusual OEM encoders.
 */
class AndroidVideoCapture(
  /**
   * Test seam: builds the mux the recording is written through. Swapping in a fake exercises the
   * start/stop routing — and the clock the artifact window is on — with no ffmpeg and no device.
   */
  private val muxFactory: (
    outputFile: File,
    tee: H264Tee,
    output: WallClockMuxConsumer.Output,
  ) -> WallClockVideoMux = { outputFile, tee, output -> WallClockMuxConsumer(outputFile, tee, output) },
  /**
   * Basename of the recording written into the session directory: `video` for the session's own
   * device, `video-<name>` for a companion in a multi-device session, so two displays recorded into
   * one session directory do not write over each other.
   */
  private val basename: String = CaptureFilenames.VIDEO_BASENAME,
  /** Records the session when the device's firmware has no `screenrecord` to stream from. */
  private val fallback: CaptureStream = AndroidScreencapVideoCapture(basename = basename),
  /** Test seam: whether this device can stream its screen at all. */
  private val screenrecordAvailable: (TrailblazeDeviceId) -> Boolean = {
    AndroidScreenrecordSupport.isAvailable(it)
  },
  /** Test seam: the host clock the stop request is read from. */
  private val nowMs: () -> Long = System::currentTimeMillis,
  /** Test seam: holds a recording's last frame out to a clip time; see [RecordingTailHold]. */
  private val holdLastFrame: (File, Long) -> Boolean = { file, untilMs -> RecordingTailHold.holdLastFrame(file, untilMs) },
  /** How long a started stream may go without a picture before the session is recorded by [fallback]. */
  private val firstPictureTimeoutMs: Long = FIRST_PICTURE_TIMEOUT_MS,
  /**
   * How many sessions in a row each device has streamed no picture. Shared across sessions for the
   * life of the process: from [PICTURELESS_AFTER_SESSIONS] on, a session skips the
   * [firstPictureTimeoutMs] wait and goes straight to [fallback]. One session is not enough: its
   * start can meet the device or adb briefly unavailable (it can run while the device connects),
   * and a device judged on that would record from screenshots until the daemon restarts. A session
   * that gets a picture starts the count again.
   */
  private val picturelessDevices: MutableMap<String, Int> = PICTURELESS_DEVICES,
) : CaptureStream {

  override val type: CaptureType get() = format.captureType

  private var sessionDir: File? = null
  private var deviceId: String? = null
  private var mux: WallClockVideoMux? = null
  /** The screen stream [mux] reads, held so a device reboot can restart it; see [onDeviceReconnected]. */
  private var tee: H264Tee? = null
  private var format: RecordingFormat = RecordingFormat.MP4

  /** True when nothing could stream the device and [fallback] owns this session's recording. */
  private var usingFallback = false

  override fun start(sessionDir: File, deviceId: String, appId: String?) {
    this.sessionDir = sessionDir
    this.deviceId = deviceId

    val trailblazeDeviceId = TrailblazeDeviceId(deviceId, TrailblazeDevicePlatform.ANDROID)

    // Query actual device dimensions for accurate recording size. Scales to ~720p on the
    // short side while preserving aspect ratio so tablets, foldables, and non-16:9 devices
    // record correctly.
    val dims = getDeviceDisplaySize(deviceId)
    val videoSize = if (dims != null) {
      scaleToRecordingSize(dims.first, dims.second)
    } else {
      VIDEO_SIZE_FALLBACK
    }
    format = RecordingFormat.preferred
    Console.log(
      "Android video recording: deviceSize=${dims ?: "unknown"}, videoSize=$videoSize, " +
        "format=$format",
    )

    if ((picturelessDevices[deviceId] ?: 0) >= PICTURELESS_AFTER_SESSIONS) {
      Console.log("[AndroidVideoCapture] $deviceId streamed no picture earlier; recording from screenshots")
      usingFallback = true
      fallback.start(sessionDir, deviceId, appId)
      return
    }

    val tee = H264Tee.forDevice(trailblazeDeviceId, videoSize = videoSize, bitRate = BIT_RATE)
    // The size the tee asked for. Once attached, the mux swaps in the size scrcpy actually streams
    // at, which differs when the display is already turned; `screenrecord` reports none and fits
    // its pictures into this size on the device.
    val canvas = VideoFrameSize.parseWxH(tee.videoSize)
    val streaming = muxFactory(File(sessionDir, format.filename(basename)), tee, format.liveMuxOutput(canvas))
    try {
      streaming.start()
    } catch (e: Exception) {
      if (screenrecordAvailable(trailblazeDeviceId)) throw e
      // Neither scrcpy nor screenrecord can stream this device. Sampling screenshots is slower and
      // coarser, but it produces the same artifact, so the session is recorded rather than left
      // without footage.
      Console.log("[AndroidVideoCapture] cannot stream $deviceId (${e.message}); recording from screenshots")
      usingFallback = true
      fallback.start(sessionDir, deviceId, appId)
      return
    }
    val gotPicture = try {
      awaitFirstPicture(streaming)
    } catch (e: InterruptedException) {
      // The mux is not stored until the wait ends, so stop() could never reach it: stop it here,
      // or its ffmpeg and tee subscription outlive the session.
      runCatching { streaming.stop() }
      Thread.currentThread().interrupt()
      throw e
    }
    if (!gotPicture) {
      // The stream started but carries no pictures — measured on a vendor arm64 emulator
      // image, whose only H.264 encoder fails to configure: the stream connects, pictures never
      // come, and the session would end with no recording at all. Screenshots still work there.
      picturelessDevices.merge(deviceId, 1, Int::plus)
      Console.log(
        "[AndroidVideoCapture] $deviceId streamed no picture within ${firstPictureTimeoutMs}ms; " +
          "recording from screenshots",
      )
      runCatching { streaming.stop() }
      // The fallback writes the same filename; clear the stream's header-only file out of its way.
      File(sessionDir, format.filename(basename)).delete()
      usingFallback = true
      fallback.start(sessionDir, deviceId, appId)
      return
    }
    picturelessDevices.remove(deviceId)
    mux = streaming
    this.tee = tee
  }

  /**
   * The device's screen stream died with the old boot. Its tee respawns the producer on its own
   * while the device is down, but gives up on a device nothing can stream (scrcpy failing while
   * adb is offline, no `screenrecord` to fall back to), and the recording would end there. Now the
   * device is back, let the tee start the stream again; see [H264Tee.onDeviceReconnected].
   */
  override fun onDeviceReconnected() {
    if (usingFallback) fallback.onDeviceReconnected() else tee?.onDeviceReconnected()
  }

  private fun awaitFirstPicture(streaming: WallClockVideoMux): Boolean {
    val deadline = nowMs() + firstPictureTimeoutMs
    while (!streaming.hasPicture()) {
      if (nowMs() >= deadline) return false
      Thread.sleep(FIRST_PICTURE_POLL_MS)
    }
    return true
  }

  override fun stop(options: CaptureOptions): CaptureArtifact? {
    if (usingFallback) return fallback.stop(options)
    val dir = sessionDir ?: return null
    val m = mux ?: return null
    mux = null
    tee = null
    // Read before the drain: the session ends here, not when ffmpeg finishes finalizing.
    val stopRequestedAtMs = nowMs()

    // Draining + finalizing the file happens inside stop(); the returned MuxResult carries the
    // host-clock epoch of the actual first and last frames written — a truer recording window
    // than a "stop was called at" timestamp.
    val result = m.stop()
    if (result == null) {
      Console.log("[AndroidVideoCapture] no video captured in ${dir.absolutePath}")
      // ffmpeg creates its output the moment it is spawned, so a device that fed the pipe nothing
      // leaves a zero-byte `video.webm` in the session directory. Nothing registers it — the
      // artifact list, and so `capture_metadata.json`, skip it — but it still ships inside the
      // session's log zip, where it reads as a recording that will not play. Measured on an
      // OEM image that ships no `screenrecord` binary: the shell's "not found" lands on
      // STDOUT, inside the H.264 pipe, and the command still exits 0 — nothing upstream notices.
      deleteEmptyRecording(File(dir, format.filename(basename)))
      return null
    }
    val videoFile = result.file

    // Host-clock epochs, straight from the mux — the clock every reader of this window has already
    // normalized the session's logs onto. See "Clock alignment" in the class doc.
    val startTimestampMs = result.firstFrameEpochMs
    var endTimestampMs = result.lastFrameEpochMs

    // screenrecord sends nothing while the screen is still, so a session that ends on a still
    // screen stops its file at the last change — seconds or minutes before the session did, and the
    // report then has no footage for any step after it. Hold the last frame out to the stop so the
    // file and its window cover the whole session.
    // Only while the feed is alive, though: a feed that died (screenrecord or adb gone — the crash
    // and ANR runs) also stops at its last frame, and holding it would show a healthy screen for
    // the failure. Its file ends where the evidence ends, and the report falls back to screenshots.
    if (stopRequestedAtMs - endTimestampMs >= RecordingTailHold.MIN_HOLD_MS) {
      if (!result.feedAlive) {
        Console.log("[AndroidVideoCapture] feed died before stop; not holding ${videoFile.name}'s last frame")
      } else if (holdLastFrame(videoFile, stopRequestedAtMs - startTimestampMs)) {
        endTimestampMs = stopRequestedAtMs
      }
    }

    return CaptureArtifact(
      file = videoFile,
      type = format.captureType,
      startTimestampMs = startTimestampMs,
      endTimestampMs = endTimestampMs,
    )
  }

  /** Removes a recording file that exists but holds nothing, so no reader mistakes it for footage. */
  private fun deleteEmptyRecording(recording: File) {
    if (!recording.isFile || recording.length() > 0L) return
    if (recording.delete()) {
      Console.log("[AndroidVideoCapture] removed empty ${recording.name}")
    }
  }

  /**
   * Queries the Android device's current display size via `adb shell wm size`. Returns
   * (width, height) reflecting the current orientation, or null if the query fails.
   *
   * On a connection of its own: capture can start while instrumentation connects, and a transport
   * failure on the shared client would close it, taking the instrumentation with it.
   */
  private fun getDeviceDisplaySize(deviceId: String): Pair<Int, Int>? {
    return try {
      val output = AndroidHostAdbUtils.execAdbShellCommandOnOwnConnection(
        deviceId = TrailblazeDeviceId(deviceId, TrailblazeDevicePlatform.ANDROID),
        args = listOf("wm", "size"),
        timeoutMs = DISPLAY_SIZE_TIMEOUT_MS,
      )?.trim() ?: return null
      // Output format: "Physical size: 1080x1920" or "Override size: ..."
      // Use the last line (override takes precedence if present)
      val lastLine = output.lines().lastOrNull { it.contains("size:") } ?: return null
      val match = Regex("(\\d+)x(\\d+)").find(lastLine) ?: return null
      val w = match.groupValues[1].toIntOrNull() ?: return null
      val h = match.groupValues[2].toIntOrNull() ?: return null
      Pair(w, h)
    } catch (_: Exception) {
      null
    }
  }

  companion object {
    /** Fallback when we can't query the device's display size. */
    private const val VIDEO_SIZE_FALLBACK = "720x1280"
    private const val DISPLAY_SIZE_TIMEOUT_MS = 5_000L
    /** Target for the short side when scaling down for recording. */
    private const val TARGET_SHORT_SIDE = 720
    private const val BIT_RATE = "4000000" // 4 Mbps

    /**
     * A healthy device sends its first picture as soon as the stream starts — scrcpy and
     * `screenrecord` both encode the current screen at once, still or not — so this only has to
     * outlast a loaded CI host.
     */
    const val FIRST_PICTURE_TIMEOUT_MS = 10_000L
    private const val FIRST_PICTURE_POLL_MS = 100L

    /** See the `picturelessDevices` constructor parameter. */
    private val PICTURELESS_DEVICES: MutableMap<String, Int> = java.util.concurrent.ConcurrentHashMap()

    /** Sessions in a row with no picture before a device's later sessions skip the wait. */
    internal const val PICTURELESS_AFTER_SESSIONS = 2

    /**
     * Scales the device's real display dimensions down so the short side is ~[TARGET_SHORT_SIDE]px.
     * Preserves the device's actual aspect ratio. Both dimensions are rounded to even numbers
     * (required by most video codecs). If the device is already at or below target, uses the
     * original dimensions.
     */
    fun scaleToRecordingSize(deviceWidth: Int, deviceHeight: Int): String {
      val shortSide = minOf(deviceWidth, deviceHeight)
      if (shortSide <= TARGET_SHORT_SIDE) return "${deviceWidth}x${deviceHeight}"
      val scale = TARGET_SHORT_SIDE.toDouble() / shortSide
      val w = (deviceWidth * scale).toInt().let { it - it % 2 } // round to even
      val h = (deviceHeight * scale).toInt().let { it - it % 2 }
      return "${w}x${h}"
    }
  }
}
