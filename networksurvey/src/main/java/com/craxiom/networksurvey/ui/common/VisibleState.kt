package com.craxiom.networksurvey.ui.common

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.flow.StateFlow

/** Keep the last rendered value while a retained page is outside the viewport. */
@Composable
internal fun <T> StateFlow<T>.collectAsStateWhenVisible(visible: Boolean): State<T> {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    return produceState(value, this, lifecycle, visible) {
        if (visible) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                collect { value = it }
            }
        }
    }
}
