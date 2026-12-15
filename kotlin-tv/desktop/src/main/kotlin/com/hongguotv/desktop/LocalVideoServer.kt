// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.desktop

import com.hongguotv.core.RemoteVideo
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.UUID
import java.util.concurrent.Executors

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

    private val lock = Any()
    @Volatile private var currentToken: String = ""
    @Volatile private var currentVideo: RemoteVideo? = null

    val port: Int
        get() = server.address.port

    init {
        server.executor = executor
        server.createContext("/stream") { exchange -> handle(exchange) }
        server.start()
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

    override fun close() {
        unmount()
        runCatching { server.stop(0) }
        executor.shutdownNow()
    }

    companion object {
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
