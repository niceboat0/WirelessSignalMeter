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
 * Characterization of every CQT journal consumer on the synthetic corpus, recorded at
 * origin/main 2dfc6e3 before the reader refactor. The golden text is the contract: the
 * refactor may not change a single line of it.
 *
 * Robolectric is only here for Android's own org.json; nothing else touches the framework.
 * Run with -Dcqt.golden.dump=<file> to print the current output instead of asserting.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = android.app.Application::class)
class CqtLegacyBehaviorTest {

    @Test fun everyConsumerMatchesTheGoldenOutput() {
        val actual = report()
        val dump = System.getProperty("cqt.golden.dump")
        if (!dump.isNullOrBlank()) { File(dump).writeText(actual); return }
        val golden = javaClass.getResource("cqt-legacy-golden.txt")!!.readText()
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
            out.append("recover: ").append(if (snapshot.isFile) snapshot.readText() else "none").append('\n')
        }

        private fun stats(files: List<File>) = readCqtSamples(files, TASK).joinToString(" ") { "${it.netType}:${it.rsrp}/${it.rsrq}/${it.sinr}" }
            .ifEmpty { "-" }

        private fun origin(files: Map<String, File>): String = try {
            CuTaskExport.cqtOriginMeters(files, TASK, files.keys.any { it.startsWith("task-data/") })
                ?.let { "${it.first},${it.second}" } ?: "null"
        } catch (error: IllegalStateException) { "ERR ${error.message.orEmpty().take(24)}" }

        /** The frames the CU branch keeps for one journal (before the refactor: the frozen copy). */
        private fun cuFrames(file: File, path: String, start: Long, origin: Pair<Double, Double>?,
                             images: Map<String, ByteArray>): List<String> =
            LegacyCqtReference.cuJournalFrames(file, path, start, origin, images)

        /** The replay fold (before the refactor: the frozen copy). */
        private fun replayAt(rows: List<Pair<Long, org.json.JSONObject>>, time: Long) =
            LegacyCqtReference.replayIndoorAt(rows, time)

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
