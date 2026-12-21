package xyz.block.trailblaze.api

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TrailblazeNodeMapperIosMaestroTest {

  private fun marker(payload: String) =
    (listOf(0x01) + payload.map { it.code } + 0x7F).joinToString("") { String(Character.toChars(0xE0100 + it)) }

  private fun detail(node: ViewHierarchyTreeNode) = node.toIosMaestroTrailblazeNode().driverDetail as DriverNodeDetail.IosMaestro

  @Test
  fun `reads keys from text fields and strips the resource id`() {
    val detail = detail(
      ViewHierarchyTreeNode(
        text = "Next" + marker("Localizable|next"),
        accessibilityText = "Next step" + marker("Localizable|next_step"),
        resourceId = "Next" + marker("Localizable|next") + "_button",
      ),
    )
    assertEquals("Next" to "Localizable|next", detail.text to detail.textStringKey)
    assertEquals("Next step" to "Localizable|next_step", detail.accessibilityText to detail.accessibilityTextStringKey)
    assertEquals("Next_button", detail.resourceId)
  }

  @Test
  fun `blank text without markers is left as it was, and marker-only text reads as absent`() {
    val detail = detail(
      ViewHierarchyTreeNode(text = "", hintText = " ", accessibilityText = marker("Localizable|x"), resourceId = marker("Localizable|y")),
    )
    assertEquals("", detail.text)
    assertEquals(" ", detail.hintText)
    assertNull(detail.accessibilityText)
    assertNull(detail.resourceId)
  }
}
