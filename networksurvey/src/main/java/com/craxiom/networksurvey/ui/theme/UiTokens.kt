package com.craxiom.networksurvey.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Collapsible or hideable blocks of the signal page. Each style decides how they start. */
enum class SignalSection(val key: String) {
    SUMMARY("summary"),
    KPI("kpi"),
    CARRIERS("carriers"),
    SERVING_PARAMETERS("serving"),
    NEIGHBORS("neighbors"),
    CANDIDATES("candidates"),
    TREND("trend"),
    DETAILS_RADIO("details_radio"),
    DETAILS_CONFIG("details_config"),
    DETAILS_POWER("details_power"),
    NAS("nas"),
    THROUGHPUT("throughput"),
    SCHEDULING("scheduling"),
    MODULATION("modulation"),
}

/** How the eight headline readings (RSRP RSRQ SINR TA / CQI Rank DL-MCS BLER) are drawn. */
enum class KpiLayout {
    /** 4 x 2 cells: small label, value with unit, thin bar under the first three. */
    GRID,

    /** One header row with units and one value row per line, no bars. */
    TABLE,

    /** Two large tiles (RSRP, SINR) with a sparkline, then six small tiles. */
    TILES,

    /** 2 x 4 large cells with a thick bar, for reading at arm's length. */
    LARGE_GRID,
}

enum class DividerWeight { NONE, HAIRLINE, BOLD }

/** How one row of the signalling list is laid out. */
enum class SignalingRowStyle {
    /** One line: time, short layer tag, arrow, name (QXDM-like). */
    TABLE,

    /** Layer pill, arrow and name; channel / PCI / ARFCN / size underneath; time on the right. */
    TWO_LINE,

    /** Layer pill, name, then time and info underneath; no dividers. */
    CARD,

    /** Solid pill, large bold name, time underneath; at least 48 dp tall. */
    LARGE,
}

/**
 * Design tokens of one interface style. Every screen reads spacing, density and type sizes from
 * here instead of hard-coding them, so a style changes the whole app at once.
 */
@Immutable
data class UiTokens(
    val cardRadius: Dp,
    val cardPadding: Dp,
    /** Vertical gap between two cards. */
    val cardSpacing: Dp,
    /** Horizontal margin between the screen edge and a card. */
    val screenMargin: Dp,
    /** Gap between the blocks inside one card. */
    val cardContentSpacing: Dp,
    val cardBorder: Dp,
    val rowMinHeight: Dp,
    /** Vertical padding above and below one parameter row. */
    val rowPadding: Dp,
    /** Width in dp from which the parameter grid gains a column (one entry per extra column). */
    val parameterColumnBreakpoints: List<Int>,
    /** A value longer than this many characters takes a whole grid row. */
    val wideValueChars: Int,
    val compactTitleBar: Boolean,
    /** Multiplier applied to the app typography. */
    val typeScale: Float,
    val labelSize: TextUnit,
    val valueSize: TextUnit,
    val titleSize: TextUnit,
    val kpiValueSize: TextUnit,
    val kpiLabelSize: TextUnit,
    /** Numbers use tabular figures; monospace is only used for the pure number columns of tables. */
    val monospaceTableNumbers: Boolean,
    val boldValues: Boolean,
    val divider: DividerWeight,
    val signalBarHeight: Dp,
    val chartHeight: Dp,
    val neighborVisibleRows: Int,
    val kpiLayout: KpiLayout,
    /** Units are printed once in column headers instead of after every value. */
    val unitsInHeader: Boolean,
    val highContrast: Boolean,
    val signalingRows: SignalingRowStyle,
    val collapsedSections: Set<SignalSection>,
    val hiddenSections: Set<SignalSection>,
) {
    fun isHidden(section: SignalSection) = section in hiddenSections

    fun startsCollapsed(section: SignalSection) = section in collapsedSections

    val dividerThickness: Dp
        get() = when (divider) {
            DividerWeight.NONE -> 0.dp
            DividerWeight.HAIRLINE -> 0.5.dp
            DividerWeight.BOLD -> 2.dp
        }

    companion object {
        /** Default. Close to the former classic cards, now built from the shared components. */
        val Standard = UiTokens(
            cardRadius = 24.dp, cardPadding = 16.dp, cardSpacing = 12.dp, screenMargin = 16.dp,
            cardContentSpacing = 8.dp, cardBorder = 0.dp, rowMinHeight = 24.dp, rowPadding = 6.dp,
            parameterColumnBreakpoints = listOf(360, 600, 840), wideValueChars = 14,
            compactTitleBar = false, typeScale = 1f,
            labelSize = 12.sp, valueSize = 12.sp, titleSize = 14.sp, kpiValueSize = 15.sp, kpiLabelSize = 11.sp,
            monospaceTableNumbers = false, boldValues = false, divider = DividerWeight.HAIRLINE,
            signalBarHeight = 5.dp, chartHeight = 144.dp, neighborVisibleRows = 4,
            kpiLayout = KpiLayout.GRID, unitsInHeader = false, highContrast = false,
            signalingRows = SignalingRowStyle.TWO_LINE,
            collapsedSections = setOf(SignalSection.DETAILS_CONFIG, SignalSection.MODULATION),
            hiddenSections = emptySet(),
        )

        /** Densest: small title bar, units in column headers, all tables, static blocks folded. */
        val Engineering = Standard.copy(
            cardRadius = 2.dp, cardPadding = 8.dp, cardSpacing = 4.dp, screenMargin = 6.dp,
            cardContentSpacing = 2.dp, rowMinHeight = 18.dp, rowPadding = 1.dp,
            parameterColumnBreakpoints = listOf(280, 400, 600), wideValueChars = 10,
            compactTitleBar = true, typeScale = 0.92f,
            labelSize = 10.5.sp, valueSize = 11.5.sp, titleSize = 12.sp, kpiValueSize = 13.sp, kpiLabelSize = 10.sp,
            monospaceTableNumbers = true, signalBarHeight = 2.dp, chartHeight = 96.dp, neighborVisibleRows = 8,
            kpiLayout = KpiLayout.TABLE, unitsInHeader = true, signalingRows = SignalingRowStyle.TABLE,
            collapsedSections = setOf(
                SignalSection.TREND, SignalSection.DETAILS_CONFIG, SignalSection.DETAILS_POWER,
                SignalSection.NAS, SignalSection.MODULATION, SignalSection.CANDIDATES,
            ),
        )

        /** Glanceable: big tiles with sparklines up top, detail blocks folded, no row dividers. */
        val Dashboard = Standard.copy(
            cardRadius = 20.dp, cardPadding = 14.dp, cardSpacing = 10.dp, screenMargin = 12.dp,
            cardContentSpacing = 10.dp, rowPadding = 5.dp, compactTitleBar = true,
            valueSize = 13.sp, kpiValueSize = 30.sp, kpiLabelSize = 12.sp,
            divider = DividerWeight.NONE, signalBarHeight = 6.dp, chartHeight = 120.dp,
            kpiLayout = KpiLayout.TILES, signalingRows = SignalingRowStyle.CARD,
            collapsedSections = setOf(
                SignalSection.SERVING_PARAMETERS, SignalSection.TREND, SignalSection.DETAILS_RADIO,
                SignalSection.DETAILS_CONFIG, SignalSection.DETAILS_POWER, SignalSection.NAS,
                SignalSection.THROUGHPUT, SignalSection.SCHEDULING, SignalSection.MODULATION,
                SignalSection.CANDIDATES,
            ),
        )

        /** Sunlight: larger type, bold values, high-contrast colours, thick dividers and bars. */
        val Outdoor = Standard.copy(
            cardRadius = 12.dp, cardPadding = 16.dp, cardSpacing = 12.dp, screenMargin = 12.dp,
            cardContentSpacing = 10.dp, cardBorder = 2.dp, rowMinHeight = 34.dp, rowPadding = 6.dp,
            parameterColumnBreakpoints = listOf(520, 800, 1100), wideValueChars = 18,
            compactTitleBar = true, typeScale = 1.2f,
            labelSize = 14.sp, valueSize = 16.sp, titleSize = 17.sp, kpiValueSize = 26.sp, kpiLabelSize = 14.sp,
            boldValues = true, divider = DividerWeight.BOLD, signalBarHeight = 9.dp, chartHeight = 160.dp,
            kpiLayout = KpiLayout.LARGE_GRID, highContrast = true, signalingRows = SignalingRowStyle.LARGE,
            collapsedSections = setOf(
                SignalSection.DETAILS_CONFIG, SignalSection.DETAILS_POWER, SignalSection.NAS,
                SignalSection.MODULATION, SignalSection.CANDIDATES,
            ),
        )

        /** Summary strip and the headline grid only; every other block is hidden. */
        val Minimal = Standard.copy(
            cardRadius = 28.dp, cardPadding = 20.dp, cardSpacing = 16.dp, screenMargin = 16.dp,
            cardContentSpacing = 12.dp, rowMinHeight = 28.dp, rowPadding = 8.dp, typeScale = 1.05f,
            labelSize = 13.sp, valueSize = 14.sp, titleSize = 15.sp, kpiValueSize = 22.sp, kpiLabelSize = 12.sp,
            divider = DividerWeight.NONE, signalBarHeight = 4.dp,
            collapsedSections = emptySet(),
            hiddenSections = SignalSection.entries.toSet() - setOf(SignalSection.SUMMARY, SignalSection.KPI),
        )
    }
}

val LocalUiTokens = staticCompositionLocalOf { UiTokens.Standard }
