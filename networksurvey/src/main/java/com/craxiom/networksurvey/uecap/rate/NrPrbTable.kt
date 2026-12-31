package com.craxiom.networksurvey.uecap.rate

/**
 * 3GPP TS 38.101-1 Table 5.3.2-1 (FR1): maximum transmission bandwidth configuration N_RB per
 * channel bandwidth and subcarrier spacing. Null where the table says N/A.
 * Checked against ETSI TS 138 101-1 V17.20.0 and V19.3.1 (3 and 7 MHz added in Rel-19).
 */
object NrPrbTable {
    private val fr1: Map<Int, Map<Int, Int>> = mapOf(
        15 to mapOf(
            3 to 15, 5 to 25, 7 to 35, 10 to 52, 15 to 79, 20 to 106, 25 to 133, 30 to 160,
            35 to 188, 40 to 216, 45 to 242, 50 to 270,
        ),
        30 to mapOf(
            5 to 11, 10 to 24, 15 to 38, 20 to 51, 25 to 65, 30 to 78, 35 to 92, 40 to 106,
            45 to 119, 50 to 133, 60 to 162, 70 to 189, 80 to 217, 90 to 245, 100 to 273,
        ),
        60 to mapOf(
            10 to 11, 15 to 18, 20 to 24, 25 to 31, 30 to 38, 35 to 44, 40 to 51, 45 to 58,
            50 to 65, 60 to 79, 70 to 93, 80 to 107, 90 to 121, 100 to 135,
        ),
    )

    /** N_RB for an FR1 carrier, or null when the bandwidth / SCS pair is not defined. */
    fun fr1(bandwidthMhz: Int, scsKhz: Int): Int? = fr1[scsKhz]?.get(bandwidthMhz)
}
