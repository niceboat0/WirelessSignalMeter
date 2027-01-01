package com.craxiom.networksurvey.ui.rootdiag

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.craxiom.networksurvey.R
import com.craxiom.networksurvey.ui.common.StyledDivider
import com.craxiom.networksurvey.ui.theme.LocalUiTokens
import com.craxiom.networksurvey.ui.theme.SignalingPalette
import com.craxiom.networksurvey.ui.theme.SignalingRowStyle
import com.craxiom.networksurvey.ui.theme.rememberSignalingPalette

/* ------------------------------------------------------- record -> entry */

private val nasSublayers = setOf("5GMM", "5GSM", "EMM", "ESM")

/** Where a record sits in the filter tree. Only meaningful for [isSignalingMessage] records. */
internal fun DiagRecord.signalingKind(): SignalingKind {
    val rat = data.optString("rat")
    val channel = data.optString("ch").takeUnless { it.isBlank() || it == "?" }
    return when (protocol) {
        SignalingProtocol.Rrc -> {
            val layer = when (rat) {
                "NR" -> SignalingLayer.RrcNr
                "LTE" -> SignalingLayer.RrcLte
                else -> SignalingLayer.Other
            }
            if (isUnknownRrc) SignalingKind(layer, SUB_UNDECODED, channel ?: "PDU")
            else SignalingKind(layer, channel ?: "RRC", title())
        }
        SignalingProtocol.Nas -> {
            val sub = data.optString("msg").substringBefore(' ').takeIf { it in nasSublayers }
            val layer = when {
                sub == "5GMM" || sub == "5GSM" -> SignalingLayer.Nas5gs
                sub == "EMM" || sub == "ESM" -> SignalingLayer.NasEps
                rat == "NR" -> SignalingLayer.Nas5gs
                rat == "LTE" -> SignalingLayer.NasEps
                else -> SignalingLayer.Other
            }
            SignalingKind(layer, if (!isPacket) SUB_DIAGNOSTIC else sub ?: "NAS", title())
        }
        SignalingProtocol.Ims -> if (type == "sip") {
            val method = data.optString("method")
            val status = data.optInt("status", -1)
            val name = when {
                method.isNotBlank() -> method
                status >= 0 -> listOf(status.toString(), data.sipCseqMethod()).filter(String::isNotBlank).joinToString(" ")
                else -> title()
            }
            SignalingKind(SignalingLayer.Ims, "SIP", name)
        } else SignalingKind(SignalingLayer.Ims, SUB_DIAGNOSTIC, title())
        SignalingProtocol.Event -> SignalingKind(SignalingLayer.Other, type, title())
    }
}

/** Every field the search box looks at, lower case, one per line. */
internal fun DiagRecord.searchText(kind: SignalingKind?): String {
    val nas = data.optString("nested_nas").ifBlank {
        data.optJSONObject("dedicatedNAS")?.optString("nas_message_type").orEmpty()
    }
    val rat = data.optString("rat")
    fun cell(prefix: String) = buildList {
        data.optInt("${prefix}pci", -1).takeIf { it >= 0 }?.let { add("pci $it") }
        data.optInt("${prefix}arfcn", -1).takeIf { it >= 0 }?.let {
            add("arfcn $it")
            add(if (rat == "LTE") "earfcn $it" else "nr-arfcn $it")
        }
    }
    return SignalingSearch.text(buildList {
        add(title())
        kind?.let { add(it.layer.tag); add(it.sub) }
        add(rat)
        add(direction)
        add(channelLabel)
        add(nasNames[nas] ?: nas)
        for (key in listOf("msg", "event", "title_key", "title_zh", "evidence", "family", "phase", "cause", "reject",
            "cseq", "method", "reason", "state", "reg", "call", "detail", "report", "meas_event")) {
            add(data.optString(key))
        }
        data.optInt("status", -1).takeIf { it >= 0 }?.let { add(it.toString()) }
        addAll(cell(""))
        addAll(cell("from_"))
        addAll(cell("to_"))
        addAll(cell("target_"))
        data.optInt("best_pci", -1).takeIf { it >= 0 }?.let { add("pci $it") }
    })
}

internal fun DiagRecord.displayTime(): Long =
    time.takeIf { it > 0 } ?: data.optLong("received_time_ms").takeIf { it > 0 } ?: receivedAt

internal fun DiagRecord.toSignalingEntry(): SignalingEntry {
    val kind = signalingKind()
    return SignalingEntry(id, displayTime(), kind, direction, searchText(kind))
}

/** Event phase / name decide the row colour of the event workbench. */
internal fun DiagRecord.eventSeverity(): EventSeverity {
    val phase = if (isDiagHardwareEvent) {
        DiagEventSemantics.effectivePhase(data.optString("phase"), data.optInt("event_id", -1))
    } else data.optString("phase")
    return eventSeverity(phase, data.optString("title_key"), data.optString("event"), data.optString("evidence"),
        if (type == "nas_release" && data.optInt("cause", 0x24) != 0x24) "abnormal" else "")
}

/* ------------------------------------------------------------- row parts */

private fun SignalingPalette.layerInk(layer: SignalingLayer): Color = when (layer) {
    SignalingLayer.RrcNr -> rrcNr
    SignalingLayer.RrcLte -> rrcLte
    SignalingLayer.Nas5gs -> nas5gs
    SignalingLayer.NasEps -> nasEps
    SignalingLayer.Ims -> ims
    SignalingLayer.Other -> other
}

private fun SignalingPalette.directionInk(direction: String, fallback: Color): Color = when (direction) {
    "UL" -> uplink
    "DL" -> downlink
    else -> fallback
}

@Composable
private fun LayerTag(layer: SignalingLayer, palette: SignalingPalette, short: Boolean, modifier: Modifier = Modifier) {
    val ink = palette.layerInk(layer)
    val tokens = LocalUiTokens.current
    val fill = if (palette.solidTags) ink else ink.copy(alpha = 0.14f)
    val text = if (palette.solidTags) {
        if (MaterialTheme.colorScheme.background.red < 0.5f) Color.Black else Color.White
    } else ink
    Box(
        modifier.background(fill, RoundedCornerShape(6.dp)).padding(horizontal = 5.dp, vertical = 1.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            if (short) layer.shortTag else layer.tag,
            style = MaterialTheme.typography.labelSmall.copy(fontSize = tokens.labelSize * 0.9f, letterSpacing = 0.sp),
            color = text, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false,
        )
    }
}

/**
 * One signalling message. [columns] are time, RAT, arrow and name from `signalingColumns`,
 * [info] the channel / PCI / ARFCN / size line. Layout follows [SignalingRowStyle].
 */
@Composable
internal fun SignalingRow(
    record: DiagRecord,
    layer: SignalingLayer,
    columns: List<String>,
    info: String,
    opened: Boolean,
    traceDraw: Boolean,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val palette = rememberSignalingPalette()
    val tokens = LocalUiTokens.current
    val arrowInk = palette.directionInk(record.direction, colors.onSurfaceVariant)
    val shownAt = androidx.compose.runtime.remember(record.id) { android.os.SystemClock.elapsedRealtime() }
    val drawTrace = if (!traceDraw) Modifier else Modifier.drawWithContent {
        drawContent()
        com.craxiom.networksurvey.util.FramePerformanceDiagnostics.recordLiveDraw(record.id, record.receivedAt, shownAt)
    }
    val outline = if (opened) Modifier.border(1.dp, colors.primary, RoundedCornerShape(4.dp)) else Modifier
    val cell = MaterialTheme.typography.bodySmall.copy(fontSize = tokens.valueSize, fontFeatureSettings = "tnum",
        letterSpacing = 0.sp)
    val small = MaterialTheme.typography.labelSmall.copy(fontSize = tokens.labelSize, fontFeatureSettings = "tnum",
        letterSpacing = 0.sp)
    val base = Modifier.fillMaxWidth().then(drawTrace).then(outline).clickable(role = Role.Button, onClick = onClick)
    val time = columns[0]
    val arrow = columns[2]
    val name = columns[3]
    when (tokens.signalingRows) {
        SignalingRowStyle.TABLE -> Row(
            base.defaultMinSize(minHeight = tokens.rowMinHeight).padding(vertical = tokens.rowPadding / 2f + 2.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(time, Modifier.width(84.dp * tokens.typeScale), style = cell.copy(fontFamily = FontFamily.Monospace,
                fontSize = tokens.valueSize * 0.92f), color = colors.onSurfaceVariant, maxLines = 1, softWrap = false)
            Text(layer.shortTag, Modifier.width(30.dp * tokens.typeScale), style = cell,
                color = palette.layerInk(layer), fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Clip)
            Text(arrow, Modifier.width(14.dp * tokens.typeScale), style = cell, color = arrowInk,
                fontWeight = FontWeight.Bold, maxLines = 1, textAlign = TextAlign.Center)
            Text(name, Modifier.weight(1f), style = cell, color = colors.onSurface,
                fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        SignalingRowStyle.TWO_LINE -> Row(
            base.defaultMinSize(minHeight = tokens.rowMinHeight).padding(vertical = tokens.rowPadding / 2f + 1.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            LayerTag(layer, palette, short = false, modifier = Modifier.width(62.dp * tokens.typeScale))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(arrow, style = cell, color = arrowInk, fontWeight = FontWeight.Bold)
                    Text(name, Modifier.weight(1f), style = cell, color = colors.onSurface,
                        fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(time, style = small.copy(fontFamily = FontFamily.Monospace), color = colors.onSurfaceVariant,
                        maxLines = 1, softWrap = false)
                }
                if (info.isNotBlank()) {
                    Text(info, style = small, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        SignalingRowStyle.CARD -> Row(
            base.padding(vertical = 3.dp).background(colors.surfaceContainerLow, RoundedCornerShape(tokens.cardRadius / 2))
                .defaultMinSize(minHeight = tokens.rowMinHeight + 16.dp).padding(horizontal = 10.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            LayerTag(layer, palette, short = false)
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(arrow, style = cell, color = arrowInk, fontWeight = FontWeight.Bold)
                    Text(name, Modifier.weight(1f), style = cell, color = colors.onSurface,
                        fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Text(listOf(time, info).filter(String::isNotBlank).joinToString("  ·  "), style = small,
                    color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        SignalingRowStyle.LARGE -> Row(
            base.defaultMinSize(minHeight = maxOf(tokens.rowMinHeight, 48.dp)).padding(vertical = tokens.rowPadding),
            horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            LayerTag(layer, palette, short = true, modifier = Modifier.width(44.dp))
            Text(arrow, style = cell.copy(fontSize = tokens.valueSize * 1.2f), color = arrowInk, fontWeight = FontWeight.Black)
            Column(Modifier.weight(1f)) {
                Text(name, style = cell, color = colors.onSurface, fontWeight = FontWeight.Bold,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(time, style = small.copy(fontFamily = FontFamily.Monospace), color = colors.onSurfaceVariant,
                    maxLines = 1)
            }
        }
    }
    if (tokens.signalingRows != SignalingRowStyle.CARD) StyledDivider()
}

/* ---------------------------------------------------------- event rows */

/** Header of one second in the event workbench: `20:05:31 · 4`. */
@Composable
internal fun EventSecondHeader(second: Long, count: Int) {
    val tokens = LocalUiTokens.current
    val label = if (second >= 0) android.text.format.DateFormat.format("HH:mm:ss", second * 1000L).toString() else "—"
    Row(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainer)
            .padding(horizontal = 6.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(R.string.diag_events_second, label, count),
            style = MaterialTheme.typography.labelMedium.copy(fontSize = tokens.labelSize, fontFeatureSettings = "tnum"),
            color = MaterialTheme.colorScheme.onSurfaceVariant, fontWeight = FontWeight.SemiBold,
        )
    }
}

/**
 * One event: milliseconds, name and detail. Failures get a tinted row, a warning mark and red bold
 * text, not only a coloured first column. Tap expands the full detail and the linked messages.
 */
@Composable
internal fun EventRow(
    record: DiagRecord,
    name: String,
    info: String,
    severity: EventSeverity,
    expanded: Boolean,
    opened: Boolean,
    linked: List<Pair<String, () -> Unit>>,
    onToggle: () -> Unit,
    onOpen: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val palette = rememberSignalingPalette()
    val tokens = LocalUiTokens.current
    val millis = record.displayTime().let { if (it > 0) ".${(it % 1000L).toString().padStart(3, '0')}" else "" }
    val ink = when (severity) {
        EventSeverity.Bad -> palette.bad
        else -> colors.onSurface
    }
    val tint = if (severity == EventSeverity.Bad) Modifier.background(palette.badContainer) else Modifier
    val outline = if (opened) Modifier.border(1.dp, colors.primary, RoundedCornerShape(4.dp)) else Modifier
    val cell = MaterialTheme.typography.bodySmall.copy(fontSize = tokens.valueSize, fontFeatureSettings = "tnum",
        letterSpacing = 0.sp)
    val small = MaterialTheme.typography.labelSmall.copy(fontSize = tokens.labelSize, letterSpacing = 0.sp)
    val failed = stringResource(R.string.diag_event_failed)
    Column(Modifier.fillMaxWidth().then(tint).then(outline).clickable(role = Role.Button, onClick = onToggle)
        .defaultMinSize(minHeight = maxOf(tokens.rowMinHeight, if (tokens.highContrast) 44.dp else 0.dp))
        .padding(horizontal = 4.dp, vertical = tokens.rowPadding / 2f + 2.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(millis, Modifier.width(36.dp * tokens.typeScale), style = cell.copy(fontFamily = FontFamily.Monospace,
                fontSize = tokens.valueSize * 0.9f), color = colors.onSurfaceVariant, maxLines = 1, softWrap = false)
            when (severity) {
                EventSeverity.Bad -> Text("⚠", style = cell, color = palette.bad, fontWeight = FontWeight.Bold)
                EventSeverity.Good -> Box(Modifier.size(7.dp).background(palette.good, CircleShape))
                EventSeverity.Neutral -> Box(Modifier.size(7.dp))
            }
            Text(name, Modifier.weight(1f), style = cell, color = ink,
                fontWeight = if (severity == EventSeverity.Bad) FontWeight.Bold else FontWeight.SemiBold,
                maxLines = if (expanded) 3 else 1, overflow = TextOverflow.Ellipsis)
            if (severity == EventSeverity.Bad && !tokens.highContrast) {
                Text(failed, style = small, color = palette.bad, fontWeight = FontWeight.Bold, maxLines = 1)
            }
        }
        if (info.isNotBlank()) {
            Text(info, Modifier.padding(start = 42.dp * tokens.typeScale + 13.dp), style = small,
                color = if (severity == EventSeverity.Bad) palette.bad else colors.onSurfaceVariant,
                maxLines = if (expanded) Int.MAX_VALUE else 1, overflow = TextOverflow.Ellipsis)
        }
        if (expanded) {
            FlowRow(Modifier.padding(start = 42.dp * tokens.typeScale + 5.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = onOpen) { Text(stringResource(R.string.diag_event_open_details), style = small) }
                for ((label, open) in linked) {
                    TextButton(onClick = open) {
                        Text("→ $label", style = small, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
    if (severity != EventSeverity.Bad) StyledDivider()
}
