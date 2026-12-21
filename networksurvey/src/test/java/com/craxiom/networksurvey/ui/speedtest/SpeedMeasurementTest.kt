package com.craxiom.networksurvey.ui.speedtest

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class SpeedMeasurementTest {
    @Test fun excludesWarmupBytesFromAverageButPreservesTraffic() {
        val measurement = SpeedMeasurement(2, 5)
        measurement.add(1_000_000, 1_000_000_000L)
        measurement.add(2_000_000, 2_999_999_999L)
        measurement.add(300, 3_000_000_000L)
        measurement.add(600, 5_000_000_000L)
        val result = measurement.snapshot().result(6_000_000_000L, 0)
        assertEquals(900L, result.bytes)
        assertEquals(3_000_900L, result.totalBytes)
        assertEquals(3.0, result.seconds, 0.0)
        assertEquals(2400L, result.average)
    }

    @Test fun zeroIgnoreRetainsExistingStatistics() {
        val measurement = SpeedMeasurement(0)
        measurement.add(100, 0)
        measurement.add(200, 1_000_000_000L)
        val result = measurement.snapshot().result(1_000_000_000L, 4000)
        assertEquals(300L, result.bytes)
        assertEquals(result.bytes, result.totalBytes)
        assertEquals(2400L, result.average)
        assertEquals(4000L, result.peak)
    }

    @Test fun singleChunkSizedUploadStillHasValidResultWithNoIgnore() {
        val measurement = SpeedMeasurement(0)
        measurement.add(100, 0)
        assertEquals(100L, measurement.snapshot().result(0, 0).bytes)
    }

    @Test fun excludesBytesAtAndAfterDeadline() {
        val measurement = SpeedMeasurement(1, 3)
        measurement.add(100, 0)
        measurement.add(200, 1_000_000_000L)
        measurement.add(400, 3_000_000_000L)
        measurement.add(800, 4_000_000_000L)
        val result = measurement.snapshot().result(3_000_000_000L, 0)
        assertEquals(200L, result.bytes)
        assertEquals(1500L, result.totalBytes)
    }

    @Test fun shortSizedUploadDoesNotSaveZeroOrWarmupAverage() {
        val measurement = SpeedMeasurement(5)
        measurement.add(100, 0)
        measurement.add(100, 1_000_000_000L)
        assertThrows(IOException::class.java) { measurement.snapshot().result(1_000_000_000L, 0) }
    }

    @Test fun completedShortWindowUsesActualDurationRatherThanInflatedFloor() {
        val measurement = SpeedMeasurement(0)
        measurement.add(100, 0)
        val result = measurement.snapshot().result(100_000_000L, 0)
        assertEquals(0.1, result.seconds, 0.0)
        assertEquals(8000L, result.average)
    }

    @Test fun permitsLongRunWithoutIntegerNanosecondOverflow() {
        assertEquals(9999, MAX_SPEED_SECONDS)
        val measurement = SpeedMeasurement(9998, 9999)
        measurement.add(100, 0)
        measurement.add(100, 9998_000_000_000L)
        val result = measurement.snapshot().result(9999_000_000_000L, 0)
        assertEquals(1.0, result.seconds, 0.0)
        assertEquals(800L, result.average)
    }
}
