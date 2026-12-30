package xyz.block.trailblaze.llm

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LlmRequestUsageAndCostTest {

  private val anthropicModel = TrailblazeLlmModel(
    trailblazeLlmProvider = TrailblazeLlmProvider.ANTHROPIC,
    modelId = "claude-sonnet-4-5",
    inputCostPerOneMillionTokens = 3.0,
    outputCostPerOneMillionTokens = 15.0,
    cachedInputCostPerOneMillionTokens = 0.30,
    contextLength = 200_000L,
    maxOutputTokens = 8_192L,
    capabilityIds = emptyList(),
  )

  private val openaiModel = TrailblazeLlmModel(
    trailblazeLlmProvider = TrailblazeLlmProvider.OPENAI,
    modelId = "gpt-4o",
    inputCostPerOneMillionTokens = 2.5,
    outputCostPerOneMillionTokens = 10.0,
    cachedInputCostPerOneMillionTokens = 1.25,
    contextLength = 128_000L,
    maxOutputTokens = 16_384L,
    capabilityIds = emptyList(),
  )

  @Test
  fun `anthropic does not subtract cacheReadInputTokens from inputTokens`() {
    // Anthropic API reports input_tokens excluding cache_read_input_tokens and cache_creation_input_tokens.
    val promptCost = LlmRequestUsageAndCost.calculatePromptCost(
      inputTokens = 50L,
      cacheReadInputTokens = 2_000L,
      model = anthropicModel,
    )
    // Expected: 50 * 3.0 / 1M + 2000 * 0.30 / 1M = 0.00015 + 0.00060 = 0.00075
    assertEquals(0.00075, promptCost, absoluteTolerance = 1e-9)

    val usage = LlmRequestUsageAndCost(
      trailblazeLlmModel = anthropicModel,
      inputTokens = 50L,
      outputTokens = 100L,
      cacheReadInputTokens = 2_000L,
      cacheCreationInputTokens = 100L,
      promptCost = promptCost,
      completionCost = 100L * 15.0 / 1_000_000.0,
    )
    assertEquals(50L, usage.nonCachedInputTokens)
    assertTrue(usage.promptCost > 0.0)
    assertTrue(usage.totalCost > 0.0)
  }

  @Test
  fun `anthropic with inputTokens greater than cacheReadInputTokens still does not subtract`() {
    val promptCost = LlmRequestUsageAndCost.calculatePromptCost(
      inputTokens = 5_000L,
      cacheReadInputTokens = 2_000L,
      model = anthropicModel,
    )
    // Expected: 5000 * 3.0 / 1M + 2000 * 0.30 / 1M = 0.015 + 0.0006 = 0.0156
    assertEquals(0.0156, promptCost, absoluteTolerance = 1e-9)

    val usage = LlmRequestUsageAndCost(
      trailblazeLlmModel = anthropicModel,
      inputTokens = 5_000L,
      outputTokens = 100L,
      cacheReadInputTokens = 2_000L,
      promptCost = promptCost,
      completionCost = 0.0,
    )
    assertEquals(5_000L, usage.nonCachedInputTokens)
  }

  @Test
  fun `openai subtracts cacheReadInputTokens from inputTokens and clamps at zero`() {
    val promptCost = LlmRequestUsageAndCost.calculatePromptCost(
      inputTokens = 5_000L,
      cacheReadInputTokens = 2_000L,
      model = openaiModel,
    )
    // Expected: 3000 * 2.5 / 1M + 2000 * 1.25 / 1M = 0.0075 + 0.0025 = 0.01
    assertEquals(0.01, promptCost, absoluteTolerance = 1e-9)

    val usage = LlmRequestUsageAndCost(
      trailblazeLlmModel = openaiModel,
      inputTokens = 5_000L,
      outputTokens = 100L,
      cacheReadInputTokens = 2_000L,
      promptCost = promptCost,
      completionCost = 0.0,
    )
    assertEquals(3_000L, usage.nonCachedInputTokens)

    // Defensive clamp if cacheReadInputTokens exceeds inputTokens on non-Anthropic providers
    val clampedCost = LlmRequestUsageAndCost.calculatePromptCost(
      inputTokens = 100L,
      cacheReadInputTokens = 500L,
      model = openaiModel,
    )
    assertEquals(500L * 1.25 / 1_000_000.0, clampedCost, absoluteTolerance = 1e-9)
  }

  @Test
  fun `zero cached tokens preserves existing behavior`() {
    assertEquals(
      0.0,
      LlmRequestUsageAndCost.calculatePromptCost(0L, 0L, anthropicModel),
      absoluteTolerance = 1e-9,
    )
    assertEquals(
      0.003,
      LlmRequestUsageAndCost.calculatePromptCost(1_000L, 0L, anthropicModel),
      absoluteTolerance = 1e-9,
    )
    assertEquals(
      0.0025,
      LlmRequestUsageAndCost.calculatePromptCost(1_000L, 0L, openaiModel),
      absoluteTolerance = 1e-9,
    )
  }

  @Test
  fun `session usage computes valid cacheHitPercentage and non-cached count for anthropic`() {
    val session = LlmSessionUsageAndCost(
      llmModel = anthropicModel,
      averageDurationMillis = 1000.0,
      totalCostInUsDollars = 0.01,
      totalRequestCount = 1,
      totalInputTokens = 50L,
      totalOutputTokens = 100L,
      averageInputTokens = 50.0,
      averageOutputTokens = 100.0,
      totalCacheReadInputTokens = 2_000L,
      totalCacheCreationInputTokens = 100L,
    )
    // 2000 / (50 + 2000 + 100) * 100 = 93.023255...%
    assertEquals(2_000.0 / 2_150.0 * 100.0, session.cacheHitPercentage, absoluteTolerance = 1e-6)
    val debug = session.debugString()
    assertTrue(debug.contains("Non-cached: 50"), "Expected non-cached 50 in:\n$debug")
  }
}
