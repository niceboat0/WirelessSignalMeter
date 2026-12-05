package com.craxiom.networksurvey.ui.rootdiag

import android.app.Application
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SignalPageReadingTest {
    @Test fun lteAmbrHasApnLabelsAndMbitUnits() {
        val fields = nasAmbrFields(false, JSONObject().put("ambr_dl_mbps", 512).put("ambr_ul_mbps", 128))
        assertEquals(listOf("DL APN-AMBR", "UL APN-AMBR"), fields.map { it.label })
        assertEquals(listOf("512 Mbps", "128 Mbps"), fields.map { it.value })
        assertEquals(listOf("-", "-"), nasAmbrFields(false, null).map { it.value })
        assertEquals("DL Session-AMBR", nasAmbrFields(true, null).first().label)
    }

    @Test fun sameSessionIdKeepsDistinctSimMenuEntries() {
        val first = JSONObject().put("sim", 1).put("ebi", 5)
        val second = JSONObject().put("sim", 2).put("ebi", 5)
        assertEquals("1:5", nasSessionKey(false, first))
        assertEquals("2:5", nasSessionKey(false, second))
        assertEquals("SIM 1 · EBI 5", nasSessionLabel(nasSessionKey(false, first), false))
        assertEquals("0:5", nasSessionKey(false, JSONObject().put("ebi", 5)))
        assertEquals("2:5", nasSessionKey(false, second.put("ebi", 6).put("linked_ebi", 5)))
    }

    @Test fun lteRarTaMatchesCellSubscriptionAndValidRange() {
        val serving = JSONObject().put("pci", 10).put("arfcn", 0).put("sim", 1)
        fun rar(id: Long, sim: Int = 1, pci: Int = 10, arfcn: Int = 0, ta: Int = 100) =
            DiagRecord(id, id, JSONObject().put("type", "lte_rach").put("src", "0xB168").put("t", id)
                .put("sim", sim).put("pci", pci).put("arfcn", arfcn).put("ta", ta))
        val records = listOf(rar(1), rar(2, ta = 0), rar(3, sim = 2), rar(4, pci = 11),
            rar(5, arfcn = 100), rar(6, ta = 65535))
        assertEquals(0, lastRarTimingAdvance("LTE", serving, records))
        assertNull(lastRarTimingAdvance("LTE", serving.put("pci", 12), records))
    }

    private fun chain(source: String, pci: Int, channel: Int, rsrp: Double, at: Long, id: Long = at) =
        NeighborReading("LTE", channel, pci, NeighborMetric("%.1f".format(rsrp), rsrp), null, null,
            source, receivedAt = at, recordId = id)

    @Test fun newerB193ReplacesOlderB179() {
        val rows = listOf(
            chain("DIAG B179", 10, 1750, -110.0, 1_000),
            chain("DIAG B193", 10, 1750, -90.0, 5_000),
        )
        val merged = mergeNeighborReadings(rows)
        assertEquals(-90.0, merged.rsrp!!.value, 0.01)
        assertEquals("DIAG B193", merged.source)
    }

    @Test fun tiedB179StillWins() {
        val rows = listOf(
            chain("DIAG B193", 10, 1750, -90.0, 5_000, id = 2),
            chain("DIAG B179", 10, 1750, -91.0, 5_000, id = 1),
        )
        assertEquals(-91.0, mergeNeighborReadings(rows).rsrp!!.value, 0.01)
    }

    @Test fun freshTableKeepsOnlyTheCurrentSample() {
        val snap = neighborSnapshot(listOf(
            chain("DIAG B179", 10, 1750, -110.0, 1_000),
            chain("DIAG B193", 10, 1750, -90.0, 20_000),
        ), now = 21_000)
        assertEquals(NeighborFreshness.CURRENT, snap.freshness)
        assertEquals(-90.0, snap.rows.single().rsrp!!.value, 0.01)
    }

    @Test fun expiredReadingsAreNotAnEmptyTable() {
        val snap = neighborSnapshot(listOf(chain("DIAG B179", 10, 1750, -110.0, 1_000)), now = 20_000)
        assertEquals(NeighborFreshness.EXPIRED, snap.freshness)
        assertTrue(snap.rows.isEmpty())
    }

    @Test fun noReadingsStayEmpty() {
        val snap = neighborSnapshot(emptyList(), now = 20_000)
        assertEquals(NeighborFreshness.EMPTY, snap.freshness)
        assertTrue(snap.rows.isEmpty())
    }

    @Test fun androidNeighborsFillMissingDiagAndReplaceExpiredMeasurements() {
        val android = chain("Android API", 169, 504990, -95.0, 0)
        val missing = neighborSnapshot(listOf(android), now = 21_000)
        assertEquals(-95.0, missing.rows.single().rsrp!!.value, 0.01)
        val expired = chain("DIAG B97F", 169, 504990, -110.0, 1_000)
        assertEquals(-95.0, neighborSnapshot(listOf(expired, android), 21_000).rows.single().rsrp!!.value, 0.01)
        val fresh = expired.copy(receivedAt = 20_000)
        assertEquals(-110.0, neighborSnapshot(listOf(fresh, android), 21_000).rows.single().rsrp!!.value, 0.01)
    }

    @Test fun cellChangeDropsThePreviousSnapshotWithoutErasingTheNextReport() {
        val previous = chain("DIAG B179", 10, 1750, -110.0, 1_000)
        val next = chain("DIAG B193", 12, 1550, -95.0, 8_000)
        val waiting = neighborSnapshot(listOf(previous), now = 8_100, cellChangedAt = 7_000)
        assertEquals(NeighborFreshness.CELL_CHANGED, waiting.freshness)
        assertTrue(waiting.rows.isEmpty())
        val resumed = neighborSnapshot(listOf(previous, next), now = 8_100, cellChangedAt = 7_000)
        assertEquals(NeighborFreshness.CURRENT, resumed.freshness)
        assertEquals(12, resumed.rows.single().pci)
        assertEquals(-95.0, resumed.rows.single().rsrp!!.value, 0.01)
    }

    @Test fun restartOmitsCachedRecordsAndKeepsTheNewReport() {
        val cached = chain("DIAG B179", 10, 1750, -110.0, 1_000, id = 4)
        val fresh = chain("DIAG B193", 10, 1750, -88.0, 40_000, id = 9)
        val visible = omitCachedRecords(listOf(cached, fresh), setOf(4L)) { it.recordId }
        val snap = neighborSnapshot(visible, now = 41_000)
        assertEquals(NeighborFreshness.CURRENT, snap.freshness)
        assertEquals(-88.0, snap.rows.single().rsrp!!.value, 0.01)
    }

    @Test fun antennaMaskKeepsNonContiguousChainsOnTheSameSample() {
        val sample = JSONObject()
            .put("sinr", 12.5)
            .put("sinr_src", "B193")
            .put("sinr_rx0", -20.0)
            .put("sinr_rx2", 12.5)
        val chains = antennaSinr(sample)
        assertEquals(listOf(0, 2), chains.map { it.index })
        assertEquals("SINR Rx2", antennaSinrText(chains[1]).first)
        assertEquals("12.5 dB", antennaSinrText(chains[1]).second)
    }

    @Test fun maskWithoutRx0DoesNotInventRx0() {
        val chains = antennaSinr(JSONObject().put("sinr_rx1", 1.0).put("sinr_rx3", 4.0))
        assertEquals(listOf(1, 3), chains.map { it.index })
        assertEquals(4.0, readHeadlineSinr(JSONObject().put("sinr", 4.0), 1.0))
        assertEquals(1.0, readHeadlineSinr(JSONObject(), 1.0))
    }

    @Test fun headlineUsesReportedSinrInsteadOfMaximumAntennaChain() {
        val sample = JSONObject()
            .put("sinr", 4.0)
            .put("sinr_agg", "max_rx")
            .put("sinr_rx0", -12.0)
            .put("sinr_rx3", 18.0)
        assertEquals(4.0, readHeadlineSinr(sample, 1.0))
    }

    @Test fun bandwidthKeepsAgreedMhzAndShowsDisagreement() {
        assertEquals("40 MHz", bandwidthMhzText(listOf(40.0, 40.0)))
        assertEquals("1.4 MHz", bandwidthMhzText(listOf(1.4, null)))
        assertEquals("40 MHz · 100 MHz", bandwidthMhzText(listOf(40.0, 100.0)))
        assertNull(bandwidthMhzText(listOf(0.0, 5000.0, null)))
    }

    @Test fun nrQualityUsesDistinctValuesFromLatestFlowReport() {
        fun report(id: Long, vararg flows: Pair<Int, Int>): DiagRecord {
            val entries = JSONArray()
            flows.forEach { (qfi, quality) -> entries.put(JSONObject().put("qfi", qfi).put("5qi", quality)) }
            return DiagRecord(id, id, JSONObject().put("flows", entries))
        }

        val latest = report(2, 4 to 9, 2 to 7, 1 to 7, 0 to 6, 5 to 0)
        val earlier = report(1, 1 to 8)
        assertEquals(listOf(7, 9), nasQualityValues(nr = true, session = null, reports = listOf(latest, earlier)))
    }

    @Test fun lteQualityUsesLatestValuePerBearerAndHidesDuplicates() {
        fun bearer(id: Long, ebi: Int, quality: Int) =
            DiagRecord(id, id, JSONObject().put("ebi", ebi).put("qci", quality))

        val session = bearer(1, 5, 6)
        val reports = listOf(bearer(4, 5, 9), bearer(3, 7, 1), bearer(2, 6, 9))
        assertEquals(listOf(9, 1), nasQualityValues(nr = false, session = session, reports = reports))
    }
}
