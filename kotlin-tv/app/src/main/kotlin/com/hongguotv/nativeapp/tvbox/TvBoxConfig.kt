// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.tvbox

import android.util.Base64
import com.github.catvod.utils.Crypto
import java.io.IOException
import java.net.IDN
import java.net.URI
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

data class TvBoxSite(
    val key: String,
    val name: String,
    val type: Int,
    val api: String,
    val searchable: Boolean = true,
    val quickSearch: Boolean = true,
    val filterable: Boolean = true,
    val ext: String = "",
    val jar: String = "",
) {
    /** 识别免登录直连优先源（非网盘/配置/音乐/短剧源）。 */
    val isDirectPriority: Boolean
        get() {
            val n = name.lowercase()
            val a = api.lowercase()
            if (type == 0 || type == 1) return true
            val skipKeywords = listOf("云盘", "配置", "网盘", "四盘", "磁力", "音乐", "听书", "短剧", "短视", "一直播", "豆瓣", "片单", "push", "mydrive", "wogg", "seedhub", "sixv")
            return skipKeywords.none { it in n || it in a }
        }
}

data class TvBoxLiveSource(
    val name: String,
    val url: String,
    val ua: String = "",
)

data class TvBoxParse(
    val name: String,
    val url: String,
    val type: Int = 0,
)

data class TvBoxConfig(
    val sourceUrl: String,
    val spider: String,
    val sites: List<TvBoxSite>,
    val lives: List<TvBoxLiveSource>,
    val parses: List<TvBoxParse>,
)

data class VodCategory(val id: String, val name: String)

data class VodItem(
    val id: String,
    val title: String,
    val cover: String,
    val remarks: String = "",
    val siteKey: String = "",
    val siteName: String = "",
)

data class VodEpisode(val name: String, val url: String)

data class VodRoute(val flag: String, val episodes: List<VodEpisode>)

data class VodDetail(
    val id: String,
    val title: String,
    val cover: String,
    val remarks: String,
    val year: String,
    val area: String,
    val typeName: String,
    val actor: String,
    val director: String,
    val content: String,
    val routes: List<VodRoute>,
)

data class VodPage(
    val categories: List<VodCategory>,
    val items: List<VodItem>,
    val page: Int,
    val pageCount: Int,
) {
    val hasMore: Boolean get() = page < pageCount && items.isNotEmpty()
}

data class VodPlayResult(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val needsSniff: Boolean = false,
)

object TvBoxConfigLoader {
    const val DEFAULT_CONFIG_URL = "http://www.饭太硬.net/tv"
    const val TVBOX_UA = "okhttp/3.15"

    private val lineCommentRegex = Regex("""(?m)^\s*//.*$""")
    private val trailingCommaRegex = Regex(""",\s*([}\]])""")

    /** 将含中文的 URL 转为 ASCII punycode（如 饭太硬.net -> xn--sss604efuw.net）。 */
    fun toAsciiUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return trimmed
        return runCatching {
            val schemeEnd = trimmed.indexOf("://")
            if (schemeEnd <= 0) return trimmed
            val scheme = trimmed.substring(0, schemeEnd)
            val rest = trimmed.substring(schemeEnd + 3)
            val slash = rest.indexOf('/')
            val authority = if (slash >= 0) rest.substring(0, slash) else rest
            val path = if (slash >= 0) rest.substring(slash) else ""
            val colon = authority.lastIndexOf(':')
            val host = if (colon > 0 && !authority.endsWith("]")) authority.substring(0, colon) else authority
            val port = if (colon > 0 && !authority.endsWith("]")) authority.substring(colon) else ""
            val asciiHost = IDN.toASCII(host)
            "$scheme://$asciiHost$port$path"
        }.getOrDefault(trimmed)
    }

    fun fetch(http: OkHttpClient, rawUrl: String): TvBoxConfig {
        val normalized = toAsciiUrl(rawUrl)
        // 若用户直接填了一个标准苹果 CMS JSON 接口地址，自动包装为单站点配置。
        if (normalized.contains("/provide/vod", ignoreCase = true)) {
            return TvBoxConfig(
                sourceUrl = rawUrl,
                spider = "",
                sites = listOf(TvBoxSite("maccms_custom", "自定义影视站", 1, normalized)),
                lives = emptyList(),
                parses = emptyList(),
            )
        }
        val bytes = downloadBytes(http, normalized)
        val decoded = decodePayload(bytes)
        val json = parseRelaxedJson(decoded)
        // 支持多仓（{"urls":[{"url":"...","name":"..."}]}）：自动展开首个有效单仓。
        val multi = json.optJSONArray("urls")
        if (multi != null && multi.length() > 0 && !json.has("sites")) {
            for (i in 0 until multi.length()) {
                val sub = multi.optJSONObject(i)?.optString("url").orEmpty().trim()
                if (sub.startsWith("http")) {
                    return fetch(http, sub)
                }
            }
        }
        return parseConfigJson(rawUrl, normalized, json)
    }

    internal fun decodePayload(raw: ByteArray): String {
        val text = String(raw, Charsets.UTF_8).trim()
        if (text.startsWith("{") && text.endsWith("}")) return text
        // 1. TVBox 图片隐写壳（JPEG/BMP/PNG + "**" + Base64）
        val marker = findMarker(raw, byteArrayOf('*'.code.toByte(), '*'.code.toByte()))
        if (marker >= 0 && marker + 2 < raw.size) {
            val b64 = String(raw, marker + 2, raw.size - marker - 2, Charsets.UTF_8).trim()
            val decoded = runCatching {
                String(Base64.decode(b64, Base64.DEFAULT), Charsets.UTF_8)
            }.getOrNull()
            if (!decoded.isNullOrBlank() && decoded.contains("{")) return decoded
        }
        // 2. TVBox AES-CBC 十六进制加密配置（2423 + keyHex + 2324 + cipherHex + ivHex）
        if (text.length > 32 && text.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            val decrypted = runCatching { decryptHexConfig(text) }.getOrNull()
            if (!decrypted.isNullOrBlank() && decrypted.contains("{")) return decrypted
        }
        // 3. 纯 Base64 文本
        val plainB64 = runCatching {
            String(Base64.decode(text, Base64.DEFAULT), Charsets.UTF_8)
        }.getOrNull()
        if (!plainB64.isNullOrBlank() && plainB64.contains("{")) return plainB64
        return text
    }

    private fun decryptHexConfig(hex: String): String {
        val lower = hex.lowercase()
        val head = lower.indexOf("2423")
        val tail = lower.indexOf("2324", head + 4)
        if (head >= 0 && tail > head + 4) {
            val key = String(Crypto.hexToBytes(lower.substring(head + 4, tail)), Charsets.UTF_8)
            val bodyAndIv = lower.substring(tail + 4)
            if (bodyAndIv.length > 26) {
                val ivHex = bodyAndIv.substring(bodyAndIv.length - 26)
                val iv = String(Crypto.hexToBytes(ivHex), Charsets.UTF_8)
                val cipherHex = bodyAndIv.substring(0, bodyAndIv.length - 26)
                return Crypto.CBC(cipherHex, key, iv)
            }
        }
        throw IOException("无法解密配置")
    }

    internal fun parseRelaxedJson(raw: String): JSONObject {
        val clean = raw.removePrefix("\uFEFF")
            .replace(lineCommentRegex, "")
            .replace(trailingCommaRegex, "$1")
            .trim()
        val start = clean.indexOf('{')
        val end = clean.lastIndexOf('}')
        if (start < 0 || end <= start) throw IOException("影视配置文件不是有效的 JSON 格式")
        return JSONObject(clean.substring(start, end + 1))
    }

    internal fun parseConfigJson(sourceUrl: String, baseUrl: String, root: JSONObject): TvBoxConfig {
        val spider = resolveRelative(baseUrl, root.optString("spider").trim())
        val sitesArray = root.optJSONArray("sites") ?: JSONArray()
        val sites = mutableListOf<TvBoxSite>()
        for (i in 0 until sitesArray.length()) {
            val o = sitesArray.optJSONObject(i) ?: continue
            val key = o.optString("key").trim()
            val name = o.optString("name").trim()
            val type = o.optInt("type", -1)
            val api = o.optString("api").trim()
            if (key.isEmpty() || name.isEmpty() || api.isEmpty()) continue
            // 仅保留当前宿主支持的站点类型：0/1（MacCMS XML/JSON）与 3（JAR Spider）
            if (type !in setOf(0, 1, 3)) continue
            val extRaw = o.opt("ext")
            val ext = when (extRaw) {
                is JSONObject -> extRaw.toString()
                is JSONArray -> extRaw.toString()
                is String -> resolveExtIfRelative(baseUrl, extRaw.trim())
                else -> ""
            }
            val siteJar = resolveRelative(baseUrl, o.optString("jar").trim())
            sites += TvBoxSite(
                key = key,
                name = name,
                type = type,
                api = if (type in setOf(0, 1)) resolveRelative(baseUrl, api) else api,
                searchable = o.optInt("searchable", 1) != 0,
                quickSearch = o.optInt("quickSearch", 1) != 0,
                filterable = o.optInt("filterable", 1) != 0,
                ext = ext,
                jar = siteJar,
            )
        }
        val lives = parseLives(baseUrl, root.optJSONArray("lives"))
        val parses = parseParses(root.optJSONArray("parses"))
        return TvBoxConfig(sourceUrl, spider, sites, lives, parses)
    }

    private fun parseLives(baseUrl: String, array: JSONArray?): List<TvBoxLiveSource> {
        if (array == null) return emptyList()
        val out = mutableListOf<TvBoxLiveSource>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val directUrl = obj.optString("url").trim()
            if (directUrl.isNotEmpty()) {
                val name = obj.optString("name").trim().ifEmpty { "直播源 ${out.size + 1}" }
                val ua = obj.optString("ua").trim()
                out += TvBoxLiveSource(name, resolveRelative(baseUrl, directUrl), ua)
            }
            // 兼容旧 TVBox 嵌套 channels 结构
            val channels = obj.optJSONArray("channels") ?: continue
            for (j in 0 until channels.length()) {
                val ch = channels.optJSONObject(j) ?: continue
                val urls = ch.optJSONArray("urls") ?: continue
                for (k in 0 until urls.length()) {
                    val raw = urls.optString(k).trim()
                    val clean = raw.substringAfter("ext=").let { ext ->
                        if (raw.contains("ext=") && !ext.startsWith("http")) {
                            runCatching { String(Base64.decode(ext, Base64.DEFAULT), Charsets.UTF_8) }.getOrDefault(raw)
                        } else raw
                    }.trim()
                    if (clean.startsWith("http")) {
                        val name = ch.optString("name").trim().ifEmpty { "直播源 ${out.size + 1}" }
                        out += TvBoxLiveSource(name, clean)
                    }
                }
            }
        }
        return out.distinctBy { it.url }
    }

    private fun parseParses(array: JSONArray?): List<TvBoxParse> {
        if (array == null) return emptyList()
        val out = mutableListOf<TvBoxParse>()
        for (i in 0 until array.length()) {
            val o = array.optJSONObject(i) ?: continue
            val url = o.optString("url").trim()
            if (!url.startsWith("http")) continue
            out += TvBoxParse(o.optString("name").trim(), url, o.optInt("type", 0))
        }
        return out
    }

    private fun resolveRelative(baseUrl: String, target: String): String {
        if (target.isEmpty() || target.startsWith("http://") || target.startsWith("https://") || !target.startsWith("./")) {
            return target
        }
        val parts = target.split(";md5;", limit = 2)
        val resolved = runCatching { URI(baseUrl).resolve(parts[0]).toString() }.getOrDefault(parts[0])
        return if (parts.size == 2) "$resolved;md5;${parts[1]}" else resolved
    }

    private fun resolveExtIfRelative(baseUrl: String, ext: String): String {
        return if (ext.startsWith("./")) resolveRelative(baseUrl, ext) else ext
    }

    private fun findMarker(data: ByteArray, marker: ByteArray): Int {
        outer@ for (i in 0..data.size - marker.size) {
            for (j in marker.indices) {
                if (data[i + j] != marker[j]) continue@outer
            }
            return i
        }
        return -1
    }

    private fun downloadBytes(http: OkHttpClient, url: String): ByteArray {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", TVBOX_UA)
            .header("Accept", "*/*")
            .get()
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("获取影视配置失败（HTTP ${resp.code}）")
            val body = resp.body ?: throw IOException("影视配置响应为空")
            val bytes = body.bytes()
            if (bytes.isEmpty()) throw IOException("影视配置内容为空")
            return bytes
        }
    }
}
