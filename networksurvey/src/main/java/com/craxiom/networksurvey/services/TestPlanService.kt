package com.craxiom.networksurvey.services

import android.app.Application
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import com.craxiom.networksurvey.db.*
import com.craxiom.networksurvey.model.*
import com.craxiom.networksurvey.ui.rootdiag.QmdlPhase
import com.craxiom.networksurvey.ui.rootdiag.RootDiagViewModel
import com.craxiom.networksurvey.ui.rootdiag.RootDiagViewModelStore
import com.craxiom.networksurvey.ui.rootdiag.SignalCsvConfig
import com.craxiom.networksurvey.ui.rootdiag.SimSelection
import com.craxiom.networksurvey.ui.rootdiag.TaskRecordingFormat
import com.craxiom.networksurvey.ui.speedtest.*
import com.craxiom.networksurvey.util.DiagJournal
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import timber.log.Timber
import java.util.UUID
import kotlin.math.roundToInt

/** Only an explicit foreground user action starts traffic; process recreation never resumes it. */
class TestPlanService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var execution: Job? = null
    private var foregroundEntered = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var wakeLockRenewal: Job? = null
    private var terminalState: TestExecutionState? = null
    private var destroyed = false
    private var requestToken: String? = null

    private fun publish(next: TestExecutionState) {
        if (next.phase == TestExecutionPhase.Finished && !destroyed) {
            terminalState = next
            executionState.value = next.copy(phase = TestExecutionPhase.Finalizing)
        } else {
            executionState.value = if (executionState.value.phase == TestExecutionPhase.Stopping &&
                next.phase !in setOf(TestExecutionPhase.Finalizing, TestExecutionPhase.Finished)) {
                next.copy(phase = TestExecutionPhase.Stopping)
            } else next
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        try {
            CaptureServiceNotification.startTest(this, LongRecordingPolicy.testPlanServiceType(android.os.Build.VERSION.SDK_INT))
            foregroundEntered = true
        } catch (error: RuntimeException) {
            Timber.w(error, "Unable to enter test-plan foreground service")
            publish(TestExecutionState(TestExecutionPhase.Finished,
                outcome = TestRunOutcome.Failed, detail = "无法启动测试服务，请返回前台重试"))
            stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!foregroundEntered) return START_NOT_STICKY
        if (intent?.action == ACTION_STOP) {
            val requested = intent.getStringExtra(EXTRA_TOKEN)
            if (requested != reservedToken || requestToken != null && requested != requestToken) {
                if (execution == null && !executionState.value.busy) stopSelf()
                return START_NOT_STICKY
            }
            if (execution != null) {
                executionState.value = executionState.value.copy(phase = TestExecutionPhase.Stopping)
                execution?.cancel(TestExecutionCancellation("用户结束测试", TestRunOutcome.Cancelled, userRequested = true))
            } else {
                pendingPlan = null
                publish(executionState.value.copy(phase = TestExecutionPhase.Finished,
                    outcome = TestRunOutcome.Cancelled, detail = "用户停止测试"))
                stopSelf()
            }
        } else if (intent?.action == ACTION_START && execution == null &&
            executionState.value.phase == TestExecutionPhase.Preparing) {
            val id = intent.getStringExtra(EXTRA_PLAN)
            requestToken = intent.getStringExtra(EXTRA_TOKEN)
            if (requestToken != reservedToken) {
                if (!executionState.value.busy) stopSelf()
                return START_NOT_STICKY
            }
            val plan = pendingPlan?.takeIf { it.id == id }
            pendingPlan = null
            if (plan == null) {
                publish(executionState.value.copy(phase = TestExecutionPhase.Finished,
                    outcome = TestRunOutcome.Interrupted, detail = "启动请求已失效，请重新开始"))
                stopSelf()
                return START_NOT_STICKY
            }
            execution = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    withContext(Dispatchers.IO) { TestTaskRecovery.recover(this@TestPlanService) }
                    acquireWakeLock()
                    TestPlanExecutor(Backend(), publish = ::publish).execute(plan)
                } catch (cancelled: CancellationException) {
                    if (terminalState == null && executionState.value.phase != TestExecutionPhase.Finished) publish(
                        executionState.value.copy(phase = TestExecutionPhase.Finished,
                            outcome = (cancelled as? TestExecutionCancellation)?.outcome ?: TestRunOutcome.Cancelled,
                            detail = (cancelled as? TestExecutionCancellation)?.message ?: "用户停止测试"))
                    throw cancelled
                } catch (_: Exception) {
                    publish(executionState.value.copy(phase = TestExecutionPhase.Finished,
                        outcome = TestRunOutcome.Failed, detail = "无法读取或启动测试计划"))
                } finally {
                    releaseWakeLock()
                    com.craxiom.networksurvey.ui.rootdiag.RootDiagPrefs.setOverlayWanted(this@TestPlanService, false)
                    RootDiagCollectorService.refreshOverlay(this@TestPlanService)
                    stopSelf()
                }
            }.also { it.start() }
        } else if (execution == null) {
            if (executionState.value.busy) publish(executionState.value.copy(
                phase = TestExecutionPhase.Finished, outcome = TestRunOutcome.Cancelled, detail = "启动已取消"))
            pendingPlan = null
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        executionState.value = executionState.value.copy(phase = TestExecutionPhase.Stopping,
            detail = "系统限制了后台测试时长")
        execution?.cancel(TestExecutionCancellation("系统限制了后台测试时长", TestRunOutcome.Interrupted))
        // The platform timeout has a short grace period; recording cleanup continues independently.
        CaptureServiceNotification.stopTest(this)
        stopSelf()
    }

    override fun onDestroy() {
        destroyed = true
        scope.cancel(TestExecutionCancellation("测试服务意外停止", TestRunOutcome.Interrupted))
        releaseWakeLock()
        CaptureServiceNotification.stopTest(this)
        terminalState?.let { executionState.value = it }
        super.onDestroy()
    }

    private fun acquireWakeLock() {
        val power = getSystemService(PowerManager::class.java) ?: return
        val lock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:test-plan").apply {
            setReferenceCounted(false)
            acquire(LongRecordingPolicy.WAKE_LOCK_LEASE_MS)
        }
        wakeLock = lock
        // Recording runs until the user stops it; renew the lease instead of letting a fixed timeout end it.
        wakeLockRenewal?.cancel()
        wakeLockRenewal = scope.launch {
            while (isActive) {
                delay(LongRecordingPolicy.WAKE_LOCK_RENEW_MS)
                if (wakeLock !== lock) break
                runCatching { lock.acquire(LongRecordingPolicy.WAKE_LOCK_LEASE_MS) }
                    .onFailure { Timber.w(it, "Unable to renew the test-plan wake lock") }
            }
        }
    }

    private fun releaseWakeLock() {
        wakeLockRenewal?.cancel()
        wakeLockRenewal = null
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    private inner class Backend : TestExecutionHooks {
        private var taskId: String? = null
        private var root: RootDiagViewModel? = null
        private var recordingReady = false
        private var needsRecording = false
        private var needsCsv = false
        private var csvReady = false
        private var collectionHeld = false
        private var snapshot: TestPlan? = null
        private val context get() = this@TestPlanService

        override suspend fun prepare(plan: TestPlan): String {
            plan.validate()
            snapshot = plan
            needsRecording = plan.recording.diagFormat != null
            needsCsv = plan.recording == TaskRecordingFormat.Csv
            if (needsRecording || needsCsv) root = RootDiagViewModelStore.get(application as Application)
            if (needsRecording) {
                check(root!!.qmdl.value.phase == QmdlPhase.Idle && !root!!.qmdl.value.recovering) { "请先等待原始录制结束" }
            }
            root?.let {
                it.beginTaskExecution()
                collectionHeld = true
            }
            return withContext(Dispatchers.IO) {
                val tasks = SurveyTaskStore.get(context)
                check(tasks.observationTask() == null) { "请先结束当前测试任务" }
                val task = tasks.start(plan.name, plan.needLog, plan.locationMode,
                    plan.recording.storageName, requireIdle = true, executionPlanId = plan.id,
                    // The session is unlimited; this policy rotates parts at 256 MiB. Legacy plan
                    // fields remain readable for old databases but no longer impose a total stop.
                    volumePolicy = com.craxiom.networksurvey.db.RecordingVolumePolicy(),
                    csvConfig = if (needsCsv) SignalCsvConfig(plan.csvFields, plan.csvIntervalMs) else null)
                taskId = task.id
                TestPlanStore.get(context).begin(task.id, plan)
                TaskDiagnosticArchive.append(task.id, JSONObject().put("type", "task_execution_snapshot")
                    .put("task_id", task.id).put("time_ms", System.currentTimeMillis())
                    .put("execution", TestPlanStore.get(context).taskExport(task.id)))
                event("test_plan_start", "测试计划开始", "${plan.attempts} 次 · 默认网络路由")
                task.id
            }
        }

        override suspend fun ready() {
            val id = taskId ?: error("测试任务不存在")
            check(SurveyTaskStore.peekActiveTaskId() == id) { "测试任务已变更" }
            if (needsCsv) {
                if (!csvReady) {
                    root!!.awaitTaskCsv(id)
                    csvReady = true
                } else check(root!!.isTaskCsvRecording(id)) { "CSV 采集已中断，停止当前测试" }
            }
            if (!needsRecording) return
            if (!recordingReady) {
                root!!.awaitTaskRecording(id)
                recordingReady = true
            } else check(root!!.isTaskRecording(id)) { "原始录制已中断，停止当前测试" }
        }

        override suspend fun transfer(step: TestStep, report: (SpeedSample) -> Unit): SpeedResult {
            event("test_step_start", step.title, route())
            return coroutineScope {
                val guard = if (needsRecording || needsCsv) launch {
                    while (true) {
                        delay(250)
                        val id = requireNotNull(taskId)
                        if (needsRecording) check(root!!.isTaskRecording(id)) { "原始录制已中断，停止当前测试" }
                        if (needsCsv) check(root!!.isTaskCsvRecording(id)) { "CSV 采集已中断，停止当前测试" }
                    }
                } else null
                try {
                    SpeedTransport(step.server).use { transport ->
                        if (step.upload) transport.uploadFor(step.seconds, step.uploadMegabytes * 1_000_000L, step.streams, report)
                        else transport.download(step.seconds, step.streams, report)
                    }
                } finally { guard?.cancel() }
            }
        }

        override suspend fun save(attempt: TestAttempt) = withContext(Dispatchers.IO) {
            TestPlanStore.get(context).attempt(attempt)
            if (attempt.outcome == TestRunOutcome.Running) return@withContext
            val reading = attempt.result
            val step = snapshot?.steps?.firstOrNull { it.id == attempt.stepId }
            if (reading != null) SpeedTestDbHelper.getInstance(context).insert(SpeedTestRecord().apply {
                taskId = attempt.taskId
                time = attempt.endedAt
                serverType = step?.server?.protocol?.name ?: "PLAN"
                serverUrl = step?.server?.endpoint(attempt.upload)?.substringBefore('?').orEmpty()
                if (attempt.upload) uploadSpeed = reading.average else downloadSpeed = reading.average
                dataSize = reading.bytes
                duration = reading.seconds.roundToInt().coerceAtLeast(1)
                isContinuous = true
            })
            event("test_step_result", "${attempt.title} · ${attempt.outcome.label}",
                "第 ${attempt.loop} 组 / 第 ${attempt.repeat} 次 · " +
                    (reading?.let { "${it.average} bit/s · ${it.bytes} bytes" } ?: attempt.detail))
        }

        override suspend fun finalizeRecording(): String? = taskId?.let { id ->
            val diag = if (needsRecording) root?.finishTaskRecording(id) else null
            val csv = if (needsCsv) root?.finishTaskCsv(id) else null
            listOfNotNull(diag, csv).joinToString("；").ifEmpty { null }
        }

        override suspend fun complete(outcome: TestRunOutcome, detail: String, recordingOutcome: TestRecordingOutcome?) {
            try {
                val id = taskId ?: return
                withContext(Dispatchers.IO) {
                    // Close the observation task even if writing the extra run-result table fails.
                    try {
                        try { event("test_plan_end", recordingOutcome?.label ?: "测试计划${outcome.label}", detail) }
                        finally { TestPlanStore.get(context).finish(id, outcome, detail, recordingOutcome) }
                    } finally {
                        try { SurveyTaskStore.get(context).finish(id) }
                        catch (failure: Exception) {
                            TestPlanStore.get(context).markSaveFailure(id, "任务日志或位置数据未完整保存")
                            throw failure
                        }
                    }
                }
            } finally {
                if (collectionHeld) root?.endTaskExecution()
                collectionHeld = false
            }
        }

        private suspend fun event(kind: String, title: String, detail: String) = withContext(Dispatchers.IO) {
            val id = taskId ?: return@withContext
            SurveyTaskStore.get(context).append(SurveyEvent(UUID.randomUUID().toString(), id,
                System.currentTimeMillis(), SystemClock.elapsedRealtime(), SurveyTaskStore.CLOCK_ID,
                "test_plan", kind, title, detail))
            DiagJournal.append(context, JSONObject().put("type", "test_plan").put("task_id", id)
                .put("phase", kind).put("t", System.currentTimeMillis()).put("detail", detail)
                .put("observed_slot", SimSelection.target.value.slot)
                .put("observed_subscription_id", SimSelection.target.value.subscriptionId ?: JSONObject.NULL)
                .put("default_data_subscription_id", SimSelection.target.value.defaultDataSubscriptionId ?: JSONObject.NULL)
                .put("traffic_route", "default_network"))
        }

        private fun route(): String {
            val manager = getSystemService(ConnectivityManager::class.java)
            val network = manager?.activeNetwork
            val capabilities = manager?.getNetworkCapabilities(network)
            val transport = when {
                capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true -> "VPN"
                capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> "Wi-Fi"
                capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> "蜂窝网络"
                else -> "未知网络"
            }
            val observed = SimSelection.target.value
            return "默认网络快照 · $transport · ${network ?: "无网络"} · 观测 SIM ${observed.slot}" +
                " · 默认数据订阅 ${observed.defaultDataSubscriptionId ?: "未知"}"
        }

        override fun errorMessage(error: Exception): String = when (error) {
            is java.net.SocketTimeoutException -> "连接或传输超时"
            is java.net.UnknownHostException -> "服务器域名解析失败"
            is javax.net.ssl.SSLException -> "HTTPS 证书或连接验证失败"
            is java.io.IOException -> "网络传输失败，请检查服务器或网络"
            is IllegalStateException, is IllegalArgumentException -> error.message.orEmpty().take(160)
            else -> "测试执行失败（${error.javaClass.simpleName}）"
        }
    }

    companion object {
        private const val ACTION_START = "com.craxiom.networksurvey.TEST_PLAN_START"
        internal const val ACTION_STOP = "com.craxiom.networksurvey.TEST_PLAN_STOP"
        private const val EXTRA_PLAN = "plan_id"
        private const val EXTRA_TOKEN = "request_token"
        private val executionState = MutableStateFlow(TestExecutionState())
        private var pendingPlan: TestPlan? = null
        private var reservedToken: String? = null
        internal val state = executionState.asStateFlow()

        @Synchronized internal fun start(context: Context, plan: TestPlan): Boolean {
            if (executionState.value.busy) return false
            // One traffic generator at a time: a quick speed test (#117) would skew the plan's results.
            if (SpeedTestService.state.value.busy) return false
            plan.validate()
            pendingPlan = plan.snapshot()
            reservedToken = UUID.randomUUID().toString()
            executionState.value = TestExecutionState(TestExecutionPhase.Preparing, plan.name, total = plan.attempts)
            try {
                context.startForegroundService(Intent(context, TestPlanService::class.java)
                    .setAction(ACTION_START).putExtra(EXTRA_PLAN, plan.id).putExtra(EXTRA_TOKEN, reservedToken))
            } catch (_: RuntimeException) {
                pendingPlan = null
                executionState.value = executionState.value.copy(phase = TestExecutionPhase.Finished,
                    outcome = TestRunOutcome.Failed, detail = "无法启动测试服务，请返回前台重试")
                return false
            }
            return true
        }

        internal fun stop(context: Context) {
            if (!executionState.value.busy) return
            executionState.value = executionState.value.copy(phase = TestExecutionPhase.Stopping)
            try { context.startService(stopIntent(context)) }
            catch (_: RuntimeException) {
                executionState.value = executionState.value.copy(detail = "停止请求未发送，请返回测试任务重试")
            }
        }

        internal fun stopIntent(context: Context): Intent = Intent(context, TestPlanService::class.java)
            .setAction(ACTION_STOP).putExtra(EXTRA_TOKEN, reservedToken)
    }
}
