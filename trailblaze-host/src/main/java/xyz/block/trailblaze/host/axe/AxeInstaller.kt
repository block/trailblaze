package xyz.block.trailblaze.host.axe

import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Installs the AXe release [AxePin] names by running the `install-axe.sh` bundled beside it, the
 * same script CI runs: AXe's own release archive, checked against the pinned sha256, signed, put in
 * a folder of its own per version, under a per-version lock. AXe stays a separately installed
 * program; nothing here bundles or changes it.
 */
object AxeInstaller {

  /** What an install left: the installed `axe`, or the installer's own error. */
  data class Outcome(val axe: File?, val error: String?)

  /**
   * Past every deadline the script sets for itself (the lock wait, the download, codesign), so it
   * only fires for an install that hangs somewhere the script can't bound.
   */
  private const val INSTALL_MAX_SECONDS = 600L

  /** Installs started in this JVM, so a test can check what never starts one. */
  private val started = AtomicInteger()

  internal fun installsStarted(): Int = started.get()

  /**
   * Runs the installer for [AxePin.version]. [streamProgress] shows its progress on this process's
   * stderr, for `trailblaze axe install`; otherwise it is captured and its last lines become
   * [Outcome.error] when it fails.
   */
  fun installPinned(streamProgress: Boolean = false): Outcome {
    started.incrementAndGet()
    val body = AxePin::class.java.getResourceAsStream(AxePin.INSTALLER_RESOURCE)?.use { it.readBytes() }
      ?: return Outcome(null, "install-axe.sh is missing from this build")
    val script = File.createTempFile("install-axe", ".sh")
    try {
      script.writeBytes(body)
      val command = listOf(
        "bash",
        script.path,
        AxePin.version,
        AxePin.url,
        AxePin.sha256,
        AxePin.installRoot().path,
      )
      return runInstaller(command, streamProgress)
    } finally {
      script.delete()
    }
  }

  /**
   * Runs [command], an installer that prints the installed `axe` as its last stdout line and its
   * progress and errors on stderr. A failure's last stderr lines become [Outcome.error].
   */
  internal fun runInstaller(
    command: List<String>,
    streamProgress: Boolean = false,
    maxSeconds: Long = INSTALL_MAX_SECONDS,
  ): Outcome {
    val out = File.createTempFile("install-axe", ".out")
    val err = File.createTempFile("install-axe", ".err")
    try {
      val builder = ProcessBuilder(command)
      builder.redirectOutput(out).redirectError(if (streamProgress) ProcessBuilder.Redirect.INHERIT else ProcessBuilder.Redirect.to(err))
      val process = builder.start()
      if (!process.waitFor(maxSeconds, TimeUnit.SECONDS)) {
        process.destroyForcibly()
        return Outcome(null, "the AXe installer was still running after ${maxSeconds}s")
      }
      if (process.exitValue() != 0) {
        val why = err.readLines().map { it.trim() }.filter { it.isNotEmpty() }.takeLast(3).joinToString(" ")
        return Outcome(null, why.ifEmpty { "the AXe installer exited ${process.exitValue()}" })
      }
      val axe = out.readLines().lastOrNull { it.isNotBlank() }?.trim()?.let(::File)
        ?: return Outcome(null, "the AXe installer named no axe")
      return Outcome(axe, null)
    } catch (e: Exception) {
      return Outcome(null, "the AXe installer could not run: ${e.message}")
    } finally {
      out.delete()
      err.delete()
    }
  }
}
