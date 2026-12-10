package com.craxiom.networksurvey.services

import android.content.pm.ServiceInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LongRecordingPolicyTest {
    @Test
    fun androidFourteenAndLaterAvoidTheTimeLimitedDataSyncType() {
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC, LongRecordingPolicy.testPlanServiceType(30))
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC, LongRecordingPolicy.testPlanServiceType(33))
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, LongRecordingPolicy.testPlanServiceType(34))
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, LongRecordingPolicy.testPlanServiceType(37))
    }

    @Test
    fun wakeLockIsRenewedBeforeItsLeaseRunsOut() {
        assertTrue(LongRecordingPolicy.WAKE_LOCK_RENEW_MS < LongRecordingPolicy.WAKE_LOCK_LEASE_MS)
        // No single lease ends a long recording the way the old 5 h timeout did.
        assertTrue(LongRecordingPolicy.WAKE_LOCK_LEASE_MS < 5 * 60 * 60 * 1_000L)
    }
}
