package com.craxiom.networksurvey.ui.rootdiag

import com.craxiom.networksurvey.model.StationInfo

/**
 * Process-wide view of the live DIAG signal state for consumers that live
 * outside the Compose tree (the foreground map track). Holds a reference only;
 * the serving snapshot is derived on demand with the same function the
 * signal page and map card use.
 */
internal object DiagMapFeed {
    @Volatile private var state: RootSignalState? = null

    fun publish(value: RootSignalState?) {
        state = value
    }

    val running: Boolean get() = state?.status == RootDiagStatus.Running

    fun snapshot(): RootSignalState? = state

    fun servingStation(): StationInfo? = state?.mapDiagServingStation()
}
