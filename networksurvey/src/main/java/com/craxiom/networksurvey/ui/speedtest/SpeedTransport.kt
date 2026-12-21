package com.craxiom.networksurvey.ui.speedtest

import android.util.Xml
import kotlinx.coroutines.*
import okhttp3.CacheControl
import okhttp3.Call
import okhttp3.Credentials
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import org.apache.commons.net.ftp.FTP
import org.apache.commons.net.ftp.FTPClient
import org.apache.commons.net.ftp.FTPReply
import org.xmlpull.v1.XmlPullParser
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.net.UnknownHostException
import java.time.Duration
import java.util.Random
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToLong

internal enum class SpeedProtocol(val label: String) { HTTP("HTTP(S)"), WebDAV("WebDAV"), FTP("FTP") }

/** Which address family a domain is dialled over (#82); an IP literal always uses its own family. */
internal enum class IpFamily(val label: String) { AUTO("自动"), IPV4("IPv4"), IPV6("IPv6") }

/**
 * Keeps the addresses of [family], in resolver order. Throws when the domain has none, so a
 * test forced to IPv6 never silently runs over IPv4.
 */
internal fun pickAddresses(host: String, addresses: List<InetAddress>, family: IpFamily): List<InetAddress> {
    val kept = when (family) {
        IpFamily.AUTO -> addresses
        IpFamily.IPV4 -> addresses.filterIsInstance<Inet4Address>()
        IpFamily.IPV6 -> addresses.filterIsInstance<Inet6Address>()
    }
    if (kept.isEmpty()) throw UnknownHostException(
        if (family == IpFamily.AUTO) "无法解析 $host" else "$host 没有 ${family.label} 地址")
    return kept
}

private val IP_LITERAL = Regex("^[0-9.]+$|:")

/** True for `1.2.3.4` or an IPv6 literal (bracketed or bare); the family switch is ignored for these. */
internal fun isIpLiteral(host: String) = IP_LITERAL.containsMatchIn(host.removePrefix("[").removeSuffix("]"))

// Clipboard line endings are not part of FTP USER/PASS. Never trim real spaces
// or join multiple lines; saved profiles and test plans use this same boundary.
internal fun ftpCredential(value: String, field: String): String {
    val clean = value.trim('\r', '\n')
    val issue = when {
        value.isNotEmpty() && clean.isEmpty() -> "只有换行符"
        '\u0000' in clean -> "含空字符（NUL）"
        '\r' in clean || '\n' in clean -> "中间含换行符"
        else -> null
    }
    if (issue != null) {
        timber.log.Timber.w("FTP %s校验失败：%s", field, issue)
        throw IllegalArgumentException("FTP $field$issue，请重新输入")
    }
    if (clean != value) timber.log.Timber.i("FTP %s已去除首尾换行符", field)
    return clean
}

internal data class SpeedServer(
    val protocol: SpeedProtocol,
    val address: String = "",
    val downloadPath: String = "",
    val uploadPath: String = "",
    val user: String = "",
    val password: String = "",
    val passive: Boolean = true,
    /** User-chosen label; when set it is the key a saved profile is stored under (#74). */
    val name: String = "",
    /** Whether this profile was saved for an upload test (FTP/WebDAV). */
    val uploadMode: Boolean = false,
    /**
     * Connect and transfer timeout in seconds as the user typed it; 0 or out-of-range values
     * fall back through [timeout]. Slow FTP servers can take ~40 s to answer (#75).
     */
    val timeoutSeconds: Int = DEFAULT_SPEED_TIMEOUT_SECONDS,
    /** Address family for a domain name (#82). */
    val ipFamily: IpFamily = IpFamily.AUTO,
) {
    /** The timeout actually used, in seconds: blank means the default, others clamp to 10–120. */
    fun timeout(): Int = if (timeoutSeconds <= 0) DEFAULT_SPEED_TIMEOUT_SECONDS
        else timeoutSeconds.coerceIn(MIN_SPEED_TIMEOUT_SECONDS, MAX_SPEED_TIMEOUT_SECONDS)

    fun http(): HttpUrl {
        val url = bracketIpv6(address).let { if ("://" in it) it else "https://$it" }.toHttpUrlOrNull()
        require(url != null && url.username.isEmpty() && url.password.isEmpty()) { "请输入有效的 HTTP(S) 地址" }
        return url.newBuilder().fragment(null).build()
    }

    fun ftp(): URI {
        val uri = runCatching {
            URI(bracketIpv6(address).let { if ("://" in it) it else "ftp://$it" }.replace(" ", "%20"))
        }.getOrNull()
        require(uri != null && uri.scheme.equals("ftp", true) && uri.host != null && uri.userInfo == null &&
            uri.query == null && uri.fragment == null && (uri.port == -1 || uri.port in 1..65535)) {
            "请输入有效的 FTP 地址，账号请填在独立字段"
        }
        return uri
    }

    fun download(): String = "/" + downloadPath.trim().ifEmpty {
        if (protocol == SpeedProtocol.FTP) ftp().path.orEmpty() else http().encodedPath
    }.trimStart('/')

    fun upload(): String {
        val configured = uploadPath.trim()
        if (configured.isNotEmpty()) return configured.trim('/').let { if (it.isEmpty()) "/" else "/$it/" }
        return download().let { if (it.endsWith('/')) it else parentDirectory(it) }
    }

    fun endpoint(upload: Boolean): String {
        if (protocol == SpeedProtocol.HTTP) return http().toString()
        val path = if (upload) upload() else download().also {
            require(!it.endsWith('/')) { "请选择具体的下载测速文件" }
        }
        require(path.none { it == '\r' || it == '\n' || it == '\u0000' }) { "服务器路径含有无效字符" }
        return if (protocol == SpeedProtocol.FTP) ftp().let { URI("ftp", null, it.host, it.port, path, null, null).toASCIIString() }
        else dav(path).toString()
    }

    fun dav(path: String): HttpUrl = http().newBuilder().encodedPath(path
        .replace(" ", "%20").replace("#", "%23").replace("?", "%3F")).query(null).build()
}

internal const val DEFAULT_SPEED_TIMEOUT_SECONDS = 60
/** Download and timed-upload length (#85: fast 5G links finished too quickly at 60 s max). */
internal const val MIN_SPEED_SECONDS = 3
internal const val MAX_SPEED_SECONDS = 9999

/** Upper bound on parallel speed test connections (#112). */
internal const val MAX_SPEED_STREAMS = 60
internal const val MIN_SPEED_TIMEOUT_SECONDS = 10
internal const val MAX_SPEED_TIMEOUT_SECONDS = 120

/**
 * How long [SpeedTransport] waits for the first byte and for the whole run. Both allow for a
 * connect that uses the full timeout before any data flows.
 */
internal fun firstByteDeadlineSeconds(timeout: Int) = timeout + 20
internal fun runDeadlineSeconds(timeout: Int, seconds: Int = 0) = 180 + timeout + seconds

/** The host to dial: a URI keeps an IPv6 literal in brackets, a socket wants it bare. */
internal fun URI.dialHost(): String = host.removePrefix("[").removeSuffix("]")

private val IPV6_LITERAL = Regex("^[0-9A-Fa-f:.]+$")

/**
 * Accepts a bare IPv6 literal (`2020::25`, `ftp://2020::25/pub/file`) by wrapping it in
 * brackets as RFC 3986 requires (#75). A port can only follow a bracketed literal
 * (`[2020::25]:21`); everything else is returned unchanged and validated by the URI parser.
 */
internal fun bracketIpv6(address: String): String {
    val trimmed = address.trim()
    val schemeEnd = trimmed.indexOf("://")
    val prefix = if (schemeEnd >= 0) trimmed.substring(0, schemeEnd + 3) else ""
    val rest = trimmed.substring(prefix.length)
    val slash = rest.indexOf('/').let { if (it < 0) rest.length else it }
    val authority = rest.substring(0, slash)
    if (authority.startsWith("[") || '@' in authority || authority.count { it == ':' } < 2 ||
        !IPV6_LITERAL.matches(authority)) return trimmed
    return "$prefix[$authority]${rest.substring(slash)}"
}

/**
 * Adds [server] to the saved list, newest first. A named profile replaces the one with the
 * same name; an unnamed one replaces an unnamed profile with the same address, account and
 * paths, so an upload and a download account on one host can be kept apart by name (#74).
 */
internal fun mergeSavedServer(saved: List<SpeedServer>, server: SpeedServer, limit: Int = 50): List<SpeedServer> {
    val name = server.name.trim()
    val kept = saved.filterNot {
        if (name.isNotEmpty()) it.name.trim().equals(name, ignoreCase = true)
        else it.name.isBlank() && it.protocol == server.protocol && it.address == server.address &&
            it.user == server.user && it.downloadPath == server.downloadPath && it.uploadPath == server.uploadPath &&
            it.uploadMode == server.uploadMode
    }
    return (listOf(server.copy(name = name)) + kept).take(limit)
}

internal fun parentDirectory(path: String) = path.trimEnd('/').substringBeforeLast('/', "") + "/"
/** [link] marks an FTP symbolic link: it may point at a directory or a file, so it is resolved on tap. */
internal data class SpeedEntry(val name: String, val path: String, val directory: Boolean, val link: Boolean = false)

/**
 * One FTP LIST entry. Mirrors such as ftp.belnet.be publish most top-level folders as symlinks
 * (pub -> mirror), which commons-net reports as not-a-directory; keep those as links (#91).
 */
internal fun ftpEntry(directory: String, name: String, isDirectory: Boolean, isSymbolicLink: Boolean): SpeedEntry =
    when {
        isDirectory -> SpeedEntry(name, "$directory$name/", directory = true)
        isSymbolicLink -> SpeedEntry(name, directory + name, directory = false, link = true)
        else -> SpeedEntry(name, directory + name, directory = false)
    }

internal fun sortEntries(entries: List<SpeedEntry>): List<SpeedEntry> =
    entries.sortedWith(compareByDescending<SpeedEntry> { it.directory || it.link }.thenBy { it.name.lowercase() })
internal data class SpeedSample(val bytes: Long, val bitsPerSecond: Long)
internal data class SpeedResult(val bytes: Long, val seconds: Double, val peak: Long, val totalBytes: Long = bytes) {
    val average get() = speedRate(bytes, seconds)
}

internal fun speedRate(bytes: Long, seconds: Double) =
    (bytes.toDouble() * 8.0 / seconds.coerceAtLeast(0.001)).roundToLong()

private const val BUFFER_SIZE = 64 * 1024
/** Avoid shared-cache hits for ordinary file URLs without altering signed/query URLs. */
internal fun cacheBypassDownloadUrl(url: HttpUrl, token: String): HttpUrl =
    if (url.encodedQuery == null) url.newBuilder().addQueryParameter("wsm_speed_run", token).build() else url
private val redirects = setOf(301, 302, 303, 307, 308)
private val binary = "application/octet-stream".toMediaType()
private val propfind = """<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/></d:prop></d:propfind>"""
    .toRequestBody("application/xml; charset=utf-8".toMediaType())

internal class SpeedTransport(private val server: SpeedServer) : Closeable {
    private val closed = AtomicBoolean()
    private val calls = ConcurrentHashMap.newKeySet<Call>()
    private val sockets = ConcurrentHashMap.newKeySet<Closeable>()
    private val origin = if (server.protocol == SpeedProtocol.FTP) null else server.http()
    private val timeout = server.timeout()
    private val client = OkHttpClient.Builder()
        .followRedirects(false)
        .retryOnConnectionFailure(false)
        .connectTimeout(timeout.toLong(), TimeUnit.SECONDS)
        .readTimeout(timeout.toLong(), TimeUnit.SECONDS)
        .writeTimeout(timeout.toLong(), TimeUnit.SECONDS)
        .dns(object : Dns {
            override fun lookup(hostname: String) = pickAddresses(hostname, Dns.SYSTEM.lookup(hostname), server.ipFamily)
        })
        .build()

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        calls.forEach(Call::cancel)
        sockets.forEach { runCatching { it.close() } }
        client.connectionPool.evictAll()
    }

    private fun checkOpen() {
        if (closed.get()) throw IOException("测速已停止")
    }

    private fun sameOrigin(a: HttpUrl, b: HttpUrl) = a.host == b.host && a.port == b.port && a.scheme == b.scheme

    private fun request(url: HttpUrl): Request.Builder {
        val request = Request.Builder().url(url).header("Accept-Encoding", "identity")
            .cacheControl(CacheControl.FORCE_NETWORK)
        if (server.protocol == SpeedProtocol.WebDAV && server.user.isNotEmpty() && origin?.let { sameOrigin(it, url) } == true) {
            request.header("Authorization", Credentials.basic(server.user, server.password, Charsets.UTF_8))
        }
        return request
    }

    private fun <T> execute(request: Request, block: (Response) -> T): T {
        val call = client.newCall(request)
        calls.add(call)
        try {
            checkOpen()
            return call.execute().use(block)
        } finally {
            calls.remove(call)
        }
    }

    private fun <T : Any> read(
        url: HttpUrl, sameServer: Boolean = false,
        build: Request.Builder.() -> Unit = {}, block: (Response, HttpUrl) -> T,
    ): T {
        var current = url
        repeat(6) {
            val (next, value) = execute(request(current).apply(build).build()) { response ->
                if (response.code !in redirects) null to block(response, current)
                else {
                    val next = response.header("Location")?.let(current::resolve)
                        ?: throw IOException("服务器重定向地址无效")
                    if ((current.isHttps && !next.isHttps) || (sameServer && !sameOrigin(url, next)) ||
                        next.username.isNotEmpty() || next.password.isNotEmpty()) {
                        throw IOException("服务器返回不允许的重定向")
                    }
                    next to null
                }
            }
            if (next == null) return requireNotNull(value)
            current = next
        }
        throw IOException("服务器重定向次数过多")
    }

    private fun Response.success() {
        if (!isSuccessful) throw IOException(when (code) {
            401, 403 -> "服务器拒绝访问（HTTP $code）"
            404 -> "找不到服务器文件（HTTP 404）"
            else -> "服务器返回 HTTP $code"
        })
    }

    private fun Response.file() {
        success()
        if (code != 200) throw IOException("下载响应 HTTP $code，预期完整文件")
        if (body?.contentType()?.subtype in setOf("html", "xhtml+xml")) throw IOException("服务器返回网页，请使用文件直链")
        if (request.method != "HEAD" && body?.contentLength() == 0L) throw IOException("测速文件为空")
    }

    private fun <T> ftp(block: (FTPClient) -> T): T {
        val uri = server.ftp()
        val ftp = FTPClient()
        val disconnect = Closeable { if (ftp.isConnected) ftp.disconnect() }
        sockets.add(disconnect)
        try {
            checkOpen()
            val user = ftpCredential(server.user, "用户名")
            val password = ftpCredential(server.password, "密码")
            ftp.connectTimeout = timeout * 1_000
            ftp.defaultTimeout = timeout * 1_000
            ftp.setDataTimeout(Duration.ofSeconds(timeout.toLong()))
            ftp.controlEncoding = "UTF-8"
            ftp.setAutodetectUTF8(true)
            val host = uri.dialHost()
            val address = if (isIpLiteral(host)) InetAddress.getByName(host)
                else pickAddresses(host, InetAddress.getAllByName(host).toList(), server.ipFamily).first()
            ftp.connect(address, if (uri.port >= 0) uri.port else 21)
            checkOpen()
            ftp.soTimeout = timeout * 1_000
            if (!FTPReply.isPositiveCompletion(ftp.replyCode) ||
                !ftp.login(user.ifEmpty { "anonymous" }, password.ifEmpty {
                    if (user.isEmpty()) "anonymous@" else ""
                })) throw IOException("FTP 登录失败（${ftp.replyCode}）")
            if (server.passive) ftp.enterLocalPassiveMode() else ftp.enterLocalActiveMode()
            if (!ftp.setFileType(FTP.BINARY_FILE_TYPE)) throw IOException("FTP 服务器拒绝二进制模式")
            return block(ftp)
        } finally {
            sockets.remove(disconnect)
            runCatching { disconnect.close() }
        }
    }

    private fun <T : Closeable> stream(stream: T, block: (T) -> Unit) {
        sockets.add(stream)
        try {
            stream.use {
                checkOpen()
                block(it)
            }
        } finally {
            sockets.remove(stream)
        }
    }

    suspend fun check(upload: Boolean): String = withContext(Dispatchers.IO) {
        val target = server.endpoint(upload)
        if (upload || server.protocol == SpeedProtocol.FTP) {
            if (server.protocol == SpeedProtocol.FTP && !upload) ftp {
                val input = it.retrieveFileStream(server.download()) ?: throw IOException("FTP 无法读取该文件（${it.replyCode}）")
                stream(input) { source -> if (source.read() < 0) throw IOException("测速文件为空") }
            } else list(server.upload())
        } else {
            val url = requireNotNull(target.toHttpUrlOrNull())
            val hasHead = read(url, build = { head() }) { response, _ ->
                if (response.code == 405 || response.code == 501) false else { response.file(); true }
            }
            if (!hasHead) read(url) { response, _ ->
                response.file()
                if (requireNotNull(response.body).byteStream().read() < 0) throw IOException("测速文件为空")
            }
        }
        if (upload) "上传目录可访问" else "测速文件可访问"
    }

    suspend fun list(path: String): List<SpeedEntry> = withContext(Dispatchers.IO) {
        val directory = path.trimEnd('/') + "/"
        require(directory.none { it == '\r' || it == '\n' || it == '\u0000' }) { "服务器路径含有无效字符" }
        val entries = if (server.protocol == SpeedProtocol.FTP) ftp { ftp ->
            if (!ftp.changeWorkingDirectory(directory)) throw IOException("FTP 目录无法访问（${ftp.replyCode}）")
            val files = ftp.listFiles()
            if (!FTPReply.isPositiveCompletion(ftp.replyCode)) throw IOException("FTP 无法列目录（${ftp.replyCode}）")
            files.filter { it.name != "." && it.name != ".." }.map {
                ftpEntry(directory, it.name, it.isDirectory, it.isSymbolicLink)
            }
        } else read(server.dav(directory), sameServer = true, build = { header("Depth", "1").method("PROPFIND", propfind) }) { response, url ->
            response.success()
            if (response.code != 207) throw IOException("WebDAV 目录预期返回 HTTP 207")
            parseDav(requireNotNull(response.body).byteStream(), url)
        }
        sortEntries(entries)
    }

    /** True when an FTP path (typically a symlink) can be entered as a directory. */
    suspend fun isFtpDirectory(path: String): Boolean = withContext(Dispatchers.IO) {
        val directory = path.trimEnd('/') + "/"
        require(directory.none { it == '\r' || it == '\n' || it == '\u0000' }) { "服务器路径含有无效字符" }
        ftp { it.changeWorkingDirectory(directory) }
    }

    private fun parseDav(stream: InputStream, root: HttpUrl): List<SpeedEntry> {
        val xml = Xml.newPullParser()
        xml.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
        xml.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
        xml.setInput(stream, null)
        val entries = ArrayList<SpeedEntry>()
        var href: String? = null
        var collection = false
        val directory = root.encodedPath.trimEnd('/') + "/"
        while (xml.eventType != XmlPullParser.END_DOCUMENT && entries.size < 2000) {
            if (xml.eventType == XmlPullParser.START_TAG && xml.namespace == "DAV:") {
                when (xml.name) {
                    "response" -> { href = null; collection = false }
                    "href" -> if (href == null) href = xml.nextText().trim()
                    "collection" -> collection = true
                }
            } else if (xml.eventType == XmlPullParser.END_TAG && xml.namespace == "DAV:" && xml.name == "response") {
                val target = href?.let(root::resolve)
                val path = target?.encodedPath.orEmpty().trimEnd('/')
                if (target != null && sameOrigin(root, target) && parentDirectory(path) == directory) {
                    val name = target.pathSegments.lastOrNull { it.isNotEmpty() }.orEmpty()
                    if (name.isNotEmpty()) entries.add(SpeedEntry(name, path + if (collection) "/" else "", collection))
                }
            }
            xml.next()
        }
        return entries.distinctBy { it.path }
    }

    suspend fun download(seconds: Int, streams: Int, report: (SpeedSample) -> Unit): SpeedResult =
        download(seconds, 0, streams, report)

    suspend fun download(seconds: Int, ignoreSeconds: Int, streams: Int, report: (SpeedSample) -> Unit): SpeedResult =
        measure(streams, seconds, ignoreSeconds, report) { _, running, count ->
            val baseUrl = server.endpoint(false).takeIf { server.protocol != SpeedProtocol.FTP }
                ?.toHttpUrlOrNull() ?: if (server.protocol == SpeedProtocol.FTP) null
                else throw IOException("HTTP(S) 下载地址无效")
            val buffer = ByteArray(BUFFER_SIZE)
            while (running.get()) {
                val target = if (server.protocol in setOf(SpeedProtocol.HTTP, SpeedProtocol.WebDAV)) {
                    cacheBypassDownloadUrl(requireNotNull(baseUrl), UUID.randomUUID().toString()).toString()
                } else server.endpoint(false)
                var received = false
                fun consume(source: InputStream) {
                    while (running.get()) {
                        val size = source.read(buffer)
                        if (size < 0) break
                        if (size == 0) continue
                        received = true
                        count(size)
                    }
                }
                if (server.protocol == SpeedProtocol.FTP) ftp {
                    val input = it.retrieveFileStream(server.download())
                        ?: throw IOException("FTP 下载失败（${it.replyCode}）")
                    stream(input, ::consume)
                    if (running.get() && !it.completePendingCommand()) throw IOException("FTP 下载未确认（${it.replyCode}）")
                } else read(requireNotNull(target.toHttpUrlOrNull()), build = {
                    header("Cache-Control", "no-cache, no-store, max-age=0")
                    header("Pragma", "no-cache")
                }) { response, _ ->
                    response.file()
                    requireNotNull(response.body).byteStream().use(::consume)
                }
                if (!received && running.get()) throw IOException("测速文件为空")
            }
        }

    suspend fun upload(bytes: Long, streams: Int, report: (SpeedSample) -> Unit): SpeedResult =
        upload(bytes, 0, streams, report)

    suspend fun upload(bytes: Long, ignoreSeconds: Int, streams: Int, report: (SpeedSample) -> Unit): SpeedResult =
        measure(streams, null, ignoreSeconds, report) { index, running, count ->
            val size = bytes / streams + if (index < bytes % streams) 1 else 0
            uploadFiles(index, size, abortOnStop = true, running, count) { false }
        }

    /**
     * Uploads for [seconds] (#85): each stream keeps uploading temporary files of [segmentBytes]
     * and deleting them. When time is up no new file is started; the file in flight is finished
     * and deleted (not counted) so nothing is left on the server.
     */
    suspend fun uploadFor(seconds: Int, segmentBytes: Long, streams: Int, report: (SpeedSample) -> Unit): SpeedResult =
        uploadFor(seconds, 0, segmentBytes, streams, report)

    suspend fun uploadFor(seconds: Int, ignoreSeconds: Int, segmentBytes: Long, streams: Int, report: (SpeedSample) -> Unit): SpeedResult =
        measure(streams, seconds, ignoreSeconds, report, drain = true) { index, running, count ->
            uploadFiles(index, segmentBytes.coerceAtLeast(BUFFER_SIZE.toLong()), abortOnStop = false, running, count) {
                running.get()
            }
        }

    /** Uploads one file of [size] bytes, then more while [again] says so, on one FTP session. */
    private fun uploadFiles(
        index: Int, size: Long, abortOnStop: Boolean, running: AtomicBoolean, count: (Int) -> Unit,
        again: () -> Boolean,
    ) {
        val buffer = ByteArray(BUFFER_SIZE)
        val random = Random(index.toLong() + System.nanoTime())
        fun write(sink: (ByteArray, Int) -> Unit) {
            var remaining = size
            while (remaining > 0) {
                if (abortOnStop && !running.get()) throw IOException("测速已停止")
                if (closed.get()) throw IOException("测速已停止")
                val amount = minOf(buffer.size.toLong(), remaining).toInt()
                random.nextBytes(buffer)
                sink(buffer, amount)
                if (running.get()) count(amount)
                remaining -= amount
            }
        }
        fun nextPath() = server.upload().trimEnd('/') + "/wsm-speed-${UUID.randomUUID()}.bin"
        when (server.protocol) {
            SpeedProtocol.FTP -> ftp {
                do {
                    val path = nextPath()
                    val output = it.storeFileStream(path) ?: throw IOException("FTP 上传失败（${it.replyCode}）")
                    stream(output) { sink -> write { buffer, amount -> sink.write(buffer, 0, amount) } }
                    if (!it.completePendingCommand()) throw IOException("FTP 上传未确认（${it.replyCode}）")
                    if (!it.deleteFile(path)) throw IOException("上传已完成，服务器拒绝清理测速临时文件")
                } while (again())
            }
            SpeedProtocol.WebDAV -> do {
                val path = nextPath()
                run {
                    val url = server.dav(path)
                    val body = object : RequestBody() {
                        override fun contentType() = binary
                        override fun contentLength() = size
                        override fun isOneShot() = true
                        override fun writeTo(sink: BufferedSink) = write { bytes, count -> sink.write(bytes, 0, count) }
                    }
                    execute(request(url).header("If-None-Match", "*").put(body).build()) {
                        it.success()
                        if (it.code !in setOf(200, 201, 204)) throw IOException("WebDAV 未确认上传（HTTP ${it.code}）")
                    }
                    execute(request(url).delete().build()) {
                        if (!it.isSuccessful && it.code != 404) throw IOException("上传已完成，服务器拒绝清理测速临时文件")
                    }
                }
            } while (again())
            SpeedProtocol.HTTP -> throw IOException("HTTP 文件直链只提供下载测速")
        }
    }

    private suspend fun measure(
        streams: Int, seconds: Int?, ignoreSeconds: Int = 0, report: (SpeedSample) -> Unit, drain: Boolean = false,
        transfer: (Int, AtomicBoolean, (Int) -> Unit) -> Unit,
    ): SpeedResult = coroutineScope {
        require(ignoreSeconds >= 0 && (seconds == null || ignoreSeconds < seconds)) { "忽略秒数必须小于测速秒数" }
        val measurement = SpeedMeasurement(ignoreSeconds, seconds)
        val running = AtomicBoolean(true)
        val error = AtomicReference<Exception?>()
        val started = System.nanoTime()
        // Each stream blocks a thread on its socket. A view of IO sized to the stream count
        // is not counted against IO's 64-thread pool, so 60 streams cannot starve other IO work.
        val streamDispatcher = Dispatchers.IO.limitedParallelism(streams)
        val tasks = List(streams) { index ->
            async(streamDispatcher) {
                try {
                    transfer(index, running) { size ->
                        val now = System.nanoTime()
                        measurement.add(size, now)
                    }
                } catch (failure: Exception) {
                    if (running.get()) error.compareAndSet(null, failure)
                }
            }
        }
        var previousTime = started
        var previousBytes = 0L
        var peak = 0L
        var finishedAt: Long
        try {
            while (true) {
                delay(300)
                val now = System.nanoTime()
                val snapshot = measurement.snapshot()
                val start = snapshot.measurementStart
                val sampleEnd = if (seconds != null && snapshot.first != null)
                    minOf(now, snapshot.first + seconds * 1_000_000_000L) else now
                val recent = if (start != null && sampleEnd > maxOf(previousTime, start))
                    speedRate(snapshot.measuredBytes - previousBytes, (sampleEnd - maxOf(previousTime, start)) / 1e9) else 0L
                peak = maxOf(peak, recent)
                if (snapshot.totalBytes > 0) report(SpeedSample(snapshot.totalBytes, recent))
                previousTime = now
                previousBytes = snapshot.measuredBytes
                if (tasks.all { it.isCompleted }) break
                if (seconds != null && snapshot.first != null && (now - snapshot.first) / 1e9 >= seconds) break
                if ((seconds == null && error.get() != null) ||
                    (snapshot.first == null && (now - started) / 1e9 >= firstByteDeadlineSeconds(timeout)) ||
                    (now - started) / 1e9 >= runDeadlineSeconds(timeout, seconds ?: 0)) {
                    throw error.get() ?: IOException("测速超时")
                }
            }
        } finally {
            finishedAt = System.nanoTime()
            running.set(false)
            // A timed upload finishes and deletes the file in flight before the sockets close.
            // Explicit cancellation closes immediately rather than waiting for the cleanup timeout.
            if (drain && currentCoroutineContext().isActive) withContext(NonCancellable) {
                withTimeoutOrNull(timeout * 1_000L) { tasks.joinAll() }
            }
            withContext(Dispatchers.IO + NonCancellable) { close() }
        }
        tasks.awaitAll()
        val snapshot = measurement.snapshot()
        error.get()?.let { throw it }
        val first = snapshot.first ?: throw IOException("未收到有效的测速数据")
        val end = if (seconds != null && (finishedAt - first) / 1e9 >= seconds) {
            first + seconds * 1_000_000_000L
        } else snapshot.last ?: first
        snapshot.result(end, peak)
    }
}

internal fun speedError(error: Throwable): String = when (error) {
    is javax.net.ssl.SSLHandshakeException, is javax.net.ssl.SSLPeerUnverifiedException ->
        "HTTPS 证书验证失败，请检查服务器证书和域名"
    is java.net.SocketTimeoutException -> "连接或数据传输超时，可在服务器设置里调大超时"
    else -> error.message.orEmpty().ifBlank { "测速失败" }.take(140)
}
