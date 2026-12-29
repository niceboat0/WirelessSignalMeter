package com.craxiom.networksurvey.services

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.graphics.Outline
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.craxiom.networksurvey.ui.tasks.*
import com.craxiom.networksurvey.ui.theme.NsTheme
import android.view.WindowManager
import android.view.View
import android.view.ViewOutlineProvider
import com.craxiom.networksurvey.constants.NetworkSurveyConstants
import com.craxiom.networksurvey.ui.rootdiag.DiagOverlaySnapshot
import com.craxiom.networksurvey.ui.rootdiag.DiagOverlayState
import com.craxiom.networksurvey.ui.rootdiag.DiagRecordingPolicy
import com.craxiom.networksurvey.ui.rootdiag.RootDiagPrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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
    private var overlay: ComposeView? = null
    private var owner: PanelOwner? = null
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
            combine(DiagOverlayState.snapshot, TestPlanService.state, TaskReplayController.state) { snap, test, replay ->
                Triple(snap, test, replay.active)
            }.collect { (snap, test, replayActive) ->
                CaptureServiceNotification.updateDiag(this@RootDiagCollectorService, snap.presence())
                if (snap.recording || test.busy || replayActive ||
                    RootDiagPrefs.overlayWanted(this@RootDiagCollectorService)) {
                    maybeShowOverlay(snap)
                } else {
                    hideOverlay("no_active_panel_state")
                }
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
            ACTION_REFRESH_OVERLAY -> {
                Timber.i("diag_overlay refresh requested attached=%s", overlay?.isAttachedToWindow == true)
                maybeShowOverlay(DiagOverlayState.snapshot.value)
            }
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
        // This WindowManager view is the only panel host. It remains attached while the
        // Activity is visible, so foreground transitions never swap UI trees or positions.
        val wanted = RootDiagPrefs.overlayWanted(this) || snapshot.recording ||
            TestPlanService.state.value.busy || TaskReplayController.state.value.active
        if (!wanted) {
            hideOverlay("not_requested")
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            Timber.w("diag_overlay unavailable reason=permission_missing recording=%s test=%s replay=%s",
                snapshot.recording, TestPlanService.state.value.busy, TaskReplayController.state.value.active)
            hideOverlay("permission_missing")
            return
        }
        if (overlay != null) return
        val manager = getSystemService(WINDOW_SERVICE) as WindowManager
        val density = resources.displayMetrics.density
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT,
        ).apply { gravity = Gravity.TOP or Gravity.START }
        val lifecycleOwner = PanelOwner()
        val view = ComposeView(this).apply {
            setBackgroundColor(android.graphics.Color.TRANSPARENT)
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, 20f * density)
                }
            }
            addOnLayoutChangeListener { changed, _, _, _, _, _, _, _, _ -> changed.invalidateOutline() }
            setViewTreeLifecycleOwner(lifecycleOwner)
            setViewTreeSavedStateRegistryOwner(lifecycleOwner)
        }
        Timber.i("diag_overlay rounded_clip configured cornerDp=20 density=%.2f viewClip=%s", density, view.clipToOutline)
        fun place() {
            params.x = (12 * density + PanelState.offset.x).toInt()
            params.y = (64 * density + PanelState.offset.y).toInt()
            if (view.isAttachedToWindow) manager.updateViewLayout(view, params)
        }
        place()
        view.setContent {
            NsTheme {
                TaskFloatingPanel(onMove = { place() }, onOpenMap = { PanelState.open(this, true) })
            }
        }
        try {
            manager.addView(view, params)
            overlay = view
            owner = lifecycleOwner
            Timber.i(
                "diag_overlay attached owner=shared_system_window position=(%d,%d) measured=%dx%d cornerDp=20",
                params.x, params.y, view.width, view.height,
            )
        } catch (e: RuntimeException) {
            view.disposeComposition()
            lifecycleOwner.destroy()
            Timber.w(e, "Cannot show recording panel")
        }
    }

    private class PanelOwner : SavedStateRegistryOwner {
        override val lifecycle = LifecycleRegistry(this)
        private val controller = SavedStateRegistryController.create(this)
        override val savedStateRegistry get() = controller.savedStateRegistry
        init {
            controller.performRestore(null)
            lifecycle.currentState = Lifecycle.State.RESUMED
        }
        fun destroy() { lifecycle.currentState = Lifecycle.State.DESTROYED }
    }

    private fun hideOverlay(reason: String = "service_destroyed") {
        overlay?.let { view ->
            Timber.i("diag_overlay detached reason=%s", reason)
            runCatching { getSystemService(WindowManager::class.java).removeViewImmediate(view) }
            view.disposeComposition()
        }
        owner?.destroy()
        owner = null
        overlay = null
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
            Timber.i("diag_overlay host_service_start requested reason=shared_panel")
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
