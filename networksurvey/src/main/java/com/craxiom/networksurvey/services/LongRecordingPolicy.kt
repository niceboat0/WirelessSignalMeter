package com.craxiom.networksurvey.services

import android.content.pm.ServiceInfo

/**
 * Keeps a test plan that records until the user stops it alive past the
 * platform's fixed limits.
 *
 * - Foreground type: Android 15+ (targetSdk 35+) caps dataSync services at 6 h
 *   per 24 h and then calls onTimeout. From Android 14 (API 34) on, the test
 *   plan runs as specialUse (declared in the manifest, like the DIAG collector),
 *   which has no runtime cap. Android 11-13 (API 30-33) keep dataSync, which
 *   has no time limit there.
 * - Wake lock: instead of one 5 h lease, a 1 h lease renewed every 30 min while
 *   the plan runs, released when it ends. A crash leaves at most 1 h held.
 */
internal object LongRecordingPolicy {
    const val SPECIAL_USE_MIN_SDK = 34
    const val WAKE_LOCK_LEASE_MS = 60 * 60 * 1_000L
    const val WAKE_LOCK_RENEW_MS = 30 * 60 * 1_000L

    fun testPlanServiceType(sdkInt: Int): Int =
        if (sdkInt >= SPECIAL_USE_MIN_SDK) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
}
