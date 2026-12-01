package com.craxiom.networksurvey.ui.component

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.SpringSpec
import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.pager.PagerState
import androidx.compose.ui.unit.IntOffset
import kotlinx.coroutines.coroutineScope
import kotlin.math.abs
import top.yukonga.miuix.kmp.anim.folmeSpring

internal val PagerNavigationSpringSpec: SpringSpec<IntOffset> = folmeSpring(
    damping = 0.88f,
    response = 0.35f,
    visibilityThreshold = IntOffset(1, 1),
)

internal val PagerSpringSpec: SpringSpec<Float> = folmeSpring(
    damping = 0.88f,
    response = 0.35f,
    visibilityThreshold = 0.5f,
)

