package com.craxiom.networksurvey.ui.main

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.coerceAtLeast
import androidx.compose.ui.unit.dp
import com.craxiom.networksurvey.ui.component.PagerSpringSpec
import com.craxiom.networksurvey.ui.rootdiag.RootDiagViewModel
import com.craxiom.networksurvey.ui.rootdiag.SignalingScreen
import kotlinx.coroutines.launch

/**
 * Pure page logic for the signal tab's inner pager: page 0 is the signal page,
 * page 1 the signaling workbench that slides in from the right.
 */
internal object SignalSwipePages {
    const val SIGNAL = 0
    const val SIGNALING = 1
    const val COUNT = 2

    /** The page the system back key should move to, or null when back is not ours to handle. */
    fun backTarget(homeTabSettled: Boolean, innerPage: Int): Int? =
        if (homeTabSettled && innerPage > SIGNAL) innerPage - 1 else null

    /** The signal page drives collection side effects only while it is the settled page. */
    fun signalActive(homeTabSettled: Boolean, innerSettled: Int): Boolean =
        homeTabSettled && innerSettled == SIGNAL

    /** The signal page is drawn whenever any part of it can be on screen. */
    fun signalVisible(homeTabVisible: Boolean, innerSettled: Int, innerCurrent: Int, innerTarget: Int): Boolean =
        homeTabVisible && (innerSettled == SIGNAL || innerCurrent == SIGNAL || innerTarget == SIGNAL)

    /** The signaling list paces rows and follows the newest one only while settled on screen. */
    fun signalingActive(homeTabSettled: Boolean, innerSettled: Int): Boolean =
        homeTabSettled && innerSettled == SIGNALING

    /** The workbench is composed the first time it starts to come into view, then kept. */
    fun signalingNeeded(alreadyVisited: Boolean, innerCurrent: Int, innerTarget: Int): Boolean =
        alreadyVisited || innerCurrent == SIGNALING || innerTarget == SIGNALING

    /** A tap on the Signal tab while already on it brings the signal page back from signaling. */
    fun resetOnTabReselect(homeTabCurrent: Boolean, innerPage: Int): Boolean =
        homeTabCurrent && innerPage != SIGNAL
}

/**
 * Signal tab content: the signal page and the signaling workbench side by side in
 * one pager, sharing the same [RootDiagViewModel] (no extra collection or
 * subscription is started for the second page).
 *
 * Gestures: the inner pager claims horizontal drags the same way the Home pager
 * already did, so parts of the signal page that consume horizontal drags (the
 * Android map/chart views inside the cellular fragment, which disallow parent
 * interception) keep them. When the inner pager is at its last page, a further
 * left swipe is passed on to the Home pager (Tools), like one continuous strip.
 */
@Composable
internal fun SignalSwipeHost(
    state: PagerState,
    rootDiag: RootDiagViewModel,
    bottomPadding: Dp,
    homeTabSettled: Boolean,
    homeTabVisible: Boolean,
    signalPage: @Composable (active: Boolean, visible: Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val settled by remember { derivedStateOf { state.settledPage } }
    val current by remember { derivedStateOf { state.currentPage } }
    val target by remember { derivedStateOf { state.targetPage } }
    var visited by rememberSaveable { mutableStateOf(false) }
    val needSignaling = SignalSwipePages.signalingNeeded(visited, current, target)
    LaunchedEffect(needSignaling) { if (needSignaling) visited = true }

    val backTo = SignalSwipePages.backTarget(homeTabSettled, current)
    // Registered inside the tab content, so the workbench's own detail screen and
    // sheets (composed deeper) still take back first; the Home exit handler last.
    BackHandler(enabled = backTo != null) {
        backTo?.let { page -> scope.launch { state.animateScrollToPage(page, animationSpec = PagerSpringSpec) } }
    }

    Box(Modifier.fillMaxSize()) {
        HorizontalPager(
            state = state,
            modifier = Modifier.fillMaxSize(),
            // Keep both pages mounted so scroll position and filters survive the swipe;
            // the off-screen page is paused through its active/visible flags.
            beyondViewportPageCount = 1,
            overscrollEffect = null,
            key = { it },
        ) { page ->
            when (page) {
                SignalSwipePages.SIGNAL -> signalPage(
                    SignalSwipePages.signalActive(homeTabSettled, settled),
                    SignalSwipePages.signalVisible(homeTabVisible, settled, current, target),
                )
                else -> Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                    if (needSignaling) {
                        SignalingScreen(
                            rootDiag,
                            onBack = {
                                scope.launch {
                                    state.animateScrollToPage(SignalSwipePages.SIGNAL, animationSpec = PagerSpringSpec)
                                }
                            },
                            active = SignalSwipePages.signalingActive(homeTabSettled, settled),
                            embedded = true,
                            bottomPadding = bottomPadding,
                        )
                    }
                }
            }
        }
        SignalPageDots(
            selected = target,
            modifier = Modifier.align(Alignment.BottomCenter)
                .padding(bottom = (bottomPadding - 16.dp).coerceAtLeast(4.dp)),
        )
    }
}

@Composable
private fun SignalPageDots(selected: Int, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier.semantics { hideFromAccessibility() },
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        repeat(SignalSwipePages.COUNT) { page ->
            Box(
                Modifier.size(6.dp).background(
                    if (page == selected) colors.primary else colors.onSurfaceVariant.copy(alpha = 0.35f),
                    CircleShape,
                )
            )
        }
    }
}
