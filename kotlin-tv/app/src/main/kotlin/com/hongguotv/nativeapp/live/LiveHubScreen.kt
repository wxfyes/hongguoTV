// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.live

import android.app.Activity
import android.graphics.Color
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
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
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.github.catvod.utils.Util
import com.hongguotv.nativeapp.TvStyle
import com.hongguotv.nativeapp.TvTools
import com.hongguotv.nativeapp.VideoDecoderMode
import com.hongguotv.nativeapp.playbackRenderers
import com.hongguotv.nativeapp.tvbox.TvBoxEngine
import com.hongguotv.nativeapp.tvbox.TvBoxLiveSource
import com.hongguotv.nativeapp.tvbox.TvBoxSiteClient
import java.util.concurrent.Executors

/**
 * TV 端「有线电视机顶盒」风格直播大厅 + 原地 0 毫秒无缝全屏播放器：
 * - 小窗与全屏共用同一个固定不 detach 的 PlayerView 和 ExoPlayer，切全屏/退小窗零重载、零重新解析、不断流；
 * - 左侧（54%）16:9 实时电视小窗 + EPG 正在播/下档节目预告，右侧（46%）分组节目单（就地刷新高亮不丢焦点）；
 * - 全屏下按 OK/菜单键呼出左侧透明双列节目单抽屉，同步显示绿色「● 可播」测活报告与各台当前节目预告！
 */
@OptIn(UnstableApi::class)
internal class LiveHubScreen(
    private val activity: Activity,
    private val tools: TvTools,
    private val onOpenPhoneConfig: (View) -> Unit,
    private val onToggleFullScreen: (Boolean) -> Unit = {},
) : FrameLayout(activity) {

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "hongguotv-live-loader").apply { isDaemon = true }
    }
    private lateinit var healthChecker: LiveHealthChecker
    @Volatile private var closed = false
    private var requestSerial = 0
    private var playSerial = 0
    private var healthText = ""

    private var availableSources: List<TvBoxLiveSource> = emptyList()
    private var currentSource: TvBoxLiveSource? = null
    private var groups: List<LiveGroup> = emptyList()

    private var browsingGroupIndex = 0
    private var playingGroupIndex = 0
    private var playingChannelIndex = 0
    private var playingStreamIndex = 0
    private var currentStreamUrl = ""
    private var autoFailoverCount = 0

    private var previewPlayer: ExoPlayer? = null
    private var fullScreenMode = false
    private var drawerGroupIndex = 0
    private var drawerOpening = false

    val isFullScreen: Boolean get() = fullScreenMode

    private val previewBoxId = View.generateViewId()

    // 第 1 层：机顶盒分栏主内容
    private val splitContent = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private val sourceLabel = TextView(activity).apply {
        textSize = 13f
        setTextColor(TvStyle.muted)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val previewBox = FrameLayout(activity).apply { id = previewBoxId }
    private val nowPlayingTitle = TextView(activity).apply {
        text = "准备中…"
        textSize = 17f
        setTextColor(TvStyle.text)
        setTypeface(typeface, android.graphics.Typeface.BOLD)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val nowPlayingEpg = TextView(activity).apply {
        text = ""
        textSize = 12f
        setTextColor(0xFFF3C669.toInt())
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        visibility = View.GONE
    }
    private val nowPlayingMeta = TextView(activity).apply {
        text = "右侧选台即预览 · 再按确认全屏 · ←键移到画面"
        textSize = 12f
        setTextColor(TvStyle.muted)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val groupRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
    private val channelList = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private val channelScroll = ScrollView(activity).apply {
        isVerticalScrollBarEnabled = false
        isFocusable = false
    }
    private lateinit var firstFocusable: View

    // 第 2 层：唯一固定挂载的播放器容器（小窗 <-> 全屏仅原地修改坐标与宽高，绝不 detach SurfaceView！）
    private val playerSurfaceHost = FrameLayout(activity).apply {
        setBackgroundColor(Color.BLACK)
        isFocusable = false
        isClickable = false
    }
    private val previewPlayerView = PlayerView(activity).apply {
        useController = false
        resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
        keepScreenOn = true
        isFocusable = false
    }
    private val previewStatus = TextView(activity).apply {
        text = "正在加载电视直播源…"
        textSize = 13f
        setTextColor(Color.WHITE)
        setPadding(dp(14), dp(8), dp(14), dp(8))
        background = TvStyle.shape(activity, 0xCC0D1117.toInt(), radius = 10)
    }
    private val previewHint = TextView(activity).apply {
        text = "按确认键全屏观看"
        textSize = 11f
        setTextColor(Color.WHITE)
        setPadding(dp(10), dp(4), dp(10), dp(4))
        setBackgroundColor(0xB8000000.toInt())
    }

    // 第 3 层：全屏透明浮层（左上 EPG HUD + 左侧带绿标测活与节目预告的双列抽屉）
    private val fullOverlayLayer = FrameLayout(activity).apply {
        setBackgroundColor(Color.TRANSPARENT)
        visibility = View.GONE
    }
    private val hudBox = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(18), dp(12), dp(22), dp(12))
        background = TvStyle.shape(activity, 0xD210141C.toInt(), border = TvStyle.accent, radius = 12)
        visibility = View.GONE
    }
    private val hudTitle = TextView(activity).apply {
        textSize = 20f
        setTextColor(Color.WHITE)
        setTypeface(typeface, android.graphics.Typeface.BOLD)
    }
    private val hudEpg = TextView(activity).apply {
        textSize = 13f
        setTextColor(0xFFF3C669.toInt())
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        visibility = View.GONE
    }
    private val hudSub = TextView(activity).apply {
        textSize = 12f
        setTextColor(0xFFB8C4D4.toInt())
    }
    private val drawer = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        setBackgroundColor(0xEA0E131B.toInt())
        setPadding(dp(14), dp(16), dp(14), dp(16))
        visibility = View.GONE
    }
    private val drawerGroups = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private val drawerChannels = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private lateinit var drawerGroupScroll: ScrollView
    private lateinit var drawerChannelScroll: ScrollView

    private val previewTimeoutTask = Runnable { tryNextPreviewStream("连接超时") }
    private val hideHudTask = Runnable { hudBox.visibility = View.GONE }

    init {
        TvBoxEngine.ensureInit(activity, activity)
        healthChecker = LiveHealthChecker(TvBoxEngine.http)

        // ==================== 第 1 层：机顶盒分栏视图 ====================
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(activity).apply {
            text = "电视直播"
            textSize = 21f
            setTextColor(TvStyle.text)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        header.addView(title, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(12) })
        header.addView(sourceLabel, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(10) })

        val switchBtn = pill("切换直播源") { showSourcePicker(it) }
        val refreshBtn = pill("更新测活") {
            LiveHealthCache.clear()
            LiveSessionHolder.groups = emptyList()
            loadCurrentSource(forceConfig = true)
        }
        val phoneBtn = pill("扫码配源") { onOpenPhoneConfig(it) }
        header.addView(switchBtn, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(8) })
        header.addView(refreshBtn, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(8) })
        header.addView(phoneBtn, LinearLayout.LayoutParams(-2, -2))
        splitContent.addView(header, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })

        val split = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }

        // 左侧：16:9 小窗占位框 + 频道信息 + EPG 预告 + 快捷按钮
        val leftPane = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        previewBox.apply {
            isFocusable = true
            isClickable = true
            setPadding(dp(3), dp(3), dp(3), dp(3))
            fun paint(focused: Boolean) {
                background = TvStyle.shape(
                    activity,
                    Color.BLACK,
                    border = if (focused) TvStyle.accent else TvStyle.outline,
                    radius = 10,
                )
                previewHint.text = if (focused) "★ 按确认键无缝全屏观看" else "移至画面按确认键全屏"
                previewHint.setBackgroundColor(if (focused) TvStyle.accent else 0xB8000000.toInt())
            }
            paint(false)
            setOnFocusChangeListener { _, focused -> paint(focused) }
            setOnClickListener { enterFullScreen() }
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                if (!fullScreenMode) syncPlayerHostBounds()
            }
        }
        firstFocusable = previewBox
        leftPane.addView(previewBox, LinearLayout.LayoutParams(-1, dp(246)).apply { bottomMargin = dp(10) })
        leftPane.addView(nowPlayingTitle, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(4) })
        leftPane.addView(nowPlayingEpg, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(4) })
        leftPane.addView(nowPlayingMeta, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })

        val leftActions = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val fullBtn = pill("全屏播放", accent = true) { enterFullScreen() }
        val nextLineBtn = pill("切换线路") { stepPreviewStream(1) }
        leftActions.addView(fullBtn, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(10) })
        leftActions.addView(nextLineBtn, LinearLayout.LayoutParams(-2, -2))
        leftPane.addView(leftActions, LinearLayout.LayoutParams(-1, -2))

        // 右侧：节目单（分组横栏 + 频道列表）
        val rightPane = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = TvStyle.shape(activity, TvStyle.surface, border = TvStyle.outline, radius = 12)
        }
        val epgHeading = TextView(activity).apply {
            text = "电视节目单（选台预览 · 再按确认无缝全屏 · ←回小窗）"
            textSize = 12f
            setTextColor(TvStyle.muted)
        }
        rightPane.addView(epgHeading, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

        val groupScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            isFocusable = false
            addView(groupRow)
        }
        rightPane.addView(groupScroll, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

        channelScroll.addView(channelList, LinearLayout.LayoutParams(-1, -2))
        rightPane.addView(channelScroll, LinearLayout.LayoutParams(-1, 0, 1f))

        split.addView(leftPane, LinearLayout.LayoutParams(0, -1, 54f).apply { rightMargin = dp(16) })
        split.addView(rightPane, LinearLayout.LayoutParams(0, -1, 46f))
        splitContent.addView(split, LinearLayout.LayoutParams(-1, 0, 1f))
        addView(splitContent, LayoutParams(-1, -1))

        // ==================== 第 2 层：唯一固定播放器容器 ====================
        playerSurfaceHost.addView(previewPlayerView, LayoutParams(-1, -1))
        playerSurfaceHost.addView(previewStatus, LayoutParams(-2, -2, Gravity.CENTER))
        playerSurfaceHost.addView(
            previewHint,
            LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply {
                setMargins(dp(8), 0, dp(8), dp(8))
            },
        )
        addView(playerSurfaceHost, LayoutParams(dp(360), dp(240)))

        // ==================== 第 3 层：全屏透明浮层 ====================
        hudBox.addView(hudTitle)
        hudBox.addView(hudEpg, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(4) })
        hudBox.addView(hudSub, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(4) })
        fullOverlayLayer.addView(
            hudBox,
            LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply {
                setMargins(dp(28), dp(24), dp(28), 0)
            },
        )

        drawerGroupScroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            isFocusable = false
            addView(drawerGroups)
        }
        drawerChannelScroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            isFocusable = false
            addView(drawerChannels)
        }
        drawer.addView(drawerGroupScroll, LinearLayout.LayoutParams(dp(140), -1).apply { rightMargin = dp(10) })
        drawer.addView(drawerChannelScroll, LinearLayout.LayoutParams(dp(310), -1))
        fullOverlayLayer.addView(drawer, LayoutParams(-2, -1, Gravity.START))
        addView(fullOverlayLayer, LayoutParams(-1, -1))
    }

    fun entry(): View = firstFocusable

    fun start(focusNav: Boolean) {
        loadCurrentSource(forceConfig = false)
        if (!focusNav) post { previewBox.requestFocus() }
    }

    fun onHostResume() {
        if (closed) return
        if (groups.isNotEmpty() && previewPlayer == null) {
            playPreviewDirect(resetFailover = false)
        }
    }

    fun onHostStop() {
        healthChecker.cancelRace()
        releasePreviewPlayer()
    }

    fun reloadFromConfig() {
        LiveSessionHolder.groups = emptyList()
        loadCurrentSource(forceConfig = true)
    }

    fun close() {
        closed = true
        requestSerial++
        playSerial++
        if (fullScreenMode) {
            fullScreenMode = false
            onToggleFullScreen(false)
        }
        main.removeCallbacksAndMessages(null)
        releasePreviewPlayer()
        if (::healthChecker.isInitialized) healthChecker.close()
        worker.shutdownNow()
    }

    /** 将唯一固定的 playerSurfaceHost 对齐到小窗占位框内部，全程零 detach 零黑屏。 */
    private fun syncPlayerHostBounds() {
        if (fullScreenMode) return
        val w = previewBox.width
        val h = previewBox.height
        if (w <= 0 || h <= 0) return
        val inset = dp(3)
        var left = inset
        var top = inset
        var v: View? = previewBox
        while (v != null && v !== this) {
            left += v.left
            top += v.top
            v = v.parent as? View
        }
        val targetW = (w - inset * 2).coerceAtLeast(1)
        val targetH = (h - inset * 2).coerceAtLeast(1)
        val lp = playerSurfaceHost.layoutParams as LayoutParams
        if (lp.width != targetW || lp.height != targetH || lp.leftMargin != left || lp.topMargin != top) {
            lp.width = targetW
            lp.height = targetH
            lp.leftMargin = left
            lp.topMargin = top
            playerSurfaceHost.layoutParams = lp
        }
    }

    /** 原地 0 毫秒直接放大全屏：不释放解码器、不重建 Surface、不重新解析！ */
    private fun enterFullScreen() {
        if (groups.isEmpty() || fullScreenMode) return
        fullScreenMode = true
        drawer.visibility = View.GONE
        previewHint.visibility = View.GONE
        splitContent.visibility = View.GONE
        onToggleFullScreen(true)

        val lp = playerSurfaceHost.layoutParams as LayoutParams
        lp.width = LayoutParams.MATCH_PARENT
        lp.height = LayoutParams.MATCH_PARENT
        lp.leftMargin = 0
        lp.topMargin = 0
        playerSurfaceHost.layoutParams = lp

        fullOverlayLayer.visibility = View.VISIBLE
        showFullHud()
        if (previewPlayer == null) {
            startChannelWithRace()
        }
    }

    /** 原地 0 毫秒缩回机顶盒小窗继续播放，绝不中断当前节目！ */
    fun exitFullScreen() {
        if (!fullScreenMode) return
        closeDrawer()
        fullScreenMode = false
        main.removeCallbacks(hideHudTask)
        hudBox.visibility = View.GONE
        fullOverlayLayer.visibility = View.GONE
        onToggleFullScreen(false)
        splitContent.visibility = View.VISIBLE
        previewHint.visibility = View.VISIBLE
        if (browsingGroupIndex != playingGroupIndex) {
            browsingGroupIndex = playingGroupIndex
            updateGroupChipVisuals()
            renderChannels()
        } else {
            updateChannelRowVisuals()
        }
        previewBox.post {
            syncPlayerHostBounds()
            previewBox.requestFocus()
        }
    }

    /** 全屏态遥控器按键接管（由 MainActivity.dispatchKeyEvent 转发）。 */
    fun handleFullScreenKeyEvent(event: KeyEvent): Boolean {
        if (!fullScreenMode) return false
        val code = event.keyCode
        if (drawer.visibility == View.VISIBLE) {
            if (code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_MENU) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    closeDrawer()
                }
                return true
            }
            return false
        }
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (code) {
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP -> {
                    stepChannel(-1)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                    stepChannel(1)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    stepPreviewStream(-1)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    stepPreviewStream(1)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MENU -> {
                    openDrawer()
                    return true
                }
                KeyEvent.KEYCODE_BACK -> {
                    exitFullScreen()
                    return true
                }
            }
        } else if (event.action == KeyEvent.ACTION_UP && code == KeyEvent.KEYCODE_BACK) {
            return true
        }
        return false
    }

    private fun loadCurrentSource(forceConfig: Boolean) {
        val ticket = ++requestSerial
        healthChecker.cancelRace()
        healthChecker.cancelPrecheck()
        releasePreviewPlayer()
        previewStatus.visibility = View.VISIBLE
        previewStatus.text = "正在并发聚合全网直播源…"
        channelList.removeAllViews()
        groupRow.removeAllViews()

        worker.execute {
            try {
                val store = TvBoxEngine.store
                val sources = mutableListOf<TvBoxLiveSource>()
                if (store.customLiveUrl.isNotBlank()) {
                    sources += TvBoxLiveSource("自定义直播源", store.customLiveUrl)
                }
                sources += LiveParser.DEFAULT_PRIMARY_SOURCES
                val config = runCatching { TvBoxEngine.loadConfig(forceReload = forceConfig) }.getOrNull()
                if (config != null) {
                    sources += config.lives
                }
                val distinctSources = sources.distinctBy { it.url }

                val preferred = distinctSources.firstOrNull { it.url == store.selectedLiveSourceUrl }
                    ?: distinctSources.first()

                var loadedGroups: List<LiveGroup> = emptyList()
                var usedSource = preferred
                if (!forceConfig && LiveSessionHolder.groups.isNotEmpty() && LiveSessionHolder.sourceUrl == preferred.url) {
                    loadedGroups = LiveSessionHolder.groups
                } else {
                    var lastError: Throwable? = null
                    val tryOrder = listOf(preferred) + distinctSources.filterNot { it.url == preferred.url }.take(3)
                    for (candidate in tryOrder) {
                        if (closed || ticket != requestSerial) return@execute
                        try {
                            loadedGroups = LiveParser.fetch(TvBoxEngine.http, candidate)
                            usedSource = candidate
                            break
                        } catch (e: Throwable) {
                            lastError = e
                        }
                    }
                    if (loadedGroups.isEmpty()) {
                        throw lastError ?: IllegalStateException("所有直播源暂时均不可用")
                    }
                }

                LiveSessionHolder.sourceUrl = usedSource.url
                LiveSessionHolder.sourceName = usedSource.name
                LiveSessionHolder.groups = loadedGroups
                main.post {
                    if (closed || ticket != requestSerial) return@post
                    availableSources = distinctSources
                    currentSource = usedSource
                    groups = loadedGroups
                    val lastGroup = store.lastLiveGroup
                    val lastCh = store.lastLiveChannel
                    playingGroupIndex = groups.indexOfFirst { it.name == lastGroup }.takeIf { it >= 0 } ?: 0
                    playingChannelIndex = groups[playingGroupIndex].channels.indexOfFirst { it.name == lastCh }.takeIf { it >= 0 } ?: 0
                    browsingGroupIndex = playingGroupIndex
                    healthText = "后台测活中…"
                    updateSourceLabel()
                    renderGroups()
                    renderChannels()
                    previewBox.post { syncPlayerHostBounds() }
                    startGroupPrecheck(browsingGroupIndex)
                    startChannelWithRace()
                }
            } catch (e: Throwable) {
                main.post {
                    if (closed || ticket != requestSerial) return@post
                    previewStatus.visibility = View.VISIBLE
                    previewStatus.text = "加载直播源失败：${e.message ?: "请切换直播源或扫码配源"}"
                }
            }
        }
    }

    /** 换台入口：已有测活线路 0ms 直接秒播；未测台 8 线并发极速竞速，0.2~0.8 秒锁定最快真活流！ */
    private fun startChannelWithRace() {
        val group = groups.getOrNull(playingGroupIndex) ?: return
        val ch = group.channels.getOrNull(playingChannelIndex) ?: return
        val ticket = ++playSerial
        autoFailoverCount = 0
        releasePreviewPlayer()

        nowPlayingTitle.text = "${playingChannelIndex + 1}. ${ch.name}"
        updateCurrentChannelEpg(ch.name)

        // 命中已测活缓存 -> 零等待直接起播，不再显示“竞速”再切一次！
        val ordered = LiveHealthCache.orderedStreams(ch.streams)
        val firstAlive = ordered.firstOrNull { LiveHealthCache.get(it.url)?.status == StreamHealth.ALIVE }
        if (firstAlive != null) {
            playingStreamIndex = ordered.indexOf(firstAlive).coerceAtLeast(0)
            playPreviewDirect(resetFailover = false, explicitStream = firstAlive)
            return
        }

        nowPlayingMeta.text = "${group.name} · 共 ${ch.streams.size} 条备线 · 极速择优中…"
        previewStatus.visibility = View.VISIBLE
        previewStatus.text = "正在为 ${ch.name} 8 线并发优选…"
        if (fullScreenMode) showFullHud()

        healthChecker.raceBestStreamAsync(ch) { bestStream, bestOrderedIdx, _ ->
            main.post {
                if (closed || ticket != playSerial) return@post
                playingStreamIndex = bestOrderedIdx
                autoFailoverCount = 0
                refreshAllHealthBadges()
                playPreviewDirect(resetFailover = false, explicitStream = bestStream)
            }
        }
    }

    private fun playPreviewDirect(resetFailover: Boolean, explicitStream: LiveStream? = null) {
        val group = groups.getOrNull(playingGroupIndex) ?: return
        val ch = group.channels.getOrNull(playingChannelIndex) ?: return
        val ordered = LiveHealthCache.orderedStreams(ch.streams)
        if (ordered.isEmpty()) return
        if (resetFailover) {
            playingStreamIndex = 0
            autoFailoverCount = 0
        }
        val stream = explicitStream ?: ordered.getOrNull(playingStreamIndex) ?: ordered.first()
        currentStreamUrl = stream.url
        playingStreamIndex = ordered.indexOfFirst { it.url == stream.url }.coerceAtLeast(0)

        TvBoxEngine.store.lastLiveGroup = group.name
        TvBoxEngine.store.lastLiveChannel = ch.name
        LiveSessionHolder.lastGroupIndex = playingGroupIndex
        LiveSessionHolder.lastChannelIndex = playingChannelIndex
        LiveSessionHolder.lastStreamIndex = playingStreamIndex

        nowPlayingTitle.text = "${playingChannelIndex + 1}. ${ch.name}"
        nowPlayingMeta.text = "${group.name} · 线路 ${playingStreamIndex + 1}/${ordered.size} · 移至画面按 OK 全屏"
        updateCurrentChannelEpg(ch.name)
        previewStatus.visibility = View.VISIBLE
        previewStatus.text = "正在连接 ${ch.name}…"
        if (fullScreenMode) showFullHud()

        releasePreviewPlayer()
        main.removeCallbacks(previewTimeoutTask)
        // 超时收紧到 3.8 秒，死源毫秒级果断切下一条活线
        main.postDelayed(previewTimeoutTask, 3_800L)

        val safeHeaders = TvBoxSiteClient.sanitizeHttpHeaders(stream.headers)
        val ua = safeHeaders["User-Agent"] ?: safeHeaders["user-agent"] ?: Util.CHROME
        val httpFactory = OkHttpDataSource.Factory(TvBoxEngine.http)
            .setUserAgent(ua)
            .apply {
                if (safeHeaders.isNotEmpty()) setDefaultRequestProperties(safeHeaders)
            }
        // 直播低延迟秒播缓冲：收到 500ms 数据立即出首帧，比默认 2500ms 快 5 倍！
        val fastLoadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(10_000, 25_000, 500, 1_500)
            .build()
        val exo = ExoPlayer.Builder(activity, playbackRenderers(activity, null) { VideoDecoderMode.AUTOMATIC })
            .setLoadControl(fastLoadControl)
            .setMediaSourceFactory(DefaultMediaSourceFactory(DefaultDataSource.Factory(activity, httpFactory)))
            .build()
        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY) {
                    main.removeCallbacks(previewTimeoutTask)
                    previewStatus.visibility = View.GONE
                    LiveHealthCache.put(stream.url, alive = true, latencyMs = 250L)
                    refreshAllHealthBadges()
                } else if (state == Player.STATE_ENDED) {
                    tryNextPreviewStream("流结束")
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                main.removeCallbacks(previewTimeoutTask)
                LiveHealthCache.put(stream.url, alive = false, latencyMs = 9999L)
                refreshAllHealthBadges()
                tryNextPreviewStream(error.errorCodeName)
            }
        })
        previewPlayer = exo
        previewPlayerView.player = exo
        exo.setMediaItem(MediaItem.fromUri(Uri.parse(stream.url)))
        exo.prepare()
        exo.playWhenReady = true
    }

    private fun tryNextPreviewStream(reason: String) {
        if (closed) return
        val ch = groups.getOrNull(playingGroupIndex)?.channels?.getOrNull(playingChannelIndex) ?: return
        if (currentStreamUrl.isNotEmpty()) {
            LiveHealthCache.put(currentStreamUrl, alive = false, latencyMs = 9999L)
        }
        val ordered = LiveHealthCache.orderedStreams(ch.streams)
        val maxTry = minOf(ordered.size, 6)
        // 永远优先挑下一条非 DEAD 的最快活线/未测线，彻底避免沉底后索引错位或重撞死链！
        val nextCandidate = ordered.firstOrNull { s ->
            s.url != currentStreamUrl && LiveHealthCache.get(s.url)?.status != StreamHealth.DEAD
        }
        if (nextCandidate != null && autoFailoverCount + 1 < maxTry) {
            autoFailoverCount++
            playPreviewDirect(resetFailover = false, explicitStream = nextCandidate)
        } else {
            previewStatus.visibility = View.VISIBLE
            previewStatus.text = "${ch.name} 暂时无法连接（$reason），请按 ↑↓ 换台或 ←→ 切源"
        }
    }

    private fun stepChannel(delta: Int) {
        if (groups.isEmpty()) return
        val curList = groups[playingGroupIndex].channels
        var nextCh = playingChannelIndex + delta
        var nextGroup = playingGroupIndex
        if (nextCh < 0) {
            nextGroup = (playingGroupIndex - 1 + groups.size) % groups.size
            nextCh = groups[nextGroup].channels.lastIndex
        } else if (nextCh >= curList.size) {
            nextGroup = (playingGroupIndex + 1) % groups.size
            nextCh = 0
        }
        playingGroupIndex = nextGroup
        playingChannelIndex = nextCh
        startChannelWithRace()
    }

    private fun stepPreviewStream(delta: Int) {
        val ch = groups.getOrNull(playingGroupIndex)?.channels?.getOrNull(playingChannelIndex) ?: return
        if (ch.streams.size <= 1) {
            previewStatus.visibility = View.VISIBLE
            previewStatus.text = "${ch.name} 仅有 1 条线路"
            main.postDelayed({ if (previewPlayer?.isPlaying == true) previewStatus.visibility = View.GONE }, 1800L)
            return
        }
        playingStreamIndex = (playingStreamIndex + delta + ch.streams.size) % ch.streams.size
        autoFailoverCount = 0
        playPreviewDirect(resetFailover = false)
    }

    private fun updateCurrentChannelEpg(channelName: String) {
        val cached = LiveEpgService.peekNowNext(channelName)
        applyCurrentEpgText(cached)
        if (cached == null) {
            LiveEpgService.fetchNowNextAsync(TvBoxEngine.http, channelName) { info ->
                main.post {
                    if (closed) return@post
                    val cur = groups.getOrNull(playingGroupIndex)?.channels?.getOrNull(playingChannelIndex)
                    if (cur?.name == channelName) {
                        applyCurrentEpgText(info)
                    }
                    refreshDrawerChannelsBadges()
                }
            }
        }
    }

    private fun applyCurrentEpgText(info: LiveEpgNowNext?) {
        val line = info?.formatShort().orEmpty()
        if (line.isNotBlank()) {
            nowPlayingEpg.text = line
            nowPlayingEpg.visibility = View.VISIBLE
            hudEpg.text = line
            hudEpg.visibility = View.VISIBLE
        } else {
            nowPlayingEpg.visibility = View.GONE
            hudEpg.visibility = View.GONE
        }
    }

    private fun showFullHud() {
        val group = groups.getOrNull(playingGroupIndex) ?: return
        val ch = group.channels.getOrNull(playingChannelIndex) ?: return
        hudTitle.text = "${playingChannelIndex + 1}. ${ch.name}"
        hudSub.text = "${group.name} · 线路 ${playingStreamIndex + 1}/${ch.streams.size}  |  ↑↓换台  ←→切源  确认键节目单  返回缩回小窗"
        applyCurrentEpgText(LiveEpgService.peekNowNext(ch.name))
        hudBox.visibility = View.VISIBLE
        main.removeCallbacks(hideHudTask)
        main.postDelayed(hideHudTask, 4_200L)
    }

    // ==================== 全屏左侧双列节目单抽屉（带绿色 ● 可播 + 节目预告） ====================

    private fun openDrawer() {
        if (groups.isEmpty()) return
        // 打开抽屉瞬间屏蔽左侧第 0 项被系统自动聚焦导致的分组回跳，稳稳停在当前正在观看的分组与频道！
        drawerOpening = true
        drawerGroupIndex = playingGroupIndex.coerceIn(0, groups.lastIndex)
        renderDrawerGroups()
        renderDrawerChannels(focusCurrent = true)
        drawer.visibility = View.VISIBLE
        drawer.post {
            drawerGroups.getChildAt(drawerGroupIndex)?.let { gView ->
                drawerGroupScroll.smoothScrollTo(0, (gView.top - dp(60)).coerceAtLeast(0))
            }
            val targetChannel = drawerChannels.getChildAt(playingChannelIndex) ?: drawerChannels.getChildAt(0)
            targetChannel?.let { chView ->
                drawerChannelScroll.smoothScrollTo(0, (chView.top - dp(80)).coerceAtLeast(0))
                chView.requestFocus()
            }
            drawer.postDelayed({ drawerOpening = false }, 120L)
        }
        startGroupPrecheck(drawerGroupIndex)
    }

    private fun closeDrawer() {
        drawerOpening = false
        drawer.visibility = View.GONE
    }

    private fun renderDrawerGroups() {
        drawerGroups.removeAllViews()
        groups.forEachIndexed { idx, g ->
            val row = TextView(activity).apply {
                text = "${g.name} (${g.channels.size})"
                textSize = 13f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                isFocusable = true
                isClickable = true
                setPadding(dp(10), dp(9), dp(10), dp(9))
                paintDrawerGroup(this, focused = false, active = idx == drawerGroupIndex)
                setOnFocusChangeListener { _, focused ->
                    if (focused && !drawerOpening && drawerGroupIndex != idx) {
                        drawerGroupIndex = idx
                        updateDrawerGroupVisuals()
                        renderDrawerChannels(focusCurrent = false)
                        startGroupPrecheck(drawerGroupIndex)
                    } else {
                        paintDrawerGroup(this, focused = focused, active = idx == drawerGroupIndex)
                    }
                }
                setOnClickListener {
                    drawerOpening = false
                    if (drawerGroupIndex != idx) {
                        drawerGroupIndex = idx
                        updateDrawerGroupVisuals()
                        renderDrawerChannels(focusCurrent = false)
                        startGroupPrecheck(drawerGroupIndex)
                    }
                }
            }
            drawerGroups.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(4) })
        }
    }

    private fun updateDrawerGroupVisuals() {
        for (i in 0 until drawerGroups.childCount) {
            val row = drawerGroups.getChildAt(i) as? TextView ?: continue
            paintDrawerGroup(row, focused = row.hasFocus(), active = i == drawerGroupIndex)
        }
    }

    private fun renderDrawerChannels(focusCurrent: Boolean) {
        drawerChannels.removeAllViews()
        val g = groups.getOrNull(drawerGroupIndex) ?: return
        var targetView: View? = null
        g.channels.forEachIndexed { idx, ch ->
            val isPlaying = drawerGroupIndex == playingGroupIndex && idx == playingChannelIndex
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                isFocusable = true
                isClickable = true
                setPadding(dp(11), dp(8), dp(11), dp(8))
            }
            val topLine = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val nameTv = TextView(activity).apply {
                textSize = 14f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val healthTv = TextView(activity).apply { textSize = 11f }
            topLine.addView(nameTv, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(8) })
            topLine.addView(healthTv, LinearLayout.LayoutParams(-2, -2))

            val epgTv = TextView(activity).apply {
                textSize = 11f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            row.addView(topLine, LinearLayout.LayoutParams(-1, -2))
            row.addView(epgTv, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })

            applyDrawerChannelStyle(row, nameTv, healthTv, epgTv, ch, idx, isPlaying, focused = false)
            row.setOnFocusChangeListener { _, focused ->
                val active = drawerGroupIndex == playingGroupIndex && idx == playingChannelIndex
                applyDrawerChannelStyle(row, nameTv, healthTv, epgTv, ch, idx, active, focused)
                if (focused && LiveEpgService.peekNowNext(ch.name) == null) {
                    LiveEpgService.fetchNowNextAsync(TvBoxEngine.http, ch.name) {
                        main.post { if (!closed) refreshDrawerChannelsBadges() }
                    }
                }
            }
            row.setOnClickListener {
                playingGroupIndex = drawerGroupIndex
                playingChannelIndex = idx
                closeDrawer()
                startChannelWithRace()
            }
            if (isPlaying) targetView = row
            drawerChannels.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(5) })

            // 为前 12 个台静默预取节目预告，呼出抽屉一眼看到各台在播什么！
            if (idx < 12 && LiveEpgService.peekNowNext(ch.name) == null) {
                LiveEpgService.fetchNowNextAsync(TvBoxEngine.http, ch.name) {
                    main.post { if (!closed) refreshDrawerChannelsBadges() }
                }
            }
        }
        if (focusCurrent) {
            drawerChannels.post { (targetView ?: drawerChannels.getChildAt(0))?.requestFocus() }
        }
    }

    private fun refreshDrawerChannelsBadges() {
        if (drawer.visibility != View.VISIBLE) return
        val g = groups.getOrNull(drawerGroupIndex) ?: return
        val count = minOf(drawerChannels.childCount, g.channels.size)
        for (i in 0 until count) {
            val row = drawerChannels.getChildAt(i) as? LinearLayout ?: continue
            val topLine = row.getChildAt(0) as? LinearLayout ?: continue
            val nameTv = topLine.getChildAt(0) as? TextView ?: continue
            val healthTv = topLine.getChildAt(1) as? TextView ?: continue
            val epgTv = row.getChildAt(1) as? TextView ?: continue
            val active = drawerGroupIndex == playingGroupIndex && i == playingChannelIndex
            applyDrawerChannelStyle(row, nameTv, healthTv, epgTv, g.channels[i], i, active, focused = row.hasFocus())
        }
    }

    private fun applyDrawerChannelStyle(
        row: LinearLayout,
        nameTv: TextView,
        healthTv: TextView,
        epgTv: TextView,
        ch: LiveChannel,
        idx: Int,
        active: Boolean,
        focused: Boolean,
    ) {
        val health = LiveHealthCache.channelStatus(ch)
        nameTv.text = (if (active) "▶ " else "") + "${idx + 1}. ${ch.name}"
        healthTv.text = when {
            active -> "● 正在播放"
            health == StreamHealth.ALIVE -> "● 可播 · ${ch.streams.size}线"
            health == StreamHealth.DEAD -> "× 暂不可用"
            else -> "${ch.streams.size} 线"
        }
        val epgCompact = LiveEpgService.peekNowNext(ch.name)?.formatCompact().orEmpty()
        if (epgCompact.isNotBlank()) {
            epgTv.text = epgCompact
            epgTv.visibility = View.VISIBLE
        } else {
            epgTv.visibility = View.GONE
        }
        val fill = when {
            focused -> TvStyle.text
            active -> TvStyle.raised
            else -> Color.TRANSPARENT
        }
        val ink = when {
            focused -> TvStyle.background
            active -> TvStyle.accent
            else -> TvStyle.text
        }
        row.background = TvStyle.shape(
            activity,
            fill,
            border = if (focused) TvStyle.accent else if (active) TvStyle.outline else Color.TRANSPARENT,
            radius = 8,
        )
        nameTv.setTextColor(ink)
        healthTv.setTextColor(
            when {
                focused -> TvStyle.background
                active || health == StreamHealth.ALIVE -> 0xFF52D17C.toInt()
                health == StreamHealth.DEAD -> 0xFF7B8494.toInt()
                else -> TvStyle.muted
            },
        )
        epgTv.setTextColor(
            when {
                focused -> 0xFF334155.toInt()
                else -> 0xFFF3C669.toInt()
            },
        )
    }

    private fun paintDrawerGroup(view: TextView, focused: Boolean, active: Boolean) {
        val fill = when {
            focused -> TvStyle.text
            active -> TvStyle.raised
            else -> Color.TRANSPARENT
        }
        val ink = when {
            focused -> TvStyle.background
            active -> TvStyle.accent
            else -> TvStyle.text
        }
        view.background = TvStyle.shape(activity, fill, radius = 8)
        view.setTextColor(ink)
    }

    private fun releasePreviewPlayer() {
        main.removeCallbacks(previewTimeoutTask)
        previewPlayer?.release()
        previewPlayer = null
        previewPlayerView.player = null
    }

    // ==================== 机顶盒大厅右侧节目单（就地刷新不丢焦点） ====================

    private fun renderGroups() {
        groupRow.removeAllViews()
        groups.forEachIndexed { idx, group ->
            val chip = groupChip("${group.name}(${group.channels.size})", idx) {
                if (browsingGroupIndex != idx) {
                    browsingGroupIndex = idx
                    updateGroupChipVisuals()
                    renderChannels()
                    startGroupPrecheck(browsingGroupIndex)
                }
            }
            if (idx == 0) chip.nextFocusLeftId = previewBoxId
            groupRow.addView(chip, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(6) })
        }
    }

    private fun updateGroupChipVisuals() {
        for (i in 0 until groupRow.childCount) {
            val chip = groupRow.getChildAt(i) as? TextView ?: continue
            paintChip(chip, focused = chip.hasFocus(), selected = i == browsingGroupIndex, accent = false)
        }
    }

    private fun renderChannels() {
        channelList.removeAllViews()
        channelScroll.scrollTo(0, 0)
        val group = groups.getOrNull(browsingGroupIndex) ?: return
        group.channels.forEachIndexed { idx, channel ->
            val row = channelRow(channel, idx) {
                val isCurrent = browsingGroupIndex == playingGroupIndex && idx == playingChannelIndex
                if (isCurrent) {
                    enterFullScreen()
                } else {
                    playingGroupIndex = browsingGroupIndex
                    playingChannelIndex = idx
                    updateChannelRowVisuals()
                    startChannelWithRace()
                }
            }
            row.nextFocusLeftId = previewBoxId
            channelList.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
        }
        val targetRowIdx = if (browsingGroupIndex == playingGroupIndex) playingChannelIndex else 0
        val targetRow = channelList.getChildAt(targetRowIdx) ?: channelList.getChildAt(0)
        if (targetRow != null) {
            if (targetRow.id == View.NO_ID) targetRow.id = View.generateViewId()
            previewBox.nextFocusRightId = targetRow.id
        }
    }

    private fun updateChannelRowVisuals() {
        val group = groups.getOrNull(browsingGroupIndex) ?: return
        val count = minOf(channelList.childCount, group.channels.size)
        for (i in 0 until count) {
            val row = channelList.getChildAt(i) as? LinearLayout ?: continue
            val name = row.getChildAt(0) as? TextView ?: continue
            val meta = row.getChildAt(1) as? TextView ?: continue
            val ch = group.channels[i]
            val active = browsingGroupIndex == playingGroupIndex && i == playingChannelIndex
            name.text = (if (active) "▶ " else "") + "${i + 1}. ${ch.name}"
            applyChannelRowStyle(row, name, meta, ch, active, focused = row.hasFocus())
        }
        val targetRowIdx = if (browsingGroupIndex == playingGroupIndex) playingChannelIndex else 0
        val targetRow = channelList.getChildAt(targetRowIdx) ?: channelList.getChildAt(0)
        if (targetRow != null) {
            if (targetRow.id == View.NO_ID) targetRow.id = View.generateViewId()
            previewBox.nextFocusRightId = targetRow.id
        }
    }

    private fun refreshAllHealthBadges() {
        updateChannelRowVisuals()
        refreshDrawerChannelsBadges()
    }

    private fun showSourcePicker(anchor: View) {
        if (availableSources.isEmpty()) {
            tools.info("直播源", "尚未加载到可用直播源，请点击「扫码配源」粘贴 M3U 或 TXT 直播源地址。", anchor)
            return
        }
        val labels = availableSources.map { src ->
            val mark = if (src.url == currentSource?.url) " · 当前" else ""
            "${src.name}$mark"
        }
        tools.choose("选择电视直播源", labels, anchor, { idx ->
            val chosen = availableSources[idx]
            TvBoxEngine.store.selectedLiveSourceUrl = chosen.url
            LiveSessionHolder.groups = emptyList()
            loadCurrentSource(forceConfig = false)
        })
    }

    private fun channelRow(channel: LiveChannel, idx: Int, onClick: () -> Unit): LinearLayout {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            isClickable = true
            setPadding(dp(12), dp(9), dp(12), dp(9))
        }
        val name = TextView(activity).apply {
            textSize = 14f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val meta = TextView(activity).apply { textSize = 11f }
        row.addView(name, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(8) })
        row.addView(meta, LinearLayout.LayoutParams(-2, -2))

        fun refresh(focused: Boolean) {
            val active = browsingGroupIndex == playingGroupIndex && idx == playingChannelIndex
            name.text = (if (active) "▶ " else "") + "${idx + 1}. ${channel.name}"
            applyChannelRowStyle(row, name, meta, channel, active, focused)
        }
        refresh(false)
        row.setOnFocusChangeListener { _, focused -> refresh(focused) }
        row.setOnClickListener { onClick() }
        return row
    }

    private fun applyChannelRowStyle(
        row: LinearLayout,
        name: TextView,
        meta: TextView,
        channel: LiveChannel,
        active: Boolean,
        focused: Boolean,
    ) {
        val health = LiveHealthCache.channelStatus(channel)
        meta.text = when {
            active -> "正在看 · 再按全屏"
            health == StreamHealth.ALIVE -> "● 可播 · ${channel.streams.size}线"
            health == StreamHealth.DEAD -> "× 暂不可用"
            else -> "${channel.streams.size} 线"
        }
        val fill = when {
            focused -> TvStyle.text
            active -> TvStyle.raised
            else -> Color.TRANSPARENT
        }
        val ink = when {
            focused -> TvStyle.background
            active -> TvStyle.accent
            else -> TvStyle.text
        }
        row.background = TvStyle.shape(
            activity,
            fill,
            border = if (focused) TvStyle.accent else if (active) TvStyle.outline else Color.TRANSPARENT,
            radius = 8,
        )
        name.setTextColor(ink)
        meta.setTextColor(
            when {
                focused -> TvStyle.background
                !active && health == StreamHealth.ALIVE -> 0xFF52D17C.toInt()
                !active && health == StreamHealth.DEAD -> 0xFF7B8494.toInt()
                else -> TvStyle.muted
            },
        )
    }

    private fun groupChip(label: String, idx: Int, onClick: () -> Unit): TextView {
        return TextView(activity).apply {
            text = label
            textSize = 12f
            maxLines = 1
            isFocusable = true
            isClickable = true
            setPadding(dp(12), dp(7), dp(12), dp(7))
            paintChip(this, focused = false, selected = idx == browsingGroupIndex, accent = false)
            setOnFocusChangeListener { _, focused ->
                paintChip(this, focused = focused, selected = idx == browsingGroupIndex, accent = false)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun pill(label: String, selected: Boolean = false, accent: Boolean = false, onClick: (View) -> Unit): TextView {
        return TextView(activity).apply {
            text = label
            textSize = 12f
            maxLines = 1
            isFocusable = true
            isClickable = true
            setPadding(dp(12), dp(7), dp(12), dp(7))
            paintChip(this, focused = false, selected = selected, accent = accent)
            setOnFocusChangeListener { _, focused ->
                paintChip(this, focused = focused, selected = selected, accent = accent)
            }
            setOnClickListener { onClick(this) }
        }
    }

    private fun paintChip(view: TextView, focused: Boolean, selected: Boolean, accent: Boolean) {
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
        view.background = TvStyle.shape(activity, fill, border = if (selected) TvStyle.accent else TvStyle.outline, radius = 9)
        view.setTextColor(ink)
    }

    private fun updateSourceLabel() {
        val src = currentSource ?: return
        val total = groups.sumOf { it.channels.size }
        sourceLabel.text = if (healthText.isNotBlank()) "${src.name}（${total}台 · $healthText）"
        else "${src.name}（共 ${total} 台）"
    }

    private fun startGroupPrecheck(groupIdx: Int) {
        val group = groups.getOrNull(groupIdx) ?: return
        healthText = "后台测活中…"
        updateSourceLabel()
        healthChecker.precheckChannels(group.channels, maxChannels = 30) { checked, total, aliveCount ->
            main.post {
                if (closed) return@post
                healthText = if (checked < total) "后台测活 $checked/$total · 可播 $aliveCount"
                else "已测活 ${aliveCount}/${total} 台秒播"
                updateSourceLabel()
                if (checked == total || checked % 3 == 0) {
                    refreshAllHealthBadges()
                }
            }
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
