package com.craxiom.networksurvey.ui.rootdiag

import android.app.Application
import android.os.SystemClock
import android.os.Build
import android.net.Uri
import android.widget.Toast
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.craxiom.networksurvey.BuildConfig
import com.craxiom.networksurvey.db.SurveyTaskStore
import com.craxiom.networksurvey.db.TaskDiagnosticArchive
import com.craxiom.networksurvey.db.TaskLocationCapture
import com.craxiom.networksurvey.db.TestTaskRecovery
import com.craxiom.networksurvey.db.recallSurveyLocationMode
import com.craxiom.networksurvey.db.recallSurveyRecordingFormat
import com.craxiom.networksurvey.db.recallTaskCsvConfig
import com.craxiom.networksurvey.db.rememberSurveyRecordingFormat
import com.craxiom.networksurvey.db.toJson
import com.craxiom.networksurvey.model.SurveyEvent
import com.craxiom.networksurvey.model.SurveyTask
import com.craxiom.networksurvey.model.ownsDiagnostic
import com.craxiom.networksurvey.R
import com.craxiom.networksurvey.fragments.model.CellularViewModel
import com.craxiom.networksurvey.model.CellularProtocol
import com.craxiom.networksurvey.model.AndroidNrCarriers
import com.craxiom.networksurvey.model.NrCarrier
import com.craxiom.networksurvey.ui.cellular.CellularChartViewModel
import com.craxiom.networksurvey.util.AndroidLteSinrReader
import com.craxiom.networksurvey.util.AppLogger
import com.craxiom.networksurvey.util.DiagJournal
import com.craxiom.networksurvey.util.FramePerformanceDiagnostics
import com.craxiom.networksurvey.util.LteSinrUtils
import com.craxiom.networksurvey.services.CaptureServiceNotification
import com.craxiom.networksurvey.services.RootDiagCollectorService
import com.craxiom.networksurvey.services.TaskReplayController
import com.craxiom.networksurvey.ui.bandlock.BandLockProfile
import com.craxiom.networksurvey.ui.bandlock.LockSupportLevel
import com.craxiom.networksurvey.ui.bandlock.QmiLockRunner
import com.craxiom.networksurvey.util.DeviceSoc
import android.Manifest
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlin.coroutines.coroutineContext
import org.json.JSONObject
import org.json.JSONArray
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal enum class RootDiagStatus {
    Checking, Unavailable, Denied, Starting, Unsupported, Running, Stopped,
}

/**
 * Raw signaling PDU the collector attached as `pdu_hex` (#56). It holds unmasked
 * identities, so [take] lifts it off the JSON before anything journals, exports or
 * persists the record, and the bytes live only on the in-memory [DiagRecord].
 * Kept as bytes rather than a hex String: a JVM String costs four bytes per PDU byte.
 */
internal class RawPdu(val bytes: ByteArray, val truncated: Boolean) {
    fun hex(): String {
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xff
            out[i * 2] = HEX_DIGITS[v ushr 4]
            out[i * 2 + 1] = HEX_DIGITS[v and 0x0f]
        }
        return String(out)
    }

    override fun equals(other: Any?): Boolean =
        other is RawPdu && truncated == other.truncated && bytes.contentEquals(other.bytes)

    override fun hashCode(): Int = 31 * bytes.contentHashCode() + truncated.hashCode()

    companion object {
        private const val HEX_DIGITS = "0123456789abcdef"

        /** Removes `pdu_hex` / `pdu_truncated` from [value] and returns the decoded bytes. */
        fun take(value: JSONObject): RawPdu? {
            val hex = value.remove("pdu_hex") as? String
            val truncated = value.remove("pdu_truncated") == true
            if (hex.isNullOrEmpty() || hex.length % 2 != 0) return null
            val bytes = ByteArray(hex.length / 2)
            for (i in bytes.indices) {
                val hi = Character.digit(hex[i * 2], 16)
                val lo = Character.digit(hex[i * 2 + 1], 16)
                if (hi < 0 || lo < 0) return null
                bytes[i] = ((hi shl 4) or lo).toByte()
            }
            return RawPdu(bytes, truncated)
        }
    }
}

internal class DciGapTracker {
    private data class Marker(val time: Long, val sim: Int, val epoch: Long, val name: String)
    private val transitions = ArrayDeque<Marker>()
    private val observations = ArrayDeque<Marker>()

    fun onRrc(record: JSONObject) {
        val time = record.optLong("callback_mono_ms")
        if (time <= 0 || !record.has("subscription_epoch")) return
        val name = record.optString("msg")
        val history = when (name) {
            "rrcRelease", "rrcConnectionRelease", "rrcSetupComplete", "rrcConnectionSetupComplete",
            "rrcResumeComplete", "rrcConnectionResumeComplete", "rrcReestablishmentComplete",
            "rrcConnectionReestablishmentComplete" -> transitions
            "measurementReport", "Paging", "paging" -> observations
            else -> return
        }
        if (history.size >= 64) history.removeFirst()
        history.addLast(Marker(time, record.diagSim(), record.optLong("subscription_epoch"), name))
    }

    fun annotate(gap: JSONObject) {
        val start = if (gap.optString("phase") == "quiet") gap.optLong("dci_last_log_mono_ms")
        else {
            val duration = gap.optLong("dci_log_last_gap_ms")
            if (duration < 2000) return
            gap.optLong("dci_resume_mono_ms") - duration
        }
        if (start <= 0) return
        gap.put("gap_start_mono_ms", start)
        val sim = gap.optInt("diagnostic_sim", -1)
        if (sim !in 0..2 || !gap.has("subscription_epoch")) return
        val epoch = gap.optLong("subscription_epoch")
        // A release may lead to INACTIVE. Preserve the message without inferring radio state.
        fun latest(history: Collection<Marker>) = history.asSequence()
            .filter { it.sim == sim && it.epoch == epoch && it.time <= start }
            .maxByOrNull { it.time }
        val prior = latest(transitions) ?: latest(observations) ?: return
        gap.put("rrc_before_gap", prior.name).put("rrc_before_gap_age_ms", start - prior.time)
    }

    private var count = 0L
    private var silent = false

    fun observe(status: JSONObject): String? {
        val age = status.optLong("dci_log_age_ms", -1)
        if (age < 0) return null
        val gaps = status.optLong("dci_log_gaps_2s")
        val quiet = age >= 2000
        val phase = when {
            gaps > count && quiet -> "resumed_then_quiet"
            gaps > count || (silent && !quiet) -> "resumed"
            quiet && !silent -> "quiet"
            else -> null
        }
        count = gaps
        silent = quiet
        return phase
    }
}

internal data class DiagRecord(
    val id: Long, val receivedAt: Long, val data: JSONObject,
    val taskId: String? = if (data.isNull("task_id")) null else data.optString("task_id").takeIf(String::isNotBlank),
    val clockId: String? = if (data.isNull("clock_id")) null else data.optString("clock_id").takeIf(String::isNotBlank),
    val rawPdu: RawPdu? = null,
    val rawText: String? = null,
    val replayTime: Long? = null,
) {
    val type = data.optString("type")
    val source = data.optString("src")
    val time = data.optLong("t")
    val decodedTree = data.optString("decoded_tree")
}

private class PublishStageTiming {
    private var calls = 0L
    private var wallMs = 0L
    private var maxMs = 0L
    private var overBudget = 0L

    fun record(durationMs: Long) {
        calls++
        wallMs += durationMs
        maxMs = maxOf(maxMs, durationMs)
        if (durationMs > 16L) overBudget++
    }

    fun snapshot() = JSONObject()
        .put("calls", calls)
        .put("wall_ms", wallMs)
        .put("max_ms", maxMs)
        .put("over_16ms", overBudget)
}

internal data class RootSignalState(
    val status: RootDiagStatus = RootDiagStatus.Checking,
    val records: List<DiagRecord> = emptyList(),
    val errorCode: Int? = null,
    val errorDetails: List<String> = emptyList(),
    val cachedMeasureIds: Set<Long> = emptySet(),
    val failureReason: String? = null,
    val nrCarriers: List<NrCarrier> = emptyList(),
    val hasModemPackets: Boolean = false,
    val modemWaitTimedOut: Boolean = false,
    val lastNeighborMeasurementAt: Map<String, Long> = emptyMap(),
    /* DCI subscription: 0 untagged, 1/2 mapped, -1 unresolved (never another SIM). */
    val selectedSim: Int = 0,
    /* The collector's DCI extended header names each record's subscription. */
    val simTagged: Boolean = false,
    val simReception: Map<Int, DiagSimReception> = emptyMap(),
    val subscriptionEpoch: Long = 0,
    val replayElapsedMs: Long? = null,
) {
    fun hasLiveServingCell(protocol: String?, now: Long): Boolean =
        records.any { matchesLiveServing(it, protocol, now) && it.hasLiveSignalMeasurement(now) }

    private fun matchesLiveServing(record: DiagRecord, protocol: String?, now: Long): Boolean {
        if (status != RootDiagStatus.Running) return false
        if (record.type != "serving" || record.id in cachedMeasureIds) return false
        if (record.data.has("subscription_epoch") &&
            record.data.optLong("subscription_epoch") != subscriptionEpoch) return false
        if (selectedSim == -1 || selectedSim > 0 && record.data.diagSim() != selectedSim) return false
        val rat = record.data.optString("rat")
        val age = record.data.optLong("seen_age_ms", -1)
        return (protocol == null || protocol == "NONE" || protocol == rat) &&
            (rat == "LTE" || rat == "NR") && record.data.optInt("pci", -1) >= 0 &&
            record.data.optInt("arfcn", -1) >= 0 && age >= 0 &&
            now - record.receivedAt + age in 0..DIAG_SERVING_TIMEOUT_MS
    }

    fun fallbackReason(protocol: String?, now: Long): String = when {
        status != RootDiagStatus.Running -> "collector_${status.name.lowercase()}"
        selectedSim == -1 -> if (simTagged) "subscription_mapping_unavailable" else "subscription_tags_unavailable"
        protocol in setOf("GSM", "UMTS", "CDMA") -> "android_rat"
        hasLiveServingCell(protocol, now) -> "diag_live"
        records.any { matchesLiveServing(it, protocol, now) } -> "selected_measurement_unavailable"
        simReception[selectedSim]?.let { it.lastPacketAt != null || it.lastRecordAt != null } != true ->
            "selected_subscription_no_data"
        records.any { it.type == "serving" && it.data.diagSim() == selectedSim } -> "selected_serving_stale"
        else -> "selected_serving_unavailable"
    }
}

/** A paging identity heartbeat must not keep old or missing signal measurements live. */
internal fun DiagRecord.hasLiveSignalMeasurement(now: Long): Boolean {
    if (data.optDouble("rsrp") !in -160.0..-20.0) return false
    val age = data.optLong("meas_age_ms", data.optLong("seen_age_ms", -1))
    return age >= 0 && now - receivedAt + age in 0..DIAG_SERVING_TIMEOUT_MS
}

internal fun DiagRecord.startsLiveServing(previous: DiagRecord?): Boolean {
    if (type != "serving") return false
    val now = receivedAt
    fun DiagRecord.ready(): Boolean {
        val age = data.optLong("seen_age_ms", -1)
        return data.optInt("pci", -1) >= 0 && data.optInt("arfcn", -1) >= 0 &&
            age >= 0 && now - receivedAt + age in 0..DIAG_SERVING_TIMEOUT_MS && hasLiveSignalMeasurement(now)
    }
    return ready() && previous?.ready() != true
}

internal enum class QmdlPhase { Idle, Starting, Recording, Stopping }
internal enum class QmdlResult { Saved, Limited, Interrupted, Empty, Error }
internal const val NR_RX_SAMPLE_TIMEOUT = 4_000L
internal const val DIAG_MEASUREMENT_TIMEOUT_MS = 30_000L

internal data class QmdlState(
    val phase: QmdlPhase = QmdlPhase.Idle,
    val packets: Long = 0,
    val bytes: Long = 0,
    val hasRecording: Boolean = false,
    val segments: Int = 0,
    val format: DiagLogFormat = DiagLogFormat.Qmdl,
    val result: QmdlResult? = null,
    val recovering: Boolean = false,
    val errorCode: Int? = null,
    val sessionId: String? = null,
    val fileOpen: Boolean = false,
    val persistedBytes: Long = 0,
    val maskDone: Boolean = false,
    val maskAccepted: Int = 0,
    val maskRejected: Int = 0,
    val currentSegment: Int = 0,
    /** Dual-SIM recording opened unfiltered because the default data card's modem subscription was unknown. */
    val allSimsFallback: Boolean = false,
    val primarySimUnavailable: Boolean = false,
    /** Stopped automatically because free space fell below RecordingSpaceMonitor.THRESHOLD_BYTES. */
    val lowSpaceStopped: Boolean = false,
    /** Native raw-recording queue drops (dropped_records) in this recording. */
    val droppedRecords: Long = 0,
) {
    val ready: Boolean get() = phase == QmdlPhase.Recording && fileOpen &&
        packets > 0 && persistedBytes > 0 && errorCode == null
}

internal data class RecordingExportPlan(
    val files: List<File>,
    val suggestedName: String,
    val zip: Boolean,
    val segments: Int = files.size,
)

/** Air files plus the location sidecars that share their names. No air file means nothing to export. */
internal fun recordingExportPlan(airFiles: List<File>, sidecars: List<File>, stamp: String): RecordingExportPlan? {
    if (airFiles.isEmpty()) return null
    val extra = sidecars.filter { side -> airFiles.none { it.absolutePath == side.absolutePath } }
    val files = airFiles + extra
    val zip = files.size > 1
    val name = if (zip) "wireless-$stamp-logs.zip" else "wireless-$stamp.${files[0].extension}"
    return RecordingExportPlan(files, name, zip, airFiles.size)
}

class RootDiagViewModel internal constructor(
    application: Application,
    private val captureIo: CoroutineDispatcher,
    private val launchCollector: (() -> Process)? = null,
) : AndroidViewModel(application) {
    constructor(application: Application) : this(application, Dispatchers.IO)

    private val app = application
    private val signalState = MutableStateFlow(RootSignalState())
    internal val signal = signalState.asStateFlow()
    /* Per-record subscription tags granted by the router (status.dci_sim_tags). */
    private val simTags = MutableStateFlow(false)
    internal val collectorSimTags: StateFlow<Boolean> = simTags.asStateFlow()
    private var subscriptionEpoch = SimSelection.target.value.epoch
    private val simMappingMutex = Mutex()
    /* The sim-map query runs on captureIo, never inside the DIAG read loop. */
    private val recordingSimGate by lazy {
        RecordingSimGate(
            scope = CoroutineScope(viewModelScope.coroutineContext + captureIo),
            clock = SystemClock::elapsedRealtime,
            resolveMapping = { epoch -> refreshSimBindings(epoch) },
        )
    }

    init {
        SimSelection.init(application)
        // The foreground map track stores DIAG serving values from the same snapshot as the signal page.
        viewModelScope.launch { signalState.collect { DiagMapFeed.publish(it) } }
        UsbDiagHold.init(application)
        viewModelScope.launch {
            UsbDiagHold.active.drop(1).distinctUntilChanged().collect { held -> onUsbDiagHoldChanged(held) }
        }
        viewModelScope.launch {
            combine(SimSelection.target, SimSelection.bindings, simTags) { target, _, tagged ->
                Triple(target.epoch, SimSelection.diagnosticSim(tagged), tagged)
            }.distinctUntilChanged().collect {
                syncSimSelection()
            }
        }
        viewModelScope.launch {
            combine(SimSelection.target, simTags) { target, tagged ->
                Triple(target.epoch, target.count, tagged)
            }.distinctUntilChanged()
                .collectLatest { (epoch, count, tagged) ->
                    if (!tagged || count == 0) {
                        SimSelection.updateBindings(null)
                        return@collectLatest
                    }
                    while (isActive) {
                        refreshSimBindings(epoch)
                        delay(30_000)
                    }
                }
        }
    }

    override fun onCleared() {
        DiagMapFeed.publish(null)
        super.onCleared()
    }

    private suspend fun refreshSimBindings(epoch: Long): ModemSimBindings? = simMappingMutex.withLock {
        if (SimSelection.target.value.epoch != epoch) return@withLock null
        val started = SystemClock.elapsedRealtime()
        val runner = QmiLockRunner(
            helper = { File(app.applicationInfo.nativeLibraryDir, "libwireless_qmi_probe.so") },
        )
        val mapping = try {
            runner.run(listOf("sim-map"), timeoutMs = 12_000)
                .takeIf { it.accepted }?.output?.let(ModemSimBindings::parse)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IOException) {
            null
        }
        val accepted = SimSelection.updateBindings(mapping, epoch)
        val target = SimSelection.target.value
        AppLogger.i(AppLogger.BAND_LOCK_TAG,
            "sim_mapping slot=${target.slot} sub=${target.subscriptionId} mapping=$mapping" +
                " epoch=$epoch accepted=$accepted duration_ms=${SystemClock.elapsedRealtime() - started}")
        mapping.takeIf { accepted }
    }

    internal suspend fun confirmDiagSimSelection(): DiagSimVerification {
        val requestedAt = SystemClock.elapsedRealtime()
        val target = SimSelection.target.value
        if (target.slot in 1..2 && target.subscriptionId != null && target.count > 0 &&
            signalState.value.status == RootDiagStatus.Running && simTags.value) {
            refreshSimBindings(target.epoch)
            syncSimSelection()
        }
        // Require a measurement received after mapping was checked, rather than a cached serving identity.
        val started = SystemClock.elapsedRealtime()
        val deadline = started + 8_000
        val mapping = SimSelection.bindings.value
        fun evidence(): DiagSimVerification {
            val result = verifyDiagSimEvidence(target, SimSelection.target.value, mapping,
                simTags.value, signalState.value, started, SystemClock.elapsedRealtime())
            return if (mapping != SimSelection.bindings.value)
                result.copy(status = DiagSimVerificationStatus.SelectionChanged) else result
        }
        var result = evidence()
        while (result.status in setOf(DiagSimVerificationStatus.PacketsOnly, DiagSimVerificationStatus.NoData) &&
            SystemClock.elapsedRealtime() < deadline) {
            delay(500)
            result = evidence()
        }
        DiagJournal.append(app, JSONObject().put("type", "sim_selection_verification")
            .put("t", System.currentTimeMillis()).put("elapsed_ms", SystemClock.elapsedRealtime())
            .put("clock_id", SurveyTaskStore.CLOCK_ID).put("slot", result.slot)
            .put("android_subscription_id", result.subscriptionId ?: JSONObject.NULL)
            .put("default_data_subscription_id", target.defaultDataSubscriptionId ?: JSONObject.NULL)
            .put("topology", target.topology)
            .put("subscription_epoch", result.epoch).put("diagnostic_sim", result.diagnosticSim ?: JSONObject.NULL)
            .put("primary_slot", mapping?.primarySlot ?: JSONObject.NULL)
            .put("secondary_slot", mapping?.secondarySlot ?: JSONObject.NULL)
            .put("collector_state", signalState.value.status.name)
            .put("duration_ms", SystemClock.elapsedRealtime() - requestedAt)
            .put("result", result.status.name).put("packet_age_ms", result.packetAgeMs ?: JSONObject.NULL)
            .put("measurement_age_ms", result.measurementAgeMs ?: JSONObject.NULL))
        return result
    }

    internal fun selectSim(slot: Int, subscriptionId: Int?, count: Int, topology: String) {
        SimSelection.set(app, slot, subscriptionId, count, topology)
        syncSimSelection()
    }

    private fun syncSimSelection() {
        val epoch = SimSelection.target.value.epoch
        val changed = subscriptionEpoch != epoch
        if (changed) {
            subscriptionEpoch = epoch
            lastMeasurements.clear()
            lastConfiguration.clear()
            capture?.resetSubscriptionContext()
        }
        val sim = SimSelection.diagnosticSim(simTags.value)
        val previous = signalState.value
        signalState.value = previous.copy(selectedSim = sim, simTagged = simTags.value,
            records = if (changed) emptyList() else previous.records,
            cachedMeasureIds = if (changed) emptySet() else previous.cachedMeasureIds,
            simReception = if (changed) emptyMap() else previous.simReception,
            subscriptionEpoch = epoch,
            lastNeighborMeasurementAt = if (changed || sim != previous.selectedSim) emptyMap()
                else previous.lastNeighborMeasurementAt,
            nrCarriers = previous.nrCarriers.takeIf { !changed && sim == previous.selectedSim }.orEmpty())
    }
    private val signalingState = MutableStateFlow<List<DiagRecord>>(emptyList())
    internal val signaling = signalingState.asStateFlow()
    private val recordingDirectory by lazy { File(app.noBackupFilesDir, "qmdl") }
    private val recordingSession by lazy { DiagRecordingSession(recordingDirectory) }
    private val floorPlans by lazy { CqtFloorPlanLibrary(File(recordingDirectory, "floor-plans")) }
    private var qmdlTaskId: String? = null
    private var qmdlAutoStartBlockedTask: String? = null
    private var recordingFormat = DiagLogFormat.Qmdl
    private var resumeRecordingTask: String? = null
    /* Task row owning a recording started without a task; null when none is open. */
    private var standaloneRecordingTaskId: String? = null
    private var resumeRecordingFormat = DiagLogFormat.Qmdl
    private var pendingExport: RecordingExportPlan? = null
    private val qmdlState = MutableStateFlow(QmdlState())
    internal val qmdl = qmdlState.asStateFlow()

    init {
        // Free-space guard for the whole recording, checked off the DIAG read loop.
        viewModelScope.launch {
            qmdlState.map { it.phase == QmdlPhase.Recording }.distinctUntilChanged().collectLatest { recording ->
                if (!recording) return@collectLatest
                RecordingSpaceMonitor(
                    freeBytes = { withContext(captureIo) { runCatching { recordingDirectory.usableSpace }.getOrNull() } },
                    onLowSpace = ::stopRecordingForLowSpace,
                ).run()
            }
        }
    }

    private fun stopRecordingForLowSpace(freeBytes: Long) {
        if (qmdlState.value.phase != QmdlPhase.Recording) return
        timber.log.Timber.w("Free space %d bytes below recording threshold; stopping recording", freeBytes)
        DiagJournal.append(app, JSONObject().put("type", "recording_low_space")
            .put("t", System.currentTimeMillis()).put("elapsed_ms", SystemClock.elapsedRealtime())
            .put("clock_id", SurveyTaskStore.CLOCK_ID).put("task_id", qmdlTaskId ?: JSONObject.NULL)
            .put("free_bytes", freeBytes).put("threshold_bytes", RecordingSpaceMonitor.THRESHOLD_BYTES))
        qmdlState.value = qmdlState.value.copy(lowSpaceStopped = true)
        blockQmdlAutoStart()
        requestQmdlStop()
    }
    private val qmdlExport = MutableStateFlow<Int?>(null)
    private var lastQmdlStatus: JSONObject? = null
    internal val qmdlExportProgress = qmdlExport.asStateFlow()
    private val charts = java.util.concurrent.ConcurrentHashMap<String, CellularChartViewModel>()
    internal fun chartFor(rat: String, sim: Int): CellularChartViewModel {
        val bindings = SimSelection.bindings.value
        val slot = when (sim) {
            1 -> bindings?.primarySlot
            2 -> bindings?.secondarySlot
            else -> null
        }
        val key = "${SimSelection.target.value.topology}:${slot?.let { "slot$it" } ?: "diag$sim"}:$rat"
        return charts.getOrPut(key) { CellularChartViewModel() }
    }
    // NAS/IMS configuration changes infrequently. Screen lock must not restart a collector that is still alive.
    private val lastConfiguration = linkedMapOf<String, DiagRecord>()
    private val lastMeasurements = mutableMapOf<String, DiagRecord>()
    private val diagnosticRecords = ArrayDeque<JSONObject>()
    private val measurementSamples = ArrayDeque<JSONObject>()
    private val neighborProbeSamples = linkedMapOf<String, ArrayDeque<JSONObject>>()
    private val layoutNotices = linkedMapOf<String, JSONObject>()
    private val nrCaObservations = ArrayDeque<JSONObject>()
    private val collectorRuns = ArrayDeque<JSONObject>()
    private val collectorRecovery = ArrayDeque<JSONObject>()
    private var nextCollectorRun = 1L
    private var invalidLineCount = 0L
    private var lastCollectorStatus: JSONObject? = null
    private val simMeasurementStatus = mutableMapOf<Int, JSONObject>()
    private var lastCollectorStatusAtElapsed = 0L
    private var lastSignalMode: JSONObject? = null
    private var lastAndroidNrBandwidth: JSONObject? = null
    private var overlayImsReg = "unknown"
    private var overlayImsSource = ""
    private var overlayImsAvailable: Boolean? = null
    private var overlayImsCall = "idle"
    private var overlayDropped = 0L
    private var hadBeenRunning = false
    private var restartAttempt = 0
    /** A modem that worked before can go silent after the USB DIAG route is toggled. */
    private var previousCollectorHadPackets = false
    private var automaticSilentReconnects = 0
    private var simCount = 0
    private var selectedSubscriptionId: Int? = null
    private var androidImsRefresh: Job? = null
    private val imsProviders = linkedMapOf<String, ImsProviderStatus>()
    private var lastImsEvidence: ImsEvidence? = null
    private var taskStore: SurveyTaskStore? = null
    private var activeTask: SurveyTask? = null
    private var bandLockProfile = BandLockProfile(LockSupportLevel.Unsupported, "unknown", reason = "unchecked")
    private val capabilityState = MutableStateFlow(currentCapability())
    internal val capability = capabilityState.asStateFlow()
    private val collectionModeState = MutableStateFlow(DiagRecordingPolicy.Mode.Idle)
    internal val collectionMode = collectionModeState.asStateFlow()
    private var taskExecutionHold = 0
    private var completedTaskRecording: Pair<String, QmdlResult>? = null
    private val taskCsvMutex = Mutex()
    /** A task whose CSV was closed by its test plan; it is not reopened while the task winds down. */
    @Volatile private var taskCsvStopped: String? = null

    internal fun recordSignalMode(root: Boolean, androidProtocol: String?, simCount: Int, reason: String = "") {
        val mode = if (root) "root_diag" else "android"
        val previous = lastSignalMode
        val target = SimSelection.target.value
        if (previous?.optString("mode") == mode && previous.optInt("sim_count") == simCount &&
            previous.optLong("subscription_epoch") == target.epoch &&
            previous.optInt("selected_slot") == target.slot &&
            previous.optString("fallback_reason") == reason &&
            previous.opt("android_rat") == (androidProtocol ?: JSONObject.NULL)) return
        val state = signalState.value
        val now = SystemClock.elapsedRealtime()
        val reception = JSONArray()
        state.simReception.forEach { (sim, source) ->
            reception.put(JSONObject().put("sim", sim).put("packets", source.packets)
                .put("last_packet_age_ms", source.packetAge(now) ?: JSONObject.NULL)
                .put("last_record_age_ms", source.lastRecordAt?.let { now - it } ?: JSONObject.NULL)
                .put("last_serving_age_ms", source.lastServingAt?.let { now - it } ?: JSONObject.NULL)
                .put("last_measurement_age_ms", source.lastMeasurementAt?.let { now - it } ?: JSONObject.NULL))
        }
        val entry = JSONObject().put("type", "signal_mode").put("t", System.currentTimeMillis())
            .put("mode", mode).put("sim_count", simCount)
            .put("android_rat", androidProtocol ?: JSONObject.NULL)
            .put("clock_id", SurveyTaskStore.CLOCK_ID)
            .put("collector_run", collectorRuns.lastOrNull()?.optLong("id") ?: JSONObject.NULL)
            .put("collector_state", state.status.name)
            .put("has_modem_packets", state.hasModemPackets)
            .put("selected_slot", target.slot).put("android_subscription_id", target.subscriptionId ?: JSONObject.NULL)
            .put("subscription_epoch", target.epoch).put("topology", target.topology)
            .put("default_data_subscription_id", target.defaultDataSubscriptionId ?: JSONObject.NULL)
            .put("diagnostic_sim", state.selectedSim).put("sim_tagged", state.simTagged)
            .put("fallback_reason", reason).put("sim_reception", reception)
        lastSignalMode = entry
        DiagJournal.append(app, JSONObject(entry.toString()).put("type", "signal_transition"))
    }

    internal fun recordAndroidNrBandwidth(sample: CellularViewModel.NrBandwidthDiagnostic?) {
        lastAndroidNrBandwidth = sample?.let {
            JSONObject().put("type", "android_nr_bandwidth").put("t", System.currentTimeMillis())
                .put("reported_khz", JSONArray(it.reportedKhz()))
                .put("registered_rat", it.registeredRat()).put("display_rat", it.displayRat())
                .put("single_carrier", it.singleCarrier()).put("cell_matches", it.cellMatches())
                .put("displayed_khz", it.displayedKhz())
        }
    }

    init {
        viewModelScope.launch(Dispatchers.IO) {
            DiagJournal.append(app, JSONObject()
                .put("type", "session_start")
                .put("clock_id", SurveyTaskStore.CLOCK_ID)
                .put("t", System.currentTimeMillis())
                .put("app_version", BuildConfig.VERSION_NAME)
                .put("app_version_code", BuildConfig.VERSION_CODE)
                .put("android", Build.VERSION.SDK_INT)
                .put("model", Build.MODEL)
                .put("baseband", Build.getRadioVersion().orEmpty()))
        }
        viewModelScope.launch {
            val segments = withContext(captureIo) {
                runCatching { recordingSession.recoverLeftoverActive() }
                recordingSession.exportableRecordings().size
            }
            if (segments > 0) qmdlState.value = qmdlState.value.copy(hasRecording = true, segments = segments)
        }
        viewModelScope.launch {
            RootDiagCollectorService.stopRequested.collect { requested ->
                if (requested) {
                    RootDiagCollectorService.stopRequested.value = false
                    pause()
                }
            }
        }
        viewModelScope.launch {
            RootDiagCollectorService.stopRecordingRequested.collect { requested ->
                if (requested) {
                    RootDiagCollectorService.stopRecordingRequested.value = false
                    stopQmdl()
                }
            }
        }
        viewModelScope.launch {
            signalState.map { it.status }.distinctUntilChanged().collect { status ->
                if (status == RootDiagStatus.Running && signalState.value.status == status) {
                    syncCollectorService(status)
                }
            }
        }
        viewModelScope.launch {
            RootDiagCollectorService.state.collect {
                if (!RootDiagCollectorService.isMaintained && !foreground && capture != null) applyCollectionPolicy()
            }
        }
        viewModelScope.launch {
            val store = withContext(captureIo) {
                runCatching {
                    TestTaskRecovery.recover(app)
                    SurveyTaskStore.get(app)
                }.onFailure {
                    timber.log.Timber.w(it, "Could not open diagnostic task store")
                }.getOrNull()
            } ?: return@launch
            taskStore = store
            store.active.collect { task ->
                activeTask = task
                if (qmdlAutoStartBlockedTask != task?.id) qmdlAutoStartBlockedTask = null
                applyCollectionPolicy()
                syncTaskCsv()
            }
        }
    }

    internal fun startQmdl(format: DiagLogFormat = DiagLogFormat.Qmdl,
                           policy: com.craxiom.networksurvey.db.RecordingVolumePolicy? = null) {
        recordingFormat = format
        val task = activeTask
        if (task != null) {
            runCatching { rememberSurveyRecordingFormat(app, task.id, format.name) }
            if (policy != null) runCatching { com.craxiom.networksurvey.db.rememberVolumePolicy(app, task.id, policy) }
            requestQmdlStart(manual = true)
            return
        }
        // No task: the recording gets its own task row so data management can list, export and delete it.
        if (standaloneRecordingTaskId != null || qmdlState.value.phase != QmdlPhase.Idle) return
        viewModelScope.launch {
            val created = withContext(captureIo) {
                runCatching {
                    SurveyTaskStore.get(app).createRecordingTask(
                        DiagRecordingPolicy.standaloneRecordingName(System.currentTimeMillis(), format), format.name).id
                }.onFailure { timber.log.Timber.w(it, "Could not create standalone recording task") }.getOrNull()
            } ?: return@launch
            standaloneRecordingTaskId = created
            requestQmdlStart(manual = true)
            if (qmdlTaskId != created) {
                // The recording did not start; leave no empty dataset behind.
                standaloneRecordingTaskId = null
                discardStandaloneRecordingTask(created)
            }
        }
    }

    private suspend fun closeStandaloneRecordingTask(taskId: String) = withContext(captureIo + NonCancellable) {
        runCatching { SurveyTaskStore.get(app).closeRecordingTask(taskId) }
            .onFailure { timber.log.Timber.w(it, "Could not close standalone recording task") }
    }

    private suspend fun discardStandaloneRecordingTask(taskId: String) = withContext(captureIo + NonCancellable) {
        runCatching {
            val store = SurveyTaskStore.get(app)
            store.closeRecordingTask(taskId)
            store.deleteFinished(taskId)
        }.onFailure { timber.log.Timber.w(it, "Could not discard standalone recording task") }
    }

    private fun eligibleQmdlTask(): String? =
        DiagRecordingPolicy.recordingTaskId(currentMode(), activeTask, manual = true, blockedTaskId = null,
            standaloneTaskId = standaloneRecordingTaskId)

    private fun recordRecordingStage(stage: String, taskId: String? = qmdlTaskId, command: Char? = null) {
        DiagJournal.append(app, JSONObject()
            .put("type", "recording_stage")
            .put("t", System.currentTimeMillis())
            .put("elapsed_ms", SystemClock.elapsedRealtime())
            .put("clock_id", SurveyTaskStore.CLOCK_ID)
            .put("collector_run", collectorRuns.lastOrNull()?.optLong("id") ?: JSONObject.NULL)
            .put("task_id", taskId ?: JSONObject.NULL)
            .put("stage", stage)
            .put("format", recordingFormat.name)
            .put("command", command?.toString() ?: JSONObject.NULL)
            .put("phase", qmdlState.value.phase.name)
            .put("recording_sim", if (SimSelection.target.value.count > 1) recordingSimInputs().primary else JSONObject.NULL))
    }

    private fun requestQmdlStart(manual: Boolean) {
        if (!manual) {
            val task = activeTask
            if (task == null || !task.needLog) return
            val chosen = DiagRecordingPolicy.automaticRecordingFormat(
                true,
                recallSurveyRecordingFormat(app, task.id),
            ) ?: return
            recordingFormat = chosen
        }
        val taskId = DiagRecordingPolicy.recordingTaskId(currentMode(), activeTask, manual, qmdlAutoStartBlockedTask,
            standaloneRecordingTaskId) ?: return
        if (capture?.isStopping != false || signalState.value.status != RootDiagStatus.Running ||
            qmdlState.value.phase != QmdlPhase.Idle || qmdlState.value.recovering || qmdlExport.value != null) return
        qmdlTaskId = taskId
        recordRecordingStage(if (manual) "start_requested_manual" else "start_requested_automatic", taskId)
        lastQmdlStatus = null
        qmdlState.value = qmdlState.value.copy(phase = QmdlPhase.Starting, packets = 0, bytes = 0,
            result = null, errorCode = null, format = recordingFormat, sessionId = null,
            fileOpen = false, persistedBytes = 0, maskDone = false, maskAccepted = 0, maskRejected = 0,
            currentSegment = 0, allSimsFallback = false, primarySimUnavailable = false, lowSpaceStopped = false, droppedRecords = 0)
    }

    internal fun stopQmdl() {
        if (qmdlState.value.phase != QmdlPhase.Recording && qmdlState.value.phase != QmdlPhase.Starting) return
        blockQmdlAutoStart()
        requestQmdlStop()
    }

    internal fun rotateQmdl() {
        val session = capture ?: return
        if (qmdlState.value.phase != QmdlPhase.Recording) return
        viewModelScope.launch { session.rotateRecording() }
    }

    /** File-open alone is insufficient: require a valid raw record written by this session. */
    internal suspend fun awaitTaskRecording(taskId: String) {
        // Cold starts on newer devices can spend several seconds bringing up the
        // DIAG helper and modem router. Keep the plan from failing before the
        // collector has a chance to publish its first persisted packet.
        val ready = withTimeoutOrNull(45_000) {
            while (true) {
                check(taskStore?.active?.value?.id == taskId || taskStore == null) { "测试任务已变更" }
                check(!pausedByUser) { "DIAG 采集已暂停" }
                check(signalState.value.status !in setOf(RootDiagStatus.Denied, RootDiagStatus.Unavailable,
                    RootDiagStatus.Unsupported)) { "DIAG 采集不可用，无法录制" }
                if (activeTask?.id == taskId && qmdlTaskId == taskId && qmdlState.value.ready) break
                if (qmdlAutoStartBlockedTask == taskId) error("录制启动失败")
                delay(100)
            }
            true
        }
        check(ready == true) {
            if (qmdlState.value.fileOpen) "录制文件已打开，但未收到有效原始记录，未开始流量测试"
            else "等待录制启动超时，未开始流量测试"
        }
    }

    internal fun isTaskRecording(taskId: String): Boolean =
        qmdlTaskId == taskId && qmdlState.value.phase == QmdlPhase.Recording

    internal suspend fun finishTaskRecording(taskId: String): String? {
        qmdlAutoStartBlockedTask = taskId
        if (qmdlTaskId == taskId) {
            requestQmdlStop()
            val done = withTimeoutOrNull(15_000) {
                while (qmdlTaskId == taskId || qmdlState.value.phase != QmdlPhase.Idle || qmdlState.value.recovering) delay(100)
                true
            }
            if (done != true) return "录制收尾超时，已有文件保留，待采集器退出后恢复"
        }
        if (qmdlState.value.lowSpaceStopped) return "剩余空间不足 500 MB，已自动停止录制，已录数据已保留"
        return when (completedTaskRecording?.takeIf { it.first == taskId }?.second) {
            QmdlResult.Saved -> null
            QmdlResult.Limited -> "录制达到单文件上限"
            QmdlResult.Empty -> "录制没有收到数据"
            QmdlResult.Interrupted -> "录制意外中断，已有数据已保留"
            QmdlResult.Error -> if (qmdlState.value.primarySimUnavailable) "无法确认主数据卡，未开始录制，请检查电话权限和默认数据卡后重试" else buildString {
                append("录制文件保存失败")
                qmdlState.value.errorCode?.let { append("（错误码 ").append(it).append("）") }
                if (qmdlState.value.packets == 0L) append("，未收到有效基带数据")
            }
            null -> null
        }
    }

    /**
     * Starts or stops the task CSV recording to match the running task. Each call reconciles with
     * the task that is active when it runs, so calls arriving out of order still end consistent.
     */
    private fun syncTaskCsv() {
        viewModelScope.launch(captureIo) {
            taskCsvMutex.withLock {
                val task = taskStore?.active?.value
                val running = SignalCsvCapture.runningTaskId()
                if (running != null && running != task?.id) SignalCsvCapture.stopAndJoin(running)
                if (task == null || !task.needLog || task.endedAt != null || task.id == taskCsvStopped) return@withLock
                val format = TaskRecordingFormat.fromStorage(recallSurveyRecordingFormat(app, task.id))
                if (format != TaskRecordingFormat.Csv) return@withLock
                val config = recallTaskCsvConfig(app, task.id) ?: RootDiagPrefs.signalCsvConfig(app)
                val taskId = task.id
                runCatching {
                    SignalCsvCapture.start(taskId, TaskCsvFiles.next(recordingDirectory, taskId), config, signal) {
                        TaskLocationCapture.latestFix(taskId)?.toCsvLocation()
                    }
                }.onFailure { timber.log.Timber.w(it, "Could not start task CSV recording") }
            }
        }
    }

    /** The CSV file is open with its header written; rows follow at the chosen interval. */
    internal suspend fun awaitTaskCsv(taskId: String) {
        syncTaskCsv()
        val ready = withTimeoutOrNull(10_000) {
            while (true) {
                check(taskStore?.active?.value?.id == taskId || taskStore == null) { "测试任务已变更" }
                if (SignalCsvCapture.isWriting(taskId)) break
                if (SignalCsvCapture.failedFor(taskId)) error("CSV 文件创建失败")
                delay(100)
            }
            true
        }
        check(ready == true) { "等待 CSV 采集启动超时，未开始流量测试" }
    }

    internal fun isTaskCsvRecording(taskId: String): Boolean = SignalCsvCapture.isWriting(taskId)

    /** Stops the task CSV recording and waits until the file is closed. Null when it ended cleanly. */
    internal suspend fun finishTaskCsv(taskId: String): String? = taskCsvMutex.withLock {
        taskCsvStopped = taskId
        val result = withTimeoutOrNull(15_000) { SignalCsvCapture.stopAndJoin(taskId) }
        when {
            result == null && SignalCsvCapture.runningTaskId() == taskId -> "CSV 收尾超时，已写入的行已保留"
            result == null -> null
            result.failed -> "CSV 写入中断，已写入 ${result.rows} 行"
            result.rows == 0L -> "CSV 没有写入数据"
            else -> null
        }
    }

    private fun blockQmdlAutoStart() {
        if (qmdlTaskId != null && qmdlTaskId == activeTask?.id) qmdlAutoStartBlockedTask = qmdlTaskId
    }

    /** Raw recording follows Android's default data subscription. A dual-SIM
     * session requires a verified mapping and never silently records both cards. */
    private fun recordingSimInputs(): RecordingSimInputs {
        val target = SimSelection.target.value
        return RecordingSimInputs(
            simCount = target.count,
            tagged = simTags.value,
            defaultDataSlot = target.defaultDataSlot,
            epoch = target.epoch,
            primary = SimSelection.primaryDataDiagnosticSim(simTags.value),
        )
    }

    private fun noteRecordingSimUnavailable(taskId: String, reason: RecordingSimFallback, inputs: RecordingSimInputs) {
        qmdlState.value = qmdlState.value.copy(primarySimUnavailable = true)
        timber.log.Timber.w("无法确认默认数据卡，未启动录制 (reason=%s)", reason.wire)
        DiagJournal.append(app, JSONObject().put("type", "recording_primary_sim_unavailable")
            .put("t", System.currentTimeMillis()).put("elapsed_ms", SystemClock.elapsedRealtime())
            .put("clock_id", SurveyTaskStore.CLOCK_ID).put("task_id", taskId)
            .put("reason", reason.wire).put("recording_sim", JSONObject.NULL)
            .put("sim_count", inputs.simCount).put("dci_sim_tags", inputs.tagged)
            .put("default_data_slot", inputs.defaultDataSlot).put("subscription_epoch", inputs.epoch)
            .put("message", "无法确认默认数据卡，未启动双卡录制"))
    }

    private fun requestQmdlStop() {
        if (qmdlState.value.phase != QmdlPhase.Recording && qmdlState.value.phase != QmdlPhase.Starting) return
        recordRecordingStage("stop_requested")
        qmdlState.value = qmdlState.value.copy(phase = QmdlPhase.Stopping)
    }

    private suspend fun finishQmdl(result: QmdlResult) {
        recordRecordingStage("finish_started")
        val saved = withContext(captureIo) {
            val open = recordingSession.isOpen()
            val bytes = if (open) recordingSession.currentBytes() else 0L
            val retained = runCatching { recordingSession.finish(result.name.lowercase()) }.onFailure {
                timber.log.Timber.w(it, "Could not archive recording file")
            }
            val files = recordingSession.exportableRecordings()
            val outcome = when {
                retained.isFailure -> QmdlResult.Error
                bytes == 0L && result == QmdlResult.Saved -> QmdlResult.Empty
                else -> result
            }
            Triple(outcome, files, bytes)
        }
        if (saved.first in setOf(QmdlResult.Empty, QmdlResult.Limited, QmdlResult.Error)) blockQmdlAutoStart()
        qmdlTaskId?.let { completedTaskRecording = it to saved.first }
        val finishedTask = qmdlTaskId
        qmdlTaskId = null
        qmdlState.value = qmdlState.value.copy(
            phase = QmdlPhase.Idle, result = saved.first, hasRecording = saved.second.isNotEmpty(),
            segments = saved.second.size, recovering = false, bytes = saved.third,
            fileOpen = false,
        )
        val standalone = standaloneRecordingTaskId
        if (standalone != null && (finishedTask == null || finishedTask == standalone)) {
            standaloneRecordingTaskId = null
            closeStandaloneRecordingTask(standalone)
        }
    }

    internal fun prepareRecordingExport(stamp: String, taskId: String? = null, onReady: (String) -> Unit) {
        if (qmdlExport.value != null || qmdlState.value.phase != QmdlPhase.Idle || qmdlState.value.recovering) return
        viewModelScope.launch {
            val plan = withContext(Dispatchers.IO) {
                runCatching { recordingSession.recoverLeftoverActive() }
                val air = recordingSession.exportableRecordings().filter {
                    taskId == null || SegmentedRecordingFiles.taskId(it) == taskId
                }
                val sidecars = locationSidecarsFor(recordingSession.directory, air) +
                    SegmentedRecordingFiles.metadata(air)
                recordingExportPlan(air, sidecars, stamp)
            } ?: return@launch
            pendingExport = plan
            qmdlState.value = qmdlState.value.copy(hasRecording = true, segments = plan.segments)
            onReady(plan.suggestedName)
        }
    }

    internal fun exportRecordings(uri: Uri) {
        val plan = pendingExport ?: return
        if (qmdlExport.value != null || qmdlState.value.phase != QmdlPhase.Idle || qmdlState.value.recovering) return
        pendingExport = null
        qmdlExport.value = 0
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val output = app.contentResolver.openOutputStream(uri, "wt") ?: throw IOException("No output stream")
                    val buffer = ByteArray(256 * 1024)
                    if (!plan.zip) {
                        output.use { copyRecording(plan.files.single(), it, buffer, plan.files.single().length()) }
                    } else {
                        ZipOutputStream(output).use { zip ->
                            for (file in plan.files) {
                                zip.putNextEntry(ZipEntry(file.relativeTo(recordingDirectory).invariantSeparatorsPath))
                                file.inputStream().use { input ->
                                    while (true) {
                                        ensureActive()
                                        val count = input.read(buffer)
                                        if (count < 0) break
                                        zip.write(buffer, 0, count)
                                    }
                                }
                                zip.closeEntry()
                            }
                        }
                    }
                }
                Toast.makeText(app, R.string.diag_qmdl_exported, Toast.LENGTH_SHORT).show()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                timber.log.Timber.w(error, "Could not export recording")
                Toast.makeText(app, R.string.diag_qmdl_export_failed, Toast.LENGTH_SHORT).show()
            } finally {
                qmdlExport.value = null
            }
        }
    }

    private fun copyRecording(file: File, output: java.io.OutputStream, buffer: ByteArray, total: Long) {
        file.inputStream().use { input ->
            var written = 0L
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                output.write(buffer, 0, count)
                written += count
                if (total > 0) qmdlExport.value = (100 * written / total).toInt().coerceIn(0, 99)
            }
        }
    }

    internal suspend fun exportDiagnosticLog(uri: Uri, includeMeasurementSamples: Boolean) {
        val snapshot = signalState.value
        val records = diagnosticRecords.toList()
        val layouts = layoutNotices.values.toList()
        val samples = if (includeMeasurementSamples) measurementSamples.toList() else emptyList()
        val probeSamples = if (includeMeasurementSamples) neighborProbeSamples.values.flatten() else emptyList()
        val collectorStatus = lastCollectorStatus
        val measurementStatuses = simMeasurementStatus.values.toList()
        val qmdlStatus = lastQmdlStatus
        capture?.updatePerformanceSnapshot()
        val runs = collectorRuns.map { JSONObject(it.toString()) }
        val recovery = collectorRecovery.toList()
        val notifications = CaptureServiceNotification.diagnostics(app)
        val signalMode = lastSignalMode
        val androidNrBandwidth = lastAndroidNrBandwidth
        val androidLteSinr = AndroidLteSinrReader.snapshot()
        val androidNrBatches = AndroidNrCarriers.diagnostics()
        val rootNrCa = nrCaObservations.toList()
        val neighborTables = neighborTableDiagnostics(snapshot)
        val invalidLines = invalidLineCount
        val ims = currentCapability().imsStatus
        val rawJournal = withContext(Dispatchers.IO) {
            DiagJournal.flush(app)
            DiagJournal.read(app)
        }
        withContext(Dispatchers.IO) {
            val tasks = SurveyTaskStore.get(app)
            val journalTasks = linkedSetOf<String>()
            val journal = DiagJournal.filterExportLines(rawJournal, SurveyTaskStore.CLOCK_ID, journalTasks)
            val taskIds = (snapshot.records.map { it.data } + records + samples + probeSamples + rootNrCa)
                .mapNotNull { if (it.isNull("task_id")) null else it.optString("task_id").takeIf(String::isNotBlank) }.toMutableSet()
            snapshot.records.mapNotNullTo(taskIds) { it.taskId }
            androidLteSinr.mapNotNullTo(taskIds) { it.taskId() }
            tasks.active.value?.id?.let(taskIds::add)
            journalTasks.filterTo(taskIds) { it !in taskIds && tasks.task(it) != null }
            val header = JSONObject()
                .put("type", "export")
                .put("schema", 4)
                .put("clock_id", SurveyTaskStore.CLOCK_ID)
                .put("active_task_id", tasks.active.value?.id ?: JSONObject.NULL)
                .put("tasks", redactExportTaskNames(taskIds.map { id -> tasks.taskMetadata(id).apply {
                    put("mission_count", optJSONArray("mission_ids")?.length() ?: 0)
                    remove("mission_ids")
                } }))
                .put("task_names_redacted", true)
                .put("task_association", "captured_at_sample; missing task_id remains unassigned")
                .put("time_ms", System.currentTimeMillis())
                .put("ims_status", JSONObject()
                    .put("headline", ims.headlineKey)
                    .put("registration", ims.registration.name)
                    .put("source", ims.evidenceSource ?: JSONObject.NULL)
                    .put("technical", ims.technical))
                .put("app_version", BuildConfig.VERSION_NAME)
                .put("app_version_code", BuildConfig.VERSION_CODE)
                .put("app_package", app.packageName)
                .put("diag_recovery_policy", "post_modem_watch_v2")
                .put("android", Build.VERSION.SDK_INT)
                .put("model", Build.MODEL)
                .put("manufacturer", Build.MANUFACTURER)
                .put("hardware", Build.HARDWARE)
                .put("soc_manufacturer", DeviceSoc.manufacturer)
                .put("soc_model", DeviceSoc.model)
                .put("baseband", Build.getRadioVersion().orEmpty())
                .put("collector_state", snapshot.status.name)
                .put("frame_performance", FramePerformanceDiagnostics.snapshot())
                .put("error_code", snapshot.errorCode ?: JSONObject.NULL)
                .put("invalid_json_lines", invalidLines)
                .put("journal_lines", journal.size)
                .put("journal_stale_heartbeats_filtered", rawJournal.size - journal.size)
                .put("journal_dropped", DiagJournal.droppedLines())
                .put("journal_writer", DiagJournal.diagnostics())
                .put("journal_invalid_json_wrapped", journal.count { it.contains("\"type\":\"journal_invalid_json\"") })
                .put("measurement_samples_included", includeMeasurementSamples)
                .put("neighbor_probe_samples", probeSamples.size)
                .put("android_lte_sinr_samples", androidLteSinr.size)
                .put("android_lte_sinr_policy", AndroidLteSinrReader.POLICY)
                .put("qmdl_contains_raw_signaling", true)
                .put("qmdl_privacy", "Raw QMDL includes complete RRC, NAS and possibly SIP payloads with identifiers. Do not share it.")
                .put("measurement_samples_redacted", includeMeasurementSamples)
            val output = app.contentResolver.openOutputStream(uri, "wt") ?: throw IOException("No output stream")
            output.bufferedWriter(Charsets.UTF_8).use { writer ->
                writer.appendLine(header.toString())
                writer.appendLine(notifications.toString())
                for (entry in AppLogger.readBandLockDiagnostics()) {
                    writer.appendLine(JSONObject().put("type", "band_lock").put("log", entry).toString())
                }
                for (entry in AppLogger.readFailureDiagnostics()) writer.appendLine(entry.toString())
                for (taskId in taskIds) {
                    val events = tasks.events(taskId)
                    writer.appendLine(JSONObject().put("type", "task_event_window").put("task_id", taskId)
                        .put("limit", SurveyTaskStore.EVENT_LIMIT).put("limited", events.size > SurveyTaskStore.EVENT_LIMIT).toString())
                    for (event in events.takeLast(SurveyTaskStore.EVENT_LIMIT)) {
                        // Diagnostic exports retain the existing identity-redaction boundary.
                        writer.appendLine(event.toJson().apply { remove("detail") }.toString())
                    }
                }
                collectorStatus?.let { writer.appendLine(redactDiagnostic(it).toString()) }
                for (entry in measurementStatuses) writer.appendLine(redactDiagnostic(entry).toString())
                qmdlStatus?.let { writer.appendLine(redactDiagnostic(it).toString()) }
                for (entry in runs) writer.appendLine(redactDiagnostic(entry).toString())
                signalMode?.let { writer.appendLine(it.toString()) }
                androidNrBandwidth?.let { writer.appendLine(it.toString()) }
                for (entry in androidLteSinr) writer.appendLine(entry.toDiagnosticJson().toString())
                for (entry in androidNrBatches) {
                    writer.appendLine(JSONObject().put("type", "android_nr_carriers")
                        .put("t", entry.timeMs()).put("elapsed_ms", entry.elapsedMs())
                        .put("subscription_id", entry.subscriptionId()).put("rat", entry.anchorRat())
                        .put("nr_mode", entry.nrMode()).put("nr_rows", entry.nrRows())
                        .put("serving_nr_rows", entry.servingNrRows()).put("fresh_rows", entry.freshRows())
                        .put("retained_rows", entry.retainedRows()).put("oldest_fresh_age_ms", entry.oldestFreshAgeMs())
                        .toString())
                }
                for (entry in rootNrCa) writer.appendLine(entry.toString())
                for (entry in neighborTables) writer.appendLine(entry.toString())
                for (entry in layouts) writer.appendLine(redactDiagnostic(entry).toString())
                for (entry in snapshot.records) writer.appendLine(redactDiagnostic(entry.data)
                    .put("task_id", entry.taskId ?: JSONObject.NULL).put("clock_id", entry.clockId ?: JSONObject.NULL).toString())
                /* The journal outlives this process and already contains every
                   record mirrored from recordDiagnostic (redacted). */
                if (journal.isNotEmpty()) {
                    for (line in journal) writer.appendLine(redactJournalExportLine(line))
                } else {
                    for (entry in recovery) writer.appendLine(entry.toString())
                    for (entry in records) writer.appendLine(redactDiagnostic(entry).toString())
                }
                for (entry in samples) writer.appendLine(redactDiagnostic(entry).toString())
                for (entry in probeSamples) writer.appendLine(redactDiagnostic(entry).toString())
            }
        }
    }

    /** [view] names the filter and search of a current-view export; null for an export of everything. */
    internal suspend fun exportSignalingTranscript(
        uri: Uri,
        records: List<DiagRecord> = signalingState.value,
        view: String? = null,
    ) {
        if (records.isEmpty()) throw IOException("No signaling records")
        withContext(Dispatchers.IO) {
            val transcript = buildSignalingTranscript(records, TranscriptLabels.from(app), view = view)
            val output = app.contentResolver.openOutputStream(uri, "wt") ?: throw IOException("No output stream")
            output.bufferedWriter(Charsets.UTF_8).use { it.write(transcript) }
        }
    }

    private fun recordNrCaObservation(entry: JSONObject) {
        if (nrCaObservations.size == 96) nrCaObservations.removeFirst()
        nrCaObservations.addLast(entry)
    }

    /**
     * Keep the live decoder multi-SIM, but persist only records belonging to
     * Android's default data card. Untagged/global records remain diagnostics,
     * while tagged records wait for a verified card mapping.
     */
    private fun shouldPersistPrimaryData(value: JSONObject): Boolean {
        val sim = value.diagSim()
        if (sim !in 1..2) return true
        return persistPrimaryDataRecord(sim, SimSelection.target.value.count,
            SimSelection.primaryDataDiagnosticSim(simTags.value))
    }

    private fun recordDiagnostic(value: JSONObject) {
        if (!shouldPersistPrimaryData(value)) return
        val type = value.optString("type")
        when (type) {
            "status" -> {
                lastCollectorStatus = value
                simTags.value = value.optBoolean("dci_sim_tags")
                DiagJournal.append(app, redactDiagnostic(value))
            }
            "qmdl" -> {
                lastQmdlStatus = value
                DiagJournal.append(app, redactDiagnostic(value))
            }
            "dci_channel", "dci_health", "dci_registration", "dci_buffer", "diag_recovery" -> {
                DiagJournal.append(app, redactDiagnostic(value))
            }
            "sim_measurement_status" -> {
                simMeasurementStatus[value.diagSim()] = value
                DiagJournal.append(app, redactDiagnostic(value))
            }
            "unknown_layout", "layout_seen" -> {
                val key = type + ":" + value.diagSim() + ":" + value.optString("code") + ":" + value.optString("ver")
                if (key !in layoutNotices && layoutNotices.size == 128) layoutNotices.remove(layoutNotices.keys.first())
                layoutNotices[key] = value
            }
            "mr_sample" -> {
                if (measurementSamples.size == 128) measurementSamples.removeFirst()
                measurementSamples.addLast(value)
            }
            "neighbor_probe_sample" -> {
                val code = value.optString("code")
                if (code !in neighborProbeSampleCodes) return
                val samples = neighborProbeSamples.getOrPut("${value.diagSim()}:$code") { ArrayDeque() }
                if (samples.size == MAX_NEIGHBOR_SAMPLES_PER_CODE) samples.removeFirst()
                samples.addLast(value)
            }
            "sip" -> {
                /* The same message can arrive as a Samsung logcat summary first
                   and as the full captured record a few milliseconds later.
                   Keep one row inside a short window: the full record replaces
                   every matching summary, and a summary that lands after the
                   full record is dropped. The window and the Call-ID check keep
                   later calls that reuse the same CSeq apart. */
                val incoming = SipRecordIdentity(
                    source = value.optString("src"),
                    key = value.optString("sip_key"),
                    callId = value.optString("call_id"),
                    timeMs = value.optLong("received_elapsed_ms", 0L),
                )
                val identities = diagnosticRecords.map {
                    SipRecordIdentity(
                        source = it.optString("src"),
                        key = it.optString("sip_key"),
                        callId = it.optString("call_id"),
                        timeMs = it.optLong("received_elapsed_ms", 0L),
                    )
                }
                when (val decision = SipRecordDedupe.decide(identities, incoming)) {
                    SipRecordDecision.Drop -> Unit
                    SipRecordDecision.Append -> {
                        if (diagnosticRecords.size == MAX_DIAGNOSTIC_MESSAGES) diagnosticRecords.removeFirst()
                        diagnosticRecords.addLast(value)
                    }
                    is SipRecordDecision.Replace -> {
                        val replaced = diagnosticRecords.toMutableList()
                        replaced[decision.indices.first()] = value
                        for (index in decision.indices.drop(1).sortedDescending()) replaced.removeAt(index)
                        diagnosticRecords.clear()
                        diagnosticRecords.addAll(replaced)
                    }
                }
                DiagJournal.append(app, redactDiagnostic(value))
            }
            "ims_provider", in signalingTypes -> {
                val redacted = redactDiagnostic(value)
                if (diagnosticRecords.size == MAX_DIAGNOSTIC_MESSAGES) diagnosticRecords.removeFirst()
                diagnosticRecords.addLast(if (type == "ims_provider" || value.has("decoded_tree")) redacted else value)
                DiagJournal.append(app, redacted)
            }
        }
    }

    private var nextId = 0L
    private var firstVisibleMessageId = 0L
    private var capture: CaptureSession? = null
    private var lingeringProcess: Process? = null
    private var lingeringSession: CaptureSession? = null
    private var lingeringReaper: Job? = null
    private var retryJob: Job? = null
    private var modemRecovery: Job? = null
    private var foreground = false
    private var pausedByUser = false
    /**
     * Raw DIAG band-lock commands cannot share every vendor router with the
     * libdiag DCI client. Keep the collector stopped for the short period in
     * which the band-lock helper owns that router.
     */
    private var bandLockDiagHold = false
    private val rootScripts: RootScriptExecutor = ProcessRootScriptExecutor()
    internal val useXiaomiUsb = UsbDiagPort.isXiaomi14(android.os.Build.MANUFACTURER, android.os.Build.DEVICE)
    private val usbDiagController = UsbDiagPortController(rootScripts, useXiaomiUsb)
    private val usbDiagState = MutableStateFlow(UsbDiagUiState(held = UsbDiagHold.active.value))
    internal val usbDiagPort: StateFlow<UsbDiagUiState> = usbDiagState.asStateFlow()
    private var usbDiagProbeAtElapsed = 0L
    private val diagRouterRestartState = MutableStateFlow(DiagRouterRestartUiState())
    internal val diagRouterRestart: StateFlow<DiagRouterRestartUiState> = diagRouterRestartState.asStateFlow()

    private enum class CaptureStop(val trace: String, val restart: Boolean) {
        Paused("paused", false),
        NoListener("no_listener", false),
        SilentReconnect("silent_reconnect", true),
        ModemRestart("modem_restart", true),
        QmdlTimeout("qmdl_deadline", true),
        BandLock("band_lock_diag", true),
        UsbDiag("usb_diag_port", false),
    }

    internal fun enterForeground() {
        if (!foreground) recordCollectorVisibility(true)
        foreground = true
        applyCollectionPolicy()
    }

    internal fun leaveForeground() {
        if (foreground) {
            recordCollectorVisibility(false)
            checkpointFrames("background")
        }
        foreground = false
        applyCollectionPolicy()
    }

    private fun recordCollectorVisibility(visible: Boolean) {
        DiagJournal.append(app, JSONObject()
            .put("type", "collector_visibility").put("t", System.currentTimeMillis())
            .put("elapsed_ms", SystemClock.elapsedRealtime()).put("uptime_ms", SystemClock.uptimeMillis())
            .put("clock_id", SurveyTaskStore.CLOCK_ID)
            .put("collector_run", collectorRuns.lastOrNull()?.optLong("id") ?: JSONObject.NULL)
            .put("foreground", visible).put("service_maintained", RootDiagCollectorService.isMaintained))
    }

    private fun checkpointFrames(reason: String) {
        val time = System.currentTimeMillis()
        val taskId = qmdlTaskId
        viewModelScope.launch(Dispatchers.IO) {
            DiagJournal.append(app, FramePerformanceDiagnostics.snapshot()
                .put("type", "frame_checkpoint").put("t", time).put("reason", reason)
                .put("clock_id", SurveyTaskStore.CLOCK_ID).put("task_id", taskId ?: JSONObject.NULL))
        }
    }

    internal fun onCollectionPreferenceChanged() = applyCollectionPolicy()

    /** Keeps the application-scoped collector alive while a plan is running off-screen. */
    internal fun beginTaskExecution() {
        taskExecutionHold++
        applyCollectionPolicy()
    }

    internal fun endTaskExecution() {
        taskExecutionHold = (taskExecutionHold - 1).coerceAtLeast(0)
        applyCollectionPolicy()
    }

    internal fun retry() {
        pausedByUser = false
        restartAttempt = 0
        automaticSilentReconnects = 0
        applyCollectionPolicy(explicitRetry = true)
    }

    internal fun reconnectSilentCollector() {
        if (!signalState.value.modemWaitTimedOut || qmdlState.value.phase != QmdlPhase.Idle ||
            qmdlState.value.recovering) return
        val session = capture?.takeUnless { it.isStopping } ?: return
        restartAttempt = 0
        session.requestStop(CaptureStop.SilentReconnect)
    }

    internal fun recoverAfterModemRestart() {
        modemRecovery?.cancel()
        val requestedAt = SystemClock.elapsedRealtime()
        recordCollectorRecovery("requested")
        modemRecovery = viewModelScope.launch {
            var restarts = 0
            for (check in 1..CollectorRestartPolicy.MODEM_RECOVERY_CHECKS) {
                delay(CollectorRestartPolicy.MODEM_RECOVERY_INTERVAL_MS)
                if (!DiagRecordingPolicy.shouldListen(currentMode())) {
                    recordCollectorRecovery("skipped_not_listening", check = check)
                    return@launch
                }
                val signal = signalState.value
                if (signal.status in setOf(RootDiagStatus.Denied, RootDiagStatus.Unavailable) ||
                    signal.errorCode == 2 || signal.errorCode == 3) {
                    recordCollectorRecovery("skipped_unavailable", check = check)
                    return@launch
                }
                val now = SystemClock.elapsedRealtime()
                val statusAge = (now - lastCollectorStatusAtElapsed).takeIf { lastCollectorStatusAtElapsed != 0L }
                val packetAge = modemPacketAge(now)
                val stale = CollectorRestartPolicy.needsModemRecovery(
                    signal.status == RootDiagStatus.Running, statusAge ?: Long.MAX_VALUE, packetAge, now - requestedAt,
                )
                val phase = when {
                    !stale -> "packets_resumed"
                    qmdlState.value.phase != QmdlPhase.Idle || qmdlState.value.recovering -> "deferred_qmdl_active"
                    capture?.isStopping == true || lingeringProcess?.isAlive == true -> "waiting_for_collector_exit"
                    else -> CollectorRestartPolicy.modemRecoveryPhase(stale, check, restarts)
                }
                recordCollectorRecovery(phase, packetAge, statusAge, check)
                if (phase == "restarting_collector") {
                    restarts++
                    restartAttempt = 0
                    val session = capture
                    if (session == null) start()
                    else {
                        if (qmdlState.value.phase == QmdlPhase.Recording ||
                            qmdlState.value.phase == QmdlPhase.Starting) {
                            resumeRecordingTask = qmdlTaskId
                            resumeRecordingFormat = recordingFormat
                        }
                        session.requestStop(CaptureStop.ModemRestart)
                    }
                }
            }
        }
    }

    /**
     * Give the raw band-lock helper an exclusive DIAG window.
     *
     * The Android UI can keep the root view model alive while navigating to
     * the lock screen, so merely closing the lock screen is too late: the
     * collector may still own the vendor router when a DIAG probe starts.
     * Stop the exact collector process and wait for its socket to be released
     * before allowing the caller to open a raw router client.
     */
    internal suspend fun acquireBandLockDiag(): Boolean {
        val alreadyHeld = withContext(Dispatchers.Main.immediate) {
            if (bandLockDiagHold) {
                true
            } else {
                bandLockDiagHold = true
                modemRecovery?.cancel()
                modemRecovery = null
                recordCollectorRecovery("band_lock_diag_requested")
                capture?.requestStop(CaptureStop.BandLock)
                lingeringSession?.requestStop(CaptureStop.BandLock)
                applyCollectionPolicy()
                false
            }
        }
        if (alreadyHeld) return true

        val stopped = withTimeoutOrNull(BAND_LOCK_DIAG_STOP_TIMEOUT_MS) {
            while (withContext(Dispatchers.Main.immediate) { collectorSessionActive() }) {
                delay(BAND_LOCK_DIAG_POLL_MS)
            }
            true
        } ?: false
        withContext(Dispatchers.Main.immediate) {
            if (stopped) {
                recordCollectorRecovery("band_lock_diag_ready")
            } else {
                bandLockDiagHold = false
                recordCollectorRecovery("band_lock_diag_timeout")
                applyCollectionPolicy(explicitRetry = true)
            }
        }
        return stopped
    }

    /**
     * End the exclusive raw-DIAG window and let the normal collection policy
     * start a fresh collector. A paused-by-user session remains paused.
     */
    internal fun releaseBandLockDiag() {
        if (!bandLockDiagHold) return
        bandLockDiagHold = false
        recordCollectorRecovery("band_lock_diag_released")
        applyCollectionPolicy(explicitRetry = true)
    }

    /**
     * USB DIAG port (#113). While a PC tool owns DIAG over USB the app's own
     * collector stays stopped: it would receive nothing, and every collector
     * start resets the diag-router masks, which would disturb the PC session.
     * Automatic recovery is off with it, since it only runs while listening.
     */
    private fun onUsbDiagHoldChanged(held: Boolean) {
        if (held) {
            modemRecovery?.cancel()
            modemRecovery = null
            retryJob?.cancel()
            retryJob = null
            recordCollectorRecovery("usb_diag_hold")
            capture?.requestStop(CaptureStop.UsbDiag)
            lingeringSession?.requestStop(CaptureStop.UsbDiag)
            applyCollectionPolicy()
        } else {
            recordCollectorRecovery("usb_diag_released")
            restartAttempt = 0
            applyCollectionPolicy(explicitRetry = true)
        }
    }

    private suspend fun waitForCollectorExit(): Boolean = withTimeoutOrNull(BAND_LOCK_DIAG_STOP_TIMEOUT_MS) {
        while (withContext(Dispatchers.Main.immediate) { collectorSessionActive() }) delay(BAND_LOCK_DIAG_POLL_MS)
        true
    } ?: false

    private fun recordUsbDiagStage(stage: String, probe: UsbDiagProbe? = usbDiagState.value.probe, rc: Int? = null) {
        DiagJournal.append(app, JSONObject().put("type", "usb_diag_stage")
            .put("t", System.currentTimeMillis()).put("elapsed_ms", SystemClock.elapsedRealtime())
            .put("clock_id", SurveyTaskStore.CLOCK_ID).put("stage", stage)
            .put("collector_run", collectorRuns.lastOrNull()?.optLong("id") ?: JSONObject.NULL)
            .put("xiaomi14_flow", useXiaomiUsb).put("rooted", probe?.rooted ?: JSONObject.NULL)
            .put("diag_active", probe?.diagActive ?: JSONObject.NULL)
            .put("config_has_diag", probe?.config?.let(UsbDiagPort::hasDiag) ?: JSONObject.NULL)
            .put("state_has_diag", probe?.state?.let(UsbDiagPort::hasDiag) ?: JSONObject.NULL)
            .put("sys_usb_state_empty", probe?.state?.isBlank() ?: JSONObject.NULL)
            .put("gadget_diag_bound", probe?.gadgetDiagBound ?: JSONObject.NULL)
            .put("configfs_fallback", probe?.configfsFallback ?: JSONObject.NULL)
            .put("rc", rc ?: JSONObject.NULL))
    }

    /**
     * The whole switch script's story (#124): attempts, the per-second
     * timeline of sys.usb.config / sys.usb.state / configfs / UDC, and the USB
     * properties, so an exported diagnostic log shows what the system did.
     */
    private fun recordUsbDiagTrace(action: String, trace: UsbDiagTrace?) {
        trace ?: return
        DiagJournal.append(app, JSONObject().put("type", "usb_diag_trace")
            .put("t", System.currentTimeMillis()).put("elapsed_ms", SystemClock.elapsedRealtime())
            .put("action", action).put("xiaomi14_flow", useXiaomiUsb)
            .put("exit", trace.exitCode ?: JSONObject.NULL)
            .put("events", JSONArray(trace.events))
            .put("timeline_fields", "label|sys.usb.config|sys.usb.state|configfs|udc")
            .put("timeline", JSONArray(trace.timeline))
            .put("env", JSONObject(trace.env)))
    }

    private fun launchUsbDiagWork(block: suspend () -> UsbDiagOutcome?) {
        if (usbDiagState.value.busy) return
        usbDiagState.value = usbDiagState.value.copy(busy = true, outcome = null)
        recordUsbDiagStage("operation_started")
        viewModelScope.launch {
            val outcome = try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                UsbDiagOutcome.Failed
            }
            recordUsbDiagStage("operation_finished_${outcome?.name?.lowercase() ?: "cancelled"}")
            usbDiagState.value = usbDiagState.value.copy(
                busy = false, held = UsbDiagHold.active.value, outcome = outcome,
            )
        }
    }

    /** Reuse the probe made while opening the dialog; do not prompt Magisk twice for one action. */
    private fun recentUsbDiagProbe(): UsbDiagProbe? {
        val probe = usbDiagState.value.probe ?: return null
        return probe.takeIf {
            usbDiagState.value.checked &&
                SystemClock.elapsedRealtime() - usbDiagProbeAtElapsed <= USB_DIAG_PROBE_CACHE_MS
        }
    }

    /** Reads the USB gadget state through root; releases a hold the gadget no longer needs. */
    internal fun refreshUsbDiagPort() = launchUsbDiagWork {
        val probe = usbDiagController.probe()
        usbDiagProbeAtElapsed = SystemClock.elapsedRealtime()
        recordUsbDiagStage("probe_completed", probe)
        usbDiagState.value = usbDiagState.value.copy(probe = probe, checked = true)
        // A blank state is a gadget mid re-enumeration, not a closed port (#124).
        if (probe != null && probe.rooted && probe.state.isNotBlank() && !probe.diagActive && UsbDiagHold.active.value) {
            UsbDiagHold.release(app)
        }
        null
    }

    /**
     * Opens the port: hold the collector, wait until its process is gone, then
     * switch `sys.usb.config`. The hold is dropped again if the switch fails.
     */
    internal fun enableUsbDiagPort() = launchUsbDiagWork {
        val probe = recentUsbDiagProbe() ?: usbDiagController.probe().also {
            usbDiagProbeAtElapsed = SystemClock.elapsedRealtime()
        }
        usbDiagState.value = usbDiagState.value.copy(probe = probe, checked = true)
        when {
            probe == null || !probe.rooted -> return@launchUsbDiagWork UsbDiagOutcome.NoRoot
            !UsbDiagPort.isQualcomm(probe, DeviceSoc.manufacturer) -> return@launchUsbDiagWork UsbDiagOutcome.NotQualcomm
        }
        recordUsbDiagStage("enable_precheck_passed", probe)
        val restore = UsbDiagPort.restoreTarget(probe.config, probe.persistConfig)
        UsbDiagHold.acquire(app, restore, probe.persistConfig)
        recordUsbDiagStage("collector_hold_acquired", probe)
        if (probe.diagActive) return@launchUsbDiagWork UsbDiagOutcome.Enabled
        if (!waitForCollectorExit()) {
            recordUsbDiagStage("collector_exit_timeout", probe)
            UsbDiagHold.release(app)
            return@launchUsbDiagWork UsbDiagOutcome.CollectorBusy
        }
        recordUsbDiagStage("switch_invoked", probe)
        val result = usbDiagController.enable(restore, probe.persistConfig)
        recordUsbDiagTrace("enable", usbDiagController.lastTrace)
        when (result) {
            is UsbDiagSwitch.Applied -> {
                recordUsbDiagStage("enable_verified", result.probe, 0)
                usbDiagProbeAtElapsed = SystemClock.elapsedRealtime()
                usbDiagState.value = usbDiagState.value.copy(probe = result.probe)
                UsbDiagOutcome.Enabled
            }
            is UsbDiagSwitch.NotApplied -> {
                recordUsbDiagStage("enable_not_applied_restored", result.probe)
                usbDiagProbeAtElapsed = SystemClock.elapsedRealtime()
                UsbDiagHold.release(app)
                usbDiagState.value = usbDiagState.value.copy(probe = result.probe)
                UsbDiagOutcome.NotApplied
            }
            is UsbDiagSwitch.Reverted -> {
                recordUsbDiagStage("enable_reverted_by_system", result.probe)
                usbDiagProbeAtElapsed = SystemClock.elapsedRealtime()
                UsbDiagHold.release(app)
                usbDiagState.value = usbDiagState.value.copy(probe = result.probe)
                UsbDiagOutcome.RevertedBySystem
            }
            UsbDiagSwitch.NoRoot -> {
                recordUsbDiagStage("enable_no_root", probe)
                UsbDiagHold.release(app)
                UsbDiagOutcome.NoRoot
            }
        }
    }

    /** Closes the port, restoring the configuration read before it was opened; then collection resumes. */
    internal fun disableUsbDiagPort() = launchUsbDiagWork {
        val probe = recentUsbDiagProbe() ?: usbDiagController.probe().also {
            usbDiagProbeAtElapsed = SystemClock.elapsedRealtime()
        }
        val restore = UsbDiagPort.restoreTarget(UsbDiagHold.restoreConfig(app), probe?.persistConfig)
        val result = usbDiagController.disable(restore, UsbDiagHold.restorePersistConfig(app))
        recordUsbDiagTrace("disable", usbDiagController.lastTrace)
        when (result) {
            is UsbDiagSwitch.Applied -> {
                usbDiagProbeAtElapsed = SystemClock.elapsedRealtime()
                usbDiagState.value = usbDiagState.value.copy(probe = result.probe)
                UsbDiagHold.release(app)
                UsbDiagOutcome.Disabled
            }
            is UsbDiagSwitch.NotApplied -> {
                usbDiagProbeAtElapsed = SystemClock.elapsedRealtime()
                usbDiagState.value = usbDiagState.value.copy(probe = result.probe ?: probe)
                UsbDiagOutcome.DisableFailed
            }
            is UsbDiagSwitch.Reverted -> UsbDiagOutcome.DisableFailed
            UsbDiagSwitch.NoRoot -> UsbDiagOutcome.NoRoot
        }
    }

    internal fun consumeUsbDiagOutcome() {
        usbDiagState.value = usbDiagState.value.copy(outcome = null)
    }

    /**
     * Manual replacement for the automatic diag-router restart that recovery
     * used to run (#113). Afterwards the usual post-restart watch restarts the
     * collector only if packets do not come back.
     */
    internal fun restartBasebandDiag() {
        if (diagRouterRestartState.value.busy) return
        diagRouterRestartState.value = DiagRouterRestartUiState(busy = true)
        viewModelScope.launch {
            val outcome = try {
                val output = rootScripts.run(DiagRouterRestart.script(), DiagRouterRestart.TIMEOUT_MS)
                if (output == null) DiagRouterRestart.Outcome.NoRoot
                else DiagRouterRestart.parse(output.text, output.exitCode)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                DiagRouterRestart.Outcome.Failed("", null)
            }
            recordCollectorRecovery(when (outcome) {
                is DiagRouterRestart.Outcome.Restarted -> "manual_router_restart_ok"
                DiagRouterRestart.Outcome.DirectDevice -> "manual_router_restart_direct_device"
                DiagRouterRestart.Outcome.NoService -> "manual_router_restart_no_service"
                DiagRouterRestart.Outcome.NoRoot -> "manual_router_restart_no_root"
                is DiagRouterRestart.Outcome.Failed -> "manual_router_restart_failed"
            })
            if (outcome is DiagRouterRestart.Outcome.Restarted) recoverAfterModemRestart()
            diagRouterRestartState.value = DiagRouterRestartUiState(busy = false, outcome = outcome)
        }
    }

    internal fun consumeDiagRouterRestartOutcome() {
        diagRouterRestartState.value = diagRouterRestartState.value.copy(outcome = null)
    }

    private fun modemPacketAge(now: Long): Long? {
        val statusAt = lastCollectorStatusAtElapsed.takeIf { it != 0L } ?: return null
        val packetAgeSeconds = lastCollectorStatus?.optLong("last_pkt_age_s", -1)?.takeIf { it >= 0 }
            ?: return null
        return packetAgeSeconds * 1_000L + (now - statusAt)
    }

    private fun recordCollectorRecovery(
        stage: String, packetAgeMs: Long? = null, statusAgeMs: Long? = null, check: Int = 0,
    ) {
        val entry = JSONObject().put("type", "collector_recovery")
            .put("t", System.currentTimeMillis()).put("stage", stage)
            .put("check", check).put("collector_run", collectorRuns.lastOrNull()?.optLong("id") ?: JSONObject.NULL)
            .put("clock_id", SurveyTaskStore.CLOCK_ID)
            .put("packet_age_ms", packetAgeMs ?: JSONObject.NULL)
            .put("status_age_ms", statusAgeMs ?: JSONObject.NULL)
            .put("live_serving", signalState.value.hasLiveServingCell(null, SystemClock.elapsedRealtime()))
            .put("collector_state", signalState.value.status.name)
            .put("qmdl_phase", qmdlState.value.phase.name)
        if (collectorRecovery.size == 24) collectorRecovery.removeFirst()
        collectorRecovery.addLast(entry)
        DiagJournal.append(app, entry)
    }

    internal fun pause() {
        pausedByUser = true
        modemRecovery?.cancel()
        modemRecovery = null
        applyCollectionPolicy()
    }

    /** #138 exit: close a manual recording through the normal stop path so its files are finalised. */
    internal fun stopRecordingForAppExit() {
        DiagJournal.append(app, JSONObject().put("type", "app_exit").put("stage", "stop_recording")
            .put("phase", qmdlState.value.phase.name).put("t", System.currentTimeMillis()))
        stopQmdl()
    }

    internal fun recordingIdleForAppExit(): Boolean =
        qmdlState.value.phase == QmdlPhase.Idle && !qmdlState.value.recovering

    /** #138 exit: stop the root collector the same way the notification's stop action does. */
    internal fun pauseForAppExit() {
        DiagJournal.append(app, JSONObject().put("type", "app_exit").put("stage", "pause_collector")
            .put("collector_active", collectorSessionActive()).put("t", System.currentTimeMillis()))
        pausedForAppExit = true
        pause()
    }

    internal fun collectorStoppedForAppExit(): Boolean = !collectorSessionActive()

    /**
     * The process can outlive an exit as a cached process; the next launch must not inherit the
     * exit's pause, or DIAG would stay off until the user pressed retry.
     */
    internal fun resumeAfterAppExit() {
        if (!pausedForAppExit) return
        pausedForAppExit = false
        if (!pausedByUser) return
        timber.log.Timber.i("app_exit resume_collector_after_relaunch")
        pausedByUser = false
        restartAttempt = 0
        applyCollectionPolicy(explicitRetry = true)
    }

    private var pausedForAppExit = false

    private fun collectorProcessAlive(): Boolean =
        capture?.processAlive == true || lingeringProcess?.isAlive == true

    private fun collectorSessionActive(): Boolean =
        capture != null || lingeringSession != null || lingeringProcess?.isAlive == true

    private fun currentMode(): DiagRecordingPolicy.Mode {
        if (bandLockDiagHold || UsbDiagHold.active.value) return DiagRecordingPolicy.Mode.Idle
        return DiagRecordingPolicy.mode(
            taskRunning = activeTask != null,
            foreground = foreground,
            serviceMaintained = RootDiagCollectorService.isMaintained || taskExecutionHold > 0,
            paused = pausedByUser,
            collectorAlive = collectorProcessAlive(),
        )
    }

    private fun applyCollectionPolicy(explicitRetry: Boolean = false) {
        val mode = currentMode()
        collectionModeState.value = mode
        if (qmdlTaskId != eligibleQmdlTask()) requestQmdlStop()
        if (DiagRecordingPolicy.shouldListen(mode)) {
            capture?.resumeAfterStop()
            lingeringSession?.resumeAfterStop()
            if (capture == null && (explicitRetry || retryJob == null && signalState.value.status !in setOf(
                    RootDiagStatus.Denied, RootDiagStatus.Unavailable, RootDiagStatus.Unsupported,
                ))) start()
        } else {
            retryJob?.cancel()
            retryJob = null
            val reason = if (pausedByUser) CaptureStop.Paused else CaptureStop.NoListener
            capture?.requestStop(reason)
            lingeringSession?.requestStop(reason)
        }
        publishOverlay(signalState.value.status, signalState.value.records)
        syncCollectorService(signalState.value.status)
    }

    internal fun clearSignaling() {
        firstVisibleMessageId = nextId
        signalingState.value = emptyList()
        DiagJournal.clear(app)
    }

    private fun start() {
        if (capture != null || collectorProcessAlive()) return
        if (!DiagRecordingPolicy.shouldListen(currentMode())) return
        retryJob?.cancel()
        retryJob = null
        simTags.value = false
        SimSelection.updateBindings(null)
        recordingSimGate.reset()
        val session = CaptureSession()
        capture = session
        signalState.value = RootSignalState(
            RootDiagStatus.Checking, lastMeasurements.values.toList() + lastConfiguration.values,
            cachedMeasureIds = lastMeasurements.values.mapTo(mutableSetOf()) { it.id },
            lastNeighborMeasurementAt = signalState.value.lastNeighborMeasurementAt,
        )
        syncCollectorService(RootDiagStatus.Checking)
        // Keep the long-lived pipe reader and JSON decode path off Main.
        // A busy UI must not stop consuming helper stdout and back-pressure DIAG.
        viewModelScope.launch(captureIo) {
            try {
                session.collect()
            } finally {
                capture = null
            }
            if (isActive) onCaptureFinished(session)
        }
    }

    private fun onCaptureFinished(session: CaptureSession) {
        if (session.hasModemPackets) previousCollectorHadPackets = true
        val mode = currentMode()
        collectionModeState.value = mode
        if (lingeringSession === session) {
            if (lingeringReaper?.isActive != true) {
                lingeringProcess?.let { watchLingeringProcess(session, it) }
            }
            syncCollectorService(session.status)
            return
        }
        val canContinue = DiagRecordingPolicy.shouldListen(mode) && !collectorProcessAlive()
        when {
            canContinue && session.restartRequested -> start()
            canContinue && !session.wasAskedToStop && CollectorRestartPolicy.shouldRetry(
                session.status, session.errorCode, hadBeenRunning, restartAttempt,
            ) -> {
                val wait = CollectorRestartPolicy.delayMs(restartAttempt++)
                retryJob = viewModelScope.launch {
                    delay(wait)
                    retryJob = null
                    start()
                }
            }
            else -> syncCollectorService(session.status)
        }
    }

    /**
     * A collector can ignore the initial close/destroy sequence (for example
     * while the diag-router is blocked in a modem call). Keep watching that
     * exact process after the capture coroutine has returned. Once it really
     * exits, release the reference, finalize any recording that could not
     * receive a stop ACK, and run the normal restart/retry decision again.
     */
    private fun watchLingeringProcess(session: CaptureSession, process: Process) {
        lingeringReaper?.cancel()
        lingeringReaper = viewModelScope.launch {
            try {
                while (process.isAlive) delay(LINGERING_PROCESS_POLL_MS)
                if (lingeringProcess !== process || lingeringSession !== session) return@launch
                lingeringProcess = null
                lingeringSession = null
                session.finishLingeringQmdl()
                recordCollectorRecovery("lingering_process_exited")
                onCaptureFinished(session)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } finally {
                if (lingeringReaper === coroutineContext[Job]) lingeringReaper = null
            }
        }
    }

    internal fun updateSimContext(count: Int, subscriptionId: Int?) {
        simCount = count
        selectedSubscriptionId = subscriptionId
        publishCapability()
        androidImsRefresh?.cancel()
        androidImsRefresh = viewModelScope.launch {
            val provider = withContext(Dispatchers.IO) { readAndroidIms(app) }
            imsProviders[provider.name] = provider
            publishCapability()
        }
    }

    internal fun updateBandLockProfile(profile: BandLockProfile) {
        bandLockProfile = profile
        publishCapability()
    }

    private fun syncCollectorService(status: RootDiagStatus) {
        // Never request an FGS during su approval. Promote while the app is still
        // visible, then retain the existing host through background reconnects.
        val mode = currentMode()
        val hold = DiagRecordingPolicy.shouldHoldService(mode)
        if (hold && status == RootDiagStatus.Running) {
            if (!RootDiagCollectorService.isMaintained) {
                val canStart = foreground || taskExecutionHold > 0
                DiagJournal.append(app, JSONObject()
                    .put("type", "collector_service_policy")
                    .put("action", if (canStart) "start" else "defer_background")
                    .put("status", status.name)
                    .put("foreground", foreground)
                    .put("task_hold", taskExecutionHold)
                    .put("t", System.currentTimeMillis()))
                if (canStart) RootDiagCollectorService.start(app)
            }
        } else {
            if (hold && (status == RootDiagStatus.Checking || status == RootDiagStatus.Starting)) return
            if (TaskReplayController.state.value.active) return
            if (RootDiagCollectorService.isMaintained) {
                DiagJournal.append(app, JSONObject()
                    .put("type", "collector_service_policy")
                    .put("action", "stop")
                    .put("status", status.name)
                    .put("foreground", foreground)
                    .put("task_hold", taskExecutionHold)
                    .put("t", System.currentTimeMillis()))
            }
            RootDiagCollectorService.stop(app)
        }
    }

    private fun currentCapability(): DeviceCapabilitySnapshot {
        val permission = ContextCompat.checkSelfPermission(app, Manifest.permission.READ_PHONE_STATE) ==
            PackageManager.PERMISSION_GRANTED
        return DeviceCapabilities.snapshot(
            sdk = Build.VERSION.SDK_INT,
            supportedAbis = Build.SUPPORTED_ABIS,
            manufacturer = Build.MANUFACTURER,
            model = Build.MODEL,
            soc = DeviceSoc.model,
            hardware = Build.HARDWARE,
            simCount = simCount,
            selectedSubscriptionId = selectedSubscriptionId,
            telephonyPermission = permission,
            collectorStatus = signalState.value.status,
            collectorError = signalState.value.errorCode,
            imsProviders = imsProviders.values.toList(),
            bandLock = bandLockProfile,
            imsEvidence = lastImsEvidence,
        )
    }

    private fun publishCapability() {
        capabilityState.value = currentCapability()
    }

    private fun publishOverlay(status: RootDiagStatus, records: List<DiagRecord>) {
        val sim = signalState.value.selectedSim
        val serving = records.filter { it.type == "serving" && it.data.diagSim() == sim }
            .maxByOrNull { it.receivedAt }?.data
        val ims = currentCapability().imsStatus
        val mode = if (status == RootDiagStatus.Running) currentMode() else DiagRecordingPolicy.Mode.Idle
        val recording = qmdlState.value.phase == QmdlPhase.Recording || qmdlState.value.phase == QmdlPhase.Starting
        DiagOverlayState.publish(
            DiagOverlaySnapshot(
                collecting = status == RootDiagStatus.Running,
                recording = recording,
                status = DiagRecordingPolicy.overlayStatus(mode, recording),
                rat = serving?.optString("rat").orEmpty(),
                pci = serving?.optInt("pci", -1)?.takeIf { it >= 0 },
                arfcn = serving?.optInt("arfcn", -1)?.takeIf { it >= 0 },
                rsrp = serving?.optDouble("rsrp")?.takeIf { it.isFinite() },
                rsrq = serving?.optDouble("rsrq")?.takeIf { it.isFinite() },
                sinr = serving?.optDouble("sinr")?.takeIf { it.isFinite() },
                imsReg = ims.headlineKey,
                imsRegSource = ims.evidenceSource.orEmpty(),
                imsAvailable = if (ims.registration == ImsRegistrationUi.Unavailable) false else null,
                imsCall = ims.call ?: overlayImsCall,
                decodeDropped = overlayDropped,
                recordingDropped = qmdlState.value.droppedRecords,
            )
        )
    }

    private inner class CaptureSession {
        private val recordingOwners = DiagRecordingPolicy.RecordingOwners()
        private var lastFormatTask: String? = null
        private var rawFormatTask = false
        val helper = File(app.applicationInfo.nativeLibraryDir, "libwireless_root_diag.so")
        val run = JSONObject().put("type", "collector_run").put("id", nextCollectorRun++)
            .put("started_ms", System.currentTimeMillis()).put("clock_id", SurveyTaskStore.CLOCK_ID)
        // Save the handle on the IO thread even if scope cancellation prevents the result crossing back.
        @Volatile private var process: Process? = null
        val processAlive get() = process?.isAlive == true
        private var stopRequest: CaptureStop? = null
        private var closing = false
        val isStopping get() = stopRequest != null || closing
        val wasAskedToStop get() = stopRequest != null
        var restartRequested = false
            private set
        var status = RootDiagStatus.Checking
            private set
        var errorCode: Int? = null
            private set
        var hasModemPackets = false
        private var silentReconnectRequested = false
        private var servingAcquired = false
        val metrics = mutableMapOf<String, DiagRecord>()
        val cached = lastMeasurements.toMutableMap()
        val lastNeighborMeasurementAt = signalState.value.lastNeighborMeasurementAt.toMutableMap()
        private val nrCarriersBySim = mutableMapOf<Int, RootNrCarriers>()
        private val reception = DiagSimReceptionTracker()
        private var contextEpoch = SimSelection.target.value.epoch
        private var contextChangedAt = 0L
        private val neighborMeasurementsBySim = mutableMapOf<Int, MutableMap<String, Long>>()
        private val nrCarriers get() = nrCarriersBySim.getOrPut(currentRecordSim) { RootNrCarriers() }
        val measurementConfigs = mutableMapOf<String, RrcMeasurementConfig>()
        private var currentRecordSim = 0
        private val processLedgers = mutableMapOf<Int, ProcessEventLedger>()
        private val processLedger get() = processLedgers.getOrPut(currentRecordSim) { ProcessEventLedger() }
        private val thresholdMonitors = mutableMapOf<Int, ThresholdMonitor>()
        private var thresholdMonitorRecording = false
        private val providerNotices = mutableMapOf<String, Pair<ImsProviderStatus, Long>>()

        private fun simKey(key: String) = if (currentRecordSim == 0) key else "$key:sim$currentRecordSim"

        fun resetSubscriptionContext() {
            if (contextEpoch == SimSelection.target.value.epoch) return
            contextEpoch = SimSelection.target.value.epoch
            contextChangedAt = SystemClock.elapsedRealtime()
            metrics.clear()
            cached.clear()
            nrCarriersBySim.clear()
            measurementConfigs.clear()
            neighborMeasurementsBySim.clear()
            lastNeighborMeasurementAt.clear()
            processLedgers.clear()
            thresholdMonitors.clear()
            thresholdMonitorRecording = false
            recentRrc.clear()
            lastEventStates.clear()
            lastChartRecords.clear()
            reception.invalidate()
        }

        private fun ensureSubscriptionContext() {
            if (contextEpoch != SimSelection.target.value.epoch) {
                lastMeasurements.clear()
                lastConfiguration.clear()
                resetSubscriptionContext()
            }
        }

        private fun tagSim(data: JSONObject): JSONObject = data.apply {
            put("sim", currentRecordSim)
            if (!has("dci_source")) put("dci_source", if (currentRecordSim > 0) "tagged" else "untagged")
            put("subscription_epoch", contextEpoch)
        }
        var readyAt: Long? = null
        val pending = ArrayDeque<DiagRecord>()
        private var lastSignalingFlush = 0L
        private val dciGaps = DciGapTracker()
        private val signalingQueueDiagnostics = SignalingQueueDiagnostics()
        private var maxSignalingBatch = 0
        private var maxSignalingWaitMs = 0L
        val startupLog = ArrayDeque<String>()
        val outputFramer = DiagOutputFramer(MAX_LINE_BYTES)
        var lastFlush = 0L
        var lastHeartbeat = SystemClock.elapsedRealtime()
        var statusStallStartedAt = 0L
        var pollReadChunks = 0L
        var pollZeroReadChunks = 0L
        var pollBytesRead = 0L
        var pollLinesRead = 0L
        var pollReadWallTotalMs = 0L
        var pollReadWallMaxMs = 0L
        var pollAvailableMax = 0
        var pollAvailableLast = 0
        var pollAvailableZeroChunks = 0L
        var pollReadChunksAtStatus = 0L
        var pollZeroReadsAtStatus = 0L
        var pollBytesAtStatus = 0L
        var pollLinesAtStatus = 0L
        var pollReadWallMsAtStatus = 0L
        /* A 2026-11-28 export showed runs whose status line stopped for up to
           754 s while other records kept arriving; the old watchdog only counted
           status lines and killed such a process after 16 s, which is what
           turned a native stall into a dead collector. Any line proves the
           child is alive, so liveness and status freshness are tracked apart. */
        var lastLineAt = SystemClock.elapsedRealtime()
        var maxStatusGapMs = 0L
        var statusStalls = 0
        var statusStalled = false
        /* The native snapshot loop reports how long it waited for its own lock
           and how long the QMDL flush took: those are the only two ways the
           periodic status line can be delayed. */
        var maxSnapLockMs = 0L
        var maxSnapQmdlMs = 0L
        var snapshotStalls = 0
        /* Liveness diagnostics. A 2026-11-27 export showed a run that stayed
           "running" for 223 s while its last status was at 29 s: the loop ran
           but the heartbeat path never fired. These markers make the stall
           point identifiable offline instead of guessed. */
        var loopBeatAt = SystemClock.elapsedRealtime()
        var phaseMarker = "start"
        var linesSinceStatus = 0L
        var lastLineType = ""
        var slowLines = 0
        var slowestLineMs = 0L
        var slowestLineType = ""
        var slowPublishes = 0
        var slowestPublishMs = 0L
        var jsonLines = 0L
        var jsonChars = 0L
        var jsonParseDispatched = 0L
        var jsonParseMs = 0L
        var jsonParseMaxMs = 0L
        var jsonParseOverBudget = 0L
        var receivedRecords = 0L
        var receiveWallMs = 0L
        var receiveWallMaxMs = 0L
        var receiveWallOverBudget = 0L
        var invalidJsonLines = 0L
        var invalidJsonOverlongLines = 0L
        var malformedRecords = 0L
        private var invalidJsonReported = 0L
        private var receiveBatchYields = 0L
        private var receiveBatchMaxMs = 0L
        private var readChunkMaxMs = 0L
        private var pollGaps = 0L
        private var pollGapMaxMs = 0L
        var publishCalls = 0L
        var publishWallMs = 0L
        var publishWallMaxMs = 0L
        var publishWallOverBudget = 0L
        private val signalPublishTiming = PublishStageTiming()
        private val ancillaryPublishTiming = PublishStageTiming()
        private val chartPublishTiming = PublishStageTiming()
        private val signalingPublishTiming = PublishStageTiming()
        var exitReason = "exception"
        val lastChartRecords = mutableMapOf<String, Long>()
        val lastEventStates = mutableMapOf<String, String>()
        val recentRrc = mutableMapOf<String, JSONObject>()
        val runTaskIds = linkedSetOf<String>()
        val buffer = ByteArray(8192)
        var qmdlCommand: Char? = null
        var qmdlDeadline: Long? = null
        var previousCaPacket = ""
        var previousCaPacketAt = 0L
        var previousNrConfig = ""
        var previousNrConfigAt = 0L
        var previousCaCounts = 0 to 0
        private var previousSinrSim: Int? = null
        private var previousSinrRows = emptyMap<Int, NrCarrier>()
        private var lastChartSampleAt = 0L
        private var lastAncillaryPublishAt = 0L

        init {
            if (collectorRuns.size == MAX_COLLECTOR_RUNS) collectorRuns.removeFirst()
            collectorRuns.addLast(run)
            lastCollectorStatus = null
            simMeasurementStatus.clear()
            lastCollectorStatusAtElapsed = 0L
        }

        fun requestStop(reason: CaptureStop) {
            if (stopRequest == null) {
                stopRequest = reason
                recordCollectorRecovery("stop_requested_${reason.trace}")
            }
            restartRequested = reason.restart && !pausedByUser
            requestQmdlStop()
        }

        fun resumeAfterStop() {
            restartRequested = !pausedByUser
        }

        private fun performanceSnapshot() = JSONObject()
            .put("json_lines", jsonLines)
            .put("json_chars", jsonChars)
            .put("json_parse_dispatched", jsonParseDispatched)
            .put("json_parse_wall_ms", jsonParseMs)
            .put("json_parse_max_ms", jsonParseMaxMs)
            .put("json_parse_over_16ms", jsonParseOverBudget)
            .put("invalid_json_lines", invalidJsonLines)
            .put("invalid_json_overlong_lines", invalidJsonOverlongLines)
            .put("malformed_records", malformedRecords)
            .put("records_received", receivedRecords)
            .put("receive_wall_ms", receiveWallMs)
            .put("receive_wall_max_ms", receiveWallMaxMs)
            .put("receive_wall_over_16ms", receiveWallOverBudget)
            .put("receive_batch_yields", receiveBatchYields)
            .put("receive_batch_max_ms", receiveBatchMaxMs)
            .put("read_chunk_max_ms", readChunkMaxMs)
            .put("poll_gaps", pollGaps)
            .put("poll_gap_max_ms", pollGapMaxMs)
            .put("publish_calls", publishCalls)
            .put("publish_wall_ms", publishWallMs)
            .put("publish_wall_max_ms", publishWallMaxMs)
            .put("publish_wall_over_16ms", publishWallOverBudget)
            .put("signaling_rows", signalingState.value.size)
            .put("signaling_batch_max", maxSignalingBatch)
            .put("signaling_wait_max_ms", maxSignalingWaitMs)
            .put("signaling_pending_overflow_count", signalingQueueDiagnostics.pendingOverflowCount)
            .put("signaling_modem_time_backstep_count", signalingQueueDiagnostics.modemTimeBackstepCount)
            .put("signaling_modem_time_backstep_max_ms", signalingQueueDiagnostics.modemTimeBackstepMaxMs)
            .put("publish_stages", JSONObject()
                .put("signal", signalPublishTiming.snapshot())
                .put("ancillary", ancillaryPublishTiming.snapshot())
                .put("chart", chartPublishTiming.snapshot())
                .put("signaling", signalingPublishTiming.snapshot()))

        fun updatePerformanceSnapshot() {
            run.put("performance", performanceSnapshot())
        }

        private fun publish(now: Long) {
            val publishStarted = SystemClock.elapsedRealtime()
            var started = publishStarted
            publishMeasurements(now)
            signalPublishTiming.record(SystemClock.elapsedRealtime() - started)
            if (lastAncillaryPublishAt == 0L || now - lastAncillaryPublishAt >= ANCILLARY_PUBLISH_INTERVAL_MS) {
                started = SystemClock.elapsedRealtime()
                publishOverlay(status, signalState.value.records)
                publishCapability()
                ancillaryPublishTiming.record(SystemClock.elapsedRealtime() - started)
                lastAncillaryPublishAt = now
            }
            if (status == RootDiagStatus.Running &&
                (lastChartSampleAt == 0L || now - lastChartSampleAt >= CHART_SAMPLE_INTERVAL_MS)) {
                started = SystemClock.elapsedRealtime()
                publishCharts()
                chartPublishTiming.record(SystemClock.elapsedRealtime() - started)
                lastChartSampleAt = now
            }
            if (pending.isNotEmpty()) publishSignaling()
            val cost = SystemClock.elapsedRealtime() - publishStarted
            publishCalls++
            publishWallMs += cost
            publishWallMaxMs = maxOf(publishWallMaxMs, cost)
            if (cost > PERFORMANCE_BUDGET_MS) publishWallOverBudget++
            if (cost >= SLOW_LINE_MS) {
                slowPublishes++
                slowestPublishMs = maxOf(slowestPublishMs, cost)
            }
        }

        private fun publishMeasurements(now: Long) {
            ensureSubscriptionContext()
            metrics.entries.removeAll { (_, record) ->
                when (record.type) {
                    "nr_rach", "lte_rach" -> false
                    "nr_ssb_rx" -> now - record.receivedAt > NR_RX_SAMPLE_TIMEOUT
                    else -> now - record.receivedAt > DIAG_MEASUREMENT_TIMEOUT_MS
                }
            }
            if (readyAt?.let { now - it > DIAG_MEASUREMENT_TIMEOUT_MS } == true) cached.clear()
            lastMeasurements.clear()
            lastMeasurements.putAll(cached)
            lastMeasurements.putAll(metrics)
            val errorDetails = if (status == RootDiagStatus.Unsupported) startupLog.toList() else emptyList()
            val cachedIds = (if (status == RootDiagStatus.Stopped) lastMeasurements else cached)
                .values.mapTo(mutableSetOf()) { it.id }
            if (status == RootDiagStatus.Running) {
                hadBeenRunning = true
                restartAttempt = 0
            }
            val radioSim = displaySim()
            val carriers = if (status == RootDiagStatus.Running) nrCarriersBySim[radioSim]?.snapshot(now).orEmpty() else emptyList()
            publishSccSinrDiagnostics(radioSim, carriers, now)
            val retained = carriers.count { it.lastObservation() }
            val caCounts = carriers.size - retained to retained
            if (caCounts != previousCaCounts) {
                recordNrCaObservation(JSONObject().put("type", "root_nr_carriers")
                    .put("t", System.currentTimeMillis()).put("elapsed_ms", now)
                    .put("collector_run", run.optLong("id")).put("current_rows", caCounts.first)
                    .put("retained_rows", caCounts.second))
                previousCaCounts = caCounts
            }
            signalState.value = RootSignalState(
                status, lastMeasurements.values.toList() + lastConfiguration.values,
                errorCode, errorDetails, cachedIds,
                failureReason = CollectorRestartPolicy.collectorReason(status, errorCode).takeIf {
                    status == RootDiagStatus.Unsupported || status == RootDiagStatus.Denied ||
                        status == RootDiagStatus.Unavailable
                },
                nrCarriers = carriers,
                hasModemPackets = hasModemPackets,
                modemWaitTimedOut = status == RootDiagStatus.Running && !hasModemPackets &&
                    readyAt?.let { now - it >= MODEM_WAIT_TIMEOUT } == true,
                lastNeighborMeasurementAt = neighborMeasurementsBySim[radioSim]?.toMap().orEmpty(),
                selectedSim = radioSim,
                simTagged = simTags.value,
                simReception = reception.snapshot(),
                subscriptionEpoch = contextEpoch,
            )
            if (status == RootDiagStatus.Running && !hasModemPackets &&
                previousCollectorHadPackets && !silentReconnectRequested &&
                automaticSilentReconnects < MAX_AUTOMATIC_SILENT_RECONNECTS &&
                readyAt?.let { now - it >= MODEM_WAIT_TIMEOUT } == true &&
                qmdlState.value.phase == QmdlPhase.Idle && !qmdlState.value.recovering &&
                stopRequest == null && DiagRecordingPolicy.shouldListen(currentMode())) {
                silentReconnectRequested = true
                automaticSilentReconnects++
                recordCollectorRecovery(
                    "auto_silent_reconnect",
                    packetAgeMs = modemPacketAge(now),
                    check = automaticSilentReconnects,
                )
                requestStop(CaptureStop.SilentReconnect)
            }
        }

        private fun displaySim(): Int {
            val servingRows = metrics.values.filter { it.type == "serving" }
            val autoSim = SimSelection.automaticSim(servingRows.map { it.data.diagSim() })
            return SimSelection.resolve(simTags.value, SimSelection.diagnosticSim(simTags.value), autoSim)
        }

        private fun publishCharts() {
            for (rat in listOf("NR", "LTE")) {
                val perSim = metrics.values.filter {
                    it.type == "serving" && it.data.optString("rat") == rat
                }.groupBy { it.data.diagSim() }
                for ((sim, rows) in perSim) {
                    val record = rows.maxByOrNull { it.id } ?: continue
                    if (lastChartRecords.put("$sim:$rat", record.id) != record.id) {
                        val protocol = if (rat == "NR") CellularProtocol.NR else CellularProtocol.LTE
                        chartFor(rat, sim).recordSignal(protocol,
                            record.data.optDouble("rsrp").takeIf { it.isFinite() }?.toInt())
                    }
                }
            }
        }

        private fun publishSignaling() {
            while (pending.isNotEmpty() && pending.first().id < firstVisibleMessageId) pending.removeFirst()
            if (pending.isEmpty()) return
            lastSignalingFlush = SystemClock.elapsedRealtime()
            maxSignalingBatch = maxOf(maxSignalingBatch, pending.size)
            maxSignalingWaitMs = maxOf(maxSignalingWaitMs, lastSignalingFlush - pending.first().receivedAt)
            var detailChars = 0
            val latest = if (pending.any { it.type == "sip" }) {
                val chronological = signalingState.value.asReversed() + pending
                SipRecordDedupe.apply(chronological) { it.sipIdentity() }.asReversed().asSequence()
            } else {
                pending.asReversed().asSequence() + signalingState.value.asSequence()
            }
            signalingState.value = latest
                .take(MAX_MESSAGES)
                .takeWhile { record ->
                    detailChars += record.decodedTree.length +
                        record.data.optString("decoded_tree_private").length
                    detailChars <= MAX_DETAIL_CHARS
                }.toList()
            pending.clear()
            signalingPublishTiming.record(SystemClock.elapsedRealtime() - lastSignalingFlush)
        }

        fun storeMeasurement(key: String, record: DiagRecord) {
            tagSim(record.data)
            val scopedKey = simKey(key)
            cached.remove(scopedKey)
            val previous = metrics.put(scopedKey, record)
            if (record.startsLiveServing(previous)) servingAcquired = true
            val rat = when (record.type) {
                "lte_meas" -> "LTE"
                "nr_meas", "nr_neighbor_sinr" -> "NR"
                else -> return
            }
            lastNeighborMeasurementAt[rat] = record.receivedAt
            neighborMeasurementsBySim.getOrPut(currentRecordSim) { mutableMapOf() }[rat] = record.receivedAt
        }

        fun removeMeasurements(prefix: String) {
            metrics.entries.removeAll { it.key.startsWith(prefix) && it.value.data.diagSim() == currentRecordSim }
            cached.entries.removeAll { it.key.startsWith(prefix) && it.value.data.diagSim() == currentRecordSim }
        }

        fun storeCellConfiguration(key: String, record: DiagRecord, data: JSONObject) {
            lastConfiguration.remove(simKey(key))
            lastConfiguration[simKey(key)] = record.copy(data = tagSim(data))
            val prefix = key.substringBefore(':') + ":"
            val keys = lastConfiguration.entries.filter {
                it.key.startsWith(prefix) && it.value.data.diagSim() == currentRecordSim
            }.map { it.key }
            if (keys.size > MAX_BROADCAST_CELLS) lastConfiguration.remove(keys.first())
        }

        fun storeSchedulingSamples(record: DiagRecord) {
            val tech = if (record.type.startsWith("nr_")) "NR" else "LTE"
            val data = record.data
            val serving = metrics[simKey("serving:$tech")]?.data
            val channel = if (tech == "NR") "arfcn" else "earfcn"
            val pci = data.optInt("pci", serving?.optInt("pci", -1) ?: -1)
            val arfcn = data.optInt(channel, serving?.optInt("arfcn", -1) ?: -1)
            if (pci < 0 || arfcn < (if (tech == "NR") 1 else 0)) return
            fun keep(row: JSONObject, group: String) {
                val cc = row.optInt("cc", -1)
                if (cc !in 0..15) return
                if (record.type == "nr_dl_sched" && cc == 0 &&
                    (row.optInt("pci", pci) != pci || row.optInt("arfcn", arfcn) != arfcn)) return
                val sample = JSONObject(row.toString()).put("type", "schedule_sample")
                    .put("rat", tech).put("group", group).put("serving_pci", pci).put("serving_arfcn", arfcn)
                    .put("dt_ms", data.optLong("dt_ms", -1)).put("tentative", if (record.isEstimated()) 1 else 0)
                storeMeasurement("schedule_sample:$tech:$pci:$arfcn:$group:$cc", record.copy(data = sample))
            }
            if (record.type.endsWith("_csf")) {
                keep(data, record.type)
                return
            }
            val rows = data.optJSONArray(if (record.type == "nr_pdsch") "recs" else "cc") ?: return
            for (i in 0 until rows.length()) {
                val row = rows.optJSONObject(i) ?: continue
                when {
                    record.type.endsWith("_ul_pwr") || record.type.startsWith("lte_pucch_") -> {
                        if (row.has("pusch_dbm")) keep(row, "${record.type}:pusch")
                        if (row.has("pucch_dbm")) keep(row, "${record.type}:pucch")
                    }
                    record.type == "lte_ul_tx" -> {
                        if (row.has("mcs_avg") || row.has("retx_pct")) keep(row, record.type)
                        if (row.has("pucch_dbm")) keep(row, "${record.type}:pucch")
                    }
                    record.type == "nr_pdsch" -> if (row.has("bler_pct") || row.has("retx_pct") || row.has("phy_tb_mbps")) keep(row, record.type)
                    record.type == "lte_rank" -> if (row.has("rank_avg") || row.has("tx") || row.has("rx")) keep(row, record.type)
                    record.type.endsWith("_grants") -> {
                        if (data.optLong("dt_ms", 0) > 0 &&
                            row.optLong("ul_grants", -1) >= 0 && row.optLong("dl_grants", -1) >= 0)
                            keep(row, record.type)
                    }
                    row.optInt("tb") > 0 -> keep(row, record.type)
                }
            }
        }

        private suspend fun receive(value: JSONObject) {
            ensureSubscriptionContext()
            // Lift the raw PDU off first so no journal, task file or export below sees it.
            val rawPdu = RawPdu.take(value)
            val rawText = (value.remove("raw_text_private") as? String)?.takeIf(String::isNotBlank)
            val now = SystemClock.elapsedRealtime()
            lastLineAt = now
            val receivedTime = System.currentTimeMillis()
            val type = value.optString("type")
            val receivedEpoch = contextEpoch
            currentRecordSim = value.diagSim()
            // Task ownership is metadata for replay; it never gates the live stream.
            val tasks = taskStore
            val fileTask = qmdlTaskId?.takeIf { qmdlState.value.phase != QmdlPhase.Idle }
            val observationTask = tasks?.active?.value
            if (lastFormatTask != observationTask?.id) {
                lastFormatTask = observationTask?.id
                rawFormatTask = observationTask != null && observationTask.needLog &&
                    DiagRecordingPolicy.automaticRecordingFormat(true, recallSurveyRecordingFormat(app, observationTask.id)) != null
            }
            val sequence = if (value.has("record_sequence")) value.optLong("record_sequence") else null
            val taskId = recordingOwners.resolve(sequence, value.optString("record_session"),
                fileTask, observationTask?.id, rawFormatTask)
            val task = observationTask?.takeIf {
                (sequence == null || it.id == taskId) &&
                    it.ownsDiagnostic(value.optLong("t"), receivedTime, now, SurveyTaskStore.CLOCK_ID)
            }
            value.put("task_id", taskId ?: JSONObject.NULL).put("received_time_ms", receivedTime)
                .put("received_elapsed_ms", now).put("clock_id", SurveyTaskStore.CLOCK_ID)
                .put("collector_run", run.optLong("id"))
                .put("subscription_epoch", contextEpoch)
                .put("selected_slot", SimSelection.target.value.slot)
                .put("display_subscription_id", SimSelection.target.value.subscriptionId ?: JSONObject.NULL)
            if (taskId != null && runTaskIds.add(taskId)) run.put("task_ids", JSONArray(runTaskIds.toList()))
            val messageRat = value.optString("rat")
            applyDiagEventSemantics(value, type)
            associateRrcEvent(value, type, messageRat, now)
            if (type in processObservationTypes && !value.has("message_id")) value.put("message_id", nextId)
            val stateKey = simKey("$type:${value.optString("rat")}")
            val state = listOf("state", "reg", "call", "status").joinToString(":") { value.optString(it) }
            val isStateChange = type in setOf("nas_mm", "ims_reg", "ims_call", "ims_state") &&
                state.replace(":", "").isNotBlank() && lastEventStates.put(stateKey, state) != state
            val completion = type == "rrc" && value.optString("msg") in setOf(
                "rrcSetupComplete", "rrcConnectionSetupComplete", "rrcResumeComplete", "rrcConnectionResumeComplete",
                "rrcReconfigurationComplete", "rrcConnectionReconfigurationComplete",
                "rrcReestablishmentComplete", "rrcConnectionReestablishmentComplete", "securityModeFailure",
            )
            val timelineEvent = type in setOf("event", "cell_change", "nas_release", "nr_rach", "lte_rach") || isStateChange || completion
            if (timelineEvent) value.put("timeline_event", true)
            val persistPrimary = shouldPersistPrimaryData(value)
            if (persistPrimary && tasks != null && task != null && timelineEvent && type != "nr_rach") {
                appendTaskEvent(tasks, task, value, type, messageRat, state, receivedTime, now)
            }
            if (type == "status") {
                receiveStatus(value, now)
                // The heartbeat is the only steady clock once a KPI stream goes quiet;
                // it is what closes a period whose samples simply stopped.
                emitThresholdTransitions(tickThresholdMonitors(now), task, tasks, value, now)
                val receipts = JSONArray()
                reception.snapshot().forEach { (sim, source) ->
                    receipts.put(JSONObject().put("sim", sim).put("packets", source.packets)
                        .put("last_packet_age_ms", source.packetAge(now) ?: JSONObject.NULL)
                        .put("last_record_age_ms", source.lastRecordAt?.let { now - it } ?: JSONObject.NULL)
                        .put("last_serving_age_ms", source.lastServingAt?.let { now - it } ?: JSONObject.NULL)
                        .put("last_measurement_age_ms", source.lastMeasurementAt?.let { now - it } ?: JSONObject.NULL))
                }
                val target = SimSelection.target.value
                value.put("sim_reception", receipts).put("selected_slot", target.slot)
                    .put("android_subscription_id", target.subscriptionId ?: JSONObject.NULL)
                    .put("default_data_subscription_id", target.defaultDataSubscriptionId ?: JSONObject.NULL)
                    .put("topology", target.topology)
                    .put("diagnostic_sim", SimSelection.diagnosticSim(value.optBoolean("dci_sim_tags")))
            }
            if (type == "ims_provider") {
                val provider = ImsProviderStatus(value.optString("name"), value.optString("status"),
                    if (value.has("available")) value.optBoolean("available") else null, value.optString("detail"))
                val previous = providerNotices[provider.name]
                if (previous?.first == provider && now - previous.second < 60_000) return
                providerNotices[provider.name] = provider to now
            }
            if (persistPrimary && type == "rrc") dciGaps.onRrc(value)
            if (persistPrimary && type == "status") {
                dciGaps.observe(value)?.let { phase ->
                    // Old status heartbeats are filtered when exporting after a restart.
                    val gap = JSONObject().put("type", "dci_log_gap").put("phase", phase)
                    for (key in listOf("t", "clock_id", "collector_run", "task_id", "selected_slot",
                        "diagnostic_sim", "subscription_epoch", "dci_proc", "dci_last_log_mono_ms", "dci_resume_mono_ms",
                        "dci_callbacks", "dci_log_age_ms", "dci_log_gaps_2s", "dci_log_last_gap_ms",
                        "dci_log_inflight", "dci_log_max_work_ms", "dci_client_generation", "dci_channel",
                        "dci_realtime_status", "dci_health", "decode_queued", "diag_recovery_age_s")) {
                        if (value.has(key)) gap.put(key, value.opt(key))
                    }
                    dciGaps.annotate(gap)
                    DiagJournal.append(app, gap)
                }
            }
            if (persistPrimary) recordDiagnostic(value)
            if (contextEpoch != receivedEpoch) return
            // A native serving snapshot can outlive a SIM replacement; wait for a new observation.
            if (type == "serving" && contextChangedAt > 0 &&
                now - value.optLong("seen_age_ms", Long.MAX_VALUE) < contextChangedAt) return
            if (value.has("dci_source") || currentRecordSim > 0) {
                val serving = type == "serving"
                reception.record(currentRecordSim, now,
                    value.optLong("seen_age_ms", -1).takeIf { serving },
                    value.optLong("meas_age_ms", value.optLong("seen_age_ms", -1))
                        .takeIf { serving && value.optDouble("rsrp") in -160.0..-20.0 })
            }
            when (type) {
                "status" -> Unit
                "ims_provider" -> receiveImsProvider(value)
                "ims_state", "ims_reg", "ims_call" -> receiveImsEvidence(value, type, isStateChange, now)
                "qmdl" -> receiveQmdl(value)
                "mr_sample", "neighbor_probe_sample", "unknown_layout", "layout_seen",
                "dci_channel", "dci_health", "dci_registration", "dci_buffer", "diag_recovery", "sim_measurement_status" -> Unit
                "nr_ca_state" -> receiveCaState(value, now)
                else -> receiveRadioRecord(value, messageRat, now, task, tasks, rawPdu, rawText)
            }
        }

        /**
         * Labels a modem DIAG event with a Chinese title, a family, a phase and a
         * non-claim. Only display fields are touched: `msg`/`event` keep the
         * collector's English name so the raw evidence stays exportable.
         */
        private fun applyDiagEventSemantics(value: JSONObject, type: String) {
            if (type != "event") return
            val eventId = value.optInt("event_id", -1)
            if (!DiagEventSemantics.isHardwareEvent(value.optString("src"), eventId)) return
            val meaning = DiagEventSemantics.of(eventId) ?: return
            value.put("family", meaning.family)
                .put("phase", meaning.phase)
                .put("non_claim", meaning.nonClaim)
                .put("title_key", meaning.titleKey)
                .put("title_zh", meaning.titleZh)
                .put("display_msg", meaning.titleZh)
                .put("evidence", "diag_event_$eventId")
        }

        private fun associateRrcEvent(value: JSONObject, type: String, rat: String, now: Long) {
            if (type == "rrc") {
                value.put("message_id", nextId)
                recentRrc[simKey(rat)] = value
            }
            if (type != "event") return
            val recent = recentRrc[simKey(rat)]?.takeIf {
                it.optString("task_id") == value.optString("task_id") &&
                    now - it.optLong("received_elapsed_ms") in 0..1_000
            } ?: return
            val parent = recent.takeIf { it.optString("msg") == value.optString("msg") }
            if (parent != null) {
                for (key in listOf("pci", "arfcn", "src", "rrc_transaction_id", "cause", "tentative", "guess", "decode_incomplete")) {
                    if (!value.has(key) && parent.has(key)) value.put(key, parent.get(key))
                }
                value.put("related_message_id", parent.optLong("message_id"))
                return
            }
            /* A modem event name never equals an RRC message name, so the match above
               cannot fire for it. Fall back to the nearest RRC message on the same RAT
               and SIM, carry only the cell context, and mark the link as temporal: it
               is a neighbour in time, not a proven cause, and no cause/transaction id
               is inherited. */
            if (!DiagEventSemantics.isHardwareEvent(value.optString("src"), value.optInt("event_id", -1))) return
            if (!recent.has("message_id")) return
            for (key in listOf("pci", "arfcn")) {
                if (!value.has(key) && recent.has(key)) value.put(key, recent.get(key))
            }
            value.put("related_message_id", recent.optLong("message_id"))
            value.put("association_basis", "time_window")
        }

        /**
         * Maps a measurement record onto threshold-rule samples. Extraction
         * lives in ThresholdFeeds so the gating (what counts as a sample at
         * all) stays pure and unit-tested; this only picks the fields.
         */
        private fun feedThresholdMonitor(value: JSONObject, type: String, now: Long): List<Pair<Int, ThresholdTransition>> {
            if (!thresholdMonitorActive()) return emptyList()
            if (type != "layer_throughput" && type != "serving" && type != "nr_pdsch") return emptyList()
            val monitor = thresholdMonitors.getOrPut(currentRecordSim) { ThresholdMonitor(currentRecordSim) }
            val transitions: List<ThresholdTransition> = when (type) {
                "layer_throughput" -> {
                    val mbps = ThresholdFeeds.nrPdcpDlMbps(
                        value.optString("rat"), value.optString("layer"), value.optString("dir"),
                        value.optDouble("mbps", Double.NaN).takeIf { it.isFinite() },
                    )
                    if (mbps == null) emptyList()
                    else monitor.sample(ThresholdRules.NR_PDCP_DL_LOW.key, mbps, now)
                }
                "serving" -> {
                    val rsrp = value.optDouble("rsrp", Double.NaN).takeIf { it.isFinite() }
                    val rule = ThresholdFeeds.weakRsrpRule(value.optString("rat"), rsrp)
                    if (rule == null || rsrp == null) emptyList()
                    else monitor.sample(rule, rsrp, now,
                        value.optInt("pci", -1).takeIf { it >= 0 },
                        value.optInt("arfcn", -1).takeIf { it >= 0 })
                }
                "nr_pdsch" -> {
                    val recs = value.optJSONArray("recs")
                    val bler = if (recs == null) null else (0 until recs.length()).firstNotNullOfOrNull { index ->
                        val row = recs.optJSONObject(index) ?: return@firstNotNullOfOrNull null
                        ThresholdFeeds.nrPdschCc0Bler(
                            row.optInt("cc", -1),
                            row.optDouble("bler_pct", Double.NaN).takeIf { it.isFinite() },
                            row.optLong("crc_pass", 0), row.optLong("crc_fail", 0),
                        )
                    }
                    if (bler == null) emptyList()
                    else monitor.sample(ThresholdRules.NR_PDSCH_BLER_HIGH.key, bler, now,
                        value.optInt("pci", -1).takeIf { it >= 0 },
                        value.optInt("arfcn", -1).takeIf { it >= 0 })
                }
                else -> emptyList()
            }
            return transitions.map { currentRecordSim to it }
        }

        private fun tickThresholdMonitors(now: Long): List<Pair<Int, ThresholdTransition>> =
            if (!thresholdMonitorActive()) emptyList()
            else thresholdMonitors.flatMap { (sim, monitor) -> monitor.tick(now).map { sim to it } }

        private fun thresholdMonitorActive(): Boolean {
            val active = qmdlState.value.phase == QmdlPhase.Recording
            if (!active && thresholdMonitorRecording) thresholdMonitors.clear()
            thresholdMonitorRecording = active
            return active
        }

        /**
         * Publishes threshold transitions through the same channels as process
         * events: diagnostic journal, signaling list and, when a task owns the
         * stream, the task event store that the map and reports read.
         */
        private suspend fun emitThresholdTransitions(
            transitions: List<Pair<Int, ThresholdTransition>>,
            task: SurveyTask?,
            tasks: SurveyTaskStore?,
            value: JSONObject,
            now: Long,
        ) {
            for ((sim, transition) in transitions) {
                val rule = transition.rule
                val json = JSONObject()
                    .put("type", "threshold_period")
                    .put("event", "threshold_period")
                    .put("msg", rule.titleZh)
                    .put("display_msg", rule.titleZh)
                    .put("title_key", rule.titleKey)
                    .put("title_zh", rule.titleZh)
                    .put("threshold_key", rule.key)
                    .put("family", "threshold")
                    .put("phase", transition.phase)
                    .put("non_claim", rule.nonClaim)
                    .put("non_claim_general", THRESHOLD_NON_CLAIM_GENERAL)
                    .put("threshold", rule.threshold)
                    .put("unit", rule.unit)
                    .put("value", transition.value)
                    .put("rat", rule.rat)
                    .put("period_start_ms", transition.startedAt)
                    .put("received_time_ms", value.optLong("received_time_ms"))
                    .put("received_elapsed_ms", now)
                    .put("clock_id", SurveyTaskStore.CLOCK_ID)
                    .put("collector_run", value.opt("collector_run"))
                    .put("task_id", value.opt("task_id"))
                    .put("timeline_event", true)
                    .put("t", value.optLong("t"))
                    .put("sim", sim)
                    .put("dci_source", if (sim > 0) "tagged" else "untagged")
                    .put("subscription_epoch", contextEpoch)
                transition.pci?.let { json.put("pci", it) }
                transition.arfcn?.let { json.put("arfcn", it) }
                if (transition.phase == "end") {
                    json.put("period_end_ms", transition.endedAt)
                        .put("duration_ms", transition.endedAt - transition.startedAt)
                        .put("sample_count", transition.sampleCount)
                        .put("end_basis", transition.endBasis)
                }
                recordDiagnostic(json)
                queueSignaling(pending, DiagRecord(nextId++, now, json), signalingQueueDiagnostics)
                if (task != null) {
                    val title = rule.titleZh + if (transition.phase == "end") " 结束" else " 开始"
                    val detail = listOfNotNull(
                        "rule=${rule.key}",
                        "phase=${transition.phase}",
                        "threshold=${rule.threshold} ${rule.unit}",
                        "value=${transition.value}",
                        "period_start_ms=${transition.startedAt}",
                        if (transition.phase == "end") "duration_ms=${transition.endedAt - transition.startedAt}" else null,
                        if (transition.phase == "end") "sample_count=${transition.sampleCount}" else null,
                        transition.endBasis?.let { "end_basis=$it" },
                        "non_claim=${rule.nonClaim}",
                        "non_claim_general=$THRESHOLD_NON_CLAIM_GENERAL",
                    ).joinToString(" · ")
                    try {
                        withContext(Dispatchers.IO) {
                            tasks?.append(SurveyEvent(
                                java.util.UUID.randomUUID().toString(), task.id,
                                value.optLong("received_time_ms").takeIf { it > 0 } ?: System.currentTimeMillis(),
                                now, SurveyTaskStore.CLOCK_ID, "root_diag", "threshold_period",
                                title, detail,
                                rat = rule.rat.takeIf { it == "NR" || it == "LTE" },
                                pci = transition.pci, arfcn = transition.arfcn,
                                sourceTimeMs = value.optLong("t").takeIf { it > 0 },
                                timeBasis = "received",
                            ))
                        }
                    } catch (error: android.database.SQLException) {
                        timber.log.Timber.w(error, "Could not save threshold event")
                    }
                }
            }
        }

        private suspend fun appendTaskEvent(
            tasks: SurveyTaskStore,
            task: SurveyTask,
            value: JSONObject,
            type: String,
            messageRat: String,
            state: String,
            receivedTime: Long,
            now: Long,
        ) {
            val rat = messageRat.takeIf { it == "NR" || it == "LTE" }
            // A private DIAG stream has no reliable Android subscription ID.
            val estimated = value.optInt("tentative") == 1 || value.optInt("guess") == 1
            val sourceTime = value.optLong("t")
            val sourceAge = receivedTime - sourceTime
            val fresh = sourceTime > 0 && sourceAge in 0..10_000
            val pci = value.optInt("to_pci", value.optInt("pci", -1)).takeIf { !estimated && fresh && it in 0..1007 }
            val arfcn = value.optInt("to_arfcn", value.optInt("arfcn", -1)).takeIf { !estimated && fresh && it >= 0 }
            val title = formatDiagnosticEventTitle(
                type = type,
                rat = rat,
                messageRat = messageRat,
                msg = value.optString("msg"),
                event = value.optString("event"),
                psi = value.optInt("psi", -1),
                ebi = value.optInt("ebi", -1),
                state = state,
                estimated = estimated,
                eventId = if (value.optString("src") == "EVENT") value.optInt("event_id", -1) else -1,
            )
            val safeValue = redactDiagnostic(value)
            val details = listOf("msg", "cause", "why", "from_pci", "from_arfcn", "to_pci",
                "to_arfcn", "rrc_transaction_id", "related_message_id", "collector_run", "src", "event_id",
                "tentative", "guess", "decode_incomplete")
                .filter { safeValue.has(it) }.joinToString(" · ") { "$it=${safeValue.opt(it)}" }
            try {
                withContext(Dispatchers.IO) {
                    tasks.append(SurveyEvent(java.util.UUID.randomUUID().toString(), task.id,
                        if (fresh) sourceTime else receivedTime, if (fresh) now - sourceAge else now,
                        SurveyTaskStore.CLOCK_ID, "root_diag", type,
                        title, details, rat = rat, pci = pci, arfcn = arfcn,
                        sourceTimeMs = sourceTime.takeIf { it > 0 },
                        timeBasis = if (fresh) "source_age_adjusted" else "received"))
                }
            } catch (error: android.database.SQLException) {
                timber.log.Timber.w(error, "Could not save DIAG event")
            }
        }

        private fun receiveStatus(value: JSONObject, now: Long) {
            val state = value.optString("state")
            run.put("last_status", value)
            if (state == "running") run.put("last_running_status", value)
            val next = when (state) {
                "authorized" -> RootDiagStatus.Starting
                "running" -> RootDiagStatus.Running
                "restarting" -> RootDiagStatus.Starting
                "start_error", "error" -> RootDiagStatus.Unsupported
                "denied" -> RootDiagStatus.Denied
                else -> return
            }
            if (next == RootDiagStatus.Running && readyAt == null) readyAt = now
            val statusGap = now - lastHeartbeat
            if (statusGap > maxStatusGapMs) maxStatusGapMs = statusGap
            if (statusStalled) {
                val stallDuration = if (statusStallStartedAt > 0) now - statusStallStartedAt else statusGap
                DiagJournal.append(app, statusGapDiagnostic("collector_status_recovered", now)
                    .put("status_gap_ms", statusGap)
                    .put("stall_duration_ms", stallDuration)
                    .put("recovered_status_t", value.optLong("t", -1))
                    .put("recovered_status_uptime_s", value.optLong("uptime_s", -1))
                    .put("recovered_status_pkts", value.optLong("pkts", -1))
                    .put("recovered_status_dci_callbacks", value.optLong("dci_callbacks", -1)))
            }
            statusStallStartedAt = 0L
            statusStalled = false
            status = next
            errorCode = value.optInt("rc").takeIf { it != 0 }
            lastCollectorStatusAtElapsed = now
            linesSinceStatus = 0L
            hasModemPackets = value.optLong("pkts") > 0
            if (hasModemPackets) {
                previousCollectorHadPackets = true
                automaticSilentReconnects = 0
            }
            for ((sim, key) in listOf(0 to "dci_unknown_pkts", 1 to "dci_sim1_pkts", 2 to "dci_sim2_pkts")) {
                if (value.has(key)) reception.packets(sim, value.optLong(key), now)
            }
            lastHeartbeat = now
            pollReadChunksAtStatus = pollReadChunks
            pollZeroReadsAtStatus = pollZeroReadChunks
            pollBytesAtStatus = pollBytesRead
            pollLinesAtStatus = pollLinesRead
            pollReadWallMsAtStatus = pollReadWallTotalMs
            val snapLock = value.optLong("snap_lock_ms")
            val snapQmdl = value.optLong("snap_qmdl_ms")
            if (snapLock > 0 || snapQmdl > 0) {
                if (snapLock > maxSnapLockMs) maxSnapLockMs = snapLock
                if (snapQmdl > maxSnapQmdlMs) maxSnapQmdlMs = snapQmdl
                snapshotStalls++
            }
            overlayDropped = value.optLong("decode_dropped")
        }

        private fun receiveImsProvider(value: JSONObject) {
            val name = value.optString("name")
            if (name.isBlank()) return
            val statusName = value.optString("status")
            val available = if (value.has("available")) value.optBoolean("available") else null
            val provider = ImsProviderStatus(name, statusName, available, value.optString("detail"))
            if (imsProviders.put(name, provider) != provider) publishCapability()
        }

        private fun receiveImsEvidence(value: JSONObject, type: String, isStateChange: Boolean, now: Long) {
            val registration = value.optString("reg").ifBlank { value.optString("result") }
            val inferred = value.optInt("reg_inferred") == 1 || value.optBoolean("reg_inferred")
            val source = when {
                inferred -> "inferred"
                value.optString("why").isNotBlank() -> value.optString("why")
                value.optString("call_src").isNotBlank() -> value.optString("call_src")
                value.optString("src").isNotBlank() -> value.optString("src")
                else -> type
            }
            val call = value.optString("call").takeIf { it.isNotBlank() } ?: lastImsEvidence?.call
            lastImsEvidence = ImsEvidence(
                registration = registration.takeIf { it.isNotBlank() && it != "unknown" },
                inferred = inferred,
                source = source,
                call = call,
                why = value.optString("why"),
            )
            overlayImsCall = call ?: overlayImsCall
            publishCapability()
            if (isStateChange) queueSignaling(pending, DiagRecord(nextId++, now, value), signalingQueueDiagnostics)
        }

        private suspend fun receiveQmdl(value: JSONObject) {
            if (qmdlCommand == null) return
            val current = qmdlState.value
            if (current.recovering) return
            val expectedSession = recordingSession.sessionId
            if (expectedSession != null && value.optString("session_id") != expectedSession) return
            val state = value.optString("state")
            qmdlState.value = current.copy(
                packets = value.optLong("packets"), bytes = value.optLong("bytes"),
                phase = when {
                    current.phase == QmdlPhase.Stopping || state == "stopping" -> QmdlPhase.Stopping
                    state == "starting" -> QmdlPhase.Starting
                    else -> QmdlPhase.Recording
                },
                errorCode = value.optInt("rc").takeIf { it != 0 },
                sessionId = expectedSession,
                fileOpen = value.optBoolean("file_open"),
                persistedBytes = value.optLong("persisted_bytes"),
                maskDone = value.optBoolean("mask_done"),
                maskAccepted = value.optInt("mask_accepted"),
                maskRejected = value.optInt("mask_rejected"),
                currentSegment = value.optInt("segment"),
                droppedRecords = value.optLong("dropped_records", current.droppedRecords),
            )
            val packetBucket = value.optLong("packets") / 1_000
            val previousPacketBucket = current.packets / 1_000
            if (current.phase != qmdlState.value.phase || value.optBoolean("file_open") != current.fileOpen ||
                value.optBoolean("mask_done") != current.maskDone || packetBucket > previousPacketBucket ||
                value.optInt("rc") != 0) {
                recordRecordingStage("collector_${state}", command = qmdlCommand)
            }
            val result = when (value.optString("state")) {
                "stopped" -> QmdlResult.Saved
                "limit" -> QmdlResult.Limited
                "error" -> QmdlResult.Error
                else -> null
            }
            if ((state == "recording" && value.optBoolean("file_open") &&
                    (qmdlCommand == 'Q' || qmdlCommand == 'D')) || result != null) qmdlDeadline = null
            if (result != null) {
                checkpointFrames("recording_end")
                qmdlCommand = null
                withContext(NonCancellable) { finishQmdl(result) }
            }
        }

        private fun publishSccSinrDiagnostics(sim: Int, carriers: List<NrCarrier>, now: Long) {
            val rows = carriers.filter { it.index() > 0 }.associateBy { it.index() }
            val previousSim = previousSinrSim
            fun visibility(row: NrCarrier?): String = when {
                row == null -> "absent"
                row.lastObservation() -> "retained"
                row.signal().sinr() == null -> "missing"
                else -> "available"
            }
            fun record(sub: Int, cc: Int, old: NrCarrier?, row: NrCarrier?, override: String? = null) {
                val before = visibility(old)
                val after = visibility(row)
                if (before == after && old?.identity() == row?.identity()) return
                val entry = nrCarriersBySim[sub]?.sinrDiagnostic(cc, row, now) ?: JSONObject()
                if (override != null) entry.put("reason", override)
                val identity = (row ?: old)?.identity()
                recordNrCaObservation(entry.put("type", "root_scc_sinr_transition")
                    .put("t", System.currentTimeMillis()).put("elapsed_ms", now)
                    .put("collector_run", run.optLong("id")).put("clock_id", SurveyTaskStore.CLOCK_ID)
                    .put("sim", sub).put("cc", cc).put("from", before).put("to", after)
                    .put("pci", identity?.pci()).put("ssb_arfcn", identity?.arfcn()))
            }
            if (previousSim != null && previousSim != sim) {
                previousSinrRows.forEach { (cc, old) -> record(previousSim, cc, old, null, "display_subscription_changed") }
            }
            val previous = if (previousSim == sim) previousSinrRows else emptyMap()
            for (cc in previous.keys + rows.keys) {
                val reason = if (status != RootDiagStatus.Running) "collector_not_running" else null
                record(sim, cc, previous[cc], rows[cc], reason)
            }
            previousSinrRows = rows
            previousSinrSim = sim
        }

        /** #130: which B825 versions reach the CA table, and the carrier list each one carried (no identifiers beyond PCI/ARFCN/band). */
        private fun noteNrConfig(value: JSONObject, now: Long) {
            val cells = JSONArray()
            value.optJSONArray("cells")?.let { rows ->
                for (i in 0 until rows.length()) {
                    val row = rows.optJSONObject(i) ?: continue
                    cells.put(JSONObject().put("cc", row.optInt("cc")).put("pci", row.optInt("pci"))
                        .put("ssb_arfcn", row.optInt("ssb_arfcn")).put("band", row.optInt("band"))
                        .put("bw_mhz", row.optInt("bw_mhz")))
                }
            }
            val version = value.optString("ver")
            val tentative = value.optInt("tentative", -1)
            val shown = nrCarriers.snapshot(now).count { !it.lastObservation() }
            val signature = "$currentRecordSim:$version:$tentative:${value.optString("state")}:$cells:$shown"
            if (signature == previousNrConfig && now - previousNrConfigAt < 5_000) return
            recordNrCaObservation(JSONObject().put("type", "root_b825_config")
                .put("t", value.optLong("t")).put("elapsed_ms", now).put("ver", version)
                .put("tentative", tentative).put("state", value.optString("state"))
                .put("collector_run", run.optLong("id")).put("task_id", value.opt("task_id"))
                .put("clock_id", SurveyTaskStore.CLOCK_ID).put("cells", cells).put("live_rows", shown))
            previousNrConfig = signature
            previousNrConfigAt = now
        }

        private fun receiveCaState(value: JSONObject, now: Long) {
            val result = nrCarriers.acceptCaState(value, now)
            val cc = value.optJSONArray("cc")
            val states = JSONArray()
            if (cc != null) for (i in 0 until cc.length()) {
                val row = cc.optJSONObject(i) ?: continue
                states.put(JSONObject().put("cc", row.optInt("cc"))
                    .put("dl", row.optInt("dl")).put("ul", row.optInt("ul")))
            }
            val version = value.optString("ver")
            val signature = "$currentRecordSim:$version:$result:$states"
            if (signature != previousCaPacket || now - previousCaPacketAt >= 5_000) {
                recordNrCaObservation(JSONObject().put("type", "root_b9a7_state")
                    .put("t", value.optLong("t")).put("elapsed_ms", now).put("ver", version)
                    .put("collector_run", run.optLong("id")).put("task_id", value.opt("task_id"))
                    .put("clock_id", SurveyTaskStore.CLOCK_ID).put("result", result).put("cc", states))
                previousCaPacket = signature
                previousCaPacketAt = now
            }
        }

        private suspend fun receiveRadioRecord(
            value: JSONObject,
            rat: String,
            now: Long,
            task: SurveyTask?,
            tasks: SurveyTaskStore?,
            rawPdu: RawPdu? = null,
            rawText: String? = null,
        ) {
            nrCarriers.accept(value, now)
            if (value.optString("type") == "nr_cfg") noteNrConfig(value, now)
            val record = DiagRecord(nextId++, now, value, rawPdu = rawPdu, rawText = rawText)
            when (record.type) {
                "nas_release", "nas_reject", "nas_pdu", "nas_qos", "nas_mm" -> receiveNas(record, rat)
                in configurationTypes -> lastConfiguration[simKey(record.type)] = record
                "cell_change" -> {
                    removeMeasurements("schedule_sample:$rat:")
                    if (rat == "NR") {
                        removeMeasurements("nr_rach:")
                        removeMeasurements("nr_ssb_rx:")
                    } else {
                        removeMeasurements("lte_rach:")
                    }
                }
                "nr_rach" -> if (record.source == "0xB88A" && value.has("ta") &&
                    value.optInt("pci", -1) in 0..1007 && value.optInt("arfcn", -1) in 1..3_279_165) {
                    storeMeasurement("nr_rach:serving", record)
                }
                "lte_rach" -> if (record.source == "0xB168" && value.has("ta") &&
                    value.optInt("pci", -1) in 0..503 && value.optInt("arfcn", -1) in 0..262_143) {
                    storeMeasurement("lte_rach:serving", record)
                }
                "lte_cell", "lte_mib" -> receiveLteCell(record)
                /* 0xB96D v3.5 names cells the modem will measure. Only identity
                   is decoded, so it is kept apart from the measured-neighbour
                   table and never enters a signal-level average. */
                "nr_meas_candidate" -> {
                    val arfcn = value.optInt("arfcn", -1)
                    val pci = value.optInt("pci", -1)
                    if (arfcn in 1..3_279_165 && pci in 0..1007) {
                        storeMeasurement("nr_meas_candidate:$arfcn:$pci", record)
                    }
                }
                in signalTypes -> receiveMeasurement(record, rat)
                "nr_neighbor_sinr" -> receiveNrNeighborSinr(record)
                "rrc" -> if ((rat == "NR" || rat == "LTE") && !record.isEstimated()) receiveRrc(record, rat)
            }
            if (record.type in signalingTypes) queueSignaling(pending, record, signalingQueueDiagnostics)
            if (record.type in processObservationTypes) {
                for (event in processLedger.accept(value, record.id, now)) {
                    if (contextEpoch != value.optLong("subscription_epoch")) break
                    val json = tagSim(event.toJson())
                        .put("task_id", value.opt("task_id"))
                        .put("received_time_ms", value.optLong("received_time_ms"))
                        .put("received_elapsed_ms", now)
                        .put("clock_id", SurveyTaskStore.CLOCK_ID)
                        .put("collector_run", value.opt("collector_run"))
                        .put("timeline_event", true)
                        .put("t", value.optLong("t"))
                    recordDiagnostic(json)
                    queueSignaling(pending, DiagRecord(nextId++, now, json), signalingQueueDiagnostics)
                    if (task != null) {
                        val linked = "family=${event.family} · phase=${event.phase} · evidence=${event.evidence}" +
                            " · non_claim=${event.nonClaim} · message_ids=${event.messageIds.joinToString(",")}"
                        try {
                            withContext(Dispatchers.IO) {
                                tasks?.append(SurveyEvent(
                                    java.util.UUID.randomUUID().toString(), task.id,
                                    value.optLong("received_time_ms").takeIf { it > 0 } ?: System.currentTimeMillis(),
                                    now, SurveyTaskStore.CLOCK_ID, "root_diag", "process_event",
                                    event.titleZh, linked, rat = event.rat.takeIf { it == "NR" || it == "LTE" },
                                    sourceTimeMs = value.optLong("t").takeIf { it > 0 },
                                    timeBasis = "received",
                                ))
                            }
                        } catch (error: android.database.SQLException) {
                            timber.log.Timber.w(error, "Could not save process event")
                        }
                    }
                }
            }
            emitThresholdTransitions(
                feedThresholdMonitor(value, record.type, now),
                task, tasks, value, now,
            )
        }

        private fun receiveNas(record: DiagRecord, rat: String) {
            val value = record.data
            val scope = "$rat:${value.diagSim()}"
            when (record.type) {
                "nas_release" -> {
                    val session = value.optString("psi", value.optString("ebi"))
                    lastConfiguration.remove("nas_pdu:$scope:$session")
                    lastConfiguration.remove("nas_qos:$scope:$session")
                    if (rat == "LTE") {
                        lastConfiguration.values.removeAll { previous ->
                            previous.type == "nas_qos" && previous.data.optString("rat") == "LTE" &&
                                previous.data.diagSim() == value.diagSim() &&
                                previous.data.optString("linked_ebi") == session
                        }
                    }
                }
                /* A rejected establishment leaves no session, so the stored
                   session picture must not outlive it. A rejected modification
                   keeps the session that is already up. */
                "nas_reject" -> {
                    val reject = value.optString("reject")
                    val session = value.optString("psi", value.optString("ebi"))
                    if (reject == "establishment" || reject == "default_bearer") {
                        lastConfiguration.remove("nas_pdu:$scope:$session")
                        lastConfiguration.remove("nas_qos:$scope:$session")
                    } else if (reject == "dedicated_bearer") {
                        lastConfiguration.remove("nas_qos:$scope:$session")
                    }
                    if (rat == "LTE" && (reject == "default_bearer" || reject == "establishment")) {
                        lastConfiguration.values.removeAll { previous ->
                            previous.type == "nas_qos" && previous.data.optString("rat") == "LTE" &&
                                previous.data.diagSim() == value.diagSim() &&
                                previous.data.optString("linked_ebi") == session
                        }
                    }
                }
                "nas_pdu", "nas_qos" -> {
                    val session = value.optString("psi", value.optString("ebi"))
                    val key = "${record.type}:$scope:$session"
                    val previous = lastConfiguration[key]
                    val modified = value.optBoolean("modified")
                    if (record.type == "nas_pdu" && modified && previous != null) {
                        val updated = JSONObject(value.toString())
                        if (updated.optString("dnn").isBlank() && previous.data.optString("dnn").isNotBlank()) {
                            updated.put("dnn", previous.data.optString("dnn"))
                            updated.put("ims", previous.data.optInt("ims"))
                        }
                        lastConfiguration[key] = record.copy(data = updated)
                    } else {
                        if (record.type == "nas_pdu" && !modified) lastConfiguration.remove("nas_qos:$scope:$session")
                        lastConfiguration[key] = record
                    }
                }
                "nas_mm" -> {
                    if (value.optString("state") == "Deregistered") {
                        lastConfiguration.values.removeAll { previous ->
                            (previous.type == "nas_pdu" || previous.type == "nas_qos") &&
                                previous.data.diagSim() == value.diagSim() &&
                                previous.data.optString("rat") == rat
                        }
                    }
                    /*
                    if (record.type == "rrc" && (rat == "NR" || rat == "LTE") && !record.isEstimated()) {
                        val sinr = value.optInt("pcell_sinr_index", -1)
                        if (rat == "LTE" && sinr in 1..126) {
                            val reading = JSONObject().put("type", "lte_rrc_sinr")
                                .put("pci", value.optInt("pci", -1)).put("arfcn", value.optInt("arfcn", -1))
                                .put("sinr_index", sinr).put("t", record.time)
                            storeMeasurement("lte_rrc_sinr", record.copy(data = reading))
                        }
                        val config = measurementConfigs.getOrPut(rat) { RrcMeasurementConfig() }
                        val message = value.optString("display_msg").ifBlank { value.optString("msg") }
                        if (message in measurementContextReset && !value.optBoolean("rrc_suspended")) {
                            config.clear()
                            lastConfiguration.remove("plmn_selection:$rat")
                            if (rat == "LTE") {
                                metrics.remove("lte_rrc_sinr")
                                cached.remove("lte_rrc_sinr")
                            }
                            removeMeasurements("rrc_meas:$rat:")
                        }
                        val pci = value.optInt("pci", -1)
                        val arfcn = value.optInt("arfcn", -1)
                        val rrcState = when (message) {
                            "rrcSetupComplete", "rrcResumeComplete", "rrcReestablishmentComplete",
                            "rrcReconfigurationComplete", "rrcConnectionSetupComplete", "rrcConnectionResumeComplete",
                            "rrcConnectionReestablishmentComplete", "rrcConnectionReconfigurationComplete" -> "Connected"
                            "measurementReport" -> if (!value.optBoolean("decode_incomplete", true)) "Connected" else null
                            "rrcRelease", "rrcConnectionRelease" -> when {
                                value.optBoolean("rrc_suspended") -> if (rat == "NR") "Inactive" else "Suspended"
                                !value.optBoolean("decode_incomplete", true) -> "Idle"
                                else -> null
                            }
                            else -> null
                        }
                        if (rrcState != null && pci in 0..(if (rat == "NR") 1007 else 503) &&
                            arfcn in (if (rat == "NR") 1..3_279_165 else 0..262_143)) {
                            val reading = JSONObject().put("type", "rrc_state").put("rat", rat)
                                .put("state", rrcState).put("pci", pci).put("arfcn", arfcn).put("t", record.time)
                            storeMeasurement("rrc_state:$rat", record.copy(data = reading))
                        }
                        val broadcastPlmns = value.optJSONArray("broadcast_plmns")
                        val selectedPlmnIndex = value.optInt("selected_plmn_index", -1)
                        if ((broadcastPlmns != null || selectedPlmnIndex in 1..12) && pci in 0..(if (rat == "NR") 1007 else 503) &&
                            arfcn in (if (rat == "NR") 1..3_279_165 else 0..262_143)) {
                            val selectionKey = "plmn_selection:$rat"
                            val identity = JSONObject().put("rat", rat).put("pci", pci).put("arfcn", arfcn)
                            broadcastPlmns?.let { list ->
                                val key = "plmn_broadcast:$rat:$pci:$arfcn"
                                val previous = lastConfiguration.remove(key)?.data?.optJSONArray("plmns")
                                if (previous != null && previous.toString() != list.toString()) {
                                    val selection = lastConfiguration[selectionKey]?.data
                                    if (selection?.optInt("pci", -1) == pci && selection.optInt("arfcn", -1) == arfcn)
                                        lastConfiguration.remove(selectionKey)
                                }
                                val data = JSONObject(identity.toString()).put("type", "plmn_broadcast").put("plmns", list)
                                lastConfiguration[key] = record.copy(data = data)
                                val keys = lastConfiguration.keys.filter { it.startsWith("plmn_broadcast:$rat:") }
                                if (keys.size > MAX_BROADCAST_CELLS) lastConfiguration.remove(keys.first())
                            }
                            if (selectedPlmnIndex in 1..12) {
                                val data = identity.put("type", "plmn_selection").put("index", selectedPlmnIndex)
                                lastConfiguration[selectionKey] = record.copy(data = data)
                            }
                        }
                        value.optJSONObject("meas_config")?.let { update ->
                            config.update(update).forEach { id ->
                                removeMeasurements("rrc_meas:$rat:$id:")
                            }
                        }
                        val results = value.optJSONObject("measResults")
                        val measurementId = results?.optInt("measId", -1)
                        if (results != null && measurementId != null && measurementId in 1..64) {
                            val key = "rrc_meas:$rat:$measurementId:"
                            fun storeNeighborSinr(neighborRat: String, measurement: RrcNeighborSinr) {
                                val reference = measurement.reference?.label
                                val servingPci = value.optInt("pci", -1)
                                val servingChannel = value.optInt("arfcn", -1)
                                val sample = JSONObject().put("type", "rrc_neighbor_sinr").put("src", "RRC")
                                    .put("rat", neighborRat).put("arfcn", measurement.channel).put("pci", measurement.pci)
                                    .put("serving_rat", rat).put("serving_pci", servingPci).put("serving_arfcn", servingChannel)
                                    .put("reference", reference).put("sinr_index", measurement.index)
                                    .put("beam", measurement.beam).put("t", record.time)
                                // Once resolved, the sample belongs to this cell pair. Reusing a measId
                                // for a different object does not change the frequency of this reading.
                                val sampleKey = "rrc_meas:$rat:sinr:$servingChannel:$servingPci:" +
                                    "$neighborRat:$reference:${measurement.channel}:${measurement.pci}"
                                storeMeasurement(sampleKey, record.copy(data = sample))
                            }
                            if (rat == "NR") {
                                results.nrServingObjectNeighborSinr(value.optInt("pci", -1), value.optInt("arfcn", -1))
                                    ?.let { storeNeighborSinr("NR", it) }
                            }
                            val carrier = config.carrierFor(measurementId)
                            if (carrier != null) {
                                val reading = JSONObject()
                                    .put("type", "rrc_neighbor").put("rat", rat)
                                    .put("measResults", results)
                                    .put("measurement_carrier", carrier).put("t", record.time)
                                storeMeasurement("${key}latest", record.copy(data = reading))
                                val neighborRat = carrier.optString("rat")
                                for (measurement in results.rrcNeighborSinr(carrier)) {
                                    storeNeighborSinr(neighborRat, measurement)
                                }
                            }
                        }
                    }
                    if (record.type == "rrc" && rat == "NR" && !record.isEstimated()) {
                        value.optJSONObject("frequency_config")?.let { config ->
                            val targetPci = config.optInt("pci", -1)
                            val targetArfcn = config.optInt("arfcn", -1)
                            if (targetPci in 0..1007 && targetArfcn in 1..3_279_165) {
                                val type = "nr_frequency_config"
                                storeCellConfiguration("$type:$targetPci:$targetArfcn", record,
                                    JSONObject(config.toString()).put("type", type))
                            }
                        }
                        val pci = value.optInt("pci", -1)
                        val arfcn = value.optInt("arfcn", -1)
                        if (pci in 0..1007 && arfcn in 1..3_279_165) {
                            for ((field, type) in nrBroadcastTypes) {
                                val config = value.optJSONObject(field) ?: continue
                                val key = "$type:$pci:$arfcn"
                                val data = JSONObject(config.toString())
                                    .put("type", type).put("pci", pci).put("arfcn", arfcn)
                                storeCellConfiguration(key, record, data)
                            }
                        }
                    }
                    if (record.type == "rrc" && (rat == "LTE" || rat == "NR") && !record.isEstimated()) {
                        val access = value.optJSONObject("access_config")
                        val pci = value.optInt("pci", -1)
                        val arfcn = value.optInt("arfcn", -1)
                        val validCell = if (rat == "NR") pci in 0..1007 && arfcn in 1..3_279_165
                            else pci in 0..503 && arfcn in 0..262_143
                        val tdd = value.optJSONObject("lte_tdd_config")
                        if (rat == "LTE" && validCell && tdd != null) {
                            val type = "lte_tdd_config"
                            storeCellConfiguration("$type:$pci:$arfcn", record,
                                JSONObject(tdd.toString()).put("type", type).put("pci", pci).put("arfcn", arfcn))
                        }
                        if (access != null && validCell) {
                            val type = if (rat == "NR") "nr_access_config" else "lte_access_config"
                            val key = "$type:$pci:$arfcn"
                            // LTE broadcasts these parameters in separate SIBs.
                            val data = JSONObject(lastConfiguration[key]?.data?.toString() ?: "{}")
                            for (field in access.keys()) data.put(field, access.get(field))
                            storeCellConfiguration(key, record, data.put("type", type).put("pci", pci).put("arfcn", arfcn))
                        }
                    }
                    if (record.type in signalingTypes) {
                        queueSignaling(pending, record, signalingQueueDiagnostics)
                    }
                    if (record.type in processObservationTypes) {
                        for (event in processLedger.accept(value, record.id, now)) {
                            val json = event.toJson()
                                .put("task_id", value.opt("task_id"))
                                .put("received_time_ms", value.optLong("received_time_ms"))
                                .put("received_elapsed_ms", now)
                                .put("clock_id", SurveyTaskStore.CLOCK_ID)
                                .put("collector_run", value.opt("collector_run"))
                                .put("timeline_event", true)
                                .put("t", value.optLong("t"))
                            recordDiagnostic(json)
                            queueSignaling(pending, DiagRecord(nextId++, now, json), signalingQueueDiagnostics)
                            if (task != null) {
                                val linked = "family=${event.family} · phase=${event.phase} · evidence=${event.evidence}" +
                                    " · non_claim=${event.nonClaim} · message_ids=${event.messageIds.joinToString(",")}"
                                try {
                                    withContext(Dispatchers.IO) {
                                        tasks?.append(SurveyEvent(
                                            java.util.UUID.randomUUID().toString(), task.id,
                                            value.optLong("received_time_ms").takeIf { it > 0 }
                                                ?: System.currentTimeMillis(),
                                            now, SurveyTaskStore.CLOCK_ID, "root_diag", "process_event",
                                            event.titleZh, linked,
                                            rat = event.rat.takeIf { it == "NR" || it == "LTE" },
                                            sourceTimeMs = value.optLong("t").takeIf { it > 0 },
                                            timeBasis = "received",
                                        ))
                                    }
                                } catch (error: android.database.SQLException) {
                                    timber.log.Timber.w(error, "Could not save process event")
                                }
                            }
                        }
                    }
                    */
                    lastConfiguration["nas_mm:$scope"] = record
                }
            }
        }

        private fun receiveLteCell(record: DiagRecord) {
            val value = record.data
            val pci = value.optInt("pci", -1)
            val earfcn = value.optInt("earfcn", -1)
            if (pci !in 0..503 || earfcn !in 0..262_143) return
            val key = "${record.type}:$earfcn:$pci"
            val previous = lastConfiguration[simKey(key)]?.data
            val cid = value.optLong("cid")
            val sameCell = cid <= 0 || (previous?.optLong("cid") ?: 0L) <= 0 || previous?.optLong("cid") == cid
            val config = JSONObject(if (sameCell) previous?.toString() ?: "{}" else "{}")
            for (field in value.keys()) config.put(field, value.get(field))
            storeCellConfiguration(key, record, config)
        }

        private fun receiveMeasurement(record: DiagRecord, rat: String) {
            val value = record.data
            val channel = when (record.type) {
                "serving" -> rat
                "lte_meas" -> "${value.optString("src")}:${value.optInt("earfcn", -1)}:" +
                    "${value.optInt("pci", -1)}:${value.optInt("cc", -1)}"
                "nr_meas" -> "${value.optInt("arfcn", -1)}:${value.optInt("layer", -1)}"
                "nr_snr" -> nrSinrMeasurementKey(value, record.source)
                "layer_throughput" -> "$rat:${value.optString("layer")}:${value.optString("dir")}"
                "lte_phr", "lte_bsr" -> "${value.optInt("pci", -1)}:${value.optInt("arfcn", -1)}"
                "lte_ca", "lte_rank" -> "${value.optInt("pci", -1)}:${value.optInt("earfcn", -1)}"
                else -> ""
            }
            storeMeasurement("${record.type}:$channel", record)
            if (record.type == "nr_snr") storeNrRxMeasurements(record)
            if (record.type in schedulingTypes) storeSchedulingSamples(record)
            if (record.type == "nr_ul_sched" && value.has("mac_new_tb_mbps")) {
                val sample = JSONObject(value.toString()).put("type", "nr_mac_ul_window")
                storeMeasurement("nr_mac_ul_window", record.copy(data = sample))
            }
            if (record.type == "nr_cfg" && !record.isEstimated()) storeNrCarrierConfig(record)
        }

        private fun storeNrRxMeasurements(record: DiagRecord) {
            val value = record.data
            if (record.isEstimated() || value.optString("rs") != "SSB" || value.optInt("carrier", -1) != 0) return
            val pci = value.optInt("pci", -1)
            val arfcn = value.optInt("arfcn", -1)
            if (pci !in 0..1007 || arfcn !in 1..3_279_165) return
            for (rx in 0..3) {
                val sinr = value.optDouble("sinr_rx$rx")
                if (sinr !in -23.0..40.0) continue
                val measurement = JSONObject().put("type", "nr_ssb_rx")
                    .put("src", record.source).put("t", record.time)
                    .put("pci", pci).put("arfcn", arfcn).put("rx", rx).put("sinr", sinr)
                storeMeasurement("nr_ssb_rx:$pci:$arfcn:${record.source}:$rx", record.copy(data = measurement))
            }
        }

        private fun storeNrCarrierConfig(record: DiagRecord) {
            val cells = record.data.optJSONArray("cells") ?: return
            for (i in 0 until cells.length()) {
                val cell = cells.optJSONObject(i) ?: continue
                val pci = cell.optInt("pci", -1)
                val arfcn = cell.optInt("ssb_arfcn", -1)
                if (pci !in 0..1007 || arfcn !in 1..3_279_165) continue
                val type = "nr_carrier_config"
                storeCellConfiguration("$type:$pci:$arfcn", record,
                    JSONObject(cell.toString()).put("type", type).put("arfcn", arfcn))
            }
        }

        private fun receiveNrNeighborSinr(record: DiagRecord) {
            val value = record.data
            val channel = value.optInt("arfcn", -1)
            if (channel !in 1..3_279_165) return
            val cells = value.optJSONArray("cells") ?: return
            for (entry in 0 until cells.length()) {
                val cell = cells.optJSONObject(entry) ?: continue
                val pci = cell.optInt("pci", -1)
                val sinr = cell.optDouble("sinr")
                if (pci !in 0..1007 || sinr !in -23.0..40.0) continue
                val key = "nr_neighbor_sinr:$channel:$pci"
                val previous = metrics[simKey(key)]
                if (previous?.id == record.id && previous.data.optDouble("sinr") >= sinr) continue
                val reading = JSONObject().put("type", "nr_neighbor_sinr").put("src", "B96A")
                    .put("arfcn", channel).put("pci", pci).put("ssb", cell.optInt("ssb"))
                    .put("sinr", sinr).put("t", record.time)
                storeMeasurement(key, record.copy(data = reading))
            }
        }

        private fun receiveRrc(record: DiagRecord, rat: String) {
            val value = record.data
            val pci = value.optInt("pci", -1)
            val arfcn = value.optInt("arfcn", -1)
            val sinr = value.optInt("pcell_sinr_index", -1)
            if (rat == "LTE" && sinr in 1..126) {
                val reading = JSONObject().put("type", "lte_rrc_sinr").put("pci", pci).put("arfcn", arfcn)
                    .put("sinr_index", sinr).put("t", record.time)
                storeMeasurement("lte_rrc_sinr", record.copy(data = reading))
            }
            val config = measurementConfigs.getOrPut(simKey(rat)) { RrcMeasurementConfig() }
            val message = value.optString("display_msg").ifBlank { value.optString("msg") }
            if (message in measurementContextReset && !value.optBoolean("rrc_suspended")) {
                config.clear()
                lastConfiguration.remove(simKey("plmn_selection:$rat"))
                if (rat == "LTE") {
                    metrics.remove(simKey("lte_rrc_sinr"))
                    cached.remove(simKey("lte_rrc_sinr"))
                }
                removeMeasurements("rrc_meas:$rat:")
            }
            val validCell = if (rat == "NR") pci in 0..1007 && arfcn in 1..3_279_165
                else pci in 0..503 && arfcn in 0..262_143
            if (validCell) {
                storeRrcState(record, rat, message, pci, arfcn)
                storeRrcPlmns(record, rat, pci, arfcn)
            }
            value.optJSONObject("meas_config")?.let { update ->
                config.update(update).forEach { id -> removeMeasurements("rrc_meas:$rat:$id:") }
            }
            storeRrcMeasurements(record, config, rat, pci, arfcn)
            if (rat == "NR") storeNrFrequencyConfig(record)
            if (validCell) storeRrcCellConfig(record, rat, pci, arfcn)
        }

        private fun storeRrcState(record: DiagRecord, rat: String, message: String, pci: Int, arfcn: Int) {
            val value = record.data
            val rrcState = when (message) {
                "rrcSetupComplete", "rrcResumeComplete", "rrcReestablishmentComplete",
                "rrcReconfigurationComplete", "rrcConnectionSetupComplete", "rrcConnectionResumeComplete",
                "rrcConnectionReestablishmentComplete", "rrcConnectionReconfigurationComplete" -> "Connected"
                "measurementReport" -> if (!value.optBoolean("decode_incomplete", true)) "Connected" else null
                "rrcRelease", "rrcConnectionRelease" -> when {
                    value.optBoolean("rrc_suspended") -> if (rat == "NR") "Inactive" else "Suspended"
                    !value.optBoolean("decode_incomplete", true) -> "Idle"
                    else -> null
                }
                else -> null
            } ?: return
            val reading = JSONObject().put("type", "rrc_state").put("rat", rat)
                .put("state", rrcState).put("pci", pci).put("arfcn", arfcn).put("t", record.time)
            storeMeasurement("rrc_state:$rat", record.copy(data = reading))
        }

        private fun storeRrcPlmns(record: DiagRecord, rat: String, pci: Int, arfcn: Int) {
            val value = record.data
            val broadcastPlmns = value.optJSONArray("broadcast_plmns")
            val selectedPlmnIndex = value.optInt("selected_plmn_index", -1)
            if (broadcastPlmns == null && selectedPlmnIndex !in 1..12) return
            val selectionKey = simKey("plmn_selection:$rat")
            val identity = tagSim(JSONObject().put("rat", rat).put("pci", pci).put("arfcn", arfcn))
            if (broadcastPlmns != null) {
                val key = simKey("plmn_broadcast:$rat:$pci:$arfcn")
                val previous = lastConfiguration.remove(key)?.data?.optJSONArray("plmns")
                if (previous != null && previous.toString() != broadcastPlmns.toString()) {
                    val selection = lastConfiguration[selectionKey]?.data
                    if (selection?.optInt("pci", -1) == pci && selection.optInt("arfcn", -1) == arfcn) {
                        lastConfiguration.remove(selectionKey)
                    }
                }
                val data = JSONObject(identity.toString()).put("type", "plmn_broadcast").put("plmns", broadcastPlmns)
                lastConfiguration[key] = record.copy(data = data)
                val keys = lastConfiguration.entries.filter {
                    it.key.startsWith("plmn_broadcast:$rat:") && it.value.data.diagSim() == currentRecordSim
                }.map { it.key }
                if (keys.size > MAX_BROADCAST_CELLS) lastConfiguration.remove(keys.first())
            }
            if (selectedPlmnIndex in 1..12) {
                val data = identity.put("type", "plmn_selection").put("index", selectedPlmnIndex)
                lastConfiguration[selectionKey] = record.copy(data = data)
            }
        }

        private fun storeRrcMeasurements(record: DiagRecord, config: RrcMeasurementConfig, rat: String, pci: Int, arfcn: Int) {
            val results = record.data.optJSONObject("measResults") ?: return
            val measurementId = results.optInt("measId", -1)
            if (measurementId !in 1..64) return
            if (rat == "NR") {
                results.nrServingObjectNeighborSinr(pci, arfcn)?.let {
                    storeRrcNeighborSinr(record, rat, pci, arfcn, "NR", it)
                }
            }
            val carrier = config.carrierFor(measurementId) ?: return
            val reading = JSONObject().put("type", "rrc_neighbor").put("rat", rat)
                .put("measResults", results).put("measurement_carrier", carrier).put("t", record.time)
            storeMeasurement("rrc_meas:$rat:$measurementId:latest", record.copy(data = reading))
            val neighborRat = carrier.optString("rat")
            for (measurement in results.rrcNeighborSinr(carrier)) {
                storeRrcNeighborSinr(record, rat, pci, arfcn, neighborRat, measurement)
            }
        }

        private fun storeRrcNeighborSinr(
            record: DiagRecord,
            rat: String,
            servingPci: Int,
            servingChannel: Int,
            neighborRat: String,
            measurement: RrcNeighborSinr,
        ) {
            val reference = measurement.reference?.label
            val sample = JSONObject().put("type", "rrc_neighbor_sinr").put("src", "RRC")
                .put("rat", neighborRat).put("arfcn", measurement.channel).put("pci", measurement.pci)
                .put("serving_rat", rat).put("serving_pci", servingPci).put("serving_arfcn", servingChannel)
                .put("reference", reference).put("sinr_index", measurement.index)
                .put("beam", measurement.beam).put("t", record.time)
            // Once resolved, the sample belongs to this cell pair, even if its measId is reused.
            val key = "rrc_meas:$rat:sinr:$servingChannel:$servingPci:" +
                "$neighborRat:$reference:${measurement.channel}:${measurement.pci}"
            storeMeasurement(key, record.copy(data = sample))
        }

        private fun storeNrFrequencyConfig(record: DiagRecord) {
            val config = record.data.optJSONObject("frequency_config") ?: return
            val targetPci = config.optInt("pci", -1)
            val targetArfcn = config.optInt("arfcn", -1)
            if (targetPci !in 0..1007 || targetArfcn !in 1..3_279_165) return
            val type = "nr_frequency_config"
            storeCellConfiguration("$type:$targetPci:$targetArfcn", record,
                JSONObject(config.toString()).put("type", type))
        }

        private fun storeRrcCellConfig(record: DiagRecord, rat: String, pci: Int, arfcn: Int) {
            val value = record.data
            if (rat == "NR") {
                for ((field, type) in nrBroadcastTypes) {
                    val config = value.optJSONObject(field) ?: continue
                    val data = JSONObject(config.toString()).put("type", type).put("pci", pci).put("arfcn", arfcn)
                    storeCellConfiguration("$type:$pci:$arfcn", record, data)
                }
            } else {
                val tdd = value.optJSONObject("lte_tdd_config")
                if (tdd != null) {
                    val type = "lte_tdd_config"
                    storeCellConfiguration("$type:$pci:$arfcn", record,
                        JSONObject(tdd.toString()).put("type", type).put("pci", pci).put("arfcn", arfcn))
                }
            }
            val access = value.optJSONObject("access_config") ?: return
            val type = if (rat == "NR") "nr_access_config" else "lte_access_config"
            val key = "$type:$pci:$arfcn"
            // LTE broadcasts these parameters in separate SIBs.
            val data = JSONObject(lastConfiguration[simKey(key)]?.data?.toString() ?: "{}")
            for (field in access.keys()) data.put(field, access.get(field))
            storeCellConfiguration(key, record, data.put("type", type).put("pci", pci).put("arfcn", arfcn))
        }

        suspend fun collect() {
            try {
                exitReason = startAndPoll()
            } catch (error: IOException) {
                exitReason = "io_error"
                status = when {
                    stopRequest != null -> RootDiagStatus.Stopped
                    process == null -> RootDiagStatus.Unavailable
                    else -> RootDiagStatus.Unsupported
                }
                timber.log.Timber.w(error, "DIAG collector I/O failed")
            } catch (cancelled: CancellationException) {
                exitReason = "scope_cancelled"
                status = RootDiagStatus.Stopped
                throw cancelled
            } finally {
                closing = true
                try {
                    publish(SystemClock.elapsedRealtime())
                } finally {
                    // Only shutdown is non-cancellable, so the scope can still cancel listening.
                    withContext(NonCancellable) { closeRun() }
                }
            }
        }

        private suspend fun startAndPoll(): String {
            if (lingeringProcess != null) {
                // start() lets us get here only after that process has exited.
                lingeringProcess = null
                lingeringSession = null
                finishInterruptedQmdl()
            }
            stopRequest?.let {
                status = RootDiagStatus.Stopped
                return it.trace
            }
            if (launchCollector == null && !withContext(captureIo) { helper.isFile }) {
                status = RootDiagStatus.Unsupported
                return "missing_helper"
            }
            stopRequest?.let {
                status = RootDiagStatus.Stopped
                return it.trace
            }
            /*
            val stream = running.inputStream
            do {
                when {
                    status == RootDiagStatus.Running && qmdlState.value.phase == QmdlPhase.Idle && qmdlCommand == null -> {
                        val resume = resumeRecordingTask
                        if (resume != null) {
                            resumeRecordingTask = null
                            if (resume == activeTask?.id && !pausedByUser) {
                                recordingFormat = resumeRecordingFormat
                                requestQmdlStart(manual = true)
                            } else requestQmdlStart(manual = false)
                        } else requestQmdlStart(manual = false)
                    }
                    status == RootDiagStatus.Running && qmdlState.value.phase == QmdlPhase.Starting && qmdlCommand == null -> {
                        val taskId = qmdlTaskId
                        val format = recordingFormat
                        val prepared = taskId != null && taskId == eligibleQmdlTask() &&
                            withContext(Dispatchers.IO) {
                                runCatching { recordingSession.start(taskId, format) }.onSuccess {
                                    runCatching { locationRecording.onSessionStarted(taskId) }.onFailure {
                                        timber.log.Timber.w(it, "Could not open location sidecar")
                                    }
                                }.onFailure {
                                    timber.log.Timber.w(it, "Could not prepare recording file")
                                }.isSuccess
                            }
                        if (prepared && taskId == eligibleQmdlTask() && qmdlState.value.phase == QmdlPhase.Starting) {
                            qmdlCommand = format.command
                            qmdlDeadline = SystemClock.elapsedRealtime() + QMDL_ACK_TIMEOUT
                            withContext(Dispatchers.IO) {
                                running.outputStream.write(format.command.code)
                                running.outputStream.flush()
                            }
                        } else {
                            val result = if (!prepared && taskId == eligibleQmdlTask()) QmdlResult.Error
                                else QmdlResult.Interrupted
                            withContext(NonCancellable) { finishQmdl(result) }
                        }
                    }
                    qmdlState.value.phase == QmdlPhase.Stopping && qmdlCommand == null -> {
                        withContext(NonCancellable) { finishQmdl(QmdlResult.Saved) }
                    }
                    qmdlState.value.phase == QmdlPhase.Stopping && (qmdlCommand == 'Q' || qmdlCommand == 'D') -> {
                        qmdlCommand = 'S'
                        qmdlDeadline = SystemClock.elapsedRealtime() + QMDL_ACK_TIMEOUT
                        withContext(Dispatchers.IO) {
                            running.outputStream.write('S'.code)
                            running.outputStream.flush()
                        }
                    }
                }
                val size = withContext(Dispatchers.IO) {
                    val available = stream.available()
                    if (available > 0) stream.read(buffer, 0, minOf(available, buffer.size)) else 0
                }
                for (index in 0 until size) {
                    val byte = buffer[index].toInt()
                    if (byte == '\n'.code) {
                        if (!overlong && line.size() > 0) {
                            val text = line.toString(Charsets.UTF_8.name())
                            if (text.startsWith(DIAG_LOG_PREFIX)) {
                                if (startupLog.size == 5) startupLog.removeFirst()
                                startupLog.addLast(text.removePrefix(DIAG_LOG_PREFIX).take(512))
                            } else if (text.startsWith("{")) {
                                val lineEntered = SystemClock.elapsedRealtime()
                                phaseMarker = "decode"
                                val parsed = try { JSONObject(text) } catch (_: org.json.JSONException) { null }
                                if (parsed != null) {
                                    val lineType = parsed.optString("type")
                                    try {
                                        receive(parsed)
                                    } catch (_: org.json.JSONException) {
                                        invalidLineCount++
                                        malformedRecords++
                                    }
                                    val lineCost = SystemClock.elapsedRealtime() - lineEntered
                                    linesSinceStatus++
                                    if (lineType.isNotEmpty()) lastLineType = lineType
                                    if (lineType == "status") linesSinceStatus = 0
                                    if (lineCost >= SLOW_LINE_MS) {
                                        slowLines++
                                        if (lineCost > slowestLineMs) {
                                            slowestLineMs = lineCost
                                            slowestLineType = lineType
                                        }
                                    }
                                } else {
                                    noteInvalidJson("parse_failed", text.length)
                                }
                                phaseMarker = "read"
                            }
                        }
                        if (overlong) {
                            invalidLineCount++
                            invalidJsonOverlongLines++
                        }
                        line.reset()
                        overlong = false
                    } else if (line.size() < MAX_LINE_BYTES) {
                        line.write(byte)
                    } else overlong = true
                }
                val now = SystemClock.elapsedRealtime()
                loopBeatAt = now
                noteStatusGap(now)
                phaseMarker = "publish"
                if (now - lastFlush >= 400) {
                    publish(now)
                    lastFlush = now
                    val publishCost = SystemClock.elapsedRealtime() - now
                    if (publishCost >= SLOW_LINE_MS) {
                        slowPublishes++
                        if (publishCost > slowestPublishMs) slowestPublishMs = publishCost
                    }
                }
                phaseMarker = "read"
                if (!running.isAlive && size == 0) { exitReason = "eof"; break }
                if (qmdlDeadline?.let { now >= it } == true) {
                    qmdlDeadline = null
                    val phase = qmdlState.value.phase
                    val command = qmdlCommand
                    when {
                        phase == QmdlPhase.Stopping && command == 'S' -> {
                            qmdlCommand = null
                            exitReason = "qmdl_deadline"
                            blockQmdlAutoStart()
                            restartAfterStop = DiagRecordingPolicy.shouldListen(currentMode()) && !pausedByUser
                            break
                        }
                        command == 'Q' || command == 'D' -> {
                            qmdlState.value = qmdlState.value.copy(phase = QmdlPhase.Stopping)
                            qmdlCommand = 'S'
                            qmdlDeadline = now + QMDL_ACK_TIMEOUT
                            runCatching {
                                running.outputStream.write('S'.code)
                                running.outputStream.flush()
                            }
                        }
                        phase == QmdlPhase.Starting || phase == QmdlPhase.Stopping -> {
                            qmdlCommand = null
                            exitReason = "qmdl_deadline"
                            blockQmdlAutoStart()
                            restartAfterStop = DiagRecordingPolicy.shouldListen(currentMode()) && !pausedByUser
                            break
                        }
                        else -> qmdlCommand = null
                    }
                }
                val timeout = if (status == RootDiagStatus.Checking) 25_000 else 16_000
                if (now - maxOf(lastHeartbeat, lastLineAt) >= timeout) { exitReason = "heartbeat_timeout"; break }
                if (size == 0) delay(40) else yield()
            } while (true)
            status = when (status) {
                RootDiagStatus.Checking -> RootDiagStatus.Denied
                RootDiagStatus.Starting, RootDiagStatus.Running -> RootDiagStatus.Unsupported
                else -> status
            }
            publish(SystemClock.elapsedRealtime())
        } catch (_: IOException) {
            status = if (process == null) RootDiagStatus.Unavailable else RootDiagStatus.Unsupported
            publish(SystemClock.elapsedRealtime())
        } catch (cancelled: CancellationException) {
            status = RootDiagStatus.Stopped
            publish(SystemClock.elapsedRealtime())
            throw cancelled
        } finally {
            runCatching {
                val exitedAt = SystemClock.elapsedRealtime()
                run.put("end_detail", JSONObject()
                    .put("reason", exitReason)
                    .put("phase", phaseMarker)
            */
            val running = withContext(captureIo) {
                (launchCollector?.invoke() ?: ProcessBuilder("su", "-c", collectorCommand(helper))
                    .redirectErrorStream(true).start()).also { process = it }
            }
            val reason = poll(running)
            status = when {
                stopRequest != null -> RootDiagStatus.Stopped
                status == RootDiagStatus.Checking -> RootDiagStatus.Denied
                status == RootDiagStatus.Starting || status == RootDiagStatus.Running -> RootDiagStatus.Unsupported
                else -> status
            }
            return reason
        }

        private suspend fun poll(running: Process): String {
            val stream = running.inputStream
            var previousElapsed = SystemClock.elapsedRealtime()
            var previousUptime = SystemClock.uptimeMillis()
            while (true) {
                requestedExit()?.let { return it }
                updateQmdl(running)
                requestedExit()?.let { return it }
                val readStarted = SystemClock.elapsedRealtime()
                val (size, output) = readChunk(stream)
                val readFinished = SystemClock.elapsedRealtime()
                val readUptime = SystemClock.uptimeMillis()
                val readWallMs = readFinished - readStarted
                readChunkMaxMs = maxOf(readChunkMaxMs, readWallMs)
                pollReadChunks++
                pollReadWallTotalMs += readWallMs
                pollReadWallMaxMs = maxOf(pollReadWallMaxMs, readWallMs)
                if (size <= 0) pollZeroReadChunks++ else pollBytesRead += size
                pollLinesRead += output.lines.size
                pollAvailableMax = maxOf(pollAvailableMax, pollAvailableLast)
                if (pollAvailableLast == 0) pollAvailableZeroChunks++
                notePollGap(readFinished - previousElapsed, readUptime - previousUptime, readWallMs)
                invalidLineCount += output.invalidLines
                receiveBatch(output.lines)
                val now = SystemClock.elapsedRealtime()
                previousElapsed = now
                previousUptime = SystemClock.uptimeMillis()
                loopBeatAt = now
                noteStatusGap(now)
                publishIfDue(now)
                requestedExit()?.let { return it }
                if (size < 0 || (!running.isAlive && size == 0)) return "eof"
                if (qmdlDeadline?.let { now >= it } == true) {
                    blockQmdlAutoStart()
                    qmdlState.value = qmdlState.value.copy(recovering = true)
                    if (stopRequest == null) requestStop(CaptureStop.QmdlTimeout)
                    return "qmdl_deadline"
                }
                val timeout = if (status == RootDiagStatus.Checking) 25_000 else 16_000
                /* Only a fully silent stream is dead. A missing status line while
                 * other records still arrive is recorded, not fatal. */
                if (now - maxOf(lastHeartbeat, lastLineAt) >= timeout) return "heartbeat_timeout"
                if (size == 0) delay(if (signalingState.subscriptionCount.value > 0) 16L else 40L) else yield()
            }
        }

        private suspend fun receiveBatch(lines: List<String>) {
            val started = SystemClock.uptimeMillis()
            var sliceStarted = started
            for ((index, line) in lines.withIndex()) {
                receiveLine(line)
                if (index < lines.lastIndex && SystemClock.uptimeMillis() - sliceStarted >= RECEIVE_SLICE_MS) {
                    publishPendingIfDue(SystemClock.elapsedRealtime())
                    receiveBatchYields++
                    yield()
                    sliceStarted = SystemClock.uptimeMillis()
                }
            }
            receiveBatchMaxMs = maxOf(receiveBatchMaxMs, SystemClock.uptimeMillis() - started)
        }

        private fun notePollGap(elapsedMs: Long, uptimeMs: Long, readWallMs: Long) {
            pollGapMaxMs = maxOf(pollGapMaxMs, elapsedMs)
            if (elapsedMs < POLL_GAP_DIAGNOSTIC_MS) return
            pollGaps++
            DiagJournal.append(app, JSONObject()
                .put("type", "collector_poll_gap").put("t", System.currentTimeMillis())
                .put("clock_id", SurveyTaskStore.CLOCK_ID).put("collector_run", run.optLong("id"))
                .put("elapsed_gap_ms", elapsedMs).put("awake_gap_ms", uptimeMs)
                .put("sleep_gap_ms", (elapsedMs - uptimeMs).coerceAtLeast(0))
                .put("read_chunk_wall_ms", readWallMs).put("foreground", foreground)
                .put("service_maintained", RootDiagCollectorService.isMaintained)
                .put("read_chunks", pollReadChunks).put("zero_read_chunks", pollZeroReadChunks)
                .put("bytes_read", pollBytesRead).put("lines_read", pollLinesRead)
                .put("available_last", pollAvailableLast).put("available_max", pollAvailableMax)
                .put("last_status_age_ms", (SystemClock.elapsedRealtime() - lastHeartbeat).coerceAtLeast(0))
                .put("qmdl_phase", qmdlState.value.phase.name).put("last_type", lastLineType)
                .put("last_phase", phaseMarker).put("process_alive", process?.isAlive ?: false))
        }

        private fun requestedExit(): String? = stopRequest?.trace?.takeIf {
            qmdlCommand == null && qmdlState.value.phase == QmdlPhase.Idle
        }

        private suspend fun updateQmdl(running: Process) {
            when (qmdlState.value.phase) {
                QmdlPhase.Idle -> if (stopRequest == null && status == RootDiagStatus.Running && qmdlCommand == null) {
                    val resume = resumeRecordingTask
                    if (resume != null) {
                        resumeRecordingTask = null
                        if (resume == activeTask?.id && !pausedByUser) {
                            recordingFormat = resumeRecordingFormat
                            requestQmdlStart(manual = true)
                        } else {
                            requestQmdlStart(manual = false)
                        }
                    } else {
                        requestQmdlStart(manual = false)
                    }
                }
                QmdlPhase.Starting -> if (status == RootDiagStatus.Running && qmdlCommand == null) {
                    prepareQmdl(running)
                }
                QmdlPhase.Recording -> Unit
                QmdlPhase.Stopping -> when (qmdlCommand) {
                    null -> withContext(NonCancellable) { finishQmdl(QmdlResult.Interrupted) }
                    'Q', 'D' -> sendQmdlCommand(running, 'S')
                    else -> Unit
                }
            }
        }

        private suspend fun prepareQmdl(running: Process) {
            val taskId = qmdlTaskId
            val format = recordingFormat
            var selectedRecordingSim = -1
            if (taskId != null && taskId == eligibleQmdlTask()) {
                // Non-blocking: the mapping query runs on captureIo, so this loop
                // keeps draining DIAG output while the decision is pending.
                val inputs = recordingSimInputs()
                when (val decision = recordingSimGate.poll(taskId, inputs)) {
                    RecordingSimDecision.Wait -> return
                    is RecordingSimDecision.Ready -> {
                        selectedRecordingSim = decision.recordingSim
                    }
                    is RecordingSimDecision.Unavailable -> {
                        noteRecordingSimUnavailable(taskId, decision.reason, inputs)
                        blockQmdlAutoStart()
                        finishQmdl(QmdlResult.Error)
                        return
                    }
                }
            }
            val prepared = taskId != null && taskId == eligibleQmdlTask() && withContext(captureIo) {
                runCatching {
                    recordingSession.startSegmented(taskId, format, SurveyTaskStore.CLOCK_ID,
                        com.craxiom.networksurvey.db.recallVolumePolicy(app, taskId),
                        SurveyTaskStore.get(app).taskMetadata(taskId),
                        selectedRecordingSim)
                }.onFailure {
                    timber.log.Timber.w(it, "Could not prepare QMDL file")
                }.isSuccess
            }
            if (prepared && taskId == eligibleQmdlTask() && qmdlState.value.phase == QmdlPhase.Starting) {
                if (taskId != null) recordingSession.sessionId?.let { recordingOwners.register(it, taskId) }
                sendQmdlCommand(running, format.command)
            } else {
                val result = if (!prepared && taskId != null && taskId == eligibleQmdlTask()) QmdlResult.Error
                    else QmdlResult.Interrupted
                withContext(NonCancellable) { finishQmdl(result) }
            }
        }

        private suspend fun sendQmdlCommand(running: Process, command: Char) {
            qmdlCommand = command
            qmdlDeadline = SystemClock.elapsedRealtime() + QMDL_ACK_TIMEOUT
            recordRecordingStage("command_sent", command = command)
            withContext(captureIo) {
                running.outputStream.write(command.code)
                running.outputStream.flush()
            }
        }

        suspend fun rotateRecording() {
            val running = process ?: return
            withContext(captureIo) {
                runCatching { running.outputStream.write('R'.code); running.outputStream.flush() }
                    .onFailure { timber.log.Timber.w(it, "Could not request recording volume rotation") }
            }
        }

        private suspend fun readChunk(stream: InputStream): Pair<Int, DiagOutputLines> = withContext(captureIo) {
            val available = stream.available()
            pollAvailableLast = available
            val size = if (available > 0) stream.read(buffer, 0, minOf(available, buffer.size)) else 0
            size to if (size > 0) outputFramer.append(buffer, size) else DiagOutputLines()
        }

        private fun recordInvalidJson(text: String, reason: String) {
            noteInvalidJson(reason, text.length)
        }

        private fun noteInvalidJson(reason: String, lineLength: Int) {
            invalidLineCount++
            invalidJsonLines++
            invalidJsonReported++
            if (invalidJsonReported == 1L || invalidJsonReported % 50L == 0L) {
                DiagJournal.append(app, JSONObject().put("type", "collector_invalid_json")
                    .put("t", System.currentTimeMillis()).put("elapsed_ms", SystemClock.elapsedRealtime())
                    .put("clock_id", SurveyTaskStore.CLOCK_ID).put("collector_run", run.optLong("id"))
                    .put("reason", reason).put("line_length", lineLength)
                    .put("total_invalid_lines", invalidJsonLines))
            }
        }

        private suspend fun receiveLine(text: String) {
            if (text.startsWith(DiagProcessGuard.LOG_PREFIX)) {
                run.put("process_guard", text.removePrefix(DiagProcessGuard.LOG_PREFIX).take(1024))
            }
            if (text.startsWith(DIAG_LOG_PREFIX)) {
                if (startupLog.size == 5) startupLog.removeFirst()
                startupLog.addLast(text.removePrefix(DIAG_LOG_PREFIX).take(512))
                return
            }
            if (!text.startsWith("{")) return
            val entered = SystemClock.elapsedRealtime()
            phaseMarker = "parse_json"
            jsonLines++
            jsonChars += text.length
            if (text.length >= DIAG_JSON_PARSE_DISPATCH_THRESHOLD) jsonParseDispatched++
            val parseStarted = SystemClock.elapsedRealtime()
            val value = try {
                parseDiagJson(text, captureIo)
            } catch (_: org.json.JSONException) {
                null
            } catch (_: Exception) {
                null
            }
            val parseCost = SystemClock.elapsedRealtime() - parseStarted
            jsonParseMs += parseCost
            jsonParseMaxMs = maxOf(jsonParseMaxMs, parseCost)
            if (parseCost > PERFORMANCE_BUDGET_MS) jsonParseOverBudget++
            if (value == null) {
                recordInvalidJson(text, "parse_failed")
                phaseMarker = "read"
                return
            }
            val type = value.optString("type")
            phaseMarker = "receive"
            val receiveStarted = SystemClock.elapsedRealtime()
            try {
                receive(value)
            } catch (_: org.json.JSONException) {
                invalidLineCount++
            } finally {
                val receiveCost = SystemClock.elapsedRealtime() - receiveStarted
                receivedRecords++
                receiveWallMs += receiveCost
                receiveWallMaxMs = maxOf(receiveWallMaxMs, receiveCost)
                if (receiveCost > PERFORMANCE_BUDGET_MS) receiveWallOverBudget++
            }
            val archivedTaskId = value.optString("task_id").takeIf { !value.isNull("task_id") && it.isNotBlank() }
            if (archivedTaskId != null && shouldPersistPrimaryData(value)) {
                TaskDiagnosticArchive.append(archivedTaskId, value)
            }
            val lineCost = SystemClock.elapsedRealtime() - entered
            linesSinceStatus++
            if (type.isNotEmpty()) lastLineType = type
            if (type == "status") linesSinceStatus = 0
            if (lineCost >= SLOW_LINE_MS) {
                slowLines++
                if (lineCost > slowestLineMs) {
                    slowestLineMs = lineCost
                    slowestLineType = type
                }
            }
            phaseMarker = "read"
        }

        /* Status freshness is reported, never fatal on its own: the native main
         * loop can block on its own snapshot work while decode records still
         * arrive. Killing such a run used to leave only a restart as recovery. */
        private fun noteStatusGap(now: Long) {
            val gap = now - lastHeartbeat
            if (gap > maxStatusGapMs) maxStatusGapMs = gap
            if (gap < STATUS_STALL_MS || statusStalled) return
            statusStalled = true
            statusStallStartedAt = now
            statusStalls++
            DiagJournal.append(app, statusGapDiagnostic("collector_status_stall", now)
                .put("status_gap_ms", gap))
        }

        private fun statusGapDiagnostic(type: String, now: Long): JSONObject {
            val elapsedSinceStatus = if (lastHeartbeat > 0) now - lastHeartbeat else -1L
            return JSONObject().put("type", type)
                .put("t", System.currentTimeMillis())
                .put("elapsed_ms", now)
                .put("clock_id", SurveyTaskStore.CLOCK_ID)
                .put("collector_run", run.optLong("id"))
                .put("status", status.name)
                .put("status_stalled", statusStalled)
                .put("status_stall_count", statusStalls)
                .put("last_status_elapsed_ms", lastHeartbeat)
                .put("elapsed_since_status_ms", elapsedSinceStatus)
                .put("last_line_elapsed_ms", lastLineAt)
                .put("elapsed_since_line_ms", now - lastLineAt)
                .put("last_status_payload_t", run.optJSONObject("last_status")?.optLong("t", -1) ?: -1L)
                .put("last_status_payload_state", run.optJSONObject("last_status")?.optString("state").orEmpty())
                .put("last_status_payload_uptime_s", run.optJSONObject("last_status")?.optLong("uptime_s", -1) ?: -1L)
                .put("last_status_payload_pkts", run.optJSONObject("last_status")?.optLong("pkts", -1) ?: -1L)
                .put("last_status_payload_dci_callbacks", run.optJSONObject("last_status")?.optLong("dci_callbacks", -1) ?: -1L)
                .put("last_status_payload_dci_log_age_ms", run.optJSONObject("last_status")?.optLong("dci_log_age_ms", -1) ?: -1L)
                .put("last_status_payload_decode_dropped", run.optJSONObject("last_status")?.optLong("decode_dropped", -1) ?: -1L)
                .put("last_line_type", lastLineType)
                .put("lines_since_status", linesSinceStatus)
                .put("last_phase", phaseMarker)
                .put("poll_read_chunks_since_status", pollReadChunks - pollReadChunksAtStatus)
                .put("poll_zero_read_chunks_since_status", pollZeroReadChunks - pollZeroReadsAtStatus)
                .put("poll_bytes_read_since_status", pollBytesRead - pollBytesAtStatus)
                .put("poll_lines_read_since_status", pollLinesRead - pollLinesAtStatus)
                .put("poll_read_wall_ms_since_status", pollReadWallTotalMs - pollReadWallMsAtStatus)
                .put("poll_read_chunks_total", pollReadChunks)
                .put("poll_zero_read_chunks_total", pollZeroReadChunks)
                .put("poll_available_zero_chunks_total", pollAvailableZeroChunks)
                .put("poll_available_last", pollAvailableLast)
                .put("poll_available_max", pollAvailableMax)
                .put("poll_bytes_read_total", pollBytesRead)
                .put("poll_lines_read_total", pollLinesRead)
                .put("poll_read_wall_total_ms", pollReadWallTotalMs)
                .put("poll_read_wall_max_ms", pollReadWallMaxMs)
                .put("read_chunk_max_ms", readChunkMaxMs)
                .put("collector_process_alive", process?.isAlive ?: false)
                .put("qmdl_phase", qmdlState.value.phase.name)
                .put("qmdl_command_pending", qmdlCommand != null)
                .put("task_id", activeTask?.id ?: JSONObject.NULL)
                .put("foreground", foreground)
                .put("service_maintained", RootDiagCollectorService.isMaintained)
        }

        private fun publishPendingIfDue(now: Long) {
            if (pending.isEmpty()) return
            val interval = if (signalingState.subscriptionCount.value > 0) SIGNALING_INTERVAL_MS else 200L
            if (now - lastSignalingFlush >= interval) publishSignaling()
        }

        private fun publishIfDue(now: Long) {
            if (!servingAcquired && now - lastFlush < PUBLISH_INTERVAL_MS) {
                publishPendingIfDue(now)
                return
            }
            servingAcquired = false
            phaseMarker = "publish"
            publish(now)
            lastFlush = now
            phaseMarker = "read"
        }

        private suspend fun closeRun() {
            val exitedAt = SystemClock.elapsedRealtime()
            val running = process
            val result = if (running == null) "not_started" else withContext(captureIo) {
                closeCollectorProcess(running, if (readyAt == null) 16 else 4)
            }
            if (running?.isAlive == true) {
                lingeringProcess = running
                lingeringSession = this@CaptureSession
                if (qmdlState.value.phase != QmdlPhase.Idle) {
                    qmdlState.value = qmdlState.value.copy(recovering = true)
                }
            } else {
                finishInterruptedQmdl()
            }
            run.put("ended_ms", System.currentTimeMillis()).put("end_state", status.name)
                .put("performance", performanceSnapshot())
                .put("end_detail", JSONObject().put("exit_reason", exitReason).put("phase", phaseMarker)
                    .put("stop_request", stopRequest?.trace ?: JSONObject.NULL)
                    .put("process_exit", result)
                    .put("cleanup_ms", SystemClock.elapsedRealtime() - exitedAt)
                    .put("since_beat_ms", exitedAt - loopBeatAt)
                    .put("since_status_ms", if (lastCollectorStatusAtElapsed > 0) exitedAt - lastCollectorStatusAtElapsed else -1L)
                    .put("lines_since_status", linesSinceStatus)
                    .put("last_type", lastLineType)
                    .put("slow_lines", slowLines)
                    .put("slowest_line_ms", slowestLineMs)
                    .put("slowest_line_type", slowestLineType)
                    .put("slow_publishes", slowPublishes)
                    .put("slowest_publish_ms", slowestPublishMs)
                    .put("max_status_gap_ms", maxStatusGapMs)
                    .put("status_stalls", statusStalls)
                    .put("max_snap_lock_ms", maxSnapLockMs)
                    .put("max_snap_qmdl_ms", maxSnapQmdlMs)
                    .put("snapshot_stalls", snapshotStalls)
                    .put("invalid_lines", invalidLineCount))
            DiagJournal.append(app, redactDiagnostic(run))
        }

        private suspend fun finishInterruptedQmdl() {
            if (qmdlState.value.phase != QmdlPhase.Idle || qmdlState.value.recovering) {
                withContext(NonCancellable) {
                    finishQmdl(if (pausedByUser) QmdlResult.Saved else QmdlResult.Interrupted)
                }
            }
        }

        suspend fun finishLingeringQmdl() = finishInterruptedQmdl()
    }

    private fun closeCollectorProcess(process: Process, graceSeconds: Long): String {
        // EOF asks the helper to flush and exit. Also unblock a writer with a full stdout pipe.
        runCatching { process.outputStream.close() }
        runCatching { process.inputStream.close() }
        if (process.waitFor(graceSeconds, TimeUnit.SECONDS)) return "exited"
        process.destroy()
        if (process.waitFor(500, TimeUnit.MILLISECONDS)) return "destroyed"
        process.destroyForcibly()
        return if (process.waitFor(500, TimeUnit.MILLISECONDS)) "forced" else "unconfirmed"
    }

    private fun queueSignaling(
        pending: ArrayDeque<DiagRecord>,
        record: DiagRecord,
        diagnostics: SignalingQueueDiagnostics,
    ) {
        val droppedOldest = pending.size >= MAX_MESSAGES
        if (droppedOldest) pending.removeFirst()
        pending.addLast(record)
        diagnostics.enqueued(record, droppedOldest)
    }

    private fun DiagRecord.sipIdentity() = SipRecordIdentity(
        source = data.optString("src"),
        key = if (type == "sip") data.optString("sip_key") else "",
        callId = data.optString("call_id"),
        timeMs = receivedAt,
    )

    private fun collectorCommand(helper: File): String {
        // Match DiagCap's executable location so Android uses the same linker configuration.
        // The fresh 0700 directory is owned by root and the child keeps the app's stdin pipe.
        val quotedPath = "'" + helper.absolutePath.replace("'", "'\\''") + "'"
        val quotedQmdl = "'" + recordingSession.directory.absolutePath.replace("'", "'\\''") + "'"
        return """
            PATH=/system/bin
            export PATH
            umask 077
            [ "${'$'}(id -u)" = 0 ] || exit 1
            printf '%s\n' '{"type":"status","state":"authorized"}'
            ${DiagProcessGuard.shellPrelude()}
            start_error() {
                printf 'wireless-root-diag: %s\n' "${'$'}2" >&2
                printf '{"type":"status","state":"start_error","rc":%s}\n' "${'$'}1"
                exit "${'$'}1"
            }
            work=${'$'}(mktemp -d /data/local/tmp/wireless-root-diag.XXXXXXXX) ||
                start_error 20 'Unable to create the diagnostic working directory'
            trap 'rm -f -- "${'$'}work/collector"; rmdir -- "${'$'}work"' EXIT
            cp -- $quotedPath "${'$'}work/collector" || start_error 21 'Unable to copy the installed diagnostic helper'
            chmod 700 "${'$'}work/collector" || start_error 22 'Unable to make the diagnostic helper executable'
            cd "${'$'}work" || start_error 23 'Unable to enter the diagnostic working directory'
            ./collector $quotedQmdl
            result=${'$'}?
            if [ "${'$'}result" -eq 126 ] || [ "${'$'}result" -eq 127 ]; then
                start_error 24 'Unable to execute the diagnostic helper'
            fi
            exit "${'$'}result"
        """.trimIndent()
    }

    private companion object {
        const val MAX_MESSAGES = 4_000
        const val STATUS_STALL_MS = 8_000L
        const val MODEM_WAIT_TIMEOUT = 20_000L
        const val MAX_AUTOMATIC_SILENT_RECONNECTS = 2
        const val QMDL_ACK_TIMEOUT = 8_000L
        const val PUBLISH_INTERVAL_MS = 500L
        const val SIGNALING_INTERVAL_MS = 40L
        const val RECEIVE_SLICE_MS = 4L
        const val POLL_GAP_DIAGNOSTIC_MS = 5_000L
        const val ANCILLARY_PUBLISH_INTERVAL_MS = 1_000L
        const val CHART_SAMPLE_INTERVAL_MS = 1_000L
        const val BAND_LOCK_DIAG_STOP_TIMEOUT_MS = 20_000L
        const val BAND_LOCK_DIAG_POLL_MS = 50L
        const val USB_DIAG_PROBE_CACHE_MS = 10_000L
        const val PERFORMANCE_BUDGET_MS = 16L
        const val LINGERING_PROCESS_POLL_MS = 250L
        const val MAX_DIAGNOSTIC_MESSAGES = 400
        const val MAX_COLLECTOR_RUNS = 8
        const val MAX_NEIGHBOR_SAMPLES_PER_CODE = 6
        val neighborProbeSampleCodes = setOf("0xB119", "0xB123", "0xB96A", "0xB96D", "0xB96E", "0xB96F", "0xB970", "0xB992")
        const val MAX_LINE_BYTES = 1_150_000
        /* A decoded line that takes longer than this is recorded as a slow line;
           the count and the worst type pin a stall to a message class. */
        const val SLOW_LINE_MS = 200L
        const val MAX_DETAIL_CHARS = 12_000_000
        const val MAX_BROADCAST_CELLS = 12
        val measurementContextReset = setOf(
            "rrcSetup", "rrcRelease", "rrcConnectionSetup", "rrcConnectionRelease",
        )
        const val DIAG_LOG_PREFIX = "wireless-root-diag: "
        val configurationTypes = setOf(
            "ims_state", "ims_call", "ims_reg", "ims_session", "ims_reg_log", "sip",
        )
        val nrBroadcastTypes = mapOf("mib" to "nr_mib_config", "sib1_config" to "nr_sib1_config")
        val schedulingTypes = setOf("nr_dl_sched", "nr_ul_sched", "nr_csf", "lte_csf", "nr_ul_pwr", "nr_pdsch",
            "lte_dl_sched", "lte_ul_sched", "lte_ul_pwr", "lte_ul_tx", "lte_pucch_power", "lte_pucch_tx", "lte_rank",
            "lte_grants", "nr_grants")
        val signalTypes = setOf(
            "serving", "nr_cell", "lte_meas", "nr_meas", "nr_mib", "nr_snr", "lte_phr", "lte_bsr", "lte_csf",
            "nr_cfg", "nr_pdsch", "nr_csf", "nr_dl_sched", "nr_ul_sched", "nr_ul_pwr", "layer_throughput",
            "lte_dl_sched", "lte_ul_sched", "lte_ul_pwr", "lte_ul_tx", "lte_pucch_power", "lte_pucch_tx",
            "lte_rank", "lte_ca", "ims_media", "lte_grants", "nr_grants",
        )
        val processObservationTypes =
            setOf("rrc", "nas", "sip", "nr_rach", "lte_rach", "cell_change", "nas_pdu", "nas_qos", "nas_release",
                "nas_reject")
        val signalingTypes = setOf(
            "rrc", "nas", "nas_pdu", "nas_qos", "nas_mm", "nas_release", "sip", "event", "nr_rach", "lte_rach",
            "ims_call", "ims_reg", "ims_session", "ims_reg_log", "ims_state", "cell_change",
        )
    }
}

internal fun formatDiagnosticEventTitle(
    type: String,
    rat: String?,
    messageRat: String,
    msg: String,
    event: String,
    psi: Int,
    ebi: Int,
    state: String,
    estimated: Boolean,
    eventId: Int = -1,
): String {
    if (eventId > 0) DiagEventSemantics.of(eventId)?.let { return it.titleZh }
    return when (type) {
        "cell_change" -> "服务小区变化（DIAG）"
        "nas_release" -> {
            val session = psi.takeIf { it > 0 }?.let { "PSI $it" }
                ?: ebi.takeIf { it >= 0 }?.let { "EBI $it" }
            listOfNotNull(rat?.let { "$it 会话释放" } ?: "NAS 会话释放", session).joinToString(" · ")
        }
        else -> (if (messageRat == "IMS") event else msg)
            .ifBlank { event.ifBlank { listOf(type, state.trim(':')).filter { it.isNotBlank() }.joinToString(" ") } } +
            if (estimated) "（推测）" else ""
    }
}

private fun AndroidLteSinrReader.Sample.toDiagnosticJson() = JSONObject().apply {
    fun sinr(value: Int): Any = if (LteSinrUtils.isReported(value)) value else JSONObject.NULL
    put("type", "android_lte_sinr")
    put("task_id", taskId() ?: JSONObject.NULL)
    put("clock_id", clockId() ?: JSONObject.NULL)
    put("t", timeMs())
    put("elapsed_ms", elapsedMs())
    put("subscription_id", subscriptionId())
    put("registered", registered())
    put("connection_status", connectionStatus())
    put("eligible_lte_cells", eligibleCells())
    put("cell_timestamp_ms", cellTimestampMs())
    put("cell_age_ms", elapsedMs() - cellTimestampMs())
    put("cell_rssnr_raw", cellRssnr())
    put("cell_sinr_db", sinr(cellSinr()))
    put("snapshot_timestamp_ms", snapshotTimestampMs() ?: JSONObject.NULL)
    put("snapshot_age_ms", snapshotTimestampMs()?.let { elapsedMs() - it } ?: JSONObject.NULL)
    put("snapshot_rssnr_raw", JSONArray(snapshotRssnr()))
    put("snapshot_sinr_db", JSONArray(snapshotSinr().map(::sinr)))
    put("snapshot_decision", snapshotDecision())
    put("snapshot_error", snapshotError() ?: JSONObject.NULL)
    put("selected_sinr_db", sinr(selectedSinr()))
    put("selected_source", selectedSource())
}

/* "head" is the unknown-layout byte dump (see root_diag.c unknown_layout).
   It holds layout bytes only, no subscriber identity, so excluding it made
   every layout question unanswerable offline -- the dump was decoded and
   then discarded at export time. */
private val excludedDiagnosticKeys = setOf(
    "ncgi", "nci", "nci_hex", "cid", "ci", "tac", "call_id", "raw", "access", "ipv4", "ipv6",
    "reason_hdr", "reason", "dnn", "apn", "imsi", "imei", "tmsi", "ue_identity", "ue_identity_value",
    "uper_hex", "pdu_hex", "raw_text_private", "decoded_tree", "decoded_tree_private",
    "from", "to", "contact", "via", "uri", "ip", "impu", "impi", "msisdn", "phone", "user", "p_asserted",
)

/* IP address fields are personal identifiers (the UE's IMS IPv6 address in
   particular). Native SIP records name them src_ip / dst_ip; match the whole
   naming family instead of one literal so a later src_addr / pdn_ipv6 does
   not slip through. Counters such as pcap_ip4 / pcap_ip_pkts do not match. */
private val ipDiagnosticKey = Regex(
    "^(?:ip|ipv4|ipv6|ip_addr|ip_address|(?:[a-z0-9]+_)+(?:ip|ipv4|ipv6|ip_addr|ip_address|addr|address))$",
)

internal fun isIpDiagnosticKey(key: String): Boolean = ipDiagnosticKey.matches(key.lowercase())

private val ipv4Literal = Regex(
    "^(?:(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)\\.){3}(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)$",
)

private fun isIpv6Literal(value: String): Boolean {
    var text = value.substringBefore('%')
    if (text.count { it == ':' } < 2) return false
    /* An embedded IPv4 tail (::ffff:192.0.2.1) stands for the last two groups. */
    val lastColon = text.lastIndexOf(':')
    val tail = text.substring(lastColon + 1)
    if (tail.contains('.')) {
        if (!ipv4Literal.matches(tail)) return false
        text = text.substring(0, lastColon + 1) + "0:0"
    }
    val compressed = text.indexOf("::")
    if (compressed >= 0 && text.indexOf("::", compressed + 1) >= 0) return false
    val groups = text.split(':')
    val nonEmpty = groups.filter(String::isNotEmpty)
    if (nonEmpty.any { it.length > 4 || it.any { ch -> Character.digit(ch, 16) < 0 } }) return false
    return if (compressed >= 0) nonEmpty.size <= 7 else nonEmpty.size == 8 && groups.none(String::isEmpty)
}

/** True when the whole value is an IPv4 or IPv6 address, optionally as `[v6]:port` or `v4:port`. */
internal fun isIpLiteral(raw: String): Boolean {
    val value = raw.trim()
    if (value.length < 2 || value.length > 64) return false
    if (value.startsWith('[')) {
        val end = value.indexOf(']')
        if (end < 0) return false
        val rest = value.substring(end + 1)
        if (rest.isNotEmpty() && !(rest.startsWith(':') && rest.length > 1 && rest.drop(1).all(Char::isDigit))) return false
        return isIpv6Literal(value.substring(1, end))
    }
    if (ipv4Literal.matches(value)) return true
    val port = value.lastIndexOf(':')
    if (port > 0 && value.indexOf(':') == port && value.substring(port + 1).let { it.isNotEmpty() && it.all(Char::isDigit) } &&
        ipv4Literal.matches(value.substring(0, port))) return true
    return isIpv6Literal(value)
}

private val ipCandidate = Regex("\\[?[0-9A-Fa-f:.%]{7,}\\]?(?::\\d{1,5})?")

/** Replace every IPv4 / IPv6 literal embedded in free text with `[ip]`. */
internal fun scrubIpLiterals(text: String): String =
    ipCandidate.replace(text) { match ->
        val trimmed = match.value.trimEnd('.', ':')
        when {
            isIpLiteral(match.value) -> "[ip]"
            trimmed.length < match.value.length && isIpLiteral(trimmed) -> "[ip]" + match.value.substring(trimmed.length)
            else -> match.value
        }
    }

internal fun redactDiagnostic(data: JSONObject): JSONObject = JSONObject().apply {
    for (key in data.keys()) {
        if (key in excludedDiagnosticKeys || isIpDiagnosticKey(key) ||
            (key == "msg" && data.optString("type") == "event" && data.optString("rat") == "IMS")
        ) continue
        val item = data.get(key)
        if (item is String && isIpLiteral(item)) continue
        put(key, when (item) {
            is JSONObject -> redactDiagnostic(item)
            is JSONArray -> JSONArray().apply {
                for (i in 0 until item.length()) {
                    val part = item.get(i)
                    when {
                        part is JSONObject -> put(redactDiagnostic(part))
                        part is String && isIpLiteral(part) -> Unit
                        else -> put(part)
                    }
                }
            }
            else -> item
        })
    }
}

/**
 * Journal lines were redacted when they were appended, possibly by an older
 * app version with a shorter key list. Re-apply the current rules at export
 * so lines already on disk lose fields added to the list later (src_ip/dst_ip).
 * A wrapped invalid source line is free text, so only its IP literals are masked.
 */
internal fun redactJournalExportLine(line: String): String {
    val obj = runCatching { JSONObject(line) }.getOrNull()
        ?: return JSONObject().put("type", "journal_invalid_json")
            .put("reason", "export_line_not_valid_json")
            .put("source_line", scrubIpLiterals(line.take(16_384))).toString()
    if (obj.optString("type") == "journal_invalid_json") {
        val source = obj.optString("source_line")
        obj.remove("source_line")
        return redactDiagnostic(obj).put("source_line", scrubIpLiterals(source)).toString()
    }
    return redactDiagnostic(obj).toString()
}

/**
 * Task names (and test-plan names) are user free text such as a building and
 * floor. The diagnostic export keeps the task ids for correlation but replaces
 * the names with their position in the export: task-1, task-2, ... / plan-1, ...
 */
internal fun redactExportTaskNames(tasks: List<JSONObject>): JSONArray = JSONArray().apply {
    tasks.forEachIndexed { index, task ->
        val ordinal = index + 1
        if (task.has("name")) task.put("name", "task-$ordinal")
        task.optJSONObject("execution")?.let { execution ->
            if (execution.has("name")) execution.put("name", "plan-$ordinal")
            execution.optJSONObject("plan")?.let { plan -> if (plan.has("name")) plan.put("name", "plan-$ordinal") }
        }
        put(task)
    }
}
