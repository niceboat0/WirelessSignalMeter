package com.craxiom.networksurvey.ui.rootdiag

import android.app.Application
import androidx.lifecycle.ViewModelStore
import com.craxiom.networksurvey.db.SurveyTaskStore
import com.craxiom.networksurvey.services.RootDiagCollectorService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.time.Duration
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 34], application = Application::class)
class RootDiagBackgroundCollectionTest {
    @Test
    fun gapUsesCallbackBoundaryAndSameSubscriptionOnly() {
        val tracker = DciGapTracker()
        fun add(name: String, time: Long, sim: Int = 1, epoch: Int = 3) =
            tracker.onRrc(JSONObject().put("msg", name).put("callback_mono_ms", time)
                .put("sim", sim).put("subscription_epoch", epoch))
        add("rrcRelease", 999)
        add("Paging", 1000)
        add("rrcSetupComplete", 1000, sim = 2)
        add("rrcResumeComplete", 1000, epoch = 2)
        add("rrcResumeComplete", 6000)
        fun gap(phase: String, sim: Int) = JSONObject().put("phase", phase)
            .put("diagnostic_sim", sim).put("subscription_epoch", 3)
            .put("dci_last_log_mono_ms", if (phase == "quiet") 1000 else 6010)
            .put("dci_resume_mono_ms", 6000).put("dci_log_last_gap_ms", 5000)
            .also(tracker::annotate)
        for (phase in listOf("quiet", "resumed", "resumed_then_quiet")) {
            val result = gap(phase, 1)
            assertEquals(1000L, result.getLong("gap_start_mono_ms"))
            assertEquals("rrcRelease", result.getString("rrc_before_gap"))
            assertEquals(1L, result.getLong("rrc_before_gap_age_ms"))
            assertEquals(0L, gap(phase, 2).getLong("rrc_before_gap_age_ms"))
            assertFalse(gap(phase, -1).has("rrc_before_gap"))
        }
    }

    @Test
    fun dciGapTransitionsSurviveSamplingBetweenHeartbeats() {
        val tracker = DciGapTracker()
        fun sample(age: Int, gaps: Int) = tracker.observe(JSONObject()
            .put("dci_log_age_ms", age).put("dci_log_gaps_2s", gaps))
        assertEquals(null, sample(-1, 0))
        assertEquals(null, sample(1243, 0))
        assertEquals("quiet", sample(2244, 0))
        assertEquals(null, sample(9254, 0))
        assertEquals("resumed", sample(315, 1))
        assertEquals(null, sample(349, 1))
        assertEquals("resumed", sample(200, 2))
        assertEquals("resumed_then_quiet", sample(2200, 3))
    }

    private val dispatcher = StandardTestDispatcher()
    private val models = ViewModelStore()
    private val collectors = mutableListOf<FakeCollectorProcess>()
    private lateinit var app: Application

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        app = RuntimeEnvironment.getApplication()
        // Robolectric replaces Application between cases; a process singleton must not retain its old prefs.
        SurveyTaskStore::class.java.getDeclaredField("instance").apply { isAccessible = true }.let { field ->
            (field.get(null) as? SurveyTaskStore)?.close()
            field.set(null, null)
        }
        SimSelection.init(app)
        // The fake collector represents a known single active SIM. Individual
        // topology tests override this, including missing phone permissions.
        SimSelection.set(app, 0, null, 1, "")
        SimSelection.updateBindings(null)
        RootDiagPrefs.store(app).edit().clear().putBoolean("background_collection", false).commit()
        RootDiagCollectorService.stop(app)
        RootDiagCollectorService.stopRequested.value = false
    }

    @After
    fun tearDown() {
        models.clear()
        dispatcher.scheduler.runCurrent()
        SurveyTaskStore.get(app).finish()
        RootDiagCollectorService.stop(app)
        RootDiagCollectorService.stopRequested.value = false
        RootDiagPrefs.store(app).edit().clear().commit()
        SimSelection.set(app, 0, null, 0, "")
        SimSelection.updateBindings(null)
        Dispatchers.resetMain()
    }

    private fun model(initialPackets: Int = 1, ignoreClose: Boolean = false) = RootDiagViewModel(app, dispatcher) {
        collectors.lastOrNull()?.assertReleased()
        FakeCollectorProcess(initialPackets, ignoreClose).also { collectors += it }
    }.also { models.put("diag", it) }

    private fun advance(millis: Long = 400) {
        dispatcher.scheduler.runCurrent()
        var remaining = millis
        while (remaining > 0) {
            val step = minOf(40L, remaining)
            ShadowSystemClock.advanceBy(Duration.ofMillis(step))
            dispatcher.scheduler.advanceTimeBy(step)
            dispatcher.scheduler.runCurrent()
            remaining -= step
        }
    }

    private fun recordingDirectory(): File {
        val root = File(app.noBackupFilesDir, "qmdl")
        return File(File(root, "sessions"), File(root, "active.session").readText())
    }

    private fun recordingStatus(process: FakeCollectorProcess, state: String, packets: Int = 1, bytes: Int = 3) {
        process.emit(JSONObject().put("type", "qmdl").put("state", state)
            .put("session_id", recordingDirectory().name).put("file_open", state == "recording")
            .put("packets", packets).put("bytes", bytes).put("persisted_bytes", bytes).put("rc", 0)
            .put("segment", 1).toString())
    }

    private fun beginRecording(model: RootDiagViewModel, process: FakeCollectorProcess) {
        SurveyTaskStore.get(app).start("threshold recording", needLog = false)
        advance()
        model.startQmdl()
        advance()
        val active = File(recordingDirectory(), "part-000001.qmdl")
        active.writeBytes(byteArrayOf(1))
        recordingStatus(process, "recording")
        advance()
        assertEquals(QmdlPhase.Recording, model.qmdl.value.phase)
    }

    @Test
    fun unknownSimTopologyRejectsRecordingWithoutSendingAnUnfilteredStart() {
        SimSelection.set(app, 0, null, 0, "")
        SurveyTaskStore.get(app).start("unknown data card", needLog = false)
        val model = model()
        model.enterForeground()
        advance(600)
        val process = collectors.single()
        model.startQmdl()
        advance(6_000)
        assertEquals(QmdlPhase.Idle, model.qmdl.value.phase)
        assertTrue(model.qmdl.value.primarySimUnavailable)
        assertTrue(process.commands.isEmpty())
        assertFalse(File(app.noBackupFilesDir, "qmdl/active.session").exists())
    }

    @Test
    fun liveSubscriberReceivesSignalsBeforeTheMeasurementTickAndClearDropsPendingRows() {
        val model = model()
        model.enterForeground()
        advance(600)
        val job = CoroutineScope(dispatcher).launch { model.signaling.collect {} }
        try {
            val process = collectors.single()
            fun emit(index: Int) = process.emit(JSONObject().put("type", "rrc").put("rat", "NR")
                .put("msg", "Paging").put("index", index).toString())
            for (i in 0 until 35) emit(i)
            advance(80)
            val rows = model.signaling.value.filter { it.type == "rrc" }
            assertEquals((34 downTo 0).toList(), rows.map { it.data.getInt("index") })
            var remaining = livePrefixSize(rows, null)
            assertEquals(35, remaining)
            for (index in 0 until 35) {
                remaining--
                assertEquals(index, rows[remaining].data.getInt("index"))
                assertEquals(remaining, livePrefixSize(rows, rows[remaining].id))
            }
            val first = DiagRecord(1, 1000, JSONObject().put("t", 1000))
            val next = DiagRecord(2, 1000, JSONObject().put("t", 1482))
            assertEquals(482L, liveRowDelayMs(first, next, 0, 0))
            assertEquals(402L, liveRowDelayMs(first, next, 80, 0))
            assertEquals(0L, liveRowDelayMs(first, next, 500, 0))
            assertEquals(55L, liveRowDelayMs(first, first, 0, 0))
            assertEquals(482L, liveRowDelayMs(first, next, 0, 0))
            assertEquals(482L, liveRowDelayMs(first, next, 0, 450))
            assertEquals(482L, liveRowDelayMs(first, next, 0, 1500))
            assertEquals(482L, liveRowDelayMs(first, next, 0, 3000))
            // Paging at 01.560, 02.520 and 02.840 arrived in one callback at 03.070.
            val paging = listOf(1560L, 2520L, 2840L).mapIndexed { i, t ->
                DiagRecord(i.toLong(), 3070L, JSONObject().put("t", t))
            }
            assertEquals(960L, liveRowDelayMs(paging[0], paging[1], 0, 0))
            assertEquals(320L, liveRowDelayMs(paging[1], paging[2], 0, 0))
            assertEquals(0L, liveRowDelayMs(paging[1], paging[2], 960, 960))
            fun mr(id: Long, t: Long, sim: Int = 1) = DiagRecord(id, 1000, JSONObject()
                .put("type", "rrc").put("msg", "measurementReport").put("modem_time_ms", t)
                .put("sim", sim).put("rat", "NR").put("pci", 73).put("arfcn", 428910))
            val start = mr(2, 1039)
            val reports = listOf(mr(6, 1041, 2), mr(5, 1041), mr(4, 1040), mr(3, 1040), start, mr(1, 1000))
            assertEquals(1L, liveGroupEnd(reports, reports.last()))
            assertEquals(2L, liveGroupEnd(listOf(start), start))
            assertEquals(5L, liveGroupEnd(reports, start))
            assertEquals(39L, liveRowDelayMs(reports.last(), start, 0, 100))
            assertEquals(90L, liveRowDelayMs(null, start, 0, 0))
            fun latePaging(time: Long, lag: Long) = DiagRecord(time, 5000L, JSONObject()
                .put("t", time).put("modem_time_ms", time - 649).put("callback_time_ms", time + lag))
            val before = latePaging(2000, 1000)
            assertEquals(320L, liveRowDelayMs(before, latePaging(2320, 399), 0, 0))
            assertEquals(320L, liveRowDelayMs(before, latePaging(2320, 400), 0, 0))
            assertEquals(640L, liveRowDelayMs(before, latePaging(2640, 6000), 0, 6000))
            assertEquals(1L, liveRowDelayMs(before, latePaging(2001, 6000), 0, 6000))
            assertEquals(660L, liveRowDelayMs(before, latePaging(2960, 6000), 300, 0))
            assertEquals(0, livePrefixSize(rows, -1L))
            model.clearSignaling()
            advance(80)
            assertTrue(model.signaling.value.isEmpty())
            emit(35)
            advance(80)
            assertEquals(35, model.signaling.value.single().data.getInt("index"))
        } finally {
            job.cancel()
        }
    }

    @Test
    fun sipPublishKeepsFullDetailsAndRetransmissionsAndHonorsClear() {
        val model = model()
        model.enterForeground()
        advance()
        val process = collectors.single()
        val raw = "INVITE sip:100@example.invalid SIP/2.0\r\nCSeq: 1 INVITE\r\n\r\n"
        fun emitSip(source: String, key: String = "invite") {
            val row = JSONObject().put("type", "sip").put("src", source)
                .put("sip_key", key).put("call_id", "test-call").put("method", "INVITE")
            if (source == "pcap") row.put("raw_text_private", raw)
            process.emit(row.toString())
        }

        emitSip("logcat")
        advance(600)
        assertEquals("logcat", model.signaling.value.single { it.type == "sip" }.source)

        emitSip("pcap")
        advance(600)
        val complete = model.signaling.value.single { it.type == "sip" }
        assertEquals("pcap", complete.source)
        assertEquals(raw, complete.rawText)

        emitSip("logcat")
        emitSip("pcap")
        advance(600)
        val captures = model.signaling.value.filter { it.type == "sip" }
        assertEquals(2, captures.size)
        assertTrue(captures.all { it.source == "pcap" && it.rawText == raw })

        model.clearSignaling()
        advance(600)
        assertTrue(model.signaling.value.isEmpty())
        emitSip("pcap", "new-invite")
        advance(600)
        assertEquals("new-invite", model.signaling.value.single { it.type == "sip" }.data.optString("sip_key"))
    }

    @Test
    fun collectorBurstAcrossReadChunksKeepsSipOrderAndDetails() {
        val model = model()
        model.enterForeground()
        advance()
        val process = collectors.single()
        val expected = (0 until 200).map { index ->
            "INVITE sip:$index@example.invalid SIP/2.0\r\nCSeq: $index INVITE\r\n\r\n"
        }
        for ((index, raw) in expected.withIndex()) {
            if (index % 11 == 0) process.emit("{malformed-json")
            process.emit(JSONObject().put("type", "sip").put("src", "pcap")
                .put("sip_key", "burst-$index").put("call_id", "burst-call-$index")
                .put("method", "INVITE").put("raw_text_private", raw).toString())
        }
        process.heartbeat(packets = 200)
        advance(2_000)

        val messages = model.signaling.value.asReversed().filter { it.type == "sip" }
        assertEquals(expected, messages.map { it.rawText })
        assertEquals((0 until 200).map { "burst-$it" }, messages.map { it.data.optString("sip_key") })
        assertTrue(model.signal.value.hasModemPackets)
        assertEquals(1, collectors.size)
    }

    @Test
    fun repeatedProviderStatusIsCoalescedButChangesAndNewCollectorsAreKept() {
        val model = model()
        model.enterForeground()
        advance()
        fun emit(detail: String) = collectors.last().emit(
            """{"type":"ims_provider","name":"test_diag_provider","status":"available","available":true,"detail":"$detail"}""")
        fun notices(): List<JSONObject> {
            @Suppress("UNCHECKED_CAST")
            val rows = RootDiagViewModel::class.java.getDeclaredField("diagnosticRecords")
                .apply { isAccessible = true }.get(model) as ArrayDeque<JSONObject>
            return rows
                .filter { it.optString("type") == "ims_provider" && it.optString("name") == "test_diag_provider" }
        }
        val initial = notices().size
        repeat(20) { emit("0x156E") }
        advance(800)
        assertEquals(initial + 1, notices().size)
        emit("sip")
        advance(600)
        assertEquals(initial + 2, notices().size)
        assertEquals("sip", notices().last().optString("detail"))
        model.pause()
        advance()
        model.retry()
        advance()
        emit("sip")
        advance(600)
        assertEquals(initial + 3, notices().size)
    }

    @Test
    fun sameBearerOnTwoSimsSurvivesTheOtherSimsRelease() {
        val model = model()
        model.enterForeground()
        advance()
        val process = collectors.single()
        for (sim in 1..2) {
            process.emit("""{"type":"nas_pdu","rat":"LTE","sim":$sim,"ebi":5,"apn":"data$sim","qci":9}""")
            process.emit("""{"type":"nas_qos","rat":"LTE","sim":$sim,"ebi":6,"linked_ebi":5,"qci":1}""")
        }
        advance(1000)
        assertEquals(4, model.signal.value.records.count { it.type in setOf("nas_pdu", "nas_qos") })
        process.emit("""{"type":"nas_release","rat":"LTE","sim":2,"ebi":5}""")
        advance(1000)
        val remaining = model.signal.value.records.filter { it.type in setOf("nas_pdu", "nas_qos") }
        assertEquals(2, remaining.size)
        assertTrue(remaining.all { it.data.diagSim() == 1 })
        assertEquals("data1", remaining.first { it.type == "nas_pdu" }.data.optString("apn"))
    }

    @Test
    fun lteBearerRejectClearsItsStoredSessionAndLinkedQos() {
        val model = model()
        model.enterForeground()
        advance()
        val process = collectors.single()
        process.emit("""{"type":"nas_pdu","rat":"LTE","sim":1,"ebi":5,"apn":"data","qci":9}""")
        process.emit("""{"type":"nas_qos","rat":"LTE","sim":1,"ebi":6,"linked_ebi":5,"qci":1}""")
        advance(600)
        assertEquals(2, model.signal.value.records.count { it.type == "nas_pdu" || it.type == "nas_qos" })

        process.emit("""{"type":"nas_reject","rat":"LTE","sim":1,"ebi":5,"reject":"default_bearer","cause":29}""")
        advance(600)
        assertTrue(model.signal.value.records.none { it.type == "nas_pdu" || it.type == "nas_qos" })
    }

    @Test
    fun sessionModificationAndDeregistrationStayOnTheirOwnSim() {
        val model = model()
        model.enterForeground()
        advance()
        val process = collectors.single()
        for (sim in 1..2) {
            process.emit("""{"type":"nas_pdu","rat":"NR","sim":$sim,"psi":1,"dnn":"data$sim","ambr_dl_mbps":100}""")
        }
        process.emit("""{"type":"nas_pdu","rat":"NR","sim":1,"psi":1,"dnn":"","modified":true,"ambr_dl_mbps":200}""")
        advance(1000)
        val sessions = model.signal.value.records.filter { it.type == "nas_pdu" }
        assertEquals(2, sessions.size)
        assertEquals("data1", sessions.single { it.data.diagSim() == 1 }.data.optString("dnn"))
        assertEquals(100, sessions.single { it.data.diagSim() == 2 }.data.optInt("ambr_dl_mbps"))
        process.emit("""{"type":"nas_mm","rat":"NR","sim":1,"state":"Deregistered"}""")
        advance(1000)
        assertEquals(2, model.signal.value.records.single { it.type == "nas_pdu" }.data.diagSim())
    }

    @Test
    fun unknownModemSessionsNeverReplaceOrReleaseVerifiedSubscriptions() {
        val model = model()
        model.enterForeground()
        advance()
        val process = collectors.single()
        for (sim in 1..2) {
            process.emit("""{"type":"nas_pdu","rat":"LTE","sim":$sim,"dci_source":"tagged","dci_extended":true,"subscription_id":$sim,"ebi":5,"apn":"data$sim","qci":9}""")
        }
        process.emit("""{"type":"nas_pdu","rat":"LTE","sim":0,"dci_source":"untagged","ebi":5,"apn":"unknown","qci":9}""")
        advance(1000)
        val before = model.signal.value.records.filter { it.type == "nas_pdu" }
        assertEquals(setOf(0, 1, 2), before.map { it.data.diagSim() }.toSet())
        assertEquals("data1", before.single { it.data.diagSim() == 1 }.data.optString("apn"))
        process.emit("""{"type":"nas_release","rat":"LTE","sim":0,"dci_source":"untagged","ebi":5}""")
        advance(1000)
        val after = model.signal.value.records.filter { it.type == "nas_pdu" }
        assertEquals(setOf(1, 2), after.map { it.data.diagSim() }.toSet())
        assertEquals("data1", after.single { it.data.diagSim() == 1 }.data.optString("apn"))
        assertEquals("data2", after.single { it.data.diagSim() == 2 }.data.optString("apn"))
    }

    @Test
    fun replacingSubscriptionClearsOldRadioStateWithoutRestartingTheCollector() {
        SimSelection.set(app, 1, 11, 2, "0:11,1:22")
        val model = model()
        model.enterForeground()
        advance()
        val process = collectors.single()
        process.emit("""{"type":"status","state":"running","pkts":10,"dci_sim1_pkts":10,"dci_sim2_pkts":0}""")
        process.emit("""{"type":"serving","rat":"LTE","sim":1,"pci":10,"arfcn":100,"rsrp":-90,"seen_age_ms":0}""")
        process.emit("""{"type":"nas_pdu","rat":"LTE","sim":1,"ebi":5,"apn":"old-card"}""")
        advance(600)
        assertTrue(model.signal.value.records.any { it.type == "serving" })
        val epoch = SimSelection.target.value.epoch
        SimSelection.set(app, 1, 12, 2, "0:12,1:22")
        advance(600)
        assertTrue(model.signal.value.records.isEmpty())
        assertTrue(model.signal.value.subscriptionEpoch > epoch)
        process.emit("""{"type":"status","state":"running","pkts":10,"dci_sim1_pkts":10,"dci_sim2_pkts":0}""")
        process.emit("""{"type":"serving","rat":"LTE","sim":1,"pci":10,"arfcn":100,"rsrp":-90,"seen_age_ms":10000}""")
        advance(600)
        assertTrue(model.signal.value.records.none { it.type == "serving" })
        assertEquals(null, model.signal.value.simReception[1]?.lastPacketAt)
        process.emit("""{"type":"serving","rat":"LTE","sim":1,"pci":20,"arfcn":200,"rsrp":-80,"seen_age_ms":0}""")
        advance(600)
        assertEquals(20, model.signal.value.records.single { it.type == "serving" }.data.optInt("pci"))
        assertEquals(1, collectors.size)
        assertEquals(RootDiagStatus.Running, model.signal.value.status)
    }

    @Test
    fun dualServingSnapshotsWithoutAndroidSubscriptionsDoNotSelectTheLastCard() {
        val model = model()
        model.enterForeground()
        advance()
        val process = collectors.single()
        process.emit("""{"type":"status","state":"running","pkts":10,"dci_sim_tags":true,"dci_sim1_pkts":8,"dci_sim2_pkts":2}""")
        process.emit("""{"type":"serving","rat":"NR","sim":1,"pci":170,"arfcn":504990,"rsrp":-79.77,"seen_age_ms":0}""")
        process.emit("""{"type":"serving","rat":"NR","sim":2,"pci":170,"arfcn":504990,"seen_age_ms":0}""")
        advance(1_000)
        assertEquals(2, model.signal.value.records.count { it.type == "serving" })
        assertEquals(-1, model.signal.value.selectedSim)
        assertFalse(model.signal.value.hasLiveServingCell("NR", android.os.SystemClock.elapsedRealtime()))

        // Reversing emission order must not make the measured first card the automatic choice either.
        process.emit("""{"type":"serving","rat":"NR","sim":2,"pci":170,"arfcn":504990,"seen_age_ms":0}""")
        process.emit("""{"type":"serving","rat":"NR","sim":1,"pci":170,"arfcn":504990,"rsrp":-79.77,"seen_age_ms":0}""")
        advance(1_000)
        assertEquals(-1, model.signal.value.selectedSim)
        assertEquals(1, collectors.size)
        assertEquals(RootDiagStatus.Running, model.signal.value.status)
    }

    @Test
    fun lteRarCacheIsIsolatedAndClearedOnlyForTheChangingSim() {
        val model = model()
        model.enterForeground()
        advance()
        val process = collectors.single()
        for (sim in 1..2) {
            process.emit("""{"type":"lte_rach","src":"0xB168","t":1000,"rat":"LTE","sim":$sim,"pci":10,"arfcn":0,"ta":$sim}""")
        }
        advance(1000)
        assertEquals(2, model.signal.value.records.count { it.type == "lte_rach" })
        process.emit("""{"type":"cell_change","rat":"LTE","sim":1,"to_pci":11,"to_arfcn":100}""")
        advance(1000)
        assertEquals(2, model.signal.value.records.single { it.type == "lte_rach" }.data.diagSim())
    }

    @Test
    fun liveGrantSamplesKeepZeroCountsAndSimRatCarrierIsolationWithoutRecording() {
        val model = model()
        model.enterForeground()
        advance()
        val process = collectors.single()
        for (sim in 1..2) {
            for (rat in listOf("LTE", "NR")) {
                val type = "${rat.lowercase()}_grants"
                val channel = if (rat == "NR") "arfcn" else "earfcn"
                process.emit("""{"type":"$type","rat":"$rat","sim":$sim,"pci":10,"$channel":100,"dt_ms":500,"cc":[{"cc":0,"ul_grants":$sim,"dl_grants":4},{"cc":1,"ul_grants":0,"dl_grants":0}]}""")
            }
        }
        advance(1_000)
        val samples = model.signal.value.records.filter { it.type == "schedule_sample" }
        assertEquals(8, samples.size)
        for (sim in 1..2) {
            for (rat in listOf("LTE", "NR")) {
                val rows = samples.filter { it.data.diagSim() == sim && it.data.optString("rat") == rat }
                assertEquals(2, rows.size)
                val primary = rows.single { it.data.optInt("cc") == 0 }.data
                val secondary = rows.single { it.data.optInt("cc") == 1 }.data
                assertEquals("${sim * 2}.0", primary.grantsPerSecond("ul_grants").grantText())
                assertEquals("8.0", primary.grantsPerSecond("dl_grants").grantText())
                assertEquals("-", secondary.grantsPerSecond("ul_grants").grantText())
            }
        }
        process.emit("""{"type":"cell_change","rat":"LTE","sim":1,"to_pci":11,"to_arfcn":200}""")
        advance(800)
        val after = model.signal.value.records.filter { it.type == "schedule_sample" }
        assertTrue(after.none { it.data.diagSim() == 1 && it.data.optString("rat") == "LTE" })
        assertEquals(6, after.size)
        assertEquals(QmdlPhase.Idle, model.qmdl.value.phase)
        assertTrue(process.commands.isEmpty())
    }

    @Test
    fun deniedRootNeverRequestsForegroundService() {
        val model = RootDiagViewModel(app, dispatcher) {
            FakeCollectorProcess(null).apply {
                emit("""{"type":"status","state":"denied"}""")
                exit()
            }
        }.also { models.put("diag", it) }
        model.enterForeground()
        assertFalse(RootDiagCollectorService.isMaintained)
        advance()
        assertEquals(RootDiagStatus.Denied, model.signal.value.status)
        assertFalse(RootDiagCollectorService.isMaintained)
        model.leaveForeground()
        advance()
        assertFalse(RootDiagCollectorService.isMaintained)
    }

    @Test
    fun legacyDisabledPreferenceDoesNotStopLiveListeningWhenActivityLeaves() {
        val model = model()
        model.enterForeground()
        assertFalse(RootDiagCollectorService.isMaintained)
        advance()
        assertEquals(RootDiagStatus.Running, model.signal.value.status)
        assertTrue(RootDiagCollectorService.isMaintained)

        model.leaveForeground()
        advance()

        assertEquals(DiagRecordingPolicy.Mode.LiveView, model.collectionMode.value)
        assertEquals(RootDiagStatus.Running, model.signal.value.status)
        assertTrue(RootDiagCollectorService.isMaintained)
        assertEquals(QmdlPhase.Idle, model.qmdl.value.phase)
        assertFalse(model.qmdl.value.hasRecording)
        assertTrue(collectors.single().commands.isEmpty())
    }

    @Test
    fun manualPauseSurvivesActivityAndOverlayPreferenceChangesUntilExplicitRetry() {
        val model = model()
        model.enterForeground()
        model.pause()
        model.leaveForeground()
        model.enterForeground()
        model.onCollectionPreferenceChanged()
        advance()

        assertEquals(DiagRecordingPolicy.Mode.Idle, model.collectionMode.value)
        assertFalse(RootDiagCollectorService.isMaintained)
        assertEquals(QmdlPhase.Idle, model.qmdl.value.phase)

        model.retry()
        advance()

        assertEquals(DiagRecordingPolicy.Mode.LiveView, model.collectionMode.value)
        assertEquals(RootDiagStatus.Running, model.signal.value.status)
        assertTrue(RootDiagCollectorService.isMaintained)
        assertEquals(QmdlPhase.Idle, model.qmdl.value.phase)
    }

    @Test
    fun screenLockDoesNotResetOrCancelACollectorThatIsStillAlive() {
        val model = model()
        model.enterForeground()
        advance()
        val process = collectors.single()
        RootDiagCollectorService.stop(app)
        assertFalse(RootDiagCollectorService.isMaintained)

        model.leaveForeground()
        advance()

        assertEquals(DiagRecordingPolicy.Mode.LiveView, model.collectionMode.value)
        assertEquals(RootDiagStatus.Running, model.signal.value.status)
        assertTrue(process.isAlive)

        model.enterForeground()
        advance()

        assertEquals(RootDiagStatus.Running, model.signal.value.status)
        assertEquals(DiagRecordingPolicy.Mode.LiveView, model.collectionMode.value)
        assertTrue(process.isAlive)
        assertEquals(1, collectors.size)
    }

    @Test
    fun foregroundEntryRestartsOnlyAfterTheCollectorProcessIsGone() {
        val model = model()
        model.enterForeground()
        advance()
        val previous = collectors.single()
        previous.exit()

        model.enterForeground()
        assertEquals(1, collectors.size)
        advance()
        previous.assertReleased()

        advance(CollectorRestartPolicy.delayMs(0))
        assertEquals(2, collectors.size)
        assertEquals(RootDiagStatus.Running, model.signal.value.status)
    }

    @Test
    fun malformedCollectorLineDoesNotStopLaterStatusUpdates() {
        val model = model()
        model.enterForeground()
        advance()
        val process = collectors.single()

        process.emit("{malformed-json")
        process.heartbeat(packets = 2)
        advance()

        assertEquals(RootDiagStatus.Running, model.signal.value.status)
        assertTrue(model.signal.value.hasModemPackets)
    }

    @Test
    fun pauseStillStopsAnAliveCollector() {
        val model = model()
        model.enterForeground()
        advance()
        val process = collectors.single()

        model.pause()
        advance()

        assertEquals(DiagRecordingPolicy.Mode.Idle, model.collectionMode.value)
        process.assertReleased()
        assertEquals(1, collectors.size)
    }

    @Test
    fun immediateRetryStartsOnlyAfterThePausedCollectorCloses() {
        val model = model()
        model.enterForeground()
        advance()

        model.pause()
        model.retry()
        assertEquals(1, collectors.size)

        advance()
        assertEquals(2, collectors.size)
        assertEquals(RootDiagStatus.Running, model.signal.value.status)
    }

    @Test
    fun silentReconnectReleasesThePreviousCollectorBeforeStartingAnother() {
        val model = model(initialPackets = 0)
        model.enterForeground()
        advance(10_000)
        collectors.single().heartbeat(packets = 0)
        advance(10_400)
        assertTrue(model.signal.value.modemWaitTimedOut)

        model.reconnectSilentCollector()
        assertEquals(1, collectors.size)
        advance()

        assertEquals(2, collectors.size)
        assertEquals(RootDiagStatus.Running, model.signal.value.status)
        assertFalse(model.signal.value.modemWaitTimedOut)
    }

    @Test
    fun taskRunnerWaitsForRecordingAckAndFinishesOnlyAfterArchive() {
        val task = SurveyTaskStore.get(app).start("plan recording", needLog = true, recordingFormat = DiagLogFormat.Qmdl.name)
        val model = model()
        model.enterForeground()
        advance()
        val process = collectors.single()
        val runner = CoroutineScope(dispatcher)
        try {
            assertEquals("Task recording policy", DiagRecordingPolicy.Mode.TaskRecording, model.collectionMode.value)
            assertEquals("Task recording format", DiagLogFormat.Qmdl.name,
                com.craxiom.networksurvey.db.recallSurveyRecordingFormat(app, task.id))
            val ready = runner.async { model.awaitTaskRecording(task.id) }
            advance()
            assertFalse(ready.isCompleted)
            assertEquals(QmdlPhase.Starting, model.qmdl.value.phase)
            val dir = recordingDirectory()
            recordingStatus(process, "recording", packets = 0, bytes = 0)
            advance()
            assertFalse("An open empty file cannot release traffic", ready.isCompleted)
            process.emit("""{"type":"qmdl","session_id":"old-session","state":"recording","packets":1,"persisted_bytes":3,"file_open":true}""")
            advance()
            assertFalse("An older session cannot release traffic", ready.isCompleted)
            File(dir, "part-000001.qmdl").writeBytes(byteArrayOf(1, 2, 3))
            recordingStatus(process, "recording")
            advance()
            assertTrue(ready.isCompleted)
            assertTrue(model.isTaskRecording(task.id))

            val finished = runner.async { model.finishTaskRecording(task.id) }
            advance()
            assertFalse(finished.isCompleted)
            assertEquals(QmdlPhase.Stopping, model.qmdl.value.phase)
            recordingStatus(process, "stopped")
            advance()
            assertTrue(finished.isCompleted)
            assertEquals(null, finished.getCompleted())
            assertTrue(File(dir, "part-000001.qmdl").isFile)
            assertEquals(task.id, JSONObject(File(dir, "manifest.json").readText()).getString("task_id"))
            assertFalse(File(dir.parentFile!!.parentFile, "active.session").exists())
        } finally { runner.cancel() }
    }

    @Test
    fun cancellingPlanBeforeRecordingStartsPreventsDelayedAutoStart() {
        val task = SurveyTaskStore.get(app).start("cancelled plan", needLog = true, recordingFormat = DiagLogFormat.Qmdl.name)
        val model = model()
        val runner = CoroutineScope(dispatcher)
        try {
            runner.async { model.finishTaskRecording(task.id) }
            advance()
            model.enterForeground()
            advance(2_000)
            assertEquals(QmdlPhase.Idle, model.qmdl.value.phase)
            assertTrue(collectors.single().commands.isEmpty())
        } finally { runner.cancel() }
    }

    @Test
    fun retryWhileStoppingQmdlWaitsForTheAcknowledgmentAndArchivesTheRecording() {
        val task = SurveyTaskStore.get(app).start("QMDL test", needLog = false)
        val model = model()
        model.enterForeground()
        advance()
        val process = collectors.single()
        assertTrue(process.commands.isEmpty())

        model.startQmdl()
        advance()
        assertEquals("Q", process.commands.toString())
        val recordingDir = recordingDirectory()
        val active = File(recordingDir, "part-000001.qmdl")
        val archived = File(recordingDir, "manifest.json")
        val samples = byteArrayOf(1, 2, 3)
        assertTrue(active.isFile)
        active.writeBytes(samples)
        recordingStatus(process, "recording")
        advance()
        assertEquals(QmdlPhase.Recording, model.qmdl.value.phase)

        model.pause()
        model.retry()
        advance()

        assertEquals("QS", process.commands.toString())
        assertEquals(QmdlPhase.Stopping, model.qmdl.value.phase)
        assertEquals(1, collectors.size)
        assertTrue(process.isAlive)
        assertTrue(active.isFile)
        assertFalse(archived.exists())

        recordingStatus(process, "stopped")
        advance()

        assertEquals(2, collectors.size)
        assertEquals(QmdlPhase.Idle, model.qmdl.value.phase)
        assertEquals(QmdlResult.Saved, model.qmdl.value.result)
        assertTrue(model.qmdl.value.hasRecording)
        assertTrue(samples.contentEquals(active.readBytes()))
        assertEquals(task.id, JSONObject(archived.readText()).getString("task_id"))
    }

    @Test
    fun lingeringProcessExitFinalizesQmdlAndHonorsRetryRequestedWhileItWasAlive() {
        val task = SurveyTaskStore.get(app).start("Lingering QMDL", needLog = false)
        val model = model(ignoreClose = true)
        model.enterForeground()
        advance()
        val process = collectors.single()

        model.startQmdl()
        advance()
        recordingStatus(process, "recording")
        advance()
        assertEquals(QmdlPhase.Recording, model.qmdl.value.phase)

        val recordingDir = recordingDirectory()
        val active = File(recordingDir, "part-000001.qmdl")
        val archived = File(recordingDir, "manifest.json")
        val samples = byteArrayOf(4, 5, 6)
        active.writeBytes(samples)
        process.failReads()
        advance()

        assertTrue(process.isAlive)
        assertTrue(model.qmdl.value.recovering)
        assertTrue(active.isFile)
        assertFalse(archived.exists())

        model.retry()
        process.exit()
        advance(CollectorRestartPolicy.delayMs(0))

        assertEquals(2, collectors.size)
        assertEquals(QmdlPhase.Idle, model.qmdl.value.phase)
        assertEquals(QmdlResult.Interrupted, model.qmdl.value.result)
        assertTrue(model.qmdl.value.hasRecording)
        assertTrue(samples.contentEquals(active.readBytes()))
        assertEquals(task.id, JSONObject(archived.readText()).getString("task_id"))
        assertEquals(RootDiagStatus.Running, model.signal.value.status)
    }

    @Test
    fun normalVolumeChangeKeepsTheTaskRecordingAndRejectsOldStopAcks() {
        val task = SurveyTaskStore.get(app).start("segmented plan", needLog = true, recordingFormat = DiagLogFormat.Dlf.name)
        val model = model()
        model.enterForeground()
        advance(1_000)
        val process = collectors.single()
        val directory = recordingDirectory()
        File(directory, "part-000001.dlf").writeBytes(byteArrayOf(1, 2, 3))
        recordingStatus(process, "recording")
        advance()
        assertTrue(model.isTaskRecording(task.id))
        File(directory, "part-000002.dlf").writeBytes(byteArrayOf(4, 5, 6))
        process.emit(JSONObject().put("type", "qmdl").put("state", "recording")
            .put("session_id", directory.name).put("file_open", true).put("segment", 2)
            .put("packets", 2).put("bytes", 6).put("persisted_bytes", 6).toString())
        advance()
        assertTrue(model.isTaskRecording(task.id))
        assertEquals(2, model.qmdl.value.currentSegment)
        process.emit("""{"type":"qmdl","state":"stopped","session_id":"old-session"}""")
        advance()
        assertTrue(model.isTaskRecording(task.id))
        assertFalse(File(directory, "manifest.json").exists())
        assertEquals(DiagRecordingPolicy.Mode.TaskRecording, model.collectionMode.value)
        assertEquals(1, collectors.size)
    }

    @Test
    fun emptyRecordingHasABoundedPreparationAndExplainsWhyTrafficWasNotStarted() {
        val task = SurveyTaskStore.get(app).start("empty plan", needLog = true, recordingFormat = DiagLogFormat.Qmdl.name)
        val model = model()
        model.enterForeground()
        advance(1_000)
        val process = collectors.single()
        recordingStatus(process, "recording", packets = 0, bytes = 0)
        advance()
        val runner = CoroutineScope(dispatcher)
        try {
            val ready = runner.async { runCatching { model.awaitTaskRecording(task.id) } }
            repeat(16) {
                process.heartbeat(packets = 0)
                advance(3_000)
            }
            assertTrue(ready.isCompleted)
            assertTrue(ready.getCompleted().isFailure)
            val message = ready.getCompleted().exceptionOrNull()!!.message.orEmpty()
            assertTrue(message, message.contains("未收到有效"))
            assertFalse(model.qmdl.value.ready)
        } finally { runner.cancel() }
    }

    @Test
    fun modemEventIsLocalizedButKeepsEnglishEvidenceAndIsNotAProcedure() {
        val model = model()
        model.enterForeground()
        advance()
        val process = collectors.single()

        process.emit(
            """{"type":"event","rat":"LTE","src":"EVENT","event_id":1607,""" +
                """"event":"LTE_RRC_OUT_OF_SERVICE","msg":"LTE_RRC_OUT_OF_SERVICE",""" +
                """"display_msg":"LTE_RRC_OUT_OF_SERVICE","payload_len":0,"t":1}""",
        )
        advance(600)

        val event = model.signaling.value.single { it.type == "event" }
        assertEquals("service", event.data.optString("family"))
        assertEquals("loss", event.data.optString("phase"))
        assertEquals("oos_is_modem_state", event.data.optString("non_claim"))
        /* Display is localized... */
        assertEquals("LTE 无服务", event.data.optString("display_msg"))
        assertEquals("LTE 无服务", event.title())
        /* ...but the collector's raw name is untouched for export. */
        assertEquals("LTE_RRC_OUT_OF_SERVICE", event.data.optString("msg"))
        assertEquals("LTE_RRC_OUT_OF_SERVICE", event.data.optString("event"))
        /* A baseband report must not become a procedure outcome. */
        assertTrue(model.signaling.value.none { it.type == "process_event" })
    }

    @Test
    fun modemEventLinksToNearbyRrcAsTemporalContextOnly() {
        val model = model()
        model.enterForeground()
        advance()
        val process = collectors.single()

        process.emit(
            """{"type":"rrc","rat":"NR","msg":"rrcReconfiguration","ch":"DL-DCCH",""" +
                """"pci":899,"arfcn":633984,"t":10}""",
        )
        advance(100)
        process.emit(
            """{"type":"event","rat":"NR","src":"EVENT","event_id":3243,""" +
                """"event":"NR5G_RRC_SCG_FAILURE","msg":"NR5G_RRC_SCG_FAILURE",""" +
                """"display_msg":"NR5G_RRC_SCG_FAILURE","t":11}""",
        )
        advance(600)

        val rrc = model.signaling.value.single { it.type == "rrc" }
        val event = model.signaling.value.single { it.type == "event" }
        /* Cell context is carried over... */
        assertEquals(899, event.data.optInt("pci", -1))
        assertEquals(633984, event.data.optInt("arfcn", -1))
        /* ...but only as a temporal neighbour: no cause or transaction id. */
        assertEquals("time_window", event.data.optString("association_basis"))
        assertEquals(rrc.data.optLong("message_id"), event.data.optLong("related_message_id"))
        assertFalse(event.data.has("cause"))
        assertFalse(event.data.has("rrc_transaction_id"))
    }

    @Test
    fun thresholdPeriodOpensOnSustainedLowRateAndStaysOutOfProcedureOutcomes() {
        val model = model()
        model.enterForeground()
        advance()
        val process = collectors.single()
        beginRecording(model, process)

        fun lowRate() = process.emit(
            """{"type":"layer_throughput","rat":"NR","layer":"PDCP","dir":"DL","source":"0xB842",""" +
                """"src":"0xB842","dt_ms":1000,"mbps":0.20}""",
        )

        /* One bad sample per second: the 11th reaches the 10 s dwell. */
        for (i in 0 until 11) {
            lowRate()
            advance(1_000)
        }
        advance(600)

        val start = model.signaling.value.single { it.type == "threshold_period" }
        assertEquals("start", start.data.optString("phase"))
        assertEquals("threshold", start.data.optString("family"))
        assertEquals("nr_pdcp_dl_low", start.data.optString("threshold_key"))
        assertEquals("low_throughput_may_be_idle", start.data.optString("non_claim"))
        assertEquals("threshold_reported_samples_only", start.data.optString("non_claim_general"))
        assertEquals(1.0, start.data.optDouble("threshold", Double.NaN), 1e-9)
        assertFalse(start.data.has("period_end_ms"))
        /* A period is an observation, never a procedure outcome. */
        assertTrue(model.signaling.value.none { it.type == "process_event" })
    }

    @Test
    fun thresholdPeriodClosesOnRecoveryAndOnSampleGap() {
        fun lowRate(process: FakeCollectorProcess, mbps: Double) = process.emit(
            """{"type":"layer_throughput","rat":"NR","layer":"PDCP","dir":"DL","src":"0xB842",""" +
                """"dt_ms":1000,"mbps":$mbps}""",
        )

        val model = model()
        model.enterForeground()
        advance()
        val process = collectors.single()
        beginRecording(model, process)
        for (i in 0 until 11) {
            lowRate(process, 0.20)
            advance(1_000)
        }
        /* Ten seconds of healthy samples close the period as recovered. */
        for (i in 0 until 11) {
            lowRate(process, 5.00)
            advance(1_000)
        }
        advance(600)
        val end = model.signaling.value.filter { it.type == "threshold_period" }
            .single { it.data.optString("phase") == "end" }
        assertEquals("recovered", end.data.optString("end_basis"))
        assertTrue(end.data.optLong("duration_ms", 0) >= 10_000)
        assertTrue(end.data.optInt("sample_count", 0) >= 11)

        /* A second model: the samples stop instead of recovering. */
        val quiet = model()
        quiet.enterForeground()
        advance()
        val quietProcess = collectors.last()
        beginRecording(quiet, quietProcess)
        for (i in 0 until 11) {
            lowRate(quietProcess, 0.20)
            advance(1_000)
        }
        /* Nothing but heartbeats for 18 s: the collector stays alive, the KPI
           stream does not, and the heartbeat tick closes the period where the
           samples stopped instead of stretching it. */
        for (i in 0 until 18) {
            quietProcess.heartbeat(60)
            advance(1_000)
        }
        advance(600)
        val gapEnd = quiet.signaling.value.filter { it.type == "threshold_period" }
            .single { it.data.optString("phase") == "end" }
        assertEquals("sample_gap", gapEnd.data.optString("end_basis"))
    }

    @Test
    fun thresholdPeriodsOnlyRunWhileLogRecordingIsActive() {
        val model = model()
        model.enterForeground()
        advance()
        val process = collectors.single()
        fun lowRate() = process.emit(
            """{"type":"layer_throughput","rat":"NR","layer":"PDCP","dir":"DL","src":"0xB842",""" +
                """"dt_ms":1000,"mbps":0.20}""",
        )

        for (i in 0 until 11) {
            lowRate()
            advance(1_000)
        }
        assertTrue(model.signaling.value.none { it.type == "threshold_period" })

        beginRecording(model, process)
        for (i in 0 until 11) {
            lowRate()
            advance(1_000)
        }
        advance(600)
        assertEquals(1, model.signaling.value.count { it.type == "threshold_period" })
    }

    @Test
    fun measurementCandidateKeepsIdentityAndStaysOutOfTheNeighbourTable() {
        val model = model()
        model.enterForeground()
        advance()
        val process = collectors.single()

        process.emit(
            """{"type":"nr_meas_candidate","rat":"NR","src":"0xB96D","ver":"3.5","candidate":0,""" +
                """"arfcn":633984,"pci":899}""",
        )
        advance(600)

        val candidate = model.signal.value.records.single { it.type == "nr_meas_candidate" }
        assertEquals(633984, candidate.data.optInt("arfcn", -1))
        assertEquals(899, candidate.data.optInt("pci", -1))
        /* Identity only: nothing may pose as a measured neighbour. */
        assertTrue(model.signal.value.records.none { it.type == "nr_meas" })
        assertTrue(model.signal.value.records.none { it.type == "nr_neighbor_sinr" })
    }

    @Test
    fun measurementCandidateWithoutValidIdentityIsDropped() {
        val model = model()
        model.enterForeground()
        advance()
        val process = collectors.single()

        /* arfcn 0 and pci 0x6131 are outside the ranges, as seen in the 38-byte
           form where the same offsets do not hold a PCI. */
        process.emit(
            """{"type":"nr_meas_candidate","rat":"NR","src":"0xB96D","ver":"3.5","candidate":0,""" +
                """"arfcn":0,"pci":24881}""",
        )
        advance(600)
        assertTrue(model.signal.value.records.none { it.type == "nr_meas_candidate" })
    }
}

private class FakeCollectorProcess(initialPackets: Int?, private val ignoreClose: Boolean = false) : Process() {
    var commands = StringBuilder()
        private set
    private var running = true
    private var stdinClosed = false
    private var stdoutClosed = false
    private var waitedForExit = false
    private var failReads = false
    private val queue = ArrayDeque<Byte>()

    private val stdin = object : OutputStream() {
        override fun write(b: Int) {
            check(!stdinClosed)
            commands.append(b.toChar())
        }

        override fun close() {
            stdinClosed = true
            if (!ignoreClose) exit()
        }
    }

    private val stdout = object : InputStream() {
        override fun available(): Int {
            if (failReads) throw IOException("simulated collector read failure")
            return queue.size
        }

        override fun read(): Int {
            check(!stdoutClosed)
            return queue.removeFirstOrNull()?.toInt()?.and(0xff) ?: -1
        }

        override fun close() {
            stdoutClosed = true
        }
    }

    init {
        if (initialPackets != null) heartbeat(initialPackets)
    }

    fun heartbeat(packets: Int) = emit("""{"type":"status","state":"running","pkts":$packets}""")

    fun emit(json: String) {
        for (byte in "$json\n".toByteArray()) queue.addLast(byte)
    }

    fun exit() {
        running = false
    }

    fun failReads() {
        failReads = true
    }

    fun assertReleased() {
        assertFalse(isAlive)
        assertTrue(stdinClosed)
        assertTrue(stdoutClosed)
        assertTrue(waitedForExit)
    }

    override fun isAlive(): Boolean = running
    override fun destroy() {
        if (!ignoreClose) exit()
    }

    override fun destroyForcibly(): Process {
        if (!ignoreClose) exit()
        return this
    }
    override fun getOutputStream(): OutputStream = stdin
    override fun getInputStream(): InputStream = stdout
    override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
    override fun waitFor(): Int = error("Collector shutdown must use a bounded wait")
    override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
        waitedForExit = true
        return !isAlive
    }
    override fun exitValue(): Int = if (isAlive) throw IllegalThreadStateException() else 0
}
