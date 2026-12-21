package xyz.block.trailblaze.host.ios

import java.io.File
import java.io.IOException
import java.nio.file.Files
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import xyz.block.trailblaze.util.SimctlCommand

/**
 * [IosPasteFromOtherApps] against a stand-in Mac: a temp home holding the simulator's TCC database
 * file, and `sqlite3` answered by a recorder, so it runs without Xcode or `sqlite3`.
 */
class IosPasteFromOtherAppsTest {

  private val home: File = Files.createTempDirectory("paste-from-other-apps-").toFile()
  private val udid = "00000000-0000-0000-0000-000000000001"
  private val ran = mutableListOf<Pair<List<String>, String>>()
  private var answer: () -> SimctlCommand.Result = { SimctlCommand.Result(0, "", "") }

  private val paste = IosPasteFromOtherApps(
    runCommand = { command, stdin, _ -> ran += command to stdin; answer() },
    userHome = { home },
  )

  @After fun cleanUp() {
    home.deleteRecursively()
  }

  private fun simulatorWithTcc(): File =
    File(home, "Library/Developer/CoreSimulator/Devices/$udid/data/Library/TCC/TCC.db").apply {
      parentFile.mkdirs()
      writeText("")
    }

  @Test
  fun `allowing an app writes Allow for its pasteboard service into that simulator's TCC database`() {
    val database = simulatorWithTcc()

    val result = paste.allow(udid, "com.example.app")

    assertTrue(result.success)
    val (command, sql) = ran.single()
    assertEquals(listOf("sqlite3", "-bail", database.path), command)
    assertTrue("'kTCCServicePasteboard', 'com.example.app', 0, 2," in sql, sql)
    assertTrue(sql.contains("INSERT OR REPLACE INTO access"), "re-allowing replaces an Ask row: $sql")
  }

  @Test
  fun `a simulator with no TCC database yet is reported, and nothing is written`() {
    val result = paste.allow(udid, "com.example.app")

    assertFalse(result.success)
    assertTrue("no TCC database" in result.stderr, result.stderr)
    assertEquals(emptyList(), ran)
  }

  @Test
  fun `an id that is not a bundle identifier never reaches the database`() {
    simulatorWithTcc()

    val result = paste.allow(udid, "com.example'); DELETE FROM access; --")

    assertFalse(result.success)
    assertEquals(emptyList(), ran)
  }

  @Test
  fun `a failed write comes back as a failed result rather than a throw`() {
    simulatorWithTcc()
    answer = { SimctlCommand.Result(1, "", "Error: database is locked") }

    val result = paste.allow(udid, "com.example.app")

    assertFalse(result.success)
    assertEquals("Error: database is locked", result.stderr)
  }

  @Test
  fun `no sqlite3 to run comes back as a failed result, so the launch still goes ahead`() {
    simulatorWithTcc()
    answer = { throw IOException("Cannot run program \"sqlite3\": error=2, No such file or directory") }

    val result = paste.allow(udid, "com.example.app")

    assertFalse(result.success)
    assertTrue("sqlite3" in result.stderr, result.stderr)
  }

  @Test
  fun `an interrupt while writing still propagates`() {
    simulatorWithTcc()
    answer = { throw InterruptedException() }

    assertFailsWith<InterruptedException> { paste.allow(udid, "com.example.app") }
  }

  @Test
  fun `the grant lands as an Allow row in a database with the simulator's real TCC schema`() {
    assumeTrue("needs sqlite3 on the PATH", runCatching { ProcessBuilder("sqlite3", "-version").start().waitFor() == 0 }.getOrDefault(false))
    val database = simulatorWithTcc().apply { delete() }
    sqlite3(database, ACCESS_SCHEMA)
    val real = IosPasteFromOtherApps(userHome = { home })

    assertTrue(real.allow(udid, "com.example.app").success)
    assertTrue(real.allow(udid, "com.example.app").success, "re-allowing replaces the row")

    assertEquals(
      "kTCCServicePasteboard|com.example.app|0|2",
      sqlite3(database, "SELECT service, client, client_type, auth_value FROM access;").trim(),
    )
  }

  private fun sqlite3(database: File, sql: String): String {
    val process = ProcessBuilder("sqlite3", "-bail", database.path).redirectErrorStream(true).start()
    process.outputStream.bufferedWriter().use { it.write(sql) }
    val output = process.inputStream.bufferedReader().readText()
    assertEquals(0, process.waitFor(), output)
    return output
  }

  private companion object {
    /** `.schema access` of an iOS 27 simulator's TCC.db. */
    val ACCESS_SCHEMA = """
      CREATE TABLE access (
        service TEXT NOT NULL, client TEXT NOT NULL, client_type INTEGER NOT NULL,
        auth_value INTEGER NOT NULL, auth_reason INTEGER NOT NULL, auth_version INTEGER NOT NULL,
        csreq BLOB, policy_id INTEGER, indirect_object_identifier_type INTEGER,
        indirect_object_identifier TEXT NOT NULL DEFAULT 'UNUSED', indirect_object_code_identity BLOB,
        flags INTEGER,
        last_modified INTEGER NOT NULL DEFAULT (CAST(strftime('%s','now') AS INTEGER)),
        pid INTEGER, pid_version INTEGER, boot_uuid TEXT NOT NULL DEFAULT 'UNUSED',
        last_reminded INTEGER NOT NULL DEFAULT (CAST(strftime('%s','now') AS INTEGER)),
        one_time_reprompt_eligible INTEGER, reminder_count INTEGER NOT NULL DEFAULT 0,
        PRIMARY KEY (service, client, client_type, indirect_object_identifier));
    """.trimIndent()
  }
}
