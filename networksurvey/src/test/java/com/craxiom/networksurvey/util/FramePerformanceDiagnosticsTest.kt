package com.craxiom.networksurvey.util

import android.app.Application
import android.view.FrameMetrics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.FrameMetricsBuilder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class FramePerformanceDiagnosticsTest {
    @Test
    fun reportsLiveQueueWaitSeparatelyFromDrawCallbackDelay() {
        val before = FramePerformanceDiagnostics.snapshot()
        val id = System.currentTimeMillis()
        val receivedAt = android.os.SystemClock.elapsedRealtime() - 1_200L
        val shownAt = receivedAt + 1_000L

        FramePerformanceDiagnostics.recordLiveDraw(id, receivedAt, shownAt)

        val after = FramePerformanceDiagnostics.snapshot()
        assertEquals("elapsed time from row receive to entering the visible set",
            after.getString("live_queue_wait_definition"))
        assertEquals(before.getLong("live_queue_wait_500_2000ms") + 1,
            after.getLong("live_queue_wait_500_2000ms"))
        assertEquals(1_000.0, after.getDouble("live_queue_wait_avg_ms"), 0.001)
        assertTrue(after.getDouble("live_draw_callback_delay_avg_ms") >= 1_000.0)
    }

    @Test
    fun keepsBoundedSlowFramesWithTheirOwnStageTimingsAndStartupFlag() {
        FramePerformanceDiagnostics.tag("home:signal")
        repeat(20) { index ->
            FramePerformanceDiagnostics.record(
                FrameMetricsBuilder()
                    .setMetric(FrameMetrics.DRAW_DURATION, (index + 1) * 4_000_000L)
                    .setMetric(FrameMetrics.LAYOUT_MEASURE_DURATION, 2_000_000L)
                    .setMetric(FrameMetrics.FIRST_DRAW_FRAME, if (index == 19) 1L else 0L)
                    .build(),
            )
        }
        val snapshot = FramePerformanceDiagnostics.snapshot()
        val frames = snapshot.getJSONArray("slowest_frames")
        assertEquals(12, frames.length())
        val worst = frames.getJSONObject(0)
        assertEquals("home:signal", worst.getString("screen"))
        assertEquals(80.0, worst.getDouble("draw_ms"), 0.001)
        assertEquals(2.0, worst.getDouble("layout_ms"), 0.001)
        assertTrue(worst.getBoolean("first_draw"))
        assertTrue(worst.getLong("observed_time_ms") > 0)
        assertFalse(frames.getJSONObject(1).getBoolean("first_draw"))
        for (i in 1 until frames.length()) {
            assertTrue(frames.getJSONObject(i - 1).getDouble("total_ms") >= frames.getJSONObject(i).getDouble("total_ms"))
        }
    }
}
