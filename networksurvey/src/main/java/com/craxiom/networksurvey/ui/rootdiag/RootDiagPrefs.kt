package com.craxiom.networksurvey.ui.rootdiag

import android.content.Context

internal object RootDiagPrefs {
    const val NAME = "root_diag_prefs"
    const val OVERLAY = "overlay_wanted"
    const val OVERLAY_SHOW_RF = "overlay_show_rf"
    const val OVERLAY_SHOW_IMS = "overlay_show_ims"
    const val OVERLAY_SHOW_QUEUE = "overlay_show_queue"
    const val OVERLAY_FIELDS = "overlay_fields"
    const val SHOW_PRIVATE_FIELDS = "show_private_fields"
    const val SIGNAL_CSV_FIELDS = "signal_csv_fields"
    const val SIGNAL_CSV_INTERVAL_MS = "signal_csv_interval_ms"
    const val SIGNALING_FILTER = "signaling_filter"
    const val EVENT_CATEGORY = "event_category"

    fun store(context: Context) = context.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    fun overlayWanted(context: Context) = store(context).getBoolean(OVERLAY, false)
    fun setOverlayWanted(context: Context, value: Boolean) {
        store(context).edit().putBoolean(OVERLAY, value).apply()
    }

    fun showRf(context: Context) = store(context).getBoolean(OVERLAY_SHOW_RF, true)
    fun showIms(context: Context) = store(context).getBoolean(OVERLAY_SHOW_IMS, true)
    fun showQueue(context: Context) = store(context).getBoolean(OVERLAY_SHOW_QUEUE, false)

    fun overlayFields(context: Context): Set<OverlayField> {
        val prefs = store(context)
        val saved = prefs.getStringSet(OVERLAY_FIELDS, null)
        if (saved != null) return OverlayField.entries.filterTo(linkedSetOf()) { it.name in saved }
        return buildSet {
            if (showRf(context)) addAll(setOf(OverlayField.Rat, OverlayField.Pci, OverlayField.Rsrp, OverlayField.Sinr))
            if (showIms(context)) add(OverlayField.Ims)
            if (showQueue(context)) add(OverlayField.Dropped)
            add(OverlayField.TestProgress)
            add(OverlayField.TestRate)
        }
    }

    fun setOverlayFields(context: Context, fields: Set<OverlayField>) {
        store(context).edit().putStringSet(OVERLAY_FIELDS, fields.mapTo(linkedSetOf()) { it.name }).apply()
    }

    fun showPrivateFields(context: Context) = store(context).getBoolean(SHOW_PRIVATE_FIELDS, false)
    fun setShowPrivateFields(context: Context, value: Boolean) {
        store(context).edit().putBoolean(SHOW_PRIVATE_FIELDS, value).apply()
    }

    /** Hidden signalling types; an unset value is the default (undecoded and diagnostic records hidden). */
    fun signalingFilter(context: Context): SignalingFilterState =
        SignalingFilterState.parse(store(context).getString(SIGNALING_FILTER, null))
    fun setSignalingFilter(context: Context, state: SignalingFilterState) {
        store(context).edit().putString(SIGNALING_FILTER, state.serialize()).apply()
    }

    fun eventCategory(context: Context): EventCategory =
        store(context).getString(EVENT_CATEGORY, null)?.let { name -> EventCategory.entries.firstOrNull { it.name == name } }
            ?: EventCategory.All
    fun setEventCategory(context: Context, category: EventCategory) {
        store(context).edit().putString(EVENT_CATEGORY, category.name).apply()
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

internal enum class OverlayField(val label: String) {
    Rat("网络制式"), Pci("PCI"), Arfcn("频点"), Rsrp("RSRP"), Rsrq("RSRQ"), Sinr("SINR"),
    Ims("IMS 状态"), Dropped("解码丢弃计数"), TestRate("测试速率"), TestProgress("测试进度"),
}
