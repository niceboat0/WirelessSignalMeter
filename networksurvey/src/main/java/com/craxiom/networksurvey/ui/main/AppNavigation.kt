package com.craxiom.networksurvey.ui.main

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.craxiom.networksurvey.util.FramePerformanceDiagnostics
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.compose.composable
import androidx.navigation.compose.navigation
import com.craxiom.networksurvey.ui.acknowledgments.AcknowledgmentsScreen
import com.craxiom.networksurvey.ui.cellular.baidumap.BaiduTowerMapScreen
import com.craxiom.networksurvey.ui.bandlock.BandLockScreen
import com.craxiom.networksurvey.ui.bandlock.BandLockViewModel
import com.craxiom.networksurvey.ui.cellular.model.ServingCellInfo
import com.craxiom.networksurvey.ui.deviceinfo.DeviceInfoScreen
import com.craxiom.networksurvey.ui.engparam.EngineeringParamsScreen
import com.craxiom.networksurvey.ui.speedtest.SpeedTestScreen
import com.craxiom.networksurvey.ui.tasks.TestPlansScreen
import com.craxiom.networksurvey.ui.tasks.DataManagementScreen
import com.craxiom.networksurvey.ui.watchlist.WATCHLIST_ENTRY_ID_KEY
import com.craxiom.networksurvey.ui.watchlist.WatchlistHistoryDetailScreen
import com.craxiom.networksurvey.ui.watchlist.WatchlistHistoryDetailViewModel
import com.craxiom.networksurvey.ui.watchlist.WatchlistHistoryScreen
import com.craxiom.networksurvey.ui.watchlist.WatchlistHistoryViewModel
import com.craxiom.networksurvey.ui.settings.ColorPaletteScreen
import com.craxiom.networksurvey.ui.rootdiag.RootDiagViewModel
import com.craxiom.networksurvey.ui.rootdiag.SignalingScreen

fun NavGraphBuilder.mainGraph(
    paddingValues: PaddingValues,
    mainNavController: NavHostController,
    sharedViewModel: SharedViewModel,
    rootDiag: RootDiagViewModel,
) {
    navigation(startDestination = NavDrawerOption.None.name, route = NavRoutes.MainRoute.name) {
        composable(NavDrawerOption.None.name) {
            HomeScreen(
                mainNavController = mainNavController,
                sharedViewModel = sharedViewModel,
                rootDiag = rootDiag,
            )
        }

        // --------- 主题设置（KernelSU ColorPalette 风格独立页） --------- //
        composable(NavOption.ColorPalette.name) {
            ColorPaletteInCompose(mainNavController)
        }

        // --------- Deeper navigation (beyond the nav drawer) --------- //

        composable(NavDrawerOption.EngineeringParams.name) {
            EngineeringParamsInCompose(mainNavController)
        }

        composable(NavDrawerOption.SpeedTest.name) {
            SpeedTestInCompose(mainNavController)
        }

        composable(NavOption.WatchlistHistory.name) {
            val watchlistHistoryViewModel = viewModel<WatchlistHistoryViewModel>()
            WatchlistHistoryScreen(
                viewModel = watchlistHistoryViewModel,
                onNavigateUp = { mainNavController.navigateUp() },
                onOpenDetail = { entryId ->
                    mainNavController.currentBackStackEntry?.savedStateHandle?.set(
                        WATCHLIST_ENTRY_ID_KEY,
                        entryId
                    )
                    mainNavController.navigate(NavOption.WatchlistHistoryDetail.name)
                }
            )
        }

        composable(NavOption.WatchlistHistoryDetail.name) {
            val entryId = mainNavController.previousBackStackEntry?.savedStateHandle
                ?.get<Long>(WATCHLIST_ENTRY_ID_KEY) ?: -1L
            val detailViewModel = viewModel<WatchlistHistoryDetailViewModel>()
            WatchlistHistoryDetailScreen(
                viewModel = detailViewModel,
                entryId = entryId,
                onNavigateUp = { mainNavController.navigateUp() }
            )
        }

        composable(NavOption.Acknowledgments.name) {
            AcknowledgmentsScreen(
                onNavigateUp = { mainNavController.navigateUp() }
            )
        }

        composable(NavOption.TowerMap.name) {
            LifecycleResumeEffect(Unit) {
                FramePerformanceDiagnostics.tag("tower_map")
                onPauseOrDispose { FramePerformanceDiagnostics.tag("") }
            }
            val subscriptionId = mainNavController.previousBackStackEntry?.savedStateHandle
                ?.get<Int>(ServingCellInfo.SUBSCRIPTION_KEY)
            val initial = sharedViewModel.latestServingCellInfo
            BaiduTowerMapScreen(
                onBackButtonPressed = { mainNavController.navigateUp() },
                servingCellInfo = initial,
                subscriptionId = subscriptionId,
                rootDiag = rootDiag,
            )
        }

        composable(NavOption.DataManagement.name) {
            DataManagementScreen(
                onBack = { mainNavController.navigateUp() },
                onOpenReplay = {
                    mainNavController.navigate(NavOption.TowerMap.name) { launchSingleTop = true }
                },
            )
        }

        composable(NavOption.TestPlans.name) {
            LifecycleResumeEffect(Unit) {
                FramePerformanceDiagnostics.tag("test_plans")
                onPauseOrDispose { FramePerformanceDiagnostics.tag("") }
            }
            TestPlansScreen(
                onBack = { mainNavController.navigateUp() },
                onOpenTaskMap = {
                    mainNavController.navigate(NavOption.TowerMap.name) { launchSingleTop = true }
                },
            )
        }

        composable(NavOption.BandLock.name) { entry ->
            val mainEntry = remember(entry) { mainNavController.getBackStackEntry(NavRoutes.MainRoute.name) }
            val bandLock = viewModel<BandLockViewModel>(viewModelStoreOwner = mainEntry)
            BandLockScreen(rootDiag = rootDiag, onBack = { mainNavController.navigateUp() }, model = bandLock)
        }

        composable(NavOption.DeviceInfo.name) {
            DeviceInfoScreen(onBack = { mainNavController.navigateUp() })
        }

        composable(NavOption.Signaling.name) {
            SignalingScreen(rootDiag, onBack = { mainNavController.navigateUp() })
        }
    }
}

enum class NavDrawerOption {
    None,
    EngineeringParams,
    SpeedTest,
}

enum class NavOption {
    TowerMap,
    DataManagement,
    TestPlans,
    BandLock,
    Signaling,
    Acknowledgments,
    WatchlistHistory,
    WatchlistHistoryDetail,
    ColorPalette,
    DeviceInfo,
}

@Composable
fun EngineeringParamsInCompose(mainNavController: NavHostController) {
    EngineeringParamsScreen(onNavigateUp = { mainNavController.navigateUp() })
}

@Composable
fun SpeedTestInCompose(mainNavController: NavHostController) {
    SpeedTestScreen(onBack = { mainNavController.navigateUp() })
}

/**
 * 主题设置页（KernelSU ColorPalette 风格）。
 */
@Composable
fun ColorPaletteInCompose(mainNavController: NavHostController) {
    ColorPaletteScreen(onBack = { mainNavController.navigateUp() })
}
