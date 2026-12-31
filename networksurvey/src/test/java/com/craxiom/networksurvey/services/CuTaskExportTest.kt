package com.craxiom.networksurvey.services

import android.app.Application
import kotlinx.coroutines.test.runTest
import com.craxiom.networksurvey.ui.rootdiag.RecordIndexSim
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.io.path.createTempDirectory

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class)
class CuTaskExportTest {
    private val start = 1_796_843_200_123L
    private fun le(n: Int) = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)
    private fun task(mode: String = "DT") = JSONObject().put("task_id", "task").put("name", "CU test")
        .put("started_at", start).put("ended_at", start + 5000).put("location_mode", mode)
    private fun record(code: Int = 0xb821) = le(16).putShort(16).putShort(code.toShort())
        .putLong(123456).put(byteArrayOf(0x7e, 0x7d, 3, 4)).array()
    private data class Frame(val kind: Int, val time: Long, val payload: ByteArray)

    // Independent frame reader checks byte boundaries, timestamps and complete EOF traversal.
    private fun frames(bytes: ByteArray): List<Frame> {
        assertTrue(bytes.size >= 228)
        var offset = 228
        return buildList {
            while (offset < bytes.size) {
                assertTrue(bytes.size - offset >= 11)
                val h = ByteBuffer.wrap(bytes, offset, 11).order(ByteOrder.LITTLE_ENDIAN)
                val type = h.get().toInt() and 255
                val seconds = h.int.toLong() and 0xffffffffL
                val micros = h.int
                val size = h.short.toInt() and 65535
                assertTrue(micros in 0..999999)
                assertTrue(bytes.size - offset - 11 >= size)
                add(Frame(type, seconds * 1000 + micros / 1000,
                    bytes.copyOfRange(offset + 11, offset + 11 + size)))
                offset += 11 + size
            }
            assertEquals(bytes.size, offset)
        }
    }

    private fun addRaw(root: File, files: MutableMap<String, File>, dlf: Boolean = false): List<ByteArray> {
        val dir = File(root, "session").apply { mkdirs() }
        val recs = listOf(record(), record(0xb0c0), record(0xb887))
        val values = if (dlf) recs else recs.map(CuTaskExport::frameDlf)
        val part1 = File(dir, "part-000001.${if (dlf) "dlf" else "qmdl"}").apply { writeBytes(values[0] + values[1]) }
        val part2 = File(dir, "part-000002.${if (dlf) "dlf" else "qmdl"}").apply { writeBytes(values[2]) }
        files["raw/session/${part1.name}"] = part1
        files["raw/session/${part2.name}"] = part2
        val index = ByteArrayOutputStream()
        values.forEachIndexed { i, bytes -> index.write(le(48).putLong(i + 1L)
            .putLong(if (i == 1) values[0].size.toLong() else 0L).putLong(start + (i + 1) * 1000)
            .putLong(1000 + i.toLong()).putInt(if (i == 2) 2 else 1).putInt(bytes.size)
            .putInt(if (i == 1) 2 else 1).putInt(0).array()) }
        File(dir, "record-index.bin").apply { writeBytes(index.toByteArray()) }.also { files["raw/session/record-index.bin"] = it }
        return recs.map(CuTaskExport::frameDlf)
    }

    @Test fun headerUsesCompatibilityVendorAndKeepsWsmProductIdentity() {
        val head = CuTaskExport.header(task(), "SM-S9370", "SM8750", false, "LTE/NR", 1, "9", null)
        assertEquals(228, head.size)
        assertEquals(0x72, head[0].toInt())
        assertEquals("DL", head.copyOfRange(1, 5).toString(Charsets.UTF_8).trimEnd('\u0000'))
        assertTrue(head.copyOfRange(5, 13).toString(Charsets.UTF_8).trimEnd('\u0000').startsWith("WSM"))
        assertEquals(1, head[29].toInt())
        assertEquals(0, head[34].toInt())
        assertEquals(1, head[35].toInt())
        assertEquals(1, head[56].toInt())
        assertEquals(1, head[64].toInt())
        assertEquals("SM-S9370", head.copyOfRange(65, 97).toString(Charsets.UTF_8).trimEnd('\u0000'))
        assertTrue(head.copyOfRange(148, 228).all { it == 0.toByte() })
        val time = ByteBuffer.wrap(head, 13, 8).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(start / 1000, time.int.toLong())
        assertEquals(123000, time.int)
    }

    @Test fun primaryDataCardIsOneCuChoiceIncludingUnmarkedRecords() {
        assertEquals(listOf(CuTaskExport.Source(1)), CuTaskExport.sourceChoices(setOf(0, 1), setOf(1)))
        assertEquals(listOf(CuTaskExport.Source(1), CuTaskExport.Source(2)),
            CuTaskExport.sourceChoices(setOf(0, 1, 2), setOf(1, 2)))
        assertEquals(listOf(CuTaskExport.Source(1)),
            CuTaskExport.sourceChoices(setOf(0, 1), emptySet()))
    }

    @Test fun oldDualSubscriptionRecordingsKeepTheRealCardChoice() {
        assertEquals(listOf(CuTaskExport.Source(1), CuTaskExport.Source(2)),
            CuTaskExport.sourceChoices(setOf(0, 1, 2), emptySet()))
        assertEquals(listOf(CuTaskExport.Source(0)), CuTaskExport.sourceChoices(setOf(0), emptySet()))
        assertEquals(listOf(CuTaskExport.Source(2)), CuTaskExport.sourceChoices(setOf(0, 2), emptySet()))
    }

    @Test fun currentPrimaryCuIncludesGlobalFramesWithoutAddingAnotherChoice() = runTest {
        val root = createTempDirectory("cu-primary-with-global").toFile()
        try {
            val files = linkedMapOf<String, File>()
            val originals = addRaw(root, files)
            val dir = File(root, "session")
            val index = File(dir, "record-index.bin")
            val bytes = index.readBytes()
            // The second row is an untagged shared record. It belongs in the
            // primary card's CU but must not become a separate export option.
            ByteBuffer.wrap(bytes, 48 + 40, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(0)
            index.writeBytes(bytes)
            File(dir, "session.json").writeText(JSONObject().put("version", 2)
                .put("sim_encoding", RecordIndexSim.ENCODING).put("recording_sim", 1).toString())
            TaskDatasetSource(root, files, task()).use { source ->
                val output = ByteArrayOutputStream()
                assertEquals(3L, CuTaskExport.write(source, 1, output))
                val raw = frames(output.toByteArray()).filter { it.kind == 3 }
                assertEquals(3, raw.size)
                assertArrayEquals(originals[0], raw[0].payload)
                assertArrayEquals(originals[1], raw[1].payload)
                assertArrayEquals(originals[2], raw[2].payload)
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun exportsTaskInfoAndOnlySelectedSubscriptionAcrossVolumesWithValidCrc() = runTest {
        val root = createTempDirectory("cu-multi").toFile()
        try {
            val files = linkedMapOf<String, File>()
            val originals = addRaw(root, files)
            val output = ByteArrayOutputStream()
            TaskDatasetSource(root, files, task()).use { source ->
                assertEquals(2L, CuTaskExport.write(source, 1, output, "test model", "test modem"))
                val rows = frames(output.toByteArray())
                assertEquals(1, rows.count { it.kind == 19 })
                assertEquals(19, rows.first().kind)
                val info = rows.first().payload.toString(Charsets.UTF_8)
                assertTrue(info.startsWith("<TestInfo>"))
                assertTrue(info.contains("<TestPlanName>CU test</TestPlanName>"))
                val raw = rows.filter { it.kind == 3 }
                assertEquals(2, raw.size)
                assertArrayEquals(originals[0], raw[0].payload)
                assertArrayEquals(originals[2], raw[1].payload)
                raw.forEach { assertArrayEquals(it.payload, CuTaskExport.validateQmdl(it.payload)) }
                assertEquals(rows.map { it.time }.sorted(), rows.map { it.time })
                assertEquals(0x1019, ByteBuffer.wrap(rows.last().payload).order(ByteOrder.LITTLE_ENDIAN).short.toInt())
                assertArrayEquals(originals[0] + originals[1], files.getValue("raw/session/part-000001.qmdl").readBytes())
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun dlfProducesTheSameRawChipFramesAsQmdlAndGpxUsesWgs84() = runTest {
        val root = createTempDirectory("cu-dlf").toFile()
        try {
            val files = linkedMapOf<String, File>()
            val originals = addRaw(root, files, dlf = true)
            files["task-data/location/track.gpx"] = File(root, "track.gpx").apply { writeText(
                """<gpx><trk><trkseg><trkpt lat="31.2" lon="121.5"><ele>12.5</ele><extensions><wall_time_ms>${start + 500}</wall_time_ms><satellite_count>9</satellite_count></extensions></trkpt></trkseg></trk></gpx>""") }
            TaskDatasetSource(root, files, task()).use { source ->
                val out = ByteArrayOutputStream()
                CuTaskExport.write(source, 1, out)
                val rows = frames(out.toByteArray())
                assertArrayEquals(originals[0], rows.first { it.kind == 3 }.payload)
                val gps = ByteBuffer.wrap(rows.single { it.kind == 1 }.payload).order(ByteOrder.LITTLE_ENDIAN)
                assertEquals(121.5f, gps.float, 0.0001f)
                assertEquals(31.2f, gps.float, 0.0001f)
                assertEquals(12.5f, gps.float, 0.0001f)
                gps.position(20)
                assertEquals(9, gps.short.toInt())
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun exportsStandardRateAndLifecycleEventFramesFromExecution() = runTest {
        val root = createTempDirectory("cu-standard").toFile()
        try {
            val files = linkedMapOf<String, File>()
            addRaw(root, files)
            val execution = JSONObject()
                .put("outcome", "Completed")
                .put("plan", JSONObject().put("steps", org.json.JSONArray()
                    .put(JSONObject().put("id", "ftp-dl").put("protocol", "FTP").put("upload", false))
                    .put(JSONObject().put("id", "http-ul").put("protocol", "HTTP").put("upload", true))))
                .put("attempts", org.json.JSONArray()
                    .put(JSONObject().put("step_id", "ftp-dl").put("started_at_ms", start)
                        .put("ended_at_ms", start + 2_000).put("bytes", 1_000_000).put("seconds", 2.0))
                    .put(JSONObject().put("step_id", "http-ul").put("started_at_ms", start + 3_000)
                        .put("ended_at_ms", start + 7_000).put("bytes", 2_000_000).put("seconds", 4.0)))
            files["execution.json"] = File(root, "execution.json").apply { writeText(execution.toString()) }
            files["events.jsonl"] = File(root, "events.jsonl").apply { writeText(listOf(
                JSONObject().put("type", "task_event").put("kind", "speed_start")
                    .put("title", "测速开始").put("detail", "FTP").put("time_ms", start).toString(),
                JSONObject().put("type", "diag_event").put("event_code", "0x2007")
                    .put("detail", "FTP connection").put("time_ms", start + 1_000).toString(),
                JSONObject().put("type", "task_event").put("kind", "test_plan_end")
                    .put("title", "测试计划结束").put("detail", "已完成").put("time_ms", start + 8_000).toString(),
            ).joinToString("\n", postfix = "\n") ) }
            TaskDatasetSource(root, files, task()).use { source ->
                val out = ByteArrayOutputStream()
                CuTaskExport.write(source, 1, out)
                val rows = frames(out.toByteArray())
                val ftp = ByteBuffer.wrap(rows.filter { it.kind == 4 }.also { assertEquals(2, it.size) }.first().payload).order(ByteOrder.LITTLE_ENDIAN)
                assertEquals(500_000, ftp.int)
                assertEquals(4_000_000, ftp.int)
                val http = ByteBuffer.wrap(rows.filter { it.kind == 11 }.also { assertEquals(4, it.size) }.first().payload).order(ByteOrder.LITTLE_ENDIAN)
                assertEquals(500_000, http.int)
                assertEquals(4_000_000, http.int)
                val eventCodes = rows.filter { it.kind == 12 }.map {
                    ByteBuffer.wrap(it.payload).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xffff
                }
                assertEquals(listOf(0x2007), eventCodes)
                assertTrue(rows.filter { it.kind == 12 }.all { it.payload.size == 22 })
                val labels = rows.filter { it.kind == 13 }.map {
                    ByteBuffer.wrap(it.payload).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xffff
                }
                assertTrue(labels.containsAll(listOf(0x100F, 0x1010, 0x100D, 0x100E, 0x101B, 0x1019)))
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun exportsMapSamplesAsSelectedSimGpsWhenNoGpxIsAvailable() = runTest {
        val root = createTempDirectory("cu-map").toFile()
        try {
            val files = linkedMapOf<String, File>()
            addRaw(root, files)
            files["map_samples.jsonl"] = File(root, "map_samples.jsonl").apply { writeText(listOf(
                JSONObject().put("type", "map_sample").put("time_ms", start + 100)
                    .put("latitude", 31.2).put("longitude", 121.5).put("altitude", 12.5)
                    .put("speed_mps", 3.0).put("sim_slot", 0).toString(),
                JSONObject().put("type", "map_sample").put("time_ms", start + 200)
                    .put("latitude", 32.2).put("longitude", 122.5).put("sim_slot", 1).toString(),
            ).joinToString("\n", postfix = "\n") ) }
            TaskDatasetSource(root, files, task()).use { source ->
                val out = ByteArrayOutputStream()
                CuTaskExport.write(source, 1, out)
                val bytes = out.toByteArray()
                val header = bytes.copyOfRange(0, 228)
                val origin = ByteBuffer.wrap(header, 21, 8).order(ByteOrder.LITTLE_ENDIAN)
                assertEquals(121.5f, origin.float, 0.0001f)
                assertEquals(31.2f, origin.float, 0.0001f)
                val gps = frames(bytes).filter { it.kind == 1 }
                assertEquals(1, gps.size)
                val payload = ByteBuffer.wrap(gps.single().payload).order(ByteOrder.LITTLE_ENDIAN)
                assertEquals(121.5f, payload.float, 0.0001f)
                assertEquals(31.2f, payload.float, 0.0001f)
                assertEquals(10.8f, payload.getFloat(16), 0.0001f)
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun throughputUsesMeasuredBytesPerSecondFramesForEachTransferSecond() = runTest {
        val root = createTempDirectory("cu-rate").toFile()
        try {
            val files = linkedMapOf<String, File>()
            addRaw(root, files)
            val plan = JSONObject().put("steps", JSONArray()
                .put(JSONObject().put("id", "down").put("protocol", "HTTP").put("upload", false))
                .put(JSONObject().put("id", "up").put("protocol", "FTP").put("upload", true)))
            val attempts = JSONArray()
                .put(JSONObject().put("step_id", "down").put("started_at_ms", start + 1_000)
                    .put("ended_at_ms", start + 5_000).put("bytes", 4_000).put("seconds", 4.0))
                .put(JSONObject().put("step_id", "up").put("started_at_ms", start + 10_000)
                    .put("ended_at_ms", start + 12_500).put("bytes", 1_250).put("seconds", 2.5))
            files["execution.json"] = File(root, "execution.json")
                .apply { writeText(JSONObject().put("plan", plan).put("attempts", attempts).toString()) }
            TaskDatasetSource(root, files, task().put("ended_at", start + 20_000)).use { source ->
                val out = ByteArrayOutputStream()
                CuTaskExport.write(source, 1, out)
                val rows = frames(out.toByteArray())
                val down = rows.filter { it.kind == 10 }
                val up = rows.filter { it.kind == 5 }
                assertEquals(4, down.size)
                assertEquals(3, up.size)
                down.forEach { frame ->
                    val payload = ByteBuffer.wrap(frame.payload).order(ByteOrder.LITTLE_ENDIAN)
                    assertEquals(1_000L, payload.int.toLong() and 0xffffffffL)
                    assertEquals(8_000L, payload.int.toLong() and 0xffffffffL)
                }
                up.forEach { frame ->
                    val payload = ByteBuffer.wrap(frame.payload).order(ByteOrder.LITTLE_ENDIAN)
                    assertEquals(500L, payload.int.toLong() and 0xffffffffL)
                    assertEquals(4_000L, payload.int.toLong() and 0xffffffffL)
                }
                assertEquals(listOf(2_000L, 3_000L, 4_000L, 5_000L),
                    down.map { it.time - start })
                assertEquals(listOf(11_000L, 12_000L, 12_500L), up.map { it.time - start })
                assertEquals(1, rows.count { it.kind == 19 })
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun cqtUsesRelativeStartCoordinatesAndExportsImageChunksAndMeasuredScale() = runTest {
        val root = createTempDirectory("cu-cqt").toFile()
        try {
            val files = linkedMapOf<String, File>()
            addRaw(root, files)
            val image = ByteArray(65000) { (it % 200).toByte() }.also { it[0] = 0xff.toByte(); it[1] = 0xd8.toByte() }
            files["task-data/location/floor.cqt-plan"] = File(root, "floor.cqt-plan").apply { writeBytes(image) }
            files["task-data/location/track.cqt.jsonl"] = File(root, "track.cqt.jsonl").apply { writeText(listOf(
                """{"type":"session","wall_time_ms":$start,"floor_plan":{"file":"floor.cqt-plan","kind":"image","width_px":1000,"height_px":1000,"meters_per_pixel":0.1}}""",
                """{"type":"mark","point":{"wall_time_ms":${start + 500},"x_px":100,"y_px":200,"rsrp_dbm":-90}}""",
                """{"type":"mark","point":{"wall_time_ms":${start + 550},"x_px":300,"y_px":400}}""",
                """{"type":"mark","point":{"wall_time_ms":${start + 575},"x_px":500,"y_px":600}}""",
                """{"type":"undo","wall_time_ms":${start + 600}}""",
            ).joinToString("\n", postfix = "\n")) }
            TaskDatasetSource(root, files, task("CQT")).use { source ->
                val out = ByteArrayOutputStream()
                CuTaskExport.write(source, 1, out)
                val bytes = out.toByteArray()
                assertEquals(1, bytes[34].toInt())
                val rows = frames(bytes)
                val gps = rows.filter { it.kind == 1 }
                assertEquals(2, gps.size)
                ByteBuffer.wrap(gps[0].payload).order(ByteOrder.LITTLE_ENDIAN).run {
                    assertEquals(0f, float, 0.0f)
                    assertEquals(0f, float, 0.0f)
                }
                ByteBuffer.wrap(gps[1].payload).order(ByteOrder.LITTLE_ENDIAN).run {
                    assertEquals(20f, float, 0.0001f)
                    assertEquals(-20f, float, 0.0001f)
                }
                val chunks = rows.filter { it.kind == 20 }
                assertEquals(listOf(1, 2), chunks.map { it.payload[0].toInt() })
                assertEquals(listOf(1, 0), chunks.map { it.payload[1].toInt() })
                val merged = chunks.fold(byteArrayOf()) { bytes, frame -> bytes + frame.payload.drop(2) }
                assertArrayEquals(image, merged)
                assertEquals(145, rows.single { it.kind == 16 }.payload.size)
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun cqtCuExportRejectsMarksWithoutMeterScale() = runTest {
        val root = createTempDirectory("cu-cqt-no-scale").toFile()
        try {
            val files = linkedMapOf<String, File>()
            addRaw(root, files)
            files["task-data/location/track.cqt.jsonl"] = File(root, "track.cqt.jsonl").apply { writeText(listOf(
                """{"type":"session","wall_time_ms":$start,"floor_plan":{"kind":"image","width_px":1000,"height_px":1000}}""",
                """{"type":"mark","point":{"wall_time_ms":${start + 500},"x_px":100,"y_px":200}}""",
            ).joinToString("\n", postfix = "\n")) }
            TaskDatasetSource(root, files, task("CQT")).use { source ->
                val out = ByteArrayOutputStream()
                val failure = runCatching { CuTaskExport.write(source, 1, out) }.exceptionOrNull()
                assertTrue(failure?.message.orEmpty().contains("米/像素比例尺"))
                assertEquals(0, out.size())
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun cqtOriginUsesEarliestMarkNotArchiveIterationOrder() = runTest {
        val root = createTempDirectory("cu-cqt-order").toFile()
        try {
            val files = linkedMapOf<String, File>()
            addRaw(root, files)
            val floor = "\"floor_plan\":{\"kind\":\"image\",\"width_px\":1000,\"height_px\":1000,\"meters_per_pixel\":0.1}"
            files["task-data/location/later.cqt.jsonl"] = File(root, "later.cqt.jsonl").apply { writeText(listOf(
                """{"type":"session","task_id":"task","wall_time_ms":${start + 200},$floor}""",
                """{"type":"mark","task_id":"task","wall_time_ms":${start + 300},"point":{"wall_time_ms":${start + 300},"x_px":500,"y_px":500}}""",
            ).joinToString("\n", postfix = "\n")) }
            files["task-data/location/earlier.cqt.jsonl"] = File(root, "earlier.cqt.jsonl").apply { writeText(listOf(
                """{"type":"session","task_id":"task","wall_time_ms":${start},$floor}""",
                """{"type":"mark","task_id":"task","wall_time_ms":${start + 100},"point":{"wall_time_ms":${start + 100},"x_px":100,"y_px":200}}""",
            ).joinToString("\n", postfix = "\n")) }
            TaskDatasetSource(root, files, task("CQT")).use { source ->
                val out = ByteArrayOutputStream()
                CuTaskExport.write(source, 1, out)
                val gps = frames(out.toByteArray()).filter { it.kind == 1 }
                assertEquals(2, gps.size)
                ByteBuffer.wrap(gps[0].payload).order(ByteOrder.LITTLE_ENDIAN).run {
                    assertEquals(0f, float, 0.0001f)
                    assertEquals(0f, float, 0.0001f)
                }
                ByteBuffer.wrap(gps[1].payload).order(ByteOrder.LITTLE_ENDIAN).run {
                    assertEquals(40f, float, 0.0001f)
                    assertEquals(-30f, float, 0.0001f)
                }
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun rejectsCorruptQmdlAndOversizedOrTornRecordsWithoutSilentTruncation() {
        val valid = CuTaskExport.frameDlf(record())
        assertThrows(IllegalStateException::class.java) { CuTaskExport.validateQmdl(valid.dropLast(1).toByteArray()) }
        assertThrows(IllegalStateException::class.java) { CuTaskExport.validateQmdl(valid.clone().apply { this[10] = (this[10].toInt() xor 1).toByte() }) }
        assertThrows(IllegalArgumentException::class.java) { CuTaskExport.frame(ByteArrayOutputStream(), 19, start, ByteArray(65536)) }
        assertThrows(IllegalStateException::class.java) { CuTaskExport.frameDlf(ByteArray(15)) }
    }

    @Test fun rejectsIndexAheadOfDiskAndUnlabelledDataIsNeverAssignedToAnotherSim() = runTest {
        val root = createTempDirectory("cu-tail").toFile()
        try {
            val files = linkedMapOf<String, File>()
            addRaw(root, files)
            TaskDatasetSource(root, files, task()).use { source ->
                val empty = ByteArrayOutputStream()
                val missing = runCatching { CuTaskExport.write(source, 0, empty) }
                assertTrue(missing.isFailure)
                assertEquals(0, empty.size())
                files.getValue("raw/session/part-000002.qmdl").writeBytes(byteArrayOf(1))
                val tail = ByteArrayOutputStream()
                assertTrue(runCatching { CuTaskExport.write(source, 1, tail) }.isFailure)
                assertEquals(0, tail.size())
            }
        } finally { root.deleteRecursively() }
    }

    /** Pre-primary-SIM sessions stored 0/1 for SIM1/SIM2 and 2 for untagged. */
    @Test fun legacySessionIndexIsRemappedToSubscriptionNumbers() = runTest {
        val root = createTempDirectory("cu-legacy").toFile()
        try {
            val files = linkedMapOf<String, File>()
            val originals = addRaw(root, files)
            val dir = File(root, "session")
            // Rewrite the index sims as the legacy encoding: rows were 1,2,1 -> 0,1,0.
            val index = File(dir, "record-index.bin")
            val bytes = index.readBytes()
            for (row in 0 until bytes.size / 48) {
                val at = row * 48 + 40
                val sim = ByteBuffer.wrap(bytes, at, 4).order(ByteOrder.LITTLE_ENDIAN).int
                ByteBuffer.wrap(bytes, at, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(sim - 1)
            }
            index.writeBytes(bytes)
            File(dir, "session.json").writeText(JSONObject().put("version", 1).put("task_id", "task").toString())
                .also { files["raw/session/session.json"] = File(dir, "session.json") }
            assertTrue(RecordIndexSim.isLegacy(dir))
            TaskDatasetSource(root, files, task()).use { source ->
                val output = ByteArrayOutputStream()
                assertEquals(2L, CuTaskExport.write(source, 1, output, "test model", "test modem"))
                val raw = frames(output.toByteArray()).filter { it.kind == 3 }
                assertArrayEquals(originals[0], raw[0].payload)
                assertArrayEquals(originals[2], raw[1].payload)
                // The same index with a current session.json is read as-is: no SIM 1 rows (only 0/1 values).
                File(dir, "session.json").writeText(JSONObject().put("version", 2)
                    .put("sim_encoding", RecordIndexSim.ENCODING).put("recording_sim", 1).toString())
                assertFalse(RecordIndexSim.isLegacy(dir))
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun recordIndexSimNormalization() {
        assertEquals(1, RecordIndexSim.normalize(0, legacy = true))
        assertEquals(2, RecordIndexSim.normalize(1, legacy = true))
        assertEquals(0, RecordIndexSim.normalize(2, legacy = true))
        for (sim in 0..2) assertEquals(sim, RecordIndexSim.normalize(sim, legacy = false))
        assertFalse(RecordIndexSim.isLegacy(null as JSONObject?))
        // 97d4571-era sessions already wrote recording_sim with the 1-based encoding.
        assertFalse(RecordIndexSim.isLegacy(JSONObject().put("version", 1).put("recording_sim", -1)))
        assertTrue(RecordIndexSim.isLegacy(JSONObject().put("version", 1)))
    }
}
