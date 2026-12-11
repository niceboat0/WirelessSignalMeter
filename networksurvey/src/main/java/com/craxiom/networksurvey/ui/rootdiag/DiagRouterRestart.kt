package com.craxiom.networksurvey.ui.rootdiag

/**
 * Manual "restart baseband DIAG" button (#113).
 *
 * This is the command the collector's automatic recovery used to run by itself
 * (`setprop ctl.restart vendor.diag-router`, only for a service init really
 * knows, see #97). Automatic recovery no longer restarts anything outside the
 * collector process; the user runs this from Settings when it is needed.
 */
internal object DiagRouterRestart {
    val services: List<String> = listOf("vendor.diag-router", "diag-router")
    const val TIMEOUT_MS = 15_000L

    sealed interface Outcome {
        data object NoRoot : Outcome
        /** init has no diag-router service (kernel `/dev/diag` devices). */
        data object NoService : Outcome
        data object DirectDevice : Outcome
        data class Failed(val service: String, val rc: Int?) : Outcome
        data class Restarted(val service: String, val state: String) : Outcome
    }

    /**
     * `setprop ctl.restart X` exits 0 even when init has no service X, so the
     * script first looks for `init.svc.<name>` and only restarts a service
     * that exists.
     */
    fun script(): String = listOf(
        "PATH=/system/bin:/system/xbin:/vendor/bin",
        "export PATH",
        "u=\$(id -u)",
        "echo \"uid=\$u\"",
        "[ \"\$u\" = 0 ] || exit 1",
        "svc=",
        "for name in ${services.joinToString(" ")}; do",
        "    if [ -n \"\$(getprop init.svc.\$name)\" ]; then svc=\$name; break; fi",
        "done",
        "if [ -z \"\$svc\" ]; then",
        "    if [ -e /dev/diag ]; then echo transport=devnode; else echo transport=none; fi",
        "    echo service=none",
        "    exit 0",
        "fi",
        "echo \"service=\$svc\"",
        "setprop ctl.restart \"\$svc\"",
        "echo \"rc=\$?\"",
        "sleep 2",
        "echo \"state=\$(getprop init.svc.\$svc)\"",
    ).joinToString("\n")

    /** [exitCode] null means the script timed out. */
    fun parse(text: String, exitCode: Int?): Outcome {
        val values = mutableMapOf<String, String>()
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            val split = line.indexOf('=')
            if (split > 0) values[line.substring(0, split)] = line.substring(split + 1).trim()
        }
        val uid = values["uid"]?.toIntOrNull()
        if (uid != 0) return Outcome.NoRoot
        val service = values["service"].orEmpty()
        if (service.isEmpty()) return Outcome.Failed("", null)
        if (service == "none") {
            return if (values["transport"] == "devnode") Outcome.DirectDevice else Outcome.NoService
        }
        if (service !in services) return Outcome.Failed(service, null)
        val rc = values["rc"]?.toIntOrNull()
        return if (rc == 0 && exitCode != null) Outcome.Restarted(service, values["state"].orEmpty())
        else Outcome.Failed(service, rc)
    }
}
