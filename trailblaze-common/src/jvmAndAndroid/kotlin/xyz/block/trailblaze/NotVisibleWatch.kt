package xyz.block.trailblaze

import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import xyz.block.trailblaze.toolcalls.TrailblazeToolResult

/**
 * Verdict for one not-visible watch. The first sighting latches for good, so an element that
 * flashed and cleared still fails; a watch that never saw a complete capture never passes.
 */
class NotVisibleWatchLatch(private val description: String, private val startedAtMs: Long) {
  enum class Observation {
    /** The element resolved as visible (a partial capture still proves presence). */
    PRESENT,

    /** A complete capture without the element. */
    ABSENT_IN_COMPLETE_CAPTURE,

    /** No tree, or a partial one: says nothing about absence. */
    INCONCLUSIVE,
  }

  private var firstSeenAtMs: Long? = null
  private var completeCaptures = 0
  private var inconclusiveCaptures = 0

  @Synchronized
  fun observe(observation: Observation, atMs: Long) {
    when (observation) {
      Observation.PRESENT -> if (firstSeenAtMs == null) firstSeenAtMs = atMs
      Observation.ABSENT_IN_COMPLETE_CAPTURE -> completeCaptures++
      Observation.INCONCLUSIVE -> inconclusiveCaptures++
    }
  }

  /** Null when the watch passes; otherwise why it failed. */
  @Synchronized
  fun failureOrNull(): String? {
    val seenAt = firstSeenAtMs
    return when {
      seenAt != null -> "$description was visible ${seenAt - startedAtMs}ms after the watch started"
      completeCaptures == 0 ->
        "no complete capture of the screen during the watch ($inconclusiveCaptures inconclusive), " +
          "so the absence of $description was never observed"
      else -> null
    }
  }

  @Synchronized
  fun summary(): String = "$completeCaptures complete capture(s), $inconclusiveCaptures inconclusive"
}

/** One driver's way to look for the watched element. */
interface NotVisibleWatchProbe {
  /** Suspends until the screen may have changed since the last [sample]; drivers with no change signal return at once. */
  suspend fun awaitChange() {}

  suspend fun sample(): NotVisibleWatchLatch.Observation
}

/**
 * The not-visible watches armed on one agent (one device). Each samples once at start, keeps
 * sampling in the background while later steps run, and samples once more at end.
 */
class NotVisibleWatches(
  private val clock: () -> Long = System::currentTimeMillis,
  private val maxWatchMs: Long = MAX_WATCH_MS,
) {
  private class Watch(
    val latch: NotVisibleWatchLatch,
    val probe: NotVisibleWatchProbe,
    val job: Job,
    val startedAt: Long,
  )

  private val watches = ConcurrentHashMap<String, Watch>()
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

  suspend fun start(id: String, description: String, probe: NotVisibleWatchProbe): TrailblazeToolResult {
    if (watches.containsKey(id)) return error("A not-visible watch '$id' is already running.")
    val latch = NotVisibleWatchLatch(description, clock())
    record(latch, probe)
    val startedAt = clock()
    val job = scope.launch {
      while (isActive && clock() - startedAt < maxWatchMs) {
        probe.awaitChange()
        record(latch, probe)
      }
    }
    watches[id] = Watch(latch, probe, job, startedAt)
    return TrailblazeToolResult.Success(message = "Watching that $description stays not visible ('$id').")
  }

  suspend fun end(id: String): TrailblazeToolResult {
    val watch = watches.remove(id)
      ?: return error("No not-visible watch '$id' is running; start it with startNotVisibleWatch first.")
    watch.job.cancelAndJoin()
    if (clock() - watch.startedAt > maxWatchMs) {
      return error("Not-visible watch '$id' ran longer than ${maxWatchMs}ms and stopped sampling; end it sooner.")
    }
    record(watch.latch, watch.probe)
    val failure = watch.latch.failureOrNull()
      ?: return TrailblazeToolResult.Success(message = "Not-visible watch '$id' passed (${watch.latch.summary()}).")
    return error("Not-visible watch '$id' failed: $failure (${watch.latch.summary()}).")
  }

  private suspend fun record(latch: NotVisibleWatchLatch, probe: NotVisibleWatchProbe) {
    val observation = try {
      probe.sample()
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NotVisibleWatchLatch.Observation.INCONCLUSIVE
    }
    latch.observe(observation, clock())
  }

  companion object {
    /** Bounds a watch whose trail failed before ending it, so its capture loop does not outlive the session. */
    const val MAX_WATCH_MS = 10 * 60 * 1000L
  }

  private fun error(message: String) = TrailblazeToolResult.Error.ExceptionThrown(errorMessage = message)
}
