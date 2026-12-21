package xyz.block.trailblaze.cli

import xyz.block.trailblaze.host.SurveyLint
import xyz.block.trailblaze.scripting.WorkspaceSurveyBundleSource
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import picocli.CommandLine.Command
import picocli.CommandLine.Option
import picocli.CommandLine.Parameters
import xyz.block.trailblaze.bundle.WorkspaceClientDtsGenerator
import xyz.block.trailblaze.config.AppTargetYamlLoader
import xyz.block.trailblaze.config.project.LoadedTrailblazeTrailmapManifest
import xyz.block.trailblaze.config.project.TrailblazeTrailmapManifestLoader
import xyz.block.trailblaze.host.DevicePinLint
import xyz.block.trailblaze.host.ParallelWork
import xyz.block.trailblaze.host.SelectorDialectLint
import xyz.block.trailblaze.host.TrailKeyLint
import xyz.block.trailblaze.host.TrailLabelLint
import xyz.block.trailblaze.host.TrailTargetLint
import xyz.block.trailblaze.host.TrailCorpus
import xyz.block.trailblaze.host.TrailTscValidator
import xyz.block.trailblaze.host.WorkspaceTypeScriptSetup
import xyz.block.trailblaze.llm.config.CompositeConfigResourceSource
import xyz.block.trailblaze.llm.config.FilesystemConfigResourceSource
import xyz.block.trailblaze.llm.config.TrailblazeConfigPaths
import xyz.block.trailblaze.scripting.ScriptedToolDefinitionAnalyzer
import xyz.block.trailblaze.util.BunBinaryResolver
import xyz.block.trailblaze.scripting.ScriptedToolDefinitionCache
import xyz.block.trailblaze.scripting.ScriptedToolDefinitionException
import xyz.block.trailblaze.util.Console
import xyz.block.trailblaze.yaml.TrailArgTokens
import xyz.block.trailblaze.yaml.createTrailblazeYaml
import xyz.block.trailblaze.yaml.unified.TrailDocument
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Callable
import java.util.concurrent.TimeUnit

/**
 * Single-command entry point that materializes a workspace, type-checks its
 * TypeScript / JavaScript trailmap tools via the bundled `tsc`, and runs `*.test.ts`
 * unit tests via `bun test` — the consolidation of the pre-issue-#3231
 * `trailblaze compile` + `trailblaze typecheck` two-step.
 *
 * Resolves the workspace in three ways:
 *  1. From inside a workspace tree (CWD or any subdirectory has an ancestor carrying
 *     `trailblaze-config/trailmaps/` or the legacy `trails/config/trailmaps/`): walk-up
 *     finds the workspace root.
 *     If CWD is inside a specific trailmap, that trailmap is the default scope;
 *     otherwise, all trailmaps are checked.
 *  2. From outside any workspace, with `<trailmap-id>`: enumerate known workspace
 *     locations (currently the per-example `examples/[name]/trails/config/trailmaps/`
 *     trees) and resolve the id against the union. A unique match is used;
 *     ambiguity / no-match is an error naming the candidates.
 *  3. From outside any workspace, no `<trailmap-id>`: emit an actionable error.
 *
 * `--workspace <dir>` pins the workspace root explicitly — used by CI scripts
 * (e.g. the TypeScript tooling validation step) that run from a fixed
 * working directory and can't rely on the walk-up.
 *
 * Materialization (the compile half) is delegated to [CompileCommand], which
 * remains the source of truth for that behavior; the type-check and unit-test
 * phases live here directly (previously a sibling `TypecheckCommand`, folded in
 * after `trailblaze typecheck` was retired as a user-facing subcommand).
 *
 * **Type-check runtime.** Spawns `bun <tscJs> ...` — tsc is plain
 * Node-compatible JS and bun's Node-compatibility layer executes it identically.
 * Trailblaze's documented contract is "install bun; nothing else is required"
 * so the typecheck pass does not fall back to Node — a missing-bun host surfaces
 * a directed "install bun" diagnostic instead of silently switching runtimes.
 *
 * **Bundled tsc on-disk cache.** The framework-bundled tsc lives at
 * `<workspace>/trails/.trailblaze/typecheck/typescript/` after first run (~6 MB).
 * This directory is a regeneratable cache — `rm -rf` it any time to force
 * re-extraction. The framework prunes stale files on version upgrades
 * automatically (see [WorkspaceTypeScriptSetup.extractTypecheck]).
 *
 * **Per-trailmap tsc timeout.** Each `tsc` invocation is bounded by a 5-minute default
 * that catches infinite-include-glob misconfigurations without ever interrupting a
 * real type-check. Override via the [TIMEOUT_MS_ENV_VAR] env var (milliseconds)
 * for codebases with known-slow cyclic types — values below the 1-minute floor are
 * clamped up to keep `waitFor` semantically sane.
 */
@Command(
  name = "check",
  mixinStandardHelpOptions = true,
  description = [
    "Validate a trailmap: materialize manifests, type-check its TypeScript, run its `*.test.ts` tests.",
    "Type-checking covers TypeScript/JavaScript sources; tests run via `bun test`. On first run, " +
      "scaffolds a minimal package.json at the workspace root if absent so `bun install` can be " +
      "used as the canonical bootstrap (its `postinstall` hook re-runs `trailblaze check`).",
  ],
)
class CheckCommand : Callable<Int> {

  @Parameters(
    arity = "0..1",
    paramLabel = "<trailmap-id>",
    description = [
      "Name of the trailmap to scope the type-check to (directory name under the workspace's " +
        "trailblaze-config/trailmaps/ or legacy trails/config/trailmaps/). Omit when running from inside a trailmap " +
        "tree (auto-detected) or pass --all to type-check every trailmap. Mutually " +
        "exclusive with --all.",
    ],
  )
  var trailmapId: String? = null

  @Option(
    names = ["--all"],
    description = [
      "Type-check every trailmap in the discovered workspace, even when running from " +
        "inside a specific trailmap tree. Mutually exclusive with the positional " +
        "<trailmap-id>.",
    ],
  )
  var checkAll: Boolean = false

  @Option(
    names = ["--workspace"],
    description = [
      "Pin the workspace root explicitly (the directory containing `trailblaze-config/trailmaps/` " +
        "or the legacy `trails/config/trailmaps/`). " +
        "Used by CI scripts that run with a fixed cwd; interactive users should rely on " +
        "the cwd walk-up instead.",
    ],
  )
  var workspaceDir: File? = null

  @Option(
    names = ["--no-typecheck"],
    description = [
      "Skip the bundled-tsc typecheck pass — materialize the workspace's SDK + per-trailmap " +
        "typed bindings and still run `*.test.ts` unit tests via bun. Intended for CI " +
        "scripts that run tsc with custom settings (e.g., excluding legacy embedded " +
        "sub-projects); interactive users should leave this off.",
    ],
  )
  var noTypecheck: Boolean = false

  @Option(
    names = ["--tests-only"],
    description = [
      "Materialize the workspace's SDK + per-trailmap typed bindings, then run only the " +
        "trailmaps' `*.test.ts` unit tests via bun: no typecheck and no trail validation, and " +
        "the exit code is the tests' alone. Fails when no checked trailmap has a test. For CI " +
        "gates that judge tool tests apart from the trail corpus.",
    ],
  )
  var testsOnly: Boolean = false

  @Option(
    names = ["--no-tests"],
    description = [
      "Skip the trailmaps' `*.test.ts` unit tests; every other phase still runs. For CI that " +
        "runs those tests itself (in parallel, or with its own timeouts), so `check` does not " +
        "run them a second time.",
    ],
  )
  var noTests: Boolean = false

  @Option(
    names = ["--show-typed-tools"],
    description = [
      "Print the typed scripted tools (`trailblaze.tool<I, O>({...})`) discovered in each " +
        "trailmap, with a compact one-line schema summary per tool. Useful as a diagnostic " +
        "when authoring a new tool or chasing a missing-tool / wrong-schema bug; off by " +
        "default because the per-trailmap subprocess spawn it requires adds noticeable latency " +
        "to `check`. Has no effect when node, the SDK shim, or the SDK's " +
        "`ts-json-schema-generator` install are missing — the analyzer skips cleanly with " +
        "an explanatory log line.",
    ],
  )
  var showTypedTools: Boolean = false

  /**
   * Builds the inner [CompileCommand] for the materialize step. Injectable so a test can hand the
   * inner command staged known-target-registry records and a workspace repo identity (see
   * [CompileCommand.knownTargetWorkspacesProvider]) and assert the shadow warning surfaces through
   * `trailblaze check`. Internal only — not a picocli option.
   */
  internal var compileCommandFactory: () -> CompileCommand = { CompileCommand() }

  override fun call(): Int {
    if (noTests && testsOnly) {
      Console.error("trailblaze check: --no-tests and --tests-only are mutually exclusive.")
      return TrailblazeExitCode.MISUSE.code
    }
    if (checkAll && trailmapId != null) {
      Console.error("trailblaze check: --all and <trailmap-id> are mutually exclusive.")
      return TrailblazeExitCode.MISUSE.code
    }
    trailmapId?.let { id ->
      validateTrailmapId(id)?.let { reason ->
        Console.error("trailblaze check: invalid trailmap id '$id' — $reason.")
        return TrailblazeExitCode.MISUSE.code
      }
    }

    val callerCwd = CliCallerContext.callerCwd()
    val resolved = resolveWorkspace(callerCwd) ?: return TrailblazeExitCode.MISUSE.code

    // Bootstrap discoverability: scaffold a minimal `package.json` at the workspace
    // root if one isn't already present. Once committed, every future clone of that
    // workspace can be bootstrapped via standard `npm install` — its `postinstall`
    // hook fires `trailblaze check`, which populates `.trailblaze/sdk/` and the per-
    // trailmap typed bindings the IDE indexes. Strictly non-fatal — a failure here must
    // not block the actual check work below.
    scaffoldWorkspacePackageJson(resolved.workspaceRoot)

    // Step 1: materialize. CompileCommand discovers the workspace via the same walk-up
    // shape we just used, so setting `inputDir` explicitly keeps it from re-walking
    // (and gives a stable anchor when --workspace was passed).
    val compile = compileCommandFactory().apply {
      inputDir = CliPathUtils.workspaceConfigDir(resolved.workspaceRoot.toPath()).toFile()
      commandLabel = "check"
    }
    val compileExit = CliCallerContext.withCallerCwd(resolved.workspaceRoot.toPath()) { compile.call() }
    if (compileExit != 0) return compileExit
    // A memory key declared twice in one trailmap's reach: compile already printed each one.
    val memoryKeyExit =
      if (compile.memoryKeyConflicts.isEmpty() && compile.malformedMemoryToolSets.isEmpty()) EXIT_OK else EXIT_TYPE_ERROR

    // Dispatch shape shared by both the typecheck and unit-test phases below — keeps
    // them targeting the same trailmap set whether the user pinned `--all`, a single trailmap,
    // or relied on the cwd walk-up.
    val dispatch = decideTypecheckDispatch(
      resolved = resolved,
      callerCwd = callerCwd,
      checkAll = checkAll,
    )

    // Pre-flight: resolve the trailmap list once, up front. The result feeds both the
    // typecheck phase and the test phase, AND acts as an early-validation gate so a bad
    // input (unknown trailmap id, no enclosing trailmap from the walk-up) surfaces ONE error
    // here rather than two identical ones from the typecheck phase + the test-phase's
    // own resolution call. `dispatch.cwd` is passed as an explicit `callerCwd`
    // parameter — no [CliCallerContext] swap is needed because none of the post-compile
    // callees (`resolveTrailmapsToCheck`, `runTypecheckPhase`, `TrailmapUnitTestRunner.run`)
    // read the thread-local. The wrap is only retained around the [CompileCommand]
    // call above, which DOES walk up from the thread-local cwd internally.
    val trailmapsToValidate = resolveTrailmapsToCheck(
      workspaceRoot = resolved.workspaceRoot,
      callerCwd = dispatch.cwd,
      trailmapId = dispatch.trailmapId,
      typecheckAll = dispatch.typecheckAll,
    ) ?: return TrailblazeExitCode.MISUSE.code

    // Step 2: typecheck (skippable via `--no-typecheck`).
    //
    // `--no-typecheck` skips ONLY this phase, NOT the unit-test phase below. The CI
    // script uses `--no-typecheck` because it runs its
    // own legacy-filtered tsc pass — but it still wants bun unit tests to run as part
    // of `check`. Tests are an independent validation axis from tsc.
    val typecheckExit = if (noTypecheck || testsOnly) {
      0
    } else {
      runTypecheckPhase(workspaceRoot = resolved.workspaceRoot, trailmaps = trailmapsToValidate)
    }

    // Step 3: per-trailmap unit tests via `bun test`, against the pre-resolved list above.
    // Tests run even if typecheck failed — gradle-check-style "surface every failure
    // in one run" so an author iterating doesn't have to fix one signal, rerun, fix
    // the next, rerun. The aggregate exit code below picks the worst of the two
    // phases.
    // `--no-tests` skips only this phase, for a caller that runs the same tests itself.
    val testExit = if (noTests) {
      0
    } else {
      TrailmapUnitTestRunner.run(trailmaps = trailmapsToValidate, requireTests = testsOnly)
    }

    // Opt-in diagnostic: print the typed scripted tools
    // (`trailblaze.tool<I, O>({...})`) discovered in each trailmap. Off by default
    // because the per-trailmap bun subprocess spawn adds noticeable latency; the
    // flag makes the diagnostic available as a permanent self-service tool for
    // authors wiring a new typed tool or chasing a missing-tool / wrong-schema
    // bug, rather than getting removed when downstream consumers (the d.ts
    // emitter, LLM tool registration, ajv runtime validation) wire the analyzer
    // in directly. **Strictly non-fatal** — any analyzer failure (missing bun
    // binary, missing shim, missing node_modules, subprocess crash, unexpected
    // schema shape) is caught and logged; this hook never influences the check
    // exit code.
    if (showTypedTools) {
      emitScriptedToolDefinitionsDebug(trailmapsToValidate, workspaceRoot = resolved.workspaceRoot)
    }

    // `--tests-only` stops here: the phases below judge the workspace's trails, which a tool-test
    // gate must not inherit (a consumer's trail corpus can carry findings while its tools are fine).
    if (testsOnly) return testExit

    // Type-validate `.trail.yaml` recordings against each trailmap's typed surface. Fails the build
    // by default when a NON-exempt target has findings or can't be validated; per-target
    // `trail_validation.exempt` (in trailmap.yaml) and a central transitional allow-list opt targets
    // out. Opt out of the whole phase with TRAILBLAZE_DISABLE_TRAIL_RECORDING_VALIDATION=1.
    // Infrastructure problems inside the phase stay non-fatal (skip + log) with ONE exception: a
    // missing bundled tsc payload is fatal, because it can only mean the JAR was built without its
    // tsc resources. Treating that as a skip is what let this phase vanish from green mainline
    // builds. See [runTrailRecordingValidationPhase] and [TrailTscValidator].
    // One walk of the workspace's trails, each read and decoded at most once, for every per-trail
    // phase below. Lazy, so a run with all of them switched off never walks the tree.
    val trailCorpus by lazy {
      TrailCorpus.load(CliPathUtils.workspaceGeneratedArtifactsRoot(resolved.workspaceRoot.toPath()).toFile())
    }
    val validationExit = if (isTrailRecordingValidationDisabled()) {
      EXIT_OK
    } else {
      runTrailRecordingValidationPhase(
        workspaceRoot = resolved.workspaceRoot,
        corpus = trailCorpus,
        trailmaps = trailmapsToValidate,
        // Only fold in the (large) classpath-bundled validation surfaces on an all-workspace run. A
        // scoped run (`check <id>`, or from inside a trailmap dir) shouldn't pull the whole
        // app-bundled corpus into its report — that scale is what `--all` opts into.
        allWorkspaceScope = dispatch.typecheckAll,
      )
    }

    // Static `{{args.x}}` token validation across every trail in the workspace: a token that
    // references an arg the trail doesn't declare under `config.args:`, or that carries an
    // expression instead of a plain dotted path, fails the build. Pure text scan (no device / LLM /
    // subprocess), so it always runs — independent of the trail-recording tsc phase and its
    // kill-switch. See [TrailArgTokens].
    val argTokenExit = runArgTokenValidationPhase(workspaceRoot = resolved.workspaceRoot, corpus = trailCorpus)

    // One walk of the workspace's trails, five gates over it:
    //  - Selector-dialect ([SelectorDialectLint]): a device that resolves a recording leg whose
    //    dialect its driver cannot match (an androidMaestro: selector under
    //    ANDROID_ONDEVICE_ACCESSIBILITY never matches) fails the build. Now leg-aware, so it
    //    reports only genuine breakage — see that class for why the previous trail+platform
    //    granularity had to stay a warning. Opt out with TRAILBLAZE_DISABLE_SELECTOR_DIALECT_GATE=1.
    //  - Device-pin ([DevicePinLint]): `config.driver:` beside `config.devices:` fails the build (a
    //    pin indented one level too shallow silently unpins the device); the deprecated bare-string
    //    device form warns. Opt out with TRAILBLAZE_DISABLE_DEVICE_PIN_GATE=1.
    //  - Trail-target ([TrailTargetLint]): `config.target:` naming an id this workspace can't
    //    resolve WARNS — at run time it degrades to the workspace default and still reports PASSED.
    //    Advisory rather than fatal because no CLI command writes a trailmap, so a hard failure
    //    would strand a first-time user; this repo's own trails get the fatal version from
    //    TrailTargetCorpusTest. Silence it with TRAILBLAZE_DISABLE_TRAIL_TARGET_GATE=1.
    //  - Trail-label ([TrailLabelLint]): `labels:` / `generatedLabels:` breaking the label rules, or a
    //    `generatedLabels:` block not in the form the survey command writes, FAILS. Opt out with
    //    TRAILBLAZE_DISABLE_TRAIL_LABEL_GATE=1.
    //  - Trail-key ([TrailKeyLint]): a selector with two driver matchers FAILS; a key the lenient
    //    runtime decode drops WARNS. Opt out with TRAILBLAZE_DISABLE_TRAIL_KEY_GATE=1.
    // Separate kill-switches on purpose: disabling the dialect gate mid-migration must not also
    // silently drop the device-pin ratchet.
    val trailLintExit = runTrailLintPhase(
      workspaceRoot = resolved.workspaceRoot,
      corpus = { trailCorpus },
      selectorDialectGateEnabled = !isSelectorDialectGateDisabled(),
      devicePinGateEnabled = !isDevicePinGateDisabled(),
      trailTargetGateEnabled = !isTrailTargetGateDisabled(),
      trailLabelGateEnabled = !isEnvFlagSet(TrailLabelLint.DISABLE_ENV_VAR),
      trailKeyGateEnabled = !isEnvFlagSet(TrailKeyLint.DISABLE_ENV_VAR),
    )

    // Surveys that run mid-trail must be able to. See [SurveyLint]. Opt out with TRAILBLAZE_DISABLE_SURVEY_GATE=1.
    val surveyExit = if (isEnvFlagSet(SurveyLint.DISABLE_ENV_VAR)) EXIT_OK else runSurveyLintPhase(resolved.workspaceRoot)

    // Worst-of-all wins. Exit codes are ordered OK(0) < TYPE_ERROR(1) < USAGE(2) <
    // OPERATIONAL_ERROR(3), so max() surfaces the most-severe / most-operator-fixable outcome across
    // the phases over a plain success.
    return maxOf(memoryKeyExit, typecheckExit, testExit, validationExit, argTokenExit, trailLintExit, surveyExit)
  }

  /**
   * [SurveyLint] over the workspace's survey files. Fails only on a finding; a missing
   * toolchain skips the sandbox build and says so, and an infrastructure failure is logged.
   */
  internal fun runSurveyLintPhase(
    workspaceRoot: File,
    bundle: ((File) -> Unit)? = WorkspaceSurveyBundleSource.resolvedToolchainBundler()?.let { bundler ->
      { file: File -> runBlocking { bundler.bundleSurvey(file) } }
    },
  ): Int = try {
    val configDir = CliPathUtils.workspaceConfigDir(workspaceRoot.toPath()).toFile()
    val findings = mutableListOf<SurveyLint.Finding>()
    if (configDir.isDirectory) {
      if (bundle == null && WorkspaceSurveyBundleSource.surveyFiles(configDir).isNotEmpty()) {
        Console.log("trailblaze check: esbuild or the TypeScript SDK is unavailable, so mid-trail surveys were not test-built.")
      }
      findings += SurveyLint.lintSurveyFiles(configDir, bundle)
    }
    if (findings.isEmpty()) {
      EXIT_OK
    } else {
      Console.error(SurveyLint.render(findings))
      EXIT_TYPE_ERROR
    }
  } catch (e: Exception) {
    Console.error("trailblaze check: survey phase failed (ignored): ${e.message ?: e::class.simpleName}")
    EXIT_OK
  }

  /**
   * Opt-in `--show-typed-tools` diagnostic: runs [ScriptedToolDefinitionAnalyzer]
   * across each trailmap's `tools/` directory and emits a flat human-readable
   * listing of every typed scripted tool — name, source file (relative to the
   * trailmap root when displayable), and a compact one-line input/output summary.
   *
   * Off by default because each trailmap costs one bun subprocess spawn (~500ms
   * cold start); the flag makes the diagnostic available as a permanent self-
   * service tool for authors wiring a new typed tool or chasing a missing-tool
   * / wrong-schema bug.
   *
   * **Strictly non-fatal**: the entire body runs inside a top-level try-catch on
   * [Throwable] (not just [ScriptedToolDefinitionException]) so a subprocess
   * launch failure, an unexpected JSON shape, or a programmer error inside the
   * analyzer cannot abort `trailblaze check`. Errors are logged under the
   * `[ScriptedToolDefinitionAnalyzer]` prefix for grep-ability.
   */
  private fun emitScriptedToolDefinitionsDebug(trailmaps: List<Path>, workspaceRoot: File) {
    val bun = BunBinaryResolver.resolveBunBinary()
    val sdkDir = ScriptedToolDefinitionAnalyzer.resolveAnalyzerSdkDir()
    val shim = ScriptedToolDefinitionAnalyzer.resolveExtractorShim(sdkDir)
    if (bun == null || sdkDir == null || shim == null) {
      Console.info(
        "[ScriptedToolDefinitionAnalyzer] Skipping typed-scripted-tool extraction — " +
          "bun=${bun?.absolutePath ?: "<missing>"}, sdkDir=${sdkDir?.absolutePath ?: "<missing>"}, " +
          "shim=${shim?.absolutePath ?: "<missing>"}.",
      )
      return
    }
    // Preflight: the shim's deps must be resolvable — either a real SDK tree with
    // `ts-json-schema-generator` + `typescript` under `<sdkDir>/node_modules/`, OR the
    // framework-bundled self-contained shim (deps inlined). A bare shim with neither would
    // invoke bun and yield `ERR_MODULE_NOT_FOUND` for every trailmap. Skip cleanly with the
    // same message shape the analyzer-runnable assume in the test suite uses.
    if (!ScriptedToolDefinitionAnalyzer.analyzerToolingAvailable(sdkDir)) {
      Console.info(
        "[ScriptedToolDefinitionAnalyzer] Skipping typed-scripted-tool extraction — " +
          "${sdkDir.absolutePath} has neither node_modules/ts-json-schema-generator nor the " +
          "bundled-shim marker (usually a TRAILBLAZE_SDK_DIR override naming a tree that " +
          "never ran `bun install`); run `bun install` there or unset the override.",
      )
      return
    }
    val analyzer = ScriptedToolDefinitionAnalyzer(
      bunBinary = bun,
      extractorShim = shim,
      sdkDir = sdkDir,
      // Anchor the cache to the explicit workspace, NOT to JVM cwd. With
      // `--workspace <dir>` and the documented CI script use case (where cwd is
      // a sibling directory), the default `resolveDefaultCacheDir()` would
      // otherwise land under cwd's `.trailblaze/` rather than the workspace
      // the rest of `check` operates on — every cache hit/miss would be
      // misaligned with what the user pinned. (Automated review feedback.)
      cacheDirProvider = { ScriptedToolDefinitionCache.resolveDefaultCacheDir(searchFrom = workspaceRoot) },
    )

    val perTrailmap = try {
      runBlocking {
        trailmaps.map { trailmapDir ->
          val toolsDir = trailmapDir.resolve("tools").toFile()
          val trailmapId = trailmapDir.fileName?.toString() ?: trailmapDir.toString()
          try {
            Triple(trailmapId, trailmapDir, analyzer.analyze(toolsDir))
          } catch (e: ScriptedToolDefinitionException) {
            Console.error(
              "[ScriptedToolDefinitionAnalyzer] trailmap '$trailmapId': ${e.message}",
            )
            e.errors.forEach { err ->
              Console.error(
                "    - ${err.file}${err.toolName?.let { " (tool: $it)" }.orEmpty()}: ${err.message}",
              )
            }
            // Surface partial extractions through the debug print too — a trailmap
            // with 9 healthy tools and 1 broken tool should still show the
            // 9 in the listing, with the broken one's error already logged.
            Triple(trailmapId, trailmapDir, e.partialTools)
          }
        }
      }
    } catch (e: Throwable) {
      // Belt-and-suspenders catch-all to honor the strict non-fatal contract:
      // subprocess launch failures (`IOException`), `InterruptedException`s
      // bubbling out of `runBlocking`, schema-shape `require` failures inside
      // ScriptedToolDefinition's init block — any non-ScriptedToolDefinition-
      // Exception throwable would otherwise abort `trailblaze check` despite
      // this hook being marked debug-only. Log under the same prefix and
      // continue.
      Console.error(
        "[ScriptedToolDefinitionAnalyzer] Unexpected failure during debug " +
          "extraction (ignored — debug output is non-fatal): ${e.message ?: e::class.simpleName}",
      )
      return
    }
    val totalTools = perTrailmap.sumOf { it.third.size }
    Console.info(
      "trailblaze check: discovered $totalTools typed scripted tool(s) across " +
        "${perTrailmap.size} trailmap(s).",
    )
    perTrailmap.forEach { (trailmapId, trailmapDir, defs) ->
      if (defs.isEmpty()) return@forEach
      Console.info("  trailmap '$trailmapId':")
      defs.forEach { def ->
        Console.info(
          "    - ${def.name}  (${describeSchemaShape(def.inputSchemaObject)} → " +
            "${describeSchemaShape(def.outputSchemaObject)})  " +
            "[${relativizeToTrailmap(def.sourcePath, trailmapDir)}:${def.line}]",
        )
      }
    }
  }

  /**
   * Render a tool's [sourcePath] relative to its [trailmapDir] for the debug print —
   * makes the output stable across hosts (no `/Users/$USER/...` noise) and matches
   * the docstring promise that source paths are shown "relative to the trailmap root".
   * Falls back to the absolute path verbatim when the relativize fails (e.g.
   * source on a different filesystem volume) so we never silently truncate.
   *
   * **Local on purpose.** A grep across the host module's `.relativize(` call
   * sites (`PerTrailmapTsconfigEmitter`, `WorkspaceTypeScriptSetup`,
   * `WaypointLocateCommand`, `CompileCommand`) shows
   * each one uses raw `Path.relativize` without a `..`-prefix or
   * `IllegalArgumentException` fallback because they all assume the source IS
   * under the anchor (a guaranteed precondition in their call sites). This
   * helper exists because the debug print receives source paths the analyzer
   * extracted from a subprocess — those CAN land outside the trailmap root in
   * adversarial fixtures (a symlinked source, a different mount), and the
   * surface needs to degrade to a readable absolute path rather than throwing.
   * If a third caller emerges that needs the same defensive shape, lift this
   * into `CliPathUtils` then.
   */
  private fun relativizeToTrailmap(absoluteSourcePath: String, trailmapDir: Path): String {
    return try {
      val source = File(absoluteSourcePath).toPath().toAbsolutePath().normalize()
      val anchor = trailmapDir.toAbsolutePath().normalize()
      val rel = anchor.relativize(source)
      // `relativize` produces a `..`-prefixed result when the source isn't under
      // the anchor. Fall back to the absolute path in that case — relativizing
      // to a sibling tree would be more confusing than helpful.
      if (rel.toString().startsWith("..")) absoluteSourcePath else rel.toString()
    } catch (_: IllegalArgumentException) {
      absoluteSourcePath
    }
  }

  /**
   * One-line compact summary of a JSON Schema for the debug print — collapses an
   * object schema to `{ field1: type, field2?: type, ... }`, leaves other shapes
   * as their bare `type:` value (or `?` when unrecognized). Not meant for round-
   * trip, just for visually verifying that the analyzer extracted the right shape.
   */
  private fun describeSchemaShape(schema: JsonObject): String {
    val type = (schema["type"] as? JsonPrimitive)?.contentOrNull
    if (type != "object") {
      // anyOf / oneOf / non-object — surface as its discriminator key for the
      // debug print rather than expanding it.
      schema.keys.firstOrNull { it == "anyOf" || it == "oneOf" }?.let { return it }
      return type ?: "?"
    }
    val props = (schema["properties"] as? JsonObject) ?: return "{}"
    val required = (schema["required"] as? JsonArray)
      ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
      ?.toSet().orEmpty()
    val rendered = props.entries.joinToString(", ") { (name, propSchema) ->
      val isReq = name in required
      val propType = ((propSchema as? JsonObject)?.get("type") as? JsonPrimitive)?.contentOrNull ?: "?"
      "$name${if (isReq) "" else "?"}: $propType"
    }
    return "{ $rendered }"
  }

  private fun resolveWorkspace(callerCwd: Path): WorkspaceResolution? {
    // --workspace wins over walk-up. Reject if the explicit dir doesn't carry the
    // workspace marker — failing here is friendlier than letting CompileCommand
    // surface a missing-trailmaps error later.
    workspaceDir?.let { explicit ->
      if (!CliPathUtils.hasWorkspaceMarker(explicit.toPath())) {
        Console.error(
          "trailblaze check: --workspace ${explicit.absolutePath} does not contain " +
            "`${CliPathUtils.workspaceMarkerLabel}`. Pass a directory whose " +
            "subtree has the workspace marker.",
        )
        return null
      }
      return resolveScopeInWorkspace(workspaceRoot = explicit.canonicalFile, callerCwd = callerCwd)
    }

    val walkedUp = CliPathUtils.findWorkspaceRoot(callerCwd)
    if (walkedUp != null) {
      return resolveScopeInWorkspace(workspaceRoot = walkedUp.toFile().canonicalFile, callerCwd = callerCwd)
    }

    // Outside any workspace.
    val pid = trailmapId
    if (pid == null) {
      val startAbs = callerCwd.toAbsolutePath().normalize()
      Console.error(
        "trailblaze check: not inside a Trailblaze workspace. Walked up from " +
          "$startAbs to the filesystem root and found no `${CliPathUtils.workspaceMarkerLabel}` " +
          "marker. To resolve, either: (a) `cd` into a workspace tree, " +
          "(b) pass `<trailmap-id>` to enumerate workspaces under `./examples/`, or " +
          "(c) pass `--workspace <dir>` to pin the workspace root explicitly.",
      )
      return null
    }

    // Enumerate candidate workspaces under CWD and pick the one (or fail with the
    // candidate list) that carries the requested trailmap id. Today's enumeration is
    // narrow on purpose — `./examples/*/trails/` — which mirrors how the docs +
    // CI scripts arrange example workspaces. The npm-distribution future can extend
    // this with `./node_modules/*/trails/` without breaking the existing path.
    val candidates = enumerateWorkspaces(callerCwd)
    val matches = candidates.filter {
      CliPathUtils.workspaceTrailmapsDir(it.toPath())
        .resolve(pid)
        .resolve(TrailblazeConfigPaths.TRAILMAP_MANIFEST_FILENAME)
        .toFile()
        .isFile
    }
    if (matches.isEmpty()) {
      val cwdAbs = callerCwd.toAbsolutePath().normalize()
      if (candidates.isEmpty()) {
        Console.error(
          "trailblaze check: trailmap '$pid' not found — no workspaces enumerable under $cwdAbs. " +
            "Run from a directory whose `examples/*/` subtree carries a workspace with trailmap " +
            "'$pid', or pass `--workspace <dir>`.",
        )
      } else {
        Console.error(
          "trailblaze check: trailmap '$pid' not found in any enumerated workspace. " +
            "Searched: ${candidates.joinToString(", ") { it.absolutePath }}",
        )
      }
      return null
    }
    if (matches.size > 1) {
      Console.error(
        "trailblaze check: trailmap '$pid' is ambiguous — found in: " +
          matches.joinToString(", ") { it.absolutePath } +
          ". Pass `--workspace <dir>` to disambiguate.",
      )
      return null
    }
    val workspaceRoot = matches.single()
    val scopeTrailmapDir = CliPathUtils.workspaceTrailmapsDir(workspaceRoot.toPath()).resolve(pid).toFile()
    return WorkspaceResolution(
      workspaceRoot = workspaceRoot,
      scopeTrailmapId = pid,
      scopeTrailmapDir = scopeTrailmapDir,
      forceAll = false,
    )
  }

  /**
   * Decide the typecheck scope inside an already-located workspace. Three outputs to set,
   * one per branch:
   *  - **Explicit trailmap id**: fail fast if the trailmap dir doesn't exist (avoids a less
   *    actionable error from a deeper layer); otherwise resolve with that scope.
   *  - **--all**: workspace-wide scope, no trailmap dir.
   *  - **Neither**: defer to the typecheck-phase cwd walk-up. If the caller's cwd sits
   *    at or above the workspace's `trailmaps/` dir (i.e. there's no enclosing trailmap for the
   *    walk-up to latch onto), promote the resolution to `forceAll = true` so the caller
   *    doesn't have to re-run with an explicit flag. That promotion is the reason this
   *    function can't be inlined into [resolveWorkspace] — it's the only place that
   *    needs the caller cwd in addition to the workspace root.
   */
  private fun resolveScopeInWorkspace(workspaceRoot: File, callerCwd: Path): WorkspaceResolution? {
    val explicitTrailmapId = trailmapId
    val trailmapsDir = CliPathUtils.workspaceTrailmapsDir(workspaceRoot.toPath()).toFile()
    if (explicitTrailmapId != null) {
      val trailmapDir = File(trailmapsDir, explicitTrailmapId)
      if (!trailmapDir.isDirectory) {
        val availableTrailmaps = trailmapsDir.listFiles { f -> f.isDirectory }
          ?.map { it.name }
          ?.sorted()
          .orEmpty()
        val availableLabel = if (availableTrailmaps.isEmpty()) "<none>" else availableTrailmaps.joinToString(", ")
        Console.error(
          "trailblaze check: trailmap '$explicitTrailmapId' not found in workspace " +
            "${workspaceRoot.absolutePath}. Available: $availableLabel",
        )
        return null
      }
      return WorkspaceResolution(
        workspaceRoot = workspaceRoot,
        scopeTrailmapId = explicitTrailmapId,
        scopeTrailmapDir = trailmapDir,
        forceAll = false,
      )
    }
    if (checkAll) {
      return WorkspaceResolution(
        workspaceRoot = workspaceRoot,
        scopeTrailmapId = null,
        scopeTrailmapDir = null,
        forceAll = true,
      )
    }
    // No explicit scope — let the typecheck phase's walk-up decide based on cwd. If the
    // walk-up wouldn't find an enclosing trailmap (because the cwd is at or above the workspace
    // root, or sits in a sibling of `trailmaps/`), promote to `forceAll = true` here so the
    // user doesn't have to re-run with a flag.
    val forceAll = callerCwd.cwdHasNoEnclosingTrailmap(workspaceRoot.toPath())
    return WorkspaceResolution(
      workspaceRoot = workspaceRoot,
      scopeTrailmapId = null,
      scopeTrailmapDir = null,
      forceAll = forceAll,
    )
  }

  /**
   * Walk-down enumeration of candidate workspace roots, used only when the cwd-walkup
   * found nothing AND the user supplied a trailmap id. Looks under each `<cwd>/examples/[name]`
   * directory for the `trails/config/trailmaps/` marker. Limited to one filesystem depth so
   * a misplaced invocation at `$HOME` doesn't scan the whole tree.
   */
  internal fun enumerateWorkspaces(callerCwd: Path): List<File> {
    val examplesDir = File(callerCwd.toFile(), "examples")
    if (!examplesDir.isDirectory) return emptyList()
    val children = examplesDir.listFiles { f -> f.isDirectory } ?: return emptyList()
    return children
      .filter { CliPathUtils.hasWorkspaceMarker(it.toPath()) }
      .map { it.canonicalFile }
      .sortedBy { it.name }
  }

  /**
   * True when [callerCwd] is positioned such that the typecheck-phase walk-up would NOT
   * find an enclosing trailmap — either because the cwd is the workspace root itself, or
   * because it sits in a sibling of `trailmaps/` (e.g. `trails/config/dist/`,
   * `trails/scripts/`). Used to decide whether to promote a no-args invocation to
   * `forceAll = true` so the user doesn't have to re-run with an explicit flag.
   *
   * Precondition: the caller has already verified [callerCwd] is somewhere under
   * [workspaceRoot] (the only call site runs after `findWorkspaceRoot` succeeded).
   * Outside-workspace inputs would also return true here, which is technically wrong
   * but unreachable from the resolver.
   */
  private fun Path.cwdHasNoEnclosingTrailmap(workspaceRoot: Path): Boolean {
    val canonicalCwd = this.canonicalize()
    val canonicalWs = workspaceRoot.canonicalize()
    // Three ways `forceAll` should fire (the typecheck-phase walk-up has nothing to
    // latch onto): cwd is the workspace root, cwd is `trailmaps/` itself, or cwd doesn't
    // sit under `trailmaps/` at all (e.g. `trails/config/dist/`, `trails/scripts/`).
    // `Path.startsWith` is reflexive so the explicit `cwd == trailmapsDir` case must
    // come before the `!startsWith` fallback — otherwise it'd be silently swallowed.
    val trailmapsDir = CliPathUtils.workspaceTrailmapsDir(canonicalWs)
    return canonicalCwd == canonicalWs ||
      canonicalCwd == trailmapsDir ||
      !canonicalCwd.startsWith(trailmapsDir)
  }

  // ----- Typecheck phase (folded in from the retired TypecheckCommand) ------------

  /**
   * Type-check the supplied trailmap list via the framework-bundled `tsc`.
   *
   * `trailblaze check`'s typecheck phase is the terminal-side equivalent of the IDE's
   * "save and watch for red squiggles" loop: spawns the framework-bundled `tsc`
   * (extracted to `<workspace>/trails/.trailblaze/typecheck/typescript/`) against
   * each trailmap's framework-generated `tools/tsconfig.json` and surfaces the compiler's
   * diagnostics verbatim. The bundled tsc gives a deterministic pinned version with no
   * per-trailmap `bun install` step, which was the forcing function — `bun install` inside
   * a trailmap dir fails when the trailmap's transitive npm closure can't be resolved through
   * corporate npm mirrors in some environments.
   *
   * **Exit codes** (aggregated across trailmaps into three buckets so shell consumers can
   * distinguish failure modes; the specific tsc exit code — which varies across
   * TypeScript versions, 5.x emits `1`, 6.x emits `2` for the same diagnostics — is
   * normalized to a single [EXIT_TYPE_ERROR] so callers don't have to track
   * tsc-version drift):
   *  - `0` — every trailmap passed (or no trailmaps supplied).
   *  - `1` — at least one trailmap reported tsc-side type errors, or the spawn failed.
   *  - `2` — usage error (missing JS runtime, missing `tools/tsconfig.json` because
   *    the user forgot the compile phase first).
   *  - `3` — operational error (framework JAR missing the bundled tsc payload, I/O
   *    failure during workspace setup).
   *
   * Visible for testing: `CheckCommandTest` calls this directly with a fixture trailmap
   * that has no `tools/tsconfig.json` to pin the phase's `"trailblaze check: ..."`
   * stderr prefix against accidental drift back to `"trailblaze typecheck:"`.
   */
  /**
   * What the trail-recording validation phase can do with the handles it resolved.
   *
   * The two unavailable cases are deliberately NOT interchangeable: a missing tsc payload means the
   * framework JAR was built wrong (fatal), while a missing `bun` is a property of the machine (skip).
   * [Ready] carries the handles so the caller needs no re-assertion that they are non-null.
   */
  internal sealed interface TrailRecordingPreflight {
    data class Ready(val tscJs: Path, val jsRuntime: String) : TrailRecordingPreflight

    object MissingTscPayload : TrailRecordingPreflight

    object MissingJsRuntime : TrailRecordingPreflight
  }

  /**
   * Pure classification of the phase's preconditions.
   *
   * Payload-missing outranks runtime-missing: a JAR without tsc is a build defect worth surfacing
   * even on a host that also has no `bun`.
   */
  internal fun trailRecordingPreflight(tscJs: Path?, jsRuntime: String?): TrailRecordingPreflight =
    when {
      tscJs == null -> TrailRecordingPreflight.MissingTscPayload
      jsRuntime == null -> TrailRecordingPreflight.MissingJsRuntime
      else -> TrailRecordingPreflight.Ready(tscJs, jsRuntime)
    }

  /** True when `TRAILBLAZE_DISABLE_TRAIL_RECORDING_VALIDATION` is set to `1`/`true` (case-insensitive). */
  private fun isTrailRecordingValidationDisabled(): Boolean {
    val v = System.getenv(TrailTscValidator.DISABLE_ENV_VAR)?.trim()?.lowercase()
    return v == "1" || v == "true"
  }

  /**
   * Trail-recording type-validation. Reuses the same workspace SDK + bundled tsc the typecheck phase
   * set up, so this runs after [runTypecheckPhase]. Fails the build ([EXIT_TYPE_ERROR]) only when the
   * validator reports a FATAL finding — a non-exempt target with type findings, or a non-exempt
   * target that can't be validated at all. Everything else returns [EXIT_OK]:
   *  - Findings on exempt targets and missing surfaces for exempt targets are reported but non-fatal
   *    (the validator computes this).
   *  - A missing `bun` and any unexpected exception in the phase are logged and treated as
   *    non-fatal, so a transient environment issue can't spuriously fail a build.
   *  - A missing bundled tsc payload is [EXIT_OPERATIONAL_ERROR], NOT a skip. It can only mean the
   *    JAR was built without its tsc resources, and skipping it is how an entire phase disappeared
   *    from green mainline builds: the upstream gate in [runTypecheckPhase] is bypassed by
   *    `--no-typecheck`, which is exactly what the CI step invoking this runs.
   *
   * See [TrailTscValidator] for the exemption model and [buildTrailValidationManifestContext] for
   * how the exemption set and known-manifest set are assembled.
   */
  internal fun runTrailRecordingValidationPhase(
    workspaceRoot: File,
    trailmaps: List<Path>,
    allWorkspaceScope: Boolean,
    /** The workspace's trails, shared with the other per-trail phases; null walks them here. */
    corpus: TrailCorpus? = null,
    // Injected so the fatal-vs-skip split is testable on the real phase. Driving the payload-missing
    // branch through the production resolver would mean hiding a JAR resource from the test
    // classpath, which is why that branch went unguarded long enough to hide the whole phase from
    // green mainline builds. Defaults are the production resolvers.
    extractTscJs: (Path) -> Path? = { WorkspaceTypeScriptSetup.extractTypecheck(workspaceRoot = it) },
    resolveRuntime: () -> String? = { resolveJsRuntime() },
  ): Int {
    return try {
      // `<root>/trails` for the legacy layout, the workspace root itself for the standalone
      // `trailblaze-config/` layout — the same anchor the daemon-side bootstrap uses, so the
      // extracted tsc payload and the classpath surfaces land in one `.trailblaze/` tree.
      val trailsRoot = CliPathUtils.workspaceGeneratedArtifactsRoot(workspaceRoot.toPath())
      val ready = when (val preflight = trailRecordingPreflight(extractTscJs(trailsRoot), resolveRuntime())) {
        TrailRecordingPreflight.MissingTscPayload -> {
          Console.error(
            "trailblaze check: trail-recording validation could not run — the framework JAR did not " +
              "ship a bundled tsc payload. If you built the framework from source, rebuild (the " +
              "JAR's tsc resources are staged by " +
              "`:trailblaze-host:copyTypescriptCompilerResources`); pre-built distributions always " +
              "ship tsc.",
          )
          return EXIT_OPERATIONAL_ERROR
        }
        TrailRecordingPreflight.MissingJsRuntime -> {
          Console.error("trailblaze check: trail-recording validation skipped — bun not on PATH.")
          return EXIT_OK
        }
        is TrailRecordingPreflight.Ready -> preflight
      }
      // Fold in the validation surfaces the compile phase materialized for classpath-bundled
      // trailmaps (app-bundled targets like `square` that have no workspace `tools/` dir of their
      // own) — but only on an all-workspace run (see the call site). Each surface dir is named by
      // trailmap id and carries `tools/{tsconfig.json, trailblaze-client.d.ts}`, so the validator
      // keys them the same way it keys workspace trailmap dirs. Without this, those targets read as
      // skipped-no-surface — the bulk of the corpus.
      //
      // Only touch disk to discover surfaces on an all-workspace run; the selection rule
      // (scope gating + workspace-id collision drop) is factored into the pure
      // [selectClasspathSurfacesForValidation] so it's unit-testable without a filesystem.
      val discovered = if (allWorkspaceScope) discoverClasspathValidationSurfaces(trailsRoot) else emptyList()
      val classpathSurfaces = selectClasspathSurfacesForValidation(
        workspaceTrailmaps = trailmaps,
        discoveredSurfaces = discovered,
        allWorkspaceScope = allWorkspaceScope,
      )
      val manifestContext = buildTrailValidationManifestContext(
        scopedTrailmaps = trailmaps,
        workspaceRoot = workspaceRoot,
      )
      val report = TrailTscValidator.validate(
        trailsRoot = trailsRoot.toFile(),
        trailmaps = trailmaps + classpathSurfaces,
        jsRuntime = ready.jsRuntime,
        tscJs = ready.tscJs,
        exemptTargets = manifestContext.exemptTargets,
        // Every target with a reachable manifest — a trail whose target: is absent here has no
        // manifest at all and is reported as a permanent skip, not a fatal missing surface.
        knownManifestTargets = manifestContext.knownManifestTargets,
        // A missing surface is only a real "uncovered target" signal on an all-workspace run, which
        // loads every surface. A scoped run (`check <id>` / cwd-scoped) still walks every trail under
        // the workspace but only loaded the selected trailmap's surface, so the OTHER workspace
        // targets legitimately have no surface here — treat those as out-of-scope skips, not defects.
        failOnMissingSurface = allWorkspaceScope,
        corpus = corpus,
      )
      Console.log(TrailTscValidator.renderReport(report))
      if (report.hasFatal()) {
        Console.error(
          "trailblaze check: trail-recording validation FAILED — see findings above. To exempt a " +
            "not-yet-ready target, add `trail_validation.exempt: \"<reason>\"` to its trailmap.yaml.",
        )
        EXIT_TYPE_ERROR
      } else {
        EXIT_OK
      }
    } catch (e: Exception) {
      // Non-fatal: an unexpected problem in this phase (a bug here, an IO hiccup) must not spuriously
      // fail a build. Catch Exception (not Throwable) so fatal VM errors — OOM, StackOverflow — still
      // propagate. Genuine type findings return through the normal path above, not here.
      Console.error(
        "trailblaze check: trail-recording validation phase failed (ignored): " +
          (e.message ?: e::class.simpleName),
      )
      EXIT_OK
    }
  }

  /**
   * Static arg-token validation. Walks every trail file under `<workspace>/trails/` and, per file,
   * checks its `{{args.x}}` / `${args.x}` tokens against the trail's own `config.args:` declaration
   * (see [validateArgTokensInTrail]). Fatal ([EXIT_TYPE_ERROR]) when any trail carries an undeclared
   * or malformed (expression) arg token; clean ([EXIT_OK]) otherwise. Cheap pure-text scan — no
   * subprocess — so it runs on every `check` regardless of scope or the recording-validation
   * kill-switch. Wrapped in a non-fatal catch so an IO hiccup can't spuriously fail a build; genuine
   * findings return through the normal path.
   *
   * Internal (not private) so the phase-level exit-code contract is directly testable — same
   * visibility rationale as [validateArgTokensInTrail] and the companion's exit constants.
   */
  internal fun runArgTokenValidationPhase(
    workspaceRoot: File,
    /** The workspace's trails, shared with the other per-trail phases; null walks them here. */
    corpus: TrailCorpus? = null,
  ): Int {
    return try {
      val trailsRoot = CliPathUtils.workspaceGeneratedArtifactsRoot(workspaceRoot.toPath()).toFile()
      if (!trailsRoot.isDirectory) return EXIT_OK
      var findingCount = 0
      // Trails are checked in parallel, findings printed in file order. The shared discovery skips
      // `.claude/` (nested agent worktrees), `build/`, `node_modules/` and `.git/`.
      ParallelWork.map(
        items = (corpus ?: TrailCorpus.load(trailsRoot)).recordingTrails,
        onResult = { trail, errors: List<String> ->
          if (errors.isNotEmpty()) {
            findingCount += errors.size
            val rel = trailsRoot.toPath().relativize(trail.file.toPath())
            errors.forEach { Console.error("trailblaze check: $rel — $it") }
          }
        },
      ) { trail -> validateArgTokensInTrail(trail.text.getOrThrow(), trail.document) }
      if (findingCount > 0) {
        Console.error(
          "trailblaze check: arg-token validation FAILED — $findingCount finding(s) above. Declare " +
            "each referenced arg under the trail's `config.args:`, or fix the token.",
        )
        EXIT_TYPE_ERROR
      } else {
        EXIT_OK
      }
    } catch (e: Exception) {
      Console.error(
        "trailblaze check: arg-token validation phase failed (ignored): " +
          (e.message ?: e::class.simpleName),
      )
      EXIT_OK
    }
  }

  /**
   * PURE per-trail arg-token validation: extracts the trail's declared `config.args:` names and runs
   * [TrailArgTokens.validate] over the raw YAML. An undeclared arg reference or an expression token
   * is a finding; a declared-but-unused arg is fine. A trail that fails to parse yields no findings
   * here — the parse-level validators own that error, and double-reporting would be noise.
   *
   * Takes [yaml] (a fully-wired [xyz.block.trailblaze.yaml.TrailblazeYaml]) so a batch caller builds
   * the tool registry once; unit tests can pass [createTrailblazeYaml].
   */
  internal fun validateArgTokensInTrail(
    yamlText: String,
    yaml: xyz.block.trailblaze.yaml.TrailblazeYaml = createTrailblazeYaml(),
  ): List<String> = validateArgTokensInTrail(yamlText, runCatching { yaml.decodeTrailDocument(yamlText) })

  /** [validateArgTokensInTrail] over a trail already decoded — or the failure decoding it threw. */
  internal fun validateArgTokensInTrail(yamlText: String, document: Result<TrailDocument>): List<String> {
    val declaredArgNames = when (val doc = document.getOrElse { return emptyList() }) {
      is TrailDocument.Unified -> doc.trail.config.args?.keys ?: emptySet()
    }
    return TrailArgTokens.validate(yamlText, declaredArgNames)
  }

  /**
   * Per-trail static gates over ONE walk of every trail file under `<workspace>/trails/`:
   *
   *  - **Selector-dialect** ([SelectorDialectLint], needs the DECODED trail): a device resolving a
   *    recording leg whose dialect its driver cannot match. Fatal because the lint is leg-aware and
   *    reports zero findings across the internal corpus — a finding is real breakage, not a
   *    heuristic.
   *  - **Device pin** ([DevicePinLint], needs the RAW source): `config.driver:` beside
   *    `config.devices:` is fatal — a pin indented one level too shallow silently unpins the
   *    device, and so is a top-level `config.locale:`, which no device reads. The deprecated
   *    bare-string device form warns only, because that decode branch is
   *    still live and unmigrated consumer repos must not break on a CLI upgrade.
   *  - **Trail target** ([TrailTargetLint], needs the DECODED trail): `config.target:` naming an id
   *    this workspace cannot resolve WARNS. The runtime behaviour it catches is the worst kind of
   *    silent — the target degrades to the workspace default and the trail passes against a
   *    different app than it names — but no CLI command writes a trailmap, so a fatal finding
   *    would hand a first-time user a broken build and no command to run. Targets are the
   *    recommended path, not a precondition for using the framework. This repo's own trails are
   *    held to the fatal version by `TrailTargetCorpusTest`, which is where the ratchet lives.
   *
   * Each gate has its own kill-switch, so disabling one never silently drops the other.
   *
   * A trail that fails to DECODE still gets the device-pin gate: that lint is a pure read of the
   * source, and skipping it because some unrelated tool didn't resolve would let a mis-indented pin
   * through on exactly the trails most likely to be mid-edit. Infrastructure problems inside the
   * phase stay non-fatal (logged, [EXIT_OK]).
   *
   * Internal (not private) so the exit-code contract is directly testable — same visibility
   * rationale as [runArgTokenValidationPhase].
   */
  internal fun runTrailLintPhase(
    workspaceRoot: File,
    /**
     * The workspace's trails, shared with the other per-trail phases. A provider, so a phase whose
     * gates are all off never walks; null walks them here.
     */
    corpus: (() -> TrailCorpus)? = null,
    selectorDialectGateEnabled: Boolean = true,
    devicePinGateEnabled: Boolean = true,
    trailTargetGateEnabled: Boolean = true,
    trailLabelGateEnabled: Boolean = true,
    trailKeyGateEnabled: Boolean = true,
  ): Int {
    if (!selectorDialectGateEnabled && !devicePinGateEnabled && !trailTargetGateEnabled && !trailLabelGateEnabled &&
      !trailKeyGateEnabled
    ) {
      return EXIT_OK
    }
    var exit = EXIT_OK
    try {
      val trailsRoot = CliPathUtils.workspaceGeneratedArtifactsRoot(workspaceRoot.toPath()).toFile()
      if (!trailsRoot.isDirectory) return EXIT_OK
      val dialectFindings = mutableListOf<SelectorDialectLint.Finding>()
      val devicePinFindings = mutableListOf<DevicePinLint.Finding>()
      val targetFindings = mutableListOf<TrailTargetLint.Finding>()
      val labelFindings = mutableListOf<TrailLabelLint.Finding>()
      val keyFindings = mutableListOf<TrailKeyLint.Finding>()
      // Decoders are not thread-safe, and building one wires the whole tool registry.
      val strictDecoder = ThreadLocal.withInitial { createTrailblazeYaml(strict = true) }
      // Resolvable ids mirror what the runtime actually registers for a workspace
      // ([listAllWorkspaceTargetIds] — trailmaps plus hand-authored and compiled `targets/<name>.yaml`,
      // scope-independent so an out-of-scope trailmap still counts) plus classpath manifests. Null
      // when the gate is off: the resolver owns the scan and the classpath discovery, so not building
      // one is what makes the kill-switch skip the work.
      val targetIdResolver = if (trailTargetGateEnabled) {
        TrailTargetLint.TargetIdResolver(workspaceTargetIds = ::listAllWorkspaceTargetIds)
      } else {
        null
      }
      // Canonical discovery, NOT a local filename filter: a runnable trail may be written as
      // `blaze.yaml` or a nested `trailblaze.yaml`, which `TrailIndexBuilder` and the runner both
      // honor. A narrower predicate would let a mis-indented pin ship in a trail the CLI happily
      // runs. This is the same helper the repo-wide corpus gates use, so the phase and
      // DevicePinCorpusTest see one file set — it excludes workspace CONFIG `trailblaze.yaml`s
      // (anchor and content-detected alike) plus `build/`, `.git/`, `node_modules/`, `.trailblaze/`.
      // Trails are linted in parallel, one decoder per worker thread; findings fold back in file order.
      class TrailLints(
        val devicePin: DevicePinLint.Finding? = null,
        val dialect: SelectorDialectLint.Finding? = null,
        val target: TrailTargetLint.Finding? = null,
        val label: TrailLabelLint.Finding? = null,
        val key: TrailKeyLint.Finding? = null,
      )
      ParallelWork.map(
        items = (corpus?.invoke() ?: TrailCorpus.load(trailsRoot)).trails,
        onResult = { _, lints: TrailLints? ->
          lints?.devicePin?.let { devicePinFindings.add(it) }
          lints?.dialect?.let { dialectFindings.add(it) }
          lints?.target?.let { targetFindings.add(it) }
          lints?.label?.let { labelFindings.add(it) }
          lints?.key?.let { keyFindings.add(it) }
        },
      ) { trail ->
        val file = trail.file
        val rel = trailsRoot.toPath().relativize(file.toPath()).toString()
        val text = trail.text.getOrElse { return@map null }
        val devicePin = if (devicePinGateEnabled) DevicePinLint.lint(rel, text) else null
        if (!selectorDialectGateEnabled && !trailTargetGateEnabled && !trailLabelGateEnabled && !trailKeyGateEnabled) {
          return@map TrailLints(devicePin = devicePin)
        }
        try {
          val unified = when (val doc = trail.document.getOrThrow()) {
            is TrailDocument.Unified -> doc.trail
          }
          TrailLints(
            devicePin = devicePin,
            dialect = if (selectorDialectGateEnabled) SelectorDialectLint.lint(rel, unified) else null,
            label = if (trailLabelGateEnabled) TrailLabelLint.lint(rel, text, unified) else null,
            key = if (trailKeyGateEnabled) TrailKeyLint.lint(rel, text, unified, strictDecoder.get()) else null,
            target = targetIdResolver?.let { resolver ->
              // Per trail, not per phase: in the standalone layout the scan root IS the workspace
              // root, so this walk can descend into a NESTED workspace, whose trails must be judged
              // against the trailmaps THEY see. One parent id set applied to everything would fail
              // a nested workspace's perfectly good trail. Same walk-up the runner does, and the
              // same rule the repo-wide corpus gate applies; a trail under no workspace at all falls
              // back to the one being checked.
              val owningWorkspaceRoot =
                CliPathUtils.findWorkspaceRoot(file.toPath())?.toFile() ?: workspaceRoot
              TrailTargetLint.lint(
                trailRelPath = rel,
                workspaceLabel = owningWorkspaceRoot.path,
                trail = unified,
                registeredTargetIds = resolver.forWorkspace(owningWorkspaceRoot),
                trailmapsDir = CliPathUtils.workspaceTrailmapsDir(owningWorkspaceRoot.toPath()).toString(),
              )
            },
          )
        } catch (_: Throwable) {
          // Unparseable trail — the parse-level validators own that error; double-reporting is
          // noise. Throwable (not Exception): decodeTrailDocument surfaces unknown-tool failures
          // as non-Exception Throwables (see SessionProgressHelpers / YamlEditorCommon), and one
          // bad trail must not crash the phase. The exception is the label gate: nothing else
          // makes the decode failure fatal, so it reads the two lists on their own and lints them.
          TrailLints(
            devicePin = devicePin,
            label = if (trailLabelGateEnabled) TrailLabelLint.lintUndecodedTrail(rel, text) else null,
          )
        }
      }
      // Warnings first, so the fatal blocks are what's left on screen at the end of the phase.
      if (devicePinFindings.any { it.legacyDriverForms.isNotEmpty() }) {
        Console.log(DevicePinLint.renderDeprecationWarnings(devicePinFindings))
      }
      if (keyFindings.any { it.unknownKey != null }) {
        Console.error(TrailKeyLint.renderWarnings(keyFindings))
      }
      if (devicePinFindings.any { it.isFatal }) {
        Console.error(DevicePinLint.renderFatalFailures(devicePinFindings))
        exit = EXIT_TYPE_ERROR
      }
      if (dialectFindings.isNotEmpty()) {
        Console.error(SelectorDialectLint.renderFailures(dialectFindings))
        exit = EXIT_TYPE_ERROR
      }
      if (labelFindings.isNotEmpty()) {
        Console.error(TrailLabelLint.renderFailures(labelFindings))
        exit = EXIT_TYPE_ERROR
      }
      if (keyFindings.any { it.multiMatchers.isNotEmpty() }) {
        Console.error(TrailKeyLint.renderFailures(keyFindings))
        exit = EXIT_TYPE_ERROR
      }
      // Advisory, NOT fatal — deliberately the odd one out among the three lints here. There is no
      // `trailblaze init` and no trailmap generator, so the only remedy is hand-writing a
      // `trailmap.yaml`; failing a first-time user's build with no command to run costs more than
      // the mis-targeted trail, which still runs. Registering targets is recommended, not a
      // precondition for using the framework. The repo's own trails are held to the fatal version
      // by TrailTargetCorpusTest. Console.error, not log: a warning suppressed by quiet mode is a
      // warning nobody reads.
      if (targetFindings.isNotEmpty()) {
        Console.error(TrailTargetLint.renderWarnings(targetFindings))
      }
    } catch (e: Exception) {
      // An infrastructure failure inside the phase (I/O, an unexpected exception) must not fail the
      // build on its own — only a real finding does.
      Console.error(
        "trailblaze check: trail-lint phase failed (ignored): " +
          (e.message ?: e::class.simpleName),
      )
    }
    return exit
  }

  /** Kill-switch for the selector-dialect gate — see [SelectorDialectLint.DISABLE_ENV_VAR]. */
  private fun isSelectorDialectGateDisabled(): Boolean = isEnvFlagSet(SelectorDialectLint.DISABLE_ENV_VAR)

  /** Kill-switch for the device-pin gate — see [DevicePinLint.DISABLE_ENV_VAR]. */
  private fun isDevicePinGateDisabled(): Boolean = isEnvFlagSet(DevicePinLint.DISABLE_ENV_VAR)

  /** Kill-switch for the trail-target gate — see [TrailTargetLint.DISABLE_ENV_VAR]. */
  private fun isTrailTargetGateDisabled(): Boolean = isEnvFlagSet(TrailTargetLint.DISABLE_ENV_VAR)

  private fun isEnvFlagSet(name: String): Boolean {
    val v = System.getenv(name)?.trim()?.lowercase()
    return v == "1" || v == "true"
  }

  /**
   * Discover the classpath-trailmap validation surfaces the compile phase materialized under
   * `<trailsRoot>/.trailblaze/<CLASSPATH_VALIDATION_SURFACES_SUBDIR>/<id>/`. Returns each surface
   * dir (named by trailmap id) that carries a **complete** surface — BOTH `tools/tsconfig.json`
   * AND `tools/trailblaze-client.d.ts`. Requiring both means a half-written dir (e.g. surface
   * emission skipped a target on error but a tsconfig lingered) is not handed to the validator,
   * which would otherwise run `tsc` against the un-augmented SDK and report bogus missing-tool
   * findings. Returns an empty list when the base dir doesn't exist (no classpath trailmaps in
   * scope, or an older compile that predates this feature).
   */
  /**
   * PURE. Choose which discovered classpath validation-surface dirs to fold into the validator's
   * trailmap list. Two rules, both correctness-sensitive:
   *
   *  - **Scope gating**: returns empty unless [allWorkspaceScope]. A scoped `check <id>` (or a run
   *    from inside a trailmap dir) must not pull the large bundled corpora (square / dashboardapp)
   *    into its report — that scale is what `--all` opts into.
   *  - **Collision drop**: a surface whose id (dir name) matches a workspace trailmap id is
   *    dropped. [TrailTscValidator.validate] keys trailmaps by dir name (last-wins), so a workspace
   *    trailmap must always win over a (possibly stale) scratch surface of the same id — the
   *    workspace one carries the real, analyzer-upgraded typing.
   *
   * Visible for testing so the two rules are pinned without staging a filesystem.
   */
  internal fun selectClasspathSurfacesForValidation(
    workspaceTrailmaps: List<Path>,
    discoveredSurfaces: List<Path>,
    allWorkspaceScope: Boolean,
  ): List<Path> {
    if (!allWorkspaceScope) return emptyList()
    val workspaceIds = workspaceTrailmaps.mapNotNull { it.fileName?.toString() }.toSet()
    return discoveredSurfaces.filter { it.fileName?.toString() !in workspaceIds }
  }

  internal fun discoverClasspathValidationSurfaces(trailsRoot: Path): List<Path> {
    val base = TrailTscValidator.classpathValidationSurfacesBaseDir(trailsRoot)
    if (!Files.isDirectory(base)) return emptyList()
    return Files.list(base).use { stream ->
      stream
        .filter { Files.isDirectory(it) }
        .filter { dir ->
          val tools = dir.resolve("tools")
          Files.isRegularFile(tools.resolve("tsconfig.json")) &&
            Files.isRegularFile(tools.resolve(WorkspaceClientDtsGenerator.GENERATED_FILE_NAME))
        }
        .sorted()
        .toList()
    }
  }

  /** The exemption map plus the full set of targets that have a reachable trailmap manifest. */
  internal data class TrailValidationManifestContext(
    /** `target:` value → exemption reason for the targets opted out of the gate (see [assembleExemptTargets]). */
    val exemptTargets: Map<String, String>,
    /**
     * Every `target:` value that resolves to a reachable trailmap manifest — workspace trailmap ids
     * plus classpath-bundled manifest ids. Handed to [TrailTscValidator.validate] so a trail whose
     * target isn't in this set is classified as a permanent no-manifest skip rather than a fatal
     * missing surface.
     */
    val knownManifestTargets: Set<String>,
  )

  /**
   * Resolve the trail-recording validation context from every reachable trailmap manifest — the
   * exemption map AND the set of targets that have a manifest at all — in a single classpath
   * discovery pass.
   *
   * Exemptions come from two sources, unioned (later entries win, so a specific per-manifest reason
   * overrides the generic transitional one):
   *  1. [TRANSITIONAL_EXEMPT_TARGETS] — the central allow-list, now down to `default` (a surfaced
   *     Kotlin target with no `trailmap.yaml` to annotate). Its former manifest-LESS entries
   *     (placeholder / package-id / no-`target:`) are handled structurally instead: a target with no
   *     reachable manifest is a permanent [TrailTscValidator.Report.skippedNoManifest], not an
   *     exemption.
   *  2. Per-target `trail_validation.exempt` declared in any reachable `trailmap.yaml` — filesystem
   *     workspace trailmaps AND classpath-bundled trailmaps. This is the durable, co-located
   *     mechanism a target uses once its manifest is reachable but it's not yet clean.
   *
   * [scopedTrailmaps] is the set actually being validated this run (only the selected trailmap on a
   * `check <id>` / cwd-scoped run); exemptions are read from it. [knownManifestTargets], though, must
   * span the WHOLE workspace, not just the scope: the validator walks every trail under the workspace
   * regardless of scope, so a trail targeting an out-of-scope-but-real workspace trailmap must be
   * recognized as manifest-BACKED (→ `skippedNoSurface`, non-fatal on a scoped run) rather than
   * misclassified as a permanent `skippedNoManifest`. So the known set is built from every
   * `<configDir>/trailmaps/<id>/trailmap.yaml` plus the classpath manifest ids, independent of scope.
   */
  private fun buildTrailValidationManifestContext(
    scopedTrailmaps: List<Path>,
    workspaceRoot: File,
  ): TrailValidationManifestContext {
    // Extract each reachable manifest's (id -> non-blank exempt reason). The pure merge with
    // precedence rules lives in [assembleExemptTargets] so it can be unit-tested without disk IO.
    fun exemptionOf(loaded: LoadedTrailblazeTrailmapManifest): Pair<String, String>? =
      loaded.manifest.trailValidation?.exempt?.takeIf { it.isNotBlank() }?.let { loaded.manifest.id to it }

    val scopedIds = scopedTrailmaps.mapNotNull { it.fileName?.toString() }.toSet()
    val workspaceExemptions = scopedTrailmaps.mapNotNull { dir ->
      val manifestFile = dir.resolve(TrailblazeConfigPaths.TRAILMAP_MANIFEST_FILENAME).toFile()
      if (!manifestFile.isFile) return@mapNotNull null
      runCatching { TrailblazeTrailmapManifestLoader.load(manifestFile) }
        .getOrNull()?.let(::exemptionOf)
    }
    // Classpath-bundled trailmap manifests (framework-bundled targets, plus any additional targets a
    // consumer ships on the classpath). Discovery failure is non-fatal — workspace exemptions still
    // apply — but log it so a manifest-loading regression is visible rather than silently dropping a
    // bundled target's exemption (or shrinking the known-manifest set).
    val classpathManifests =
      runCatching { TrailblazeTrailmapManifestLoader.discoverAndLoadFromClasspath() }
        .onFailure { e ->
          Console.error(
            "trailblaze check: classpath trailmap discovery failed while building the validation " +
              "context (continuing with workspace + transitional exemptions and workspace-only " +
              "known manifests; classpath-bundled exemptions and manifest ids are unavailable): " +
              (e.message ?: e::class.simpleName),
          )
        }
        .getOrDefault(emptyList())
    val classpathExemptions = classpathManifests.mapNotNull(::exemptionOf)
    val classpathIds = classpathManifests.map { it.manifest.id }.toSet()

    return TrailValidationManifestContext(
      exemptTargets = assembleExemptTargets(
        transitional = TRANSITIONAL_EXEMPT_TARGETS,
        workspaceExemptions = workspaceExemptions,
        classpathExemptions = classpathExemptions,
        workspaceIds = scopedIds,
      ),
      knownManifestTargets = listAllWorkspaceTrailmapIds(workspaceRoot) + classpathIds,
    )
  }

  /**
   * Every workspace trailmap id (the name of each `<configDir>/trailmaps/<id>/` directory that
   * carries a `trailmap.yaml`), independent of the current check scope. Used to build the
   * known-manifest set so an out-of-scope-but-real workspace target isn't mistaken for one that has
   * no manifest at all. A missing trailmaps dir or an I/O error yields an empty set — a degraded but
   * safe input (targets then read as no-manifest skips rather than crashing the phase).
   *
   * Visible for testing so the scope-independence (whole workspace, not just the checked trailmap) is
   * pinned without driving a full `check` run.
   */
  internal fun listAllWorkspaceTrailmapIds(workspaceRoot: File): Set<String> {
    val trailmapsDir = CliPathUtils.workspaceTrailmapsDir(workspaceRoot.toPath()).toFile()
    val dirs = trailmapsDir.listFiles { f ->
      f.isDirectory && File(f, TrailblazeConfigPaths.TRAILMAP_MANIFEST_FILENAME).isFile
    } ?: return emptySet()
    return dirs.map { it.name }.toSet()
  }

  /**
   * Every target id a trail in this workspace can resolve locally — the whole set the runtime
   * registers from the workspace, which is strictly wider than [listAllWorkspaceTrailmapIds]:
   *
   *  - the target id each `<configDir>/trailmaps/<id>/trailmap.yaml` registers — see
   *    [TrailTargetLint.manifestTargetNames], which is at most one name and is NOT always the
   *    directory name,
   *  - hand-authored `<configDir>/targets/<name>.yaml` and compiled `<configDir>/dist/targets/<name>.yaml`,
   *    which `AppTargetDiscovery` loads through the same workspace-layered resource source. Those
   *    are a documented way to declare a target WITHOUT a trailmap, so a set built from trailmaps
   *    alone would warn on a target that resolves perfectly at run time.
   *
   * Deliberately separate from [listAllWorkspaceTrailmapIds] rather than widening it: that one
   * answers "which trailmaps exist" for the recording validator's known-manifest set, and folding
   * non-trailmap ids into it would change that answer.
   *
   * Any failure degrades to what was collected so far — a smaller set can only produce an advisory
   * finding, never a wrong pass.
   */
  internal fun listAllWorkspaceTargetIds(workspaceRoot: File): Set<String> = buildSet {
    val trailmapsDir = CliPathUtils.workspaceTrailmapsDir(workspaceRoot.toPath()).toFile()
    trailmapsDir
      .listFiles { f -> f.isDirectory }
      .orEmpty()
      .forEach { dir ->
        val manifestFile = File(dir, TrailblazeConfigPaths.TRAILMAP_MANIFEST_FILENAME)
        if (!manifestFile.isFile) return@forEach
        val manifest = runCatching { TrailblazeTrailmapManifestLoader.load(manifestFile).manifest }
          .getOrNull()
        if (manifest == null) {
          // Unreadable manifest: the trailmap validators own that error. Count the directory name so
          // this gate doesn't stack a misleading "no trailmap registers this target" on top of it.
          add(dir.name)
        } else {
          addAll(TrailTargetLint.manifestTargetNames(manifest))
        }
      }

    val configDir = CliPathUtils.workspaceTrailmapsDir(workspaceRoot.toPath()).parent?.toFile()
    if (configDir != null && configDir.isDirectory) {
      runCatching {
        AppTargetYamlLoader.discoverConfigs(
          resourceSource = CompositeConfigResourceSource(
            sources = listOf(
              FilesystemConfigResourceSource(rootDir = configDir),
              FilesystemConfigResourceSource(
                rootDir = File(configDir, TrailblazeConfigPaths.WORKSPACE_DIST_SUBDIR),
              ),
            ),
          ),
        )
      }.getOrDefault(emptyList()).forEach { add(it.id) }
    }
  }

  /**
   * PURE. Merge the exemption sources into a single `target -> reason` map with two precedence rules:
   *  - A per-manifest exemption overrides the generic [transitional] reason for the same id.
   *  - Workspace-over-classpath: a classpath-bundled exemption is dropped when its id is a workspace
   *    trailmap ([workspaceIds]) — the workspace manifest's decision (exempt or NOT) is authoritative,
   *    so a local non-exempt shadow of a bundled target keeps its findings fatal rather than being
   *    silently downgraded by the bundled manifest's exemption.
   *
   * Visible for testing so the precedence rules are pinned without staging manifests on disk.
   */
  internal fun assembleExemptTargets(
    transitional: Map<String, String>,
    workspaceExemptions: List<Pair<String, String>>,
    classpathExemptions: List<Pair<String, String>>,
    workspaceIds: Set<String>,
  ): Map<String, String> {
    val exempt = LinkedHashMap<String, String>()
    exempt.putAll(transitional)
    workspaceExemptions.forEach { (id, reason) -> exempt[id] = reason }
    classpathExemptions.forEach { (id, reason) -> if (id !in workspaceIds) exempt[id] = reason }
    return exempt
  }

  internal fun runTypecheckPhase(workspaceRoot: File, trailmaps: List<Path>): Int {
    if (trailmaps.isEmpty()) {
      Console.log("trailblaze check: no trailmaps to type-check.")
      return EXIT_OK
    }

    // A trailmap may legitimately carry ANY mix of Kotlin (class-backed `.tool.yaml`) and
    // TypeScript tools — including zero TypeScript. `tsc` fails with TS18003 ("No
    // inputs were found") when pointed at a tools/ dir with no `.ts`/`.js` sources, so a
    // Kotlin-only trailmap (e.g. a class-backed library trailmap) would otherwise fail the
    // typecheck for having nothing to check. Partition those out and skip them — there is no
    // TypeScript to validate. Only trailmaps with at least one typecheckable source reach `tsc`.
    val (typecheckable, skipped) = trailmaps.partition { hasTypeScriptToolSources(it) }
    skipped.forEach { trailmap ->
      Console.log("── typecheck: ${trailmap.fileName} (no TypeScript tools — skipped) ────")
    }
    if (typecheckable.isEmpty()) {
      Console.log("trailblaze check: no trailmaps with TypeScript tools to type-check.")
      return EXIT_OK
    }

    // [WorkspaceTypeScriptSetup.setUp] writes its outputs relative to the directory that owns
    // the workspace's config dir (same convention `CompileCommand` follows — see
    // CompileCommand.generatorRoot): `<root>/trails` for the legacy layout, the workspace root
    // itself for the standalone `trailblaze-config/` layout. Handing it anything else would
    // emit `.trailblaze/sdk/` somewhere the trailmap tsconfigs don't reference.
    val trailsRoot = CliPathUtils.workspaceGeneratedArtifactsRoot(workspaceRoot.toPath())

    // Set up the workspace's SDK declaration bundle. Cheap idempotent no-ops if
    // the compile phase already ran. Setup failures are operational (filesystem /
    // resource issues), not user input — map to EXIT_OPERATIONAL_ERROR so shell
    // consumers can distinguish "your invocation was wrong" (USAGE) from "the
    // framework couldn't do its work" (OPERATIONAL).
    try {
      WorkspaceTypeScriptSetup.setUp(workspaceRoot = trailsRoot)
    } catch (e: Exception) {
      Console.error(
        "trailblaze check: TypeScript workspace setup failed: ${e.message ?: e.javaClass.simpleName}",
      )
      return EXIT_OPERATIONAL_ERROR
    }

    // The tsc payload is opt-in (NOT part of setUp): only the typecheck phase needs it,
    // and we don't want the compile phase paying the 6 MB extraction cost.
    val tscJs = try {
      WorkspaceTypeScriptSetup.extractTypecheck(workspaceRoot = trailsRoot)
    } catch (e: Exception) {
      Console.error(
        "trailblaze check: tsc extraction failed: ${e.message ?: e.javaClass.simpleName}",
      )
      return EXIT_OPERATIONAL_ERROR
    }
    if (tscJs == null) {
      Console.error(
        "trailblaze check: the framework JAR did not ship a bundled tsc payload. " +
          "If you're running a framework built from source, run `bun install` in " +
          "`sdks/typescript/` and rebuild — pre-built distributions always " +
          "ship tsc.",
      )
      return EXIT_OPERATIONAL_ERROR
    }

    val jsRuntime = resolveJsRuntime()
    if (jsRuntime == null) {
      Console.error(
        "trailblaze check: `bun` not found on PATH. Install bun and re-run — " +
          "see https://bun.sh/ for the one-line install. Trailblaze uses bun as " +
          "its sole JavaScript runtime (no Node fallback).",
      )
      return EXIT_USAGE
    }

    // Run tsc once per trailmap and aggregate exit codes. We do NOT short-circuit on the
    // first failure — CI cares about the full picture, and `tsc`'s per-file diagnostics
    // are independent across trailmaps anyway. Failure precedence: USAGE (missing tsconfig)
    // beats TYPE_ERROR (tsc found problems) — if any trailmap is missing its tsconfig the
    // process exits USAGE so the operator knows the compile phase didn't materialize it.
    // A final summary names every failed trailmap so the operator doesn't have to scan
    // the full log on `--all`.
    //
    // Trailmaps type-check in parallel; each one's output is captured and printed under its header
    // in trailmap order, so the log reads the same as a serial run.
    var sawTypeError = false
    var sawMissingTsconfig = false
    val failedTrailmaps = mutableListOf<String>()
    ParallelWork.map(
      items = typecheckable,
      onResult = { trailmap, run: TscRun? ->
        if (run == null) {
          Console.error(
            "trailblaze check: trailmap '${trailmap.fileName}' has no tools/tsconfig.json. " +
              "The compile phase should have emitted it — re-run `trailblaze check`.",
          )
          sawMissingTsconfig = true
          failedTrailmaps += trailmap.fileName.toString()
        } else {
          Console.log("── typecheck: ${trailmap.fileName} ────")
          if (run.output.isNotBlank()) Console.log(run.output.trimEnd())
          run.error?.let { Console.error(it) }
        }
        if (run != null && run.exit != 0) {
          // Normalize tsc's specific exit value (which drifted from `1` in 5.x to `2`
          // in 6.x for the same diagnostics) to a single [EXIT_TYPE_ERROR] so shell
          // consumers see a stable contract regardless of tsc version.
          sawTypeError = true
          failedTrailmaps += trailmap.fileName.toString()
        }
      },
    ) { trailmap ->
      val tsconfig = trailmap.resolve("tools").resolve("tsconfig.json")
      if (Files.isRegularFile(tsconfig)) runTsc(jsRuntime = jsRuntime, tscJs = tscJs, tsconfig = tsconfig) else null
    }
    if (failedTrailmaps.isNotEmpty() && typecheckable.size > 1) {
      // One-line summary on multi-trailmap runs so a CI consumer can grep the tail of the
      // log and see exactly which trailmaps failed. Single-trailmap runs skip the summary —
      // the per-trailmap header already named the failing trailmap.
      Console.error("trailblaze check: failed trailmaps: ${failedTrailmaps.joinToString(", ")}")
    }
    return when {
      sawMissingTsconfig -> EXIT_USAGE
      sawTypeError -> EXIT_TYPE_ERROR
      else -> EXIT_OK
    }
  }

  /**
   * True if [trailmapDir]'s `tools/` subtree contains at least one source the per-trailmap `tsc`
   * pass would actually type-check — a `.ts` or `.js` file that is not a `.test.ts`. This mirrors
   * the emitted tsconfig's include globs (`.ts` + `.js`) and its `.test.ts` exclude, so it returns
   * true exactly when `tsc` would find at least one input.
   *
   * A trailmap whose tools are entirely Kotlin (class-backed `.tool.yaml`) and/or YAML has no
   * TypeScript to validate; [runTypecheckPhase] skips it rather than handing `tsc` an empty input
   * set (which fails with TS18003, "No inputs were found in config file"). This is what lets a
   * trailmap carry any mix — or zero — TypeScript tools.
   */
  internal fun hasTypeScriptToolSources(trailmapDir: Path): Boolean {
    val toolsDir = trailmapDir.resolve("tools")
    if (!Files.isDirectory(toolsDir)) return false
    Files.walk(toolsDir).use { stream ->
      return stream.anyMatch { p ->
        if (!Files.isRegularFile(p)) return@anyMatch false
        val name = p.fileName.toString()
        (name.endsWith(".ts") || name.endsWith(".js")) && !name.endsWith(".test.ts")
      }
    }
  }

  /**
   * Resolve the list of trailmap directories the typecheck + test phases should run against.
   * Mirrors [CompileCommand]'s discovery shape — we don't reuse the project-config loader
   * here because the per-trailmap typecheck only cares about per-trailmap tsconfig presence, not
   * the full dependency closure (transitive deps surface through the per-trailmap tsconfig's
   * generated `client.d.ts` already).
   *
   * Returns `null` when the user gave an unresolvable input (an unknown trailmap name, or no
   * trailmap at the caller's cwd) — caller maps that to [TrailblazeExitCode.MISUSE.code].
   *
   * `trailmapId` / `typecheckAll` come from the dispatch decision in [decideTypecheckDispatch]
   * rather than the CLI fields directly so a `--all` invocation routes through the same
   * code path as a `forceAll` coercion.
   */
  internal fun resolveTrailmapsToCheck(
    workspaceRoot: File,
    callerCwd: Path,
    trailmapId: String?,
    typecheckAll: Boolean,
  ): List<Path>? {
    val trailmapsDir = CliPathUtils.workspaceTrailmapsDir(workspaceRoot.toPath()).toFile()
    if (!trailmapsDir.isDirectory) {
      Console.error(
        "trailblaze check: no trailmaps/ directory found at ${trailmapsDir.absolutePath}.",
      )
      return null
    }

    if (typecheckAll) {
      val trailmapDirs = trailmapsDir.listFiles { f ->
        f.isDirectory && File(f, TrailblazeConfigPaths.TRAILMAP_MANIFEST_FILENAME).isFile
      }
      // `File.listFiles` returns `null` on I/O errors (permission denied, dir
      // disappeared mid-walk). Treating null as "no trailmaps" would silently hide a real
      // filesystem problem — surface it as a usage error with a pointer to the dir.
      if (trailmapDirs == null) {
        Console.error(
          "trailblaze check: failed to list trailmaps at ${trailmapsDir.absolutePath} " +
            "(I/O or permission error).",
        )
        return null
      }
      return trailmapDirs.sortedBy { it.name }.map { it.toPath() }
    }

    if (trailmapId != null) {
      val target = File(trailmapsDir, trailmapId)
      if (!File(target, TrailblazeConfigPaths.TRAILMAP_MANIFEST_FILENAME).isFile) {
        Console.error(
          "trailblaze check: unknown trailmap '$trailmapId' — no trailmap.yaml at " +
            "${target.absolutePath}.",
        )
        return null
      }
      return listOf(target.toPath())
    }

    // No --all and no positional arg → walk up from cwd to find the enclosing trailmap.
    val trailmap = findEnclosingTrailmap(callerCwd, trailmapsDirAbs = trailmapsDir.canonicalFile.toPath())
    if (trailmap == null) {
      Console.error(
        "trailblaze check: no trailmap to type-check. Pass a trailmap id (e.g. `trailblaze " +
          "check wikipedia`) or --all, or run from inside a trailmap's directory tree.",
      )
      return null
    }
    return listOf(trailmap)
  }

  /**
   * Walk up from [startPath] looking for the nearest ancestor containing a `trailmap.yaml`
   * sibling, stopping at [trailmapsDirAbs] (we don't want to walk past `trailmaps/` into the
   * workspace root — only directories under `trailmaps/<id>/` are valid trailmap roots).
   *
   * Visible for testing.
   */
  internal fun findEnclosingTrailmap(startPath: Path, trailmapsDirAbs: Path): Path? {
    // Canonicalize both sides via `toRealPath()` so symlink-prefixed temp roots like
    // macOS's `/tmp -> /private/tmp` don't make the `parent == trailmapsDirAbs` comparison
    // miss its target. Falls back to `toAbsolutePath().normalize()` if the path doesn't
    // exist yet — important for unit tests that pass paths constructed by string-
    // concatenation under a temp dir that hasn't been written to.
    val canonicalTrailmapsDir = trailmapsDirAbs.canonicalize()
    val startDir = startPath.canonicalize()
    var current: Path? = if (Files.isRegularFile(startDir)) startDir.parent else startDir
    while (current != null) {
      // A "trailmap root" is a directory directly under `trailmaps/` (depth 1) that contains a
      // `trailmap.yaml` file. Detecting both conditions guards against the edge where a user
      // drops a stray `trailmap.yaml` somewhere unrelated under their workspace.
      val parentCanonical = current.parent?.canonicalize()
      if (Files.isRegularFile(current.resolve(TrailblazeConfigPaths.TRAILMAP_MANIFEST_FILENAME)) &&
        parentCanonical != null &&
        parentCanonical == canonicalTrailmapsDir
      ) {
        return current
      }
      if (current.canonicalize() == canonicalTrailmapsDir) return null
      current = current.parent
    }
    return null
  }

  /**
   * Canonicalize a path so it compares stably to other canonicalized paths. Uses
   * `toRealPath()` when the path exists (resolves symlinks like macOS's `/tmp ->
   * /private/tmp`); falls back to `toAbsolutePath().normalize()` otherwise so callers
   * can hand us paths constructed by string-concatenation under not-yet-materialized
   * directories.
   */
  private fun Path.canonicalize(): Path = try {
    this.toRealPath()
  } catch (_: java.io.IOException) {
    this.toAbsolutePath().normalize()
  }

  /**
   * Resolve the `bun` binary on PATH — Trailblaze's sole supported JavaScript
   * runtime. The framework's scripted-tool analyzer, esbuild pipeline (see
   * [xyz.block.trailblaze.scripting.LazyYamlScriptedToolRegistration]), and
   * per-trailmap test runner all route through bun, so requiring it
   * uniformly keeps the developer-experience contract simple: "install bun,
   * everything else just works."
   *
   * Returns `null` when bun is missing. PATH probing delegates to
   * [CliPathUtils.isCommandOnPath] for cross-platform behavior (`.exe`
   * resolution on Windows via `PATHEXT`).
   */
  internal fun resolveJsRuntime(): String? {
    for (candidate in JS_RUNTIME_PREFERENCE) {
      if (CliPathUtils.isCommandOnPath(candidate)) return candidate
    }
    return null
  }

  /** One trailmap's `tsc` run: its exit code, its captured output, and an error line to print, if any. */
  internal data class TscRun(val exit: Int, val output: String, val error: String? = null)

  /**
   * Spawn `<jsRuntime> <tscJs> --pretty --noEmit --project <tsconfig>` against [tsconfig].
   * `--pretty` keeps tsc's coloring; `--noEmit` is the standard "check only" flag that matches
   * what the IDE's language server does on save. We pass `--project` explicitly so tsc anchors its
   * include globs at the trailmap's `tools/` dir rather than the cwd. tsc itself exits `0` for
   * success and `1` for type errors, which propagate upstream as [EXIT_TYPE_ERROR].
   *
   * Captures to a temp file rather than inheriting the terminal: trailmaps type-check in parallel,
   * and [runTypecheckPhase] prints each one's output under its own header. Errors, including a
   * temp file that can't be created, come back as [TscRun.error] for the same reason, so one
   * trailmap's failure never aborts the others.
   */
  private fun runTsc(jsRuntime: String, tscJs: Path, tsconfig: Path): TscRun {
    val argv = listOf(
      jsRuntime,
      tscJs.toAbsolutePath().toString(),
      "--pretty",
      "--noEmit",
      "--project",
      tsconfig.toAbsolutePath().toString(),
    )
    val timeoutMs = resolveTscTimeoutMs()
    var outputFile: Path? = null
    return try {
      val capture = Files.createTempFile("trailblaze-tsc-", ".log").also { outputFile = it }
      val proc = ProcessBuilder(argv)
        .redirectErrorStream(true)
        // No `directory(...)` — `tsc --project <abs>` reads its include set from the
        // resolved tsconfig anchor, not the cwd.
        .redirectOutput(capture.toFile())
        .start()
      // Default cap is 5 minutes. tsc is usually well under 5 seconds even on cold
      // caches; a 5-minute ceiling catches pathological misconfigurations (infinite
      // include glob, runaway process) without ever interrupting a real type-check.
      // Override via [TIMEOUT_MS_ENV_VAR] when working with codebases that have known
      // pathological cyclic types — see [resolveTscTimeoutMs] for clamp behavior.
      if (proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
        TscRun(exit = proc.exitValue(), output = Files.readString(capture))
      } else {
        proc.destroyForcibly()
        proc.waitFor(10, TimeUnit.SECONDS)
        TscRun(
          exit = EXIT_TYPE_ERROR,
          output = Files.readString(capture),
          error = "trailblaze check: tsc did not finish within ${timeoutMs}ms — killed it. " +
            "Bump $TIMEOUT_MS_ENV_VAR if this is a known-slow codebase.",
        )
      }
    } catch (e: Exception) {
      TscRun(
        exit = EXIT_TYPE_ERROR,
        output = "",
        error = "trailblaze check: failed to run $jsRuntime tsc: ${e.message ?: e.javaClass.simpleName}",
      )
    } finally {
      outputFile?.let { runCatching { Files.deleteIfExists(it) } }
    }
  }

  /**
   * Resolve the per-trailmap tsc subprocess timeout in milliseconds.
   *
   * Reads [TIMEOUT_MS_ENV_VAR] once. A missing / unparseable value falls back to
   * [DEFAULT_TSC_TIMEOUT_MS] (5 minutes). The result is clamped to a 1-minute lower
   * bound so a fat-fingered `=0` or `=1` doesn't make `waitFor` return false
   * immediately and report every typecheck as a timeout — same defensive clamp the
   * Gradle install-task helpers in this repo use for an analogous env var.
   *
   * Logged once per command invocation (only when overridden) so a CI consumer can
   * trace which value was actually in effect when an unexpected timeout fires.
   */
  internal fun resolveTscTimeoutMs(): Long {
    val raw = System.getenv(TIMEOUT_MS_ENV_VAR) ?: return DEFAULT_TSC_TIMEOUT_MS
    val parsed = raw.toLongOrNull()
    if (parsed == null) {
      Console.error(
        "trailblaze check: $TIMEOUT_MS_ENV_VAR='$raw' is not a valid number of " +
          "milliseconds — using default ${DEFAULT_TSC_TIMEOUT_MS}ms.",
      )
      return DEFAULT_TSC_TIMEOUT_MS
    }
    val clamped = parsed.coerceAtLeast(MIN_TSC_TIMEOUT_MS)
    if (clamped != parsed) {
      Console.error(
        "trailblaze check: $TIMEOUT_MS_ENV_VAR=${parsed}ms is below the 1-minute " +
          "floor — clamped to ${clamped}ms.",
      )
    }
    return clamped
  }

  /**
   * Result of [resolveWorkspace]. Carries everything step 2 needs to dispatch the
   * inner typecheck phase without re-deriving from cwd.
   *
   * - [scopeTrailmapId] / [scopeTrailmapDir]: the explicit trailmap the user asked for (or that we
   *   resolved by enumeration), or null when no specific trailmap was scoped.
   * - [forceAll]: true when the resolver determined the typecheck should run against every
   *   trailmap — either because `--all` was passed, or because the caller cwd has no enclosing
   *   trailmap for the inner walk-up to find. Lifting this here keeps the call site readable
   *   (`checkAll || resolved.forceAll`) and puts the decision next to the rest of the
   *   workspace-shape logic.
   */
  internal data class WorkspaceResolution(
    val workspaceRoot: File,
    val scopeTrailmapId: String?,
    val scopeTrailmapDir: File?,
    val forceAll: Boolean,
  ) {
    init {
      // Forcing function: a scoped trailmap already implies "typecheck this one trailmap", while
      // `forceAll` implies workspace-wide. The combination is meaningless and would feed
      // [decideTypecheckDispatch] a state that produces an internally inconsistent
      // dispatch (trailmap-dir cwd with `typecheckAll = true`), which the typecheck phase's
      // pre-resolution then rejects as a usage error. Catch it at construction so the
      // invariant lives next to the data instead of leaking out as a confusing error.
      require(!(scopeTrailmapDir != null && forceAll)) {
        "WorkspaceResolution: scopeTrailmapDir and forceAll are mutually exclusive — got " +
          "scopeTrailmapDir=$scopeTrailmapDir, forceAll=$forceAll. A scoped trailmap already implies " +
          "per-trailmap typecheck; forceAll implies workspace-wide. Pick one."
      }
    }
  }

  /**
   * What step 2 actually hands to the typecheck phase: a cwd to root its walk-up against,
   * a trailmap-id (or null), and a typecheck-all flag. Pure data — exposed for unit tests
   * of [decideTypecheckDispatch].
   */
  internal data class TypecheckDispatch(
    val cwd: Path,
    val trailmapId: String?,
    val typecheckAll: Boolean,
  )

  /**
   * `internal` (rather than `private`, which the sibling [CompileCommand] uses for
   * its companion) so the migrated typecheck-helper tests in `CheckCommandTest`
   * can reach the exit-code constants, `validateTrailmapId`, `JS_RUNTIME_PREFERENCE`,
   * and the timeout-clamp invariants directly. If the typecheck phase ever leaves
   * `CheckCommand`, tighten this back to `private` and lift these onto whatever
   * object takes ownership of the phase.
   */
  internal companion object {
    /** Picocli OK. */
    const val EXIT_OK = 0

    /**
     * The shell command this scaffold pins into `scripts.postinstall`. Guarded with
     * `command -v` so `npm install` succeeds gracefully when the `trailblaze` binary
     * isn't on PATH — important for in-repo contributors who invoke the wrapper
     * (`./trailblaze` from the repo root) rather than a globally installed binary.
     * If the CLI IS on PATH the postinstall hydrates `.trailblaze/sdk/` + the per-
     * trailmap typed bindings the IDE indexes; if it isn't, npm prints a one-line
     * advisory instead of failing the install. Exact-match string-compared in
     * [scaffoldWorkspacePackageJson]: a hand-edit that diverges by even a character
     * triggers the "Tip:" hint, intentionally — the bootstrap loop only closes when
     * the file matches verbatim.
     */
    internal const val POSTINSTALL_HOOK: String =
      "command -v trailblaze >/dev/null 2>&1 && trailblaze check || " +
        "printf 'trailblaze CLI not on PATH; skipping IDE bootstrap.\\n'"

    /**
     * Fallback `name` field for the scaffolded package.json when the workspace
     * directory's basename can't yield a valid npm-style identifier (empty,
     * dot-prefixed, or — after sanitization — produces an empty string).
     */
    internal const val DEFAULT_WORKSPACE_NAME: String = "trailblaze-workspace"

    /**
     * Lower-case the workspace dir's basename and replace anything outside
     * `[a-z0-9_-]` with `-`. Falls back to [DEFAULT_WORKSPACE_NAME] for inputs that
     * are blank, dot-prefixed (a hidden dir is never a great npm name), sanitize
     * down to an empty string (`"!!!"` etc.), or that sanitize to a leading-`-`
     * name (`"@scope"` → `"-scope"`, which npm rejects — defeats the whole point of
     * the scaffold). Matches npm's "private package" naming surface — strict enough
     * to avoid `npm install` warnings, loose enough to round-trip common workspace
     * dir names verbatim.
     */
    internal fun sanitizeWorkspaceName(basename: String): String {
      if (basename.isBlank() || basename.startsWith(".")) return DEFAULT_WORKSPACE_NAME
      val sanitized = basename.lowercase().replace(Regex("[^a-z0-9_-]"), "-")
      // npm rejects names starting with `-` or `.` — `npm install` would fail loudly
      // on the very command we're scaffolding. Strip a leading run before the
      // ifBlank fallback. Trailing hyphens are fine (npm accepts them).
      val trimmed = sanitized.trimStart('-', '.')
      return trimmed.ifBlank { DEFAULT_WORKSPACE_NAME }
    }

    /**
     * Build the scaffold's literal file contents.
     *
     * Built via [buildJsonObject] rather than raw string interpolation because
     * [POSTINSTALL_HOOK] contains characters that need JSON-escaping (`\n` inside
     * the `printf` fallback). Interpolating into a triple-quoted template would
     * produce invalid JSON (the raw `\n` would be parsed as a newline character
     * by any consumer, dropping the literal backslash the shell needs).
     *
     * Trailing newline so a `cat` of the file under tooling that line-counts (most
     * editors, `wc -l`) reports the same row count humans see; matches the
     * convention every other file we emit follows.
     */
    internal fun packageJsonTemplate(workspaceRoot: File): String {
      val name = sanitizeWorkspaceName(workspaceRoot.name)
      val obj = buildJsonObject {
        put("name", name)
        put("private", true)
        putJsonObject("scripts") {
          put("postinstall", POSTINSTALL_HOOK)
        }
      }
      return JSON_FORMATTER.encodeToString(JsonObject.serializer(), obj) + "\n"
    }

    /**
     * `Json` configured to pretty-print with the 2-space indent used by the rest of
     * this codebase's emitted files. Single shared instance because [Json] is
     * thread-safe and the configuration never changes per call.
     */
    private val JSON_FORMATTER: Json = Json {
      prettyPrint = true
      prettyPrintIndent = "  "
    }

    /**
     * Scaffold `<workspaceRoot>/package.json` on first run. Four branches:
     *
     *  - **Absent** → write [packageJsonTemplate] and ask the developer to commit it.
     *    Write failures (permission denied, disk full, parent dir missing) log to
     *    stderr under the `trailblaze check:` prefix and return without aborting
     *    the rest of `check`. Once the file lands, every future clone is
     *    bootstrapped by a standard `npm install` (its `postinstall` re-runs
     *    `trailblaze check`, which re-populates `.trailblaze/sdk/` and the per-trailmap
     *    typed bindings the IDE indexes).
     *  - **Present (a regular file), postinstall == [POSTINSTALL_HOOK]** → silent
     *    no-op. The file is already wired the way we'd write it.
     *  - **Present (a regular file), anything else** → leave the file untouched,
     *    print a one-line hint. Once a package.json exists it belongs to the
     *    developer; we never overwrite or auto-edit it.
     *  - **Present but unparseable / not a regular file** → silent no-op. We
     *    deliberately don't surface the read or parse error: a malformed
     *    package.json (or a path collision where `package.json` is a directory)
     *    will be flagged the next time the developer runs `npm install` (or any
     *    other JS tool) with a much better diagnostic than we could produce here.
     *
     * Visible for testing via the [CheckCommand] companion entrypoint so the four
     * branches can be exercised without spinning up the full compile + typecheck
     * pipeline. Strictly non-fatal — write-side I/O failures log to stderr; read-
     * side failures (including parse errors and non-regular-file path collisions)
     * are silent on purpose.
     */
    internal fun scaffoldWorkspacePackageJson(workspaceRoot: File) {
      val pkgJson = File(workspaceRoot, "package.json")
      if (!pkgJson.exists()) {
        try {
          pkgJson.writeText(packageJsonTemplate(workspaceRoot))
        } catch (e: Exception) {
          Console.error(
            "trailblaze check: failed to scaffold ${pkgJson.absolutePath}: " +
              (e.message ?: e.javaClass.simpleName),
          )
          return
        }
        Console.info(
          "Wrote ${pkgJson.absolutePath} — review and commit so `bun install` " +
            "auto-bootstraps for future clones.",
        )
        return
      }
      // `exists()` is reflexively true for directories too — guard with `isFile`
      // so a `<workspaceRoot>/package.json` directory (filesystem corruption, a
      // weird mis-clone) doesn't fall through to `readText()` and throw. Bail
      // silently per the kdoc contract.
      if (!pkgJson.isFile) return
      val postinstall = try {
        val root = Json.parseToJsonElement(pkgJson.readText()).jsonObject
        val scripts = root["scripts"] as? JsonObject
        (scripts?.get("postinstall") as? JsonPrimitive)?.contentOrNull
      } catch (_: Exception) {
        // Unparseable / unexpected shape — treat as "developer's problem" and stay
        // quiet. See the kdoc above for why we don't surface read/parse errors.
        return
      }
      if (postinstall == POSTINSTALL_HOOK) return
      Console.info(
        "Tip: set `\"postinstall\": \"$POSTINSTALL_HOOK\"` in " +
          "${pkgJson.absolutePath} so `bun install` auto-bootstraps the IDE for " +
          "future clones.",
      )
    }


    /**
     * Type errors (or any tsc-side spawn failure). Maps to picocli convention `1`.
     * Matches tsc's own non-zero exit semantics so shell scripts that already check
     * `tsc && deploy` keep working when swapped to `trailblaze check && deploy`.
     */
    const val EXIT_TYPE_ERROR = 1

    /** Usage errors (missing workspace, unknown / invalid trailmap, missing runtime, missing tsconfig). */
    const val EXIT_USAGE = 2

    /**
     * Operational failures: framework JAR missing the bundled tsc payload, filesystem
     * I/O errors during workspace setup, etc. Distinct from [EXIT_TYPE_ERROR] (which
     * is for tsc-reported failures) and [EXIT_USAGE] (which is for caller-side
     * mistakes), so a CI consumer can route "user error" vs "framework broken" vs
     * "code is broken" to different alerts. Maps to `3` to avoid colliding with the
     * other two exit codes.
     */
    const val EXIT_OPERATIONAL_ERROR = 3

    /**
     * Central allow-list of targets exempted from failing the trail-recording validation gate, keyed
     * by `target:` value with a human-readable reason. This is now only for targets that HAVE a
     * validatable surface but whose exemption can't live in a `trailmap.yaml` — i.e. a synthetic
     * Kotlin-defined target with no manifest file to annotate.
     *
     * It used to also carry the manifest-LESS placeholder / package-id targets (`trailrunner`,
     * `xyz.block.trailblaze.examples.sampleapp`) and the no-`target:` case. Those are no longer
     * exemptions: a trail whose `target:` resolves to no reachable trailmap manifest is now a
     * first-class permanent skip ([TrailTscValidator.Report.skippedNoManifest]), classified
     * structurally by absence from the known-manifest set rather than by a hand-maintained list.
     * A target that has its own `trailmap.yaml` uses the durable, co-located
     * `trail_validation.exempt` there instead.
     *
     * What remains:
     *  - **`default`** — [xyz.block.trailblaze.model.TrailblazeHostAppTarget.DefaultTrailblazeHostAppTarget],
     *    the generic stand-in target. It's a Kotlin `data object` (no `trailmap.yaml`) with the minimal
     *    built-in tool surface, but several smoke / eval / cross-target trails set `target: default`
     *    while recording tools from other trailmaps (`openUrl`, `runIf`, app-specific launch tools),
     *    which its surface doesn't advertise. Those are surface-fidelity findings, reported but non-fatal.
     *
     * See docs/devlog/2026-07-01-trail-recording-type-validation.md.
     */
    internal val TRANSITIONAL_EXEMPT_TARGETS: Map<String, String> = mapOf(
      "default" to
        "Synthetic generic-stand-in target (DefaultTrailblazeHostAppTarget, no trailmap.yaml); " +
        "smoke/eval/cross-target trails record tools its minimal built-in surface doesn't advertise.",
    )

    /**
     * The sole JavaScript runtime Trailblaze runs against. A single-entry list
     * rather than a literal `"bun"` so future extension points (e.g. allowing
     * a vendored-in runtime, or splitting Windows/non-Windows binary names)
     * have a single place to grow. Note: there is intentionally NO `node`
     * fallback — Trailblaze's contract on every host (CI agents, binary
     * installs, local dev) is that bun is the only JS runtime required.
     */
    internal val JS_RUNTIME_PREFERENCE: List<String> = listOf("bun")

    /**
     * Default per-trailmap tsc subprocess timeout. 5 minutes is more than 50× the typical
     * tsc cold-start + check time on a small trailmap; the override exists for codebases
     * with known pathological types (deeply-recursive zod schemas, cyclic interfaces).
     */
    internal const val DEFAULT_TSC_TIMEOUT_MS: Long = 5L * 60L * 1000L

    /**
     * Lower clamp for [TIMEOUT_MS_ENV_VAR]. A value below this is forced up to one
     * minute so a fat-fingered `=0` doesn't cause every type-check to report as a
     * timeout instantly (mirroring the same clamp `InstallAuthorToolDepsTask` uses
     * for its `trailblazeInstallTimeoutMinutes` override).
     */
    internal const val MIN_TSC_TIMEOUT_MS: Long = 60L * 1000L

    /**
     * Env var that overrides [DEFAULT_TSC_TIMEOUT_MS] in milliseconds. Read once per
     * trailmap via [resolveTscTimeoutMs]; an unparseable or below-floor value falls back
     * to the default / clamp with a single line of stderr telemetry so the operator
     * knows the override didn't take effect.
     */
    internal const val TIMEOUT_MS_ENV_VAR: String = "TRAILBLAZE_TYPECHECK_TIMEOUT_MS"

    /**
     * Reject trailmap ids that aren't a single directory-name segment under `trailmaps/`. The
     * downstream `File(trailmapsDir, trailmapId)` would otherwise let an explicit `..` escape
     * the trailmaps tree — the `trailmap.yaml` existence guard happens to catch the common
     * case ("no trailmap.yaml at /etc/foo/trailmap.yaml"), but defense-in-depth (and a clearer
     * error message) is cheap. Returns the reason as a human-readable string, or null
     * when the id is well-formed.
     */
    internal fun validateTrailmapId(id: String): String? {
      if (id.isBlank()) return "trailmap id must not be blank"
      if (id.contains('/') || id.contains('\\')) return "trailmap id must not contain path separators"
      if (id == "." || id == ".." || id.split('/', '\\').any { it == ".." }) {
        return "trailmap id must not contain `..` segments"
      }
      // Absolute Unix path (`/etc/foo`) or Windows drive letter (`C:\…`).
      if (id.startsWith("/") || id.startsWith("\\") || (id.length >= 2 && id[1] == ':')) {
        return "trailmap id must be a single directory name under trailmaps/, not an absolute path"
      }
      return null
    }

    /**
     * Decide how to drive the typecheck phase for the given resolution + caller state.
     * Pure function; no I/O. The branches:
     *  - **Resolved a trailmap directory** (explicit trailmap-id, or enumeration found one):
     *    point cwd at the trailmap so the typecheck phase's no-arg walk-up latches onto it.
     *    `typecheckAll = false`.
     *  - **`--all` (explicit or coerced via [WorkspaceResolution.forceAll])**: point cwd
     *    at the workspace root, set `typecheckAll = true`.
     *  - **Otherwise** (no scope, no force): leave cwd as the caller's original cwd —
     *    the typecheck phase's walk-up will find whatever enclosing trailmap the cwd sits in.
     *    `typecheckAll = false`.
     */
    internal fun decideTypecheckDispatch(
      resolved: WorkspaceResolution,
      callerCwd: Path,
      checkAll: Boolean,
    ): TypecheckDispatch {
      val typecheckAll = checkAll || resolved.forceAll
      val cwd = when {
        resolved.scopeTrailmapDir != null -> resolved.scopeTrailmapDir.toPath()
        typecheckAll -> resolved.workspaceRoot.toPath()
        else -> callerCwd
      }
      return TypecheckDispatch(
        cwd = cwd,
        trailmapId = resolved.scopeTrailmapId,
        typecheckAll = typecheckAll,
      )
    }
  }
}
