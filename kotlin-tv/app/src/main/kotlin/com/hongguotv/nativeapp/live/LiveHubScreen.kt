// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp.live

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.hongguotv.nativeapp.TvStyle
import com.hongguotv.nativeapp.TvTools
import com.hongguotv.nativeapp.tvbox.TvBoxEngine
import com.hongguotv.nativeapp.tvbox.TvBoxLiveSource
import java.util.concurrent.Executors

/**
 * TV 端独立「直播」入口大厅：
 * - 自动聚合：手机扫码自定义直播源 + 饭太硬等 TVBox 配置内 lives + 预置国内加速备用源
 * - 支持一键续看上次频道、分组筛选、四列遥控网格选台，点击进入全屏 LivePlayerActivity
 */
internal class LiveHubScreen(
    private val activity: Activity,
    private val tools: TvTools,
    private val onOpenPhoneConfig: (View) -> Unit,
) : LinearLayout(activity) {

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "hongguotv-live-loader").apply { isDaemon = true }
    }
    @Volatile private var closed = false
    private var requestSerial = 0

    private var availableSources: List<TvBoxLiveSource> = emptyList()
    private var currentSource: TvBoxLiveSource? = null
    private var groups: List<LiveGroup> = emptyList()
    private var selectedGroupIndex = 0

    private val sourceLabel = TextView(activity).apply {
        textSize = 13f
        setTextColor(TvStyle.muted)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val statusText = TextView(activity).apply {
        textSize = 14f
        setTextColor(TvStyle.muted)
        setPadding(0, dp(16), 0, dp(16))
    }
    private val groupRow = LinearLayout(activity).apply { orientation = HORIZONTAL }
    private val channelContainer = LinearLayout(activity).apply { orientation = VERTICAL }
    private val resumeRow = LinearLayout(activity).apply { orientation = HORIZONTAL }
    private lateinit var firstFocusable: View

    init {
        orientation = VERTICAL
        TvBoxEngine.ensureInit(activity, activity)

        // 顶部栏
        val header = LinearLayout(activity).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(activity).apply {
            text = "电视直播"
            textSize = 22f
            setTextColor(TvStyle.text)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        header.addView(title, LayoutParams(-2, -2).apply { rightMargin = dp(14) })
        header.addView(sourceLabel, LayoutParams(0, -2, 1f).apply { rightMargin = dp(10) })

        val switchBtn = pill("切换直播源") { showSourcePicker(it) }
        val refreshBtn = pill("刷新") { loadCurrentSource(forceConfig = true) }
        val phoneBtn = pill("扫码配源") { onOpenPhoneConfig(it) }
        firstFocusable = switchBtn
        header.addView(switchBtn, LayoutParams(-2, -2).apply { rightMargin = dp(8) })
        header.addView(refreshBtn, LayoutParams(-2, -2).apply { rightMargin = dp(8) })
        header.addView(phoneBtn, LayoutParams(-2, -2))
        addView(header, LayoutParams(-1, -2).apply { bottomMargin = dp(12) })

        // 续看栏
        addView(resumeRow, LayoutParams(-1, -2).apply { bottomMargin = dp(10) })

        // 分组横向滚动条
        val groupScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            isFocusable = false
            addView(groupRow)
        }
        addView(groupScroll, LayoutParams(-1, -2).apply { bottomMargin = dp(12) })

        // 状态提示
        addView(statusText, LayoutParams(-1, -2))

        // 频道网格滚动区
        val scroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            isFocusable = false
            addView(channelContainer, LayoutParams(-1, -2))
        }
        addView(scroll, LayoutParams(-1, 0, 1f))
    }

    fun entry(): View = firstFocusable

    fun start(focusNav: Boolean) {
        loadCurrentSource(forceConfig = false)
        if (!focusNav) post { firstFocusable.requestFocus() }
    }

    fun reloadFromConfig() {
        loadCurrentSource(forceConfig = true)
    }

    fun close() {
        closed = true
        requestSerial++
        worker.shutdownNow()
    }

    private fun loadCurrentSource(forceConfig: Boolean) {
        val ticket = ++requestSerial
        statusText.visibility = View.VISIBLE
        statusText.text = "正在加载直播频道列表…"
        channelContainer.removeAllViews()
        groupRow.removeAllViews()
        resumeRow.removeAllViews()

        worker.execute {
            try {
                val store = TvBoxEngine.store
                val sources = mutableListOf<TvBoxLiveSource>()
                if (store.customLiveUrl.isNotBlank()) {
                    sources += TvBoxLiveSource("自定义直播源", store.customLiveUrl)
                }
                val config = runCatching { TvBoxEngine.loadConfig(forceReload = forceConfig) }.getOrNull()
                if (config != null) {
                    sources += config.lives
                }
                sources += LiveParser.DEFAULT_FALLBACK_SOURCES
                val distinctSources = sources.distinctBy { it.url }

                val preferred = distinctSources.firstOrNull { it.url == store.selectedLiveSourceUrl }
                    ?: distinctSources.first()

                // 尝试首选源；若失败且非手动指定，自动回退试下一个备用源，确保开箱即用。
                var loadedGroups: List<LiveGroup> = emptyList()
                var usedSource = preferred
                var lastError: Throwable? = null
                val tryOrder = listOf(preferred) + distinctSources.filterNot { it.url == preferred.url }.take(2)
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
                    selectedGroupIndex = groups.indexOfFirst { it.name == lastGroup }.takeIf { it >= 0 } ?: 0
                    sourceLabel.text = "当前：${usedSource.name}（共 ${groups.sumOf { it.channels.size }} 台）"
                    statusText.visibility = View.GONE
                    renderResumeBar()
                    renderGroups()
                    renderChannels()
                }
            } catch (e: Throwable) {
                main.post {
                    if (closed || ticket != requestSerial) return@post
                    statusText.visibility = View.VISIBLE
                    statusText.text = "加载直播源失败：${e.message ?: "请检查网络或点击上方「切换直播源」/「扫码配源」"}"
                }
            }
        }
    }

    private fun renderResumeBar() {
        resumeRow.removeAllViews()
        if (groups.isEmpty()) return
        val store = TvBoxEngine.store
        var gIdx = groups.indexOfFirst { it.name == store.lastLiveGroup }.takeIf { it >= 0 } ?: 0
        var cIdx = groups[gIdx].channels.indexOfFirst { it.name == store.lastLiveChannel }.takeIf { it >= 0 } ?: 0
        val ch = groups[gIdx].channels.getOrNull(cIdx) ?: return
        val label = if (store.lastLiveChannel.isNotBlank()) "继续观看：${ch.name}（全屏直播）" else "立即进入全屏直播：${ch.name}"
        val btn = pill(label, accent = true) { openPlayer(gIdx, cIdx) }
        resumeRow.addView(btn, LayoutParams(-2, -2))
    }

    private fun renderGroups() {
        groupRow.removeAllViews()
        groups.forEachIndexed { idx, group ->
            val selected = idx == selectedGroupIndex
            val chip = pill("${group.name} (${group.channels.size})", selected = selected) {
                if (selectedGroupIndex != idx) {
                    selectedGroupIndex = idx
                    renderGroups()
                    renderChannels()
                }
            }
            groupRow.addView(chip, LayoutParams(-2, -2).apply { rightMargin = dp(8) })
        }
    }

    private fun renderChannels() {
        channelContainer.removeAllViews()
        val group = groups.getOrNull(selectedGroupIndex) ?: return
        val cols = 4
        var row: LinearLayout? = null
        group.channels.forEachIndexed { idx, channel ->
            if (idx % cols == 0) {
                row = LinearLayout(activity).apply { orientation = HORIZONTAL }
                channelContainer.addView(row, LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
            }
            val card = channelCard(channel, idx + 1) {
                openPlayer(selectedGroupIndex, idx)
            }
            row!!.addView(
                card,
                LayoutParams(0, dp(64), 1f).apply {
                    if (idx % cols < cols - 1) rightMargin = dp(10)
                },
            )
        }
        val rem = group.channels.size % cols
        if (rem != 0 && row != null) {
            for (i in rem until cols) {
                row!!.addView(View(activity), LayoutParams(0, dp(64), 1f).apply {
                    if (i < cols - 1) rightMargin = dp(10)
                })
            }
        }
    }

    private fun openPlayer(groupIndex: Int, channelIndex: Int) {
        val group = groups.getOrNull(groupIndex) ?: return
        val ch = group.channels.getOrNull(channelIndex) ?: return
        TvBoxEngine.store.lastLiveGroup = group.name
        TvBoxEngine.store.lastLiveChannel = ch.name
        LiveSessionHolder.groups = groups
        val intent = Intent(activity, LivePlayerActivity::class.java)
            .putExtra("groupIndex", groupIndex)
            .putExtra("channelIndex", channelIndex)
        activity.startActivity(intent)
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

    private fun channelCard(channel: LiveChannel, number: Int, onClick: () -> Unit): LinearLayout {
        val card = LinearLayout(activity).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            isClickable = true
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        val name = TextView(activity).apply {
            text = "$number. ${channel.name}"
            textSize = 14f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(TvStyle.text)
        }
        val meta = TextView(activity).apply {
            text = "${channel.streams.size} 条线路"
            textSize = 11f
            setTextColor(TvStyle.muted)
        }
        card.addView(name)
        card.addView(meta)
        fun paint(focused: Boolean) {
            card.background = TvStyle.shape(
                activity,
                if (focused) TvStyle.text else TvStyle.surface,
                border = if (focused) TvStyle.accent else TvStyle.outline,
                radius = 10,
            )
            name.setTextColor(if (focused) TvStyle.background else TvStyle.text)
            meta.setTextColor(if (focused) TvStyle.background else TvStyle.muted)
        }
        paint(false)
        card.setOnFocusChangeListener { _, focused -> paint(focused) }
        card.setOnClickListener { onClick() }
        return card
    }

    private fun pill(label: String, selected: Boolean = false, accent: Boolean = false, onClick: (View) -> Unit): TextView {
        return TextView(activity).apply {
            text = label
            textSize = 13f
            maxLines = 1
            isFocusable = true
            isClickable = true
            setPadding(dp(14), dp(8), dp(14), dp(8))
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
                background = TvStyle.shape(activity, fill, border = if (selected) TvStyle.accent else TvStyle.outline, radius = 10)
                setTextColor(ink)
            }
            paint(false)
            setOnFocusChangeListener { _, focused -> paint(focused) }
            setOnClickListener { onClick(this) }
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
