package com.craxiom.networksurvey.db

import android.content.Context

/**
 * A recording session has no total-size limit. [mebibytes] is only the rollover threshold for
 * one part; reaching it closes the part and immediately continues in the next one.
 */
internal data class RecordingVolumePolicy(
    val mebibytes: Int = DEFAULT_SEGMENT_MIB,
    val minutes: Int = 0,
) {
    init { require(mebibytes in 0..MAX_SEGMENT_MIB && minutes in 0..MAX_SEGMENT_MINUTES) }

    val bytes: Long get() = mebibytes.toLong() * 1024L * 1024L
    val durationMs: Long get() = minutes.toLong() * 60_000L

    companion object {
        const val DEFAULT_SEGMENT_MIB = 256
        private const val MAX_SEGMENT_MIB = 1024
        private const val MAX_SEGMENT_MINUTES = 120
    }
}

internal fun rememberVolumePolicy(context: Context, taskId: String, policy: RecordingVolumePolicy) {
    check(context.getSharedPreferences("task-volume-policy", Context.MODE_PRIVATE).edit()
        .putInt("$taskId.size", policy.mebibytes).putInt("$taskId.minutes", policy.minutes).commit())
}

internal fun recallVolumePolicy(context: Context, taskId: String): RecordingVolumePolicy {
    // Older installs stored a total limit per task. Ignore it so resumed recordings keep using
    // unlimited sessions with the current automatic rollover threshold.
    return RecordingVolumePolicy()
}
