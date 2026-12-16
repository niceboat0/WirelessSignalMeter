package com.craxiom.networksurvey.services

import android.app.Application
import com.craxiom.networksurvey.ui.rootdiag.OverlayField
import com.craxiom.networksurvey.ui.rootdiag.RootDiagPrefs
import com.craxiom.networksurvey.ui.rootdiag.mapDiagServingStation
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import kotlin.io.path.createTempDirectory

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class)
class TaskReplayControllerTest {
    @Test fun replayRecordUsesNormalizedPlaybackTimestamp() {
        val row = TaskReplayRow(
            id = 7,
            time = 5_000,
            category = "signaling",
            data = JSONObject().put("type", "rrc").put("t", 99).put("msg", "measurementReport"),
        )

        val record = row.toReplayRecord(now = 10_000, clockEnd = 6_000)

        assertEquals(5_000L, record.time)
        assertEquals(5_000L, record.replayTime)
        assertEquals(9_000L, record.receivedAt)
    }

    @Test fun frameKeepsSignalAndMapOnTheSameHistoricalTime() {
        val directory = createTempDirectory("replay-frame").toFile()
        try {
            val diagnostics = File(directory, "diagnostics-test.jsonl").apply {
                writeText(
                    """{"type":"serving","rat":"LTE","pci":100,"arfcn":2452,"rsrp":-95,"rsrq":-10,"sinr":16,"seen_age_ms":0,"meas_age_ms":0,"t":1000}""" + "\n" +
                        """{"type":"rrc","rat":"LTE","msg":"measurementReport","t":1100}""" + "\n" +
                        """{"type":"rrc","rat":"LTE","msg":"rrcConnectionRelease","t":2000}""" + "\n",
                )
            }
            val positions = File(directory, "positions.jsonl").apply {
                writeText(
                    """{"time_ms":1000,"latitude":31.2,"longitude":121.5,"rsrp_dbm":-95}""" + "\n" +
                        """{"time_ms":2000,"latitude":31.3,"longitude":121.6,"rsrp_dbm":-85}""" + "\n",
                )
            }
            val task = JSONObject().put("task_id", "test").put("started_at", 1000)
            TaskDatasetReplay(TaskDatasetSource(directory, mapOf(
                "task-data/diagnostics-test.jsonl" to diagnostics,
                "map_samples.jsonl" to positions,
            ), task)).use { index ->
                val frame = TaskReplayController.frame(index, TaskReplayState(start = 1000, end = 2000),
                    time = 1500, now = 100_000)
                assertEquals(100_000L, frame.signal.replayElapsedMs)
                assertEquals(100, frame.signal.mapDiagServingStation()!!.pci)
                assertEquals(1, index.pageBackward(1500, "signaling").rows.size)
                val forward = index.pageForward(1000, "signaling")
                assertEquals(listOf(1100L, 2000L), forward.rows.map(TaskReplayRow::time))
                assertEquals(31.2, frame.position!!.getDouble("latitude"), 0.0)
                assertEquals(1, frame.route.size)
                assertTrue(frame.route.all { it.timestamp <= frame.time })
                val later = TaskReplayController.frame(index, frame, time = 2000, now = 100_500)
                assertEquals(2, index.pageBackward(2000, "signaling").rows.size)
                assertEquals(2, later.route.size)
                assertEquals(2, later.route.map { it.id }.distinct().size)
            }
        } finally { directory.deleteRecursively() }
    }

    @Test fun replayMapPointAcceptsNestedDtLocationFields() {
        val nested = JSONObject().put("point", JSONObject()
            .put("lat", 31.21).put("lon", 121.51).put("wall_time_ms", 1234)
            .put("rsrp", -92).put("earfcn", 2452))
        val point = nested.toReplayMapPoint(7)
        assertNotNull(point)
        assertEquals(31.21, point!!.latitude, 0.0)
        assertEquals(121.51, point.longitude, 0.0)
        assertEquals(1234L, point.timestamp)
        assertEquals(-92, point.rsrp)
        assertEquals(2452, point.earfcn)
    }

    @Test fun parameterIndexDoesNotCollapseDifferentNeighborCells() {
        val directory = createTempDirectory("replay-neighbors").toFile()
        try {
            val file = File(directory, "diagnostics-test.jsonl").apply {
                writeText((1..3).joinToString("\n", postfix = "\n") {
                    JSONObject().put("type", "lte_meas").put("rat", "LTE").put("src", "B193")
                        .put("pci", it).put("earfcn", 2452).put("rsrp", -90 - it).put("t", 1000 + it).toString()
                })
            }
            TaskDatasetReplay(TaskDatasetSource(directory,
                mapOf("task-data/diagnostics-test.jsonl" to file), JSONObject().put("task_id", "test"))).use {
                assertEquals(setOf(1, 2, 3), it.parametersAt(2000).map { row -> row.data.getInt("pci") }.toSet())
            }
        } finally { directory.deleteRecursively() }
    }

    @Test fun overlayFieldsMigrateOldOptionsAndPersistAnEmptySelection() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = RootDiagPrefs.store(app)
        prefs.edit().clear().putBoolean(RootDiagPrefs.OVERLAY_SHOW_RF, false)
            .putBoolean(RootDiagPrefs.OVERLAY_SHOW_IMS, true).commit()
        assertTrue(OverlayField.Ims in RootDiagPrefs.overlayFields(app))
        assertFalse(OverlayField.Rsrp in RootDiagPrefs.overlayFields(app))
        RootDiagPrefs.setOverlayFields(app, emptySet())
        assertEquals(emptySet<OverlayField>(), RootDiagPrefs.overlayFields(app))
        RootDiagPrefs.setOverlayFields(app, setOf(OverlayField.Rsrq, OverlayField.Arfcn))
        assertEquals(setOf(OverlayField.Rsrq, OverlayField.Arfcn), RootDiagPrefs.overlayFields(app))
        prefs.edit().clear().commit()
    }

    @Test fun nasSessionsRemainVisibleUntilReleaseAndSchedulingUsesLatestWindow() {
        val directory = createTempDirectory("replay-nas-scheduling").toFile()
        try {
            val file = File(directory, "diagnostics-test.jsonl").apply {
                writeText(listOf(
                    """{"type":"nas_pdu","rat":"LTE","ebi":5,"apn":"internet","t":1000}""",
                    """{"type":"serving","rat":"LTE","pci":100,"arfcn":2452,"rsrp":-95,"seen_age_ms":0,"t":39000}""",
                    """{"type":"lte_grants","rat":"LTE","pci":100,"earfcn":2452,"dt_ms":1000,"cc":[{"cc":0,"ul_grants":10,"dl_grants":20}],"t":39000}""",
                    """{"type":"lte_grants","rat":"LTE","pci":100,"earfcn":2452,"dt_ms":1000,"cc":[{"cc":0,"ul_grants":11,"dl_grants":21}],"t":39500}""",
                    """{"type":"nas_release","rat":"LTE","ebi":5,"t":41000}""",
                ).joinToString("\n", postfix = "\n"))
            }
            TaskDatasetReplay(TaskDatasetSource(directory,
                mapOf("task-data/diagnostics-test.jsonl" to file), JSONObject().put("task_id", "test"))).use { index ->
                val before = TaskReplayController.frame(index, TaskReplayState(), time = 40_000, now = 100_000)
                assertEquals("internet", before.signal.records.single { it.type == "nas_pdu" }.data.getString("apn"))
                val grants = before.signal.records.single { it.type == "schedule_sample" }
                assertEquals(21, grants.data.getInt("dl_grants"))
                assertEquals(1, index.parametersAt(40_000).count { it.data.optString("type") == "lte_grants" })
                val after = TaskReplayController.frame(index, before, time = 42_000, now = 102_000)
                assertTrue(after.signal.records.none { it.type == "nas_pdu" })
            }
        } finally { directory.deleteRecursively() }
    }

    @Test fun rejectedBearerIsRemovedAndReplayCacheIsBoundedAndCannotBeMutatedByAPage() {
        val directory = createTempDirectory("replay-cache").toFile()
        try {
            val files = (1..12).associate { number ->
                val file = File(directory, "diagnostics-$number.jsonl").apply {
                    writeText("""{"type":"serving","rat":"LTE","sim":$number,"pci":100,"t":1000}""" + "\n")
                }
                "task-data/${file.name}" to file
            }.toMutableMap()
            val nas = File(directory, "diagnostics-nas.jsonl").apply { writeText(listOf(
                """{"type":"nas_pdu","rat":"LTE","ebi":5,"t":1000}""",
                """{"type":"nas_qos","rat":"LTE","ebi":6,"linked_ebi":5,"t":1100}""",
                """{"type":"nas_reject","rat":"LTE","ebi":5,"reject":"default_bearer","t":2000}""",
            ).joinToString("\n", postfix = "\n")) }
            files["task-data/${nas.name}"] = nas
            TaskDatasetReplay(TaskDatasetSource(directory, files, JSONObject().put("task_id", "test"))).use { index ->
                val rows = index.parametersAt(1500)
                assertEquals(12, rows.size)
                assertTrue(index.openInputCount <= 8)
                rows.first().data.put("pci", 999)
                assertTrue(index.parametersAt(1500).all { it.data.getInt("pci") == 100 })
                val frame = TaskReplayController.frame(index, TaskReplayState(), 2500, 100_000)
                assertTrue(frame.signal.records.none { it.type == "nas_pdu" || it.type == "nas_qos" })
            }
        } finally { directory.deleteRecursively() }
    }

    @Test fun replayCursorReachesEveryMessageAcrossPages() {
        val directory = createTempDirectory("replay-pages").toFile()
        try {
            val signaling = File(directory, "diagnostics-pages.jsonl").apply {
                writeText((1..450).joinToString("\n", postfix = "\n") { number ->
                    JSONObject().put("type", "rrc").put("rat", "LTE").put("msg", "message-$number")
                        .put("t", 1_000).toString()
                })
            }
            TaskDatasetReplay(TaskDatasetSource(directory,
                mapOf("task-data/${signaling.name}" to signaling), JSONObject().put("task_id", "test"))).use { index ->
                val seen = mutableListOf<Long>()
                var time = index.endTime
                var beforeId = Long.MAX_VALUE
                var pages = 0
                var hasMore: Boolean
                do {
                    val page = index.pageBackward(time, "signaling", beforeId, inclusive = pages == 0)
                    seen += page.rows.map(TaskReplayRow::id)
                    val last = page.rows.lastOrNull()
                    if (last != null) {
                        time = last.time
                        beforeId = last.id
                    }
                    pages++
                    hasMore = page.hasMore
                } while (hasMore)

                assertEquals(3, pages)
                assertEquals(450, seen.size)
                assertEquals(450, seen.distinct().size)
            }
        } finally { directory.deleteRecursively() }
    }

    @Test fun eventTimelineCursorMergesTaskAndSignalingEventsAcrossPages() {
        val directory = createTempDirectory("replay-event-pages").toFile()
        try {
            val diagnostics = File(directory, "diagnostics-events.jsonl").apply {
                writeText(buildString {
                    repeat(450) { number ->
                        appendJSONObject(JSONObject().put("type", "process_event").put("rat", "LTE")
                            .put("title_key", "handover_request").put("t", 1_000))
                    }
                    repeat(20) { number ->
                        appendJSONObject(JSONObject().put("type", "rrc").put("rat", "LTE")
                            .put("msg", "unrelated-$number").put("t", 1_000))
                    }
                })
            }
            val events = File(directory, "events.jsonl").apply {
                writeText(buildString {
                    repeat(450) { number ->
                        appendJSONObject(JSONObject().put("id", "task-$number").put("type", "task_event")
                            .put("kind", "handover").put("title", "task-event-$number"))
                    }
                })
            }
            TaskDatasetReplay(TaskDatasetSource(directory, mapOf(
                "task-data/${diagnostics.name}" to diagnostics,
                "events.jsonl" to events,
            ), JSONObject().put("task_id", "test"))).use { index ->
                val seen = mutableListOf<TaskReplayRow>()
                var time = index.endTime
                var beforeId = Long.MAX_VALUE
                var pages = 0
                var hasMore: Boolean
                do {
                    val page = index.pageBackward(time, "events", beforeId, inclusive = pages == 0)
                    seen += page.rows
                    val last = page.rows.lastOrNull()
                    if (last != null) {
                        time = last.time
                        beforeId = last.id
                    }
                    pages++
                    hasMore = page.hasMore
                } while (hasMore)

                assertEquals(5, pages)
                assertEquals(900, seen.size)
                assertEquals(900, seen.map(TaskReplayRow::id).distinct().size)
                assertTrue(seen.all { it.data.optString("type") in setOf("task_event", "process_event") })
            }
        } finally { directory.deleteRecursively() }
    }

    private fun StringBuilder.appendJSONObject(value: JSONObject) {
        append(value).append('\n')
    }
}
