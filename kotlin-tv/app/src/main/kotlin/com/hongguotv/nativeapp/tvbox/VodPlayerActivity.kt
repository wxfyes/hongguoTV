// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.tvbox

import android.app.Activity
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
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.github.catvod.utils.Util
import com.hongguotv.nativeapp.TvStyle
import com.hongguotv.nativeapp.VideoDecoderMode
import com.hongguotv.nativeapp.playbackRenderers
import java.util.Locale
import java.util.concurrent.Executors

/**
 * 独立影视详情与全屏点播播放器 Activity：
 * - 详情态：展示简介、多条播放线路、全集选集网格与「立即播放 / 继续观看」
 * - 全屏播放态：复用 Android 6.0 调优 ExoPlayer + 按需懒加载 WebView 嗅探（parse=1），
 *   支持 ←→ 快退/快进 15 秒、↑↓ 上/下一集、确认键暂停/呼出控制栏、播完自动连播并记住进度
 */
@OptIn(UnstableApi::class)
class VodPlayerActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "hongguotv-vod-detail").apply { isDaemon = true }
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
    private var pendingSeekMs = 0L
    private var fullScreenMode = false
    private var playTicket = 0

    // 视图
    private lateinit var root: FrameLayout
    private lateinit var detailView: LinearLayout
    private lateinit var detailTitle: TextView
    private lateinit var detailMeta: TextView
    private lateinit var detailDesc: TextView
    private lateinit var detailStatus: TextView
    private lateinit var routeRow: LinearLayout
    private lateinit var episodeGrid: LinearLayout
    private lateinit var playPrimaryBtn: TextView

    private lateinit var playerLayer: FrameLayout
    private lateinit var playerView: PlayerView
    private lateinit var playerHud: LinearLayout
    private lateinit var hudTitle: TextView
    private lateinit var hudProgress: TextView
    private lateinit var hudActions: LinearLayout
    private lateinit var playerStatus: TextView

    private val hideHudTask = Runnable { if (player?.isPlaying == true) playerHud.visibility = View.GONE }
    private val progressTicker = object : Runnable {
        override fun run() {
            updateHudProgress()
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

        buildUi()
        loadDetail()
    }

    private fun buildUi() {
        root = FrameLayout(this).apply { setBackgroundColor(TvStyle.background) }

        // ==================== 详情与选集视图 ====================
        detailView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(32), dp(24), dp(32), dp(20))
        }
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val backBtn = pill("← 返回") { finish() }
        detailTitle = TextView(this).apply {
            text = fallbackTitle.ifBlank { "影视详情" }
            textSize = 24f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(TvStyle.text)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        playPrimaryBtn = pill("立即播放", accent = true) { startEpisode(playingEpisodeIndex, resume = true) }
        topRow.addView(backBtn, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(14) })
        topRow.addView(detailTitle, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(12) })
        topRow.addView(playPrimaryBtn, LinearLayout.LayoutParams(-2, -2))
        detailView.addView(topRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })

        detailMeta = TextView(this).apply {
            text = "来源：$siteName"
            textSize = 13f
            setTextColor(TvStyle.muted)
        }
        detailView.addView(detailMeta, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

        detailDesc = TextView(this).apply {
            textSize = 13f
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(0xFFC5D0DE.toInt())
        }
        detailView.addView(detailDesc, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(14) })

        routeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val routeScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isFocusable = false
            addView(routeRow)
        }
        detailView.addView(routeScroll, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })

        detailStatus = TextView(this).apply {
            text = "正在拉取影片详情与播放线路…"
            textSize = 14f
            setTextColor(TvStyle.muted)
            setPadding(0, dp(12), 0, dp(12))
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

        // ==================== 全屏播放层 ====================
        playerLayer = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
        }
        playerView = PlayerView(this).apply {
            useController = false
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            keepScreenOn = true
        }
        playerLayer.addView(playerView, FrameLayout.LayoutParams(-1, -1))

        playerStatus = TextView(this).apply {
            textSize = 15f
            setTextColor(Color.WHITE)
            setPadding(dp(20), dp(12), dp(20), dp(12))
            background = TvStyle.shape(this@VodPlayerActivity, 0xCC0D1117.toInt(), radius = 10)
            visibility = View.GONE
        }
        playerLayer.addView(playerStatus, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))

        playerHud = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(26), dp(16), dp(26), dp(20))
            setBackgroundColor(0xD80D1117.toInt())
            visibility = View.GONE
        }
        hudTitle = TextView(this).apply {
            textSize = 18f
            setTextColor(Color.WHITE)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        hudProgress = TextView(this).apply {
            textSize = 13f
            setTextColor(0xFFB8C4D4.toInt())
        }
        hudActions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        hudActions.addView(pill("暂停/继续") { togglePlayPause() }, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(10) })
        hudActions.addView(pill("上一集") { stepEpisode(-1) }, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(10) })
        hudActions.addView(pill("下一集") { stepEpisode(1) }, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(10) })
        hudActions.addView(pill("切换线路") { switchNextRoute() }, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(10) })
        hudActions.addView(pill("软/硬解切换") { toggleDecoderMode() }, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(10) })
        hudActions.addView(pill("返回选集") { exitFullScreen() }, LinearLayout.LayoutParams(-2, -2))

        playerHud.addView(hudTitle, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(4) })
        playerHud.addView(hudProgress, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
        playerHud.addView(hudActions, LinearLayout.LayoutParams(-1, -2))
        playerLayer.addView(playerHud, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        root.addView(playerLayer, FrameLayout.LayoutParams(-1, -1))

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
                        return@post
                    }
                    detailStatus.visibility = View.GONE
                    selectedRouteIndex = history?.let { h ->
                        loaded.routes.indexOfFirst { it.flag == h.routeFlag }.takeIf { it >= 0 }
                    } ?: 0
                    val eps = loaded.routes[selectedRouteIndex].episodes
                    playingEpisodeIndex = (history?.episodeIndex ?: 0).coerceIn(0, eps.lastIndex)
                    pendingSeekMs = history?.positionMs ?: 0L
                    playPrimaryBtn.text = if (history != null && history.positionMs > 5_000L) {
                        "继续播放 · ${eps[playingEpisodeIndex].name}"
                    } else {
                        "立即播放 · ${eps[playingEpisodeIndex].name}"
                    }
                    renderRoutes()
                    renderEpisodes()
                    playPrimaryBtn.requestFocus()
                }
            } catch (e: Throwable) {
                main.post {
                    if (isDestroyed) return@post
                    detailStatus.visibility = View.VISIBLE
                    detailStatus.text = "获取影片详情失败：${e.message ?: "请返回重试或换站点"}"
                }
            }
        }
    }

    private fun renderRoutes() {
        routeRow.removeAllViews()
        val routes = detail?.routes.orEmpty()
        routes.forEachIndexed { idx, route ->
            val chip = pill("${route.flag} (${route.episodes.size})", selected = idx == selectedRouteIndex) {
                if (selectedRouteIndex != idx) {
                    selectedRouteIndex = idx
                    val eps = routes[idx].episodes
                    playingEpisodeIndex = playingEpisodeIndex.coerceIn(0, eps.lastIndex)
                    renderRoutes()
                    renderEpisodes()
                }
            }
            routeRow.addView(chip, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(8) })
        }
    }

    private fun renderEpisodes() {
        episodeGrid.removeAllViews()
        val eps = detail?.routes?.getOrNull(selectedRouteIndex)?.episodes.orEmpty()
        val cols = 6
        var row: LinearLayout? = null
        eps.forEachIndexed { idx, ep ->
            if (idx % cols == 0) {
                row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                episodeGrid.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
            }
            val btn = pill(ep.name, selected = idx == playingEpisodeIndex) {
                pendingSeekMs = 0L
                startEpisode(idx, resume = false)
            }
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
    }

    private fun startEpisode(index: Int, resume: Boolean) {
        val d = detail ?: return
        val s = site ?: return
        val cfg = TvBoxEngine.currentConfig() ?: return
        val route = d.routes.getOrNull(selectedRouteIndex) ?: return
        val ep = route.episodes.getOrNull(index) ?: return

        playingEpisodeIndex = index
        if (!resume) pendingSeekMs = 0L
        fullScreenMode = true
        detailView.visibility = View.GONE
        playerLayer.visibility = View.VISIBLE
        hudTitle.text = "${d.title} · ${ep.name}（${route.flag}）"
        showPlayerStatus("正在解析「${ep.name}」播放地址…")
        showHudTemporary()

        val ticket = ++playTicket
        releasePlayer()
        sniffer.cancel()

        worker.execute {
            try {
                val playResult = TvBoxEngine.siteClient.play(s, cfg.spider, route.flag, ep.url, cfg.parses)
                main.post {
                    if (isDestroyed || ticket != playTicket || !fullScreenMode) return@post
                    if (playResult.needsSniff) {
                        showPlayerStatus("正在嗅探视频直链，请稍候…")
                        sniffer.sniff(playResult.url, playResult.headers, timeoutMs = 10_000L) { sniffed ->
                            if (isDestroyed || ticket != playTicket || !fullScreenMode) return@sniff
                            if (sniffed != null) {
                                openExoPlayer(sniffed.url, sniffed.headers)
                            } else {
                                // 嗅探未命中时兜底尝试直接交给 ExoPlayer
                                openExoPlayer(playResult.url, playResult.headers)
                            }
                        }
                    } else {
                        openExoPlayer(playResult.url, playResult.headers)
                    }
                }
            } catch (e: Throwable) {
                main.post {
                    if (isDestroyed || ticket != playTicket) return@post
                    showPlayerStatus("解析失败：${e.message ?: "请按确认键切换线路或换站点"}")
                    showHudPersistent()
                }
            }
        }
    }

    private fun openExoPlayer(url: String, headers: Map<String, String>) {
        releasePlayer()
        val ua = headers["User-Agent"] ?: headers["user-agent"] ?: Util.CHROME
        val httpFactory = DefaultHttpDataSource.Factory()
            .setUserAgent(ua)
            .setConnectTimeoutMs(10_000)
            .setReadTimeoutMs(20_000)
            .setAllowCrossProtocolRedirects(true)
            .apply {
                if (headers.isNotEmpty()) setDefaultRequestProperties(headers)
            }

        val exo = ExoPlayer.Builder(this, playbackRenderers(this, null) { decoderMode })
            .setMediaSourceFactory(DefaultMediaSourceFactory(httpFactory))
            .build()
        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                when (state) {
                    Player.STATE_READY -> {
                        playerStatus.visibility = View.GONE
                        if (pendingSeekMs > 3_000L && exo.duration > 10_000L && pendingSeekMs < exo.duration - 5_000L) {
                            exo.seekTo(pendingSeekMs)
                            pendingSeekMs = 0L
                        }
                        showHudTemporary()
                    }
                    Player.STATE_BUFFERING -> {
                        showPlayerStatus("正在缓冲…")
                    }
                    Player.STATE_ENDED -> {
                        saveProgress()
                        val route = detail?.routes?.getOrNull(selectedRouteIndex)
                        if (route != null && playingEpisodeIndex + 1 < route.episodes.size) {
                            startEpisode(playingEpisodeIndex + 1, resume = false)
                        } else {
                            showPlayerStatus("本剧已播完")
                            showHudPersistent()
                        }
                    }
                    else -> Unit
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                val hint = if (decoderMode == VideoDecoderMode.AUTOMATIC) {
                    "播放器错误（${error.errorCodeName}），可按确认键尝试「软/硬解切换」或「切换线路」"
                } else {
                    "播放器错误（${error.errorCodeName}），请按确认键「切换线路」"
                }
                showPlayerStatus(hint)
                showHudPersistent()
            }
        })
        player = exo
        playerView.player = exo
        exo.setMediaItem(MediaItem.fromUri(Uri.parse(url)))
        exo.prepare()
        exo.playWhenReady = true
        main.removeCallbacks(progressTicker)
        main.post(progressTicker)
    }

    private fun togglePlayPause() {
        val exo = player ?: return
        if (exo.isPlaying) {
            exo.pause()
            showHudPersistent()
        } else {
            exo.play()
            showHudTemporary()
        }
    }

    private fun seekBy(deltaMs: Long) {
        val exo = player ?: return
        val dur = exo.duration.takeIf { it > 0 } ?: return
        val target = (exo.currentPosition + deltaMs).coerceIn(0L, dur)
        exo.seekTo(target)
        updateHudProgress()
        showHudTemporary()
    }

    private fun stepEpisode(delta: Int) {
        val route = detail?.routes?.getOrNull(selectedRouteIndex) ?: return
        val next = playingEpisodeIndex + delta
        if (next in route.episodes.indices) {
            saveProgress()
            startEpisode(next, resume = false)
        } else {
            showPlayerStatus(if (delta < 0) "已经是第 1 集了" else "已经是最后一集了")
            main.postDelayed({ if (player?.isPlaying == true) playerStatus.visibility = View.GONE }, 2000L)
        }
    }

    private fun switchNextRoute() {
        val routes = detail?.routes.orEmpty()
        if (routes.size <= 1) {
            showPlayerStatus("当前仅有 1 条播放线路")
            return
        }
        saveProgress()
        pendingSeekMs = player?.currentPosition ?: 0L
        selectedRouteIndex = (selectedRouteIndex + 1) % routes.size
        val eps = routes[selectedRouteIndex].episodes
        playingEpisodeIndex = playingEpisodeIndex.coerceIn(0, eps.lastIndex)
        startEpisode(playingEpisodeIndex, resume = true)
    }

    private fun toggleDecoderMode() {
        decoderMode = if (decoderMode == VideoDecoderMode.SOFTWARE_ONLY) VideoDecoderMode.AUTOMATIC else VideoDecoderMode.SOFTWARE_ONLY
        pendingSeekMs = player?.currentPosition ?: 0L
        val modeLabel = if (decoderMode == VideoDecoderMode.SOFTWARE_ONLY) "软件解码" else "自动解码"
        showPlayerStatus("已切换为$modeLabel，正在重新加载…")
        startEpisode(playingEpisodeIndex, resume = true)
    }

    private fun exitFullScreen() {
        saveProgress()
        playTicket++
        sniffer.cancel()
        main.removeCallbacks(progressTicker)
        main.removeCallbacks(hideHudTask)
        releasePlayer()
        fullScreenMode = false
        playerLayer.visibility = View.GONE
        detailView.visibility = View.VISIBLE
        renderRoutes()
        renderEpisodes()
        playPrimaryBtn.requestFocus()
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

    private fun updateHudProgress() {
        val exo = player ?: return
        val pos = formatTime(exo.currentPosition.coerceAtLeast(0L))
        val dur = formatTime(exo.duration.coerceAtLeast(0L))
        val dec = if (decoderMode == VideoDecoderMode.SOFTWARE_ONLY) "软解" else "自动"
        val state = if (exo.isPlaying) "播放中" else "已暂停"
        hudProgress.text = "$state  $pos / $dur  ·  $dec  |  ←→快进退  ↑↓换集  确认键菜单"
    }

    private fun showHudTemporary() {
        updateHudProgress()
        playerHud.visibility = View.VISIBLE
        main.removeCallbacks(hideHudTask)
        main.postDelayed(hideHudTask, 4_500L)
    }

    private fun showHudPersistent() {
        updateHudProgress()
        playerHud.visibility = View.VISIBLE
        main.removeCallbacks(hideHudTask)
        hudActions.getChildAt(0)?.requestFocus()
    }

    private fun showPlayerStatus(msg: String) {
        playerStatus.text = msg
        playerStatus.visibility = View.VISIBLE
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
            val hudVisible = playerHud.visibility == View.VISIBLE
            when (event.keyCode) {
                KeyEvent.KEYCODE_BACK -> {
                    if (hudVisible && player?.isPlaying == true) {
                        playerHud.visibility = View.GONE
                    } else {
                        exitFullScreen()
                    }
                    return true
                }
                KeyEvent.KEYCODE_MENU -> {
                    if (hudVisible) playerHud.visibility = View.GONE else showHudPersistent()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    if (!hudVisible) {
                        togglePlayPause()
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    if (!hudVisible) {
                        seekBy(-15_000L)
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (!hudVisible) {
                        seekBy(15_000L)
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_UP -> {
                    if (!hudVisible) {
                        stepEpisode(-1)
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (!hudVisible) {
                        stepEpisode(1)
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
        player?.release()
        player = null
        playerView.player = null
    }

    override fun onStop() {
        super.onStop()
        if (fullScreenMode) saveProgress()
        sniffer.cancel()
        main.removeCallbacks(progressTicker)
        main.removeCallbacks(hideHudTask)
        releasePlayer()
    }

    override fun onDestroy() {
        sniffer.cancel()
        main.removeCallbacksAndMessages(null)
        releasePlayer()
        worker.shutdownNow()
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
            setPadding(dp(13), dp(8), dp(13), dp(8))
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
                background = TvStyle.shape(this@VodPlayerActivity, fill, border = if (selected) TvStyle.accent else TvStyle.outline, radius = 10)
                setTextColor(ink)
            }
            paint(false)
            setOnFocusChangeListener { _, focused -> paint(focused) }
            setOnClickListener { onClick(this) }
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
