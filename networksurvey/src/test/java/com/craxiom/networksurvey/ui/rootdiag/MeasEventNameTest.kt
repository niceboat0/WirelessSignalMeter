package com.craxiom.networksurvey.ui.rootdiag

import android.app.Application
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * L3 测量事件命名（对标 walktour 的 NR EVENT A1..A6）：事件码变为 `<CODE> Event`，
 * 空输入返回 null 让调用方保留回退（MeasConfig / MR 编号）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MeasEventNameTest {

    @Test
    fun eventCodesBecomeEventNames() {
        assertEquals("A1 Event", MeasEventName.name("A1"))
        assertEquals("A3 Event", MeasEventName.name("A3"))
        assertEquals("A6 Event", MeasEventName.name("A6"))
        assertEquals("B1 Event", MeasEventName.name("B1"))
        assertEquals("B2 Event", MeasEventName.name("B2"))
    }

    @Test
    fun extendedCodesFollowTheSameShape() {
        assertEquals("C1 Event", MeasEventName.name("C1"))
        assertEquals("C2 Event", MeasEventName.name("C2"))
        assertEquals("X1 Event", MeasEventName.name("X1"))
        assertEquals("W3 Event", MeasEventName.name("W3"))
        assertEquals("D2 Event", MeasEventName.name("D2"))
    }

    @Test
    fun blankCodeKeepsCallerFallback() {
        assertNull(MeasEventName.name(""))
        assertNull(MeasEventName.name("   "))
        assertNull(MeasEventName.name("periodical"))
    }

    @Test
    fun codeIsTrimmed() {
        assertEquals("A3 Event", MeasEventName.name("  A3  "))
    }

    @Test
    fun measurementReportTitleExplainsAMissingTriggerConfig() {
        val unknown = DiagRecord(
            1, 0, JSONObject().put("type", "event").put("event", "mr_trigger")
                .put("meas_id", 7).put("display_msg", "MR 7"),
        )
        // Screens pass the localized diag_event_unknown; the default stays neutral for background code.
        assertEquals("MR 7 · 事件未知", unknown.title("事件未知"))

        val known = unknown.copy(data = JSONObject(unknown.data.toString()).put("report", "A3"))
        assertEquals("A3 Event", known.title())
    }
}
