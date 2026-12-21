package xyz.block.trailblaze.android

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.runBlocking
import xyz.block.trailblaze.AdbCommandUtil
import xyz.block.trailblaze.device.BoundedReadTimeoutException
import xyz.block.trailblaze.device.DeviceShell
import xyz.block.trailblaze.device.EnsureAppCompiled
import xyz.block.trailblaze.device.EnsureAppCompiled.Outcome
import xyz.block.trailblaze.device.androidPackageNameViolation
import xyz.block.trailblaze.util.Console

/**
 * The on-device counterpart of the host's `SessionAppCompileEnsurer`: an instrumentation run never
 * reaches that host-side check, so a sideloaded target re-verifies its whole APK on every cold
 * start (see [EnsureAppCompiled]). On a 2-core API 34 emulator that cost a large debug app 2–4
 * input-dispatch ANRs per trail; compiled first, none.
 *
 * Uses the `verify` filter, which a debuggable app accepts, unlike turbo's `speed` compile. A
 * device that already has artifacts pays one `dumpsys` read. Never throws.
 */
object OnDeviceAppCompile {

  const val LOG_TAG = "[dexopt]"

  // Once per app per process: an instrumentation run sees no reinstall, and a wedged or refused
  // compile must not re-pay its timeout on every test.
  private val attempted = ConcurrentHashMap.newKeySet<String>()

  fun ensureForSession(
    scope: String,
    appId: String?,
    log: (String) -> Unit = Console::log,
    shell: DeviceShell = ::uiAutomationShell,
  ) {
    if (appId.isNullOrBlank()) return
    // The app id comes from a target manifest and the shell joins argv into one command string.
    androidPackageNameViolation(appId)?.let { violation ->
      log("$LOG_TAG $scope: refusing to check '$appId' — $violation")
      return
    }
    if (!attempted.add(appId)) return
    val outcome = try {
      runBlocking { EnsureAppCompiled.ensure(appId = appId, shell = shell) }
    } catch (t: Throwable) {
      log("$LOG_TAG $scope: dexopt check skipped (${t::class.java.simpleName}: ${t.message})")
      return
    }
    log("$LOG_TAG $scope: ${describe(appId, outcome)}")
  }

  internal fun describe(appId: String, outcome: Outcome): String = when (outcome) {
    is Outcome.AlreadyCompiled -> "$appId already has compiled artifacts (${outcome.state.summary()})"
    is Outcome.Reported -> "$appId dexopt state: ${outcome.state.summary()}"
    is Outcome.StatusUnreadable -> "$appId dexopt status is unreadable on this Android version; nothing compiled"
    is Outcome.NotInstalled -> "$appId is not installed, so there is nothing to compile"
    is Outcome.DumpTimedOut -> "`dumpsys package $appId` did not come back within ${outcome.timeoutMs / 1000}s; not checked"
    is Outcome.Compiled ->
      "$appId had no compiled artifacts (${outcome.before.summary()}). Compiled with " +
        "'${outcome.compilerFilter}' in ${outcome.elapsedMs}ms; now ${outcome.after.summary()}."
    is Outcome.CompileTimedOut ->
      "$appId has no compiled artifacts and `pm compile` did not finish within ${outcome.timeoutMs / 1000}s; " +
        "cold starts stay slow"
    is Outcome.StillUncompiled ->
      "$appId still has no compiled artifacts after `pm compile -m ${outcome.compilerFilter}` " +
        "(${outcome.elapsedMs}ms): ${outcome.compileOutput.trim().take(200).ifEmpty { "(no output)" }}"
  }

  internal fun clearForTests() = attempted.clear()

  // Null is how EnsureAppCompiled reads a timeout; any other shell failure reaches the catch above.
  private suspend fun uiAutomationShell(args: List<String>, timeoutMs: Long): String? = try {
    AdbCommandUtil.execShellCommand(args.joinToString(" "), timeoutMs)
  } catch (e: IllegalStateException) {
    if (e.cause is BoundedReadTimeoutException) null else throw e
  }
}
