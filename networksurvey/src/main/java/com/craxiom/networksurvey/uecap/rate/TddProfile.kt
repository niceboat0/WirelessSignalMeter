package com.craxiom.networksurvey.uecap.rate

import com.craxiom.networksurvey.ui.rootdiag.lteTddPattern

/**
 * A TDD slot pattern used to scale a 38.306 / 36.213 peak rate by the share of time a link
 * direction can actually use. This scaling is not part of 38.306 §4.1.2 (whose formula is a
 * duplex-agnostic capability figure); operator white papers apply it, so callers show the
 * scaled value as "按帧型折算" next to the unscaled one.
 *
 * Counting rule (conservative, the one the Chinese operator white papers use):
 *  - downlink: every D slot, plus each S slot weighted by its DL symbols / 14;
 *  - uplink: U slots only (UL symbols in S carry SRS / PUCCH, not PUSCH data).
 *
 * @param slots one letter per slot over the whole (possibly dual) period: D, S or U.
 * @param specialDl special-slot DL symbols; [specialGuard] and [specialUl] complete the 14.
 */
data class NrTddProfile(
    val slots: String,
    val specialDl: Int,
    val specialGuard: Int,
    val specialUl: Int,
    val scsKhz: Int,
    val periodUs: Int,
) {
    init {
        require(slots.isNotEmpty() && slots.all { it == 'D' || it == 'S' || it == 'U' }) { "slots: $slots" }
        require(specialDl >= 0 && specialGuard >= 0 && specialUl >= 0 &&
            specialDl + specialGuard + specialUl == SYMBOLS_PER_SLOT) { "special slot must sum to 14" }
    }

    /** Share of time usable for PDSCH, 0..1. */
    val downlinkShare: Double
        get() = (slots.count { it == 'D' } + slots.count { it == 'S' } * specialDl / SYMBOLS_PER_SLOT.toDouble()) /
            slots.length

    /** Share of time usable for PUSCH, 0..1. */
    val uplinkShare: Double get() = slots.count { it == 'U' }.toDouble() / slots.length

    /** e.g. "DDDSUDDSUU 10:2:2". */
    val label: String get() = "$slots $specialDl:$specialGuard:$specialUl"

    fun share(direction: LinkDirection) =
        if (direction == LinkDirection.DOWNLINK) downlinkShare else uplinkShare

    companion object {
        const val SYMBOLS_PER_SLOT = 14
    }
}

enum class LinkDirection { DOWNLINK, UPLINK }

/**
 * LTE TDD uplink-downlink configuration (36.211 Table 4.2-2) and special subframe configuration
 * (36.211 Table 4.2-1), normal cyclic prefix.
 */
data class LteTddConfig(val subframeAssignment: Int, val specialSubframe: Int) {
    init {
        require(subframeAssignment in 0..6) { "subframeAssignment $subframeAssignment" }
        require(specialSubframe in 0..10) { "specialSubframe $specialSubframe" }
    }

    /** 'D', 'S' or 'U' for subframes 0..9. */
    val subframes: String get() = lteTddPattern(subframeAssignment, minOf(specialSubframe, 8))!!.frames

    val label: String get() = "配置$subframeAssignment / 特殊子帧$specialSubframe"

    /**
     * 36.213 §7.1.7: PDSCH in DwPTS is sized on max(floor(N_PRB × factor), 1) PRBs. 0.75 for
     * special subframe configurations 1-4 and 6-8, 0.375 for 9 and 10; configurations 0 and 5
     * (3-symbol DwPTS) carry no PDSCH, returned as 0.
     */
    val dwptsPrbFactor: Double
        get() = when (specialSubframe) {
            0, 5 -> 0.0
            9, 10 -> 0.375
            else -> 0.75
        }
}
