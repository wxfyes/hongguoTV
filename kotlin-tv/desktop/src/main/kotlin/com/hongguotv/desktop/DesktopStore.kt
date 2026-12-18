// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.desktop

import com.hongguotv.core.AccountCredentials
import com.hongguotv.core.CloudProfile
import com.hongguotv.core.PlayerDeviceStore
import com.hongguotv.core.Series
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

data class LocalHistoryItem(
    val series: Series,
    val episodeIndex: Int,
    val episodeId: String,
    val positionMs: Long,
    val durationMs: Long,
    val episodeCount: Int,
    val updatedAt: Long,
)

data class DesktopSettings(
    val maxQuality: Int = 1080,
    val playbackRate: Float = 1.0f,
    val danmakuEnabled: Boolean = true,
    val danmakuOpacity: Float = 0.85f,
    val autoNextEpisode: Boolean = true,
    val autoNextSeries: Boolean = true,
    val volume: Int = 100,
    val playbackRoute: String = "AUTO",
)

/** 桌面端本地轻量 JSON 持久化存储（~/.hongguotv-desktop/）。 */
class DesktopStore(
    private val dir: File = File(System.getProperty("user.home"), ".hongguotv-desktop"),
) {
    private val historyFile get() = File(dir, "history.json")
    private val favoritesFile get() = File(dir, "favorites.json")
    private val accountFile get() = File(dir, "account.json")
    private val settingsFile get() = File(dir, "settings.json")
    private val searchHistoryFile get() = File(dir, "search_history.json")
    private val deviceFile get() = File(dir, "player_device.json")

    /** 持久化播放设备身份，与上游 TV 版一致，重启后复用同一注册设备避免反复注册触发风控。 */
    fun playerDeviceStore(): PlayerDeviceStore =
        object : PlayerDeviceStore {
            override fun load(): String? =
                synchronized(this@DesktopStore) {
                    if (!deviceFile.isFile) null
                    else runCatching { deviceFile.readText(Charsets.UTF_8) }.getOrNull()
                }

            override fun save(value: String?) {
                synchronized(this@DesktopStore) {
                    if (value.isNullOrBlank()) {
                        deviceFile.delete()
                    } else {
                        writeAtomic(deviceFile, value)
                    }
                }
            }
        }

    init {
        dir.mkdirs()
    }

    @Synchronized
    fun loadHistory(): List<LocalHistoryItem> {
        if (!historyFile.isFile) return emptyList()
        return runCatching {
            val arr = JSONArray(historyFile.readText(Charsets.UTF_8))
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val s = o.optJSONObject("series") ?: return@mapNotNull null
                LocalHistoryItem(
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

    @Synchronized
    fun saveHistory(items: List<LocalHistoryItem>) {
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
        writeAtomic(historyFile, arr.toString(2))
    }

    @Synchronized
    fun loadFavorites(): List<Series> {
        if (!favoritesFile.isFile) return emptyList()
        return runCatching {
            val arr = JSONArray(favoritesFile.readText(Charsets.UTF_8))
            (0 until arr.length()).mapNotNull { i ->
                arr.optJSONObject(i)?.let { Series.fromJson(it) }
            }
        }.getOrDefault(emptyList())
    }

    @Synchronized
    fun saveFavorites(items: List<Series>) {
        val arr = JSONArray()
        items.take(200).forEach { arr.put(it.toJson()) }
        writeAtomic(favoritesFile, arr.toString(2))
    }

    @Synchronized
    fun loadAccount(): Pair<AccountCredentials, CloudProfile?>? {
        if (!accountFile.isFile) return null
        return runCatching {
            val o = JSONObject(accountFile.readText(Charsets.UTF_8))
            val creds = AccountCredentials.fromJson(o.getString("credentials"))
            val profile =
                o.optJSONObject("profile")?.let {
                    CloudProfile(it.optString("id"), it.optString("nickname"))
                }
            creds to profile
        }.getOrNull()
    }

    @Synchronized
    fun saveAccount(credentials: AccountCredentials?, profile: CloudProfile?) {
        if (credentials == null) {
            accountFile.delete()
            return
        }
        val o = JSONObject().put("credentials", credentials.toJson())
        if (profile != null) {
            o.put("profile", JSONObject().put("id", profile.id).put("nickname", profile.nickname))
        }
        writeAtomic(accountFile, o.toString(2))
    }

    @Synchronized
    fun loadSettings(): DesktopSettings {
        if (!settingsFile.isFile) return DesktopSettings()
        return runCatching {
            val o = JSONObject(settingsFile.readText(Charsets.UTF_8))
            DesktopSettings(
                maxQuality = o.optInt("maxQuality", 1080),
                playbackRate = o.optDouble("playbackRate", 1.0).toFloat().coerceIn(0.5f, 3.0f),
                danmakuEnabled = o.optBoolean("danmakuEnabled", true),
                danmakuOpacity = o.optDouble("danmakuOpacity", 0.85).toFloat().coerceIn(0.2f, 1.0f),
                autoNextEpisode = o.optBoolean("autoNextEpisode", true),
                autoNextSeries = o.optBoolean("autoNextSeries", true),
                volume = o.optInt("volume", 100).coerceIn(0, 150),
                playbackRoute = o.optString("playbackRoute", "AUTO").ifBlank { "AUTO" },
            )
        }.getOrDefault(DesktopSettings())
    }

    @Synchronized
    fun saveSettings(settings: DesktopSettings) {
        val o =
            JSONObject()
                .put("maxQuality", settings.maxQuality)
                .put("playbackRate", settings.playbackRate.toDouble())
                .put("danmakuEnabled", settings.danmakuEnabled)
                .put("danmakuOpacity", settings.danmakuOpacity.toDouble())
                .put("autoNextEpisode", settings.autoNextEpisode)
                .put("autoNextSeries", settings.autoNextSeries)
                .put("volume", settings.volume)
                .put("playbackRoute", settings.playbackRoute)
        writeAtomic(settingsFile, o.toString(2))
    }

    @Synchronized
    fun loadSearchHistory(): List<String> {
        if (!searchHistoryFile.isFile) return emptyList()
        return runCatching {
            val arr = JSONArray(searchHistoryFile.readText(Charsets.UTF_8))
            (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) }
        }.getOrDefault(emptyList())
    }

    @Synchronized
    fun saveSearchHistory(keywords: List<String>) {
        val arr = JSONArray()
        keywords.distinct().take(20).forEach { arr.put(it) }
        writeAtomic(searchHistoryFile, arr.toString())
    }

    @Synchronized
    fun loadFeedCursor(channelKey: String): String? {
        val file = File(dir, "feed_cursor_$channelKey.json")
        if (!file.isFile) return null
        return runCatching { file.readText(Charsets.UTF_8) }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    @Synchronized
    fun saveFeedCursor(channelKey: String, snapshot: String) {
        writeAtomic(File(dir, "feed_cursor_$channelKey.json"), snapshot)
    }

    @Synchronized
    fun clearFeedCursor(channelKey: String) {
        File(dir, "feed_cursor_$channelKey.json").delete()
    }

    private fun writeAtomic(target: File, content: String) {
        dir.mkdirs()
        val tmp = File(dir, target.name + ".tmp")
        tmp.writeText(content, Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            target.writeText(content, Charsets.UTF_8)
            tmp.delete()
        }
    }
}
