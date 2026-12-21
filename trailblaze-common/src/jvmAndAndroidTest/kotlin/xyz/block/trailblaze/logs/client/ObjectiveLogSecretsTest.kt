package xyz.block.trailblaze.logs.client

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.doesNotContain
import assertk.assertions.isEqualTo
import assertk.assertions.isSameInstanceAs
import kotlinx.datetime.Clock
import org.junit.Test
import xyz.block.trailblaze.agent.model.PromptRecordingResult
import xyz.block.trailblaze.devices.TrailblazeDeviceClassifier
import xyz.block.trailblaze.ios.tools.IosOpenAppTrailblazeTool
import xyz.block.trailblaze.logs.model.HasPromptStep
import xyz.block.trailblaze.logs.model.SessionId
import xyz.block.trailblaze.logs.model.TaskId
import xyz.block.trailblaze.toolcalls.REDACTED_TOOL_ARG_PLACEHOLDER
import xyz.block.trailblaze.toolcalls.TrailblazeToolResult
import xyz.block.trailblaze.toolcalls.toolsYamlWithSecretsMasked
import xyz.block.trailblaze.toolcalls.withRecordingSecretsMasked
import xyz.block.trailblaze.yaml.PromptStep
import xyz.block.trailblaze.yaml.TrailYamlItem
import xyz.block.trailblaze.yaml.createTrailblazeYaml

/**
 * An objective's logs carry its step's recording and are written before its calls run, so before
 * any of them registers a secret. Each recorded call is masked the way its own tool log is.
 */
class ObjectiveLogSecretsTest {

  private val yaml = createTrailblazeYaml(setOf(IosOpenAppTrailblazeTool::class))
  private val session = SessionId("objective-log-secrets")

  @Test
  fun `ios_openApp arguments and environment are masked in the objective start and complete logs`() {
    val step = recordedStep(OPEN_APP_WITH_SECRETS)

    val start = ObjectiveLogHelper.createStartLog(step, session)
    val complete = ObjectiveLogHelper.createCompleteLog(
      step = step,
      taskId = TaskId.generate(),
      stepStartTime = Clock.System.now(),
      sessionId = session,
      success = true,
      failureReason = null,
    )

    for (log in listOf<TrailblazeLog>(start, complete)) {
      val written = TrailblazeJsonInstance.encodeToString(TrailblazeLog.serializer(), log)
      assertThat(written).doesNotContain(SESSION_TOKEN)
      assertThat(written).doesNotContain(OUTPUT_DIR)
      assertThat(written).contains(REDACTED_TOOL_ARG_PLACEHOLDER)
      assertThat(written).contains(APP)
      // Still a log a report can read back, with the step it started.
      val read = TrailblazeJsonInstance.decodeFromString(TrailblazeLog.serializer(), written) as HasPromptStep
      assertThat(read.promptStep.prompt).isEqualTo(PROMPT)
    }
    // Execution keeps the real values.
    val tool = step.recording!!.tools.single().trailblazeTool as IosOpenAppTrailblazeTool
    assertThat(tool.environment.toString()).contains(OUTPUT_DIR)
  }

  @Test
  fun `a step with nothing to mask is logged as is`() {
    val step = recordedStep("appId: $APP")

    assertThat(step.withRecordingSecretsMasked()).isSameInstanceAs(step)
  }

  @Test
  fun `a step's tools YAML has ios_openApp's values masked`() {
    val tools = "- ios_openApp:\n" + OPEN_APP_WITH_SECRETS.prependIndent("    ")

    val masked = yaml.toolsYamlWithSecretsMasked(tools)

    assertThat(masked).doesNotContain(SESSION_TOKEN)
    assertThat(masked).doesNotContain(OUTPUT_DIR)
    assertThat(masked).contains(APP)
  }

  @Test
  fun `tools YAML that declares no secret is unchanged, and a tool it does not know is kept`() {
    val plain = "- ios_openApp:\n    appId: $APP"
    assertThat(yaml.toolsYamlWithSecretsMasked(plain)).isEqualTo(plain)
    val scripted = "- fixture_scriptedTool:\n    amount: 12"
    assertThat(yaml.toolsYamlWithSecretsMasked(scripted)).isEqualTo(scripted)
  }

  @Test
  fun `tools YAML that does not decode is masked whole, since what it declares is unknown`() {
    // `appId` is required, so this list fails to decode while still holding the token.
    val missingAppId = "- ios_openApp:\n    arguments:\n      -sessionToken: $SESSION_TOKEN"

    assertThat(yaml.toolsYamlWithSecretsMasked(missingAppId)).isEqualTo(REDACTED_TOOL_ARG_PLACEHOLDER)
  }

  @Test
  fun `a self-heal log masks the failed replay's calls, short secrets included`() {
    val step = recordedStep(OPEN_APP_WITH_SECRETS)
    val openApp = step.recording!!.tools.single()
    val shortSecret = recordedStep("appId: $APP\narguments:\n  -pin: \"4821\"").recording!!.tools.single()
    val emitted = mutableListOf<TrailblazeLog>()
    val logger = TrailblazeLogger(LogEmitter { emitted += it }, ScreenStateLogger { "" })

    logger.logSelfHealInvoked(
      session = TrailblazeSession(sessionId = session, startTime = Clock.System.now()),
      promptStep = step,
      recordingResult = PromptRecordingResult.Failure(
        successfulTools = listOf(openApp),
        failedTool = shortSecret,
        failureResult = TrailblazeToolResult.Error.ExceptionThrown(
          errorMessage = "launch failed with -pin 4821",
          command = shortSecret.trailblazeTool,
        ),
      ),
      stepIndex = 0,
    )

    val written = TrailblazeJsonInstance.encodeToString(TrailblazeLog.serializer(), emitted.single())
    assertThat(written).doesNotContain(SESSION_TOKEN)
    assertThat(written).doesNotContain(OUTPUT_DIR)
    assertThat(written).doesNotContain("4821")
    assertThat(written).contains(PROMPT)
  }

  @Test
  fun `a one-character secret masks the failure result and keeps the self-heal log`() {
    val step = recordedStep(OPEN_APP_WITH_SECRETS)
    val oneChar = recordedStep("appId: $APP\narguments:\n  -pin: \"1\"").recording!!.tools.single()
    val emitted = mutableListOf<TrailblazeLog>()
    val logger = TrailblazeLogger(LogEmitter { emitted += it }, ScreenStateLogger { "" })

    logger.logSelfHealInvoked(
      session = TrailblazeSession(sessionId = session, startTime = Clock.System.now()),
      promptStep = step,
      recordingResult = PromptRecordingResult.Failure(
        successfulTools = emptyList(),
        failedTool = oneChar,
        failureResult = TrailblazeToolResult.Error.ExceptionThrown(errorMessage = "launch failed with -pin 1"),
      ),
      stepIndex = 0,
    )

    val heal = emitted.single() as TrailblazeLog.SelfHealInvokedLog
    val error = heal.recordingResult.failureResult as TrailblazeToolResult.Error.ExceptionThrown
    assertThat(error.errorMessage).isEqualTo("launch failed with -pin $REDACTED_TOOL_ARG_PLACEHOLDER")
    assertThat(heal.promptStep.prompt).isEqualTo(PROMPT)
  }

  private fun recordedStep(openAppBody: String): PromptStep =
    yaml.decodeTrail(
      "config: {}\ntrail:\n  - step: $PROMPT\n    recording:\n      ios:\n        - ios_openApp:\n" +
        openAppBody.prependIndent("            "),
      deviceClassifiers = listOf(TrailblazeDeviceClassifier("ios")),
    ).filterIsInstance<TrailYamlItem.PromptsTrailItem>().single().promptSteps.single()

  private companion object {
    const val APP = "com.example.app"
    const val PROMPT = "Open the app signed in"
    const val SESSION_TOKEN = "fixture-session-token-0451"
    const val OUTPUT_DIR = "/data/Containers/output-0451"
    val OPEN_APP_WITH_SECRETS = """
      appId: $APP
      arguments:
        -sessionToken: $SESSION_TOKEN
      environment:
        APP_OUTPUT_DIR: $OUTPUT_DIR
    """.trimIndent()
  }
}
