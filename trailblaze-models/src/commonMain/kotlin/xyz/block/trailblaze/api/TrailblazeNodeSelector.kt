package xyz.block.trailblaze.api

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Rich element selector for [TrailblazeNode] trees.
 *
 * This is the successor to [TrailblazeElementSelector] for non-Maestro drivers.
 * Where [TrailblazeElementSelector] can only match on the limited properties that
 * Maestro's Orchestra supports (text, id, enabled, selected, checked, focused),
 * this selector can match on the full surface of each driver's native properties.
 *
 * ## Structure
 * - **[driverMatch]**: Driver-specific property matching (className, inputType, etc.)
 * - **Spatial relationships**: [above], [below], [leftOf], [rightOf]
 * - **Hierarchy**: [childOf], [containsChild], [containsDescendants]
 * - **Positioning**: [index] (last resort, applied after spatial sort)
 *
 * ## Recording flow
 * 1. User taps on screen → coordinates identify the target [TrailblazeNode]
 * 2. Selector generator examines the target and its context in the tree
 * 3. Generator produces a [TrailblazeNodeSelector] using driver-specific properties
 * 4. Selector is stored in the recording alongside fallback coordinates
 *
 * ## Playback flow
 * 1. Resolver matches the [TrailblazeNodeSelector] against the live [TrailblazeNode] tree
 * 2. If exactly one match → tap its center
 * 3. If no match → fall back to recorded coordinates
 *
 * ## Compatibility
 * [TrailblazeElementSelector] remains unchanged for Maestro-based paths.
 * This selector is used only by drivers that produce [TrailblazeNode] trees.
 *
 * @see TrailblazeElementSelector for the legacy Maestro-compatible selector
 */
@Serializable
data class TrailblazeNodeSelector(
  /**
   * Android Accessibility driver matcher. Set this when matching against
   * [DriverNodeDetail.AndroidAccessibility] nodes.
   */
  val androidAccessibility: DriverNodeMatch.AndroidAccessibility? = null,

  /**
   * Classic Android View matcher, for [DriverNodeDetail.AndroidView] nodes captured in-process
   * from the live view objects. Strict (case-sensitive) matching, unlike [androidMaestro].
   */
  val androidView: DriverNodeMatch.AndroidView? = null,

  /** Android Maestro driver matcher. */
  val androidMaestro: DriverNodeMatch.AndroidMaestro? = null,

  /** Web (Playwright) driver matcher. */
  val web: DriverNodeMatch.Web? = null,

  /** Compose driver matcher. */
  val compose: DriverNodeMatch.Compose? = null,

  /** iOS Maestro accessibility hierarchy matcher. */
  val iosMaestro: DriverNodeMatch.IosMaestro? = null,

  /** iOS AXe (Apple Accessibility API) matcher — used when the tree is [DriverNodeDetail.IosAxe]. */
  val iosAxe: DriverNodeMatch.IosAxe? = null,

  // --- Spatial relationships ---

  /** Target must be below (lower Y) an element matching this selector. */
  val below: TrailblazeNodeSelector? = null,

  /** Target must be above (higher Y) an element matching this selector. */
  val above: TrailblazeNodeSelector? = null,

  /** Target must be left of an element matching this selector. */
  val leftOf: TrailblazeNodeSelector? = null,

  /** Target must be right of an element matching this selector. */
  val rightOf: TrailblazeNodeSelector? = null,

  // --- Hierarchy ---

  /** Target must be a descendant of an element matching this selector. */
  val childOf: TrailblazeNodeSelector? = null,

  /** Target must have a direct child matching this selector. */
  val containsChild: TrailblazeNodeSelector? = null,

  /** Target must have descendants matching ALL of these selectors. */
  val containsDescendants: List<TrailblazeNodeSelector>? = null,

  // --- Positioning ---

  /**
   * 0-based index among all matches, sorted top-to-bottom then left-to-right.
   * Applied after all other predicates. Last resort for disambiguation.
   */
  val index: Int? = null,
) {
  /**
   * Returns the active driver match, whichever driver-specific field is set.
   * At most one should be non-null.
   */
  @kotlinx.serialization.Transient
  val driverMatch: DriverNodeMatch?
    get() =
      androidAccessibility ?: androidView ?: androidMaestro ?: web ?: compose ?: iosMaestro ?: iosAxe

  companion object {
    /**
     * Creates a [TrailblazeNodeSelector] from a [DriverNodeMatch], dispatching to
     * the appropriate driver-specific field.
     */
    fun withMatch(
      match: DriverNodeMatch?,
      below: TrailblazeNodeSelector? = null,
      above: TrailblazeNodeSelector? = null,
      leftOf: TrailblazeNodeSelector? = null,
      rightOf: TrailblazeNodeSelector? = null,
      childOf: TrailblazeNodeSelector? = null,
      containsChild: TrailblazeNodeSelector? = null,
      containsDescendants: List<TrailblazeNodeSelector>? = null,
      index: Int? = null,
    ): TrailblazeNodeSelector = TrailblazeNodeSelector(
      androidAccessibility = match as? DriverNodeMatch.AndroidAccessibility,
      androidView = match as? DriverNodeMatch.AndroidView,
      androidMaestro = match as? DriverNodeMatch.AndroidMaestro,
      web = match as? DriverNodeMatch.Web,
      compose = match as? DriverNodeMatch.Compose,
      iosMaestro = match as? DriverNodeMatch.IosMaestro,
      iosAxe = match as? DriverNodeMatch.IosAxe,
      below = below,
      above = above,
      leftOf = leftOf,
      rightOf = rightOf,
      childOf = childOf,
      containsChild = containsChild,
      containsDescendants = containsDescendants,
      index = index,
    )
  }

  fun description(): String = buildString {
    driverMatch?.let { append(it.description()) }
    below?.let { d -> append(", below ${d.description()}") }
    above?.let { d -> append(", above ${d.description()}") }
    leftOf?.let { d -> append(", left of ${d.description()}") }
    rightOf?.let { d -> append(", right of ${d.description()}") }
    childOf?.let { d -> append(", child of ${d.description()}") }
    containsChild?.let { d -> append(", contains child ${d.description()}") }
    containsDescendants?.let { descs ->
      append(", contains descendants [${descs.joinToString(", ") { it.description() }}]")
    }
    index?.let { append(", index=$it") }
  }.trimStart(',', ' ')

  /**
   * Converts this [TrailblazeNodeSelector] to a legacy [TrailblazeElementSelector] for
   * backward compatibility. Maps driver-specific properties to the closest
   * [TrailblazeElementSelector] equivalents.
   *
   * Maestro's `textRegex` matches against `resolveText()` (text ?? hintText ?? accessibilityText),
   * so any text-like field maps to `textRegex`. Properties without a legacy equivalent
   * (className, hintText as a distinct field) are folded into the closest match.
   */
  fun toTrailblazeElementSelector(): TrailblazeElementSelector {
    var textRegex: String? = null
    var idRegex: String? = null
    var focused: Boolean? = null
    var selected: Boolean? = null
    var enabled: Boolean? = null
    var checked: Boolean? = null

    when (val match = driverMatch) {
      is DriverNodeMatch.IosMaestro -> {
        textRegex = match.textRegex ?: match.hintTextRegex ?: match.accessibilityTextRegex
        idRegex = match.resourceIdRegex
        focused = match.focused
        selected = match.selected
      }
      is DriverNodeMatch.IosAxe -> {
        // Legacy adapter: map AX-native match fields onto the Maestro-shaped
        // TrailblazeElementSelector as best we can. AX-only concepts (subrole,
        // role, customAction) have no equivalent and get dropped.
        textRegex = match.labelRegex ?: match.valueRegex ?: match.titleRegex
        idRegex = match.uniqueId
        enabled = match.enabled
      }
      is DriverNodeMatch.AndroidMaestro -> {
        textRegex = match.textRegex ?: match.hintTextRegex ?: match.accessibilityTextRegex
        idRegex = match.resourceIdRegex
        focused = match.focused
        selected = match.selected
        enabled = match.enabled
        checked = match.checked
      }
      is DriverNodeMatch.AndroidAccessibility -> {
        textRegex = match.textRegex ?: match.contentDescriptionRegex ?: match.hintTextRegex
        idRegex = match.resourceIdRegex
      }
      is DriverNodeMatch.AndroidView -> {
        // tag/className/errorText/inputType have no legacy equivalent and are dropped, same as
        // the other native shapes. The legacy selector is also evaluated with Maestro's lenient
        // semantics, so this conversion widens the match — only use it on the legacy path.
        textRegex = match.textRegex ?: match.contentDescriptionRegex ?: match.hintTextRegex
        idRegex = match.resourceIdRegex
        focused = match.isFocused
        selected = match.isSelected
        enabled = match.isEnabled
        checked = match.isChecked
      }
      is DriverNodeMatch.Compose -> {
        textRegex = match.textRegex
      }
      is DriverNodeMatch.Web -> {
        textRegex = match.ariaNameRegex ?: match.ariaDescriptorRegex
      }
      null -> {}
    }

    return TrailblazeElementSelector(
      textRegex = textRegex,
      idRegex = idRegex,
      focused = focused,
      selected = selected,
      enabled = enabled,
      checked = checked,
      index = this.index?.toString(),
      below = this.below?.toTrailblazeElementSelector(),
      above = this.above?.toTrailblazeElementSelector(),
      leftOf = this.leftOf?.toTrailblazeElementSelector(),
      rightOf = this.rightOf?.toTrailblazeElementSelector(),
      childOf = this.childOf?.toTrailblazeElementSelector(),
      containsChild = this.containsChild?.toTrailblazeElementSelector(),
      containsDescendants = this.containsDescendants?.map { it.toTrailblazeElementSelector() },
    )
  }
}

/**
 * Driver-specific property matcher. Each variant corresponds to a [DriverNodeDetail] variant
 * and can match on any of that driver's matchable properties.
 *
 * Only non-null fields are used as predicates — null means "don't care about this property."
 *
 * **String fields (`*Regex`) are regex-OR-literal, not pure regex.** Each is matched as a regex
 * against the whole property value, falling back to exact full-string equality when the regex
 * doesn't match (`regex.matches(text) || text == pattern`). Matching is full-string (anchored),
 * never substring. A value whose regex leg can never match — a price `$5.00`, whose leading `$` is
 * a regex end-anchor — resolves purely through the literal fallback, so `textRegex: $5.00` needs no
 * hand-escaping and is identical to `textRegex: \Q$5.00\E`.
 *
 * The `\Q…\E` form ([xyz.block.trailblaze.util.escapeForSelector]) is what the recorder/generator
 * emits for metacharacter-bearing values. De-escaping it by hand is behavior-preserving only when
 * the bare value isn't a valid regex or its regex leg can't match (the leading-`$` case) — a value
 * whose metacharacters form a *valid* regex is NOT interchangeable with its escaped form (bare
 * `v1.2` also matches `v1x2`; bare `Reward (1000)` also matches `Reward 1000`). That's why the
 * generator only de-escapes behind a uniqueness gate (`TrailblazeNodeSelectorMinimizer`).
 *
 * Case-sensitivity: the regex leg follows the shape (native = case-sensitive; Maestro-authored =
 * case-insensitive), but the exact-equality fallback is always case-sensitive. Full semantics and
 * the locked cross-language contract live on [TrailblazeNodeSelectorResolver.matchesPattern].
 */
@Serializable
sealed interface DriverNodeMatch {

  /** Human-readable description of what this matcher selects. */
  fun description(): String

  // ---------------------------------------------------------------------------
  // Android Accessibility matcher
  // ---------------------------------------------------------------------------

  /**
   * Matches against [DriverNodeDetail.AndroidAccessibility] nodes.
   *
   * Only properties from [DriverNodeDetail.AndroidAccessibility.MATCHABLE_PROPERTIES]
   * should be set here. All fields are optional — only non-null fields act as predicates.
   * String (`*Regex`) fields are regex-OR-exact-literal — see [DriverNodeMatch]; values like
   * `$5.00` need no escaping.
   */
  @Serializable
  @SerialName("androidAccessibility")
  data class AndroidAccessibility(
    // Identity
    val classNameRegex: String? = null,
    val resourceIdRegex: String? = null,
    val uniqueId: String? = null,
    val composeTestTagRegex: String? = null,

    // Text (regex, falls back to exact full-string match)
    val textRegex: String? = null,
    val contentDescriptionRegex: String? = null,
    val hintTextRegex: String? = null,
    val labeledByTextRegex: String? = null,
    val stateDescriptionRegex: String? = null,
    val paneTitleRegex: String? = null,
    val roleDescriptionRegex: String? = null,

    // State (exact matching)
    val isEnabled: Boolean? = null,
    val isClickable: Boolean? = null,
    val isCheckable: Boolean? = null,
    val isChecked: Boolean? = null,
    val isSelected: Boolean? = null,
    val isFocused: Boolean? = null,
    val isEditable: Boolean? = null,
    val isScrollable: Boolean? = null,
    val isPassword: Boolean? = null,
    val isHeading: Boolean? = null,
    val isMultiLine: Boolean? = null,

    // Input
    val inputType: Int? = null,

    // Collection semantics
    val collectionItemRowIndex: Int? = null,
    val collectionItemColumnIndex: Int? = null,

    /**
     * Opt-in, never recorded: `true` requires Android's `isVisibleToUser` flag, so a hidden control
     * that keeps its label and bounds stops matching. Android can mark visible Compose content hidden.
     */
    val isVisibleToUser: Boolean? = null,
  ) : DriverNodeMatch {

    override fun description(): String = buildString {
      val parts = mutableListOf<String>()
      classNameRegex?.let { parts.add("class~\"$it\"") }
      resourceIdRegex?.let { parts.add("id~\"$it\"") }
      uniqueId?.let { parts.add("uid=\"$it\"") }
      composeTestTagRegex?.let { parts.add("testTag~\"$it\"") }
      textRegex?.let { parts.add("\"$it\"") }
      contentDescriptionRegex?.let { parts.add("desc~\"$it\"") }
      hintTextRegex?.let { parts.add("hint~\"$it\"") }
      labeledByTextRegex?.let { parts.add("labeledBy~\"$it\"") }
      stateDescriptionRegex?.let { parts.add("state~\"$it\"") }
      paneTitleRegex?.let { parts.add("pane~\"$it\"") }
      roleDescriptionRegex?.let { parts.add("role~\"$it\"") }
      isEnabled?.let { parts.add(if (it) "enabled" else "disabled") }
      isClickable?.let { parts.add(if (it) "clickable" else "not clickable") }
      isCheckable?.let { parts.add(if (it) "checkable" else "not checkable") }
      isChecked?.let { parts.add(if (it) "checked" else "unchecked") }
      isSelected?.let { parts.add(if (it) "selected" else "not selected") }
      isFocused?.let { parts.add(if (it) "focused" else "not focused") }
      isEditable?.let { parts.add(if (it) "editable" else "not editable") }
      isScrollable?.let { parts.add(if (it) "scrollable" else "not scrollable") }
      isPassword?.let { parts.add(if (it) "password" else "not password") }
      isHeading?.let { parts.add(if (it) "heading" else "not heading") }
      isMultiLine?.let { parts.add(if (it) "multiline" else "singleline") }
      inputType?.let { parts.add("inputType=$it") }
      collectionItemRowIndex?.let { parts.add("row=$it") }
      collectionItemColumnIndex?.let { parts.add("col=$it") }
      isVisibleToUser?.let { parts.add(if (it) "visible to user" else "hidden from user") }
      append(parts.joinToString(", "))
    }
  }

  // ---------------------------------------------------------------------------
  // Android View matcher (live android.view.View objects, in-process)
  // ---------------------------------------------------------------------------

  /**
   * Matches against [DriverNodeDetail.AndroidView] nodes.
   *
   * Only properties from [DriverNodeDetail.AndroidView.MATCHABLE_PROPERTIES] are exposed. All
   * fields are optional — only non-null fields act as predicates.
   *
   * `*Regex` fields are matched with **strict, case-sensitive** semantics (regex-OR-exact-literal,
   * see [DriverNodeMatch]), not the lenient Maestro dialect that [AndroidMaestro] carries. This is
   * a native shape authored against a native tree, so `textRegex: "cancel"` does not match
   * "Cancel"; opt into case-insensitivity with a leading `(?i)`.
   */
  @Serializable
  @SerialName("androidView")
  data class AndroidView(
    // Identity
    /** **Matchable.** The view's real runtime class, un-sanitized (custom classes included). */
    val classNameRegex: String? = null,
    /** **Matchable.** Resource name of `view.id`, e.g. `com.example:id/btn_continue`. */
    val resourceIdRegex: String? = null,
    /** **Matchable.** `view.tag` as a string — View-only, invisible to the a11y tree. */
    val tagRegex: String? = null,

    // Text
    /** **Matchable.** Matched against `resolveText()`: text > hintText > contentDescription. */
    val textRegex: String? = null,
    val contentDescriptionRegex: String? = null,
    val hintTextRegex: String? = null,
    val stateDescriptionRegex: String? = null,
    /** **Matchable.** `TextView.error` — assert that a field shows a specific validation error. */
    val errorTextRegex: String? = null,

    // State
    val isEnabled: Boolean? = null,
    val isClickable: Boolean? = null,
    /** **Matchable.** Only matches views that are [android.widget.Checkable] at all. */
    val isChecked: Boolean? = null,
    val isSelected: Boolean? = null,
    val isFocused: Boolean? = null,
    val isEditable: Boolean? = null,
    val isPassword: Boolean? = null,

    // Input
    /** **Matchable.** `TextView.inputType`, using Android's `InputType` constants. */
    val inputType: Int? = null,
  ) : DriverNodeMatch {

    override fun description(): String = buildString {
      val parts = mutableListOf<String>()
      classNameRegex?.let { parts.add("class~\"$it\"") }
      resourceIdRegex?.let { parts.add("id~\"$it\"") }
      tagRegex?.let { parts.add("tag~\"$it\"") }
      textRegex?.let { parts.add("\"$it\"") }
      contentDescriptionRegex?.let { parts.add("desc~\"$it\"") }
      hintTextRegex?.let { parts.add("hint~\"$it\"") }
      stateDescriptionRegex?.let { parts.add("state~\"$it\"") }
      errorTextRegex?.let { parts.add("error~\"$it\"") }
      isEnabled?.let { parts.add(if (it) "enabled" else "disabled") }
      isClickable?.let { parts.add(if (it) "clickable" else "not clickable") }
      isChecked?.let { parts.add(if (it) "checked" else "unchecked") }
      isSelected?.let { parts.add(if (it) "selected" else "not selected") }
      isFocused?.let { parts.add(if (it) "focused" else "not focused") }
      isEditable?.let { parts.add(if (it) "editable" else "not editable") }
      isPassword?.let { parts.add(if (it) "password" else "not password") }
      inputType?.let { parts.add("inputType=$it") }
      append(parts.joinToString(", "))
    }
  }

  // ---------------------------------------------------------------------------
  // Android Maestro matcher
  // ---------------------------------------------------------------------------

  /**
   * Matches against [DriverNodeDetail.AndroidMaestro] nodes.
   *
   * This mirrors [TrailblazeElementSelector]'s matching capabilities but operates
   * on [TrailblazeNode] trees rather than [ViewHierarchyTreeNode].
   */
  @Serializable
  @SerialName("androidMaestro")
  data class AndroidMaestro(
    val textRegex: String? = null,
    val resourceIdRegex: String? = null,
    val accessibilityTextRegex: String? = null,
    val classNameRegex: String? = null,
    val hintTextRegex: String? = null,
    val clickable: Boolean? = null,
    val enabled: Boolean? = null,
    val focused: Boolean? = null,
    val checked: Boolean? = null,
    val selected: Boolean? = null,
  ) : DriverNodeMatch {

    override fun description(): String = buildString {
      val parts = mutableListOf<String>()
      textRegex?.let { parts.add("\"$it\"") }
      resourceIdRegex?.let { parts.add("id~\"$it\"") }
      accessibilityTextRegex?.let { parts.add("a11y~\"$it\"") }
      classNameRegex?.let { parts.add("class~\"$it\"") }
      hintTextRegex?.let { parts.add("hint~\"$it\"") }
      clickable?.let { parts.add(if (it) "clickable" else "not clickable") }
      enabled?.let { parts.add(if (it) "enabled" else "disabled") }
      focused?.let { parts.add(if (it) "focused" else "not focused") }
      checked?.let { parts.add(if (it) "checked" else "unchecked") }
      selected?.let { parts.add(if (it) "selected" else "not selected") }
      append(parts.joinToString(", "))
    }
  }

  // ---------------------------------------------------------------------------
  // Web (Playwright) matcher
  // ---------------------------------------------------------------------------

  /**
   * Matches against [DriverNodeDetail.Web] nodes.
   */
  @Serializable
  @SerialName("web")
  data class Web(
    val ariaRole: String? = null,
    val ariaNameRegex: String? = null,
    val ariaDescriptorRegex: String? = null,
    val headingLevel: Int? = null,
    val cssSelector: String? = null,
    val dataTestId: String? = null,
    val nthIndex: Int? = null,
  ) : DriverNodeMatch {

    override fun description(): String = buildString {
      val parts = mutableListOf<String>()
      ariaRole?.let { parts.add("role=$it") }
      ariaNameRegex?.let { parts.add("\"$it\"") }
      ariaDescriptorRegex?.let { parts.add("aria~\"$it\"") }
      headingLevel?.let { parts.add("h$it") }
      cssSelector?.let { parts.add("css=$it") }
      dataTestId?.let { parts.add("testid=\"$it\"") }
      nthIndex?.let { parts.add("nth=$it") }
      append(parts.joinToString(", "))
    }
  }

  // ---------------------------------------------------------------------------
  // iOS Maestro matcher
  // ---------------------------------------------------------------------------

  /**
   * Matches against [DriverNodeDetail.IosMaestro] nodes.
   * Only includes properties that iOS natively provides. Excludes clickable, enabled,
   * and checked which Maestro infers/defaults rather than reading from UIKit.
   */
  @Serializable
  @SerialName("iosMaestro")
  data class IosMaestro(
    val textRegex: String? = null,
    val resourceIdRegex: String? = null,
    val accessibilityTextRegex: String? = null,
    val classNameRegex: String? = null,
    val hintTextRegex: String? = null,
    val focused: Boolean? = null,
    val selected: Boolean? = null,
  ) : DriverNodeMatch {

    override fun description(): String = buildString {
      val parts = mutableListOf<String>()
      textRegex?.let { parts.add("\"$it\"") }
      resourceIdRegex?.let { parts.add("id~\"$it\"") }
      accessibilityTextRegex?.let { parts.add("a11y~\"$it\"") }
      classNameRegex?.let { parts.add("class~\"$it\"") }
      hintTextRegex?.let { parts.add("hint~\"$it\"") }
      focused?.let { parts.add(if (it) "focused" else "not focused") }
      selected?.let { parts.add(if (it) "selected" else "not selected") }
      append(parts.joinToString(", "))
    }
  }

  // ---------------------------------------------------------------------------
  // iOS AXe matcher (Apple Accessibility APIs via the AXe CLI)
  // ---------------------------------------------------------------------------

  /**
   * Matches against [DriverNodeDetail.IosAxe] nodes using Apple-native AX vocabulary
   * — `role` (AXButton/AXStaticText/…), `subrole`, `customActions`, etc. — rather than
   * the Maestro-inferred shape in [IosMaestro].
   *
   * String (`*Regex`) fields are regex-OR-exact-literal (see [DriverNodeMatch]): matched as a
   * regex, else by exact full-string equality — so selectors like `$0.00` still work without
   * escaping (a leading `$` never regex-matches, so it resolves via the literal fallback).
   * `uniqueId` is exact-match because app-assigned accessibility identifiers are identity,
   * not text.
   *
   * Only properties in [DriverNodeDetail.IosAxe.MATCHABLE_PROPERTIES] are exposed here.
   */
  @Serializable
  @SerialName("iosAxe")
  data class IosAxe(
    /** **Matchable.** Apple AX role (e.g. `AXButton`, `AXStaticText`, `AXApplication`). */
    val roleRegex: String? = null,
    /** **Matchable.** Apple AX subrole (e.g. `AXSecureTextField`). Often null. */
    val subroleRegex: String? = null,
    /** **Matchable.** AXLabel — primary accessibility label. */
    val labelRegex: String? = null,
    /** **Matchable.** AXValue — current value/state string. */
    val valueRegex: String? = null,
    /** **Matchable.** Exact match on `accessibilityIdentifier` set by the app. */
    val uniqueId: String? = null,
    /** **Matchable.** Short element type (e.g. `Button`, `StaticText`). */
    val typeRegex: String? = null,
    /** **Matchable.** AXTitle — section/window title. */
    val titleRegex: String? = null,
    /** **Matchable.** The node's `custom_actions` list must contain this string. */
    val customAction: String? = null,
    /** **Matchable.** Whether the element is enabled (from `AXEnabled`). */
    val enabled: Boolean? = null,
  ) : DriverNodeMatch {

    override fun description(): String = buildString {
      val parts = mutableListOf<String>()
      roleRegex?.let { parts.add("role~\"$it\"") }
      subroleRegex?.let { parts.add("subrole~\"$it\"") }
      labelRegex?.let { parts.add("\"$it\"") }
      valueRegex?.let { parts.add("value~\"$it\"") }
      uniqueId?.let { parts.add("uid=\"$it\"") }
      typeRegex?.let { parts.add("type~\"$it\"") }
      titleRegex?.let { parts.add("title~\"$it\"") }
      customAction?.let { parts.add("action=\"$it\"") }
      enabled?.let { parts.add(if (it) "enabled" else "disabled") }
      append(parts.joinToString(", "))
    }
  }

  // ---------------------------------------------------------------------------
  // Compose matcher
  // ---------------------------------------------------------------------------

  /**
   * Matches against [DriverNodeDetail.Compose] nodes.
   */
  @Serializable
  @SerialName("compose")
  data class Compose(
    val testTag: String? = null,
    val role: String? = null,
    val textRegex: String? = null,
    val editableTextRegex: String? = null,
    val contentDescriptionRegex: String? = null,
    val toggleableState: String? = null,
    val isEnabled: Boolean? = null,
    val isFocused: Boolean? = null,
    val isSelected: Boolean? = null,
    val isPassword: Boolean? = null,

    /** **Matchable.** Row index within a `LazyColumn`/grid — the stable list disambiguator. */
    val collectionItemRowIndex: Int? = null,
    /** **Matchable.** Column index within a collection. */
    val collectionItemColumnIndex: Int? = null,
    val stateDescriptionRegex: String? = null,
    val isHeading: Boolean? = null,
    val paneTitleRegex: String? = null,
    /** **Matchable.** Anchor "inside the dialog" without guessing at layout. */
    val isDialog: Boolean? = null,
    val isPopup: Boolean? = null,
    val errorTextRegex: String? = null,
    /** **Matchable.** Whether the node accepts typed text (`SemanticsActions.SetText`). */
    val hasSetTextAction: Boolean? = null,
  ) : DriverNodeMatch {

    override fun description(): String = buildString {
      val parts = mutableListOf<String>()
      testTag?.let { parts.add("tag=\"$it\"") }
      role?.let { parts.add("role=$it") }
      textRegex?.let { parts.add("\"$it\"") }
      editableTextRegex?.let { parts.add("editable~\"$it\"") }
      contentDescriptionRegex?.let { parts.add("desc~\"$it\"") }
      toggleableState?.let { parts.add("toggle=$it") }
      isEnabled?.let { parts.add(if (it) "enabled" else "disabled") }
      isFocused?.let { parts.add(if (it) "focused" else "not focused") }
      isSelected?.let { parts.add(if (it) "selected" else "not selected") }
      isPassword?.let { parts.add(if (it) "password" else "not password") }
      collectionItemRowIndex?.let { parts.add("row=$it") }
      collectionItemColumnIndex?.let { parts.add("col=$it") }
      stateDescriptionRegex?.let { parts.add("state~\"$it\"") }
      isHeading?.let { parts.add(if (it) "heading" else "not heading") }
      paneTitleRegex?.let { parts.add("pane~\"$it\"") }
      isDialog?.let { parts.add(if (it) "dialog" else "not dialog") }
      isPopup?.let { parts.add(if (it) "popup" else "not popup") }
      errorTextRegex?.let { parts.add("error~\"$it\"") }
      hasSetTextAction?.let { parts.add(if (it) "editable" else "not editable") }
      append(parts.joinToString(", "))
    }
  }
}
