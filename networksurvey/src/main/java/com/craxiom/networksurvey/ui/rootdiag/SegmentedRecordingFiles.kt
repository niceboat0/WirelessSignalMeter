package com.craxiom.networksurvey.ui.rootdiag

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/** Immutable ownership plus an append-only helper journal survive a partial finalization. */
internal class SegmentedRecordingFiles private constructor(
    private val root: File,
    val directory: File,
    val id: String,
    val format: DiagLogFormat,
) {
    val activeFile: File get() = File(directory, "part-000001.${format.extension}")
    fun recordings(): List<File> = parts(directory)
    fun bytes(): Long = recordings().sumOf { it.length() }

    fun finish(outcome: String): File? {
        finalizeDirectory(directory, outcome)
        clearMarker(root, id)
        return recordings().firstOrNull()
    }

    companion object {
        private val sessionName = Regex("[0-9a-f]{32}")
        private val partName = Regex("part-([0-9]{6,10})\\.(qmdl|dlf)")
        private const val MARKER = "active.session"
        private const val OWNER = "session.json"
        private const val MANIFEST = "manifest.json"
        private const val JOURNAL = "segments.jsonl"
        const val MIN_FREE_BYTES = 8L * 1024 * 1024

        fun start(root: File, taskId: String, format: DiagLogFormat, clockId: String,
                  policy: com.craxiom.networksurvey.db.RecordingVolumePolicy = com.craxiom.networksurvey.db.RecordingVolumePolicy(),
                  taskMetadata: JSONObject? = null,
                  recordingSim: Int = -1): SegmentedRecordingFiles {
            require(taskId.isNotBlank())
            if (!root.isDirectory && !root.mkdirs()) throw IOException("Unable to create recording directory")
            if (root.usableSpace < MIN_FREE_BYTES) throw IOException("录制空间不足")
            val id = UUID.randomUUID().toString().replace("-", "")
            val directory = File(File(root, "sessions"), id)
            if (!directory.mkdirs()) throw IOException("Unable to create recording session")
            val session = SegmentedRecordingFiles(root, directory, id, format)
            atomicWrite(File(directory, OWNER), JSONObject()
                .put("version", RecordIndexSim.OWNER_VERSION).put("task_id", taskId).put("session_id", id)
                .put("sim_encoding", RecordIndexSim.ENCODING)
                .put("clock_id", clockId).put("format", format.name)
                .put("started_wall_ms", System.currentTimeMillis())
                .put("segment_limit_bytes", policy.bytes).put("segment_duration_ms", policy.durationMs)
                .put("recording_sim", recordingSim)
                .put("record_index", "record-index.bin").put("record_index_stride", 48)
                .put("record_index_encoding", "little-endian: sequence:u64,offset:u64,wall_ms:i64,mono_ms:i64,segment:u32,size:u32,sim:u32(0 untagged,1/2 subscription),reserved:u32")
                .put("task_metadata", taskMetadata ?: JSONObject.NULL).toString())
            FileOutputStream(File(directory, "recording-policy.bin")).use { stream ->
                stream.write(java.nio.ByteBuffer.allocate(16).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    .putLong(policy.bytes).putLong(policy.durationMs).array()); stream.fd.sync()
            }
            FileOutputStream(File(directory, "recording-sim.bin")).use { stream ->
                stream.write(java.nio.ByteBuffer.allocate(4).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    .putInt(recordingSim).array())
                stream.fd.sync()
            }
            if (!session.activeFile.createNewFile()) throw IOException("Unable to create first recording volume")
            atomicWrite(File(root, MARKER), id)
            return session
        }

        fun recordings(root: File): List<File> = directories(root).flatMap(::parts)

        fun metadata(airFiles: List<File>): List<File> =
            airFiles.map { it.parentFile }.distinct().flatMap { directory ->
                if (!File(directory, OWNER).isFile) emptyList()
                else listOf(OWNER, MANIFEST, JOURNAL, "record-index.bin", "recording-policy.bin", "recording-sim.bin")
                    .map { File(directory, it) }.filter { it.isFile }
            }

        fun taskId(airFile: File): String? = runCatching {
            JSONObject(File(airFile.parentFile, OWNER).readText()).getString("task_id")
        }.getOrNull()

        fun recover(root: File) {
            for (directory in directories(root)) {
                if (!File(directory, OWNER).isFile) continue
                if (!File(directory, MANIFEST).isFile || markerId(root) == directory.name) {
                    val air = parts(directory)
                    if (air.isNotEmpty()) archiveActiveLocationSidecars(directory, air.first().name, File::renameTo)
                    else discardActiveLocationSidecars(directory)
                    finalizeDirectory(directory, "interrupted")
                    clearMarker(root, directory.name)
                }
            }
            val id = markerId(root)
            if (id != null && !File(File(root, "sessions"), id).isDirectory)
                throw IOException("Recording session marker has no directory")
        }

        private fun directories(root: File): List<File> {
            val parent = File(root, "sessions")
            return parent.listFiles().orEmpty().filter {
                it.isDirectory && sessionName.matches(it.name) && it.canonicalFile.parentFile == parent.canonicalFile
            }.sortedBy { it.name }
        }

        private fun parts(directory: File): List<File> = directory.listFiles().orEmpty()
            .filter { it.isFile && partName.matches(it.name) && it.length() > 0 }
            .sortedBy { partName.matchEntire(it.name)!!.groupValues[1].toLong() }

        private fun finalizeDirectory(directory: File, outcome: String) {
            val owner = JSONObject(File(directory, OWNER).readText())
            val journal = linkedMapOf<String, JSONObject>()
            val log = File(directory, JOURNAL)
            if (log.isFile) log.bufferedReader().useLines { lines ->
                lines.forEach { line ->
                    val row = runCatching { JSONObject(line) }.getOrNull()
                    val name = row?.optString("file").orEmpty()
                    if (partName.matches(name)) journal[name] = row!!
                }
            }
            val volumes = JSONArray()
            for (part in parts(directory)) {
                val recorded = journal[part.name]
                val closed = recorded?.optString("reason") in setOf("size", "time", "manual", "stopped")
                val complete = closed && recorded?.optLong("bytes", -1) == part.length() && recorded.optInt("rc", 0) == 0
                volumes.put(JSONObject().apply {
                    put("segment", partName.matchEntire(part.name)!!.groupValues[1].toLong())
                    put("file", part.name)
                    put("bytes", part.length())
                    put("state", if (complete) "closed" else "interrupted")
                    put("unverified_tail", !complete)
                    put("gap_before", JSONObject.NULL)
                    if (recorded != null) {
                        for (key in listOf("packets", "first_sequence", "last_sequence", "start_wall_ms",
                            "end_wall_ms", "start_mono_ms", "end_mono_ms", "reason", "rc",
                            "dropped_records", "queue_high_water")) {
                            if (recorded.has(key)) put(key, recorded.get(key))
                        }
                    }
                })
            }
            val anchor = "part-000001.${if (owner.optString("format") == DiagLogFormat.Dlf.name) "dlf" else "qmdl"}"
            val sidecars = listOf(
                RecordingLocationSidecar.ACTIVE_GPX, RecordingLocationSidecar.ACTIVE_CQT, ACTIVE_CQT_PLAN,
                RecordingLocationSidecar.ACTIVE_CQT_JOURNAL,
                "$anchor.gpx", "$anchor.cqt.json", "$anchor.cqt.jsonl", "$anchor.cqt-plan",
            ).filter { File(directory, it).isFile }
            atomicWrite(File(directory, MANIFEST), JSONObject()
                .put("version", owner.optInt("version", 1)).put("task_id", owner.getString("task_id"))
                .put("sim_encoding", if (RecordIndexSim.isLegacy(owner)) "legacy_0based_2untagged" else RecordIndexSim.ENCODING)
                .put("session_id", owner.getString("session_id")).put("clock_id", owner.optString("clock_id"))
                .put("format", owner.getString("format")).put("outcome", outcome)
                .put("recording_sim", owner.optInt("recording_sim", -1))
                .put("started_wall_ms", owner.getLong("started_wall_ms"))
                .put("finalized_wall_ms", System.currentTimeMillis())
                .put("location_scope", "session").put("location_files", JSONArray(sidecars))
                .put("segment_limit_bytes", owner.getLong("segment_limit_bytes"))
                .put("segments", volumes).toString())
        }

        private fun markerId(root: File): String? = File(root, MARKER).takeIf { it.isFile }
            ?.readText()?.takeIf { sessionName.matches(it) }

        private fun clearMarker(root: File, id: String) {
            val file = File(root, MARKER)
            if (markerId(root) == id && !file.delete()) throw IOException("Unable to clear recording session marker")
        }

        private fun atomicWrite(file: File, text: String) {
            val temporary = File(file.parentFile, "${file.name}.tmp")
            FileOutputStream(temporary).use {
                it.write(text.toByteArray(Charsets.UTF_8))
                it.fd.sync()
            }
            Files.move(temporary.toPath(), file.toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }
    }
}
