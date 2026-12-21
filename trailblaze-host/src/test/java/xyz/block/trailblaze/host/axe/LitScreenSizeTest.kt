package xyz.block.trailblaze.host.axe

import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.junit.Test

/** The lit screen's size is read once per screen change, and only once AXe gives the same answer twice. */
class LitScreenSizeTest {

  private val landscape = display(951.0, 669.0)
  private val portrait = display(669.0, 951.0)

  private var multiScreen = true
  private var epoch = 0L
  private val answers = ArrayDeque<AxeDisplay?>()
  private var reads = 0
  private var now = 0L

  private val size = LitScreenSize(
    isMultiScreen = { multiScreen },
    epochOf = { epoch },
    litScreen = { reads++; answers.removeFirstOrNull() },
    pause = {},
    nowMs = { now },
  )

  @Test
  fun `a one-screen simulator has no lit screen size and pays no read`() {
    multiScreen = false

    assertNull(size.of(UDID))
    assertEquals(0, reads)
  }

  @Test
  fun `the size is the first one two reads in a row agree on`() {
    answers += listOf(portrait, landscape, landscape) // the first read still has the old shape

    assertEquals(AxeScreen.Size(951, 669), size.of(UDID))
    assertEquals(3, reads)
  }

  @Test
  fun `the lit screen says where the hinge is, so tabletop and open are told apart`() {
    val tabletop = landscape.copy(hinge = FoldState.TABLETOP)
    answers += listOf(tabletop, tabletop)

    assertEquals(LitScreenSize.LitScreen(AxeScreen.Size(951, 669), inner = true, hinge = FoldState.TABLETOP), size.screen(UDID))
  }

  @Test
  fun `the size is read once per screen change`() {
    answers += listOf(landscape, landscape, portrait, portrait)

    assertEquals(AxeScreen.Size(951, 669), size.of(UDID))
    assertEquals(AxeScreen.Size(951, 669), size.of(UDID))
    assertEquals(2, reads)

    epoch++ // a tool rotated the screen

    assertEquals(AxeScreen.Size(669, 951), size.of(UDID))
    assertEquals(4, reads)
  }

  @Test
  fun `a screen that keeps changing answers its last read`() {
    answers += listOf(portrait, landscape, portrait, landscape, portrait)

    assertEquals(AxeScreen.Size(669, 951), size.of(UDID))
    assertEquals(5, reads)
  }

  @Test
  fun `a size the reads never agreed on is read again a little later`() {
    answers += listOf(portrait, landscape, portrait, landscape, portrait)
    size.of(UDID)
    size.of(UDID)
    assertEquals(5, reads, "an unconfirmed answer is not re-polled on every capture")

    now += LitScreenSize.RETRY_AFTER_FAILURE_MS
    answers += listOf(landscape, landscape)

    assertEquals(AxeScreen.Size(951, 669), size.of(UDID), "the settled size, with no new screen change")
  }

  @Test
  fun `no size when AXe cannot say which screen is lit`() {
    assertNull(size.of(UDID))
  }

  @Test
  fun `a read that fails while the screens settle is read past, not taken as an answer`() {
    answers += listOf(portrait, null, landscape, landscape)

    assertEquals(AxeScreen.Size(951, 669), size.of(UDID))
    assertEquals(4, reads)
  }

  @Test
  fun `a read either side of a failure does not confirm a size on its own`() {
    answers += listOf(landscape, null, landscape, landscape)

    assertEquals(AxeScreen.Size(951, 669), size.of(UDID))
    assertEquals(4, reads, "the read after the failure needs one more to agree with")
  }

  @Test
  fun `two failed reads in a row end the poll with the last good read`() {
    answers += listOf(portrait, null, null, landscape, landscape)

    assertEquals(AxeScreen.Size(669, 951), size.of(UDID))
    assertEquals(3, reads, "no read after AXe stopped answering")
  }

  @Test
  fun `a failed read is asked again a little later in the same screen change`() {
    assertNull(size.of(UDID))
    assertNull(size.of(UDID))
    assertEquals(1, reads, "a failure just now is not retried on every capture")

    now += LitScreenSize.RETRY_AFTER_FAILURE_MS
    answers += listOf(landscape, landscape)

    assertEquals(AxeScreen.Size(951, 669), size.of(UDID), "the rotated size, with no new screen change")
  }

  @Test
  fun `callers that arrive during a read share it`() {
    val firstReadStarted = java.util.concurrent.CountDownLatch(1)
    val release = java.util.concurrent.CountDownLatch(1)
    val count = java.util.concurrent.atomic.AtomicInteger()
    val shared = LitScreenSize(
      isMultiScreen = { true },
      epochOf = { 0L },
      litScreen = {
        if (count.incrementAndGet() == 1) {
          firstReadStarted.countDown()
          release.await()
        }
        landscape
      },
      pause = {},
    )
    val other = Thread { shared.of(UDID) }.apply { start() }
    firstReadStarted.await()
    val second = Thread { shared.of(UDID) }.apply { start() }
    Thread.sleep(100) // the second caller is now waiting for the first one's poll
    release.countDown()
    other.join()
    second.join()

    assertEquals(2, count.get(), "one poll of two agreeing reads, not one per caller")
  }

  private fun display(width: Double, height: Double) = AxeDisplay(
    role = "inner",
    lit = true,
    widthPt = width,
    heightPt = height,
    orientation = if (width > height) "landscape" else "portrait",
    displayId = 3,
  )

  private companion object {
    const val UDID = "duo-sim"
  }
}
