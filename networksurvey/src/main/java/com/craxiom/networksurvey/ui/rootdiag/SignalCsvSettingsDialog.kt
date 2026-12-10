package com.craxiom.networksurvey.ui.rootdiag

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
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.craxiom.networksurvey.R
import com.craxiom.networksurvey.ui.common.AppDialog
import com.craxiom.networksurvey.ui.common.dialogs.LabeledCheckbox

/** Short summary of a CSV recording setup, for example "18 个字段 · 每 1 s 一行". */
@Composable
internal fun signalCsvSummary(config: SignalCsvConfig): String =
    stringResource(R.string.signal_csv_idle, config.fields.size, SignalCsvFormat.intervalLabel(config.intervalMs))

/**
 * Field and interval choice for a task CSV recording. [onSave] gets the chosen setup; the caller
 * keeps it with the task (and as the default for the next task).
 */
@Composable
internal fun SignalCsvSettingsDialog(
    show: Boolean,
    config: SignalCsvConfig,
    onDismiss: () -> Unit,
    onSave: (SignalCsvConfig) -> Unit,
) {
    SignalCsvSettingsContent(show, config.fields, config.intervalMs, onDismiss) { fields, interval ->
        onSave(SignalCsvConfig(fields, interval))
    }
}

@Composable
private fun SignalCsvSettingsContent(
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
