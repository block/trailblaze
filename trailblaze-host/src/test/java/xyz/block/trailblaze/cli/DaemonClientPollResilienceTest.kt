package xyz.block.trailblaze.cli

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isGreaterThan
import assertk.assertions.isGreaterThanOrEqualTo
import assertk.assertions.isLessThan
import assertk.assertions.isNotNull
import assertk.assertions.isTrue
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import xyz.block.trailblaze.devices.TrailblazeDeviceId
import xyz.block.trailblaze.devices.TrailblazeDevicePlatform
import xyz.block.trailblaze.llm.RunYamlRequest
import xyz.block.trailblaze.llm.TrailblazeLlmModel
import xyz.block.trailblaze.llm.TrailblazeLlmProvider
import xyz.block.trailblaze.llm.TrailblazeReferrer
import xyz.block.trailblaze.logs.client.TrailblazeJsonInstance
import xyz.block.trailblaze.logs.server.endpoints.CliEndpoints
import xyz.block.trailblaze.logs.server.endpoints.CliRunRequest
import xyz.block.trailblaze.logs.server.endpoints.CliRunResponse
import xyz.block.trailblaze.model.TrailblazeConfig

/**
 * Integration tests for [DaemonClient.runAsync]'s poll-loop resilience:
 *
 * - 4xx HTTP responses on `/cli/run-status` are terminal (no retry/ping-reset)
 * - 5xx + exceptions retry, and after [DaemonClient.Companion.MAX_CONSECUTIVE_POLL_ERRORS]
 *   the client pings `/ping` to verify the daemon is still alive
 * - Ping-success resets the counter and polling continues
 * - Ping-failure surfaces a refined "(ping also failed)" error
 *
 * Mocks the daemon with an in-process Ktor CIO server on an ephemeral port so the
 * tests don't depend on the real desktop app being running.
 */
class DaemonClientPollResilienceTest {

  /** Knobs the test mock-daemon uses to script per-endpoint behavior. */
  private inner class MockDaemon {
    val runStatusResponder = AtomicInteger(0) // call counter, used by tests for staged responses
    @Volatile var submitBodyOverride: String? = null
    @Volatile var runStatusHandler: (Int) -> Pair<HttpStatusCode, String> = { _ ->
      HttpStatusCode.OK to runStatusJson("RUNNING", null)
    }
    @Volatile var pingHandler: () -> HttpStatusCode = { HttpStatusCode.OK }

    @Volatile var runId: String = UUID.randomUUID().toString()

    /** Every runId the client asked `/cli/run-cancel` to cancel, in order. */
    val cancelledRunIds: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())

    /** How long `/cli/run-cancel` takes to answer; a large value stands in for a wedged daemon. */
    @Volatile var cancelResponseDelayMs: Long = 0L

    /** Assigned by Ktor's own bind in [start], never probed ahead of it — see [startOnEphemeralPort]. */
    var port: Int = EPHEMERAL_PORT
      private set

    private val server = embeddedServer(CIO, port = EPHEMERAL_PORT) {
      install(ContentNegotiation) { json(TrailblazeJsonInstance) }
      routing {
        get(CliEndpoints.PING) {
          val status = pingHandler()
          call.respondText("pong", ContentType.Text.Plain, status)
        }
        post(CliEndpoints.RUN_ASYNC) {
          call.respondText(
            submitBodyOverride ?: """{"runId":"$runId"}""",
            ContentType.Application.Json,
            HttpStatusCode.Accepted,
          )
        }
        get(CliEndpoints.RUN_STATUS) {
          val n = runStatusResponder.incrementAndGet()
          val (status, body) = runStatusHandler(n)
          call.respondText(body, ContentType.Application.Json, status)
        }
        post(CliEndpoints.RUN_CANCEL) {
          kotlinx.coroutines.delay(cancelResponseDelayMs)
          val body = call.receiveText()
          cancelledRunIds += TrailblazeJsonInstance.parseToJsonElement(body)
            .jsonObject.getValue("runId").jsonPrimitive.content
          call.respondText("""{"success":true}""", ContentType.Application.Json, HttpStatusCode.OK)
        }
      }
    }

    fun start() {
      port = server.startOnEphemeralPort()
      // Wait until /ping is actually reachable instead of a fixed sleep.
      val deadline = System.currentTimeMillis() + 5_000
      while (System.currentTimeMillis() < deadline) {
        try {
          java.net.Socket("localhost", port).close()
          return
        } catch (_: Exception) {
          Thread.sleep(25)
        }
      }
    }

    fun stop() {
      server.stop(gracePeriodMillis = 0, timeoutMillis = 500)
    }
  }

  private val daemon = MockDaemon().also { it.start() }

  // 10ms poll interval keeps the 30-failure burst test fast (~300ms) instead
  // of ~30s with the production 1s interval. Doesn't change the logic under
  // test — the threshold + ping-fallback path runs identically.
  private val client = DaemonClient(port = daemon.port, pollIntervalMs = 10L)

  @AfterTest
  fun tearDown() {
    client.close()
    daemon.stop()
  }

  @Test
  fun `an undecodable submission receipt leaves cleanup unresolved`() {
    daemon.submitBodyOverride = "{}"

    val request = CliRunRequest(runYamlRequest = sampleRequest())
    val ordinaryRun = client.runSync(request)
    assertThat(ordinaryRun.success).isFalse()
    assertThat(ordinaryRun.errorKind).isEqualTo(null)
    assertThat(ordinaryRun.deviceUnsafeToReuse).isFalse()

    val response = client.runSync(request.copy(handlesUnsafeDeviceVerdict = true))
    assertThat(response.success).isFalse()
    assertThat(response.errorKind).isEqualTo(CliRunResponse.ERROR_KIND_INFRA)
    assertThat(response.deviceUnsafeToReuse).isTrue()
  }

  @Test
  fun `cancelled status still waits for the cleanup verdict`() {
    daemon.runStatusHandler = { poll ->
      HttpStatusCode.OK to if (poll == 1) {
        """{"runId":"${daemon.runId}","state":"CANCELLED","finished":false}"""
      } else {
        """{"runId":"${daemon.runId}","state":"FAILED","finished":true,"result":{"success":false,"sessionId":"override-session","error":"Cleanup unverified","errorKind":"infra","deviceUnsafeToReuse":true}}"""
      }
    }

    val request = CliRunRequest(runYamlRequest = sampleRequest())
    val ordinaryRun = client.runSync(request)
    assertThat(ordinaryRun.error).isEqualTo("Run cancelled")
    assertThat(daemon.runStatusResponder.get()).isEqualTo(1)

    daemon.runStatusResponder.set(0)
    val response = client.runSync(request.copy(handlesUnsafeDeviceVerdict = true))
    assertThat(response.success).isFalse()
    assertThat(response.sessionId).isEqualTo("override-session")
    assertThat(response.error).isNotNull().contains("Cleanup unverified")
    assertThat(response.errorKind).isEqualTo(CliRunResponse.ERROR_KIND_INFRA)
    assertThat(response.deviceUnsafeToReuse).isTrue()
  }

  @Test
  fun `opted-in terminal cancellation retains the released session`() {
    daemon.runStatusHandler = { poll ->
      val finished = poll > 1
      HttpStatusCode.OK to
        """{"runId":"${daemon.runId}","state":"CANCELLED","finished":$finished,"logsDir":"/test/logs"}"""
    }
    val request = CliRunRequest(runYamlRequest = sampleRequest(), sessionId = "pinned-session")

    val ordinaryRun = client.runSync(request)
    assertThat(ordinaryRun.sessionId).isEqualTo(null)
    assertThat(client.lastRunCancelledAfterRelease).isFalse()

    daemon.runStatusResponder.set(0)
    val releasedRun = client.runSync(request.copy(handlesUnsafeDeviceVerdict = true))
    assertThat(releasedRun.sessionId).isEqualTo("pinned-session")
    assertThat(releasedRun.logsDir).isEqualTo("/test/logs")
    assertThat(client.lastRunCancelledAfterRelease).isTrue()
    assertThat(daemon.runStatusResponder.get()).isEqualTo(2)
  }

  /**
   * 4xx is terminal — the new behavior must NOT retry + ping-reset on a 404,
   * because 404 means "unknown runId" (e.g. the daemon restarted and lost run
   * state) and is unrecoverable. Pre-fix behavior would wait the full
   * RUN_POLL_TIMEOUT_MS window.
   */
  @Test
  fun runAsync_returns404BodyImmediatelyWithoutRetryingOrPinging() {
    daemon.runStatusHandler = { _ ->
      HttpStatusCode.NotFound to "Unknown runId: ghost"
    }
    var pingCalled = false
    daemon.pingHandler = {
      pingCalled = true
      HttpStatusCode.OK
    }

    val request = CliRunRequest(runYamlRequest = sampleRequest())
    val response = client.runSync(request)

    assertThat(response.success).isFalse()
    assertThat(response.error).isNotNull().contains("404")
    assertThat(response.error).isNotNull().contains("Unknown runId: ghost")
    assertThat(response.errorKind).isEqualTo(CliRunResponse.ERROR_KIND_INFRA)
    assertThat(response.deviceUnsafeToReuse).isFalse()
    // 4xx should bail immediately — counter never reaches the ping-fallback threshold.
    assertThat(pingCalled).isFalse()
    // And exactly one status call, not 30.
    assertThat(daemon.runStatusResponder.get()).isEqualTo(1)
    assertThat(client.runSync(request.copy(handlesUnsafeDeviceVerdict = true)).deviceUnsafeToReuse).isTrue()
  }

  /**
   * A finished run is noticed at the next poll, so the poll interval is added to every run's wall
   * time. While the daemon answers, polls come faster than the 1s production interval.
   */
  @Test
  fun runAsync_noticesAFinishedRunWellUnderTheProductionPollInterval() {
    daemon.runStatusHandler = { n ->
      if (n < 3) {
        HttpStatusCode.OK to runStatusJson("RUNNING", null)
      } else {
        HttpStatusCode.OK to runStatusJson("COMPLETED", successResultJson())
      }
    }

    val startedNs = System.nanoTime()
    val response = DaemonClient(port = daemon.port).use {
      it.runSync(CliRunRequest(runYamlRequest = sampleRequest()))
    }
    val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000

    assertThat(response.success).isTrue()
    assertThat(daemon.runStatusResponder.get()).isEqualTo(3)
    // Three polls at the 1s interval would take 3s.
    assertThat(elapsedMs).isLessThan(DaemonClient.RUN_POLL_INTERVAL_MS * 2)
  }

  /**
   * After a failed poll the client waits the full interval again, so a struggling daemon is not
   * hammered and the error burst before the ping fallback still spans the same time.
   */
  @Test
  fun runAsync_waitsTheFullIntervalAfterAFailedPoll() {
    val pollTimesNs = java.util.Collections.synchronizedList(mutableListOf<Long>())
    daemon.runStatusHandler = { n ->
      pollTimesNs += System.nanoTime()
      if (n == 1) {
        HttpStatusCode.ServiceUnavailable to "{}"
      } else {
        HttpStatusCode.OK to runStatusJson("COMPLETED", successResultJson())
      }
    }

    val response = DaemonClient(port = daemon.port, pollIntervalMs = 600L, healthyPollIntervalMs = 10L).use {
      it.runSync(CliRunRequest(runYamlRequest = sampleRequest()))
    }

    assertThat(response.success).isTrue()
    assertThat(pollTimesNs.size).isEqualTo(2)
    assertThat((pollTimesNs[1] - pollTimesNs[0]) / 1_000_000).isGreaterThanOrEqualTo(550L)
  }

  /**
   * 5xx burst + ping healthy → counter resets, polling continues, run eventually
   * completes when the daemon recovers. Verifies the headline fix.
   */
  @Test
  fun runAsync_resetsCounterWhenPingHealthyAfterRunStatusBurst() {
    val failureBurst = DaemonClient.MAX_CONSECUTIVE_POLL_ERRORS + 2
    daemon.runStatusHandler = { n ->
      if (n <= failureBurst) {
        HttpStatusCode.ServiceUnavailable to "{}"
      } else {
        HttpStatusCode.OK to runStatusJson("COMPLETED", successResultJson())
      }
    }

    val response = client.runSync(CliRunRequest(runYamlRequest = sampleRequest()))

    assertThat(response.success).isTrue()
    assertThat(daemon.runStatusResponder.get())
      .isGreaterThanOrEqualTo(failureBurst + 1)
  }

  /**
   * 5xx burst + ping also failing → bail with the refined "(ping also failed)"
   * error so triage knows both endpoints are dead, not just status.
   */
  @Test
  fun runAsync_bailsWithRefinedErrorWhenPingAlsoFails() {
    daemon.runStatusHandler = { _ -> HttpStatusCode.ServiceUnavailable to "{}" }
    daemon.pingHandler = { HttpStatusCode.InternalServerError }

    val response = client.runSync(CliRunRequest(runYamlRequest = sampleRequest()))

    assertThat(response.success).isFalse()
    assertThat(response.error).isNotNull().contains("ping also failed")
    assertThat(response.errorKind).isEqualTo(CliRunResponse.ERROR_KIND_INFRA)
  }

  /**
   * 408 Request Timeout and 429 Too Many Requests are 4xx-by-spec but
   * semantically transient — they must follow the retry+ping path, not bail
   * immediately. Otherwise a back-pressuring daemon would tear down the user's
   * trail on the first 429.
   */
  @Test
  fun runAsync_treatsTransient4xxCodesAsRetryable() {
    val attemptsBeforeSuccess = 3
    daemon.runStatusHandler = { n ->
      when {
        n == 1 -> HttpStatusCode.TooManyRequests to "{}"
        n == 2 -> HttpStatusCode.RequestTimeout to "{}"
        n < attemptsBeforeSuccess -> HttpStatusCode.TooManyRequests to "{}"
        else -> HttpStatusCode.OK to runStatusJson("COMPLETED", successResultJson())
      }
    }

    val response = client.runSync(CliRunRequest(runYamlRequest = sampleRequest()))

    assertThat(response.success).isTrue()
    // Confirms 408/429 didn't bail on the first hit like 404 would.
    assertThat(daemon.runStatusResponder.get()).isGreaterThanOrEqualTo(attemptsBeforeSuccess)
  }

  /**
   * Exception path: the real-world failure mode this whole PR exists for —
   * SocketTimeoutException / connection-reset from the run-status endpoint
   * during event-loop contention — has to take the retry+ping fallback path,
   * not the HTTP-status branch.
   *
   * We simulate it by stopping the mock daemon partway through the run: the
   * client's outstanding GET fails with a connection error, the ping fallback
   * fires, and (because the daemon is fully down) `/ping` fails too, so the
   * run bails with the "(ping also failed)" message.
   */
  @Test
  fun runAsync_retriesOnExceptionAndBailsWhenPingAlsoFails() {
    // Submit the run first so we have a runId in flight, then yank the daemon.
    daemon.runStatusHandler = { _ -> HttpStatusCode.ServiceUnavailable to "{}" }
    daemon.pingHandler = { HttpStatusCode.OK }

    val killerThread = Thread {
      // Give runAsync time to submit + start polling, then kill the daemon
      // so subsequent /cli/run-status and /ping calls throw at the socket level.
      Thread.sleep(50)
      daemon.stop()
    }
    killerThread.start()

    val response = client.runSync(CliRunRequest(runYamlRequest = sampleRequest()))
    killerThread.join()

    assertThat(response.success).isFalse()
    // Either path is acceptable proof the exception branch was exercised:
    // (a) ping was reachable mid-flight then died → "ping also failed"
    // (b) submit succeeded but every subsequent call threw → same outcome.
    assertThat(response.error).isNotNull().contains("ping also failed")
    assertThat(response.errorKind).isEqualTo(CliRunResponse.ERROR_KIND_INFRA)
  }

  /**
   * Inactivity watchdog — the regression guard for the Square Web timeout flake: a run that keeps
   * emitting *fresh* progress must NOT be abandoned even when its total runtime exceeds the window.
   * Here the window (500ms) is a fraction of the total run (~1s of polling), but a new
   * `progressMessage` lands every poll, so the deadline keeps resetting and the run completes. The
   * pre-fix flat wall-clock cap would have killed this at 500ms. The window is deliberately ~50×
   * the realistic inter-poll gap (~10ms) so a CI GC pause can't masquerade as a stall.
   */
  @Test
  fun runAsync_doesNotTimeOutWhileProgressKeepsAdvancing() {
    val completeAt = 100 // ~1s at the 10ms poll interval = 2× the 500ms window
    daemon.runStatusHandler = { n ->
      if (n < completeAt) {
        HttpStatusCode.OK to runStatusJsonWithProgress("RUNNING", "step-$n", null)
      } else {
        HttpStatusCode.OK to runStatusJson("COMPLETED", successResultJson())
      }
    }

    DaemonClient(port = daemon.port, pollIntervalMs = 10L, runPollTimeoutMs = 500L).use { client ->
      val response = client.runSync(CliRunRequest(runYamlRequest = sampleRequest()))
      assertThat(response.success).isTrue()
      // Proves it actually polled past the window rather than completing inside it.
      assertThat(daemon.runStatusResponder.get()).isGreaterThanOrEqualTo(completeAt)
    }
  }

  /**
   * The backstop still fires: a run whose progress never advances (wedged daemon, `/ping` may even
   * be healthy) is abandoned after a full window with no forward progress — and cancelled on the
   * daemon, so a retry does not run beside it and a late pass is not credited to this attempt.
   */
  @Test
  fun runAsync_timesOutWhenProgressStalls() {
    daemon.runStatusHandler = { _ ->
      HttpStatusCode.OK to runStatusJsonWithProgress("RUNNING", "stuck", null)
    }

    DaemonClient(port = daemon.port, pollIntervalMs = 10L, runPollTimeoutMs = 100L).use { client ->
      val response = client.runSync(CliRunRequest(runYamlRequest = sampleRequest()))
      assertThat(response.success).isFalse()
      assertThat(response.error).isNotNull().contains("no progress")
      assertThat(response.error).isNotNull().contains("(run cancelled)")
      assertThat(response.errorKind).isEqualTo(CliRunResponse.ERROR_KIND_INFRA)
      assertThat(response.deviceUnsafeToReuse).isFalse()
      assertThat(daemon.cancelledRunIds.toList()).isEqualTo(listOf(daemon.runId))
      // How `loop` tells this run, which it counts as a failed pass, from one a person cancelled.
      assertThat(DaemonClient.abandonedForNoProgress(response)).isTrue()
      // Stamped when the client gave up, before the cancel, so a pass finishing during it isn't counted.
      assertThat(client.lastRunAbandonedAtMs).isNotNull()
    }
  }

  /**
   * Earlier progress buys no extra time: a run that advances step by step past the window and then
   * hangs on one step is abandoned a window after that step's last progress.
   */
  @Test
  fun runAsync_timesOutWhenAStepHangsAfterEarlierProgress() {
    val hangsAt = 100 // ~1s at the 10ms poll interval = 2× the 500ms window
    daemon.runStatusHandler = { n ->
      HttpStatusCode.OK to runStatusJsonWithProgress("RUNNING", "step-${minOf(n, hangsAt)}", null)
    }

    DaemonClient(port = daemon.port, pollIntervalMs = 10L, runPollTimeoutMs = 500L).use { client ->
      val response = client.runSync(CliRunRequest(runYamlRequest = sampleRequest()))
      assertThat(response.success).isFalse()
      assertThat(response.error).isNotNull().contains("no progress")
      assertThat(daemon.cancelledRunIds.toList()).isEqualTo(listOf(daemon.runId))
      // Proves the earlier steps kept it alive past one window before the hang tripped it.
      assertThat(daemon.runStatusResponder.get()).isGreaterThan(hangsAt)
    }
  }

  /**
   * The cancel is bounded too: this branch is the wedged-daemon backstop, so a daemon that takes
   * the cancel request and never answers must not hold up the timeout report. Unbounded, the client
   * would wait for the delayed answer and report the run cancelled.
   */
  @Test
  fun runAsync_timeoutReportsWithoutWaitingOnAnUnansweredCancel() {
    daemon.runStatusHandler = { _ ->
      HttpStatusCode.OK to runStatusJsonWithProgress("RUNNING", "stuck", null)
    }
    daemon.cancelResponseDelayMs = 120_000L

    DaemonClient(port = daemon.port, pollIntervalMs = 10L, runPollTimeoutMs = 100L).use { client ->
      val response = client.runSync(CliRunRequest(runYamlRequest = sampleRequest(), handlesUnsafeDeviceVerdict = true))
      assertThat(response.success).isFalse()
      assertThat(response.error).isNotNull().contains("(cancelling the run failed; it may still be running)")
      assertThat(response.deviceUnsafeToReuse).isTrue()
      // Not a run `loop` may recover from: it may still be executing on the device.
      assertThat(DaemonClient.abandonedForNoProgress(response)).isFalse()
    }
  }

  /**
   * The ping-healthy-after-error path must NOT count as forward progress: a daemon that keeps
   * answering `/ping` but never advances the run (no new `progressMessage`) is exactly the wedged
   * state the watchdog backstop exists to catch, so it must still time out. Guards the documented
   * caveat (and the comment in `runAsync`) against a future refactor that resets the watchdog on
   * the ping-health diagnostic.
   */
  @Test
  fun runAsync_pingHealthyButNoProgressStillTimesOut() {
    // run-status fails forever (5xx) and /ping stays healthy, so the consecutive-error → /ping
    // fallback keeps the run alive (it never bails with "ping also failed") — yet no progressMessage
    // ever arrives, so the inactivity watchdog must still be the terminal backstop. This guards
    // against a regression that treats /ping-health (or its onProgress diagnostic) as forward
    // progress and resets the watchdog, which would make this run hang instead of timing out.
    //
    // NB: deliberately does NOT assert the /ping fallback was reached — that depends on the
    // 30-consecutive-error threshold being hit within the window, which couples to poll latency and
    // flakes on loaded CI agents. The invariant under test is "watchdog still fires", which holds
    // regardless of whether the ping path was entered.
    daemon.runStatusHandler = { _ -> HttpStatusCode.ServiceUnavailable to "{}" }
    daemon.pingHandler = { HttpStatusCode.OK }

    DaemonClient(port = daemon.port, pollIntervalMs = 10L, runPollTimeoutMs = 1_000L).use { client ->
      val response = client.runSync(CliRunRequest(runYamlRequest = sampleRequest()))
      assertThat(response.success).isFalse()
      // Watchdog fired — not a hang, and not an early "ping also failed" bail.
      assertThat(response.error).isNotNull().contains("no progress")
      assertThat(response.errorKind).isEqualTo(CliRunResponse.ERROR_KIND_INFRA)
    }
  }

  /** A status request that fails is not the daemon saying it can't tell: only the latter falls back. */
  @Test
  fun runReleaseTellsAFailedRequestFromADaemonThatCantSay() {
    val finished = """{"runId":"${daemon.runId}","state":"CANCELLED","finished":true}"""
    val holding = """{"runId":"${daemon.runId}","state":"CANCELLED","finished":false}"""
    val infraFailure = """{"runId":"${daemon.runId}","state":"FAILED","finished":true,"result":{"success":false,"errorKind":"infra"}}"""
    val unsafe = """{"runId":"${daemon.runId}","state":"FAILED","finished":true,"result":{"success":false,"errorKind":"infra","deviceUnsafeToReuse":true}}"""
    val answers = listOf(
      (HttpStatusCode.OK to finished) to DaemonClient.RunRelease.LET_GO,
      (HttpStatusCode.OK to holding) to DaemonClient.RunRelease.HOLDING,
      (HttpStatusCode.OK to infraFailure) to DaemonClient.RunRelease.LET_GO,
      (HttpStatusCode.OK to unsafe) to DaemonClient.RunRelease.UNSAFE_TO_REUSE,
      (HttpStatusCode.OK to runStatusJson("CANCELLED", null)) to DaemonClient.RunRelease.UNREACHABLE,
      (HttpStatusCode.NotFound to "Unknown runId") to DaemonClient.RunRelease.RUN_NOT_FOUND,
      (HttpStatusCode.InternalServerError to "boom") to DaemonClient.RunRelease.UNREACHABLE,
    )
    for ((reply, expected) in answers) {
      daemon.runStatusHandler = { reply }
      assertThat(client.runReleaseBlocking(daemon.runId, verifyDeviceCleanup = true)).isEqualTo(expected)
    }
    daemon.runStatusHandler = { HttpStatusCode.NotFound to "Unknown runId" }
    assertThat(client.runReleaseBlocking(daemon.runId)).isEqualTo(DaemonClient.RunRelease.UNKNOWN)
    daemon.stop()
    assertThat(client.runReleaseBlocking(daemon.runId)).isEqualTo(DaemonClient.RunRelease.UNREACHABLE)
  }

  /** The constructor rejects a non-positive inactivity window (guards direct/mis-injection). */
  @Test
  fun constructorRejectsNonPositiveTimeout() {
    assertFailsWith<IllegalArgumentException> {
      DaemonClient(port = daemon.port, runPollTimeoutMs = 0L)
    }
    assertFailsWith<IllegalArgumentException> {
      DaemonClient(port = daemon.port, runPollTimeoutMs = -1L)
    }
  }

  /**
   * Env-var resolution rules for the inactivity window (pure, no process env). Guards the two
   * review findings on this PR: non-positive values must fall back to the default (not clamp to the
   * sub-second floor), and a valid override is honored as-is.
   */
  @Test
  fun parseRunPollTimeoutMs_missingOrInvalidFallsBackToDefault() {
    val default = DaemonClient.RUN_POLL_TIMEOUT_MS
    assertThat(DaemonClient.parseRunPollTimeoutMs(null)).isEqualTo(default)
    assertThat(DaemonClient.parseRunPollTimeoutMs("")).isEqualTo(default)
    assertThat(DaemonClient.parseRunPollTimeoutMs("abc")).isEqualTo(default)
  }

  @Test
  fun parseRunPollTimeoutMs_nonPositiveFallsBackToDefaultNotFloor() {
    val default = DaemonClient.RUN_POLL_TIMEOUT_MS
    // Critical: NOT clamped to MIN_RUN_POLL_TIMEOUT_MS — a `=0`/negative misconfig would otherwise
    // make any run that goes quiet for ~1s fail as timed out.
    assertThat(DaemonClient.parseRunPollTimeoutMs("0")).isEqualTo(default)
    assertThat(DaemonClient.parseRunPollTimeoutMs("-5")).isEqualTo(default)
  }

  @Test
  fun parseRunPollTimeoutMs_positiveBelowFloorClampsUp() {
    assertThat(DaemonClient.parseRunPollTimeoutMs("500"))
      .isEqualTo(DaemonClient.MIN_RUN_POLL_TIMEOUT_MS)
  }

  @Test
  fun parseRunPollTimeoutMs_validValueIsHonored() {
    assertThat(DaemonClient.parseRunPollTimeoutMs("120000")).isEqualTo(120_000L)
  }

  // --- helpers --------------------------------------------------------------

  private fun runStatusJson(state: String, resultJson: String?): String {
    val resultField = if (resultJson != null) ""","result":$resultJson""" else ""
    return """{"runId":"${daemon.runId}","state":"$state"$resultField}"""
  }

  private fun runStatusJsonWithProgress(
    state: String,
    progress: String?,
    resultJson: String?,
  ): String {
    val progressField = if (progress != null) ""","progressMessage":"$progress"""" else ""
    val resultField = if (resultJson != null) ""","result":$resultJson""" else ""
    return """{"runId":"${daemon.runId}","state":"$state"$progressField$resultField}"""
  }

  private fun successResultJson(): String =
    """{"success":true,"sessionId":"sess-${daemon.runId}"}"""

  private fun sampleRequest(): RunYamlRequest = RunYamlRequest(
    testName = "test",
    yaml = "# noop",
    trailFilePath = null,
    targetAppName = null,
    useRecordedSteps = false,
    trailblazeDeviceId = TrailblazeDeviceId(
      instanceId = "test-device",
      trailblazeDevicePlatform = TrailblazeDevicePlatform.ANDROID,
    ),
    trailblazeLlmModel = TrailblazeLlmModel(
      trailblazeLlmProvider = TrailblazeLlmProvider(id = "test", display = "Test"),
      modelId = "test-model",
      inputCostPerOneMillionTokens = 0.0,
      outputCostPerOneMillionTokens = 0.0,
      contextLength = 1000,
      maxOutputTokens = 1000,
      capabilityIds = emptyList(),
    ),
    config = TrailblazeConfig(),
    referrer = TrailblazeReferrer(id = "test", display = "Test"),
  )
}
