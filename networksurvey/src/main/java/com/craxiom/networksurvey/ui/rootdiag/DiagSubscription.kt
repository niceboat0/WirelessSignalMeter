package com.craxiom.networksurvey.ui.rootdiag

import org.json.JSONObject

/** Zero means the collector did not identify the subscription. */
internal fun JSONObject.diagSim(): Int = optInt("sim").takeIf { it in 1..2 } ?: 0

internal fun JSONObject.sameDiagSim(other: JSONObject): Boolean = diagSim() == other.diagSim()

internal fun nasSessionKey(nr: Boolean, data: JSONObject): String {
    val id = data.optInt(if (nr) "psi" else "linked_ebi", data.optInt("ebi", -1))
    return "${data.diagSim()}:$id"
}

internal fun nasSessionLabel(key: String, nr: Boolean): String {
    val sim = key.substringBefore(':').toIntOrNull() ?: 0
    val session = "${if (nr) "PSI" else "EBI"} ${key.substringAfter(':')}"
    return if (sim > 0) "SIM $sim · $session" else session
}
