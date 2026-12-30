package com.craxiom.networksurvey.ui.common

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.craxiom.networksurvey.ui.theme.DividerWeight
import com.craxiom.networksurvey.ui.theme.LocalUiTokens
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults

/** Background of a content card under the current style and palette. */
@Composable
internal fun styledCardColor(): Color {
    val colors = MaterialTheme.colorScheme
    val tokens = LocalUiTokens.current
    return when {
        colors.surfaceContainerLow == Color.Black -> colors.surfaceBright
        tokens.highContrast -> colors.surface
        else -> colors.surfaceContainerLow
    }
}

/**
 * The one card every screen uses. Margins, radius, padding, border and inner spacing all come
 * from the active style tokens.
 */
@Composable
internal fun StyledCard(
    modifier: Modifier = Modifier,
    contentPadding: Dp? = null,
    horizontalMargin: Dp? = null,
    content: @Composable () -> Unit,
) {
    val tokens = LocalUiTokens.current
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(tokens.cardRadius)
    Card(
        modifier = modifier.fillMaxWidth()
            .padding(horizontal = horizontalMargin ?: tokens.screenMargin, vertical = tokens.cardSpacing / 2f)
            .then(if (tokens.cardBorder > 0.dp) Modifier.border(BorderStroke(tokens.cardBorder, colors.outline), shape)
                else Modifier),
        cornerRadius = tokens.cardRadius,
        insideMargin = PaddingValues(contentPadding ?: tokens.cardPadding),
        colors = CardDefaults.defaultColors(color = styledCardColor(), contentColor = colors.onSurface),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(tokens.cardContentSpacing)) {
            content()
        }
    }
}

/** Row separator. Its weight follows the style; a style without dividers draws nothing. */
@Composable
internal fun StyledDivider(modifier: Modifier = Modifier) {
    val tokens = LocalUiTokens.current
    if (tokens.divider == DividerWeight.NONE) return
    val colors = MaterialTheme.colorScheme
    HorizontalDivider(
        modifier,
        thickness = tokens.dividerThickness,
        color = if (tokens.divider == DividerWeight.BOLD) colors.outline else colors.outlineVariant.copy(alpha = 0.7f),
    )
}
