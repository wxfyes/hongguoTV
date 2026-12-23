// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.mobile

import android.content.Context
import com.hongguotv.core.AccountCredentials
import com.hongguotv.core.CloudProfile
import com.hongguotv.core.PlayerDeviceStore
import com.hongguotv.core.Series
import org.json.JSONArray
import org.json.JSONObject

data class MobileHistoryItem(
    val series: Series,
    val episodeIndex: Int,
    val episodeId: String,
    val positionMs: Long,
    val durationMs: Long,
    val episodeCount: Int,
    val updatedAt: Long,
)

data class MobileSettings(
    val maxQuality: Int = 1080,
    val playbackRate: Float = 1.0f,
    val danmakuEnabled: Boolean = true,
    val autoNextEpisode: Boolean = true,
    val autoNextSeries: Boolean = true,
    val fillPortraitScreen: Boolean = true,
    val playbackRoute: String = "AUTO",
    val startupTab: String = "HOME",
)

class MobileStore(context: Context) {
    private val prefs = context.getSharedPreferences("hongguo_mobile_store", Context.MODE_PRIVATE)
    private val devicePrefs = context.getSharedPreferences("hongguo_mobile_device", Context.MODE_PRIVATE)

    /** 持久化播放设备身份，与上游 TV 版 PreferencesPlayerDeviceStore 一致，重启后复用设备减少风控。 */
    fun playerDeviceStore(): PlayerDeviceStore =
        object : PlayerDeviceStore {
            override fun load(): String? = devicePrefs.getString("player-device", null)

            override fun save(value: String?) {
                devicePrefs.edit().apply {
                    if (value.isNullOrBlank()) remove("player-device") else putString("player-device", value)
                }.apply()
            }
        }

    fun loadHistory(): List<MobileHistoryItem> {
        val raw = prefs.getString("history", null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val s = o.optJSONObject("series") ?: return@mapNotNull null
                MobileHistoryItem(
                    series = Series.fromJson(s),
                    episodeIndex = o.optInt("episodeIndex", 0),
                    episodeId = o.optString("episodeId", ""),
                    positionMs = o.optLong("positionMs", 0L),
                    durationMs = o.optLong("durationMs", 0L),
                    episodeCount = o.optInt("episodeCount", 0),
                    updatedAt = o.optLong("updatedAt", 0L),
                )
            }.sortedByDescending { it.updatedAt }
        }.getOrDefault(emptyList())
    }

    fun saveHistory(items: List<MobileHistoryItem>) {
        val arr = JSONArray()
        items.take(100).forEach { item ->
            arr.put(
                JSONObject()
                    .put("series", item.series.toJson())
                    .put("episodeIndex", item.episodeIndex)
                    .put("episodeId", item.episodeId)
                    .put("positionMs", item.positionMs)
                    .put("durationMs", item.durationMs)
                    .put("episodeCount", item.episodeCount)
                    .put("updatedAt", item.updatedAt)
            )
        }
        prefs.edit().putString("history", arr.toString()).apply()
    }

    fun loadFavorites(): List<Series> {
        val raw = prefs.getString("favorites", null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                arr.optJSONObject(i)?.let { Series.fromJson(it) }
            }
        }.getOrDefault(emptyList())
    }

    fun saveFavorites(items: List<Series>) {
        val arr = JSONArray()
        items.take(200).forEach { arr.put(it.toJson()) }
        prefs.edit().putString("favorites", arr.toString()).apply()
    }

    fun loadSearchHistory(): List<String> {
        val raw = prefs.getString("search_history", null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) }
        }.getOrDefault(emptyList())
    }

    fun saveSearchHistory(items: List<String>) {
        val arr = JSONArray()
        items.distinct().take(20).forEach { arr.put(it) }
        prefs.edit().putString("search_history", arr.toString()).apply()
    }

    fun loadAccount(): Pair<AccountCredentials, CloudProfile?>? {
        val raw = prefs.getString("account", null) ?: return null
        return runCatching {
            val o = JSONObject(raw)
            val creds = AccountCredentials.fromJson(o.getString("credentials"))
            val prof =
                o.optJSONObject("profile")?.let {
                    CloudProfile(it.optString("id"), it.optString("nickname"))
                }
            creds to prof
        }.getOrNull()
    }

    fun saveAccount(credentials: AccountCredentials?, profile: CloudProfile?) {
        if (credentials == null) {
            prefs.edit().remove("account").apply()
            return
        }
        val o = JSONObject().put("credentials", credentials.toJson())
        if (profile != null) {
            o.put("profile", JSONObject().put("id", profile.id).put("nickname", profile.nickname))
        }
        prefs.edit().putString("account", o.toString()).apply()
    }

    fun loadSettings(): MobileSettings {
        val raw = prefs.getString("settings", null) ?: return MobileSettings()
        return runCatching {
            val o = JSONObject(raw)
            MobileSettings(
                maxQuality = o.optInt("maxQuality", 1080),
                playbackRate = o.optDouble("playbackRate", 1.0).toFloat().coerceIn(0.5f, 3.0f),
                danmakuEnabled = o.optBoolean("danmakuEnabled", true),
                autoNextEpisode = o.optBoolean("autoNextEpisode", true),
                autoNextSeries = o.optBoolean("autoNextSeries", true),
                fillPortraitScreen = o.optBoolean("fillPortraitScreen", true),
                playbackRoute = o.optString("playbackRoute", "AUTO").ifBlank { "AUTO" },
                startupTab = o.optString("startupTab", "HOME").ifBlank { "HOME" },
            )
        }.getOrDefault(MobileSettings())
    }

    fun saveSettings(s: MobileSettings) {
        val o =
            JSONObject()
                .put("maxQuality", s.maxQuality)
                .put("playbackRate", s.playbackRate.toDouble())
                .put("danmakuEnabled", s.danmakuEnabled)
                .put("autoNextEpisode", s.autoNextEpisode)
                .put("autoNextSeries", s.autoNextSeries)
                .put("fillPortraitScreen", s.fillPortraitScreen)
                .put("playbackRoute", s.playbackRoute)
                .put("startupTab", s.startupTab)
        prefs.edit().putString("settings", o.toString()).apply()
    }

    fun loadFeedCursor(channelKey: String): String? =
        prefs.getString("feed_cursor_$channelKey", null)?.takeIf { it.isNotBlank() }

    fun saveFeedCursor(channelKey: String, snapshot: String) {
        prefs.edit().putString("feed_cursor_$channelKey", snapshot).apply()
    }

    fun clearFeedCursor(channelKey: String) {
        prefs.edit().remove("feed_cursor_$channelKey").apply()
    }
}
