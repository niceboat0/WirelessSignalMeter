package com.craxiom.networksurvey.services

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.pm.ServiceInfo
import android.os.Build
import com.craxiom.networksurvey.R
import com.craxiom.networksurvey.ui.rootdiag.RootDiagPrefs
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
@Config(sdk = [30, 33, 34, 35], application = Application::class)
class RootDiagCollectorServiceTest {
    @Test
    fun coldStartEntersForegroundWithADeclaredTypeAndKeepsOneNotification() {
        val controller = Robolectric.buildService(RootDiagCollectorService::class.java)
        val service = controller.get()
        RootDiagPrefs.store(service).edit().clear().commit()
        val manager = service.getSystemService(NotificationManager::class.java)!!
        try {
            controller.create()
            val expectedType = if (Build.VERSION.SDK_INT >= 34) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            }
            assertEquals(expectedType, service.foregroundServiceType)
            val declaredType = service.packageManager.getServiceInfo(
                ComponentName(service, RootDiagCollectorService::class.java), 0,
            ).foregroundServiceType
            assertEquals(expectedType, expectedType and declaredType)
            assertTrue(RootDiagCollectorService.isMaintained)
            assertFalse(shadowOf(service).isStoppedBySelf)
            assertTrue(shadowOf(service).isLastForegroundNotificationAttached)
            val notification = manager.activeNotifications.single().notification
            assertEquals(service.getString(R.string.diag_bg_notification_listening),
                notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
            assertEquals(null, notification.extras.getCharSequence(Notification.EXTRA_TEXT))

            RootDiagCollectorService.start(service)
            RootDiagCollectorService.start(service)
            assertEquals(null, shadowOf(service).nextStartedService)
            assertEquals(1, manager.activeNotifications.size)
        } finally {
            controller.destroy()
            RootDiagPrefs.store(service).edit().clear().commit()
        }
        assertFalse(RootDiagCollectorService.isMaintained)
        assertEquals(0, manager.activeNotifications.size)
    }

    @Test
    fun rejectedForegroundStartStopsWithoutReportingRunning() {
        val controller = Robolectric.buildService(RootDiagCollectorService::class.java)
        val service = controller.get()
        val shadow = shadowOf(service)
        shadow.setThrowInStartForeground(SecurityException("Foreground service start rejected"))
        try {
            controller.create()
            assertTrue(shadow.isStoppedBySelf)
            assertFalse(RootDiagCollectorService.isMaintained)
            assertEquals(0, service.getSystemService(NotificationManager::class.java)!!.activeNotifications.size)
        } finally {
            controller.destroy()
        }
    }
}
