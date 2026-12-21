package xyz.block.trailblaze.host.axe

import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

/**
 * The size of a multi-screen simulator's lit screen, the way up it is now, from `axe displays`.
 *
 * On a one-screen simulator the app's frame is the screen, so this answers null and costs nothing.
 * On the iPhone Duo's inner screen the app's frame keeps its old shape after a rotation (669×951 on
 * a 951×669 screen), so [AxeScreen.sizeOf] checks it against this.
 *
 * Read once per screen change ([AxeScreen.epochOf]), and only once two reads in a row agree: one
 * read right after a rotation can still give the old shape. A read that fails mid-poll (AXe answers
 * `screensDidNotSettle` while the screens move) counts as a changed read and the poll goes on; a
 * first read that fails, or two failures in a row, end it, so a wedged AXe cannot stall a capture.
 * A poll that ends unconfirmed answers its last good read; neither null nor that answer is kept past
 * [RETRY_AFTER_FAILURE_MS], so a flaky or still-moving screen neither stalls a capture nor leaves
 * an unconfirmed size in place for the rest of the screen change. One poll at a time per
 * simulator: a caller that arrives during it waits and takes its answer.
 */
internal class LitScreenSize(
  private val isMultiScreen: (udid: String) -> Boolean = AxeCli::isMultiScreen,
  private val epochOf: (udid: String) -> Long = AxeScreen::epochOf,
  private val litScreen: (udid: String) -> AxeDisplay? = { AxeCli.litScreen(it, READ_TIMEOUT_SECONDS) },
  private val pause: (millis: Long) -> Unit = Thread::sleep,
  private val nowMs: () -> Long = System::currentTimeMillis,
) {

  /**
   * The lit screen: its size the way up it is now, whether it is the iPhone Duo's inner screen, and
   * where the hinge is ([hinge], null when AXe did not say), which moves a boxed app on the inner
   * screen in tabletop landscape (see `InnerScreenIosDriver.boxOf`).
   */
  data class LitScreen(val size: AxeScreen.Size, val inner: Boolean, val hinge: FoldState? = null)

  /** A poll's answer; [confirmed] when two reads in a row agreed on it. */
  private class Read(val screen: LitScreen?, val confirmed: Boolean, val epoch: Long, val atMs: Long)

  private val reads = ConcurrentHashMap<String, Read>()
  private val locks = ConcurrentHashMap<String, Any>()

  /** The lit screen's size in points, or null for a one-screen simulator or when AXe cannot say. */
  fun of(udid: String): AxeScreen.Size? = screen(udid)?.size

  /** The lit screen, or null for a one-screen simulator or when AXe cannot say. */
  fun screen(udid: String): LitScreen? {
    if (!isMultiScreen(udid)) return null
    val epoch = epochOf(udid)
    cached(udid, epoch)?.let { return it.screen }
    return synchronized(locks.computeIfAbsent(udid) { Any() }) {
      cached(udid, epoch)?.let { return@synchronized it.screen }
      settledRead(udid, epoch).also { reads[udid] = it }.screen
    }
  }

  /** This screen change's answer, unless it was unconfirmed and is older than [RETRY_AFTER_FAILURE_MS]. */
  private fun cached(udid: String, epoch: Long): Read? =
    reads[udid]?.takeIf { it.epoch == epoch && (it.confirmed || nowMs() - it.atMs < RETRY_AFTER_FAILURE_MS) }

  private fun settledRead(udid: String, epoch: Long): Read {
    fun answer(screen: LitScreen?, confirmed: Boolean) = Read(screen, confirmed, epoch, nowMs())
    var lastGood = read(udid) ?: return answer(null, confirmed = false)
    var last: LitScreen? = lastGood
    var failedInARow = 0
    repeat(MAX_READS - 1) {
      pause(READ_INTERVAL_MS)
      val next = read(udid)
      if (next == null) {
        // The screens may still be moving: the next good read must agree with one after it.
        if (++failedInARow >= MAX_FAILURES_IN_A_ROW) return answer(lastGood, confirmed = false)
        last = null
        return@repeat
      }
      failedInARow = 0
      if (next == last) return answer(next, confirmed = true)
      last = next
      lastGood = next
    }
    return answer(lastGood, confirmed = false)
  }

  private fun read(udid: String): LitScreen? {
    val display = litScreen(udid) ?: return null
    val size = AxeScreen.Size(display.widthPt.roundToInt(), display.heightPt.roundToInt())
    return LitScreen(size, inner = display.role == FoldScreen.INNER.label, hinge = display.hinge).takeIf { size.width > 0 && size.height > 0 }
  }

  companion object {
    private const val MAX_READS = 5
    private const val MAX_FAILURES_IN_A_ROW = 2
    private const val READ_INTERVAL_MS = 250L
    private const val READ_TIMEOUT_SECONDS = 5L
    internal const val RETRY_AFTER_FAILURE_MS = 2_000L

    /** The one shared by every capture in this process. */
    val default = LitScreenSize()
  }
}
