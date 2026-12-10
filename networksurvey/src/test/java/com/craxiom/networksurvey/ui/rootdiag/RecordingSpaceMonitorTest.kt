package com.craxiom.networksurvey.ui.rootdiag

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RecordingSpaceMonitorTest {
    private val mb = 1024L * 1024

    @Test
    fun thresholdIs500MbAndIntervalTenSeconds() {
        assertEquals(500 * mb, RecordingSpaceMonitor.THRESHOLD_BYTES)
        assertEquals(10_000L, RecordingSpaceMonitor.INTERVAL_MS)
        assertTrue(RecordingSpaceMonitor.isLow(500 * mb - 1))
        assertFalse(RecordingSpaceMonitor.isLow(500 * mb))
        assertFalse(RecordingSpaceMonitor.isLow(null))
        assertFalse(RecordingSpaceMonitor.isLow(-1))
    }

    @Test
    fun checksEveryIntervalAndStopsOnceWhenLow() = runTest {
        val readings = ArrayDeque(listOf(2_000 * mb, 900 * mb, null, 499 * mb, 100 * mb))
        var checks = 0
        val stops = mutableListOf<Long>()
        val job = launch {
            RecordingSpaceMonitor(
                freeBytes = { checks++; readings.removeFirst() },
                onLowSpace = { stops += it },
            ).run()
        }
        runCurrent()
        assertEquals(1, checks)
        advanceTimeBy(9_999); runCurrent()
        assertEquals(1, checks)
        advanceTimeBy(1); runCurrent()
        assertEquals(2, checks)
        advanceTimeBy(20_000); runCurrent()
        // Unreadable value skipped; low reading stops exactly once.
        assertEquals(4, checks)
        assertEquals(listOf(499 * mb), stops)
        assertTrue(job.isCompleted)
    }
}
