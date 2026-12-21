package xyz.block.trailblaze.android.accessibility

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import xyz.block.trailblaze.api.DriverNodeDetail
import xyz.block.trailblaze.api.DriverNodeMatch
import xyz.block.trailblaze.api.TrailblazeNode
import xyz.block.trailblaze.api.TrailblazeNodeSelector

class VisibleAccessibilityMatchTest {
  private val selector = TrailblazeNodeSelector(
    androidAccessibility = DriverNodeMatch.AndroidAccessibility(contentDescriptionRegex = "^Recenter map$"),
  )

  @Test
  fun `a hidden control with clipped on-screen bounds does not disprove absence`() {
    assertFalse(hasVisibleAccessibilityMatch(root(control(visible = false)), selector))
  }

  @Test
  fun `a visible control disproves absence`() {
    assertTrue(hasVisibleAccessibilityMatch(root(control(visible = true)), selector))
  }

  @Test
  fun `a visible unimportant duplicate disproves absence despite an important hidden match`() {
    assertTrue(hasVisibleAccessibilityMatch(root(control(false), control(true, important = false)), selector))
  }

  @Test
  fun `all duplicates must be hidden before absence can be confirmed`() {
    assertFalse(hasVisibleAccessibilityMatch(root(control(false), control(false)), selector))
  }

  @Test
  fun `a hidden ancestor does not conceal its visible descendant or break childOf`() {
    val container = TrailblazeNode(
      driverDetail = DriverNodeDetail.AndroidAccessibility(resourceId = "map", isVisibleToUser = false),
      children = listOf(control(true)),
    )
    val scoped = selector.copy(childOf = TrailblazeNodeSelector(
      androidAccessibility = DriverNodeMatch.AndroidAccessibility(resourceIdRegex = "^map$"),
    ))
    assertTrue(hasVisibleAccessibilityMatch(root(container), scoped))
  }

  @Test
  fun `no matching target does not disprove absence`() {
    assertFalse(hasVisibleAccessibilityMatch(root(), selector))
  }

  @Test
  fun `a container with visible content still disproves absence when its own flag is false`() {
    val container = TrailblazeNode(
      driverDetail = DriverNodeDetail.AndroidAccessibility(resourceId = "map", isVisibleToUser = false),
      children = listOf(control(true)),
    )
    val containerSelector = TrailblazeNodeSelector(containsChild = selector)
    assertTrue(hasVisibleAccessibilityMatch(root(container), containerSelector))
  }

  @Test
  fun `a containsChild selector authored against the filtered projection still disproves absence`() {
    val wrapper = TrailblazeNode(
      driverDetail = DriverNodeDetail.AndroidAccessibility(isImportantForAccessibility = false),
      children = listOf(control(true)),
    )
    val container = TrailblazeNode(
      driverDetail = DriverNodeDetail.AndroidAccessibility(resourceId = "map"),
      children = listOf(wrapper),
    )
    val containerSelector = TrailblazeNodeSelector(
      androidAccessibility = DriverNodeMatch.AndroidAccessibility(resourceIdRegex = "^map$"),
      containsChild = selector,
    )
    assertTrue(hasVisibleAccessibilityMatch(root(container), containerSelector))
  }

  private fun root(vararg children: TrailblazeNode) = TrailblazeNode(
    driverDetail = DriverNodeDetail.AndroidAccessibility(className = "android.widget.FrameLayout"),
    children = children.toList(),
  )

  private fun control(visible: Boolean, important: Boolean = true) = TrailblazeNode(
    bounds = TrailblazeNode.Bounds(955, 0, 1015, 10),
    driverDetail = DriverNodeDetail.AndroidAccessibility(
      className = "android.view.View",
      contentDescription = "Recenter map",
      isVisibleToUser = visible,
      isImportantForAccessibility = important,
    ),
  )
}
