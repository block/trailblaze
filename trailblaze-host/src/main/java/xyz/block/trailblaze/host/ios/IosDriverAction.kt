package xyz.block.trailblaze.host.ios

import xyz.block.trailblaze.api.TrailblazeNodeSelector

/**
 * Native action vocabulary for host-native iOS-Simulator drivers, completely independent of
 * Maestro. Every [IosDeviceManager] implementation executes this vocabulary.
 *
 * Parallel to [xyz.block.trailblaze.android.accessibility.AccessibilityAction] on Android:
 * the shape each driver dispatches internally, with rich per-action fields. App lifecycle and
 * deep-link opens are modeled here too — implementations delegate those to [SimctlCli].
 */
sealed interface IosDriverAction {
  val description: String

  // --- Gestures ---

  /** [repeat] > 1 taps that many times in quick succession (2 = double-tap). */
  data class Tap(val x: Int, val y: Int, val repeat: Int = 1) : IosDriverAction {
    override val description get() = "Tap${repeatSuffix(repeat)} on ($x, $y)"
  }

  /** [repeat] > 1 taps that many times in quick succession (2 = double-tap). */
  data class TapRelative(val percentX: Double, val percentY: Double, val repeat: Int = 1) :
    IosDriverAction {
    override val description get() = "Tap${repeatSuffix(repeat)} on ($percentX%, $percentY%)"
  }

  data class LongPress(val x: Int, val y: Int, val durationMs: Long = 500L) : IosDriverAction {
    override val description get() = "Long press on ($x, $y) for ${durationMs}ms"
  }

  data class Swipe(
    val startX: Int,
    val startY: Int,
    val endX: Int,
    val endY: Int,
    val durationMs: Long = 400L,
  ) : IosDriverAction {
    override val description get() = "Swipe from ($startX, $startY) to ($endX, $endY) in ${durationMs}ms"
  }

  data class SwipeDirection(val direction: Direction, val durationMs: Long = 400L) : IosDriverAction {
    override val description get() = "Swipe ${direction.name} in ${durationMs}ms"
  }

  /**
   * Swipe between two points expressed as percentages of the screen (Maestro's
   * `startRelative`/`endRelative`, e.g. "50%,47%" → 50.0, 47.0). Resolved to absolute
   * coordinates by the executor, which owns the device dimensions.
   */
  data class SwipeRelative(
    val startXPercent: Double,
    val startYPercent: Double,
    val endXPercent: Double,
    val endYPercent: Double,
    val durationMs: Long = 400L,
  ) : IosDriverAction {
    override val description get() =
      "Swipe from ($startXPercent%, $startYPercent%) to ($endXPercent%, $endYPercent%) in ${durationMs}ms"
  }

  data object ScrollUp : IosDriverAction { override val description get() = "Scroll up" }
  data object ScrollDown : IosDriverAction { override val description get() = "Scroll down" }
  data object ScrollLeft : IosDriverAction { override val description get() = "Scroll left" }
  data object ScrollRight : IosDriverAction { override val description get() = "Scroll right" }

  // --- Text input ---

  /** Types text into the currently focused field. Caller is responsible for focusing first. */
  data class InputText(val text: String) : IosDriverAction {
    override val description get() = "Input text"
  }

  /** Erases characters by sending [PressKey.BACKSPACE] keycodes. */
  data class EraseText(val characters: Int) : IosDriverAction {
    override val description get() = "Erase $characters characters"
  }

  /**
   * Empties the focused field by selecting all of it and pressing [PressKey.BACKSPACE] once — two
   * key events however long the field is, where [EraseText] is one per character. One more
   * [PressKey.BACKSPACE] then checks it: a field it changes still held text, and the action fails.
   */
  data object ClearText : IosDriverAction {
    override val description get() = "Clear the focused text field"
  }

  // --- Hardware buttons ---

  data object PressHome : IosDriverAction { override val description get() = "Press home" }
  data object PressLock : IosDriverAction { override val description get() = "Press lock/power" }
  data object PressSiri : IosDriverAction { override val description get() = "Press Siri" }

  /** Presses a single HID keycode via `axe key`. */
  data class PressKey(val keycode: Int, val label: String) : IosDriverAction {
    override val description get() = "Press $label (keycode $keycode)"

    companion object {
      // USB HID usage ids the iOS Simulator accepts via `axe key`.
      val ENTER = PressKey(40, "Enter")
      val ESCAPE = PressKey(41, "Escape")
      val BACKSPACE = PressKey(42, "Backspace")
      val TAB = PressKey(43, "Tab")
    }
  }

  // --- Element-based actions (use TrailblazeNodeSelector for resolution) ---

  data class TapOnElement(
    val nodeSelector: TrailblazeNodeSelector,
    val longPress: Boolean = false,
    val fallbackX: Int? = null,
    val fallbackY: Int? = null,
    val timeoutMs: Long = DEFAULT_ELEMENT_TIMEOUT_MS,
    /**
     * When true, a timeout-exhausted no-match is treated as success (no-op) instead of an
     * error. Mirrors Maestro's `optional: true` semantics (and the Android accessibility
     * driver's [xyz.block.trailblaze.android.accessibility.AccessibilityAction.TapOnElement])
     * so recorded taps that best-effort-dismiss transient dialogs keep working under the AXe
     * driver.
     */
    val optional: Boolean = false,
  ) : IosDriverAction {
    override val description get() =
      "${if (longPress) "Long press" else "Tap"} on ${nodeSelector.description()}"
  }

  data class AssertVisible(
    val nodeSelector: TrailblazeNodeSelector,
    val timeoutMs: Long = DEFAULT_ELEMENT_TIMEOUT_MS,
    /** Maestro `optional: true`: a timeout-exhausted no-match is skipped, not failed. */
    val optional: Boolean = false,
  ) : IosDriverAction {
    override val description get() = "Assert visible: ${nodeSelector.description()}"
  }

  data class AssertNotVisible(
    val nodeSelector: TrailblazeNodeSelector,
    val timeoutMs: Long = DEFAULT_ELEMENT_TIMEOUT_MS,
    /** Maestro `optional: true`: a still-visible timeout is skipped, not failed. */
    val optional: Boolean = false,
  ) : IosDriverAction {
    override val description get() = "Assert not visible: ${nodeSelector.description()}"
  }

  // --- App lifecycle (shells out to `xcrun simctl`, not AXe) ---

  /**
   * [stopFirst] mirrors Maestro's `LaunchAppCommand.stopApp` (FORCE_RESTART / REINSTALL launch
   * modes): terminate the app before launching so it cold-starts instead of resuming prior state.
   * Defaults to true to match Maestro's own treatment of an omitted `stopApp`, so a producer that
   * leaves it off cold-starts rather than reintroducing the warm-resume inversion; warm resume has
   * to be asked for explicitly.
   * [clearState] mirrors `LaunchAppCommand.clearState` (REINSTALL, the tool's default mode):
   * wipe app state via terminate + reinstall-from-installed-bundle before launching.
   * [clearKeychain] mirrors `LaunchAppCommand.clearKeychain`: reset the simulator keychain before
   * launching. Keychain entries survive the [clearState] reinstall, so sign-in flows that rely on
   * this flag to force a signed-out start would otherwise resume the previous session.
   */
  data class LaunchApp(
    val bundleId: String,
    val stopFirst: Boolean = true,
    val clearState: Boolean = false,
    val clearKeychain: Boolean = false,
    /**
     * Maestro `LaunchAppCommand.permissions` passthrough (permission name → value, e.g.
     * `location` → `always`, `notifications` → `allow`). Null keeps Maestro's default of
     * `all: allow`. Applied by the executor before every launch — after the [clearState]
     * reinstall wipes prior TCC grants — via `simctl privacy` plus notification-alert
     * auto-dismissal (see [IosSimulatorPermissions]), so REINSTALL launches stay dialog-free
     * the way Maestro's are.
     */
    val permissions: Map<String, String>? = null,
    /**
     * Argv appended after the bundle id by `xcrun simctl launch`, already flattened by the
     * converter. Deliberately excluded from [description] and redacted in [toString]: the values
     * can carry session credentials, and both strings end up in logs.
     */
    val launchArguments: List<String> = emptyList(),
  ) : IosDriverAction {
    override val description get() = "Launch app $bundleId" +
      when {
        clearState && clearKeychain -> " (clear state + keychain)"
        clearState -> " (clear state)"
        clearKeychain && stopFirst -> " (force restart + clear keychain)"
        clearKeychain -> " (clear keychain)"
        stopFirst -> " (force restart)"
        else -> ""
      }

    // The generated data-class toString() would print the launch-argument values into any
    // "$action" interpolation; redact them structurally instead of relying on log-site care.
    override fun toString(): String =
      "LaunchApp(bundleId=$bundleId, stopFirst=$stopFirst, clearState=$clearState, " +
        "clearKeychain=$clearKeychain, permissions=$permissions, " +
        "launchArguments=<${launchArguments.size} redacted>)"
  }

  data class StopApp(val bundleId: String) : IosDriverAction {
    override val description get() = "Stop app $bundleId"
  }

  /**
   * Standalone `clearState:` (no launch) — wipes app state via terminate + reinstall, same
   * mechanism as [LaunchApp] with `clearState=true`, but leaves the app stopped.
   */
  data class ClearState(val bundleId: String) : IosDriverAction {
    override val description get() = "Clear state for $bundleId"
  }

  /**
   * Standalone `setPermissions:` (no launch) — the same permissions map [LaunchApp] applies, with
   * the same semantics (see [IosSimulatorPermissions]): `simctl privacy`
   * for every service it supports, and it replaces the notification-alert answer, as Maestro's
   * runner replaces its stored map.
   */
  data class SetPermissions(val bundleId: String, val permissions: Map<String, String>) : IosDriverAction {
    override val description get() = "Set permissions for $bundleId: $permissions"
  }

  /**
   * `ios_setPermissions`' `notifications`: how the driver answers [bundleId]'s notifications alert whenever a
   * screen read sees it. [allow] true taps Allow, false taps Don't Allow, null leaves the alert to
   * the trail. iOS has no privacy service for notifications, so the alert tap is the only answer.
   */
  data class AnswerNotificationsAlert(val bundleId: String, val allow: Boolean?) : IosDriverAction {
    override val description get() = when (allow) {
      true -> "Answer $bundleId's notifications alert: Allow"
      false -> "Answer $bundleId's notifications alert: Don't Allow"
      null -> "Leave $bundleId's notifications alert unanswered"
    }
  }

  /** Standalone `clearKeychain:` (no launch) — resets the whole simulator keychain. */
  data object ClearKeychain : IosDriverAction {
    override val description get() = "Clear keychain"
  }

  data class OpenLink(val url: String) : IosDriverAction {
    override val description get() = "Open link $url"
  }

  // --- Rotation ---

  /**
   * Turns the lit screen to portrait or landscape, or leaves it when it already is. AXe turns only
   * between portrait and one landscape, so which landscape is not chosen.
   */
  data class SetOrientation(val landscape: Boolean) : IosDriverAction {
    override val description get() = "Rotate to ${if (landscape) "landscape" else "portrait"}"
  }

  // --- Waiting ---

  data class WaitForSettle(val timeoutMs: Long = DEFAULT_ELEMENT_TIMEOUT_MS) : IosDriverAction {
    override val description get() = "Wait for UI to settle (timeout: ${timeoutMs}ms)"
  }

  // --- Take screenshot (no-op — handled by logging) ---

  data object TakeScreenshot : IosDriverAction {
    override val description get() = "Take screenshot (captured by logging)"
  }

  enum class Direction { UP, DOWN, LEFT, RIGHT }

  companion object {
    const val DEFAULT_ELEMENT_TIMEOUT_MS: Long = 5_000L
  }
}

private fun repeatSuffix(repeat: Int) = if (repeat > 1) " x$repeat" else ""
