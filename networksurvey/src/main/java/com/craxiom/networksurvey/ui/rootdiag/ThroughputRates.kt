package com.craxiom.networksurvey.ui.rootdiag

internal fun countPerSecond(count: Double?, windowMs: Double?): Double? {
    if (count == null || windowMs == null || !count.isFinite() || !windowMs.isFinite()) return null
    if (count < 0.0 || windowMs <= 0.0) return null
    return (count * 1_000.0 / windowMs).takeIf { it.isFinite() }
}

/** RBs per second from an average per transport block and its scheduling window. */
internal fun rbPerSecond(rbAverage: Double?, transmissions: Double?, windowMs: Double?): Double? {
    if (rbAverage == null || transmissions == null || windowMs == null) return null
    if (!rbAverage.isFinite() || !transmissions.isFinite() || !windowMs.isFinite()) return null
    if (rbAverage < 0.0 || transmissions < 0.0 || windowMs <= 0.0) return null
    return (rbAverage * transmissions * 1_000.0 / windowMs).takeIf { it.isFinite() }
}
