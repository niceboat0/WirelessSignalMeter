package com.craxiom.networksurvey.ui.bandlock

import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent

/**
 * Opens the phone's own "Phone information" (RadioInfo) page, where the
 * preferred network type can be set without root on Qualcomm, MediaTek and
 * Unisoc phones alike (#99). Its location moved between releases and some ROMs
 * remove or protect it, so each known component is tried in turn.
 */
internal object SystemRadioInfo {
    val candidates = listOf(
        ComponentName("com.android.phone", "com.android.phone.settings.RadioInfo"),
        ComponentName("com.android.settings", "com.android.settings.RadioInfo"),
        ComponentName("com.android.settings", "com.android.settings.Settings\$RadioInfoActivity"),
    )

    /** Returns false when no candidate exists or every one refused to start. */
    fun open(context: Context, start: (Intent) -> Unit = context::startActivity): Boolean {
        for (component in candidates) {
            val intent = Intent(Intent.ACTION_MAIN).setComponent(component)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                start(intent)
                return true
            } catch (_: ActivityNotFoundException) {
            } catch (_: SecurityException) {
            }
        }
        return false
    }
}
