package com.craxiom.networksurvey.ui.rootdiag

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Why a dual-SIM recording was opened without the default-data-card filter. */
internal enum class RecordingSimFallback(val wire: String) {
    /** DIAG records carry no subscription header, so the writer cannot tell the cards apart. */
    Untagged("untagged"),
    /** The modem mapping query (sim-map) finished without a usable mapping. */
    MappingFailed("mapping_failed"),
    /** Android has not reported a default data card within the wait limit. */
    DefaultDataUnknown("default_data_unknown"),
    /** The mapping did not arrive within the wait limit. */
    MappingTimeout("mapping_timeout"),
}

internal sealed interface RecordingSimDecision {
    /** Not decided yet; the caller returns to reading DIAG output and asks again later. */
    data object Wait : RecordingSimDecision

    /** [recordingSim] is 1/2 for one modem subscription, or -1 to write every card. */
    data class Ready(val recordingSim: Int, val fallback: RecordingSimFallback? = null) : RecordingSimDecision
}

internal data class RecordingSimInputs(
    val simCount: Int,
    val tagged: Boolean,
    val defaultDataSlot: Int,
    val epoch: Long,
    /** Verified modem subscription of Android's default data card, null while unknown. */
    val primary: Int?,
)

/**
 * Decides which card a QMDL/DLF recording keeps without ever blocking the
 * DIAG read loop. [poll] only reads cached state and returns at once; the
 * root `sim-map` query runs in [scope] (an IO dispatcher in production) and
 * its result lands in the shared [SimSelection] cache. The wait for a mapping
 * is bounded by [waitLimitMs]; after that, or when the query fails, the
 * recording starts unfiltered (-1) and the caller reports the fallback.
 */
internal class RecordingSimGate(
    private val scope: CoroutineScope,
    private val clock: () -> Long,
    private val resolveMapping: suspend (epoch: Long) -> ModemSimBindings?,
    private val waitLimitMs: Long = WAIT_LIMIT_MS,
) {
    private var waitingFor: String? = null
    private var waitStartedAt = 0L
    private var queryEpoch: Long? = null
    private var queryJob: Job? = null
    @Volatile private var failedEpoch: Long? = null

    /** Number of mapping queries started; exposed for tests and diagnostics. */
    @Volatile var queriesStarted = 0
        private set

    fun poll(taskId: String, inputs: RecordingSimInputs): RecordingSimDecision {
        if (inputs.simCount <= 1) return finish(RecordingSimDecision.Ready(-1))
        inputs.primary?.let { return finish(RecordingSimDecision.Ready(it)) }
        if (!inputs.tagged) return finish(RecordingSimDecision.Ready(-1, RecordingSimFallback.Untagged))
        val now = clock()
        if (waitingFor != taskId) {
            waitingFor = taskId
            waitStartedAt = now
            // A new recording may retry a mapping that failed for an earlier one.
            if (queryJob?.isActive != true) {
                queryEpoch = null
                failedEpoch = null
            }
        }
        requestMapping(inputs.epoch)
        if (failedEpoch == inputs.epoch) {
            return finish(RecordingSimDecision.Ready(-1, RecordingSimFallback.MappingFailed))
        }
        if (now - waitStartedAt >= waitLimitMs) {
            val reason = if (inputs.defaultDataSlot !in 1..2) RecordingSimFallback.DefaultDataUnknown
                else RecordingSimFallback.MappingTimeout
            return finish(RecordingSimDecision.Ready(-1, reason))
        }
        return RecordingSimDecision.Wait
    }

    /** Forget per-recording state, e.g. when the collector session restarts. */
    fun reset() {
        waitingFor = null
        queryEpoch = null
        failedEpoch = null
    }

    private fun requestMapping(epoch: Long) {
        if (queryEpoch == epoch || queryJob?.isActive == true) return
        queryEpoch = epoch
        queriesStarted++
        queryJob = scope.launch {
            val mapping = try {
                resolveMapping(epoch)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            if (mapping == null) failedEpoch = epoch
        }
    }

    private fun finish(decision: RecordingSimDecision.Ready): RecordingSimDecision.Ready {
        waitingFor = null
        return decision
    }

    companion object {
        const val WAIT_LIMIT_MS = 5_000L
    }
}

/**
 * Task events and diagnostic archives keep every record unless the default
 * data card's modem subscription is verified; then only records explicitly
 * tagged with the other card are left out. Untagged/global records always stay.
 */
internal fun persistPrimaryDataRecord(sim: Int, simCount: Int, primary: Int?): Boolean {
    if (sim !in 1..2) return true
    if (simCount <= 1) return true
    if (primary == null) return true
    return sim == primary
}
