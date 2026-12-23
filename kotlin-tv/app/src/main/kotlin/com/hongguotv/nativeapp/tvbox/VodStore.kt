// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.tvbox

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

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
 * 独立于红果短剧的影视与直播配置、观看历史、收藏夹与搜索历史存储（SharedPreferences）。
 */
internal class VodStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("hongguotv_ext_vod_live", Context.MODE_PRIVATE)

    var tvBoxConfigUrl: String
        get() = prefs.getString("tvbox_config_url", TvBoxConfigLoader.DEFAULT_CONFIG_URL)
            ?.trim().orEmpty().ifEmpty { TvBoxConfigLoader.DEFAULT_CONFIG_URL }
        set(value) {
            prefs.edit().putString("tvbox_config_url", value.trim().ifEmpty { TvBoxConfigLoader.DEFAULT_CONFIG_URL }).apply()
        }

    var customLiveUrl: String
        get() = prefs.getString("custom_live_url", "").orEmpty().trim()
        set(value) {
            prefs.edit().putString("custom_live_url", value.trim()).apply()
        }

    var selectedSiteKey: String
        get() = prefs.getString("selected_site_key", "").orEmpty()
        set(value) {
            prefs.edit().putString("selected_site_key", value).apply()
        }

    var selectedLiveSourceUrl: String
        get() = prefs.getString("selected_live_source_url", "").orEmpty()
        set(value) {
            prefs.edit().putString("selected_live_source_url", value).apply()
        }

    var lastLiveGroup: String
        get() = prefs.getString("last_live_group", "").orEmpty()
        set(value) {
            prefs.edit().putString("last_live_group", value).apply()
        }

    var lastLiveChannel: String
        get() = prefs.getString("last_live_channel", "").orEmpty()
        set(value) {
            prefs.edit().putString("last_live_channel", value).apply()
        }

    var showVodNav: Boolean
        get() = prefs.getBoolean("show_vod_nav", true)
        set(value) {
            prefs.edit().putBoolean("show_vod_nav", value).apply()
        }

    var showLiveNav: Boolean
        get() = prefs.getBoolean("show_live_nav", true)
        set(value) {
            prefs.edit().putBoolean("show_live_nav", value).apply()
        }

    /** 0=默认（短剧优先），1=影视/直播置顶，2=直播/影视置顶 */
    var navOrderPreset: Int
        get() = prefs.getInt("nav_order_preset", 0).coerceIn(0, 2)
        set(value) {
            prefs.edit().putInt("nav_order_preset", value.coerceIn(0, 2)).apply()
        }

    fun topNavTabs(): List<Int> = when (navOrderPreset) {
        1 -> listOf(10, 11)
        2 -> listOf(11, 10)
        else -> emptyList()
    }

    /** -1=跟随默认启动页，10=打开直进影视，11=打开直进直播 */
    var customStartupTab: Int
        get() = prefs.getInt("custom_startup_tab", -1)
        set(value) {
            prefs.edit().putInt("custom_startup_tab", value).apply()
        }

    // ==================== 观看历史 ====================

    fun loadHistory(): List<VodHistoryEntry> {
        val raw = prefs.getString("vod_history", "[]").orEmpty()
        val arr = runCatching { JSONArray(raw) }.getOrDefault(JSONArray())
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
        val list = loadHistory()
            .filterNot { it.siteKey == entry.siteKey && it.vodId == entry.vodId }
            .toMutableList()
        list.add(0, entry)
        val trimmed = list.take(100)
        val arr = JSONArray()
        trimmed.forEach { e ->
            arr.put(
                JSONObject()
                    .put("siteKey", e.siteKey)
                    .put("siteName", e.siteName)
                    .put("vodId", e.vodId)
                    .put("title", e.title)
                    .put("cover", e.cover)
                    .put("routeFlag", e.routeFlag)
                    .put("episodeName", e.episodeName)
                    .put("episodeIndex", e.episodeIndex)
                    .put("positionMs", e.positionMs)
                    .put("durationMs", e.durationMs)
                    .put("updatedAt", e.updatedAt)
            )
        }
        prefs.edit().putString("vod_history", arr.toString()).apply()
    }

    fun clearHistory() {
        prefs.edit().remove("vod_history").apply()
    }

    fun historyFor(siteKey: String, vodId: String): VodHistoryEntry? =
        loadHistory().firstOrNull { it.siteKey == siteKey && it.vodId == vodId }

    // ==================== 影视收藏夹 ====================

    fun loadFavorites(): List<VodFavoriteEntry> {
        val raw = prefs.getString("vod_favorites", "[]").orEmpty()
        val arr = runCatching { JSONArray(raw) }.getOrDefault(JSONArray())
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
        val existed = list.any { it.siteKey == entry.siteKey && it.vodId == entry.vodId }
        val updated = if (existed) {
            list.filterNot { it.siteKey == entry.siteKey && it.vodId == entry.vodId }
        } else {
            (listOf(entry) + list).take(60)
        }
        val arr = JSONArray()
        updated.forEach { f ->
            arr.put(
                JSONObject()
                    .put("siteKey", f.siteKey)
                    .put("siteName", f.siteName)
                    .put("vodId", f.vodId)
                    .put("title", f.title)
                    .put("cover", f.cover)
                    .put("remarks", f.remarks)
                    .put("savedAt", f.savedAt)
            )
        }
        prefs.edit().putString("vod_favorites", arr.toString()).apply()
        return !existed
    }

    // ==================== 搜索历史 ====================

    fun loadSearchHistory(): List<String> {
        val raw = prefs.getString("vod_search_history", "[]").orEmpty()
        val arr = runCatching { JSONArray(raw) }.getOrDefault(JSONArray())
        val out = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            val w = arr.optString(i).trim()
            if (w.isNotEmpty() && w !in out) out += w
        }
        return out
    }

    fun saveSearchHistory(keyword: String) {
        val clean = keyword.trim()
        if (clean.isEmpty()) return
        val updated = (listOf(clean) + loadSearchHistory().filterNot { it == clean }).take(20)
        val arr = JSONArray()
        updated.forEach { arr.put(it) }
        prefs.edit().putString("vod_search_history", arr.toString()).apply()
    }

    fun clearSearchHistory() {
        prefs.edit().remove("vod_search_history").apply()
    }

    // ==================== 按剧记住跳过片头 / 片尾 ====================

    fun skipConfigFor(siteKey: String, vodId: String): VodSkipConfig {
        if (siteKey.isBlank() || vodId.isBlank()) return VodSkipConfig()
        val raw = prefs.getString("vod_skip_configs", "{}").orEmpty()
        val root = runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
        val o = root.optJSONObject("$siteKey::$vodId") ?: return VodSkipConfig()
        return VodSkipConfig(
            introMs = o.optLong("introMs", 0L).coerceIn(0L, 10 * 60 * 1000L),
            outroMs = o.optLong("outroMs", 0L).coerceIn(0L, 10 * 60 * 1000L),
        )
    }

    fun saveSkipConfig(siteKey: String, vodId: String, config: VodSkipConfig) {
        if (siteKey.isBlank() || vodId.isBlank()) return
        val raw = prefs.getString("vod_skip_configs", "{}").orEmpty()
        val root = runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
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
            // 最多保留最近 120 部剧的片头片尾配置，避免存储膨胀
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
