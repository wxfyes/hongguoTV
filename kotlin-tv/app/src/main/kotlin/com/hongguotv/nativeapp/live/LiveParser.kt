// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.live

import com.hongguotv.nativeapp.tvbox.TvBoxConfigLoader
import com.hongguotv.nativeapp.tvbox.TvBoxLiveSource
import java.io.IOException
import okhttp3.OkHttpClient
import okhttp3.Request

data class LiveStream(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
)

data class LiveChannel(
    val name: String,
    val group: String,
    val streams: List<LiveStream>,
)

data class LiveGroup(
    val name: String,
    val channels: List<LiveChannel>,
)

object LiveParser {
    val DEFAULT_FALLBACK_SOURCES = listOf(
        TvBoxLiveSource("精选电视直播（国内加速）", "https://gh-proxy.org/https://raw.githubusercontent.com/Supprise0901/TVBox_live/main/live.txt"),
        TvBoxLiveSource("APTV 公开直播源", "https://gh-proxy.org/https://raw.githubusercontent.com/Kimentanm/aptv/master/m3u/iptv.m3u"),
        TvBoxLiveSource("IPTV 精选备用", "https://gh-proxy.org/https://raw.githubusercontent.com/fanmingming/live/main/tv/m3u/ipv6.m3u"),
    )

    private val groupTitleRegex = Regex("""group-title\s*=\s*"([^"]*)"""", RegexOption.IGNORE_CASE)
    private val tvgNameRegex = Regex("""tvg-name\s*=\s*"([^"]*)"""", RegexOption.IGNORE_CASE)

    fun fetch(http: OkHttpClient, source: TvBoxLiveSource): List<LiveGroup> {
        val url = TvBoxConfigLoader.toAsciiUrl(source.url)
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", source.ua.ifBlank { TvBoxConfigLoader.TVBOX_UA })
            .header("Accept", "*/*")
            .get()
            .build()
        val text = http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("获取直播源失败（HTTP ${resp.code}）")
            resp.body?.string().orEmpty()
        }
        val groups = parse(text, source.ua)
        if (groups.isEmpty()) throw IOException("该直播源暂无有效频道，请尝试切换其他直播源")
        return groups
    }

    fun parse(raw: String, defaultUa: String = ""): List<LiveGroup> {
        val text = raw.removePrefix("\uFEFF").trim()
        if (text.isEmpty()) return emptyList()
        return if (text.contains("#EXTM3U", ignoreCase = true) || text.contains("#EXTINF:", ignoreCase = true)) {
            parseM3u(text, defaultUa)
        } else {
            parseTxt(text, defaultUa)
        }
    }

    private fun parseM3u(text: String, defaultUa: String): List<LiveGroup> {
        val grouped = LinkedHashMap<String, LinkedHashMap<String, MutableList<LiveStream>>>()
        var currentName = ""
        var currentGroup = "默认频道"
        var pendingHeaders = LinkedHashMap<String, String>()

        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            when {
                line.startsWith("#EXTINF:", ignoreCase = true) -> {
                    currentGroup = groupTitleRegex.find(line)?.groupValues?.getOrNull(1)?.trim().orEmpty().ifEmpty { "默认频道" }
                    val afterComma = line.substringAfterLast(',', "").trim()
                    val tvgName = tvgNameRegex.find(line)?.groupValues?.getOrNull(1)?.trim().orEmpty()
                    currentName = afterComma.ifEmpty { tvgName }
                    pendingHeaders = LinkedHashMap()
                }
                line.startsWith("#EXTVLCOPT:", ignoreCase = true) -> {
                    val opt = line.substringAfter(':', "").trim()
                    when {
                        opt.startsWith("http-user-agent=", ignoreCase = true) ->
                            pendingHeaders["User-Agent"] = opt.substringAfter('=').trim()
                        opt.startsWith("http-referrer=", ignoreCase = true) ->
                            pendingHeaders["Referer"] = opt.substringAfter('=').trim()
                    }
                }
                line.startsWith("#") -> Unit
                line.startsWith("http://", true) || line.startsWith("https://", true) || line.startsWith("rtmp://", true) || line.startsWith("rtsp://", true) -> {
                    if (currentName.isNotEmpty()) {
                        val stream = parseStreamUrl(line, pendingHeaders, defaultUa)
                        if (stream != null) {
                            grouped.getOrPut(currentGroup) { LinkedHashMap() }
                                .getOrPut(currentName) { mutableListOf() }
                                .addDistinct(stream)
                        }
                    }
                    currentName = ""
                    pendingHeaders = LinkedHashMap()
                }
            }
        }
        return buildGroups(grouped)
    }

    private fun parseTxt(text: String, defaultUa: String): List<LiveGroup> {
        val grouped = LinkedHashMap<String, LinkedHashMap<String, MutableList<LiveStream>>>()
        var currentGroup = "默认频道"

        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("//")) continue
            val comma = line.indexOf(',')
            if (comma <= 0) continue
            val left = line.substring(0, comma).trim()
            val right = line.substring(comma + 1).trim()
            if (left.isEmpty() || right.isEmpty()) continue
            if (right.equals("#genre#", ignoreCase = true)) {
                currentGroup = left
                continue
            }
            for (candidate in right.split('#')) {
                val stream = parseStreamUrl(candidate.trim(), emptyMap(), defaultUa) ?: continue
                grouped.getOrPut(currentGroup) { LinkedHashMap() }
                    .getOrPut(left) { mutableListOf() }
                    .addDistinct(stream)
            }
        }
        return buildGroups(grouped)
    }

    private fun parseStreamUrl(raw: String, extraHeaders: Map<String, String>, defaultUa: String): LiveStream? {
        // 支持部分源中 "url$备注" 或 "url|User-Agent=xxx&Referer=yyy"
        val clean = raw.substringBefore('$').trim()
        val pipe = clean.indexOf('|')
        val url = (if (pipe > 0) clean.substring(0, pipe) else clean).trim()
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true) &&
            !url.startsWith("rtmp://", true) && !url.startsWith("rtsp://", true)
        ) return null
        val headers = LinkedHashMap<String, String>()
        if (defaultUa.isNotBlank()) headers["User-Agent"] = defaultUa
        headers.putAll(extraHeaders)
        if (pipe > 0 && pipe + 1 < clean.length) {
            clean.substring(pipe + 1).split('&').forEach { pair ->
                val eq = pair.indexOf('=')
                if (eq > 0) {
                    val k = pair.substring(0, eq).trim()
                    val v = pair.substring(eq + 1).trim()
                    if (k.isNotEmpty() && v.isNotEmpty()) headers[k] = v
                }
            }
        }
        return LiveStream(url, headers)
    }

    private fun MutableList<LiveStream>.addDistinct(stream: LiveStream) {
        if (none { it.url == stream.url }) add(stream)
    }

    private fun buildGroups(grouped: Map<String, Map<String, List<LiveStream>>>): List<LiveGroup> =
        grouped.entries.mapNotNull { (gName, chMap) ->
            val channels = chMap.entries.mapNotNull { (cName, streams) ->
                if (streams.isNotEmpty()) LiveChannel(cName, gName, streams) else null
            }
            if (channels.isNotEmpty()) LiveGroup(gName, channels) else null
        }
}

/** 进程内存共享当前已解析的直播频道表，供大厅和全屏 LivePlayerActivity 零序列化直传。 */
internal object LiveSessionHolder {
    @Volatile var sourceName: String = ""
    @Volatile var groups: List<LiveGroup> = emptyList()
}
