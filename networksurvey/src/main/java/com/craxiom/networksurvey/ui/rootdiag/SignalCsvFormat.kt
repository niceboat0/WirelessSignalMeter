package com.craxiom.networksurvey.ui.rootdiag

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Which part of the signal page a capture column comes from. */
internal enum class SignalCsvGroup { Cell, Scheduling, Throughput }

/**
 * One column the signal-page CSV capture can write. [key] is the stable id kept in
 * preferences; [header] is the CSV column name and never changes once released.
 */
internal enum class SignalCsvField(val key: String, val header: String, val group: SignalCsvGroup) {
    Rat("rat", "RAT", SignalCsvGroup.Cell),
    Sim("sim", "SIM", SignalCsvGroup.Cell),
    Pci("pci", "PCI", SignalCsvGroup.Cell),
    Arfcn("arfcn", "ARFCN", SignalCsvGroup.Cell),
    Band("band", "Band", SignalCsvGroup.Cell),
    FrequencyMhz("freq_mhz", "Freq_MHz", SignalCsvGroup.Cell),
    BandwidthMhz("bw_mhz", "BW_MHz", SignalCsvGroup.Cell),
    CellId("cell_id", "CellID", SignalCsvGroup.Cell),
    Tac("tac", "TAC", SignalCsvGroup.Cell),
    Plmn("plmn", "PLMN", SignalCsvGroup.Cell),
    Rsrp("rsrp", "RSRP_dBm", SignalCsvGroup.Cell),
    Rsrq("rsrq", "RSRQ_dB", SignalCsvGroup.Cell),
    Sinr("sinr", "SINR_dB", SignalCsvGroup.Cell),
    Rssi("rssi", "RSSI_dBm", SignalCsvGroup.Cell),
    TimingAdvance("ta", "TA", SignalCsvGroup.Cell),
    Rrc("rrc", "RRC", SignalCsvGroup.Cell),
    PuschPower("pusch_dbm", "PUSCH_TxPower_dBm", SignalCsvGroup.Cell),
    PucchPower("pucch_dbm", "PUCCH_TxPower_dBm", SignalCsvGroup.Cell),

    ScheduledCarriers("sched_cc", "Sched_CC_Count", SignalCsvGroup.Scheduling),
    DlCqi("dl_cqi", "DL_CQI", SignalCsvGroup.Scheduling),
    UlRank("ul_rank", "UL_Rank", SignalCsvGroup.Scheduling),
    DlRank("dl_rank", "DL_Rank", SignalCsvGroup.Scheduling),
    UlMcs("ul_mcs", "UL_MCS", SignalCsvGroup.Scheduling),
    DlMcs("dl_mcs", "DL_MCS", SignalCsvGroup.Scheduling),
    UlRb("ul_rb", "UL_RB", SignalCsvGroup.Scheduling),
    DlRb("dl_rb", "DL_RB", SignalCsvGroup.Scheduling),
    UlRbPerSecond("ul_rb_s", "UL_RB_per_s", SignalCsvGroup.Scheduling),
    DlRbPerSecond("dl_rb_s", "DL_RB_per_s", SignalCsvGroup.Scheduling),
    UlModulation("ul_mod", "UL_Modulation", SignalCsvGroup.Scheduling),
    DlModulation("dl_mod", "DL_Modulation", SignalCsvGroup.Scheduling),
    UlLayers("ul_layers", "UL_Layers", SignalCsvGroup.Scheduling),
    DlLayers("dl_layers", "DL_Layers", SignalCsvGroup.Scheduling),
    UlGrantsPerSecond("ul_grants_s", "UL_Grant_per_s", SignalCsvGroup.Scheduling),
    DlGrantsPerSecond("dl_grants_s", "DL_Grant_per_s", SignalCsvGroup.Scheduling),
    DlBler("dl_bler", "DL_BLER_pct", SignalCsvGroup.Scheduling),
    UlRetransmission("ul_retx", "UL_Retx_pct", SignalCsvGroup.Scheduling),
    DlHarqRetransmission("dl_harq_retx", "DL_HARQ_Retx_pct", SignalCsvGroup.Scheduling),
    UlPcellPhyMbps("ul_pcell_phy", "UL_PCell_PHY_Mbps", SignalCsvGroup.Scheduling),
    DlPcellPhyMbps("dl_pcell_phy", "DL_PCell_PHY_Mbps", SignalCsvGroup.Scheduling),

    UlAppMbps("ul_app", "UL_APP_Mbps", SignalCsvGroup.Throughput),
    DlAppMbps("dl_app", "DL_APP_Mbps", SignalCsvGroup.Throughput),
    UlPdcpMbps("ul_pdcp", "UL_PDCP_Mbps", SignalCsvGroup.Throughput),
    DlPdcpMbps("dl_pdcp", "DL_PDCP_Mbps", SignalCsvGroup.Throughput),
    UlRlcMbps("ul_rlc", "UL_RLC_Mbps", SignalCsvGroup.Throughput),
    DlRlcMbps("dl_rlc", "DL_RLC_Mbps", SignalCsvGroup.Throughput),
    UlMacMbps("ul_mac", "UL_MAC_Mbps", SignalCsvGroup.Throughput),
    DlMacMbps("dl_mac", "DL_MAC_Mbps", SignalCsvGroup.Throughput),
    UlPhyMbps("ul_phy", "UL_PHY_Mbps", SignalCsvGroup.Throughput),
    DlPhyMbps("dl_phy", "DL_PHY_Mbps", SignalCsvGroup.Throughput);

    companion object {
        private val byKey = entries.associateBy { it.key }
        fun fromKey(key: String): SignalCsvField? = byKey[key]

        // Kept in declaration order, the order parseFields returns and columns are written in,
        // so a default selection survives a save and reload unchanged.
        val DEFAULTS: List<SignalCsvField> = setOf(
            Rat, Pci, Arfcn, Band, Rsrp, Rsrq, Sinr,
            DlCqi, DlRank, DlMcs, UlMcs, DlRb, UlRb, DlBler,
            DlAppMbps, UlAppMbps, DlPhyMbps, UlPhyMbps,
        ).let { chosen -> entries.filter { it in chosen } }
    }
}

/** Device position written on every row; a row without a usable fix leaves these cells empty. */
internal data class CsvLocation(
    val latitude: Double,
    val longitude: Double,
    val altitudeM: Double? = null,
    val accuracyM: Double? = null,
    val speedMps: Double? = null,
)

internal object SignalCsvFormat {
    const val TIMESTAMP_HEADER = "Timestamp"
    /** Fixed columns right after the timestamp, independent of the chosen fields. */
    val LOCATION_HEADERS = listOf("Latitude", "Longitude", "Altitude_m", "Accuracy_m", "Speed_mps")
    /** Same limits as the task map samples: a fix older than 10 s or worse than 100 m is not written. */
    const val LOCATION_MAX_AGE_MS = 10_000L
    const val LOCATION_MAX_ACCURACY_M = 100.0
    const val DEFAULT_INTERVAL_MS = 1_000L
    const val MIN_INTERVAL_MS = 100L
    const val MAX_INTERVAL_MS = 3_600_000L
    val INTERVAL_PRESETS_MS = listOf(500L, 1_000L, 2_000L, 5_000L)

    /** Local wall time with offset and milliseconds, for example 2026-12-09T12:33:01.120+08:00. */
    private val timestampFormat: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.ROOT)

    fun timestamp(epochMillis: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        timestampFormat.format(Instant.ofEpochMilli(epochMillis).atZone(zone))

    /** RFC 4180: quote a value holding a comma, quote, CR or LF, doubling inner quotes. */
    fun escape(value: String): String {
        val needsQuotes = value.any { it == ',' || it == '"' || it == '\n' || it == '\r' }
        return if (needsQuotes) "\"" + value.replace("\"", "\"\"") + "\"" else value
    }

    fun headerLine(fields: List<SignalCsvField>): String =
        (listOf(TIMESTAMP_HEADER) + LOCATION_HEADERS + fields.map { it.header }).joinToString(",") { escape(it) }

    /** A missing value is an empty cell, never a placeholder such as "-". */
    fun rowLine(
        timestamp: String,
        location: CsvLocation?,
        fields: List<SignalCsvField>,
        values: Map<SignalCsvField, String?>,
    ): String = (listOf(timestamp) + locationCells(location) + fields.map { field -> cleanValue(values[field]) })
        .joinToString(",") { escape(it) }

    /** WGS84 degrees with 7 decimals (about 1 cm); altitude, accuracy and speed only when the fix has them. */
    fun locationCells(location: CsvLocation?): List<String> {
        if (location == null) return List(LOCATION_HEADERS.size) { "" }
        return listOf(
            number(location.latitude, 7).orEmpty(),
            number(location.longitude, 7).orEmpty(),
            number(location.altitudeM, 1).orEmpty(),
            number(location.accuracyM, 1).orEmpty(),
            number(location.speedMps, 2).orEmpty(),
        )
    }

    /**
     * A fix usable for one row: valid coordinates, at most [LOCATION_MAX_AGE_MS] old at the row time,
     * and a reported accuracy within [LOCATION_MAX_ACCURACY_M]. Anything else leaves the row unlocated.
     */
    fun usableLocation(
        latitude: Double,
        longitude: Double,
        altitudeM: Double?,
        accuracyM: Double?,
        speedMps: Double?,
        ageMs: Long,
    ): CsvLocation? {
        if (!latitude.isFinite() || !longitude.isFinite()) return null
        if (latitude !in -90.0..90.0 || longitude !in -180.0..180.0) return null
        if (ageMs !in 0..LOCATION_MAX_AGE_MS) return null
        if (accuracyM == null || !accuracyM.isFinite() || accuracyM < 0.0 || accuracyM > LOCATION_MAX_ACCURACY_M) return null
        return CsvLocation(latitude, longitude, altitudeM?.takeIf { it.isFinite() }, accuracyM,
            speedMps?.takeIf { it.isFinite() && it >= 0.0 })
    }

    fun cleanValue(value: String?): String {
        val trimmed = value?.trim().orEmpty()
        return if (trimmed == SIGNAL_UNAVAILABLE || trimmed == "—" || trimmed == "–" || trimmed == "?") "" else trimmed
    }

    /** Numbers use '.' regardless of locale; whole values drop the fraction. */
    fun number(value: Double?, decimals: Int = 2): String? {
        if (value == null || !value.isFinite()) return null
        val rounded = String.format(Locale.ROOT, "%.${decimals}f", value)
        return if (decimals == 0 || !rounded.contains('.')) rounded
        else rounded.trimEnd('0').trimEnd('.').let { if (it == "-0") "0" else it }
    }

    fun serializeFields(fields: Collection<SignalCsvField>): String =
        SignalCsvField.entries.filter { it in fields }.joinToString(",") { it.key }

    /** Unknown keys are dropped. A null or blank value means "never chosen" and gives the defaults. */
    fun parseFields(serialized: String?): List<SignalCsvField> {
        if (serialized == null) return SignalCsvField.DEFAULTS
        val chosen = serialized.split(',').mapNotNull { SignalCsvField.fromKey(it.trim()) }.toSet()
        if (chosen.isEmpty()) return SignalCsvField.DEFAULTS
        return SignalCsvField.entries.filter { it in chosen }
    }

    /** Seconds typed by the user ("0.5", "2", "1,5") to milliseconds within the allowed range. */
    fun parseIntervalSeconds(text: String): Long? {
        val seconds = text.trim().replace(',', '.').toDoubleOrNull() ?: return null
        if (!seconds.isFinite() || seconds <= 0.0) return null
        val millis = Math.round(seconds * 1_000.0)
        return millis.takeIf { it in MIN_INTERVAL_MS..MAX_INTERVAL_MS }
    }

    fun clampInterval(millis: Long): Long =
        if (millis in MIN_INTERVAL_MS..MAX_INTERVAL_MS) millis else DEFAULT_INTERVAL_MS

    fun intervalLabel(millis: Long): String = number(millis / 1_000.0, 3) + " s"

    /**
     * Delay until the next tick on a fixed grid from [startedAt]. A late tick skips the slots it
     * missed instead of writing a burst of rows.
     */
    fun nextTickDelay(startedAt: Long, now: Long, intervalMs: Long): Long {
        if (now < startedAt) return startedAt - now
        val elapsed = now - startedAt
        val next = (elapsed / intervalMs + 1) * intervalMs
        return next - elapsed
    }
}
