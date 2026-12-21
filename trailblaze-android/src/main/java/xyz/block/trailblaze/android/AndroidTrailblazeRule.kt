package xyz.block.trailblaze.android

import ai.koog.prompt.executor.clients.LLMClient
import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.datetime.Clock
import maestro.orchestra.Command
import org.junit.runner.Description
import xyz.block.trailblaze.AdbCommandUtil
import xyz.block.trailblaze.AgentMemory
import xyz.block.trailblaze.AndroidDeviceLocale
import xyz.block.trailblaze.AndroidAssetsUtil
import xyz.block.trailblaze.MaestroTrailblazeAgent
import xyz.block.trailblaze.android.accessibility.AccessibilityServiceScreenState
import xyz.block.trailblaze.android.accessibility.AccessibilityTrailRunner
import xyz.block.trailblaze.android.accessibility.ReplayCaptureOptions
import xyz.block.trailblaze.android.ScriptedToolBundleReuse
import xyz.block.trailblaze.android.accessibility.InProcessIdleForegroundGate
import xyz.block.trailblaze.android.accessibility.InProcessIdleAttacher
import xyz.block.trailblaze.android.accessibility.OnDeviceTurbo
import xyz.block.trailblaze.replay.ActionTrace
import xyz.block.trailblaze.android.accessibility.AccessibilityTrailblazeAgent
import xyz.block.trailblaze.android.accessibility.OnDeviceAccessibilityServiceSetup
import xyz.block.trailblaze.android.accessibility.TrailblazeAccessibilityService
import xyz.block.trailblaze.TrailblazeAndroidLoggingRule
import xyz.block.trailblaze.DeviceSetupToolsMemory
import xyz.block.trailblaze.TrailblazeYamlUtil
import xyz.block.trailblaze.agent.TrailblazeElementComparator
import xyz.block.trailblaze.agent.TrailblazeSystemPrompt
import xyz.block.trailblaze.agent.model.AgentTaskStatus
import xyz.block.trailblaze.mcp.agent.KoogTestAgentRunner
import xyz.block.trailblaze.android.devices.TrailblazeAndroidOnDeviceClassifier
import xyz.block.trailblaze.android.uiautomator.AndroidOnDeviceUiAutomatorScreenState
import xyz.block.trailblaze.api.ScreenState
import xyz.block.trailblaze.api.TestAgentRunner
import xyz.block.trailblaze.config.McpServerConfig
import xyz.block.trailblaze.devices.DeviceClassifierKey
import xyz.block.trailblaze.devices.TrailblazeDeviceId
import xyz.block.trailblaze.devices.TrailblazeDevicePlatform
import xyz.block.trailblaze.devices.TrailblazeDriverType
import xyz.block.trailblaze.exception.TrailblazeException
import xyz.block.trailblaze.llm.TrailblazeLlmModel
import xyz.block.trailblaze.logs.client.SessionMetadata
import xyz.block.trailblaze.logs.client.TrailblazeLog
import xyz.block.trailblaze.logs.client.TrailblazeSession
import xyz.block.trailblaze.logs.model.SessionStatus
import xyz.block.trailblaze.logs.model.TraceId
import xyz.block.trailblaze.model.CustomTrailblazeTools
import xyz.block.trailblaze.model.ResolvedTarget
import xyz.block.trailblaze.model.TrailblazeConfig
import xyz.block.trailblaze.model.TrailblazeHostAppTarget
import xyz.block.trailblaze.model.TrailblazeTargetAppInfo
import xyz.block.trailblaze.model.toSessionToolRepo
import xyz.block.trailblaze.model.toTrailblazeToolRepo
import xyz.block.trailblaze.recordings.TrailRecordings
import xyz.block.trailblaze.rules.SimpleTestRuleChain
import xyz.block.trailblaze.rules.TrailblazeRule
import xyz.block.trailblaze.rules.TrailblazeRunnerUtil
import xyz.block.trailblaze.quickjs.tools.AndroidAssetBundleSource
import xyz.block.trailblaze.quickjs.tools.BundleSource
import xyz.block.trailblaze.quickjs.tools.LaunchedQuickJsToolRuntime
import xyz.block.trailblaze.quickjs.tools.QuickJsToolBundleLauncher
import xyz.block.trailblaze.scripting.fetch.OkHttpFetchExtension
import xyz.block.trailblaze.toolcalls.TrailExecution
import xyz.block.trailblaze.toolcalls.TrailblazeTool
import xyz.block.trailblaze.toolcalls.TrailblazeToolRepo
import xyz.block.trailblaze.toolcalls.TrailblazeToolResult
import xyz.block.trailblaze.toolcalls.failureMessage
import xyz.block.trailblaze.toolcalls.carriesPayload
import xyz.block.trailblaze.trailhead.DeviceSetupToolsInstrumentationArg
import xyz.block.trailblaze.trailhead.TrailheadHandoffStore
import xyz.block.trailblaze.trailhead.TrailheadRuns
import xyz.block.trailblaze.yaml.DirectionStep
import xyz.block.trailblaze.devices.TrailDeviceLocale
import xyz.block.trailblaze.yaml.TrailConfig
import xyz.block.trailblaze.yaml.TrailYamlItem
import xyz.block.trailblaze.yaml.createTrailblazeYaml
import xyz.block.trailblaze.util.Console
import xyz.block.trailblaze.yaml.internal.recordingClassifiersFor

/** Which screen-state implementation [AndroidTrailblazeRule] should build for a given run. */
internal enum class ScreenStateKind { UIAUTOMATOR, ACCESSIBILITY }

/**
 * Picks the screen-state implementation whose tree shape matches the runtime agent.
 *
 * The accessibility runtime resolves [TrailblazeNodeSelector]s against the live accessibility
 * tree, and [TrailblazeNodeSelectorResolver] is strictly typed-pair: an `AndroidMaestro` selector
 * cannot match an `AndroidAccessibility` node. If the rule built a UiAutomator screen state under
 * the accessibility driver, every selector generated from it would `NoMatch` at dispatch time —
 * the failure mode reported in the OSS bug.
 *
 * Outside migration mode there is no UiAutomator fallback: a run whose agent is not the
 * accessibility agent, or whose accessibility service is not running, fails here by name instead
 * of quietly capturing a tree the agent cannot resolve against.
 *
 * Migration mode is the exception: when `trailblaze.captureSecondaryTree=true` we're replaying
 * pre-migration Maestro selectors and need them to resolve against the UiAutomator shape, so the
 * primary stays UiAutomator regardless of driver. The accessibility tree rides on the
 * [MigrationScreenState] side channel instead.
 *
 * That UiAutomator demotion is specific to the Android Maestro→accessibility migration, which is
 * COMPLETE — no `androidMaestro:` selectors remain. It is retained rather than deleted because it
 * is inert outside migration mode: `isMigrationMode` is only true when the capture argument is
 * explicitly set, so a default accessibility run is unaffected. A future Android migration is what
 * would reuse this, and it must choose its OWN primary/secondary shapes here — "primary =
 * UiAutomator, secondary = accessibility" is this pair's answer, not a general rule. Every
 * migration capture is dual-tree and runs on the SOURCE driver, so every future pair passes
 * through here: the recorded selectors have to resolve against the tree shape they were authored
 * on, and the target shape is captured alongside it. A cross-dialect resolver bridge is a runtime
 * compatibility fallback that keeps legacy selectors executing on the new driver; it is not a
 * capture shortcut, and it does not remove the need for the second tree.
 */
internal fun chooseScreenStateKind(
  isAccessibilityDriver: Boolean,
  isMigrationMode: Boolean,
  isAccessibilityServiceRunning: Boolean,
): ScreenStateKind = when {
  isMigrationMode -> ScreenStateKind.UIAUTOMATOR
  !isAccessibilityDriver -> throw TrailblazeException(
    "AndroidTrailblazeRule has no screen state for a non-accessibility agent outside migration " +
      "mode: the on-device Maestro runtime is retired. Use the " +
      "${TrailblazeDriverType.ANDROID_ONDEVICE_ACCESSIBILITY.name} agent.",
  )
  !isAccessibilityServiceRunning -> throw TrailblazeException(ACCESSIBILITY_SERVICE_NOT_RUNNING)
  else -> ScreenStateKind.ACCESSIBILITY
}

/**
 * Why a capture with the accessibility service down fails, and how to recover. Shared by the rule
 * and the RPC captor so both paths name the same cause and fix. Distinct from the RPC readiness
 * poll's "not yet bound": this is a service that should be running and isn't, usually because
 * UiDevice or shell work tore it down mid-run.
 */
internal const val ACCESSIBILITY_SERVICE_NOT_RUNNING: String =
  "TrailblazeAccessibilityService is not running, so the screen cannot be captured. UiDevice or " +
    "shell work reconnects UiAutomation and tears the service down; re-bind it with " +
    "OnDeviceAccessibilityServiceSetup.ensureAccessibilityServiceReady() after that work."

/**
 * On-Device Android Trailblaze Rule Implementation.
 *
 * Provides stateless logger with explicit session management:
 * - Access logger via `logger` property
 * - Access current session via `session` property
 * - Use `logger.log(session, log)` for all logging operations
 *
 * Supports multiple driver types via optional [agentOverride] and [screenStateProviderOverride]:
 * - When not provided, uses the default UiAutomator-based agent and screen state
 * - For accessibility mode, callers inject accessibility-specific implementations
 */
open class AndroidTrailblazeRule(
  val trailblazeLlmModel: TrailblazeLlmModel = AndroidLlmClientResolver.resolveModel(),
  val llmClient: LLMClient = AndroidLlmClientResolver.createClient(trailblazeLlmModel),
  val config: TrailblazeConfig = TrailblazeConfig.DEFAULT,
  private val trailblazeDeviceId: TrailblazeDeviceId = DEFAULT_JUNIT_TEST_ANDROID_ON_DEVICE_TRAILBLAZE_DEVICE_ID,
  val trailblazeLoggingRule: TrailblazeAndroidLoggingRule = TrailblazeAndroidLoggingRule(
    trailblazeDeviceIdProvider = { trailblazeDeviceId },
    trailblazeDeviceClassifiersProvider = { TrailblazeAndroidOnDeviceClassifier.getDeviceClassifiers() },
  ),
  customToolClasses: CustomTrailblazeTools? = null,
  agentOverride: MaestroTrailblazeAgent? = null,
  screenStateProviderOverride: (() -> ScreenState)? = null,
  /**
   * QuickJS tool bundle declarations for tools authored against `@trailblaze/scripting` and
   * compiled to a JS bundle. Each entry should have `script:` set to a relative path that
   * resolves to a `.js` asset shipped in the APK — the launcher reads each via
   * [quickjsBundleSourceResolver] and registers advertised tools into the session's tool
   * repo through the [QuickJsToolBundleLauncher]. Host-only tools
   * (`_meta["trailblaze/requiresHost"]: true`) drop at registration so on-device sessions
   * never see them.
   *
   * Default empty so callers that don't exercise QuickJS-runtime tools don't have to pass
   * a list.
   */
  private val quickjsToolBundles: List<McpServerConfig> = emptyList(),
  /**
   * Resolver that maps each [quickjsToolBundles] entry to a [BundleSource] the QuickJS
   * launcher can read. Default treats the `script:` path as an Android asset. Override for
   * tests that want to hand in an inline JS fixture.
   */
  private val quickjsBundleSourceResolver: (McpServerConfig) -> BundleSource = { entry ->
    AndroidAssetBundleSource(
      assetPath = requireNotNull(entry.script) {
        "quickjsToolBundles entry is missing `script:` — `command:` entries can't bundle " +
          "into the on-device QuickJS runtime."
      },
    )
  },
  /**
   * Optional shared [AgentMemory] threaded into the constructed agent.
   * The on-device `RunYamlRequestHandler` uses this seam to populate the agent's memory from
   * the host's snapshot at request entry, and to read the post-execution state into the
   * response. Defaults to a fresh instance for the in-process / unit-test case.
   */
  agentMemoryOverride: AgentMemory? = null,
  /**
   * Per-objective cap on LLM calls forwarded into [KoogTestAgentRunner]. Surfaced as
   * the CLI's `--max-llm-calls` flag and threaded through
   * [xyz.block.trailblaze.llm.RunYamlRequest.maxLlmCalls] into this rule's constructor.
   * Null = use the runner's built-in default.
   */
  private val maxLlmCalls: Int? = null,
  /**
   * Optional trailmap-manifest target this rule is running against. Captured so the scripted-tool
   * runtime (`_meta.trailblaze.target` → `ctx.target`) surfaces `ctx.target?.resolveAppId()` to
   * bundled tools dispatching in-process through this rule's QuickJS / MCP-bundle launchers.
   *
   * Null by default — the rule is target-agnostic out of the box, and authors writing
   * target-aware scripted tools should optional-chain (`ctx.target?.resolveAppId(...)`) so the
   * same source works either way. Callers that want `ctx.target` populated pass a target; the
   * agent then carries it and its device-resolved app id through to every execution context.
   */
  private val target: TrailblazeHostAppTarget? = null,
  /**
   * The session tool repo to register scripted-tool bundles into AND dispatch against. When a
   * caller supplies an [agentOverride] it MUST pass the same repo it constructed that agent with
   * here, so the bundle launcher registers `openUrl` & friends into the very repo the override
   * agent resolves against. Without this the override agent carries a null/foreign repo and every
   * toolset-delivered scripted tool fails "Unknown tool" at dispatch even though it was registered.
   * Null (the no-override path) → the rule builds one from [customToolClasses] and threads it into
   * the agent it constructs itself.
   */
  trailblazeToolRepoOverride: TrailblazeToolRepo? = null,
  /**
   * Optional platform/system prompt template threaded into the Koog runner (null = the built-in
   * default platform prompt).
   */
  private val systemPromptTemplate: String? = null,
) : SimpleTestRuleChain(trailblazeLoggingRule),
  TrailblazeRule {

  private val agentMemory: AgentMemory = agentMemoryOverride ?: AgentMemory()

  // True when the caller supplied the memory (the on-device `RunYamlRequestHandler` seeds a fresh
  // instance from the host's per-RPC memory snapshot). On the host-orchestrated per-tool RPC path
  // each tool is its own `runSuspend`, so the per-run `clearMemory()` below would wipe the
  // just-seeded snapshot — losing a value an earlier step remembered and a later `{{var}}` step
  // needs (a deterministic "typed the literal token" failure only on that RPC path; single-session
  // runs are unaffected). The caller owns this instance's lifecycle (fresh per request, read back
  // into the response), so the rule must not reset it. When the rule owns its memory (no override),
  // clearing between runs stays correct.
  private val memoryExternallyManaged: Boolean = agentMemoryOverride != null

  /**
   * Pre-built `ResolvedTarget` pairing [target] with [trailblazeDeviceId]. Threaded into the
   * lazy agents below so [MaestroTrailblazeAgent.buildExecutionContext] populates the
   * scripted-tool envelope with the data fields `ctx.target` exposes. Null when no target
   * was supplied — matches the documented "no target → ctx.target undefined" contract.
   */
  private val resolvedTargetForSession: ResolvedTarget? =
    target?.let { ResolvedTarget(target = it, deviceId = trailblazeDeviceId) }

  /**
   * Resolved Android app id for the supplied target — picked at session start by intersecting
   * the target's declared `app_ids:` list against the device's installed packages via
   * `AdbCommandUtil.listInstalledApps()` (which on-device shells out to `pm list packages`).
   * Lazy so callers that never read it don't pay the shell-out, and so the value is fixed
   * for the rule's lifetime (Android instrumentation processes don't get apps installed mid-
   * test). Null when no target was supplied, or when none of the target's declared candidates
   * is installed.
   */
  private val appIdForSession: String? by lazy {
    val resolved = resolvedTargetForSession ?: return@lazy null
    runCatching {
      val installed = AdbCommandUtil.listInstalledApps().toSet()
      resolved.target.getAppIdIfInstalled(
        platform = TrailblazeDevicePlatform.ANDROID,
        installedAppIds = installed,
      )
    }
      .onFailure { e ->
        // Log-and-soft-fall-through: a probe failure (`pm list packages` shell error, weird
        // device permissions, transient ADB hiccup) still falls back to `null` so the trail can
        // attempt to launch via `ctx.target.appIds[0]`, but the failure shouldn't be invisible
        // in trail logs. Without this, a scripted tool that silently launches the wrong
        // candidate is indistinguishable from one that ran correctly — a known on-device
        // debugging dead end. The wrapping `.getOrNull()` below still returns null on failure;
        // this only adds the diagnostic signal.
        Console.log(
          "[AndroidTrailblazeRule] failed to resolve installed app id for target " +
            "'${resolved.id}' on device ${trailblazeDeviceId.instanceId}: " +
            // Null-coalesce: a bare `RuntimeException()` or an anonymous-object exception
            // can have a null message, in which case `${e.message}` interpolates the literal
            // string "null" and the log line buries the useful signal (the exception class).
            "${e::class.simpleName}: ${e.message ?: "<no message>"}"
        )
      }
      .getOrNull()
  }

  /**
   * App id threaded into the constructed agents (and into the [targetAppInfoForSession]
   * version probe). Defaults to the device-resolved [appIdForSession]; a subclass that
   * resolves its app id eagerly at construction overrides this so the agents carry the
   * same id the rest of the rule uses.
   */
  protected open val agentAppId: String? get() = appIdForSession

  /**
   * Which app turbo attaches the in-process idle detector to, when a run opts in with
   * `trailblaze.turbo=true` (see [OnDeviceTurbo]).
   *
   * Defaults to the app this run already resolved for itself, so a lane that names a target gets
   * turbo with no extra configuration. A bundle that knows its app without a target — the
   * single-app farm bundles do — overrides this rather than declaring a target it has no other use
   * for. Null means "this run could not say", and turbo then reports itself off instead of guessing.
   *
   * `trailblaze.inProcessIdle.targetApp` still overrides whatever this resolves to; that arg is how
   * one bundle covers several applicationIds of the same app.
   */
  protected open val turboTargetAppId: String?
    get() = InProcessIdleAttacher.resolveTargetAppId(defaultAppId = agentAppId ?: "").takeIf { it.isNotBlank() }

  /**
   * Identity + version of the app under test for the session-start log — [agentAppId]
   * paired with the versions PackageManager reports for that package (the instrumentation APK
   * holds `QUERY_ALL_PACKAGES`, so any installed target is visible). Lazy for the same reason
   * as [appIdForSession]; soft-fails to null so a probe failure never blocks the session.
   */
  private val targetAppInfoForSession: TrailblazeTargetAppInfo? by lazy {
    val appId = agentAppId ?: return@lazy null
    runCatching {
      val packageInfo = InstrumentationRegistry.getInstrumentation().context.packageManager
        .getPackageInfo(appId, 0)
      val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        packageInfo.longVersionCode
      } else {
        @Suppress("DEPRECATION")
        packageInfo.versionCode.toLong()
      }
      TrailblazeTargetAppInfo(
        appId = appId,
        versionName = packageInfo.versionName,
        versionCode = versionCode.toString(),
      )
    }.getOrNull()
  }

  /**
   * Selects the runtime agent based on
   * [TrailblazeAndroidLoggingRule.driverTypeOverride] (resolved from the
   * `trailblaze.driverType` instrumentation arg or trail config):
   *
   *  - [TrailblazeDriverType.ANDROID_ONDEVICE_ACCESSIBILITY] →
   *    [AccessibilityTrailblazeAgent] (live accessibility-tree resolution + coordinate
   *    gestures via [TrailblazeAccessibilityService]).
   *  - any other driver → refused by name. This rule builds exactly one agent now; the
   *    UiAutomator-backed Maestro agent the other branches used to share is deleted.
   *
   * A retired driver is refused BEFORE [agentOverride] is honoured: the override is a public
   * constructor seam, and letting it stand in for a deleted runtime would let a stale
   * `trailblaze.driverType` arg run a trail on an agent nobody selected.
   *
   * Resolved lazily so [trailblazeLoggingRule] is fully initialized before we read
   * [TrailblazeAndroidLoggingRule.driverTypeOverride].
   */
  // Declared BEFORE [trailblazeAgent] so the lazy agent initializer reads a fully-assigned repo.
  // Prefer the caller-supplied [trailblazeToolRepoOverride] — when an [agentOverride] is present,
  // that's the repo the override agent was built with, so the launcher must register into it.
  //
  // `by lazy` is load-bearing, not style: `driverTypeOverride` is a `var` that callers assign AFTER
  // constructing this rule (a `-e trailblaze.driverType` arg, or a per-request driver on the
  // on-device server). Reading it eagerly here would scope the repo to the DEFAULT driver and
  // silently ignore the requested one — resolving the right tools for the wrong driver.
  private val trailblazeToolRepo by lazy {
    trailblazeToolRepoOverride
      ?: customToolClasses?.toTrailblazeToolRepo()
      // Last-resort fallback: no caller-supplied surface. Thread the driver so this at least gets
      // the driver-compatible catalog rather than every driver's tools. `target` may be null, which
      // `toSessionToolRepo` handles as "nothing to scope to — keep the whole catalog".
      ?: target.toSessionToolRepo(driverType = trailblazeLoggingRule.driverTypeOverride)
  }

  val trailblazeAgent: MaestroTrailblazeAgent by lazy {
    val driverType = trailblazeLoggingRule.driverTypeOverride
    // Retired, not fallen through. The on-device runtime these drivers named is deleted; their
    // enum values survive only so old recordings and pins deserialize. Matched against the set
    // rather than a literal, so retiring the next driver stays the one-line diff that
    // TrailblazeDriverType.RETIRED_DRIVERS claims it is.
    if (driverType in TrailblazeDriverType.RETIRED_DRIVERS) {
      throw TrailblazeException(TrailblazeDriverType.retiredDriverMessage(driverType))
    }
    agentOverride ?: when (driverType) {
      // Refused, not fallen through. ANDROID_TEST drives the app in-process through Espresso and
      // the app's own Compose rule, which this rule has neither of, so the `else` branch below
      // would silently replay the trail on Maestro instead — a green run on a driver nobody asked
      // for. A trail pinned to ANDROID_TEST belongs in an instrumentation test built on
      // `AndroidTestTrailblazeTest` (module `:trailblaze-android-test`).
      TrailblazeDriverType.ANDROID_TEST -> throw TrailblazeException(
        "AndroidTrailblazeRule cannot run the ANDROID_TEST driver: it drives the app in-process " +
          "through Espresso and the app's own AndroidComposeTestRule, and this rule owns neither. " +
          "Run this trail from an AndroidTestTrailblazeTest subclass (:trailblaze-android-test), " +
          "or pick a driver this rule supports " +
          "(${TrailblazeDriverType.DEFAULT_ANDROID.name}).",
      )
      TrailblazeDriverType.ANDROID_ONDEVICE_ACCESSIBILITY -> AccessibilityTrailblazeAgent(
        trailblazeLogger = trailblazeLoggingRule.logger,
        trailblazeDeviceInfoProvider = trailblazeLoggingRule.trailblazeDeviceInfoProvider,
        sessionProvider = {
          trailblazeLoggingRule.session ?: error("Session not available - ensure test is running")
        },
        // Match what the pre-merge AccessibilityAwareAndroidTrailblazeRule passed —
        // without these the on-device classifier signal flows in as `emptyList()` and
        // device-shaped element matching/filtering loses the dimension. Read from the
        // logging rule's provider so a subclass-supplied classifier source flows through.
        deviceClassifiers = trailblazeLoggingRule.trailblazeDeviceInfoProvider().classifiers,
        memory = agentMemory,
        // Surfaces `ctx.target.{id, appIds, appId}` to scripted tools dispatching
        // through `MaestroTrailblazeAgent.buildExecutionContext`. Both fields are null when
        // no [target] was supplied — the documented `ctx.target === undefined` shape.
        resolvedTarget = resolvedTargetForSession,
        appId = agentAppId,
        // Same repo the launcher registers scripted tools into (see launchToolsetScriptedToolBundles)
        // so the agent resolves `openUrl` & friends at dispatch instead of failing "Unknown tool".
        trailblazeToolRepo = trailblazeToolRepo,
      )
      // Every remaining driver is host-resident, a cloud service, or another platform entirely.
      // This branch used to run them all on the UiAutomator agent, so an iOS / Playwright /
      // Compose / Revyl pin arriving here replayed on Android and reported green on a driver
      // nobody asked for. Refusing is the whole point of the branch now.
      else -> throw TrailblazeException(
        "AndroidTrailblazeRule cannot run the ${driverType.name} " +
          "driver: this rule only drives an Android device from on-device instrumentation. " +
          "Pick a driver this rule supports (${TrailblazeDriverType.DEFAULT_ANDROID.name}), or " +
          "run this trail from the host, which owns that driver's runtime.",
      )
    }
  }

  /**
   * Stabilization attempts for the UiAutomator screen-state capture (two consecutive identical
   * hierarchy dumps = stable). Default 1 = capture immediately; subclasses running on slower
   * or busier devices may raise it.
   */
  protected open val uiAutomatorScreenStateMaxAttempts: Int = 1

  protected val screenStateProvider: () -> ScreenState = screenStateProviderOverride?.let { override ->
    {
      // An override does its own capture, but the default provider's refusals still apply: a
      // non-accessibility agent outside migration mode (the on-device Maestro runtime is retired),
      // and a lost service. The on-device runner passes the accessibility agent's own capture here,
      // and without the check a lost service fails with the service's generic "enable it in
      // Settings" error, which names neither the cause nor the re-bind fix, and is not the
      // [TrailblazeException] the failure screenshot falls back on. The kind is unused: the
      // override decides the shape.
      chooseScreenStateKind(
        isAccessibilityDriver = trailblazeAgent.usesAccessibilityDriver,
        isMigrationMode = InstrumentationArgUtil.shouldCaptureSecondaryTree(),
        isAccessibilityServiceRunning = TrailblazeAccessibilityService.isServiceRunning(),
      )
      override()
    }
  } ?: {
    // Source of truth is the *agent* the rule will dispatch through, not the driver type
    // label. A caller can pass [agentOverride] with a non-accessibility agent while
    // [driverTypeOverride] stays at the now-default ANDROID_ONDEVICE_ACCESSIBILITY; reading the
    // label there would build an accessibility-shaped tree that doesn't match the agent's
    // resolver. Reading the agent's [usesAccessibilityDriver] keeps screen-state and dispatch
    // aligned in both the default-construction and the agentOverride path.
    val isAccessibilityDriver = trailblazeAgent.usesAccessibilityDriver
    val migrationMode = InstrumentationArgUtil.shouldCaptureSecondaryTree()
    val deviceClassifiers = trailblazeLoggingRule.trailblazeDeviceInfoProvider().classifiers
    val base: ScreenState = when (
      chooseScreenStateKind(
        isAccessibilityDriver = isAccessibilityDriver,
        isMigrationMode = migrationMode,
        isAccessibilityServiceRunning = TrailblazeAccessibilityService.isServiceRunning(),
      )
    ) {
      ScreenStateKind.ACCESSIBILITY -> {
        // EXPERIMENTAL inprocess-idle race (see [InProcessIdleForegroundGate]) — same routing as
        // [AccessibilityDeviceManager.waitForReady]; only ever faster than the standard wait.
        val handled = InProcessIdleForegroundGate.settleUnderTurbo("screen-state provider", 5_000L) { earlyExit ->
          TrailblazeAccessibilityService.waitForSettled(earlyExit = earlyExit)
        }
        if (!handled) {
          TrailblazeAccessibilityService.waitForSettled()
        }
        AccessibilityServiceScreenState(
          includeScreenshot = true,
          deviceClassifiers = deviceClassifiers,
        )
      }
      ScreenStateKind.UIAUTOMATOR -> AndroidOnDeviceUiAutomatorScreenState(
        includeScreenshot = true,
        // Clamped: 0 would skip the stabilization loop entirely and fail later with a null tree.
        maxAttempts = uiAutomatorScreenStateMaxAttempts.coerceAtLeast(1),
        deviceClassifiers = deviceClassifiers,
      )
    }
    // Migration-mode side-channel. When `trailblaze.captureSecondaryTree=true`, capture an
    // accessibility-shape tree alongside the (UiAutomator) primary state and ride it on
    // the [MigrationScreenState] decorator so the snapshot logger can persist it without
    // any change to ScreenState consumers. Off-mode returns the plain primary state.
    if (migrationMode) {
      xyz.block.trailblaze.api.MigrationScreenState.wrap(
        primary = base,
        driverMigrationTreeNode =
          xyz.block.trailblaze.android.accessibility.MigrationTreeCapture.captureOrNull(),
      )
    } else {
      base
    }
  }

  init {
    // Failure and final screenshots are read for their pixels, never resolved against. So when the
    // accessibility service is down — the case [screenStateProvider] now refuses to paper over —
    // they fall back to a UiAutomator capture, and a run that failed because the service died
    // still records what the screen showed.
    trailblazeLoggingRule.failureScreenStateProvider = {
      try {
        screenStateProvider()
      } catch (e: TrailblazeException) {
        if (TrailblazeAccessibilityService.isServiceRunning()) throw e
        AndroidOnDeviceUiAutomatorScreenState(
          includeScreenshot = true,
          maxAttempts = uiAutomatorScreenStateMaxAttempts.coerceAtLeast(1),
          deviceClassifiers = trailblazeLoggingRule.trailblazeDeviceInfoProvider().classifiers,
        )
      }
    }
  }

  // Lazy so rule instances (one per test method) that never compare an element skip the
  // construction cost, including the comparator's prompt-resource load.
  protected open val elementComparator: TrailblazeElementComparator by lazy {
    TrailblazeElementComparator(
      screenStateProvider = screenStateProvider,
      llmClient = llmClient,
      trailblazeLlmModel = trailblazeLlmModel,
      toolRepo = trailblazeToolRepo,
    )
  }

  override fun ruleCreation(description: Description) {
    super.ruleCreation(description)
  }

  /**
   * After the parent rule chain completes its setup (UiDevice, status-bar hiding, etc.),
   * enable the on-device [TrailblazeAccessibilityService]. Called unconditionally — not only
   * when the resolved driver is [TrailblazeDriverType.ANDROID_ONDEVICE_ACCESSIBILITY] — because
   * UiAutomator2 (migration mode's view-hierarchy source) reads the same OS
   * accessibility node tree that Jetpack Compose only populates when
   * `AccessibilityManager.isEnabled()` returns true in the app process. UiAutomation defaults
   * to `flags = 0` (suppresses all accessibility services), which forces `isEnabled()` to false
   * and collapses every Compose-rendered screen to a single bare `ComposeView` node with no
   * children. Calling [OnDeviceAccessibilityServiceSetup.ensureAccessibilityServiceReady]
   * reconnects UiAutomation with `FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES`, binds the
   * service, and flips `isEnabled()` so Compose builds its semantic tree — required for the
   * migration-mode capture on any Compose-heavy app, not only for the accessibility driver.
   *
   * For accessibility-driver runs the binding is also required so the
   * [AccessibilityTrailblazeAgent] constructed in [trailblazeAgent] can issue taps/swipes
   * (its first interaction would otherwise throw `TrailblazeAccessibilityService is not
   * running`). The service is declared in this module's manifest and merged into the consumer
   * APK, but Android only starts it after the host enables it in
   * `enabled_accessibility_services`.
   *
   * Setup must happen **after** any UiDevice/shell operations that could trigger UiAutomation
   * reconnections (which destroy a running accessibility service). The parent
   * [TrailblazeAndroidLoggingRule] does its UiDevice work in its own `beforeTestExecution`,
   * so calling super first and then enabling the service here is the correct order. Same
   * pattern as a downstream `AndroidTrailblazeRule` subclass's `beforeTestExecution`.
   */
  override fun beforeTestExecution(description: Description) {
    super.beforeTestExecution(description)
    // Subclass seams run BEFORE the service bind below. Ordering constraint: [onBeforeTest]
    // may perform UiDevice/shell operations that reconnect UiAutomation, which tears down an
    // already-bound accessibility service — so the bind must come after both hooks return.
    // [applyPerTrailDriverOverrides] runs first so driver-conditional setup in [onBeforeTest]
    // sees the final driver.
    applyPerTrailDriverOverrides(description)
    onBeforeTest(description)
    // Bind unconditionally — needed for both the accessibility driver (taps/swipes) and the
    // migration-mode UiAutomator capture (Compose semantic-tree exposure). See kdoc above.
    OnDeviceAccessibilityServiceSetup.ensureAccessibilityServiceReady()
    // Turbo, when the run asked for it: attach the in-process idle detector so this run's settle
    // gates race a true-idle signal. AFTER the accessibility bind, matching the ordering the farm
    // bundles have always used (bind, attach, replay) — the attach restarts the TARGET app's
    // process, which the service running in this instrumentation process is unaffected by, but the
    // order is proven and there is no reason to try a new one. Never throws; a run that cannot
    // attach says so and replays at heuristic speed.
    //
    // Only for the accessibility driver, which owns the settle gates that read the detector. Any
    // other driver would pay the full cost of turbo — install, `am instrument`, and a restart of
    // the TARGET APP'S PROCESS — for a signal nothing reads. That matters most when turbo is
    // being measured: a turbo run compared against a non-turbo one must differ from it only in
    // speed, and a pointless target-app restart on a non-accessibility cell is a behaviour
    // difference, not a speed one. [applyPerTrailDriverOverrides] has already run, so the driver
    // resolved here is final.
    if (trailblazeLoggingRule.driverTypeOverride == TrailblazeDriverType.ANDROID_ONDEVICE_ACCESSIBILITY) {
      OnDeviceTurbo.start(scope = description.displayName, targetAppId = turboTargetAppId)
    }
    // After turbo, so its `speed` compile leaves one read here. Deliberately after the bind: like turbo's
    // shell calls, only a timeout can reconnect UiAutomation, and the once-per-run check bounds that.
    OnDeviceAppCompile.ensureForSession(scope = description.displayName, appId = agentAppId)
    // Bind for migration-mode capture (delegated to the shared helper). Subclasses that
    // insert their own UiDevice operations between this call and the test body
    // (e.g. a downstream subclass's `onBeforeTest`) MUST call the helper again *after*
    // those operations — UiAutomation reconnections destroy a running accessibility
    // service, so an early bind here can be silently torn down by the time
    // [MigrationTreeCapture] queries the service. Direct subclasses without intervening
    // UiDevice work are safe with just this call.
    xyz.block.trailblaze.android.accessibility.MigrationCaptureSetup.ensureAccessibilityBoundIfMigrationModeOn()
  }

  /**
   * Holds a deferred turbo attach to account once the trail is over.
   *
   * The launch gate in `InProcessIdleLaunchReattacher` only fires on a launch that happened, so a
   * trail whose target was armed for turbo but never launched through `launchApp` would otherwise
   * report green having replayed at heuristic speed. [OnDeviceTurbo.requireTurboHeld] is a
   * no-op on every other shape of run.
   *
   * Checked BEFORE the chain's teardown and handed down as the session's result, because the
   * session-end log is where the report gets its verdict. Throwing after that teardown would fail
   * JUnit while the report row still read PASSED — a green trail that replayed entirely at
   * heuristic speed is the exact silent pass `turboRequired` exists to eliminate, and a lane whose
   * report disagrees with its own exit status is worse than either answer alone.
   *
   * Only on a PASSING test: a trail that already failed has a real cause, and turning that into a
   * turbo complaint would bury it. Same driver guard as the [OnDeviceTurbo.start] above; no other
   * driver reads the detector.
   */
  override fun afterTestExecution(description: Description, result: Result<Nothing?>) {
    val verdict = turboVerdict(result) {
      if (trailblazeLoggingRule.driverTypeOverride == TrailblazeDriverType.ANDROID_ONDEVICE_ACCESSIBILITY) {
        OnDeviceTurbo.requireTurboHeld(description.displayName)
      }
    }
    trailblazeLoggingRule.afterTestExecution(description, verdict.sessionResult) {
      OnDeviceAccessibilityServiceSetup.disableAccessibilityService()
    }
    verdict.failure?.let { throw it }
  }

  /**
   * Subclass seam: resolve any per-trail driver override (e.g. by peeking at the trail asset
   * for this test method) before [onBeforeTest] runs, so driver-conditional setup there sees
   * the final driver. Must not touch [trailblazeAgent], any lazy field derived from it, or
   * invoke [screenStateProvider] (its lambda's first statement forces the agent) — the driver
   * is only safely flippable while those are un-initialized. No-op by default.
   */
  protected open fun applyPerTrailDriverOverrides(description: Description) = Unit

  /**
   * Subclass seam for setup (force-stop, permission grants, UiDevice/shell operations) that
   * must complete before the accessibility service is bound — those operations can reconnect
   * UiAutomation, which destroys a bound service (see [beforeTestExecution]). Runs after
   * [applyPerTrailDriverOverrides]. No-op by default.
   */
  protected open fun onBeforeTest(description: Description) = Unit

  /**
   * Subclass seam invoked once per [runSuspend], after the trail's config is decoded and the
   * `config.skip:` check has passed, but BEFORE the session-start log is emitted and before
   * [trailblazeAgent] (or any lazy field derived from it) is first touched — the last point
   * at which a per-trail [TrailConfig.driver] marker can still safely flip
   * [TrailblazeAndroidLoggingRule.driverTypeOverride]. No-op by default.
   */
  protected open fun onTrailConfigResolved(trailConfig: TrailConfig?) = Unit

  /** Seeds runner-owned memory after each reset, before trail defaults and any tools execute. */
  protected open fun seedAgentMemory(memory: AgentMemory) = Unit

  /**
   * Self-heal setting applied to every prompt step in [runSuspend]. Default honors the
   * run's [config]; subclasses may layer an environment-level override on top.
   */
  protected open fun resolveSelfHealEnabled(): Boolean = config.selfHeal

  /**
   * Optional suffix appended to the empty-trail guard's error message — e.g. a deep link back to
   * the external test-management entry this trail was generated from, so the failure is navigable
   * from CI output. Null (the default) appends nothing.
   */
  protected open fun emptyTrailGuardHint(trailConfig: TrailConfig?): String? = null

  /** Test class name recorded on the session-start log. */
  protected open fun sessionTestClassName(trailConfig: TrailConfig?): String =
    trailblazeLoggingRule.description?.className ?: "AndroidTrailblazeRule"

  /**
   * Test method name recorded on the session-start log. A trail [runFromAssets] runs keeps the
   * test's own name: CI maps a failed row back to the test to retry by it.
   */
  protected open fun sessionTestMethodName(trailConfig: TrailConfig?): String =
    trailblazeLoggingRule.description?.methodName ?: "run"

  /**
   * Subclass seam: [runFromAssets] opened [session] for its next trail. Start here whatever
   * [beforeTestExecution] starts for the test's own session. No-op by default.
   */
  protected open fun onGroupedTrailSessionStarted(session: TrailblazeSession) = Unit

  /**
   * Subclass seam: [runFromAssets] is about to end [session], one per trail. Finish here whatever
   * [afterTestExecution] finishes for the test's own session, which by then has none. No-op by
   * default.
   */
  protected open fun onGroupedTrailSessionEnding(session: TrailblazeSession) = Unit

  protected val trailblazeYaml = createTrailblazeYaml(
    customTrailblazeToolClasses = customToolClasses?.allForSerializationTools() ?: setOf(),
  )

  // The Koog runner rides the per-step trail loop ([TrailblazeRunnerUtil.runPromptSuspend]), so
  // recordings replay deterministically (zero LLM) and only unrecorded steps reach the Koog brain.
  private val trailblazeRunner: TestAgentRunner by lazy { createKoogRunner() }

  val trailblazeRunnerUtil by lazy {
    // Per-tool screen-state capture for the deterministic Maestro→accessibility selector
    // migration. Off by default — wired only when both the dual-tree flag is set AND we're
    // running the accessibility driver (the only driver that produces the trailblazeNodeTree
    // the migration's hit-test needs). When wired, the hook fires immediately before each
    // recorded tool runs and writes a TrailblazeSnapshotLog with both view-hierarchy trees,
    // so `migrate-trail` has a per-tool pre-fire snapshot to resolve against — closing the
    // gap where multi-tool recordings only get one captured screen state per LLM round.
    //
    // Names the driver rather than asking `AndroidAccessibilityServiceDrivers`, and stays that way:
    // the real precondition is that `trailblazeAgent` is an `AccessibilityTrailblazeAgent`, which
    // the hook below casts to and which only this driver builds. A second accessibility-service
    // driver would satisfy the capability while failing that cast, wiring the hook up to snapshot
    // nothing.
    val migrationCaptureEnabled =
      InstrumentationArgUtil.shouldCaptureSecondaryTree() &&
        trailblazeLoggingRule.driverTypeOverride == TrailblazeDriverType.ANDROID_ONDEVICE_ACCESSIBILITY

    val onBeforeRecordedTool: (suspend (xyz.block.trailblaze.toolcalls.TrailblazeTool) -> Unit)? =
      if (migrationCaptureEnabled) {
        { tool: xyz.block.trailblaze.toolcalls.TrailblazeTool ->
          // Only fire the capture for the selector-bearing tools a driver migration cares
          // about. The recording playback fires many non-selector tools (launchApp, custom
          // flow tools) for which a pre-fire snapshot would be wasted I/O + log size.
          val isMigrationTarget = tool is xyz.block.trailblaze.toolcalls.commands.TapOnByElementSelector ||
            tool is xyz.block.trailblaze.toolcalls.commands.AssertVisibleBySelectorTrailblazeTool
          if (isMigrationTarget) {
            val accessibilityAgent = trailblazeAgent as? AccessibilityTrailblazeAgent
            val session = trailblazeLoggingRule.session
            if (accessibilityAgent != null && session != null) {
              // getScreenState() honors the captureSecondaryTree flag we plumbed through
              // AccessibilityServiceScreenState in Phase 2 — both viewHierarchy (UiAutomator
              // dump) and trailblazeNodeTree (accessibility tree) are populated.
              val screen = accessibilityAgent.getScreenState()
              trailblazeLoggingRule.logger.logSnapshot(
                session = session,
                screenState = screen,
                displayName = "preTool: ${tool::class.simpleName ?: "unknown"}",
              )
            }
          }
        }
      } else null

    TrailblazeRunnerUtil(
      trailblazeRunner = trailblazeRunner,
      runTrailblazeTool = { tools -> runTrailblazeTool(tools) },
      trailblazeLogger = trailblazeLoggingRule.logger,
      sessionProvider = { trailblazeLoggingRule.session ?: error("Session not available - ensure test is running") },
      sessionUpdater = { trailblazeLoggingRule.setSession(it) },
      onBeforeRecordedTool = onBeforeRecordedTool,
      trailheadReuse = TrailheadRuns.reuseEnabled(
        InstrumentationArgUtil.getInstrumentationArg(TrailheadRuns.REUSE_INSTRUMENTATION_ARG),
      ),
      // Replay each step's recorded tools inside one shared execution context + snapshot frame, so
      // cross-tool device state (e.g. the in-process clipboard cache on the per-context device
      // executor) survives across the recording — matching the legacy single-`- tools:`-block batch.
      sharedToolBatch = { block -> trailblazeAgent.runInSharedToolBatch(block) },
    )
  }

  /**
   * Returns the last successfully-executed tool's [TrailblazeToolResult.Success] (carrying
   * `message` + `structuredContent`), or `null` if the trail produced no Success. The on-device
   * [xyz.block.trailblaze.mcp.handlers.RunYamlRequestHandler] mirrors this onto the RPC response
   * envelope so a host-side scripted-tool author composing dual-mode primitives via
   * `client.callTool(...)` over the RPC path receives the same payload they would from the direct
   * host-side actual.
   */
  suspend fun runSuspend(
    testYaml: String,
    trailFilePath: String?,
    useRecordedSteps: Boolean,
    sendSessionStartLog: Boolean,
    /**
     * True when THIS dispatch emits the session's `SessionEnded` log once this call returns — the
     * signal that it owns the end of the session, and therefore that the driver's log lane has to
     * be joined here rather than deferred into a next action that may never come.
     */
    sendSessionEndLog: Boolean,
    trailSourceUrl: String? = null,
    /**
     * The host's trace for this dispatch ([xyz.block.trailblaze.llm.RunYamlRequest.traceId]). A
     * direct tool call logs its outer call on the host under this trace; logging the device's
     * executor calls under it too is what lets a saved recording pair the two.
     */
    traceId: TraceId? = null,
  ): TrailblazeToolResult.Success? {
    // Resolve device classifiers BEFORE decoding so a v3 trail lowers with the
    // right closest-wins recording for this on-device runner. v1 inputs ignore
    // the list. The guard in decodeTrail throws if we ever lose classifiers and
    // a v3 file has recordings, so the silent-LLM-fallback can't happen here.
    val classifiers = trailblazeLoggingRule.selectionClassifiers()
    trailblazeLoggingRule.recordingClassifiers = trailblazeYaml.recordingClassifiersFor(
      testYaml, classifiers, current = trailblazeLoggingRule.recordingClassifiers,
    )
    // `testYaml` is either a full trail document (CLI/desktop "run this trail on device") or a
    // per-tool dispatch envelope (host-drives-the-loop RPC). decodeTrailOrToolEnvelope decodes the
    // per-tool envelope via decodeTools, so a single-tool RPC never depends on the legacy
    // list-shape trail parser; a trail document still lowers via decodeTrail.
    val trailItems =
      trailblazeYaml.decodeTrailOrToolEnvelope(testYaml, deviceClassifiers = classifiers, recordingClassifiers = trailblazeLoggingRule.recordingClassifiers ?: classifiers)
    val trailConfig = trailblazeYaml.extractTrailConfig(trailItems)
    ActionTrace.mark(ActionTrace.Boundary.TRAIL_DECODED)

    // Honor `config.skip:` before sending SessionStarted — matches the CLI's pre-flight
    // `planTrailExecution` planner, which short-circuits Skip items without dispatching them
    // to the device runner. Skipping here (instead of inside the per-item loop) means no
    // session, QuickJS launch, or LLM round-trip ever happens for a skip-marked trail run
    // through this rule.
    trailblazeYaml.firstSkipReason(trailItems)?.let { skipReason ->
      Console.log(
        "[Trailblaze] Skipping trail" + (trailFilePath?.let { " ($it)" } ?: "") + ": $skipReason"
      )
      return null
    }

    // A trail pinned to a RETIRED driver is refused here — before the locale is applied, before the
    // session-start log, and before any lazy agent field is touched. The [onTrailConfigResolved]
    // seam below is where a subclass copies `config.driver` onto the driver override, and its base
    // implementation is a no-op: a direct AndroidTrailblazeRule run would otherwise leave the
    // override at the Android default and execute an instrumentation-pinned trail to green on the
    // accessibility driver. Checked in runSuspend rather than inside the seam so an override that
    // omits the check cannot reopen the hole.
    retiredTrailDriverPinRefusal(
      pinnedDriver = trailConfig?.driver,
      forcedDriver = InstrumentationArgUtil.driverType(),
    )?.let { refusal -> throw TrailblazeException(refusal) }

    // A locale is a device setting, not an app launch argument. Apply it before the session starts
    // so the session snapshot and every subsequently launched target process observe it. Only a
    // declared locale (the trail's own or its catalog device's) is applied here. The default for a
    // trail that declares none belongs to whoever started the run: [run] or [runFromAsset] before
    // it starts, or the host for a host-driven run, whose config here need not carry the locale the
    // host already applied and must not be overwritten with the default.
    AndroidDeviceLocale.forTrail(trailConfig?.locale)?.let { AndroidDeviceLocale.applyForTrail(it) }

    // Per-trail overrides (e.g. a `config.driver` flip) must land before the session-start
    // log below reads the device info, and before any lazy agent field is first touched.
    onTrailConfigResolved(trailConfig)

    if (sendSessionStartLog) {
      val currentSession = trailblazeLoggingRule.session
        ?: error("Session not available when sendSessionStartLog=true. Ensure this rule is used as a @Rule in a JUnit test.")

      trailblazeLoggingRule.logger.log(
        currentSession,
        TrailblazeLog.TrailblazeSessionStatusChangeLog(
          sessionStatus = SessionStatus.Started(
            trailConfig = trailConfig,
            trailFilePath = trailFilePath,
            testClassName = sessionTestClassName(trailConfig),
            testMethodName = sessionTestMethodName(trailConfig),
            trailblazeDeviceInfo = trailblazeLoggingRule.trailblazeDeviceInfoProvider(),
            rawYaml = testYaml,
            hasRecordedSteps = trailblazeYaml.hasRecordedSteps(trailItems),
            trailblazeDeviceId = trailblazeDeviceId,
            targetAppInfo = targetAppInfoForSession,
            trailSourceUrl = trailSourceUrl,
          ),
          session = currentSession.sessionId,
          timestamp = Clock.System.now(),
        ),
      )
    }
    // Do NOT clear memory the caller seeded externally (RPC per-request snapshot) — see
    // [memoryExternallyManaged]. Clearing it here wipes the host-seeded value that a later
    // {{var}} step needs on the per-tool `./trailblaze run` RPC path.
    if (!memoryExternallyManaged) {
      trailblazeAgent.clearMemory()
      // The lane's setup tool calls, which this rule runs before the trailhead. After the clear,
      // which would wipe them, and only where this rule owns the memory: on the RPC path the host seeds its own.
      DeviceSetupToolsInstrumentationArg.seed(
        agentMemory,
        InstrumentationArgUtil.getInstrumentationArg(DeviceSetupToolsInstrumentationArg.KEY),
      )
      seedAgentMemory(agentMemory)
    }
    // Then the trail's `config: memory:` defaults, filling only absent keys so the lane's seeds and
    // a host snapshot both outrank them. Outside the guard: a whole-document on-device RPC hands
    // this rule the device handler's memory, built from the host snapshot alone, so nothing else
    // seeds the document's defaults on that path.
    agentMemory.seedDefaults(trailConfig?.memory)

    requireActionableSteps(trailItems, trailConfig, trailFilePath)

    // PR A5: launch the target-declared MCP bundles at session start, so advertised tools
    // are registered into [trailblazeToolRepo] before the LLM selects a tool. Tear down in
    // the `finally` so subprocess teardown still runs even if a trail step throws — the
    // QuickJS bundles register tools into [trailblazeToolRepo] at session start and tear
    // them down at session end. `withContext(NonCancellable)` on teardown so a cancelled
    // trail (timeout, abort, user cancel) still runs through to completion rather than
    // cancelling at the first suspension point inside the bundle's shutdown — without it,
    // a cancelled run would leak the QuickJS native allocation plus the dynamic-tool
    // registrations into the next session's tool repo.
    return TrailExecution.within(trailConfig?.id) {
      var launchedQuickjsRuntime: LaunchedQuickJsToolRuntime? = null
      var toolsetQuickjsRuntime: LaunchedQuickJsToolRuntime? = null

      // Track the last `Success` across all trail items so the on-device handler can mirror its
      // `message` / `structuredContent` onto the RPC response envelope. Mirrors
      // `BaseTrailblazeAgent.runTrailblazeTools`'s own `lastSuccessResult` semantics — the trail's
      // terminal Success is what the host's `client.callTool(...)` consumer expects.
      var lastToolSuccess: TrailblazeToolResult.Success? = null
      // Hoisted out of the `try` so the `finally` can release a retained bundle launch by session
      // rather than releasing whatever happens to be retained — see [ScriptedToolBundleReuse.release].
      var thisDispatchSessionId: xyz.block.trailblaze.logs.model.SessionId? = null
      // Cleared when the dispatch finishes or a tool reports an error; still set when anything threw
      // or the dispatch was cancelled, which may leave a retained bundle engine mid-eval.
      var endedInException = true
      AccessibilityTrailRunner.beginDispatch(config.hostDrainsBeforeSessionEnd)
      try {
        val sessionId = (trailblazeLoggingRule.session
          ?: error("Session not available for QuickJS bundle launch")).sessionId
        thisDispatchSessionId = sessionId
        if (quickjsToolBundles.isNotEmpty()) {
          // No `advertisementOverrides` here on purpose: these are caller-supplied target-declared
          // bundles (no YAML descriptor to source from at this site), so each advertises from its
          // own bundle `spec`. The toolset-delivered path below builds overrides from YAML because
          // its typed-tool wrappers are handler-only (no `spec`). See [launchToolsetScriptedToolBundles].
          launchedQuickjsRuntime = QuickJsToolBundleLauncher.launchAll(
            bundles = quickjsToolBundles,
            deviceInfo = trailblazeLoggingRule.trailblazeDeviceInfoProvider(),
            sessionId = sessionId,
            toolRepo = trailblazeToolRepo,
            bundleSourceResolver = quickjsBundleSourceResolver,
            // Standard WHATWG `fetch`, OkHttp-backed — the same binding every host launcher
            // installs, so a scripted tool's HTTP works identically on-device and host-dispatched.
            engineExtension = OkHttpFetchExtension(),
          )
        }

        // On the host-drives-the-loop path this method runs once per ACTION, so without the reuse
        // gate every replayed action stands up the catalog's QuickJS bundles, registers their tools
        // and tears the whole lot down again a few hundred milliseconds later — for a recorded tool
        // that calls none of them. Reuse keys on the tool repo instance: the launch registers INTO a
        // repo, so a launch can only be reused by a dispatch that resolves against the same one.
        if (ReplayCaptureOptions.reuseToolBundlesEnabled(target)) {
          // Claim-or-launch in one step, and the cache keeps the launch instead of this run's
          // `finally`. Deciding and launching separately would let two overlapping dispatches of one
          // session both launch into the repo they now share, and the second would die on the tool
          // names the first registered — see [ScriptedToolBundleReuse.claimOrLaunch].
          // Keyed on the classifiers too: the launch registers only the tools the device's classifiers
          // satisfied (`trailblaze/requiredClassifiers`), so a changed override must relaunch.
          val reused = ScriptedToolBundleReuse.claimOrLaunch(
            sessionId = sessionId,
            repo = trailblazeToolRepo,
            classifiers = trailblazeLoggingRule.trailblazeDeviceInfoProvider().classifiers,
          ) {
            launchToolsetScriptedToolBundles(toolRepo = trailblazeToolRepo, sessionId = sessionId)
          }
          if (reused) {
            Console.log("[reused-tool-bundles] session=${sessionId.value} skipped launch and shutdown")
          }
        } else {
          toolsetQuickjsRuntime = launchToolsetScriptedToolBundles(
            toolRepo = trailblazeToolRepo,
            sessionId = sessionId,
          )
        }

        ActionTrace.mark(ActionTrace.Boundary.BUNDLES_LAUNCHED)

        // One trail: the trailhead's teardown runs after it, whatever the outcome.
        trailblazeRunnerUtil.runTrail {
          // The run's setup tool calls, before anything else in the trail, the trailhead included.
          // Only where this rule owns the memory: on the RPC path the host already ran them, and
          // each request here is one of its tool calls, so running them again would nest setup.
          DeviceSetupToolsMemory.read(agentMemory)?.takeUnless { memoryExternallyManaged }?.let { setup ->
            trailblazeRunnerUtil.runDeviceSetup(
              setup,
              { trailblazeYaml.decodeTools(it).map { wrapper -> wrapper.trailblazeTool } },
              trailblazeToolRepo,
            ) { tools -> runTrailblazeTool(tools, traceId) }
          }
          trailItems.forEach { item ->
            val itemResult = when (item) {
              is TrailYamlItem.PromptsTrailItem ->
                // Agent-agnostic: runPrompt replays recorded steps deterministically (zero LLM) and
                // delegates only the unrecorded steps to the Koog [trailblazeRunner]. Suspending, so
                // every tool a step dispatches is cancelled with the trail.
                trailblazeRunnerUtil.runPromptSuspend(
                  prompts = item.promptSteps,
                  useRecordedSteps = useRecordedSteps,
                  selfHeal = resolveSelfHealEnabled(),
                )
              is TrailYamlItem.TrailheadTrailItem ->
                // The trailhead is step 0: run its single lowered step through the same path as any
                // prompt step (deterministic tool replay, or blaze the NL step if it has no tools).
                trailblazeRunnerUtil.runPromptSuspend(
                  prompts = listOf(item.trailhead.toPromptStep()),
                  useRecordedSteps = true,
                  selfHeal = resolveSelfHealEnabled(),
                )
              is TrailYamlItem.ToolTrailItem -> trailblazeRunnerUtil.runToolItem {
                runTrailblazeTool(item.tools.map { it.trailblazeTool }, traceId)
              }
              is TrailYamlItem.ConfigTrailItem -> handleConfig(item.config)
            }
            if (itemResult is TrailblazeToolResult.Error) {
              // A tool that reported an error left its engine in a known state, so the session's
              // bundles stay reusable.
              endedInException = false
              throw TrailblazeException(itemResult.errorMessage)
            }
            // Only adopt a Success as the trail's last-tool payload if it actually carries data —
            // `handleConfig(...)` and prompt-steps that resolve to an empty `Success()` would
            // otherwise clobber a previous tool's payload (e.g. trail = [adbShell→stdout, config]
            // would surface `toolMessage=null` instead of the adbShell stdout). The `toolMessage` /
            // `toolStructuredContent` mirror is specifically the LAST DATA-RETURNING Success — empty
            // Success() values produced by non-tool items must not overwrite a payload-bearing one.
            if (itemResult is TrailblazeToolResult.Success && itemResult.carriesPayload()) {
              lastToolSuccess = itemResult
            }
          }
        }
        endedInException = false
      } finally {
        ActionTrace.mark(ActionTrace.Boundary.ITEMS_DONE)
        withContext(NonCancellable) {
          launchedQuickjsRuntime?.let { runCatching { it.shutdownAll() } }
          toolsetQuickjsRuntime?.let { runCatching { it.shutdownAll() } }
          if (
            ScriptedToolBundleReuse.releasesAfterDispatch(
              ownsSessionEnd = sendSessionStartLog || sendSessionEndLog,
              endedInException = endedInException,
            )
          ) {
            // By session, because this teardown is NonCancellable and an interrupted session can
            // reach it after its replacement has already retained a launch of its own.
            thisDispatchSessionId?.let { ScriptedToolBundleReuse.release(it) }
          }
          ActionTrace.mark(ActionTrace.Boundary.BUNDLES_SHUTDOWN)
          // Join the accessibility driver's async log uploads before this run returns.
          // `runActions` no longer flushes per action (https://github.com/block/trailblaze/issues/210) — the upload of
          // action N's screenshot + hierarchy overlaps action N+1 — so this boundary is what
          // keeps the guarantee that a completed run (an RPC response on the per-tool dispatch
          // path, or a finished JUnit trail) has all of its driver logs landed before the host
          // acts on the completion (session end → report generation).
          //
          // On the host-drives-the-loop path that "completed run" is ONE action, so the join sits in
          // front of every reply and the host waits for an upload nothing is going to read yet. The
          // deferred-flush gate moves it into the next action (see
          // [AccessibilityTrailRunner.joinPreviousActionLogs]) — but only for dispatches that own
          // neither end of the session. A dispatch that starts the session (the JUnit and
          // desktop-dispatch paths) or ends it (the last host-driven dispatch, which emits
          // SessionEnded as soon as this returns) still joins here, because for it this boundary
          // really is the run's completion and the host acts on it.
          val deferFlush = ReplayCaptureOptions.shouldDeferDispatchLogJoin(
            gateOn = ReplayCaptureOptions.deferLogFlushEnabled(config.hostDrainsBeforeSessionEnd),
            sendSessionStartLog = sendSessionStartLog,
            sendSessionEndLog = sendSessionEndLog,
          )
          if (deferFlush) {
            Console.log("[deferred-log-flush] skipped end-of-dispatch join")
            AccessibilityTrailRunner.noteDispatchLeftLogsInFlight()
          } else {
            runCatching { AccessibilityTrailRunner.flushLogsSuspend() }
          }
          ActionTrace.mark(ActionTrace.Boundary.DRIVER_LOGS_FLUSHED)
        }
      }
      lastToolSuccess
    }
  }

  /**
   * Loads pre-compiled QuickJS bundles for this session's scripted tools (both the target's
   * `target.tools:` declarations and the toolset/catalog-delivered ones) from the APK's assets and
   * registers them into [toolRepo]. Delegates to the shared [OnDeviceScriptedToolBundleLauncher] so
   * this rule and downstream on-device rules resolve on-device scripted tools identically; that
   * launcher mirrors the host-side `HostScriptedToolLauncher`.
   */
  private suspend fun launchToolsetScriptedToolBundles(
    toolRepo: TrailblazeToolRepo,
    sessionId: xyz.block.trailblaze.logs.model.SessionId,
  ): LaunchedQuickJsToolRuntime? =
    OnDeviceScriptedToolBundleLauncher.launchAll(
      toolRepo = toolRepo,
      target = target,
      sessionId = sessionId,
      deviceInfo = trailblazeLoggingRule.trailblazeDeviceInfoProvider(),
      // Standard WHATWG `fetch`, OkHttp-backed — the same binding every host launcher installs,
      // so a scripted tool's HTTP works identically on-device and host-dispatched.
      engineExtension = OkHttpFetchExtension(),
    )

  override fun run(
    testYaml: String,
    trailFilePath: String?,
    useRecordedSteps: Boolean,
  ) {
    refuseIfRequiresHostExecution(testYaml, trailFilePath)
    // A direct run has no host and no [runFromAsset] ahead of it, so the default is applied here.
    // A trail that can't be read is left to the run's own decode to report. A changed language
    // restarts the app, as [runFromAsset] does, or a running process keeps strings it cached.
    val localeChanged = applyTrailLocale(
      runCatching {
        trailblazeYaml.decodeTrail(testYaml, deviceClassifiers = trailblazeLoggingRule.selectionClassifiers())
      }.getOrNull(),
      trailFilePath,
    )
    // The restart stays owed until an app was actually stopped.
    if (localeChanged) {
      defaultForceStopAppId?.let {
        AdbCommandUtil.forceStopApp(it)
        TrailDeviceLocale.cleanupDone(localeCleanupKey())
      }
    }
    runWithSource(
      testYaml = testYaml,
      trailFilePath = trailFilePath,
      useRecordedSteps = useRecordedSteps,
      trailSourceUrl = null,
    )
  }

  /**
   * Applies the language of [trailItems] — its `locale:`, or the default when it declares none —
   * unless the trail is unreadable (null) or skipped. A trail pinned to a retired driver is
   * refused first, as [runSuspend] would refuse it, so a trail that cannot run leaves the device's
   * language and reusable setup alone, and so is a trail with no steps. A change drops this
   * device's trailhead hand-offs, whose setup lived in the app process the change restarts.
   *
   * Returns whether the app needs a fresh process: the language changed, or an earlier change's
   * restart never happened (that run failed first). The caller restarts the app, then calls
   * [TrailDeviceLocale.cleanupDone].
   */
  private fun applyTrailLocale(trailItems: List<TrailYamlItem>?, trailFilePath: String?): Boolean {
    val runnable = trailItems?.takeIf { trailblazeYaml.firstSkipReason(it) == null } ?: return false
    val trailConfig = trailblazeYaml.extractTrailConfig(runnable)
    retiredTrailDriverPinRefusal(
      pinnedDriver = trailConfig?.driver,
      forcedDriver = InstrumentationArgUtil.driverType(),
    )?.let { refusal -> throw TrailblazeException(refusal) }
    requireActionableSteps(runnable, trailConfig, trailFilePath)
    DeviceClassifierKey.withDeclaredLocale(trailblazeLoggingRule.selectionClassifiers(), trailConfig?.locale)
    val changed = TrailDeviceLocale.changeNeedingCleanup(localeCleanupKey()) {
      AndroidDeviceLocale.applyForTrail(trailConfig?.locale)
    }
    if (changed) TrailheadHandoffStore.dropDevice(trailblazeLoggingRule.trailblazeDeviceInfoProvider().trailblazeDeviceId)
    return changed
  }

  private fun localeCleanupKey(): String = trailblazeLoggingRule.trailblazeDeviceInfoProvider().trailblazeDeviceId.toString()

  private fun requireActionableSteps(trailItems: List<TrailYamlItem>, trailConfig: TrailConfig?, trailFilePath: String?) {
    if (!trailblazeYaml.hasActionableSteps(trailItems)) {
      val trailName = trailConfig?.title ?: trailFilePath ?: "unknown"
      throw TrailblazeException(
        "Trail '$trailName' has no executable steps — this would be a false positive pass. " +
          "Add prompts or tool steps to this trail file." +
          (emptyTrailGuardHint(trailConfig)?.let { " $it" } ?: ""),
      )
    }
  }

  /**
   * Refuse a trail whose device entry requires `android-host-execution`: [run] and [runFromAsset] execute on
   * the device with no host behind them. Host-driven runs reach the device through [runSuspend],
   * so they never pass through here.
   */
  private fun refuseIfRequiresHostExecution(yaml: String, trailName: String?) {
    trailblazeYaml.hostExecutionRefusal(
      yaml,
      trailblazeLoggingRule.selectionClassifiers(),
      trailName,
    )?.let { throw TrailblazeException(it) }
  }

  private fun runWithSource(
    testYaml: String,
    trailFilePath: String?,
    useRecordedSteps: Boolean,
    trailSourceUrl: String?,
  ) {
    // [TrailblazeRule.run] returns Unit — discard `runSuspend`'s `Success` payload (only the
    // RPC handler path threads that back through the response envelope).
    runBlocking {
      runSuspend(
        testYaml = testYaml,
        trailFilePath = trailFilePath,
        useRecordedSteps = useRecordedSteps,
        sendSessionStartLog = true,
        // The JUnit run IS the session: its teardown emits SessionEnded, so this dispatch owns
        // both ends and never defers the driver-log join.
        sendSessionEndLog = true,
        trailSourceUrl = trailSourceUrl,
      )
    }
  }

  private fun runTrailblazeTool(
    trailblazeTools: List<TrailblazeTool>,
    traceId: TraceId? = null,
  ): TrailblazeToolResult =
    trailblazeAgent.runTrailblazeTools(
      tools = trailblazeTools,
      traceId = traceId,
      // null + provider = capture lazily on first `context.screenState` read (see the lazy
      // getter on TrailblazeToolExecutionContext). Most recorded tools (inputText, pressKey,
      // swipe, launchApp) never read it — the accessibility driver resolves against the live
      // tree — so the eager full capture (settle + tree walk + screenshot encode, ~250-900ms)
      // was pure per-dispatch tax (https://github.com/block/trailblaze/issues/210). Selector-reading tools (tapOn,
      // clearText) trigger the capture on read and pay the same cost as before. Inside a batch,
      // `BaseTrailblazeAgent.runTrailblazeTools` reassigns null before each tool, which re-arms
      // lazy capture so a reading tool still sees CURRENT UI, not the batch's first snapshot.
      screenState = null,
      elementComparator = elementComparator,
      screenStateProvider = screenStateProvider,
    ).result

  /**
   * Builds the Koog strategy-graph brain as a [TestAgentRunner], so it plugs into the per-step trail
   * loop and inherits deterministic recorded-replay from [TrailblazeRunnerUtil.runPromptSuspend].
   * Wired with this rule's on-device driver agent, tool repo, screen-state provider, and LLM client —
   * so every tool the Koog graph calls executes through the same dispatch (settle, node-selector
   * enrichment, session logging) as recorded replay.
   *
   * The system prompt is the base prompt plus [systemPromptTemplate] (a target's declared platform
   * prompt) via [TrailblazeSystemPrompt.compose], falling back to the default platform prompt when
   * the rule has no template.
   */
  private fun createKoogRunner(): KoogTestAgentRunner = KoogTestAgentRunner(
    agent = trailblazeAgent,
    toolRepo = trailblazeToolRepo,
    screenStateProvider = screenStateProvider,
    elementComparator = elementComparator,
    llmClient = llmClient,
    trailblazeLlmModel = trailblazeLlmModel,
    logger = trailblazeLoggingRule.logger,
    sessionProvider = { trailblazeLoggingRule.session ?: error("Session not available - ensure test is running") },
    maxLlmCalls = maxLlmCalls,
    systemPromptTemplate = TrailblazeSystemPrompt.compose(platformPrompt = systemPromptTemplate),
    // The instrumentation process inherits none of the host's environment, so decision settings
    // arrive as instrumentation arguments named like the env vars (`-e TRAILBLAZE_DECISION_MOVES first`).
    decisionSettings = { name -> InstrumentationArgUtil.getInstrumentationArg(name) ?: System.getenv(name) },
    // Read when the runner is first used, after the driver override is set (see trailblazeToolRepo).
    alwaysShownTools = target?.getAlwaysShownToolNamesForDriver(trailblazeLoggingRule.driverTypeOverride).orEmpty(),
  )

  @Deprecated("Prefer the suspend version.")
  private fun runMaestroCommandsBlocking(maestroCommands: List<Command>): TrailblazeToolResult =
    runBlocking { runMaestroCommands(maestroCommands) }

  private suspend fun runMaestroCommands(maestroCommands: List<Command>): TrailblazeToolResult {
    return when (
      val maestroResult =
        trailblazeAgent.runMaestroCommands(
          maestroCommands = maestroCommands,
          traceId = null,
        )
    ) {
      is TrailblazeToolResult.Success -> maestroResult
      is TrailblazeToolResult.Error -> throw TrailblazeException(maestroResult.errorMessage)
    }
  }

  /** Whether a trail's `config.context` is in [trailblazeRunner]'s prompt, for [runFromAssets] to drop. */
  private var systemPromptAppended = false

  private fun handleConfig(config: TrailConfig): TrailblazeToolResult {
    config.context?.let {
      trailblazeRunner.appendToSystemPrompt(it)
      systemPromptAppended = true
    }
    return TrailblazeToolResult.Success()
  }

  /**
   * Run natural language instructions with the agent.
   */
  override fun prompt(objective: String): Boolean {
    // This and the other direct entry points ([tool], [maestroCommands]) don't pass through
    // [runSuspend]'s completion boundary, so join the accessibility driver's async log uploads
    // here — callers must return with their logs landed (JUnit teardown may end the session
    // immediately after). See [AccessibilityTrailRunner.flushLogs].
    try {
      val runnerResult = trailblazeRunner.run(DirectionStep(objective))
      return if (runnerResult is AgentTaskStatus.Success) {
        true
      } else {
        throw TrailblazeException(runnerResult.toString())
      }
    } finally {
      AccessibilityTrailRunner.flushLogs()
    }
  }

  /**
   * Run a Trailblaze tool with the agent.
   */
  override fun tool(vararg trailblazeTool: TrailblazeTool): TrailblazeToolResult {
    try {
      val result = trailblazeAgent.runTrailblazeTools(
        tools = trailblazeTool.toList(),
        elementComparator = elementComparator,
        screenStateProvider = screenStateProvider,
      ).result
      return if (result is TrailblazeToolResult.Success) {
        result
      } else {
        throw TrailblazeException(result.failureMessage())
      }
    } finally {
      // Same log-upload join as [prompt] — see the comment there.
      AccessibilityTrailRunner.flushLogs()
    }
  }

  /**
   * Run a Trailblaze tool with the agent.
   */
  override suspend fun maestroCommands(vararg maestroCommand: Command): TrailblazeToolResult {
    try {
      val runCommandsResult = trailblazeAgent.runMaestroCommands(
        maestroCommand.toList(),
        null,
      )
      return if (runCommandsResult is TrailblazeToolResult.Success) {
        runCommandsResult
      } else {
        throw TrailblazeException(runCommandsResult.failureMessage())
      }
    } finally {
      // Same log-upload join as [prompt] — see the comment there.
      AccessibilityTrailRunner.flushLogsSuspend()
    }
  }

  /**
   * App id [runFromAsset] force-stops when the caller passes no explicit `targetAppId`.
   * Null (the default) = no force-stop unless a `targetAppId` is supplied; subclasses that
   * know their app under test override this so `forceStopApp = true` works with no argument.
   */
  protected open val defaultForceStopAppId: String? = null

  fun runFromAsset(
    yamlAssetPath: String = TrailblazeYamlUtil.calculateTrailblazeYamlAssetPathFromStackTrace(
      AndroidAssetsUtil::assetExists,
    ),
    forceStopApp: Boolean = true,
    useRecordedSteps: Boolean = InstrumentationArgUtil.useRecordedSteps(),
    targetAppId: String? = null,
    trailSourceUrl: String? = null,
  ) = runFromAsset(yamlAssetPath, forceStopApp, useRecordedSteps, targetAppId, trailSourceUrl, afterCleanStart = {})

  /** [runFromAsset], calling [afterCleanStart] once the app has had its clean start, or kept its hand-off. */
  private fun runFromAsset(
    yamlAssetPath: String,
    forceStopApp: Boolean,
    useRecordedSteps: Boolean,
    targetAppId: String?,
    trailSourceUrl: String?,
    afterCleanStart: () -> Unit,
  ) {
    val computedAssetPath: String = TrailRecordings.findBestTrailResourcePath(
      path = yamlAssetPath,
      deviceClassifiers = trailblazeLoggingRule.selectionClassifiers(),
      doesResourceExist = AndroidAssetsUtil::assetExists,
    ) ?: throw TrailblazeException("Asset not found: $yamlAssetPath")
    Console.log("Running from asset: $computedAssetPath")
    val yamlContent = AndroidAssetsUtil.readAssetAsString(computedAssetPath)
    refuseIfRequiresHostExecution(yamlContent, computedAssetPath)
    val appIdToForceStop = targetAppId ?: defaultForceStopAppId
    val reuseEnabled = TrailheadRuns.reuseEnabled(
      InstrumentationArgUtil.getInstrumentationArg(TrailheadRuns.REUSE_INSTRUMENTATION_ARG),
    )
    // Decoded for the trail's language, which [runSuspend] leaves to this caller when the trail
    // declares none, and for the clean-start decision: a reusable hand-off can skip the ordinary
    // force-stop, but never a locale change. A trail that can't be read keeps its clean start; the
    // run's own decode reports the error.
    val classifiers = trailblazeLoggingRule.selectionClassifiers()
    val projected = trailblazeYaml.recordingClassifiersFor(
      yamlContent, classifiers, tolerateMalformedYaml = forceStopApp,
    ) ?: classifiers
    val trailItems = when {
      !forceStopApp -> trailblazeYaml.decodeTrail(yamlContent, deviceClassifiers = classifiers, recordingClassifiers = projected)
      else -> runCatching { trailblazeYaml.decodeTrail(yamlContent, deviceClassifiers = classifiers, recordingClassifiers = projected) }.getOrNull()
    }
    // The language is applied before the clean-start decision because only a change needs a fresh
    // process; the same language leaves a running app, and a reusable hand-off, alone.
    val deviceId = trailblazeLoggingRule.trailblazeDeviceInfoProvider().trailblazeDeviceId
    val localeChanged = applyTrailLocale(trailItems, computedAssetPath)
    val keepForReuse = reuseEnabled && trailItems != null &&
      TrailheadHandoffStore.holdsReusableFor(deviceId, trailItems)
    if (shouldForceStopTargetApp(forceStopApp, localeChanged, keepForReuse) && appIdToForceStop != null) {
      AdbCommandUtil.forceStopApp(appIdToForceStop)
      // The restart stays owed until an app was actually stopped.
      if (localeChanged) TrailDeviceLocale.cleanupDone(localeCleanupKey())
    }
    afterCleanStart()
    runWithSource(
      testYaml = yamlContent,
      useRecordedSteps = useRecordedSteps,
      // The resolved (classifier-specific) file, not the caller's raw argument — the raw argument
      // can be a recording directory, and this value reaches the session-start log, the skip
      // message, and the trail-name fallback for trails with no title.
      trailFilePath = computedAssetPath,
      trailSourceUrl = trailSourceUrl,
    )
  }

  /**
   * Runs [yamlAssetPaths] in order in one test, each trail in a session of its own, as though each
   * were its own test: its own start and end logs, final or failure screenshot, trace, and result
   * row. The app process carries over from one trail to the next, so with
   * `trailblaze.trailheadReuse` a trailhead can hand its setup on rather than repeat it.
   *
   * Every trail runs even after one fails, and the test then fails with each failure. An interrupt
   * (the test's timeout) ends the trail it lands in and stops there.
   *
   * The trails must share a driver: the agent is built for the first trail. Each trail runs in its
   * own `locale:`, or the default when it declares none. Each trail's `config.context` and turbo
   * verdict are its own, and a failed trail hands no setup on. [trailSourceUrls] maps a path to the link its report
   * shows for the trail's source, as [runFromAsset]'s `trailSourceUrl` does.
   */
  fun runFromAssets(
    yamlAssetPaths: List<String>,
    forceStopApp: Boolean = true,
    useRecordedSteps: Boolean = InstrumentationArgUtil.useRecordedSteps(),
    targetAppId: String? = null,
    trailSourceUrls: Map<String, String> = emptyMap(),
  ) {
    require(yamlAssetPaths.isNotEmpty()) { "runFromAssets needs at least one trail" }
    val failures = mutableListOf<Throwable>()
    val accessibilityDriver =
      trailblazeLoggingRule.driverTypeOverride == TrailblazeDriverType.ANDROID_ONDEVICE_ACCESSIBILITY
    for ((index, path) in yamlAssetPaths.withIndex()) {
      val trailName = groupedTrailNameFor(path)
      val next = if (index > 0) startGroupedTrailSession(trailName) else null
      val failure =
        runCatching {
            if (next != null) {
              // What [beforeTestExecution] does for the first trail, minus what carries over.
              if (systemPromptAppended) {
                trailblazeRunner.resetSystemPrompt()
                systemPromptAppended = false
              }
              if (accessibilityDriver) OnDeviceTurbo.start(scope = trailName, targetAppId = turboTargetAppId)
            }
            // The hook starts after the clean-start decision: a capture started on the previous
            // trail's process would read this trail's force-stop as a crash.
            runFromAsset(path, forceStopApp, useRecordedSteps, targetAppId, trailSourceUrls[path]) {
              next?.let(::onGroupedTrailSessionStarted)
            }
            // Before the session ends, so its report row carries the verdict, as
            // [afterTestExecution] does for a trail run alone.
            if (accessibilityDriver) OnDeviceTurbo.requireTurboHeld(trailName)
          }
          .exceptionOrNull()
      // A trail that failed before its teardown ran (an unreadable trail, say) may have stopped the
      // app a stored hand-off describes.
      if (failure != null) TrailheadHandoffStore.dropAll()
      endGroupedTrailSession(failure)
      if (failure != null) failures += failure
      // The test's timeout: a later trail would run past its deadline, on a device the next test
      // may already hold.
      if (failure is InterruptedException || Thread.currentThread().isInterrupted) break
    }
    when (failures.size) {
      0 -> Unit
      1 -> throw failures.single()
      else ->
        throw TrailblazeException(
          "${failures.size} of ${yamlAssetPaths.size} trails failed: " +
            failures.joinToString("; ") { it.message ?: it::class.simpleName.orEmpty() }
        ).apply { failures.forEach(::addSuppressed) }
    }
  }

  /** Opens the next trail's session, named for the trail so its logs are findable by it. */
  private fun startGroupedTrailSession(trailName: String): TrailblazeSession {
    val description = trailblazeLoggingRule.description
    val className = description?.className ?: "AndroidTrailblazeRule"
    val next =
      trailblazeLoggingRule.sessionManager.startSession(
        sessionName = "${className}_$trailName",
        metadata = SessionMetadata(testClassName = className, testMethodName = description?.methodName),
      )
    trailblazeLoggingRule.setSession(next)
    return next
  }

  /**
   * Ends the running trail's session as [afterTestExecution] would have, then clears it, so the
   * test's own end neither ends it again nor overwrites its status with the whole group's.
   */
  private fun endGroupedTrailSession(failure: Throwable?) {
    val current = trailblazeLoggingRule.session ?: return
    runCatching {
        if (failure != null) {
          trailblazeLoggingRule.captureFailureScreenshot(current)
        } else {
          trailblazeLoggingRule.captureFinalScreenshot(current)
        }
      }
      .onFailure { Console.log("Grouped trail screenshot failed: ${it.message}") }
      .onFailure(::keepInterrupt)
    runCatching { onGroupedTrailSessionEnding(current) }
      .onFailure { Console.log("Grouped trail session cleanup failed: ${it.message}") }
      .onFailure(::keepInterrupt)
    try {
      trailblazeLoggingRule.endSession(current, isSuccess = failure == null, exception = failure)
    } finally {
      trailblazeLoggingRule.setSession(null)
    }
  }

  /** Re-raises an interrupt a best-effort step swallowed, so [runFromAssets] still stops. */
  private fun keepInterrupt(failure: Throwable) {
    if (failure is InterruptedException) Thread.currentThread().interrupt()
  }

  companion object {
    /**
     * The name a trail's own generated test would have: the file name of a `<name>.trail.yaml`, or
     * the directory of a `<name>/` recording directory.
     */
    internal fun groupedTrailNameFor(yamlAssetPath: String): String =
      yamlAssetPath.trimEnd('/').substringAfterLast('/').removeSuffix(".trail.yaml")

    /**
     * A trail that changed the device's language needs a fresh process even when ordinary
     * clean-start is disabled. A reusable trailhead hand-off skips the ordinary clean start: the
     * trailhead decides what to keep.
     */
    internal fun shouldForceStopTargetApp(requested: Boolean, localeChanged: Boolean, keepForReuse: Boolean = false): Boolean =
      (requested && !keepForReuse) || localeChanged

    /**
     * Only use this on-device when no deviceId is available (like in a connectedDebugAndroidTest)
     *
     * NOTE: It would be better to pass these values as instrumentation args if possible
     */
    @Deprecated("Only use this on-device when no deviceId is available (like in a connectedDebugAndroidTest)")
    val DEFAULT_JUNIT_TEST_ANDROID_ON_DEVICE_TRAILBLAZE_DEVICE_ID = TrailblazeDeviceId(
      instanceId = TrailblazeDriverType.DEFAULT_ANDROID.name,
      trailblazeDevicePlatform = TrailblazeDevicePlatform.ANDROID,
    )
  }
}
