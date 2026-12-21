package xyz.block.trailblaze.host.axe

import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test

/** The pin the driver, `trailblaze axe install` and CI all read must name one coherent release. */
class AxePinTest {

  @Test
  fun `the pin names one version, AXe's own release archive for it, and a sha256`() {
    assertTrue(Regex("""\d+\.\d+\.\d+""").matches(AxePin.version), AxePin.version)
    assertTrue(
      AxePin.url.startsWith("https://github.com/cameroncooke/AXe/releases/download/v${AxePin.version}/"),
      AxePin.url,
    )
    assertTrue(Regex("[0-9a-f]{64}").matches(AxePin.sha256), AxePin.sha256)
  }

  @Test
  fun `versions compare number by number`() {
    assertTrue(AxePin.compareVersions("2.10.0", "2.9.0") > 0)
    assertTrue(AxePin.compareVersions("2.0.4", "2.1.1") < 0)
    assertTrue(AxePin.compareVersions("3.0", "2.99.99") > 0)
    assertEquals(0, AxePin.compareVersions("2.1", "2.1.0"))
    assertEquals(0, AxePin.compareVersions("2.1.1", "2.1.1"))
  }

  @Test
  fun `each version installs into a folder of its own`() {
    val root = AxePin.installRoot(File("/home/me"))
    assertEquals(File("/home/me/.trailblaze/tools/axe"), root)
    assertEquals(File("/home/me/.trailblaze/tools/axe/9.0.0/axe"), AxePin.installedBin("9.0.0", root))
  }

  @Test
  fun `the installer the CLI runs is bundled beside the pin`() {
    assertTrue(AxePin::class.java.getResource(AxePin.INSTALLER_RESOURCE) != null)
  }
}
