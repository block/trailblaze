package xyz.block.trailblaze.toolcalls.commands

import ai.koog.agents.core.tools.annotations.LLMDescription
import kotlinx.serialization.Serializable
import xyz.block.trailblaze.toolcalls.ExecutableTrailblazeTool
import xyz.block.trailblaze.toolcalls.TrailblazeToolClass
import xyz.block.trailblaze.toolcalls.TrailblazeToolExecutionContext
import xyz.block.trailblaze.toolcalls.TrailblazeToolResult

@Serializable
@TrailblazeToolClass(
  name = "endNotVisibleWatch",
  isVerification = true,
)
@LLMDescription(
  "Ends the watch startNotVisibleWatch began with this id; call it after the action the watch " +
    "covers. Fails if the element was visible at any point since the start, or if the screen was " +
    "never captured completely.",
)
/** Fails for an id that is not running. See [StartNotVisibleWatchTrailblazeTool]. */
data class EndNotVisibleWatchTrailblazeTool(
  @param:LLMDescription("The id given to startNotVisibleWatch.")
  val id: String,
) : ExecutableTrailblazeTool {
  override suspend fun execute(toolExecutionContext: TrailblazeToolExecutionContext): TrailblazeToolResult {
    val agent = toolExecutionContext.maestroTrailblazeAgent
      ?: return TrailblazeToolResult.Error.ExceptionThrown(
        errorMessage = "endNotVisibleWatch is not supported on this driver.",
      )
    return agent.notVisibleWatches.end("${toolExecutionContext.sessionProvider.invoke().sessionId.value}/$id")
  }
}
