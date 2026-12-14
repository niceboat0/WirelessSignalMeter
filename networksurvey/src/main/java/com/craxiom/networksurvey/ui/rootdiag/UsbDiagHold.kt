package com.craxiom.networksurvey.ui.rootdiag

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Process-wide flag: the app opened the USB DIAG port for a PC tool (QXDM),
 * so its own DIAG collector and every automatic recovery stay stopped.
 *
 * While a PC owns DIAG the collector sees no packets, and its recovery would
 * restart `vendor.diag-router` (and the view model would restart the
 * collector), cutting off the PC session. The hold is kept in preferences so a
 * recreated process keeps collection paused, but only for the current boot:
 * `sys.usb.config` returns to its persistent value after a reboot.
 */
internal object UsbDiagHold {
    private const val KEY_ACTIVE = "usb_diag_hold"
    private const val KEY_RESTORE = "usb_diag_restore_config"
    private const val KEY_RESTORE_PERSIST = "usb_diag_restore_persist_config"
    private const val KEY_BOOT_COUNT = "usb_diag_boot_count"
    private const val KEY_BOOT_AT = "usb_diag_boot_at_ms"

    private val state = MutableStateFlow(false)
    val active: StateFlow<Boolean> = state.asStateFlow()

    @Volatile
    private var loaded = false

    fun init(context: Context) {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            val app = context.applicationContext
            val prefs = RootDiagPrefs.store(app)
            val held = prefs.getBoolean(KEY_ACTIVE, false) && UsbDiagPort.sameBoot(
                prefs.getInt(KEY_BOOT_COUNT, -1), bootCount(app),
                prefs.getLong(KEY_BOOT_AT, 0L), bootAtMs(),
            )
            if (!held && prefs.getBoolean(KEY_ACTIVE, false)) clearPrefs(app)
            state.value = held
            loaded = true
        }
    }

    /** Value of `sys.usb.config` to put back when the port is closed. */
    fun restoreConfig(context: Context): String? =
        RootDiagPrefs.store(context.applicationContext).getString(KEY_RESTORE, null)

    fun restorePersistConfig(context: Context): String? =
        RootDiagPrefs.store(context.applicationContext).getString(KEY_RESTORE_PERSIST, null)

    fun acquire(context: Context, restoreConfig: String, restorePersistConfig: String?) {
        val app = context.applicationContext
        RootDiagPrefs.store(app).edit()
            .putBoolean(KEY_ACTIVE, true)
            .putString(KEY_RESTORE, restoreConfig)
            .putString(KEY_RESTORE_PERSIST, restorePersistConfig)
            .putInt(KEY_BOOT_COUNT, bootCount(app))
            .putLong(KEY_BOOT_AT, bootAtMs())
            .apply()
        loaded = true
        state.value = true
    }

    fun release(context: Context) {
        clearPrefs(context.applicationContext)
        loaded = true
        state.value = false
    }

    private fun clearPrefs(app: Context) {
        RootDiagPrefs.store(app).edit()
            .remove(KEY_ACTIVE).remove(KEY_RESTORE).remove(KEY_RESTORE_PERSIST).remove(KEY_BOOT_COUNT).remove(KEY_BOOT_AT)
            .apply()
    }

    private fun bootCount(context: Context): Int =
        runCatching { Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1) }
            .getOrDefault(-1)

    private fun bootAtMs(): Long = System.currentTimeMillis() - SystemClock.elapsedRealtime()
}
