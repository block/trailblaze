package xyz.block.trailblaze.api

/**
 * Reads the localization keys an app appends to its text as invisible characters, and removes
 * them so every other reader sees the text the app would show without them.
 *
 * An app built for string capture can append, after each localized string it shows, a marker
 * naming the string it looked up. Text composed from several localized strings carries one marker
 * per part, in order. This lets a capture say exactly which string a piece of text came from, where
 * matching the text against the app's catalog could only guess.
 *
 * ## Format
 *
 * A marker is a run of Unicode variation selectors (U+E0100 to U+E017F), which fonts draw as
 * nothing:
 *
 * - U+E0101 starts it;
 * - each character of `<namespace>|<key>` follows as U+E0100 plus its code, so only printable
 *   ASCII (U+0020 to U+007E) can be carried;
 * - U+E017F ends it.
 *
 * The namespace is whatever qualifies the key in the app's catalog, such as an iOS strings table
 * (`Localizable|next`) or an Android resource type (`string|next`). It never contains `|`; the key
 * may. An app skips the marker for a string it cannot encode.
 *
 * Only complete markers are read. A marker cut off at the end of the text, as a length limit or
 * truncation leaves one, is removed without a key, as is one with no `|`. Any other variation
 * selector is left in place: they are real text after CJK ideographs.
 */
object LocalizationKeyMarkers {

  /** Every marker character is U+E01xx, whose UTF-16 high surrogate is this. */
  private const val HIGH = '\uDB40'
  private const val START = 0x01
  private const val END = 0x7F
  private val PAYLOAD = 0x20..0x7E

  /**
   * One text's [text] with its markers removed, and [stringKey]: the keys its markers carried, in
   * the order found, as `namespace|key|namespace2|key2`, with `\` and `|` inside a namespace or key
   * escaped as `\\` and `\|`. Null when the text carried no key.
   */
  data class Decoded(val text: String, val stringKey: String?)

  fun decode(raw: String): Decoded {
    if (HIGH !in raw) return Decoded(raw, null)
    val out = StringBuilder(raw.length)
    val keys = mutableListOf<String>()
    var i = 0
    while (i < raw.length) {
      if (raw.selectorAt(i) != START) {
        out.append(raw[i++])
        continue
      }
      val payload = StringBuilder()
      var j = i + 2
      while (raw.selectorAt(j) in PAYLOAD) {
        payload.append(Char(raw.selectorAt(j)))
        j += 2
      }
      when {
        raw.selectorAt(j) == END -> {
          payload.toStringKey()?.let { keys += it }
          i = j + 2
        }
        // Cut off by the end of the text, possibly between the halves of its next character. A
        // complete start alone is left: it may be a real selector.
        j == raw.lastIndex && raw[j] == HIGH || j >= raw.length && payload.isNotEmpty() -> i = raw.length
        else -> out.append(raw[i++])
      }
    }
    return Decoded(out.toString(), keys.takeIf { it.isNotEmpty() }?.joinToString("|"))
  }

  private fun CharSequence.toStringKey(): String? {
    val split = indexOf('|')
    if (split < 0) return null
    return substring(0, split).escaped() + "|" + substring(split + 1).escaped()
  }

  private fun String.escaped(): String = replace("\\", "\\\\").replace("|", "\\|")

  /** The offset from U+E0100 of the character at [i]; any other character gives a value no marker uses. */
  private fun String.selectorAt(i: Int): Int =
    if (i + 1 < length && this[i] == HIGH) this[i + 1].code - 0xDD00 else -1
}

/**
 * [LocalizationKeyMarkers.decode] for one text field: null when removing the markers leaves only
 * blank text. Unmarked text, including empty or blank strings, comes back unchanged.
 */
fun String.decodeLocalizationKeys(): LocalizationKeyMarkers.Decoded? =
  LocalizationKeyMarkers.decode(this).takeUnless { it.text.isBlank() && it.text != this }

/**
 * This text with its localization key markers removed, for app text whose key isn't recorded, such
 * as a tooltip or a custom action's name. Unmarked text comes back unchanged, and text that held
 * only markers comes back empty.
 */
fun String.stripLocalizationKeyMarkers(): String = LocalizationKeyMarkers.decode(this).text
