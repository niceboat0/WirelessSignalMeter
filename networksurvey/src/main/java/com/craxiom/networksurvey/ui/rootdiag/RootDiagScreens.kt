package com.craxiom.networksurvey.ui.rootdiag

import android.content.SharedPreferences
import android.text.format.DateFormat
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.width
import androidx.compose.ui.text.style.TextAlign
import com.craxiom.networksurvey.ui.common.StyledDivider
import com.craxiom.networksurvey.ui.theme.LocalUiTokens
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.craxiom.networksurvey.ui.common.collectAsStateWhenVisible
import android.widget.Toast
import com.craxiom.networksurvey.R
import com.craxiom.networksurvey.services.TaskReplayCursor
import com.craxiom.networksurvey.ui.common.AppDialog
import com.craxiom.networksurvey.ui.common.AppMenu
import com.craxiom.networksurvey.ui.common.AppMenuItem
import androidx.compose.ui.state.ToggleableState
import top.yukonga.miuix.kmp.basic.Checkbox
import com.craxiom.networksurvey.ui.dashboard.DashboardCardDefaults
import com.craxiom.networksurvey.ui.main.appbar.AppBarAction
import com.craxiom.networksurvey.ui.main.appbar.TitleBar
import com.craxiom.networksurvey.ui.util.copyTextToClipboard
import com.craxiom.networksurvey.util.CellularUtils
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.Scaffold

internal data class DiagField(val label: String, val value: String)

private val recordNames = mapOf(
    "lte_cell" to "LTE",
    "nr_cell" to "NR",
    "lte_meas" to "LTE ML1",
    "nr_meas" to "NR ML1",
    "nr_mib" to "NR MIB",
    "nr_snr" to "NR SINR",
    "nr_cfg" to "NR RRC",
    "nas" to "NAS",
    "rrc" to "RRC",
    "nr_pdsch" to "PDSCH",
    "nr_dl_sched" to "PDSCH",
    "nr_ul_sched" to "PUSCH",
    "nr_ul_pwr" to "UL Tx Power",
    "nr_csf" to "CSI",
    "nas_mm" to "NAS · MM",
    "nas_release" to "NAS · Session release",
    "nas_pdu" to "NAS · PDU / PDN",
    "nas_qos" to "NAS · QoS",
    "ims_state" to "IMS",
    "ims_call" to "IMS Call",
    "ims_reg" to "IMS Registration",
    "ims_reg_log" to "IMS Registration",
    "ims_session" to "IMS Session",
    "ims_media" to "RTP / RTCP",
    "sip" to "IMS SIP",
    "nr_rach" to "NR RACH",
    "lte_rach" to "LTE RACH",
)

private val fieldLabels = mapOf(
    "sim" to "SIM",
    "rat" to "RAT", "pci" to "Physical Cell ID", "arfcn" to "ARFCN", "earfcn" to "EARFCN",
    "ul_earfcn" to "UL EARFCN", "ul_arfcn" to "UL ARFCN", "band" to "Band",
    "freq_mhz" to "Frequency", "ssb_arfcn" to "SSB ARFCN", "dl_arfcn" to "DL ARFCN",
    "dl_pointa" to "DL Point A", "ul_pointa" to "UL Point A", "ssb" to "SSB Beam Index",
    "scs_khz" to "SCS", "rsrp" to "RSRP", "rsrq" to "RSRQ", "sinr" to "SINR",
    "rsrp_rx0" to "RSRP Rx0", "rsrp_rx1" to "RSRP Rx1", "rssi" to "RSSI",
    "rsrq_rx0" to "RSRQ Rx0", "rsrq_rx1" to "RSRQ Rx1",
    "rsrp_filt" to "Filtered RSRP", "rsrq_filt" to "Filtered RSRQ",
    "sinr_rx0" to "SINR Rx0", "sinr_rx1" to "SINR Rx1", "ta" to "TA", "cqi" to "CQI",
    "state" to "State", "tac" to "TAC", "cid" to "Cell Identity", "nci" to "NCI", "nci_hex" to "NCI (hex)",
    "mcc" to "MCC", "mnc" to "MNC", "mnc_digits" to "MNC Digits",
    "bw_mhz" to "Bandwidth", "dl_bw_mhz" to "DL Bandwidth", "ul_bw_mhz" to "UL Bandwidth",
    "tx_antennas" to "Tx Antennas",
    "dl_bw_prb" to "DL Bandwidth (PRB)", "ul_bw_prb" to "UL Bandwidth (PRB)",
    "cc" to "CC", "nrb" to "RBs", "max_layers" to "Max Layers", "layers_avg" to "Layers Avg",
    "rb_avg" to "RBs Avg", "mcs_avg" to "MCS Avg", "mcs_max" to "MCS Max", "mcs_mode" to "MCS Mode",
    "rank" to "Rank", "cqi_min" to "CQI Min", "cqi_max" to "CQI Max", "cqi_avg" to "CQI Avg",
    "mod" to "Modulation", "mod_hist" to "Modulation Counts", "tx_mode" to "Tx Mode",
    "bler_pct" to "BLER", "phy_mbps" to "PHY Throughput", "ul_mbps" to "UL Throughput",
    "mbps" to "Throughput", "pathloss_db" to "Pathloss", "pusch_dbm" to "PUSCH Tx Power",
    "pucch_dbm" to "PUCCH Tx Power", "prach_n" to "PRACH Count",
    "ambr_dl_mbps" to "DL Session-AMBR", "ambr_ul_mbps" to "UL Session-AMBR",
    "threshold_key" to "Rule", "threshold" to "Threshold", "unit" to "Unit",
    "value" to "Observed Value", "period_start_ms" to "Period Start (elapsed ms)",
    "period_end_ms" to "Period End (elapsed ms)", "duration_ms" to "Duration (ms)",
    "sample_count" to "Samples", "end_basis" to "End Basis", "non_claim_general" to "General Non-claim",
    "dnn" to "DNN", "apn" to "APN", "qci" to "QCI", "5qi" to "5QI", "qfi" to "QFI",
    "ch" to "Channel", "msg" to "Message", "dir" to "Direction", "len" to "Length (bytes)",
    "psi" to "PDU session ID", "ebi" to "EPS bearer ID", "linked_ebi" to "Linked bearer ID",
    "release" to "Release kind", "reject" to "Reject kind",
    "pti" to "Procedure transaction ID", "ngksi" to "ngKSI", "ksi" to "KSI",
    "registration_type" to "Registration type", "registration_result" to "Registration result",
    "attach_type" to "Attach type", "attach_result" to "Attach result",
    "nas_security_header" to "NAS security header type",
    "sib_count" to "SIB count", "first_sib" to "First SIB",
    "ue_capability_containers" to "UE capability RAT containers",
    "requested_reports" to "Requested reports", "included_reports" to "Included reports",
    "rrc_transaction_id" to "RRC transaction ID", "wait_time_s" to "Wait time (s)",
    "cipher_algorithm" to "Ciphering algorithm", "integrity_algorithm" to "Integrity algorithm",
    "sfn_subframe" to "SFN/subframe (packed)", "reg" to "Registration", "reg_expires" to "Registration expiry (s)",
    "ims_pdn" to "IMS data session", "call" to "Call state", "why" to "Last event",
    "ver" to "Packet version", "rrc_release" to "RRC release", "status" to "Response Code", "dt_ms" to "Interval (ms)",
    "access" to "Access Network", "codec" to "Codec", "cause" to "Cause", "src" to "Log Code",
    "from_pci" to "Source PCI", "to_pci" to "Target PCI",
    "from_arfcn" to "Source ARFCN", "to_arfcn" to "Target ARFCN",
    "task_id" to "Task ID", "received_time_ms" to "Received time (ms)",
    "received_elapsed_ms" to "Received monotonic time (ms)", "clock_id" to "Clock domain",
    "sinr_rx2" to "SINR Rx2", "sinr_rx3" to "SINR Rx3",
    "retx_pct" to "Retransmission", "crc_fail" to "CRC failures",
    "meas_event" to "Measurement event", "quantity" to "Quantity",
    "threshold_raw" to "Threshold (raw)", "threshold_dbm" to "Threshold", "threshold_db" to "Threshold",
    "hysteresis_db" to "Hysteresis", "ttt_ms" to "Time to trigger (ms)", "offset_db" to "Offset",
    "meas_event" to "Measurement event", "quantity" to "Quantity",
    "threshold_raw" to "Threshold (raw)", "threshold_dbm" to "Threshold", "threshold_db" to "Threshold",
    "hysteresis_db" to "Hysteresis", "ttt_ms" to "Time to trigger (ms)", "offset_db" to "Offset",
    "meas_id" to "Measurement ID", "report_id" to "Report config ID", "object_id" to "Measurement object ID",
    "object_earfcn" to "Object EARFCN", "object_arfcn" to "Object ARFCN",
    "report" to "Trigger", "best_pci" to "Best neighbor PCI", "best_delta_db" to "Best neighbor lead (dB)",
    "link_basis" to "Link basis",
    "triggered_by" to "Triggered by", "target_pci" to "Target PCI",
    "sib_mask" to "SIBs", "q_hyst_db" to "q-Hyst", "priority" to "Reselection priority",
    "t_reselect_s" to "t-Reselection (s)", "s_intra_search_db" to "s-IntraSearch",
    "thresh_serving_low_db" to "threshServingLow", "thresh_x_high_db" to "threshX-High",
    "thresh_x_low_db" to "threshX-Low",
)

private fun valueOf(key: String, value: Any): String = when {
    key == "link_basis" && value == "config_not_seen" ->
        "config not seen in this collector session (sent before the start or a restart)"
    key == "link_basis" && value == "report_type_unnamed" ->
        "the linked report config has no captured event name"
    key.endsWith("_dbm") || key in setOf("rsrp", "rsrp_rx0", "rsrp_rx1", "rssi", "rsrp_filt") -> "$value dBm"
    key.endsWith("_db") || key in setOf("rsrq", "sinr", "rsrq_filt", "rsrq_rx0", "rsrq_rx1", "sinr_rx0", "sinr_rx1", "sinr_rx2", "sinr_rx3") -> "$value dB"
    key.endsWith("_mhz") -> "$value MHz"
    key.endsWith("_khz") -> "$value kHz"
    key.endsWith("mbps") -> "$value Mbps"
    key.endsWith("_pct") -> "$value%"
    else -> value.toString()
}

internal val nasNames = mapOf(
    "5GMM 0x41" to "Registration Request", "5GMM 0x42" to "Registration Accept",
    "5GMM 0x43" to "Registration Complete", "5GMM 0x44" to "Registration Reject",
    "5GMM 0x4C" to "Service Request", "5GMM 0x4E" to "Service Accept",
    "5GMM 0x56" to "Authentication Request", "5GMM 0x57" to "Authentication Response",
    "5GMM 0x59" to "Authentication Failure", "5GMM 0x4D" to "Service Reject",
    "5GMM 0x5F" to "Security Mode Reject", "5GMM 0x64" to "5GMM Status",
    "5GMM 0x5B" to "Identity Request", "5GMM 0x5C" to "Identity Response",
    "5GMM 0x54" to "Configuration Update Command", "5GMM 0x55" to "Configuration Update Complete",
    "5GMM 0x5D" to "Security Mode Command", "5GMM 0x5E" to "Security Mode Complete",
    "5GMM 0x67" to "UL NAS Transport", "5GMM 0x68" to "DL NAS Transport",
    "5GSM 0xC1" to "PDU Session Establishment Request", "5GSM 0xC2" to "PDU Session Establishment Accept",
    "5GSM 0xCB" to "PDU Session Modification Command", "5GSM 0xD3" to "PDU Session Release Command",
    "EMM 0x41" to "Attach Request", "EMM 0x42" to "Attach Accept", "EMM 0x43" to "Attach Complete",
    "ESM 0xC1" to "Activate Default EPS Bearer Request", "ESM 0xC5" to "Activate Dedicated EPS Bearer Request",
    "ESM 0xCD" to "Deactivate EPS Bearer Request",
)

/**
 * [unknownEvent] fills a measurement report whose trigger was not captured; screens pass the
 * localized `diag_event_unknown`, background code a neutral "?".
 */
internal fun DiagRecord.title(unknownEvent: String = "?"): String = when {
    /* L3 measurement events in the drive-test vocabulary (walktour's
       "NR EVENT A3"): a fired report names its trigger, a config names
       the event it arms. */
    type == "event" && data.optString("event") == "meas_config" ->
        MeasEventName.name(data.optString("meas_event")) ?: "MeasConfig"
    type == "event" && data.optString("event") == "mr_trigger" -> {
        val eventName = MeasEventName.name(data.optString("report"))
        val measId = data.optInt("meas_id", -1)
        eventName ?: when {
            measId > 0 -> "MR $measId · $unknownEvent"
            else -> "MR · $unknownEvent"
        }
    }
    else -> data.optString("display_msg").ifBlank {
        data.optString("msg").let { nasNames[it] ?: it }
    }.ifBlank {
        data.optString("event").ifBlank {
            data.optString("method").ifBlank {
                if (type == "sip") {
                    val status = data.optInt("status", -1)
                    val reason = data.optString("reason")
                    when {
                        status >= 0 && reason.isNotBlank() -> "SIP $status $reason"
                        status >= 0 -> "SIP $status"
                        else -> recordNames[type] ?: type
                    }
                } else if (type == "rrc" && data.optString("ch") !in setOf("", "?")) data.optString("ch")
                else recordNames[type] ?: type
            }
        }
    }
}

/**
 * The message as it went over the air, for the copy action (#56): RRC/NAS PDUs as
 * contiguous lowercase hex, and a modem SIP message as its full text. Null when the
 * collector did not capture the original bytes (logcat SIP, measurements, events).
 */
internal fun DiagRecord.rawStream(): String? {
    rawText?.let { return it }
    rawPdu?.let { return it.hex() }
    /* Every SIP source keeps its text in decoded_tree_private: 0x156E carries
       the modem text and the pcap record carries the packet text. */
    if (type == "sip") {
        return data.optString("decoded_tree_private").takeIf(String::isNotBlank)
    }
    return null
}

/** Localized words of the txt export; [from] reads them from resources. */
internal data class TranscriptLabels(
    val title: String,
    val count: String,
    val order: String,
    val privacy: String,
    val simSources: String,
    val simCount: String,
    val simUnknown: String,
    val separator: String,
    val raw: String,
    val decoded: String,
    val view: String,
    val unknownEvent: String,
    val masked: String,
    val unknownPaging: String,
    val noFields: String,
    val extension: String,
    val partial: String,
) {
    companion object {
        fun from(context: android.content.Context) = TranscriptLabels(
            title = context.getString(R.string.diag_export_header_title),
            count = context.getString(R.string.diag_export_header_count),
            order = context.getString(R.string.diag_export_header_order),
            privacy = context.getString(R.string.diag_export_header_privacy),
            simSources = context.getString(R.string.diag_export_header_sims),
            simCount = context.getString(R.string.diag_export_header_sim_count),
            simUnknown = context.getString(R.string.diag_export_sim_unknown),
            separator = context.getString(R.string.diag_export_list_separator),
            raw = context.getString(R.string.diag_export_raw),
            decoded = context.getString(R.string.diag_export_decoded),
            view = context.getString(R.string.diag_export_header_view),
            unknownEvent = context.getString(R.string.diag_event_unknown),
            masked = context.getString(R.string.diag_identity_masked),
            unknownPaging = context.getString(R.string.diag_paging_unsupported),
            noFields = context.getString(R.string.diag_no_decoded_fields),
            extension = context.getString(R.string.diag_paging_extension),
            partial = context.getString(R.string.diag_partial_decode),
        )
    }
}

/**
 * [view] describes the list the records came from (filter and search) when the export is the
 * current view rather than everything; null leaves the line out.
 */
internal fun buildSignalingTranscript(
    records: List<DiagRecord>,
    labels: TranscriptLabels,
    slot: Int? = null,
    view: String? = null,
): String {
    fun label(record: DiagRecord) = if (slot == null) record.exportSimLabel().ifBlank { labels.simUnknown } else "SIM$slot"
    val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT)
    val ordered = records.sortedWith(
        compareBy<DiagRecord> {
            it.time.takeIf { timestamp -> timestamp > 0 }
                ?: it.data.optLong("received_time_ms").takeIf { timestamp -> timestamp > 0 }
                ?: it.receivedAt
        }.thenBy { it.id },
    )
    return buildString {
        appendLine(labels.title)
        appendLine(String.format(Locale.ROOT, labels.count, ordered.size))
        appendLine(labels.order)
        appendLine(labels.privacy)
        if (view != null) appendLine(String.format(Locale.ROOT, labels.view, view))
        val simCounts = ordered.groupingBy { label(it) }.eachCount()
        appendLine(String.format(Locale.ROOT, labels.simSources, listOf("SIM1", "SIM2", labels.simUnknown)
            .mapNotNull { label -> simCounts[label]?.let { String.format(Locale.ROOT, labels.simCount, label, it) } }
            .joinToString(labels.separator).ifBlank { "—" }))
        for ((index, record) in ordered.withIndex()) {
            if (index > 0) appendLine()
            appendLine("*".repeat(80))
            val timestamp = record.time.takeIf { it > 0 }
                ?: record.data.optLong("received_time_ms").takeIf { it > 0 }
                ?: record.receivedAt
            appendLine("${timeFormat.format(Date(timestamp))}  ${record.title(labels.unknownEvent)}")
            appendLine(
                listOfNotNull(
                    "type=${record.type}",
                    "src=${record.source}".takeIf { record.source.isNotBlank() },
                    "dir=${record.direction}".takeIf { record.direction.isNotBlank() },
                    "rat=${record.data.optString("rat")}".takeIf { record.data.optString("rat").isNotBlank() },
                    "task=${record.taskId}".takeIf { record.taskId != null },
                ).joinToString("  "),
            )
            appendLine("SIM: ${label(record)}")
            // The list row's second line for RRC (#92); NAS and IMS have none.
            record.rrcExportInfo().takeIf(String::isNotBlank)?.let(::appendLine)
            val tree = record.selectedDecodedTree(showPrivateFields = true).trim().ifBlank {
                record.messageTree(
                    masked = labels.masked,
                    unknownPaging = labels.unknownPaging,
                    noFields = labels.noFields,
                    extension = labels.extension,
                    partial = labels.partial,
                    showPrivateFields = true,
                )
            }.ifBlank { labels.noFields }
            appendLine(labels.raw)
            appendLine(record.rawStream().orEmpty().ifBlank { "—" })
            appendLine(labels.decoded)
            appendLine(tree)
        }
        appendLine()
        appendLine("*".repeat(80))
    }
}

/** The RRC list row's info line, e.g. `DL-CCCH-Message  PCI 32  EARFCN 6200  23 B`. Blank for other types. */
internal fun DiagRecord.rrcExportInfo(): String {
    if (type != "rrc") return ""
    val rat = data.optString("rat")
    return buildList {
        channelLabel.takeIf(String::isNotBlank)?.let(::add)
        data.optInt("pci", -1).takeIf { it >= 0 }?.let { add("PCI $it") }
        data.optInt("arfcn", -1).takeIf { it >= 0 }?.let {
            val label = when (rat) {
                "NR" -> "NR-ARFCN"
                "LTE" -> "EARFCN"
                else -> "ARFCN"
            }
            add("$label $it")
        }
        data.optInt("reassembled_len", data.optInt("len", -1)).takeIf { it >= 0 }?.let { add("$it B") }
    }.joinToString("  ")
}

/** Source SIM from the collector's per-record DCI tag; untagged records stay blank (unknown) rather than guessed. */
internal fun DiagRecord.exportSimLabel(): String = when (data.diagSim()) {
    1 -> "SIM1"
    2 -> "SIM2"
    else -> ""
}

internal fun DiagRecord.selectedDecodedTree(showPrivateFields: Boolean): String =
    if (showPrivateFields) data.optString("decoded_tree_private").ifBlank { decodedTree }
    else decodedTree

internal fun DiagRecord.isEstimated(): Boolean = data.optInt("tentative") == 1 || data.optInt("guess") == 1


private val signalTechnicalFields = setOf(
    "type", "t", "src", "meas_src", "sinr_src", "ver", "guess", "layout",
    "tentative", "truncated", "mnc_digits", "msg_type", "subver", "idx", "bad_pkts", "psi", "ebi", "head", "raw", "call_id",
)

internal fun JSONObject?.fixedSignalFields(keys: List<String>): List<DiagField> =
    keys.filterNot { it in signalTechnicalFields || it.endsWith("_hex") }.map { key ->
        val value = this?.opt(key)
        val formatted = when {
            value is Number || value is Boolean -> valueOf(key, value)
            value is String && value.isNotBlank() && value != "?" && !value.startsWith("0x", ignoreCase = true) -> valueOf(key, value)
            else -> "—"
        }
        DiagField(fieldLabels[key] ?: key, formatted)
    }

private enum class Workbench { Signaling, Events }

private data class ReplayBrowseState(
    val records: List<DiagRecord> = emptyList(),
    val next: TaskReplayCursor? = null,
    val hasMore: Boolean = false,
    val loading: Boolean = false,
)

private val Workbench.replayCategory: String
    get() = if (this == Workbench.Signaling) "signaling" else "events"

@Composable
internal fun processEventTitle(key: String): String = stringResource(when (key) {
    "handover_request" -> R.string.diag_pe_handover_request
    "handover_in_progress" -> R.string.diag_pe_handover_in_progress
    "handover_success" -> R.string.diag_pe_handover_success
    "handover_failure" -> R.string.diag_pe_handover_failure
    "prach_request" -> R.string.diag_pe_prach_request
    "prach_in_progress" -> R.string.diag_pe_prach_in_progress
    "prach_success" -> R.string.diag_pe_prach_success
    "rrc_reestablishment_request" -> R.string.diag_pe_rrc_reestablishment_request
    "rrc_reestablishment_in_progress" -> R.string.diag_pe_rrc_reestablishment_in_progress
    "rrc_reestablishment_success" -> R.string.diag_pe_rrc_reestablishment_success
    "rrc_reestablishment_failure" -> R.string.diag_pe_rrc_reestablishment_failure
    "redirection_request" -> R.string.diag_pe_redirection_request
    "redirection_in_progress" -> R.string.diag_pe_redirection_in_progress
    "redirection_success" -> R.string.diag_pe_redirection_success
    "access_request" -> R.string.diag_pe_access_request
    "access_in_progress" -> R.string.diag_pe_access_in_progress
    "access_success" -> R.string.diag_pe_access_success
    "access_failure" -> R.string.diag_pe_access_failure
    "attach_request" -> R.string.diag_pe_attach_request
    "attach_in_progress" -> R.string.diag_pe_attach_in_progress
    "attach_success" -> R.string.diag_pe_attach_success
    "attach_failure" -> R.string.diag_pe_attach_failure
    "tau_request" -> R.string.diag_pe_tau_request
    "tau_success" -> R.string.diag_pe_tau_success
    "tau_complete" -> R.string.diag_pe_tau_complete
    "tau_failure" -> R.string.diag_pe_tau_failure
    "registration_request" -> R.string.diag_pe_registration_request
    "registration_accept" -> R.string.diag_pe_registration_accept
    "registration_complete" -> R.string.diag_pe_registration_complete
    "registration_failure" -> R.string.diag_pe_registration_failure
    "service_request" -> R.string.diag_pe_service_request
    "service_accept" -> R.string.diag_pe_service_accept
    "service_failure" -> R.string.diag_pe_service_failure
    "detach_request" -> R.string.diag_pe_detach_request
    "detach_accept" -> R.string.diag_pe_detach_accept
    "pdu_session_established" -> R.string.diag_pe_pdu_session_established
    "pdu_session_modified" -> R.string.diag_pe_pdu_session_modified
    "qos_flow_update" -> R.string.diag_pe_qos_flow_update
    "pdu_session_release" -> R.string.diag_pe_pdu_session_release
    "bearer_activation_request" -> R.string.diag_pe_bearer_activation_request
    "dedicated_bearer_request" -> R.string.diag_pe_dedicated_bearer_request
    "bearer_release" -> R.string.diag_pe_bearer_release
    "pdu_session_establishment_rejected" -> R.string.diag_pe_pdu_session_establishment_rejected
    "pdu_session_modification_rejected" -> R.string.diag_pe_pdu_session_modification_rejected
    "bearer_activation_rejected" -> R.string.diag_pe_bearer_activation_rejected
    "dedicated_bearer_rejected" -> R.string.diag_pe_dedicated_bearer_rejected
    "call_attempt" -> R.string.diag_pe_call_attempt
    "call_progress" -> R.string.diag_pe_call_progress
    "call_alerting" -> R.string.diag_pe_call_alerting
    "call_established" -> R.string.diag_pe_call_established
    "call_rejected" -> R.string.diag_pe_call_rejected
    "call_cancelled" -> R.string.diag_pe_call_cancelled
    "call_release" -> R.string.diag_pe_call_release
    "call_drop" -> R.string.diag_pe_call_drop
    "ims_register_request" -> R.string.diag_pe_ims_register_request
    "ims_register_challenge" -> R.string.diag_pe_ims_register_challenge
    "ims_register_success" -> R.string.diag_pe_ims_register_success
    "ims_register_failure" -> R.string.diag_pe_ims_register_failure
    "ims_deregister_request" -> R.string.diag_pe_ims_deregister_request
    "ims_deregister_success" -> R.string.diag_pe_ims_deregister_success
    else -> R.string.diag_pe_generic
})

@Composable
internal fun processPhaseLabel(phase: String): String = stringResource(when (phase) {
    "request" -> R.string.diag_phase_request
    "in_progress" -> R.string.diag_phase_in_progress
    "success" -> R.string.diag_phase_success
    "failure" -> R.string.diag_phase_failure
    "release" -> R.string.diag_phase_release
    "release_abnormal" -> R.string.diag_phase_release_abnormal
    "state" -> R.string.diag_phase_state
    "loss" -> R.string.diag_phase_loss
    "start" -> R.string.diag_phase_start
    "end" -> R.string.diag_phase_end
    else -> R.string.diag_pe_generic
})

/** Localized titles for threshold periods, keyed by `ThresholdRules`. */
@Composable
internal fun thresholdTitle(key: String): String = stringResource(when (key) {
    "nr_pdcp_dl_low" -> R.string.diag_th_nr_pdcp_dl_low
    "nr_weak_rsrp" -> R.string.diag_th_nr_weak_rsrp
    "lte_weak_rsrp" -> R.string.diag_th_lte_weak_rsrp
    "nr_pdsch_bler_high" -> R.string.diag_th_nr_pdsch_bler_high
    else -> R.string.diag_pe_generic
})

/** Localized titles for modem DIAG hardware events, keyed by `DiagEventSemantics`. */
@Composable
internal fun diagEventTitle(key: String): String = stringResource(when (key) {
    "cm_operational_mode" -> R.string.diag_de_cm_operational_mode
    "cm_system_mode" -> R.string.diag_de_cm_system_mode
    "cm_plmn_found" -> R.string.diag_de_cm_plmn_found
    "cm_service_confirmed" -> R.string.diag_de_cm_service_confirmed
    "cm_ds_operational_mode" -> R.string.diag_de_cm_ds_operational_mode
    "cm_ds_plmn_found" -> R.string.diag_de_cm_ds_plmn_found
    "cm_ds_service_confirmed" -> R.string.diag_de_cm_ds_service_confirmed
    "cm_ds_system_mode" -> R.string.diag_de_cm_ds_system_mode
    "lte_rrc_out_of_service" -> R.string.diag_de_lte_rrc_out_of_service
    "lte_rrc_radio_link_failure" -> R.string.diag_de_lte_rrc_radio_link_failure
    "lte_rrc_cell_resel_failure" -> R.string.diag_de_lte_rrc_cell_resel_failure
    "lte_rrc_ho_failure" -> R.string.diag_de_lte_rrc_ho_failure
    "lte_rrc_cell_resel_started" -> R.string.diag_de_lte_rrc_cell_resel_started
    "lte_rrc_irat_redir_from_eutran_start" -> R.string.diag_de_lte_rrc_irat_redir_from_eutran_start
    "lte_rrc_irat_redir_from_eutran_end" -> R.string.diag_de_lte_rrc_irat_redir_from_eutran_end
    "nr_rrc_ho_failure_v2" -> R.string.diag_de_nr_rrc_ho_failure_v2
    "nr_rrc_ho_failure_v3" -> R.string.diag_de_nr_rrc_ho_failure_v3
    "nr_rrc_scg_failure" -> R.string.diag_de_nr_rrc_scg_failure
    "nr_rrc_mcg_failure" -> R.string.diag_de_nr_rrc_mcg_failure
    "nr_rrc_irat_ho_from_nr_start" -> R.string.diag_de_nr_rrc_irat_ho_from_nr_start
    "nr_rrc_irat_ho_from_nr_failure" -> R.string.diag_de_nr_rrc_irat_ho_from_nr_failure
    "nr_rrc_irat_ho_from_nr_end" -> R.string.diag_de_nr_rrc_irat_ho_from_nr_end
    "nr_rrc_irat_redir_from_nr_start" -> R.string.diag_de_nr_rrc_irat_redir_from_nr_start
    "nr_rrc_irat_redir_from_nr_end" -> R.string.diag_de_nr_rrc_irat_redir_from_nr_end
    else -> R.string.diag_pe_generic
})

@Composable
private fun processNonClaim(key: String): String = stringResource(when (key) {
    "rrc_complete_is_not_handover_success" -> R.string.diag_nc_rrc_complete_is_not_handover_success
    "mobility_command_is_not_handover_success" -> R.string.diag_nc_mobility_command_is_not_handover_success
    "target_setup_may_be_redirect" -> R.string.diag_nc_target_setup_may_be_redirect
    "handover_success_is_one_procedure" -> R.string.diag_nc_handover_success_is_one_procedure
    "reestablishment_while_handover_open" -> R.string.diag_nc_reestablishment_while_handover_open
    "reestablishment_handover_failure" -> R.string.diag_nc_reestablishment_handover_failure
    "reestablishment_request_is_not_rlf_cause" -> R.string.diag_nc_reestablishment_request_is_not_rlf_cause
    "reestablishment_response_is_not_success" -> R.string.diag_nc_reestablishment_response_is_not_success
    "reestablishment_complete_is_not_rlf_cause" -> R.string.diag_nc_reestablishment_complete_is_not_rlf_cause
    "redirection_release_is_not_target_access" -> R.string.diag_nc_redirection_release_is_not_target_access
    "observed_bearer_change_is_not_session_kpi" -> R.string.diag_nc_observed_bearer_change_is_not_session_kpi
    "msg2_is_not_contention_resolution" -> R.string.diag_nc_msg2_is_not_contention_resolution
    "missing_ta_is_not_prach_failure" -> R.string.diag_nc_missing_ta_is_not_prach_failure
    "setup_is_not_access_success" -> R.string.diag_nc_setup_is_not_access_success
    "setup_not_in_trace" -> R.string.diag_nc_setup_not_in_trace
    "attach_accept_is_not_attach_success" -> R.string.diag_nc_attach_accept_is_not_attach_success
    "tau_complete_not_required" -> R.string.diag_nc_tau_complete_not_required
    "registration_accept_is_not_ue_complete" -> R.string.diag_nc_registration_accept_is_not_ue_complete
    "result_without_request" -> R.string.diag_nc_result_without_request
    "bye_abnormal_is_heuristic" -> R.string.diag_nc_bye_abnormal_is_heuristic
    "not_a_success_rate" -> R.string.diag_nc_not_a_success_rate
    "reject_is_a_single_result" -> R.string.diag_nc_reject_is_a_single_result
    "abnormal_release_is_not_a_drop" -> R.string.diag_nc_abnormal_release_is_not_a_drop
    DiagEventSemantics.NC_MODEM_REPORT -> R.string.diag_nc_diag_event_is_modem_report
    DiagEventSemantics.NC_END_IS_NOT_SUCCESS -> R.string.diag_nc_diag_event_end_is_not_success
    DiagEventSemantics.NC_OOS_IS_MODEM_STATE -> R.string.diag_nc_oos_is_modem_state
    DiagEventSemantics.NC_SCG_IS_NOT_RRC_DROP -> R.string.diag_nc_scg_failure_is_not_rrc_drop
    DiagEventSemantics.NC_LINK_IS_TEMPORAL -> R.string.diag_nc_diag_event_rrc_link_is_temporal
    "threshold_reported_samples_only" -> R.string.diag_nc_threshold_reported_samples_only
    "low_throughput_may_be_idle" -> R.string.diag_nc_low_throughput_may_be_idle
    "weak_rsrp_is_serving_report" -> R.string.diag_nc_weak_rsrp_is_serving_report
    "high_bler_pdsch_cc0" -> R.string.diag_nc_high_bler_pdsch_cc0
    else -> R.string.diag_nc_not_a_success_rate
})

internal enum class SignalingProtocol(val label: Int) {
    Rrc(R.string.diag_filter_rrc), Nas(R.string.diag_filter_nas), Ims(R.string.diag_filter_ims),
    Event(R.string.diag_filter_event),
}

internal val DiagRecord.protocol: SignalingProtocol
    get() = when (type) {
        "rrc" -> SignalingProtocol.Rrc
        "nas", "nas_pdu", "nas_qos", "nas_mm", "nas_release" -> SignalingProtocol.Nas
        "sip", "ims_call", "ims_reg", "ims_session", "ims_reg_log", "ims_state" -> SignalingProtocol.Ims
        else -> SignalingProtocol.Event
    }

internal val DiagRecord.isUnknownRrc: Boolean
    get() = type == "rrc" && data.optBoolean("decode_incomplete") &&
        data.optString("ch").let { it == "?" || it.startsWith("pdu", ignoreCase = true) }

internal val DiagRecord.isUnknownMrEvent: Boolean
    get() = type == "event" && data.optString("event") == "mr_trigger" &&
        MeasEventName.name(data.optString("report")) == null

internal val DiagRecord.isPacket: Boolean get() = type == "rrc" || type == "nas" || type == "nas_pdu" || type == "sip"
private val DiagRecord.isTimelineEvent: Boolean
    get() = protocol == SignalingProtocol.Event || data.optBoolean("timeline_event")

internal val DiagRecord.isSignalingMessage: Boolean
    get() = type in setOf("rrc", "nas", "nas_pdu", "nas_qos", "nas_mm", "sip", "ims_session", "ims_reg_log")

internal val DiagRecord.isWorkbenchEvent: Boolean
    get() = type == "process_event" || type == "event" || type == "cell_change" || type == "nas_release" ||
        type == "ims_call" || type == "ims_reg" || type == "ims_state" || type == "threshold_period"

/** A modem DIAG hardware event, as opposed to an RRC-derived `type="event"` record. */
internal val DiagRecord.isDiagHardwareEvent: Boolean
    get() = type == "event" &&
        DiagEventSemantics.isHardwareEvent(data.optString("src"), data.optInt("event_id", -1))

internal fun DiagRecord.linkedMessages(records: List<DiagRecord>): List<DiagRecord> {
    val ids = data.optJSONArray("message_ids") ?: return emptyList()
    return (0 until ids.length()).mapNotNull { index ->
        val id = ids.optLong(index, -1)
        records.firstOrNull { it.id == id }
    }
}

internal val DiagRecord.direction: String
    get() = data.optString("dir").ifBlank {
        val channel = data.optString("ch")
        when {
            channel.startsWith("UL-") || channel == "RRCReconfigurationComplete(container)" -> "UL"
            channel.startsWith("DL-") || channel.startsWith("BCCH") || channel.startsWith("PCCH") ||
                channel == "MCCH" || channel == "RRCReconfiguration(container)" -> "DL"
            else -> ""
        }
    }

internal val DiagRecord.directionArrow: String get() = when (direction) {
    "UL" -> "↑"
    "DL" -> "↓"
    else -> direction
}

internal val DiagRecord.channelLabel: String get() = data.optString("ch").let { channel ->
    when (channel) {
        "", "?" -> ""
        else -> if (type == "rrc" && !channel.contains('(') && !channel.startsWith("pdu", ignoreCase = true)) {
            "$channel-Message"
        } else channel
    }
}

@Composable
private fun DiagRecord.signalingHeading(protocol: String): String =
    signalingColumns(protocol).filter(String::isNotBlank).joinToString("  ")

/** Time, RAT, direction arrow and message name: the four columns of the one-line signalling table. */
@Composable
internal fun DiagRecord.signalingColumns(protocol: String): List<String> =
    listOf(formatTime(time), data.optString("rat").ifBlank { protocol }, directionArrow,
        when (type) {
            "cell_change" -> stringResource(R.string.diag_event_cell_change)
            "process_event" -> processEventTitle(data.optString("title_key"))
            "threshold_period" -> thresholdTitle(data.optString("title_key"))
            else -> {
                val key = DiagEventSemantics.effectiveTitleKey(
                    data.optString("title_key"), data.optInt("event_id", -1))
                if (isDiagHardwareEvent && key.isNotBlank()) diagEventTitle(key)
                else title().replaceFirstChar { it.uppercase() }
            }
        })

@Composable
internal fun DiagRecord.signalingInfo(protocol: String): String {
    val phaseLabel = if (type == "process_event") processPhaseLabel(data.optString("phase")) else ""
    return buildList {
    if (type == "process_event") {
        add(phaseLabel)
        data.optString("evidence").takeIf { it.isNotBlank() }?.let { add(it) }
        data.optString("detail").takeIf { it == "MO" || it == "MT" }?.let { add(it) }
        return@buildList
    }
    if (isDiagHardwareEvent) {
        add(processPhaseLabel(DiagEventSemantics.effectivePhase(
            data.optString("phase"), data.optInt("event_id", -1))))
        data.optString("evidence").takeIf { it.isNotBlank() }?.let { add(it) }
        if (data.optString("association_basis") == "time_window") {
            add(stringResource(R.string.diag_event_link_temporal))
        }
        return@buildList
    }
    if (type == "threshold_period") {
        add(processPhaseLabel(data.optString("phase")))
        val threshold = data.optDouble("threshold", Double.NaN)
        if (threshold.isFinite()) {
            add("${stringResource(R.string.diag_threshold_label)} " +
                String.format(Locale.ROOT, "%.1f", threshold) + " ${data.optString("unit")}")
        }
        data.optString("evidence").takeIf { it.isNotBlank() }?.let { add(it) }
        return@buildList
    }
    val rat = data.optString("rat")
    if (type == "sip") {
        val parts = mutableListOf<String>()
        data.optString("cseq").takeIf { it.isNotBlank() }?.let { parts.add("CSeq $it") }
        data.optInt("len", -1).takeIf { it > 0 }?.let { parts.add("$it B") }
        data.optString("src").takeIf { it.isNotBlank() }?.let { parts.add(it) }
        add(parts.joinToString(" · "))
        return@buildList
    }
    /* MeasConfig events carry the trigger parameters rather than a message. */
    if (type == "event" && data.optString("event") == "meas_config") {
        fun number(key: String) = data.optDouble(key, Double.NaN).takeIf { it.isFinite() }
            ?.let { String.format(Locale.ROOT, if (it % 1.0 == 0.0) "%.0f" else "%.1f", it) }
        val parts = mutableListOf<String>()
        data.optString("meas_event").takeIf { it.isNotBlank() }?.let(parts::add)
        val quantity = data.optString("quantity")
        val threshold = when {
            data.has("threshold_dbm") -> number("threshold_dbm")?.let { "$it dBm" }
            data.has("threshold_db") -> number("threshold_db")?.let { "$it dB" }
            else -> null
        }
        if (threshold != null) parts.add(listOf(quantity, threshold).filter(String::isNotBlank).joinToString(" "))
        data.optInt("hysteresis_db", -1).takeIf { it >= 0 }?.let { parts.add("Hyst $it dB") }
        data.optInt("ttt_ms", -1).takeIf { it >= 0 }?.let { parts.add("TTT $it ms") }
        data.optInt("offset_db", Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE }?.let { parts.add("Off $it dB") }
        if (parts.isNotEmpty()) add(parts.joinToString("  ·  "))
        return@buildList
    }
    /* A measurement report tied to a MeasConfig trigger: MR #id · A3 · best PCI · lead · offset. */
    if (type == "event" && data.optString("event") == "mr_trigger") {
        fun number(key: String) = data.optDouble(key, Double.NaN).takeIf { it.isFinite() }
            ?.let { String.format(Locale.ROOT, if (it % 1.0 == 0.0) "%.0f" else "%.1f", it) }
        val parts = mutableListOf<String>()
        data.optString("report").takeIf { it.isNotBlank() }?.let(parts::add)
        data.optInt("best_pci", -1).takeIf { it >= 0 }?.let { parts.add("best PCI $it") }
        number("best_delta_db")?.let { parts.add(if (it.startsWith("-")) "Δ $it dB" else "Δ +$it dB") }
        data.optInt("offset_db", Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE }?.let { parts.add("off $it dB") }
        if (parts.isNotEmpty()) add(parts.joinToString("  ·  "))
        return@buildList
    }
    /* Broadcast reselection parameters: SIB 3/5 · qHyst 4 dB · prio 7 · ... */
    if (type == "event" && data.optString("event") == "reselection") {
        val parts = mutableListOf<String>()
        val mask = data.optInt("sib_mask", 0)
        val sibs = (1..8).filter { mask and (1 shl it) != 0 }
        if (sibs.isNotEmpty()) parts.add("SIB " + sibs.joinToString("/"))
        data.optInt("q_hyst_db", -1).takeIf { it >= 0 }?.let { parts.add("qHyst $it dB") }
        data.optInt("priority", -1).takeIf { it >= 0 }?.let { parts.add("prio $it") }
        data.optInt("t_reselect_s", -1).takeIf { it >= 0 }?.let { parts.add("tRes $it s") }
        data.optInt("s_intra_search_db", -1).takeIf { it >= 0 }?.let { parts.add("sIntra $it dB") }
        data.optInt("thresh_serving_low_db", -1).takeIf { it >= 0 }?.let { parts.add("thSrv $it dB") }
        data.optInt("thresh_x_high_db", -1).takeIf { it >= 0 }?.let { parts.add("thX-H $it dB") }
        data.optInt("thresh_x_low_db", -1).takeIf { it >= 0 }?.let { parts.add("thX-L $it dB") }
        if (parts.isNotEmpty()) add(parts.joinToString("  ·  "))
        return@buildList
    }
    if (type == "cell_change") {
        fun cell(prefix: String): String = buildList {
            data.optInt("${prefix}_pci", -1).takeIf { it >= 0 }?.let { add("PCI $it") }
            data.optInt("${prefix}_arfcn", -1).takeIf { it >= 0 }?.let {
                add("${if (rat == "LTE") "EARFCN" else "NR-ARFCN"} $it")
            }
        }.joinToString(" ")
        add("${cell("from").ifBlank { "?" }} → ${cell("to").ifBlank { "?" }}")
        return@buildList
    }
    if (isTimelineEvent) {
        listOf("cause", "state", "reg", "call").map(data::optString).filter(String::isNotBlank)
            .distinct().forEach { add(it) }
    }
    if (channelLabel.isNotBlank() && !data.optString("ch").equals(title(), ignoreCase = true)) add(channelLabel)
    else if (type != "rrc" && protocol != rat) add(protocol)
    data.optInt("pci", -1).takeIf { it >= 0 }?.let { add("PCI $it") }
    data.optInt("arfcn", -1).takeIf { it >= 0 }?.let {
        val label = when (rat) {
            "NR" -> "NR-ARFCN"
            "LTE" -> "EARFCN"
            else -> "ARFCN"
        }
        add("$label $it")
    }
    data.optInt("reassembled_len", data.optInt("len", -1)).takeIf { it >= 0 }?.let { add("$it B") }
}.joinToString("  ")
}

@Composable
internal fun SignalingScreen(
    viewModel: RootDiagViewModel,
    onBack: () -> Unit,
    /** False while the page is swiped off screen: list updates, pacing and auto-scroll pause. */
    active: Boolean = true,
    /** True when hosted as the signal tab's second page instead of its own route. */
    embedded: Boolean = false,
    bottomPadding: androidx.compose.ui.unit.Dp = 0.dp,
) {
    val context = LocalContext.current
    // Reads the ViewModel's existing StateFlows; pausing here only stops this screen's
    // recomposition, never the collection behind them.
    val liveStatus by viewModel.signal.collectAsStateWhenVisible(active)
    val liveRecords by viewModel.signaling.collectAsStateWhenVisible(active)
    val replay by com.craxiom.networksurvey.services.TaskReplayController.state.collectAsStateWithLifecycle()
    val status = if (replay.active) replay.signal else liveStatus
    val selectedSim by SimSelection.target.collectAsStateWithLifecycle()
    val simBindings by SimSelection.bindings.collectAsStateWithLifecycle()
    val diagnosticSim = remember(selectedSim, simBindings, status.simTagged) {
        SimSelection.diagnosticSim(status.simTagged)
    }
    val qmdl by viewModel.qmdl.collectAsStateWithLifecycle()
    DisposableEffect(active) {
        if (active) com.craxiom.networksurvey.util.FramePerformanceDiagnostics.tag("signaling")
        onDispose {
            if (active) com.craxiom.networksurvey.util.FramePerformanceDiagnostics.tag(if (embedded) "home:signal" else "")
        }
    }
    var workbench by rememberSaveable { mutableStateOf(Workbench.Signaling) }
    var replayBrowse by remember { mutableStateOf<Map<Workbench, ReplayBrowseState>>(emptyMap()) }
    var replayBrowseTask by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(replay.active, replay.loading, replay.taskId, replay.start, replay.time, workbench) {
        if (!replay.active) {
            replayBrowse = emptyMap()
            replayBrowseTask = null
            return@LaunchedEffect
        }
        if (replayBrowseTask != replay.taskId) {
            replayBrowse = emptyMap()
            replayBrowseTask = replay.taskId
        }
        var current = replayBrowse[workbench]
        while (!replay.loading && replay.end > 0) {
            val lastTime = current?.records?.maxOfOrNull { it.replayTime ?: Long.MIN_VALUE }
            val needsPage = current == null || (!current.loading && current.hasMore &&
                current.next != null && lastTime != null && lastTime <= replay.time)
            if (!needsPage) break
            val before = current
            replayBrowse = replayBrowse + (workbench to (before ?: ReplayBrowseState()).copy(loading = true))
            val page = runCatching {
                com.craxiom.networksurvey.services.TaskReplayController.browseForward(
                    category = workbench.replayCategory,
                    from = replay.start,
                    after = before?.next,
                )
            }.getOrNull()
            val loaded = before ?: ReplayBrowseState()
            val updated = loaded.copy(
                records = (loaded.records + page?.records.orEmpty()).distinctBy(DiagRecord::id),
                next = page?.next,
                hasMore = page?.hasMore == true,
                loading = false,
            )
            current = updated
            replayBrowse = replayBrowse + (workbench to updated)
        }
    }
    val replayHistory = replayBrowse[workbench]
    val records = if (replay.active) replayHistory?.records.orEmpty()
        .filter { it.replayTime == null || it.replayTime <= replay.time }
    else liveRecords
    val cardRecords = remember(records, selectedSim, diagnosticSim, replay.active) {
        if (replay.active) records else records.filter { it.matchesSelectedSim(selectedSim, diagnosticSim) }
    }
    var signalingFilter by remember { mutableStateOf(RootDiagPrefs.signalingFilter(context)) }
    var eventCategory by remember { mutableStateOf(RootDiagPrefs.eventCategory(context)) }
    val setSignalingFilter: (SignalingFilterState) -> Unit = {
        signalingFilter = it
        RootDiagPrefs.setSignalingFilter(context, it)
    }
    var search by rememberSaveable { mutableStateOf("") }
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    var filterSheetOpen by rememberSaveable { mutableStateOf(false) }
    var showPrivateFields by remember { mutableStateOf(RootDiagPrefs.showPrivateFields(context)) }
    var menuOpen by remember { mutableStateOf(false) }
    val exportScope = rememberCoroutineScope()
    val exportBoth = rememberDualSimExport(liveRecords, selectedSim, simBindings, liveStatus.simTagged)
    var pendingExport by remember { mutableStateOf<Pair<List<DiagRecord>, String?>?>(null) }
    val signalingExporter = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain"),
    ) { uri ->
        val request = pendingExport
        pendingExport = null
        if (uri != null && request != null) exportScope.launch {
            try {
                viewModel.exportSignalingTranscript(uri, request.first, request.second)
                Toast.makeText(context, R.string.diag_signal_exported, Toast.LENGTH_SHORT).show()
            } catch (_: Exception) {
                Toast.makeText(context, R.string.diag_signal_export_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }
    var followLatest by rememberSaveable { mutableStateOf(true) }
    var openedMessages by remember { mutableStateOf(emptyList<DiagRecord>()) }
    var openedIndex by remember { mutableStateOf(-1) }
    var linkedPacket by remember { mutableStateOf<DiagRecord?>(null) }
    var expandedEvents by remember { mutableStateOf(emptySet<Long>()) }
    LaunchedEffect(selectedSim) {
        openedMessages = emptyList()
        openedIndex = -1
        linkedPacket = null
    }
    DisposableEffect(context) {
        val prefs = RootDiagPrefs.store(context)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == RootDiagPrefs.SHOW_PRIVATE_FIELDS) {
                showPrivateFields = RootDiagPrefs.showPrivateFields(context)
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    // Records are immutable once received, so each one is mapped to its filter entry / search text once.
    val entryCache = remember { HashMap<Long, SignalingEntry>() }
    val eventTextCache = remember { HashMap<Long, String>() }
    val messages = remember(cardRecords) {
        cardRecords.filter { it.isSignalingMessage && !it.isUnknownMrEvent }
    }
    val entries = remember(messages) {
        if (entryCache.size > messages.size * 2 + 512) entryCache.keys.retainAll(messages.mapTo(HashSet()) { it.id })
        messages.map { record -> entryCache.getOrPut(record.id) { record.toSignalingEntry() } }
    }
    val kindTree = remember(entries) { SignalingKindTree.build(entries) }
    val events = remember(cardRecords) {
        cardRecords.filter { it.isWorkbenchEvent && !it.isUnknownMrEvent }
    }
    val eventCounts = remember(events) {
        eventCategoryCounts(events.map { it.type to it.data.optString("family") })
    }
    val filtered = remember(messages, entries, events, workbench, signalingFilter, eventCategory, search) {
        if (workbench == Workbench.Signaling) {
            val shown = applySignalingView(entries, signalingFilter, search).ids.toHashSet()
            messages.filter { it.id in shown }
        } else {
            val terms = SignalingSearch.terms(search)
            if (eventTextCache.size > events.size * 2 + 512) eventTextCache.keys.retainAll(events.mapTo(HashSet()) { it.id })
            events.filter { record ->
                eventCategoryMatches(eventCategory, record.type, record.data.optString("family")) &&
                    (terms.isEmpty() || SignalingSearch.matches(
                        eventTextCache.getOrPut(record.id) { record.searchText(null) }, terms))
            }
        }
    }
    val hits = if (SignalingSearch.terms(search).isEmpty()) null else filtered.size
    val paceLive = !replay.active && search.isEmpty()
    val liveSince = remember(paceLive, followLatest, workbench, openedIndex >= 0) {
        android.os.SystemClock.elapsedRealtime()
    }
    // A fresh screen, filter change, SIM switch or swiping back onto the page always opens on the full history.
    val cursor = remember(paceLive, selectedSim, diagnosticSim, workbench, signalingFilter, eventCategory, active) {
        mutableStateOf(filtered.firstOrNull()?.id)
    }
    var shownId by cursor
    var lastShownAt by remember(cursor) { mutableStateOf(0L) }
    val waiting = if (paceLive) livePrefixSize(filtered, shownId) else 0
    val visible = if (waiting == 0) filtered else filtered.subList(waiting, filtered.size)
    val next = filtered.getOrNull(waiting - 1)
    val latestRows by androidx.compose.runtime.rememberUpdatedState(filtered)
    LaunchedEffect(cursor, next?.id, filtered.isEmpty(), active) {
        if (!paceLive || !active) return@LaunchedEffect
        if (next == null) {
            shownId = filtered.firstOrNull()?.id
            return@LaunchedEffect
        }
        val now = android.os.SystemClock.elapsedRealtime()
        kotlinx.coroutines.delay(liveRowDelayMs(filtered.getOrNull(waiting), next, now - lastShownAt, now - next.receivedAt))
        withFrameMillis {
            lastShownAt = android.os.SystemClock.elapsedRealtime()
            shownId = liveGroupEnd(latestRows, next)
        }
    }
    val listState = rememberLazyListState()
    LaunchedEffect(listState) {
        listState.interactionSource.interactions.collect { interaction ->
            if (interaction is DragInteraction.Start) followLatest = false
        }
    }
    val reversed = visible.isNotEmpty() && !replay.active
    val eventGroups = if (workbench == Workbench.Events) groupBySecond(visible, DiagRecord::displayTime) else emptyList()
    val lastRowIndex = visible.size + eventGroups.size - 1
    LaunchedEffect(followLatest, visible.firstOrNull()?.id, visible.lastOrNull()?.id, replay.active, openedIndex >= 0, active) {
        if (active && followLatest && openedIndex < 0 && visible.isNotEmpty()) {
            // Reverse layout draws item 0 at the bottom; replay scrolls to its last (newest) item.
            listState.requestScrollToItem(if (replay.active) lastRowIndex.coerceAtLeast(0) else 0)
        }
    }
    // Previous / next in the detail screen walk time order (older / newer) whichever way the list is drawn.
    val openDetail: (DiagRecord) -> Unit = { record ->
        val ordered = chronological(visible, DiagRecord::displayTime, DiagRecord::id)
        openedMessages = ordered
        openedIndex = ordered.indexOfFirst { it.id == record.id }
    }
    val detail = linkedPacket ?: openedMessages.getOrNull(openedIndex)
    if (detail != null) {
        val parent = if (linkedPacket == null) {
            val relatedId = detail.data.optLong("related_message_id", -1)
            cardRecords.firstOrNull { it.isPacket && it.id == relatedId }
        } else null
        val close = {
            if (linkedPacket != null) linkedPacket = null
            else {
                openedIndex = -1
                openedMessages = emptyList()
            }
        }
        BackHandler(onBack = close)
        MessageDetailsScreen(
            detail,
            onClose = close,
            onPrevious = if (linkedPacket == null && openedIndex > 0) ({ openedIndex-- }) else null,
            onNext = if (linkedPacket == null && openedIndex < openedMessages.lastIndex) ({ openedIndex++ }) else null,
            onRelatedPacket = parent?.let { ({ linkedPacket = it }) },
            linkedMessages = if (detail.type == "process_event") detail.linkedMessages(cardRecords) else emptyList(),
            missingLinks = if (detail.type == "process_event") {
                val expected = detail.data.optJSONArray("message_ids")?.length() ?: 0
                expected - detail.linkedMessages(cardRecords).size
            } else 0,
            showPrivateFields = showPrivateFields,
            onShowPrivateFieldsChange = {
                RootDiagPrefs.setShowPrivateFields(context, it)
                showPrivateFields = it
            },
            onOpenLinked = { linkedPacket = it },
        )
        return
    }
    val hiddenTypes = kindTree.kinds.count(signalingFilter::isHidden)
    val categoryLabel = stringResource(eventCategory.label)
    val viewParts = buildList {
        if (workbench == Workbench.Signaling) {
            add(stringResource(R.string.diag_view_signaling))
            if (hiddenTypes > 0) add(stringResource(R.string.diag_view_hidden_types, hiddenTypes))
        } else add(stringResource(R.string.diag_view_events, categoryLabel))
        if (search.isNotBlank()) add(stringResource(R.string.diag_view_search, search.trim()))
    }
    val viewDescription = viewParts.joinToString(" · ")
    val onlyIms = SignalingLayer.entries.filter { it != SignalingLayer.Ims }.all(signalingFilter::isLayerHidden)
    SignalingFilterSheet(
        show = filterSheetOpen,
        tree = kindTree,
        state = signalingFilter,
        onChange = setSignalingFilter,
        onDismiss = { filterSheetOpen = false },
    )
    Scaffold(
        topBar = {
            TitleBar(stringResource(R.string.tool_signaling_title), compact = true, onBackClick = onBack,
                appBarActions = buildList {
                    add(AppBarAction(R.drawable.ic_search_24, R.string.diag_search_messages, onClick = {
                        searchOpen = !searchOpen
                        if (!searchOpen) search = ""
                    }, active = searchOpen))
                    if (workbench == Workbench.Signaling) {
                        add(AppBarAction(R.drawable.ic_filter, R.string.diag_filter_title, onClick = { filterSheetOpen = true },
                            active = signalingFilter != SignalingFilterState()))
                    }
                    add(AppBarAction(R.drawable.ic_more_vert, R.string.diag_more, onClick = { menuOpen = true }))
                })
        },
        containerColor = MaterialTheme.colorScheme.background,
        // Embedded in Home, the pager already handles the side insets and Home owns the bottom.
        contentWindowInsets = if (embedded) WindowInsets(0, 0, 0, 0) else WindowInsets.safeDrawing,
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
            Box(Modifier.align(Alignment.End).padding(end = 12.dp)) {
                    AppMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        val running = status.status in setOf(RootDiagStatus.Checking, RootDiagStatus.Starting, RootDiagStatus.Running)
                        AppMenuItem(
                            title = stringResource(R.string.diag_follow_latest),
                            trailingIcon = { Checkbox(state = ToggleableState(followLatest), onClick = null) },
                            onClick = { menuOpen = false; followLatest = !followLatest },
                        )
                        AppMenuItem(
                            title = stringResource(R.string.diag_clear_short),
                            enabled = cardRecords.isNotEmpty() && !replay.active,
                            onClick = { menuOpen = false; viewModel.clearSignaling() },
                        )
                        AppMenuItem(
                            title = stringResource(R.string.diag_signal_export_view, filtered.size),
                            enabled = filtered.isNotEmpty(),
                            onClick = {
                                menuOpen = false
                                pendingExport = filtered to viewDescription
                                signalingExporter.launch("wireless-signaling-${System.currentTimeMillis()}.txt")
                            },
                        )
                        AppMenuItem(
                            title = stringResource(R.string.diag_signal_export_all),
                            enabled = cardRecords.isNotEmpty(),
                            onClick = {
                                menuOpen = false
                                pendingExport = cardRecords to null
                                signalingExporter.launch("wireless-signaling-${System.currentTimeMillis()}.txt")
                            },
                        )
                        if (!replay.active) AppMenuItem(
                            title = stringResource(R.string.diag_export_both),
                            enabled = liveRecords.isNotEmpty(),
                            onClick = { menuOpen = false; exportBoth() },
                        )
                        HorizontalDivider()
                        AppMenuItem(
                            title = stringResource(if (running) R.string.diag_pause else R.string.diag_retry),
                            enabled = !replay.active,
                            onClick = { menuOpen = false; if (running) viewModel.pause() else viewModel.retry() },
                        )
                    }
            }
            CaptureErrors(status)
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                SignalListAction(stringResource(R.string.diag_workbench_signaling), Modifier.weight(1f),
                    selected = workbench == Workbench.Signaling) { workbench = Workbench.Signaling }
                SignalListAction(stringResource(R.string.diag_workbench_events), Modifier.weight(1f),
                    selected = workbench == Workbench.Events) { workbench = Workbench.Events }
            }
            if (workbench == Workbench.Events) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                    for (option in EventCategory.entries) {
                        SignalListAction(
                            stringResource(R.string.diag_filter_count, stringResource(option.label), eventCounts[option] ?: 0),
                            Modifier.weight(1f), selected = eventCategory == option,
                        ) {
                            eventCategory = option
                            RootDiagPrefs.setEventCategory(context, option)
                        }
                    }
                }
            }
            if (searchOpen) {
                val noHits = hits == 0
                OutlinedTextField(
                    value = search, onValueChange = { search = it },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    placeholder = {
                        Text(stringResource(if (workbench == Workbench.Events) R.string.diag_search_events
                        else R.string.diag_search_multi_hint), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    },
                    leadingIcon = { Icon(Icons.Rounded.Search, null) },
                    trailingIcon = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (hits != null) {
                                Text(
                                    stringResource(R.string.diag_search_hits, hits),
                                    style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                                    color = if (noHits) MaterialTheme.colorScheme.error
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                                    fontWeight = if (noHits) FontWeight.Bold else FontWeight.Normal,
                                )
                            }
                            IconButton(onClick = { search = ""; searchOpen = false }) {
                                Icon(Icons.Rounded.Close, stringResource(R.string.diag_close))
                            }
                        }
                    },
                    isError = noHits,
                    singleLine = true,
                    shape = DashboardCardDefaults.smallShape,
                )
            }
            if (status.status != RootDiagStatus.Running) {
                Text(
                    status.failureReason?.let { capabilityReasonText(it) } ?: stringResource(status.status.title),
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            val openedId = openedMessages.getOrNull(openedIndex)?.id
            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 12.dp + bottomPadding),
                reverseLayout = reversed,
                verticalArrangement = Arrangement.Top,
            ) {
                if (visible.isEmpty()) {
                    item("empty") {
                        val waitingForModem = status.status == RootDiagStatus.Running &&
                            !status.hasModemPackets && !onlyIms
                        Column(Modifier.padding(16.dp)) {
                            Text(
                                stringResource(when {
                                    workbench == Workbench.Events && records.none(DiagRecord::isWorkbenchEvent) ->
                                        R.string.diag_no_events
                                    waitingForModem && status.modemWaitTimedOut -> R.string.diag_modem_wait_timed_out
                                    waitingForModem -> R.string.diag_waiting_modem_packets
                                    records.isEmpty() -> R.string.diag_no_messages
                                    else -> R.string.diag_no_matching_messages
                                }),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (waitingForModem && status.modemWaitTimedOut) {
                                TextButton(
                                    onClick = viewModel::reconnectSilentCollector,
                                    enabled = qmdl.phase == QmdlPhase.Idle && !qmdl.recovering,
                                ) { Text(stringResource(R.string.diag_reconnect)) }
                            }
                        }
                    }
                }
                if (workbench == Workbench.Signaling) {
                    items(visible, key = { it.id }) { record ->
                        val traceDraw = paceLive && followLatest && openedIndex < 0 &&
                            record.receivedAt >= liveSince && record.id == shownId
                        val protocol = stringResource(record.protocol.label)
                        val layer = (entryCache[record.id] ?: record.toSignalingEntry()).kind.layer
                        SignalingRow(
                            record = record,
                            layer = layer,
                            columns = record.signalingColumns(protocol),
                            info = record.signalingInfo(protocol),
                            opened = record.id == openedId,
                            traceDraw = traceDraw,
                        ) { openDetail(record) }
                    }
                } else {
                    // One header per second. Reverse layout draws upwards, so there the header goes
                    // after its rows to still sit above them on screen. Headers do not stick.
                    for (group in eventGroups) {
                        val headerKey = "sec|${group.second}|${group.items.first().id}"
                        if (!reversed) item(headerKey) { EventSecondHeader(group.second, group.items.size) }
                        items(group.items, key = { it.id }) { record ->
                            val protocol = stringResource(record.protocol.label)
                            val linked = if (record.id in expandedEvents) record.linkedMessages(cardRecords) else emptyList()
                            EventRow(
                                record = record,
                                name = record.signalingColumns(protocol)[3],
                                info = record.signalingInfo(protocol),
                                severity = remember(record.id) { record.eventSeverity() },
                                expanded = record.id in expandedEvents,
                                opened = record.id == openedId,
                                linked = linked.map { message -> message.title() to { linkedPacket = message } },
                                onToggle = {
                                    expandedEvents = if (record.id in expandedEvents) expandedEvents - record.id
                                    else expandedEvents + record.id
                                },
                                onOpen = { openDetail(record) },
                            )
                        }
                        if (reversed) item(headerKey) { EventSecondHeader(group.second, group.items.size) }
                    }
                }
                if (replay.active && replayHistory?.loading == true) {
                    item("replay-more") {
                        Box(Modifier.fillMaxWidth().padding(12.dp), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        }
                    }
                }
            }
        }
    }
}

private val EventCategory.label: Int get() = when (this) {
    EventCategory.All -> R.string.diag_filter_all
    EventCategory.Handover -> R.string.diag_filter_handover
    EventCategory.Access -> R.string.diag_filter_access
    EventCategory.Registration -> R.string.diag_filter_registration
    EventCategory.Call -> R.string.diag_filter_call
    EventCategory.Other -> R.string.diag_filter_other
}

/**
 * Recording controls belong to the active test-task screen. The signaling
 * workbench remains focused on browsing messages and events.
 */
@Composable
internal fun TaskRecordingControls(viewModel: RootDiagViewModel) {
    val testExecution by com.craxiom.networksurvey.services.TestPlanService.state.collectAsStateWithLifecycle()
    val status by viewModel.signal.collectAsStateWithLifecycle()
    val qmdl by viewModel.qmdl.collectAsStateWithLifecycle()
    val collectionMode by viewModel.collectionMode.collectAsStateWithLifecycle()
    val exportProgress by viewModel.qmdlExportProgress.collectAsStateWithLifecycle()
    var confirmQmdl by rememberSaveable { mutableStateOf(false) }
    var confirmExport by rememberSaveable { mutableStateOf(false) }
    val qmdlExporter = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream"),
    ) { uri ->
        if (uri != null) viewModel.exportRecordings(uri)
    }
    val canStart = qmdl.phase == QmdlPhase.Idle && !qmdl.recovering &&
        status.status == RootDiagStatus.Running &&
        collectionMode != DiagRecordingPolicy.Mode.Idle &&
        exportProgress == null
    val active = qmdl.phase == QmdlPhase.Recording || qmdl.phase == QmdlPhase.Starting
    val progress = exportProgress

    AppDialog(
        show = confirmQmdl,
        onDismissRequest = { confirmQmdl = false },
        title = stringResource(R.string.diag_qmdl_start),
        confirmText = stringResource(R.string.diag_qmdl_start),
        dismissText = stringResource(android.R.string.cancel),
        onConfirm = {
            confirmQmdl = false
            viewModel.startQmdl(DiagLogFormat.Qmdl)
        },
    ) {
        Text(stringResource(R.string.diag_qmdl_description))
        Row(verticalAlignment = Alignment.CenterVertically) {
            RadioButton(selected = true, onClick = null)
            Text(stringResource(R.string.diag_qmdl_format_qmdl))
        }
    }
    AppDialog(
        show = confirmExport,
        onDismissRequest = { confirmExport = false },
        title = stringResource(R.string.diag_export_privacy_title),
        confirmText = stringResource(R.string.diag_qmdl_export),
        dismissText = stringResource(android.R.string.cancel),
        onConfirm = {
            confirmExport = false
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date())
            viewModel.prepareRecordingExport(stamp) { name -> qmdlExporter.launch(name) }
        },
    ) { Text(stringResource(R.string.diag_export_privacy_body)) }

    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(
                enabled = !testExecution.busy && (active || canStart),
                onClick = { if (active) viewModel.stopQmdl() else confirmQmdl = true },
            ) {
                Text(stringResource(if (active) R.string.diag_qmdl_stop else R.string.diag_qmdl_start))
            }
            if (qmdl.hasRecording) {
                TextButton(
                    enabled = qmdl.phase == QmdlPhase.Idle && !qmdl.recovering && progress == null,
                    onClick = { confirmExport = true },
                ) {
                    Text(
                        if (qmdl.segments > 1) stringResource(R.string.diag_qmdl_export_count, qmdl.segments)
                        else stringResource(R.string.diag_qmdl_export_short),
                    )
                }
            }
            if (qmdl.phase == QmdlPhase.Recording) {
                TextButton(onClick = viewModel::rotateQmdl) { Text(stringResource(R.string.diag_qmdl_rotate)) }
            }
            if (progress != null) {
                Text(stringResource(R.string.diag_qmdl_exporting, progress))
            }
        }
        val formatName = "QMDL"
        val result = qmdl.result
        if (qmdl.droppedRecords > 0 && (active || result != null)) {
            Text(
                stringResource(R.string.diag_recording_dropped, qmdl.droppedRecords),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        if (qmdl.lowSpaceStopped && result != null) {
            Text(
                stringResource(R.string.diag_recording_low_space),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        if (qmdl.allSimsFallback && (active || result != null)) {
            Text(
                stringResource(R.string.diag_recording_all_sims),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.tertiary,
            )
        }
        if (active) {
            Text(
                stringResource(
                    R.string.diag_qmdl_recording,
                    formatName,
                    qmdl.packets,
                    android.text.format.Formatter.formatShortFileSize(LocalContext.current, qmdl.bytes),
                ),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else if (result != null) {
            Text(
                stringResource(
                    when (result) {
                        QmdlResult.Saved -> R.string.diag_qmdl_saved
                        QmdlResult.Limited -> R.string.diag_qmdl_limit
                        QmdlResult.Interrupted -> R.string.diag_qmdl_interrupted
                        QmdlResult.Empty -> R.string.diag_qmdl_empty
                        QmdlResult.Error -> R.string.diag_qmdl_failed
                    },
                ),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun SignalListAction(label: String, modifier: Modifier, selected: Boolean = false,
                             enabled: Boolean = true, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    TextButton(onClick = onClick, modifier = modifier, enabled = enabled,
        contentPadding = PaddingValues(horizontal = 2.dp),
        colors = ButtonDefaults.textButtonColors(
            containerColor = if (selected) colors.primary else colors.surfaceContainerLow,
            contentColor = if (selected) colors.onPrimary else colors.onSurface,
        )) {
        Text(label, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun CaptureErrors(status: RootSignalState) {
    Column(Modifier.padding(horizontal = 16.dp)) {
        status.errorCode?.let { Text(stringResource(R.string.diag_error_code, it)) }
        if (status.errorDetails.isNotEmpty()) {
            SelectionContainer {
                Text(
                    status.errorDetails.joinToString("\n"),
                    modifier = Modifier.heightIn(max = 112.dp).verticalScroll(rememberScrollState()),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

internal val RootDiagStatus.title: Int get() = when (this) {
    RootDiagStatus.Checking -> R.string.diag_checking
    RootDiagStatus.Unavailable -> R.string.diag_no_root
    RootDiagStatus.Denied -> R.string.diag_denied
    RootDiagStatus.Starting -> R.string.diag_starting
    RootDiagStatus.Unsupported -> R.string.diag_start_failed
    RootDiagStatus.Running -> R.string.diag_root_active
    RootDiagStatus.Stopped -> R.string.diag_stopped
}

internal fun formatTime(time: Long): String =
    if (time > 0) DateFormat.format("HH:mm:ss", time).toString() +
        ".${(time % 1_000L).toString().padStart(3, '0')}" else ""

@Composable
internal fun DiagEstimate() {
    Text(
        stringResource(R.string.diag_estimate),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.tertiary,
    )
}

private val packetHeaderKeys = listOf(
    "ver", "rrc_release", "std_version", "rat", "ch", "rbid", "pci", "nci", "ncgi",
    "arfcn", "sfn_subframe", "sfn", "subframe", "pdu", "len", "reassembled_len", "seg", "src",
    "from_pci", "from_arfcn", "to_pci", "to_arfcn", "rrc_transaction_id",
    "task_id", "received_time_ms", "received_elapsed_ms", "clock_id",
    "collector_run", "message_id", "related_message_id",
)
private val messageMetadataKeys = packetHeaderKeys.toSet() + setOf(
    "t", "type", "msg", "display_msg", "dir", "guess", "tentative", "nci_hex", "mr_status", "mr_bit",
    "decoded_tree", "decoded_tree_private", "ue_identity_value", "decode_incomplete", "nested_nas",
    "mcc", "mnc", "mnc_digits",
)

private fun DiagRecord.privateSipCallId(): String {
    for (line in data.optString("decoded_tree_private").lineSequence()) {
        val value = line.trim()
        if (value.startsWith("Call-ID:", ignoreCase = true)) {
            return value.substringAfter(':').trim()
        }
        if (value.startsWith("i:", ignoreCase = true)) {
            return value.substringAfter(':').trim()
        }
    }
    return ""
}

internal fun JSONObject.sipCseqMethod(): String =
    optString("method").ifBlank {
        optString("cseq").substringAfterLast(' ').ifBlank { optString("cseq") }
    }

private fun DiagRecord.sipDetailHeader(showPrivateFields: Boolean): String = buildList {
    add("SIP Message")
    val status = data.optInt("status", -1)
    val cseqNumber = data.optInt("cseq_num", -1)
    val code = if (status >= 0) status else cseqNumber
    if (code >= 0) add("Code: $code")
    data.optString("transport").takeIf(String::isNotBlank)?.let { add("Protocol: ${it.uppercase(Locale.ROOT)}") }
    if (status >= 0) add("Type: Response") else add("Type: Request")
    add(
        "Direction: " + when (direction) {
            "UL" -> "UE To Network"
            "DL" -> "Network To UE"
            else -> direction.ifBlank { "-" }
        },
    )
    data.optString("src_ip").takeIf(String::isNotBlank)?.let { add("Source: $it") }
    data.optInt("src_port", -1).takeIf { it >= 0 }?.let { add("Source Port: $it") }
    data.optString("dst_ip").takeIf(String::isNotBlank)?.let { add("Dest: $it") }
    data.optInt("dst_port", -1).takeIf { it >= 0 }?.let { add("Dest Port: $it") }
    val callId = if (showPrivateFields) privateSipCallId() else ""
    val displayedCallId = callId.ifBlank {
        data.optString("call_id").takeIf(String::isNotBlank)?.let { "#$it" } ?: "-"
    }
    add("Call-ID: $displayedCallId")
    val method = data.sipCseqMethod().ifBlank { "-" }
    val methodLabel = buildString {
        append("IMS_SIP_")
        append(method)
        if (status >= 0) {
            append(": ")
            append(status)
            data.optString("reason").takeIf(String::isNotBlank)?.let { append(" ").append(it) }
        }
    }
    add("Method: $methodLabel")
    data.optInt("len", -1).takeIf { it >= 0 }?.let { add("Length: $it B") }
}.joinToString("\n")

private fun DiagRecord.packetHeader(showPrivateFields: Boolean): String =
    if (type == "sip") sipDetailHeader(showPrivateFields) else buildList {
    val rat = data.optString("rat")
    val measurementReport = type == "rrc" && data.has("measResults")
    if (measurementReport) {
        data.opt("ver")?.let { add("Pkt Version : $it") }
        data.opt("rrc_release")?.let { add("RRC Release Number : $it") }
        val globalCellId = data.optLong("ncgi", 0L).takeIf { it > 0L }?.toString()
            ?: data.optLong("nci", 0L).takeIf { it > 0L }?.toString()
        globalCellId?.let { add("NR Cell Global ID : ${wrapPrivateValue(it, "  ")}") }
        data.opt("pci")?.let { add("Physical Cell ID : $it") }
        data.opt("arfcn")?.let { add("Frequency : $it") }
        return@buildList
    }
    if (type == "rrc") add(if (rat == "NR") "NR5G RRC OTA Packet" else "LTE RRC OTA Packet")
    for (field in packetHeaderKeys) {
        if (data.isNull(field) || (field == "ncgi" && data.has("nci"))) continue
        if (type == "rrc" && (field == "rat" || field == "ch") && data.has("pdu")) continue
        val value = data.get(field)
        when (field) {
            "ver" -> add("Version: $value")
            "rrc_release" -> add("$rat RRC Release: $value")
            "rbid" -> add("Radio Bearer ID: $value")
            "pdu" -> add("PDU Number: " + channelLabel.ifBlank { value.toString() }.let {
                if (it == value.toString()) it else "$it ($value)"
            })
            "nci" -> {
                val nci = data.optLong("nci")
                val ncgi = data.optLong("ncgi", 0L)
                val mcc = data.optInt("mcc", -1)
                val mnc = data.optInt("mnc", -1)
                val plmn = if (mcc >= 0 && mnc >= 0) {
                    val digits = data.optInt("mnc_digits", 2).coerceIn(2, 3)
                    "MCC ${mcc.toString().padStart(3, '0')} MNC ${mnc.toString().padStart(digits, '0')} "
                } else ""
                if (ncgi > 0L) {
                    add("NR Global Cell Identity: ${wrapPrivateValue(ncgi.toString(), "  ")}")
                } else {
                    add(String.format(Locale.ROOT, "NR Global Cell Identity: %sNCI 0x%09X", plmn, nci))
                }
            }
            "sfn_subframe" -> add(String.format(Locale.ROOT, "SFN/Subframe (raw): 0x%06X", data.optLong(field)))
            "arfcn" -> when (rat) {
                "NR" -> {
                    val frequency = data.optInt(field, -1).takeIf { it in 0..3_279_165 }
                        ?.let { String.format(Locale.ROOT, " (%.3f MHz)", CellularUtils.narfcnToFrequencyMhz(it)) }.orEmpty()
                    add("NR-ARFCN: $value$frequency")
                }
                "LTE" -> add("EARFCN: $value")
                else -> add("ARFCN: $value")
            }
            "len" -> add("Message Length: $value B")
            else -> {
                val label = when (field) {
                    "seg" -> "Segment"
                    "ncgi" -> "NR Global Cell Identity"
                    "std_version" -> "Standard version"
                    "reassembled_len" -> "Reassembled length (bytes)"
                    "sfn" -> "SFN"
                    "subframe" -> "Subframe"
                    else -> fieldLabels[field] ?: field
                }
                add("$label: ${valueOf(field, value)}")
            }
        }
    }
    }.joinToString("\n")

@Composable
private fun ProcessEventSummary(record: DiagRecord, linked: List<DiagRecord>, missing: Int,
                                onOpen: (DiagRecord) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.padding(bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(processPhaseLabel(DiagEventSemantics.effectivePhase(
            record.data.optString("phase"), record.data.optInt("event_id", -1))),
            style = MaterialTheme.typography.titleSmall,
            color = colors.primary)
        val evidence = record.data.optString("evidence")
        if (evidence.isNotBlank()) {
            Text("${stringResource(R.string.diag_event_evidence)}: $evidence",
                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
        val claim = DiagEventSemantics.effectiveNonClaim(
            record.data.optString("non_claim"), record.data.optInt("event_id", -1))
        if (claim.isNotBlank()) {
            Text(processNonClaim(claim), style = MaterialTheme.typography.bodySmall, color = colors.tertiary)
        }
        if (record.type == "threshold_period") {
            val threshold = record.data.optDouble("threshold", Double.NaN)
            if (threshold.isFinite()) {
                Text("${stringResource(R.string.diag_threshold_label)} " +
                    String.format(Locale.ROOT, "%.1f", threshold) + " ${record.data.optString("unit")}",
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
            val observed = record.data.optDouble("value", Double.NaN)
            if (observed.isFinite()) {
                Text("${stringResource(R.string.diag_threshold_value)} " +
                    String.format(Locale.ROOT, "%.2f", observed),
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
            val general = record.data.optString("non_claim_general")
            if (general.isNotBlank()) {
                Text(processNonClaim(general), style = MaterialTheme.typography.bodySmall, color = colors.tertiary)
            }
            if (record.data.has("period_end_ms")) {
                Text("${stringResource(R.string.diag_threshold_duration)} " +
                    String.format(Locale.ROOT, "%.1f s", record.data.optLong("duration_ms", 0) / 1000.0) +
                    " · ${record.data.optInt("sample_count", 0)} ${stringResource(R.string.diag_threshold_samples)}",
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
            when (record.data.optString("end_basis")) {
                "recovered" -> Text(stringResource(R.string.diag_threshold_end_recovered),
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                "sample_gap" -> Text(stringResource(R.string.diag_threshold_end_gap),
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
        }
        if (record.data.optString("association_basis") == "time_window") {
            Text(processNonClaim(DiagEventSemantics.NC_LINK_IS_TEMPORAL),
                style = MaterialTheme.typography.bodySmall, color = colors.tertiary)
        }
        if (record.data.has("cause")) {
            Text("${stringResource(R.string.diag_event_evidence)} cause ${record.data.optInt("cause")}",
                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
        for (message in linked) {
            TextButton(onClick = { onOpen(message) }) {
                Text(stringResource(R.string.diag_open_linked_message, message.title()))
            }
        }
        if (missing > 0) {
            Text(stringResource(R.string.diag_event_linked_missing), style = MaterialTheme.typography.bodySmall,
                color = colors.error)
        }
    }
}

@Composable
private fun MessageDetailsScreen(record: DiagRecord, onClose: () -> Unit,
                                 onPrevious: (() -> Unit)?, onNext: (() -> Unit)?,
                                 onRelatedPacket: (() -> Unit)?,
                                 linkedMessages: List<DiagRecord> = emptyList(),
                                 missingLinks: Int = 0,
                                 showPrivateFields: Boolean,
                                 onShowPrivateFieldsChange: (Boolean) -> Unit,
                                 onOpenLinked: (DiagRecord) -> Unit = {}) {
    val context = LocalContext.current
    val hasPrivateFields = record.data.optString("decoded_tree_private").isNotBlank() ||
        record.data.optJSONArray("paging_records")?.let { records ->
            (0 until records.length()).any {
                records.optJSONObject(it)?.optString("ue_identity_value").orEmpty().isNotBlank()
            }
        } == true
    val masked = stringResource(R.string.diag_identity_masked)
    val unknownEventLabel = stringResource(R.string.diag_event_unknown)
    val unknownPaging = stringResource(R.string.diag_paging_unsupported)
    val noFields = stringResource(R.string.diag_no_decoded_fields)
    val extension = stringResource(R.string.diag_paging_extension)
    val partial = stringResource(R.string.diag_partial_decode)
    val estimate = stringResource(R.string.diag_estimate)
    val nasProtected = stringResource(R.string.diag_nas_protected)
    val report = record.data.optJSONObject("measResults")
    val header = remember(record, showPrivateFields) { record.packetHeader(showPrivateFields) }
    val body = remember(
        record, masked, unknownPaging, noFields, extension, partial, nasProtected, showPrivateFields,
    ) {
        if (record.type == "process_event") return@remember ""
        // Measurement reports have a bounded, structured renderer that also feeds
        // the summary card. Keep it ahead of the generic decoded trees.
        if (record.type == "rrc" && record.data.has("measResults")) {
            return@remember record.messageTree(masked, unknownPaging, noFields, extension, partial, showPrivateFields)
        }
        if (record.type == "sip") {
            if (showPrivateFields) {
                record.data.optString("decoded_tree_private").takeIf { it.isNotBlank() }?.let {
                    return@remember it.trimEnd()
                }
            }
            val tree = sipMessageTree(record.data)
            if (tree.isNotBlank()) return@remember tree
        }
        if (showPrivateFields) {
            record.data.optString("decoded_tree_private").takeIf { it.isNotBlank() }?.let {
                return@remember wrapPrivateValues(it.trimEnd())
            }
        }
        val selectedTree = record.selectedDecodedTree(showPrivateFields)
        if (selectedTree.isNotBlank()) {
            val tree = selectedTree.trimEnd()
            return@remember if (showPrivateFields) wrapPrivateValues(tree) else tree
        }
        val tree = record.messageTree(masked, unknownPaging, noFields, extension, partial, showPrivateFields)
        if (record.data.optJSONObject("dedicatedNAS")?.optInt("nas_security_header", 0) in setOf(2, 4, 5)) {
            "$tree\n\n$nasProtected"
        } else tree
    }
    val copied = stringResource(R.string.value_copied_to_clipboard)
    val rawStream = remember(record) { record.rawStream() }
    var confirmRawCopy by remember { mutableStateOf(false) }
    val copyRaw = {
        rawStream?.let { copyTextToClipboard(context, record.title(unknownEventLabel), it, copied, sensitive = true) }
        Unit
    }
    AppDialog(
        show = confirmRawCopy,
        title = stringResource(R.string.diag_copy_raw),
        onDismissRequest = { confirmRawCopy = false },
        confirmText = stringResource(R.string.diag_copy),
        dismissText = stringResource(android.R.string.cancel),
        onConfirm = {
            confirmRawCopy = false
            copyRaw()
        },
    ) {
        Text(stringResource(R.string.diag_copy_raw_private_warning))
    }
    val protocol = stringResource(record.protocol.label)
    val heading = record.signalingHeading(protocol)
    val info = record.signalingInfo(protocol)
    val warning = if (record.data.optBoolean("decode_incomplete")) stringResource(R.string.diag_decode_incomplete) else ""
    val blocks = remember(body) { body.lineSequence().chunked(48) { it.joinToString("\n") }.toList() }
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets.safeDrawing,
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                SignalListAction(stringResource(R.string.diag_detail_back), Modifier.weight(1f), onClick = onClose)
                SignalListAction(stringResource(R.string.diag_detail_previous), Modifier.weight(1f), enabled = onPrevious != null) {
                    onPrevious?.invoke()
                }
                SignalListAction(stringResource(R.string.diag_detail_next), Modifier.weight(1f), enabled = onNext != null) {
                    onNext?.invoke()
                }
                SignalListAction(stringResource(R.string.diag_copy), Modifier.weight(1f)) {
                    val text = listOf(heading, info, estimate.takeIf { record.isEstimated() }.orEmpty(), warning,
                        header, body).filter(String::isNotBlank).joinToString("\n\n")
                    copyTextToClipboard(context, record.title(unknownEventLabel), text, copied)
                }
            }
            key(record.id) {
                SelectionContainer(Modifier.weight(1f)) {
                    LazyColumn(contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 5.dp, bottom = 16.dp)) {
                        item("heading") {
                            Column(Modifier.padding(bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text(heading, style = MaterialTheme.typography.titleSmall)
                                if (info.isNotBlank()) Text(info, style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                                if (record.isEstimated()) DiagEstimate()
                                if (warning.isNotBlank()) Text(warning, color = MaterialTheme.colorScheme.error,
                                    style = MaterialTheme.typography.labelMedium)
                                if (rawStream != null) {
                                    TextButton(onClick = {
                                        // The raw stream cannot be masked; ask first unless private fields are already shown.
                                        if (showPrivateFields) copyRaw() else confirmRawCopy = true
                                    }) {
                                        Icon(Icons.Rounded.ContentCopy, contentDescription = null)
                                        Text(
                                            stringResource(
                                                if (record.rawPdu?.truncated == true) R.string.diag_copy_raw_truncated
                                                else R.string.diag_copy_raw,
                                            ),
                                            modifier = Modifier.padding(start = 6.dp),
                                        )
                                    }
                                }
                                if (hasPrivateFields) {
                                    TextButton(onClick = {
                                        val next = !showPrivateFields
                                        onShowPrivateFieldsChange(next)
                                    }) {
                                        Icon(
                                            imageVector = if (showPrivateFields) Icons.Rounded.VisibilityOff
                                            else Icons.Rounded.Visibility,
                                            contentDescription = null,
                                        )
                                        Text(
                                            stringResource(
                                                if (showPrivateFields) R.string.diag_mask_private_fields
                                                else R.string.diag_reveal_private_fields,
                                            ),
                                            modifier = Modifier.padding(start = 6.dp),
                                        )
                                    }
                                }
                            }
                        }
                        if (record.type == "process_event" || record.isDiagHardwareEvent ||
                            record.type == "threshold_period") item("process") {
                            ProcessEventSummary(record, linkedMessages, missingLinks, onOpenLinked)
                        }
                        if (onRelatedPacket != null) item("related") {
                            TextButton(onClick = onRelatedPacket) { Text(stringResource(R.string.diag_open_related_message)) }
                        }
                        if (header.isNotBlank()) item("header") {
                            PacketText(header, Modifier.padding(bottom = 16.dp))
                        }
                        items(blocks.size) { index -> PacketText(blocks[index]) }
                        if (report != null) item("summary") {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(
                                    stringResource(R.string.diag_report_summary),
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                                MeasurementReportDetails(report)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MeasurementReportDetails(report: JSONObject?) {
    val colors = MaterialTheme.colorScheme
    if (report == null) {
        Text(stringResource(R.string.diag_mr_failed), color = colors.onSurfaceVariant)
        return
    }
    val servingCells = report.optJSONArray("measResultServingMOList") ?: report.optJSONArray("measResultPCell")
    val nrNeighbors = report.optJSONArray("measResultListNR")
    val lteNeighbors = report.optJSONArray("measResultListEUTRA")
    val bestNeighbor = report.optJSONObject("measResultBestNeighCell")
    val partialReport = report.optBoolean("partial")
    Text("measId ${report.optInt("measId")}", style = MaterialTheme.typography.labelLarge, color = colors.primary)

    Surface(shape = DashboardCardDefaults.smallShape, color = colors.surfaceContainerHigh) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.diag_serving), style = MaterialTheme.typography.titleSmall)
            for (index in 0 until (servingCells?.length() ?: 0)) {
                servingCells?.optJSONObject(index)?.let { MeasurementReportCell(it) }
            }
            HorizontalDivider(color = colors.outlineVariant)
            Text(stringResource(R.string.diag_neighbors), style = MaterialTheme.typography.titleSmall)
            if (nrNeighbors == null && lteNeighbors == null && bestNeighbor == null && !partialReport) {
                Text(stringResource(R.string.diag_mr_no_neighbors), style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant)
            }
            for (neighbors in listOfNotNull(nrNeighbors, lteNeighbors)) {
                for (index in 0 until neighbors.length()) {
                    neighbors.optJSONObject(index)?.let { MeasurementReportCell(it) }
                }
            }
            if (bestNeighbor != null) {
                Text(stringResource(R.string.diag_mr_best_neighbor), style = MaterialTheme.typography.labelMedium)
                MeasurementReportCell(bestNeighbor)
            }
            if (partialReport) Text(stringResource(R.string.diag_partial_decode),
                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
    }
}

@Composable
private fun MeasurementReportCell(cell: JSONObject) {
    val colors = MaterialTheme.colorScheme
    val rat = cell.optString("rat")
    val label = listOfNotNull(
        rat.takeIf(String::isNotBlank),
        cell.optInt("physCellId", -1).takeIf { it >= 0 }?.let { "PCI $it" },
        cell.optInt("servCellId", -1).takeIf { it >= 0 }?.let { "servCellId $it" },
    ).joinToString(" · ")
    Text(label, style = MaterialTheme.typography.labelMedium, color = colors.primary)
    val cellResults = cell.optJSONObject("cellResults")
    val groups = listOf(
        "SSB" to cellResults?.optJSONObject("resultsSSB-Cell"),
        "CSI-RS" to cellResults?.optJSONObject("resultsCSI-RS-Cell"),
        "" to cell.optJSONObject("measResult"),
    )
    for ((reference, result) in groups) {
        if (result == null) continue
        val values = listOf("RSRP" to "rsrp_index", "RSRQ" to "rsrq_index", "SINR" to "sinr_index")
            .mapNotNull { (metric, key) ->
                val index = result.optInt(key, -1)
                val value = result.reportedQuantity(key, rat, singleReading = true)
                when {
                    value != null -> DiagField(metric, "$index($value)")
                    index >= 0 -> DiagField(metric, stringResource(R.string.diag_quantity_index, index))
                    else -> null
                }
            }
        if (values.isNotEmpty()) {
            if (reference.isNotBlank()) Text(reference, style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant)
            for ((metric, value) in values) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(metric, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    Text(value, Modifier.weight(2.5f), style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
                }
            }
        }
    }
    val beams = cell.optJSONObject("rsIndexResults")
    if (beams != null) {
        val indexes = buildList {
            for ((key, prefix, indexKey) in listOf(
                Triple("resultsSSB-Indexes", "SSB", "ssb-Index"),
                Triple("resultsCSI-RS-Indexes", "CSI-RS", "csi-RS-Index"),
            )) {
                val list = beams.optJSONArray(key) ?: continue
                val ids = (0 until list.length()).mapNotNull { list.optJSONObject(it)?.opt(indexKey) }
                if (ids.isNotEmpty()) add("$prefix ${ids.joinToString(", ")}")
            }
        }
        if (indexes.isNotEmpty()) Text(indexes.joinToString(" · "), style = MaterialTheme.typography.labelSmall,
            color = colors.onSurfaceVariant)
    }
}

@Composable
private fun PacketText(body: String, modifier: Modifier = Modifier) {
    Text(body, modifier = modifier.fillMaxWidth(), fontSize = 13.sp, lineHeight = 17.sp,
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface)
}

private fun DiagRecord.messageTree(
    masked: String, unknownPaging: String, noFields: String, extension: String, partial: String,
    showPrivateFields: Boolean,
): String =
    buildString {
        if (type == "rrc") {
            val channel = data.optString("ch")
            appendLine(if (channel.isBlank()) "RRC" else "$channel-Message")
            val messageName = data.optString("msg")
            if (messageName.isNotBlank() && !data.has("measResults")) appendLine("  message : $messageName")
            if (channel == "PCCH" && messageName == "Paging") {
                val records = data.optJSONArray("paging_records")
                if (records == null) {
                    appendLine("    $unknownPaging")
                } else {
                    appendLine("    pagingRecordList [${records.length()}]")
                    for (i in 0 until records.length()) {
                        val entry = records.getJSONObject(i)
                        appendLine("      PagingRecord ${i + 1}")
                        appendLine("        ue-Identity: ${entry.optString("ue_identity_type")}")
                        val identity = entry.optString("ue_identity_value")
                        appendLine(
                            if (showPrivateFields && identity.isNotBlank()) "          ${wrapPrivateValue(identity, "          ")}"
                            else "          $masked",
                        )
                        for (key in listOf("accessType", "cn-Domain")) {
                            if (entry.has(key)) appendLine("        $key: ${entry.getString(key)}")
                        }
                    }
                    for (key in listOf("systemInfoModification", "etws-Indication")) {
                        if (data.optBoolean(key)) appendLine("    $key: true")
                    }
                    if (data.optBoolean("paging_extensions")) appendLine("    $extension")
                }
                return@buildString
            }
            val report = data.optJSONObject("measResults")
            if (report != null) {
                appendLine("  message : MeasurementReport")
                appendLine("    criticalExtensions : MeasurementReport-IEs")
                appendLine("      measResults")
                appendMeasurementReport(report, "        ", data.optString("rat") == "NR")
                if (report.optBoolean("partial")) appendLine("        $partial")
                return@buildString
            }
            if (!appendFields(data, "    ", messageMetadataKeys)) appendLine("    $noFields")
        } else {
            if (!appendFields(data, "", messageMetadataKeys)) appendLine(noFields)
        }
    }.trimEnd()

internal fun wrapPrivateValue(value: String, continuationPrefix: String = ""): String {
    val prefixLength = if (value.startsWith("0x", ignoreCase = true)) 2 else 0
    val prefix = value.take(prefixLength)
    val content = value.drop(prefixLength)
    return prefix + content.chunked(16).joinToString("\n$continuationPrefix")
}

private val privateValueToken = Regex("""(?i)(?<![0-9a-f])0x[0-9a-f]{17,}|(?<![0-9a-f])[0-9a-f]{17,}""")

internal fun wrapPrivateValues(tree: String): String = tree.lineSequence().joinToString("\n") { line ->
    val colon = line.indexOf(':')
    val limited = if (colon < 0) {
        line
    } else {
        val valueStart = colon + 1
        val value = line.substring(valueStart)
        val leadingWhitespace = value.takeWhile(Char::isWhitespace)
        val content = value.drop(leadingWhitespace.length)
        val continuationPrefix = line.takeWhile(Char::isWhitespace) + "  "
        line.substring(0, valueStart) + leadingWhitespace + wrapPrivateValue(content, continuationPrefix)
    }
    privateValueToken.replace(limited) { match -> wrapPrivateValue(match.value) }
}


private fun StringBuilder.appendMeasurementReport(report: JSONObject, indent: String, nr: Boolean) {
    appendLine("${indent}measId : ${report.optInt("measId")}")
    val servingKey = if (nr) "measResultServingMOList" else "measResultPCell"
    val serving = report.optJSONArray(servingKey)
    if (serving != null) {
        appendLine("$indent$servingKey")
        for (index in 0 until serving.length()) {
            val cell = serving.optJSONObject(index) ?: continue
            if (nr) {
                appendLine("$indent  MeasResultServMO")
                val servingIndent = "$indent    "
                cell.opt("servCellId")?.let { appendLine("${servingIndent}servCellId : $it") }
                appendLine("${servingIndent}measResultServingCell")
                appendReportCell(cell, "$servingIndent  ", "physCellId")
            }
            else {
                appendLine("$indent  MeasResultPCell")
                appendReportCell(cell, "$indent    ", "physCellId")
            }
        }
    }
    for ((key, pciLabel) in listOf("measResultListNR" to "physCellId",
        "measResultListEUTRA" to if (nr) "eutra-PhysCellId" else "physCellId")) {
        val neighbors = report.optJSONArray(key) ?: continue
        appendLine("$indent${if (nr) "measResultNeighCellsNR" else "measResultNeighCellsEUTRA"}")
        for (index in 0 until neighbors.length()) {
            val cell = neighbors.optJSONObject(index) ?: continue
            appendLine("$indent  ${if (key == "measResultListNR") "MeasResultNR" else "MeasResultEUTRA"}")
            appendReportCell(cell, "$indent    ", pciLabel)
        }
    }
    report.optJSONObject("measResultBestNeighCell")?.let {
        appendLine("$indent MeasResultBestNeighCell")
        appendReportCell(it, "$indent  ", "physCellId")
    }
}

private fun StringBuilder.appendReportCell(cell: JSONObject, indent: String, pciLabel: String) {
    cell.opt("physCellId")?.let { appendLine("$indent$pciLabel : $it") }
    val rat = cell.optString("rat")
    appendLine("${indent}measResult")
    val measurements = cell.optJSONObject("measResult")
    if (measurements != null) {
        appendReportQuantities(measurements, "$indent  ", rat)
    }
    cell.optJSONObject("cellResults")?.let { results ->
        appendLine("$indent  cellResults")
        for (key in listOf("resultsSSB-Cell", "resultsCSI-RS-Cell")) {
            val values = results.optJSONObject(key) ?: continue
            appendLine("$indent    $key")
            appendReportQuantities(values, "$indent      ", rat)
        }
    }
    cell.optJSONObject("rsIndexResults")?.let { beams ->
        appendLine("$indent  rsIndexResults")
        for ((listKey, indexKey, resultKey) in listOf(
            Triple("resultsSSB-Indexes", "ssb-Index", "ssb-Results"),
            Triple("resultsCSI-RS-Indexes", "csi-RS-Index", "csi-RS-Results"),
        )) {
            val list = beams.optJSONArray(listKey) ?: continue
            appendLine("$indent    $listKey [${list.length()}]")
            for (index in 0 until list.length()) {
                val beam = list.optJSONObject(index) ?: continue
                appendLine("$indent      [${index + 1}]")
                beam.opt(indexKey)?.let { appendLine("$indent        $indexKey : $it") }
                beam.optJSONObject(resultKey)?.let { values ->
                    appendLine("$indent        $resultKey")
                    appendReportQuantities(values, "$indent          ", rat)
                }
            }
        }
    }
}

private fun StringBuilder.appendReportQuantities(values: JSONObject, indent: String, rat: String) {
    for ((label, key) in listOf(
        "rsrp" to "rsrp_index",
        "rsrq" to "rsrq_index",
        "sinr" to "sinr_index",
    )) {
        val index = values.optInt(key, -1)
        if (index < 0) continue
        val quantity = values.reportedQuantity(key, rat, singleReading = true) ?: continue
        appendLine("$indent$label : $index($quantity)")
    }
}

private fun StringBuilder.appendFields(
    data: JSONObject, indent: String, excluded: Set<String> = emptySet(), rat: String = "",
): Boolean {
    val measurementRat = data.optString("rat", rat)
    var hasFields = false
    data.keys().forEach { key ->
        if (key !in excluded && !data.isNull(key)) {
            val quantity = if (measurementRat.isNotBlank()) data.reportedQuantity(key, measurementRat) else null
            if (quantity != null) {
                appendLine("$indent${key.substringBefore('_')}: $quantity (${data.optInt(key)})")
            } else {
                val label = fieldLabels[key] ?: key
                val value = if (key == "nas_message_type") data.optString(key).let { nasNames[it] ?: it } else data.get(key)
                appendField(label, key, value, indent, measurementRat)
            }
            hasFields = true
        }
    }
    return hasFields
}

private fun StringBuilder.appendField(label: String, key: String, value: Any, indent: String, rat: String) {
    when (value) {
        is JSONObject -> {
            appendLine("$indent$label")
            appendFields(value, "$indent  ", rat = rat)
        }
        is JSONArray -> {
            appendLine("$indent$label [${value.length()}]")
            for (i in 0 until value.length()) {
                if (!value.isNull(i)) appendField("[${i + 1}]", key, value.get(i), "$indent  ", rat)
            }
        }
        else -> appendLine("$indent$label: ${valueOf(key, value)}")
    }
}
