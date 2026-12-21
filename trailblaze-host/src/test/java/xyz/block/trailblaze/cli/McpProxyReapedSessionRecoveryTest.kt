package xyz.block.trailblaze.cli

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The daemon closes a session whose client dropped its notification stream and did not come back
 * in time. A client that was only away (a laptop asleep, a network blip) must pick up where it
 * left off: its next call finds the session gone, and the proxy has to start a new one, bind the
 * same device and target again, and then run the call, once.
 */
class McpProxyReapedSessionRecoveryTest {

  @Test
  fun `a call on a session the daemon reaped starts a new session, rebinds the device and runs once`() {
    ReapingDaemonStub.start().use { daemon ->
      val proxy = McpProxy(
        port = daemon.port,
        retryIntervalMs = 10,
        maxRetryMs = 10_000,
        daemonProbeOverride = { DaemonProbe.REACHABLE },
      )
      proxy.forwardRequest(INITIALIZE) {}
      proxy.forwardRequest("""{"jsonrpc":"2.0","method":"notifications/initialized"}""") {}
      proxy.forwardRequest(toolCall(id = 2, name = "device", arguments = """{"action":"IOS","deviceId":"SIM-1"}""")) {}
      proxy.forwardRequest(toolCall(id = 3, name = "setSessionTargetForBoundDevice", arguments = """{"appTargetId":"sampleapp"}""")) {}
      val first = daemon.sessionsIssued.single()

      daemon.reap(first)
      val response = proxy.forwardRequest(toolCall(id = 4, name = "snapshot", arguments = "{}")) {}

      val second = daemon.sessionsIssued.last()
      assertEquals(2, daemon.sessionsIssued.size, "the proxy must start exactly one new session")
      assertTrue("ran snapshot on $second" in response.orEmpty(), "the call must run on the new session: $response")
      assertEquals(
        listOf("notifications/initialized", "device", "setSessionTargetForBoundDevice", "snapshot"),
        daemon.handled(second),
        "the new session must be bound to the same device and target before the call runs",
      )
      assertEquals(
        listOf("notifications/initialized", "device", "setSessionTargetForBoundDevice"),
        daemon.handled(first),
        "the reaped session refused the call, so it never ran there",
      )
      assertEquals(1, daemon.refused(first), "and it was refused once, not retried against the dead session")
    }
  }

  @Test
  fun `a session reaped before any device was bound is restarted without inventing a bind`() {
    ReapingDaemonStub.start().use { daemon ->
      val proxy = McpProxy(
        port = daemon.port,
        retryIntervalMs = 10,
        maxRetryMs = 10_000,
        daemonProbeOverride = { DaemonProbe.REACHABLE },
      )
      proxy.forwardRequest(INITIALIZE) {}
      proxy.forwardRequest("""{"jsonrpc":"2.0","method":"notifications/initialized"}""") {}
      daemon.reap(daemon.sessionsIssued.single())

      val response = proxy.forwardRequest("""{"jsonrpc":"2.0","id":5,"method":"tools/list","params":{}}""") {}

      val second = daemon.sessionsIssued.last()
      assertTrue("tools/list on $second" in response.orEmpty(), "the call must run on the new session: $response")
      assertEquals(listOf("notifications/initialized", "tools/list"), daemon.handled(second))
    }
  }

  private fun toolCall(id: Int, name: String, arguments: String) =
    """{"jsonrpc":"2.0","id":$id,"method":"tools/call","params":{"name":"$name","arguments":$arguments}}"""

  private companion object {
    const val INITIALIZE =
      """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"claude-code","version":"1"}}}"""
  }
}

/**
 * A daemon that issues a new session on every `initialize` and answers 404 for a session it has
 * [reap]ed, as the real daemon does once it closes an abandoned session. Records, per session,
 * what it handled (tool calls by tool name, everything else by method) and how often it refused.
 */
private class ReapingDaemonStub private constructor(private val server: HttpServer) : AutoCloseable {
  val port: Int get() = server.address.port
  val sessionsIssued = CopyOnWriteArrayList<String>()
  private val reaped = ConcurrentHashMap.newKeySet<String>()
  private val handledBySession = ConcurrentHashMap<String, CopyOnWriteArrayList<String>>()
  private val refusedBySession = ConcurrentHashMap<String, AtomicInteger>()

  fun reap(sessionId: String) {
    reaped += sessionId
  }

  fun handled(sessionId: String): List<String> = handledBySession[sessionId].orEmpty().toList()

  fun refused(sessionId: String): Int = refusedBySession[sessionId]?.get() ?: 0

  override fun close() = server.stop(0)

  private fun handle(exchange: HttpExchange) {
    val body = exchange.requestBody.bufferedReader().use { it.readText() }
    val root = Json.parseToJsonElement(body).jsonObject
    val method = root["method"]?.jsonPrimitive?.content.orEmpty()
    val id = root["id"]?.toString()
    val sessionId = exchange.requestHeaders.getFirst("mcp-session-id")

    if (sessionId != null && sessionId in reaped) {
      refusedBySession.getOrPut(sessionId) { AtomicInteger() }.incrementAndGet()
      respond(exchange, 404, """{"jsonrpc":"2.0","error":{"code":-32000,"message":"Session not found"}}""")
      return
    }
    if (method == "initialize") {
      val issued = "session-${sessionsIssued.size + 1}"
      sessionsIssued += issued
      exchange.responseHeaders.add("mcp-session-id", issued)
      respond(
        exchange,
        200,
        """{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":"2025-11-25","capabilities":{},"serverInfo":{"name":"reaping","version":"1"}}}""",
      )
      return
    }
    val session = checkNotNull(sessionId) { "$method arrived with no session" }
    val handledAs = if (method == "tools/call") {
      root["params"]!!.jsonObject["name"]!!.jsonPrimitive.content
    } else {
      method
    }
    handledBySession.getOrPut(session) { CopyOnWriteArrayList() } += handledAs
    if (id == null) {
      exchange.sendResponseHeaders(202, -1)
      exchange.close()
      return
    }
    val text = if (method == "tools/call") "ran $handledAs on $session" else "$method on $session"
    respond(exchange, 200, """{"jsonrpc":"2.0","id":$id,"result":{"content":[{"type":"text","text":"$text"}]}}""")
  }

  private fun respond(exchange: HttpExchange, status: Int, json: String) {
    val bytes = json.toByteArray()
    exchange.responseHeaders.add("Content-Type", "application/json")
    exchange.sendResponseHeaders(status, bytes.size.toLong())
    exchange.responseBody.use { it.write(bytes) }
  }

  companion object {
    fun start(): ReapingDaemonStub {
      val server = bind()
      server.executor = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "reaping-daemon-stub").apply { isDaemon = true }
      }
      val stub = ReapingDaemonStub(server)
      server.createContext("/ping") { exchange ->
        val bytes = "pong".toByteArray()
        exchange.sendResponseHeaders(200, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
      }
      server.createContext("/mcp") { exchange -> stub.handle(exchange) }
      server.start()
      return stub
    }

    private fun bind(): HttpServer {
      repeat(TestPorts.PORT_ATTEMPTS) {
        val port = TestPorts.CANDIDATE_PORT_RANGE.random()
        runCatching { HttpServer.create(InetSocketAddress("localhost", port), 0) }.getOrNull()?.let { return it }
      }
      error("could not bind any of ${TestPorts.PORT_ATTEMPTS} ports drawn from ${TestPorts.CANDIDATE_PORT_RANGE}")
    }
  }
}
