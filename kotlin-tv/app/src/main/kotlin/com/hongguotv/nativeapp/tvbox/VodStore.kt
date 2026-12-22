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

/**
 * 独立于红果短剧的影视与直播配置存储（SharedPreferences）。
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
        val trimmed = list.take(40)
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

    fun historyFor(siteKey: String, vodId: String): VodHistoryEntry? =
        loadHistory().firstOrNull { it.siteKey == siteKey && it.vodId == vodId }
}
