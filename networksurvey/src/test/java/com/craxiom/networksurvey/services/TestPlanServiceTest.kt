package com.craxiom.networksurvey.services

import android.app.Application
import android.app.NotificationManager
import android.content.Intent
import android.app.Service
import com.craxiom.networksurvey.model.*
import com.craxiom.networksurvey.ui.speedtest.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 34], application = Application::class)
class TestPlanServiceTest {
    private fun plan() = TestPlan(steps = listOf(TestStep(server = SpeedServer(SpeedProtocol.HTTP, "https://example.invalid/test"))))

    @Test fun entersForegroundBeforeAnyPlanOrRootInitializationAndIsNotSticky() {
        val controller = Robolectric.buildService(TestPlanService::class.java).create()
        val service = controller.get()
        try {
            assertTrue(shadowOf(service).lastForegroundNotificationId > 0)
            assertEquals(1, service.getSystemService(NotificationManager::class.java)!!.activeNotifications.size)
            assertEquals(Service.START_NOT_STICKY, service.onStartCommand(null, 0, 1))
        } finally { controller.destroy() }
    }

    @Test fun duplicateStartIsRejectedAndStopBeforeExecutionNeedsNoDatabaseOrRoot() {
        val app = RuntimeEnvironment.getApplication() as Application
        assertTrue(TestPlanService.start(app, plan()))
        assertFalse(TestPlanService.start(app, plan()))
        val controller = Robolectric.buildService(TestPlanService::class.java).create()
        try {
            controller.get().onStartCommand(TestPlanService.stopIntent(app), 0, 1)
            assertTrue(TestPlanService.state.value.busy)
            assertFalse(TestPlanService.start(app, plan()))
        } finally { controller.destroy() }
        assertFalse(TestPlanService.state.value.busy)
        assertEquals(TestRunOutcome.Cancelled, TestPlanService.state.value.outcome)
    }

    @Test fun delayedStopFromAnOlderRunCannotStopANewReservation() {
        val app = RuntimeEnvironment.getApplication() as Application
        assertTrue(TestPlanService.start(app, plan().copy(name = "old")))
        val oldStop = TestPlanService.stopIntent(app)
        val first = Robolectric.buildService(TestPlanService::class.java).create()
        first.get().onStartCommand(oldStop, 0, 1)
        first.destroy()
        assertTrue(TestPlanService.start(app, plan().copy(name = "new")))
        val second = Robolectric.buildService(TestPlanService::class.java).create()
        try {
            second.get().onStartCommand(oldStop, 0, 2)
            assertEquals(TestExecutionPhase.Preparing, TestPlanService.state.value.phase)
            assertEquals("new", TestPlanService.state.value.planName)
            second.get().onStartCommand(TestPlanService.stopIntent(app), 0, 3)
        } finally { second.destroy() }
        assertFalse(TestPlanService.state.value.busy)
    }
}
