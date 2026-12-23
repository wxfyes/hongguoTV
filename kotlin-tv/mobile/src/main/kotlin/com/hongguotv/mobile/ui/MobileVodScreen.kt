// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.mobile.ui

import android.content.Context
import android.net.Uri
import android.view.ViewGroup
import androidx.annotation.OptIn
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.BookmarkBorder
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.FastForward
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.FullscreenExit
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import com.hongguotv.core.vod.VodCategory
import com.hongguotv.core.vod.VodDetail
import com.hongguotv.core.vod.VodFavoriteEntry
import com.hongguotv.core.vod.VodHistoryEntry
import com.hongguotv.core.vod.VodItem
import com.hongguotv.core.vod.VodPlayResult
import com.hongguotv.core.vod.VodRouteHealthCache
import com.hongguotv.core.vod.VodSkipConfig
import com.hongguotv.core.vod.VodSkipPolicy
import com.hongguotv.mobile.tvbox.MobileTvBoxConfig
import com.hongguotv.mobile.tvbox.MobileTvBoxRuntime
import com.hongguotv.mobile.tvbox.MobileTvBoxSite
import com.hongguotv.mobile.tvbox.MobileWebSniffer
import java.io.Closeable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class MobileVodSubView(val label: String) {
    HALL("影视大厅"),
    HISTORY("观看历史"),
    FAVORITES("影视收藏"),
}

@OptIn(UnstableApi::class)
class MobileVodController(
    private val appContext: Context,
    private val onToast: (String) -> Unit,
) : Closeable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val racePool = Executors.newFixedThreadPool(3) { r ->
        Thread(r, "mobile-vod-race").apply { isDaemon = true }
    }
    private val sniffer = MobileWebSniffer(appContext)
    private val playGen = AtomicInteger(0)
    private val listGen = AtomicInteger(0)
    private var lastPlayResult: VodPlayResult? = null
    private var sniffTriedForCurrent = false
    private var mimeFallbackTriedForCurrent = false
    private var lastAppliedMime: String? = null

    var config by mutableStateOf<MobileTvBoxConfig?>(null)
    var sites by mutableStateOf<List<MobileTvBoxSite>>(emptyList())
    var activeSite by mutableStateOf<MobileTvBoxSite?>(null)
    var categories by mutableStateOf<List<VodCategory>>(emptyList())
    var activeCategoryId by mutableStateOf("")
    var items by mutableStateOf<List<VodItem>>(emptyList())
    var page by mutableIntStateOf(1)
    var hasMore by mutableStateOf(false)
    var loading by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var subView by mutableStateOf(MobileVodSubView.HALL)

    var history by mutableStateOf<List<VodHistoryEntry>>(emptyList())
    var favorites by mutableStateOf<List<VodFavoriteEntry>>(emptyList())

    // --- 影视详情与播放 ---
    var activeItem by mutableStateOf<VodItem?>(null)
    var detail by mutableStateOf<VodDetail?>(null)
    var detailLoading by mutableStateOf(false)
    var detailError by mutableStateOf<String?>(null)
    var routeIndex by mutableIntStateOf(0)
    var episodeIndex by mutableIntStateOf(0)
    var isFullscreen by mutableStateOf(false)
    var fillScreen by mutableStateOf(false)
    var playbackRate by mutableFloatStateOf(1.0f)

    var isPlaying by mutableStateOf(false)
    var isBuffering by mutableStateOf(false)
    var positionMs by mutableLongStateOf(0L)
    var durationMs by mutableLongStateOf(0L)
    var playStatusText by mutableStateOf("")
    var playError by mutableStateOf<String?>(null)
    var isFavorite by mutableStateOf(false)
    var skipConfig by mutableStateOf(VodSkipConfig())

    private var pendingResumeMs: Long = 0L
    private var introAppliedForEpisode = false
    private var outroTriggeredForEpisode = false
    private var triedRoutes = LinkedHashSet<Int>()
    private var lastSavedAt = 0L
    private var loadJob: Job? = null
    private var detailJob: Job? = null
    private var timeoutJob: Job? = null
    private var tickerJob: Job? = null

    val exoPlayer: ExoPlayer by lazy {
        val renderersFactory = DefaultRenderersFactory(appContext).setEnableDecoderFallback(true)
        ExoPlayer.Builder(appContext, renderersFactory).build().apply {
            playWhenReady = true
            addListener(playerListener)
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(playing: Boolean) {
            isPlaying = playing
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            isBuffering = playbackState == Player.STATE_BUFFERING
            if (playbackState == Player.STATE_READY) {
                timeoutJob?.cancel()
                playStatusText = ""
                playError = null
                durationMs = exoPlayer.duration.coerceAtLeast(0L)
                val site = activeSite
                val route = detail?.routes?.getOrNull(routeIndex)
                if (site != null && route != null) {
                    VodRouteHealthCache.markSuccess(site.key, route.flag, 300L)
                }
                if (pendingResumeMs > 3_000L && durationMs > pendingResumeMs + 3_000L) {
                    exoPlayer.seekTo(pendingResumeMs)
                    pendingResumeMs = 0L
                } else if (!introAppliedForEpisode) {
                    val count = detail?.routes?.getOrNull(routeIndex)?.episodes?.size ?: 0
                    val target = VodSkipPolicy.introSeekTargetMs(
                        skip = skipConfig,
                        episodeCount = count,
                        durationMs = durationMs,
                        currentPosMs = exoPlayer.currentPosition.coerceAtLeast(0L),
                        pendingResumeMs = pendingResumeMs,
                    )
                    if (target != null) {
                        introAppliedForEpisode = true
                        exoPlayer.seekTo(target)
                        onToast("已自动跳过片头 ${formatDuration(target)}")
                    }
                }
            } else if (playbackState == Player.STATE_ENDED) {
                playNextEpisode(auto = true)
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            timeoutJob?.cancel()
            val prev = lastPlayResult
            // 9978 去广告本地代理或无后缀 CDN 常返回 m3u8 文本却无 .m3u8 路径后缀，触发 CONTAINER_UNSUPPORTED 时原地切 HLS 重播一次
            if (!mimeFallbackTriedForCurrent && prev != null) {
                if (error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED &&
                    lastAppliedMime != MimeTypes.APPLICATION_M3U8
                ) {
                    mimeFallbackTriedForCurrent = true
                    startMediaPlayback(prev, playGen.get(), forceMime = MimeTypes.APPLICATION_M3U8)
                    return
                }
                if (error.errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED &&
                    lastAppliedMime == MimeTypes.APPLICATION_M3U8 &&
                    prev.url.contains("127.0.0.1")
                ) {
                    mimeFallbackTriedForCurrent = true
                    startMediaPlayback(prev, playGen.get(), forceMime = "")
                    return
                }
            }
            // 若未嗅探过且直接播放失败（例如光影等站返回了网页而非直链导致 PARSING_MANIFEST_MALFORMED），自动 WebView 嗅探兜底一次！
            if (!sniffTriedForCurrent && prev != null && prev.url.startsWith("http") && !prev.url.contains("127.0.0.1")) {
                sniffTriedForCurrent = true
                val ticket = playGen.get()
                playStatusText = "正在网页嗅探真实播放地址…"
                sniffer.sniff(prev.url, prev.headers) { sniffed ->
                    scope.launch {
                        if (ticket != playGen.get()) return@launch
                        if (sniffed != null && sniffed.url.isNotBlank()) {
                            startMediaPlayback(sniffed, ticket)
                        } else {
                            val site = activeSite
                            val route = detail?.routes?.getOrNull(routeIndex)
                            if (site != null && route != null) VodRouteHealthCache.markFailure(site.key, route.flag)
                            if (!tryFallbackNextRoute()) {
                                playError = "播放失败（${error.errorCodeName}），请切换线路或站点"
                                playStatusText = ""
                            }
                        }
                    }
                }
                return
            }
            val site = activeSite
            val route = detail?.routes?.getOrNull(routeIndex)
            if (site != null && route != null) VodRouteHealthCache.markFailure(site.key, route.flag)
            if (!tryFallbackNextRoute()) {
                playError = "播放失败（${error.errorCodeName}），请切换线路或站点"
                playStatusText = ""
            }
        }
    }

    fun ensureLoaded(forceReload: Boolean = false) {
        MobileTvBoxRuntime.ensureInit(appContext)
        refreshLocalLists()
        if (!forceReload && items.isNotEmpty()) return
        loadJob?.cancel()
        loading = true
        error = null
        loadJob = scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val cfg = MobileTvBoxRuntime.loadConfig(forceReload = forceReload)
                    val ordered = MobileTvBoxRuntime.orderedSites(cfg)
                    if (ordered.isEmpty()) error("当前影视源无可用站点")
                    val chosen = MobileTvBoxRuntime.resolveSite(cfg, activeSite?.key) ?: ordered.first()
                    val candidates = listOf(chosen) + ordered.filter { it.isDirectPriority && it.key != chosen.key }.take(2)
                    var pageData: com.hongguotv.core.vod.VodPage? = null
                    var pickedSite = chosen
                    var lastErr: Throwable? = null
                    for (cand in candidates) {
                        try {
                            val p = MobileTvBoxRuntime.siteClient.home(cand, cfg.spider)
                            if (p.items.isNotEmpty() || p.categories.isNotEmpty()) {
                                pageData = p
                                pickedSite = cand
                                break
                            }
                        } catch (t: Throwable) {
                            lastErr = t
                        }
                    }
                    val finalPage = pageData ?: throw (lastErr ?: IllegalStateException("暂无影视数据"))
                    Triple(cfg, ordered to pickedSite, finalPage)
                }
            }
            loading = false
            result.onSuccess { (cfg, pair, pageData) ->
                config = cfg
                sites = pair.first
                activeSite = pair.second
                MobileTvBoxRuntime.store.selectedSiteKey = pair.second.key
                categories = pageData.categories
                activeCategoryId = ""
                items = pageData.items
                page = pageData.page
                hasMore = pageData.hasMore
                error = null
            }.onFailure { err ->
                error = err.message ?: "加载影视大厅失败"
            }
        }
    }

    fun refreshLocalLists() {
        MobileTvBoxRuntime.ensureInit(appContext)
        history = MobileTvBoxRuntime.store.loadHistory()
        favorites = MobileTvBoxRuntime.store.loadFavorites()
    }

    fun switchSite(site: MobileTvBoxSite) {
        activeSite = site
        MobileTvBoxRuntime.store.selectedSiteKey = site.key
        activeCategoryId = ""
        categories = emptyList()
        items = emptyList()
        loadSiteHome(site)
    }

    private fun loadSiteHome(site: MobileTvBoxSite) {
        val cfg = config ?: return
        loadJob?.cancel()
        val ticket = listGen.incrementAndGet()
        loading = true
        error = null
        loadJob = scope.launch {
            val res = withContext(Dispatchers.IO) { runCatching { MobileTvBoxRuntime.siteClient.home(site, cfg.spider) } }
            if (ticket != listGen.get()) return@launch
            loading = false
            res.onSuccess { p ->
                categories = p.categories
                items = p.items
                page = p.page
                hasMore = p.hasMore
                if (p.items.isEmpty() && p.categories.isEmpty()) {
                    error = "站点「${site.name}」返回空内容（部分国内站会拦截 VPN/代理，或受限于 x86 模拟器），可关闭代理重试或切换其他站点"
                }
            }.onFailure { err ->
                error = err.message ?: "加载「${site.name}」失败"
            }
        }
    }

    fun selectCategory(tid: String) {
        if (activeCategoryId == tid && items.isNotEmpty()) return
        activeCategoryId = tid
        val site = activeSite ?: return
        if (tid.isEmpty()) {
            loadSiteHome(site)
            return
        }
        val cfg = config ?: return
        loadJob?.cancel()
        loading = true
        error = null
        items = emptyList()
        loadJob = scope.launch {
            val res = withContext(Dispatchers.IO) { runCatching { MobileTvBoxRuntime.siteClient.category(site, cfg.spider, tid, 1) } }
            loading = false
            res.onSuccess { p ->
                items = p.items
                page = p.page
                hasMore = p.hasMore
            }.onFailure { err ->
                error = err.message ?: "加载分类失败"
            }
        }
    }

    fun loadMore() {
        if (loading || !hasMore || activeCategoryId.isEmpty()) return
        val site = activeSite ?: return
        val cfg = config ?: return
        val nextPage = page + 1
        loading = true
        loadJob = scope.launch {
            val res = withContext(Dispatchers.IO) { runCatching { MobileTvBoxRuntime.siteClient.category(site, cfg.spider, activeCategoryId, nextPage) } }
            loading = false
            res.onSuccess { p ->
                val seen = items.map { it.id }.toHashSet()
                val appended = p.items.filter { seen.add(it.id) }
                items = items + appended
                page = p.page
                hasMore = p.hasMore && appended.isNotEmpty()
            }.onFailure {
                hasMore = false
            }
        }
    }

    fun updateConfigUrl(newUrl: String) {
        MobileTvBoxRuntime.ensureInit(appContext)
        MobileTvBoxRuntime.updateConfigUrl(newUrl)
        activeSite = null
        items = emptyList()
        ensureLoaded(forceReload = true)
    }

    fun openVod(item: VodItem) {
        MobileTvBoxRuntime.ensureInit(appContext)
        activeItem = item
        detail = null
        detailLoading = true
        detailError = null
        playError = null
        playStatusText = "正在获取影片详情…"
        isFullscreen = false
        routeIndex = 0
        episodeIndex = 0
        positionMs = 0L
        durationMs = 0L
        skipConfig = MobileTvBoxRuntime.store.skipConfigFor(item.siteKey, item.id)
        isFavorite = MobileTvBoxRuntime.store.isFavorite(item.siteKey, item.id)
        startTicker()

        detailJob?.cancel()
        detailJob = scope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    val cfg = config ?: MobileTvBoxRuntime.loadConfig(false).also { config = it }
                    val site = cfg.sites.firstOrNull { it.key == item.siteKey }
                        ?: MobileTvBoxRuntime.resolveSite(cfg, item.siteKey)
                        ?: error("未找到站点 ${item.siteName}")
                    site to MobileTvBoxRuntime.siteClient.detail(site, cfg.spider, item.id)
                }
            }
            detailLoading = false
            res.onSuccess { (site, d) ->
                activeSite = site
                detail = d
                if (d.routes.isEmpty()) {
                    detailError = "该站点暂无可播放线路，请尝试换站搜索"
                    playStatusText = ""
                    return@onSuccess
                }
                val hist = MobileTvBoxRuntime.store.historyFor(site.key, d.id)
                val preferredRoute = hist?.let { h ->
                    d.routes.indexOfFirst { it.flag == h.routeFlag }.takeIf { it >= 0 }
                } ?: 0
                val ordered = VodRouteHealthCache.orderedRouteIndices(site.key, d.routes, preferredRoute)
                routeIndex = ordered.first()
                episodeIndex = (hist?.episodeIndex ?: 0).coerceIn(0, d.routes[routeIndex].episodes.lastIndex)
                pendingResumeMs = hist?.positionMs?.takeIf { it > 3_000L } ?: 0L
                triedRoutes.clear()
                raceAndPlayCurrentEpisode(ordered)
            }.onFailure { err ->
                detailError = err.message ?: "获取影片详情失败"
                playStatusText = ""
            }
        }
    }

    fun closeVod() {
        saveProgressNow(force = true)
        playGen.incrementAndGet()
        sniffer.cancel()
        detailJob?.cancel()
        timeoutJob?.cancel()
        tickerJob?.cancel()
        runCatching {
            exoPlayer.stop()
            exoPlayer.clearMediaItems()
        }
        isFullscreen = false
        activeItem = null
        detail = null
        refreshLocalLists()
    }

    fun pauseIfPlaying() {
        runCatching {
            if (exoPlayer.isPlaying) exoPlayer.pause()
        }
    }

    fun selectRoute(idx: Int) {
        val d = detail ?: return
        if (idx !in d.routes.indices) return
        val curPos = exoPlayer.currentPosition.coerceAtLeast(0L)
        routeIndex = idx
        episodeIndex = episodeIndex.coerceIn(0, d.routes[idx].episodes.lastIndex)
        pendingResumeMs = curPos
        triedRoutes.clear()
        playEpisodeDirect(idx, episodeIndex)
    }

    fun selectEpisode(idx: Int) {
        val d = detail ?: return
        val route = d.routes.getOrNull(routeIndex) ?: return
        if (idx !in route.episodes.indices) return
        episodeIndex = idx
        pendingResumeMs = 0L
        triedRoutes.clear()
        playEpisodeDirect(routeIndex, idx)
    }

    fun playNextEpisode(auto: Boolean = false) {
        val d = detail ?: return
        val route = d.routes.getOrNull(routeIndex) ?: return
        if (episodeIndex + 1 < route.episodes.size) {
            if (auto) onToast("自动连播下一集：${route.episodes[episodeIndex + 1].name}")
            selectEpisode(episodeIndex + 1)
        } else if (!auto) {
            onToast("已是最后一集")
        }
    }

    private fun raceAndPlayCurrentEpisode(orderedIndices: List<Int>) {
        val d = detail ?: return
        val site = activeSite ?: return
        val cfg = config ?: return
        val ticket = playGen.incrementAndGet()
        introAppliedForEpisode = false
        outroTriggeredForEpisode = false
        playError = null

        val candidates = orderedIndices.filter { it !in triedRoutes }.take(3)
        if (candidates.isEmpty()) {
            playError = "全部线路均不可用，请换其他站点搜索"
            playStatusText = ""
            return
        }
        if (candidates.size == 1) {
            playEpisodeDirect(candidates.first(), episodeIndex)
            return
        }
        playStatusText = "正在并行优选线路…"
        val won = AtomicBoolean(false)
        val remaining = AtomicInteger(candidates.size)
        candidates.forEach { rIdx ->
            val route = d.routes[rIdx]
            val epIdx = episodeIndex.coerceIn(0, route.episodes.lastIndex)
            val ep = route.episodes[epIdx]
            racePool.execute {
                val t0 = System.currentTimeMillis()
                val res = runCatching { MobileTvBoxRuntime.siteClient.play(site, cfg.spider, route.flag, ep.url, cfg.parses) }.getOrNull()
                if (ticket != playGen.get()) return@execute
                if (res != null && res.url.isNotBlank() && !res.needsSniff && won.compareAndSet(false, true)) {
                    VodRouteHealthCache.markSuccess(site.key, route.flag, System.currentTimeMillis() - t0)
                    scope.launch {
                        if (ticket != playGen.get()) return@launch
                        routeIndex = rIdx
                        episodeIndex = epIdx
                        triedRoutes += rIdx
                        startMediaPlayback(res, ticket)
                    }
                } else {
                    if (res == null) VodRouteHealthCache.markFailure(site.key, route.flag)
                    if (remaining.decrementAndGet() == 0 && won.compareAndSet(false, true)) {
                        scope.launch {
                            if (ticket != playGen.get()) return@launch
                            playEpisodeDirect(candidates.first(), episodeIndex)
                        }
                    }
                }
            }
        }
    }

    private fun playEpisodeDirect(rIdx: Int, epIdx: Int) {
        val d = detail ?: return
        val site = activeSite ?: return
        val cfg = config ?: return
        val route = d.routes.getOrNull(rIdx) ?: return
        val safeEp = epIdx.coerceIn(0, route.episodes.lastIndex)
        val ep = route.episodes[safeEp]
        triedRoutes += rIdx
        introAppliedForEpisode = false
        outroTriggeredForEpisode = false
        sniffTriedForCurrent = false
        mimeFallbackTriedForCurrent = false
        lastAppliedMime = null
        lastPlayResult = null
        sniffer.cancel()
        playError = null
        playStatusText = "正在解析「${route.flag} · ${ep.name}」…"
        val ticket = playGen.incrementAndGet()

        scope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching { MobileTvBoxRuntime.siteClient.play(site, cfg.spider, route.flag, ep.url, cfg.parses) }
            }
            if (ticket != playGen.get()) return@launch
            res.onSuccess { playRes ->
                startMediaPlayback(playRes, ticket)
            }.onFailure { err ->
                VodRouteHealthCache.markFailure(site.key, route.flag)
                if (!tryFallbackNextRoute()) {
                    playError = err.message ?: "解析播放地址失败"
                    playStatusText = ""
                }
            }
        }
    }

    private fun startMediaPlayback(res: VodPlayResult, ticket: Int, forceMime: String? = null) {
        if (ticket != playGen.get()) return
        if (res.needsSniff && !sniffTriedForCurrent) {
            sniffTriedForCurrent = true
            playStatusText = "正在网页嗅探视频地址…"
            sniffer.sniff(res.url, res.headers) { sniffed ->
                scope.launch {
                    if (ticket != playGen.get()) return@launch
                    if (sniffed != null && sniffed.url.isNotBlank()) {
                        mimeFallbackTriedForCurrent = false
                        startMediaPlayback(sniffed, ticket)
                    } else if (!tryFallbackNextRoute()) {
                        playError = "网页嗅探超时，请切换线路或站点"
                        playStatusText = ""
                    }
                }
            }
            return
        }
        lastPlayResult = res
        if (forceMime == null) {
            sniffTriedForCurrent = res.needsSniff
            mimeFallbackTriedForCurrent = false
        }
        playStatusText = "正在缓冲播放…"
        val safeHeaders = LinkedHashMap(com.hongguotv.core.vod.VodUrlUtils.sanitizeHttpHeaders(res.headers))
        val ua = safeHeaders["User-Agent"] ?: safeHeaders["user-agent"] ?: com.hongguotv.core.vod.VodUrlUtils.CHROME_UA
        val okFactory = OkHttpDataSource.Factory(MobileTvBoxRuntime.http)
            .setUserAgent(ua)
            .apply {
                if (safeHeaders.isNotEmpty()) setDefaultRequestProperties(safeHeaders)
            }
        val dataSourceFactory = DefaultDataSource.Factory(appContext, okFactory)
        val mediaSourceFactory = DefaultMediaSourceFactory(dataSourceFactory)
        val trimmedUrl = res.url.trim()
        val mediaItemBuilder = MediaItem.Builder().setUri(Uri.parse(trimmedUrl))
        val lowerUrl = trimmedUrl.lowercase()
        val resolvedMime: String? = when {
            forceMime != null -> forceMime.takeIf { it.isNotEmpty() }
            lowerUrl.contains(".m3u8") ||
                lowerUrl.contains("mpegurl") ||
                lowerUrl.startsWith("data:application/vnd.apple.mpegurl") ||
                lowerUrl.startsWith("data:application/x-mpegurl") ||
                (lowerUrl.contains("127.0.0.1") && (lowerUrl.contains("m3u8") || lowerUrl.contains("do=m3u8") || lowerUrl.contains("type=m3u8"))) ->
                MimeTypes.APPLICATION_M3U8
            lowerUrl.substringBefore('?').endsWith(".mpd") ->
                MimeTypes.APPLICATION_MPD
            else -> null
        }
        lastAppliedMime = resolvedMime
        if (resolvedMime != null) {
            mediaItemBuilder.setMimeType(resolvedMime)
        }
        exoPlayer.setMediaSource(mediaSourceFactory.createMediaSource(mediaItemBuilder.build()))
        exoPlayer.playbackParameters = PlaybackParameters(playbackRate)
        exoPlayer.prepare()
        exoPlayer.playWhenReady = true

        timeoutJob?.cancel()
        timeoutJob = scope.launch {
            delay(9_500L)
            if (ticket == playGen.get() && exoPlayer.playbackState != Player.STATE_READY) {
                val site = activeSite
                val route = detail?.routes?.getOrNull(routeIndex)
                if (site != null && route != null) VodRouteHealthCache.markFailure(site.key, route.flag)
                if (!tryFallbackNextRoute()) {
                    playError = "加载超时，请切换线路或站点"
                    playStatusText = ""
                }
            }
        }
    }

    private fun tryFallbackNextRoute(): Boolean {
        val d = detail ?: return false
        val site = activeSite ?: return false
        val next = VodRouteHealthCache.orderedRouteIndices(site.key, d.routes, routeIndex).firstOrNull { it !in triedRoutes }
            ?: return false
        routeIndex = next
        episodeIndex = episodeIndex.coerceIn(0, d.routes[next].episodes.lastIndex)
        onToast("自动切至可用线路：${d.routes[next].flag}")
        playEpisodeDirect(next, episodeIndex)
        return true
    }

    fun togglePlayPause() {
        if (exoPlayer.isPlaying) exoPlayer.pause() else exoPlayer.play()
    }

    fun seekTo(ms: Long) {
        val clamped = ms.coerceIn(0L, durationMs.coerceAtLeast(1L))
        exoPlayer.seekTo(clamped)
        positionMs = clamped
        if (durationMs > 0L && durationMs - clamped > skipConfig.outroMs + 5_000L) {
            outroTriggeredForEpisode = false
        }
    }

    fun setRate(rate: Float) {
        playbackRate = rate
        exoPlayer.playbackParameters = PlaybackParameters(rate)
        onToast("播放倍速 ${rate}x")
    }

    fun toggleFavorite() {
        val item = activeItem ?: return
        val d = detail
        val added = MobileTvBoxRuntime.store.toggleFavorite(
            VodFavoriteEntry(
                siteKey = activeSite?.key ?: item.siteKey,
                siteName = activeSite?.name ?: item.siteName,
                vodId = d?.id ?: item.id,
                title = d?.title?.ifBlank { item.title } ?: item.title,
                cover = d?.cover?.ifBlank { item.cover } ?: item.cover,
                remarks = d?.remarks?.ifBlank { item.remarks } ?: item.remarks,
                savedAt = System.currentTimeMillis(),
            ),
        )
        isFavorite = added
        refreshLocalLists()
        onToast(if (added) "已加入影视收藏" else "已取消影视收藏")
    }

    fun updateSkipConfig(newConfig: VodSkipConfig) {
        val item = activeItem ?: return
        val siteKey = activeSite?.key ?: item.siteKey
        val vodId = detail?.id ?: item.id
        skipConfig = newConfig
        MobileTvBoxRuntime.store.saveSkipConfig(siteKey, vodId, newConfig)
    }

    private fun startTicker() {
        tickerJob?.cancel()
        tickerJob = scope.launch {
            while (isActive) {
                if (activeItem != null) {
                    val pos = exoPlayer.currentPosition.coerceAtLeast(0L)
                    val dur = exoPlayer.duration.coerceAtLeast(0L)
                    positionMs = pos
                    if (dur > 0L) durationMs = dur
                    val count = detail?.routes?.getOrNull(routeIndex)?.episodes?.size ?: 0
                    if (!outroTriggeredForEpisode && VodSkipPolicy.shouldSkipOutroToNext(skipConfig, episodeIndex, count, dur, pos)) {
                        outroTriggeredForEpisode = true
                        onToast("跳过片尾，自动切下一集")
                        playNextEpisode(auto = false)
                    }
                    if (exoPlayer.isPlaying && System.currentTimeMillis() - lastSavedAt > 6_000L) {
                        saveProgressNow(force = false)
                    }
                }
                delay(1000L)
            }
        }
    }

    private fun saveProgressNow(force: Boolean) {
        val item = activeItem ?: return
        val d = detail ?: return
        val route = d.routes.getOrNull(routeIndex) ?: return
        val ep = route.episodes.getOrNull(episodeIndex) ?: return
        val pos = exoPlayer.currentPosition.coerceAtLeast(0L)
        if (!force && pos < 3_000L) return
        lastSavedAt = System.currentTimeMillis()
        MobileTvBoxRuntime.store.saveHistory(
            VodHistoryEntry(
                siteKey = activeSite?.key ?: item.siteKey,
                siteName = activeSite?.name ?: item.siteName,
                vodId = d.id,
                title = d.title.ifBlank { item.title },
                cover = d.cover.ifBlank { item.cover },
                routeFlag = route.flag,
                episodeName = ep.name,
                episodeIndex = episodeIndex,
                positionMs = pos,
                durationMs = durationMs,
                updatedAt = lastSavedAt,
            ),
        )
    }

    override fun close() {
        saveProgressNow(force = true)
        tickerJob?.cancel()
        timeoutJob?.cancel()
        detailJob?.cancel()
        loadJob?.cancel()
        sniffer.cancel()
        racePool.shutdownNow()
        runCatching { exoPlayer.release() }
        scope.cancel()
    }
}

@Composable
fun MobileVodScreen(
    controller: MobileVodController,
    onLandscapeChange: (Boolean) -> Unit,
) {
    LaunchedEffect(Unit) { controller.ensureLoaded() }
    LaunchedEffect(controller.isFullscreen) { onLandscapeChange(controller.isFullscreen) }

    if (controller.activeItem != null) {
        MobileVodPlayerDetail(controller)
    } else {
        MobileVodHall(controller)
    }
}

@Composable
private fun MobileVodHall(controller: MobileVodController) {
    var showSiteDialog by remember { mutableStateOf(false) }
    var showConfigDialog by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize().background(MobileColors.Bg)) {
        // 顶部栏：站点切换 + 历史/收藏/自定义源/刷新
        Row(
            modifier = Modifier.fillMaxWidth().background(MobileColors.Bar).padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f).clickable { showSiteDialog = true }) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = controller.activeSite?.name ?: "影视大厅",
                        color = MobileColors.TextPrimary,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.width(4.dp))
                    Icon(Icons.Rounded.SwapHoriz, contentDescription = "换站", tint = MobileColors.Accent, modifier = Modifier.size(18.dp))
                }
                Text("共 ${controller.sites.size} 个站点 · 点此切换站点", color = MobileColors.TextMuted, fontSize = 11.sp)
            }
            IconButton(onClick = { showConfigDialog = true }, modifier = Modifier.size(34.dp)) {
                Icon(Icons.Rounded.Link, contentDescription = "配源", tint = MobileColors.TextSecondary, modifier = Modifier.size(20.dp))
            }
            IconButton(onClick = { controller.ensureLoaded(forceReload = true) }, modifier = Modifier.size(34.dp)) {
                Icon(Icons.Rounded.Refresh, contentDescription = "刷新", tint = MobileColors.TextSecondary, modifier = Modifier.size(20.dp))
            }
        }

        // 二级切换：影视大厅 / 观看历史 / 影视收藏
        Row(
            modifier = Modifier.fillMaxWidth().background(MobileColors.Bar).padding(start = 12.dp, end = 12.dp, bottom = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            MobileVodSubView.entries.forEach { tab ->
                val count = when (tab) {
                    MobileVodSubView.HISTORY -> controller.history.size
                    MobileVodSubView.FAVORITES -> controller.favorites.size
                    else -> 0
                }
                MobilePill(
                    text = if (count > 0) "${tab.label}($count)" else tab.label,
                    selected = controller.subView == tab,
                    onClick = {
                        controller.subView = tab
                        controller.refreshLocalLists()
                    },
                )
            }
        }

        if (controller.subView == MobileVodSubView.HALL && controller.categories.isNotEmpty()) {
            Row(
                modifier = Modifier.fillMaxWidth().background(MobileColors.Bg).horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                MobilePill("推荐", selected = controller.activeCategoryId.isEmpty()) { controller.selectCategory("") }
                controller.categories.forEach { cat ->
                    MobilePill(cat.name, selected = controller.activeCategoryId == cat.id) { controller.selectCategory(cat.id) }
                }
            }
        }
        HorizontalDivider(color = MobileColors.Border.copy(alpha = 0.5f))

        when (controller.subView) {
            MobileVodSubView.HISTORY -> {
                if (controller.history.isEmpty()) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text("暂无影视观看记录", color = MobileColors.TextMuted, fontSize = 13.sp)
                    }
                } else {
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(3),
                        contentPadding = PaddingValues(12.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        items(controller.history, key = { "${it.siteKey}_${it.vodId}" }) { h ->
                            VodPosterCard(
                                title = h.title,
                                cover = h.cover,
                                badge = "${h.episodeName} · ${formatDuration(h.positionMs)}",
                                subtitle = h.siteName,
                                onClick = { controller.openVod(VodItem(h.vodId, h.title, h.cover, h.episodeName, h.siteKey, h.siteName)) },
                            )
                        }
                    }
                }
            }
            MobileVodSubView.FAVORITES -> {
                if (controller.favorites.isEmpty()) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text("暂无影视收藏，点进影片可一键收藏", color = MobileColors.TextMuted, fontSize = 13.sp)
                    }
                } else {
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(3),
                        contentPadding = PaddingValues(12.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        items(controller.favorites, key = { "${it.siteKey}_${it.vodId}" }) { f ->
                            VodPosterCard(
                                title = f.title,
                                cover = f.cover,
                                badge = f.remarks,
                                subtitle = f.siteName,
                                onClick = { controller.openVod(VodItem(f.vodId, f.title, f.cover, f.remarks, f.siteKey, f.siteName)) },
                            )
                        }
                    }
                }
            }
            MobileVodSubView.HALL -> {
                val gridState = rememberLazyGridState()
                LaunchedEffect(gridState, controller.items.size, controller.hasMore, controller.loading) {
                    snapshotFlow {
                        val last = gridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
                        last to gridState.layoutInfo.totalItemsCount
                    }.collect { (last, total) ->
                        if (total > 0 && last >= total - 6 && controller.hasMore && !controller.loading) {
                            controller.loadMore()
                        }
                    }
                }
                if (controller.loading && controller.items.isEmpty()) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            CircularProgressIndicator(color = MobileColors.Accent)
                            Spacer(Modifier.height(10.dp))
                            Text("正在加载影视资源…", color = MobileColors.TextSecondary, fontSize = 13.sp)
                        }
                    }
                } else if (controller.error != null && controller.items.isEmpty()) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(24.dp)) {
                            Text(controller.error ?: "加载失败", color = MobileColors.TextSecondary, fontSize = 13.sp)
                            Spacer(Modifier.height(12.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Button(onClick = { controller.ensureLoaded(forceReload = true) }, colors = ButtonDefaults.buttonColors(containerColor = MobileColors.Accent)) { Text("重试") }
                                OutlinedButton(onClick = { showSiteDialog = true }) { Text("切换站点", color = MobileColors.TextPrimary) }
                            }
                        }
                    }
                } else {
                    LazyVerticalGrid(
                        state = gridState,
                        columns = GridCells.Fixed(3),
                        contentPadding = PaddingValues(12.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        if (controller.activeCategoryId.isEmpty() && controller.history.isNotEmpty()) {
                            item(span = { GridItemSpan(3) }) {
                                Column {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Icon(Icons.Rounded.History, contentDescription = null, tint = MobileColors.Gold, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text("最近观看", color = MobileColors.TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                                    }
                                    Spacer(Modifier.height(8.dp))
                                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        items(controller.history.take(20), key = { "rec_${it.siteKey}_${it.vodId}" }) { h ->
                                            Box(Modifier.width(100.dp)) {
                                                VodPosterCard(
                                                    title = h.title,
                                                    cover = h.cover,
                                                    badge = h.episodeName,
                                                    subtitle = formatDuration(h.positionMs),
                                                    onClick = { controller.openVod(VodItem(h.vodId, h.title, h.cover, h.episodeName, h.siteKey, h.siteName)) },
                                                )
                                            }
                                        }
                                    }
                                    Spacer(Modifier.height(10.dp))
                                    Text("更新推荐", color = MobileColors.TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                        items(controller.items, key = { "${it.siteKey}_${it.id}" }) { item ->
                            VodPosterCard(
                                title = item.title,
                                cover = item.cover,
                                badge = item.remarks,
                                subtitle = "",
                                onClick = { controller.openVod(item) },
                            )
                        }
                        if (controller.loading) {
                            item(span = { GridItemSpan(3) }) {
                                Box(Modifier.fillMaxWidth().padding(12.dp), contentAlignment = Alignment.Center) {
                                    CircularProgressIndicator(color = MobileColors.Accent, modifier = Modifier.size(22.dp), strokeWidth = 2.dp)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showSiteDialog) {
        AlertDialog(
            onDismissRequest = { showSiteDialog = false },
            containerColor = MobileColors.Surface,
            title = { Text("切换影视站点 (${controller.sites.size})", color = MobileColors.TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.Bold) },
            text = {
                LazyColumn(modifier = Modifier.height(340.dp)) {
                    items(controller.sites, key = { it.key }) { site ->
                        val selected = site.key == controller.activeSite?.key
                        Row(
                            modifier = Modifier.fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (selected) MobileColors.AccentSoft else Color.Transparent)
                                .clickable {
                                    showSiteDialog = false
                                    controller.switchSite(site)
                                }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = site.name,
                                color = if (selected) MobileColors.Accent else MobileColors.TextPrimary,
                                fontSize = 14.sp,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                                modifier = Modifier.weight(1f),
                            )
                            if (selected) Text("当前", color = MobileColors.Accent, fontSize = 11.sp)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showSiteDialog = false }) { Text("关闭", color = MobileColors.TextSecondary) } },
        )
    }

    if (showConfigDialog) {
        var nameText by remember { mutableStateOf("") }
        var urlText by remember { mutableStateOf("") }
        var savedList by remember { mutableStateOf(MobileTvBoxRuntime.store.loadSavedConfigs()) }
        val activeUrl = MobileTvBoxRuntime.store.tvBoxConfigUrl
        AlertDialog(
            onDismissRequest = { showConfigDialog = false },
            containerColor = MobileColors.Surface,
            title = { Text("多影视源管理（JAR 仓 / Python .py / 苹果 CMS）", color = MobileColors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = nameText,
                        onValueChange = { nameText = it },
                        label = { Text("源名称（可选）", fontSize = 12.sp) },
                        singleLine = true,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = MobileColors.Accent,
                            unfocusedBorderColor = MobileColors.Border,
                            focusedTextColor = MobileColors.TextPrimary,
                            unfocusedTextColor = MobileColors.TextPrimary,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = urlText,
                        onValueChange = { urlText = it },
                        label = { Text("输入新源地址（TVBox 配置或 CMS 接口）", fontSize = 12.sp) },
                        singleLine = true,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = MobileColors.Accent,
                            unfocusedBorderColor = MobileColors.Border,
                            focusedTextColor = MobileColors.TextPrimary,
                            unfocusedTextColor = MobileColors.TextPrimary,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Button(
                        onClick = {
                            val clean = urlText.trim()
                            if (clean.startsWith("http://", true) || clean.startsWith("https://", true)) {
                                MobileTvBoxRuntime.store.addSavedConfig(nameText, clean)
                                savedList = MobileTvBoxRuntime.store.loadSavedConfigs()
                                showConfigDialog = false
                                controller.updateConfigUrl(clean)
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = MobileColors.Accent),
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("添加并立即切换", fontSize = 12.sp) }
                    HorizontalDivider(color = MobileColors.Border.copy(alpha = 0.5f))
                    Text("已保存的影视源（点击即切）：", color = MobileColors.TextSecondary, fontSize = 12.sp)
                    LazyColumn(modifier = Modifier.height(170.dp)) {
                        items(savedList, key = { it.second }) { (label, u) ->
                            val selected = u == activeUrl
                            val isBuiltin = u == com.hongguotv.mobile.tvbox.MobileTvBoxConfigLoader.DEFAULT_CONFIG_URL || u == "builtin://maccms"
                            Row(
                                modifier = Modifier.fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(if (selected) MobileColors.AccentSoft else Color.Transparent)
                                    .clickable {
                                        showConfigDialog = false
                                        controller.updateConfigUrl(u)
                                    }
                                    .padding(horizontal = 8.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = label,
                                        color = if (selected) MobileColors.Accent else MobileColors.TextPrimary,
                                        fontSize = 13.sp,
                                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                                    )
                                    Text(u, color = MobileColors.TextMuted, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                if (!isBuiltin) {
                                    IconButton(
                                        onClick = {
                                            MobileTvBoxRuntime.store.removeSavedConfig(u)
                                            savedList = MobileTvBoxRuntime.store.loadSavedConfigs()
                                        },
                                        modifier = Modifier.size(28.dp),
                                    ) {
                                        Icon(Icons.Rounded.DeleteOutline, contentDescription = "删除", tint = MobileColors.Accent, modifier = Modifier.size(16.dp))
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showConfigDialog = false }) { Text("关闭", color = MobileColors.TextSecondary) } },
        )
    }
}

@Composable
fun VodPosterCard(
    title: String,
    cover: String,
    badge: String,
    subtitle: String,
    onClick: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        Box(
            modifier = Modifier.fillMaxWidth().aspectRatio(0.72f).clip(RoundedCornerShape(8.dp)).background(MobileColors.Surface),
        ) {
            if (cover.startsWith("http")) {
                AsyncImage(model = cover, contentDescription = title, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            }
            if (badge.isNotBlank()) {
                Text(
                    text = badge,
                    color = Color.White,
                    fontSize = 10.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.align(Alignment.BottomEnd)
                        .padding(4.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(Color.Black.copy(alpha = 0.72f))
                        .padding(horizontal = 5.dp, vertical = 2.dp),
                )
            }
        }
        Spacer(Modifier.height(5.dp))
        Text(text = title, color = MobileColors.TextPrimary, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
        if (subtitle.isNotBlank()) {
            Text(text = subtitle, color = MobileColors.TextMuted, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@OptIn(UnstableApi::class)
@Composable
private fun MobileVodPlayerDetail(controller: MobileVodController) {
    var showOverlay by remember { mutableStateOf(true) }
    var showSkipDialog by remember { mutableStateOf(false) }
    var showCenterIcon by remember { mutableStateOf(false) }
    var dragging by remember { mutableStateOf(false) }
    var dragPos by remember { mutableFloatStateOf(0f) }

    LaunchedEffect(showCenterIcon) {
        if (showCenterIcon) {
            delay(900L)
            showCenterIcon = false
        }
    }
    LaunchedEffect(showOverlay, controller.isFullscreen, controller.isPlaying) {
        if (showOverlay && controller.isFullscreen && controller.isPlaying) {
            delay(4_000L)
            showOverlay = false
        }
    }

    val duration = controller.durationMs.coerceAtLeast(1L)
    val item = controller.activeItem
    val detail = controller.detail
    val currentRoute = detail?.routes?.getOrNull(controller.routeIndex)
    val currentEp = currentRoute?.episodes?.getOrNull(controller.episodeIndex)

    Column(Modifier.fillMaxSize().background(MobileColors.Bg)) {
        // 固定 PlayerView 容器：竖屏 16:9，横屏 fillMaxSize，绝不销毁重建 Surface
        Box(
            modifier = (if (controller.isFullscreen) Modifier.fillMaxSize() else Modifier.fillMaxWidth().aspectRatio(16f / 9f))
                .background(Color.Black)
                .pointerInput(controller.isFullscreen) {
                    detectTapGestures(
                        onTap = {
                            controller.togglePlayPause()
                            showCenterIcon = true
                            showOverlay = true
                        },
                        onDoubleTap = {
                            controller.isFullscreen = !controller.isFullscreen
                            showOverlay = true
                        },
                    )
                },
        ) {
            AndroidView(
                factory = { ctx ->
                    PlayerView(ctx).apply {
                        useController = false
                        keepScreenOn = true
                        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                        player = controller.exoPlayer
                    }
                },
                update = { pv ->
                    if (pv.player !== controller.exoPlayer) pv.player = controller.exoPlayer
                    pv.resizeMode = if (controller.fillScreen) AspectRatioFrameLayout.RESIZE_MODE_ZOOM else AspectRatioFrameLayout.RESIZE_MODE_FIT
                },
                modifier = Modifier.fillMaxSize(),
            )

            // 画面中央半透明暂停/播放图标（单机反馈 + 暂停常驻）
            if (!controller.isPlaying || showCenterIcon) {
                Box(
                    modifier = Modifier.align(Alignment.Center)
                        .size(60.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.55f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = if (controller.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                        contentDescription = null,
                        tint = Color.White.copy(alpha = 0.92f),
                        modifier = Modifier.size(36.dp),
                    )
                }
            }

            if (controller.isBuffering || controller.playStatusText.isNotBlank()) {
                Row(
                    modifier = Modifier.align(Alignment.Center)
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color.Black.copy(alpha = 0.72f))
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(color = MobileColors.Accent, modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text(controller.playStatusText.ifBlank { "缓冲中…" }, color = Color.White, fontSize = 12.sp)
                }
            }

            controller.playError?.let { err ->
                Column(
                    modifier = Modifier.align(Alignment.Center)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color.Black.copy(alpha = 0.85f))
                        .padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(err, color = Color(0xFFFF9B9B), fontSize = 12.sp)
                    Spacer(Modifier.height(8.dp))
                    Button(
                        onClick = { controller.selectEpisode(controller.episodeIndex) },
                        colors = ButtonDefaults.buttonColors(containerColor = MobileColors.Accent),
                    ) { Text("重试", fontSize = 12.sp) }
                }
            }

            if (showOverlay) {
                // 顶部控制条
                Row(
                    modifier = Modifier.fillMaxWidth()
                        .align(Alignment.TopCenter)
                        .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.72f), Color.Transparent)))
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = { if (controller.isFullscreen) controller.isFullscreen = false else controller.closeVod() }) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回", tint = Color.White)
                    }
                    Text(
                        text = buildString {
                            append(detail?.title?.ifBlank { item?.title.orEmpty() } ?: item?.title.orEmpty())
                            if (currentEp != null) append(" · ${currentEp.name}")
                        },
                        color = Color.White,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = { showSkipDialog = true }) {
                        Text(
                            text = if (controller.skipConfig.hasAny) "片头${controller.skipConfig.introMs / 1000}s/尾${controller.skipConfig.outroMs / 1000}s" else "跳片头尾",
                            color = MobileColors.Gold,
                            fontSize = 11.sp,
                        )
                    }
                }

                // 底部进度条与全屏按钮
                Column(
                    modifier = Modifier.fillMaxWidth()
                        .align(Alignment.BottomCenter)
                        .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.78f))))
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(formatDuration(if (dragging) dragPos.toLong() else controller.positionMs), color = Color.White, fontSize = 11.sp)
                        Slider(
                            value = if (dragging) dragPos else controller.positionMs.toFloat().coerceIn(0f, duration.toFloat()),
                            onValueChange = { dragging = true; dragPos = it },
                            onValueChangeFinished = { dragging = false; controller.seekTo(dragPos.toLong()) },
                            valueRange = 0f..duration.toFloat(),
                            colors = SliderDefaults.colors(thumbColor = MobileColors.Accent, activeTrackColor = MobileColors.Accent),
                            modifier = Modifier.weight(1f).height(26.dp).padding(horizontal = 6.dp),
                        )
                        Text(formatDuration(controller.durationMs), color = Color.White, fontSize = 11.sp)
                        IconButton(onClick = { controller.playNextEpisode(false) }, modifier = Modifier.size(30.dp)) {
                            Icon(Icons.Rounded.SkipNext, contentDescription = "下集", tint = Color.White, modifier = Modifier.size(20.dp))
                        }
                        IconButton(onClick = { controller.isFullscreen = !controller.isFullscreen }, modifier = Modifier.size(30.dp)) {
                            Icon(
                                imageVector = if (controller.isFullscreen) Icons.Rounded.FullscreenExit else Icons.Rounded.Fullscreen,
                                contentDescription = "全屏",
                                tint = Color.White,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                }
            }
        }

        // 竖屏下方：影片简介、功能操作条、线路选择与选集网格
        if (!controller.isFullscreen) {
            Column(
                modifier = Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = detail?.title?.ifBlank { item?.title.orEmpty() } ?: item?.title.orEmpty(),
                            color = MobileColors.TextPrimary,
                            fontSize = 17.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        val meta = listOfNotNull(
                            controller.activeSite?.name?.takeIf { it.isNotBlank() },
                            detail?.year?.takeIf { it.isNotBlank() },
                            detail?.area?.takeIf { it.isNotBlank() },
                            detail?.remarks?.takeIf { it.isNotBlank() },
                        ).joinToString(" · ")
                        if (meta.isNotBlank()) Text(meta, color = MobileColors.TextSecondary, fontSize = 12.sp)
                    }
                    IconButton(onClick = { controller.toggleFavorite() }) {
                        Icon(
                            imageVector = if (controller.isFavorite) Icons.Rounded.Bookmark else Icons.Rounded.BookmarkBorder,
                            contentDescription = "收藏",
                            tint = if (controller.isFavorite) MobileColors.Gold else MobileColors.TextSecondary,
                        )
                    }
                }

                // 快捷工具条：片头片尾 / 倍速 / 画面比例 / 横屏全屏
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    MobilePill(
                        text = if (controller.skipConfig.hasAny) "跳过片头${controller.skipConfig.introMs / 1000}s / 尾${controller.skipConfig.outroMs / 1000}s" else "设置跳过片头/片尾",
                        selected = controller.skipConfig.hasAny,
                        onClick = { showSkipDialog = true },
                    )
                    listOf(1.0f, 1.25f, 1.5f, 2.0f).forEach { r ->
                        MobilePill("${r}x", selected = controller.playbackRate == r) { controller.setRate(r) }
                    }
                    MobilePill(if (controller.fillScreen) "铺满" else "原比例", selected = controller.fillScreen) {
                        controller.fillScreen = !controller.fillScreen
                    }
                }

                if (controller.detailLoading) {
                    Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(color = MobileColors.Accent)
                    }
                } else if (controller.detailError != null) {
                    Text(controller.detailError ?: "", color = Color(0xFFFF9B9B), fontSize = 13.sp)
                } else if (detail != null) {
                    // 线路切换
                    Text("播放线路 (${detail.routes.size})", color = MobileColors.TextSecondary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        detail.routes.forEachIndexed { idx, r ->
                            MobilePill("${r.flag} (${r.episodes.size})", selected = idx == controller.routeIndex) {
                                controller.selectRoute(idx)
                            }
                        }
                    }

                    // 选集网格
                    val eps = currentRoute?.episodes.orEmpty()
                    Text("选集 (${eps.size})", color = MobileColors.TextSecondary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    val chunked = eps.withIndex().chunked(4)
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        chunked.forEach { row ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                row.forEach { (epIdx, ep) ->
                                    val selected = epIdx == controller.episodeIndex
                                    Box(
                                        modifier = Modifier.weight(1f)
                                            .clip(RoundedCornerShape(8.dp))
                                            .background(if (selected) MobileColors.Accent else MobileColors.Surface)
                                            .border(1.dp, if (selected) MobileColors.Accent else MobileColors.Border, RoundedCornerShape(8.dp))
                                            .clickable { controller.selectEpisode(epIdx) }
                                            .padding(vertical = 9.dp, horizontal = 4.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            text = ep.name,
                                            color = if (selected) Color.White else MobileColors.TextPrimary,
                                            fontSize = 12.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                                repeat(4 - row.size) { Spacer(Modifier.weight(1f)) }
                            }
                        }
                    }

                    if (detail.content.isNotBlank()) {
                        Text("简介", color = MobileColors.TextSecondary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        Text(detail.content, color = MobileColors.TextMuted, fontSize = 12.sp, lineHeight = 18.sp)
                    }
                }
            }
        }
    }

    if (showSkipDialog) {
        val cur = controller.skipConfig
        val pos = controller.positionMs.coerceAtLeast(0L)
        val dur = controller.durationMs.coerceAtLeast(0L)
        val remain = (dur - pos).coerceAtLeast(0L)
        AlertDialog(
            onDismissRequest = { showSkipDialog = false },
            containerColor = MobileColors.Surface,
            title = { Text("跳过片头 / 片尾（按本剧记住）", color = MobileColors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "当前已设：片头 ${formatDuration(cur.introMs)} · 片尾 ${formatDuration(cur.outroMs)}",
                        color = MobileColors.Gold,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Button(
                        onClick = {
                            controller.updateSkipConfig(cur.copy(introMs = pos.coerceIn(0L, 10 * 60_000L)))
                            showSkipDialog = false
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = MobileColors.Accent),
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("设当前进度为片头（${formatDuration(pos)}）", fontSize = 12.sp) }
                    Button(
                        onClick = {
                            if (dur > 60_000L) controller.updateSkipConfig(cur.copy(outroMs = remain.coerceIn(0L, 10 * 60_000L)))
                            showSkipDialog = false
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = MobileColors.Elevated),
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("设当前剩余为片尾（${formatDuration(remain)}）", fontSize = 12.sp) }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = { controller.updateSkipConfig(VodSkipConfig(90_000L, 120_000L)); showSkipDialog = false },
                            modifier = Modifier.weight(1f),
                        ) { Text("90s / 120s", color = MobileColors.TextPrimary, fontSize = 11.sp) }
                        OutlinedButton(
                            onClick = { controller.updateSkipConfig(VodSkipConfig(120_000L, 150_000L)); showSkipDialog = false },
                            modifier = Modifier.weight(1f),
                        ) { Text("120s / 150s", color = MobileColors.TextPrimary, fontSize = 11.sp) }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = { controller.updateSkipConfig(cur.copy(introMs = (cur.introMs + 15_000L).coerceAtMost(600_000L))) },
                            modifier = Modifier.weight(1f),
                        ) { Text("片头 +15s", color = MobileColors.TextPrimary, fontSize = 11.sp) }
                        OutlinedButton(
                            onClick = { controller.updateSkipConfig(cur.copy(outroMs = (cur.outroMs + 15_000L).coerceAtMost(600_000L))) },
                            modifier = Modifier.weight(1f),
                        ) { Text("片尾 +15s", color = MobileColors.TextPrimary, fontSize = 11.sp) }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showSkipDialog = false }) { Text("完成", color = MobileColors.Accent) } },
            dismissButton = {
                TextButton(onClick = { controller.updateSkipConfig(VodSkipConfig()); showSkipDialog = false }) {
                    Text("清除跳过", color = MobileColors.TextMuted)
                }
            },
        )
    }
}
