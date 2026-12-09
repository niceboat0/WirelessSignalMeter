package com.craxiom.networksurvey.ui.rootdiag

import android.content.Context

internal object RootDiagPrefs {
    const val NAME = "root_diag_prefs"
    const val OVERLAY = "overlay_wanted"
    const val OVERLAY_SHOW_RF = "overlay_show_rf"
    const val OVERLAY_SHOW_IMS = "overlay_show_ims"
    const val OVERLAY_SHOW_QUEUE = "overlay_show_queue"
    const val SHOW_PRIVATE_FIELDS = "show_private_fields"
    const val SIGNAL_CSV_FIELDS = "signal_csv_fields"
    const val SIGNAL_CSV_INTERVAL_MS = "signal_csv_interval_ms"

    fun store(context: Context) = context.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    fun overlayWanted(context: Context) = store(context).getBoolean(OVERLAY, false)
    fun setOverlayWanted(context: Context, value: Boolean) {
        store(context).edit().putBoolean(OVERLAY, value).apply()
    }

    fun showRf(context: Context) = store(context).getBoolean(OVERLAY_SHOW_RF, true)
    fun showIms(context: Context) = store(context).getBoolean(OVERLAY_SHOW_IMS, true)
    fun showQueue(context: Context) = store(context).getBoolean(OVERLAY_SHOW_QUEUE, false)

    fun showPrivateFields(context: Context) = store(context).getBoolean(SHOW_PRIVATE_FIELDS, false)
    fun setShowPrivateFields(context: Context, value: Boolean) {
        store(context).edit().putBoolean(SHOW_PRIVATE_FIELDS, value).apply()
    }

    fun signalCsvFields(context: Context): List<SignalCsvField> =
        SignalCsvFormat.parseFields(store(context).getString(SIGNAL_CSV_FIELDS, null))

    fun signalCsvIntervalMs(context: Context): Long = SignalCsvFormat.clampInterval(
        store(context).getLong(SIGNAL_CSV_INTERVAL_MS, SignalCsvFormat.DEFAULT_INTERVAL_MS))

    /** Last CSV setup chosen in a task dialog; the next new task starts from it. */
    fun signalCsvConfig(context: Context): SignalCsvConfig =
        SignalCsvConfig(signalCsvFields(context), signalCsvIntervalMs(context))
    fun setSignalCsvConfig(context: Context, config: SignalCsvConfig) {
        store(context).edit()
            .putString(SIGNAL_CSV_FIELDS, SignalCsvFormat.serializeFields(config.fields))
            .putLong(SIGNAL_CSV_INTERVAL_MS, SignalCsvFormat.clampInterval(config.intervalMs))
            .apply()
    }
}
