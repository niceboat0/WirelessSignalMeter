package com.craxiom.networksurvey.services

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import com.craxiom.networksurvey.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 34], application = Application::class)
class CaptureServiceNotificationTest {
    class RecordingService : Service() {
        override fun onBind(intent: Intent?) = null
    }

    class DiagService : Service() {
        override fun onBind(intent: Intent?) = null
    }

    class TestService : Service() {
        override fun onBind(intent: Intent?) = null
    }

    @Test
    fun threeServiceOwnersKeepOneNotificationInEveryStopOrder() {
        val orders = listOf(listOf(0, 1, 2), listOf(0, 2, 1), listOf(1, 0, 2),
            listOf(1, 2, 0), listOf(2, 0, 1), listOf(2, 1, 0))
        for (order in orders) {
            val survey = Robolectric.buildService(RecordingService::class.java).create().get()
            val diag = Robolectric.buildService(DiagService::class.java).create().get()
            val test = Robolectric.buildService(TestService::class.java).create().get()
            val manager = test.getSystemService(NotificationManager::class.java)!!
            val stops = listOf({ CaptureServiceNotification.stopSurvey(survey) },
                { CaptureServiceNotification.stopDiag(diag) }, { CaptureServiceNotification.stopTest(test) })
            try {
                CaptureServiceNotification.startSurvey(survey, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION, "Recording")
                CaptureServiceNotification.startDiag(diag, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC, "listening")
                CaptureServiceNotification.startTest(test, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                assertEquals(1, manager.activeNotifications.size)
                assertEquals(diag.getString(R.string.diag_bg_notification_listening),
                    manager.activeNotifications.single().notification.extras.getString(Notification.EXTRA_TITLE))
                assertEquals(null, manager.activeNotifications.single().notification.extras.getCharSequence(Notification.EXTRA_TEXT))
                order.forEachIndexed { index, owner ->
                    stops[owner]()
                    assertEquals(if (index < 2) 1 else 0, manager.activeNotifications.size)
                }
            } finally { stops.forEach { it() } }
        }
    }

    @Test
    fun stoppingEitherServiceKeepsTheOtherServiceAndItsNotification() {
        val survey = Robolectric.buildService(RecordingService::class.java).create().get()
        val diag = Robolectric.buildService(DiagService::class.java).create().get()
        val manager = survey.getSystemService(NotificationManager::class.java)!!
        fun title() = manager.activeNotifications.single().notification.extras.getString(Notification.EXTRA_TITLE)
        try {
            CaptureServiceNotification.startSurvey(survey, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION, "Recording")
            assertEquals(survey.getString(R.string.network_survey_notification_title), title())

            CaptureServiceNotification.startDiag(diag, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC, "listening")
            assertEquals(shadowOf(survey).lastForegroundNotificationId, shadowOf(diag).lastForegroundNotificationId)
            assertEquals(diag.getString(R.string.diag_bg_notification_listening), title())

            CaptureServiceNotification.stopSurvey(survey)
            assertTrue(shadowOf(survey).isForegroundStopped)
            assertFalse(shadowOf(diag).isForegroundStopped)
            assertEquals(diag.getString(R.string.diag_bg_notification_listening), title())

            CaptureServiceNotification.startSurvey(survey, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION, "Recording")
            CaptureServiceNotification.stopDiag(diag)
            assertTrue(shadowOf(diag).isForegroundStopped)
            assertFalse(shadowOf(survey).isForegroundStopped)
            assertEquals(survey.getString(R.string.network_survey_notification_title), title())
        } finally {
            CaptureServiceNotification.stopSurvey(survey)
            CaptureServiceNotification.stopDiag(diag)
        }
        assertEquals(0, manager.activeNotifications.size)
    }

    @Test
    fun diagNotificationStaysSingleLineAcrossPresenceStates() {
        val diag = Robolectric.buildService(DiagService::class.java).create().get()
        val manager = diag.getSystemService(NotificationManager::class.java)!!
        fun title() = manager.activeNotifications.single().notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString()
        fun text() = manager.activeNotifications.single().notification.extras.getCharSequence(Notification.EXTRA_TEXT)
        val listening = diag.getString(R.string.diag_bg_notification_listening)
        try {
            CaptureServiceNotification.startDiag(diag, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC, "recording")
            assertEquals(listening, title())
            assertEquals(null, text())

            CaptureServiceNotification.updateDiag(diag, "task")
            assertEquals(listening, title())
            assertEquals(null, text())

            CaptureServiceNotification.updateDiag(diag, "listening")
            assertEquals(listening, title())
            assertEquals(null, text())

            CaptureServiceNotification.updateDiag(diag, "standby")
            assertEquals(listening, title())
            assertEquals(null, text())

            CaptureServiceNotification.updateDiag(diag, "task")
            assertEquals(listening, title())
            assertEquals(null, text())
        } finally {
            CaptureServiceNotification.stopDiag(diag)
        }
    }

    @Test
    fun recordingWithoutTestPlanCanBeStoppedFromTheNotification() {
        val stop = CaptureServiceNotification.StopAction.Recording
        assertEquals(listOf(stop, CaptureServiceNotification.StopAction.Diag),
            CaptureServiceNotification.stopActions("recording", test = false))
        // A test plan's own stop ends its recording; no duplicate action.
        assertEquals(listOf(CaptureServiceNotification.StopAction.Diag, CaptureServiceNotification.StopAction.Test),
            CaptureServiceNotification.stopActions("recording", test = true))
        assertEquals(listOf(CaptureServiceNotification.StopAction.Diag),
            CaptureServiceNotification.stopActions("listening", test = false))
        assertEquals(emptyList<CaptureServiceNotification.StopAction>(),
            CaptureServiceNotification.stopActions(null, test = false))

        val diag = Robolectric.buildService(DiagService::class.java).create().get()
        val manager = diag.getSystemService(NotificationManager::class.java)!!
        try {
            CaptureServiceNotification.startDiag(diag, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC, "recording")
            val titles = manager.activeNotifications.single().notification.actions.map { it.title.toString() }
            assertTrue(diag.getString(R.string.diag_bg_stop_recording) in titles)
        } finally {
            CaptureServiceNotification.stopDiag(diag)
        }
    }
}
