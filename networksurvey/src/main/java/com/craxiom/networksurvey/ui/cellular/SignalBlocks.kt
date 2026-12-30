package com.craxiom.networksurvey.ui.cellular

import android.content.Context
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.preference.PreferenceManager
import com.craxiom.networksurvey.R
import com.craxiom.networksurvey.model.CellularProtocol
import com.craxiom.networksurvey.ui.common.ParameterGridLayout
import com.craxiom.networksurvey.ui.common.StyledCard
import com.craxiom.networksurvey.ui.common.StyledDivider
import com.craxiom.networksurvey.ui.rootdiag.DiagField
import com.craxiom.networksurvey.ui.rootdiag.SIGNAL_UNAVAILABLE
import com.craxiom.networksurvey.ui.rootdiag.signalDisplayValue
import com.craxiom.networksurvey.ui.theme.KpiLayout
import com.craxiom.networksurvey.ui.theme.LocalInterfaceStyle
import com.craxiom.networksurvey.ui.theme.LocalUiTokens
import com.craxiom.networksurvey.ui.theme.SignalSection
import com.craxiom.networksurvey.ui.theme.InterfaceStyle
import com.craxiom.networksurvey.util.ThemePref
import timber.log.Timber
import java.util.Locale

/* ---------------------------------------------------------------- summary strip */

/** One labelled value of the summary strip; a null label prints the value alone. */
@Immutable
internal data class SummaryItem(val label: String?, val value: String)

/**
 * Two dense lines that replace the old operator card: operator, RAT, band, bandwidth, RRC, SIM on
 * the first line, the cell identity (PCI, ARFCN, frequency, site-cell, TAC) on the second.
 */
@Composable
internal fun SignalSummaryStrip(
    operator: String?,
    first: List<SummaryItem>,
    second: List<SummaryItem>,
    note: String? = null,
    status: String? = null,
) {
    val tokens = LocalUiTokens.current
    val colors = MaterialTheme.colorScheme
    StyledCard {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                operator?.takeIf { it.isNotBlank() } ?: stringResource(R.string.cellular_title),
                Modifier.weight(1f, fill = false).semantics { heading() },
                style = MaterialTheme.typography.titleSmall.copy(fontSize = tokens.titleSize, letterSpacing = 0.sp),
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (status != null) {
                Text(status, style = MaterialTheme.typography.labelSmall.copy(fontSize = tokens.kpiLabelSize,
                    letterSpacing = 0.sp), color = colors.onSurfaceVariant, maxLines = 1)
            }
        }
        if (first.isNotEmpty()) SummaryLine(first, emphasize = true)
        if (second.isNotEmpty()) SummaryLine(second, emphasize = false)
        if (!note.isNullOrBlank()) {
            Text(note, style = MaterialTheme.typography.labelSmall.copy(fontSize = tokens.kpiLabelSize, letterSpacing = 0.sp),
                color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun SummaryLine(items: List<SummaryItem>, emphasize: Boolean) {
    val tokens = LocalUiTokens.current
    val colors = MaterialTheme.colorScheme
    val base = MaterialTheme.typography.bodySmall.copy(
        fontSize = if (emphasize) tokens.valueSize * 1.08f else tokens.valueSize,
        fontFeatureSettings = "tnum", letterSpacing = 0.sp,
    )
    FlowRow(horizontalArrangement = Arrangement.spacedBy(if (tokens.unitsInHeader) 8.dp else 10.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp)) {
        for (item in items) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                if (item.label != null) {
                    Text(item.label, style = base.copy(fontSize = tokens.labelSize), color = colors.onSurfaceVariant,
                        maxLines = 1)
                }
                Text(item.value.signalDisplayValue(), style = base,
                    color = if (emphasize) colors.primary else colors.onSurface,
                    fontWeight = if (emphasize || tokens.boldValues) FontWeight.SemiBold else FontWeight.Medium,
                    maxLines = 1)
            }
        }
    }
}

/* ---------------------------------------------------------------- headline readings */

/** One headline reading. [value] drives the bar colour and the sparkline; [text] is what prints. */
@Immutable
internal data class Kpi(
    val label: String,
    val unit: String,
    val text: String,
    val value: Double? = null,
    /** Index into the protocol's signal bar palettes (RSRP, RSRQ, SINR), or -1 for no bar. */
    val paletteIndex: Int = -1,
) {
    val available get() = text != SIGNAL_UNAVAILABLE
    val textWithUnit get() = if (available && unit.isNotEmpty()) "$text $unit" else text

    companion object {
        fun of(label: String, unit: String, value: Number?, paletteIndex: Int = -1): Kpi {
            val reading = value?.toDouble()?.takeIf { it.isFinite() }
            val text = when {
                reading == null -> SIGNAL_UNAVAILABLE
                reading == reading.toLong().toDouble() -> reading.toLong().toString()
                else -> String.format(Locale.ROOT, "%.1f", reading)
            }
            return Kpi(label, unit, text, reading, paletteIndex)
        }
    }
}

/**
 * The eight headline readings, drawn the way the active style asks: a 4 x 2 grid, a table with
 * units in the header, big tiles with sparklines, or a large 2 x 4 grid.
 */
@Composable
internal fun KpiBlock(protocol: CellularProtocol, kpis: List<Kpi>) {
    if (kpis.isEmpty()) return
    val tokens = LocalUiTokens.current
    val palettes = rememberSignalBarColors(protocol)
    StyledCard {
        when (tokens.kpiLayout) {
            KpiLayout.TABLE -> KpiTable(kpis)
            KpiLayout.TILES -> KpiTiles(kpis, palettes)
            KpiLayout.GRID -> KpiGrid(kpis, palettes, columns = 4)
            KpiLayout.LARGE_GRID -> KpiGrid(kpis, palettes, columns = 2)
        }
    }
}

@Composable
private fun KpiGrid(kpis: List<Kpi>, palettes: List<SignalBarColors>, columns: Int) {
    val tokens = LocalUiTokens.current
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        // Large fonts or a narrow window fall back to two columns rather than truncating values.
        val fit = if (columns > 2 && (maxWidth < 300.dp || LocalDensity.current.fontScale > 1.3f)) 2 else columns
        Column(verticalArrangement = Arrangement.spacedBy(tokens.cardContentSpacing)) {
            kpis.chunked(fit).forEachIndexed { row, cells ->
                if (row > 0 && tokens.unitsInHeader) StyledDivider()
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    cells.forEach { kpi ->
                        key(kpi.label) {
                            KpiCell(kpi, palettes.getOrNull(kpi.paletteIndex), Modifier.weight(1f))
                        }
                    }
                    repeat(fit - cells.size) { Box(Modifier.weight(1f)) }
                }
            }
        }
    }
}

@Composable
private fun KpiCell(kpi: Kpi, palette: SignalBarColors?, modifier: Modifier) {
    val tokens = LocalUiTokens.current
    val colors = MaterialTheme.colorScheme
    Column(modifier, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(kpi.label, style = MaterialTheme.typography.labelSmall.copy(fontSize = tokens.kpiLabelSize, letterSpacing = 0.sp),
            color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(
            kpi.textWithUnit,
            style = MaterialTheme.typography.bodyLarge.copy(
                fontSize = tokens.kpiValueSize, lineHeight = tokens.kpiValueSize * 1.25f,
                fontFeatureSettings = "tnum", letterSpacing = 0.sp,
            ),
            color = if (kpi.available) colors.onSurface else colors.onSurfaceVariant,
            fontWeight = if (tokens.boldValues) FontWeight.Bold else FontWeight.SemiBold,
            maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis,
        )
        if (palette != null) ColoredSignalBar(kpi.value, palette, Modifier.fillMaxWidth())
    }
}

@Composable
private fun KpiTable(kpis: List<Kpi>) {
    val tokens = LocalUiTokens.current
    val colors = MaterialTheme.colorScheme
    val header = MaterialTheme.typography.labelSmall.copy(fontSize = tokens.labelSize, letterSpacing = 0.sp)
    val value = MaterialTheme.typography.bodySmall.copy(fontSize = tokens.kpiValueSize, fontFeatureSettings = "tnum",
        letterSpacing = 0.sp, fontFamily = if (tokens.monospaceTableNumbers) FontFamily.Monospace else null)
    Column {
        kpis.chunked(4).forEachIndexed { index, cells ->
            if (index > 0) StyledDivider()
            Row(Modifier.fillMaxWidth()) {
                cells.forEach { kpi ->
                    Text(if (kpi.unit.isEmpty()) kpi.label else "${kpi.label} ${kpi.unit}", Modifier.weight(1f),
                        style = header, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Clip)
                }
            }
            Row(Modifier.fillMaxWidth()) {
                cells.forEach { kpi ->
                    Text(kpi.text, Modifier.weight(1f), style = value, fontWeight = FontWeight.SemiBold,
                        color = if (kpi.available) colors.onSurface else colors.onSurfaceVariant, maxLines = 1)
                }
            }
        }
    }
}

@Composable
private fun KpiTiles(kpis: List<Kpi>, palettes: List<SignalBarColors>) {
    val tokens = LocalUiTokens.current
    // RSRP and SINR are the two readings a glance is for; the rest go into small tiles.
    val big = listOfNotNull(kpis.firstOrNull { it.paletteIndex == 0 }, kpis.firstOrNull { it.paletteIndex == 2 })
    val rest = kpis - big.toSet()
    Column(verticalArrangement = Arrangement.spacedBy(tokens.cardContentSpacing)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            big.forEach { kpi -> key(kpi.label) { KpiTile(kpi, palettes.getOrNull(kpi.paletteIndex), Modifier.weight(1f)) } }
        }
        rest.chunked(3).forEach { cells ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                cells.forEach { kpi ->
                    key(kpi.label) { SmallTile(kpi, Modifier.weight(1f)) }
                }
                repeat(3 - cells.size) { Box(Modifier.weight(1f)) }
            }
        }
    }
}

@Composable
private fun KpiTile(kpi: Kpi, palette: SignalBarColors?, modifier: Modifier) {
    val tokens = LocalUiTokens.current
    val colors = MaterialTheme.colorScheme
    val history = rememberSparkline(kpi.label, kpi.value)
    Column(
        modifier.background(colors.surfaceContainerHigh, RoundedCornerShape(tokens.cardRadius / 2f)).padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(kpi.label, style = MaterialTheme.typography.labelMedium.copy(fontSize = tokens.kpiLabelSize, letterSpacing = 0.sp),
            color = colors.onSurfaceVariant, maxLines = 1)
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(kpi.text, style = MaterialTheme.typography.headlineMedium.copy(fontSize = tokens.kpiValueSize,
                fontFeatureSettings = "tnum", letterSpacing = 0.sp),
                fontWeight = FontWeight.Bold, maxLines = 1,
                color = if (palette != null && kpi.value != null) palette.color(kpi.value) else colors.onSurface)
            if (kpi.available && kpi.unit.isNotEmpty()) {
                Text(kpi.unit, Modifier.padding(bottom = 4.dp),
                    style = MaterialTheme.typography.labelMedium.copy(letterSpacing = 0.sp), color = colors.onSurfaceVariant)
            }
        }
        Sparkline(history, Modifier.fillMaxWidth().height(22.dp))
    }
}

@Composable
private fun SmallTile(kpi: Kpi, modifier: Modifier) {
    val tokens = LocalUiTokens.current
    val colors = MaterialTheme.colorScheme
    Column(modifier.background(colors.surfaceContainerHigh, RoundedCornerShape(tokens.cardRadius / 3f))
        .padding(horizontal = 8.dp, vertical = 6.dp)) {
        Text(kpi.label, style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 0.sp),
            color = colors.onSurfaceVariant, maxLines = 1)
        Text(kpi.textWithUnit, style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum",
            letterSpacing = 0.sp), fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
            color = if (kpi.available) colors.onSurface else colors.onSurfaceVariant)
    }
}

private const val SPARKLINE_POINTS = 60

/** Last readings of one tile; a new point is added whenever the reading changes. */
@Composable
private fun rememberSparkline(key: String, value: Double?): List<Float> {
    val points = remember(key) { mutableStateListOf<Float>() }
    LaunchedEffect(key, value) {
        if (value != null) {
            points.add(value.toFloat())
            if (points.size > SPARKLINE_POINTS) points.removeRange(0, points.size - SPARKLINE_POINTS)
        }
    }
    return points
}

@Composable
private fun Sparkline(points: List<Float>, modifier: Modifier) {
    val color = MaterialTheme.colorScheme.primary
    Canvas(modifier) {
        if (points.size < 2) return@Canvas
        val min = points.min()
        val span = (points.max() - min).takeIf { it > 0f } ?: 1f
        val step = size.width / (SPARKLINE_POINTS - 1)
        val start = size.width - step * (points.size - 1)
        var previous: Offset? = null
        points.forEachIndexed { index, point ->
            val next = Offset(start + step * index, size.height - (point - min) / span * size.height)
            previous?.let { drawLine(color, it, next, strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round) }
            previous = next
        }
    }
}

/* ---------------------------------------------------------------- carrier table */

@Immutable
internal data class CarrierRow(
    val role: String,
    val band: String,
    val bandwidthMhz: Int?,
    val arfcn: Int?,
    val pci: Int?,
    val rsrp: Double?,
    val rsrq: Double?,
    val sinr: Double?,
    val state: String? = null,
    val inactive: Boolean = false,
) {
    val key get() = "$role:$arfcn:$pci"
}

private fun Double?.cell(): String = when {
    this == null || !isFinite() -> SIGNAL_UNAVAILABLE
    this == toLong().toDouble() -> toLong().toString()
    else -> String.format(Locale.ROOT, "%.1f", this)
}

/**
 * One line per component carrier (LTE CA and NR CA alike) with units in the header. Narrow windows
 * and large type drop the bandwidth and RSRQ columns instead of wrapping.
 */
@Composable
internal fun CarrierTable(title: String, rows: List<CarrierRow>, footnote: String? = null) {
    if (rows.isEmpty()) return
    val tokens = LocalUiTokens.current
    val colors = MaterialTheme.colorScheme
    StyledCard {
        Text(title, Modifier.semantics { heading() },
            style = MaterialTheme.typography.titleSmall.copy(fontSize = tokens.titleSize, letterSpacing = 0.sp))
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val roomy = maxWidth >= 360.dp && tokens.typeScale <= 1.05f && LocalDensity.current.fontScale <= 1.15f
            val header = MaterialTheme.typography.labelSmall.copy(fontSize = tokens.labelSize, letterSpacing = 0.sp)
            val value = MaterialTheme.typography.bodySmall.copy(fontSize = tokens.valueSize, fontFeatureSettings = "tnum",
                letterSpacing = 0.sp, fontFamily = if (tokens.monospaceTableNumbers) FontFamily.Monospace else null)
            Column {
                CarrierLine(roomy, carrierHeader(roomy)) { weight, text ->
                    Text(text, Modifier.weight(weight), style = header, color = colors.onSurfaceVariant, maxLines = 1,
                        overflow = TextOverflow.Clip)
                }
                rows.forEach { row ->
                    key(row.key) {
                        StyledDivider()
                        val cells = listOfNotNull(
                            row.role + (row.state?.let { " $it" } ?: ""), row.band,
                            if (roomy) row.bandwidthMhz?.toString().signalDisplayValue() else null,
                            row.arfcn?.toString().signalDisplayValue(), row.pci?.toString().signalDisplayValue(),
                            row.rsrp.cell(), if (roomy) row.rsrq.cell() else null, row.sinr.cell(),
                        )
                        CarrierLine(roomy, cells) { weight, text ->
                            Text(text, Modifier.weight(weight), style = value, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                fontWeight = if (tokens.boldValues) FontWeight.SemiBold else null,
                                color = if (row.inactive) colors.onSurfaceVariant else colors.onSurface)
                        }
                    }
                }
            }
        }
        if (!footnote.isNullOrBlank()) {
            Text(footnote, style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 0.sp),
                color = colors.onSurfaceVariant)
        }
    }
}

@Composable
private fun carrierHeader(roomy: Boolean): List<String> = listOfNotNull(
    stringResource(R.string.carrier_table_role), stringResource(R.string.diag_band),
    if (roomy) "BW MHz" else null, "ARFCN", "PCI", "RSRP dBm", if (roomy) "RSRQ dB" else null, "SINR dB",
)

private val roomyWeights = listOf(1.25f, 0.8f, 0.7f, 1.15f, 0.7f, 0.95f, 0.85f, 0.85f)
private val narrowWeights = listOf(1.25f, 0.8f, 1.2f, 0.7f, 1.0f, 0.9f)

@Composable
private fun CarrierLine(
    roomy: Boolean,
    texts: List<String>,
    cell: @Composable RowScope.(Float, String) -> Unit,
) {
    val tokens = LocalUiTokens.current
    val weights = if (roomy) roomyWeights else narrowWeights
    Row(Modifier.fillMaxWidth().defaultMinSize(minHeight = tokens.rowMinHeight).padding(vertical = tokens.rowPadding / 2f),
        horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
        texts.forEachIndexed { index, text -> cell(weights.getOrElse(index) { 1f }, text) }
    }
}

/* ---------------------------------------------------------------- parameter grid */

/**
 * Label/value cells in as many columns as the style allows for the available width. Long values
 * take a whole row. [lastRow] is appended as one full-width row (used for interactive selectors).
 */
@Composable
internal fun ParameterGrid(fields: List<DiagField>, lastRow: (@Composable () -> Unit)? = null) {
    val tokens = LocalUiTokens.current
    // Breakpoints are screen widths (360 dp phone -> 2 columns in the standard style); a large font
    // counts as a narrower screen so labels are not squeezed.
    val fontScale = LocalDensity.current.fontScale
    val screenWidth = LocalConfiguration.current.screenWidthDp.toFloat()
    val columns = ParameterGridLayout.columnsFor(screenWidth / fontScale.coerceAtLeast(1f), tokens.parameterColumnBreakpoints)
    Box(Modifier.fillMaxWidth()) {
        val values = remember(fields) { fields.map { it.value.signalDisplayValue() } }
        val rows = remember(values, columns, tokens.wideValueChars) {
            ParameterGridLayout.rows(values, columns, tokens.wideValueChars)
        }
        Column(Modifier.fillMaxWidth()) {
            rows.forEachIndexed { rowIndex, row ->
                key(fields[row.first()].label, row.first()) {
                    if (rowIndex > 0) StyledDivider()
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (row.size == 1 && columns > 1 && ParameterGridLayout.isWide(values[row[0]], tokens.wideValueChars)) {
                            ParameterCell(fields[row[0]].label, values[row[0]], Modifier.weight(1f))
                        } else {
                            row.forEach { index -> ParameterCell(fields[index].label, values[index], Modifier.weight(1f)) }
                            repeat(columns - row.size) { Box(Modifier.weight(1f)) }
                        }
                    }
                }
            }
            if (lastRow != null) {
                StyledDivider()
                lastRow()
            }
        }
    }
}

@Composable
private fun ParameterCell(label: String, value: String, modifier: Modifier) {
    val tokens = LocalUiTokens.current
    val colors = MaterialTheme.colorScheme
    Row(modifier.defaultMinSize(minHeight = tokens.rowMinHeight).padding(vertical = tokens.rowPadding),
        horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall.copy(fontSize = tokens.labelSize,
            letterSpacing = 0.sp), color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(value, style = MaterialTheme.typography.bodySmall.copy(fontSize = tokens.valueSize,
            fontFeatureSettings = "tnum", letterSpacing = 0.sp), textAlign = TextAlign.End,
            fontWeight = if (tokens.boldValues) FontWeight.SemiBold else FontWeight.Medium,
            color = if (value == SIGNAL_UNAVAILABLE) colors.onSurfaceVariant else colors.onSurface)
    }
}

/* ---------------------------------------------------------------- collapsible section */

private fun sectionKey(style: String, section: SignalSection) = "signal_section_${style}_${section.key}"

/** Expanded state of one section under the active style, remembered across launches. */
@Composable
internal fun rememberSectionExpanded(section: SignalSection): Pair<Boolean, (Boolean) -> Unit> {
    val context = LocalContext.current
    val style = LocalInterfaceStyle.current
    val tokens = LocalUiTokens.current
    var expanded by remember(style, section) {
        mutableStateOf(readSectionExpanded(context, style.preferenceValue, section, !tokens.startsCollapsed(section)))
    }
    return expanded to { value: Boolean ->
        expanded = value
        runCatching {
            PreferenceManager.getDefaultSharedPreferences(context.applicationContext).edit()
                .putBoolean(sectionKey(style.preferenceValue, section), value).apply()
        }.onFailure { Timber.w(it, "Could not store signal section state %s", section.key) }
    }
}

private fun readSectionExpanded(context: Context, style: String, section: SignalSection, default: Boolean): Boolean =
    runCatching {
        PreferenceManager.getDefaultSharedPreferences(context.applicationContext)
            .getBoolean(sectionKey(style, section), default)
    }.getOrDefault(default)

/**
 * A card whose title row doubles as its summary when folded. Hidden sections draw nothing.
 * [headerExtra] sits before the chevron (for example a carrier picker).
 */
@Composable
internal fun CollapsibleSection(
    section: SignalSection,
    title: String,
    summary: String? = null,
    contentPadding: androidx.compose.ui.unit.Dp? = null,
    headerExtra: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    val tokens = LocalUiTokens.current
    if (tokens.isHidden(section)) return
    val (expanded, setExpanded) = rememberSectionExpanded(section)
    StyledCard(contentPadding = contentPadding) {
        SectionHeader(title, summary, expanded, headerExtra) { setExpanded(!expanded) }
        if (expanded) content()
    }
}

@Composable
internal fun SectionHeader(
    title: String,
    summary: String?,
    expanded: Boolean,
    extra: (@Composable () -> Unit)? = null,
    onToggle: () -> Unit,
) {
    val tokens = LocalUiTokens.current
    val colors = MaterialTheme.colorScheme
    val state = stringResource(if (expanded) R.string.section_expanded else R.string.section_collapsed)
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onToggle).semantics { stateDescription = state },
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(title, Modifier.semantics { heading() },
            style = MaterialTheme.typography.titleSmall.copy(fontSize = tokens.titleSize, letterSpacing = 0.sp),
            maxLines = 1)
        Text(summary.orEmpty(), Modifier.weight(1f),
            style = MaterialTheme.typography.labelSmall.copy(fontSize = tokens.kpiLabelSize, fontFeatureSettings = "tnum",
                letterSpacing = 0.sp),
            color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        extra?.invoke()
        Icon(if (expanded) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown, null,
            tint = colors.onSurfaceVariant)
    }
}

/** Shown at the end of the signal page when the style hides blocks; tapping returns to the standard style. */
@Composable
internal fun HiddenSectionsHint() {
    val context = LocalContext.current
    Text(
        stringResource(R.string.interface_style_hidden_hint),
        Modifier.fillMaxWidth().clickable(role = Role.Button) {
            ThemePref.setInterfaceStyle(context, InterfaceStyle.STANDARD.preferenceValue)
        }.padding(horizontal = 24.dp, vertical = 12.dp),
        style = MaterialTheme.typography.labelMedium.copy(letterSpacing = 0.sp),
        color = MaterialTheme.colorScheme.primary,
        textAlign = TextAlign.Center,
    )
}
