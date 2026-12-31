package com.craxiom.networksurvey.ui.main

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import android.app.Application
import android.view.Window
import com.craxiom.networksurvey.ui.rootdiag.RootDiagViewModelStore
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.rememberNavController
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import com.craxiom.networksurvey.R
import com.craxiom.networksurvey.ui.component.PagerNavigationSpringSpec
import com.craxiom.networksurvey.ui.rootdiag.RootDiagViewModel
import com.craxiom.networksurvey.ui.theme.NsTheme
import com.craxiom.networksurvey.ui.tasks.OverlayFieldsDialog
import com.craxiom.networksurvey.ui.tasks.PanelState
import top.yukonga.miuix.kmp.basic.Scaffold
import timber.log.Timber


@Composable
fun MainCompose(
    mainNavController: NavHostController = rememberNavController(),
    appVersion: String,
    deepLinkViewModel: DeepLinkViewModel = viewModel(),
    window: Window? = null,
) {
    val context = LocalContext.current
    val activity = context as? android.app.Activity

    val viewModel = viewModel<SharedViewModel>()
    val app = LocalContext.current.applicationContext as Application
    val rootDiag = viewModel<RootDiagViewModel>(
        viewModelStoreOwner = RootDiagViewModelStore,
        factory = ViewModelProvider.AndroidViewModelFactory.getInstance(app),
    )
    if (!LocalInspectionMode.current) {
        LifecycleStartEffect(rootDiag) {
            com.craxiom.networksurvey.ui.rootdiag.DiagOverlayState.appVisible.value = true
            rootDiag.enterForeground()
            // #138: an exit paused DIAG; a relaunch in the same (cached) process resumes it.
            if (AppExitCoordinator.consumeExitedInProcess()) rootDiag.resumeAfterAppExit()
            onStopOrDispose {
                com.craxiom.networksurvey.ui.rootdiag.DiagOverlayState.appVisible.value = false
                rootDiag.leaveForeground()
            }
        }
    }

    NsTheme(window = window) {
        val appVisible by com.craxiom.networksurvey.ui.rootdiag.DiagOverlayState.appVisible.collectAsStateWithLifecycle()
        val panelRequest = PanelState.pendingMap
        var showOverlayFields by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
        LaunchedEffect(appVisible, panelRequest) {
            if (appVisible && panelRequest != null) {
                PanelState.pendingMap = null
                if (panelRequest) {
                    Timber.i("task_overlay request=map consumed_by=main_activity")
                    mainNavController.navigate(NavOption.TowerMap.name) { launchSingleTop = true }
                } else {
                    Timber.i("task_overlay request=fields consumed_by=main_activity")
                    showOverlayFields = true
                }
            }
        }
        if (showOverlayFields) {
            OverlayFieldsDialog(onDismiss = { showOverlayFields = false })
        }
        val deepLinkDestination by deepLinkViewModel.navigationDestination.collectAsStateWithLifecycle()
        LaunchedEffect(deepLinkDestination) {
            deepLinkDestination?.let { destination ->
                Timber.i("Navigating to %s from deep link", destination)
                mainNavController.navigate(destination) {
                    popUpTo(NavDrawerOption.None.name)
                }
                // Clear the navigation event to prevent re-navigation
                deepLinkViewModel.clearNavigation()
            }
        }

        // Render the activity-driven startup permission/GPS/GNSS dialogs using the shared
        // Compose dialog components.
        val startupActions = activity as? StartupDialogActions
        if (startupActions != null) {
            StartupDialogs(actions = startupActions, viewModel = viewModel)
        }

        // 上传日志对话框已随日志功能一并移除（原抽屉「报告问题/上传日志」入口同步删除）

        Scaffold(
            popupHost = { }
        ) { paddingValues ->
            Box(Modifier.fillMaxSize()) {
            NavHost(
                mainNavController,
                startDestination = NavRoutes.MainRoute.name,
                enterTransition = {
                    slideInHorizontally(
                        animationSpec = PagerNavigationSpringSpec,
                        initialOffsetX = { it }
                    ) + fadeIn(animationSpec = tween(300))
                },
                exitTransition = {
                    slideOutHorizontally(
                        animationSpec = PagerNavigationSpringSpec,
                        targetOffsetX = { -it }
                    ) + fadeOut(animationSpec = tween(200))
                },
                popEnterTransition = {
                    slideInHorizontally(
                        animationSpec = PagerNavigationSpringSpec,
                        initialOffsetX = { -it }
                    ) + fadeIn(animationSpec = tween(300))
                },
                popExitTransition = {
                    slideOutHorizontally(
                        animationSpec = PagerNavigationSpringSpec,
                        targetOffsetX = { it }
                    ) + fadeOut(animationSpec = tween(200))
                },
            ) {
                mainGraph(
                    paddingValues = paddingValues,
                    mainNavController = mainNavController,
                    sharedViewModel = viewModel,
                    rootDiag = rootDiag,
                )
            }
            }
        }
    }
}

enum class NavRoutes {
    MainRoute,
}

@Preview
@Composable
fun MainActivityPreview() {
    MainCompose(appVersion = "1.0.0")
}
