package com.craxiom.networksurvey.ui.rootdiag

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 列表层 SIP 跨源去重：logcat 摘要先到、抓包后到（以及反过来）都必须只留一行完整记录；
 * 合并必须限制在 3 秒窗口内，Call-ID 双方都有时必须一致。
 */
class SipRecordDedupeTest {

    private data class Row(val name: String, val identity: SipRecordIdentity)

    private fun id(src: String, key: String, t: Long = 1_000L, call: String = "") =
        SipRecordIdentity(src, key, call, t)

    @Test
    fun firstRecordAppends() {
        val decision = SipRecordDedupe.decide(emptyList(), id("logcat", "a1b2", 1_000))
        assertEquals(SipRecordDecision.Append, decision)
    }

    @Test
    fun pcapReplacesEveryMatchingSummary() {
        val existing = listOf(
            id("status", "", 900),
            id("logcat", "a1b2", 1_000),
            id("logcat", "a1b2", 1_050),
            id("rrc", "", 1_100),
        )
        val decision = SipRecordDedupe.decide(existing, id("pcap", "a1b2", 1_020))
        assertTrue(decision is SipRecordDecision.Replace)
        assertEquals(listOf(1, 2), (decision as SipRecordDecision.Replace).indices)
    }

    @Test
    fun pcapAppendsWhenNoSummaryMatches() {
        val existing = listOf(id("logcat", "1111", 1_000))
        assertEquals(SipRecordDecision.Append, SipRecordDedupe.decide(existing, id("pcap", "2222", 1_010)))
    }

    @Test
    fun summaryAfterFullRecordIsDropped() {
        val existing = listOf(id("pcap", "a1b2", 1_000))
        assertEquals(SipRecordDecision.Drop, SipRecordDedupe.decide(existing, id("logcat", "a1b2", 1_020)))
    }

    @Test
    fun sameKeyOutsideWindowIsANewMessage() {
        val existing = listOf(id("pcap", "a1b2", 1_000))
        // 10 s later: a later call reuses CSeq 1 INVITE, must not be dropped.
        assertEquals(SipRecordDecision.Append, SipRecordDedupe.decide(existing, id("logcat", "a1b2", 11_000)))
        assertEquals(SipRecordDecision.Append, SipRecordDedupe.decide(existing, id("pcap", "a1b2", 11_000)))
    }

    @Test
    fun oldSummaryIsNotReplacedByALaterCall() {
        val existing = listOf(id("logcat", "a1b2", 1_000))
        // 10 s later the capture of another call must not overwrite the old row.
        assertEquals(SipRecordDecision.Append, SipRecordDedupe.decide(existing, id("pcap", "a1b2", 11_000)))
    }

    @Test
    fun callIdMustAgreeWhenBothAreKnown() {
        val existing = listOf(id("pcap", "a1b2", 1_000, call = "11111111"))
        assertEquals(
            SipRecordDecision.Append,
            SipRecordDedupe.decide(existing, id("logcat", "a1b2", 1_010, call = "22222222")),
        )
        assertEquals(
            SipRecordDecision.Drop,
            SipRecordDedupe.decide(existing, id("logcat", "a1b2", 1_010, call = "11111111")),
        )
    }

    @Test
    fun missingCallIdIsAWildcard() {
        val existing = listOf(id("pcap", "a1b2", 1_000, call = "11111111"))
        assertEquals(SipRecordDecision.Drop, SipRecordDedupe.decide(existing, id("logcat", "a1b2", 1_010)))
    }

    @Test
    fun recordsWithoutAKeyAreNeverMerged() {
        val existing = listOf(id("logcat", "", 1_000))
        assertEquals(SipRecordDecision.Append, SipRecordDedupe.decide(existing, id("pcap", "", 1_010)))
        assertEquals(SipRecordDecision.Append, SipRecordDedupe.decide(existing, id("logcat", "", 1_010)))
    }

    @Test
    fun onlySummariesAreReplacedNotOtherRecords() {
        val existing = listOf(id("pcap", "a1b2", 1_000), id("status", "", 1_010))
        // A second capture of the same message must not remove unrelated rows.
        assertEquals(SipRecordDecision.Append, SipRecordDedupe.decide(existing, id("pcap", "a1b2", 1_020)))
    }

    @Test
    fun sequenceKeepsFullCaptureWhenSummaryArrivesFirst() {
        val records = listOf(
            Row("status", id("status", "", 900)),
            Row("summary", id("logcat", "a1b2", 1_000)),
            Row("capture", id("pcap", "a1b2", 1_020)),
            Row("event", id("event", "", 1_030)),
        )
        assertEquals(
            listOf("status", "capture", "event"),
            SipRecordDedupe.apply(records) { it.identity }.map { it.name },
        )
    }

    @Test
    fun sequenceDropsLateSummaryAcrossPublishBatches() {
        val records = listOf(
            Row("capture", id("pcap", "a1b2", 1_000)),
            Row("summary", id("logcat", "a1b2", 1_020)),
        )
        assertEquals(
            listOf("capture"),
            SipRecordDedupe.apply(records) { it.identity }.map { it.name },
        )
    }

    @Test
    fun sequenceRemovesEveryMatchingSummary() {
        val records = listOf(
            Row("summary-1", id("logcat", "a1b2", 990)),
            Row("summary-2", id("logcat", "a1b2", 1_010)),
            Row("capture", id("pcap", "a1b2", 1_020)),
        )
        assertEquals(
            listOf("capture"),
            SipRecordDedupe.apply(records) { it.identity }.map { it.name },
        )
    }
}
