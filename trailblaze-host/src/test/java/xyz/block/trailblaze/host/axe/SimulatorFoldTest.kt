package xyz.block.trailblaze.host.axe

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import xyz.block.trailblaze.host.axe.SimulatorFold.Outcome

/**
 * Folding an iPhone Duo: how `axe displays` output is read, which `axe` commands each state runs,
 * and what a session start does for a Duo and for every other simulator.
 */
class SimulatorFoldTest {

  private val udid = "2E1B7C0A-0000-4000-8000-000000000001"

  private val closedDuo = """
    iPhone Duo  $udid
    Hinge   0°, closed

    Active  outer  466×678 pt @3x  portrait
            id 1   11111111-1111-4111-8111-111111111111
    Off     inner  1000×1100 pt @3x
            id 3   33333333-3333-4333-8333-333333333333
  """.trimIndent()

  private val openDuo = """
    iPhone Duo  $udid
    Hinge   180°, open

    Active  inner  1000×1100 pt @3x  portrait
            id 3   33333333-3333-4333-8333-333333333333
    Off     outer  466×678 pt @3x
            id 1   11111111-1111-4111-8111-111111111111
  """.trimIndent()

  private val tabletopDuo = openDuo.replace("180°, open", "90°, partially open")

  private val plainIphone = """
    iPhone 17  $udid

    Active  main   402×874 pt @3x  portrait
            id 1   11111111-1111-4111-8111-111111111111
  """.trimIndent()

  /** Plays back `axe displays` outputs in order and records every call it is asked to make. */
  private class FakeAxe(
    private val displaysOutputs: List<String>,
    private val unavailable: String? = null,
    private val hingeExitCode: Int = 0,
    private val hingeError: String = "",
  ) : SimulatorFold.Axe {
    val calls = mutableListOf<String>()
    private var reads = 0

    override fun unavailableReason(): String? {
      calls += "availability"
      return unavailable
    }

    /** A [FAILED_READ] entry answers as AXe does while the screens are still changing. */
    override fun displays(udid: String): AxeCli.Result {
      calls += "displays"
      val output = displaysOutputs[minOf(reads++, displaysOutputs.lastIndex)]
      return if (output == FAILED_READ) {
        AxeCli.Result(1, "", "screensDidNotSettle: The screens were still changing after 3 s. Read them again.")
      } else {
        AxeCli.Result(0, output, "")
      }
    }

    override fun hingeSet(udid: String, state: FoldState): AxeCli.Result {
      calls += "hinge ${state.name}"
      clock += 1_000
      return AxeCli.Result(hingeExitCode, "", hingeError)
    }

    /** Simulators [displays] showed to have more than one screen. */
    val multiScreen = mutableSetOf<String>()

    override fun foundScreens(udid: String) {
      multiScreen += udid
    }

    /** The displays [SimulatorFold] said lit, in order. */
    val lit = mutableListOf<Int>()

    /** When [SimulatorFold] said each of [lit]'s hinge moves began, null where it did not move. */
    val movedAt = mutableListOf<Long?>()

    /** The host clock: [NOW] until the hinge moves, later after. */
    var clock = NOW

    override fun now() = clock

    override fun screenLit(udid: String, displayId: Int, movedAtMs: Long?) {
      lit += displayId
      movedAt += movedAtMs
    }

    override fun pause(millis: Long) {
      calls += "pause"
    }

    override fun forgetLitScreen(udid: String) {
      calls += "forget"
    }
  }

  private companion object {
    const val FAILED_READ = "<failed read>"
    const val NOW = 1_795_319_850_000L
    const val DUO = SimulatorFold.FOLDABLE_DEVICE_TYPE
  }

  // --- reading `axe displays` ---

  @Test
  fun `the lit screen's angle comes from the verbose active panel, whatever the key order`() {
    // Trimmed from `axe displays --verbose` on a Duo whose cover came back turned left.
    val turnedLeft = """
      {"activePanel": {"active": true, "identity": {"displayID": 1}, "currentOrientation": "rot270",
        "nativeOrientation": "rot0"},
       "panels": [{"currentOrientation": "rot0", "identity": {"displayID": 3}}]}
    """.trimIndent()

    assertEquals(270, AxeDisplays.angleOf(turnedLeft))
    assertEquals(0, AxeDisplays.angleOf("""{"activePanel": {"currentOrientation": "rot0"}}"""))
  }

  @Test
  fun `no active panel, an unknown angle, or text output has no angle`() {
    assertNull(AxeDisplays.angleOf("""{"panels": [{"currentOrientation": "rot90"}]}"""))
    assertNull(AxeDisplays.angleOf("""{"activePanel": {"currentOrientation": "rot45"}}"""))
    assertNull(AxeDisplays.angleOf(closedDuo))
  }

  @Test
  fun `a closed Duo has two screens, the cover lit and the hinge shut`() {
    val displays = AxeDisplays.parse(closedDuo)!!
    assertEquals(2, displays.screenCount)
    assertEquals(FoldScreen.COVER, displays.lit)
    assertEquals(true, displays.hingeClosed)
  }

  @Test
  fun `an open Duo has the inner screen lit and the hinge not shut`() {
    val displays = AxeDisplays.parse(openDuo)!!
    assertEquals(2, displays.screenCount)
    assertEquals(FoldScreen.INNER, displays.lit)
    assertEquals(false, displays.hingeClosed)
  }

  @Test
  fun `a hinge part way open is not closed, it is tabletop, and every screen read says so`() {
    val displays = AxeDisplays.parse(tabletopDuo)!!
    assertEquals(false, displays.hingeClosed)
    assertEquals(FoldState.TABLETOP, displays.hinge)
    assertEquals(FoldState.TABLETOP, displays.litScreen?.hinge)
    assertEquals(FoldState.OPEN, AxeDisplays.parse(openDuo)?.litScreen?.hinge)
    assertEquals(FoldState.CLOSED, AxeDisplays.parse(closedDuo)?.hinge)
  }

  @Test
  fun `a one-screen simulator has one screen, no known lit role and no hinge`() {
    val displays = AxeDisplays.parse(plainIphone)!!
    assertEquals(1, displays.screenCount)
    assertNull(displays.lit)
    assertNull(displays.hingeClosed)
  }

  @Test
  fun `a closed Duo's lit screen is the cover, display 1, shown portrait`() {
    val lit = AxeDisplays.parse(closedDuo)!!.litScreen!!
    assertEquals(1, AxeDisplays.parse(closedDuo)!!.litDisplayId)
    assertEquals("outer", lit.role)
    assertEquals("portrait", lit.orientation)
  }

  @Test
  fun `an open Duo's lit screen is the inner one, display 3, and a landscape one reads as landscape`() {
    val open = AxeDisplays.parse(openDuo)!!
    assertEquals(3, open.litDisplayId)
    assertEquals(listOf(3, 1), open.screens.map { it.displayId })

    val landscape = AxeDisplays.parse(
      """
      iPhone Duo  $udid
      Hinge   180°, open

      Off     outer  466×678 pt @3x
              id 1   11111111-1111-4111-8111-111111111111
      Active  inner  951×669 pt @3x  landscape
              id 3   33333333-3333-4333-8333-333333333333
      """.trimIndent(),
    )!!
    assertEquals(3, landscape.litDisplayId)
    assertEquals(false, landscape.hingeClosed)
    assertEquals("landscape", landscape.litScreen!!.orientation)
  }

  @Test
  fun `the output AXe 2_1_1 prints for an open Duo, trailing flag and all, reads as the inner screen`() {
    // Verbatim from a live iPhone Duo on iOS 27.1, apart from the ids.
    val live = AxeDisplays.parse(
      """
      iPhone Duo  $udid
      Hinge   180°, open

      Active  inner  951×669 pt @3x  landscape, off
              id 3   33333333-3333-4333-8333-333333333333
      Off     outer  466×678 pt @3x
              id 1   11111111-1111-4111-8111-111111111111
      """.trimIndent(),
    )!!

    assertEquals(FoldScreen.INNER, live.lit)
    assertEquals(3, live.litDisplayId)
    assertEquals(listOf(3, 1), live.screens.map { it.displayId })
    assertEquals(listOf("landscape", null), live.screens.map { it.orientation })
    assertEquals(951.0 to 669.0, live.litScreen!!.let { it.widthPt to it.heightPt })
  }

  @Test
  fun `a screen with no id line, or no lit screen, names no display`() {
    val noId = AxeDisplays.parse("Active  outer  466×678 pt @3x  portrait\nOff     inner  1000×1100 pt @3x")!!
    assertNull(noId.litDisplayId)
    assertEquals(FoldScreen.COVER, noId.lit)

    val noneLit = AxeDisplays.parse(closedDuo.replace("Active", "Off   "))!!
    assertNull(noneLit.litScreen)
    assertNull(noneLit.litDisplayId)
  }

  @Test
  fun `output with no screen line is not displays output`() {
    assertNull(AxeDisplays.parse("Error: --udid must be a simulator UDID."))
  }

  // --- the axe commands ---

  @Test
  fun `each state moves the hinge with its own axe argument`() {
    assertEquals(
      mapOf("CLOSED" to "closed", "TABLETOP" to "tabletop", "OPEN" to "open"),
      FoldState.entries.associate { it.name to AxeCli.hingeSetArgs(udid, it).drop(1).let { args -> args[2] } },
    )
    assertEquals(
      listOf("hinge", "set", "open", "--no-wait", "--udid", udid),
      AxeCli.hingeSetArgs(udid, FoldState.OPEN).drop(1),
    )
    assertEquals(listOf("displays", "--udid", udid), AxeCli.displaysArgs(udid).drop(1))
  }

  @Test
  fun `a state decodes in any case`() {
    val json = kotlinx.serialization.json.Json
    assertEquals(FoldState.TABLETOP, json.decodeFromString<FoldState>("\"tabletop\""))
    assertEquals(FoldState.OPEN, json.decodeFromString<FoldState>("\"Open\""))
  }

  // --- set ---

  @Test
  fun `opening a Duo moves the hinge and confirms the inner screen is lit`() {
    val axe = FakeAxe(listOf(closedDuo, openDuo))

    val outcome = SimulatorFold.set(udid, FoldState.OPEN, axe)

    assertIs<Outcome.Done>(outcome)
    assertTrue("inner screen is lit" in outcome.message, outcome.message)
    assertEquals(
      listOf("availability", "displays", "forget", "hinge OPEN", "forget", "availability", "displays"),
      axe.calls,
    )
  }

  @Test
  fun `every hinge move forgets the screen screenshots remember, before and after, even when it fails`() {
    // A capture after an unfold must not keep naming the screen that was lit before it.
    val moved = FakeAxe(listOf(openDuo, closedDuo))
    SimulatorFold.set(udid, FoldState.CLOSED, moved)
    assertEquals(listOf("forget", "hinge CLOSED", "forget"), moved.calls.filter { it == "forget" || it.startsWith("hinge") })

    val refused = FakeAxe(listOf(openDuo), hingeExitCode = 1, hingeError = "hinge refused")
    assertIs<Outcome.Failed>(SimulatorFold.set(udid, FoldState.CLOSED, refused))
    assertEquals(listOf("forget", "hinge CLOSED", "forget"), refused.calls.filter { it == "forget" || it.startsWith("hinge") })
  }

  @Test
  fun `a read that shows two screens marks the simulator multi-screen, and one screen does not`() {
    val duo = FakeAxe(listOf(closedDuo))
    val iphone = FakeAxe(listOf(plainIphone))

    SimulatorFold.closeForSessionStart(udid, deviceType = null, axe = duo)
    SimulatorFold.closeForSessionStart(udid, deviceType = null, axe = iphone)

    assertEquals(setOf(udid), duo.multiScreen)
    assertEquals(emptySet(), iphone.multiScreen)
  }

  @Test
  fun `a fold says which display lit once it settles, so video can follow it`() {
    val opening = FakeAxe(listOf(closedDuo, openDuo))
    val closing = FakeAxe(listOf(openDuo, closedDuo))
    val alreadyClosed = FakeAxe(listOf(closedDuo))

    SimulatorFold.set(udid, FoldState.OPEN, opening)
    SimulatorFold.set(udid, FoldState.CLOSED, closing)
    SimulatorFold.closeForSessionStart(udid, DUO, alreadyClosed)

    assertEquals(listOf(3), opening.lit)
    assertEquals(listOf(1), closing.lit)
    assertEquals(listOf(1), alreadyClosed.lit)
  }

  @Test
  fun `a fold says when the hinge began to move, so video can drop the old screen going dark`() {
    val closing = FakeAxe(listOf(openDuo, closedDuo))
    val alreadyClosed = FakeAxe(listOf(closedDuo))

    SimulatorFold.set(udid, FoldState.CLOSED, closing)
    SimulatorFold.closeForSessionStart(udid, DUO, alreadyClosed)

    // Before the hinge moved, not when the lit screen was confirmed afterwards.
    assertEquals(listOf<Long?>(NOW), closing.movedAt)
    assertEquals(listOf<Long?>(null), alreadyClosed.movedAt)
  }

  @Test
  fun `a fold that leaves the wrong screen lit says nothing lit`() {
    val axe = FakeAxe(listOf(closedDuo))

    assertIs<Outcome.Failed>(SimulatorFold.set(udid, FoldState.OPEN, axe))
    assertEquals(emptyList(), axe.lit)
  }

  @Test
  fun `closing a Duo confirms the cover screen is lit`() {
    val outcome = SimulatorFold.set(udid, FoldState.CLOSED, FakeAxe(listOf(openDuo, closedDuo)))

    assertIs<Outcome.Done>(outcome)
    assertTrue("cover screen is lit" in outcome.message, outcome.message)
  }

  @Test
  fun `a screen that lights a moment late is waited for, not retried`() {
    val axe = FakeAxe(listOf(openDuo, openDuo, closedDuo))

    val outcome = SimulatorFold.set(udid, FoldState.CLOSED, axe)

    assertIs<Outcome.Done>(outcome)
    assertEquals(listOf("hinge CLOSED"), axe.calls.filter { it.startsWith("hinge") })
    assertEquals(1, axe.calls.count { it == "pause" })
  }

  @Test
  fun `a screen that never lights is recovered by opening fully and setting the state again`() {
    // After CLOSED the inner screen stays lit for the whole poll; after open then CLOSED the cover lights.
    val stuck = List(13) { openDuo }
    val axe = FakeAxe(listOf(openDuo) + stuck + listOf(closedDuo))

    val outcome = SimulatorFold.set(udid, FoldState.CLOSED, axe)

    assertIs<Outcome.Done>(outcome)
    assertEquals(listOf("hinge CLOSED", "hinge OPEN", "hinge CLOSED"), axe.calls.filter { it.startsWith("hinge") })
    assertEquals(12, axe.calls.count { it == "pause" })
    assertEquals(listOf<Long?>(NOW + 1_000), axe.movedAt, "the old screen stayed lit through the failed try, so video keeps it until the retry")
  }

  @Test
  fun `a screen that still does not light after recovery fails with a clear message`() {
    val axe = FakeAxe(listOf(openDuo))

    val outcome = SimulatorFold.set(udid, FoldState.CLOSED, axe)

    assertIs<Outcome.Failed>(outcome)
    assertTrue("inner screen is lit instead of the cover one" in outcome.message, outcome.message)
    assertTrue("after opening fully" in outcome.message, outcome.message)
    assertEquals(listOf("hinge CLOSED", "hinge OPEN", "hinge CLOSED"), axe.calls.filter { it.startsWith("hinge") })
  }

  @Test
  fun `opening has no longer way round, so a dark inner screen fails without a retry`() {
    val axe = FakeAxe(listOf(closedDuo))

    val outcome = SimulatorFold.set(udid, FoldState.OPEN, axe)

    assertIs<Outcome.Failed>(outcome)
    assertEquals(listOf("hinge OPEN"), axe.calls.filter { it.startsWith("hinge") })
  }

  @Test
  fun `a read that fails while the screens settle is read again`() {
    val axe = FakeAxe(listOf(openDuo, FAILED_READ, FAILED_READ, closedDuo))

    val outcome = SimulatorFold.set(udid, FoldState.CLOSED, axe)

    assertIs<Outcome.Done>(outcome)
    assertEquals(listOf("hinge CLOSED"), axe.calls.filter { it.startsWith("hinge") })
  }

  @Test
  fun `screens that never read back fail with axe's own words`() {
    val outcome = SimulatorFold.set(udid, FoldState.CLOSED, FakeAxe(listOf(openDuo, FAILED_READ)))

    assertIs<Outcome.Failed>(outcome)
    assertTrue("screensDidNotSettle" in outcome.message, outcome.message)
  }

  @Test
  fun `a dark inner screen says no recovery was tried, since opening has none`() {
    val outcome = SimulatorFold.set(udid, FoldState.OPEN, FakeAxe(listOf(closedDuo)))

    assertIs<Outcome.Failed>(outcome)
    assertFalse("opening fully" in outcome.message, outcome.message)
  }

  @Test
  fun `a hinge that moved but left the wrong screen lit is a failure`() {
    val outcome = SimulatorFold.set(udid, FoldState.OPEN, FakeAxe(listOf(closedDuo, closedDuo)))

    assertIs<Outcome.Failed>(outcome)
    assertTrue("cover screen is lit instead of the inner one" in outcome.message, outcome.message)
  }

  @Test
  fun `a simulator with one screen does not fold and is never asked to`() {
    val axe = FakeAxe(listOf(plainIphone))

    val outcome = SimulatorFold.set(udid, FoldState.OPEN, axe)

    assertIs<Outcome.DoesNotFold>(outcome)
    assertTrue("does not fold" in outcome.message, outcome.message)
    assertFalse(axe.calls.any { it.startsWith("hinge") }, axe.calls.toString())
  }

  @Test
  fun `an axe that cannot run is reported with its reason and nothing else runs`() {
    val axe = FakeAxe(listOf(closedDuo), unavailable = "no axe at /x. Install it with: trailblaze axe install")

    val outcome = SimulatorFold.set(udid, FoldState.OPEN, axe)

    assertIs<Outcome.Failed>(outcome)
    assertTrue("trailblaze axe install" in outcome.message, outcome.message)
    assertEquals(listOf("availability"), axe.calls)
  }

  @Test
  fun `a hinge command axe rejects is reported with axe's own words`() {
    val outcome = SimulatorFold.set(
      udid,
      FoldState.OPEN,
      FakeAxe(listOf(closedDuo), hingeExitCode = 1, hingeError = "Another AXe command is using the simulator."),
    )

    assertIs<Outcome.Failed>(outcome)
    assertTrue("Another AXe command is using the simulator." in outcome.message, outcome.message)
  }

  // --- session start ---

  @Test
  fun `a simulator of another device type costs no axe call at all, whatever its name`() {
    val axe = FakeAxe(listOf(plainIphone))

    assertNull(SimulatorFold.closeForSessionStart(udid, "com.apple.CoreSimulator.SimDeviceType.iPhone-17-Pro", axe))
    assertNull(SimulatorFold.closeForSessionStart(udid, "com.apple.CoreSimulator.SimDeviceType.iPad-A16", axe))
    assertEquals(emptyList(), axe.calls)
  }

  @Test
  fun `a Duo named anything, such as a CI pool slot, is closed`() {
    val axe = FakeAxe(listOf(openDuo, closedDuo))

    assertIs<Outcome.Done>(SimulatorFold.closeForSessionStart(udid, DUO, axe))
    assertTrue("hinge CLOSED" in axe.calls, axe.calls.toString())
  }

  @Test
  fun `an open Duo is closed before the session starts`() {
    val axe = FakeAxe(listOf(openDuo, closedDuo))

    val outcome = SimulatorFold.closeForSessionStart(udid, DUO, axe)

    assertIs<Outcome.Done>(outcome)
    assertTrue("hinge CLOSED" in axe.calls, axe.calls.toString())
  }

  @Test
  fun `a Duo already closed on its cover screen is left alone`() {
    val axe = FakeAxe(listOf(closedDuo))

    val outcome = SimulatorFold.closeForSessionStart(udid, DUO, axe)

    assertIs<Outcome.Done>(outcome)
    assertFalse(axe.calls.any { it.startsWith("hinge") }, axe.calls.toString())
  }

  @Test
  fun `a session start forgets the screen screenshots remember, even when the hinge is left alone`() {
    // A reboot or a hand-fold since the last session may have lit another screen.
    val axe = FakeAxe(listOf(closedDuo))

    SimulatorFold.closeForSessionStart(udid, DUO, axe)

    assertEquals("forget", axe.calls.first(), axe.calls.toString())
  }

  @Test
  fun `a half-open Duo is closed even though a screen reads as lit`() {
    val axe = FakeAxe(listOf(tabletopDuo, closedDuo))

    assertIs<Outcome.Done>(SimulatorFold.closeForSessionStart(udid, DUO, axe))
    assertTrue("hinge CLOSED" in axe.calls, axe.calls.toString())
  }

  @Test
  fun `a Duo that cannot be closed fails rather than starting open`() {
    val axe = FakeAxe(listOf(openDuo), hingeExitCode = 1, hingeError = "The hinge did not reach 0° before the timeout.")

    val outcome = SimulatorFold.closeForSessionStart(udid, DUO, axe)

    assertIs<Outcome.Failed>(outcome)
    assertTrue("did not reach 0°" in outcome.message, outcome.message)
  }

  @Test
  fun `a Duo whose cover is still dark after closing fails`() {
    val outcome = SimulatorFold.closeForSessionStart(udid, DUO, FakeAxe(listOf(openDuo, openDuo)))

    assertIs<Outcome.Failed>(outcome)
  }

  @Test
  fun `a simulator whose device type cannot be read is asked, and left alone with one screen`() {
    val axe = FakeAxe(listOf(plainIphone))

    assertIs<Outcome.DoesNotFold>(SimulatorFold.closeForSessionStart(udid, deviceType = null, axe))
    assertFalse(axe.calls.any { it.startsWith("hinge") }, axe.calls.toString())
  }
}
