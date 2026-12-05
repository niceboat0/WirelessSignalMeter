package com.craxiom.networksurvey.services

import com.craxiom.networksurvey.model.*
import com.craxiom.networksurvey.ui.speedtest.SpeedResult
import com.craxiom.networksurvey.ui.speedtest.SpeedSample
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal enum class TestExecutionPhase(val label: String) {
    Idle("未开始"), Preparing("正在准备"), Running("正在测试"), Waiting("间隔等待"),
    Stopping("正在停止"), Finalizing("正在保存"), Finished("已结束"),
}

internal data class TestExecutionState(
    val phase: TestExecutionPhase = TestExecutionPhase.Idle,
    val planName: String = "",
    val taskId: String? = null,
    val ordinal: Int = 0,
    val total: Int = 0,
    val stepTitle: String = "",
    val sample: SpeedSample? = null,
    val waitSeconds: Int = 0,
    val outcome: TestRunOutcome? = null,
    val detail: String = "",
) {
    val busy: Boolean get() = phase != TestExecutionPhase.Idle && phase != TestExecutionPhase.Finished
}

internal interface TestExecutionHooks {
    suspend fun prepare(plan: TestPlan): String
    suspend fun ready()
    suspend fun transfer(step: TestStep, report: (SpeedSample) -> Unit): SpeedResult
    suspend fun save(attempt: TestAttempt)
    suspend fun finalizeRecording(): String?
    suspend fun complete(outcome: TestRunOutcome, detail: String)
    fun errorMessage(error: Exception): String
}

/** No screen scope, Fragment, or mutable editor state participates in an executing plan. */
internal class TestPlanExecutor(
    private val hooks: TestExecutionHooks,
    private val publish: (TestExecutionState) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
) {
    suspend fun execute(requested: TestPlan) {
        val plan = requested.snapshot()
        var state = TestExecutionState(TestExecutionPhase.Preparing, plan.name, total = plan.attempts)
        fun update(next: TestExecutionState) { state = next; publish(next) }
        update(state)
        var outcome = TestRunOutcome.Completed
        var detail = ""
        var cancelled: CancellationException? = null
        try {
            plan.validate()
            val taskId = hooks.prepare(plan)
            update(state.copy(taskId = taskId))
            hooks.ready()
            val steps = plan.steps.filter { it.enabled }
            for (loop in 1..plan.loops) for (step in steps) for (repeat in 1..step.repeats) {
                currentCoroutineContext().ensureActive()
                hooks.ready()
                val ordinal = state.ordinal + 1
                val startedAt = now()
                val started = TestAttempt(taskId, step.id, step.title, ordinal, loop, repeat,
                    startedAt, startedAt, TestRunOutcome.Running, upload = step.upload)
                hooks.save(started)
                update(state.copy(phase = TestExecutionPhase.Running, ordinal = ordinal,
                    stepTitle = step.title, sample = null, waitSeconds = 0))
                var failed = false
                val completed = try {
                    val reading = hooks.transfer(step) { update(state.copy(sample = it)) }
                    hooks.ready()
                    started.copy(endedAt = now(), outcome = TestRunOutcome.Completed, result = reading)
                } catch (stop: CancellationException) {
                    withContext(NonCancellable) {
                        hooks.save(started.copy(endedAt = now(),
                            outcome = (stop as? TestExecutionCancellation)?.outcome ?: TestRunOutcome.Cancelled,
                            detail = (stop as? TestExecutionCancellation)?.message ?: "用户停止测试"))
                    }
                    throw stop
                } catch (error: Exception) {
                    failed = true
                    outcome = TestRunOutcome.Failed
                    detail = hooks.errorMessage(error)
                    started.copy(endedAt = now(), outcome = TestRunOutcome.Failed, detail = detail)
                }
                // Storage failure is not a failed transfer and must not overwrite a completed reading.
                hooks.save(completed)
                if (failed && plan.stopOnFailure) throw TestPlanStopped(detail)
                if (ordinal < plan.attempts && step.intervalSeconds > 0) {
                    for (remaining in step.intervalSeconds downTo 1) {
                        update(state.copy(phase = TestExecutionPhase.Waiting, waitSeconds = remaining,
                            detail = if (failed) detail else ""))
                        delay(1_000)
                    }
                }
            }
        } catch (stop: CancellationException) {
            outcome = (stop as? TestExecutionCancellation)?.outcome ?: TestRunOutcome.Cancelled
            detail = (stop as? TestExecutionCancellation)?.message ?: "用户停止测试"
            cancelled = stop
        } catch (error: Exception) {
            outcome = TestRunOutcome.Failed
            detail = hooks.errorMessage(error)
        } finally {
            update(state.copy(phase = TestExecutionPhase.Finalizing, sample = null, waitSeconds = 0))
            withContext(NonCancellable) {
                try {
                    hooks.finalizeRecording()?.let { problem ->
                        detail = listOf(detail, problem).filter(String::isNotBlank).joinToString("；")
                        if (outcome == TestRunOutcome.Completed) outcome = TestRunOutcome.Failed
                    }
                } catch (error: Exception) {
                    detail = listOf(detail, hooks.errorMessage(error)).filter(String::isNotBlank).joinToString("；")
                    if (outcome == TestRunOutcome.Completed) outcome = TestRunOutcome.Failed
                }
                try {
                    hooks.complete(outcome, detail)
                } catch (_: Exception) {
                    outcome = TestRunOutcome.Failed
                    detail = "无法保存任务结果，请检查存储空间"
                }
            }
            update(state.copy(phase = TestExecutionPhase.Finished, outcome = outcome, detail = detail))
        }
        cancelled?.let { throw it }
    }
}

internal class TestPlanStopped(message: String) : IllegalStateException(message)

internal class TestExecutionCancellation(message: String, val outcome: TestRunOutcome) : CancellationException(message)
