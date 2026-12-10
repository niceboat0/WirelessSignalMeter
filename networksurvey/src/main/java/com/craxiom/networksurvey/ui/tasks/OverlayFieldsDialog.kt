package com.craxiom.networksurvey.ui.tasks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import com.craxiom.networksurvey.services.RootDiagCollectorService
import com.craxiom.networksurvey.ui.common.AppDialog
import com.craxiom.networksurvey.ui.rootdiag.OverlayField
import com.craxiom.networksurvey.ui.rootdiag.RootDiagPrefs
import top.yukonga.miuix.kmp.basic.Checkbox

@Composable
internal fun OverlayFieldsDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    var fields by remember { mutableStateOf(RootDiagPrefs.overlayFields(context)) }
    AppDialog(true, "悬浮窗显示参数", onDismiss, "保存", {
        RootDiagPrefs.setOverlayFields(context, fields)
        RootDiagCollectorService.refreshOverlay(context)
        onDismiss()
    }, dismissText = "取消") {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            OverlayField.entries.forEach { field ->
                val selected = field in fields
                Row(Modifier.fillMaxWidth().toggleable(selected, role = Role.Checkbox) {
                    fields = if (it) fields + field else fields - field
                }.padding(vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(ToggleableState(selected), onClick = null)
                    Text(field.label, Modifier.padding(start = 12.dp), style = MaterialTheme.typography.bodyLarge)
                }
            }
        }
    }
}
