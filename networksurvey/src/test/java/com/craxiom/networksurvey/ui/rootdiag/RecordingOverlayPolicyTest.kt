package com.craxiom.networksurvey.ui.rootdiag

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingOverlayPolicyTest {
    @Test
    fun missingOverlayPermissionStillStartsWithNotificationHint() {
        assertFalse(RecordingOverlayPolicy.wantOverlay(false))
        assertTrue(RecordingOverlayPolicy.notificationOnlyHint(false))
        assertTrue(RecordingOverlayPolicy.wantOverlay(true))
        assertFalse(RecordingOverlayPolicy.notificationOnlyHint(true))
    }
}
