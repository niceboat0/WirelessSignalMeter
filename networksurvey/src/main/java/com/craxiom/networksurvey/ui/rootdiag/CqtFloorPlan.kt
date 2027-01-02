package com.craxiom.networksurvey.ui.rootdiag

import com.craxiom.networksurvey.indoor.INDOOR_ASSUMED_M_PER_PX
import com.craxiom.networksurvey.indoor.IndoorPlanLayer
import com.craxiom.networksurvey.indoor.CqtReader
import com.craxiom.networksurvey.indoor.cqtLayerJson
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import org.json.JSONObject

/**
 * Pixel frame of a blank floor. The canvas itself is unbounded world metres; these pixels only
 * exist so older app versions (which read `x_px/y_px` inside this sheet) can still count and
 * draw marks near the origin. One blank pixel is [INDOOR_ASSUMED_M_PER_PX] metres (50 m sheet).
 */
internal const val CQT_BLANK_WIDTH_PX = 1_000
internal const val CQT_BLANK_HEIGHT_PX = 1_000
/** Compressed bytes kept for a plan. The import path never stores a larger original. */
internal const val CQT_FLOOR_IMAGE_MAX_BYTES = 4 * 1024 * 1024
/** Stop reading a content URI once it passes this, instead of buffering the rest. */
internal const val CQT_FLOOR_IMPORT_MAX_BYTES = 32 * 1024 * 1024
/** Longest edge of a decoded or stored floor plan. Full-resolution photos are sampled down to this. */
internal const val CQT_FLOOR_MAX_EDGE_PX = 2_048
internal const val ACTIVE_CQT_PLAN = "active.cqt-plan"

internal enum class CqtFloorKind { BLANK, IMAGE }

/** Journal schema written by this version: unbounded world metres, marks double-written in pixels. */
internal const val CQT_SCHEMA = 2

/**
 * Base map for one CQT floor.
 * [widthPx] and [heightPx] are the image (or blank sheet) size. Marks live in world metres;
 * their compatibility pixels use the fixed frame `px = m / frameMetersPerPixel`.
 * [layer] is where the image sits in the world (null = at the origin, at the frame scale).
 */
internal data class CqtFloorPlan(
    val kind: CqtFloorKind,
    val widthPx: Int,
    val heightPx: Int,
    val sourceName: String?,
    val floorId: String = "floor-1",
    val floorName: String = "",
    val building: String = "",
    val metersPerPixel: Double? = null,
    val revision: Int = 1,
    val layer: IndoorPlanLayer? = null,
) {
    /** Fixed metres-per-pixel of this floor's compatibility pixel frame. */
    val frameMetersPerPixel: Double get() = metersPerPixel?.takeIf { it.isFinite() && it > 0 } ?: INDOOR_ASSUMED_M_PER_PX

    /** The image placement in use. */
    val planLayer: IndoorPlanLayer get() = layer
        ?: IndoorPlanLayer(metersPerPixel = frameMetersPerPixel, calibrated = metersPerPixel != null)

    /** True when distances on this floor rest on an assumed scale (an image never calibrated). */
    val scaleAssumed: Boolean get() = kind == CqtFloorKind.IMAGE && !planLayer.calibrated

    companion object {
        /** A blank floor is drawn in metres from the start, so it carries the blank sheet's real scale. */
        fun blank() = CqtFloorPlan(CqtFloorKind.BLANK, CQT_BLANK_WIDTH_PX, CQT_BLANK_HEIGHT_PX, null,
            metersPerPixel = INDOOR_ASSUMED_M_PER_PX)
    }
}

internal data class StoredCqtFloor(val plan: CqtFloorPlan, val image: ByteArray?)

/**
 * One manual mark on the floor.
 * [xM] and [yM] are the mark in world metres (NaN from a caller that only knows pixels; the
 * store then derives them). [xPx]/[yPx] are the compatibility pixels in the floor's frame. [gnss] is optional quality metadata and does not replace the tap.
 * [elapsedRealtimeMs] plus [clockId] line the tap up with diagnostic rows from the same recording.
 */
internal data class CqtCanvasPoint(
    val xPx: Double,
    val yPx: Double,
    val canvasWidthPx: Int,
    val canvasHeightPx: Int,
    val elapsedRealtimeMs: Long,
    val wallTimeMs: Long,
    val clockId: String,
    val taskId: String,
    val gnss: RecordedFix?,
    val floorId: String = "floor-1",
    val floorRevision: Int = 1,
    val rsrpDbm: Double? = null,
    val rat: String? = null,
    val rsrqDb: Int? = null,
    val sinrDb: Int? = null,
    val signalSource: String? = null,
    val xM: Double = Double.NaN,
    val yM: Double = Double.NaN,
) {
    /**
     * This mark placed on [plan]'s unbounded world: metres from the caller when it gave them,
     * else from its pixels; pixels re-derived in the floor's fixed frame. Null when the
     * position is not finite or absurdly far (over 1000 km) from the origin.
     */
    fun placedOn(plan: CqtFloorPlan): CqtCanvasPoint? {
        val scale = plan.frameMetersPerPixel
        val worldX = if (xM.isFinite()) xM else xPx * scale
        val worldY = if (yM.isFinite()) yM else yPx * scale
        if (!worldX.isFinite() || !worldY.isFinite() || kotlin.math.abs(worldX) > 1e6 || kotlin.math.abs(worldY) > 1e6) return null
        return copy(xM = worldX, yM = worldY, xPx = worldX / scale, yPx = worldY / scale,
            canvasWidthPx = plan.widthPx, canvasHeightPx = plan.heightPx)
    }

    fun matchesDiagnostic(receivedElapsedMs: Long, receivedClockId: String): Boolean =
        clockId == receivedClockId &&
            kotlin.math.abs(elapsedRealtimeMs - receivedElapsedMs) <= LOCATION_ALIGN_WINDOW_MS
}

internal data class CqtSignalSample(
    val elapsedRealtimeMs: Long,
    val wallTimeMs: Long,
    val rsrpDbm: Double,
    val rat: String? = null,
    val source: String = "diag",
)

internal fun shouldUseAndroidCqtFallback(signalSource: String?): Boolean = signalSource != "diag"


private fun unescapeFloorName(value: String): String = buildString {
    var index = 0
    while (index < value.length) {
        val ch = value[index]
        if (ch == '\\' && index + 1 < value.length) {
            append(when (value[index + 1]) {
                '"' -> '"'
                '\\' -> '\\'
                'n' -> '\n'
                'r' -> '\r'
                't' -> '\t'
                else -> value[index + 1]
            })
            index += 2
        } else {
            append(ch)
            index++
        }
    }
}

/**
 * Power-of-two sample size so a decoded bitmap stays within [maxEdge].
 * Callers must pass this to the decoder. They must not allocate the source dimensions.
 */
internal fun floorPlanSampleSize(width: Int, height: Int, maxEdge: Int = CQT_FLOOR_MAX_EDGE_PX): Int {
    if (width <= 0 || height <= 0 || maxEdge <= 0) return 1
    var sample = 1
    val largest = maxOf(width, height)
    while (largest / sample > maxEdge) {
        val next = sample shl 1
        if (next <= sample) break
        sample = next
    }
    return sample
}

/**
 * Read [input] only while it stays within [maxBytes].
 * A longer stream returns null and is not copied further.
 */
internal fun readAtMost(input: InputStream, maxBytes: Int): ByteArray? {
    if (maxBytes < 0) return null
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(8_192)
    var total = 0
    while (true) {
        val count = input.read(buffer)
        if (count < 0) return out.toByteArray()
        if (count > maxBytes - total) return null
        out.write(buffer, 0, count)
        total += count
    }
}

internal fun floorSourceName(raw: String?): String? {
    val base = raw?.substringAfterLast('/')?.substringAfterLast('\\')?.trim().orEmpty()
    val clean = base.filter { it.code >= 0x20 && it != '"' && it != '\\' }.take(80)
    return clean.ifEmpty { null }
}

/**
 * Floor plan chosen for a task, kept outside the recording directory so it is not exported by itself.
 * The recording sidecar copies the image when a CQT session opens.
 */
internal class CqtFloorPlanLibrary(private val directory: File) {
    fun recall(taskId: String): StoredCqtFloor {
        val meta = readMeta(taskId) ?: return StoredCqtFloor(CqtFloorPlan.blank(), null)
        if (meta.kind != CqtFloorKind.IMAGE) return StoredCqtFloor(meta, null)
        val image = imageFile(taskId)
        if (!image.isFile || image.length() <= 0L || image.length() > CQT_FLOOR_IMAGE_MAX_BYTES) {
            return StoredCqtFloor(CqtFloorPlan.blank(), null)
        }
        val bytes = image.readBytes()
        return StoredCqtFloor(meta, bytes)
    }

    fun saveBlank(taskId: String) {
        require(taskId.isNotBlank())
        metaFile(taskId).delete()
        imageFile(taskId).delete()
    }

    fun saveMetadata(taskId: String, plan: CqtFloorPlan) {
        require(plan.floorId.matches(Regex("[A-Za-z0-9_-]{1,80}")) && plan.revision > 0)
        require(plan.metersPerPixel == null || plan.metersPerPixel.isFinite() && plan.metersPerPixel > 0)
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Unable to store floor metadata")
        com.craxiom.networksurvey.db.atomicDatasetText(metaFile(taskId), plan.toJson().toString())
    }

    fun saveImage(taskId: String, sourceName: String?, widthPx: Int, heightPx: Int, bytes: ByteArray): CqtFloorPlan {
        require(taskId.isNotBlank())
        if (bytes.isEmpty() || bytes.size > CQT_FLOOR_IMAGE_MAX_BYTES) {
            throw IllegalArgumentException("floor plan image")
        }
        if (widthPx !in 1..CQT_FLOOR_MAX_EDGE_PX || heightPx !in 1..CQT_FLOOR_MAX_EDGE_PX) {
            throw IllegalArgumentException("floor plan size")
        }
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Unable to store floor plan")
        val image = imageFile(taskId)
        val meta = metaFile(taskId)
        image.writeBytes(bytes)
        val plan = CqtFloorPlan(CqtFloorKind.IMAGE, widthPx, heightPx, floorSourceName(sourceName))
        try {
            saveMetadata(taskId, plan)
        } catch (error: IOException) {
            image.delete()
            throw error
        }
        return plan
    }

    private fun readMeta(taskId: String): CqtFloorPlan? {
        val file = metaFile(taskId)
        if (!file.isFile) return null
        return runCatching { cqtFloorFromJson(JSONObject(file.readText())) }.getOrNull()
    }

    private fun metaFile(taskId: String) = File(directory, "${sanitizeTaskId(taskId)}.json")
    private fun imageFile(taskId: String) = File(directory, "${sanitizeTaskId(taskId)}.img")
}

/**
 * UI bridge for taps during the open CQT recording.
 * The recording sidecar is the store; this only mirrors the points still on the open segment.
 */
internal object CqtFloorMarks {
    val sessionActive = MutableStateFlow(false)
    val points = MutableStateFlow<List<CqtCanvasPoint>>(emptyList())
    val floor = MutableStateFlow(CqtFloorPlan.blank())
    private var onMark: ((CqtCanvasPoint) -> CqtCanvasPoint?)? = null
    private var onUndo: (() -> Boolean)? = null
    private var onReplaceFloor: ((CqtFloorPlan, ByteArray?) -> Boolean)? = null
    private var onLayer: ((IndoorPlanLayer) -> Boolean)? = null

    @Synchronized fun bind(
        plan: CqtFloorPlan,
        onMark: (CqtCanvasPoint) -> CqtCanvasPoint?,
        onUndo: () -> Boolean,
        onReplaceFloor: (CqtFloorPlan, ByteArray?) -> Boolean,
        onLayer: (IndoorPlanLayer) -> Boolean = { false },
    ) {
        this.onMark = onMark
        this.onUndo = onUndo
        this.onReplaceFloor = onReplaceFloor
        this.onLayer = onLayer
        floor.value = plan
        points.value = emptyList()
        sessionActive.value = true
    }

    @Synchronized fun clear() {
        onMark = null
        onUndo = null
        onReplaceFloor = null
        onLayer = null
        sessionActive.value = false
    }

    /** Drop on-screen dots after the base map changes and the segment is no longer open. */
    fun noteFloorEdited() {
        if (!sessionActive.value) points.value = emptyList()
    }

    @Synchronized fun mark(point: CqtCanvasPoint): Boolean {
        val stored = onMark?.invoke(point) ?: return false
        points.value = points.value + stored
        return true
    }

    @Synchronized fun undo(): Boolean {
        val ok = onUndo?.invoke() == true
        if (ok && points.value.isNotEmpty()) points.value = points.value.dropLast(1)
        return ok
    }

    /**
     * Move, scale, fade, show/hide or lock the plan image of the open floor. The marks stay
     * where they are (they are world metres), so nothing is cleared. Without an open
     * recording this returns true and the caller only saves the library copy.
     */
    @Synchronized fun updateLayer(layer: IndoorPlanLayer): Boolean {
        val callback = onLayer ?: return !sessionActive.value
        val ok = callback(layer)
        if (ok) floor.value = floor.value.copy(layer = layer)
        return ok
    }

    @Synchronized fun replaceFloor(plan: CqtFloorPlan, image: ByteArray?): Boolean {
        val callback = onReplaceFloor ?: return !sessionActive.value
        val ok = callback(plan, image)
        if (ok) { floor.value = plan; points.value = emptyList() }
        return ok
    }
}

internal fun CqtFloorPlan.toJson(): JSONObject = JSONObject().put("kind", if (kind == CqtFloorKind.IMAGE) "image" else "blank")
    .put("width_px", widthPx).put("height_px", heightPx).put("source_name", sourceName ?: JSONObject.NULL)
    .put("floor_id", floorId).put("floor_name", floorName).put("building", building)
    .put("meters_per_pixel", metersPerPixel ?: JSONObject.NULL).put("revision", revision)
    .put("cqt_schema", CQT_SCHEMA).put("unit", "m")
    .also { if (kind == CqtFloorKind.IMAGE) it.put("layer", cqtLayerJson(planLayer)) }

internal fun cqtFloorFromJson(value: JSONObject): CqtFloorPlan {
    val width = value.getInt("width_px"); val height = value.getInt("height_px")
    require(width in 1..CQT_FLOOR_MAX_EDGE_PX && height in 1..CQT_FLOOR_MAX_EDGE_PX)
    return CqtFloorPlan(if (value.optString("kind") == "image") CqtFloorKind.IMAGE else CqtFloorKind.BLANK,
        width, height, value.optString("source_name").takeIf { it.isNotBlank() && it != "null" },
        value.optString("floor_id", "floor-1"), value.optString("floor_name"), value.optString("building"),
        value.optDouble("meters_per_pixel").takeIf { it.isFinite() && it > 0 }, value.optInt("revision", 1))
        .let { plan ->
            // A library copy written before v2 has no layer: it is placed at the frame scale.
            val layer = value.optJSONObject("layer")?.let { com.craxiom.networksurvey.indoor.CqtReader.layer(it, CqtReader.floor(value)) }
            // An old blank sheet had no scale; blanks are metres now.
            if (plan.kind == CqtFloorKind.BLANK && plan.metersPerPixel == null) plan.copy(metersPerPixel = INDOOR_ASSUMED_M_PER_PX, layer = layer)
            else plan.copy(layer = layer)
        }
}

/** Keep a location sidecar only when the air-interface segment itself is kept. */
internal fun shouldRetainLocationSidecar(sessionOpen: Boolean, airBytes: Long): Boolean =
    sessionOpen && airBytes > 0L
