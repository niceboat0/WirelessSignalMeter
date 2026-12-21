package com.craxiom.networksurvey.ui.rootdiag

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Why the default data subscription could not be confirmed for recording. */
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

    /** Verified modem subscription, or -1 on a single-SIM device. */
    data class Ready(val recordingSim: Int) : RecordingSimDecision

    /** Dual-SIM recording is rejected when the default data card cannot be identified. */
    data class Unavailable(val reason: RecordingSimFallback) : RecordingSimDecision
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
 * is bounded by [waitLimitMs]. If a dual-SIM mapping is unavailable, recording
 * is rejected instead of silently retaining both subscriptions.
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
    private var lastQueryAt = 0L
    private var queryJob: Job? = null
    @Volatile private var failedEpoch: Long? = null

    /** Number of mapping queries started; exposed for tests and diagnostics. */
    @Volatile var queriesStarted = 0
        private set

    fun poll(taskId: String, inputs: RecordingSimInputs): RecordingSimDecision {
        if (inputs.simCount == 1) return finish(RecordingSimDecision.Ready(-1))
        if (inputs.tagged && inputs.simCount > 1) {
            inputs.primary?.takeIf { it in 1..2 }?.let { return finish(RecordingSimDecision.Ready(it)) }
        }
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
        // Topology and DCI tag status arrive asynchronously during cold start.
        // Allow their initialization and transient mapping failures to recover.
        if (now - waitStartedAt >= waitLimitMs) {
            val reason = when {
                inputs.simCount == 0 || inputs.defaultDataSlot !in 1..2 -> RecordingSimFallback.DefaultDataUnknown
                !inputs.tagged -> RecordingSimFallback.Untagged
                failedEpoch == inputs.epoch -> RecordingSimFallback.MappingFailed
                else -> RecordingSimFallback.MappingTimeout
            }
            return finish(RecordingSimDecision.Unavailable(reason))
        }
        if (inputs.simCount > 1 && inputs.tagged && inputs.defaultDataSlot in 1..2) {
            requestMapping(inputs.epoch)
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
        if (queryJob?.isActive == true) return
        if (queryEpoch == epoch && (failedEpoch != epoch || clock() - lastQueryAt < 1_000L)) return
        queryEpoch = epoch
        lastQueryAt = clock()
        failedEpoch = null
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

    private fun <T : RecordingSimDecision> finish(decision: T): T {
        waitingFor = null
        return decision
    }

    companion object {
        const val WAIT_LIMIT_MS = 5_000L
    }
}

/** Shared records are retained; tagged dual-SIM records require a verified data-card mapping. */
internal fun persistPrimaryDataRecord(sim: Int, simCount: Int, primary: Int?): Boolean {
    if (sim !in 1..2) return true
    if (simCount == 1) return true
    return primary in 1..2 && sim == primary
}
