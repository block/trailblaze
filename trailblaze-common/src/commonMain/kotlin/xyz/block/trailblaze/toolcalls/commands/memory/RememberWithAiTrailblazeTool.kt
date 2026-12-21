package xyz.block.trailblaze.toolcalls.commands.memory

import ai.koog.agents.core.tools.annotations.LLMDescription
import kotlinx.serialization.Serializable
import xyz.block.trailblaze.AgentMemory
import xyz.block.trailblaze.toolcalls.TrailblazeToolClass
import xyz.block.trailblaze.toolcalls.TrailblazeToolResult
import xyz.block.trailblaze.utils.ElementComparator
import xyz.block.trailblaze.util.Console

@Serializable
@TrailblazeToolClass("rememberWithAi")
@LLMDescription(
  """
Remember some data about the current screen using the natural-language prompt, then save it under
the variable name for future test operations.
      """,
)
data class RememberWithAiTrailblazeTool(
  val prompt: String,
  val variable: String,
) : MemoryTrailblazeTool {
  override fun execute(
    memory: AgentMemory,
    elementComparator: ElementComparator,
  ): TrailblazeToolResult {
    // {{var}}/${var} tokens are resolved by the dispatch boundary (interpolateMemoryInTool)
    // before execute() runs, so the prompt arrives resolved here.
    val evaluation = elementComparator.evaluateString(prompt)
    // Neither the result nor the reason is logged: the reason usually quotes the remembered value.
    Console.log("rememberWithAi: remembering a value for $variable")

    memory.remember(variable, evaluation.result)
    return TrailblazeToolResult.Success()
  }
}
