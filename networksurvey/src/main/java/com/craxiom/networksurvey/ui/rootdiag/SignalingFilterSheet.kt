package com.craxiom.networksurvey.ui.rootdiag

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.craxiom.networksurvey.R
import com.craxiom.networksurvey.ui.common.AppBottomSheet
import com.craxiom.networksurvey.ui.dashboard.DashboardCardDefaults
import top.yukonga.miuix.kmp.basic.Checkbox

private fun NodeState.toggleable() = when (this) {
    NodeState.On -> ToggleableState.On
    NodeState.Off -> ToggleableState.Off
    NodeState.Partial -> ToggleableState.Indeterminate
}

/**
 * Type filter: quick layer chips, a search over message types, then layer → channel / sublayer →
 * message with a count and a three-state box on every node. Every change is applied at once.
 */
@Composable
internal fun SignalingFilterSheet(
    show: Boolean,
    tree: SignalingKindTree,
    state: SignalingFilterState,
    onChange: (SignalingFilterState) -> Unit,
    onDismiss: () -> Unit,
) {
    val known = tree.kinds
    var query by rememberSaveable { mutableStateOf("") }
    var expanded by remember { mutableStateOf(emptySet<String>()) }
    val hiddenCount = known.count(state::isHidden)
    AppBottomSheet(show = show, title = stringResource(R.string.diag_filter_title), onDismissRequest = onDismiss) {
        Text(
            stringResource(R.string.diag_filter_hidden_summary, hiddenCount, known.size),
            Modifier.padding(horizontal = 4.dp),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        // Quick layer chips: "only this layer"; NAS covers both 5GS and EPS.
        Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            QuickChip(stringResource(R.string.diag_filter_all), Modifier.weight(1f)) {
                onChange(SignalingFilterState())
            }
            for ((label, layers) in listOf(
                "NR" to listOf(SignalingLayer.RrcNr),
                "LTE" to listOf(SignalingLayer.RrcLte),
                "NAS" to listOf(SignalingLayer.Nas5gs, SignalingLayer.NasEps),
                "IMS" to listOf(SignalingLayer.Ims),
            )) {
                val count = layers.sumOf(tree::countOf)
                QuickChip(stringResource(R.string.diag_filter_count, label, count), Modifier.weight(1f)) {
                    onChange(SignalingFilterState.onlyLayers(layers))
                }
            }
        }
        OutlinedTextField(
            value = query, onValueChange = { query = it },
            modifier = Modifier.fillMaxWidth(),
            placeholder = { Text(stringResource(R.string.diag_filter_search_types)) },
            leadingIcon = { Icon(Icons.Rounded.Search, null) },
            trailingIcon = if (query.isEmpty()) null else ({
                IconButton(onClick = { query = "" }) { Icon(Icons.Rounded.Close, stringResource(R.string.diag_close)) }
            }),
            singleLine = true,
            shape = DashboardCardDefaults.smallShape,
        )
        val terms = SignalingSearch.terms(query)
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 460.dp)) {
            if (terms.isNotEmpty()) {
                val matches = tree.layers.flatMap { layer -> layer.subs.flatMap { it.leaves } }.filter { leaf ->
                    SignalingSearch.matches(SignalingSearch.text(listOf(leaf.kind.layer.tag, leaf.kind.sub, leaf.kind.name)), terms)
                }
                item("search-actions") {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(onClick = {
                            onChange(matches.fold(state) { acc, leaf -> acc.setKind(leaf.kind, true, known) })
                        }) { Text(stringResource(R.string.diag_filter_show_these)) }
                        TextButton(onClick = {
                            val keep = matches.map { it.kind }.toSet()
                            onChange(SignalingFilterState(known.filterNot(keep::contains).mapTo(linkedSetOf()) { it.key }))
                        }) { Text(stringResource(R.string.diag_filter_only_these)) }
                    }
                }
                for (leaf in matches) {
                    item("m|" + leaf.kind.key) {
                        TreeRow(
                            depth = 0, label = "${leaf.kind.layer.shortTag} · ${leaf.kind.sub} · ${leaf.kind.name}",
                            count = leaf.count, node = state.nodeState(listOf(leaf.kind)), expandable = null,
                        ) { onChange(state.setKind(leaf.kind, state.isHidden(leaf.kind), known)) }
                    }
                }
            } else {
                for (layer in tree.layers) {
                    val layerKey = layer.layer.key
                    item("l|$layerKey") {
                        TreeRow(0, layer.layer.tag, layer.count, state.nodeState(layer.kinds),
                            expandable = layerKey in expanded, bold = true,
                            onExpand = { expanded = expanded.toggle(layerKey) }) {
                            onChange(state.setLayer(layer.layer, state.nodeState(layer.kinds) != NodeState.On))
                        }
                    }
                    if (layerKey !in expanded) continue
                    for (sub in layer.subs) {
                        val subKey = "$layerKey|${sub.name}"
                        val subKinds = sub.leaves.map { it.kind }
                        item("s|$subKey") {
                            TreeRow(1, sub.name, sub.count, state.nodeState(subKinds),
                                expandable = subKey in expanded, onExpand = { expanded = expanded.toggle(subKey) }) {
                                onChange(state.setSub(layer.layer, sub.name, state.nodeState(subKinds) != NodeState.On, known))
                            }
                        }
                        if (subKey !in expanded) continue
                        for (leaf in sub.leaves) {
                            item("k|" + leaf.kind.key) {
                                TreeRow(2, leaf.kind.name, leaf.count, state.nodeState(listOf(leaf.kind)), expandable = null) {
                                    onChange(state.setKind(leaf.kind, state.isHidden(leaf.kind), known))
                                }
                            }
                        }
                    }
                }
            }
        }
        HorizontalDivider(Modifier.padding(vertical = 4.dp))
        Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), horizontalArrangement = Arrangement.End) {
            TextButton(onClick = { onChange(SignalingFilterState(emptySet())) }) {
                Text(stringResource(R.string.diag_filter_show_all))
            }
            TextButton(onClick = { onChange(SignalingFilterState()) }) { Text(stringResource(R.string.diag_filter_reset)) }
        }
    }
}

private fun Set<String>.toggle(key: String) = if (key in this) this - key else this + key

@Composable
private fun QuickChip(label: String, modifier: Modifier, onClick: () -> Unit) {
    TextButton(onClick = onClick, modifier = modifier,
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 2.dp),
        colors = ButtonDefaults.textButtonColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
        Text(label, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun TreeRow(
    depth: Int,
    label: String,
    count: Int,
    node: NodeState,
    expandable: Boolean?,
    bold: Boolean = false,
    onExpand: () -> Unit = {},
    onToggle: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.Checkbox, onClick = onToggle)
            .padding(start = (depth * 20).dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (expandable != null) {
            val description = stringResource(if (expandable) R.string.diag_filter_collapse else R.string.diag_filter_expand)
            TextButton(onClick = onExpand, modifier = Modifier.width(36.dp),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp)) {
                Text(if (expandable) "▾" else "▸", modifier = Modifier.semantics { contentDescription = description })
            }
        } else {
            androidx.compose.foundation.layout.Spacer(Modifier.width(36.dp))
        }
        Checkbox(state = node.toggleable(), onClick = null)
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
            fontWeight = if (bold) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(count.toString(), style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
