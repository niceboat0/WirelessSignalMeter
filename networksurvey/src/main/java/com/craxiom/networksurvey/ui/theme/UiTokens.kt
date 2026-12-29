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
        private val defaultCollapsed = setOf(SignalSection.MODULATION)

        val Classic = UiTokens(
            cardRadius = 24.dp, cardPadding = 16.dp, cardSpacing = 12.dp, screenMargin = 16.dp,
            cardContentSpacing = 8.dp, cardBorder = 0.dp, rowMinHeight = 24.dp, rowPadding = 6.dp,
            parameterColumnBreakpoints = listOf(360, 600, 840), wideValueChars = 14,
            compactTitleBar = false, typeScale = 1f,
            labelSize = 12.sp, valueSize = 12.sp, titleSize = 14.sp, kpiValueSize = 15.sp, kpiLabelSize = 11.sp,
            monospaceTableNumbers = false, boldValues = false, divider = DividerWeight.HAIRLINE,
            signalBarHeight = 5.dp, chartHeight = 144.dp, neighborVisibleRows = 4,
            kpiLayout = KpiLayout.GRID, unitsInHeader = false, highContrast = false,
            collapsedSections = defaultCollapsed, hiddenSections = emptySet(),
        )

        val Minimal = Classic.copy(cardRadius = 8.dp)

        val Compact = Classic.copy(
            cardRadius = 4.dp, cardPadding = 8.dp, cardSpacing = 4.dp, screenMargin = 8.dp,
            cardContentSpacing = 2.dp, rowMinHeight = 20.dp, rowPadding = 2.dp,
            parameterColumnBreakpoints = listOf(320, 480, 680), compactTitleBar = true,
            signalBarHeight = 3.dp, neighborVisibleRows = 6, unitsInHeader = true,
        )
    }
}

val LocalUiTokens = staticCompositionLocalOf { UiTokens.Classic }
