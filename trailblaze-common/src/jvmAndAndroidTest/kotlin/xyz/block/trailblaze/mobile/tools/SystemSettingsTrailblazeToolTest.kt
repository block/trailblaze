package xyz.block.trailblaze.mobile.tools

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import xyz.block.trailblaze.devices.TrailblazeDeviceClassifier
import xyz.block.trailblaze.ios.tools.IosSimctl
import xyz.block.trailblaze.ios.tools.IosSimctlRunner
import xyz.block.trailblaze.mobile.tools.SystemSettingsTrailblazeTool.Appearance
import xyz.block.trailblaze.toolcalls.TrailblazeToolResult
import xyz.block.trailblaze.util.SimctlCommand
import xyz.block.trailblaze.yaml.TrailYamlItem
import xyz.block.trailblaze.yaml.createTrailblazeYaml

/**
 * What a `mobile_systemSettings` step means: every call returns the device's settings as they stand
 * after it; a call with no fields only reads; a set either ends with the device reading the new value
 * or fails with what the device said. A switch that exits non-zero, or a device that keeps reading
 * the old value, must never pass.
 */
class SystemSettingsTrailblazeToolTest {

  /** A simulator whose `ui appearance` answers come from [setResult] and [reads], in order. */
  private class FakeSimulator(
    private val setResult: SimctlCommand.Result = SimctlCommand.Result(0, "", ""),
    private val reads: List<SimctlCommand.Result>,
  ) : IosSimctlRunner {
    val commands = mutableListOf<String>()
    private var readIndex = 0

    override suspend fun simctl(
      args: List<String>,
      timeoutSeconds: Long,
      environment: Map<String, String>,
      stdin: String?,
      maxOutputBytes: Int?,
    ): SimctlCommand.Result {
      commands += args.joinToString(" ")
      return if (args.size == 4) setResult else reads[minOf(readIndex++, reads.lastIndex)]
    }

    override suspend fun host(command: List<String>, timeoutSeconds: Long): SimctlCommand.Result =
      error("mobile_systemSettings runs no host tools: $command")
  }

  private fun runOnIos(
    appearance: Appearance?,
    simulator: FakeSimulator,
    settleMs: Long = 0,
  ): TrailblazeToolResult = runBlocking {
    SystemSettingsTrailblazeTool(appearance).executeOnIos(IosSimctl(UDID, simulator), settleMs)
  }

  private fun decode(toolYaml: String): Any {
    val yaml = """
config: {}
trail:
  - step: recorded
    recording:
      ios:
$toolYaml
    """.trimIndent()
    return createTrailblazeYaml()
      .decodeTrail(yaml, deviceClassifiers = listOf(TrailblazeDeviceClassifier("ios")))
      .filterIsInstance<TrailYamlItem.PromptsTrailItem>().single()
      .promptSteps.single().recording!!.tools.single().trailblazeTool
  }

  @Test
  fun `a recorded set decodes, in any case`() {
    val tool = decode("        - mobile_systemSettings:\n            appearance: dark")
    assertEquals(SystemSettingsTrailblazeTool(Appearance.DARK), tool)
  }

  @Test
  fun `a recorded read with no fields decodes`() {
    assertEquals(SystemSettingsTrailblazeTool(), decode("        - mobile_systemSettings: {}"))
  }

  @Test
  fun `on iOS a call with no fields only reads, and returns the value`() {
    val simulator = FakeSimulator(reads = listOf(ok("dark\n")))

    val result = runOnIos(null, simulator)

    assertIs<TrailblazeToolResult.Success>(result)
    assertEquals(listOf("ui $UDID appearance"), simulator.commands)
    assertEquals(appearanceReadout("dark"), result.structuredContent)
    assertEquals("appearance: dark", result.message)
  }

  @Test
  fun `on iOS a read the tool cannot name is returned as the device printed it`() {
    val result = runOnIos(null, FakeSimulator(reads = listOf(ok("unsupported\n"))))

    assertIs<TrailblazeToolResult.Success>(result)
    assertEquals(appearanceReadout("unsupported"), result.structuredContent)
  }

  @Test
  fun `on iOS a read that fails or prints nothing fails the step instead of returning a value`() {
    listOf(
      SimctlCommand.Result(1, "", "Invalid device: FAKE") to "exited 1: Invalid device: FAKE",
      SimctlCommand.Result(-1, "", "", timedOut = true) to "timed out",
      ok("\n") to "printed nothing",
    ).forEach { (read, expected) ->
      val result = runOnIos(null, FakeSimulator(reads = listOf(read)))

      assertIs<TrailblazeToolResult.Error.ExceptionThrown>(result)
      assertContains(result.errorMessage, "could not read the simulator's appearance")
      assertContains(result.errorMessage, expected)
    }
  }

  @Test
  fun `on iOS it sets the appearance, passes once the simulator reads it back, and returns it`() {
    val simulator = FakeSimulator(reads = listOf(ok("dark\n")))

    val result = runOnIos(Appearance.DARK, simulator)

    assertIs<TrailblazeToolResult.Success>(result)
    assertEquals(listOf("ui $UDID appearance dark", "ui $UDID appearance"), simulator.commands)
    assertEquals(appearanceReadout("dark"), result.structuredContent)
  }

  @Test
  fun `on iOS it waits for a read-back that lags the switch`() {
    val simulator = FakeSimulator(reads = listOf(ok("light\n"), ok("light\n"), ok("dark\n")))

    val result = runOnIos(Appearance.DARK, simulator, settleMs = 5_000)

    assertIs<TrailblazeToolResult.Success>(result)
    assertEquals(4, simulator.commands.size)
  }

  @Test
  fun `on iOS a switch that exits non-zero fails the step with simctl's output`() {
    val simulator = FakeSimulator(
      setResult = SimctlCommand.Result(1, "", "Unable to set appearance: device is not booted"),
      reads = listOf(ok("light\n")),
    )

    val result = runOnIos(Appearance.DARK, simulator)

    assertIs<TrailblazeToolResult.Error.ExceptionThrown>(result)
    assertContains(result.errorMessage, "exited 1: Unable to set appearance: device is not booted")
    assertEquals(listOf("ui $UDID appearance dark"), simulator.commands)
  }

  @Test
  fun `on iOS a switch that succeeds but never takes effect fails the step`() {
    val result = runOnIos(Appearance.DARK, FakeSimulator(reads = listOf(ok("light\n"))))

    assertIs<TrailblazeToolResult.Error.ExceptionThrown>(result)
    assertContains(result.errorMessage, "still reads 'light'")
  }

  @Test
  fun `on iOS a read-back that itself fails is reported, not read as a value`() {
    val simulator = FakeSimulator(reads = listOf(SimctlCommand.Result(-1, "", "", timedOut = true)))

    val result = runOnIos(Appearance.LIGHT, simulator)

    assertIs<TrailblazeToolResult.Error.ExceptionThrown>(result)
    assertContains(result.errorMessage, "still reads 'timed out'")
  }

  @Test
  fun `on Android the switch is cmd uimode night yes or no`() {
    assertEquals("cmd uimode night yes", SystemSettingsTrailblazeTool.androidSetCommand(Appearance.DARK))
    assertEquals("cmd uimode night no", SystemSettingsTrailblazeTool.androidSetCommand(Appearance.LIGHT))
  }

  @Test
  fun `on Android only a plain yes or no reads as an appearance`() {
    assertEquals(Appearance.DARK, SystemSettingsTrailblazeTool.androidNightModeReading("Night mode: yes\n"))
    assertEquals(Appearance.LIGHT, SystemSettingsTrailblazeTool.androidNightModeReading("Night mode: no"))
    assertNull(SystemSettingsTrailblazeTool.androidNightModeReading("Night mode: auto"))
    assertNull(SystemSettingsTrailblazeTool.androidNightModeReading("Night mode: custom"))
    assertNull(SystemSettingsTrailblazeTool.androidNightModeReading("cmd: Can't find service: uimode"))
  }

  @Test
  fun `on Android the read-out names dark and light, and shows other night-mode readings as printed`() {
    assertEquals("dark", SystemSettingsTrailblazeTool.androidAppearanceValue("Night mode: yes\n"))
    assertEquals("light", SystemSettingsTrailblazeTool.androidAppearanceValue("Night mode: no"))
    assertEquals("auto", SystemSettingsTrailblazeTool.androidAppearanceValue("Night mode: auto"))
    assertEquals("custom", SystemSettingsTrailblazeTool.androidAppearanceValue("Night mode: custom"))
  }

  @Test
  fun `on Android output that is not a night-mode reading is no value, so a failed read never passes`() {
    assertNull(SystemSettingsTrailblazeTool.androidAppearanceValue(""))
    assertNull(SystemSettingsTrailblazeTool.androidAppearanceValue("cmd: Can't find service: uimode"))
    assertNull(SystemSettingsTrailblazeTool.androidAppearanceValue("Night mode:"))
  }

  /** A device shell that answers `cmd uimode night` from [reads], in order, and records every command. */
  private class FakeAndroidShell(
    private val reads: List<String>,
    private val setOutput: String = "Night mode: yes",
    private val failWith: Exception? = null,
  ) {
    val commands = mutableListOf<String>()
    private var readIndex = 0

    suspend fun run(command: String): String {
      commands += command
      failWith?.let { throw it }
      return if (command == SystemSettingsTrailblazeTool.ANDROID_READ_COMMAND) {
        reads[minOf(readIndex++, reads.lastIndex)]
      } else {
        setOutput
      }
    }
  }

  private fun runOnAndroid(
    appearance: Appearance?,
    shell: FakeAndroidShell,
    settleMs: Long = 0,
  ): TrailblazeToolResult = runBlocking {
    SystemSettingsTrailblazeTool(appearance).executeOnAndroid(shell::run, settleMs)
  }

  @Test
  fun `on Android a call with no fields only reads, and returns the value`() {
    val shell = FakeAndroidShell(reads = listOf("Night mode: yes\n"))

    val result = runOnAndroid(null, shell)

    assertIs<TrailblazeToolResult.Success>(result)
    assertEquals(listOf("cmd uimode night"), shell.commands)
    assertEquals(appearanceReadout("dark"), result.structuredContent)
  }

  @Test
  fun `on Android it sets the appearance, passes once the device reads it back, and returns it`() {
    val shell = FakeAndroidShell(reads = listOf("Night mode: no", "Night mode: yes"))

    val result = runOnAndroid(Appearance.DARK, shell, settleMs = 5_000)

    assertIs<TrailblazeToolResult.Success>(result)
    assertEquals(listOf("cmd uimode night yes", "cmd uimode night", "cmd uimode night"), shell.commands)
    assertEquals(appearanceReadout("dark"), result.structuredContent)
  }

  @Test
  fun `on Android a switch the device ignores fails the step with what it printed`() {
    val result = runOnAndroid(Appearance.DARK, FakeAndroidShell(reads = listOf("Night mode: no")))

    assertIs<TrailblazeToolResult.Error.ExceptionThrown>(result)
    assertContains(result.errorMessage, "still reads 'Night mode: no'")
  }

  @Test
  fun `on Android a read that is not a night-mode reading fails the step instead of returning a value`() {
    val result = runOnAndroid(null, FakeAndroidShell(reads = listOf("cmd: Can't find service: uimode")))

    assertIs<TrailblazeToolResult.Error.ExceptionThrown>(result)
    assertContains(result.errorMessage, "could not read the device's appearance")
    assertContains(result.errorMessage, "Can't find service: uimode")
  }

  @Test
  fun `on Android a shell that throws fails the step rather than crashing it`() {
    val shell = FakeAndroidShell(reads = listOf("Night mode: no"), failWith = IllegalStateException("device offline"))

    val result = runOnAndroid(Appearance.LIGHT, shell)

    assertIs<TrailblazeToolResult.Error.ExceptionThrown>(result)
    assertContains(result.errorMessage, "device offline")
  }

  private fun ok(stdout: String) = SimctlCommand.Result(0, stdout, "")

  private fun appearanceReadout(value: String) = buildJsonObject { put("appearance", JsonPrimitive(value)) }

  private companion object {
    const val UDID = "FAKE-SIMULATOR-UDID"
  }
}
