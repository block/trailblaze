package xyz.block.trailblaze.capture.video

import xyz.block.trailblaze.capture.model.CaptureArtifact
import xyz.block.trailblaze.capture.CaptureOptions
import xyz.block.trailblaze.capture.CaptureStream
import xyz.block.trailblaze.capture.model.CaptureType
import xyz.block.trailblaze.util.Console
import xyz.block.trailblaze.util.SimctlCommand
import java.io.File

/**
 * The iOS session recording, kept on whichever screen of an iPhone Duo is lit, and upright on any
 * simulator after a turn.
 *
 * `simctl` records one display of a simulator at a time ("A recording is already in progress" for a
 * second), and a recording of the cover after the phone unfolds shows a dark screen. So when
 * [IosLitScreenRegistry] says another screen lit, the running recording is stopped and a new one
 * started on that screen. At [stop] the pieces are joined into the one session recording by
 * [IosVideoStitcher], which holds each piece's last frame across the gap a switch leaves, so every
 * later piece starts at its true time and the report's timeline still lines up. A piece stopped by a
 * fold or turn is cut where it began, so the frame it holds is its screen's last lit, upright one,
 * not the dark or sideways footage it recorded while the move was confirmed.
 *
 * Pieces are `simctl`'s own MP4, kept as recorded, the first one included: a switch runs inside the
 * fold or rotate tool, so it only stops one recording and starts the next. Every encode waits for
 * [stop]: a session that never switched has its one piece encoded into [format] as [IosVideoCapture]
 * would ([encode]), and one that did has the last piece's final frame held and every piece joined.
 *
 * A simulator with no screen published as lit when the session starts records its default screen
 * until a fold lights a screen or the device turns: a recording keeps the shape it started with, so
 * a turn starts a new piece too.
 *
 * @param recorder starts one piece: the file name, its format, the `--display` to record (null for
 *   the device's default screen), and what holds its last frame to its window when it stops.
 * @param stitch joins pieces into a file of the given format, within the given seconds.
 * @param holdTail runs a piece's last frame out to its window; done at [stop], for the last piece.
 * @param encode delivers a session's only piece as the given file in [format], holding its last
 *   frame to the window when asked; returns the file delivered and its format, or null.
 */
class IosLitScreenVideoCapture(
  private val format: RecordingFormat = RecordingFormat.preferred,
  private val outputFileName: String = format.canonicalFilename,
  private val recorder: (
    fileName: String,
    format: RecordingFormat,
    display: String?,
    holdToWindow: (File, Long) -> Boolean,
  ) -> CaptureStream =
    { name, fmt, display, hold -> IosVideoCapture(format = fmt, outputFileName = name, display = display, holdToWindow = hold) },
  private val stitch: (IosVideoStitchPlan.StitchPlan, File, RecordingFormat, Long) -> Boolean =
    { plan, file, fmt, timeoutSeconds ->
      IosVideoStitcher.stitch(plan, file, fmt, timeoutSeconds = timeoutSeconds, inputArgs = IosVideoCapture.SIMCTL_INPUT_ARGS)
    },
  private val holdTail: (File, Long) -> Boolean = { file, windowMs ->
    RecordingTailHold.holdToWindow(file, windowMs) { f, untilMs ->
      RecordingTailHold.holdLastFrame(f, untilMs, inputArgs = IosVideoCapture.SIMCTL_INPUT_ARGS)
    }
  },
  private val encode: (raw: File, target: File, windowMs: Long, holdTail: Boolean) -> Pair<File, RecordingFormat>? =
    { raw, target, windowMs, hold -> IosVideoCapture.deliverRecording(raw, target, windowMs, format, hold) },
  private val litScreens: IosLitScreenRegistry = IosLitScreenRegistry,
) : CaptureStream {

  override val type: CaptureType get() = format.captureType

  private val lock = Any()
  private var sessionDir: File? = null
  private var deviceId: String? = null
  private var appId: String? = null
  private var current: CaptureStream? = null
  private val pieces = mutableListOf<CaptureArtifact>()
  private var unsubscribe: (() -> Unit)? = null
  private var stopped = false

  /** Each raw piece's window, asked for when it stopped; only the last one's is held, at [stop]. */
  private val windows = mutableMapOf<String, Long>()

  /** A piece stopped by a fold or turn: the host time its footage stops showing its screen lit and upright. */
  private val cutAt = mutableMapOf<String, Long>()
  private val deferHold: (File, Long) -> Boolean = { file, windowMs ->
    synchronized(lock) { windows[file.name] = windowMs }
    true
  }

  override val isRecording: Boolean get() = synchronized(lock) { current?.isRecording == true }

  override fun start(sessionDir: File, deviceId: String, appId: String?) {
    synchronized(lock) {
      this.sessionDir = sessionDir
      this.deviceId = deviceId
      this.appId = appId
      // Subscribed before the lit screen is read: a fold or turn published while the first piece
      // starts waits for [lock], then moves the recording, instead of being missed.
      unsubscribe = litScreens.subscribe(deviceId, ::moveTo)
      // Raw like every later piece, so the first fold or turn need not wait on an encode of it.
      val lit = litScreens.current(deviceId)
      val first = recorder(pieceName(0), RecordingFormat.MP4, lit?.let(SimctlCommand::displayArg), deferHold)
      current = first
      first.start(sessionDir, deviceId, appId)
    }
  }

  override fun confirmRecording() {
    synchronized(lock) { current }?.confirmRecording()
  }

  /** Ends the running piece and starts the next on the screen the [change] names. */
  private fun moveTo(change: IosLitScreenRegistry.ScreenChange) = synchronized(lock) {
    val displayId = change.displayId
    val dir = sessionDir ?: return@synchronized
    val device = deviceId ?: return@synchronized
    if (stopped) return@synchronized
    Console.log("iOS video: ${displayId?.let { "the screen with display $it" } ?: "the screen"} of $device lit or turned; recording it from here")
    try {
      current?.stop()?.let { piece ->
        pieces += piece
        change.cutAtMs?.let { cutAt[piece.file.name] = it }
      }
    } catch (e: Exception) {
      Console.log("iOS video: stopping the last screen's recording failed: ${e.message}")
    }
    val next = recorder(pieceName(pieces.size), RecordingFormat.MP4, displayId?.let(SimctlCommand::displayArg), deferHold)
    // Tracked even if it fails to start, so [stop] still cleans it up. A recording problem never
    // fails the fold or turn that moved the screen.
    current = next
    try {
      next.start(dir, device, appId)
    } catch (e: Exception) {
      Console.log("iOS video: could not start recording ${displayId?.let { "display $it" } ?: "the screen"}: ${e.message}")
    }
  }

  override fun stop(options: CaptureOptions): CaptureArtifact? {
    unsubscribe?.invoke()
    unsubscribe = null
    val dir: File
    val recorded: List<CaptureArtifact>
    val cuts: Map<String, Long>
    val lastWindowMs: Long?
    val firstWindowMs: Long?
    synchronized(lock) {
      stopped = true
      current?.stop(options)?.let { pieces += it }
      current = null
      dir = sessionDir ?: return null
      recorded = pieces.toList()
      cuts = cutAt.toMap()
      lastWindowMs = recorded.lastOrNull()?.let { windows[it.file.name] }
      firstWindowMs = recorded.firstOrNull()?.let { windows[it.file.name] }
    }
    val last = recorded.lastOrNull() ?: return null
    if (recorded.size == 1) return encodeAlone(dir, last, lastWindowMs)
    // Only the last piece ends on its own footage; the join holds every earlier one to the next.
    if (lastWindowMs != null && !holdTail(last.file, lastWindowMs)) {
      Console.log("iOS video: ${last.file.name} could not be held to its ${lastWindowMs}ms window")
    }
    return join(dir, recorded, cuts, firstWindowMs)
  }

  /**
   * A session's only piece, encoded into [format] under the session recording's name. A piece with
   * no window asked for stopped on its own (simctl died), so its last frame is not held.
   */
  private fun encodeAlone(dir: File, piece: CaptureArtifact, windowMs: Long?): CaptureArtifact? {
    val window = windowMs ?: ((piece.endTimestampMs ?: piece.startTimestampMs) - piece.startTimestampMs)
    val (file, delivered) = encode(piece.file, File(dir, outputFileName), window, windowMs != null) ?: return null
    return piece.copy(file = file, type = delivered.captureType)
  }

  /**
   * Joins [recorded] into the session's recording, in [format]. When the join fails the session keeps
   * its first screen's recording rather than none, and every later piece stays in the session
   * directory, so what was recorded after the first fold or turn is not lost.
   */
  private fun join(dir: File, recorded: List<CaptureArtifact>, cuts: Map<String, Long>, firstWindowMs: Long?): CaptureArtifact? {
    val target = File(dir, outputFileName)
    val plan = IosVideoStitchPlan.plan(
      recorded.map { piece ->
        IosVideoStitchPlan.VideoSegment(
          file = piece.file,
          startEpochMs = piece.startTimestampMs,
          endEpochMs = piece.endTimestampMs ?: piece.startTimestampMs,
          footageEndEpochMs = cuts[piece.file.name],
        )
      },
    ) ?: return null
    // Every piece is re-encoded from full resolution, so the join takes longer the longer the session.
    val timeoutSeconds = IosVideoCapture.transcodeTimeoutSeconds(plan.overallEndEpochMs - plan.overallStartEpochMs)
    Console.log("iOS video: joining ${recorded.size} recordings, one per lit screen or turn, into ${target.name}")
    if (!stitch(plan, target, format, timeoutSeconds)) {
      Console.log(
        "iOS video: the join failed; keeping the first screen's recording, with the later screens' " +
          "recordings left beside it: ${recorded.drop(1).joinToString { it.file.name }}",
      )
      return encodeAlone(dir, recorded.first(), firstWindowMs) ?: recorded.first()
    }
    recorded.forEach { it.file.delete() }
    return CaptureArtifact(
      file = target,
      type = format.captureType,
      startTimestampMs = plan.overallStartEpochMs,
      endTimestampMs = plan.overallEndEpochMs,
    )
  }

  private fun pieceName(index: Int): String =
    "${File(outputFileName).nameWithoutExtension}.screen$index.${RecordingFormat.MP4.fileExtension}"
}
