import java.io.RandomAccessFile
import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl
import java.nio.channels.OverlappingFileLockException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.model.ObjectFactory
import org.gradle.api.tasks.IgnoreEmptyDirectories
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFiles
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

abstract class BundleFrameworkScriptedToolsTask @Inject constructor(objects: ObjectFactory) : DefaultTask() {
  @get:InputFiles
  @get:PathSensitive(PathSensitivity.RELATIVE)
  @get:IgnoreEmptyDirectories
  val inputSources: ConfigurableFileCollection = objects.fileCollection()

  @get:OutputFiles
  val outputBundles: ConfigurableFileCollection = objects.fileCollection()

  @get:InputFiles
  @get:PathSensitive(PathSensitivity.RELATIVE)
  @get:IgnoreEmptyDirectories
  val sdkSources: ConfigurableFileCollection = objects.fileCollection()

  @get:Internal
  abstract val sdkDir: DirectoryProperty

  /** The tools' descriptor YAMLs, tracked because a `.ts` no descriptor names gets a `.tooldefs.json`. */
  @get:InputFiles
  @get:PathSensitive(PathSensitivity.RELATIVE)
  @get:IgnoreEmptyDirectories
  val descriptorFiles: ConfigurableFileCollection = objects.fileCollection()

  @get:Optional
  @get:InputFile
  @get:PathSensitive(PathSensitivity.RELATIVE)
  abstract val toolDefsExtractor: RegularFileProperty

  @get:Optional
  @get:InputFile
  @get:PathSensitive(PathSensitivity.RELATIVE)
  abstract val scriptingSdkSrc: RegularFileProperty

  @get:Optional
  @get:InputFile
  @get:PathSensitive(PathSensitivity.RELATIVE)
  abstract val scriptingWrapperTemplate: RegularFileProperty

  /**
   * The framework trailmaps root. Every `<trailmap>/tools` under it is swept for stale bundles.
   *
   * A scripted tool's bundle must sit next to its `.ts`, because the runtime derives the bundle's
   * resource path from the descriptor's `script:` path — so a tool under `trailmaps/android/tools`
   * cannot be bundled into some other trailmap's directory, and each source is written back beside
   * itself rather than into one shared output dir. Held as the root rather than a list of tool
   * directories so that adding a trailmap cannot quietly leave its tools unbundled.
   */
  @get:Internal
  abstract val trailmapsRoot: DirectoryProperty

  @get:Internal
  abstract val temporaryWorkDir: DirectoryProperty

  @TaskAction
  fun bundle() {
    val sources = inputSources.files.sortedBy { it.name }
    val descriptorless = sources.filter { ScriptedToolDefsExtraction.isDescriptorless(it) }
    val expectedBundlesByDir = sources.groupBy({ it.parentFile }, { "${it.nameWithoutExtension}.bundle.js" })
    val expectedToolDefsByDir = descriptorless.groupBy({ it.parentFile }, { "${it.nameWithoutExtension}$TOOL_DEFS_SUFFIX" })
    // Swept per directory, not per source: a directory whose last `.ts` was deleted still has a
    // bundle to remove, and it has no sources left to find it from.
    val toolDirectories = trailmapsRoot.get().asFile.listFiles()
      .orEmpty()
      .map { File(it, "tools") }
      .filter { it.isDirectory }
    toolDirectories.forEach { toolsDir ->
      val expectedBundles = expectedBundlesByDir[toolsDir].orEmpty().toSet()
      toolsDir.listFiles { f -> f.isFile && f.name.endsWith(".bundle.js") && f.name !in expectedBundles }
        ?.forEach { stale ->
          logger.lifecycle("Removing stale framework tool bundle ${stale.name} (no matching source)")
          stale.delete()
        }
      val expectedToolDefs = expectedToolDefsByDir[toolsDir].orEmpty().toSet()
      toolsDir.listFiles { f -> f.isFile && f.name.endsWith(TOOL_DEFS_SUFFIX) && f.name !in expectedToolDefs }
        ?.forEach { stale ->
          logger.lifecycle("Removing stale framework tool definitions ${stale.name} (no descriptorless source)")
          stale.delete()
        }
    }
    if (sources.isEmpty()) {
      logger.lifecycle("No framework scripted tools to bundle.")
      return
    }

    if (sdkDir.isPresent) {
      ensureSdkNodeModules(
        sdk = sdkDir.get().asFile,
        logFile = temporaryWorkDir.get().asFile.resolve("install-sdk-node-modules.log"),
      )
    }

    sources.forEach { src ->
      val out = File(src.parentFile, "${src.nameWithoutExtension}.bundle.js")
      logger.lifecycle("Bundling ${src.name} -> ${out.name}")
      esbuildScriptedTool(
        source = src,
        outFile = out,
        toolsDir = src.parentFile,
        sdkSource = scriptingSdkSrc.orNull?.asFile,
        wrapperTemplate = scriptingWrapperTemplate.orNull?.asFile,
        tempDir = temporaryWorkDir.get().asFile,
      )
    }
    if (descriptorless.isNotEmpty()) writeToolDefs(descriptorless)
  }

  /** Writes `<tool>.tooldefs.json` beside each descriptor-less `.ts` (see [ScriptedToolDefsExtraction]). */
  private fun writeToolDefs(sources: List<File>) {
    val extractor = requireNotNull(toolDefsExtractor.orNull?.asFile) {
      "Tool-definition extractor not found — expected sdks/typescript/tools/extract-tool-defs.mjs."
    }
    val defsBySource = ScriptedToolDefsExtraction.extract(
      extractor = extractor,
      sdkDir = sdkDir.get().asFile,
      sources = sources,
      logFile = temporaryWorkDir.get().asFile.resolve("extract-tool-defs.stderr.log"),
    )
    // `extract` passes over a `.ts` with no typed export as a helper module. The framework's tool
    // dirs hold only tools, so here one means a tool the analyzer can't see, which would ship a
    // bundle nothing can reach.
    sources.firstOrNull { it !in defsBySource }?.let { src ->
      throw GradleException(
        "${src.name} has no `export const X = trailblaze.tool<I>(...)` and no descriptor YAML naming it, " +
          "so nothing declares a tool for it. Add the typed export, or a descriptor YAML.",
      )
    }
    defsBySource.forEach { (src, json) ->
      val out = File(src.parentFile, ScriptedToolDefsExtraction.fileNameFor(src.name))
      logger.lifecycle("Writing ${out.name}")
      out.writeText(json)
    }
  }

  companion object {
    const val TOOL_DEFS_SUFFIX = ScriptedToolDefsExtraction.SUFFIX
  }

  private fun ensureSdkNodeModules(sdk: File, logFile: File) {
    // build-logic's check, shared by every task installing into this `node_modules`.
    if (!shouldReinstallSdkNodeModules(sdk)) return
    val lockFile = File(sdk, "node_modules/.trailblaze-install.lock")
    lockFile.parentFile.mkdirs()
    RandomAccessFile(lockFile, "rw").channel.use { channel ->
      while (true) {
        val lock = try {
          channel.tryLock()
        } catch (_: OverlappingFileLockException) {
          null
        }
        if (lock != null) {
          lock.use {
            if (!shouldReinstallSdkNodeModules(sdk)) return
            installSdkNodeModules(sdk, logFile)
            return
          }
        }
        Thread.sleep(250)
      }
    }
  }

  private fun installSdkNodeModules(sdk: File, logFile: File) {
    val lockText = File(sdk, "bun.lock").let { if (it.exists()) it.readText() else "" }
    val installStamp = File(sdk, "node_modules/.trailblaze-install-lock")
    logFile.parentFile.mkdirs()
    logFile.writeText("")
    logger.lifecycle("Installing @trailblaze/scripting devDependencies (bun install --frozen-lockfile)")
    val installProc = try {
      ProcessBuilder("bun", "install", "--frozen-lockfile")
        .directory(sdk)
        .redirectErrorStream(true)
        .redirectOutput(ProcessBuilder.Redirect.appendTo(logFile))
        .start()
    } catch (e: java.io.IOException) {
      throw GradleException(
        "Could not launch `bun` to install @trailblaze/scripting devDependencies in $sdk. " +
          "Trailblaze is bun-only and `bun` is a hard build prerequisite — put it on PATH via " +
          "`source bin/activate-hermit` or install from https://bun.sh/. Cause: ${e.message}",
        e,
      )
    }
    if (!installProc.waitFor(15, TimeUnit.MINUTES)) {
      installProc.destroyForcibly()
      throw GradleException("`bun install --frozen-lockfile` timed out in $sdk. See ${logFile.absolutePath}.")
    }
    require(installProc.exitValue() == 0) {
      "`bun install --frozen-lockfile` failed (exit ${installProc.exitValue()}) in $sdk — " +
        "required to bundle framework scripted tools. Ensure `bun` is on PATH " +
        "(`source bin/activate-hermit`). See ${logFile.absolutePath}."
    }
    runCatching { installStamp.writeText(lockText) }
  }

  private fun synthesizeInProcessScriptedToolWrapper(
    userScriptFileName: String,
    templateFile: File,
  ): String {
    require(templateFile.isFile) { "Wrapper template not found at ${templateFile.absolutePath}" }
    val header = buildString {
      appendLine("// Synthetic entry generated by :trailblaze-common's framework scripted-tool bundler.")
      appendLine("// Imports every typed-tool export from `$userScriptFileName`, builds a `client` shim")
      appendLine("// over the host's `__trailblazeCall` binding, and registers each export on")
      appendLine("// `globalThis.__trailblazeTools[<exportName>]` so QuickJsToolHost.callTool can dispatch it.")
    }
    // The multi-export footer comes from the template too, not from a copy built here: the three
    // renderers of this wrapper cannot import each other, and copies that drift make a
    // Gradle-built and a `make-test-apk`-built APK register different tools from one source.
    val beginLine = "// __TRAILBLAZE_MULTI_EXPORT_REGISTRATION_BEGIN__\n"
    val endLine = "// __TRAILBLAZE_MULTI_EXPORT_REGISTRATION_END__\n"
    val templateText = templateFile.readText()
    val registration = templateText.substringAfter(beginLine).substringBefore(endLine)
    return templateText
      .substringBefore(beginLine)
      .replace("// __TRAILBLAZE_HEADER__\n", header)
      .replace("__TRAILBLAZE_IMPORT_SOURCE__", "./$userScriptFileName")
      .replace("// __TRAILBLAZE_PRELUDE__\n", "")
      .replace("// __TRAILBLAZE_REGISTRATION__\n", registration)
  }

  private fun esbuildScriptedTool(
    source: File,
    outFile: File,
    toolsDir: File,
    sdkSource: File?,
    wrapperTemplate: File?,
    tempDir: File,
  ) {
    requireNotNull(sdkSource) {
      "@trailblaze/scripting slim SDK entry not found at sdks/typescript/src/in-process.ts."
    }
    requireNotNull(wrapperTemplate) {
      "Scripted-tool wrapper template not found — expected sdks/typescript/tools/in-process-wrapper-template.mjs."
    }
    val esbuildBinary = sdkSource.parentFile.parentFile.resolve("node_modules/.bin/esbuild")
    require(esbuildBinary.isFile) { "esbuild not found at ${esbuildBinary.absolutePath}" }
    require(sdkSource.isFile) { "SDK source not found at ${sdkSource.absolutePath}" }
    val logFile = tempDir.resolve("bundle-${source.nameWithoutExtension}.log")
    logFile.parentFile.mkdirs()

    val wrapperFile = File(toolsDir, ".trailblaze-wrapper-${source.nameWithoutExtension}.ts")
    wrapperFile.writeText(synthesizeInProcessScriptedToolWrapper(source.name, wrapperTemplate))
    val stdioStubFile = tempDir.resolve("_ondevice-stdio-stub.ts").apply {
      parentFile.mkdirs()
      writeText(
        "/* GENERATED by :trailblaze-common bundler — esbuild --alias target for the " +
          "on-device QuickJS path. */\n" +
          "export class StdioServerTransport { " +
          "constructor() { throw new Error(\"StdioServerTransport unavailable on-device\"); } }\n",
      )
    }
    val argv = listOf(
      esbuildBinary.absolutePath,
      wrapperFile.absolutePath,
      "--bundle",
      "--platform=neutral",
      "--format=iife",
      "--target=es2020",
      "--main-fields=module,main",
      "--external:node:process",
      "--alias:@trailblaze/scripting=${sdkSource.absolutePath}",
      "--alias:@modelcontextprotocol/sdk/server/stdio.js=${stdioStubFile.absolutePath}",
      "--outfile=${outFile.absolutePath}",
    )
    try {
      val proc = ProcessBuilder(argv)
        .directory(toolsDir)
        .redirectErrorStream(true)
        .redirectOutput(ProcessBuilder.Redirect.to(logFile))
        .start()
      if (!proc.waitFor(2, TimeUnit.MINUTES)) {
        proc.destroyForcibly()
        throw GradleException("esbuild timed out for ${source.name}. See ${logFile.absolutePath}.")
      }
      if (proc.exitValue() != 0) {
        throw GradleException(
          "esbuild failed for ${source.name} (exit ${proc.exitValue()}). See ${logFile.absolutePath}.",
        )
      }
    } finally {
      wrapperFile.delete()
      stdioStubFile.delete()
    }
  }
}

plugins {
  alias(libs.plugins.android.library)
  alias(libs.plugins.kotlin.multiplatform)
  alias(libs.plugins.vanniktech.maven.publish)
  alias(libs.plugins.kotlin.serialization)
  alias(libs.plugins.dependency.guard)
  alias(libs.plugins.dagp)
  // Registers `generateDtoTs`/`verifyDtoTs` for BuiltInToolResultTsBindings — the TypeScript
  // result types for framework built-in tools, derived from their Kotlin @Serializable shapes.
  // See the `trailblazeDtoTsCodegen { ... }` block below.
  id("trailblaze.dto-ts-codegen")
}

trailblazeDtoTsCodegen {
  bindings.register("builtInToolResults") {
    mainClass.set("xyz.block.trailblaze.codegen.BuiltInToolResultTsBindingsKt")
    // Deferred via providers: the `kotlin {}` block (which registers the `jvm` target) is evaluated
    // after this extension block, so resolve the compilation lazily at execution time.
    codegenClasspath.from(
      provider { kotlin.targets.getByName("jvm").compilations.getByName("main").output.allOutputs },
      provider { kotlin.targets.getByName("jvm").compilations.getByName("main").runtimeDependencyFiles },
    )
    generatedTsFile.set(
      layout.projectDirectory.file("../sdks/typescript/src/generated/built-in-tool-results.ts"),
    )
  }
}

// Developer-time files that sit next to the framework scripted tools they belong to, and that
// nothing at runtime reads. Path globs, for the source-set `exclude` dialect.
val DEVELOPER_ONLY_RESOURCE_GLOBS = arrayOf("**/*.test.ts", "**/tsconfig.json")

android {
  namespace = "xyz.block.trailblaze.common"
  compileSdk = 36
  defaultConfig {
    minSdk = 26
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }
  // KMP commonMain/resources/ are not automatically included as Java resources on Android.
  // Explicitly add them so trails/config/tools/*.yaml files are bundled into the AAR/APK
  // and discoverable as Android assets from on-device instrumentation tests.
  sourceSets.getByName("main") {
    resources.srcDirs("src/commonMain/resources")
    assets.srcDirs("src/commonMain/resources")
    // ...but the framework scripted tools' developer-time files are not runtime config and must
    // not ride along: a `*.test.ts` fixture is read by `bun test` on a laptop, and `tsconfig.json`
    // only tells an editor where the SDK types are. Nothing at runtime opens either. These are
    // path globs (leading `**` works), and they cover the Java-resource copy — the tree is
    // registered twice, so filtering only the assets leaves a `trails/...` copy in every
    // consumer's APK.
    resources.exclude(*DEVELOPER_ONLY_RESOURCE_GLOBS)
  }
  // The asset merger ignores source-set excludes — it filters only on `ignoreAssetsPatterns`,
  // which matches file NAMES, not paths, and takes a `*` at ONE end only (`*test*` matches
  // nothing), so each name is spelled out. `+=` keeps AAPT's own defaults (`.*`, `*~`, ...).
  androidResources { ignoreAssetsPatterns += listOf("*.test.ts", "tsconfig.json") }
}

kotlin {
  compilerOptions {
    // Suppress Beta warning for expect/actual classes
    freeCompilerArgs.add("-Xexpect-actual-classes")
  }

  // Same opt-in gate as trailblaze-models: with the wasmJs target declared, KGP enables
  // compileCommonMainKotlinMetadata, so every commonMain file is compiler-enforced KMP-clean
  // instead of grep-screened. Off by default to keep local JVM/Android builds fast; CI's
  // hard-gated wasm step runs with -Ptrailblaze.wasm=true.
  if (findProperty("trailblaze.wasm")?.toString()?.toBoolean() != false) {
    @OptIn(ExperimentalWasmDsl::class)
    wasmJs {
      browser()
    }
  }

  androidTarget {
    publishLibraryVariants("release", "debug")
    compilerOptions {
      jvmTarget = JvmTarget.JVM_17
    }
  }

  jvm {
    compilerOptions {
      jvmTarget = JvmTarget.JVM_17
    }
  }

  // Apply the default hierarchy template explicitly
  applyDefaultHierarchyTemplate()

  sourceSets {
    // The same filter as the Android pipelines above, for the resources the JVM jar ships. The
    // CLI reads its bundled trailmaps out of that jar, so an unfiltered fixture is weight there
    // too.
    commonMain { resources.exclude(*DEVELOPER_ONLY_RESOURCE_GLOBS) }

    // KMP-capable dependencies only. JVM-only libraries (junit, gson, exp4j, the OkHttp
    // ktor engine, kotlin-reflect, jackson) are declared on jvmAndAndroid below — they were
    // never used from commonMain code, and declaring them here would block ever adding a
    // non-JVM target to this module.
    commonMain.dependencies {
      api(libs.kotlinx.datetime)
      api(libs.kotlinx.serialization.json)
      api(libs.coroutines)
      api(libs.kaml)
      api(libs.okio)
      api(libs.koog.agents.tools)
      api(libs.ktor.client.core)

      api(project(":trailblaze-models"))
      implementation(project(":trailblaze-ondevice-rpc-proto"))
      implementation(project(":trailblaze-tracing"))

      implementation(libs.koog.prompt.model)
      implementation(libs.kotlinx.serialization.core)
      implementation(libs.ktor.client.logging)
      implementation(libs.ktor.client.websockets)
      implementation(libs.ktor.http)
      implementation(libs.ktor.utils)
    }


    // Shared source set for JVM and Android (Maestro-dependent code)
    val jvmAndAndroid by creating {
      dependencies { api(project(":trailblaze-http")) }
      dependsOn(commonMain.get())
      dependencies {
        // Koog reasoning-loop core (AIAgent + custom strategy graph) for the KOOG_STRATEGY_GRAPH
        // agent. Lives here (not jvmMain) so the on-device Android runtime can run the same agent.
        // JVM-only transitive modules with no Android variant are excluded at the configuration
        // level below.
        implementation(libs.koog.agents)
        implementation(libs.koog.prompt.executor.clients)
        // OpenAiResponsesLlmClient builds Responses API params for OpenAI's GPT models.
        implementation(libs.koog.prompt.executor.openai)
        // Publishes the OpenTelemetry security floor to consumers of this artifact. Koog's
        // OpenTelemetry feature requests an older, vulnerable BOM, and the local override in
        // gradle/dependency-resolution.gradle.kts only applies inside this build.
        implementation(project.dependencies.platform(libs.opentelemetry.bom))
        // JVM-only libraries, homed with the code that uses them (rules/, GenericGsonJsonSerializer,
        // AssertMath, the reflective Koog agents, jackson-tolerant YAML paths). `api(libs.junit)`
        // keeps junit on downstream JVM/Android compile classpaths exactly as before.
        api(libs.junit)
        implementation(libs.exp4j)
        implementation(libs.gson)
        // ZXing core: the barcode/QR decoder behind `readBarcodeFromScreen`. Pure Java with no
        // transitive dependencies, so the same decode path runs on the JVM host and on-device.
        // Only the pixel-loading step is platform-split (see PngLuminanceSource).
        implementation(libs.zxing.core)
        implementation(libs.ktor.client.okhttp)
        implementation(libs.kotlin.reflect)
        runtimeOnly(libs.jackson.dataformat.yaml)
        runtimeOnly(libs.jackson.module.kotlin)
      }
    }

    val jvmAndAndroidTest by creating {
      dependsOn(commonTest.get())
      dependencies {
        implementation(libs.kotlin.test.junit4)
        implementation(libs.assertk)
      }
    }

    jvmMain {
      dependsOn(jvmAndAndroid)
      dependencies {
        // dadb: speaks the ADB wire protocol directly so AndroidHostAdbUtils can avoid
        // shelling out to the `adb` binary for shell/install/push/pull/forward operations.
        // Scoped to JVM-only — `AndroidHostAdbUtils` and the rest of the host-only ADB code
        // live under src/jvmMain, so on-device Android consumers do not need (and must not
        // pay for) this dep.
        implementation(libs.dadb)
        // ZXing's AWT glue, for the single class BufferedImageLuminanceSource. JVM-only by
        // construction: Android has no java.awt and loads screenshot pixels via BitmapFactory
        // instead. Its own transitives are excluded further down.
        implementation(libs.zxing.javase)
        // WebP both ways, through libwebp over JNI; the JDK has neither. Encoding goes through
        // WebpEncoder. Decoding is not optional: `ScreenshotScalingConfig.DEFAULT` encodes
        // screenshots as WebP, and without this reader on the classpath `ImageIO.read` returns null
        // for every screenshot a driver hands it. The reader registers through the ImageIO SPI, so
        // the read path stays plain `ImageIO.read` (see ScreenshotLuminanceSource.jvm.kt). Keep it
        // the only WebP plugin: the CLI JAR keeps one `META-INF/services` file per name, so a second
        // plugin's reader would be registered or dropped depending on classpath order.
        implementation(libs.webp.imageio)
        // ktor-server (JVM only): RpcRouteExt's `registerRpcHandler` is a Ktor server route
        // extension shared by the host-side modules that run the daemon's embedded server. Scoped
        // to jvmMain so the on-device Android build does not inherit a server framework.
        implementation(libs.ktor.server.core)
      }
    }

    jvmTest {
      dependsOn(jvmAndAndroidTest)
      dependencies {
        implementation(libs.kotlin.test.junit4)
        implementation(libs.assertk)
        // A real WebSocket server, so the device-to-host log upload client can be tested against
        // one instead of a stub: its contract is about frames and acks overlapping in flight, which
        // a fake transport cannot reproduce. JVM-test only — the Android unit test classpath (and
        // every consumer) must not inherit a server framework.
        implementation(libs.ktor.server.cio)
        implementation(libs.ktor.server.websockets)
        implementation(libs.ktor.client.mock)
        // HeldCertificate: a private CA and a server certificate it signs, for testing that the
        // default client trusts the OS CA bundle.
        implementation(libs.okhttp.tls)
      }
    }

    androidUnitTest {
      dependsOn(jvmAndAndroidTest)
    }

    androidMain {
      dependsOn(jvmAndAndroid)
      dependencies {
        // AndroidX Test and UiAutomator for on-device testing
        api(libs.androidx.test.monitor)
        api(libs.androidx.uiautomator)
      }
    }
  }
}

dependencies {
  constraints {
    add("jvmMainImplementation", libs.apache.httpclient) {
      because("Keep Koog's Ktor Apache engine on a patched client without adding it to excluded runtimes")
    }
  }

  val maestroVersion = libs.versions.maestro.get()

  // Maestro dependencies with non-transitive configuration for jvmAndAndroid
  // These are shared between JVM (host) and Android (on-device) builds
  add("jvmAndAndroidApi", "dev.mobile:maestro-orchestra-models:$maestroVersion") { isTransitive = false }
  add("jvmAndAndroidApi", "dev.mobile:maestro-client:$maestroVersion") { isTransitive = false }
  add("jvmAndAndroidApi", "dev.mobile:maestro-utils:$maestroVersion") { isTransitive = false }
  add("jvmAndAndroidImplementation", "dev.mobile:maestro-orchestra:$maestroVersion") { isTransitive = false }
}

// Koog pulls a fan of LLM-provider clients + a redis cache transitively. We only use the
// Anthropic/Google/OpenAI families (declared in the host/server runtime modules); the rest, plus
// the redis cache (Lettuce/Netty), are JVM-only and have no Android variant. Exclude them from the
// shared jvmAndAndroid config so the Android target can resolve koog-agents. Mirrors the excludes
// already applied in trailblaze-server / trailblaze-host.
configurations.named("jvmAndAndroidImplementation") {
  exclude(group = "ai.koog", module = "prompt-executor-bedrock-client")
  exclude(group = "ai.koog", module = "prompt-executor-dashscope-client")
  exclude(group = "ai.koog", module = "prompt-executor-deepseek-client")
  exclude(group = "ai.koog", module = "prompt-executor-mistralai-client")
  exclude(group = "ai.koog", module = "prompt-cache-redis")
}

// Strip ZXing's command-line runner (jcommander) and its optional extra ImageIO codecs
// (jai-imageio-core) from `zxing:javase`. Neither is reachable from the one class we use from it,
// and both would otherwise land on the runtime classpath of every host module.
configurations.named("jvmMainImplementation") {
  exclude(group = "com.beust", module = "jcommander")
  exclude(group = "com.github.jai-imageio", module = "jai-imageio-core")
}

dependencyGuard {
  configuration("jvmRuntimeClasspath") {
    modules = true
  }
}

// ImageIoProguardKeepRegressionTest reads the desktop ProGuard ruleset off disk. Declare it as an
// input so changing only the rules cannot leave jvmTest incorrectly UP-TO-DATE.
tasks.named<Test>("jvmTest") {
  inputs.file(layout.projectDirectory.file("../trailblaze-desktop/proguard-rules.pro"))
    .withPropertyName("desktopProguardRules")
    .withPathSensitivity(PathSensitivity.RELATIVE)
}

// --- Framework scripted-tool QuickJS bundles ---
// Pre-compiles every @trailblaze/scripting-based `.ts` tool in the framework `trailblaze` trailmap
// into a self-contained `.bundle.js` that QuickJsToolHost evaluates directly (host daemon +
// on-device). The committed `.bundle.js` is what the toolset-delivery path loads from the
// classpath / APK assets — see TrailblazeHostYamlRunner.registerToolsetScriptedToolBundles and
// AndroidTrailblazeRule.launchToolsetScriptedToolBundles. Generalized over the directory so new
// framework scripted tools are picked up without editing this build script.
//
// This is an IN-PROCESS bundler: it aliases `@trailblaze/scripting` to the SLIM in-process SDK
// profile (`sdks/typescript/src/in-process.ts` — no MCP, no ajv, no zod) so each per-tool bundle
// stays KB-scale, and synthesizes a registration wrapper (typed-tool exports don't self-register).
//
// The wrapper JS is no longer hand-built here: it renders from the ONE committed template,
// `sdks/typescript/tools/in-process-wrapper-template.mjs`, read off disk via `frameworkRoot`. The
// build-time `BundleAuthorToolsTask` (build-logic) reads the same file; the daemon-time
// `DaemonScriptedToolBundler` (:trailblaze-host) reads it from the classpath. That single template
// retired the old three-way SISTER-IMPL-TAG duplication — there's nothing left to keep in lockstep.
val frameworkRoot: File? = run {
  val marker = "sdks/typescript/package.json"
  var dir: File? = rootProject.projectDir
  while (dir != null) {
    if (File(dir, marker).isFile) return@run dir
    dir.listFiles()?.forEach { child ->
      if (child.isDirectory && File(child, marker).isFile) return@run child
    }
    dir = dir.parentFile
  }
  null
}

tasks.register<BundleFrameworkScriptedToolsTask>("bundleFrameworkScriptedTools") {
  group = "build"
  description = "Regenerates the QuickJS .bundle.js for every framework scripted tool (build artifact)."
  // Every framework trailmap's `tools/`, not a named list: a tool's name must carry its
  // trailmap's prefix (`android_…` lives in the `android` trailmap) and the runtime looks its
  // bundle up beside the `.ts` its descriptor points at, so a tool cannot be relocated under
  // `trailblaze/` to get itself bundled. Globbing means adding a trailmap cannot silently leave
  // its tools unbundled — which would fail at runtime as a missing tool, not at build time.
  val frameworkTrailmapsRoot =
    layout.projectDirectory.dir("src/commonMain/resources/trails/config/trailmaps")
  val frameworkToolSources = frameworkTrailmapsRoot.asFileTree.matching {
    include("*/tools/*.ts")
    exclude("**/*.d.ts", "**/*.test.ts", "**/.trailblaze-wrapper-*")
  }
  inputSources.from(frameworkToolSources)
  inputs.files(frameworkTrailmapsRoot.asFileTree.matching { include("*/lib/*.ts") })
  outputBundles.from(
    provider {
      frameworkToolSources.files.flatMap { source ->
        listOf(
          File(source.parentFile, "${source.nameWithoutExtension}.bundle.js"),
          File(source.parentFile, "${source.nameWithoutExtension}${BundleFrameworkScriptedToolsTask.TOOL_DEFS_SUFFIX}"),
        )
      }
    },
  )
  descriptorFiles.from(frameworkTrailmapsRoot.asFileTree.matching { include("*/tools/*.yaml") })
  trailmapsRoot.set(frameworkTrailmapsRoot)
  temporaryWorkDir.set(layout.buildDirectory.dir("tmp/framework-scripted-tools"))
  frameworkRoot?.let { root ->
    val sdkDirectory = File(root, "sdks/typescript")
    sdkDir.set(layout.dir(provider { sdkDirectory }))
    sdkSources.from(
      fileTree(File(sdkDirectory, "src")) {
        include("**/*.ts")
        exclude("**/*.test.ts", "**/*.d.ts")
      },
    )
    scriptingSdkSrc.set(layout.file(provider { File(sdkDirectory, "src/in-process.ts") }))
    toolDefsExtractor.set(layout.file(provider { File(sdkDirectory, "tools/extract-tool-defs.mjs") }))
    scriptingWrapperTemplate.set(
      layout.file(provider { File(sdkDirectory, "tools/in-process-wrapper-template.mjs") }),
    )
  }
}

// The framework scripted-tool `.bundle.js` files (under src/commonMain/resources/.../tools,
// gitignored) are build artifacts, not committed source. Wire `bundleFrameworkScriptedTools`
// ahead of every task that packages this module's commonMain resources so the bundles are
// present in the JVM jar and the Android APK/AAR (both Java resources AND assets — the
// on-device QuickJS launcher reads them via the AssetManager). Ordering-only dependsOn, and
// `matching {}.configureEach {}` tolerates a variant that lacks one of these task names.
val bundleFrameworkToolsTask = tasks.named("bundleFrameworkScriptedTools")
// Every task that consumes this module's commonMain resources must depend on the generator:
// the generated `.bundle.js` lives under `src/commonMain/resources` AND is a declared task
// output, so Gradle 8 hard-fails any consumer that reads it without a dependency edge
// ("uses this output of task … without declaring … a dependency"). That consumer set spans
// the KMP metadata/jvm/jvmTest `*ProcessResources` tasks, the Android resource/asset/JavaResource
// merges, the publish `*SourcesJar`s, and `preBuild` (root of every Android variant graph).
// Matched by name so new KMP/AGP variants are covered without re-enumerating; dependsOn is
// ordering-only so the broad reach is safe.
tasks.matching { t ->
  t.name.endsWith("ProcessResources") ||
    t.name == "preBuild" ||
    t.name.endsWith("SourcesJar") ||
    (t.name.startsWith("merge") &&
      (t.name.endsWith("Resources") || t.name.endsWith("Assets") || t.name.endsWith("JavaResource")))
}.configureEach { dependsOn(bundleFrameworkToolsTask) }

// The wasmJs target above exists ONLY as a compile-time KMP-cleanliness gate (it makes
// `compileCommonMainKotlinMetadata` run), so its publication is suppressed: nothing consumes a
// wasmJs variant of this module, and the release pipeline publishes with
// `-Ptrailblaze.wasm=true`, which would otherwise start shipping a new artifact variant to the
// Maven repository as a silent side effect of the lint gate. `:trailblaze-models` DOES publish
// its wasmJs variant — the report UI consumes it — which is the distinction here.
//
// Known residual: this disables the publish TASKS, so no wasmJs artifact is ever uploaded, but
// the root Gradle Module Metadata still advertises `wasmJs*Elements-published` variants whose
// `available-at` coordinate never receives an upload. KMP offers no first-class "declare a
// target but don't publish it" switch, so the task disable is the standard workaround and this
// dangling variant entry is its known cost. Harmless while no wasmJs consumer of this module
// exists — JVM and Android consumers never resolve those variants — revisit if one appears.
tasks.matching { it.name.startsWith("publish") && it.name.contains("WasmJs") }.configureEach {
  enabled = false
}
