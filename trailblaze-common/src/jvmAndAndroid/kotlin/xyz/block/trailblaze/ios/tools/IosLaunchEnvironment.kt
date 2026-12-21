package xyz.block.trailblaze.ios.tools

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.CopyOnWriteArraySet

/**
 * The process environment `ios_openApp` may give an app, for what the app reads only from its
 * environment and not from launch arguments. An allowlist, because a blocklist fails open on the
 * first loader or debug variable it misses (`DYLD_INSERT_LIBRARIES` loads code into the app).
 *
 * Every allowed variable is a directory the app writes into, so each value must resolve inside the
 * launched app's own data container: never a host path. Error messages name the variable, never
 * its value, since the tool treats values as sensitive.
 */
object IosLaunchEnvironment {

  private val allowed = CopyOnWriteArraySet<String>()

  /** The names [allow] has added. Empty in a build that registers none. */
  internal val ALLOWED: Set<String> get() = allowed

  /**
   * Lets `ios_openApp` set [name], a directory variable an app reads only from its environment.
   * A distribution registers the names its apps need before the CLI runs; values stay confined to
   * the launched app's data container either way. Loader variables (`DYLD_*`) are refused here
   * too, since they load code into the app whatever their value.
   */
  fun allow(name: String) {
    require(!name.startsWith("DYLD_")) { "$name loads code into the app and cannot be allowlisted." }
    allowed += name
  }

  /** Why [environment] can't be a launch environment, or null when every entry is allowed. */
  fun violation(environment: JsonObject): String? {
    for ((name, value) in environment) {
      if (name !in ALLOWED) {
        val names = ALLOWED.joinToString().ifEmpty { "names this build allowlists (none)" }
        return "ios_openApp environment may only set $names; $name is not allowed. A " +
          "launch environment can load code into the app (DYLD_INSERT_LIBRARIES and the like), so names " +
          "are allowlisted. Ask the Trailblaze maintainers to add one."
      }
      val path = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
      if (path == null || !path.startsWith("/") || path.any { it.isISOControl() }) {
        return "ios_openApp environment $name must be an absolute path inside the app's data container."
      }
    }
    return null
  }

  /**
   * Refuses any value in [environment] that does not resolve inside [dataContainer] after following
   * symlinks and `..`: the app controls its container, so a directory in it may be a symlink out.
   */
  fun requireInside(dataContainer: Path, appId: String, environment: Map<String, String>) {
    val root = dataContainer.toRealPath()
    for ((name, value) in environment) {
      // realPath's own error (a dangling symlink) quotes the path, so it is replaced.
      val inside = try {
        IosSimctl.realPath(Paths.get(value)).startsWith(root)
      } catch (e: IllegalArgumentException) {
        false
      }
      require(inside) { "ios_openApp environment $name must be a path inside $appId's data container." }
    }
  }

  /** `simctl launch` forwards `SIMCTL_CHILD_<NAME>` from its own environment to the app as `<NAME>`. */
  fun forSimctl(environment: Map<String, String>): Map<String, String> =
    environment.mapKeys { (name, _) -> "SIMCTL_CHILD_$name" }
}
