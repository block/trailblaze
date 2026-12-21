package xyz.block.trailblaze.toolcalls.commands.memory

import java.io.ByteArrayOutputStream
import java.io.PrintStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import xyz.block.trailblaze.AgentMemory
import xyz.block.trailblaze.toolcalls.commands.StringEvaluationTrailblazeTool
import xyz.block.trailblaze.util.Console
import xyz.block.trailblaze.utils.ElementComparator
import xyz.block.trailblaze.utils.NoOpElementComparator

class RememberWithAiTrailblazeToolTest {

  private val comparator = object : ElementComparator by NoOpElementComparator {
    override fun evaluateString(query: String) =
      StringEvaluationTrailblazeTool(reason = "The field shows s3cret-ai-value.", result = "s3cret-ai-value")
  }

  @Test
  fun `the text log names the variable but never the value or the reason quoting it`() {
    val memory = AgentMemory()

    val log = captureConsoleLog {
      RememberWithAiTrailblazeTool(prompt = "What is the code?", variable = "pairingCode").execute(memory, comparator)
    }

    assertTrue(log.contains("pairingCode"))
    assertFalse(log.contains("s3cret-ai-value"))
    assertEquals("s3cret-ai-value", memory.variables["pairingCode"])
  }

  /** `Console` caches its streams at init, so its private fields are swapped rather than `System.out`. */
  private fun captureConsoleLog(block: () -> Unit): String {
    val capture = ByteArrayOutputStream()
    val stream = PrintStream(capture, /* autoFlush = */ true, Charsets.UTF_8)
    val fields = listOf("out", "userOut").map { Console::class.java.getDeclaredField(it).apply { isAccessible = true } }
    val originals = fields.map { it.get(Console) }
    fields.forEach { it.set(Console, stream) }
    try {
      block()
    } finally {
      fields.zip(originals).forEach { (field, original) -> field.set(Console, original) }
    }
    return capture.toString(Charsets.UTF_8)
  }
}
