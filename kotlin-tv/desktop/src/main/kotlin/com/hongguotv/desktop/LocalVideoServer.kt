// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.desktop

import com.hongguotv.core.RemoteVideo
import com.hongguotv.core.vod.VodUrlUtils
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.Collections
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * 仅监听 127.0.0.1 随机端口的本地解密流代理。
 * 将 core 的 RemoteVideo（自带 MediaCrypto 实时解密）包装为标准 HTTP Range MP4 流，
 * 供 VLC 等桌面播放器直接播放与任意拖动进度。
 */
class LocalVideoServer : Closeable {
    private val server: HttpServer =
        HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 16)
    private val executor =
        Executors.newCachedThreadPool { r ->
            Thread(r, "local-video-proxy").apply { isDaemon = true }
        }

    private data class ProxyTarget(
        val http: OkHttpClient,
        val url: String,
        val headers: Map<String, String>,
        val stripM3u8Ads: Boolean,
    )

    private val lock = Any()
    @Volatile private var currentToken: String = ""
    @Volatile private var currentVideo: RemoteVideo? = null
    @Volatile private var cachedBaseHttp: OkHttpClient? = null
    @Volatile private var cachedProxyHttp: OkHttpClient? = null
    private val proxyTargets: MutableMap<String, ProxyTarget> =
        Collections.synchronizedMap(
            object : LinkedHashMap<String, ProxyTarget>(32, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ProxyTarget>?): Boolean =
                    size > 24
            },
        )

    val port: Int
        get() = server.address.port

    init {
        server.executor = executor
        server.createContext("/stream") { exchange -> handle(exchange) }
        server.createContext("/proxy") { exchange -> handleProxy(exchange) }
        server.start()
    }

    /**
     * 为桌面端 libvlc 挂载外部点播/直播流全链路本地透明代理：
     * - 彻底绕开 Windows 内置 libvlc (GnuTLS 3.6) 不信任现代/自签名 HTTPS 证书导致的播放失败；
     * - 一级/二级嵌套 m3u8 自动递归改写：剔除贴片广告段，并将子 m3u8、AES KEY、TS 切片全部指向本机 HTTP 代理；
     * - 自动透传 Referer / User-Agent / Cookie 等防盗链请求头与 Range 拖动请求。
     */
    fun mountProxyStream(
        http: OkHttpClient,
        url: String,
        headers: Map<String, String> = emptyMap(),
        stripM3u8Ads: Boolean = false,
    ): String {
        val token = UUID.randomUUID().toString().replace("-", "")
        val mediaHttp = mediaProxyClient(http)
        proxyTargets[token] = ProxyTarget(mediaHttp, url, VodUrlUtils.sanitizeHttpHeaders(headers), stripM3u8Ads)
        val lower = url.substringBefore('?').lowercase()
        val suffix = when {
            stripM3u8Ads || lower.endsWith(".m3u8") || lower.contains(".m3u8") -> "index.m3u8"
            lower.endsWith(".mp4") -> "video.mp4"
            lower.endsWith(".flv") -> "video.flv"
            lower.endsWith(".mkv") -> "video.mkv"
            else -> "live.stream"
        }
        return "http://127.0.0.1:$port/proxy/$token/$suffix"
    }

    private fun mediaProxyClient(base: OkHttpClient): OkHttpClient {
        cachedProxyHttp?.let { existing ->
            if (cachedBaseHttp === base) return existing
        }
        synchronized(lock) {
            cachedProxyHttp?.let { existing ->
                if (cachedBaseHttp === base) return existing
            }
            val builder = base.newBuilder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(25, TimeUnit.SECONDS)
                .callTimeout(0, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
            runCatching {
                val trustAll = object : X509TrustManager {
                    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
                }
                val sslCtx = SSLContext.getInstance("TLS").apply {
                    init(null, arrayOf<TrustManager>(trustAll), SecureRandom())
                }
                builder.sslSocketFactory(sslCtx.socketFactory, trustAll)
                builder.hostnameVerifier(HostnameVerifier { _, _ -> true })
            }
            val built = builder.build()
            cachedBaseHttp = base
            cachedProxyHttp = built
            return built
        }
    }

    /** 切换当前播放的已就绪 RemoteVideo，返回带随机一次性 Token 的本地播放 URL。 */
    fun mount(video: RemoteVideo): String {
        val previous: RemoteVideo?
        val token = UUID.randomUUID().toString().replace("-", "")
        synchronized(lock) {
            previous = currentVideo
            currentVideo = video
            currentToken = token
        }
        if (previous != null && previous !== video) {
            runCatching { previous.close() }
        }
        return "http://127.0.0.1:$port/stream/$token/video.mp4"
    }

    fun unmount() {
        val previous: RemoteVideo?
        synchronized(lock) {
            previous = currentVideo
            currentVideo = null
            currentToken = ""
        }
        runCatching { previous?.close() }
    }

    private fun handle(exchange: HttpExchange) {
        try {
            val method = exchange.requestMethod.uppercase()
            if (method != "GET" && method != "HEAD") {
                exchange.sendResponseHeaders(405, -1)
                return
            }

            val path = exchange.requestURI.rawPath.orEmpty()
            val (token, video) = synchronized(lock) { currentToken to currentVideo }
            if (video == null || token.isBlank() || path != "/stream/$token/video.mp4") {
                exchange.sendResponseHeaders(404, -1)
                return
            }

            val total = video.total
            if (total <= 0L) {
                exchange.sendResponseHeaders(503, -1)
                return
            }

            val rangeHeader = exchange.requestHeaders.getFirst("Range")
            val (start, end, isPartial) = parseRange(rangeHeader, total) ?: run {
                exchange.responseHeaders.set("Content-Range", "bytes */$total")
                exchange.sendResponseHeaders(416, -1)
                return
            }

            val contentLength = end - start + 1
            exchange.responseHeaders.set("Content-Type", "video/mp4")
            exchange.responseHeaders.set("Accept-Ranges", "bytes")
            exchange.responseHeaders.set("Cache-Control", "no-store")
            if (method == "HEAD") {
                exchange.responseHeaders.set("Content-Length", contentLength.toString())
            }
            if (isPartial) {
                exchange.responseHeaders.set("Content-Range", "bytes $start-$end/$total")
                exchange.sendResponseHeaders(206, if (method == "HEAD") -1 else contentLength)
            } else {
                exchange.sendResponseHeaders(200, if (method == "HEAD") -1 else contentLength)
            }

            if (method == "HEAD") return

            streamRange(exchange, video, start, contentLength)
        } catch (_: IOException) {
            // 播放器 Seek 或切集时会主动断开连接，属正常行为
        } finally {
            runCatching { exchange.close() }
        }
    }

    private fun streamRange(
        exchange: HttpExchange,
        video: RemoteVideo,
        startPos: Long,
        length: Long,
    ) {
        val out = exchange.responseBody
        var position = startPos
        var remaining = length
        val buffer = ByteArray(64 * 1024)

        while (remaining > 0L) {
            val cached = video.cachedBytes(position)
            if (cached > 0) {
                val chunkLen = minOf(remaining, cached.toLong(), 256 * 1024L).toInt()
                val bytes = video.read(position, chunkLen)
                if (bytes.isEmpty()) break
                out.write(bytes)
                position += bytes.size
                remaining -= bytes.size
            } else {
                val chunkLen = minOf(remaining, 512 * 1024L).toInt()
                video.openRead(position, chunkLen).use { input ->
                    var chunkRem = chunkLen
                    while (chunkRem > 0) {
                        val n = input.read(buffer, 0, minOf(buffer.size, chunkRem))
                        if (n <= 0) return
                        out.write(buffer, 0, n)
                        position += n
                        remaining -= n
                        chunkRem -= n
                    }
                }
            }
        }
        out.flush()
    }

    private fun handleProxy(exchange: HttpExchange) {
        try {
            val method = exchange.requestMethod.uppercase()
            if (method != "GET" && method != "HEAD") {
                exchange.sendResponseHeaders(405, -1)
                return
            }
            val parts = exchange.requestURI.rawPath.orEmpty().trim('/').split('/')
            val token = parts.getOrNull(1).orEmpty()
            val target = proxyTargets[token]
            if (target == null) {
                exchange.sendResponseHeaders(404, -1)
                return
            }
            val subEncoded = parseQueryParam(exchange.requestURI.rawQuery, "u")
            val upstreamUrl = if (!subEncoded.isNullOrBlank()) {
                decodeBase64Url(subEncoded) ?: run {
                    exchange.sendResponseHeaders(400, -1)
                    return
                }
            } else {
                target.url
            }

            val reqBuilder = Request.Builder()
                .url(VodUrlUtils.toAsciiUrl(upstreamUrl))
                .header("User-Agent", target.headers["User-Agent"] ?: VodUrlUtils.CHROME_UA)
            target.headers.forEach { (k, v) -> if (!k.equals("User-Agent", true)) reqBuilder.header(k, v) }
            exchange.requestHeaders.getFirst("Range")?.let { reqBuilder.header("Range", it) }

            val request = if (method == "HEAD") reqBuilder.head().build() else reqBuilder.get().build()
            target.http.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) {
                    exchange.sendResponseHeaders(resp.code, -1)
                    return
                }
                val finalUrl = resp.request.url.toString()
                val ct = resp.header("Content-Type").orEmpty()
                val looksM3u8 =
                    upstreamUrl.substringBefore('?').contains(".m3u8", true) ||
                        finalUrl.substringBefore('?').contains(".m3u8", true) ||
                        ct.contains("mpegurl", true)

                if (method == "GET" && looksM3u8) {
                    val raw = resp.body?.string().orEmpty()
                    if (raw.contains("#EXTM3U", ignoreCase = true)) {
                        val rewritten = rewriteM3u8ToLocalProxy(
                            m3u8Text = raw,
                            baseUrl = finalUrl,
                            token = token,
                            stripAds = target.stripM3u8Ads,
                        ).toByteArray(Charsets.UTF_8)
                        exchange.responseHeaders.set("Content-Type", "application/vnd.apple.mpegurl; charset=utf-8")
                        exchange.responseHeaders.set("Cache-Control", "no-store")
                        exchange.sendResponseHeaders(200, rewritten.size.toLong())
                        exchange.responseBody.use { it.write(rewritten) }
                        return
                    }
                    val rawBytes = raw.toByteArray(Charsets.UTF_8)
                    if (ct.isNotBlank()) exchange.responseHeaders.set("Content-Type", ct)
                    exchange.responseHeaders.set("Cache-Control", "no-store")
                    exchange.sendResponseHeaders(resp.code, rawBytes.size.toLong())
                    exchange.responseBody.use { it.write(rawBytes) }
                    return
                }

                if (ct.isNotBlank()) exchange.responseHeaders.set("Content-Type", ct)
                resp.header("Content-Range")?.let { exchange.responseHeaders.set("Content-Range", it) }
                resp.header("Accept-Ranges")?.let { exchange.responseHeaders.set("Accept-Ranges", it) }
                exchange.responseHeaders.set("Cache-Control", "no-store")
                val len = resp.body?.contentLength() ?: -1L
                if (method == "HEAD") {
                    if (len >= 0L) exchange.responseHeaders.set("Content-Length", len.toString())
                    exchange.sendResponseHeaders(resp.code, -1)
                    return
                }
                exchange.sendResponseHeaders(resp.code, if (len > 0) len else 0L)
                val input = resp.body?.byteStream() ?: return
                exchange.responseBody.use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                    }
                    out.flush()
                }
            }
        } catch (_: IOException) {
        } finally {
            runCatching { exchange.close() }
        }
    }

    internal fun rewriteM3u8ToLocalProxy(
        m3u8Text: String,
        baseUrl: String,
        token: String,
        stripAds: Boolean,
    ): String {
        val prepared = if (stripAds) VodUrlUtils.rewriteAndStripM3u8Ads(m3u8Text, baseUrl) else m3u8Text
        val lines = prepared.lines()
        if (lines.none { it.trim().startsWith("#EXTM3U", ignoreCase = true) }) return prepared
        return lines.joinToString("\n") { rawLine ->
            val trimmed = rawLine.trim()
            when {
                trimmed.isEmpty() -> rawLine
                trimmed.startsWith("#") -> {
                    if (trimmed.contains("URI=\"", ignoreCase = true)) {
                        URI_ATTR_REGEX.replace(rawLine) { m ->
                            val resolved = resolveUrl(baseUrl, m.groupValues[1])
                            """URI="${buildSubProxyUrl(token, resolved)}""""
                        }
                    } else {
                        rawLine
                    }
                }
                else -> {
                    val resolved = resolveUrl(baseUrl, trimmed)
                    buildSubProxyUrl(token, resolved)
                }
            }
        }
    }

    private fun buildSubProxyUrl(token: String, absUrl: String): String {
        val enc = Base64.getUrlEncoder().withoutPadding().encodeToString(absUrl.toByteArray(Charsets.UTF_8))
        val pathPart = absUrl.substringBefore('?').lowercase()
        val ext = when {
            pathPart.endsWith(".m3u8") || pathPart.contains(".m3u8") -> "sub.m3u8"
            pathPart.endsWith(".key") -> "sub.key"
            pathPart.endsWith(".m4s") -> "sub.m4s"
            pathPart.endsWith(".mp4") -> "sub.mp4"
            else -> "sub.ts"
        }
        return "http://127.0.0.1:$port/proxy/$token/$ext?u=$enc"
    }

    override fun close() {
        unmount()
        proxyTargets.clear()
        runCatching { server.stop(0) }
        executor.shutdownNow()
    }

    companion object {
        private val URI_ATTR_REGEX = Regex("""URI="([^"]+)"""", RegexOption.IGNORE_CASE)

        internal fun parseQueryParam(rawQuery: String?, key: String): String? {
            if (rawQuery.isNullOrBlank()) return null
            for (pair in rawQuery.split('&')) {
                val eq = pair.indexOf('=')
                if (eq > 0 && pair.substring(0, eq) == key) {
                    return pair.substring(eq + 1)
                }
            }
            return null
        }

        internal fun decodeBase64Url(encoded: String): String? =
            runCatching {
                String(Base64.getUrlDecoder().decode(encoded.trim()), Charsets.UTF_8)
                    .takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
            }.getOrNull()

        private fun resolveUrl(baseUrl: String, ref: String): String {
            val t = ref.trim()
            if (t.startsWith("http://", true) || t.startsWith("https://", true)) return t
            return runCatching { URI(baseUrl).resolve(t).toString() }.getOrDefault(t)
        }

        internal data class ByteRange(val start: Long, val end: Long, val partial: Boolean)

        internal fun parseRange(header: String?, total: Long): ByteRange? {
            if (header.isNullOrBlank()) return ByteRange(0L, total - 1, false)
            val trimmed = header.trim()
            if (!trimmed.startsWith("bytes=", ignoreCase = true)) return null
            val spec = trimmed.substring(6).substringBefore(',').trim()
            val dash = spec.indexOf('-')
            if (dash < 0) return null
            val startStr = spec.substring(0, dash).trim()
            val endStr = spec.substring(dash + 1).trim()
            return if (startStr.isEmpty()) {
                val suffix = endStr.toLongOrNull() ?: return null
                if (suffix <= 0L) return null
                val start = (total - suffix).coerceAtLeast(0L)
                ByteRange(start, total - 1, true)
            } else {
                val start = startStr.toLongOrNull() ?: return null
                if (start < 0L || start >= total) return null
                val end =
                    if (endStr.isEmpty()) total - 1
                    else (endStr.toLongOrNull() ?: return null).coerceAtMost(total - 1)
                if (end < start) return null
                ByteRange(start, end, true)
            }
        }
    }
}
