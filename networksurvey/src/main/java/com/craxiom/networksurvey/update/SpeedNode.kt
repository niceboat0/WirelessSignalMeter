package com.craxiom.networksurvey.update

/**
 * 测速预设节点（仅来自本地缓存，见 [SpeedNodeRepository]）。
 */
data class SpeedNode(
    val name: String,
    val url: String
)
