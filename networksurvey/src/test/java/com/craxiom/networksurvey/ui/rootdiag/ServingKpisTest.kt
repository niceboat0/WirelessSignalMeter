package com.craxiom.networksurvey.ui.rootdiag

import android.app.Application
import com.craxiom.networksurvey.model.CellularProtocol
import com.craxiom.networksurvey.ui.cellular.Kpi
import com.craxiom.networksurvey.ui.cellular.androidKpis
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ServingKpisTest {
    private val now = 10_000L

    private fun sample(group: String, cc: Int, at: Long = now - 100, vararg values: Pair<String, Any>) = DiagRecord(
        id = at + cc, receivedAt = at,
        data = JSONObject().put("type", "schedule_sample").put("group", group).put("cc", cc).apply {
            values.forEach { (key, value) -> put(key, value) }
        },
    )

    @Test fun nrHeadlineTakesCsfCqiRankAndPdschMcsBler() {
        val carriers = scheduleCarriers(listOf(
            sample("nr_csf", 0, values = arrayOf("cqi_avg" to 12.4, "rank" to 3)),
            sample("nr_dl_sched", 0, values = arrayOf("mcs_avg" to 23.1, "bler_pct" to 4.2)),
            sample("nr_dl_sched", 1, values = arrayOf("mcs_avg" to 9.0)),
        ), nr = true, now = now)
        assertEquals(listOf(0, 1), carriers.carriers)
        val kpis = schedulingKpis(true, carriers.at(0))
        assertEquals("12.4", kpis.cqi)
        assertEquals("3", kpis.rank)
        assertEquals("23.1", kpis.dlMcs)
        assertEquals("4.2%", kpis.bler)
        assertEquals(4.2, kpis.blerPct!!, 0.0)
        assertEquals("9.0", schedulingKpis(true, carriers.at(1)).dlMcs)
    }

    @Test fun lteUsesDemapperRankAndFallsBackToTheServingCqiOnlyWithoutCsf() {
        val carriers = scheduleCarriers(listOf(
            sample("lte_rank", 0, values = arrayOf("rank_avg" to 1.75)),
            sample("lte_dl_sched", 0, values = arrayOf("mcs_avg" to 17)),
            sample("lte_pdsch", 0, values = arrayOf("bler_pct" to 8)),
        ), nr = false, now = now)
        val kpis = schedulingKpis(false, carriers.at(0), lteServingCqi = 11)
        assertEquals("11", kpis.cqi)
        assertEquals("1.8", kpis.rank)
        assertEquals("17", kpis.dlMcs)
        assertEquals("8.0%", kpis.bler)

        val withCsf = scheduleCarriers(listOf(sample("lte_csf", 0, values = arrayOf("cqi" to 9))), nr = false, now = now)
        assertEquals("9", schedulingKpis(false, withCsf.at(0), lteServingCqi = 11).cqi)
    }

    @Test fun staleOrMissingSamplesAreUnavailable() {
        val carriers = scheduleCarriers(listOf(
            sample("nr_dl_sched", 0, at = now - THROUGHPUT_FRESH_MS - 1, values = arrayOf("mcs_avg" to 20)),
        ), nr = true, now = now)
        assertEquals(SchedulingKpis.UNAVAILABLE, schedulingKpis(true, carriers.at(0)))
        assertSame(ScheduleCarriers.EMPTY, scheduleCarriers(emptyList(), nr = true, now = now))
        assertEquals(listOf(0), ScheduleCarriers.EMPTY.carriers)
    }

    @Test fun headlineGridOrderAndFormatting() {
        val kpis = headlineKpis(true, -88.0, -11.5, 18.25, 12, SchedulingKpis("12.4", "3", "23.1", "4.2%", 4.2))
        assertEquals(listOf("SS-RSRP", "SS-RSRQ", "SS-SINR", "TA", "CQI", "Rank", "DL MCS", "BLER"), kpis.map { it.label })
        assertEquals(listOf("-88 dBm", "-11.5 dB", "18.3 dB", "12", "12.4", "3", "23.1", "4.2%"),
            kpis.map { it.textWithUnit })
        assertEquals(listOf(0, 1, 2), kpis.filter { it.paletteIndex >= 0 }.map { it.paletteIndex })
        val lte = headlineKpis(false, null, null, null, null, SchedulingKpis.UNAVAILABLE)
        assertEquals("RSRP", lte.first().label)
        assertEquals(List(8) { SIGNAL_UNAVAILABLE }, lte.map { it.textWithUnit })
        assertNull(lte.first().value)
    }

    @Test fun androidFallbackFillsWhatTelephonyReports() {
        val lte = androidKpis(CellularProtocol.LTE, -85, -10, 15, "3", "")
        assertEquals(listOf("-85 dBm", "-10 dB", "15 dB", "3", "-", "-", "-", "-"), lte.map(Kpi::textWithUnit))
        assertEquals(listOf("RSSI", "RSCP"), androidKpis(CellularProtocol.UMTS, -70, -120, null, "", "").map { it.label })
        assertEquals("-", androidKpis(CellularProtocol.UMTS, -70, -120, null, "", "")[1].text)
        assertEquals(emptyList<Kpi>(), androidKpis(CellularProtocol.NONE, null, null, null, "", ""))
    }
}
