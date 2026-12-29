package com.craxiom.networksurvey.ui.rootdiag

import android.app.Application
import com.craxiom.messaging.NrRecordData
import com.google.protobuf.Int32Value
import com.google.protobuf.Int64Value
import com.google.protobuf.StringValue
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
class ServingSpectrumTest {
    private val cell = ServingIdentity("NR", 1234, 113, 627264, 460, 1, 2)
    private val known = SpectrumSnapshot(cell, 2, 1, ServingSpectrum.of(78, 100.0))
    private val empty = known.copy(spectrum = ServingSpectrum.of(null))

    @Test fun sparseReportsDoNotEraseConfirmedIdentityOrSpectrum() {
        val sparse = empty.copy(cell = cell.copy(cid = 0, mcc = -1, mnc = -1, mncDigits = -1),
            spectrum = ServingSpectrum.of(0, 0.0, Double.NaN, 65535.0))
        var displayed = known
        repeat(123) { displayed = sparse.retain(displayed) }
        assertEquals(known.spectrum, displayed.spectrum)
        assertTrue(displayed.heldBand && displayed.heldWidth)
        assertEquals(cell, displayed.cell)
        assertEquals(known, known.retain(displayed))
        assertEquals(empty.spectrum, sparse.retain(null).spectrum)
    }

    @Test fun updateEachFieldIndependentlyAndDiscardWidthOnBandChange() {
        val partial = empty.copy(spectrum = ServingSpectrum.of(null, 80.0)).retain(known)
        assertEquals(ServingSpectrum.of(78, 80.0), partial.spectrum)
        assertTrue(partial.heldBand)
        assertFalse(partial.heldWidth)
        assertEquals(partial.spectrum, empty.copy(spectrum = ServingSpectrum.of(78)).retain(partial).spectrum)
        val changed = empty.copy(spectrum = ServingSpectrum.of(77))
        assertEquals(changed, changed.retain(partial))
    }

    @Test fun incompatibleIdentityNeverBorrowsSpectrum() {
        val hidden = empty.copy(cell = cell.copy(cid = 0, mnc = -1, mncDigits = -1)).retain(known)
        for (other in listOf(cell.copy(arfcn = 627265), cell.copy(pci = 111), cell.copy(cid = 4567),
            cell.copy(mcc = 461), cell.copy(mnc = 2), cell.copy(mncDigits = 3), cell.copy(rat = "LTE"),
            cell.copy(pci = -1), cell.copy(arfcn = -1))) {
            assertEquals(empty.spectrum, empty.copy(cell = other).retain(hidden).spectrum)
        }
        val fallback = empty.copy(diagSim = null).retain(known)
        assertEquals(known.spectrum, fallback.spectrum)
        assertEquals(empty.spectrum, empty.copy(diagSim = 2).retain(fallback).spectrum)
        assertEquals(empty.spectrum, empty.copy(epoch = 3).retain(fallback).spectrum)
    }

    @Test fun lteChannelZeroAndFractionalBandwidthAreValid() {
        val lte = known.copy(cell = cell.copy(rat = "LTE", arfcn = 0, pci = 0),
            spectrum = ServingSpectrum.of(1, 1.4))
        val latest = lte.copy(spectrum = ServingSpectrum.of(null, 0.0)).retain(lte)
        assertEquals("1.4 MHz", bandwidthMhzText(latest.spectrum.widths))
    }

    @Test fun ambiguousNrChannelRequiresReportedBand() {
        val data = NrRecordData.newBuilder().setPci(Int32Value.of(cell.pci))
            .setNarfcn(Int32Value.of(cell.arfcn)).setNci(Int64Value.of(cell.cid))
            .setMcc(Int32Value.of(460)).setMnc(Int32Value.of(1)).setPlmn(StringValue.of("460-01")).build()
        val android = AndroidSpectrum.nr(data, intArrayOf(78), 100_000)
        assertEquals(cell, android.cell)
        assertEquals(empty.spectrum, AndroidSpectrum.nr(data, null, 0).raw)
        assertEquals(known.spectrum, android.supplement(cell, empty.spectrum))
        assertEquals(empty.spectrum, android.supplement(cell.copy(cid = 9), empty.spectrum))
        val otherBand = ServingSpectrum.of(77)
        assertEquals(otherBand, android.supplement(cell, otherBand))
        val multiple = AndroidSpectrum.nr(data, intArrayOf(77, 78), 0).raw
        assertNull(multiple.band)
        assertEquals(listOf(77, 78), multiple.bands)
    }

    @Test fun nrCellIsOnlyAFallbackAndDoesNotMutateServingOrLaterReplayFrames() {
        val data = JSONObject().put("pci", 113).put("arfcn", 627264).put("cid", 1234)
        val config = JSONObject(data.toString()).put("type", "nr_cell").put("band", 78).put("dl_bw_mhz", 100)
        val records = mapOf("nr_cell" to listOf(DiagRecord(1, 1, config)))
        assertEquals(known.spectrum, servingConfiguration(cell, data, records).spectrum)
        assertFalse(data.has("band") || data.has("bw_mhz"))
        assertEquals(empty.spectrum, servingConfiguration(cell, data, emptyMap()).spectrum)
        assertEquals(empty.spectrum, servingConfiguration(cell.copy(cid = 4567), data, records).spectrum)
        assertEquals(ServingSpectrum.of(78, 80.0),
            servingConfiguration(cell, data.put("bw_mhz", 80), records).spectrum)
    }
}
