package com.craxiom.networksurvey.ui.rootdiag

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.platform.LocalContext
import com.craxiom.messaging.LteRecordData
import com.craxiom.messaging.NrRecordData
import com.craxiom.networksurvey.util.CellularUtils
import com.craxiom.networksurvey.util.DiagJournal
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicReference

internal val ServingIdentity.canRetainSpectrum: Boolean get() = when (rat) {
    "NR" -> pci in 0..1007 && arfcn in 1..3_279_165
    "LTE" -> pci in 0..503 && arfcn in 0..262_143
    else -> false
}

internal fun ServingIdentity.spectrumConflict(other: ServingIdentity): String? = when {
    rat != other.rat -> "rat"
    arfcn != other.arfcn || pci != other.pci -> "radio_cell"
    cid > 0 && other.cid > 0 && cid != other.cid -> "cid"
    mcc in 1..999 && other.mcc in 1..999 && mcc != other.mcc -> "plmn"
    mnc in 0..999 && other.mnc in 0..999 && (mnc != other.mnc ||
        (mncDigits in 2..3 && other.mncDigits in 2..3 && mncDigits != other.mncDigits)) -> "plmn"
    else -> null
}

/** Display only. Never put retained values into a measurement, recording or replay. */
internal data class ServingSpectrum(val bands: List<Int>, val widths: List<Double>) {
    val band get() = bands.singleOrNull()

    fun androidBand(nr: Boolean): String {
        if (nr) return CellularUtils.formatNrBands(bands.toIntArray())
        val number = band ?: return ""
        return CellularUtils.getLteBandName(number)?.let { "$number ($it)" } ?: number.toString()
    }

    companion object {
        fun of(band: Int?, vararg widths: Double?) = ServingSpectrum(
            listOfNotNull(band?.takeIf { it in 1..1024 }), widths.filterNotNull().filter { it in 1.4..400.0 },
        )
    }
}

/** Post identity and spectrum together. Separate LiveData posts can straddle a cell change. */
internal data class AndroidSpectrum(val cell: ServingIdentity, val raw: ServingSpectrum) {
    fun supplement(identity: ServingIdentity, diag: ServingSpectrum): ServingSpectrum {
        if (!cell.canRetainSpectrum || cell.spectrumConflict(identity) != null ||
            (diag.band != null && raw.bands.isNotEmpty() && diag.band !in raw.bands)) return diag
        return ServingSpectrum(diag.bands.ifEmpty { raw.bands }, diag.widths.ifEmpty { raw.widths })
    }

    companion object {
        @JvmStatic fun lte(data: LteRecordData, khz: Int): AndroidSpectrum = with(data) {
            val channel = if (hasEarfcn()) earfcn.value else -1
            AndroidSpectrum(ServingIdentity("LTE", if (hasEci()) eci.value.toLong() else 0,
                if (hasPci()) pci.value else -1, channel, if (hasMcc()) mcc.value else -1,
                if (hasMnc()) mnc.value else -1, if (hasPlmn()) plmn.value.substringAfter('-').length else -1),
                ServingSpectrum.of(CellularUtils.downlinkEarfcnToBand(channel), khz / 1000.0))
        }

        @JvmStatic fun nr(data: NrRecordData, reported: IntArray?, khz: Int): AndroidSpectrum = with(data) {
            val channel = if (hasNarfcn()) narfcn.value else -1
            val bands = reported?.filter { it in 1..1024 }?.distinct().orEmpty()
            val raw = ServingSpectrum.of(CellularUtils.downlinkNarfcnToBand(channel), khz / 1000.0)
            AndroidSpectrum(ServingIdentity("NR", if (hasNci()) nci.value else 0,
                if (hasPci()) pci.value else -1, channel, if (hasMcc()) mcc.value else -1,
                if (hasMnc()) mnc.value else -1, if (hasPlmn()) plmn.value.substringAfter('-').length else -1),
                if (bands.isEmpty()) raw else raw.copy(bands = bands))
        }
    }
}

internal data class SpectrumSnapshot(
    val cell: ServingIdentity,
    val epoch: Long,
    val diagSim: Int?,
    val spectrum: ServingSpectrum,
    val heldBand: Boolean = false,
    val heldWidth: Boolean = false,
) {
    fun resetReason(previous: SpectrumSnapshot): String? {
        if (epoch != previous.epoch || (diagSim != null && previous.diagSim != null &&
            diagSim != previous.diagSim)) return "subscription"
        cell.spectrumConflict(previous.cell)?.let { return it }
        if (spectrum.bands.isNotEmpty() && previous.spectrum.bands.isNotEmpty() &&
            spectrum.bands.none { it in previous.spectrum.bands }) return "band"
        return null
    }

    fun retain(previous: SpectrumSnapshot?): SpectrumSnapshot {
        if (previous == null || !cell.canRetainSpectrum || resetReason(previous) != null) return this
        // A sparse report must not erase the identity needed to reject a later handover.
        val bands = spectrum.bands.ifEmpty { previous.spectrum.bands }
        val widths = spectrum.widths.ifEmpty { previous.spectrum.widths }
        return copy(
            cell = cell.copy(cid = cell.cid.takeIf { it > 0 } ?: previous.cell.cid,
                mcc = cell.mcc.takeIf { it in 1..999 } ?: previous.cell.mcc,
                mnc = cell.mnc.takeIf { it in 0..999 } ?: previous.cell.mnc,
                mncDigits = cell.mncDigits.takeIf { it in 2..3 } ?: previous.cell.mncDigits),
            diagSim = diagSim ?: previous.diagSim,
            spectrum = ServingSpectrum(bands, widths),
            heldBand = spectrum.bands.isEmpty() && bands.isNotEmpty(),
            heldWidth = spectrum.widths.isEmpty() && widths.isNotEmpty(),
        )
    }
}

/** One entry per subscription-scoped CellularViewModel, shared by the two live renderers. */
internal class ServingSpectrumCache {
    private val last = AtomicReference<SpectrumSnapshot?>()

    fun clear() = last.set(null)

    @Composable
    fun display(cell: ServingIdentity, epoch: Long, diagSim: Int?, raw: ServingSpectrum): ServingSpectrum {
        if (!cell.canRetainSpectrum) return raw
        val context = LocalContext.current.applicationContext
        val previous = last.get()
        val current = SpectrumSnapshot(cell, epoch, diagSim, raw)
        val next = current.retain(previous)
        if (next != previous) SideEffect {
            if (!last.compareAndSet(previous, next)) return@SideEffect
            val reason = previous?.let(current::resetReason)
            if (reason != null || previous?.heldBand != next.heldBand || previous.heldWidth != next.heldWidth) {
                DiagJournal.append(context, JSONObject().put("type", "serving_spectrum")
                    .put("source", if (diagSim == null) "android" else "diag").put("rat", cell.rat)
                    .put("reset", reason ?: if (previous == null) "initial" else "none")
                    .put("missing_band", raw.bands.isEmpty()).put("missing_width", raw.widths.isEmpty())
                    .put("held_band", next.heldBand).put("held_width", next.heldWidth))
            }
        }
        return next.spectrum
    }
}
