package com.craxiom.networksurvey.ui.deviceinfo

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.craxiom.networksurvey.ui.common.PreferenceGroup
import com.craxiom.networksurvey.ui.main.appbar.TitleBar
import com.craxiom.networksurvey.ui.theme.LocalInterfaceStyle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Scaffold

/** 设置 › 诊断 › 设备信息：手机与 SIM 卡的基本信息，未注册网络时也能看（#98）。 */
@Composable
internal fun DeviceInfoScreen(onBack: () -> Unit) {
    val context = LocalContext.current.applicationContext
    var snapshot by remember { mutableStateOf<DeviceInfoSnapshot?>(null) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        try {
            val initial = withContext(Dispatchers.IO) { DeviceInfoReader.readPublic(context) }
            snapshot = initial
            snapshot = DeviceInfoReader.read(context, initial)
            failed = false
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
            snapshot = snapshot?.copy(root = RootRead.Failed("读取失败"))
        }
    }

    val colors = MaterialTheme.colorScheme
    Scaffold(
        containerColor = colors.background,
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = { TitleBar("设备信息", compact = true, onBackClick = onBack) },
    ) { padding ->
        val info = snapshot
        if (info == null) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                if (failed) Text("读取失败", color = colors.error) else CircularProgressIndicator()
            }
            return@Scaffold
        }
        Box(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding), contentAlignment = Alignment.TopCenter) {
            SelectionContainer {
                LazyColumn(
                    Modifier.widthIn(max = 600.dp).fillMaxSize(),
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(24.dp),
                ) {
                    item("phone") { PhoneSection(info.phone) }
                    if (info.sims.isEmpty()) item("no-sim") {
                        Text("没有检测到 SIM 卡槽", color = colors.onSurfaceVariant)
                    }
                    info.sims.forEach { sim ->
                        item("sim-${sim.slot}") { SimSection(sim, info.root) }
                    }
                    item("root") { RootNote(info) }
                }
            }
        }
    }
}

@Composable
private fun PhoneSection(phone: PhoneInfo) {
    PreferenceGroup("手机") {
        InfoRow("厂商", phone.manufacturer)
        InfoRow("品牌", phone.brand)
        InfoRow("型号", phone.model)
        InfoRow("设备代号", phone.device)
        InfoRow("产品名", phone.product)
        InfoRow("芯片", listOf(phone.soc, phone.hardware).filter { it.isNotBlank() }.distinct().joinToString(" · "))
        InfoRow("基带版本", phone.baseband)
        InfoRow("Android", phone.android)
        InfoRow("安全补丁", phone.securityPatch)
        InfoRow("版本号", phone.buildId)
        InfoRow("增量版本", phone.incremental)
        InfoRow("内核", phone.kernel)
        InfoRow("Bootloader", phone.bootloader)
        InfoRow("指纹", phone.fingerprint)
    }
}

@Composable
private fun SimSection(sim: SimSlotInfo, root: RootRead) {
    val missing = when (root) {
        RootRead.Ok -> "—"
        RootRead.Pending -> "读取中"
        is RootRead.Failed -> "需要 root"
    }
    PreferenceGroup("卡槽 ${sim.slot + 1}") {
        InfoRow("SIM 状态", sim.simState)
        InfoRow("IMEI", sim.imei ?: missing)
        sim.imeiSv?.let { InfoRow("IMEI SV", it) }
        sim.meid?.let { InfoRow("MEID", it) }
        if (sim.subscriptionId == null) return@PreferenceGroup
        InfoRow("IMSI", sim.imsi ?: missing)
        InfoRow("ICCID", sim.iccid ?: missing)
        InfoRow("本机号码", sim.msisdn ?: "—")
        InfoRow("运营商", listOf(sim.carrierName, sim.displayName).filter { it.isNotBlank() }.distinct().joinToString(" · "))
        InfoRow("MCC / MNC", if (sim.mcc.isBlank()) "" else "${sim.mcc} / ${sim.mnc}")
        InfoRow("国家", sim.countryIso)
        InfoRow("注册网络", listOf(sim.registeredPlmn, sim.registeredOperator).filter { it.isNotBlank() }
            .joinToString(" · ").ifBlank { "未注册" })
        InfoRow("数据网络", sim.dataNetwork)
        InfoRow("订阅 ID", sim.subscriptionId.toString())
    }
}

@Composable
private fun RootNote(info: DeviceInfoSnapshot) {
    val colors = MaterialTheme.colorScheme
    val text = when (val root = info.root) {
        RootRead.Pending -> return
        RootRead.Ok -> if (info.rootErrors.isEmpty()) "IMEI、IMSI、ICCID 等由 root 读取。"
        else "IMEI、IMSI、ICCID 等由 root 读取，部分接口报错：\n" + info.rootErrors.distinct().joinToString("\n")
        is RootRead.Failed -> "root 读取失败：${root.reason}。Android 10 起普通应用读不到 IMEI、IMSI、ICCID。"
    }
    Text(
        text,
        modifier = Modifier.padding(horizontal = LocalInterfaceStyle.current.cardPadding),
        style = MaterialTheme.typography.bodySmall.copy(letterSpacing = 0.sp),
        color = colors.onSurfaceVariant,
    )
}

@Composable
private fun InfoRow(label: String, value: String) {
    val style = LocalInterfaceStyle.current
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().padding(horizontal = style.cardPadding, vertical = style.parameterRowPadding + 6.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium.copy(letterSpacing = 0.sp),
            color = colors.onSurfaceVariant,
        )
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f), horizontalAlignment = Alignment.End) {
            Text(
                value.ifBlank { "—" },
                style = MaterialTheme.typography.bodyMedium.copy(letterSpacing = 0.sp),
                color = colors.onSurface,
                textAlign = TextAlign.End,
            )
        }
    }
}
