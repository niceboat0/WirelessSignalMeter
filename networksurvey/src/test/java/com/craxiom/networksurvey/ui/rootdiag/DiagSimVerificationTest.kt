package com.craxiom.networksurvey.ui.rootdiag

import android.app.Application
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 33], application = Application::class)
class DiagSimVerificationTest {
    private val selected = SimTarget(slot = 2, subscriptionId = 35, count = 2,
        topology = "0:32,1:35", epoch = 7, defaultDataSubscriptionId = 32)
    private val mapping = ModemSimBindings(primarySlot = 2, secondarySlot = 1)
    private val started = 10_000L
    private val now = 12_000L
    private val reception = DiagSimReception(packets = 10, lastPacketAt = 11_000)
    private val running = RootSignalState(status = RootDiagStatus.Running, selectedSim = 1,
        simTagged = true, subscriptionEpoch = 7, simReception = mapOf(1 to reception))

    private fun serving(sim: Int, age: Long = 0, rsrp: Double? = -85.0): DiagRecord =
        DiagRecord(sim.toLong(), 11_000, JSONObject().put("type", "serving").put("rat", "NR")
            .put("sim", sim).put("subscription_epoch", 7).put("pci", 170).put("arfcn", 504990)
            .put("seen_age_ms", 0).put("meas_age_ms", age).apply { if (rsrp != null) put("rsrp", rsrp) })

    private fun verify(
        state: RootSignalState = running,
        current: SimTarget = selected,
        bindings: ModemSimBindings? = mapping,
        tagged: Boolean = true,
    ) = verifyDiagSimEvidence(selected, current, bindings, tagged, state, started, now)

    @Test
    fun physicalSim2CanBeThePrimaryModemSubscription() {
        val result = verify(running.copy(records = listOf(serving(1), serving(2))))
        assertEquals(2, result.slot)
        assertEquals(35, result.subscriptionId)
        assertEquals(1, result.diagnosticSim)
        assertEquals(DiagSimVerificationStatus.Verified, result.status)
    }

    @Test
    fun otherCardsMeasurementsAndPagingCannotConfirmTheSelectedCard() {
        assertEquals(DiagSimVerificationStatus.PacketsOnly,
            verify(running.copy(records = listOf(serving(2), serving(1, rsrp = null)))).status)
        assertEquals(DiagSimVerificationStatus.NoData,
            verify(running.copy(records = listOf(serving(2)), simReception = emptyMap())).status)
    }

    @Test
    fun mappingAndPacketCountersAreNotMeasurementConfirmation() {
        assertEquals(DiagSimVerificationStatus.PacketsOnly, verify().status)
        assertEquals(DiagSimVerificationStatus.MappingUnavailable, verify(bindings = null).status)
        assertEquals(DiagSimVerificationStatus.TagsUnavailable, verify(tagged = false).status)
    }

    @Test
    fun cachedOldAndInvalidPowersAreRejected() {
        for (record in listOf(serving(1, age = 2_000), serving(1, age = 20_000),
            serving(1, rsrp = 0.0), serving(1, rsrp = -9999.0))) {
            assertEquals(DiagSimVerificationStatus.PacketsOnly, verify(running.copy(records = listOf(record))).status)
        }
        assertEquals(DiagSimVerificationStatus.PacketsOnly,
            verify(running.copy(records = listOf(serving(1)), cachedMeasureIds = setOf(1))).status)
        assertEquals(DiagSimVerificationStatus.NoData,
            verify(running.copy(records = listOf(serving(1)), subscriptionEpoch = 6)).status)
    }

    @Test
    fun selectionDataCardAndTopologyChangesInvalidateTheCheck() {
        for (changed in listOf(selected.copy(slot = 1, subscriptionId = 32),
            selected.copy(epoch = 8, defaultDataSubscriptionId = 35),
            selected.copy(epoch = 8, topology = "0:32,1:36", subscriptionId = 36))) {
            assertEquals(DiagSimVerificationStatus.SelectionChanged, verify(current = changed).status)
        }
    }

    @Test
    fun stoppedCollectorsAndMissingSubscriptionsAreReportedSeparately() {
        assertEquals(DiagSimVerificationStatus.CollectorUnavailable,
            verify(running.copy(status = RootDiagStatus.Stopped)).status)
        val missing = selected.copy(subscriptionId = null, count = 0)
        assertEquals(DiagSimVerificationStatus.SubscriptionUnavailable,
            verifyDiagSimEvidence(missing, missing, mapping, true, running, started, now).status)
        assertEquals(DiagSimVerificationStatus.NoData,
            verify(running.copy(simReception = mapOf(1 to reception.copy(lastPacketAt = -10_000)))).status)
    }
}
