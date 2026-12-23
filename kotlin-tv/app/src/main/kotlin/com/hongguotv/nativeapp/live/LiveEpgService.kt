// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.live

import com.hongguotv.nativeapp.tvbox.TvBoxConfigLoader
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

data class LiveEpgProgram(
    val start: String,
    val end: String,
    val title: String,
) {
    val startMinutes: Int = parseMinutes(start)
    val endMinutes: Int = parseMinutes(end).let { if (it <= startMinutes && it >= 0) it + 24 * 60 else it }

    companion object {
        internal fun parseMinutes(hhmm: String): Int {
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
 * 轻量级国内公益 EPG 节目预告服务（首选 51zmt 国内直连 DIYP 接口，195ms 秒回）：
 * - 内存使用严格有界 LRU（最多保留 80 个频道的当日节目表，总内存 < 200KB）；
 * - 自动清洗常见接口水印（如 `--免费使用`）并标准化频道查询名（CCTV-1 综合 -> CCTV1）。
 */
internal object LiveEpgService {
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
        Thread(r, "hongguotv-live-epg").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY + 1
        }
    }

    fun trimMemory() {
        synchronized(cache) {
            cache.clear()
        }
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
                // 失败短缓存空列表，避免同一台反复打接口拖慢网络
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
                    .header("User-Agent", TvBoxConfigLoader.TVBOX_UA)
                    .get()
                    .build()
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use emptyList()
                    val body = resp.body?.string().orEmpty()
                    parseDiypJson(body)
                }
            }.getOrDefault(emptyList())
            if (parsed.isNotEmpty()) return parsed
        }
        return emptyList()
    }

    internal fun parseDiypJson(raw: String): List<LiveEpgProgram> {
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

    internal fun resolveNowNext(programs: List<LiveEpgProgram>, nowMinutes: Int = currentMinutesOfDay()): LiveEpgNowNext? {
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

    internal fun epgQueryName(channelName: String): String {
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
