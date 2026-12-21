package xyz.block.trailblaze.host.axe

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import xyz.block.trailblaze.api.TrailblazeNode

/**
 * Whether one simulator's screen may still be changing from the last action: the settle that action
 * left for the next read or action to pay (see [AxeDeviceManager.execute]), and the identity of the
 * screen the last settle found. One per simulator ([forSimulator]), shared by every
 * [AxeDeviceManager] on it: a one-shot MCP or CLI call builds a new manager per tool, and its
 * snapshot another, so a settle kept per manager would be dropped with the manager that owed it.
 *
 * A settle being paid stays owed to everyone but its payer until it is done ([settling]): a snapshot
 * paying it on one thread must not let the next action on another touch the screen mid-change.
 */
class ScreenSettle(private val nanoTime: () -> Long = System::nanoTime) {

  /**
   * An action's settle still owed; [lastCapture], a read taken after it, counts as the first of the
   * two. A read whose signature is [before], the screen from before the action, counts toward none:
   * the app may not have reacted yet.
   */
  internal class Owed(val label: String, val lastCapture: TrailblazeNode?, val before: List<String>?)

  private class Settled(val signature: List<String>, val atNanos: Long)

  @Volatile private var owed: Owed? = null

  /** Held while a settle is paid, so another caller waits for it instead of seeing it as done. */
  private val paying = ReentrantLock()

  /**
   * The capture the last settle found and when, or null once another action has run. A selector tap
   * whose first read still shows that screen, right after that settle, knows it is settled without a
   * second read.
   */
  @Volatile private var lastSettled: Settled? = null

  /** The signature of the latest read of this screen, whatever took it: the screen as last seen. */
  @Volatile private var lastSeen: List<String>? = null

  internal fun now(): Long = nanoTime()

  /** Remembers [signature] ([treeContentSignature]) as the screen a settle just found. */
  internal fun settledOn(signature: List<String>) {
    lastSettled = Settled(signature, nanoTime())
  }

  /** Remembers [signature] as the screen the latest read showed. */
  internal fun seen(signature: List<String>) {
    lastSeen = signature
  }

  /** The [xyz.block.trailblaze.device.DeviceScreenChanges] epoch this state was last known good in. */
  @Volatile private var epoch = 0L

  /**
   * Drops what was remembered about the screen when [currentEpoch] is not the one it was taken in:
   * the screen has changed (a rotation, a fold), so the last settle and the last read describe
   * another one. A settle still owed stays owed: it is paid against whatever the screen shows.
   */
  internal fun syncTo(currentEpoch: Long) {
    if (currentEpoch == epoch) return
    epoch = currentEpoch
    lastSettled = null
    lastSeen = null
  }

  /** The signature of the latest read, or null before the first. */
  internal fun lastSeenSignature(): List<String>? = lastSeen

  /** Forgets the last settle: something since may have changed the screen. */
  internal fun forgetSettled() {
    lastSettled = null
  }

  /** The last settle's signature when it ran within [maxAgeMillis], otherwise null. */
  internal fun recentSettledSignature(maxAgeMillis: Long): List<String>? =
    lastSettled?.takeIf { TimeUnit.NANOSECONDS.toMillis(nanoTime() - it.atNanos) <= maxAgeMillis }?.signature

  /** A settle is owed, or being paid on another thread: either way, wait in [settling] first. */
  internal val isOwed: Boolean get() = owed != null || (paying.isLocked && !paying.isHeldByCurrentThread)

  /** Records that [label] may have changed the screen; the next read or action settles first. */
  internal fun owe(label: String, lastCapture: TrailblazeNode?, before: List<String>? = null) {
    lastSettled = null
    owed = Owed(label, lastCapture, before)
  }

  /**
   * Runs [pay] with the owed settle, if any, now the caller's alone. A caller arriving while another
   * thread pays one waits for it to finish, then finds nothing owed.
   */
  internal fun <T> settling(pay: (Owed?) -> T): T {
    paying.lock()
    try {
      val claimed = owed
      owed = null
      return pay(claimed)
    } finally {
      paying.unlock()
    }
  }

  companion object {
    private val bySimulator = ConcurrentHashMap<String, ScreenSettle>()

    /** The one [ScreenSettle] for simulator [udid]. */
    fun forSimulator(udid: String): ScreenSettle = bySimulator.getOrPut(udid) { ScreenSettle() }
  }
}
