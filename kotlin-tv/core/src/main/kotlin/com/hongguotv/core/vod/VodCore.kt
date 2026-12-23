// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core.vod

import java.net.IDN
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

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

data class VodHistoryEntry(
    val siteKey: String,
    val siteName: String,
    val vodId: String,
    val title: String,
    val cover: String,
    val routeFlag: String,
    val episodeName: String,
    val episodeIndex: Int,
    val positionMs: Long,
    val durationMs: Long,
    val updatedAt: Long,
)

data class VodFavoriteEntry(
    val siteKey: String,
    val siteName: String,
    val vodId: String,
    val title: String,
    val cover: String,
    val remarks: String,
    val savedAt: Long,
)

data class VodSkipConfig(
    val introMs: Long = 0L,
    val outroMs: Long = 0L,
) {
    val hasAny: Boolean get() = introMs > 0L || outroMs > 0L
}

/**
 * 纯逻辑判定：按剧自动跳过片头/片尾（含续播优先、单集电影/短片与大结局防误跳保护）。
 */
object VodSkipPolicy {
    private const val MIN_SKIP_MS = 3_000L
    private const val MIN_BODY_MS = 60_000L

    fun introSeekTargetMs(
        skip: VodSkipConfig,
        episodeCount: Int,
        durationMs: Long,
        currentPosMs: Long,
        pendingResumeMs: Long,
    ): Long? {
        if (episodeCount <= 1 || skip.introMs < MIN_SKIP_MS) return null
        if (pendingResumeMs > MIN_SKIP_MS) return null
        if (durationMs <= skip.introMs + skip.outroMs + MIN_BODY_MS) return null
        if (currentPosMs >= skip.introMs - 2_000L) return null
        return skip.introMs
    }

    fun shouldSkipOutroToNext(
        skip: VodSkipConfig,
        episodeIndex: Int,
        episodeCount: Int,
        durationMs: Long,
        currentPosMs: Long,
    ): Boolean {
        if (episodeCount <= 1 || episodeIndex + 1 >= episodeCount) return false
        if (skip.outroMs < MIN_SKIP_MS) return false
        if (durationMs <= skip.introMs + skip.outroMs + MIN_BODY_MS) return false
        return currentPosMs > skip.introMs && (durationMs - currentPosMs) <= skip.outroMs
    }
}

/**
 * 进程级影视线路健康缓存（10 分钟 TTL）：近期秒播线路优先，已知坏线自动沉底避坑。
 */
object VodRouteHealthCache {
    private const val TTL_MS = 10 * 60 * 1000L
    private data class Entry(val ok: Boolean, val latencyMs: Long, val at: Long)
    private val cache = ConcurrentHashMap<String, Entry>()

    private fun key(siteKey: String, flag: String) = "$siteKey::$flag"

    fun markSuccess(siteKey: String, flag: String, latencyMs: Long = 300L) {
        if (siteKey.isBlank() || flag.isBlank()) return
        cache[key(siteKey, flag)] = Entry(true, latencyMs, System.currentTimeMillis())
    }

    fun markFailure(siteKey: String, flag: String) {
        if (siteKey.isBlank() || flag.isBlank()) return
        cache[key(siteKey, flag)] = Entry(false, 9999L, System.currentTimeMillis())
    }

    fun orderedRouteIndices(siteKey: String, routes: List<VodRoute>, preferredIndex: Int = 0): List<Int> {
        val now = System.currentTimeMillis()
        return routes.indices.sortedWith(
            compareBy<Int> { idx ->
                val e = cache[key(siteKey, routes[idx].flag)]?.takeIf { now - it.at <= TTL_MS }
                when {
                    e == null -> 1
                    e.ok -> 0
                    else -> 2
                }
            }.thenBy { idx ->
                val e = cache[key(siteKey, routes[idx].flag)]?.takeIf { now - it.at <= TTL_MS }
                if (e != null && e.ok) e.latencyMs else Long.MAX_VALUE
            }.thenBy { idx ->
                if (idx == preferredIndex) -1 else idx
            },
        )
    }

    fun clear() = cache.clear()
}

/**
 * 影视搜索拼音首字母与关键字实时联想（首选优酷国内直连 API，爱奇艺兜底）。
 */
object VodSuggestApi {
    fun fetchSuggestions(http: OkHttpClient, query: String): List<String> {
        val clean = query.trim()
        if (clean.isEmpty()) return emptyList()
        val fastHttp = http.newBuilder()
            .connectTimeout(2500, TimeUnit.MILLISECONDS)
            .readTimeout(2500, TimeUnit.MILLISECONDS)
            .callTimeout(3500, TimeUnit.MILLISECONDS)
            .build()
        val encoded = URLEncoder.encode(clean, "UTF-8")

        runCatching {
            val req = Request.Builder()
                .url("https://tip.soku.com/searches/soku/kubox/v1/by_keyword.json?query=$encoded&site=14")
                .header("User-Agent", "Mozilla/5.0")
                .get()
                .build()
            fastHttp.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val list = parseYoukuJson(resp.body?.string().orEmpty())
                    if (list.isNotEmpty()) return list
                }
            }
        }

        runCatching {
            val req = Request.Builder()
                .url("https://suggest.video.iqiyi.com/?if=mobile&key=$encoded")
                .header("User-Agent", "Mozilla/5.0")
                .get()
                .build()
            fastHttp.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val list = parseIqiyiJson(resp.body?.string().orEmpty())
                    if (list.isNotEmpty()) return list
                }
            }
        }
        return emptyList()
    }

    fun parseYoukuJson(raw: String): List<String> {
        val obj = runCatching { JSONObject(raw.trim()) }.getOrNull() ?: return emptyList()
        val arr = obj.optJSONArray("r") ?: return emptyList()
        val out = LinkedHashSet<String>()
        for (i in 0 until arr.length()) {
            val w = arr.optJSONObject(i)?.optString("w")?.trim().orEmpty()
            if (w.isNotEmpty()) out += w
        }
        return out.take(16)
    }

    fun parseIqiyiJson(raw: String): List<String> {
        val obj = runCatching { JSONObject(raw.trim()) }.getOrNull() ?: return emptyList()
        val arr = obj.optJSONArray("data") ?: return emptyList()
        val out = LinkedHashSet<String>()
        for (i in 0 until arr.length()) {
            val w = arr.optJSONObject(i)?.optString("name")?.trim().orEmpty()
            if (w.isNotEmpty()) out += w
        }
        return out.take(16)
    }
}

/**
 * 影视通用 URL、线路解析、请求头清洗与 m3u8 贴片广告段智能剔除工具。
 */
object VodUrlUtils {
    const val TVBOX_UA = "okhttp/3.15"
    const val CHROME_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Safari/537.36"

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

    fun parseRoutes(playFrom: String, playUrl: String, preferM3u8: Boolean = false): List<VodRoute> {
        if (playUrl.isBlank()) return emptyList()
        val froms = playFrom.split("$$$")
        val groups = playUrl.split("$$$")
        val routes = mutableListOf<VodRoute>()
        for (i in groups.indices) {
            val flag = froms.getOrNull(i)?.trim().orEmpty().ifEmpty { "线路${i + 1}" }
            val episodes = groups[i].split('#').mapIndexedNotNull { epIdx, entry ->
                val clean = entry.trim()
                if (clean.isEmpty()) return@mapIndexedNotNull null
                val dollar = clean.indexOf('$')
                if (dollar >= 0) {
                    val name = clean.substring(0, dollar).trim().ifEmpty { "第${epIdx + 1}集" }
                    val url = clean.substring(dollar + 1).trim()
                    if (url.isNotEmpty()) VodEpisode(name, url) else null
                } else {
                    VodEpisode("第${epIdx + 1}集", clean)
                }
            }
            if (episodes.isNotEmpty()) routes += VodRoute(flag, episodes)
        }
        if (!preferM3u8 || routes.size <= 1) return routes
        return routes.sortedBy { r ->
            val f = r.flag.lowercase()
            val sample = r.episodes.firstOrNull()?.url?.lowercase().orEmpty()
            when {
                sample.contains(".m3u8") || f.contains("m3u8") -> 0
                sample.contains(".mp4") -> 1
                else -> 2
            }
        }
    }

    fun splitPipeHeaders(rawUrl: String): Pair<String, Map<String, String>> {
        val idx = rawUrl.indexOf('|')
        if (idx <= 0) return rawUrl.trim() to emptyMap()
        val url = rawUrl.substring(0, idx).trim()
        val map = LinkedHashMap<String, String>()
        rawUrl.substring(idx + 1).split('&').forEach { part ->
            val eq = part.indexOf('=')
            if (eq > 0) {
                val k = part.substring(0, eq).trim()
                val v = part.substring(eq + 1).trim()
                if (k.isNotEmpty() && v.isNotEmpty()) map[k] = v
            }
        }
        return url to map
    }

    fun sanitizeHttpHeaders(headers: Map<String, String>): Map<String, String> {
        if (headers.isEmpty()) return emptyMap()
        val clean = LinkedHashMap<String, String>()
        for ((rawKey, rawVal) in headers) {
            val k = rawKey.trim()
            if (k.isEmpty() || !k.all { it.code in 0x21..0x7E }) continue
            val v = rawVal.filter { it == '\t' || it.code in 0x20..0x7E }.trim()
            if (v.isNotEmpty()) clean[k] = v
        }
        return clean
    }

    fun isDirectMediaUrl(url: String): Boolean {
        val u = url.lowercase().substringBefore('?')
        return u.endsWith(".m3u8") || u.endsWith(".mp4") || u.endsWith(".mkv") ||
            u.endsWith(".flv") || u.endsWith(".ts") || u.endsWith(".mpd") ||
            u.contains(".m3u8") || u.contains(".mp4")
    }

    /**
     * 对资源站 Media m3u8 做安全轻量化去广告与绝对路径补全：
     * - 仅当检测到 `#EXT-X-DISCONTINUITY` 分段切换且某子段总时长在 4s~45s 之间（典型插播菠菜贴片广告），
     *   或者切片目录路径明显与主正片切片目录不同时，自动剔除该插播广告段；
     * - 所有相对切片 URL 与加密 KEY URI 自动解析为绝对地址，方便本地代理直接喂给播放器。
     */
    fun rewriteAndStripM3u8Ads(m3u8Text: String, baseUrl: String): String {
        val lines = m3u8Text.lines()
        if (lines.none { it.trim().startsWith("#EXTM3U", ignoreCase = true) }) return m3u8Text
        val isMaster = lines.any { it.trim().startsWith("#EXT-X-STREAM-INF", ignoreCase = true) }
        if (isMaster) {
            return lines.joinToString("\n") { raw ->
                val t = raw.trim()
                if (t.isNotEmpty() && !t.startsWith("#")) resolveUrl(baseUrl, t) else raw
            }
        }

        // 将 Media Playlist 拆成 header + 按 DISCONTINUITY 切分的段列表 + footer
        val header = mutableListOf<String>()
        data class Segment(val tags: List<String>, val uri: String, val durationSec: Double)
        val sections = mutableListOf<MutableList<Segment>>()
        var currentSection = mutableListOf<Segment>()
        var pendingTags = mutableListOf<String>()
        var pendingDuration = 0.0
        var inBody = false
        var hasEndList = false

        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#EXT-X-ENDLIST", ignoreCase = true)) {
                hasEndList = true
                continue
            }
            if (line.startsWith("#EXT-X-DISCONTINUITY", ignoreCase = true)) {
                inBody = true
                if (currentSection.isNotEmpty()) {
                    sections += currentSection
                    currentSection = mutableListOf()
                }
                continue
            }
            if (line.startsWith("#EXT-X-KEY", ignoreCase = true)) {
                val fixedKey = rewriteKeyUri(line, baseUrl)
                if (!inBody) header += fixedKey else pendingTags += fixedKey
                continue
            }
            if (line.startsWith("#EXTINF:", ignoreCase = true)) {
                inBody = true
                pendingDuration = line.substringAfter(':').substringBefore(',').trim().toDoubleOrNull() ?: 0.0
                pendingTags += line
                continue
            }
            if (line.startsWith("#")) {
                if (!inBody) header += line else pendingTags += line
                continue
            }
            // 媒体切片 URI
            inBody = true
            val absUri = resolveUrl(baseUrl, line)
            currentSection += Segment(pendingTags.toList(), absUri, pendingDuration)
            pendingTags = mutableListOf()
            pendingDuration = 0.0
        }
        if (currentSection.isNotEmpty()) sections += currentSection
        if (sections.isEmpty()) return m3u8Text

        // 统计各切片目录出现频次，识别主正片路径前缀
        val dirCounts = HashMap<String, Int>()
        sections.forEach { sec ->
            sec.forEach { seg ->
                val dir = seg.uri.substringBefore('?').substringBeforeLast('/', "")
                dirCounts[dir] = (dirCounts[dir] ?: 0) + 1
            }
        }
        val dominantDir = dirCounts.maxByOrNull { it.value }?.key.orEmpty()
        val totalSegments = sections.sumOf { it.size }

        val keptSections = if (sections.size <= 1) {
            sections
        } else {
            sections.filterIndexed { idx, sec ->
                val secDuration = sec.sumOf { it.durationSec }
                val secMainDir = sec.firstOrNull()?.uri?.substringBefore('?')?.substringBeforeLast('/', "").orEmpty()
                val looksShortAd = secDuration in 4.0..48.0 && sec.size <= 18 && totalSegments >= 25
                val differentDirAd = dominantDir.isNotEmpty() && secMainDir != dominantDir && sec.size <= 20 && secDuration <= 75.0
                val isMiddleDiscontinuityAd = idx > 0 && idx < sections.lastIndex && looksShortAd
                !(differentDirAd || isMiddleDiscontinuityAd)
            }.ifEmpty { sections }
        }

        val sb = StringBuilder()
        header.forEach { sb.append(it).append('\n') }
        keptSections.forEachIndexed { idx, sec ->
            if (idx > 0) sb.append("#EXT-X-DISCONTINUITY\n")
            sec.forEach { seg ->
                seg.tags.forEach { sb.append(it).append('\n') }
                sb.append(seg.uri).append('\n')
            }
        }
        if (hasEndList) sb.append("#EXT-X-ENDLIST\n")
        return sb.toString()
    }

    private val keyUriRegex = Regex("""URI="([^"]+)"""")

    private fun rewriteKeyUri(tagLine: String, baseUrl: String): String =
        keyUriRegex.replace(tagLine) { m ->
            val abs = resolveUrl(baseUrl, m.groupValues[1])
            """URI="$abs""""
        }

    private fun resolveUrl(baseUrl: String, ref: String): String {
        if (ref.startsWith("http://", true) || ref.startsWith("https://", true)) return ref
        return runCatching { URI(baseUrl).resolve(ref).toString() }.getOrDefault(ref)
    }
}
