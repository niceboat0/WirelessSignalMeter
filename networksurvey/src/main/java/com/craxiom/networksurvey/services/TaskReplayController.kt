package com.craxiom.networksurvey.services

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import com.craxiom.networksurvey.model.MapPointRecord
import com.craxiom.networksurvey.model.SurveyLocationMode
import com.craxiom.networksurvey.ui.rootdiag.DiagRecord
import com.craxiom.networksurvey.ui.rootdiag.RootDiagStatus
import com.craxiom.networksurvey.ui.rootdiag.RootSignalState
import com.craxiom.networksurvey.ui.rootdiag.RootNrCarriers
import com.craxiom.networksurvey.ui.rootdiag.diagSim
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import timber.log.Timber

internal data class TaskReplayState(
    val name: String = "",
    val taskId: String? = null,
    val active: Boolean = false,
    val loading: Boolean = false,
    val playing: Boolean = false,
    val time: Long = 0,
    val start: Long = 0,
    val end: Long = 0,
    val mode: SurveyLocationMode = SurveyLocationMode.DT,
    val signal: RootSignalState = RootSignalState(RootDiagStatus.Running),
    val position: JSONObject? = null,
    val route: List<MapPointRecord> = emptyList(),
    val indoor: Pair<JSONObject, List<JSONObject>>? = null,
    val indoorSamples: List<JSONObject> = emptyList(),
    val floorImage: ByteArray? = null,
    val error: String? = null,
)

internal data class TaskReplayCursor(val time: Long, val id: Long)

internal data class TaskReplayBrowsePage(
    val records: List<DiagRecord>,
    val next: TaskReplayCursor?,
    val hasMore: Boolean,
)

/** One cursor for all screens. Historical records never enter the live collector or task archive. */
internal object TaskReplayController {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val ioLock = Mutex()
    private val mutable = MutableStateFlow(TaskReplayState())
    val state = mutable.asStateFlow()
    private var replay: TaskDatasetReplay? = null
    private var playback: Job? = null
    private var seekJob: Job? = null
    private var replayHostContext: Context? = null
    private var startedHostForReplay = false
    @Volatile private var generation = 0L

    suspend fun openTask(context: Context, taskId: String) = open(context) {
        TaskDatasetPackage.prepare(context.applicationContext, taskId, includeRaw = false)
    }

    suspend fun openFile(context: Context, uri: Uri) = open(context) {
        TaskDatasetPackage.import(context.applicationContext, uri)
    }

    private suspend fun open(context: Context, source: suspend () -> TaskDatasetSource) {
        check(!TestPlanService.state.value.busy) { "请先停止当前测试" }
        check(withContext(Dispatchers.IO) {
            com.craxiom.networksurvey.db.SurveyTaskStore.get(context).observationTask() == null
        }) { "请先结束当前录制" }
        playback?.cancel()
        seekJob?.cancel()
        val ticket = ++generation
        mutable.value = TaskReplayState(active = true, loading = true)
        // Playback and live recording use the same system-window host. Start it even
        // when DIAG collection was previously idle so the replay panel is available.
        val appContext = context.applicationContext
        replayHostContext = appContext
        startedHostForReplay = !RootDiagCollectorService.isMaintained
        RootDiagCollectorService.start(appContext)
        Timber.i("task_replay overlay_host_requested task=%s", context.packageName)
        try {
            withContext(Dispatchers.IO) {
                ioLock.withLock {
                    replay?.close()
                    replay = null
                    val prepared = source()
                    val opened = try { TaskDatasetReplay(prepared) }
                    catch (error: Exception) { prepared.close(); throw error }
                    if (opened.rows == 0L) { opened.close(); error("文件中没有可回放的数据") }
                    if (ticket != generation) { opened.close(); return@withLock }
                    replay = opened
                    val begin = opened.source.task.optLong("started_at", opened.startTime)
                        .takeIf { it > 0 } ?: opened.startTime
                    val end = maxOf(opened.endTime, opened.source.task.optLong("ended_at", begin), begin)
                    val base = TaskReplayState(
                        active = true,
                        name = opened.source.task.optString("name", "数据回放"),
                        taskId = opened.source.task.optString("task_id"),
                        start = begin, end = end, time = begin,
                        mode = SurveyLocationMode.fromPreference(opened.source.task.optString("location_mode"))
                            ?: SurveyLocationMode.DT,
                    )
                    val first = frame(opened, base, begin)
                    if (ticket == generation) mutable.value = first
                    else { opened.close(); if (replay === opened) replay = null }
                }
            }
        } catch (error: Exception) {
            if (ticket == generation) {
                mutable.value = TaskReplayState(error = error.message ?: "无法打开录制数据")
                stopReplayHostIfOwned()
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                    ioLock.withLock {
                        if (ticket == generation) { replay?.close(); replay = null }
                    }
                }
            }
            throw error
        }
    }

    /**
     * Loads one backwards page from the complete task index. The caller keeps the returned
     * cursor and appends pages until [TaskReplayBrowsePage.hasMore] is false.
     */
    suspend fun browse(
        category: String,
        atOrBefore: Long,
        after: TaskReplayCursor? = null,
        limit: Int = 200,
    ): TaskReplayBrowsePage = withContext(Dispatchers.IO) {
        ioLock.withLock {
            val current = replay ?: return@withLock TaskReplayBrowsePage(emptyList(), null, false)
            val page = current.pageBackward(
                time = after?.time ?: atOrBefore,
                category = category,
                beforeId = after?.id ?: Long.MAX_VALUE,
                limit = limit,
                inclusive = after == null,
            )
            val now = SystemClock.elapsedRealtime()
            val records = page.rows.map { it.toReplayRecord(now, current.endTime) }
            val next = page.rows.lastOrNull()?.let { TaskReplayCursor(it.time, it.id) }
                ?.takeIf { page.hasMore }
            TaskReplayBrowsePage(records, next, page.hasMore)
        }
    }

    suspend fun browseForward(
        category: String,
        from: Long,
        after: TaskReplayCursor? = null,
        limit: Int = 200,
    ): TaskReplayBrowsePage = withContext(Dispatchers.IO) {
        ioLock.withLock {
            val current = replay ?: return@withLock TaskReplayBrowsePage(emptyList(), null, false)
            val page = current.pageForward(
                time = after?.time ?: from,
                category = category,
                afterId = after?.id ?: 0,
                limit = limit,
            )
            val now = SystemClock.elapsedRealtime()
            val records = page.rows.map { it.toReplayRecord(now, current.endTime) }
            val next = page.rows.lastOrNull()?.let { TaskReplayCursor(it.time, it.id) }
                ?.takeIf { page.hasMore }
            TaskReplayBrowsePage(records, next, page.hasMore)
        }
    }

    fun seek(time: Long) {
        pause()
        seekJob?.cancel()
        val ticket = generation
        seekJob = scope.launch {
            // Coalesce slider drags; only committed frames are published to the other screens.
            delay(60)
            loadFrame(time, ticket)
        }
    }

    fun togglePlayback() {
        if (mutable.value.playing) { pause(); return }
        if (!mutable.value.active || mutable.value.loading) return
        val ticket = generation
        seekJob?.cancel()
        playback = scope.launch {
            if (mutable.value.time >= mutable.value.end) loadFrame(mutable.value.start, ticket)
            mutable.value = mutable.value.copy(playing = true)
            while (ticket == generation && mutable.value.playing) {
                val tick = SystemClock.elapsedRealtime()
                val next = (mutable.value.time + 500).coerceAtMost(mutable.value.end)
                loadFrame(next, ticket)
                if (next >= mutable.value.end) { pause(); break }
                delay((500 - (SystemClock.elapsedRealtime() - tick)).coerceAtLeast(1))
            }
        }
    }

    fun pause() {
        playback?.cancel()
        playback = null
        mutable.value = mutable.value.copy(playing = false)
    }

    fun close() {
        val ticket = ++generation
        pause()
        seekJob?.cancel()
        mutable.value = TaskReplayState()
        scope.launch(Dispatchers.IO) {
            ioLock.withLock {
                if (ticket == generation) { replay?.close(); replay = null }
            }
        }
        stopReplayHostIfOwned()
    }

    private fun stopReplayHostIfOwned() {
        val context = replayHostContext ?: return
        val owned = startedHostForReplay
        replayHostContext = null
        startedHostForReplay = false
        if (!owned) return
        val diag = com.craxiom.networksurvey.ui.rootdiag.DiagOverlayState.snapshot.value
        val keepHost = TestPlanService.state.value.busy || diag.recording || diag.collecting ||
            com.craxiom.networksurvey.ui.rootdiag.RootDiagPrefs.overlayWanted(context)
        Timber.i("task_replay overlay_host_release owned=%s keep=%s diag=%s test=%s",
            owned, keepHost, diag.collecting, TestPlanService.state.value.busy)
        if (!keepHost) RootDiagCollectorService.stop(context)
    }

    private suspend fun loadFrame(time: Long, ticket: Long) {
        try {
            withContext(Dispatchers.IO) {
                ioLock.withLock {
                    val current = replay ?: return@withLock
                    if (ticket != generation) return@withLock
                    val base = mutable.value
                    val next = frame(current, base, time.coerceIn(base.start, base.end))
                    if (ticket == generation) mutable.value = next.copy(playing = mutable.value.playing)
                }
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) {
            if (ticket == generation) mutable.value = mutable.value.copy(playing = false, error = "无法读取回放数据")
        }
    }

    internal fun frame(index: TaskDatasetReplay, base: TaskReplayState, time: Long,
                       now: Long = SystemClock.elapsedRealtime()): TaskReplayState {
        fun record(row: TaskReplayRow): DiagRecord = row.toReplayRecord(now, time)
        val parameters = index.parametersAt(time, since = time - 30_000).map(::record).toMutableList()
        val nas = linkedMapOf<String, DiagRecord>()
        for (row in index.nasStateAt(time)) {
            val item = record(row)
            val data = item.data
            val session = data.optString("psi", data.optString("ebi"))
            val owner = "${data.diagSim()}:${data.optString("rat")}:$session"
            when (item.type) {
                "nas_pdu", "nas_qos" -> nas["${item.type}:$owner"] = item
                "nas_mm" -> nas["nas_mm:$owner"] = item
                "nas_release", "nas_reject" -> {
                    if (item.type == "nas_release" || data.optString("reject") in setOf("establishment", "default_bearer")) {
                        nas.remove("nas_pdu:$owner")
                        nas.remove("nas_qos:$owner")
                        if (data.optString("rat") == "LTE") nas.entries.removeAll { (_, entry) ->
                            entry.type == "nas_qos" && entry.data.diagSim() == data.diagSim() &&
                                entry.data.optString("rat") == "LTE" && entry.data.optString("linked_ebi") == session
                        }
                    } else if (data.optString("reject") == "dedicated_bearer") {
                        nas.remove("nas_qos:$owner")
                    }
                }
            }
        }
        parameters += nas.values
        parameters += replayScheduling(parameters)
        val position = index.positionAt(time)?.replayPointData()
        if (parameters.none { it.type == "serving" } && position != null) {
            val serving = JSONObject(position.toString()).put("type", "serving")
                .put("rsrp", position.opt("rsrp_dbm")).put("rsrq", position.opt("rsrq_db"))
                .put("sinr", position.opt("sinr_db")).put("cid", position.opt("cell_id"))
                .put("seen_age_ms", 0).put("meas_age_ms", 0)
            parameters += DiagRecord(-1, now, serving)
        }
        val radioSim = parameters.filter { it.type == "serving" }.maxByOrNull { it.receivedAt }?.data?.diagSim() ?: 0
        val carriers = RootNrCarriers()
        parameters.filter { it.data.diagSim() == radioSim }.sortedBy { it.receivedAt }.forEach {
            if (it.type == "nr_ca_state") carriers.acceptCaState(it.data, it.receivedAt)
            else carriers.accept(it.data, it.receivedAt)
        }
        val indoor = index.indoorAt(time)
        val indoorSamples = indoor?.second?.firstOrNull()?.optLong("wall_time_ms", 0)?.takeIf { it > 0 }?.let { start ->
            index.servingSamplesBetween(start, time).mapNotNull { row ->
                val rsrp = row.data.optDouble("rsrp", Double.NaN)
                if (rsrp !in -160.0..-20.0) null else JSONObject()
                    .put("time_ms", row.time).put("rsrp_dbm", rsrp)
                    .put("rat", row.data.optString("rat"))
            }
        }.orEmpty()
        return base.copy(
            loading = false, time = time, position = position,
            signal = RootSignalState(RootDiagStatus.Running, parameters.sortedBy { it.id },
                nrCarriers = carriers.snapshot(now),
                hasModemPackets = parameters.isNotEmpty(), selectedSim = radioSim,
                simTagged = radioSim > 0, replayElapsedMs = now),
            route = index.routeRows(time).mapNotNull { it.data.toReplayMapPoint(it.id) },
            indoor = indoor,
            indoorSamples = indoorSamples,
            floorImage = indoor?.first?.let(index::indoorImage), error = null,
        )
    }
}

internal fun TaskReplayRow.toReplayRecord(now: Long, clockEnd: Long): DiagRecord {
    val data = JSONObject(data.toString())
    // The index normalizes mixed wall-clock and elapsed-clock input into one
    // playback timeline. Use that same timestamp for labels and ordering.
    data.put("t", time)
    if (category == "events" && data.optString("type") == "task_event") {
        data.put("type", "event").put("display_msg", data.optString("title"))
            .put("msg", data.optString("title")).put("event", data.optString("kind"))
            .put("timeline_event", true)
    }
    return DiagRecord(id, now - (clockEnd - time).coerceAtLeast(0), data, replayTime = time)
}

private fun replayScheduling(records: List<DiagRecord>): List<DiagRecord> = buildList {
    for (record in records) {
        val data = record.data
        val type = record.type
        if (type !in replaySchedulingTypes) continue
        val rat = if (type.startsWith("nr_")) "NR" else "LTE"
        val serving = records.filter {
            it.type == "serving" && it.data.optString("rat") == rat && it.data.diagSim() == data.diagSim()
        }.maxByOrNull { it.receivedAt }?.data
        val pci = data.optInt("pci", serving?.optInt("pci", -1) ?: -1)
        val channel = data.optInt(if (rat == "NR") "arfcn" else "earfcn", serving?.optInt("arfcn", -1) ?: -1)
        if (pci < 0 || channel < 0) continue
        fun keep(row: JSONObject, group: String) {
            val cc = row.optInt("cc", -1)
            if (cc !in 0..15) return
            val sample = JSONObject(row.toString()).put("type", "schedule_sample")
                .put("sim", data.diagSim()).put("rat", rat).put("group", group)
                .put("serving_pci", pci).put("serving_arfcn", channel)
                .put("dt_ms", data.optLong("dt_ms", -1)).put("tentative", data.optInt("tentative"))
            add(record.copy(data = sample))
        }
        if (type.endsWith("_csf")) {
            keep(data, type)
            continue
        }
        val rows = data.optJSONArray(if (type == "nr_pdsch") "recs" else "cc") ?: continue
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: continue
            when {
                type.endsWith("_ul_pwr") || type.startsWith("lte_pucch_") -> {
                    if (row.has("pusch_dbm")) keep(row, "$type:pusch")
                    if (row.has("pucch_dbm")) keep(row, "$type:pucch")
                }
                type == "lte_ul_tx" -> {
                    if (row.has("mcs_avg") || row.has("retx_pct")) keep(row, type)
                    if (row.has("pucch_dbm")) keep(row, "$type:pucch")
                }
                type == "nr_pdsch" -> {
                    if (row.has("bler_pct") || row.has("retx_pct") || row.has("phy_tb_mbps")) keep(row, type)
                }
                type == "lte_rank" -> {
                    if (row.has("rank_avg") || row.has("tx") || row.has("rx")) keep(row, type)
                }
                type.endsWith("_grants") -> {
                    if (data.optLong("dt_ms") > 0 && row.optLong("ul_grants", -1) >= 0 &&
                        row.optLong("dl_grants", -1) >= 0) keep(row, type)
                }
                row.optInt("tb") > 0 -> keep(row, type)
            }
        }
    }
}

private val replaySchedulingTypes = setOf(
    "nr_dl_sched", "nr_ul_sched", "nr_csf", "lte_csf", "nr_ul_pwr", "nr_pdsch",
    "lte_dl_sched", "lte_ul_sched", "lte_ul_pwr", "lte_ul_tx", "lte_pucch_power", "lte_pucch_tx",
    "lte_rank", "lte_grants", "nr_grants",
)

internal fun JSONObject.replayPointData(): JSONObject {
    val nested = optJSONObject("point")
    val result = JSONObject(toString())
    if (nested != null) {
        val keys = nested.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (!result.has(key) || result.isNull(key)) result.put(key, nested.opt(key))
        }
    }
    fun alias(target: String, vararg names: String) {
        if (result.has(target) && !result.isNull(target)) return
        names.firstOrNull { result.has(it) && !result.isNull(it) }?.let { result.put(target, result.opt(it)) }
    }
    alias("latitude", "lat")
    alias("longitude", "lon", "lng")
    alias("time_ms", "wall_time_ms", "timestamp_ms")
    alias("rsrp_dbm", "rsrp")
    alias("rsrq_db", "rsrq")
    alias("sinr_db", "sinr")
    alias("arfcn", "earfcn", "channel")
    return result
}

internal fun JSONObject.toReplayMapPoint(id: Long): MapPointRecord? {
    val point = replayPointData()
    val lat = point.optDouble("latitude", Double.NaN)
    val lon = point.optDouble("longitude", Double.NaN)
    if (!lat.isFinite() || !lon.isFinite() || lat !in -90.0..90.0 || lon !in -180.0..180.0) return null
    return MapPointRecord().also {
        it.id = id
        it.latitude = lat; it.longitude = lon
        it.timestamp = point.optLong("time_ms", point.optLong("wall_time_ms"))
        it.rsrp = point.optInt("rsrp_dbm", -999); it.rsrq = point.optInt("rsrq_db", -999); it.sinr = point.optInt("sinr_db", -999)
        it.pci = point.optInt("pci", -1); it.earfcn = point.optInt("arfcn", -1)
        it.cellId = point.optLong("cell_id", -1); it.tac = point.optInt("tac", -1)
        it.mcc = point.optInt("mcc", -1); it.mnc = point.optInt("mnc", -1)
        it.netType = point.optString("rat"); it.subscriptionId = point.optInt("subscription_id", -1)
        it.simSlot = point.optInt("sim_slot", -1)
    }
}
