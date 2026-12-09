package com.craxiom.networksurvey.ui.rootdiag

import android.content.ActivityNotFoundException
import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.craxiom.networksurvey.R
import com.craxiom.networksurvey.ui.cellular.SignalSectionCard
import com.craxiom.networksurvey.ui.common.AppDialog
import com.craxiom.networksurvey.ui.common.dialogs.LabeledCheckbox
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import java.util.Locale

/** Start/stop control for the signal-page CSV capture, with its field and interval settings. */
@Composable
internal fun SignalCsvCaptureCard(signal: StateFlow<RootSignalState>) {
    val context = LocalContext.current
    val status by SignalCsvCapture.status.collectAsStateWithLifecycle()
    var fields by remember { mutableStateOf(RootDiagPrefs.signalCsvFields(context)) }
    var intervalMs by remember { mutableLongStateOf(RootDiagPrefs.signalCsvIntervalMs(context)) }
    var showSettings by rememberSaveable { mutableStateOf(false) }
    var startFailed by remember { mutableStateOf(false) }
    val creator = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        if (uri != null) {
            startFailed = !SignalCsvCapture.start(context, uri, displayName(context, uri), fields, intervalMs, signal)
        }
    }
    val running = status as? SignalCsvCaptureStatus.Running
    val elapsedMs by produceState(0L, running?.startedAt) {
        val started = running?.startedAt ?: return@produceState
        while (true) {
            value = SystemClock.elapsedRealtime() - started
            delay(1_000)
        }
    }

    SignalCsvSettingsDialog(
        show = showSettings,
        fields = fields,
        intervalMs = intervalMs,
        onDismiss = { showSettings = false },
        onSave = { chosenFields, chosenInterval ->
            showSettings = false
            fields = chosenFields
            intervalMs = chosenInterval
            RootDiagPrefs.setSignalCsvFields(context, chosenFields)
            RootDiagPrefs.setSignalCsvIntervalMs(context, chosenInterval)
        },
    )

    SignalSectionCard(contentPadding = 12.dp) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.signal_csv_title), Modifier.weight(1f).semantics { heading() },
                style = MaterialTheme.typography.titleSmall)
            TextButton(onClick = { showSettings = true }, enabled = running == null) {
                Text(stringResource(R.string.signal_csv_settings))
            }
            TextButton(onClick = {
                if (running != null) {
                    SignalCsvCapture.stop()
                } else {
                    startFailed = false
                    try {
                        creator.launch(SignalCsvFormat.suggestedFileName(System.currentTimeMillis()))
                    } catch (_: ActivityNotFoundException) {
                        startFailed = true
                    }
                }
            }) {
                Text(stringResource(if (running != null) R.string.signal_csv_stop else R.string.signal_csv_start))
            }
        }
        val summary = when (val current = status) {
            is SignalCsvCaptureStatus.Running -> stringResource(R.string.signal_csv_running,
                elapsedText(elapsedMs), current.rows, SignalCsvFormat.intervalLabel(current.intervalMs))
            is SignalCsvCaptureStatus.Finished -> when {
                current.failed -> stringResource(R.string.signal_csv_failed, current.rows)
                current.fileName != null -> stringResource(R.string.signal_csv_saved, current.rows, current.fileName)
                else -> stringResource(R.string.signal_csv_saved_unnamed, current.rows)
            }
            SignalCsvCaptureStatus.Idle -> stringResource(R.string.signal_csv_idle,
                fields.size, SignalCsvFormat.intervalLabel(intervalMs))
        }
        Text(summary, style = MaterialTheme.typography.bodySmall,
            color = if ((status as? SignalCsvCaptureStatus.Finished)?.failed == true)
                MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
        if (startFailed) {
            Text(stringResource(R.string.signal_csv_start_failed), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
private fun SignalCsvSettingsDialog(
    show: Boolean,
    fields: List<SignalCsvField>,
    intervalMs: Long,
    onDismiss: () -> Unit,
    onSave: (List<SignalCsvField>, Long) -> Unit,
) {
    val presets = SignalCsvFormat.INTERVAL_PRESETS_MS
    var draftFields by remember(show) { mutableStateOf(fields.toSet()) }
    // 0 selects the custom field.
    var preset by remember(show) { mutableLongStateOf(if (intervalMs in presets) intervalMs else 0L) }
    var customText by remember(show) {
        mutableStateOf(if (intervalMs in presets) "" else SignalCsvFormat.number(intervalMs / 1_000.0, 3).orEmpty())
    }
    val chosenInterval = if (preset > 0L) preset else SignalCsvFormat.parseIntervalSeconds(customText)
    val customInvalid = preset == 0L && chosenInterval == null

    AppDialog(
        show = show,
        title = stringResource(R.string.signal_csv_settings),
        onDismissRequest = onDismiss,
        confirmText = stringResource(R.string.signal_csv_save),
        onConfirm = {
            val interval = chosenInterval
            if (interval != null && draftFields.isNotEmpty()) {
                onSave(SignalCsvField.entries.filter { it in draftFields }, interval)
            }
        },
        dismissText = stringResource(android.R.string.cancel),
        confirmEnabled = draftFields.isNotEmpty() && chosenInterval != null,
    ) {
        Text(stringResource(R.string.signal_csv_interval), style = MaterialTheme.typography.titleSmall)
        presets.forEach { millis ->
            Row(Modifier.fillMaxWidth().clickable { preset = millis }, verticalAlignment = Alignment.CenterVertically) {
                RadioButton(selected = preset == millis, onClick = { preset = millis })
                Text(SignalCsvFormat.intervalLabel(millis) +
                    if (millis == SignalCsvFormat.DEFAULT_INTERVAL_MS) " " + stringResource(R.string.signal_csv_default_mark) else "")
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            RadioButton(selected = preset == 0L, onClick = { preset = 0L })
            OutlinedTextField(
                value = customText,
                onValueChange = {
                    customText = it.take(8)
                    preset = 0L
                },
                modifier = Modifier.weight(1f),
                label = { Text(stringResource(R.string.signal_csv_interval_custom)) },
                singleLine = true,
                isError = customInvalid,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
            )
        }
        if (customInvalid) {
            Text(stringResource(R.string.signal_csv_interval_invalid), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error)
        }

        Text(stringResource(R.string.signal_csv_fields, draftFields.size, SignalCsvField.entries.size),
            Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleSmall)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TextButton(onClick = { draftFields = SignalCsvField.entries.toSet() }) {
                Text(stringResource(R.string.signal_csv_select_all))
            }
            TextButton(onClick = { draftFields = SignalCsvField.DEFAULTS.toSet() }) {
                Text(stringResource(R.string.signal_csv_select_defaults))
            }
            TextButton(onClick = { draftFields = emptySet() }) {
                Text(stringResource(R.string.signal_csv_select_none))
            }
        }
        SignalCsvGroup.entries.forEach { group ->
            Text(stringResource(groupTitle(group)), Modifier.padding(top = 8.dp),
                style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            SignalCsvField.entries.filter { it.group == group }.forEach { field ->
                LabeledCheckbox(
                    checked = field in draftFields,
                    onCheckedChange = { checked -> draftFields = if (checked) draftFields + field else draftFields - field },
                    label = field.header,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        Text(stringResource(R.string.signal_csv_note), Modifier.padding(top = 8.dp),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private fun groupTitle(group: SignalCsvGroup): Int = when (group) {
    SignalCsvGroup.Cell -> R.string.serving_cell_parameters
    SignalCsvGroup.Scheduling -> R.string.diag_scheduling
    SignalCsvGroup.Throughput -> R.string.diag_throughput
}

private fun elapsedText(millis: Long): String {
    val seconds = (millis / 1_000).coerceAtLeast(0)
    return String.format(Locale.ROOT, "%02d:%02d:%02d", seconds / 3_600, seconds / 60 % 60, seconds % 60)
}

private fun displayName(context: Context, uri: Uri): String? = try {
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0) else null
    }
} catch (_: RuntimeException) {
    null
}
