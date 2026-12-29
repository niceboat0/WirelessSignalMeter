package com.craxiom.networksurvey.ui.common

import org.junit.Assert.assertEquals
import org.junit.Test

class ParameterGridLayoutTest {
    private val breakpoints = listOf(360, 600, 840)

    @Test fun columnsGrowAtEachBreakpoint() {
        assertEquals(1, ParameterGridLayout.columnsFor(320f, breakpoints))
        assertEquals(2, ParameterGridLayout.columnsFor(360f, breakpoints))
        assertEquals(2, ParameterGridLayout.columnsFor(411f, breakpoints))
        assertEquals(3, ParameterGridLayout.columnsFor(700f, breakpoints))
        assertEquals(4, ParameterGridLayout.columnsFor(900f, breakpoints))
        assertEquals(4, ParameterGridLayout.columnsFor(5000f, listOf(1, 2, 3, 4, 5)))
    }

    @Test fun shortValuesPairUpAndLongValuesTakeAWholeRow() {
        val values = listOf("123", "n78", "460/11 · 460/03", "6789", "30 kHz\nDL 7 / UL 2", "TDD", "4")
        assertEquals(
            listOf(listOf(0, 1), listOf(2), listOf(3), listOf(4), listOf(5, 6)),
            ParameterGridLayout.rows(values, columns = 2, wideValueChars = 14),
        )
    }

    @Test fun threeColumnsFillRowsInOrder() {
        val values = (1..7).map(Int::toString)
        assertEquals(listOf(listOf(0, 1, 2), listOf(3, 4, 5), listOf(6)),
            ParameterGridLayout.rows(values, columns = 3, wideValueChars = 10))
    }

    @Test fun singleColumnKeepsOneFieldPerRow() {
        assertEquals(listOf(listOf(0), listOf(1)), ParameterGridLayout.rows(listOf("a", "a very long value here"), 1, 5))
    }
}
