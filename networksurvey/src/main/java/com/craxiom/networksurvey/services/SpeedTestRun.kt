package com.craxiom.networksurvey.services

import com.craxiom.networksurvey.ui.speedtest.SpeedResult
import com.craxiom.networksurvey.ui.speedtest.SpeedSample
import com.craxiom.networksurvey.ui.speedtest.SpeedServer
import com.craxiom.networksurvey.ui.speedtest.speedError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

/** Lifecycle of the quick speed test (#117); it is owned by [SpeedTestService], never by a screen. */
internal enum class SpeedRunPhase { Idle, Starting, Running, Waiting, Stopping, Finished }

/** Everything one quick speed test needs, validated by the screen before it is handed to the service. */
internal data class SpeedRunRequest(
    val server: SpeedServer,
    val upload: Boolean,
    /** Upload for [seconds] instead of a fixed [uploadMegabytes]; downloads are always timed. */
    val timed: Boolean,
    val seconds: Int?,
    val uploadMegabytes: Int?,
    val streams: Int,
    val repeats: Int,
    val intervalSeconds: Int,
    val ignoreSeconds: Int = 0,
)

internal data class SpeedRunState(
    val phase: SpeedRunPhase = SpeedRunPhase.Idle,
    val request: SpeedRunRequest? = null,
    val index: Int = 0,
    val status: String = "",
    val sample: SpeedSample? = null,
    val result: SpeedResult? = null,
    val values: List<Long> = emptyList(),
    /** Bumped after every saved record so the screen reloads its history. */
    val revision: Int = 0,
) {
    val busy: Boolean get() = phase != SpeedRunPhase.Idle && phase != SpeedRunPhase.Finished
    val total: Int get() = request?.repeats ?: 0
}

/** Side effects of a run, split out so the state machine is testable without network or database. */
internal interface SpeedRunHooks {
    /** Called once before the first transfer, e.g. to capture the active observation task. */
    suspend fun begin(request: SpeedRunRequest)
    suspend fun transfer(request: SpeedRunRequest, report: (SpeedSample) -> Unit): SpeedResult
    suspend fun save(request: SpeedRunRequest, index: Int, reading: SpeedResult)
    suspend fun event(kind: String, title: String, detail: String = "")
}

internal const val SPEED_PLOT_POINTS = 120

/**
 * Runs the repeats of one quick speed test and publishes every step into [state].
 * A stop request ([SpeedRunPhase.Stopping]) is kept until the run reaches [SpeedRunPhase.Finished],
 * so late samples from a closing transport cannot flip the screen back to "running".
 */
internal class SpeedRunner(
    private val hooks: SpeedRunHooks,
    private val state: MutableStateFlow<SpeedRunState>,
) {
    private fun move(transform: (SpeedRunState) -> SpeedRunState) = state.update { current ->
        val next = transform(current)
        if (current.phase == SpeedRunPhase.Stopping && next.phase != SpeedRunPhase.Finished) {
            next.copy(phase = SpeedRunPhase.Stopping, status = current.status)
        } else next
    }

    suspend fun run(request: SpeedRunRequest) {
        val count = request.repeats
        move { it.copy(phase = SpeedRunPhase.Running, request = request, status = "正在连接") }
        try {
            hooks.begin(request)
            for (index in 1..count) {
                move {
                    it.copy(phase = SpeedRunPhase.Running, request = request, index = index,
                        status = if (count == 1) "正在测速" else "正在进行第 $index / $count 次测速",
                        sample = null, result = null, values = emptyList())
                }
                val reading = hooks.transfer(request) { sample ->
                    move { it.copy(sample = sample, values = (it.values + sample.bitsPerSecond).takeLast(SPEED_PLOT_POINTS)) }
                }
                move { it.copy(result = reading) }
                hooks.save(request, index, reading)
                move { it.copy(revision = it.revision + 1) }
                if (index < count) {
                    move {
                        it.copy(phase = SpeedRunPhase.Waiting,
                            status = "已完成 $index / $count 次 · ${request.intervalSeconds} 秒后继续")
                    }
                    delay(request.intervalSeconds * 1_000L)
                }
            }
            state.update { it.copy(phase = SpeedRunPhase.Finished, status = "测速完成") }
        } catch (cancelled: CancellationException) {
            // Finished is published last so the run stays "busy" until its cleanup is done.
            withContext(NonCancellable) { runCatching { hooks.event("speed_cancel", "测速取消") } }
            state.update { it.copy(phase = SpeedRunPhase.Finished, status = "已停止") }
            throw cancelled
        } catch (error: Exception) {
            // Closing the transport on stop can surface as an I/O error instead of a cancellation.
            if (state.value.phase == SpeedRunPhase.Stopping) {
                withContext(NonCancellable) { runCatching { hooks.event("speed_cancel", "测速取消") } }
                state.update { it.copy(phase = SpeedRunPhase.Finished, status = "已停止") }
                return
            }
            val detail = speedError(error)
            withContext(NonCancellable) { runCatching { hooks.event("speed_error", "测速失败", detail) } }
            state.update { it.copy(phase = SpeedRunPhase.Finished, status = detail, sample = null) }
        }
    }
}
