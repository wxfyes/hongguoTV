// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.tvbox

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.github.catvod.utils.Util
import com.hongguotv.nativeapp.TvStyle
import com.hongguotv.nativeapp.VideoDecoderMode
import com.hongguotv.nativeapp.playbackRenderers
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.Request

/**
 * 进程级影视站点线路健康缓存（10 分钟 TTL）：
 * 记录同一站点下各条线路的近期成功/失败状态与延迟，下次打开同站其他影片时
 * 自动优先挑近期秒播的线路、把已知坏线沉底避坑，不再傻等坏线路超时！
 */
internal object VodRouteHealthCache {
    private const val TTL_MS = 10 * 60 * 1000L
    private data class Entry(val ok: Boolean, val latencyMs: Long, val at: Long)
    private val cache = ConcurrentHashMap<String, Entry>()

    private fun key(siteKey: String, flag: String) = "$siteKey::$flag"

    fun markSuccess(siteKey: String, flag: String, latencyMs: Long = 300L) {
        if (siteKey.isBlank() || flag.isBlank()) return
        cache[key(siteKey, flag)] = Entry(true, latencyMs, System.currentTimeMillis())
    }

    fun markFailure(siteKey: String, flag: String) {
        if (siteKey.isBlank() || flag.isBlank()) return
        cache[key(siteKey, flag)] = Entry(false, 9999L, System.currentTimeMillis())
    }

    /** 按「近期成功(快→慢) > 未知(原顺序) > 近期失败」排序候选线路索引。 */
    fun orderedRouteIndices(siteKey: String, routes: List<VodRoute>, preferredIndex: Int = 0): List<Int> {
        val now = System.currentTimeMillis()
        return routes.indices.sortedWith(
            compareBy<Int> { idx ->
                val e = cache[key(siteKey, routes[idx].flag)]?.takeIf { now - it.at <= TTL_MS }
                when {
                    e == null -> 1
                    e.ok -> 0
                    else -> 2
                }
            }.thenBy { idx ->
                val e = cache[key(siteKey, routes[idx].flag)]?.takeIf { now - it.at <= TTL_MS }
                if (e != null && e.ok) e.latencyMs else Long.MAX_VALUE
            }.thenBy { idx ->
                if (idx == preferredIndex) -1 else idx
            },
        )
    }

    fun clear() = cache.clear()
}

/** 纯逻辑判断：是否应对当前集执行跳过片头或跳过片尾（兼顾单测验证与防误跳保护）。 */
internal object VodSkipPolicy {
    private const val MIN_SKIP_MS = 3_000L
    private const val MIN_BODY_MS = 60_000L

    fun introSeekTargetMs(
        skip: VodSkipConfig,
        episodeCount: Int,
        durationMs: Long,
        currentPosMs: Long,
        pendingResumeMs: Long,
    ): Long? {
        if (episodeCount <= 1 || skip.introMs < MIN_SKIP_MS) return null
        if (pendingResumeMs > MIN_SKIP_MS) return null
        if (durationMs <= skip.introMs + skip.outroMs + MIN_BODY_MS) return null
        if (currentPosMs >= skip.introMs - 2_000L) return null
        return skip.introMs
    }

    fun shouldSkipOutroToNext(
        skip: VodSkipConfig,
        episodeIndex: Int,
        episodeCount: Int,
        durationMs: Long,
        currentPosMs: Long,
    ): Boolean {
        if (episodeCount <= 1 || episodeIndex + 1 >= episodeCount) return false
        if (skip.outroMs < MIN_SKIP_MS) return false
        if (durationMs <= skip.introMs + skip.outroMs + MIN_BODY_MS) return false
        return currentPosMs > skip.introMs && (durationMs - currentPosMs) <= skip.outroMs
    }
}

/**
 * 主流电视点播详情 + 全屏播放器 Activity：
 * - 详情态：左上 16:9 实时小窗自动预览播放（聚焦按 OK 无缝放大全屏不中断）+ 右侧详情/快捷操作 + 下方选线路与选集；
 * - 全屏态：←/→ 键随时直接快退/快进（带底部进度条与居中提示，绝不抢焦点），OK 键暂停/继续，
 *   ↓ 键或菜单键呼出底部操作栏（切换线路/上下集/软硬解/返回小窗），返回键无缝缩回小窗继续播放。
 */
@OptIn(UnstableApi::class)
class VodPlayerActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "hongguotv-vod-detail").apply { isDaemon = true }
    }
    private val racePool = Executors.newFixedThreadPool(3) { r ->
        Thread(r, "hongguotv-vod-route-race").apply { isDaemon = true }
    }
    private val probeHttp by lazy {
        TvBoxEngine.http.newBuilder()
            .connectTimeout(2000, TimeUnit.MILLISECONDS)
            .readTimeout(2500, TimeUnit.MILLISECONDS)
            .callTimeout(3200, TimeUnit.MILLISECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }
    private lateinit var sniffer: WebSniffer
    private var player: ExoPlayer? = null
    private var decoderMode: VideoDecoderMode = VideoDecoderMode.AUTOMATIC

    private var siteKey: String = ""
    private var siteName: String = ""
    private var vodId: String = ""
    private var fallbackTitle: String = ""
    private var fallbackCover: String = ""

    private var site: TvBoxSite? = null
    private var detail: VodDetail? = null
    private var selectedRouteIndex = 0
    private var playingEpisodeIndex = 0
    private var activeRouteIndex = -1
    private var activeEpisodeIndex = -1
    private var pendingSeekMs = 0L
    private var fullScreenMode = false
    private var menuOpen = false
    private var playTicket = 0
    private var autoRouteFailoverCount = 0
    private var skipConfig: VodSkipConfig = VodSkipConfig()
    private var introAppliedForEpisode = false
    private var outroTriggeredForEpisode = false

    // 唯一固定挂载的播放器容器（小窗 <-> 全屏仅调整坐标与宽高，永不 detach 破坏 Android 6.0 Surface）
    private lateinit var playerSurfaceHost: FrameLayout
    private lateinit var playerView: PlayerView
    private lateinit var smallPlayerBox: FrameLayout
    private lateinit var surfaceStatus: TextView
    private lateinit var smallPlayerHint: TextView

    // 详情页视图
    private lateinit var root: FrameLayout
    private lateinit var detailView: LinearLayout
    private lateinit var detailTitle: TextView
    private lateinit var detailMeta: TextView
    private lateinit var detailDesc: TextView
    private lateinit var detailStatus: TextView
    private lateinit var routeRow: LinearLayout
    private lateinit var episodeGrid: LinearLayout
    private lateinit var fullScreenBtn: TextView
    private lateinit var favoriteBtn: TextView
    private lateinit var skipMenuBtn: TextView

    // 全屏浮层视图（透明覆盖在 playerSurfaceHost 之上，承载进度条、快进提示与操作栏）
    private lateinit var fullLayer: FrameLayout
    private lateinit var seekOverlay: TextView
    private lateinit var progressPanel: LinearLayout
    private lateinit var hudTitle: TextView
    private lateinit var hudProgressBar: ProgressBar
    private lateinit var hudTimeText: TextView
    private lateinit var hudTipText: TextView
    private lateinit var menuBar: LinearLayout

    private val hideProgressTask = Runnable {
        if (!menuOpen && player?.isPlaying == true) progressPanel.visibility = View.GONE
    }
    private val hideSeekOverlayTask = Runnable { seekOverlay.visibility = View.GONE }
    private val connectTimeoutTask = Runnable {
        if (player?.playbackState != Player.STATE_READY) {
            val route = detail?.routes?.getOrNull(selectedRouteIndex)
            if (route != null) VodRouteHealthCache.markFailure(siteKey, route.flag)
            if (!tryAutoNextRoute("连接超时")) {
                showBothStatus("线路连接超时，可按↓/菜单键「切换线路」或返回换其他站点")
                if (fullScreenMode) openMenuBar()
            }
        }
    }
    private val progressTicker = object : Runnable {
        override fun run() {
            updateHudProgress()
            checkAutoSkipOutro()
            main.postDelayed(this, 1000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        TvBoxEngine.ensureInit(this, this)
        sniffer = WebSniffer(this)

        siteKey = intent.getStringExtra("siteKey").orEmpty()
        siteName = intent.getStringExtra("siteName").orEmpty()
        vodId = intent.getStringExtra("vodId").orEmpty()
        fallbackTitle = intent.getStringExtra("title").orEmpty()
        fallbackCover = intent.getStringExtra("cover").orEmpty()

        if (siteKey.isBlank() || vodId.isBlank()) {
            finish()
            return
        }
        skipConfig = TvBoxEngine.store.skipConfigFor(siteKey, vodId)

        buildUi()
        loadDetail()
    }

    private fun buildUi() {
        root = FrameLayout(this).apply { setBackgroundColor(TvStyle.background) }

        playerView = PlayerView(this).apply {
            useController = false
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            keepScreenOn = true
            isFocusable = false
        }

        // ==================== 详情态（左小窗 + 右简介 + 下选源/选集） ====================
        detailView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(26), dp(20), dp(26), dp(16))
        }

        // 上半区：左小窗播放器 + 右侧详情信息
        val topSplit = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }

        smallPlayerBox = FrameLayout(this).apply {
            isFocusable = true
            isClickable = true
            setPadding(dp(3), dp(3), dp(3), dp(3))
        }
        surfaceStatus = TextView(this).apply {
            text = "准备播放…"
            textSize = 14f
            setTextColor(Color.WHITE)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = TvStyle.shape(this@VodPlayerActivity, 0xCC0D1117.toInt(), radius = 10)
        }
        smallPlayerHint = TextView(this).apply {
            text = "按确认键全屏播放"
            textSize = 11f
            setTextColor(Color.WHITE)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            setBackgroundColor(0xB8000000.toInt())
        }
        fun paintSmallBox(focused: Boolean) {
            smallPlayerBox.background = TvStyle.shape(
                this,
                Color.BLACK,
                border = if (focused) TvStyle.accent else TvStyle.outline,
                radius = 10,
            )
            smallPlayerHint.text = if (focused) "★ 按确认键进入全屏" else "移至画面按 OK 全屏"
            smallPlayerHint.setBackgroundColor(if (focused) TvStyle.accent else 0xB8000000.toInt())
        }
        paintSmallBox(false)
        smallPlayerBox.setOnFocusChangeListener { _, focused -> paintSmallBox(focused) }
        smallPlayerBox.setOnClickListener { enterFullScreen() }
        smallPlayerBox.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (!fullScreenMode) syncPlayerHostBounds()
        }

        // 右侧详情栏
        val rightInfo = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        detailTitle = TextView(this).apply {
            text = fallbackTitle.ifBlank { "影视详情" }
            textSize = 22f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(TvStyle.text)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        detailMeta = TextView(this).apply {
            text = "来源：$siteName"
            textSize = 12f
            setTextColor(TvStyle.muted)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        detailDesc = TextView(this).apply {
            textSize = 12f
            maxLines = 4
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(0xFFC5D0DE.toInt())
        }
        val rightButtons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        fullScreenBtn = pill("全屏播放", accent = true) { enterFullScreen() }
        favoriteBtn = pill(if (TvBoxEngine.store.isFavorite(siteKey, vodId)) "★ 已收藏" else "☆ 收藏") {
            toggleFavorite()
        }
        val routeSwitchBtn = pill("换线路") { switchNextRoute() }
        val decoderBtn = pill("软/硬解") { toggleDecoderMode() }
        val backBtn = pill("返回") { finish() }
        listOf(fullScreenBtn, favoriteBtn, routeSwitchBtn, decoderBtn, backBtn).forEachIndexed { idx, btn ->
            rightButtons.addView(btn, LinearLayout.LayoutParams(-2, -2).apply { if (idx < 4) rightMargin = dp(8) })
        }

        rightInfo.addView(detailTitle, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
        rightInfo.addView(detailMeta, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        rightInfo.addView(detailDesc, LinearLayout.LayoutParams(-1, 0, 1f).apply { bottomMargin = dp(10) })
        rightInfo.addView(rightButtons, LinearLayout.LayoutParams(-1, -2))

        topSplit.addView(smallPlayerBox, LinearLayout.LayoutParams(0, dp(220), 46f).apply { rightMargin = dp(18) })
        topSplit.addView(rightInfo, LinearLayout.LayoutParams(0, dp(220), 54f))
        detailView.addView(topSplit, LinearLayout.LayoutParams(-1, dp(220)).apply { bottomMargin = dp(12) })

        // 下半区：线路选择行 + 选集网格
        routeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val routeScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isFocusable = false
            addView(routeRow)
        }
        detailView.addView(routeScroll, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })

        detailStatus = TextView(this).apply {
            text = "正在拉取影片详情与播放线路…"
            textSize = 14f
            setTextColor(TvStyle.muted)
            setPadding(0, dp(8), 0, dp(8))
        }
        detailView.addView(detailStatus, LinearLayout.LayoutParams(-1, -2))

        episodeGrid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val epScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            isFocusable = false
            addView(episodeGrid)
        }
        detailView.addView(epScroll, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(detailView, FrameLayout.LayoutParams(-1, -1))

        // ==================== 唯一固定播放器容器（永不 removeView，彻底杜绝 Android 6.0 切全屏画面卡死） ====================
        playerSurfaceHost = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            isFocusable = false
            isClickable = false
        }
        playerSurfaceHost.addView(playerView, FrameLayout.LayoutParams(-1, -1))
        playerSurfaceHost.addView(surfaceStatus, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        playerSurfaceHost.addView(
            smallPlayerHint,
            FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply {
                setMargins(dp(6), 0, dp(6), dp(6))
            },
        )
        root.addView(playerSurfaceHost, FrameLayout.LayoutParams(dp(360), dp(214)))

        // ==================== 全屏浮层（透明背景，叠在 playerSurfaceHost 之上） ====================
        fullLayer = FrameLayout(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            visibility = View.GONE
        }

        seekOverlay = TextView(this).apply {
            textSize = 22f
            setTextColor(Color.WHITE)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(dp(24), dp(12), dp(24), dp(12))
            background = TvStyle.shape(this@VodPlayerActivity, 0xD00D1117.toInt(), border = TvStyle.accent, radius = 12)
            visibility = View.GONE
        }
        fullLayer.addView(
            seekOverlay,
            FrameLayout.LayoutParams(-2, -2, Gravity.CENTER_HORIZONTAL or Gravity.TOP).apply {
                topMargin = dp(48)
            },
        )

        // 底部进度条面板 + 按需展开的操作按钮栏（不展开时绝不拦截左右键快进！）
        progressPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(28), dp(14), dp(28), dp(18))
            setBackgroundColor(0xD80D1117.toInt())
            visibility = View.GONE
        }
        hudTitle = TextView(this).apply {
            textSize = 17f
            setTextColor(Color.WHITE)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        hudProgressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progress = 0
            isFocusable = false
        }
        val timeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        hudTimeText = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.WHITE)
        }
        hudTipText = TextView(this).apply {
            text = "←/→ 快退快进  |  确认键 暂停/继续  |  ↓/菜单键 更多功能  |  返回 缩回小窗"
            textSize = 12f
            setTextColor(0xFFB8C4D4.toInt())
            gravity = Gravity.END
        }
        timeRow.addView(hudTimeText, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(12) })
        timeRow.addView(hudTipText, LinearLayout.LayoutParams(0, -2, 1f))

        menuBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }
        menuBar.addView(pill("暂停/继续") { togglePlayPause() }, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(10) })
        menuBar.addView(pill("上一集") { stepEpisode(-1) }, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(10) })
        menuBar.addView(pill("下一集") { stepEpisode(1) }, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(10) })
        skipMenuBtn = pill(skipMenuLabel()) { showSkipConfigDialog() }
        menuBar.addView(skipMenuBtn, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(10) })
        menuBar.addView(pill("切换线路") { switchNextRoute() }, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(10) })
        menuBar.addView(pill("软/硬解切换") { toggleDecoderMode() }, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(10) })
        menuBar.addView(pill("缩回小窗选集") { exitFullScreen() }, LinearLayout.LayoutParams(-2, -2))

        progressPanel.addView(hudTitle, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
        progressPanel.addView(hudProgressBar, LinearLayout.LayoutParams(-1, dp(8)).apply { bottomMargin = dp(6) })
        progressPanel.addView(timeRow, LinearLayout.LayoutParams(-1, -2))
        progressPanel.addView(menuBar, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })

        fullLayer.addView(progressPanel, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        root.addView(fullLayer, FrameLayout.LayoutParams(-1, -1))

        setContentView(root)
    }

    private fun loadDetail() {
        worker.execute {
            try {
                val cfg = TvBoxEngine.loadConfig(forceReload = false)
                val targetSite = cfg.sites.firstOrNull { it.key == siteKey }
                    ?: throw IllegalStateException("找不到站点 $siteKey")
                val loaded = TvBoxEngine.siteClient.detail(targetSite, cfg.spider, vodId)
                val history = TvBoxEngine.store.historyFor(siteKey, vodId)
                main.post {
                    if (isDestroyed) return@post
                    site = targetSite
                    detail = loaded
                    if (loaded.title.isNotBlank()) detailTitle.text = loaded.title
                    val metaParts = listOfNotNull(
                        "来源：${targetSite.name}",
                        loaded.year.takeIf { it.isNotBlank() },
                        loaded.area.takeIf { it.isNotBlank() },
                        loaded.typeName.takeIf { it.isNotBlank() },
                        loaded.remarks.takeIf { it.isNotBlank() },
                    )
                    detailMeta.text = metaParts.joinToString(" · ")
                    detailDesc.text = buildString {
                        if (loaded.actor.isNotBlank()) append("主演：${loaded.actor}\n")
                        append(loaded.content.ifBlank { "暂无简介" })
                    }
                    if (loaded.routes.isEmpty()) {
                        detailStatus.visibility = View.VISIBLE
                        detailStatus.text = "该影片暂无可播放线路（可能是需要网盘授权的源），请返回切换其他免登录直连站点。"
                        surfaceStatus.text = "暂无可播线路"
                        return@post
                    }
                    detailStatus.visibility = View.GONE
                    val historyRouteIdx = history?.let { h ->
                        loaded.routes.indexOfFirst { it.flag == h.routeFlag }.takeIf { it >= 0 }
                    } ?: 0
                    val orderedCandidates = VodRouteHealthCache.orderedRouteIndices(targetSite.key, loaded.routes, historyRouteIdx)
                    selectedRouteIndex = orderedCandidates.first()
                    val eps = loaded.routes[selectedRouteIndex].episodes
                    playingEpisodeIndex = (history?.episodeIndex ?: 0).coerceIn(0, eps.lastIndex)
                    pendingSeekMs = history?.positionMs ?: 0L
                    renderRoutes()
                    renderEpisodes()
                    smallPlayerBox.requestFocus()
                    // 若影片有多条线路，自动并行预解析前 3 条优选线路竞速秒播，彻底告别死等坏接口！
                    if (loaded.routes.size > 1) {
                        startEpisodeWithRouteRace(playingEpisodeIndex, resume = true, candidateOrder = orderedCandidates)
                    } else {
                        startEpisode(playingEpisodeIndex, resume = true, enterFull = false)
                    }
                }
            } catch (e: Throwable) {
                main.post {
                    if (isDestroyed) return@post
                    detailStatus.visibility = View.VISIBLE
                    detailStatus.text = "获取影片详情失败：${e.message ?: "请返回重试或换站点"}"
                    surfaceStatus.text = "加载失败"
                }
            }
        }
    }

    private fun renderRoutes(focusSelected: Boolean = false) {
        routeRow.removeAllViews()
        val routes = detail?.routes.orEmpty()
        var selectedChip: View? = null
        routes.forEachIndexed { idx, route ->
            val chip = pill("${route.flag} (${route.episodes.size})", selected = idx == selectedRouteIndex) {
                if (selectedRouteIndex != idx) {
                    saveProgress()
                    pendingSeekMs = player?.currentPosition ?: pendingSeekMs
                    selectedRouteIndex = idx
                    autoRouteFailoverCount = 0
                    val eps = routes[idx].episodes
                    playingEpisodeIndex = playingEpisodeIndex.coerceIn(0, eps.lastIndex)
                    renderRoutes(focusSelected = !fullScreenMode)
                    renderEpisodes()
                    startEpisode(playingEpisodeIndex, resume = true, enterFull = fullScreenMode)
                }
            }
            if (idx == selectedRouteIndex) selectedChip = chip
            routeRow.addView(chip, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(8) })
        }
        if (focusSelected) selectedChip?.post { selectedChip?.requestFocus() }
    }

    private fun renderEpisodes(focusIndex: Int = -1) {
        episodeGrid.removeAllViews()
        val eps = detail?.routes?.getOrNull(selectedRouteIndex)?.episodes.orEmpty()
        val cols = 6
        var row: LinearLayout? = null
        var targetBtn: View? = null
        eps.forEachIndexed { idx, ep ->
            if (idx % cols == 0) {
                row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                episodeGrid.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
            }
            val isPlaying = selectedRouteIndex == activeRouteIndex && idx == activeEpisodeIndex
            val btn = pill((if (isPlaying) "▶ " else "") + ep.name, selected = idx == playingEpisodeIndex) {
                if (isPlaying && player != null) {
                    enterFullScreen()
                } else {
                    pendingSeekMs = 0L
                    autoRouteFailoverCount = 0
                    startEpisode(idx, resume = false, enterFull = false, focusEpisode = true)
                }
            }
            if (idx == focusIndex) targetBtn = btn
            btn.gravity = Gravity.CENTER
            btn.ellipsize = TextUtils.TruncateAt.END
            row!!.addView(
                btn,
                LinearLayout.LayoutParams(0, -2, 1f).apply {
                    if (idx % cols < cols - 1) rightMargin = dp(8)
                },
            )
        }
        val rem = eps.size % cols
        if (rem != 0 && row != null) {
            for (i in rem until cols) {
                row!!.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f).apply {
                    if (i < cols - 1) rightMargin = dp(8)
                })
            }
        }
        if (focusIndex >= 0) targetBtn?.post { targetBtn?.requestFocus() }
    }

    /** 将固定的 playerSurfaceHost 坐标与宽高对齐到小窗占位框内部，全程不 detach SurfaceView。 */
    private fun syncPlayerHostBounds() {
        if (fullScreenMode) return
        val w = smallPlayerBox.width
        val h = smallPlayerBox.height
        if (w <= 0 || h <= 0) return
        val inset = dp(3)
        var left = inset
        var top = inset
        var v: View? = smallPlayerBox
        while (v != null && v !== root) {
            left += v.left
            top += v.top
            v = v.parent as? View
        }
        val targetW = (w - inset * 2).coerceAtLeast(1)
        val targetH = (h - inset * 2).coerceAtLeast(1)
        val lp = playerSurfaceHost.layoutParams as FrameLayout.LayoutParams
        if (lp.width != targetW || lp.height != targetH || lp.leftMargin != left || lp.topMargin != top) {
            lp.width = targetW
            lp.height = targetH
            lp.leftMargin = left
            lp.topMargin = top
            playerSurfaceHost.layoutParams = lp
        }
    }

    private fun enterFullScreen() {
        if (detail?.routes.isNullOrEmpty()) return
        fullScreenMode = true
        menuOpen = false
        menuBar.visibility = View.GONE
        smallPlayerHint.visibility = View.GONE
        detailView.visibility = View.GONE
        val lp = playerSurfaceHost.layoutParams as FrameLayout.LayoutParams
        lp.width = FrameLayout.LayoutParams.MATCH_PARENT
        lp.height = FrameLayout.LayoutParams.MATCH_PARENT
        lp.leftMargin = 0
        lp.topMargin = 0
        playerSurfaceHost.layoutParams = lp
        fullLayer.visibility = View.VISIBLE
        if (player == null) {
            startEpisode(playingEpisodeIndex, resume = true, enterFull = true)
        } else {
            showProgressBrief()
        }
    }

    private fun exitFullScreen() {
        saveProgress()
        fullScreenMode = false
        menuOpen = false
        menuBar.visibility = View.GONE
        progressPanel.visibility = View.GONE
        seekOverlay.visibility = View.GONE
        fullLayer.visibility = View.GONE
        detailView.visibility = View.VISIBLE
        smallPlayerHint.visibility = View.VISIBLE
        renderRoutes()
        renderEpisodes()
        smallPlayerBox.post {
            syncPlayerHostBounds()
            smallPlayerBox.requestFocus()
        }
    }

    /**
     * 多线路并行预解析竞速：
     * 同时并发解析前 3 条优选线路并对直链做极速 2 秒首包探活，
     * 谁最先吐出真正可播的地址立刻胜出起播，彻底避免卡死在失效的首条默认线路上！
     */
    private fun startEpisodeWithRouteRace(index: Int, resume: Boolean, candidateOrder: List<Int>) {
        val d = detail ?: return
        val s = site ?: return
        val cfg = TvBoxEngine.currentConfig() ?: return
        val raceTargets = candidateOrder.take(3).filter { idx ->
            d.routes.getOrNull(idx)?.episodes?.isNotEmpty() == true
        }
        if (raceTargets.size <= 1) {
            startEpisode(index, resume = resume, enterFull = false)
            return
        }

        val ticket = ++playTicket
        autoRouteFailoverCount = 0
        releasePlayer()
        sniffer.cancel()
        showBothStatus("正在并行优选最快可播线路…")

        val winnerChosen = AtomicBoolean(false)
        val remaining = AtomicInteger(raceTargets.size)

        raceTargets.forEach { rIdx ->
            racePool.execute {
                if (isDestroyed || ticket != playTicket || winnerChosen.get()) return@execute
                val route = d.routes[rIdx]
                val epIdx = index.coerceIn(0, route.episodes.lastIndex)
                val ep = route.episodes[epIdx]
                val startAt = System.currentTimeMillis()
                val resolved = runCatching {
                    TvBoxEngine.siteClient.play(s, cfg.spider, route.flag, ep.url, cfg.parses)
                }.getOrNull()

                val playable = if (resolved == null) {
                    false
                } else if (resolved.needsSniff || resolved.url.startsWith("file://", true) || resolved.url.startsWith("data:", true)) {
                    true
                } else {
                    quickProbePlayable(resolved.url, resolved.headers)
                }

                if (isDestroyed || ticket != playTicket) return@execute
                if (playable && resolved != null) {
                    VodRouteHealthCache.markSuccess(s.key, route.flag, System.currentTimeMillis() - startAt)
                    if (winnerChosen.compareAndSet(false, true)) {
                        main.post {
                            if (isDestroyed || ticket != playTicket) return@post
                            selectedRouteIndex = rIdx
                            playingEpisodeIndex = epIdx
                            activeRouteIndex = rIdx
                            activeEpisodeIndex = epIdx
                            if (!resume) pendingSeekMs = 0L
                            hudTitle.text = "${d.title} · ${ep.name}（${route.flag}）"
                            fullScreenBtn.text = "全屏播放 · ${ep.name}"
                            renderRoutes()
                            renderEpisodes()
                            if (resolved.needsSniff) {
                                showBothStatus("正在嗅探「${route.flag}」视频直链…")
                                sniffer.sniff(resolved.url, resolved.headers, timeoutMs = 8_000L) { sniffed ->
                                    if (isDestroyed || ticket != playTicket) return@sniff
                                    if (sniffed != null) openExoPlayer(sniffed.url, sniffed.headers)
                                    else openExoPlayer(resolved.url, resolved.headers)
                                }
                            } else {
                                openExoPlayer(resolved.url, resolved.headers)
                            }
                        }
                    }
                } else {
                    VodRouteHealthCache.markFailure(s.key, route.flag)
                    if (remaining.decrementAndGet() == 0 && winnerChosen.compareAndSet(false, true)) {
                        main.post {
                            if (isDestroyed || ticket != playTicket) return@post
                            // 前 3 条竞速均未过初检，切到下一条未测线路或兜底常规起播
                            val fallbackRoute = candidateOrder.drop(raceTargets.size).firstOrNull() ?: raceTargets.first()
                            selectedRouteIndex = fallbackRoute
                            val fbEps = d.routes[fallbackRoute].episodes
                            playingEpisodeIndex = index.coerceIn(0, fbEps.lastIndex)
                            renderRoutes()
                            renderEpisodes()
                            startEpisode(playingEpisodeIndex, resume = resume, enterFull = fullScreenMode)
                        }
                    }
                }
            }
        }
    }

    private fun quickProbePlayable(url: String, headers: Map<String, String>): Boolean {
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) return true
        // 本地 9978 去广告代理本身通常秒回，直接放行给 ExoPlayer 或校验 200
        return runCatching {
            val safe = TvBoxSiteClient.sanitizeHttpHeaders(headers)
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", safe["User-Agent"] ?: safe["user-agent"] ?: Util.CHROME)
                .apply { safe.forEach { (k, v) -> if (!k.equals("User-Agent", true)) header(k, v) } }
                .get()
                .build()
            probeHttp.newCall(req).execute().use { resp ->
                if (resp.code !in 200..299) return@use false
                val ct = resp.header("Content-Type").orEmpty().lowercase()
                if (ct.contains("text/html") || ct.contains("application/json")) return@use false
                val buf = ByteArray(64)
                val n = resp.body?.byteStream()?.read(buf) ?: -1
                n > 0
            }
        }.getOrDefault(false)
    }

    private fun startEpisode(index: Int, resume: Boolean, enterFull: Boolean, focusEpisode: Boolean = false) {
        val d = detail ?: return
        val s = site ?: return
        val cfg = TvBoxEngine.currentConfig() ?: return
        val route = d.routes.getOrNull(selectedRouteIndex) ?: return
        val ep = route.episodes.getOrNull(index) ?: return

        playingEpisodeIndex = index
        activeRouteIndex = selectedRouteIndex
        activeEpisodeIndex = index
        if (!resume) pendingSeekMs = 0L

        if (enterFull && !fullScreenMode) {
            enterFullScreen()
        }
        hudTitle.text = "${d.title} · ${ep.name}（${route.flag}）"
        fullScreenBtn.text = "全屏播放 · ${ep.name}"
        showBothStatus("正在解析「${ep.name}」播放地址…")
        renderEpisodes(focusIndex = if (focusEpisode && !fullScreenMode) index else -1)
        if (fullScreenMode) showProgressBrief()

        val ticket = ++playTicket
        releasePlayer()
        sniffer.cancel()

        worker.execute {
            try {
                val playResult = TvBoxEngine.siteClient.play(s, cfg.spider, route.flag, ep.url, cfg.parses)
                main.post {
                    if (isDestroyed || ticket != playTicket) return@post
                    if (playResult.needsSniff) {
                        showBothStatus("正在嗅探视频直链，请稍候…")
                        sniffer.sniff(playResult.url, playResult.headers, timeoutMs = 10_000L) { sniffed ->
                            if (isDestroyed || ticket != playTicket) return@sniff
                            if (sniffed != null) openExoPlayer(sniffed.url, sniffed.headers)
                            else openExoPlayer(playResult.url, playResult.headers)
                        }
                    } else {
                        openExoPlayer(playResult.url, playResult.headers)
                    }
                }
            } catch (e: Throwable) {
                main.post {
                    if (isDestroyed || ticket != playTicket) return@post
                    VodRouteHealthCache.markFailure(s.key, route.flag)
                    if (!tryAutoNextRoute("解析失败")) {
                        showBothStatus("解析失败：${e.message ?: "请切换线路或换站点"}")
                        if (fullScreenMode) openMenuBar()
                    }
                }
            }
        }
    }

    private fun tryAutoNextRoute(reason: String): Boolean {
        val routes = detail?.routes.orEmpty()
        val maxFailover = minOf(routes.size - 1, 3)
        if (maxFailover <= 0 || autoRouteFailoverCount >= maxFailover) return false
        autoRouteFailoverCount++
        val failedFlag = routes.getOrNull(selectedRouteIndex)?.flag.orEmpty()
        selectedRouteIndex = (selectedRouteIndex + 1) % routes.size
        val nextRoute = routes[selectedRouteIndex]
        playingEpisodeIndex = playingEpisodeIndex.coerceIn(0, nextRoute.episodes.lastIndex)
        renderRoutes()
        renderEpisodes()
        showBothStatus("线路「$failedFlag」$reason，正在自动切换「${nextRoute.flag}」…")
        startEpisode(playingEpisodeIndex, resume = true, enterFull = fullScreenMode)
        return true
    }

    private fun openExoPlayer(url: String, headers: Map<String, String>) {
        releasePlayer()
        introAppliedForEpisode = false
        outroTriggeredForEpisode = false
        val safeHeaders = TvBoxSiteClient.sanitizeHttpHeaders(headers)
        val ua = safeHeaders["User-Agent"] ?: safeHeaders["user-agent"] ?: Util.CHROME
        val okHttpFactory = OkHttpDataSource.Factory(TvBoxEngine.http)
            .setUserAgent(ua)
            .apply {
                if (safeHeaders.isNotEmpty()) setDefaultRequestProperties(safeHeaders)
            }
        // 必须用 DefaultDataSource 包装 OkHttpDataSource，否则爬虫返回的 file:// 本地去广告 m3u8
        // 或 data:...;base64,... 内联流会被直接丢给 OkHttp 抛 IllegalArgumentException (ERROR_CODE_FAILED_RUNTIME_CHECK)！
        val dataSourceFactory = DefaultDataSource.Factory(this, okHttpFactory)

        val exo = ExoPlayer.Builder(this, playbackRenderers(this, null) { decoderMode })
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
            .build()
        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                when (state) {
                    Player.STATE_READY -> {
                        main.removeCallbacks(connectTimeoutTask)
                        autoRouteFailoverCount = 0
                        detail?.routes?.getOrNull(selectedRouteIndex)?.let { r ->
                            VodRouteHealthCache.markSuccess(siteKey, r.flag)
                        }
                        hideBothStatus()
                        val epCount = detail?.routes?.getOrNull(selectedRouteIndex)?.episodes?.size ?: 0
                        if (pendingSeekMs > 3_000L && exo.duration > 10_000L && pendingSeekMs < exo.duration - 5_000L) {
                            exo.seekTo(pendingSeekMs)
                            pendingSeekMs = 0L
                            introAppliedForEpisode = true
                        } else if (!introAppliedForEpisode) {
                            introAppliedForEpisode = true
                            val introTarget = VodSkipPolicy.introSeekTargetMs(
                                skip = skipConfig,
                                episodeCount = epCount,
                                durationMs = exo.duration,
                                currentPosMs = exo.currentPosition,
                                pendingResumeMs = pendingSeekMs,
                            )
                            if (introTarget != null) {
                                exo.seekTo(introTarget)
                                showSeekBubble("已自动跳过片头 ${formatTime(introTarget)}")
                            }
                        }
                        if (fullScreenMode) showProgressBrief()
                    }
                    Player.STATE_BUFFERING -> {
                        showBothStatus("正在缓冲…")
                    }
                    Player.STATE_ENDED -> {
                        saveProgress()
                        val route = detail?.routes?.getOrNull(selectedRouteIndex)
                        if (route != null && playingEpisodeIndex + 1 < route.episodes.size) {
                            startEpisode(playingEpisodeIndex + 1, resume = false, enterFull = fullScreenMode)
                        } else {
                            showBothStatus("本剧已播完")
                            if (fullScreenMode) openMenuBar()
                        }
                    }
                    else -> Unit
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                main.removeCallbacks(connectTimeoutTask)
                detail?.routes?.getOrNull(selectedRouteIndex)?.let { r ->
                    VodRouteHealthCache.markFailure(siteKey, r.flag)
                }
                if (tryAutoNextRoute("播放失败(${error.errorCodeName})")) return
                val causeBrief = error.cause?.let { c ->
                    val name = c.javaClass.simpleName
                    val msg = c.message?.take(60).orEmpty()
                    if (msg.isNotBlank()) " · $name: $msg" else " · $name"
                }.orEmpty()
                val hint = if (decoderMode == VideoDecoderMode.AUTOMATIC) {
                    "播放错误（${error.errorCodeName}$causeBrief），可按↓/菜单键切换「软/硬解」或「切换线路」"
                } else {
                    "播放错误（${error.errorCodeName}$causeBrief），请切换其他线路或站点"
                }
                showBothStatus(hint)
                if (fullScreenMode) openMenuBar()
            }
        })
        player = exo
        playerView.player = exo
        val mediaItemBuilder = MediaItem.Builder().setUri(Uri.parse(url.trim()))
        val lowerUrl = url.lowercase()
        if (lowerUrl.contains(".m3u8") || lowerUrl.contains("mpegurl") ||
            lowerUrl.startsWith("data:application/vnd.apple.mpegurl") ||
            lowerUrl.startsWith("data:application/x-mpegurl") ||
            (lowerUrl.contains("127.0.0.1") && (lowerUrl.contains("m3u8") || lowerUrl.contains("do=m3u8")))
        ) {
            mediaItemBuilder.setMimeType(MimeTypes.APPLICATION_M3U8)
        }
        exo.setMediaItem(mediaItemBuilder.build())
        exo.prepare()
        exo.playWhenReady = true
        main.removeCallbacks(connectTimeoutTask)
        main.postDelayed(connectTimeoutTask, 6_500L)
        main.removeCallbacks(progressTicker)
        main.post(progressTicker)
    }

    private fun togglePlayPause() {
        val exo = player ?: return
        if (exo.isPlaying) {
            exo.pause()
            showSeekBubble("已暂停")
            showProgressPersistent()
        } else {
            exo.play()
            showSeekBubble("继续播放")
            showProgressBrief()
        }
    }

    private fun seekBy(deltaMs: Long) {
        val exo = player ?: return
        val dur = exo.duration.takeIf { it > 0 }
        val current = exo.currentPosition.coerceAtLeast(0L)
        val target = if (dur != null) (current + deltaMs).coerceIn(0L, dur) else (current + deltaMs).coerceAtLeast(0L)
        exo.seekTo(target)
        if (deltaMs < 0) outroTriggeredForEpisode = false
        val sec = deltaMs / 1000L
        val arrow = if (sec > 0) "快进 +${sec}秒 »" else "« 快退 ${sec}秒"
        showSeekBubble("$arrow  ${formatTime(target)}")
        updateHudProgress(overridePositionMs = target)
        showProgressBrief()
    }

    private fun checkAutoSkipOutro() {
        val exo = player ?: return
        if (!exo.isPlaying || outroTriggeredForEpisode) return
        val route = detail?.routes?.getOrNull(selectedRouteIndex) ?: return
        if (VodSkipPolicy.shouldSkipOutroToNext(
                skip = skipConfig,
                episodeIndex = playingEpisodeIndex,
                episodeCount = route.episodes.size,
                durationMs = exo.duration,
                currentPosMs = exo.currentPosition,
            )
        ) {
            outroTriggeredForEpisode = true
            saveProgress()
            showSeekBubble("已跳过片尾，自动播放下一集")
            startEpisode(playingEpisodeIndex + 1, resume = false, enterFull = fullScreenMode)
        }
    }

    private fun skipMenuLabel(): String = when {
        skipConfig.introMs > 0 && skipConfig.outroMs > 0 ->
            "跳头${formatTime(skipConfig.introMs)}·尾${formatTime(skipConfig.outroMs)}"
        skipConfig.introMs > 0 -> "跳片头 ${formatTime(skipConfig.introMs)}"
        skipConfig.outroMs > 0 -> "跳片尾 ${formatTime(skipConfig.outroMs)}"
        else -> "片头/片尾"
    }

    private fun updateSkipConfig(newConfig: VodSkipConfig, toastMsg: String) {
        skipConfig = newConfig
        TvBoxEngine.store.saveSkipConfig(siteKey, vodId, newConfig)
        if (::skipMenuBtn.isInitialized) skipMenuBtn.text = skipMenuLabel()
        outroTriggeredForEpisode = false
        showSeekBubble(toastMsg)
    }

    private fun showSkipConfigDialog() {
        val exo = player
        val curPos = exo?.currentPosition?.coerceAtLeast(0L) ?: 0L
        val dur = exo?.duration?.coerceAtLeast(0L) ?: 0L
        val remain = if (dur > curPos) dur - curPos else 0L

        val actions = mutableListOf<Pair<String, () -> Unit>>()
        if (curPos in 3_000L..(10 * 60 * 1000L)) {
            actions += "★ 设当前进度（${formatTime(curPos)}）为本剧片头" to {
                updateSkipConfig(skipConfig.copy(introMs = curPos), "已记住片头 ${formatTime(curPos)}，后续集自动跳过")
            }
        }
        if (remain in 3_000L..(10 * 60 * 1000L)) {
            actions += "★ 设当前剩余（${formatTime(remain)}）为本剧片尾" to {
                updateSkipConfig(skipConfig.copy(outroMs = remain), "已记住片尾 ${formatTime(remain)}，后续集自动切下集")
            }
        }
        actions += "快捷设置：跳过片头 90 秒（01:30）" to {
            updateSkipConfig(skipConfig.copy(introMs = 90_000L), "已设本剧跳过片头 01:30")
        }
        actions += "快捷设置：跳过片头 120 秒（02:00）" to {
            updateSkipConfig(skipConfig.copy(introMs = 120_000L), "已设本剧跳过片头 02:00")
        }
        actions += "快捷设置：跳过片尾 90 秒（01:30）" to {
            updateSkipConfig(skipConfig.copy(outroMs = 90_000L), "已设本剧跳过片尾 01:30")
        }
        actions += "快捷设置：跳过片尾 120 秒（02:00）" to {
            updateSkipConfig(skipConfig.copy(outroMs = 120_000L), "已设本剧跳过片尾 02:00")
        }
        if (skipConfig.introMs > 0L) {
            actions += "微调片头 +15 秒（当前 ${formatTime(skipConfig.introMs)}）" to {
                val next = (skipConfig.introMs + 15_000L).coerceAtMost(10 * 60 * 1000L)
                updateSkipConfig(skipConfig.copy(introMs = next), "本剧片头调整为 ${formatTime(next)}")
            }
            actions += "微调片头 -15 秒（当前 ${formatTime(skipConfig.introMs)}）" to {
                val next = (skipConfig.introMs - 15_000L).coerceAtLeast(0L)
                updateSkipConfig(skipConfig.copy(introMs = next), "本剧片头调整为 ${formatTime(next)}")
            }
        }
        if (skipConfig.outroMs > 0L) {
            actions += "微调片尾 +15 秒（当前 ${formatTime(skipConfig.outroMs)}）" to {
                val next = (skipConfig.outroMs + 15_000L).coerceAtMost(10 * 60 * 1000L)
                updateSkipConfig(skipConfig.copy(outroMs = next), "本剧片尾调整为 ${formatTime(next)}")
            }
            actions += "微调片尾 -15 秒（当前 ${formatTime(skipConfig.outroMs)}）" to {
                val next = (skipConfig.outroMs - 15_000L).coerceAtLeast(0L)
                updateSkipConfig(skipConfig.copy(outroMs = next), "本剧片尾调整为 ${formatTime(next)}")
            }
        }
        if (skipConfig.hasAny) {
            actions += "清除本剧片头 / 片尾跳过设置" to {
                updateSkipConfig(VodSkipConfig(), "已清除本剧跳过片头/片尾")
            }
        }

        val title = buildString {
            append("本剧片头 / 片尾设置")
            if (skipConfig.hasAny) {
                append("（头 ${formatTime(skipConfig.introMs)} · 尾 ${formatTime(skipConfig.outroMs)}）")
            }
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setItems(actions.map { it.first }.toTypedArray()) { _, which ->
                actions[which].second.invoke()
                closeMenuBar()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun stepEpisode(delta: Int) {
        val route = detail?.routes?.getOrNull(selectedRouteIndex) ?: return
        val next = playingEpisodeIndex + delta
        if (next in route.episodes.indices) {
            saveProgress()
            closeMenuBar()
            startEpisode(next, resume = false, enterFull = fullScreenMode)
        } else {
            showSeekBubble(if (delta < 0) "已经是第 1 集" else "已经是最后一集")
        }
    }

    private fun switchNextRoute() {
        val routes = detail?.routes.orEmpty()
        if (routes.size <= 1) {
            showSeekBubble("当前仅有 1 条播放线路")
            return
        }
        saveProgress()
        pendingSeekMs = player?.currentPosition ?: 0L
        selectedRouteIndex = (selectedRouteIndex + 1) % routes.size
        val eps = routes[selectedRouteIndex].episodes
        playingEpisodeIndex = playingEpisodeIndex.coerceIn(0, eps.lastIndex)
        closeMenuBar()
        renderRoutes()
        renderEpisodes()
        startEpisode(playingEpisodeIndex, resume = true, enterFull = fullScreenMode)
    }

    private fun toggleFavorite() {
        val d = detail
        val s = site
        val saved = TvBoxEngine.store.toggleFavorite(
            VodFavoriteEntry(
                siteKey = s?.key ?: siteKey,
                siteName = s?.name ?: siteName,
                vodId = d?.id ?: vodId,
                title = d?.title?.ifBlank { fallbackTitle } ?: fallbackTitle,
                cover = d?.cover?.ifBlank { fallbackCover } ?: fallbackCover,
                remarks = d?.remarks.orEmpty(),
                savedAt = System.currentTimeMillis(),
            ),
        )
        favoriteBtn.text = if (saved) "★ 已收藏" else "☆ 收藏"
    }

    private fun toggleDecoderMode() {
        decoderMode = if (decoderMode == VideoDecoderMode.SOFTWARE_ONLY) VideoDecoderMode.AUTOMATIC else VideoDecoderMode.SOFTWARE_ONLY
        pendingSeekMs = player?.currentPosition ?: 0L
        val modeLabel = if (decoderMode == VideoDecoderMode.SOFTWARE_ONLY) "软件解码" else "自动解码"
        showBothStatus("已切换为$modeLabel，正在重新加载…")
        closeMenuBar()
        startEpisode(playingEpisodeIndex, resume = true, enterFull = fullScreenMode)
    }

    private fun saveProgress() {
        val d = detail ?: return
        val s = site ?: return
        val route = d.routes.getOrNull(selectedRouteIndex) ?: return
        val ep = route.episodes.getOrNull(playingEpisodeIndex) ?: return
        val pos = player?.currentPosition?.coerceAtLeast(0L) ?: pendingSeekMs
        val dur = player?.duration?.coerceAtLeast(0L) ?: 0L
        TvBoxEngine.store.saveHistory(
            VodHistoryEntry(
                siteKey = s.key,
                siteName = s.name,
                vodId = d.id,
                title = d.title.ifBlank { fallbackTitle },
                cover = d.cover.ifBlank { fallbackCover },
                routeFlag = route.flag,
                episodeName = ep.name,
                episodeIndex = playingEpisodeIndex,
                positionMs = pos,
                durationMs = dur,
                updatedAt = System.currentTimeMillis(),
            ),
        )
    }

    private fun updateHudProgress(overridePositionMs: Long? = null) {
        val exo = player ?: return
        val posMs = overridePositionMs ?: exo.currentPosition.coerceAtLeast(0L)
        val durMs = exo.duration.coerceAtLeast(0L)
        val progress = if (durMs > 0) ((posMs * 1000L) / durMs).toInt().coerceIn(0, 1000) else 0
        hudProgressBar.progress = progress
        val dec = if (decoderMode == VideoDecoderMode.SOFTWARE_ONLY) "软解" else "自动"
        val state = if (exo.isPlaying) "播放中" else "已暂停"
        hudTimeText.text = "$state  ${formatTime(posMs)} / ${formatTime(durMs)}  ·  $dec"
    }

    private fun showProgressBrief() {
        updateHudProgress()
        progressPanel.visibility = View.VISIBLE
        main.removeCallbacks(hideProgressTask)
        main.postDelayed(hideProgressTask, 3_500L)
    }

    private fun showProgressPersistent() {
        updateHudProgress()
        progressPanel.visibility = View.VISIBLE
        main.removeCallbacks(hideProgressTask)
    }

    private fun openMenuBar() {
        menuOpen = true
        menuBar.visibility = View.VISIBLE
        showProgressPersistent()
        menuBar.post { menuBar.getChildAt(0)?.requestFocus() }
    }

    private fun closeMenuBar() {
        menuOpen = false
        menuBar.visibility = View.GONE
        if (player?.isPlaying == true) showProgressBrief()
    }

    private fun showSeekBubble(text: String) {
        if (!fullScreenMode) return
        seekOverlay.text = text
        seekOverlay.visibility = View.VISIBLE
        main.removeCallbacks(hideSeekOverlayTask)
        main.postDelayed(hideSeekOverlayTask, 1_800L)
    }

    private fun showBothStatus(msg: String) {
        surfaceStatus.text = msg
        surfaceStatus.visibility = View.VISIBLE
    }

    private fun hideBothStatus() {
        surfaceStatus.visibility = View.GONE
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (!fullScreenMode) {
            if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_BACK) {
                finish()
                return true
            }
            return super.dispatchKeyEvent(event)
        }
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_BACK -> {
                    if (menuOpen) closeMenuBar() else exitFullScreen()
                    return true
                }
                KeyEvent.KEYCODE_MENU -> {
                    if (menuOpen) closeMenuBar() else openMenuBar()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (!menuOpen) {
                        openMenuBar()
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_UP -> {
                    if (menuOpen) {
                        closeMenuBar()
                        return true
                    } else {
                        showProgressBrief()
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> {
                    if (!menuOpen) {
                        val step = if (event.repeatCount >= 3) -30_000L else -15_000L
                        seekBy(step)
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                    if (!menuOpen) {
                        val step = if (event.repeatCount >= 3) 30_000L else 15_000L
                        seekBy(step)
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                    if (!menuOpen) {
                        togglePlayPause()
                        return true
                    }
                }
            }
        } else if (event.action == KeyEvent.ACTION_UP && event.keyCode == KeyEvent.KEYCODE_BACK) {
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun releasePlayer() {
        main.removeCallbacks(connectTimeoutTask)
        player?.release()
        player = null
        playerView.player = null
    }

    override fun onStop() {
        super.onStop()
        saveProgress()
        sniffer.cancel()
        main.removeCallbacks(connectTimeoutTask)
        main.removeCallbacks(progressTicker)
        main.removeCallbacks(hideProgressTask)
        main.removeCallbacks(hideSeekOverlayTask)
        releasePlayer()
    }

    override fun onDestroy() {
        sniffer.cancel()
        main.removeCallbacksAndMessages(null)
        releasePlayer()
        worker.shutdownNow()
        racePool.shutdownNow()
        super.onDestroy()
    }

    private fun formatTime(ms: Long): String {
        val totalSec = ms / 1000L
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%02d:%02d", m, s)
    }

    private fun pill(label: String, selected: Boolean = false, accent: Boolean = false, onClick: (View) -> Unit): TextView {
        return TextView(this).apply {
            text = label
            textSize = 13f
            maxLines = 1
            isFocusable = true
            isClickable = true
            setPadding(dp(12), dp(7), dp(12), dp(7))
            fun paint(focused: Boolean) {
                val fill = when {
                    focused -> TvStyle.text
                    accent -> TvStyle.accent
                    selected -> TvStyle.raised
                    else -> TvStyle.surface
                }
                val ink = when {
                    focused -> TvStyle.background
                    accent -> Color.WHITE
                    selected -> TvStyle.accent
                    else -> TvStyle.text
                }
                background = TvStyle.shape(this@VodPlayerActivity, fill, border = if (selected) TvStyle.accent else TvStyle.outline, radius = 9)
                setTextColor(ink)
            }
            paint(false)
            setOnFocusChangeListener { _, focused -> paint(focused) }
            setOnClickListener { onClick(this) }
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
