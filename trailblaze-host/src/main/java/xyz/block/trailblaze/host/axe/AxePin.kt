package xyz.block.trailblaze.host.axe

import java.io.File
import java.util.Properties

/**
 * The AXe version the iOS AXe driver is tested on, read from `axe-pin.properties` beside this class:
 * [version], AXe's own release archive for it ([url]) and that archive's [sha256]. The driver runs
 * this version or a newer one, never an older one; CI and [INSTALL_COMMAND] install exactly this
 * one. CI's installer reads the same file, so bumping AXe is an edit to that file alone.
 *
 * AXe is GPL-3.0 and is never bundled: Trailblaze runs a separately installed `axe`.
 * [INSTALL_COMMAND] fetches exactly this release into [installedBin], where [AxeCli] looks first.
 */
object AxePin {

  /** Absolute, so a release build that moves this class to another package still finds them. */
  private const val RESOURCE_DIR = "/xyz/block/trailblaze/host/axe"

  /** The installer bundled beside the pin, the same script CI runs. */
  const val INSTALLER_RESOURCE = "$RESOURCE_DIR/install-axe.sh"

  private val pin: Properties = Properties().apply {
    val stream = AxePin::class.java.getResourceAsStream("$RESOURCE_DIR/axe-pin.properties")
      ?: error("axe-pin.properties is missing from the build")
    stream.use(::load)
  }

  private fun required(key: String): String =
    pin.getProperty(key)?.trim()?.takeIf { it.isNotEmpty() } ?: error("axe-pin.properties has no $key")

  val version: String = required("version")
  val url: String = required("url")
  val sha256: String = required("sha256")

  /** Installs the pinned AXe where [AxeCli] finds it. */
  const val INSTALL_COMMAND = "trailblaze axe install"

  /**
   * Compares two dotted versions number by number, a missing part counting as 0, so 2.10.0 is newer
   * than 2.9.0 and 2.1 equals 2.1.0. Negative when [a] is older than [b].
   */
  fun compareVersions(a: String, b: String): Int {
    val left = a.split('.').map { it.toIntOrNull() ?: 0 }
    val right = b.split('.').map { it.toIntOrNull() ?: 0 }
    for (i in 0 until maxOf(left.size, right.size)) {
      val diff = left.getOrElse(i) { 0 }.compareTo(right.getOrElse(i) { 0 })
      if (diff != 0) return diff
    }
    return 0
  }

  /**
   * Where [INSTALL_COMMAND] puts each AXe version, one folder per version. Under the home directory
   * rather than `TRAILBLAZE_HOME`: an installed tool serves every daemon on the machine.
   */
  fun installRoot(home: File = File(System.getProperty("user.home"))): File = File(home, ".trailblaze/tools/axe")

  /** The `axe` [INSTALL_COMMAND] installs for [forVersion]. */
  fun installedBin(forVersion: String = version, root: File = installRoot()): File = File(root, "$forVersion/axe")
}
