package xyz.block.trailblaze.toolcalls.commands

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import xyz.block.trailblaze.api.DriverNodeMatch
import xyz.block.trailblaze.api.TrailblazeNodeSelector
import xyz.block.trailblaze.devices.TrailblazeDevicePlatform

/** Each platform's watch probe accepts only its own match subtype, so `text` must map to it. */
class StartNotVisibleWatchSelectorTest {

  @Test
  fun `text maps to the Android accessibility match`() {
    val selector = StartNotVisibleWatchTrailblazeTool(id = "w", text = "Error")
      .selectorFor(TrailblazeDevicePlatform.ANDROID)
    assertNotNull(selector?.androidAccessibility?.textRegex)
    assertNull(selector.iosMaestro)
  }

  @Test
  fun `text maps to the iOS Maestro match`() {
    val selector = StartNotVisibleWatchTrailblazeTool(id = "w", text = "Error")
      .selectorFor(TrailblazeDevicePlatform.IOS)
    assertNotNull(selector?.iosMaestro?.textRegex)
    assertNull(selector.androidAccessibility)
  }

  @Test
  fun `no selector on other platforms or without text`() {
    assertNull(StartNotVisibleWatchTrailblazeTool(id = "w", text = "Error").selectorFor(TrailblazeDevicePlatform.WEB))
    assertNull(StartNotVisibleWatchTrailblazeTool(id = "w").selectorFor(TrailblazeDevicePlatform.ANDROID))
  }

  @Test
  fun `nodeSelector wins over text`() {
    val recorded = TrailblazeNodeSelector.withMatch(DriverNodeMatch.AndroidAccessibility(textRegex = "^Recorded$"))
    val selector = StartNotVisibleWatchTrailblazeTool(id = "w", text = "Error", nodeSelector = recorded)
      .selectorFor(TrailblazeDevicePlatform.IOS)
    assertEquals(recorded, selector)
  }
}
