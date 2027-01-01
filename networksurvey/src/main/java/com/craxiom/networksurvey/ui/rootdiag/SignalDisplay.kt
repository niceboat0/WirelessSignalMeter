package com.craxiom.networksurvey.ui.rootdiag

import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs
import kotlin.math.round

internal data class AntennaSinr(val index: Int, val db: Double)

/** Chains actually present in this sample. Missing keys are antennas the mask did not report. */
internal fun antennaSinr(data: JSONObject?): List<AntennaSinr> {
    if (data == null) return emptyList()
    return (0..3).mapNotNull { rx ->
        val key = "sinr_rx$rx"
        if (!data.has(key) || data.isNull(key)) return@mapNotNull null
        val value = data.optDouble(key)
        if (!value.isFinite()) return@mapNotNull null
        AntennaSinr(rx, value)
    }
}

internal fun antennaSinrText(chain: AntennaSinr): Pair<String, String> =
    "SINR Rx${chain.index}" to String.format(Locale.ROOT, "%.1f dB", chain.db)

internal fun readHeadlineSinr(data: JSONObject?, lteRrcSinr: Double?): Double? =
    data?.optDouble("sinr", Double.NaN)?.takeIf { it.isFinite() }
        ?: lteRrcSinr?.takeIf { it.isFinite() }

/**
 * A frequency value with exactly one "MHz": a bare number gets the unit, a value that already ends in MHz
 * (the formatted serving-cell field) is left as it is. Blank or unavailable values give null.
 */
internal fun mhzDisplayText(value: String?): String? {
    val text = value?.trim()?.takeUnless { it.isEmpty() || it == SIGNAL_UNAVAILABLE || it == "—" } ?: return null
    return if (text.endsWith("MHz", ignoreCase = true)) text else "$text MHz"
}

/**
 * Bandwidths already decoded as MHz. Values outside 1.4..400 are not shown.
 * Distinct sources that disagree are both shown; equal values stay one number.
 * This does not reinterpret a raw field as an enum or a PRB count.
 */
internal fun bandwidthMhzText(candidates: List<Double?>): String? {
    val usable = ArrayList<Double>()
    for (value in candidates) {
        if (value == null || !value.isFinite() || value !in 1.4..400.0) continue
        val key = round(value * 10.0).toInt()
        if (usable.none { round(it * 10.0).toInt() == key }) usable += value
    }
    if (usable.isEmpty()) return null
    fun format(value: Double) = if (abs(value - value.toInt()) < 0.05) "${value.toInt()} MHz"
        else String.format(Locale.ROOT, "%.1f MHz", value)
    return usable.joinToString(" · ", transform = ::format)
}
