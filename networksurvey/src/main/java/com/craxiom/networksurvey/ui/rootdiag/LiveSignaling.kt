package com.craxiom.networksurvey.ui.rootdiag

// Rows are newest first. A missing anchor means a replacement or a history trim.
internal fun livePrefixSize(rows: List<DiagRecord>, shownId: Long?): Int =
    if (shownId == null) rows.size else rows.indexOfFirst { it.id == shownId }.coerceAtLeast(0)

internal fun nextLivePrefixSize(rows: List<DiagRecord>, remaining: Int, now: Long): Int {
    // Reveal in arrival order, catching up after a slow frame or a large modem burst.
    var next = remaining - 1
    while (next > 0 && now - rows[next - 1].receivedAt >= 400L) next--
    return next
}
