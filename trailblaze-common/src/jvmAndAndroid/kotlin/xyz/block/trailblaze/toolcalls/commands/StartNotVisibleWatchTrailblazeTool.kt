package xyz.block.trailblaze.toolcalls.commands

import ai.koog.agents.core.tools.annotations.LLMDescription
import kotlinx.serialization.Serializable
import xyz.block.trailblaze.api.DriverNodeMatch
import xyz.block.trailblaze.api.TrailblazeNodeSelector
import xyz.block.trailblaze.devices.TrailblazeDevicePlatform
import xyz.block.trailblaze.toolcalls.ExecutableTrailblazeTool
import xyz.block.trailblaze.toolcalls.TrailblazeToolClass
import xyz.block.trailblaze.toolcalls.TrailblazeToolExecutionContext
import xyz.block.trailblaze.toolcalls.TrailblazeToolResult
import xyz.block.trailblaze.toolcalls.commands.AssertNotVisibleWithTextTrailblazeTool.Companion.toLenientPattern

@Serializable
@TrailblazeToolClass(
  name = "startNotVisibleWatch",
  isVerification = true,
)
@LLMDescription(
  """
Use when something must NEVER appear while upcoming steps run, even briefly (an error banner during
a save, a spinner that must not flicker). Call this BEFORE the action, then endNotVisibleWatch with
the same id after it; the end fails if the element showed up at any moment in between.
assertNotVisibleWithText cannot do this: it checks one moment and passes once the element is gone.
""",
)
/**
 * Unlike [AssertNotVisibleBySelectorTrailblazeTool], which waits for an element to be gone at one
 * moment, a watch fails [EndNotVisibleWatchTrailblazeTool] if the element was seen at ANY point
 * between the two calls, including a brief flash. Android's accessibility driver captures on every
 * UI event; iOS polls the hierarchy back to back, so a flash shorter than one capture can be
 * missed there. Any other driver fails the start rather than pass a watch it cannot keep.
 */
data class StartNotVisibleWatchTrailblazeTool(
  @param:LLMDescription("Names this watch; pass the same id to endNotVisibleWatch. Several watches can run at once.")
  val id: String,
  @param:LLMDescription(
    "The element's whole text, matched case-insensitively ('Couldn.t save.*' for a prefix). The element " +
      "is not on screen, so it has no ref.",
  )
  val text: String? = null,
  /** Wins over [text]. Selector params are left out of the LLM's schema, so only trails set it. */
  val nodeSelector: TrailblazeNodeSelector? = null,
) : ExecutableTrailblazeTool {
  override suspend fun execute(toolExecutionContext: TrailblazeToolExecutionContext): TrailblazeToolResult {
    val selector = selectorFor(toolExecutionContext.trailblazeDeviceInfo.platform)
      ?: return TrailblazeToolResult.Error.ExceptionThrown(
        errorMessage = if (text == null) {
          "startNotVisibleWatch needs text or nodeSelector."
        } else {
          "startNotVisibleWatch is not supported on this driver."
        },
      )
    val agent = toolExecutionContext.maestroTrailblazeAgent
    val probe = agent?.notVisibleWatchProbe(selector)
      ?: return TrailblazeToolResult.Error.ExceptionThrown(
        errorMessage = "startNotVisibleWatch is not supported on this driver, or for this selector " +
          "on it: ${selector.description()}",
      )
    return agent.notVisibleWatches.start("${toolExecutionContext.sessionProvider.invoke().sessionId.value}/$id", selector.description(), probe)
  }

  internal fun selectorFor(platform: TrailblazeDevicePlatform): TrailblazeNodeSelector? =
    nodeSelector ?: text?.let { selectorForText(it, platform) }

  private fun selectorForText(text: String, platform: TrailblazeDevicePlatform): TrailblazeNodeSelector? =
    when (platform) {
      TrailblazeDevicePlatform.ANDROID -> DriverNodeMatch.AndroidAccessibility(textRegex = toLenientPattern(text))
      TrailblazeDevicePlatform.IOS -> DriverNodeMatch.IosMaestro(textRegex = toLenientPattern(text))
      else -> null
    }?.let { TrailblazeNodeSelector.withMatch(it) }
}
