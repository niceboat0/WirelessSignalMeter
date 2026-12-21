package com.craxiom.networksurvey.services

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.craxiom.networksurvey.Application
import com.craxiom.networksurvey.NetworkSurveyActivity
import com.craxiom.networksurvey.R
import com.craxiom.networksurvey.constants.NetworkSurveyConstants
import com.craxiom.networksurvey.db.SpeedTestDbHelper
import com.craxiom.networksurvey.db.SurveyTaskStore
import com.craxiom.networksurvey.model.SpeedTestRecord
import com.craxiom.networksurvey.model.SurveyEvent
import com.craxiom.networksurvey.ui.speedtest.SpeedResult
import com.craxiom.networksurvey.ui.speedtest.SpeedSample
import com.craxiom.networksurvey.ui.speedtest.SpeedTransport
import com.craxiom.networksurvey.ui.speedtest.formatRate
import com.craxiom.networksurvey.ui.speedtest.formatRateValue
import com.craxiom.networksurvey.ui.speedtest.formatTraffic
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.util.UUID
import kotlin.math.roundToInt

/**
 * Runs the quick speed test from the speed test screen (#117) as a dataSync foreground service,
 * so leaving the screen, opening the signal page or sending the app to the background no longer
 * cancels it. The screen only renders [state] and sends start / stop requests.
 *
 * Only an explicit user tap starts traffic; process recreation never resumes a run.
 */
class SpeedTestService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var execution: Job? = null
    private var notifier: Job? = null
    private var foregroundEntered = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var requestToken: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        try {
            Application.createNotificationChannel(this)
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(this, executionState.value),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            foregroundEntered = true
        } catch (error: RuntimeException) {
            Timber.w(error, "Unable to enter speed test foreground service")
            pendingRequest = null
            executionState.value = executionState.value.copy(phase = SpeedRunPhase.Finished,
                status = "无法启动测速服务，请返回前台重试")
            stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!foregroundEntered) return START_NOT_STICKY
        when {
            intent?.action == ACTION_STOP -> {
                val requested = intent.getStringExtra(EXTRA_TOKEN)
                if (requested != reservedToken || requestToken != null && requested != requestToken) {
                    if (execution == null && !executionState.value.busy) stopSelf()
                    return START_NOT_STICKY
                }
                if (execution != null) {
                    markStopping()
                    execution?.cancel()
                } else {
                    pendingRequest = null
                    executionState.value = executionState.value.copy(phase = SpeedRunPhase.Finished, status = "已停止")
                    stopSelf()
                }
            }
            intent?.action == ACTION_START && execution == null &&
                executionState.value.phase == SpeedRunPhase.Starting -> {
                requestToken = intent.getStringExtra(EXTRA_TOKEN)
                val request = pendingRequest.takeIf { requestToken == reservedToken }
                pendingRequest = null
                if (request == null) {
                    executionState.value = executionState.value.copy(phase = SpeedRunPhase.Finished,
                        status = "启动请求已失效，请重新开始")
                    stopSelf()
                    return START_NOT_STICKY
                }
                notifier?.cancel()
                notifier = scope.launch {
                    executionState.map { NotificationContent(it) }.distinctUntilChanged().conflate().collect {
                        refresh()
                        delay(NOTIFICATION_INTERVAL_MS)
                    }
                }
                // Assign before starting: a run that ends immediately must still clear `execution`.
                val job = scope.launch(start = CoroutineStart.LAZY) {
                    try {
                        acquireWakeLock()
                        SpeedRunner(hooksFactory(this@SpeedTestService), executionState).run(request)
                    } finally {
                        releaseWakeLock()
                        execution = null
                        notifier?.cancel()
                        // The runner reports Finished in the same main-thread step that reaches here,
                        // so no new run can have been reserved in between.
                        stopSelf()
                    }
                }
                execution = job
                job.start()
            }
            execution == null -> {
                if (executionState.value.busy) {
                    executionState.value = executionState.value.copy(phase = SpeedRunPhase.Finished, status = "启动已取消")
                }
                pendingRequest = null
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    /** Android 15+ caps dataSync services; stop cleanly instead of letting the system kill the app. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        markStopping("系统限制了后台测速时长")
        execution?.cancel()
        stopForegroundNow()
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        releaseWakeLock()
        stopForegroundNow()
        // A run that never started (or whose coroutine could not report) must not stay "busy" forever.
        if (executionState.value.busy) {
            pendingRequest = null
            executionState.value = executionState.value.copy(phase = SpeedRunPhase.Finished, status = "测速服务已停止")
        }
        super.onDestroy()
    }

    private fun refresh() {
        if (!foregroundEntered) return
        getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification(this, executionState.value))
    }

    private fun stopForegroundNow() {
        if (!foregroundEntered) return
        foregroundEntered = false
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    }

    private fun acquireWakeLock() {
        val power = getSystemService(PowerManager::class.java) ?: return
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:speed-test").apply {
            setReferenceCounted(false)
            // Cover the requested duration and repeats, including connection/cleanup slack.
            // Android's dataSync quota still applies and is handled by onTimeout.
            val request = executionState.value.request
            val seconds = request?.seconds ?: 180
            val repeats = request?.repeats ?: 1
            val interval = request?.intervalSeconds ?: 0
            acquire((repeats * (seconds.toLong() + 360L) + (repeats - 1) * interval.toLong() + 60L) * 1_000L)
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    /** What the notification shows; samples only change it when the displayed text would change. */
    private data class NotificationContent(val phase: SpeedRunPhase, val status: String, val rate: String?, val index: Int) {
        constructor(state: SpeedRunState) : this(state.phase, state.status,
            (state.result?.average ?: state.sample?.bitsPerSecond)?.let(::formatRateValue), state.index)
    }

    /** Persists records and task events exactly like the former in-screen test did. */
    private class DefaultHooks(private val context: Context) : SpeedRunHooks {
        private var taskId: String? = null

        override suspend fun begin(request: SpeedRunRequest) {
            // Capture once: task switches during a request must not steal its eventual result.
            taskId = withContext(Dispatchers.IO) { SurveyTaskStore.get(context).observationTask()?.id }
            event("speed_start", "测速开始", "${request.server.protocol.name} · 默认网络路由 · ${request.repeats} 次")
        }

        override suspend fun transfer(request: SpeedRunRequest, report: (SpeedSample) -> Unit): SpeedResult =
            SpeedTransport(request.server).use { client ->
                if (!request.upload) client.download(requireNotNull(request.seconds), request.ignoreSeconds, request.streams, report)
                else if (request.timed) client.uploadFor(requireNotNull(request.seconds), request.ignoreSeconds,
                    requireNotNull(request.uploadMegabytes) * 1_000_000L, request.streams, report)
                else client.upload(requireNotNull(request.uploadMegabytes) * 1_000_000L, request.ignoreSeconds, request.streams, report)
            }

        override suspend fun save(request: SpeedRunRequest, index: Int, reading: SpeedResult) {
            withContext(Dispatchers.IO) {
                SpeedTestDbHelper.getInstance(context).insert(SpeedTestRecord().apply {
                    taskId = this@DefaultHooks.taskId
                    time = System.currentTimeMillis()
                    serverType = request.server.protocol.name
                    serverUrl = request.server.endpoint(request.upload).substringBefore('?')
                    if (request.upload) uploadSpeed = reading.average else downloadSpeed = reading.average
                    dataSize = reading.totalBytes
                    duration = reading.seconds.roundToInt().coerceAtLeast(1)
                    isContinuous = request.repeats > 1
                })
            }
            event("speed_result", "测速完成（第 $index 次）",
                "${if (request.upload) "上传" else "下载"} · ${formatRate(reading.average)} · " +
                    "${formatTraffic(reading.totalBytes)} · 忽略 ${request.ignoreSeconds} 秒 · 默认网络路由")
        }

        override suspend fun event(kind: String, title: String, detail: String) {
            withContext(Dispatchers.IO) {
                val id = taskId ?: return@withContext
                SurveyTaskStore.get(context).append(SurveyEvent(
                    UUID.randomUUID().toString(), id, System.currentTimeMillis(),
                    SystemClock.elapsedRealtime(), SurveyTaskStore.CLOCK_ID, "speedtest", kind, title, detail,
                ))
            }
        }
    }

    companion object {
        private const val ACTION_START = "com.craxiom.networksurvey.SPEED_TEST_START"
        internal const val ACTION_STOP = "com.craxiom.networksurvey.SPEED_TEST_STOP"
        private const val EXTRA_TOKEN = "request_token"
        /** Own id: the capture / test-plan notification (id 1) has an independent lifecycle. */
        internal const val NOTIFICATION_ID = 4
        private const val NOTIFICATION_INTERVAL_MS = 1_000L

        private val executionState = MutableStateFlow(SpeedRunState())
        private var pendingRequest: SpeedRunRequest? = null
        private var reservedToken: String? = null

        /** Process-wide state of the one quick speed test; the screen collects it. */
        internal val state: StateFlow<SpeedRunState> = executionState.asStateFlow()

        @VisibleForTesting
        internal var hooksFactory: (Context) -> SpeedRunHooks = { DefaultHooks(it.applicationContext) }

        /** Returns null when the run was handed to the service, otherwise why it was refused. */
        @Synchronized
        internal fun start(context: Context, request: SpeedRunRequest): String? {
            if (executionState.value.busy) return "已有测速正在进行"
            if (TestPlanService.state.value.busy) return "测试计划正在执行，请先停止"
            pendingRequest = request
            reservedToken = UUID.randomUUID().toString()
            executionState.value = SpeedRunState(SpeedRunPhase.Starting, request, status = "正在连接",
                revision = executionState.value.revision)
            return try {
                context.startForegroundService(Intent(context, SpeedTestService::class.java)
                    .setAction(ACTION_START).putExtra(EXTRA_TOKEN, reservedToken))
                null
            } catch (_: RuntimeException) {
                pendingRequest = null
                "无法启动测速服务，请返回前台重试".also {
                    executionState.value = executionState.value.copy(phase = SpeedRunPhase.Finished, status = it)
                }
            }
        }

        internal fun stop(context: Context) {
            if (!executionState.value.busy) return
            markStopping()
            try { context.startService(stopIntent(context)) }
            catch (_: RuntimeException) {
                executionState.value = executionState.value.copy(status = "停止请求未发送，请稍后重试")
            }
        }

        internal fun stopIntent(context: Context): Intent = Intent(context, SpeedTestService::class.java)
            .setAction(ACTION_STOP).putExtra(EXTRA_TOKEN, reservedToken)

        private fun markStopping(status: String = "正在停止") {
            val current = executionState.value
            if (current.busy) executionState.value = current.copy(phase = SpeedRunPhase.Stopping, status = status)
        }

        @VisibleForTesting
        internal fun resetForTest() {
            pendingRequest = null
            reservedToken = null
            executionState.value = SpeedRunState()
            hooksFactory = { DefaultHooks(it.applicationContext) }
        }

        private fun notification(context: Context, state: SpeedRunState): Notification {
            val rate = (state.result?.average ?: state.sample?.bitsPerSecond)?.let(::formatRate)
            val text = listOfNotNull(state.status.takeIf { it.isNotBlank() }, rate).joinToString(" · ")
            return NotificationCompat.Builder(context, NetworkSurveyConstants.NOTIFICATION_CHANNEL_ID).apply {
                setSmallIcon(R.drawable.ic_speed_test)
                setContentTitle(context.getString(R.string.speed_test_notification))
                if (text.isNotEmpty()) setContentText(text)
                if (state.total > 1) setProgress(state.total, (state.index - 1).coerceAtLeast(0), false)
                else setProgress(0, 0, state.busy)
                setContentIntent(PendingIntent.getActivity(context, 0,
                    Intent(context, NetworkSurveyActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
                setCategory(NotificationCompat.CATEGORY_PROGRESS)
                setOngoing(true)
                setSilent(true)
                setOnlyAlertOnce(true)
                setPriority(NotificationCompat.PRIORITY_LOW)
                setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                addAction(0, context.getString(R.string.speed_test_stop), PendingIntent.getService(context, 3,
                    stopIntent(context), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
            }.build()
        }
    }
}
