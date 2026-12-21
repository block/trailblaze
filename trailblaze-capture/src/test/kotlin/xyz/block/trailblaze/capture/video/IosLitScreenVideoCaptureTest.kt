package xyz.block.trailblaze.capture.video

import java.io.File
import java.nio.file.Files
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import xyz.block.trailblaze.capture.CaptureOptions
import xyz.block.trailblaze.capture.CaptureStream
import xyz.block.trailblaze.capture.model.CaptureArtifact
import xyz.block.trailblaze.capture.model.CaptureType
import xyz.block.trailblaze.device.DeviceScreenChanges
import xyz.block.trailblaze.devices.TrailblazeDeviceId
import xyz.block.trailblaze.devices.TrailblazeDevicePlatform

class IosLitScreenVideoCaptureTest {

  private val dir: File = Files.createTempDirectory("lit-screen-video").toFile()
  private val device = "sim-${UUID.randomUUID()}"
  private var clock = 1_000L

  /** One `simctl` recording: what it was asked to record, and a file it writes when stopped. */
  private inner class FakeRecorder(
    val fileName: String,
    val format: RecordingFormat,
    val display: String?,
    val hold: (File, Long) -> Boolean,
  ) : CaptureStream {
    override val type = format.captureType
    private var startedAt = 0L
    var stopped = false

    override fun start(sessionDir: File, deviceId: String, appId: String?) {
      onStart(this)
      startedAt = clock
    }

    override fun stop(options: CaptureOptions): CaptureArtifact {
      stopped = true
      val file = File(dir, fileName).apply { writeText("frames of $display") }
      hold(file, clock - startedAt)
      return CaptureArtifact(file, type, startTimestampMs = startedAt, endTimestampMs = clock)
    }
  }

  /** Runs as each recording starts; a test can make one fail or publish a screen change from it. */
  private var onStart: (FakeRecorder) -> Unit = {}

  private val recorders = mutableListOf<FakeRecorder>()
  private val stitched = mutableListOf<IosVideoStitchPlan.StitchPlan>()
  private val stitchTimeouts = mutableListOf<Long>()
  private var stitchSucceeds = true
  private val held = mutableListOf<String>()

  /** Each piece encoded on its own into the session's recording, and whether its tail was held. */
  private val encoded = mutableListOf<Pair<String, Boolean>>()

  private fun capture() = IosLitScreenVideoCapture(
    format = RecordingFormat.WEBM,
    recorder = { name, format, display, hold -> FakeRecorder(name, format, display, hold).also { recorders += it } },
    stitch = { plan, target, _, timeoutSeconds ->
      stitched += plan
      stitchTimeouts += timeoutSeconds
      if (stitchSucceeds) target.writeText("joined")
      stitchSucceeds
    },
    holdTail = { file, _ -> held += file.name; true },
    encode = { raw, target, _, holdTail ->
      encoded += raw.name to holdTail
      target.writeText("encoded ${raw.readText()}")
      raw.delete()
      target to RecordingFormat.WEBM
    },
  )

  @Test
  fun `a session that never changes screen is its one recording, encoded under the session's own name`() {
    val capture = capture()

    capture.start(dir, device, appId = null)
    clock = 5_000
    val artifact = assertNotNull(capture.stop())

    assertEquals(1, recorders.size)
    assertEquals(RecordingFormat.MP4, recorders.single().format, "recorded raw, encoded only at stop")
    assertEquals(null, recorders.single().display)
    assertEquals(listOf("video.screen0.mp4" to true), encoded, "its last frame is held in the same encode")
    assertEquals(File(dir, "video.webm"), artifact.file)
    assertEquals("encoded frames of null", artifact.file.readText())
    assertTrue(stitched.isEmpty())
    assertTrue(held.isEmpty())
  }

  @Test
  fun `a session starts on the screen last seen lit`() {
    IosLitScreenRegistry.observe(device, 3)

    capture().start(dir, device, appId = null)

    assertEquals("--display=3", recorders.single().display)
  }

  @Test
  fun `unfolding ends the cover's recording and records the inner screen until the session stops`() {
    IosLitScreenRegistry.observe(device, 1)
    val capture = capture()
    capture.start(dir, device, appId = null)

    clock = 3_000
    IosLitScreenRegistry.observe(device, 3, changedAtMs = 2_200)
    clock = 8_000
    val artifact = assertNotNull(capture.stop())

    assertEquals(listOf("--display=1", "--display=3"), recorders.map { it.display })
    assertEquals(listOf(RecordingFormat.MP4, RecordingFormat.MP4), recorders.map { it.format }, "no encode while the hinge moves")
    assertTrue(recorders.first().stopped, "the cover's recording stopped when the inner screen lit")
    val plan = stitched.single()
    assertEquals(listOf("video.screen0.mp4", "video.screen1.mp4"), plan.entries.map { it.file.name })
    assertEquals(2_000L, plan.entries.first().presentedDurationMs, "the cover's piece runs until the inner one starts")
    assertEquals(1_200L, plan.entries.first().footageMs, "the cover's footage ends where the hinge began to move, before it went dark")
    assertEquals(File(dir, "video.webm"), artifact.file)
    assertEquals(CaptureType.VIDEO_WEBM, artifact.type)
    assertEquals(1_000L, artifact.startTimestampMs)
    assertEquals(8_000L, artifact.endTimestampMs)
    assertFalse(File(dir, "video.screen0.mp4").exists(), "the pieces are deleted once joined")
    assertFalse(File(dir, "video.screen1.mp4").exists())
  }

  @Test
  fun `a turn of the lit screen starts a new recording of it, upright`() {
    IosLitScreenRegistry.observe(device, 3)
    val capture = capture()
    capture.start(dir, device, appId = null)

    clock = 4_000
    IosLitScreenRegistry.turned(device, startedAtMs = 3_200)
    clock = 6_000
    capture.stop()

    assertEquals(listOf("--display=3", "--display=3"), recorders.map { it.display })
    val entries = stitched.single().entries
    assertEquals(2, entries.size)
    assertEquals(2_200L, entries.first().footageMs, "the piece shows only what it recorded before the turn began")
    assertEquals(3_000L, entries.first().presentedDurationMs, "its last upright frame holds until the upright piece starts")
    assertEquals(null, entries.last().footageMs)
  }

  /** The first bytes of a [width] by [height] PNG: its signature and IHDR header. */
  private fun png(width: Int, height: Int): ByteArray {
    fun int(v: Int) = byteArrayOf((v shr 24).toByte(), (v shr 16).toByte(), (v shr 8).toByte(), v.toByte())
    return byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) +
      int(13) + "IHDR".toByteArray() + int(width) + int(height)
  }

  @Test
  fun `a screenshot that turned with no turn of the device starts a new recording from the last one`() {
    IosLitScreenRegistry.observe(device, 1)
    val capture = capture()
    capture.start(dir, device, appId = null)

    // After a fold the cover first draws the app sideways, then turns it upright by itself.
    IosLitScreenRegistry.captured(device, png(1123, 768), atMs = 2_000)
    IosLitScreenRegistry.captured(device, png(1123, 768), atMs = 3_000)
    clock = 4_000
    IosLitScreenRegistry.captured(device, png(768, 1117), atMs = 4_000)
    IosLitScreenRegistry.captured(device, png(768, 1117), atMs = 5_000)
    clock = 6_000
    capture.stop()

    assertEquals(2, recorders.size)
    val entries = stitched.single().entries
    assertEquals(2_000L, entries.first().footageMs, "the piece keeps what it recorded up to the last screenshot of its shape")
  }

  @Test
  fun `a screenshot started before a fold or turn, or before a newer one, is not taken for a turn`() {
    IosLitScreenRegistry.observe(device, 3)
    val capture = capture()
    capture.start(dir, device, appId = null)

    clock = 2_000
    IosLitScreenRegistry.observe(device, 1, changedAtMs = 2_000)
    // Started on the inner screen before the fold, finished after it.
    IosLitScreenRegistry.captured(device, png(2853, 2007), atMs = 1_900)
    IosLitScreenRegistry.captured(device, png(768, 1117), atMs = 2_500)
    // Finished after a newer capture of the same screen.
    IosLitScreenRegistry.captured(device, png(1123, 768), atMs = 2_400)
    clock = 3_000
    capture.stop()

    assertEquals(listOf("--display=3", "--display=1"), recorders.map { it.display })
  }

  @Test
  fun `a screenshot that turned by itself tells the host's drivers the screen changed`() {
    val id = TrailblazeDeviceId(device, TrailblazeDevicePlatform.IOS)
    IosLitScreenRegistry.observe(device, 1)
    IosLitScreenRegistry.captured(device, png(1123, 768), atMs = 2_000)
    val before = DeviceScreenChanges.epoch(id)
    IosLitScreenRegistry.captured(device, png(1123, 768), atMs = 3_000)
    assertEquals(before, DeviceScreenChanges.epoch(id), "the same shape is no change")
    IosLitScreenRegistry.captured(device, png(768, 1117), atMs = 4_000)
    assertEquals(before + 1, DeviceScreenChanges.epoch(id))
  }

  @Test
  fun `a screenshot after a turn or a fold is the new shape, not another turn`() {
    IosLitScreenRegistry.observe(device, 3)
    val capture = capture()
    capture.start(dir, device, appId = null)

    IosLitScreenRegistry.captured(device, png(2853, 2007), atMs = 1_500)
    clock = 2_000
    IosLitScreenRegistry.turned(device, startedAtMs = 1_800)
    IosLitScreenRegistry.captured(device, png(2007, 2853), atMs = 2_500)
    clock = 3_000
    IosLitScreenRegistry.observe(device, 1, changedAtMs = 2_800)
    IosLitScreenRegistry.captured(device, png(1123, 768), atMs = 3_500)
    clock = 4_000
    capture.stop()

    assertEquals(listOf("--display=3", "--display=3", "--display=1"), recorders.map { it.display })
  }

  @Test
  fun `the shape of a screenshot is read from a PNG or JPEG header`() {
    assertEquals(true, IosLitScreenRegistry.imageIsLandscape(png(1123, 768)))
    assertEquals(false, IosLitScreenRegistry.imageIsLandscape(png(768, 1117)))
    // A JPEG: start of image, one APP0 segment, then a baseline frame of 768 high by 1123 wide.
    val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0, 4, 0, 0) +
      byteArrayOf(0xFF.toByte(), 0xC0.toByte(), 0, 17, 8, 0x03, 0x00, 0x04, 0x63, 3)
    assertEquals(true, IosLitScreenRegistry.imageIsLandscape(jpeg))
    assertEquals(null, IosLitScreenRegistry.imageIsLandscape("not an image".toByteArray()))
  }

  @Test
  fun `a turn of a simulator with one screen starts a new recording of it, upright, and joins the two`() {
    val capture = capture()
    capture.start(dir, device, appId = null)

    clock = 4_000
    IosLitScreenRegistry.turned(device, startedAtMs = 3_200)
    assertTrue(encoded.isEmpty() && held.isEmpty(), "the turn only swaps recordings; nothing is encoded until the session stops")
    clock = 6_000
    val artifact = assertNotNull(capture.stop())

    assertEquals(listOf("video.screen0.mp4", "video.screen1.mp4"), recorders.map { it.fileName })
    assertEquals(listOf(RecordingFormat.MP4, RecordingFormat.MP4), recorders.map { it.format })
    assertEquals(listOf(null, null), recorders.map { it.display }, "a simulator with one screen is recorded without --display")
    val entries = stitched.single().entries
    assertEquals(listOf("video.screen0.mp4", "video.screen1.mp4"), entries.map { it.file.name })
    assertEquals(2_200L, entries.first().footageMs, "the piece shows only what it recorded before the turn began")
    assertEquals(File(dir, "video.webm"), artifact.file)
  }

  @Test
  fun `the same screen lit again starts no new recording`() {
    IosLitScreenRegistry.observe(device, 1)
    val capture = capture()
    capture.start(dir, device, appId = null)

    IosLitScreenRegistry.observe(device, 1)
    capture.stop()

    assertEquals(1, recorders.size)
  }

  @Test
  fun `a join that fails keeps the first screen's recording, and the later screens' beside it`() {
    stitchSucceeds = false
    val capture = capture()
    capture.start(dir, device, appId = null)
    IosLitScreenRegistry.observe(device, 3)

    val artifact = assertNotNull(capture.stop())

    assertEquals(File(dir, "video.webm"), artifact.file)
    assertEquals("encoded frames of null", artifact.file.readText(), "the first screen's recording, encoded on its own")
    assertTrue(File(dir, "video.screen1.mp4").exists(), "what was recorded after the fold is not lost")
  }

  @Test
  fun `a screen that lights after the session stopped is not recorded`() {
    val capture = capture()
    capture.start(dir, device, appId = null)
    capture.stop()

    IosLitScreenRegistry.observe(device, 3)

    assertEquals(1, recorders.size)
  }

  @Test
  fun `only the last screen's recording is held to its end, after the session stops`() {
    IosLitScreenRegistry.observe(device, 1)
    val capture = capture()
    capture.start(dir, device, appId = null)
    IosLitScreenRegistry.observe(device, 3)
    assertTrue(held.isEmpty(), "nothing is encoded while the hinge moves")

    capture.stop()

    assertEquals(listOf("video.screen1.mp4"), held, "the join holds every earlier piece to the next")
  }

  @Test
  fun `the join may run longer the longer the session`() {
    IosLitScreenRegistry.observe(device, 1)
    val capture = capture()
    capture.start(dir, device, appId = null)
    clock = 2_000
    IosLitScreenRegistry.observe(device, 3)
    clock = 601_000
    capture.stop()

    assertEquals(IosVideoCapture.transcodeTimeoutSeconds(600_000), stitchTimeouts.single())
    assertTrue(stitchTimeouts.single() > 120, "past the fixed two-segment cap")
  }

  @Test
  fun `a screen that lights while the first recording starts is still followed`() {
    IosLitScreenRegistry.observe(device, 1)
    var publisher: Thread? = null
    onStart = { _ ->
      if (publisher == null) {
        publisher = Thread { IosLitScreenRegistry.observe(device, 3) }.apply { start() }
        Thread.sleep(100) // the publisher now waits for this start to finish
      }
    }
    val capture = capture()

    capture.start(dir, device, appId = null)
    publisher!!.join()
    capture.stop()

    assertEquals(listOf("--display=1", "--display=3"), recorders.map { it.display })
  }

  @Test
  fun `a capture never stopped gives the simulator up to the next session's`() {
    IosLitScreenRegistry.observe(device, 1)
    capture().start(dir, device, appId = null) // torn down without stop()
    val leaked = recorders.toList()
    val next = capture()
    next.start(dir, device, appId = null)

    IosLitScreenRegistry.observe(device, 3)
    next.stop()

    assertFalse(leaked.single().stopped, "the dead session no longer follows the screen")
    assertEquals(listOf("--display=1", "--display=1", "--display=3"), recorders.map { it.display })
  }

  @Test
  fun `a recording that cannot start does not fail the fold, and the session keeps what it has`() {
    IosLitScreenRegistry.observe(device, 1)
    val capture = capture()
    capture.start(dir, device, appId = null)
    onStart = { error("No space left on device") }

    IosLitScreenRegistry.observe(device, 3)

    assertNotNull(capture.stop())
    assertTrue(recorders.last().stopped, "the piece that failed to start is still stopped")
  }
}
