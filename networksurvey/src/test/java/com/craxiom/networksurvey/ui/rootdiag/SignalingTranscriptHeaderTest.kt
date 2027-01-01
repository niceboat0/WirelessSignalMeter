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
@Config(sdk = [34], qualifiers = "zh-rCN")
class SignalingTranscriptHeaderTest {
    private val labels get() = TranscriptLabels.from(org.robolectric.RuntimeEnvironment.getApplication())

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
        val text = buildSignalingTranscript(listOf(rrc(1, sim = 2)), labels)
        val sim = text.indexOf("SIM: SIM2")
        val header = text.indexOf("DL-CCCH-Message  PCI 32  EARFCN 6200  23 B")
        val raw = text.indexOf("码流:")
        val tree = text.indexOf("解析:")
        assertTrue(text, sim in 0 until tree)
        assertTrue(text, header in 0 until raw && raw < tree)
    }

    private val target = SimTarget(count = 2, topology = "0:11,1:22", epoch = 7)

    @Test
    fun exportUsesPhysicalSlotsEvenWhenModemOrderIsReversed() {
        val export = DualSimExport("路测", listOf(rrc(1, 1), rrc(2, 2), rrc(3, null)),
            target, ModemSimBindings(2, 1))
        val groups = export.groups()
        assertEquals(listOf(2L), groups.getValue(1).map { it.id })
        assertEquals(listOf(1L), groups.getValue(2).map { it.id })
        assertEquals("路测_SIM1.txt", export.fileName(1))
        assertEquals("路测_SIM2.txt", export.fileName(2))
        val text = buildSignalingTranscript(groups.getValue(2), labels, 2)
        assertTrue(text, "来源SIM: SIM2 1 条" in text && "SIM: SIM2" in text && "SIM1" !in text)
    }

    @Test
    fun oldOrUnmappedRecordsDoNotCreateAnExtraFile() {
        val old = rrc(1, 1).apply { data.put("subscription_epoch", 6).put("sim_slot", 0) }
        val android = rrc(2, 1).apply { data.put("subscription_id", 22) }
        val slot = rrc(3, null).apply { data.put("sim_slot", 1) }
        val extended = rrc(4, 1).apply { data.put("dci_extended", true).put("subscription_id", 22) }
        val export = DualSimExport("x", listOf(old, android, slot, extended, rrc(5, 2)), target, null)
        assertEquals(mapOf(2 to listOf(android, slot)), export.groups())
        assertEquals(listOf(extended), export.copy(bindings = ModemSimBindings(1, 2)).groups()[1])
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
        val text = buildSignalingTranscript(listOf(rrc(1, sim = 1), rrc(2, sim = 0), rrc(3, sim = null)), labels)
        assertTrue(text, text.contains("来源SIM: SIM1 1 条，未知 2 条"))
        assertTrue(text, text.contains("SIM: 未知"))
    }
}
