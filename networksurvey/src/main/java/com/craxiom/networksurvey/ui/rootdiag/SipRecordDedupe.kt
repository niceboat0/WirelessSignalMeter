package com.craxiom.networksurvey.ui.rootdiag

import kotlin.math.abs

/**
 * SIP 记录跨源去重（纯逻辑，可单测）。
 *
 * 同一个 SIP 消息可能来自两条通路：
 *  - 抓包（`src = pcap`）：完整报文，带 `sip_key` 与 `call_id`；
 *  - Samsung logcat 摘要（`src = logcat`）：只有请求行/CSeq，同样带 `sip_key`。
 *
 * 到达顺序不确定：logcat 通常早十几毫秒，抓包随后。合并必须限制在
 * [WINDOW_MS] 窗口内，否则后续呼叫复用同一 (方向/方法/CSeq) 时，
 * 旧记录会让新消息被误丢或误替换。Call-ID 双方都有时必须一致。
 */
internal data class SipRecordIdentity(
    val source: String,
    val key: String,
    val callId: String = "",
    val timeMs: Long = 0L,
)

internal sealed interface SipRecordDecision {
    /** 作为新行追加。 */
    data object Append : SipRecordDecision

    /** 已有同 key 的完整记录，丢弃这条摘要。 */
    data object Drop : SipRecordDecision

    /** 用完整记录替换这些下标（第一个原位替换，其余删除）。 */
    data class Replace(val indices: List<Int>) : SipRecordDecision
}

internal object SipRecordDedupe {
    const val WINDOW_MS = 3_000L

    fun <T> apply(
        records: List<T>,
        identity: (T) -> SipRecordIdentity,
    ): List<T> {
        val out = ArrayList<T>(records.size)
        for (record in records) {
            val incoming = identity(record)
            val identities = out.map(identity)
            when (val decision = decide(identities, incoming)) {
                SipRecordDecision.Append -> out.add(record)
                SipRecordDecision.Drop -> Unit
                is SipRecordDecision.Replace -> {
                    out[decision.indices.first()] = record
                    for (index in decision.indices.drop(1).sortedDescending()) out.removeAt(index)
                }
            }
        }
        return out
    }

    fun decide(
        existing: List<SipRecordIdentity>,
        incoming: SipRecordIdentity,
        windowMs: Long = WINDOW_MS,
    ): SipRecordDecision {
        if (incoming.key.isBlank()) return SipRecordDecision.Append
        val candidates = existing.indices.filter { i ->
            val row = existing[i]
            row.key == incoming.key &&
                abs(row.timeMs - incoming.timeMs) <= windowMs &&
                callIdCompatible(row.callId, incoming.callId)
        }
        if (candidates.isEmpty()) return SipRecordDecision.Append
        if (incoming.source == "pcap") {
            val summaries = candidates.filter { existing[it].source == "logcat" }
            return if (summaries.isEmpty()) SipRecordDecision.Append else SipRecordDecision.Replace(summaries)
        }
        return if (candidates.any { existing[it].source == "pcap" }) {
            SipRecordDecision.Drop
        } else {
            SipRecordDecision.Append
        }
    }

    private fun callIdCompatible(a: String, b: String): Boolean =
        a.isBlank() || b.isBlank() || a == b
}
