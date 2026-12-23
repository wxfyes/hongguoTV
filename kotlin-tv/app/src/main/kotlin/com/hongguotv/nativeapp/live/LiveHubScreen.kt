// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.live

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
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
import androidx.media3.datasource.DefaultHttpDataSource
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
import java.util.concurrent.Executors

/**
 * TV 端「有线电视机顶盒」风格直播大厅：
 * - 左侧（54%）：16:9 实时电视小窗画面，进页面自动播放，焦点移到画面按 OK 立即全屏！
 *   小窗下方展示当前台名、线路状态与快捷「全屏播放」「切换线路」按钮；
 * - 右侧（46%）：电视节目单（顶部频道分组 + 下方上下滚动频道列表），选台即刻在小窗切换，
 *   再点一次当前台或移至左侧画面按 OK 进入全屏播放（全屏下照样支持左侧呼出节目单换台）。
 */
@OptIn(UnstableApi::class)
internal class LiveHubScreen(
    private val activity: Activity,
    private val tools: TvTools,
    private val onOpenPhoneConfig: (View) -> Unit,
) : LinearLayout(activity) {

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "hongguotv-live-loader").apply { isDaemon = true }
    }
    private lateinit var healthChecker: LiveHealthChecker
    @Volatile private var closed = false
    private var requestSerial = 0
    private var healthText = ""

    private var availableSources: List<TvBoxLiveSource> = emptyList()
    private var currentSource: TvBoxLiveSource? = null
    private var groups: List<LiveGroup> = emptyList()

    private var browsingGroupIndex = 0
    private var playingGroupIndex = 0
    private var playingChannelIndex = 0
    private var playingStreamIndex = 0
    private var autoFailoverCount = 0

    private var previewPlayer: ExoPlayer? = null
    private var launchedFullScreen = false

    private val sourceLabel = TextView(activity).apply {
        textSize = 13f
        setTextColor(TvStyle.muted)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val previewBox = FrameLayout(activity)
    private val previewPlayerView = PlayerView(activity).apply {
        useController = false
        resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
        isFocusable = false
    }
    private val previewStatus = TextView(activity).apply {
        text = "正在加载电视直播源…"
        textSize = 13f
        setTextColor(Color.WHITE)
        setPadding(dp(12), dp(8), dp(12), dp(8))
        setBackgroundColor(0xB8000000.toInt())
    }
    private val previewHint = TextView(activity).apply {
        text = "按确认键全屏观看"
        textSize = 11f
        setTextColor(Color.WHITE)
        setPadding(dp(10), dp(4), dp(10), dp(4))
        setBackgroundColor(0xB8000000.toInt())
    }
    private val nowPlayingTitle = TextView(activity).apply {
        text = "准备中…"
        textSize = 17f
        setTextColor(TvStyle.text)
        setTypeface(typeface, android.graphics.Typeface.BOLD)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val nowPlayingMeta = TextView(activity).apply {
        text = "方向键右侧选台 · 焦点移到画面按确认键全屏"
        textSize = 12f
        setTextColor(TvStyle.muted)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val groupRow = LinearLayout(activity).apply { orientation = HORIZONTAL }
    private val channelList = LinearLayout(activity).apply { orientation = VERTICAL }
    private lateinit var firstFocusable: View

    private val previewTimeoutTask = Runnable { tryNextPreviewStream("连接超时") }

    init {
        orientation = VERTICAL
        TvBoxEngine.ensureInit(activity, activity)
        healthChecker = LiveHealthChecker(TvBoxEngine.http)

        // 顶部精简工具栏
        val header = LinearLayout(activity).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(activity).apply {
            text = "电视直播"
            textSize = 21f
            setTextColor(TvStyle.text)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        header.addView(title, LayoutParams(-2, -2).apply { rightMargin = dp(12) })
        header.addView(sourceLabel, LayoutParams(0, -2, 1f).apply { rightMargin = dp(10) })

        val switchBtn = pill("切换直播源") { showSourcePicker(it) }
        val refreshBtn = pill("更新测活") {
            LiveHealthCache.clear()
            loadCurrentSource(forceConfig = true)
        }
        val phoneBtn = pill("扫码配源") { onOpenPhoneConfig(it) }
        header.addView(switchBtn, LayoutParams(-2, -2).apply { rightMargin = dp(8) })
        header.addView(refreshBtn, LayoutParams(-2, -2).apply { rightMargin = dp(8) })
        header.addView(phoneBtn, LayoutParams(-2, -2))
        addView(header, LayoutParams(-1, -2).apply { bottomMargin = dp(12) })

        // 主体：机顶盒左右分栏（左小窗实时画面 + 右节目单）
        val split = LinearLayout(activity).apply { orientation = HORIZONTAL }

        // 左侧：16:9 小窗画面 + 频道信息 + 快捷按钮
        val leftPane = LinearLayout(activity).apply { orientation = VERTICAL }
        previewBox.apply {
            isFocusable = true
            isClickable = true
            setPadding(dp(3), dp(3), dp(3), dp(3))
            addView(previewPlayerView, FrameLayout.LayoutParams(-1, -1))
            addView(previewStatus, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
            addView(
                previewHint,
                FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply {
                    setMargins(dp(8), 0, dp(8), dp(8))
                },
            )
            fun paint(focused: Boolean) {
                background = TvStyle.shape(
                    activity,
                    Color.BLACK,
                    border = if (focused) TvStyle.accent else TvStyle.outline,
                    radius = 10,
                )
                previewHint.text = if (focused) "★ 按确认键立即全屏观看" else "移至画面按确认键全屏"
                previewHint.setBackgroundColor(if (focused) TvStyle.accent else 0xB8000000.toInt())
            }
            paint(false)
            setOnFocusChangeListener { _, focused -> paint(focused) }
            setOnClickListener { openFullScreen() }
        }
        firstFocusable = previewBox
        leftPane.addView(previewBox, LayoutParams(-1, dp(250)).apply { bottomMargin = dp(12) })

        leftPane.addView(nowPlayingTitle, LayoutParams(-1, -2).apply { bottomMargin = dp(4) })
        leftPane.addView(nowPlayingMeta, LayoutParams(-1, -2).apply { bottomMargin = dp(12) })

        val leftActions = LinearLayout(activity).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val fullBtn = pill("全屏播放", accent = true) { openFullScreen() }
        val nextLineBtn = pill("切换线路") { stepPreviewStream() }
        leftActions.addView(fullBtn, LayoutParams(-2, -2).apply { rightMargin = dp(10) })
        leftActions.addView(nextLineBtn, LayoutParams(-2, -2))
        leftPane.addView(leftActions, LayoutParams(-1, -2))

        // 右侧：节目单（分组横栏 + 频道列表）
        val rightPane = LinearLayout(activity).apply {
            orientation = VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = TvStyle.shape(activity, TvStyle.surface, border = TvStyle.outline, radius = 12)
        }
        val epgHeading = TextView(activity).apply {
            text = "电视节目单（选台实时预览 · 再按确认全屏）"
            textSize = 12f
            setTextColor(TvStyle.muted)
        }
        rightPane.addView(epgHeading, LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

        val groupScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            isFocusable = false
            addView(groupRow)
        }
        rightPane.addView(groupScroll, LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

        val channelScroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            isFocusable = false
            addView(channelList, LayoutParams(-1, -2))
        }
        rightPane.addView(channelScroll, LayoutParams(-1, 0, 1f))

        split.addView(leftPane, LayoutParams(0, -1, 54f).apply { rightMargin = dp(16) })
        split.addView(rightPane, LayoutParams(0, -1, 46f))
        addView(split, LayoutParams(-1, 0, 1f))
    }

    fun entry(): View = firstFocusable

    fun start(focusNav: Boolean) {
        loadCurrentSource(forceConfig = false)
        if (!focusNav) post { previewBox.requestFocus() }
    }

    fun onHostResume() {
        if (closed) return
        if (launchedFullScreen && groups.isNotEmpty()) {
            launchedFullScreen = false
            playingGroupIndex = LiveSessionHolder.lastGroupIndex.coerceIn(0, groups.lastIndex)
            playingChannelIndex = LiveSessionHolder.lastChannelIndex.coerceIn(0, groups[playingGroupIndex].channels.lastIndex)
            playingStreamIndex = LiveSessionHolder.lastStreamIndex
            browsingGroupIndex = playingGroupIndex
            renderGroups()
            renderChannels()
            playPreview(resetFailover = false)
        }
    }

    fun onHostStop() {
        releasePreviewPlayer()
    }

    fun reloadFromConfig() {
        loadCurrentSource(forceConfig = true)
    }

    fun close() {
        closed = true
        requestSerial++
        main.removeCallbacksAndMessages(null)
        releasePreviewPlayer()
        if (::healthChecker.isInitialized) healthChecker.close()
        worker.shutdownNow()
    }

    private fun loadCurrentSource(forceConfig: Boolean) {
        val ticket = ++requestSerial
        releasePreviewPlayer()
        previewStatus.visibility = View.VISIBLE
        previewStatus.text = "正在加载电视直播源…"
        channelList.removeAllViews()
        groupRow.removeAllViews()

        worker.execute {
            try {
                val store = TvBoxEngine.store
                val sources = mutableListOf<TvBoxLiveSource>()
                if (store.customLiveUrl.isNotBlank()) {
                    sources += TvBoxLiveSource("自定义直播源", store.customLiveUrl)
                }
                // 优先把实测 200 OK 的国内 IPv4 多线聚合源排在最前，确保开箱即播。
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
                    // 先对当前台做 2 秒极速挑活线，同时在后台并发预检当前分组前 24 台
                    startGroupPrecheck()
                    val firstCh = groups[playingGroupIndex].channels[playingChannelIndex]
                    previewStatus.visibility = View.VISIBLE
                    previewStatus.text = "正在为 ${firstCh.name} 优选最快线路…"
                    healthChecker.findBestStreamAsync(firstCh) { bestIdx ->
                        main.post {
                            if (closed || ticket != requestSerial) return@post
                            playingStreamIndex = bestIdx
                            autoFailoverCount = 0
                            playPreview(resetFailover = false)
                        }
                    }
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

    private fun playPreview(resetFailover: Boolean) {
        val group = groups.getOrNull(playingGroupIndex) ?: return
        val ch = group.channels.getOrNull(playingChannelIndex) ?: return
        val ordered = LiveHealthCache.orderedStreams(ch.streams)
        if (resetFailover) {
            playingStreamIndex = 0
            autoFailoverCount = 0
        }
        val stream = ordered.getOrNull(playingStreamIndex) ?: ordered.first()
        TvBoxEngine.store.lastLiveGroup = group.name
        TvBoxEngine.store.lastLiveChannel = ch.name
        LiveSessionHolder.lastGroupIndex = playingGroupIndex
        LiveSessionHolder.lastChannelIndex = playingChannelIndex
        LiveSessionHolder.lastStreamIndex = playingStreamIndex

        nowPlayingTitle.text = "${playingChannelIndex + 1}. ${ch.name}"
        nowPlayingMeta.text = "${group.name} · 线路 ${playingStreamIndex + 1}/${ch.streams.size} · 移至画面按 OK 全屏"
        previewStatus.visibility = View.VISIBLE
        previewStatus.text = "正在连接 ${ch.name}（线路 ${playingStreamIndex + 1}/${ch.streams.size}）…"

        releasePreviewPlayer()
        main.removeCallbacks(previewTimeoutTask)
        main.postDelayed(previewTimeoutTask, 7_000L)

        val ua = stream.headers["User-Agent"] ?: stream.headers["user-agent"] ?: Util.CHROME
        val httpFactory = DefaultHttpDataSource.Factory()
            .setUserAgent(ua)
            .setConnectTimeoutMs(5_000)
            .setReadTimeoutMs(8_000)
            .setAllowCrossProtocolRedirects(true)
            .apply {
                if (stream.headers.isNotEmpty()) setDefaultRequestProperties(stream.headers)
            }
        val exo = ExoPlayer.Builder(activity, playbackRenderers(activity, null) { VideoDecoderMode.AUTOMATIC })
            .setMediaSourceFactory(DefaultMediaSourceFactory(httpFactory))
            .build()
        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY) {
                    main.removeCallbacks(previewTimeoutTask)
                    previewStatus.visibility = View.GONE
                    LiveHealthCache.put(stream.url, alive = true, latencyMs = 500L)
                } else if (state == Player.STATE_ENDED) {
                    tryNextPreviewStream("流结束")
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                main.removeCallbacks(previewTimeoutTask)
                LiveHealthCache.put(stream.url, alive = false, latencyMs = 9999L)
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
        if (ch.streams.size > 1 && autoFailoverCount + 1 < ch.streams.size) {
            autoFailoverCount++
            playingStreamIndex = (playingStreamIndex + 1) % ch.streams.size
            playPreview(resetFailover = false)
        } else {
            previewStatus.visibility = View.VISIBLE
            previewStatus.text = "${ch.name} 暂时无法连接（$reason），请右侧换台或切换直播源"
        }
    }

    private fun stepPreviewStream() {
        val ch = groups.getOrNull(playingGroupIndex)?.channels?.getOrNull(playingChannelIndex) ?: return
        if (ch.streams.size <= 1) {
            previewStatus.visibility = View.VISIBLE
            previewStatus.text = "${ch.name} 仅有 1 条线路"
            main.postDelayed({ if (previewPlayer?.isPlaying == true) previewStatus.visibility = View.GONE }, 2000L)
            return
        }
        playingStreamIndex = (playingStreamIndex + 1) % ch.streams.size
        autoFailoverCount = 0
        playPreview(resetFailover = false)
    }

    private fun openFullScreen() {
        if (groups.isEmpty()) return
        // 进全屏前释放小窗解码器，防止 Android 6.0 老电视双路硬解抢解码器冲突。
        releasePreviewPlayer()
        launchedFullScreen = true
        LiveSessionHolder.groups = groups
        val intent = Intent(activity, LivePlayerActivity::class.java)
            .putExtra("groupIndex", playingGroupIndex)
            .putExtra("channelIndex", playingChannelIndex)
            .putExtra("streamIndex", playingStreamIndex)
        activity.startActivity(intent)
    }

    private fun releasePreviewPlayer() {
        main.removeCallbacks(previewTimeoutTask)
        previewPlayer?.release()
        previewPlayer = null
        previewPlayerView.player = null
    }

    private fun renderGroups() {
        groupRow.removeAllViews()
        groups.forEachIndexed { idx, group ->
            val chip = pill("${group.name}(${group.channels.size})", selected = idx == browsingGroupIndex) {
                if (browsingGroupIndex != idx) {
                    browsingGroupIndex = idx
                    renderGroups()
                    renderChannels()
                    startGroupPrecheck()
                }
            }
            groupRow.addView(chip, LayoutParams(-2, -2).apply { rightMargin = dp(6) })
        }
    }

    private fun renderChannels() {
        channelList.removeAllViews()
        val group = groups.getOrNull(browsingGroupIndex) ?: return
        group.channels.forEachIndexed { idx, channel ->
            val isCurrent = browsingGroupIndex == playingGroupIndex && idx == playingChannelIndex
            val row = channelRow(channel, idx + 1, isCurrent) {
                if (isCurrent) {
                    openFullScreen()
                } else {
                    playingGroupIndex = browsingGroupIndex
                    playingChannelIndex = idx
                    renderChannels()
                    playPreview(resetFailover = true)
                }
            }
            channelList.addView(row, LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
        }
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
            loadCurrentSource(forceConfig = false)
        })
    }

    private fun channelRow(channel: LiveChannel, number: Int, active: Boolean, onClick: () -> Unit): LinearLayout {
        val row = LinearLayout(activity).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            isClickable = true
            setPadding(dp(12), dp(9), dp(12), dp(9))
        }
        val name = TextView(activity).apply {
            text = (if (active) "▶ " else "") + "$number. ${channel.name}"
            textSize = 14f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val meta = TextView(activity).apply {
            val health = LiveHealthCache.channelStatus(channel)
            text = when {
                active -> "正在看 · 再按全屏"
                health == StreamHealth.ALIVE -> "● 可播 · ${channel.streams.size}线"
                health == StreamHealth.DEAD -> "× 暂不可用"
                else -> "${channel.streams.size} 线"
            }
            textSize = 11f
        }
        row.addView(name, LayoutParams(0, -2, 1f).apply { rightMargin = dp(8) })
        row.addView(meta, LayoutParams(-2, -2))
        fun paint(focused: Boolean) {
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
            val health = LiveHealthCache.channelStatus(channel)
            meta.setTextColor(
                when {
                    focused -> TvStyle.background
                    !active && health == StreamHealth.ALIVE -> 0xFF52D17C.toInt()
                    !active && health == StreamHealth.DEAD -> 0xFF7B8494.toInt()
                    else -> TvStyle.muted
                },
            )
        }
        paint(false)
        row.setOnFocusChangeListener { _, focused -> paint(focused) }
        row.setOnClickListener { onClick() }
        return row
    }

    private fun pill(label: String, selected: Boolean = false, accent: Boolean = false, onClick: (View) -> Unit): TextView {
        return TextView(activity).apply {
            text = label
            textSize = 12f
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
                background = TvStyle.shape(activity, fill, border = if (selected) TvStyle.accent else TvStyle.outline, radius = 9)
                setTextColor(ink)
            }
            paint(false)
            setOnFocusChangeListener { _, focused -> paint(focused) }
            setOnClickListener { onClick(this) }
        }
    }

    private fun updateSourceLabel() {
        val src = currentSource ?: return
        val total = groups.sumOf { it.channels.size }
        sourceLabel.text = if (healthText.isNotBlank()) "${src.name}（${total}台 · $healthText）"
        else "${src.name}（共 ${total} 台）"
    }

    private fun startGroupPrecheck() {
        val group = groups.getOrNull(browsingGroupIndex) ?: return
        healthText = "后台测活中…"
        updateSourceLabel()
        healthChecker.precheckChannels(group.channels, maxChannels = 24) { checked, total, aliveCount ->
            main.post {
                if (closed) return@post
                healthText = if (checked < total) "后台测活 $checked/$total · 可播 $aliveCount"
                else "已测活 ${aliveCount}/${total} 台秒播"
                updateSourceLabel()
                // 每完成 4 台或全部结束时静默刷新节目单绿色可播标记（不抢焦点）
                if (checked == total || checked % 4 == 0) {
                    refreshChannelHealthBadges()
                }
            }
        }
    }

    private fun refreshChannelHealthBadges() {
        val group = groups.getOrNull(browsingGroupIndex) ?: return
        val count = minOf(channelList.childCount, group.channels.size)
        for (i in 0 until count) {
            val row = channelList.getChildAt(i) as? LinearLayout ?: continue
            val meta = row.getChildAt(1) as? TextView ?: continue
            val ch = group.channels[i]
            val active = browsingGroupIndex == playingGroupIndex && i == playingChannelIndex
            if (active) continue
            val health = LiveHealthCache.channelStatus(ch)
            meta.text = when (health) {
                StreamHealth.ALIVE -> "● 可播 · ${ch.streams.size}线"
                StreamHealth.DEAD -> "× 暂不可用"
                StreamHealth.UNKNOWN -> "${ch.streams.size} 线"
            }
            if (!row.hasFocus()) {
                meta.setTextColor(
                    when (health) {
                        StreamHealth.ALIVE -> 0xFF52D17C.toInt()
                        StreamHealth.DEAD -> 0xFF7B8494.toInt()
                        StreamHealth.UNKNOWN -> TvStyle.muted
                    },
                )
            }
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
