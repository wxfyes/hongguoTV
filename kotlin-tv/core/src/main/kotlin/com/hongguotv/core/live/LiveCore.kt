// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core.live

import com.hongguotv.core.vod.VodUrlUtils
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

data class LiveSource(
    val name: String,
    val url: String,
    val ua: String = "",
)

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
 * 跨平台直播流测活缓存（有效期 15 分钟，带条数上限保护）：
 * - 拒绝 text/html / json 等假 200 报错页；
 * - 遇到 Master m3u8 递归穿透验证二级子流，遇到 Media m3u8 穿透验证首条 TS 切片真能吐出视频数据。
 */
object LiveHealthCache {
    private const val TTL_MS = 15 * 60 * 1000L
    private const val MAX_ENTRIES = 1200
    private val cache = ConcurrentHashMap<String, StreamProbeResult>()

    fun clear() = cache.clear()

    fun trimExpired() {
        val now = System.currentTimeMillis()
        val expiredKeys = cache.entries.filter { now - it.value.checkedAt > TTL_MS }.map { it.key }
        expiredKeys.forEach { cache.remove(it) }
        if (cache.size > MAX_ENTRIES) {
            val sorted = cache.entries.sortedBy { it.value.checkedAt }
            for (i in 0 until (cache.size - MAX_ENTRIES / 2)) {
                cache.remove(sorted[i].key)
            }
        }
    }

    fun get(url: String, now: Long = System.currentTimeMillis()): StreamProbeResult? {
        val entry = cache[url] ?: return null
        if (now - entry.checkedAt > TTL_MS) {
            cache.remove(url)
            return null
        }
        return entry
    }

    fun put(url: String, alive: Boolean, latencyMs: Long) {
        if (cache.size > MAX_ENTRIES) trimExpired()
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

    fun probeOne(client: OkHttpClient, stream: LiveStream): Boolean {
        get(stream.url)?.let { return it.status == StreamHealth.ALIVE }
        val start = System.currentTimeMillis()
        val ok = probeInternal(client, stream, depth = 0)
        put(stream.url, ok, System.currentTimeMillis() - start)
        return ok
    }

    private fun probeInternal(client: OkHttpClient, stream: LiveStream, depth: Int): Boolean {
        if (depth > 2) return false
        return runCatching {
            val req = Request.Builder()
                .url(stream.url)
                .header("User-Agent", stream.headers["User-Agent"] ?: stream.headers["user-agent"] ?: VodUrlUtils.TVBOX_UA)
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
                val finalUrl = resp.request.url.toString()
                val looksM3u8 = ct.contains("mpegurl") || finalUrl.contains(".m3u8", true) || stream.url.contains(".m3u8", true)
                val input = resp.body?.byteStream() ?: return@use false
                val maxRead = if (looksM3u8) 4096 else 512
                val buf = ByteArray(maxRead)
                var total = 0
                while (total < buf.size) {
                    val n = input.read(buf, total, buf.size - total)
                    if (n <= 0) break
                    total += n
                    if (!looksM3u8 && total >= 128) break
                }
                if (total <= 0) return@use false
                if (!isValidMediaPrefix(buf, total, ct, finalUrl)) return@use false

                val textHead = String(buf, 0, total, Charsets.ISO_8859_1).trimStart()
                if (textHead.startsWith("#EXTM3U", ignoreCase = true)) {
                    val nextEntry = extractFirstM3u8Entry(textHead, finalUrl) ?: return@use false
                    val nextStream = LiveStream(nextEntry, stream.headers)
                    return@use if (textHead.contains("#EXT-X-STREAM-INF", ignoreCase = true) || nextEntry.contains(".m3u8", true)) {
                        probeInternal(client, nextStream, depth + 1)
                    } else {
                        probeSegmentHead(client, nextStream)
                    }
                }
                true
            }
        }.getOrDefault(false)
    }

    private fun probeSegmentHead(client: OkHttpClient, segment: LiveStream): Boolean {
        return runCatching {
            val req = Request.Builder()
                .url(segment.url)
                .header("User-Agent", segment.headers["User-Agent"] ?: segment.headers["user-agent"] ?: VodUrlUtils.TVBOX_UA)
                .apply {
                    segment.headers.forEach { (k, v) -> if (!k.equals("User-Agent", true)) header(k, v) }
                }
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (resp.code !in 200..299) return@use false
                val ct = resp.header("Content-Type").orEmpty().lowercase()
                if (ct.contains("text/html") || ct.contains("application/json")) return@use false
                val buf = ByteArray(64)
                val n = resp.body?.byteStream()?.read(buf) ?: -1
                if (n <= 0) return@use false
                val s = String(buf, 0, n, Charsets.ISO_8859_1).trimStart().lowercase()
                !s.startsWith("<html") && !s.startsWith("<!doctype")
            }
        }.getOrDefault(false)
    }

    fun extractFirstM3u8Entry(m3u8Text: String, baseUrl: String): String? {
        for (rawLine in m3u8Text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            return runCatching {
                if (line.startsWith("http://", true) || line.startsWith("https://", true)) line
                else URI(baseUrl).resolve(line).toString()
            }.getOrNull()
        }
        return null
    }

    fun isValidMediaPrefix(buf: ByteArray, length: Int, contentType: String, url: String): Boolean {
        if (length <= 0) return false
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
        return length >= 32
    }
}

/**
 * 8 线并发极速竞速与后台批量预检引擎（供手机端与桌面端共用）。
 */
class LiveHealthChecker(baseHttp: OkHttpClient) {
    private val probeHttp = baseHttp.newBuilder()
        .connectTimeout(1200, TimeUnit.MILLISECONDS)
        .readTimeout(1500, TimeUnit.MILLISECONDS)
        .callTimeout(2100, TimeUnit.MILLISECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val racePool = Executors.newFixedThreadPool(8) { r ->
        Thread(r, "hongguo-live-race").apply { isDaemon = true }
    }
    private val bgPool = Executors.newFixedThreadPool(6) { r ->
        Thread(r, "hongguo-live-probe").apply { isDaemon = true }
    }
    private val raceGeneration = AtomicInteger(0)
    private val bgGeneration = AtomicInteger(0)
    private val closed = AtomicBoolean(false)

    fun raceBestStreamAsync(
        channel: LiveChannel,
        onResolved: (bestStream: LiveStream, orderedIndex: Int, verifiedAlive: Boolean) -> Unit,
    ) {
        val ordered = LiveHealthCache.orderedStreams(channel.streams)
        if (ordered.isEmpty() || closed.get()) return
        val first = ordered.first()
        if (LiveHealthCache.get(first.url)?.status == StreamHealth.ALIVE || ordered.size == 1) {
            onResolved(first, 0, LiveHealthCache.get(first.url)?.status == StreamHealth.ALIVE)
            return
        }

        val ticket = raceGeneration.incrementAndGet()
        val candidates = ordered.filter { LiveHealthCache.get(it.url)?.status != StreamHealth.DEAD }.take(8)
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
                    val nextUnknown = freshOrdered.firstOrNull { LiveHealthCache.get(it.url)?.status != StreamHealth.DEAD }
                    if (nextUnknown != null) {
                        val idx = freshOrdered.indexOfFirst { it.url == nextUnknown.url }.coerceAtLeast(0)
                        onResolved(nextUnknown, idx, false)
                    } else {
                        onResolved(freshOrdered.first(), 0, false)
                    }
                }
            }
        }
    }

    fun precheckChannels(
        channels: List<LiveChannel>,
        maxChannels: Int = 24,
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

    private const val ZWC_ALIVE_URL = "https://gh-proxy.org/https://raw.githubusercontent.com/zwc456baby/iptv_alive/master/live.txt"
    private const val VBSKYCN_IPV4_URL = "https://gh-proxy.org/https://raw.githubusercontent.com/vbskycn/iptv/master/tv/iptv4.txt"
    private const val JIANDAN_LITE_URL = "https://gh-proxy.org/https://raw.githubusercontent.com/jiandantv/IPTV2026/main/live_lite.txt"
    private const val GUOVIN_IPV4_URL = "https://gh-proxy.org/https://raw.githubusercontent.com/Guovin/iptv-api/gd/output/ipv4/result.txt"
    private const val ZBDS_DIRECT_URL = "https://live.zbds.top/tv/iptv4.txt"
    private const val IPTV_ORG_CN_URL = "https://gh-proxy.org/https://raw.githubusercontent.com/iptv-org/iptv/master/streams/cn.m3u"
    private const val FANMINGMING_IPV6_URL = "https://gh-proxy.org/https://raw.githubusercontent.com/fanmingming/live/main/tv/m3u/ipv6.m3u"

    val DEFAULT_SOURCES = listOf(
        LiveSource("全网智能大聚合（央卫齐全·竞速秒播）", AGGREGATE_SOURCE_URL),
        LiveSource("Zwc 官方直连超稳源（92%高活）", ZWC_ALIVE_URL),
        LiveSource("Vbskycn 国内 IPv4（全频道）", VBSKYCN_IPV4_URL),
        LiveSource("IPTV2026 精简多线 IPv4", JIANDAN_LITE_URL),
        LiveSource("Guovin 每日测活 IPv4", GUOVIN_IPV4_URL),
        LiveSource("Vbskycn 国内直连备用", ZBDS_DIRECT_URL),
        LiveSource("IPTV-Org 中国官方频道", IPTV_ORG_CN_URL),
        LiveSource("Fanmingming IPv6 高清源", FANMINGMING_IPV6_URL),
    )

    private val groupTitleRegex = Regex("""group-title\s*=\s*"([^"]*)"""", RegexOption.IGNORE_CASE)
    private val tvgNameRegex = Regex("""tvg-name\s*=\s*"([^"]*)"""", RegexOption.IGNORE_CASE)
    private val skipGroupKeywords = listOf("更新时间", "关于", "公告", "说明", "免责")
    private val privateHostRegex = Regex("""^https?://(10\.|127\.|192\.168\.|172\.(1[6-9]|2[0-9]|3[0-1])\.)""", RegexOption.IGNORE_CASE)

    private val cctvNames = mapOf(
        "CCTV1" to "CCTV-1 综合",
        "CCTV2" to "CCTV-2 财经",
        "CCTV3" to "CCTV-3 综艺",
        "CCTV4" to "CCTV-4 中文国际",
        "CCTV5" to "CCTV-5 体育",
        "CCTV5+" to "CCTV-5+ 体育赛事",
        "CCTV6" to "CCTV-6 电影",
        "CCTV7" to "CCTV-7 国防军事",
        "CCTV8" to "CCTV-8 电视剧",
        "CCTV9" to "CCTV-9 纪录",
        "CCTV10" to "CCTV-10 科教",
        "CCTV11" to "CCTV-11 戏曲",
        "CCTV12" to "CCTV-12 社会与法",
        "CCTV13" to "CCTV-13 新闻",
        "CCTV14" to "CCTV-14 少儿",
        "CCTV15" to "CCTV-15 音乐",
        "CCTV16" to "CCTV-16 奥林匹克",
        "CCTV17" to "CCTV-17 农业农村",
        "CCTV4K" to "CCTV-4K 超高清",
        "CCTV8K" to "CCTV-8K 超高清",
    )

    private val topWeishiOrder = listOf(
        "湖南卫视", "浙江卫视", "江苏卫视", "东方卫视", "北京卫视",
        "深圳卫视", "广东卫视", "山东卫视", "安徽卫视", "四川卫视",
        "天津卫视", "河南卫视", "湖北卫视", "辽宁卫视", "黑龙江卫视",
        "重庆卫视", "江西卫视", "东南卫视", "云南卫视", "贵州卫视",
        "广西卫视", "河北卫视", "山西卫视", "陕西卫视", "吉林卫视",
    )

    private val hkMacauKeywords = listOf("凤凰", "翡翠", "明珠", "澳视", "澳亚", "星空", "华娱", "香港", "澳门", "TVB", "Viu", "莲花")
    private val movieLoopKeywords = listOf("CHC", "NewTV", "iHOT", "轮播", "影院", "剧场", "电影", "少儿", "动漫", "求索", "纪实")

    fun fetch(http: OkHttpClient, source: LiveSource): List<LiveGroup> {
        if (source.url == AGGREGATE_SOURCE_URL) {
            return fetchAggregatedIpv4(http)
        }
        val fastHttp = http.newBuilder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .callTimeout(8, TimeUnit.SECONDS)
            .build()
        val url = VodUrlUtils.toAsciiUrl(source.url)
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", source.ua.ifBlank { VodUrlUtils.TVBOX_UA })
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

    private fun fetchAggregatedIpv4(http: OkHttpClient): List<LiveGroup> {
        val fastHttp = http.newBuilder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .callTimeout(4500, TimeUnit.MILLISECONDS)
            .build()
        val pool = Executors.newFixedThreadPool(5) { r ->
            Thread(r, "hongguo-live-fetch").apply { isDaemon = true }
        }
        try {
            val fZwc = pool.submit(Callable { runCatching { fetchSingleFast(fastHttp, ZWC_ALIVE_URL) }.getOrNull() })
            val fVbs = pool.submit(Callable { runCatching { fetchSingleFast(fastHttp, VBSKYCN_IPV4_URL) }.getOrNull() })
            val fJian = pool.submit(Callable { runCatching { fetchSingleFast(fastHttp, JIANDAN_LITE_URL) }.getOrNull() })
            val fGuo = pool.submit(Callable { runCatching { fetchSingleFast(fastHttp, GUOVIN_IPV4_URL) }.getOrNull() })
            val fOrg = pool.submit(Callable { runCatching { fetchSingleFast(fastHttp, IPTV_ORG_CN_URL) }.getOrNull() })

            val zwc = runCatching { fZwc.get(5, TimeUnit.SECONDS) }.getOrNull()
            val vbs = runCatching { fVbs.get(5, TimeUnit.SECONDS) }.getOrNull()
                ?: runCatching { fetchSingleFast(fastHttp, ZBDS_DIRECT_URL) }.getOrNull()
            val jian = runCatching { fJian.get(5, TimeUnit.SECONDS) }.getOrNull()
            val guo = runCatching { fGuo.get(5, TimeUnit.SECONDS) }.getOrNull()
            val org = runCatching { fOrg.get(5, TimeUnit.SECONDS) }.getOrNull()

            val allSources = listOfNotNull(zwc, vbs, jian, guo, org)
            if (allSources.isEmpty()) {
                throw IOException("国内聚合直播源拉取失败，请检查网络或切换单个直播源")
            }
            return mergeAllSourcesSmart(allSources)
        } finally {
            pool.shutdownNow()
        }
    }

    fun mergeAllSourcesSmart(sourceLists: List<List<LiveGroup>>): List<LiveGroup> {
        data class MergedBucket(
            val normKey: String,
            var displayName: String,
            var category: String,
            val streams: MutableList<LiveStream> = mutableListOf(),
        )

        val buckets = LinkedHashMap<String, MergedBucket>()
        for (srcGroups in sourceLists) {
            for (g in srcGroups) {
                for (ch in g.channels) {
                    val norm = normalizeChannelKey(ch.name)
                    if (norm.isEmpty()) continue
                    val category = classifyChannel(norm, ch.name, g.name)
                    val display = canonicalDisplayName(norm, ch.name)
                    val existing = buckets[norm]
                    if (existing == null) {
                        val b = MergedBucket(norm, display, category)
                        ch.streams.take(6).forEach { if (b.streams.size < 12) b.streams.addDistinct(it) }
                        if (b.streams.isNotEmpty()) buckets[norm] = b
                    } else {
                        if (existing.category == "其他频道" && category != "其他频道") {
                            existing.category = category
                        }
                        if (cctvNames.containsKey(norm)) {
                            existing.displayName = cctvNames[norm]!!
                        }
                        ch.streams.take(5).forEach { if (existing.streams.size < 12) existing.streams.addDistinct(it) }
                    }
                }
            }
        }

        val groupOrder = listOf("央视频道", "卫视频道", "港澳国际", "影视轮播", "地方频道", "其他频道")
        val byCat = LinkedHashMap<String, MutableList<MergedBucket>>()
        groupOrder.forEach { byCat[it] = mutableListOf() }
        buckets.values.forEach { b ->
            byCat.getOrPut(b.category) { mutableListOf() }.add(b)
        }

        val result = mutableListOf<LiveGroup>()
        for ((catName, list) in byCat) {
            if (list.isEmpty()) continue
            val sorted = when (catName) {
                "央视频道" -> list.sortedWith(compareBy<MergedBucket> { cctvSortRank(it.normKey) }.thenBy { it.displayName })
                "卫视频道" -> list.sortedWith(
                    compareBy<MergedBucket> { b ->
                        val idx = topWeishiOrder.indexOfFirst { b.displayName.contains(it) || b.normKey.contains(it) }
                        if (idx >= 0) idx else 999
                    }.thenByDescending { it.streams.size }.thenBy { it.displayName },
                )
                else -> list.sortedWith(compareByDescending<MergedBucket> { it.streams.size }.thenBy { it.displayName })
            }
            val channels = sorted.map { b ->
                LiveChannel(b.displayName, catName, sortStreamsPreferIpv4(b.streams))
            }
            result += LiveGroup(catName, channels)
        }
        return result
    }

    private fun classifyChannel(norm: String, rawName: String, origGroup: String): String {
        val up = rawName.uppercase()
        if (norm.startsWith("CCTV") || up.contains("CGTN") || origGroup.contains("央视")) return "央视频道"
        if (rawName.contains("卫视") || norm.contains("卫视")) return "卫视频道"
        if (hkMacauKeywords.any { rawName.contains(it, ignoreCase = true) } || origGroup.contains("港澳") || origGroup.contains("国际")) return "港澳国际"
        if (movieLoopKeywords.any { rawName.contains(it, ignoreCase = true) } || origGroup.contains("轮播") || origGroup.contains("影视") || origGroup.contains("电影")) return "影视轮播"
        if (origGroup.contains("地方") || origGroup.contains("省") || rawName.contains("新闻") || rawName.contains("都市") || rawName.contains("经济") || rawName.contains("公共")) return "地方频道"
        return "其他频道"
    }

    private fun canonicalDisplayName(norm: String, rawName: String): String =
        cctvNames[norm] ?: rawName.trim()

    private fun cctvSortRank(norm: String): Int {
        if (norm == "CCTV5+") return 55
        if (norm == "CCTV4K") return 400
        if (norm == "CCTV8K") return 401
        val m = Regex("^CCTV(\\d+)$").matchEntire(norm)
        if (m != null) return (m.groupValues[1].toIntOrNull() ?: 99) * 10
        return 900
    }

    private fun fetchSingleFast(http: OkHttpClient, url: String): List<LiveGroup> {
        val req = Request.Builder()
            .url(VodUrlUtils.toAsciiUrl(url))
            .header("User-Agent", VodUrlUtils.TVBOX_UA)
            .header("Accept", "*/*")
            .get()
            .build()
        val text = http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
            resp.body?.string().orEmpty()
        }
        return parse(text, "")
    }

    fun normalizeChannelKey(name: String): String {
        val up = name.uppercase()
            .replace("高清", "")
            .replace("超清", "")
            .replace("标清", "")
            .replace("HD", "")
            .replace("FHD", "")
            .replace(" ", "")
            .replace("-", "")
            .replace("_", "")
            .trim()
        val cctv5Plus = Regex("^CCTV0*5\\+.*$").matchEntire(up)
        if (cctv5Plus != null) return "CCTV5+"
        val cctv4k = Regex("^CCTV4K.*$").matchEntire(up)
        if (cctv4k != null) return "CCTV4K"
        val cctv8k = Regex("^CCTV8K.*$").matchEntire(up)
        if (cctv8k != null) return "CCTV8K"
        val cctvNum = Regex("^CCTV0*([1-9][0-9]?)(?:[^0-9+].*)?$").matchEntire(up)
        if (cctvNum != null) return "CCTV${cctvNum.groupValues[1]}"
        return up.replace("4K", "").replace("综合", "").trim()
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

    private fun sortStreamsPreferIpv4(streams: List<LiveStream>): List<LiveStream> {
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
                if (streams.isNotEmpty()) LiveChannel(cName, gName, sortStreamsPreferIpv4(streams)) else null
            }
            if (channels.isNotEmpty()) LiveGroup(gName, channels) else null
        }
}

data class LiveEpgProgram(
    val start: String,
    val end: String,
    val title: String,
) {
    val startMinutes: Int = parseMinutes(start)
    val endMinutes: Int = parseMinutes(end).let { if (it <= startMinutes && it >= 0) it + 24 * 60 else it }

    companion object {
        fun parseMinutes(hhmm: String): Int {
            val parts = hhmm.trim().split(':')
            if (parts.size < 2) return -1
            val h = parts[0].toIntOrNull() ?: return -1
            val m = parts[1].toIntOrNull() ?: return -1
            return h * 60 + m
        }
    }
}

data class LiveEpgNowNext(
    val current: LiveEpgProgram?,
    val next: LiveEpgProgram?,
) {
    fun formatShort(): String = when {
        current != null && next != null ->
            "正在播：${current.start} ${current.title}  |  下档：${next.start} ${next.title}"
        current != null ->
            "正在播：${current.start}-${current.end} ${current.title}"
        next != null ->
            "即将播：${next.start} ${next.title}"
        else -> ""
    }

    fun formatCompact(): String = when {
        current != null -> "${current.start} ${current.title}"
        next != null -> "预告 ${next.start} ${next.title}"
        else -> ""
    }
}

/**
 * 国内公益 EPG 节目预告服务（首选 51zmt 国内直连 DIYP 接口，约 195ms 秒回）。
 */
object LiveEpgService {
    private const val MAX_CACHE_ENTRIES = 80
    private val watermarkRegex = Regex("""\s*--.*$""")

    private data class CacheEntry(
        val date: String,
        val programs: List<LiveEpgProgram>,
        val fetchedAt: Long,
    )

    private val cache: MutableMap<String, CacheEntry> = Collections.synchronizedMap(
        object : LinkedHashMap<String, CacheEntry>(32, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry>?): Boolean =
                size > MAX_CACHE_ENTRIES
        },
    )
    private val inFlight = Collections.synchronizedSet(HashSet<String>())

    @Volatile private var epgHttp: OkHttpClient? = null
    private val pool = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "hongguo-live-epg").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY + 1
        }
    }

    fun trimMemory() {
        synchronized(cache) { cache.clear() }
    }

    private fun client(base: OkHttpClient): OkHttpClient {
        epgHttp?.let { return it }
        return base.newBuilder()
            .connectTimeout(2500, TimeUnit.MILLISECONDS)
            .readTimeout(3000, TimeUnit.MILLISECONDS)
            .callTimeout(4000, TimeUnit.MILLISECONDS)
            .build()
            .also { epgHttp = it }
    }

    fun peekNowNext(channelName: String): LiveEpgNowNext? {
        val key = epgQueryName(channelName)
        if (key.isEmpty()) return null
        val today = todayString()
        val entry = synchronized(cache) { cache[key] } ?: return null
        if (entry.date != today) return null
        return resolveNowNext(entry.programs)
    }

    fun fetchNowNextAsync(
        baseHttp: OkHttpClient,
        channelName: String,
        onResult: (LiveEpgNowNext?) -> Unit,
    ) {
        val key = epgQueryName(channelName)
        if (key.isEmpty()) {
            onResult(null)
            return
        }
        val today = todayString()
        synchronized(cache) { cache[key] }?.takeIf { it.date == today }?.let { cached ->
            onResult(resolveNowNext(cached.programs))
            return
        }
        val inflightKey = "$key@$today"
        if (!inFlight.add(inflightKey)) return
        pool.execute {
            try {
                val programs = fetchDayPrograms(client(baseHttp), key, today)
                synchronized(cache) {
                    cache[key] = CacheEntry(today, programs, System.currentTimeMillis())
                }
                onResult(resolveNowNext(programs))
            } catch (_: Throwable) {
                synchronized(cache) {
                    if (!cache.containsKey(key)) {
                        cache[key] = CacheEntry(today, emptyList(), System.currentTimeMillis())
                    }
                }
                onResult(null)
            } finally {
                inFlight.remove(inflightKey)
            }
        }
    }

    private fun fetchDayPrograms(http: OkHttpClient, queryName: String, date: String): List<LiveEpgProgram> {
        val encoded = URLEncoder.encode(queryName, "UTF-8")
        val urls = listOf(
            "http://epg.51zmt.top:8000/api/diyp/?ch=$encoded&date=$date",
            "https://epg.112114.xyz/epginfo?ch=$encoded&date=$date",
        )
        for (url in urls) {
            val parsed = runCatching {
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", VodUrlUtils.TVBOX_UA)
                    .get()
                    .build()
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use emptyList()
                    parseDiypJson(resp.body?.string().orEmpty())
                }
            }.getOrDefault(emptyList())
            if (parsed.isNotEmpty()) return parsed
        }
        return emptyList()
    }

    fun parseDiypJson(raw: String): List<LiveEpgProgram> {
        val clean = raw.trim()
        if (!clean.startsWith("{")) return emptyList()
        val obj = runCatching { JSONObject(clean) }.getOrNull() ?: return emptyList()
        val arr = obj.optJSONArray("epg_data") ?: return emptyList()
        val out = ArrayList<LiveEpgProgram>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val start = item.optString("start").trim()
            val end = item.optString("end").trim()
            val title = item.optString("title").trim().replace(watermarkRegex, "").trim()
            if (start.isNotEmpty() && title.isNotEmpty()) {
                out += LiveEpgProgram(start, end, title)
            }
        }
        return out
    }

    fun resolveNowNext(programs: List<LiveEpgProgram>, nowMinutes: Int = currentMinutesOfDay()): LiveEpgNowNext? {
        if (programs.isEmpty()) return null
        for (i in programs.indices) {
            val p = programs[i]
            if (p.startMinutes < 0) continue
            val endMin = if (p.endMinutes > p.startMinutes) p.endMinutes else p.startMinutes + 60
            if (nowMinutes in p.startMinutes until endMin) {
                return LiveEpgNowNext(current = p, next = programs.getOrNull(i + 1))
            }
        }
        val upcoming = programs.firstOrNull { it.startMinutes > nowMinutes }
        return if (upcoming != null) LiveEpgNowNext(current = null, next = upcoming) else null
    }

    fun epgQueryName(channelName: String): String {
        val norm = LiveParser.normalizeChannelKey(channelName)
        if (norm.startsWith("CCTV")) return norm
        return channelName
            .replace("高清", "")
            .replace("超清", "")
            .replace("HD", "", ignoreCase = true)
            .replace("4K", "", ignoreCase = true)
            .replace(" ", "")
            .trim()
    }

    private fun todayString(): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    private fun currentMinutesOfDay(): Int {
        val cal = Calendar.getInstance()
        return cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
    }
}
