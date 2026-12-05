package com.craxiom.networksurvey.ui.rootdiag

/**
 * RBs per second from an average RB count per transmission and the number of
 * transmissions inside one scheduling window. Pioneer reports the same rate
 * (`pusch_rb_count_s` / `pdsch_rb_count_s`); ours stays per carrier.
 */
internal fun rbPerSecond(rbAverage: Double?, transmissions: Double?, windowMs: Double?): Double? {
    if (rbAverage == null || transmissions == null || windowMs == null) return null
    if (!rbAverage.isFinite() || !transmissions.isFinite() || !windowMs.isFinite()) return null
    if (rbAverage < 0.0 || transmissions < 0.0 || windowMs <= 0.0) return null
    return rbAverage * transmissions * 1_000.0 / windowMs
}
