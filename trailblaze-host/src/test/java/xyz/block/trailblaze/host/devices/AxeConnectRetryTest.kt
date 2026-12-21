package xyz.block.trailblaze.host.devices

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import xyz.block.trailblaze.host.axe.AxeCli

class AxeConnectRetryTest {
  private val notReady = AxeCli.Result(1, "", "Error: No translation object returned for simulator.")
  private val ready = AxeCli.Result(0, "{}", "")

  @Test
  fun `a screen that becomes readable soon after a SpringBoard restart connects`() {
    var now = 0L
    val answers = ArrayDeque(listOf(notReady, notReady, ready))

    val result = TrailblazeDeviceService.describeUiOnceReady(
      nanoTime = { now },
      sleep = { now += it * 1_000_000 },
    ) { answers.removeFirst() }

    assertTrue(result.success)
    assertTrue(answers.isEmpty())
  }

  @Test
  fun `a screen that never becomes readable fails after the retry window`() {
    var now = 0L
    var attempts = 0

    val result = TrailblazeDeviceService.describeUiOnceReady(
      nanoTime = { now },
      sleep = { now += it * 1_000_000 },
    ) { attempts++; notReady }

    assertFalse(result.success)
    assertEquals(notReady.stderr, result.stderr)
    assertTrue(now >= 10_000L * 1_000_000)
    assertTrue(attempts in 2..50)
  }

  private fun root(width: Int, height: Int) = AxeCli.Result(
    0,
    """[{"role": "AXApplication", "frame": {"x": 0, "y": 0, "width": $width, "height": $height}}]""",
    "",
  )

  @Test
  fun `a screen described as 0x0 at first connects with its real size`() {
    var now = 0L
    val answers = ArrayDeque(listOf(root(0, 0), root(402, 0), root(402, 874)))

    val bounds = TrailblazeDeviceService.axeScreenBounds(
      udid = "sim",
      nanoTime = { now },
      sleep = { now += it * 1_000_000 },
    ) { answers.removeFirst() }

    assertEquals(402 to 874, bounds?.let { it.width to it.height })
    assertTrue(answers.isEmpty())
  }

  @Test
  fun `a 0x0 screen that then fails to read keeps retrying until it has a size`() {
    var now = 0L
    val answers = ArrayDeque(listOf(root(0, 0), notReady, root(402, 874)))

    val bounds = TrailblazeDeviceService.axeScreenBounds(
      udid = "sim",
      nanoTime = { now },
      sleep = { now += it * 1_000_000 },
    ) { answers.removeFirst() }

    assertEquals(402 to 874, bounds?.let { it.width to it.height })
    assertTrue(answers.isEmpty())
  }

  @Test
  fun `a screen still described as 0x0 after the retry window is refused with the reason`() {
    var now = 0L

    val refusal = assertFailsWith<IllegalStateException> {
      TrailblazeDeviceService.axeScreenBounds(
        udid = "sim",
        nanoTime = { now },
        sleep = { now += it * 1_000_000 },
      ) { root(0, 0) }
    }

    assertContains(refusal.message.orEmpty(), "describes its screen as 0x0")
    assertTrue(now >= 10_000L * 1_000_000)
  }
}
