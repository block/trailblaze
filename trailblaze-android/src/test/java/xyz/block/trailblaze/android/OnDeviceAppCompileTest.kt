package xyz.block.trailblaze.android

import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What an on-device session start does to the device for the app it is about to drive: compile it
 * when its install left no ART artifacts, leave it alone when it has them, and never fail the run.
 */
class OnDeviceAppCompileTest {

  private val pkg = "com.example.app"
  private val dumpsys = listOf("dumpsys", "package", pkg)
  private val compile = listOf("pm", "compile", "-m", "verify", "-f", pkg)

  private val uncompiledDump = """
    Dexopt state:
      [com.example.app]
        path: /data/app/~~Ab12==/com.example.app-Cd34==/base.apk
          x86_64: [status=run-from-apk] [reason=unknown] [primary-abi]
            [location is error]
  """.trimIndent()

  private val compiledDump = """
    Dexopt state:
      [com.example.app]
        path: /data/app/~~Ab12==/com.example.app-Cd34==/base.apk
          x86_64: [status=verify] [reason=cmdline] [primary-abi]
            [location is /data/app/~~Ab12==/com.example.app-Cd34==/oat/x86_64/base.odex]
  """.trimIndent()

  private class FakeDevice(private var dump: String, private val compiledDump: String) {
    val calls = mutableListOf<List<String>>()

    suspend fun shell(args: List<String>, timeoutMs: Long): String? {
      calls += args
      return when (args.first()) {
        "dumpsys" -> dump
        "pm" -> "Success".also { dump = compiledDump }
        else -> error("unexpected command: $args")
      }
    }
  }

  @BeforeTest
  fun reset() = OnDeviceAppCompile.clearForTests()

  private fun run(appId: String?, device: FakeDevice): List<String> {
    val logs = mutableListOf<String>()
    OnDeviceAppCompile.ensureForSession(scope = "trail", appId = appId, log = { logs += it }, shell = device::shell)
    return logs
  }

  @Test
  fun anUncompiledAppIsCompiledWithAFilterADebuggableAppAccepts() {
    val device = FakeDevice(uncompiledDump, compiledDump)
    val logs = run(pkg, device)
    assertEquals(listOf(dumpsys, compile, dumpsys), device.calls)
    assertTrue(logs.single().contains("Compiled with 'verify'"), logs.toString())
  }

  @Test
  fun aCompiledAppCostsOneRead() {
    val device = FakeDevice(compiledDump, compiledDump)
    val logs = run(pkg, device)
    assertEquals(listOf(dumpsys), device.calls)
    assertTrue(logs.single().contains("already has compiled artifacts"), logs.toString())
  }

  @Test
  fun aFailingShellDoesNotFailTheSession() {
    val logs = mutableListOf<String>()
    OnDeviceAppCompile.ensureForSession(scope = "trail", appId = pkg, log = { logs += it }) { _, _ ->
      throw IllegalStateException("device went away")
    }
    assertTrue(logs.single().contains("dexopt check skipped"), logs.toString())
  }

  @Test
  fun noAppOrAnUnsafeAppIdNeverReachesTheShell() {
    val device = FakeDevice(uncompiledDump, compiledDump)
    assertEquals(emptyList(), run(null, device))
    val logs = run("com.safe; id", device)
    assertEquals(emptyList<List<String>>(), device.calls)
    assertTrue(logs.single().contains("refusing"), logs.toString())
  }

  @Test
  fun anAppIsCheckedOncePerProcessEvenWhenTheCompileDidNotTake() {
    val device = FakeDevice(uncompiledDump, uncompiledDump)
    run(pkg, device)
    val callsAfterFirstTest = device.calls.size
    assertEquals(emptyList(), run(pkg, device))
    assertEquals(callsAfterFirstTest, device.calls.size)
  }
}
