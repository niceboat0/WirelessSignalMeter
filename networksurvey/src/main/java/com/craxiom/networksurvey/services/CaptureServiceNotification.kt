package com.craxiom.networksurvey.services

import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.craxiom.networksurvey.Application
import com.craxiom.networksurvey.NetworkSurveyActivity
import com.craxiom.networksurvey.R
import com.craxiom.networksurvey.constants.NetworkSurveyConstants
import org.json.JSONArray
import org.json.JSONObject

/** Capture and test services publish one notification without sharing their lifecycles. */
internal object CaptureServiceNotification {
    private const val ID = NetworkSurveyConstants.LOGGING_NOTIFICATION_ID

    private var surveyText: String? = null
    private var diagPresence: String? = null
    private var testPresent = false

    @JvmStatic
    @Synchronized
    fun startSurvey(service: Service, type: Int, text: String) {
        start(service, type, text, diagPresence)
        surveyText = text
    }

    @Synchronized
    fun startDiag(service: Service, type: Int, presence: String) {
        start(service, type, surveyText, presence)
        diagPresence = presence
    }

    private fun start(service: Service, type: Int, survey: String?, diag: String?) {
        Application.createNotificationChannel(service)
        ServiceCompat.startForeground(service, ID, build(service, survey, diag, testPresent), type)
    }

    @Synchronized
    fun startTest(service: Service, type: Int) {
        Application.createNotificationChannel(service)
        ServiceCompat.startForeground(service, ID, build(service, surveyText, diagPresence, true), type)
        testPresent = true
    }

    @Synchronized
    fun stopTest(service: Service) {
        if (!testPresent) return
        testPresent = false
        ServiceCompat.stopForeground(service, if (diagPresence != null || surveyText != null)
            ServiceCompat.STOP_FOREGROUND_DETACH else ServiceCompat.STOP_FOREGROUND_REMOVE)
        refresh(service)
    }

    @Synchronized
    fun updateDiag(context: Context, presence: String) {
        if (diagPresence == null || diagPresence == presence) return
        diagPresence = presence
        refresh(context)
    }

    @JvmStatic
    @Synchronized
    fun stopSurvey(service: Service) {
        if (surveyText == null) return
        surveyText = null
        ServiceCompat.stopForeground(
            service,
            if (diagPresence != null || testPresent) ServiceCompat.STOP_FOREGROUND_DETACH
            else ServiceCompat.STOP_FOREGROUND_REMOVE,
        )
        refresh(service)
    }

    @Synchronized
    fun stopDiag(service: Service) {
        if (diagPresence == null) return
        diagPresence = null
        ServiceCompat.stopForeground(
            service,
            if (surveyText != null || testPresent) ServiceCompat.STOP_FOREGROUND_DETACH
            else ServiceCompat.STOP_FOREGROUND_REMOVE,
        )
        refresh(service)
    }

    private fun refresh(context: Context) {
        if (diagPresence == null && surveyText == null && !testPresent) return
        context.getSystemService(NotificationManager::class.java)
            ?.notify(ID, build(context, surveyText, diagPresence, testPresent))
    }

    internal enum class StopAction { Recording, Diag, Test }

    /**
     * A recording outside a test plan gets its own stop action; a test plan's
     * stop ends its recording too, so it does not get a second one.
     */
    internal fun stopActions(diag: String?, test: Boolean): List<StopAction> = buildList {
        if (diag == "recording" && !test) add(StopAction.Recording)
        if (diag != null) add(StopAction.Diag)
        if (test) add(StopAction.Test)
    }

    private fun build(context: Context, survey: String?, diag: String?, test: Boolean) =
        NotificationCompat.Builder(context, NetworkSurveyConstants.NOTIFICATION_CHANNEL_ID).apply {
            setSmallIcon(R.drawable.logging_thick_icon)
            setContentTitle(context.getString(
                when {
                    diag != null -> R.string.diag_bg_notification_listening
                    test -> R.string.test_plan_notification
                    else -> R.string.network_survey_notification_title
                },
            ))
            val text = survey?.takeIf { diag == null && it.isNotBlank() }
            if (text != null) {
                setContentText(text)
                setStyle(NotificationCompat.BigTextStyle().bigText(text))
            }
            setContentIntent(PendingIntent.getActivity(
                context, 0, Intent(context, NetworkSurveyActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
            ))
            setCategory(NotificationCompat.CATEGORY_SERVICE)
            setOngoing(true)
            setSilent(true)
            setOnlyAlertOnce(true)
            setPriority(NotificationCompat.PRIORITY_LOW)
            for (action in stopActions(diag, test)) when (action) {
                StopAction.Recording -> {
                    // Without overlay permission the notification is the out-of-app way to stop a recording.
                    val stop = PendingIntent.getService(context, 3,
                        Intent(context, RootDiagCollectorService::class.java)
                            .setAction(RootDiagCollectorService.ACTION_STOP_RECORDING),
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                    )
                    addAction(0, context.getString(R.string.diag_bg_stop_recording), stop)
                }
                StopAction.Diag -> {
                    val stop = PendingIntent.getService(context, 1,
                        Intent(context, RootDiagCollectorService::class.java).setAction(RootDiagCollectorService.ACTION_STOP),
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                    )
                    addAction(0, context.getString(R.string.diag_bg_stop), stop)
                }
                StopAction.Test -> {
                    val stop = PendingIntent.getService(context, 2,
                        TestPlanService.stopIntent(context),
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                    addAction(0, context.getString(R.string.test_plan_stop), stop)
                }
            }
        }.build()

    @Synchronized
    fun diagnostics(context: Context): JSONObject {
        val manager = context.getSystemService(NotificationManager::class.java)
        val active = runCatching { manager?.activeNotifications.orEmpty() }.getOrDefault(emptyArray())
        return JSONObject().put("type", "capture_notifications")
            .put("survey_foreground", surveyText != null).put("diag_foreground", diagPresence != null)
            .put("test_foreground", testPresent)
            .put("allowed", manager?.areNotificationsEnabled() ?: false)
            .put("active", JSONArray(active.map {
                JSONObject().put("id", it.id).put("channel", it.notification.channelId)
                    .put("category", it.notification.category).put("flags", it.notification.flags)
            }))
    }
}
