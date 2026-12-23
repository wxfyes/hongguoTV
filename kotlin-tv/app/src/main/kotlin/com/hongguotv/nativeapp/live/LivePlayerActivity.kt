// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.live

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
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.github.catvod.utils.Util
import com.hongguotv.nativeapp.TvStyle
import com.hongguotv.nativeapp.VideoDecoderMode
import com.hongguotv.nativeapp.playbackRenderers
import com.hongguotv.nativeapp.tvbox.TvBoxEngine
import com.hongguotv.nativeapp.tvbox.TvBoxSiteClient

/**
 * 独立全屏电视直播播放器 Activity：
 * - ↑ / ↓ 换台（跨组循环）
 * - ← / → 切换当前台备用线路
 * - 确认键 / 菜单键 呼出左侧透明「分组 + 频道」抽屉
 * - 播放失败或 10 秒超时自动静默切换下一条备用线路
 */
@OptIn(UnstableApi::class)
class LivePlayerActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var healthChecker: LiveHealthChecker
    private var player: ExoPlayer? = null
    private var playSerial = 0
    private lateinit var playerView: PlayerView
    private lateinit var hudBox: LinearLayout
    private lateinit var hudTitle: TextView
    private lateinit var hudSub: TextView
    private lateinit var statusOverlay: TextView
    private lateinit var drawer: LinearLayout
    private lateinit var drawerGroups: LinearLayout
    private lateinit var drawerChannels: LinearLayout

    private var groups: List<LiveGroup> = emptyList()
    private var groupIndex = 0
    private var channelIndex = 0
    private var streamIndex = 0
    private var drawerGroupIndex = 0
    private var autoFailoverCount = 0

    private val hideHudTask = Runnable { hudBox.visibility = View.GONE }
    private val timeoutTask = Runnable { tryNextStreamOnFailure("线路连接超时") }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        TvBoxEngine.ensureInit(this, this)
        healthChecker = LiveHealthChecker(TvBoxEngine.http)
        groups = LiveSessionHolder.groups
        if (groups.isEmpty()) {
            finish()
            return
        }
        groupIndex = intent.getIntExtra("groupIndex", 0).coerceIn(0, groups.lastIndex)
        channelIndex = intent.getIntExtra("channelIndex", 0).coerceIn(0, groups[groupIndex].channels.lastIndex)
        streamIndex = intent.getIntExtra("streamIndex", 0).coerceIn(0, groups[groupIndex].channels[channelIndex].streams.lastIndex)
        drawerGroupIndex = groupIndex

        buildUi()
        playCurrent(resetFailover = false)
    }

    private fun buildUi() {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        playerView = PlayerView(this).apply {
            useController = false
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            keepScreenOn = true
        }
        root.addView(playerView, FrameLayout.LayoutParams(-1, -1))

        // 左上角频道信息 HUD
        hudBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(12), dp(22), dp(12))
            background = TvStyle.shape(this@LivePlayerActivity, 0xCC10141C.toInt(), border = TvStyle.accent, radius = 12)
        }
        hudTitle = TextView(this).apply {
            textSize = 20f
            setTextColor(Color.WHITE)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        hudSub = TextView(this).apply {
            textSize = 13f
            setTextColor(0xFFB8C4D4.toInt())
        }
        hudBox.addView(hudTitle)
        hudBox.addView(hudSub)
        root.addView(
            hudBox,
            FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply {
                setMargins(dp(28), dp(24), dp(28), 0)
            },
        )

        // 居中缓冲/报错提示
        statusOverlay = TextView(this).apply {
            textSize = 16f
            setTextColor(Color.WHITE)
            setPadding(dp(20), dp(12), dp(20), dp(12))
            background = TvStyle.shape(this@LivePlayerActivity, 0xBB0D1117.toInt(), radius = 10)
            visibility = View.GONE
        }
        root.addView(statusOverlay, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))

        // 左侧双列选台抽屉
        drawer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(0xE810141C.toInt())
            setPadding(dp(14), dp(18), dp(14), dp(18))
            visibility = View.GONE
        }
        drawerGroups = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        drawerChannels = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val gScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            isFocusable = false
            addView(drawerGroups)
        }
        val cScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            isFocusable = false
            addView(drawerChannels)
        }
        drawer.addView(gScroll, LinearLayout.LayoutParams(dp(150), -1).apply { rightMargin = dp(10) })
        drawer.addView(cScroll, LinearLayout.LayoutParams(dp(240), -1))
        root.addView(drawer, FrameLayout.LayoutParams(-2, -1, Gravity.START))

        setContentView(root)
    }

    private fun currentChannel(): LiveChannel = groups[groupIndex].channels[channelIndex]

    private fun playCurrent(resetFailover: Boolean) {
        val group = groups[groupIndex]
        val ch = group.channels[channelIndex]
        if (resetFailover) {
            val ticket = ++playSerial
            streamIndex = 0
            autoFailoverCount = 0
            releasePlayer()
            showHud("${channelIndex + 1}. ${ch.name}", "${group.name} · 共 ${ch.streams.size} 条备线  |  ↑↓换台  ←→切源  确认键节目单")
            showStatus("正在为 ${ch.name} 竞速挑最快线路…")
            healthChecker.raceBestStreamAsync(ch) { _, bestIdx, _ ->
                main.post {
                    if (isDestroyed || ticket != playSerial) return@post
                    streamIndex = bestIdx
                    autoFailoverCount = 0
                    playCurrentDirect()
                }
            }
            return
        }
        playCurrentDirect()
    }

    private fun playCurrentDirect() {
        val group = groups[groupIndex]
        val ch = group.channels[channelIndex]
        val ordered = LiveHealthCache.orderedStreams(ch.streams)
        if (ordered.isEmpty()) return
        val stream = ordered.getOrNull(streamIndex) ?: ordered.first()
        TvBoxEngine.store.lastLiveGroup = group.name
        TvBoxEngine.store.lastLiveChannel = ch.name
        LiveSessionHolder.lastGroupIndex = groupIndex
        LiveSessionHolder.lastChannelIndex = channelIndex
        LiveSessionHolder.lastStreamIndex = streamIndex

        showHud("${channelIndex + 1}. ${ch.name}", "${group.name} · 线路 ${streamIndex + 1}/${ordered.size}  |  ↑↓换台  ←→切源  确认键节目单")
        showStatus("正在连接 ${ch.name}（线路 ${streamIndex + 1}/${ordered.size}）…")

        releasePlayer()
        main.removeCallbacks(timeoutTask)
        main.postDelayed(timeoutTask, 5_500L)

        val safeHeaders = TvBoxSiteClient.sanitizeHttpHeaders(stream.headers)
        val ua = safeHeaders["User-Agent"] ?: safeHeaders["user-agent"] ?: Util.CHROME
        val httpFactory = OkHttpDataSource.Factory(TvBoxEngine.http)
            .setUserAgent(ua)
            .apply {
                if (safeHeaders.isNotEmpty()) setDefaultRequestProperties(safeHeaders)
            }

        val exo = ExoPlayer.Builder(this, playbackRenderers(this, null) { VideoDecoderMode.AUTOMATIC })
            .setMediaSourceFactory(DefaultMediaSourceFactory(DefaultDataSource.Factory(this, httpFactory)))
            .build()
        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY) {
                    main.removeCallbacks(timeoutTask)
                    statusOverlay.visibility = View.GONE
                    LiveHealthCache.put(stream.url, alive = true, latencyMs = 300L)
                } else if (state == Player.STATE_ENDED) {
                    tryNextStreamOnFailure("直播流已结束")
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                main.removeCallbacks(timeoutTask)
                LiveHealthCache.put(stream.url, alive = false, latencyMs = 9999L)
                tryNextStreamOnFailure(error.errorCodeName)
            }
        })
        player = exo
        playerView.player = exo
        exo.setMediaItem(MediaItem.fromUri(Uri.parse(stream.url)))
        exo.prepare()
        exo.playWhenReady = true
    }

    private fun tryNextStreamOnFailure(reason: String) {
        val ch = currentChannel()
        val maxTry = minOf(ch.streams.size, 5)
        if (maxTry > 1 && autoFailoverCount + 1 < maxTry) {
            autoFailoverCount++
            streamIndex = (streamIndex + 1) % ch.streams.size
            playCurrentDirect()
        } else {
            showStatus("${ch.name} 播放失败（$reason），请按 ↑↓ 换台或 ←→ 切源")
        }
    }

    private fun stepChannel(delta: Int) {
        val curList = groups[groupIndex].channels
        var nextCh = channelIndex + delta
        var nextGroup = groupIndex
        if (nextCh < 0) {
            nextGroup = (groupIndex - 1 + groups.size) % groups.size
            nextCh = groups[nextGroup].channels.lastIndex
        } else if (nextCh >= curList.size) {
            nextGroup = (groupIndex + 1) % groups.size
            nextCh = 0
        }
        groupIndex = nextGroup
        channelIndex = nextCh
        playCurrent(resetFailover = true)
    }

    private fun stepStream(delta: Int) {
        val ch = currentChannel()
        if (ch.streams.size <= 1) {
            showHud("${channelIndex + 1}. ${ch.name}", "该频道仅有 1 条线路")
            return
        }
        streamIndex = (streamIndex + delta + ch.streams.size) % ch.streams.size
        autoFailoverCount = 0
        playCurrent(resetFailover = false)
    }

    private fun openDrawer() {
        drawerGroupIndex = groupIndex
        drawer.visibility = View.VISIBLE
        renderDrawerGroups()
        renderDrawerChannels(focusCurrent = true)
    }

    private fun closeDrawer() {
        drawer.visibility = View.GONE
    }

    private fun renderDrawerGroups() {
        drawerGroups.removeAllViews()
        groups.forEachIndexed { idx, g ->
            val selected = idx == drawerGroupIndex
            val item = drawerRow(g.name, selected) {
                if (drawerGroupIndex != idx) {
                    drawerGroupIndex = idx
                    updateDrawerGroupVisuals()
                    renderDrawerChannels(focusCurrent = false)
                }
            }
            item.setOnFocusChangeListener { _, focused ->
                if (focused && drawerGroupIndex != idx) {
                    drawerGroupIndex = idx
                    updateDrawerGroupVisuals()
                    renderDrawerChannels(focusCurrent = false)
                } else {
                    paintDrawerRow(item, focused, idx == drawerGroupIndex)
                }
            }
            drawerGroups.addView(item, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(4) })
        }
    }

    private fun updateDrawerGroupVisuals() {
        for (i in 0 until drawerGroups.childCount) {
            val row = drawerGroups.getChildAt(i) as? TextView ?: continue
            paintDrawerRow(row, focused = row.hasFocus(), active = i == drawerGroupIndex)
        }
    }

    private fun renderDrawerChannels(focusCurrent: Boolean) {
        drawerChannels.removeAllViews()
        val g = groups.getOrNull(drawerGroupIndex) ?: return
        var targetView: View? = null
        g.channels.forEachIndexed { idx, ch ->
            val isPlaying = drawerGroupIndex == groupIndex && idx == channelIndex
            val item = drawerRow("${idx + 1}. ${ch.name}", isPlaying) {
                groupIndex = drawerGroupIndex
                channelIndex = idx
                closeDrawer()
                playCurrent(resetFailover = true)
            }
            item.setOnFocusChangeListener { _, focused -> paintDrawerRow(item, focused, isPlaying) }
            if (isPlaying) targetView = item
            drawerChannels.addView(item, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(4) })
        }
        if (focusCurrent) {
            drawerChannels.post { (targetView ?: drawerChannels.getChildAt(0))?.requestFocus() }
        }
    }

    private fun drawerRow(text: String, active: Boolean, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            this.text = text
            textSize = 14f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            isFocusable = true
            isClickable = true
            setPadding(dp(12), dp(9), dp(12), dp(9))
            paintDrawerRow(this, false, active)
            setOnClickListener { onClick() }
        }
    }

    private fun paintDrawerRow(view: TextView, focused: Boolean, active: Boolean) {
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
        view.background = TvStyle.shape(this, fill, radius = 8)
        view.setTextColor(ink)
    }

    private fun showHud(title: String, sub: String) {
        hudTitle.text = title
        hudSub.text = sub
        hudBox.visibility = View.VISIBLE
        main.removeCallbacks(hideHudTask)
        main.postDelayed(hideHudTask, 4_000L)
    }

    private fun showStatus(msg: String) {
        statusOverlay.text = msg
        statusOverlay.visibility = View.VISIBLE
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            if (drawer.visibility == View.VISIBLE) {
                if (event.keyCode == KeyEvent.KEYCODE_BACK || event.keyCode == KeyEvent.KEYCODE_MENU) {
                    closeDrawer()
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP -> {
                    stepChannel(-1)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                    stepChannel(1)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    stepStream(-1)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    stepStream(1)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MENU -> {
                    openDrawer()
                    return true
                }
                KeyEvent.KEYCODE_BACK -> {
                    finish()
                    return true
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
        main.removeCallbacks(timeoutTask)
        main.removeCallbacks(hideHudTask)
        releasePlayer()
    }

    override fun onDestroy() {
        playSerial++
        main.removeCallbacksAndMessages(null)
        if (::healthChecker.isInitialized) healthChecker.close()
        releasePlayer()
        super.onDestroy()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
