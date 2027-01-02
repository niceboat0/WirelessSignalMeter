package com.craxiom.networksurvey.ui.rootdiag

import com.craxiom.networksurvey.db.existingTaskForMapTracking
import com.craxiom.networksurvey.db.missionTaskToBind
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import kotlin.io.path.createTempDirectory

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = android.app.Application::class)
class CqtFloorPlanTest {
    @Test fun marksArePlacedOnTheUnboundedWorldAndKeepCompatibilityPixels() {
        val blank = CqtFloorPlan.blank()
        // From metres: pixels follow the fixed frame, even outside the sheet.
        val far = CqtCanvasPoint(0.0, 0.0, 1, 1, 1, 1, "", "t", null, xM = -12.5, yM = 300.0).placedOn(blank)!!
        assertEquals(-250.0, far.xPx, 1e-9)
        assertEquals(6000.0, far.yPx, 1e-9)
        assertEquals(CQT_BLANK_WIDTH_PX, far.canvasWidthPx)
        // From pixels only (an older caller): metres are derived the same way a v1 point is read.
        val old = CqtCanvasPoint(100.0, 40.0, 1000, 1000, 1, 1, "", "t", null).placedOn(blank.copy(metersPerPixel = 0.1))!!
        assertEquals(10.0, old.xM, 1e-9)
        assertEquals(4.0, old.yM, 1e-9)
        assertNull(CqtCanvasPoint(Double.NaN, 0.0, 1, 1, 1, 1, "", "t", null).placedOn(blank))
        assertNull(CqtCanvasPoint(0.0, 0.0, 1, 1, 1, 1, "", "t", null, xM = 2e6, yM = 0.0).placedOn(blank))
        // An image without a scale is drawn at the assumed scale and says so.
        val image = CqtFloorPlan(CqtFloorKind.IMAGE, 640, 480, "a.png")
        assertTrue(image.scaleAssumed)
        assertFalse(blank.scaleAssumed)
        assertFalse(image.copy(metersPerPixel = 0.02).scaleAssumed)
    }

    @Test fun floorJsonWritesV2AndReadsALibraryCopyFromBeforeIt() {
        val image = CqtFloorPlan(CqtFloorKind.IMAGE, 640, 480, "a.png",
            layer = com.craxiom.networksurvey.indoor.IndoorPlanLayer(originXM = 3.0, opacity = 0.4f, locked = true))
        val json = image.toJson()
        assertEquals(2, json.getInt("cqt_schema"))
        val back = cqtFloorFromJson(json)
        assertEquals(3.0, back.planLayer.originXM, 0.0)
        assertEquals(0.4f, back.planLayer.opacity, 1e-6f)
        assertTrue(back.planLayer.locked)
        // A blank sheet saved before v2 had no scale; it is read as metres now.
        val oldBlank = org.json.JSONObject("{\"kind\":\"blank\",\"width_px\":1000,\"height_px\":1000,\"meters_per_pixel\":null}")
        assertEquals(com.craxiom.networksurvey.indoor.INDOOR_ASSUMED_M_PER_PX, cqtFloorFromJson(oldBlank).metersPerPixel!!, 0.0)
    }

    @Test fun indoorStatsRespectFloorUndoAndAvoidSnapshotDuplicates() {
        val root = temp()
        val journal = File(root, "test.cqt.jsonl")
        val snapshot = File(root, "test.cqt.json")
        snapshot.writeText("""{"points":[{"x_px":10,"y_px":20,"rsrp_dbm":-92}]}""")
        journal.writeText("""
            {"type":"session","task_id":"t"}
            {"type":"mark","point":{"x_px":1,"y_px":2,"rat":"LTE","rsrp_dbm":-100}}
            {"type":"floor_plan"}
            {"type":"undo"}
            {"type":"mark","point":{"x_px":1,"y_px":2,"rat":"NR","rsrp_dbm":-70}}
            {"type":"undo"}
            {"type":"mark","point":{"x_px":3,"y_px":4,"rat":"NR","rsrp_dbm":-92,"sinr_db":14}}
            {"type":"mark","task_id":"other","point":{"x_px":1,"y_px":1}}
            {"type":
        """.trimIndent())
        val points = com.craxiom.networksurvey.services.readCqtSamples(listOf(journal, snapshot), "t")
        assertEquals(listOf(-100, -92), points.map { it.rsrp })
        assertEquals(listOf("LTE", "NR"), points.map { it.netType })
        assertEquals(14, points.last().sinr)
        assertEquals(-999, points.first().sinr)
        assertEquals(-92, com.craxiom.networksurvey.services.readCqtSamples(listOf(snapshot), "t").single().rsrp)
    }

    @Test fun blankSheetIsTheDefaultAndAnImportedImageRoundTrips() {
        val library = CqtFloorPlanLibrary(temp())
        assertEquals(CqtFloorKind.BLANK, library.recall("task").plan.kind)
        assertNull(library.recall("task").image)
        val plan = library.saveImage("task", "rooms/floor.png", 30, 40, byteArrayOf(1, 2, 3))
        assertEquals("floor.png", plan.sourceName)
        assertEquals(CqtFloorKind.IMAGE, plan.kind)
        val stored = library.recall("task")
        assertEquals(30, stored.plan.widthPx)
        assertArrayEquals(byteArrayOf(1, 2, 3), stored.image)
        library.saveBlank("task")
        assertEquals(CqtFloorKind.BLANK, library.recall("task").plan.kind)
        assertNull(library.recall("task").image)
    }

    @Test fun sampleSizeKeepsTheDecodedEdgeInsideTheCap() {
        assertEquals(1, floorPlanSampleSize(1000, 800, 2048))
        assertEquals(2, floorPlanSampleSize(4096, 3000, 2048))
        assertEquals(4, floorPlanSampleSize(8000, 6000, 2048))
        assertEquals(16, floorPlanSampleSize(20_000, 10_000, 2048))
        assertEquals(1, floorPlanSampleSize(0, 100, 2048))
        assertTrue(20_000 / floorPlanSampleSize(20_000, 10_000) <= CQT_FLOOR_MAX_EDGE_PX)
    }

    @Test fun readAtMostStopsBeforeBufferingTheRestOfALargeStream() {
        val small = byteArrayOf(1, 2, 3)
        assertTrue(readAtMost(ByteArrayInputStream(small), 4)!!.contentEquals(small))
        assertNull(readAtMost(ByteArrayInputStream(ByteArray(10) { it.toByte() }), 4))
        assertNull(readAtMost(ByteArrayInputStream(byteArrayOf(1)), -1))
    }

    @Test fun imageLimitsAndSourceNameAreChecked() {
        val library = CqtFloorPlanLibrary(temp())
        assertTrue(runCatching { library.saveImage("task", "a.png", 0, 10, byteArrayOf(1)) }.isFailure)
        assertTrue(runCatching { library.saveImage("task", "a.png", 10, 10, ByteArray(0)) }.isFailure)
        assertTrue(runCatching { library.saveImage("task", "a.png", 8_000, 6_000, byteArrayOf(1)) }.isFailure)
        assertEquals("plan.png", floorSourceName("C:\\maps\\plan.png"))
        assertNull(floorSourceName("   "))
        assertEquals(CqtFloorKind.BLANK, CqtFloorPlan.blank().kind)
        assertEquals(CQT_BLANK_WIDTH_PX, CqtFloorPlan.blank().widthPx)
    }

    @Test fun missionAndMapTrackingDoNotInventATask() {
        assertNull(missionTaskToBind(null, "mission", true))
        assertNull(missionTaskToBind("task", "mission", false))
        assertNull(missionTaskToBind("task", " ", true))
        assertEquals("task", missionTaskToBind("task", "mission", true))
        assertNull(existingTaskForMapTracking(null))
        assertNull(existingTaskForMapTracking("  "))
        assertEquals("task", existingTaskForMapTracking(" task "))
        assertFalse(shouldRetainLocationSidecar(sessionOpen = true, airBytes = 0))
        assertFalse(shouldRetainLocationSidecar(sessionOpen = false, airBytes = 20))
        assertTrue(shouldRetainLocationSidecar(sessionOpen = true, airBytes = 20))
    }

    @Test fun liveMarksPublishTheExactPersistedSignalAndUndoImmediately() {
        val floor = CqtFloorPlan.blank().copy(floorId = "second-floor", revision = 3)
        var written: CqtCanvasPoint? = null
        var layerWrites = 0
        CqtFloorMarks.bind(floor, onLayer = { layerWrites++; true }, onMark = {
            it.copy(clockId = "recording-clock", floorId = floor.floorId,
                floorRevision = floor.revision, rsrpDbm = -97.0).also { stored -> written = stored }
        }, onUndo = { true }, onReplaceFloor = { _, _ -> true })
        try {
            val point = CqtCanvasPoint(10.0, 20.0, 1000, 1000, 1234, 5678, "", "task", null)
            assertTrue(CqtFloorMarks.mark(point))
            assertEquals(written, CqtFloorMarks.points.value.single())
            assertEquals(-97.0, CqtFloorMarks.points.value.single().rsrpDbm!!, 0.0)
            assertTrue(CqtFloorMarks.undo())
            assertTrue(CqtFloorMarks.points.value.isEmpty())
            assertTrue(CqtFloorMarks.mark(point))
            // Moving the plan image is not a new floor: the marks stay.
            assertTrue(CqtFloorMarks.updateLayer(com.craxiom.networksurvey.indoor.IndoorPlanLayer(originXM = 4.0)))
            assertEquals(1, layerWrites)
            assertEquals(1, CqtFloorMarks.points.value.size)
            assertEquals(4.0, CqtFloorMarks.floor.value.planLayer.originXM, 0.0)
            assertTrue(CqtFloorMarks.replaceFloor(CqtFloorPlan.blank(), null))
            assertTrue(CqtFloorMarks.points.value.isEmpty())
        } finally { CqtFloorMarks.clear() }
    }

    @Test fun cqtColorsUseTheSameRsrpThresholdsAsTheMapAndMissingIsNeutral() {
        for (rsrp in listOf(-120, -110, -101, -100, -90, -80, -70, -60)) {
            val expected = com.craxiom.networksurvey.util.SignalGrade.hexOf(
                com.craxiom.networksurvey.util.SignalGrade.fromRsrp(rsrp))
            assertEquals(android.graphics.Color.parseColor(expected), com.craxiom.networksurvey.ui.cqtRsrpColor(rsrp.toDouble()))
        }
        assertEquals(0xFF9E9E9E.toInt(), com.craxiom.networksurvey.ui.cqtRsrpColor(null))
        assertEquals(0xFF9E9E9E.toInt(), com.craxiom.networksurvey.ui.cqtRsrpColor(Double.NaN))
        assertEquals(0xFF9E9E9E.toInt(), com.craxiom.networksurvey.ui.cqtRsrpColor(-999.0))
    }

    private fun temp(): File = createTempDirectory("cqt-floor-").toFile().also { it.deleteOnExit() }
}
