package xyz.block.trailblaze.host

import com.charleskorn.kaml.UnknownPropertyException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import xyz.block.trailblaze.agent.trail.toJsonArgs
import xyz.block.trailblaze.api.SelectorDialect
import xyz.block.trailblaze.api.TrailblazeNodeSelector
import xyz.block.trailblaze.yaml.TrailblazeYaml
import xyz.block.trailblaze.yaml.unified.UnifiedTrail

/**
 * `trailblaze check` gate on keys the runtime silently ignores, so a trail cannot pass while testing
 * less than it says:
 *
 *  - **Two driver matchers on one selector** (FATAL): [TrailblazeNodeSelector.driverMatch] uses the
 *    first non-null matcher, so every other one is ignored.
 *  - **Unknown key** (advisory): runtime decoding is lenient, so a misspelled or stale key in a
 *    closed shape (a selector, a class-backed tool's args, `config:`) is dropped; a dropped
 *    `textRegex` turns an assert into "some node exists". Caught by decoding again with the strict
 *    parser. Tools with no class on the classpath keep raw args; recording type-validation covers
 *    those. A warning because consumer corpora already carry such keys and `check` exits non-zero on
 *    any fatal finding; flip it to fatal once they are cleaned up.
 */
object TrailKeyLint {

  /** Env kill-switch: `1`/`true` (case-insensitive) skips the gate entirely. */
  const val DISABLE_ENV_VAR: String = "TRAILBLAZE_DISABLE_TRAIL_KEY_GATE"

  // Declaration order, which is the order `driverMatch` tries them in.
  private val DRIVER_MATCHER_KEYS: List<String> =
    TrailblazeNodeSelector.serializer().descriptor.let { d -> (0 until d.elementsCount).map(d::getElementName) }
      .filter { SelectorDialect.fromYamlKey(it) != null }

  data class Finding(
    val trailRelPath: String,
    val unknownKey: String?,
    val multiMatchers: List<String>,
  )

  /** PURE apart from [strictDecoder]. [trail] is the lenient decode of [text]. */
  fun lint(
    trailRelPath: String,
    text: String,
    trail: UnifiedTrail,
    strictDecoder: TrailblazeYaml,
  ): Finding? {
    val unknownKey = unknownKeyProblem(text, strictDecoder)
    val multiMatchers = buildList {
      val steps = listOf("trailhead" to trail.trailhead) +
        trail.trail.mapIndexed { i, step -> "step ${i + 1}" to step }
      for ((stepLabel, step) in steps) {
        step?.recordings?.forEach { (leg, tools) ->
          tools.forEach { tool ->
            multiMatcherSelectors(tool.toJsonArgs()).forEach { keys ->
              add(
                "$stepLabel [$leg] ${tool.name}: one selector sets ${keys.joinToString(" and ")}. " +
                  "Only ${keys.first()} is matched; the rest is ignored. Keep one driver matcher per " +
                  "selector, and split the recording leg per platform if each needs its own.",
              )
            }
          }
        }
      }
    }
    return if (unknownKey == null && multiMatchers.isEmpty()) null else Finding(trailRelPath, unknownKey, multiMatchers)
  }

  /** Lenient decoding already succeeded, so a strict failure is a key the runtime drops. */
  private fun unknownKeyProblem(text: String, strictDecoder: TrailblazeYaml): String? {
    val failure = runCatching { strictDecoder.decodeTrailDocument(text) }.exceptionOrNull() ?: return null
    val unknown = generateSequence(failure) { it.cause }.filterIsInstance<UnknownPropertyException>().firstOrNull()
      ?: return "fails strict decoding: ${failure.message}"
    return "line ${unknown.line}: unknown key '${unknown.propertyName}', which the runtime silently drops. " +
      "Known keys here: ${unknown.validPropertyNames.sorted().joinToString(", ")}. " +
      "Only the first unknown key in a trail is reported."
  }

  /** Each object holding more than one driver-matcher key, as those keys in `driverMatch` order. */
  private fun multiMatcherSelectors(args: JsonElement): List<List<String>> {
    val hits = mutableListOf<List<String>>()
    fun walk(element: JsonElement) {
      when (element) {
        is JsonObject -> {
          val matchers = DRIVER_MATCHER_KEYS.filter { element[it] is JsonObject }
          if (matchers.size > 1) hits.add(matchers)
          element.values.forEach(::walk)
        }
        is JsonArray -> element.forEach(::walk)
        else -> Unit
      }
    }
    walk(args)
    return hits
  }

  fun renderWarnings(findings: List<Finding>): String = buildString {
    val unknown = findings.filter { it.unknownKey != null }.sortedBy { it.trailRelPath }
    appendLine("── trail-key gate (warning) ───────────────────────────────────")
    appendLine("${unknown.size} trail(s) carry a key the runtime ignores, so they test less than they say.")
    unknown.forEach { appendLine("  WARN ${it.trailRelPath}: ${it.unknownKey}") }
    appendLine("")
    appendLine("Silence with $DISABLE_ENV_VAR=1.")
  }

  fun renderFailures(findings: List<Finding>): String = buildString {
    val multi = findings.filter { it.multiMatchers.isNotEmpty() }.sortedBy { it.trailRelPath }
    appendLine("── trail-key gate (FATAL) ─────────────────────────────────────")
    appendLine("${multi.size} trail(s) have a selector with more than one driver matcher.")
    multi.forEach { finding -> finding.multiMatchers.forEach { appendLine("  FAIL ${finding.trailRelPath}: $it") } }
    appendLine("")
    appendLine("Silence with $DISABLE_ENV_VAR=1.")
  }
}
