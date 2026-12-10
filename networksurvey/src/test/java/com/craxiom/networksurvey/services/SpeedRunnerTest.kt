package com.craxiom.networksurvey.services

import com.craxiom.networksurvey.ui.speedtest.SpeedProtocol
import com.craxiom.networksurvey.ui.speedtest.SpeedResult
import com.craxiom.networksurvey.ui.speedtest.SpeedSample
import com.craxiom.networksurvey.ui.speedtest.SpeedServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class SpeedRunnerTest {
    private val request = SpeedRunRequest(
        server = SpeedServer(SpeedProtocol.HTTP, "https://example.invalid/file"),
        upload = false, timed = true, seconds = 10, uploadMegabytes = null,
        streams = 4, repeats = 2, intervalSeconds = 5,
    )
    private val state = MutableStateFlow(SpeedRunState(SpeedRunPhase.Starting, request))

    private class FakeHooks : SpeedRunHooks {
        val events = mutableListOf<String>()
        val saved = mutableListOf<Int>()
        var onTransfer: suspend ((SpeedSample) -> Unit) -> SpeedResult = { report ->
            report(SpeedSample(1_000, 8_000))
            SpeedResult(1_000_000, 1.0, 9_000_000)
        }

        override suspend fun begin(request: SpeedRunRequest) { events += "speed_start" }
        override suspend fun transfer(request: SpeedRunRequest, report: (SpeedSample) -> Unit) = onTransfer(report)
        override suspend fun save(request: SpeedRunRequest, index: Int, reading: SpeedResult) { saved += index }
        override suspend fun event(kind: String, title: String, detail: String) { events += kind }
    }

    @Test fun everyRepeatIsSavedAndTheRunFinishes() = runTest {
        val hooks = FakeHooks()
        SpeedRunner(hooks, state).run(request)
        val end = state.value
        assertEquals(SpeedRunPhase.Finished, end.phase)
        assertEquals("测速完成", end.status)
        assertEquals(listOf(1, 2), hooks.saved)
        assertEquals(2, end.revision)
        assertEquals(2, end.index)
        assertEquals(listOf(8_000L), end.values)
        assertFalse(end.busy)
        assertFalse("speed_cancel" in hooks.events)
    }

    @Test fun plotKeepsOnlyTheLatestPoints() = runTest {
        val hooks = FakeHooks().apply {
            onTransfer = { report ->
                repeat(SPEED_PLOT_POINTS + 80) { report(SpeedSample(it.toLong(), it.toLong())) }
                SpeedResult(1, 1.0, 1)
            }
        }
        SpeedRunner(hooks, state).run(request.copy(repeats = 1))
        assertEquals(SPEED_PLOT_POINTS, state.value.values.size)
        assertEquals((SPEED_PLOT_POINTS + 79).toLong(), state.value.values.last())
    }

    @Test fun stopRequestSurvivesLateSamplesAndEndsAsStopped() = runTest {
        val hooks = FakeHooks().apply {
            onTransfer = { report ->
                state.value = state.value.copy(phase = SpeedRunPhase.Stopping, status = "正在停止")
                report(SpeedSample(10, 80))
                awaitCancellation()
            }
        }
        val run = launch { SpeedRunner(hooks, state).run(request) }
        runCurrent()
        assertEquals(SpeedRunPhase.Stopping, state.value.phase)
        assertEquals("正在停止", state.value.status)
        assertTrue(state.value.busy)
        run.cancel()
        run.join()
        assertEquals(SpeedRunPhase.Finished, state.value.phase)
        assertEquals("已停止", state.value.status)
        assertTrue("speed_cancel" in hooks.events)
        assertTrue(hooks.saved.isEmpty())
    }

    @Test fun transportErrorWhileStoppingIsReportedAsStopped() = runTest {
        val hooks = FakeHooks().apply {
            onTransfer = {
                state.value = state.value.copy(phase = SpeedRunPhase.Stopping)
                throw IOException("Socket closed")
            }
        }
        SpeedRunner(hooks, state).run(request)
        assertEquals("已停止", state.value.status)
        assertTrue("speed_cancel" in hooks.events)
        assertFalse("speed_error" in hooks.events)
    }

    @Test fun transferErrorFinishesWithItsMessage() = runTest {
        val hooks = FakeHooks().apply { onTransfer = { throw IOException("服务器拒绝连接") } }
        SpeedRunner(hooks, state).run(request)
        assertEquals(SpeedRunPhase.Finished, state.value.phase)
        assertEquals("服务器拒绝连接", state.value.status)
        assertNull(state.value.sample)
        assertTrue("speed_error" in hooks.events)
    }

    /** #117: the screen only observes; cancelling its scope must not touch the run. */
    @Test fun cancellingAnObserverScopeDoesNotCancelTheRun() = runTest {
        val gate = CompletableDeferred<SpeedResult>()
        val hooks = FakeHooks().apply { onTransfer = { report -> report(SpeedSample(1, 8)); gate.await() } }
        val owner = launch { SpeedRunner(hooks, state).run(request.copy(repeats = 1)) }
        val page = launch { state.collect { } }
        runCurrent()
        page.cancel()
        runCurrent()
        assertTrue(owner.isActive)
        assertEquals(SpeedRunPhase.Running, state.value.phase)
        gate.complete(SpeedResult(1_000, 1.0, 8_000))
        advanceUntilIdle()
        assertEquals(SpeedRunPhase.Finished, state.value.phase)
        assertEquals(listOf(1), hooks.saved)
    }
}
