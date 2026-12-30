package com.craxiom.networksurvey.uecap.rate

/** How sure we are that a default matches the live network. */
enum class DefaultConfidence { HIGH, MEDIUM, LOW }

/** Duplexing a band is assumed to use in mainland China when the live cell's SIB1 is not known. */
sealed interface CnBandDefault {
    val confidence: DefaultConfidence
    /** Short public source the default rests on. */
    val source: String

    /** Time share for [direction]: 1.0 for FDD. */
    fun timeShare(direction: LinkDirection): Double

    data class NrFdd(
        val scsKhz: Int,
        override val confidence: DefaultConfidence,
        override val source: String,
    ) : CnBandDefault {
        override fun timeShare(direction: LinkDirection) = 1.0
    }

    data class NrTdd(
        val profile: NrTddProfile,
        override val confidence: DefaultConfidence,
        override val source: String,
    ) : CnBandDefault {
        override fun timeShare(direction: LinkDirection) = profile.share(direction)
    }

    data class LteFdd(override val confidence: DefaultConfidence, override val source: String) : CnBandDefault {
        override fun timeShare(direction: LinkDirection) = 1.0
    }

    data class LteTdd(
        val config: LteTddConfig,
        override val confidence: DefaultConfidence,
        override val source: String,
    ) : CnBandDefault {
        /** Subframe share only; the TBS-exact figure comes from [LtePeakRate] with [config]. */
        override fun timeShare(direction: LinkDirection): Double {
            val sf = config.subframes
            return if (direction == LinkDirection.UPLINK) sf.count { it == 'U' } / 10.0
            else (sf.count { it == 'D' } + sf.count { it == 'S' } * config.dwptsPrbFactor) / 10.0
        }
    }
}

/**
 * Default frame structures for mainland-China bands, used for "按帧型折算" peak rates until the
 * user picks another one or the live cell's SIB1 is available. Every entry names its public
 * source; nothing here is taken from other apps' tables.
 *
 * Sources:
 *  - 中国广电 5G 手机白皮书 (2025): n41 按 5ms 单周期 DDDDDDDSUU、特殊时隙 6:4:4；n78、n79 按
 *    2.5ms 双周期 DDDSUDDSUU、特殊时隙 10:2:2 计算理论峰值。
 *  - YD/T 3929 修改单表 7: 2.6GHz 5ms 单周期必选；3.5GHz 2.5ms+2.5ms 双周期必选；4.9GHz 行业网
 *    另有 2.5ms 单周期 DSUUU / DDSUU。
 *  - 中国移动泛终端白皮书 (2025): n28 必选 30MHz、15kHz。
 *  - 《LTE 移动网络规划与优化》: D/E 频段配置 2 + 特殊时隙 10:2:2；F 频段 3:9:2 (与 TD-SCDMA 共存时期)。
 */
object TddDefaultsCn {
    private const val CBN_2025 = "中国广电 5G 手机白皮书 2025"
    private const val CMCC_TERMINAL = "中国移动泛终端白皮书 2025"
    private const val LTE_BOOK = "《LTE 移动网络规划与优化》"

    /** n41: 5 ms single period, 30 kHz, S = 6:4:4. DL 74.3 %, UL 20 %. */
    val N41 = NrTddProfile("DDDDDDDSUU", 6, 4, 4, scsKhz = 30, periodUs = 5000)

    /** n78 / n79: 2.5 + 2.5 ms dual period, 30 kHz, S = 10:2:2. DL 64.3 %, UL 30 %. */
    val DUAL_2P5MS = NrTddProfile("DDDSUDDSUU", 10, 2, 2, scsKhz = 30, periodUs = 5000)

    private val nr: Map<Int, CnBandDefault> = mapOf(
        41 to CnBandDefault.NrTdd(N41, DefaultConfidence.HIGH, "$CBN_2025; YD/T 3929"),
        78 to CnBandDefault.NrTdd(DUAL_2P5MS, DefaultConfidence.HIGH, "$CBN_2025; YD/T 3929"),
        79 to CnBandDefault.NrTdd(DUAL_2P5MS, DefaultConfidence.MEDIUM, "$CBN_2025; 行业网可能为 DSUUU/DDSUU"),
        28 to CnBandDefault.NrFdd(15, DefaultConfidence.HIGH, "$CMCC_TERMINAL; $CBN_2025"),
        1 to CnBandDefault.NrFdd(15, DefaultConfidence.HIGH, "工信部频率许可 (FDD)"),
        3 to CnBandDefault.NrFdd(15, DefaultConfidence.HIGH, "工信部频率许可 (FDD)"),
        8 to CnBandDefault.NrFdd(15, DefaultConfidence.HIGH, "工信部频率许可 (FDD)"),
    )

    private val lte: Map<Int, CnBandDefault> = mapOf(
        38 to CnBandDefault.LteTdd(LteTddConfig(2, 7), DefaultConfidence.HIGH, LTE_BOOK),
        40 to CnBandDefault.LteTdd(LteTddConfig(2, 7), DefaultConfidence.HIGH, LTE_BOOK),
        41 to CnBandDefault.LteTdd(LteTddConfig(2, 7), DefaultConfidence.HIGH, LTE_BOOK),
        // F band 3:9:2 dates from TD-SCDMA coexistence; prefer the live SIB1 when it is known.
        39 to CnBandDefault.LteTdd(LteTddConfig(2, 5), DefaultConfidence.LOW, LTE_BOOK),
        1 to CnBandDefault.LteFdd(DefaultConfidence.HIGH, "FDD"),
        3 to CnBandDefault.LteFdd(DefaultConfidence.HIGH, "FDD"),
        5 to CnBandDefault.LteFdd(DefaultConfidence.HIGH, "FDD"),
        8 to CnBandDefault.LteFdd(DefaultConfidence.HIGH, "FDD"),
    )

    /** Default for NR band n[band], or null when we have no public basis for one. */
    fun nr(band: Int): CnBandDefault? = nr[band]

    /** Default for LTE band B[band], or null when we have no public basis for one. */
    fun lte(band: Int): CnBandDefault? = lte[band]
}
