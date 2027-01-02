package com.craxiom.networksurvey.indoor

import com.craxiom.networksurvey.indoor.CqtJournalCorpus.T0
import com.craxiom.networksurvey.indoor.CqtJournalCorpus.floor
import com.craxiom.networksurvey.indoor.CqtJournalCorpus.mark
import com.craxiom.networksurvey.indoor.CqtJournalCorpus.session
import com.craxiom.networksurvey.indoor.CqtJournalCorpus.undo
import com.craxiom.networksurvey.services.cqtReplayMarks
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * v1 journals (pixels inside the sheet) and v2 journals (unbounded metres, pixels
 * double-written) read through the same reader. Robolectric only supplies Android's org.json.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = android.app.Application::class)
class CqtV2CompatTest {
    private fun v2Floor(id: String = "f1", scale: Double? = 0.05, layer: String? = null): String {
        val base = floor(id, scale = scale, file = if (layer != null) "plan.jpg" else null)
        return base.dropLast(1) + ",\"cqt_schema\":2,\"unit\":\"m\"" + (layer?.let { ",\"layer\":$it" } ?: "") + "}"
    }

    private fun v2Mark(xM: Double, yM: Double, time: Long, scale: Double = 0.05): String =
        mark(xM / scale, yM / scale, time).replace("\"x_px\":", "\"x_m\":$xM,\"y_m\":$yM,\"x_px\":")

    private fun fold(vararg rows: String, accept: (CqtFloorRef?, CqtMarkPoint) -> Boolean = { f, p -> f == null || f.contains(p) }) =
        CqtReader.fold(rows.mapNotNull { CqtReader.parseLine(it) }.asSequence(), accept)

    @Test fun v1PointsMapToMetresWithTheFloorScaleOrTheAssumedOne() {
        val scaled = fold(session(floor("f1", scale = 0.1)), mark(100.0, 250.0, T0 + 1))
        val f = scaled.current!!.floor!!
        assertEquals(1, f.schema)
        assertFalse(f.scaleAssumed)
        assertEquals(10.0, f.worldX(scaled.marks.single()), 1e-9)
        assertEquals(25.0, f.worldY(scaled.marks.single()), 1e-9)

        val unscaled = fold(session(floor("f1", scale = null)), mark(100.0, 250.0, T0 + 1))
        val u = unscaled.current!!.floor!!
        assertTrue(u.scaleAssumed)
        assertEquals(100 * INDOOR_ASSUMED_M_PER_PX, u.worldX(unscaled.marks.single()), 1e-9)
        // v1 keeps its bounds check: an off-sheet v1 mark is still dropped.
        assertEquals(0, fold(session(floor("f1")), mark(-5.0, 10.0, T0 + 1)).marks.size)
        // v1 image floor: the plan sits at the origin at the frame scale.
        val img = CqtReader.floor(JSONObject(floor("f1", scale = 0.02, file = "p.jpg")))
        assertEquals(IndoorPlanLayer(metersPerPixel = 0.02, calibrated = true), img.layer)
    }

    @Test fun v2FloorsAreUnboundedAndPreferTheWrittenMetres() {
        val journal = fold(session(v2Floor()), v2Mark(-40.0, 75.5, T0 + 1), v2Mark(3.0, 4.0, T0 + 2))
        val f = journal.current!!.floor!!
        assertEquals(2, f.schema)
        assertEquals(2, journal.marks.size) // -40 m is left of the sheet but kept
        assertEquals(-40.0, f.worldX(journal.marks[0]), 1e-9)
        assertEquals(75.5, f.worldY(journal.marks[0]), 1e-9)
        // The double-written pixels agree with the metres (what an older app would read).
        assertEquals(-800.0, journal.marks[0].xPx, 1e-9)
        assertFalse(f.contains(CqtReader.point(JSONObject("{\"x_px\":\"NaN\",\"y_px\":1}"))))
    }

    @Test fun layerRowsMoveTheImageButNeverStartAFloorOrTouchUndo() {
        val layer = """{"type":"layer","task_id":"task-1","layer":{"origin_x_m":5,"origin_y_m":-2,"m_per_px":0.04,"calibrated":true,"opacity":0.5,"visible":false,"locked":true}}"""
        val journal = fold(session(v2Floor(layer = """{"origin_x_m":0,"origin_y_m":0}""")),
            v2Mark(1.0, 1.0, T0 + 1), layer, v2Mark(2.0, 2.0, T0 + 2), undo(T0 + 3))
        assertEquals(1, journal.floors.size)
        assertEquals(1, journal.marks.size)
        assertEquals(1.0, journal.current!!.floor!!.worldX(journal.marks.single()), 1e-9)
        val event = CqtReader.parseLine(layer) as CqtEvent.Layer
        val parsed = CqtReader.layer(event.layer!!.toJson(), journal.current!!.floor)
        assertEquals(IndoorPlanLayer(5.0, -2.0, 0.04, calibrated = true, opacity = 0.5f, visible = false, locked = true), parsed)
        // Missing fields fall back to the floor; JSON round-trips.
        assertEquals(parsed, CqtReader.layer(cqtLayerJson(parsed), null))
        val sparse = CqtReader.layer(JSONObject("{}"), CqtReader.floor(JSONObject(v2Floor(scale = null))))
        assertEquals(INDOOR_ASSUMED_M_PER_PX, sparse.metersPerPixel, 0.0)
        assertFalse(sparse.calibrated)
        assertTrue(sparse.visible)
    }

    @Test fun replayKeepsV2MarksOutsideTheSheetAndStillDropsV1Ones() {
        val v2 = CqtReader.floor(JSONObject(v2Floor()))
        val rows = listOf(JSONObject(v2Mark(-10.0, 0.0, T0 + 1)), JSONObject(v2Mark(1.0, 1.0, T0 + 2)),
            JSONObject("{\"type\":\"layer\",\"layer\":{}}"), JSONObject(undo(T0 + 3)))
        assertEquals(1, cqtReplayMarks(v2, rows).size)
        assertEquals(-10.0, cqtReplayMarks(v2, rows).single().getDouble("x_m"), 0.0)
        val v1 = CqtReader.floor(JSONObject(floor("f1")))
        assertEquals(0, cqtReplayMarks(v1, listOf(JSONObject(mark(-5.0, 1.0, T0)))).size)
    }
}
