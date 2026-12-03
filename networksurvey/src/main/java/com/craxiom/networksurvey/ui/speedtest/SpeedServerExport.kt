package com.craxiom.networksurvey.ui.speedtest

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * Saved speed-test servers as a plain JSON file the user keeps outside the app (#84).
 *
 * Profiles in the app are encrypted with an Android Keystore key and backup is off, so an
 * uninstall loses both the data and the key. This file is the way to carry them across a
 * reinstall. Passwords are left out unless the user asks for them.
 */
internal const val SPEED_EXPORT_FORMAT = "wsm-speed-servers"
internal const val SPEED_EXPORT_VERSION = 1
private const val MAX_IMPORT = 50
internal const val MAX_SPEED_IMPORT_BYTES = 1_000_000

internal fun readSpeedServerImport(input: InputStream): String {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val count = input.read(buffer, 0, minOf(buffer.size, MAX_SPEED_IMPORT_BYTES - output.size() + 1))
        if (count < 0) return output.toString("UTF-8")
        if (output.size() + count > MAX_SPEED_IMPORT_BYTES) throw SpeedImportException("文件过大")
        output.write(buffer, 0, count)
    }
}

internal fun exportSpeedServers(servers: List<SpeedServer>, includePasswords: Boolean): String {
    val array = JSONArray()
    servers.forEach { server ->
        array.put(JSONObject()
            .put("protocol", server.protocol.name).put("address", server.address)
            .put("download", server.downloadPath).put("upload", server.uploadPath)
            .put("user", server.user).put("passive", server.passive)
            .put("name", server.name).put("upload_mode", server.uploadMode)
            .put("timeout", server.timeoutSeconds).put("ip_family", server.ipFamily.name)
            .apply { if (includePasswords && server.password.isNotEmpty()) put("password", server.password) })
    }
    return JSONObject().put("format", SPEED_EXPORT_FORMAT).put("version", SPEED_EXPORT_VERSION)
        .put("servers", array).toString(2)
}

internal class SpeedImportException(message: String) : Exception(message)

/** Reads a file written by [exportSpeedServers]; entries with no address or an unknown protocol are skipped. */
internal fun importSpeedServers(text: String): List<SpeedServer> {
    val root = runCatching { JSONObject(text) }.getOrNull()
        ?: throw SpeedImportException("文件不是有效的 JSON")
    if (root.optString("format") != SPEED_EXPORT_FORMAT) throw SpeedImportException("不是无线无忧导出的测速服务器文件")
    if (root.optInt("version", 0) > SPEED_EXPORT_VERSION) throw SpeedImportException("文件版本较新，请先升级 App")
    if (root.optInt("version", 0) < 1) throw SpeedImportException("文件版本无效")
    val array = root.optJSONArray("servers") ?: throw SpeedImportException("文件里没有服务器")
    val servers = ArrayList<SpeedServer>()
    for (index in 0 until minOf(array.length(), MAX_IMPORT)) {
        val json = array.optJSONObject(index) ?: continue
        val protocol = SpeedProtocol.entries.firstOrNull { it.name.equals(json.optString("protocol"), true) } ?: continue
        val address = json.optString("address").trim()
        if (address.isEmpty()) continue
        servers.add(SpeedServer(protocol, address, json.optString("download"), json.optString("upload"),
            json.optString("user"), json.optString("password"), json.optBoolean("passive", true),
            json.optString("name").trim(), json.optBoolean("upload_mode", false),
            json.optInt("timeout", DEFAULT_SPEED_TIMEOUT_SECONDS),
            IpFamily.entries.firstOrNull { it.name == json.optString("ip_family") } ?: IpFamily.AUTO))
    }
    if (servers.isEmpty()) throw SpeedImportException("文件里没有可用的服务器")
    return servers
}

/**
 * Merges imported profiles into [saved]. An imported profile without a password keeps the
 * password of the saved profile it replaces, so importing a password-free file does not wipe
 * passwords already on the device.
 */
internal fun mergeImportedServers(saved: List<SpeedServer>, imported: List<SpeedServer>): List<SpeedServer> =
    imported.asReversed().fold(saved) { list, server ->
        val keep = if (server.password.isNotEmpty()) server else {
            val previous = list.firstOrNull { sameProfile(it, server) }
            server.copy(password = previous?.password.orEmpty())
        }
        mergeSavedServer(list, keep)
    }

private fun sameProfile(a: SpeedServer, b: SpeedServer): Boolean {
    val name = b.name.trim()
    return if (name.isNotEmpty()) a.name.trim().equals(name, ignoreCase = true)
    else a.name.isBlank() && a.protocol == b.protocol && a.address == b.address && a.user == b.user &&
        a.downloadPath == b.downloadPath && a.uploadPath == b.uploadPath && a.uploadMode == b.uploadMode
}
