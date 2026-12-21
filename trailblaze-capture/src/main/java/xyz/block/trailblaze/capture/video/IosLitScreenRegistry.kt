package xyz.block.trailblaze.capture.video

import java.util.concurrent.ConcurrentHashMap
import xyz.block.trailblaze.device.DeviceScreenChanges
import xyz.block.trailblaze.devices.TrailblazeDeviceId
import xyz.block.trailblaze.devices.TrailblazeDevicePlatform

/**
 * Which screen of a multi-screen simulator (the iPhone Duo) is lit, by the display number
 * `simctl io --display` takes: 1 for the Duo's cover, 3 for its inner screen; and when any
 * simulator's screen [turned].
 *
 * The fold code publishes it once a hinge move has lit a screen, and rotation says when it [turned];
 * [IosLitScreenVideoCapture] listens, because `simctl` records one display per simulator at a time,
 * a recording of the screen that just went dark shows nothing, and one that started before a turn
 * shows the screen sideways.
 */
object IosLitScreenRegistry {

  private val lit = ConcurrentHashMap<String, Int>()

  /** The shape of each device's last screenshot (true for landscape) and when it was taken; see [captured]. */
  private val lastShapes = ConcurrentHashMap<String, Pair<Boolean, Long>>()

  /** When each device's latest fold or turn began: a screenshot started before it shows the old screen. */
  private val changedAt = ConcurrentHashMap<String, Long>()
  private val listeners = ConcurrentHashMap<String, (ScreenChange) -> Unit>()

  /**
   * The screen with [displayId] is the one to record from now on: null for the simulator's only
   * screen, on one that has never had a screen published as lit. [cutAtMs] is the host time the
   * fold or turn began: after it the running recording shows its screen going dark or turned
   * sideways (it keeps the shape it started with), so that footage is replaced by its last frame
   * before it. Null when the change has no known start, as when a session finds a screen already lit.
   */
  data class ScreenChange(val displayId: Int?, val cutAtMs: Long? = null)
  private val deviceLocks = ConcurrentHashMap<String, Any>()

  /**
   * Records that [displayId] is lit on [deviceInstanceId], and tells listeners only when it differs
   * from the last one recorded. Listeners run on the caller's thread before this returns, one
   * publish per device at a time, so a recording has moved to the new screen before the tool that
   * moved the hinge reports back. [changedAtMs] is the host time the hinge began to move, or null
   * when unknown (see [ScreenChange.cutAtMs]).
   */
  fun observe(deviceInstanceId: String, displayId: Int, changedAtMs: Long? = null) = synchronized(deviceLocks.computeIfAbsent(deviceInstanceId) { Any() }) {
    val previous = lit.put(deviceInstanceId, displayId)
    if (previous == displayId) return@synchronized
    lastShapes.remove(deviceInstanceId)
    if (changedAtMs != null) changedAt[deviceInstanceId] = changedAtMs else changedAt.remove(deviceInstanceId)
    listeners[deviceInstanceId]?.invoke(ScreenChange(displayId, cutAtMs = changedAtMs))
  }

  /**
   * Tells listeners the screen of [deviceInstanceId] turned (portrait to landscape or back), starting
   * at host time [startedAtMs]: the lit one on a multi-screen simulator, else its only one. A `simctl`
   * recording keeps the shape it started with, so it shows a turned screen sideways; a new one
   * started after the turn is upright.
   */
  fun turned(deviceInstanceId: String, startedAtMs: Long) = synchronized(deviceLocks.computeIfAbsent(deviceInstanceId) { Any() }) {
    val displayId = lit[deviceInstanceId]
    lastShapes.remove(deviceInstanceId)
    changedAt[deviceInstanceId] = startedAtMs
    listeners[deviceInstanceId]?.invoke(ScreenChange(displayId, cutAtMs = startedAtMs))
  }

  /**
   * Notes the shape of a screenshot of [deviceInstanceId]'s lit screen ([image], PNG or JPEG) taken at host time
   * [atMs]. iOS can turn the app with no turn of the device: after a fold the cover first draws the
   * app the way the inner screen was, then turns it upright a few seconds later. A screenshot whose
   * shape differs from the last one, with no fold or turn between them, is told to listeners as a
   * turn from the last one's time, so the recording restarts upright, and as a screen change to the
   * host's drivers ([DeviceScreenChanges]), whose cached screen sizes are now the old shape. A
   * screenshot that started before the latest fold or turn, or before the last one noted, finished
   * late and shows an older screen, so it is ignored. Nothing happens on a device with no screen
   * recorded as lit, or for bytes that are neither.
   */
  fun captured(deviceInstanceId: String, image: ByteArray, atMs: Long) {
    val landscape = imageIsLandscape(image) ?: return
    synchronized(deviceLocks.computeIfAbsent(deviceInstanceId) { Any() }) {
      val displayId = lit[deviceInstanceId] ?: return
      if (atMs < (changedAt[deviceInstanceId] ?: Long.MIN_VALUE)) return
      val last = lastShapes[deviceInstanceId]
      if (last != null && atMs < last.second) return
      lastShapes[deviceInstanceId] = landscape to atMs
      if (last == null || last.first == landscape) return
      changedAt[deviceInstanceId] = last.second
      DeviceScreenChanges.signal(TrailblazeDeviceId(deviceInstanceId, TrailblazeDevicePlatform.IOS))
      listeners[deviceInstanceId]?.invoke(ScreenChange(displayId, cutAtMs = last.second))
    }
  }

  /** Whether a PNG or JPEG is wider than tall, from its header; null for any other bytes. */
  internal fun imageIsLandscape(image: ByteArray): Boolean? {
    fun u8(at: Int) = image[at].toInt() and 0xFF
    fun u16(at: Int) = (u8(at) shl 8) or u8(at + 1)
    if (image.size >= 24 && PNG_SIGNATURE.indices.all { image[it] == PNG_SIGNATURE[it] }) {
      fun u32(at: Int) = (u16(at).toLong() shl 16) or u16(at + 2).toLong()
      return u32(16) > u32(20)
    }
    if (image.size < 4 || u8(0) != 0xFF || u8(1) != 0xD8) return null
    // JPEG: walk the segments to the first start-of-frame, which holds height then width.
    var at = 2
    while (at + 9 < image.size && u8(at) == 0xFF) {
      val marker = u8(at + 1)
      if (marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC) {
        return u16(at + 7) > u16(at + 5)
      }
      at += 2 + u16(at + 2)
    }
    return null
  }

  private val PNG_SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

  /** The screen last recorded as lit on [deviceInstanceId], or null if none has been. */
  fun current(deviceInstanceId: String): Int? = lit[deviceInstanceId]

  /**
   * Calls [onChange] for every later change on [deviceInstanceId], in place of any earlier listener:
   * `simctl` records one display per simulator, so only the newest session's recording can follow
   * it, and a capture torn down without unsubscribing must not take the simulator back. Returns the
   * unsubscribe, which removes [onChange] only while it is still the listener.
   */
  fun subscribe(deviceInstanceId: String, onChange: (ScreenChange) -> Unit): () -> Unit {
    listeners[deviceInstanceId] = onChange
    return { listeners.remove(deviceInstanceId, onChange) }
  }

  /** Test seam: forget every device. */
  internal fun clear() {
    lit.clear()
    listeners.clear()
    lastShapes.clear()
    changedAt.clear()
  }
}
