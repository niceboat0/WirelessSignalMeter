package com.craxiom.networksurvey.services

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.graphics.drawable.GradientDrawable
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import com.craxiom.networksurvey.R
import com.craxiom.networksurvey.constants.NetworkSurveyConstants
import com.craxiom.networksurvey.ui.rootdiag.DiagOverlaySnapshot
import com.craxiom.networksurvey.ui.rootdiag.DiagOverlayState
import com.craxiom.networksurvey.ui.rootdiag.DiagRecordingPolicy
import com.craxiom.networksurvey.ui.rootdiag.RootDiagPrefs
import com.craxiom.networksurvey.ui.rootdiag.diagPresenceHeadline
import com.craxiom.networksurvey.ui.rootdiag.recordingDropCount
import com.craxiom.networksurvey.ui.rootdiag.imsHeadlineId
import com.craxiom.networksurvey.ui.rootdiag.OverlayField
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Foreground service that keeps DIAG collection alive after the UI is stopped.
 * It never force-starts overlay permission settings and only manages its own views.
 */
class RootDiagCollectorService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var overlayJob: Job? = null
    private var window: WindowManager? = null
    private var overlay: View? = null
    private var label: TextView? = null
    private var stopRecording: TextView? = null
    private var overlayProgress: ProgressBar? = null
    private var overlayText: String? = null
    private var overlayDismissed = false
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Timber.i(
            "Root DIAG collector service creating (sdk=%d)",
            Build.VERSION.SDK_INT,
        )
        if (!startInForeground()) {
            serviceState.value = State.Idle
            stopSelf()
            return
        }
        acquireWakeLock()
        serviceState.value = State.Running
        scope.launch {
            combine(DiagOverlayState.snapshot, DiagOverlayState.appVisible, TestPlanService.state) { snap, visible, test ->
                Triple(snap, visible, test)
            }.collect { (snap, visible, test) ->
                if (!snap.recording && !test.busy) overlayDismissed = false
                CaptureServiceNotification.updateDiag(this@RootDiagCollectorService, snap.presence())
                if (!visible && (snap.recording || test.busy ||
                    RootDiagPrefs.overlayWanted(this@RootDiagCollectorService))) {
                    maybeShowOverlay(snap)
                } else {
                    hideOverlay()
                }
                stopRecording?.visibility = if (snap.recording || test.busy) View.VISIBLE else View.GONE
            }
        }
        maybeShowOverlay(DiagOverlayState.snapshot.value)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopRequested.value = true
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_STOP_RECORDING -> {
                stopRecordingRequested.value = true
                return START_NOT_STICKY
            }
            ACTION_REFRESH_OVERLAY -> { overlayDismissed = false; hideOverlay(); maybeShowOverlay(DiagOverlayState.snapshot.value) }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        serviceState.value = State.Idle
        hideOverlay()
        releaseWakeLock()
        scope.cancel()
        CaptureServiceNotification.stopDiag(this)
        super.onDestroy()
    }

    private fun acquireWakeLock() {
        val powerManager = getSystemService(POWER_SERVICE) as? PowerManager ?: return
        wakeLock = runCatching {
            powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "${NetworkSurveyConstants.WAKE_LOCK_TAG}:diag",
            ).apply {
                setReferenceCounted(false)
                acquire()
            }
        }.onFailure {
            Timber.w(it, "Unable to acquire the DIAG collector wake lock")
        }.getOrNull()
    }

    private fun releaseWakeLock() {
        wakeLock?.let { lock ->
            runCatching { if (lock.isHeld) lock.release() }
                .onFailure { Timber.w(it, "Unable to release the DIAG collector wake lock") }
        }
        wakeLock = null
    }

    private fun startInForeground(): Boolean {
        // Live modem monitoring is not a finite data transfer. On Android 14+, use the
        // declared specialUse type rather than Android 15's time-limited dataSync type.
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        }
        try {
            CaptureServiceNotification.startDiag(
                this,
                type,
                DiagOverlayState.snapshot.value.presence(),
            )
            Timber.i("Root DIAG collector service entered foreground (type=0x%x)", type)
            return true
        } catch (error: RuntimeException) {
            Timber.w(error, "Unable to start the DIAG foreground service (type=0x%x)", type)
            return false
        }
    }

    private fun DiagOverlaySnapshot.presence() = DiagRecordingPolicy.presence(status, recording)

    private fun maybeShowOverlay(snapshot: DiagOverlaySnapshot = DiagOverlayState.snapshot.value) {
        if (overlayDismissed || DiagOverlayState.appVisible.value ||
            (!RootDiagPrefs.overlayWanted(this) && !snapshot.recording && !TestPlanService.state.value.busy) ||
            !Settings.canDrawOverlays(this)) {
            hideOverlay()
            return
        }
        if (overlay != null) return
        val manager = getSystemService(WINDOW_SERVICE) as WindowManager
        window = manager
        val title = TextView(this).apply {
            setTextColor(0xFFFFFFFF.toInt())
            text = TestPlanService.state.value.planName.ifBlank { "无线无忧 · 基带采集" }
            textSize = 12f
            setPadding(8, 6, 8, 4)
        }
        val text = TextView(this).apply {
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 12f
            setPadding(8, 2, 8, 4)
        }
        label = text
        val stop = TextView(this).apply {
            setTextColor(0xFFFFFFFF.toInt())
            setText(R.string.diag_overlay_stop)
            textSize = 12f
            setPadding(10, 4, 10, 4)
            setOnClickListener {
                if (TestPlanService.state.value.busy) TestPlanService.stop(this@RootDiagCollectorService)
                else stopRecordingRequested.value = true
            }
        }
        stopRecording = stop
        val close = TextView(this).apply {
            setTextColor(0xFFFFC107.toInt())
            setText("×")
            textSize = 16f
            setPadding(12, 4, 8, 4)
            setOnClickListener {
                overlayDismissed = true
                RootDiagPrefs.setOverlayWanted(this@RootDiagCollectorService, false)
                hideOverlay()
            }
        }
        val progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            progressDrawable = GradientDrawable().apply {
                setColor(0xFF5C6BC0.toInt())
                cornerRadius = 4f
            }
            visibility = if (snapshot.recording) View.VISIBLE else View.GONE
        }
        overlayProgress = progress
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(close)
        }
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            addView(stop)
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(4, 2, 4, 2)
            background = GradientDrawable().apply {
                setColor(0xE61B1B1B.toInt())
                cornerRadius = 18f
                setStroke(1, 0x665C6BC0)
            }
            addView(header)
            addView(text)
            addView(progress, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 5).apply {
                setMargins(8, 0, 8, 2)
            })
            addView(actions)
            elevation = 8f
        }
        stop.visibility = if (snapshot.recording) View.VISIBLE else View.GONE
        val params = WindowManager.LayoutParams(
            (280 * resources.displayMetrics.density).toInt().coerceAtMost(resources.displayMetrics.widthPixels - 24),
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 24
            y = 180
        }
        var lastX = 0
        var lastY = 0
        var startX = 0
        var startY = 0
        title.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    lastX = params.x
                    lastY = params.y
                    startX = event.rawX.toInt()
                    startY = event.rawY.toInt()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = lastX + event.rawX.toInt() - startX
                    params.y = lastY + event.rawY.toInt() - startY
                    runCatching { manager.updateViewLayout(card, params) }
                    true
                }
                else -> false
            }
        }
        try {
            manager.addView(card, params)
            overlay = card
            overlayJob = scope.launch {
                /* The snapshot is republished every few hundred ms; a TextView
                 * setText always requests a window layout, so only push text
                 * that actually changed. */
                combine(DiagOverlayState.snapshot, TestPlanService.state) { snap, test -> snap to test }.collect { (snap, test) ->
                    val text = formatOverlay(snap)
                    if (overlayText != text) {
                        overlayText = text
                        label?.text = text
                    }
                    overlayProgress?.visibility = if (snap.recording || test.busy) View.VISIBLE else View.GONE
                    overlayProgress?.isIndeterminate = test.total <= 0
                    if (test.total > 0) { overlayProgress?.max = test.total; overlayProgress?.progress = test.ordinal }
                    stopRecording?.visibility = if (snap.recording || test.busy) View.VISIBLE else View.GONE
                }
            }
        } catch (error: RuntimeException) {
            Timber.w(error, "Unable to add the DIAG overlay")
            hideOverlay()
        }
    }

    private fun formatOverlay(snap: DiagOverlaySnapshot): String {
        val parts = mutableListOf<String>()
        val fields = RootDiagPrefs.overlayFields(this)
        parts += getString(diagPresenceHeadline(snap.presence()))
        val rf = buildList {
            if (OverlayField.Rat in fields) add(snap.rat.ifBlank { "-" })
            if (OverlayField.Pci in fields) add("PCI ${snap.pci ?: "-"}")
            if (OverlayField.Arfcn in fields) add("频点 ${snap.arfcn ?: "-"}")
            if (OverlayField.Rsrp in fields) add("RSRP ${snap.rsrp?.let { "%.0f dBm".format(it) } ?: "-"}")
            if (OverlayField.Rsrq in fields) add("RSRQ ${snap.rsrq?.let { "%.1f dB".format(it) } ?: "-"}")
            if (OverlayField.Sinr in fields) add("SINR ${snap.sinr?.let { "%.1f dB".format(it) } ?: "-"}")
        }
        parts += rf.chunked(2).map { it.joinToString(" · ") }
        if (OverlayField.Ims in fields) {
            val ims = when {
                snap.imsAvailable == false && snap.imsReg.isBlank() -> getString(R.string.diag_ims_source_unavailable)
                snap.imsReg.startsWith("ims_") -> {
                    val headline = getString(imsHeadlineId(snap.imsReg))
                    val call = when (snap.imsCall) {
                        "calling" -> getString(R.string.diag_ims_call_calling)
                        "alerting" -> getString(R.string.diag_ims_call_alerting)
                        "connected" -> getString(R.string.diag_ims_call_connected)
                        else -> ""
                    }
                    val line = getString(R.string.diag_ims_line, headline)
                    if (call.isBlank()) line else "$line · $call"
                }
                else -> buildString {
                    append(snap.imsReg.ifBlank { getString(R.string.diag_ims_headline_unknown_waiting) })
                    if (snap.imsCall.isNotBlank() && snap.imsCall != "idle") append(" · ").append(snap.imsCall)
                }
            }
            parts += ims
        }
        if (OverlayField.Dropped in fields) {
            parts += getString(R.string.diag_overlay_dropped, snap.decodeDropped)
            snap.recordingDropCount()?.let { parts += getString(R.string.diag_recording_dropped, it) }
        }
        val test = TestPlanService.state.value
        if (test.busy && OverlayField.TestProgress in fields) parts += "${test.phase.label} ${test.ordinal}/${test.total}"
        if (test.busy && OverlayField.TestRate in fields) test.sample?.let { parts += "%.1f Mbps".format(it.bitsPerSecond / 1_000_000.0) }
        return parts.joinToString("\n")
    }

    private fun hideOverlay() {
        overlayJob?.cancel()
        overlayJob = null
        overlayText = null
        overlay?.let { view ->
            runCatching { window?.removeView(view) }
        }
        overlay = null
        label = null
        stopRecording = null
        overlayProgress = null
    }

    companion object {
        const val ACTION_STOP = "com.craxiom.networksurvey.action.STOP_ROOT_DIAG"
        const val ACTION_STOP_RECORDING = "com.craxiom.networksurvey.action.STOP_ROOT_DIAG_RECORDING"
        const val ACTION_REFRESH_OVERLAY = "com.craxiom.networksurvey.action.REFRESH_OVERLAY"
        internal enum class State { Idle, Starting, Running }
        private val serviceState = MutableStateFlow(State.Idle)
        internal val state = serviceState.asStateFlow()
        val stopRequested = MutableStateFlow(false)
        val stopRecordingRequested = MutableStateFlow(false)
        internal val isMaintained get() = serviceState.value != State.Idle

        fun start(context: Context) {
            if (isMaintained) return
            val intent = Intent(context, RootDiagCollectorService::class.java)
            serviceState.value = State.Starting
            try {
                if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent) else context.startService(intent)
            } catch (error: RuntimeException) {
                Timber.w(error, "Unable to launch the DIAG foreground service")
                serviceState.value = State.Idle
            }
        }

        fun stop(context: Context) {
            if (!isMaintained) return
            context.stopService(Intent(context, RootDiagCollectorService::class.java))
            serviceState.value = State.Idle
        }

        fun refreshOverlay(context: Context) {
            if (serviceState.value == State.Running) {
                context.startService(Intent(context, RootDiagCollectorService::class.java).setAction(ACTION_REFRESH_OVERLAY))
            }
        }
    }
}
