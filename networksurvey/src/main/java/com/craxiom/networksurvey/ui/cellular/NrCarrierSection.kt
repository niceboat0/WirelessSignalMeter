package com.craxiom.networksurvey.ui.cellular

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.craxiom.networksurvey.R
import com.craxiom.networksurvey.model.NrCarrier

/** NR CA as one table row per component carrier, shared by the DIAG page and the Android fallback. */
@Composable
internal fun NrCarrierSection(carriers: List<NrCarrier>, fromDiag: Boolean) {
    if (carriers.size < 2) return
    val currentCount = carriers.count { !it.lastObservation() }
    val hasHeld = currentCount != carriers.size
    val total = if (hasHeld) 0 else NrCarrier.totalBandwidthMhz(carriers)
    val heading = if (hasHeld) stringResource(R.string.nr_carriers_heading)
        else stringResource(R.string.nr_carriers_title, currentCount)
    val statusLabel = when {
        fromDiag && hasHeld -> R.string.nr_carriers_diag_waiting
        fromDiag -> null
        hasHeld -> R.string.nr_carriers_android_waiting
        else -> R.string.nr_carriers_android
    }
    val held = stringResource(R.string.nr_carrier_last_observation)
    val configured = stringResource(R.string.nr_carrier_configured)
    val deconfigured = stringResource(R.string.nr_carrier_deconfigured)
    val rows = carriers.map { carrier ->
        val id = carrier.identity()
        val signal = carrier.signal()
        val state = when {
            carrier.lastObservation() -> held
            !fromDiag -> null
            carrier.downlinkState() == NrCarrier.CaState.CONFIGURED -> configured
            carrier.downlinkState() == NrCarrier.CaState.DECONFIGURED -> deconfigured
            else -> null
        }
        CarrierRow(
            role = when (carrier.role()) {
                NrCarrier.Role.SECONDARY -> if (carrier.index() >= 0) "SCC${carrier.index()}" else "SCC"
                NrCarrier.Role.PRIMARY, NrCarrier.Role.SERVING -> "PCC"
            },
            band = carrier.band().ifBlank { "-" },
            bandwidthMhz = carrier.bandwidthMhz().takeIf { it > 0 },
            arfcn = id.arfcn(),
            pci = id.pci(),
            rsrp = signal.rsrp().takeUnless { carrier.lastObservation() },
            rsrq = signal.rsrq().takeUnless { carrier.lastObservation() },
            sinr = signal.sinr().takeUnless { carrier.lastObservation() },
            state = state,
            inactive = carrier.lastObservation() || carrier.downlinkState() == NrCarrier.CaState.DECONFIGURED,
        )
    }
    CarrierTable(
        title = if (total > 0) "$heading · $total MHz" else heading,
        rows = rows,
        footnote = statusLabel?.let { stringResource(it) },
    )
}
