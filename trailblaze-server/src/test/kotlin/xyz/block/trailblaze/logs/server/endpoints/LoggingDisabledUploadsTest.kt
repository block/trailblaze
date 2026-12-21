package xyz.block.trailblaze.logs.server.endpoints

import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.server.testing.testApplication
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.Clock
import xyz.block.trailblaze.api.ViewHierarchyTreeNode
import xyz.block.trailblaze.logs.client.TrailblazeLog
import xyz.block.trailblaze.logs.client.TrailblazeLogServerClient
import xyz.block.trailblaze.logs.model.SessionId
import xyz.block.trailblaze.logs.server.ServerEndpoints.logsServerKtorEndpoints
import xyz.block.trailblaze.report.utils.LogsRepo

/**
 * A device keeps uploading whatever its run asked for, so a run with logging disabled relies on
 * the server to discard that session's uploads, while still answering them as accepted.
 */
class LoggingDisabledUploadsTest {

  @Test
  fun `protobuf socket drops uploads for a session with logging disabled`() =
    assertOnlyEnabledSessionPersists(useBinaryTransport = true)

  @Test
  fun `http routes drop uploads for a session with logging disabled`() =
    assertOnlyEnabledSessionPersists(useBinaryTransport = false)

  private fun assertOnlyEnabledSessionPersists(useBinaryTransport: Boolean) = testApplication {
    val logsDir = File.createTempFile("logging-disabled", "").apply {
      delete()
      mkdirs()
    }
    val logsRepo = LogsRepo(logsDir, watchFileSystem = false)
    application { logsServerKtorEndpoints(logsRepo) }
    val uploadClient = TrailblazeLogServerClient(
      httpClient = createClient { install(WebSockets) },
      baseUrl = "http://localhost",
      useBinaryTransport = useBinaryTransport,
    )
    val disabled = SessionId("no-logging-session")
    val enabled = SessionId("logging-session")
    logsRepo.disableLoggingFor(disabled)

    for (session in listOf(disabled, enabled)) {
      assertTrue(runBlocking { uploadClient.sendAgentLog(snapshotLog(session)) }, "agent log for $session")
      assertTrue(runBlocking { uploadClient.sendScreenshot("home.webp", session, byteArrayOf(1, 2, 3)) }, "screenshot for $session")
      assertTrue(runBlocking { uploadClient.sendTrace(session, "{\"trace\":true}") }, "trace for $session")
    }

    assertFalse(File(logsDir, disabled.value).exists(), "nothing may be written for $disabled")
    val enabledDir = File(logsDir, enabled.value)
    assertEquals(1, logsRepo.getLogsForSession(enabled).size)
    assertTrue(enabledDir.resolve("home.webp").isFile)
    assertTrue(enabledDir.resolve("trace.json").isFile)
    uploadClient.close()
  }

  private fun snapshotLog(session: SessionId) = TrailblazeLog.TrailblazeSnapshotLog(
    displayName = "home",
    screenshotFile = "home.webp",
    viewHierarchy = ViewHierarchyTreeNode(text = "Secret on screen"),
    deviceWidth = 1080,
    deviceHeight = 1920,
    session = session,
    timestamp = Clock.System.now(),
  )
}
