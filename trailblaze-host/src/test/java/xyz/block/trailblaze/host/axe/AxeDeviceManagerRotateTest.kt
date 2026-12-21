package xyz.block.trailblaze.host.axe

import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.Test
import xyz.block.trailblaze.host.ios.IosDriverAction

/**
 * `axe rotate` turns the device a quarter turn at a time, so a rotation reads which
 * way up it is first, turns only when it must, and checks the screen took the new shape.
 */
class AxeDeviceManagerRotateTest {

  /** Whether `axe displays` reports the lit screen landscape, one answer per read; the last repeats. */
  private val landscapeReads = ArrayDeque<Boolean?>()
  private var rotations = 0
  private var turnsTold = 0
  private var screenChanges = 0
  private var describeUiCalls = 0
  private var rotateResult = AxeCli.Result(exitCode = 0, stdout = "", stderr = "")
  private val turnsMade = mutableListOf<QuarterTurns.Direction>()
  private var nextDirection = QuarterTurns.Direction.LEFT

  /**
   * A device that turns the way it is told: [angle] is quarter turns left of portrait (0 portrait,
   * 1 and 3 landscape, 2 upside down), and the app on screen follows only to [appAngles].
   */
  private class Device(var angle: Int, private val appAngles: Set<Int>, private val axeRefuses: Boolean = false) {
    private var appAngle = angle
    val landscape: Boolean get() = appAngle % 2 != 0

    private fun next(direction: QuarterTurns.Direction) =
      Math.floorMod(angle + if (direction == QuarterTurns.Direction.LEFT) 1 else -1, 4)

    /** AXe 2.1+ fails a turn the app would not follow, and the device stays put. */
    fun refuses(direction: QuarterTurns.Direction) = axeRefuses && next(direction) !in appAngles

    fun turn(direction: QuarterTurns.Direction) {
      angle = next(direction)
      if (angle in appAngles) appAngle = angle
    }
  }

  /** When set, `axe displays` and `axe rotate` act on this device rather than [landscapeReads]. */
  private var device: Device? = null

  private val tree = """
    [{"role": "AXApplication", "type": "Application", "AXLabel": "Settings",
      "frame": {"x": 0, "y": 0, "width": 669, "height": 951},
      "children": [
        {"role": "AXButton", "type": "Button", "AXLabel": "General", "frame": {"x": 16, "y": 300, "width": 300, "height": 44}},
        {"role": "AXButton", "type": "Button", "AXLabel": "Privacy", "frame": {"x": 16, "y": 360, "width": 300, "height": 44}},
        {"role": "AXButton", "type": "Button", "AXLabel": "Display", "frame": {"x": 16, "y": 420, "width": 300, "height": 44}}
      ]}]
  """.trimIndent()

  private val manager = AxeDeviceManager(
    udid = "rotate-sim",
    deviceWidth = 669,
    deviceHeight = 951,
    screenEpoch = { 0L },
    litScreenSize = { null },
    describeUi = { describeUiCalls++; AxeCli.Result(exitCode = 0, stdout = tree, stderr = "") },
    litScreenIsLandscape = {
      device?.landscape ?: if (landscapeReads.size > 1) landscapeReads.removeFirst() else landscapeReads.firstOrNull()
    },
    nextTurn = { nextDirection },
    rotateScreen = { direction ->
      rotations++
      turnsMade += direction
      if (device?.refuses(direction) == true) {
        REFUSED
      } else {
        if (rotateResult.success) device?.turn(direction)
        rotateResult
      }
    },
    screenTurned = { turnsTold++ },
    signalScreenChange = { screenChanges++ },
    pause = {},
    // `axe displays --verbose`: a quarter turn left reads rot270, as on a real Duo.
    litScreenAngle = { device?.let { Math.floorMod(-it.angle * 90, 360) } ?: 0 },
  )

  @Test
  fun `a portrait screen turns to landscape and waits until it reports landscape`() {
    landscapeReads += listOf(false, false, true)

    manager.execute(IosDriverAction.SetOrientation(landscape = true))

    assertEquals(1, rotations)
    assertEquals(1, turnsTold, "the video is told the screen turned")
    assertEquals(1, screenChanges, "the screen changed size")
  }

  @Test
  fun `a screen already the asked way up is not turned, and owes no settle`() {
    landscapeReads += true

    manager.execute(IosDriverAction.SetOrientation(landscape = true))
    describeUiCalls = 0
    manager.execute(IosDriverAction.WaitForSettle(timeoutMs = 2_000))

    assertEquals(0, rotations)
    assertEquals(0, turnsTold)
    assertEquals(0, screenChanges)
    assertTrue(describeUiCalls <= 2, "a still screen settles in a read or two, not the whole timeout: $describeUiCalls reads")
  }

  @Test
  fun `from the landscape a turn would take upside down, it turns back past the start to portrait`() {
    // An earlier process left the phone a quarter turn left, and this one counts from zero, so its
    // first turn goes on round to upside down, which an iPhone app refuses.
    device = Device(angle = 1, appAngles = setOf(0, 1, 3))
    nextDirection = QuarterTurns.Direction.LEFT

    manager.execute(IosDriverAction.SetOrientation(landscape = false))

    assertEquals(listOf(QuarterTurns.Direction.LEFT, QuarterTurns.Direction.RIGHT, QuarterTurns.Direction.RIGHT), turnsMade)
    assertEquals(0, device!!.angle, "portrait")
  }

  @Test
  fun `portrait on an upside-down screen turns it the rest of the way round, through landscape`() {
    device = Device(angle = 2, appAngles = setOf(0, 1, 2, 3))

    manager.execute(IosDriverAction.SetOrientation(landscape = false))

    assertEquals(listOf(QuarterTurns.Direction.LEFT, QuarterTurns.Direction.LEFT), turnsMade)
    assertEquals(0, device!!.angle, "upright")
    assertEquals(1, turnsTold)
  }

  @Test
  fun `an upside-down screen whose app refuses one landscape turns upright through the other`() {
    device = Device(angle = 2, appAngles = setOf(0, 1, 2), axeRefuses = true)

    manager.execute(IosDriverAction.SetOrientation(landscape = false))

    assertEquals(listOf(QuarterTurns.Direction.LEFT, QuarterTurns.Direction.RIGHT, QuarterTurns.Direction.RIGHT), turnsMade)
    assertEquals(0, device!!.angle, "upright")
  }

  @Test
  fun `a turn AXe says the app refused moves nothing, so one turn the other way reaches the shape`() {
    // Measured on a Duo: a boxed app refused a turn left from its upright pose but took one right.
    device = Device(angle = 0, appAngles = setOf(0, 3), axeRefuses = true)
    nextDirection = QuarterTurns.Direction.LEFT

    manager.execute(IosDriverAction.SetOrientation(landscape = true))

    assertEquals(listOf(QuarterTurns.Direction.LEFT, QuarterTurns.Direction.RIGHT), turnsMade)
    assertEquals(3, device!!.angle)
    assertEquals(1, turnsTold)
  }

  @Test
  fun `when AXe says the app refuses every turn, it fails naming the app and turns nothing back`() {
    device = Device(angle = 0, appAngles = setOf(0), axeRefuses = true)

    val failure = assertFailsWith<IllegalStateException> {
      manager.execute(IosDriverAction.SetOrientation(landscape = true))
    }

    assertTrue("may not support landscape" in failure.message.orEmpty(), failure.message)
    assertEquals(3, rotations, "each way tried, and no turn back since none moved")
    assertEquals(0, device!!.angle)
    assertEquals(0, turnsTold)
  }

  @Test
  fun `a device that turned while its app stayed put still tells the video`() {
    device = Device(angle = 0, appAngles = setOf(0))

    assertFailsWith<IllegalStateException> { manager.execute(IosDriverAction.SetOrientation(landscape = true)) }

    assertEquals(1, turnsTold)
  }

  @Test
  fun `a turn AXe refuses tells the video nothing, since nothing moved`() {
    landscapeReads += false
    rotateResult = AxeCli.Result(exitCode = 1, stdout = "", stderr = "rotate failed")

    assertFailsWith<IllegalStateException> { manager.execute(IosDriverAction.SetOrientation(landscape = true)) }

    assertEquals(0, turnsTold)
  }

  @Test
  fun `a turn that reaches the asked shape at once makes no more turns`() {
    device = Device(angle = 3, appAngles = setOf(0, 1, 3))
    nextDirection = QuarterTurns.Direction.LEFT

    manager.execute(IosDriverAction.SetOrientation(landscape = false))

    assertEquals(listOf(QuarterTurns.Direction.LEFT), turnsMade)
    assertEquals(0, device!!.angle)
  }

  @Test
  fun `a screen that never takes the new shape fails, naming the app, and the device ends where it started`() {
    device = Device(angle = 0, appAngles = setOf(0)) // the app on screen is portrait only

    val failure = assertFailsWith<IllegalStateException> {
      manager.execute(IosDriverAction.SetOrientation(landscape = true))
    }

    assertTrue("may not support landscape" in failure.message.orEmpty(), failure.message)
    assertEquals(0, device!!.angle, "turned back, so the refused turn does not leave the device sideways")
    assertEquals(1, screenChanges, "the device did turn, so cached sizes are dropped")
  }

  @Test
  fun `a turn whose screen can no longer be read fails as a read failure, not the app's`() {
    landscapeReads += listOf(false, null)

    val failure = assertFailsWith<IllegalStateException> {
      manager.execute(IosDriverAction.SetOrientation(landscape = true))
    }

    assertTrue("could not read" in failure.message.orEmpty(), failure.message)
    assertEquals(1, rotations)
    assertEquals(1, screenChanges, "the screen may have turned")
  }

  @Test
  fun `AXe refusing to rotate fails with its reason`() {
    landscapeReads += false
    rotateResult = AxeCli.Result(exitCode = 1, stdout = "", stderr = "rotate works on the iPhone Duo and physical devices only")

    val failure = assertFailsWith<IllegalStateException> {
      manager.execute(IosDriverAction.SetOrientation(landscape = true))
    }

    assertTrue("physical devices only" in failure.message.orEmpty(), failure.message)
  }

  @Test
  fun `a screen AXe cannot read is not turned blind`() {
    landscapeReads += null

    assertFailsWith<IllegalStateException> { manager.execute(IosDriverAction.SetOrientation(landscape = false)) }
    assertEquals(0, rotations)
  }

  @Test
  fun `the rotate command turns the simulator the way it is told`() {
    assertEquals(listOf("rotate", "left", "--udid", "sim"), AxeCli.rotateArgs("sim", QuarterTurns.Direction.LEFT).drop(1))
    assertEquals(listOf("rotate", "right", "--udid", "sim"), AxeCli.rotateArgs("sim", QuarterTurns.Direction.RIGHT).drop(1))
  }

  @Test
  fun `turns go back the way they came, so the device never ends up more than a quarter turn round`() {
    val turns = QuarterTurns()
    val made = List(4) { turns.next("sim").also { turns.record("sim", it) } }

    assertEquals(
      listOf(QuarterTurns.Direction.LEFT, QuarterTurns.Direction.RIGHT, QuarterTurns.Direction.LEFT, QuarterTurns.Direction.RIGHT),
      made,
    )
    assertEquals(QuarterTurns.Direction.LEFT, turns.next("other-sim"), "each simulator is counted on its own")
  }

  private companion object {
    /** What AXe 2.1 answers for a turn the app on screen does not follow. */
    val REFUSED = AxeCli.Result(
      exitCode = 1,
      stdout = "",
      stderr = "Error: The rotation did not complete. The request may have reached the simulator; it was not repeated.",
    )
  }
}
