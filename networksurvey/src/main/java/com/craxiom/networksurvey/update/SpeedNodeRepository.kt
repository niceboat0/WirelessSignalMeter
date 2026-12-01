package com.craxiom.networksurvey.update

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * 测速预设节点（只读本地缓存）。
 *
 * 节点列表原先从旧的 HTTP 服务（47.108.209.162:9000 / rsrp.cn:9000）拉取，该服务已下线，
 * 远程拉取已移除。这里只读取此前缓存到 SharedPreferences 的节点，并且只保留 HTTPS 节点：
 * 应用的 network_security_config 默认禁止明文流量，HTTP 节点即使显示也无法测速。
 * 用户手动输入的地址和"已保存"的服务器不受影响。
 */
object SpeedNodeRepository {
    private const val PREFS = "speed_node_prefs"
    private const val KEY_CACHE = "cached_nodes"

    /** 此前缓存的 HTTPS 预设节点；没有缓存时返回空列表 */
    fun cached(context: Context): List<SpeedNode> {
        return try {
            val json = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_CACHE, "") ?: return emptyList()
            parse(json)
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** 解析节点 JSON：[{name,url}] 数组或 {"nodes":[...]} 对象；name 非空且 url 为 https 才收录 */
    internal fun parse(json: String): List<SpeedNode> {
        return try {
            val arr: JSONArray? = if (json.trimStart().startsWith("[")) {
                JSONArray(json)
            } else {
                JSONObject(json).optJSONArray("nodes")
            }
            val list = ArrayList<SpeedNode>()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val name = o.optString("name", "")
                    val url = o.optString("url", "")
                    if (name.isNotEmpty() && url.startsWith("https://", ignoreCase = true)) {
                        list.add(SpeedNode(name, url))
                    }
                }
            }
            list
        } catch (_: Exception) {
            emptyList()
        }
    }
}
