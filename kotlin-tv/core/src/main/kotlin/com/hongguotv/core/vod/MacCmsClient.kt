// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core.vod

import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.util.Base64
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.parser.Parser

data class MacCmsSite(
    val key: String,
    val name: String,
    val api: String,
    val isCustom: Boolean = false,
    /** 0=MacCMS XML, 1=MacCMS JSON, 3=TVBox Python(.py) 爬虫 */
    val siteType: Int = 1,
    val ext: String = "",
) {
    val isPythonSpider: Boolean
        get() = siteType == 3 && (api.substringBefore('?').endsWith(".py", ignoreCase = true) || api.contains(".py?", ignoreCase = true))
}

/**
 * 跨平台标准 MacCMS（苹果 CMS JSON / XML）影视点播客户端：
 * - 内置 8 个实测国内直连 700ms~3.7s 秒回、直出高清 m3u8 的免登录影视资源站；
 * - 支持全站并发聚合搜索、分类分页浏览、影片详情解析，并自动把直连 m3u8 路线置顶；
 * - 支持用户自定义增删任意苹果 CMS JSON/XML 接口。
 */
class MacCmsClient(baseHttp: OkHttpClient) {
    private val http: OkHttpClient = baseHttp.newBuilder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    fun fetchHome(site: MacCmsSite): VodPage {
        val sep = if (site.api.contains('?')) '&' else '?'
        val listBody = httpGet("${site.api}${sep}ac=list")
        if (listBody.trimStart().startsWith("<")) {
            return parseXmlPage(listBody, site, page = 1)
        }
        val listRoot = safeJson(listBody)
        val categories = parseCategories(listRoot.optJSONArray("class"))
        val detailBody = httpGet("${site.api}${sep}ac=detail&pg=1")
        val detailRoot = safeJson(detailBody)
        val items = parseJsonItems(detailRoot.optJSONArray("list"), site)
        val pageCount = detailRoot.optInt("pagecount", if (items.isNotEmpty()) 2 else 1)
        return VodPage(categories, items, page = 1, pageCount = maxOf(pageCount, 1))
    }

    fun fetchCategory(site: MacCmsSite, tid: String, page: Int): VodPage {
        val sep = if (site.api.contains('?')) '&' else '?'
        val query = if (tid.isBlank()) "ac=detail&pg=$page" else "ac=detail&t=$tid&pg=$page"
        val body = httpGet("${site.api}${sep}$query")
        if (body.trimStart().startsWith("<")) {
            return parseXmlPage(body, site, page)
        }
        val root = safeJson(body)
        val items = parseJsonItems(root.optJSONArray("list"), site)
        val pageCount = root.optInt("pagecount", page)
        return VodPage(emptyList(), items, page, maxOf(pageCount, page))
    }

    fun searchSite(site: MacCmsSite, keyword: String, page: Int = 1): List<VodItem> {
        val clean = keyword.trim()
        if (clean.isEmpty()) return emptyList()
        val sep = if (site.api.contains('?')) '&' else '?'
        val encoded = URLEncoder.encode(clean, "UTF-8")
        val body = httpGet("${site.api}${sep}ac=detail&wd=$encoded&pg=$page")
        if (body.trimStart().startsWith("<")) {
            return parseXmlPage(body, site, page).items
        }
        return parseJsonItems(safeJson(body).optJSONArray("list"), site)
    }

    /** 并发搜索多个站点并合并结果（单站超时或报错静默忽略，确保秒级返回）。 */
    fun aggregateSearch(sites: List<MacCmsSite>, keyword: String, maxSites: Int = 6): List<VodItem> {
        val clean = keyword.trim()
        if (clean.isEmpty() || sites.isEmpty()) return emptyList()
        val targets = sites.take(maxSites)
        val pool = Executors.newFixedThreadPool(minOf(targets.size, 6)) { r ->
            Thread(r, "hongguo-maccms-search").apply { isDaemon = true }
        }
        try {
            val futures = targets.map { site ->
                pool.submit(Callable { runCatching { searchSite(site, clean, 1) }.getOrDefault(emptyList()) })
            }
            val merged = mutableListOf<VodItem>()
            for (f in futures) {
                runCatching { merged.addAll(f.get(8, TimeUnit.SECONDS)) }
            }
            return merged
        } finally {
            pool.shutdownNow()
        }
    }

    fun fetchDetail(site: MacCmsSite, vodId: String): VodDetail {
        val sep = if (site.api.contains('?')) '&' else '?'
        val body = httpGet("${site.api}${sep}ac=detail&ids=$vodId")
        if (body.trimStart().startsWith("<")) {
            return parseXmlDetail(body, vodId)
        }
        val root = safeJson(body)
        val obj = root.optJSONArray("list")?.optJSONObject(0) ?: throw IOException("未获取到影片详情")
        return parseJsonDetail(obj, vodId)
    }

    private fun httpGet(rawUrl: String): String {
        val req = Request.Builder()
            .url(VodUrlUtils.toAsciiUrl(rawUrl))
            .header("User-Agent", VodUrlUtils.CHROME_UA)
            .header("Accept", "application/json,text/xml,*/*")
            .get()
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("影视站点请求失败（HTTP ${resp.code}）")
            return resp.body?.string().orEmpty()
        }
    }

    companion object {
        /** 实测国内直连秒回且直出 m3u8 的免登录默认影视站。 */
        val DEFAULT_SITES = listOf(
            MacCmsSite("zuidapi", "最大影视 · 极速", "https://api.zuidapi.com/api.php/provide/vod/"),
            MacCmsSite("guangsu", "光速影视 · 蓝光", "https://api.guangsuapi.com/api.php/provide/vod/"),
            MacCmsSite("hongniu", "红牛影视 · 高清", "https://www.hongniuzy2.com/api.php/provide/vod/"),
            MacCmsSite("zy360", "360影视 · 全库", "https://360zy.com/api.php/provide/vod/"),
            MacCmsSite("huya", "虎牙影视 · 多线", "https://www.huyaapi.com/api.php/provide/vod/"),
            MacCmsSite("jinying", "金鹰影视 · 剧集", "https://jyzyapi.com/provide/vod/"),
            MacCmsSite("wujin", "无尽影视 · 动漫", "https://api.wujinapi.me/api.php/provide/vod/"),
            MacCmsSite("niuniu", "牛牛影视 · 备用", "https://api.niuniuzy.me/api.php/provide/vod/"),
        )

        private val hiddenCategoryKeywords = listOf(
            "伦理", "福利", "成人", "里番", "情色", "写真", "三级", "AV", "午夜", "主播",
        )

        private fun safeJson(raw: String): JSONObject {
            val trimmed = raw.removePrefix("\uFEFF").trim()
            if (trimmed.isEmpty()) return JSONObject()
            val start = trimmed.indexOf('{')
            val end = trimmed.lastIndexOf('}')
            if (start < 0 || end <= start) return JSONObject()
            return runCatching { JSONObject(trimmed.substring(start, end + 1)) }.getOrDefault(JSONObject())
        }

        fun parseCategories(arr: JSONArray?): List<VodCategory> {
            if (arr == null) return emptyList()
            val out = mutableListOf<VodCategory>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("type_id").trim()
                val name = o.optString("type_name").trim()
                if (id.isNotEmpty() && name.isNotEmpty() && hiddenCategoryKeywords.none { name.contains(it, ignoreCase = true) }) {
                    out += VodCategory(id, name)
                }
            }
            return out
        }

        fun parseJsonItems(arr: JSONArray?, site: MacCmsSite): List<VodItem> {
            if (arr == null) return emptyList()
            val out = mutableListOf<VodItem>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("vod_id").trim()
                val title = o.optString("vod_name").trim()
                val typeName = o.optString("type_name").trim()
                if (id.isEmpty() || title.isEmpty()) continue
                if (hiddenCategoryKeywords.any { typeName.contains(it, ignoreCase = true) }) continue
                out += VodItem(
                    id = id,
                    title = title,
                    cover = o.optString("vod_pic").trim(),
                    remarks = o.optString("vod_remarks").trim(),
                    siteKey = site.key,
                    siteName = site.name,
                )
            }
            return out
        }

        fun parseJsonDetail(obj: JSONObject, fallbackId: String): VodDetail {
            val playFrom = obj.optString("vod_play_from").trim()
            val playUrl = obj.optString("vod_play_url").trim()
            return VodDetail(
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
                routes = VodUrlUtils.parseRoutes(playFrom, playUrl, preferM3u8 = true),
            )
        }

        fun parseXmlPage(xml: String, site: MacCmsSite, page: Int): VodPage {
            val doc = Jsoup.parse(xml, "", Parser.xmlParser())
            val categories = doc.select("class > ty").mapNotNull { el ->
                val id = el.attr("id").trim()
                val name = el.text().trim()
                if (id.isNotEmpty() && name.isNotEmpty() && hiddenCategoryKeywords.none { name.contains(it, true) }) {
                    VodCategory(id, name)
                } else null
            }
            val items = doc.select("list > video").mapNotNull { el ->
                val id = el.selectFirst("id")?.text()?.trim().orEmpty()
                val title = el.selectFirst("name")?.text()?.trim().orEmpty()
                val cover = el.selectFirst("pic")?.text()?.trim().orEmpty()
                val note = el.selectFirst("note")?.text()?.trim().orEmpty()
                val type = el.selectFirst("type")?.text()?.trim().orEmpty()
                if (id.isNotEmpty() && title.isNotEmpty() && hiddenCategoryKeywords.none { type.contains(it, true) }) {
                    VodItem(id, title, cover, note, site.key, site.name)
                } else null
            }
            val pageCount = doc.selectFirst("list")?.attr("pagecount")?.toIntOrNull() ?: page
            return VodPage(categories, items, page, maxOf(pageCount, page))
        }

        fun parseXmlDetail(xml: String, fallbackId: String): VodDetail {
            val doc = Jsoup.parse(xml, "", Parser.xmlParser())
            val v = doc.selectFirst("list > video") ?: throw IOException("未找到影片详情")
            val flags = mutableListOf<String>()
            val urlGroups = mutableListOf<String>()
            v.select("dl > dd").forEach { dd ->
                flags += dd.attr("flag").trim().ifEmpty { "默认线路" }
                urlGroups += dd.text().trim()
            }
            return VodDetail(
                id = v.selectFirst("id")?.text()?.trim().orEmpty().ifEmpty { fallbackId },
                title = v.selectFirst("name")?.text()?.trim().orEmpty(),
                cover = v.selectFirst("pic")?.text()?.trim().orEmpty(),
                remarks = v.selectFirst("note")?.text()?.trim().orEmpty(),
                year = v.selectFirst("year")?.text()?.trim().orEmpty(),
                area = v.selectFirst("area")?.text()?.trim().orEmpty(),
                typeName = v.selectFirst("type")?.text()?.trim().orEmpty(),
                actor = v.selectFirst("actor")?.text()?.trim().orEmpty(),
                director = v.selectFirst("director")?.text()?.trim().orEmpty(),
                content = Jsoup.parse(v.selectFirst("des")?.text().orEmpty()).text().trim(),
                routes = VodUrlUtils.parseRoutes(flags.joinToString("$$$"), urlGroups.joinToString("$$$"), preferM3u8 = true),
            )
        }
    }
}

/**
 * 桌面端通用影视源智能导入器：
 * - 若输入单个苹果 CMS 接口（含 /provide/vod 或 apijson.php）或单个 .py 爬虫地址，直接包装为单站点；
 * - 若输入 TVBox 单仓 / 多仓 JSON（含图片隐写壳 "**" + Base64 与 // 注释宽松 JSON），
 *   自动展开并批量提取全部桌面端可用的 MacCMS（type=0/1）与 Python 爬虫（type=3, *.py）站点。
 */
object MacCmsConfigImporter {
    private val lineCommentRegex = Regex("""(?m)^\s*//.*$""")
    private val trailingCommaRegex = Regex(""",\s*([}\]])""")

    data class ImportResult(
        val sites: List<MacCmsSite>,
        val skippedUnsupportedCount: Int,
    )

    fun importFromUrl(http: OkHttpClient, rawUrl: String, fallbackName: String = "自定义影视站", depth: Int = 0): ImportResult {
        if (depth > 2) return ImportResult(emptyList(), 0)
        val trimmed = rawUrl.trim()
        if (!trimmed.startsWith("http://", true) && !trimmed.startsWith("https://", true)) {
            throw IOException("请输入有效的 http:// 或 https:// 地址")
        }
        val ascii = VodUrlUtils.toAsciiUrl(trimmed)
        if (looksLikeDirectCmsEndpoint(ascii)) {
            val key = "custom_${ascii.hashCode().toUInt()}"
            return ImportResult(listOf(MacCmsSite(key, fallbackName.ifBlank { "自定义影视站" }, trimmed, isCustom = true, siteType = 1)), 0)
        }
        if (looksLikePythonSpiderUrl(ascii)) {
            val key = "py_${ascii.hashCode().toUInt()}"
            val guessed = fallbackName.ifBlank {
                trimmed.substringAfterLast('/').substringBefore('?').removeSuffix(".py").ifBlank { "Python 影视站" }
            }
            return ImportResult(listOf(MacCmsSite(key, guessed, trimmed, isCustom = true, siteType = 3)), 0)
        }
        val fastHttp = http.newBuilder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
        val req = Request.Builder()
            .url(ascii)
            .header("User-Agent", VodUrlUtils.TVBOX_UA)
            .header("Accept", "*/*")
            .get()
            .build()
        val rawBytes = fastHttp.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("拉取配置失败（HTTP ${resp.code}）")
            resp.body?.bytes() ?: throw IOException("配置内容为空")
        }
        val text = decodePayload(rawBytes)
        val json = parseRelaxedJson(text)
        // 兼容多仓 {"urls":[{"url":"..."}]}
        val multi = json.optJSONArray("urls")
        if (multi != null && multi.length() > 0 && !json.has("sites")) {
            val merged = mutableListOf<MacCmsSite>()
            var skippedTotal = 0
            for (i in 0 until minOf(multi.length(), 4)) {
                val subUrl = multi.optJSONObject(i)?.optString("url").orEmpty().trim()
                if (subUrl.startsWith("http")) {
                    val sub = runCatching { importFromUrl(http, subUrl, fallbackName, depth + 1) }.getOrNull()
                    if (sub != null) {
                        merged += sub.sites
                        skippedTotal += sub.skippedUnsupportedCount
                    }
                }
            }
            return ImportResult(merged.distinctBy { it.api }, skippedTotal)
        }
        return parseConfigSites(ascii, json)
    }

    fun looksLikeDirectCmsEndpoint(url: String): Boolean {
        val u = url.lowercase()
        return u.contains("/provide/vod") || u.contains("apijson.php") || u.contains("apixml.php")
    }

    fun looksLikePythonSpiderUrl(url: String): Boolean {
        val u = url.lowercase().substringBefore('?')
        return (u.startsWith("http://") || u.startsWith("https://")) && u.endsWith(".py")
    }

    fun decodePayload(raw: ByteArray): String {
        val text = String(raw, Charsets.UTF_8).trim()
        if (text.startsWith("{") && text.endsWith("}")) return text
        for (i in 0..(raw.size - 2)) {
            if (raw[i] == '*'.code.toByte() && raw[i + 1] == '*'.code.toByte()) {
                val b64 = String(raw, i + 2, raw.size - i - 2, Charsets.UTF_8).trim()
                val dec = runCatching { String(Base64.getMimeDecoder().decode(b64), Charsets.UTF_8) }.getOrNull()
                if (!dec.isNullOrBlank() && dec.contains("{")) return dec
                break
            }
        }
        val plain = runCatching { String(Base64.getMimeDecoder().decode(text), Charsets.UTF_8) }.getOrNull()
        if (!plain.isNullOrBlank() && plain.contains("{")) return plain
        return text
    }

    fun parseRelaxedJson(raw: String): JSONObject {
        val clean = raw.removePrefix("\uFEFF")
            .replace(lineCommentRegex, "")
            .replace(trailingCommaRegex, "$1")
            .trim()
        val s = clean.indexOf('{')
        val e = clean.lastIndexOf('}')
        if (s < 0 || e <= s) throw IOException("未识别到有效的 JSON 配置文件")
        return JSONObject(clean.substring(s, e + 1))
    }

    fun parseConfigSites(baseUrl: String, root: JSONObject): ImportResult {
        val arr = root.optJSONArray("sites") ?: return ImportResult(emptyList(), 0)
        val out = mutableListOf<MacCmsSite>()
        var skipped = 0
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val name = o.optString("name").trim()
            val type = o.optInt("type", -1)
            val apiRaw = o.optString("api").trim()
            if (name.isEmpty() || apiRaw.isEmpty()) continue
            val resolvedApi = resolveRelative(baseUrl, apiRaw)
            val extRaw = o.opt("ext")
            val ext = when (extRaw) {
                is JSONObject -> extRaw.toString()
                is JSONArray -> extRaw.toString()
                is String -> extRaw.trim()
                else -> ""
            }
            val isCms = (type == 0 || type == 1) && (resolvedApi.startsWith("http://", true) || resolvedApi.startsWith("https://", true))
            val isPy = (type == 3 || type == 4) && looksLikePythonSpiderUrl(resolvedApi)
            if (isCms || isPy) {
                val key = o.optString("key").trim().ifEmpty { "imp_${resolvedApi.hashCode().toUInt()}" }
                out += MacCmsSite(
                    key = "imp_$key",
                    name = name,
                    api = resolvedApi,
                    isCustom = true,
                    siteType = if (isPy) 3 else type,
                    ext = ext,
                )
            } else {
                skipped++
            }
        }
        // 智能排序：正常追剧/影视站点排在前面，18+/吃瓜/听书自动沉在后面（仍全部保留）
        val sorted = out.distinctBy { it.api }.sortedBy { s ->
            val n = s.name
            when {
                n.contains("🔞") || n.contains("成人") || n.contains("吃瓜") -> 2
                n.contains("听书") || n.contains("音乐") -> 1
                else -> 0
            }
        }
        return ImportResult(sorted, skipped)
    }

    private fun resolveRelative(baseUrl: String, target: String): String {
        if (target.startsWith("http://", true) || target.startsWith("https://", true)) return target
        return runCatching { URI(baseUrl).resolve(target).toString() }.getOrDefault(target)
    }
}
