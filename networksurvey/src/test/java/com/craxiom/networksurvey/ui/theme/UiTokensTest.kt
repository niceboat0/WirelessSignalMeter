package com.craxiom.networksurvey.ui.theme

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UiTokensTest {
    @Test fun classicKeepsItsCardGeometry() {
        val classic = InterfaceStyle.CLASSIC.tokens
        assertEquals(24.dp, classic.cardRadius)
        assertEquals(16.dp, classic.cardPadding)
        assertEquals(12.dp, classic.cardSpacing)
    }

    @Test fun compactIsDenserThanClassicEverywhere() {
        val classic = InterfaceStyle.CLASSIC.tokens
        val compact = InterfaceStyle.COMPACT.tokens
        assertTrue(compact.rowMinHeight < classic.rowMinHeight)
        assertTrue(compact.rowPadding < classic.rowPadding)
        assertTrue(compact.cardPadding < classic.cardPadding)
        assertTrue(compact.cardContentSpacing < classic.cardContentSpacing)
        assertTrue(compact.parameterColumnBreakpoints.first() < classic.parameterColumnBreakpoints.first())
        assertTrue(compact.neighborVisibleRows > classic.neighborVisibleRows)
    }

    @Test fun compatibilityAccessorsReadTheTokens() {
        InterfaceStyle.entries.forEach { style ->
            assertEquals(style.tokens.cardRadius, style.cardRadius)
            assertEquals(style.tokens.cardSpacing, style.sectionSpacing)
            assertEquals(style.tokens.rowPadding, style.parameterRowPadding)
        }
    }
}
