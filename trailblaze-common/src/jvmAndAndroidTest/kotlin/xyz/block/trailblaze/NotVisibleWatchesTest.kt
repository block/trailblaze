package xyz.block.trailblaze

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isInstanceOf
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import xyz.block.trailblaze.NotVisibleWatchLatch.Observation
import xyz.block.trailblaze.NotVisibleWatchLatch.Observation.ABSENT_IN_COMPLETE_CAPTURE
import xyz.block.trailblaze.NotVisibleWatchLatch.Observation.INCONCLUSIVE
import xyz.block.trailblaze.NotVisibleWatchLatch.Observation.PRESENT
import xyz.block.trailblaze.toolcalls.TrailblazeToolResult

class NotVisibleWatchesTest {

  /** Start and end each take one sample; [between] are taken in the background in order. */
  private class ScriptedProbe(
    atStart: Observation,
    between: List<Observation>,
    private val atEnd: Observation,
  ) : NotVisibleWatchProbe {
    private val samples = ArrayDeque(listOf(atStart) + between)
    val backgroundDone = Channel<Unit>(Channel.CONFLATED)

    override suspend fun awaitChange() {
      if (samples.isEmpty()) {
        backgroundDone.send(Unit)
        awaitCancellation()
      }
    }

    override suspend fun sample(): Observation = samples.removeFirstOrNull() ?: atEnd
  }

  private fun run(probe: ScriptedProbe): TrailblazeToolResult = runBlocking {
    val watches = NotVisibleWatches()
    watches.start("w", "Prompt", probe)
    withTimeout(HANG_GUARD_MS) { probe.backgroundDone.receive() }
    watches.end("w")
  }

  @Test
  fun `a clean run passes`() {
    val result = run(ScriptedProbe(ABSENT_IN_COMPLETE_CAPTURE, listOf(ABSENT_IN_COMPLETE_CAPTURE), ABSENT_IN_COMPLETE_CAPTURE))
    assertThat(result).isInstanceOf(TrailblazeToolResult.Success::class)
  }

  @Test
  fun `a flash between start and end latches and fails`() {
    val result = run(ScriptedProbe(ABSENT_IN_COMPLETE_CAPTURE, listOf(PRESENT, ABSENT_IN_COMPLETE_CAPTURE), ABSENT_IN_COMPLETE_CAPTURE))
    assertThat(result).isInstanceOf(TrailblazeToolResult.Error::class)
    assertThat((result as TrailblazeToolResult.Error).errorMessage).contains("Prompt was visible")
  }

  @Test
  fun `a watch with no complete capture never passes`() {
    val result = run(ScriptedProbe(INCONCLUSIVE, listOf(INCONCLUSIVE), INCONCLUSIVE))
    assertThat(result).isInstanceOf(TrailblazeToolResult.Error::class)
  }

  @Test
  fun `a probe that throws counts as inconclusive, not absent`(): Unit = runBlocking {
    val watches = NotVisibleWatches()
    val throwing = object : NotVisibleWatchProbe {
      override suspend fun awaitChange() = awaitCancellation()
      override suspend fun sample(): Observation = error("capture failed")
    }
    watches.start("w", "Prompt", throwing)
    assertThat(watches.end("w")).isInstanceOf(TrailblazeToolResult.Error::class)
  }

  @Test
  fun `ending an unknown id fails`(): Unit = runBlocking {
    assertThat(NotVisibleWatches().end("never-started")).isInstanceOf(TrailblazeToolResult.Error::class)
  }

  @Test
  fun `starting a running id fails`(): Unit = runBlocking {
    val watches = NotVisibleWatches()
    val idle = object : NotVisibleWatchProbe {
      override suspend fun awaitChange() = awaitCancellation()
      override suspend fun sample(): Observation = ABSENT_IN_COMPLETE_CAPTURE
    }
    watches.start("w", "Prompt", idle)
    assertThat(watches.start("w", "Prompt", idle)).isInstanceOf(TrailblazeToolResult.Error::class)
    assertThat(watches.end("w")).isInstanceOf(TrailblazeToolResult.Success::class)
  }

  @Test
  fun `a watch ended after its maximum lifetime fails`(): Unit = runBlocking {
    var now = 0L
    val watches = NotVisibleWatches(clock = { now }, maxWatchMs = 1_000)
    val idle = object : NotVisibleWatchProbe {
      override suspend fun awaitChange() = awaitCancellation()
      override suspend fun sample(): Observation = ABSENT_IN_COMPLETE_CAPTURE
    }
    watches.start("w", "Prompt", idle)
    now = 1_001
    assertThat(watches.end("w")).isInstanceOf(TrailblazeToolResult.Error::class)
  }

  private companion object {
    /** Hang containment only: the scripted background samples finish without real waiting. */
    const val HANG_GUARD_MS = 60_000L
  }
}
