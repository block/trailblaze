package xyz.block.trailblaze.scripting

import kotlinx.serialization.json.Json
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.security.DigestOutputStream
import java.security.MessageDigest

internal object ToolComparisonFingerprint {
  private val json = Json { ignoreUnknownKeys = true }
  private data class Input(val identity: String, val file: File?)

  fun compute(metafile: File, wrapper: File, checkoutRoot: File, sdkDir: File?, stdioStub: File): String {
    val inputs = json.decodeFromString<ScriptedToolImportAnalyzer.EsbuildMetafile>(metafile.readText()).inputs
    if (wrapper.name !in inputs) throw IOException("esbuild metafile is missing the tool entry point")

    val scriptDir = wrapper.parentFile.canonicalFile.toPath()
    val checkout = checkoutRoot.canonicalFile.toPath()
    val sdk = sdkDir
      ?.let { if (it.name == "src" && File(it, "in-process.ts").isFile) it.parentFile else it }
      ?.canonicalFile
      ?.toPath()
    val stdio = stdioStub.canonicalFile.toPath()
    fun identity(input: Path): String {
      return when {
        input == stdio -> "stdio"
        sdk != null && input.startsWith(sdk) -> "sdk/${sdk.relativize(input)}"
        input.startsWith(checkout) -> "workspace/${scriptDir.relativize(input)}"
        else -> "external/$input"
      }
    }

    val resolved = (inputs.keys - wrapper.name).associateWith { path ->
      if (path.startsWith("<data:") && path.endsWith('>')) {
        Input(path, null)
      } else {
        val (file, suffix) = resolveInput(scriptDir, path)
        Input(identity(file) + suffix, file.toFile())
      }
    }
    val digest = MessageDigest.getInstance("SHA-256")
    DataOutputStream(DigestOutputStream(OutputStream.nullOutputStream(), digest)).use { stream ->
      stream.writeInt(resolved.size)
      for ((path, source) in resolved.entries.sortedBy { it.value.identity }) {
        val input = inputs.getValue(path)
        val bytes = source.file?.readBytes() ?: ByteArray(0)
        stream.writeString(source.identity)
        stream.writeString(input.format.orEmpty())
        stream.writeInt(bytes.size)
        stream.write(bytes)
        stream.writeInt(input.imports.size)
        for (dependency in input.imports) {
          val external = dependency.external == true
          stream.writeBoolean(external)
          stream.writeString(dependency.kind.orEmpty())
          stream.writeString(if (external) dependency.path else resolved.getValue(dependency.path).identity)
        }
      }
    }
    return digest.digest().toHexString()
  }

  private fun resolveInput(dir: Path, path: String): Pair<Path, String> {
    val full = try {
      dir.resolve(path).normalize()
    } catch (_: InvalidPathException) {
      null
    }
    if (full != null && Files.isRegularFile(full)) return full.toRealPath() to ""
    // esbuild appends import suffixes such as ?raw to the metafile key, outside the on-disk filename.
    for (index in path.indices.reversed()) {
      if (path[index] != '?' && path[index] != '#') continue
      val candidate = try {
        dir.resolve(path.substring(0, index)).normalize()
      } catch (_: InvalidPathException) {
        continue
      }
      if (Files.isRegularFile(candidate)) return candidate.toRealPath() to path.substring(index)
    }
    throw IOException("esbuild input is missing or unreadable: $path")
  }

  private fun DataOutputStream.writeString(value: String) {
    val bytes = value.toByteArray()
    writeInt(bytes.size)
    write(bytes)
  }
}
