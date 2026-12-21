package xyz.block.trailblaze.host.axe

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import xyz.block.trailblaze.api.DriverNodeDetail

class AxeLocalizationKeysTest {

  private fun marker(payload: String) =
    (listOf(0x01) + payload.map { it.code } + 0x7F).joinToString("") { String(Character.toChars(0xE0100 + it)) }

  @Test
  fun `reads keys from label value and help, and strips the title, custom actions and id`() {
    val json = """
      [{"type":"Button","role":"AXButton",
        "AXLabel":"Pay${marker("Localizable|pay")}",
        "AXValue":"Your balance${marker("Localizable|balance")}",
        "help":"Sends money${marker("Localizable|pay_help")}",
        "title":"Wallet${marker("Localizable|wallet")}",
        "AXUniqueId":"Email Address${marker("Localizable|email_field")}",
        "custom_actions":["Delete${marker("Localizable|delete")}"],
        "frame":{"x":0,"y":0,"width":100,"height":40}}]
    """
    val detail = AxeJsonMapper.parse(json).driverDetail as DriverNodeDetail.IosAxe
    assertEquals("Pay" to "Localizable|pay", detail.label to detail.labelStringKey)
    assertEquals("Your balance" to "Localizable|balance", detail.value to detail.valueStringKey)
    assertEquals("Sends money" to "Localizable|pay_help", detail.help to detail.helpStringKey)
    assertEquals("Wallet", detail.title)
    assertEquals(listOf("Delete"), detail.customActions)
    assertEquals("Email Address", detail.uniqueId)
  }

  @Test
  fun `marker-only and blank fields remain absent`() {
    val detail = AxeJsonMapper.parse(
      """[{"AXLabel":"${marker("T|label")}","AXValue":" ${marker("T|value")}","help":" ","title":"${marker("T|title")}","AXUniqueId":"${marker("T|id")}"}]""",
    ).driverDetail as DriverNodeDetail.IosAxe
    assertNull(detail.label)
    assertNull(detail.labelStringKey)
    assertNull(detail.value)
    assertNull(detail.valueStringKey)
    assertNull(detail.help)
    assertNull(detail.title)
    assertNull(detail.uniqueId)
  }

  @Test
  fun `text without markers carries no key`() {
    val detail = AxeJsonMapper.parse(
      """[{"type":"StaticText","AXLabel":"Hello","frame":{"x":0,"y":0,"width":10,"height":10}}]""",
    ).driverDetail as DriverNodeDetail.IosAxe
    assertEquals("Hello", detail.label)
    assertNull(detail.labelStringKey)
  }
}
