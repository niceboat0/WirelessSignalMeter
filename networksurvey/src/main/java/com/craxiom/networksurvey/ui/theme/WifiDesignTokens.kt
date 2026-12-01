package com.craxiom.networksurvey.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/**
 * Colors for the redesigned Wi-Fi list and Network Details screens.
 *
 * Scoped to Wi-Fi screens; cellular keeps [com.craxiom.networksurvey.util.ColorUtils]
 * with its own 5-bucket ramp so neither screen drifts visually.
 */
object WifiTokens {

    /**
     * 原来的固定青蓝 #03A9F4 不跟随自定义主题色。改为 @Composable 读
     * MaterialTheme.colorScheme.primary，使 Wi-Fi/PLMN/Watchlist 模块的选中项、
     * 光标色、强调色全部自动跟随用户在设置页选择的自定义主题色（蓝/绿/紫/橙）。
     */
    val SsidAccent: Color
        @Composable get() = MaterialTheme.colorScheme.primary

    val SsidSoft: Color
        @Composable get() = MaterialTheme.colorScheme.primary.copy(alpha = 0.15f)

    val InkFaint: Color
        @Composable get() = MaterialTheme.colorScheme.outline

    val SignalStrong = Color(0xFF388E3C)
    val SignalGood = Color(0xFFFBC02D)
    val SignalFair = Color(0xFFF57C00)
    val SignalWeak = Color(0xFFD32F2F)
    val SignalVeryWeak = Color(0xFFD50000)
}
