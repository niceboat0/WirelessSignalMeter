package com.craxiom.networksurvey.ui.bandlock

import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.MyLocation
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.craxiom.networksurvey.R
import com.craxiom.networksurvey.ui.common.AppDialog
import top.yukonga.miuix.kmp.basic.Scaffold
import com.craxiom.networksurvey.ui.main.appbar.TitleBar
import com.craxiom.networksurvey.ui.rootdiag.DiagRecord
import com.craxiom.networksurvey.ui.rootdiag.RootDiagStatus
import com.craxiom.networksurvey.ui.rootdiag.RootDiagViewModel
import com.craxiom.networksurvey.util.FramePerformanceDiagnostics
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.delay
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.LinearProgressIndicator
import top.yukonga.miuix.kmp.basic.TabRowWithContour

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BandLockScreen(rootDiag: RootDiagViewModel, onBack: () -> Unit, model: BandLockViewModel) {
    val state by model.state.collectAsStateWithLifecycle()
    val qmi by model.qmi.collectAsStateWithLifecycle()
    val signal by rootDiag.signal.collectAsStateWithLifecycle()
    DisposableEffect(model) {
        onDispose { model.releaseSession() }
    }
    LaunchedEffect(state.profile) { rootDiag.updateBandLockProfile(state.profile) }
    DisposableEffect(Unit) {
        FramePerformanceDiagnostics.tag("band_lock")
        onDispose { FramePerformanceDiagnostics.tag("") }
    }
    val now by produceState(SystemClock.elapsedRealtime()) {
        while (true) {
            delay(1_000)
            value = SystemClock.elapsedRealtime()
        }
    }
    var radio by rememberSaveable { mutableStateOf(LockRadio.Lte) }
    var target by rememberSaveable { mutableStateOf(LockTarget.Bands) }
    var advanced by rememberSaveable { mutableStateOf(false) }
    var preferDiag by rememberSaveable { mutableStateOf(false) }
    val lockScroll = rememberLazyListState()
    val advancedScroll = rememberLazyListState()
    var networkMode by rememberSaveable { mutableStateOf(state.appliedMode ?: LockNetworkMode.Auto) }
    LaunchedEffect(state.appliedMode) { state.appliedMode?.let { networkMode = it } }
    var lteBands by rememberSaveable { mutableStateOf("") }
    var nrBands by rememberSaveable { mutableStateOf("") }
    var lteChannel by rememberSaveable { mutableStateOf("") }
    var nrChannel by rememberSaveable { mutableStateOf("") }
    var ltePci by rememberSaveable { mutableStateOf("") }
    var nrPci by rememberSaveable { mutableStateOf("") }
    var nrBand by rememberSaveable { mutableStateOf("") }
    var scs by rememberSaveable { mutableStateOf(30) }
    var pending by remember { mutableStateOf<BandLockCommand?>(null) }
    var confirmation by remember { mutableStateOf("") }
    var consoleText by rememberSaveable { mutableStateOf("") }
    val consoleValid = runCatching { BandLockCommand.console(consoleText) }.getOrNull()
    /* Hysteresis for the serving line: keep rendering the last valid record up
     * to 60 s so sparse DIAG serving heartbeats do not flash the row empty
     * every second-tick when the 15 s freshness window expires in between. */
    var heldServing by remember { mutableStateOf<DiagRecord?>(null) }
    val busy = state.busy || qmi.busy
    val legacyEnabled = !busy && (
        state.availability == LockAvailability.Ready ||
            state.availability == LockAvailability.Cached && state.profile.canLock
        )
    val bands = if (radio == LockRadio.Lte) lteBands else if (target == LockTarget.Cell) nrBand else nrBands
    val channel = if (radio == LockRadio.Lte) lteChannel else nrChannel
    val pci = if (radio == LockRadio.Lte) ltePci else nrPci
    val command = remember(radio, target, bands, channel, pci, scs) {
        runCatching { BandLockCommand.apply(radio, target, bands, channel, pci, scs) }.getOrNull()
    }
    val restore = remember(radio, target) { BandLockCommand.restore(radio, target) }
    fun backendFor(action: BandLockCommand) = preferredLockBackend(action.qmi, preferDiag)
    val diagControls = backendFor(restore) == LockBackend.Diag
    val showDiag = preferDiag
    val targetLabel = stringResource(when (target) {
        LockTarget.Bands -> R.string.lock_bands
        LockTarget.Frequency -> R.string.lock_frequency
        LockTarget.Cell -> R.string.lock_cell
    })
    val radioLabel = if (radio == LockRadio.Lte) "LTE" else "NR"
    val freshServing = signal.records.filter {
        it.type == "serving" && it.data.optString("rat") == radioLabel &&
            now - it.receivedAt in 0..15_000 && it.data.optLong("seen_age_ms", 20_001) <= 15_000
    }.maxByOrNull { it.receivedAt }?.takeIf {
        signal.status == RootDiagStatus.Running && it.data.optInt("pci", -1) in 0..radio.maxPci &&
            it.data.optInt("arfcn", -1) in 0..radio.maxChannel
    }
    if (freshServing != null) heldServing = freshServing
    val serving = freshServing?.data ?: heldServing?.takeIf {
        signal.status == RootDiagStatus.Running && it.data.optString("rat") == radioLabel &&
            now - it.receivedAt <= 60_000 &&
            it.data.optInt("pci", -1) in 0..radio.maxPci &&
            it.data.optInt("arfcn", -1) in 0..radio.maxChannel
    }?.data
    val summary = when (target) {
        LockTarget.Bands -> "$radioLabel · $bands"
        LockTarget.Frequency -> "$radioLabel · ARFCN $channel" + if (radio == LockRadio.Nr) " · $scs kHz" else ""
        LockTarget.Cell -> "$radioLabel · ARFCN $channel · PCI $pci" +
            if (radio == LockRadio.Nr) " · n$nrBand · $scs kHz" else ""
    }
    val operating = qmi.busy || state.busy && state.availability != LockAvailability.Checking
    val closeAndBack = {
        model.releaseSession()
        onBack()
    }
    BackHandler(operating) { /* Keep the active operation attached until the helper exits. */ }
    BackHandler(!operating) { closeAndBack() }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            Column {
                TitleBar(stringResource(R.string.tool_band_lock_title), compact = true,
                    onBackClick = closeAndBack.takeUnless { operating })
                TabRowWithContour(
                    tabs = listOf(stringResource(R.string.lock_tab_controls), stringResource(R.string.lock_tab_advanced)),
                    selectedTabIndex = if (advanced) 1 else 0,
                    onTabSelected = { if (!busy) advanced = it == 1 },
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                )
            }
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding),
            state = if (advanced) advancedScroll else lockScroll,
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item("backend") {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    TabRowWithContour(
                        tabs = listOf(stringResource(R.string.lock_backend_qmi), stringResource(R.string.lock_backend_diag)),
                        selectedTabIndex = if (preferDiag) 1 else 0,
                        onTabSelected = { if (!busy) preferDiag = it == 1 },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            if (advanced) Text(model.device, style = MaterialTheme.typography.titleSmall)
                            Text(stringResource(when {
                                state.busy && state.availability == LockAvailability.Checking -> R.string.lock_checking
                                busy -> R.string.lock_working
                                !showDiag && qmi.availability == LockAvailability.Ready -> R.string.lock_qmi_available
                                !showDiag && qmi.availability == LockAvailability.Unavailable -> R.string.lock_qmi_unavailable
                                !showDiag -> R.string.lock_qmi_title
                                state.availability == LockAvailability.Unchecked -> R.string.lock_unchecked
                                state.availability == LockAvailability.Cached -> R.string.lock_cached_unconfirmed
                                state.availability == LockAvailability.Ready && state.profile.level == LockSupportLevel.Verified -> R.string.lock_ready
                                state.availability == LockAvailability.Ready -> R.string.lock_probe_only
                                else -> R.string.lock_unavailable
                            }), style = MaterialTheme.typography.bodySmall,
                                color = if ((showDiag && state.availability == LockAvailability.Unavailable) ||
                                    (!showDiag && qmi.availability == LockAvailability.Unavailable)) MaterialTheme.colorScheme.error
                                else MaterialTheme.colorScheme.onSurfaceVariant)
                            if (showDiag && advanced && state.profile.reason.isNotBlank() &&
                                state.availability in setOf(LockAvailability.Ready, LockAvailability.Unavailable)) {
                                Text(stringResource(when (state.profile.reason) {
                                    "mediatek_unsupported" -> R.string.lock_reason_mediatek
                                    "exynos_unsupported" -> R.string.lock_reason_exynos
                                    "kirin_unsupported" -> R.string.lock_reason_kirin
                                    "unverified_model" -> R.string.lock_reason_unverified
                                    "no_diag_channel" -> R.string.lock_reason_no_channel
                                    "no_lock_capability" -> R.string.lock_reason_no_capability
                                    else -> R.string.lock_reason_unknown
                                }), style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        LockIconButton(R.string.lock_refresh, Icons.Rounded.Refresh, !busy) {
                            model.checkPreferred(
                                preferDiag = preferDiag,
                                collectorRunning = signal.status == RootDiagStatus.Running,
                                beforeDiag = rootDiag::acquireBandLockDiag,
                                afterDiag = rootDiag::releaseBandLockDiag,
                            )
                        }
                    }
                    if (advanced && state.availability == LockAvailability.Ready &&
                        (state.channel.isNotEmpty() || state.caps.isNotEmpty())) {
                        Text(
                            stringResource(R.string.lock_channel_caps,
                                BandLockSessionPolicy.displayChannel(state.channel).ifEmpty { "-" },
                                capsLine(state.caps)),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (advanced) Text(stringResource(R.string.lock_scope), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    state.result?.let { Text(stringResource(it), style = MaterialTheme.typography.bodyMedium) }
                    qmi.result?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                }
            }
            item("divider") { HorizontalDivider() }

            if (!advanced) {
                item("radio-target") {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        TabRowWithContour(
                            tabs = listOf("4G · LTE", "5G · NR"),
                            selectedTabIndex = radio.ordinal,
                            onTabSelected = { if (!busy) radio = LockRadio.entries[it] },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        TabRowWithContour(
                            tabs = listOf(R.string.lock_bands, R.string.lock_frequency, R.string.lock_cell)
                                .map { stringResource(it) },
                            selectedTabIndex = target.ordinal,
                            onTabSelected = { if (!busy) target = LockTarget.entries[it] },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                if (target != LockTarget.Bands) {
                    item("serving") {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(stringResource(R.string.lock_current_cell), style = MaterialTheme.typography.labelLarge)
                                Text(serving?.let {
                                    listOfNotNull(
                                        radioLabel,
                                        it.optInt("band", 0).takeIf { band -> band > 0 }?.let { band ->
                                            "${if (radio == LockRadio.Lte) "B" else "n"}$band"
                                        },
                                        "ARFCN ${it.optInt("arfcn")}", "PCI ${it.optInt("pci")}",
                                    ).joinToString(" · ")
                                } ?: stringResource(R.string.lock_current_unavailable),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            LockIconButton(R.string.lock_use_current_cell, Icons.Rounded.MyLocation,
                                !busy && serving != null) {
                                serving?.let {
                                    if (radio == LockRadio.Lte) {
                                        lteChannel = it.optInt("arfcn").toString()
                                        ltePci = it.optInt("pci").toString()
                                    } else {
                                        nrChannel = it.optInt("arfcn").toString()
                                        nrPci = it.optInt("pci").toString()
                                        nrBand = it.optInt("band", 0).takeIf { band -> band > 0 }?.toString().orEmpty()
                                    }
                                }
                            }
                        }
                    }
                }
                item("target-input") {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (target == LockTarget.Bands) {
                            val presets = if (radio == LockRadio.Lte) listOf(1, 3, 5, 8, 28, 41) else listOf(1, 3, 28, 41, 77, 78, 79)
                            val selected = runCatching {
                                BandLockCommand.apply(radio, LockTarget.Bands, bands, "", "", scs).arguments[1].split(",")
                            }.getOrDefault(emptyList())
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                presets.forEach { band ->
                                    val text = band.toString()
                                    FilterChip(text in selected, {
                                        val next = selected.toMutableSet().apply { if (!add(text)) remove(text) }
                                            .sortedBy(String::toInt).joinToString(",")
                                        if (radio == LockRadio.Lte) lteBands = next else nrBands = next
                                    }, enabled = !busy, label = { Text("${if (radio == LockRadio.Lte) "B" else "n"}$band") })
                                }
                            }
                            OutlinedTextField(
                                bands, { if (radio == LockRadio.Lte) lteBands = it else nrBands = it },
                                Modifier.fillMaxWidth(), enabled = !busy, singleLine = true,
                                isError = bands.isNotBlank() && command == null,
                                label = { Text(stringResource(R.string.lock_band_list)) },
                                placeholder = { Text(if (radio == LockRadio.Lte) "1,3,5,8,28,41" else "1,28,41,78,79") },
                                supportingText = { Text(stringResource(R.string.lock_band_range, radio.maxBand)) },
                            )
                        } else {
                            if (radio == LockRadio.Nr && target == LockTarget.Cell) {
                                LockNumberField(nrBand, { nrBand = it }, stringResource(R.string.lock_nr_band), !busy, 1, 512)
                            }
                            LockNumberField(channel, { if (radio == LockRadio.Lte) lteChannel = it else nrChannel = it },
                                if (radio == LockRadio.Lte) "EARFCN" else "NR-ARFCN", !busy,
                                if (radio == LockRadio.Lte) 0 else 1, radio.maxChannel)
                            if (target == LockTarget.Cell) LockNumberField(pci,
                                { if (radio == LockRadio.Lte) ltePci = it else nrPci = it }, "PCI", !busy, 0, radio.maxPci)
                            if (radio == LockRadio.Nr) {
                                Text("SCS", style = MaterialTheme.typography.labelLarge)
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    listOf(15, 30, 60, 120).forEach { value ->
                                        FilterChip(scs == value, { scs = value }, enabled = !busy, label = { Text("$value kHz") })
                                    }
                                }
                            }
                        }
                    }
                }
                item("lock-actions") {
                    val applyLabel = stringResource(R.string.lock_apply)
                    val hasBackup = if (radio == LockRadio.Lte) state.lteBackup else state.nrBackup
                    val backupHint = if (radio == LockRadio.Lte) state.lteBackupHint else state.nrBackupHint
                    val restoreLabel = stringResource(when {
                        target != LockTarget.Bands -> R.string.lock_clear
                        diagControls -> R.string.lock_restore_bands
                        else -> R.string.lock_qmi_restore_bands
                    })
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Button(
                            onClick = { pending = command; confirmation = "$applyLabel · $targetLabel\n$summary" },
                            enabled = !busy && command != null,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(Icons.Rounded.Lock, contentDescription = null, modifier = Modifier.padding(end = 8.dp))
                            Text(applyLabel)
                        }
                        OutlinedButton(
                            onClick = { pending = restore; confirmation = "$restoreLabel · $radioLabel · $targetLabel" },
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(Icons.Rounded.LockOpen, contentDescription = null, modifier = Modifier.padding(end = 8.dp))
                            Text(restoreLabel)
                        }
                        if (!preferDiag && restore.qmi == null) {
                            Text(stringResource(R.string.lock_diag_only_hint),
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (target == LockTarget.Bands && diagControls) Text(
                            stringResource(when (BandLockVerification.backupCaption(
                                state.availability, radio, hasBackup, backupHint,
                            )) {
                                BackupCaption.CachedHint -> R.string.lock_backup_cached
                                BackupCaption.NeedsRecheck -> R.string.lock_cached_unconfirmed
                                BackupCaption.Confirmed -> R.string.lock_backup_available
                                BackupCaption.Needed -> R.string.lock_backup_needed
                            }),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            } else {
                item("network-mode") {
                    val modeLabel = stringResource(R.string.lock_apply_mode)
                    val modeValue = if (networkMode == LockNetworkMode.Auto) {
                        stringResource(R.string.lock_mode_auto)
                    } else networkMode.argument.uppercase()
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(stringResource(R.string.lock_network_mode), style = MaterialTheme.typography.titleSmall)
                        TabRowWithContour(
                            tabs = listOf(stringResource(R.string.lock_mode_auto), "LTE", "NR"),
                            selectedTabIndex = networkMode.ordinal,
                            onTabSelected = { if (!busy) networkMode = LockNetworkMode.entries[it] },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedButton(
                            { pending = BandLockCommand.mode(networkMode); confirmation = "$modeLabel · $modeValue" },
                            Modifier.fillMaxWidth(), enabled = !busy,
                        ) { Text(modeLabel) }
                    }
                }
                item("console") {
                    val consoleRunLabel = stringResource(R.string.lock_console_run)
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        HorizontalDivider()
                        Text(stringResource(R.string.lock_console_title), style = MaterialTheme.typography.titleSmall)
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            OutlinedTextField(
                                consoleText, { consoleText = it }, Modifier.weight(1f), enabled = !busy,
                                singleLine = true, isError = consoleText.isNotBlank() && consoleValid == null,
                                label = { Text(stringResource(R.string.lock_console_placeholder)) },
                                supportingText = { Text(stringResource(R.string.lock_console_hint)) },
                            )
                            LockIconButton(R.string.lock_console_run, Icons.Rounded.Terminal,
                                legacyEnabled && consoleValid != null) {
                                consoleValid?.let {
                                    pending = it
                                    confirmation = "$consoleRunLabel · ${consoleText.trim()}"
                                }
                            }
                        }
                    }
                }
                item("log-header") {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        HorizontalDivider()
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(stringResource(R.string.lock_execution_log), Modifier.weight(1f),
                                style = MaterialTheme.typography.titleSmall)
                            LockIconButton(R.string.lock_clear_log, Icons.Rounded.DeleteOutline, !busy) {
                                model.clearLog()
                                model.qmiClearLog()
                            }
                        }
                    }
                }
                item("log-body") {
                    SelectionContainer {
                        Text((qmi.log + state.log).ifEmpty { stringResource(R.string.lock_log_empty) },
                            Modifier.fillMaxWidth().padding(bottom = 16.dp),
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace)
                    }
                }
            }
        }
    }
    pending?.let { action ->
        AppDialog(
            show = true,
            onDismissRequest = { pending = null },
            title = stringResource(R.string.lock_confirm),
            confirmText = stringResource(R.string.lock_apply),
            dismissText = stringResource(android.R.string.cancel),
            confirmEnabled = !busy,
            onConfirm = {
                pending = null
                model.runPreferred(
                    action,
                    preferDiag = preferDiag,
                    collectorRunning = signal.status == RootDiagStatus.Running,
                    onModemRestartRequested = rootDiag::recoverAfterModemRestart,
                    beforeDiag = rootDiag::acquireBandLockDiag,
                    afterDiag = rootDiag::releaseBandLockDiag,
                )
            },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(confirmation)
                val chosen = backendFor(action)
                val instant = chosen == LockBackend.Qmi
                val recorded = action.qmi?.savedBackend(qmi.backends)
                val possibleFallback = instant && action.qmi?.allowsDiagFallback() == true && action.restartsModem
                if (recorded != null && recorded != chosen) {
                    Text(
                        stringResource(
                            R.string.lock_confirm_cross_backend,
                            stringResource(if (recorded == LockBackend.Qmi) R.string.lock_backend_qmi else R.string.lock_backend_diag),
                            stringResource(if (chosen == LockBackend.Qmi) R.string.lock_backend_qmi else R.string.lock_backend_diag),
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(stringResource(when {
                    instant && action.qmi?.restoring == true && action.qmi.slot?.target == LockTarget.Bands ->
                        R.string.lock_confirm_qmi_restore_bands
                    instant && action.qmi?.restoring == true -> R.string.lock_confirm_qmi_clear
                    possibleFallback && action.modeAfterLock != null -> R.string.lock_confirm_qmi_apply
                    instant && action.modeAfterLock != null -> R.string.lock_confirm_apply_mode
                    action.modeAfterLock != null && action.restartsModem -> R.string.lock_confirm_apply_restart
                    action.modeAfterLock != null -> R.string.lock_confirm_apply_mode
                    action.restartsModem -> R.string.lock_confirm_restart
                    else -> R.string.lock_confirm_mode
                }))
                if (!instant && state.profile.level == LockSupportLevel.ProbeOnly) {
                    Text(stringResource(R.string.lock_confirm_unverified))
                }
            }
        }
    }
    qmi.pendingDiagFallback?.let { command ->
        AppDialog(
            show = true,
            onDismissRequest = model::dismissDiagFallback,
            title = stringResource(R.string.lock_qmi_diag_fallback_title),
            confirmText = stringResource(R.string.lock_qmi_diag_fallback_action),
            dismissText = stringResource(android.R.string.cancel),
            confirmEnabled = !busy,
            onConfirm = {
                model.retryPendingWithDiag(
                    collectorRunning = signal.status == RootDiagStatus.Running,
                    onModemRestartRequested = rootDiag::recoverAfterModemRestart,
                    beforeDiag = rootDiag::acquireBandLockDiag,
                    afterDiag = rootDiag::releaseBandLockDiag,
                )
            },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.lock_qmi_diag_fallback_message))
                Text(
                    command.arguments.joinToString(" "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun LockNumberField(value: String, onChange: (String) -> Unit, label: String, enabled: Boolean, min: Int, max: Int) {
    OutlinedTextField(value, onChange, Modifier.fillMaxWidth(), enabled = enabled, singleLine = true,
        isError = value.isNotEmpty() && (!value.matches(Regex("[0-9]+")) || value.toIntOrNull()?.let { it in min..max } != true),
        label = { Text(label) }, supportingText = { Text("$min–$max") },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
}

/* Short capability names for the probe card line. */
private fun shortCapName(key: String) = when (key) {
    "nv" -> "NV"
    "lte_bandpref" -> "LTE"
    "nr_band_pref" -> "NR"
    "nr_nsa_band_pref" -> "NSA"
    "cell_lock_list" -> "CELL"
    "cell_restrict" -> "LTE-FRQ"
    "nr_earfcn_lock" -> "NR-FRQ"
    "nr_pci_lock_info" -> "NR-PCI"
    else -> key
}

private fun capsLine(caps: List<Pair<String, Boolean>>): String =
    if (caps.isEmpty()) "" else caps.joinToString(" ") { (key, ok) ->
        "${shortCapName(key)}${if (ok) "\u2713" else "\u2717"}"
    }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LockIconButton(label: Int, icon: androidx.compose.ui.graphics.vector.ImageVector, enabled: Boolean, action: () -> Unit) {
    val text = stringResource(label)
    TooltipBox(TooltipDefaults.rememberPlainTooltipPositionProvider(), { PlainTooltip { Text(text) } }, rememberTooltipState()) {
        IconButton(action, enabled = enabled) { Icon(icon, contentDescription = text) }
    }
}
