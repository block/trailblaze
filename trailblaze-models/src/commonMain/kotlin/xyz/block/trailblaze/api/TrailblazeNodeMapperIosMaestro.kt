package xyz.block.trailblaze.api

import xyz.block.trailblaze.viewhierarchy.ViewHierarchyFilter

/**
 * Maps [ViewHierarchyTreeNode] trees to [TrailblazeNode] trees with
 * [DriverNodeDetail.IosMaestro] detail.
 *
 * Used by the iOS custom hierarchy path where the on-device service produces
 * [ViewHierarchyTreeNode] JSON. The custom hierarchy and the Maestro accessibility
 * hierarchy both produce the same fidelity of data, so both use [DriverNodeDetail.IosMaestro].
 */
fun ViewHierarchyTreeNode.toIosMaestroTrailblazeNode(): TrailblazeNode {
  val vhBounds = bounds
  // A string-capture build appends localization key markers to its text. The resource id can be
  // built from localized strings, so it loses the markers, and a marker-only resource id is absent.
  val decodedText = text?.decodeLocalizationKeys()
  val decodedAccessibilityText = accessibilityText?.decodeLocalizationKeys()
  val decodedHintText = hintText?.decodeLocalizationKeys()
  return TrailblazeNode(
    nodeId = nodeId,
    bounds = vhBounds?.toTrailblazeNodeBounds(),
    children = children.map { it.toIosMaestroTrailblazeNode() },
    driverDetail = DriverNodeDetail.IosMaestro(
      text = decodedText?.text,
      textStringKey = decodedText?.stringKey,
      resourceId = resourceId?.decodeLocalizationKeys()?.text,
      accessibilityText = decodedAccessibilityText?.text,
      accessibilityTextStringKey = decodedAccessibilityText?.stringKey,
      className = className,
      hintText = decodedHintText?.text,
      hintTextStringKey = decodedHintText?.stringKey,
      clickable = clickable,
      enabled = enabled,
      focused = focused,
      checked = checked,
      selected = selected,
      focusable = focusable,
      scrollable = scrollable,
      password = password,
      ignoreBoundsFiltering = ignoreBoundsFiltering,
    ),
  )
}

private fun ViewHierarchyFilter.Bounds.toTrailblazeNodeBounds(): TrailblazeNode.Bounds =
  TrailblazeNode.Bounds(left = x1, top = y1, right = x2, bottom = y2)
