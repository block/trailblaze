package xyz.block.trailblaze.android.accessibility

import xyz.block.trailblaze.api.DriverNodeDetail
import xyz.block.trailblaze.api.TargetTemplateContext
import xyz.block.trailblaze.api.TrailblazeNode
import xyz.block.trailblaze.api.TrailblazeNodeSelector
import xyz.block.trailblaze.api.TrailblazeNodeSelectorResolver
import xyz.block.trailblaze.api.filterImportantForAccessibility

/**
 * A recovered accessibility tree includes hidden nodes for diagnosis. Their presence does not
 * disprove a not-visible assertion: an off-screen control can retain nonempty clipped bounds.
 * Resolve against the filtered projection selectors are recorded against, then the raw tree (as
 * `resolveImportantForAccessibilityFirst` does), and inspect the matched targets' visibility. A
 * container can report hidden while its descendants are visible, so those still disprove its
 * absence. Pruning hidden ancestors would lose their visible descendants and break structural
 * selectors. Importance is not a visibility signal either: an unimportant but visible duplicate
 * still disproves absence. Unknown driver details conservatively count as present rather than
 * inventing a visibility flag.
 */
internal fun hasVisibleAccessibilityMatch(
  tree: TrailblazeNode,
  selector: TrailblazeNodeSelector,
  target: TargetTemplateContext? = null,
): Boolean = sequenceOf(tree.filterImportantForAccessibility(), tree).any { projection ->
  val matches = when (val result = TrailblazeNodeSelectorResolver.resolve(projection, selector, target)) {
    is TrailblazeNodeSelectorResolver.ResolveResult.NoMatch -> emptyList()
    is TrailblazeNodeSelectorResolver.ResolveResult.SingleMatch -> listOf(result.node)
    is TrailblazeNodeSelectorResolver.ResolveResult.MultipleMatches -> result.nodes
  }
  matches.any { node ->
    node.aggregate().any {
      (it.driverDetail as? DriverNodeDetail.AndroidAccessibility)?.isVisibleToUser != false
    }
  }
}
