package com.craxiom.networksurvey.ui.main

import com.craxiom.networksurvey.ui.rootdiag.QmdlPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExitBackPolicyTest {
    @Test
    fun firstPressOnlyHints() {
        assertEquals(ExitBackPolicy.Action.Hint, ExitBackPolicy.onBack(10_000L, null))
    }

    @Test
    fun secondPressWithinWindowConfirms() {
        assertEquals(ExitBackPolicy.Action.Confirm, ExitBackPolicy.onBack(11_500L, 10_000L))
        assertEquals(ExitBackPolicy.Action.Confirm,
            ExitBackPolicy.onBack(10_000L + ExitBackPolicy.DOUBLE_PRESS_WINDOW_MS, 10_000L))
    }

    @Test
    fun slowSecondPressStartsOver() {
        assertEquals(ExitBackPolicy.Action.Hint,
            ExitBackPolicy.onBack(10_001L + ExitBackPolicy.DOUBLE_PRESS_WINDOW_MS, 10_000L))
    }

    @Test
    fun clockGoingBackwardsDoesNotConfirm() {
        assertEquals(ExitBackPolicy.Action.Hint, ExitBackPolicy.onBack(9_000L, 10_000L))
    }

    @Test
    fun onlyTheHomeRootWithNothingToPopIsIntercepted() {
        assertTrue(ExitBackPolicy.isAtHomeRoot(NavDrawerOption.None.name, hasPreviousEntry = false))
        assertFalse(ExitBackPolicy.isAtHomeRoot(NavDrawerOption.None.name, hasPreviousEntry = true))
        assertFalse(ExitBackPolicy.isAtHomeRoot(NavOption.TestPlans.name, hasPreviousEntry = true))
        assertFalse(ExitBackPolicy.isAtHomeRoot(NavDrawerOption.SpeedTest.name, hasPreviousEntry = false))
        assertFalse(ExitBackPolicy.isAtHomeRoot(null, hasPreviousEntry = false))
    }

    @Test
    fun noRunningTasksWhenEverythingIsIdle() {
        assertEquals(emptyList<RunningTask>(), ExitBackPolicy.runningTasks(
            diagServiceActive = false, recordingPhase = QmdlPhase.Idle,
            testPlanBusy = false, speedTestBusy = false, surveyLogging = false,
        ))
    }

    @Test
    fun listsEveryRunningTaskInDisplayOrder() {
        assertEquals(
            listOf(RunningTask.DiagCollection, RunningTask.Recording, RunningTask.TestPlan,
                RunningTask.SpeedTest, RunningTask.SurveyLogging),
            ExitBackPolicy.runningTasks(
                diagServiceActive = true, recordingPhase = QmdlPhase.Recording,
                testPlanBusy = true, speedTestBusy = true, surveyLogging = true,
            ),
        )
    }

    @Test
    fun startingAndStoppingRecordingsCountAsRunning() {
        for (phase in listOf(QmdlPhase.Starting, QmdlPhase.Stopping)) {
            assertEquals(listOf(RunningTask.Recording), ExitBackPolicy.runningTasks(
                diagServiceActive = false, recordingPhase = phase,
                testPlanBusy = false, speedTestBusy = false, surveyLogging = false,
            ))
        }
    }
}
