package xyz.block.trailblaze.events

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * A media state for a named stage [slot], embedded in a domain event's data under `"$stage"`.
 * A null [attachment] clears the slot. Attachment paths are interpreted by the viewer's existing
 * resolver, not by this helper.
 */
data class StageMark(val slot: String, val attachment: AttachmentRef?, val note: String? = null) {
  init {
    require(slot.isNotBlank()) { "A stage slot must not be blank" }
    require(attachment == null || attachment.sizeBytes >= 0) { "Attachment size must not be negative" }
  }

  /** Returns [data] with this mark, preserving other fields and replacing any previous stage mark. */
  fun intoData(data: JsonObject): JsonObject = buildJsonObject {
    data.forEach { (key, value) -> put(key, value) }
    put(MARKER_FIELD, buildJsonObject {
      put("slot", slot)
      put("attachment", attachment?.let { Json.encodeToJsonElement(AttachmentRef.serializer(), it) } ?: JsonNull)
      note?.let { put("note", it) }
    })
  }

  companion object {
    const val MARKER_FIELD: String = "\$stage"

    /**
     * Reads only [data]'s own stage object, never nested objects. Requires a nonblank string slot
     * and an explicit attachment (null or a detected [AttachmentRef]). A present non-string note,
     * including JSON null, rejects the mark. Unknown fields are ignored; slot text is preserved.
     */
    fun fromDataOrNull(data: JsonElement): StageMark? {
      val stage = (data as? JsonObject)?.get(MARKER_FIELD) as? JsonObject ?: return null
      val slot = (stage["slot"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
      if (slot.isBlank()) return null
      val attachment = when (val value = stage["attachment"] ?: return null) {
        JsonNull -> null
        is JsonObject -> AttachmentRef.fromJsonObjectOrNull(value) ?: return null
        else -> return null
      }
      val note = if (stage.containsKey("note")) {
        (stage["note"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
      } else null
      return StageMark(slot, attachment, note)
    }
  }
}
