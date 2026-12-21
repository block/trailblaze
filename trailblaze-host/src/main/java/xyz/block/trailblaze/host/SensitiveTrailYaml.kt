package xyz.block.trailblaze.host

import xyz.block.trailblaze.toolcalls.declaredSensitiveValues
import xyz.block.trailblaze.toolcalls.sensitiveValues
import xyz.block.trailblaze.toolcalls.yamlWithSecretsMasked
import xyz.block.trailblaze.yaml.TrailYamlItem
import xyz.block.trailblaze.yaml.TrailblazeYaml
import xyz.block.trailblaze.yaml.unified.TrailDocument

/**
 * [yaml] as a session-start log keeps it: persisted and shown in reports, so the values its tools
 * declare secret (`ios_openApp`'s launch arguments, a sign-in's password) are masked. Execution keeps the original.
 */
internal fun TrailblazeYaml.persistedTrailYaml(yaml: String, decoded: List<TrailYamlItem>): String =
  yamlWithSecretsMasked(yaml, declaredSensitiveValues(yaml, decoded))

/**
 * The values [yaml]'s tools declare secret. [decoded] is what runs on this device; a unified trail's
 * recordings for every other device are read from the document as well, since all of it is kept.
 */
internal fun TrailblazeYaml.declaredSensitiveValues(yaml: String, decoded: List<TrailYamlItem>): Set<String> {
  val everyRecording = (runCatching { decodeTrailDocument(yaml) }.getOrNull() as? TrailDocument.Unified)
    ?.trail?.let { trail -> listOfNotNull(trail.trailhead) + trail.trail }
    ?.flatMap { step -> step.recordings.values.flatten() }
    .orEmpty()
  return decoded.declaredSensitiveValues() + everyRecording.sensitiveValues()
}
