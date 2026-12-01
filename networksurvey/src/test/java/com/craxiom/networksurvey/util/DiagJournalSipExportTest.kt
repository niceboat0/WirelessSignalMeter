package com.craxiom.networksurvey.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 导出层 SIP 去重：列表会改写行，但 journal 是追加文件，所以摘要与全文的折叠
 * 必须在导出过滤时完成。规则与列表一致：同一次运行、同 sip_key、3 秒内、
 * Call-ID 双方都有时需一致。
 */
class DiagJournalSipExportTest {

    private fun sip(src: String, key: String, t: Long, call: String = "", clock: String = "run-1"): String =
        buildString {
            append("""{"type":"sip","src":"""").append(src).append('"')
            append(""","sip_key":"""").append(key).append('"')
            if (call.isNotBlank()) append(""","call_id":"""").append(call).append('"')
            append(""","clock_id":"""").append(clock).append('"')
            append(""","received_elapsed_ms":""").append(t).append('}')
        }

    private fun status(clock: String = "run-1") =
        """{"type":"status","state":"running","clock_id":"$clock"}"""

    @Test
    fun summaryBeforeCaptureIsDroppedFromExport() {
        val lines = listOf(
            status(),
            sip("logcat", "a1b2", 1_000),
            sip("pcap", "a1b2", 1_016),
        )
        val kept = DiagJournal.filterExportLines(lines, "run-1")
        assertEquals(2, kept.size)
        assertTrue(kept.any { "\"src\":\"pcap\"" in it })
        assertTrue(kept.none { "\"src\":\"logcat\"" in it })
    }

    @Test
    fun summaryWithoutCaptureIsKept() {
        val lines = listOf(sip("logcat", "a1b2", 1_000))
        val kept = DiagJournal.filterExportLines(lines, "run-1")
        assertEquals(1, kept.size)
    }

    @Test
    fun laterCallReusingTheKeyIsKept() {
        val lines = listOf(
            sip("pcap", "a1b2", 1_000),
            sip("logcat", "a1b2", 11_000),
        )
        val kept = DiagJournal.filterExportLines(lines, "run-1")
        assertEquals(2, kept.size)
    }

    @Test
    fun differentRunsAreNotFolded() {
        val lines = listOf(
            sip("pcap", "a1b2", 1_000, clock = "run-1"),
            sip("logcat", "a1b2", 1_010, clock = "run-2"),
        )
        val kept = DiagJournal.filterExportLines(lines, "run-1")
        assertEquals(2, kept.size)
    }

    @Test
    fun callIdConflictKeepsTheSummary() {
        val lines = listOf(
            sip("pcap", "a1b2", 1_000, call = "11111111"),
            sip("logcat", "a1b2", 1_010, call = "22222222"),
        )
        val kept = DiagJournal.filterExportLines(lines, "run-1")
        assertEquals(2, kept.size)
    }

    @Test
    fun staleStatusStillDropped() {
        val lines = listOf(status("run-0"), status("run-1"), sip("logcat", "a1b2", 1_000))
        val kept = DiagJournal.filterExportLines(lines, "run-1")
        assertEquals(2, kept.size)
    }
}
