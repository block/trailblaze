package xyz.block.trailblaze.api

import kotlinx.serialization.Serializable

@Serializable
enum class AgentActionType(val displayLabel: String) {
  AIRPLANE_MODE("Airplane"),
  ENTER_TEXT("Type"),
  LAUNCH_APP("Launch"),
  STOP_APP("Stop"),
  SWIPE("Swipe"),
  TAP_POINT("Tap"),
  LONG_PRESS_POINT("Long press"),
  GRANT_PERMISSIONS("Permissions"),
  CLEAR_APP_STATE("Clear state"),
  KILL_APP("Kill"),
  BACK_PRESS("Back"),
  ADD_MEDIA("Media"),
  ASSERT_CONDITION("Assert"),
  WEB_ACTION("Web"),
  PRESS_HOME("Home"),
  PRESS_KEY("Key"),
  HIDE_KEYBOARD("Keyboard"),
  ERASE_TEXT("Erase"),
  SCROLL("Scroll"),
  WAIT_FOR_SETTLE("Settle"),
  ROTATE("Rotate"),
}

interface HasClickCoordinates {
  val x: Int
  val y: Int
}

/**
 * How a tap or long press was actually delivered. `ACTION_CLICK` invokes the node's accessibility
 * click action and never enters pointer routing; both gesture values inject a MotionEvent that
 * goes through the window hit-test. A tap that reports success but leaves the UI unchanged looks
 * identical either way in the session log, so without this the two are indistinguishable after
 * the fact — and the silent `ACTION_CLICK` lookup miss is invisible.
 *
 * Only the Android accessibility driver sets this. `null` therefore means "not recorded", not
 * "delivered normally", and covers: a raw coordinate primitive (`AccessibilityAction.Tap` /
 * `TapRelative`), any other driver, an `optional: true` step that matched nothing and dispatched
 * nothing, and a dispatch that threw before it could report a route.
 */
@Serializable
enum class TapDispatchRoute {
  ACTION_CLICK,
  GESTURE,
  GESTURE_AFTER_ACTION_CLICK_MISS,

  /**
   * The tap resolved to a synthetic in-text-link child and was delivered by invoking the
   * matching ClickableSpan's own `onClick` — no pointer routing and no accessibility click
   * action; the span transport is the only route that can activate a link range inside a
   * text node.
   */
  TEXT_LINK_SPAN,

  /** The live tree carried no span matching the resolved link; gesture fallback was used. */
  GESTURE_AFTER_TEXT_LINK_SPAN_MISS,

  /**
   * The selector matched nothing before its timeout expired, so the tap was delivered at the
   * coordinates captured when the trail was recorded. The step still reports success, which makes
   * this the only durable record that its selector resolved nothing: a replay that is green on
   * steps carrying this route is no evidence that its selectors work.
   *
   * Unlike its siblings this names the *coordinate source* rather than the transport (the
   * transport is a gesture), because the coordinate source is the load-bearing fact. No Android
   * caller populates the recorded coordinates today, so a selector miss fails the step instead —
   * this exists so the day one does, the silent pass is visible.
   */
  RECORDED_COORDINATES_AFTER_SELECTOR_MISS,
}

/**
 * Right now used just for logging
 */
@Serializable
sealed interface AgentDriverAction {

  val type: AgentActionType

  @Serializable
  data class AddMedia(val mediaFiles: List<String>) : AgentDriverAction {
    override val type = AgentActionType.ADD_MEDIA
  }

  @Serializable
  data class AssertCondition(
    val conditionDescription: String,
    override val x: Int,
    override val y: Int,
    val isVisible: Boolean, // true = assertVisible, false = assertNotVisible
    val textToDisplay: String? = null, // For notVisible assertions, what text we confirmed is NOT there
    val succeeded: Boolean = true, // true if the assertion succeeded
  ) : AgentDriverAction,
    HasClickCoordinates {
    override val type = AgentActionType.ASSERT_CONDITION
  }

  @Serializable
  data class ClearAppState(val appId: String) : AgentDriverAction {
    override val type = AgentActionType.CLEAR_APP_STATE
  }

  @Serializable
  data class AirplaneMode(val enable: Boolean) : AgentDriverAction {
    override val type = AgentActionType.AIRPLANE_MODE
  }

  @Serializable
  data object BackPress : AgentDriverAction {
    override val type = AgentActionType.BACK_PRESS
  }

  @Serializable
  data class StopApp(val appId: String) : AgentDriverAction {
    override val type = AgentActionType.STOP_APP
  }

  @Serializable
  data class KillApp(val appId: String) : AgentDriverAction {
    override val type = AgentActionType.KILL_APP
  }

  @Serializable
  data class GrantPermissions(val appId: String, val permissions: Map<String, String>) :
    AgentDriverAction {
    override val type = AgentActionType.GRANT_PERMISSIONS
  }

  @Serializable
  data class LaunchApp(val appId: String) : AgentDriverAction {
    override val type = AgentActionType.LAUNCH_APP
  }

  @Serializable
  data class TapPoint(
    override val x: Int,
    override val y: Int,
    val dispatchRoute: TapDispatchRoute? = null,
  ) : AgentDriverAction,
    HasClickCoordinates {
    override val type = AgentActionType.TAP_POINT

    /**
     * Preserves the pre-`dispatchRoute` binary signature `TapPoint(x, y)`. Written out explicitly
     * rather than via `@JvmOverloads`, which commonMain can't use on the wasmJs target.
     */
    constructor(x: Int, y: Int) : this(x, y, dispatchRoute = null)
  }

  @Serializable
  data class LongPressPoint(
    override val x: Int,
    override val y: Int,
    val dispatchRoute: TapDispatchRoute? = null,
  ) : AgentDriverAction,
    HasClickCoordinates {
    override val type = AgentActionType.LONG_PRESS_POINT

    /** Preserves the pre-`dispatchRoute` `LongPressPoint(x, y)` constructor; see [TapPoint]. */
    constructor(x: Int, y: Int) : this(x, y, dispatchRoute = null)
  }

  @Serializable
  data class Swipe(
    val direction: String,
    val durationMs: Long,
    val startX: Int? = null,
    val startY: Int? = null,
    val endX: Int? = null,
    val endY: Int? = null,
  ) : AgentDriverAction {
    override val type = AgentActionType.SWIPE
  }

  /**
   * [hideKeyboardAfter] is true when the same action also closed the keyboard once typing settled,
   * so a report can show the hide that no longer gets its own [HideKeyboard] entry.
   */
  @Serializable
  data class EnterText(val text: String, val hideKeyboardAfter: Boolean = false) : AgentDriverAction {
    override val type = AgentActionType.ENTER_TEXT

    /** Preserves the pre-`hideKeyboardAfter` `EnterText(text)` constructor; see [TapPoint]. */
    constructor(text: String) : this(text, hideKeyboardAfter = false)
  }

  @Serializable
  data class OtherAction(override val type: AgentActionType) : AgentDriverAction

  @Serializable
  data object PressHome : AgentDriverAction {
    override val type = AgentActionType.PRESS_HOME
  }

  @Serializable
  data object HideKeyboard : AgentDriverAction {
    override val type = AgentActionType.HIDE_KEYBOARD
  }

  @Serializable
  data class EraseText(val characters: Int) : AgentDriverAction {
    override val type = AgentActionType.ERASE_TEXT
  }

  @Serializable
  data class Scroll(val forward: Boolean) : AgentDriverAction {
    override val type = AgentActionType.SCROLL
  }

  @Serializable
  data class WaitForSettle(val timeoutMs: Long) : AgentDriverAction {
    override val type = AgentActionType.WAIT_FOR_SETTLE
  }
}
