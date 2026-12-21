package xyz.block.trailblaze.playwright

import com.microsoft.playwright.options.AriaRole
import xyz.block.trailblaze.api.WEB_REPLAY_ARIA_ROLES
import org.junit.Test
import kotlin.test.assertEquals

class WebReplayAriaRolesTest {
  @Test
  fun `the roles selector suggestions trust are the ones Playwright can look up`() {
    assertEquals(AriaRole.values().map { it.name.lowercase() }.toSet(), WEB_REPLAY_ARIA_ROLES)
  }
}
