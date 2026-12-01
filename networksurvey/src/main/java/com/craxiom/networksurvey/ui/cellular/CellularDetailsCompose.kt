package com.craxiom.networksurvey.ui.cellular

import androidx.compose.runtime.livedata.observeAsState
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.lifecycle.LiveData
import com.craxiom.networksurvey.fragments.model.CellularViewModel
import com.craxiom.networksurvey.ui.main.appbar.FragmentTopBarScroll
import com.craxiom.networksurvey.ui.main.appbar.fragmentTopBarScroll
import com.craxiom.networksurvey.ui.theme.NsTheme

/**
 * Java-friendly bridge for installing the Compose cellular details UI into the fragment's
 * [ComposeView]. Mirrors ui/bluetooth/BluetoothNetworksCompose so the Java fragment keeps owning
 * the Android plumbing (service binding, SIM paging, info dialogs) while the UI is fully Compose.
 */
object CellularDetailsCompose {

    @JvmStatic
    fun setContent(
        composeView: ComposeView,
        viewModel: CellularViewModel,
        chartViewModel: CellularChartViewModel,
        onNrInfoClick: Runnable,
        topBarScroll: FragmentTopBarScroll?,
        contentVisible: LiveData<Boolean>?,
    ) {
        composeView.setViewCompositionStrategy(
            ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed
        )
        composeView.setContent {
            // DIAG uses the Android identity match even while its fallback UI is hidden.
            ObserveServingCellMatch(viewModel)
            val visible = contentVisible?.observeAsState(false)?.value ?: true
            val retainedState = rememberSaveableStateHolder()
            if (visible) {
                retainedState.SaveableStateProvider("android-signal") {
                    NsTheme {
                        CellularDetailsScreen(
                            viewModel = viewModel,
                            chartViewModel = chartViewModel,
                            onNrInfoClick = { onNrInfoClick.run() },
                            modifier = Modifier.fragmentTopBarScroll(topBarScroll),
                        )
                    }
                }
            }
        }
    }
}
