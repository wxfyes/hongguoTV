// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.tvbox

import com.github.catvod.Proxy
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 极简本地回环代理服务（仅监听 127.0.0.1），供 TVBox Spider 通过 Proxy.getUrl()
 * 返回的 http://127.0.0.1:<port>/proxy?... 地址流式回调本地爬虫 proxy(Map)。
 */
internal class TvBoxLocalProxy(
    private val dispatch: (Map<String, String>) -> Array<Any>?,
) : Closeable {
    private val closed = AtomicBoolean(false)
    private val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    private val pool = Executors.newCachedThreadPool { r ->
        Thread(r, "tvbox-local-proxy").apply { isDaemon = true }
    }
    val port: Int = server.localPort

    init {
        Proxy.set(port)
        Thread({ acceptLoop() }, "tvbox-proxy-accept").apply {
            isDaemon = true
            start()
        }
    }

    private fun acceptLoop() {
        while (!closed.get()) {
            val socket = try {
                server.accept()
            } catch (_: Exception) {
                break
            }
            pool.execute {
                socket.use { handle(it) }
            }
        }
    }

    private fun handle(socket: Socket) {
        try {
            socket.soTimeout = 15_000
            val input = socket.getInputStream().buffered()
            val requestLine = readLine(input) ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) return
            val target = parts[1]
            val reqHeaders = mutableMapOf<String, String>()
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    reqHeaders[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
                }
            }
            val query = target.substringAfter('?', "")
            val params = LinkedHashMap<String, String>()
            if (query.isNotEmpty()) {
                for (pair in query.split('&')) {
                    if (pair.isEmpty()) continue
                    val eq = pair.indexOf('=')
                    val k = URLDecoder.decode(if (eq >= 0) pair.substring(0, eq) else pair, "UTF-8")
                    val v = if (eq >= 0) URLDecoder.decode(pair.substring(eq + 1), "UTF-8") else ""
                    params[k] = v
                }
            }
            // 将 Range / User-Agent 等请求头透传给 Spider（部分切片代理需要）
            reqHeaders["range"]?.let { if (!params.containsKey("range")) params["range"] = it }
            reqHeaders["user-agent"]?.let { if (!params.containsKey("user-agent")) params["user-agent"] = it }

            val result = runCatching { dispatch(params) }.getOrNull()
            val out = socket.getOutputStream()
            if (result == null || result.size < 3) {
                writeSimple(out, 404, "Not Found", "text/plain", ByteArray(0))
                return
            }
            val code = (result[0] as? Int) ?: 200
            val mime = (result[1] as? String).orEmpty().ifBlank { "application/octet-stream" }
            val stream = result[2] as? InputStream
            @Suppress("UNCHECKED_CAST")
            val extraHeaders = (result.getOrNull(3) as? Map<String, String>).orEmpty()
            val statusText = when (code) {
                200 -> "OK"
                206 -> "Partial Content"
                301, 302 -> "Found"
                403 -> "Forbidden"
                404 -> "Not Found"
                else -> "OK"
            }
            val headerSb = StringBuilder()
            headerSb.append("HTTP/1.1 ").append(code).append(' ').append(statusText).append("\r\n")
            headerSb.append("Content-Type: ").append(mime).append("\r\n")
            headerSb.append("Connection: close\r\n")
            for ((hk, hv) in extraHeaders) {
                if (!hk.equals("Content-Type", true) && !hk.equals("Connection", true)) {
                    headerSb.append(hk).append(": ").append(hv).append("\r\n")
                }
            }
            headerSb.append("\r\n")
            out.write(headerSb.toString().toByteArray(Charsets.US_ASCII))
            if (stream != null) {
                stream.use { s ->
                    val buf = ByteArray(16 * 1024)
                    while (!closed.get()) {
                        val n = s.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                    }
                }
            }
            out.flush()
        } catch (_: Exception) {
        }
    }

    private fun writeSimple(out: java.io.OutputStream, code: Int, reason: String, mime: String, body: ByteArray) {
        val head = "HTTP/1.1 $code $reason\r\nContent-Type: $mime\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        out.write(head.toByteArray(Charsets.US_ASCII))
        if (body.isNotEmpty()) out.write(body)
        out.flush()
    }

    private fun readLine(input: InputStream): String? {
        val out = ByteArrayOutputStream()
        while (out.size() < 8192) {
            val b = input.read()
            if (b < 0) return if (out.size() == 0) null else out.toString("UTF-8")
            if (b == '\n'.code) return out.toString("UTF-8").trimEnd('\r')
            out.write(b)
        }
        return out.toString("UTF-8")
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { server.close() }
        pool.shutdownNow()
    }
}
