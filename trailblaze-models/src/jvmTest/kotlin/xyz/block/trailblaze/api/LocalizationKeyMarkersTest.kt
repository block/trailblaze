package xyz.block.trailblaze.api

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class LocalizationKeyMarkersTest {

  private fun vs(offset: Int) = String(Character.toChars(0xE0100 + offset))

  private fun marker(payload: String) = vs(0x01) + payload.map { vs(it.code) }.joinToString("") + vs(0x7F)

  private fun decoded(text: String, stringKey: String? = null) = LocalizationKeyMarkers.Decoded(text, stringKey)

  @Test
  fun `nullable decoding omits marker-only and marked blank text`() {
    for (raw in listOf(marker("T|key"), " \t" + marker("T|key"), marker("missing namespace"), marker("T|key").dropLast(2))) {
      assertNull(raw.decodeLocalizationKeys())
    }
  }

  @Test
  fun `nullable decoding preserves unmarked blanks and real variation selectors`() {
    for (raw in listOf("", " \t", "葛" + vs(0x01))) {
      assertEquals(decoded(raw), raw.decodeLocalizationKeys())
    }
  }

  @Test
  fun `nullable decoding keeps visible text and its key`() {
    assertEquals(decoded("Next", "T|next"), ("Next" + marker("T|next")).decodeLocalizationKeys())
  }

  @Test
  fun `stripping drops every marker and leaves unmarked text unchanged`() {
    assertEquals("Next step", ("Next" + marker("T|next") + " step" + marker("T|step")).stripLocalizationKeyMarkers())
    assertEquals("", marker("T|key").stripLocalizationKeyMarkers())
    assertEquals(" \t", " \t".stripLocalizationKeyMarkers())
  }

  @Test
  fun `reads a marker and removes it`() {
    assertEquals(decoded("Next", "Localizable|next"), LocalizationKeyMarkers.decode("Next" + marker("Localizable|next")))
  }

  @Test
  fun `joins several markers in one text in the order found`() {
    val text = "Pay \$1" + marker("Payments|pay_from") + " from balance" + marker("Payments|balance")
    assertEquals(
      decoded("Pay \$1 from balance", "Payments|pay_from|Payments|balance"),
      LocalizationKeyMarkers.decode(text),
    )
  }

  @Test
  fun `escapes a pipe or backslash inside a key`() {
    assertEquals(
      decoded("A", "Localizable|a\\|b|string|c\\\\d"),
      LocalizationKeyMarkers.decode("A" + marker("Localizable|a|b") + marker("string|c\\d")),
    )
  }

  @Test
  fun `leaves text without markers unchanged`() {
    assertEquals(decoded("Hi 👋"), LocalizationKeyMarkers.decode("Hi 👋"))
  }

  @Test
  fun `removes a marker with no namespace without a key`() {
    assertEquals(decoded("Send"), LocalizationKeyMarkers.decode("Send" + marker("next")))
  }

  @Test
  fun `removes markers cut off at any point after the payload begins`() {
    val marked = marker("T|key")
    for (end in 3 until marked.length) {
      assertEquals(decoded("Send"), LocalizationKeyMarkers.decode("Send" + marked.take(end)))
    }
    val interrupted = "Send" + marked.dropLast(2) + "x"
    assertEquals(decoded(interrupted), LocalizationKeyMarkers.decode(interrupted))
    val otherSurrogate = "Send" + marked.dropLast(2) + "\uD83D"
    assertEquals(decoded(otherSurrogate), LocalizationKeyMarkers.decode(otherSurrogate))
  }

  @Test
  fun `leaves a variation selector that is real text`() {
    // An ideographic variation sequence: 葛 followed by VS18 (U+E0101), the marker start, alone.
    val ivs = "葛" + vs(0x01)
    assertEquals(decoded(ivs), LocalizationKeyMarkers.decode(ivs))
    assertEquals(decoded("$ivs and more"), LocalizationKeyMarkers.decode("$ivs and more"))
    val vs17 = "葛" + vs(0x00) + "x"
    assertEquals(decoded(vs17), LocalizationKeyMarkers.decode(vs17))
  }
}
