package xyz.block.trailblaze.logs.server

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.delete
import io.ktor.client.request.headers
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.engine.EmbeddedServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import xyz.block.trailblaze.config.McpServerConfig
import xyz.block.trailblaze.devices.TrailblazeDeviceId
import xyz.block.trailblaze.devices.TrailblazeDeviceInfo
import xyz.block.trailblaze.devices.TrailblazeDevicePlatform
import xyz.block.trailblaze.devices.TrailblazeDriverType
import xyz.block.trailblaze.logs.model.SessionId
import xyz.block.trailblaze.mcp.BoundDeviceRosterMember
import xyz.block.trailblaze.mcp.DisplacedSessionStillClosingException
import xyz.block.trailblaze.mcp.McpDeviceContext
import xyz.block.trailblaze.mcp.TrailblazeMcpBridge
import xyz.block.trailblaze.model.TrailblazeConfig
import xyz.block.trailblaze.model.TrailblazeHostAppTarget
import xyz.block.trailblaze.report.utils.LogsRepo
import xyz.block.trailblaze.scripting.subprocess.BunRuntimeDetector
import xyz.block.trailblaze.scripting.subprocess.LaunchedSubprocessRuntime
import xyz.block.trailblaze.scripting.subprocess.McpSubprocessRuntimeLauncher
import xyz.block.trailblaze.scripting.subprocess.NoBunRuntimeException
import xyz.block.trailblaze.toolcalls.SessionDeviceBindings
import xyz.block.trailblaze.toolcalls.TrailblazeToolRepo
import xyz.block.trailblaze.toolcalls.TrailblazeToolSet
import java.io.BufferedReader
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.milliseconds

/**
 * An MCP client that goes away without sending `DELETE` must not keep its session, and with it the
 * scripted-tool runtime the session's device bound: one `bun` subprocess per inline tool, for the
 * daemon's lifetime. Claude Code ends a session by dropping its connections, so the only sign it
 * left is the notification stream closing and never coming back.
 */
class TrailblazeMcpServerAbandonedSessionTest {

  companion object {
    // Below DEVICE_ALLOCATION_PORT_RANGE and the OS ephemeral range, clear of the other suites.
    private val portCounter = AtomicInteger(31500)
    private const val GRACE_MS = 300L

    /** The smallest stdio MCP server: no tools, and it exits when its stdin closes. */
    private val EMPTY_MCP_SERVER_JS = """
      let buffer = '';
      process.stdin.setEncoding('utf8');
      process.stdin.on('data', (chunk) => {
        buffer += chunk;
        let idx;
        while ((idx = buffer.indexOf('\n')) !== -1) {
          const line = buffer.slice(0, idx).trim();
          buffer = buffer.slice(idx + 1);
          if (!line) continue;
          const { id, method, params } = JSON.parse(line);
          const result = method === 'initialize'
            ? { protocolVersion: params.protocolVersion, capabilities: { tools: {} }, serverInfo: { name: 'empty', version: '0' } }
            : method === 'tools/list' ? { tools: [] } : undefined;
          if (id !== undefined && result) process.stdout.write(JSON.stringify({ jsonrpc: '2.0', id, result }) + '\n');
        }
      });
      process.stdin.on('end', () => process.exit(0));
    """.trimIndent()
  }

  @get:Rule
  val tempFolder = TemporaryFolder()

  private val port = portCounter.getAndAdd(2)
  private val url = "http://localhost:$port/mcp"
  private val http = HttpClient(CIO)
  private val device = TrailblazeDeviceId(
    instanceId = "ios-simulator",
    trailblazeDevicePlatform = TrailblazeDevicePlatform.IOS,
  )

  private val cancelledDevices = CopyOnWriteArrayList<TrailblazeDeviceId>()

  /** Recordings per device, answered for whichever device the caller bound, as the real bridge does. */
  private val recordings = ConcurrentHashMap<TrailblazeDeviceId, SessionId>()
  private val dissolvedRosters = CopyOnWriteArrayList<String>()

  /** Runs after each recording ends, with its device: another client acting while a close runs. */
  private var afterRecordingEnded: (TrailblazeDeviceId) -> Unit = {}
  private val bridge = object : TrailblazeMcpBridge by NoopBridge {
    override fun setBoundDeviceRoster(rosterId: String, members: List<BoundDeviceRosterMember>): SessionId? {
      if (members.isEmpty()) dissolvedRosters += rosterId
      return null
    }

    override fun getActiveSessionId(): SessionId? = McpDeviceContext.currentDeviceId.get()?.let { recordings[it] }

    override suspend fun endSession(): Boolean {
      McpDeviceContext.currentDeviceId.get()?.let { recordings.remove(it); afterRecordingEnded(it) }
      return true
    }

    override fun cancelAutomation(deviceId: TrailblazeDeviceId) {
      cancelledDevices += deviceId
    }
  }

  private val server by lazy {
    TrailblazeMcpServer(
      logsRepo = LogsRepo(logsDir = tempFolder.newFolder("logs"), watchFileSystem = false),
      mcpBridge = bridge,
      trailsDirProvider = { tempFolder.newFolder("trails") },
      targetTestAppProvider = { TrailblazeHostAppTarget.DefaultTrailblazeHostAppTarget },
      llmModelListsProvider = { emptySet() },
    ).also {
      it.abandonedSessionGraceMsForTest = GRACE_MS
      it.sseHeartbeatPeriodForTest = 50.milliseconds
    }
  }
  private var engine: EmbeddedServer<*, *>? = null
  private var launched: LaunchedSubprocessRuntime? = null

  @After
  fun tearDown() {
    http.close()
    engine?.stop(100, 500)
    launched?.sessions?.forEach { it.spawnedProcess.process.destroyForcibly() }
  }

  /** Spawns one real MCP subprocess the way a scripted tool's runtime does. */
  private suspend fun launchSubprocessRuntime(toolRepo: TrailblazeToolRepo): LaunchedSubprocessRuntime {
    assumeTrue(
      "bun must be on PATH to spawn a scripted-tool subprocess",
      try {
        BunRuntimeDetector.cached
        true
      } catch (_: NoBunRuntimeException) {
        false
      },
    )
    val script = tempFolder.newFile("empty-mcp-server.js").apply { writeText(EMPTY_MCP_SERVER_JS) }
    return McpSubprocessRuntimeLauncher.launchAll(
      mcpServers = listOf(McpServerConfig(script = script.absolutePath)),
      deviceInfo = TrailblazeDeviceInfo(
        trailblazeDeviceId = device,
        trailblazeDriverType = TrailblazeDriverType.IOS_AXE,
        widthPixels = 1170,
        heightPixels = 2532,
      ),
      config = TrailblazeConfig.DEFAULT,
      sessionId = SessionId("abandoned_session_test"),
      sessionLogDir = tempFolder.newFolder("session-logs"),
      toolRepo = toolRepo,
    ).also { launched = it }
  }

  private suspend fun rpc(sessionId: String?, method: String, params: String = "{}"): HttpResponse =
    http.post(url) {
      contentType(ContentType.Application.Json)
      headers {
        append("Accept", "application/json, text/event-stream")
        sessionId?.let { append("mcp-session-id", it) }
      }
      setBody("""{"jsonrpc":"2.0","id":1,"method":"$method","params":$params}""")
    }

  /**
   * Initializes a session, binds it to [device] and gives it a scripted-tool runtime, which owns a
   * real subprocess when [withSubprocess].
   */
  private suspend fun openSessionWithScriptedRuntime(withSubprocess: Boolean = false): String {
    engine = server.startStreamableHttpMcpServer(port = port, httpsPort = port + 1, wait = false)
    val initialize = rpc(
      sessionId = null,
      method = "initialize",
      params = """{"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"claude-code","version":"1"}}""",
    )
    val sessionId = assertNotNull(initialize.headers["mcp-session-id"])
    assertNotNull(server.sessionContextForTest(sessionId)).setAssociatedDevice(device)
    val toolRepo = TrailblazeToolRepo(TrailblazeToolSet.DynamicTrailblazeToolSet(name = "test", toolClasses = emptySet()))
    server.installSessionScriptToolRuntimeForTest(
      sessionId = sessionId,
      targetId = "sample",
      driverType = TrailblazeDriverType.IOS_AXE,
      toolRepo = toolRepo,
      runtime = if (withSubprocess) launchSubprocessRuntime(toolRepo) else null,
    )
    return sessionId
  }

  /** Opens a second session that takes [deviceId] the way auto-connect does, finding its recording running. */
  private suspend fun openSessionClaiming(deviceId: TrailblazeDeviceId): String {
    val initialize = rpc(
      sessionId = null,
      method = "initialize",
      params = """{"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"claude-code","version":"1"}}""",
    )
    val sessionId = assertNotNull(initialize.headers["mcp-session-id"])
    assertTrue(server.claimDeviceFromIdleHolder(deviceId, sessionId))
    assertNotNull(server.sessionContextForTest(sessionId)).setAssociatedDevice(deviceId)
    return sessionId
  }

  /**
   * Opens the session's notification stream on a raw socket, because an HTTP client may keep the
   * connection pooled instead of closing it, and waits for the server to register it.
   */
  private suspend fun openNotificationStream(sessionId: String): Socket {
    val context = assertNotNull(server.sessionContextForTest(sessionId))
    val socket = requestNotificationStream(sessionId).first
    withTimeout(10_000) { while (context.customSseNotificationSender == null) delay(10) }
    return socket
  }

  private fun requestNotificationStream(sessionId: String): Pair<Socket, BufferedReader> {
    val socket = Socket("localhost", port).apply { soTimeout = 10_000 }
    socket.getOutputStream().write(
      (
        "GET /mcp HTTP/1.1\r\nHost: localhost:$port\r\nAccept: text/event-stream\r\n" +
          "mcp-session-id: $sessionId\r\n\r\n"
        ).toByteArray(),
    )
    val reader = socket.getInputStream().bufferedReader()
    assertEquals("HTTP/1.1 200 OK", reader.readLine())
    return socket to reader
  }

  /** Closes the notification stream as an exiting client process does, and waits for the server to notice. */
  private suspend fun openAndDropNotificationStream(sessionId: String) {
    val context = assertNotNull(server.sessionContextForTest(sessionId))
    openNotificationStream(sessionId).close()
    withTimeout(10_000) { while (context.customSseNotificationSender != null) delay(10) }
  }

  private suspend fun awaitSessionGone(sessionId: String) = withTimeout(10_000) {
    while (server.sessionContextForTest(sessionId) != null) delay(50)
  }

  @Test
  fun `a session that stops using its scripted runtime keeps the session but frees its subprocess`() =
    runBlocking<Unit> {
      // A CLI client: never opens a notification stream, never sends DELETE.
      server.scriptToolRuntimeIdleMsForTest = GRACE_MS
      val sessionId = openSessionWithScriptedRuntime(withSubprocess = true)
      val subprocess = assertNotNull(launched).sessions.single().spawnedProcess.process

      assertTrue(subprocess.waitFor(10, TimeUnit.SECONDS), "an unused runtime's subprocess must exit")
      assertNull(server.sessionScriptToolRepoForTest(sessionId), "the unused runtime must be released")
      assertNotNull(server.sessionContextForTest(sessionId), "the session stays open for its next command")
    }

  @Test
  fun `a tool call that outlasts the idle limit counts as use, so its runtime is not released as it ends`() =
    runBlocking<Unit> {
      server.scriptToolRuntimeIdleMsForTest = 1_000L
      val sessionId = openSessionWithScriptedRuntime()

      server.asSessionToolCallForTest(sessionId) { delay(1_500L) }
      delay(200L)

      assertNotNull(server.sessionScriptToolRepoForTest(sessionId), "a runtime used until just now must stay")
    }

  @Test
  fun `a client that drops its notification stream and never returns loses its session and scripted runtime`() =
    runBlocking<Unit> {
      val sessionId = openSessionWithScriptedRuntime(withSubprocess = true)
      val subprocess = assertNotNull(launched).sessions.single().spawnedProcess.process

      openAndDropNotificationStream(sessionId)
      awaitSessionGone(sessionId)

      assertNull(server.sessionScriptToolRepoForTest(sessionId), "the scripted-tool runtime must be shut down")
      assertTrue(subprocess.waitFor(10, TimeUnit.SECONDS), "its subprocess must exit")
      assertEquals(listOf(device), cancelledDevices, "its device's automation must be cancelled")
      assertEquals(
        HttpStatusCode.NotFound,
        rpc(sessionId, "tools/list").status,
        "a client that does come back is told to re-initialize",
      )
    }

  @Test
  fun `a client that comes back after its session was reaped gets its device in a new session`() =
    runBlocking<Unit> {
      // A laptop that slept past the grace period: the client returns, finds its session gone,
      // and starts over as `trailblaze mcp` does, binding the same device again.
      val sessionId = openSessionWithScriptedRuntime()
      server.deviceClaimRegistry.claim(device, sessionId)
      openAndDropNotificationStream(sessionId)
      awaitSessionGone(sessionId)
      assertNull(server.deviceClaimRegistry.getClaim(device), "the reaped session must release its device")

      val initialize = rpc(
        sessionId = null,
        method = "initialize",
        params = """{"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"claude-code","version":"1"}}""",
      )
      val returned = assertNotNull(initialize.headers["mcp-session-id"])

      assertNull(
        server.deviceClaimRegistry.claim(device, returned),
        "the device is free, so taking it displaces no one",
      )
      assertEquals(HttpStatusCode.OK, rpc(returned, "tools/list").status)
      assertEquals(listOf(device), cancelledDevices, "only the reaped session's close touched the device")
    }

  @Test
  fun `a reaped session leaves alone a device another session has since claimed`() = runBlocking<Unit> {
    val sessionId = openSessionWithScriptedRuntime()
    // As auto-connect does: the device moves to a new session without the idle holder being ended.
    val claimant = openSessionClaiming(device)

    openAndDropNotificationStream(sessionId)
    awaitSessionGone(sessionId)

    assertEquals(emptyList(), cancelledDevices, "the new owner's automation must keep running")
    assertEquals(claimant, server.deviceClaimRegistry.getClaim(device)?.mcpSessionId)
  }

  @Test
  fun `a reaped session cleans a device taken explicitly by a session that once got it from an idle holder`() =
    runBlocking<Unit> {
      val sessionId = openSessionWithScriptedRuntime()
      val earlierClaimant = openSessionClaiming(device)
      server.deviceClaimRegistry.release(device, earlierClaimant)
      server.deviceClaimRegistry.claim(device, sessionId)
      // An explicit takeover by the same session: it ends the holder, so the holder's close ends its work.
      server.deviceClaimRegistry.claim(device, earlierClaimant)

      openAndDropNotificationStream(sessionId)
      awaitSessionGone(sessionId)

      assertEquals(listOf(device), cancelledDevices, "an earlier hand-off must not mark this claim as one")
    }

  @Test
  fun `a reaped cast ends and dissolves even when another session has since claimed a member`() =
    runBlocking<Unit> {
      val sessionId = openSessionWithScriptedRuntime()
      val context = assertNotNull(server.sessionContextForTest(sessionId))
      val companion = TrailblazeDeviceId(instanceId = "web-companion", trailblazeDevicePlatform = TrailblazeDevicePlatform.WEB)
      val shared = SessionId("cast_recording")
      // The session starts one recording across both members, as a cast does.
      context.noteRecordingsBeforeOwnToolCall()
      context.bindNamedDevice("companion", SessionDeviceBindings.BoundDevice(companion, trailblazeDeviceInfo = null, description = null, targetId = null))
      recordings[device] = shared
      recordings[companion] = shared
      context.noteRecordingsAfterOwnToolCall()
      openSessionClaiming(device)

      openAndDropNotificationStream(sessionId)
      awaitSessionGone(sessionId)

      // A cast is not handed over: its members' owners are not one session to hand it to.
      assertNull(recordings[companion], "the cast's recording ends with the session that started it")
      assertTrue(sessionId in dissolvedRosters)
      assertEquals(listOf(companion), cancelledDevices, "the claimed member's automation is the claimant's")
    }

  @Test
  fun `a reaped session does not hand over a recording its cast found running on another member`() =
    runBlocking<Unit> {
      val sessionId = openSessionWithScriptedRuntime()
      val context = assertNotNull(server.sessionContextForTest(sessionId))
      val companion = TrailblazeDeviceId(instanceId = "web-companion", trailblazeDevicePlatform = TrailblazeDevicePlatform.WEB)
      val external = SessionId("another_clients_recording")
      context.bindNamedDevice("companion", SessionDeviceBindings.BoundDevice(companion, trailblazeDeviceInfo = null, description = null, targetId = null))
      recordings[companion] = external
      context.noteRecordingsBeforeOwnToolCall()
      // The phone joins the companion's recording through the cast, so it has no found-running mark of its own.
      recordings[device] = external
      context.noteRecordingsAfterOwnToolCall()
      val claimant = openSessionClaiming(device)

      openAndDropNotificationStream(sessionId)
      awaitSessionGone(sessionId)
      http.delete(url) { headers { append("mcp-session-id", claimant) } }
      awaitSessionGone(claimant)

      assertEquals(external, recordings[device], "the recording is another client's, so neither close ends it")
    }

  @Test
  fun `a reaped session cleans a device whose claimant is itself closing`() = runBlocking<Unit> {
    val sessionId = openSessionWithScriptedRuntime()
    val context = assertNotNull(server.sessionContextForTest(sessionId))
    val recording = SessionId("reaped_session_recording")
    context.noteRecordingsBeforeOwnToolCall()
    recordings[device] = recording
    context.noteRecordingsAfterOwnToolCall()
    val claimant = openSessionClaiming(device)
    // The claimant's close has begun, so it may already be past this device and can take nothing over.
    assertTrue(server.markSessionClosing(claimant))

    openAndDropNotificationStream(sessionId)
    awaitSessionGone(sessionId)

    assertNull(recordings[device], "nobody else is left to end the recording")
    assertEquals(listOf(device), cancelledDevices)
  }

  @Test
  fun `a reaped cast whose members were all claimed still ends its recording`() = runBlocking<Unit> {
    val sessionId = openSessionWithScriptedRuntime()
    val context = assertNotNull(server.sessionContextForTest(sessionId))
    val companion = TrailblazeDeviceId(instanceId = "web-companion", trailblazeDevicePlatform = TrailblazeDevicePlatform.WEB)
    val shared = SessionId("cast_recording")
    context.noteRecordingsBeforeOwnToolCall()
    context.bindNamedDevice("companion", SessionDeviceBindings.BoundDevice(companion, trailblazeDeviceInfo = null, description = null, targetId = null))
    recordings[device] = shared
    recordings[companion] = shared
    context.noteRecordingsAfterOwnToolCall()
    openSessionClaiming(device)
    openSessionClaiming(companion)

    openAndDropNotificationStream(sessionId)
    awaitSessionGone(sessionId)

    assertNull(recordings[device], "the cast's recording ends with its session even with no member left to clean")
    assertEquals(emptyList(), cancelledDevices, "both members' automation is their claimants'")
  }

  @Test
  fun `ending a reaped cast's recording leaves one a claimant started meanwhile`() = runBlocking<Unit> {
    val sessionId = openSessionWithScriptedRuntime()
    val context = assertNotNull(server.sessionContextForTest(sessionId))
    val companion = TrailblazeDeviceId(instanceId = "web-companion", trailblazeDevicePlatform = TrailblazeDevicePlatform.WEB)
    val shared = SessionId("cast_recording")
    val claimants = SessionId("claimants_recording")
    context.noteRecordingsBeforeOwnToolCall()
    context.bindNamedDevice("companion", SessionDeviceBindings.BoundDevice(companion, trailblazeDeviceInfo = null, description = null, targetId = null))
    recordings[device] = shared
    recordings[companion] = shared
    context.noteRecordingsAfterOwnToolCall()
    openSessionClaiming(device)
    openSessionClaiming(companion)
    // Ending the cast's recording takes it off every member; the other member's claimant then starts its own.
    afterRecordingEnded = { ended ->
      afterRecordingEnded = {}
      recordings[if (ended == device) companion else device] = claimants
    }

    openAndDropNotificationStream(sessionId)
    awaitSessionGone(sessionId)

    assertEquals(listOf(claimants), recordings.values.toList(), "only the cast's own recording is the close's to end")
  }

  @Test
  fun `an idle claim for a session that has begun closing is refused`() = runBlocking<Unit> {
    val sessionId = openSessionWithScriptedRuntime()
    assertTrue(server.markSessionClosing(sessionId))

    assertFalse(server.claimDeviceFromIdleHolder(device, sessionId))
    assertNull(server.deviceClaimRegistry.getClaim(device), "no close is left to release it")
  }

  @Test
  fun `rolling back an idle claim ends the recording handed over with it`() = runBlocking<Unit> {
    val sessionId = openSessionWithScriptedRuntime()
    val context = assertNotNull(server.sessionContextForTest(sessionId))
    val recording = SessionId("reaped_session_recording")
    context.noteRecordingsBeforeOwnToolCall()
    recordings[device] = recording
    context.noteRecordingsAfterOwnToolCall()
    val claimant = openSessionClaiming(device)
    openAndDropNotificationStream(sessionId)
    awaitSessionGone(sessionId)

    // As auto-connect does when selecting the device fails after the claim.
    server.releaseIdleClaim(device, claimant)

    assertNull(recordings[device], "the claimant was its last owner, and is giving the device up")
    assertNull(server.deviceClaimRegistry.getClaim(device))
  }

  @Test
  fun `rolling back an idle claim hands the recording on to the session that has since claimed the device`() =
    runBlocking<Unit> {
      val sessionId = openSessionWithScriptedRuntime()
      val context = assertNotNull(server.sessionContextForTest(sessionId))
      val recording = SessionId("reaped_session_recording")
      context.noteRecordingsBeforeOwnToolCall()
      recordings[device] = recording
      context.noteRecordingsAfterOwnToolCall()
      val claimant = openSessionClaiming(device)
      openAndDropNotificationStream(sessionId)
      awaitSessionGone(sessionId)
      val nextClaimant = openSessionClaiming(device)

      server.releaseIdleClaim(device, claimant)

      assertEquals(recording, recordings[device], "the device and its recording are the next claimant's now")
      openAndDropNotificationStream(nextClaimant)
      awaitSessionGone(nextClaimant)
      assertNull(recordings[device], "the next claimant ends the recording it was handed when it closes")
    }

  @Test
  fun `rolling back an idle claim ends the recording once its next claimant has closed`() = runBlocking<Unit> {
    val sessionId = openSessionWithScriptedRuntime()
    val context = assertNotNull(server.sessionContextForTest(sessionId))
    val recording = SessionId("reaped_session_recording")
    context.noteRecordingsBeforeOwnToolCall()
    recordings[device] = recording
    context.noteRecordingsAfterOwnToolCall()
    val claimant = openSessionClaiming(device)
    openAndDropNotificationStream(sessionId)
    awaitSessionGone(sessionId)
    val nextClaimant = openSessionClaiming(device)
    openAndDropNotificationStream(nextClaimant)
    awaitSessionGone(nextClaimant)

    server.releaseIdleClaim(device, claimant)

    assertNull(recordings[device], "no open session is left to take the recording over")
  }

  @Test
  fun `a takeover's termination leaves a device auto-connect has since given another session`() = runBlocking<Unit> {
    val sessionId = openSessionWithScriptedRuntime()
    val context = assertNotNull(server.sessionContextForTest(sessionId))
    val recording = SessionId("terminated_session_recording")
    context.noteRecordingsBeforeOwnToolCall()
    recordings[device] = recording
    context.noteRecordingsAfterOwnToolCall()
    val claimant = openSessionClaiming(device)

    server.terminateSession(sessionId)

    assertEquals(emptyList(), cancelledDevices, "the device's automation is its claimant's now")
    assertEquals(recording, recordings[device])
    openAndDropNotificationStream(claimant)
    awaitSessionGone(claimant)
    assertNull(recordings[device], "the claimant took the recording over and ends it when it closes")
  }

  @Test
  fun `rolling back an idle claim leaves a recording that was not handed over`() = runBlocking<Unit> {
    val sessionId = openSessionWithScriptedRuntime()
    val context = assertNotNull(server.sessionContextForTest(sessionId))
    val recording = SessionId("live_holders_recording")
    context.noteRecordingsBeforeOwnToolCall()
    recordings[device] = recording
    context.noteRecordingsAfterOwnToolCall()
    val claimant = openSessionClaiming(device)

    server.releaseIdleClaim(device, claimant)

    assertEquals(recording, recordings[device], "its holder is still open and still owns it")
  }

  @Test
  fun `a reaped session hands the recording it started to the session that claimed its device`() =
    runBlocking<Unit> {
      val sessionId = openSessionWithScriptedRuntime()
      val context = assertNotNull(server.sessionContextForTest(sessionId))
      val recording = SessionId("reaped_session_recording")
      context.noteRecordingsBeforeOwnToolCall()
      recordings[device] = recording
      context.noteRecordingsAfterOwnToolCall()
      val claimant = openSessionClaiming(device)

      openAndDropNotificationStream(sessionId)
      awaitSessionGone(sessionId)
      assertEquals(recording, recordings[device], "the claimant is still using the recording")

      http.delete(url) { headers { append("mcp-session-id", claimant) } }
      awaitSessionGone(claimant)
      assertNull(recordings[device], "the claimant found it running, so only the handover makes ending it its job")
    }

  @Test
  fun `a handed-over recording still ends when the claimant has since switched to another device`() =
    runBlocking<Unit> {
      val sessionId = openSessionWithScriptedRuntime()
      val context = assertNotNull(server.sessionContextForTest(sessionId))
      val recording = SessionId("reaped_session_recording")
      context.noteRecordingsBeforeOwnToolCall()
      recordings[device] = recording
      context.noteRecordingsAfterOwnToolCall()
      val claimant = openSessionClaiming(device)
      // An unnamed switch moves the active device but keeps the claim on the old one.
      val web = TrailblazeDeviceId(instanceId = "web-browser", trailblazeDevicePlatform = TrailblazeDevicePlatform.WEB)
      assertNotNull(server.sessionContextForTest(claimant)).setAssociatedDevice(web)

      openAndDropNotificationStream(sessionId)
      awaitSessionGone(sessionId)

      http.delete(url) { headers { append("mcp-session-id", claimant) } }
      awaitSessionGone(claimant)
      assertNull(recordings[device], "the claimant still holds the device, so its close ends what was handed to it")
    }

  @Test
  fun `a client that drops its newer notification stream while an older one stays open keeps its session`() =
    runBlocking<Unit> {
      val sessionId = openSessionWithScriptedRuntime()
      val context = assertNotNull(server.sessionContextForTest(sessionId))
      openNotificationStream(sessionId).use {
        val olderSender = context.customSseNotificationSender
        val newer = openNotificationStream(sessionId)
        withTimeout(10_000) { while (context.customSseNotificationSender === olderSender) delay(10) }
        newer.close()
        withTimeout(10_000) { while (context.customSseNotificationSender != null) delay(10) }
        delay(GRACE_MS * 4)

        assertNotNull(server.sessionContextForTest(sessionId), "a client with a stream still open must keep its session")
      }
      awaitSessionGone(sessionId)
    }

  @Test
  fun `a client that sends a request after its notification stream drops keeps its session`() =
    runBlocking<Unit> {
      val sessionId = openSessionWithScriptedRuntime()

      openAndDropNotificationStream(sessionId)
      rpc(sessionId, "tools/list")
      delay(GRACE_MS * 4)

      assertNotNull(server.sessionContextForTest(sessionId), "a client still talking must keep its session")
      assertNotNull(server.sessionScriptToolRepoForTest(sessionId))
    }

  @Test
  fun `a client that never opens a notification stream keeps its session`() = runBlocking<Unit> {
    // The CLI reuses one session across commands and never opens the stream; it ends with DELETE.
    val sessionId = openSessionWithScriptedRuntime()

    delay(GRACE_MS * 4)

    assertNotNull(server.sessionContextForTest(sessionId))
    assertNotNull(server.sessionScriptToolRepoForTest(sessionId))
  }

  @Test
  fun `a client that reopens its notification stream before the old one is noticed dropping keeps its session`() =
    runBlocking<Unit> {
      val sessionId = openSessionWithScriptedRuntime()
      val context = assertNotNull(server.sessionContextForTest(sessionId))
      val oldStream = openNotificationStream(sessionId)
      val oldSender = context.customSseNotificationSender

      openNotificationStream(sessionId).use {
        withTimeout(10_000) { while (context.customSseNotificationSender === oldSender) delay(10) }
        oldStream.close()
        delay(GRACE_MS * 4)

        assertNotNull(server.sessionContextForTest(sessionId), "a client with an open stream must keep its session")
        assertNotNull(context.customSseNotificationSender, "the reopened stream must keep receiving notifications")
      }
    }

  @Test
  fun `a device takeover arriving while a close is in progress waits for it without tearing down again`() =
    runBlocking<Unit> {
      val sessionId = openSessionWithScriptedRuntime()
      val context = assertNotNull(server.sessionContextForTest(sessionId))
      val closedHookRuns = AtomicInteger()
      val teardownReached = CountDownLatch(1)
      val finishTeardown = CountDownLatch(1)
      context.onSessionClosed = {
        closedHookRuns.incrementAndGet()
        teardownReached.countDown()
        finishTeardown.await(10, TimeUnit.SECONDS)
      }
      // As a takeover does: it claims the device, then ends the session it took it from.
      server.deviceClaimRegistry.claim(device, "session-taking-over")
      val close = launch(Dispatchers.IO) {
        http.delete(url) { headers { append("mcp-session-id", sessionId) } }
      }
      assertTrue(teardownReached.await(10, TimeUnit.SECONDS), "the first close must reach its teardown")
      assertEquals(listOf(device), cancelledDevices, "a takeover's claim still leaves the old session's work for its close to end")

      val takeover = async(Dispatchers.IO) { server.terminateSession(sessionId) }
      delay(GRACE_MS)
      assertFalse(takeover.isCompleted, "a takeover must not use the device while its old session is still closing")

      finishTeardown.countDown()
      assertNull(withTimeout(10_000) { takeover.await() })
      close.join()
      assertEquals(1, closedHookRuns.get(), "only the first closer tears the session down")
      assertNull(server.sessionContextForTest(sessionId))
      assertEquals(listOf(device), cancelledDevices, "the takeover does not end it a second time")
    }

  @Test
  fun `a device takeover fails rather than proceeding when a close outlasts its wait`() = runBlocking<Unit> {
    val sessionId = openSessionWithScriptedRuntime()
    val context = assertNotNull(server.sessionContextForTest(sessionId))
    val teardownReached = CountDownLatch(1)
    val finishTeardown = CountDownLatch(1)
    context.onSessionClosed = {
      teardownReached.countDown()
      finishTeardown.await(10, TimeUnit.SECONDS)
    }
    server.terminateWaitForCloseMsForTest = GRACE_MS
    val close = launch(Dispatchers.IO) {
      http.delete(url) { headers { append("mcp-session-id", sessionId) } }
    }
    assertTrue(teardownReached.await(10, TimeUnit.SECONDS), "the first close must reach its teardown")

    assertFailsWith<DisplacedSessionStillClosingException> { server.terminateSession(sessionId) }

    finishTeardown.countDown()
    close.join()
  }

  @Test
  fun `a close cleans up its device without waiting for a runtime build in progress`() = runBlocking<Unit> {
    val sessionId = openSessionWithScriptedRuntime()
    // A build holds this across a bun launch, seconds in which a CLI's next trail can start on the device.
    val buildLock = server.sessionScriptToolRuntimeBuildLockForTest(sessionId)
    buildLock.lock()
    try {
      withTimeout(5_000) {
        withContext(Dispatchers.IO) { http.delete(url) { headers { append("mcp-session-id", sessionId) } } }
        awaitSessionGone(sessionId)
      }
      assertEquals(listOf(device), cancelledDevices)
    } finally {
      buildLock.unlock()
    }
  }

  @Test
  fun `a request still running when the stream drops holds off the close until it answers`() =
    runBlocking<Unit> {
      val sessionId = openSessionWithScriptedRuntime()
      val context = assertNotNull(server.sessionContextForTest(sessionId))
      // Stands in for a tool call admitted before the drop, on any dispatch path.
      context.inFlightRequests.incrementAndGet()

      openAndDropNotificationStream(sessionId)
      delay(GRACE_MS * 4)
      assertNotNull(server.sessionContextForTest(sessionId), "a running request must not lose its session")

      context.inFlightRequests.decrementAndGet()
      awaitSessionGone(sessionId)
    }

  @Test
  fun `a request arriving once a close is claimed is refused rather than run`() = runBlocking<Unit> {
    val sessionId = openSessionWithScriptedRuntime()
    val context = assertNotNull(server.sessionContextForTest(sessionId))
    assertTrue(server.markSessionClosing(sessionId))

    assertEquals(HttpStatusCode.NotFound, rpc(sessionId, "tools/list").status)
    assertEquals(0, context.inFlightRequests.get())
  }

  @Test
  fun `a notification stream opened once a close is claimed is refused rather than registered`() =
    runBlocking<Unit> {
      val sessionId = openSessionWithScriptedRuntime()
      val context = assertNotNull(server.sessionContextForTest(sessionId))
      assertTrue(server.markSessionClosing(sessionId))

      val (socket, reader) = requestNotificationStream(sessionId)
      socket.use {
        // The connection stays open for reuse, so the stream's end is the chunked body's last chunk.
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        withContext(Dispatchers.IO) {
          while (reader.readLine() != "0") assertTrue(System.nanoTime() < deadline, "the stream must end")
        }
      }

      assertNull(context.customSseNotificationSender, "a closing session must not take a new notification sender")
    }
}
