package com.craxiom.networksurvey.ui.bandlock

import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.craxiom.networksurvey.ui.rootdiag.DiagRecord
import com.craxiom.networksurvey.ui.rootdiag.RootDiagStatus
import com.craxiom.networksurvey.ui.rootdiag.RootSignalState
import com.craxiom.networksurvey.ui.rootdiag.diagSim
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive

internal data class BandLockServingCell(
    val radio: LockRadio,
    val channel: Int,
    val pci: Int,
    val band: Int,
)

internal class BandLockServingCellTracker {
    private var held: DiagRecord? = null
    private var selectedSim: Int? = null

    fun select(signal: RootSignalState, radio: LockRadio, now: Long): BandLockServingCell? {
        if (selectedSim != signal.selectedSim) {
            selectedSim = signal.selectedSim
            held = null
        }
        if (signal.selectedSim == -1) return null
        val rat = if (radio == LockRadio.Lte) "LTE" else "NR"
        fun DiagRecord.matches() = data.optString("rat") == rat &&
            (signal.selectedSim == 0 || data.diagSim() == signal.selectedSim) &&
            data.optInt("pci", -1) in 0..radio.maxPci &&
            data.optInt("arfcn", -1) in 0..radio.maxChannel
        val fresh = signal.records.asSequence().filter {
            it.type == "serving" && it.matches() && it.id !in signal.cachedMeasureIds &&
                now - it.receivedAt in 0..15_000 &&
                it.data.optLong("seen_age_ms", 20_001) <= 15_000
        }.maxByOrNull { it.receivedAt }?.takeIf {
            signal.status == RootDiagStatus.Running && it.matches()
        }
        if (fresh != null) held = fresh
        // Preserve the existing 60 s grace period for sparse modem heartbeats.
        val record = fresh ?: held?.takeIf {
            signal.status == RootDiagStatus.Running && it.matches() &&
                it.id !in signal.cachedMeasureIds &&
                now - it.receivedAt in 0..60_000
        } ?: return null
        return BandLockServingCell(radio, record.data.optInt("arfcn"),
            record.data.optInt("pci"), record.data.optInt("band", 0))
    }
}

/** Only changes the form's state when the displayed identity or its validity changes. */
@Composable
internal fun rememberBandLockServingCell(
    source: StateFlow<RootSignalState>,
    radio: LockRadio,
): State<BandLockServingCell?> {
    val tracker = remember { BandLockServingCellTracker() }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val initial = remember(source, radio) { tracker.select(source.value, radio, SystemClock.elapsedRealtime()) }
    val selected = produceState(initial, source, radio, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val ticks = flow {
                while (currentCoroutineContext().isActive) {
                    emit(Unit)
                    delay(1_000)
                }
            }
            combine(source, ticks) { signal, _ ->
                tracker.select(signal, radio, SystemClock.elapsedRealtime())
            }.collect { value = it }
        }
    }
    return remember(selected, radio) {
        derivedStateOf { selected.value?.takeIf { it.radio == radio } }
    }
}
