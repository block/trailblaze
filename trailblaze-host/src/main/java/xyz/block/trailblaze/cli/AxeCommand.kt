package xyz.block.trailblaze.cli

import picocli.CommandLine
import picocli.CommandLine.Command
import xyz.block.trailblaze.host.axe.AxeInstaller
import java.util.concurrent.Callable
import xyz.block.trailblaze.host.axe.AxePin
import xyz.block.trailblaze.util.Console

@Command(
  name = "axe",
  mixinStandardHelpOptions = true,
  description = ["Install the AXe version the iOS AXe driver is tested on"],
  subcommands = [AxeInstallCommand::class],
)
class AxeCommand : Callable<Int> {
  override fun call(): Int {
    CommandLine(this).usage(System.out)
    return TrailblazeExitCode.SUCCESS.code
  }
}

/**
 * Installs the AXe release [AxePin] names, from AXe's own GitHub release, into a folder of its own
 * under `~/.trailblaze/tools/axe/`, where the driver looks first. The daemon does the same by itself
 * at the first connect that finds AXe missing or too old; this installs it ahead of time.
 *
 * Runs the `install-axe.sh` bundled beside [AxePin] through [AxeInstaller], the same script CI runs,
 * so a laptop and an agent install AXe the same way.
 */
@Command(
  name = "install",
  mixinStandardHelpOptions = true,
  description = [
    "Download the pinned AXe from its GitHub release, check its checksum, and install it under " +
      "~/.trailblaze/tools/axe/ for the iOS AXe driver. Already installed: does nothing.",
  ],
)
class AxeInstallCommand : Callable<Int> {
  override fun call(): Int {
    val outcome = AxeInstaller.installPinned(streamProgress = true)
    outcome.error?.let {
      Console.error(it)
      return TrailblazeExitCode.INFRA_FAILED.code
    }
    println(outcome.axe?.path)
    Console.info("Restart the daemon so it uses this AXe: trailblaze --stop")
    return TrailblazeExitCode.SUCCESS.code
  }
}
