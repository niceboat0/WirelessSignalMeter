package com.craxiom.networksurvey.ui.rootdiag

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.craxiom.networksurvey.R
import com.craxiom.networksurvey.ui.common.AppDialog

@Composable
internal fun DiagSimVerificationDialog(
    show: Boolean,
    viewModel: RootDiagViewModel,
    onDismiss: () -> Unit,
) {
    if (!show) return
    var attempt by remember { mutableIntStateOf(0) }
    var result by remember { mutableStateOf<DiagSimVerification?>(null) }
    val slot = remember(attempt) { SimSelection.target.value.slot }
    LaunchedEffect(attempt) {
        result = null
        result = viewModel.confirmDiagSimSelection()
    }
    val checked = result
    AppDialog(
        show = true,
        title = stringResource(R.string.diag_sim_verify),
        onDismissRequest = onDismiss,
        confirmText = stringResource(R.string.diag_sim_verify_again),
        confirmEnabled = checked != null,
        onConfirm = { result = null; attempt++ },
        dismissText = stringResource(R.string.diag_close),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (slot in 1..2) Text(stringResource(R.string.diag_sim_verify_slot, slot),
                style = MaterialTheme.typography.titleMedium)
            checked?.takeIf { it.status in setOf(DiagSimVerificationStatus.Verified,
                DiagSimVerificationStatus.PacketsOnly, DiagSimVerificationStatus.NoData) }?.diagnosticSim?.let { sim ->
                Text(stringResource(if (sim == 1) R.string.diag_sim_verify_primary else R.string.diag_sim_verify_secondary))
            }
            val message = when (checked?.status) {
                null -> R.string.diag_sim_verify_checking
                DiagSimVerificationStatus.Verified -> R.string.diag_sim_verify_success
                DiagSimVerificationStatus.PacketsOnly -> R.string.diag_sim_verify_packets_only
                DiagSimVerificationStatus.NoData -> R.string.diag_sim_verify_no_data
                DiagSimVerificationStatus.MappingUnavailable -> R.string.diag_sim_verify_no_mapping
                DiagSimVerificationStatus.TagsUnavailable -> R.string.diag_sim_verify_no_tags
                DiagSimVerificationStatus.SubscriptionUnavailable -> R.string.diag_sim_verify_no_subscription
                DiagSimVerificationStatus.CollectorUnavailable -> R.string.diag_sim_verify_no_collector
                DiagSimVerificationStatus.SelectionChanged -> R.string.diag_sim_verify_changed
            }
            Text(stringResource(message), style = MaterialTheme.typography.bodyLarge)
        }
    }
}
