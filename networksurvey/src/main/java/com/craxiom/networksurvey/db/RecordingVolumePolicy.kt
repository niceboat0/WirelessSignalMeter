package com.craxiom.networksurvey.db

import android.content.Context

/**
 * Recording volumes are intentionally unlimited. The native recorder still rotates when the
 * user requests a manual split, but it never stops because of a UI-selected size or duration.
 */
internal data class RecordingVolumePolicy(val mebibytes: Int = 0, val minutes: Int = 0) {
    init { require(mebibytes == 0 && minutes == 0) }
    val bytes: Long get() = 0L
    val durationMs: Long get() = 0L
}

internal fun rememberVolumePolicy(context: Context, taskId: String, policy: RecordingVolumePolicy) {
    check(context.getSharedPreferences("task-volume-policy", Context.MODE_PRIVATE).edit()
        .putInt("$taskId.size", policy.mebibytes).putInt("$taskId.minutes", policy.minutes).commit())
}

internal fun recallVolumePolicy(context: Context, taskId: String): RecordingVolumePolicy {
    // Older installs stored a limit per task. Ignore it so resumed recordings follow the
    // current unlimited policy as well.
    return RecordingVolumePolicy()
}
