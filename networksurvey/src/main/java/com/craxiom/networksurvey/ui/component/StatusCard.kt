package com.craxiom.networksurvey.ui.component

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Error
import androidx.compose.material.icons.rounded.Warning
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * KernelSU 风格 StatusCard。
 *
 * 设计参考：KernelSU Manager 首页状态卡——大色块 + 右下角大图标 + 多级文字 + 状态标签。
 * 三态：
 * - 正常（绿色）：secondaryContainer 背景 + CheckCircle 大图标
 * - 警告（琥珀色）：tertiaryContainer 背景 + Warning 大图标
 * - 异常（红色）：errorContainer 背景 + Error 大图标
 *
 * @param status 状态类型
 * @param title 主标题（如 "工作中" / "无服务"）
 * @param subtitle 副标题（如版本号/制式信息）
 * @param tags 状态标签列表（如 "5G" / "LTE"）
 * @param onClick 点击回调（可选）
 */

enum class StatusCardType {
    NORMAL,   // 正常（绿色）
    WARNING,  // 警告（琥珀色）
    ERROR     // 异常（红色）
}

/**
 * 状态标签（小药丸）。
 */
@Composable
fun StatusTag(
    text: String,
    modifier: Modifier = Modifier
) {
    Surface(modifier = modifier,
        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.15f)
    ) {
        Text(
            text = text,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
        )
    }
}

