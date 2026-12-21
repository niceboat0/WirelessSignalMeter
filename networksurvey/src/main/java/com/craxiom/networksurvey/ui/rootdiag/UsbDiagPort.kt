package com.craxiom.networksurvey.ui.rootdiag

/**
 * What `getprop` reports about the USB gadget and the SoC, read through `su`.
 * `uid` is null when the root shell printed nothing usable.
 */
internal data class UsbDiagProbe(
    val uid: Int?,
    val config: String,
    val persistConfig: String,
    val state: String,
    val hardware: String = "",
    val platform: String = "",
    val socManufacturer: String = "",
    val devDiag: Boolean = false,
) {
    val rooted: Boolean get() = uid == 0
    /** The diag function is bound on the USB gadget right now. */
    val diagActive: Boolean get() = UsbDiagPort.hasDiag(state)
}

/**
 * Pure logic for the Qualcomm USB DIAG port switch (#113): the shell scripts it
 * runs, how their output is parsed, and which configuration is restored.
 *
 * The port is opened with `setprop sys.usb.config diag,serial_cdev,rmnet,adb`
 * (the combination most Qualcomm init scripts declare for QXDM). Devices that
 * do not declare that combination keep their old `sys.usb.state`; the
 * smaller `diag,adb` combination is tried next.
 */
internal object UsbDiagPort {
    const val PRIMARY_CONFIG = "diag,serial_cdev,rmnet,adb"
    const val XIAOMI_CONFIG = "diag,serial_cdev,rmnet,dpl,adb"
    fun isXiaomi14(manufacturer: String, device: String) =
        manufacturer.equals("xiaomi", true) && device.equals("houji", true)

    // One root session for all attempts. Leave persistent USB settings alone on this device.
    fun xiaomiSwitch(restore: String): String {
        require(isSafeConfig(restore) && !hasDiag(restore))
        return listOf(
            PATH_PRELUDE,
            "[ \"\$(id -u)\" = 0 ] || exit 1",
            "for target in $XIAOMI_CONFIG $PRIMARY_CONFIG $FALLBACK_CONFIG; do",
            "    setprop sys.usb.config \"\$target\" || continue",
            "    stable=0; i=0",
            "    while [ \"\$i\" -lt $SETTLE_SECONDS ]; do",
            "        sleep 1; i=\$((i + 1))",
            "        s=\$(getprop sys.usb.state)",
            "        case \",\$s,\" in *,diag,*|*,diag_*) stable=\$((stable + 1)) ;; *) stable=0 ;; esac",
            "        if [ \"\$stable\" -ge 5 ]; then",
            REPORT,
            "            exit 0",
            "        fi",
            "    done",
            "done",
            switchScript(restore, enable = false),
            "exit 2",
        ).joinToString("\n")
    }
    const val FALLBACK_CONFIG = "diag,adb"
    const val DEFAULT_RESTORE_CONFIG = "adb"
    val enableCandidates: List<String> = listOf(PRIMARY_CONFIG, FALLBACK_CONFIG)

    /** Seconds a switch script waits for `sys.usb.state` to follow `sys.usb.config`. */
    const val SETTLE_SECONDS = 10
    const val PROBE_TIMEOUT_MS = 10_000L
    const val SWITCH_TIMEOUT_MS = (SETTLE_SECONDS + 10) * 1_000L

    private val configPattern = Regex("^[A-Za-z0-9_.]+(,[A-Za-z0-9_.]+)*$")
    private val qualcommPlatform = Regex("^(msm|sdm|sm|apq|qcs|qcm|sdx)\\d.*")
    private val qualcommCodenames = setOf(
        "kona", "lahaina", "taro", "kalama", "pineapple", "sun", "lito", "bengal", "holi",
        "trinket", "atoll", "parrot", "crow", "blair", "khaje", "monaco", "pitti", "volcano", "cliffs",
    )

    /** Only plain function lists reach a shell; anything else is rejected rather than quoted. */
    fun isSafeConfig(value: String): Boolean = value.length <= 96 && configPattern.matches(value)

    fun functions(config: String): List<String> =
        config.split(',').map { it.trim() }.filter { it.isNotEmpty() }

    /** `diag`, or a vendor variant such as `diag_mdm`. */
    fun hasDiag(config: String): Boolean =
        functions(config).any { it == "diag" || it.startsWith("diag_") }

    /** USB HALs may report the same functions in another order. */
    fun sameFunctions(a: String, b: String): Boolean {
        val left = functions(a)
        return left.isNotEmpty() && left.toSet() == functions(b).toSet()
    }

    /**
     * The configuration to put back when the port is closed: the value read
     * before it was opened, then the persistent default, then plain `adb`.
     * A value that itself carries diag would leave the port open, so it is skipped.
     */
    fun restoreTarget(saved: String?, persist: String?): String =
        listOfNotNull(saved, persist).map { it.trim() }
            .firstOrNull { isSafeConfig(it) && !hasDiag(it) }
            ?: DEFAULT_RESTORE_CONFIG

    fun isQualcomm(probe: UsbDiagProbe, buildSocManufacturer: String = ""): Boolean {
        val manufacturers = listOf(probe.socManufacturer, buildSocManufacturer).map { it.lowercase() }
        if (manufacturers.any { "qualcomm" in it || it == "qti" || it.startsWith("qti ") }) return true
        if (probe.hardware.equals("qcom", ignoreCase = true)) return true
        val platform = probe.platform.lowercase()
        if (qualcommPlatform.matches(platform) || platform in qualcommCodenames) return true
        return probe.devDiag
    }

    /** Opening succeeded only when the gadget really bound diag. */
    fun enableApplied(probe: UsbDiagProbe): Boolean = probe.rooted && hasDiag(probe.state)

    /** Closing succeeded once diag is gone from the bound functions. */
    fun disableApplied(probe: UsbDiagProbe): Boolean =
        probe.rooted && probe.state.isNotBlank() && !hasDiag(probe.state)

    fun probeScript(): String = listOf(PATH_PRELUDE, REPORT).joinToString("\n")

    /**
     * Sets `sys.usb.config` and waits up to [SETTLE_SECONDS] for
     * `sys.usb.state` to follow, then prints the same report as [probeScript].
     */
    fun switchScript(target: String, enable: Boolean, persistTarget: String? = null): String {
        require(isSafeConfig(target)) { "unsafe usb config" }
        val settled = if (enable) {
            "case \",\$s,\" in *,diag,*|*,diag_*) break ;; esac"
        } else {
            "[ \"\$s\" = '$target' ] && break\n    case \",\$s,\" in *,diag,*|*,diag_*|,,|,none,) ;; *) break ;; esac"
        }
        return listOf(
            PATH_PRELUDE,
            "u=\$(id -u)",
            "[ \"\$u\" = 0 ] || { echo \"uid=\$u\"; exit 1; }",
            "setprop sys.usb.config '$target' || echo \"setprop_rc=\$?\"",
            "i=0",
            "while [ \"\$i\" -lt $SETTLE_SECONDS ]; do",
            "    sleep 1",
            "    s=\$(getprop sys.usb.state)",
            "    $settled",
            "    i=\$((i + 1))",
            "done",
            if (persistTarget != null && enable) {
                "case \",\$s,\" in *,diag,*|*,diag_*) setprop persist.sys.usb.config '$persistTarget' || true ;; esac"
            } else if (persistTarget != null) {
                "[ \"\$s\" = '$target' ] && setprop persist.sys.usb.config '$persistTarget' || true"
            } else ":",
            REPORT,
        ).joinToString("\n")
    }

    fun parse(text: String): UsbDiagProbe {
        val values = mutableMapOf<String, String>()
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            val split = line.indexOf('=')
            if (split <= 0) continue
            values[line.substring(0, split)] = line.substring(split + 1).trim()
        }
        return UsbDiagProbe(
            uid = values["uid"]?.toIntOrNull(),
            config = values["config"].orEmpty(),
            persistConfig = values["persist"].orEmpty(),
            state = values["state"].orEmpty(),
            hardware = values["hardware"].orEmpty(),
            platform = values["platform"].orEmpty(),
            socManufacturer = values["soc"].orEmpty(),
            devDiag = values["devdiag"] == "1",
        )
    }

    /**
     * Hold persisted for one boot only: `sys.usb.config` falls back to the
     * persistent value after a reboot, so a hold from an earlier boot is stale.
     * `BOOT_COUNT` decides when both readings have it; otherwise the boot wall
     * time is compared with a tolerance for clock adjustments.
     */
    fun sameBoot(savedBootCount: Int, currentBootCount: Int, savedBootAtMs: Long, currentBootAtMs: Long): Boolean {
        if (savedBootCount >= 0 && currentBootCount >= 0) return savedBootCount == currentBootCount
        if (savedBootAtMs <= 0L || currentBootAtMs <= 0L) return false
        return kotlin.math.abs(savedBootAtMs - currentBootAtMs) <= BOOT_TIME_TOLERANCE_MS
    }

    private const val BOOT_TIME_TOLERANCE_MS = 120_000L

    private const val PATH_PRELUDE = "PATH=/system/bin:/system/xbin:/vendor/bin\nexport PATH"

    private val REPORT = listOf(
        "echo \"uid=\$(id -u)\"",
        "echo \"config=\$(getprop sys.usb.config)\"",
        "echo \"persist=\$(getprop persist.sys.usb.config)\"",
        "echo \"state=\$(getprop sys.usb.state)\"",
        "echo \"hardware=\$(getprop ro.hardware)\"",
        "echo \"platform=\$(getprop ro.board.platform)\"",
        "echo \"soc=\$(getprop ro.soc.manufacturer)\"",
        "if [ -e /dev/diag ]; then echo devdiag=1; else echo devdiag=0; fi",
    ).joinToString("\n")
}
