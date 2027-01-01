package com.craxiom.networksurvey.ui.rootdiag

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Plain JVM tests of the signalling filter tree, search, counts, event grouping and navigation. */
class SignalingFilterTest {
    private val nrPaging = SignalingKind(SignalingLayer.RrcNr, "PCCH", "Paging")
    private val nrReconf = SignalingKind(SignalingLayer.RrcNr, "DL-DCCH", "RRCReconfiguration")
    private val nrSib = SignalingKind(SignalingLayer.RrcNr, "BCCH-DL-SCH", "SIB1")
    private val lteMr = SignalingKind(SignalingLayer.RrcLte, "UL-DCCH", "MeasurementReport")
    private val lteUndecoded = SignalingKind(SignalingLayer.RrcLte, SUB_UNDECODED, "PDU")
    private val reg = SignalingKind(SignalingLayer.Nas5gs, "5GMM", "Registration Request")
    private val invite = SignalingKind(SignalingLayer.Ims, "SIP", "INVITE")
    private val known = listOf(nrPaging, nrReconf, nrSib, lteMr, lteUndecoded, reg, invite)

    private fun entry(id: Long, kind: SignalingKind, text: String, time: Long = id * 1000) =
        SignalingEntry(id, time, kind, "DL", SignalingSearch.text(listOf(kind.name, kind.sub, text)))

    @Test
    fun defaultHidesUndecodedAndDiagnosticsOnly() {
        val state = SignalingFilterState()
        assertTrue(state.isHidden(lteUndecoded))
        assertTrue(state.isHidden(SignalingKind(SignalingLayer.NasEps, SUB_DIAGNOSTIC, "x")))
        assertFalse(state.isHidden(nrPaging))
        assertFalse(state.isHidden(invite))
    }

    @Test
    fun wildcardAndPrefixPatterns() {
        assertTrue(SignalingFilterState.matchesPattern("rrc_nr|*", nrSib))
        assertTrue(SignalingFilterState.matchesPattern("rrc_nr|BCCH-DL-SCH|*", nrSib))
        assertTrue(SignalingFilterState.matchesPattern("rrc_nr|BCCH-DL-SCH", nrSib))
        assertTrue(SignalingFilterState.matchesPattern("rrc_nr|*|SIB1", nrSib))
        assertFalse(SignalingFilterState.matchesPattern("rrc_nr|*|SIB2", nrSib))
        assertFalse(SignalingFilterState.matchesPattern("rrc_lte|*", nrSib))
        // A SIB first seen after the rule was saved is hidden too.
        val state = SignalingFilterState(setOf("rrc_nr|BCCH-DL-SCH|*"))
        assertTrue(state.isHidden(SignalingKind(SignalingLayer.RrcNr, "BCCH-DL-SCH", "SIB19")))
    }

    @Test
    fun triStateOfNodes() {
        val state = SignalingFilterState(setOf(nrPaging.key))
        val nr = listOf(nrPaging, nrReconf, nrSib)
        assertEquals(NodeState.Partial, state.nodeState(nr))
        assertEquals(NodeState.Off, state.nodeState(listOf(nrPaging)))
        assertEquals(NodeState.On, state.nodeState(listOf(nrReconf)))
        assertEquals(NodeState.Off, state.setLayer(SignalingLayer.RrcNr, false).nodeState(nr))
        assertEquals(NodeState.On, state.setLayer(SignalingLayer.RrcNr, true).nodeState(nr))
    }

    @Test
    fun showingOneLeafOfHiddenLayerKeepsSiblingsHidden() {
        val hiddenLayer = SignalingFilterState(emptySet()).setLayer(SignalingLayer.RrcNr, false)
        val next = hiddenLayer.setKind(nrReconf, true, known)
        assertFalse(next.isHidden(nrReconf))
        assertTrue(next.isHidden(nrPaging))
        assertTrue(next.isHidden(nrSib))
        assertFalse(next.isHidden(lteMr))
        val sub = hiddenLayer.setSub(SignalingLayer.RrcNr, "PCCH", true, known)
        assertFalse(sub.isHidden(nrPaging))
        assertTrue(sub.isHidden(nrSib))
    }

    @Test
    fun onlyLayersKeepsDefaultsInsideKeptLayers() {
        val state = SignalingFilterState.onlyLayers(listOf(SignalingLayer.RrcLte))
        assertTrue(state.isHidden(nrPaging))
        assertTrue(state.isHidden(reg))
        assertFalse(state.isHidden(lteMr))
        assertTrue(state.isHidden(lteUndecoded))
        val nas = SignalingFilterState.onlyLayers(listOf(SignalingLayer.Nas5gs, SignalingLayer.NasEps))
        assertFalse(nas.isHidden(reg))
        assertTrue(nas.isHidden(invite))
        assertEquals(state, SignalingFilterState().onlyLayer(SignalingLayer.RrcLte))
    }

    @Test
    fun serializeRoundTrip() {
        val state = SignalingFilterState(setOf(nrPaging.key, "ims|*"))
        assertEquals(state, SignalingFilterState.parse(state.serialize()))
        assertEquals(SignalingFilterState(), SignalingFilterState.parse(null))
        assertEquals(SignalingFilterState(emptySet()), SignalingFilterState.parse(""))
    }

    @Test
    fun searchTermsAreAndAndKeyValueIsPhrase() {
        assertEquals(listOf("pci 245", "reconfiguration"), SignalingSearch.terms("  PCI:245   Reconfiguration "))
        assertEquals(listOf("a:"), SignalingSearch.terms("a:"))
        val text = SignalingSearch.text(listOf("RRCReconfiguration", null, " PCI 245 ", ""))
        assertTrue(SignalingSearch.matches(text, SignalingSearch.terms("pci:245 reconf")))
        assertFalse(SignalingSearch.matches(text, SignalingSearch.terms("pci:245 paging")))
        assertFalse(SignalingSearch.matches("arfcn 245", SignalingSearch.terms("pci:245")))
    }

    @Test
    fun viewFiltersBeforeSearchAndCountsHits() {
        val entries = listOf(
            entry(1, nrPaging, "pci 245"),
            entry(2, nrReconf, "pci 245"),
            entry(3, lteUndecoded, "pci 245"),
            entry(4, lteMr, "pci 12"),
        )
        val all = applySignalingView(entries, SignalingFilterState(), "")
        assertEquals(listOf(1L, 2L, 4L), all.ids)
        assertNull(all.hits)
        // Search only looks inside the filtered set: the undecoded record stays hidden.
        val hit = applySignalingView(entries, SignalingFilterState(), "pci:245")
        assertEquals(listOf(1L, 2L), hit.ids)
        assertEquals(2, hit.hits)
        assertEquals(0, applySignalingView(entries, SignalingFilterState(), "nothing").hits)
    }

    @Test
    fun kindTreeCounts() {
        val entries = listOf(entry(1, nrPaging, ""), entry(2, nrPaging, ""), entry(3, nrReconf, ""), entry(4, lteMr, ""))
        val tree = SignalingKindTree.build(entries)
        assertEquals(listOf(SignalingLayer.RrcNr, SignalingLayer.RrcLte), tree.layers.map { it.layer })
        assertEquals(3, tree.countOf(SignalingLayer.RrcNr))
        assertEquals(0, tree.countOf(SignalingLayer.Ims))
        val pcch = tree.layers.first().subs.first { it.name == "PCCH" }
        assertEquals(2, pcch.count)
        assertEquals(2, pcch.leaves.single().count)
        assertEquals(3, tree.kinds.size)
    }

    @Test
    fun eventCategoryCounts() {
        val events = listOf(
            "process_event" to "handover", "process_event" to "reselection", "process_event" to "prach",
            "process_event" to "call", "process_event" to "ims_register", "process_event" to "weird", "cell_change" to "",
        )
        val counts = eventCategoryCounts(events)
        assertEquals(7, counts[EventCategory.All])
        assertEquals(2, counts[EventCategory.Handover])
        assertEquals(1, counts[EventCategory.Access])
        assertEquals(1, counts[EventCategory.Registration])
        assertEquals(1, counts[EventCategory.Call])
        assertEquals(2, counts[EventCategory.Other])
    }

    @Test
    fun severity() {
        assertEquals(EventSeverity.Bad, eventSeverity("failure"))
        assertEquals(EventSeverity.Bad, eventSeverity("request", "RegistrationReject"))
        assertEquals(EventSeverity.Bad, eventSeverity("", "rlf"))
        assertEquals(EventSeverity.Good, eventSeverity("success", "handover_success"))
        assertEquals(EventSeverity.Neutral, eventSeverity("request", "handover_request"))
    }

    @Test
    fun groupsBySecondKeepingOrder() {
        val newestFirst = listOf(3_900L, 3_100L, 2_500L, 0L, 3_200L)
        val groups = groupBySecond(newestFirst) { it }
        assertEquals(listOf(3L, 2L, -1L, 3L), groups.map { it.second })
        assertEquals(listOf(3_900L, 3_100L), groups.first().items)
        assertTrue(groupBySecond(emptyList<Long>()) { it }.isEmpty())
    }

    @Test
    fun chronologicalNavigationIsOldestFirstWhateverTheListOrder() {
        data class R(val id: Long, val t: Long)
        val live = listOf(R(3, 300), R(2, 200), R(1, 200), R(0, 100))
        val replay = live.reversed()
        val expected = listOf(0L, 1L, 2L, 3L)
        assertEquals(expected, chronological(live, R::t, R::id).map { it.id })
        assertEquals(expected, chronological(replay, R::t, R::id).map { it.id })
        // Previous (index - 1) of message 2 is the older message 1 in both orders.
        val ordered = chronological(replay, R::t, R::id)
        assertEquals(1L, ordered[ordered.indexOfFirst { it.id == 2L } - 1].id)
    }
}
