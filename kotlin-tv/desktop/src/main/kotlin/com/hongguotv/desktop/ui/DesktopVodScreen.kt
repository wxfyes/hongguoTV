// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.desktop.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.BookmarkBorder
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.FullscreenExit
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PictureInPictureAlt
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
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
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
import com.hongguotv.core.vod.MacCmsClient
import com.hongguotv.core.vod.MacCmsConfigImporter
import com.hongguotv.core.vod.MacCmsSite
import com.hongguotv.core.vod.VodCategory
import com.hongguotv.core.vod.VodDetail
import com.hongguotv.core.vod.VodFavoriteEntry
import com.hongguotv.core.vod.VodHistoryEntry
import com.hongguotv.core.vod.VodItem
import com.hongguotv.core.vod.VodRouteHealthCache
import com.hongguotv.core.vod.VodSkipConfig
import com.hongguotv.core.vod.VodSkipPolicy
import com.hongguotv.core.vod.VodUrlUtils
import com.hongguotv.desktop.DesktopPlaybackOwner
import com.hongguotv.desktop.DesktopViewModel
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class DesktopVodSubView(val label: String) {
    HALL("影视大厅"),
    HISTORY("观看历史"),
    FAVORITES("影视收藏"),
}

class DesktopVodController(private val vm: DesktopViewModel) {
    private val client = MacCmsClient(vm.repo.http)
    private val playGen = AtomicInteger(0)
    private val listGen = AtomicInteger(0)

    var sites by mutableStateOf<List<MacCmsSite>>(emptyList())
    var activeSite by mutableStateOf<MacCmsSite?>(null)
    var categories by mutableStateOf<List<VodCategory>>(emptyList())
    var activeCategoryId by mutableStateOf("")
    var items by mutableStateOf<List<VodItem>>(emptyList())
    var page by mutableIntStateOf(1)
    var hasMore by mutableStateOf(false)
    var loading by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var subView by mutableStateOf(DesktopVodSubView.HALL)

    var history by mutableStateOf<List<VodHistoryEntry>>(emptyList())
    var favorites by mutableStateOf<List<VodFavoriteEntry>>(emptyList())

    // --- 详情与播放状态 ---
    var activeItem by mutableStateOf<VodItem?>(null)
    var detail by mutableStateOf<VodDetail?>(null)
    var detailLoading by mutableStateOf(false)
    var detailError by mutableStateOf<String?>(null)
    var routeIndex by mutableIntStateOf(0)
    var episodeIndex by mutableIntStateOf(0)
    var playStatusText by mutableStateOf("")
    var playError by mutableStateOf<String?>(null)
    var isFavorite by mutableStateOf(false)
    var skipConfig by mutableStateOf(VodSkipConfig())

    private var pendingResumeMs: Long = 0L
    private var introApplied = false
    private var outroTriggered = false
    private var triedRoutes = LinkedHashSet<Int>()
    private var lastSavedAt = 0L
    private var loadJob: Job? = null
    private var detailJob: Job? = null

    fun ensureLoaded(forceReload: Boolean = false) {
        rebuildSites()
        refreshLocalLists()
        if (!forceReload && items.isNotEmpty()) return
        val savedKey = vm.store.loadMediaPrefs().optString("vod_site_key", "")
        val chosen = sites.firstOrNull { it.key == savedKey } ?: sites.firstOrNull() ?: return
        switchSite(chosen, force = true)
    }

    private fun rebuildSites() {
        val custom = vm.store.loadCustomVodSites().sortedBy { s ->
            val n = s.name
            when {
                n.contains("🔞") || n.contains("成人") || n.contains("吃瓜") -> 2
                n.contains("听书") || n.contains("音乐") -> 1
                else -> 0
            }
        }
        val normalCustom = custom.filterNot { it.name.contains("🔞") || it.name.contains("成人") || it.name.contains("吃瓜") }
        val adultCustom = custom.filter { it.name.contains("🔞") || it.name.contains("成人") || it.name.contains("吃瓜") }
        sites = (normalCustom + MacCmsClient.DEFAULT_SITES + adultCustom).distinctBy { it.api }
    }

    fun refreshLocalLists() {
        history = vm.store.loadVodHistory()
        favorites = vm.store.loadVodFavorites()
    }

    var importingSources by mutableStateOf(false)

    fun addCustomSiteOrConfig(name: String, inputUrl: String, onDone: () -> Unit = {}) {
        val cleanUrl = inputUrl.trim()
        if (!cleanUrl.startsWith("http://", true) && !cleanUrl.startsWith("https://", true)) {
            vm.showToast("请输入有效的 http:// 或 https:// 地址")
            return
        }
        if (importingSources) return
        importingSources = true
        vm.scope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching { MacCmsConfigImporter.importFromUrl(vm.repo.http, cleanUrl, name.trim()) }
            }
            importingSources = false
            res.onSuccess { imported ->
                if (imported.sites.isEmpty()) {
                    val hint = if (imported.skippedUnsupportedCount > 0) {
                        "该配置中的 ${imported.skippedUnsupportedCount} 个站点均为 Android 加固 JAR，桌面端支持苹果 CMS（type=0/1）与 Python（.py）站点"
                    } else {
                        "未在该链接中解析到可用影视站点"
                    }
                    vm.showToast(hint)
                    return@onSuccess
                }
                val existing = vm.store.loadCustomVodSites()
                val newApis = imported.sites.map { it.api }.toHashSet()
                val merged = (imported.sites + existing.filterNot { it.api in newApis }).take(40)
                vm.store.saveCustomVodSites(merged)
                rebuildSites()
                switchSite(imported.sites.first(), force = true)
                val skipTip = if (imported.skippedUnsupportedCount > 0) "（已跳过 ${imported.skippedUnsupportedCount} 个非 CMS 站）" else ""
                vm.showToast("已成功导入 ${imported.sites.size} 个影视源$skipTip")
                onDone()
            }.onFailure { err ->
                vm.showToast("导入失败：${err.message ?: "请检查链接与网络"}")
            }
        }
    }

    fun removeCustomSite(site: MacCmsSite) {
        if (!site.isCustom) return
        val remaining = vm.store.loadCustomVodSites().filterNot { it.api == site.api }
        vm.store.saveCustomVodSites(remaining)
        rebuildSites()
        if (activeSite?.api == site.api) {
            sites.firstOrNull()?.let { switchSite(it, force = true) }
        }
        vm.showToast("已删除自定义源：${site.name}")
    }

    fun onPlayingReady() {
        if (playStatusText.isNotEmpty()) {
            playStatusText = ""
            val site = activeSite
            val route = detail?.routes?.getOrNull(routeIndex)
            if (site != null && route != null) VodRouteHealthCache.markSuccess(site.key, route.flag, 300L)
        }
    }

    fun removeAllCustomSites() {
        vm.store.saveCustomVodSites(emptyList())
        rebuildSites()
        sites.firstOrNull()?.let { switchSite(it, force = true) }
        vm.showToast("已清空全部自定义源")
    }

    fun switchSite(site: MacCmsSite, force: Boolean = false) {
        if (!force && activeSite?.key == site.key && items.isNotEmpty()) return
        activeSite = site
        vm.store.updateMediaPref("vod_site_key", site.key)
        activeCategoryId = ""
        categories = emptyList()
        items = emptyList()
        loadJob?.cancel()
        val ticket = listGen.incrementAndGet()
        loading = true
        error = null
        loadJob = vm.scope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    if (site.isPythonSpider) vm.pythonSpider.fetchHome(site)
                    else client.fetchHome(site)
                }
            }
            if (ticket != listGen.get()) return@launch
            loading = false
            res.onSuccess { p ->
                categories = p.categories
                items = p.items
                page = p.page
                hasMore = p.hasMore
                if (p.items.isEmpty() && p.categories.isEmpty()) {
                    error = "站点「${site.name}」返回空列表，可能上游已失效或需切换代理状态，可点顶部换其他站点"
                }
            }.onFailure { err ->
                error = err.message ?: "加载「${site.name}」失败，可点击顶部换其他影视站"
            }
        }
    }

    fun selectCategory(tid: String) {
        if (activeCategoryId == tid && items.isNotEmpty()) return
        activeCategoryId = tid
        val site = activeSite ?: return
        if (tid.isEmpty()) {
            switchSite(site, force = true)
            return
        }
        loadJob?.cancel()
        val ticket = listGen.incrementAndGet()
        loading = true
        error = null
        items = emptyList()
        loadJob = vm.scope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    if (site.isPythonSpider) vm.pythonSpider.fetchCategory(site, tid, 1)
                    else client.fetchCategory(site, tid, 1)
                }
            }
            if (ticket != listGen.get()) return@launch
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
        if (loading || !hasMore) return
        val site = activeSite ?: return
        val nextPage = page + 1
        loading = true
        loadJob = vm.scope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    if (site.isPythonSpider) vm.pythonSpider.fetchCategory(site, activeCategoryId, nextPage)
                    else client.fetchCategory(site, activeCategoryId, nextPage)
                }
            }
            loading = false
            res.onSuccess { p ->
                val seen = items.map { it.id }.toHashSet()
                val appended = p.items.filter { seen.add(it.id) }
                items = items + appended
                page = p.page
                hasMore = p.hasMore && appended.isNotEmpty()
            }.onFailure { hasMore = false }
        }
    }

    fun aggregateSearch(keyword: String): List<VodItem> {
        rebuildSites()
        val cmsResults = client.aggregateSearch(sites.filterNot { it.isPythonSpider }, keyword, maxSites = 5)
        val pyResults = mutableListOf<VodItem>()
        for (pySite in sites.filter { it.isPythonSpider }.take(3)) {
            runCatching { pyResults += vm.pythonSpider.searchSite(pySite, keyword, 1) }
        }
        return pyResults + cmsResults
    }

    fun openVod(item: VodItem) {
        rebuildSites()
        vm.claimPlayback(DesktopPlaybackOwner.VOD)
        activeItem = item
        detail = null
        detailLoading = true
        detailError = null
        playError = null
        playStatusText = "正在获取影片详情…"
        routeIndex = 0
        episodeIndex = 0
        skipConfig = vm.store.vodSkipConfigFor(item.siteKey, item.id)
        isFavorite = vm.store.isVodFavorite(item.siteKey, item.id)

        detailJob?.cancel()
        detailJob = vm.scope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    val site = sites.firstOrNull { it.key == item.siteKey }
                        ?: activeSite
                        ?: sites.firstOrNull()
                        ?: error("未找到对应影视站点")
                    val d = if (site.isPythonSpider) vm.pythonSpider.fetchDetail(site, item.id) else client.fetchDetail(site, item.id)
                    site to d
                }
            }
            detailLoading = false
            res.onSuccess { (site, d) ->
                activeSite = site
                detail = d
                if (d.routes.isEmpty()) {
                    detailError = "当前站点暂无可播放线路，可换站搜索"
                    playStatusText = ""
                    return@onSuccess
                }
                val hist = vm.store.vodHistoryFor(site.key, d.id)
                val prefRoute = hist?.let { h -> d.routes.indexOfFirst { it.flag == h.routeFlag }.takeIf { it >= 0 } } ?: 0
                val ordered = VodRouteHealthCache.orderedRouteIndices(site.key, d.routes, prefRoute)
                routeIndex = ordered.first()
                episodeIndex = (hist?.episodeIndex ?: 0).coerceIn(0, d.routes[routeIndex].episodes.lastIndex)
                pendingResumeMs = hist?.positionMs?.takeIf { it > 3_000L } ?: 0L
                triedRoutes.clear()
                playEpisode(routeIndex, episodeIndex)
            }.onFailure { err ->
                detailError = err.message ?: "获取影片详情失败"
                playStatusText = ""
            }
        }
    }

    fun closeVod() {
        saveProgress(force = true)
        playGen.incrementAndGet()
        detailJob?.cancel()
        if (vm.playbackOwner == DesktopPlaybackOwner.VOD) {
            vm.player.stop()
            vm.isFullscreen = false
            vm.isCleanMode = false
        }
        activeItem = null
        detail = null
        refreshLocalLists()
    }

    fun selectRoute(idx: Int) {
        val d = detail ?: return
        if (idx !in d.routes.indices) return
        pendingResumeMs = vm.player.positionMs.coerceAtLeast(0L)
        routeIndex = idx
        episodeIndex = episodeIndex.coerceIn(0, d.routes[idx].episodes.lastIndex)
        triedRoutes.clear()
        playEpisode(idx, episodeIndex)
    }

    fun selectEpisode(idx: Int) {
        val d = detail ?: return
        val r = d.routes.getOrNull(routeIndex) ?: return
        if (idx !in r.episodes.indices) return
        pendingResumeMs = 0L
        episodeIndex = idx
        triedRoutes.clear()
        playEpisode(routeIndex, idx)
    }

    fun playNextEpisode(auto: Boolean = false) {
        val r = detail?.routes?.getOrNull(routeIndex) ?: return
        if (episodeIndex + 1 < r.episodes.size) {
            if (auto) vm.showToast("自动连播下一集：${r.episodes[episodeIndex + 1].name}")
            selectEpisode(episodeIndex + 1)
        } else if (!auto) {
            vm.showToast("已是最后一集")
        }
    }

    fun playPreviousEpisode() {
        if (episodeIndex > 0) selectEpisode(episodeIndex - 1)
        else vm.showToast("已是第一集")
    }

    private fun playEpisode(rIdx: Int, epIdx: Int) {
        val d = detail ?: return
        val site = activeSite ?: return
        val route = d.routes.getOrNull(rIdx) ?: return
        val safeEp = epIdx.coerceIn(0, route.episodes.lastIndex)
        val ep = route.episodes[safeEp]
        routeIndex = rIdx
        episodeIndex = safeEp
        triedRoutes += rIdx
        introApplied = false
        outroTriggered = false
        playError = null
        playStatusText = "正在解析 ${route.flag} · ${ep.name}…"
        val ticket = playGen.incrementAndGet()

        vm.scope.launch {
            val resolved = withContext(Dispatchers.IO) {
                runCatching {
                    if (site.isPythonSpider) {
                        vm.pythonSpider.resolvePlay(site, route.flag, ep.url)
                    } else {
                        val (rawUrl, pipeHeaders) = VodUrlUtils.splitPipeHeaders(ep.url)
                        com.hongguotv.core.vod.VodPlayResult(rawUrl, pipeHeaders, needsSniff = false)
                    }
                }
            }
            if (ticket != playGen.get()) return@launch
            resolved.onFailure { err ->
                VodRouteHealthCache.markFailure(site.key, route.flag)
                if (!tryFallbackNextRoute()) {
                    playError = err.message ?: "解析播放地址失败"
                    playStatusText = ""
                }
            }.onSuccess { playRes ->
                val rawUrl = playRes.url
                val headers = playRes.headers
                if (!rawUrl.startsWith("http://", true) && !rawUrl.startsWith("https://", true)) {
                    VodRouteHealthCache.markFailure(site.key, route.flag)
                    if (!tryFallbackNextRoute()) {
                        playError = "该线路需要网页嗅探，请切换其他线路或站点"
                        playStatusText = ""
                    }
                    return@onSuccess
                }
                playStatusText = "正在缓冲 ${route.flag} · ${ep.name}…"
                val needsLocalProxy = rawUrl.contains(".m3u8", true) ||
                    headers.isNotEmpty() ||
                    rawUrl.startsWith("https://", true)
                val playUrl = if (needsLocalProxy) {
                    vm.videoServer.mountProxyStream(
                        http = vm.repo.http,
                        url = rawUrl,
                        headers = headers,
                        stripM3u8Ads = rawUrl.contains(".m3u8", true),
                    )
                } else {
                    rawUrl
                }
                vm.claimPlayback(DesktopPlaybackOwner.VOD)
                vm.player.play(playUrl, startPositionMs = pendingResumeMs, rate = vm.settings.playbackRate, headers = headers)

                delay(18_000L)
                if (ticket == playGen.get() && vm.playbackOwner == DesktopPlaybackOwner.VOD && !vm.player.isPlaying && vm.player.durationMs <= 0L) {
                    VodRouteHealthCache.markFailure(site.key, route.flag)
                    if (!tryFallbackNextRoute()) {
                        playError = "该线路加载超时，请切换其他线路或站点"
                        playStatusText = ""
                    }
                }
            }
        }
    }

    private fun tryFallbackNextRoute(): Boolean {
        val d = detail ?: return false
        val site = activeSite ?: return false
        val next = VodRouteHealthCache.orderedRouteIndices(site.key, d.routes, routeIndex).firstOrNull { it !in triedRoutes } ?: return false
        vm.showToast("自动切换线路：${d.routes[next].flag}")
        playEpisode(next, episodeIndex.coerceIn(0, d.routes[next].episodes.lastIndex))
        return true
    }

    fun onTick(posMs: Long, durMs: Long, playing: Boolean) {
        if (activeItem == null || vm.playbackOwner != DesktopPlaybackOwner.VOD) return
        if (playing && playStatusText.isNotEmpty()) {
            playStatusText = ""
            val site = activeSite
            val route = detail?.routes?.getOrNull(routeIndex)
            if (site != null && route != null) VodRouteHealthCache.markSuccess(site.key, route.flag, 300L)
        }
        val epCount = detail?.routes?.getOrNull(routeIndex)?.episodes?.size ?: 0
        if (durMs > 0L && !introApplied) {
            val target = VodSkipPolicy.introSeekTargetMs(skipConfig, epCount, durMs, posMs, pendingResumeMs)
            if (target != null) {
                introApplied = true
                vm.player.seekTo(target)
                vm.showToast("已自动跳过片头 ${formatDuration(target)}")
            } else if (posMs > 3_000L) {
                introApplied = true
            }
        }
        if (durMs > 0L && posMs > 0L) {
            if (durMs - posMs > skipConfig.outroMs + 5_000L) outroTriggered = false
            if (!outroTriggered && VodSkipPolicy.shouldSkipOutroToNext(skipConfig, episodeIndex, epCount, durMs, posMs)) {
                outroTriggered = true
                vm.showToast("跳过片尾，自动连播下一集")
                playNextEpisode(auto = false)
            }
        }
        if (playing && System.currentTimeMillis() - lastSavedAt > 6_000L) {
            saveProgress(force = false)
        }
    }

    fun onPlaybackFinished() {
        playNextEpisode(auto = true)
    }

    fun onPlaybackError(msg: String) {
        val site = activeSite
        val route = detail?.routes?.getOrNull(routeIndex)
        if (site != null && route != null) VodRouteHealthCache.markFailure(site.key, route.flag)
        if (!tryFallbackNextRoute()) {
            playError = "$msg，请切换线路或站点"
            playStatusText = ""
        }
    }

    fun toggleFavorite() {
        val item = activeItem ?: return
        val d = detail
        val added = vm.store.toggleVodFavorite(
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
        vm.showToast(if (added) "已加入影视收藏" else "已取消影视收藏")
    }

    fun updateSkipConfig(cfg: VodSkipConfig) {
        val item = activeItem ?: return
        skipConfig = cfg
        vm.store.saveVodSkipConfig(activeSite?.key ?: item.siteKey, detail?.id ?: item.id, cfg)
    }

    fun saveProgress(force: Boolean) {
        val item = activeItem ?: return
        val d = detail ?: return
        val route = d.routes.getOrNull(routeIndex) ?: return
        val ep = route.episodes.getOrNull(episodeIndex) ?: return
        val pos = vm.player.positionMs.coerceAtLeast(0L)
        if (!force && pos < 3_000L) return
        lastSavedAt = System.currentTimeMillis()
        vm.store.saveVodHistory(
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
                durationMs = vm.player.durationMs.coerceAtLeast(0L),
                updatedAt = lastSavedAt,
            ),
        )
    }

    fun currentTitleLabel(): String {
        val d = detail
        val ep = d?.routes?.getOrNull(routeIndex)?.episodes?.getOrNull(episodeIndex)
        return buildString {
            append(d?.title ?: activeItem?.title ?: "影视播放")
            if (ep != null) append(" · ${ep.name}")
        }
    }
}

@Composable
fun DesktopVodScreen(vm: DesktopViewModel) {
    val ctrl = vm.vodController
    LaunchedEffect(Unit) { ctrl.ensureLoaded() }

    if (ctrl.activeItem != null) {
        DesktopVodPlayerView(vm, ctrl)
    } else {
        DesktopVodHallView(vm, ctrl)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DesktopVodHallView(vm: DesktopViewModel, ctrl: DesktopVodController) {
    var showAddDialog by remember { mutableStateOf(false) }
    var showSitePickerDialog by remember { mutableStateOf(false) }
    var expandAllCategories by remember { mutableStateOf(false) }
    val siteScrollState = rememberScrollState()
    val categoryScrollState = rememberScrollState()
    val uiScope = androidx.compose.runtime.rememberCoroutineScope()

    Column(Modifier.fillMaxSize().background(CinemaColors.Bg)) {
        // 顶部站点切换 + 自定义源 + 刷新
        Row(
            modifier = Modifier.fillMaxWidth().background(CinemaColors.Sidebar).padding(horizontal = 20.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("影视点播", color = CinemaColors.TextPrimary, fontSize = 19.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.width(8.dp))
            DesktopVodSubView.entries.forEach { tab ->
                val count = when (tab) {
                    DesktopVodSubView.HISTORY -> ctrl.history.size
                    DesktopVodSubView.FAVORITES -> ctrl.favorites.size
                    else -> 0
                }
                SelectablePill(
                    text = if (count > 0) "${tab.label} ($count)" else tab.label,
                    selected = ctrl.subView == tab,
                    onClick = { ctrl.subView = tab; ctrl.refreshLocalLists() },
                )
            }
            Spacer(Modifier.weight(1f))
            OutlinedButton(onClick = { showSitePickerDialog = true }, shape = RoundedCornerShape(8.dp)) {
                Icon(Icons.Rounded.SwapHoriz, contentDescription = null, modifier = Modifier.size(16.dp), tint = CinemaColors.Gold)
                Spacer(Modifier.width(4.dp))
                Text("切换站点 (${ctrl.sites.size})", color = CinemaColors.Gold, fontSize = 12.sp)
            }
            OutlinedButton(onClick = { showAddDialog = true }, shape = RoundedCornerShape(8.dp)) {
                Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(16.dp), tint = CinemaColors.TextPrimary)
                Spacer(Modifier.width(4.dp))
                Text("添加源", color = CinemaColors.TextPrimary, fontSize = 12.sp)
            }
            IconButton(onClick = { ctrl.ensureLoaded(forceReload = true) }) {
                Icon(Icons.Rounded.Refresh, contentDescription = "刷新", tint = CinemaColors.TextSecondary)
            }
        }

        if (ctrl.subView == DesktopVodSubView.HALL) {
            // 站点横排（自带左右滚动箭头，鼠标点击即可轻松翻看全部站点）
            Row(
                modifier = Modifier.fillMaxWidth().background(CinemaColors.Sidebar).padding(start = 12.dp, end = 12.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(
                    onClick = { uiScope.launch { siteScrollState.animateScrollTo((siteScrollState.value - 360).coerceAtLeast(0)) } },
                    modifier = Modifier.size(28.dp),
                ) {
                    Icon(Icons.Rounded.ChevronLeft, contentDescription = "向左滚动", tint = CinemaColors.TextSecondary)
                }
                Row(
                    modifier = Modifier.weight(1f).desktopHorizontalScroll(siteScrollState),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ctrl.sites.forEach { site ->
                        val label = if (site.isPythonSpider) "${site.name} [PY]" else site.name
                        SelectablePill(label, selected = ctrl.activeSite?.key == site.key) {
                            expandAllCategories = false
                            ctrl.switchSite(site)
                        }
                    }
                }
                IconButton(
                    onClick = { uiScope.launch { siteScrollState.animateScrollTo((siteScrollState.value + 360).coerceAtMost(siteScrollState.maxValue)) } },
                    modifier = Modifier.size(28.dp),
                ) {
                    Icon(Icons.Rounded.ChevronRight, contentDescription = "向右滚动", tint = CinemaColors.TextSecondary)
                }
            }
            if (ctrl.categories.isNotEmpty()) {
                if (expandAllCategories) {
                    Column(
                        modifier = Modifier.fillMaxWidth().background(CinemaColors.Bg).padding(horizontal = 20.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("全部分类 (${ctrl.categories.size})", color = CinemaColors.TextSecondary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            Spacer(Modifier.weight(1f))
                            TextButton(onClick = { expandAllCategories = false }) {
                                Text("收起分类 ▴", color = CinemaColors.Gold, fontSize = 12.sp)
                            }
                        }
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            SelectablePill("最新更新", selected = ctrl.activeCategoryId.isEmpty()) {
                                ctrl.selectCategory("")
                                expandAllCategories = false
                            }
                            ctrl.categories.forEach { c ->
                                SelectablePill(c.name, selected = ctrl.activeCategoryId == c.id) {
                                    ctrl.selectCategory(c.id)
                                    expandAllCategories = false
                                }
                            }
                        }
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth().background(CinemaColors.Bg).padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconButton(
                            onClick = { uiScope.launch { categoryScrollState.animateScrollTo((categoryScrollState.value - 360).coerceAtLeast(0)) } },
                            modifier = Modifier.size(28.dp),
                        ) {
                            Icon(Icons.Rounded.ChevronLeft, contentDescription = "向左滚动分类", tint = CinemaColors.TextSecondary)
                        }
                        Row(
                            modifier = Modifier.weight(1f).desktopHorizontalScroll(categoryScrollState),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            SelectablePill("最新更新", selected = ctrl.activeCategoryId.isEmpty()) { ctrl.selectCategory("") }
                            ctrl.categories.forEach { c ->
                                SelectablePill(c.name, selected = ctrl.activeCategoryId == c.id) { ctrl.selectCategory(c.id) }
                            }
                        }
                        IconButton(
                            onClick = { uiScope.launch { categoryScrollState.animateScrollTo((categoryScrollState.value + 360).coerceAtMost(categoryScrollState.maxValue)) } },
                            modifier = Modifier.size(28.dp),
                        ) {
                            Icon(Icons.Rounded.ChevronRight, contentDescription = "向右滚动分类", tint = CinemaColors.TextSecondary)
                        }
                        if (ctrl.categories.size > 10) {
                            Spacer(Modifier.width(4.dp))
                            SelectablePill("全部(${ctrl.categories.size}) ▾", selected = false) {
                                expandAllCategories = true
                            }
                        }
                    }
                }
            }
        }
        HorizontalDivider(color = CinemaColors.Border.copy(alpha = 0.5f))

        when (ctrl.subView) {
            DesktopVodSubView.HISTORY -> {
                if (ctrl.history.isEmpty()) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text("暂无影视观看记录", color = CinemaColors.TextMuted, fontSize = 14.sp)
                    }
                } else {
                    LazyVerticalGrid(
                        columns = GridCells.Adaptive(minSize = 156.dp),
                        contentPadding = PaddingValues(20.dp),
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        items(ctrl.history, key = { "${it.siteKey}_${it.vodId}" }) { h ->
                            DesktopVodCard(
                                title = h.title,
                                cover = h.cover,
                                badge = "${h.episodeName} · ${formatDuration(h.positionMs)}",
                                subtitle = h.siteName,
                                loader = vm.imageLoader,
                                onClick = { ctrl.openVod(VodItem(h.vodId, h.title, h.cover, h.episodeName, h.siteKey, h.siteName)) },
                            )
                        }
                    }
                }
            }
            DesktopVodSubView.FAVORITES -> {
                if (ctrl.favorites.isEmpty()) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text("暂无影视收藏，点进影片详情可一键收藏", color = CinemaColors.TextMuted, fontSize = 14.sp)
                    }
                } else {
                    LazyVerticalGrid(
                        columns = GridCells.Adaptive(minSize = 156.dp),
                        contentPadding = PaddingValues(20.dp),
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        items(ctrl.favorites, key = { "${it.siteKey}_${it.vodId}" }) { f ->
                            DesktopVodCard(
                                title = f.title,
                                cover = f.cover,
                                badge = f.remarks,
                                subtitle = f.siteName,
                                loader = vm.imageLoader,
                                onClick = { ctrl.openVod(VodItem(f.vodId, f.title, f.cover, f.remarks, f.siteKey, f.siteName)) },
                            )
                        }
                    }
                }
            }
            DesktopVodSubView.HALL -> {
                val gridState = rememberLazyGridState()
                LaunchedEffect(gridState, ctrl.items.size, ctrl.hasMore, ctrl.loading) {
                    snapshotFlow {
                        val last = gridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
                        last to gridState.layoutInfo.totalItemsCount
                    }.collect { (last, total) ->
                        if (total > 0 && last >= total - 6 && ctrl.hasMore && !ctrl.loading) ctrl.loadMore()
                    }
                }
                if (ctrl.loading && ctrl.items.isEmpty()) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(color = CinemaColors.Accent)
                    }
                } else if (ctrl.error != null && ctrl.items.isEmpty()) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(ctrl.error ?: "加载失败", color = CinemaColors.TextSecondary, fontSize = 14.sp)
                            Spacer(Modifier.height(12.dp))
                            Button(onClick = { ctrl.ensureLoaded(forceReload = true) }, colors = ButtonDefaults.buttonColors(containerColor = CinemaColors.Accent)) {
                                Text("重试")
                            }
                        }
                    }
                } else {
                    LazyVerticalGrid(
                        state = gridState,
                        columns = GridCells.Adaptive(minSize = 156.dp),
                        contentPadding = PaddingValues(20.dp),
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        if (ctrl.activeCategoryId.isEmpty() && ctrl.history.isNotEmpty()) {
                            item(span = { GridItemSpan(maxLineSpan) }) {
                                Column {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Icon(Icons.Rounded.History, contentDescription = null, tint = CinemaColors.Gold, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text("最近观看", color = CinemaColors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                                    }
                                    Spacer(Modifier.height(10.dp))
                                    LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                        items(ctrl.history.take(20), key = { "rec_${it.siteKey}_${it.vodId}" }) { h ->
                                            Box(Modifier.width(132.dp)) {
                                                DesktopVodCard(
                                                    title = h.title,
                                                    cover = h.cover,
                                                    badge = h.episodeName,
                                                    subtitle = formatDuration(h.positionMs),
                                                    loader = vm.imageLoader,
                                                    onClick = { ctrl.openVod(VodItem(h.vodId, h.title, h.cover, h.episodeName, h.siteKey, h.siteName)) },
                                                )
                                            }
                                        }
                                    }
                                    Spacer(Modifier.height(14.dp))
                                    Text("最新推荐", color = CinemaColors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                        items(ctrl.items, key = { "${it.siteKey}_${it.id}" }) { item ->
                            DesktopVodCard(
                                title = item.title,
                                cover = item.cover,
                                badge = item.remarks,
                                subtitle = "",
                                loader = vm.imageLoader,
                                onClick = { ctrl.openVod(item) },
                            )
                        }
                    }
                }
            }
        }
    }

    if (showSitePickerDialog) {
        AlertDialog(
            onDismissRequest = { showSitePickerDialog = false },
            containerColor = CinemaColors.Surface,
            title = { Text("全部影视站点（共 ${ctrl.sites.size} 个）", color = CinemaColors.TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.Bold) },
            text = {
                Column(
                    modifier = Modifier.width(540.dp).height(380.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ctrl.sites.chunked(3).forEach { row ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            row.forEach { site ->
                                val selected = site.key == ctrl.activeSite?.key
                                val tag = if (site.isPythonSpider) "PY" else if (site.isCustom) "自定义" else "内置"
                                Column(
                                    modifier = Modifier.weight(1f)
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(if (selected) CinemaColors.AccentSoft else CinemaColors.SurfaceElevated)
                                        .border(1.dp, if (selected) CinemaColors.Accent else CinemaColors.Border, RoundedCornerShape(8.dp))
                                        .clickable {
                                            showSitePickerDialog = false
                                            ctrl.subView = DesktopVodSubView.HALL
                                            ctrl.switchSite(site, force = true)
                                        }
                                        .padding(horizontal = 10.dp, vertical = 8.dp),
                                ) {
                                    Text(
                                        text = site.name,
                                        color = if (selected) CinemaColors.Accent else CinemaColors.TextPrimary,
                                        fontSize = 12.sp,
                                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(tag, color = CinemaColors.TextMuted, fontSize = 10.sp)
                                }
                            }
                            repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showSitePickerDialog = false }) { Text("关闭", color = CinemaColors.TextSecondary) } },
        )
    }

    if (showAddDialog) {
        var siteName by remember { mutableStateOf("") }
        var siteUrl by remember { mutableStateOf("") }
        val customSites = ctrl.sites.filter { it.isCustom }
        AlertDialog(
            onDismissRequest = { showAddDialog = false },
            containerColor = CinemaColors.Surface,
            title = { Text("自定义影视源（支持 MacCMS / Python .py / TVBox JSON）", color = CinemaColors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "支持直接填苹果 CMS 接口、单个 .py 爬虫地址，或贴 TVBox 单仓/多仓 JSON 链接一键导入其中所有 CMS 与 Python (.py) 站点（.py 需本机已装 Python 3）。",
                        color = CinemaColors.TextMuted,
                        fontSize = 12.sp,
                    )
                    OutlinedTextField(
                        value = siteName,
                        onValueChange = { siteName = it },
                        label = { Text("站点名称（批量导入 JSON 时可留空）") },
                        singleLine = true,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = CinemaColors.Accent,
                            unfocusedBorderColor = CinemaColors.Border,
                            focusedTextColor = CinemaColors.TextPrimary,
                            unfocusedTextColor = CinemaColors.TextPrimary,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = siteUrl,
                        onValueChange = { siteUrl = it },
                        label = { Text("苹果 CMS 接口或 TVBox JSON 配置链接") },
                        singleLine = true,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = CinemaColors.Accent,
                            unfocusedBorderColor = CinemaColors.Border,
                            focusedTextColor = CinemaColors.TextPrimary,
                            unfocusedTextColor = CinemaColors.TextPrimary,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (customSites.isNotEmpty()) {
                        HorizontalDivider(color = CinemaColors.Border.copy(alpha = 0.5f))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("已导入的自定义源（${customSites.size}）：", color = CinemaColors.TextSecondary, fontSize = 12.sp, modifier = Modifier.weight(1f))
                            TextButton(onClick = { ctrl.removeAllCustomSites() }) {
                                Text("一键清空", color = CinemaColors.Accent, fontSize = 11.sp)
                            }
                        }
                        Column(
                            modifier = Modifier.fillMaxWidth().height(150.dp).verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            customSites.forEach { cs ->
                                Row(
                                    modifier = Modifier.fillMaxWidth()
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(CinemaColors.SurfaceElevated)
                                        .padding(horizontal = 10.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(cs.name, color = CinemaColors.TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                                        Text(cs.api, color = CinemaColors.TextMuted, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                    IconButton(onClick = { ctrl.removeCustomSite(cs) }, modifier = Modifier.size(28.dp)) {
                                        Icon(Icons.Rounded.DeleteOutline, contentDescription = "删除", tint = CinemaColors.Accent, modifier = Modifier.size(16.dp))
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = !ctrl.importingSources,
                    onClick = { ctrl.addCustomSiteOrConfig(siteName, siteUrl) { showAddDialog = false } },
                    colors = ButtonDefaults.buttonColors(containerColor = CinemaColors.Accent),
                ) { Text(if (ctrl.importingSources) "解析导入中…" else "导入并切换") }
            },
            dismissButton = { TextButton(onClick = { showAddDialog = false }) { Text("关闭", color = CinemaColors.TextSecondary) } },
        )
    }
}

@Composable
fun DesktopVodCard(
    title: String,
    cover: String,
    badge: String,
    subtitle: String,
    loader: com.hongguotv.desktop.ImageLoader,
    onClick: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(CinemaColors.Surface)
            .border(1.dp, CinemaColors.Border.copy(alpha = 0.6f), RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(bottom = 8.dp),
    ) {
        Box(modifier = Modifier.fillMaxWidth().aspectRatio(0.72f).clip(RoundedCornerShape(topStart = 10.dp, topEnd = 10.dp))) {
            NetworkPoster(url = cover, loader = loader, contentDescription = title, modifier = Modifier.fillMaxSize())
            if (badge.isNotBlank()) {
                Text(
                    text = badge,
                    color = Color.White,
                    fontSize = 10.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.align(Alignment.BottomEnd)
                        .padding(6.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(Color.Black.copy(alpha = 0.74f))
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
        }
        Spacer(Modifier.height(7.dp))
        Text(
            text = title,
            color = CinemaColors.TextPrimary,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 8.dp),
        )
        if (subtitle.isNotBlank()) {
            Text(
                text = subtitle,
                color = CinemaColors.TextMuted,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 8.dp),
            )
        }
    }
}

@Composable
private fun DesktopVodPlayerView(vm: DesktopViewModel, ctrl: DesktopVodController) {
    var showSkipDialog by remember { mutableStateOf(false) }
    var dragging by remember { mutableStateOf(false) }
    var dragPos by remember { mutableFloatStateOf(0f) }

    val player = vm.player
    val duration = player.durationMs.coerceAtLeast(1L)
    val detail = ctrl.detail
    val currentRoute = detail?.routes?.getOrNull(ctrl.routeIndex)

    LaunchedEffect(player.isPlaying, player.frame, ctrl.playStatusText) {
        if (vm.playbackOwner == DesktopPlaybackOwner.VOD && player.isPlaying && player.frame != null && ctrl.playStatusText.isNotEmpty()) {
            ctrl.onPlayingReady()
        }
    }

    Row(Modifier.fillMaxSize().background(CinemaColors.Bg)) {
        // 左侧播放大屏
        Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
            // 顶栏（全屏时隐藏）
            if (!vm.isFullscreen) {
                Row(
                    modifier = Modifier.fillMaxWidth().background(CinemaColors.Sidebar).padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = { ctrl.closeVod() }) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回", tint = CinemaColors.TextPrimary)
                    }
                    Text(
                        text = ctrl.currentTitleLabel(),
                        color = CinemaColors.TextPrimary,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = { showSkipDialog = true }) {
                        Text(
                            text = if (ctrl.skipConfig.hasAny) "跳过片头${ctrl.skipConfig.introMs / 1000}s / 尾${ctrl.skipConfig.outroMs / 1000}s" else "设置跳过片头/片尾",
                            color = CinemaColors.Gold,
                            fontSize = 12.sp,
                        )
                    }
                    IconButton(onClick = { ctrl.toggleFavorite() }) {
                        Icon(
                            imageVector = if (ctrl.isFavorite) Icons.Rounded.Bookmark else Icons.Rounded.BookmarkBorder,
                            contentDescription = "收藏",
                            tint = if (ctrl.isFavorite) CinemaColors.Gold else CinemaColors.TextSecondary,
                        )
                    }
                    IconButton(onClick = { vm.enterCleanMode() }) {
                        Icon(Icons.Rounded.PictureInPictureAlt, contentDescription = "纯净置顶小窗", tint = CinemaColors.TextPrimary)
                    }
                }
            }

            // 视频画布（单击暂停/继续，双击切换全屏）
            Box(
                modifier = Modifier.weight(1f).fillMaxWidth().background(Color.Black).pointerInput(Unit) {
                    detectTapGestures(
                        onTap = { player.togglePlayPause() },
                        onDoubleTap = { vm.isFullscreen = !vm.isFullscreen },
                    )
                },
                contentAlignment = Alignment.Center,
            ) {
                val bmp = player.frame
                if (bmp != null) {
                    Image(bitmap = bmp, contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
                }
                if (!player.isPlaying && ctrl.playError == null && ctrl.playStatusText.isBlank()) {
                    Box(
                        modifier = Modifier.size(64.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.55f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(Icons.Rounded.PlayArrow, contentDescription = null, tint = Color.White, modifier = Modifier.size(38.dp))
                    }
                }
                if (player.isBuffering || ctrl.playStatusText.isNotBlank()) {
                    Row(
                        modifier = Modifier.clip(RoundedCornerShape(16.dp)).background(Color.Black.copy(alpha = 0.72f)).padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CircularProgressIndicator(color = CinemaColors.Accent, modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(10.dp))
                        Text(ctrl.playStatusText.ifBlank { "正在缓冲…" }, color = Color.White, fontSize = 13.sp)
                    }
                }
                ctrl.playError?.let { err ->
                    Column(
                        modifier = Modifier.clip(RoundedCornerShape(12.dp)).background(Color.Black.copy(alpha = 0.85f)).padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(err, color = Color(0xFFFF9B9B), fontSize = 13.sp)
                        Spacer(Modifier.height(10.dp))
                        Button(onClick = { ctrl.selectEpisode(ctrl.episodeIndex) }, colors = ButtonDefaults.buttonColors(containerColor = CinemaColors.Accent)) {
                            Text("重试")
                        }
                    }
                }
            }

            // 底部播放控制条
            Row(
                modifier = Modifier.fillMaxWidth().background(CinemaColors.Sidebar).padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                IconButton(onClick = { player.togglePlayPause() }, modifier = Modifier.size(32.dp)) {
                    Icon(if (player.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, contentDescription = "播放/暂停", tint = CinemaColors.TextPrimary)
                }
                IconButton(onClick = { ctrl.playNextEpisode(false) }, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Rounded.SkipNext, contentDescription = "下一集", tint = CinemaColors.TextPrimary)
                }
                Text(formatDuration(if (dragging) dragPos.toLong() else player.positionMs), color = CinemaColors.TextSecondary, fontSize = 12.sp)
                Slider(
                    value = if (dragging) dragPos else player.positionMs.toFloat().coerceIn(0f, duration.toFloat()),
                    onValueChange = { dragging = true; dragPos = it },
                    onValueChangeFinished = { dragging = false; player.seekTo(dragPos.toLong()) },
                    valueRange = 0f..duration.toFloat(),
                    colors = SliderDefaults.colors(thumbColor = CinemaColors.Accent, activeTrackColor = CinemaColors.Accent),
                    modifier = Modifier.weight(1f).height(26.dp),
                )
                Text(formatDuration(player.durationMs), color = CinemaColors.TextSecondary, fontSize = 12.sp)
                listOf(1.0f, 1.25f, 1.5f, 2.0f).forEach { r ->
                    SelectablePill("${r}x", selected = player.playbackRate == r) { player.setRate(r) }
                }
                IconButton(onClick = { vm.isFullscreen = !vm.isFullscreen }, modifier = Modifier.size(32.dp)) {
                    Icon(if (vm.isFullscreen) Icons.Rounded.FullscreenExit else Icons.Rounded.Fullscreen, contentDescription = "全屏", tint = CinemaColors.TextPrimary)
                }
            }
        }

        // 右侧选集与线路面板（全屏隐藏）
        if (!vm.isFullscreen) {
            Column(
                modifier = Modifier.width(300.dp).fillMaxHeight().background(CinemaColors.Sidebar).padding(14.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (ctrl.detailLoading) {
                    Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(color = CinemaColors.Accent)
                    }
                } else if (ctrl.detailError != null) {
                    Text(ctrl.detailError ?: "", color = Color(0xFFFF9B9B), fontSize = 13.sp)
                } else if (detail != null) {
                    Text(detail.title, color = CinemaColors.TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    val meta = listOfNotNull(
                        ctrl.activeSite?.name?.takeIf { it.isNotBlank() },
                        detail.year.takeIf { it.isNotBlank() },
                        detail.area.takeIf { it.isNotBlank() },
                        detail.remarks.takeIf { it.isNotBlank() },
                    ).joinToString(" · ")
                    if (meta.isNotBlank()) Text(meta, color = CinemaColors.TextSecondary, fontSize = 12.sp)

                    Text("播放线路 (${detail.routes.size})", color = CinemaColors.TextSecondary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    Row(modifier = Modifier.desktopHorizontalScroll(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        detail.routes.forEachIndexed { idx, r ->
                            SelectablePill("${r.flag}(${r.episodes.size})", selected = idx == ctrl.routeIndex) { ctrl.selectRoute(idx) }
                        }
                    }

                    val eps = currentRoute?.episodes.orEmpty()
                    Text("选集 (${eps.size})", color = CinemaColors.TextSecondary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        eps.withIndex().chunked(3).forEach { row ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                row.forEach { (epIdx, ep) ->
                                    val selected = epIdx == ctrl.episodeIndex
                                    Box(
                                        modifier = Modifier.weight(1f)
                                            .clip(RoundedCornerShape(6.dp))
                                            .background(if (selected) CinemaColors.Accent else CinemaColors.Surface)
                                            .border(1.dp, if (selected) CinemaColors.Accent else CinemaColors.Border, RoundedCornerShape(6.dp))
                                            .clickable { ctrl.selectEpisode(epIdx) }
                                            .padding(vertical = 8.dp, horizontal = 4.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(ep.name, color = if (selected) Color.White else CinemaColors.TextPrimary, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                                repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                            }
                        }
                    }

                    if (detail.content.isNotBlank()) {
                        Text("简介", color = CinemaColors.TextSecondary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        Text(detail.content, color = CinemaColors.TextMuted, fontSize = 12.sp, lineHeight = 18.sp)
                    }
                }
            }
        }
    }

    if (showSkipDialog) {
        val cur = ctrl.skipConfig
        val pos = player.positionMs.coerceAtLeast(0L)
        val dur = player.durationMs.coerceAtLeast(0L)
        val remain = (dur - pos).coerceAtLeast(0L)
        AlertDialog(
            onDismissRequest = { showSkipDialog = false },
            containerColor = CinemaColors.Surface,
            title = { Text("跳过片头 / 片尾（按本剧记住）", color = CinemaColors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("当前：片头 ${formatDuration(cur.introMs)} · 片尾 ${formatDuration(cur.outroMs)}", color = CinemaColors.Gold, fontSize = 13.sp)
                    Button(
                        onClick = { ctrl.updateSkipConfig(cur.copy(introMs = pos.coerceIn(0L, 600_000L))); showSkipDialog = false },
                        colors = ButtonDefaults.buttonColors(containerColor = CinemaColors.Accent),
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("设当前进度为片头（${formatDuration(pos)}）", fontSize = 12.sp) }
                    Button(
                        onClick = { if (dur > 60_000L) ctrl.updateSkipConfig(cur.copy(outroMs = remain.coerceIn(0L, 600_000L))); showSkipDialog = false },
                        colors = ButtonDefaults.buttonColors(containerColor = CinemaColors.SurfaceElevated),
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("设当前剩余为片尾（${formatDuration(remain)}）", fontSize = 12.sp) }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { ctrl.updateSkipConfig(VodSkipConfig(90_000L, 120_000L)); showSkipDialog = false }, modifier = Modifier.weight(1f)) {
                            Text("90s / 120s", color = CinemaColors.TextPrimary, fontSize = 12.sp)
                        }
                        OutlinedButton(onClick = { ctrl.updateSkipConfig(VodSkipConfig(120_000L, 150_000L)); showSkipDialog = false }, modifier = Modifier.weight(1f)) {
                            Text("120s / 150s", color = CinemaColors.TextPrimary, fontSize = 12.sp)
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { ctrl.updateSkipConfig(cur.copy(introMs = (cur.introMs + 15_000L).coerceAtMost(600_000L))) }, modifier = Modifier.weight(1f)) {
                            Text("片头 +15s", color = CinemaColors.TextPrimary, fontSize = 12.sp)
                        }
                        OutlinedButton(onClick = { ctrl.updateSkipConfig(cur.copy(outroMs = (cur.outroMs + 15_000L).coerceAtMost(600_000L))) }, modifier = Modifier.weight(1f)) {
                            Text("片尾 +15s", color = CinemaColors.TextPrimary, fontSize = 12.sp)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showSkipDialog = false }) { Text("完成", color = CinemaColors.Accent) } },
            dismissButton = { TextButton(onClick = { ctrl.updateSkipConfig(VodSkipConfig()); showSkipDialog = false }) { Text("清除", color = CinemaColors.TextMuted) } },
        )
    }
}
