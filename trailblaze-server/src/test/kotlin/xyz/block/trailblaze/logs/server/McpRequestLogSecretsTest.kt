package xyz.block.trailblaze.logs.server

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.datetime.Clock
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import xyz.block.trailblaze.logs.client.TrailblazeJsonInstance
import xyz.block.trailblaze.logs.client.TrailblazeLog
import xyz.block.trailblaze.logs.model.SessionId
import xyz.block.trailblaze.logs.model.TraceId

/**
 * The MCP request log is written as a call arrives, before a `step`'s tools run and register what
 * they declare secret, so the request's `tools` YAML is masked from what its tools declare.
 */
class McpRequestLogSecretsTest {

  @Test
  fun `a step's ios_openApp arguments and environment are masked in the request log`() {
    val tools = """
      - ios_openApp:
          appId: com.example.app
          arguments:
            -sessionToken: $SESSION_TOKEN
          environment:
            APP_OUTPUT_DIR: $OUTPUT_DIR
    """.trimIndent()
    val args = buildJsonObject {
      put("objective", "Open the app signed in")
      put("tools", tools)
    }

    val logged = mcpRequestArgsForLog(args, SessionId("mcp-request-log-secrets"))
    val written = TrailblazeJsonInstance.encodeToString(
      TrailblazeLog.serializer(),
      TrailblazeLog.McpToolCallRequestLog(
        toolName = "step",
        toolArgs = logged,
        mcpSessionId = "mcp",
        traceId = TraceId.generate(TraceId.Companion.TraceOrigin.MCP),
        session = SessionId("mcp-request-log-secrets"),
        timestamp = Clock.System.now(),
      ),
    )

    assertFalse(SESSION_TOKEN in written, written)
    assertFalse(OUTPUT_DIR in written, written)
    assertTrue("com.example.app" in written, written)
    assertEquals(JsonPrimitive("Open the app signed in"), logged["objective"])
  }

  @Test
  fun `tools that declare no secret are logged as sent`() {
    val args = buildJsonObject { put("tools", "- ios_openApp:\n    appId: com.example.app") }

    assertEquals(args, mcpRequestArgsForLog(args, SessionId("mcp-request-log-plain")))
  }

  private companion object {
    const val SESSION_TOKEN = "fixture-session-token-0451"
    const val OUTPUT_DIR = "/data/Containers/output-0451"
  }
}
