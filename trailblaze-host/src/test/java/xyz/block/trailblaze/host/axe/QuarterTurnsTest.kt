package xyz.block.trailblaze.host.axe

import kotlin.test.Test
import kotlin.test.assertEquals
import xyz.block.trailblaze.host.axe.QuarterTurns.Direction

class QuarterTurnsTest {

  private val udid = "duo"

  @Test
  fun `a screen turned left turns back right, even when this process never turned it`() {
    // A fresh daemon counts nothing, so by count alone it would turn left on to upside down.
    assertEquals(Direction.RIGHT, QuarterTurns().next(udid, angle = 270))
  }

  @Test
  fun `a screen turned right, or upright, turns left`() {
    val turns = QuarterTurns().apply { record(udid, Direction.LEFT) }

    assertEquals(Direction.LEFT, turns.next(udid, angle = 90))
    assertEquals(Direction.LEFT, turns.next(udid, angle = 0))
  }

  @Test
  fun `without an angle, or upside down, the turns this process made decide`() {
    val turns = QuarterTurns().apply { record(udid, Direction.LEFT) }

    assertEquals(Direction.RIGHT, turns.next(udid, angle = null))
    assertEquals(Direction.RIGHT, turns.next(udid, angle = 180))
    assertEquals(Direction.LEFT, QuarterTurns().next(udid, angle = null))
  }
}
