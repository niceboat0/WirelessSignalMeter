package com.craxiom.networksurvey.services

import android.app.Application
import android.app.Service
import android.os.Looper
import com.craxiom.networksurvey.model.TestPlan
import com.craxiom.networksurvey.model.TestStep
import com.craxiom.networksurvey.ui.speedtest.SpeedProtocol
import com.craxiom.networksurvey.ui.speedtest.SpeedResult
import com.craxiom.networksurvey.ui.speedtest.SpeedSample
import com.craxiom.networksurvey.ui.speedtest.SpeedServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 34], application = Application::class)
class SpeedTestServiceTest {
    private val app get() = RuntimeEnvironment.getApplication() as Application
    private val request = SpeedRunRequest(
        server = SpeedServer(SpeedProtocol.HTTP, "https://example.invalid/file"),
        upload = false, timed = true, seconds = 10, uploadMegabytes = null,
        streams = 4, repeats = 1, intervalSeconds = 5,
    )

    @After fun reset() = SpeedTestService.resetForTest()

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    @Test fun entersForegroundWithAStopActionAndIsNotSticky() {
        val controller = Robolectric.buildService(SpeedTestService::class.java).create()
        val service = controller.get()
        try {
            assertEquals(SpeedTestService.NOTIFICATION_ID, shadowOf(service).lastForegroundNotificationId)
            assertEquals(1, shadowOf(service).lastForegroundNotification.actions.size)
            assertEquals(Service.START_NOT_STICKY, service.onStartCommand(null, 0, 1))
        } finally { controller.destroy() }
    }

    @Test fun runOutlivesTheScreenAndStopsFromTheNotificationIntent() {
        val gate = CompletableDeferred<SpeedResult>()
        var transferCancelled = false
        SpeedTestService.hooksFactory = {
            object : SpeedRunHooks {
                override suspend fun begin(request: SpeedRunRequest) {}
                override suspend fun transfer(request: SpeedRunRequest, report: (SpeedSample) -> Unit): SpeedResult {
                    report(SpeedSample(1, 8))
                    try { return gate.await() } catch (cancelled: CancellationException) {
                        transferCancelled = true
                        throw cancelled
                    }
                }
                override suspend fun save(request: SpeedRunRequest, index: Int, reading: SpeedResult) {}
                override suspend fun event(kind: String, title: String, detail: String) {}
            }
        }
        assertNull(SpeedTestService.start(app, request))
        assertNotNull("only one speed test at a time", SpeedTestService.start(app, request))
        val startIntent = shadowOf(app).nextStartedService
        val controller = Robolectric.buildService(SpeedTestService::class.java).create()
        try {
            val service = controller.get()
            service.onStartCommand(startIntent, 0, 1)
            idle()
            // The speed test screen leaves composition (user opens the signal page).
            val page = CoroutineScope(Dispatchers.Unconfined + Job())
            page.launch { SpeedTestService.state.collect { } }
            page.cancel()
            idle()
            assertEquals(SpeedRunPhase.Running, SpeedTestService.state.value.phase)
            assertEquals(8L, SpeedTestService.state.value.sample?.bitsPerSecond)
            assertFalse(transferCancelled)

            service.onStartCommand(SpeedTestService.stopIntent(app), 0, 2)
            idle()
            assertTrue(transferCancelled)
            assertEquals(SpeedRunPhase.Finished, SpeedTestService.state.value.phase)
            assertEquals("已停止", SpeedTestService.state.value.status)
        } finally { controller.destroy() }
        assertFalse(SpeedTestService.state.value.busy)
    }

    @Test fun speedTestAndTestPlanDoNotRunTogether() {
        val plan = TestPlan(steps = listOf(TestStep(server = request.server)))
        assertNull(SpeedTestService.start(app, request))
        assertFalse(TestPlanService.start(app, plan))
        val speed = Robolectric.buildService(SpeedTestService::class.java).create()
        try { speed.get().onStartCommand(SpeedTestService.stopIntent(app), 0, 1) } finally { speed.destroy() }
        assertFalse(SpeedTestService.state.value.busy)

        assertTrue(TestPlanService.start(app, plan))
        assertNotNull(SpeedTestService.start(app, request))
        val tests = Robolectric.buildService(TestPlanService::class.java).create()
        try { tests.get().onStartCommand(TestPlanService.stopIntent(app), 0, 1) } finally { tests.destroy() }
        assertFalse(TestPlanService.state.value.busy)
    }
}
