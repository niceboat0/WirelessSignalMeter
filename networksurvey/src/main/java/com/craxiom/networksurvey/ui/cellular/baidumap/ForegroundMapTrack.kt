package com.craxiom.networksurvey.ui.cellular.baidumap

import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper
import android.os.SystemClock
import android.telephony.SubscriptionManager
import com.craxiom.networksurvey.db.MapPointDbHelper
import com.craxiom.networksurvey.db.SurveyTaskStore
import com.craxiom.networksurvey.db.recallSurveyLocationMode
import com.craxiom.networksurvey.listeners.ICellularSurveyRecordListener
import com.craxiom.networksurvey.model.CellularRecordWrapper
import com.craxiom.networksurvey.model.MapPointRecord
import com.craxiom.networksurvey.model.NetworkTechnologyInfo
import com.craxiom.networksurvey.model.ObservedCell
import com.craxiom.networksurvey.model.ObservedCellEvents
import com.craxiom.networksurvey.model.ObservedServiceEvents
import com.craxiom.networksurvey.model.ObservedServiceState
import com.craxiom.networksurvey.model.StationInfo
import com.craxiom.networksurvey.services.NetworkSurveyService
import com.craxiom.networksurvey.ui.rootdiag.DiagMapFeed
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.util.concurrent.atomic.AtomicLong

internal object MapTrack {
    private val lock = Mutex()
    private val generation = AtomicLong()
    private val revisionState = MutableStateFlow(0L)
    val revision = revisionState.asStateFlow()
    val currentGeneration: Long get() = generation.get()

    fun isEnabled(@Suppress("UNUSED_PARAMETER") context: Context) = true

    fun setEnabled(@Suppress("UNUSED_PARAMETER") context: Context, @Suppress("UNUSED_PARAMETER") enabled: Boolean) {
        generation.incrementAndGet()
    }

    suspend fun clear(context: Context) = withContext(Dispatchers.IO) {
        lock.withLock {
            MapPointDbHelper.getInstance(context).deleteAll()
            generation.incrementAndGet()
            revisionState.update { it + 1 }
        }
    }

    suspend fun clearTransient(context: Context) = withContext(Dispatchers.IO) {
        lock.withLock {
            val deleted = MapPointDbHelper.getInstance(context).deleteUnassigned()
            generation.incrementAndGet()
            revisionState.update { it + 1 }
            Timber.i("map_track transient_points_cleared count=%d", deleted)
        }
    }

    suspend fun save(context: Context, point: MapPointRecord, sampleGeneration: Long): Boolean =
        withContext(Dispatchers.IO) {
            lock.withLock {
                if (!isEnabled(context) || generation.get() != sampleGeneration) return@withLock false
                val saved = MapPointDbHelper.getInstance(context).insert(point) >= 0
                if (saved) revisionState.update { it + 1 }
                saved
            }
        }
}

internal class ForegroundMapTrack(context: Context, private val scope: CoroutineScope) {
    private val app = context.applicationContext
    private var connection: NetworkSurveyService? = null
    private var listener: ICellularSurveyRecordListener? = null
    private var writer: Job? = null
    private var gpsListener: LocationListener? = null
    @Volatile private var foregroundFix: Location? = null
    @Volatile private var latestPoint: MapPointRecord? = null
    @Volatile private var tasks: SurveyTaskStore? = null
    private sealed interface Capture {
        val generation: Long
        val mission: String?

        data class Cell(
            val cell: ObservedCell,
            override val generation: Long,
            override val mission: String?,
        ) : Capture

        data class Service(
            val state: ObservedServiceState,
            override val generation: Long,
            override val mission: String?,
        ) : Capture

        data class Tick(
            val point: MapPointRecord,
            override val generation: Long,
            override val mission: String?,
        ) : Capture
    }

    fun attach(service: NetworkSurveyService) {
        if (connection === service) return
        detach()
        connection = service
        val manager = app.getSystemService(LocationManager::class.java)
        val gps = LocationListener { location ->
            val previous = foregroundFix
            if (location.isRecent() && (previous == null || !previous.isRecent() ||
                    !previous.hasAccuracy() || location.accuracy <= previous.accuracy * 2)
            ) foregroundFix = location
        }
        gpsListener = gps
        for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.FUSED_PROVIDER)) {
            try {
                manager?.getLastKnownLocation(provider)?.let(gps::onLocationChanged)
                manager?.requestLocationUpdates(provider, 2_000L, 0f, gps, Looper.getMainLooper())
            } catch (_: SecurityException) {
                // Location is optional until permission is granted.
            } catch (_: IllegalArgumentException) {
                // The device may lack this provider.
            }
        }
        val samples = Channel<Capture>(64)
        val throttle = MapTickThrottle(1_000L)
        val tickJob = scope.launch {
            while (isActive) {
                delay(1_000L)
                val point = latestPoint ?: continue
                val currentTask = tasks?.observationTask()
                if ((point.taskId?.isNotBlank() == true && currentTask?.id != point.taskId) ||
                    currentTask?.let { recallSurveyLocationMode(app, it.id) } == com.craxiom.networksurvey.model.SurveyLocationMode.CQT ||
                    System.currentTimeMillis() - point.timestamp !in 0..10_000L) {
                    latestPoint = null
                    continue
                }
                val nowElapsed = SystemClock.elapsedRealtime()
                val choice = MapPointSourcePolicy.choose(
                    diagRunning = DiagMapFeed.running,
                    diag = DiagMapFeed.servingStation()?.toMapSample(MapPointSource.Diag),
                    android = point.toAndroidSample(),
                    nowElapsedMs = nowElapsed,
                ) ?: continue
                // Time-throttled and de-duplicated: an unchanged sample is not written again.
                if (!throttle.shouldWrite(nowElapsed, choice.sample)) continue
                samples.trySend(
                    Capture.Tick(
                        point = pointForTick(point, choice),
                        generation = MapTrack.currentGeneration,
                        mission = point.missionId,
                    ),
                )
            }
        }
        writer = scope.launch {
            val store = try { withContext(Dispatchers.IO) { SurveyTaskStore.get(app) } }
            catch (error: android.database.SQLException) {
                Timber.w(error, "Could not open survey tasks")
                return@launch
            }
            tasks = store
            var cellEvents = ObservedCellEvents()
            var serviceEvents = ObservedServiceEvents()
            var savedGeneration: Long? = null
            for (sample in samples) {
                if (savedGeneration != sample.generation) {
                    cellEvents = ObservedCellEvents()
                    serviceEvents = ObservedServiceEvents()
                    savedGeneration = sample.generation
                }
                try {
                    when (sample) {
                        is Capture.Cell -> if (sample.cell.taskId.isNotBlank()) withContext(Dispatchers.IO) {
                            store.bindMission(sample.cell.taskId, sample.mission)
                            cellEvents.accept(sample.cell).forEach(store::append)
                        }
                        is Capture.Service -> if (sample.state.taskId.isNotBlank()) withContext(Dispatchers.IO) {
                            store.bindMission(sample.state.taskId, sample.mission)
                            serviceEvents.accept(sample.state).forEach(store::append)
                        }
                        is Capture.Tick -> Unit
                    }
                } catch (error: android.database.SQLException) {
                    Timber.w(error, "Could not save survey event")
                }
                val point = (sample as? Capture.Tick)?.point ?: continue
                try { MapTrack.save(app, point, sample.generation) }
                catch (error: android.database.SQLException) {
                    Timber.w(error, "Could not save map point")
                }
            }
        }.also { job -> job.invokeOnCompletion { samples.close() } }
        val recordListener = object : ICellularSurveyRecordListener {
            override fun onCellularBatch(cellularGroup: List<CellularRecordWrapper>, subscriptionId: Int) {
                val generation = MapTrack.currentGeneration
                if (!MapTrack.isEnabled(app)) return
                val station = cellularGroup.mapServingCell()?.toStationInfo() ?: return
                val task = try { tasks?.observationTask() } catch (error: android.database.SQLException) {
                    Timber.w(error, "Could not start survey task")
                    null
                }
                val taskId = task?.id.orEmpty()
                val indoor = task?.let { recallSurveyLocationMode(app, it.id) } == com.craxiom.networksurvey.model.SurveyLocationMode.CQT
                val now = SystemClock.elapsedRealtimeNanos()
                val stamp = System.currentTimeMillis()
                val slot = SubscriptionManager.getSlotIndex(subscriptionId).takeIf { it >= 0 }
                val rat = if (station.networkType in setOf("NR", "5G")) "NR" else "LTE"
                val cell = ObservedCell(taskId, subscriptionId, slot, stamp, now / 1_000_000,
                    SurveyTaskStore.CLOCK_ID, rat, station.cellId.takeIf { it > 0 },
                    station.pci.takeIf { it in 0..1007 }, station.earfcn.takeIf { it >= 0 },
                    "${station.mcc}-${station.mnc}".takeIf { station.mcc > 0 })
                val location = listOfNotNull(foregroundFix, service.primaryLocationListener?.latestLocation)
                    .filter { now - it.elapsedRealtimeNanos in 0..10_000_000_000L &&
                        BaiduMapArea.isValid(it.latitude, it.longitude) }
                    .minByOrNull { if (it.hasAccuracy()) it.accuracy else Float.MAX_VALUE }
                val mission = service.missionIdForRecords.takeIf { service.isMissionSessionActive }
                val point = if (indoor || location == null || station.rsrp !in -160..-20 && station.sinr !in -40..50) null
                else MapPointRecord().apply {
                    this.taskId = taskId.ifBlank { null }
                    missionId = mission
                    this.subscriptionId = subscriptionId
                    timestamp = stamp
                    elapsedRealtimeMs = cell.elapsedMs
                    clockId = cell.clockId
                    locationAgeMs = (now - location.elapsedRealtimeNanos) / 1_000_000
                    locationAccuracyM = if (location.hasAccuracy()) location.accuracy else -1f
                    locationProvider = location.provider
                    latitude = location.latitude
                    longitude = location.longitude
                    rsrp = station.rsrp
                    sinr = station.sinr
                    rsrq = station.rsrq
                    gnbId = station.gnbId
                    cellId = station.cellId
                    sectorId = station.sectorId
                    pci = station.pci
                    earfcn = station.earfcn
                    mcc = station.mcc
                    mnc = station.mnc
                    tac = station.tac
                    simSlot = slot ?: -1
                    netType = station.networkType
                    remark = "自动打点"
                }
                latestPoint = point
                samples.trySend(Capture.Cell(cell, generation, mission))
            }

            override fun onNetworkType(technologyInfo: NetworkTechnologyInfo, subscriptionId: Int) {
                val generation = MapTrack.currentGeneration
                if (!MapTrack.isEnabled(app)) return
                val task = try { tasks?.observationTask() } catch (error: android.database.SQLException) {
                    Timber.w(error, "Could not start survey task")
                    null
                }
                val taskId = task?.id.orEmpty()
                val now = SystemClock.elapsedRealtimeNanos()
                val slot = SubscriptionManager.getSlotIndex(subscriptionId).takeIf { it >= 0 }
                val state = ObservedServiceState(
                    taskId, subscriptionId, slot, System.currentTimeMillis(), now / 1_000_000,
                    SurveyTaskStore.CLOCK_ID, technologyInfo.registrationLost, technologyInfo.dataDisplay,
                    technologyInfo.voiceDisplay, technologyInfo.registeredPlmn?.takeIf { it.isNotBlank() },
                )
                val mission = service.missionIdForRecords.takeIf { service.isMissionSessionActive }
                samples.trySend(Capture.Service(state, generation, mission))
            }
        }
        listener = recordListener
        service.registerCellularSurveyRecordListener(recordListener)
        service.runSingleCellularScan()
        writer?.invokeOnCompletion { tickJob.cancel() }
    }

    fun detach() {
        gpsListener?.let { app.getSystemService(LocationManager::class.java)?.removeUpdates(it) }
        gpsListener = null
        foregroundFix = null
        latestPoint = null
        writer?.cancel()
        writer = null
        listener?.let { connection?.unregisterCellularSurveyRecordListener(it) }
        listener = null
        connection = null
    }

    private fun pointForTick(base: MapPointRecord, choice: MapSampleChoice): MapPointRecord {
        val sample = choice.sample
        val nowElapsed = SystemClock.elapsedRealtimeNanos()
        val nowWall = System.currentTimeMillis()
        val fix = foregroundFix?.takeIf {
            it.isRecent() && BaiduMapArea.isValid(it.latitude, it.longitude)
        }
        return MapPointRecord().apply {
            taskId = base.taskId
            missionId = base.missionId
            subscriptionId = base.subscriptionId
            timestamp = nowWall
            elapsedRealtimeMs = nowElapsed / 1_000_000L
            clockId = base.clockId
            locationAgeMs = if (fix != null) {
                (nowElapsed - fix.elapsedRealtimeNanos) / 1_000_000L
            } else {
                base.locationAgeMs + (nowWall - base.timestamp).coerceAtLeast(0L)
            }
            locationAccuracyM = fix?.takeIf { it.hasAccuracy() }?.accuracy ?: base.locationAccuracyM
            locationProvider = fix?.provider ?: base.locationProvider
            latitude = fix?.latitude ?: base.latitude
            longitude = fix?.longitude ?: base.longitude
            rsrp = sample.rsrp
            sinr = sample.sinr
            rsrq = sample.rsrq
            gnbId = sample.gnbId
            cellId = sample.cellId
            sectorId = sample.sectorId
            pci = sample.pci
            earfcn = sample.earfcn
            mcc = sample.mcc
            mnc = sample.mnc
            tac = sample.tac
            simSlot = base.simSlot
            netType = sample.netType ?: base.netType
            remark = choice.remark
        }
    }

    /** The Android CellInfo values captured with this base point; elapsedRealtimeMs identifies the sample. */
    private fun MapPointRecord.toAndroidSample() = MapSignalSample(
        source = MapPointSource.Android, updatedAtMs = elapsedRealtimeMs, netType = netType,
        rsrp = rsrp, sinr = sinr, rsrq = rsrq, cellId = cellId, gnbId = gnbId, sectorId = sectorId,
        pci = pci, earfcn = earfcn, mcc = mcc, mnc = mnc, tac = tac,
    )
}

internal fun StationInfo.toMapSample(source: MapPointSource) = MapSignalSample(
    source = source, updatedAtMs = timestamp, netType = networkType,
    rsrp = rsrp, sinr = sinr, rsrq = rsrq, cellId = cellId, gnbId = gnbId, sectorId = sectorId,
    pci = pci, earfcn = earfcn, mcc = mcc, mnc = mnc, tac = tac,
)
