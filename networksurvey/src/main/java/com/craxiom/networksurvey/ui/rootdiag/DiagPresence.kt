package com.craxiom.networksurvey.ui.rootdiag

import com.craxiom.networksurvey.R

/** Short status shared by the overlay and the foreground notification. */
internal fun diagPresenceHeadline(presence: String): Int = when (presence) {
    "recording" -> R.string.diag_overlay_recording
    "task" -> R.string.diag_overlay_task_open
    "listening" -> R.string.diag_overlay_listening
    else -> R.string.diag_overlay_standby
}
