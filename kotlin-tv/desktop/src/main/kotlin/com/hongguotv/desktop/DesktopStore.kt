// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.desktop

import com.hongguotv.core.AccountCredentials
import com.hongguotv.core.CloudProfile
import com.hongguotv.core.PlayerDeviceStore
import com.hongguotv.core.Series
import com.hongguotv.core.vod.MacCmsSite
import com.hongguotv.core.vod.VodFavoriteEntry
import com.hongguotv.core.vod.VodHistoryEntry
import com.hongguotv.core.vod.VodSkipConfig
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
    val startupTab: String = "HOME",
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
    private val vodHistoryFile get() = File(dir, "vod_history.json")
    private val vodFavoritesFile get() = File(dir, "vod_favorites.json")
    private val vodSkipFile get() = File(dir, "vod_skip_configs.json")
    private val vodCustomSitesFile get() = File(dir, "vod_custom_sites.json")
    private val mediaPrefsFile get() = File(dir, "vod_live_prefs.json")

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
                startupTab = o.optString("startupTab", "HOME").ifBlank { "HOME" },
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
                .put("startupTab", settings.startupTab)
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

    // ==================== 影视与直播持久化 ====================

    @Synchronized
    fun loadMediaPrefs(): JSONObject {
        if (!mediaPrefsFile.isFile) return JSONObject()
        return runCatching { JSONObject(mediaPrefsFile.readText(Charsets.UTF_8)) }.getOrDefault(JSONObject())
    }

    @Synchronized
    fun updateMediaPref(key: String, value: String) {
        val o = loadMediaPrefs()
        o.put(key, value)
        writeAtomic(mediaPrefsFile, o.toString(2))
    }

    @Synchronized
    fun loadCustomVodSites(): List<MacCmsSite> {
        if (!vodCustomSitesFile.isFile) return emptyList()
        return runCatching {
            val arr = JSONArray(vodCustomSitesFile.readText(Charsets.UTF_8))
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val api = o.optString("api").trim()
                if (api.isEmpty()) return@mapNotNull null
                MacCmsSite(
                    key = o.optString("key").ifBlank { "custom_$i" },
                    name = o.optString("name").ifBlank { "自定义站 ${i + 1}" },
                    api = api,
                    isCustom = true,
                    siteType = o.optInt("siteType", 1),
                    ext = o.optString("ext", ""),
                )
            }
        }.getOrDefault(emptyList())
    }

    @Synchronized
    fun saveCustomVodSites(sites: List<MacCmsSite>) {
        val arr = JSONArray()
        sites.forEach { s ->
            arr.put(
                JSONObject()
                    .put("key", s.key)
                    .put("name", s.name)
                    .put("api", s.api)
                    .put("siteType", s.siteType)
                    .put("ext", s.ext),
            )
        }
        writeAtomic(vodCustomSitesFile, arr.toString(2))
    }

    @Synchronized
    fun loadVodHistory(): List<VodHistoryEntry> {
        if (!vodHistoryFile.isFile) return emptyList()
        return runCatching {
            val arr = JSONArray(vodHistoryFile.readText(Charsets.UTF_8))
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val vodId = o.optString("vodId")
                val title = o.optString("title")
                if (vodId.isBlank() || title.isBlank()) return@mapNotNull null
                VodHistoryEntry(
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
            }.sortedByDescending { it.updatedAt }
        }.getOrDefault(emptyList())
    }

    @Synchronized
    fun saveVodHistory(entry: VodHistoryEntry) {
        val list = loadVodHistory().filterNot { it.siteKey == entry.siteKey && it.vodId == entry.vodId }.toMutableList()
        list.add(0, entry)
        val arr = JSONArray()
        list.take(100).forEach { e ->
            arr.put(
                JSONObject()
                    .put("siteKey", e.siteKey).put("siteName", e.siteName).put("vodId", e.vodId)
                    .put("title", e.title).put("cover", e.cover).put("routeFlag", e.routeFlag)
                    .put("episodeName", e.episodeName).put("episodeIndex", e.episodeIndex)
                    .put("positionMs", e.positionMs).put("durationMs", e.durationMs).put("updatedAt", e.updatedAt)
            )
        }
        writeAtomic(vodHistoryFile, arr.toString(2))
    }

    @Synchronized
    fun vodHistoryFor(siteKey: String, vodId: String): VodHistoryEntry? =
        loadVodHistory().firstOrNull { it.siteKey == siteKey && it.vodId == vodId }

    @Synchronized
    fun loadVodFavorites(): List<VodFavoriteEntry> {
        if (!vodFavoritesFile.isFile) return emptyList()
        return runCatching {
            val arr = JSONArray(vodFavoritesFile.readText(Charsets.UTF_8))
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val vodId = o.optString("vodId")
                val title = o.optString("title")
                if (vodId.isBlank() || title.isBlank()) return@mapNotNull null
                VodFavoriteEntry(
                    siteKey = o.optString("siteKey"),
                    siteName = o.optString("siteName"),
                    vodId = vodId,
                    title = title,
                    cover = o.optString("cover"),
                    remarks = o.optString("remarks"),
                    savedAt = o.optLong("savedAt", 0L),
                )
            }.sortedByDescending { it.savedAt }
        }.getOrDefault(emptyList())
    }

    @Synchronized
    fun toggleVodFavorite(entry: VodFavoriteEntry): Boolean {
        val list = loadVodFavorites()
        val exists = list.any { it.siteKey == entry.siteKey && it.vodId == entry.vodId }
        val updated = if (exists) list.filterNot { it.siteKey == entry.siteKey && it.vodId == entry.vodId } else (listOf(entry) + list).take(200)
        val arr = JSONArray()
        updated.forEach { e ->
            arr.put(
                JSONObject()
                    .put("siteKey", e.siteKey).put("siteName", e.siteName).put("vodId", e.vodId)
                    .put("title", e.title).put("cover", e.cover).put("remarks", e.remarks).put("savedAt", e.savedAt)
            )
        }
        writeAtomic(vodFavoritesFile, arr.toString(2))
        return !exists
    }

    @Synchronized
    fun isVodFavorite(siteKey: String, vodId: String): Boolean =
        loadVodFavorites().any { it.siteKey == siteKey && it.vodId == vodId }

    @Synchronized
    fun vodSkipConfigFor(siteKey: String, vodId: String): VodSkipConfig {
        if (siteKey.isBlank() || vodId.isBlank() || !vodSkipFile.isFile) return VodSkipConfig()
        val root = runCatching { JSONObject(vodSkipFile.readText(Charsets.UTF_8)) }.getOrDefault(JSONObject())
        val o = root.optJSONObject("$siteKey::$vodId") ?: return VodSkipConfig()
        return VodSkipConfig(
            introMs = o.optLong("introMs", 0L).coerceIn(0L, 10 * 60_000L),
            outroMs = o.optLong("outroMs", 0L).coerceIn(0L, 10 * 60_000L),
        )
    }

    @Synchronized
    fun saveVodSkipConfig(siteKey: String, vodId: String, config: VodSkipConfig) {
        if (siteKey.isBlank() || vodId.isBlank()) return
        val root = if (vodSkipFile.isFile) runCatching { JSONObject(vodSkipFile.readText(Charsets.UTF_8)) }.getOrDefault(JSONObject()) else JSONObject()
        val key = "$siteKey::$vodId"
        if (!config.hasAny) {
            root.remove(key)
        } else {
            root.put(
                key,
                JSONObject()
                    .put("introMs", config.introMs.coerceIn(0L, 10 * 60_000L))
                    .put("outroMs", config.outroMs.coerceIn(0L, 10 * 60_000L))
                    .put("at", System.currentTimeMillis()),
            )
        }
        writeAtomic(vodSkipFile, root.toString(2))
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
