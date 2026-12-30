package com.craxiom.networksurvey.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.isSpecified

/** Pure black / white text and outlines on flat surfaces, for reading in direct sunlight. */
internal fun ColorScheme.highContrast(dark: Boolean): ColorScheme = if (dark) copy(
    background = Color.Black,
    onBackground = Color.White,
    surface = Color(0xFF101010),
    onSurface = Color.White,
    onSurfaceVariant = Color(0xFFE6E6E6),
    surfaceContainerLow = Color(0xFF101010),
    surfaceContainer = Color(0xFF181818),
    surfaceContainerHigh = Color(0xFF262626),
    surfaceContainerHighest = Color(0xFF3A3A3A),
    outline = Color.White,
    outlineVariant = Color(0xFFBDBDBD),
) else copy(
    background = Color(0xFFE4E4E4),
    onBackground = Color.Black,
    surface = Color.White,
    onSurface = Color.Black,
    onSurfaceVariant = Color(0xFF1A1A1A),
    surfaceContainerLow = Color.White,
    surfaceContainer = Color(0xFFF2F2F2),
    surfaceContainerHigh = Color(0xFFE0E0E0),
    surfaceContainerHighest = Color(0xFFBDBDBD),
    outline = Color.Black,
    outlineVariant = Color(0xFF333333),
)

private fun TextStyle.scaled(factor: Float) = copy(
    fontSize = if (fontSize.isSpecified) fontSize * factor else fontSize,
    lineHeight = if (lineHeight.isSpecified) lineHeight * factor else lineHeight,
)

/** The app typography with every size multiplied by [factor]. */
internal fun Typography.scaled(factor: Float): Typography = if (factor == 1f) this else Typography(
    displayLarge = displayLarge.scaled(factor), displayMedium = displayMedium.scaled(factor),
    displaySmall = displaySmall.scaled(factor), headlineLarge = headlineLarge.scaled(factor),
    headlineMedium = headlineMedium.scaled(factor), headlineSmall = headlineSmall.scaled(factor),
    titleLarge = titleLarge.scaled(factor), titleMedium = titleMedium.scaled(factor),
    titleSmall = titleSmall.scaled(factor), bodyLarge = bodyLarge.scaled(factor),
    bodyMedium = bodyMedium.scaled(factor), bodySmall = bodySmall.scaled(factor),
    labelLarge = labelLarge.scaled(factor), labelMedium = labelMedium.scaled(factor),
    labelSmall = labelSmall.scaled(factor),
)

/**
 * Renders [content] as if [style] were active (tokens, contrast and type scale) without changing
 * the stored preference. Used by the style previews in settings.
 */
@Composable
internal fun InterfaceStyleScope(style: InterfaceStyle, content: @Composable () -> Unit) {
    val base = MaterialTheme.colorScheme
    val dark = base.background.luminance() < 0.5f
    val colors = remember(base, style, dark) { if (style.tokens.highContrast) base.highContrast(dark) else base }
    val typography = remember(style) { AppTypography.scaled(style.tokens.typeScale) }
    CompositionLocalProvider(LocalInterfaceStyle provides style, LocalUiTokens provides style.tokens) {
        MaterialTheme(colorScheme = colors, typography = typography, content = content)
    }
}
