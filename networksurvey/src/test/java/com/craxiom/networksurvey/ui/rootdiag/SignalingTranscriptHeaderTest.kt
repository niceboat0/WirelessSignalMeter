package com.craxiom.networksurvey.ui.rootdiag

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** #92: the txt export carries the RRC list info line and the source SIM. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SignalingTranscriptHeaderTest {
    private fun rrc(id: Long, sim: Int?) = DiagRecord(
        id = id,
        receivedAt = id,
        data = JSONObject()
            .put("t", 1_000 + id)
            .put("type", "rrc")
            .put("src", "diag")
            .put("dir", "DL")
            .put("rat", "LTE")
            .put("ch", "DL-CCCH")
            .put("pci", 32)
            .put("arfcn", 6200)
            .put("len", 23)
            .put("decoded_tree", "tree-$id")
            .apply { if (sim != null) put("sim", sim) },
    )

    @Test
    fun headerAndSimComeBeforeDecodedTree() {
        val text = buildSignalingTranscript(listOf(rrc(1, sim = 2)))
        val sim = text.indexOf("SIM: SIM2")
        val header = text.indexOf("DL-CCCH-Message  PCI 32  EARFCN 6200  23 B")
        val tree = text.indexOf("解析:")
        assertTrue(text, sim in 0 until tree)
        assertTrue(text, header in 0 until tree)
    }

    @Test
    fun nasRecordsHaveNoInfoLine() {
        val nas = DiagRecord(
            id = 9,
            receivedAt = 9,
            data = JSONObject().put("t", 9).put("type", "nas").put("dir", "UL").put("rat", "LTE").put("len", 11),
        )
        assertEquals("", nas.rrcExportInfo())
    }

    @Test
    fun untaggedRecordsAreUnknownAndCounted() {
        val text = buildSignalingTranscript(listOf(rrc(1, sim = 1), rrc(2, sim = 0), rrc(3, sim = null)))
        assertTrue(text, text.contains("来源SIM: SIM1 1 条，未知 2 条"))
        assertTrue(text, text.contains("SIM: 未知"))
    }
}
