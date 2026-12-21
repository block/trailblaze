package xyz.block.trailblaze.android.devices

import xyz.block.trailblaze.android.AndroidTrailblazeDeviceInfoUtil
import xyz.block.trailblaze.devices.TrailblazeDeviceClassifier
import xyz.block.trailblaze.devices.TrailblazeDeviceClassifiersProvider
import xyz.block.trailblaze.devices.TrailblazeDevicePlatform

object TrailblazeAndroidOnDeviceClassifier : TrailblazeDeviceClassifiersProvider {

  /**
   * Read on every call, not once per process: phone or tablet follows the screen, and a foldable's
   * screen changes when it folds while the runner process lives on into the next session.
   */
  override fun getDeviceClassifiers(): List<TrailblazeDeviceClassifier> = buildList {
    add(TrailblazeDevicePlatform.ANDROID.asTrailblazeDeviceClassifier())
    addAll(AndroidTrailblazeDeviceInfoUtil.getConsumerAndroidClassifiers())
  }
}
