package xyz.block.trailblaze.api

import xyz.block.trailblaze.util.escapeForSelector

// ---------------------------------------------------------------------------
// Web strategies
// ---------------------------------------------------------------------------

internal fun webStrategies(
  root: TrailblazeNode,
  target: TrailblazeNode,
  detail: DriverNodeDetail.Web,
  parentMap: Map<Long, TrailblazeNode>,
): List<Pair<String, () -> TrailblazeNodeSelector?>> = listOf(
  "CSS selector / data-testid" to {
    detail.cssSelector?.let { css ->
      selectorWith(DriverNodeMatch.Web(cssSelector = css))
    } ?: detail.dataTestId?.let { tid ->
      selectorWith(DriverNodeMatch.Web(dataTestId = tid))
    }
  },
  "ARIA role + name" to {
    val role = detail.ariaRole
    val name = detail.ariaName
    if (role != null && name != null) {
      selectorWith(DriverNodeMatch.Web(ariaRole = role, ariaNameRegex = escapeForSelector(name)))
    } else {
      null
    }
  },
  "ARIA role + name + nth" to {
    val role = detail.ariaRole
    val name = detail.ariaName
    if (role != null && name != null && detail.nthIndex > 0) {
      selectorWith(
        DriverNodeMatch.Web(
          ariaRole = role,
          ariaNameRegex = escapeForSelector(name),
          nthIndex = detail.nthIndex,
        ),
      )
    } else {
      null
    }
  },
  childOfUniqueParentStrategy(root, target, detail, parentMap),
  spatialStrategy(root, target, parentMap),
)

// ---------------------------------------------------------------------------
// Web structural strategies
// ---------------------------------------------------------------------------

internal fun namedStructuralWebStrategies(
  root: TrailblazeNode,
  target: TrailblazeNode,
  detail: DriverNodeDetail.Web,
  parentMap: Map<Long, TrailblazeNode>,
): List<Pair<String, () -> TrailblazeNodeSelector?>> = listOf(
  "Structural: CSS selector / data-testid" to {
    detail.cssSelector?.let { css ->
      selectorWith(DriverNodeMatch.Web(cssSelector = css))
    } ?: detail.dataTestId?.let { tid ->
      selectorWith(DriverNodeMatch.Web(dataTestId = tid))
    }
  },
  "Structural: ARIA role" to {
    detail.ariaRole?.let { role ->
      selectorWith(DriverNodeMatch.Web(ariaRole = role))
    }
  },
  "Structural: ARIA role + nth" to {
    val role = detail.ariaRole
    if (role != null && detail.nthIndex > 0) {
      selectorWith(DriverNodeMatch.Web(ariaRole = role, nthIndex = detail.nthIndex))
    } else {
      null
    }
  },
  structuralChildOfParentStrategy(root, target, detail, parentMap),
  structuralChildOfLabeledParentStrategy(root, target, detail, parentMap),
  structuralContainsChildStrategy(root, target),
  structuralSpatialStrategy(root, target, parentMap),
  structuralContentAnchoredSpatialStrategy(root, target, parentMap),
  structuralScopedIndexStrategy(root, target, detail, parentMap),
  structuralIndexFallbackStrategy(root, target, detail, name = "Structural: role + index"),
)

/** The role Playwright's ARIA snapshot gives a run of bare text. */
internal const val WEB_TEXT_RUN_ROLE = "text"

/**
 * The ARIA roles web replay can look an element up by: Playwright's `AriaRole`, lowercased. A
 * snapshot also shows roles outside it (`iframe`), which replay looks up as `generic` instead.
 * Kept in step with Playwright by a test in the Playwright module.
 */
val WEB_REPLAY_ARIA_ROLES: Set<String> = setOf(
  "alert", "alertdialog", "application", "article", "banner", "blockquote", "button", "caption",
  "cell", "checkbox", "code", "columnheader", "combobox", "complementary", "contentinfo",
  "definition", "deletion", "dialog", "directory", "document", "emphasis", "feed", "figure",
  "form", "generic", "grid", "gridcell", "group", "heading", "img", "insertion", "link", "list",
  "listbox", "listitem", "log", "main", "marquee", "math", "meter", "menu", "menubar", "menuitem",
  "menuitemcheckbox", "menuitemradio", "navigation", "none", "note", "option", "paragraph",
  "presentation", "progressbar", "radio", "radiogroup", "region", "row", "rowgroup", "rowheader",
  "scrollbar", "search", "searchbox", "separator", "slider", "spinbutton", "status", "strong",
  "subscript", "superscript", "switch", "tab", "table", "tablist", "tabpanel", "term", "textbox",
  "time", "timer", "toolbar", "tooltip", "tree", "treegrid", "treeitem",
)

/**
 * The part of [web] that web replay builds its Playwright locator from, in replay's order of
 * preference: data-testid, then ARIA role + name, then CSS, then role alone; heading level and
 * nth index narrow whichever is chosen. Null when replay can build no locator at all. Mirrors
 * `PlaywrightExecutableTool.nodeSelectorToReadinessLocator`.
 */
fun webFieldsReplayUses(web: DriverNodeMatch.Web): DriverNodeMatch.Web? {
  val narrowing = DriverNodeMatch.Web(headingLevel = web.headingLevel, nthIndex = web.nthIndex)
  web.dataTestId?.takeIf { it.isNotBlank() }?.let { return narrowing.copy(dataTestId = it) }
  val name = web.ariaNameRegex?.takeIf { it.isNotBlank() }
  // A text run is matched on its text with nthIndex counted among those runs; heading level is unused.
  if (web.ariaRole == WEB_TEXT_RUN_ROLE && name != null) {
    return DriverNodeMatch.Web(ariaRole = web.ariaRole, ariaNameRegex = name, nthIndex = web.nthIndex)
  }
  if (web.ariaRole != null && name != null) return narrowing.copy(ariaRole = web.ariaRole, ariaNameRegex = name)
  web.cssSelector?.let { return narrowing.copy(cssSelector = it) }
  web.ariaRole?.let { return narrowing.copy(ariaRole = it) }
  return null
}
