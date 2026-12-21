package xyz.block.trailblaze.ui

import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import xyz.block.trailblaze.logs.server.endpoints.CliRunFinalizationFailure
import xyz.block.trailblaze.logs.server.endpoints.CliRunResponse
import xyz.block.trailblaze.tracing.TraceLevel
import xyz.block.trailblaze.tracing.TrailblazeTracer

/**
 * Waits for the runner's execution-finished callback, which follows cleanup even on early exits.
 * Cancelling the request cancels only this trail in the shared device scope and still waits for cleanup.
 */
internal suspend fun awaitCliTrailExecution(
  traceLevel: TraceLevel?,
  startTrail: (onExecutionFinished: () -> Unit) -> Job,
) {
  val executionFinished = CountDownLatch(1)
  blockUntilTrailEndsOrCancelIt(awaitFinalization = executionFinished::await) { onTrailStarted ->
    TrailblazeTracer.withLevel(traceLevel) {
      onTrailStarted(startTrail(executionFinished::countDown))
      executionFinished.await()
    }
  }
}

internal suspend fun <T> blockUntilTrailEndsOrCancelIt(
  awaitFinalization: (() -> Unit)? = null,
  block: (onTrailStarted: (Job) -> Unit) -> T,
): T {
  val trail = AtomicReference<Job?>(null)
  try {
    return runInterruptible { block { trail.set(it) } }
  } catch (e: CancellationException) {
    trail.get()?.let { job ->
      job.cancel()
      withContext(NonCancellable) {
        if (awaitFinalization == null) job.join() else runInterruptible { awaitFinalization() }
      }
    }
    throw e
  }
}

internal suspend fun <T> preserveCliRunFinalizationFailure(
  block: suspend (reportFailure: (CliRunResponse) -> Unit) -> T,
): T {
  val failure = AtomicReference<CliRunResponse?>()
  try {
    return block(failure::set)
  } catch (e: Exception) {
    throw failure.get()?.let(::CliRunFinalizationFailure) ?: e
  }
}
