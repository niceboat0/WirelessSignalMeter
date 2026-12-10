package com.craxiom.networksurvey.ui.rootdiag

import org.json.JSONObject
import java.io.File

/**
 * Meaning of the `sim` column of record-index.bin.
 *
 * - Current (session.json `version` 2, `sim_encoding` = [ENCODING]): 0 untagged,
 *   1/2 modem subscription.
 * - Legacy (sessions written before primary-SIM recording; no `sim_encoding` and
 *   no `recording_sim` key): 0 SIM1, 1 SIM2, 2 untagged.
 *
 * Sessions from builds that wrote `recording_sim` but still version 1 already use
 * the current encoding. An index whose session.json is missing is read as current.
 */
internal object RecordIndexSim {
    const val ENCODING = "subscription_1based"
    const val OWNER_VERSION = 2

    fun isLegacy(owner: JSONObject?): Boolean =
        owner != null && !owner.has("sim_encoding") && !owner.has("recording_sim")

    fun normalize(raw: Int, legacy: Boolean): Int = if (!legacy) raw else when (raw) {
        0 -> 1
        1 -> 2
        else -> 0
    }

    fun owner(directory: File): JSONObject? = File(directory, "session.json").takeIf { it.isFile }
        ?.let { runCatching { JSONObject(it.readText()) }.getOrNull() }

    fun isLegacy(directory: File): Boolean = isLegacy(owner(directory))
}
