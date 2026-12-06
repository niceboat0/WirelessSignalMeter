package com.craxiom.networksurvey.ui.deviceinfo

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import com.craxiom.networksurvey.deviceinfo.PrivilegedPhoneInfo
import com.craxiom.networksurvey.util.DeviceSoc
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** One SIM slot. Identifiers stay null when neither the public API nor root returned them. */
internal data class SimSlotInfo(
    val slot: Int,
    val subscriptionId: Int?,
    val simState: String,
    val carrierName: String = "",
    val displayName: String = "",
    val mcc: String = "",
    val mnc: String = "",
    val countryIso: String = "",
    val registeredPlmn: String = "",
    val registeredOperator: String = "",
    val dataNetwork: String = "",
    val imei: String? = null,
    val imeiSv: String? = null,
    val meid: String? = null,
    val imsi: String? = null,
    val iccid: String? = null,
    val msisdn: String? = null,
)

internal data class PhoneInfo(
    val manufacturer: String,
    val brand: String,
    val model: String,
    val device: String,
    val product: String,
    val hardware: String,
    val soc: String,
    val android: String,
    val securityPatch: String,
    val buildId: String,
    val incremental: String,
    val fingerprint: String,
    val kernel: String,
    val baseband: String,
    val bootloader: String,
)

internal sealed interface RootRead {
    data object Pending : RootRead
    data object Ok : RootRead
    data class Failed(val reason: String) : RootRead
}

internal data class DeviceInfoSnapshot(
    val phone: PhoneInfo,
    val sims: List<SimSlotInfo>,
    val root: RootRead,
    val rootErrors: List<String> = emptyList(),
)

/** What the root helper printed: identifiers per slot, plus its error lines. */
internal data class PrivilegedOutput(
    val uid: Int?,
    val slots: Map<Int, Map<String, String>>,
    val errors: List<String>,
)

internal object PrivilegedOutputParser {
    private val slotKey = Regex("""^sim\.(\d+)\.([a-z]+)$""")

    fun parse(text: String): PrivilegedOutput {
        var uid: Int? = null
        val slots = mutableMapOf<Int, MutableMap<String, String>>()
        val errors = mutableListOf<String>()
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            val split = line.indexOf('=')
            if (split <= 0) continue
            val key = line.substring(0, split)
            val value = line.substring(split + 1).trim()
            when {
                key == "uid" -> uid = value.toIntOrNull()
                key.startsWith("error.") -> errors += "${key.removePrefix("error.")}: $value"
                else -> slotKey.matchEntire(key)?.let { match ->
                    if (value.isNotEmpty()) {
                        val slot = match.groupValues[1].toIntOrNull()?.takeIf { it in 0..7 }
                        if (slot != null) slots.getOrPut(slot) { mutableMapOf() }[match.groupValues[2]] = value
                    }
                }
            }
        }
        return PrivilegedOutput(uid, slots, errors)
    }
}

internal object DeviceInfoReader {
    internal fun readPublic(context: Context): DeviceInfoSnapshot = DeviceInfoSnapshot(
        phoneInfo(),
        publicSims(safeRead { context.getSystemService(TelephonyManager::class.java) },
            safeRead { context.getSystemService(SubscriptionManager::class.java) }),
        RootRead.Pending,
    )

    suspend fun read(context: Context, initial: DeviceInfoSnapshot): DeviceInfoSnapshot = withContext(Dispatchers.IO) {
        val sims = initial.sims
        val apk = context.applicationInfo.sourceDir
        val (root, output) = runPrivileged(apk, sims)
        val merged = if (output == null) sims else sims.map { sim ->
            val values = output.slots[sim.slot].orEmpty()
            sim.copy(
                imei = values["imei"] ?: sim.imei,
                imeiSv = values["imeisv"] ?: sim.imeiSv,
                meid = values["meid"] ?: sim.meid,
                imsi = values["imsi"] ?: sim.imsi,
                iccid = values["iccid"] ?: sim.iccid,
                msisdn = values["msisdn"] ?: sim.msisdn,
            )
        }
        initial.copy(sims = merged, root = root, rootErrors = output?.errors.orEmpty())
    }

    private fun phoneInfo() = PhoneInfo(
        manufacturer = Build.MANUFACTURER,
        brand = Build.BRAND,
        model = Build.MODEL,
        device = Build.DEVICE,
        product = Build.PRODUCT,
        hardware = Build.HARDWARE,
        soc = safeRead { DeviceSoc.model }.orEmpty(),
        android = "${Build.VERSION.RELEASE}（API ${Build.VERSION.SDK_INT}）",
        securityPatch = Build.VERSION.SECURITY_PATCH,
        buildId = Build.DISPLAY,
        incremental = Build.VERSION.INCREMENTAL,
        fingerprint = Build.FINGERPRINT,
        kernel = System.getProperty("os.version").orEmpty(),
        baseband = safeRead { Build.getRadioVersion() }.orEmpty(),
        bootloader = Build.BOOTLOADER,
    )

    @SuppressLint("MissingPermission")
    internal fun publicSims(telephony: TelephonyManager?, subscriptions: SubscriptionManager?): List<SimSlotInfo> {
        if (telephony == null) return emptyList()
        val active = safeRead { subscriptions?.activeSubscriptionInfoList }.orEmpty()
            .filter { safeRead { it.simSlotIndex }?.let { slot -> slot in 0..7 } == true }
        val reported = safeRead { telephony.activeModemCount } ?: safeRead { telephony.phoneCount } ?: 0
        val slotCount = maxOf(reported, (active.maxOfOrNull { it.simSlotIndex } ?: -1) + 1).coerceIn(0, 8)
        return (0 until slotCount).map { slot ->
            val info = active.firstOrNull { it.simSlotIndex == slot }
            val simState = simStateName(runCatching { telephony.getSimState(slot) }.getOrDefault(TelephonyManager.SIM_STATE_UNKNOWN))
            if (info == null) {
                SimSlotInfo(slot, null, simState, imei = publicImei(telephony, slot))
            } else {
                val scoped = safeRead { telephony.createForSubscriptionId(info.subscriptionId) }
                SimSlotInfo(
                    slot = slot,
                    subscriptionId = info.subscriptionId,
                    simState = simState,
                    carrierName = safeRead { info.carrierName?.toString() }.orEmpty(),
                    displayName = safeRead { info.displayName?.toString() }.orEmpty(),
                    mcc = safeRead { info.mccString }.orEmpty(),
                    mnc = safeRead { info.mncString }.orEmpty(),
                    countryIso = safeRead { info.countryIso }.orEmpty().uppercase(),
                    registeredPlmn = safeRead { scoped?.networkOperator }.orEmpty(),
                    registeredOperator = safeRead { scoped?.networkOperatorName }.orEmpty(),
                    dataNetwork = safeRead { scoped?.dataNetworkType?.let(::networkTypeName) }.orEmpty(),
                    imei = publicImei(telephony, slot),
                    imsi = safeRead { scoped?.subscriberId }?.takeIf { it.isNotBlank() },
                    iccid = safeRead { info.iccId }?.takeIf { it.isNotBlank() },
                )
            }
        }
    }

    /** Only privileged or carrier apps get these on Android 10+; root fills them in. */
    @SuppressLint("MissingPermission", "HardwareIds")
    private fun publicImei(telephony: TelephonyManager, slot: Int): String? =
        safeRead { telephony.getImei(slot) }?.takeIf { it.isNotBlank() }

    private suspend fun runPrivileged(apk: String, sims: List<SimSlotInfo>): Pair<RootRead, PrivilegedOutput?> {
        if (sims.isEmpty()) return RootRead.Failed("没有 SIM 卡槽") to null
        if (!File(apk).isFile) return RootRead.Failed("找不到安装包") to null
        val targets = sims.joinToString(" ") { "${it.slot}:${it.subscriptionId ?: -1}" }
        val command = "CLASSPATH=${quote(apk)} exec app_process /system/bin " +
            "${PrivilegedPhoneInfo::class.java.name} $targets"
        return PrivilegedPhoneReader().read(command)
    }

    private fun quote(value: String) = "'" + value.replace("'", "'\\''") + "'"

    private fun simStateName(state: Int) = when (state) {
        TelephonyManager.SIM_STATE_ABSENT -> "未插卡"
        TelephonyManager.SIM_STATE_PIN_REQUIRED -> "需要 PIN"
        TelephonyManager.SIM_STATE_PUK_REQUIRED -> "需要 PUK"
        TelephonyManager.SIM_STATE_NETWORK_LOCKED -> "网络锁定"
        TelephonyManager.SIM_STATE_READY -> "就绪"
        TelephonyManager.SIM_STATE_NOT_READY -> "未就绪"
        TelephonyManager.SIM_STATE_PERM_DISABLED -> "已永久停用"
        TelephonyManager.SIM_STATE_CARD_IO_ERROR -> "卡读写错误"
        TelephonyManager.SIM_STATE_CARD_RESTRICTED -> "卡受限"
        else -> "未知"
    }

    private fun networkTypeName(type: Int) = when (type) {
        TelephonyManager.NETWORK_TYPE_NR -> "NR"
        TelephonyManager.NETWORK_TYPE_LTE -> "LTE"
        TelephonyManager.NETWORK_TYPE_IWLAN -> "IWLAN"
        TelephonyManager.NETWORK_TYPE_HSPAP, TelephonyManager.NETWORK_TYPE_HSPA,
        TelephonyManager.NETWORK_TYPE_HSDPA, TelephonyManager.NETWORK_TYPE_HSUPA,
        TelephonyManager.NETWORK_TYPE_UMTS -> "WCDMA"
        TelephonyManager.NETWORK_TYPE_TD_SCDMA -> "TD-SCDMA"
        TelephonyManager.NETWORK_TYPE_GSM, TelephonyManager.NETWORK_TYPE_EDGE,
        TelephonyManager.NETWORK_TYPE_GPRS -> "GSM"
        TelephonyManager.NETWORK_TYPE_UNKNOWN -> "无"
        else -> "类型 $type"
    }
}

private inline fun <T> safeRead(block: () -> T): T? = try {
    block()
} catch (_: RuntimeException) {
    null
}
