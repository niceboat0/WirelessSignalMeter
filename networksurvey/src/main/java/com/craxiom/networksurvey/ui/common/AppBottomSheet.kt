package com.craxiom.networksurvey.ui.common

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import top.yukonga.miuix.kmp.window.WindowBottomSheet

@Composable
internal fun AppBottomSheet(
    show: Boolean,
    title: String,
    onDismissRequest: () -> Unit,
    endAction: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    WindowBottomSheet(show = show, title = title, onDismissRequest = onDismissRequest, endAction = endAction) {
        // miuix only pads the sheet for the IME; keep the last rows clear of the
        // navigation bar (three-button or gesture) on edge-to-edge windows (#76).
        Column(Modifier.fillMaxWidth().navigationBarsPadding()) {
            CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface, content = content)
        }
    }
}
