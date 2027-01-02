package com.craxiom.networksurvey.ui.rootdiag

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper
import android.os.SystemClock
import com.craxiom.networksurvey.model.SurveyLocationMode
import com.craxiom.networksurvey.db.TaskDiagnosticArchive
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import com.craxiom.networksurvey.model.CellularRecordWrapper
import com.craxiom.networksurvey.model.NetworkTechnologyInfo
import com.craxiom.networksurvey.ui.cellular.baidumap.mapServingCell
import com.craxiom.networksurvey.ui.cellular.baidumap.toStationInfo
import org.json.JSONObject
import android.telephony.SubscriptionManager

/**
 * One location request owned by the recording session.
 * It keeps running after the map screen pauses. Updates stop only when the session does.
 * CQT uses the latest fix only as optional metadata on a floor-plan tap.
 */
internal class RecordingLocationFeed(context: Context) {
    private val app = context.applicationContext
    private val manager = app.getSystemService(LocationManager::class.java)
    private val callbacks by lazy {
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "recording-location").apply { isDaemon = true }
        }
    }
    private var listener: LocationListener? = null
    private var taskId: String = ""
    private var clockId: String = ""
    @Volatile private var latest: RecordedFix? = null
    private val generation = AtomicLong()

    fun start(taskId: String, clockId: String, onFix: (RecordedFix) -> Unit) {
        stop()
        val session = generation.get()
        this.taskId = taskId
        this.clockId = clockId
        val locationManager = manager ?: return
        if (!permitted()) return
        val order = providerOrder(
            providerEnabled(locationManager, LocationManager.GPS_PROVIDER),
            providerEnabled(locationManager, LocationManager.FUSED_PROVIDER),
            providerEnabled(locationManager, LocationManager.NETWORK_PROVIDER),
        )
        if (order.isEmpty()) return
        val next = LocationListener { location ->
            if (generation.get() != session) return@LocationListener
            val fix = location.toRecordedFix(taskId, clockId) ?: return@LocationListener
            latest = fix
            callbacks.execute {
                if (generation.get() == session)
                    runCatching { onFix(fix) }.onFailure { Timber.w(it, "Could not record location") }
            }
        }
        for (provider in order) {
            try {
                // minTime is a lower hint. A 1 second request is not a delivered 1 Hz track.
                locationManager.requestLocationUpdates(
                    provider,
                    RECORDING_LOCATION_INTERVAL_MS,
                    RECORDING_LOCATION_MIN_DISTANCE_M,
                    next,
                    Looper.getMainLooper(),
                )
                listener = next
                return
            } catch (_: SecurityException) {
                return
            } catch (_: IllegalArgumentException) {
                continue
            } catch (error: RuntimeException) {
                Timber.w(error, "Could not request recording location")
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun cachedFixes(): List<RecordedFix> {
        val locationManager = manager ?: return emptyList()
        if (!permitted() || taskId.isEmpty() || clockId.isEmpty()) return emptyList()
        return listOf(
            LocationManager.GPS_PROVIDER,
            LocationManager.FUSED_PROVIDER,
            LocationManager.NETWORK_PROVIDER,
        ).mapNotNull { provider ->
            runCatching { locationManager.getLastKnownLocation(provider)?.toRecordedFix(taskId, clockId) }.getOrNull()
        }
    }

    /** The newest fix already delivered to this session, or a qualified cached fix. */
    fun latestFix(): RecordedFix? {
        val current = latest?.takeIf { it.taskId == taskId }
        return current ?: selectCachedFix(cachedFixes())
    }

    fun stop() {
        generation.incrementAndGet()
        listener?.let { current -> runCatching { manager?.removeUpdates(current) } }
        listener = null
        latest = null
    }

    private fun permitted(): Boolean =
        app.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun providerEnabled(locationManager: LocationManager, provider: String): Boolean =
        runCatching { locationManager.isProviderEnabled(provider) }.getOrDefault(false)
}

private fun Location.toRecordedFix(taskId: String, clockId: String): RecordedFix? {
    if (!latitude.isFinite() || !longitude.isFinite()) return null
    if (latitude !in -90.0..90.0 || longitude !in -180.0..180.0) return null
    val elapsed = elapsedRealtimeNanos / 1_000_000L
    return RecordedFix(
        latitude = latitude,
        longitude = longitude,
        altitudeM = if (hasAltitude()) altitude else null,
        accuracyM = if (hasAccuracy()) accuracy.toDouble() else null,
        speedMps = if (hasSpeed()) speed.toDouble() else null,
        provider = provider,
        ageMs = SystemClock.elapsedRealtime() - elapsed,
        wallTimeMs = time.takeIf { it > 0L } ?: System.currentTimeMillis(),
        elapsedRealtimeMs = elapsed,
        clockId = clockId,
        taskId = taskId,
        satelliteCount = satelliteCount(),
    )
}

/** GPS_PROVIDER exposes this legacy Bundle extra on devices that have a GNSS fix. */
private fun Location.satelliteCount(): Int? {
    val values = extras ?: return null
    return listOf("satellites", "satellite_count", "satelliteCount", "num_sats", "used_in_fix")
        .firstNotNullOfOrNull { key ->
            if (!values.containsKey(key)) null else runCatching { values.getInt(key) }.getOrNull()
                ?: values.getString(key)?.toIntOrNull()
        }
        ?.takeIf { it in 0..65535 }
}

internal class RecordingLocationCoordinator(
    private val sidecar: RecordingLocationSidecar,
    private val feed: RecordingLocationFeed,
    private val recallMode: (String) -> SurveyLocationMode?,
    private val clockId: () -> String,
    private val floorPlans: CqtFloorPlanLibrary,
) {
    private var activeTaskId: String? = null
    private val androidSamples = java.util.concurrent.ConcurrentHashMap<Int, Pair<Long, com.craxiom.networksurvey.model.StationInfo>>()

    fun onTaskStarted(taskId: String, directory: File) {
        if (activeTaskId == taskId) return
        activeTaskId?.let(::onTaskFinished)
        if (sidecar.isAccepting()) {
            Timber.w("Location sidecar was still open")
            return
        }
        val mode = recallMode(taskId) ?: return
        val clock = clockId()
        val stored = if (mode == SurveyLocationMode.CQT) floorPlans.recall(taskId) else null
        try {
            if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Unable to create task location directory")
            sidecar.useDirectory(directory)
            sidecar.open(taskId, mode, clock, stored?.plan ?: CqtFloorPlan.blank(), stored?.image)
        } catch (error: Exception) {
            Timber.w(error, "Could not open location sidecar")
            throw error
        }
        activeTaskId = taskId
        androidSamples.clear()
        feed.start(taskId, clock) { fix ->
            if (mode == SurveyLocationMode.DT) sidecar.accept(fix)
        }
        if (mode != SurveyLocationMode.CQT) return
        val plan = stored?.plan ?: CqtFloorPlan.blank()
        CqtFloorMarks.bind(
            plan = plan,
            onMark = { point ->
                val target = SimSelection.target.value
                val sample = target.subscriptionId?.let(androidSamples::get)
                    ?: androidSamples.values.singleOrNull()?.takeIf { target.count <= 1 }
                val fallback = sample?.takeIf { shouldUseAndroidCqtFallback(point.signalSource) &&
                    point.elapsedRealtimeMs - it.first in 0..5_000
                }?.second?.takeIf { point.rsrpDbm == null }
                val stored = point.copy(clockId = clock, taskId = taskId, gnss = feed.latestFix(),
                    floorId = CqtFloorMarks.floor.value.floorId,
                    floorRevision = CqtFloorMarks.floor.value.revision,
                    rsrpDbm = point.rsrpDbm?.takeIf { it in -160.0..-20.0 } ?: fallback?.rsrp?.toDouble(),
                    rat = point.rat ?: fallback?.networkType,
                    rsrqDb = point.rsrqDb ?: fallback?.rsrq?.takeIf { it in -45..10 },
                    sinrDb = point.sinrDb ?: fallback?.sinr?.takeIf { it in -40..50 })
                if (stored.signalSource == "diag" && stored.rsrpDbm == null) {
                    Timber.i("cqt_mark signal_source=diag_unavailable task=%s", taskId.take(16))
                } else {
                    Timber.i("cqt_mark signal_source=%s task=%s", stored.signalSource ?: "unknown", taskId.take(16))
                }
                stored.takeIf { sidecar.mark(it) }
            },
            onUndo = { sidecar.undo() },
            onReplaceFloor = { next, image -> sidecar.replaceFloor(next, image) },
            onLayer = { layer -> sidecar.updateLayer(layer) },
        )
    }

    fun onTaskFinished(taskId: String) {
        if (activeTaskId != taskId) return
        sidecar.stopAccepting()
        feed.stop()
        CqtFloorMarks.clear()
        try { sidecar.finish("task-${sanitizeTaskId(taskId)}") }
        finally { activeTaskId = null }
    }

    fun latestFix(taskId: String): RecordedFix? =
        if (activeTaskId == taskId) feed.latestFix()?.takeIf { it.taskId == taskId } else null

    fun recordCellularBatch(taskId: String, records: List<CellularRecordWrapper>, subscriptionId: Int) {
        if (activeTaskId != taskId) return
        val wrapper = records.mapServingCell() ?: return
        val station = wrapper.toStationInfo() ?: return
        if (station.rsrp in -160..-20) {
            androidSamples[subscriptionId] = android.os.SystemClock.elapsedRealtime() to station
        } else androidSamples.remove(subscriptionId)
        val fix = feed.latestFix()?.takeIf { it.taskId == taskId && it.qualified() }
        val slot = runCatching { SubscriptionManager.getSlotIndex(subscriptionId) }.getOrDefault(-1).takeIf { it >= 0 }
        TaskDiagnosticArchive.append(taskId, JSONObject().put("type", "android_map_sample")
            .put("source", "android").put("task_id", taskId).put("clock_id", clockId())
            .put("time_ms", System.currentTimeMillis()).put("elapsed_ms", android.os.SystemClock.elapsedRealtime())
            .put("subscription_id", subscriptionId).put("sim_slot", slot ?: JSONObject.NULL)
            .put("rat", station.networkType).put("cell_id", station.cellId).put("gnb_id", station.gnbId)
            .put("pci", station.pci).put("arfcn", station.earfcn).put("tac", station.tac)
            .put("mcc", station.mcc).put("mnc", station.mnc)
            .put("rsrp_dbm", station.rsrp.takeIf { it in -160..-20 } ?: JSONObject.NULL)
            .put("sinr_db", station.sinr.takeIf { it in -40..50 } ?: JSONObject.NULL)
            .put("rsrq_db", station.rsrq.takeIf { it in -45..10 } ?: JSONObject.NULL)
            .put("latitude", fix?.latitude ?: JSONObject.NULL).put("longitude", fix?.longitude ?: JSONObject.NULL)
            .put("location_age_ms", fix?.ageMs ?: JSONObject.NULL)
            .put("location_accuracy_m", fix?.accuracyM ?: JSONObject.NULL)
            .put("location_provider", fix?.provider ?: JSONObject.NULL))
    }

    fun recordNetworkType(taskId: String, state: NetworkTechnologyInfo, subscriptionId: Int) {
        if (activeTaskId != taskId) return
        TaskDiagnosticArchive.append(taskId, JSONObject().put("type", "android_network_state")
            .put("source", "android").put("task_id", taskId).put("clock_id", clockId())
            .put("time_ms", System.currentTimeMillis()).put("elapsed_ms", android.os.SystemClock.elapsedRealtime())
            .put("subscription_id", subscriptionId)
            .put("sim_slot", runCatching { SubscriptionManager.getSlotIndex(subscriptionId) }.getOrDefault(-1))
            .put("registration_lost", state.registrationLost).put("data_rat", state.dataDisplay)
            .put("voice_bearer", state.voiceDisplay).put("plmn", state.registeredPlmn ?: JSONObject.NULL))
    }

    fun discard() {
        feed.stop()
        sidecar.discard()
        activeTaskId = null
    }
}
