package com.craxiom.networksurvey.ui.rootdiag

import org.json.JSONObject

/** Zero means the collector did not identify the subscription. */
internal fun JSONObject.diagSim(): Int = optInt("sim").takeIf { it in 1..2 } ?: 0

internal fun JSONObject.sameDiagSim(other: JSONObject): Boolean = diagSim() == other.diagSim()

internal fun DiagRecord.matchesSelectedSim(target: SimTarget, diagnosticSim: Int): Boolean {
    if (data.has("subscription_epoch") && data.optLong("subscription_epoch") != target.epoch) return false
    // Extended DCI events carry a modem subscription ID, not an Android ID.
    val extended = data.optBoolean("dci_extended")
    if (!extended && target.subscriptionId != null && data.has("subscription_id") && !data.isNull("subscription_id")) {
        val id = data.optInt("subscription_id", -1)
        if (id >= 0) return id == target.subscriptionId
    }
    if (target.slot in 1..2 && data.has("sim_slot") && !data.isNull("sim_slot")) {
        val slot = data.optInt("sim_slot", -1)
        if (slot >= 0) return slot == target.slot - 1
    }
    val sim = data.diagSim()
    if ((extended || data.optString("dci_source") == "untagged") && sim == 0) {
        return target.count <= 1 && diagnosticSim == 0
    }
    // Untagged AP/system logs are global, never assigned using the last modem packet.
    return sim == 0 || diagnosticSim in 1..2 && sim == diagnosticSim ||
        target.count <= 1 && diagnosticSim == 0
}

internal fun nasSessionKey(nr: Boolean, data: JSONObject): String {
    val id = data.optInt(if (nr) "psi" else "linked_ebi", data.optInt("ebi", -1))
    return "${data.diagSim()}:$id"
}

internal fun nasSessionLabel(key: String, nr: Boolean): String {
    val sim = key.substringBefore(':').toIntOrNull() ?: 0
    val session = "${if (nr) "PSI" else "EBI"} ${key.substringAfter(':')}"
    return if (sim > 0) "SIM $sim · $session" else session
}
