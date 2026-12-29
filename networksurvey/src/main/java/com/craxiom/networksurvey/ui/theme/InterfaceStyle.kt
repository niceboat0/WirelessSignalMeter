package com.craxiom.networksurvey.ui.theme

import androidx.annotation.StringRes
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.unit.Dp
import com.craxiom.networksurvey.R
import com.craxiom.networksurvey.util.ThemePref

enum class InterfaceStyle(
    val preferenceValue: String,
    @param:StringRes val labelRes: Int,
    val tokens: UiTokens,
) {
    CLASSIC(ThemePref.STYLE_CLASSIC, R.string.interface_style_classic, UiTokens.Classic),
    MINIMAL(ThemePref.STYLE_MINIMAL, R.string.interface_style_minimal, UiTokens.Minimal),
    COMPACT(ThemePref.STYLE_COMPACT, R.string.interface_style_compact, UiTokens.Compact);

    val cardRadius: Dp get() = tokens.cardRadius
    val cardPadding: Dp get() = tokens.cardPadding
    val sectionSpacing: Dp get() = tokens.cardSpacing
    val parameterRowPadding: Dp get() = tokens.rowPadding

    companion object {
        fun fromPreference(value: String): InterfaceStyle =
            entries.firstOrNull { it.preferenceValue == value } ?: CLASSIC
    }
}

val LocalInterfaceStyle = staticCompositionLocalOf { InterfaceStyle.CLASSIC }
