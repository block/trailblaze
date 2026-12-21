package xyz.block.trailblaze.scripting

import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlinx.serialization.json.Json
import org.junit.Assume.assumeNoException
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import xyz.block.trailblaze.scripting.ScriptedToolImportAnalyzer.EsbuildImport
import xyz.block.trailblaze.scripting.ScriptedToolImportAnalyzer.EsbuildInput
import xyz.block.trailblaze.scripting.ScriptedToolImportAnalyzer.EsbuildMetafile

class ToolComparisonFingerprintTest {
  @get:Rule val temp = TemporaryFolder()

  @Test
  fun `stdio stubs compare by content through a symlinked ancestor`() {
    val base = temp.newFolder("base")
    val current = temp.newFolder("current")
    val physical = temp.newFolder("physical")
    val alias = File(temp.root, "alias")
    try {
      Files.createSymbolicLink(alias.toPath(), physical.toPath())
    } catch (exception: IOException) {
      assumeNoException(exception)
    } catch (exception: UnsupportedOperationException) {
      assumeNoException(exception)
    }
    val baseStub = write(File(alias, "base/stdio.ts"), "export const transport = 'stdio'")
    val currentStub = write(File(alias, "current/stdio.ts"), "export const transport = 'stdio'")

    val baseKey = fingerprint(base, baseStub, baseStub, suffix = "?raw")
    assertEquals(baseKey, fingerprint(current, currentStub, currentStub, suffix = "?raw"))
    currentStub.writeText("export const transport = 'changed'")
    assertNotEquals(baseKey, fingerprint(current, currentStub, currentStub, suffix = "?raw"))
  }

  @Test
  fun `source SDK package dependencies keep the same identity across checkout roots`() {
    val base = temp.newFolder("base")
    val current = temp.newFolder("current")
    val stdio = temp.newFile("stdio.ts")
    val sdkSource = File(current, "sdk/src")
    write(File(sdkSource, "in-process.ts"), "export { value } from 'fixture'")
    val dependency =
      write(File(current, "sdk/node_modules/fixture/index.js"), "export const value = 1")

    val baseKey = fingerprint(base, stdio, dependency, sdkSource)
    assertEquals(baseKey, fingerprint(current, stdio, dependency, sdkSource))
    dependency.writeText("export const value = 2")
    assertNotEquals(baseKey, fingerprint(current, stdio, dependency, sdkSource))
  }

  private fun fingerprint(
    checkout: File,
    stdio: File,
    input: File,
    sdkSource: File? = null,
    suffix: String = "",
  ): String {
    val wrapper = write(File(checkout, "tools/wrapper.ts"), "import './tool'")
    val tool = write(File(wrapper.parentFile, "tool.ts"), "export function tool() {}")
    val inputKey = input.absolutePath + suffix
    val manifest =
      EsbuildMetafile(
        mapOf(
          wrapper.name to EsbuildInput(imports = listOf(EsbuildImport(tool.name))),
          tool.name to EsbuildInput(imports = listOf(EsbuildImport(inputKey))),
          inputKey to EsbuildInput(),
        )
      )
    val metafile = temp.newFile().apply { writeText(Json.encodeToString(manifest)) }
    return ToolComparisonFingerprint.compute(metafile, wrapper, checkout, sdkSource, stdio)
  }

  private fun write(file: File, text: String): File =
    file.apply {
      parentFile.mkdirs()
      writeText(text)
    }
}
