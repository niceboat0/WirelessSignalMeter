package com.craxiom.networksurvey.db

import android.content.Context

internal data class RecordingVolumePolicy(val mebibytes: Int = 128, val minutes: Int = 0) {
    init { require(mebibytes in 16..1024 && minutes in 0..120) }
    val bytes: Long get() = mebibytes * 1024L * 1024
    val durationMs: Long get() = minutes * 60_000L
}

internal fun rememberVolumePolicy(context: Context, taskId: String, policy: RecordingVolumePolicy) {
    check(context.getSharedPreferences("task-volume-policy", Context.MODE_PRIVATE).edit()
        .putInt("$taskId.size", policy.mebibytes).putInt("$taskId.minutes", policy.minutes).commit())
}

internal fun recallVolumePolicy(context: Context, taskId: String): RecordingVolumePolicy {
    val prefs = context.getSharedPreferences("task-volume-policy", Context.MODE_PRIVATE)
    return RecordingVolumePolicy(prefs.getInt("$taskId.size", 128).coerceIn(16, 1024),
        prefs.getInt("$taskId.minutes", 0).coerceIn(0, 120))
}
