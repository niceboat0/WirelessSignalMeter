package com.craxiom.networksurvey.ui.rootdiag

import android.Manifest
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.TrafficStats
import android.os.Process
import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.livedata.observeAsState
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.craxiom.messaging.LteRecordData
import com.craxiom.messaging.NrRecordData
import com.craxiom.networksurvey.R
import com.craxiom.networksurvey.util.CarrierAggregation
import com.craxiom.networksurvey.constants.LteMessageConstants
import com.craxiom.networksurvey.db.EngineeringParamDbHelper
import com.craxiom.networksurvey.fragments.model.CellularViewModel
import com.craxiom.networksurvey.constants.NetworkSurveyConstants.UNSET_VALUE
import com.craxiom.networksurvey.model.StationInfo
import com.craxiom.networksurvey.ui.cellular.baidumap.MapNeighborCell
import com.craxiom.networksurvey.model.NrCarrier
import com.craxiom.networksurvey.ui.cellular.NrCarrierSection
import com.craxiom.networksurvey.model.CellularProtocol
import com.craxiom.networksurvey.ui.cellular.CellularChartComponent
import com.craxiom.networksurvey.ui.cellular.CellularChartViewModel
import com.craxiom.networksurvey.ui.cellular.ColoredSignalBar
import com.craxiom.networksurvey.ui.cellular.rememberSignalBarColors
import com.craxiom.networksurvey.ui.cellular.SignalBarColors
import com.craxiom.networksurvey.ui.cellular.SignalSectionCard
import com.craxiom.networksurvey.ui.cellular.baidumap.isRecent
import com.craxiom.networksurvey.ui.common.StyledDivider
import com.craxiom.networksurvey.ui.cellular.CarrierRow
import com.craxiom.networksurvey.ui.cellular.CarrierTable
import com.craxiom.networksurvey.ui.cellular.CollapsibleSection
import com.craxiom.networksurvey.ui.cellular.HiddenSectionsHint
import com.craxiom.networksurvey.ui.cellular.Kpi
import com.craxiom.networksurvey.ui.cellular.KpiBlock
import com.craxiom.networksurvey.ui.cellular.ParameterGrid
import com.craxiom.networksurvey.ui.cellular.SectionHeader
import com.craxiom.networksurvey.ui.cellular.SignalSummaryStrip
import com.craxiom.networksurvey.ui.cellular.SummaryItem
import com.craxiom.networksurvey.ui.cellular.rememberSectionExpanded
import com.craxiom.networksurvey.ui.theme.InterfaceStyle
import com.craxiom.networksurvey.ui.theme.SignalSection
import com.craxiom.networksurvey.util.ThemePref
import com.craxiom.networksurvey.ui.theme.LocalUiTokens
import com.craxiom.networksurvey.ui.common.AppMenu
import com.craxiom.networksurvey.ui.common.AppMenuItem
import com.craxiom.networksurvey.ui.theme.LocalInterfaceStyle
import com.craxiom.networksurvey.util.CalculationUtils
import com.craxiom.networksurvey.util.CellularUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.Locale
import kotlin.math.roundToInt

/* One 0xB184 secondary carrier: identity, bandwidth and its per-slot activation state. */
internal data class LteCaSecondary(
    val pci: Int,
    val earfcn: Int,
    val band: Int,
    val bandwidthMhz: Int?,
    val activated: Boolean,
)

internal fun lteCaSecondary(cell: JSONObject): LteCaSecondary? {
    if (cell.optString("role") != "scell") return null
    val pci = cell.channel("pci") ?: return null
    val earfcn = cell.channel("earfcn") ?: return null
    val band = cell.optInt("band", 0).takeIf { it > 0 } ?: CellularUtils.downlinkEarfcnToBand(earfcn)
    return LteCaSecondary(
        pci = pci,
        earfcn = earfcn,
        band = band,
        bandwidthMhz = cell.number("bw_mhz")?.toInt()?.takeIf { it > 0 },
        activated = cell.optInt("state", -1) == 2,
    )
}

internal fun latestLteCaReading(
    measurements: List<DiagRecord>,
    pci: Int,
    earfcn: Int,
    now: Long,
    cachedMeasureIds: Set<Long>,
): JSONObject? = measurements.asSequence()
    .filter { it.source == "B193" && it.id !in cachedMeasureIds && !it.isEstimated() }
    .filter { now - it.receivedAt in 0..LTE_CA_READING_MAX_AGE_MS }
    .filter { it.data.channel("pci") == pci && it.data.channel("earfcn") == earfcn }
    .maxByOrNull { it.receivedAt }
    ?.data

private const val LTE_CA_READING_MAX_AGE_MS = 5_000L

internal data class ServingIdentity(
    val rat: String,
    val cid: Long,
    val pci: Int,
    val arfcn: Int,
    val mcc: Int,
    val mnc: Int,
    val mncDigits: Int,
) {
    val isNr get() = rat == "NR"
    val plmn get() = if (mcc in 1..999 && mnc in 0..999) {
        mcc.toString().padStart(3, '0') + mnc.toString().padStart(if (mncDigits == 3) 3 else 2, '0')
    } else ""

    constructor(rat: String, data: JSONObject?) : this(
        rat, data?.optLong("cid") ?: 0, data?.optInt("pci", -1) ?: -1,
        data?.optInt("arfcn", -1) ?: -1, data?.optInt("mcc", -1) ?: -1, data?.optInt("mnc", -1) ?: -1,
        data?.optInt("mnc_digits", -1) ?: -1,
    )
}

private fun String.validPlmn() = takeIf { length in 5..6 && all { it in '0'..'9' } }
private fun String.displayPlmn() = "${take(3)}/${drop(3)}"

@Composable
internal fun RootSignalScreen(
    state: RootSignalState,
    chartFor: (String, Int) -> CellularChartViewModel,
    bottomPadding: Dp,
    androidCells: CellularViewModel,
    isSignalTab: Boolean,
    replayMode: Boolean = false,
) {
    androidx.compose.runtime.CompositionLocalProvider(LocalDiagnosticClock provides state.replayElapsedMs) {
        RootSignalBody(state, chartFor, bottomPadding, androidCells, isSignalTab, replayMode)
    }
}

private val LocalDiagnosticClock = androidx.compose.runtime.staticCompositionLocalOf<Long?> { null }

@Composable
private fun diagnosticNow(): Long = LocalDiagnosticClock.current ?: SystemClock.elapsedRealtime()

@Composable
private fun RootSignalBody(
    state: RootSignalState,
    chartFor: (String, Int) -> CellularChartViewModel,
    bottomPadding: Dp,
    androidCells: CellularViewModel,
    isSignalTab: Boolean,
    replayMode: Boolean,
) {
    val allRecords = remember(state.records) { state.records.groupBy { it.type } }
    val systemProtocol by androidCells.servingCellProtocol.observeAsState(CellularProtocol.NONE)
    val androidLte = androidCells.lteServingCell.observeAsState().value?.takeIf { systemProtocol == CellularProtocol.LTE }
    val androidNr = androidCells.nrServingCell.observeAsState().value
        ?.takeIf { systemProtocol == CellularProtocol.NR || systemProtocol == CellularProtocol.LTE }
    val allServing = allRecords["serving"].orEmpty()
    val matchedServing = allServing.filter {
        when (it.data.optString("rat")) {
            "LTE" -> androidLte?.matches(it.data, "arfcn") == true
            "NR" -> androidNr?.matches(it.data) == true
            else -> false
        }
    }
    val autoSim = SimSelection.automaticSim(matchedServing.ifEmpty { allServing }.map { it.data.diagSim() })
    val radioSim = if (replayMode) state.selectedSim else SimSelection.resolve(state.simTagged, state.selectedSim, autoSim)
    val records = remember(allRecords, radioSim) {
        allRecords.mapValues { (_, rows) -> rows.filter { it.data.diagSim() == radioSim } }
    }
    val servingRecords = records["serving"].orEmpty()
    val serving = remember(servingRecords) { servingRecords.associateBy { it.data.optString("rat") } }
    val now = diagnosticNow()
    // The collector republishes both serving snapshots. Use the age of the modem observation when only one RAT is live.
    val liveDiagRat = serving.entries.filter { (_, record) ->
        val modemAge = record.data.optLong("seen_age_ms", -1)
        modemAge in 0..3_000 && now - record.receivedAt + modemAge <= 3_000
    }.singleOrNull()?.key
    val rat = liveDiagRat ?: when (systemProtocol) {
        CellularProtocol.NR -> "NR"
        CellularProtocol.LTE -> if (androidNr != null) "NR" else "LTE"
        else -> serving.values.maxWithOrNull(compareBy<DiagRecord> { it.receivedAt }
            .thenBy { it.data.optString("rat") == "NR" })?.data?.optString("rat")
    }
    val servingCell = rat?.let(serving::get)
    val lteData = androidLte?.takeIf { rat == "LTE" }
    val nrData = androidNr?.takeIf { rat == "NR" }
    val diagServing = servingCell?.takeIf {
        (lteData == null || lteData.matches(it.data, "arfcn")) && (nrData == null || nrData.matches(it.data))
    }
    val servingData = remember(diagServing, lteData, nrData) {
        lteData?.withDiag(diagServing?.data) ?: nrData?.withDiag(diagServing?.data) ?: diagServing?.data
    }
    val lteRrcSinr = records.latest("lte_rrc_sinr")?.takeIf {
        rat == "LTE" && it.id !in state.cachedMeasureIds && now - it.receivedAt <= 5_000 &&
            servingData != null && it.data.channel("pci") == servingData.channel("pci") &&
            it.data.channel("arfcn") == servingData.channel("arfcn")
    }?.data?.neighborMetric("sinr_index", "LTE", singleReading = true)?.value
    val identity = rat?.let { ServingIdentity(it, servingData) }
    val config = remember(identity, servingData, records) {
        identity?.let { servingConfiguration(it, servingData, records) }
    }
    val spectrum = if (identity == null || config == null || replayMode) config?.spectrum else {
        val android = androidCells.androidSpectrum.observeAsState().value
        val raw = android?.supplement(identity, config.spectrum) ?: config.spectrum
        androidCells.servingSpectrum.display(identity, state.subscriptionEpoch, radioSim, raw)
    }
    val lteMeasurementRecords = records["lte_meas"].orEmpty()
    val lteSecondaries = remember(identity, state.status, servingCell, state.cachedMeasureIds, lteMeasurementRecords, now / 1_000) {
        if (identity?.rat == "LTE" && state.status == RootDiagStatus.Running &&
            servingCell != null && servingCell.id !in state.cachedMeasureIds) {
            val samples = lteMeasurementRecords.mapNotNull { record ->
                if (record.source != "B193" || record.id in state.cachedMeasureIds || record.isEstimated()) return@mapNotNull null
                val data = record.data
                CarrierAggregation.B193Sample(data.optLong("ca_report", -1), data.optInt("cc", -1),
                    data.optInt("pci", -1), data.optInt("earfcn", -1), data.optInt("is_serving") == 1, record.receivedAt)
            }
            CarrierAggregation.b193Secondaries(samples, identity.pci, identity.arfcn, now)
        } else emptyList()
    }
    /* 0xB184 reports the configured carrier list with per-slot activation state;
       prefer it over the B193 measurement inference whenever a fresh list exists. */
    val lteCaRecords = records["lte_ca"].orEmpty()
    val lteCaScells = remember(identity, state.cachedMeasureIds, lteCaRecords, now / 1_000) {
        identity?.takeIf { it.rat == "LTE" }?.let { id ->
            lteCaRecords
                .filter { it.id !in state.cachedMeasureIds && now - it.receivedAt in 0..3_000 }
                .maxByOrNull { it.id }?.data
                // Skip lists captured before the last handover to another cell.
                ?.takeIf { list ->
                    list.optInt("pci", -1) in listOf(-1, id.pci) &&
                        list.optInt("earfcn", -1) in listOf(-1, id.arfcn)
                }
                ?.objects("cells").orEmpty()
                .mapNotNull(::lteCaSecondary)
        }.orEmpty()
    }
    fun matchesServing(record: DiagRecord) = identity != null && record.data.optString("rat") == identity.rat &&
        record.data.channel("pci") == identity.pci && record.data.channel("arfcn") == identity.arfcn
    val broadcast = records["plmn_broadcast"].orEmpty().firstOrNull(::matchesServing)?.data?.optJSONArray("plmns")
    val plmnIndex = records["plmn_selection"].orEmpty().firstOrNull(::matchesServing)?.data?.optInt("index", -1) ?: -1
    val selectedPlmn = if (plmnIndex > 0) broadcast?.optString(plmnIndex - 1)?.validPlmn() else null
    val androidPlmn by androidCells.registeredPlmn.observeAsState()
    val registeredPlmn = androidPlmn ?: selectedPlmn?.displayPlmn()
    var servingKeys by remember { mutableStateOf(mapOf<String, Pair<Int, Int>>()) }
    var servingChanges by remember { mutableStateOf(mapOf<String, Long>()) }
    val cellChangedAt = if (identity == null || diagServing == null || diagServing.id in state.cachedMeasureIds) 0L else {
        val key = identity.pci to identity.arfcn
        val previous = servingKeys[identity.rat]
        val at = if (previous == null || previous == key) servingChanges[identity.rat] ?: 0L else diagServing.receivedAt
        SideEffect {
            if (previous == null) {
                servingKeys = servingKeys + (identity.rat to key)
                servingChanges = servingChanges + (identity.rat to 0L)
            } else if (previous != key) {
                servingKeys = servingKeys + (identity.rat to key)
                servingChanges = servingChanges + (identity.rat to diagServing.receivedAt)
            }
        }
        at
    }

    val servingSinrChains = remember(servingData, identity, lteMeasurementRecords) {
        val servingChains = antennaSinr(servingData)
        if (servingChains.isNotEmpty() || identity?.isNr != false) servingChains else {
            lteMeasurementRecords.filter {
                !it.isEstimated() && it.source == "B193" &&
                    it.data.optInt("is_serving", 1) != 0 &&
                    it.data.channel("pci") == identity.pci && it.data.channel("earfcn") == identity.arfcn
            }.maxByOrNull { it.id }?.data?.let(::antennaSinr).orEmpty()
        }
    }
    val headlineSinrValue = remember(servingData, lteRrcSinr) { readHeadlineSinr(servingData, lteRrcSinr) }
    // A task CSV recording follows the cell and SIM this page resolved, including Android-only values.
    SideEffect {
        if (!replayMode) SignalCsvCapture.publishView(SignalCaptureView(rat, radioSim, servingData, headlineSinrValue, registeredPlmn))
    }
    val tokens = LocalUiTokens.current
    val nr = rat == "NR"
    val protocol = if (nr) CellularProtocol.NR else CellularProtocol.LTE
    val scheduleSamples = records.servingSchedule(identity)
    // One grouping per publish feeds both the headline grid and the scheduling card.
    val schedule = remember(scheduleSamples, nr, now / 500) { scheduleCarriers(scheduleSamples, nr, now) }
    val lteServingCqi = servingData?.channel("cqi")?.takeIf {
        !nr && scheduleSamples.none { it.data.optString("group") == "lte_csf" && it.data.optInt("cc", -1) == 0 }
    }
    val headlineScheduling = remember(schedule, nr, lteServingCqi) { schedulingKpis(nr, schedule.at(0), lteServingCqi) }
    val rachRecords = records[if (nr) "nr_rach" else "lte_rach"].orEmpty()
    val timingAdvance = remember(servingData, rachRecords, rat) {
        servingData?.channel("ta") ?: rat?.let { lastRarTimingAdvance(it, servingData, rachRecords) }
    }
    val kpis = remember(servingData, headlineSinrValue, timingAdvance, headlineScheduling, nr) {
        headlineKpis(nr, servingData?.number("rsrp"), servingData?.number("rsrq"), headlineSinrValue,
            timingAdvance, headlineScheduling)
    }
    val carrierRows = lteCarrierRows(
        identity, servingData, lteCaScells, lteSecondaries, lteMeasurementRecords, now, state.cachedMeasureIds,
    )
    val nrCa = remember(state.nrCarriers, identity) {
        identity?.takeIf { it.isNr }?.let { nrCaSummary(state.nrCarriers, it.pci, it.arfcn) }
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background),
        contentPadding = PaddingValues(top = 4.dp, bottom = bottomPadding),
    ) {
        item("summary") {
            if (replayMode) {
                SignalSummaryStrip(
                    operator = null,
                    first = listOfNotNull(rat?.let { SummaryItem(null, it) }, radioSim.takeIf { it > 0 }?.let { SummaryItem(null, "SIM$it") }),
                    second = listOfNotNull(servingData?.optInt("mcc", -1)?.takeIf { it > 0 }?.let { mcc ->
                        SummaryItem("PLMN", "$mcc/${servingData.optInt("mnc", -1)}") }),
                )
            } else {
                RootServingSummary(androidCells, identity, servingData, records, config, spectrum, radioSim,
                    nsa = rat == "LTE" && androidNr != null, nrCa = nrCa)
            }
        }
        if (replayMode) records["csv_sample"]?.firstOrNull()?.data?.optJSONObject("values")?.let { values ->
            if (!tokens.isHidden(SignalSection.SERVING_PARAMETERS)) item("csv-values") {
                SignalParameterCard("CSV 参数", values.keys().asSequence().filter {
                    it !in setOf("Timestamp", "Latitude", "Longitude", "Altitude_m", "Accuracy_m", "Speed_mps")
                }.map { DiagField(it, values.optString(it)) }.toList())
            }
        }
        if (rat != null) item("kpi:$rat") { KpiBlock(protocol, kpis) }
        if (!tokens.isHidden(SignalSection.CARRIERS)) {
            if (state.nrCarriers.size >= 2) item("nr-carriers") {
                NrCarrierSection(state.nrCarriers, fromDiag = true)
            } else if (carrierRows != null) item("lte-carriers") {
                CarrierTable(carrierRows.title, carrierRows.rows)
            }
        }
        if (rat == null || identity == null || config == null || spectrum == null) return@LazyColumn
        if (!tokens.isHidden(SignalSection.SERVING_PARAMETERS)) item("serving:$rat") {
            val cellPlmns = remember(broadcast, identity.plmn) {
                if (broadcast == null) listOfNotNull(identity.plmn.validPlmn())
                else (0 until broadcast.length()).mapNotNull { broadcast.optString(it).validPlmn() }.distinct()
            }
            val fields = servingCellFields(identity, servingData, records, config, spectrum, registeredPlmn, cellPlmns,
                nrCa = nrCa)
            SignalParameterCard(
                stringResource(R.string.serving_cell_parameters), fields,
                section = SignalSection.SERVING_PARAMETERS,
                summary = listOfNotNull(registeredPlmn?.let { "PLMN $it" },
                    identity.cid.takeIf { it > 0 }?.let { "${if (nr) "NCI" else "ECI"} $it" }).joinToString(" · "),
            )
        }
        if (!tokens.isHidden(SignalSection.NEIGHBORS)) item("neighbors:$rat") {
            val measures = records[if (rat == "NR") "nr_meas" else "lte_meas"].orEmpty()
            val beamSinr = if (rat == "NR") records["nr_neighbor_sinr"].orEmpty() else emptyList()
            val neighborRecords = remember(measures, beamSinr) { if (beamSinr.isEmpty()) measures else measures + beamSinr }
            val secondaryKeys = remember(lteSecondaries, lteCaScells) {
                (lteSecondaries.map { it.earfcn to it.pci } + lteCaScells.map { it.earfcn to it.pci }).toSet()
            }
            val sameAndroidCell = servingData != null &&
                (lteData?.matches(servingData, "arfcn") == true || nrData?.matches(servingData) == true)
            NeighborMeasurements(rat, servingData, neighborRecords, androidCells.takeIf { sameAndroidCell },
                isSignalTab, state.nrCarriers, secondaryKeys,
                state.cachedMeasureIds, cellChangedAt)
        }
        if (rat == "NR" && !tokens.isHidden(SignalSection.CANDIDATES)) item("candidates:$rat") {
            MeasurementCandidates(records["nr_meas_candidate"].orEmpty())
        }
        if (!replayMode && !tokens.isHidden(SignalSection.TREND)) item("trend:$rat") {
            CellularChartComponent(viewModel = chartFor(rat, radioSim), active = isSignalTab)
        }
        val detailsVisible = listOf(SignalSection.DETAILS_RADIO, SignalSection.DETAILS_CONFIG, SignalSection.DETAILS_POWER)
            .any { !tokens.isHidden(it) }
        if (detailsVisible) item("cell-details:$rat") {
            val groups = cellDetailGroups(identity, servingData, records, config, spectrum, servingSinrChains)
            val detailsTitle = stringResource(R.string.diag_cell_details)
            SignalParameterCard("$detailsTitle · ${stringResource(R.string.diag_details_radio)}", groups.radio,
                SignalSection.DETAILS_RADIO, groups.radio.summaryOf("RRC", "CQI", "SCS"))
            SignalParameterCard("$detailsTitle · ${stringResource(R.string.diag_details_config)}", groups.config,
                SignalSection.DETAILS_CONFIG, groups.config.summaryOf("SSB GSCN", "PRACH Config Index"))
            SignalParameterCard("$detailsTitle · ${stringResource(R.string.diag_details_power)}", groups.power,
                SignalSection.DETAILS_POWER, groups.power.summaryOf("PUSCH Tx Power", "PUCCH Tx Power"))
        }
        // Keep the NAS session picker within the SIM selected by the shared signal-page switch.
        // The picker may still choose another PDU/bearer on that SIM, but must not switch cards.
        if (!tokens.isHidden(SignalSection.NAS)) item("nas:$rat") { NasConfiguration(rat, records) }
        if (!tokens.isHidden(SignalSection.THROUGHPUT)) item("throughput:$rat") {
            LayerThroughput(rat, records, identity, isSignalTab, replayMode)
        }
        if (!tokens.isHidden(SignalSection.SCHEDULING)) item("scheduling:$rat") {
            PhysicalScheduling(rat, identity, schedule, lteServingCqi)
        }
        if (tokens.hiddenSections.isNotEmpty()) item("hidden-hint") { HiddenSectionsHint() }
    }
}

/** Formats the first fields whose label matches, for a folded section title. */
private fun List<DiagField>.summaryOf(vararg labels: String): String = labels.mapNotNull { label ->
    firstOrNull { it.label == label }?.value?.signalDisplayValue()?.takeIf { it != SIGNAL_UNAVAILABLE }?.let { "$label $it" }
}.joinToString(" · ")

/** RSRP RSRQ SINR TA / CQI Rank DL-MCS BLER, in that order, for the headline grid. */
internal fun headlineKpis(
    nr: Boolean, rsrp: Double?, rsrq: Double?, sinr: Double?, ta: Int?, scheduling: SchedulingKpis,
): List<Kpi> = listOf(
    Kpi.of(if (nr) "SS-RSRP" else "RSRP", "dBm", rsrp, 0),
    Kpi.of(if (nr) "SS-RSRQ" else "RSRQ", "dB", rsrq, 1),
    Kpi.of(if (nr) "SS-SINR" else "SINR", "dB", sinr, 2),
    Kpi.of("TA", "", ta),
    Kpi("CQI", "", scheduling.cqi),
    Kpi("Rank", "", scheduling.rank),
    Kpi("DL MCS", "", scheduling.dlMcs),
    Kpi("BLER", "", scheduling.bler, scheduling.blerPct),
)

private data class LteCarrierRows(val title: String, val rows: List<CarrierRow>)

/** LTE CA as table rows: the primary cell, then each secondary cell with its B193 reading when present. */
@Composable
private fun lteCarrierRows(
    identity: ServingIdentity?,
    serving: JSONObject?,
    b184: List<LteCaSecondary>,
    b193: List<CarrierAggregation.B193Sample>,
    measurements: List<DiagRecord>,
    now: Long,
    cachedMeasureIds: Set<Long>,
): LteCarrierRows? {
    if (identity == null || identity.isNr || (b184.isEmpty() && b193.isEmpty())) return null
    val title = if (b184.isNotEmpty()) stringResource(R.string.ca_lte_b184, b184.count { it.activated }, b184.size)
        else stringResource(R.string.ca_lte_b193, b193.size)
    return remember(identity, serving, b184, b193, measurements, now / 1_000, cachedMeasureIds) {
        fun reading(pci: Int, earfcn: Int) = latestLteCaReading(measurements, pci, earfcn, now, cachedMeasureIds)
        val primaryBand = serving?.optInt("band", 0)?.takeIf { it > 0 } ?: CellularUtils.downlinkEarfcnToBand(identity.arfcn)
        val primary = CarrierRow("PCC", if (primaryBand > 0) "B$primaryBand" else "-",
            serving?.number("bw_mhz")?.toInt(), identity.arfcn.takeIf { it >= 0 }, identity.pci.takeIf { it >= 0 },
            serving?.number("rsrp"), serving?.number("rsrq"), serving?.number("sinr"))
        val secondaries = if (b184.isNotEmpty()) b184.mapIndexed { index, cell ->
            val data = reading(cell.pci, cell.earfcn)
            CarrierRow("SCC${index + 1}", if (cell.band > 0) "B${cell.band}" else "-", cell.bandwidthMhz, cell.earfcn, cell.pci,
                data?.number("rsrp"), data?.number("rsrq"), data?.number("sinr"), inactive = !cell.activated)
        } else b193.mapIndexed { index, cell ->
            val data = reading(cell.pci, cell.earfcn)
            val band = CellularUtils.downlinkEarfcnToBand(cell.earfcn)
            CarrierRow("SCC${index + 1}", if (band > 0) "B$band" else "-", null, cell.earfcn, cell.pci,
                data?.number("rsrp"), data?.number("rsrq"), data?.number("sinr"))
        }
        LteCarrierRows(title, listOf(primary) + secondaries)
    }
}

@Composable
private fun RootServingSummary(
    androidCells: CellularViewModel,
    identity: ServingIdentity?,
    data: JSONObject?,
    records: Map<String, List<DiagRecord>>,
    config: ServingConfiguration?,
    spectrum: ServingSpectrum?,
    sim: Int,
    nsa: Boolean,
    nrCa: NrCaSummary? = null,
) {
    val carrier by androidCells.carrier.observeAsState("")
    val registeredPlmn by androidCells.registeredPlmn.observeAsState()
    val matchedCell = androidCells.servingCellMatch.observeAsState().value?.parameter()
    val cellName = matchedCell?.let { it.cellName.orEmpty().ifBlank { it.siteName.orEmpty() } }
    val (first, second) = if (identity == null || config == null || spectrum == null)
        emptyList<SummaryItem>() to emptyList() else
        servingSummaryItems(identity, data, records, config, spectrum, sim, nsa, nrCa)
    SignalSummaryStrip(
        operator = carrier.ifBlank { registeredPlmn.orEmpty() },
        first = first,
        second = second,
        note = cellName,
        status = if (identity == null) stringResource(R.string.waiting_for_cellular_data) else null,
    )
}

private fun LteRecordData.matches(diag: JSONObject, channelKey: String): Boolean =
    hasPci() && hasEarfcn() && diag.channel("pci") == pci.value && diag.channel(channelKey) == earfcn.value &&
        (!hasEci() || diag.optLong("cid") <= 0L || diag.optLong("cid") == eci.value.toLong())

private fun LteRecordData.withDiag(diag: JSONObject?) = JSONObject(diag?.toString() ?: "{}").apply {
    fun fill(key: String, value: Number) {
        if (number(key) == null) put(key, value)
    }
    if (hasPci()) fill("pci", pci.value)
    if (hasEarfcn()) fill("arfcn", earfcn.value)
    if (hasEarfcn() && optInt("band") <= 0) {
        val band = CellularUtils.downlinkEarfcnToBand(earfcn.value)
        if (band > 0) put("band", band)
    }
    if (hasEci()) fill("cid", eci.value)
    if (hasMcc()) fill("mcc", mcc.value)
    if (hasMnc()) fill("mnc", mnc.value)
    if (hasTac()) fill("tac", tac.value)
    if (hasRsrp() && number("rsrp") == null) { fill("rsrp", rsrp.value); put("rsrp_src", "Android API") }
    if (hasRsrq() && number("rsrq") == null) { fill("rsrq", rsrq.value); put("rsrq_src", "Android API") }
    if (hasSignalStrength()) fill("rssi", signalStrength.value)
    if (hasSnr() && snr.value.isFinite() && number("sinr") == null) {
        put("sinr", snr.value)
        put("sinr_src", "Android RSSNR")
    }
    if (hasTa()) put("ta", ta.value)
    if (hasCqi()) put("cqi", cqi.value)
    if (optDouble("bw_mhz", 0.0) <= 0) {
        LteMessageConstants.getLteBandwidth(lteBandwidth).toDoubleOrNull()?.let { put("bw_mhz", it) }
    }
}

private fun NrRecordData.matches(diag: JSONObject): Boolean =
    hasPci() && hasNarfcn() && diag.channel("pci") == pci.value && diag.channel("arfcn") == narfcn.value &&
        (!hasNci() || diag.optLong("cid") <= 0L || diag.optLong("cid") == nci.value)

private fun NrRecordData.withDiag(diag: JSONObject?) = JSONObject(diag?.toString() ?: "{}").apply {
    fun fill(key: String, value: Number) {
        if (number(key) == null) put(key, value)
    }
    if (hasPci()) fill("pci", pci.value)
    if (hasNarfcn()) {
        fill("arfcn", narfcn.value)
        CellularUtils.narfcnToFrequencyMhz(narfcn.value).takeIf { it >= 0 }?.let { fill("freq_mhz", it) }
        CellularUtils.downlinkNarfcnToBand(narfcn.value).takeIf { it > 0 }?.let { fill("band", it) }
    }
    if (hasNci()) fill("cid", nci.value)
    if (hasMcc()) fill("mcc", mcc.value)
    if (hasMnc()) fill("mnc", mnc.value)
    if (hasTac()) fill("tac", tac.value)
    if (hasSsRsrp() && number("rsrp") == null) { fill("rsrp", ssRsrp.value); put("rsrp_src", "Android SS-RSRP") }
    if (hasSsRsrq() && number("rsrq") == null) { fill("rsrq", ssRsrq.value); put("rsrq_src", "Android SS-RSRQ") }
    if (hasSsSinr() && number("sinr") == null) { fill("sinr", ssSinr.value); put("sinr_src", "Android SS-SINR") }
}

@Composable
private fun sessionPurpose(data: JSONObject?): String? {
    if (data == null) return null
    val network = data.optString("dnn").ifBlank { data.optString("apn") }
    return stringResource(when {
        data.optInt("ims") == 1 -> R.string.diag_session_ims
        data.optInt("ims") == 2 -> R.string.diag_ims_inferred
        network.isNotBlank() -> R.string.diag_session_data
        else -> return null
    })
}

private fun Map<String, List<DiagRecord>>.latest(type: String): DiagRecord? =
    get(type)?.maxByOrNull { it.id }

internal const val SIGNAL_UNAVAILABLE = "-"

internal fun String?.signalDisplayValue() = this?.trim()?.takeUnless {
    it.isEmpty() || it == "—" || it == "–" || it == "?"
} ?: SIGNAL_UNAVAILABLE

internal fun JSONObject?.signalValue(key: String): String =
    fixedSignalFields(listOf(key)).single().value.signalDisplayValue()

private val lteApnOperatorSuffix = Regex(
    """\.mnc[0-9]{3}\.mcc[0-9]{3}(?:\.gprs)?\.?$""", RegexOption.IGNORE_CASE,
)

private fun Map<String, List<DiagRecord>>.cellConfig(type: String, serving: JSONObject?): JSONObject? {
    val pci = serving?.channel("pci") ?: return null
    val arfcn = serving.channel("arfcn") ?: return null
    return get(type)?.firstOrNull {
        it.data.channel("pci") == pci && it.data.channel("arfcn") == arfcn
    }?.data
}

internal fun nasQualityValues(nr: Boolean, session: DiagRecord?, reports: List<DiagRecord>): List<Int> {
    val qualities = if (nr) {
        reports.maxByOrNull { it.id }?.data?.objects("flows").orEmpty().mapNotNull { flow ->
            val qfi = flow.optInt("qfi", -1).takeIf { it in 1..63 } ?: return@mapNotNull null
            val fiveQi = flow.optInt("5qi").takeIf { it > 0 } ?: return@mapNotNull null
            qfi to fiveQi
        }
    } else {
        (listOfNotNull(session) + reports).sortedBy { it.id }.mapNotNull { record ->
            val qci = record.data.optInt("qci").takeIf { it > 0 } ?: return@mapNotNull null
            record.data.optInt("ebi") to qci
        }
    }
    return qualities.toMap().toSortedMap().values.distinct()
}

internal fun nasAmbrFields(nr: Boolean, data: JSONObject?): List<DiagField> =
    data.fixedSignalFields(listOf("ambr_dl_mbps", "ambr_ul_mbps")).map { field ->
        field.copy(
            label = if (nr) field.label else field.label.replace("Session-AMBR", "APN-AMBR"),
            value = field.value.signalDisplayValue(),
        )
    }

internal fun lastRarTimingAdvance(rat: String, serving: JSONObject?, records: List<DiagRecord>): Int? {
    val pci = serving?.channel("pci") ?: return null
    val arfcn = serving.channel("arfcn") ?: return null
    val source = if (rat == "NR") "0xB88A" else "0xB168"
    val limit = if (rat == "NR") 3846 else 1282
    return records.asSequence().filter {
        it.source == source && it.time > 0 && !it.isEstimated() && it.data.sameDiagSim(serving) &&
            it.data.channel("pci") == pci && it.data.channel("arfcn") == arfcn &&
            it.data.channel("ta") in 0..limit
    }.maxByOrNull { it.id }?.data?.channel("ta")
}

@Composable
private fun NasConfiguration(rat: String, records: Map<String, List<DiagRecord>>) {
    val nr = rat == "NR"
    val networkKey = if (nr) "dnn" else "apn"
    val pduRecords = records["nas_pdu"].orEmpty()
    val qosRecords = records["nas_qos"].orEmpty()
    val sessions = remember(rat, pduRecords) {
        pduRecords.filter { it.data.optString("rat") == rat }.sortedBy { it.id }
            .associateBy { nasSessionKey(nr, it.data) }
    }
    val qos = remember(rat, qosRecords) {
        qosRecords.filter { it.data.optString("rat") == rat }
            .groupBy { nasSessionKey(nr, it.data) }
    }
    val sessionIds = (sessions.keys + qos.keys)
        .filter { it.substringAfter(':').toIntOrNull() in 1..15 }
        .sortedWith(compareBy<String> { it.substringBefore(':').toInt() }.thenBy { it.substringAfter(':').toInt() })
    val sessionLabels = sessionIds.map { nasSessionLabel(it, nr) }
    var selection by rememberSaveable(rat) { mutableStateOf("") }
    val id = selection.takeIf { it in sessionIds } ?: sessionIds.firstOrNull()
    val session = sessions[id]
    val qosReports = qos[id].orEmpty()
    val sim = id?.substringBefore(':')?.toIntOrNull()
    val mm = records["nas_mm"].orEmpty().filter {
        it.data.optString("rat") == rat && (sim == null || it.data.diagSim() == sim)
    }.maxByOrNull { it.id }?.data
    val network = session?.data.signalValue(networkKey)
    val nrSession = session?.data?.takeIf { nr }
    val pduType = when (nrSession?.channel("pdu_type")) {
        1 -> "IPv4"
        2 -> "IPv6"
        3 -> "IPv4v6"
        4 -> "Unstructured"
        5 -> "Ethernet"
        else -> null
    }
    val fields = listOf(
        DiagField("MM State", mm.signalValue("state")),
        DiagField(if (nr) "DNN" else "APN", if (nr) network else network.replace(lteApnOperatorSuffix, "")),
        DiagField(stringResource(R.string.diag_session_purpose),
            sessionPurpose(session?.data ?: qosReports.maxByOrNull { it.id }?.data).signalDisplayValue()),
    ) + listOfNotNull(
        pduType?.let { DiagField(stringResource(R.string.diag_pdu_type), it) },
        session?.data?.optString("ipv4")?.takeIf { it.isNotBlank() }?.let { DiagField("IPv4", it) },
        session?.data?.optString("ipv6")?.takeIf { it.isNotBlank() }?.let { DiagField("IPv6", it) },
        mm?.optString("tmsi")?.takeIf { it.isNotBlank() }?.let { DiagField("TMSI", it) },
    ) + nasAmbrFields(nr, session?.data)
    val qualityValues = remember(nr, session, qosReports) { nasQualityValues(nr, session, qosReports) }
    val qualityOptions = remember(qualityValues) { qualityValues.map(Int::toString) }
    var selectedQuality by rememberSaveable(rat, id) { mutableStateOf(-1) }
    val qualityLabel = (selectedQuality.takeIf { it in qualityValues } ?: qualityValues.firstOrNull())
        ?.toString().signalDisplayValue()

    CollapsibleSection(
        SignalSection.NAS, stringResource(R.string.diag_nas),
        summary = listOfNotNull(network.takeIf { it != SIGNAL_UNAVAILABLE }, "${if (nr) "5QI" else "QCI"} $qualityLabel")
            .joinToString(" · "),
        headerExtra = {
            SignalSelection(id?.let { nasSessionLabel(it, nr) }.signalDisplayValue(), sessionLabels, "") {
                selection = sessionIds.getOrNull(sessionLabels.indexOf(it)).orEmpty()
            }
        },
    ) {
        ParameterGrid(fields) {
            SignalParameterRow(if (nr) "5QI" else "QCI") {
                SignalSelection(qualityLabel, qualityOptions, "") { value ->
                    value.toIntOrNull()?.let { selectedQuality = it }
                }
            }
        }
    }
}

private data class DirectionRow(val parameter: String, val ul: String = SIGNAL_UNAVAILABLE, val dl: String = SIGNAL_UNAVAILABLE)

private const val LAST_DIAG_MS = 30_000L
private const val LAYER_RATE_WINDOW_MS = 1_000L

private fun DiagRecord.matchesLteServing(identity: ServingIdentity?) =
    identity != null && data.channel("pci") == identity.pci && data.channel("earfcn") == identity.arfcn

@Composable
private fun LayerThroughput(rat: String, records: Map<String, List<DiagRecord>>, identity: ServingIdentity?, active: Boolean,
                            replayMode: Boolean = false) {
    val owner = LocalLifecycleOwner.current
    val traffic by produceState(MobileThroughput(0, null, null), owner, active, rat, replayMode) {
        if (active && !replayMode) owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val history = java.util.ArrayDeque<MobileTrafficSample>()
            val initial = MobileTrafficSample.read()
            history.addLast(initial)
            value = MobileThroughput(initial.time, null, null)
            while (isActive) {
                delay(1_000)
                val next = MobileTrafficSample.read()
                val previous = history.peekLast()
                val reset = previous != null && next.hasCounterResetComparedTo(previous)
                if (reset) history.clear()
                history.addLast(next)
                while (history.size > 3) history.removeFirst()
                value = if (reset) MobileThroughput(next.time, null, null)
                else history.firstOrNull()?.let(next::rateSince) ?: MobileThroughput(next.time, null, null)
            }
        }
    }
    val now = if (replayMode) diagnosticNow() else maxOf(traffic.sampledAt, diagnosticNow())
    fun fresh(record: DiagRecord) = active && now - record.receivedAt in 0..THROUGHPUT_FRESH_MS
    fun recent(type: String) = records.latest(type)?.takeIf {
        fresh(it) && when {
            type.startsWith("lte_") -> it.matchesLteServing(identity)
            it.data.has("pci") -> it.data.channel("pci") == identity?.pci && it.data.channel("arfcn") == identity?.arfcn
            else -> true
        }
    }
    /* Modem counters arrive every 250-500 ms; weighting the samples inside one second keeps
       the layer rows comparable with the 1 s APP row instead of showing a burst peak. */
    fun rate(layer: String, direction: String): Double? {
        val samples = records["layer_throughput"].orEmpty().filter {
            it.data.optString("rat") == rat && it.data.optString("layer") == layer &&
                it.data.optString("dir") == direction && fresh(it) &&
                (rat != "LTE" || !it.data.has("pci") || it.matchesLteServing(identity))
        }
        val weighted = samples.filter { now - it.receivedAt <= LAYER_RATE_WINDOW_MS }.mapNotNull { record ->
            val dt = record.data.number("dt_ms")?.takeIf { it in 1.0..20_000.0 } ?: return@mapNotNull null
            val mbps = record.data.number("mbps") ?: return@mapNotNull null
            dt to mbps
        }
        if (weighted.isNotEmpty()) {
            val span = weighted.sumOf { it.first }
            if (span > 0) return weighted.sumOf { it.first * it.second } / span
        }
        return samples.maxByOrNull { it.id }?.data?.number("mbps")
    }
    fun reported(type: String, field: String, entries: String? = null): Double? {
        val report = recent(type) ?: return null
        return if (entries == null) report.data.number(field) else {
            val rows = report.data.objects(entries)
            val matching = if (type == "nr_dl_sched" && !report.data.has("pci")) rows.filter {
                it.optInt("cc", -1) == 0 && it.channel("pci") == identity?.pci &&
                    it.channel("arfcn") == identity?.arfcn
            } else rows
            val values = matching.mapNotNull { it.number(field) }
            values.takeIf { it.isNotEmpty() }?.sum()
        }
    }
    fun row(name: String, ul: Double?, dl: Double?) =
        DirectionRow(name, ul.mbpsText(), dl.mbpsText())
    val nr = rat == "NR"
    val phyUl = if (nr) reported("nr_ul_sched", "ul_mbps") else reported("lte_ul_sched", "phy_tb_mbps", "cc")
    val phyDl = if (nr) nrDlPhyMbps(
        reported("nr_pdsch", "phy_tb_mbps", "recs"),
        reported("nr_dl_sched", "phy_tb_mbps", "cc"),
    ) else reported("lte_dl_sched", "phy_tb_mbps", "cc")
    val macUlStats = rate("MAC", "UL")
    val macUlTb = if (nr && macUlStats == null) reported("nr_mac_ul_window", "mac_new_tb_mbps") else null
    val macDlStats = rate("MAC", "DL") ?: if (nr) reported("nr_pdsch", "mac_mbps", "recs") else null
    val macDlTb = if (macDlStats != null) null else if (nr)
        reported("nr_pdsch", "mbps", "recs") ?: reported("nr_dl_sched", "mac_crc_tb_mbps", "cc")
    else reported("lte_dl_sched", "mac_crc_tb_mbps", "cc")
    val macDl = macDlStats ?: macDlTb
    val rows = listOf(
        row("APP", traffic.ul.takeIf { active && !replayMode }, traffic.dl.takeIf { active && !replayMode }),
        row("PDCP", rate("PDCP", "UL"), rate("PDCP", "DL")),
        row("RLC", rate("RLC", "UL"), rate("RLC", "DL")),
        row("MAC", macUlStats ?: macUlTb, macDl),
        row("PHY", phyUl, phyDl),
    )
    CollapsibleSection(
        SignalSection.THROUGHPUT, "${stringResource(R.string.diag_throughput)} (Mbps)",
        summary = listOf("DL ${rows.last().dl}", "UL ${rows.last().ul}", "PHY").joinToString(" · "),
    ) {
        DirectionTable(rows)
    }
}

private data class MobileThroughput(val sampledAt: Long, val ul: Double?, val dl: Double?)

private data class MobileTrafficSample(val time: Long, val tx: Long, val rx: Long) {
    fun rateSince(previous: MobileTrafficSample): MobileThroughput {
        val elapsed = time - previous.time
        fun rate(current: Long, before: Long) =
            if (elapsed > 0 && before >= 0 && current >= before) (current - before) * 0.008 / elapsed else null
        return MobileThroughput(time, rate(tx, previous.tx), rate(rx, previous.rx))
    }

    fun hasCounterResetComparedTo(previous: MobileTrafficSample): Boolean =
        (tx >= 0 && previous.tx >= 0 && tx < previous.tx) ||
            (rx >= 0 && previous.rx >= 0 && rx < previous.rx)

    companion object {
        /* The APP row has to be this app's own traffic. The device-wide mobile counters mix in
           every other app. Keep UNSUPPORTED negative so rateSince waits for two valid samples. */
        fun read(): MobileTrafficSample {
            val uid = Process.myUid()
            return MobileTrafficSample(SystemClock.elapsedRealtime(),
                TrafficStats.getUidTxBytes(uid), TrafficStats.getUidRxBytes(uid))
        }
    }
}

@Composable
private fun Map<String, List<DiagRecord>>.servingSchedule(identity: ServingIdentity?): List<DiagRecord> {
    if (identity == null || identity.arfcn < 0 || identity.pci < 0) return emptyList()
    val now = diagnosticNow()
    return get("schedule_sample").orEmpty().filter {
        it.data.optString("rat") == identity.rat && it.data.channel("serving_pci") == identity.pci &&
            it.data.channel("serving_arfcn") == identity.arfcn && now - it.receivedAt <= LAST_DIAG_MS
    }
}

@Composable
private fun PhysicalScheduling(
    rat: String, identity: ServingIdentity?, schedule: ScheduleCarriers, lteServingCqi: Int?,
) {
    val nr = rat == "NR"
    val dl = schedule.dl
    val ul = schedule.ul
    val grants = schedule.grants
    val gmTx = schedule.ulTx
    val pdsch = schedule.pdsch
    val csi = schedule.csi
    val demapper = schedule.rank
    val layersLabel = stringResource(R.string.diag_mimo_layers)
    val retxLabel = stringResource(R.string.diag_retransmission)
    val carriers = schedule.carriers
    var selected by rememberSaveable(rat) { mutableStateOf(0) }
    val cc = selected.takeIf { it in carriers } ?: carriers.firstOrNull() ?: 0
    val up = ul[cc]?.data
    val down = dl[cc]?.data
    val ulTx = gmTx[cc]?.data
    val feedback = csi[cc]?.data
    // 0xB126 demapper reports the true serving-cell rank and the TX/RX chain count.
    val antenna = demapper[cc]?.data
    val mimoText = antenna?.let { a ->
        val tx = a.optInt("tx", 0)
        val rx = a.optInt("rx", 0)
        when {
            tx > 0 && rx > 0 -> "${tx}T${rx}R"
            tx > 0 -> "${tx}Tx"
            rx > 0 -> "${rx}Rx"
            else -> null
        }
    }
    // A stale per-CC CSF must not fall back to the serving snapshot, or CQI stays up beside an idle PHY.
    val headline = schedulingKpis(nr, schedule.at(cc), lteServingCqi.takeIf { cc == 0 })
    val rows = listOf(
        DirectionRow("CQI", dl = headline.cqi),
        DirectionRow("Rank", up.signalValue("rank"), headline.rank),
        DirectionRow("MCS", (if (nr) up else ulTx).signalValue("mcs_avg"), headline.dlMcs),
        DirectionRow("RBs", up.signalValue("rb_avg"), down.signalValue("rb_avg")),
        DirectionRow("RB/s", up.scheduledRbPerSecond().rbText(), down.scheduledRbPerSecond().rbText()),
        DirectionRow("Modulation", up.signalValue("mod"), down.signalValue("mod")),
        DirectionRow(layersLabel, up.signalValue("layers_avg"), down.signalValue("layers_avg")),
        DirectionRow("TX / RX", dl = mimoText.signalDisplayValue()),
        DirectionRow(stringResource(R.string.diag_mimo_tx_mode),
            if (nr) up.signalValue("tx_mode") else SIGNAL_UNAVAILABLE,
            if (nr) SIGNAL_UNAVAILABLE else feedback.signalValue("tx_mode")),
        DirectionRow("Grant/s", grants[cc]?.data.grantsPerSecond("ul_grants").grantText(),
            grants[cc]?.data.grantsPerSecond("dl_grants").grantText()),
        DirectionRow("BLER", dl = headline.bler),
    ) + (if (nr) listOf(
        DirectionRow(retxLabel, up.signalValue("bler_pct")),
    ) else listOf(
        DirectionRow("UL HARQ Retx", (ulTx?.number("retx_pct") ?: up?.number("retx_pct"))
            ?.let { "$it%" }.signalDisplayValue()),
    )) + listOf(
        DirectionRow("PHY (Mbps)",
            up?.number(if (nr) "ul_mbps" else "phy_tb_mbps").mbpsText(),
            (if (nr) nrDlPhyMbps(pdsch[cc]?.data?.number("phy_tb_mbps"), down?.number("phy_tb_mbps"))
            else down?.number("phy_tb_mbps")).mbpsText()),
    ) + listOfNotNull(pdsch[cc]?.data?.number("retx_pct")
        ?.let { DirectionRow("DL HARQ Retx", dl = "$it%") })
    val modulationRows = listOf("QPSK", "16QAM", "64QAM", "256QAM", "1024QAM", "BPSK")
        .mapIndexed { index, name ->
            val ulShare = up.modulationShare(if (nr) (index + 1) % 6 else index)
            val dlShare = down.modulationShare(index)
            DirectionRow("$name (%)", ulShare.mbpsText(), dlShare.mbpsText())
        }
    val topModulation = modulationRows.filter { it.dl != SIGNAL_UNAVAILABLE }
        .maxByOrNull { it.dl.toDoubleOrNull() ?: -1.0 }
    CollapsibleSection(
        SignalSection.SCHEDULING, stringResource(R.string.diag_scheduling),
        summary = listOfNotNull("CC $cc", "MCS ${headline.dlMcs}",
            topModulation?.let { "${it.parameter.removeSuffix(" (%)")} ${it.dl}%" }).joinToString(" · "),
        headerExtra = {
            SignalSelection(cc.toString(), carriers.map(Int::toString), "CC ") { selected = it.toInt() }
        },
    ) {
        val arfcn = (down?.channel("arfcn") ?: identity?.arfcn?.takeIf { cc == 0 && it >= 0 })
            ?.toString().signalDisplayValue()
        val pci = (down?.channel("pci") ?: identity?.pci?.takeIf { cc == 0 && it >= 0 }).let {
            it?.toString().signalDisplayValue()
        }
        Text("${if (nr) "NR-ARFCN" else "EARFCN"} $arfcn · PCI $pci", style = MaterialTheme.typography.labelSmall,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        DirectionTable(rows)
        val (modulationOpen, setModulationOpen) = rememberSectionExpanded(SignalSection.MODULATION)
        SectionHeader(stringResource(R.string.diag_modulation_share), null, modulationOpen) {
            setModulationOpen(!modulationOpen)
        }
        if (modulationOpen) DirectionTable(modulationRows)
    }
}

private fun JSONObject?.modulationShare(index: Int): Double? {
    val histogram = this?.optJSONArray("mod_hist") ?: return null
    val count = (0 until histogram.length()).sumOf { histogram.optLong(it) }
    return count.takeIf { it > 0 && index < histogram.length() }?.let { 100.0 * histogram.optLong(index) / it }
}

@Composable
private fun DirectionTable(rows: List<DirectionRow>) {
    val header = DirectionRow(stringResource(R.string.diag_parameter), stringResource(R.string.diag_uplink),
        stringResource(R.string.diag_downlink))
    val tokens = LocalUiTokens.current
    Column(Modifier.fillMaxWidth()) {
        (listOf(header) + rows).forEachIndexed { index, row ->
            if (index > 0) SignalTableDivider()
            Row(Modifier.fillMaxWidth().defaultMinSize(minHeight = tokens.rowMinHeight)
                .padding(vertical = tokens.rowPadding / 2f),
                horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                val style = MaterialTheme.typography.bodySmall.copy(fontSize = tokens.labelSize, letterSpacing = 0.sp)
                Text(row.parameter, Modifier.weight(1.5f), style = style, color = MaterialTheme.colorScheme.onSurfaceVariant)
                listOf(row.ul, row.dl).forEach { value ->
                    Text(value.signalDisplayValue(), Modifier.weight(1f), textAlign = TextAlign.End,
                        style = style.copy(fontSize = tokens.valueSize, fontFeatureSettings = "tnum"),
                        fontWeight = if (tokens.boldValues && index > 0) FontWeight.SemiBold else null)
                }
            }
        }
    }
}

@Composable
private fun SignalSelection(selected: String, options: List<String>, prefix: String, select: (String) -> Unit) {
    val canSelect = options.size > 1
    var expanded by remember { mutableStateOf(false) }
    Box {
        Text("$prefix$selected${if (canSelect) " ▾" else ""}",
            modifier = (if (canSelect) Modifier.clickable { expanded = true } else Modifier)
                .padding(vertical = 4.dp),
            style = MaterialTheme.typography.labelMedium,
            color = if (canSelect) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        AppMenu(expanded = expanded && canSelect, onDismissRequest = { expanded = false }) {
            options.forEach { option ->
                AppMenuItem(title = "$prefix$option", onClick = {
                    expanded = false
                    select(option)
                })
            }
        }
    }
}

internal data class ServingConfiguration(
    val lteCell: JSONObject?,
    val lteMib: JSONObject?,
    val nrConfig: JSONObject?,
    val nrCarrier: JSONObject?,
    val spectrum: ServingSpectrum,
)

internal fun servingConfiguration(
    identity: ServingIdentity,
    data: JSONObject?,
    records: Map<String, List<DiagRecord>>,
): ServingConfiguration {
    val lteCell = records["lte_cell"].orEmpty().firstOrNull {
        val cell = it.data
        !identity.isNr && cell.channel("earfcn") == identity.arfcn && cell.channel("pci") == identity.pci &&
            (identity.cid <= 0 || cell.optLong("cid") <= 0 || cell.optLong("cid") == identity.cid)
    }?.data
    val lteMib = records["lte_mib"].orEmpty().firstOrNull {
        !identity.isNr && it.data.channel("earfcn") == identity.arfcn && it.data.channel("pci") == identity.pci
    }?.data
    val nrConfig = records.latest("nr_cfg")?.takeIf { identity.isNr && !it.isEstimated() }?.data?.takeIf {
        it.optInt("pci", -1) == identity.pci && it.channel("ssb_arfcn") == identity.arfcn
    }
    val nrCarrier = if (!identity.isNr) null else records.cellConfig("nr_carrier_config", data)
        ?: nrConfig?.objects("cells")?.firstOrNull {
        it.optInt("pci", -1) == identity.pci && it.channel("ssb_arfcn") == identity.arfcn
    }
    val nrCell = if (!identity.isNr) null else records["nr_cell"].orEmpty().firstOrNull {
        !it.isEstimated() && identity.canRetainSpectrum &&
            identity.spectrumConflict(ServingIdentity("NR", it.data)) == null
    }?.data
    val frequencyBand = data?.optInt("band")?.takeIf { it in 1..1024 }
        ?: nrCarrier?.optInt("band")?.takeIf { it in 1..1024 }
        ?: nrCell?.optInt("band")?.takeIf { it in 1..1024 }
        ?: if (!identity.isNr) CellularUtils.downlinkEarfcnToBand(identity.arfcn).takeIf { it > 0 } else null
    val spectrum = ServingSpectrum.of(frequencyBand,
        lteCell?.number("bw_mhz"), lteMib?.number("bw_mhz"), data?.number("bw_mhz"), nrCarrier?.number("bw_mhz"),
    )
    val resolved = if (spectrum.widths.isEmpty() && nrCell != null &&
        (nrCell.optInt("band") <= 0 || nrCell.optInt("band") == frequencyBand))
        ServingSpectrum.of(frequencyBand, nrCell.number("dl_bw_mhz")) else spectrum
    return ServingConfiguration(lteCell, lteMib, nrConfig, nrCarrier, resolved)
}

@Composable
private fun servingCellFields(
    identity: ServingIdentity,
    data: JSONObject?,
    records: Map<String, List<DiagRecord>>,
    config: ServingConfiguration,
    spectrum: ServingSpectrum,
    registeredPlmn: String? = null,
    cellPlmns: List<String> = emptyList(),
    details: Boolean = false,
    sinrChains: List<AntennaSinr>? = null,
    nrCa: NrCaSummary? = null,
): List<DiagField> {
    val (lteCell, lteMib, nrConfig, nrCarrier) = config
    val frequencyBand = spectrum.band
    if (!details) {
        val frequency = if (identity.isNr) data.signalValue("freq_mhz") else
            CellularUtils.downlinkEarfcnToFrequencyMhz(identity.arfcn).takeIf { it >= 0 }
                ?.let { String.format(Locale.ROOT, "%.1f MHz", it) }.signalDisplayValue()
        // NR CA: every component carrier's band, same-band CCs kept apart (#130).
        val band = nrCa?.bands ?: spectrum.bands.joinToString(", ") { if (identity.isNr) "n$it" else "B$it" }.ifEmpty { "—" }
        val protocol = if (identity.isNr) CellularProtocol.NR else CellularProtocol.LTE
        return listOf(
            DiagField("PCI", identity.pci.takeIf { it >= 0 }?.toString() ?: "—"),
            DiagField(stringResource(R.string.diag_band), band),
        ) + servingCellIdFields(protocol, identity.cid) + listOf(
            DiagField(if (identity.isNr) "SSB NR-ARFCN" else "EARFCN", identity.arfcn.takeIf { it >= 0 }?.toString() ?: "—"),
            DiagField(stringResource(R.string.diag_registered_plmn), registeredPlmn.signalDisplayValue()),
            DiagField(stringResource(R.string.diag_cell_plmns), cellPlmns.joinToString(" · ") { it.displayPlmn() }.ifBlank { "—" }),
            DiagField("TAC", data.signalValue("tac")),
            DiagField(if (identity.isNr) "NCI" else "ECI", identity.cid.takeIf { it > 0 }?.toString() ?: "—"),
            DiagField(if (identity.isNr) "SSB (MHz)" else stringResource(R.string.diag_frequency_label), frequency),
            DiagField(stringResource(R.string.diag_bandwidth_label),
                (nrCa?.bandwidthText ?: bandwidthMhzText(spectrum.widths)).signalDisplayValue()),
        )
    }
    val bandwidthMhz = spectrum.widths.firstOrNull()?.toInt()
    val broadcast = if (identity.isNr) records.cellConfig("nr_sib1_config", data) else null
    val mib = if (identity.isNr) records.cellConfig("nr_mib_config", data) else null
    val dedicatedFrequency = if (identity.isNr) records.cellConfig("nr_frequency_config", data) else null
    val access = records.cellConfig(if (identity.isNr) "nr_access_config" else "lte_access_config", data)
    val nrMeasurement = if (!identity.isNr) null else records["nr_meas"].orEmpty().firstOrNull {
        !it.isEstimated() && it.data.optInt("truncated") != 1 &&
            it.data.optInt("pci", -1) == identity.pci && it.data.channel("arfcn") == identity.arfcn
    }?.data
    val lteMeasurement = if (identity.isNr) null else records["lte_meas"].orEmpty().filter {
        !it.isEstimated() && it.data.optString("src") == "B193" &&
            it.data.optInt("is_serving", 1) != 0 &&
            it.data.channel("pci") == identity.pci && it.data.channel("earfcn") == identity.arfcn
    }.maxByOrNull { it.id }?.data
    val rrcSignal = records["rrc_state"].orEmpty().firstOrNull {
        it.data.optString("rat") == identity.rat && it.data.channel("pci") == identity.pci &&
            it.data.channel("arfcn") == identity.arfcn
    }
    val rrcState = sequenceOf(rrcSignal, nrConfig?.let { records.latest("nr_cfg") })
        .filterNotNull().sortedByDescending { it.id }
        .map { it.data.signalValue("state") }.firstOrNull { it != "-" }
    val scs = nrCarrier?.channel("scs_khz")?.takeIf { it > 0 }
        ?: broadcast?.channel("grid_scs_khz")?.takeIf { it > 0 } ?: when (mib?.optString("scs_common")) {
        "15 / 60 kHz" -> if (identity.arfcn >= 2_016_667) 60 else 15
        "30 / 120 kHz" -> if (identity.arfcn >= 2_016_667) 120 else 30
        else -> null
    }?.takeIf { identity.arfcn > 0 }
    val dlCenter = nrCarrier?.channel("dl_arfcn")?.takeIf { it in 1..3_279_165 }
    val ssbGscn = if (identity.isNr) nrSsbGscn(identity.arfcn, frequencyBand, bandwidthMhz) else null
    val dlPointA = dedicatedFrequency?.channel("dl_pointa")?.takeIf { it in 1..3_279_165 }
        ?: nrDlPointA(identity.arfcn, frequencyBand, broadcast, mib?.channel("ssb_subcarrier_offset"), dlCenter)
    val nrDuplex = nrDuplexMode(frequencyBand)
    val ulPointA = (dedicatedFrequency?.channel("ul_pointa") ?: broadcast?.channel("ul_pointa"))
        ?.takeIf { it in 1..3_279_165 }
        ?: dlPointA?.takeIf { nrDuplex == "TDD" }
    val dlBwp = broadcast?.channel("dl_bwp_riv")?.let(::initialBwp)
    val ulBwp = broadcast?.channel("ul_bwp_riv")?.let(::initialBwp)
    val lastRarTa = lastRarTimingAdvance(identity.rat, data,
        records[if (identity.isNr) "nr_rach" else "lte_rach"].orEmpty())?.toString()
    val servingSnr = records["nr_snr"].orEmpty().filter {
        !it.isEstimated() && it.data.optInt("carrier", -1) == 0 &&
            it.data.channel("pci") == identity.pci && it.data.channel("arfcn") == identity.arfcn &&
            it.data.number("sinr") != null
    }
    val trsSnr = servingSnr.filter { it.data.optString("rs") == "TRS" }.maxByOrNull { it.id }?.data?.number("sinr")
    val ssbChains = records["nr_ssb_rx"].orEmpty().filter {
        it.data.channel("pci") == identity.pci && it.data.channel("arfcn") == identity.arfcn &&
            diagnosticNow() - it.receivedAt <= NR_RX_SAMPLE_TIMEOUT
    }.sortedWith(compareByDescending<DiagRecord> { it.source == "B8D8" }.thenByDescending { it.id })
    val schedulePrefix = if (identity.isNr) "nr" else "lte"
    val pcellSchedule = records.servingSchedule(identity).filter { it.data.channel("cc") == 0 }
    fun scheduled(suffix: String) = pcellSchedule.filter {
        !it.isEstimated() && it.data.optString("group") == "${schedulePrefix}_$suffix"
    }.maxByOrNull { it.id }?.data
    val pusch = scheduled("ul_pwr:pusch")
    val pucch = if (identity.isNr) scheduled("ul_pwr:pucch") else
        scheduled("pucch_tx:pucch") ?: scheduled("pucch_power:pucch") ?: scheduled("ul_tx:pucch")
    val puschDbm = pusch?.number("pusch_dbm") ?: scheduled("ul_sched")?.number("pusch_dbm")
    val pucchDbm = pucch?.number("pucch_dbm")
    val transmitPower = listOf(
        DiagField("PUSCH Tx Power", puschDbm?.let { "$it dBm" }.signalDisplayValue()),
        DiagField("PUCCH Tx Power", pucchDbm?.let { "$it dBm" }.signalDisplayValue()),
    )
    fun cyclicPrefix(value: Int?) = when (value) {
        0 -> "Normal"
        1 -> "Extended"
        else -> SIGNAL_UNAVAILABLE
    }
    val downlinkCp = broadcast?.channel("dl_cp_type")
    val uplinkCp = broadcast?.channel("ul_cp_type")
    val nrCp = if (downlinkCp != null && uplinkCp != null && downlinkCp != uplinkCp) {
        "DL ${cyclicPrefix(downlinkCp)} / UL ${cyclicPrefix(uplinkCp)}"
    } else cyclicPrefix(downlinkCp ?: uplinkCp)
    val lteCqi = scheduled("csf")?.channel("cqi") ?: data?.channel("cqi")
    val lteTdd = records.cellConfig("lte_tdd_config", data)
    val lteAssignment = lteTdd?.channel("assignment")
    val ltePattern = lteAssignment?.let { lteTddPattern(it, lteTdd.channel("special") ?: -1) }
    val tddScs = broadcast?.channel("tdd_scs_khz")
    val tddPatterns = listOf(1, 2).mapNotNull { index ->
        val pattern = broadcast?.optJSONObject("tdd_pattern$index") ?: return@mapNotNull null
        val period = pattern.channel("period_us")?.takeIf { it > 0 } ?: return@mapNotNull null
        val dlSlots = pattern.channel("dl_slots") ?: return@mapNotNull null
        val dlSymbols = pattern.channel("dl_symbols") ?: return@mapNotNull null
        val ulSlots = pattern.channel("ul_slots") ?: return@mapNotNull null
        val ulSymbols = pattern.channel("ul_symbols") ?: return@mapNotNull null
        val periodMs = (period / 1000.0).toString().removeSuffix(".0")
        val base = stringResource(R.string.diag_tdd_pattern_value, dlSlots, dlSymbols, ulSlots, ulSymbols)
        val split = tddScs?.let { scs ->
            // Extended CP uses 60 kHz. If the initial BWPs disagree, keep the raw broadcast values.
            if (scs == 60 && (downlinkCp == null || downlinkCp != uplinkCp)) null
            else nrTddAllocation(scs, scs == 60 && downlinkCp == 1, period, dlSlots, dlSymbols, ulSlots, ulSymbols)
        }
        val value = if (split == null) base else "$base\n" +
            stringResource(R.string.diag_tdd_symbol_ratio, split.downlink, split.uplink, split.flexible)
        DiagField(stringResource(R.string.diag_tdd_pattern, index, periodMs), value)
    }
    val commonAccessFields = listOf(
        Triple("p_max_dbm", R.string.diag_broadcast_p_max, "dBm"),
        Triple("preamble_target_dbm", R.string.diag_preamble_target_power, "dBm"),
        Triple("preamble_ramp_db", R.string.diag_preamble_ramp, "dB"),
        Triple("preamble_max_tx", R.string.diag_preamble_max_tx, ""),
    ).mapNotNull { (key, label, unit) ->
        access?.number(key)?.let { DiagField(stringResource(label), "${it.toInt()} $unit".trimEnd()) }
    }
    val lteAccessFields = listOfNotNull(
        access?.number("q_rx_lev_min_dbm")?.let { DiagField("Q-RxLevMin", "${it.toInt()} dBm") },
        access?.channel("prach_cfg_index")?.let { DiagField("PRACH Config Index", it.toString()) },
        access?.channel("prach_root")?.let { DiagField("PRACH Root Index", it.toString()) },
        access?.channel("rar_window_sf")?.let {
            DiagField(stringResource(R.string.diag_rar_window), stringResource(R.string.diag_subframes, it))
        },
        access?.channel("preamble_count")?.let {
            DiagField(stringResource(R.string.diag_preamble_count), it.toString())
        },
    )
    val ltePhr = records.cellConfig("lte_phr", data)?.channel("ph_index")?.takeIf { it in 0..63 }
    val lteBsr = records.cellConfig("lte_bsr", data)
    val lteMacFields = listOfNotNull(
        ltePhr?.let {
            val range = if (it == 63) "≥40 dB" else "[${it - 23}, ${it - 22}) dB"
            DiagField(stringResource(R.string.diag_lte_phr), range)
        },
        (0..3).mapNotNull { index ->
            lteBsr?.channel("lcg$index")?.let { "LCG$index $it" }
        }.chunked(2).joinToString("\n") { it.joinToString(" · ") }.takeIf { it.isNotEmpty() }?.let {
            DiagField(stringResource(R.string.diag_lte_bsr_index), it)
        },
    )
    return if (identity.isNr) listOf(
        DiagField("RRC", rrcState.signalDisplayValue()),
        DiagField(stringResource(R.string.diag_duplex_mode), nrDuplex.signalDisplayValue()),
        DiagField("SSB Beam Index", nrMeasurement.signalValue("ssb")),
        DiagField("SSB GSCN", ssbGscn?.toString().signalDisplayValue()),
        DiagField(stringResource(R.string.diag_ssb_period), broadcast?.number("ssb_period_ms")
            ?.let { "${it.toInt()} ms" }.signalDisplayValue()),
        DiagField("SS/PBCH Block Power", broadcast?.number("ssb_power_dbm")
            ?.let { "${it.toInt()} dBm" }.signalDisplayValue()),
        DiagField("SCS", scs?.let { "$it kHz" }.signalDisplayValue()),
        DiagField(stringResource(R.string.diag_initial_bwp_cp), nrCp),
        DiagField("DL Center ARFCN / MHz", dlCenter?.let {
            String.format(Locale.ROOT, "%d / %.2f", it, CellularUtils.narfcnToFrequencyMhz(it))
        }.signalDisplayValue()),
        DiagField("DL Point A", dlPointA?.toString().signalDisplayValue()),
        DiagField("UL Point A", ulPointA?.toString().signalDisplayValue()),
        DiagField("Offset to Point A (RB)", broadcast.signalValue("offset_to_pointa")),
        DiagField("SSB Subcarrier Offset", mib.signalValue("ssb_subcarrier_offset")),
        DiagField("Q-RxLevMin (dBm)", broadcast.signalValue("q_rx_lev_min_dbm")),
        DiagField(stringResource(R.string.diag_initial_dl_bwp), dlBwp?.let { (start, length) ->
            stringResource(R.string.diag_bwp_rbs, start, length)
        }.signalDisplayValue()),
        DiagField(stringResource(R.string.diag_initial_ul_bwp), ulBwp?.let { (start, length) ->
            stringResource(R.string.diag_bwp_rbs, start, length)
        }.signalDisplayValue()),
        DiagField(stringResource(R.string.diag_max_dl_layers), nrCarrier?.channel("max_layers")
            ?.takeIf { it in 1..8 }?.toString().signalDisplayValue()),
        DiagField("PRACH Config Index", broadcast.signalValue("prach_cfg_index")),
        DiagField("PRACH Root Index", broadcast.signalValue("prach_root")),
        DiagField(stringResource(R.string.diag_last_nr_rar_ta), lastRarTa.signalDisplayValue()),
        DiagField("DL Path Loss", pusch?.number("pathloss_db")?.let {
            String.format(Locale.ROOT, "%.1f dB", it)
        }.signalDisplayValue()),
    ) + transmitPower + commonAccessFields + (0..3).map { rx ->
        val sinr = ssbChains.firstOrNull { it.data.channel("rx") == rx }?.data?.number("sinr")
        DiagField("SS-SINR Rx$rx", sinr?.let { String.format(Locale.ROOT, "%.1f dB", it) }.signalDisplayValue())
    } + listOfNotNull(
        trsSnr?.let { DiagField("TRS SINR", String.format(Locale.ROOT, "%.1f dB", it)) },
        pusch?.number("pusch_pcmax")?.let { DiagField("PUSCH P-CMAX", String.format(Locale.ROOT, "%.1f dBm", it)) },
    ) +
        nrMeasurement.fixedSignalFields(listOf("rsrp_rx0", "rsrp_rx1")) +
        listOfNotNull(tddScs?.let { DiagField("TDD SCS", "$it kHz") }) + tddPatterns else
        listOf(DiagField("RRC", rrcState.signalDisplayValue()),
            DiagField(stringResource(R.string.diag_duplex_mode), lteDuplexMode(frequencyBand).signalDisplayValue()),
            DiagField("UL CP Type", cyclicPrefix(access?.channel("ul_cp_type"))),
            DiagField("CQI", lteCqi?.toString().signalDisplayValue())) +
         listOf(DiagField(stringResource(R.string.diag_last_lte_rar_ta), lastRarTa.signalDisplayValue())) +
        data.fixedSignalFields(listOf("rssi", "ta")) + lteCell.fixedSignalFields(listOf("ul_earfcn")) +
        lteMeasurement.fixedSignalFields(listOf("rsrp_rx0", "rsrp_rx1", "rsrq_rx0", "rsrq_rx1")) +
        (sinrChains ?: antennaSinr(if (antennaSinr(data).isNotEmpty()) data else lteMeasurement)).map { chain ->
            val (label, value) = antennaSinrText(chain)
            DiagField(label, value)
        } +
        (if (lteCell?.has("dl_bw_prb") == true) lteCell else lteMib).fixedSignalFields(listOf("dl_bw_prb")) +
        lteCell.fixedSignalFields(listOf("ul_bw_prb")) + lteMib.fixedSignalFields(listOf("tx_antennas")) +
        transmitPower + commonAccessFields + lteAccessFields + lteMacFields + listOfNotNull(ltePattern?.let {
            DiagField(stringResource(R.string.diag_lte_tdd_assignment, lteAssignment),
                stringResource(R.string.diag_lte_tdd_value, it.frames, it.downlink, it.uplink, it.switching, it.special))
        })
}

internal data class CellDetailGroups(val radio: List<DiagField>, val config: List<DiagField>, val power: List<DiagField>)

/**
 * Splits the cell details into the radio/measurement, broadcast/access configuration and
 * power/MAC sub-blocks so a style can fold the static parts on their own.
 */
@Composable
private fun cellDetailGroups(
    identity: ServingIdentity,
    data: JSONObject?,
    records: Map<String, List<DiagRecord>>,
    configuration: ServingConfiguration,
    spectrum: ServingSpectrum,
    sinrChains: List<AntennaSinr>?,
): CellDetailGroups {
    val fields = servingCellFields(identity, data, records, configuration, spectrum, details = true, sinrChains = sinrChains)
    val power = setOf(
        "PUSCH Tx Power", "PUCCH Tx Power", "PUSCH P-CMAX",
        stringResource(R.string.diag_broadcast_p_max), stringResource(R.string.diag_preamble_target_power),
        stringResource(R.string.diag_preamble_ramp), stringResource(R.string.diag_preamble_max_tx),
        stringResource(R.string.diag_lte_phr), stringResource(R.string.diag_lte_bsr_index),
    )
    val config = setOf(
        "SSB GSCN", "SS/PBCH Block Power", "DL Center ARFCN / MHz", "DL Point A", "UL Point A",
        "Offset to Point A (RB)", "SSB Subcarrier Offset", "Q-RxLevMin (dBm)", "Q-RxLevMin",
        "PRACH Config Index", "PRACH Root Index", "TDD SCS", "UL CP Type",
        stringResource(R.string.diag_ssb_period), stringResource(R.string.diag_initial_bwp_cp),
        stringResource(R.string.diag_initial_dl_bwp), stringResource(R.string.diag_initial_ul_bwp),
        stringResource(R.string.diag_rar_window), stringResource(R.string.diag_preamble_count),
    ) + null.fixedSignalFields(listOf("ul_earfcn", "dl_bw_prb", "ul_bw_prb", "tx_antennas")).map { it.label }
    val tddPrefixes = listOf(
        stringResource(R.string.diag_tdd_pattern, 0, "").substringBefore("0"),
        stringResource(R.string.diag_lte_tdd_assignment, 0).substringBefore("0"),
    ).filter { it.isNotBlank() }
    return remember(fields, power, config, tddPrefixes) {
        fun isConfig(field: DiagField) = field.label in config || tddPrefixes.any { field.label.startsWith(it) }
        CellDetailGroups(
            radio = fields.filter { it.label !in power && !isConfig(it) },
            config = fields.filter { it.label !in power && isConfig(it) },
            power = fields.filter { it.label in power },
        )
    }
}

/** First and second line of the summary strip for a DIAG serving cell. */
@Composable
private fun servingSummaryItems(
    identity: ServingIdentity,
    data: JSONObject?,
    records: Map<String, List<DiagRecord>>,
    config: ServingConfiguration,
    spectrum: ServingSpectrum,
    sim: Int,
    nsa: Boolean,
    nrCa: NrCaSummary? = null,
): Pair<List<SummaryItem>, List<SummaryItem>> {
    val primary = servingCellFields(identity, data, records, config, spectrum, nrCa = nrCa)
    fun value(label: String) = primary.firstOrNull { it.label == label }?.value?.signalDisplayValue()
        ?.takeIf { it != SIGNAL_UNAVAILABLE && it != "—" }
    val bandLabel = stringResource(R.string.diag_band)
    val bandwidthLabel = stringResource(R.string.diag_bandwidth_label)
    val frequencyLabel = if (identity.isNr) "SSB (MHz)" else stringResource(R.string.diag_frequency_label)
    val rrc = records["rrc_state"].orEmpty().firstOrNull {
        it.data.optString("rat") == identity.rat && it.data.channel("pci") == identity.pci &&
            it.data.channel("arfcn") == identity.arfcn
    }?.data.signalValue("state").takeIf { it != SIGNAL_UNAVAILABLE }
    val ids = servingCellIdFields(if (identity.isNr) CellularProtocol.NR else CellularProtocol.LTE, identity.cid)
        .map { it.value.signalDisplayValue() }
    val site = ids.takeIf { it.size == 2 && it.none { value -> value == SIGNAL_UNAVAILABLE } }?.joinToString("-")
    return servingSummaryLines(
        isNr = identity.isNr, nsa = nsa, band = value(bandLabel), bandwidth = value(bandwidthLabel), rrc = rrc,
        sim = sim, pci = identity.pci, arfcn = identity.arfcn, frequency = value(frequencyLabel), site = site,
        tac = value("TAC"),
    )
}

/**
 * The summary strip's two lines from the serving-cell field values. [frequency] and [bandwidth] are the
 * serving-cell card's own display values, which already carry their unit ("2524.95 MHz", "100 MHz"); the
 * NR frequency used to get a second " MHz" appended here ("2524.95 MHz MHz").
 */
internal fun servingSummaryLines(
    isNr: Boolean,
    nsa: Boolean,
    band: String?,
    bandwidth: String?,
    rrc: String?,
    sim: Int,
    pci: Int,
    arfcn: Int,
    frequency: String?,
    site: String?,
    tac: String?,
): Pair<List<SummaryItem>, List<SummaryItem>> {
    val first = listOfNotNull(
        SummaryItem(null, when {
            isNr -> "NR"
            nsa -> "LTE + NR"
            else -> "LTE"
        }),
        band?.let { SummaryItem(null, it) },
        bandwidth?.let { SummaryItem(null, it) },
        rrc?.let { SummaryItem("RRC", it) },
        sim.takeIf { it > 0 }?.let { SummaryItem(null, "SIM$it") },
    )
    val second = listOfNotNull(
        pci.takeIf { it >= 0 }?.let { SummaryItem("PCI", it.toString()) },
        arfcn.takeIf { it >= 0 }?.let { SummaryItem(if (isNr) "ARFCN" else "EARFCN", it.toString()) },
        mhzDisplayText(frequency)?.let { SummaryItem(null, it) },
        site?.let { SummaryItem(if (isNr) "gNB" else "eNB", it) },
        tac?.let { SummaryItem("TAC", it) },
    )
    return first to second
}

private fun lteDuplexMode(band: Int?): String? = when (band ?: 0) {
    29, 32, 67, 69, 75, 76 -> "SDL"
    in 33..54 -> "TDD"
    1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 17, 18, 19, 20, 21, 22, 23, 24, 25,
    26, 27, 28, 30, 31, 65, 66, 68, 70, 71, 72, 73, 74, 85, 87, 88, 103, 106 -> "FDD"
    else -> null
}

// 3GPP TS 38.104, tables 5.2-1 and 5.2-2.
private fun nrDuplexMode(band: Int?): String? = when (band) {
    1, 2, 3, 5, 7, 8, 12, 13, 14, 18, 20, 24, 25, 26, 28, 30, 31,
    65, 66, 70, 71, 72, 74, 85, 87, 88, 91, 92, 93, 94, 100, 105, 106, 109 -> "FDD"
    34, 38, 39, 40, 41, 46, 48, 50, 51, 53, 54, 77, 78, 79, 90,
    96, 101, 102, 104, 257, 258, 259, 260, 261, 262, 263 -> "TDD"
    29, 67, 75, 76 -> "SDL"
    80, 81, 82, 83, 84, 86, 89, 95, 97, 98, 99 -> "SUL"
    else -> null
}

private fun nrSsbGscn(arfcn: Int, band: Int?, bandwidthMhz: Int?): Int? {
    // Use the regular global synchronization raster, TS 38.104 table 5.4.3.1-1.
    // Band n100 and 3 MHz channels can use separate rasters.
    if (band == 100 || bandwidthMhz == 3 || (arfcn < 200_000 && bandwidthMhz == null)) return null
    return when (arfcn) {
        in 240 until 600_000 -> {
            val n = arfcn / 240
            when (arfcn % 240) {
                10 -> 3 * n - 1
                30 -> 3 * n
                50 -> 3 * n + 1
                else -> null
            }
        }
        in 600_000 until 2_016_667 -> {
            val delta = arfcn - 600_000
            if (delta % 96 == 0) 7_499 + delta / 96 else null
        }
        in 2_016_667..3_279_165 -> {
            val delta = arfcn - 2_016_667
            if (delta % 288 == 0) 22_256 + delta / 288 else null
        }
        else -> null
    }
}

private fun initialBwp(riv: Int): Pair<Int, Int>? {
    // The SIB1 locationAndBandwidth RIV uses a reference bandwidth of 275 RBs.
    val rbCount = 275
    if (riv !in 0 until rbCount * (rbCount + 1) / 2) return null
    val start = riv % rbCount
    val length = riv / rbCount + 1
    return if (start + length <= rbCount) start to length else (rbCount - 1 - start) to (rbCount + 2 - length)
}

private fun nrDlPointA(ssbArfcn: Int, band: Int?, broadcast: JSONObject?, mibOffset: Int?, center: Int?): Int? {
    // FR1 bands with a single SSB subcarrier spacing in the synchronization raster.
    val ssbScsKhz = when (band) {
        1, 3, 8, 20, 28 -> 15
        77, 78, 79 -> 30
        else -> return null
    }
    val offsetToPointA = broadcast?.channel("offset_to_pointa")?.takeIf { it in 0..2199 } ?: return null
    if (ssbArfcn !in 1..2_016_666) return null
    val ssbKhz = (CellularUtils.narfcnToFrequencyMhz(ssbArfcn) * 1000).roundToInt()
    val ssbWithoutFineOffset = ssbKhz - 120 * ssbScsKhz - 12 * offsetToPointA * 15
    val mibLowBits = mibOffset?.takeIf { it in 0..15 }
    val centerKhz = center?.takeIf { it in 1..2_016_666 }
        ?.let { (CellularUtils.narfcnToFrequencyMhz(it) * 1000).roundToInt() }
    val gridOffset = broadcast.channel("grid_offset")?.takeIf { it in 0..2199 }
    val rb = broadcast.channel("grid_rbs")?.takeIf { it in 1..275 }
    val scs = broadcast.channel("grid_scs_khz")?.takeIf { it in setOf(15, 30, 60) }
    // Resolve the four MIB bits against the reported RF center and grid when available.
    val fromGrid = if (centerKhz != null && gridOffset != null && rb != null && scs != null)
        (centerKhz - (12 * gridOffset + 6 * rb) * scs).takeIf {
            val fineOffset = ssbWithoutFineOffset - it
            fineOffset in 0..(23 * 15) && fineOffset % 15 == 0 &&
                (mibLowBits == null || (fineOffset / 15) % 16 == mibLowBits)
        } else null
    val pointAKhz = fromGrid ?: mibLowBits?.takeIf { it >= 8 }?.let { ssbWithoutFineOffset - it * 15 }
        ?: return null
    if (pointAKhz <= 0) return null
    val (baseArfcn, baseKhz, stepKhz) = if (pointAKhz < 3_000_000) Triple(0, 0, 5)
        else Triple(600_000, 3_000_000, 15)
    val deltaKhz = pointAKhz - baseKhz
    return if (deltaKhz % stepKhz == 0) baseArfcn + deltaKhz / stepKhz else null
}

internal data class ServingParameterFields(val primary: List<DiagField>, val secondary: List<DiagField>)

internal fun servingCellIdFields(protocol: CellularProtocol, cid: Long?): List<DiagField> {
    val id = cid?.takeIf { it > 0 }
    fun field(label: String, value: Number?) = DiagField(label, value?.toString().signalDisplayValue())
    return when (protocol) {
        CellularProtocol.NR -> listOf(
            field("gNB ID (24 bit)", id?.let { CalculationUtils.getGnbIdFromNci(it, 24) }),
            field("Cell ID", id?.let { CalculationUtils.getSectorIdFromNci(it, 24) }),
        )
        CellularProtocol.LTE -> listOf(
            field("eNB ID", id?.let { CalculationUtils.getEnodebIdFromCellId(it.toInt()) }),
            field("Cell ID", id?.let { CalculationUtils.getSectorIdFromCellId(it.toInt()) }),
        )
        CellularProtocol.UMTS -> listOf(
            field("RNC", id?.let { CalculationUtils.getUmtsRncFromCid(it.toInt()) }),
            field("Cell ID", id?.let { CalculationUtils.getUmtsShortCellIdFromCid(it.toInt()) }),
        )
        else -> emptyList()
    }
}

@Composable
internal fun SignalParameterCard(
    title: String,
    fields: List<DiagField>,
    section: SignalSection? = null,
    summary: String? = null,
) {
    if (fields.isEmpty()) return
    if (section != null) {
        CollapsibleSection(section, title, summary) { ParameterGrid(fields) }
        return
    }
    val tokens = LocalUiTokens.current
    SignalSectionCard {
        Text(title, style = MaterialTheme.typography.titleSmall.copy(fontSize = tokens.titleSize, letterSpacing = 0.sp),
            modifier = Modifier.semantics { heading() })
        ParameterGrid(fields)
    }
}

@Composable
private fun SignalTableDivider() {
    StyledDivider()
}

private fun JSONObject.number(key: String) = optDouble(key).takeIf { it.isFinite() }

@Composable
internal fun SignalParameterRow(label: String, value: @Composable () -> Unit) {
    val tokens = LocalUiTokens.current
    Row(Modifier.fillMaxWidth().defaultMinSize(minHeight = tokens.rowMinHeight).padding(vertical = tokens.rowPadding),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall.copy(fontSize = tokens.labelSize,
            letterSpacing = 0.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) { value() }
    }
}

private fun Double.reading() = NeighborMetric(String.format(Locale.ROOT, "%.1f", this), this)

internal data class NeighborMatch(val name: String, val distanceMeters: Int)

private fun directNeighborReadings(
    rat: String, records: List<DiagRecord>, servingPci: Int?, servingArfcn: Int?,
): List<NeighborReading> = buildList {
    val measures = records.asSequence().filter {
        when (rat) {
            "NR" -> it.type == "nr_meas" || it.type == "nr_neighbor_sinr"
            "LTE" -> it.type == "lte_meas"
            else -> false
        }
    }.sortedWith(compareByDescending<DiagRecord> { it.receivedAt }.thenByDescending { it.id })
    for (record in measures) {
        val data = record.data
        if (rat == "NR" && record.type == "nr_neighbor_sinr") {
            val channel = data.channel("arfcn")?.takeIf { it in 1..3_279_165 } ?: continue
            val pci = data.optInt("pci", -1)
            if (pci !in 0..1007) continue
            val reference = NrMeasurementReference.Ssb.label
            val sinr = data.number("sinr")?.reading()?.copy(beamReference = reference) ?: continue
            add(NeighborReading(rat, channel, pci, null, null, sinr,
                "DIAG ${record.source}", reference, sinrOnly = true,
                receivedAt = record.receivedAt, recordId = record.id))
        }
        if (rat == "NR" && record.type == "nr_meas" && !record.isEstimated() && data.optInt("truncated") != 1) {
            val channel = data.channel("arfcn")?.takeIf { it in 1..3_279_165 } ?: continue
            for (entry in data.objects("cells")) {
                val pci = entry.optInt("pci", -1)
                if (pci !in 0..1007 || pci == data.optInt("pci", -1) ||
                    (pci == servingPci && channel == servingArfcn)
                ) continue
                add(NeighborReading(rat, channel, pci,
                    entry.number("rsrp")?.reading(), entry.number("rsrq")?.reading(),
                    entry.number("sinr")?.reading(), "DIAG ${record.source}",
                    beam = entry.channel("ssb")?.takeIf { it in 0..63 },
                    receivedAt = record.receivedAt, recordId = record.id))
            }
        }
        if (rat == "LTE" && record.type == "lte_meas") {
            val channel = data.channel("earfcn")?.takeIf { it <= 262_143 } ?: continue
            if (record.source == "B193" && data.optInt("is_serving", -1) == 0) {
                val pci = data.optInt("pci", -1)
                if (pci in 0..503) {
                    add(NeighborReading(rat, channel, pci, data.number("rsrp")?.reading(),
                        data.number("rsrq")?.reading(), data.number("sinr")?.reading(), "DIAG B193",
                        receivedAt = record.receivedAt, recordId = record.id))
                }
                continue
            }
            for (entry in data.objects("cells")) {
                val pci = entry.optInt("pci", -1)
                if (pci !in 0..503) continue
                add(NeighborReading(rat, channel, pci, entry.number("rsrp")?.reading(),
                    entry.number("rsrq")?.reading(), null, "DIAG ${record.source}",
                    receivedAt = record.receivedAt, recordId = record.id))
            }
        }
    }
}

internal fun neighborTableDiagnostics(
    snapshot: RootSignalState,
    now: Long = SystemClock.elapsedRealtime(),
): List<JSONObject> = listOf("LTE", "NR").map { rat ->
    val records = snapshot.records.filter { it.data.diagSim() == snapshot.selectedSim }
    val serving = records.lastOrNull { it.type == "serving" && it.data.optString("rat") == rat }?.data
    val grouped = directNeighborReadings(rat, records, serving?.channel("pci"), serving?.channel("arfcn"))
        .groupBy { it.matchKey }
    val visible = grouped.values.map(::mergeNeighborReadings).filterNot { it.isServingNeighbor(serving) }
    val sources = JSONObject()
    grouped.values.flatten().groupingBy { it.source }.eachCount().forEach { (source, count) -> sources.put(source, count) }
    // The timestamp survives eviction, so a pruned table can still report staleness.
    val newestAge = snapshot.lastNeighborMeasurementAt[rat]?.let { (now - it).coerceAtLeast(0) }
    JSONObject().put("type", "neighbor_table_snapshot").put("rat", rat).put("diagnostic_sim", snapshot.selectedSim)
        .put("source_entries", sources)
        .put("rows", visible.size).put("rows_with_rsrp", visible.count { it.rsrp != null })
        .put("rows_with_rsrq", visible.count { it.rsrq != null }).put("rows_with_sinr", visible.count { it.sinr != null })
        .put("rows_with_beam", visible.count { it.beam != null })
        .put("rows_with_sinr_only", visible.count { it.sinrOnly })
        .put("serving_rows_excluded", grouped.size - visible.size)
        .put("rrc_sinr_samples", records.count { it.type == "rrc_neighbor_sinr" && it.data.optString("rat") == rat })
        .put("newest_age_ms", newestAge ?: -1L)
        .put("stale", newestAge != null && newestAge > DIAG_MEASUREMENT_TIMEOUT_MS)
}

internal fun RootSignalState.mapDiagNeighbors(station: StationInfo): Set<MapNeighborCell>? {
    if (status != RootDiagStatus.Running) return null
    val rat = station.networkType
    val selected = records.filter { selectedSim == 0 || it.data.diagSim() == selectedSim }
    val latestServing = selected.lastOrNull { it.type == "serving" && it.data.optString("rat") == rat }
        ?: return null
    val serving = latestServing.data
    if (serving.channel("pci") != station.pci || serving.channel("arfcn") != station.earfcn) return null
    val cellId = serving.optLong("cid", -1)
    if (cellId > 0 && station.cellId > 0 && cellId != station.cellId) return null
    val now = replayElapsedMs ?: SystemClock.elapsedRealtime()
    val seenAge = serving.optLong("seen_age_ms", -1)
    if (seenAge < 0 || now - latestServing.receivedAt + seenAge > 20_000L) return null
    val recent = selected.filter { it.id !in cachedMeasureIds && now - it.receivedAt in 0..30_000L }
    return directNeighborReadings(rat, recent, serving.channel("pci"), serving.channel("arfcn")).asSequence()
        .filterNot { it.sinrOnly || it.isServingNeighbor(serving) }
        .map { MapNeighborCell(rat == "NR", it.pci, it.channel) }
        .toSet()
        .takeIf { it.isNotEmpty() }
}

/** Converts the live DIAG serving snapshot into the map model so the map does not
 * silently replace a DIAG measurement with an Android CellInfo sample. */
internal fun RootSignalState.mapDiagServingStation(): StationInfo? {
    if (status != RootDiagStatus.Running) return null
    val record = records.asSequence()
        .filter { it.type == "serving" && (selectedSim == 0 || it.data.diagSim() == selectedSim) }
        .maxByOrNull { it.receivedAt } ?: return null
    if (!record.hasLiveSignalMeasurement(replayElapsedMs ?: SystemClock.elapsedRealtime())) return null
    val data = record.data
    val rat = data.optString("rat").takeIf { it == "LTE" || it == "NR" } ?: return null
    return StationInfo().apply {
        setServing(true)
        setRegistered(true)
        networkType = rat
        cellId = data.optLong("cid", data.optLong("cell_id", -1L))
        gnbId = data.optInt("gnb_id", data.optInt("gnbid", -1))
        sectorId = data.optInt("sector_id", data.optInt("sector", -1))
        pci = data.channel("pci") ?: -1
        earfcn = data.channel("arfcn") ?: data.channel("channel") ?: -1
        mcc = data.optInt("mcc", -1)
        mnc = data.optInt("mnc", -1)
        tac = data.optInt("tac", -1)
        band = data.optInt("band", -1)
        bandLabel = data.optString("band_name").takeIf { it.isNotBlank() }
        rsrp = data.optInt("rsrp", Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE } ?: -999
        signalDbm = rsrp
        rsrq = data.optInt("rsrq", Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE } ?: -999
        sinr = data.optInt("sinr", Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE } ?: -999
        timestamp = record.receivedAt
    }
}

@Composable
internal fun NeighborMeasurements(
    rat: String,
    serving: JSONObject?,
    records: List<DiagRecord>,
    androidCells: CellularViewModel?,
    isSignalTab: Boolean,
    nrCarriers: List<NrCarrier> = emptyList(),
    lteSecondaries: Set<Pair<Int, Int>> = emptySet(),
    cachedIds: Set<Long> = emptySet(),
    cellChangedAt: Long = 0L,
) {
    val androidNr = if (rat == "NR") androidCells?.nrNeighbors?.observeAsState()?.value.orEmpty() else emptyList()
    val androidLte = if (rat == "LTE") androidCells?.lteNeighbors?.observeAsState()?.value.orEmpty() else emptyList()
    val androidSource = stringResource(R.string.diag_neighbor_android_source)
    val servingPci = serving?.channel("pci")
    val servingArfcn = serving?.channel("arfcn")
    val liveRecords = remember(records, cachedIds) { omitCachedRecords(records, cachedIds) { it.id } }
    val diag = remember(liveRecords, servingPci, servingArfcn, rat) {
        directNeighborReadings(rat, liveRecords, servingPci, servingArfcn)
    }
    val android = remember(androidNr, androidLte, rat, androidSource) {
        if (rat == "NR") androidNr.filter { it.pci in 0..1007 && it.narfcn in 1..3_279_165 }.flatMap {
            val ssb = NeighborReading("NR", it.narfcn, it.pci,
                it.ssRsrp.reading(), it.ssRsrq.reading(), it.ssSinr.reading(), androidSource, NrMeasurementReference.Ssb.label)
            val csi = it.csiSinr.reading()?.let { sinr ->
                NeighborReading("NR", it.narfcn, it.pci, null, null, sinr,
                    androidSource, NrMeasurementReference.CsiRs.label, sinrOnly = true)
            }
            listOfNotNull(ssb, csi)
        } else androidLte.filter { it.pci in 0..503 && it.earfcn in 0..262_143 }.map {
            NeighborReading("LTE", it.earfcn, it.pci,
                it.rsrp.reading(), it.rsrq.reading(), it.sinr.reading(), androidSource)
        }
    }
    val now = diagnosticNow()
    // DIAG readings are newest-first. Only redo the merge when an input changes or a reading expires.
    val expiredThrough = diag.firstOrNull { it.receivedAt > 0 && now - it.receivedAt > NEIGHBOR_FRESH_MS }?.receivedAt
    val neighbors = remember(diag, android, expiredThrough, cellChangedAt) {
        neighborSnapshot(diag + android, now, cellChangedAt)
    }
    val nrServing = remember(nrCarriers) {
        nrCarriers.filterNot { it.lastObservation() }.mapTo(mutableSetOf()) { it.identity() }
    }
    val ordered = remember(neighbors.rows, rat, servingPci, servingArfcn, lteSecondaries, nrServing) {
        neighbors.rows.filterNot {
            it.sinrOnly || (it.pci == servingPci && it.channel == servingArfcn) ||
                (rat == "LTE" && (it.channel to it.pci) in lteSecondaries) ||
                (rat == "NR" && NrCarrier.Identity(it.pci, it.channel) in nrServing)
        }.sortedWith(compareByDescending<NeighborReading> { it.rsrp?.value ?: Double.NEGATIVE_INFINITY }
            .thenBy { it.channel }.thenBy { it.pci })
    }
    val keys = remember(ordered) { ordered.map { it.matchKey }.toSet() }
    val matches = rememberNeighborMatches(keys, isSignalTab)
    val status = if (ordered.isNotEmpty()) null else when (neighbors.freshness) {
        NeighborFreshness.EXPIRED -> stringResource(R.string.diag_neighbor_expired)
        NeighborFreshness.CELL_CHANGED -> stringResource(R.string.diag_neighbor_cell_changed)
        NeighborFreshness.CURRENT, NeighborFreshness.EMPTY -> null
    }
    NeighborMeasurementsCard(rat, ordered, status) { matches[it.matchKey] }
}

@Composable
internal fun NeighborMeasurementsCard(
    rat: String,
    ordered: List<NeighborReading>,
    status: String? = null,
    matchFor: (NeighborReading) -> NeighborMatch? = { null },
) {
    val tokens = LocalUiTokens.current
    val palettes = rememberSignalBarColors(if (rat == "NR") CellularProtocol.NR else CellularProtocol.LTE)
    val valueLine = MaterialTheme.typography.labelMedium.lineHeight
    val detailLine = MaterialTheme.typography.labelSmall.lineHeight
    // Keep the fixed row height aligned with its vertical padding, metric gap, and the style's signal bar.
    val rowHeight = with(LocalDensity.current) { valueLine.toDp() } + tokens.rowPadding + tokens.signalBarHeight + 2.dp
    val detailHeight = with(LocalDensity.current) { detailLine.toDp() } + 2.dp
    val visibleRows = tokens.neighborVisibleRows
    SignalSectionCard {
        Text(status?.takeIf { ordered.isEmpty() } ?: stringResource(R.string.diag_neighbor_count, ordered.size),
            style = MaterialTheme.typography.titleSmall.copy(fontSize = tokens.titleSize, letterSpacing = 0.sp),
            modifier = Modifier.semantics { heading() })
        if (ordered.isNotEmpty()) {
            val showBeam = rat == "NR"
            fun heightOf(neighbor: NeighborReading) =
                rowHeight + if (matchFor(neighbor) != null) detailHeight else 0.dp
            val tableHeight = ordered.take(visibleRows).fold(0.dp) { height, neighbor -> height + heightOf(neighbor) }
            Column {
                NeighborColumns(rat, showBeam)
                SignalTableDivider()
                /* Only a few rows fit in the fixed-height window, but the 0xB97F
                 * decode can report dozens of cells; composing them all (each
                 * with auto-sized text) made every 400 ms publish re-layout the
                 * whole table. A bounded lazy list composes just the visible rows. */
                LazyColumn(
                    Modifier.fillMaxWidth().height(tableHeight),
                    userScrollEnabled = ordered.size > visibleRows,
                ) {
                    items(ordered.size, key = { index -> ordered[index].matchKey.lazyListKey }) { index ->
                        val neighbor = ordered[index]
                        Box(Modifier.fillMaxWidth().height(heightOf(neighbor))) {
                            NeighborMeasurement(neighbor, matchFor(neighbor), palettes, showBeam)
                            if (index + 1 < ordered.size) {
                                StyledDivider(Modifier.align(Alignment.BottomCenter))
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * 0xB96D v3.5 measurement candidates: cells the modem says it will measure.
 * Only identity is decoded (SSB ARFCN and PCI), the list includes the serving
 * carriers, and it carries no measurement, so it is shown apart from the
 * measured neighbours and labelled as a candidate list.
 */
@Composable
private fun MeasurementCandidates(records: List<DiagRecord>) {
    val now = diagnosticNow()
    val rows = records
        .filter { now - it.receivedAt in 0..NEIGHBOR_FRESH_MS }
        .mapNotNull { record ->
            val arfcn = record.data.optInt("arfcn", -1)
            val pci = record.data.optInt("pci", -1)
            if (arfcn in 1..3_279_165 && pci in 0..1007) arfcn to pci else null
        }
        .distinct()
        .sortedBy { it.first }
    if (rows.isEmpty()) return
    val textStyle = MaterialTheme.typography.labelSmall.copy(letterSpacing = 0.sp)
    CollapsibleSection(SignalSection.CANDIDATES, stringResource(R.string.diag_probe_candidate_title, rows.size),
        summary = rows.take(3).joinToString(" · ") { "${it.second}@${it.first}" }) {
        for ((arfcn, pci) in rows) {
            Row(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                Text("PCI $pci", Modifier.weight(0.3f), style = textStyle)
                Text(
                    "ARFCN $arfcn · SSB " +
                        String.format(Locale.ROOT, "%.3f", CellularUtils.narfcnToFrequencyMhz(arfcn)) + " MHz",
                    Modifier.weight(0.7f), style = textStyle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun NeighborColumns(rat: String, showBeam: Boolean) {
    val tokens = LocalUiTokens.current
    val labels = listOf("PCI", if (rat == "NR") "ARFCN" else "EARFCN",
        if (tokens.unitsInHeader) "RSRP dBm" else "RSRP\ndBm", if (tokens.unitsInHeader) "RSRQ dB" else "RSRQ\ndB")
    val textStyle = MaterialTheme.typography.labelSmall.copy(fontSize = tokens.labelSize, letterSpacing = 0.sp)
    Row(Modifier.fillMaxWidth().padding(horizontal = tokens.cardPadding / 2f, vertical = tokens.rowPadding / 2f),
        horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
        if (showBeam) Text("Beam", Modifier.weight(neighborBeamWeight), style = textStyle,
            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        for ((index, label) in labels.withIndex()) {
            Text(label, Modifier.weight(neighborColumnWeights[index]), style = textStyle,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2)
        }
    }
}

private val neighborColumnWeights = listOf(0.7f, 1.1f, 1.2f, 1.2f)
private const val neighborBeamWeight = 0.85f

@Composable
private fun NeighborMeasurement(
    neighbor: NeighborReading, match: NeighborMatch?, palettes: List<SignalBarColors>, showBeam: Boolean,
) {
    val tokens = LocalUiTokens.current
    val colors = MaterialTheme.colorScheme
    val valueStyle = MaterialTheme.typography.labelMedium.copy(
        fontSize = tokens.valueSize,
        fontFeatureSettings = "tnum",
        // Only the all-number neighbour columns may use monospace; mixed text keeps the UI font.
        fontFamily = if (tokens.monospaceTableNumbers) FontFamily.Monospace else null,
        fontWeight = if (tokens.boldValues) FontWeight.SemiBold else null,
        letterSpacing = 0.sp,
    )
    Column(Modifier.fillMaxWidth().padding(horizontal = tokens.cardPadding / 2f, vertical = tokens.rowPadding / 2f),
        verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            if (showBeam) Text(neighbor.beam?.toString().signalDisplayValue(), Modifier.weight(neighborBeamWeight),
                style = valueStyle, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(neighbor.pci.toString(), Modifier.weight(neighborColumnWeights[0]),
                style = valueStyle, color = colors.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(neighbor.channel.toString(), Modifier.weight(neighborColumnWeights[1]),
                style = valueStyle, maxLines = 1, overflow = TextOverflow.Ellipsis)
            listOf(neighbor.rsrp, neighbor.rsrq).forEachIndexed { index, reading ->
                Column(Modifier.weight(neighborColumnWeights[index + 2]), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(reading?.text.signalDisplayValue(), style = valueStyle, maxLines = 1,
                        overflow = TextOverflow.Ellipsis)
                    ColoredSignalBar(reading?.value, palettes[index], Modifier.fillMaxWidth())
                }
            }
        }
        if (match != null) {
            Text("${match.name} · ${stringResource(R.string.diag_neighbor_distance, match.distanceMeters)}",
                style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 0.sp), color = colors.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun rememberNeighborMatches(keys: Set<NeighborKey>, active: Boolean): Map<NeighborKey, NeighborMatch> {
    val context = LocalContext.current.applicationContext
    var fix by remember { mutableStateOf<Location?>(null) }
    val hasKeys = keys.isNotEmpty()
    LifecycleResumeEffect(active, hasKeys) {
        val manager = context.getSystemService(LocationManager::class.java)
        val listener = LocationListener { candidate ->
            if (candidate.isRecent() && candidate.hasAccuracy() && candidate.accuracy <= 100f) {
                val previous = fix
                if (previous == null || candidate.elapsedRealtimeNanos > previous.elapsedRealtimeNanos &&
                    (candidate.accuracy <= previous.accuracy * 2 || !previous.isRecent())
                ) fix = candidate
            }
        }
        if (active && hasKeys && manager != null &&
            context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        ) {
            for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.FUSED_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
                runCatching {
                    manager.getLastKnownLocation(provider)?.let(listener::onLocationChanged)
                    manager.requestLocationUpdates(provider, 5_000L, 0f, listener, context.mainLooper)
                }
            }
        }
        onPauseOrDispose {
            runCatching { manager?.removeUpdates(listener) }
            fix = null
        }
    }

    val location = fix?.takeIf { it.isRecent() }
    val matchState by produceState(emptyMap<NeighborKey, NeighborMatch>(), location, keys) {
        if (location == null || keys.isEmpty()) {
            value = emptyMap()
            return@produceState
        }
        value = withContext(Dispatchers.IO) {
            val database = EngineeringParamDbHelper.getInstance(context)
            buildMap {
                val distance = FloatArray(1)
                for (key in keys) {
                    val param = runCatching {
                        database.matchMeasuredNeighbor(location.latitude, location.longitude, key.rat == "NR", key.pci, key.channel)
                    }.getOrNull() ?: continue
                    val name = param.cellName.orEmpty().ifBlank { param.siteName.orEmpty() }
                    if (name.isBlank()) continue
                    Location.distanceBetween(location.latitude, location.longitude, param.lat, param.lon, distance)
                    put(key, NeighborMatch(name, distance[0].toInt()))
                }
            }
        }
    }
    return if (location == null) emptyMap() else matchState
}

private fun Int.reading() = takeUnless { it == UNSET_VALUE }?.let { NeighborMetric(it.toString(), it.toDouble()) }
private fun JSONObject.channel(key: String) = optInt(key, -1).takeIf { it >= 0 }

private fun JSONObject.objects(key: String): List<JSONObject> {
    val array = optJSONArray(key) ?: return emptyList()
    return (0 until array.length()).mapNotNull(array::optJSONObject)
}

private fun JSONObject.neighborMetric(key: String, rat: String, singleReading: Boolean = false): NeighborMetric? {
    val code = optInt(key, -1)
    val nr = rat == "NR"
    val (edge, step, max) = when (key) {
        "rsrp_index" -> if (nr) Triple(-156.0, 1.0, 126) else Triple(-140.0, 1.0, 97)
        "rsrq_index" -> if (nr) Triple(-43.0, 0.5, 127) else Triple(-19.5, 0.5, 34)
        "sinr_index", "ssb_beam_sinr_index", "csi_beam_sinr_index" -> Triple(-23.0, 0.5, 127)
        else -> return null
    }
    if (code !in 0..max) return null
    fun format(value: Double) = String.format(Locale.ROOT, if (value % 1.0 == 0.0) "%.0f" else "%.1f", value)
    val lower = edge + step * (code - 1)
    val representative = when (key) {
        "rsrq_index" -> (code - if (nr && singleReading) 85 else if (nr) 87 else 40) / 2.0
        "sinr_index", "ssb_beam_sinr_index", "csi_beam_sinr_index" ->
            if (nr && singleReading) (code - 45) / 2.0 else edge + step * code
        else -> edge + step * code
    }
    val text = when {
        code == 0 -> "<${format(edge)}"
        code == max -> "≥${format(lower)}"
        singleReading -> format(representative)
        else -> "[${format(lower)}, ${format(lower + step)})"
    }
    return NeighborMetric(text, representative)
}

/** L3 quantization bins, per TS 38.133 / 36.133. */
internal fun JSONObject.reportedQuantity(key: String, rat: String, singleReading: Boolean = false): String? =
    neighborMetric(key, rat, singleReading = singleReading)
        ?.let { "${it.text} ${if (key == "rsrp_index") "dBm" else "dB"}" }
