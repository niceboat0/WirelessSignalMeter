package com.craxiom.networksurvey.ui.rootdiag

import android.app.Application
import com.craxiom.networksurvey.model.NrCarrier
import com.craxiom.networksurvey.model.NrCarrier.CaState
import com.craxiom.networksurvey.model.NrCarrier.Identity
import com.craxiom.networksurvey.model.NrCarrier.Role
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * #130: NR CA n41 + n41 + n28 (Xiaomi 23127PN0CC / SM8650). The rows below are what the collector emits for
 * the capture's three serving carriers: PCI 412 / 524910, PCI 411 / 504990 (both n41) and PCI 28 / 152650 (n28).
 * B825 on this modem is v3.6 and B9A7 is v3.1; see nr_ca_layout_test.c for the byte-level side.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class NrCaBandSummaryTest {
    private val pcc = Identity(412, 524_910)
    private val scc1 = Identity(411, 504_990)
    private val scc2 = Identity(28, 152_650)

    @Test fun b825V36ThreeCarriersReachTheCarrierTableWithSameBandRowsKeptApart() {
        val state = RootNrCarriers()
        state.accept(serving(), 1_000)
        state.accept(config("3.6"), 1_100)
        val rows = state.snapshot(1_100)
        assertEquals(listOf(pcc, scc1, scc2), rows.map { it.identity() })
        assertEquals(listOf("n41", "n41", "n28"), rows.map { it.band() })
        assertEquals(listOf(Role.PRIMARY, Role.SECONDARY, Role.SECONDARY), rows.map { it.role() })
        assertEquals(190, NrCarrier.totalBandwidthMhz(rows))

        val summary = nrCaSummary(rows, pcc.pci(), pcc.arfcn())!!
        assertEquals("n41+n41+n28", summary.bands)
        assertEquals(190, summary.totalBandwidthMhz)
        assertEquals("190 MHz", summary.bandwidthText)
        assertEquals(3, summary.count)
    }

    @Test fun tentativeB825StillNeverBuildsTheTable() {
        // What 1.2.2 emitted for every B825 v3.6 packet: the table stayed empty and only the PCC band showed.
        val state = RootNrCarriers()
        state.accept(serving(), 1_000)
        state.accept(config("3.6").put("tentative", 1), 1_100)
        assertTrue(state.snapshot(1_100).isEmpty())
    }

    @Test fun b9a7V31StateJoinsAllThreeCarriers() {
        val state = RootNrCarriers()
        state.accept(serving(), 1_000)
        state.accept(config("3.6"), 1_100)
        val result = state.acceptCaState(JSONObject().put("type", "nr_ca_state").put("src", "B9A7").put("ver", "3.1")
            .put("tentative", 0).put("t", 101_500).put("cc", JSONArray()
                .put(ca(0, pcc, 41, 2)).put(ca(1, scc1, 41, 2)).put(ca(2, scc2, 28, 1))), 1_200)
        assertEquals("matched", result)
        assertEquals(listOf(CaState.ACTIVATED, CaState.ACTIVATED, CaState.CONFIGURED),
            state.snapshot(1_200).map { it.downlinkState() })
    }

    @Test fun summaryNeedsTwoLiveCarriersAndTheServingPrimary() {
        val rows = listOf(
            NrCarrier(pcc, Role.PRIMARY, 0, "n41", 60, false),
            NrCarrier(scc2, Role.SECONDARY, 2, "n28", 0, false),
            NrCarrier(scc1, Role.SECONDARY, 1, "n41", 100, false),
        )
        val partial = nrCaSummary(rows, pcc.pci(), pcc.arfcn())!!
        assertEquals("n41+n41+n28", partial.bands)
        assertNull(partial.totalBandwidthMhz)
        assertEquals("PCC 60 MHz", partial.bandwidthText)
        assertNull(nrCaSummary(rows, scc1.pci(), scc1.arfcn()))
        assertNull(nrCaSummary(rows.take(1), pcc.pci(), pcc.arfcn()))
        assertNull(nrCaSummary(rows.map { it.asLastObservation() }, pcc.pci(), pcc.arfcn()))
        assertEquals("n41+?", nrCaSummary(listOf(rows[0], NrCarrier(scc1, Role.SECONDARY, 1, "", 0, false)),
            pcc.pci(), pcc.arfcn())!!.bands)
    }

    private fun serving() = JSONObject().put("type", "serving").put("rat", "NR").put("seen_age_ms", 0)
        .put("pci", pcc.pci()).put("arfcn", pcc.arfcn()).put("t", 100_000).put("cid", 4_767_746)

    private fun config(version: String) = JSONObject().put("type", "nr_cfg").put("src", "B825").put("ver", version)
        .put("tentative", 0).put("state", "connected").put("t", 101_000)
        .put("pci", pcc.pci()).put("ssb_arfcn", pcc.arfcn()).put("ncells", 3).put("cells", JSONArray()
            .put(row(0, pcc, 521_000, 41, 60)).put(row(1, scc1, 513_000, 41, 100)).put(row(2, scc2, 152_690, 28, 30)))

    private fun row(cc: Int, id: Identity, dl: Int, band: Int, bandwidth: Int) = JSONObject().put("cc", cc)
        .put("pci", id.pci()).put("band", band).put("dl_arfcn", dl).put("ssb_arfcn", id.arfcn())
        .put("bw_mhz", bandwidth).put("scs_khz", if (band == 28) 15 else 30).put("max_layers", 4)

    private fun ca(cc: Int, id: Identity, band: Int, dl: Int) = JSONObject().put("cc", cc).put("pci", id.pci())
        .put("ssb_arfcn", id.arfcn()).put("band", band).put("dl", dl).put("ul", dl)
}
