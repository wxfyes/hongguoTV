// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.tvbox

import com.github.catvod.Proxy
import com.github.catvod.utils.Util
import java.io.IOException
import java.net.URLEncoder
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.parser.Parser

/**
 * 统一封装 TVBox type=3（JAR Spider）与 type=0/1（标准 MacCMS XML/JSON 资源站）的
 * 首页分类、分类翻页、搜索、详情选集与播放地址解析。
 */
internal class TvBoxSiteClient(
    private val http: OkHttpClient,
    private val jarLoader: TvBoxJarLoader,
) {
    fun home(site: TvBoxSite, defaultJar: String): VodPage {
        if (site.type in setOf(0, 1)) return fetchMacCmsHome(site)
        val spider = jarLoader.getSpider(site, defaultJar)
        val homeJson = runCatching { spider.homeContent(false) }.getOrDefault("{}")
        val root = safeJson(homeJson)
        val categories = parseCategories(root.optJSONArray("class"))
        var items = parseItems(root.optJSONArray("list"), site)
        if (items.isEmpty()) {
            val videoJson = runCatching { spider.homeVideoContent() }.getOrDefault("{}")
            items = parseItems(safeJson(videoJson).optJSONArray("list"), site)
        }
        if (items.isEmpty() && categories.isNotEmpty()) {
            val firstCat = runCatching {
                spider.categoryContent(categories.first().id, "1", false, HashMap())
            }.getOrDefault("{}")
            val catRoot = safeJson(firstCat)
            items = parseItems(catRoot.optJSONArray("list"), site)
        }
        return VodPage(categories, items, page = 1, pageCount = 1)
    }

    fun category(site: TvBoxSite, defaultJar: String, tid: String, page: Int): VodPage {
        if (site.type in setOf(0, 1)) return fetchMacCmsCategory(site, tid, page)
        val spider = jarLoader.getSpider(site, defaultJar)
        val raw = spider.categoryContent(tid, page.toString(), false, HashMap())
        val root = safeJson(raw)
        val items = parseItems(root.optJSONArray("list"), site)
        val pageCount = root.optInt("pagecount", if (items.isNotEmpty()) page + 1 else page)
        return VodPage(emptyList(), items, page, maxOf(pageCount, page))
    }

    fun search(site: TvBoxSite, defaultJar: String, keyword: String, page: Int = 1): List<VodItem> {
        if (site.type in setOf(0, 1)) return fetchMacCmsSearch(site, keyword, page)
        val spider = jarLoader.getSpider(site, defaultJar)
        val raw = if (page <= 1) spider.searchContent(keyword, false) else spider.searchContent(keyword, false, page.toString())
        val root = safeJson(raw)
        return parseItems(root.optJSONArray("list"), site)
    }

    fun detail(site: TvBoxSite, defaultJar: String, vodId: String): VodDetail {
        if (site.type in setOf(0, 1)) return fetchMacCmsDetail(site, vodId)
        val spider = jarLoader.getSpider(site, defaultJar)
        val raw = spider.detailContent(listOf(vodId))
        val root = safeJson(raw)
        val arr = root.optJSONArray("list")
        val obj = arr?.optJSONObject(0)
            ?: root.takeIf { it.has("vod_play_url") || it.has("vod_name") }
            ?: throw IOException("未获取到影片详情")
        return parseDetailObject(obj, vodId)
    }

    fun play(site: TvBoxSite, defaultJar: String, flag: String, id: String, parses: List<TvBoxParse>): VodPlayResult {
        if (site.type in setOf(0, 1)) {
            val clean = id.trim()
            val direct = Util.isVideoFormat(clean)
            return VodPlayResult(url = clean, needsSniff = !direct)
        }
        val spider = jarLoader.getSpider(site, defaultJar)
        val raw = spider.playerContent(flag, id, emptyList())
        val root = safeJson(raw)
        var rawUrl = extractPlayUrl(root.opt("url"))
        if (rawUrl.isEmpty() && (id.startsWith("http://", true) || id.startsWith("https://", true))) {
            rawUrl = id.trim()
        }
        if (rawUrl.isEmpty()) throw IOException("该线路暂无可用播放地址，请尝试切换其他线路或站点")

        val mergedHeaders = LinkedHashMap<String, String>()
        mergedHeaders.putAll(parseHeaders(root.opt("header")))
        val (urlWithoutPipe, pipeHeaders) = splitPipeHeaders(rawUrl)
        mergedHeaders.putAll(pipeHeaders)
        val url = rewriteProxyUrlIfNeeded(urlWithoutPipe)

        val parseFlag = root.optInt("parse", 0)
        val jxFlag = root.optInt("jx", 0)
        // 若接口要求官方 JSON 解析（jx=1）且配置里有 type=1 解析站，尝试直调解析接口
        if (jxFlag == 1 && !Util.isVideoFormat(url)) {
            val jsonParse = parses.firstOrNull { it.type == 1 }
            if (jsonParse != null) {
                runCatching {
                    val parsed = resolveJsonParse(jsonParse.url, url)
                    if (parsed != null) return parsed
                }
            }
        }
        val needsSniff = parseFlag == 1 &&
            !Util.isVideoFormat(url) &&
            !url.contains("127.0.0.1") &&
            !url.startsWith("file://", true) &&
            !url.startsWith("data:", true)
        return VodPlayResult(url = url, headers = sanitizeHttpHeaders(mergedHeaders), needsSniff = needsSniff)
    }

    private fun resolveJsonParse(parseBase: String, targetUrl: String): VodPlayResult? {
        val full = parseBase + URLEncoder.encode(targetUrl, "UTF-8")
        val req = Request.Builder().url(full).header("User-Agent", Util.CHROME).get().build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val obj = safeJson(resp.body?.string().orEmpty())
            val resolved = obj.optString("url").trim()
            if (resolved.startsWith("http")) {
                return VodPlayResult(resolved, parseHeaders(obj.opt("header")), needsSniff = false)
            }
        }
        return null
    }

    // ==================== MacCMS (type=0 XML / type=1 JSON) ====================

    private fun fetchMacCmsHome(site: TvBoxSite): VodPage {
        val sep = if (site.api.contains('?')) '&' else '?'
        val body = httpGet("${site.api}${sep}ac=list")
        if (site.type == 0 || body.trimStart().startsWith("<")) {
            return parseMacCmsXml(body, site, page = 1)
        }
        val root = safeJson(body)
        val categories = parseCategories(root.optJSONArray("class"))
        val detailBody = httpGet("${site.api}${sep}ac=detail&pg=1")
        val detailRoot = safeJson(detailBody)
        val items = parseItems(detailRoot.optJSONArray("list"), site)
        return VodPage(categories, items, 1, detailRoot.optInt("pagecount", 1))
    }

    private fun fetchMacCmsCategory(site: TvBoxSite, tid: String, page: Int): VodPage {
        val sep = if (site.api.contains('?')) '&' else '?'
        val query = if (tid.isBlank()) "ac=detail&pg=$page" else "ac=detail&t=$tid&pg=$page"
        val body = httpGet("${site.api}${sep}$query")
        if (site.type == 0 || body.trimStart().startsWith("<")) {
            return parseMacCmsXml(body, site, page)
        }
        val root = safeJson(body)
        val items = parseItems(root.optJSONArray("list"), site)
        return VodPage(emptyList(), items, page, root.optInt("pagecount", page))
    }

    private fun fetchMacCmsSearch(site: TvBoxSite, keyword: String, page: Int): List<VodItem> {
        val sep = if (site.api.contains('?')) '&' else '?'
        val encoded = URLEncoder.encode(keyword, "UTF-8")
        val body = httpGet("${site.api}${sep}ac=detail&wd=$encoded&pg=$page")
        if (site.type == 0 || body.trimStart().startsWith("<")) {
            return parseMacCmsXml(body, site, page).items
        }
        return parseItems(safeJson(body).optJSONArray("list"), site)
    }

    private fun fetchMacCmsDetail(site: TvBoxSite, vodId: String): VodDetail {
        val sep = if (site.api.contains('?')) '&' else '?'
        val body = httpGet("${site.api}${sep}ac=detail&ids=$vodId")
        if (site.type == 0 || body.trimStart().startsWith("<")) {
            return parseMacCmsXmlDetail(body, vodId)
        }
        val root = safeJson(body)
        val obj = root.optJSONArray("list")?.optJSONObject(0) ?: throw IOException("未获取到影片详情")
        return parseDetailObject(obj, vodId)
    }

    private fun parseMacCmsXml(xml: String, site: TvBoxSite, page: Int): VodPage {
        val doc = Jsoup.parse(xml, "", Parser.xmlParser())
        val categories = doc.select("class > ty").mapNotNull { el ->
            val id = el.attr("id").trim()
            val name = el.text().trim()
            if (id.isNotEmpty() && name.isNotEmpty()) VodCategory(id, name) else null
        }
        val items = doc.select("list > video").mapNotNull { el ->
            val id = el.selectFirst("id")?.text()?.trim().orEmpty()
            val title = el.selectFirst("name")?.text()?.trim().orEmpty()
            val cover = el.selectFirst("pic")?.text()?.trim().orEmpty()
            val note = el.selectFirst("note")?.text()?.trim().orEmpty()
            if (id.isNotEmpty() && title.isNotEmpty()) VodItem(id, title, cover, note, site.key, site.name) else null
        }
        val pageCount = doc.selectFirst("list")?.attr("pagecount")?.toIntOrNull() ?: page
        return VodPage(categories, items, page, maxOf(pageCount, page))
    }

    private fun parseMacCmsXmlDetail(xml: String, fallbackId: String): VodDetail {
        val doc = Jsoup.parse(xml, "", Parser.xmlParser())
        val v = doc.selectFirst("list > video") ?: throw IOException("未找到影片 XML 详情")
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
            routes = buildRoutes(flags.joinToString("$$$"), urlGroups.joinToString("$$$")),
        )
    }

    // ==================== 通用 JSON 解析辅助 ====================

    internal fun parseDetailObject(obj: JSONObject, fallbackId: String): VodDetail {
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
            routes = buildRoutes(playFrom, playUrl),
        )
    }

    internal fun buildRoutes(playFrom: String, playUrl: String): List<VodRoute> =
        parseRoutes(playFrom, playUrl)

    companion object {
        internal fun extractPlayUrl(rawValue: Any?): String {
            if (rawValue == null || rawValue === JSONObject.NULL) return ""
            if (rawValue is JSONArray) {
                for (i in 0 until rawValue.length()) {
                    val item = rawValue.optString(i).trim()
                    if (isPlayableScheme(item)) return item
                }
                return ""
            }
            val text = rawValue.toString().trim()
            if (text.isEmpty() || text.equals("null", ignoreCase = true)) return ""
            // 兜底：部分爬虫把数组序列化成 JSON 字符串
            if (text.startsWith("[") && text.endsWith("]")) {
                val arr = runCatching { JSONArray(text) }.getOrNull()
                if (arr != null) return extractPlayUrl(arr)
            }
            return text
        }

        private fun isPlayableScheme(url: String): Boolean =
            url.startsWith("http://", true) ||
                url.startsWith("https://", true) ||
                url.startsWith("rtmp://", true) ||
                url.startsWith("rtsp://", true) ||
                url.startsWith("proxy://", true) ||
                url.startsWith("file://", true) ||
                url.startsWith("data:", true)

        /**
         * 清洗爬虫返回的 HTTP 请求头，剔除所有会导致 OkHttp 抛 IllegalArgumentException 的非法字符
         *（如中文、换行、控制字符、空白键名），彻底防止 Media3 报 ERROR_CODE_FAILED_RUNTIME_CHECK。
         */
        internal fun sanitizeHttpHeaders(raw: Map<String, String>): Map<String, String> {
            if (raw.isEmpty()) return emptyMap()
            val clean = LinkedHashMap<String, String>()
            for ((rawKey, rawVal) in raw) {
                val k = rawKey.trim()
                val v = rawVal.trim().replace("\r", "").replace("\n", "")
                if (k.isEmpty() || v.isEmpty()) continue
                if (!k.all { it.code in 0x21..0x7E }) continue
                val asciiVal = v.filter { it.code == 0x09 || it.code in 0x20..0x7E }.trim()
                if (asciiVal.isNotEmpty()) clean[k] = asciiVal
            }
            return clean
        }

        internal fun rewriteProxyUrlIfNeeded(url: String): String {
            val trimmed = url.trim()
            if (trimmed.startsWith("proxy://", ignoreCase = true)) {
                val query = trimmed.substring("proxy://".length).trimStart('?', '/')
                val base = Proxy.getUrl(true)
                return if (query.isEmpty()) base else "$base?$query"
            }
            // 兜底：若加密爬虫内部尚未找到本地端口而输出了 127.0.0.1:-1/ 或 127.0.0.1:0/，自动替换为真实代理端口
            val activePort = Proxy.getPort()
            if (activePort > 0) {
                val fixed = trimmed
                    .replace("http://127.0.0.1:-1/", "http://127.0.0.1:$activePort/")
                    .replace("http://127.0.0.1:0/", "http://127.0.0.1:$activePort/")
                    .replace("http://localhost:-1/", "http://127.0.0.1:$activePort/")
                if (fixed != trimmed) return fixed
            }
            return trimmed
        }

        internal fun splitPipeHeaders(rawUrl: String): Pair<String, Map<String, String>> {
            val pipe = rawUrl.indexOf('|')
            if (pipe <= 0) return rawUrl to emptyMap()
            val cleanUrl = rawUrl.substring(0, pipe).trim()
            val headers = LinkedHashMap<String, String>()
            rawUrl.substring(pipe + 1).split('&').forEach { pair ->
                val eq = pair.indexOf('=')
                if (eq > 0) {
                    val k = pair.substring(0, eq).trim()
                    val v = pair.substring(eq + 1).trim()
                    if (k.isNotEmpty() && v.isNotEmpty()) headers[k] = v
                }
            }
            return cleanUrl to headers
        }

        internal fun parseRoutes(playFrom: String, playUrl: String): List<VodRoute> {
            if (playUrl.isBlank()) return emptyList()
            val flags = playFrom.split("$$$").map { it.trim() }
            val groups = playUrl.split("$$$")
            val routes = mutableListOf<VodRoute>()
            groups.forEachIndexed { idx, group ->
                val flag = flags.getOrNull(idx).orEmpty().ifBlank { "线路 ${idx + 1}" }
                val episodes = group.split('#').mapNotNull { seg ->
                    val clean = seg.trim()
                    if (clean.isEmpty()) return@mapNotNull null
                    val dollar = clean.indexOf('$')
                    if (dollar > 0) {
                        val epName = clean.substring(0, dollar).trim().ifEmpty { "正片" }
                        val epUrl = clean.substring(dollar + 1).trim()
                        if (epUrl.isNotEmpty()) VodEpisode(epName, epUrl) else null
                    } else {
                        VodEpisode("正片", clean)
                    }
                }
                if (episodes.isNotEmpty()) routes += VodRoute(flag, episodes)
            }
            return routes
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

    private fun parseItems(arr: JSONArray?, site: TvBoxSite): List<VodItem> {
        if (arr == null) return emptyList()
        val out = mutableListOf<VodItem>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("vod_id").trim()
            val title = o.optString("vod_name").trim()
            if (id.isEmpty() || title.isEmpty()) continue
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

    private fun parseHeaders(raw: Any?): Map<String, String> {
        val obj = when (raw) {
            is JSONObject -> raw
            is String -> runCatching { JSONObject(raw) }.getOrNull()
            else -> null
        } ?: return emptyMap()
        val map = LinkedHashMap<String, String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = obj.optString(k).trim()
            if (k.isNotBlank() && v.isNotBlank()) map[k] = v
        }
        return map
    }

    private fun safeJson(raw: String?): JSONObject {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return JSONObject()
        return runCatching { JSONObject(text) }.getOrElse { JSONObject() }
    }

    private fun httpGet(url: String): String {
        val req = Request.Builder().url(url).header("User-Agent", Util.CHROME).get().build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("请求影视站失败（HTTP ${resp.code}）")
            return resp.body?.string().orEmpty()
        }
    }
}
