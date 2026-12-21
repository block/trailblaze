package xyz.block.trailblaze.device

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import xyz.block.trailblaze.devices.TrailblazeDeviceId

/**
 * The "this device's screen just changed" signal, per device, for tools that change the screen
 * itself: a rotation (`mobile_setOrientation`), a fold. Whatever a driver cached about the screen
 * (its size, a kept capture, a settle) may describe the old one, so the tool [signal]s and the
 * driver drops that cache the next time it acts.
 *
 * A counter, not a callback: a driver remembers the [epoch] its cache was taken in and compares it
 * on use. Nothing registers, so nothing leaks when a connection goes away, and a device that never
 * changes screen pays one map lookup.
 */
object DeviceScreenChanges {

  private val epochs = ConcurrentHashMap<TrailblazeDeviceId, AtomicLong>()

  /** The screen of [deviceId] has just changed; every cache taken before now is stale. */
  fun signal(deviceId: TrailblazeDeviceId) {
    epochs.getOrPut(deviceId) { AtomicLong() }.incrementAndGet()
  }

  /** How many times [deviceId]'s screen has been [signal]led; 0 until the first. Compare, never interpret. */
  fun epoch(deviceId: TrailblazeDeviceId): Long = epochs[deviceId]?.get() ?: 0L
}
