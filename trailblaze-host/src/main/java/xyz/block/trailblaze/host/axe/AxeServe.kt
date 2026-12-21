package xyz.block.trailblaze.host.axe

import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import xyz.block.trailblaze.util.Console

/**
 * One long-lived `axe serve` process for a simulator, answering screen reads one line at a time.
 *
 * A `describe-ui` run as its own process spends most of its time starting up and connecting to the
 * simulator before it reads anything; `serve` pays that once, so each read after the first costs
 * roughly half as much. That matters most to the settle after every action (two or more reads back
 * to back), and to every selector poll.
 *
 * Every failure is non-fatal: [request] returns null and the caller reads with a fresh `axe` process
 * instead. A read never waits for `serve` to start: the process starts in the background, and reads
 * fall back until its ready line has arrived, so a first read, a device connect, or a `serve` that
 * never gets ready costs what a read cost before `serve` existed. A reply is accepted only when it
 * answers the command just sent. A start that never gets ready, a reply that doesn't come, a process
 * that exits, and an error reply each count as a failure; [MAX_FAILURES] in a row, with no good reply
 * between them, turn serving off for this simulator for the life of the JVM, as does an `axe` that
 * rejects the arguments it is given.
 */
internal class AxeServeSession(
  private val label: String,
  private val startProcess: () -> Process,
  private val readyTimeoutMillis: Long = READY_TIMEOUT_MS,
  /** How long a read waits for a starting process's ready line; production reads never wait. */
  private val startWaitMillis: Long = 0,
) {

  private var process: Process? = null
  private var replies: LinkedBlockingQueue<String>? = null
  private var startedAtNanos = 0L
  private var ready = false

  /** Failures since the last good reply, across restarts. */
  private var failures = 0

  /** Set once serving can't work here; every later request falls back without trying. */
  @Volatile var disabled = false
    private set

  /**
   * Sends one command line and returns `axe`'s JSON reply line for it, or null when `serve` can't
   * answer within [timeoutMillis] (the caller should run the command on its own instead).
   */
  @Synchronized
  fun request(command: String, timeoutMillis: Long): String? {
    if (disabled) return null
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
    val (proc, queue) = ready(deadline) ?: return null
    val replyMillis = millisUntil(deadline)
    if (replyMillis <= 0) return null // ready in time, but none left to ask; the next request uses it
    // Anything still queued answers no request of ours: drop it, so this command's reply is the next line.
    while (true) {
      val stale = queue.poll() ?: break
      if (stale == END_OF_OUTPUT) return failed("exited before '$command'")
    }
    try {
      proc.outputStream.write("$command\n".toByteArray(Charsets.UTF_8))
      proc.outputStream.flush()
    } catch (e: IOException) {
      return failed("could not send '$command': ${e.message}")
    }
    val expected = command.substringBefore(' ')
    while (true) {
      val waitMillis = millisUntil(deadline)
      val reply = try {
        if (waitMillis <= 0) null else queue.poll(waitMillis, TimeUnit.MILLISECONDS)
      } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        return dropProcess("interrupted waiting for '$command'")
      }
      when {
        reply == null -> return failed("no reply to '$command' within ${replyMillis}ms")
        reply == END_OF_OUTPUT -> return failed("exited while answering '$command'")
        replyCommand(reply) == expected -> return reply
        else -> Console.log("[AxeServe] $label: ignoring a line that doesn't answer '$expected': ${reply.take(120)}")
      }
    }
  }

  /** Called after a good reply: the failures before it were transient. */
  @Synchronized
  fun onGoodReply() {
    failures = 0
  }

  /**
   * Called with an error reply's code: arguments `serve` rejects will be rejected every time, so
   * serving stops for good; anything else is a failure and restarts the process before the next request.
   */
  @Synchronized
  fun onErrorReply(code: String?, message: String?) {
    if (code == INVALID_ARGUMENTS) {
      disable("it rejected the command ($message)")
    } else {
      failed("error reply ${code ?: ""}: ${message ?: ""}")
    }
  }

  @Synchronized
  fun close() {
    process?.let(::destroy)
    process = null
    replies = null
    ready = false
  }

  /**
   * The running process once its ready line has arrived, or null for this read to fall back. Starts
   * one when there is none, and waits for its ready line only up to [startWaitMillis] (bounded by
   * [deadline]): the ready line usually arrives in time for the next read.
   */
  private fun ready(deadline: Long): Pair<Process, LinkedBlockingQueue<String>>? {
    val current = process
    val queue = replies
    if (current == null || queue == null) {
      start() ?: return null
      return ready(deadline)
    }
    if (ready) {
      if (current.isAlive) return current to queue
      failed("exited between reads")
      return null
    }
    val waitMillis = minOf(startWaitMillis, millisUntil(deadline))
    val line = try {
      if (waitMillis <= 0) queue.poll() else queue.poll(waitMillis, TimeUnit.MILLISECONDS)
    } catch (_: InterruptedException) {
      Thread.currentThread().interrupt()
      null
    }
    return when {
      line != null && line != END_OF_OUTPUT && isReadyLine(line) -> {
        ready = true
        Console.log("[AxeServe] $label: serving reads through one `axe serve` process")
        current to queue
      }
      line != null -> failed("no ready line (got ${if (line == END_OF_OUTPUT) "an exit" else line.take(200)})")
      TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAtNanos) >= readyTimeoutMillis ->
        failed("not ready ${readyTimeoutMillis}ms after it started")
      else -> null // still starting: this read falls back without waiting for it
    }
  }

  private fun start(): Process? {
    val proc = try {
      startProcess()
    } catch (e: Exception) {
      return failed("could not start: ${e.message}")
    }
    val queue = LinkedBlockingQueue<String>()
    thread(isDaemon = true, name = "axe-serve-out") {
      try {
        proc.inputStream.bufferedReader(Charsets.UTF_8).forEachLine { queue.put(it) }
      } catch (_: IOException) {
        // The process went away; the sentinel below tells the waiting request.
      }
      queue.put(END_OF_OUTPUT)
    }
    // Drained so a chatty stderr can never fill its pipe and stall the process.
    thread(isDaemon = true, name = "axe-serve-err") {
      try {
        proc.errorStream.bufferedReader(Charsets.UTF_8).forEachLine { }
      } catch (_: IOException) {
      }
    }
    process = proc
    replies = queue
    startedAtNanos = System.nanoTime()
    ready = false
    return proc
  }

  /** Counts a failure, drops the process, and turns serving off after [MAX_FAILURES] in a row. */
  private fun failed(reason: String): Nothing? {
    failures++
    if (failures >= MAX_FAILURES) {
      disable("it failed $failures times in a row, last: $reason")
      return null
    }
    return dropProcess(reason)
  }

  private fun dropProcess(reason: String): Nothing? {
    Console.log("[AxeServe] $label: $reason; reading with a new axe process this time")
    close()
    return null
  }

  private fun disable(reason: String) {
    Console.log("[AxeServe] $label: not serving reads because $reason; each read runs its own axe process")
    disabled = true
    close()
  }

  private fun millisUntil(deadline: Long): Long =
    TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()).coerceAtLeast(0)

  private fun destroy(proc: Process) {
    try {
      proc.outputStream.close()
    } catch (_: IOException) {
    }
    proc.destroyForcibly()
  }

  companion object {
    /** Sent by the reader thread when the process's output ends. */
    private const val END_OF_OUTPUT = "\u0000axe-serve-ended"
    private const val INVALID_ARGUMENTS = "invalidArguments"
    private const val READY_TIMEOUT_MS = 10_000L
    internal const val MAX_FAILURES = 3

    private val json = Json { ignoreUnknownKeys = true }

    internal fun isReadyLine(line: String): Boolean = try {
      val result = json.parseToJsonElement(line).jsonObject["data"]?.jsonObject?.get("result")?.jsonObject
      result?.get("ready")?.jsonPrimitive?.booleanOrNull == true
    } catch (_: Exception) {
      false
    }

    /** The `command` a reply line says it answers, or null for a line that isn't a reply. */
    internal fun replyCommand(line: String): String? = try {
      json.parseToJsonElement(line).jsonObject["command"]?.jsonPrimitive?.contentOrNull
    } catch (_: Exception) {
      null
    }
  }
}

/** The `axe serve` sessions, one per simulator for the life of the JVM. */
internal object AxeServe {

  private val sessions = ConcurrentHashMap<Pair<String, String>, AxeServeSession>()

  private val json = Json { ignoreUnknownKeys = true }

  init {
    Runtime.getRuntime().addShutdownHook(Thread({ sessions.values.forEach { it.close() } }, "axe-serve-shutdown"))
  }

  /**
   * The session for [udid] served by the axe at [bin]. Keyed by both, so a session one axe disabled
   * (an older axe with no `serve`, say) never stands in for the axe an install put in its place.
   */
  fun forSimulator(udid: String, bin: String, startProcess: () -> Process): AxeServeSession =
    sessions.computeIfAbsent(udid to bin) { AxeServeSession(label = udid, startProcess = startProcess) }

  /**
   * Reads the screen through [session] with the `describe-ui` arguments in [command], returning the
   * tree exactly as a `describe-ui` process prints it, or null when the caller should run that
   * process instead.
   */
  fun describeUi(session: AxeServeSession, command: String, timeoutMillis: Long): AxeCli.Result? {
    val reply = session.request(command, timeoutMillis) ?: return null
    val obj = try {
      json.parseToJsonElement(reply).jsonObject
    } catch (_: Exception) {
      session.onErrorReply(code = null, message = "unparseable reply ${reply.take(200)}")
      return null
    }
    if (obj["didError"]?.jsonPrimitive?.booleanOrNull != false) {
      val error = obj["error"] as? JsonObject
      session.onErrorReply(
        code = error?.get("code")?.jsonPrimitive?.contentOrNull,
        message = error?.get("message")?.jsonPrimitive?.contentOrNull,
      )
      return null
    }
    val tree = obj["data"]?.jsonObject?.get("result") ?: run {
      session.onErrorReply(code = null, message = "reply without a tree")
      return null
    }
    session.onGoodReply()
    return AxeCli.Result(exitCode = 0, stdout = tree.toString(), stderr = "")
  }
}
