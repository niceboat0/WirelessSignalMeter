package com.craxiom.networksurvey.ui.main

import android.os.SystemClock
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.SignalCellularAlt
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.livedata.observeAsState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import com.craxiom.networksurvey.R
import com.craxiom.networksurvey.fragments.MainCellularFragment
import com.craxiom.networksurvey.ui.cellular.model.ServingCellInfo
import com.craxiom.networksurvey.ui.component.PagerSpringSpec
import com.craxiom.networksurvey.ui.common.AppBottomNavigation
import com.craxiom.networksurvey.ui.common.AppFloatingNavigation
import com.craxiom.networksurvey.ui.common.AppNavigationItem
import com.craxiom.networksurvey.ui.common.InterfaceStyleMenu
import com.craxiom.networksurvey.ui.common.collectAsStateWhenVisible
import com.craxiom.networksurvey.ui.main.appbar.AppBarAction
import com.craxiom.networksurvey.ui.main.appbar.TitleBar
import com.craxiom.networksurvey.ui.settings.SettingsScreen
import com.craxiom.networksurvey.ui.rootdiag.RootDiagStatus
import com.craxiom.networksurvey.ui.rootdiag.RootDiagViewModel
import com.craxiom.networksurvey.ui.rootdiag.DeviceCapabilities
import com.craxiom.networksurvey.ui.rootdiag.RootSignalScreen
import com.craxiom.networksurvey.ui.rootdiag.SimSelection
import com.craxiom.networksurvey.model.CellularProtocol
import com.craxiom.networksurvey.update.UpdateChecker
import com.craxiom.networksurvey.update.UpdateDialog
import com.craxiom.networksurvey.update.UpdateDownloader
import com.craxiom.networksurvey.util.FramePerformanceDiagnostics
import com.craxiom.networksurvey.util.ThemePref
import com.craxiom.networksurvey.ui.theme.LocalUiTokens
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported

private enum class HomeTab(@StringRes val title: Int, val icon: ImageVector) {
    Signal(R.string.home_signal, Icons.Rounded.SignalCellularAlt),
    Tools(R.string.home_tools, Icons.Rounded.Build),
    Settings(R.string.settings, Icons.Rounded.Settings),
}

internal val FloatingNavigationClearance = 80.dp

@Composable
fun HomeScreen(
    mainNavController: NavHostController,
    sharedViewModel: SharedViewModel,
    rootDiag: RootDiagViewModel,
) {
    // #138: registered before the tab content so sheets, dialogs and sub-pages keep back priority.
    HomeExitBackHandler(mainNavController, rootDiag)
    val pagerState = rememberPagerState { HomeTab.entries.size }
    // Signal tab's inner pager: signal page, then the signaling workbench to its right.
    val signalPagerState = rememberPagerState { SignalSwipePages.COUNT }
    val pagerScope = rememberCoroutineScope()
    /* Reading the raw pager state here would re-execute this whole body (and
     * re-measure the three kept-alive pages) on every drag frame; the derived
     * values only change when the settled page or a boundary changes. */
    val currentPage by remember { derivedStateOf { pagerState.currentPage } }
    val targetPage by remember { derivedStateOf { pagerState.targetPage } }
    LaunchedEffect(pagerState) {
        snapshotFlow { HomeTab.entries[pagerState.settledPage].name }.collect { tab ->
            FramePerformanceDiagnostics.tag("home:${tab.lowercase()}")
        }
    }

    val colors = MaterialTheme.colorScheme
    val background = colors.background

    val openMap = {
        mainNavController.currentBackStackEntry?.savedStateHandle?.set(
            ServingCellInfo.SUBSCRIPTION_KEY,
            sharedViewModel.latestServingCellInfo?.subscriptionId,
        )
        mainNavController.navigate(NavOption.TowerMap.name) { launchSingleTop = true }
    }

    val context = LocalContext.current
    val themeVersion = ThemePref.currentThemeVersion
    val floatingNavigation = remember(context, themeVersion) {
        ThemePref.isFloatingNavigationEnabled(context)
    }
    val bottomPadding = if (floatingNavigation) {
        FloatingNavigationClearance + WindowInsets.safeDrawing.asPaddingValues().calculateBottomPadding()
    } else 24.dp
    val glassEnabled = remember(context, themeVersion) {
        floatingNavigation && ThemePref.isLiquidGlassEnabled(context) && isRuntimeShaderSupported()
    }
    val backdrop = if (glassEnabled) rememberLayerBackdrop() else null
    val pendingUpdate by UpdateChecker.pendingUpdate
    pendingUpdate?.let { update ->
        UpdateDialog(
            version = update,
            onDismiss = { UpdateChecker.pendingUpdate.value = null },
            onDownload = {
                if (UpdateDownloader.download(context, update)) {
                    UpdateChecker.pendingUpdate.value = null
                }
            },
            onIgnore = {
                UpdateChecker.ignoreVersion(context, update.versionCode)
                UpdateChecker.pendingUpdate.value = null
            },
        )
    }

    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            Box(
                Modifier.fillMaxWidth().weight(1f)
                    .then(if (backdrop != null) Modifier.layerBackdrop(backdrop) else Modifier)
                    .background(background),
            ) {
                HorizontalPager(
                    state = pagerState,
                    modifier = Modifier.fillMaxSize()
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)),
                    // Keep the signal page mounted while moving to the adjacent tools page,
                    // without eagerly composing settings and its diagnostics-heavy content.
                    beyondViewportPageCount = 1,
                    overscrollEffect = null,
                ) { page ->
                    when (HomeTab.entries[page]) {
                        HomeTab.Signal -> SignalSwipeHost(
                            state = signalPagerState,
                            rootDiag = rootDiag,
                            bottomPadding = bottomPadding,
                            homeTabSettled = pagerState.settledPage == HomeTab.Signal.ordinal,
                            homeTabVisible = pagerState.settledPage == HomeTab.Signal.ordinal ||
                                currentPage == HomeTab.Signal.ordinal || targetPage == HomeTab.Signal.ordinal,
                        ) { active, visible ->
                            SignalTab(rootDiag, bottomPadding, active = active, visible = visible)
                        }
                        HomeTab.Tools -> HomeTabPage(R.string.professional_tools_title) {
                            ToolsScreen(
                                bottomPadding = bottomPadding,
                                onOpenMap = openMap,
                                onOpenTestPlans = {
                                    mainNavController.navigate(NavOption.TestPlans.name) { launchSingleTop = true }
                                },
                                onOpenDataManagement = {
                                    mainNavController.navigate(NavOption.DataManagement.name) { launchSingleTop = true }
                                },
                                onOpenBandLock = {
                                    mainNavController.navigate(NavOption.BandLock.name) { launchSingleTop = true }
                                },
                                onOpenSpeedTest = {
                                    mainNavController.navigate(NavDrawerOption.SpeedTest.name) { launchSingleTop = true }
                                },
                                onOpenSignaling = {
                                    mainNavController.navigate(NavOption.Signaling.name) { launchSingleTop = true }
                                },
                            )
                        }
                        HomeTab.Settings -> HomeTabPage(R.string.settings) {
                            SettingsScreen(
                                onNavigateToAcknowledgments = { mainNavController.navigate(NavOption.Acknowledgments.name) },
                                onNavigateToEngParams = { mainNavController.navigate(NavDrawerOption.EngineeringParams.name) },
                                onNavigateToTheme = { mainNavController.navigate(NavOption.ColorPalette.name) },
                                onNavigateToDeviceInfo = {
                                    mainNavController.navigate(NavOption.DeviceInfo.name) { launchSingleTop = true }
                                },
                                bottomContentPadding = bottomPadding,
                                rootDiag = rootDiag,
                            )
                        }
                    }
                }
            }
            if (!floatingNavigation) {
                AppBottomNavigation(
                    items = HomeTab.entries.map { AppNavigationItem(it.title, it.icon) },
                    selectedIndex = currentPage,
                    onSelected = { index ->
                        pagerScope.launch { selectHomeTab(pagerState, signalPagerState, index) }
                    },
                )
            }
        }

        if (floatingNavigation) AppFloatingNavigation(
            items = HomeTab.entries.map { AppNavigationItem(it.title, it.icon) },
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .windowInsetsPadding(
                    WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)
                )
                .padding(bottom = 8.dp),
            selectedIndex = targetPage,
            onSelected = { index ->
                pagerScope.launch { selectHomeTab(pagerState, signalPagerState, index) }
            },
            backdrop = backdrop,
        )
    }
}

private suspend fun selectHomeTab(pagerState: PagerState, signalPagerState: PagerState, index: Int) {
    if (index == HomeTab.Signal.ordinal && SignalSwipePages.resetOnTabReselect(
            pagerState.currentPage == HomeTab.Signal.ordinal, signalPagerState.currentPage)
    ) {
        signalPagerState.animateScrollToPage(SignalSwipePages.SIGNAL, animationSpec = PagerSpringSpec)
    } else {
        pagerState.animateScrollToPage(index, animationSpec = PagerSpringSpec)
    }
}

@Composable
private fun HomeTabPage(
    @StringRes title: Int,
    actions: List<AppBarAction> = emptyList(),
    content: @Composable (ScrollBehavior) -> Unit,
) {
    val scrollBehavior = MiuixScrollBehavior()
    Column(Modifier.fillMaxSize()) {
        TitleBar(
            title = stringResource(title),
            appBarActions = actions,
            // Dense styles trade the large collapsing title for rows of data.
            compact = LocalUiTokens.current.compactTitleBar,
            scrollBehavior = scrollBehavior,
            onBackClick = null,
        )
        Box(Modifier.fillMaxWidth().weight(1f).nestedScroll(scrollBehavior.nestedScrollConnection)) {
            content(scrollBehavior)
        }
    }
}

@Composable
private fun SignalTab(rootDiag: RootDiagViewModel, bottomPadding: Dp, active: Boolean, visible: Boolean) {
    val replay by com.craxiom.networksurvey.services.TaskReplayController.state.collectAsStateWithLifecycle()
    if (replay.active) {
        val historicCells = remember { com.craxiom.networksurvey.fragments.model.CellularViewModel() }
        HomeTabPage(R.string.home_signal) {
            RootSignalScreen(replay.signal, rootDiag::chartFor, bottomPadding, historicCells, active,
                replayMode = true)
        }
        return
    }
    var fragment by remember { mutableStateOf<MainCellularFragment?>(null) }
    var simCount by remember { mutableIntStateOf(0) }
    var subscriptionId by remember { mutableStateOf<Int?>(null) }
    val androidCells = fragment?.cellularModel?.observeAsState()?.value
    val protocol = androidCells?.servingCellProtocol?.observeAsState()?.value
    val nrBandwidthDiagnostic = androidCells?.nrBandwidthDiagnostic?.observeAsState()?.value
    val hasNrServing = protocol == CellularProtocol.LTE && androidCells?.nrServingCell?.observeAsState()?.value != null
    fun presentation(): SignalPresentation {
        val signal = rootDiag.signal.value
        val now = SystemClock.elapsedRealtime()
        return SignalPresentation(
            status = signal.status,
            liveServing = signal.hasLiveServingCell(protocol?.name, now),
            liveNrServing = signal.hasLiveServingCell("NR", now),
            reason = signal.fallbackReason(protocol?.name, now),
        )
    }
    val presentationFlow = remember(rootDiag, protocol) {
        rootDiag.signal.map {
            val now = SystemClock.elapsedRealtime()
            SignalPresentation(
                status = it.status,
                liveServing = it.hasLiveServingCell(protocol?.name, now),
                liveNrServing = it.hasLiveServingCell("NR", now),
                reason = it.fallbackReason(protocol?.name, now),
            )
        }.distinctUntilChanged()
    }
    val presentation by presentationFlow.collectAsStateWithLifecycle(initialValue = remember(presentationFlow) { presentation() })
    // Dual SIM uses the DIAG view only when the router tags each record's
    // subscription (status.dci_sim_tags); the top-right SIM button then
    // switches the displayed card. Otherwise the Android Telephony view stays
    // primary. Collection itself is never stopped when two SIMs are active.
    val simTagged by rootDiag.collectorSimTags.collectAsStateWithLifecycle(initialValue = false)
    val selectedSim by SimSelection.target.collectAsStateWithLifecycle()
    val simBindings by SimSelection.bindings.collectAsStateWithLifecycle()
    val diagnosticSim = remember(selectedSim, simBindings, simTagged) {
        SimSelection.diagnosticSim(simTagged)
    }
    val diagServing = presentation.liveServing ||
        (hasNrServing && presentation.liveNrServing)
    val simMappingReady = simCount <= 1 || diagnosticSim in 1..2
    // A returning HomeScreen can have live DIAG data before the selected SIM fragment is restored.
    val diagCells = androidCells?.takeIf {
        DeviceCapabilities.displayUsesDiag(
            fragment?.simCount ?: simCount,
            protocol?.name,
            diagServing,
            simTagged,
            simMappingReady,
        )
    }
    val useRoot = diagCells != null
    var hostReady by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        withFrameNanos { }
        hostReady = true
    }
    var fallbackReady by remember { mutableStateOf(false) }
    LaunchedEffect(visible, useRoot) {
        fallbackReady = false
        if (visible && !useRoot) {
            // Let the signal shell and DIAG card claim the first frame. The Android
            // fallback is still shown immediately on the following frame when needed.
            withFrameNanos { }
            fallbackReady = true
        }
    }
    val showAndroidFallback = visible && !useRoot && fallbackReady
    val sourceReason = when {
        useRoot -> "diag_live"
        androidCells == null -> "android_initializing"
        !simMappingReady -> if (simTagged) "subscription_mapping_unavailable" else "subscription_tags_unavailable"
        else -> presentation.reason
    }
    LaunchedEffect(active, fragment, useRoot, protocol, simCount, sourceReason, selectedSim) {
        if (active && fragment != null) rootDiag.recordSignalMode(useRoot, protocol?.name, simCount, sourceReason)
    }
    LaunchedEffect(active, fragment, protocol, simCount, subscriptionId) {
        if (active && fragment != null) rootDiag.updateSimContext(simCount, subscriptionId)
    }
    LaunchedEffect(active, useRoot, nrBandwidthDiagnostic) {
        if (active) rootDiag.recordAndroidNrBandwidth(nrBandwidthDiagnostic.takeUnless { useRoot })
    }

    DisposableEffect(fragment) {
        val cellular = fragment
        cellular?.setSimSwitchCallback { _, count, _ ->
            simCount = count
            subscriptionId = cellular.currentSubscriptionId.takeIf { it >= 0 }
            val slot = cellular.currentSimSlotIndex
            rootDiag.selectSim(if (slot in 0..1) slot + 1 else SimSelection.target.value.slot,
                subscriptionId, count, cellular.simTopology)
        }
        simCount = cellular?.simCount ?: 0
        subscriptionId = cellular?.currentSubscriptionId?.takeIf { it >= 0 }
        onDispose { cellular?.setSimSwitchCallback(null) }
    }

    var styleMenu by remember { mutableStateOf(false) }
    val styleAction = AppBarAction(R.drawable.ic_interface_style, R.string.interface_style_switch,
        onClick = { styleMenu = true })
    val actions = if (simCount > 1) {
        listOf(styleAction,
            AppBarAction(R.drawable.ic_sim_switch, R.string.sim_switch, onClick = { fragment?.switchToNextSim() }))
    } else listOf(styleAction)
    HomeTabPage(R.string.home_signal, actions) { scrollBehavior ->
        Box(Modifier.fillMaxSize()) {
            Box(Modifier.align(Alignment.TopEnd)) {
                InterfaceStyleMenu(expanded = styleMenu, onDismiss = { styleMenu = false })
            }
            // Keep the Android cellular fragment alive to serve the map and instant fallback.
            if (hostReady) Box(Modifier.matchParentSize().then(
                if (!showAndroidFallback) Modifier.semantics { hideFromAccessibility() } else Modifier
            )) {
                SignalCellularHost(
                    detailsVisible = showAndroidFallback,
                    scrollConnection = scrollBehavior.nestedScrollConnection,
                    onFragmentChanged = { fragment = it },
                )
            }
            RootSignalContent(rootDiag, bottomPadding, diagCells, active, visible)
        }
    }
}

private data class SignalPresentation(
    val status: RootDiagStatus,
    val liveServing: Boolean,
    val liveNrServing: Boolean,
    val reason: String,
)

@Composable
private fun RootSignalContent(
    rootDiag: RootDiagViewModel,
    bottomPadding: Dp,
    androidCells: com.craxiom.networksurvey.fragments.model.CellularViewModel?,
    active: Boolean,
    visible: Boolean,
) {
    val retainedState = rememberSaveableStateHolder()
    if (visible && androidCells != null) {
        retainedState.SaveableStateProvider("diag-signal") {
            val signal by rootDiag.signal.collectAsStateWhenVisible(visible = true)
            RootSignalScreen(signal, rootDiag::chartFor, bottomPadding, androidCells, active)
        }
    }
}
