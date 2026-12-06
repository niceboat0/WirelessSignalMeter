package com.craxiom.networksurvey.ui.rootdiag

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guards the modem DIAG event semantics table against the collector's
 * `diag_event_name()` list, and keeps the display-only localization from
 * changing what a record claims.
 */
class DiagEventSemanticsTest {
    /* Mirrors k_event_codes / diag_event_name() in cpp/diag_event.h. */
    private val collectorIds = setOf(
        417, 418, 557, 558, 1607, 1608, 1612, 1613, 1807, 1808, 1721, 1741, 1742, 1820, 2201,
        3189, 3243, 3270, 3271, 3272, 3274, 3275, 3279, 3281,
    )

    private val families = setOf("service", "link", "handover", "redirection", "reselection", "scg")
    private val phases = setOf("state", "loss", "request", "failure", "release")
    private val claims = setOf(
        DiagEventSemantics.NC_MODEM_REPORT,
        DiagEventSemantics.NC_END_IS_NOT_SUCCESS,
        DiagEventSemantics.NC_OOS_IS_MODEM_STATE,
        DiagEventSemantics.NC_SCG_IS_NOT_RRC_DROP,
        DiagEventSemantics.NC_LINK_IS_TEMPORAL,
    )

    @Test
    fun everySubscribedCollectorEventHasAMeaning() {
        assertEquals(collectorIds, DiagEventSemantics.knownIds)
        for (id in collectorIds) assertNotNull("missing meaning for $id", DiagEventSemantics.of(id))
    }

    @Test
    fun meaningsUseKnownFamiliesPhasesAndClaims() {
        for (id in DiagEventSemantics.knownIds) {
            val meaning = DiagEventSemantics.of(id)!!
            assertTrue("family ${meaning.family} for $id", meaning.family in families)
            assertTrue("phase ${meaning.phase} for $id", meaning.phase in phases)
            assertTrue("non-claim ${meaning.nonClaim} for $id", meaning.nonClaim in claims)
            assertTrue("blank title for $id", meaning.titleZh.isNotBlank())
            assertTrue("blank key for $id", meaning.titleKey.isNotBlank())
        }
    }

    @Test
    fun titleKeysAreUniqueSoResourceLookupCannotCollide() {
        val keys = DiagEventSemantics.knownIds.map { DiagEventSemantics.of(it)!!.titleKey }
        assertEquals(keys.size, keys.toSet().size)
    }

    @Test
    fun onlyModemRecordsAreHardwareEvents() {
        assertTrue(DiagEventSemantics.isHardwareEvent("EVENT", 1607))
        /* RRC-derived events share type="event" but carry no event_id. */
        assertFalse(DiagEventSemantics.isHardwareEvent("", -1))
        assertFalse(DiagEventSemantics.isHardwareEvent("EVENT", -1))
        assertFalse(DiagEventSemantics.isHardwareEvent("EVENT", 0))
        assertFalse(DiagEventSemantics.isHardwareEvent("B821", 1607))
    }

    @Test
    fun outOfServiceIsAStateLossNotADrop() {
        val meaning = DiagEventSemantics.of(1607)!!
        assertEquals("service", meaning.family)
        assertEquals("loss", meaning.phase)
        assertEquals(DiagEventSemantics.NC_OOS_IS_MODEM_STATE, meaning.nonClaim)
    }

    @Test
    fun scgFailureIsNotAnRrcDrop() {
        val meaning = DiagEventSemantics.of(3243)!!
        assertEquals("scg", meaning.family)
        assertEquals("failure", meaning.phase)
        assertEquals(DiagEventSemantics.NC_SCG_IS_NOT_RRC_DROP, meaning.nonClaim)
    }

    @Test
    fun endReportsNeverClaimTargetAccessSuccess() {
        for (id in listOf(1808, 3272, 3275)) {
            val meaning = DiagEventSemantics.of(id)!!
            assertEquals("release", meaning.phase)
            assertEquals(DiagEventSemantics.NC_END_IS_NOT_SUCCESS, meaning.nonClaim)
            assertTrue(meaning.phase != "success")
        }
    }

    @Test
    fun handoverFailuresStayInTheHandoverFamily() {
        for (id in listOf(1613, 3189, 3281, 3274)) {
            val meaning = DiagEventSemantics.of(id)!!
            assertEquals("handover", meaning.family)
            assertEquals("failure", meaning.phase)
        }
    }

    @Test
    fun reselectionEventsAreGroupedWithMobility() {
        assertEquals("reselection", DiagEventSemantics.of(1612)!!.family)
        assertEquals("reselection", DiagEventSemantics.of(2201)!!.family)
    }

    @Test
    fun unknownEventIdHasNoMeaning() {
        assertNull(DiagEventSemantics.of(9999))
        assertNull(DiagEventSemantics.of(-1))
    }

    @Test
    fun effectiveFieldsPreferTheTableForKnownIdsSoOldRecordsGetFixedWording() {
        /* An old recording stored only the English name; the table still wins. */
        assertEquals("lte_rrc_out_of_service", DiagEventSemantics.effectiveTitleKey("LTE_RRC_OUT_OF_SERVICE", 1607))
        assertEquals("loss", DiagEventSemantics.effectivePhase("", 1607))
        assertEquals(
            DiagEventSemantics.NC_OOS_IS_MODEM_STATE,
            DiagEventSemantics.effectiveNonClaim("", 1607),
        )
    }

    @Test
    fun effectiveFieldsKeepStoredValuesWhenTheIdIsUnknown() {
        /* Forward-compat: a newer collector event the table has not learned yet. */
        assertEquals("future_event", DiagEventSemantics.effectiveTitleKey("future_event", 4095))
        assertEquals("failure", DiagEventSemantics.effectivePhase("failure", 4095))
        assertEquals("some_claim", DiagEventSemantics.effectiveNonClaim("some_claim", 4095))
    }

    @Test
    fun effectiveFieldsDoNotInventValuesForPlainEvents() {
        /* RRC-derived events carry no event_id; nothing is fabricated. */
        assertEquals("", DiagEventSemantics.effectiveTitleKey("", -1))
        assertEquals("", DiagEventSemantics.effectivePhase("", -1))
        assertEquals("", DiagEventSemantics.effectiveNonClaim("", -1))
    }

    @Test
    fun taskTitleUsesTheChineseMeaningWhenEventIdIsKnown() {
        assertEquals(
            "LTE 无服务",
            formatDiagnosticEventTitle(
                "event", "LTE", "LTE", "LTE_RRC_OUT_OF_SERVICE", "LTE_RRC_OUT_OF_SERVICE",
                -1, -1, ":::", false, 1607,
            ),
        )
        assertEquals(
            "NR SCG 失败",
            formatDiagnosticEventTitle(
                "event", "NR", "NR", "NR5G_RRC_SCG_FAILURE", "NR5G_RRC_SCG_FAILURE",
                -1, -1, ":::", false, 3243,
            ),
        )
    }

    @Test
    fun unknownEventIdKeepsTheExistingFallback() {
        assertEquals(
            "SOME_NEW_EVENT",
            formatDiagnosticEventTitle(
                "event", "NR", "NR", "SOME_NEW_EVENT", "SOME_NEW_EVENT",
                -1, -1, ":::", false, 9999,
            ),
        )
    }

    @Test
    fun recordsWithoutEventIdAreUnchanged() {
        /* Regression: RRC-derived events and NAS titles must not shift. */
        assertEquals(
            "A3 Event",
            formatDiagnosticEventTitle("event", "NR", "NR", "A3 Event", "mr_trigger", -1, -1, "", false),
        )
        assertEquals(
            "NR 会话释放 · PSI 1",
            formatDiagnosticEventTitle("nas_release", "NR", "NR", "", "", 1, -1, ":::", false),
        )
    }
}