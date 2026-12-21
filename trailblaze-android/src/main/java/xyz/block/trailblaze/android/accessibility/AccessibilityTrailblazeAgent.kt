package xyz.block.trailblaze.android.accessibility

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import maestro.orchestra.ApplyConfigurationCommand
import maestro.orchestra.Command
import maestro.orchestra.HideKeyboardCommand
import maestro.orchestra.InputRandomCommand
import maestro.orchestra.InputTextCommand
import maestro.orchestra.LaunchAppCommand
import xyz.block.trailblaze.device.AndroidAppLaunchHook
import xyz.block.trailblaze.AdbCommandUtil
import xyz.block.trailblaze.AgentMemory
import xyz.block.trailblaze.MaestroTrailblazeAgent
import xyz.block.trailblaze.android.maestro.MaestroPermissionTranslator
import xyz.block.trailblaze.api.DriverNodeMatch
import xyz.block.trailblaze.NotVisibleWatchProbe
import xyz.block.trailblaze.NotVisibleWatches
import xyz.block.trailblaze.api.TrailblazeNodeSelector
import xyz.block.trailblaze.toolcalls.commands.allDriverMatches
import xyz.block.trailblaze.devices.TrailblazeDeviceClassifier
import xyz.block.trailblaze.devices.TrailblazeDeviceInfo
import xyz.block.trailblaze.exception.TrailblazeException
import xyz.block.trailblaze.logs.client.TrailblazeLogger
import xyz.block.trailblaze.logs.client.TrailblazeSessionProvider
import xyz.block.trailblaze.logs.model.TraceId
import xyz.block.trailblaze.model.ResolvedTarget
import xyz.block.trailblaze.model.TapRouteOverride
import xyz.block.trailblaze.toolcalls.TrailblazeToolResult
import xyz.block.trailblaze.toolcalls.isSuccess
import xyz.block.trailblaze.util.Console

/**
 * Accessibility-native [MaestroTrailblazeAgent] that bypasses Maestro's Orchestra, Driver, and
 * screenshot pipeline entirely.
 *
 * When Maestro commands arrive (from existing `MapsToMaestroCommands` tools or trail files),
 * this agent:
 * 1. Converts them to [AccessibilityAction] via [MaestroCommandConverter]
 * 2. Dispatches through [AccessibilityDeviceManager] (pure accessibility service gestures)
 * 3. Uses event-based settle detection instead of screenshot diffing
 * 4. Logs via [TrailblazeLog.AccessibilityActionLog] for full tracing insight
 *
 * Extends [MaestroTrailblazeAgent] for plug-in compatibility with `AndroidTrailblazeRule` and
 * existing tool infrastructure. The Maestro dependency here is only at the command-type boundary
 * (the [Command] interface for serialization) — actual execution is 100% Maestro-free.
 *
 * ### Performance
 * By skipping Maestro's screenshot-before-tap, screenshot-after-tap, and pixel-diff comparison,
 * per-action overhead drops from ~500-700ms to ~100ms (event-based settle only).
 */
class AccessibilityTrailblazeAgent(
  trailblazeLogger: TrailblazeLogger,
  trailblazeDeviceInfoProvider: () -> TrailblazeDeviceInfo,
  sessionProvider: TrailblazeSessionProvider,
  deviceClassifiers: List<TrailblazeDeviceClassifier> = emptyList(),
  memory: AgentMemory = AgentMemory(),
  resolvedTarget: ResolvedTarget? = null,
  appId: String? = null,
  // Threaded to the base so an `OtherTrailblazeTool` (e.g. a toolset-delivered scripted tool like
  // `openUrl`) resolves through this repo's dynamic-tool registrations before driver dispatch.
  // Without it, the on-device launcher registers the scripted tool into the session repo but the
  // dispatching agent resolves against a null repo → "Unknown tool" at execution; framework tools
  // composed by name via `invokeFrameworkTool` (e.g. a launch step authored as a TypeScript tool)
  // crash with "toolRepo not wired".
  //
  // **Required and non-null on purpose.** This agent is duplicate-constructed by more than one
  // JUnit rule — [AndroidTrailblazeRule] here, plus a downstream subclass — which each
  // must hand-sync this param. A `= null` default let one rule silently omit it: a downstream rule
  // wired `resolvedTarget`/`appId` but missed the repo, a latent gap until a launch step composed a
  // framework tool by name and crashed at runtime (#3920). These rules always build a session repo,
  // so the param is non-null with no default: omitting it — or passing `null` to re-introduce that
  // gap — is a compile error. A caller with no tools to register passes an empty `TrailblazeToolRepo`,
  // never `null`. (The base keeps a nullable default for the host/test agents that legitimately run
  // without a repo.)
  trailblazeToolRepo: xyz.block.trailblaze.toolcalls.TrailblazeToolRepo,
) : MaestroTrailblazeAgent(
  trailblazeLogger = trailblazeLogger,
  trailblazeDeviceInfoProvider = trailblazeDeviceInfoProvider,
  sessionProvider = sessionProvider,
  memory = memory,
  resolvedTarget = resolvedTarget,
  appId = appId,
  trailblazeToolRepo = trailblazeToolRepo,
) {

  override val usesAccessibilityDriver: Boolean = true

  init {
    // `openApp` starts apps with `am start`, outside [executeLaunchAppViaAdb], so it gets the same
    // idle-detector re-attach through the hook. Without it a trailhead that clears the app and then
    // opens it loses turbo for the whole trail.
    AndroidAppLaunchHook.installed = InProcessIdleLaunchHook
  }

  private val deviceManager =
    AccessibilityDeviceManager(
      deviceClassifiers = deviceClassifiers,
      templateContext = resolvedTarget?.let {
        xyz.block.trailblaze.api.TargetTemplateContext(appId = appId, appIds = it.appIds)
      },
    )

  /**
   * The base implementation dispatches one command at a time, which would let earlier commands
   * of a batch execute before a later unsupported one fails conversion — and every tool call
   * site ([xyz.block.trailblaze.toolcalls.MapsToMaestroCommands.execute], etc.) lands here, not on
   * [executeMaestroCommands]. Validate the
   * whole batch up front (conversion is pure), then keep the base per-command dispatch: unlike
   * the iOS twin's delegate-the-whole-batch approach, this preserves recorded ordering —
   * [executeMaestroCommands] hoists launch commands within a batch, which would reorder a
   * recording that launches an app after UI commands. The one exception is [dispatchUnits]'s
   * typing-then-hide pair.
   */
  override suspend fun runMaestroCommands(
    maestroCommands: List<Command>,
    traceId: TraceId?,
  ): TrailblazeToolResult {
    convertBatchOrError(maestroCommands)?.let { return it }
    for (unit in dispatchUnits(maestroCommands)) {
      val result = executeMaestroCommands(unit, traceId)
      if (!result.isSuccess()) return result
    }
    return TrailblazeToolResult.Success()
  }

  /**
   * Processes Maestro commands, routing each to the appropriate execution path:
   * - [LaunchAppCommand] → ADB shell commands (app lifecycle is test setup, not UI interaction)
   * - All other commands → accessibility actions via [MaestroCommandConverter]
   *
   * Reached through [runMaestroCommands] above (whole-batch validation, then its loop lands here
   * one [dispatchUnits] unit at a time: a single command, or a typing command plus its hide).
   */
  override suspend fun executeMaestroCommands(
    commands: List<Command>,
    traceId: TraceId?,
  ): TrailblazeToolResult {
    // Convert the batch's UI commands before ANY dispatch — including app launches — so an
    // unconvertible command fails loudly before earlier commands execute side effects. A
    // partially-run batch reporting Success is the bug this closes. Mirrors the iOS twin
    // (IosDriverTrailblazeAgent.executeMaestroCommands).
    val actions: List<AccessibilityAction>
    try {
      actions = MaestroCommandConverter.foldKeyboardHideIntoInputText(
        MaestroCommandConverter.convertAll(uiCommandsOf(commands)),
      )
    } catch (e: TrailblazeException) {
      return conversionError(e)
    }

    // Handle LaunchAppCommand via ADB shell commands, matching Maestro Orchestra behavior.
    // The accessibility driver replaces UI interactions (taps, swipes, text input), not test
    // setup operations like app lifecycle management and permission granting.
    val launchCommands = commands.filterIsInstance<LaunchAppCommand>()
    for (launch in launchCommands) {
      executeLaunchAppViaAdb(launch)
    }

    if (actions.isEmpty()) return TrailblazeToolResult.Success()

    Console.log(
      "AccessibilityTrailblazeAgent: Converted ${actions.size} accessibility action(s) from Maestro commands"
    )

    return AccessibilityTrailRunner.runActions(
      actions = actions,
      traceId = traceId,
      trailblazeLogger = trailblazeLogger,
      sessionProvider = sessionProvider,
      deviceManager = deviceManager,
    )
  }

  /** Commands the converter services — launches and config are handled outside the converter. */
  private fun uiCommandsOf(commands: List<Command>): List<Command> =
    commands.filter { it !is LaunchAppCommand && it !is ApplyConfigurationCommand }

  /**
   * Converts the batch's UI commands purely as validation, returning the loud failure result
   * when any command is unsupported and null when the whole batch converts. Conversion is pure,
   * so re-running it per command at dispatch time costs nothing observable.
   */
  private fun convertBatchOrError(commands: List<Command>): TrailblazeToolResult.Error? = try {
    MaestroCommandConverter.convertAll(uiCommandsOf(commands))
    null
  } catch (e: TrailblazeException) {
    conversionError(e)
  }

  private fun conversionError(e: TrailblazeException): TrailblazeToolResult.Error.ExceptionThrown =
    TrailblazeToolResult.Error.ExceptionThrown(
      errorMessage = e.message ?: "Unsupported Maestro command on the accessibility driver",
      // Distinguishes a converter bug from a genuinely-unsupported command in session logs.
      stackTrace = e.stackTraceToString(),
    )

  /**
   * Handles [LaunchAppCommand] via ADB shell commands, replicating Maestro Orchestra's behavior:
   * stop app, clear data, grant permissions, then launch.
   *
   * This runs in the instrumentation process (has UiAutomation access for shell commands). The
   * actual app launch uses the accessibility service's [Context.startActivity]. The shell execs
   * block, so it runs on [Dispatchers.IO] to keep those seconds off the caller's (bounded)
   * coroutine dispatcher — same treatment [waitForTreeChange] gives its blocking device call. The
   * idle-detector confirmation does NOT block: see
   * [InProcessIdleLaunchReattacher.confirmAttachedAfterLaunch].
   */
  private suspend fun executeLaunchAppViaAdb(command: LaunchAppCommand) = withContext(Dispatchers.IO) {
    val appId = command.appId
    Console.log("AccessibilityTrailblazeAgent: Launching $appId via ADB")

    if (command.stopApp == true) {
      AdbCommandUtil.forceStopApp(appId)
    }
    if (command.clearState == true) {
      AdbCommandUtil.clearPackageData(appId)
    }

    // Grant permissions — matches the retired UiAutomator driver's setPermissions() behavior,
    // including the short-name → fully-qualified Android permission translation.
    val permissionsToGrant =
      command.permissions?.filterValues { it == "allow" }?.keys ?: emptySet()
    for (shortName in permissionsToGrant) {
      MaestroPermissionTranslator.translate(shortName).forEach { fqPermission ->
        try {
          AdbCommandUtil.grantPermission(appId, fqPermission)
        } catch (e: Exception) {
          Console.log("Failed to grant $fqPermission to $appId: ${e.message}")
        }
      }
    }

    // A stop/clear above just killed any attached in-process idle with the app's process; when the
    // settle-race is opted in and the target's idle detector package is installed, re-attach it now —
    // `am instrument` restarts the target's process, so it must run BEFORE the launch below
    // (which then keeps the instrumented cold start foregrounded, off the background
    // proc-start ANR path). Best-effort: a failed re-attach only means heuristic-speed settles.
    val inProcessIdleAttachStarted = InProcessIdleLaunchReattacher.attachBeforeLaunch(appId)

    // Launch via accessibility service (Context.startActivity with FLAG_ACTIVITY_CLEAR_TASK)
    TrailblazeAccessibilityService.launchApp(appId)
    if (inProcessIdleAttachStarted) {
      InProcessIdleLaunchReattacher.confirmAttachedAfterLaunch(appId)
    }
    TrailblazeAccessibilityService.waitForSettled(timeoutMs = 10_000L)
  }

  /**
   * Executes a tap using the rich [TrailblazeNodeSelector], bypassing Maestro commands entirely.
   *
   * Converts the selector into an [AccessibilityAction.TapOnElement] and dispatches through
   * the [AccessibilityDeviceManager], which uses [TrailblazeNodeSelectorResolver] for rich
   * matching.
   */
  override suspend fun executeNodeSelectorTap(
    nodeSelector: TrailblazeNodeSelector,
    longPress: Boolean,
    tapRoute: TapRouteOverride?,
    timeoutMs: Long?,
    hideKeyboardBefore: Boolean,
    traceId: TraceId?,
  ): TrailblazeToolResult {
    val action = AccessibilityAction.TapOnElement(
      nodeSelector = nodeSelector,
      longPress = longPress,
      timeoutMs = timeoutMs ?: DEFAULT_ELEMENT_TIMEOUT_MS,
      tapRoute = tapRoute,
      hideKeyboardBefore = hideKeyboardBefore,
    )

    return AccessibilityTrailRunner.runActions(
      actions = listOf(action),
      traceId = traceId,
      trailblazeLogger = trailblazeLogger,
      sessionProvider = sessionProvider,
      deviceManager = deviceManager,
    )
  }

  /**
   * Focuses the field matching [nodeSelector] and types into it via [AccessibilityAction.InputText].
   * A gesture tap on an editable does not guarantee focus moves to it, and typing afterwards would
   * land in whatever field kept it. A selector that doesn't resolve to an editable field types into
   * the field the tap focused, and fails when there is none. With [clearFirst], that field is
   * emptied once it holds focus, before the text goes in.
   *
   * Only accessibility-shaped selectors resolve against this tree; any other shape returns null so
   * the caller falls back to its tap-then-type path.
   */
  override suspend fun executeNodeSelectorInputText(
    nodeSelector: TrailblazeNodeSelector,
    text: String,
    hideKeyboardAfter: Boolean,
    clearFirst: Boolean,
    traceId: TraceId?,
  ): TrailblazeToolResult? {
    if (nodeSelector.androidAccessibility == null) return null
    return AccessibilityTrailRunner.runActions(
      actions = listOf(
        AccessibilityAction.InputText(
          text = text,
          nodeSelector = nodeSelector,
          hideKeyboardAfter = hideKeyboardAfter,
          clearFirst = clearFirst,
        ),
      ),
      traceId = traceId,
      trailblazeLogger = trailblazeLogger,
      sessionProvider = sessionProvider,
      deviceManager = deviceManager,
    )
  }

  /** Empties the focused field via [AccessibilityAction.ClearText], which needs no character count. */
  override suspend fun clearFocusedTextField(traceId: TraceId?): TrailblazeToolResult =
    AccessibilityTrailRunner.runActions(
      actions = listOf(AccessibilityAction.ClearText),
      traceId = traceId,
      trailblazeLogger = trailblazeLogger,
      sessionProvider = sessionProvider,
      deviceManager = deviceManager,
    )

  /**
   * Asserts that an element matching the [nodeSelector] is visible using the accessibility tree.
   */
  override suspend fun executeNodeSelectorAssertVisible(
    nodeSelector: TrailblazeNodeSelector,
    timeoutMs: Long?,
    traceId: TraceId?,
  ): TrailblazeToolResult {
    val action = AccessibilityAction.AssertVisible(
      nodeSelector = nodeSelector,
      timeoutMs = timeoutMs ?: DEFAULT_ACCESSIBILITY_ASSERT_TIMEOUT_MS,
    )

    return AccessibilityTrailRunner.runActions(
      actions = listOf(action),
      traceId = traceId,
      trailblazeLogger = trailblazeLogger,
      sessionProvider = sessionProvider,
      deviceManager = deviceManager,
    )
  }

  /**
   * Asserts that no element matching the [nodeSelector] is visible using the accessibility tree.
   */
  override suspend fun executeNodeSelectorAssertNotVisible(
    nodeSelector: TrailblazeNodeSelector,
    timeoutMs: Long?,
    traceId: TraceId?,
  ): TrailblazeToolResult? {
    // A not-visible assertion treats "no match" as success. This agent resolves only
    // AndroidAccessibility selectors against the live accessibility tree, so a selector
    // carrying any other driver branch (e.g. androidMaestro) would never match — and would
    // falsely "pass" as not-visible for the wrong reason. We check the WHOLE selector tree
    // (not just the top-level driverMatch) so a non-accessibility branch nested under a
    // hierarchy/spatial relation (e.g. `below:`) is caught too. Return null so the caller
    // (AssertNotVisibleBySelectorTrailblazeTool) falls back to the driver-agnostic Maestro
    // lowering, which matches against the live UI. The visible counterpart needs no such
    // guard: there a no-match is a failure, not a pass, so it can't hide a regression.
    if (nodeSelector.allDriverMatches().any { it !is DriverNodeMatch.AndroidAccessibility }) {
      Console.log(
        "AccessibilityTrailblazeAgent: assertNotVisible selector carries a non-accessibility " +
          "driver branch it cannot resolve; returning null to fall back to Maestro lowering",
      )
      return null
    }
    val action = AccessibilityAction.AssertNotVisible(
      nodeSelector = nodeSelector,
      timeoutMs = timeoutMs ?: DEFAULT_ACCESSIBILITY_ASSERT_TIMEOUT_MS,
    )

    return AccessibilityTrailRunner.runActions(
      actions = listOf(action),
      traceId = traceId,
      trailblazeLogger = trailblazeLogger,
      sessionProvider = sessionProvider,
      deviceManager = deviceManager,
    )
  }

  /** Outlives this agent: a host-driven run builds a fresh agent per tool call, and this process is one device. */
  override val notVisibleWatches: NotVisibleWatches get() = processWatches

  /** Null for a selector with a non-accessibility branch: it would never match here, so a watch would pass falsely. */
  override suspend fun notVisibleWatchProbe(nodeSelector: TrailblazeNodeSelector): NotVisibleWatchProbe? =
    if (nodeSelector.allDriverMatches().any { it !is DriverNodeMatch.AndroidAccessibility }) {
      null
    } else {
      deviceManager.notVisibleWatchProbe(nodeSelector)
    }

  /**
   * Waits for the accessibility tree to change relative to the baseline captured at entry,
   * then settles. Captures the baseline event timestamp here (call entry) so it reflects the
   * moment the step started rather than the moment the service loop begins polling.
   *
   * If the UI is already settled at entry (the reaction already happened and went quiet before
   * this ran), succeeds immediately regardless of [requireChange]. [requireChange] only governs
   * the timeout case: true → error, false → success.
   */
  override suspend fun waitForTreeChange(
    timeoutMs: Long,
    quietWindowMs: Long,
    requireChange: Boolean,
    traceId: TraceId?,
  ): TrailblazeToolResult {
    val baselineEventTs = TrailblazeAccessibilityService.lastUiEventTimestampMs
    val outcome = withContext(Dispatchers.IO) {
      deviceManager.waitForChange(
        baselineEventTs = baselineEventTs,
        quietWindowMs = quietWindowMs,
        timeoutMs = timeoutMs,
      )
    }
    return when (outcome) {
      TrailblazeAccessibilityService.WaitForChangeOutcome.ALREADY_SETTLED ->
        TrailblazeToolResult.Success(message = "UI was already settled at entry")
      TrailblazeAccessibilityService.WaitForChangeOutcome.CHANGED_AND_SETTLED ->
        TrailblazeToolResult.Success(message = "UI changed and settled")
      TrailblazeAccessibilityService.WaitForChangeOutcome.TIMED_OUT ->
        if (requireChange) {
          TrailblazeToolResult.Error.ExceptionThrown(
            errorMessage = "UI did not change and settle within ${timeoutMs}ms",
          )
        } else {
          TrailblazeToolResult.Success(
            message = "No settled UI change within ${timeoutMs}ms; treated as a settle wait",
          )
        }
    }
  }

  /** Provides the screen state using the accessibility service (no Maestro driver). */
  fun getScreenState() = deviceManager.getScreenState()

  companion object {
    /**
     * Splits a batch into dispatches of one command each, except that a typing command and the
     * keyboard hide right after it go together, so [executeMaestroCommands] can fold them into one
     * action ([MaestroCommandConverter.foldKeyboardHideIntoInputText]). `inputText` lowers to that
     * pair by default.
     */
    internal fun dispatchUnits(commands: List<Command>): List<List<Command>> {
      val units = mutableListOf<List<Command>>()
      var i = 0
      while (i < commands.size) {
        val command = commands[i]
        val next = commands.getOrNull(i + 1)
        if ((command is InputTextCommand || command is InputRandomCommand) && next is HideKeyboardCommand) {
          units += listOf(command, next)
          i += 2
        } else {
          units += listOf(command)
          i += 1
        }
      }
      return units
    }
  }
}

private val processWatches = NotVisibleWatches()
