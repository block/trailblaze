package xyz.block.trailblaze.toolcalls.commands.memory

import ai.koog.agents.core.tools.annotations.LLMDescription
import kotlinx.serialization.Serializable
import xyz.block.trailblaze.api.TrailblazeNodeSelector
import xyz.block.trailblaze.toolcalls.ExecutableTrailblazeTool
import xyz.block.trailblaze.toolcalls.ReadOnlyTrailblazeTool
import xyz.block.trailblaze.toolcalls.TrailblazeToolClass
import xyz.block.trailblaze.toolcalls.TrailblazeToolExecutionContext
import xyz.block.trailblaze.toolcalls.TrailblazeToolResult

@Serializable
@TrailblazeToolClass(
  name = "rememberTextBySelector",
  surfaceToLlm = false,
)
@LLMDescription(
  "Captures the text of the element matching a selector into a memory variable, with no LLM call. " +
    "With `captureRegex`, stores only the regex's first capture group.",
)
/**
 * ----- DO NOT GIVE THIS TOOL TO THE LLM -----
 *
 * The deterministic counterpart to [RememberTextTrailblazeTool]. Where `rememberText` describes the
 * element in natural language and spends an LLM call to pick a locator, this names the element with
 * the same [TrailblazeNodeSelector] grammar `assertVisibleBySelector` / `findSelectorMatches` use and reads
 * its text straight off the captured tree. Zero LLM calls, so a capture replays on a
 * recording-only leg and on iOS, where the prompt path's locator step fails outright.
 *
 * `rememberText` is unchanged and still the right tool when the value can only be described, not
 * selected.
 */
data class RememberTextBySelectorTrailblazeTool(
  val reason: String? = null,
  /** Selector for the element whose text is captured. Required — [execute] enforces non-null. */
  val nodeSelector: TrailblazeNodeSelector? = null,
  /** Memory variable name the captured text is stored under. */
  val variable: String,
  /**
   * Optional regex searched for in the captured text; only its first capture group is stored, so
   * `#(\w+)` keeps `UTHB` from `Receipt #UTHB`. No match, or no group, fails the step.
   */
  val captureRegex: String? = null,
) : ExecutableTrailblazeTool, ReadOnlyTrailblazeTool {

  override suspend fun execute(
    toolExecutionContext: TrailblazeToolExecutionContext,
  ): TrailblazeToolResult {
    val text = when (val capture = captureSelectorText(TOOL_NAME, toolExecutionContext, nodeSelector)) {
      is SelectorTextCapture.Failed -> return capture.error
      is SelectorTextCapture.Captured -> capture.text
    }
    val value = if (captureRegex == null) {
      text
    } else {
      val regex = try {
        Regex(captureRegex)
      } catch (e: IllegalArgumentException) {
        return failure("invalid captureRegex '$captureRegex': ${e.message}")
      }
      val match = regex.find(text)
        ?: return failure(
          "captureRegex '$captureRegex' did not match the element's text " +
            renderCaptured(toolExecutionContext, variable, text) + ".",
        )
      if (match.groups.size < 2) {
        return failure(
          "captureRegex '$captureRegex' has no capture group; wrap the part to keep in ( ).",
        )
      }
      match.groups[1]?.value?.takeIf { it.isNotEmpty() }
        ?: return failure("captureRegex '$captureRegex' group 1 captured no text.")
    }
    toolExecutionContext.memory.remember(variable, value)
    return TrailblazeToolResult.Success(
      message = "$TOOL_NAME: remembered $variable = " +
        renderCaptured(toolExecutionContext, variable, value),
    )
  }
}

private fun failure(message: String) =
  TrailblazeToolResult.Error.ExceptionThrown(errorMessage = "$TOOL_NAME: $message")

private const val TOOL_NAME = "rememberTextBySelector"
