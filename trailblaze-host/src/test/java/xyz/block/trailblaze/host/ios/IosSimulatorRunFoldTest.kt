package xyz.block.trailblaze.host.ios

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import xyz.block.trailblaze.exception.TrailblazeException
import xyz.block.trailblaze.host.axe.SimulatorFold.Outcome

/** A run on an iPhone Duo starts closed, and stops if it cannot. */
class IosSimulatorRunFoldTest {

  @Test
  fun `the simulator is closed before the run`() {
    val closed = mutableListOf<String>()

    startFoldableClosed("UDID-1", "iPhone Duo") { udid ->
      closed += udid
      Outcome.Done("closed")
    }

    assertEquals(listOf("UDID-1"), closed)
  }

  @Test
  fun `a simulator with nothing to close starts the run`() {
    startFoldableClosed("UDID-1", "iPhone 17") { null }
    startFoldableClosed("UDID-1", "iPhone Duo") { Outcome.DoesNotFold("one screen") }
  }

  @Test
  fun `a Duo that cannot be closed stops the run and says why`() {
    val failure = assertFailsWith<TrailblazeException> {
      startFoldableClosed("UDID-1", "iPhone Duo") { Outcome.Failed("axe hinge set timed out") }
    }

    assertTrue("axe hinge set timed out" in failure.message.orEmpty(), failure.message)
    assertTrue("UDID-1" in failure.message.orEmpty(), failure.message)
  }
}
