package xyz.block.trailblaze.mobile.tools

import ai.koog.agents.core.tools.annotations.LLMDescription
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable
import xyz.block.trailblaze.devices.TrailblazeDevicePlatform
import xyz.block.trailblaze.ios.tools.IosSimctl
import xyz.block.trailblaze.logs.client.TrailblazeJsonInstance
import xyz.block.trailblaze.toolcalls.ExecutableTrailblazeTool
import xyz.block.trailblaze.toolcalls.TrailblazeToolClass
import xyz.block.trailblaze.toolcalls.TrailblazeToolExecutionContext
import xyz.block.trailblaze.toolcalls.TrailblazeToolResult
import xyz.block.trailblaze.util.isMacOs
import xyz.block.trailblaze.yaml.serializers.CaseInsensitiveEnumSerializer

/**
 * What every `mobile_systemSettings` call returns: the device's settings as they stand after the
 * call. [appearance] is `dark` or `light`, or what the device printed when it reported something
 * else (iOS `unsupported`/`unknown`, Android `auto`/`custom`). Declared as the tool's `resultType`
 * so scripted tools get it typed, not as a string.
 */
@Serializable
data class SystemSettingsResult(val appearance: String)

/**
 * Reads and sets device-wide system settings, the ones a person changes in the Settings app. Every
 * call returns the settings as they stand after it, so the same tool answers "what is it now?" and
 * "make it so":
 *
 * ```yaml
 * - mobile_systemSettings: {}                    # read: returns appearance: light
 * - mobile_systemSettings: { appearance: dark }  # set, check, return appearance: dark
 * ```
 *
 * A set is checked: the device must read the new value back within [SETTLE_MS], or the step fails
 * with the device's own output, so a trail never carries on in the wrong state believing it
 * switched. Setting the value the device already has is a check that it has it.
 *
 * Today the only setting is [appearance]: iOS simulators via `simctl ui <udid> appearance`, Android
 * via `cmd uimode night`. Further Settings-app values (locale, network, text size) join as fields
 * when a trail needs them; per-host workarounds for a device that ignores a switch belong here,
 * not in trails. "System" appearance is an app-level choice, not a device one: an app follows the
 * device only while its own choice is "System".
 */
@Serializable
@TrailblazeToolClass(name = "mobile_systemSettings", resultType = SystemSettingsResult::class)
@LLMDescription(
  "Read or change device system settings (the device's Settings app). Call with no fields to read " +
    "the current values. Set appearance to DARK or LIGHT to switch the whole device to dark or light " +
    "mode; the tool checks the device reports the new value. Every call returns the current values. " +
    "Changes persist until set again. iOS simulators and Android.",
)
data class SystemSettingsTrailblazeTool(
  @param:LLMDescription("DARK or LIGHT system appearance. Omit to leave it unchanged.")
  val appearance: Appearance? = null,
) : ExecutableTrailblazeTool {

  /** The two system appearances both platforms have. */
  @Serializable(with = Appearance.Serializer::class)
  enum class Appearance(
    /** The value `simctl ui appearance` takes and prints. */
    val simctlValue: String,
    /** The value `cmd uimode night` takes and prints. */
    val androidNightMode: String,
  ) {
    DARK(simctlValue = "dark", androidNightMode = "yes"),
    LIGHT(simctlValue = "light", androidNightMode = "no"),
    ;

    object Serializer : CaseInsensitiveEnumSerializer<Appearance>(Appearance::class, Appearance.entries)
  }

  override suspend fun execute(toolExecutionContext: TrailblazeToolExecutionContext): TrailblazeToolResult {
    val deviceInfo = toolExecutionContext.trailblazeDeviceInfo
    return when (val platform = deviceInfo.platform) {
      TrailblazeDevicePlatform.IOS -> {
        if (!isMacOs()) return invalidRequest("mobile_systemSettings on iOS needs a macOS host with Xcode.")
        executeOnIos(IosSimctl(udid = deviceInfo.trailblazeDeviceId.instanceId))
      }

      TrailblazeDevicePlatform.ANDROID -> {
        val executor = toolExecutionContext.androidDeviceCommandExecutor
          ?: return invalidRequest("mobile_systemSettings has no Android device shell to run on.")
        executeOnAndroid(shell = { command -> executor.executeShellCommand(command) })
      }

      TrailblazeDevicePlatform.WEB, TrailblazeDevicePlatform.DESKTOP ->
        invalidRequest("mobile_systemSettings is not supported on ${platform.displayName}.")
    }
  }

  /** The iOS half, on [simctl]; the seam the unit tests use. [settleMs] is how long a read-back may take. */
  internal suspend fun executeOnIos(simctl: IosSimctl, settleMs: Long = SETTLE_MS): TrailblazeToolResult = guarded {
    /** What `simctl ui appearance` printed, or null with what went wrong when it printed nothing usable. */
    suspend fun read(): Pair<String?, String> {
      val read = simctl.run(iosAppearanceArgv(simctl.udid, null), emptyMap(), SIMCTL_TIMEOUT_SECONDS)
      val printed = read.stdout.trim()
      return when {
        read.timedOut || read.exitCode != 0 ->
          null to describeExit(read.exitCode, read.timedOut, read.stdout, read.stderr)
        printed.isEmpty() -> null to "printed nothing"
        else -> printed to printed
      }
    }

    val wanted = appearance ?: run {
      val (value, seen) = read()
      return@guarded if (value != null) {
        settingsResult(value)
      } else {
        deviceFailure("mobile_systemSettings could not read the simulator's appearance: `simctl ui ${simctl.udid} appearance` $seen")
      }
    }
    val set = simctl.run(iosAppearanceArgv(simctl.udid, wanted), emptyMap(), SIMCTL_TIMEOUT_SECONDS)
    if (set.timedOut || set.exitCode != 0) {
      return@guarded deviceFailure(
        "mobile_systemSettings could not set the simulator's appearance to ${wanted.simctlValue}: " +
          "`simctl ui ${simctl.udid} appearance ${wanted.simctlValue}` " +
          describeExit(set.exitCode, set.timedOut, set.stdout, set.stderr),
      )
    }
    var lastRead = ""
    val reached = awaitValue(settleMs) {
      val (value, seen) = read()
      lastRead = seen
      value == wanted.simctlValue
    }
    if (!reached) {
      return@guarded deviceFailure(
        "mobile_systemSettings set the simulator's appearance to ${wanted.simctlValue}, but " +
          "`simctl ui ${simctl.udid} appearance` still reads '$lastRead' after $settleMs ms.",
      )
    }
    settingsResult(lastRead)
  }

  /**
   * The Android half, on a device [shell] (one command in, its output back); the seam the unit
   * tests use, since the device executor itself can't be faked. [settleMs] is how long a read-back
   * may take.
   */
  internal suspend fun executeOnAndroid(
    shell: suspend (String) -> String,
    settleMs: Long = SETTLE_MS,
  ): TrailblazeToolResult = guarded {
    suspend fun read(): String = shell(ANDROID_READ_COMMAND).trim()

    val wanted = appearance ?: run {
      val printed = read()
      val value = androidAppearanceValue(printed)
      return@guarded if (value != null) {
        settingsResult(value)
      } else {
        deviceFailure("mobile_systemSettings could not read the device's appearance: `$ANDROID_READ_COMMAND` printed '$printed'")
      }
    }
    val setOutput = shell(androidSetCommand(wanted)).trim()
    var lastRead = ""
    val reached = awaitValue(settleMs) {
      lastRead = read()
      androidNightModeReading(lastRead) == wanted
    }
    if (!reached) {
      return@guarded deviceFailure(
        "mobile_systemSettings could not set the device's appearance to ${wanted.simctlValue}: " +
          "`${androidSetCommand(wanted)}` printed '$setOutput', and `$ANDROID_READ_COMMAND` " +
          "still reads '$lastRead' after $settleMs ms.",
      )
    }
    settingsResult(wanted.simctlValue)
  }

  /** Polls [check] until it holds or [settleMs] passes; true when it held. */
  private suspend fun awaitValue(settleMs: Long, check: suspend () -> Boolean): Boolean {
    val deadline = TimeSource.Monotonic.markNow() + settleMs.milliseconds
    while (true) {
      if (check()) return true
      if (deadline.hasPassedNow()) return false
      delay(POLL_MS.milliseconds)
    }
  }

  /** A shell or simctl call that throws is a device failure, not a crash; cancellation still propagates. */
  private inline fun guarded(block: () -> TrailblazeToolResult): TrailblazeToolResult = try {
    block()
  } catch (e: CancellationException) {
    throw e
  } catch (e: Exception) {
    deviceFailure("mobile_systemSettings failed: ${e.message ?: e::class.simpleName}")
  }

  /** The arguments were wrong for this device: nothing was changed. */
  private fun invalidRequest(message: String): TrailblazeToolResult =
    TrailblazeToolResult.Error.InvalidToolCall(errorMessage = message, command = this)

  /** The request was fine and the device did not do it; rewriting the step will not help. */
  private fun deviceFailure(message: String): TrailblazeToolResult =
    TrailblazeToolResult.Error.ExceptionThrown(errorMessage = message, command = this)

  internal companion object {
    const val SETTLE_MS = 5_000L
    const val POLL_MS = 250L
    const val SIMCTL_TIMEOUT_SECONDS = 10L
    const val ANDROID_READ_COMMAND = "cmd uimode night"

    /**
     * The read-out every call returns: `appearance` is `dark` or `light`, or what the device
     * printed when it is neither (iOS `unsupported`/`unknown`, Android `auto`/`custom`), so a value
     * the tool cannot name is shown rather than guessed.
     */
    fun settingsResult(appearance: String): TrailblazeToolResult.Success = TrailblazeToolResult.Success(
      message = "appearance: $appearance",
      structuredContent = TrailblazeJsonInstance.encodeToJsonElement(
        SystemSettingsResult.serializer(),
        SystemSettingsResult(appearance = appearance),
      ),
    )

    /** `simctl ui <udid> appearance [value]`; a null [appearance] reads the current one. */
    fun iosAppearanceArgv(udid: String, appearance: Appearance?): List<String> =
      listOfNotNull("ui", udid, "appearance", appearance?.simctlValue)

    fun androidSetCommand(appearance: Appearance): String = "cmd uimode night ${appearance.androidNightMode}"

    /**
     * What `cmd uimode night` printed, as an appearance: `Night mode: yes` is DARK, `Night mode: no`
     * is LIGHT. Anything else (`auto`, `custom`, an error) is null, so it never reads as either.
     */
    fun androidNightModeReading(output: String): Appearance? {
      val value = output.trim().removePrefix("Night mode:").trim()
      return Appearance.entries.firstOrNull { it.androidNightMode == value }
    }

    /**
     * The read-out value for what `cmd uimode night` printed: `dark`, `light`, or another
     * `Night mode:` reading as printed (`auto`, `custom`). Null when it is not a `Night mode:` reading
     * at all (empty output, `Can't find service`), so a failed read is never reported as a value.
     */
    fun androidAppearanceValue(output: String): String? {
      val trimmed = output.trim()
      if (!trimmed.startsWith("Night mode:")) return null
      return androidNightModeReading(trimmed)?.simctlValue ?: trimmed.removePrefix("Night mode:").trim().ifEmpty { null }
    }

    private fun describeExit(exitCode: Int, timedOut: Boolean, stdout: String, stderr: String): String {
      val how = if (timedOut) "timed out" else "exited $exitCode"
      val output = stderr.trim().ifEmpty { stdout.trim() }
      return if (output.isEmpty()) how else "$how: $output"
    }
  }
}
