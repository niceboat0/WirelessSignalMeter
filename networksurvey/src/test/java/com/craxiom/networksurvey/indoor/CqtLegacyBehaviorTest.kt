package com.craxiom.networksurvey.indoor

import com.craxiom.networksurvey.indoor.CqtJournalCorpus.T0
import com.craxiom.networksurvey.indoor.CqtJournalCorpus.TASK
import com.craxiom.networksurvey.services.CuTaskExport
import com.craxiom.networksurvey.services.readCqtSamples
import com.craxiom.networksurvey.ui.rootdiag.RecordingLocationSidecar
import com.craxiom.networksurvey.ui.rootdiag.recoverCqtJournal
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.io.path.createTempDirectory

/**
 * Characterization of every CQT journal consumer on the synthetic corpus. The golden text was
 * recorded at origin/main 2dfc6e3 before the CqtReader refactor (with the then-inline CU and
 * replay folds frozen in [LegacyCqtReference]); it now runs against the production code, and
 * the refactor may not change a single line of it.
 *
 * Robolectric is only here for Android's own org.json; nothing else touches the framework.
 * Run with -Dcqt.golden.dump=<file> to print the current output instead of asserting.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = android.app.Application::class)
class CqtLegacyBehaviorTest {

    @Test fun cuAndReplayFoldsMatchTheFrozenPreRefactorCode() {
        for ((name, text) in CqtJournalCorpus.cases) {
            val dir = createTempDirectory("cqt-equal").toFile()
            try {
                val journal = CqtJournalCorpus.write(dir, "t.cqt.jsonl", text)
                for (origin in listOf(null, 1.5 to -2.25)) {
                    val path = "task-data/location/t.cqt.jsonl"
                    val images = mapOf(PLAN_PATH to PNG)
                    val old = runCatching { LegacyCqtReference.cuJournalFrames(journal, path, T0 - 1, origin, images) }
                    val now = runCatching { cuFrames(journal, path, T0 - 1, origin, images) }
                    assertEquals(name, old.getOrNull(), now.getOrNull())
                    assertEquals(name, old.exceptionOrNull()?.javaClass, now.exceptionOrNull()?.javaClass)
                    assertEquals(name, old.exceptionOrNull()?.message, now.exceptionOrNull()?.message)
                }
                val rows = LegacyCqtReference.replayRows(journal, TASK, T0)
                val times = (rows.map { it.first } + listOf(T0 - 1, T0 + 2_250, Long.MAX_VALUE)).distinct()
                for (at in times) {
                    val old = LegacyCqtReference.replayIndoorAt(rows, at)
                    val now = replayAt(rows, at)
                    assertEquals("$name@$at", old?.first?.toString(), now?.first?.toString())
                    assertEquals("$name@$at", old?.second?.map { it.toString() }, now?.second?.map { it.toString() })
                }
            } finally { dir.deleteRecursively() }
        }
    }

    @Test fun everyConsumerMatchesTheGoldenOutput() {
        val actual = report()
        val dump = System.getProperty("cqt.golden.dump")
        if (!dump.isNullOrBlank()) { File(dump).writeText(actual); return }
        // Git on Windows may check out the golden with CRLF; the report is always LF.
        val golden = javaClass.getResource("cqt-legacy-golden.txt")!!.readText()
            .replace("\r\n", "\n")
        assertEquals(golden, actual)
    }

    companion object {
        private const val PLAN_PATH = "task-data/location/active.cqt-plan"
        private val PNG = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47) + ByteArray(130_000) { 7 }

        internal fun report(): String = buildString {
            for ((name, text) in CqtJournalCorpus.cases) {
                append("== ").append(name).append('\n')
                val dir = createTempDirectory("cqt-golden").toFile()
                try { describe(dir, text, this) } finally { dir.deleteRecursively() }
            }
            for ((name, files) in snapshotCases) {
                append("== stats/").append(name).append('\n')
                val dir = createTempDirectory("cqt-golden-snap").toFile()
                try {
                    val written = files.map { (file, content) -> CqtJournalCorpus.write(dir, file, content) }
                    append("stats: ").append(stats(written)).append('\n')
                } finally { dir.deleteRecursively() }
            }
            append("== stats/two-volumes\n")
            val dir = createTempDirectory("cqt-golden-two").toFile()
            try {
                val location = File(dir, "a/location").apply { mkdirs() }
                val a = CqtJournalCorpus.write(location, "t.cqt.jsonl", CqtJournalCorpus.cases.getValue("basic-undo"))
                val b = CqtJournalCorpus.write(location, "t-1.cqt.jsonl", CqtJournalCorpus.cases.getValue("three-floors"))
                val outside = CqtJournalCorpus.write(dir, "x.cqt.jsonl", CqtJournalCorpus.cases.getValue("edges-inclusive"))
                append("stats: ").append(stats(listOf(a, b, outside))).append('\n')
                append("origin: ").append(origin(mapOf(
                    "task-data/location/t.cqt.jsonl" to a, "task-data/location/t-1.cqt.jsonl" to b,
                    "raw/x.cqt.jsonl" to outside,
                ))).append('\n')
            } finally { dir.deleteRecursively() }
        }

        private fun describe(dir: File, text: String, out: StringBuilder) {
            val location = File(dir, "location").apply { mkdirs() }
            val journal = CqtJournalCorpus.write(location, "t.cqt.jsonl", text)
            out.append("stats: ").append(stats(listOf(journal))).append('\n')
            val files = mapOf("task-data/location/t.cqt.jsonl" to journal)
            val origin = origin(files)
            out.append("origin: ").append(origin).append('\n')
            if (!origin.startsWith("ERR")) {
                val parsed = origin.takeUnless { it == "null" }?.split(',')?.let { it[0].toDouble() to it[1].toDouble() }
                val frames = runCatching {
                    cuFrames(journal, "task-data/location/t.cqt.jsonl", T0 - 1, parsed, mapOf(PLAN_PATH to PNG))
                }
                frames.onSuccess { list -> list.forEach { out.append("cu: ").append(it).append('\n') } }
                frames.onFailure { out.append("cu: ERR ").append(it.javaClass.simpleName).append(' ')
                    .append(it.message.orEmpty().take(24)).append('\n') }
            }
            val rows = LegacyCqtReference.replayRows(journal, TASK, T0)
            for (at in listOf(T0 + 2_250, Long.MAX_VALUE)) {
                val replay = replayAt(rows, at)
                out.append("replay@").append(if (at == Long.MAX_VALUE) "end" else (at - T0).toString()).append(": ")
                if (replay == null) out.append("null") else {
                    out.append(replay.first.optString("floor_id")).append(" ")
                    out.append(replay.second.joinToString(" ") { "${it.optDouble("x_px")}/${it.optDouble("y_px")}" })
                }
                out.append('\n')
            }
            val active = File(dir, "active").apply { mkdirs() }
            File(active, RecordingLocationSidecar.ACTIVE_CQT_JOURNAL).writeText(text)
            recoverCqtJournal(active)
            val snapshot = File(active, RecordingLocationSidecar.ACTIVE_CQT)
            out.append("recover: ").append(if (snapshot.isFile) canonical(org.json.JSONObject(snapshot.readText())) else "none").append('\n')
        }

        /**
         * JSON with sorted keys. Key order of org.json output differs between Android releases
         * (and the JVM stand-in), so the golden compares content, not map iteration order.
         */
        private fun canonical(value: Any?): String = when (value) {
            is org.json.JSONObject -> value.keys().asSequence().toList().sorted()
                .joinToString(",", "{", "}") { org.json.JSONObject.quote(it) + ":" + canonical(value.opt(it)) }
            is org.json.JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonical(value.opt(it)) }
            is String -> org.json.JSONObject.quote(value)
            is Number -> org.json.JSONObject.numberToString(value)
            null, org.json.JSONObject.NULL -> "null"
            else -> value.toString()
        }

        private fun stats(files: List<File>) = readCqtSamples(files, TASK).joinToString(" ") { "${it.netType}:${it.rsrp}/${it.rsrq}/${it.sinr}" }
            .ifEmpty { "-" }

        private fun origin(files: Map<String, File>): String = try {
            CuTaskExport.cqtOriginMeters(files, TASK, files.keys.any { it.startsWith("task-data/") })
                ?.let { "${it.first},${it.second}" } ?: "null"
        } catch (error: IllegalStateException) { "ERR ${error.message.orEmpty().take(24)}" }

        /** The frames the production CU branch keeps for one journal, rendered like [CqtFrameText]. */
        internal fun cuFrames(file: File, path: String, start: Long, origin: Pair<Double, Double>?,
                              images: Map<String, ByteArray>): List<String> {
            val frames = linkedMapOf<Long, String>()
            var nextId = 1L
            CuTaskExport.cqtJournalFrames(file, path, start, origin, TASK,
                loadPlan = { images[it] }, ensureActive = {},
                put = { time, kind, payload, _ -> val id = nextId++; frames[id] = decode(time, kind, payload); id },
                delete = { frames.remove(it) })
            return frames.values.toList()
        }

        private fun decode(time: Long, kind: Int, payload: ByteArray): String {
            val buffer = java.nio.ByteBuffer.wrap(payload).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            return when (kind) {
                16 -> {
                    val scale = buffer.float
                    val type = buffer.get().toInt()
                    val name = ByteArray(128).also { buffer.get(it) }.takeWhile { it != 0.toByte() }.toByteArray().toString(Charsets.UTF_8)
                    CqtFrameText.plan(time, scale, type, name, buffer.int, buffer.int, buffer.int)
                }
                20 -> CqtFrameText.chunk(time, payload[0].toInt() and 255, payload[1].toInt(), payload.size - 2)
                1 -> {
                    val x = buffer.float; val y = buffer.float
                    buffer.float; buffer.float; buffer.float
                    CqtFrameText.mark(time, x, y, buffer.short.toInt() and 0xffff)
                }
                else -> "?$kind@$time"
            }
        }

        /** Production replay: origin row picked like the replay index query, then the shared fold. */
        internal fun replayAt(rows: List<Pair<Long, org.json.JSONObject>>, time: Long): Pair<org.json.JSONObject, List<org.json.JSONObject>>? {
            val originIndex = rows.indices.lastOrNull { i ->
                rows[i].first <= time && rows[i].second.optString("type") in setOf("session", "floor_plan")
            } ?: return null
            val floor = rows[originIndex].second.optJSONObject("floor_plan") ?: return null
            val bounds = com.craxiom.networksurvey.services.cqtReplayFloor(floor) ?: return null
            val after = (originIndex + 1 until rows.size).filter { rows[it].first <= time }.map { rows[it].second }
            return floor to com.craxiom.networksurvey.services.cqtReplayMarks(bounds, after)
        }

        private val snapshotCases: Map<String, List<Pair<String, String>>> = linkedMapOf(
            "snapshot-only" to listOf("s.cqt.json" to
                """{"mode":"CQT","task_id":"$TASK","floor_plan":${CqtJournalCorpus.floor("f1")},"points":[{"x_px":1,"y_px":2,"rsrp_dbm":-92,"rat":"LTE"},null,{"x_px":"NaN","y_px":2},{"x_px":3,"y_px":4,"task_id":"other"}]}"""),
            "journal-wins-over-snapshot" to listOf(
                "s.cqt.json" to """{"task_id":"$TASK","points":[{"x_px":1,"y_px":2,"rsrp_dbm":-92}]}""",
                "s.cqt.jsonl" to CqtJournalCorpus.cases.getValue("basic-undo")),
            "journal-fully-undone-still-wins" to listOf(
                "s.cqt.json" to """{"task_id":"$TASK","points":[{"x_px":1,"y_px":2,"rsrp_dbm":-92}]}""",
                "s.cqt.jsonl" to CqtJournalCorpus.cases.getValue("undo-all-then-extra-undo").lines().take(5).joinToString("\n", postfix = "\n")),
            "empty-journal-falls-back" to listOf(
                "s.cqt.json" to """{"task_id":"$TASK","points":[{"x_px":1,"y_px":2,"rsrp_dbm":-92}]}""",
                "s.cqt.jsonl" to ""),
            "foreign-snapshot" to listOf("s.cqt.json" to """{"task_id":"other","points":[{"x_px":1,"y_px":2}]}"""),
            "corrupt-snapshot-keeps-other-pairs" to listOf(
                "a.cqt.json" to """{"task_id":"$TASK","points":[{"x_px":1""",
                "b.cqt.jsonl" to CqtJournalCorpus.cases.getValue("basic-undo")),
        )
    }
}
