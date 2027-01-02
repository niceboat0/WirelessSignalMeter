package com.craxiom.networksurvey.ui

import com.craxiom.networksurvey.util.SignalGrade
import kotlin.math.roundToInt

/*
 * The indoor track is drawn by ui/indoor/IndoorCanvas (live and replay); the track itself is
 * built by indoor/IndoorTrack. What stays here is the RSRP colour shared with the map page.
 */

internal fun cqtRsrpColor(rsrpDbm: Double?): Int =
    if (rsrpDbm != null && rsrpDbm in -160.0..-20.0) {
        android.graphics.Color.parseColor(SignalGrade.hexOf(SignalGrade.fromRsrp(rsrpDbm.roundToInt())))
    } else 0xFF9E9E9E.toInt()
