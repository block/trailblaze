package xyz.block.trailblaze.cli

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * Contract for the trail-key half of [CheckCommand.runTrailLintPhase]: a selector carrying two driver
 * matchers FAILS the build, and a key the lenient runtime decode would drop WARNS, each naming the key,
 * so an assert that matches less than it says is reported at check time instead of shipping silently.
 */
class CheckCommandTrailKeyPhaseTest {

  private val command = CheckCommand()

  private fun capturingStderr(block: () -> Unit): String {
    val captured = ByteArrayOutputStream()
    val original = System.err
    System.setErr(PrintStream(captured, true))
    try {
      block()
    } finally {
      System.setErr(original)
    }
    return captured.toString()
  }

  private fun trailSelecting(selectorBody: String): String =
    """
    |trail:
    |- step: The checkout button is visible.
    |  recording:
    |    android:
    |    - assertVisibleBySelector:
    |        nodeSelector:
    |$selectorBody
    """.trimMargin()

  private fun runPhaseOn(trail: String, trailKeyGateEnabled: Boolean = true): Pair<Int, String> {
    val workspace = Files.createTempDirectory("trailblaze-check-key").toFile()
    try {
      File(workspace, "trails/flows").mkdirs()
      File(workspace, "trails/flows/example.trail.yaml").writeText(trail)
      var exit = -1
      val stderr = capturingStderr {
        exit = command.runTrailLintPhase(workspace, trailKeyGateEnabled = trailKeyGateEnabled)
      }
      return exit to stderr
    } finally {
      workspace.deleteRecursively()
    }
  }

  private val oneMatcher = """
    |          androidAccessibility:
    |            textRegex: Checkout
  """.trimMargin()

  @Test
  fun `a selector with one known matcher passes`() {
    val (exit, stderr) = runPhaseOn(trailSelecting(oneMatcher))
    assertEquals(CheckCommand.EXIT_OK, exit)
    assertFalse(stderr.contains("trail-key"), "a clean trail must produce no trail-key output: $stderr")
  }

  @Test
  fun `a misspelled selector key warns and names the key`() {
    val (exit, stderr) = runPhaseOn(
      trailSelecting(
        """
        |          androidAccessibility:
        |            accessibilityTextRegex: Checkout
        """.trimMargin(),
      ),
    )
    // Advisory until consumer corpora drop the stale keys they already carry; see [TrailKeyLint].
    assertEquals(CheckCommand.EXIT_OK, exit, stderr)
    assertContains(stderr, "trail-key gate (warning)")
    assertContains(stderr, "WARN flows/example.trail.yaml: line 8: unknown key 'accessibilityTextRegex'")
    assertContains(stderr, "textRegex")
  }

  @Test
  fun `a selector with two driver matchers fails and names both`() {
    val (exit, stderr) = runPhaseOn(
      trailSelecting(
        """
        |$oneMatcher
        |          androidMaestro:
        |            textRegex: Pay
        """.trimMargin(),
      ),
    )
    assertEquals(CheckCommand.EXIT_TYPE_ERROR, exit, stderr)
    assertContains(stderr, "trail-key gate (FATAL)")
    assertContains(stderr, "step 1 [android] assertVisibleBySelector: one selector sets androidAccessibility and androidMaestro")
    assertContains(stderr, "Only androidAccessibility is matched")
  }

  @Test
  fun `the kill-switch silences the gate`() {
    val (exit, stderr) = runPhaseOn(
      trailSelecting(
        """
        |$oneMatcher
        |          androidMaestro:
        |            textRegex: Pay
        """.trimMargin(),
      ),
      trailKeyGateEnabled = false,
    )
    assertEquals(CheckCommand.EXIT_OK, exit, stderr)
    assertFalse(stderr.contains("trail-key"), stderr)
  }
}
