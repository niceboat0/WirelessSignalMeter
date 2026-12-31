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
    /** Functions linked into the active configfs configuration (`configs/b.1`), comma separated. */
    val gadgetFunctions: String = "",
    /** Controller the configfs gadget is bound to; blank when unbound or unreadable. */
    val udc: String = "",
    /** The app's configfs fallback is in place (its backup file exists). */
    val configfsFallback: Boolean = false,
) {
    val rooted: Boolean get() = uid == 0
    /**
     * The diag function is bound on the USB gadget right now: either the USB
     * HAL / init reports it in `sys.usb.state`, or configfs itself links a diag
     * function into a configuration that is bound to a controller (#124: on
     * gadget-HAL devices the property and the gadget can disagree).
     */
    val diagActive: Boolean get() = UsbDiagPort.hasDiag(state) || gadgetDiagBound
    val gadgetDiagBound: Boolean get() = udc.isNotBlank() && UsbDiagPort.hasGadgetDiag(gadgetFunctions)
}

/**
 * What one switch script printed (#124): the attempt events (`try=`,
 * `seen=`, `lost=`, `rewritten=`, ...), the per-second timeline
 * (label|sys.usb.config|sys.usb.state|configfs functions|UDC) and the USB
 * related properties. Written to the diagnostic journal so a failed attempt
 * on a reporter's phone shows what the system did.
 */
internal data class UsbDiagTrace(
    val exitCode: Int?,
    val events: List<String>,
    val timeline: List<String>,
    val env: Map<String, String>,
) {
    /** Value `sys.usb.config` was changed to by someone else after diag appeared, if any. */
    val rewrittenTo: String? get() = events.lastOrNull { it.startsWith("rewritten=") }?.substringAfter('=')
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

    const val FALLBACK_CONFIG = "diag,adb"
    const val DEFAULT_RESTORE_CONFIG = "adb"
    val enableCandidates: List<String> = listOf(PRIMARY_CONFIG, FALLBACK_CONFIG)
    /** Xiaomi 14 (houji): the full composition with `dpl` first, then the generic ones. */
    val xiaomiCandidates: List<String> = listOf(XIAOMI_CONFIG, PRIMARY_CONFIG, FALLBACK_CONFIG)

    /**
     * Seconds diag must stay bound after it first appears before opening is
     * reported as done (#124: the port showed up for a few seconds and then
     * disappeared, and the app had already said it was open).
     */
    const val WATCH_SECONDS = 8

    /** Exit codes of [enableScript]. */
    const val EXIT_APPLIED = 0
    const val EXIT_NO_ROOT = 1
    const val EXIT_NOT_APPLIED = 2
    const val EXIT_REVERTED = 3
    const val EXIT_APPLIED_CONFIGFS = 4

    /** Where the configfs fallback keeps the gadget layout it replaced (root-only file). */
    const val CFS_BACKUP = "/data/local/tmp/wsm-usb-diag-configfs.bak"

    fun enableTimeoutMs(candidates: Int): Long =
        ((candidates + 1) * (SETTLE_SECONDS + WATCH_SECONDS + 3) + SETTLE_SECONDS + 15) * 1_000L

    /** Seconds a switch script waits for `sys.usb.state` to follow `sys.usb.config`. */
    const val SETTLE_SECONDS = 10
    const val PROBE_TIMEOUT_MS = 10_000L
    const val SWITCH_TIMEOUT_MS = (SETTLE_SECONDS + 15) * 1_000L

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

    /** configfs function directory names: `ffs.diag` (diag-router), `diag.diag` (kernel diagchar). */
    fun hasGadgetDiag(functions: String): Boolean =
        functions(functions).any { it.startsWith("ffs.diag") || it.startsWith("diag.") }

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
    fun enableApplied(probe: UsbDiagProbe): Boolean = probe.rooted && probe.diagActive

    /** Closing succeeded once diag is gone from the bound functions. */
    fun disableApplied(probe: UsbDiagProbe): Boolean =
        probe.rooted && probe.state.isNotBlank() && !hasDiag(probe.state) && !probe.gadgetDiagBound

    fun probeScript(): String = listOf(PATH_PRELUDE, REPORT).joinToString("\n")

    /**
     * One root session for a whole "open" action (#124). Every `su` start makes
     * Magisk show its "granted" notice, so the candidates, the verification,
     * the restore and the optional configfs fallback all run in this script.
     *
     * For each candidate it sets `sys.usb.config`, waits up to
     * [SETTLE_SECONDS] for diag to be bound (in `sys.usb.state` or in the
     * configfs gadget), then keeps watching for [WATCH_SECONDS]. Only a binding
     * that survives the watch counts. Each second is printed as a `tl=` line
     * (label|sys.usb.config|sys.usb.state|configfs functions|UDC) for the
     * diagnostic journal.
     *
     * When diag appeared and then `sys.usb.config` was rewritten by someone
     * else, the script stops and leaves the system's value alone
     * ([EXIT_REVERTED]); it never takes down a port the system is managing.
     * Otherwise the previous configuration ([restore]) is put back, and on
     * USB gadget HAL devices (`vendor.usb.use_gadget_hal=1`) diag-router's
     * `ffs.diag` is linked into configfs directly as a last resort
     * ([EXIT_APPLIED_CONFIGFS]); the replaced layout is saved to [CFS_BACKUP]
     * so [disableScript] can put it back.
     */
    fun enableScript(
        candidates: List<String>,
        restore: String,
        persist: Boolean,
        persistRestore: String? = null,
        configfsFallback: Boolean = true,
    ): String {
        require(candidates.isNotEmpty() && candidates.all { isSafeConfig(it) }) { "unsafe usb config" }
        require(isSafeConfig(restore) && !hasDiag(restore)) { "unsafe restore config" }
        require(persistRestore == null || isSafeConfig(persistRestore)) { "unsafe persist config" }
        val lines = mutableListOf(
            PATH_PRELUDE,
            "u=\$(id -u)",
            "[ \"\$u\" = 0 ] || { echo \"uid=\$u\"; exit $EXIT_NO_ROOT; }",
            GADGET_FUNCS,
            HELPERS,
            ENV_REPORT,
            "snap start",
            "seen=0; rewritten=",
            "for target in ${candidates.joinToString(" ")}; do",
            "    echo \"try=\$target\"",
            "    setprop sys.usb.config \"\$target\" || { echo \"setprop_failed=\$target\"; continue; }",
            "    i=0; up=0",
            "    while [ \"\$i\" -lt $SETTLE_SECONDS ]; do",
            "        sleep 1; i=\$((i + 1)); snap \"\$target#\$i\"",
            "        if has_diag; then up=1; break; fi",
            "    done",
            "    [ \"\$up\" = 1 ] || { echo \"never=\$target\"; continue; }",
            "    seen=1; echo \"seen=\$target@\$i\"",
            "    j=0; kept=1",
            "    while [ \"\$j\" -lt $WATCH_SECONDS ]; do",
            "        sleep 1; j=\$((j + 1)); snap \"\$target+\$j\"",
            "        has_diag || { kept=0; break; }",
            "    done",
            "    if [ \"\$kept\" = 1 ]; then",
            if (persist) "        setprop persist.sys.usb.config \"\$target\" || true" else "        :",
            "        echo \"applied=\$target\"",
            REPORT.prependIndent("        "),
            "        exit $EXIT_APPLIED",
            "    fi",
            "    echo \"lost=\$target@\$j\"",
            "    now=\$(getprop sys.usb.config)",
            "    if [ \"\$now\" != \"\$target\" ]; then rewritten=\$now; echo \"rewritten=\$now\"; break; fi",
            "done",
            "if [ -n \"\$rewritten\" ]; then",
            REPORT.prependIndent("    "),
            "    exit $EXIT_REVERTED",
            "fi",
            "setprop sys.usb.config '$restore' || true",
            "i=0",
            "while [ \"\$i\" -lt $SETTLE_SECONDS ]; do",
            "    sleep 1; i=\$((i + 1)); snap \"restore#\$i\"",
            "    [ \"\$(getprop sys.usb.state)\" = '$restore' ] && break",
            "done",
            if (persist && persistRestore != null) "setprop persist.sys.usb.config '$persistRestore' || true" else ":",
        )
        if (configfsFallback) lines += CONFIGFS_FALLBACK
        lines += listOf("echo restored=1", REPORT, "exit $EXIT_NOT_APPLIED")
        return lines.joinToString("\n")
    }

    /**
     * Closes the port in one root session: undoes the configfs fallback when
     * its backup exists, otherwise sets `sys.usb.config` back to [target].
     */
    fun disableScript(target: String, persistTarget: String? = null): String {
        require(isSafeConfig(target)) { "unsafe usb config" }
        require(persistTarget == null || isSafeConfig(persistTarget)) { "unsafe persist config" }
        return listOf(
            PATH_PRELUDE,
            "u=\$(id -u)",
            "[ \"\$u\" = 0 ] || { echo \"uid=\$u\"; exit $EXIT_NO_ROOT; }",
            GADGET_FUNCS,
            HELPERS,
            "if [ -f $CFS_BACKUP ]; then",
            "    cfs_restore",
            "    sleep 2; snap cfs_restore",
            "else",
            "    setprop sys.usb.config '$target' || echo \"setprop_failed=$target\"",
            "    i=0",
            "    while [ \"\$i\" -lt $SETTLE_SECONDS ]; do",
            "        sleep 1; i=\$((i + 1)); s=\$(getprop sys.usb.state); snap \"off#\$i\"",
            "        [ \"\$s\" = '$target' ] && break",
            "        case \",\$s,\" in *,diag,*|*,diag_*|,,|,none,) ;; *) break ;; esac",
            "    done",
            if (persistTarget != null) "    [ \"\$s\" = '$target' ] && setprop persist.sys.usb.config '$persistTarget' || true" else "    :",
            "fi",
            REPORT,
        ).joinToString("\n")
    }

    /** What one switch script printed, for the diagnostic journal. */
    fun trace(text: String, exitCode: Int?): UsbDiagTrace {
        val timeline = mutableListOf<String>()
        val events = mutableListOf<String>()
        val env = linkedMapOf<String, String>()
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            val split = line.indexOf('=')
            if (split <= 0) continue
            val key = line.substring(0, split)
            val value = line.substring(split + 1)
            when {
                key == "tl" -> if (timeline.size < MAX_TIMELINE) timeline += value
                key.startsWith("env_") -> env[key.removePrefix("env_")] = value
                key in TRACE_EVENTS -> if (events.size < MAX_TIMELINE) events += "$key=$value"
            }
        }
        return UsbDiagTrace(exitCode, events, timeline, env)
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
            gadgetFunctions = values["cfs"].orEmpty(),
            udc = values["udc"].orEmpty(),
            configfsFallback = values["cfs_fallback"] == "1",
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
    private const val MAX_TIMELINE = 120
    private val TRACE_EVENTS = setOf(
        "try", "never", "seen", "lost", "rewritten", "applied", "setprop_failed", "restored",
        "cfs_try", "cfs_skip", "cfs_applied", "cfs_lost", "cfs_restored",
    )

    /**
     * Reads the configfs gadget. Magisk may run `su` in the app's mount
     * namespace; `/proc/1/root` reaches init's namespace if `/config` is not
     * visible there.
     */
    private val GADGET_FUNCS = listOf(
        "G=/config/usb_gadget/g1",
        "[ -d \"\$G\" ] || G=/proc/1/root/config/usb_gadget/g1",
        "gadget_funcs() {",
        "    f=",
        "    for l in \"\$G\"/configs/b.1/*; do",
        "        [ -L \"\$l\" ] || continue",
        "        t=\$(readlink \"\$l\"); f=\"\$f,\${t##*/}\"",
        "    done",
        "    echo \"\${f#,}\"",
        "}",
    ).joinToString("\n")

    private val REPORT = listOf(
        "echo \"uid=\$(id -u)\"",
        "echo \"config=\$(getprop sys.usb.config)\"",
        "echo \"persist=\$(getprop persist.sys.usb.config)\"",
        "echo \"state=\$(getprop sys.usb.state)\"",
        "echo \"hardware=\$(getprop ro.hardware)\"",
        "echo \"platform=\$(getprop ro.board.platform)\"",
        "echo \"soc=\$(getprop ro.soc.manufacturer)\"",
        "if [ -e /dev/diag ]; then echo devdiag=1; else echo devdiag=0; fi",
        GADGET_FUNCS,
        "echo \"cfs=\$(gadget_funcs)\"",
        "echo \"udc=\$(cat \"\$G/UDC\" 2>/dev/null)\"",
        "if [ -f $CFS_BACKUP ]; then echo cfs_fallback=1; else echo cfs_fallback=0; fi",
    ).joinToString("\n")

    private val HELPERS = listOf(
        "has_diag() {",
        "    case \",\$(getprop sys.usb.state),\" in *,diag,*|*,diag_*) return 0 ;; esac",
        "    [ -n \"\$(cat \"\$G/UDC\" 2>/dev/null)\" ] || return 1",
        "    case \",\$(gadget_funcs),\" in *,ffs.diag*|*,diag.*) return 0 ;; esac",
        "    return 1",
        "}",
        "snap() { echo \"tl=\$1|\$(getprop sys.usb.config)|\$(getprop sys.usb.state)|\$(gadget_funcs)|\$(cat \"\$G/UDC\" 2>/dev/null)\"; }",
        "cfs_restore() {",
        "    [ -f $CFS_BACKUP ] || return 1",
        "    udc=\$(sed -n 's/^udc=//p' $CFS_BACKUP)",
        "    vid=\$(sed -n 's/^vid=//p' $CFS_BACKUP)",
        "    pid=\$(sed -n 's/^pid=//p' $CFS_BACKUP)",
        "    echo '' > \"\$G/UDC\" 2>/dev/null; sleep 1",
        "    for l in \"\$G\"/configs/b.1/*; do [ -L \"\$l\" ] && rm \"\$l\"; done",
        "    sed -n 's/^link=//p' $CFS_BACKUP | while IFS= read -r e; do",
        "        (cd \"\$G/configs/b.1\" && ln -s \"\${e#*:}\" \"\${e%%:*}\")",
        "    done",
        "    [ -n \"\$vid\" ] && echo \"\$vid\" > \"\$G/idVendor\"",
        "    [ -n \"\$pid\" ] && echo \"\$pid\" > \"\$G/idProduct\"",
        "    [ -n \"\$udc\" ] && echo \"\$udc\" > \"\$G/UDC\"",
        "    rm -f $CFS_BACKUP",
        "    echo cfs_restored=1",
        "}",
    ).joinToString("\n")

    /** Properties that decide how the USB composition is applied on Qualcomm builds. */
    private val ENV_REPORT = listOf(
        "vendor.usb.use_gadget_hal", "sys.usb.configfs", "vendor.usb.configfs", "persist.vendor.usb.config",
        "vendor.usb.config", "sys.usb.controller", "vendor.usb.controller", "vendor.usb.diag.func.name",
        "init.svc.vendor.diag-router", "init.svc.vendor.usb-gadget-hal", "sys.usb.ffs.ready",
        "ro.build.version.incremental", "ro.product.device",
    ).joinToString("\n") { "echo \"env_$it=\$(getprop $it)\"" } +
        "\necho \"env_gadget=\$G\"\necho \"env_ffs_diag=\$([ -d \"\$G/functions/ffs.diag\" ] && echo 1 || echo 0)\""

    /**
     * Last resort on gadget-HAL devices: link diag-router's `ffs.diag` (plus
     * `ffs.adb`) into `configs/b.1` with the Qualcomm 05C6:901D ids that the
     * PC DIAG driver binds to, after saving the replaced layout.
     */
    private val CONFIGFS_FALLBACK = listOf(
        "if [ \"\$(getprop vendor.usb.use_gadget_hal)\" = 1 ] && [ -d \"\$G/functions/ffs.diag\" ] && [ ! -f $CFS_BACKUP ]; then",
        "    udc=\$(cat \"\$G/UDC\" 2>/dev/null)",
        "    [ -n \"\$udc\" ] || udc=\$(getprop vendor.usb.controller)",
        "    [ -n \"\$udc\" ] || udc=\$(getprop sys.usb.controller)",
        "    [ -n \"\$udc\" ] || udc=\$(ls /sys/class/udc 2>/dev/null | head -n 1)",
        "    if [ -n \"\$udc\" ]; then",
        "        echo cfs_try=1",
        "        {",
        "            echo \"udc=\$udc\"",
        "            echo \"vid=\$(cat \"\$G/idVendor\")\"",
        "            echo \"pid=\$(cat \"\$G/idProduct\")\"",
        "            for l in \"\$G\"/configs/b.1/*; do [ -L \"\$l\" ] && echo \"link=\${l##*/}:\$(readlink \"\$l\")\"; done",
        "        } > $CFS_BACKUP",
        "        chmod 600 $CFS_BACKUP",
        "        echo '' > \"\$G/UDC\" 2>/dev/null; sleep 1",
        "        for l in \"\$G\"/configs/b.1/*; do [ -L \"\$l\" ] && rm \"\$l\"; done",
        "        ln -s \"\$G/functions/ffs.diag\" \"\$G/configs/b.1/f1\"",
        "        [ -d \"\$G/functions/ffs.adb\" ] && ln -s \"\$G/functions/ffs.adb\" \"\$G/configs/b.1/f2\"",
        "        echo 0x05C6 > \"\$G/idVendor\"; echo 0x901D > \"\$G/idProduct\"",
        "        echo \"\$udc\" > \"\$G/UDC\"",
        "        i=0; up=0",
        "        while [ \"\$i\" -lt $SETTLE_SECONDS ]; do",
        "            sleep 1; i=\$((i + 1)); snap \"cfs#\$i\"",
        "            if has_diag; then up=1; break; fi",
        "        done",
        "        j=0; kept=\$up",
        "        while [ \"\$kept\" = 1 ] && [ \"\$j\" -lt $WATCH_SECONDS ]; do",
        "            sleep 1; j=\$((j + 1)); snap \"cfs+\$j\"",
        "            has_diag || kept=0",
        "        done",
        "        if [ \"\$kept\" = 1 ]; then",
        "            echo cfs_applied=1",
        REPORT.prependIndent("            "),
        "            exit $EXIT_APPLIED_CONFIGFS",
        "        fi",
        "        echo \"cfs_lost=\$up@\$j\"",
        "        cfs_restore",
        "    else",
        "        echo cfs_skip=no_udc",
        "    fi",
        "else",
        "    echo cfs_skip=1",
        "fi",
    ).joinToString("\n")

}
