// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.mobile

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.annotation.OptIn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import coil.Coil
import coil.ImageLoader
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.hongguotv.core.AccountCredentials
import com.hongguotv.core.CloudAccountClient
import com.hongguotv.core.CloudFavorite
import com.hongguotv.core.CloudProfile
import com.hongguotv.core.CloudProgress
import com.hongguotv.core.CloudReservation
import com.hongguotv.core.ContentRepository
import com.hongguotv.core.ContentType
import com.hongguotv.core.Detail
import com.hongguotv.core.DiscoveryCursor
import com.hongguotv.core.DiscoveryGroup
import com.hongguotv.core.DiscoverySelection
import com.hongguotv.core.EmptyPlaybackResponseException
import com.hongguotv.core.PlaybackDeviceSession
import com.hongguotv.core.PlaybackRoutePreference
import com.hongguotv.core.PlaybackRouteTag
import com.hongguotv.core.PublicComments
import com.hongguotv.core.RankBoard
import com.hongguotv.core.RankSnapshot
import com.hongguotv.core.RelatedWork
import com.hongguotv.core.RemoteVideo
import com.hongguotv.core.Rendition
import com.hongguotv.core.Series
import com.hongguotv.core.StreamLadder
import com.hongguotv.core.TimedComments
import com.hongguotv.core.WebLogin
import java.io.Closeable
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

enum class MobileTab(val label: String) {
    HOME("推荐"),
    DISCOVER("分类"),
    RANK("排行"),
    SEARCH("搜索"),
    ACCOUNT("我的"),
}

data class MobileDanmaku(
    val id: String,
    val text: String,
    val timeMs: Long,
    val track: Int,
)

data class MobileComment(
    val id: String,
    val author: String,
    val content: String,
    val likes: Long,
)

@OptIn(UnstableApi::class)
class MobileViewModel(private val appContext: Context) : Closeable {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val store = MobileStore(appContext).also { s ->
        // 与上游 TV 版看齐：先挂载设备持久化，再初始化仓库，避免每次冷启动重新注册设备
        ContentRepository.deviceStore = s.playerDeviceStore()
    }
    val repo = ContentRepository(playbackSession = PlaybackDeviceSession.shared)
    val cloudClient = CloudAccountClient(repo.http)
    val timedComments = TimedComments(repo.http)
    val publicComments = PublicComments(repo.http)
    val updater = MobileUpdater(repo.http)

    val exoPlayer: ExoPlayer =
        ExoPlayer.Builder(appContext).build().apply {
            playWhenReady = true
        }

    // --- 导航状态 ---
    var currentTab by mutableStateOf(MobileTab.HOME)
    var activeDetail by mutableStateOf<Detail?>(null)
    var activeRelated by mutableStateOf<List<RelatedWork>>(emptyList())
    var detailLoading by mutableStateOf(false)
    var detailError by mutableStateOf<String?>(null)
    var isPlayerVisible by mutableStateOf(false)
    var isLandscapePlayer by mutableStateOf(false)
    var toastMessage by mutableStateOf<String?>(null)

    // --- 设置 ---
    var settings by mutableStateOf(
        store.loadSettings().also { applyPlaybackRoute(it.playbackRoute) }
    )
    var cacheSizeText by mutableStateOf("计算中…")
    var cacheClearing by mutableStateOf(false)

    // --- 推荐首页 ---
    var homeType by mutableStateOf(ContentType.SHORT)
    var homeItems by mutableStateOf<List<Series>>(emptyList())
    var homePage by mutableIntStateOf(1)
    var homeHasMore by mutableStateOf(true)
    var homeLoading by mutableStateOf(false)
    var homeError by mutableStateOf<String?>(null)

    // --- 全 8 维分类筛选 ---
    var discoverSelection by mutableStateOf(DiscoverySelection())
    var discoverGroups by mutableStateOf<List<DiscoveryGroup>>(emptyList())
    var discoverItems by mutableStateOf<List<Series>>(emptyList())
    var discoverNext by mutableStateOf<DiscoveryCursor?>(null)
    var discoverLoading by mutableStateOf(false)
    var discoverError by mutableStateOf<String?>(null)

    // --- 排行榜 ---
    var rankBoard by mutableStateOf(RankBoard.ALL)
    var rankTopic by mutableStateOf("")
    var rankSnapshots by mutableStateOf<Map<RankBoard, RankSnapshot>>(emptyMap())
    var rankLoading by mutableStateOf(false)
    var rankError by mutableStateOf<String?>(null)

    // --- 搜索 ---
    var searchQuery by mutableStateOf("")
    var searchType by mutableStateOf(ContentType.SHORT)
    var searchSuggestions by mutableStateOf<List<String>>(emptyList())
    var searchHistory by mutableStateOf(store.loadSearchHistory())
    var searchItems by mutableStateOf<List<Series>>(emptyList())
    var searchPage by mutableIntStateOf(1)
    var searchHasMore by mutableStateOf(false)
    var searchLoading by mutableStateOf(false)
    var searchError by mutableStateOf<String?>(null)
    var hasSearched by mutableStateOf(false)

    // --- 播放器状态 ---
    var playingDetail by mutableStateOf<Detail?>(null)
    var playingEpisodeIndex by mutableIntStateOf(0)
    var playingLadder by mutableStateOf<StreamLadder?>(null)
    var playingRendition by mutableStateOf<Rendition?>(null)
    var isPlaying by mutableStateOf(false)
    var isBuffering by mutableStateOf(false)
    var positionMs by mutableLongStateOf(0L)
    var durationMs by mutableLongStateOf(0L)
    var playerLoading by mutableStateOf(false)
    var playerStatusText by mutableStateOf("")
    var playerError by mutableStateOf<String?>(null)

    // --- 弹幕与评论 ---
    var danmakuItems by mutableStateOf<List<MobileDanmaku>>(emptyList())
    var episodeComments by mutableStateOf<List<MobileComment>>(emptyList())
    var seriesReviews by mutableStateOf<List<MobileComment>>(emptyList())
    var commentsLoading by mutableStateOf(false)
    var commentsRating by mutableDoubleStateOf(0.0)
    private var loadedDanmakuUntilMs = 0L
    private var danmakuLoading = false

    // --- 本地历史与收藏 ---
    var localHistory by mutableStateOf(store.loadHistory())
    var localFavorites by mutableStateOf(store.loadFavorites())

    // --- 云端账号 ---
    var credentials by mutableStateOf<AccountCredentials?>(null)
    var cloudProfile by mutableStateOf<CloudProfile?>(null)
    var cloudHistory by mutableStateOf<List<CloudProgress>>(emptyList())
    var cloudFavorites by mutableStateOf<List<CloudFavorite>>(emptyList())
    var cloudOnlineReservations by mutableStateOf<List<CloudReservation>>(emptyList())
    var cloudUpcomingReservations by mutableStateOf<List<CloudReservation>>(emptyList())
    var cloudLoading by mutableStateOf(false)
    var cloudError by mutableStateOf<String?>(null)

    // --- 登录弹窗 ---
    var showLoginDialog by mutableStateOf(false)
    var qrBitmap by mutableStateOf<Bitmap?>(null)
    var loginStatus by mutableStateOf("")
    var loginBusy by mutableStateOf(false)
    private var webLogin: WebLogin? = null
    private var qrPollJob: Job? = null

    // --- 更新状态 ---
    var updateInfo by mutableStateOf<MobileReleaseInfo?>(null)
    var updateStatus by mutableStateOf("当前版本 v${BuildConfig.VERSION_NAME}")
    var updateChecking by mutableStateOf(false)
    var updateDownloading by mutableStateOf(false)
    var updateProgress by mutableIntStateOf(0)

    private var currentRemoteVideo: RemoteVideo? = null
    private var playJob: Job? = null
    private var tickerJob: Job? = null
    private var suggestionJob: Job? = null
    private var toastJob: Job? = null
    private var lastCloudUploadMs = 0L

    private val playerListener =
        object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                isBuffering = playbackState == Player.STATE_BUFFERING
                if (playbackState == Player.STATE_READY) {
                    durationMs = exoPlayer.duration.coerceAtLeast(0L)
                } else if (playbackState == Player.STATE_ENDED) {
                    onPlaybackEnded()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                playerError = "播放失败：${error.errorCodeName}"
            }
        }

    init {
        configureBoundedImageCache()
        exoPlayer.addListener(playerListener)
        exoPlayer.playbackParameters = PlaybackParameters(settings.playbackRate)
        store.loadAccount()?.let { (creds, prof) ->
            credentials = creds
            cloudProfile = prof
            refreshCloudData()
        }
        loadHome(reset = true)
        startTicker()
        refreshCacheSize()
        checkMobileUpdate(silent = true)
    }

    /** 限制海报内存与磁盘缓存上限，长时间刷剧不占满内存不卡顿。 */
    private fun configureBoundedImageCache() {
        runCatching {
            val loader =
                ImageLoader.Builder(appContext)
                    .memoryCache {
                        MemoryCache.Builder(appContext).maxSizePercent(0.15).build()
                    }
                    .diskCache {
                        DiskCache.Builder()
                            .directory(File(appContext.cacheDir, "image_cache"))
                            .maxSizeBytes(40L * 1024L * 1024L)
                            .build()
                    }
                    .crossfade(false)
                    .build()
            Coil.setImageLoader(loader)
        }
    }

    fun refreshCacheSize() {
        scope.launch {
            val bytes = withContext(Dispatchers.IO) { computeCacheBytes() }
            cacheSizeText = formatBytes(bytes)
        }
    }

    fun clearAppCache() {
        if (cacheClearing) return
        cacheClearing = true
        scope.launch {
            val freed =
                withContext(Dispatchers.IO) {
                    val before = computeCacheBytes()
                    runCatching { Coil.imageLoader(appContext).memoryCache?.clear() }
                    runCatching { Coil.imageLoader(appContext).shutdown() }
                    deleteChildren(appContext.cacheDir)
                    appContext.externalCacheDir?.let { deleteChildren(it) }
                    configureBoundedImageCache()
                    val after = computeCacheBytes()
                    (before - after).coerceAtLeast(0L)
                }
            cacheClearing = false
            cacheSizeText = formatBytes(withContext(Dispatchers.IO) { computeCacheBytes() })
            showToast(if (freed > 0L) "已清理缓存，释放 ${formatBytes(freed)}" else "缓存已清空")
        }
    }

    private fun computeCacheBytes(): Long {
        fun dirSize(dir: File?): Long {
            if (dir == null || !dir.exists()) return 0L
            if (dir.isFile) return dir.length()
            return dir.listFiles()?.sumOf { dirSize(it) } ?: 0L
        }
        return dirSize(appContext.cacheDir) + dirSize(appContext.externalCacheDir)
    }

    private fun deleteChildren(dir: File) {
        if (!dir.exists() || !dir.isDirectory) return
        dir.listFiles()?.forEach { child ->
            runCatching { child.deleteRecursively() }
        }
    }

    private fun formatBytes(bytes: Long): String =
        when {
            bytes < 1024L -> "${bytes} B"
            bytes < 1024L * 1024L -> "%.1f KB".format(bytes / 1024.0)
            else -> "%.2f MB".format(bytes / (1024.0 * 1024.0))
        }

    fun showToast(msg: String) {
        toastJob?.cancel()
        toastMessage = msg
        toastJob =
            scope.launch {
                delay(2400)
                if (toastMessage == msg) toastMessage = null
            }
    }

    fun selectTab(tab: MobileTab) {
        currentTab = tab
        activeDetail = null
        when (tab) {
            MobileTab.HOME -> if (homeItems.isEmpty() && !homeLoading) loadHome(reset = true)
            MobileTab.DISCOVER -> if (discoverItems.isEmpty() && !discoverLoading) loadDiscover(reset = true)
            MobileTab.RANK -> if (rankSnapshots[rankBoard] == null && !rankLoading) loadRank(rankBoard)
            MobileTab.ACCOUNT -> if (credentials != null && cloudHistory.isEmpty() && !cloudLoading) refreshCloudData()
            MobileTab.SEARCH -> Unit
        }
    }

    fun openDiscoverGenre(genreId: String) {
        currentTab = MobileTab.DISCOVER
        activeDetail = null
        discoverSelection = DiscoverySelection().choose("genre", genreId)
        loadDiscover(reset = true)
    }

    // ==================== 首页 ====================

    fun switchHomeType(type: ContentType) {
        if (homeType == type && homeItems.isNotEmpty()) return
        homeType = type
        loadHome(reset = true)
    }

    fun loadHome(reset: Boolean = false) {
        if (homeLoading) return
        val nextPage = if (reset) 1 else homePage + 1
        homeLoading = true
        homeError = null
        val type = homeType
        scope.launch {
            val res = withContext(Dispatchers.IO) { runCatching { repo.home(nextPage, type) } }
            homeLoading = false
            res.onSuccess { page ->
                homePage = nextPage
                homeHasMore = page.hasMore
                homeItems = if (reset) page.items else (homeItems + page.items).distinctBy { it.id }
            }.onFailure { homeError = it.message ?: "加载推荐失败" }
        }
    }

    // ==================== 分类（全 8 维） ====================

    fun chooseDiscoverFilter(type: String, id: String) {
        discoverSelection = discoverSelection.choose(type, id)
        loadDiscover(reset = true)
    }

    fun resetDiscoverFilters() {
        discoverSelection = DiscoverySelection()
        loadDiscover(reset = true)
    }

    fun loadDiscover(reset: Boolean = false) {
        if (discoverLoading) return
        val cursor = if (reset) null else discoverNext
        if (!reset && cursor == null) return
        discoverLoading = true
        discoverError = null
        val sel = discoverSelection
        scope.launch {
            val res = withContext(Dispatchers.IO) { runCatching { repo.filteredDiscovery(sel, cursor) } }
            discoverLoading = false
            res.onSuccess { page ->
                if (page.groups.isNotEmpty()) discoverGroups = page.groups
                discoverNext = page.next
                discoverItems = if (reset) page.items else (discoverItems + page.items).distinctBy { it.id }
            }.onFailure { discoverError = it.message ?: "加载分类失败" }
        }
    }

    // ==================== 榜单 ====================

    fun selectRankBoard(board: RankBoard) {
        rankBoard = board
        rankTopic = ""
        if (rankSnapshots[board] == null) loadRank(board)
    }

    fun loadRank(board: RankBoard = rankBoard, force: Boolean = false) {
        if (rankLoading) return
        if (!force && rankSnapshots[board] != null) return
        rankLoading = true
        rankError = null
        scope.launch {
            val res = withContext(Dispatchers.IO) { runCatching { repo.rankSnapshot(board) } }
            rankLoading = false
            res.onSuccess { snap ->
                rankSnapshots = rankSnapshots + (board to snap)
            }.onFailure { rankError = it.message ?: "加载榜单失败" }
        }
    }

    // ==================== 搜索 ====================

    fun onSearchQueryChange(q: String) {
        searchQuery = q
        suggestionJob?.cancel()
        val trimmed = q.trim().take(80)
        if (trimmed.isEmpty()) {
            searchSuggestions = emptyList()
            return
        }
        suggestionJob =
            scope.launch {
                delay(260)
                val list =
                    withContext(Dispatchers.IO) {
                        runCatching { repo.searchSuggestions(trimmed) }.getOrDefault(emptyList())
                    }
                if (searchQuery.trim() == trimmed) searchSuggestions = list
            }
    }

    fun executeSearch(keyword: String = searchQuery, reset: Boolean = true) {
        val q = keyword.trim().take(80)
        if (q.isEmpty() || searchLoading) return
        searchQuery = q
        searchSuggestions = emptyList()
        hasSearched = true
        if (reset) {
            val updated = (listOf(q) + searchHistory.filterNot { it == q }).take(16)
            searchHistory = updated
            store.saveSearchHistory(updated)
        }
        val nextPage = if (reset) 1 else searchPage + 1
        searchLoading = true
        searchError = null
        val type = searchType
        scope.launch {
            val res = withContext(Dispatchers.IO) { runCatching { repo.search(q, nextPage, type) } }
            searchLoading = false
            res.onSuccess { page ->
                searchPage = nextPage
                searchHasMore = page.hasMore
                searchItems = if (reset) page.items else (searchItems + page.items).distinctBy { it.id }
            }.onFailure { searchError = it.message ?: "搜索失败" }
        }
    }

    fun clearSearchHistory() {
        searchHistory = emptyList()
        store.saveSearchHistory(emptyList())
    }

    // ==================== 详情与收藏 ====================

    fun openDetail(series: Series) {
        activeDetail = Detail(series, emptyList())
        activeRelated = emptyList()
        detailLoading = true
        detailError = null
        scope.launch {
            val res = withContext(Dispatchers.IO) { runCatching { repo.detail(series) } }
            detailLoading = false
            res.onSuccess { detail ->
                activeDetail = detail
                launch {
                    val rel =
                        withContext(Dispatchers.IO) {
                            runCatching { repo.related(series.id) }.getOrDefault(emptyList())
                        }
                    if (activeDetail?.series?.id == series.id) activeRelated = rel
                }
            }.onFailure { detailError = it.message ?: "加载详情失败" }
        }
    }

    fun closeDetail() {
        activeDetail = null
        detailError = null
    }

    fun isFavorite(seriesId: String): Boolean =
        localFavorites.any { it.id == seriesId } || cloudFavorites.any { it.series.id == seriesId }

    fun toggleFavorite(series: Series) {
        val fav = isFavorite(series.id)
        val next =
            if (fav) localFavorites.filterNot { it.id == series.id }
            else listOf(series) + localFavorites.filterNot { it.id == series.id }
        localFavorites = next
        store.saveFavorites(next)
        showToast(if (fav) "已取消收藏" else "已加入收藏")

        val creds = credentials ?: return
        scope.launch {
            withContext(Dispatchers.IO) { runCatching { cloudClient.setFavorite(creds, series.id, !fav) } }
                .onSuccess { refreshCloudFavoritesOnly() }
        }
    }

    fun reserveRelatedWork(work: RelatedWork) {
        val creds = credentials
        if (creds == null) {
            showToast("请先登录红果账号后再预约")
            openLoginDialog()
            return
        }
        scope.launch {
            val res = withContext(Dispatchers.IO) { runCatching { cloudClient.reserve(creds, work) } }
            res.onSuccess {
                showToast("已预约《${work.series.title}》")
                refreshCloudData()
            }.onFailure { showToast("预约失败：${it.message}") }
        }
    }

    // ==================== 播放（Media3 ExoPlayer 硬件直解） ====================

    fun playSeries(detail: Detail, episodeIndex: Int = 0, resumeMs: Long? = null) {
        if (detail.episodes.isEmpty()) {
            showToast("暂无可播分集")
            return
        }
        val idx = episodeIndex.coerceIn(0, detail.episodes.lastIndex)
        val startMs =
            resumeMs
                ?: localHistory
                    .firstOrNull { it.series.id == detail.series.id && it.episodeIndex == idx }
                    ?.positionMs
                    ?.takeIf { it > 2000L }
                ?: 0L
        playingDetail = detail
        playingEpisodeIndex = idx
        isPlayerVisible = true
        startEpisodePlayback(detail, idx, startMs, settings.maxQuality)
    }

    fun playFromHistory(series: Series, episodeIndex: Int, positionMs: Long) {
        playingDetail = Detail(series, emptyList())
        playingEpisodeIndex = episodeIndex.coerceAtLeast(0)
        isPlayerVisible = true
        playerLoading = true
        playerError = null
        playerStatusText = "正在加载《${series.title}》…"
        playJob?.cancel()
        playJob =
            scope.launch {
                val res = withContext(Dispatchers.IO) { runCatching { repo.detail(series) } }
                res.onSuccess { detail ->
                    playingDetail = detail
                    val idx = episodeIndex.coerceIn(0, detail.episodes.lastIndex.coerceAtLeast(0))
                    playingEpisodeIndex = idx
                    startEpisodePlayback(detail, idx, positionMs, settings.maxQuality)
                }.onFailure { err ->
                    playerLoading = false
                    playerError = err.message ?: "读取剧集失败"
                }
            }
    }

    private fun startEpisodePlayback(
        detail: Detail,
        episodeIndex: Int,
        startPosMs: Long,
        preferredQuality: Int,
    ) {
        val episodeId = detail.episodes.getOrNull(episodeIndex) ?: return
        playJob?.cancel()
        exoPlayer.stop()
        exoPlayer.clearMediaItems()
        currentRemoteVideo?.close()
        currentRemoteVideo = null

        playerLoading = true
        playerError = null
        playerStatusText = "正在解析第 ${episodeIndex + 1} 集片源…"
        positionMs = startPosMs
        durationMs = 0L
        danmakuItems = emptyList()
        episodeComments = emptyList()
        loadedDanmakuUntilMs = 0L
        danmakuLoading = false

        val ahead = detail.episodes.drop(episodeIndex + 1).take(2)
        playJob =
            scope.launch {
                val ladderResult =
                    withContext(Dispatchers.IO) {
                        runCatching {
                            repo.streamLadderWithCompatibility(
                                id = episodeId,
                                metadataAhead = ahead,
                                speculative = false,
                                preferredQuality = preferredQuality.takeIf { it in 360..1080 },
                            )
                        }.recoverCatching { primaryErr ->
                            runCatching { repo.streamLadder(episodeId, ahead, false) }
                                .getOrElse { throw primaryErr }
                        }
                    }
                val ladder =
                    ladderResult.getOrElse { err ->
                        playerLoading = false
                        val extra = (err as? EmptyPlaybackResponseException)?.detail?.let { " ($it)" }.orEmpty()
                        playerError = (err.message ?: "获取播放地址失败") + extra
                        return@launch
                    }
                playingLadder = ladder
                val candidates =
                    (ladder.qualityUpgrades + ladder.playbackOrder(preferredQuality) + ladder.renditions)
                        .distinctBy { "${it.quality}-${it.codec}-${it.url}" }
                if (candidates.isEmpty()) {
                    playerLoading = false
                    playerError = "未找到可用片源"
                    return@launch
                }

                var preparedVideo: RemoteVideo? = null
                var chosen: Rendition? = null
                var lastErr: Throwable? = null
                for (r in candidates.take(4)) {
                    playerStatusText = "正在解密缓冲 ${if (r.quality > 0) "${r.quality}P" else "默认"}…"
                    val prep =
                        withContext(Dispatchers.IO) {
                            runCatching { RemoteVideo(repo.http, r.toStreamInfo()).prepare() }
                        }
                    if (prep.isSuccess) {
                        preparedVideo = prep.getOrThrow()
                        chosen = r
                        break
                    } else {
                        lastErr = prep.exceptionOrNull()
                    }
                }

                if (preparedVideo == null || chosen == null) {
                    playerLoading = false
                    playerError = lastErr?.message ?: "视频流解密失败，请重试"
                    return@launch
                }

                currentRemoteVideo = preparedVideo
                playingRendition = chosen
                playerLoading = false
                playerStatusText = ""

                val mediaSource = MobileVideoDataSource.mediaSource(preparedVideo, episodeId)
                exoPlayer.setMediaSource(mediaSource, startPosMs.coerceAtLeast(0L))
                exoPlayer.playbackParameters = PlaybackParameters(settings.playbackRate)
                exoPlayer.prepare()
                exoPlayer.playWhenReady = true

                loadEpisodeComments(detail.series.id, episodeId)
            }
    }

    fun switchRendition(rendition: Rendition) {
        val detail = playingDetail ?: return
        val epId = detail.episodes.getOrNull(playingEpisodeIndex) ?: return
        val curPos = exoPlayer.currentPosition.coerceAtLeast(0L)
        updateSettings(settings.copy(maxQuality = rendition.quality.takeIf { it > 0 } ?: 1080))
        playJob?.cancel()
        exoPlayer.stop()
        currentRemoteVideo?.close()
        currentRemoteVideo = null
        playerLoading = true
        playerError = null
        playerStatusText = "正在切换 ${if (rendition.quality > 0) "${rendition.quality}P" else "自动"}…"
        playJob =
            scope.launch {
                val prep =
                    withContext(Dispatchers.IO) {
                        runCatching { RemoteVideo(repo.http, rendition.toStreamInfo()).prepare() }
                    }
                prep.onSuccess { video ->
                    currentRemoteVideo = video
                    playingRendition = rendition
                    playerLoading = false
                    playerStatusText = ""
                    exoPlayer.setMediaSource(MobileVideoDataSource.mediaSource(video, epId), curPos)
                    exoPlayer.playbackParameters = PlaybackParameters(settings.playbackRate)
                    exoPlayer.prepare()
                    exoPlayer.playWhenReady = true
                }.onFailure { err ->
                    playerLoading = false
                    playerError = "切换清晰度失败：${err.message}"
                }
            }
    }

    fun togglePlayPause() {
        if (exoPlayer.isPlaying) exoPlayer.pause() else exoPlayer.play()
    }

    fun seekTo(ms: Long) {
        val target = ms.coerceIn(0L, durationMs.coerceAtLeast(ms).coerceAtLeast(0L))
        positionMs = target
        exoPlayer.seekTo(target)
    }

    fun playNextEpisode() {
        val detail = playingDetail ?: return
        if (playingEpisodeIndex + 1 < detail.episodes.size) {
            saveCurrentProgress(forceCloud = true)
            playingEpisodeIndex += 1
            startEpisodePlayback(detail, playingEpisodeIndex, 0L, settings.maxQuality)
        } else {
            showToast("已是最后一集")
        }
    }

    fun playPreviousEpisode() {
        val detail = playingDetail ?: return
        if (playingEpisodeIndex > 0) {
            saveCurrentProgress(forceCloud = true)
            playingEpisodeIndex -= 1
            startEpisodePlayback(detail, playingEpisodeIndex, 0L, settings.maxQuality)
        } else {
            showToast("已是第 1 集")
        }
    }

    fun closePlayer() {
        saveCurrentProgress(forceCloud = true)
        playJob?.cancel()
        exoPlayer.stop()
        exoPlayer.clearMediaItems()
        currentRemoteVideo?.close()
        currentRemoteVideo = null
        isPlayerVisible = false
        isLandscapePlayer = false
        playerError = null
    }

    private fun onPlaybackEnded() {
        saveCurrentProgress(forceCloud = true)
        val detail = playingDetail ?: return
        if (settings.autoNextEpisode && playingEpisodeIndex + 1 < detail.episodes.size) {
            playingEpisodeIndex += 1
            startEpisodePlayback(detail, playingEpisodeIndex, 0L, settings.maxQuality)
        } else {
            showToast("本剧已播完")
        }
    }

    // ==================== 弹幕与评论 ====================

    private fun loadEpisodeComments(seriesId: String, episodeId: String) {
        commentsLoading = true
        scope.launch {
            val res = withContext(Dispatchers.IO) { runCatching { publicComments.read(seriesId, episodeId) } }
            commentsLoading = false
            res.onSuccess { json ->
                commentsRating = json.optDouble("rating", 0.0)
                episodeComments = parseCommentList(json.optJSONObject("comments"))
                seriesReviews = parseCommentList(json.optJSONObject("reviews"))
            }
        }
    }

    private fun parseCommentList(node: JSONObject?): List<MobileComment> {
        val arr = node?.optJSONArray("items") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            MobileComment(
                id = o.optString("id"),
                author = o.optString("author").ifBlank { "匿名观众" },
                content = o.optString("content"),
                likes = o.optLong("likes", 0L),
            )
        }
    }

    private fun maybeFetchDanmaku() {
        if (!isPlayerVisible || !settings.danmakuEnabled || danmakuLoading) return
        val detail = playingDetail ?: return
        val epId = detail.episodes.getOrNull(playingEpisodeIndex) ?: return
        val dur = durationMs
        if (dur <= 1000L || dur > 86_400_000L) return
        if (loadedDanmakuUntilMs >= dur) return
        if (loadedDanmakuUntilMs > 0L && positionMs + 15_000L < loadedDanmakuUntilMs) return

        val start = if (loadedDanmakuUntilMs > 0L) loadedDanmakuUntilMs else 0L
        if (start >= dur) return
        danmakuLoading = true
        scope.launch {
            val res = withContext(Dispatchers.IO) { runCatching { timedComments.read(detail.series.id, epId, start, dur) } }
            danmakuLoading = false
            res.onSuccess { json ->
                if (playingDetail?.series?.id != detail.series.id) return@onSuccess
                loadedDanmakuUntilMs = maxOf(loadedDanmakuUntilMs, json.optLong("nextMS", dur))
                val arr = json.optJSONArray("items") ?: return@onSuccess
                val existing = danmakuItems.map { it.id }.toHashSet()
                val added = mutableListOf<MobileDanmaku>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optString("id")
                    if (id.isBlank() || !existing.add(id)) continue
                    added += MobileDanmaku(id, o.optString("text"), o.optLong("timeMS", 0L), (id.hashCode() and 0x7fffffff) % 5)
                }
                if (added.isNotEmpty()) {
                    danmakuItems = (danmakuItems + added).sortedBy { it.timeMs }
                }
            }
        }
    }

    private fun startTicker() {
        tickerJob?.cancel()
        tickerJob =
            scope.launch {
                var ticks = 0
                while (isActive) {
                    delay(250)
                    if (isPlayerVisible) {
                        val pos = exoPlayer.currentPosition.coerceAtLeast(0L)
                        val dur = exoPlayer.duration.coerceAtLeast(0L)
                        positionMs = pos
                        if (dur > 0) durationMs = dur
                        ticks++
                        if (ticks % 12 == 0 && exoPlayer.isPlaying) {
                            maybeFetchDanmaku()
                            saveCurrentProgress(forceCloud = false)
                        }
                    }
                }
            }
    }

    private fun saveCurrentProgress(forceCloud: Boolean) {
        val detail = playingDetail ?: return
        val epId = detail.episodes.getOrNull(playingEpisodeIndex) ?: return
        val pos = exoPlayer.currentPosition.coerceAtLeast(0L)
        val dur = exoPlayer.duration.coerceAtLeast(0L)
        if (pos <= 1000L && !forceCloud) return

        val now = System.currentTimeMillis()
        val entry =
            MobileHistoryItem(
                series = detail.series,
                episodeIndex = playingEpisodeIndex,
                episodeId = epId,
                positionMs = pos,
                durationMs = dur,
                episodeCount = detail.episodes.size,
                updatedAt = now,
            )
        val next = (listOf(entry) + localHistory.filterNot { it.series.id == detail.series.id }).take(100)
        localHistory = next
        store.saveHistory(next)

        val creds = credentials ?: return
        if (forceCloud || now - lastCloudUploadMs > 25_000L) {
            lastCloudUploadMs = now
            val progress =
                CloudProgress(
                    series = detail.series,
                    episodeId = epId,
                    episodeIndex = playingEpisodeIndex,
                    position = pos,
                    duration = dur,
                    updatedAt = now,
                    episodeCount = detail.episodes.size,
                )
            scope.launch {
                withContext(Dispatchers.IO) { runCatching { cloudClient.upload(creds, progress, detail.episodes.size) } }
            }
        }
    }

    fun updateSettings(next: MobileSettings) {
        settings = next
        store.saveSettings(next)
        applyPlaybackRoute(next.playbackRoute)
        exoPlayer.playbackParameters = PlaybackParameters(next.playbackRate)
    }

    private fun applyPlaybackRoute(routeName: String) {
        val tag = PlaybackRouteTag.entries.firstOrNull { it.name == routeName } ?: PlaybackRouteTag.AUTO
        PlaybackRoutePreference.pinned = tag
    }

    // ==================== 登录与云端同步 ====================

    fun openLoginDialog() {
        showLoginDialog = true
        startQrLogin()
    }

    fun closeLoginDialog() {
        showLoginDialog = false
        qrPollJob?.cancel()
        webLogin?.cancel()
        webLogin = null
        qrBitmap = null
        loginStatus = ""
        loginBusy = false
    }

    fun startQrLogin() {
        qrPollJob?.cancel()
        webLogin?.cancel()
        val session = WebLogin(repo.http)
        webLogin = session
        qrBitmap = null
        loginBusy = true
        loginStatus = "正在获取红果二维码…"
        qrPollJob =
            scope.launch {
                val res = withContext(Dispatchers.IO) { runCatching { session.qr() } }
                loginBusy = false
                val qr =
                    res.getOrElse {
                        loginStatus = "获取二维码失败：${it.message}"
                        return@launch
                    }
                qrBitmap = BitmapFactory.decodeByteArray(qr.image, 0, qr.image.size)
                loginStatus = "可用另一台设备红果 App 扫码，或切到「短信登录」直接验证"
                while (isActive && showLoginDialog) {
                    delay(2000)
                    val poll = withContext(Dispatchers.IO) { runCatching { session.poll() } }
                    poll.onSuccess { done ->
                        if (done) {
                            finishLogin(session)
                            return@launch
                        }
                    }.onFailure {
                        loginStatus = it.message ?: "二维码已过期，请刷新"
                        return@launch
                    }
                }
            }
    }

    fun sendSmsCode(mobile: String) {
        val cleaned = mobile.trim()
        if (cleaned.length < 11) {
            loginStatus = "请输入正确的 11 位手机号"
            return
        }
        qrPollJob?.cancel()
        val session = webLogin ?: WebLogin(repo.http).also { webLogin = it }
        loginBusy = true
        loginStatus = "正在发送验证码…"
        scope.launch {
            val res = withContext(Dispatchers.IO) { runCatching { session.send(cleaned) } }
            loginBusy = false
            res.onSuccess { sent ->
                loginStatus = "验证码已发送至 ${sent.maskedMobile}"
            }.onFailure { loginStatus = it.message ?: "发送失败，请稍后重试或改用扫码" }
        }
    }

    fun verifySmsCode(code: String) {
        val session = webLogin ?: run {
            loginStatus = "请先发送验证码"
            return
        }
        loginBusy = true
        loginStatus = "正在验证登录…"
        scope.launch {
            val res = withContext(Dispatchers.IO) { runCatching { session.verify(code.trim()) } }
            loginBusy = false
            res.onSuccess { applyCredentials(it) }
                .onFailure { loginStatus = it.message ?: "登录失败" }
        }
    }

    private suspend fun finishLogin(session: WebLogin) {
        loginBusy = true
        loginStatus = "扫码已确认，正在拉取账号资料…"
        val res = withContext(Dispatchers.IO) { runCatching { session.credentials() } }
        loginBusy = false
        res.onSuccess { applyCredentials(it) }
            .onFailure { loginStatus = it.message ?: "获取登录态失败" }
    }

    private suspend fun applyCredentials(creds: AccountCredentials) {
        val res = withContext(Dispatchers.IO) { runCatching { cloudClient.profile(creds) } }
        res.onSuccess { prof ->
            credentials = creds
            cloudProfile = prof
            store.saveAccount(creds, prof)
            closeLoginDialog()
            showToast("登录成功：${prof.nickname}")
            refreshCloudData()
        }.onFailure { loginStatus = it.message ?: "获取账号资料失败" }
    }

    fun logout() {
        credentials = null
        cloudProfile = null
        cloudHistory = emptyList()
        cloudFavorites = emptyList()
        cloudOnlineReservations = emptyList()
        cloudUpcomingReservations = emptyList()
        store.saveAccount(null, null)
        showToast("已退出登录")
    }

    fun refreshCloudData() {
        val creds = credentials ?: return
        if (cloudLoading) return
        cloudLoading = true
        cloudError = null
        scope.launch {
            val res =
                withContext(Dispatchers.IO) {
                    runCatching {
                        val prof = cloudClient.profile(creds)
                        val hist = runCatching { cloudClient.history(creds) }.getOrDefault(emptyList())
                        val favs = runCatching { cloudClient.favorites(creds) }.getOrDefault(emptyList())
                        val on = runCatching { cloudClient.reservations(creds, true) }.getOrDefault(emptyList())
                        val up = runCatching { cloudClient.reservations(creds, false) }.getOrDefault(emptyList())
                        CloudBundle(prof, hist, favs, on, up)
                    }
                }
            cloudLoading = false
            res.onSuccess { b ->
                cloudProfile = b.profile
                cloudHistory = b.history
                cloudFavorites = b.favorites
                cloudOnlineReservations = b.online
                cloudUpcomingReservations = b.upcoming
                store.saveAccount(creds, b.profile)
            }.onFailure { cloudError = it.message ?: "云端同步失败" }
        }
    }

    private fun refreshCloudFavoritesOnly() {
        val creds = credentials ?: return
        scope.launch {
            val favs = withContext(Dispatchers.IO) { runCatching { cloudClient.favorites(creds) }.getOrNull() }
            if (favs != null) cloudFavorites = favs
        }
    }

    private data class CloudBundle(
        val profile: CloudProfile,
        val history: List<CloudProgress>,
        val favorites: List<CloudFavorite>,
        val online: List<CloudReservation>,
        val upcoming: List<CloudReservation>,
    )

    // ==================== 手机端更新 ====================

    fun checkMobileUpdate(silent: Boolean = false) {
        if (updateChecking) return
        updateChecking = true
        if (!silent) updateStatus = "正在检查手机版更新…"
        scope.launch {
            val res = withContext(Dispatchers.IO) { runCatching { updater.checkLatest() } }
            updateChecking = false
            res.onSuccess { info ->
                updateInfo = info
                updateStatus =
                    if (info != null) "发现新版 v${info.version}，点击立即下载安装"
                    else "已是最新手机版 v${BuildConfig.VERSION_NAME}"
                if (!silent && info != null) showToast("发现新版 v${info.version}")
            }.onFailure {
                if (!silent) {
                    updateStatus = "检查失败：${it.message}"
                    showToast("检查更新失败")
                }
            }
        }
    }

    fun downloadAndInstallUpdate() {
        val info = updateInfo ?: return
        if (updateDownloading) return
        updateDownloading = true
        updateProgress = 0
        updateStatus = "正在下载 v${info.version}…"
        scope.launch {
            val res =
                withContext(Dispatchers.IO) {
                    runCatching {
                        updater.downloadApk(appContext, info) { pct ->
                            scope.launch {
                                updateProgress = pct
                                updateStatus = "正在下载 v${info.version} · $pct%"
                            }
                        }
                    }
                }
            updateDownloading = false
            res.onSuccess { apk ->
                updateStatus = "下载完成，正在拉起系统安装…"
                runCatching { updater.launchInstaller(appContext, apk) }
                    .onFailure { updateStatus = "拉起安装器失败：${it.message}" }
            }.onFailure {
                updateStatus = "下载失败：${it.message}"
                showToast("更新包下载失败")
            }
        }
    }

    override fun close() {
        saveCurrentProgress(forceCloud = false)
        qrPollJob?.cancel()
        playJob?.cancel()
        tickerJob?.cancel()
        scope.cancel()
        exoPlayer.removeListener(playerListener)
        exoPlayer.release()
        currentRemoteVideo?.close()
    }
}
