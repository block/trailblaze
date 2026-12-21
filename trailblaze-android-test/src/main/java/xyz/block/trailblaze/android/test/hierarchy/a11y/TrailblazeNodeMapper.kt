// Mirrors trailblaze-android's accessibility/TrailblazeNodeMapper.kt, so the in-process driver maps the platform's accessibility
// tree exactly as the accessibility driver does without depending on that driver's module.
// Keep the two in step; consolidating them into one shared module is a follow-up.
package xyz.block.trailblaze.android.test.hierarchy.a11y

import xyz.block.trailblaze.api.DriverNodeDetail
import xyz.block.trailblaze.api.TrailblazeNode

/**
 * Maps [AccessibilityNode] trees to [TrailblazeNode] trees with
 * [DriverNodeDetail.AndroidAccessibility] detail.
 *
 * This is a lossless conversion — every property captured in [AccessibilityNode] is
 * preserved in the [DriverNodeDetail.AndroidAccessibility] detail, enabling rich
 * selector generation that uses the full surface of the Android accessibility framework.
 */
fun AccessibilityNode.toTrailblazeNode(): TrailblazeNode {
  return TrailblazeNode(
    nodeId = nodeId,
    bounds = boundsInScreen?.toTrailblazeNodeBounds(),
    children = children.map { it.toTrailblazeNode() },
    driverDetail = DriverNodeDetail.AndroidAccessibility(
      // Identity
      className = className,
      resourceId = resourceId,
      uniqueId = uniqueId,
      packageName = packageName,

      // Text content
      text = text,
      textStringKey = textStringKey,
      contentDescription = contentDescription,
      contentDescriptionStringKey = contentDescriptionStringKey,
      hintText = hintText,
      hintTextStringKey = hintTextStringKey,
      labeledByText = labeledByText,
      stateDescription = stateDescription,
      paneTitle = paneTitle,
      roleDescription = roleDescription,
      composeTestTag = composeTestTag,
      tooltipText = tooltipText,
      error = error,
      isShowingHintText = isShowingHintText,

      // State
      isEnabled = isEnabled,
      isClickable = isClickable,
      isCheckable = isCheckable,
      isChecked = isChecked,
      isSelected = isSelected,
      isFocused = isFocused,
      isEditable = isEditable,
      isScrollable = isScrollable,
      isPassword = isPassword,
      isHeading = isHeading,
      isMultiLine = isMultiLine,
      isContentInvalid = isContentInvalid,
      isVisibleToUser = isVisibleToUser,
      isLongClickable = isLongClickable,
      isFocusable = isFocusable,
      isTextSelectable = isTextSelectable,
      isImportantForAccessibility = isImportantForAccessibility,
      isTextLink = isTextLink,

      // Input
      inputType = inputType,
      maxTextLength = maxTextLength,

      // Collection semantics
      collectionItemInfo = collectionItemInfo?.toDriverDetail(),
      collectionInfo = collectionInfo?.toDriverDetail(),
      rangeInfo = rangeInfo?.toDriverDetail(),

      // Interaction
      actions = actions,
      drawingOrder = drawingOrder,
    ),
  )
}

// --- Private mapping helpers ---

private fun AccessibilityNode.Bounds.toTrailblazeNodeBounds(): TrailblazeNode.Bounds =
  TrailblazeNode.Bounds(left = left, top = top, right = right, bottom = bottom)

private fun AccessibilityNode.CollectionItemInfo.toDriverDetail():
  DriverNodeDetail.AndroidAccessibility.CollectionItemInfo =
  DriverNodeDetail.AndroidAccessibility.CollectionItemInfo(
    rowIndex = rowIndex,
    rowSpan = rowSpan,
    columnIndex = columnIndex,
    columnSpan = columnSpan,
    isHeading = isHeading,
  )

private fun AccessibilityNode.CollectionInfo.toDriverDetail():
  DriverNodeDetail.AndroidAccessibility.CollectionInfo =
  DriverNodeDetail.AndroidAccessibility.CollectionInfo(
    rowCount = rowCount,
    columnCount = columnCount,
    isHierarchical = isHierarchical,
  )

private fun AccessibilityNode.RangeInfo.toDriverDetail():
  DriverNodeDetail.AndroidAccessibility.RangeInfo =
  DriverNodeDetail.AndroidAccessibility.RangeInfo(
    type = type,
    min = min,
    max = max,
    current = current,
  )
