package com.craxiom.networksurvey.ui.common

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.craxiom.networksurvey.ui.theme.InterfaceStyle
import com.craxiom.networksurvey.ui.theme.LocalInterfaceStyle
import com.craxiom.networksurvey.util.ThemePref

/** Quick style switcher shown from the signal page title bar; applies and stores the choice at once. */
@Composable
internal fun InterfaceStyleMenu(expanded: Boolean, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val current = LocalInterfaceStyle.current
    AppMenu(expanded = expanded, onDismissRequest = onDismiss) {
        InterfaceStyle.entries.forEach { style ->
            AppMenuItem(
                title = stringResource(style.labelRes),
                onClick = {
                    onDismiss()
                    if (style != current) ThemePref.setInterfaceStyle(context, style.preferenceValue)
                },
                trailingIcon = if (style == current) {
                    { Icon(Icons.Rounded.Check, null, tint = MaterialTheme.colorScheme.primary) }
                } else null,
            )
        }
    }
}
