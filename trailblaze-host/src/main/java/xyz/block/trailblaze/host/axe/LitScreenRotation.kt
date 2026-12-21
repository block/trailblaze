package xyz.block.trailblaze.host.axe

import xyz.block.trailblaze.capture.video.IosLitScreenRegistry
import xyz.block.trailblaze.device.DeviceScreenChanges
import xyz.block.trailblaze.devices.TrailblazeDeviceId
import xyz.block.trailblaze.devices.TrailblazeDevicePlatform
import xyz.block.trailblaze.util.Console
import kotlin.math.abs

/**
 * Turns simulator [udid]'s lit screen to landscape or portrait with `axe rotate`, read back from
 * `axe displays`. Used by the AXe driver, and by the XCUITest driver on an iPhone Duo's inner screen,
 * where XCUITest's orientations are the cover screen's, a quarter turn off.
 */
internal class LitScreenRotation(
  private val udid: String,
  /** Whether the lit screen is landscape now, from `axe displays`; null when AXe cannot say. */
  private val litScreenIsLandscape: () -> Boolean? =
    { AxeCli.litScreen(udid, READ_TIMEOUT_SECONDS)?.let { it.widthPt > it.heightPt } },
  private val nextTurn: () -> QuarterTurns.Direction = { AxeCli.nextTurn(udid) },
  private val rotateScreen: (QuarterTurns.Direction) -> AxeCli.Result = { AxeCli.rotate(udid, it) },
  /** Told once the device has turned, with when the turn began, so the video starts a piece the new way up. */
  private val screenTurned: (startedAtMs: Long) -> Unit = { IosLitScreenRegistry.turned(udid, it) },
  /** Tells [DeviceScreenChanges] this simulator's screen changed, so cached sizes are dropped. */
  private val signalScreenChange: () -> Unit =
    { DeviceScreenChanges.signal(TrailblazeDeviceId(udid, TrailblazeDevicePlatform.IOS)) },
  private val pause: (millis: Long) -> Unit = Thread::sleep,
  /** The lit screen's angle (0, 90, 180 or 270) from `axe displays --verbose`; null when AXe cannot say. */
  private val litScreenAngle: () -> Int? = { AxeCli.litScreenAngle(udid) },
) {

  /**
   * Turns the lit screen to [landscape] or portrait; false when it already was, true once it turned.
   * `axe rotate` turns a quarter turn at a time, so a screen already the right way up is left alone,
   * except one upside down when portrait is asked for, which is turned the rest of the way round
   * ([turnUpright]).
   * The screen can take a few reads to report its new shape. A turn that leaves the shape as it was
   * (from one landscape, a turn to upside down, which iPhone apps refuse) is followed by two turns
   * the other way: back to the start, then on to the other side. A turn AXe reports the app refused
   * ([refusedTurn]) moved nothing, so the next turn the other way goes straight to the other side.
   * When none of those reach [landscape], the app refuses it, and the turns made are undone, so the
   * device ends where it started. Every turn signals a screen change, even a failed one, since the
   * screen may have turned before the check gave up.
   */
  fun rotateTo(landscape: Boolean): Boolean {
    val wanted = if (landscape) "landscape" else "portrait"
    val before = litScreenIsLandscape() ?: error("Can't rotate: axe displays did not say which screen of $udid is lit.")
    if (before == landscape) {
      if (!landscape && litScreenAngle() == UPSIDE_DOWN) return turnUpright()
      Console.log("[LitScreenRotation] the screen is already $wanted")
      return false
    }
    var turned = false
    // Quarter turns left made so far, minus those right: what undoing them takes.
    var net = 0
    val turnStartedAt = System.currentTimeMillis()
    try {
      val first = nextTurn()
      listOf(first, first.opposite, first.opposite).forEach { direction ->
        val result = rotateScreen(direction)
        if (refusedTurn(result)) {
          // AXe could not tell whether the request reached the simulator, so look before going on.
          Console.log("[LitScreenRotation] the app refused a turn ${direction.axeArgument}")
          if (litScreenIsLandscape() == landscape) {
            turned = true
            return true
          }
          return@forEach
        }
        result.throwIfError("rotate")
        turned = true
        net += if (direction == QuarterTurns.Direction.LEFT) 1 else -1
        when (awaitShape(landscape)) {
          landscape -> return true
          null -> error("axe rotated, but axe displays could not read the screen of $udid afterwards, so whether it is $wanted is unknown.")
          else -> Unit
        }
      }
      // Back to where it started, so a refused rotation does not leave the device sideways.
      val back = if (net > 0) QuarterTurns.Direction.RIGHT else QuarterTurns.Direction.LEFT
      repeat(abs(net)) { rotateScreen(back).throwIfError("rotate back") }
    } finally {
      signalScreenChange()
      // A simctl recording keeps the shape it started with, so after a turn it shows the screen
      // sideways. The device turned even if the app refused to, so the video is told either way,
      // but not when no turn moved anything.
      if (turned) screenTurned(turnStartedAt)
    }
    error(
      "axe rotated, but the screen is still not $wanted. The app on screen may not support $wanted " +
        "(an iPhone home screen is portrait only).",
    )
  }

  /**
   * Turns the lit screen to [angle] degrees from upright, as `axe displays --verbose` reads it: 0 is
   * portrait, [LANDSCAPE_LEFT] the phone turned a quarter turn anticlockwise (`axe rotate left`, its
   * top to the left, as iOS names `landscapeLeft`), [LANDSCAPE_RIGHT] a quarter turn clockwise.
   * False when the screen is already there, true once it turned. From one landscape to the other
   * it turns twice the same way, through portrait, never upside down. AXe fails a turn the app
   * refuses with the same message as one it could not confirm reached the simulator
   * ([refusedTurn]), so the angle is read: a turn that landed counts, and one that did not undoes the
   * turns from where the screen reads now and fails, as the app does not support that side. When
   * AXe cannot read the angle the side cannot be chosen, so this turns by shape ([rotateTo]).
   */
  fun rotateToAngle(angle: Int): Boolean {
    require(angle == 0 || angle == LANDSCAPE_LEFT || angle == LANDSCAPE_RIGHT) { "Can't turn a screen to $angle°." }
    val start = litScreenAngle() ?: return rotateTo(landscape = angle != 0)
    if (start == angle) {
      Console.log("[LitScreenRotation] the screen is already at $angle°")
      return false
    }
    if (angle == 0 && start == UPSIDE_DOWN) return turnUpright()
    val turnStartedAt = System.currentTimeMillis()
    var moved = false
    try {
      var at = start
      for (direction in turnsBetween(start, angle)) {
        val result = rotateScreen(direction)
        val next = after(at, direction)
        if (refusedTurn(result)) {
          // AXe could not tell whether the request reached the simulator, so look before going on.
          if (awaitAngle(next)) {
            Console.log("[LitScreenRotation] a turn ${direction.axeArgument} AXe could not confirm reached $next°")
            moved = true
            at = next
            continue
          }
          val now = litScreenAngle() ?: at
          if (now != start) moved = true
          turnsBetween(now, start).forEach { rotateScreen(it).throwIfError("rotate back") }
          error("The app on the screen of $udid refused to turn to $angle° (a quarter turn ${direction.axeArgument} from $at°).")
        }
        result.throwIfError("rotate")
        moved = true
        at = next
        if (!awaitAngle(at)) error("axe rotated, but the screen of $udid does not read $at° afterwards.")
      }
      return true
    } finally {
      signalScreenChange()
      if (moved) screenTurned(turnStartedAt)
    }
  }

  /** Whether the lit screen reads [angle] within [READS] reads. */
  private fun awaitAngle(angle: Int): Boolean {
    repeat(READS) {
      if (litScreenAngle() == angle) return true
      pause(READ_INTERVAL_MS)
    }
    return false
  }

  /**
   * Turns an upside-down screen upright: two quarter turns the same way, through landscape. A first
   * turn the app refuses is tried the other way; an app that refuses both cannot be turned upright,
   * as it would have to pass through landscape.
   */
  private fun turnUpright(): Boolean {
    val turnStartedAt = System.currentTimeMillis()
    var turned = false
    try {
      val first = QuarterTurns.Direction.LEFT
      val way = listOf(first, first.opposite).firstOrNull { direction ->
        val result = rotateScreen(direction)
        if (refusedTurn(result)) return@firstOrNull false
        result.throwIfError("rotate")
        turned = true
        true
      } ?: error("The screen of $udid is upside down, and the app on it refuses landscape, so it cannot be turned upright.")
      rotateScreen(way).throwIfError("rotate")
      repeat(READS) {
        if (litScreenAngle() == 0) return true
        pause(READ_INTERVAL_MS)
      }
      error("axe rotated the upside-down screen of $udid twice, but it does not read upright.")
    } finally {
      signalScreenChange()
      if (turned) screenTurned(turnStartedAt)
    }
  }

  /** The lit screen's shape once it reads [landscape], else the last shape read; null when every read failed. */
  private fun awaitShape(landscape: Boolean): Boolean? {
    var last: Boolean? = null
    repeat(READS) {
      val read = litScreenIsLandscape()
      if (read == landscape) return read
      if (read != null) last = read
      pause(READ_INTERVAL_MS)
    }
    return last
  }

  private fun AxeCli.Result.throwIfError(label: String) {
    if (!success) error("axe $label failed (exit=$exitCode): ${stderr.trim()}")
  }

  internal companion object {
    /** `axe rotate left` from upright: LANDSCAPE_LEFT. */
    const val LANDSCAPE_LEFT = 270

    /** `axe rotate right` from upright: LANDSCAPE_RIGHT. */
    const val LANDSCAPE_RIGHT = 90

    /** Where a quarter turn [direction] from [angle] leaves the screen: left takes 0 to 270, right takes 0 to 90. */
    fun after(angle: Int, direction: QuarterTurns.Direction): Int =
      (angle + if (direction == QuarterTurns.Direction.LEFT) 270 else 90) % 360

    /**
     * The quarter turns from [from] to [to] degrees: one either way for a quarter turn, two the same
     * way for a half turn, through upright from one landscape to the other (from upside down, the
     * caller turns upright first).
     */
    fun turnsBetween(from: Int, to: Int): List<QuarterTurns.Direction> = when ((to - from + 360) % 360) {
      0 -> emptyList()
      90 -> listOf(QuarterTurns.Direction.RIGHT)
      270 -> listOf(QuarterTurns.Direction.LEFT)
      else -> List(2) { if (from == LANDSCAPE_LEFT) QuarterTurns.Direction.RIGHT else QuarterTurns.Direction.LEFT }
    }

    /**
     * AXe 2.1+ fails a turn the app on screen does not follow, with this message, rather than
     * turning the device and leaving the screen as it was.
     */
    private fun refusedTurn(result: AxeCli.Result): Boolean =
      !result.success && "rotation did not complete" in (result.stderr + result.stdout)

    private const val READS = 8
    private const val UPSIDE_DOWN = 180
    private const val READ_INTERVAL_MS = 250L
    private const val READ_TIMEOUT_SECONDS = 5L
  }
}
