package com.craxiom.networksurvey.ui.rootdiag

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
        val transcript = buildSignalingTranscript(listOf(sip, rrc))

        assertTrue(transcript.indexOf("private-rrc-tree") < transcript.indexOf(sip.rawText!!))
        assertTrue(transcript.contains("0102a5"))
        assertTrue(transcript.contains("码流:"))
        assertTrue(transcript.contains("隐私字段: 已包含"))
    }
}
