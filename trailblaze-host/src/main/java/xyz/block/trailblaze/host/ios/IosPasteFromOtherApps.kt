package xyz.block.trailblaze.host.ios

import java.io.File
import xyz.block.trailblaze.util.SimctlCommand

/**
 * Sets an app's "Paste from Other Apps" (Settings › Apps › the app) to Allow on a simulator.
 *
 * The AXe driver types text by staging it with `simctl pbcopy` and pressing Cmd+V. iOS trusts that
 * keyboard paste, but an app that reads the pasteboard itself (to look for a code, or from its own
 * text field) gets the system alert "“App” would like to paste from “CoreSimulatorBridge”" while the
 * setting is Ask, its default. The alert covers the screen, so the typed text never lands. Measured
 * on iOS 26.5 and 27.2 simulators: Cmd+V alone never prompts, an app's own read always does, and
 * Allow stops it.
 *
 * `simctl privacy` has no service for it. The setting is the `kTCCServicePasteboard` row of the
 * simulator's TCC database, which is what the Settings app writes; `tccd` reads it without a
 * restart. Uninstalling the app drops the row, so it is written before every launch, after any
 * clearState reinstall.
 *
 * The cost: every app a trail launches through AXe can then read the simulator pasteboard with no
 * prompt, and the grant outlives the session. A simulator pasteboard can sync with the Mac's, and
 * typed text stays on it, so on a laptop with sync on the app under test can read what the
 * developer copied and anything a trail typed, secrets included. That is accepted for simulators.
 */
class IosPasteFromOtherApps(
  private val runCommand: (command: List<String>, stdin: String, timeoutSeconds: Long) -> SimctlCommand.Result =
    { command, stdin, timeoutSeconds -> SimctlCommand.runCommand(command, timeoutSeconds, stdin = stdin) },
  private val userHome: () -> File = { File(System.getProperty("user.home")) },
) {

  /**
   * Allows [bundleId] on simulator [udid] to read what Trailblaze stages on its pasteboard. A failed
   * result, never a throw (an interrupt aside): a missing TCC database, an unwritable one, or no
   * `sqlite3` to run must not stop a launch, since most apps never read the pasteboard.
   */
  fun allow(udid: String, bundleId: String, timeoutSeconds: Long = 10): SimctlCommand.Result {
    if (!BUNDLE_ID.matches(bundleId)) return SimctlCommand.Result(1, "", "not a bundle identifier: '$bundleId'")
    val database = tccDatabase(udid)
    if (!database.isFile) return SimctlCommand.Result(1, "", "no TCC database at ${database.path}")
    return try {
      runCommand(listOf("sqlite3", "-bail", database.path), grantSql(bundleId), timeoutSeconds)
    } catch (e: InterruptedException) {
      throw e
    } catch (e: Exception) {
      SimctlCommand.Result(-1, "", "sqlite3: ${e.message}")
    }
  }

  internal fun tccDatabase(udid: String): File =
    File(SimctlCli.deviceDirectory(udid, userHome()), "data/Library/TCC/TCC.db")

  internal companion object {
    const val SERVICE = "kTCCServicePasteboard"

    /** `auth_value` for Allow. Ask, the default, is no row until the first alert, then 3. */
    const val ALLOWED = 2

    /** `auth_reason` and `auth_version` the Settings app writes when the user picks Allow. */
    private const val SET_IN_SETTINGS = 4
    private const val AUTH_VERSION = 2

    /** CFBundleIdentifier characters, so the id can be quoted into SQL as-is. */
    private val BUNDLE_ID = Regex("[A-Za-z0-9._-]+")

    /** `.timeout` waits out `tccd`, which keeps the database open while the simulator runs. */
    fun grantSql(bundleId: String): String = """
      .timeout 5000
      INSERT OR REPLACE INTO access
        (service, client, client_type, auth_value, auth_reason, auth_version, indirect_object_identifier, flags)
        VALUES ('$SERVICE', '$bundleId', 0, $ALLOWED, $SET_IN_SETTINGS, $AUTH_VERSION, 'UNUSED', 0);
    """.trimIndent() + "\n"
  }
}
