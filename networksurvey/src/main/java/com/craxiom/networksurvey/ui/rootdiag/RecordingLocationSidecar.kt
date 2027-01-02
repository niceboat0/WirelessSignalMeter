package com.craxiom.networksurvey.ui.rootdiag

import com.craxiom.networksurvey.model.SurveyLocationMode
import android.os.SystemClock
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.time.Instant
import java.util.Locale
import org.json.JSONObject

/** Hint passed to LocationManager. Android may deliver fixes slower than this. */
internal const val RECORDING_LOCATION_INTERVAL_MS = 1_000L
internal const val RECORDING_LOCATION_MIN_DISTANCE_M = 0f
internal const val LOCATION_ALIGN_WINDOW_MS = 10_000L
internal const val LOCATION_MAX_AGE_MS = 10_000L
internal const val LOCATION_MAX_ACCURACY_M = 100.0

internal data class RecordedFix(
    val latitude: Double,
    val longitude: Double,
    val altitudeM: Double?,
    val accuracyM: Double?,
    val speedMps: Double?,
    val provider: String?,
    val ageMs: Long,
    val wallTimeMs: Long,
    val elapsedRealtimeMs: Long,
    val clockId: String,
    val taskId: String,
    val satelliteCount: Int? = null,
) {
    fun qualified(): Boolean =
        latitude in -90.0..90.0 && longitude in -180.0..180.0 &&
            latitude.isFinite() && longitude.isFinite() &&
            ageMs in 0..LOCATION_MAX_AGE_MS &&
            accuracyM != null && accuracyM >= 0.0 && accuracyM <= LOCATION_MAX_ACCURACY_M

    /**
     * Match a decoded diagnostic row on this process clock.
     * [receivedElapsedMs] is the row's received_elapsed_ms. The corrected wall-clock field `t` is not a key.
     */
    fun matchesDiagnostic(receivedElapsedMs: Long, receivedClockId: String): Boolean =
        clockId == receivedClockId &&
            kotlin.math.abs(elapsedRealtimeMs - receivedElapsedMs) <= LOCATION_ALIGN_WINDOW_MS &&
            qualified()
}

/** GPS, then fused, then network. The stored fix keeps whichever provider actually delivered it. */
internal fun selectRecordingProvider(gpsEnabled: Boolean, fusedEnabled: Boolean, networkEnabled: Boolean): String? =
    when {
        gpsEnabled -> "gps"
        fusedEnabled -> "fused"
        networkEnabled -> "network"
        else -> null
    }

internal fun providerOrder(gpsEnabled: Boolean, fusedEnabled: Boolean, networkEnabled: Boolean): List<String> =
    buildList {
        if (gpsEnabled) add("gps")
        if (fusedEnabled) add("fused")
        if (networkEnabled) add("network")
    }

internal fun selectCachedFix(fixes: List<RecordedFix>): RecordedFix? {
    val qualified = fixes.filter { it.qualified() }
    return providerOrder(gpsEnabled = true, fusedEnabled = true, networkEnabled = true)
        .firstNotNullOfOrNull { provider -> qualified.firstOrNull { it.provider == provider } }
        ?: qualified.firstOrNull()
}

/** A location file exists only for an open recording session whose task already has a DT/CQT choice. */
internal fun shouldOpenLocationSidecar(taskRunning: Boolean, mode: SurveyLocationMode?): Boolean =
    taskRunning && mode != null

/**
 * Remembers a task's DT/CQT choice without a survey_task column.
 * [snapshot] and [restore] stand in for the preference file across process restarts.
 */
internal class SurveyLocationModeMemory {
    private val values = LinkedHashMap<String, String>()

    fun remember(taskId: String, mode: SurveyLocationMode) {
        values[taskId] = mode.name
    }

    fun recall(taskId: String): SurveyLocationMode? = SurveyLocationMode.fromPreference(values[taskId])

    fun snapshot(): Map<String, String> = values.toMap()

    fun restore(saved: Map<String, String>) {
        values.clear()
        values.putAll(saved)
    }
}

internal fun sanitizeTaskId(taskId: String): String =
    taskId.replace(Regex("[^A-Za-z0-9._-]"), "_").ifEmpty { "task" }

/** Drop one location suffix. `task.qmdl.cqt.json` stays `task.qmdl` so the plan file can use that air name. */
internal fun committedStem(fileName: String): String = when {
    fileName.endsWith(".cqt.json") -> fileName.removeSuffix(".cqt.json")
    fileName.endsWith(".cqt-plan") -> fileName.removeSuffix(".cqt-plan")
    fileName.endsWith(".qmdl") -> fileName.removeSuffix(".qmdl")
    fileName.endsWith(".dlf") -> fileName.removeSuffix(".dlf")
    fileName.endsWith(".gpx") -> fileName.removeSuffix(".gpx")
    else -> fileName.substringBeforeLast('.')
}

/**
 * Sidecars that belong to one air-interface file.
 * QMDL and DLF of one task can both use the stem `task`, so each sidecar includes the
 * air file name: `task.qmdl.gpx` versus `task.dlf.cqt.json`.
 * The open segment still uses the active sidecar names.
 */
internal fun locationSidecarNames(airFileName: String): List<String> = when (airFileName) {
    "active.qmdl", "active.dlf" -> listOf(
        RecordingLocationSidecar.ACTIVE_GPX,
        RecordingLocationSidecar.ACTIVE_CQT,
        RecordingLocationSidecar.ACTIVE_CQT_JOURNAL,
        ACTIVE_CQT_PLAN,
    )
    else -> listOf("$airFileName.gpx", "$airFileName.cqt.json",
        "$airFileName.cqt.jsonl", "$airFileName.cqt-plan")
}

internal fun locationSidecarsFor(root: File, airFiles: List<File>): List<File> {
    val active = airFiles.filter { it.name == "active.qmdl" || it.name == "active.dlf" }
    return airFiles.flatMap { air ->
        if (air.name.startsWith("active.") && active.size > 1 && air != active.first()) emptyList()
        else locationSidecarNames(air.name).map { File(air.parentFile ?: root, it) }
    }
        .filter { it.isFile && it.length() > 0L }
        .distinctBy { it.absolutePath }
        .sortedBy { it.name }
}

/**
 * Location file born with [DiagRecordingSession.start] and archived with its finish.
 * DT appends a GPX track. CQT stores floor-plan taps in one JSON file for the whole segment.
 * Another tap does not open a new air-interface file. Map-point dedup is not applied to the GPX track.
 */
internal class RecordingLocationSidecar(
    private var root: File,
    private val rename: (File, File) -> Boolean = File::renameTo,
) {
    private val lock = Any()
    private var mode: SurveyLocationMode? = null
    private var taskId: String? = null
    private var clockId: String? = null
    private var segmentClock: String? = null
    private var writer: BufferedWriter? = null
    private var cqtJournalWriter: BufferedWriter? = null
    private var cqtJournalStream: FileOutputStream? = null
    private var active: File? = null
    private var accepting = false
    private var floor = CqtFloorPlan.blank()
    private var cqtSequence = 0L
    private var floorAsset: String? = null
    private val cqtMarks = mutableListOf<CqtCanvasPoint>()

    fun isAccepting(): Boolean = synchronized(lock) { accepting }

    fun useDirectory(directory: File) = synchronized(lock) {
        check(!accepting && active == null) { "Location sidecar is still open" }
        root = directory
    }

    fun open(
        taskId: String,
        mode: SurveyLocationMode,
        clockId: String,
        floor: CqtFloorPlan = CqtFloorPlan.blank(),
        floorImage: ByteArray? = null,
    ) {
        val id = taskId.trim()
        require(id.isNotEmpty()) { "task id required" }
        require(clockId.isNotEmpty()) { "clock id required" }
        synchronized(lock) {
            check(!accepting && active == null) { "Location sidecar is still open" }
            if (!root.isDirectory && !root.mkdirs()) throw IOException("Unable to create location directory")
            archiveOrphans()
            this.taskId = id
            this.mode = mode
            this.clockId = clockId
            segmentClock = null
            cqtSequence = 0L
            cqtMarks.clear()
            this.floor = if (mode == SurveyLocationMode.CQT) floor else CqtFloorPlan.blank()
            val file = File(root, if (mode == SurveyLocationMode.DT) ACTIVE_GPX else ACTIVE_CQT_JOURNAL)
            if (mode == SurveyLocationMode.DT) {
                val out = file.bufferedWriter(Charsets.UTF_8)
                try {
                    out.write(gpxHeader(id, clockId))
                    out.flush()
                } catch (error: IOException) {
                    out.close()
                    file.delete()
                    throw error
                }
                writer = out
            } else {
                val image = floorImage?.takeIf { floor.kind == CqtFloorKind.IMAGE && it.isNotEmpty() }
                if (floor.kind == CqtFloorKind.IMAGE && image == null) this.floor = CqtFloorPlan.blank()
                writePlan(image)
                val stream = FileOutputStream(file, false)
                val out = stream.bufferedWriter(Charsets.UTF_8)
                try {
                    floorAsset = image?.let { ACTIVE_CQT_PLAN }
                    out.write(cqtSession(id, clockId, this.floor, floorAsset))
                    out.newLine()
                    out.flush()
                    stream.fd.sync()
                } catch (error: IOException) {
                    out.close()
                    file.delete()
                    throw error
                }
                cqtJournalStream = stream
                cqtJournalWriter = out
            }
            active = file
            accepting = true
        }
    }

    fun accept(fix: RecordedFix) {
        synchronized(lock) {
            if (!accepting || mode != SurveyLocationMode.DT || fix.taskId != taskId) return
            if (!fix.latitude.isFinite() || !fix.longitude.isFinite()) return
            if (fix.latitude !in -90.0..90.0 || fix.longitude !in -180.0..180.0) return
            val out = writer ?: return
            if (segmentClock != fix.clockId) {
                if (segmentClock != null) out.write("</trkseg>\n<trkseg>\n")
                segmentClock = fix.clockId
            }
            out.write(trackPoint(fix))
            out.flush()
        }
    }

    /** Append one floor-plan tap. This does not open or split an air-interface file. */
    fun mark(point: CqtCanvasPoint): Boolean = synchronized(lock) {
        val id = taskId ?: return false
        if (!accepting || mode != SurveyLocationMode.CQT || point.taskId != id) return false
        // The canvas is unbounded: any finite world position on the open floor is a mark.
        val placed = point.placedOn(floor) ?: return false
        val stored = placed.copy(gnss = point.gnss?.takeIf { it.taskId == id && it.latitude.isFinite() && it.longitude.isFinite() },
            floorId = floor.floorId, floorRevision = floor.revision)
        appendCqtEvent(JSONObject().put("type", "mark").put("point", JSONObject(cqtPoint(stored))))
        cqtMarks.add(stored)
        true
    }

    fun undo(): Boolean = synchronized(lock) {
        if (!accepting || mode != SurveyLocationMode.CQT || cqtMarks.isEmpty()) return false
        appendCqtEvent(JSONObject().put("type", "undo").put("elapsed_realtime_ms", SystemClock.elapsedRealtime()))
        cqtMarks.removeAt(cqtMarks.lastIndex)
        true
    }

    /**
     * Record a new placement of the plan image (moved, scaled, calibrated, faded, hidden or
     * locked). This is not a new floor: marks stay, and older readers skip the row.
     */
    fun updateLayer(layer: com.craxiom.networksurvey.indoor.IndoorPlanLayer): Boolean = synchronized(lock) {
        if (!accepting || mode != SurveyLocationMode.CQT || floor.kind != CqtFloorKind.IMAGE) return false
        appendCqtEvent(JSONObject().put("type", "layer").put("floor_id", floor.floorId)
            .put("layer", com.craxiom.networksurvey.indoor.cqtLayerJson(layer)))
        floor = floor.copy(layer = layer)
        true
    }

    fun replaceFloor(plan: CqtFloorPlan, image: ByteArray?): Boolean = synchronized(lock) {
        if (!accepting || mode != SurveyLocationMode.CQT) return false
        val next = if (plan.kind == CqtFloorKind.IMAGE && (image == null || image.isEmpty())) CqtFloorPlan.blank() else plan
        val bytes = if (next.kind == CqtFloorKind.IMAGE) image else null
        val oldFloor = floor
        val oldImage = File(root, ACTIVE_CQT_PLAN).takeIf { it.isFile }?.readBytes()
        val asset = bytes?.let { ACTIVE_CQT_PLAN }
        writePlan(bytes)
        try {
            appendCqtEvent(JSONObject().put("type", "floor_plan")
                .put("floor_plan", JSONObject(cqtFloorJson(next, asset))))
            floor = next
            floorAsset = asset
            cqtMarks.clear()
        } catch (error: IOException) {
            runCatching { writePlan(oldImage) }
            floor = oldFloor
            throw error
        }
        true
    }

    fun stopAccepting() {
        synchronized(lock) { accepting = false }
    }

    /** Delete the open sidecar. Used when the air-interface segment is discarded. */
    fun discard() {
        synchronized(lock) {
            accepting = false
            writer?.runCatching { close() }
            writer = null
            cqtJournalWriter?.runCatching { close() }
            cqtJournalWriter = null
            cqtJournalStream = null
            discardActiveLocationSidecars(root)
            active = null
            clearIdentity()
        }
    }

    /**
     * Archive this sidecar beside [airFileName] (`task.qmdl` or `task.dlf`).
     * Without that name the file is still saved, but it is not paired to one format.
     */
    fun finish(airFileName: String? = null): File? = synchronized(lock) {
        val file = active ?: return null
        val id = taskId
        val currentMode = mode
        val currentClock = clockId
        accepting = false
        try {
            if (currentMode == SurveyLocationMode.DT) {
                writer?.apply {
                    write("</trkseg></trk></gpx>\n")
                    flush()
                    close()
                }
                writer = null
            } else if (currentMode == SurveyLocationMode.CQT && id != null && currentClock != null) {
                cqtJournalWriter?.flush()
                cqtJournalStream?.fd?.sync()
                cqtJournalWriter?.close()
                cqtJournalWriter = null
                cqtJournalStream = null
            }
        } catch (error: IOException) {
            writer?.runCatching { close() }
            writer = null
            cqtJournalWriter?.runCatching { close() }
            cqtJournalWriter = null
            cqtJournalStream = null
            active = null
            clearIdentity()
            throw error
        }
        if (!file.exists() || file.length() == 0L) {
            if (file.exists() && !file.delete()) throw IOException("Unable to remove empty location sidecar")
            discardActiveLocationSidecars(root)
            clearIdentity()
            active = null
            return null
        }
        val extension = if (currentMode == SurveyLocationMode.CQT) CQT_EXTENSION else GPX_EXTENSION
        val paired = airFileName?.trim()?.takeIf { it.isNotEmpty() }
        val dest = if (paired == null) uniqueCommitted(id ?: "orphan", extension) else {
            val named = File(root, "$paired.$extension")
            if (named.exists()) {
                active = null
                clearIdentity()
                throw IOException("Location sidecar already exists for $paired")
            }
            named
        }
        if (currentMode == SurveyLocationMode.CQT && id != null && currentClock != null) {
            val stem = committedStem(dest.name)
            val snapshot = File(root, ACTIVE_CQT)
            val plan = File(root, ACTIVE_CQT_PLAN)
            val planName = if (plan.isFile && plan.length() > 0L) "$stem.cqt-plan" else null
            retargetCqtJournalPlan(file, planName)
            writeAtomicText(snapshot, cqtDocument(id, currentClock, floor, planName, cqtMarks))
            if (planName != null && !rename(plan, File(root, planName))) {
                active = null
                clearIdentity()
                throw IOException("Unable to archive floor plan")
            }
            if (!rename(snapshot, dest)) {
                active = null
                clearIdentity()
                throw IOException("Unable to archive CQT snapshot")
            }
            val journalDest = File(root, "$stem.cqt.jsonl")
            if (journalDest.exists() || !rename(file, journalDest)) {
                active = null
                clearIdentity()
                throw IOException("Unable to archive CQT journal")
            }
        } else if (!rename(file, dest)) {
            active = null
            clearIdentity()
            throw IOException("Unable to archive location sidecar")
        }
        active = null
        clearIdentity()
        dest
    }

    private fun planFileName(): String? {
        val plan = File(root, ACTIVE_CQT_PLAN)
        return if (plan.isFile && plan.length() > 0L) ACTIVE_CQT_PLAN else null
    }

    private fun appendCqtEvent(event: JSONObject) {
        val out = cqtJournalWriter ?: throw IOException("CQT journal is not open")
        val stream = cqtJournalStream ?: throw IOException("CQT journal is not open")
        val before = stream.channel.size()
        try {
            out.write(event.put("sequence", ++cqtSequence).put("task_id", taskId).put("clock_id", clockId)
                .put("wall_time_ms", System.currentTimeMillis()).toString())
            out.newLine(); out.flush(); stream.fd.sync()
        } catch (error: IOException) {
            accepting = false
            runCatching { stream.channel.truncate(before); stream.fd.sync() }
            runCatching { out.close() }
            cqtJournalWriter = null; cqtJournalStream = null
            throw error
        }
    }

    private fun writePlan(image: ByteArray?) {
        val plan = File(root, ACTIVE_CQT_PLAN)
        if (image == null) {
            if (plan.exists() && !plan.delete()) throw IOException("Unable to remove floor plan")
        } else {
            val temporary = File(root, "${ACTIVE_CQT_PLAN}.tmp")
            FileOutputStream(temporary).use { stream ->
                stream.write(image)
                stream.fd.sync()
            }
            moveAtomic(temporary, plan)
        }
    }

    private fun clearIdentity() {
        mode = null
        taskId = null
        clockId = null
        segmentClock = null
        floor = CqtFloorPlan.blank()
        cqtMarks.clear()
        cqtSequence = 0
        floorAsset = null
        writer = null
        cqtJournalWriter = null
        cqtJournalStream = null
    }

    private fun archiveOrphans() {
        recoverCqtJournal(root)
        archiveOrphan(ACTIVE_GPX, GPX_EXTENSION, seal = true)
        archiveOrphan(ACTIVE_CQT, CQT_EXTENSION, seal = false)
        archiveOrphan(ACTIVE_CQT_JOURNAL, CQT_JOURNAL_EXTENSION, seal = false)
        archiveOrphan(ACTIVE_CQT_PLAN, "cqt-plan", seal = false)
    }

    private fun archiveOrphan(name: String, extension: String, seal: Boolean) {
        val file = File(root, name)
        if (!file.exists()) return
        if (file.length() == 0L) {
            if (!file.delete()) throw IOException("Unable to remove empty location sidecar")
            return
        }
        if (seal) sealGpx(file)
        val dest = uniqueCommitted("orphan", extension)
        if (!rename(file, dest)) throw IOException("Unable to archive orphan location sidecar")
    }

    private fun uniqueCommitted(taskId: String, extension: String): File {
        var index = 1
        var dest = File(root, committedName(taskId, extension, index))
        while (dest.exists() || dest.name == ACTIVE_GPX || dest.name == ACTIVE_CQT || dest.name == ACTIVE_CQT_PLAN) {
            index++
            dest = File(root, committedName(taskId, extension, index))
        }
        return dest
    }

    private fun committedName(taskId: String, extension: String, index: Int): String {
        val safe = sanitizeTaskId(taskId)
        return if (index == 1) "$safe.$extension" else "$safe-$index.$extension"
    }

    companion object {
        const val ACTIVE_GPX = "active.gpx"
        const val ACTIVE_CQT = "active.cqt.json"
        const val ACTIVE_CQT_JOURNAL = "active.cqt.jsonl"
        private const val GPX_EXTENSION = "gpx"
        private const val CQT_EXTENSION = "cqt.json"
        private const val CQT_JOURNAL_EXTENSION = "cqt.jsonl"
    }
}

private fun moveAtomic(source: File, target: File) {
    try {
        java.nio.file.Files.move(source.toPath(), target.toPath(),
            java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
        java.nio.file.Files.move(source.toPath(), target.toPath(),
            java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    }
}

internal fun discardActiveLocationSidecars(root: File) {
    for (name in listOf(RecordingLocationSidecar.ACTIVE_GPX, RecordingLocationSidecar.ACTIVE_CQT,
        RecordingLocationSidecar.ACTIVE_CQT_JOURNAL, ACTIVE_CQT_PLAN)) {
        val file = File(root, name)
        if (file.exists() && !file.delete()) throw IOException("Unable to remove location sidecar")
    }
}

/**
 * Point `floor_plan.file` at [archivedPlanName].
 * A document with no floor plan is left unchanged. A missing plan becomes `null`, not `active.cqt-plan`.
 */
internal fun retargetFloorPlanFile(document: String, archivedPlanName: String?): String {
    val key = "\"floor_plan\":"
    val start = document.indexOf(key)
    if (start < 0) return document
    val brace = document.indexOf('{', start + key.length)
    if (brace < 0) return document
    val end = endOfJsonObject(document, brace)
    if (end < 0) return document
    val objectText = document.substring(brace, end + 1)
    val fileKey = "\"file\":"
    val fileAt = objectText.indexOf(fileKey)
    if (fileAt < 0) return document
    val valueStart = fileAt + fileKey.length
    val valueEnd = endOfJsonValue(objectText, valueStart)
    if (valueEnd < 0) return document
    val replacement = if (archivedPlanName == null) "null" else jsonString(archivedPlanName)
    val updated = objectText.substring(0, valueStart) + replacement + objectText.substring(valueEnd)
    return document.substring(0, brace) + updated + document.substring(end + 1)
}

/** Update every CQT journal floor-plan reference before the journal is archived. */
private fun retargetCqtJournalPlan(file: File, archivedPlanName: String?) {
    if (!file.isFile) return
    val temporary = File(file.parentFile, "${file.name}.tmp")
    try {
        FileOutputStream(temporary).use { stream ->
            val writer = stream.bufferedWriter(Charsets.UTF_8)
            try {
                file.bufferedReader(Charsets.UTF_8).useLines { lines ->
                    lines.forEach { line ->
                        writer.write(retargetFloorPlanFile(line, archivedPlanName))
                        writer.newLine()
                    }
                }
                writer.flush()
                stream.fd.sync()
            } finally {
                writer.close()
            }
        }
        moveAtomic(temporary, file)
    } catch (error: IOException) {
        temporary.delete()
        throw error
    }
}

/** Move leftover sidecars onto [airFileName], for example `task.dlf.gpx` beside `task.dlf`. */
internal fun archiveActiveLocationSidecars(root: File, airFileName: String, rename: (File, File) -> Boolean) {
    moveActiveSidecar(root, RecordingLocationSidecar.ACTIVE_GPX, "$airFileName.gpx", seal = true, rename)
    val jsonName = "$airFileName.cqt.json"
    val journalName = "$airFileName.cqt.jsonl"
    val planName = "$airFileName.cqt-plan"
    moveActiveSidecar(root, RecordingLocationSidecar.ACTIVE_CQT, jsonName, seal = false, rename)
    moveActiveSidecar(root, RecordingLocationSidecar.ACTIVE_CQT_JOURNAL, journalName, seal = false, rename)
    moveActiveSidecar(root, ACTIVE_CQT_PLAN, planName, seal = false, rename)
    val json = File(root, jsonName)
    if (!json.isFile || json.length() == 0L) return
    val plan = File(root, planName)
    val target = if (plan.isFile && plan.length() > 0L) plan.name else null
    val updated = retargetFloorPlanFile(json.readText(Charsets.UTF_8), target)
    if (updated != json.readText(Charsets.UTF_8)) json.writeText(updated, Charsets.UTF_8)
}

private fun endOfJsonObject(text: String, openBrace: Int): Int {
    var depth = 0
    var inString = false
    var index = openBrace
    while (index < text.length) {
        val ch = text[index]
        if (inString) {
            if (ch == '\\') {
                index += 2
                continue
            }
            if (ch == '"') inString = false
            index++
            continue
        }
        when (ch) {
            '"' -> inString = true
            '{' -> depth++
            '}' -> {
                depth--
                if (depth == 0) return index
            }
        }
        index++
    }
    return -1
}

private fun endOfJsonValue(text: String, start: Int): Int {
    var index = start
    while (index < text.length && text[index].isWhitespace()) index++
    if (index >= text.length) return -1
    if (text.startsWith("null", index)) return index + 4
    if (text[index] != '"') return -1
    index++
    while (index < text.length) {
        if (text[index] == '\\') {
            index += 2
            continue
        }
        if (text[index] == '"') return index + 1
        index++
    }
    return -1
}

/** Latest air file for [taskId] that does not already have its own sidecar. */
internal fun airFileNeedingSidecar(root: File, taskId: String): String? {
    val safe = sanitizeTaskId(taskId)
    return root.listFiles().orEmpty().mapNotNull { file ->
        if (!file.isFile || file.length() == 0L || file.name.startsWith("active.")) return@mapNotNull null
        if (!file.name.endsWith(".qmdl") && !file.name.endsWith(".dlf")) return@mapNotNull null
        val stem = committedStem(file.name)
        if (stem != safe && !stem.startsWith("$safe-")) return@mapNotNull null
        val index = if (stem == safe) 1 else stem.removePrefix("$safe-").toIntOrNull() ?: return@mapNotNull null
        val owned = locationSidecarNames(file.name).any { File(root, it).isFile }
        if (owned) return@mapNotNull null
        index to file.name
    }.maxByOrNull { it.first }?.second
}

private fun moveActiveSidecar(
    root: File,
    activeName: String,
    destName: String,
    seal: Boolean,
    rename: (File, File) -> Boolean,
) {
    val file = File(root, activeName)
    if (!file.exists()) return
    if (file.length() == 0L) {
        if (!file.delete()) throw IOException("Unable to remove empty location sidecar")
        return
    }
    if (seal) sealGpx(file)
    val dest = File(root, destName)
    if (dest.exists()) throw IOException("Location sidecar already exists")
    if (!rename(file, dest)) throw IOException("Unable to archive location sidecar")
}

private fun sealGpx(file: File) {
    val text = file.readText(Charsets.UTF_8)
    if (text.contains("</gpx>")) return
    file.appendText("</trkseg></trk></gpx>\n", Charsets.UTF_8)
}

private fun gpxHeader(taskId: String, clockId: String): String = """
<?xml version="1.0" encoding="UTF-8"?>
<gpx version="1.1" creator="WirelessSignalMeter" xmlns="http://www.topografix.com/GPX/1/1">
<metadata><extensions><mode>DT</mode><task_id>${xmlEscape(taskId)}</task_id><clock_id>${xmlEscape(clockId)}</clock_id></extensions></metadata>
<trk>
<trkseg>
""".trimStart()

private fun trackPoint(fix: RecordedFix): String {
    val time = runCatching { Instant.ofEpochMilli(fix.wallTimeMs).toString() }.getOrElse { Instant.EPOCH.toString() }
    val ele = fix.altitudeM?.takeIf { it.isFinite() }?.let { "<ele>${jsonNumber(it)}</ele>" }.orEmpty()
    return buildString {
        append("<trkpt lat=\"").append(jsonNumber(fix.latitude))
        append("\" lon=\"").append(jsonNumber(fix.longitude)).append("\">")
        append(ele)
        append("<time>").append(time).append("</time><extensions>")
        fix.accuracyM?.takeIf { it.isFinite() }?.let { append("<accuracy_m>").append(jsonNumber(it)).append("</accuracy_m>") }
        fix.speedMps?.takeIf { it.isFinite() }?.let { append("<speed_mps>").append(jsonNumber(it)).append("</speed_mps>") }
        fix.satelliteCount?.takeIf { it in 0..65535 }?.let { append("<satellite_count>").append(it).append("</satellite_count>") }
        fix.provider?.let { append("<provider>").append(xmlEscape(it)).append("</provider>") }
        append("<age_ms>").append(fix.ageMs).append("</age_ms>")
        append("<wall_time_ms>").append(fix.wallTimeMs).append("</wall_time_ms>")
        append("<elapsed_realtime_ms>").append(fix.elapsedRealtimeMs).append("</elapsed_realtime_ms>")
        append("<clock_id>").append(xmlEscape(fix.clockId)).append("</clock_id>")
        append("<task_id>").append(xmlEscape(fix.taskId)).append("</task_id>")
        append("</extensions></trkpt>\n")
    }
}

private fun cqtFloorJson(floor: CqtFloorPlan, planFileName: String?): String = floor.toJson()
    .put("file", planFileName ?: JSONObject.NULL).toString()

private fun cqtSession(taskId: String, clockId: String, floor: CqtFloorPlan, image: String?): String =
    JSONObject().put("type", "session").put("mode", "CQT").put("task_id", taskId)
        .put("clock_id", clockId).put("wall_time_ms", System.currentTimeMillis())
        .put("floor_plan", JSONObject(cqtFloorJson(floor, image))).toString()

private fun cqtDocument(
    taskId: String,
    clockId: String,
    floor: CqtFloorPlan,
    planFileName: String?,
    points: List<CqtCanvasPoint>,
): String {
    val floorJson = cqtFloorJson(floor, planFileName)
    return "{\"mode\":\"CQT\",\"task_id\":${jsonString(taskId)},\"clock_id\":${jsonString(clockId)}," +
        "\"floor_plan\":$floorJson,\"points\":[${points.joinToString(",") { cqtPoint(it) }}]}\n"
}

private fun writeAtomicText(file: File, text: String) {
    val temporary = File(file.parentFile, "${file.name}.tmp")
    FileOutputStream(temporary).use { stream ->
        stream.write(text.toByteArray(Charsets.UTF_8))
        stream.fd.sync()
    }
    try {
        java.nio.file.Files.move(temporary.toPath(), file.toPath(),
            java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
        java.nio.file.Files.move(temporary.toPath(), file.toPath(),
            java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    }
}

private fun cqtPoint(point: CqtCanvasPoint): String = buildString {
    append("{\"x_px\":").append(jsonNumber(point.xPx))
    append(",\"y_px\":").append(jsonNumber(point.yPx))
    append(",\"canvas_width_px\":").append(point.canvasWidthPx)
    append(",\"canvas_height_px\":").append(point.canvasHeightPx)
    append(",\"elapsed_realtime_ms\":").append(point.elapsedRealtimeMs)
    append(",\"wall_time_ms\":").append(point.wallTimeMs)
    append(",\"clock_id\":").append(jsonString(point.clockId))
    append(",\"task_id\":").append(jsonString(point.taskId))
    append(",\"floor_id\":").append(jsonString(point.floorId))
    append(",\"floor_revision\":").append(point.floorRevision)
    append(",\"rsrp_dbm\":").append(point.rsrpDbm?.takeIf { it in -160.0..-20.0 }?.let(::jsonNumber) ?: "null")
    append(",\"rat\":").append(point.rat?.let(::jsonString) ?: "null")
    append(",\"rsrq_db\":").append(point.rsrqDb ?: "null")
    append(",\"sinr_db\":").append(point.sinrDb ?: "null")
    append(",\"signal_source\":").append(point.signalSource?.let(::jsonString) ?: "null")
    append(",\"gnss\":").append(gnssJson(point.gnss))
    if (point.xM.isFinite() && point.yM.isFinite()) {
        append(",\"x_m\":").append(jsonNumber(point.xM))
        append(",\"y_m\":").append(jsonNumber(point.yM))
    }
    append("}")
}

/** Rebuild a compatibility snapshot from committed journal lines, ignoring only a torn final line. */
internal fun recoverCqtJournal(root: File) {
    val journal = File(root, RecordingLocationSidecar.ACTIVE_CQT_JOURNAL)
    if (!journal.isFile) return
    val read = com.craxiom.networksurvey.indoor.CqtReader.read(journal)
    val owner = read.session ?: return
    val current = read.current
    writeAtomicText(File(root, RecordingLocationSidecar.ACTIVE_CQT), JSONObject()
        .put("mode", "CQT").put("task_id", owner.row.optString("task_id"))
        .put("clock_id", owner.row.optString("clock_id")).put("floor_plan", current?.floor?.toJson() ?: JSONObject.NULL)
        .put("points", org.json.JSONArray(current?.marks.orEmpty().map { it.toJson() })).put("recovered", true).toString())
}

private fun gnssJson(fix: RecordedFix?): String {
    if (fix == null) return "null"
    fun num(value: Double?) = if (value == null || !value.isFinite()) "null" else jsonNumber(value)
    return buildString {
        append("{\"latitude\":").append(num(fix.latitude))
        append(",\"longitude\":").append(num(fix.longitude))
        append(",\"accuracy_m\":").append(num(fix.accuracyM))
        append(",\"satellite_count\":").append(fix.satelliteCount?.takeIf { it in 0..65535 } ?: "null")
        append(",\"age_ms\":").append(fix.ageMs)
        append(",\"provider\":").append(if (fix.provider == null) "null" else jsonString(fix.provider))
        append(",\"elapsed_realtime_ms\":").append(fix.elapsedRealtimeMs)
        append(",\"clock_id\":").append(jsonString(fix.clockId))
        append(",\"coarse\":").append(if (fix.qualified()) "false" else "true")
        append("}")
    }
}

internal fun xmlEscape(value: String): String = buildString {
    for (ch in value) when (ch) {
        '&' -> append("&amp;")
        '<' -> append("&lt;")
        '>' -> append("&gt;")
        '"' -> append("&quot;")
        '\'' -> append("&apos;")
        else -> if (ch.code >= 0x20) append(ch)
    }
}

internal fun jsonString(value: String): String = buildString {
    append('"')
    for (ch in value) when (ch) {
        '"' -> append("\\\"")
        '\\' -> append("\\\\")
        '\n' -> append("\\n")
        '\r' -> append("\\r")
        '\t' -> append("\\t")
        else -> if (ch.code < 0x20) append("\\u%04x".format(Locale.US, ch.code)) else append(ch)
    }
    append('"')
}

internal fun jsonNumber(value: Double): String {
    if (!value.isFinite()) return "null"
    return String.format(Locale.US, "%.8f", value).trimEnd('0').trimEnd('.').ifEmpty { "0" }
}
