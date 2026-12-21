package xyz.block.trailblaze.host.axe

import java.util.concurrent.ConcurrentHashMap

/**
 * Which way to turn each simulator next.
 *
 * `axe rotate` turns the device a quarter turn left or right of wherever it is, and nothing says how
 * far it has turned. Always turning left takes it on round: portrait, the other landscape, upside
 * down. An open iPhone Duo held upright shows its inner screen landscape, so a third turn left leaves
 * the phone sideways, and folding it then shows the cover sideways too. Turning back the way it last
 * went keeps the device within a quarter turn of where it started, and still flips the screen's
 * shape every time.
 *
 * The lit screen's angle, when AXe reports it ([AxeDisplays.angleOf]), decides: a screen turned
 * left (270) turns back right, one turned right (90) turns back left, and an upright one turns left.
 * So a pose an earlier process left is turned back too, rather than on to upside down, which an
 * iPhone app on the inner screen can accept and which still reads as portrait. Otherwise (no angle,
 * or upside down) the turns this process made decide. When a turn leaves the shape unchanged (from one
 * landscape, a turn the app refuses, such as to upside down), the caller turns back twice, past
 * where it started, to reach the other shape.
 */
class QuarterTurns {

  enum class Direction(val axeArgument: String) {
    LEFT("left"),
    RIGHT("right"),
    ;

    val opposite: Direction get() = if (this == LEFT) RIGHT else LEFT
  }

  /** Quarter turns left of where each simulator started, minus those right. */
  private val turns = ConcurrentHashMap<String, Int>()

  fun next(udid: String): Direction = if ((turns[udid] ?: 0) > 0) Direction.RIGHT else Direction.LEFT

  /** [next], from the lit screen's [angle] in degrees when that decides it. */
  fun next(udid: String, angle: Int?): Direction = when (angle) {
    0, 90 -> Direction.LEFT
    270 -> Direction.RIGHT
    else -> next(udid)
  }

  /** Records a turn `axe rotate` made. */
  fun record(udid: String, direction: Direction) {
    turns.merge(udid, if (direction == Direction.LEFT) 1 else -1, Int::plus)
  }
}
