package com.craxiom.networksurvey.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance

/**
 * Colours of the signalling list. Direction is amber (uplink) and blue (downlink); green and red
 * are kept for success / failure so a downlink row never reads as "good". Each protocol layer has
 * its own hue. All ink colours keep at least 4.5:1 against the page background, and the outdoor
 * style ([UiTokens.highContrast]) switches to darker / lighter inks and solid layer pills.
 */
@Immutable
data class SignalingPalette(
    val uplink: Color,
    val downlink: Color,
    val good: Color,
    val bad: Color,
    val badContainer: Color,
    val rrcNr: Color,
    val rrcLte: Color,
    val nas5gs: Color,
    val nasEps: Color,
    val ims: Color,
    val other: Color,
    /** Pills are filled with the layer ink (white / black text) instead of a light tint. */
    val solidTags: Boolean,
) {
    companion object {
        fun of(dark: Boolean, highContrast: Boolean): SignalingPalette = when {
            dark && highContrast -> SignalingPalette(
                uplink = Color(0xFFFFD27A), downlink = Color(0xFFB9DAFF),
                good = Color(0xFF9BEFA8), bad = Color(0xFFFFB4AB), badContainer = Color(0xFF690005),
                rrcNr = Color(0xFFD9CCFF), rrcLte = Color(0xFF8FF2F7), nas5gs = Color(0xFFFFC2E2),
                nasEps = Color(0xFFFFCF9E), ims = Color(0xFFDCEB86), other = Color(0xFFE2E2E6), solidTags = true,
            )
            dark -> SignalingPalette(
                uplink = Color(0xFFF2B85C), downlink = Color(0xFF8EC3FF),
                good = Color(0xFF7DD88B), bad = Color(0xFFFF8A80), badContainer = Color(0x33FF5449),
                rrcNr = Color(0xFFBBA8FF), rrcLte = Color(0xFF63D3D9), nas5gs = Color(0xFFF59AC9),
                nasEps = Color(0xFFF2AE6B), ims = Color(0xFFBCCB63), other = Color(0xFFB9BCC4), solidTags = false,
            )
            highContrast -> SignalingPalette(
                uplink = Color(0xFF5C3800), downlink = Color(0xFF00387D),
                good = Color(0xFF0B4F1C), bad = Color(0xFF8C0009), badContainer = Color(0xFFFFDAD6),
                rrcNr = Color(0xFF3B1E9E), rrcLte = Color(0xFF004B4F), nas5gs = Color(0xFF7A0F4C),
                nasEps = Color(0xFF6A3500), ims = Color(0xFF3E4500), other = Color(0xFF303236), solidTags = true,
            )
            else -> SignalingPalette(
                uplink = Color(0xFF8A5300), downlink = Color(0xFF1659B0),
                good = Color(0xFF1E6B32), bad = Color(0xFFB3261E), badContainer = Color(0x29B3261E),
                rrcNr = Color(0xFF5B3CC4), rrcLte = Color(0xFF00696E), nas5gs = Color(0xFF9C2A6B),
                nasEps = Color(0xFF8A4B00), ims = Color(0xFF586300), other = Color(0xFF5D5F66), solidTags = false,
            )
        }

        /** WCAG contrast ratio, used by the tests to keep every ink readable. */
        fun contrast(a: Color, b: Color): Double {
            val la = a.luminance().toDouble()
            val lb = b.luminance().toDouble()
            return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
        }
    }
}

/** The palette for the current theme and interface style. */
@Composable
fun rememberSignalingPalette(): SignalingPalette {
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    return SignalingPalette.of(dark, LocalUiTokens.current.highContrast)
}
