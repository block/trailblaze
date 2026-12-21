package xyz.block.trailblaze.host.yaml

import ai.koog.prompt.executor.clients.LLMClient
import ai.koog.prompt.executor.model.PromptExecutor
import java.io.File
import java.util.ServiceConfigurationError
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import xyz.block.trailblaze.logs.model.getSessionInfo
import xyz.block.trailblaze.logs.model.SessionStatus
import xyz.block.trailblaze.report.utils.LogsRepo
import xyz.block.trailblaze.cli.CliReportGenerator
import xyz.block.trailblaze.report.models.CiSummaryReport
import xyz.block.trailblaze.report.models.Outcome
import kotlinx.serialization.json.Json
import xyz.block.trailblaze.logs.client.TrailblazeLog
import kotlinx.datetime.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import xyz.block.trailblaze.api.ScreenState
import xyz.block.trailblaze.devices.TrailblazeConnectedDeviceSummary
import xyz.block.trailblaze.devices.TrailblazeDeviceId
import xyz.block.trailblaze.devices.TrailblazeDriverType
import xyz.block.trailblaze.host.HostYamlRunResult
import xyz.block.trailblaze.host.driver.DeviceListingVisibility
import xyz.block.trailblaze.host.driver.HostDriverDescriptor
import xyz.block.trailblaze.host.driver.HostDriverDescriptorRegistry
import xyz.block.trailblaze.host.driver.HostDeviceInventory
import xyz.block.trailblaze.host.driver.HostRunDeps
import xyz.block.trailblaze.host.driver.HostScreenStateDeps
import xyz.block.trailblaze.host.minimalDeviceManager
import xyz.block.trailblaze.http.DynamicLlmClient
import xyz.block.trailblaze.llm.RunYamlRequest
import xyz.block.trailblaze.llm.TrailblazeLlmModel
import xyz.block.trailblaze.llm.TrailblazeLlmProvider
import xyz.block.trailblaze.llm.TrailblazeReferrer
import xyz.block.trailblaze.model.DesktopAppRunYamlParams
import xyz.block.trailblaze.model.TrailExecutionResult
import xyz.block.trailblaze.model.TrailblazeConfig
import xyz.block.trailblaze.model.TrailblazeHostAppTarget
import xyz.block.trailblaze.ui.TrailblazeAnalytics
import xyz.block.trailblaze.toolcalls.TrailExecution
import xyz.block.trailblaze.logs.model.SessionId

class DesktopYamlRunnerThrowableFailureTest {

  @Test
  fun `a nonfatal throwable from host execution reaches onComplete as failed`() = runBlocking {
    val result = runHostFailure(ServiceConfigurationError(null))

    assertContains(result.errorMessage.orEmpty(), ServiceConfigurationError::class.java.simpleName)
  }

  @Test
  fun `unverified cleanup fails a successful trail as infrastructure`() = runBlocking {
    val result = runHostExecution {
      requireNotNull(TrailExecution.current()).requireCleanup("Restore the test setting")
      HostYamlRunResult(sessionId = pinnedSession)
    }

    val failure = assertIs<TrailExecutionResult.Failed>(result)
    assertTrue(failure.infrastructure)
    assertTrue(failure.sessionFinalizationFailed)
    assertContains(failure.errorMessage.orEmpty(), "Restore the test setting")
  }

  @Test
  fun `unverified cleanup fails a cancelled trail as infrastructure`() = runBlocking {
    val result = runHostExecution {
      requireNotNull(TrailExecution.current()).requireCleanup("Restore the test setting")
      throw CancellationException("Trail cancelled")
    }

    val failure = assertIs<TrailExecutionResult.Failed>(result)
    assertTrue(failure.infrastructure)
    assertTrue(failure.sessionFinalizationFailed)
    assertContains(failure.errorMessage.orEmpty(), "Restore the test setting")
  }

  @Test
  fun `verified cleanup preserves a successful trail result`() = runBlocking<Unit> {
    val result = runHostExecution {
      val verified = requireNotNull(TrailExecution.current()).requireCleanup("Restore the test setting")
      verified()
      HostYamlRunResult(sessionId = pinnedSession)
    }

    assertIs<TrailExecutionResult.Success>(result)
  }

  @Test
  fun `a virtual machine error reaches onComplete as failed before rethrow`() {
    val failureMessage = "JVM is compromised"
    val failure = TestVirtualMachineError(failureMessage)
    val executionResult = TrailExecutionResult.Failed(failureMessage)
    var completedResult: TrailExecutionResult? = null

    val thrown =
      assertFailsWith<TestVirtualMachineError> {
        DesktopYamlRunner.completeProcessFatalFailure(
          fatalFailure = failure,
          executionResult = executionResult,
          onComplete = { completedResult = it },
        )
      }

    assertSame(failure, thrown)
    assertEquals(executionResult, completedResult)
  }

  @Test
  fun `a callback failure is suppressed on the virtual machine error`() {
    val failure = TestVirtualMachineError("JVM is compromised")
    val callbackFailure = IllegalStateException("Completion callback failed")

    val thrown =
      assertFailsWith<TestVirtualMachineError> {
        DesktopYamlRunner.completeProcessFatalFailure(
          fatalFailure = failure,
          executionResult = TrailExecutionResult.Failed(failure.message.orEmpty()),
          onComplete = { throw callbackFailure },
        )
      }

    assertSame(failure, thrown)
    assertEquals(listOf(callbackFailure), thrown.suppressed.toList())
  }

  @Test
  fun `unlogged completion waits for every lease finalizer`() = runBlocking {
    val releaseStarted = CompletableDeferred<Unit>()
    val allowRelease = CountDownLatch(1)
    val completionObserved = CompletableDeferred<Unit>()
    val finalizationObserved = CompletableDeferred<Unit>()
    val released = mutableListOf<String>()
    val run = async(Dispatchers.Default) {
      runHostExecution(
        onCompletion = { completionObserved.complete(Unit) },
        onExecutionFinished = { finalizationObserved.complete(Unit) },
      ) {
        val execution = requireNotNull(TrailExecution.current())
        execution.invokeOnCompletion {
          releaseStarted.complete(Unit)
          check(allowRelease.await(60, TimeUnit.SECONDS))
          released += "first lease"
        }
        execution.invokeOnCompletion { released += "second lease" }
        HostYamlRunResult(sessionId = SessionId("unlogged-session"))
      }
    }
    try {
      releaseStarted.await()
      // The standalone CLI needs both signals: the result alone permits an early JVM exit.
      assertEquals(true, completionObserved.isCompleted)
      assertFalse(finalizationObserved.isCompleted)
      allowRelease.countDown()
      assertIs<TrailExecutionResult.Success>(run.await())
      assertEquals(true, finalizationObserved.isCompleted)
      assertEquals(listOf("first lease", "second lease"), released)
    } finally {
      allowRelease.countDown()
      run.join()
    }
  }

  @Test
  fun `a preparation failure leaves an identifiable terminal session for reports`() = runBlocking {
    val failureMessage = "Runner installation failed before the session started"
    val result = runHostExecution(
      noLogging = false,
      inspectLogs = { repo ->
        val info = assertNotNull(repo.getLogsForSession(pinnedSession).getSessionInfo())
        assertEquals("preparation-failure", info.stableTestKey)
        assertEquals("/trails/preparation-failure.trail.yaml", info.trailFilePath)
        val status = assertIs<SessionStatus.Ended.Failed>(info.latestStatus)
        assertEquals(failureMessage, status.exceptionMessage)
        val report = assertNotNull(CliReportGenerator(emptyMap()).generateJsonReport(repo, listOf(pinnedSession)))
        val row = Json.decodeFromString<CiSummaryReport>(report.readText()).results.single()
        assertEquals("preparation-failure", row.test_key)
        assertEquals(pinnedSession, row.session_id)
        assertEquals(Outcome.FAILED, row.outcome)
      },
    ) { throw java.io.IOException(failureMessage) }

    assertEquals(true, assertIs<TrailExecutionResult.Failed>(result).infrastructure)
  }

  @Test
  fun `an unlogged preparation failure writes no session files`() = runBlocking<Unit> {
    runHostExecution(inspectLogs = { assertEquals(emptyList(), it.getSessionIds()) }) {
      throw java.io.IOException("Cannot connect")
    }
  }

  @Test
  fun `a failed interactive continuation does not invent a whole-trail session`() = runBlocking<Unit> {
    runHostExecution(
      noLogging = false,
      startsSession = false,
      inspectLogs = { assertEquals(emptyList(), it.getSessionIds()) },
    ) { throw java.io.IOException("Cannot reconnect") }
  }

  @Test
  fun `a runner's terminal failure is preserved when dispatch also throws`() = runBlocking<Unit> {
    val original = SessionStatus.Ended.Failed(durationMs = 100, exceptionMessage = "Original runner error")
    runHostExecution(
      noLogging = false,
      beforeExecute = { repo ->
        repo.saveLogToDisk(TrailblazeLog.TrailblazeSessionStatusChangeLog(
          session = pinnedSession,
          timestamp = Clock.System.now(),
          sessionStatus = original,
        ))
      },
      inspectLogs = { repo ->
        assertEquals(original, repo.persistedEndStatus(pinnedSession))
        assertEquals(1, repo.getLogsForSession(pinnedSession).size)
      },
    ) { throw java.io.IOException("Dispatch connection closed") }
  }

  @Test
  fun `a preparation failure persists the trail with its declared secrets masked`() = runBlocking<Unit> {
    runHostExecution(
      noLogging = false,
      yaml = "config:\n  id: preparation-failure\ntrail:\n  - step: Open the app signed in\n    recording:\n      ios:\n        - ios_openApp:\n            appId: com.example.app\n            arguments:\n              SessionToken: fixture-session-token-7f3a",
      inspectLogs = { repo ->
        val started = repo.getLogsForSession(pinnedSession)
          .filterIsInstance<TrailblazeLog.TrailblazeSessionStatusChangeLog>()
          .map { it.sessionStatus }.filterIsInstance<SessionStatus.Started>().single()
        val rawYaml = assertNotNull(started.rawYaml)
        assertFalse(rawYaml.contains("fixture-session-token-7f3a"), rawYaml)
        assertContains(rawYaml, "com.example.app")
      },
    ) { throw java.io.IOException("Cannot connect") }
  }

  @Test
  fun `a trail that does not decode on this device keeps failing as an assertion`() = runBlocking {
    val result = runHostExecution(
      noLogging = false,
      yaml = "trail: 42",
      inspectLogs = { repo ->
        assertIs<SessionStatus.Ended.Failed>(repo.persistedEndStatus(pinnedSession))
      },
    ) { throw IllegalArgumentException("Trail does not decode") }

    assertEquals(false, assertIs<TrailExecutionResult.Failed>(result).infrastructure)
  }

  private val pinnedSession = SessionId("preparation-failure-session")

  private suspend fun runHostFailure(failure: Throwable): TrailExecutionResult.Failed =
    assertIs<TrailExecutionResult.Failed>(runHostExecution { throw failure })

  private suspend fun runHostExecution(
    noLogging: Boolean = true,
    startsSession: Boolean = true,
    yaml: String = "config:\n  id: preparation-failure\ntrail:\n  - step: Go back",
    beforeExecute: (LogsRepo) -> Unit = {},
    inspectLogs: (LogsRepo) -> Unit = {},
    onCompletion: () -> Unit = {},
    onExecutionFinished: () -> Unit = {},
    execute: suspend () -> HostYamlRunResult,
  ): TrailExecutionResult {
    val tempDir = File.createTempFile("desktop-runner-throwable-", "").also {
      it.delete()
      it.mkdirs()
    }
    try {
      val device =
        TrailblazeConnectedDeviceSummary(
          trailblazeDriverType = TrailblazeDriverType.IOS_HOST,
          instanceId = "desktop-runner-throwable-ios",
          description = "Desktop runner throwable test",
        )
      val descriptor =
        object : HostDriverDescriptor {
          override val driverTypes = setOf(TrailblazeDriverType.IOS_HOST)
          override val listingVisibility = DeviceListingVisibility.ADDRESSABLE_NOT_LISTED

          override suspend fun discoverDevices(
            inventory: HostDeviceInventory
          ): List<TrailblazeConnectedDeviceSummary> = listOf(device)

          override suspend fun runYaml(
            deps: HostRunDeps,
            params: RunOnHostParams,
          ): HostYamlRunResult {
            beforeExecute(deps.deviceManager.logsRepo)
            return execute()
          }

          override suspend fun screenState(
            driverType: TrailblazeDriverType,
            deviceId: TrailblazeDeviceId,
            deps: HostScreenStateDeps,
          ): ScreenState? = error("screen capture is not part of this test")
        }
      val deviceManager =
        minimalDeviceManager(
          tempDir = tempDir,
          registry = HostDriverDescriptorRegistry(setOf(descriptor)),
        )
      val runner =
        DesktopYamlRunner(
          trailblazeDeviceManager = deviceManager,
          trailblazeAnalytics = TrailblazeAnalytics.NoOp,
          trailblazeHostAppTargetProvider = {
            TrailblazeHostAppTarget.DefaultTrailblazeHostAppTarget
          },
          dynamicLlmClientProvider = { noLlm },
          logsDirProvider = { File(tempDir, "logs") },
        )
      val completion = CompletableDeferred<TrailExecutionResult>()
      val finished = CompletableDeferred<Unit>()

      val job = runner.runYaml(
        DesktopAppRunYamlParams(
          forceStopTargetApp = false,
          runYamlRequest =
            RunYamlRequest(
              testName = "desktop runner throwable",
              yaml = yaml,
              trailFilePath = "/trails/preparation-failure.trail.yaml",
              targetAppName = null,
              useRecordedSteps = false,
              trailblazeDeviceId = device.trailblazeDeviceId,
              trailblazeLlmModel = testModel,
              config = TrailblazeConfig(overrideSessionId = pinnedSession, sendSessionStartLog = startsSession),
              referrer = TrailblazeReferrer.YAML_TAB,
            ),
          targetTestApp = null,
          onProgressMessage = {},
          onConnectionStatus = {},
          additionalInstrumentationArgs = { emptyMap() },
          onComplete = { onCompletion(); completion.complete(it) },
          noLogging = noLogging,
          captureVideo = false,
          captureLogcat = false,
          captureIosLogs = false,
        ),
        onExecutionFinished = { onExecutionFinished(); finished.complete(Unit) },
      )

      val result = completion.await()
      finished.await()
      job.join()
      inspectLogs(deviceManager.logsRepo)
      return result
    } finally {
      tempDir.deleteRecursively()
    }
  }

  private class TestVirtualMachineError(message: String) : VirtualMachineError(message)

  private val noLlm =
    object : DynamicLlmClient {
      override fun createPromptExecutor(): PromptExecutor = error("no LLM in this test")

      override fun createLlmClient(): LLMClient = error("no LLM in this test")
    }

  private val testModel =
    TrailblazeLlmModel(
      trailblazeLlmProvider = TrailblazeLlmProvider(id = "test", display = "Test"),
      modelId = "test-model",
      inputCostPerOneMillionTokens = 0.0,
      outputCostPerOneMillionTokens = 0.0,
      contextLength = 1000,
      maxOutputTokens = 1000,
      capabilityIds = emptyList(),
    )
}
