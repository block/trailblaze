package xyz.block.trailblaze.logs.model

/** Reserved session paths shared by Kotlin readers and writers and mirrored in the browser ZIP reader. */
object SessionFiles {

  /** Metadata directory reserved at the ZIP root, where it belongs to the flat recording when present. */
  const val ARTIFACTS_DIR_NAME: String = "artifacts"

  /** The capture recorder's artifact list. */
  const val CAPTURE_METADATA_FILE_NAME: String = "capture_metadata.json"
}
