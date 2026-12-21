package xyz.block.trailblaze.playwright

import com.microsoft.playwright.Browser
import com.microsoft.playwright.BrowserType
import com.microsoft.playwright.Playwright
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Test
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Pages read the browser's time zone with `Intl.DateTimeFormat().resolvedOptions().timeZone`.
 * Chromium reports a host zone of `GMT` as the offset `+00:00`, so the manager sets a zone name on
 * every context.
 */
class PlaywrightBrowserManagerTimezoneTest {

  private lateinit var manager: PlaywrightBrowserManager

  @After
  fun tearDown() {
    if (::manager.isInitialized) manager.close()
  }

  private suspend fun timeZoneTheSiteSees(): String =
    withContext(manager.playwrightDispatcher) {
      manager.currentPage.evaluate(TIME_ZONE_JS).toString()
    }

  /**
   * Browsers report a link's target, not the link (`US/Eastern` comes back as `America/New_York`),
   * so zones are compared by their rules.
   */
  private fun assertSameZone(expected: String, actual: String) =
    assertEquals(ZoneId.of(expected).rules, ZoneId.of(actual).rules, "expected $expected, site saw $actual")

  /**
   * Uses whatever zone the JVM running the test is in. Run it as `TZ=GMT ./gradlew ...` to check a
   * host in `GMT`, which Chromium alone would report as `+00:00`.
   */
  @Test
  fun `the site sees a named time zone, never an offset`() = runBlocking {
    manager = PlaywrightBrowserManager(headless = true)

    val timeZone = timeZoneTheSiteSees()

    assertTrue(timeZone in ZoneId.getAvailableZoneIds(), "site saw '$timeZone', not a named zone")
    assertSameZone(manager.contextTimezoneId, timeZone)
  }

  @Test
  fun `a reset session keeps the time zone`() = runBlocking {
    manager = PlaywrightBrowserManager(headless = true)
    val before = timeZoneTheSiteSees()

    withContext(manager.playwrightDispatcher) { manager.resetSession() }

    assertEquals(before, timeZoneTheSiteSees())
  }

  /** The JVM's tz database can be newer than the browser's; a zone only the JVM knows must not stop the browser. */
  @Test
  fun `a zone the browser does not know opens the context in UTC`() {
    Playwright.create().use { playwright ->
      val browser = playwright.chromium().launch(BrowserType.LaunchOptions().setHeadless(true))

      val unknown = PlaywrightBrowserManager.openContextInZone(browser, Browser.NewContextOptions(), "Bogus/Zone")
      val known = PlaywrightBrowserManager.openContextInZone(browser, Browser.NewContextOptions(), "Europe/London")

      assertEquals("UTC", unknown.timezoneId)
      assertEquals("UTC", unknown.page.evaluate(TIME_ZONE_JS))
      assertEquals("Europe/London", known.timezoneId)
      assertEquals("Europe/London", known.page.evaluate(TIME_ZONE_JS))
    }
  }

  private fun resolve(tz: String?, systemDefault: String) =
    PlaywrightBrowserManager.resolveBrowserTimezoneId(tz, ZoneId.of(systemDefault))

  @Test
  fun `a named TZ wins over the system zone`() {
    assertEquals("America/New_York", resolve("America/New_York", "America/Tijuana"))
    assertEquals("Europe/London", resolve(":Europe/London", "America/Tijuana"))
  }

  @Test
  fun `every name for zero offset becomes UTC`() {
    for (alias in listOf("GMT", "Etc/GMT", "UTC", "Etc/UTC", "UCT", "Universal", "Zulu", "Greenwich", "GMT0")) {
      assertEquals("UTC", resolve(alias, "America/Tijuana"), "TZ=$alias")
      assertEquals("UTC", resolve(null, alias), "system zone $alias")
    }
  }

  @Test
  fun `a TZ that is not a named zone falls back to the system zone`() {
    for (tz in listOf("", "  ", "+00:00", "-05:00", "UTC0", "EST5EDT4,M3.2.0,M11.1.0", "Bogus/Zone", "GMT+05:00")) {
      assertEquals("America/Tijuana", resolve(tz, "America/Tijuana"), "TZ='$tz'")
    }
  }

  @Test
  fun `a link keeps its own name`() {
    assertEquals("US/Eastern", resolve("US/Eastern", "America/Tijuana"))
  }

  @Test
  fun `a system zone that is only an offset falls back to UTC`() {
    assertEquals("UTC", resolve(null, "GMT+05:00"))
    assertEquals("UTC", PlaywrightBrowserManager.resolveBrowserTimezoneId(null, ZoneOffset.ofHours(-8)))
    assertEquals("UTC", PlaywrightBrowserManager.resolveBrowserTimezoneId("", ZoneOffset.UTC))
  }

  private companion object {
    const val TIME_ZONE_JS = "() => Intl.DateTimeFormat().resolvedOptions().timeZone"
  }
}
