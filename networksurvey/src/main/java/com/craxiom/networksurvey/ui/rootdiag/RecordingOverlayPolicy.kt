package com.craxiom.networksurvey.ui.rootdiag

/**
 * The floating overlay is optional. Without "display over other apps" a test
 * or recording still starts; it is controlled from the notification (with a
 * stop action) and the in-app status/TaskFloatingPanel instead.
 */
internal object RecordingOverlayPolicy {
    fun wantOverlay(canDrawOverlays: Boolean): Boolean = canDrawOverlays

    fun notificationOnlyHint(canDrawOverlays: Boolean): Boolean = !canDrawOverlays
}
