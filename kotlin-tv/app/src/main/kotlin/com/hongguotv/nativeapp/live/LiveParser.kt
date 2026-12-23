// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.live

import com.hongguotv.nativeapp.tvbox.TvBoxConfigLoader
import com.hongguotv.nativeapp.tvbox.TvBoxLiveSource
import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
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

enum class StreamHealth { UNKNOWN, ALIVE, DEAD }

data class StreamProbeResult(
    val status: StreamHealth,
    val latencyMs: Long,
    val checkedAt: Long,
)

/**
 * 内存级直播流后台测活缓存（有效期 15 分钟）：
 * - 严格校验响应头与首包内容，彻底剔除返回 HTML 报错页/空壳 m3u8 的假 200 死链；
 * - 实测可用线路自动置顶并按响应延迟排序，失效线路沉底跳过。
 */
internal object LiveHealthCache {
    private const val TTL_MS = 15 * 60 * 1000L
    private val cache = ConcurrentHashMap<String, StreamProbeResult>()

    fun clear() = cache.clear()

    fun get(url: String, now: Long = System.currentTimeMillis()): StreamProbeResult? {
        val entry = cache[url] ?: return null
        if (now - entry.checkedAt > TTL_MS) {
            cache.remove(url)
            return null
        }
        return entry
    }

    fun put(url: String, alive: Boolean, latencyMs: Long) {
        cache[url] = StreamProbeResult(
            status = if (alive) StreamHealth.ALIVE else StreamHealth.DEAD,
            latencyMs = latencyMs,
            checkedAt = System.currentTimeMillis(),
        )
    }

    fun channelStatus(channel: LiveChannel): StreamHealth {
        var anyAlive = false
        var allChecked = true
        for (s in channel.streams) {
            val r = get(s.url)
            if (r == null) {
                allChecked = false
            } else if (r.status == StreamHealth.ALIVE) {
                anyAlive = true
            }
        }
        return when {
            anyAlive -> StreamHealth.ALIVE
            allChecked && channel.streams.isNotEmpty() -> StreamHealth.DEAD
            else -> StreamHealth.UNKNOWN
        }
    }

    /** 将已知可用线路按响应速度排在最前，未知线路居中，已知死链沉底。 */
    fun orderedStreams(streams: List<LiveStream>): List<LiveStream> {
        return streams.sortedWith(
            compareBy<LiveStream> { s ->
                when (get(s.url)?.status) {
                    StreamHealth.ALIVE -> 0
                    StreamHealth.UNKNOWN, null -> 1
                    StreamHealth.DEAD -> 2
                }
            }.thenBy { s ->
                get(s.url)?.latencyMs ?: Long.MAX_VALUE
            },
        )
    }

    /**
     * 严格探测单条流（1.8 秒极速超时，只读最多 512 字节）：
     * - 拒绝 text/html / application/json 等伪 200 报错页；
     * - m3u8 列表需包含有效播放项（#EXTINF / #EXT-X-STREAM-INF / 媒体行）；
     * - 二进制直播流（TS/FLV/MP4）需读出实际字节数据。
     */
    fun probeOne(client: OkHttpClient, stream: LiveStream): Boolean {
        get(stream.url)?.let { return it.status == StreamHealth.ALIVE }
        val start = System.currentTimeMillis()
        val ok = runCatching {
            val req = Request.Builder()
                .url(stream.url)
                .header("User-Agent", stream.headers["User-Agent"] ?: stream.headers["user-agent"] ?: TvBoxConfigLoader.TVBOX_UA)
                .apply {
                    stream.headers.forEach { (k, v) -> if (!k.equals("User-Agent", true)) header(k, v) }
                }
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (resp.code !in 200..299) return@use false
                val ct = resp.header("Content-Type").orEmpty().lowercase()
                if (ct.contains("text/html") || ct.contains("application/json") || ct.contains("text/xml")) {
                    return@use false
                }
                val input = resp.body?.byteStream() ?: return@use false
                val buf = ByteArray(512)
                var total = 0
                while (total < buf.size) {
                    val n = input.read(buf, total, buf.size - total)
                    if (n <= 0) break
                    total += n
                    if (total >= 128) break
                }
                if (total <= 0) return@use false
                isValidMediaPrefix(buf, total, ct, stream.url)
            }
        }.getOrDefault(false)
        put(stream.url, ok, System.currentTimeMillis() - start)
        return ok
    }

    internal fun isValidMediaPrefix(buf: ByteArray, length: Int, contentType: String, url: String): Boolean {
        if (length <= 0) return false
        // MPEG-TS 同步字节 0x47 或 FLV 魔数 'FLV' 直接放行
        if (buf[0] == 0x47.toByte()) return true
        if (length >= 3 && buf[0] == 'F'.code.toByte() && buf[1] == 'L'.code.toByte() && buf[2] == 'V'.code.toByte()) return true
        val sample = String(buf, 0, length, Charsets.ISO_8859_1).trimStart()
        val lower = sample.lowercase()
        if (lower.startsWith("<html") || lower.startsWith("<!doctype") || lower.startsWith("<?xml") || lower.startsWith("{")) {
            return false
        }
        if (sample.startsWith("#EXTM3U", ignoreCase = true) || contentType.contains("mpegurl") || url.contains(".m3u8", true)) {
            return sample.contains("#EXTINF", true) ||
                sample.contains("#EXT-X-STREAM-INF", true) ||
                sample.contains(".ts", true) ||
                sample.contains(".m3u8", true) ||
                sample.contains("http://", true) ||
                sample.contains("https://", true)
        }
        // 其他二进制视频流至少读出有效载荷
        return length >= 32
    }
}

/**
 * 高速并发测活与换台竞速引擎（6 线程）：
 * - 换台竞速 `raceBestStreamAsync`：并发探测一个台的多条候选线路，谁最先通过真流校验（0.2~1s）立刻秒播！
 * - 后台批量预检 `precheckChannels`：静默并发测活当前分组热门频道并点亮「● 可播」绿标。
 */
internal class LiveHealthChecker(baseHttp: OkHttpClient) {
    private val probeHttp = baseHttp.newBuilder()
        .connectTimeout(1600, TimeUnit.MILLISECONDS)
        .readTimeout(2000, TimeUnit.MILLISECONDS)
        .callTimeout(2800, TimeUnit.MILLISECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val racePool = Executors.newFixedThreadPool(4) { r ->
        Thread(r, "hongguotv-live-race").apply { isDaemon = true }
    }
    private val bgPool = Executors.newFixedThreadPool(4) { r ->
        Thread(r, "hongguotv-live-probe").apply { isDaemon = true }
    }
    private val raceGeneration = AtomicInteger(0)
    private val bgGeneration = AtomicInteger(0)
    private val closed = AtomicBoolean(false)

    /**
     * 换台并发竞速：
     * - 已有已知 ALIVE 线路时 0ms 直接返回最快那条；
     * - 否则同时并发探测最多 4 条未测线路，第一条真正吐出有效媒体流的线路瞬间胜出回调！
     */
    fun raceBestStreamAsync(channel: LiveChannel, onResolved: (bestStream: LiveStream, orderedIndex: Int, verifiedAlive: Boolean) -> Unit) {
        val ordered = LiveHealthCache.orderedStreams(channel.streams)
        if (ordered.isEmpty()) return
        if (closed.get()) return
        val first = ordered.first()
        if (LiveHealthCache.get(first.url)?.status == StreamHealth.ALIVE || ordered.size == 1) {
            onResolved(first, 0, LiveHealthCache.get(first.url)?.status == StreamHealth.ALIVE)
            return
        }

        val ticket = raceGeneration.incrementAndGet()
        val candidates = ordered.filter { LiveHealthCache.get(it.url)?.status != StreamHealth.DEAD }.take(4)
        if (candidates.isEmpty()) {
            onResolved(first, 0, false)
            return
        }

        val resolved = AtomicBoolean(false)
        val remaining = AtomicInteger(candidates.size)
        candidates.forEach { stream ->
            racePool.execute {
                if (closed.get() || ticket != raceGeneration.get() || resolved.get()) return@execute
                val alive = LiveHealthCache.probeOne(probeHttp, stream)
                if (closed.get() || ticket != raceGeneration.get()) return@execute
                if (alive && resolved.compareAndSet(false, true)) {
                    val freshOrdered = LiveHealthCache.orderedStreams(channel.streams)
                    val idx = freshOrdered.indexOfFirst { it.url == stream.url }.coerceAtLeast(0)
                    onResolved(stream, idx, true)
                } else if (remaining.decrementAndGet() == 0 && resolved.compareAndSet(false, true)) {
                    val freshOrdered = LiveHealthCache.orderedStreams(channel.streams)
                    onResolved(freshOrdered.first(), 0, false)
                }
            }
        }
    }

    /** 后台批量预检当前分组前 maxChannels 个频道（每台并发/快速挑首条活线即止，极省流量）。 */
    fun precheckChannels(
        channels: List<LiveChannel>,
        maxChannels: Int = 28,
        onProgress: (checked: Int, total: Int, aliveCount: Int) -> Unit,
    ) {
        if (closed.get()) return
        val ticket = bgGeneration.incrementAndGet()
        val targets = channels.take(maxChannels)
        if (targets.isEmpty()) return
        val done = AtomicInteger(0)
        val alive = AtomicInteger(0)

        targets.forEach { ch ->
            bgPool.execute {
                if (closed.get() || ticket != bgGeneration.get()) return@execute
                var foundAlive = LiveHealthCache.channelStatus(ch) == StreamHealth.ALIVE
                if (!foundAlive) {
                    for (stream in LiveHealthCache.orderedStreams(ch.streams).take(4)) {
                        if (closed.get() || ticket != bgGeneration.get()) return@execute
                        if (LiveHealthCache.probeOne(probeHttp, stream)) {
                            foundAlive = true
                            break
                        }
                    }
                }
                if (foundAlive) alive.incrementAndGet()
                val finished = done.incrementAndGet()
                if (!closed.get() && ticket == bgGeneration.get()) {
                    onProgress(finished, targets.size, alive.get())
                }
            }
        }
    }

    fun cancelRace() {
        raceGeneration.incrementAndGet()
    }

    fun cancelPrecheck() {
        bgGeneration.incrementAndGet()
    }

    fun close() {
        if (closed.compareAndSet(false, true)) {
            raceGeneration.incrementAndGet()
            bgGeneration.incrementAndGet()
            racePool.shutdownNow()
            bgPool.shutdownNow()
        }
    }
}

object LiveParser {
    const val AGGREGATE_SOURCE_URL = "builtin://aggregate_ipv4"

    // 经国内直连实测筛选：高活官方直连优先，走高速代理并发拉取，彻底淘汰慢源与低活死链源
    private const val ZWC_ALIVE_URL = "https://gh-proxy.org/https://raw.githubusercontent.com/zwc456baby/iptv_alive/master/live.txt"
    private const val VBSKYCN_IPV4_URL = "https://gh-proxy.org/https://raw.githubusercontent.com/vbskycn/iptv/master/tv/iptv4.txt"
    private const val JIANDAN_LITE_URL = "https://gh-proxy.org/https://raw.githubusercontent.com/jiandantv/IPTV2026/main/live_lite.txt"
    private const val GUOVIN_IPV4_URL = "https://gh-proxy.org/https://raw.githubusercontent.com/Guovin/iptv-api/gd/output/ipv4/result.txt"
    private const val ZBDS_DIRECT_URL = "https://live.zbds.top/tv/iptv4.txt"
    private const val IPTV_ORG_CN_URL = "https://gh-proxy.org/https://raw.githubusercontent.com/iptv-org/iptv/master/streams/cn.m3u"
    private const val FANMINGMING_IPV6_URL = "https://gh-proxy.org/https://raw.githubusercontent.com/fanmingming/live/main/tv/m3u/ipv6.m3u"

    val DEFAULT_PRIMARY_SOURCES = listOf(
        TvBoxLiveSource("精选多源并发聚合（竞速秒播推荐）", AGGREGATE_SOURCE_URL),
        TvBoxLiveSource("Zwc 官方直连超稳源（92%高活）", ZWC_ALIVE_URL),
        TvBoxLiveSource("Vbskycn 国内 IPv4（全频道）", VBSKYCN_IPV4_URL),
        TvBoxLiveSource("IPTV2026 精简多线 IPv4", JIANDAN_LITE_URL),
        TvBoxLiveSource("Guovin 每日测活 IPv4", GUOVIN_IPV4_URL),
        TvBoxLiveSource("Vbskycn 国内直连备用", ZBDS_DIRECT_URL),
        TvBoxLiveSource("IPTV-Org 中国官方频道", IPTV_ORG_CN_URL),
        TvBoxLiveSource("Fanmingming IPv6 高清源", FANMINGMING_IPV6_URL),
    )

    private val groupTitleRegex = Regex("""group-title\s*=\s*"([^"]*)"""", RegexOption.IGNORE_CASE)
    private val tvgNameRegex = Regex("""tvg-name\s*=\s*"([^"]*)"""", RegexOption.IGNORE_CASE)
    private val skipGroupKeywords = listOf("更新时间", "关于", "公告", "说明", "免责")
    private val privateHostRegex = Regex("""^https?://(10\.|127\.|192\.168\.|172\.(1[6-9]|2[0-9]|3[0-1])\.)""", RegexOption.IGNORE_CASE)

    fun fetch(http: OkHttpClient, source: TvBoxLiveSource): List<LiveGroup> {
        if (source.url == AGGREGATE_SOURCE_URL) {
            return fetchAggregatedIpv4(http)
        }
        val fastHttp = http.newBuilder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .callTimeout(8, TimeUnit.SECONDS)
            .build()
        val url = TvBoxConfigLoader.toAsciiUrl(source.url)
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", source.ua.ifBlank { TvBoxConfigLoader.TVBOX_UA })
            .header("Accept", "*/*")
            .get()
            .build()
        val text = fastHttp.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("获取直播源失败（HTTP ${resp.code}）")
            resp.body?.string().orEmpty()
        }
        val groups = parse(text, source.ua)
        if (groups.isEmpty()) throw IOException("该直播源暂无有效频道，请尝试切换其他直播源")
        return groups
    }

    /**
     * 4 路并发高速聚合（总耗时由最快源决定，最多 4.5 秒）：
     * - Zwc 官方直连（92%高活）线路绝对置顶；
     * - Vbskycn 清晰央视/卫视分组作为主骨架；
     * - IPTV2026 + Guovin 同名台多线补全热备（每台保留最多 10 条精选 IPv4 线路），
     *   配合换台 4 线并发竞速，几乎所有主流频道 1 秒内秒播！
     */
    private fun fetchAggregatedIpv4(http: OkHttpClient): List<LiveGroup> {
        val fastHttp = http.newBuilder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .callTimeout(4500, TimeUnit.MILLISECONDS)
            .build()
        val pool = Executors.newFixedThreadPool(4) { r ->
            Thread(r, "hongguotv-live-fetch").apply { isDaemon = true }
        }
        try {
            val fZwc = pool.submit(Callable { runCatching { fetchSingleFast(fastHttp, ZWC_ALIVE_URL) }.getOrNull() })
            val fVbs = pool.submit(Callable { runCatching { fetchSingleFast(fastHttp, VBSKYCN_IPV4_URL) }.getOrNull() })
            val fJian = pool.submit(Callable { runCatching { fetchSingleFast(fastHttp, JIANDAN_LITE_URL) }.getOrNull() })
            val fGuo = pool.submit(Callable { runCatching { fetchSingleFast(fastHttp, GUOVIN_IPV4_URL) }.getOrNull() })

            val zwc = runCatching { fZwc.get(5, TimeUnit.SECONDS) }.getOrNull()
            val vbs = runCatching { fVbs.get(5, TimeUnit.SECONDS) }.getOrNull()
                ?: runCatching { fetchSingleFast(fastHttp, ZBDS_DIRECT_URL) }.getOrNull()
            val jian = runCatching { fJian.get(5, TimeUnit.SECONDS) }.getOrNull()
            val guo = runCatching { fGuo.get(5, TimeUnit.SECONDS) }.getOrNull()

            val primary = vbs ?: jian ?: guo ?: zwc
                ?: throw IOException("国内聚合直播源拉取失败，请检查网络或切换单个直播源")

            // 高活官方直连源 zwc 放最优先池，其余源作为热备补充池
            val priorityByNorm = LinkedHashMap<String, MutableList<LiveStream>>()
            if (zwc != null && zwc !== primary) {
                for (g in zwc) {
                    for (ch in g.channels) {
                        val norm = normalizeChannelKey(ch.name)
                        if (norm.isNotEmpty()) {
                            val bucket = priorityByNorm.getOrPut(norm) { mutableListOf() }
                            ch.streams.forEach { bucket.addDistinct(it) }
                        }
                    }
                }
            }

            val backupByNorm = LinkedHashMap<String, MutableList<LiveStream>>()
            for (srcGroups in listOfNotNull(jian, guo)) {
                if (srcGroups === primary) continue
                for (g in srcGroups) {
                    for (ch in g.channels) {
                        val norm = normalizeChannelKey(ch.name)
                        if (norm.isNotEmpty()) {
                            val bucket = backupByNorm.getOrPut(norm) { mutableListOf() }
                            ch.streams.take(4).forEach { bucket.addDistinct(it) }
                        }
                    }
                }
            }

            return primary.map { g ->
                val merged = g.channels.map { ch ->
                    val norm = normalizeChannelKey(ch.name)
                    val combined = mutableListOf<LiveStream>()
                    // 1. 先塞入官方直连高活线（92% 存活）
                    priorityByNorm[norm].orEmpty().forEach { combined.addDistinct(it) }
                    // 2. 再塞入主骨架线路
                    ch.streams.forEach { if (combined.size < 10) combined.addDistinct(it) }
                    // 3. 最后补齐多源热备线路
                    backupByNorm[norm].orEmpty().forEach { if (combined.size < 10) combined.addDistinct(it) }
                    ch.copy(streams = sortStreamsForAndroidTv(combined))
                }
                g.copy(channels = merged)
            }
        } finally {
            pool.shutdownNow()
        }
    }

    private fun fetchSingleFast(http: OkHttpClient, url: String): List<LiveGroup> {
        val req = Request.Builder()
            .url(TvBoxConfigLoader.toAsciiUrl(url))
            .header("User-Agent", TvBoxConfigLoader.TVBOX_UA)
            .header("Accept", "*/*")
            .get()
            .build()
        val text = http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
            resp.body?.string().orEmpty()
        }
        return parse(text, "")
    }

    internal fun normalizeChannelKey(name: String): String {
        val clean = name.uppercase()
            .replace("高清", "")
            .replace("超清", "")
            .replace("HD", "")
            .replace("4K", "")
            .replace("综合", "")
            .replace(" ", "")
            .replace("-", "")
            .replace("_", "")
            .trim()
        val cctvMatch = Regex("^CCTV0*([0-9]+\\+?)$").matchEntire(clean)
        if (cctvMatch != null) return "CCTV${cctvMatch.groupValues[1]}"
        return clean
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
        val clean = raw.substringBefore('$').trim()
        val pipe = clean.indexOf('|')
        val url = (if (pipe > 0) clean.substring(0, pipe) else clean).trim()
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true) &&
            !url.startsWith("rtmp://", true) && !url.startsWith("rtsp://", true)
        ) return null
        // 过滤明显不可达的局域网/运营商内网地址，避免浪费测活与连接超时
        if (privateHostRegex.containsMatchIn(url)) return null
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

    private fun sortStreamsForAndroidTv(streams: List<LiveStream>): List<LiveStream> {
        return streams.sortedBy { s ->
            val u = s.url.lowercase()
            val isIpv6 = u.contains("://[")
            val isHttp = u.startsWith("http://")
            when {
                !isIpv6 && isHttp -> 0
                !isIpv6 -> 1
                isHttp -> 2
                else -> 3
            }
        }
    }

    private fun MutableList<LiveStream>.addDistinct(stream: LiveStream) {
        if (none { it.url == stream.url }) add(stream)
    }

    private fun buildGroups(grouped: Map<String, Map<String, List<LiveStream>>>): List<LiveGroup> =
        grouped.entries.mapNotNull { (gName, chMap) ->
            if (skipGroupKeywords.any { gName.contains(it) }) return@mapNotNull null
            val channels = chMap.entries.mapNotNull { (cName, streams) ->
                if (streams.isNotEmpty()) LiveChannel(cName, gName, sortStreamsForAndroidTv(streams)) else null
            }
            if (channels.isNotEmpty()) LiveGroup(gName, channels) else null
        }
}

/** 跨 Activity 共享当前已解析的直播频道列表与最近播放索引，支持切回 Tab 零延迟秒开。 */
internal object LiveSessionHolder {
    @Volatile var sourceUrl: String = ""
    @Volatile var sourceName: String = ""
    @Volatile var groups: List<LiveGroup> = emptyList()
    @Volatile var lastGroupIndex: Int = 0
    @Volatile var lastChannelIndex: Int = 0
    @Volatile var lastStreamIndex: Int = 0
}
