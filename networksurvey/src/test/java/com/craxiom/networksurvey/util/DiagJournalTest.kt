package com.craxiom.networksurvey.util

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagJournalTest {
    @Test
    fun restoresTaskIdsFromRetainedHistoryOnly() {
        val ids = linkedSetOf<String>()
        DiagJournal.filterExportLines(listOf(
            """{"type":"status","clock_id":"old","task_id":"ignored"}""",
            """{"type":"rrc","clock_id":"old","task_id":"recorded"}""",
            """{"type":"qmdl","clock_id":"old","task_id":"recorded"}""",
            """{"type":"rrc","task_id":null}""",
            """{"type":"rrc","task_id":3}""",
            """{"type":"test_plan","task_id":"new"}""",
        ), "current", ids)
        assertEquals(listOf("recorded", "new"), ids.toList())
    }

    @Test
    fun wrapsMalformedJsonAsValidDiagnosticRow() {
        val malformed = """{\"type\":\"event\",\"display_msg\":\"bad\"quote\"}"""
        val output = DiagJournal.filterExportLines(listOf(malformed), "clock").single()
        val row = JsonParser.parseString(output).asJsonObject
        assertEquals("journal_invalid_json", row.get("type").asString)
        assertEquals(malformed, row.get("source_line").asString)
        assertTrue(row.get("source_line_truncated").asBoolean.not())
    }

    @Test
    fun filtersStaleHeartbeatsWhileKeepingCurrentHeartbeatsAndCrashSignaling() {
        val current = "clock-new"
        val stale = "clock-old"
        val lines = listOf(
            """{"type":"session_start","clock_id":"$stale","t":1000}""",
            """{"type":"status","state":"running","uptime_s":1540,"clock_id":"$stale"}""",
            """{"type":"ims_provider","name":"android_telephony","clock_id":"$stale"}""",
            """{"type":"sim_measurement_status","sim":2,"clock_id":"$stale"}""",
            """{"type":"rrc","rat":"NR","msg":"rrcSetup","clock_id":"$stale"}""",
            """{"type":"nas_release","rat":"NR","psi":1,"clock_id":"$stale"}""",
            """{"type":"status","state":"running","uptime_s":10,"clock_id":"$current"}""",
            """{"type":"ims_provider","name":"android_telephony","clock_id":"$current"}""",
            """{"type":"sim_measurement_status","sim":2,"clock_id":"$current"}""",
            """{"type":"session_start","clock_id":"$current","t":2000}""",
            """{"type":"status","state":"running","uptime_s":1}""",
            "not-json-line",
        )

        val filtered = DiagJournal.filterExportLines(lines, current)

        assertEquals(
            listOf(
                """{"type":"session_start","clock_id":"$stale","t":1000}""",
                """{"type":"rrc","rat":"NR","msg":"rrcSetup","clock_id":"$stale"}""",
                """{"type":"nas_release","rat":"NR","psi":1,"clock_id":"$stale"}""",
                """{"type":"status","state":"running","uptime_s":10,"clock_id":"$current"}""",
                """{"type":"ims_provider","name":"android_telephony","clock_id":"$current"}""",
                """{"type":"sim_measurement_status","sim":2,"clock_id":"$current"}""",
                """{"type":"session_start","clock_id":"$current","t":2000}""",
                """{"type":"journal_invalid_json","reason":"source_line_not_valid_json","source_line":"not-json-line","source_line_truncated":false}""",
            ),
            filtered,
        )
    }
}
