package com.craxiom.networksurvey.indoor

import com.craxiom.networksurvey.indoor.CqtJournalCorpus.T0
import com.craxiom.networksurvey.indoor.CqtJournalCorpus.TASK
import com.craxiom.networksurvey.indoor.CqtJournalCorpus.floor
import com.craxiom.networksurvey.indoor.CqtJournalCorpus.floorPlan
import com.craxiom.networksurvey.indoor.CqtJournalCorpus.mark
import com.craxiom.networksurvey.indoor.CqtJournalCorpus.session
import com.craxiom.networksurvey.indoor.CqtJournalCorpus.undo
import org.json.JSONException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.io.path.createTempDirectory

/** The shared reader on its own. Robolectric only supplies Android's org.json. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = android.app.Application::class)
class CqtReaderTest {

    private fun read(text: String, taskId: String? = null,
                     accept: (CqtFloorRef?, CqtMarkPoint) -> Boolean = { _, _ -> true }): CqtJournal {
        val dir = createTempDirectory("cqt-reader").toFile()
        try { return CqtReader.read(File(dir, "t.cqt.jsonl").apply { writeText(text) }, taskId, accept) }
        finally { dir.deleteRecursively() }
    }

    private fun lines(vararg rows: String) = rows.joinToString("\n", postfix = "\n")
    private fun CqtJournal.xs() = floors.map { f -> f.marks.map { it.xPx } }

    @Test fun emptyFileHasNoFloorsNoSessionAndNoMarks() {
        val journal = read("")
        assertTrue(journal.floors.isEmpty())
        assertNull(journal.session)
        assertNull(journal.current)
        assertEquals(0, journal.acceptedMarks)
    }

    @Test fun undoRemovesTheNewestMarkAndExtraUndoIsANoOp() {
        val journal = read(lines(session(floor("f1")),
            mark(1.0, 1.0, T0 + 1), mark(2.0, 2.0, T0 + 2), mark(3.0, 3.0, T0 + 3),
            undo(T0 + 4), mark(4.0, 4.0, T0 + 5), undo(T0 + 6), undo(T0 + 7), undo(T0 + 8), undo(T0 + 9)))
        assertEquals(listOf(listOf<Double>()), journal.xs())
        assertEquals(4, journal.acceptedMarks)
        val partial = read(lines(session(floor("f1")), mark(1.0, 1.0, T0 + 1), mark(2.0, 2.0, T0 + 2), undo(T0 + 3)))
        assertEquals(listOf(listOf(1.0)), partial.xs())
    }

    @Test fun floorChangeStartsANewFloorAndUndoNeverReachesBack() {
        val journal = read(lines(session(floor("f1")), mark(1.0, 1.0, T0 + 1), mark(2.0, 2.0, T0 + 2),
            floorPlan(floor("f2", width = 800, height = 600, file = "active.cqt-plan"), T0 + 3),
            undo(T0 + 4), mark(5.0, 5.0, T0 + 5)))
        assertEquals(listOf(listOf(1.0, 2.0), listOf(5.0)), journal.xs())
        assertEquals(listOf("f1", "f2"), journal.floors.map { it.floor!!.floorId })
        assertTrue(journal.floors[1].start is CqtEvent.FloorPlan)
        assertEquals("active.cqt-plan", journal.current!!.floor!!.file)
        assertEquals(800.0, journal.current!!.floor!!.widthPx, 0.0)
        assertEquals(listOf(1.0, 2.0, 5.0), journal.marks.map { it.xPx })
    }

    @Test fun threeFloorsKeepTheirOwnMarksAndTheNewestSessionIsReported() {
        val journal = read(lines(session(floor("f1")), mark(1.0, 1.0, T0 + 1),
            floorPlan(floor("f2"), T0 + 2), mark(2.0, 2.0, T0 + 3),
            session(floor("f3"), T0 + 4, task = "task-1"), mark(3.0, 3.0, T0 + 5), undo(T0 + 6)))
        assertEquals(listOf(listOf(1.0), listOf(2.0), listOf()), journal.xs())
        assertEquals("f3", journal.session!!.floor!!.floorId)
        assertEquals(T0 + 4, journal.session!!.row.wallTimeMs)
    }

    @Test fun marksBeforeAnySessionFormTheirOwnFloorWithoutAPlan() {
        val journal = read(lines(mark(1.0, 1.0, T0 + 1, rowTask = null), session(floor("f1")), mark(2.0, 2.0, T0 + 2)))
        assertNull(journal.floors[0].start)
        assertNull(journal.floors[0].floor)
        assertEquals(listOf(listOf(1.0), listOf(2.0)), journal.xs())
        val undone = read(lines(mark(1.0, 1.0, T0 + 1, rowTask = null), undo(T0 + 2, rowTask = null), session(floor("f1"))))
        assertEquals("an empty pre-session floor is dropped", 1, undone.floors.size)
    }

    @Test fun tornTailAndCorruptLinesAreSkippedOnlyWhenNotStrict() {
        val text = lines(session(floor("f1")), mark(1.0, 1.0, T0 + 1), "not json", "[1]", "",
            "{\"type\":\"mystery\"}", "{\"type\":\"mark\"}", mark(2.0, 2.0, T0 + 2)) + undo(T0 + 3)
        assertEquals("the unterminated undo is never read", listOf(listOf(1.0, 2.0)), read(text).xs())
        val dir = createTempDirectory("cqt-strict").toFile()
        try {
            val file = File(dir, "t.cqt.jsonl").apply { writeText(text) }
            assertThrows(JSONException::class.java) { CqtReader.forEachEvent(file, strict = true) {} }
            val lenient = mutableListOf<String>()
            CqtReader.forEachEventIncludingUnterminatedTail(file, null) { lenient += it.javaClass.simpleName }
            assertEquals(listOf("Session", "Mark", "Mark", "Mark", "Undo"), lenient)
            var lines = 0
            CqtReader.forEachEvent(file, beforeLine = { lines++ }) {}
            assertEquals("blank lines are not committed rows", 7, lines)
        } finally { dir.deleteRecursively() }
    }

    @Test fun taskFilterDropsRowsOwnedByAnotherTaskButKeepsUnownedRows() {
        val text = lines(session(floor("f1")), mark(1.0, 1.0, T0 + 1),
            mark(2.0, 2.0, T0 + 2, task = "other"), mark(3.0, 3.0, T0 + 3, task = "other", rowTask = null),
            session(floor("f2"), T0 + 4, task = "other"), mark(4.0, 4.0, T0 + 5))
        assertEquals(listOf(listOf(1.0, 3.0, 4.0)), read(text, TASK).xs())
        assertEquals(listOf(listOf(1.0, 2.0, 3.0), listOf(4.0)), read(text).xs())
        assertTrue(CqtReader.owned(TASK, ""))
        assertTrue(CqtReader.owned(TASK, " "))
        assertTrue(CqtReader.owned(TASK, TASK))
        assertFalse(CqtReader.owned(TASK, "null"))
    }

    @Test fun acceptDecidesWhatUndoCanRemove() {
        val text = lines(session(floor("f1")), mark(100.0, 100.0, T0 + 1), mark(1500.0, 100.0, T0 + 2), undo(T0 + 3))
        val inside = read(text) { plan, point -> plan!!.contains(point) }
        assertEquals("the rejected mark is not on the stack, so undo removes the earlier one", listOf(listOf<Double>()), inside.xs())
        assertEquals(1, inside.acceptedMarks)
        assertEquals(listOf(listOf(100.0)), read(text).xs())
    }

    @Test fun floorBoundsAreInclusiveAndNanNeverFits() {
        val plan = CqtReader.floor(JSONObject(floor("f1", width = 10, height = 20, scale = null)))
        fun point(x: Double, y: Double) = CqtMarkPoint(JSONObject().put("x_px", x).put("y_px", y))
        assertTrue(plan.contains(point(0.0, 0.0)))
        assertTrue(plan.contains(point(10.0, 20.0)))
        assertFalse(plan.contains(point(10.01, 20.0)))
        assertFalse(plan.contains(point(-0.01, 1.0)))
        assertFalse(plan.contains(CqtMarkPoint(JSONObject().put("y_px", 1.0))))
        assertFalse(plan.hasScale)
        assertTrue(plan.metersPerPixel.isNaN())
        assertTrue(CqtReader.floor(JSONObject(floor("f1", scale = 0.1))).hasScale)
        assertFalse(CqtReader.floor(JSONObject(floor("f1", scale = -1.0))).hasScale)
    }

    @Test fun markTimesFallBackFromPointToRow() {
        val event = CqtReader.parseLine("""{"type":"mark","wall_time_ms":7,"point":{"x_px":1,"y_px":2}}""") as CqtEvent.Mark
        assertNull(event.point!!.wallTimeMs)
        assertEquals(7L, event.point!!.rowWallTimeMs)
        val withOwn = CqtReader.parseLine("""{"type":"mark","point":{"x_px":1,"y_px":2,"wall_time_ms":"9"}}""") as CqtEvent.Mark
        assertEquals(9L, withOwn.point!!.wallTimeMs)
        assertNull(withOwn.point!!.rowWallTimeMs)
        assertNull((CqtReader.parseLine("""{"type":"mark"}""") as CqtEvent.Mark).point)
        assertNull(CqtReader.parseLine("""{"type":"other"}"""))
        assertNull(CqtReader.parseLine("{"))
    }

    @Test fun viewsAreReadOnlyCopies() {
        val source = JSONObject(floor("f1"))
        val plan = CqtReader.floor(source)
        source.put("width_px", 5)
        assertEquals(1000.0, plan.widthPx, 0.0)
        val copy = plan.toJson().put("width_px", 7)
        assertEquals(7, copy.getInt("width_px"))
        assertEquals(1000, plan.toJson().getInt("width_px"))
        assertEquals(plan.toString(), plan.toJson().toString())
    }

    @Test fun snapshotKeepsOnlyObjectPointsAndRejectsCorruptText() {
        val snapshot = CqtReader.snapshot("""{"task_id":"t","floor_plan":{"width_px":3},"points":[{"x_px":1},null,2,{"x_px":"NaN"}]}""")
        assertEquals("t", snapshot.taskId)
        assertEquals(3.0, snapshot.floor!!.widthPx, 0.0)
        assertEquals(2, snapshot.points.size)
        assertFalse(snapshot.points[1].isFinite)
        assertTrue(CqtReader.snapshot("{}").points.isEmpty())
        assertNull(CqtReader.snapshot("{}").floor)
        assertThrows(JSONException::class.java) { CqtReader.snapshot("{\"points\":[") }
    }

    @Test fun planImagePathOnlyAcceptsAPlainFileName() {
        fun plan(file: String) = CqtReader.floor(JSONObject().put("file", file))
        assertEquals("a/b/active.cqt-plan", CqtReader.planImagePath("a/b/t.cqt.jsonl", plan("active.cqt-plan")))
        assertNull(CqtReader.planImagePath("a/t.cqt.jsonl", plan("../x")))
        assertNull(CqtReader.planImagePath("a/t.cqt.jsonl", plan("")))
        assertNull(CqtReader.planImagePath("a/t.cqt.jsonl", CqtReader.floor(JSONObject())))
    }

    @Test fun undoStackIsBoundedByTheCurrentFloor() {
        val stack = CqtUndoStack<Int>()
        stack.push(1); stack.push(2)
        stack.startFloor()
        assertNull(stack.undo())
        stack.push(3)
        assertEquals(listOf(3), stack.currentFloor())
        assertEquals(3, stack.undo())
        assertNull(stack.undo())
        assertEquals(listOf(1, 2), stack.all())
        assertEquals(2, stack.size)
    }
}
