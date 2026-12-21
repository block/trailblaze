package xyz.block.trailblaze.api

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Strongly-typed driver-specific node properties for [TrailblazeNode].
 *
 * Each variant captures the full native richness of its platform/driver without
 * any lossy normalization. Pattern matching on the sealed interface gives type-safe
 * access to all driver-specific properties.
 *
 * ## Property matchability
 *
 * Each property is annotated as either **matchable** or **display-only**:
 *
 * - **Matchable**: Stable across runs, suitable for use in recorded selectors.
 *   These properties identify elements reliably even when the UI layout changes.
 *   The selector generator may use these to disambiguate elements.
 *
 * - **Display-only**: Transient or context-dependent. Useful for the LLM to
 *   recognize and describe elements, but NOT suitable for recorded selectors
 *   because the value may change between recording and playback.
 *
 * Each [DriverNodeDetail] variant exposes [matchablePropertyNames] listing the
 * properties that selector generators should consider.
 */
@Serializable
sealed interface DriverNodeDetail {

  /**
   * Returns the set of property names that are safe to match on in selectors.
   *
   * Selector generators should only use these properties when computing selectors
   * for recording. Display-only properties may be included in LLM context but
   * must not appear in recorded selectors.
   */
  val matchablePropertyNames: Set<String>

  /**
   * Returns true if this node has at least one non-blank text or identity property
   * that selector generators can use to produce a meaningful match.
   *
   * A node without identifiable properties (e.g. an empty decorative container) can only
   * be matched by index, which is fragile. During hit-testing, nodes with identifiable
   * properties should be preferred over propertyless ones of similar or smaller area.
   *
   * Rule: a property qualifies for inclusion here only if the corresponding selector
   * generator can resolve a node using that property **alone**. Properties that the
   * generator only uses paired with another (e.g. `roleDescription` + `className` on
   * Android) belong in [matchablePropertyNames] but NOT here, because a node carrying
   * only the unpaired half can't actually be matched by a selector.
   */
  val hasIdentifiableProperties: Boolean

  /**
   * Returns true if this node represents an interactive element — one the user can
   * tap, type into, scroll, or otherwise act on.
   *
   * Current consumers:
   * - `InspectTrailblazeNodeComposable` — fills interactive nodes on the inspector overlay.
   * - `BridgeUiActionExecutor` — filter for which nodes are candidates for MCP UI actions.
   * - [TrailblazeNode.hitTest] — decides whether a node takes a touch itself, and which of
   *   its ancestors claims the touch otherwise.
   *
   * Keep it distinct from [hasIdentifiableProperties] — "is the user likely to act on
   * this?" versus "can we generate a stable selector for it?". A node can be
   * `hasIdentifiableProperties=true, isInteractive=false` (a labeled heading) or
   * `hasIdentifiableProperties=false, isInteractive=true` (an anonymous clickable row).
   * `hitTest` uses both, for different steps.
   *
   * Per-variant definitions reflect each driver's native actionability signals (e.g.
   * `isClickable` on Android, `hasClickAction` on Compose, custom actions + AX role
   * whitelist on iOS AXe).
   */
  val isInteractive: Boolean

  /**
   * Every non-blank human-readable label this node carries, most-specific first.
   *
   * Dialect-neutral counterpart to the per-variant `resolveText()`: where that picks ONE value to
   * show, this returns all of them, because a caller comparing a recorded selector's text against
   * a node in a DIFFERENT dialect cannot know which field the other dialect put the same words in
   * — an Android label lands in `text`, the AXe capture of that label lands in `label`, an iOS
   * hint lands in `hintText`.
   *
   * Used by the driver-migration selector rewrite to keep a recorded selector's text intent
   * pointing at the same element after the dialect changes.
   */
  fun textCandidates(): List<String>

  /**
   * Every non-blank stable identifier this node carries — resource ids, test tags, AX unique ids —
   * most-stable first. Same contract and same reason as [textCandidates].
   */
  fun identifierCandidates(): List<String>


  // ---------------------------------------------------------------------------
  // Android via AccessibilityNodeInfo (Maestro-free path)
  // ---------------------------------------------------------------------------

  /**
   * Rich detail from Android's AccessibilityNodeInfo, captured by the accessibility driver.
   *
   * This is the richest Android representation, with ~30 properties beyond what Maestro's
   * TreeNode captures. Properties like [className], [inputType], [collectionItemInfo],
   * and [labeledByText] provide powerful disambiguation dimensions for selector generation.
   *
   * ## Matchable properties (stable, use in selectors)
   * [className], [resourceId], [uniqueId], [composeTestTag], [text], [contentDescription],
   * [hintText], [labeledByText], [stateDescription], [paneTitle], [roleDescription],
   * [isEnabled], [isClickable], [isCheckable], [isChecked], [isSelected], [isFocused],
   * [isEditable], [isScrollable], [isPassword], [isHeading], [isMultiLine], [inputType],
   * [collectionItemInfo]
   *
   * ## Non-matchable properties (not for selectors)
   * Mostly transient display/LLM context, though some drive driver-side behavior —
   * [isVisibleToUser] and [isTextLink] gate the Android driver's tap routing.
   * [packageName], [tooltipText], [error], [isShowingHintText], [isContentInvalid],
   * [isVisibleToUser], [isLongClickable], [isFocusable], [isTextLink], [drawingOrder],
   * [maxTextLength], [actions], [collectionInfo], [rangeInfo], and every `*StringKey` field.
   * The recorder never emits [isVisibleToUser], but a hand-authored selector can opt in to require it.
   *
   * ## Localization keys
   * [textStringKey], [contentDescriptionStringKey] and [hintTextStringKey] hold the localization key
   * or keys behind the field each one is named after. The format is `string|key` or `plurals|key`.
   * Several keys are pipe-joined in the order they were found, with `\|` and `\\` escaped. Null when
   * the app emitted no markers. The other text fields carry markers stripped but keep no key.
   * Display-only until selectors support them.
   */
  @Serializable
  @SerialName("androidAccessibility")
  data class AndroidAccessibility(
    // --- Matchable: Identity ---

    /**
     * Fully qualified class name (e.g., "android.widget.EditText", "android.widget.Button").
     *
     * **Matchable.** Highly stable across runs. One of the most powerful disambiguation
     * properties — "the EditText" vs "the TextView" immediately narrows the search space.
     */
    val className: String? = null,

    /**
     * View's resource ID (e.g., "com.example:id/btn_continue").
     *
     * **Matchable.** Developer-assigned, stable across runs for the same app version.
     */
    val resourceId: String? = null,

    /**
     * Developer-assigned unique ID (API 33+). More stable than [resourceId] across builds.
     *
     * **Matchable.** When present, this is the most reliable identifier.
     */
    val uniqueId: String? = null,

    // --- Matchable: Text content ---

    /**
     * Primary text content of the node.
     *
     * **Matchable.** The most common matching property for text-bearing elements.
     */
    val text: String? = null,

    /** **Display-only.** Localization key(s) behind [text]. See the class KDoc. */
    val textStringKey: String? = null,

    /**
     * Content description (accessibility label).
     *
     * **Matchable.** Often the only text for icon buttons and images.
     */
    val contentDescription: String? = null,

    /** **Display-only.** Localization key(s) behind [contentDescription]. See the class KDoc. */
    val contentDescriptionStringKey: String? = null,

    /**
     * Hint text for input fields (e.g., "Enter your email").
     *
     * **Matchable.** Stable placeholder text set by developers.
     */
    val hintText: String? = null,

    /** **Display-only.** Localization key(s) behind [hintText]. See the class KDoc. */
    val hintTextStringKey: String? = null,

    /**
     * Text of the label node that describes this input (resolved from `getLabeledBy()`).
     * E.g., for a password field, this might be "Password".
     *
     * **Matchable.** Captures the semantic label relationship that users see.
     * Excellent for form field disambiguation: `{labeledByText: "Email", className: ".*EditText"}`.
     */
    val labeledByText: String? = null,

    /**
     * Rich state description (API 30+). Provides custom state beyond checked/selected.
     * E.g., "On", "50%", "Expanded", "3 of 10".
     *
     * **Matchable.** When present, provides highly semantic state information.
     * Use with caution — the value is matchable but may represent mutable state.
     */
    val stateDescription: String? = null,

    /**
     * Title for pane-like containers (dialogs, bottom sheets).
     *
     * **Matchable.** Stable title set by developers for structural containers.
     */
    val paneTitle: String? = null,

    /**
     * Semantic role override (e.g., "Toggle", "Tab", "Heading"). Sourced from the
     * `EXTRA_ROLE_DESCRIPTION` extras key on the underlying AccessibilityNodeInfo,
     * populated by AndroidX `ViewCompat.setAccessibilityDelegate` overrides on the
     * View path and by Compose `Modifier.semantics { role = ... }` on the Compose
     * path.
     *
     * **Matchable.** App-defined and stable across runs. Often the only way to
     * disambiguate a custom control from a generic container.
     */
    val roleDescription: String? = null,

    /**
     * Compose `Modifier.testTag(...)` value, when the app has not opted into
     * `Modifier.semantics { testTagsAsResourceId = true }` (which would surface it
     * as [resourceId] instead). Read from the AccessibilityNodeInfo extras under
     * `androidx.compose.ui.semantics.testTag`.
     *
     * **Matchable.** Developer-assigned identifier — closest equivalent to a test
     * ID that Compose offers natively. Null on classic-View screens and on Compose
     * screens whose authors opted into the resource-id route.
     */
    val composeTestTag: String? = null,

    // --- Matchable: State ---

    /** **Matchable.** Whether the node is enabled for interaction. */
    val isEnabled: Boolean = true,

    /** **Matchable.** Whether the node responds to click events. */
    val isClickable: Boolean = false,

    /** **Matchable.** Whether the node can be toggled (checkbox, switch, radio). */
    val isCheckable: Boolean = false,

    /** **Matchable.** Current checked state (for checkable elements). */
    val isChecked: Boolean = false,

    /** **Matchable.** Whether the node is in a selected state (e.g., selected tab). */
    val isSelected: Boolean = false,

    /** **Matchable.** Whether the node currently has input focus. */
    val isFocused: Boolean = false,

    /** **Matchable.** Whether the node accepts text input. */
    val isEditable: Boolean = false,

    /** **Matchable.** Whether the node can be scrolled. */
    val isScrollable: Boolean = false,

    /** **Matchable.** Whether the node is a password input (content obscured). */
    val isPassword: Boolean = false,

    /** **Matchable.** Whether this node is a structural heading (API 28+). */
    val isHeading: Boolean = false,

    /** **Matchable.** Whether the text field supports multiple lines. */
    val isMultiLine: Boolean = false,

    // --- Matchable: Input ---

    /**
     * Input type for editable fields, matching Android's `InputType` constants.
     * E.g., `InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS`, `InputType.TYPE_CLASS_NUMBER`.
     *
     * **Matchable.** Distinguishes email inputs from phone inputs from plain text.
     */
    val inputType: Int = 0,

    // --- Matchable: Collection semantics ---

    /**
     * Position of this item within a list/grid (row, column, span).
     *
     * **Matchable.** Provides semantically correct list position — far more robust
     * than the brittle `index` field. "The 3rd item in the list" survives layout changes
     * that would break positional index.
     */
    val collectionItemInfo: CollectionItemInfo? = null,

    // --- Display-only: Identity ---

    /**
     * The app package that owns this view.
     *
     * **Display-only.** May vary across build flavors (debug vs release).
     */
    val packageName: String? = null,

    // --- Display-only: Text ---

    /**
     * Tooltip text shown on long-hover (API 28+).
     *
     * **Display-only.** Tooltip visibility is transient — may not be visible during playback.
     */
    val tooltipText: String? = null,

    /**
     * Error text for invalid input (e.g., "Invalid email address").
     *
     * **Display-only.** Validation state is transient — depends on user input at that moment.
     */
    val error: String? = null,

    /**
     * Whether the node is currently showing hint text rather than actual input (API 26+).
     *
     * **Display-only.** Changes as soon as the user types — not stable for matching.
     */
    val isShowingHintText: Boolean = false,

    // --- Display-only: State ---

    /**
     * Whether the content is currently invalid (form validation state).
     *
     * **Display-only.** Validation state changes with user input.
     */
    val isContentInvalid: Boolean = false,

    /**
     * Whether this node is actually visible on screen (not off-screen/hidden/covered).
     *
     * **Display-only.** Depends on scroll position and overlapping views — changes constantly.
     */
    val isVisibleToUser: Boolean = true,

    /**
     * Whether the node responds to long-press events.
     *
     * **Display-only.** Rarely useful for disambiguation.
     */
    val isLongClickable: Boolean = false,

    /**
     * Whether the node can receive focus.
     *
     * **Display-only.** Too common to be useful for disambiguation.
     */
    val isFocusable: Boolean = false,

    /**
     * Whether the text content is selectable (API 33+).
     *
     * **Display-only.** Helps distinguish copyable text displays from non-selectable labels.
     */
    val isTextSelectable: Boolean = false,

    /**
     * Whether the node is important for accessibility.
     *
     * **Display-only.** Useful for filtering decorative/structural nodes that don't carry
     * semantic content, reducing noise during element resolution.
     */
    val isImportantForAccessibility: Boolean = true,

    // --- Display-only: Layout ---

    /**
     * Visual z-order among siblings. Higher values are drawn on top.
     *
     * **Display-only.** Implementation detail of the layout system.
     */
    val drawingOrder: Int = 0,

    /**
     * Maximum text length for input fields. 0 means no limit.
     *
     * **Display-only.** Rarely distinguishes elements.
     */
    val maxTextLength: Int = 0,

    // --- Display-only: Interaction ---

    /**
     * True for synthetic children the Android accessibility capture emits for ClickableSpan
     * ranges inside a text node (in-text links, e.g. Compose `LinkAnnotation`). The platform
     * exposes such links as spans *inside* the parent's text rather than as nodes of their
     * own, so Trailblaze synthesizes one addressable child per span. Drives the span-click
     * tap route on the Android accessibility driver.
     *
     * **Display-only.** Match links by [text] (plus [isClickable]) like any other element.
     */
    val isTextLink: Boolean = false,

    /**
     * Available accessibility actions (e.g., "ACTION_CLICK", "ACTION_SET_TEXT").
     *
     * **Display-only.** The action list can vary by transient state (focused vs unfocused).
     */
    val actions: List<String> = emptyList(),

    // --- Display-only: Collection container ---

    /**
     * For list/grid containers: row count, column count, and selection mode.
     *
     * **Display-only.** Container metadata varies as items are added/removed.
     */
    val collectionInfo: CollectionInfo? = null,

    /**
     * For seekbar/progress/rating: current value, min, max.
     *
     * **Display-only.** Current value is mutable state — min/max could be matchable
     * but rarely useful for disambiguation.
     */
    val rangeInfo: RangeInfo? = null,
  ) : DriverNodeDetail {

    override val matchablePropertyNames: Set<String>
      get() = MATCHABLE_PROPERTIES

    override val hasIdentifiableProperties: Boolean
      get() =
        !text.isNullOrBlank() ||
          !resourceId.isNullOrBlank() ||
          !uniqueId.isNullOrBlank() ||
          !composeTestTag.isNullOrBlank() ||
          !contentDescription.isNullOrBlank() ||
          !hintText.isNullOrBlank() ||
          !className.isNullOrBlank()

    override val isInteractive: Boolean
      get() = isClickable || isEditable || isCheckable || isFocusable || isScrollable

    override fun textCandidates(): List<String> = nonBlank(text, contentDescription, hintText, labeledByText)

    override fun identifierCandidates(): List<String> = nonBlank(resourceId, uniqueId, composeTestTag)

    /**
     * Resolves text priority: text > hintText > contentDescription (same as Maestro).
     *
     * The raw `?:` is deliberate: it stops on an empty string, so this does NOT reach a later
     * slot when an earlier one is present-but-empty. Making it blank-skipping would widen
     * SELECTOR MATCHING for every recorded trail — a node that matches nothing today could start
     * matching and turn a single match into an ambiguous one.
     */
    fun resolveText(): String? = text ?: hintText ?: contentDescription

    @Serializable
    data class CollectionInfo(
      val rowCount: Int,
      val columnCount: Int,
      val isHierarchical: Boolean,
    )

    @Serializable
    data class CollectionItemInfo(
      val rowIndex: Int,
      val rowSpan: Int,
      val columnIndex: Int,
      val columnSpan: Int,
      val isHeading: Boolean,
    )

    @Serializable
    data class RangeInfo(
      val type: Int,
      val min: Float,
      val max: Float,
      val current: Float,
    )

    companion object {
      /** Properties safe to use in recorded selectors. */
      val MATCHABLE_PROPERTIES: Set<String> = setOf(
        "className", "resourceId", "uniqueId", "composeTestTag",
        "text", "contentDescription", "hintText", "labeledByText",
        "stateDescription", "paneTitle", "roleDescription",
        "isEnabled", "isClickable", "isCheckable", "isChecked",
        "isSelected", "isFocused", "isEditable", "isScrollable",
        "isPassword", "isHeading", "isMultiLine",
        "inputType", "collectionItemInfo",
      )
    }
  }

  // ---------------------------------------------------------------------------
  // Android via live android.view.View objects (in-process test driver)
  // ---------------------------------------------------------------------------

  /**
   * Classic Android View properties read straight off the live `android.view.View` objects.
   *
   * Only an in-process driver can produce this: it holds the real view instances rather than a
   * projection of them. [AndroidAccessibility] is built from each view's
   * `onInitializeAccessibilityNodeInfo()`, which is lossy by construction —
   * `importantForAccessibility=no` nodes disappear, container groups collapse into one node, and
   * child text is merged into the parent's label. This shape is the source that projection is made
   * from, so it is a superset: the same a11y vocabulary plus View-only fields ([tag], the real
   * [className], [errorText], [alpha]).
   *
   * Not Espresso-specific despite Espresso being today's only executor — the data is
   * `android.view.View`, so a Robolectric collector or an in-app recorder emits the same shape.
   *
   * Matched with strict (case-sensitive) regex semantics, unlike the Maestro-shaped variants.
   *
   * ## Matchable properties (stable, use in selectors)
   * [className], [resourceId], [tag], [text], [contentDescription], [hintText],
   * [stateDescription], [errorText], [isEnabled], [isClickable], [isChecked], [isSelected],
   * [isFocused], [isEditable], [isPassword], [inputType], [collectionItemRowIndex],
   * [collectionItemColumnIndex]
   *
   * ## Display-only properties (not for selectors)
   * [isFocusable], [isScrollable], [alpha], [isShown]
   */
  @Serializable
  @SerialName("androidView")
  data class AndroidView(
    // --- Matchable: Identity ---

    /**
     * The view's real runtime class (e.g. `com.example.ui.PriceKeypadView`).
     *
     * **Matchable.** Unlike [AndroidAccessibility.className], this is not sanitized to a
     * framework superclass — a custom view reports itself, which is what makes custom views
     * findable without any opt-in from the app.
     */
    val className: String? = null,

    /**
     * Resource name of `view.id`, formatted `"pkg:id/entry"`.
     *
     * **Matchable.** Null when the id came from `View.generateViewId()` (there is no resource
     * entry to name), which is normal for programmatically built screens.
     */
    val resourceId: String? = null,

    /**
     * `view.tag` rendered as a string.
     *
     * **Matchable.** View-only — the a11y projection drops it entirely. Developers use it as an
     * ad-hoc test identifier, so treat it as second only to [resourceId] for stability.
     */
    val tag: String? = null,

    // --- Matchable: Text content ---

    /** **Matchable.** `TextView.text`. Null on non-text views. */
    val text: String? = null,

    /** **Matchable.** `view.contentDescription` — often the only label on an icon button. */
    val contentDescription: String? = null,

    /** **Matchable.** `TextView.hint`. Frequently the only handle on an empty input field. */
    val hintText: String? = null,

    /**
     * State the view describes about itself for accessibility (e.g. "On", "50%", "Expanded"),
     * read from the view's own `createAccessibilityNodeInfo()`.
     *
     * **Matchable.** This is the one field sourced through the a11y contract rather than a View
     * getter, because it is the only place a custom view publishes its own state without an
     * app-side opt-in.
     */
    val stateDescription: String? = null,

    /**
     * **Matchable.** `TextView.error` — the inline validation message. Unlike
     * [AndroidAccessibility.error] this is matchable here: asserting "the field shows this
     * validation error" is a normal gate assertion, and in-process the value is read
     * synchronously with the rest of the tree rather than from a stale a11y event.
     */
    val errorText: String? = null,

    // --- Matchable: State ---

    /** **Matchable.** `view.isEnabled`. */
    val isEnabled: Boolean = true,

    /** **Matchable.** `view.isClickable`. */
    val isClickable: Boolean = false,

    /**
     * **Matchable.** `Checkable.isChecked`. Null means the view is not [android.widget.Checkable]
     * at all — which is how checkability is expressed here, rather than a separate
     * `isCheckable` flag.
     */
    val isChecked: Boolean? = null,

    /** **Matchable.** `view.isSelected`. */
    val isSelected: Boolean = false,

    /** **Matchable.** `view.isFocused` — currently holds input focus. */
    val isFocused: Boolean = false,

    /**
     * **Matchable.** The view accepts text input (an `EditText`, or a `TextView` with a
     * non-null input type). The `androidTest_type` tool needs this to fail loudly on a
     * non-editable target instead of silently doing nothing.
     */
    val isEditable: Boolean = false,

    /** **Matchable.** Text is obscured by a `PasswordTransformationMethod`. */
    val isPassword: Boolean = false,

    /**
     * `TextView.inputType`, matching Android's `InputType` constants. 0 for non-input views.
     *
     * **Matchable.** Separates an email field from a phone field from plain text.
     */
    val inputType: Int = 0,

    // --- Display-only ---

    /** **Display-only.** Too common to disambiguate anything. */
    val isFocusable: Boolean = false,

    /** **Display-only.** Whether the view can scroll in either axis right now. */
    val isScrollable: Boolean = false,

    /** **Display-only.** `view.alpha`. Transient — animates. */
    val alpha: Float = 1f,

    /** **Display-only.** `view.isShown` — visible and every ancestor visible. */
    val isShown: Boolean = true,

    /**
     * **Matchable.** What `View.getAccessibilityClassName()` reports — the framework class the
     * accessibility tree would publish for this view (`android.view.View` for a plain custom view,
     * `android.widget.TextView` for a TextView subclass, and so on), as opposed to [className],
     * which is the real runtime class.
     *
     * A canonical [AndroidAccessibility] selector names THIS one, because that is the only class
     * name the tree it was recorded against ever showed. A real trail taps a Settings row selected
     * as `classNameRegex: android.view.View` plus `index: 6` — no text, no id, no description —
     * and against runtime class names that matches nothing at all.
     */
    val accessibilityClassName: String? = null,

    // --- Matchable: Collection position ---

    /**
     * **Matchable.** The row this view occupies in the collection holding it, read from the same
     * `AccessibilityNodeInfo.CollectionItemInfo` the a11y tree publishes. Null when the view is
     * not an item of a collection, which is most views.
     *
     * Here so a canonical [AndroidAccessibility] selector recorded against a grid resolves on this
     * backend as well. Grid position is often the ONLY thing that distinguishes a tile — an empty
     * placeholder has no text, no id of its own and no content description — so without it a real
     * trail's "the favorites grid is two columns wide" is a question this tree cannot answer, and
     * the bridge fails the constraint rather than guess.
     */
    val collectionItemRowIndex: Int? = null,

    /** **Matchable.** The column half of [collectionItemRowIndex]. */
    val collectionItemColumnIndex: Int? = null,
  ) : DriverNodeDetail {

    override val matchablePropertyNames: Set<String>
      get() = MATCHABLE_PROPERTIES

    override val hasIdentifiableProperties: Boolean
      get() =
        !text.isNullOrBlank() ||
          !resourceId.isNullOrBlank() ||
          !tag.isNullOrBlank() ||
          !contentDescription.isNullOrBlank() ||
          !hintText.isNullOrBlank() ||
          !className.isNullOrBlank()

    override val isInteractive: Boolean
      get() = isClickable || isEditable || isChecked != null || isFocusable || isScrollable

    override fun textCandidates(): List<String> = nonBlank(text, contentDescription, hintText)

    override fun identifierCandidates(): List<String> = nonBlank(resourceId, tag)

    /**
     * Resolves text priority: text > hintText > contentDescription (same as the a11y shape).
     *
     * The raw `?:` is deliberate: it stops on an empty string, so this does NOT reach a later
     * slot when an earlier one is present-but-empty. Making it blank-skipping would widen
     * SELECTOR MATCHING for every recorded trail — a node that matches nothing today could start
     * matching and turn a single match into an ambiguous one.
     */
    fun resolveText(): String? = text ?: hintText ?: contentDescription

    companion object {
      /** Properties safe to use in recorded selectors. */
      val MATCHABLE_PROPERTIES: Set<String> = setOf(
        "className", "resourceId", "tag",
        "text", "contentDescription", "hintText", "stateDescription", "errorText",
        "isEnabled", "isClickable", "isChecked", "isSelected", "isFocused",
        "isEditable", "isPassword", "inputType",
        "accessibilityClassName", "collectionItemRowIndex", "collectionItemColumnIndex",
      )
    }
  }

  // ---------------------------------------------------------------------------
  // Android via Maestro's TreeNode (existing Maestro-based path)
  // ---------------------------------------------------------------------------

  /**
   * Android view properties as captured by Maestro's TreeNode.
   *
   * Preserves exactly what Maestro captures — no more, no less. This variant
   * exists so the existing TapSelectorV2 pipeline can operate on [TrailblazeNode]
   * without any change to selector generation logic.
   *
   * Most properties are **matchable** since they correspond to what Maestro's Orchestra
   * can filter on today. A few (focusable, scrollable, password) are **display-only**
   * because they are too common or rarely useful for disambiguation.
   */
  @Serializable
  @SerialName("androidMaestro")
  data class AndroidMaestro(
    /** **Matchable.** Primary text content. */
    val text: String? = null,
    /** **Matchable.** View resource ID (e.g., "com.example:id/btn"). */
    val resourceId: String? = null,
    /** **Matchable.** Accessibility content description. */
    val accessibilityText: String? = null,
    /** **Matchable.** View class name (e.g., "android.widget.TextView"). */
    val className: String? = null,
    /** **Matchable.** Input hint text. */
    val hintText: String? = null,
    /** **Matchable.** */
    val clickable: Boolean = false,
    /** **Matchable.** */
    val enabled: Boolean = true,
    /** **Matchable.** */
    val focused: Boolean = false,
    /** **Matchable.** */
    val checked: Boolean = false,
    /** **Matchable.** */
    val selected: Boolean = false,
    /** **Display-only.** Too common to disambiguate. */
    val focusable: Boolean = false,
    /** **Display-only.** Rarely useful for disambiguation. */
    val scrollable: Boolean = false,
    /** **Display-only.** Rarely useful for disambiguation. */
    val password: Boolean = false,
  ) : DriverNodeDetail {

    override val matchablePropertyNames: Set<String>
      get() = MATCHABLE_PROPERTIES

    override val hasIdentifiableProperties: Boolean
      get() =
        !text.isNullOrBlank() ||
          !resourceId.isNullOrBlank() ||
          !accessibilityText.isNullOrBlank() ||
          !hintText.isNullOrBlank()

    override val isInteractive: Boolean
      get() = clickable || focusable || scrollable

    override fun textCandidates(): List<String> = nonBlank(text, accessibilityText, hintText)

    override fun identifierCandidates(): List<String> = nonBlank(resourceId)

    /**
     * Resolves text priority: text > hintText > accessibilityText (Maestro convention).
     *
     * The raw `?:` is deliberate: it stops on an empty string, so this does NOT reach a later
     * slot when an earlier one is present-but-empty. Making it blank-skipping would widen
     * SELECTOR MATCHING for every recorded trail — a node that matches nothing today could start
     * matching and turn a single match into an ambiguous one.
     */
    fun resolveText(): String? = text ?: hintText ?: accessibilityText

    companion object {
      val MATCHABLE_PROPERTIES: Set<String> = setOf(
        "text", "resourceId", "accessibilityText", "className", "hintText",
        "clickable", "enabled", "focused", "checked", "selected",
      )
    }
  }

  // ---------------------------------------------------------------------------
  // Web via Playwright ARIA snapshot
  // ---------------------------------------------------------------------------

  /**
   * Web element properties captured via Playwright's ARIA snapshot.
   *
   * Elements are identified by ARIA descriptor + nth occurrence index, not by
   * integer node IDs. The [ariaDescriptor] is the primary matching key, with
   * [nthIndex] disambiguating duplicates (e.g., two `link "Home"` elements).
   */
  @Serializable
  @SerialName("web")
  data class Web(
    /** **Matchable.** ARIA role (e.g., "button", "textbox", "heading"). */
    val ariaRole: String? = null,
    /** **Matchable.** ARIA accessible name (e.g., "Submit", "Email"). */
    val ariaName: String? = null,
    /**
     * **Matchable.** Full ARIA descriptor for locator resolution (e.g., `button "Submit"`).
     * This is the primary element identification mechanism for Playwright.
     */
    val ariaDescriptor: String? = null,
    /** **Matchable.** Heading level (1-6) for heading elements. */
    val headingLevel: Int? = null,
    /** **Matchable.** CSS selector (e.g., "#my-id", "[data-testid='card']"). */
    val cssSelector: String? = null,
    /** **Matchable.** The data-testid attribute value. */
    val dataTestId: String? = null,
    /**
     * **Matchable.** 0-based occurrence index among elements with the same [ariaDescriptor].
     * Used with Playwright's `.nth(index)` to pick the correct duplicate.
     */
    val nthIndex: Int = 0,
    /** **Display-only.** Whether this element is interactive (button, link, input, etc.). */
    override val isInteractive: Boolean = false,
    /** **Display-only.** Whether this element is a landmark section (nav, main, etc.). */
    val isLandmark: Boolean = false,
    /** **Display-only.** A text field's placeholder, from the snapshot's `/placeholder:` line. */
    val placeholder: String? = null,
    /**
     * **Display-only.** A link's target, from the snapshot's `/url:` line; on a replay capture's
     * document root, the page's own URL.
     */
    val url: String? = null,
    /** **Display-only.** On a replay capture's document root, the page's `<title>`. */
    val title: String? = null,
  ) : DriverNodeDetail {

    override val matchablePropertyNames: Set<String>
      get() = MATCHABLE_PROPERTIES

    override val hasIdentifiableProperties: Boolean
      get() =
        !ariaRole.isNullOrBlank() ||
          !ariaName.isNullOrBlank() ||
          !ariaDescriptor.isNullOrBlank() ||
          !cssSelector.isNullOrBlank() ||
          !dataTestId.isNullOrBlank()

    override fun textCandidates(): List<String> = nonBlank(ariaName, ariaDescriptor)

    override fun identifierCandidates(): List<String> = nonBlank(dataTestId)

    companion object {
      val MATCHABLE_PROPERTIES: Set<String> = setOf(
        "ariaRole", "ariaName", "ariaDescriptor",
        "headingLevel", "cssSelector", "dataTestId", "nthIndex",
      )
    }
  }

  // ---------------------------------------------------------------------------
  // iOS via Maestro accessibility hierarchy
  // ---------------------------------------------------------------------------

  /**
   * iOS view properties as captured by Maestro's TreeNode on iOS.
   *
   * Same shape as [AndroidMaestro] plus iOS-specific properties ([visible],
   * [ignoreBoundsFiltering]). Used for all iOS paths: both downstream
   * app-specific custom hierarchies (which produce the same fidelity as
   * Maestro's TreeNode) and the Maestro accessibility fallback.
   *
   * ## Localization keys
   * [textStringKey], [accessibilityTextStringKey] and [hintTextStringKey] hold the localization key
   * or keys behind the text field each one is named after. The format is `table|key`. Several keys
   * are pipe-joined in the order they were found, with `\|` and `\\` escaped. Null when the app
   * emitted no markers. Display-only until selectors support them.
   */
  @Serializable
  @SerialName("iosMaestro")
  data class IosMaestro(
    /** **Matchable.** Primary text content. */
    val text: String? = null,
    /** **Display-only.** Localization key(s) behind [text]. See the class KDoc. */
    val textStringKey: String? = null,
    /** **Matchable.** Resource ID (accessibility identifier on iOS). */
    val resourceId: String? = null,
    /** **Matchable.** Accessibility content description. */
    val accessibilityText: String? = null,
    /** **Display-only.** Localization key(s) behind [accessibilityText]. See the class KDoc. */
    val accessibilityTextStringKey: String? = null,
    /** **Matchable.** View class name (e.g., "UIButton"). */
    val className: String? = null,
    /** **Matchable.** Input hint text. */
    val hintText: String? = null,
    /** **Display-only.** Localization key(s) behind [hintText]. See the class KDoc. */
    val hintTextStringKey: String? = null,
    /** **Display-only.** iOS has no direct "clickable" — Maestro infers this. */
    val clickable: Boolean = false,
    /** **Display-only.** Often `null` from Maestro on iOS, defaulted to `true`. */
    val enabled: Boolean = true,
    /** **Matchable.** Accessibility focus state. */
    val focused: Boolean = false,
    /** **Display-only.** iOS has no native "checked" — Maestro infers from traits/value. */
    val checked: Boolean = false,
    /** **Matchable.** Maps from `isSelected` accessibility trait. */
    val selected: Boolean = false,
    /** **Display-only.** Inferred, not a direct UIKit property. */
    val focusable: Boolean = false,
    /** **Display-only.** Rarely useful for disambiguation. */
    val scrollable: Boolean = false,
    /** **Display-only.** Rarely useful for disambiguation. */
    val password: Boolean = false,
    /** **Display-only.** iOS visibility flag for element filtering. */
    val visible: Boolean = true,
    /** **Display-only.** iOS flag to skip bounds-based filtering. */
    val ignoreBoundsFiltering: Boolean = false,
  ) : DriverNodeDetail {

    override val matchablePropertyNames: Set<String>
      get() = MATCHABLE_PROPERTIES

    override val hasIdentifiableProperties: Boolean
      get() =
        !text.isNullOrBlank() ||
          !resourceId.isNullOrBlank() ||
          !accessibilityText.isNullOrBlank() ||
          !hintText.isNullOrBlank()

    override val isInteractive: Boolean
      get() = clickable || focusable || scrollable

    override fun textCandidates(): List<String> = nonBlank(text, accessibilityText, hintText)

    override fun identifierCandidates(): List<String> = nonBlank(resourceId)

    /**
     * Resolves text priority: text > hintText > accessibilityText (Maestro convention).
     *
     * The raw `?:` is deliberate: it stops on an empty string, so this does NOT reach a later
     * slot when an earlier one is present-but-empty. Making it blank-skipping would widen
     * SELECTOR MATCHING for every recorded trail — a node that matches nothing today could start
     * matching and turn a single match into an ambiguous one.
     */
    fun resolveText(): String? = text ?: hintText ?: accessibilityText

    companion object {
      /** Only properties that iOS natively provides. Excludes clickable, enabled, checked
       *  which Maestro infers/defaults rather than reading from UIKit. */
      val MATCHABLE_PROPERTIES: Set<String> = setOf(
        "text", "resourceId", "accessibilityText", "className", "hintText",
        "focused", "selected",
      )
    }
  }

  // ---------------------------------------------------------------------------
  // iOS via AXe CLI (Apple Accessibility APIs, Simulator only)
  // ---------------------------------------------------------------------------

  /**
   * iOS Simulator view properties as captured directly from Apple's Accessibility
   * APIs via the [AXe CLI](https://github.com/cameroncooke/AXe).
   *
   * Unlike [IosMaestro], these fields mirror Apple's native AX vocabulary with no
   * cross-platform smoothing: [role] is a raw AX role (`AXButton`), [subrole] and
   * [customActions] have no Maestro equivalent, and enabled/value come straight from
   * `AXUIElement` rather than being inferred from traits.
   *
   * ## Localization keys
   * [labelStringKey], [valueStringKey] and [helpStringKey] hold the localization key or keys behind
   * the field each one is named after. The format is `table|key`. Several keys are pipe-joined in the
   * order they were found, with `\|` and `\\` escaped. Null when the app emitted no markers. [title]
   * is rarely set and [roleDescription] is Apple's own wording, so neither keeps a key. Display-only
   * until selectors support them.
   */
  @Serializable
  @SerialName("iosAxe")
  data class IosAxe(
    /** **Matchable.** Apple AX role (e.g. "AXButton", "AXStaticText", "AXApplication"). */
    val role: String? = null,
    /** **Matchable.** Apple AX subrole (e.g. "AXSecureTextField"). Often null. */
    val subrole: String? = null,
    /** **Display-only.** Human-readable role description ("button", "application"). */
    val roleDescription: String? = null,
    /** **Matchable.** AXLabel — accessibility label. */
    val label: String? = null,
    /** **Display-only.** Localization key(s) behind [label]. See the class KDoc. */
    val labelStringKey: String? = null,
    /** **Matchable.** AXValue — current value or state string. */
    val value: String? = null,
    /** **Display-only.** Localization key(s) behind [value]. See the class KDoc. */
    val valueStringKey: String? = null,
    /** **Matchable.** accessibilityIdentifier set by the app. Often null in system UI. */
    val uniqueId: String? = null,
    /** **Matchable.** Short element type string ("Button", "Application"). */
    val type: String? = null,
    /** **Matchable.** AXTitle — window/section title. Rarely set on individual elements. */
    val title: String? = null,
    /**
     * **Display-only for native `iosAxe` selectors** (no `helpRegex` field exists), but the
     * `iosMaestro` compatibility bridge matches recorded `hintTextRegex` against it.
     * AXHelp — tooltip/help text.
     */
    val help: String? = null,
    /** **Display-only.** Localization key(s) behind [help]. See the class KDoc. */
    val helpStringKey: String? = null,
    /** **Matchable.** Apple's custom accessibility gesture actions (e.g. ["Edit mode", "Today"]). */
    val customActions: List<String> = emptyList(),
    /** **Matchable.** Whether the element is enabled for interaction. */
    val enabled: Boolean = true,
    /** **Display-only.** AX `content_required` flag — rarely useful. */
    val contentRequired: Boolean = false,
    /** **Display-only.** Owning process id. Useful for distinguishing app vs system UI. */
    val pid: Int? = null,
  ) : DriverNodeDetail {

    override val matchablePropertyNames: Set<String>
      get() = MATCHABLE_PROPERTIES

    override val hasIdentifiableProperties: Boolean
      get() =
        !label.isNullOrBlank() ||
          !value.isNullOrBlank() ||
          !uniqueId.isNullOrBlank() ||
          !title.isNullOrBlank()

    /**
     * AXe reports `enabled = true` for nearly every node (including static text), so we
     * can't use that as the interactive signal. A node is interactive if it has custom
     * accessibility actions, or its AX role is in [INTERACTIVE_ROLES] (the native Apple
     * vocabulary for controls).
     */
    override val isInteractive: Boolean
      get() = customActions.isNotEmpty() || (role != null && role in INTERACTIVE_ROLES)

    /**
     * Text priority: label > value > title > help.
     *
     * [help] is last, and is here even though no native `iosAxe` selector can match on it: the
     * `iosMaestro` bridge matches a recorded `hintTextRegex` against it, so a hint whose only
     * carrier on this node is AXHelp would otherwise score zero on a cross-dialect rewrite and
     * lose to a node that merely happens to sit closer to the tap.
     */
    override fun textCandidates(): List<String> = nonBlank(label, value, title, help)

    override fun identifierCandidates(): List<String> = nonBlank(uniqueId)

    fun resolveText(): String? =
      label?.takeIf { it.isNotBlank() }
        ?: value?.takeIf { it.isNotBlank() }
        ?: title?.takeIf { it.isNotBlank() }

    companion object {
      val MATCHABLE_PROPERTIES: Set<String> = setOf(
        "role", "subrole", "label", "value", "uniqueId", "type", "title",
        "customActions", "enabled",
      )

      /**
       * AX roles that represent interactive controls. Anything outside this list is
       * treated as static content (text, containers, decorations).
       */
      val INTERACTIVE_ROLES: Set<String> = setOf(
        "AXButton",
        "AXLink",
        "AXTextField",
        "AXSecureTextField",
        "AXSearchField",
        "AXSwitch",
        "AXSlider",
        "AXCheckBox",
        "AXMenuItem",
        "AXPopUpButton",
        "AXRadioButton",
        "AXSegmentedControl",
        "AXStepper",
        "AXComboBox",
        "AXToolbarButton",
        "AXBackButton",
        "AXPickerWheel",
        "AXTab",
        "AXCell",
      )
    }
  }

  // ---------------------------------------------------------------------------
  // Compose SemanticsNode (Desktop/Android Compose)
  // ---------------------------------------------------------------------------

  /**
   * Compose element properties captured from the SemanticsNode tree.
   *
   * Compose uses a semantic property system rather than traditional view attributes.
   * [testTag] is the primary developer-assigned identifier, and [role] provides
   * the semantic element type.
   *
   * Emitted by more than one driver (the desktop Compose driver's `ComposeSemanticTreeMapper` and
   * the in-process Android test driver), so every field must be optional or defaulted: a producer
   * that cannot see a property leaves it at its default rather than forcing a fork of the shape.
   */
  @Serializable
  @SerialName("compose")
  data class Compose(
    /** **Matchable.** Developer-assigned test tag for stable identification. */
    val testTag: String? = null,
    /** **Matchable.** Compose semantic role (e.g., "Button", "Checkbox", "Switch"). */
    val role: String? = null,
    /** **Matchable.** Primary display text. */
    val text: String? = null,
    /** **Matchable.** Current editable text content. */
    val editableText: String? = null,
    /** **Matchable.** Content description (accessibility label). */
    val contentDescription: String? = null,
    /** **Matchable.** Toggleable state: "On", "Off", or "Indeterminate". */
    val toggleableState: String? = null,
    /** **Matchable.** Whether the element is enabled for interaction. */
    val isEnabled: Boolean = true,
    /** **Matchable.** Whether the element currently has focus. */
    val isFocused: Boolean = false,
    /** **Matchable.** Whether the element is in a selected state. */
    val isSelected: Boolean = false,
    /** **Matchable.** Whether this is a password input. */
    val isPassword: Boolean = false,

    // --- Matchable: semantics beyond the original 10 ---

    /**
     * Row index of this item within its `LazyColumn`/`LazyRow`/grid, from
     * `SemanticsProperties.CollectionItemInfo`. Null when the node is not a collection item.
     *
     * **Matchable.** The list disambiguator: "the 3rd row" survives layout changes that break a
     * positional [TrailblazeNodeSelector.index].
     */
    val collectionItemRowIndex: Int? = null,

    /** **Matchable.** Column index within a collection. See [collectionItemRowIndex]. */
    val collectionItemColumnIndex: Int? = null,

    /**
     * `SemanticsProperties.StateDescription` — app-authored state text ("Expanded", "3 of 10").
     *
     * **Matchable.** Often the only semantic handle on a custom control.
     */
    val stateDescription: String? = null,

    /** **Matchable.** `SemanticsProperties.Heading` — a structural heading. */
    val isHeading: Boolean = false,

    /** **Matchable.** `SemanticsProperties.PaneTitle` — title of a dialog or sheet. */
    val paneTitle: String? = null,

    /**
     * **Matchable.** `SemanticsProperties.IsDialog`. Makes "inside the dialog" expressible as a
     * `childOf` anchor rather than a guess about layout.
     */
    val isDialog: Boolean = false,

    /** **Matchable.** `SemanticsProperties.IsPopup` — dropdowns, tooltips, menus. */
    val isPopup: Boolean = false,

    /** **Matchable.** `SemanticsProperties.Error` — the inline validation message. */
    val errorText: String? = null,

    /**
     * **Matchable.** Whether the node has `SemanticsActions.SetText`, i.e. it accepts typed text.
     * The Compose analogue of [AndroidAccessibility.isEditable], and what `androidTest_type` uses
     * to decide whether a resolved node can take the text or whether it must ascend to an
     * ancestor that can.
     */
    val hasSetTextAction: Boolean = false,

    /**
     * **Matchable.** The class name Compose's own accessibility delegate publishes for this node —
     * `android.view.View` for a plain semantics node, upgraded to `android.widget.Button`,
     * `android.widget.TextView`, `android.widget.EditText` and friends by role and content.
     *
     * A semantics node has no runtime class, so this is a PROJECTION rather than a fact about the
     * node, and it exists for one reason: a canonical selector recorded against the accessibility
     * tree names the projected class, never a Compose concept. Without it every `classNameRegex`
     * recorded on a Compose surface is unanswerable here — and since Compose publishes
     * `android.view.View` for anything unremarkable, that is a very common recorded shape (two real
     * trails select a Settings row as `android.view.View` plus an index).
     *
     * Null on a tree whose collector projects nothing; the bridge declines `classNameRegex` there
     * rather than matching everything.
     */
    val accessibilityClassName: String? = null,

    // --- Display-only ---

    /** **Display-only.** Whether the element has a click action (implementation detail). */
    val hasClickAction: Boolean = false,
    /** **Display-only.** Whether the element has a scroll action (implementation detail). */
    val hasScrollAction: Boolean = false,
    /** **Display-only.** Whether the element has a long-click action. */
    val hasLongClickAction: Boolean = false,
    /** **Display-only.** Current value from `ProgressBarRangeInfo`. Mutable by definition. */
    val progressValue: Float? = null,
    /** **Display-only.** Upper bound of `ProgressBarRangeInfo`. */
    val progressMax: Float? = null,
    /** **Display-only.** Current vertical scroll offset. */
    val verticalScrollValue: Float? = null,
    /** **Display-only.** Maximum vertical scroll offset. */
    val verticalScrollMax: Float? = null,
    /** **Display-only.** Current horizontal scroll offset. */
    val horizontalScrollValue: Float? = null,
    /** **Display-only.** Maximum horizontal scroll offset. */
    val horizontalScrollMax: Float? = null,

    // --- Matchable, appended after the display-only fields so the constructor and componentN
    // signatures published before them stay put (see the compat constructor below) ---

    /**
     * **Matchable.** The hint Compose's accessibility delegate publishes for a text field: the
     * label or placeholder text drawn inside it. A projection like [accessibilityClassName], and
     * for the same reason — a canonical `hintTextRegex` recorded against the accessibility tree
     * names it, and the unmerged tree carries that text on a child `Text` node instead.
     *
     * Null on anything that is not a text field, and on a tree whose collector projects nothing.
     */
    val accessibilityHintText: String? = null,

    /**
     * **Matchable.** The state description Compose's accessibility delegate publishes: the app's
     * own [stateDescription] when it set one, otherwise the one the delegate fills in — `"On"` or
     * `"Off"` for a switch, `"Selected"` or `"Not selected"` for a selectable node that is not a
     * tab. A projection like [accessibilityHintText], and for the same reason: a canonical
     * `stateDescriptionRegex` recorded against the accessibility tree names the delegate's text,
     * which the semantics tree never holds.
     *
     * Null when the delegate publishes none, and on a tree whose collector projects nothing.
     */
    val accessibilityStateDescription: String? = null,

    /**
     * True on a node that exists only to mirror the accessibility tree: the synthetic child
     * Compose's accessibility delegate adds to carry a role its merging parent cannot show. It
     * shares the parent's semantics, so native Compose matching skips it — counting it would make
     * one button two matches for a role selector. Accessibility-shaped selectors still see it,
     * because the tree they were recorded against has it.
     */
    val accessibilityProjectionOnly: Boolean = false,
    /**
     * Whether the element publishes `SemanticsProperties.Selected` at all, selected or not.
     * [isSelected] alone cannot tell "not selected" from "not selectable", and the accessibility
     * delegate publishes every selectable node that is not a tab as checkable. Null on a tree
     * captured before this was recorded.
     */
    val isSelectable: Boolean? = null,
  ) : DriverNodeDetail {

    /** The constructor and `copy` from before [isSelectable], kept for binary compatibility like the ones below. */
    @Deprecated("Binary compatibility only", level = DeprecationLevel.HIDDEN)
    constructor(
      testTag: String? = null,
      role: String? = null,
      text: String? = null,
      editableText: String? = null,
      contentDescription: String? = null,
      toggleableState: String? = null,
      isEnabled: Boolean = true,
      isFocused: Boolean = false,
      isSelected: Boolean = false,
      isPassword: Boolean = false,
      collectionItemRowIndex: Int? = null,
      collectionItemColumnIndex: Int? = null,
      stateDescription: String? = null,
      isHeading: Boolean = false,
      paneTitle: String? = null,
      isDialog: Boolean = false,
      isPopup: Boolean = false,
      errorText: String? = null,
      hasSetTextAction: Boolean = false,
      accessibilityClassName: String? = null,
      hasClickAction: Boolean = false,
      hasScrollAction: Boolean = false,
      hasLongClickAction: Boolean = false,
      progressValue: Float? = null,
      progressMax: Float? = null,
      verticalScrollValue: Float? = null,
      verticalScrollMax: Float? = null,
      horizontalScrollValue: Float? = null,
      horizontalScrollMax: Float? = null,
      accessibilityHintText: String? = null,
      accessibilityStateDescription: String? = null,
      accessibilityProjectionOnly: Boolean = false,
    ) : this(
      testTag = testTag,
      role = role,
      text = text,
      editableText = editableText,
      contentDescription = contentDescription,
      toggleableState = toggleableState,
      isEnabled = isEnabled,
      isFocused = isFocused,
      isSelected = isSelected,
      isPassword = isPassword,
      collectionItemRowIndex = collectionItemRowIndex,
      collectionItemColumnIndex = collectionItemColumnIndex,
      stateDescription = stateDescription,
      isHeading = isHeading,
      paneTitle = paneTitle,
      isDialog = isDialog,
      isPopup = isPopup,
      errorText = errorText,
      hasSetTextAction = hasSetTextAction,
      accessibilityClassName = accessibilityClassName,
      hasClickAction = hasClickAction,
      hasScrollAction = hasScrollAction,
      hasLongClickAction = hasLongClickAction,
      progressValue = progressValue,
      progressMax = progressMax,
      verticalScrollValue = verticalScrollValue,
      verticalScrollMax = verticalScrollMax,
      horizontalScrollValue = horizontalScrollValue,
      horizontalScrollMax = horizontalScrollMax,
      accessibilityHintText = accessibilityHintText,
      accessibilityStateDescription = accessibilityStateDescription,
      accessibilityProjectionOnly = accessibilityProjectionOnly,
      isSelectable = null,
    )

    @Deprecated("Binary compatibility only", level = DeprecationLevel.HIDDEN)
    fun copy(
      testTag: String? = this.testTag,
      role: String? = this.role,
      text: String? = this.text,
      editableText: String? = this.editableText,
      contentDescription: String? = this.contentDescription,
      toggleableState: String? = this.toggleableState,
      isEnabled: Boolean = this.isEnabled,
      isFocused: Boolean = this.isFocused,
      isSelected: Boolean = this.isSelected,
      isPassword: Boolean = this.isPassword,
      collectionItemRowIndex: Int? = this.collectionItemRowIndex,
      collectionItemColumnIndex: Int? = this.collectionItemColumnIndex,
      stateDescription: String? = this.stateDescription,
      isHeading: Boolean = this.isHeading,
      paneTitle: String? = this.paneTitle,
      isDialog: Boolean = this.isDialog,
      isPopup: Boolean = this.isPopup,
      errorText: String? = this.errorText,
      hasSetTextAction: Boolean = this.hasSetTextAction,
      accessibilityClassName: String? = this.accessibilityClassName,
      hasClickAction: Boolean = this.hasClickAction,
      hasScrollAction: Boolean = this.hasScrollAction,
      hasLongClickAction: Boolean = this.hasLongClickAction,
      progressValue: Float? = this.progressValue,
      progressMax: Float? = this.progressMax,
      verticalScrollValue: Float? = this.verticalScrollValue,
      verticalScrollMax: Float? = this.verticalScrollMax,
      horizontalScrollValue: Float? = this.horizontalScrollValue,
      horizontalScrollMax: Float? = this.horizontalScrollMax,
      accessibilityHintText: String? = this.accessibilityHintText,
      accessibilityStateDescription: String? = this.accessibilityStateDescription,
      accessibilityProjectionOnly: Boolean = this.accessibilityProjectionOnly,
    ): Compose = Compose(
      testTag = testTag,
      role = role,
      text = text,
      editableText = editableText,
      contentDescription = contentDescription,
      toggleableState = toggleableState,
      isEnabled = isEnabled,
      isFocused = isFocused,
      isSelected = isSelected,
      isPassword = isPassword,
      collectionItemRowIndex = collectionItemRowIndex,
      collectionItemColumnIndex = collectionItemColumnIndex,
      stateDescription = stateDescription,
      isHeading = isHeading,
      paneTitle = paneTitle,
      isDialog = isDialog,
      isPopup = isPopup,
      errorText = errorText,
      hasSetTextAction = hasSetTextAction,
      accessibilityClassName = accessibilityClassName,
      hasClickAction = hasClickAction,
      hasScrollAction = hasScrollAction,
      hasLongClickAction = hasLongClickAction,
      progressValue = progressValue,
      progressMax = progressMax,
      verticalScrollValue = verticalScrollValue,
      verticalScrollMax = verticalScrollMax,
      horizontalScrollValue = horizontalScrollValue,
      horizontalScrollMax = horizontalScrollMax,
      accessibilityHintText = accessibilityHintText,
      accessibilityStateDescription = accessibilityStateDescription,
      accessibilityProjectionOnly = accessibilityProjectionOnly,
      isSelectable = isSelectable,
    )

    /**
     * The constructor and `copy` from before [accessibilityHintText], [accessibilityStateDescription]
     * and [accessibilityProjectionOnly], kept so this module's published artifact stays
     * binary-compatible: the same shim, for the same reasons, as
     * `TrailblazeOnDeviceInstrumentationTarget`'s, including repeating the old defaults so the
     * `DefaultConstructorMarker` overload survives too. The new fields are appended after the
     * display-only ones, so every published `componentN` keeps its position and type.
     */
    @Deprecated("Binary compatibility only", level = DeprecationLevel.HIDDEN)
    constructor(
      testTag: String? = null,
      role: String? = null,
      text: String? = null,
      editableText: String? = null,
      contentDescription: String? = null,
      toggleableState: String? = null,
      isEnabled: Boolean = true,
      isFocused: Boolean = false,
      isSelected: Boolean = false,
      isPassword: Boolean = false,
      collectionItemRowIndex: Int? = null,
      collectionItemColumnIndex: Int? = null,
      stateDescription: String? = null,
      isHeading: Boolean = false,
      paneTitle: String? = null,
      isDialog: Boolean = false,
      isPopup: Boolean = false,
      errorText: String? = null,
      hasSetTextAction: Boolean = false,
      accessibilityClassName: String? = null,
      hasClickAction: Boolean = false,
      hasScrollAction: Boolean = false,
      hasLongClickAction: Boolean = false,
      progressValue: Float? = null,
      progressMax: Float? = null,
      verticalScrollValue: Float? = null,
      verticalScrollMax: Float? = null,
      horizontalScrollValue: Float? = null,
      horizontalScrollMax: Float? = null,
    ) : this(
      testTag,
      role,
      text,
      editableText,
      contentDescription,
      toggleableState,
      isEnabled,
      isFocused,
      isSelected,
      isPassword,
      collectionItemRowIndex,
      collectionItemColumnIndex,
      stateDescription,
      isHeading,
      paneTitle,
      isDialog,
      isPopup,
      errorText,
      hasSetTextAction,
      accessibilityClassName,
      hasClickAction,
      hasScrollAction,
      hasLongClickAction,
      progressValue,
      progressMax,
      verticalScrollValue,
      verticalScrollMax,
      horizontalScrollValue,
      horizontalScrollMax,
      accessibilityHintText = null,
    )

    /** Carries the newer fields through: a caller compiled against the old signature could not name them. */
    @Deprecated("Binary compatibility only", level = DeprecationLevel.HIDDEN)
    fun copy(
      testTag: String? = this.testTag,
      role: String? = this.role,
      text: String? = this.text,
      editableText: String? = this.editableText,
      contentDescription: String? = this.contentDescription,
      toggleableState: String? = this.toggleableState,
      isEnabled: Boolean = this.isEnabled,
      isFocused: Boolean = this.isFocused,
      isSelected: Boolean = this.isSelected,
      isPassword: Boolean = this.isPassword,
      collectionItemRowIndex: Int? = this.collectionItemRowIndex,
      collectionItemColumnIndex: Int? = this.collectionItemColumnIndex,
      stateDescription: String? = this.stateDescription,
      isHeading: Boolean = this.isHeading,
      paneTitle: String? = this.paneTitle,
      isDialog: Boolean = this.isDialog,
      isPopup: Boolean = this.isPopup,
      errorText: String? = this.errorText,
      hasSetTextAction: Boolean = this.hasSetTextAction,
      accessibilityClassName: String? = this.accessibilityClassName,
      hasClickAction: Boolean = this.hasClickAction,
      hasScrollAction: Boolean = this.hasScrollAction,
      hasLongClickAction: Boolean = this.hasLongClickAction,
      progressValue: Float? = this.progressValue,
      progressMax: Float? = this.progressMax,
      verticalScrollValue: Float? = this.verticalScrollValue,
      verticalScrollMax: Float? = this.verticalScrollMax,
      horizontalScrollValue: Float? = this.horizontalScrollValue,
      horizontalScrollMax: Float? = this.horizontalScrollMax,
    ): Compose = Compose(
      testTag,
      role,
      text,
      editableText,
      contentDescription,
      toggleableState,
      isEnabled,
      isFocused,
      isSelected,
      isPassword,
      collectionItemRowIndex,
      collectionItemColumnIndex,
      stateDescription,
      isHeading,
      paneTitle,
      isDialog,
      isPopup,
      errorText,
      hasSetTextAction,
      accessibilityClassName,
      hasClickAction,
      hasScrollAction,
      hasLongClickAction,
      progressValue,
      progressMax,
      verticalScrollValue,
      verticalScrollMax,
      horizontalScrollValue,
      horizontalScrollMax,
      accessibilityHintText = accessibilityHintText,
      accessibilityStateDescription = accessibilityStateDescription,
      accessibilityProjectionOnly = accessibilityProjectionOnly,
    )

    override val matchablePropertyNames: Set<String>
      get() = MATCHABLE_PROPERTIES

    override val hasIdentifiableProperties: Boolean
      get() =
        !testTag.isNullOrBlank() ||
          !role.isNullOrBlank() ||
          !text.isNullOrBlank() ||
          !editableText.isNullOrBlank() ||
          !contentDescription.isNullOrBlank()

    override val isInteractive: Boolean
      get() = hasClickAction || hasScrollAction || hasLongClickAction || hasSetTextAction

    override fun textCandidates(): List<String> = nonBlank(text, editableText, contentDescription)

    override fun identifierCandidates(): List<String> = nonBlank(testTag)

    /**
     * Resolves text priority: editableText > text > contentDescription.
     *
     * The raw `?:` is deliberate: it stops on an empty string, so this does NOT reach a later
     * slot when an earlier one is present-but-empty. Making it blank-skipping would widen
     * SELECTOR MATCHING for every recorded trail — a node that matches nothing today could start
     * matching and turn a single match into an ambiguous one.
     */
    fun resolveText(): String? = editableText ?: text ?: contentDescription

    companion object {
      val MATCHABLE_PROPERTIES: Set<String> = setOf(
        "testTag", "role", "text", "editableText", "contentDescription",
        "toggleableState", "isEnabled", "isFocused", "isSelected", "isPassword",
        "collectionItemRowIndex", "collectionItemColumnIndex", "stateDescription",
        "isHeading", "paneTitle", "isDialog", "isPopup", "errorText", "hasSetTextAction",
        "accessibilityClassName",
      )
    }
  }
}

/**
 * Drops nulls and blanks, preserving argument order. Shared by every [DriverNodeDetail] variant's
 * [DriverNodeDetail.textCandidates] / [DriverNodeDetail.identifierCandidates].
 */
private fun nonBlank(vararg values: String?): List<String> = values.filterNotNull().filter { it.isNotBlank() }
