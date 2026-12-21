package xyz.block.trailblaze.host.axe

import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

/**
 * A screen read through `axe serve` must return the same tree a `describe-ui` process prints, and
 * any way `serve` can fail must leave the caller a fallback rather than a hung or failed read.
 */
class AxeServeTest {

  private val ready = """{"command":"serve","data":{"result":{"ready":true}},"didError":false}"""
  private val tree = """[{"type":"Application","AXLabel":"Settings","children":[]}]"""
  private val treeReply = """{"command":"describe-ui","data":{"result":$tree},"didError":false}"""

  /** A stand-in `axe serve`: prints [readyLine], then answers each command line with [answer]. */
  private class FakeServe(readyLine: String?, private val answer: (String) -> String?) : Process() {
    private val toServe = PipedInputStream()
    private val stdin = PipedOutputStream(toServe)
    private val fromServe = PipedOutputStream()
    private val stdout = PipedInputStream(fromServe, 1 shl 20)
    val commands = mutableListOf<String>()

    @Volatile private var alive = true

    init {
      thread(isDaemon = true) {
        if (readyLine != null) write(readyLine)
        try {
          toServe.bufferedReader().forEachLine { line ->
            commands += line
            answer(line)?.let(::write)
          }
        } catch (_: Exception) {
        }
      }
    }

    /** Prints [line] now, as `serve` would once it is ready. */
    fun say(line: String) = write(line)

    private fun write(line: String) {
      try {
        fromServe.write("$line\n".toByteArray())
        fromServe.flush()
      } catch (_: Exception) {
      }
    }

    fun exit() {
      alive = false
      fromServe.close()
    }

    override fun getOutputStream(): OutputStream = stdin
    override fun getInputStream(): InputStream = stdout
    override fun getErrorStream(): InputStream = InputStream.nullInputStream()
    override fun waitFor(): Int = 0
    override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = !alive
    override fun exitValue(): Int = 0
    override fun isAlive(): Boolean = alive
    override fun destroy() = exit()
    override fun destroyForcibly(): Process = also { exit() }
  }

  private class Starts(private val make: () -> FakeServe) {
    val started = mutableListOf<FakeServe>()
    fun start(): Process = make().also { started += it }
  }

  /** [startWaitMillis] lets a test's first read wait for the fake's ready line, as production reads never do. */
  private fun session(starts: Starts, readyTimeoutMillis: Long = 2_000, startWaitMillis: Long = 2_000) =
    AxeServeSession(
      label = "sim",
      startProcess = starts::start,
      readyTimeoutMillis = readyTimeoutMillis,
      startWaitMillis = startWaitMillis,
    )

  private fun errorReply(code: String) =
    """{"command":"describe-ui","data":{},"didError":true,"error":{"code":"$code","message":"gone"}}"""

  @Test
  fun `reads go through one serve process and return the tree describe-ui prints`() {
    val starts = Starts { FakeServe(ready) { treeReply } }
    val session = session(starts)

    val first = AxeServe.describeUi(session, "describe-ui", 2_000)
    val second = AxeServe.describeUi(session, "describe-ui", 2_000)

    assertEquals(AxeCli.Result(0, tree, ""), first)
    assertEquals(first, second)
    assertEquals(1, starts.started.size)
    assertEquals(listOf("describe-ui", "describe-ui"), starts.started.single().commands)
  }

  @Test
  fun `a reply that never comes falls back and the next read starts a new process`() {
    var answering = false
    val starts = Starts { FakeServe(ready) { if (answering) treeReply else null } }
    val session = session(starts)

    assertNull(AxeServe.describeUi(session, "describe-ui", 200))
    answering = true
    assertEquals(tree, AxeServe.describeUi(session, "describe-ui", 2_000)?.stdout)

    assertEquals(2, starts.started.size)
    assertFalse(starts.started.first().isAlive)
  }

  @Test
  fun `a process that exits mid-read falls back and is replaced`() {
    lateinit var dying: FakeServe
    var made = 0
    val starts = Starts {
      made++
      if (made == 1) FakeServe(ready) { dying.exit(); null }.also { dying = it } else FakeServe(ready) { treeReply }
    }
    val session = session(starts)

    assertNull(AxeServe.describeUi(session, "describe-ui", 2_000))
    assertEquals(tree, AxeServe.describeUi(session, "describe-ui", 2_000)?.stdout)
    assertEquals(2, starts.started.size)
  }

  @Test
  fun `an error reply falls back and restarts serve for the next read`() {
    var made = 0
    val starts = Starts {
      made++
      FakeServe(ready) {
        if (made == 1) """{"command":"describe-ui","data":{},"didError":true,"error":{"code":"simulatorUnavailable","message":"gone"}}""" else treeReply
      }
    }
    val session = session(starts)

    assertNull(AxeServe.describeUi(session, "describe-ui", 2_000))
    assertEquals(tree, AxeServe.describeUi(session, "describe-ui", 2_000)?.stdout)
    assertFalse(session.disabled)
  }

  @Test
  fun `arguments serve rejects turn serving off instead of failing every read`() {
    val starts = Starts {
      FakeServe(ready) {
        """{"command":"describe-ui","data":{},"didError":true,"error":{"code":"invalidArguments","message":"Unknown option"}}"""
      }
    }
    val session = session(starts)

    assertNull(AxeServe.describeUi(session, "describe-ui --new-flag", 2_000))
    assertNull(AxeServe.describeUi(session, "describe-ui --new-flag", 2_000))

    assertTrue(session.disabled)
    assertEquals(1, starts.started.single().commands.size)
  }

  @Test
  fun `an axe without serve stops being tried after a few starts`() {
    val starts = Starts { FakeServe(readyLine = """Error: Unknown subcommand 'serve'""") { null } }
    val session = session(starts)

    repeat(5) { assertNull(AxeServe.describeUi(session, "describe-ui", 2_000)) }

    assertTrue(session.disabled)
    assertEquals(3, starts.started.size)
  }

  @Test
  fun `starting serve comes out of the read's own timeout and a short one never turns serving off`() {
    val starts = Starts { FakeServe(readyLine = null) { treeReply } }
    val session = session(starts, readyTimeoutMillis = 5_000)

    val startedAt = System.currentTimeMillis()
    repeat(4) { assertNull(AxeServe.describeUi(session, "describe-ui", 200)) }

    assertTrue(System.currentTimeMillis() - startedAt < 4_000, "each read waited past its own 200ms")
    assertFalse(session.disabled)
  }

  @Test
  fun `a read never waits for serve to start, and a later read uses it once it is ready`() {
    val starts = Starts { FakeServe(readyLine = null) { treeReply } }
    val session = session(starts, startWaitMillis = 0)

    val startedAt = System.nanoTime()
    assertNull(AxeServe.describeUi(session, "describe-ui", 5_000))
    val firstMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
    assertTrue(firstMillis < 1_000, "the first read waited ${firstMillis}ms for serve to start")

    starts.started.single().say(ready)
    var later: AxeCli.Result? = null
    for (attempt in 1..50) {
      later = AxeServe.describeUi(session, "describe-ui", 5_000)
      if (later != null) break
      Thread.sleep(20) // the ready line reaches the session on the fake's own thread
    }
    assertEquals(tree, later?.stdout)
    assertEquals(1, starts.started.size)
  }

  @Test
  fun `a serve that never gets ready is turned off after a few starts`() {
    val starts = Starts { FakeServe(readyLine = null) { treeReply } }
    val session = session(starts, readyTimeoutMillis = 50, startWaitMillis = 0)

    repeat(10) {
      assertNull(AxeServe.describeUi(session, "describe-ui", 2_000))
      Thread.sleep(60)
    }

    assertTrue(session.disabled)
    assertEquals(AxeServeSession.MAX_FAILURES, starts.started.size)
  }

  @Test
  fun `a serve that is ready but never replies is turned off after a few reads`() {
    val starts = Starts { FakeServe(ready) { null } }
    val session = session(starts)

    repeat(6) { assertNull(AxeServe.describeUi(session, "describe-ui", 100)) }

    assertTrue(session.disabled)
    assertEquals(AxeServeSession.MAX_FAILURES, starts.started.size)
  }

  @Test
  fun `a line printed before the read is not taken as its reply`() {
    val stray = """{"didError":false,"data":{"result":[]}}"""
    val starts = Starts { FakeServe("$ready\n$stray") { treeReply } }
    val session = session(starts)

    assertEquals(tree, AxeServe.describeUi(session, "describe-ui", 2_000)?.stdout)
    assertEquals(tree, AxeServe.describeUi(session, "describe-ui", 2_000)?.stdout)
  }

  @Test
  fun `a line that answers another command is skipped while waiting for the reply`() {
    val other = """{"command":"tap","data":{},"didError":false}"""
    val starts = Starts { FakeServe(ready) { "warning: chatty\n$other\n$treeReply" } }
    val session = session(starts)

    assertEquals(tree, AxeServe.describeUi(session, "describe-ui", 2_000)?.stdout)
    assertEquals(tree, AxeServe.describeUi(session, "describe-ui", 2_000)?.stdout)
    assertEquals(1, starts.started.size)
  }

  @Test
  fun `error replies on every read turn serving off instead of restarting forever`() {
    val starts = Starts { FakeServe(ready) { errorReply("simulatorUnavailable") } }
    val session = session(starts)

    repeat(10) { assertNull(AxeServe.describeUi(session, "describe-ui", 2_000)) }

    assertTrue(session.disabled)
    assertEquals(AxeServeSession.MAX_FAILURES, starts.started.size)
  }

  @Test
  fun `a good reply between error replies keeps serving on`() {
    var replies = 0
    val starts = Starts { FakeServe(ready) { if (replies++ % 2 == 0) errorReply("simulatorUnavailable") else treeReply } }
    val session = session(starts)

    repeat(5) {
      assertNull(AxeServe.describeUi(session, "describe-ui", 2_000))
      assertEquals(tree, AxeServe.describeUi(session, "describe-ui", 2_000)?.stdout)
    }

    assertFalse(session.disabled)
  }

  @Test
  fun `a serve session belongs to one axe, so an installed axe never inherits the old one's`() {
    val start = { error("not started here") }
    val old = AxeServe.forSimulator("SIM-KEYED", "/opt/homebrew/bin/axe", start)

    assertTrue(old === AxeServe.forSimulator("SIM-KEYED", "/opt/homebrew/bin/axe", start))
    assertFalse(old === AxeServe.forSimulator("SIM-KEYED", "/home/.trailblaze/tools/axe/2.1.1/axe", start))
  }

  @Test
  fun `serve gets half the read's time, and never more than three seconds of it`() {
    assertEquals(3_000, AxeCli.serveBudgetMillis(10_000))
    assertEquals(500, AxeCli.serveBudgetMillis(1_000))
  }

  @Test
  fun `the serve command drops the binary and the udid serve already has`() {
    assertEquals(
      "describe-ui --include-web-content --web-content-grid-step 25",
      AxeCli.serveCommand(
        listOf("/opt/homebrew/bin/axe", "describe-ui", "--udid", "ABC", "--include-web-content", "--web-content-grid-step", "25"),
        udid = "ABC",
      ),
    )
  }
}
