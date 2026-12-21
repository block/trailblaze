package xyz.block.trailblaze.host.axe

import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** What the daemon reads back from an installer run: the installed axe, or the installer's error. */
class AxeInstallerTest {

  private fun installer(body: String): List<String> = listOf("bash", "-c", body)

  @Test
  fun `a successful install names the axe it printed last`() {
    val outcome = AxeInstaller.runInstaller(
      installer("printf '%s\\n' 'Downloading AXe' >&2; printf '%s\\n' /tools/axe/2.1.1/axe"),
    )

    assertEquals(File("/tools/axe/2.1.1/axe"), outcome.axe)
    assertNull(outcome.error)
  }

  @Test
  fun `streaming the progress still names the installed axe`() {
    val outcome = AxeInstaller.runInstaller(
      installer("printf '%s\\n' 'Downloading AXe' >&2; printf '%s\\n' /tools/axe/2.1.1/axe"),
      streamProgress = true,
    )

    assertEquals(File("/tools/axe/2.1.1/axe"), outcome.axe)
    assertNull(outcome.error)
  }

  @Test
  fun `a failed install carries the installer's own error`() {
    val outcome = AxeInstaller.runInstaller(
      installer(
        "printf '%s\\n' 'Downloading AXe 2.1.1' >&2; " +
          "printf '%s\\n' 'ERROR: the AXe 2.1.1 download does not match its pinned checksum.' >&2; exit 1",
      ),
    )

    assertNull(outcome.axe)
    assertEquals(
      "Downloading AXe 2.1.1 ERROR: the AXe 2.1.1 download does not match its pinned checksum.",
      outcome.error,
    )
  }

  @Test
  fun `an installer past its deadline is stopped and reported`() {
    val outcome = AxeInstaller.runInstaller(installer("sleep 30"), maxSeconds = 1)

    assertNull(outcome.axe)
    assertEquals("the AXe installer was still running after 1s", outcome.error)
  }
}
