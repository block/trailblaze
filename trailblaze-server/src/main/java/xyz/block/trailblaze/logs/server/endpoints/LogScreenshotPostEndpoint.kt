package xyz.block.trailblaze.logs.server.endpoints

import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Routing
import io.ktor.server.routing.post
import xyz.block.trailblaze.logs.model.SessionId
import xyz.block.trailblaze.report.utils.LogsRepo
import java.io.File

/**
 * Handles POST requests to the /log/screenshot endpoint to accept screenshots from the device.
 */
object LogScreenshotPostEndpoint {

  /** The formats the device names its screenshots with (`TrailblazeImageFormat.fileExtension`). */
  private val SCREENSHOT_EXTENSIONS = setOf("png", "jpg", "jpeg", "webp")

  /**
   * Whether [filename] names an image. This endpoint and the `/logs-ws` socket write the bytes into
   * the session folder under the name given, which a report later links and loads from, so a name
   * that isn't an image would let an upload plant a script or page the report then runs.
   */
  fun isScreenshotFilename(filename: String): Boolean =
    filename.substringAfterLast('.', missingDelimiterValue = "").lowercase() in SCREENSHOT_EXTENSIONS

  fun register(
    routing: Routing,
    logsRepo: LogsRepo,
  ) = with(routing) {
    post("/log/screenshot") {
      // Get the filename from the query parameter
      val filename = call.request.queryParameters["filename"]
      if (filename == null) {
        call.respond(HttpStatusCode(HttpStatusCode.BadRequest.value, "filename not provided"))
        return@post
      }
      val session = call.request.queryParameters["session"]
      if (session == null) {
        call.respond(HttpStatusCode(HttpStatusCode.BadRequest.value, "session not provided"))
        return@post
      }

      // Validate session ID to prevent path traversal BEFORE creating directories.
      // getSessionDir() calls mkdirs(), so we must check first.
      if (session.contains("..") || session.contains("/") || session.contains("\\") || session.contains("\u0000")) {
        call.respond(HttpStatusCode.BadRequest, "Invalid session ID")
        return@post
      }
      val sessionId = SessionId(session)
      val candidateDir = File(logsRepo.logsDir, session)
      val logsDirCanonical = logsRepo.logsDir.canonicalPath
      if (!candidateDir.canonicalPath.startsWith(logsDirCanonical + File.separator) &&
        candidateDir.canonicalPath != logsDirCanonical
      ) {
        call.respond(HttpStatusCode.BadRequest, "Invalid session ID")
        return@post
      }
      // Answered as saved: a refused upload sends the device to write the screenshot on its own disk.
      if (logsRepo.isLoggingDisabledFor(sessionId)) {
        call.respond(HttpStatusCode.OK, "Screenshot dropped: logging is disabled for this session")
        return@post
      }
      val sessionDir = logsRepo.getSessionDir(sessionId)

      // Validate filename to prevent path traversal (e.g., "../../etc/cron.d/malicious")
      if (filename.contains("..") || filename.contains("/") || filename.contains("\\") || filename.contains("\u0000")) {
        call.respond(HttpStatusCode.BadRequest, "Invalid filename")
        return@post
      }

      if (!isScreenshotFilename(filename)) {
        call.respond(HttpStatusCode.BadRequest, "Invalid filename")
        return@post
      }

      // Receive the image bytes from the body
      val imageBytes = call.receive<ByteArray>()

      val logScreenshotFile = File(sessionDir, filename)
      // Defense-in-depth: verify resolved path stays within session directory
      if (!logScreenshotFile.canonicalPath.startsWith(sessionDir.canonicalPath + File.separator) &&
        logScreenshotFile.canonicalPath != sessionDir.canonicalPath
      ) {
        call.respond(HttpStatusCode.BadRequest, "Invalid filename")
        return@post
      }
      logScreenshotFile.writeBytes(imageBytes)

      val relativePath = logScreenshotFile.relativeTo(logsRepo.logsDir).path

      call.respond(HttpStatusCode.OK, "Screenshot saved as $relativePath")
    }
  }
}
