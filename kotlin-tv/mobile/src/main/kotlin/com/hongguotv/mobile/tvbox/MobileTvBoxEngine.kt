// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.mobile.tvbox

import android.app.Activity
import android.content.Context
import android.util.Base64
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import com.github.catvod.Proxy
import com.github.catvod.Runtime
import com.github.catvod.crawler.Spider
import com.github.catvod.utils.Crypto
import com.github.catvod.utils.Path
import com.github.catvod.utils.Util
import com.hongguotv.core.live.LiveSource
import com.hongguotv.core.vod.MacCmsClient
import com.hongguotv.core.vod.VodCategory
import com.hongguotv.core.vod.VodDetail
import com.hongguotv.core.vod.VodFavoriteEntry
import com.hongguotv.core.vod.VodHistoryEntry
import com.hongguotv.core.vod.VodItem
import com.hongguotv.core.vod.VodPage
import com.hongguotv.core.vod.VodPlayResult
import com.hongguotv.core.vod.VodSkipConfig
import com.hongguotv.core.vod.VodUrlUtils
import dalvik.system.DexClassLoader
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.parser.Parser

data class MobileTvBoxSite(
    val key: String,
    val name: String,
    val type: Int,
    val api: String,
    val searchable: Boolean = true,
    val quickSearch: Boolean = true,
    val ext: String = "",
    val jar: String = "",
) {
    val isPythonSpider: Boolean
        get() = api.substringBefore('?').endsWith(".py", ignoreCase = true)

    val isDirectPriority: Boolean
        get() {
            val n = name.lowercase()
            val a = api.lowercase()
            if (type == 0 || type == 1) return true
            val skip = listOf("云盘", "配置", "网盘", "四盘", "磁力", "音乐", "听书", "短剧", "短视", "一直播", "豆瓣", "片单", "push", "mydrive", "wogg", "seedhub", "sixv", "🔞", "成人", "吃瓜")
            return skip.none { it in n || it in a }
        }
}

data class MobileTvBoxParse(val name: String, val url: String, val type: Int = 0)

data class MobileTvBoxConfig(
    val sourceUrl: String,
    val spider: String,
    val sites: List<MobileTvBoxSite>,
    val lives: List<LiveSource>,
    val parses: List<MobileTvBoxParse>,
)

object MobileTvBoxTlsCompat {
    private val trustAllManager: X509TrustManager = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) = Unit
        override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) = Unit
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    private val sslSocketFactory by lazy {
        runCatching {
            val ctx = SSLContext.getInstance("TLS")
            ctx.init(null, arrayOf(trustAllManager), SecureRandom())
            ctx.socketFactory
        }.getOrNull()
    }

    fun applyTo(builder: OkHttpClient.Builder): OkHttpClient.Builder {
        sslSocketFactory?.let { builder.sslSocketFactory(it, trustAllManager) }
        builder.hostnameVerifier { _, _ -> true }
        return builder
    }

    fun installHttpsDefaults() {
        runCatching {
            sslSocketFactory?.let { HttpsURLConnection.setDefaultSSLSocketFactory(it) }
            HttpsURLConnection.setDefaultHostnameVerifier { _, _ -> true }
        }
    }
}

/**
 * 100% 对齐 FongMi / OK影视 的本地回环代理服务（监听 127.0.0.1:9978~9999，响应 do=ck -> "ok"）。
 */
class MobileTvBoxLocalProxy(
    private val dispatch: (Map<String, String>) -> Array<Any>?,
) : Closeable {
    private val closed = AtomicBoolean(false)
    private val server: ServerSocket = bindPreferredPort()
    private val pool = Executors.newCachedThreadPool { r ->
        Thread(r, "mobile-tvbox-proxy").apply { isDaemon = true }
    }
    val port: Int = server.localPort

    init {
        Proxy.set(port)
        Thread({ acceptLoop() }, "mobile-tvbox-proxy-accept").apply {
            isDaemon = true
            start()
        }
    }

    private fun bindPreferredPort(): ServerSocket {
        val loopback = InetAddress.getByName("127.0.0.1")
        for (candidate in 9978..9999) {
            try {
                return ServerSocket(candidate, 32, loopback)
            } catch (_: Exception) {
            }
        }
        return ServerSocket(0, 32, loopback)
    }

    private fun acceptLoop() {
        while (!closed.get()) {
            val socket = try {
                server.accept()
            } catch (_: Exception) {
                break
            }
            pool.execute { socket.use { handle(it) } }
        }
    }

    private fun handle(socket: Socket) {
        try {
            socket.soTimeout = 15_000
            val input = socket.getInputStream().buffered()
            val requestLine = readLine(input) ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val target = parts[1]
            val reqHeaders = mutableMapOf<String, String>()
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) reqHeaders[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
            }
            val query = target.substringAfter('?', "")
            val params = LinkedHashMap<String, String>()
            if (query.isNotEmpty()) {
                for (pair in query.split('&')) {
                    if (pair.isEmpty()) continue
                    val eq = pair.indexOf('=')
                    val kRaw = if (eq >= 0) pair.substring(0, eq) else pair
                    val vRaw = if (eq >= 0) pair.substring(eq + 1) else ""
                    params[runCatching { URLDecoder.decode(kRaw, "UTF-8") }.getOrDefault(kRaw)] =
                        runCatching { URLDecoder.decode(vRaw, "UTF-8") }.getOrDefault(vRaw)
                }
            }
            val out = socket.getOutputStream()
            if (params["do"].equals("ck", ignoreCase = true)) {
                writeSimple(out, 200, "OK", "text/plain; charset=utf-8", "ok".toByteArray(Charsets.UTF_8))
                return
            }
            reqHeaders["range"]?.let { if (!params.containsKey("range")) params["range"] = it }
            reqHeaders["user-agent"]?.let { if (!params.containsKey("user-agent")) params["user-agent"] = it }
            reqHeaders["referer"]?.let { if (!params.containsKey("referer")) params["referer"] = it }

            val result = runCatching { dispatch(params) }.getOrNull()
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
                301 -> "Moved Permanently"
                302 -> "Found"
                403 -> "Forbidden"
                404 -> "Not Found"
                else -> "OK"
            }
            val sb = StringBuilder()
            sb.append("HTTP/1.1 ").append(code).append(' ').append(statusText).append("\r\n")
            sb.append("Content-Type: ").append(mime).append("\r\n")
            sb.append("Connection: close\r\n")
            if (stream == null) sb.append("Content-Length: 0\r\n")
            for ((hk, hv) in extraHeaders) {
                if (!hk.equals("Content-Type", true) && !hk.equals("Connection", true)) {
                    sb.append(hk).append(": ").append(hv).append("\r\n")
                }
            }
            sb.append("\r\n")
            out.write(sb.toString().toByteArray(Charsets.US_ASCII))
            if (stream != null && method != "HEAD") {
                stream.use { s ->
                    val buf = ByteArray(16 * 1024)
                    while (!closed.get()) {
                        val n = s.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                    }
                }
            } else {
                stream?.close()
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

class MobileTvBoxJarLoader(
    private val context: Context,
    private val http: OkHttpClient,
) {
    private val loaders = ConcurrentHashMap<String, DexClassLoader>()
    private val proxyMethods = ConcurrentHashMap<String, Method>()
    private val spiders = ConcurrentHashMap<String, Spider>()
    private val locks = ConcurrentHashMap<String, Any>()
    @Volatile private var recentJarKey: String? = null

    fun clear() {
        spiders.values.forEach { runCatching { it.close() } }
        spiders.clear()
        loaders.clear()
        proxyMethods.clear()
        recentJarKey = null
    }

    fun pruneDiskCache(keepJarKeys: Set<String> = loaders.keys, maxJars: Int = 3, maxBytes: Long = 24L * 1024 * 1024) {
        runCatching {
            val jarDir = Path.jar()
            val files = jarDir.listFiles().orEmpty()
            val jars = files.filter { it.isFile && it.name.endsWith(".jar") }.sortedByDescending { it.lastModified() }
            val keepNames = HashSet<String>()
            keepJarKeys.forEach { keepNames += "$it.jar" }
            var used = 0L
            var kept = 0
            for (jar in jars) {
                val optDir = File(jarDir, "opt_${jar.name.removeSuffix(".jar")}")
                val sz = jar.length() + dirSize(optDir)
                if (jar.name in keepNames || (kept < maxJars && used + sz <= maxBytes)) {
                    keepNames += jar.name
                    kept++
                    used += sz
                } else {
                    jar.setWritable(true)
                    jar.delete()
                    deleteRec(optDir)
                }
            }
            files.filter { it.isDirectory && it.name.startsWith("opt_") }.forEach { dir ->
                if (dir.name.removePrefix("opt_") + ".jar" !in keepNames) deleteRec(dir)
            }
        }
    }

    private fun dirSize(f: File): Long = if (!f.exists()) 0L else if (f.isFile) f.length() else f.listFiles().orEmpty().sumOf { dirSize(it) }
    private fun deleteRec(f: File) {
        if (!f.exists()) return
        if (f.isDirectory) f.listFiles().orEmpty().forEach { deleteRec(it) }
        f.setWritable(true)
        f.delete()
    }

    fun getSpider(site: MobileTvBoxSite, defaultJar: String): Spider {
        val jarSpec = site.jar.ifBlank { defaultJar }
        if (jarSpec.isBlank()) throw IOException("当前站点缺少 spider.jar 地址")
        val cacheKey = "${Util.md5(jarSpec)}_${site.key}"
        spiders[cacheKey]?.let { return it }
        synchronized(lockFor(cacheKey)) {
            spiders[cacheKey]?.let { return it }
            val jarKey = Util.md5(jarSpec)
            val loader = ensureLoader(jarKey, jarSpec)
            recentJarKey = jarKey
            val cleanApi = site.api.trim()
            val className = when {
                cleanApi.startsWith("csp_") -> "com.github.catvod.spider.${cleanApi.substring(4)}"
                cleanApi.contains('.') -> cleanApi
                else -> "com.github.catvod.spider.$cleanApi"
            }
            val instance = try {
                val cls = loader.loadClass(className)
                (cls.getDeclaredConstructor().newInstance() as Spider).also { it.siteKey = site.key }
            } catch (e: InvocationTargetException) {
                throw IOException("无法创建爬虫「${site.name}」：${rootCause(e.cause ?: e)}", e.cause ?: e)
            } catch (t: Throwable) {
                throw IOException("无法加载爬虫「${site.name}」：${rootCause(t)}", t)
            }
            try {
                if (site.ext.isNotBlank()) instance.init(context.applicationContext, site.ext)
                else instance.init(context.applicationContext)
            } catch (t: Throwable) {
                throw IOException("初始化站点「${site.name}」失败：${rootCause(t)}", t)
            }
            spiders[cacheKey] = instance
            return instance
        }
    }

    private fun rootCause(t: Throwable): String {
        var cur: Throwable = t
        while (cur.cause != null && cur.cause !== cur) cur = cur.cause!!
        return if (cur is UnsatisfiedLinkError) {
            "缺少本机 CPU 架构的加密库（x86 模拟器受限，真实 ARM64 手机可正常使用）"
        } else {
            cur.message?.takeIf { it.isNotBlank() } ?: cur.javaClass.simpleName
        }
    }

    fun proxy(params: Map<String, String>): Array<Any>? {
        val siteKey = params["siteKey"].orEmpty()
        if (siteKey.isNotBlank()) {
            spiders.entries.firstOrNull { it.key.endsWith("_$siteKey") }?.value?.let { sp ->
                runCatching {
                    val res = sp.proxy(params)
                    if (res != null && res.size >= 3 && (res[0] as? Int) != 404) return res
                }
            }
        }
        recentJarKey?.let { proxyMethods[it] }?.let { invokeStaticProxy(it, params)?.let { r -> return r } }
        for ((k, m) in proxyMethods) {
            if (k == recentJarKey) continue
            invokeStaticProxy(m, params)?.let { return it }
        }
        return null
    }

    private fun invokeStaticProxy(m: Method, params: Map<String, String>): Array<Any>? =
        runCatching {
            @Suppress("UNCHECKED_CAST")
            m.invoke(null, params) as? Array<Any>
        }.getOrNull()

    private fun ensureLoader(jarKey: String, jarSpec: String): DexClassLoader {
        loaders[jarKey]?.let { return it }
        synchronized(lockFor("jar_$jarKey")) {
            loaders[jarKey]?.let { return it }
            val parts = jarSpec.split(";md5;", limit = 2)
            val jarUrl = VodUrlUtils.toAsciiUrl(parts[0].trim())
            val expectedMd5 = parts.getOrNull(1)?.trim().orEmpty().lowercase()
            val jarFile = File(Path.jar(), "$jarKey.jar")
            val needsDownload = !jarFile.exists() || jarFile.length() < 1024L ||
                (expectedMd5.length == 32 && !Crypto.md5(jarFile).equals(expectedMd5, true))
            if (needsDownload) {
                val req = Request.Builder().url(jarUrl).header("User-Agent", VodUrlUtils.TVBOX_UA).get().build()
                val rawBytes = http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) throw IOException("下载影视核心失败（HTTP ${resp.code}）")
                    resp.body?.bytes() ?: throw IOException("影视核心内容为空")
                }
                val zipBytes = stripToZipHeader(rawBytes)
                val tmp = File(Path.jar(), "$jarKey.tmp")
                tmp.writeBytes(zipBytes)
                if (jarFile.exists()) {
                    jarFile.setWritable(true)
                    jarFile.delete()
                }
                if (!tmp.renameTo(jarFile)) {
                    jarFile.writeBytes(zipBytes)
                    tmp.delete()
                }
            }
            runCatching { jarFile.setReadOnly() }
            val optDir = File(Path.jar(), "opt_$jarKey").apply { mkdirs() }
            val loader = DexClassLoader(
                jarFile.absolutePath,
                optDir.absolutePath,
                optDir.absolutePath,
                Spider::class.java.classLoader,
            )
            runCatching {
                val initClass = loader.loadClass("com.github.catvod.spider.Init")
                val initMethod = initClass.getMethod("init", Context::class.java)
                initMethod.invoke(null, context.applicationContext)
            }
            runCatching {
                val proxyClass = loader.loadClass("com.github.catvod.spider.Proxy")
                val activePort = Proxy.getPort()
                if (activePort > 0) {
                    runCatching {
                        val field = proxyClass.getDeclaredField("port")
                        field.isAccessible = true
                        field.setInt(null, activePort)
                    }
                }
                runCatching { proxyClass.getMethod("init").invoke(null) }
                runCatching { proxyClass.getMethod("adjustPort").invoke(null) }
                proxyMethods[jarKey] = proxyClass.getMethod("proxy", Map::class.java)
            }
            loaders[jarKey] = loader
            return loader
        }
    }

    private fun stripToZipHeader(raw: ByteArray): ByteArray {
        if (raw.size >= 4 && raw[0] == 0x50.toByte() && raw[1] == 0x4B.toByte() && raw[2] == 0x03.toByte() && raw[3] == 0x04.toByte()) return raw
        for (i in 0..(raw.size - 4)) {
            if (raw[i] == 0x50.toByte() && raw[i + 1] == 0x4B.toByte() && raw[i + 2] == 0x03.toByte() && raw[i + 3] == 0x04.toByte()) {
                return raw.copyOfRange(i, raw.size)
            }
        }
        return raw
    }

    private fun lockFor(key: String): Any = locks[key] ?: run {
        val fresh = Any()
        locks.putIfAbsent(key, fresh) ?: fresh
    }
}

object MobileTvBoxConfigLoader {
    const val DEFAULT_CONFIG_URL = "http://www.饭太硬.net/tv"
    private val lineCommentRegex = Regex("""(?m)^\s*//.*$""")
    private val trailingCommaRegex = Regex(""",\s*([}\]])""")

    fun fetch(http: OkHttpClient, rawUrl: String): MobileTvBoxConfig {
        val normalized = VodUrlUtils.toAsciiUrl(rawUrl)
        if (normalized.contains("/provide/vod", ignoreCase = true)) {
            return MobileTvBoxConfig(
                sourceUrl = rawUrl,
                spider = "",
                sites = listOf(MobileTvBoxSite("maccms_custom", "自定义影视站", 1, normalized)),
                lives = emptyList(),
                parses = emptyList(),
            )
        }
        if (normalized.substringBefore('?').endsWith(".py", ignoreCase = true)) {
            val label = rawUrl.substringAfterLast('/').substringBefore('?').removeSuffix(".py").ifBlank { "Python 影视站" }
            return MobileTvBoxConfig(
                sourceUrl = rawUrl,
                spider = "",
                sites = listOf(MobileTvBoxSite("py_custom", label, 3, normalized)),
                lives = emptyList(),
                parses = emptyList(),
            )
        }
        val req = Request.Builder().url(normalized).header("User-Agent", VodUrlUtils.TVBOX_UA).header("Accept", "*/*").get().build()
        val bytes = http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("拉取影视源失败（HTTP ${resp.code}）")
            resp.body?.bytes() ?: throw IOException("影视源返回空内容")
        }
        val decoded = decodePayload(bytes)
        val json = parseRelaxedJson(decoded)
        val multi = json.optJSONArray("urls")
        if (multi != null && multi.length() > 0 && !json.has("sites")) {
            for (i in 0 until multi.length()) {
                val sub = multi.optJSONObject(i)?.optString("url").orEmpty().trim()
                if (sub.startsWith("http")) return fetch(http, sub)
            }
        }
        return parseConfigJson(rawUrl, normalized, json)
    }

    fun fallbackMacCmsConfig(): MobileTvBoxConfig = MobileTvBoxConfig(
        sourceUrl = "builtin://maccms",
        spider = "",
        sites = MacCmsClient.DEFAULT_SITES.map { MobileTvBoxSite(it.key, it.name, 1, it.api) },
        lives = emptyList(),
        parses = emptyList(),
    )

    private fun decodePayload(raw: ByteArray): String {
        val text = String(raw, Charsets.UTF_8).trim()
        if (text.startsWith("{") && text.endsWith("}")) return text
        for (i in 0..(raw.size - 2)) {
            if (raw[i] == '*'.code.toByte() && raw[i + 1] == '*'.code.toByte()) {
                val b64 = String(raw, i + 2, raw.size - i - 2, Charsets.UTF_8).trim()
                val dec = runCatching { String(Base64.decode(b64, Base64.DEFAULT), Charsets.UTF_8) }.getOrNull()
                if (!dec.isNullOrBlank() && dec.contains("{")) return dec
                break
            }
        }
        if (text.length > 32 && text.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            val lower = text.lowercase()
            val head = lower.indexOf("2423")
            val tail = lower.indexOf("2324", head + 4)
            if (head >= 0 && tail > head + 4) {
                runCatching {
                    val key = String(Crypto.hexToBytes(lower.substring(head + 4, tail)), Charsets.UTF_8)
                    val bodyAndIv = lower.substring(tail + 4)
                    val iv = String(Crypto.hexToBytes(bodyAndIv.substring(bodyAndIv.length - 26)), Charsets.UTF_8)
                    val cipherHex = bodyAndIv.substring(0, bodyAndIv.length - 26)
                    val dec = Crypto.CBC(cipherHex, key, iv)
                    if (dec.contains("{")) return dec
                }
            }
        }
        val plain = runCatching { String(Base64.decode(text, Base64.DEFAULT), Charsets.UTF_8) }.getOrNull()
        if (!plain.isNullOrBlank() && plain.contains("{")) return plain
        return text
    }

    private fun parseRelaxedJson(raw: String): JSONObject {
        val clean = raw.removePrefix("\uFEFF").replace(lineCommentRegex, "").replace(trailingCommaRegex, "$1").trim()
        val start = clean.indexOf('{')
        val end = clean.lastIndexOf('}')
        if (start < 0 || end <= start) throw IOException("影视配置文件不是有效的 JSON 格式")
        return JSONObject(clean.substring(start, end + 1))
    }

    private fun parseConfigJson(sourceUrl: String, baseUrl: String, root: JSONObject): MobileTvBoxConfig {
        val spider = resolveRelative(baseUrl, root.optString("spider").trim())
        val sitesArr = root.optJSONArray("sites") ?: JSONArray()
        val sites = mutableListOf<MobileTvBoxSite>()
        for (i in 0 until sitesArr.length()) {
            val o = sitesArr.optJSONObject(i) ?: continue
            val key = o.optString("key").trim()
            val name = o.optString("name").trim()
            val type = o.optInt("type", -1)
            val api = o.optString("api").trim()
            if (key.isEmpty() || name.isEmpty() || api.isEmpty() || type !in setOf(0, 1, 3)) continue
            val extRaw = o.opt("ext")
            val ext = when (extRaw) {
                is JSONObject -> extRaw.toString()
                is JSONArray -> extRaw.toString()
                is String -> resolveExtIfRelative(baseUrl, extRaw.trim())
                else -> ""
            }
            val isPyApi = api.substringBefore('?').endsWith(".py", ignoreCase = true) || api.startsWith("./") || api.startsWith("/")
            sites += MobileTvBoxSite(
                key = key,
                name = name,
                type = type,
                api = if (type in setOf(0, 1) || isPyApi) resolveRelative(baseUrl, api) else api,
                searchable = o.optInt("searchable", 1) != 0,
                quickSearch = o.optInt("quickSearch", 1) != 0,
                ext = ext,
                jar = resolveRelative(baseUrl, o.optString("jar").trim()),
            )
        }
        val lives = mutableListOf<LiveSource>()
        root.optJSONArray("lives")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val u = o.optString("url").trim()
                if (u.isNotEmpty()) {
                    lives += LiveSource(o.optString("name").trim().ifEmpty { "配置直播源 ${lives.size + 1}" }, resolveRelative(baseUrl, u), o.optString("ua").trim())
                }
            }
        }
        val parses = mutableListOf<MobileTvBoxParse>()
        root.optJSONArray("parses")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val u = o.optString("url").trim()
                if (u.startsWith("http")) parses += MobileTvBoxParse(o.optString("name").trim(), u, o.optInt("type", 0))
            }
        }
        return MobileTvBoxConfig(sourceUrl, spider, sites, lives, parses)
    }

    private fun resolveRelative(baseUrl: String, target: String): String {
        if (target.isEmpty() || target.startsWith("http://", true) || target.startsWith("https://", true)) return target
        val parts = target.split(";md5;", limit = 2)
        val pathPart = parts[0]
        val resolved = runCatching {
            val base = URI(baseUrl)
            if (pathPart.startsWith("./")) base.resolve(pathPart.removePrefix("./")).toString()
            else if (pathPart.startsWith("/")) base.resolve(pathPart).toString()
            else pathPart
        }.getOrDefault(pathPart)
        return if (parts.size == 2) "$resolved;md5;${parts[1]}" else resolved
    }

    private fun resolveExtIfRelative(baseUrl: String, ext: String): String =
        if (ext.startsWith("./") || ext.startsWith("/")) resolveRelative(baseUrl, ext) else ext
}

/**
 * 手机端嵌入式 Chaquopy Python 3.11 爬虫执行器（原生进程内执行 .py 站点，无需电脑或外置依赖）。
 */
class MobilePythonSpiderClient(
    private val context: Context,
    private val http: OkHttpClient,
) {
    private val pyDir = File(context.applicationContext.filesDir, "py_spiders")
    private val initLock = Any()

    private fun ensurePython(): Python {
        if (!Python.isStarted()) {
            synchronized(initLock) {
                if (!Python.isStarted()) {
                    Python.start(AndroidPlatform(context.applicationContext))
                }
            }
        }
        return Python.getInstance()
    }

    private fun ensureScriptFile(site: MobileTvBoxSite): String {
        pyDir.mkdirs()
        val key = Util.md5(site.api)
        val file = File(pyDir, "$key.py")
        if (file.isFile && file.length() > 64L && System.currentTimeMillis() - file.lastModified() < 2 * 3600_000L) {
            return file.absolutePath
        }
        val req = Request.Builder().url(VodUrlUtils.toAsciiUrl(site.api)).header("User-Agent", VodUrlUtils.TVBOX_UA).get().build()
        val code = http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("下载 Python 爬虫脚本失败（HTTP ${resp.code}）")
            resp.body?.string().orEmpty()
        }
        if (code.length < 32) throw IOException("Python 爬虫脚本为空")
        file.writeText(code, Charsets.UTF_8)
        return file.absolutePath
    }

    fun call(action: String, site: MobileTvBoxSite, params: JSONObject = JSONObject()): JSONObject {
        val scriptPath = ensureScriptFile(site)
        val py = ensurePython()
        val bridge = py.getModule("tvbox_py_bridge")
        val raw = bridge.callAttr("dispatch", action, site.key, scriptPath, site.ext, params.toString()).toString()
        val resp = JSONObject(raw)
        if (!resp.optBoolean("ok", false)) {
            throw IOException(resp.optString("error").ifBlank { "Python 爬虫执行失败" })
        }
        val data = resp.opt("data")
        return when (data) {
            is JSONObject -> data
            is String -> runCatching { JSONObject(data) }.getOrDefault(JSONObject())
            else -> JSONObject()
        }
    }
}

class MobileTvBoxSiteClient(
    private val http: OkHttpClient,
    private val jarLoader: MobileTvBoxJarLoader,
    private val pyClient: MobilePythonSpiderClient? = null,
) {
    fun home(site: MobileTvBoxSite, defaultJar: String): VodPage {
        if (site.type in setOf(0, 1)) return fetchMacCmsHome(site)
        if (site.isPythonSpider) {
            val root = (pyClient ?: throw IOException("Python 引擎未初始化")).call("home", site)
            val cats = parseCategories(root.optJSONArray("class"))
            val items = parseItems(root.optJSONArray("list"), site)
            return VodPage(cats, items, 1, maxOf(root.optInt("pagecount", if (items.isNotEmpty()) 2 else 1), 1))
        }
        val spider = jarLoader.getSpider(site, defaultJar)
        var homeErr: Throwable? = null
        val homeRaw = try {
            spider.homeContent(false)
        } catch (t: Throwable) {
            homeErr = t
            "{}"
        }
        val root = safeJson(homeRaw)
        val categories = parseCategories(root.optJSONArray("class"))
        var items = parseItems(root.optJSONArray("list"), site)
        if (items.isEmpty()) items = parseItems(safeJson(runCatching { spider.homeVideoContent() }.getOrDefault("{}")).optJSONArray("list"), site)
        if (items.isEmpty() && categories.isNotEmpty()) {
            val first = runCatching { spider.categoryContent(categories.first().id, "1", false, HashMap()) }.getOrDefault("{}")
            items = parseItems(safeJson(first).optJSONArray("list"), site)
        }
        if (items.isEmpty() && categories.isEmpty() && homeErr != null) {
            var cur: Throwable = homeErr
            while (cur.cause != null && cur.cause !== cur) cur = cur.cause!!
            val msg = if (cur is UnsatisfiedLinkError) {
                "站点「${site.name}」需要 ARM 原生库（x86 模拟器暂不支持，真实手机正常）"
            } else {
                "加载「${site.name}」失败：${cur.message?.takeIf { it.isNotBlank() } ?: cur.javaClass.simpleName}"
            }
            throw IOException(msg, cur)
        }
        return VodPage(categories, items, page = 1, pageCount = 1)
    }

    fun category(site: MobileTvBoxSite, defaultJar: String, tid: String, page: Int): VodPage {
        if (site.type in setOf(0, 1)) return fetchMacCmsCategory(site, tid, page)
        if (site.isPythonSpider) {
            val root = (pyClient ?: throw IOException("Python 引擎未初始化")).call("category", site, JSONObject().put("tid", tid).put("pg", page.toString()))
            val items = parseItems(root.optJSONArray("list"), site)
            return VodPage(emptyList(), items, page, maxOf(root.optInt("pagecount", if (items.isNotEmpty()) page + 1 else page), page))
        }
        val spider = jarLoader.getSpider(site, defaultJar)
        val root = safeJson(spider.categoryContent(tid, page.toString(), false, HashMap()))
        val items = parseItems(root.optJSONArray("list"), site)
        val pageCount = root.optInt("pagecount", if (items.isNotEmpty()) page + 1 else page)
        return VodPage(emptyList(), items, page, maxOf(pageCount, page))
    }

    fun search(site: MobileTvBoxSite, defaultJar: String, keyword: String, page: Int = 1): List<VodItem> {
        if (site.type in setOf(0, 1)) return fetchMacCmsSearch(site, keyword, page)
        if (site.isPythonSpider) {
            val root = (pyClient ?: throw IOException("Python 引擎未初始化")).call("search", site, JSONObject().put("key", keyword).put("pg", page.toString()))
            return parseItems(root.optJSONArray("list"), site)
        }
        val spider = jarLoader.getSpider(site, defaultJar)
        val raw = if (page <= 1) spider.searchContent(keyword, false) else spider.searchContent(keyword, false, page.toString())
        return parseItems(safeJson(raw).optJSONArray("list"), site)
    }

    fun detail(site: MobileTvBoxSite, defaultJar: String, vodId: String): VodDetail {
        if (site.type in setOf(0, 1)) return fetchMacCmsDetail(site, vodId)
        if (site.isPythonSpider) {
            val root = (pyClient ?: throw IOException("Python 引擎未初始化")).call("detail", site, JSONObject().put("id", vodId))
            val obj = root.optJSONArray("list")?.optJSONObject(0)
                ?: root.takeIf { it.has("vod_play_url") || it.has("vod_name") }
                ?: throw IOException("未获取到影片详情")
            return parseDetailObject(obj, vodId)
        }
        val spider = jarLoader.getSpider(site, defaultJar)
        val root = safeJson(spider.detailContent(listOf(vodId)))
        val obj = root.optJSONArray("list")?.optJSONObject(0)
            ?: root.takeIf { it.has("vod_play_url") || it.has("vod_name") }
            ?: throw IOException("未获取到影片详情")
        return parseDetailObject(obj, vodId)
    }

    fun play(site: MobileTvBoxSite, defaultJar: String, flag: String, id: String, parses: List<MobileTvBoxParse>): VodPlayResult {
        if (site.type in setOf(0, 1)) {
            val clean = id.trim()
            return VodPlayResult(url = clean, needsSniff = !Util.isVideoFormat(clean))
        }
        val root = if (site.isPythonSpider) {
            (pyClient ?: throw IOException("Python 引擎未初始化")).call("play", site, JSONObject().put("flag", flag).put("id", id))
        } else {
            val spider = jarLoader.getSpider(site, defaultJar)
            safeJson(spider.playerContent(flag, id, emptyList()))
        }
        var rawUrl = extractPlayUrl(root.opt("url"))
        if (rawUrl.isEmpty() && (id.startsWith("http://", true) || id.startsWith("https://", true))) rawUrl = id.trim()
        if (rawUrl.isEmpty()) throw IOException("该线路暂无可用播放地址，请尝试切换其他线路")
        val mergedHeaders = LinkedHashMap<String, String>()
        mergedHeaders.putAll(parseHeaders(root.opt("header")))
        val (urlWithoutPipe, pipeHeaders) = VodUrlUtils.splitPipeHeaders(rawUrl)
        mergedHeaders.putAll(pipeHeaders)
        val url = rewriteProxyUrl(urlWithoutPipe)
        val parseFlag = root.optInt("parse", 0)
        val jxFlag = root.optInt("jx", 0)
        if (jxFlag == 1 && !Util.isVideoFormat(url)) {
            parses.firstOrNull { it.type == 1 }?.let { jp ->
                runCatching {
                    val req = Request.Builder().url(jp.url + URLEncoder.encode(url, "UTF-8")).header("User-Agent", Util.CHROME).get().build()
                    http.newCall(req).execute().use { resp ->
                        if (resp.isSuccessful) {
                            val obj = safeJson(resp.body?.string().orEmpty())
                            val resolved = obj.optString("url").trim()
                            if (resolved.startsWith("http")) return VodPlayResult(resolved, VodUrlUtils.sanitizeHttpHeaders(parseHeaders(obj.opt("header"))), false)
                        }
                    }
                }
            }
        }
        val needsSniff = parseFlag == 1 && !Util.isVideoFormat(url) && !url.contains("127.0.0.1") && !url.startsWith("file://", true) && !url.startsWith("data:", true)
        return VodPlayResult(url = url, headers = VodUrlUtils.sanitizeHttpHeaders(mergedHeaders), needsSniff = needsSniff)
    }

    private fun fetchMacCmsHome(site: MobileTvBoxSite): VodPage {
        val sep = if (site.api.contains('?')) '&' else '?'
        val body = httpGet("${site.api}${sep}ac=list")
        if (site.type == 0 || body.trimStart().startsWith("<")) return MacCmsClient.parseXmlPage(body, com.hongguotv.core.vod.MacCmsSite(site.key, site.name, site.api), 1)
        val cats = MacCmsClient.parseCategories(safeJson(body).optJSONArray("class"))
        val detailRoot = safeJson(httpGet("${site.api}${sep}ac=detail&pg=1"))
        val items = MacCmsClient.parseJsonItems(detailRoot.optJSONArray("list"), com.hongguotv.core.vod.MacCmsSite(site.key, site.name, site.api))
        return VodPage(cats, items, 1, maxOf(detailRoot.optInt("pagecount", 1), 1))
    }

    private fun fetchMacCmsCategory(site: MobileTvBoxSite, tid: String, page: Int): VodPage {
        val sep = if (site.api.contains('?')) '&' else '?'
        val q = if (tid.isBlank()) "ac=detail&pg=$page" else "ac=detail&t=$tid&pg=$page"
        val body = httpGet("${site.api}${sep}$q")
        val ms = com.hongguotv.core.vod.MacCmsSite(site.key, site.name, site.api)
        if (site.type == 0 || body.trimStart().startsWith("<")) return MacCmsClient.parseXmlPage(body, ms, page)
        val root = safeJson(body)
        return VodPage(emptyList(), MacCmsClient.parseJsonItems(root.optJSONArray("list"), ms), page, maxOf(root.optInt("pagecount", page), page))
    }

    private fun fetchMacCmsSearch(site: MobileTvBoxSite, keyword: String, page: Int): List<VodItem> {
        val sep = if (site.api.contains('?')) '&' else '?'
        val body = httpGet("${site.api}${sep}ac=detail&wd=${URLEncoder.encode(keyword, "UTF-8")}&pg=$page")
        val ms = com.hongguotv.core.vod.MacCmsSite(site.key, site.name, site.api)
        if (site.type == 0 || body.trimStart().startsWith("<")) return MacCmsClient.parseXmlPage(body, ms, page).items
        return MacCmsClient.parseJsonItems(safeJson(body).optJSONArray("list"), ms)
    }

    private fun fetchMacCmsDetail(site: MobileTvBoxSite, vodId: String): VodDetail {
        val sep = if (site.api.contains('?')) '&' else '?'
        val body = httpGet("${site.api}${sep}ac=detail&ids=$vodId")
        if (site.type == 0 || body.trimStart().startsWith("<")) return MacCmsClient.parseXmlDetail(body, vodId)
        val obj = safeJson(body).optJSONArray("list")?.optJSONObject(0) ?: throw IOException("未获取到影片详情")
        return MacCmsClient.parseJsonDetail(obj, vodId)
    }

    private fun httpGet(url: String): String {
        val req = Request.Builder().url(VodUrlUtils.toAsciiUrl(url)).header("User-Agent", Util.CHROME).get().build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("站点请求失败（HTTP ${resp.code}）")
            return resp.body?.string().orEmpty()
        }
    }

    private fun parseCategories(arr: JSONArray?): List<VodCategory> {
        if (arr == null) return emptyList()
        val out = mutableListOf<VodCategory>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("type_id").trim()
            val name = o.optString("type_name").trim()
            if (id.isNotEmpty() && name.isNotEmpty()) out += VodCategory(id, name)
        }
        return out
    }

    private fun parseItems(arr: JSONArray?, site: MobileTvBoxSite): List<VodItem> {
        if (arr == null) return emptyList()
        val out = mutableListOf<VodItem>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("vod_id").trim()
            val title = o.optString("vod_name").trim()
            if (id.isEmpty() || title.isEmpty()) continue
            out += VodItem(id, title, o.optString("vod_pic").trim(), o.optString("vod_remarks").trim(), site.key, site.name)
        }
        return out
    }

    private fun parseDetailObject(obj: JSONObject, fallbackId: String): VodDetail = VodDetail(
        id = obj.optString("vod_id").trim().ifEmpty { fallbackId },
        title = obj.optString("vod_name").trim(),
        cover = obj.optString("vod_pic").trim(),
        remarks = obj.optString("vod_remarks").trim(),
        year = obj.optString("vod_year").trim(),
        area = obj.optString("vod_area").trim(),
        typeName = obj.optString("type_name").trim(),
        actor = obj.optString("vod_actor").trim(),
        director = obj.optString("vod_director").trim(),
        content = Jsoup.parse(obj.optString("vod_content").trim()).text().trim(),
        routes = VodUrlUtils.parseRoutes(obj.optString("vod_play_from").trim(), obj.optString("vod_play_url").trim()),
    )

    private fun extractPlayUrl(rawValue: Any?): String {
        if (rawValue == null || rawValue === JSONObject.NULL) return ""
        if (rawValue is JSONArray) {
            for (i in 0 until rawValue.length()) {
                val item = stripLabelPrefix(rawValue.optString(i))
                if (isPlayableScheme(item)) return item
            }
            return ""
        }
        val text = rawValue.toString().trim()
        if (text.isEmpty() || text.equals("null", true)) return ""
        if (text.startsWith("[") && text.endsWith("]")) {
            runCatching { JSONArray(text) }.getOrNull()?.let { return extractPlayUrl(it) }
        }
        for (part in text.split('#')) {
            val cleaned = stripLabelPrefix(part)
            if (isPlayableScheme(cleaned)) return cleaned
        }
        return stripLabelPrefix(text)
    }

    private fun stripLabelPrefix(raw: String): String {
        val t = raw.trim()
        val dollar = t.indexOf('$')
        return if (dollar >= 0 && dollar + 1 < t.length) t.substring(dollar + 1).trim() else t
    }

    private fun isPlayableScheme(u: String): Boolean =
        u.startsWith("http://", true) || u.startsWith("https://", true) ||
            u.startsWith("proxy://", true) || u.startsWith("rtmp://", true) ||
            u.startsWith("rtsp://", true) || u.startsWith("file://", true) || u.startsWith("data:", true)

    private fun rewriteProxyUrl(url: String): String {
        val port = Proxy.getPort()
        val trimmed = url.trim()
        if (trimmed.startsWith("proxy://", true)) {
            val query = trimmed.substringAfter("proxy://").trimStart('?', '/')
            return if (port > 0) "http://127.0.0.1:$port/proxy?$query" else trimmed
        }
        if (port > 0 && trimmed.contains("://-1/proxy", true)) return trimmed.replace("://-1/", "://127.0.0.1:$port/", true)
        if (port > 0 && trimmed.contains("127.0.0.1:-1/")) return trimmed.replace("127.0.0.1:-1/", "127.0.0.1:$port/")
        return trimmed
    }

    private fun parseHeaders(raw: Any?): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        val obj = when (raw) {
            is JSONObject -> raw
            is String -> if (raw.trim().startsWith("{")) runCatching { JSONObject(raw) }.getOrNull() else null
            else -> null
        } ?: return out
        val it = obj.keys()
        while (it.hasNext()) {
            val k = it.next()
            val v = obj.optString(k).trim()
            if (k.isNotBlank() && v.isNotBlank()) out[k] = v
        }
        return out
    }

    private fun safeJson(raw: String): JSONObject {
        val t = raw.removePrefix("\uFEFF").trim()
        val s = t.indexOf('{')
        val e = t.lastIndexOf('}')
        if (s < 0 || e <= s) return JSONObject()
        return runCatching { JSONObject(t.substring(s, e + 1)) }.getOrDefault(JSONObject())
    }
}

class MobileVodStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("hongguo_mobile_vod_live", Context.MODE_PRIVATE)

    var tvBoxConfigUrl: String
        get() = prefs.getString("tvbox_config_url", MobileTvBoxConfigLoader.DEFAULT_CONFIG_URL)?.trim().orEmpty()
            .ifEmpty { MobileTvBoxConfigLoader.DEFAULT_CONFIG_URL }
        set(v) = prefs.edit().putString("tvbox_config_url", v.trim().ifEmpty { MobileTvBoxConfigLoader.DEFAULT_CONFIG_URL }).apply()

    /** 保存多个影视配置源（名称 -> URL），随时一键切换而不互相覆盖。 */
    fun loadSavedConfigs(): List<Pair<String, String>> {
        val builtins = listOf(
            "饭太硬（默认主仓）" to MobileTvBoxConfigLoader.DEFAULT_CONFIG_URL,
            "内置 8 站直连资源" to "builtin://maccms",
        )
        val raw = prefs.getString("vod_saved_configs", "[]").orEmpty()
        val arr = runCatching { JSONArray(raw) }.getOrDefault(JSONArray())
        val custom = mutableListOf<Pair<String, String>>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val u = o.optString("url").trim()
            val n = o.optString("name").trim().ifEmpty { "自定义源 ${i + 1}" }
            if (u.isNotEmpty() && builtins.none { it.second == u }) custom += n to u
        }
        return builtins + custom.distinctBy { it.second }
    }

    fun addSavedConfig(name: String, url: String) {
        val cleanUrl = url.trim()
        if (cleanUrl.isEmpty()) return
        val cleanName = name.trim().ifEmpty {
            cleanUrl.substringAfter("://").substringBefore('/').ifBlank { "自定义影视源" }
        }
        val existing = loadSavedConfigs().drop(2).filterNot { it.second == cleanUrl }
        val updated = (listOf(cleanName to cleanUrl) + existing).take(20)
        val arr = JSONArray()
        updated.forEach { (n, u) -> arr.put(JSONObject().put("name", n).put("url", u)) }
        prefs.edit().putString("vod_saved_configs", arr.toString()).apply()
    }

    fun removeSavedConfig(url: String) {
        val remaining = loadSavedConfigs().drop(2).filterNot { it.second == url }
        val arr = JSONArray()
        remaining.forEach { (n, u) -> arr.put(JSONObject().put("name", n).put("url", u)) }
        prefs.edit().putString("vod_saved_configs", arr.toString()).apply()
    }

    var selectedSiteKey: String
        get() = prefs.getString("selected_site_key", "").orEmpty()
        set(v) = prefs.edit().putString("selected_site_key", v).apply()

    var selectedLiveSourceUrl: String
        get() = prefs.getString("selected_live_source_url", "").orEmpty()
        set(v) = prefs.edit().putString("selected_live_source_url", v).apply()

    var customLiveUrl: String
        get() = prefs.getString("custom_live_url", "").orEmpty().trim()
        set(v) = prefs.edit().putString("custom_live_url", v.trim()).apply()

    var lastLiveGroup: String
        get() = prefs.getString("last_live_group", "").orEmpty()
        set(v) = prefs.edit().putString("last_live_group", v).apply()

    var lastLiveChannel: String
        get() = prefs.getString("last_live_channel", "").orEmpty()
        set(v) = prefs.edit().putString("last_live_channel", v).apply()

    fun loadHistory(): List<VodHistoryEntry> {
        val arr = runCatching { JSONArray(prefs.getString("vod_history", "[]").orEmpty()) }.getOrDefault(JSONArray())
        val out = mutableListOf<VodHistoryEntry>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val vodId = o.optString("vodId")
            val title = o.optString("title")
            if (vodId.isBlank() || title.isBlank()) continue
            out += VodHistoryEntry(
                siteKey = o.optString("siteKey"),
                siteName = o.optString("siteName"),
                vodId = vodId,
                title = title,
                cover = o.optString("cover"),
                routeFlag = o.optString("routeFlag"),
                episodeName = o.optString("episodeName"),
                episodeIndex = o.optInt("episodeIndex", 0),
                positionMs = o.optLong("positionMs", 0L),
                durationMs = o.optLong("durationMs", 0L),
                updatedAt = o.optLong("updatedAt", 0L),
            )
        }
        return out.sortedByDescending { it.updatedAt }
    }

    fun saveHistory(entry: VodHistoryEntry) {
        val list = loadHistory().filterNot { it.siteKey == entry.siteKey && it.vodId == entry.vodId }.toMutableList()
        list.add(0, entry)
        val arr = JSONArray()
        list.take(100).forEach { e ->
            arr.put(
                JSONObject()
                    .put("siteKey", e.siteKey).put("siteName", e.siteName).put("vodId", e.vodId)
                    .put("title", e.title).put("cover", e.cover).put("routeFlag", e.routeFlag)
                    .put("episodeName", e.episodeName).put("episodeIndex", e.episodeIndex)
                    .put("positionMs", e.positionMs).put("durationMs", e.durationMs).put("updatedAt", e.updatedAt)
            )
        }
        prefs.edit().putString("vod_history", arr.toString()).apply()
    }

    fun clearHistory() = prefs.edit().remove("vod_history").apply()

    fun historyFor(siteKey: String, vodId: String): VodHistoryEntry? =
        loadHistory().firstOrNull { it.siteKey == siteKey && it.vodId == vodId }

    fun loadFavorites(): List<VodFavoriteEntry> {
        val arr = runCatching { JSONArray(prefs.getString("vod_favorites", "[]").orEmpty()) }.getOrDefault(JSONArray())
        val out = mutableListOf<VodFavoriteEntry>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val vodId = o.optString("vodId")
            val title = o.optString("title")
            if (vodId.isBlank() || title.isBlank()) continue
            out += VodFavoriteEntry(
                siteKey = o.optString("siteKey"),
                siteName = o.optString("siteName"),
                vodId = vodId,
                title = title,
                cover = o.optString("cover"),
                remarks = o.optString("remarks"),
                savedAt = o.optLong("savedAt", 0L),
            )
        }
        return out.sortedByDescending { it.savedAt }
    }

    fun isFavorite(siteKey: String, vodId: String): Boolean =
        loadFavorites().any { it.siteKey == siteKey && it.vodId == vodId }

    fun toggleFavorite(entry: VodFavoriteEntry): Boolean {
        val list = loadFavorites().toMutableList()
        val exists = list.any { it.siteKey == entry.siteKey && it.vodId == entry.vodId }
        val updated = if (exists) list.filterNot { it.siteKey == entry.siteKey && it.vodId == entry.vodId } else (listOf(entry) + list).take(200)
        val arr = JSONArray()
        updated.forEach { e ->
            arr.put(
                JSONObject()
                    .put("siteKey", e.siteKey).put("siteName", e.siteName).put("vodId", e.vodId)
                    .put("title", e.title).put("cover", e.cover).put("remarks", e.remarks).put("savedAt", e.savedAt)
            )
        }
        prefs.edit().putString("vod_favorites", arr.toString()).apply()
        return !exists
    }

    fun skipConfigFor(siteKey: String, vodId: String): VodSkipConfig {
        if (siteKey.isBlank() || vodId.isBlank()) return VodSkipConfig()
        val root = runCatching { JSONObject(prefs.getString("vod_skip_configs", "{}").orEmpty()) }.getOrDefault(JSONObject())
        val o = root.optJSONObject("$siteKey::$vodId") ?: return VodSkipConfig()
        return VodSkipConfig(
            introMs = o.optLong("introMs", 0L).coerceIn(0L, 10 * 60 * 1000L),
            outroMs = o.optLong("outroMs", 0L).coerceIn(0L, 10 * 60 * 1000L),
        )
    }

    fun saveSkipConfig(siteKey: String, vodId: String, config: VodSkipConfig) {
        if (siteKey.isBlank() || vodId.isBlank()) return
        val root = runCatching { JSONObject(prefs.getString("vod_skip_configs", "{}").orEmpty()) }.getOrDefault(JSONObject())
        val key = "$siteKey::$vodId"
        if (!config.hasAny) {
            root.remove(key)
        } else {
            root.put(
                key,
                JSONObject()
                    .put("introMs", config.introMs.coerceIn(0L, 10 * 60 * 1000L))
                    .put("outroMs", config.outroMs.coerceIn(0L, 10 * 60 * 1000L))
                    .put("at", System.currentTimeMillis()),
            )
            if (root.length() > 120) {
                val entries = mutableListOf<Pair<String, Long>>()
                val it = root.keys()
                while (it.hasNext()) {
                    val k = it.next()
                    entries += k to (root.optJSONObject(k)?.optLong("at", 0L) ?: 0L)
                }
                entries.sortedBy { it.second }.take(root.length() - 100).forEach { root.remove(it.first) }
            }
        }
        prefs.edit().putString("vod_skip_configs", root.toString()).apply()
    }
}

object MobileTvBoxRuntime {
    private val lock = Any()
    @Volatile private var initialized = false
    @Volatile private var cachedConfig: MobileTvBoxConfig? = null

    lateinit var http: OkHttpClient
        private set
    lateinit var store: MobileVodStore
        private set
    lateinit var jarLoader: MobileTvBoxJarLoader
        private set
    lateinit var siteClient: MobileTvBoxSiteClient
        private set
    private var localProxy: MobileTvBoxLocalProxy? = null

    fun ensureInit(context: Context, activity: Activity? = null) {
        Runtime.init(context.applicationContext)
        if (activity != null) Runtime.setActivity(activity)
        if (initialized) return
        synchronized(lock) {
            if (initialized) return
            val app = context.applicationContext
            MobileTvBoxTlsCompat.installHttpsDefaults()
            http = MobileTvBoxTlsCompat.applyTo(
                OkHttpClient.Builder()
                    .connectTimeout(12, TimeUnit.SECONDS)
                    .readTimeout(20, TimeUnit.SECONDS)
                    .writeTimeout(15, TimeUnit.SECONDS)
                    .followRedirects(true)
                    .followSslRedirects(true),
            ).build()
            store = MobileVodStore(app)
            jarLoader = MobileTvBoxJarLoader(app, http)
            siteClient = MobileTvBoxSiteClient(http, jarLoader, MobilePythonSpiderClient(app, http))
            localProxy = runCatching { MobileTvBoxLocalProxy { params -> jarLoader.proxy(params) } }.getOrNull()
            Thread({ runCatching { jarLoader.pruneDiskCache() } }, "mobile-jar-prune").apply { isDaemon = true }.start()
            initialized = true
        }
    }

    fun loadConfig(forceReload: Boolean = false): MobileTvBoxConfig {
        val url = store.tvBoxConfigUrl
        val existing = cachedConfig
        if (!forceReload && existing != null && existing.sourceUrl == url) return existing
        if (url == "builtin://maccms") {
            val built = MobileTvBoxConfigLoader.fallbackMacCmsConfig()
            cachedConfig = built
            return built
        }
        val loaded = runCatching { MobileTvBoxConfigLoader.fetch(http, url) }.getOrElse {
            // 若饭太硬临时不可达，无缝回退到内置 8 个实测国内直连 MacCMS 站
            MobileTvBoxConfigLoader.fallbackMacCmsConfig()
        }
        if (forceReload) jarLoader.clear()
        cachedConfig = loaded
        return loaded
    }

    fun updateConfigUrl(newUrl: String) {
        store.tvBoxConfigUrl = newUrl
        cachedConfig = null
        jarLoader.clear()
    }

    fun orderedSites(config: MobileTvBoxConfig): List<MobileTvBoxSite> {
        val direct = config.sites.filter { it.isDirectPriority }
        val others = config.sites.filterNot { it.isDirectPriority }
        return direct + others
    }

    fun resolveSite(config: MobileTvBoxConfig, explicitKey: String? = null): MobileTvBoxSite? {
        val preferred = explicitKey?.takeIf { it.isNotBlank() } ?: store.selectedSiteKey
        if (preferred.isNotBlank()) config.sites.firstOrNull { it.key == preferred }?.let { return it }
        return config.sites.firstOrNull { it.isDirectPriority } ?: config.sites.firstOrNull()
    }

    fun aggregateSearch(config: MobileTvBoxConfig, keyword: String, maxSites: Int = 6): List<VodItem> {
        val clean = keyword.trim()
        if (clean.isEmpty()) return emptyList()
        val sites = orderedSites(config).filter { it.searchable }.take(maxSites)
        if (sites.isEmpty()) return emptyList()
        val pool = Executors.newFixedThreadPool(minOf(sites.size, 6)) { r ->
            Thread(r, "mobile-vod-search").apply { isDaemon = true }
        }
        try {
            val futures = sites.map { s ->
                pool.submit(Callable { runCatching { siteClient.search(s, config.spider, clean, 1) }.getOrDefault(emptyList()) })
            }
            val merged = mutableListOf<VodItem>()
            for (f in futures) runCatching { merged.addAll(f.get(8, TimeUnit.SECONDS)) }
            return merged
        } finally {
            pool.shutdownNow()
        }
    }
}
