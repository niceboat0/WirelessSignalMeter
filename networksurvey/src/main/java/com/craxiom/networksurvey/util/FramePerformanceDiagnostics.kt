package com.craxiom.networksurvey.util

import android.view.FrameMetrics
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Window frame-time accounting used by the diagnostic export.
 *
 * Besides the global averages this keeps a per-screen attribution ("signal",
 * "band_lock", "signaling", ...) so a jank report can name the screen that
 * missed its deadline instead of only reporting one aggregate number. A screen
 * tags itself with [tag] while it is the visible one; frames are then counted
 * against that tag.
 */
object FramePerformanceDiagnostics {
    /** A frame slower than this is reported as a visible hitch. */
    private const val HITCH_NS = 24_000_000L
    private const val MAX_SLOW_FRAMES = 12

    private val frames = AtomicLong()
    private val liveRows = AtomicLong()
    private val liveDelayMs = AtomicLong()
    private val liveMaxMs = AtomicLong()
    private val liveQueueWaitMs = AtomicLong()
    private val liveQueueWaitMaxMs = AtomicLong()
    private val liveSlow = AtomicLong()
    private val lastLiveId = AtomicLong(-1)
    private val lastLiveDrawMs = AtomicLong(-1)
    private val liveUnder50 = AtomicLong()
    private val liveUnder100 = AtomicLong()
    private val liveWaitUnder100 = AtomicLong()
    private val liveWait100To500 = AtomicLong()
    private val liveWait500To2000 = AtomicLong()
    private val liveWait2000To10000 = AtomicLong()
    private val liveWaitAtLeast10000 = AtomicLong()

    fun recordLiveDraw(id: Long, receivedAt: Long, shownAt: Long = receivedAt) {
        if (id <= lastLiveId.get()) return
        lastLiveId.set(id)
        val now = SystemClock.elapsedRealtime()
        val previous = lastLiveDrawMs.getAndSet(now)
        if (previous >= 0) {
            if (now - previous < 50L) liveUnder50.incrementAndGet()
            if (now - previous < 100L) liveUnder100.incrementAndGet()
        }
        val delay = (now - receivedAt).coerceAtLeast(0L)
        val wait = (shownAt - receivedAt).coerceAtLeast(0L)
        liveRows.incrementAndGet()
        liveDelayMs.addAndGet(delay)
        updateMax(liveMaxMs, delay)
        liveQueueWaitMs.addAndGet(wait)
        updateMax(liveQueueWaitMaxMs, wait)
        when {
            wait < 100L -> liveWaitUnder100.incrementAndGet()
            wait < 500L -> liveWait100To500.incrementAndGet()
            wait < 2_000L -> liveWait500To2000.incrementAndGet()
            wait < 10_000L -> liveWait2000To10000.incrementAndGet()
            else -> liveWaitAtLeast10000.incrementAndGet()
        }
        if (delay >= 500) liveSlow.incrementAndGet()
    }
    private val callbackDrops = AtomicLong()
    private val deadlineSamples = AtomicLong()
    private val deadlineMisses = AtomicLong()
    private val totalNs = AtomicLong()
    private val maxTotalNs = AtomicLong()
    private val maxLayoutNs = AtomicLong()
    private val maxDrawNs = AtomicLong()
    private val maxSyncNs = AtomicLong()
    private val maxGpuNs = AtomicLong()

    private val framesByScreen = ConcurrentHashMap<String, AtomicLong>()
    private val hitchesByScreen = ConcurrentHashMap<String, AtomicLong>()
    private val totalMaxByScreen = ConcurrentHashMap<String, AtomicLong>()
    private val layoutMaxByScreen = ConcurrentHashMap<String, AtomicLong>()
    private val drawMaxByScreen = ConcurrentHashMap<String, AtomicLong>()
    private val worstNs = AtomicLong()
    private val worstScreen = AtomicReference("")
    private val slowFrames = ArrayList<Pair<Long, JSONObject>>(MAX_SLOW_FRAMES)

    @Volatile
    private var screen = "app"

    /** Name the screen that is currently visible; pass "" when it goes away. */
    fun tag(name: String) {
        screen = name.ifBlank { "app" }
    }

    fun record(metrics: FrameMetrics, droppedSinceLastCallback: Int = 0) {
        if (droppedSinceLastCallback > 0) callbackDrops.addAndGet(droppedSinceLastCallback.toLong())
        val total = metrics.getMetric(FrameMetrics.TOTAL_DURATION)
        if (total <= 0L) return
        frames.incrementAndGet()
        totalNs.addAndGet(total)
        updateMax(maxTotalNs, total)
        updateMax(maxLayoutNs, metrics.getMetric(FrameMetrics.LAYOUT_MEASURE_DURATION))
        updateMax(maxDrawNs, metrics.getMetric(FrameMetrics.DRAW_DURATION))
        updateMax(maxSyncNs, metrics.getMetric(FrameMetrics.SYNC_DURATION))
        updateMax(maxGpuNs, metrics.getMetric(FrameMetrics.GPU_DURATION))

        val at = screen
        framesByScreen.getOrPut(at) { AtomicLong() }.incrementAndGet()
        updateMax(totalMaxByScreen.getOrPut(at) { AtomicLong() }, total)
        updateMax(layoutMaxByScreen.getOrPut(at) { AtomicLong() }, metrics.getMetric(FrameMetrics.LAYOUT_MEASURE_DURATION))
        updateMax(drawMaxByScreen.getOrPut(at) { AtomicLong() }, metrics.getMetric(FrameMetrics.DRAW_DURATION))
        if (total > HITCH_NS) hitchesByScreen.getOrPut(at) { AtomicLong() }.incrementAndGet()
        if (total > worstNs.get()) {
            worstNs.set(total)
            worstScreen.set(at)
        }

        val deadline = metrics.getMetric(FrameMetrics.DEADLINE)
        if (deadline > 0L) {
            deadlineSamples.incrementAndGet()
            if (total > deadline) deadlineMisses.incrementAndGet()
        }
        if (total > HITCH_NS) recordSlowFrame(at, total, deadline, metrics)
    }

    private fun recordSlowFrame(at: String, total: Long, deadline: Long, metrics: FrameMetrics) {
        synchronized(slowFrames) {
            if (slowFrames.size == MAX_SLOW_FRAMES && total <= slowFrames.last().first) return
            fun ms(metric: Int) = metrics.getMetric(metric).takeIf { it >= 0L }?.div(1_000_000.0)
            val frame = JSONObject()
                .put("observed_time_ms", System.currentTimeMillis())
                .put("observed_elapsed_ms", SystemClock.elapsedRealtime())
                .put("screen", at)
                .put("first_draw", metrics.getMetric(FrameMetrics.FIRST_DRAW_FRAME) == 1L)
                .put("total_ms", total / 1_000_000.0)
                .put("deadline_ms", deadline.takeIf { it > 0L }?.div(1_000_000.0) ?: JSONObject.NULL)
                .put("unknown_delay_ms", ms(FrameMetrics.UNKNOWN_DELAY_DURATION) ?: JSONObject.NULL)
                .put("input_ms", ms(FrameMetrics.INPUT_HANDLING_DURATION) ?: JSONObject.NULL)
                .put("animation_ms", ms(FrameMetrics.ANIMATION_DURATION) ?: JSONObject.NULL)
                .put("layout_ms", ms(FrameMetrics.LAYOUT_MEASURE_DURATION) ?: JSONObject.NULL)
                .put("draw_ms", ms(FrameMetrics.DRAW_DURATION) ?: JSONObject.NULL)
                .put("sync_ms", ms(FrameMetrics.SYNC_DURATION) ?: JSONObject.NULL)
                .put("command_ms", ms(FrameMetrics.COMMAND_ISSUE_DURATION) ?: JSONObject.NULL)
                .put("swap_ms", ms(FrameMetrics.SWAP_BUFFERS_DURATION) ?: JSONObject.NULL)
                .put("gpu_ms", ms(FrameMetrics.GPU_DURATION) ?: JSONObject.NULL)
            slowFrames.add(total to frame)
            slowFrames.sortByDescending { it.first }
            if (slowFrames.size > MAX_SLOW_FRAMES) slowFrames.removeAt(slowFrames.lastIndex)
        }
    }

    fun snapshot() = JSONObject()
        .put("type", "frame_performance")
        .put("samples", frames.get())
        .put("live_rows_drawn", liveRows.get())
        // Kept for older readers; this is scheduling/queue age at draw time, not frame duration.
        .put("live_draw_avg_ms", liveDelayMs.get().toDouble() / liveRows.get().coerceAtLeast(1L))
        .put("live_draw_max_ms", liveMaxMs.get())
        .put("live_draw_over_500ms", liveSlow.get())
        .put("live_queue_wait_definition", "elapsed time from row receive to entering the visible set")
        .put("live_queue_wait_avg_ms", liveQueueWaitMs.get().toDouble() / liveRows.get().coerceAtLeast(1L))
        .put("live_queue_wait_max_ms", liveQueueWaitMaxMs.get())
        .put("live_queue_wait_under_100ms", liveWaitUnder100.get())
        .put("live_queue_wait_100_500ms", liveWait100To500.get())
        .put("live_queue_wait_500_2000ms", liveWait500To2000.get())
        .put("live_queue_wait_2000_10000ms", liveWait2000To10000.get())
        .put("live_queue_wait_at_least_10000ms", liveWaitAtLeast10000.get())
        .put("live_draw_callback_delay_avg_ms", liveDelayMs.get().toDouble() / liveRows.get().coerceAtLeast(1L))
        .put("live_draw_callback_delay_max_ms", liveMaxMs.get())
        .put("live_draw_gap_under_50ms", liveUnder50.get())
        .put("live_draw_gap_under_100ms", liveUnder100.get())
        .put("callback_drops", callbackDrops.get())
        .put("deadline_samples", deadlineSamples.get())
        .put("deadline_misses", deadlineMisses.get())
        .put("total_avg_ms", totalNs.get().toDouble() / frames.get().coerceAtLeast(1L) / 1_000_000.0)
        .put("total_max_ms", maxTotalNs.get().toDouble() / 1_000_000.0)
        .put("layout_max_ms", maxLayoutNs.get().toDouble() / 1_000_000.0)
        .put("draw_max_ms", maxDrawNs.get().toDouble() / 1_000_000.0)
        .put("sync_max_ms", maxSyncNs.get().toDouble() / 1_000_000.0)
        .put("gpu_max_ms", maxGpuNs.get().toDouble() / 1_000_000.0)
        .put("total_ns", totalNs.get())
        .put("total_max_ns", maxTotalNs.get())
        .put("layout_max_ns", maxLayoutNs.get())
        .put("draw_max_ns", maxDrawNs.get())
        .put("sync_max_ns", maxSyncNs.get())
        .put("gpu_max_ns", maxGpuNs.get())
        .put("screen", screen)
        .put("worst_screen", worstScreen.get())
        .put("worst_ms", worstNs.get().toDouble() / 1_000_000.0)
        .put("hitches_by_screen", counters(hitchesByScreen))
        .put("frames_by_screen", counters(framesByScreen))
        .put("total_max_ms_by_screen", millisByScreen(totalMaxByScreen))
        .put("layout_max_ms_by_screen", millisByScreen(layoutMaxByScreen))
        .put("draw_max_ms_by_screen", millisByScreen(drawMaxByScreen))
        .put("slowest_frames", synchronized(slowFrames) { JSONArray(slowFrames.map { it.second }) })

    private fun counters(source: Map<String, AtomicLong>) = JSONObject().apply {
        source.entries.sortedByDescending { it.value.get() }.forEach { (name, value) ->
            put(name, value.get())
        }
    }

    private fun millisByScreen(source: Map<String, AtomicLong>) = JSONObject().apply {
        source.entries.sortedByDescending { it.value.get() }.forEach { (name, value) ->
            put(name, value.get().toDouble() / 1_000_000.0)
        }
    }

    private fun updateMax(target: AtomicLong, value: Long) {
        if (value <= 0L) return
        target.accumulateAndGet(value) { current, candidate -> maxOf(current, candidate) }
    }
}
