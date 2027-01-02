package com.craxiom.networksurvey.ui

import com.craxiom.networksurvey.ui.rootdiag.shouldUseAndroidCqtFallback
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** Track building and drawing moved to indoor/IndoorTrack (IndoorGeometryTest) and ui/indoor/IndoorCanvas. */
class CqtTrackDrawingTest {
    @Test fun staleDiagDoesNotPermitAndroidCqtFallback() {
        assertFalse(shouldUseAndroidCqtFallback("diag"))
        assertEquals(true, shouldUseAndroidCqtFallback("android"))
    }
}
