package com.craxiom.networksurvey.ui.theme

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UiTokensTest {
    private val standard = InterfaceStyle.STANDARD.tokens
    private val engineering = InterfaceStyle.ENGINEERING.tokens
    private val dashboard = InterfaceStyle.DASHBOARD.tokens
    private val outdoor = InterfaceStyle.OUTDOOR.tokens
    private val minimal = InterfaceStyle.MINIMAL.tokens

    @Test fun standardIsTheDefaultAndKeepsTheClassicCardGeometry() {
        assertEquals(InterfaceStyle.STANDARD, InterfaceStyle.DEFAULT)
        assertEquals(24.dp, standard.cardRadius)
        assertEquals(16.dp, standard.cardPadding)
        assertEquals(12.dp, standard.cardSpacing)
        assertEquals(KpiLayout.GRID, standard.kpiLayout)
        assertFalse(standard.compactTitleBar)
        assertTrue(standard.hiddenSections.isEmpty())
    }

    @Test fun engineeringIsTheDensestStyle() {
        InterfaceStyle.entries.filter { it != InterfaceStyle.ENGINEERING }.forEach { other ->
            assertTrue(other.name, engineering.rowMinHeight < other.tokens.rowMinHeight)
            assertTrue(other.name, engineering.cardPadding <= other.tokens.cardPadding)
            assertTrue(other.name, engineering.parameterColumnBreakpoints.first() <
                other.tokens.parameterColumnBreakpoints.first() || other == InterfaceStyle.ENGINEERING)
        }
        assertTrue(engineering.compactTitleBar)
        assertTrue(engineering.unitsInHeader)
        assertEquals(KpiLayout.TABLE, engineering.kpiLayout)
        assertTrue(engineering.startsCollapsed(SignalSection.DETAILS_CONFIG))
        assertTrue(engineering.startsCollapsed(SignalSection.NAS))
        // A 411 dp phone in portrait gets three parameter columns.
        assertEquals(3, 1 + engineering.parameterColumnBreakpoints.count { 411 >= it })
    }

    @Test fun dashboardUsesBigTilesAndFoldsTheDetails() {
        assertEquals(KpiLayout.TILES, dashboard.kpiLayout)
        assertTrue(dashboard.kpiValueSize.value >= 2 * standard.kpiValueSize.value - 1)
        assertEquals(DividerWeight.NONE, dashboard.divider)
        listOf(SignalSection.SERVING_PARAMETERS, SignalSection.SCHEDULING, SignalSection.NAS).forEach {
            assertTrue(it.name, dashboard.startsCollapsed(it))
        }
    }

    @Test fun outdoorIsLargerBolderAndHighContrast() {
        assertTrue(outdoor.highContrast)
        assertTrue(outdoor.boldValues)
        assertTrue(outdoor.typeScale > 1.1f)
        assertTrue(outdoor.valueSize > standard.valueSize)
        assertEquals(DividerWeight.BOLD, outdoor.divider)
        assertTrue(outdoor.signalBarHeight > standard.signalBarHeight)
        assertEquals(KpiLayout.LARGE_GRID, outdoor.kpiLayout)
        // Portrait phones keep one wide parameter column for the large type.
        assertEquals(1, 1 + outdoor.parameterColumnBreakpoints.count { 411 >= it })
    }

    @Test fun minimalShowsOnlySummaryAndHeadlineGrid() {
        val visible = SignalSection.entries.filterNot(minimal::isHidden)
        assertEquals(listOf(SignalSection.SUMMARY, SignalSection.KPI), visible)
    }

    @Test fun everyPairOfStylesDiffersInAtLeastTwoDimensions() {
        fun dimensions(t: UiTokens) = listOf(
            t.kpiLayout to t.hiddenSections,                   // page structure
            t.rowMinHeight to t.parameterColumnBreakpoints,    // density
            t.typeScale to t.kpiValueSize,                     // type size
            t.highContrast to t.divider,                       // colour / contrast
        )
        val styles = InterfaceStyle.entries
        for (i in styles.indices) for (j in i + 1 until styles.size) {
            val a = dimensions(styles[i].tokens)
            val b = dimensions(styles[j].tokens)
            val differing = a.indices.count { a[it] != b[it] }
            assertTrue("${styles[i]} vs ${styles[j]}", differing >= 2)
        }
    }

    @Test fun compatibilityAccessorsReadTheTokens() {
        InterfaceStyle.entries.forEach { style ->
            assertEquals(style.tokens.cardRadius, style.cardRadius)
            assertEquals(style.tokens.cardSpacing, style.sectionSpacing)
            assertEquals(style.tokens.rowPadding, style.parameterRowPadding)
        }
    }
}
