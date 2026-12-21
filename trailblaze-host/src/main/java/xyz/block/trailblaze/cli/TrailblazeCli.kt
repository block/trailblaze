package xyz.block.trailblaze.cli

import picocli.CommandLine
import picocli.CommandLine.Command
import picocli.CommandLine.IVersionProvider
import xyz.block.trailblaze.TrailblazeVersion
import xyz.block.trailblaze.cli.inprocess.InProcessCommand
import xyz.block.trailblaze.config.project.TrailblazeWorkspaceConfigBootstrap
import xyz.block.trailblaze.desktop.TrailblazeDesktopAppConfig
import xyz.block.trailblaze.devices.TrailblazeDevicePort
import xyz.block.trailblaze.host.WorkspaceCompileBootstrap
import xyz.block.trailblaze.logs.server.endpoints.CliExecRequest
import xyz.block.trailblaze.logs.server.endpoints.CliExecResponse
import xyz.block.trailblaze.logs.server.endpoints.CliExecStream
import xyz.block.trailblaze.model.TrailblazeHostAppTarget
import xyz.block.trailblaze.ui.TrailblazeDesktopApp
import xyz.block.trailblaze.ui.TrailblazeDesktopUtil
import xyz.block.trailblaze.ui.TrailblazePortManager
import xyz.block.trailblaze.util.Console
import kotlinx.coroutines.CancellationException
import java.util.concurrent.Callable
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

/** CLI output divider width. */
private const val DIVIDER_WIDTH = 60

/** Section divider for major boundaries (start/end of a trail run). */
internal val SECTION_DIVIDER = "=".repeat(DIVIDER_WIDTH)

/** Item divider for minor boundaries (between trail files in a batch). */
internal val ITEM_DIVIDER = "-".repeat(DIVIDER_WIDTH)

/** Max time to wait for all selector-based tool logs to arrive before generating a recording. */
internal const val RECORDING_LOG_STABILITY_MAX_WAIT_MS = 120_000L

/** Poll interval when waiting for selector-based tool logs. */
internal const val RECORDING_LOG_STABILITY_POLL_MS = 2_000L

/**
 * Shared CLI infrastructure for Trailblaze desktop applications.
 *
 * Both open source and internal versions use this shared CLI with their
 * specific [TrailblazeDesktopApp] implementation.
 *
 * Usage:
 *   trailblaze                     - Show help
 *   trailblaze --stop              - Stop the daemon
 *   trailblaze app                 - Open Trail Runner
 *   trailblaze app start           - Start the daemon
 *   trailblaze config target myapp                                 - Set target app
 *   trailblaze app --stop          - Stop the daemon
 *   trailblaze app --status        - Check daemon status
 *   trailblaze run <file>          - Run a .trail.yaml file
 *   trailblaze step "description"  - Run one step via the built-in AI agent (requires an LLM)
 *   trailblaze ask "question"      - Ask the built-in agent about what's on screen (requires an LLM)
 *   trailblaze session end         - End the CLI session
 *   trailblaze mcp                 - Start MCP server (STDIO transport)
 *   trailblaze report              - Generate HTML report for all sessions
 *   trailblaze device               - List connected devices
 *   trailblaze show                - Open the multi-device live grid (/devices/all) in your default browser
 *   TRAILBLAZE_PORT=31900 trailblaze - Launch on a custom port (allows multiple instances)
 *   trailblaze --help              - Show all commands and options
 */
object TrailblazeCli {

  /**
   * Main entry point for the CLI.
   *
   * @param args Command line arguments
   * @param appProvider Factory function to create the app instance
   * @param configProvider Factory function to get the config (for CLI commands that need it before app creation)
   */
  /**
   * Providers captured by [run] and reused by [executeForDaemon] when the daemon
   * is asked to run a CLI subcommand in-process via the `/cli/exec` fast path.
   */
  @Volatile private var appProviderRef: (() -> TrailblazeDesktopApp)? = null
  @Volatile private var configProviderRef: (() -> TrailblazeDesktopAppConfig)? = null

  /**
   * One-shot guard for the daemon-init workspace compile bootstrap. Set on the first
   * `appProvider()` call so that subsequent CLI subcommands forwarded to the same JVM
   * (e.g., via the `/cli/exec` IPC fast path) skip the hash walk entirely. Edits to
   * trailmap manifests while the daemon is running are out of scope per #2556 — the user
   * restarts the daemon after manifest changes, just like any other config edit.
   */
  private val bootstrapHasRun = AtomicBoolean(false)

  /**
   * Builds the subcommands contributed by the distribution, registered alongside the
   * annotation-declared set. Captured by [run] so [executeForDaemon] builds the same command tree
   * the JVM-spawn path does.
   *
   * A FACTORY rather than a list. picocli reads a command instance's field values at model-build
   * time and treats them as that model's defaults, so registering one instance in more than one
   * CommandLine — which the daemon path does, once per request — would carry a flag parsed in one
   * request into the next as its default. A fresh instance per CommandLine cannot.
   */
  @Volatile private var extraSubcommandsRef: () -> List<Any> = ::emptyList

  /** Builds the distribution's additions to `loop`, a factory for the reason [extraSubcommandsRef] is. */
  @Volatile private var loopExtensionsRef: () -> List<LoopExtension> = ::emptyList

  fun run(
    args: Array<String>,
    appProvider: () -> TrailblazeDesktopApp,
    configProvider: () -> TrailblazeDesktopAppConfig,
    extraSubcommands: () -> List<Any> = ::emptyList,
    windowsSupported: Boolean = true,
    loopExtensions: () -> List<LoopExtension> = ::emptyList,
  ) {
    // Every Trailblaze process is a macOS agent app (LSUIElement). Read at AWT initialization,
    // so it must be set before ANY code path loads an AWT class: a CLI command or daemon that
    // touches AWT would otherwise initialize as a regular GUI app, which macOS activates —
    // stealing keyboard focus from whatever the user is typing.
    System.setProperty(TrailblazeDesktopUtil.AWT_AGENT_APP_PROPERTY, "true")

    // Fail fast on Intel macOS / Windows with a clear "platform unsupported"
    // message — runs before any code path could touch a native library the JAR
    // leaves out for those hosts and fail with a cryptic load error instead.
    TrailblazeDesktopUtil.assertSupportedPlatform(windowsSupported)

    // Install the workspace-config-dir resolver into the model-level holder so the
    // default `platformConfigResourceSource()` layers workspace-on-disk over the
    // classpath. Must run before any discovery — `WorkspaceCompileBootstrap` below
    // triggers trailmap discovery on first appProvider() call.
    TrailblazeWorkspaceConfigBootstrap.ensureInstalled()

    // Install thread-local stdout/stderr capture BEFORE any code references
    // `System.out` — Console.jvm.kt caches it into a field at class init time,
    // so the capture has to be in place before the first Console.log call.
    CliOutCapture.install()

    TrailblazeDesktopUtil.markCacheDirectory()

    // Wrap appProvider so a workspace-trailmap rebundle runs before the first
    // TrailblazeDesktopApp instance is constructed. Constructor-time field initializers
    // (notably the desktop app's eager `desktopYamlRunner = DesktopYamlRunner(...)`)
    // force the lazy `availableAppTargets`, which calls `AppTargetDiscovery.discover()`
    // — so any post-construction hook is too late to keep workspace trailmap edits visible
    // on the first discovery pass. The [bootstrapHasRun] guard memoizes the bootstrap
    // for the JVM lifetime so subsequent `appProvider()` calls (e.g. forwarded CLI
    // subcommands hitting the daemon-IPC fast path) don't repeat the hash walk.
    val bootstrappedAppProvider: () -> TrailblazeDesktopApp = {
      if (bootstrapHasRun.compareAndSet(false, true)) {
        WorkspaceCompileBootstrap.bootstrapOrExit()
      }
      appProvider()
    }
    appProviderRef = bootstrappedAppProvider
    configProviderRef = configProvider
    extraSubcommandsRef = extraSubcommands
    loopExtensionsRef = loopExtensions

    // Capture argv so any CliMcpClient created downstream sends it as
    // `X-Trailblaze-Origin`. The daemon surfaces this in the device-busy
    // error so users see which command is currently driving the device.
    CliMcpClient.captureOrigin(args)

    // Suppress SLF4J "multiple providers" warnings on stderr.
    // Must be set before any SLF4J class is loaded.
    System.setProperty("slf4j.internal.verbosity", "ERROR")

    // Install Java-level System.out/err log capture as early as possible so
    // Console.log() output is saved regardless of how Trailblaze was launched
    // (IDE, JAR, shell script, etc.).
    //
    // Skip for STDIO MCP mode: stdout must be a pristine JSON-RPC stream.
    // The DesktopLogFileWriter tee would wrap stdout and leak non-JSON output
    // (its own "Logging to ..." message) before Console.useStdErr() runs.
    val isStdioMode = args.contains("mcp") && !args.contains("--http")
    val isDescribeCommands = args.contains("--describe-commands")
    if (!isStdioMode && !isDescribeCommands) {
      val httpPort = resolvePortFromArgs()
      DesktopLogFileWriter.install(httpPort = httpPort)
    }

    val cli = TrailblazeCliCommand(bootstrappedAppProvider, configProvider)
    val commandLine = CommandLine(cli).setCaseInsensitiveEnumValuesAllowed(true)
    registerExtraSubcommands(commandLine)
    installTrailblazeExceptionHandlers(commandLine)
    installPerToolHelpExecutionStrategy(commandLine)

    // Replace the default flat command list with grouped sections. The `--all` flag is
    // pre-scanned here (rather than read from the parsed `cli.showAll` field) because
    // help rendering happens during `commandLine.execute()` *before* picocli has bound
    // option values back onto the command instance — by the time the flag would be
    // readable from the field, the renderer has already run.
    commandLine.helpSectionMap[CommandLine.Model.UsageMessageSpec.SECTION_KEY_COMMAND_LIST] =
      GroupedCommandListRenderer(showHidden = args.contains("--all"))

    // Support `sq` CLI integration: output JSON describing subcommands and exit.
    // Must stay above anything that could trigger AdbPathResolver.ADB_COMMAND (lazy),
    // since its `Console.log` output would leak onto stdout before Console.useStdErr()
    // runs in --direct STDIO mode.
    if (args.contains("--describe-commands")) {
      println(commandLine.describeCommands())
      return
    }

    val exitCode = commandLine.execute(*args)
    if (exitCode != 0) {
      exitProcess(exitCode)
    }
  }

  /**
   * Adds the distribution's own subcommands to [commandLine].
   *
   * The annotation-declared set in [TrailblazeCliCommand] can only name classes this module can see,
   * so a command that depends on anything a distribution adds downstream has nowhere to be declared.
   * Registering instances keeps that command out of this module while leaving it indistinguishable
   * from a declared one to picocli: same parsing, same `--help`, same exception handlers.
   *
   * They land in the `Other:` tail of [GroupedCommandListRenderer] rather than a named group, since
   * the groups describe the shared surface and a distribution's commands are not part of it.
   *
   * The distribution's [LoopExtension]s join `loop` as mixins, so their options parse as the loop's.
   */
  internal fun registerExtraSubcommands(commandLine: CommandLine) {
    extraSubcommandsRef().forEach { commandLine.addSubcommand(it) }
    commandLine.subcommands["loop"]?.let { loop ->
      loopExtensionsRef().forEachIndexed { i, extension -> loop.addMixin("loopExtension$i", extension) }
    }
  }

  /**
   * Lightweight pre-scan to resolve the HTTP port before picocli runs.
   *
   * Precedence: `TRAILBLAZE_PORT` env var → default.
   */
  private fun resolvePortFromArgs(): Int {
    return System.getenv(TrailblazePortManager.HTTP_PORT_ENV_VAR)?.toIntOrNull()
      ?: TrailblazeDevicePort.TRAILBLAZE_DEFAULT_HTTP_PORT
  }

  /**
   * Subcommands safe to run in-process on the daemon via `/cli/exec`. The rest
   * of the set must keep going through the existing JVM path because they either
   * directly touch desktop UI state (`app`), call `kotlin.system.exitProcess`
   * inside their `call()` (would kill the daemon), or need the caller's cwd/env
   * (`run` with relative paths).
   *
   * `snapshot` and `ask` are thin wrappers over MCP tool calls with no env-var
   * reads, so running them in-process is a pure win: we skip the JVM cold
   * start and hit the local MCP bridge over loopback HTTP.
   *
   * `config` is forwarded for correctness, not speed: the daemon owns the
   * canonical in-memory `appConfig` and auto-persists it on every mutation, so
   * a CLI that writes the settings file directly would be silently overwritten
   * by the daemon's next state save. Forwarding routes the write through the
   * daemon's [TrailblazeSettingsRepo] (via [DaemonSettingsBridge]), keeping the
   * daemon and the file in sync. Show paths (`config`, `config show`) bail out
   * of `exitProcess` when running forwarded — see [ConfigCommand].
   *
   * `tool` is forwarded for the same shape-reason as `snapshot`: it makes a
   * single MCP `step` call with a tool YAML and prints the agent-formatted
   * result. The "device/session state" worry that originally excluded it doesn't
   * apply — `tool` reuses the same `cliReusableWithDevice` infrastructure
   * `snapshot` does, and the session reuse via `connectReusable` works
   * identically over a loopback recursive call. Forwarding closes the
   * `tool --yaml` failure mode where the JVM-spawn fallback would conflict
   * with the running daemon and bail out with `failed to connect to Trailblaze
   * daemon after starting it`. (FTUX validators caught this on web; bare
   * `tool web_navigate` happened to work because the JVM-side resolution
   * landed differently — the --yaml form did not.)
   *
   * `selector` (`suggest` / `match`) only reads session logs, in about 10ms a call — JVM
   * startup is nearly all of its cost, and it is called in loops. It resolves the log paths
   * it's given against [CliCallerContext.callerCwd], not the daemon's cwd.
   *
   * Some heavier commands (`step`, `verify`) are not on this list — they take
   * longer than the cold-start savings would buy, and their AI-loop state
   * (multi-turn LLM calls, streaming progress) is messier to reason about
   * under in-process execution. They keep using the JVM-spawn path until we
   * have a clearer reason to pull them in.
   *
   * The bash shim's `/cli/exec` replay (`ipc_try_forward` in `scripts/trailblaze`)
   * decodes stdout/stderr as NUL-delimited fields rather than through command
   * substitution, preserving trailing newlines and partial-line output byte-for-byte.
   */
  private val FORWARDABLE_SUBCOMMANDS = setOf("snapshot", "ask", "config", "tool", "selector")

  internal fun readsCallerStdin(args: List<String>): Boolean =
    args.firstOrNull() == "tool" &&
      args.withIndex().any { (i, arg) ->
        arg == "--yaml=$STDIN_YAML" || (arg == "--yaml" && args.getOrNull(i + 1) == STDIN_YAML)
      }

  /**
   * Serializes in-process CLI executions on the daemon. The thread-local
   * capture in [CliOutCapture] is per-thread, but commands still share picocli's
   * cached `AppCommand.parent` state on the root [TrailblazeCliCommand], so
   * running two at once against the same root would race on initialization.
   * Sequential execution is correct and sufficient for the expected load
   * (interactive shell + occasional scripts).
   */
  private val execLock = Any()

  /**
   * What a [TrailblazeCliCommand] reads its app, config, and app targets from.
   *
   * [run] captures a set from the distribution's factories. A running daemon should not use those
   * for the commands forwarded to it: its `configProvider` is a factory, so every forwarded
   * `config show` built a whole new config and ran full app-target discovery — six seconds for a
   * listing the daemon already held. [daemonProviders] builds the set the daemon passes instead.
   */
  class CliProviders(
    val appProvider: () -> TrailblazeDesktopApp,
    val configProvider: () -> TrailblazeDesktopAppConfig,
    /**
     * Null means "read them off the command's own config" — see
     * [TrailblazeCliCommand.appTargetsProvider]. Not a `{ configProvider().availableAppTargets }`
     * default, which would build a second config and run discovery a second time.
     */
    val appTargetsProvider: (() -> Set<TrailblazeHostAppTarget>)? = null,
  )

  /**
   * The providers a running daemon lends to forwarded subcommands: the app provider [run]
   * captured, and the daemon's own [config] and live [appTargets] in place of the factories.
   * `null` when [run] never captured an app provider, which [executeForDaemon] reports the same
   * way it always has.
   */
  fun daemonProviders(
    config: TrailblazeDesktopAppConfig,
    appTargets: () -> Set<TrailblazeHostAppTarget>,
  ): CliProviders? = appProviderRef?.let { appProvider ->
    CliProviders(appProvider = appProvider, configProvider = { config }, appTargetsProvider = appTargets)
  }

  private fun capturedProviders(): CliProviders? {
    val appProvider = appProviderRef ?: return null
    val configProvider = configProviderRef ?: return null
    return CliProviders(appProvider, configProvider)
  }

  /**
   * Entry point for the `/cli/exec` daemon endpoint. Runs [args] through a
   * fresh picocli [TrailblazeCliCommand] with stdout/stderr captured per-thread
   * and returns the captured output plus exit code. Returns `forwarded=false`
   * when the subcommand isn't in [FORWARDABLE_SUBCOMMANDS] so the CLI shim can
   * fall back to its normal JVM path.
   *
   * @param providers what the command reads; the daemon passes [daemonProviders]. Defaults to the
   *   set [run] captured.
   * @param servingPort the port of the daemon running the command, so a connection back to it skips
   *   asking the daemon about itself over HTTP. Null runs those checks as a separate process would.
   */
  fun executeForDaemon(
    request: CliExecRequest,
    providers: CliProviders? = null,
    traceFileFor: ((sessionId: String) -> java.io.File)? = null,
    servingPort: Int? = null,
  ): CliExecResponse {
    val args = request.args
    val first = args.firstOrNull()
    // `--yaml -` means the caller's standard input, which never reaches the daemon. Current shims
    // inline it before forwarding; declining here sends an older shim to the JVM path, which reads it.
    if (first == null || first !in FORWARDABLE_SUBCOMMANDS || readsCallerStdin(args)) {
      return CliExecResponse(stdout = "", stderr = "", exitCode = 0, forwarded = false)
    }

    // In-process forwarded subcommands also need the origin captured so any
    // MCP self-connection from inside the daemon JVM tags its session with
    // the right argv (e.g. `snapshot -d android`).
    CliMcpClient.captureOrigin(args.toTypedArray())

    val resolvedProviders = providers ?: capturedProviders()
    if (resolvedProviders == null) {
      return CliExecResponse(
        stdout = "",
        stderr = "cli/exec: daemon missing providers (run() not called)\n",
        exitCode = 1,
        forwarded = true,
      )
    }

    // One recording for both streams, so the caller can replay them in the order the command
    // wrote them rather than all of one and then all of the other.
    val transcript = CliOutputTranscript(MAX_CAPTURE_BYTES)

    val callerCwd = request.cwd?.takeIf { it.isNotBlank() }?.let {
      try {
        java.nio.file.Paths.get(it)
      } catch (_: java.nio.file.InvalidPathException) {
        null
      }
    }

    val exitCode = synchronized(execLock) {
      CliCommandTrace.record(
        name = first,
        // No arguments: they carry typed text and selectors, and the tool span inside names the tool.
        args = emptyMap(),
        level = CliCommandTrace.levelFor(request.env?.get(CliCommandTrace.TRACE_LEVEL_ENV)) { warning ->
          transcript.sink(CliExecStream.STDERR).write("$warning\n".toByteArray())
        },
        traceFileFor = traceFileFor,
      ) {
      // Pin the caller's cwd as a thread-local so any picocli command that walks
      // relative paths (e.g. waypoint --target's workspace-anchor lookup) anchors at
      // the user's shell directory rather than the daemon's launch directory. Null
      // cwd is fine — `CliCallerContext.callerCwd()` falls back to `Paths.get("")`
      // which preserves the prior daemon-cwd behavior for older shims.
      //
      // Same shape for env vars: `withCallerEnv` pins TRAILBLAZE_DEVICE (and any
      // future CLI-relevant vars the shim forwards) so device-resolution helpers
      // see the user's shell env rather than the daemon's stale captured env.
      // Without this, `eval $(trailblaze device connect <id>)` followed by a
      // forwarded subcommand (`snapshot`, `ask`, `config`) silently ignored the
      // shell pin — the bug that made `trailblaze snapshot` fail with "multiple
      // devices connected" right after the user did exactly what the error's own
      // hint told them to do. Null env is fine; `callerEnv` falls back to
      // `System.getenv` which is the prior behavior for shims that don't forward.
      CliCallerContext.withCallerEnv(request.env) {
        CliCallerContext.withCallerCwd(callerCwd) {
        CliCallerContext.withServingPort(servingPort) {
        CliCallerContext.withServedTargets(resolvedProviders.appTargetsProvider) {
        CliOutCapture.withCapture(
          transcript.sink(CliExecStream.STDOUT),
          transcript.sink(CliExecStream.STDERR),
        ) {
        // A forwarded command that goes quiet (every non-`--verbose` one) must silence only its
        // own output. Process-wide quiet mode would drop every other daemon thread's Console.log
        // — MCP sessions, trail runs — before the log-file tee sees it, for as long as it runs.
        Console.withThreadScopedQuietMode {
          val cli = TrailblazeCliCommand(
            resolvedProviders.appProvider,
            resolvedProviders.configProvider,
            resolvedProviders.appTargetsProvider,
          )
          val commandLine = CommandLine(cli).setCaseInsensitiveEnumValuesAllowed(true)
          // Same tree as the JVM-spawn path. No distribution command is in
          // FORWARDABLE_SUBCOMMANDS today, so this registration is currently unreachable — it is
          // here so adding one to that set doesn't silently produce "Unmatched argument" on the
          // daemon fast path only.
          registerExtraSubcommands(commandLine)
          installTrailblazeExceptionHandlers(commandLine)
          // `tool` is in FORWARDABLE_SUBCOMMANDS, so this branch DOES see
          // `tool <name> --help` invocations — installing the per-tool help
          // execution strategy here keeps the daemon `/cli/exec` fast path on
          // identical wiring to the JVM-spawn path. Without this, a forwarded
          // `tool tap_on_text --help` would fall through to picocli's default
          // help renderer and miss the per-tool YAML-schema synopsis the
          // JVM-spawn path produces.
          installPerToolHelpExecutionStrategy(commandLine)
          commandLine.helpSectionMap[CommandLine.Model.UsageMessageSpec.SECTION_KEY_COMMAND_LIST] =
            GroupedCommandListRenderer(showHidden = args.contains("--all"))
          try {
            commandLine.execute(*args.toTypedArray())
          } catch (e: CancellationException) {
            throw e
          } catch (e: Throwable) {
            // Last-line-of-defense for anything the picocli exception handlers
            // didn't catch (they handle parameter + execution exceptions; this
            // catches whatever leaks past the handler chain itself). Always
            // INFRA_FAILED (2) — uncaught at this depth means the daemon JVM
            // hit an unexpected runtime error, not a user-input problem.
            reportCliError(
              verb = "cli/exec",
              reason = describeThrowableForUser(e),
            )
            TrailblazeExitCode.INFRA_FAILED.code
          }
        }
        }
        }
        }
        }
      }
      }
    }

    return CliExecResponse(
      stdout = transcript.textFor(CliExecStream.STDOUT),
      stderr = transcript.textFor(CliExecStream.STDERR),
      exitCode = exitCodeAfterCapture(exitCode, transcript.isTruncated),
      forwarded = true,
      transcript = transcript.chunks(),
    )
  }

  /**
   * A command whose output the daemon cut off at [MAX_CAPTURE_BYTES] did not deliver what it
   * reports: a JSON document or a `--batch` answer file is unusable once the tail is gone. So a
   * success becomes [TrailblazeExitCode.INFRA_FAILED]; a failure keeps its own code.
   */
  internal fun exitCodeAfterCapture(exitCode: Int, truncated: Boolean): Int =
    if (truncated && exitCode == TrailblazeExitCode.SUCCESS.code) TrailblazeExitCode.INFRA_FAILED.code else exitCode

  /**
   * Cap on captured stdout/stderr per forwarded CLI invocation. A pathological
   * `snapshot` on a dense UI tree or a tight error-logging loop shouldn't be
   * able to OOM the daemon by producing megabytes of output.
   *
   * This bounds what is *recorded*, not what is sent. The response carries the same bytes twice
   * — once as ordered `transcript` chunks, and once flattened into `stdout`/`stderr` for shims
   * that predate the transcript — so a run that saturates the cap serializes to roughly twice
   * this, and holds a few multiples of it in heap while the JSON is built (the recorded
   * segments, the per-stream joins, and the chunk list). Both numbers are still small against a
   * daemon heap, which is why the cap buys headroom rather than tracking the wire size exactly.
   * Halving it to make the two match would truncate real output to describe a payload nothing
   * struggles with.
   */
  private const val MAX_CAPTURE_BYTES: Int = 4 * 1024 * 1024 // 4 MiB
}

/** Provides the version string dynamically from [TrailblazeVersion]. */
class TrailblazeVersionProvider : IVersionProvider {
  override fun getVersion(): Array<String> =
    arrayOf("Trailblaze ${TrailblazeVersion.displayVersion}")
}

/**
 * Main Trailblaze CLI command.
 */
@Command(
  name = "trailblaze",
  mixinStandardHelpOptions = true,
  versionProvider = TrailblazeVersionProvider::class,
  description = ["Trailblaze - AI-powered device automation"],
  footer = [
    "Docs: https://block.github.io/trailblaze",
    "Driving Trailblaze from a coding agent? `trailblaze skill` prints or installs the bundled agent skill.",
  ],
  commandListHeading = "%n", // Suppress default "Commands:" — GroupedCommandListRenderer handles it
  subcommands = [
    StepCommand::class,
    AskCommand::class,
    VerifyCommand::class,
    SnapshotCommand::class,
    ToolCommand::class,
    ToolboxCommand::class,
    TrailCommand::class,
    LoopCommand::class,
    UsagesCommand::class,
    SessionCommand::class,
    ReportCommand::class,
    StringsCommand::class,
    SurveyCommand::class,
    ViewerCommand::class,
    ProfileCommand::class,
    OtelCommand::class,
    WaypointCommand::class,
    SelectorCommand::class,
    ResultsCommand::class,
    ConfigCommand::class,
    DeviceCommand::class,
    ShowCommand::class,
    AppCommand::class,
    McpCommand::class,
    CheckCommand::class,
    // Reads an APK and answers whether the in-process (ANDROID_TEST) driver can attach to it, and
    // builds the test APK that drives it. Host-only and device-free on purpose: an adopting team
    // runs both on a machine with no Android SDK. See docs/internal/inprocess-dogfooding-plan.md.
    InProcessCommand::class,
    SkillCommand::class,
    AxeCommand::class,
    CompanionCommand::class,
    // (No standalone `test` subcommand — bun unit tests run as part of `trailblaze
    // check`'s third phase. `trailblaze test` collided with "Trailblaze runs trails"
    // and was deleted in favor of the bundled-in-check flow. If a finer-grained
    // invocation is ever needed, add it as `trailblaze check tests` rather than a
    // top-level command.)
    // Hidden — see DesktopCommand. Resolves by name (`trailblaze desktop snapshot`)
    // but doesn't appear in `--help` or the GroupedCommandListRenderer's groups.
    DesktopCommand::class,
  ]
)
class TrailblazeCliCommand(
  internal val appProvider: () -> TrailblazeDesktopApp,
  configProvider: () -> TrailblazeDesktopAppConfig,
  /**
   * The app targets `config` lists and validates against. A daemon passes its live set, which
   * already holds every target it discovered or had registered, so a forwarded command never runs
   * discovery again. Null reads them off [config] — the same instance the rest of the command
   * uses, because app-target discovery caches per config instance, not per JVM.
   */
  appTargetsProvider: (() -> Set<TrailblazeHostAppTarget>)? = null,
) : Callable<Int> {

  /**
   * The one config this invocation gets. Outside the daemon the caller hands us a real factory
   * (`{ BlockTrailblazeDesktopAppConfig() }`), and each config it builds runs its own app-target
   * discovery, so a command that asked twice paid twice — `config show` reading token statuses
   * off one config and its target listing off another. Lazy, so a command that never needs a
   * config still never builds one.
   */
  private val config: TrailblazeDesktopAppConfig by lazy(configProvider)

  internal val configProvider: () -> TrailblazeDesktopAppConfig = { config }

  internal val appTargetsProvider: () -> Set<TrailblazeHostAppTarget> =
    appTargetsProvider ?: { config.availableAppTargets }

  /**
   * Hidden meta-flag that flips `--help` rendering to include `hidden = true` subcommands
   * (e.g. the Compose desktop driver demo command). Accepted at the top level so users
   * who know the flag exists can run `trailblaze --help --all`; the renderer reads it
   * back via a pre-scan of args (see `Main.runFromCli`). Has no effect when not paired
   * with `--help`.
   */
  @Suppress("unused")
  @CommandLine.Option(
    names = ["--all"],
    hidden = true,
    description = ["Include hidden commands in --help output."],
  )
  internal var showAll: Boolean = false

  @CommandLine.Option(
    names = ["--stop"],
    description = ["Stop the running daemon and exit."],
  )
  internal var stop: Boolean = false

  /**
   * Returns the effective HTTP port.
   *
   * Precedence: saved settings (per-install) → TRAILBLAZE_PORT env var → default (52525)
   */
  fun getEffectivePort(): Int = CliConfigHelper.resolveEffectiveHttpPort()

  /**
   * Returns the effective HTTPS port.
   *
   * Precedence: saved settings (per-install) → TRAILBLAZE_HTTPS_PORT env var → derived
   * from the resolved HTTP port (HTTP + 1).
   */
  fun getEffectiveHttpsPort(): Int = CliConfigHelper.resolveEffectiveHttpsPort()

  /**
   * The port of a daemon that is already running, without the device-allocation-range check.
   *
   * Only for `--stop` and `--status`. A daemon that came up before that check existed is still on
   * its port, and refusing to resolve it would leave no way to shut it down — see
   * [CliConfigHelper.resolveRunningDaemonHttpPortUnchecked].
   */
  fun getRunningDaemonPortUnchecked(): Int = CliConfigHelper.resolveRunningDaemonHttpPortUnchecked()

  /**
   * Whether any port override is active (from env var or saved settings).
   */
  fun hasPortOverride(): Boolean {
    return getEffectivePort() != TrailblazeDevicePort.TRAILBLAZE_DEFAULT_HTTP_PORT ||
        getEffectiveHttpsPort() != TrailblazeDevicePort.TRAILBLAZE_DEFAULT_HTTPS_PORT
  }

  override fun call(): Int {
    if (stop) {
      // Unchecked: a daemon already listening on a device-allocatable port has to remain
      // stoppable, and nothing else can terminate it.
      return shutdownDaemonAndWait(getRunningDaemonPortUnchecked())
    }

    // No subcommand → show help. Use `trailblaze app` to open Trail Runner.
    //
    // Mirror the renderer AND subcommand wiring that `TrailblazeCli.run` and `executeForDaemon`
    // apply to their `CommandLine` instances. Without the renderer, bare `trailblaze` (no args)
    // would render help via the default picocli renderer — losing the grouped-section headings
    // (Drive:, Trail:, Setup:, Built-in agent:) that `--help` already shows. Without the extras,
    // this fresh tree carries only the annotation-declared subcommands, so a distribution's own
    // commands would appear under `--help` but not under the bare invocation the docs point new
    // users at.
    val cl = CommandLine(this).setCaseInsensitiveEnumValuesAllowed(true)
    TrailblazeCli.registerExtraSubcommands(cl)
    cl.helpSectionMap[CommandLine.Model.UsageMessageSpec.SECTION_KEY_COMMAND_LIST] =
      GroupedCommandListRenderer(showHidden = showAll)
    cl.usage(System.out)
    return TrailblazeExitCode.SUCCESS.code
  }

  /**
   * Run the daemon in this process until it is stopped. Used by `trailblaze app start
   * --foreground` (the daemon auto-start spawn) and by the launcher-less IDE fallbacks in
   * [AppCommand].
   */
  internal fun launchDaemonInForeground(): Int {
    // Before the probe: a device's `adb forward` on the configured port answers /ping, so
    // attaching without this check would hide a port no daemon can ever bind.
    TrailblazeDevicePort.requireDaemonPortsOutsideDeviceAllocationRange(
      httpPort = getEffectivePort(),
      httpsPort = getEffectiveHttpsPort(),
    )

    val daemonAlreadyRunning = DaemonClient(port = getEffectivePort()).use { it.isRunningBlocking() }

    // Apply port overrides to settings if any non-default ports are active
    val app = appProvider()
    if (hasPortOverride()) {
      app.applyPortOverrides(httpPort = getEffectivePort(), httpsPort = getEffectiveHttpsPort())
    }

    // When no daemon was running above, this process must own the port — losing the bind race
    // exits instead of leaving a second process that serves nothing.
    app.startTrailblazeDesktopApp(daemonAlreadyRunning = daemonAlreadyRunning)
    return TrailblazeExitCode.SUCCESS.code
  }
}

/**
 * Custom help section renderer that groups subcommands under headings
 * instead of a flat alphabetical list.
 */
internal class GroupedCommandListRenderer(
  /**
   * When `true`, hidden subcommands (those with `@Command(hidden = true)`) are included
   * in the rendered help instead of being filtered out. Wired to the top-level `--all`
   * flag in [TrailblazeCliCommand]. Defaults to `false` so the standard
   * `trailblaze --help` invocation stays clean.
   */
  private val showHidden: Boolean = false,
) : CommandLine.IHelpSectionRenderer {

  private data class Group(val heading: String, val commands: List<String>)

  private val groups = listOf(
    // Order matters. `Drive:` is first because the deterministic primitives are the
    // recommended path — any AI coding agent (Claude Code, Codex, Goose, Cursor, ...)
    // can drive a device by shelling out to these. `Trail:` and `Setup:` follow.
    // `Built-in agent:` is last on purpose: `step`/`ask`/`verify` route through the
    // bundled LLM agent and are slower + less deterministic than the primitives. They
    // exist for users who want to use Trailblaze's own agent end-to-end, but we want
    // the visual hierarchy to point new users at the primitives first. See
    // [BUILT_IN_AGENT_GROUP_NAME] and the LLM-dependency footnote rendered alongside it.
    Group(
      "Drive:",
      listOf("snapshot", "tool", "toolbox"),
    ),
    Group(
      "Trail:",
      listOf("run", "loop", "usages", "session", "report", "strings", "survey", "viewer", "profile", "results", "waypoint", "selector"),
    ),
    Group(
      "Setup:",
      listOf("config", "device", "show", "app", "mcp", "companion", "check", "test", "skill", "axe", "inprocess"),
    ),
    Group(
      BUILT_IN_AGENT_GROUP_NAME,
      listOf("step", "ask", "verify"),
    ),
  )

  companion object {
    /**
     * Heading printed above the `step`/`ask`/`verify` group. Pulled out as a constant so
     * the renderer body and the LLM-dependency footnote agree on the wording, and so tests
     * can assert against the exact string without copy-pasting it.
     */
    internal const val BUILT_IN_AGENT_GROUP_NAME: String = "Built-in agent:"

    /**
     * One-line note rendered immediately under the [BUILT_IN_AGENT_GROUP_NAME] group.
     * Calls out the LLM dependency so users who default to `llm = none` understand why
     * those commands fail before they're set up. Distributions that ship with a managed
     * default provider already configured will see the note as informational rather than
     * blocking — it's the same string in both cases.
     */
    internal const val BUILT_IN_AGENT_LLM_NOTE: String =
      "  These commands require an LLM. Run `trailblaze config llm <provider/model>` to set one up."
  }

  override fun render(help: CommandLine.Help): String {
    // Strip hidden subcommands once at the top so neither the named-group rendering
    // nor the "Other:" tail can leak them. picocli's Help.subcommands() returns a map
    // that *includes* hidden entries — a `@Command(hidden = true)` only suppresses the
    // command from picocli's *built-in* renderer, not from custom ones like this. We
    // filter explicitly here so commands like the Compose desktop driver demo command
    // stay reachable by name without showing up in the help output, unless the caller
    // passed `--all` (the flag flips [showHidden] true for that invocation).
    // Drop alias entries (one map entry per `@Command(aliases = …)` value, all
    // pointing at the same Help instance) so an aliased command is keyed only by
    // its canonical name — otherwise the group lookup misses it AND the "Other:"
    // tail picks the alias key up. See [canonicalSubcommands] for full details.
    val subcommands = if (showHidden) {
      help.canonicalSubcommands()
    } else {
      help.canonicalSubcommands().filterValues { !it.commandSpec().usageMessage().hidden() }
    }
    if (subcommands.isEmpty()) return ""

    val sb = StringBuilder()
    val listed = mutableSetOf<String>()

    for (group in groups) {
      val cmds = group.commands.mapNotNull { name ->
        subcommands[name]?.also { listed.add(name) }
      }
      if (cmds.isEmpty()) continue
      sb.appendLine(group.heading)
      for (cmd in cmds) {
        val name = cmd.commandSpec().name()
        val desc = cmd.commandSpec().usageMessage().description().firstOrNull() ?: ""
        sb.appendLine("  %-12s %s".format(name, desc))
      }
      // The Built-in agent group gets a one-line LLM-dependency note inline (before the
      // trailing blank line) so it's anchored visually to the rows it qualifies. Doing it
      // here rather than as a separate footer keeps the note tied to the group — if the
      // group is ever empty (all three commands removed) the note disappears with it.
      if (group.heading == BUILT_IN_AGENT_GROUP_NAME) {
        sb.appendLine(BUILT_IN_AGENT_LLM_NOTE)
      }
      sb.appendLine()
    }

    // Include any unlisted commands (e.g., hidden or newly added)
    val unlisted = subcommands.keys.filter { it !in listed && it != "help" }
    if (unlisted.isNotEmpty()) {
      sb.appendLine("Other:")
      for (name in unlisted) {
        val cmd = subcommands[name] ?: continue
        val desc = cmd.commandSpec().usageMessage().description().firstOrNull() ?: ""
        sb.appendLine("  %-12s %s".format(name, desc))
      }
      sb.appendLine()
    }

    // Intentionally NO "Users:" / "Agents:" footer here. Earlier versions split selected
    // examples by audience, but the Trailblaze CLI serves both humans and AI agents with
    // the *same* primitives — splitting the footer suggested two different surfaces when
    // there's only one. The per-command `trailblaze <cmd> --help` carries the deeper
    // documentation; the top-level index just lists what's available.

    return sb.toString()
  }
}
