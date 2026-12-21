package xyz.block.trailblaze.toolcalls

import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlList
import com.charleskorn.kaml.YamlMap
import com.charleskorn.kaml.YamlNode
import com.charleskorn.kaml.YamlNull
import com.charleskorn.kaml.YamlScalar
import com.charleskorn.kaml.YamlTaggedNode
import xyz.block.trailblaze.agent.model.PromptRecordingResult
import xyz.block.trailblaze.yaml.DirectionStep
import xyz.block.trailblaze.yaml.PromptStep
import xyz.block.trailblaze.yaml.TrailYamlItem
import xyz.block.trailblaze.yaml.TrailblazeToolYamlWrapper
import xyz.block.trailblaze.yaml.TrailblazeYaml
import xyz.block.trailblaze.yaml.VerificationStep

/*
 * Masking for records written BEFORE a tool runs: an objective's start, an MCP request. A tool's
 * own log entry is masked by [toLogPayload] as it runs, and the session's logs are scrubbed of what
 * it registered then, but a record written earlier holds the call as authored.
 */

/**
 * This step as an objective log keeps it: each recorded call masked the way its own tool log is
 * ([toLogPayload]), so `ios_openApp`'s launch arguments don't reach the session in clear. A call
 * with nothing to mask is kept as is.
 */
fun PromptStep.withRecordingSecretsMasked(): PromptStep {
  val recording = recording ?: return this
  val tools = recording.tools.map { it.withSecretsMasked() }
  if (tools.indices.all { tools[it] === recording.tools[it] }) return this
  val maskedRecording = recording.copy(tools = tools)
  return when (this) {
    is DirectionStep -> copy(recording = maskedRecording)
    is VerificationStep -> copy(recording = maskedRecording)
  }
}

/** This replay failure as a self-heal log keeps it: its calls masked as in [withRecordingSecretsMasked]. */
fun PromptRecordingResult.Failure.withToolsMasked(): PromptRecordingResult.Failure =
  copy(successfulTools = successfulTools.map { it.withSecretsMasked() }, failedTool = failedTool.withSecretsMasked())

/** This call as its own tool log has it ([toLogPayload]); itself when that masks nothing. */
private fun TrailblazeToolYamlWrapper.withSecretsMasked(): TrailblazeToolYamlWrapper {
  val masked = trailblazeTool.toLogPayload()
  return if (masked.raw == trailblazeTool.toLogPayloadUnredacted().raw) this else copy(trailblazeTool = masked)
}

/**
 * [yaml], a list of tool calls in trail or `recording.tools` form, with every value its tools
 * declare secret masked: unchanged when it declares none, just the mask when it doesn't decode. For an MCP
 * `step`'s `tools`, which is logged as the request arrives.
 */
fun TrailblazeYaml.toolsYamlWithSecretsMasked(yaml: String): String {
  val items = runCatching { decodeTrail(yaml) }.getOrNull()
    ?: runCatching { listOf(TrailYamlItem.ToolTrailItem(decodeTools(yaml))) }.getOrNull()
    // What it declares can't be known, so none of it is kept: a call missing a required arg can
    // still hold a credential. The step's own error reply says why it was refused.
    ?: return REDACTED_TOOL_ARG_PLACEHOLDER
  return yamlWithSecretsMasked(yaml, items.declaredSensitiveValues())
}

/** The values this trail's tools declare secret, across its recordings, trailhead and tool items. */
fun List<TrailYamlItem>.declaredSensitiveValues(): Set<String> = buildSet {
  for (item in this@declaredSensitiveValues) {
    when (item) {
      is TrailYamlItem.PromptsTrailItem -> item.promptSteps.forEach { addAll(it.recording?.tools.orEmpty().sensitiveValues()) }
      is TrailYamlItem.TrailheadTrailItem -> addAll(item.trailhead.tools.orEmpty().sensitiveValues())
      is TrailYamlItem.ToolTrailItem -> addAll(item.tools.sensitiveValues())
      is TrailYamlItem.ConfigTrailItem -> Unit
    }
  }
}

/**
 * What each tool declares secret, by value or by naming the arg that holds it (`web_fillSecret`'s
 * `value`, any `password`). A value that is only a memory reference (`{{token}}`) names a secret
 * rather than holding one, so it stays in the copy; masking it would make the trail unrecordable.
 */
fun List<TrailblazeToolYamlWrapper>.sensitiveValues(): List<String> =
  flatMap { wrapper -> wrapper.trailblazeTool.declaredSecretValues() }

/**
 * [yaml] with every value in [secrets] masked, for a copy that is logged or persisted. Just the mask
 * when the masked text still parses to a value holding a secret: YAML can write one value several
 * ways (a quote or newline escaped differently in each place), and only the verbatim ones can be
 * found. Either way the copy holds the mask, which is what stops a recording being merged into it.
 */
fun yamlWithSecretsMasked(yaml: String, secrets: Collection<String>): String {
  val values = secrets.filter { it.isNotBlank() }
  if (values.isEmpty()) return yaml
  val masked = redactSensitiveValuesIn(yaml, values)
  val scalars = runCatching { Yaml.default.parseToYamlNode(masked) }.getOrNull()?.scalars()
  val clean = scalars != null && scalars.none { scalar -> values.any { it in scalar } }
  return if (clean) masked else REDACTED_TOOL_ARG_PLACEHOLDER
}

private fun YamlNode.scalars(): Sequence<String> = when (this) {
  is YamlScalar -> sequenceOf(content)
  is YamlMap -> entries.asSequence().flatMap { (key, value) -> sequenceOf(key.content) + value.scalars() }
  is YamlList -> items.asSequence().flatMap { it.scalars() }
  is YamlTaggedNode -> innerNode.scalars()
  is YamlNull -> emptySequence()
}
