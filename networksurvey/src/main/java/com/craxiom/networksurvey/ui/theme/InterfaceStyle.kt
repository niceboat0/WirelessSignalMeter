package com.craxiom.networksurvey.ui.theme

import androidx.annotation.StringRes
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.unit.Dp
import com.craxiom.networksurvey.R

/**
 * Interface styles. Each one differs from the others in at least two of: page structure,
 * density, type size and colour contrast. The values live in [UiTokens].
 */
enum class InterfaceStyle(
    val preferenceValue: String,
    @param:StringRes val labelRes: Int,
    @param:StringRes val descriptionRes: Int,
    val tokens: UiTokens,
) {
    STANDARD(InterfaceStylePreference.STANDARD, R.string.interface_style_standard,
        R.string.interface_style_standard_summary, UiTokens.Standard),
    ENGINEERING(InterfaceStylePreference.ENGINEERING, R.string.interface_style_engineering,
        R.string.interface_style_engineering_summary, UiTokens.Engineering),
    DASHBOARD(InterfaceStylePreference.DASHBOARD, R.string.interface_style_dashboard,
        R.string.interface_style_dashboard_summary, UiTokens.Dashboard),
    OUTDOOR(InterfaceStylePreference.OUTDOOR, R.string.interface_style_outdoor,
        R.string.interface_style_outdoor_summary, UiTokens.Outdoor),
    MINIMAL(InterfaceStylePreference.MINIMAL, R.string.interface_style_minimal,
        R.string.interface_style_minimal_summary, UiTokens.Minimal);

    val cardRadius: Dp get() = tokens.cardRadius
    val cardPadding: Dp get() = tokens.cardPadding
    val sectionSpacing: Dp get() = tokens.cardSpacing
    val parameterRowPadding: Dp get() = tokens.rowPadding

    companion object {
        val DEFAULT = STANDARD

        /** Accepts current and legacy stored values. */
        fun fromPreference(value: String?): InterfaceStyle {
            val migrated = InterfaceStylePreference.migrate(value)
            return entries.firstOrNull { it.preferenceValue == migrated } ?: DEFAULT
        }
    }
}

val LocalInterfaceStyle = staticCompositionLocalOf { InterfaceStyle.DEFAULT }
