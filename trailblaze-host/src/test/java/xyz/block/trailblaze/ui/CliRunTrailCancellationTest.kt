package xyz.block.trailblaze.ui

import assertk.assertThat
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import java.util.concurrent.CountDownLatch
import kotlin.test.Test
import kotlin.test.assertSame
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import xyz.block.trailblaze.logs.server.endpoints.CliRunFinalizationFailure
import xyz.block.trailblaze.logs.server.endpoints.CliRunResponse

/**
 * A daemon run blocks its handler on a latch while the trail runs in the device's own scope, so
 * cancelling the run has to reach across to the trail. These tests model that shape: a trail
 * launched in a separate scope, and a handler blocked waiting for it.
 */
class CliRunTrailCancellationTest {

  private val deviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

  @Test
  fun `cancelling the run cancels the trail it is waiting on`() = runBlocking {
    val trailStarted = CountDownLatch(1)
    lateinit var trail: Job

    val handler = launch(Dispatchers.IO) {
      awaitCliTrailExecution(traceLevel = null) { executionFinished ->
        trail = deviceScope.launch { awaitCancellation() }
        trail.invokeOnCompletion { executionFinished() }
        trailStarted.countDown()
        trail
      }
    }
    trailStarted.await()

    // Hang guard only: without the interruptible wait, this cancel never returns.
    withTimeout(HANG_GUARD_MS) { handler.cancelAndJoin() }

    assertThat(trail.isCancelled).isTrue()
    deviceScope.coroutineContext[Job]!!.cancel()
  }

  @Test
  fun `a cancelled run ends only once its trail has let go`() = runBlocking {
    val trailStarted = CountDownLatch(1)
    val trailEnded = CountDownLatch(1)
    lateinit var trail: Job

    val handler = launch(Dispatchers.IO) {
      awaitCliTrailExecution(traceLevel = null) { executionFinished ->
        trail = deviceScope.launch(start = CoroutineStart.UNDISPATCHED) {
          try {
            awaitCancellation()
          } finally {
            // Cleanup that outlasts the cancel: a driver closing, capture finalizing.
            withContext(NonCancellable) { delay(300) }
            trailEnded.countDown()
          }
        }
        trail.invokeOnCompletion { executionFinished() }
        trailStarted.countDown()
        trail
      }
    }
    trailStarted.await()

    withTimeout(HANG_GUARD_MS) { handler.cancelAndJoin() }

    assertThat(trail.isCompleted).isTrue()
    assertThat(trailEnded.count == 0L).isTrue()
    deviceScope.coroutineContext[Job]!!.cancel()
  }

  @Test
  fun `an early runner exit releases the handler even without a trail result`() = runBlocking {
    val trail = deviceScope.launch {}

    withTimeout(HANG_GUARD_MS) {
      awaitCliTrailExecution(traceLevel = null) { executionFinished ->
        trail.invokeOnCompletion { executionFinished() }
        trail
      }
    }

    assertThat(trail.isCancelled).isFalse()
    deviceScope.coroutineContext[Job]!!.cancel()
  }

  @Test
  fun `an early connection failure cannot return before cleanup finishes`() = runBlocking {
    val connectionFailed = CompletableDeferred<Unit>()
    val allowCleanup = CompletableDeferred<Unit>()
    val handler = launch(Dispatchers.IO) {
      awaitCliTrailExecution(traceLevel = null) { executionFinished ->
        deviceScope.launch {
          connectionFailed.complete(Unit)
          allowCleanup.await()
        }.also { trail -> trail.invokeOnCompletion { executionFinished() } }
      }
    }
    withTimeout(HANG_GUARD_MS) {
      connectionFailed.await()
      assertThat(handler.isCompleted).isFalse()
      allowCleanup.complete(Unit)
      handler.join()
    }
    deviceScope.coroutineContext[Job]!!.cancel()
  }

  @Test
  fun `cancelling while the logs settle preserves a reported finalization failure`() = runBlocking {
    val failure = CliRunResponse(success = false, errorKind = CliRunResponse.ERROR_KIND_INFRA)
    val settling = CompletableDeferred<Unit>()
    var result: CliRunResponse? = null
    val handler = launch {
      try {
        preserveCliRunFinalizationFailure { reportFailure ->
          reportFailure(failure)
          settling.complete(Unit)
          awaitCancellation()
        }
      } catch (e: CliRunFinalizationFailure) {
        result = e.response
      }
    }
    withTimeout(HANG_GUARD_MS) {
      settling.await()
      handler.cancelAndJoin()
    }
    assertSame(failure, result)
  }

  private companion object {
    const val HANG_GUARD_MS = 60_000L
  }
}
