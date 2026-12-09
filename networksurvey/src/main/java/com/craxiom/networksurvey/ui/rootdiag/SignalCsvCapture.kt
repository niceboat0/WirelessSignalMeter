package com.craxiom.networksurvey.ui.rootdiag

import android.content.ContentResolver
import android.content.Context
import android.net.TrafficStats
import android.net.Uri
import android.os.Process
import android.os.SystemClock
import com.craxiom.networksurvey.util.CellularUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import timber.log.Timber
import java.io.IOException
import java.io.Writer

/**
 * What the signal page last resolved on screen: the RAT and SIM it shows and the serving
 * snapshot already merged with the Android API values. The capture uses it to pick the same
 * cell as the page; DIAG records are always read fresh from the collector state.
 */
internal data class SignalCaptureView(
    val rat: String?,
    val sim: Int,
    val serving: JSONObject?,
    val sinr: Double?,
    val plmn: String?,
    val at: Long = SystemClock.elapsedRealtime(),
)

internal sealed interface SignalCsvCaptureStatus {
    data object Idle : SignalCsvCaptureStatus

    data class Running(
        val fileName: String?,
        val startedAt: Long,
        val rows: Long,
        val intervalMs: Long,
        val fieldCount: Int,
    ) : SignalCsvCaptureStatus

    data class Finished(val fileName: String?, val rows: Long, val failed: Boolean) : SignalCsvCaptureStatus
}

/**
 * Writes one CSV row per interval from the signal page values. It runs in a process scope so a
 * capture keeps going while the user opens the speed test; it stops on the stop button or when
 * the main activity is finally destroyed, and the file is always closed in both cases.
 */
internal object SignalCsvCapture {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val state = MutableStateFlow<SignalCsvCaptureStatus>(SignalCsvCaptureStatus.Idle)
    val status: StateFlow<SignalCsvCaptureStatus> = state.asStateFlow()

    @Volatile
    private var view: SignalCaptureView? = null
    private var job: Job? = null

    val isRunning: Boolean get() = state.value is SignalCsvCaptureStatus.Running

    fun publishView(latest: SignalCaptureView) {
        view = latest
    }

    @Synchronized
    fun start(
        context: Context,
        uri: Uri,
        fileName: String?,
        fields: List<SignalCsvField>,
        intervalMs: Long,
        signal: StateFlow<RootSignalState>,
    ): Boolean {
        if (job?.isActive == true || fields.isEmpty()) return false
        val resolver = context.applicationContext.contentResolver
        val interval = SignalCsvFormat.clampInterval(intervalMs)
        val startedAt = SystemClock.elapsedRealtime()
        state.value = SignalCsvCaptureStatus.Running(fileName, startedAt, 0, interval, fields.size)
        val launched = scope.launch { capture(resolver, uri, fileName, fields.toList(), interval, signal, startedAt) }
        // A job cancelled before its body ran never reaches the finally block; settle its status here.
        launched.invokeOnCompletion {
            val current = state.value
            if (current is SignalCsvCaptureStatus.Running && current.startedAt == startedAt) {
                state.compareAndSet(current, SignalCsvCaptureStatus.Finished(fileName, current.rows, it != null &&
                    it !is CancellationException))
            }
        }
        job = launched
        return true
    }

    @Synchronized
    fun stop() {
        job?.cancel()
    }

    private suspend fun capture(
        resolver: ContentResolver,
        uri: Uri,
        fileName: String?,
        fields: List<SignalCsvField>,
        intervalMs: Long,
        signal: StateFlow<RootSignalState>,
        startedAt: Long,
    ) {
        var rows = 0L
        var failed = false
        var writer: Writer? = null
        try {
            val stream = resolver.openOutputStream(uri, "wt") ?: throw IOException("Cannot open $uri")
            val out = stream.bufferedWriter(Charsets.UTF_8)
            writer = out
            out.write(SignalCsvFormat.headerLine(fields))
            out.write("\r\n")
            out.flush()
            var traffic = AppTrafficSample.read()
            val running = SignalCsvCaptureStatus.Running(fileName, startedAt, 0, intervalMs, fields.size)
            while (currentCoroutineContext().isActive) {
                val wallTime = System.currentTimeMillis()
                val now = SystemClock.elapsedRealtime()
                val nextTraffic = AppTrafficSample.read()
                val app = nextTraffic.rateSince(traffic)
                traffic = nextTraffic
                val values = SignalCsvExtractor.extract(signal.value, view, now, app)
                out.write(SignalCsvFormat.rowLine(SignalCsvFormat.timestamp(wallTime), fields, values))
                out.write("\r\n")
                // One flush per row keeps what was written if the process is killed mid-capture.
                out.flush()
                rows++
                state.value = running.copy(rows = rows)
                delay(SignalCsvFormat.nextTickDelay(startedAt, SystemClock.elapsedRealtime(), intervalMs))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            failed = true
            Timber.w(error, "Signal CSV capture stopped after %d rows", rows)
        } finally {
            withContext(NonCancellable) {
                try {
                    writer?.close()
                } catch (error: IOException) {
                    failed = true
                    Timber.w(error, "Signal CSV capture could not close its file")
                }
                state.value = SignalCsvCaptureStatus.Finished(fileName, rows, failed)
            }
        }
    }
}

/** This app's own traffic, the same source as the APP row of the throughput card. */
private data class AppTrafficSample(val time: Long, val tx: Long, val rx: Long) {
    fun rateSince(previous: AppTrafficSample): Pair<Double?, Double?> {
        val elapsed = time - previous.time
        fun rate(current: Long, before: Long) =
            if (elapsed > 0 && before >= 0 && current >= before) (current - before) * 0.008 / elapsed else null
        return rate(tx, previous.tx) to rate(rx, previous.rx)
    }

    companion object {
        fun read(): AppTrafficSample {
            val uid = Process.myUid()
            return AppTrafficSample(SystemClock.elapsedRealtime(),
                TrafficStats.getUidTxBytes(uid), TrafficStats.getUidRxBytes(uid))
        }
    }
}

/**
 * Reads the capture columns from the collector state with the same selection rules as the
 * signal page: serving cell of the shown RAT and SIM, scheduling of the primary carrier (CC 0)
 * within the page's freshness window, and layer rates weighted over the last second.
 */
internal object SignalCsvExtractor {
    private const val VIEW_FRESH_MS = 3_000L
    private const val LIVE_SERVING_MS = 3_000L
    private const val SCHEDULE_SAMPLE_MS = 30_000L
    private const val LAYER_RATE_WINDOW_MS = 1_000L

    fun extract(
        signal: RootSignalState,
        view: SignalCaptureView?,
        now: Long,
        app: Pair<Double?, Double?>?,
    ): Map<SignalCsvField, String?> {
        val values = HashMap<SignalCsvField, String?>()
        app?.let { (ul, dl) ->
            values[SignalCsvField.UlAppMbps] = SignalCsvFormat.number(ul)
            values[SignalCsvField.DlAppMbps] = SignalCsvFormat.number(dl)
        }
        val freshView = view?.takeIf { now - it.at in 0..VIEW_FRESH_MS }
        val sim = view?.sim ?: signal.selectedSim
        val records = signal.records.filter { it.data.diagSim() == sim }.groupBy { it.type }
        val servingRows = records["serving"].orEmpty().filter { it.id !in signal.cachedMeasureIds }
        val liveRat = servingRows.groupBy { it.data.optString("rat") }.filter { (_, rows) ->
            rows.any { row ->
                val age = row.data.optLong("seen_age_ms", -1)
                age in 0..LIVE_SERVING_MS && now - row.receivedAt + age <= LIVE_SERVING_MS
            }
        }.keys.singleOrNull()
        val rat = (liveRat ?: view?.rat ?: servingRows.maxByOrNull { it.id }?.data?.optString("rat"))
            ?.takeIf { it == "LTE" || it == "NR" }
        if (rat == null) {
            values[SignalCsvField.Sim] = sim.takeIf { it > 0 }?.toString()
            return values
        }
        val nr = rat == "NR"
        val diag = servingRows.filter { it.data.optString("rat") == rat }.maxByOrNull { it.id }?.data
        val viewServing = freshView?.serving?.takeIf { freshView.rat == rat }
        val data = merge(diag, viewServing)
        val pci = data?.ch("pci")
        val arfcn = data?.ch("arfcn")

        values[SignalCsvField.Rat] = rat
        values[SignalCsvField.Sim] = sim.takeIf { it > 0 }?.toString()
        values[SignalCsvField.Pci] = pci?.toString()
        values[SignalCsvField.Arfcn] = arfcn?.toString()
        val band = data?.optInt("band", 0)?.takeIf { it > 0 } ?: arfcn?.let {
            if (nr) CellularUtils.downlinkNarfcnToBand(it) else CellularUtils.downlinkEarfcnToBand(it)
        }?.takeIf { it > 0 }
        values[SignalCsvField.Band] = band?.toString()
        val frequency = (if (nr) data?.num("freq_mhz") else null) ?: arfcn?.let {
            if (nr) CellularUtils.narfcnToFrequencyMhz(it) else CellularUtils.downlinkEarfcnToFrequencyMhz(it)
        }?.takeIf { it > 0 }
        values[SignalCsvField.FrequencyMhz] = SignalCsvFormat.number(frequency)
        values[SignalCsvField.BandwidthMhz] = SignalCsvFormat.number(data?.num("bw_mhz")?.takeIf { it in 1.4..400.0 }, 1)
        values[SignalCsvField.CellId] = data?.optLong("cid", 0)?.takeIf { it > 0 }?.toString()
        values[SignalCsvField.Tac] = data?.ch("tac")?.toString()
        values[SignalCsvField.Plmn] = freshView?.plmn?.filter(Char::isDigit)?.takeIf { it.length in 5..6 }
            ?: data?.let(::plmnOf)
        values[SignalCsvField.Rsrp] = SignalCsvFormat.number(data?.num("rsrp"))
        values[SignalCsvField.Rsrq] = SignalCsvFormat.number(data?.num("rsrq"))
        values[SignalCsvField.Sinr] = SignalCsvFormat.number(
            readHeadlineSinr(data, freshView?.sinr?.takeIf { viewServing != null }))
        values[SignalCsvField.Rssi] = SignalCsvFormat.number(data?.num("rssi"))
        values[SignalCsvField.TimingAdvance] = SignalCsvFormat.number(data?.num("ta"))
        values[SignalCsvField.Rrc] = records["rrc_state"].orEmpty().filter {
            it.data.optString("rat") == rat && it.data.ch("pci") == pci && it.data.ch("arfcn") == arfcn
        }.maxByOrNull { it.id }?.data?.optString("state")?.takeIf { it.isNotBlank() }

        if (pci != null && arfcn != null) {
            schedule(values, records, rat, pci, arfcn, data, now)
            throughput(values, records, rat, pci, arfcn, now)
        }
        return values
    }

    private fun schedule(
        values: MutableMap<SignalCsvField, String?>,
        records: Map<String, List<DiagRecord>>,
        rat: String,
        pci: Int,
        arfcn: Int,
        serving: JSONObject?,
        now: Long,
    ) {
        val nr = rat == "NR"
        val prefix = if (nr) "nr" else "lte"
        val snapshots = records["schedule_sample"].orEmpty().filter {
            it.data.optString("rat") == rat && it.data.ch("serving_pci") == pci &&
                it.data.ch("serving_arfcn") == arfcn && now - it.receivedAt <= SCHEDULE_SAMPLE_MS
        }
        fun pcell(suffix: String) = scheduleByCarrier(snapshots, "${prefix}_$suffix", now)
        val dlByCarrier = pcell("dl_sched")
        val ulByCarrier = pcell("ul_sched")
        val pdschByCarrier = pcell("pdsch")
        val down = dlByCarrier[0]?.data
        val up = ulByCarrier[0]?.data
        val ulTx = pcell("ul_tx")[0]?.data
        val feedback = pcell("csf")[0]?.data
        val antenna = pcell("rank")[0]?.data
        val pdsch = pdschByCarrier[0]?.data
        val grants = pcell("grants")[0]?.data
        values[SignalCsvField.ScheduledCarriers] = (dlByCarrier.keys + ulByCarrier.keys + pdschByCarrier.keys)
            .filter { it >= 0 }.size.takeIf { it > 0 }?.toString()

        val lteServingCqi = serving?.ch("cqi")?.takeIf {
            snapshots.none { it.data.optString("group") == "lte_csf" && it.data.optInt("cc", -1) == 0 }
        }
        values[SignalCsvField.DlCqi] = if (nr) SignalCsvFormat.number(feedback?.num("cqi_avg"))
            else (feedback?.ch("cqi") ?: lteServingCqi)?.toString()
        values[SignalCsvField.UlRank] = raw(up, "rank")
        values[SignalCsvField.DlRank] = if (nr) raw(feedback, "rank")
            else SignalCsvFormat.number(antenna?.num("rank_avg"), 1)
        values[SignalCsvField.UlMcs] = raw(if (nr) up else ulTx, "mcs_avg")
        values[SignalCsvField.DlMcs] = raw(down, "mcs_avg")
        values[SignalCsvField.UlRb] = raw(up, "rb_avg")
        values[SignalCsvField.DlRb] = raw(down, "rb_avg")
        values[SignalCsvField.UlRbPerSecond] = SignalCsvFormat.number(up.scheduledRbPerSecond(), 0)
        values[SignalCsvField.DlRbPerSecond] = SignalCsvFormat.number(down.scheduledRbPerSecond(), 0)
        values[SignalCsvField.UlModulation] = raw(up, "mod")
        values[SignalCsvField.DlModulation] = raw(down, "mod")
        values[SignalCsvField.UlLayers] = raw(up, "layers_avg")
        values[SignalCsvField.DlLayers] = raw(down, "layers_avg")
        values[SignalCsvField.UlGrantsPerSecond] = SignalCsvFormat.number(grants.grantsPerSecond("ul_grants"), 1)
        values[SignalCsvField.DlGrantsPerSecond] = SignalCsvFormat.number(grants.grantsPerSecond("dl_grants"), 1)
        values[SignalCsvField.DlBler] = SignalCsvFormat.number(down?.num("bler_pct") ?: pdsch?.num("bler_pct"))
        values[SignalCsvField.UlRetransmission] = SignalCsvFormat.number(
            if (nr) up?.num("bler_pct") else ulTx?.num("retx_pct") ?: up?.num("retx_pct"))
        values[SignalCsvField.DlHarqRetransmission] = SignalCsvFormat.number(pdsch?.num("retx_pct"))
        values[SignalCsvField.UlPcellPhyMbps] = SignalCsvFormat.number(up?.num(if (nr) "ul_mbps" else "phy_tb_mbps"))
        values[SignalCsvField.DlPcellPhyMbps] = SignalCsvFormat.number(
            if (nr) nrDlPhyMbps(pdsch?.num("phy_tb_mbps"), down?.num("phy_tb_mbps")) else down?.num("phy_tb_mbps"))

        val pcellPower = snapshots.filter { it.data.ch("cc") == 0 && !it.isEstimated() }
        fun latestGroup(suffix: String) = pcellPower.filter { it.data.optString("group") == "${prefix}_$suffix" }
            .maxByOrNull { it.id }?.data
        val pusch = latestGroup("ul_pwr:pusch")
        val pucch = if (nr) latestGroup("ul_pwr:pucch") else
            latestGroup("pucch_tx:pucch") ?: latestGroup("pucch_power:pucch") ?: latestGroup("ul_tx:pucch")
        values[SignalCsvField.PuschPower] = SignalCsvFormat.number(
            pusch?.num("pusch_dbm") ?: latestGroup("ul_sched")?.num("pusch_dbm"))
        values[SignalCsvField.PucchPower] = SignalCsvFormat.number(pucch?.num("pucch_dbm"))
    }

    private fun throughput(
        values: MutableMap<SignalCsvField, String?>,
        records: Map<String, List<DiagRecord>>,
        rat: String,
        pci: Int,
        arfcn: Int,
        now: Long,
    ) {
        val nr = rat == "NR"
        fun fresh(record: DiagRecord) = now - record.receivedAt in 0..THROUGHPUT_FRESH_MS
        fun matchesLte(record: DiagRecord) = record.data.ch("pci") == pci && record.data.ch("earfcn") == arfcn
        fun recent(type: String) = records[type]?.maxByOrNull { it.id }?.takeIf {
            fresh(it) && when {
                type.startsWith("lte_") -> matchesLte(it)
                it.data.has("pci") -> it.data.ch("pci") == pci && it.data.ch("arfcn") == arfcn
                else -> true
            }
        }
        fun rate(layer: String, direction: String): Double? {
            val samples = records["layer_throughput"].orEmpty().filter {
                it.data.optString("rat") == rat && it.data.optString("layer") == layer &&
                    it.data.optString("dir") == direction && fresh(it) &&
                    (nr || !it.data.has("pci") || matchesLte(it))
            }
            val weighted = samples.filter { now - it.receivedAt <= LAYER_RATE_WINDOW_MS }.mapNotNull { record ->
                val dt = record.data.num("dt_ms")?.takeIf { it in 1.0..20_000.0 } ?: return@mapNotNull null
                val mbps = record.data.num("mbps") ?: return@mapNotNull null
                dt to mbps
            }
            if (weighted.isNotEmpty()) {
                val span = weighted.sumOf { it.first }
                if (span > 0) return weighted.sumOf { it.first * it.second } / span
            }
            return samples.maxByOrNull { it.id }?.data?.num("mbps")
        }
        fun reported(type: String, field: String, entries: String? = null): Double? {
            val report = recent(type) ?: return null
            if (entries == null) return report.data.num(field)
            val rows = report.data.objectList(entries)
            val matching = if (type == "nr_dl_sched" && !report.data.has("pci")) rows.filter {
                it.optInt("cc", -1) == 0 && it.ch("pci") == pci && it.ch("arfcn") == arfcn
            } else rows
            return matching.mapNotNull { it.num(field) }.takeIf { it.isNotEmpty() }?.sum()
        }
        val phyUl = if (nr) reported("nr_ul_sched", "ul_mbps") else reported("lte_ul_sched", "phy_tb_mbps", "cc")
        val phyDl = if (nr) nrDlPhyMbps(
            reported("nr_pdsch", "phy_tb_mbps", "recs"),
            reported("nr_dl_sched", "phy_tb_mbps", "cc"),
        ) else reported("lte_dl_sched", "phy_tb_mbps", "cc")
        val macUlStats = rate("MAC", "UL")
        val macUl = macUlStats ?: if (nr) reported("nr_mac_ul_window", "mac_new_tb_mbps") else null
        val macDlStats = rate("MAC", "DL") ?: if (nr) reported("nr_pdsch", "mac_mbps", "recs") else null
        val macDl = macDlStats ?: if (nr)
            reported("nr_pdsch", "mbps", "recs") ?: reported("nr_dl_sched", "mac_crc_tb_mbps", "cc")
        else reported("lte_dl_sched", "mac_crc_tb_mbps", "cc")
        values[SignalCsvField.UlPdcpMbps] = SignalCsvFormat.number(rate("PDCP", "UL"))
        values[SignalCsvField.DlPdcpMbps] = SignalCsvFormat.number(rate("PDCP", "DL"))
        values[SignalCsvField.UlRlcMbps] = SignalCsvFormat.number(rate("RLC", "UL"))
        values[SignalCsvField.DlRlcMbps] = SignalCsvFormat.number(rate("RLC", "DL"))
        values[SignalCsvField.UlMacMbps] = SignalCsvFormat.number(macUl)
        values[SignalCsvField.DlMacMbps] = SignalCsvFormat.number(macDl)
        values[SignalCsvField.UlPhyMbps] = SignalCsvFormat.number(phyUl)
        values[SignalCsvField.DlPhyMbps] = SignalCsvFormat.number(phyDl)
    }

    /** Fresh DIAG values win; the page's Android API values only fill keys DIAG lacks for the same cell. */
    private fun merge(diag: JSONObject?, page: JSONObject?): JSONObject? {
        if (diag == null) return page
        if (page == null || page.ch("pci") != diag.ch("pci") || page.ch("arfcn") != diag.ch("arfcn")) return diag
        val merged = JSONObject(diag.toString())
        val keys = page.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (!merged.has(key) || merged.isNull(key)) merged.put(key, page.opt(key))
        }
        return merged
    }

    private fun plmnOf(data: JSONObject): String? {
        val mcc = data.optInt("mcc", -1)
        val mnc = data.optInt("mnc", -1)
        if (mcc !in 1..999 || mnc !in 0..999) return null
        val digits = if (data.optInt("mnc_digits", -1) == 3) 3 else 2
        return mcc.toString().padStart(3, '0') + mnc.toString().padStart(digits, '0')
    }

    /** A decoded number or string exactly as the collector reported it. */
    private fun raw(data: JSONObject?, key: String): String? {
        if (data == null || !data.has(key) || data.isNull(key)) return null
        return when (val value = data.opt(key)) {
            is Number -> SignalCsvFormat.number(value.toDouble())
            is String -> value.takeIf { it.isNotBlank() }
            else -> null
        }
    }

    private fun JSONObject.num(key: String): Double? =
        if (has(key) && !isNull(key)) optDouble(key).takeIf { it.isFinite() } else null

    private fun JSONObject.ch(key: String): Int? = optInt(key, -1).takeIf { it >= 0 }

    private fun JSONObject.objectList(key: String): List<JSONObject> {
        val array = optJSONArray(key) ?: return emptyList()
        return (0 until array.length()).mapNotNull(array::optJSONObject)
    }
}
