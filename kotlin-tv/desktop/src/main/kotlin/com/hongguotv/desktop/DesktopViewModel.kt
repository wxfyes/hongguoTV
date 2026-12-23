// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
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
import com.hongguotv.core.DramaCategory
import com.hongguotv.core.EmptyPlaybackResponseException
import com.hongguotv.core.LongDramaCatalog
import com.hongguotv.core.NextDramaPick
import com.hongguotv.core.NextDramaResolver
import com.hongguotv.core.NoNewRecommendationsException
import com.hongguotv.core.PlaybackDeviceSession
import com.hongguotv.core.PlaybackRoutePreference
import com.hongguotv.core.PlaybackRouteTag
import com.hongguotv.core.PublicComments
import com.hongguotv.core.RankBoard
import com.hongguotv.core.RankSnapshot
import com.hongguotv.core.RecommendationCursor
import com.hongguotv.core.RecommendationFeed
import com.hongguotv.core.RelatedWork
import com.hongguotv.core.RemoteVideo
import com.hongguotv.core.Rendition
import com.hongguotv.core.Series
import com.hongguotv.core.StreamLadder
import com.hongguotv.core.TimedComments
import com.hongguotv.core.TrialHint
import com.hongguotv.core.WebLogin
import com.hongguotv.core.vod.VodItem
import com.hongguotv.core.vod.VodSuggestApi
import com.hongguotv.desktop.ui.DesktopLiveController
import com.hongguotv.desktop.ui.DesktopVodController
import java.io.Closeable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class NavTab(val label: String) {
    HOME("推荐"),
    DISCOVER("分类"),
    RANK("排行"),
    VOD("影视"),
    LIVE("直播"),
    SEARCH("搜索"),
    ACCOUNT("我的"),
}

enum class DesktopPlaybackOwner { DRAMA, VOD, LIVE }

enum class DesktopFeedChannel(val label: String, val key: String, val category: DramaCategory?) {
    RECOMMEND("推荐", "recommend", null),
    REAL("真人剧", "real", DramaCategory.REAL),
    AI("AI 剧", "ai", DramaCategory.AI),
    COMIC("漫剧", "comic", DramaCategory.COMIC),
}

data class DanmakuItem(
    val id: String,
    val text: String,
    val timeMs: Long,
    val track: Int,
)

data class CommentItem(
    val id: String,
    val author: String,
    val content: String,
    val likes: Long,
    val rating: Double,
)

class DesktopViewModel : Closeable {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val store = DesktopStore().also { s ->
        // 与上游 TV 版看齐：先挂载本地设备持久化，再初始化仓库，避免每次启动重复注册设备
        ContentRepository.deviceStore = s.playerDeviceStore()
    }
    val repo = ContentRepository(playbackSession = PlaybackDeviceSession.shared)
    val imageLoader = ImageLoader(repo.http)
    val videoServer = LocalVideoServer()
    val pythonSpider = PythonSpiderRunner(repo.http)
    val cloudClient = CloudAccountClient(repo.http)
    val timedComments = TimedComments(repo.http)
    val publicComments = PublicComments(repo.http)
    val updater = DesktopUpdater(repo.http)

    val player =
        VlcPlayerController(
            onFinished = { onPlaybackFinished() },
            onError = { msg -> onPlaybackError(msg) },
            onPlaying = { onPlaybackPlaying() },
        )

    // --- 导航与全局状态 ---
    var currentTab by mutableStateOf(NavTab.HOME)
    var playbackOwner by mutableStateOf(DesktopPlaybackOwner.DRAMA)
    var searchScopeVod by mutableStateOf(false)
    var vodSearchItems by mutableStateOf<List<VodItem>>(emptyList())
    var vodSearchLoading by mutableStateOf(false)
    var vodSearchError by mutableStateOf<String?>(null)
    val vodController: DesktopVodController by lazy { DesktopVodController(this) }
    val liveController: DesktopLiveController by lazy { DesktopLiveController(this) }
    var activeDetail by mutableStateOf<Detail?>(null)
    var activeRelated by mutableStateOf<List<RelatedWork>>(emptyList())
    var detailLoading by mutableStateOf(false)
    var detailError by mutableStateOf<String?>(null)
    var isPlayerVisible by mutableStateOf(false)
    var isFullscreen by mutableStateOf(false)
    var isCleanMode by mutableStateOf(false)
    var isAlwaysOnTop by mutableStateOf(false)
    var toastMessage by mutableStateOf<String?>(null)

    // --- 设置 ---
    var settings by mutableStateOf(
        store.loadSettings().also { applyPlaybackRoute(it.playbackRoute) }
    )

    // --- 推荐首页（默认沉浸刷剧即播流，可随时切回海报墙） ---
    var homeFeedMode by mutableStateOf(true)
    var feedChannel by mutableStateOf(DesktopFeedChannel.RECOMMEND)
    var feedItems by mutableStateOf<List<Series>>(emptyList())
    var feedIndex by mutableIntStateOf(0)
    var feedLoading by mutableStateOf(false)
    var feedError by mutableStateOf<String?>(null)
    var feedHasMore by mutableStateOf(true)
    var feedHints by mutableStateOf<Map<String, TrialHint>>(emptyMap())
    private val feedCursors = mutableMapOf<DesktopFeedChannel, RecommendationCursor>()
    private val feedPages = mutableMapOf<DesktopFeedChannel, Int>()
    private var feedLoadJob: Job? = null
    private var feedDetailJob: Job? = null

    val currentFeedSeries: Series?
        get() = feedItems.getOrNull(feedIndex)

    val isFeedActive: Boolean
        get() = !isPlayerVisible && activeDetail == null && currentTab == NavTab.HOME && homeFeedMode

    var homeType by mutableStateOf(ContentType.SHORT)
    var homeItems by mutableStateOf<List<Series>>(emptyList())
    var homePage by mutableIntStateOf(1)
    var homeHasMore by mutableStateOf(true)
    var homeLoading by mutableStateOf(false)
    var homeError by mutableStateOf<String?>(null)

    // --- 分类筛选 ---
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
    var searchLongDrama by mutableStateOf(false)
    var searchSuggestions by mutableStateOf<List<String>>(emptyList())
    var searchHistory by mutableStateOf(store.loadSearchHistory())
    var searchItems by mutableStateOf<List<Series>>(emptyList())
    var searchPage by mutableIntStateOf(1)
    var searchHasMore by mutableStateOf(false)
    var searchLoading by mutableStateOf(false)
    var searchError by mutableStateOf<String?>(null)
    var hasSearched by mutableStateOf(false)

    // --- 播放状态 ---
    var playingDetail by mutableStateOf<Detail?>(null)
    var playingEpisodeIndex by mutableIntStateOf(0)
    var playingLadder by mutableStateOf<StreamLadder?>(null)
    var playingRendition by mutableStateOf<Rendition?>(null)
    var playerLoading by mutableStateOf(false)
    var playerStatusText by mutableStateOf("")
    var playerError by mutableStateOf<String?>(null)

    // --- 弹幕与评论 ---
    var danmakuItems by mutableStateOf<List<DanmakuItem>>(emptyList())
    var episodeComments by mutableStateOf<List<CommentItem>>(emptyList())
    var seriesReviews by mutableStateOf<List<CommentItem>>(emptyList())
    var commentsLoading by mutableStateOf(false)
    var commentsRating by mutableStateOf(0.0)
    private var loadedDanmakuUntilMs = 0L
    private var danmakuLoading = false

    // --- 本机历史与收藏 ---
    var localHistory by mutableStateOf(store.loadHistory())
    var localFavorites by mutableStateOf(store.loadFavorites())

    // --- 红果云端账号 ---
    var credentials by mutableStateOf<AccountCredentials?>(null)
    var cloudProfile by mutableStateOf<CloudProfile?>(null)
    var cloudHistory by mutableStateOf<List<CloudProgress>>(emptyList())
    var cloudFavorites by mutableStateOf<List<CloudFavorite>>(emptyList())
    var cloudOnlineReservations by mutableStateOf<List<CloudReservation>>(emptyList())
    var cloudUpcomingReservations by mutableStateOf<List<CloudReservation>>(emptyList())
    var cloudLoading by mutableStateOf(false)
    var cloudError by mutableStateOf<String?>(null)

    // --- 扫码/短信登录弹窗 ---
    var showLoginDialog by mutableStateOf(false)
    var qrImage by mutableStateOf<ImageBitmap?>(null)
    var loginStatus by mutableStateOf("")
    var loginBusy by mutableStateOf(false)
    private var webLogin: WebLogin? = null
    private var qrPollJob: Job? = null

    // --- 桌面端检查更新 ---
    var updateInfo by mutableStateOf<DesktopReleaseInfo?>(null)
    var updateStatus by mutableStateOf("当前版本 v${DesktopBuildConfig.VERSION}")
    var updateChecking by mutableStateOf(false)

    private var playJob: Job? = null
    private var progressSyncJob: Job? = null
    private var suggestionJob: Job? = null
    private var toastJob: Job? = null
    private var lastCloudUploadMs by mutableLongStateOf(0L)

    init {
        player.setVolumeLevel(settings.volume)
        player.setRate(settings.playbackRate)
        store.loadAccount()?.let { (creds, prof) ->
            credentials = creds
            cloudProfile = prof
            refreshCloudData()
        }
        val initialTab = when (settings.startupTab) {
            "VOD" -> NavTab.VOD
            "LIVE" -> NavTab.LIVE
            else -> NavTab.HOME
        }
        currentTab = initialTab
        when (initialTab) {
            NavTab.VOD -> vodController.ensureLoaded()
            NavTab.LIVE -> liveController.ensureLoaded()
            else -> loadFeed(reset = true)
        }
        startProgressRecorder()
        checkDesktopUpdate(silent = true)
    }

    fun claimPlayback(owner: DesktopPlaybackOwner) {
        if (playbackOwner != owner) {
            if (playbackOwner == DesktopPlaybackOwner.DRAMA) {
                playJob?.cancel()
            } else if (playbackOwner == DesktopPlaybackOwner.VOD) {
                vodController.saveProgress(force = true)
            }
            playbackOwner = owner
        }
    }

    fun showToast(msg: String) {
        toastJob?.cancel()
        toastMessage = msg
        toastJob =
            scope.launch {
                delay(2800)
                if (toastMessage == msg) toastMessage = null
            }
    }

    fun selectTab(tab: NavTab) {
        val leavingHome = currentTab == NavTab.HOME && tab != NavTab.HOME
        val leavingLive = currentTab == NavTab.LIVE && tab != NavTab.LIVE
        val leavingVod = currentTab == NavTab.VOD && tab != NavTab.VOD
        currentTab = tab
        activeDetail = null
        if (leavingHome && playbackOwner == DesktopPlaybackOwner.DRAMA) player.pause()
        if (leavingLive && playbackOwner == DesktopPlaybackOwner.LIVE) player.stop()
        if (leavingVod && playbackOwner == DesktopPlaybackOwner.VOD) {
            vodController.saveProgress(force = true)
            player.pause()
        }
        when (tab) {
            NavTab.HOME -> {
                claimPlayback(DesktopPlaybackOwner.DRAMA)
                if (homeFeedMode) {
                    if (feedItems.isEmpty() && !feedLoading) {
                        loadFeed(reset = true)
                    } else if (!isPlayerVisible) {
                        val cur = currentFeedSeries
                        if (cur != null && playingDetail?.series?.id == cur.id && player.frame != null) {
                            if (!player.isPlaying) player.togglePlayPause()
                        } else if (cur != null) {
                            playFeedAt(feedIndex)
                        }
                    }
                } else if (homeItems.isEmpty() && !homeLoading) {
                    loadHome(reset = true)
                }
            }
            NavTab.DISCOVER -> if (discoverItems.isEmpty() && !discoverLoading) loadDiscover(reset = true)
            NavTab.RANK -> if (rankSnapshots[rankBoard] == null && !rankLoading) loadRank(rankBoard)
            NavTab.VOD -> vodController.ensureLoaded()
            NavTab.LIVE -> liveController.ensureLoaded()
            NavTab.ACCOUNT -> if (credentials != null && cloudHistory.isEmpty() && !cloudLoading) refreshCloudData()
            NavTab.SEARCH -> Unit
        }
    }

    fun openVodFromSearch(item: VodItem) {
        currentTab = NavTab.VOD
        activeDetail = null
        isPlayerVisible = false
        vodController.openVod(item)
    }

    fun toggleHomeFeedMode(enableFeed: Boolean) {
        if (homeFeedMode == enableFeed) return
        homeFeedMode = enableFeed
        if (enableFeed) {
            if (feedItems.isEmpty() && !feedLoading) loadFeed(reset = true)
            else if (currentFeedSeries != null) playFeedAt(feedIndex)
        } else {
            player.pause()
            if (homeItems.isEmpty() && !homeLoading) loadHome(reset = true)
        }
    }

    fun switchFeedChannel(channel: DesktopFeedChannel) {
        if (feedChannel == channel && feedItems.isNotEmpty()) return
        feedChannel = channel
        feedItems = emptyList()
        feedIndex = 0
        feedHints = emptyMap()
        feedError = null
        loadFeed(reset = true)
    }

    fun refreshFeed() {
        val ch = feedChannel
        feedCursors.remove(ch)
        feedPages.remove(ch)
        store.clearFeedCursor(ch.key)
        feedItems = emptyList()
        feedIndex = 0
        feedHints = emptyMap()
        feedError = null
        showToast("正在刷新「${ch.label}」推荐流…")
        loadFeed(reset = true)
    }

    fun loadFeed(reset: Boolean = false) {
        if (feedLoading) return
        val ch = feedChannel
        val cursor =
            if (reset) {
                feedCursors.getOrPut(ch) {
                    RecommendationCursor().also { c ->
                        store.loadFeedCursor(ch.key)?.let { c.restore(it) }
                    }
                }
            } else {
                feedCursors.getOrPut(ch) { RecommendationCursor() }
            }
        val nextPage = if (reset) 1 else (feedPages[ch] ?: 1) + 1
        feedLoading = true
        feedError = null
        feedLoadJob?.cancel()
        feedLoadJob =
            scope.launch {
                val res =
                    withContext(Dispatchers.IO) {
                        runCatching {
                            val feed =
                                RecommendationFeed(
                                    http = repo.http,
                                    account = credentials,
                                    cursor = cursor,
                                    category = ch.category,
                                    playbackSession = PlaybackDeviceSession.shared,
                                )
                            try {
                                feed.page(nextPage)
                            } catch (_: NoNewRecommendationsException) {
                                val fresh = cursor.nextBatch(restartSession = true)
                                feedCursors[ch] = fresh
                                RecommendationFeed(
                                    http = repo.http,
                                    account = credentials,
                                    cursor = fresh,
                                    category = ch.category,
                                    playbackSession = PlaybackDeviceSession.shared,
                                ).page(1)
                            }
                        }
                    }
                feedLoading = false
                if (feedChannel != ch) return@launch
                res.onSuccess { page ->
                    feedPages[ch] = nextPage
                    feedHasMore = page.hasMore
                    feedHints = if (reset) page.trialHints else (feedHints + page.trialHints)
                    val merged =
                        if (reset) page.items.distinctBy { it.id }
                        else (feedItems + page.items).distinctBy { it.id }
                    feedItems = merged
                    store.saveFeedCursor(ch.key, (feedCursors[ch] ?: cursor).snapshot())
                    if (reset && merged.isNotEmpty() && isFeedActive) {
                        feedIndex = 0
                        playFeedAt(0)
                    } else if (merged.isEmpty()) {
                        feedError = "暂未获取到推荐短剧，点击重试"
                    }
                }.onFailure { err ->
                    if (feedItems.isEmpty()) feedError = err.message ?: "加载推荐流失败"
                    else showToast("加载更多推荐失败")
                }
            }
    }

    fun nextFeedSeries() {
        if (feedItems.isEmpty()) {
            loadFeed(reset = true)
            return
        }
        if (feedIndex + 1 < feedItems.size) {
            feedIndex += 1
            playFeedAt(feedIndex)
            if (feedItems.size - feedIndex <= 3 && feedHasMore && !feedLoading) {
                loadFeed(reset = false)
            }
        } else if (feedHasMore && !feedLoading) {
            showToast("正在加载更多推荐短剧…")
            loadFeed(reset = false)
        } else {
            refreshFeed()
        }
    }

    fun previousFeedSeries() {
        if (feedIndex > 0) {
            feedIndex -= 1
            playFeedAt(feedIndex)
        } else {
            showToast("已是第一部推荐短剧")
        }
    }

    fun playFeedAt(index: Int) {
        val series = feedItems.getOrNull(index) ?: return
        feedIndex = index
        feedCursors[feedChannel]?.let { c ->
            c.markSeen(series.id)
            store.saveFeedCursor(feedChannel.key, c.snapshot())
        }
        val hint = feedHints[series.id]
        feedDetailJob?.cancel()
        if (hint != null && hint.episodeId.isNotBlank()) {
            val quickDetail = Detail(series, listOf(hint.episodeId))
            playingDetail = quickDetail
            playingEpisodeIndex = 0
            startEpisodePlayback(quickDetail, 0, 0L, settings.maxQuality)
            feedDetailJob =
                scope.launch {
                    val full = withContext(Dispatchers.IO) { runCatching { repo.detail(series) }.getOrNull() }
                    if (full != null && full.episodes.isNotEmpty() && playingDetail?.series?.id == series.id) {
                        playingDetail = full
                    }
                }
        } else {
            playingDetail = Detail(series, emptyList())
            playingEpisodeIndex = 0
            playJob?.cancel()
            player.stop()
            videoServer.unmount()
            playerLoading = true
            playerError = null
            playerStatusText = "正在加载《${series.title}》…"
            playJob =
                scope.launch {
                    val res = withContext(Dispatchers.IO) { runCatching { repo.detail(series) } }
                    res.onSuccess { detail ->
                        if (currentFeedSeries?.id != series.id || !isFeedActive) return@onSuccess
                        playingDetail = detail
                        playingEpisodeIndex = 0
                        startEpisodePlayback(detail, 0, 0L, settings.maxQuality)
                    }.onFailure { err ->
                        playerLoading = false
                        playerError = err.message ?: "加载推荐短剧失败"
                    }
                }
        }
    }

    fun enterFullDramaFromFeed(episodeIndex: Int = 0, keepCurrentIfFirst: Boolean = true) {
        val series = currentFeedSeries ?: return
        val current = playingDetail
        if (current != null && current.series.id == series.id && current.episodes.size > 1) {
            isPlayerVisible = true
            if (keepCurrentIfFirst && episodeIndex == playingEpisodeIndex && player.frame != null) {
                if (!player.isPlaying) player.togglePlayPause()
                return
            }
            val targetIdx = episodeIndex.coerceIn(0, current.episodes.lastIndex)
            playingEpisodeIndex = targetIdx
            startEpisodePlayback(current, targetIdx, 0L, settings.maxQuality)
            return
        }
        isPlayerVisible = true
        if (keepCurrentIfFirst && episodeIndex == 0 && player.frame != null) {
            scope.launch {
                val full = withContext(Dispatchers.IO) { runCatching { repo.detail(series) }.getOrNull() }
                if (full != null && full.episodes.isNotEmpty() && playingDetail?.series?.id == series.id) {
                    playingDetail = full
                }
            }
            return
        }
        playFromHistory(series, episodeIndex, 0L)
    }

    // ==================== 首页推荐 ====================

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
            val result = withContext(Dispatchers.IO) { runCatching { repo.home(nextPage, type) } }
            homeLoading = false
            result.onSuccess { page ->
                homePage = nextPage
                homeHasMore = page.hasMore
                homeItems = if (reset) page.items else (homeItems + page.items).distinctBy { it.id }
            }.onFailure { err ->
                homeError = err.message ?: "加载推荐失败"
            }
        }
    }

    // ==================== 分类筛选 ====================

    fun openDiscoverAiGenre() {
        currentTab = NavTab.DISCOVER
        activeDetail = null
        discoverSelection = DiscoverySelection().choose("genre", "ai_series")
        loadDiscover(reset = true)
    }

    fun openDiscoverLongDramaGenre() {
        currentTab = NavTab.DISCOVER
        activeDetail = null
        discoverSelection = DiscoverySelection().choose("genre", LongDramaCatalog.GENRE_ID)
        loadDiscover(reset = true)
    }

    fun chooseDiscoverFilter(type: String, id: String) {
        discoverSelection = discoverSelection.choose(type, id)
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
            val result =
                withContext(Dispatchers.IO) {
                    runCatching { repo.filteredDiscovery(sel, cursor) }
                }
            discoverLoading = false
            result.onSuccess { page ->
                if (page.groups.isNotEmpty()) discoverGroups = page.groups
                discoverNext = page.next
                discoverItems =
                    if (reset) page.items else (discoverItems + page.items).distinctBy { it.id }
            }.onFailure { err ->
                discoverError = err.message ?: "加载分类失败"
            }
        }
    }

    // ==================== 排行榜 ====================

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
            val result = withContext(Dispatchers.IO) { runCatching { repo.rankSnapshot(board) } }
            rankLoading = false
            result.onSuccess { snap ->
                rankSnapshots = rankSnapshots + (board to snap)
            }.onFailure { err ->
                rankError = err.message ?: "加载排行榜失败"
            }
        }
    }

    // ==================== 搜索 ====================

    fun onSearchQueryChange(q: String) {
        searchQuery = q
        suggestionJob?.cancel()
        val trimmed = q.trim()
        if (trimmed.isEmpty()) {
            searchSuggestions = emptyList()
            return
        }
        suggestionJob =
            scope.launch {
                delay(260)
                val list =
                    withContext(Dispatchers.IO) {
                        if (searchScopeVod) {
                            runCatching { VodSuggestApi.fetchSuggestions(repo.http, trimmed) }.getOrDefault(emptyList())
                        } else {
                            runCatching { repo.searchSuggestions(trimmed) }.getOrDefault(emptyList())
                        }
                    }
                if (searchQuery.trim() == trimmed) searchSuggestions = list
            }
    }

    fun executeSearch(keyword: String = searchQuery, reset: Boolean = true) {
        val q = keyword.trim().take(80)
        if (q.isEmpty()) return
        searchQuery = q
        searchSuggestions = emptyList()
        hasSearched = true
        if (reset) {
            val updated = (listOf(q) + searchHistory.filterNot { it == q }).take(16)
            searchHistory = updated
            store.saveSearchHistory(updated)
        }
        if (searchScopeVod) {
            if (vodSearchLoading) return
            vodSearchLoading = true
            vodSearchError = null
            vodSearchItems = emptyList()
            scope.launch {
                val res = withContext(Dispatchers.IO) { runCatching { vodController.aggregateSearch(q) } }
                vodSearchLoading = false
                res.onSuccess { vodSearchItems = it }
                    .onFailure { vodSearchError = it.message ?: "影视聚合搜索失败" }
            }
            return
        }
        if (searchLoading) return
        val nextPage = if (reset) 1 else searchPage + 1
        searchLoading = true
        searchError = null
        val type = searchType
        val isLong = searchLongDrama
        scope.launch {
            val result =
                withContext(Dispatchers.IO) {
                    runCatching {
                        if (isLong) repo.searchLongDrama(q, nextPage)
                        else repo.search(q, nextPage, type)
                    }
                }
            searchLoading = false
            result.onSuccess { page ->
                searchPage = nextPage
                searchHasMore = page.hasMore
                searchItems = if (reset) page.items else (searchItems + page.items).distinctBy { it.id }
            }.onFailure { err ->
                searchError = err.message ?: "搜索失败"
            }
        }
    }

    fun clearSearchHistory() {
        searchHistory = emptyList()
        store.saveSearchHistory(emptyList())
    }

    // ==================== 详情与收藏 ====================

    fun openDetail(series: Series) {
        if (isFeedActive) player.pause()
        activeDetail = Detail(series, emptyList())
        activeRelated = emptyList()
        detailLoading = true
        detailError = null
        scope.launch {
            // 并行拉取官方相关作品 + 同系列搜索补全（解决漫剧/短剧官方漏挂第二季的问题）
            launch {
                val rel =
                    withContext(Dispatchers.IO) {
                        runCatching { nextDramaResolver.resolveRelatedWorks(series) }.getOrDefault(emptyList())
                    }
                if (activeDetail?.series?.id == series.id) activeRelated = rel
            }
            val result = withContext(Dispatchers.IO) { runCatching { repo.detail(series) } }
            detailLoading = false
            result.onSuccess { detail ->
                activeDetail = detail
            }.onFailure { err ->
                detailError = err.message ?: "加载详情失败"
            }
        }
    }

    fun closeDetail() {
        activeDetail = null
        detailError = null
        if (isFeedActive && currentFeedSeries != null && player.frame != null && !player.isPlaying) {
            player.togglePlayPause()
        }
    }

    fun isFavorite(seriesId: String): Boolean =
        localFavorites.any { it.id == seriesId } ||
            cloudFavorites.any { it.series.id == seriesId }

    fun toggleFavorite(series: Series) {
        val currentlyFav = isFavorite(series.id)
        val nextLocal =
            if (currentlyFav) localFavorites.filterNot { it.id == series.id }
            else listOf(series) + localFavorites.filterNot { it.id == series.id }
        localFavorites = nextLocal
        store.saveFavorites(nextLocal)
        showToast(if (currentlyFav) "已取消收藏" else "已加入收藏")

        val creds = credentials ?: return
        scope.launch {
            withContext(Dispatchers.IO) {
                runCatching { cloudClient.setFavorite(creds, series.id, !currentlyFav) }
            }.onSuccess {
                refreshCloudFavoritesOnly()
            }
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

    // ==================== 播放、清晰度、弹幕、评论 ====================

    fun playSeries(detail: Detail, episodeIndex: Int = 0, resumePositionMs: Long? = null) {
        if (detail.episodes.isEmpty()) {
            showToast("该剧暂无可播分集")
            return
        }
        val idx = episodeIndex.coerceIn(0, detail.episodes.lastIndex)
        val startMs =
            resumePositionMs
                ?: localHistory
                    .firstOrNull { it.series.id == detail.series.id && it.episodeIndex == idx }
                    ?.positionMs
                    ?.takeIf { it > 2000L }
                ?: 0L

        claimPlayback(DesktopPlaybackOwner.DRAMA)
        playingDetail = detail
        playingEpisodeIndex = idx
        isPlayerVisible = true
        startEpisodePlayback(detail, idx, startMs, preferredQuality = settings.maxQuality)
    }

    fun playFromHistory(series: Series, episodeIndex: Int, positionMs: Long) {
        claimPlayback(DesktopPlaybackOwner.DRAMA)
        playingDetail = Detail(series, emptyList())
        playingEpisodeIndex = episodeIndex.coerceAtLeast(0)
        isPlayerVisible = true
        playerLoading = true
        playerError = null
        playerStatusText = "正在加载《${series.title}》分集目录…"
        playJob?.cancel()
        playJob =
            scope.launch {
                val res = withContext(Dispatchers.IO) { runCatching { repo.detail(series) } }
                res.onSuccess { detail ->
                    playingDetail = detail
                    val idx = episodeIndex.coerceIn(0, detail.episodes.lastIndex.coerceAtLeast(0))
                    playingEpisodeIndex = idx
                    startEpisodePlayback(detail, idx, positionMs, preferredQuality = settings.maxQuality)
                }.onFailure { err ->
                    playerLoading = false
                    playerError = err.message ?: "读取分集信息失败"
                }
            }
    }

    private data class PrefetchedEpisode(
        val seriesId: String,
        val episodeId: String,
        val ladder: StreamLadder,
        val rendition: Rendition,
        val video: RemoteVideo,
    )
    private data class PrefetchedNextSeries(
        val fromSeriesId: String,
        val pick: NextDramaPick,
        val detail: Detail,
        val firstEpisode: PrefetchedEpisode,
    )
    private val nextDramaResolver =
        NextDramaResolver.fromRepository(
            repo = repo,
            accountProvider = { credentials },
            groupsProvider = { discoverGroups },
        )
    private var prefetchedNext: PrefetchedEpisode? = null
    private var prefetchTargetEpisodeId: String? = null
    private var prefetchJob: Job? = null
    private var prefetchedNextSeries: PrefetchedNextSeries? = null
    private var prefetchNextSeriesForId: String? = null
    private var prefetchNextSeriesJob: Job? = null
    private val sessionPlayedSeriesIds = linkedSetOf<String>()

    private fun clearPrefetch() {
        prefetchJob?.cancel()
        prefetchJob = null
        prefetchTargetEpisodeId = null
        prefetchedNext?.video?.close()
        prefetchedNext = null
        clearNextSeriesPrefetch()
    }

    private fun clearNextSeriesPrefetch() {
        prefetchNextSeriesJob?.cancel()
        prefetchNextSeriesJob = null
        prefetchNextSeriesForId = null
        prefetchedNextSeries?.firstEpisode?.video?.close()
        prefetchedNextSeries = null
    }

    private fun rememberSessionSeries(seriesId: String) {
        if (seriesId.isBlank()) return
        sessionPlayedSeriesIds.remove(seriesId)
        sessionPlayedSeriesIds.add(seriesId)
        while (sessionPlayedSeriesIds.size > 60) {
            val first = sessionPlayedSeriesIds.firstOrNull() ?: break
            sessionPlayedSeriesIds.remove(first)
        }
    }

    private fun buildExcludedSeriesIds(currentSeriesId: String): Set<String> {
        val finishedFromHistory =
            localHistory
                .filter { it.episodeCount > 0 && it.episodeIndex + 1 >= it.episodeCount }
                .map { it.series.id }
        return sessionPlayedSeriesIds + finishedFromHistory + currentSeriesId
    }

    /** 本集剩余 <= 15 秒时后台静默预缓下一集；若已是尾集，提前预解析并缓冲下一季或相似题材第 1 集。 */
    private fun maybePrefetchNextEpisode() {
        val detail = playingDetail ?: return
        if (!isPlayerVisible && !isFeedActive) return
        val nextIndex = playingEpisodeIndex + 1
        val nextEpId = detail.episodes.getOrNull(nextIndex)
        if (nextEpId == null) {
            if (isPlayerVisible && settings.autoNextSeries && detail.episodes.isNotEmpty()) {
                maybePrefetchNextSeries(detail)
            }
            return
        }
        if (isPlayerVisible && !settings.autoNextEpisode) return
        if (prefetchTargetEpisodeId == nextEpId || prefetchedNext?.episodeId == nextEpId) return

        val dur = player.durationMs
        val pos = player.positionMs
        if (dur <= 15_000L || dur - pos > 15_000L) return

        clearPrefetch()
        prefetchTargetEpisodeId = nextEpId
        val preferredQuality = settings.maxQuality
        val ahead = detail.episodes.drop(nextIndex + 1).take(2)
        prefetchJob =
            scope.launch {
                val prepared =
                    withContext(Dispatchers.IO) {
                        prepareEpisodeSlot(detail.series.id, nextEpId, ahead, preferredQuality)
                    }
                if (prepared != null) {
                    if (playingDetail?.series?.id == detail.series.id &&
                        playingDetail?.episodes?.getOrNull(playingEpisodeIndex + 1) == nextEpId
                    ) {
                        prefetchedNext = prepared
                    } else {
                        prepared.video.close()
                    }
                } else {
                    if (prefetchTargetEpisodeId == nextEpId) prefetchTargetEpisodeId = null
                }
            }
    }

    private fun maybePrefetchNextSeries(detail: Detail) {
        val seriesId = detail.series.id
        if (prefetchNextSeriesForId == seriesId || prefetchedNextSeries?.fromSeriesId == seriesId) return
        val dur = player.durationMs
        val pos = player.positionMs
        if (dur <= 10_000L || (dur - pos > 25_000L && pos < dur / 2)) return

        clearNextSeriesPrefetch()
        prefetchNextSeriesForId = seriesId
        val excluded = buildExcludedSeriesIds(seriesId)
        val preferredQuality = settings.maxQuality
        prefetchNextSeriesJob =
            scope.launch {
                val prepared =
                    withContext(Dispatchers.IO) {
                        val pick = nextDramaResolver.resolve(detail.series, excluded) ?: return@withContext null
                        val nextDetail = runCatching { repo.detail(pick.series) }.getOrNull() ?: return@withContext null
                        val ep0 = nextDetail.episodes.firstOrNull() ?: return@withContext null
                        val ahead = nextDetail.episodes.drop(1).take(2)
                        val slot = prepareEpisodeSlot(nextDetail.series.id, ep0, ahead, preferredQuality) ?: return@withContext null
                        PrefetchedNextSeries(seriesId, pick, nextDetail, slot)
                    }
                if (prepared != null) {
                    if (isPlayerVisible &&
                        playingDetail?.series?.id == seriesId &&
                        playingEpisodeIndex == detail.episodes.lastIndex
                    ) {
                        prefetchedNextSeries = prepared
                    } else {
                        prepared.firstEpisode.video.close()
                    }
                }
            }
    }

    private fun prepareEpisodeSlot(
        seriesId: String,
        episodeId: String,
        ahead: List<String>,
        preferredQuality: Int,
    ): PrefetchedEpisode? {
        val ladder =
            runCatching {
                repo.streamLadderWithCompatibility(
                    id = episodeId,
                    metadataAhead = ahead,
                    speculative = false,
                    preferredQuality = preferredQuality.takeIf { it in 360..1080 },
                )
            }.getOrNull() ?: return null
        val candidates =
            (ladder.qualityUpgrades + ladder.playbackOrder(preferredQuality) + ladder.renditions)
                .distinctBy { "${it.quality}-${it.codec}-${it.url}" }
        for (r in candidates.take(3)) {
            val video = runCatching { RemoteVideo(repo.http, r.toStreamInfo()).prepare() }.getOrNull()
            if (video != null) {
                return PrefetchedEpisode(seriesId, episodeId, ladder, r, video)
            }
        }
        return null
    }

    private fun startEpisodePlayback(
        detail: Detail,
        episodeIndex: Int,
        startPosMs: Long,
        preferredQuality: Int,
    ) {
        val episodeId = detail.episodes.getOrNull(episodeIndex) ?: return
        rememberSessionSeries(detail.series.id)
        playJob?.cancel()

        // 命中预缓下一集：不清黑屏、不弹「正在解析」转圈弹窗，直接无感平滑衔接下一集
        val hit = prefetchedNext?.takeIf { it.seriesId == detail.series.id && it.episodeId == episodeId }
        if (hit != null && player.isAvailable) {
            prefetchedNext = null
            prefetchTargetEpisodeId = null
            prefetchJob?.cancel()
            prefetchJob = null

            playingLadder = hit.ladder
            playingRendition = hit.rendition
            playerLoading = false
            playerError = null
            playerStatusText = ""
            danmakuItems = emptyList()
            episodeComments = emptyList()
            loadedDanmakuUntilMs = 0L
            danmakuLoading = false

            val localUrl = videoServer.mount(hit.video)
            player.play(localUrl, startPositionMs = startPosMs, rate = settings.playbackRate, seamless = true)
            loadEpisodeComments(detail.series.id, episodeId)
            return
        }

        clearPrefetch()
        player.stop()
        videoServer.unmount()

        playerLoading = true
        playerError = null
        playerStatusText = "正在解析第 ${episodeIndex + 1} 集片源…"
        danmakuItems = emptyList()
        episodeComments = emptyList()
        loadedDanmakuUntilMs = 0L
        danmakuLoading = false

        val ahead = detail.episodes.drop(episodeIndex + 1).take(2)
        playJob =
            scope.launch {
                if (!player.isAvailable) {
                    playerLoading = false
                    playerError = player.runtimeError ?: "VLC 播放器引擎不可用"
                    return@launch
                }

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
                            runCatching {
                                repo.streamLadder(episodeId, ahead, false)
                            }.getOrElse { throw primaryErr }
                        }
                    }
                val ladder =
                    ladderResult.getOrElse { err ->
                        playerLoading = false
                        val detailMsg = (err as? EmptyPlaybackResponseException)?.detail?.let { " ($it)" }.orEmpty()
                        playerError = (err.message ?: "获取视频播放地址失败") + detailMsg
                        return@launch
                    }
                playingLadder = ladder
                val candidates =
                    (ladder.qualityUpgrades + ladder.playbackOrder(preferredQuality) + ladder.renditions)
                        .distinctBy { "${it.quality}-${it.codec}-${it.url}" }
                if (candidates.isEmpty()) {
                    playerLoading = false
                    playerError = "未找到可用的视频清晰度流"
                    return@launch
                }

                var preparedVideo: RemoteVideo? = null
                var chosen: Rendition? = null
                var lastErr: Throwable? = null
                for (rendition in candidates.take(4)) {
                    playerStatusText = "正在解密并缓冲 ${if (rendition.quality > 0) "${rendition.quality}P" else "默认"} 流…"
                    val prep =
                        withContext(Dispatchers.IO) {
                            runCatching {
                                RemoteVideo(repo.http, rendition.toStreamInfo()).prepare()
                            }
                        }
                    if (prep.isSuccess) {
                        preparedVideo = prep.getOrThrow()
                        chosen = rendition
                        break
                    } else {
                        lastErr = prep.exceptionOrNull()
                    }
                }

                if (preparedVideo == null || chosen == null) {
                    playerLoading = false
                    playerError = lastErr?.message ?: "视频流解密或缓冲失败，请重试"
                    return@launch
                }

                playingRendition = chosen
                val localUrl = videoServer.mount(preparedVideo)
                playerLoading = false
                playerStatusText = ""
                player.play(localUrl, startPosMs, settings.playbackRate)

                // 异步拉取本集公开评论与首段弹幕
                loadEpisodeComments(detail.series.id, episodeId)
            }
    }

    fun switchRendition(rendition: Rendition) {
        val detail = playingDetail ?: return
        val currentPos = player.positionMs
        updateSettings(settings.copy(maxQuality = rendition.quality.takeIf { it > 0 } ?: 1080))
        playJob?.cancel()
        player.stop()
        videoServer.unmount()
        playerLoading = true
        playerError = null
        playerStatusText = "正在切换至 ${if (rendition.quality > 0) "${rendition.quality}P" else "自动"}…"
        playJob =
            scope.launch {
                val prep =
                    withContext(Dispatchers.IO) {
                        runCatching { RemoteVideo(repo.http, rendition.toStreamInfo()).prepare() }
                    }
                prep.onSuccess { video ->
                    playingRendition = rendition
                    val localUrl = videoServer.mount(video)
                    playerLoading = false
                    playerStatusText = ""
                    player.play(localUrl, currentPos, settings.playbackRate)
                }.onFailure { err ->
                    playerLoading = false
                    playerError = "切换清晰度失败：${err.message}"
                    showToast("切换失败，正在重试当前集")
                    startEpisodePlayback(detail, playingEpisodeIndex, currentPos, settings.maxQuality)
                }
            }
    }

    fun playNextEpisode() {
        val detail = playingDetail ?: return
        if (playingEpisodeIndex + 1 < detail.episodes.size) {
            saveCurrentProgress(forceCloud = true)
            playingEpisodeIndex += 1
            startEpisodePlayback(detail, playingEpisodeIndex, 0L, settings.maxQuality)
        } else if (isPlayerVisible && settings.autoNextSeries) {
            saveCurrentProgress(forceCloud = true)
            continueToNextSeries(detail)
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

    fun enterCleanMode() {
        isFullscreen = false
        isCleanMode = true
    }

    fun exitCleanMode() {
        isCleanMode = false
        isAlwaysOnTop = false
    }

    fun toggleCleanMode() {
        if (isCleanMode) exitCleanMode() else enterCleanMode()
    }

    fun closePlayer() {
        saveCurrentProgress(forceCloud = true)
        isPlayerVisible = false
        isFullscreen = false
        isCleanMode = false
        isAlwaysOnTop = false
        playerError = null
        if (isFeedActive && currentFeedSeries != null) {
            val cur = currentFeedSeries!!
            if (playingDetail?.series?.id == cur.id && player.frame != null) {
                if (!player.isPlaying) player.togglePlayPause()
            } else {
                playFeedAt(feedIndex)
            }
            return
        }
        playJob?.cancel()
        player.stop()
        videoServer.unmount()
    }

    private fun onPlaybackFinished() {
        when (playbackOwner) {
            DesktopPlaybackOwner.VOD -> {
                vodController.onPlaybackFinished()
                return
            }
            DesktopPlaybackOwner.LIVE -> {
                liveController.onPlaybackError()
                return
            }
            DesktopPlaybackOwner.DRAMA -> Unit
        }
        saveCurrentProgress(forceCloud = true)
        val detail = playingDetail ?: return
        if (!isPlayerVisible && currentTab == NavTab.HOME && homeFeedMode) {
            if (detail.episodes.size > 1) {
                isPlayerVisible = true
                playingEpisodeIndex = 1
                showToast("第 1 集已播完，自动续播第 2 集进入正剧")
                startEpisodePlayback(detail, 1, 0L, settings.maxQuality)
            } else {
                scope.launch {
                    val full = withContext(Dispatchers.IO) { runCatching { repo.detail(detail.series) }.getOrNull() }
                    if (full != null && full.episodes.size > 1 && !isPlayerVisible && currentFeedSeries?.id == detail.series.id) {
                        playingDetail = full
                        isPlayerVisible = true
                        playingEpisodeIndex = 1
                        showToast("第 1 集已播完，自动续播第 2 集进入正剧")
                        startEpisodePlayback(full, 1, 0L, settings.maxQuality)
                    } else if (isFeedActive) {
                        nextFeedSeries()
                    }
                }
            }
            return
        }
        if (settings.autoNextEpisode && playingEpisodeIndex + 1 < detail.episodes.size) {
            playingEpisodeIndex += 1
            startEpisodePlayback(detail, playingEpisodeIndex, 0L, settings.maxQuality)
        } else if (settings.autoNextSeries) {
            continueToNextSeries(detail)
        } else {
            showToast("本剧已播放完毕")
        }
    }

    /** 尾集播完或手动切过尾集时：优先零等待命中预缓的下一季/相似题材剧，未命中则即时检索连播。 */
    private fun continueToNextSeries(currentDetail: Detail) {
        val hit = prefetchedNextSeries?.takeIf { it.fromSeriesId == currentDetail.series.id }
        if (hit != null && player.isAvailable) {
            prefetchedNextSeries = null
            prefetchNextSeriesForId = null
            prefetchNextSeriesJob?.cancel()
            prefetchNextSeriesJob = null

            prefetchedNext?.video?.close()
            prefetchedNext = hit.firstEpisode
            prefetchTargetEpisodeId = hit.firstEpisode.episodeId

            playingDetail = hit.detail
            playingEpisodeIndex = 0
            showToast(hit.pick.toastText())
            startEpisodePlayback(hit.detail, 0, 0L, settings.maxQuality)
            return
        }

        clearNextSeriesPrefetch()
        playJob?.cancel()
        playerLoading = true
        playerError = null
        playerStatusText = "正在寻找下一季或相似题材剧…"
        val excluded = buildExcludedSeriesIds(currentDetail.series.id)
        playJob =
            scope.launch {
                val resolved =
                    withContext(Dispatchers.IO) {
                        val pick = nextDramaResolver.resolve(currentDetail.series, excluded) ?: return@withContext null
                        val nextDetail = runCatching { repo.detail(pick.series) }.getOrNull()
                        if (nextDetail != null && nextDetail.episodes.isNotEmpty()) pick to nextDetail else null
                    }
                if (!isPlayerVisible || playingDetail?.series?.id != currentDetail.series.id) return@launch
                if (resolved == null) {
                    playerLoading = false
                    playerStatusText = ""
                    showToast("本剧已播放完毕")
                    return@launch
                }
                val (pick, nextDetail) = resolved
                playingDetail = nextDetail
                playingEpisodeIndex = 0
                showToast(pick.toastText())
                startEpisodePlayback(nextDetail, 0, 0L, settings.maxQuality)
            }
    }

    private fun onPlaybackPlaying() {
        when (playbackOwner) {
            DesktopPlaybackOwner.LIVE -> liveController.onPlayingReady()
            DesktopPlaybackOwner.VOD -> vodController.onPlayingReady()
            DesktopPlaybackOwner.DRAMA -> Unit
        }
    }

    private fun onPlaybackError(msg: String) {
        when (playbackOwner) {
            DesktopPlaybackOwner.VOD -> vodController.onPlaybackError(msg)
            DesktopPlaybackOwner.LIVE -> liveController.onPlaybackError()
            DesktopPlaybackOwner.DRAMA -> playerError = msg
        }
    }

    private fun loadEpisodeComments(seriesId: String, episodeId: String) {
        commentsLoading = true
        scope.launch {
            val res =
                withContext(Dispatchers.IO) {
                    runCatching { publicComments.read(seriesId, episodeId) }
                }
            commentsLoading = false
            res.onSuccess { json ->
                commentsRating = json.optDouble("rating", 0.0)
                episodeComments = parseCommentList(json.optJSONObject("comments"))
                seriesReviews = parseCommentList(json.optJSONObject("reviews"))
            }
        }
    }

    private fun parseCommentList(node: org.json.JSONObject?): List<CommentItem> {
        val arr = node?.optJSONArray("items") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            CommentItem(
                id = o.optString("id"),
                author = o.optString("author").ifBlank { "匿名观众" },
                content = o.optString("content"),
                likes = o.optLong("likes", 0L),
                rating = o.optDouble("rating", 0.0),
            )
        }
    }

    private fun maybeFetchDanmaku() {
        if ((!isPlayerVisible && !isFeedActive) || !settings.danmakuEnabled || danmakuLoading) return
        val detail = playingDetail ?: return
        val epId = detail.episodes.getOrNull(playingEpisodeIndex) ?: return
        val dur = player.durationMs
        if (dur <= 1000L || dur > 86_400_000L) return
        val pos = player.positionMs
        if (loadedDanmakuUntilMs >= dur) return
        if (loadedDanmakuUntilMs > 0L && pos + 15_000L < loadedDanmakuUntilMs) return

        val start = if (loadedDanmakuUntilMs > 0L) loadedDanmakuUntilMs else 0L
        if (start >= dur) return
        danmakuLoading = true
        scope.launch {
            val res =
                withContext(Dispatchers.IO) {
                    runCatching { timedComments.read(detail.series.id, epId, start, dur) }
                }
            danmakuLoading = false
            res.onSuccess { json ->
                if (playingDetail?.series?.id != detail.series.id) return@onSuccess
                val nextMs = json.optLong("nextMS", dur)
                loadedDanmakuUntilMs = maxOf(loadedDanmakuUntilMs, nextMs)
                val arr = json.optJSONArray("items") ?: return@onSuccess
                val existing = danmakuItems.map { it.id }.toHashSet()
                val added = mutableListOf<DanmakuItem>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optString("id")
                    if (id.isBlank() || !existing.add(id)) continue
                    val text = o.optString("text")
                    val time = o.optLong("timeMS", 0L)
                    added += DanmakuItem(id, text, time, (id.hashCode() and 0x7fffffff) % 6)
                }
                if (added.isNotEmpty()) {
                    danmakuItems = (danmakuItems + added).sortedBy { it.timeMs }
                }
            }
        }
    }

    private fun startProgressRecorder() {
        progressSyncJob?.cancel()
        progressSyncJob =
            scope.launch {
                var ticks = 0
                while (isActive) {
                    delay(1000)
                    if (playbackOwner == DesktopPlaybackOwner.VOD) {
                        vodController.onTick(player.positionMs, player.durationMs, player.isPlaying)
                    } else if (playbackOwner == DesktopPlaybackOwner.DRAMA && (isPlayerVisible || isFeedActive) && player.isPlaying) {
                        maybePrefetchNextEpisode()
                        ticks++
                        if (ticks % 3 == 0) {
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
        val pos = player.positionMs
        val dur = player.durationMs
        if (pos <= 1000L && !forceCloud) return

        val now = System.currentTimeMillis()
        val entry =
            LocalHistoryItem(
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
                withContext(Dispatchers.IO) {
                    runCatching { cloudClient.upload(creds, progress, detail.episodes.size) }
                }
            }
        }
    }

    // ==================== 设置更新 ====================

    fun updateSettings(next: DesktopSettings) {
        settings = next
        store.saveSettings(next)
        applyPlaybackRoute(next.playbackRoute)
        player.setRate(next.playbackRate)
        player.setVolumeLevel(next.volume)
    }

    private fun applyPlaybackRoute(routeName: String) {
        val tag = PlaybackRouteTag.entries.firstOrNull { it.name == routeName } ?: PlaybackRouteTag.AUTO
        PlaybackRoutePreference.pinned = tag
    }

    // ==================== 红果账号扫码 / 短信登录与云端同步 ====================

    fun openLoginDialog() {
        showLoginDialog = true
        startQrLogin()
    }

    fun closeLoginDialog() {
        showLoginDialog = false
        qrPollJob?.cancel()
        webLogin?.cancel()
        webLogin = null
        qrImage = null
        loginStatus = ""
        loginBusy = false
    }

    fun startQrLogin() {
        qrPollJob?.cancel()
        webLogin?.cancel()
        val session = WebLogin(repo.http)
        webLogin = session
        qrImage = null
        loginBusy = true
        loginStatus = "正在获取红果扫码二维码…"
        qrPollJob =
            scope.launch {
                val qrRes = withContext(Dispatchers.IO) { runCatching { session.qr() } }
                loginBusy = false
                val qr =
                    qrRes.getOrElse { err ->
                        loginStatus = "获取二维码失败：${err.message}"
                        return@launch
                    }
                qrImage = imageLoader.decodeBytes(qr.image)
                loginStatus = "请打开手机「红果短剧」App 扫一扫确认登录"
                while (isActive && showLoginDialog) {
                    delay(2000)
                    val pollRes = withContext(Dispatchers.IO) { runCatching { session.poll() } }
                    pollRes.onSuccess { done ->
                        if (done) {
                            finishLogin(session)
                            return@launch
                        }
                    }.onFailure { err ->
                        loginStatus = err.message ?: "二维码已失效，请点击刷新"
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
        loginStatus = "正在发送短信验证码…"
        scope.launch {
            val res = withContext(Dispatchers.IO) { runCatching { session.send(cleaned) } }
            loginBusy = false
            res.onSuccess { sent ->
                loginStatus = "验证码已发送至 ${sent.maskedMobile}，请输入验证码"
            }.onFailure { err ->
                loginStatus = err.message ?: "发送验证码失败，建议改用扫码登录"
            }
        }
    }

    fun verifySmsCode(code: String) {
        val session = webLogin
        if (session == null) {
            loginStatus = "请先发送验证码"
            return
        }
        loginBusy = true
        loginStatus = "正在验证登录…"
        scope.launch {
            val res = withContext(Dispatchers.IO) { runCatching { session.verify(code.trim()) } }
            loginBusy = false
            res.onSuccess { creds ->
                applyCredentials(creds)
            }.onFailure { err ->
                loginStatus = err.message ?: "验证码登录失败"
            }
        }
    }

    private suspend fun finishLogin(session: WebLogin) {
        loginBusy = true
        loginStatus = "扫码已确认，正在拉取红果账号资料…"
        val credRes = withContext(Dispatchers.IO) { runCatching { session.credentials() } }
        loginBusy = false
        credRes.onSuccess { creds ->
            applyCredentials(creds)
        }.onFailure { err ->
            loginStatus = err.message ?: "获取登录态失败"
        }
    }

    private suspend fun applyCredentials(creds: AccountCredentials) {
        val profRes = withContext(Dispatchers.IO) { runCatching { cloudClient.profile(creds) } }
        profRes.onSuccess { profile ->
            credentials = creds
            cloudProfile = profile
            store.saveAccount(creds, profile)
            closeLoginDialog()
            showToast("登录成功：${profile.nickname}")
            refreshCloudData()
        }.onFailure { err ->
            loginStatus = err.message ?: "获取账号资料失败"
        }
    }

    fun logout() {
        credentials = null
        cloudProfile = null
        cloudHistory = emptyList()
        cloudFavorites = emptyList()
        cloudOnlineReservations = emptyList()
        cloudUpcomingReservations = emptyList()
        store.saveAccount(null, null)
        showToast("已退出红果账号")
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
                        val profile = cloudClient.profile(creds)
                        val hist = runCatching { cloudClient.history(creds) }.getOrDefault(emptyList())
                        val favs = runCatching { cloudClient.favorites(creds) }.getOrDefault(emptyList())
                        val online = runCatching { cloudClient.reservations(creds, true) }.getOrDefault(emptyList())
                        val upcoming = runCatching { cloudClient.reservations(creds, false) }.getOrDefault(emptyList())
                        CloudSnapshot(profile, hist, favs, online, upcoming)
                    }
                }
            cloudLoading = false
            res.onSuccess { snap ->
                cloudProfile = snap.profile
                cloudHistory = snap.history
                cloudFavorites = snap.favorites
                cloudOnlineReservations = snap.online
                cloudUpcomingReservations = snap.upcoming
                store.saveAccount(creds, snap.profile)
            }.onFailure { err ->
                cloudError = err.message ?: "云端同步失败"
            }
        }
    }

    private fun refreshCloudFavoritesOnly() {
        val creds = credentials ?: return
        scope.launch {
            val favs =
                withContext(Dispatchers.IO) {
                    runCatching { cloudClient.favorites(creds) }.getOrNull()
                }
            if (favs != null) cloudFavorites = favs
        }
    }

    private data class CloudSnapshot(
        val profile: CloudProfile,
        val history: List<CloudProgress>,
        val favorites: List<CloudFavorite>,
        val online: List<CloudReservation>,
        val upcoming: List<CloudReservation>,
    )

    // ==================== 桌面端检查更新 ====================

    fun checkDesktopUpdate(silent: Boolean = false) {
        if (updateChecking) return
        updateChecking = true
        if (!silent) updateStatus = "正在检查桌面版更新…"
        scope.launch {
            val res = withContext(Dispatchers.IO) { runCatching { updater.checkLatest() } }
            updateChecking = false
            res.onSuccess { info ->
                updateInfo = info
                updateStatus =
                    if (info != null) "发现新版 v${info.version}（点击下载更新）"
                    else "已是最新桌面版 v${DesktopBuildConfig.VERSION}"
                if (!silent && info != null) showToast("发现桌面版更新 v${info.version}")
            }.onFailure { err ->
                if (!silent) {
                    updateStatus = "检查更新失败：${err.message}"
                    showToast("检查更新失败")
                }
            }
        }
    }

    @Volatile private var closed = false

    override fun close() {
        if (closed) return
        closed = true
        runCatching { saveCurrentProgress(forceCloud = false) }
        runCatching { vodController.saveProgress(force = true) }
        runCatching { liveController.close() }
        runCatching { pythonSpider.close() }
        clearPrefetch()
        qrPollJob?.cancel()
        playJob?.cancel()
        progressSyncJob?.cancel()
        scope.cancel()
        runCatching { videoServer.close() }
        runCatching { player.close() }
    }
}
