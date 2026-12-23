// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.live

import com.hongguotv.nativeapp.tvbox.TvBoxConfigLoader
import com.hongguotv.nativeapp.tvbox.TvBoxLiveSource
import java.io.IOException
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
 * - 实测可用（HTTP 200/206 且有首包数据）的线路自动置顶并按延迟排序；
 * - 实测失效（404/403/拒绝/超时）的线路自动沉底，换台时直接优先挑活线秒播。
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

    /** 快速探测单条流（2.5 秒超时，只读首 32 字节即关闭，极低流量开销）。 */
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
                val buf = ByteArray(32)
                val n = resp.body?.byteStream()?.read(buf) ?: -1
                n > 0
            }
        }.getOrDefault(false)
        put(stream.url, ok, System.currentTimeMillis() - start)
        return ok
    }
}

/**
 * 轻量后台并发预检器（4 线程）：
 * 打开直播或切换分组时，自动在后台静默校验热门频道线路可用性，
 * 发现可用线路即置顶并通知界面刷新绿色「可播」标记。
 */
internal class LiveHealthChecker(baseHttp: OkHttpClient) {
    private val probeHttp = baseHttp.newBuilder()
        .connectTimeout(2500, TimeUnit.MILLISECONDS)
        .readTimeout(2500, TimeUnit.MILLISECONDS)
        .callTimeout(3500, TimeUnit.MILLISECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val pool = Executors.newFixedThreadPool(4) { r ->
        Thread(r, "hongguotv-live-probe").apply { isDaemon = true }
    }
    private val generation = AtomicInteger(0)
    private val closed = AtomicBoolean(false)

    /** 针对单个频道优先速查最快可用线路，命中第一条活线立即回调返回。 */
    fun findBestStreamAsync(channel: LiveChannel, onResolved: (Int) -> Unit) {
        if (closed.get() || channel.streams.size <= 1) {
            onResolved(0)
            return
        }
        // 若缓存已有可用线，直接秒返
        val ordered = LiveHealthCache.orderedStreams(channel.streams)
        if (LiveHealthCache.get(ordered.first().url)?.status == StreamHealth.ALIVE) {
            onResolved(channel.streams.indexOf(ordered.first()).coerceAtLeast(0))
            return
        }
        pool.execute {
            var bestIdx = 0
            for ((idx, stream) in channel.streams.take(5).withIndex()) {
                if (closed.get()) return@execute
                if (LiveHealthCache.probeOne(probeHttp, stream)) {
                    bestIdx = idx
                    break
                }
            }
            onResolved(bestIdx)
        }
    }

    /** 后台批量预检当前分组前 maxChannels 个频道（每个台测到首条活线即止，极省流量）。 */
    fun precheckChannels(
        channels: List<LiveChannel>,
        maxChannels: Int = 24,
        onProgress: (checked: Int, total: Int, aliveCount: Int) -> Unit,
    ) {
        if (closed.get()) return
        val ticket = generation.incrementAndGet()
        val targets = channels.take(maxChannels)
        if (targets.isEmpty()) return
        val done = AtomicInteger(0)
        val alive = AtomicInteger(0)

        targets.forEach { ch ->
            pool.execute {
                if (closed.get() || ticket != generation.get()) return@execute
                var foundAlive = false
                for (stream in ch.streams.take(4)) {
                    if (closed.get() || ticket != generation.get()) return@execute
                    if (LiveHealthCache.probeOne(probeHttp, stream)) {
                        foundAlive = true
                        break
                    }
                }
                if (foundAlive) alive.incrementAndGet()
                val finished = done.incrementAndGet()
                if (!closed.get() && ticket == generation.get()) {
                    onProgress(finished, targets.size, alive.get())
                }
            }
        }
    }

    fun cancelCurrent() {
        generation.incrementAndGet()
    }

    fun close() {
        if (closed.compareAndSet(false, true)) {
            generation.incrementAndGet()
            pool.shutdownNow()
        }
    }
}

object LiveParser {
    const val AGGREGATE_SOURCE_URL = "builtin://aggregate_ipv4"

    private const val ZBDS_IPV4_URL = "https://live.zbds.top/tv/iptv4.txt"
    private const val VBSKYCN_IPV4_URL = "https://gh-proxy.org/https://raw.githubusercontent.com/vbskycn/iptv/master/tv/iptv4.txt"
    private const val ZWC_ALIVE_URL = "https://gh-proxy.org/https://raw.githubusercontent.com/zwc456baby/iptv_alive/master/live.txt"
    private const val CCSH_LITE_URL = "https://gh-proxy.org/https://raw.githubusercontent.com/CCSH/IPTV/main/live_lite.txt"
    private const val GUOVIN_IPV4_URL = "https://gh-proxy.org/https://raw.githubusercontent.com/Guovin/iptv-api/gd/output/ipv4/result.txt"
    private const val IPTV_ORG_CN_URL = "https://gh-proxy.org/https://raw.githubusercontent.com/iptv-org/iptv/master/streams/cn.m3u"
    private const val FANMINGMING_IPV6_URL = "https://gh-proxy.org/https://raw.githubusercontent.com/fanmingming/live/main/tv/m3u/ipv6.m3u"

    val DEFAULT_PRIMARY_SOURCES = listOf(
        TvBoxLiveSource("精选多源聚合（自动测活推荐）", AGGREGATE_SOURCE_URL),
        TvBoxLiveSource("Vbskycn 国内直连 IPv4（325台）", ZBDS_IPV4_URL),
        TvBoxLiveSource("Vbskycn GitHub 加速 IPv4", VBSKYCN_IPV4_URL),
        TvBoxLiveSource("Zwc456baby 精选高活源", ZWC_ALIVE_URL),
        TvBoxLiveSource("CCSH 每日自动测速源", CCSH_LITE_URL),
        TvBoxLiveSource("Guovin 每日测活多线路 IPv4", GUOVIN_IPV4_URL),
        TvBoxLiveSource("IPTV-Org 中国官方频道", IPTV_ORG_CN_URL),
        TvBoxLiveSource("Fanmingming IPv6 高清源", FANMINGMING_IPV6_URL),
    )

    private val groupTitleRegex = Regex("""group-title\s*=\s*"([^"]*)"""", RegexOption.IGNORE_CASE)
    private val tvgNameRegex = Regex("""tvg-name\s*=\s*"([^"]*)"""", RegexOption.IGNORE_CASE)
    private val skipGroupKeywords = listOf("更新时间", "关于", "公告", "说明", "免责")

    fun fetch(http: OkHttpClient, source: TvBoxLiveSource): List<LiveGroup> {
        if (source.url == AGGREGATE_SOURCE_URL) {
            return fetchAggregatedIpv4(http)
        }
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

    /**
     * 聚合多条实测高可用 GitHub 每日测活国内 IPv4 源（Vbskycn + Zwc456baby + Guovin + CCSH）：
     * - 以 Vbskycn 325 台清晰分组为骨架（国内直连 zbds 与 gh-proxy 互备）；
     * - 自动把 Zwc456baby（100%高活）、Guovin、CCSH 中的同名台线路合并到对应频道，
     *   每台拥有 3~8 条热备线路，并配合后台测活引擎自动把最快活线排第 1 位！
     */
    private fun fetchAggregatedIpv4(http: OkHttpClient): List<LiveGroup> {
        val base = runCatching { fetch(http, TvBoxLiveSource("zbds", ZBDS_IPV4_URL)) }.getOrNull()
            ?: runCatching { fetch(http, TvBoxLiveSource("vbskycn", VBSKYCN_IPV4_URL)) }.getOrNull()
        val zwc = runCatching { fetch(http, TvBoxLiveSource("zwc", ZWC_ALIVE_URL)) }.getOrNull()
        val guovin = runCatching { fetch(http, TvBoxLiveSource("guovin", GUOVIN_IPV4_URL)) }.getOrNull()
        val ccsh = runCatching { fetch(http, TvBoxLiveSource("ccsh", CCSH_LITE_URL)) }.getOrNull()

        val primary = base ?: zwc ?: guovin ?: ccsh
            ?: throw IOException("国内聚合直播源拉取失败，请检查网络或尝试切换直播源")

        val extraByNorm = LinkedHashMap<String, MutableList<LiveStream>>()
        // 高活精简源 zwc 优先排在补充线路最前面
        for (srcGroups in listOfNotNull(zwc, guovin, ccsh)) {
            if (srcGroups === primary) continue
            for (g in srcGroups) {
                for (ch in g.channels) {
                    val norm = normalizeChannelKey(ch.name)
                    if (norm.isNotEmpty()) {
                        val bucket = extraByNorm.getOrPut(norm) { mutableListOf() }
                        // 每个副源每台最多补 3 条线路，防止单台膨胀到几十条拖慢切换
                        ch.streams.take(3).forEach { s -> bucket.addDistinct(s) }
                    }
                }
            }
        }

        return primary.map { g ->
            val merged = g.channels.map { ch ->
                val combined = mutableListOf<LiveStream>()
                // Zwc/主源活线优先，去重最多保留 8 条精选线路
                ch.streams.forEach { combined.addDistinct(it) }
                extraByNorm[normalizeChannelKey(ch.name)].orEmpty().forEach { s ->
                    if (combined.size < 8) combined.addDistinct(s)
                }
                ch.copy(streams = sortStreamsForAndroidTv(combined))
            }
            g.copy(channels = merged)
        }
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

/** 进程内存共享当前已解析的直播频道表与最新所看频道，供机顶盒小窗大厅与全屏无缝同步。 */
internal object LiveSessionHolder {
    @Volatile var sourceName: String = ""
    @Volatile var groups: List<LiveGroup> = emptyList()
    @Volatile var lastGroupIndex: Int = 0
    @Volatile var lastChannelIndex: Int = 0
    @Volatile var lastStreamIndex: Int = 0
}
