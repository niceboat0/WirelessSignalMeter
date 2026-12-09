package com.craxiom.networksurvey.services

import com.craxiom.networksurvey.model.*
import com.craxiom.networksurvey.ui.rootdiag.TaskRecordingFormat
import com.craxiom.networksurvey.ui.speedtest.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TestPlanExecutorTest {
    private fun step(name: String, repeats: Int = 1, enabled: Boolean = true, interval: Int = 0) =
        TestStep(name = name, enabled = enabled, server = SpeedServer(SpeedProtocol.HTTP, "https://example.invalid/test"),
            repeats = repeats, intervalSeconds = interval)

    private class Hooks : TestExecutionHooks {
        val transfers = mutableListOf<String>()
        val saved = linkedMapOf<Int, TestAttempt>()
        val order = mutableListOf<String>()
        var outcome: TestRunOutcome? = null
        var detail = ""
        var prepareAction: suspend () -> Unit = {}
        var readyAction: suspend () -> Unit = {}
        var transferAction: suspend (TestStep) -> Unit = {}
        var finalizeAction: suspend () -> String? = { null }
        var saveAction: suspend (TestAttempt) -> Unit = {}
        override suspend fun prepare(plan: TestPlan): String { prepareAction(); return "task" }
        override suspend fun ready() { readyAction() }
        override suspend fun transfer(step: TestStep, report: (SpeedSample) -> Unit): SpeedResult {
            transfers += step.title
            transferAction(step)
            report(SpeedSample(300, 800))
            return SpeedResult(300, 3.0, 900)
        }
        override suspend fun save(attempt: TestAttempt) { saved[attempt.ordinal] = attempt; saveAction(attempt) }
        override suspend fun finalizeRecording(): String? { order += "finalize"; return finalizeAction() }
        override suspend fun complete(outcome: TestRunOutcome, detail: String) {
            order += "complete"; this.outcome = outcome; this.detail = detail
        }
        override fun errorMessage(error: Exception) = error.message.orEmpty()
    }

    @Test fun loopsFollowEnabledOrderAndRepeatWithinEachItem() = runTest {
        val hooks = Hooks()
        val states = mutableListOf<TestExecutionState>()
        TestPlanExecutor(hooks, states::add).execute(TestPlan(steps = listOf(step("download", 2),
            step("disabled", enabled = false), step("upload")), loops = 2))
        assertEquals(listOf("download", "download", "upload", "download", "download", "upload"), hooks.transfers)
        assertEquals(listOf(1, 2, 3, 4, 5, 6), hooks.saved.keys.toList())
        assertEquals(listOf(1, 1, 1, 2, 2, 2), hooks.saved.values.map { it.loop })
        assertEquals(TestRunOutcome.Completed, hooks.outcome)
        assertEquals(listOf("finalize", "complete"), hooks.order)
        assertEquals(TestExecutionPhase.Finished, states.last().phase)
    }

    @Test fun editorMutationsDoNotChangeAnExecutingSnapshot() = runTest {
        val hooks = Hooks()
        val steps = mutableListOf(step("original"))
        hooks.prepareAction = { steps.clear(); steps += step("changed") }
        TestPlanExecutor(hooks, {}).execute(TestPlan(steps = steps))
        assertEquals(listOf("original"), hooks.transfers)
    }

    @Test fun failedItemIsPersistedAndContinuePolicyExecutesTheRest() = runTest {
        val hooks = Hooks()
        hooks.transferAction = { if (it.title == "bad") error("connection failed") }
        TestPlanExecutor(hooks, {}).execute(TestPlan(steps = listOf(step("bad"), step("good"))))
        assertEquals(listOf("bad", "good"), hooks.transfers)
        assertEquals(TestRunOutcome.Failed, hooks.saved[1]?.outcome)
        assertEquals(TestRunOutcome.Completed, hooks.saved[2]?.outcome)
        assertEquals(TestRunOutcome.Failed, hooks.outcome)
    }

    @Test fun stopOnFailureDoesNotSendTheNextRequest() = runTest {
        val hooks = Hooks()
        hooks.transferAction = { error("failed") }
        TestPlanExecutor(hooks, {}).execute(TestPlan(steps = listOf(step("bad"), step("never")), stopOnFailure = true))
        assertEquals(listOf("bad"), hooks.transfers)
        assertEquals(TestRunOutcome.Failed, hooks.outcome)
    }

    @Test fun cancelDuringTransferSavesCancellationThenWaitsForFinalization() = runTest {
        val hooks = Hooks()
        hooks.transferAction = { awaitCancellation() }
        hooks.finalizeAction = { delay(1_000); hooks.order += "archived"; null }
        val job = launch { TestPlanExecutor(hooks, {}).execute(TestPlan(steps = listOf(step("active"), step("never")))) }
        runCurrent()
        job.cancel()
        runCurrent()
        assertEquals(TestRunOutcome.Cancelled, hooks.saved[1]?.outcome)
        assertNull(hooks.outcome)
        advanceUntilIdle()
        assertEquals(listOf("finalize", "archived", "complete"), hooks.order)
        assertEquals(TestRunOutcome.Cancelled, hooks.outcome)
        assertEquals(listOf("active"), hooks.transfers)
    }

    @Test fun cancelDuringIntervalNeverStartsTheNextAttempt() = runTest {
        val hooks = Hooks()
        val job = launch { TestPlanExecutor(hooks, {}).execute(TestPlan(steps = listOf(step("first", 2, interval = 10)))) }
        runCurrent()
        advanceTimeBy(2_000)
        job.cancelAndJoin()
        assertEquals(listOf("first"), hooks.transfers)
        assertEquals(TestRunOutcome.Cancelled, hooks.outcome)
        assertEquals(TestRunOutcome.Completed, hooks.saved[1]?.outcome)
    }

    @Test fun recordingPreparationFailureNeverSendsTrafficAndStillCleansUp() = runTest {
        val hooks = Hooks()
        hooks.readyAction = { error("recording unavailable") }
        TestPlanExecutor(hooks, {}).execute(TestPlan(steps = listOf(step("never")), recording = TaskRecordingFormat.Qmdl))
        assertTrue(hooks.transfers.isEmpty())
        assertEquals(TestRunOutcome.Failed, hooks.outcome)
        assertEquals(listOf("finalize", "complete"), hooks.order)
    }

    @Test fun cancelDuringPreparationFinalizesWithoutStartingAnAttempt() = runTest {
        val hooks = Hooks()
        hooks.readyAction = { awaitCancellation() }
        val job = launch { TestPlanExecutor(hooks, {}).execute(TestPlan(steps = listOf(step("never")))) }
        runCurrent()
        job.cancelAndJoin()
        assertTrue(hooks.transfers.isEmpty())
        assertTrue(hooks.saved.isEmpty())
        assertEquals(TestRunOutcome.Cancelled, hooks.outcome)
    }

    @Test fun fileFinalizationFailureDoesNotReportSuccess() = runTest {
        val hooks = Hooks()
        hooks.finalizeAction = { "recording empty" }
        TestPlanExecutor(hooks, {}).execute(TestPlan(steps = listOf(step("done"))))
        assertEquals(TestRunOutcome.Failed, hooks.outcome)
        assertEquals("recording empty", hooks.detail)
    }

    @Test fun secondaryHistoryWriteFailureNeverReplacesTheActualSuccessfulResult() = runTest {
        val hooks = Hooks()
        hooks.saveAction = { if (it.outcome == TestRunOutcome.Completed) error("history storage failed") }
        TestPlanExecutor(hooks, {}).execute(TestPlan(steps = listOf(step("done"), step("never"))))
        assertEquals(TestRunOutcome.Completed, hooks.saved[1]?.outcome)
        assertEquals(300L, hooks.saved[1]?.result?.bytes)
        assertEquals(listOf("done"), hooks.transfers)
        assertEquals(TestRunOutcome.Failed, hooks.outcome)
        assertEquals("history storage failed", hooks.detail)
    }

    @Test fun processServiceInterruptionIsNotLabelledAsAUserStop() = runTest {
        val hooks = Hooks()
        hooks.transferAction = { awaitCancellation() }
        val job = launch { TestPlanExecutor(hooks, {}).execute(TestPlan(steps = listOf(step("active")))) }
        runCurrent()
        job.cancel(TestExecutionCancellation("service interrupted", TestRunOutcome.Interrupted))
        job.join()
        assertEquals(TestRunOutcome.Interrupted, hooks.outcome)
        assertEquals("service interrupted", hooks.detail)
    }

    @Test fun emptyOrFullyDisabledPlanCannotStartTraffic() = runTest {
        for (steps in listOf(emptyList(), listOf(step("disabled", enabled = false)))) {
            val hooks = Hooks()
            TestPlanExecutor(hooks, {}).execute(TestPlan(steps = steps))
            assertTrue(hooks.transfers.isEmpty())
            assertEquals(TestRunOutcome.Failed, hooks.outcome)
        }
    }
}
