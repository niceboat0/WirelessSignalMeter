package com.craxiom.networksurvey.ui.rootdiag

import android.app.Application
import androidx.lifecycle.ViewModelStore
import com.craxiom.networksurvey.model.CellularProtocol
import com.craxiom.networksurvey.services.controller.CellularController
import com.craxiom.networksurvey.ui.cellular.baidumap.mapSubscriptionMatches
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import android.telephony.SubscriptionInfo
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class SharedSimSelectionTest {
    private val dispatcher = StandardTestDispatcher()
    private val models = ViewModelStore()
    private lateinit var app: Application
    private val topology = "0:11,1:22"

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        app = RuntimeEnvironment.getApplication()
        SimSelection.init(app)
        SimSelection.set(app, 1, 11, 2, topology)
        SimSelection.updateBindings(ModemSimBindings(2, 1))
    }

    @After
    fun tearDown() {
        models.clear()
        SimSelection.set(app, 0, null, 0, "")
        SimSelection.updateBindings(null)
        Dispatchers.resetMain()
    }

    @Test
    fun changingTheSharedCardRetainsTheMappingButReplacingASimInvalidatesIt() {
        assertEquals(2, SimSelection.diagnosticSim(true))
        SimSelection.set(app, 2, 22, 2, topology)
        assertEquals(1, SimSelection.diagnosticSim(true))
        assertEquals(-1, SimSelection.diagnosticSim(false))
        SimSelection.set(app, 2, 23, 2, "0:11,1:23")
        assertEquals(-1, SimSelection.diagnosticSim(true))
    }

    private fun subscription(slot: Int, id: Int): SubscriptionInfo =
        mock(SubscriptionInfo::class.java).also {
            `when`(it.simSlotIndex).thenReturn(slot)
            `when`(it.subscriptionId).thenReturn(id)
        }

    @Test
    fun topologyRefreshHandlesReorderingSim2OnlyAndReplacement() {
        val sim1 = subscription(0, 11)
        val sim2 = subscription(1, 22)
        SimSelection.refreshSubscriptions(app, listOf(sim2, sim1), 11)
        SimSelection.set(app, 2, 22, 2, topology)
        SimSelection.updateBindings(ModemSimBindings(2, 1))
        val epoch = SimSelection.target.value.epoch
        SimSelection.refreshSubscriptions(app, listOf(sim1, sim2), 11)
        assertEquals(epoch, SimSelection.target.value.epoch)
        assertEquals(22, SimSelection.target.value.subscriptionId)
        assertEquals(1, SimSelection.diagnosticSim(true))
        SimSelection.refreshSubscriptions(app, listOf(sim2), 22)
        assertEquals(2, SimSelection.target.value.slot)
        assertEquals(22, SimSelection.target.value.subscriptionId)
        assertNull(SimSelection.bindings.value)
        SimSelection.refreshSubscriptions(app, listOf(subscription(1, 23)), 23)
        assertEquals(23, SimSelection.target.value.subscriptionId)
        assertTrue(SimSelection.target.value.epoch > epoch)
        assertFalse(SimSelection.updateBindings(ModemSimBindings(1, 2), epoch))
    }

    @Test
    fun defaultDataChangeInvalidatesMappingWithoutChangingTheViewedCard() {
        val active = listOf(subscription(0, 11), subscription(1, 22))
        SimSelection.refreshSubscriptions(app, active, 11)
        SimSelection.set(app, 2, 22, 2, topology)
        SimSelection.updateBindings(ModemSimBindings(1, 2))
        val epoch = SimSelection.target.value.epoch
        SimSelection.refreshSubscriptions(app, active, 22)
        assertEquals(2, SimSelection.target.value.slot)
        assertEquals(22, SimSelection.target.value.subscriptionId)
        assertTrue(SimSelection.target.value.epoch > epoch)
        assertNull(SimSelection.bindings.value)
        SimSelection.refreshSubscriptions(app, emptyList(), -1)
        assertEquals(0, SimSelection.target.value.count)
        assertEquals(2, SimSelection.target.value.slot)
        assertNull(SimSelection.target.value.subscriptionId)
    }

    @Test
    fun recordingUsesDefaultDataSlotAfterModemMappingIsVerified() {
        val active = listOf(subscription(0, 11), subscription(1, 22))
        SimSelection.refreshSubscriptions(app, active, 22)
        SimSelection.updateBindings(ModemSimBindings(primarySlot = 1, secondarySlot = 2))
        assertEquals(2, SimSelection.target.value.defaultDataSlot)
        assertEquals(2, SimSelection.primaryDataDiagnosticSim(tagged = true))
        assertNull(SimSelection.primaryDataDiagnosticSim(tagged = false))

        SimSelection.updateBindings(ModemSimBindings(primarySlot = 2, secondarySlot = 1))
        assertEquals(1, SimSelection.primaryDataDiagnosticSim(tagged = true))
    }

    @Test
    fun previousTopologyMessagesCannotBeReassignedToAReplacementSim() {
        val previous = SimSelection.target.value
        val message = record("sim" to 2, "subscription_epoch" to previous.epoch)
        assertTrue(message.matchesSelectedSim(previous, 2))
        SimSelection.set(app, 1, 12, 2, "0:12,1:22")
        assertFalse(message.matchesSelectedSim(SimSelection.target.value, 2))
    }

    @Test
    fun onlyFirstOrRecoveredServingBypassesThePublishInterval() {
        fun sample(now: Long, power: Int = -90, age: Long = 0) = DiagRecord(1, now, JSONObject()
            .put("type", "serving").put("rat", "NR").put("sim", 1).put("pci", 170)
            .put("arfcn", 504990).put("seen_age_ms", 0).put("meas_age_ms", age).put("rsrp", power))
        val first = sample(1_000)
        assertTrue(first.startsLiveServing(null))
        assertFalse(sample(1_050).startsLiveServing(first))
        assertFalse(sample(17_000, age = 16_000).startsLiveServing(null))
        assertFalse(sample(17_000, power = 0).startsLiveServing(first))
        assertTrue(sample(17_000).startsLiveServing(first))
        assertTrue(sample(17_000).startsLiveServing(sample(16_900, power = -9999)))
    }

    @Test
    fun secondaryFallsBackIndependentlyAndReturnsWhenItsOwnServingArrives() {
        fun serving(sim: Int, age: Long = 0) = DiagRecord(sim.toLong(), 10_000,
            JSONObject().put("type", "serving").put("sim", sim).put("rat", "LTE")
                .put("pci", 100).put("arfcn", 1750).put("seen_age_ms", age).put("rsrp", -90))
        val source = DiagSimReception(packets = 10, lastPacketAt = 10_000)
        val primaryOnly = RootSignalState(status = RootDiagStatus.Running, selectedSim = 2, simTagged = true,
            hasModemPackets = true, records = listOf(serving(1)), simReception = mapOf(1 to source))
        assertFalse(primaryOnly.hasLiveServingCell("LTE", 11_000))
        assertEquals("selected_subscription_no_data", primaryOnly.fallbackReason("LTE", 11_000))
        val secondary = primaryOnly.copy(records = listOf(serving(1), serving(2)),
            simReception = mapOf(1 to source, 2 to source))
        assertTrue(secondary.hasLiveServingCell("LTE", 11_000))
        assertEquals("diag_live", secondary.fallbackReason("LTE", 11_000))
        assertFalse(secondary.hasLiveServingCell("LTE", 26_000))
        assertEquals("selected_serving_stale", secondary.fallbackReason("LTE", 26_000))
        assertFalse(secondary.copy(cachedMeasureIds = setOf(2L)).hasLiveServingCell("LTE", 11_000))
    }

    @Test
    fun pagingOnTheSecondaryCannotBorrowPrimaryPowerOrRefreshOldMeasurements() {
        val primary = DiagRecord(1, 20_000, JSONObject()
            .put("type", "serving").put("rat", "NR").put("sim", 1)
            .put("pci", 170).put("arfcn", 504990).put("seen_age_ms", 0)
            .put("meas_age_ms", 0).put("rsrp", -76.19))
        val secondary = DiagRecord(2, 20_000, JSONObject()
            .put("type", "serving").put("rat", "NR").put("sim", 2)
            .put("pci", 170).put("arfcn", 504990).put("seen_age_ms", 0).put("meas_age_ms", -1))
        val state = RootSignalState(status = RootDiagStatus.Running, selectedSim = 2, simTagged = true,
            records = listOf(primary, secondary))
        assertFalse(state.hasLiveServingCell("NR", 21_000))
        assertEquals("selected_measurement_unavailable", state.fallbackReason("NR", 21_000))

        val oldPower = secondary.copy(data = JSONObject(secondary.data.toString())
            .put("rsrp", -90).put("meas_age_ms", 16_000))
        assertFalse(state.copy(records = listOf(primary, oldPower)).hasLiveServingCell("NR", 21_000))

        val measured = secondary.copy(data = JSONObject(secondary.data.toString())
            .put("rsrp", -90).put("meas_age_ms", 0))
        val recovered = state.copy(records = listOf(primary, measured))
        assertTrue(recovered.hasLiveServingCell("NR", 21_000))
        assertTrue(recovered.hasLiveServingCell("NONE", 21_000))
        assertFalse(recovered.hasLiveServingCell("LTE", 21_000))
        assertFalse(recovered.hasLiveServingCell("NR", 36_000))
        for (invalid in listOf(0, -9999, 2147483647)) {
            val rejected = measured.copy(data = JSONObject(measured.data.toString()).put("rsrp", invalid))
            assertFalse(state.copy(records = listOf(rejected)).hasLiveServingCell("NR", 21_000))
        }
    }

    @Test
    fun missingPhonePermissionCannotPinTheLastIdentityOnlySnapshot() {
        SimSelection.refreshSubscriptions(app, emptyList(), 32)
        val measured = DiagRecord(1, 10_000, JSONObject()
            .put("type", "serving").put("rat", "NR").put("sim", 1)
            .put("pci", 170).put("arfcn", 504990).put("seen_age_ms", 165).put("rsrp", -79.77))
        val identityOnly = DiagRecord(2, 10_000, JSONObject()
            .put("type", "serving").put("rat", "NR").put("sim", 2)
            .put("pci", 170).put("arfcn", 504990).put("seen_age_ms", 165))
        val rows = listOf(measured, identityOnly)
        val selected = SimSelection.resolve(true, SimSelection.diagnosticSim(true),
            SimSelection.automaticSim(rows.map { it.data.diagSim() }))
        val state = RootSignalState(status = RootDiagStatus.Running, selectedSim = selected,
            simTagged = true, records = rows, hasModemPackets = true)
        assertEquals(-1, selected)
        assertFalse(state.hasLiveServingCell("NR", 11_000))
        assertEquals("subscription_mapping_unavailable", state.fallbackReason("NR", 11_000))

        SimSelection.refreshSubscriptions(app, listOf(subscription(0, 11), subscription(1, 32)), 32)
        SimSelection.updateBindings(ModemSimBindings(2, 1))
        assertEquals(2, SimSelection.resolve(true, SimSelection.diagnosticSim(true), selected))
    }

    private fun record(vararg fields: Pair<String, Any>) =
        DiagRecord(1, 1, JSONObject().also { data -> fields.forEach { data.put(it.first, it.second) } })

    @Test
    fun signalingAndEventsRespectAndroidSubscriptionSlotAndMappedDiagTags() {
        val selected = SimSelection.target.value
        assertTrue(record("sim" to 2).matchesSelectedSim(selected, 2))
        assertFalse(record("sim" to 1).matchesSelectedSim(selected, 2))
        assertTrue(record("subscription_id" to 11).matchesSelectedSim(selected, -1))
        assertFalse(record("subscription_id" to 22).matchesSelectedSim(selected, 2))
        assertTrue(record("sim_slot" to 0).matchesSelectedSim(selected, -1))
        assertFalse(record("sim_slot" to 1).matchesSelectedSim(selected, 2))
        assertFalse(record("sim" to 2).matchesSelectedSim(selected, -1))
        assertTrue(record("type" to "ims_event").matchesSelectedSim(selected, -1))
    }

    @Test
    fun extendedModemEventsNeverInterpretTheirSubscriptionAsAnAndroidId() {
        val selected = SimSelection.target.value
        assertTrue(record("dci_extended" to true, "subscription_id" to 2, "sim" to 2)
            .matchesSelectedSim(selected, 2))
        assertFalse(record("dci_extended" to true, "subscription_id" to 1, "sim" to 1)
            .matchesSelectedSim(selected, 2))
        assertFalse(record("dci_extended" to true, "subscription_id" to 0)
            .matchesSelectedSim(selected, 2))
        assertFalse(record("dci_extended" to true, "subscription_id" to 2, "sim" to 2)
            .matchesSelectedSim(selected, -1))
    }

    @Test
    fun untaggedModemRecordsStayUnknownWhileApRecordsRemainGlobal() {
        val unknown = record("sim" to 0, "dci_source" to "untagged", "type" to "nas")
        val selected = SimSelection.target.value
        assertFalse(unknown.matchesSelectedSim(selected, 1))
        assertFalse(unknown.matchesSelectedSim(selected, 2))
        assertFalse(unknown.matchesSelectedSim(selected, -1))
        assertTrue(unknown.matchesSelectedSim(selected.copy(count = 1), 0))
        assertFalse(unknown.matchesSelectedSim(selected.copy(count = 1), 1))
        assertTrue(record("type" to "sip", "src" to "logcat").matchesSelectedSim(selected, 2))
        val tagged = record("sim" to 2, "dci_source" to "tagged",
            "dci_extended" to true, "subscription_id" to 2)
        assertTrue(tagged.matchesSelectedSim(selected, 2))
        assertFalse(tagged.matchesSelectedSim(selected, 1))
        assertFalse(unknown.data.sameDiagSim(tagged.data))
    }

    @Test
    fun diagnosticExportsRetainPacketSourceWithoutPrivatePayload() {
        val data = JSONObject("""{"type":"nas","sim":2,"dci_source":"tagged","dci_extended":true,"subscription_id":2,"pdu_hex":"deadbeef"}""")
        val exported = redactDiagnostic(data)
        assertEquals(2, exported.diagSim())
        assertEquals("tagged", exported.optString("dci_source"))
        assertTrue(exported.optBoolean("dci_extended"))
        assertEquals(2, exported.optInt("subscription_id"))
        assertFalse(exported.has("pdu_hex"))
        val unknown = redactDiagnostic(JSONObject("""{"sim":0,"dci_source":"untagged"}"""))
        assertEquals(0, unknown.diagSim())
        assertEquals("untagged", unknown.optString("dci_source"))
        assertFalse(unknown.has("subscription_id"))
    }

    @Test
    fun mapRejectsOtherCardsAndUnscopedBatchesOnDualSim() {
        val selected = SimSelection.target.value.subscriptionId
        assertTrue(mapSubscriptionMatches(selected, 11, allowDefault = false))
        assertFalse(mapSubscriptionMatches(selected, 22, allowDefault = false))
        assertFalse(mapSubscriptionMatches(selected, CellularController.DEFAULT_SUBSCRIPTION_ID, allowDefault = false))
        assertTrue(mapSubscriptionMatches(selected, CellularController.DEFAULT_SUBSCRIPTION_ID, allowDefault = true))
    }

    @Test
    fun signalHistoryStaysWithTheCardAcrossSelectionAndModemMappingChanges() {
        val model = RootDiagViewModel(app, dispatcher).also { models.put("dual-sim", it) }
        val card1 = model.chartFor("LTE", 2)
        val card2 = model.chartFor("LTE", 1)
        card1.recordSignal(CellularProtocol.LTE, -80)
        card2.recordSignal(CellularProtocol.LTE, -110)
        SimSelection.set(app, 2, 22, 2, topology)
        assertSame(card1, model.chartFor("LTE", 2))
        assertEquals(listOf(-110), card2.history.value.samples.map { it.dbm })
        SimSelection.updateBindings(ModemSimBindings(1, 2))
        assertSame(card1, model.chartFor("LTE", 1))
        assertSame(card2, model.chartFor("LTE", 2))
        SimSelection.set(app, 2, 23, 2, "0:11,1:23")
        assertNotSame(card2, model.chartFor("LTE", 2))
    }
}
