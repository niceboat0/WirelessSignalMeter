package com.craxiom.networksurvey.ui.rootdiag

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.craxiom.networksurvey.R
import com.craxiom.networksurvey.ui.common.AppDialog
import com.craxiom.networksurvey.util.DiagJournal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException

internal data class DualSimExport(
    val name: String,
    val records: List<DiagRecord>,
    val target: SimTarget,
    val bindings: ModemSimBindings?,
) {
    fun groups(): Map<Int, List<DiagRecord>> {
        val slots = target.topology.split(',').mapNotNull { pair ->
            val slot = pair.substringBefore(':').toIntOrNull() ?: return@mapNotNull null
            val id = pair.substringAfter(':', "").toIntOrNull() ?: return@mapNotNull null
            if (slot in 0..1 && id >= 0) id to slot + 1 else null
        }.toMap()
        val groups = sortedMapOf<Int, MutableList<DiagRecord>>()
        for (record in records) {
            val data = record.data
            if (data.has("subscription_epoch") && data.optLong("subscription_epoch") != target.epoch) continue
            val id = data.optInt("subscription_id", -1)
            val slot = when {
                !data.optBoolean("dci_extended") && id >= 0 -> slots[id]
                data.optInt("sim_slot", -1) >= 0 -> data.optInt("sim_slot") + 1
                data.diagSim() == 1 -> bindings?.primarySlot
                data.diagSim() == 2 -> bindings?.secondarySlot
                else -> null
            } ?: continue
            if (slot in 1..2) groups.getOrPut(slot) { mutableListOf() }.add(record)
        }
        return groups
    }

    fun fileName(slot: Int) = "${name}_SIM$slot.txt"

    suspend fun write(context: Context, tree: Uri): String = withContext(Dispatchers.IO) {
        val groups = groups()
        val skipped = records.size - groups.values.sumOf { it.size }
        val resolver = context.contentResolver
        val saved = mutableListOf<Int>()
        val log = JSONObject().put("type", "signaling_dual_export")
            .put("sim1", groups[1].orEmpty().size).put("sim2", groups[2].orEmpty().size)
            .put("skipped", skipped).put("mapped", bindings != null)
        for ((slot, rows) in groups) {
            try {
                val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
                val text = buildSignalingTranscript(rows, TranscriptLabels.from(context), slot)
                val uri = DocumentsContract.createDocument(resolver, parent, "text/plain", fileName(slot))
                    ?: throw IOException("Cannot create transcript")
                try {
                    val stream = resolver.openOutputStream(uri, "w") ?: throw IOException("No stream")
                    stream.bufferedWriter(Charsets.UTF_8).use { it.write(text) }
                } catch (error: Exception) {
                    runCatching { DocumentsContract.deleteDocument(resolver, uri) }
                    throw error
                }
                saved.add(slot)
            } catch (error: Exception) {
                log.put("error_sim$slot", error.javaClass.simpleName)
            }
        }
        DiagJournal.append(context, log.put("saved", saved.size))
        when {
            groups.isEmpty() -> context.getString(R.string.diag_export_unmapped)
            saved.isEmpty() -> context.getString(R.string.diag_signal_export_failed)
            else -> context.getString(
                if (saved.size == groups.size) R.string.diag_export_both_saved else R.string.diag_export_partial,
                saved.joinToString(", ") { "SIM$it" }, skipped,
            )
        }
    }
}

@Composable
internal fun rememberDualSimExport(
    records: List<DiagRecord>, target: SimTarget, bindings: ModemSimBindings?, tagged: Boolean,
): () -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var name by rememberSaveable { mutableStateOf<String?>(null) }
    var pending by remember { mutableStateOf<DualSimExport?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        val snapshot = pending
        pending = null
        if (tree != null) {
            if (snapshot == null) Toast.makeText(context, R.string.diag_signal_export_failed, Toast.LENGTH_LONG).show()
            else scope.launch {
                val message = snapshot.write(context.applicationContext, tree)
                Toast.makeText(context, message, Toast.LENGTH_LONG).show()
            }
        }
    }
    name?.let { input ->
        val base = input.trim().removeSuffix(".txt").trim()
        AppDialog(
            show = true, title = stringResource(R.string.diag_export_both),
            onDismissRequest = { name = null },
            confirmText = stringResource(R.string.diag_export_folder),
            dismissText = stringResource(android.R.string.cancel),
            confirmEnabled = base.isNotBlank() && base.any { it != '.' } &&
                base.toByteArray().size <= 200 && base.none { it.isISOControl() || it in "/\\:*?\"<>|" },
            onConfirm = {
                pending = DualSimExport(base, records, target, bindings.takeIf { tagged })
                name = null
                try {
                    picker.launch(null)
                } catch (_: android.content.ActivityNotFoundException) {
                    pending = null
                    Toast.makeText(context, R.string.diag_signal_export_failed, Toast.LENGTH_LONG).show()
                }
            },
        ) {
            OutlinedTextField(value = input, onValueChange = { name = it }, singleLine = true,
                label = { Text(stringResource(R.string.diag_export_name)) })
            Text(stringResource(R.string.diag_export_privacy))
        }
    }
    return { name = "wireless-signaling-${System.currentTimeMillis()}" }
}
