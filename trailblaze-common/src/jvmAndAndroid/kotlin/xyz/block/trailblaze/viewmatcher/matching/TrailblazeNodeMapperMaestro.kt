package xyz.block.trailblaze.viewmatcher.matching

import maestro.device.Platform
import maestro.TreeNode
import xyz.block.trailblaze.api.DriverNodeDetail
import xyz.block.trailblaze.api.decodeLocalizationKeys
import xyz.block.trailblaze.api.TrailblazeNode
import java.util.regex.Pattern

/**
 * Maps Maestro [TreeNode] trees to [TrailblazeNode] trees with
 * [DriverNodeDetail.IosMaestro] detail for iOS platform.
 *
 * This follows the same conversion pattern as [AccessibilityNode.toTrailblazeNode()]
 * in `:trailblaze-android`, preserving all Maestro-captured properties in the
 * typed [DriverNodeDetail.IosMaestro] variant.
 */
private class NodeIdCounter {
  private var next = 0L
  fun next(): Long = next++
}

fun TreeNode.toTrailblazeNodeAndroidMaestro(): TrailblazeNode? =
  toTrailblazeNodeAndroidMaestro(NodeIdCounter())

fun TreeNode.toTrailblazeNodeIosMaestro(): TrailblazeNode? =
  toTrailblazeNodeIosMaestro(NodeIdCounter())

/**
 * Platform-dispatched conversion for the host's Maestro-backed surfaces: returns the
 * [TrailblazeNode] tree shape the selector generator consumes for [platform], or null when the
 * host has no Maestro driver for it. Only iOS qualifies — the host drives Android through the
 * on-device accessibility runner, and [toTrailblazeNodeAndroidMaestro] survives solely for the
 * on-device migration capture.
 */
fun TreeNode.toTrailblazeNode(platform: Platform): TrailblazeNode? = when (platform) {
  Platform.IOS -> toTrailblazeNodeIosMaestro()
  else -> null
}

private fun TreeNode.toTrailblazeNodeAndroidMaestro(counter: NodeIdCounter): TrailblazeNode? {
  if (attributes.isEmpty() && children.isEmpty()) return null

  val bounds = parseBounds(attributes["bounds"])
  val resourceId = getAttributeIfNotBlank("resource-id")

  return TrailblazeNode(
    nodeId = counter.next(),
    bounds = bounds,
    children = children.mapNotNull { it.toTrailblazeNodeAndroidMaestro(counter) },
    driverDetail = DriverNodeDetail.AndroidMaestro(
      text = getAttributeIfNotBlank("text"),
      resourceId = resourceId,
      accessibilityText = getAttributeIfNotBlank("accessibilityText"),
      className = getAttributeIfNotBlank("class"),
      hintText = getAttributeIfNotBlank("hintText"),
      clickable = clickable ?: false,
      enabled = enabled ?: true,
      focused = focused ?: false,
      checked = checked ?: false,
      selected = selected ?: false,
      focusable = attributes["focusable"] == "true",
      scrollable = attributes["scrollable"] == "true",
      password = attributes["password"] == "true",
    ),
  )
}

private fun TreeNode.toTrailblazeNodeIosMaestro(counter: NodeIdCounter): TrailblazeNode? {
  if (attributes.isEmpty() && children.isEmpty()) return null

  val bounds = parseBounds(attributes["bounds"])
  // A string-capture build appends localization key markers to its text. The resource id can be
  // built from localized strings, so it loses the markers, and a marker-only resource id is absent.
  val decodedText = getAttributeIfNotBlank("text")?.decodeLocalizationKeys()
  val decodedAccessibilityText = getAttributeIfNotBlank("accessibilityText")?.decodeLocalizationKeys()
  val decodedHintText = getAttributeIfNotBlank("hintText")?.decodeLocalizationKeys()

  return TrailblazeNode(
    nodeId = counter.next(),
    bounds = bounds,
    children = children.mapNotNull { it.toTrailblazeNodeIosMaestro(counter) },
    driverDetail = DriverNodeDetail.IosMaestro(
      text = decodedText?.text,
      textStringKey = decodedText?.stringKey,
      resourceId = getAttributeIfNotBlank("resource-id")?.decodeLocalizationKeys()?.text,
      accessibilityText = decodedAccessibilityText?.text,
      accessibilityTextStringKey = decodedAccessibilityText?.stringKey,
      className = getAttributeIfNotBlank("class"),
      hintText = decodedHintText?.text,
      hintTextStringKey = decodedHintText?.stringKey,
      clickable = clickable ?: false,
      enabled = enabled ?: true,
      focused = focused ?: false,
      checked = checked ?: false,
      selected = selected ?: false,
      focusable = attributes["focusable"] == "true",
      scrollable = attributes["scrollable"] == "true",
      password = attributes["password"] == "true",
      visible = attributes["visible"]?.toBoolean() ?: true,
      ignoreBoundsFiltering = attributes["ignoreBoundsFiltering"] == "true",
    ),
  )
}

// --- Private helpers ---

private val BOUNDS_PATTERN: Pattern =
  Pattern.compile("\\[([0-9-]+),([0-9-]+)]\\[([0-9-]+),([0-9-]+)]")

private fun parseBounds(boundsString: String?): TrailblazeNode.Bounds? {
  if (boundsString.isNullOrBlank()) return null
  val m = BOUNDS_PATTERN.matcher(boundsString)
  if (!m.matches()) return null

  val left = m.group(1).toIntOrNull() ?: return null
  val top = m.group(2).toIntOrNull() ?: return null
  val right = m.group(3).toIntOrNull() ?: return null
  val bottom = m.group(4).toIntOrNull() ?: return null

  return TrailblazeNode.Bounds(left = left, top = top, right = right, bottom = bottom)
}

private fun TreeNode.getAttributeIfNotBlank(attributeName: String): String? =
  attributes[attributeName]?.ifBlank { null }
