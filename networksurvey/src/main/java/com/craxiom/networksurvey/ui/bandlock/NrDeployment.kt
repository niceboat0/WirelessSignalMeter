package com.craxiom.networksurvey.ui.bandlock

import kotlinx.coroutines.delay

internal enum class NrDeployment(val code: Int, val rat: String) {
    Both(0, "lte-nr"), Sa(2, "nr"), Nsa(1, "lte-nr");

    companion object {
        fun fromCode(code: Int?) = entries.firstOrNull { it.code == code }
    }
}

internal data class NrPreference(val deployment: NrDeployment, val samsung: Boolean = false)

internal class NrDeploymentController(
    private val run: suspend (List<String>) -> QmiLockOutcome,
    private val samsung: suspend (NrDeployment?) -> NrDeployment?,
    private val report: (String) -> Unit,
    private val pause: suspend (Long) -> Unit = { delay(it) },
) {
    var verified: NrPreference? = null
        private set
    var probeResult: QmiLockOutcome? = null
        private set
    // Only a missing deployment field (or no QMI transport) permits the old RAT path.
    // Unknown values, bind failures and timeouts must not trigger an NR-only write.
    val legacyModeAllowed: Boolean get() = probeResult?.let { reply ->
        !reply.simBindFailed && (reply.verdict == "unavailable" ||
            (reply.accepted && !reply.output.contains("nr_mode=")))
    } == true
    private val deploymentPattern = Regex("""(?m)^QMI bands nr_mode=(?:both|sa|nsa)\(([012])\)$""")
    private val ratPattern = Regex("""(?m)^QMI bands mode_pref=0x([0-9a-fA-F]{4})$""")

    private fun String.deployment() = NrDeployment.fromCode(
        deploymentPattern.find(this)?.groupValues?.get(1)?.toIntOrNull()
    )

    suspend fun read(afterRestart: Boolean = false, preferSamsung: Boolean = false): NrPreference? {
        repeat(if (afterRestart) 5 else 1) { attempt ->
            if (attempt > 0) pause(1000)
            val reply = run(QmiLockCommand.probe())
            probeResult = reply
            report("probe attempt=$attempt verdict=${reply.verdict} bind_failed=${reply.simBindFailed} legacy_allowed=$legacyModeAllowed")
            if (reply.accepted) {
                val mode = reply.output.deployment()
                if (preferSamsung || mode == null) {
                    samsung(null)?.let { return NrPreference(it, true) }
                }
                return mode?.let { NrPreference(it) }
            }
        }
        return null
    }

    suspend fun apply(pref: NrPreference, automatic: Boolean): QmiLockOutcome {
        verified = null
        val mode = pref.deployment
        val rat = if (automatic) "auto" else mode.rat
        val expected = when (rat) { "auto" -> 255; "nr" -> 64; else -> 80 }
        var viaSamsung = pref.samsung
        val failed = QmiLockOutcome(1, "", "unverified", true)
        if (!viaSamsung) {
            val result = run(listOf("nr-mode", mode.code.toString(), rat))
            report("set mode=$mode rat=$rat verdict=${result.verdict} error=${result.errorCode}")
            // Never issue a second write after a transport timeout or a failed SIM bind.
            if (!result.accepted) {
                if (result.verdict != "rejected" || result.simBindFailed || samsung(null) == null) return result
                viaSamsung = true
            }
        }
        if (viaSamsung) {
            val result = run(listOf("mode", rat))
            if (!result.accepted) return result
            val actual = samsung(mode)
            report("samsung_set mode=$mode rat=$rat read=$actual")
            if (actual == null) return failed
        }
        repeat(3) { attempt ->
            if (attempt > 0) pause(450)
            val reply = run(QmiLockCommand.probe())
            if (reply.simBindFailed) return reply
            if (reply.accepted) {
                val actual = if (viaSamsung) samsung(null) else reply.output.deployment()
                val mask = ratPattern.find(reply.output)?.groupValues?.get(1)?.toIntOrNull(16)
                report("verify attempt=$attempt samsung=$viaSamsung requested=$mode actual=$actual rat=$mask expected=$expected")
                if (actual == mode && mask == expected) {
                    verified = NrPreference(mode, viaSamsung)
                    return reply
                }
            }
        }
        report("unverified mode=$mode rat=$rat")
        return failed
    }
}
