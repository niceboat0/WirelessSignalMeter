package com.craxiom.networksurvey.ui.rootdiag

import android.app.Application
import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.craxiom.networksurvey.ui.common.StyledCard
import com.craxiom.networksurvey.ui.theme.LocalUiTokens

/**
 * The few serving-cell readings shown on screens that are not the signal page (speed test, test
 * plan execution): RAT · Band · PCI and RSRP / SINR / CQI / MCS. Values that were not reported are null.
 */
@Immutable
internal data class CompactServingSignal(
    val rat: String,
    val band: String?,
    val pci: Int?,
    val rsrp: Int?,
    val sinr: Int?,
    val cqi: String?,
    val mcs: String?,
)

private const val COMPACT_SCHEDULE_MS = 30_000L

/**
 * Builds the compact readings from the live DIAG state. The serving cell comes from
 * [mapDiagServingStation] and CQI / MCS from the same [schedulingKpis] the signal page uses, so the
 * strip never disagrees with the signal page. Null when DIAG has no live serving measurement.
 */
internal fun RootSignalState.compactServingSignal(
    now: Long = replayElapsedMs ?: SystemClock.elapsedRealtime(),
): CompactServingSignal? {
    val station = mapDiagServingStation() ?: return null
    val rat = station.networkType ?: return null
    val nr = rat == "NR"
    val pci = station.pci.takeIf { it >= 0 }
    val arfcn = station.earfcn.takeIf { it >= 0 }
    val samples = if (pci == null || arfcn == null) emptyList() else records.filter {
        it.type == "schedule_sample" && (selectedSim == 0 || it.data.diagSim() == selectedSim) &&
            it.data.optString("rat") == rat && it.data.optInt("serving_pci", -1) == pci &&
            it.data.optInt("serving_arfcn", -1) == arfcn && now - it.receivedAt in 0..COMPACT_SCHEDULE_MS
    }
    val lteServingCqi = if (nr || samples.any { it.data.optString("group") == "lte_csf" && it.data.optInt("cc", -1) == 0 }) {
        null
    } else records.asSequence()
        .filter { it.type == "serving" && it.data.optString("rat") == rat && (selectedSim == 0 || it.data.diagSim() == selectedSim) }
        .maxByOrNull { it.receivedAt }?.data?.optInt("cqi", -1)?.takeIf { it >= 0 }
    val kpis = schedulingKpis(nr, scheduleCarriers(samples, nr, now).at(0), lteServingCqi)
    val band = station.bandLabel?.takeIf { it.isNotBlank() }
        ?: station.band.takeIf { it > 0 }?.let { if (nr) "n$it" else "B$it" }
    return CompactServingSignal(
        rat = rat,
        band = band,
        pci = pci,
        rsrp = station.rsrp.takeIf { it in -160..-20 },
        sinr = station.sinr.takeIf { it in -40..60 },
        cqi = kpis.cqi.takeUnless { it == SIGNAL_UNAVAILABLE },
        mcs = kpis.dlMcs.takeUnless { it == SIGNAL_UNAVAILABLE },
    )
}

/** Live compact readings, or null when DIAG is not running or has no serving measurement. */
@Composable
internal fun rememberCompactServingSignal(): CompactServingSignal? {
    val application = LocalContext.current.applicationContext as? Application ?: return null
    val viewModel = remember(application) { RootDiagViewModelStore.get(application) }
    val state by viewModel.signal.collectAsStateWithLifecycle()
    return remember(state) { state.compactServingSignal() }
}

/** One line: RAT · Band · PCI on the left, then RSRP / SINR / CQI / MCS. Missing values are left out. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CompactSignalLine(signal: CompactServingSignal, modifier: Modifier = Modifier) {
    val tokens = LocalUiTokens.current
    val colors = MaterialTheme.colorScheme
    val base = MaterialTheme.typography.bodySmall.copy(fontSize = tokens.valueSize, fontFeatureSettings = "tnum",
        letterSpacing = 0.sp)
    val identity = listOfNotNull(signal.rat, signal.band, signal.pci?.let { "PCI $it" }).joinToString(" · ")
    val readings = listOfNotNull(
        signal.rsrp?.let { "RSRP" to "$it" },
        signal.sinr?.let { "SINR" to "$it" },
        signal.cqi?.let { "CQI" to it },
        signal.mcs?.let { "MCS" to it },
    )
    FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(identity, style = base, color = colors.primary, fontWeight = FontWeight.SemiBold, maxLines = 1)
        for ((label, value) in readings) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(label, style = base.copy(fontSize = tokens.labelSize), color = colors.onSurfaceVariant, maxLines = 1)
                Text(value, style = base, color = colors.onSurface,
                    fontWeight = if (tokens.boldValues) FontWeight.SemiBold else FontWeight.Medium, maxLines = 1)
            }
        }
    }
}

/** The compact line in its own styled card; draws nothing while there is no live DIAG reading. */
@Composable
internal fun CompactSignalCard(horizontalMargin: Dp? = null, modifier: Modifier = Modifier) {
    val signal = rememberCompactServingSignal() ?: return
    StyledCard(modifier, horizontalMargin = horizontalMargin) {
        CompactSignalLine(signal)
    }
}
