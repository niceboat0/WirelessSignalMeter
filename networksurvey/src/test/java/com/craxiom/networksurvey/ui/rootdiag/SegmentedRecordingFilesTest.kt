package com.craxiom.networksurvey.ui.rootdiag

import android.app.Application
import com.craxiom.networksurvey.db.RecordingVolumePolicy
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.io.path.createTempDirectory

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class)
class SegmentedRecordingFilesTest {
    private fun files(test: (File, DiagRecordingSession) -> Unit) {
        val root = createTempDirectory("recording-volumes-").toFile()
        try { test(root, DiagRecordingSession(root)) } finally { root.deleteRecursively() }
    }

    @Test fun sessionMetadataIncludesTaskInfoWithoutChangingRawQmdlBytes() = files { root, session ->
        val file = session.startSegmented("task-1", DiagLogFormat.Qmdl, "clock",
            taskMetadata = JSONObject().put("name", "CQT 计划").put("location_mode", "CQT"))
        file.writeBytes(byteArrayOf(1, 2, 3))
        val directory = session.activeDirectory
        val owner = JSONObject(File(directory, "session.json").readText())
        assertEquals("CQT 计划", owner.getJSONObject("task_metadata").getString("name"))
        assertEquals("part-000001.qmdl", session.finish()?.name)
        assertArrayEquals(byteArrayOf(1, 2, 3), File(directory, "part-000001.qmdl").readBytes())
    }

    @Test fun defaultPolicyAutoRotatesPartsWithoutCappingTheSession() = files { _, session ->
        session.startSegmented("task", DiagLogFormat.Qmdl, "clock").writeBytes(byteArrayOf(1))
        val directory = session.activeDirectory
        val policy = File(directory, "recording-policy.bin").readBytes()
        val buffer = java.nio.ByteBuffer.wrap(policy).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        assertEquals(RecordingVolumePolicy.DEFAULT_SEGMENT_MIB.toLong() * 1024 * 1024, buffer.long)
        assertEquals(0L, buffer.long)
        val owner = JSONObject(File(directory, "session.json").readText())
        assertTrue(owner.getLong("segment_limit_bytes") > 0)
        session.finish()
    }

    @Test fun multiVolumeSessionKeepsOwnershipAndDoesNotOverwriteAnotherRun() = files { root, session ->
        session.startSegmented("task-1", DiagLogFormat.Dlf, "clock").writeBytes(byteArrayOf(1, 2))
        val firstDirectory = session.activeDirectory
        File(firstDirectory, "part-000002.dlf").writeBytes(byteArrayOf(3, 4))
        File(firstDirectory, "segments.jsonl").writeText(
            """{"file":"part-000001.dlf","bytes":2,"reason":"size","packets":1,"first_sequence":1,"last_sequence":1}""" +
                "\n" + """{"file":"part-000002.dlf","bytes":2,"reason":"stopped","packets":1,"first_sequence":2,"last_sequence":2}""" + "\n",
        )
        assertEquals(4L, session.currentBytes())
        assertEquals("part-000001.dlf", session.finish()?.name)
        val manifest = JSONObject(File(firstDirectory, "manifest.json").readText())
        assertEquals("task-1", manifest.getString("task_id"))
        assertEquals("clock", manifest.getString("clock_id"))
        assertEquals(2, manifest.getJSONArray("segments").length())
        assertEquals("closed", manifest.getJSONArray("segments").getJSONObject(1).getString("state"))
        assertFalse(File(root, "active.session").exists())
        session.startSegmented("task-1", DiagLogFormat.Dlf, "clock").writeBytes(byteArrayOf(5))
        assertNotEquals(firstDirectory, session.activeDirectory)
        session.finish()
        assertEquals(3, session.exportableRecordings().size)
        assertArrayEquals(byteArrayOf(1, 2), File(firstDirectory, "part-000001.dlf").readBytes())
    }

    @Test fun crashRecoveryPreservesAllVolumesAndAContinuousLocationStream() = files { root, session ->
        session.startSegmented("task", DiagLogFormat.Qmdl, "old-clock").writeBytes(byteArrayOf(1))
        val directory = session.activeDirectory
        File(directory, "part-000002.qmdl").writeBytes(byteArrayOf(2, 3))
        File(directory, "part-000003.qmdl").createNewFile()
        File(directory, "segments.jsonl").writeText(
            """{"file":"part-000001.qmdl","bytes":1,"reason":"size"}""" + "\n" +
                """{"file":"part-000002.qmdl","reason":"open"}""" + "\n" + """{"file":"part-""",
        )
        File(directory, RecordingLocationSidecar.ACTIVE_GPX).writeText("<gpx><trk><trkseg>")
        val recovered = DiagRecordingSession(root)
        recovered.recoverLeftoverActive()
        recovered.recoverLeftoverActive()
        assertEquals(2, recovered.recordings().size)
        val manifest = JSONObject(File(directory, "manifest.json").readText())
        assertEquals("interrupted", manifest.getString("outcome"))
        assertEquals("closed", manifest.getJSONArray("segments").getJSONObject(0).getString("state"))
        assertTrue(manifest.getJSONArray("segments").getJSONObject(1).getBoolean("unverified_tail"))
        assertTrue(File(directory, "part-000001.qmdl.gpx").readText().contains("</gpx>"))
        assertEquals(listOf("part-000001.qmdl.gpx"), locationSidecarsFor(root, recovered.recordings()).map { it.name })
        assertEquals("session", manifest.getString("location_scope"))
        assertEquals("part-000001.qmdl.gpx", manifest.getJSONArray("location_files").getString(0))
        assertFalse(File(root, "active.session").exists())
    }

    @Test fun manifestCannotClaimAnIncompleteOrSizeMismatchedVolumeIsComplete() = files { _, session ->
        session.startSegmented("task", DiagLogFormat.Dlf, "clock").writeBytes(byteArrayOf(1))
        val directory = session.activeDirectory
        File(directory, "segments.jsonl").writeText(
            """{"file":"part-000001.dlf","bytes":12,"reason":"stopped"}""" + "\n",
        )
        session.finish("error")
        val manifest = JSONObject(File(directory, "manifest.json").readText())
        assertEquals("error", manifest.getString("outcome"))
        assertTrue(manifest.getJSONArray("segments").getJSONObject(0).getBoolean("unverified_tail"))
    }

    @Test fun exportNamesRemainDistinctAcrossSessionsAndIncludeTheirOwnMetadata() = files { root, session ->
        session.startSegmented("first", DiagLogFormat.Qmdl, "clock").writeBytes(byteArrayOf(1))
        session.finish()
        session.startSegmented("second", DiagLogFormat.Qmdl, "clock").writeBytes(byteArrayOf(2))
        session.finish()
        val air = session.exportableRecordings().filter { SegmentedRecordingFiles.taskId(it) == "first" }
        assertEquals(1, air.size)
        val export = recordingExportPlan(air, SegmentedRecordingFiles.metadata(air), "test")!!
        assertTrue(export.zip)
        assertTrue(export.files.all { it.parentFile == air.single().parentFile })
        assertEquals(export.files.size, export.files.map { it.relativeTo(root).invariantSeparatorsPath }.toSet().size)
        assertTrue(export.files.any { it.name == "manifest.json" })
    }

    @Test fun fileOpenOrAnOptionalMaskAckCannotStartTrafficWithoutWrittenRecords() {
        val open = QmdlState(phase = QmdlPhase.Recording, fileOpen = true, maskDone = true, maskAccepted = 1)
        assertFalse(open.ready)
        assertFalse(open.copy(packets = 1).ready)
        assertFalse(open.copy(persistedBytes = 12).ready)
        val ready = open.copy(packets = 1, persistedBytes = 12, maskRejected = 3)
        assertTrue(ready.ready)
        assertFalse(ready.copy(errorCode = 28).ready)
        assertFalse(ready.copy(phase = QmdlPhase.Stopping).ready)
        assertFalse(ready.copy(fileOpen = false).ready)
    }
}
