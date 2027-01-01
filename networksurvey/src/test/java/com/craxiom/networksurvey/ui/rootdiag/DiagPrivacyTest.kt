package com.craxiom.networksurvey.ui.rootdiag

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DiagPrivacyTest {
    @Test
    fun privateFieldsAreOffByDefault() {
        val app = RuntimeEnvironment.getApplication()
        RootDiagPrefs.store(app).edit().clear().commit()
        assertFalse(RootDiagPrefs.showPrivateFields(app))
    }

    @Test
    fun privateTreeFallsBackToTheNormalDecodedTreeWhenEmpty() {
        val record = DiagRecord(
            1, 1,
            JSONObject()
                .put("type", "rrc")
                .put("decoded_tree", "ordinary")
                .put("decoded_tree_private", ""),
        )
        assertEquals("ordinary", record.selectedDecodedTree(showPrivateFields = false))
        assertEquals("ordinary", record.selectedDecodedTree(showPrivateFields = true))

        record.data.put("decoded_tree_private", "private")
        assertEquals("private", record.selectedDecodedTree(showPrivateFields = true))
    }

    @Test
    fun nrMeasurementReportUsesIndexThenConvertedValue() {
        val quantities = JSONObject()
            .put("rsrp_index", 59)
            .put("rsrq_index", 64)
            .put("sinr_index", 63)

        assertEquals("-97 dBm", quantities.reportedQuantity("rsrp_index", "NR", singleReading = true))
        assertEquals("-10.5 dB", quantities.reportedQuantity("rsrq_index", "NR", singleReading = true))
        assertEquals("9 dB", quantities.reportedQuantity("sinr_index", "NR", singleReading = true))
    }

    @Test
    fun privateValuesWrapAfterSixteenDigitsInTheDetailView() {
        assertEquals("0010101234567890\n12345", wrapPrivateValue("001010123456789012345"))
        assertEquals("0x0011223344556677\n8899", wrapPrivateValue("0x00112233445566778899"))
        assertEquals("IMSI: 0010101234567890\n  12345", wrapPrivateValues("IMSI: 001010123456789012345"))
        assertEquals("From: sip:alice@exampl\n  e.invalid", wrapPrivateValues("From: sip:alice@example.invalid"))
        assertTrue(wrapPrivateValues("short 001010123456789").contains("001010123456789"))
    }

    @Test
    fun diagnosticRedactionRemovesPrivateSignalingTreesAndPagingIdentityRecursively() {
        val input = JSONObject(
            """
            {
              "type": "rrc",
              "decoded_tree": "masked",
              "decoded_tree_private": "IMSI 001010123456789",
              "paging_records": [
                {
                  "ue_identity_type": "imsi",
                  "ue_identity_value": "001010123456789"
                }
              ],
              "rat": "LTE"
            }
            """.trimIndent(),
        )

        val redacted = redactDiagnostic(input)

        assertEquals("LTE", redacted.getString("rat"))
        assertFalse(redacted.has("decoded_tree"))
        assertFalse(redacted.has("decoded_tree_private"))
        val paging = redacted.getJSONArray("paging_records").getJSONObject(0)
        assertEquals("imsi", paging.getString("ue_identity_type"))
        assertFalse(paging.has("ue_identity_value"))
    }

    @Test
    fun diagnosticRedactionRemovesSipTransportAddressesIncludingIpv6() {
        val input = JSONObject()
            .put("type", "sip").put("src", "pcap").put("dir", "UL").put("method", "REGISTER")
            .put("transport", "UDP").put("src_port", 5060).put("dst_port", 5060)
            .put("src_ip", "2409:8a55:1234:5678::1a2b")
            .put("dst_ip", "10.192.0.1")
            .put("hops", JSONArray().put(JSONObject().put("dst_ip", "[2001:db8::7]:5060").put("n", 1)))

        val redacted = redactDiagnostic(input)

        assertFalse(redacted.has("src_ip"))
        assertFalse(redacted.has("dst_ip"))
        assertFalse(redacted.getJSONArray("hops").getJSONObject(0).has("dst_ip"))
        assertEquals(1, redacted.getJSONArray("hops").getJSONObject(0).getInt("n"))
        assertEquals("REGISTER", redacted.getString("method"))
        assertEquals("UDP", redacted.getString("transport"))
        assertEquals(5060, redacted.getInt("src_port"))
        val text = redacted.toString()
        assertFalse(text.contains("2409:8a55"))
        assertFalse(text.contains("10.192.0.1"))
        assertFalse(text.contains("2001:db8"))
    }

    @Test
    fun ipFieldNamesAreDroppedButIpCountersAreKept() {
        listOf("ip", "src_ip", "dst_ip", "ue_ip", "pdn_ipv6", "local_ipv4", "src_addr", "peer_address", "SRC_IP")
            .forEach { assertTrue(it, isIpDiagnosticKey(it)) }
        listOf("pcap_ip4", "pcap_ip6", "pcap_ip_pkts", "ip_family", "sip_key", "sip_text", "skip", "src", "dst_port")
            .forEach { assertFalse(it, isIpDiagnosticKey(it)) }

        val redacted = redactDiagnostic(JSONObject().put("type", "status")
            .put("pcap_ip4", 3).put("pcap_ip6", 4).put("pcap_ip_pkts", 7).put("pdn_ipv6", "2001:db8::1"))
        assertEquals(3, redacted.getInt("pcap_ip4"))
        assertEquals(4, redacted.getInt("pcap_ip6"))
        assertEquals(7, redacted.getInt("pcap_ip_pkts"))
        assertFalse(redacted.has("pdn_ipv6"))
    }

    @Test
    fun ipLiteralValuesAreDroppedUnderAnyKey() {
        val redacted = redactDiagnostic(JSONObject().put("type", "x")
            .put("peer", "2001:db8:0:0:0:0:0:42").put("gw", "192.168.1.1")
            .put("list", JSONArray().put("fe80::1%wlan0").put("keep")).put("label", "B3"))
        assertFalse(redacted.has("peer"))
        assertFalse(redacted.has("gw"))
        assertEquals(1, redacted.getJSONArray("list").length())
        assertEquals("keep", redacted.getJSONArray("list").getString(0))
        assertEquals("B3", redacted.getString("label"))
    }

    @Test
    fun ipLiteralDetectionCoversV4V6AndAvoidsLookalikes() {
        listOf(
            "10.0.0.1", "10.0.0.1:5060", "255.255.255.255", "2001:db8::1", "::1", "::ffff:192.0.2.1",
            "fe80::1%wlan0", "[2001:db8::1]:5060", "2409:8a55:1:2:3:4:5:6", "1:2:3:4:5:6:192.0.2.1",
        ).forEach { assertTrue(it, isIpLiteral(it)) }
        listOf(
            "12:30:45", "12:30:45.123", "aa:bb:cc:dd:ee:ff", "1.2.3", "256.1.1.1", "1:2:3:4:5:6:7",
            "2001:db8::1::2", "0x1A2B", "B3", "", "-110.5", "g::1",
        ).forEach { assertFalse(it, isIpLiteral(it)) }
    }

    @Test
    fun ipLiteralsInFreeTextAreMasked() {
        assertEquals("Via: SIP/2.0/UDP [ip];branch=z9", scrubIpLiterals("Via: SIP/2.0/UDP [2001:db8::1]:5060;branch=z9"))
        assertEquals("host [ip]. done", scrubIpLiterals("host 192.0.2.10. done"))
        assertEquals("at 12:30:45.123 rsrp -97", scrubIpLiterals("at 12:30:45.123 rsrp -97"))
    }

    @Test
    fun journalLinesWrittenByOlderVersionsAreRedactedAgainAtExport() {
        val old = """{"type":"sip","src":"pcap","method":"INVITE","src_ip":"2409:8a55::9","dst_ip":"10.1.2.3","src_port":5060}"""
        val exported = JSONObject(redactJournalExportLine(old))
        assertFalse(exported.has("src_ip"))
        assertFalse(exported.has("dst_ip"))
        assertEquals("INVITE", exported.getString("method"))
        assertEquals(5060, exported.getInt("src_port"))

        val wrapped = JSONObject().put("type", "journal_invalid_json").put("reason", "source_line_not_valid_json")
            .put("source_line", "{\"type\":\"sip\",\"src_ip\":\"2409:8a55::9\"").toString()
        val scrubbed = JSONObject(redactJournalExportLine(wrapped))
        assertEquals("journal_invalid_json", scrubbed.getString("type"))
        assertFalse(scrubbed.getString("source_line").contains("2409"))
        assertTrue(scrubbed.getString("source_line").contains("[ip]"))

        val notJson = JSONObject(redactJournalExportLine("garbage 10.9.8.7 tail"))
        assertEquals("journal_invalid_json", notJson.getString("type"))
        assertEquals("garbage [ip] tail", notJson.getString("source_line"))
    }

    @Test
    fun exportedTaskNamesAreReplacedWithOrdinals() {
        val tasks = listOf(
            JSONObject().put("task_id", "a").put("name", "XX 大厦 3F").put("started_at", 1L)
                .put("execution", JSONObject().put("name", "公司楼下测速").put("plan", JSONObject().put("name", "公司楼下测速"))),
            JSONObject().put("task_id", "b").put("name", "家里客厅"),
            JSONObject().put("task_id", "c"),
        )
        val redacted = redactExportTaskNames(tasks)
        assertEquals(3, redacted.length())
        assertEquals("task-1", redacted.getJSONObject(0).getString("name"))
        assertEquals("a", redacted.getJSONObject(0).getString("task_id"))
        assertEquals(1L, redacted.getJSONObject(0).getLong("started_at"))
        assertEquals("plan-1", redacted.getJSONObject(0).getJSONObject("execution").getString("name"))
        assertEquals("plan-1", redacted.getJSONObject(0).getJSONObject("execution").getJSONObject("plan").getString("name"))
        assertEquals("task-2", redacted.getJSONObject(1).getString("name"))
        assertFalse(redacted.getJSONObject(2).has("name"))
        val text = redacted.toString()
        assertFalse(text.contains("大厦"))
        assertFalse(text.contains("客厅"))
        assertFalse(text.contains("测速"))
    }

    @Test
    @Config(sdk = [34], qualifiers = "zh-rCN")
    fun signalingTranscriptIncludesLogcatSipTextAndRrcPduInTimestampOrder() {
        val rrc = DiagRecord(
            id = 1,
            receivedAt = 100,
            data = JSONObject()
                .put("t", 1_000)
                .put("type", "rrc")
                .put("src", "0xB821")
                .put("msg", "rrcReconfiguration")
                .put("decoded_tree_private", "private-rrc-tree"),
            rawPdu = RawPdu(byteArrayOf(0x01, 0x02, 0xA5.toByte()), truncated = false),
        )
        val sip = DiagRecord(
            id = 2,
            receivedAt = 200,
            data = JSONObject()
                .put("t", 2_000)
                .put("type", "sip")
                .put("src", "logcat")
                .put("dir", "DL")
                .put("method", "INVITE"),
            rawText = "INVITE sip:+13800000000@example.invalid SIP/2.0",
        )

        assertEquals(sip.rawText, sip.rawStream())
        val transcript = buildSignalingTranscript(listOf(sip, rrc), TranscriptLabels.from(org.robolectric.RuntimeEnvironment.getApplication()))

        assertTrue(transcript.indexOf("private-rrc-tree") < transcript.indexOf(sip.rawText!!))
        assertTrue(transcript.contains("0102a5"))
        assertTrue(transcript.contains("码流:"))
        assertTrue(transcript.contains("隐私字段: 已包含"))
    }
}
