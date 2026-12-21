package com.craxiom.networksurvey.ui.rootdiag

import com.craxiom.networksurvey.model.TestPlan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = android.app.Application::class)
class RecordingSmallItemsTest {
    @Test
    fun startDialogDefaultsToCsvWithoutRootDiag() {
        assertFalse(TaskRecordingFormat.diagAvailable(null))
        assertFalse(TaskRecordingFormat.diagAvailable(RootDiagStatus.Denied))
        assertFalse(TaskRecordingFormat.diagAvailable(RootDiagStatus.Unavailable))
        assertFalse(TaskRecordingFormat.diagAvailable(RootDiagStatus.Checking))
        assertTrue(TaskRecordingFormat.diagAvailable(RootDiagStatus.Running))
        assertTrue(TaskRecordingFormat.diagAvailable(RootDiagStatus.Stopped))

        assertEquals(TaskRecordingFormat.Csv, TaskRecordingFormat.startDefault(null, diagAvailable = false))
        assertEquals(TaskRecordingFormat.Csv, TaskRecordingFormat.startDefault(TaskRecordingFormat.Qmdl, diagAvailable = false))
        assertEquals(TaskRecordingFormat.Csv, TaskRecordingFormat.startDefault(TaskRecordingFormat.None, diagAvailable = false))
        assertEquals(TaskRecordingFormat.Qmdl, TaskRecordingFormat.startDefault(null, diagAvailable = true))
        assertEquals(TaskRecordingFormat.Qmdl, TaskRecordingFormat.startDefault(TaskRecordingFormat.Dlf, diagAvailable = true))
        assertEquals(TaskRecordingFormat.Csv, TaskRecordingFormat.startDefault(TaskRecordingFormat.Csv, diagAvailable = true))
    }

    @Test
    fun recordingDropCountShowsOnlyWhileRecording() {
        assertEquals(3L, DiagOverlaySnapshot(recording = true, recordingDropped = 3).recordingDropCount())
        assertEquals(0L, DiagOverlaySnapshot(recording = true).recordingDropCount())
        assertNull(DiagOverlaySnapshot(recording = false, recordingDropped = 3).recordingDropCount())
        assertEquals(0L, QmdlState().droppedRecords)
    }

    @Test
    fun legacyVolumeFieldsNoLongerFailValidation() {
        for (volume in listOf(0, 8, 2048)) {
            TestPlan(name = "recording", recording = TaskRecordingFormat.Qmdl, recordingOnly = true,
                volumeMiB = volume, volumeMinutes = 999).validate()
        }
    }
}
