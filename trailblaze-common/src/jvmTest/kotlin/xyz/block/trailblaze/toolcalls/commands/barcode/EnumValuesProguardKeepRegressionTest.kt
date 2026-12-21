package xyz.block.trailblaze.toolcalls.commands.barcode

import com.google.zxing.ResultMetadataType
import java.io.File
import java.util.EnumMap
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Guards enum `values()` / `valueOf()` against ProGuard shrinking in the released JAR.
 *
 * ZXing stores each decode result's metadata in `new EnumMap<>(ResultMetadataType.class)`, and
 * `EnumMap` reads the enum's constants through a reflective call to `values()`. A shrink that
 * deletes `values()` leaves `getEnumConstants()` null, so the map's first `put` throws
 * "Cannot read the array length because this.keyUniverse is null" and every host-side
 * `readBarcodeFromScreen` (every iOS read) fails. Unit tests run against intact dependencies, so
 * the release-only contract is the ProGuard ruleset itself, as in [ImageIoProguardKeepRegressionTest].
 */
class EnumValuesProguardKeepRegressionTest {

  @Test
  fun `ProGuard rules keep every enum's values and valueOf`() {
    val rules = activeRules(locateProguardRules().readText())

    assertTrue(
      ENUM_KEEP.containsMatchIn(rules),
      "Missing the enum rule `-keepclassmembers enum * { public static **[] values(); " +
        "public static ** valueOf(java.lang.String); }`. Without it, the released JAR loses " +
        "`values()` on library enums, EnumMap/EnumSet over them throw, and every host-side " +
        "readBarcodeFromScreen fails with \"this.keyUniverse is null\".",
    )
  }

  @Test
  fun `the EnumMap ZXing builds works when values is intact`() {
    // What the released JAR must reproduce: a non-null constant list, so the map can be written.
    assertNotNull(ResultMetadataType::class.java.enumConstants)
    EnumMap<ResultMetadataType, Any>(ResultMetadataType::class.java)[ResultMetadataType.ORIENTATION] = 0
  }

  @Test
  fun `keep detector ignores commented and incomplete rules`() {
    val keep = """
      -keepclassmembers enum * {
          public static **[] values();
          public static ** valueOf(java.lang.String);
      }
    """.trimIndent()

    assertTrue(ENUM_KEEP.containsMatchIn(activeRules(keep)))
    assertFalse(ENUM_KEEP.containsMatchIn(activeRules(keep.lines().joinToString("\n") { "# $it" })))
    assertFalse(
      ENUM_KEEP.containsMatchIn(
        activeRules("-keepclassmembers enum * {\n    public static ** valueOf(java.lang.String);\n}"),
      ),
    )
  }

  private fun locateProguardRules(): File {
    val repoRelativePath = "trailblaze-desktop/proguard-rules.pro"
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      val candidate = File(dir, repoRelativePath)
      if (candidate.isFile) return candidate
      dir = dir.parentFile
    }
    fail("Could not locate $repoRelativePath by walking up from ${System.getProperty("user.dir")}.")
  }

  private companion object {
    val ENUM_KEEP = Regex(
      """-keepclassmembers\s+enum\s+\*\s*\{[^}]*public\s+static\s+\*\*\[]\s+values\(\);""" +
        """[^}]*public\s+static\s+\*\*\s+valueOf\(java\.lang\.String\);[^}]*}""",
    )

    fun activeRules(rulesText: String): String =
      rulesText.lineSequence().filterNot { it.trimStart().startsWith("#") }.joinToString("\n")
  }
}
