package com.craxiom.networksurvey.ui.rootdiag

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ThroughputRatesTest {
    @Test
    fun countsReservedBlocksPerSecond() {
        assertEquals(44.0, rbPerSecond(11.0, 4.0, 1_000.0) ?: Double.NaN, 0.001)
        assertEquals(220.0, rbPerSecond(11.0, 20.0, 1_000.0) ?: Double.NaN, 0.001)
        assertEquals(27.5, rbPerSecond(11.0, 1.0, 400.0) ?: Double.NaN, 0.001)
    }

    @Test
    fun keepsARealZeroAndRejectsMissingOrInvalidWindows() {
        assertEquals(0.0, rbPerSecond(0.0, 4.0, 1_000.0) ?: Double.NaN, 0.001)
        assertEquals(0.0, rbPerSecond(11.0, 0.0, 1_000.0) ?: Double.NaN, 0.001)
        assertNull(rbPerSecond(null, 4.0, 1_000.0))
        assertNull(rbPerSecond(11.0, null, 1_000.0))
        assertNull(rbPerSecond(11.0, 4.0, null))
        assertNull(rbPerSecond(11.0, 4.0, 0.0))
        assertNull(rbPerSecond(11.0, 4.0, -5.0))
        assertNull(rbPerSecond(-1.0, 4.0, 1_000.0))
        assertNull(rbPerSecond(Double.NaN, 4.0, 1_000.0))
    }
}
