package com.craxiom.networksurvey.ui.bandlock

import android.content.Context
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.MyLocation
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Router
import androidx.compose.material.icons.rounded.SettingsInputAntenna
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.craxiom.networksurvey.R
import com.craxiom.networksurvey.ui.common.AppDialog
import com.craxiom.networksurvey.ui.main.appbar.TitleBar
import com.craxiom.networksurvey.ui.rootdiag.RootDiagStatus
import com.craxiom.networksurvey.ui.rootdiag.RootDiagViewModel
import com.craxiom.networksurvey.ui.rootdiag.SimSelection
import com.craxiom.networksurvey.ui.theme.LocalInterfaceStyle
import com.craxiom.networksurvey.util.FramePerformanceDiagnostics
import androidx.compose.ui.res.stringResource
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.LinearProgressIndicator
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.TabRowWithContour
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.basic.TextFieldDefaults
import top.yukonga.miuix.kmp.theme.MiuixTheme

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BandLockScreen(
    rootDiag: RootDiagViewModel,
    onBack: () -> Unit,
    model: BandLockViewModel,
    openRadioInfo: (Context) -> Boolean = { SystemRadioInfo.open(it) },
) {
    val context = LocalContext.current
    val state by model.state.collectAsStateWithLifecycle()
    val qmi by model.qmi.collectAsStateWithLifecycle()
    val selectedSim by SimSelection.target.collectAsStateWithLifecycle()
    LaunchedEffect(selectedSim, state.busy, qmi.busy) {
        if (!state.busy && !qmi.busy) model.selectSim(selectedSim)
    }
    val interfaceStyle = LocalInterfaceStyle.current
    DisposableEffect(model) {
        onDispose { model.releaseSession() }
    }
    LaunchedEffect(state.profile) { rootDiag.updateBandLockProfile(state.profile) }
    DisposableEffect(Unit) {
        FramePerformanceDiagnostics.tag("band_lock")
        onDispose { FramePerformanceDiagnostics.tag("") }
    }
    var radio by rememberSaveable { mutableStateOf(LockRadio.Lte) }
    var target by rememberSaveable { mutableStateOf(LockTarget.Bands) }
    var advanced by rememberSaveable { mutableStateOf(false) }
    var preferDiag by rememberSaveable { mutableStateOf(false) }
    val lockScroll = rememberLazyListState()
    val advancedScroll = rememberLazyListState()
    var networkMode by rememberSaveable { mutableStateOf(state.appliedMode ?: LockNetworkMode.Auto) }
    var deployment by remember(selectedSim, qmi.nrPreference) { mutableStateOf(qmi.nrPreference?.deployment) }
    LaunchedEffect(advanced, selectedSim, qmi.sim, qmi.nrChecked, qmi.busy, state.busy) {
        if (advanced && !qmi.nrChecked && qmi.sim == selectedSim.slot && !state.busy && !qmi.busy) {
            model.checkNrMode()
        }
    }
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
    var formSim by rememberSaveable { mutableStateOf("${selectedSim.topology}:${selectedSim.slot}:${selectedSim.subscriptionId}") }
    LaunchedEffect(selectedSim) {
        val key = "${selectedSim.topology}:${selectedSim.slot}:${selectedSim.subscriptionId}"
        if (formSim != key) {
            lteBands = ""; nrBands = ""; lteChannel = ""; nrChannel = ""
            ltePci = ""; nrPci = ""; nrBand = ""
            pending = null
            networkMode = LockNetworkMode.Auto
            formSim = key
        }
    }
    val consoleValid = runCatching { BandLockCommand.console(consoleText) }.getOrNull()
    val serving by rememberBandLockServingCell(rootDiag.signal, radio)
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
            modifier = Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)
                .wrapContentWidth(Alignment.CenterHorizontally).widthIn(max = 600.dp),
            state = if (advanced) advancedScroll else lockScroll,
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(interfaceStyle.sectionSpacing),
        ) {
            item("backend") {
                LockCard(
                    stringResource(R.string.lock_connection),
                    Icons.Rounded.Router,
                    action = {
                        LockIconButton(R.string.lock_refresh, Icons.Rounded.Refresh, !busy) {
                            model.checkPreferred(
                                preferDiag = preferDiag,
                                collectorRunning = rootDiag.signal.value.status == RootDiagStatus.Running,
                                beforeDiag = rootDiag::acquireBandLockDiag,
                                afterDiag = rootDiag::releaseBandLockDiag,
                            )
                        }
                    },
                ) {
                    TabRowWithContour(
                        tabs = listOf(stringResource(R.string.lock_backend_qmi), stringResource(R.string.lock_backend_diag)),
                        selectedTabIndex = if (preferDiag) 1 else 0,
                        onTabSelected = { if (!busy) preferDiag = it == 1 },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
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
                        }), style = MaterialTheme.typography.bodyMedium,
                            color = if ((showDiag && state.availability == LockAvailability.Unavailable) ||
                                (!showDiag && qmi.availability == LockAvailability.Unavailable)) MaterialTheme.colorScheme.error
                            else MaterialTheme.colorScheme.onSurfaceVariant)
                        if (qmi.sim in 1..2) {
                            Text(stringResource(R.string.lock_target_sim, qmi.sim),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.primary)
                        }
                        if (advanced) Text(model.device, style = MaterialTheme.typography.bodyMedium)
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
                    if (advanced && showDiag && state.availability == LockAvailability.Ready &&
                        (state.channel.isNotEmpty() || state.caps.isNotEmpty())) {
                        Text(
                            stringResource(R.string.lock_channel_caps,
                                BandLockSessionPolicy.displayChannel(state.channel).ifEmpty { "-" },
                                capsLine(state.caps)),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (advanced && showDiag) Text(stringResource(R.string.lock_scope), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (state.result != null || qmi.result != null) HorizontalDivider()
                    state.result?.let { Text(stringResource(it), style = MaterialTheme.typography.bodyMedium) }
                    qmi.result?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                }
            }

            if (!advanced) {
                item("lock-target") {
                    LockCard(stringResource(R.string.lock_target_title), Icons.Rounded.Tune) {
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
                        HorizontalDivider()
                        if (target != LockTarget.Bands) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(stringResource(R.string.lock_current_cell), style = MaterialTheme.typography.bodyMedium)
                                    Text(serving?.let {
                                        listOfNotNull(
                                            radioLabel,
                                            it.band.takeIf { band -> band > 0 }?.let { band ->
                                                "${if (radio == LockRadio.Lte) "B" else "n"}$band"
                                            },
                                            "ARFCN ${it.channel}", "PCI ${it.pci}",
                                        ).joinToString(" · ")
                                    } ?: stringResource(R.string.lock_current_unavailable),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                LockIconButton(R.string.lock_use_current_cell, Icons.Rounded.MyLocation,
                                    !busy && serving != null) {
                                    serving?.let {
                                        if (radio == LockRadio.Lte) {
                                            lteChannel = it.channel.toString()
                                            ltePci = it.pci.toString()
                                        } else {
                                            nrChannel = it.channel.toString()
                                            nrPci = it.pci.toString()
                                            nrBand = it.band.takeIf { band -> band > 0 }?.toString().orEmpty()
                                        }
                                    }
                                }
                            }
                        }
                        if (target == LockTarget.Bands) {
                            val presets = if (radio == LockRadio.Lte) listOf(1, 3, 5, 8, 28, 41) else listOf(1, 3, 28, 41, 77, 78, 79)
                            val selected = runCatching {
                                BandLockCommand.apply(radio, LockTarget.Bands, bands, "", "", scs).arguments[1].split(",")
                            }.getOrDefault(emptyList())
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                presets.chunked(4).forEach { row ->
                                    Row(
                                        Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        row.forEach { band ->
                                            val text = band.toString()
                                            LockBandOption(
                                                label = "${if (radio == LockRadio.Lte) "B" else "n"}$band",
                                                selected = text in selected,
                                                enabled = !busy,
                                                modifier = Modifier.weight(1f),
                                            ) {
                                                val next = selected.toMutableSet().apply { if (!add(text)) remove(text) }
                                                    .sortedBy(String::toInt).joinToString(",")
                                                if (radio == LockRadio.Lte) lteBands = next else nrBands = next
                                            }
                                        }
                                        repeat(4 - row.size) { Spacer(Modifier.weight(1f)) }
                                    }
                                }
                            }
                            LockInputField(
                                bands, { if (radio == LockRadio.Lte) lteBands = it else nrBands = it },
                                label = stringResource(R.string.lock_band_list),
                                enabled = !busy,
                                isError = bands.isNotBlank() && command == null,
                                errorText = stringResource(R.string.lock_band_range, radio.maxBand),
                            )
                        } else {
                            if (target == LockTarget.Cell) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    if (radio == LockRadio.Nr) {
                                        LockNumberField(
                                            nrBand, { nrBand = it }, stringResource(R.string.lock_nr_band),
                                            !busy, 1, 512, Modifier.weight(1f),
                                        )
                                    } else {
                                        LockNumberField(
                                            lteChannel, { lteChannel = it }, "EARFCN",
                                            !busy, 0, radio.maxChannel, Modifier.weight(1f),
                                        )
                                    }
                                    LockNumberField(
                                        pci, { if (radio == LockRadio.Lte) ltePci = it else nrPci = it },
                                        "PCI", !busy, 0, radio.maxPci, Modifier.weight(1f),
                                    )
                                }
                            }
                            if (target == LockTarget.Frequency || radio == LockRadio.Nr) {
                                LockNumberField(channel, { if (radio == LockRadio.Lte) lteChannel = it else nrChannel = it },
                                    if (radio == LockRadio.Lte) "EARFCN" else "NR-ARFCN", !busy,
                                    if (radio == LockRadio.Lte) 0 else 1, radio.maxChannel)
                            }
                            if (radio == LockRadio.Nr) {
                                Text("SCS · kHz", style = MaterialTheme.typography.bodyMedium)
                                val spacings = listOf(15, 30, 60, 120)
                                TabRowWithContour(
                                    tabs = spacings.map(Int::toString),
                                    selectedTabIndex = spacings.indexOf(scs),
                                    onTabSelected = { if (!busy) scs = spacings[it] },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                        val applyLabel = stringResource(R.string.lock_apply)
                        val hasBackup = if (radio == LockRadio.Lte) state.lteBackup else state.nrBackup
                        val backupHint = if (radio == LockRadio.Lte) state.lteBackupHint else state.nrBackupHint
                        val restoreLabel = stringResource(when {
                            target != LockTarget.Bands -> R.string.lock_clear
                            diagControls -> R.string.lock_restore_bands
                            else -> R.string.lock_qmi_restore_bands
                        })
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Button(
                                onClick = { pending = command; confirmation = "$applyLabel · $targetLabel\n$summary" },
                                enabled = !busy && command != null,
                                modifier = Modifier.weight(1f).heightIn(min = 52.dp),
                                colors = ButtonDefaults.buttonColorsPrimary(),
                                insideMargin = PaddingValues(horizontal = 8.dp, vertical = 14.dp),
                            ) {
                                LockButtonContent(Icons.Rounded.Lock, applyLabel)
                            }
                            Button(
                                onClick = { pending = restore; confirmation = "$restoreLabel · $radioLabel · $targetLabel" },
                                enabled = !busy,
                                modifier = Modifier.weight(1f).heightIn(min = 52.dp),
                                insideMargin = PaddingValues(horizontal = 8.dp, vertical = 14.dp),
                            ) {
                                LockButtonContent(Icons.Rounded.LockOpen, restoreLabel)
                            }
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
                    val selectedNr = deployment.takeIf { networkMode == LockNetworkMode.Nr }
                    val nrLabels = listOf("SA + NSA", stringResource(R.string.lock_sa_only), stringResource(R.string.lock_nsa_only))
                    val modeValue = if (selectedNr != null) nrLabels[selectedNr.ordinal] else if (networkMode == LockNetworkMode.Auto) {
                        stringResource(R.string.lock_mode_auto)
                    } else networkMode.argument.uppercase()
                    LockCard(stringResource(R.string.lock_network_mode), Icons.Rounded.SettingsInputAntenna) {
                        TabRowWithContour(
                            tabs = listOf(stringResource(R.string.lock_mode_auto), "LTE", "NR"),
                            selectedTabIndex = networkMode.ordinal,
                            onTabSelected = { if (!busy) networkMode = LockNetworkMode.entries[it] },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        if (networkMode == LockNetworkMode.Nr) {
                            if (selectedNr != null) {
                                Text(stringResource(R.string.lock_nr_deployment))
                                TabRowWithContour(
                                    tabs = nrLabels,
                                    selectedTabIndex = selectedNr.ordinal,
                                    onTabSelected = { if (!busy) deployment = NrDeployment.entries[it] },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            } else if (qmi.nrChecked) {
                                Button(onClick = model::checkNrMode, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                                    Text(stringResource(R.string.lock_nr_retry))
                                }
                            }
                        }
                        Button(
                            { pending = BandLockCommand.mode(networkMode).copy(deployment = selectedNr); confirmation = "$modeLabel · $modeValue" },
                            Modifier.fillMaxWidth(), enabled = !busy,
                        ) { LockButtonContent(Icons.Rounded.SettingsInputAntenna, modeLabel) }
                        Button(
                                onClick = {
                                    if (!openRadioInfo(context)) {
                                        Toast.makeText(context, R.string.lock_radio_info_missing, Toast.LENGTH_LONG).show()
                                    }
                                },
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !busy,
                        ) {
                            LockButtonContent(Icons.Rounded.Info, stringResource(R.string.lock_radio_info_open))
                        }
                    }
                }
                item("console") {
                    val consoleRunLabel = stringResource(R.string.lock_console_run)
                    LockCard(stringResource(R.string.lock_console_title), Icons.Rounded.Terminal) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            LockInputField(
                                consoleText, { consoleText = it },
                                label = stringResource(R.string.lock_console_placeholder),
                                enabled = !busy,
                                modifier = Modifier.weight(1f),
                                isError = consoleText.isNotBlank() && consoleValid == null,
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
                item("log") {
                    LockCard(
                        stringResource(R.string.lock_execution_log),
                        Icons.Rounded.Terminal,
                        action = {
                            LockIconButton(R.string.lock_clear_log, Icons.Rounded.DeleteOutline, !busy) {
                                model.clearLog()
                                model.qmiClearLog()
                            }
                        },
                    ) {
                        SelectionContainer {
                            Text((qmi.log + state.log).ifEmpty { stringResource(R.string.lock_log_empty) },
                                Modifier.fillMaxWidth(),
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace)
                        }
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
                    collectorRunning = rootDiag.signal.value.status == RootDiagStatus.Running,
                    onModemRestartRequested = rootDiag::recoverAfterModemRestart,
                    beforeDiag = rootDiag::acquireBandLockDiag,
                    afterDiag = rootDiag::releaseBandLockDiag,
                )
            },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(confirmation)
                val viaQmi = action.deployment != null ||
                    (action.standaloneMode() == LockNetworkMode.Auto && qmi.nrPreference != null)
                val chosen = if (viaQmi) LockBackend.Qmi else backendFor(action)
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
                    collectorRunning = rootDiag.signal.value.status == RootDiagStatus.Running,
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
private fun LockNumberField(
    value: String, onChange: (String) -> Unit, label: String, enabled: Boolean,
    min: Int, max: Int, modifier: Modifier = Modifier,
) {
    LockInputField(value, onChange, label, enabled, modifier = modifier,
        isError = value.isNotEmpty() && (!value.matches(Regex("[0-9]+")) || value.toIntOrNull()?.let { it in min..max } != true),
        errorText = "$min–$max",
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
}

@Composable
private fun LockCard(
    title: String,
    icon: ImageVector,
    action: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val style = LocalInterfaceStyle.current
    val colors = MaterialTheme.colorScheme
    Card(
        Modifier.fillMaxWidth(),
        cornerRadius = style.cardRadius,
        colors = CardDefaults.defaultColors(
            color = MiuixTheme.colorScheme.surfaceContainer,
            contentColor = colors.onSurface,
        ),
    ) {
        Column(
            Modifier.padding(style.cardPadding),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Icon(icon, null, Modifier.size(22.dp), tint = colors.primary)
                Spacer(Modifier.width(10.dp))
                Text(
                    title, Modifier.weight(1f).semantics { heading() },
                    style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                )
                action?.invoke()
            }
            content()
        }
    }
}

@Composable
private fun LockBandOption(label: String, selected: Boolean, enabled: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(12.dp)
    Box(
        modifier.clip(shape)
            .background(if (selected) colors.primaryContainer else colors.surfaceVariant)
            .border(1.dp, if (selected) colors.primary.copy(alpha = 0.5f) else Color.Transparent, shape)
            .toggleable(selected, enabled = enabled, role = Role.Checkbox) { onClick() }
            .heightIn(min = 48.dp).padding(horizontal = 4.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label, style = MaterialTheme.typography.labelLarge,
            color = (if (selected) colors.onPrimaryContainer else colors.onSurfaceVariant)
                .copy(alpha = if (enabled) 1f else 0.5f),
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
        )
    }
}

@Suppress("DEPRECATION")
@Composable
private fun LockInputField(
    value: String,
    onChange: (String) -> Unit,
    label: String,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    isError: Boolean = false,
    errorText: String = label,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
) {
    val colors = MaterialTheme.colorScheme
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        TextField(
            value = value,
            onValueChange = onChange,
            modifier = Modifier.fillMaxWidth().semantics { if (isError) error(errorText) },
            label = label,
            enabled = enabled,
            singleLine = true,
            cornerRadius = 12.dp,
            keyboardOptions = keyboardOptions,
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
            colors = TextFieldDefaults.textFieldColors(
                backgroundColor = colors.surfaceVariant,
                labelColor = if (isError) colors.error else colors.onSurfaceVariant,
                borderColor = if (isError) colors.error else colors.primary,
            ),
        )
        if (isError) Text(
            errorText, Modifier.padding(horizontal = 12.dp),
            style = MaterialTheme.typography.bodySmall, color = colors.error,
        )
    }
}

@Composable
private fun LockButtonContent(icon: ImageVector, label: String) {
    CompositionLocalProvider(
        androidx.compose.material3.LocalContentColor provides top.yukonga.miuix.kmp.theme.LocalContentColor.current,
    ) {
        Icon(icon, null, Modifier.size(18.dp))
        Spacer(Modifier.width(6.dp))
        Text(label, style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center)
    }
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
