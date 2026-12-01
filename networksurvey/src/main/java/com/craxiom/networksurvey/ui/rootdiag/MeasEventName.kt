package com.craxiom.networksurvey.ui.rootdiag

/**
 * L3 measurement event names in the drive-test vocabulary (walktour's
 * `NR EVENT A1..A6` / `ET_NR_EVENT_*`): the event code becomes
 * `<CODE> Event`, so a fired A3 reads as an event rather than as a config
 * message (`MeasConfig A3`). B1/B2 and the C/X/W variants follow the same
 * shape; walktour only lists A1-A6, the decoder accepts the wider set.
 */
internal object MeasEventName {
    /** `"A3"` -> `"A3 Event"`; blank or `periodical` returns null so the caller keeps its fallback. */
    fun name(code: String): String? {
        val trimmed = code.trim()
        if (!trimmed.isNotBlank() || trimmed == "periodical") return null
        return "$trimmed Event"
    }
}
