package xyz.block.trailblaze.api

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Tests for [TrailblazeNodeSelectorGenerator.enumerateSelectorCandidates] and its supporting
 * helpers ([waypointStableTextRegex], [selectorStabilityRank]).
 *
 * The command this backs (`waypoint suggest-selector`) is a menu, not a picker: it lists every
 * selector the cascade can compute, labeled and ranked, and leaves the choice to the human.
 * Nothing computable is hidden — `index` and `containsChild`/`containsDescendants` appear like
 * everything else when the cascade produces them, just ranked last; when a label repeats on
 * screen, both the plain (ambiguous) selector and an index- or hierarchy-qualified (unique)
 * variant show up side by side, and that pairing is itself the signal that disambiguation was
 * needed. The invariants under test are: nothing is filtered, a run-variable-wildcarded text
 * option is offered alongside the literal, and the whole list sorts stable-first.
 */
class TrailblazeNodeSelectorGeneratorEnumerationTest : TrailblazeNodeSelectorGeneratorTestBase() {

  // ---------------------------------------------------------------------------
  // waypointStableTextRegex — run-variable wildcarding
  // ---------------------------------------------------------------------------

  @Test
  fun `stable text - plain label kept literal`() {
    assertEquals("Add money", waypointStableTextRegex("Add money"))
  }

  @Test
  fun `stable text - currency amount wildcarded to stable head`() {
    assertEquals("Balance:.*", waypointStableTextRegex("Balance: \$0.00"))
  }

  @Test
  fun `stable text - trailing count wildcarded`() {
    assertEquals("Cart.*", waypointStableTextRegex("Cart 3"))
  }

  @Test
  fun `stable text - metacharacter head is Q-quoted before wildcard`() {
    assertEquals("\\QTotal (USD):\\E.*", waypointStableTextRegex("Total (USD): \$5"))
  }

  @Test
  fun `stable text - pure amount has no stable head`() {
    assertNull(waypointStableTextRegex("\$0.00"))
  }

  @Test
  fun `stable text - count-leading label has no stable head`() {
    assertNull(waypointStableTextRegex("5 items"))
  }

  @Test
  fun `stable text - blank is dropped`() {
    assertNull(waypointStableTextRegex("   "))
  }

  @Test
  fun `stable text - sign-only head before a negative amount has no stable head`() {
    // "-" alone isn't identifying anything; wildcarding it would match any negative amount.
    assertNull(waypointStableTextRegex("-\$12.34"))
  }

  @Test
  fun `stable text - punctuation-only head before a phone number has no stable head`() {
    // "(" alone isn't identifying anything; wildcarding it would match any parenthesized digits.
    assertNull(waypointStableTextRegex("(555) 478-7672"))
  }

  // ---------------------------------------------------------------------------
  // selectorStabilityRank
  // ---------------------------------------------------------------------------

  @Test
  fun `rank - identity before text before structural before childOf before containsChild before spatial`() {
    val identity = TrailblazeNodeSelector(iosMaestro = DriverNodeMatch.IosMaestro(resourceIdRegex = "x"))
    val text = TrailblazeNodeSelector(iosMaestro = DriverNodeMatch.IosMaestro(accessibilityTextRegex = "x"))
    val structural = TrailblazeNodeSelector(iosMaestro = DriverNodeMatch.IosMaestro(classNameRegex = "x"))
    val scoped = text.copy(childOf = identity)
    val descendant = text.copy(containsChild = identity)
    val spatial = text.copy(below = identity)

    assertTrue(selectorStabilityRank(identity) < selectorStabilityRank(text))
    assertTrue(selectorStabilityRank(text) < selectorStabilityRank(structural))
    assertTrue(selectorStabilityRank(structural) < selectorStabilityRank(scoped))
    assertTrue(selectorStabilityRank(scoped) < selectorStabilityRank(descendant))
    assertTrue(selectorStabilityRank(descendant) < selectorStabilityRank(spatial))
  }

  @Test
  fun `rank - an index-qualified selector always ranks after every non-indexed selector`() {
    val identity = TrailblazeNodeSelector(iosMaestro = DriverNodeMatch.IosMaestro(resourceIdRegex = "x"))
    val spatial = TrailblazeNodeSelector(
      iosMaestro = DriverNodeMatch.IosMaestro(accessibilityTextRegex = "x"),
      below = identity,
    )
    // Even an identity-tier match ranks worse than the weakest non-indexed selector once an
    // index is attached — index is the signal that nothing else about the node disambiguated it.
    val indexedIdentity = identity.copy(index = 0)

    assertTrue(selectorStabilityRank(spatial) < selectorStabilityRank(indexedIdentity))
    // Relative order among indexed selectors still respects their own underlying tier.
    val indexedSpatial = spatial.copy(index = 0)
    assertTrue(selectorStabilityRank(indexedIdentity) < selectorStabilityRank(indexedSpatial))
  }

  // ---------------------------------------------------------------------------
  // Enumeration invariants — nothing computable is hidden
  // ---------------------------------------------------------------------------

  @Test
  fun `enumerate - non-unique text shows the plain selector AND an index-qualified one that disambiguates it`() {
    // Two identical labels: the plain text selector matches both (presence, not unique), and an
    // index-qualified variant that resolves to exactly one is ALSO offered — its presence in the
    // menu is what tells the author the plain one wasn't unique, rather than the tool hiding it.
    nextId = 1L
    val target = nodeOf(detail = DriverNodeDetail.IosMaestro(accessibilityText = "Add money"))
    val twin = nodeOf(detail = DriverNodeDetail.IosMaestro(accessibilityText = "Add money"))
    val root = nodeOf(detail = DriverNodeDetail.IosMaestro(), children = listOf(target, twin))

    val candidates = TrailblazeNodeSelectorGenerator.enumerateSelectorCandidates(root, target)
    assertTrue(candidates.isNotEmpty())

    // The plain text selector is present and honestly resolves to BOTH nodes (presence, not
    // unique) — it must NOT be dropped just because it isn't unique.
    val plain = candidates.first { it.selector.index == null && it.selector.iosMaestro?.accessibilityTextRegex == "Add money" }
    val plainResult = TrailblazeNodeSelectorResolver.resolve(root, plain.selector)
    assertTrue(plainResult is TrailblazeNodeSelectorResolver.ResolveResult.MultipleMatches)

    // An index-qualified variant is ALSO present and resolves uniquely to the target.
    val indexed = candidates.first { it.selector.index != null }
    val indexedResult = TrailblazeNodeSelectorResolver.resolve(root, indexed.selector)
    assertTrue(indexedResult is TrailblazeNodeSelectorResolver.ResolveResult.SingleMatch)
    assertEquals(target.nodeId, indexedResult.node.nodeId)

    // The index-qualified variant ranks after the plain one.
    assertTrue(
      candidates.indexOf(plain) < candidates.indexOf(indexed),
      "Expected the plain (ambiguous) selector to rank ahead of the index-qualified one",
    )
  }

  @Test
  fun `enumerate - blank text does not suppress the accessibilityText strategy`() {
    // Captures serialize `text` as "" on nodes labeled only via accessibilityText; the
    // strategy gate must treat blank as absent, or the recorder skips the stable text
    // selector and falls back to class/index for exactly the in-text-link shape.
    nextId = 1L
    val link = nodeOf(
      detail = DriverNodeDetail.IosMaestro(text = "", accessibilityText = "currency spread"),
    )
    val root = nodeOf(detail = DriverNodeDetail.IosMaestro(), children = listOf(link))

    val candidates = TrailblazeNodeSelectorGenerator.enumerateSelectorCandidates(root, link)
    assertTrue(
      candidates.any { it.selector.iosMaestro?.accessibilityTextRegex == "currency spread" },
      "accessibilityTextRegex must be offered when text is blank",
    )
  }

  @Test
  fun `buildTargetMatch - blank text falls back to accessibilityText for iosMaestro`() {
    // resolveText()'s elvis stops at the serialized blank, so without an explicit fallback
    // the node anchors no text and every composite strategy fed by this match degrades to
    // class/index shapes.
    val match = buildTargetMatch(
      DriverNodeDetail.IosMaestro(text = "", accessibilityText = "Learn more"),
    )
    assertEquals(
      "Learn more",
      (match as DriverNodeMatch.IosMaestro).accessibilityTextRegex,
    )
  }

  @Test
  fun `enumerate - duplicated blank-text links anchor composite fallbacks by accessibilityText`() {
    // Two links share the same accessibilityText, so the direct strategy is ambiguous and
    // the cascade falls through to composite strategies. Those must still carry the
    // accessibility text on the target match — a bare class/index fallback replays against
    // the wrong same-index node when hierarchy order changes.
    nextId = 1L
    val link1 = nodeOf(
      detail = DriverNodeDetail.IosMaestro(text = "", accessibilityText = "Learn more"),
      bounds = TrailblazeNode.Bounds(0, 0, 100, 20),
    )
    val para1 = nodeOf(
      detail = DriverNodeDetail.IosMaestro(accessibilityText = "Bitcoin fees apply. Learn more"),
      bounds = TrailblazeNode.Bounds(0, 0, 100, 20),
      children = listOf(link1),
    )
    val link2 = nodeOf(
      detail = DriverNodeDetail.IosMaestro(text = "", accessibilityText = "Learn more"),
      bounds = TrailblazeNode.Bounds(0, 100, 100, 120),
    )
    val para2 = nodeOf(
      detail = DriverNodeDetail.IosMaestro(accessibilityText = "A currency spread applies. Learn more"),
      bounds = TrailblazeNode.Bounds(0, 100, 100, 120),
      children = listOf(link2),
    )
    val root = nodeOf(detail = DriverNodeDetail.IosMaestro(), children = listOf(para1, para2))

    val candidates = TrailblazeNodeSelectorGenerator.enumerateSelectorCandidates(root, link2)
    val anchored = candidates.filter {
      it.selector.iosMaestro?.accessibilityTextRegex == "Learn more" &&
        it.selector.iosMaestro?.textRegex == null
    }
    assertTrue(
      anchored.any {
        TrailblazeNodeSelectorResolver.resolve(root, it.selector)
          .let { r -> r is TrailblazeNodeSelectorResolver.ResolveResult.SingleMatch && r.node.nodeId == link2.nodeId }
      },
      "some composite candidate must pair the accessibility text with a disambiguator and uniquely resolve the link",
    )
  }

  @Test
  fun `enumerate - containsChild appears when it's the only way to disambiguate a wrapper`() {
    // Two structurally-identical wrapper containers (same className, nothing else identifying),
    // each with exactly one uniquely-labeled child. Only `containsChild` on the labeled
    // descendant tells them apart — a real "tap the wrapper of a labeled child" shape.
    nextId = 1L
    val childOfWrapper1 = nodeOf(
      detail = DriverNodeDetail.AndroidAccessibility(text = "For your business"),
      bounds = TrailblazeNode.Bounds(0, 0, 100, 20),
    )
    val wrapper1 = nodeOf(
      detail = DriverNodeDetail.AndroidAccessibility(className = "android.view.ViewGroup"),
      bounds = TrailblazeNode.Bounds(0, 0, 100, 50),
      children = listOf(childOfWrapper1),
    )
    val childOfWrapper2 = nodeOf(
      detail = DriverNodeDetail.AndroidAccessibility(text = "All add-ons"),
      bounds = TrailblazeNode.Bounds(0, 100, 100, 120),
    )
    val wrapper2 = nodeOf(
      detail = DriverNodeDetail.AndroidAccessibility(className = "android.view.ViewGroup"),
      bounds = TrailblazeNode.Bounds(0, 100, 100, 150),
      children = listOf(childOfWrapper2),
    )
    val root = nodeOf(
      detail = DriverNodeDetail.AndroidAccessibility(),
      bounds = TrailblazeNode.Bounds(0, 0, 100, 150),
      children = listOf(wrapper1, wrapper2),
    )

    val candidates = TrailblazeNodeSelectorGenerator.enumerateSelectorCandidates(root, wrapper1)

    // The plain className selector is ambiguous — both wrappers share it.
    val plainClass = candidates.first {
      it.selector.androidAccessibility?.classNameRegex != null && it.selector.containsChild == null
    }
    assertTrue(
      TrailblazeNodeSelectorResolver.resolve(root, plainClass.selector) is
        TrailblazeNodeSelectorResolver.ResolveResult.MultipleMatches,
    )

    // The containsChild-qualified variant resolves uniquely to wrapper1.
    val withChild = candidates.first { it.selector.containsChild != null }
    val result = TrailblazeNodeSelectorResolver.resolve(root, withChild.selector)
    assertTrue(result is TrailblazeNodeSelectorResolver.ResolveResult.SingleMatch)
    assertEquals(wrapper1.nodeId, result.node.nodeId)
  }

  @Test
  fun `enumerate - attribute-less node still gets a bare global-index candidate`() {
    // No text/id/class of its own, no children, no siblings, no identifiable parent — every
    // content, hierarchy, and spatial strategy bottoms out with nothing to work from. The one
    // thing that ALWAYS resolves is a bare positional index across the whole tree — nothing is
    // hidden, so it shows up too, honestly labeled and, since it's the only option, marked best.
    nextId = 1L
    val target = nodeOf(detail = DriverNodeDetail.IosMaestro())
    val root = nodeOf(detail = DriverNodeDetail.IosMaestro(), children = listOf(target))

    val candidates = TrailblazeNodeSelectorGenerator.enumerateSelectorCandidates(root, target)
    assertEquals(1, candidates.size, "Expected exactly the bare-index fallback; got $candidates")
    val only = candidates.single()
    assertNotNull(only.selector.index)
    assertNull(only.selector.driverMatch, "No content properties exist, so the match itself is empty")
    assertTrue(only.isBest)
  }

  // ---------------------------------------------------------------------------
  // Run-variable text: literal AND wildcarded are both offered
  // ---------------------------------------------------------------------------

  @Test
  fun `enumerate - offers both the literal and the run-variable-wildcarded text`() {
    nextId = 1L
    val target = nodeOf(detail = DriverNodeDetail.IosMaestro(accessibilityText = "Balance: \$0.00"))
    val other = nodeOf(detail = DriverNodeDetail.IosMaestro(accessibilityText = "Activity"))
    val root = nodeOf(detail = DriverNodeDetail.IosMaestro(), children = listOf(target, other))

    val texts = TrailblazeNodeSelectorGenerator.enumerateSelectorCandidates(root, target)
      .mapNotNull { it.selector.iosMaestro?.accessibilityTextRegex }

    assertTrue(
      texts.contains("Balance: \$0.00"),
      "Expected the literal text option; got $texts",
    )
    assertTrue(
      texts.contains("Balance:.*"),
      "Expected the run-variable-wildcarded text option; got $texts",
    )
  }

  @Test
  fun `runVariableWildcardedTextCandidate - falls back to contentDescription when text has no stable head`() {
    // text is present but unusable ("$0.00" has no stable head); contentDescription is a good
    // stable label. The candidate must fall through to it rather than give up entirely.
    val detail = DriverNodeDetail.AndroidAccessibility(text = "\$0.00", contentDescription = "Balance")

    val candidate = runVariableWildcardedTextCandidate(detail)
    assertNotNull(candidate, "Expected a fallback candidate from contentDescription")
    val (name, match) = candidate
    // "Balance" needs no wildcarding — it's already stable, so no "— run-variable wildcarded"
    // suffix; the value is what matters here (it reached contentDescription at all).
    assertEquals("Content description", name)
    assertEquals("Balance", (match as DriverNodeMatch.AndroidAccessibility).contentDescriptionRegex)
  }

  @Test
  fun `runVariableWildcardedTextCandidate - falls back past an unwildcardable secondary field too`() {
    // text ("$0.00") has no stable head, and contentDescription ("-$5.00") has a punctuation-only
    // head — both unwildcardable — so the chain must continue on to hintText.
    val detail = DriverNodeDetail.AndroidAccessibility(
      text = "\$0.00",
      contentDescription = "-\$5.00",
      hintText = "Enter amount",
    )

    val candidate = runVariableWildcardedTextCandidate(detail)
    assertNotNull(candidate)
    val (name, match) = candidate
    // "Enter amount" is already stable — no wildcarding needed, so no suffix.
    assertEquals("Hint text", name)
    assertEquals("Enter amount", (match as DriverNodeMatch.AndroidAccessibility).hintTextRegex)
  }

  @Test
  fun `runVariableWildcardedTextCandidate - null when no field has a stable head`() {
    val detail = DriverNodeDetail.AndroidAccessibility(text = "\$0.00", contentDescription = "-\$5.00")
    assertNull(runVariableWildcardedTextCandidate(detail))
  }

  @Test
  fun `runVariableWildcardedTextCandidate - fallback field keeps the wildcarded suffix when it needs it`() {
    // text unusable; contentDescription itself carries run-variable content with a stable head —
    // the fallback still gets the "wildcarded" suffix when wildcarding actually happened.
    val detail = DriverNodeDetail.AndroidAccessibility(text = "\$0.00", contentDescription = "Balance: \$0.00")

    val candidate = runVariableWildcardedTextCandidate(detail)
    assertNotNull(candidate)
    val (name, match) = candidate
    assertEquals("Content description — run-variable wildcarded", name)
    assertEquals("Balance:.*", (match as DriverNodeMatch.AndroidAccessibility).contentDescriptionRegex)
  }

  @Test
  fun `enumerate - unwildcardable text falls back to contentDescription in the full menu`() {
    // End-to-end version of the fallback fix: a node whose text is a bare amount but whose
    // contentDescription is a stable label should surface a presence-worthy candidate.
    nextId = 1L
    val target = nodeOf(
      detail = DriverNodeDetail.AndroidAccessibility(text = "\$0.00", contentDescription = "Balance"),
    )
    val other = nodeOf(detail = DriverNodeDetail.AndroidAccessibility(text = "Activity"))
    val root = nodeOf(detail = DriverNodeDetail.AndroidAccessibility(), children = listOf(target, other))

    val candidates = TrailblazeNodeSelectorGenerator.enumerateSelectorCandidates(root, target)
    assertTrue(
      candidates.any { it.selector.androidAccessibility?.contentDescriptionRegex == "Balance" },
      "Expected a contentDescription candidate; got ${candidates.map { it.strategy }}",
    )
  }

  // ---------------------------------------------------------------------------
  // Ranking — most-stable first, across iOS and Android
  // ---------------------------------------------------------------------------

  @Test
  fun `enumerate iOS - ranks identity first and is sorted most-stable first`() {
    nextId = 1L
    val target = nodeOf(
      detail = DriverNodeDetail.IosMaestro(
        resourceId = "keypad_tab_button",
        accessibilityText = "Payment keypad",
        className = "UIButton",
      ),
    )
    val other = nodeOf(detail = DriverNodeDetail.IosMaestro(accessibilityText = "Something else"))
    val root = nodeOf(detail = DriverNodeDetail.IosMaestro(), children = listOf(target, other))

    val candidates = TrailblazeNodeSelectorGenerator.enumerateSelectorCandidates(root, target)
    assertTrue(candidates.size >= 3, "Expected identity + text + structural at least; got ${candidates.size}")

    // First entry is the app-assigned identity.
    assertEquals("keypad_tab_button", candidates.first().selector.iosMaestro?.resourceIdRegex)
    assertTrue(candidates.first().isBest)

    // The whole list is ordered by stability rank.
    val ranks = candidates.map { selectorStabilityRank(it.selector) }
    assertEquals(ranks.sorted(), ranks, "Candidates must be sorted most-stable first")
  }

  @Test
  fun `enumerate Android - identity, text, and structural all offered, ranked`() {
    nextId = 1L
    val target = nodeOf(
      detail = DriverNodeDetail.AndroidAccessibility(
        resourceId = "com.example:id/balance_card",
        text = "Account balance",
        className = "android.widget.TextView",
      ),
    )
    val other = nodeOf(detail = DriverNodeDetail.AndroidAccessibility(text = "Activity"))
    val root = nodeOf(detail = DriverNodeDetail.AndroidAccessibility(), children = listOf(target, other))

    val candidates = TrailblazeNodeSelectorGenerator.enumerateSelectorCandidates(root, target)
    val matches = candidates.mapNotNull { it.selector.androidAccessibility }

    assertTrue(matches.any { it.resourceIdRegex != null }, "identity option expected")
    assertTrue(matches.any { it.textRegex == "Account balance" }, "text option expected")
    assertTrue(
      matches.any { it.classNameRegex != null && it.textRegex == null && it.resourceIdRegex == null },
      "structural type-only option expected",
    )

    // First is identity; whole list ranked stable-first.
    assertNotNull(candidates.first().selector.androidAccessibility?.resourceIdRegex)
    val ranks = candidates.map { selectorStabilityRank(it.selector) }
    assertEquals(ranks.sorted(), ranks)
  }

  // ---------------------------------------------------------------------------
  // Text-free candidates — selectors that survive a language change
  // ---------------------------------------------------------------------------

  private val english = mapOf(
    "back" to "Back",
    "title" to "Settings",
    "notifications" to "Notifications",
    "language" to "Language",
    "languageValue" to "English",
    "save" to "Save",
    "version" to "Version 4.2.1",
  )

  private val spanish = mapOf(
    "back" to "Atrás",
    "title" to "Ajustes",
    "notifications" to "Notificaciones",
    "language" to "Idioma",
    "languageValue" to "Español",
    "save" to "Guardar",
    "version" to "Versión 4.2.1",
  )

  /** One Android settings screen, rendered in [labels]' language. Node ids match across languages. */
  private class SettingsScreen(
    val root: TrailblazeNode,
    val languageLabel: TrailblazeNode,
    val notificationsRow: TrailblazeNode,
    val save: TrailblazeNode,
    val version: TrailblazeNode,
  )

  private fun settingsScreen(labels: Map<String, String>): SettingsScreen {
    nextId = 1L
    fun a11y(className: String, text: String? = null, resourceId: String? = null, clickable: Boolean = false) =
      DriverNodeDetail.AndroidAccessibility(className = className, text = text, resourceId = resourceId, isClickable = clickable)
    val textView = "android.widget.TextView"
    val row = "android.view.ViewGroup"

    // A second button with no id, so "the Button" alone does not identify Save.
    val back = nodeOf(a11y("android.widget.Button", labels["back"], clickable = true), TrailblazeNode.Bounds(0, 0, 100, 100))
    val title = nodeOf(a11y(textView, labels["title"], "app:id/toolbar_title"), TrailblazeNode.Bounds(100, 0, 1080, 100))
    val notificationsLabel = nodeOf(a11y(textView, labels["notifications"]), TrailblazeNode.Bounds(0, 100, 800, 300))
    val notificationsSwitch = nodeOf(
      a11y("android.widget.Switch", resourceId = "app:id/notifications_switch", clickable = true),
      TrailblazeNode.Bounds(800, 100, 1080, 300),
    )
    val notificationsRow = nodeOf(
      a11y(row, clickable = true),
      TrailblazeNode.Bounds(0, 100, 1080, 300),
      listOf(notificationsLabel, notificationsSwitch),
    )
    val languageLabel = nodeOf(a11y(textView, labels["language"]), TrailblazeNode.Bounds(0, 300, 800, 500))
    val languageValue = nodeOf(a11y(textView, labels["languageValue"]), TrailblazeNode.Bounds(800, 300, 1080, 500))
    val languageRow = nodeOf(
      a11y(row, clickable = true),
      TrailblazeNode.Bounds(0, 300, 1080, 500),
      listOf(languageLabel, languageValue),
    )
    val list = nodeOf(
      a11y("androidx.recyclerview.widget.RecyclerView", resourceId = "app:id/settings_list"),
      TrailblazeNode.Bounds(0, 100, 1080, 1000),
      listOf(notificationsRow, languageRow),
    )
    val save = nodeOf(a11y("android.widget.Button", labels["save"], clickable = true), TrailblazeNode.Bounds(0, 1800, 1080, 1900))
    val version = nodeOf(a11y(textView, labels["version"]), TrailblazeNode.Bounds(0, 1900, 1080, 2000))
    val root = nodeOf(
      a11y("android.widget.FrameLayout"),
      TrailblazeNode.Bounds(0, 0, 1080, 2000),
      listOf(back, title, list, save, version),
    )
    return SettingsScreen(root, languageLabel, notificationsRow, save, version)
  }

  private fun resolvesUniquelyTo(root: TrailblazeNode, selector: TrailblazeNodeSelector, target: TrailblazeNode): Boolean =
    (TrailblazeNodeSelectorResolver.resolve(root, selector) as? TrailblazeNodeSelectorResolver.ResolveResult.SingleMatch)
      ?.node?.nodeId == target.nodeId

  private fun anchorHasId(anchor: TrailblazeNodeSelector?): Boolean =
    anchor?.androidAccessibility?.resourceIdRegex != null || anchor?.iosMaestro?.resourceIdRegex != null

  private fun textFreeCandidates(root: TrailblazeNode, target: TrailblazeNode) =
    TrailblazeNodeSelectorGenerator.enumerateSelectorCandidates(root, target)
      .filter { TrailblazeNodeSelectorGenerator.isTextFree(it.selector) }

  @Test
  fun `text-free - offers the element scoped inside its nearest ancestor with an id`() {
    val screen = settingsScreen(english)
    val scoped = textFreeCandidates(screen.root, screen.languageLabel).filter { anchorHasId(it.selector.childOf) }

    assertTrue(scoped.any { resolvesUniquelyTo(screen.root, it.selector, screen.languageLabel) }, "$scoped")
  }

  @Test
  fun `text-free - offers the element placed next to a neighbour with an id`() {
    val screen = settingsScreen(english)
    val spatial = textFreeCandidates(screen.root, screen.save).filter {
      listOf(it.selector.above, it.selector.below, it.selector.leftOf, it.selector.rightOf).any(::anchorHasId)
    }

    assertTrue(spatial.any { resolvesUniquelyTo(screen.root, it.selector, screen.save) }, "$spatial")
  }

  @Test
  fun `text-free - offers the element identified by a descendant with an id`() {
    val screen = settingsScreen(english)
    val byChild = textFreeCandidates(screen.root, screen.notificationsRow).filter {
      anchorHasId(it.selector.containsChild) || it.selector.containsDescendants.orEmpty().any(::anchorHasId)
    }

    assertTrue(byChild.any { resolvesUniquelyTo(screen.root, it.selector, screen.notificationsRow) }, "$byChild")
  }

  @Test
  fun `text-free - offers number-shaped text that matches any text with a digit`() {
    val screen = settingsScreen(english)
    val numberShaped = textFreeCandidates(screen.root, screen.version)
      .filter { it.selector.androidAccessibility?.textRegex != null }

    val candidate = numberShaped.singleOrNull()
    assertNotNull(candidate, "Expected one number-shaped text candidate; got $numberShaped")
    assertTrue(resolvesUniquelyTo(screen.root, candidate.selector, screen.version), "$candidate")
    run {
      // The pattern carries no words, so the same digits in any wording still match it.
      val pattern = Regex(candidate.selector.androidAccessibility!!.textRegex!!)
      assertTrue(pattern.matches("Versión 4.2.1"))
      assertTrue(pattern.matches("Version\n4.2.1"))
      assertTrue(!pattern.matches("Version"))
    }
  }

  @Test
  fun `text-free - every text-free candidate selects its target, and every element gets a unique one`() {
    val screen = settingsScreen(english)
    val targets = screen.root.aggregate().filter { it.nodeId != screen.root.nodeId }
    for (target in targets) {
      val candidates = textFreeCandidates(screen.root, target)
      for (candidate in candidates) {
        assertTrue(
          selectorMatchesTarget(screen.root, target, candidate.selector),
          "${candidate.strategy} does not select node ${target.nodeId}: ${candidate.selector}",
        )
      }
      assertTrue(candidates.any { resolvesUniquelyTo(screen.root, it.selector, target) }, "node ${target.nodeId}: $candidates")
    }
  }

  @Test
  fun `text-free preference - the top pick still finds the element after a language change`() {
    val english = settingsScreen(english)
    val spanish = settingsScreen(spanish)
    val pairs = listOf(
      english.languageLabel to spanish.languageLabel,
      english.notificationsRow to spanish.notificationsRow,
      english.save to spanish.save,
      english.version to spanish.version,
    )
    for ((before, after) in pairs) {
      val top = TrailblazeNodeSelectorGenerator.enumerateSelectorCandidates(
        english.root,
        before,
        prefer = TrailblazeNodeSelectorGenerator.SelectorPreference.TEXT_FREE,
      ).first()
      assertTrue(top.isBest)
      assertTrue(TrailblazeNodeSelectorGenerator.isTextFree(top.selector), "Top pick uses text: $top")
      assertTrue(resolvesUniquelyTo(spanish.root, top.selector, after), "Lost node ${before.nodeId} in Spanish: $top")
    }

    // Control: the default ranking's top pick for the label is its English text, which the
    // Spanish screen does not show — so the check above is one a text pick fails.
    val stableTop = TrailblazeNodeSelectorGenerator.enumerateSelectorCandidates(english.root, english.languageLabel).first()
    assertTrue(!resolvesUniquelyTo(spanish.root, stableTop.selector, spanish.languageLabel), "$stableTop")
  }

  @Test
  fun `text-free preference - text-free first, text ones kept after them`() {
    val screen = settingsScreen(english)
    val stable = TrailblazeNodeSelectorGenerator.enumerateSelectorCandidates(screen.root, screen.languageLabel)
    val textFreeFirst = TrailblazeNodeSelectorGenerator.enumerateSelectorCandidates(
      screen.root,
      screen.languageLabel,
      prefer = TrailblazeNodeSelectorGenerator.SelectorPreference.TEXT_FREE,
    )

    assertEquals(stable.map { it.selector }.toSet(), textFreeFirst.map { it.selector }.toSet(), "Same menu, reordered")
    val textFreeFlags = textFreeFirst.map { TrailblazeNodeSelectorGenerator.isTextFree(it.selector) }
    assertTrue(textFreeFlags.first())
    assertTrue(textFreeFlags.contains(false), "Text candidates stay in the list")
    assertEquals(textFreeFlags.sortedDescending(), textFreeFlags, "Every text-free candidate precedes every text one")
    // Text candidates keep their stable order among themselves.
    assertEquals(
      stable.filterNot { TrailblazeNodeSelectorGenerator.isTextFree(it.selector) }.map { it.selector },
      textFreeFirst.filterNot { TrailblazeNodeSelectorGenerator.isTextFree(it.selector) }.map { it.selector },
    )
  }

  @Test
  fun `text-free preference - class plus index ranks after an index scoped inside an id`() {
    val screen = settingsScreen(english)
    val textFreeFirst = TrailblazeNodeSelectorGenerator.enumerateSelectorCandidates(
      screen.root,
      screen.languageLabel,
      prefer = TrailblazeNodeSelectorGenerator.SelectorPreference.TEXT_FREE,
    ).map { it.selector }

    val classIndex = textFreeFirst.indexOfFirst {
      it.index != null && it.childOf == null && it.androidAccessibility?.resourceIdRegex == null
    }
    val scopedIndex = textFreeFirst.indexOfFirst { it.index != null && anchorHasId(it.childOf) }
    assertTrue(classIndex >= 0 && scopedIndex >= 0, "Expected both shapes in $textFreeFirst")
    assertTrue(scopedIndex < classIndex, "class + index must rank after childOf-an-id + index")
  }

  @Test
  fun `text-free - iOS cell inside an identified container survives a language change`() {
    fun screen(label: String): Pair<TrailblazeNode, TrailblazeNode> {
      nextId = 1L
      val cells = listOf(label, "Two", "Three").mapIndexed { i, text ->
        nodeOf(DriverNodeDetail.IosMaestro(className = "UILabel", text = text), TrailblazeNode.Bounds(0, 100 + i * 100, 400, 200 + i * 100))
      }
      val other = nodeOf(DriverNodeDetail.IosMaestro(className = "UILabel", text = "Footer"), TrailblazeNode.Bounds(0, 900, 400, 1000))
      val container = nodeOf(
        DriverNodeDetail.IosMaestro(className = "UITableView", resourceId = "payment-methods"),
        TrailblazeNode.Bounds(0, 100, 400, 400),
        cells,
      )
      return nodeOf(DriverNodeDetail.IosMaestro(), TrailblazeNode.Bounds(0, 0, 400, 1000), listOf(container, other)) to cells[0]
    }
    val (englishRoot, englishCell) = screen("Card")
    val (spanishRoot, spanishCell) = screen("Tarjeta")

    val top = TrailblazeNodeSelectorGenerator.enumerateSelectorCandidates(
      englishRoot,
      englishCell,
      prefer = TrailblazeNodeSelectorGenerator.SelectorPreference.TEXT_FREE,
    ).first()
    assertTrue(TrailblazeNodeSelectorGenerator.isTextFree(top.selector), "$top")
    assertTrue(resolvesUniquelyTo(spanishRoot, top.selector, spanishCell), "$top")
  }

  @Test
  fun `isTextFree - an anchor that matches text makes the whole selector use text`() {
    val id = TrailblazeNodeSelector(androidAccessibility = DriverNodeMatch.AndroidAccessibility(resourceIdRegex = "x"))
    val label = TrailblazeNodeSelector(androidAccessibility = DriverNodeMatch.AndroidAccessibility(textRegex = "Pay"))
    val type = TrailblazeNodeSelector(androidAccessibility = DriverNodeMatch.AndroidAccessibility(classNameRegex = "Button"))

    assertTrue(TrailblazeNodeSelectorGenerator.isTextFree(id))
    assertTrue(TrailblazeNodeSelectorGenerator.isTextFree(type.copy(childOf = id, index = 2)))
    assertTrue(!TrailblazeNodeSelectorGenerator.isTextFree(label))
    assertTrue(!TrailblazeNodeSelectorGenerator.isTextFree(type.copy(childOf = label)))
    assertTrue(!TrailblazeNodeSelectorGenerator.isTextFree(type.copy(containsDescendants = listOf(id, label))))
    assertTrue(!TrailblazeNodeSelectorGenerator.isTextFree(type.copy(below = label)))
  }

  private fun textFreeTop(root: TrailblazeNode, target: TrailblazeNode) =
    TrailblazeNodeSelectorGenerator.enumerateSelectorCandidates(
      root,
      target,
      prefer = TrailblazeNodeSelectorGenerator.SelectorPreference.TEXT_FREE,
    ).first()

  private fun TrailblazeNodeSelector.anchors(): List<TrailblazeNodeSelector> =
    listOfNotNull(childOf, containsChild, below, above, leftOf, rightOf) + containsDescendants.orEmpty()

  @Test
  fun `text-free - number-shaped text still matches when a locale writes its own digits`() {
    val latin = settingsScreen(english)
    val candidate = textFreeCandidates(latin.root, latin.version).single { it.selector.androidAccessibility?.textRegex != null }

    for (localized in listOf("الإصدار ٤.٢.١", "نسخه ۴.۲.۱", "संस्करण ४.२.१", "バージョン ４.２.１")) {
      val screen = settingsScreen(english + ("version" to localized))
      assertTrue(resolvesUniquelyTo(screen.root, candidate.selector, screen.version), "Lost \"$localized\": $candidate")
    }
  }

  @Test
  fun `text-free - number-shaped text never keys on what was typed into a text field`() {
    // Maestro records no editable flag, so its fields are known by class; AXe by role.
    val drivers: List<Pair<String, (String?) -> DriverNodeDetail>> = listOf(
      "iosAxe" to { value -> DriverNodeDetail.IosAxe(role = "AXTextField", value = value) },
      "iosMaestro" to { text -> DriverNodeDetail.IosMaestro(className = "UITextField", text = text) },
      "androidMaestro" to { text -> DriverNodeDetail.AndroidMaestro(className = "android.widget.EditText", text = text) },
    )
    for ((driver, field) in drivers) {
      fun screen(cardNumber: String?): Pair<TrailblazeNode, TrailblazeNode> {
        nextId = 1L
        val name = nodeOf(field(null), TrailblazeNode.Bounds(0, 0, 400, 100))
        val card = nodeOf(field(cardNumber), TrailblazeNode.Bounds(0, 100, 400, 200))
        return nodeOf(field(null), TrailblazeNode.Bounds(0, 0, 400, 1000), listOf(name, card)) to card
      }
      val (typedRoot, typedCard) = screen("4111 1111")
      val (clearedRoot, clearedCard) = screen(null)

      val top = textFreeTop(typedRoot, typedCard)
      assertTrue(TrailblazeNodeSelectorGenerator.isTextFree(top.selector), "$driver: $top")
      assertTrue(resolvesUniquelyTo(clearedRoot, top.selector, clearedCard), "$driver: lost the field once cleared: $top")
    }

    // A web snapshot names an unlabeled field by its typed value, so no text-free pick may key on it.
    nextId = 1L
    fun textbox(value: String?, top: Int) =
      nodeOf(DriverNodeDetail.Web(ariaRole = "textbox", ariaName = value), TrailblazeNode.Bounds(0, top, 400, top + 100))
    val card = textbox("4111 1111", 100)
    val form = nodeOf(DriverNodeDetail.Web(ariaRole = "form"), TrailblazeNode.Bounds(0, 0, 400, 1000), listOf(textbox(null, 0), card))
    val menu = TrailblazeNodeSelectorGenerator.enumerateSelectorCandidates(
      form,
      card,
      prefer = TrailblazeNodeSelectorGenerator.SelectorPreference.TEXT_FREE,
    )
    assertTrue(
      menu.none { TrailblazeNodeSelectorGenerator.isTextFree(it.selector) && it.selector.web?.ariaNameRegex != null },
      "web: offered a text-free pick keyed on the typed value: $menu",
    )
  }

  @Test
  fun `text-free preference - an index counted inside an id survives an element added outside it`() {
    fun screen(withBanner: Boolean): Pair<TrailblazeNode, TrailblazeNode> {
      nextId = 1L
      fun label(text: String, top: Int) = nodeOf(
        DriverNodeDetail.AndroidAccessibility(className = "android.widget.TextView", text = text),
        TrailblazeNode.Bounds(0, top, 1080, top + 100),
      )
      val banner = label("Offline", 0)
      val rows = listOf("Alpha", "Beta", "Gamma").mapIndexed { i, text -> label(text, 200 + i * 100) }
      val list = nodeOf(
        DriverNodeDetail.AndroidAccessibility(className = "android.widget.ListView", resourceId = "app:id/list"),
        TrailblazeNode.Bounds(0, 200, 1080, 500),
        rows,
      )
      val footer = label("Footer", 900)
      val children = listOfNotNull(banner.takeIf { withBanner }, list, footer)
      return nodeOf(
        DriverNodeDetail.AndroidAccessibility(className = "android.widget.FrameLayout"),
        TrailblazeNode.Bounds(0, 0, 1080, 1000),
        children,
      ) to rows[1]
    }
    val (root, beta) = screen(withBanner = false)
    val (bannerRoot, bannerBeta) = screen(withBanner = true)

    val top = textFreeTop(root, beta)
    assertTrue(TrailblazeNodeSelectorGenerator.isTextFree(top.selector), "$top")
    assertTrue(resolvesUniquelyTo(bannerRoot, top.selector, bannerBeta), "A banner above the list moved the pick: $top")
  }

  @Test
  fun `text-free preference - on web, the top pick is the element web replay clicks`() {
    // Web replay builds a Playwright locator from a few top-level web fields and clicks its first
    // match, or its nthIndex-th. An index or anchor is ignored, a role alone can match several
    // elements, nthIndex counts the locator's matches rather than the capture's same-named ones,
    // and the browser finds an unnamed generic element the snapshot leaves out.
    nextId = 1L
    fun web(role: String, name: String?, top: Int, nthIndex: Int = 0) = nodeOf(
      DriverNodeDetail.Web(ariaRole = role, ariaName = name, nthIndex = nthIndex, isInteractive = role == "button"),
      TrailblazeNode.Bounds(0, top, 400, top + 50),
    )
    val checkout = web("button", "Checkout", 50)
    val first = web("button", "Remove", 100)
    val second = web("button", "Remove", 200, nthIndex = 1)
    val twoLeft = web("button", "2 left", 400)
    val threeLeft = web("button", "3 left", 450)
    val terms = web("text", "Terms apply", 500)
    val total = web("generic", "Total", 550)
    val cart = nodeOf(DriverNodeDetail.Web(ariaRole = "list", dataTestId = "cart"), TrailblazeNode.Bounds(0, 100, 400, 300), listOf(first, second))
    val root = nodeOf(
      DriverNodeDetail.Web(ariaRole = "main"),
      TrailblazeNode.Bounds(0, 0, 400, 1000),
      listOf(checkout, cart, twoLeft, threeLeft, terms, total),
    )
    val page = listOf(nodeOf(DriverNodeDetail.Web(ariaRole = "generic"), TrailblazeNode.Bounds(0, 0, 400, 1000))) + root.aggregate()

    for (target in listOf(second, checkout, twoLeft, terms, total)) {
      val menu = TrailblazeNodeSelectorGenerator.enumerateSelectorCandidates(
        root,
        target,
        prefer = TrailblazeNodeSelectorGenerator.SelectorPreference.TEXT_FREE,
      )
      val top = menu.first().selector
      assertEquals(target.nodeId, webReplayClicks(page, top)?.nodeId, "Web replay clicks something else for $top")
      assertTrue(
        menu.none { TrailblazeNodeSelectorGenerator.isTextFree(it.selector) && (it.selector.index != null || it.selector.anchors().isNotEmpty()) },
        "Offered a text-free web selector whose index or anchor replay ignores: $menu",
      )
    }
  }

  @Test
  fun `text-free preference - on web, a pick a capture can't confirm sorts after one it can`() {
    // `selector match --expect unique` checks a web tap only with a literal name and a role a
    // snapshot prints, so a number-shaped name pattern, or a named generic, comes after a pick it
    // can confirm, while a test id keeps its place as the element's own id.
    nextId = 1L
    val target = nodeOf(
      DriverNodeDetail.Web(ariaRole = "heading", ariaName = "5 items", dataTestId = "count"),
      TrailblazeNode.Bounds(0, 0, 400, 50),
    )
    fun named(strategy: String, web: DriverNodeMatch.Web) = TrailblazeNodeSelectorGenerator.NamedSelector(TrailblazeNodeSelector(web = web), strategy)
    val pattern = named("number-shaped", DriverNodeMatch.Web(ariaRole = "heading", ariaNameRegex = NUMBER_SHAPED_TEXT))
    val namedGeneric = named("named generic", DriverNodeMatch.Web(ariaRole = "generic", ariaNameRegex = NUMBER_SHAPED_TEXT))
    val roleOnly = named("role", DriverNodeMatch.Web(ariaRole = "heading"))
    val testId = named("test id", DriverNodeMatch.Web(dataTestId = "count"))
    val ranked = TrailblazeNodeSelectorGenerator.rankCandidates(
      target,
      listOf(pattern, namedGeneric, roleOnly, testId),
      prefer = TrailblazeNodeSelectorGenerator.SelectorPreference.TEXT_FREE,
    ) { true }
    assertEquals(listOf("test id", "role", "number-shaped", "named generic"), ranked.map { it.strategy })
  }

  @Test
  fun `text-free preference - on web, a text run is the role text as written`() {
    // Replay takes the text-run lookup only for `text`; `Text` is looked up as role generic.
    nextId = 1L
    val target = nodeOf(DriverNodeDetail.Web(ariaRole = "text", ariaName = "Terms"), TrailblazeNode.Bounds(0, 0, 400, 50))
    fun named(role: String) = TrailblazeNodeSelectorGenerator.NamedSelector(
      TrailblazeNodeSelector(web = DriverNodeMatch.Web(ariaRole = role, ariaNameRegex = "Terms")),
      role,
    )
    val ranked = TrailblazeNodeSelectorGenerator.rankCandidates(
      target,
      listOf(named("Text"), named("text")),
      prefer = TrailblazeNodeSelectorGenerator.SelectorPreference.TEXT_FREE,
    ) { true }
    assertEquals(listOf("text", "Text"), ranked.map { it.strategy })
  }

  @Test
  fun `text-free preference - on web, an indexed pick keeps its name literal`() {
    // `a.b` as a pattern also matches "aXb", so replay's `.nth(1)` over it would land on the
    // first "a.b" button. Repeated "Other" buttons and "a.b" links keep role, name and index all
    // needed.
    nextId = 1L
    fun web(role: String, name: String, top: Int, nthIndex: Int = 0) = nodeOf(
      DriverNodeDetail.Web(ariaRole = role, ariaName = name, nthIndex = nthIndex, isInteractive = true),
      TrailblazeNode.Bounds(0, top, 400, top + 50),
    )
    val secondAdotB = web("button", "a.b", 100, nthIndex = 1)
    val root = nodeOf(
      DriverNodeDetail.Web(ariaRole = "main"),
      TrailblazeNode.Bounds(0, 0, 400, 1000),
      listOf(
        web("button", "aXb", 0),
        web("button", "a.b", 50),
        secondAdotB,
        web("button", "Other", 150),
        web("button", "Other", 200, nthIndex = 1),
        web("link", "a.b", 250),
        web("link", "a.b", 300, nthIndex = 1),
      ),
    )

    val top = textFreeTop(root, secondAdotB).selector
    assertEquals(secondAdotB.nodeId, webReplayClicks(root.aggregate(), top)?.nodeId, "Web replay clicks something else for $top")
  }

  @Test
  fun `text-free preference - on web, no pick looks an element up by a role replay has no lookup for`() {
    // The snapshot shows an `iframe` role that Playwright has no ARIA lookup for; replay would
    // look it up as `generic` and find some other element.
    nextId = 1L
    val frame = nodeOf(DriverNodeDetail.Web(ariaRole = "iframe"), TrailblazeNode.Bounds(0, 0, 400, 300))
    val pay = nodeOf(DriverNodeDetail.Web(ariaRole = "button", ariaName = "Pay", isInteractive = true), TrailblazeNode.Bounds(0, 400, 400, 450))
    val root = nodeOf(DriverNodeDetail.Web(ariaRole = "main"), TrailblazeNode.Bounds(0, 0, 400, 1000), listOf(frame, pay))

    val menu = TrailblazeNodeSelectorGenerator.enumerateSelectorCandidates(
      root,
      frame,
      prefer = TrailblazeNodeSelectorGenerator.SelectorPreference.TEXT_FREE,
    )
    assertTrue(
      menu.none { it.selector.web?.let(::webFieldsReplayUses)?.ariaRole == "iframe" },
      "Offered a pick replay looks up by the iframe role: $menu",
    )
  }

  /**
   * The element of [page] (document order) web replay clicks for [selector]: the locator it builds
   * from [webFieldsReplayUses], then `.nth(nthIndex)` or `.first()`. A role replay has no ARIA
   * lookup for (the snapshot's `text` without a name, or one outside [WEB_REPLAY_ARIA_ROLES]) is
   * looked up as `generic`. Null when it builds no locator, or a CSS one this can't run.
   */
  private fun webReplayClicks(page: List<TrailblazeNode>, selector: TrailblazeNodeSelector): TrailblazeNode? {
    val web = webFieldsReplayUses(selector.web ?: return null) ?: return null
    if (web.cssSelector != null) return null
    val textRun = web.ariaRole == "text" && web.ariaNameRegex != null
    val role = if (!textRun && web.ariaRole !in WEB_REPLAY_ARIA_ROLES) "generic" else web.ariaRole
    val found = page.filter { node ->
      val d = node.driverDetail as? DriverNodeDetail.Web ?: return@filter false
      if (web.dataTestId != null) return@filter d.dataTestId == web.dataTestId
      d.ariaRole == role &&
        (web.ariaNameRegex == null || d.ariaName?.let { Regex(web.ariaNameRegex!!).matches(it) } == true) &&
        (textRun || web.headingLevel == null || d.headingLevel == web.headingLevel)
    }
    return found.getOrNull(web.nthIndex ?: 0)
  }

  @Test
  fun `text-free preference - on iOS Maestro, a pick its Maestro fallback keeps whole ranks first`() {
    // When the tree lookup misses, replay lowers an iosMaestro selector to Maestro, which has no
    // class matcher: "the UILabel below the header" would widen to "anything below the header",
    // which here is the Checkout button too.
    nextId = 1L
    fun label(text: String, top: Int) =
      nodeOf(DriverNodeDetail.IosMaestro(className = "UILabel", text = text), TrailblazeNode.Bounds(0, top, 400, top + 100))
    val header = nodeOf(
      DriverNodeDetail.IosMaestro(className = "UIView", resourceId = "cart-header"),
      TrailblazeNode.Bounds(0, 100, 400, 200),
    )
    val count = label("3 items", 200)
    val button = nodeOf(DriverNodeDetail.IosMaestro(className = "UIButton", text = "Checkout"), TrailblazeNode.Bounds(0, 300, 400, 400))
    val root = nodeOf(
      DriverNodeDetail.IosMaestro(),
      TrailblazeNode.Bounds(0, 0, 400, 1000),
      listOf(label("Cart", 0), header, count, button),
    )

    val menu = TrailblazeNodeSelectorGenerator.enumerateSelectorCandidates(
      root,
      count,
      prefer = TrailblazeNodeSelectorGenerator.SelectorPreference.TEXT_FREE,
    ).map { it.selector }
    fun usesClass(s: TrailblazeNodeSelector): Boolean = s.iosMaestro?.classNameRegex != null || s.anchors().any(::usesClass)

    val top = menu.first()
    assertTrue(TrailblazeNodeSelectorGenerator.isTextFree(top) && !usesClass(top), "Maestro fallback drops this pick's class: $top")
    assertTrue(resolvesUniquelyTo(root, top, count), "$top")
    assertTrue(menu.any { TrailblazeNodeSelectorGenerator.isTextFree(it) && usesClass(it) }, "Class-based picks stay in the menu: $menu")
  }
}
