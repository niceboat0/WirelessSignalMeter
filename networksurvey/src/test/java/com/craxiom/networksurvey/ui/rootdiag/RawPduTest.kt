package com.craxiom.networksurvey.ui.rootdiag

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RawPduTest {
    @Test
    fun takeLiftsTheRawPduOffTheRecord() {
        val value = JSONObject()
            .put("type", "rrc").put("ch", "UL-CCCH")
            .put("pdu_hex", "4012ABcdef009f")
            .put("pdu_truncated", true)

        val raw = RawPdu.take(value)!!

        assertArrayEquals(
            byteArrayOf(0x40, 0x12, 0xab.toByte(), 0xcd.toByte(), 0xef.toByte(), 0x00, 0x9f.toByte()),
            raw.bytes,
        )
        assertTrue(raw.truncated)
        assertEquals("4012abcdef009f", raw.hex())
        assertFalse(value.has("pdu_hex"))
        assertFalse(value.has("pdu_truncated"))
        assertEquals("rrc", value.optString("type"))
    }

    @Test
    fun malformedOrMissingHexIsIgnoredButStillRemoved() {
        assertNull(RawPdu.take(JSONObject().put("type", "rrc")))
        val odd = JSONObject().put("pdu_hex", "abc")
        assertNull(RawPdu.take(odd))
        assertFalse(odd.has("pdu_hex"))
        val bad = JSONObject().put("pdu_hex", "zz00")
        assertNull(RawPdu.take(bad))
        assertFalse(bad.has("pdu_hex"))
    }

    @Test
    fun rawStreamCopiesHexForRrcAndFullTextForModemSip() {
        val rrc = DiagRecord(1, 1, JSONObject().put("type", "rrc"),
            rawPdu = RawPdu(byteArrayOf(0x01, 0x0a), truncated = false))
        assertEquals("010a", rrc.rawStream())

        val sip = DiagRecord(2, 2, JSONObject().put("type", "sip").put("src", "0x156E")
            .put("decoded_tree_private", "INVITE sip:alice@example.invalid SIP/2.0\nVia: x"))
        assertEquals("INVITE sip:alice@example.invalid SIP/2.0\nVia: x", sip.rawStream())

        val logcatSip = DiagRecord(3, 3, JSONObject().put("type", "sip").put("src", "logcat"))
        assertNull(logcatSip.rawStream())
        assertNull(DiagRecord(4, 4, JSONObject().put("type", "lte_meas")).rawStream())
    }

    @Test
    fun recordsWithEqualBytesAreEqual() {
        val a = DiagRecord(1, 1, JSONObject(), rawPdu = RawPdu(byteArrayOf(1, 2), false))
        val b = a.copy(rawPdu = RawPdu(byteArrayOf(1, 2), false))
        assertEquals(a.rawPdu, b.rawPdu)
        assertEquals(a.rawPdu.hashCode(), b.rawPdu.hashCode())
    }

    @Test
    fun diagnosticRedactionDropsRawPduEvenIfItWasNotLifted() {
        val redacted = redactDiagnostic(JSONObject().put("type", "rrc").put("pdu_hex", "00ff").put("pci", 1))
        assertFalse(redacted.has("pdu_hex"))
        assertEquals(1, redacted.optInt("pci"))
    }
}
