package xyz.block.trailblaze.host.axe

import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import org.junit.Test

/** Each landscape is its own side of an iPhone Duo: LANDSCAPE_LEFT reads 270°, LANDSCAPE_RIGHT 90°. */
class LitScreenRotationTest {

  /** The lit screen's angle from upright, as `axe displays --verbose` reads it, or null when AXe cannot say. */
  private var angle: Int? = 0

  /** The angles the app on screen follows; AXe fails a turn to any other. */
  private var appAngles = setOf(0, 90, 270)

  /** Angles AXe turns to but cannot confirm, failing the turn as it does one the app refused. */
  private var unconfirmedAngles = emptySet<Int>()

  private val turns = mutableListOf<QuarterTurns.Direction>()
  private var videoTold = 0
  private var screenChanges = 0

  private val rotation = LitScreenRotation(
    udid = "duo",
    // With no angle to read, the screen reads landscape by its shape.
    litScreenIsLandscape = { angle?.let { it % 180 != 0 } ?: true },
    nextTurn = { QuarterTurns.Direction.LEFT },
    rotateScreen = { direction ->
      val next = LitScreenRotation.after(angle ?: 0, direction)
      if (angle != null && next !in appAngles) {
        REFUSED
      } else {
        turns += direction
        if (angle != null) angle = next
        if (next in unconfirmedAngles) REFUSED else AxeCli.Result(exitCode = 0, stdout = "", stderr = "")
      }
    },
    screenTurned = { videoTold++ },
    signalScreenChange = { screenChanges++ },
    pause = {},
    litScreenAngle = { angle },
  )

  @Test
  fun `LANDSCAPE_LEFT is a quarter turn left, LANDSCAPE_RIGHT a quarter turn right`() {
    rotation.rotateToAngle(LitScreenRotation.LANDSCAPE_LEFT)
    assertEquals(270, angle)
    rotation.rotateToAngle(0)
    rotation.rotateToAngle(LitScreenRotation.LANDSCAPE_RIGHT)

    assertEquals(90, angle)
    assertEquals(listOf(QuarterTurns.Direction.LEFT, QuarterTurns.Direction.RIGHT, QuarterTurns.Direction.RIGHT), turns)
    assertEquals(3, videoTold)
  }

  @Test
  fun `from one landscape to the other it turns through portrait, never upside down`() {
    angle = 90

    rotation.rotateToAngle(LitScreenRotation.LANDSCAPE_LEFT)
    assertEquals(listOf(QuarterTurns.Direction.LEFT, QuarterTurns.Direction.LEFT), turns)
    assertEquals(270, angle)

    turns.clear()
    rotation.rotateToAngle(LitScreenRotation.LANDSCAPE_RIGHT)
    assertEquals(listOf(QuarterTurns.Direction.RIGHT, QuarterTurns.Direction.RIGHT), turns)
    assertEquals(90, angle)
  }

  @Test
  fun `a screen already at the angle is not turned`() {
    angle = 270

    assertEquals(false, rotation.rotateToAngle(LitScreenRotation.LANDSCAPE_LEFT))
    assertEquals(emptyList(), turns)
    assertEquals(0, videoTold)
  }

  @Test
  fun `portrait on an upside-down screen turns it the rest of the way round`() {
    angle = 180

    rotation.rotateToAngle(0)

    assertEquals(0, angle)
    assertEquals(2, turns.size)
  }

  @Test
  fun `an app that refuses the side asked for fails, and the device ends where it started`() {
    // From LANDSCAPE_RIGHT the first turn reaches portrait; the app refuses the second, to LANDSCAPE_LEFT.
    angle = 90
    appAngles = setOf(0, 90)

    val failure = assertFailsWith<IllegalStateException> { rotation.rotateToAngle(LitScreenRotation.LANDSCAPE_LEFT) }

    assertEquals(true, "refused to turn to 270°" in failure.message.orEmpty(), failure.message)
    assertEquals(90, angle)
    assertEquals(listOf(QuarterTurns.Direction.LEFT, QuarterTurns.Direction.RIGHT), turns)
    assertEquals(1, screenChanges)
  }

  @Test
  fun `a turn AXe could not confirm but that landed counts, so the device is not turned back`() {
    angle = 90
    unconfirmedAngles = setOf(270)

    assertEquals(true, rotation.rotateToAngle(LitScreenRotation.LANDSCAPE_LEFT))

    assertEquals(270, angle)
    assertEquals(listOf(QuarterTurns.Direction.LEFT, QuarterTurns.Direction.LEFT), turns)
    assertEquals(1, videoTold)
  }

  @Test
  fun `when AXe cannot read the angle, the side cannot be chosen, so it turns by shape`() {
    angle = null

    rotation.rotateToAngle(LitScreenRotation.LANDSCAPE_RIGHT)

    assertEquals(emptyList(), turns, "already landscape by shape, so nothing turned")
  }

  @Test
  fun `a quarter turn left from upright reads 270 and right reads 90, as measured on a Duo`() {
    assertEquals(270, LitScreenRotation.after(0, QuarterTurns.Direction.LEFT))
    assertEquals(90, LitScreenRotation.after(0, QuarterTurns.Direction.RIGHT))
    assertEquals(0, LitScreenRotation.after(90, QuarterTurns.Direction.LEFT))
    assertEquals(emptyList(), LitScreenRotation.turnsBetween(90, 90))
  }

  private companion object {
    val REFUSED = AxeCli.Result(
      exitCode = 1,
      stdout = "",
      stderr = "Error: The rotation did not complete. The request may have reached the simulator; it was not repeated.",
    )
  }
}
