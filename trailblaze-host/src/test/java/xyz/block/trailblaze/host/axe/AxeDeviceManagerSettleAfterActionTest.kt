package xyz.block.trailblaze.host.axe

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import xyz.block.trailblaze.api.DriverNodeDetail
import xyz.block.trailblaze.api.DriverNodeMatch
import xyz.block.trailblaze.api.TrailblazeNode
import xyz.block.trailblaze.api.TrailblazeNodeSelector
import xyz.block.trailblaze.host.ios.IosDriverAction
import xyz.block.trailblaze.util.SimctlCommand

/**
 * AXe returns as soon as it has sent the input, so a caller reading the screen straight after an
 * action used to see the old screen, or one mid-transition. These pin the rule that replaced it: an
 * action that can change the screen returns as soon as its input is sent, and the next read or
 * action first waits for two captures in a row to agree, then sees the second.
 */
class AxeDeviceManagerSettleAfterActionTest {

  private val ok = AxeCli.Result(exitCode = 0, stdout = "", stderr = "")
  private val about = TrailblazeNodeSelector.withMatch(DriverNodeMatch.IosAxe(labelRegex = "^About$"))
  private val missing = TrailblazeNodeSelector.withMatch(DriverNodeMatch.IosAxe(labelRegex = "^Nowhere$"))

  /** Serves the [screen] for each read (1-based), noting which read each tap followed. */
  private inner class Device(private val screen: (read: Int) -> String) {
    constructor(vararg screens: String) : this({ screens[minOf(it, screens.size) - 1] })

    @Volatile var reads = 0
      private set

    /** How long each read takes, so another thread can act while one is in flight. */
    @Volatile var readMillis = 0L
    /** Counted down by the first read after a tap. */
    val firstRead = CountDownLatch(1)
    val tapsAfterRead = mutableListOf<Int>()
    val linksAfterRead = mutableListOf<Int>()
    val screenshotsAfterRead = mutableListOf<Int>()

    /** Moves the settle's clock forward, as if that long passed between tool calls. */
    @Volatile var clockSkipMillis = 0L
    val readAtNanos = mutableListOf<Long>()
    val tapAtNanos = mutableListOf<Long>()

    private val screenSettle = ScreenSettle(nanoTime = { System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(clockSkipMillis) })

    /** Another manager on the same simulator, as the next one-shot tool call builds. */
    fun newManager() = AxeDeviceManager(
      udid = "test-udid",
      deviceWidth = 402,
      deviceHeight = 874,
      screenSettle = screenSettle,
      describeUi = {
        reads++
        readAtNanos += System.nanoTime()
        if (tapsAfterRead.isNotEmpty()) firstRead.countDown()
        if (readMillis > 0) Thread.sleep(readMillis)
        AxeCli.Result(exitCode = 0, stdout = screen(reads), stderr = "")
      },
      captureScreenshot = { screenshotsAfterRead += reads; ByteArray(0) },
      tapXy = { _, _ -> tapsAfterRead += reads; tapAtNanos += System.nanoTime(); ok },
      multiTapXy = { _, _, _ -> tapsAfterRead += reads; ok },
      openUrl = { linksAfterRead += reads; SimctlCommand.Result(0, "", "") },
    )

    val manager = newManager()

    fun title(tree: TrailblazeNode?): String? = tree?.findFirst {
      (it.driverDetail as? DriverNodeDetail.IosAxe)?.type == "Heading"
    }?.let { (it.driverDetail as DriverNodeDetail.IosAxe).label }
  }

  @Test
  fun `a coordinate tap returns once its input is sent, and the next read waits for the screen it led to`() {
    // The push the tap starts: the old page slides out over two reads, then the new page holds.
    val device = Device(settled("Settings"), pushing(-100), pushing(-250), settled("General"), settled("General"))

    device.manager.execute(IosDriverAction.Tap(x = 200, y = 300))
    // Read 1, the screen the tap starts from, is the only read before it returns.
    assertEquals(1, device.reads)

    assertEquals("General", device.title(device.manager.getScreenState().trailblazeNodeTree))
    assertEquals(listOf(1), device.tapsAfterRead)
    assertEquals(5, device.reads)
  }

  @Test
  fun `the next tool call's manager pays the settle this call's action left`() {
    val device = Device(settled("Settings"), pushing(-100), settled("General"), settled("General"))

    device.manager.execute(IosDriverAction.Tap(x = 200, y = 300))

    assertEquals("General", device.title(device.newManager().getScreenState().trailblazeNodeTree))
    assertEquals(4, device.reads)
  }

  @Test
  fun `an action waits for a settle another manager is still paying`() {
    val device = Device(settled("Settings"), pushing(-100), settled("General"), settled("General"))
    device.readMillis = 100
    device.manager.execute(IosDriverAction.Tap(x = 10, y = 10))

    val snapshot = thread { device.newManager().getScreenState().trailblazeNodeTree }
    assertTrue(device.firstRead.await(5, TimeUnit.SECONDS))
    device.manager.execute(IosDriverAction.Tap(x = 20, y = 20))
    snapshot.join()

    // Read 1 is where the first tap starts; the snapshot's reads 2-4 settle it, and the second tap
    // waits for them, then reads where it starts (read 5): that settle was another call's.
    assertEquals(listOf(1, 5), device.tapsAfterRead)
  }

  @Test
  fun `the settle's last read is the read, and the rest of the span reads nothing more`() {
    val device = Device(settled("Settings"), pushing(-100), settled("General"), settled("General"))

    device.manager.shareScreenReads().use {
      device.manager.sharedScreenState().trailblazeNodeTree
      device.manager.execute(IosDriverAction.Tap(x = 200, y = 300))
      assertEquals("General", device.title(device.manager.sharedScreenState().trailblazeNodeTree))
      assertEquals("General", device.title(device.manager.sharedScreenState().trailblazeNodeTree))
    }

    assertEquals(4, device.reads)
  }

  @Test
  fun `an action waits for the last one to settle before it touches the screen`() {
    val device = Device(settled("Settings"), pushing(-100), settled("General"), settled("General"))

    device.manager.execute(IosDriverAction.Tap(x = 10, y = 10))
    device.manager.execute(IosDriverAction.Tap(x = 20, y = 20))

    // Reads 2-4 settle the first tap before the second goes out.
    assertEquals(listOf(1, 4), device.tapsAfterRead)
  }

  @Test
  fun `a screenshot taken while a settle is owed waits for it`() {
    val device = Device(settled("Settings"), pushing(-100), settled("General"), settled("General"))

    device.manager.execute(IosDriverAction.Tap(x = 10, y = 10))
    device.manager.getScreenState().screenshotBytes

    assertEquals(listOf(4), device.screenshotsAfterRead)
  }

  @Test
  fun `a selector tap straight after an action taps on the read that settled it`() {
    val device = Device(settled("Settings"), settled("General"))

    device.manager.shareScreenReads().use {
      device.manager.execute(IosDriverAction.Tap(x = 10, y = 10))
      device.manager.execute(IosDriverAction.TapOnElement(about, timeoutMs = 5_000))
    }

    // Reads 2-3 settle the first tap; the selector tap acts on read 3.
    assertEquals(listOf(1, 3), device.tapsAfterRead)
  }

  @Test
  fun `in the next tool call, the settle the last action left is the selector tap's first read`() {
    val device = Device(settled("Settings"), settled("General"))

    device.manager.shareScreenReads().use { device.manager.execute(IosDriverAction.Tap(x = 10, y = 10)) }
    device.manager.shareScreenReads().use { device.manager.execute(IosDriverAction.TapOnElement(about, timeoutMs = 5_000)) }

    // Reads 2-3 settle the first tap, and the selector tap acts on read 3: no read in between.
    assertEquals(listOf(1, 3), device.tapsAfterRead)
  }

  @Test
  fun `in the next tool call, a selector tap whose first read shows the settled screen taps on it`() {
    val device = Device(settled("Settings"), settled("General"))

    device.manager.shareScreenReads().use {
      device.manager.execute(IosDriverAction.Tap(x = 10, y = 10))
      device.manager.sharedScreenState().trailblazeNodeTree
    }
    device.manager.shareScreenReads().use { device.manager.execute(IosDriverAction.TapOnElement(about, timeoutMs = 5_000)) }

    // Reads 2-3 settle the first tap; read 4 still shows that screen, so the tap goes out on it.
    assertEquals(listOf(1, 4), device.tapsAfterRead)
  }

  @Test
  fun `a selector tap whose first read differs from the settled screen still waits for two to agree`() {
    val device = Device(settled("Settings"), settled("General"), settled("General"), pushing(-100), settled("About"), settled("About"))

    device.manager.shareScreenReads().use {
      device.manager.execute(IosDriverAction.Tap(x = 10, y = 10))
      device.manager.sharedScreenState().trailblazeNodeTree
    }
    device.manager.execute(IosDriverAction.TapOnElement(about, timeoutMs = 5_000))

    // Read 4 moved since the settle, so the tap waits for reads 5 and 6 to agree.
    assertEquals(listOf(1, 6), device.tapsAfterRead)
  }

  @Test
  fun `a link returns at its ready read, which counts as the first read of its settle`() {
    val device = Device(settled("Settings"), settled("Example Domain"), settled("Example Domain"))

    device.manager.shareScreenReads().use {
      device.manager.sharedScreenState().trailblazeNodeTree
      device.manager.execute(IosDriverAction.OpenLink(url = "https://example.com"))
      // Read 1 is the baseline, read 2 the ready check.
      assertEquals(listOf(1), device.linksAfterRead)
      assertEquals(2, device.reads)
      assertEquals("Example Domain", device.title(device.manager.sharedScreenState().trailblazeNodeTree))
    }

    // Read 3 confirms read 2.
    assertEquals(3, device.reads)
  }

  @Test
  fun `a link outside a span reads its own baseline`() {
    val device = Device(settled("Settings"), settled("Example Domain"), settled("Example Domain"))

    device.manager.execute(IosDriverAction.OpenLink(url = "https://example.com"))

    assertEquals(listOf(1), device.linksAfterRead)
    assertEquals(2, device.reads)
  }

  @Test
  fun `a repeated tap settles too`() {
    val device = Device(settled("Settings"), settled("General"))

    device.manager.execute(IosDriverAction.Tap(x = 200, y = 300, repeat = 2))
    device.manager.getScreenState().trailblazeNodeTree

    assertEquals(listOf(1), device.tapsAfterRead)
    assertEquals(3, device.reads)
  }

  @Test
  fun `a screen that never stops changing is still read once the settle runs out`() {
    val device = Device { settled("General", clock = "$it") }

    device.manager.execute(IosDriverAction.Tap(x = 200, y = 300))
    val startedAt = System.currentTimeMillis()
    assertNotNull(device.manager.getScreenState().trailblazeNodeTree)

    assertTrue(System.currentTimeMillis() - startedAt < 5_000)
  }

  @Test
  fun `waitForSettle returns as soon as the screen is still, not after its timeout`() {
    val device = Device(settled("General"))

    val startedAt = System.currentTimeMillis()
    device.manager.execute(IosDriverAction.WaitForSettle(timeoutMs = 10_000))

    assertEquals(2, device.reads)
    assertTrue(System.currentTimeMillis() - startedAt < 5_000)
  }

  @Test
  fun `waitForSettle waits out a moving screen`() {
    val device = Device(pushing(-100), pushing(-250), settled("General"))

    device.manager.execute(IosDriverAction.WaitForSettle(timeoutMs = 10_000))

    assertEquals(4, device.reads)
  }

  @Test
  fun `waitForSettle after an action is that action's settle, not a second one`() {
    val device = Device(settled("Settings"), settled("Example Domain"), settled("Example Domain"))

    device.manager.execute(IosDriverAction.OpenLink(url = "https://example.com"))
    device.manager.execute(IosDriverAction.WaitForSettle(timeoutMs = 10_000))
    device.manager.getScreenState().trailblazeNodeTree

    // Baseline, ready read, the read that confirms it; then the plain read.
    assertEquals(4, device.reads)
  }

  @Test
  fun `waitForSettle's pre-action capture leaves the settle to the wait, which starts from that read`() {
    val device = Device(settled("Settings"), settled("Example Domain"), settled("Example Domain"))
    val wait = IosDriverAction.WaitForSettle(timeoutMs = 10_000)

    device.manager.shareScreenReads().use {
      device.manager.sharedScreenState().trailblazeNodeTree
      device.manager.execute(IosDriverAction.OpenLink(url = "https://example.com"))
    }
    device.manager.shareScreenReads().use {
      device.manager.sharedScreenStateBefore(wait).trailblazeNodeTree
      device.manager.execute(wait)
    }

    // Baseline, ready read; then the pre-action read and the one read that confirms it.
    assertEquals(4, device.reads)
  }

  @Test
  fun `a wait straight after a tap settles on the screen the tap led to, not the one before it`() {
    // The app reacts 200 ms after the tap: until then every read still shows the old screen.
    lateinit var device: Device
    device = Device { _ ->
      val tappedAt = device.tapAtNanos.firstOrNull()
      if (tappedAt != null && System.nanoTime() - tappedAt >= TimeUnit.MILLISECONDS.toNanos(200)) {
        settled("General")
      } else {
        settled("Settings")
      }
    }
    val wait = IosDriverAction.WaitForSettle(timeoutMs = 10_000)

    device.manager.shareScreenReads().use { device.manager.execute(IosDriverAction.Tap(x = 200, y = 300)) }
    val settledOn = device.manager.shareScreenReads().use {
      device.manager.sharedScreenStateBefore(wait).trailblazeNodeTree // read at once: still Settings
      device.manager.execute(wait)
      device.manager.sharedScreenState().trailblazeNodeTree
    }

    assertEquals("General", device.title(settledOn))
  }

  @Test
  fun `a read that started before the app reacted is not where a wait starts, though it ended after`() {
    // Each read shows the screen as it was when the read started; the app reacts 350 ms after the tap.
    lateinit var device: Device
    device = Device { _ ->
      val tappedAt = device.tapAtNanos.firstOrNull()
      val readAt = device.readAtNanos.last()
      if (tappedAt != null && readAt - tappedAt >= TimeUnit.MILLISECONDS.toNanos(350)) {
        settled("General")
      } else {
        settled("Settings")
      }
    }
    device.readMillis = 200
    val wait = IosDriverAction.WaitForSettle(timeoutMs = 10_000)

    device.manager.shareScreenReads().use { device.manager.execute(IosDriverAction.Tap(x = 200, y = 300)) }
    Thread.sleep(100)
    val settledOn = device.manager.shareScreenReads().use {
      // Starts 100 ms after the tap and ends 300 ms after it: it still shows Settings.
      device.manager.sharedScreenStateBefore(wait).trailblazeNodeTree
      device.manager.execute(wait)
      device.manager.sharedScreenState().trailblazeNodeTree
    }

    // Counting that read as the first would pair it with the next one, also Settings, and settle there.
    assertEquals("General", device.title(settledOn))
  }

  @Test
  fun `an optional selector tap that found nothing leaves nothing to settle`() {
    val device = Device(settled("General"))

    device.manager.execute(IosDriverAction.TapOnElement(missing, timeoutMs = 200, optional = true))
    val readsAfterMiss = device.reads

    // Only the assert's own read; no settle reads follow a tap that never went out.
    device.manager.execute(IosDriverAction.AssertVisible(about, timeoutMs = 1_000))
    assertEquals(readsAfterMiss + 1, device.reads)
    assertEquals(emptyList(), device.tapsAfterRead)
  }

  @Test
  fun `reads as fast as serve makes them still wait for a screen that changes late`() {
    // Reads take no time; the app reacts 200 ms after the tap. Every read before then shows Settings.
    lateinit var device: Device
    device = Device { _ ->
      val tappedAt = device.tapAtNanos.firstOrNull()
      if (tappedAt != null && System.nanoTime() - tappedAt >= TimeUnit.MILLISECONDS.toNanos(200)) {
        settled("General")
      } else {
        settled("Settings")
      }
    }

    device.manager.execute(IosDriverAction.Tap(x = 200, y = 300))
    val tree = device.manager.getScreenState().trailblazeNodeTree

    assertEquals("General", device.title(tree))
    // Two reads of Settings in a row came and went without settling there.
    assertTrue(device.reads > 3, "only ${device.reads} reads")
  }

  @Test
  fun `a tap reads the screen afresh when it changed after the last read, so the old screen can't settle it`() {
    // Read 1 shows a spinner. The content loads while the agent thinks; the app reacts to the tap
    // 200 ms after it, and until then every read shows the loaded content.
    lateinit var device: Device
    device = Device { read ->
      val tappedAt = device.tapAtNanos.firstOrNull()
      when {
        read == 1 -> settled("Loading")
        tappedAt != null && System.nanoTime() - tappedAt >= TimeUnit.MILLISECONDS.toNanos(200) -> settled("General")
        else -> settled("Settings")
      }
    }

    device.manager.getScreenState().trailblazeNodeTree
    device.manager.execute(IosDriverAction.Tap(x = 200, y = 300))
    val tree = device.manager.getScreenState().trailblazeNodeTree

    // Read 2, taken by the tap, is where it starts, not read 1's spinner.
    assertEquals(listOf(2), device.tapsAfterRead)
    assertEquals("General", device.title(tree))
  }

  @Test
  fun `a tap that changes nothing settles on the screen it started from once the settle budget runs out`() {
    val device = Device(settled("Settings"))

    device.manager.execute(IosDriverAction.Tap(x = 10, y = 10))
    val startedAt = System.currentTimeMillis()
    val tree = device.manager.getScreenState().trailblazeNodeTree
    val tookMillis = System.currentTimeMillis() - startedAt

    assertEquals("Settings", device.title(tree))
    assertTrue(tookMillis in 1_500..5_000, "took ${tookMillis}ms")
    // That settle is paid: the next read reads once.
    val readsAfter = device.reads
    device.manager.getScreenState().trailblazeNodeTree
    assertEquals(readsAfter + 1, device.reads)
  }

  @Test
  fun `a settle from long ago doesn't let a selector tap fire on its first read`() {
    val device = Device(settled("Settings"), settled("General"))

    device.manager.execute(IosDriverAction.Tap(x = 10, y = 10))
    device.manager.getScreenState().trailblazeNodeTree // reads 2-3 settle the tap
    device.clockSkipMillis = 60_000
    device.manager.execute(IosDriverAction.TapOnElement(about, timeoutMs = 5_000))

    // Read 4 matches that old settle, but a minute has passed: the tap waits for read 5 to agree.
    assertEquals(listOf(1, 5), device.tapsAfterRead)
  }

  @Test
  fun `an assertion between a settle and a selector tap leaves the tap to settle for itself`() {
    val device = Device(settled("Settings"), settled("General"))

    device.manager.execute(IosDriverAction.Tap(x = 10, y = 10))
    device.manager.getScreenState().trailblazeNodeTree // reads 2-3 settle the tap
    device.manager.execute(IosDriverAction.AssertVisible(about, timeoutMs = 1_000)) // read 4
    device.manager.execute(IosDriverAction.TapOnElement(about, timeoutMs = 5_000))

    assertEquals(listOf(1, 6), device.tapsAfterRead)
  }

  @Test
  fun `reads and settings changes return without waiting, every other action waits`() {
    val immediate = listOf(
      IosDriverAction.AssertVisible(about),
      IosDriverAction.AssertNotVisible(about),
      IosDriverAction.TakeScreenshot,
      IosDriverAction.SetPermissions("com.example", mapOf("all" to "allow")),
      IosDriverAction.AnswerNotificationsAlert("com.example", allow = true),
      IosDriverAction.ClearKeychain,
    )
    val waits = listOf(
      IosDriverAction.Tap(1, 1),
      IosDriverAction.TapOnElement(about),
      IosDriverAction.SwipeDirection(IosDriverAction.Direction.UP),
      IosDriverAction.ScrollDown,
      IosDriverAction.InputText("hi"),
      IosDriverAction.EraseText(2),
      IosDriverAction.ClearText,
      IosDriverAction.PressHome,
      IosDriverAction.PressKey(40, "return"),
      IosDriverAction.LaunchApp("com.example"),
      IosDriverAction.StopApp("com.example"),
      IosDriverAction.OpenLink("https://example.com"),
      IosDriverAction.WaitForSettle(),
    )

    assertEquals(emptyList(), immediate.filter(AxeDeviceManager::changesScreen))
    assertEquals(waits, waits.filter(AxeDeviceManager::changesScreen))
  }

  /** A settled page with an About row; [title] names the page so a navigation shows in the tree. */
  private fun settled(title: String, clock: String = "9:41") = page(title, oldPageX = null, clock = clock)

  /** Mid-push: the old page's General row is still sliding out at [oldPageX]. */
  private fun pushing(oldPageX: Int) = page("General", oldPageX = oldPageX)

  private fun page(title: String, oldPageX: Int?, clock: String = "9:41") = """
    [
      {
        "role": "AXApplication",
        "type": "Application",
        "AXLabel": "Settings",
        "frame": {"x": 0, "y": 0, "width": 402, "height": 874},
        "children": [
          ${oldPageX?.let { """{"role": "AXButton", "type": "Button", "AXLabel": "General", "frame": {"x": $it, "y": 322, "width": 362, "height": 44}},""" } ?: ""}
          {"role": "AXStaticText", "type": "StaticText", "AXLabel": "$clock", "frame": {"x": 20, "y": 10, "width": 60, "height": 20}},
          {"role": "AXHeading", "type": "Heading", "AXLabel": "$title", "frame": {"x": 16, "y": 100, "width": 370, "height": 44}},
          {"role": "AXGroup", "type": "Group", "AXLabel": "About", "frame": {"x": 16, "y": 367, "width": 370, "height": 44}}
        ]
      }
    ]
  """.trimIndent()
}
