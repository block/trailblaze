package xyz.block.trailblaze.api

import xyz.block.trailblaze.util.escapeForIdentifier
import xyz.block.trailblaze.util.REGEX_METACHARACTERS
import xyz.block.trailblaze.util.escapeForSelector
import xyz.block.trailblaze.util.unescapeForSelector
import kotlin.math.abs

// ---------------------------------------------------------------------------
// Text-free selector candidates: identify an element without the words it shows
// ---------------------------------------------------------------------------
//
// A selector that matches on displayed text breaks the moment the app runs in another language.
// These strategies find the element through developer-assigned ids and screen structure instead:
// the nearest ancestor with an id, a neighbour with an id, a descendant with an id, or "some text
// with a digit in it". Each candidate is qualified with an `index` when it would otherwise match
// more than the target, so every one resolves to exactly the target on the captured screen.
//
// They feed [TrailblazeNodeSelectorGenerator.enumerateSelectorCandidates] only — the
// hand-authoring menu behind `trailblaze selector suggest`. The recorder's hot path
// ([TrailblazeNodeSelectorGenerator.findBestSelector] and the tap-recording cascade) never runs
// them: each strategy resolves candidate selectors against the whole tree, which costs tens of
// milliseconds on a large screen.

/**
 * A text pattern that matches any text containing a digit: a price, a count, a date. A number
 * survives a language change where the words around it do not, including a locale that writes it
 * in its own digits (Arabic-Indic, Persian, Devanagari, Bengali, Thai, full-width). Those ranges
 * are spelled out because `\d` is ASCII-only on the JVM and in JavaScript, and `\p{Nd}` needs the
 * `u` flag that a browser regex may not get. `[\s\S]` rather than `.` so a multi-line label
 * still matches on dialects that do not let `.` cross a line break.
 */
internal const val NUMBER_SHAPED_TEXT =
  """[\s\S]*[0-9\u0660-\u0669\u06F0-\u06F9\u0966-\u096F\u09E6-\u09EF\u0E50-\u0E59\uFF10-\uFF19][\s\S]*"""

/** How many nearest id-bearing neighbours the spatial strategy tries before giving up. */
private const val NEIGHBOUR_ANCHORS_TRIED = 6

/**
 * The text-free strategies, each producing a selector that resolves to exactly [target] or null.
 * Lazy like the cascade's own strategies, so the caller pays only for what it runs.
 */
internal fun textFreeStrategies(
  root: TrailblazeNode,
  target: TrailblazeNode,
  parentMap: Map<Long, TrailblazeNode>,
): List<Pair<String, () -> TrailblazeNodeSelector?>> {
  val targetMatch = buildStructuralMatch(target.driverDetail)
  val numberShaped = "Text-free: number-shaped text" to {
    numberShapedMatch(target.driverDetail)?.let { qualifyToTarget(root, target, TrailblazeNodeSelector.withMatch(it)) }
  }
  // Web replay builds its locator from the web fields alone and acts on the first match, so an
  // anchor or an index would not narrow anything there.
  if (target.driverDetail is DriverNodeDetail.Web) return listOf(numberShaped)
  return listOf(
    "Text-free: inside nearest ancestor with an id" to {
      generateSequence(parentMap[target.nodeId]) { parentMap[it.nodeId] }.firstNotNullOfOrNull { ancestor ->
        uniqueIdentitySelector(root, ancestor)?.let { anchor ->
          qualifyToTarget(root, target, TrailblazeNodeSelector.withMatch(targetMatch, childOf = anchor))
        }
      }
    },
    "Text-free: next to a neighbour with an id" to {
      target.bounds?.let { targetBounds ->
        // Nearest first, and lazily: only the neighbours tried pay for a uniqueness check.
        root.aggregate()
          .filter { it.nodeId != target.nodeId && it.bounds != null }
          .sortedBy { centerDistance(it.bounds!!, targetBounds) }
          .asSequence()
          .mapNotNull { node -> uniqueIdentitySelector(root, node)?.let { node to it } }
          .take(NEIGHBOUR_ANCHORS_TRIED)
          .firstNotNullOfOrNull { (node, anchor) ->
            buildSpatialSelector(targetMatch, targetBounds, node.bounds!!, anchor)
              ?.let { qualifyToTarget(root, target, it) }
          }
      }
    },
    "Text-free: contains a descendant with an id" to {
      // Breadth-first, so the closest id-bearing descendant anchors the selector.
      generateSequence(target.children) { level -> level.flatMap { it.children }.takeIf { it.isNotEmpty() } }
        .flatten()
        .firstNotNullOfOrNull { descendant ->
          identityMatch(descendant.driverDetail)?.let { match ->
            val anchor = TrailblazeNodeSelector.withMatch(match)
            val selector = if (target.children.any { it.nodeId == descendant.nodeId }) {
              TrailblazeNodeSelector.withMatch(targetMatch, containsChild = anchor)
            } else {
              TrailblazeNodeSelector.withMatch(targetMatch, containsDescendants = listOf(anchor))
            }
            qualifyToTarget(root, target, selector)
          }
        }
    },
    numberShaped,
  )
}

/**
 * Whether [selector] identifies its element without any displayed text, at any depth (anchors
 * included). The one text pattern allowed is [NUMBER_SHAPED_TEXT], which carries no words.
 */
internal fun isTextFreeSelector(selector: TrailblazeNodeSelector): Boolean {
  val ownTextFree = selector.driverMatch?.textPatterns()?.all { it == null || it == NUMBER_SHAPED_TEXT } ?: true
  return ownTextFree && nestedSelectors(selector).all { isTextFreeSelector(it) }
}

/**
 * Orders candidates for [TrailblazeNodeSelectorGenerator.SelectorPreference.TEXT_FREE]. Lower
 * sorts earlier:
 *
 *  - `0` the element's own id
 *  - `1` anchored to an element with an id (ancestor, neighbour, descendant)
 *  - `2` any other text-free selector without an index (type + state, number-shaped text)
 *  - `3` an index counted inside an element with an id
 *  - `4` an index with no id anywhere (class + index, a bare global index) — the most fragile:
 *    any element of that class added above it shifts the count
 *
 * A Maestro-shaped selector whose Maestro fallback would match more ([replaysAsWritten]), and a
 * web selector whose lookup a capture can't show ([tapCheckableOnCapture]: a name pattern, a
 * named `generic`), sorts after every one without that gap, a text-free selector that matches more than the
 * target sorts after every one that does not, and every selector that uses text sorts after all
 * of them. Last of all comes a web selector that replay can't run as written or that matches more
 * than the target: replay acts on the first match, which may be a different element, so a text
 * selector that finds the target alone is the better pick.
 */
internal fun textFreePreferenceRank(target: TrailblazeNode, selector: TrailblazeNodeSelector, unique: Boolean): Int {
  if (target.driverDetail is DriverNodeDetail.Web && !(unique && replaysAsWritten(target.driverDetail, selector))) {
    return 200
  }
  if (!isTextFreeSelector(selector)) return 100
  val ownId = selector.driverMatch?.let { matchTier(it) == 0 } == true
  val anchoredToId = nestedSelectors(selector).any { hasIdentity(it) }
  val tier = when {
    selector.index == null && ownId && !anchoredToId -> 0
    selector.index == null && (ownId || anchoredToId) -> 1
    selector.index == null -> 2
    ownId || anchoredToId -> 3
    else -> 4
  }
  val checkable = replaysAsWritten(target.driverDetail, selector) &&
    (target.driverDetail !is DriverNodeDetail.Web || selector.web?.let(::tapCheckableOnCapture) == true)
  val replayable = if (checkable) tier else tier + 5
  return if (unique) replayable else replayable + 10
}

/**
 * Whether replay finds the element from [selector] the way the resolver does on a capture.
 *
 *  - Web replay builds its Playwright locator from the top-level web fields alone and acts on
 *    the first match, so an `index` or an anchor (childOf, below, containsChild, ...) is unused,
 *    and of those fields it uses only the ones [webFieldsReplayUses] names: a name with no role,
 *    or an nth index alone, builds no locator at all. Some locators also find elements other
 *    than the capture counts ([webLocatorMatchesCapture]).
 *  - A Maestro-shaped selector (androidMaestro / iosMaestro) is resolved against the tree first,
 *    but when that misses (the element is not on screen yet) replay falls back to Maestro, which
 *    has no class matcher: a `classNameRegex` anywhere is dropped, and the selector it lowers to
 *    matches more than the one written.
 */
internal fun replaysAsWritten(detail: DriverNodeDetail, selector: TrailblazeNodeSelector): Boolean = when (detail) {
  is DriverNodeDetail.Web ->
    selector.index == null &&
      nestedSelectors(selector).isEmpty() &&
      selector.web?.let { webFieldsReplayUses(it) == it && webLocatorMatchesCapture(it) } == true
  is DriverNodeDetail.AndroidMaestro, is DriverNodeDetail.IosMaestro -> !usesMaestroClassName(selector)
  else -> true
}

/**
 * Whether the Playwright locator replay builds from [web] can act on the element the capture
 * shows, rather than certainly some other one. Looser than [tapCheckableOnCapture]:
 *
 *  - A capture's `nthIndex` counts elements with the same role and name, while replay applies
 *    `.nth()` to its locator's matches; the two agree only when the locator is role + a literal
 *    name. A pattern (`a.b`, or the number-shaped one) also matches other names.
 *  - A role-only `text` locator is not the text-run lookup (that needs a name): replay looks it
 *    up as ARIA role `generic`, as it does any role outside [WEB_REPLAY_ARIA_ROLES].
 *  - A snapshot leaves out unnamed `generic` / `none` / `presentation` elements, while the
 *    browser's role lookup finds them, so a capture can't show what a role-only one finds.
 */
private fun webLocatorMatchesCapture(web: DriverNodeMatch.Web): Boolean {
  val role = web.ariaRole?.lowercase()
  if (web.nthIndex != null && web.ariaNameRegex?.let { isLiteralName(it) } != true) return false
  // Replay takes the text-run lookup only for `text` as written (case-sensitive), with a name.
  val textRun = web.ariaRole == WEB_TEXT_RUN_ROLE && !web.ariaNameRegex.isNullOrBlank()
  if (web.ariaRole != null && !textRun && role !in WEB_REPLAY_ARIA_ROLES) return false
  if (web.ariaNameRegex == null && role in ROLES_SNAPSHOTS_OMIT) return false
  return true
}

/**
 * Whether a capture shows what replay's lookup for [web] finds, so `selector match --expect
 * unique` can confirm it. Not for a name pattern, which the browser's regex engine reads
 * differently (the number-shaped pick is one), nor for a `generic` / `none` / `presentation`
 * role even when named, which a snapshot mostly omits.
 *
 * A test id and CSS can't be confirmed on a capture either (the browser runs them as DOM
 * queries, which also find hidden elements), but they stay first: they are the stable ids this
 * ranking is for, and the default ranking puts them first too.
 */
private fun tapCheckableOnCapture(web: DriverNodeMatch.Web): Boolean =
  web.ariaNameRegex?.let { isLiteralName(it) } != false && web.ariaRole?.lowercase() !in ROLES_SNAPSHOTS_OMIT

/** Whether replay reads [ariaNameRegex] as one exact name: quoted, or free of regex syntax. */
private fun isLiteralName(ariaNameRegex: String): Boolean =
  unescapeForSelector(ariaNameRegex) != null ||
    ariaNameRegex.removePrefix("^").removeSuffix("$").none { it in REGEX_METACHARACTERS }

private val ROLES_SNAPSHOTS_OMIT = setOf("generic", "none", "presentation")

/** Web roles whose name can be what was typed into them. */
private val WEB_TEXT_INPUT_ROLES = setOf("textbox", "searchbox", "combobox", "spinbutton")

private fun usesMaestroClassName(selector: TrailblazeNodeSelector): Boolean =
  selector.androidMaestro?.classNameRegex != null ||
    selector.iosMaestro?.classNameRegex != null ||
    nestedSelectors(selector).any { usesMaestroClassName(it) }

/**
 * [raw] when it is a web selector replay runs as written and minimizing it left one replay can't
 * ([replaysAsWritten]): the resolver counts an nth index among elements of the same role and
 * name, so role + name + nth minimizes to the nth index alone, which builds no Playwright locator.
 * Null otherwise.
 */
internal fun keepWebReplayFields(
  target: TrailblazeNode,
  raw: TrailblazeNodeSelector,
  minimized: TrailblazeNodeSelector,
): TrailblazeNodeSelector? {
  val detail = target.driverDetail as? DriverNodeDetail.Web ?: return null
  return raw.takeIf { replaysAsWritten(detail, raw) && !replaysAsWritten(detail, minimized) }
}

/**
 * [minimized] with the id-bearing scope (childOf, or a spatial anchor) that [raw] had and the
 * minimizer dropped, when [minimized] still counts an index. The minimizer drops a scope whenever
 * the index happens to read the same without it, but the scoped count is the one that holds when
 * elements are added outside the container. Null when nothing was dropped or restoring it does
 * not resolve to [target] alone.
 */
internal fun restoreIdScope(
  root: TrailblazeNode,
  target: TrailblazeNode,
  raw: TrailblazeNodeSelector,
  minimized: TrailblazeNodeSelector,
): TrailblazeNodeSelector? {
  if (minimized.index == null) return null
  fun TrailblazeNodeSelector?.idScope() = this?.takeIf { hasIdentity(it) }
  var restored = minimized
  if (minimized.childOf == null) raw.childOf.idScope()?.let { restored = restored.copy(childOf = it) }
  if (minimized.below == null) raw.below.idScope()?.let { restored = restored.copy(below = it) }
  if (minimized.above == null) raw.above.idScope()?.let { restored = restored.copy(above = it) }
  if (minimized.leftOf == null) raw.leftOf.idScope()?.let { restored = restored.copy(leftOf = it) }
  if (minimized.rightOf == null) raw.rightOf.idScope()?.let { restored = restored.copy(rightOf = it) }
  return restored.takeIf { it != minimized && isUniqueMatch(root, target, it) }
}

/** A selector on [node]'s developer-assigned ids alone, when that picks out [node] only. */
private fun uniqueIdentitySelector(root: TrailblazeNode, node: TrailblazeNode): TrailblazeNodeSelector? =
  identityMatch(node.driverDetail)?.let { TrailblazeNodeSelector.withMatch(it) }?.takeIf { isUniqueMatch(root, node, it) }

/** [selector] as is when it picks out [target] alone, else with the `index` that does, else null. */
private fun qualifyToTarget(
  root: TrailblazeNode,
  target: TrailblazeNode,
  selector: TrailblazeNodeSelector,
): TrailblazeNodeSelector? = when (val result = TrailblazeNodeSelectorResolver.resolve(root, selector)) {
  is TrailblazeNodeSelectorResolver.ResolveResult.SingleMatch -> selector.takeIf { result.node.nodeId == target.nodeId }
  is TrailblazeNodeSelectorResolver.ResolveResult.MultipleMatches ->
    result.nodes.indexOfFirst { it.nodeId == target.nodeId }
      .takeIf { it >= 0 }
      ?.let { selector.copy(index = it) }
      ?.takeIf { isUniqueMatch(root, target, it) }
  is TrailblazeNodeSelectorResolver.ResolveResult.NoMatch -> null
}

private fun centerDistance(a: TrailblazeNode.Bounds, b: TrailblazeNode.Bounds): Int =
  abs(a.centerX - b.centerX) + abs((a.top + a.bottom) / 2 - (b.top + b.bottom) / 2)

/** Developer-assigned ids only: no type, no state, no text. Null when [detail] carries none. */
private fun identityMatch(detail: DriverNodeDetail): DriverNodeMatch? = when (detail) {
  is DriverNodeDetail.AndroidAccessibility ->
    if (detail.uniqueId != null || detail.resourceId != null || detail.composeTestTag != null) {
      DriverNodeMatch.AndroidAccessibility(
        uniqueId = detail.uniqueId,
        resourceIdRegex = detail.resourceId?.let { escapeForIdentifier(it) },
        composeTestTagRegex = detail.composeTestTag?.let { escapeForSelector(it) },
      )
    } else {
      null
    }
  is DriverNodeDetail.AndroidView -> {
    val tag = detail.tag?.takeIf { it.isNotBlank() }
    if (detail.resourceId != null || tag != null) {
      DriverNodeMatch.AndroidView(
        resourceIdRegex = detail.resourceId?.let { escapeForIdentifier(it) },
        tagRegex = tag?.let { escapeForIdentifier(it) },
      )
    } else {
      null
    }
  }
  is DriverNodeDetail.AndroidMaestro ->
    detail.resourceId?.takeIf { it.isNotBlank() }?.let { DriverNodeMatch.AndroidMaestro(resourceIdRegex = escapeForIdentifier(it)) }
  is DriverNodeDetail.IosMaestro ->
    detail.resourceId?.takeIf { it.isNotBlank() }?.let { DriverNodeMatch.IosMaestro(resourceIdRegex = escapeForIdentifier(it)) }
  is DriverNodeDetail.IosAxe -> detail.uniqueId?.takeIf { it.isNotBlank() }?.let { DriverNodeMatch.IosAxe(uniqueId = it) }
  is DriverNodeDetail.Compose -> detail.testTag?.takeIf { it.isNotBlank() }?.let { DriverNodeMatch.Compose(testTag = it) }
  is DriverNodeDetail.Web -> detail.dataTestId?.takeIf { it.isNotBlank() }?.let { DriverNodeMatch.Web(dataTestId = it) }
}

/**
 * The node's structural match plus [NUMBER_SHAPED_TEXT] on the first text field that shows a
 * digit, or null when none does. Editable fields are skipped: what a user typed is not identity.
 */
private fun numberShapedMatch(detail: DriverNodeDetail): DriverNodeMatch? {
  fun String?.hasDigit() = this?.any { it.isDigit() } == true
  return when (detail) {
    is DriverNodeDetail.AndroidAccessibility -> {
      val base = buildStructuralMatch(detail) as? DriverNodeMatch.AndroidAccessibility ?: DriverNodeMatch.AndroidAccessibility()
      when {
        !detail.isEditable && detail.text.hasDigit() -> base.copy(textRegex = NUMBER_SHAPED_TEXT)
        detail.contentDescription.hasDigit() -> base.copy(contentDescriptionRegex = NUMBER_SHAPED_TEXT)
        else -> null
      }
    }
    is DriverNodeDetail.AndroidView -> {
      val base = buildStructuralMatch(detail) as? DriverNodeMatch.AndroidView ?: DriverNodeMatch.AndroidView()
      when {
        !detail.isEditable && detail.text.hasDigit() -> base.copy(textRegex = NUMBER_SHAPED_TEXT)
        detail.contentDescription.hasDigit() -> base.copy(contentDescriptionRegex = NUMBER_SHAPED_TEXT)
        else -> null
      }
    }
    is DriverNodeDetail.AndroidMaestro -> {
      val base = buildStructuralMatch(detail) as? DriverNodeMatch.AndroidMaestro ?: DriverNodeMatch.AndroidMaestro()
      when {
        !isMaestroTextInput(detail.className, detail.hintText, android = true) &&
          detail.text.hasDigit() -> base.copy(textRegex = NUMBER_SHAPED_TEXT)
        detail.accessibilityText.hasDigit() -> base.copy(accessibilityTextRegex = NUMBER_SHAPED_TEXT)
        else -> null
      }
    }
    is DriverNodeDetail.IosMaestro -> {
      val base = buildStructuralMatch(detail) as? DriverNodeMatch.IosMaestro ?: DriverNodeMatch.IosMaestro()
      when {
        !isMaestroTextInput(detail.className, detail.hintText, android = false) &&
          detail.text.hasDigit() -> base.copy(textRegex = NUMBER_SHAPED_TEXT)
        detail.accessibilityText.hasDigit() -> base.copy(accessibilityTextRegex = NUMBER_SHAPED_TEXT)
        else -> null
      }
    }
    is DriverNodeDetail.IosAxe -> {
      val base = buildStructuralMatch(detail) as? DriverNodeMatch.IosAxe ?: DriverNodeMatch.IosAxe()
      when {
        detail.label.hasDigit() -> base.copy(labelRegex = NUMBER_SHAPED_TEXT)
        !detail.isAxeTextInput() && detail.value.hasDigit() -> base.copy(valueRegex = NUMBER_SHAPED_TEXT)
        else -> null
      }
    }
    is DriverNodeDetail.Compose -> {
      val base = buildStructuralMatch(detail) as? DriverNodeMatch.Compose ?: DriverNodeMatch.Compose()
      when {
        detail.editableText == null && detail.text.hasDigit() -> base.copy(textRegex = NUMBER_SHAPED_TEXT)
        detail.contentDescription.hasDigit() -> base.copy(contentDescriptionRegex = NUMBER_SHAPED_TEXT)
        else -> null
      }
    }
    is DriverNodeDetail.Web -> {
      val base = buildStructuralMatch(detail) as? DriverNodeMatch.Web ?: DriverNodeMatch.Web()
      // A snapshot gives an unlabeled field its typed value as its name.
      val typedValue = detail.ariaRole?.lowercase() in WEB_TEXT_INPUT_ROLES
      if (!typedValue && detail.ariaName.hasDigit()) base.copy(ariaNameRegex = NUMBER_SHAPED_TEXT) else null
    }
  }
}

/**
 * Whether a Maestro-captured element takes typed input, so its `text` is what was typed rather
 * than a label. Maestro records no editable flag, so this reads the placeholder (only inputs have
 * one) and the class: `EditText` on Android; on iOS, `UITextField`, `UITextView` and the app
 * classes named like them (any class naming a text field, text view, text area or input).
 */
private fun isMaestroTextInput(className: String?, hintText: String?, android: Boolean): Boolean {
  if (!hintText.isNullOrBlank()) return true
  val name = className ?: return false
  return if (android) {
    name.endsWith("EditText") || name.endsWith("AutoCompleteTextView")
  } else {
    MAESTRO_IOS_TEXT_INPUT_CLASS.containsMatchIn(name)
  }
}

private val MAESTRO_IOS_TEXT_INPUT_CLASS = Regex("TextField|TextView|TextArea|SearchField|FieldEditor|Input")

/** Every pattern on [this] that matches displayed (and so translated) text. */
private fun DriverNodeMatch.textPatterns(): List<String?> = when (this) {
  is DriverNodeMatch.AndroidAccessibility -> listOf(
    textRegex, contentDescriptionRegex, hintTextRegex, labeledByTextRegex,
    stateDescriptionRegex, paneTitleRegex, roleDescriptionRegex,
  )
  is DriverNodeMatch.AndroidView -> listOf(textRegex, contentDescriptionRegex, hintTextRegex, stateDescriptionRegex, errorTextRegex)
  is DriverNodeMatch.AndroidMaestro -> listOf(textRegex, accessibilityTextRegex, hintTextRegex)
  is DriverNodeMatch.IosMaestro -> listOf(textRegex, accessibilityTextRegex, hintTextRegex)
  is DriverNodeMatch.IosAxe -> listOf(labelRegex, valueRegex, titleRegex, customAction)
  is DriverNodeMatch.Compose -> listOf(
    textRegex, editableTextRegex, contentDescriptionRegex, stateDescriptionRegex, paneTitleRegex, errorTextRegex,
  )
  is DriverNodeMatch.Web -> listOf(ariaNameRegex, ariaDescriptorRegex)
}

private fun nestedSelectors(selector: TrailblazeNodeSelector): List<TrailblazeNodeSelector> =
  listOfNotNull(selector.childOf, selector.containsChild, selector.below, selector.above, selector.leftOf, selector.rightOf) +
    selector.containsDescendants.orEmpty()

private fun hasIdentity(selector: TrailblazeNodeSelector): Boolean =
  selector.driverMatch?.let { matchTier(it) == 0 } == true || nestedSelectors(selector).any { hasIdentity(it) }

/** AX roles whose `value` is what was typed into them rather than what the app shows. */
private val AXE_TEXT_INPUT_ROLES = setOf("AXTextField", "AXSecureTextField", "AXSearchField", "AXTextArea", "AXComboBox")

private fun DriverNodeDetail.IosAxe.isAxeTextInput(): Boolean =
  role in AXE_TEXT_INPUT_ROLES || subrole in AXE_TEXT_INPUT_ROLES
