package xyz.block.trailblaze.events

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

class StageMarkTest {
  @Test
  fun `writer preserves domain fields and replaces only the stage mark`() {
    val original = Json.parseToJsonElement("""{"kind":"frame","details":{"value":3},"${'$'}stage":{"old":true}}""").jsonObject
    val mark = StageMark(" preview ", AttachmentRef("attachments/frame.png", "image/png", 12, "Frame"), "updated")
    val encoded = mark.intoData(original)

    assertEquals(mark, StageMark.fromDataOrNull(encoded))
    assertEquals(original.filterKeys { it != StageMark.MARKER_FIELD }, encoded.filterKeys { it != StageMark.MARKER_FIELD })
    assertEquals(Json.parseToJsonElement("""{"old":true}"""), original[StageMark.MARKER_FIELD])
    assertEquals(JsonPrimitive(true), encoded[StageMark.MARKER_FIELD]!!.jsonObject["attachment"]!!.jsonObject[AttachmentRef.MARKER_FIELD])
  }

  @Test
  fun `writer keeps explicit clear and omits absent note`() {
    val encoded = StageMark("preview", null).intoData(JsonObject(emptyMap()))
    assertEquals(Json.parseToJsonElement("""{"${'$'}stage":{"slot":"preview","attachment":null}}"""), encoded)
    assertEquals(StageMark("preview", null), StageMark.fromDataOrNull(encoded))
  }

  @Test
  fun `writer accepts zero byte refs for any media type`() {
    listOf("image/png", "audio/wav", "video/mp4").forEach { mimeType ->
      val mark = StageMark("media", AttachmentRef("attachments/empty", mimeType, 0), "")
      assertEquals(mark, StageMark.fromDataOrNull(mark.intoData(JsonObject(emptyMap()))))
    }
  }

  @Test
  fun `reader rejects malformed and nested stage marks`() {
    listOf(
      "null", "[]", "{}", """{"slot":"preview","attachment":null}""",
      """{"nested":{"${'$'}stage":{"slot":"preview","attachment":null}}}""",
      """{"${'$'}stage":true}""", """{"${'$'}stage":[]}""",
      """{"${'$'}stage":{"slot":"","attachment":null}}""",
      """{"${'$'}stage":{"slot":"  ","attachment":null}}""",
      """{"${'$'}stage":{"slot":1,"attachment":null}}""",
      """{"${'$'}stage":{"attachment":null}}""",
      """{"${'$'}stage":{"slot":"preview"}}""",
      """{"${'$'}stage":{"slot":"preview","attachment":0}}""",
      """{"${'$'}stage":{"slot":"preview","attachment":null,"note":null}}""",
      """{"${'$'}stage":{"slot":"preview","attachment":null,"note":false}}""",
      """{"${'$'}stage":{"slot":"preview","attachment":{"${'$'}attachment":false,"path":"frame.png","mimeType":"image/png","sizeBytes":0}}}""",
    ).forEach { assertNull(StageMark.fromDataOrNull(Json.parseToJsonElement(it)), it) }
  }

  @Test
  fun `reader delegates attachment semantics without resolving paths`() {
    val data = Json.parseToJsonElement("""{"${'$'}stage":{"slot":"media","attachment":{"${'$'}attachment":true,"path":"../frame.png","mimeType":"image/png","sizeBytes":5.9,"label":7},"extra":true}}""")
    assertEquals(StageMark("media", AttachmentRef("../frame.png", "image/png", 5)), StageMark.fromDataOrNull(data))
  }

  @Test
  fun `writer refuses invalid slot and negative byte counts`() {
    listOf("", " \t\n").forEach { slot ->
      assertFailsWith<IllegalArgumentException> { StageMark(slot, null) }
      assertFailsWith<IllegalArgumentException> { StageMark("media", null).copy(slot = slot) }
    }
    assertFailsWith<IllegalArgumentException> { StageMark("media", AttachmentRef("frame.png", "image/png", -1)) }
  }
}
