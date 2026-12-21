package xyz.block.trailblaze.device

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNotEqualTo
import kotlin.test.Test
import xyz.block.trailblaze.devices.TrailblazeDeviceId
import xyz.block.trailblaze.devices.TrailblazeDevicePlatform

class DeviceScreenChangesTest {

  private fun ios(instanceId: String) = TrailblazeDeviceId(instanceId, TrailblazeDevicePlatform.IOS)

  @Test
  fun `a signal moves only its own device's epoch`() {
    val changed = ios("screen-changes-changed")
    val other = ios("screen-changes-other")
    val before = DeviceScreenChanges.epoch(changed)
    val otherBefore = DeviceScreenChanges.epoch(other)

    DeviceScreenChanges.signal(changed)

    assertThat(DeviceScreenChanges.epoch(changed)).isNotEqualTo(before)
    assertThat(DeviceScreenChanges.epoch(other)).isEqualTo(otherBefore)
  }

  @Test
  fun `the epoch holds still between signals`() {
    val device = ios("screen-changes-still")
    DeviceScreenChanges.signal(device)
    val seen = DeviceScreenChanges.epoch(device)

    assertThat(DeviceScreenChanges.epoch(device)).isEqualTo(seen)
  }
}
