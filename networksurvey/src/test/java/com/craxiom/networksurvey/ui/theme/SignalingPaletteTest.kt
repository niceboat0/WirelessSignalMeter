package com.craxiom.networksurvey.ui.theme

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertTrue
import org.junit.Test

/** Every signalling ink keeps WCAG AA (4.5:1) against the page background of its theme. */
class SignalingPaletteTest {
    private fun inks(p: SignalingPalette) = mapOf(
        "uplink" to p.uplink, "downlink" to p.downlink, "good" to p.good, "bad" to p.bad,
        "rrcNr" to p.rrcNr, "rrcLte" to p.rrcLte, "nas5gs" to p.nas5gs, "nasEps" to p.nasEps,
        "ims" to p.ims, "other" to p.other,
    )

    @Test
    fun inksReadableOnBackground() {
        for (dark in listOf(false, true)) for (hc in listOf(false, true)) {
            val background = if (dark) Color(0xFF111318) else Color(0xFFFFFFFF)
            for ((name, ink) in inks(SignalingPalette.of(dark, hc))) {
                val ratio = SignalingPalette.contrast(ink, background)
                assertTrue("$name dark=$dark hc=$hc ratio=$ratio", ratio >= 4.5)
            }
        }
    }

    @Test
    fun badInkReadableOnItsContainer() {
        for (dark in listOf(false, true)) for (hc in listOf(false, true)) {
            val p = SignalingPalette.of(dark, hc)
            val background = if (dark) Color(0xFF111318) else Color(0xFFFFFFFF)
            val container = p.badContainer.compositeOver(background)
            assertTrue("dark=$dark hc=$hc", SignalingPalette.contrast(p.bad, container) >= 4.5)
        }
    }

    private fun Color.compositeOver(bg: Color): Color {
        val a = alpha
        return Color(red * a + bg.red * (1 - a), green * a + bg.green * (1 - a), blue * a + bg.blue * (1 - a), 1f)
    }
}
