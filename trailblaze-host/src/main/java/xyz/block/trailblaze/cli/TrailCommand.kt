package xyz.block.trailblaze.cli

import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlMap
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import picocli.CommandLine
import picocli.CommandLine.Command
import picocli.CommandLine.Option
import picocli.CommandLine.Parameters
import xyz.block.trailblaze.capture.CaptureOptions
import xyz.block.trailblaze.compose.driver.rpc.ComposeRpcServer
import xyz.block.trailblaze.config.ServedTrailmaps
import xyz.block.trailblaze.config.project.TrailDiscovery
import xyz.block.trailblaze.config.project.TrailblazeWorkspaceConfigResolver
import xyz.block.trailblaze.desktop.LlmTokenStatus
import xyz.block.trailblaze.desktop.TrailblazeDesktopAppConfig
import xyz.block.trailblaze.devices.TrailDeviceSelection
import xyz.block.trailblaze.devices.TrailDeviceSelector
import xyz.block.trailblaze.devices.TrailblazeConnectedDeviceSummary
import xyz.block.trailblaze.devices.TrailblazeDeviceClassifier
import xyz.block.trailblaze.devices.TrailblazeDevicePlatform
import xyz.block.trailblaze.devices.TrailblazeDriverType
import xyz.block.trailblaze.host.TrailblazeHostYamlRunner
import xyz.block.trailblaze.host.driver.HostDriverDescriptorRegistry
import xyz.block.trailblaze.host.driver.ReferenceHostDriverDescriptors
import xyz.block.trailblaze.host.yaml.MultiDeviceConfigurationResolver
import xyz.block.trailblaze.host.yaml.MultiDeviceConfigurationResolver.DEVICE_BINDINGS_ENV_VAR
import xyz.block.trailblaze.host.yaml.MultiDeviceConfigurationResolver.DEVICE_CONFIGURATION_ENV_VAR
import xyz.block.trailblaze.llm.LlmProviderEnvVarUtil
import xyz.block.trailblaze.llm.RunYamlRequest
import xyz.block.trailblaze.llm.TrailblazeLlmModel
import xyz.block.trailblaze.llm.TrailblazeReferrer
import xyz.block.trailblaze.logs.client.TrailblazeJsonInstance
import xyz.block.trailblaze.logs.client.TrailblazeLog
import xyz.block.trailblaze.logs.client.temp.YamlJsonBridge
import xyz.block.trailblaze.logs.model.SessionId
import xyz.block.trailblaze.logs.model.SessionStatus
import xyz.block.trailblaze.logs.model.getSessionStatus
import xyz.block.trailblaze.logs.server.endpoints.CliDaemonCapabilities
import xyz.block.trailblaze.logs.server.endpoints.CliRunRequest
import xyz.block.trailblaze.logs.server.endpoints.CliRunResponse
import xyz.block.trailblaze.logs.server.endpoints.CliStatusResponse
import xyz.block.trailblaze.model.DesktopAppRunYamlParams
import xyz.block.trailblaze.model.DeviceConnectionStatus
import xyz.block.trailblaze.model.TrailExecutionResult
import xyz.block.trailblaze.model.TrailblazeConfig
import xyz.block.trailblaze.model.findById
import xyz.block.trailblaze.recordings.TrailRecordings
import xyz.block.trailblaze.recordings.UnifiedRecordingWriter
import xyz.block.trailblaze.report.SkippedTrails
import xyz.block.trailblaze.report.models.ExecutionMode
import xyz.block.trailblaze.report.models.SOURCE_TYPE_GENERATED
import xyz.block.trailblaze.report.models.SessionRecordingInfo
import xyz.block.trailblaze.report.models.SkippedTrail
import xyz.block.trailblaze.report.strings.VisibleStringsLog
import xyz.block.trailblaze.report.utils.LogsRepo
import xyz.block.trailblaze.report.utils.TrailblazeYamlSessionRecording.generateUnifiedRecordedYaml
import xyz.block.trailblaze.exception.TrailblazeException
import xyz.block.trailblaze.model.TrailblazeHostAppTarget
import xyz.block.trailblaze.DeviceSetupToolsMemory
import xyz.block.trailblaze.ui.TrailblazeDesktopApp
import xyz.block.trailblaze.ui.TrailblazeDeviceManager
import xyz.block.trailblaze.ui.resolveRunTargetApp
import xyz.block.trailblaze.ui.shadowedTrailmapsRefusal
import xyz.block.trailblaze.ui.unresolvedDeclaredTargetWarning
import xyz.block.trailblaze.util.Console
import xyz.block.trailblaze.util.TrailYamlTemplateResolver
import xyz.block.trailblaze.yaml.TrailArgBinder
import xyz.block.trailblaze.yaml.TrailArgConfig
import xyz.block.trailblaze.yaml.TrailConfig
import xyz.block.trailblaze.yaml.TrailYamlItem
import xyz.block.trailblaze.yaml.TrailblazeYaml
import xyz.block.trailblaze.yaml.createTrailblazeYaml
import xyz.block.trailblaze.yaml.generateRecordedTrailItems
import xyz.block.trailblaze.yaml.displayTitle
import xyz.block.trailblaze.yaml.toRecordingTrailConfig
import xyz.block.trailblaze.yaml.unified.UnifiedTrailAdapter
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import kotlin.system.exitProcess
import xyz.block.trailblaze.yaml.TrailMetadataValue
import xyz.block.trailblaze.toolcalls.ToolAvailabilityMessages
import xyz.block.trailblaze.util.fileUrl

/**
 * Run one or more trail files (`.trail.yaml` or `blaze.yaml`) on a connected device.
 * Accepts explicit file arguments, shell globs, and directory arguments (directories are
 * expanded recursively to every named unified trail plus one pick per legacy trail — the
 * platform-specific recording preferred over the NL `blaze.yaml` when both are present).
 */
@Command(
  name = "run",
  aliases = ["trail"],
  mixinStandardHelpOptions = true,
  description = [
    "Run a trail file (.trail.yaml) — execute a scripted test on a device.",
    "",
    "Accepts files, shell globs, or directories. Directory arguments expand recursively to " +
      "every named unified trail (`<scenario>.trail.yaml`), plus one pick per legacy trail " +
      "(recording preferred over NL when both are present).",
    "",
    "Trail-level metadata honored by the runner:",
    "  - `tags:` (list of strings) — filtered via --tags.",
    "  - `skip:` (reason string)   — reported as skipped (reason printed, contributes to the " +
      "`N skipped` summary tally) and exits 0 for that file's slot. Blank/whitespace `skip:` " +
      "is ignored. To run a skipped trail, remove its `skip:` line.",
    "",
    "Note: `trailblaze trail` is a deprecated alias for `trailblaze run` and will be removed " +
      "in a future release.",
  ],
)
// Class name retained as `TrailCommand` (not `RunCommand`) during the one-release
// deprecation window of the `trail` → `run` rename. Renaming the class would churn 6+
// test classes (`TrailCommandPlanTrailExecutionTest`,
// `TrailCommandResolveDefaultTrailDirTest`, `TrailCommandResolveMaxLlmCallsTest`,
// `TrailCommandSaveRecordingTest`, `TrailCommandAliasWarningTest`, etc.) — deferred to
// the same release that removes `aliases = ["trail"]`. See
// `docs/internal/devlog/2026-05-26-cli-trail-to-run-rename.md` for the rationale and
// the removal recipe. Once removed, follow the established `StepCommand` /
// `AskCommand` / `VerifyCommand` convention and rename to `RunCommand`.
open class TrailCommand : Callable<Int>, QuietUnlessVerbose {

  @CommandLine.ParentCommand
  private lateinit var parent: TrailblazeCliCommand

  // Injected by picocli at parse time. Used by [wasInvokedViaTrailAlias] to detect when
  // the user typed the deprecated `trail` name instead of the new `run` name, so we can
  // print a one-line stderr deprecation warning. Picocli's [CommandLine.ParseResult]
  // exposes the original args list on the root, which we walk to here.
  @CommandLine.Spec(CommandLine.Spec.Target.SELF)
  private lateinit var commandSpec: CommandLine.Model.CommandSpec

  /** Set by the shutdown hook on Ctrl+C to stop processing further trail files. */
  @Volatile private var cancelled = false

  @Parameters(
    index = "0..*",
    arity = "0..*",
    paramLabel = "<trailFile>",
    description = [
      "Trail files (.trail.yaml or blaze.yaml), shell globs, or directories. Directories " +
        "expand recursively to every named unified trail, plus one pick per legacy trail " +
        "(recording preferred over NL when both are present). Bare `trailblaze run` with no " +
        "arguments is rejected as a misuse — pass a `.trail.yaml` path or name a directory " +
        "(e.g. `trails/`) to fan out under a workspace's trails directory.",
    ],
  )
  var trailFiles: List<File> = emptyList()

  @Option(
    names = ["--tags"],
    paramLabel = "<name>",
    split = ",",
    description = [
      "Only run trails whose `config.tags:` list contains at least one of the given names. " +
        "Repeatable (`--tags smoke --tags login`) or comma-separated (`--tags smoke,login`). " +
        "Match is OR across tags. Untagged trails are excluded when --tags is specified.",
    ],
  )
  var includeTags: List<String> = emptyList()

  @Option(
    names = ["-d", "--device"],
    paramLabel = "<device>",
    split = ",",
    description = [
      "Device(s) to run on: `<platform>` (e.g. android), `<platform>/<instanceId>`, or a bare " +
        "instanceId. Comma-separated or repeatable to run each trail on SEVERAL devices " +
        "(`--device android,ios` → one run per device). When omitted, resolves to a pinned " +
        "(`trailblaze device connect` / `TRAILBLAZE_DEVICE`) or single connected device; when 2+ " +
        "devices are connected and none is pinned, the run fails and asks you to pass this (or " +
        "`--driver` / `--all-devices`). See also --all-devices.",
    ],
  )
  var devices: List<String> = emptyList()

  @Option(
    names = ["--device-classifier"],
    paramLabel = "<catalog-key>",
    description = [
      "Select a locale/variant-qualified recording for this run (for example " +
        "`ios-iphone-es`). The key must refine the connected device's detected classifiers. " +
        "Only valid for a single-device run.",
    ],
  )
  var deviceClassifier: String? = null

  @Option(
    names = ["--all-devices"],
    description = [
      "Run each trail on EVERY connected device whose platform the trail supports (its " +
        "`platform:`/`driver:` for v1, or its `devices:`/recording classifiers for the unified " +
        "format). The opt-in way to exercise a multi-target trail across platforms in one command. " +
        "Mutually exclusive with `--device` (passing both is rejected). Connected devices that " +
        "don't match any supported platform are skipped.",
    ],
  )
  var allDevices: Boolean = false

  @Option(
    names = ["--bind"],
    paramLabel = "<name=deviceId>",
    split = ",",
    description = [
      "Bind a multi-device trail's COMPANION devices for this run: `--bind buyer=emulator-5562`. " +
        "Repeatable or comma-separated. The names come from the trail's `config.devices:` " +
        "configuration; the START device is the one `--device` names and must NOT be bound here. " +
        "Per-run, so two multi-device trails can run concurrently against different device sets on " +
        "one daemon — which `$DEVICE_BINDINGS_ENV_VAR` cannot express (it is daemon-wide, and " +
        "changing it needs a daemon restart). Takes precedence over that env var when passed.",
    ],
  )
  var deviceBinds: List<String> = emptyList()

  @Option(
    names = ["--configuration"],
    paramLabel = "<name>",
    description = [
      "Select which of a trail's `config.devices:` configurations to run when it declares more " +
        "than one. Per-run, like --bind. Naming a configuration a single-device trail does not " +
        "declare is an error rather than a silent single-device run.",
    ],
  )
  var deviceConfiguration: String? = null

  @Option(
    names = ["--use-recorded-steps"],
    description = [
      "Three-way switch for replay vs. AI-driven execution:",
      "  --use-recorded-steps      Force replay mode (use the trail's `recording:` tools verbatim).",
      "  --no-use-recorded-steps   Force AI mode (ignore any recordings; LLM drives each step from `step:` NL).",
      "  (unset, default)          Auto-detect: AI mode if no `recording:` blocks present, replay if they are.",
      "Use --no-use-recorded-steps to re-run a trail with stale selectors and let the agent re-pick selectors from current page state.",
    ],
    negatable = true,
  )
  var useRecordedSteps: Boolean? = null

  @Option(
    names = ["--self-heal"],
    description = [
      "When a recorded step fails, let AI take over and continue. " +
        "Overrides the persisted 'trailblaze config self-heal' setting for this run. " +
        "Omit to inherit the saved setting (opt-in, off by default)."
    ],
  )
  var selfHeal: Boolean? = null

  @Option(
    names = ["--snapshot-baseline"],
    paramLabel = "<ref>",
    description = [
      "Diff this run's `takeSnapshot` captures against a PREVIOUS run instead of checked-in " +
        "golden files. <ref> is an http(s) URL to a session logs zip (e.g. the CI artifact " +
        "store's latest_success.zip), a local zip, or an extracted session directory. Snapshots " +
        "are matched by name; a snapshot missing from the baseline is skipped, a resolvable " +
        "mismatch above the threshold fails the run, and an unresolvable <ref> fails it too. " +
        "Alternatively set TRAILBLAZE_SNAPSHOT_BASELINE on the executing process (the daemon " +
        "for delegated runs).",
    ],
  )
  var snapshotBaseline: String? = null

  /**
   * The baseline ref as the DAEMON should read it. A local ref is relative to the user's shell,
   * but a delegated run resolves it inside the daemon, which was launched somewhere else — so
   * `--snapshot-baseline previous.zip` would miss, or find another file entirely. Anchored at the
   * caller's cwd here; http(s) refs pass through untouched.
   */
  internal fun resolvedSnapshotBaseline(): String? = snapshotBaseline?.takeIf { it.isNotBlank() }?.let { ref ->
    if (ref.startsWith("http://") || ref.startsWith("https://")) {
      ref
    } else {
      CliCallerContext.callerCwd().resolve(ref).normalize().toAbsolutePath().toString()
    }
  }

  @Option(
    names = ["--snapshot-baseline-threshold"],
    paramLabel = "<percent>",
    description = [
      "Pass threshold for --snapshot-baseline: a snapshot passes when its pixel diff percentage " +
        "is <= this value. Default: 2.0 (or TRAILBLAZE_SNAPSHOT_BASELINE_THRESHOLD when set).",
    ],
  )
  var snapshotBaselineThreshold: Double? = null

  @Option(
    names = ["-v", "--verbose"],
    description = ["Enable verbose output"]
  )
  var verbose: Boolean = false

  /**
   * Closes the internal [Console.log] channel for this command unless `--verbose`, applied at
   * dispatch so the early-return paths are covered too — see [QuietUnlessVerbose]. The in-`call`
   * quiet switch below stays for the entry points that construct this command directly, without
   * a picocli dispatch.
   */
  override val verboseRequested: Boolean get() = verbose

  @Option(
    names = ["--driver"],
    description = ["Driver type to use (e.g., PLAYWRIGHT_NATIVE, ANDROID_ONDEVICE_ACCESSIBILITY). Overrides driver from trail config."]
  )
  var driverType: String? = null

  // Legacy flag — kept for back-compat with existing scripts. New users should
  // prefer `--headless=false`. Hidden from `--help` so the new flag is the
  // single discoverable spelling.
  @Option(
    names = ["--show-browser"],
    description = ["[Deprecated] Show the browser window. Prefer --headless=false."],
    hidden = true,
  )
  var showBrowser: Boolean = false

  @Option(
    names = ["--headless"],
    description = [
      "Launch the Playwright browser headless (default true). Pass --no-headless or " +
        "--headless=false to surface a visible window. Equivalent to --show-browser when negated.",
    ],
    negatable = true,
    // `fallbackValue` is load-bearing on a `negatable` Boolean whose initializer is `true`:
    // without it picocli 4.7.7 reads the initializer as "the option name IS the negated form",
    // so `--headless` assigned false (a visible browser) and `--no-headless` did nothing.
    fallbackValue = "true",
  )
  var headless: Boolean = true

  @Option(
    names = ["--llm"],
    description = ["LLM provider/model shorthand (e.g., openai/gpt-6-luna). " +
        "Mutually exclusive with --llm-provider and --llm-model."]
  )
  var llm: String? = null

  @Option(
    names = ["--llm-provider"],
    description = ["LLM provider override (e.g., openai, anthropic, google)"]
  )
  var llmProvider: String? = null

  @Option(
    names = ["--llm-model"],
    description = ["LLM model ID override (e.g., gemini-3-flash, gpt-6-luna)"]
  )
  var llmModel: String? = null

  @Option(
    names = ["--memory"],
    paramLabel = "KEY=VAL",
    arity = "1",
    description = [
      "Pre-populate trail memory with KEY=VAL before any step runs. Repeatable " +
        "(`--memory user=sam --memory accountTier=PRO`). Overrides any value with the " +
        "same key in the trail YAML's `config.memory:` block. Values are strings; keys " +
        "must be non-empty. Visible to `{{name}}` interpolation and to scripted tools via " +
        "`ctx.memory.get(name)`.",
      "Values are logged in cleartext and persisted into the session-start snapshot — " +
        "use --secret for passwords, tokens, or other sensitive data."
    ],
  )
  var memorySeeds: List<String> = emptyList()

  @Option(
    names = ["--secret"],
    paramLabel = "KEY=VAL",
    arity = "1",
    description = [
      "Pre-populate trail memory with a SENSITIVE KEY=VAL before any step runs. Same " +
        "shape as --memory; the value is redacted in logs (via `rememberSensitive`), " +
        "excluded from the scripting envelope, and omitted from the session-start " +
        "snapshot. Only the KEY appears in `Started.sensitiveMemoryKeys` so replay " +
        "knows it must re-supply the value. Repeatable. Use for passwords, tokens, " +
        "API keys, PII."
    ],
  )
  var sensitiveSeeds: List<String> = emptyList()

  @Option(
    names = ["--arg"],
    paramLabel = "KEY=VAL",
    arity = "1",
    description = [
      "Supply a value for a parameter the trail DECLARES under `config.args:`. Repeatable " +
        "(`--arg recipient=sam@example.com --arg retries=3`). Unlike --memory, args are " +
        "declared and typed: the value is coerced to the arg's declared type, a missing " +
        "required arg fails before the run starts, and an undeclared arg is rejected. " +
        "Referenced as `{{args.name}}` in prompts and tool params. Overrides an --args-file " +
        "entry with the same key.",
      "The value is always a string here; declaration-driven coercion turns `retries=3` into a " +
        "number for an `integer` arg. Use --args-file for structured (array/object) values.",
      "Arg values are logged in cleartext, persisted into logs/recordings, and surfaced to the " +
        "LLM — args are non-sensitive by design. Route passwords, tokens, or other sensitive " +
        "data through --secret memory instead."
    ],
  )
  var argSeeds: List<String> = emptyList()

  @Option(
    names = ["--args-file"],
    paramLabel = "<file>",
    description = [
      "Read parameter values from a YAML or JSON file (a map of arg-name to value). Applied " +
        "BEFORE --arg, so a --arg KEY=VAL overrides the file entry with the same key. A " +
        "YAML-null value is rejected (args have no null) — use '' for an empty string.",
      "Arg values are logged in cleartext, persisted into logs/recordings, and surfaced to the " +
        "LLM — args are non-sensitive by design. Route passwords, tokens, or other sensitive " +
        "data through --secret memory instead."
    ],
  )
  var argsFile: File? = null

  @Option(
    names = ["--device-setup"],
    paramLabel = "<file|json>",
    description = [
      "Device setup: tool calls each trail runs first, before its trailhead, to put the device in a " +
        "lane-wide or one-off state the trail doesn't own (a theme, a locale). A `*.tools.yaml` file or inline " +
        "JSON, listed like a trail's `tools:` items " +
        "(`- sample_setAppearance: { appearance: dark }`). A call naming a tool the device " +
        "doesn't have fails the trail before any call runs. Tools and trailheads read the calls with " +
        "`ctx.history.toolCalls({ section: \"deviceSetup\" })`. A run with device setup never saves its " +
        "recording back into the trail.",
    ],
  )
  var deviceSetup: String? = null

  @Option(
    names = ["--max-llm-calls"],
    description = [
      "Cap the number of LLM calls per objective. " +
        "Useful on metered or expensive providers to cut off a stuck self-heal loop. " +
        "Must be a positive integer. Default: 25."
    ]
  )
  var maxLlmCalls: Int? = null

  @Option(
    names = ["--no-report"],
    description = ["Skip HTML report generation after execution"]
  )
  var noReport: Boolean = false

  @Option(
    names = ["--full-report-payloads"],
    description = [
      "Embed full event payloads in the after-run HTML report even for sessions that " +
        "passed, instead of applying the report size budgets (which truncate large " +
        "successful network bodies and elide repeated intermediate snapshots to keep the " +
        "report small). Failed sessions always embed full payloads regardless. The " +
        "on-disk events/ artifacts are never budgeted, so an existing session can also " +
        "be regenerated in full later via `trailblaze report --full-report-payloads`. " +
        "Applies to in-process runs; a run delegated to an already-running daemon " +
        "doesn't generate a report from this process.",
    ]
  )
  var fullReportPayloads: Boolean = false

  // Nullable + negatable matches the precedent of `--use-recorded-steps` above: three
  // tri-state values (positive flag → true, negative flag → false, no flag → null) let us
  // distinguish "user explicitly opted in/out" from "user didn't say". With a non-nullable
  // Boolean + `negatable = true` + a default of `true`, picocli 4.7.7 inverts the option
  // semantics (passing `--save-recording` ends up setting the field to false) — the
  // nullable form avoids that footgun. The default-on behaviour lives in
  // [resolveEffectiveSaveRecording] instead of the field default.
  @Option(
    names = ["--save-recording"],
    description = [
      "Save the recording back to the trail source directory after a successful run. " +
        "Default: on. Use --no-save-recording to skip. " +
        "Even when on, the trail file is only rewritten when a step self-healed during the run, " +
        "--no-use-recorded-steps re-drove every step, or this device had no recording yet — a " +
        "clean replay leaves the file unchanged."
    ],
    negatable = true,
  )
  var saveRecording: Boolean? = null

  // Deprecated alias. Kept for one cycle so existing scripts that pass --no-record
  // keep working — but with a one-time stderr warning so users notice during the
  // deprecation window. Removal targets the next minor release after callers
  // (the CLI smoke suite, skill docs) migrate to --no-save-recording.
  @Option(
    names = ["--no-record"],
    description = ["[Deprecated] Alias for --no-save-recording."],
    hidden = true,
  )
  @Suppress("unused")
  fun setNoRecordDeprecated(value: Boolean) {
    // Picocli invokes this setter with `true` when the bare flag is present, and with
    // whatever the user passed when it's written as `--no-record=<value>`. Only flip the
    // toggle when the user actually asked to disable saves — `--no-record=false` shouldn't
    // implicitly re-enable saves, so we just no-op.
    if (value) {
      saveRecording = false
      Console.error(
        "[Deprecated] --no-record is replaced by --no-save-recording; the old name " +
          "will be removed in a future release.",
      )
    }
  }

  @Option(
    names = ["--no-logging"],
    description = ["Disable session logging — no files written to logs/, run does not appear in Trailblaze App's Runs list"]
  )
  var noLogging: Boolean = false

  @Option(
    names = ["--markdown"],
    description = ["Generate a markdown report after execution"]
  )
  var markdown: Boolean = false

  @Option(
    names = ["--no-daemon"],
    description = ["Run in-process without delegating to or starting a persistent daemon. " +
        "The server shuts down when the run completes."]
  )
  var noDaemon: Boolean = false

  @Option(
    names = ["--compose-port"],
    description = ["RPC port for Compose driver connections (default: ${ComposeRpcServer.COMPOSE_DEFAULT_PORT})"]
  )
  var composePort: Int = ComposeRpcServer.COMPOSE_DEFAULT_PORT

  @Option(
    names = ["--turbo"],
    description = [
      "Turbo mode: let the Android app under test report when it is idle so the driver waits " +
        "less after each action, instead of watching for its screen to go quiet. Each wait ends " +
        "at whichever answer comes first, so this can only make a run faster, never slower. " +
        "Needs an app signed with a key this build carries a helper for (debug and internal " +
        "builds; not release or beta) — a run that can't use it says so and runs at normal " +
        "speed. When neither flag is passed, inherits TRAILBLAZE_TURBO and the saved " +
        "`trailblaze config turbo` setting.",
    ],
    negatable = true,
  )
  var turbo: Boolean? = null

  @Option(
    names = ["--capture-video"],
    description = [
      "Record device screen video for the session. On by default for `run`; use " +
        "--no-capture-video to skip it. Interactive sessions (`session start`, `tool`, `blaze`, " +
        "MCP) stay off unless TRAILBLAZE_CAPTURE_VIDEO or `trailblaze config capture-video` " +
        "opts them in.",
    ],
    negatable = true,
  )
  var captureVideo: Boolean? = null

  @Option(
    names = ["--capture-logcat"],
    description = [
      "Capture Android logcat (filtered to the app under test) to <session-dir>/device.log " +
        "(only takes effect on Android). Recognized fatal crashes are also indexed in " +
        "<session-dir>/events/crash.ndjson. On by default; use --no-capture-logcat to disable.",
    ],
    negatable = true,
    // Picocli reads the `= true` initializer as "the positive spelling is the negation", so
    // without this `--capture-x` turned capture OFF and `--no-capture-x` was a no-op.
    // `fallbackValue` is what the positive spelling assigns.
    fallbackValue = "true",
  )
  var captureLogcat: Boolean = true

  @Option(
    names = ["--capture-ios-logs"],
    description = [
      "Capture the iOS Simulator system log via `xcrun simctl spawn log stream` to " +
        "<session-dir>/device.log (only takes effect on iOS). On by default; the stream is " +
        "scoped to the app under test (the logcat-equivalent app log, not the system firehose). " +
        "Recognized fatal crashes are also indexed in <session-dir>/events/crash.ndjson. Use " +
        "--no-capture-ios-logs to disable.",
    ],
    negatable = true,
    // Picocli reads the `= true` initializer as "the positive spelling is the negation", so
    // without this `--capture-x` turned capture OFF and `--no-capture-x` was a no-op.
    // `fallbackValue` is what the positive spelling assigns.
    fallbackValue = "true",
  )
  var captureIosLogs: Boolean = true

  @Option(
    names = ["--capture-memory"],
    description = [
      "Track the app under test's memory for the whole run as `memory` events in " +
        "<session-dir>/events/memory.ndjson: a sample around every tool call, plus one every " +
        "5 seconds whenever it changed, all read in the background so the run never waits. " +
        "Android reports heap used vs. the heap limit, read through the on-device runner when " +
        "one is installed and over adb otherwise; iOS Simulator reports the app's footprint. " +
        "For exact before/after figures, start the daemon with TRAILBLAZE_MEMORY_DIAGNOSTICS=true: " +
        "each tool call then waits for its two readings and Android collects garbage first. " +
        "On by default; use --no-capture-memory to disable.",
    ],
    negatable = true,
    // Picocli reads the `= true` initializer as "the positive spelling is the negation", so
    // without this `--capture-x` turned capture OFF and `--no-capture-x` was a no-op.
    // `fallbackValue` is what the positive spelling assigns.
    fallbackValue = "true",
  )
  var captureMemory: Boolean = true

  @Option(
    names = ["--capture-network"],
    description = [
      "Auto-capture network requests/responses to <session-dir>/network.ndjson on " +
        "supported devices (web today; mobile devices added as engines land). " +
        "Mirrors the \"Network traffic\" capture default in Trailblaze App Settings. On by default; " +
        "use --no-capture-network to disable. When neither flag is passed, inherits that " +
        "saved setting.",
    ],
    negatable = true,
  )
  var captureNetwork: Boolean? = null

  @Option(
    names = ["--capture-all"],
    description = ["Enable all capture streams: video, logcat, iOS logs, memory, network (local dev mode)"]
  )
  var captureAll: Boolean = false

  @Option(
    names = ["--test-name"],
    description = [
      "Override the test name used as the session ID seed. When set, replaces the default " +
        "name derived from the trail filename. Useful in CI environments where the caller " +
        "can supply a richer identifier (e.g. including suite/section/case context).",
    ],
  )
  var testNameOverride: String? = null

  /**
   * Whether this run records video: on unless `--no-capture-video`. A trail run is bounded and has
   * a goal, so its recording is worth the disk. Interactive sessions can run for hours with no
   * goal, so they keep the opt-in default (`TRAILBLAZE_CAPTURE_VIDEO` / `config capture-video`);
   * those tiers only ever opt in, so resolving here loses nothing for `run`.
   */
  private fun resolvedCaptureVideo(): Boolean = captureAll || (captureVideo ?: true)

  /** Whether a run's session records anything: video, a device log or memory. */
  internal fun capturesSessions(): Boolean =
    resolvedCaptureVideo() || captureOptions.run { captureLogcat || captureIosLogs || captureMemory }

  /**
   * Whether the Playwright browser runs headless. Headless unless the run asked for a visible
   * window, either through the current spelling (`--no-headless` / `--headless=false`) or the
   * deprecated `--show-browser`. Downstream wants this both ways round — `CliRunRequest` carries
   * `showBrowser`, `TrailblazeConfig` carries `browserHeadless` — so both read it from here
   * rather than each restating the boolean.
   */
  internal fun resolvedBrowserHeadless(): Boolean = !showBrowser && headless

  /**
   * The device-log toggles only. Video is forwarded downstream separately as [resolvedCaptureVideo].
   */
  private val captureOptions: CaptureOptions get() {
    return CaptureOptions(
      captureLogcat = captureLogcat || captureAll,
      captureIosLogs = captureIosLogs || captureAll,
      captureMemory = captureMemory || captureAll,
    )
  }

  /**
   * True when this run's default device came only from the saved `cliDevicePlatform` (set by
   * `trailblaze config device`) rather than from this run, this shell's pin, or the one connected
   * device. [resolveDevicesForFile] still honors it, but warns
   * when the trail declares other platforms.
   */
  private var defaultDeviceIsSavedPlatform: Boolean = false

  override fun call(): Int = quietUnlessVerbose(verbose) { runTrail() }

  /**
   * The trail YAML actually sent to the runner, after templates resolve. Subclasses may rewrite it,
   * and one that does must turn off `saveRecording`: a pass would save the rewritten run's
   * recording into the source trail.
   */
  internal open fun yamlToRun(yamlContent: String): String = yamlContent

  /**
   * Whether each run asks its trailhead to take the setup the last run of the same trailhead on
   * the device handed on (true) or refuses it (false). Null, `run`'s answer, leaves it to the
   * daemon's `TRAILBLAZE_TRAILHEAD_REUSE`.
   */
  internal open val trailheadReuse: Boolean? get() = null

  /**
   * One run of a trail on a device that got as far as a session, as [runAgain] sees it. [abandoned]
   * is why this client stopped waiting for a run it then cancelled, when it did, and [abandonedAtMs]
   * when: the run may still be letting go of the device, and its session ends cancelled by that, not
   * by a person. [letGo] asks the daemon whether it has, cleanup and capture included. [cancelled]:
   * [cancelRunInFlight] cancelled it, so the daemon named no session and [sessionDir] is the one
   * this client pinned for it.
   */
  internal data class FinishedRun(
    val passed: Boolean,
    val sessionDir: File,
    val abandoned: String? = null,
    val abandonedAtMs: Long? = null,
    val letGo: (() -> DaemonClient.RunRelease)? = null,
    val cancelled: Boolean = false,
    val release: DaemonClient.RunRelease? = null,
    val cancelledExternally: Boolean = false,
  )

  /**
   * Whether to run the same trail on the same device again after [run]. Subclasses may ask for it.
   * [run] is null when the run was rejected before its session started, or ran through the daemon
   * with `--no-logging`. In process, a `--no-logging` run still gets a [FinishedRun], whose
   * [FinishedRun.sessionDir] was never written.
   */
  internal open fun runAgain(run: FinishedRun?): Boolean = false

  internal open fun awaitRunRelease(run: FinishedRun): DaemonClient.RunRelease =
    run.letGo?.invoke() ?: DaemonClient.RunRelease.UNKNOWN

  /**
   * Called as each run starts, with the directory its session should log into, so a subclass can
   * watch it; [FinishedRun.sessionDir] is where the session actually landed.
   */
  internal open fun sessionStarting(sessionDir: File) {}

  /** The process's exit code once every run is done and the trails ended with [code]; subclasses may reinterpret it. */
  internal open fun finalExitCode(code: Int): Int = code

  /** Set by both run loops after each run that recorded a session; null otherwise. */
  private var lastRun: FinishedRun? = null

  /** Cancels the daemon run in flight; set while runs go through a daemon. */
  @Volatile private var runCanceller: (() -> Boolean)? = null

  /** Whether [cancelRunInFlight] cancelled the daemon run in flight; reset as each run starts. */
  @Volatile private var cancelledInFlight = false
  /** Held for a whole cancel, so a run that came back reads its verdict only once a cancel in progress settles. */
  private val cancelLock = Any()

  /**
   * Cancels the run in flight, as Ctrl+C would, so its session ends cancelled. False when no run is
   * in flight, or it runs in process, where nothing can cancel it short of exiting.
   */
  internal fun cancelRunInFlight(): Boolean {
    val canceller = runCanceller ?: return false
    // The run can come back cancelled before the request returns; the lock holds its verdict until then.
    return synchronized(cancelLock) { canceller().also { if (it) cancelledInFlight = true } }
  }

  /** Whether the run that just came back was cancelled by [cancelRunInFlight], once any cancel in progress settles. */
  private fun cancelledByThisClient(): Boolean = synchronized(cancelLock) { cancelledInFlight }

  /** Whether [cancelRunInFlight] can cancel a run: runs go through a daemon. */
  internal val canCancelRuns: Boolean get() = runCanceller != null

  /** Each device spec, repeated for as long as [runAgain] asks. Lazy: it asks after each run. */
  private fun withReruns(deviceSpecs: List<String?>): Sequence<String?> = sequence {
    for (spec in deviceSpecs) {
      do {
        lastRun = null
        yield(spec)
      } while (runAgain(lastRun))
    }
  }

  /** The command proper; [call] owns the quiet scope around it. */
  private fun runTrail(): Int {
    // Emit the `trail` → `run` deprecation warning BEFORE the bare-args rejection so a
    // user who fat-fingers `trailblaze trail` (with no args) still sees the deprecation
    // signal. Pre-PR the warning fired on every invocation regardless of arg count;
    // suppressing it here would silently erode the deprecation signal on the bare-args
    // path. `wasInvokedViaTrailAlias()` is hardened against an uninitialized
    // `commandSpec`, so the unit-test path (which constructs TrailCommand directly) is
    // still safe.
    if (wasInvokedViaTrailAlias()) {
      Console.error(
        "Warning: 'trailblaze trail' is deprecated and will be removed in a future release. " +
          "Use 'trailblaze run' instead.",
      )
    }

    // Reject bare `trailblaze run` (no positional argument) before any other work — this
    // used to default to `<workspace>/trails/` and silently fan out across every trail
    // it found, which is a footgun for a curious "what does this do?" tap. Make the
    // user opt in to fan-out explicitly by naming a directory (e.g. `trailblaze run
    // trails/`). Uses the shared `Trail run` verb to match every other
    // `reportCliError` callsite in this file.
    if (trailFiles.isEmpty()) {
      reportCliError(
        verb = "Trail run",
        reason = "no trail file or directory specified",
        hint = "pass a .trail.yaml path (e.g. `trailblaze run flows/login.trail.yaml`) " +
          "or a directory to fan out (e.g. `trailblaze run trails/`)",
      )
      return TrailblazeExitCode.MISUSE.code
    }

    // Resolve --llm shorthand: splits "provider/model" into llmProvider + llmModel.
    // `--llm=none` is a sentinel for "no LLM configured" — recordings-only mode where the
    // tool stack runs without inference. Resolve it to (LLM_NONE, LLM_NONE) so downstream
    // code matches the same shape `trailblaze config llm none` writes (see CliConfigHelper).
    if (llm != null) {
      if (llmProvider != null || llmModel != null) {
        Console.error("Error: --llm is mutually exclusive with --llm-provider and --llm-model.")
        return TrailblazeExitCode.MISUSE.code
      }
      if (llm.equals(LLM_NONE, ignoreCase = true)) {
        llmProvider = LLM_NONE
        llmModel = LLM_NONE
      } else {
        val parts = llm!!.split("/", limit = 2)
        if (parts.size != 2 || parts[0].isBlank() || parts[1].isBlank()) {
          Console.error("Error: --llm must be in provider/model format (e.g., openai/gpt-6-luna) or 'none' for recordings-only mode.")
          return TrailblazeExitCode.MISUSE.code
        }
        llmProvider = parts[0]
        llmModel = parts[1]
      }
    }

    // Validate --memory / --secret KEY=VAL entries early so a typo (e.g. `--memory invalid`)
    // exits USAGE before any device/LLM resolution happens. Each entry must contain a `=`
    // with a non-empty key — empty values are allowed (a deliberate sentinel for some
    // flows). Sensitive seeds use the same shape so we reuse the same parser. Parse once
    // here and cache so the request-build sites at the in-process and daemon paths below
    // don't re-walk the input lists; the helper is cheap but the duplicate-parse cost
    // is also a duplicate-error-surface that could drift between validation and use.
    val parsedMemorySeeds: Map<String, String>
    val parsedSensitiveSeeds: Map<String, String>
    try {
      // The setup tool calls ride memory, the one per-trail channel every runner (host or
      // on-device) already seeds, so each can run them before the trailhead.
      parsedMemorySeeds = parseMemorySeeds(memorySeeds) +
        listOfNotNull(deviceSetup?.let { DeviceSetupToolsMemory.DEVICE_SETUP_TOOLS_MEMORY_KEY to parseSetupOption(it) })
      parsedSensitiveSeeds = parseMemorySeeds(sensitiveSeeds)
    } catch (e: IllegalArgumentException) {
      Console.error("Error: ${e.message}")
      return TrailblazeExitCode.MISUSE.code
    }
    this.resolvedMemorySeeds = parsedMemorySeeds
    this.resolvedSensitiveSeeds = parsedSensitiveSeeds

    // Parse --args-file / --arg early (same fail-fast rationale as memory): a malformed --arg
    // entry, an unreadable/non-map args file, or a YAML-null value must exit MISUSE before any
    // device/LLM resolution. Precedence: --args-file first, then --arg overrides per key. The
    // per-trail bind against each trail's declared `config.args:` happens later at dispatch.
    val parsedProvidedArgs: Map<String, JsonElement>
    try {
      parsedProvidedArgs = parseProvidedArgs(argSeeds, argsFile)
    } catch (e: IllegalArgumentException) {
      Console.error("Error: ${e.message}")
      return TrailblazeExitCode.MISUSE.code
    }
    this.resolvedProvidedArgs = parsedProvidedArgs

    // Validate --max-llm-calls flag value early so a CLI typo (e.g. `--max-llm-calls 0`)
    // exits USAGE rather than later tripping the model-layer require with an
    // IllegalArgumentException. Non-flag tiers (env / workspace / persisted) get their
    // own warn-and-fall-through validation inside resolveEffectiveMaxLlmCalls().
    maxLlmCalls?.let { cap ->
      if (cap <= 0) {
        Console.error("Error: --max-llm-calls must be a positive integer (got $cap).")
        return TrailblazeExitCode.MISUSE.code
      }
    }

    // Validate --snapshot-baseline-threshold early, same fail-fast rationale as --max-llm-calls.
    // A threshold WITHOUT --snapshot-baseline is deliberately allowed: the ref may come from
    // TRAILBLAZE_SNAPSHOT_BASELINE on the executing process (e.g. a daemon-wide setting).
    snapshotBaselineThreshold?.let { threshold ->
      // NaN passes an unguarded range test (both comparisons are false) and then makes every
      // over-threshold check false, so the gate would report differences and still exit 0.
      if (!threshold.isFinite() || threshold < 0.0 || threshold > 100.0) {
        Console.error("Error: --snapshot-baseline-threshold must be between 0 and 100 (got $threshold).")
        return TrailblazeExitCode.MISUSE.code
      }
    }

    // Validate --driver early so a typo exits MISUSE on BOTH execution paths. The
    // in-process path re-validates per file (the trail config / app setting can also
    // contribute a driver string), but the daemon-delegated path forwards the raw flag
    // value — without this check a bad --driver only surfaces as the daemon's run
    // failure, not as the usage error it is.
    when (val resolution = CliRunDriverResolver.resolve(driverType)) {
      is CliRunDriverResolution.Resolved -> Unit
      is CliRunDriverResolution.Unrecognized -> {
        reportCliError(verb = "Trail run", reason = resolution.reason, hint = resolution.hint)
        return TrailblazeExitCode.MISUSE.code
      }
    }

    // `--device` may name several (comma-split); non-blank entries only. One entry = a single run
    // (as before); several = explicit fan-out (one run per device). Empty = resolve a default.
    val explicitDevices = devices.map { it.trim() }.filter { it.isNotBlank() }

    val requestedDeviceClassifiers = try {
      deviceClassifier?.let(DeviceClassifierResolver::parseClassifierKey).orEmpty()
    } catch (e: IllegalArgumentException) {
      Console.error("Error: ${e.message}")
      return TrailblazeExitCode.MISUSE.code
    }
    resolvedDeviceClassifierOverride = requestedDeviceClassifiers

    if (requestedDeviceClassifiers.isNotEmpty() && (allDevices || explicitDevices.size > 1)) {
      reportCliError(
        verb = "Trail run",
        reason = "--device-classifier only supports a single-device run",
        hint = "run one device at a time when selecting a locale/variant-qualified recording",
      )
      return TrailblazeExitCode.MISUSE.code
    }

    // `--device` and `--all-devices` are conflicting ways to say which devices to run on — reject
    // the combination (an explicit list would otherwise silently win and no-op `--all-devices`).
    // Validated here, before any `parent` access, so it exits MISUSE up front like the other
    // argv guards above (and stays unit-testable through `call()`).
    if (explicitDevices.isNotEmpty() && allDevices) {
      reportCliError(
        verb = "Trail run",
        reason = "--device and --all-devices are mutually exclusive",
        hint = "pass --all-devices to run on every supported connected device, OR --device to name " +
          "specific one(s) — not both",
      )
      return TrailblazeExitCode.MISUSE.code
    }

    // Parse --bind early, same fail-fast rationale as --memory: a malformed or repeated entry must
    // exit MISUSE before any device work. Every other binding check (unknown name, start-device
    // name, one device bound twice) belongs to MultiDeviceConfigurationResolver, which can phrase
    // it against the trail's own `config.devices:`.
    val parsedDeviceBinds: Map<String, String>
    try {
      parsedDeviceBinds = parseDeviceBinds(deviceBinds)
    } catch (e: IllegalArgumentException) {
      Console.error("Error: ${e.message}")
      return TrailblazeExitCode.MISUSE.code
    }
    this.resolvedDeviceBinds = parsedDeviceBinds

    // A cast and a fan-out are different meanings of "several devices", and combining them has no
    // coherent reading: the bound companions would be reused by every leg of the fan-out, so the
    // same companion would be driven by two concurrent runs. Rejected rather than picked for the
    // user.
    //
    // `--configuration` is deliberately NOT rejected here, because it selects a cast without
    // binding anyone: a configuration declaring only a start device fans out safely. It can still
    // reach the collision above by way of a daemon-wide `TRAILBLAZE_DEVICE_BINDINGS`, but that
    // hazard predates these flags and belongs to the env var, so this guard doesn't claim to cover
    // it.
    if (parsedDeviceBinds.isNotEmpty() && (allDevices || explicitDevices.size > 1)) {
      reportCliError(
        verb = "Trail run",
        reason = "--bind cannot be combined with a multi-device fan-out " +
          (if (allDevices) "(--all-devices)" else "(--device named ${explicitDevices.size})"),
        hint = "--bind names the COMPANIONS of one multi-device run, whose start device is a single " +
          "--device. Run each device set as its own `trailblaze run` (they can run concurrently " +
          "against one daemon)",
      )
      return TrailblazeExitCode.MISUSE.code
    }

    // Resolve --device with a four-tier fallback that mirrors every other action command:
    //   1. Explicit `--device` flag (wins)
    //   2. TRAILBLAZE_DEVICE env var — pinned per-shell via
    //      `eval $(trailblaze device connect <platform>)` so an agent running a sequence
    //      of trails in one shell doesn't have to repeat `--device` on every call
    //   3. Autodetect when exactly one device is connected — closes the single-device
    //      OOBE gap (zero setup needed); emits a stderr notice so the user sees the pick
    //   4. Persisted `trailblaze config device` (legacy convenience for users who set
    //      a default device once via `trailblaze config`)
    //
    // `trail` (replay mode) still differs from `tool`/`step`/`snapshot`/`ask`/`verify` in
    // one respect — each replay spawns a fresh session rather than reattaching to the
    // shell's bound one — but the *device-id* should resolve the same way regardless.
    //
    // We don't use the shared `resolveDeviceOrErrorBlocking` here because `trail` has a
    // legitimate fifth tier (the persisted CLI config) the shared resolver doesn't know about.
    // When 2+ devices are connected and none is pinned, [resolveDevicesForFile] in the run loops
    // fails loud (emits `emitMultipleDevicesEnvelope`, exits MISUSE) asking for `--device` — same
    // as every other device command, instead of silently picking the first. It does NOT narrow by
    // the trail's declared platforms (a trail can run as natural language on any device, so those
    // aren't a hard target); only the explicit `--driver` / `--all-devices` signals narrow.
    //
    // The inlined tier order mirrors `resolveDeviceWithAutodetect`:
    //   1. `--device` flag (already handled above when non-blank)
    //   2. `TRAILBLAZE_DEVICE` env var
    //   3. This terminal's file-pin (added so `trailblaze device connect X` followed
    //      by `trailblaze run …` inherits the device — pre-fix, the resolver skipped
    //      straight from env to autodetect and a pinned multi-device shell hit the
    //      multi-device error)
    //   4. Autodetect (exactly one connected device)
    //   5. Workspace config's `cliDevicePlatform` (trail-runner-specific)
    //
    // Guard on `isNullOrBlank()` (not `== null`) so a stray `--device ""` /
    // `--device " "` falls through to env/pin/autodetect/config rather than being
    // forwarded to the runner verbatim — letting a blank string slip through
    // would surface as a cryptic "Device '' not found" mid-pipeline. Same
    // treatment `resolveCliDevice` applies to the env var.
    val port = parent.getEffectivePort()

    // Resolve a single DEFAULT device only when the user gave neither an explicit `--device` list
    // nor `--all-devices`. Same tiers as before: env var, shell pin, autodetect (single connected
    // device), persisted config. `Resolved` feeds the default; `Multiple` falls through so the
    // per-file target-aware selection can narrow (or fail loud) in the run loops.
    var autodetect: DeviceAutodetectResult? = null
    var defaultDevice: String? = null
    if (explicitDevices.isEmpty() && !allDevices) {
      defaultDevice = resolveCliDevice(null)
        ?: readShellPinDevice(port)
        ?: run {
          autodetect = runBlocking { autodetectSingleConnectedDevice(port) }
          val driverPlatform = driverType?.let { TrailblazeDriverType.fromString(it)?.platform }
          (autodetect as? DeviceAutodetectResult.Resolved)?.defaultFor(driverPlatform)?.also {
            reportAutodetectedDevice(it)
          }
        }
        ?: CliConfigHelper.readConfig()?.cliDevicePlatform?.also { defaultDeviceIsSavedPlatform = true }
    }
    // `--all-devices` needs the full connected list even when the tiers above didn't autodetect
    // (e.g. a device is pinned). Enumerate it now if we haven't already.
    if (allDevices && autodetect == null) {
      autodetect = runBlocking { autodetectSingleConnectedDevice(port) }
    }
    // `--all-devices` derives its whole workload from that enumeration, so if it failed (daemon
    // unreachable / list errored), fail as INFRA rather than letting it collapse to "no devices
    // connected" below. The non-all-devices paths tolerate a null list (they defer to downstream
    // device loading, which reports its own errors).
    (autodetect as? DeviceAutodetectResult.DaemonUnreachable)?.let { unreachable ->
      if (allDevices) {
        unreachable.reportIfOwed("daemon device listing failed — cannot resolve --all-devices")
        return TrailblazeExitCode.INFRA_FAILED.code
      }
      // The tolerance above assumes downstream device loading will answer, and for a daemon that
      // is DOWN it does: the connection is refused at once and that path reports it. A daemon that
      // let the pre-flight bound expire is the case the tolerance does not cover -- it accepts and
      // never answers, so downstream would wait out the full request deadline instead of failing.
      // Hence the narrow condition: fail fast only on the bound-expiry verdict.
      if (unreachable.starvedDaemonReason != null) {
        // `--no-daemon` never sends the run to the daemon; it stops it and runs in-process below.
        // The probe was only a device-resolution tier there, so a daemon that did not answer costs
        // that tier and nothing else -- failing the run would deny one that was about to work.
        if (defaultDevice == null && !noDaemon) {
          unreachable.reportIfOwed("daemon device listing failed — cannot resolve a device")
          return TrailblazeExitCode.INFRA_FAILED.code
        }
        // A device resolved from another tier (`cliDevicePlatform`, an explicit pin), so the run
        // can proceed -- but not in silence. The daemon it is about to use is the one that just
        // failed to answer, so the likeliest next event is a long stall; the reason belongs on
        // stderr where the user can act on it. Warning rather than an error envelope because this
        // run is still going ahead.
        Console.error("Warning: ${unreachable.starvedDaemonReason}")
      }
    }

    // The connected-device specs (fully-qualified), used by `--all-devices` fan-out and by the
    // multi-device narrowing when no default was pinned. Captured once here so the in-process and
    // daemon-delegated loops share the same list. See [resolveDevicesForFile].
    val connectedSpecs: List<String>? = when (val a = autodetect) {
      is DeviceAutodetectResult.Multiple -> a.specs
      is DeviceAutodetectResult.Resolved -> a.connectedSpecs
      else -> null
    }

    // Validate every argument: must exist and be either a recognized trail file
    // (`*.trail.yaml` or `blaze.yaml`) or a directory (expanded recursively below).
    for (file in trailFiles) {
      if (!file.exists()) {
        // Bad path → MISUSE (caller supplied a path that doesn't exist), not infra:
        // the daemon, device, and network are all irrelevant here.
        reportCliError(
          verb = "Trail run",
          target = file.absolutePath,
          reason = "trail file does not exist",
        )
        return TrailblazeExitCode.MISUSE.code
      }
      if (file.isDirectory) continue
      if (!file.isFile) {
        reportCliError(
          verb = "Trail run",
          target = file.absolutePath,
          reason = "not a regular file or directory",
        )
        return TrailblazeExitCode.MISUSE.code
      }
      if (!TrailRecordings.isTrailFile(file.name)) {
        reportCliError(
          verb = "Trail run",
          target = file.name,
          reason = "expected a trail file (${TrailRecordings.DOT_TRAIL_DOT_YAML_FILE_SUFFIX} or blaze.yaml)",
        )
        return TrailblazeExitCode.MISUSE.code
      }
    }

    // Check if a daemon is already running — delegate to it to avoid starting a second
    // Gradle JVM. This is critical for CI where multiple trails run sequentially.
    // --no-daemon skips this check and always runs in-process.
    val daemonPort = parent.getEffectivePort()
    val daemon = DaemonClient(port = daemonPort)
    val verifyDeviceCleanup = verifyDeviceCleanup(System::getenv)
    val daemonRunning = !noDaemon && daemon.isRunningBlocking()
    if (verifyDeviceCleanup && !daemonRunning) {
      reportCliError(
        verb = "Trail run",
        reason = "$VERIFY_DEVICE_CLEANUP_ENV_VAR requires a running daemon",
        hint = "start the daemon with `trailblaze app start` and run without --no-daemon",
      )
      return TrailblazeExitCode.INFRA_FAILED.code
    }
    if (!noDaemon) {
      if (daemonRunning) {
        // The CLI and daemon can come from different JARs after an in-place version switch.
        // Surface the server's identity before delegating so the version that will actually run
        // the trail is visible even when the status endpoint is from an older daemon.
        val daemonStatus = daemon.getStatusBlocking()
        Console.info(daemonVersionLine(daemonStatus, daemonPort))
        // The invocation is correct here and the environment isn't, so this is INFRA_FAILED, not
        // MISUSE — a calling shell must be able to tell "restart your daemon" from "fix your flags".
        val capabilities = { daemonStatus?.capabilities }
        if (verifyDeviceCleanup && CliDaemonCapabilities.VERIFIED_DEVICE_CLEANUP !in capabilities().orEmpty()) {
          reportCliError(
            verb = "Trail run",
            reason = "the daemon does not support verified device cleanup",
            hint = "restart the daemon with the current build",
          )
          return TrailblazeExitCode.INFRA_FAILED.code
        }
        val delegationRejection = perRunDeviceBindingsRejection(
          requestsPerRunDeviceBindings =
            parsedDeviceBinds.isNotEmpty() || deviceConfiguration != null,
          daemonCapabilities = capabilities,
        ) ?: snapshotBaselineRejection(
          requestsSnapshotBaseline = resolvedSnapshotBaseline() != null,
          daemonCapabilities = capabilities,
        ) ?: deviceClassifierRejection(
          requestsDeviceClassifier = resolvedDeviceClassifierOverride.isNotEmpty(),
          daemonCapabilities = capabilities,
        ) ?: trailheadReuseRejection(
          requestsTrailheadReuse = trailheadReuse != null,
          daemonCapabilities = capabilities,
        ) ?: workspaceTrailmapsRejection(
          callerHasWorkspaceTrailmaps = ServedTrailmaps.hasWorkspaceTrailmaps(
            CliCallerContext.callerCwd(),
            callerConfigDir(),
          ),
          daemonCapabilities = capabilities,
        )
        delegationRejection?.let { rejection ->
          reportCliError(
            verb = "Trail run",
            reason = rejection,
            hint = "restart the daemon so it picks up this build (`trailblaze --stop`, then " +
              "re-run), or run in-process with --no-daemon",
          )
          return TrailblazeExitCode.INFRA_FAILED.code
        }
        return delegateToDaemon(
          daemon,
          explicitDevices,
          defaultDevice,
          connectedSpecs,
          capabilities,
        )
      }
    } else if (daemon.isRunningBlocking()) {
      // Shut down existing daemon so this process can bind the port.
      Console.info("Shutting down existing daemon on port $daemonPort...")
      daemon.shutdownBlocking()
    }

    // Build the execution plan up front: expand directories, parse each trail's config once,
    // apply --tags, classify `skip:` markers. Doing this before the run lets the "Running
    // N trail file(s)" header reflect the actual workload (post-filter) rather than the
    // raw argument count. Device classifiers feed [findBestTrailResourcePath] so a directory
    // containing both `blaze.yaml` and a classifier-matched recording resolves to the
    // recording (no LLM call), not both. The resolver probes the OS (xcrun/adb) so a
    // `--device ios/<UDID>` pointing at an iPhone sim yields `[ios, iphone]` and picks
    // `ios-iphone.trail.yaml` — closing the load-vs-save filename gap the runtime save
    // path has been writing recordings for.
    //
    // The plan (directory expansion + skip/tags) resolves against a single representative device:
    // the one target when there is exactly one (a single `--device` or the resolved default), else
    // empty (a fan-out run is device-agnostic at plan time, same as today's multi-device case).
    val planDevice: String? = when {
      explicitDevices.size == 1 -> explicitDevices.single()
      explicitDevices.isEmpty() -> defaultDevice
      else -> null
    }
    val deviceClassifiers = try {
      DeviceClassifierResolver.planOverride(
        detected = DeviceClassifierResolver.resolveFromSpec(planDevice),
        requested = resolvedDeviceClassifierOverride,
      )
    } catch (e: IllegalArgumentException) {
      reportCliError(verb = "Trail run", reason = e.message.orEmpty())
      return TrailblazeExitCode.MISUSE.code
    }
    if (deviceClassifiers.isNotEmpty()) {
      Console.info("Device classifiers: ${deviceClassifiers.joinToString(", ") { it.classifier }}")
    }
    // Skip/tags resolve against the device classifiers, or — for a `--driver`-only run with no
    // `--device` — the driver's platform classifier. Logged symmetrically with the device line
    // above so "why was my trail (not) skipped?" is answerable straight from the run output.
    val configClassifiers = deviceClassifiers.ifEmpty { DeviceClassifierResolver.fromDriver(driverType) }
    if (deviceClassifiers.isEmpty() && configClassifiers.isNotEmpty()) {
      Console.info("Skip/tags classifiers (from --driver): ${configClassifiers.joinToString(", ") { it.classifier }}")
    }
    val plan = planTrailExecution(
      trailFiles,
      includeTags,
      deviceClassifiers,
      configClassifiers = configClassifiers,
      deviceConfiguration = deviceConfiguration,
      bindsCompanionDevices = bindsCompanionDevices(),
      boundDeviceNames = boundDeviceNames(),
    )
    if (plan.filteredOutByTag > 0) {
      Console.info("Filtered ${plan.filteredOutByTag} trail(s) by --tags")
    }
    if (plan.items.isEmpty()) {
      Console.info("No trail files to run after filtering. Exiting.")
      return TrailblazeExitCode.SUCCESS.code
    }
    Console.info("Running ${plan.items.size} trail file(s)")
    Console.info(SECTION_DIVIDER)

    var passed = 0
    var failed = 0
    var skipped = 0
    // Track the "worst" per-file exit code so a batch with one INFRA failure and
    // one ASSERTION failure exits 2 (INFRA), but a batch with only ASSERTION
    // failures exits 1. Without this, the final `exitProcess` below would
    // collapse every non-zero outcome into INFRA_FAILED and defeat the split.
    var worstExitCode = TrailblazeExitCode.SUCCESS.code
    val allNewSessionIds = mutableListOf<SessionId>()
    // This run's skips, collected the same way as its session ids: the logs dir accumulates skip
    // records across runs, so the report has to be told which ones belong to the run it describes.
    val newSkips = mutableListOf<SkippedTrail>()

    // Initialize the app once for all files
    val app = parent.appProvider()

    // Apply port overrides from env vars / saved settings
    if (parent.hasPortOverride()) {
      app.applyPortOverrides(httpPort = parent.getEffectivePort(), httpsPort = parent.getEffectiveHttpsPort())
    }
    app.ensureServerRunning()

    // Register shutdown hook for Ctrl+C
    Runtime.getRuntime().addShutdownHook(Thread {
      cancelled = true
      Console.info("\n\nExecution stopped by user.")
    })

    for ((index, item) in plan.items.withIndex()) {
      if (cancelled) break
      val total = plan.items.size
      when (item) {
        is TrailExecutionItem.Skip -> {
          Console.info("\n[${index + 1}/$total] Skipping: ${item.file.name}")
          Console.info(ITEM_DIVIDER)
          Console.info("Skipped: ${item.reason}")
          recordSkip(app.deviceManager.logsRepo.logsDir, item, configClassifiers, noLogging)
            ?.let { newSkips.add(it) }
          skipped++
        }
        is TrailExecutionItem.Run -> {
          val deviceSpecs = resolveRunDeviceSpecsOrReport(
            item.file, "${index + 1}/$total", explicitDevices, defaultDevice, connectedSpecs,
          )
          if (deviceSpecs == null) {
            failed++
            worstExitCode = chooseWorseExitCode(worstExitCode, TrailblazeExitCode.MISUSE.code)
            continue
          }
          // One run per resolved device (usually one; several with --device a,b / --all-devices).
          for (deviceSpec in withReruns(deviceSpecs)) {
            if (cancelled) break
            val runLabel = if (deviceSpecs.size > 1) {
              "${item.file.name} on ${deviceSpec ?: "default device"}"
            } else {
              item.file.name
            }
            Console.info("\n[${index + 1}/$total] Running: $runLabel")
            Console.info(ITEM_DIVIDER)
            val (exitCode, sessionIds) = runSingleTrailFile(item.file, deviceSpec, app)
            lastRun = sessionIds.lastOrNull()?.let {
              FinishedRun(
                passed = exitCode == TrailblazeExitCode.SUCCESS.code,
                sessionDir = File(app.deviceManager.logsRepo.logsDir, it.value),
              )
            }
            allNewSessionIds.addAll(sessionIds)
            if (exitCode == TrailblazeExitCode.SUCCESS.code) {
              passed++
              // Save recording to trail source directory on success — gating delegated to
              // shouldSaveRecording so all three call sites (this one, the daemon delegate
              // below, and the in-process generation inside runSingleTrailFile) share one
              // heuristic and can't drift.
              if (sessionIds.isNotEmpty()) {
                val logsRepo = app.deviceManager.logsRepo
                for (sessionId in sessionIds) {
                  val sessionInfo = logsRepo.getSessionInfo(sessionId)
                  val classifiers = sessionInfo
                    ?.trailblazeDeviceInfo?.classifiers?.map { it.classifier } ?: emptyList()
                  saveRecordingAfterPass(
                    item.file,
                    sessionId,
                    classifiers,
                    sessionInfo?.selectedDeviceConfiguration,
                    logsRepo.logsDir,
                    // runSingleTrailFile already generated this session's recording.
                    generateRecording = false,
                  )
                }
              }
            } else {
              failed++
              worstExitCode = chooseWorseExitCode(worstExitCode, exitCode)
            }
          }
        }
      }
    }

    // Print summary
    Console.info("\n" + SECTION_DIVIDER)
    Console.info("Results: $passed passed, $failed failed, $skipped skipped (${passed + failed} run(s) across ${plan.items.size} trail file(s))")

    writeVisibleStrings(allNewSessionIds.map { it to app.deviceManager.logsRepo.logsDir })

    // Generate combined report
    if (!noReport && allNewSessionIds.isNotEmpty()) {
      try {
        val logsRepo = app.deviceManager.logsRepo
        // Before the HTML, as `trailblaze report` does, so this report shows the runs' warnings too. No
        // streams pass runs here, so a stream that fails is this pass's to report.
        writeRunWarnings(allNewSessionIds.map { File(logsRepo.logsDir, it.value) }, streamsReported = false)
        val reportGenerator = app.createCliReportGenerator()
        reportGenerator.printSummary(logsRepo, allNewSessionIds)
        reportGenerator.generateHtmlReports(
          logsRepo,
          allNewSessionIds,
          fullEventPayloads = fullReportPayloads,
          skips = newSkips,
        ).let { report ->
          if (report != null) {
            Console.info("\nReport: ${report.fileUrl()}")
          } else {
            Console.error("\nReport generation failed — see the output above. The trail results are unaffected.")
          }
        }
      } catch (e: Exception) {
        Console.error("Failed to generate report: ${e.message}")
      }
    }

    // Generate markdown report if --markdown was specified
    if (markdown && allNewSessionIds.isNotEmpty()) {
      try {
        val logsRepo = app.deviceManager.logsRepo
        val reportGenerator = app.createCliReportGenerator()
        val markdownFile = reportGenerator.generateMarkdownReport(logsRepo, allNewSessionIds)
        if (markdownFile != null) {
          Console.info("Markdown: ${markdownFile.fileUrl()}")
        }
      } catch (e: Exception) {
        Console.error("Failed to generate markdown report: ${e.message}")
      }
    }

    exitProcess(finalExitCode(if (failed > 0) worstExitCode else TrailblazeExitCode.SUCCESS.code))
  }

  /**
   * Delegates trail execution to a running daemon via HTTP, one file at a time.
   *
   * This avoids starting a second Gradle JVM — the daemon already has device
   * discovery, LLM config, and the trail runner ready to go.
   *
   * [explicitDevices], [defaultDevice], and [connectedSpecs] are threaded from [call] so per-file
   * device selection (incl. `--device a,b` / `--all-devices` fan-out) is identical to the
   * in-process path.
   */
  private fun delegateToDaemon(
    daemon: DaemonClient,
    explicitDevices: List<String>,
    defaultDevice: String?,
    connectedSpecs: List<String>?,
    daemonCapabilities: () -> Set<String>?,
  ): Int {
    // Same plan-then-iterate shape as the in-process path so the daemon-delegated and
    // in-process flows produce identical headers, filter counts, and summaries. Device
    // discovery via xcrun/adb is read-only OS state — safe to run from this client
    // process even while the daemon is using the same devices for execution.
    val planDevice: String? = when {
      explicitDevices.size == 1 -> explicitDevices.single()
      explicitDevices.isEmpty() -> defaultDevice
      else -> null
    }
    val deviceClassifiers = try {
      DeviceClassifierResolver.planOverride(
        detected = DeviceClassifierResolver.resolveFromSpec(planDevice),
        requested = resolvedDeviceClassifierOverride,
      )
    } catch (e: IllegalArgumentException) {
      reportCliError(verb = "Trail run", reason = e.message.orEmpty())
      return TrailblazeExitCode.MISUSE.code
    }
    if (deviceClassifiers.isNotEmpty()) {
      Console.info("Device classifiers: ${deviceClassifiers.joinToString(", ") { it.classifier }}")
    }
    // Skip/tags resolve against the device classifiers, or — for a `--driver`-only run with no
    // `--device` — the driver's platform classifier. Logged symmetrically with the device line
    // above so "why was my trail (not) skipped?" is answerable straight from the run output.
    val configClassifiers = deviceClassifiers.ifEmpty { DeviceClassifierResolver.fromDriver(driverType) }
    if (deviceClassifiers.isEmpty() && configClassifiers.isNotEmpty()) {
      Console.info("Skip/tags classifiers (from --driver): ${configClassifiers.joinToString(", ") { it.classifier }}")
    }
    val plan = planTrailExecution(
      trailFiles,
      includeTags,
      deviceClassifiers,
      configClassifiers = configClassifiers,
      deviceConfiguration = deviceConfiguration,
      bindsCompanionDevices = bindsCompanionDevices(),
      boundDeviceNames = boundDeviceNames(),
    )
    if (plan.filteredOutByTag > 0) {
      Console.info("Filtered ${plan.filteredOutByTag} trail(s) by --tags")
    }
    if (plan.items.isEmpty()) {
      Console.info("No trail files to run after filtering. Exiting.")
      return TrailblazeExitCode.SUCCESS.code
    }
    // The up-front gate sees only --bind/--configuration, but a mixed or multi-configuration trail
    // also forwards this shell's TRAILBLAZE_DEVICE_BINDINGS (delegatedDeviceBindings), which a daemon predating per-run
    // bindings would drop and run single-device. Which trails forward is known only once planned.
    perRunDeviceBindingsRejection(
      requestsPerRunDeviceBindings = forwardsEnvironmentBindings(
        runFiles = plan.items.filterIsInstance<TrailExecutionItem.Run>().map { it.file },
        explicitBindings = parsedDeviceBinds(),
        rawEnvironmentBindings = System.getenv(DEVICE_BINDINGS_ENV_VAR),
      ),
      daemonCapabilities = daemonCapabilities,
    )?.let { rejection ->
      reportCliError(
        verb = "Trail run",
        reason = "a mixed or multi-configuration trail carries this shell's " +
          "$DEVICE_BINDINGS_ENV_VAR on its run request, " +
          "but $rejection",
        hint = "restart the daemon so it picks up this build (`trailblaze --stop`, then " +
          "re-run), or run in-process with --no-daemon",
      )
      return TrailblazeExitCode.INFRA_FAILED.code
    }
    Console.info("Delegating ${plan.items.size} trail file(s) to running Trailblaze daemon...")
    Console.info(SECTION_DIVIDER)

    var passed = 0
    var failed = 0
    var skipped = 0
    // Each delegated run and the directory the daemon wrote it into, so the visible-strings
    // artifact lands on this path too. Collected rather than written inline because several runs
    // can share one directory and each one costs a LogsRepo.
    val delegatedSessions = mutableListOf<Pair<SessionId, File>>()
    // Same per-file worst-code tracking as the in-process path above. The daemon
    // RPC signals a partial failure class (`response.errorKind`): a daemon-side
    // MISUSE rejection maps to MISUSE via daemonRunFailureExitCode, and a run the
    // client lost sight of (poll timeout, daemon unreachable) maps to INFRA. Other attempted
    // runs don't yet carry an ASSERTION-vs-INFRA distinction from this side; those
    // map to ASSERTION_FAILED so a real trail-assertion failure stays
    // distinguishable from a daemon outage (which surfaces as an exception from
    // `daemon.runSync` and routes to INFRA via the IO envelope). When the daemon
    // RPC grows a full typed exit code in its response, swap this in.
    var worstExitCode = TrailblazeExitCode.SUCCESS.code

    runCanceller = { daemon.currentRunId?.let { daemon.cancelRunBlocking(it) } ?: false }

    // Register Ctrl+C handler to cancel the in-flight daemon run
    Runtime.getRuntime().addShutdownHook(Thread {
      val runId = daemon.currentRunId
      if (runId != null) {
        Console.info("\nCancelling run...")
        daemon.cancelRunBlocking(runId)
      }
    })

    // Fallback logs dir for this client process, which never opens a LogsRepo of its own on the
    // delegated path. A run's own response carries the directory the daemon actually wrote into
    // and wins over this; it is only absent from an older daemon, and for a skip, which no daemon
    // run produced. Resolved once — the config constructor builds the full settings and
    // recorded-trails repos, too heavy for the per-trail loop.
    val daemonLogsDir = parent.configProvider().logsDir

    // Capture is handled by the daemon's DesktopYamlRunner — running two screenrecord/simctl
    // processes on the same device causes conflicts, so we skip capture in the CLI delegate path.
    trails@ for ((index, item) in plan.items.withIndex()) {
      val total = plan.items.size
      when (item) {
        is TrailExecutionItem.Skip -> {
          Console.info("\n[${index + 1}/$total] Skipping: ${item.file.name}")
          Console.info(ITEM_DIVIDER)
          Console.info("Skipped: ${item.reason}")
          recordSkip(daemonLogsDir, item, configClassifiers, noLogging)
          skipped++
        }
        is TrailExecutionItem.Run -> {
          val file = item.file
          val deviceSpecs = resolveRunDeviceSpecsOrReport(
            file, "${index + 1}/$total", explicitDevices, defaultDevice, connectedSpecs,
          )
          if (deviceSpecs == null) {
            failed++
            worstExitCode = chooseWorseExitCode(worstExitCode, TrailblazeExitCode.MISUSE.code)
            continue
          }
          // One daemon run per resolved device (usually one; several with --device a,b / --all-devices).
          for (resolvedDeviceSpec in withReruns(deviceSpecs)) {
            val runLabel = if (deviceSpecs.size > 1) {
              "${file.name} on ${resolvedDeviceSpec ?: "default device"}"
            } else {
              file.name
            }
            Console.info("\n[${index + 1}/$total] Running: $runLabel")
            Console.info(ITEM_DIVIDER)

            val rawYaml = file.readText()
            val yamlContent = yamlToRun(TrailYamlTemplateResolver.resolve(rawYaml, file))
            val testName = testNameOverride?.trim()?.takeIf { it.isNotBlank() } ?: deriveTestName(file)

            // Surface the effective replay-vs-AI mode to the user before the run kicks off.
            // See [logReplayModeBanner] for the three-state rationale and wording.
            val effectiveUseRecordedSteps = resolveUseRecordedSteps(yamlContent)
            logReplayModeBanner(file, yamlContent, effectiveUseRecordedSteps)

            // Bind parameterized-trail args against this trail's declaration before dispatch, so a
            // missing required arg / unknown arg / bad value fails MISUSE without reaching the daemon.
            // A trail that fails to PARSE skips the bind and is submitted as-is: the daemon-side
            // decode owns that failure (counted as one failed file, same as the in-process path) —
            // an uncaught throw here would abort the whole batch, and a bind against a null
            // declaration would misreport the parse error as "declares no `config.args:`".
            val declaredArgsOrParseFailure = runCatching {
              createTrailblazeYaml().extractTrailConfig(yamlContent)?.args
            }
            val initialArgs = declaredArgsOrParseFailure.fold(
              onSuccess = { declared -> boundArgsWireOrReport(declaredArgs = declared, target = file.name) },
              onFailure = { emptyMap() },
            )
            if (initialArgs == null) {
              failed++
              worstExitCode = chooseWorseExitCode(worstExitCode, TrailblazeExitCode.MISUSE.code)
              continue
            }

            val sessionId = SessionId.pinnedFor(testName)
            val request = delegatedRunRequest(
              file = file,
              yamlContent = yamlContent,
              testName = testName,
              deviceSpec = resolvedDeviceSpec,
              useRecordedSteps = effectiveUseRecordedSteps,
              initialArgs = initialArgs,
              originalYaml = rawYaml,
              sessionId = sessionId,
            )
            cancelledInFlight = false
            sessionStarting(File(daemonLogsDir, sessionId.value))

            var lastProgress: String? = null
            val response = daemon.runSync(request) { progress ->
              Console.info(progress)
              lastProgress = progress
            }

            // Before the pass/fail split: a failed run still captured screens, and its strings are
            // exactly what someone comparing against a green run wants to read.
            val abandoned = DaemonClient.abandonedForNoProgress(response)
            val verifyCleanup = request.handlesUnsafeDeviceVerdict
            val unsafeDevice = verifyCleanup && response.deviceUnsafeToReuse
            val cancelledAfterRelease = daemon.lastRunCancelledAfterRelease
            response.sessionId?.let { delegatedSessions += SessionId(it) to sessionLogsDir(response, daemonLogsDir) }
            lastRun = response.sessionId?.let {
              val cancelledHere = !response.success && !unsafeDevice && cancelledByThisClient()
              FinishedRun(
                passed = response.success,
                sessionDir = File(sessionLogsDir(response, daemonLogsDir), it),
                cancelled = cancelledHere,
                release = when {
                  unsafeDevice -> DaemonClient.RunRelease.UNSAFE_TO_REUSE
                  cancelledAfterRelease -> DaemonClient.RunRelease.LET_GO
                  else -> null
                },
                cancelledExternally = cancelledAfterRelease && !cancelledHere,
              )
            } ?: if (abandoned) {
              // The daemon names no session for a run this client gave up on, but it ran in the
              // one this client pinned for it, under the daemon's logs directory.
              val runId = daemon.lastRunId
              FinishedRun(
                passed = false,
                sessionDir = File(sessionLogsDir(response, daemonLogsDir), sessionId.value),
                abandoned = response.error,
                abandonedAtMs = daemon.lastRunAbandonedAtMs ?: System.currentTimeMillis(),
                letGo = runId?.let { id -> { daemon.runReleaseBlocking(id, verifyCleanup) } },
              )
            } else if (unsafeDevice) {
              FinishedRun(
                passed = false,
                sessionDir = File(sessionLogsDir(response, daemonLogsDir), sessionId.value),
                release = DaemonClient.RunRelease.UNREACHABLE,
              )
            } else if (cancelledByThisClient()) {
              // Cancelled by this client: it ran in the pinned session, which may still be cleaning up.
              val runId = daemon.lastRunId
              FinishedRun(
                passed = false,
                sessionDir = File(sessionLogsDir(response, daemonLogsDir), sessionId.value),
                letGo = runId?.let { id -> { daemon.runReleaseBlocking(id, verifyCleanup) } },
                cancelled = true,
              )
            } else {
              null
            }

            if (response.success) {
              Console.info("✅ PASSED")
              passed++
              // Generate recording from session logs, then save to trail source directory —
              // gating delegated to shouldSaveRecording. See the in-process loop above and
              // the mirror site inside runSingleTrailFile below for the full heuristic.
              val sid = response.sessionId
              if (sid != null) {
                saveRecordingAfterPass(
                  file,
                  SessionId(sid),
                  response.deviceClassifiers,
                  response.selectedDeviceConfiguration,
                  sessionLogsDir(response, daemonLogsDir),
                  generateRecording = true,
                )
              }
            } else {
              val err = response.error ?: "Unknown error"
              if (failureBodyAlreadyStreamed(lastProgress, err)) {
                Console.error("❌ FAILED")
              } else {
                Console.error("❌ FAILED: $err")
              }
              failed++
              worstExitCode = chooseWorseExitCode(worstExitCode, daemonRunFailureExitCode(response).code)
              val needsRelease = verifyCleanup && !unsafeDevice && (abandoned || lastRun?.cancelled == true)
              if (needsRelease && lastRun?.release == null) {
                lastRun = lastRun?.let { it.copy(release = awaitRunRelease(it)) }
              }
              if (unsafeDevice || (needsRelease && lastRun?.release != DaemonClient.RunRelease.LET_GO)) {
                worstExitCode = chooseWorseExitCode(worstExitCode, TrailblazeExitCode.INFRA_FAILED.code)
                runAgain(lastRun)
                Console.error("Stopping because device cleanup could not be verified.")
                break@trails
              }
            }
          }
        }
      }
    }

    writeVisibleStrings(delegatedSessions)

    Console.info("\n" + SECTION_DIVIDER)
    Console.info("Results: $passed passed, $failed failed, $skipped skipped (${passed + failed} run(s) across ${plan.items.size} trail file(s))")
    // Match the success marker emitted by the in-process path at the per-file `onComplete`
    // site, so `./trailblaze run <file>` prints the same phrase regardless of whether it
    // runs in-process or via the daemon. Suppress the marker when nothing actually ran
    // (e.g., every trail was skipped) — exit-code 0 is still correct but the phrase would
    // mis-imply work was done.
    if (failed == 0 && passed > 0) {
      Console.info("\n✅ Trail completed successfully!")
    }

    // Flush output before exiting so error messages are visible in CI logs
    System.out.flush()
    System.err.flush()
    exitProcess(finalExitCode(if (failed > 0) worstExitCode else TrailblazeExitCode.SUCCESS.code))
  }

  /**
   * Returns true when the run's terminal error body was already streamed via the
   * progress callback. The runner emits the failure exception as a
   * `[<device>] Error: <body>` progress message AND sets the same `<body>` on
   * `response.error` / `TrailExecutionResult.Failed.errorMessage` — without
   * this guard the `❌ FAILED:` line reprinted the full multi-line status
   * block (prompt JSON, Status Type, Status JSON) verbatim.
   *
   * Matches when the trimmed progress message ENDS WITH the trimmed error
   * body. The streamed progress is `[<device>] Error: <body>` and the
   * response error is `<body>` alone, so a suffix match against the full
   * body is strictly stronger than a first-line `contains` check (which
   * would false-positive when a generic first line — "Error", "Failed",
   * "Timeout" — appears anywhere in the progress stream). Prefix tolerance
   * for the `[<device>] Error: ` head comes for free from `endsWith`.
   */
  internal fun failureBodyAlreadyStreamed(lastProgress: String?, error: String): Boolean {
    if (lastProgress.isNullOrBlank() || error.isBlank()) return false
    val trimmedError = error.trim()
    return trimmedError.isNotEmpty() && lastProgress.trim().endsWith(trimmedError)
  }

  /**
   * Resolve which device spec(s) a plan item runs on, handling the non-runnable outcomes inline so
   * the in-process and daemon-delegated loops share identical fail-loud behavior: on
   * [TrailDeviceSelection.Ambiguous] / [TrailDeviceSelection.NoDevices] it prints the item header
   * plus the matching error envelope and returns `null` (the caller counts a MISUSE failure and
   * skips the item). On success it returns the spec(s) to run — one per device (a `null` element
   * means "let downstream device loading resolve it").
   */
  private fun resolveRunDeviceSpecsOrReport(
    file: File,
    indexLabel: String,
    explicitDevices: List<String>,
    defaultDevice: String?,
    connectedSpecs: List<String>?,
  ): List<String?>? =
    when (
      val selection =
        resolveDevicesForFile(file, explicitDevices, allDevices, defaultDevice, driverType, connectedSpecs)
    ) {
      is TrailDeviceSelection.Resolved -> selection.deviceSpecs
      is TrailDeviceSelection.Ambiguous -> {
        Console.info("\n[$indexLabel] ${file.name}")
        Console.info(ITEM_DIVIDER)
        if (allDevices) {
          // Under `--all-devices`, Ambiguous specifically means "none of the connected devices
          // match the trail's supported platforms" (the zero-connected case is NoDevices). The
          // "pick one of several" envelope would misdescribe that, so report the real reason.
          reportCliError(
            verb = "Trail run",
            reason = "no connected device matches the trail's supported platforms",
            hint = "connect a supported device, or pass `--device <spec>` to run one anyway " +
              "(natural-language mode): ${selection.candidateSpecs.joinToString(", ")}",
          )
        } else {
          emitMultipleDevicesEnvelope(verb = "Trail run", specs = selection.candidateSpecs)
        }
        null
      }
      TrailDeviceSelection.NoDevices -> {
        Console.info("\n[$indexLabel] ${file.name}")
        Console.info(ITEM_DIVIDER)
        emitNoDevicesEnvelope(verb = "Trail run")
        null
      }
    }

  /**
   * Per-file device selection for `run`, applied in both the in-process and daemon-delegated
   * loops so they behave identically. Defers web/compose (virtual-device) trails to downstream
   * routing, then — for real devices — resolves the platform filter from explicit signals only
   * (`--driver`'s platform, or the trail's declared platforms under `--all-devices`) and delegates
   * the actual choice to the pure [TrailDeviceSelector.selectDevicesToRun].
   */
  internal fun resolveDevicesForFile(
    file: File,
    explicitDevices: List<String>,
    allDevices: Boolean,
    defaultDevice: String?,
    driverType: String?,
    connectedSpecs: List<String>?,
    savedDefault: Boolean = defaultDeviceIsSavedPlatform,
  ): TrailDeviceSelection {
    val driverPlatform = driverType?.let { TrailblazeDriverType.fromString(it)?.platform }

    // Read the trail's declared platforms whenever the choice depends on them: no `--device` /
    // `--driver`, AND at least one autodetected real device (`connectedSpecs` non-empty). That
    // covers (a) routing a web/compose trail to its virtual device regardless of the connected
    // mobile devices — single OR several — and (b) narrowing an `--all-devices` fan-out. The
    // 0-device and explicitly-pinned paths (`connectedSpecs == null`) skip the read: they defer
    // downstream or honor the pin below. `--device` / `--driver` also skip it.
    val needsTrailPlatforms = driverPlatform == null && explicitDevices.isEmpty() &&
      !connectedSpecs.isNullOrEmpty()
    val trailPlatforms: Set<TrailblazeDevicePlatform>? = if (needsTrailPlatforms) {
      val yaml = runCatching {
        TrailYamlTemplateResolver.resolve(file.readText(), file)
      }.getOrNull()
      // Unreadable trail with real devices attached → no basis to route/narrow → ask for --device.
      if (yaml == null) {
        Console.log(
          "[device-select] couldn't read ${file.name} to determine supported platforms; " +
            "asking for an explicit --device among $connectedSpecs",
        )
        return TrailDeviceSelection.Ambiguous(connectedSpecs)
      }
      supportedPlatformsForTrail(yaml)
    } else {
      null
    }

    // A web/compose trail runs on a virtual device that downstream device loading provisions on
    // demand, independent of the connected real devices autodetect enumerates — mirroring
    // `loadConnectedDevices`, which already ignores real devices for WEB/COMPOSE. So defer to
    // downstream routing uniformly (whether 1 or several mobile devices are attached) rather than
    // pinning the autodetected mobile device or failing on the device count.
    if (trailPlatforms != null && trailPlatforms.isNotEmpty() &&
      trailPlatforms.all { it.usesVirtualDevice }
    ) {
      Console.log(
        "[device-select] ${file.name}: web/compose trail → deferring to downstream " +
          "virtual-device routing (ignoring connected real devices $connectedSpecs)",
      )
      return TrailDeviceSelection.Resolved(listOf(null))
    }

    // The saved default platform is machine-wide: only `trailblaze config device` sets it, so it
    // can be stale, or another user's choice, in this terminal. It stays a valid choice (a trail
    // runs as natural language anywhere), so it is honored -- but when the trail declares other
    // platforms, say so up front, before recorded steps fail to replay on a device they weren't
    // recorded for.
    if (savedDefault && defaultDevice != null && driverPlatform == null && explicitDevices.isEmpty()) {
      val declared = trailPlatforms ?: runCatching {
        supportedPlatformsForTrail(TrailYamlTemplateResolver.resolve(file.readText(), file))
      }.getOrNull()
      val savedPlatform = TrailblazeDevicePlatform.fromString(defaultDevice.substringBefore('/'))
      if (savedPlatform != null && !declared.isNullOrEmpty() && savedPlatform !in declared) {
        Console.error(
          "Warning: running ${file.name} on the saved default platform " +
            "'${savedPlatform.name.lowercase()}' (from `trailblaze config device`), but it is for " +
            "${ToolAvailabilityMessages.platformList(declared)}. Pass `--device <spec>` to choose a device, " +
            "or clear the default with `trailblaze config device unset`.",
        )
      }
    }

    // The platform filter applied to the connected set comes ONLY from explicit signals:
    //  - `--driver` forces a single platform → narrow the pick to it.
    //  - `--all-devices` fans out across the trail's declared platforms.
    // The bare default path deliberately does NOT narrow by the trail's declared platforms: a
    // trail runs as natural language on any device where it has no recording, so those platforms
    // aren't a hard target — merely where recordings exist. With 2+ devices connected and no
    // explicit choice we therefore ask for `--device` (like `snapshot`/`tool`) rather than guess
    // which device the author meant. Empty `supported` = "any", so the pure selector's single-vs-
    // several check below becomes a strict connected-device-count check on the default path.
    val supported: Set<TrailblazeDevicePlatform> = when {
      driverPlatform != null -> setOf(driverPlatform)
      allDevices -> trailPlatforms.orEmpty()
      else -> emptySet()
    }
    val selection =
      TrailDeviceSelector.selectDevicesToRun(explicitDevices, allDevices, defaultDevice, connectedSpecs, supported)
    // Trace how a multi-device shell was resolved so a CI run's device choice is debuggable.
    if (!connectedSpecs.isNullOrEmpty() && connectedSpecs.size > 1) {
      when (selection) {
        is TrailDeviceSelection.Resolved ->
          Console.log(
            "[device-select] ${file.name}: ${connectedSpecs.size} devices connected → running on " +
              selection.deviceSpecs.joinToString(", ") { it ?: "<default>" },
          )
        is TrailDeviceSelection.Ambiguous ->
          Console.log("[device-select] ${file.name}: ambiguous among ${selection.candidateSpecs}; asking for --device")
        is TrailDeviceSelection.NoDevices -> Unit
      }
    }
    return selection
  }

  /**
   * The set of device platforms a trail declares support for. Delegates to the shared
   * [TrailDeviceSelector.supportedPlatformsForTrail] with this process's full tool codec.
   */
  internal fun supportedPlatformsForTrail(yaml: String): Set<TrailblazeDevicePlatform> =
    TrailDeviceSelector.supportedPlatformsForTrail(createTrailblazeYaml(), yaml)

  /**
   * Builds the list of available devices for trail execution.
   *
   * Compose and web trails use virtual devices (no scanning needed).
   * Mobile trails scan for physically connected Android/iOS devices.
   * Returns null (after printing an error) if no devices are found.
   */
  private fun loadConnectedDevices(
    trailDriverType: TrailblazeDriverType?,
    trailPlatform: TrailblazeDevicePlatform?,
    app: TrailblazeDesktopApp,
    composePort: Int,
  ): List<TrailblazeConnectedDeviceSummary>? {
    if (trailDriverType == TrailblazeDriverType.COMPOSE) {
      Console.log("Detected compose trail — using Compose RPC driver (port $composePort)")
      return listOf(
        TrailblazeConnectedDeviceSummary(
          trailblazeDriverType = TrailblazeDriverType.COMPOSE,
          instanceId = "compose",
          description = "Compose (RPC)",
        ),
      )
    }
    if (trailPlatform == TrailblazeDevicePlatform.WEB) {
      Console.info("Detected web trail — using Playwright browser")
      return listOf(
        TrailblazeConnectedDeviceSummary(
          trailblazeDriverType = TrailblazeDriverType.PLAYWRIGHT_NATIVE,
          instanceId = TrailblazeDeviceManager.PLAYWRIGHT_NATIVE_INSTANCE_ID,
          description = "Playwright Browser (Native)",
        ),
        TrailblazeConnectedDeviceSummary(
          trailblazeDriverType = TrailblazeDriverType.PLAYWRIGHT_ELECTRON,
          instanceId = TrailblazeDeviceManager.PLAYWRIGHT_ELECTRON_INSTANCE_ID,
          description = "Playwright Electron (CDP)",
        ),
      )
    }
    Console.info("Loading connected devices...")
    val scannedDevices = runBlocking {
      app.deviceManager.loadDevicesSuspend(applyDriverFilter = false)
    }
    if (scannedDevices.isEmpty()) {
      Console.error("Error: No devices connected.")
      Console.error("  Android: Connect via USB or start an emulator")
      Console.error("  iOS: Start an iOS simulator via Xcode")
      Console.error("  Web: Add 'driver: PLAYWRIGHT_NATIVE' to your trail config")
      return null
    }
    return scannedDevices
  }

  /**
   * Resolves which device to run the trail on by delegating to [CliRunDeviceResolver] — the same
   * concretization the daemon's `/cli/run` handler applies — so the in-process (`--no-daemon`) and
   * daemon-delegated paths cannot drift. The trail's declared platforms come from the same
   * version-aware [supportedPlatformsForTrail] read the daemon feeds the resolver, so a unified
   * web trail (whose platform is derivable only from its recordings, not a v1 `platform:` field)
   * routes to the browser here too; the read is folded in here so tests pin the
   * YAML→platforms→device composition, not just the resolver policy. Notably that policy fails
   * loud with [CliRunDeviceResolution.MultipleDevices] when several real devices could run and
   * nothing picked one, instead of the old silent first-pick. Mostly a backstop here:
   * [resolveDevicesForFile] already applied the same fail-loud policy upstream, so by this point
   * [deviceSpec] is either concrete or a deliberate "defer to downstream" `null` (web/compose
   * trails, zero autodetected devices).
   */
  internal fun resolveRunDevice(
    yamlContent: String,
    connectedDevices: List<TrailblazeConnectedDeviceSummary>,
    trailDriverType: TrailblazeDriverType?,
    deviceSpec: String?,
  ): CliRunDeviceResolution = CliRunDeviceResolver.resolve(
    devices = connectedDevices,
    requestedDeviceId = deviceSpec,
    requestedDriverType = trailDriverType,
    trailPlatforms = supportedPlatformsForTrail(yamlContent),
  )

  private fun printAvailableDevices(devices: List<TrailblazeConnectedDeviceSummary>) {
    Console.error("Available devices:")
    devices.forEach { d ->
      Console.error("  - ${d.trailblazeDeviceId.instanceId} (${d.platform.displayName}, ${d.trailblazeDriverType})")
    }
  }

  /**
   * Resolves the LLM model from CLI flags or saved settings.
   * Returns null (after printing an error with provider status) if no model is available.
   */
  private fun resolveLlmModel(
    config: TrailblazeDesktopAppConfig,
    llmProvider: String?,
    llmModelId: String?,
  ): TrailblazeLlmModel? {
    if (llmProvider != null || llmModelId != null) {
      return config.resolveLlmModel(llmProvider, llmModelId)
        ?: run {
          Console.error("Error: Could not resolve LLM model for provider='$llmProvider', model='$llmModelId'.")
          Console.error("Ensure the provider has a configured API key and the model ID is valid.")
          null
        }
    }
    return try {
      config.getCurrentLlmModel()
    } catch (e: Exception) {
      Console.error("Error: No AI provider configured.")
      Console.error("")
      val tokenStatuses = config.getAllLlmTokenStatuses()
      if (tokenStatuses.isNotEmpty()) {
        Console.error("AI providers:")
        for ((provider, status) in tokenStatuses.entries.sortedBy { it.key.display }) {
          val (icon, text) = when (status) {
            is LlmTokenStatus.Available -> "+" to "Available"
            is LlmTokenStatus.Expired -> "!" to "Expired (may need refresh)"
            is LlmTokenStatus.NotAvailable -> {
              val envVar = LlmProviderEnvVarUtil.getEnvironmentVariableKeyForProvider(provider)
              "-" to "Not configured${if (envVar != null) " (set $envVar)" else ""}"
            }
          }
          Console.error("  [$icon] ${provider.display}: $text")
        }
        Console.error("")
      }
      Console.error("Set up a provider:    trailblaze config llm <provider/model>")
      Console.error("Or skip AI entirely:  trailblaze tool <name> (direct device control)")
      null
    }
  }

  /**
   * Runs a single .trail.yaml file and returns the exit code and any new session IDs created.
   *
   * [deviceSpec] is the device this file resolved to — an explicit `--device`/pin, the single
   * connected device, or (on a multi-device shell) the one connected device whose platform the
   * trail supports. `null` means "let downstream device loading resolve it" (e.g. web/compose
   * trails that use virtual devices, or the no-devices error path).
   */
  private fun runSingleTrailFile(
    file: File,
    deviceSpec: String?,
    app: TrailblazeDesktopApp,
  ): Pair<Int, List<SessionId>> {
    // Read the YAML file and resolve template variables (e.g., {{CWD}}, {{BASE_URL}})
    val rawYaml = file.readText()
    val yamlContent = yamlToRun(TrailYamlTemplateResolver.resolve(rawYaml, file))
    if (verbose) {
      Console.log("Reading trail file: ${file.absolutePath}")
      Console.log("YAML content (${yamlContent.length} bytes)")
    }

    // Resolve the device's classifiers from the resolved device spec (cached; the plan step
    // already warmed this) so a unified trail's per-classifier `devices:` driver pin resolves
    // closest-wins BEFORE device selection. Without this, `extractTrailConfig` has no device to
    // resolve the map against, returns a null driver, and the trail silently runs on the
    // device's default driver instead of the one it pins (e.g. ANDROID_ONDEVICE_ACCESSIBILITY).
    val deviceClassifiersForDriver = DeviceClassifierResolver.resolveFromSpec(deviceSpec)

    // Parse trail config to extract driver and platform hints (before device loading so we can
    // short-circuit for web/compose trails that don't need Android/iOS device discovery).
    // Track parse failure distinctly from "parsed, but no config block": the args bind below
    // must skip a parse-FAILED trail so the runner's decode error surfaces as the real cause —
    // binding against `null` there would misreport it as "declares no `config.args:`".
    var trailConfigParseFailed = false
    val trailConfig = try {
      createTrailblazeYaml().extractTrailConfig(yamlContent, deviceClassifiersForDriver)
    } catch (_: Exception) {
      trailConfigParseFailed = true
      null
    }

    // Resolve driver type: CLI --driver flag > trail config driver field > app setting.
    // The app-setting lookup keys on platform. v1 configs carry `platform:` directly; unified
    // configs never do (it's derived), so fall back to the platform implied by the resolved
    // device classifiers — otherwise the saved per-platform driver (e.g. the user's
    // `selectedTrailblazeDriverTypes[ANDROID]`) is silently ignored for every unified trail.
    val resolvedPlatform = trailConfig?.platform?.let { TrailblazeDevicePlatform.fromString(it) }
      ?: deviceClassifiersForDriver.firstNotNullOfOrNull { TrailblazeDevicePlatform.fromString(it.classifier) }
    val appSettingDriverType = resolvedPlatform?.let { platform ->
      app.deviceManager.settingsRepo.serverStateFlow.value
        .appConfig.selectedTrailblazeDriverTypes[platform]
    }
    val driverString = driverType ?: trailConfig?.driver ?: appSettingDriverType?.name
    val trailDriverType = when (val resolution = CliRunDriverResolver.resolve(driverString)) {
      is CliRunDriverResolution.Resolved -> resolution.driverType
      is CliRunDriverResolution.Unrecognized -> {
        reportCliError(verb = "Trail run", reason = resolution.reason, hint = resolution.hint)
        return TrailblazeExitCode.MISUSE.code to emptyList()
      }
    }

    // Derive platform: driver takes precedence, then fall back to config platform string.
    val trailPlatform = trailDriverType?.platform
      ?: trailConfig?.platform?.let { TrailblazeDevicePlatform.fromString(it) }

    // Renamed from `allDevices` to avoid shadowing the `--all-devices` command field.
    val connectedDevices = loadConnectedDevices(trailDriverType, trailPlatform, app, composePort)
      ?: return TrailblazeExitCode.INFRA_FAILED.code to emptyList()

    // Outcome mapping mirrors the daemon's `/cli/run` handler (TrailblazeDesktopApp) — same
    // resolver, different presentation surface (envelopes + exit codes here, HTTP payload there).
    val targetDevice = when (
      val resolution = resolveRunDevice(yamlContent, connectedDevices, trailDriverType, deviceSpec)
    ) {
      is CliRunDeviceResolution.Selected -> resolution.device.also {
        Console.log(
          "[device-select] ${file.name}: deviceId=${deviceSpec ?: "<none>"} " +
            "driver=${trailDriverType ?: "<none>"} → ${it.trailblazeDeviceId.toFullyQualifiedDeviceId()}",
        )
      }
      is CliRunDeviceResolution.MultipleDevices -> {
        emitMultipleDevicesEnvelope(
          verb = "Trail run",
          specs = resolution.candidates.map { it.trailblazeDeviceId.toFullyQualifiedDeviceId() },
        )
        return TrailblazeExitCode.MISUSE.code to emptyList()
      }
      is CliRunDeviceResolution.NoMatch -> {
        reportCliError(
          verb = "Trail run",
          reason = resolution.reason,
          hint = "connect a matching device, or pick one below with --device <platform>/<instance-id>",
        )
        printAvailableDevices(connectedDevices)
        return TrailblazeExitCode.INFRA_FAILED.code to emptyList()
      }
    }

    Console.info("Target device: ${targetDevice.trailblazeDeviceId.instanceId} (${targetDevice.platform.displayName})")
    Console.info("Driver: ${trailDriverType ?: targetDevice.trailblazeDriverType}")

    val config = parent.configProvider()
    val llmModel = resolveLlmModel(config, llmProvider, llmModel)
      ?: return TrailblazeExitCode.INFRA_FAILED.code to emptyList()

    Console.info("Using LLM: ${llmModel.trailblazeLlmProvider.id}/${llmModel.modelId}")

    val testName = testNameOverride?.trim()?.takeIf { it.isNotBlank() } ?: deriveTestName(file)

    val effectiveUseRecordedSteps = resolveUseRecordedSteps(yamlContent)
    logReplayModeBanner(file, yamlContent, effectiveUseRecordedSteps)

    // Pin a session ID upfront so the post-completion status check can target THIS
    // trail's session rather than enumerating every "new" session in the logs repo.
    // See SessionId.pinnedFor — same construction is used in handleCliRunRequest.
    val pinnedSessionId = SessionId.pinnedFor(testName)
    sessionStarting(File(app.deviceManager.logsRepo.logsDir, pinnedSessionId.value))

    // Bind parameterized-trail args against this trail's declaration before dispatch, so a
    // missing required / unknown / bad-typed arg exits MISUSE before the device does any work.
    // A trail whose config failed to PARSE skips the bind: the runner's decode error owns that
    // failure, and a bind against a null declaration would mask it as an args problem.
    val initialArgs = if (trailConfigParseFailed) {
      emptyMap()
    } else {
      boundArgsWireOrReport(declaredArgs = trailConfig?.args, target = file.name)
        ?: return TrailblazeExitCode.MISUSE.code to emptyList()
    }

    // Create the run request
    val runYamlRequest = RunYamlRequest(
      testName = testName,
      yaml = yamlContent,
      trailFilePath = file.absolutePath,
      trailSourceUrl = GitTrailSourceUrl.capture(file, rawYaml),
      targetAppName = trailConfig?.target,
      useRecordedSteps = effectiveUseRecordedSteps,
      trailblazeDeviceId = targetDevice.trailblazeDeviceId,
      trailblazeLlmModel = llmModel,
      driverType = trailDriverType,
      config = TrailblazeConfig(
        browserHeadless = resolvedBrowserHeadless(),
        selfHeal = resolveEffectiveSelfHeal(),
        overrideSessionId = pinnedSessionId,
        // Tri-state: the explicit flag wins; when omitted, inherit the desktop app's saved
        // "Capture Network Traffic" setting (this in-process path has no daemon to fall back
        // to, so resolve appConfig here directly). --capture-all forces it on.
        captureNetworkTraffic =
          if (captureAll) {
            true
          } else {
            captureNetwork
              ?: config.trailblazeSettingsRepo.serverStateFlow.value.appConfig.captureNetworkTraffic
          },
        // Honor the persisted desktop-app "agent execution location" setting (Settings →
        // preferHostAgent) so a CLI run replays the same way the desktop app and CI do.
        // Without this the CLI silently used the model default (true = host-driven via RPC),
        // diverging from a user who has toggled on-device execution. Matches the recording-tab
        // path (DeviceConnectionService) which already threads appConfig.preferHostAgent.
        preferHostAgent =
          config.trailblazeSettingsRepo.serverStateFlow.value.appConfig.preferHostAgent,
        trailheadReuse = trailheadReuse,
      ),
      referrer = TrailblazeReferrer(id = "cli", display = "CLI"),
      maxLlmCalls = resolveEffectiveMaxLlmCalls(),
      initialMemorySeeds = parsedMemorySeeds(),
      initialMemorySensitiveSeeds = parsedSensitiveSeeds(),
      initialArgs = initialArgs,
      deviceConfiguration = deviceConfiguration,
      deviceBindings = parsedDeviceBinds(),
      deviceClassifierOverride = resolvedDeviceClassifierOverride.map { it.classifier },
    )

    return executeTrailAndCollectResults(app, runYamlRequest, trailConfig, config, file, pinnedSessionId)
  }

  /**
   * Executes a trail via the desktop YAML runner and collects results.
   *
   * Handles building [DesktopAppRunYamlParams], running the trail, waiting for completion,
   * cross-checking session status from logs, and generating recordings.
   *
   * @return exit code and list of new session IDs created during execution
   */
  private fun executeTrailAndCollectResults(
    app: TrailblazeDesktopApp,
    runYamlRequest: RunYamlRequest,
    trailConfig: TrailConfig?,
    config: TrailblazeDesktopAppConfig,
    file: File,
    pinnedSessionId: SessionId,
  ): Pair<Int, List<SessionId>> {
    // Latch to wait for completion
    val completionLatch = CountDownLatch(1)
    var exitCode = TrailblazeExitCode.SUCCESS.code
    // Tracks the last progress message streamed via `onProgressMessage` so the
    // terminal `onComplete = Failed` branch can avoid restating the full
    // exception body — the runner emits it as a progress update and ALSO sets
    // it on `TrailExecutionResult.Failed.errorMessage`, which previously
    // produced a duplicate multi-line failure block.
    var lastProgress: String? = null

    // Warnings raised while resolving this run fire before any session exists, so they are handed
    // to the runner, which lands them in the session log once the session is created — see
    // [DesktopAppRunYamlParams.sessionStartAdvisories].
    val sessionStartAdvisories = mutableListOf<String>()
    // Set by the resolver below when `config.target` named no loaded target, so turbo can decline
    // rather than attach to the fallback's app — see [DesktopAppRunYamlParams.unresolvedDeclaredTarget].
    var unresolvedDeclaredTarget: String? = null

    // Resolve target app: prefer trail config's `target` field, fall back to settings selection.
    // This ensures custom tools (e.g., myApp_launchSignedIn) are registered for the
    // correct app even when the desktop UI has a different app selected.
    //
    // The same resolver the daemon path uses, so `run` and `run --no-daemon` agree on both the
    // precedence AND what happens when the declared target does not resolve. Sharing it is the
    // point: this path used to fall back silently, which left turbo free to attach to the
    // fallback's app and report the run as turbo — the transport should not change that.
    //
    // Deliberately does NOT consult the per-terminal target pin (`resolveCliTargetPin`).
    // Trails are reusable artifacts that travel between users and CI — if a trail needs
    // a target, it declares one in its config. Inheriting the caller's terminal pin would
    // make the same trail behave differently between developers, which defeats the
    // determinism contract. The device pin IS consulted (above, in the resolver chain)
    // because the device a trail runs on is operator-scoped, not trail-scoped.
    val targetTestApp = resolveRunTargetApp(
      configTarget = trailConfig?.target,
      // Nothing to forward: this process IS the run, so the caller's cwd is already this
      // process's cwd — unlike the daemon path, which runs in a different directory than its
      // caller and has to be told which one to anchor on.
      callerWorkspaceDir = null,
      findTargetById = { config.availableAppTargets.findById(it) },
      resolveForCallerCwd = { app.deviceManager.getCurrentSelectedTargetApp() },
      onDeclaredTargetUnresolved = { declared, fallback ->
        val message = unresolvedDeclaredTargetWarning(declared, fallback)
        Console.error(message)
        sessionStartAdvisories += message
        unresolvedDeclaredTarget = declared
      },
    )
    if (verbose) {
      Console.log("Target app: ${targetTestApp?.displayName ?: "None (using built-in tools only)"}")
    }

    // The same check the daemon makes on a delegated run: this process loaded the workspace itself,
    // but a workspace trailmap that failed to load leaves a bundled copy filling in for it.
    val callerWorkspaceDir = CliCallerContext.callerCwd().toAbsolutePath().toString()
    val refusalFor = { target: TrailblazeHostAppTarget? ->
      shadowedTrailmapsRefusal(callerWorkspaceDir, target, callerConfigDir())
    }
    refusalFor(targetTestApp)?.let {
      Console.error(it)
      return TrailblazeExitCode.INFRA_FAILED.code to emptyList()
    }

    val params = DesktopAppRunYamlParams(
      forceStopTargetApp = false,
      runYamlRequest = runYamlRequest,
      targetTestApp = targetTestApp,
      unresolvedDeclaredTarget = unresolvedDeclaredTarget,
      sessionStartAdvisories = sessionStartAdvisories,
      // Same registry the session target resolves against above, so a multi-device
      // configuration's per-device `target:` override resolves here too, and is checked the same way.
      findTargetById = { id ->
        config.availableAppTargets.findById(id)?.also { target ->
          refusalFor(target)?.let { throw TrailblazeException(it) }
        }
      },
      onProgressMessage = { message ->
        Console.info(message)
        lastProgress = message
      },
      onConnectionStatus = { status ->
        when (status) {
          is DeviceConnectionStatus.DeviceConnectionError.ConnectionFailure -> {
            Console.error("Connection failed: ${status.errorMessage ?: "unknown cause"}")
            exitCode = TrailblazeExitCode.INFRA_FAILED.code
            completionLatch.countDown()
          }
          is DeviceConnectionStatus.WithTargetDevice.TrailblazeInstrumentationRunning -> {
            if (verbose) {
              Console.log("Instrumentation running on device: ${status.trailblazeDeviceId.instanceId}")
            }
          }
          else -> {
            if (verbose) {
              Console.log("Connection status: $status")
            }
          }
        }
      },
      // Pull instrumentation args from the configured app — the desktop UI flow does the same
      // via `desktopAppConfig.additionalInstrumentationArgs()`, but the CLI path was passing
      // emptyMap() and dropping any args the config wanted to forward (LLM auth tokens, the
      // migration-mode dual-tree capture flag, etc.). Calling the same provider keeps env-var
      // bridging consistent across CLI and UI invocations.
      additionalInstrumentationArgs = { runCanReachLlm ->
        config.additionalInstrumentationArgs(runCanReachLlm, runYamlRequest.trailblazeLlmModel.trailblazeLlmProvider)
      },
      composeRpcPort = composePort,
      // Forward the CLI capture flags into the in-process (`--no-daemon`) run path. The daemon
      // path forwards these via `CliRunRequest`; without this the no-daemon path dropped them
      // and `DesktopYamlRunner` fell back to the persisted desktop appConfig — so
      // `trailblaze run --no-daemon --capture-ios-logs` (and `--no-capture-video` /
      // `--capture-logcat`) silently had no effect. `--capture-all` folds in via
      // `resolvedCaptureVideo`.
      captureVideo = resolvedCaptureVideo(),
      turbo = turbo,
      captureLogcat = captureOptions.captureLogcat,
      captureIosLogs = captureOptions.captureIosLogs,
      captureMemory = captureOptions.captureMemory,
      // Same reason as the capture flags above: the daemon path carries this on `CliRunRequest`,
      // so without it `trailblaze run --no-daemon --no-logging` built every host driver with
      // logging on and wrote the session files the flag promises to suppress.
      noLogging = noLogging,
      snapshotBaselineRef = resolvedSnapshotBaseline(),
      snapshotBaselineThresholdPercent = snapshotBaselineThreshold,
      onComplete = { result ->
        when (result) {
          is TrailExecutionResult.Success -> {
            Console.info("\n✅ Trail completed successfully!")
            exitCode = TrailblazeExitCode.SUCCESS.code
          }
          is TrailExecutionResult.Failed -> {
            // Trail-execution failure means an objective or recorded assertion did not pass
            // — that's an ASSERTION_FAILED (1) outcome, not an infra (2) one. Infra failures
            // are surfaced via the `onConnectionStatus` callback above (daemon/device
            // unreachable), a run that could not be prepared ([TrailExecutionResult.Failed.infrastructure]),
            // and the interrupted/cancelled paths below.
            val err = result.errorMessage ?: "Unknown error"
            if (failureBodyAlreadyStreamed(lastProgress, err)) {
              Console.error("\n❌ Trail failed")
            } else {
              Console.error("\n❌ Trail failed: $err")
            }
            exitCode = if (result.infrastructure) {
              TrailblazeExitCode.INFRA_FAILED.code
            } else {
              TrailblazeExitCode.ASSERTION_FAILED.code
            }
          }
          is TrailExecutionResult.Cancelled -> {
            Console.info("\n⚠️ Trail was cancelled")
            exitCode = TrailblazeExitCode.INFRA_FAILED.code
          }
        }
        completionLatch.countDown()
      },
    )

    Console.info("\nStarting trail execution...")
    Console.info(SECTION_DIVIDER)

    // Snapshot existing session IDs so we can identify new ones after execution
    val logsRepo = app.deviceManager.logsRepo
    val existingSessionIds = logsRepo.getSessionIds().toSet()

    // Run the trail
    val executionFinished = CountDownLatch(1)
    app.desktopYamlRunner.runYaml(params, onExecutionFinished = { executionFinished.countDown() })

    // Wait for completion
    try {
      completionLatch.await()
      // The result callback precedes job completion. Wait for child cleanup and all lease
      // release attempts before the unlogged early return or the eventual JVM exit.
      executionFinished.await()
    } catch (e: InterruptedException) {
      Console.info("Execution interrupted")
      exitCode = TrailblazeExitCode.INFRA_FAILED.code
    }

    // A --no-logging run writes no session files, so there is nothing to stabilize and nothing
    // to cross-check: the completion callback is the only outcome signal this run produces.
    // Falling through would wait out the stability window and then read the deliberately absent
    // session as SessionStatus.Unknown, failing a run that actually passed. The daemon path
    // returns early for the same reason. The on-device agent path, whose result is read only from
    // its session log, refuses --no-logging before it runs.
    if (noLogging) {
      return exitCode to listOf(pinnedSessionId)
    }

    // Identify sessions created during this run and wait for their logs to stabilize.
    // The completion callback fires as soon as the trail finishes, but the device-side
    // agent may still be streaming log data (LLM requests, tool logs, session status).
    // Without waiting, exitProcess() kills the HTTP server before logs are persisted.
    val newSessionIds = awaitLogStability(logsRepo, existingSessionIds)

    // Cross-check session status from logs. The TrailExecutionResult callback may report
    // success even when individual objectives failed (e.g., the runner completed without
    // crashing but the session ended with a failure status). For on-device instrumentation,
    // the RPC call returns immediately so the TrailExecutionResult is always Success.
    // The session logs are the source of truth for pass/fail.
    //
    // Only inspect THIS trail's pinned session — `newSessionIds` enumerates every session
    // that landed in the repo during this run, which includes sibling trails when several
    // run in parallel against the same daemon (the benchmark fan-out). Without the pin,
    // a sibling's TimeoutReached gets mis-attributed to this trail and we report 0/3 even
    // when two trails actually passed (observed during testing on haiku-4-5).
    if (exitCode == TrailblazeExitCode.SUCCESS.code) {
      val status = logsRepo.getLogsForSession(pinnedSessionId).getSessionStatus()
      if (status is SessionStatus.Unknown) {
        // "No logs received" looks like infra (the device-side runner never reported in),
        // but the run did start, the daemon was reachable, the device was bound — the trail
        // simply didn't finish. INFRA_FAILED is right when the path to the device broke;
        // ASSERTION_FAILED is right when the trail's outcome is unknown but the wiring worked.
        // Treat as ASSERTION_FAILED to keep `trailblaze run` reserving exit 2 for "you can't
        // even attempt this run."
        Console.error("Session $pinnedSessionId has no status (no logs received)")
        exitCode = TrailblazeExitCode.ASSERTION_FAILED.code
      } else if (status is SessionStatus.Ended && status !is SessionStatus.Ended.Succeeded &&
        status !is SessionStatus.Ended.SucceededWithSelfHeal) {
        Console.error("Session $pinnedSessionId ended with status: ${status::class.simpleName}")
        exitCode = TrailblazeExitCode.ASSERTION_FAILED.code
      } else if (status !is SessionStatus.Ended) {
        Console.error("Session $pinnedSessionId did not complete (status: ${status::class.simpleName})")
        exitCode = TrailblazeExitCode.ASSERTION_FAILED.code
      }
    }

    // Generate recording YAML from session logs so saveRecordingToTrailDirectory can find it.
    // For host-mode runs, TrailblazeHostYamlRunner already generates this file. For on-device
    // instrumentation runs, the recording is not generated during execution, so we generate
    // it here from the session logs. Same parallel-safety reasoning as the status check
    // above — only generate for THIS trail's pinned session, not sibling sessions that
    // happen to be in the repo. Skip generation when shouldSaveRecording would no-op the
    // eventual copy anyway — no point burning the log-stability wait when the result
    // will be discarded.
    val pinnedSessionInfo = app.deviceManager.logsRepo.getSessionInfo(pinnedSessionId)
    val classifiers = pinnedSessionInfo
      ?.trailblazeDeviceInfo?.classifiers?.map { it.classifier } ?: emptyList()
    val healed = sessionSelfHealed(File(app.deviceManager.logsRepo.logsDir, pinnedSessionId.value))
    if (shouldSaveRecording(file, classifiers, pinnedSessionInfo?.selectedDeviceConfiguration, healed)) {
      generateRecordingForSession(pinnedSessionId, app.deviceManager.logsRepo.logsDir)
    }

    return exitCode to listOf(pinnedSessionId)
  }

  /**
   * Generates a `recording.trail.yaml` file in the session's log directory from
   * the session logs, if one doesn't already exist.
   *
   * Reads logs directly from disk rather than from the cached flow, because for
   * on-device instrumentation runs the flow cache may not have all logs yet.
   */
  /**
   * Where a delegated run's session landed: the directory the responding daemon reports writing
   * into, else [fallback] (the client's own resolution) for a daemon too old to send it.
   *
   * The daemon's answer wins because it pins its logs repository at boot, so a client attached to
   * a daemon started from another checkout — or before a `logsDirectory` change — resolves a
   * different directory from the same settings and would generate nothing.
   */
  internal fun sessionLogsDir(response: CliRunResponse, fallback: File): File =
    response.logsDir?.takeIf { it.isNotBlank() }?.let { File(it) } ?: fallback

  /**
   * Writes each session's visible strings from whichever logs directory produced it.
   *
   * Takes the directory per session rather than one repo, because the daemon-delegated path has no
   * repo of its own and each response names the directory the daemon actually wrote into.
   * Non-watching, so the one-shot CLI JVM is not held open by a FileWatcher thread, and unprimed,
   * because priming parses and retains every historical session in the directory — which would put
   * a heap cost proportional to the whole logs directory on the end of every single run.
   *
   * Not gated on `--no-report`: this is a data artifact a later locale or copy diff reads, not part
   * of the HTML report. It is one file write, plus, for a session with screenshot-less captures and
   * a recording, probing and decoding that recording once to save their frames. With
   * `TRAILBLAZE_VISIBLE_STRINGS_OCR` set on macOS, it also OCRs each iOS AXe screenshot, which is off
   * by default because it adds about 40 s to a typical AXe run.
   */
  private fun writeVisibleStrings(sessions: List<Pair<SessionId, File>>) {
    sessions.groupBy({ it.second }, { it.first }).forEach { (logsDir, sessionIds) ->
      val repo = LogsRepo(logsDir, watchFileSystem = false, primeSessionCache = false)
      sessionIds.forEach { sessionId ->
        try {
          VisibleStringsLog.write(repo, sessionId)
        } catch (e: Exception) {
          Console.error(
            "Failed to write ${VisibleStringsLog.FILE_NAME} for ${sessionId.value}: " +
              "${e::class.simpleName}${e.message?.let { ": $it" }.orEmpty()}",
          )
        }
      }
    }
  }

  /**
   * Every driver's tool classes, named explicitly for the YAML serializer that reads a session log
   * back into a trail.
   *
   * Belt and braces, not load-bearing: `createTrailblazeYaml` unions this with the serializers it
   * discovers from the `.tool.yaml` resources on the classpath, and today those already cover every
   * class a descriptor names — `HostDriverDescriptorToolClassesTest` proves it and will say so if
   * that stops being true. Passing the set anyway means a class-backed driver tool that ships
   * without its `.tool.yaml` renders as itself rather than degrading to an unrecognized step.
   *
   * The reference set rather than `app.deviceManager.hostDriverDescriptors`, because the question
   * is what CAN appear in a log for a driver, not what this distribution plugs in: a log can arrive
   * from CI or another machine, a downstream distribution is entitled to omit a driver, and the
   * daemon-delegated call site runs in a CLI JVM with no app at all.
   */
  internal val recordingToolDescriptors: HostDriverDescriptorRegistry by lazy {
    HostDriverDescriptorRegistry(ReferenceHostDriverDescriptors.all())
  }

  internal fun generateRecordingForSession(sessionId: SessionId, logsDir: File) {
    try {
      val sessionDir = File(logsDir, sessionId.value)
      val recordingFile = File(sessionDir, "recording.trail.yaml")
      if (recordingFile.exists()) return // Already generated (e.g., by host-mode runner)

      // Wait for all selector-based TrailblazeToolLog entries to arrive on disk.
      // On-device instrumentation logs the DelegatingTrailblazeToolLog (nodeId-based)
      // immediately but the corresponding TrailblazeToolLog (selector-based, same
      // traceId) is flushed later — sometimes 10-30s after the Ended status.
      // Poll until every DelegatingTrailblazeToolLog has a matching TrailblazeToolLog.
      val maxWaitMs = RECORDING_LOG_STABILITY_MAX_WAIT_MS
      val pollMs = RECORDING_LOG_STABILITY_POLL_MS
      val waitStart = System.currentTimeMillis()

      fun readLogs() = readSessionLogs(sessionDir)

      var logs = readLogs()
      while (System.currentTimeMillis() - waitStart < maxWaitMs) {
        val delegatingTraceIds = logs
          .filterIsInstance<xyz.block.trailblaze.logs.client.TrailblazeLog.DelegatingTrailblazeToolLog>()
          .mapNotNull { it.traceId }
          .toSet()
        val selectorTraceIds = logs
          .filterIsInstance<xyz.block.trailblaze.logs.client.TrailblazeLog.TrailblazeToolLog>()
          .mapNotNull { it.traceId }
          .toSet()
        val missingTraceIds = delegatingTraceIds - selectorTraceIds
        if (missingTraceIds.isEmpty()) break
        Console.log("Recording: waiting for ${missingTraceIds.size} TrailblazeToolLog(s) to arrive...")
        Thread.sleep(pollMs)
        logs = readLogs()
      }

      if (logs.isEmpty()) {
        Console.log("No logs found for session ${sessionId.value} in ${sessionDir.absolutePath}, skipping recording generation")
        return
      }

      val inputs = recordingInputs(logs)
      // The on-disk intermediate is a unified trail document; the save-back step re-reads it and
      // merges this device's slot. A configuration session's legs are keyed by the configuration
      // NAME (from the Started log), never by the launch device's classifier chain.
      val recordingYaml = logs.generateUnifiedRecordedYaml(
        sessionTrailConfig = inputs.trailConfig,
        customToolClasses = inputs.customToolClasses,
        selectedDeviceConfiguration = inputs.selectedDeviceConfiguration,
        successfulObjectivesOnly = inputs.successfulObjectivesOnly,
      )
      if (recordingYaml.isBlank()) {
        // "No data" and "the data couldn't be rendered" are different failures, and reporting the
        // first for the second sent readers looking for a recording that was never the problem —
        // the generator has already said why on the error stream.
        val recordedToolCount = logs.count {
          it is xyz.block.trailblaze.logs.client.TrailblazeLog.TrailblazeToolLog && it.isRecordable
        }
        if (recordedToolCount > 0) {
          Console.log(
            "Session ${sessionId.value} recorded $recordedToolCount replayable tool call(s) but they " +
              "could not be rendered as a trail (see the error above); no recording written",
          )
        } else {
          Console.log("No recording data for session ${sessionId.value}, skipping")
        }
        return
      }

      recordingFile.writeText(recordingYaml)
      Console.log("Recording generated: ${recordingFile.absolutePath}")
    } catch (e: Exception) {
      Console.log("Failed to generate recording for session ${sessionId.value}: ${e.message}")
    }
  }

  /**
   * Waits for session logs to reach a terminal state before returning.
   *
   * For on-device instrumentation, the RPC call returns immediately so this method
   * effectively waits for the entire trail execution to complete. For host-mode execution,
   * it waits for any trailing log data after the runner finishes.
   *
   * This method polls the logs directory until:
   * 1. At least one new session directory appears (up to [sessionDetectionTimeoutMs])
   * 2. All sessions reach a terminal [SessionStatus.Ended] status, then waits a short
   *    buffer for any trailing files
   * 3. Falls back to [maxWaitMs] timeout if the Ended status never arrives
   *
   * Sessions that exceed the [maxWaitMs] without reaching Ended status are treated as
   * failures by the caller's cross-check logic.
   */
  private fun awaitLogStability(
    logsRepo: LogsRepo,
    existingSessionIds: Set<SessionId>,
    sessionDetectionTimeoutMs: Long = 10_000,
    postEndedBufferMs: Long = 3_000,
    maxWaitMs: Long = 600_000,
    pollIntervalMs: Long = 500,
  ): List<SessionId> {
    // Phase 1: Wait for at least one new session directory to appear.
    val detectionStart = System.currentTimeMillis()
    var newSessionIds = emptyList<SessionId>()
    while (System.currentTimeMillis() - detectionStart < sessionDetectionTimeoutMs) {
      newSessionIds = logsRepo.getSessionIds().filter { it !in existingSessionIds }
      if (newSessionIds.isNotEmpty()) break
      Thread.sleep(pollIntervalMs)
    }
    if (newSessionIds.isEmpty()) return emptyList()

    // Phase 2: Wait for all sessions to reach a terminal status (Ended).
    // The on-device agent sends the Ended status log after completing execution, so this
    // is the definitive signal that the test is done and all logs have been generated.
    val waitStart = System.currentTimeMillis()
    var allEnded = false

    while (System.currentTimeMillis() - waitStart < maxWaitMs) {
      // Re-check for session IDs in case more appear.
      newSessionIds = logsRepo.getSessionIds().filter { it !in existingSessionIds }

      allEnded = newSessionIds.all { sessionId ->
        val status = logsRepo.getLogsForSession(sessionId).getSessionStatus()
        status is SessionStatus.Ended
      }

      if (allEnded) break
      Thread.sleep(pollIntervalMs)
    }

    // Phase 3: Short buffer after Ended status for any trailing files (screenshots, etc.).
    if (allEnded) {
      Thread.sleep(postEndedBufferMs)
      // Re-check for any new sessions that appeared during the buffer.
      newSessionIds = logsRepo.getSessionIds().filter { it !in existingSessionIds }
    }

    return newSessionIds
  }

  /**
   * The save-back step of a passing run, shared by the in-process loop and the daemon delegate:
   * writes the session's recording into the trail when [shouldSaveRecording] says the run produced
   * something new, and otherwise says the trail file was left unchanged. [generateRecording]
   * first renders the session's `recording.trail.yaml` from its logs, for a path that hasn't yet.
   *
   * `internal` so a temp-directory test can drive a whole save-or-skip decision against a real
   * session directory without a device.
   */
  internal fun saveRecordingAfterPass(
    trailFile: File,
    sessionId: SessionId,
    deviceClassifiers: List<String>,
    selectedDeviceConfiguration: String?,
    logsDir: File,
    generateRecording: Boolean,
  ) {
    val healed = sessionSelfHealed(File(logsDir, sessionId.value))
    if (!shouldSaveRecording(trailFile, deviceClassifiers, selectedDeviceConfiguration, healed)) {
      logSkippedRecording(trailFile, deviceClassifiers, selectedDeviceConfiguration)
      return
    }
    if (generateRecording) generateRecordingForSession(sessionId, logsDir)
    saveRecordingToTrailDirectory(trailFile, sessionId, deviceClassifiers, selectedDeviceConfiguration, logsDir)
  }

  /**
   * Saves the session recording back to the trail source directory. Both destinations hold unified
   * YAML; [recordingSaveTarget] picks the file layout. [RecordingSaveTarget.UNIFIED_MERGE] merges
   * this device's classifier slot into the trail resolved by
   * [UnifiedRecordingWriter.unifiedRecordingTarget] (the executed unified file itself, or the
   * directory's shared `trail.yaml`); [RecordingSaveTarget.CLASSIFIER_SIBLING] writes a per-device
   * `<classifier>.trail.yaml` (e.g. `android.trail.yaml`, `ios-iphone.trail.yaml`).
   *
   * @param trailFile The trail file or directory that was executed
   * @param sessionId The session ID from the completed run
   * @param deviceClassifiers Device classifiers for the recorded slot / filename
   * @param selectedDeviceConfiguration The multi-device configuration the session selected, or
   *   null for a single-device run. A configuration session's recording is keyed by this NAME
   *   (matched exactly), never by the launch device's classifier chain. Only the unified branch
   *   has to honor it: a cast is only expressible in a unified document, so a run that bound a
   *   configuration always routes to [RecordingSaveTarget.UNIFIED_MERGE].
   */
  internal fun saveRecordingToTrailDirectory(
    trailFile: File,
    sessionId: SessionId,
    deviceClassifiers: List<String>,
    selectedDeviceConfiguration: String?,
    logsDir: File,
  ) {
    try {
      val recordingFile = File(File(logsDir, sessionId.value), "recording.trail.yaml")
      if (!recordingFile.exists()) {
        Console.log("No recording found for session ${sessionId.value} at ${recordingFile.absolutePath}")
        return
      }

      when (recordingSaveTarget(trailFile, deviceClassifiers, selectedDeviceConfiguration)) {
        RecordingSaveTarget.CLASSIFIER_SIBLING -> {
          val targetFile = computeRecordingTargetFile(trailFile, deviceClassifiers) ?: return
          saveRecordingAsSibling(trailFile, recordingFile, targetFile, deviceClassifiers)
        }
        RecordingSaveTarget.UNIFIED_MERGE ->
          saveRecordingAsUnified(trailFile, recordingFile, deviceClassifiers, selectedDeviceConfiguration)
      }
    } catch (e: Exception) {
      Console.error(
        "Failed to save recording to trail directory for session ${sessionId.value}: " +
          e.stackTraceToString(),
      )
    }
  }

  /**
   * Write one device's freshly-recorded session as a per-classifier `<classifier>.trail.yaml`
   * sibling. Re-renders from this device's slot rather than copying the intermediate verbatim: the
   * intermediate is seeded from the run's source trail and can carry other devices' slots, which a
   * per-device file must not republish. Same decode-validate-then-write shape as the merge route, so
   * an unreadable intermediate is refused on both.
   *
   * `internal` so a temp-directory unit test can assert the write contract without a device.
   */
  internal fun saveRecordingAsSibling(
    trailFile: File,
    recordingFile: File,
    targetFile: File,
    deviceClassifiers: List<String>,
  ) {
    val classifier = deviceClassifiers.joinToString("-")
    val decoded = runCatching { createTrailblazeYaml().decodeUnifiedTrail(recordingFile.readText()) }
    val unified = decoded.getOrNull()
    if (unified == null) {
      reportCliError(
        verb = "Recording save",
        target = trailFile.absolutePath,
        reason = "the generated recording isn't a readable unified trail" +
          (decoded.exceptionOrNull()?.let { " (${describeThrowableForUser(it)})" } ?: ""),
        hint = "this run's recording is preserved at ${recordingFile.absolutePath}",
      )
      return
    }
    val recordedItems = UnifiedTrailAdapter.lowerToTrailItems(
      unified,
      deviceClassifiers.map { TrailblazeDeviceClassifier(it) },
    )
    UnifiedRecordingWriter.renderStandalone(recordedItems, classifier, overwriting = targetFile)
      .onSuccess {
        UnifiedRecordingWriter.writeFileAtomically(targetFile, it)
        Console.info("Recording saved to: ${targetFile.absolutePath}")
      }
      .onFailure {
        reportCliError(
          verb = "Recording save",
          target = targetFile.absolutePath,
          reason = it.message ?: "the recording can't be written as a trail",
          hint = "this run's recording is preserved at ${recordingFile.absolutePath}",
        )
      }
  }

  /**
   * Merge one device's freshly-recorded session into the unified trail resolved by
   * [UnifiedRecordingWriter.unifiedRecordingTarget] — the executed file itself when it is a unified document (bare or
   * named), otherwise the directory's shared `trail.yaml`. Writes only this device's
   * [deviceClassifiers] slot and preserves every other classifier already on disk. The merge
   * primitive folds the intermediate's steps/trailhead/driver into the (optional) existing unified
   * trail. Creates the file on a first write.
   *
   * The fan-out run loop is sequential (one device at a time), so merging `ios` after `android` in
   * the same `trailblaze run android,ios` reads the android-merged file and keeps both slots. Two
   * SEPARATE processes recording the same trail concurrently could still race the read-modify-write;
   * a cross-process file lock is deferred (see the unified-syntax devlog's concurrency note).
   *
   * `internal` so a temp-directory unit test can assert the write contract (fresh file created; an
   * existing classifier slot preserved) without a device, daemon, or git root.
   */
  internal fun saveRecordingAsUnified(
    trailFile: File,
    recordingFile: File,
    deviceClassifiers: List<String>,
    selectedDeviceConfiguration: String?,
  ) {
    val classifier = recordingSlotKey(deviceClassifiers, selectedDeviceConfiguration)
    val decoded = runCatching { createTrailblazeYaml().decodeUnifiedTrail(recordingFile.readText()) }
    val unified = decoded.getOrNull()
    if (unified == null) {
      reportCliError(
        verb = "Recording save",
        target = trailFile.absolutePath,
        reason = "the generated recording isn't a readable unified trail" +
          (decoded.exceptionOrNull()?.let { " (${describeThrowableForUser(it)})" } ?: ""),
        hint = "this run's recording is preserved at ${recordingFile.absolutePath}",
      )
      return
    }
    // Lower to THIS device's recorded items — the same lowering decodeTrail performs internally.
    val recordedItems = UnifiedTrailAdapter.lowerToTrailItems(
      unified,
      deviceClassifiers.map { TrailblazeDeviceClassifier(it) },
      selectedDeviceConfiguration = selectedDeviceConfiguration,
    )
    val outcome = UnifiedRecordingWriter.mergeIntoUnified(
      trailFileOrDir = trailFile,
      recordedItems = recordedItems,
      classifier = classifier,
      selectedDeviceConfiguration = selectedDeviceConfiguration,
      replayedRun = replayedRun(recordingFile.parentFile, deviceClassifiers, recordedItems),
    )
    when (outcome) {
      is UnifiedRecordingWriter.MergeOutcome.Merged ->
        Console.info("Recording merged into ${outcome.target.absolutePath} (classifier `$classifier`)")

      is UnifiedRecordingWriter.MergeOutcome.RefusedCorrupt ->
        reportCliError(
          verb = "Recording save",
          target = outcome.target.absolutePath,
          reason = "existing unified trail is unreadable: ${outcome.reason}",
          hint = "fix or delete that file, then re-run — this run's recording is preserved at " +
            recordingFile.absolutePath,
        )

      is UnifiedRecordingWriter.MergeOutcome.SkippedEmpty ->
        Console.log("[unified-record] recording for `$classifier` has no steps to merge; skipping unified write.")

      is UnifiedRecordingWriter.MergeOutcome.NoTarget ->
        // Only reachable for an orphan path with no directory (routing sends those to the sibling
        // target, so this is defensive) — log rather than dropping the recording silently.
        Console.log("[unified-record] no unified target resolved for ${trailFile.path}; recording left at ${recordingFile.absolutePath}.")

      is UnifiedRecordingWriter.MergeOutcome.SteplessIntoExistingTrail ->
        reportCliError(
          verb = "Recording save",
          target = outcome.target.absolutePath,
          reason = "the recording captured no objectives and the trail already has " +
            "${outcome.existingStepCount} steps, so there is no step structure to align it to",
          hint = "this run's recording is preserved at ${recordingFile.absolutePath}",
        )

      is UnifiedRecordingWriter.MergeOutcome.SkippedMultiDeviceTrail ->
        // Multi-device trails key their legs by configuration name, not device classifier — a
        // classifier merge would duplicate the configuration's steps. Expected on every replay of
        // a multi-device trail, so log rather than error; the source trail is untouched.
        Console.log(
          "[unified-record] " +
            UnifiedRecordingWriter.multiDeviceMergeSkippedMessage(outcome.target, outcome.configurationNames) +
            " This run's recording is preserved at ${recordingFile.absolutePath}.",
        )

      is UnifiedRecordingWriter.MergeOutcome.ConfigurationNotDeclared ->
        // An error, not a skip: the CLI can only reach this by saving back to a trail other than
        // the one whose cast selected the configuration, which is a broken save target rather than
        // an expected outcome of a replay.
        reportCliError(
          verb = "Recording save",
          target = outcome.target.absolutePath,
          reason = "this session bound configuration `${outcome.configurationName}`, which that " +
            "trail does not declare",
          hint = "this run's recording is preserved at ${recordingFile.absolutePath}",
        )

      is UnifiedRecordingWriter.MergeOutcome.SynthesizedCastWouldBeShadowed ->
        // Unreachable from `trailblaze run` today — only an interactive roster save supplies a cast
        // to synthesize — but reported as an error rather than swallowed, so a future caller that
        // does pass one sees the refusal instead of a silent no-write.
        reportCliError(
          verb = "Recording save",
          target = outcome.target.absolutePath,
          reason = "a directory replay resolves ${outcome.siblingFileNames.joinToString(", ")} " +
            "before trail.yaml, so a multi-device cast written there would never run",
          hint = "this run's recording is preserved at ${recordingFile.absolutePath}",
        )

      // The CLI runs whole trails, so it passes no step window and neither partial-recording
      // refusal can fire. Reported rather than ignored so a future caller that does pass one gets
      // the real message instead of a silent success.
      is UnifiedRecordingWriter.MergeOutcome.StepWindowOutOfRange ->
        reportCliError(
          verb = "Recording save",
          target = outcome.target.absolutePath,
          reason = "this recording covered steps ${outcome.window.first + 1}-${outcome.window.last + 1}, " +
            "but that trail now has ${outcome.existingStepCount} step(s)",
          hint = "this run's recording is preserved at ${recordingFile.absolutePath}",
        )

      is UnifiedRecordingWriter.MergeOutcome.StepWindowMismatch ->
        reportCliError(
          verb = "Recording save",
          target = outcome.target.absolutePath,
          reason = "this recording covered ${outcome.expectedStepCount} step(s) but recorded " +
            "${outcome.recordedStepCount}, so aligning them would shift every later step's recording",
          hint = "this run's recording is preserved at ${recordingFile.absolutePath}",
        )

      is UnifiedRecordingWriter.MergeOutcome.TrailChangedUnderRun ->
        reportCliError(
          verb = "Recording save",
          target = outcome.target.absolutePath,
          reason = "${outcome.changed} while this run was in flight",
          hint = "this run's recording is preserved at ${recordingFile.absolutePath}",
        )
    }
  }

  /**
   * Which file a recording save-back lands in. Both hold unified YAML — this is a layout choice,
   * not a format one.
   */
  internal enum class RecordingSaveTarget { UNIFIED_MERGE, CLASSIFIER_SIBLING }

  /**
   * The `recordings:` slot this run writes back to: a multi-device session's slot is the NAME of
   * the configuration it bound (matched exactly), a single-device session's is its classifier
   * chain. Every routing, skip and save decision resolves the slot here so a new save site can't
   * key a configuration session's legs by its launch device — the bug that duplicated every leg of
   * a dual-display trail under its launch display's classifier chain.
   */
  internal fun recordingSlotKey(deviceClassifiers: List<String>, selectedDeviceConfiguration: String?): String =
    selectedDeviceConfiguration ?: deviceClassifiers.joinToString("-")

  /**
   * The CLI's view of [UnifiedRecordingWriter.shouldMergeIntoSharedTrail], which owns the routing
   * rules: `true` → [RecordingSaveTarget.UNIFIED_MERGE] (this device's slot is merged into the
   * shared unified trail), `false` → [RecordingSaveTarget.CLASSIFIER_SIBLING] (a per-device
   * `<classifier>.trail.yaml`, or the classifier-agnostic `recording.trail.yaml` when there is no
   * classifier at all).
   *
   * A non-null [selectedDeviceConfiguration] is [RecordingSaveTarget.UNIFIED_MERGE] outright — the
   * sibling layout can only express a per-classifier file, never a configuration's leg.
   *
   * `internal` so unit tests can exercise each branch directly against a temp directory.
   */
  internal fun recordingSaveTarget(
    trailFile: File,
    deviceClassifiers: List<String>,
    selectedDeviceConfiguration: String?,
  ): RecordingSaveTarget =
    // A configuration session always merges: the sibling layout names its file after the device
    // classifiers and renders the leg under them, so routing a configuration there would write the
    // very classifier-keyed leg this keying exists to prevent. Every configuration trail is a
    // unified document (a cast can't be expressed any other way), so the shared writer already
    // answers UNIFIED_MERGE for the reachable cases — this makes the invariant enforced rather than
    // merely documented, so no layout quirk can route a cast's legs to a per-device file.
    if (selectedDeviceConfiguration != null) {
      RecordingSaveTarget.UNIFIED_MERGE
    } else if (
      // Routing (empty-classifier / existing-sibling / greenfield branches) lives in the shared
      // writer so the CLI, MCP, and desktop surfaces can't diverge. The CLI keeps its own enum;
      // shouldSaveRecording separately refuses to write a sibling next to a shared unified trail.
      UnifiedRecordingWriter.shouldMergeIntoSharedTrail(
        trailFile,
        recordingSlotKey(deviceClassifiers, selectedDeviceConfiguration),
      )
    ) {
      RecordingSaveTarget.UNIFIED_MERGE
    } else {
      RecordingSaveTarget.CLASSIFIER_SIBLING
    }

  /**
   * Computes the target path where a recording would land for the given trail + classifiers,
   * mirroring the path logic inside [saveRecordingToTrailDirectory]. Returns `null` when the
   * trail file has no parent directory (e.g. the root) — same early-return behaviour as the
   * save path, so the two stay in lockstep.
   *
   * Used by the save-decision logic to test "does a recording already exist next to the
   * source?" before clobbering it.
   *
   * `internal` so unit tests can exercise its branches (empty vs. non-empty classifiers,
   * directory vs. file, no parent) directly instead of through the whole save pipeline.
   */
  internal fun computeRecordingTargetFile(
    trailFile: File,
    deviceClassifiers: List<String>,
  ): File? {
    val targetDir = if (trailFile.isDirectory) trailFile else trailFile.parentFile ?: return null
    val recordingFileName = if (deviceClassifiers.isNotEmpty()) {
      deviceClassifiers.joinToString("-") + TrailRecordings.DOT_TRAIL_DOT_YAML_FILE_SUFFIX
    } else {
      "recording${TrailRecordings.DOT_TRAIL_DOT_YAML_FILE_SUFFIX}"
    }
    return File(targetDir, recordingFileName)
  }

  /**
   * Single source of truth for "should this run write a recording back to the trail source
   * directory?" — used by all three call sites (in-process loop, daemon delegate, and the
   * in-process generation inside [runSingleTrailFile]) so the rule can't drift between paths.
   *
   * A passing run rewrites the trail only when it has something new to say. Returns `true` when
   * the user hasn't opted out via `--no-save-recording` AND one of:
   *
   *  - [selfHealed]: a recorded step failed during this run and the AI repaired it, so the fresh
   *    recording differs from the one on disk. See [sessionSelfHealed].
   *  - `--no-use-recorded-steps` was passed: the AI re-drove every step on purpose, which is how a
   *    user regenerates a stale recording.
   *  - Some step of this trail had nothing to replay on this device, so the AI drove it: first-time
   *    authoring for the device, or a hybrid trail whose broken step had its recording removed.
   *
   * Everything else — in particular a clean replay of an existing recording, with or without
   * `--self-heal` enabled — leaves the file byte-identical.
   *
   * "Nothing to replay" follows the executor's own resolution, so it never adds a copy of a leg the
   * run already used:
   *  - UNIFIED_MERGE: some recordable step resolves no recording on this session's chain (its
   *    selected configuration, then the device's classifier lineage, most-specific first)
   *    ([UnifiedRecordingWriter.unifiedTrailFullyRecordedForDevice]). An `android-phone` run of a
   *    trail recorded under `android:` has a recording.
   *  - CLASSIFIER_SIBLING: the `<classifier>.trail.yaml` sibling doesn't exist (a trail file with
   *    no parent directory resolves no sibling and is treated as recorded).
   *
   * No side effects — callers (the outer save sites) are responsible for any logging.
   * The internal generation site uses this purely to short-circuit work, so it should not
   * emit user-visible output that the outer save site will repeat one moment later.
   */
  internal fun shouldSaveRecording(
    trailFile: File,
    deviceClassifiers: List<String>,
    selectedDeviceConfiguration: String?,
    selfHealed: Boolean,
  ): Boolean {
    if (!resolveEffectiveSaveRecording()) return false
    if (selfHealed) return true
    if (useRecordedSteps == false) return true
    return !deviceAlreadyRecorded(trailFile, deviceClassifiers, selectedDeviceConfiguration)
  }

  /** The "this device already has a recording to replay" half of [shouldSaveRecording]. */
  private fun deviceAlreadyRecorded(
    trailFile: File,
    deviceClassifiers: List<String>,
    selectedDeviceConfiguration: String?,
  ): Boolean = when (recordingSaveTarget(trailFile, deviceClassifiers, selectedDeviceConfiguration)) {
    RecordingSaveTarget.CLASSIFIER_SIBLING ->
      computeRecordingTargetFile(trailFile, deviceClassifiers)?.exists() ?: true
    RecordingSaveTarget.UNIFIED_MERGE ->
      UnifiedRecordingWriter.unifiedTrailFullyRecordedForDevice(
        trailFile,
        deviceClassifiers,
        selectedDeviceConfiguration,
      )
  }

  /** Resolves the nullable `--[no-]save-recording` flag to its effective on/off value.
   * Defaults to `true` (save by default) when the user didn't specify either form. Always off
   * under `--device-setup`: that run's recording carries its setup, not the trail's default. */
  internal fun resolveEffectiveSaveRecording(): Boolean = deviceSetup == null && (saveRecording ?: true)

  /**
   * Companion of [shouldSaveRecording], called only when it returned `false`. Emits one
   * user-visible line saying the trail file was left as it was and why, for the one skip reason
   * worth surfacing: this run replayed an existing recording and no step self-healed. The explicit
   * opt-out (`--no-save-recording`) is silent because the user already knows they asked for it.
   *
   * Called only from the outer save sites (in-process loop, daemon delegate). The inner
   * generation site inside [runSingleTrailFile] deliberately omits the call so a single
   * skipped trail produces at most one log line per session.
   */
  private fun logSkippedRecording(
    trailFile: File,
    deviceClassifiers: List<String>,
    selectedDeviceConfiguration: String?,
  ) {
    if (!resolveEffectiveSaveRecording()) return // user explicitly opted out — silent skip
    val unchangedFile = when (recordingSaveTarget(trailFile, deviceClassifiers, selectedDeviceConfiguration)) {
      RecordingSaveTarget.CLASSIFIER_SIBLING -> computeRecordingTargetFile(trailFile, deviceClassifiers)
      RecordingSaveTarget.UNIFIED_MERGE -> UnifiedRecordingWriter.unifiedRecordingTarget(trailFile)
    } ?: return
    Console.info(skippedRecordingMessage(unchangedFile))
  }

  /**
   * Whether [sessionDir]'s session self-healed a step: its terminal status says so, or it logged a
   * self-heal hand-off (which survives even when the status mark was dropped). Asks
   * [ExecutionMode.selfHealed], the one definition every reporting surface shares, so the save
   * decision can't disagree with the report about whether a run healed.
   *
   * Reads only the status-change and self-heal logs (the log type is in each file's name), so
   * answering costs a couple of small files rather than a decode of the whole session. A missing
   * or unreadable directory answers `false`: nothing is written unless a heal is proven.
   *
   * Asks whether ANY status the session recorded carries the heal mark, rather than taking the
   * last one: raw log timestamps are not clock-normalized across host and device, so "last" by
   * timestamp can land on a status that isn't the session's final one.
   */
  internal fun sessionSelfHealed(sessionDir: File): Boolean {
    val logs = sessionDir.listFiles { f: File ->
      f.extension == "json" && SELF_HEAL_EVIDENCE_LOG_TYPES.any { f.name.endsWith("_$it.json") }
    }.orEmpty().mapNotNull { file ->
      runCatching {
        TrailblazeJsonInstance.decodeFromString(TrailblazeLog.serializer(), file.readText())
      }.getOrNull()
    }
    val recordingInfo = SessionRecordingInfo.fromLogs(logs)
    val statuses = logs.filterIsInstance<TrailblazeLog.TrailblazeSessionStatusChangeLog>()
      .map { it.sessionStatus }
      .ifEmpty { listOf(SessionStatus.Unknown) }
    return statuses.any { ExecutionMode.selfHealed(it, recordingInfo) }
  }

  /**
   * What this run replayed, so the save writes only the parts its AI drove. A run that drove every
   * step on purpose (`--no-use-recorded-steps`) writes all its steps, but its trailhead still
   * replayed. Null when the logs can't say what the AI drove: a heal logged without its step's
   * position, or a heal with no log at all. With no way to tell, the whole recording is written,
   * as before, and the save says so.
   *
   * [recordedItems] is what the save lowered the generated recording to. The generator moves every
   * tool the trailhead recorded after its first to the front of the first step, so the logs are
   * read again for how many it moved; if that doesn't match what the recording holds, the save
   * can't tell those tools from the step's own and this is null too.
   */
  internal fun replayedRun(
    sessionDir: File,
    deviceClassifiers: List<String>,
    recordedItems: List<TrailYamlItem>,
  ): UnifiedRecordingWriter.ReplayedRun? {
    fun wholeRecording(why: String): UnifiedRecordingWriter.ReplayedRun? {
      Console.log("[unified-record] $why, so every step of this recording is saved, replayed ones included.")
      return null
    }
    val logs = readSessionLogs(sessionDir)
    val moved = trailheadToolsMovedToFirstStep(logs, recordedItems)
      ?: return wholeRecording("Couldn't find the trailhead's extra tools in the recording's first step")
    if (useRecordedSteps == false) {
      return UnifiedRecordingWriter.ReplayedRun(deviceClassifiers, trailheadToolsInFirstStep = moved, stepsReRecorded = true)
    }
    val heals = logs.filterIsInstance<TrailblazeLog.SelfHealInvokedLog>()
    // A trailhead never heals (its failure ends the run), so every position is a `trail:` step's.
    val healedSteps = heals.map { it.stepIndex ?: return wholeRecording("A self-heal log doesn't say which step healed") }
      .toSet()
    if (healedSteps.isEmpty() && sessionSelfHealed(sessionDir)) {
      return wholeRecording("The session self-healed but logged no step it healed")
    }
    return UnifiedRecordingWriter.ReplayedRun(deviceClassifiers, healedSteps, moved)
  }

  /**
   * How many tools the recording generator moved from this session's trailhead to the front of
   * [recordedItems]' first step: all but the first the trailhead recorded. Null when [recordedItems]
   * doesn't hold them there, in order, behind that first tool.
   */
  private fun trailheadToolsMovedToFirstStep(logs: List<TrailblazeLog>, recordedItems: List<TrailYamlItem>): Int? {
    val inputs = recordingInputs(logs)
    val captured = runCatching {
      logs.generateRecordedTrailItems(
        createTrailblazeYaml(customTrailblazeToolClasses = inputs.customToolClasses),
        inputs.trailConfig,
        successfulObjectivesOnly = inputs.successfulObjectivesOnly,
      )
    }.getOrNull() ?: return null
    fun List<TrailYamlItem>.trailheadTools() =
      filterIsInstance<TrailYamlItem.TrailheadTrailItem>().firstOrNull()?.trailhead?.tools.orEmpty().map { it.name }
    val capturedHead = captured.trailheadTools()
    if (capturedHead.size <= 1) return 0
    val moved = capturedHead.drop(1)
    val firstStep = recordedItems.filterIsInstance<TrailYamlItem.PromptsTrailItem>()
      .firstOrNull()?.promptSteps?.firstOrNull()?.recording?.tools.orEmpty().map { it.name }
    val holdsThem = recordedItems.trailheadTools() == capturedHead.take(1) && firstStep.take(moved.size) == moved
    return moved.size.takeIf { holdsThem }
  }

  /** What [generateRecordingForSession] renders a session's recording with, read from its logs. */
  private class RecordingInputs(
    val trailConfig: TrailConfig?,
    val customToolClasses: Set<kotlin.reflect.KClass<out xyz.block.trailblaze.toolcalls.TrailblazeTool>>,
    val selectedDeviceConfiguration: String?,
    val successfulObjectivesOnly: Boolean,
  )

  private fun recordingInputs(logs: List<TrailblazeLog>): RecordingInputs {
    val startedStatus = logs
      .filterIsInstance<TrailblazeLog.TrailblazeSessionStatusChangeLog>()
      .map { it.sessionStatus }
      .filterIsInstance<SessionStatus.Started>()
      .firstOrNull()
    // Include driver-specific tool classes so the YAML serializer recognizes all tools that may
    // appear in the session logs (e.g., Playwright tools are not in
    // AllBuiltInTrailblazeToolsForSerialization).
    val driverType = startedStatus?.trailblazeDeviceInfo?.trailblazeDriverType
    return RecordingInputs(
      trailConfig = startedStatus?.toRecordingTrailConfig(),
      customToolClasses = driverType
        ?.let { recordingToolDescriptors.forDriverOrNull(it)?.toolClasses(it) }
        .orEmpty(),
      selectedDeviceConfiguration = startedStatus?.selectedDeviceConfiguration,
      successfulObjectivesOnly = TrailblazeHostYamlRunner.recordHealedStepsOnly(logs),
    )
  }

  /**
   * Every log in [sessionDir], in the order they were written. By name first: log files are named
   * in write order, and the timestamp sort below is stable, so logs stamped in the same millisecond
   * keep that order. listFiles() order is the filesystem's (unsorted on Linux), and a zero-width
   * objective window falls back to position, so an ObjectiveComplete listed before its
   * ObjectiveStart dropped the step's tools.
   */
  private fun readSessionLogs(sessionDir: File): List<TrailblazeLog> =
    sessionDir.listFiles()?.filter { it.extension == "json" }?.sortedBy { it.name }.orEmpty()
      .mapNotNull { file ->
        runCatching { TrailblazeJsonInstance.decodeFromString(TrailblazeLog.serializer(), file.readText()) }.getOrNull()
      }
      .sortedBy { it.timestamp }

  /**
   * The request a delegated run sends the daemon for one trail on one device. Everything the
   * daemon cannot see for itself — this shell's env, cwd, and flags — must be resolved here.
   */
  internal fun delegatedRunRequest(
    file: File,
    yamlContent: String,
    testName: String,
    deviceSpec: String?,
    useRecordedSteps: Boolean,
    initialArgs: Map<String, String>,
    envReader: (String) -> String? = System::getenv,
    originalYaml: String? = null,
    sessionId: SessionId? = null,
  ): CliRunRequest = CliRunRequest(
    yamlContent = yamlContent,
    trailFilePath = file.absolutePath,
    trailSourceUrl = originalYaml?.let { GitTrailSourceUrl.capture(file, it, envReader) },
    testName = testName,
    driverType = driverType,
    deviceId = deviceSpec,
    deviceClassifierOverride = resolvedDeviceClassifierOverride.map { it.classifier },
    llmProvider = llmProvider,
    llmModel = llmModel,
    useRecordedSteps = useRecordedSteps,
    showBrowser = !resolvedBrowserHeadless(),
    noLogging = noLogging,
    selfHeal = resolveSelfHealOverride(envReader),
    captureVideo = resolvedCaptureVideo(),
    turbo = turbo,
    captureLogcat = captureLogcat || captureAll,
    captureIosLogs = captureIosLogs || captureAll,
    captureMemory = captureMemory || captureAll,
    // Tri-state: forward the explicit flag value when the user passed
    // --capture-network / --no-capture-network, else null so the daemon inherits its
    // saved "Capture Network Traffic" setting (TrailblazeDesktopApp resolves
    // `request.captureNetworkTraffic ?: appConfig`). --capture-all forces it on.
    captureNetworkTraffic = if (captureAll) true else captureNetwork,
    maxLlmCalls = resolveEffectiveMaxLlmCalls(),
    initialMemorySeeds = parsedMemorySeeds(),
    initialMemorySensitiveSeeds = parsedSensitiveSeeds(),
    initialArgs = initialArgs,
    deviceConfiguration = deviceConfiguration,
    deviceBindings = delegatedDeviceBindings(
      yamlContent = yamlContent,
      explicitBindings = parsedDeviceBinds(),
      rawEnvironmentBindings = envReader(DEVICE_BINDINGS_ENV_VAR),
    ),
    snapshotBaseline = resolvedSnapshotBaseline(),
    snapshotBaselineThresholdPercent = snapshotBaselineThreshold,
    // Anchor the daemon's workspace `defaults.target` (rung-3) resolution at OUR cwd, not
    // the daemon's launch dir, so a run with no `config.target` targets the same app
    // `config get target` reports here. `run` isn't a forwarded subcommand, so this
    // executes in the user's CLI JVM — callerCwd() is the user's shell cwd.
    callerWorkspaceDir = CliCallerContext.callerCwd().toAbsolutePath().toString(),
    // The daemon resolves our workspace for its trailmap check, and cannot read our env.
    callerConfigDir = envReader(TrailblazeWorkspaceConfigResolver.CONFIG_DIR_ENV_VAR),
    trailheadReuse = trailheadReuse,
    sessionId = sessionId?.value,
    handlesUnsafeDeviceVerdict = verifyDeviceCleanup(envReader),
  )

  protected fun verifyDeviceCleanup(envReader: (String) -> String?): Boolean =
    envReader(VERIFY_DEVICE_CLEANUP_ENV_VAR).equals("true", ignoreCase = true)

  /**
   * Resolves the effective `self-heal` setting for this run, honoring the usual precedence:
   *   1. `--self-heal` CLI flag (explicit per-run intent).
   *   2. `TRAILBLAZE_SELF_HEAL_ENABLED` env var (CI / pipeline intent — a CI pipeline runner
   *      may set this on runner steps when the pipeline config opts in).
   *   3. Persisted `trailblaze config self-heal` setting (user's local default).
   *   4. Opt-in default (off).
   *
   * Companion resolver for JUnit runs: [xyz.block.trailblaze.host.rules.BaseHostTrailblazeTest]`
   * .resolveSelfHealFromEnvOrConfig()`, which is a 2-tier (env → config) subset — tests have no
   * CLI flag to honor.
   *
   * Delegated runs split this chain: the client sends tiers 1–2 ([resolveSelfHealOverride]) and
   * the daemon applies tiers 3–4 ([resolveSelfHeal]).
   */
  internal fun resolveEffectiveSelfHeal(
    envReader: (String) -> String? = System::getenv,
    persistedConfigReader: () -> Boolean? = ::readPersistedSelfHeal,
  ): Boolean = resolveSelfHeal(resolveSelfHealOverride(envReader), persistedConfigReader)

  /**
   * The `--self-heal` flag, else this shell's `TRAILBLAZE_SELF_HEAL_ENABLED`; null when neither
   * is set. A delegated run must send this rather than the bare flag: the daemon is a separate
   * process that never sees this shell's env, so without it a persisted `config self-heal`
   * outranks the env var.
   */
  internal fun resolveSelfHealOverride(envReader: (String) -> String? = System::getenv): Boolean? =
    selfHeal ?: envReader(SELF_HEAL_ENV_VAR)?.lowercase()?.toBooleanStrictOrNull()

  /**
   * Resolves the effective per-objective LLM call cap for this run, honoring:
   *   1. `--max-llm-calls` CLI flag (explicit per-run intent).
   *   2. `TRAILBLAZE_MAX_LLM_CALLS` env var (CI / pipeline cap — a build runner sets this
   *      once on shared steps rather than passing the flag per invocation).
   *   3. Workspace `trailblaze.yaml` `defaults.maxLlmCalls` (committed team-wide default —
   *      everyone in the workspace inherits the same cap without per-machine setup).
   *   4. Persisted per-machine `trailblaze config max-llm-calls` setting (individual
   *      developer's local fallback when the workspace file is silent).
   *   5. `null` — the agent falls back to its built-in default,
   *      `KoogStrategyGraphAgent.DEFAULT_MAX_LLM_CALLS` (25).
   *
   * Returns `null` (not a default integer) so the model-layer guard on `RunYamlRequest.init`
   * sees "unspecified" rather than a sentinel and only the runner constructor materializes
   * the default. Each tier is independently validated: malformed values (non-integer or
   * non-positive) fall through to the next tier with a single warning rather than crashing
   * the invocation.
   */
  internal fun resolveEffectiveMaxLlmCalls(): Int? = resolveEffectiveMaxLlmCalls(
    cwd = Paths.get(""),
    envReader = { name -> System.getenv(name) },
    persistedConfigReader = { CliConfigHelper.readConfig()?.maxLlmCalls },
  )

  /**
   * Testable overload — callers can inject [cwd] (used to discover the workspace
   * `trailblaze.yaml`), an [envReader] for the env-var tier, and a
   * [persistedConfigReader] for the persisted-config tier. The default-arg overload above
   * binds these to real process state.
   */
  internal fun resolveEffectiveMaxLlmCalls(
    cwd: java.nio.file.Path,
    envReader: (String) -> String?,
    persistedConfigReader: () -> Int?,
  ): Int? =
    maxLlmCalls
      ?: parsePositiveIntOrWarn(envReader("TRAILBLAZE_MAX_LLM_CALLS"), "TRAILBLAZE_MAX_LLM_CALLS env var")
      ?: workspaceMaxLlmCalls(cwd)
      ?: parsePositiveIntOrWarn(
        persistedConfigReader(),
        "persisted `trailblaze config max-llm-calls` value",
      )

  /**
   * Reads `defaults.maxLlmCalls` from the workspace `trailblaze.yaml` discovered from
   * [cwd], or null when no workspace file resolves or the field is absent / invalid.
   * Loader failures are caught and logged (inside
   * [TrailblazeWorkspaceConfigResolver.loadWorkspaceDefaults]) so a parse error in the
   * workspace file never blocks a CLI invocation — the cap falls through to the
   * persisted-config tier instead.
   *
   * Note the deliberate precedence inversion vs `defaults.target`
   * ([xyz.block.trailblaze.ui.TrailblazeSettingsRepo.getCurrentSelectedTargetApp]): here the
   * workspace default outranks the persisted per-machine value (a committed team cap should
   * win); there the persisted user selection outranks the workspace default (an explicit
   * target pick must stick).
   */
  private fun workspaceMaxLlmCalls(cwd: java.nio.file.Path): Int? {
    val loaded = TrailblazeWorkspaceConfigResolver.loadWorkspaceDefaults(
      fromPath = cwd,
      consumer = "max-llm-calls",
    ) ?: return null
    return parsePositiveIntOrWarn(
      loaded.defaults.maxLlmCalls,
      "${loaded.configFile.absolutePath} defaults.max-llm-calls",
    )
  }

  private fun parsePositiveIntOrWarn(raw: String?, source: String): Int? {
    if (raw == null) return null
    val parsed = raw.toIntOrNull()
    if (parsed == null || parsed <= 0) {
      Console.error("Ignoring $source=\"$raw\" — expected a positive integer.")
      return null
    }
    return parsed
  }

  private fun parsePositiveIntOrWarn(raw: Int?, source: String): Int? {
    if (raw == null) return null
    if (raw <= 0) {
      Console.error("Ignoring $source=$raw — expected a positive integer.")
      return null
    }
    return raw
  }

  /**
   * Memoized result of [parseMemorySeeds] for `--memory KEY=VAL` entries — populated by
   * the early validation block at the top of [call] so the in-process and daemon
   * request-build sites can both consume it without re-parsing. Empty when [call] has
   * not yet validated this run (test-only path; production callers always go through
   * [call] first).
   */
  private var resolvedMemorySeeds: Map<String, String> = emptyMap()

  /** Sensitive counterpart of [resolvedMemorySeeds] for `--secret KEY=VAL` entries. */
  private var resolvedSensitiveSeeds: Map<String, String> = emptyMap()

  /**
   * The merged `--args-file` (< precedence) + `--arg` (> precedence) provided values for the
   * in-flight [call], each a [JsonElement]. Bound per-trail against the trail's declared
   * `config.args:` right before dispatch. Populated by [call]'s early-validation block.
   */
  private var resolvedProvidedArgs: Map<String, JsonElement> = emptyMap()

  /**
   * Memoized result of [parseDeviceBinds] for `--bind NAME=DEVICE_ID` entries, carried onto each
   * run request as [RunYamlRequest.deviceBindings]. Same populate-in-[call] contract as
   * [resolvedMemorySeeds].
   */
  private var resolvedDeviceBinds: Map<String, String> = emptyMap()

  /** Per-call validated value of `--device-classifier`, shared by both execution paths. */
  private var resolvedDeviceClassifierOverride: List<TrailblazeDeviceClassifier> = emptyList()

  /**
   * Returns the resolved `--bind NAME=DEVICE_ID` map for the in-flight [call], falling back to a
   * fresh parse for test paths that build a [TrailCommand] outside `CommandLine` parsing. Same
   * cache invariant as [parsedMemorySeeds].
   */
  internal fun parsedDeviceBinds(): Map<String, String> =
    if (resolvedDeviceBinds.isNotEmpty() || deviceBinds.isEmpty()) {
      resolvedDeviceBinds
    } else {
      parseDeviceBinds(deviceBinds)
    }

  /**
   * Whether this run binds companion devices — `--bind`, or this shell's
   * `TRAILBLAZE_DEVICE_BINDINGS` — which decides whether a trail declaring single-device entries
   * beside its configuration runs as that configuration. The planner's prediction only: an
   * unparseable env value counts as none here, and the runtime reports it properly.
   */
  private fun bindsCompanionDevices(): Boolean = boundDeviceNames().isNotEmpty()

  /**
   * The device names this run binds — `--bind`, else this shell's `TRAILBLAZE_DEVICE_BINDINGS`, as
   * the runtime reads them — which pick among a trail's several configurations the one declaring
   * exactly those devices beyond its start device. The same prediction as [bindsCompanionDevices].
   */
  private fun boundDeviceNames(): Set<String> = parsedDeviceBinds().keys.ifEmpty {
    runCatching {
      MultiDeviceConfigurationResolver.parseDeviceBindings(System.getenv(DEVICE_BINDINGS_ENV_VAR)).keys
    }.getOrDefault(emptySet())
  }

  /**
   * Returns the resolved `--memory KEY=VAL` map for the in-flight [call]. Walks the raw
   * `memorySeeds` list as a fallback for test paths that construct a [TrailCommand]
   * outside `CommandLine` parsing — production callers always reach this through [call],
   * which populates [resolvedMemorySeeds] at validation time.
   *
   * Cache invariant: once [call] populates [resolvedMemorySeeds], later mutations of
   * [memorySeeds] (a test-only path) are NOT reflected by this accessor. Tests that need
   * to swap input lists must do so before [call] (or construct a fresh [TrailCommand]).
   * The check below short-circuits two equivalent "use the cache" cases — cache populated,
   * OR input empty (in which case the cache and a fresh parse would both be `emptyMap()`).
   */
  internal fun parsedMemorySeeds(): Map<String, String> =
    if (resolvedMemorySeeds.isNotEmpty() || memorySeeds.isEmpty()) {
      resolvedMemorySeeds
    } else {
      parseMemorySeeds(memorySeeds)
    }

  /** Sensitive counterpart of [parsedMemorySeeds] for `--secret KEY=VAL` entries. */
  internal fun parsedSensitiveSeeds(): Map<String, String> =
    if (resolvedSensitiveSeeds.isNotEmpty() || sensitiveSeeds.isEmpty()) {
      resolvedSensitiveSeeds
    } else {
      parseMemorySeeds(sensitiveSeeds)
    }

  /**
   * Binds the run's provided args ([resolvedProvidedArgs]) against ONE trail's declared
   * `config.args:`, returning the wire-encoded (JSON-string) map to seed — or `null` after
   * emitting a MISUSE error envelope. Fails before any device/LLM work on a missing required
   * arg, an unknown arg, a null value, or a value that can't coerce to its declared type.
   */
  private fun boundArgsWireOrReport(declaredArgs: Map<String, TrailArgConfig>?, target: String): Map<String, String>? =
    when (val result = TrailArgBinder.bind(declaredArgs, resolvedProvidedArgs)) {
      is TrailArgBinder.BindResult.Success -> TrailArgBinder.encodeProvided(result.args)
      is TrailArgBinder.BindResult.Failure -> {
        reportCliError(
          verb = "Run",
          target = target,
          reason = result.message,
          hint = "Declare the parameter under the trail's `config.args:`, or fix the --arg / --args-file value.",
        )
        null
      }
    }

  /**
   * Returns `true` when the user typed the deprecated `trail` alias instead of the canonical
   * `run` name. Walks from the injected [commandSpec] up to the root [CommandLine] and reads
   * its [picocli.CommandLine.ParseResult.originalArgs] — the first non-option token there is
   * the subcommand name as typed (option flags on the parent are filtered out so a future
   * top-level switch wouldn't shadow the detection).
   *
   * Returns `false` defensively when picocli hasn't populated the parse result yet (e.g. in
   * unit tests that construct the command directly) so the production-only warning never
   * fires from test paths.
   *
   * Caveat: picocli short-circuits `mixinStandardHelpOptions` (`-h`/`--help`) and `--version`
   * before [call] runs, so `trailblaze trail --help` renders usage as `Usage: trailblaze run …`
   * but never reaches this helper — no deprecation warning fires on those paths. That's the
   * right behaviour for `--help` (users expect instant, side-effect-free help output) and
   * matches every other deprecated CLI surface in this repo.
   *
   * `internal` (not `private`) so `TrailCommandAliasWarningTest` can drive each input shape
   * directly after a real picocli parse — the in-process [call] path covers too much
   * surface (LLM resolution, memory parsing, daemon delegation) to be a clean test driver
   * for this one heuristic.
   *
   * **Intentionally hardcoded, not a reusable pattern.** The literal `"trail"` is the only
   * deprecated alias in the CLI today, and this is a single-release deprecation. Don't
   * generalize into `wasInvokedViaAlias(name: String)` until there's a second alias to
   * motivate the shape — premature generalization here would also pull the `@Spec(SELF)
   * commandSpec` field below into wherever the generic helper lives. Removal trigger:
   * same trigger that drops `aliases = ["trail"]`; see
   * `docs/internal/devlog/2026-05-26-cli-trail-to-run-rename.md`.
   */
  internal fun wasInvokedViaTrailAlias(): Boolean {
    // Tests that construct TrailCommand directly (instead of going through picocli's
    // CommandLine.execute) never populate the @Spec-injected `commandSpec` lateinit
    // var — touching it would throw UninitializedPropertyAccessException. Treat the
    // uninitialized case as "definitely not via the alias" so the early-warning block
    // in [call] stays safe to call from direct-construction tests.
    if (!::commandSpec.isInitialized) return false
    var root: CommandLine? = commandSpec.commandLine() ?: return false
    while (root?.parent != null) {
      root = root.parent
    }
    val args = root?.parseResult?.originalArgs() ?: return false
    val subcommand = args.firstOrNull { !it.startsWith("-") } ?: return false
    return subcommand == "trail"
  }

  /**
   * Three-way resolution for replay vs. AI-driven execution:
   *   `--use-recorded-steps`      → force replay (use the trail's `recording:` tools verbatim).
   *   `--no-use-recorded-steps`   → force AI (ignore recordings, drive every step via LLM).
   *   (unset, null)               → auto-detect: AI mode if no `recording:` blocks present, replay if they are.
   *
   * Use `--no-use-recorded-steps` to re-run a trail with stale selectors and let the agent
   * re-pick selectors from current page state (which writes a fresh enriched recording).
   */
  private fun resolveUseRecordedSteps(yamlContent: String): Boolean =
    useRecordedSteps ?: createTrailblazeYaml().hasRecordedSteps(yamlContent)

  /**
   * Emits an author-facing banner describing the run's effective replay-vs-AI mode.
   *
   * Authors who pass `--use-recorded-steps` for deterministic replay otherwise have no
   * signal that the flag actually engaged — silent LLM calls during a supposedly-
   * deterministic run are an expensive surprise. Three states:
   *
   *   1. Flag set + loaded YAML has `recording:` blocks → "Replay mode: ..." (info).
   *      Per-step `runRecordedPrompt` is invoked for steps that have a usable recording.
   *      Caveats acknowledged in the wording: `--self-heal` can fall back to the LLM
   *      when a recorded tool fails, and steps without a `recording:` block fall back to
   *      `runAiPrompt` even with the flag set.
   *
   *   2. Flag set + loaded YAML has no `recording:` blocks → loud `Console.error` warning.
   *      The flag has no effect because there's nothing to replay; every step will go
   *      through `runAiPrompt`. Common cause is the directory-expansion lookup picking
   *      `blaze.yaml` over a sibling `<device-classifiers>.trail.yaml` because the
   *      on-disk filename's classifier list doesn't match the `--device <platform>`
   *      request — surface that diagnosis directly so the user can re-point at the file.
   *
   *   3. Flag unset/off → silent. The default AI-driven path is what the help text
   *      describes; no banner needed for the unsurprising case.
   *
   * Called from both the daemon-delegated path ([runViaDaemon]) and the in-process loop
   * ([runInProcess]) so the message appears regardless of which route the run took.
   */
  private fun logReplayModeBanner(
    file: File,
    yamlContent: String,
    effectiveUseRecordedSteps: Boolean,
  ) {
    val yamlHasRecording: Boolean = createTrailblazeYaml().hasRecordedSteps(yamlContent)
    if (useRecordedSteps == true && !yamlHasRecording) {
      Console.error(
        "Warning: --use-recorded-steps was set but the loaded trail (${file.name}) has no " +
          "`recording:` blocks. Per-step LLM rounds will still fire. " +
          "Check that the recording file (e.g. `<platform>.trail.yaml`) lives in the same " +
          "directory and matches the device classifiers from --device.",
      )
    } else if (effectiveUseRecordedSteps && yamlHasRecording) {
      // Wording is intentionally conditional. Replay mode short-circuits the LLM for steps
      // with a usable recording, but: (a) steps without `recording:` blocks still call
      // `runAiPrompt`, and (b) `--self-heal` can hand off to the LLM when a recorded tool
      // fails. Calling out both so the banner doesn't over-promise determinism.
      Console.info(
        "Replay mode: using each step's `recording:` tools verbatim (no LLM round-trips " +
          "for those steps). Steps without `recording:` blocks still call the LLM, and " +
          "`--self-heal` can fall back to the LLM if a recorded tool fails. Pass " +
          "--no-use-recorded-steps to force AI mode for every step.",
      )
    }
  }

  companion object {
    private const val VERIFY_DEVICE_CLEANUP_ENV_VAR = "TRAILBLAZE_VERIFY_DEVICE_CLEANUP"
    /**
     * The log types [sessionSelfHealed] reads: the status changes (a `SucceededWithSelfHeal` end)
     * and the self-heal hand-off. Named from the classes because a session's log files are named
     * after them.
     */
    private val SELF_HEAL_EVIDENCE_LOG_TYPES: List<String> = listOf(
      TrailblazeLog.TrailblazeSessionStatusChangeLog::class.java.simpleName,
      TrailblazeLog.SelfHealInvokedLog::class.java.simpleName,
    )

    /** What a passing run prints when it leaves [trailFile] as it was. */
    internal fun skippedRecordingMessage(trailFile: File): String =
      "Trail file unchanged: this run replayed its recording and no step needed self-healing " +
        "(${trailFile.absolutePath}). To re-record every step, run with --no-use-recorded-steps."

    internal fun daemonVersionLine(status: CliStatusResponse?, port: Int): String =
      "Daemon version: ${status?.version ?: if (status == null) "unknown (status unavailable)" else "unknown (not reported by daemon)"} (port $port)"

    /**
     * Parses `--memory KEY=VAL` (and `--secret KEY=VAL`) entries into a flat string
     * map. Split on the first `=` so values may contain `=` (e.g.
     * `--memory token=abc=def`). Requires a non-empty key — `--memory =foo` or
     * `--memory bar` (no `=`) throws so a typo fails fast at CLI parse rather than
     * silently dropping a seed. On repeated keys, later wins.
     *
     * Intentionally flat-strings-only — distinct from [KeyValueParser], which models
     * dot-notation nesting, JSON value inference, and indexed lists for general
     * structured CLI input. Memory seeds are always `Map<String, String>` end-to-end
     * (interpolation surface, scripting `ctx.memory.get(name)`, log persistence), so
     * fattening this parser with type inference would let a typed value silently land
     * in a downstream consumer that's typed as `String`.
     */
    internal fun parseMemorySeeds(raw: List<String>): Map<String, String> {
      val out = LinkedHashMap<String, String>()
      for (entry in raw) {
        val eq = entry.indexOf('=')
        require(eq > 0) {
          "Invalid --memory entry \"$entry\" — expected KEY=VAL with a non-empty KEY."
        }
        val key = entry.substring(0, eq)
        val value = entry.substring(eq + 1)
        out[key] = value
      }
      return out
    }

    /**
     * Parses `--bind NAME=DEVICE_ID` entries into the per-run bindings map.
     *
     * Rejects a repeated NAME rather than last-wins: the wire form is a map, so a second entry for
     * one name is invisible by the time [MultiDeviceConfigurationResolver] validates it, and the
     * device the operator named first would go unbound with nothing reported. A blank NAME is
     * rejected here too (it has no `=` at a positive index). A blank DEVICE_ID and every other
     * shape (unknown name, start-device name, one device bound twice) are the resolver's checks,
     * which report against the trail's own `config.devices:`.
     */
    internal fun parseDeviceBinds(raw: List<String>): Map<String, String> {
      val out = LinkedHashMap<String, String>()
      for (entry in raw) {
        val eq = entry.indexOf('=')
        require(eq > 0) {
          "Invalid --bind entry \"$entry\" — expected NAME=DEVICE_ID with a non-empty NAME " +
            "(e.g. --bind buyer=emulator-5562)."
        }
        // Trimmed because picocli's `split = ","` does not: `--bind "a=x, b=y"` would otherwise
        // bind the name " b", which no `switchDevice(name=…)` can then address.
        val name = entry.substring(0, eq).trim()
        val deviceId = entry.substring(eq + 1).trim()
        require(name.isNotEmpty()) {
          "Invalid --bind entry \"$entry\" — expected NAME=DEVICE_ID with a non-empty NAME " +
            "(e.g. --bind buyer=emulator-5562)."
        }
        require(name !in out) {
          "--bind names '$name' more than once (\"${out.getValue(name)}\" then \"$deviceId\"). " +
            "Bind each name once."
        }
        out[name] = deviceId
      }
      return out
    }

    /**
     * Why a run carrying `--bind` / `--configuration` must not be delegated to the running daemon,
     * or null when delegating is fine.
     *
     * A daemon decodes run requests with `ignoreUnknownKeys`, so one that predates these fields
     * drops them and resolves the device set from its own startup `TRAILBLAZE_DEVICE_BINDINGS`
     * instead — a trail driving the devices some earlier lane bound, and passing. That is the exact
     * failure the flags exist to prevent, and it lands on the FIRST run after an upgrade, when a
     * daemon started before it is still up. The version check in `checkAndRestartStaleDaemon`
     * doesn't cover it: it compares build strings, and every source checkout reports
     * "Developer Build".
     *
     * [daemonCapabilities] is a lambda so the status round trip happens only for a run that
     * actually depends on these fields — and so the gate lives in one place rather than being
     * duplicated by the caller. It returns null when the read failed while the daemon answered its
     * liveness probe; delegation proceeds then, because refusing on a transient status hiccup would
     * break a working setup, and `checkAndRestartStaleDaemon` treats the same read the same way.
     */
    internal fun perRunDeviceBindingsRejection(
      requestsPerRunDeviceBindings: Boolean,
      daemonCapabilities: () -> Set<String>?,
    ): String? {
      if (!requestsPerRunDeviceBindings) return null
      val capabilities = daemonCapabilities() ?: return null
      if (CliDaemonCapabilities.PER_RUN_DEVICE_BINDINGS in capabilities) return null
      return "the running daemon predates per-run device bindings, so it would ignore " +
        "--bind/--configuration and resolve this trail's devices from its own startup " +
        "$DEVICE_BINDINGS_ENV_VAR instead"
    }

    /**
     * Why a run carrying `--snapshot-baseline` must not be delegated to the running daemon, or
     * null when delegating is fine.
     *
     * Same `ignoreUnknownKeys` hazard as [perRunDeviceBindingsRejection], and the same shape of
     * silent pass: a daemon that predates the field drops it, runs the trail with no comparison,
     * and reports success — a baseline gate that never ran looks exactly like one that passed.
     * Refusing is the only honest answer, because the caller asked for a comparison.
     */
    internal fun snapshotBaselineRejection(
      requestsSnapshotBaseline: Boolean,
      daemonCapabilities: () -> Set<String>?,
    ): String? {
      if (!requestsSnapshotBaseline) return null
      val capabilities = daemonCapabilities() ?: return null
      if (CliDaemonCapabilities.SNAPSHOT_BASELINE in capabilities) return null
      return "the running daemon predates --snapshot-baseline, so it would ignore the flag and " +
        "run this trail without comparing its snapshots to any baseline"
    }

    /** Refuses delegating a `loop` to a daemon that would discard its trailhead reuse answer. */
    internal fun trailheadReuseRejection(
      requestsTrailheadReuse: Boolean,
      daemonCapabilities: () -> Set<String>?,
    ): String? {
      if (!requestsTrailheadReuse) return null
      val capabilities = daemonCapabilities() ?: return null
      if (CliDaemonCapabilities.TRAILHEAD_REUSE in capabilities) return null
      return "the running daemon predates trailhead reuse, so it would ignore whether loop asked for " +
        "it: passes would reuse a setup, or not, by the daemon's own setting"
    }

    /** Refuses silent delegation to a daemon that would discard `--device-classifier`. */
    internal fun deviceClassifierRejection(
      requestsDeviceClassifier: Boolean,
      daemonCapabilities: () -> Set<String>?,
    ): String? {
      if (!requestsDeviceClassifier) return null
      val capabilities = daemonCapabilities() ?: return null
      if (CliDaemonCapabilities.DEVICE_CLASSIFIER in capabilities) return null
      return "the running daemon predates --device-classifier, so it would ignore the flag and " +
        "select recordings using only the connected device's physical classifiers"
    }

    /**
     * Refuses delegating from a workspace with its own trailmaps to a daemon that predates the
     * check keeping them in use: it drops the caller's workspace and runs whatever copy it loaded.
     */
    internal fun workspaceTrailmapsRejection(
      callerHasWorkspaceTrailmaps: Boolean,
      daemonCapabilities: () -> Set<String>?,
    ): String? {
      if (!callerHasWorkspaceTrailmaps) return null
      val capabilities = daemonCapabilities() ?: return null
      if (CliDaemonCapabilities.WORKSPACE_TRAILMAPS in capabilities) return null
      return "the running daemon predates the check that runs this workspace's own trailmaps, so " +
        "it could run a bundled or another checkout's copy instead"
    }

    /**
     * Merges the optional `--args-file` (applied first) and the `--arg KEY=VAL` list (overrides
     * per key) into the provided-args map bound at dispatch. Throws [IllegalArgumentException]
     * (→ CLI MISUSE) on a malformed `--arg` entry or an unreadable/non-map args file.
     *
     * A `--arg` value is ALWAYS a JSON string ([JsonPrimitive] of `VAL`); declaration-driven
     * coercion at bind time turns `retries=3` into a number for an `integer` arg, so `--arg
     * x=null` is the 4-char string, never JSON null. An args-file value keeps its parsed
     * YAML/JSON shape, so a YAML null surfaces as JSON null and is rejected loudly at bind.
     */
    internal fun parseProvidedArgs(argSeeds: List<String>, argsFile: File?): Map<String, JsonElement> {
      val merged = LinkedHashMap<String, JsonElement>()
      argsFile?.let { merged.putAll(parseArgsFile(it)) }
      for (entry in argSeeds) {
        val eq = entry.indexOf('=')
        require(eq > 0) {
          "Invalid --arg entry \"$entry\" — expected KEY=VAL with a non-empty KEY."
        }
        merged[entry.substring(0, eq)] = JsonPrimitive(entry.substring(eq + 1))
      }
      return merged
    }

    private fun parseArgsFile(file: File): Map<String, JsonElement> {
      require(file.exists()) { "--args-file not found: ${file.path}" }
      require(file.isFile) { "--args-file is not a regular file: ${file.path}" }
      // Read OUTSIDE the parse try: an I/O failure (e.g. permission denied) is not a syntax
      // error, and labeling it "not valid YAML/JSON" sends the user debugging the wrong thing.
      val text = try {
        file.readText()
      } catch (e: java.io.IOException) {
        throw IllegalArgumentException("--args-file ${file.path} could not be read: ${e.message}")
      }
      val node = try {
        Yaml.default.parseToYamlNode(text)
      } catch (e: Exception) {
        throw IllegalArgumentException("--args-file ${file.path} is not valid YAML/JSON: ${e.message}")
      }
      require(node is YamlMap) { "--args-file ${file.path} must be a map of arg-name to value." }
      return node.entries.entries.associate { (k, v) -> k.content to YamlJsonBridge.yamlNodeToJsonElement(v) }
    }

    /**
     * Reads `--device-setup`: a path to a `*.tools.yaml` file, or the list itself as inline JSON (a value
     * starting with `[`). Returns its tool calls as the JSON string seeded under
     * [DeviceSetupToolsMemory.DEVICE_SETUP_TOOLS_MEMORY_KEY]: an array of single-key `{toolName: args}` objects.
     */
    internal fun parseSetupOption(value: String): String {
      val file = File(value)
      if (!file.isFile && value.trimStart().startsWith("[")) return parseSetup(value, "(inline)").toString()
      return parseSetupFile(file)
    }

    /** [parseSetupOption] for a file. */
    internal fun parseSetupFile(file: File): String {
      require(file.isFile) { "--device-setup not found: ${file.path}" }
      val text = try {
        file.readText()
      } catch (e: java.io.IOException) {
        throw IllegalArgumentException("--device-setup ${file.path} could not be read: ${e.message}")
      }
      return parseSetup(text, file.path).toString()
    }

    /** Validates setup-tools YAML (or JSON) [text] and returns it as a JSON array. */
    internal fun parseSetup(text: String, source: String): JsonArray {
      val node = try {
        Yaml.default.parseToYamlNode(text)
      } catch (e: Exception) {
        throw IllegalArgumentException("--device-setup $source is not valid YAML/JSON: ${e.message}")
      }
      val calls = YamlJsonBridge.yamlNodeToJsonElement(node)
      require(calls is JsonArray && calls.isNotEmpty()) {
        "--device-setup $source must be a non-empty list of tool calls (`- toolName: { ... }`)."
      }
      calls.forEachIndexed { index, call ->
        require(call is JsonObject && call.size == 1 && call.values.single() !is JsonArray) {
          "--device-setup $source item ${index + 1} must be one tool call: `toolName: { args }`."
        }
      }
      return calls
    }

    /**
     * Derives a meaningful test name from a trail file.
     *
     * For the standard subdirectory layout (e.g., `test-counter/trail.yaml` or
     * `test-counter/blaze.yaml`), uses the parent directory name. Otherwise falls
     * back to the filename without extension.
     */
    fun deriveTestName(file: File): String {
      val baseName = file.nameWithoutExtension
      return if (baseName == "trail" || baseName == "recording.trail" || baseName == "blaze") {
        file.absoluteFile.parentFile?.name ?: baseName
      } else {
        baseName
      }
    }

    /**
     * The companion bindings a DELEGATED run of [yamlContent] carries: `--bind` when passed, and
     * otherwise, for a mixed trail or one declaring several configurations, this shell's
     * `TRAILBLAZE_DEVICE_BINDINGS`.
     *
     * The planner judges those trails' `skip:` by which devices this shell binds
     * ([boundDeviceNames]), but a delegated run executes with the daemon's own startup environment.
     * Without forwarding, a daemon started with other bindings or none would run a different cast
     * than this shell planned: single-device for a mixed trail, another configuration (or a
     * refusal) for a multi-configuration one. These are exactly the trails the runtime reads
     * bindings for when selecting a configuration. A trail with one configuration and no
     * single-device entries binds it either way and still resolves members from the daemon's env,
     * and on a trail declaring no configuration a request binding is a hard error where the env
     * var is ignored. An unparseable value forwards nothing, as the planner counted none; the
     * daemon reports its own.
     */
    /**
     * Whether any of [runFiles] would carry this shell's `TRAILBLAZE_DEVICE_BINDINGS` on its delegated
     * run request ([delegatedDeviceBindings]) — so the run depends on a daemon that honors per-run
     * bindings, exactly as a `--bind` run does.
     */
    internal fun forwardsEnvironmentBindings(
      runFiles: List<File>,
      explicitBindings: Map<String, String>,
      rawEnvironmentBindings: String?,
    ): Boolean = explicitBindings.isEmpty() && runFiles.any { file ->
      runCatching {
        delegatedDeviceBindings(
          yamlContent = TrailYamlTemplateResolver.resolve(file.readText(), file),
          explicitBindings = emptyMap(),
          rawEnvironmentBindings = rawEnvironmentBindings,
        ).isNotEmpty()
      }.getOrDefault(false)
    }

    internal fun delegatedDeviceBindings(
      yamlContent: String,
      explicitBindings: Map<String, String>,
      rawEnvironmentBindings: String?,
    ): Map<String, String> {
      if (explicitBindings.isNotEmpty()) return explicitBindings
      val selectsByBindings = runCatching {
        TrailRecordings.isUnifiedTrailContent(yamlContent) &&
          createTrailblazeYaml().decodeUnifiedTrailConfig(yamlContent).let {
            val configurations = it.multiDeviceConfigurationNames
            configurations.size > 1 || (it.declaresSingleDeviceEntries && configurations.isNotEmpty())
          }
      }.getOrDefault(false)
      if (!selectsByBindings) return emptyMap()
      return runCatching { MultiDeviceConfigurationResolver.parseDeviceBindings(rawEnvironmentBindings) }
        .getOrDefault(emptyMap())
    }

    /**
     * Reads [file], resolves `{{var}}` template placeholders via [TrailYamlTemplateResolver],
     * and returns the parsed [TrailConfig] — or null if the file can't be read, the templates
     * can't be resolved, or the resolved YAML can't be decoded. Use this anywhere a pre-pass
     * needs to inspect config metadata before the runner takes over: the runner itself parses
     * the same resolved YAML, so pre-pass decisions stay consistent with what actually executes.
     *
     * [deviceConfiguration], [bindsCompanionDevices] and [boundDeviceNames] are the run's
     * `--device-configuration`, whether it binds companions, and which. Together they decide which multi-device configuration the run
     * binds (`UnifiedTrailConfig.implicitMultiDeviceConfigurationName`), and so whether a `skip:`
     * keyed by that configuration applies. Without them a mixed trail run with `--bind` would be
     * judged as the single-device run it isn't, and a trail its author disabled for the pair runs.
     *
     * Without template resolution, a placeholder that breaks raw-YAML syntax (e.g., an unquoted
     * `{{VAR}}` that the parser reads as a flow mapping) would fail to decode here while
     * succeeding at run time — silently bypassing any pre-pass gate (skip detection, tag filter)
     * the caller depends on.
     */
    fun readResolvedTrailConfig(
      file: File,
      deviceClassifiers: List<TrailblazeDeviceClassifier> = emptyList(),
      deviceConfiguration: String? = null,
      bindsCompanionDevices: Boolean = false,
      boundDeviceNames: Set<String> = emptySet(),
    ): TrailConfig? = try {
      val rawYaml = file.readText()
      val resolvedYaml = TrailYamlTemplateResolver.resolve(rawYaml, file)
      val trailblazeYaml = createTrailblazeYaml()
      val selectedDeviceConfiguration = if (TrailRecordings.isUnifiedTrailContent(resolvedYaml)) {
        val unified = trailblazeYaml.decodeUnifiedTrailConfig(resolvedYaml)
        // An explicit name is kept even when the trail doesn't declare it: the runtime rejects it
        // (MultiDeviceConfigurationResolver.selectConfigurationName), so planning must not swap in
        // the sole configuration and let that configuration's `skip:` hide the error. An undeclared
        // name matches no configuration-keyed skip. Only a trail declaring no configuration ignores
        // it, as the runtime ignores the env var there.
        MultiDeviceConfigurationResolver.effectiveConfigurationName(
          requestConfigurationName = deviceConfiguration,
          environmentConfigurationName = System.getenv(DEVICE_CONFIGURATION_ENV_VAR),
        )?.takeIf { unified.multiDeviceConfigurationNames.isNotEmpty() }
          ?: unified.implicitMultiDeviceConfigurationName(bindsCompanionDevices, boundDeviceNames)
      } else {
        null
      }
      // Pass the device's classifiers so a unified trail's per-classifier `devices:`/`skip:` pins
      // resolve for the device under test (empty list → device-agnostic: any-classifier skip fires).
      trailblazeYaml.extractTrailConfig(resolvedYaml, deviceClassifiers, selectedDeviceConfiguration)
    } catch (_: Exception) {
      null
    }

    /**
     * Returns the trimmed `skip:` reason from the trail's `config:` block, or null if the trail
     * is not marked skipped. A blank reason (`skip: ""`) is treated as not-skipped so an empty
     * value doesn't silently disable a trail. Read-or-parse failures return null and defer error
     * reporting to the runner, which produces a clearer "failed to decode" message in context.
     */
    fun readSkipReason(file: File): String? =
      readResolvedTrailConfig(file)?.skip?.trim()?.takeIf { it.isNotEmpty() }

    /**
     * Expands directory arguments to their contained trail files (`*.trail.yaml` + `blaze.yaml`)
     * recursively. Plain file arguments pass through unchanged.
     *
     * **One pick per distinct trail, not per directory.** A directory can hold either
     * (a) several DISTINCT scenarios, each a self-contained unified `<scenario>.trail.yaml`
     * carrying its own `config.id` (the canonical named-file layout — e.g. `catalog/` holding
     * `conditional-item.trail.yaml`, `multiple-items.trail.yaml`, `overlay-tap.trail.yaml`), or
     * (b) the classifier variants of a SINGLE trail — a `blaze.yaml` (NL source of truth)
     * plus one or more platform-specific recordings (`<classifiers>.trail.yaml`) that share one
     * identity. Case (a) must expand to EVERY scenario; case (b) must collapse to one pick
     * (returning every file would double-bill — the NL file gets an AI run, then the recording
     * gets a deterministic replay).
     *
     * We distinguish the two per file by content (see [isDistinctNamedScenario]): a file whose
     * content is unified-format — and isn't the bare `trail.yaml` — is a self-contained
     * named trail, and every one expands. Everything else — the bare `trail.yaml`, NL definitions,
     * and the v1 `<classifier>.trail.yaml` recordings — collapses into one legacy bucket for the
     * directory, from which [resolveSingleTrail] delegates to
     * [TrailRecordings.findBestTrailResourcePath] — the same resolver
     * `BaseHostTrailblazeTest.runFromResource` and the eval harnesses use — so the
     * classifier-priority order (e.g. `web.trail.yaml` &gt; `blaze.yaml` when `--device web`) is
     * picked exactly once. Nested directories are still walked, so a workspace `trails/` directory
     * expands to one file per distinct trail, never 2·N.
     *
     * [deviceClassifiers] threads through from the resolved `--device` so the resolver picks
     * a classifier-matched recording when one exists. Production callers use
     * [DeviceClassifierResolver.resolveFromSpec] to enrich the list with a phone-vs-tablet
     * category by probing `xcrun simctl` / `adb`, so `--device ios/<UDID>` against an iPhone
     * sim yields `[ios, iphone]` and picks `ios-iphone.trail.yaml` over a platform-level
     * `ios.trail.yaml`. Tests that call this function directly typically pass the pure-parse
     * result from [parseDeviceClassifiersFromSpec] (platform-only) and pin the platform-level
     * fallback contract.
     *
     * When [deviceClassifiers] is empty (no `--device`, or a device spec we can't parse), the
     * resolver only matches `blaze.yaml` / `trailblaze.yaml`. If the legacy bucket has *only*
     * platform-specific recordings in that case, we fall back to the first alphabetically and
     * emit a one-line warning — naming the recordings that were skipped if there's more than
     * one, or noting that the lone recording is being run regardless of device classifiers if
     * there's only one. Pass `--device` to pick the right one. Named-scenario groups (case (a))
     * never warn: a unified file resolves its own per-classifier recording internally, and its
     * `<scenario>.trail.yaml` name is not classifier-derived, so the resolver legitimately finds
     * no classifier match and we just run the file.
     *
     * The walk itself is [TrailDiscovery.discoverTrailFiles] — the same discovery the desktop
     * scanner, MCP trail listing, and `trailblaze check` use — so directory expansion inherits
     * its exclude set ([TrailDiscovery.DEFAULT_EXCLUDED_DIRS]: `build/`, `.gradle/`, `.git/`,
     * `node_modules/`, `.trailblaze/`, `.claude/`) and its no-follow symlink policy. Two
     * consequences worth calling out: a trail sitting under an excluded directory (a stale
     * copy in `build/`, a sibling agent's WIP in `.claude/worktrees/`) is not expanded, and
     * an in-tree symlinked directory is not traversed (intentional — see the [TrailDiscovery]
     * KDoc). A directory the user names *explicitly* is always scanned, whatever it's called:
     * the exclude set only prunes subdirectories, and a symlinked argument is canonicalized
     * before the walk so it still resolves — with results mapped back into the argument's
     * own path frame, so de-duplication against overlapping file arguments and reported
     * paths stay in the frame the user typed.
     *
     * Results are sorted by absolute path for stable run order and de-duplicated so passing
     * both a directory and a file under it (or two overlapping globs) doesn't run the same
     * trail twice.
     *
     * [readText] reads a file for scenario detection; tests pass a failing one to reach the
     * unreadable-file branch, which a permission bit can't reach when tests run as root.
     */
    fun expandTrailFiles(
      files: List<File>,
      deviceClassifiers: List<TrailblazeDeviceClassifier> = emptyList(),
      readText: (File) -> String = File::readText,
    ): List<File> {
      val expanded = mutableListOf<File>()
      for (arg in files) {
        if (arg.isDirectory) {
          // [TrailDiscovery]'s walk refuses to descend through a symlinked *root* (its
          // no-follow policy reads the root's own attributes too). `arg.isDirectory` above
          // follows links, so an explicitly-passed symlinked directory lands here —
          // canonicalize it for the walk; only in-tree symlinks stay untraversed. If both
          // canonicalization attempts fail (a race with deletion, permission revocation),
          // warn instead of silently expanding to nothing — the un-canonicalized root
          // yields an empty walk under TrailDiscovery's symlinked-root policy.
          val argPath = arg.toPath()
          val walkRoot = if (Files.isSymbolicLink(argPath)) {
            runCatching { argPath.toRealPath() }
              .recoverCatching { arg.canonicalFile.toPath() }
              .getOrElse {
                Console.error(
                  "Warning: cannot resolve symlinked directory ${arg.path}; trail discovery " +
                    "does not follow symlinked roots, so no trails will be expanded from it.",
                )
                argPath
              }
          } else {
            argPath
          }
          val discovered = TrailDiscovery.discoverTrailFiles(walkRoot)
          // Map results back into the argument's own path frame (`trails-link/foo` instead
          // of the resolved real path) so the final `distinctBy { it.absoluteFile }` still
          // collapses an overlapping file argument passed through the same symlink, and
          // reported paths stay consistent with what the user typed.
          val inArgFrame = if (walkRoot == argPath) {
            discovered
          } else {
            discovered.map { argPath.resolve(walkRoot.relativize(it.toPath())).toFile() }
          }
          val byParent: Map<File, List<File>> = inArgFrame
            // [TrailDiscovery] matches `trailblaze.yaml` because that name is also used as
            // an alias for `blaze.yaml` in the NL-definition list, and its own anchor rule
            // only excludes the single workspace config resolved via `findWorkspaceRoot`.
            // The CLI is stricter: a `trailblaze.yaml` under ANY `config/` directory is
            // treated as workspace config, never a runnable trail — scratch directories
            // (no `trails/config/` anchor) hold config files too. Other `trailblaze.yaml`
            // files (e.g. NL definitions outside a `config/` directory) pass through
            // unchanged.
            .filterNot { it.parentFile?.name == "config" && it.name == "trailblaze.yaml" }
            // `parentFile` is non-null here: the walk root is a directory, and discovery
            // only emits regular files strictly below it, so every entry has a directory
            // parent.
            .groupBy { it.parentFile.absoluteFile }
          val sortedDirs = byParent.keys.sortedBy { it.absolutePath }
          for (dir in sortedDirs) {
            // Split the directory's files into distinct named scenarios vs the legacy
            // single-trail bucket (see [isDistinctNamedScenario]). Named scenarios each expand;
            // the legacy bucket — NL definitions, the unified `trail.yaml`, and classifier-variant
            // recordings of ONE trail — collapses to a single classifier-priority pick.
            val (namedScenarioFiles, legacyFiles) = byParent.getValue(dir)
              .partition { isDistinctNamedScenario(it, readText) }
            // Each named scenario is a self-contained trail; run every one (sorted for stable
            // order). No classifier resolution or device-mismatch warning: a unified file lowers
            // its own per-classifier recording at run time, and its name is not classifier-derived.
            namedScenarioFiles.sortedBy { it.absolutePath }.forEach { expanded += it }
            if (legacyFiles.isNotEmpty()) {
              resolveSingleTrail(dir, legacyFiles, deviceClassifiers)?.let { expanded += it }
            }
          }
        } else {
          expanded += arg
        }
      }
      return expanded.distinctBy { it.absoluteFile }
    }

    /**
     * True when [file] is a **named unified trail**: its content is unified-format
     * ([TrailRecordings.isUnifiedTrailContent] — the shared discriminator the requireRecordings
     * gate and the coverage scripts also use) AND its name is not the bare
     * [TrailRecordings.UNIFIED_TRAIL_FILENAME] (`trail.yaml`). Several such files can share one
     * directory — the sample-app `catalog/` holds `conditional-item.trail.yaml`,
     * `multiple-items.trail.yaml`, …; the eval suite holds `tenKey.trail.yaml`, `openUrl.trail.yaml`,
     * … — and each is its own runnable trail, so directory expansion must yield every one.
     *
     * Everything else is a single-trail representative that collapses into the directory's legacy
     * bucket: the bare `trail.yaml` (a directory's canonical unified trail), NL definitions
     * (`blaze.yaml` / `trailblaze.yaml`), and the v1 `<classifier>.trail.yaml` recordings the legacy
     * save path emits — v1 documents are root-level *lists* and never carry the column-0 `trail:`
     * key, so the two shapes never collide. Detecting by content rather than by filename or
     * `config.id` is deliberate — it expands named unified trails that carry no id (the eval suite)
     * that a filename/id heuristic would miss, and never splits a trail's v1 classifier variants
     * apart even when they were stamped with mutually inconsistent ids.
     *
     * The line scan needs no `{{var}}` template resolution (the `trail:` key is structural, not a
     * templated value), so a unified file whose unquoted template is invalid as raw YAML still
     * expands. A file that scans as unified but fails to *decode* also expands on its own — the
     * runner then surfaces the decode error against that file, rather than the expander silently
     * folding it into the legacy bucket. Unreadable files fall through to the legacy bucket.
     */
    private fun isDistinctNamedScenario(file: File, readText: (File) -> String): Boolean {
      // NL definitions are guarded by name as well as the bare `trail.yaml`: both are
      // single-trail representatives whatever their content, so neither may bypass the
      // legacy bucket's classifier resolution (an NL file that somehow carried a root
      // `trail:` key would otherwise expand AND remain the bucket's NL fallback —
      // double-billing the trail).
      if (TrailRecordings.isUnifiedTrailFile(file.name)) return false
      if (TrailRecordings.isNlDefinitionFile(file.name)) return false
      return runCatching { TrailRecordings.isUnifiedTrailContent(readText(file)) }
        .getOrDefault(false)
    }

    /**
     * Resolves ONE runnable trail file for the legacy single-trail bucket of a directory — the
     * classifier-variant recordings plus any NL definition (`blaze.yaml` / `trailblaze.yaml`) /
     * unified `trail.yaml` that all represent the same trail. Named scenarios are handled directly
     * in [expandTrailFiles] and never reach here.
     *
     * Delegates to [TrailRecordings.findBestTrailResourcePath] (classifier-priority order), with
     * [doesResourceExist] gated on the bucket's own filenames. Without that gate, a `config/`
     * directory holding both the workspace config (`trailblaze.yaml`) and a sibling recording
     * would let the resolver probe the pre-filtered-out `trailblaze.yaml` on disk and resurrect
     * it — so constraining the probe to files that survived the walk keeps the exclusion
     * authoritative even if the resolver's candidate list widens in the future.
     *
     * When the resolver returns an NL fallback despite a `<platform>-*.trail.yaml` being present,
     * we prefer the platform-prefixed recording — a workaround for the CLI's single-classifier
     * limitation (see [parseDeviceClassifiersFromSpec]). The host driver saves recordings using
     * the device's *full* classifier list (an iPhone run writes `ios-iphone.trail.yaml`, not
     * `ios.trail.yaml`), but the CLI computes `[ios]` at plan time, so the resolver's candidate
     * list (`[ios.trail.yaml, trail.yaml, blaze.yaml, …]`) can't match the multi-segment name.
     * "Most specific" is approximated by longest filename (more hyphenated classifier segments),
     * tie-broken alphabetically so multiple same-width captures in one dir pick deterministically.
     *
     * If nothing matches, we still return the alphabetically-first file so the CLI surface stays
     * usable, and warn on stderr that the requested `--device` was ignored (a recording for a
     * different device is running).
     */
    private fun resolveSingleTrail(
      dir: File,
      bucketFiles: List<File>,
      deviceClassifiers: List<TrailblazeDeviceClassifier>,
    ): File? {
      if (bucketFiles.isEmpty()) return null
      val allowedNames = bucketFiles.map { it.name }.toSet()
      val picked = TrailRecordings.findBestTrailResourcePath(
        path = dir.absolutePath,
        deviceClassifiers = deviceClassifiers,
        doesResourceExist = { File(it).name in allowedNames && File(it).exists() },
      )
      val finalPicked: String? = if (
        picked != null &&
        deviceClassifiers.isNotEmpty() &&
        TrailRecordings.isNlDefinitionFile(File(picked).name)
      ) {
        val platformPrefix = "${deviceClassifiers.first().classifier}-"
        val platformRecording = bucketFiles
          .asSequence()
          .filter { TrailRecordings.isRecordingFile(it.name) }
          .filter { it.name.startsWith(platformPrefix) }
          .sortedWith(compareByDescending<File> { it.name.length }.thenBy { it.name })
          .firstOrNull()
        platformRecording?.absolutePath ?: picked
      } else {
        picked
      }
      if (finalPicked != null) return File(finalPicked)

      // No NL definition and no classifier-matched recording in this bucket. Run the
      // alphabetically-first file (all share this parent dir, so absolute-path order equals
      // name order) so the CLI surface stays usable, and warn that the requested device was
      // silently ignored. Route via [Console.error] (stderr) so the warning survives
      // `--quiet`/JSON modes, matching the device-resolution error envelopes elsewhere in this
      // file. Phrase the hint as a "platform-prefixed `--device`" so a user who passed
      // `--device <instance-id>` (no platform prefix) understands the platform segment is what
      // disambiguates here.
      val candidates = bucketFiles.sortedBy { it.absolutePath }
      val hint = "Pass a platform-prefixed `--device <platform>` (e.g. `--device android`) " +
        "to pick the right one."
      if (candidates.size > 1) {
        Console.error(
          "Warning: ${dir.absolutePath} contains multiple recordings and no `blaze.yaml`; " +
            "running ${candidates.first().name} and skipping " +
            "${candidates.drop(1).joinToString(", ") { it.name }}. $hint",
        )
      } else {
        Console.error(
          "Warning: ${dir.absolutePath} contains only ${candidates.first().name} and no " +
            "`blaze.yaml`; running it regardless of the requested device classifiers. $hint",
        )
      }
      return candidates.first()
    }

    /**
     * Pure-parse `--device` → platform-only classifier list. Used by tests that exercise
     * [expandTrailFiles] directly without spinning up an actual device. Production code
     * uses [DeviceClassifierResolver.resolveFromSpec] instead, which probes the OS
     * (`xcrun simctl` / `adb`) to enrich the result with a phone-vs-tablet category
     * classifier so [findBestTrailResourcePath] can pick a `<platform>-<category>.trail.yaml`
     * recording — matching what the runtime save path writes.
     */
    internal fun parseDeviceClassifiersFromSpec(
      deviceSpec: String?,
    ): List<TrailblazeDeviceClassifier> {
      val platform = deviceSpec?.let { TrailblazeDevicePlatform.fromString(it) } ?: return emptyList()
      return listOf(platform.asTrailblazeDeviceClassifier())
    }

    /**
     * Builds the per-run [TrailExecutionPlan] from raw CLI arguments. Each input path is expanded
     * (directories → recursive trail-file walk), then parsed once to extract `tags:` and `skip:`.
     * `--tags` (OR include across the supplied names) is applied first, then `skip:` markers are
     * classified as [TrailExecutionItem.Skip]. Skip is intentionally not overridable from the
     * CLI — to run a skipped trail, remove its `skip:` field. This matches the JUnit / pytest /
     * JS convention where re-enabling a disabled test is a source edit.
     *
     * Parse failures are surfaced to the runner downstream, not here. A trail whose config can't
     * be decoded is treated as having no tags and no skip marker, so it flows into the `Run`
     * bucket; the actual decode error then surfaces with full context when the runner attempts
     * to execute it. This keeps the planner from masking the runner's clearer error message.
     */
    internal fun planTrailExecution(
      files: List<File>,
      includeTags: List<String>,
      deviceClassifiers: List<TrailblazeDeviceClassifier> = emptyList(),
      configClassifiers: List<TrailblazeDeviceClassifier> = emptyList(),
      deviceConfiguration: String? = null,
      bindsCompanionDevices: Boolean = false,
      boundDeviceNames: Set<String> = emptySet(),
    ): TrailExecutionPlan {
      val expanded = expandTrailFiles(files, deviceClassifiers)
      // [configClassifiers] resolves per-classifier `skip:`/`tags:`; it's the device classifiers,
      // or — for a `--driver`-only run with no `--device` — the driver's platform classifier
      // (see [DeviceClassifierResolver.fromDriver]). Without it, `resolveSkip` would take the
      // device-agnostic any-skip fallback and an `android`-only `skip:` would wrongly halt a run
      // forced to `--driver=IOS_HOST`. It's a SEPARATE param from [deviceClassifiers] (which feeds
      // [expandTrailFiles] recording-file selection) on purpose: skip/tags gain the driver
      // fallback while recording selection stays device-only. Empty [configClassifiers] falls back
      // to [deviceClassifiers] so direct callers (e.g. tests) that pass only the device list are
      // unchanged.
      val skipTagClassifiers = configClassifiers.ifEmpty { deviceClassifiers }
      val items = mutableListOf<TrailExecutionItem>()
      var filteredOutByTag = 0
      for (file in expanded) {
        // Resolve templates before reading metadata so a `{{var}}` in the `config:` block
        // doesn't trip up the planner while the runtime would have substituted it cleanly.
        // See [readResolvedTrailConfig] for the consistency rationale.
        val config = readResolvedTrailConfig(
          file,
          skipTagClassifiers,
          deviceConfiguration = deviceConfiguration,
          bindsCompanionDevices = bindsCompanionDevices,
          boundDeviceNames = boundDeviceNames,
        )
        val tags = config?.tags.orEmpty()

        if (includeTags.isNotEmpty() && tags.none { it in includeTags }) {
          filteredOutByTag++
          continue
        }

        val skipReason = config?.skip?.trim()?.takeIf { it.isNotEmpty() }
        items += if (skipReason != null) {
          val shortName = TrailRecordings.shortTrailName(file.absolutePath)
          TrailExecutionItem.Skip(
            file = file,
            reason = skipReason,
            title = config.displayTitle() ?: shortName,
            testKey = config.id?.takeIf { it.isNotBlank() } ?: shortName,
            trailId = config.id?.takeIf { it.isNotBlank() },
            target = config.target?.takeIf { it.isNotBlank() },
            trailSource = config.source?.type?.name ?: SOURCE_TYPE_GENERATED,
            metadata = config.metadata,
            context = config.context?.takeIf { it.isNotBlank() },
          )
        } else {
          TrailExecutionItem.Run(file)
        }
      }
      return TrailExecutionPlan(items = items, filteredOutByTag = filteredOutByTag)
    }

    /**
     * Writes [item] into the logs directory so the report can show it.
     *
     * Honoring a skip means no session is opened, which is correct but leaves the report - built
     * entirely from session logs - unable to tell a deliberately held-back trail from one that was
     * never configured. This is the runner saying what it chose not to run, on the one channel the
     * report already reads.
     *
     * Both run loops call this so a `--daemon`-delegated run and an in-process one produce the
     * same report. Best-effort by way of [SkippedTrails.record]: a bookkeeping failure never fails
     * the run.
     */
    internal fun recordSkip(
      logsDir: File,
      item: TrailExecutionItem.Skip,
      classifiers: List<TrailblazeDeviceClassifier>,
      noLogging: Boolean,
    ): SkippedTrail? {
      // `--no-logging` promises no files under logs/. A skip record is a file under logs/, so the
      // flag governs it too - checked here rather than at each call site so neither run loop can
      // honor it and the other forget.
      if (noLogging) return null
      val skip = buildSkipRecord(item, classifiers)
      SkippedTrails.record(logsDir, skip)
      // Returned so the run loop can hand THIS run's skips to its report, the same way it collects
      // this run's session ids. The logs dir outlives a run and accumulates skips from earlier
      // ones, so a report that re-read the directory would list trails today's run never touched.
      return skip
    }

    private fun buildSkipRecord(
      item: TrailExecutionItem.Skip,
      classifiers: List<TrailblazeDeviceClassifier>,
    ): SkippedTrail = SkippedTrail(
      trail_path = item.file.absolutePath,
      title = item.title,
      test_key = item.testKey,
      trail_id = item.trailId,
      target = item.target,
      reason = item.reason,
      // The platform classifier, when one of the resolved classifiers names a known platform.
      // A `--driver`-only or fan-out run may have none, which is why this stays nullable rather
      // than defaulting to a guess.
      platform = classifiers.firstOrNull { classifier ->
        TrailblazeDevicePlatform.entries.any { it.name.equals(classifier.classifier, ignoreCase = true) }
      }?.classifier?.lowercase(),
      // Same `-` join the report uses for a session's device_classifier, so a skip and a run of
      // the same trail land in the same matrix column. On a fan-out run (`--device a,b`,
      // `--all-devices`) the plan has no single device and these are the driver's platform
      // classifier, or none - which is what the skip decision itself was made against, so the
      // row says "skipped for this run" rather than naming a device it was never resolved for.
      device_classifier = classifiers.joinToString("-") { it.classifier }.takeIf { it.isNotEmpty() },
      trail_source = item.trailSource,
      metadata = item.metadata,
      context = item.context,
      recorded_at_epoch_ms = System.currentTimeMillis(),
    )
  }
}

/**
 * One entry in a planned trail run — either an executable trail or a deferred-skipped one with
 * the reason ready to print. Built up front by [TrailCommand.planTrailExecution] so the per-file
 * loop is a single iteration with no further parsing or filter checks.
 */
internal sealed class TrailExecutionItem {
  abstract val file: File
  data class Run(override val file: File) : TrailExecutionItem()

  /**
   * [title], [testKey] and [trailSource] are the report identity this trail WOULD have carried had
   * it run, captured here because the planner already parsed the config and nothing downstream
   * will: a skipped trail opens no session, so [TrailCommand.recordSkip] is the only chance to
   * write them down. They follow the same resolution rules as `SessionInfo.displayName` /
   * `SessionInfo.stableTestKey`, so a skipped device's row lines up with the devices that ran.
   */
  data class Skip(
    override val file: File,
    val reason: String,
    val title: String,
    val testKey: String,
    val trailId: String?,
    val target: String?,
    val trailSource: String,
    /** `config.metadata`, carried so the skip row keeps the trail's durable TestRail case id. */
    val metadata: Map<String, TrailMetadataValue>? = null,
    /** `config.context`, carried so a skipped row stays searchable by it. */
    val context: String? = null,
  ) : TrailExecutionItem()
}

/**
 * Result of [TrailCommand.planTrailExecution]. [items] is the in-order run plan (both runnables
 * and skipped, since skipped trails still produce a per-line console entry). [filteredOutByTag]
 * is the count of trails removed by `--tags` — surfaced as a one-line CI note
 * so a missing trail in the summary is explained rather than mysterious.
 */
internal data class TrailExecutionPlan(
  val items: List<TrailExecutionItem>,
  val filteredOutByTag: Int,
)
