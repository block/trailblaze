package xyz.block.trailblaze.android.accessibility

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import xyz.block.trailblaze.api.DriverNodeMatch
import xyz.block.trailblaze.api.TrailblazeNodeSelector

/**
 * A hidden Android control can keep its label, enabled state and bounds. A selector that opts in
 * with `isVisibleToUser: true` must not accept it; one that does not opt in keeps matching it.
 */
class AccessibilityDeviceManagerAssertVisibleTest {

  private val selector = TrailblazeNodeSelector(
    androidAccessibility = DriverNodeMatch.AndroidAccessibility(textRegex = "^Charge$"),
  )
  private val visibleOnly = selector.copy(
    androidAccessibility = selector.androidAccessibility!!.copy(isVisibleToUser = true),
  )

  @Test
  fun `an opted-in assert rejects a hidden button with its label, state and bounds and says why`() {
    val failure = assertFailsWith<IllegalStateException> {
      managerShowing(button(visible = false)).assertVisible(visibleOnly)
    }
    assertContains(failure.message.orEmpty(), "matched only elements Android marks hidden (isVisibleToUser=false)")
    assertFalse(failure.message.orEmpty().contains("AndroidViewHolder"))
  }

  @Test
  fun `an opted-in assert accepts the same button when visible`() {
    val result = managerShowing(button(visible = true)).assertVisible(visibleOnly)

    assertEquals(150 to 250, result.resolvedX to result.resolvedY)
  }

  @Test
  fun `an assert that does not opt in still matches a hidden button`() {
    val result = managerShowing(button(visible = false)).assertVisible(selector)

    assertEquals(150 to 250, result.resolvedX to result.resolvedY)
  }

  @Test
  fun `a hidden match inside a Compose interop holder names that known false-hidden case`() {
    val holder = AccessibilityNode(
      className = "androidx.compose.ui.viewinterop.AndroidViewHolder",
      isVisibleToUser = false,
      children = listOf(button(visible = false)),
    )
    val failure = assertFailsWith<IllegalStateException> {
      managerShowing(holder).assertVisible(visibleOnly)
    }
    assertContains(failure.message.orEmpty(), "AndroidViewHolder")
    assertContains(failure.message.orEmpty(), "drop `isVisibleToUser: true`")
  }

  @Test
  fun `an opted-in selector with no match at all still fails as not found`() {
    val failure = assertFailsWith<IllegalStateException> { managerShowing().assertVisible(visibleOnly) }

    assertContains(failure.message.orEmpty(), "not found")
  }

  private fun AccessibilityDeviceManager.assertVisible(selector: TrailblazeNodeSelector) =
    execute(AccessibilityAction.AssertVisible(nodeSelector = selector, timeoutMs = 50))

  private fun managerShowing(vararg children: AccessibilityNode) = AccessibilityDeviceManager(
    awaitSettle = {},
    forgetStableTree = {},
    captureScreenTrees = {
      TrailblazeAccessibilityService.Companion.MergedScreenTrees(
        treeNode = null,
        accessibilityNode = AccessibilityNode(className = "android.widget.FrameLayout", children = children.toList()),
        foregroundAppId = null,
        captureCoverage = null,
      )
    },
  )

  private fun button(visible: Boolean) = AccessibilityNode(
    className = "android.widget.Button",
    text = "Charge",
    isEnabled = true,
    isClickable = true,
    isVisibleToUser = visible,
    boundsInScreen = AccessibilityNode.Bounds(left = 100, top = 200, right = 200, bottom = 300),
  )
}
