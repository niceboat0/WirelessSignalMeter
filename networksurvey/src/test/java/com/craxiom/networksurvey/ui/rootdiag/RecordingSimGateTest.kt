package com.craxiom.networksurvey.ui.rootdiag

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RecordingSimGateTest {
    private fun dual(primary: Int? = null, tagged: Boolean = true, dataSlot: Int = 2, epoch: Long = 7) =
        RecordingSimInputs(simCount = 2, tagged = tagged, defaultDataSlot = dataSlot, epoch = epoch, primary = primary)

    private fun TestScope.gate(resolver: suspend (Long) -> ModemSimBindings?) = RecordingSimGate(
        scope = backgroundScope,
        clock = { testScheduler.currentTime },
        resolveMapping = resolver,
    )

    @Test
    fun singleSimRecordsEverythingWithoutQuery() = runTest {
        val gate = gate { error("no query on single SIM") }
        val decision = gate.poll("t", RecordingSimInputs(1, true, 1, 1, null))
        assertEquals(RecordingSimDecision.Ready(-1), decision)
        runCurrent()
        assertEquals(0, gate.queriesStarted)
    }

    @Test
    fun verifiedMappingFiltersToPrimaryCard() = runTest {
        val gate = gate { error("cached mapping needs no query") }
        assertEquals(RecordingSimDecision.Ready(2), gate.poll("t", dual(primary = 2)))
        assertEquals(0, gate.queriesStarted)
    }

    @Test
    fun untaggedDiagCannotGuaranteePrimaryCardAndIsRejected() = runTest {
        val gate = gate { error("untagged stream cannot be filtered") }
        assertEquals(RecordingSimDecision.Wait, gate.poll("t", dual(tagged = false)))
        testScheduler.advanceTimeBy(RecordingSimGate.WAIT_LIMIT_MS)
        assertEquals(RecordingSimDecision.Unavailable(RecordingSimFallback.Untagged),
            gate.poll("t", dual(tagged = false)))
    }

    /** The read loop's poll returns at once while the root query is still running elsewhere. */
    @Test
    fun pollNeverWaitsForTheMappingQuery() = runTest {
        val pending = CompletableDeferred<ModemSimBindings?>()
        var calls = 0
        val gate = gate { calls++; pending.await() }
        repeat(20) {
            assertEquals(RecordingSimDecision.Wait, gate.poll("t", dual()))
            runCurrent()
            testScheduler.advanceTimeBy(100)
        }
        // One asynchronous query for the epoch, not one per poll.
        assertEquals(1, calls)
        assertEquals(1, gate.queriesStarted)
        assertFalse(pending.isCompleted)
    }

    @Test
    fun waitIsCappedAtLimitThenRejectsUnverifiedDualSimRecording() = runTest {
        val gate = gate { CompletableDeferred<ModemSimBindings?>().await() }
        assertEquals(RecordingSimDecision.Wait, gate.poll("t", dual()))
        testScheduler.advanceTimeBy(RecordingSimGate.WAIT_LIMIT_MS - 1)
        assertEquals(RecordingSimDecision.Wait, gate.poll("t", dual()))
        testScheduler.advanceTimeBy(1)
        assertEquals(RecordingSimDecision.Unavailable(RecordingSimFallback.MappingTimeout), gate.poll("t", dual()))
        assertTrue(RecordingSimGate.WAIT_LIMIT_MS <= 5_000)
    }

    @Test
    fun unknownDefaultDataCardTimesOutWithItsOwnReason() = runTest {
        val gate = gate { ModemSimBindings(1, 2) }
        gate.poll("t", dual(dataSlot = 0))
        testScheduler.advanceTimeBy(RecordingSimGate.WAIT_LIMIT_MS)
        assertEquals(RecordingSimDecision.Unavailable(RecordingSimFallback.DefaultDataUnknown),
            gate.poll("t", dual(dataSlot = 0)))
    }

    @Test
    fun failedQueryWaitsForInitializationBeforeRejecting() = runTest {
        val gate = gate { null }
        assertEquals(RecordingSimDecision.Wait, gate.poll("t", dual()))
        runCurrent()
        assertEquals(RecordingSimDecision.Wait, gate.poll("t", dual()))
        testScheduler.advanceTimeBy(RecordingSimGate.WAIT_LIMIT_MS)
        assertEquals(RecordingSimDecision.Unavailable(RecordingSimFallback.MappingFailed), gate.poll("t", dual()))
    }

    @Test
    fun resolverExceptionCountsAsFailure() = runTest {
        val gate = gate { throw java.io.IOException("su denied") }
        gate.poll("t", dual())
        runCurrent()
        assertEquals(RecordingSimDecision.Wait, gate.poll("t", dual()))
        testScheduler.advanceTimeBy(RecordingSimGate.WAIT_LIMIT_MS)
        assertEquals(RecordingSimDecision.Unavailable(RecordingSimFallback.MappingFailed), gate.poll("t", dual()))
    }

    @Test
    fun mappingArrivingInTimeIsUsed() = runTest {
        val pending = CompletableDeferred<ModemSimBindings?>()
        val gate = gate { pending.await() }
        assertEquals(RecordingSimDecision.Wait, gate.poll("t", dual()))
        testScheduler.advanceTimeBy(1_000)
        pending.complete(ModemSimBindings(2, 1))
        runCurrent()
        // The cache (SimSelection) now yields the primary; the caller passes it in.
        assertEquals(RecordingSimDecision.Ready(1), gate.poll("t", dual(primary = 1)))
    }

    @Test
    fun newRecordingRestartsTheWaitAndMayRetryAFailedQuery() = runTest {
        var calls = 0
        val gate = gate { calls++; null }
        gate.poll("a", dual())
        runCurrent()
        testScheduler.advanceTimeBy(RecordingSimGate.WAIT_LIMIT_MS)
        assertEquals(RecordingSimDecision.Unavailable(RecordingSimFallback.MappingFailed), gate.poll("a", dual()))
        assertEquals(RecordingSimDecision.Wait, gate.poll("b", dual()))
        runCurrent()
        assertEquals(2, calls)
    }

    @Test
    fun epochChangeTriggersAFreshQuery() = runTest {
        val pending = CompletableDeferred<ModemSimBindings?>()
        val epochs = mutableListOf<Long>()
        val gate = gate { epochs += it; pending.await() }
        gate.poll("t", dual(epoch = 1))
        runCurrent()
        pending.complete(ModemSimBindings(1, 2))
        runCurrent()
        gate.poll("t", dual(epoch = 2))
        runCurrent()
        assertEquals(listOf(1L, 2L), epochs)
    }

    @Test
    fun persistenceRequiresVerifiedMappingOnDualSim() {
        // Unknown topology or mapping cannot select either tagged card.
        assertFalse(persistPrimaryDataRecord(1, 2, null))
        assertFalse(persistPrimaryDataRecord(2, 2, null))
        assertFalse(persistPrimaryDataRecord(1, 0, null))
        // Verified: only the other card is left out; untagged stays.
        assertTrue(persistPrimaryDataRecord(2, 2, 2))
        assertFalse(persistPrimaryDataRecord(1, 2, 2))
        assertTrue(persistPrimaryDataRecord(0, 2, 2))
        assertTrue(persistPrimaryDataRecord(-1, 2, 2))
        // Single SIM never filters.
        assertTrue(persistPrimaryDataRecord(2, 1, 1))
    }
    @Test
    fun unknownTopologyWaitsForSubscriptionPermissionInsteadOfRecordingBothCards() = runTest {
        val gate = gate { error("no mapping without topology") }
        val unknown = RecordingSimInputs(0, true, 0, 1, null)
        assertEquals(RecordingSimDecision.Wait, gate.poll("t", unknown))
        testScheduler.advanceTimeBy(RecordingSimGate.WAIT_LIMIT_MS)
        assertEquals(RecordingSimDecision.Unavailable(RecordingSimFallback.DefaultDataUnknown), gate.poll("t", unknown))
    }

    @Test
    fun tagStatusArrivingAfterStartDoesNotRejectUsableRecording() = runTest {
        val gate = gate { ModemSimBindings(1, 2) }
        assertEquals(RecordingSimDecision.Wait, gate.poll("t", dual(tagged = false)))
        testScheduler.advanceTimeBy(300)
        assertEquals(RecordingSimDecision.Ready(2), gate.poll("t", dual(primary = 2)))
    }

    @Test
    fun transientMappingFailureMayRetryWithoutBlockingTheReadLoop() = runTest {
        var calls = 0
        val gate = gate { calls++; if (calls == 1) null else ModemSimBindings(1, 2) }
        assertEquals(RecordingSimDecision.Wait, gate.poll("t", dual()))
        runCurrent()
        testScheduler.advanceTimeBy(999)
        assertEquals(RecordingSimDecision.Wait, gate.poll("t", dual()))
        runCurrent()
        assertEquals(1, calls)
        testScheduler.advanceTimeBy(1)
        assertEquals(RecordingSimDecision.Wait, gate.poll("t", dual()))
        runCurrent()
        assertEquals(2, calls)
        assertEquals(RecordingSimDecision.Ready(2), gate.poll("t", dual(primary = 2)))
    }

}
