// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.mobile.ui

import android.content.Context
import android.net.Uri
import android.view.ViewGroup
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.FullscreenExit
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.List
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.hongguotv.core.live.LiveChannel
import com.hongguotv.core.live.LiveEpgNowNext
import com.hongguotv.core.live.LiveEpgService
import com.hongguotv.core.live.LiveGroup
import com.hongguotv.core.live.LiveHealthCache
import com.hongguotv.core.live.LiveHealthChecker
import com.hongguotv.core.live.LiveParser
import com.hongguotv.core.live.LiveSource
import com.hongguotv.core.live.LiveStream
import com.hongguotv.core.live.StreamHealth
import com.hongguotv.core.vod.VodUrlUtils
import com.hongguotv.mobile.tvbox.MobileTvBoxRuntime
import java.io.Closeable
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(UnstableApi::class)
class MobileLiveController(
    private val appContext: Context,
    private val onToast: (String) -> Unit,
) : Closeable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val checker by lazy {
        MobileTvBoxRuntime.ensureInit(appContext)
        LiveHealthChecker(MobileTvBoxRuntime.http)
    }
    private val switchGen = AtomicInteger(0)

    var sources by mutableStateOf<List<LiveSource>>(LiveParser.DEFAULT_SOURCES)
    var activeSource by mutableStateOf(LiveParser.DEFAULT_SOURCES.first())
    var groups by mutableStateOf<List<LiveGroup>>(emptyList())
    var groupIndex by mutableIntStateOf(0)
    var channelIndex by mutableIntStateOf(0)
    var streamIndex by mutableIntStateOf(0)
    var loading by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var statusText by mutableStateOf("")
    var isFullscreen by mutableStateOf(false)
    var isPlaying by mutableStateOf(false)
    var isBuffering by mutableStateOf(false)
    var healthTick by mutableIntStateOf(0)
    var epgText by mutableStateOf("")
    var epgMap by mutableStateOf<Map<String, String>>(emptyMap())

    private var activeChannel: LiveChannel? = null
    private var activeStreamUrl: String = ""
    private var loadJob: Job? = null
    private var timeoutJob: Job? = null

    val exoPlayer: ExoPlayer by lazy {
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(2_500, 12_000, 500, 1_000)
            .build()
        val renderersFactory = DefaultRenderersFactory(appContext).setEnableDecoderFallback(true)
        ExoPlayer.Builder(appContext, renderersFactory).setLoadControl(loadControl).build().apply {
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
                statusText = ""
                if (activeStreamUrl.isNotBlank()) {
                    LiveHealthCache.put(activeStreamUrl, alive = true, latencyMs = 250L)
                    healthTick++
                }
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            timeoutJob?.cancel()
            if (activeStreamUrl.isNotBlank()) {
                LiveHealthCache.put(activeStreamUrl, alive = false, latencyMs = 9999L)
                healthTick++
            }
            tryNextStream()
        }
    }

    fun ensureLoaded(forceReload: Boolean = false) {
        MobileTvBoxRuntime.ensureInit(appContext)
        rebuildSourceList()
        if (!forceReload && groups.isNotEmpty()) {
            if (!exoPlayer.isPlaying && activeChannel != null) exoPlayer.play()
            return
        }
        val savedUrl = MobileTvBoxRuntime.store.selectedLiveSourceUrl
        val picked = sources.firstOrNull { it.url == savedUrl } ?: sources.first()
        loadSource(picked)
    }

    private fun rebuildSourceList() {
        val list = mutableListOf<LiveSource>()
        val custom = MobileTvBoxRuntime.store.customLiveUrl
        if (custom.isNotBlank()) list += LiveSource("自定义直播源", custom)
        list += LiveParser.DEFAULT_SOURCES
        sources = list.distinctBy { it.url }
    }

    fun loadSource(source: LiveSource) {
        activeSource = source
        MobileTvBoxRuntime.store.selectedLiveSourceUrl = source.url
        loadJob?.cancel()
        loading = true
        error = null
        statusText = "正在聚合直播频道…"
        loadJob = scope.launch {
            val res = withContext(Dispatchers.IO) { runCatching { LiveParser.fetch(MobileTvBoxRuntime.http, source) } }
            loading = false
            res.onSuccess { fetched ->
                groups = fetched
                val lastG = MobileTvBoxRuntime.store.lastLiveGroup
                val lastC = MobileTvBoxRuntime.store.lastLiveChannel
                val gIdx = fetched.indexOfFirst { it.name == lastG }.takeIf { it >= 0 } ?: 0
                val cIdx = fetched[gIdx].channels.indexOfFirst { it.name == lastC }.takeIf { it >= 0 } ?: 0
                groupIndex = gIdx
                channelIndex = cIdx
                precheckGroup(fetched[gIdx])
                playChannel(gIdx, cIdx)
            }.onFailure { err ->
                error = err.message ?: "加载直播源失败"
                statusText = ""
            }
        }
    }

    fun setCustomLiveUrl(url: String) {
        MobileTvBoxRuntime.store.customLiveUrl = url.trim()
        rebuildSourceList()
        if (url.trim().isNotEmpty()) loadSource(sources.first())
    }

    fun selectGroup(gIdx: Int) {
        if (gIdx !in groups.indices) return
        groupIndex = gIdx
        precheckGroup(groups[gIdx])
    }

    private fun precheckGroup(group: LiveGroup) {
        checker.precheckChannels(group.channels, maxChannels = 24) { _, _, _ ->
            scope.launch { healthTick++ }
        }
        group.channels.take(15).forEach { ch ->
            LiveEpgService.fetchNowNextAsync(MobileTvBoxRuntime.http, ch.name) { res ->
                val compact = res?.formatCompact().orEmpty()
                if (compact.isNotEmpty()) {
                    scope.launch { epgMap = epgMap + (ch.name to compact) }
                }
            }
        }
    }

    fun playChannel(gIdx: Int, cIdx: Int) {
        val g = groups.getOrNull(gIdx) ?: return
        val ch = g.channels.getOrNull(cIdx) ?: return
        groupIndex = gIdx
        channelIndex = cIdx
        activeChannel = ch
        MobileTvBoxRuntime.store.lastLiveGroup = g.name
        MobileTvBoxRuntime.store.lastLiveChannel = ch.name
        val ticket = switchGen.incrementAndGet()

        epgText = LiveEpgService.peekNowNext(ch.name)?.formatShort().orEmpty()
        LiveEpgService.fetchNowNextAsync(MobileTvBoxRuntime.http, ch.name) { res ->
            scope.launch {
                if (activeChannel?.name == ch.name) {
                    epgText = res?.formatShort().orEmpty()
                }
            }
        }

        val ordered = LiveHealthCache.orderedStreams(ch.streams)
        if (ordered.isEmpty()) {
            statusText = "该频道暂无可用线路"
            return
        }
        val firstAlive = LiveHealthCache.get(ordered.first().url)?.status == StreamHealth.ALIVE
        if (firstAlive || ordered.size == 1) {
            streamIndex = 0
            startStream(ordered.first(), ticket)
            return
        }
        statusText = "正在优选 ${ch.name} 最佳线路…"
        checker.raceBestStreamAsync(ch) { best, idx, _ ->
            scope.launch {
                if (ticket != switchGen.get()) return@launch
                streamIndex = idx
                startStream(best, ticket)
            }
        }
    }

    fun switchNextStreamManual() {
        val ch = activeChannel ?: return
        val ordered = LiveHealthCache.orderedStreams(ch.streams)
        if (ordered.size <= 1) {
            onToast("当前频道仅有一条线路")
            return
        }
        streamIndex = (streamIndex + 1) % ordered.size
        onToast("已切换线路 ${streamIndex + 1}/${ordered.size}")
        startStream(ordered[streamIndex], switchGen.incrementAndGet())
    }

    private fun tryNextStream() {
        val ch = activeChannel ?: return
        val ordered = LiveHealthCache.orderedStreams(ch.streams)
        val next = ordered.firstOrNull { it.url != activeStreamUrl && LiveHealthCache.get(it.url)?.status != StreamHealth.DEAD }
        if (next == null) {
            statusText = "${ch.name} 线路均暂不可用，请换其他频道"
            return
        }
        streamIndex = ordered.indexOfFirst { it.url == next.url }.coerceAtLeast(0)
        startStream(next, switchGen.incrementAndGet())
    }

    private fun startStream(stream: LiveStream, ticket: Int) {
        if (ticket != switchGen.get()) return
        activeStreamUrl = stream.url
        statusText = "正在连接 ${activeChannel?.name.orEmpty()}（线路 ${streamIndex + 1}）…"
        val okFactory = OkHttpDataSource.Factory(MobileTvBoxRuntime.http).apply {
            val headers = LinkedHashMap(VodUrlUtils.sanitizeHttpHeaders(stream.headers))
            if (!headers.containsKey("User-Agent")) headers["User-Agent"] = VodUrlUtils.TVBOX_UA
            setDefaultRequestProperties(headers)
        }
        val mediaSourceFactory = DefaultMediaSourceFactory(DefaultDataSource.Factory(appContext, okFactory))
        val itemBuilder = MediaItem.Builder().setUri(Uri.parse(stream.url))
        if (stream.url.contains(".m3u8", true)) itemBuilder.setMimeType(MimeTypes.APPLICATION_M3U8)
        exoPlayer.setMediaSource(mediaSourceFactory.createMediaSource(itemBuilder.build()))
        exoPlayer.prepare()
        exoPlayer.playWhenReady = true

        timeoutJob?.cancel()
        timeoutJob = scope.launch {
            delay(4_200L)
            if (ticket == switchGen.get() && exoPlayer.playbackState != Player.STATE_READY) {
                LiveHealthCache.put(stream.url, alive = false, latencyMs = 9999L)
                healthTick++
                tryNextStream()
            }
        }
    }

    fun togglePlayPause() {
        if (exoPlayer.isPlaying) exoPlayer.pause() else exoPlayer.play()
    }

    fun pauseIfPlaying() {
        runCatching { if (exoPlayer.isPlaying) exoPlayer.pause() }
    }

    override fun close() {
        loadJob?.cancel()
        timeoutJob?.cancel()
        checker.close()
        runCatching { exoPlayer.release() }
        scope.cancel()
    }
}

@OptIn(UnstableApi::class)
@Composable
fun MobileLiveScreen(
    controller: MobileLiveController,
    onLandscapeChange: (Boolean) -> Unit,
) {
    var showSourceDialog by remember { mutableStateOf(false) }
    var showCustomDialog by remember { mutableStateOf(false) }
    var showDrawer by remember { mutableStateOf(false) }
    var drawerGroupIdx by remember { mutableIntStateOf(controller.groupIndex) }
    var showOverlay by remember { mutableStateOf(true) }
    var showCenterIcon by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { controller.ensureLoaded() }
    LaunchedEffect(controller.isFullscreen) {
        onLandscapeChange(controller.isFullscreen)
        if (!controller.isFullscreen) showDrawer = false
    }
    LaunchedEffect(showCenterIcon) {
        if (showCenterIcon) {
            delay(900L)
            showCenterIcon = false
        }
    }
    LaunchedEffect(showOverlay, controller.isFullscreen, showDrawer) {
        if (showOverlay && controller.isFullscreen && !showDrawer) {
            delay(4_000L)
            showOverlay = false
        }
    }

    val currentGroup = controller.groups.getOrNull(controller.groupIndex)
    val currentChannel = currentGroup?.channels?.getOrNull(controller.channelIndex)

    Column(Modifier.fillMaxSize().background(MobileColors.Bg)) {
        // 固定 PlayerView：竖屏 16:9，横屏全屏无缝切换
        Box(
            modifier = (if (controller.isFullscreen) Modifier.fillMaxSize() else Modifier.fillMaxWidth().aspectRatio(16f / 9f))
                .background(Color.Black)
                .pointerInput(controller.isFullscreen, showDrawer) {
                    detectTapGestures(
                        onTap = {
                            if (showDrawer) {
                                showDrawer = false
                            } else {
                                controller.togglePlayPause()
                                showCenterIcon = true
                                showOverlay = true
                            }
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
                        resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                        player = controller.exoPlayer
                    }
                },
                update = { pv -> if (pv.player !== controller.exoPlayer) pv.player = controller.exoPlayer },
                modifier = Modifier.fillMaxSize(),
            )

            if (!controller.isPlaying || showCenterIcon) {
                Box(
                    modifier = Modifier.align(Alignment.Center)
                        .size(56.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.55f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = if (controller.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(34.dp),
                    )
                }
            }

            if (controller.statusText.isNotBlank() || controller.isBuffering) {
                Row(
                    modifier = Modifier.align(Alignment.Center)
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color.Black.copy(alpha = 0.72f))
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(color = MobileColors.Accent, modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text(controller.statusText.ifBlank { "缓冲中…" }, color = Color.White, fontSize = 12.sp)
                }
            }

            if (showOverlay) {
                // 底部叠加栏：频道名 + EPG + 换线 + 选台(全屏) + 全屏
                Row(
                    modifier = Modifier.fillMaxWidth()
                        .align(Alignment.BottomCenter)
                        .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.82f))))
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "${currentChannel?.name ?: "电视直播"}  · 线路 ${controller.streamIndex + 1}/${currentChannel?.streams?.size ?: 0}",
                            color = Color.White,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (controller.epgText.isNotBlank()) {
                            Text(controller.epgText, color = MobileColors.Gold, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    if (controller.isFullscreen) {
                        TextButton(onClick = {
                            drawerGroupIdx = controller.groupIndex
                            showDrawer = true
                        }) {
                            Icon(Icons.Rounded.List, contentDescription = "选台", tint = Color.White, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(3.dp))
                            Text("选台", color = Color.White, fontSize = 12.sp)
                        }
                    }
                    TextButton(onClick = { controller.switchNextStreamManual() }) {
                        Text("换线", color = MobileColors.Gold, fontSize = 12.sp)
                    }
                    IconButton(onClick = { controller.isFullscreen = !controller.isFullscreen }, modifier = Modifier.size(32.dp)) {
                        Icon(
                            imageVector = if (controller.isFullscreen) Icons.Rounded.FullscreenExit else Icons.Rounded.Fullscreen,
                            contentDescription = "全屏",
                            tint = Color.White,
                        )
                    }
                }
            }

            // 横屏全屏左侧半透明换台抽屉（记住当前分组，绝不回跳央视）
            if (controller.isFullscreen && showDrawer) {
                val drawerGroup = controller.groups.getOrNull(drawerGroupIdx)
                Row(
                    modifier = Modifier.align(Alignment.CenterStart)
                        .fillMaxHeight()
                        .width(340.dp)
                        .background(Color(0xE8101420))
                        .padding(8.dp),
                ) {
                    LazyColumn(modifier = Modifier.width(105.dp).fillMaxHeight()) {
                        itemsIndexed(controller.groups) { gIdx, g ->
                            val selected = gIdx == drawerGroupIdx
                            Text(
                                text = g.name,
                                color = if (selected) MobileColors.Accent else MobileColors.TextPrimary,
                                fontSize = 12.sp,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                                modifier = Modifier.fillMaxWidth()
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(if (selected) MobileColors.AccentSoft else Color.Transparent)
                                    .clickable { drawerGroupIdx = gIdx }
                                    .padding(horizontal = 8.dp, vertical = 10.dp),
                            )
                        }
                    }
                    Spacer(Modifier.width(6.dp))
                    LazyColumn(modifier = Modifier.weight(1f).fillMaxHeight()) {
                        itemsIndexed(drawerGroup?.channels.orEmpty()) { cIdx, ch ->
                            val selected = drawerGroupIdx == controller.groupIndex && cIdx == controller.channelIndex
                            val health = remember(controller.healthTick, ch.name) { LiveHealthCache.channelStatus(ch) }
                            Row(
                                modifier = Modifier.fillMaxWidth()
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(if (selected) MobileColors.AccentSoft else Color.Transparent)
                                    .clickable {
                                        controller.playChannel(drawerGroupIdx, cIdx)
                                        showDrawer = false
                                    }
                                    .padding(horizontal = 8.dp, vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = ch.name,
                                    color = if (selected) MobileColors.Accent else Color.White,
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                if (health == StreamHealth.ALIVE) {
                                    Text("●可播", color = Color(0xFF4ADE80), fontSize = 10.sp)
                                }
                            }
                        }
                    }
                }
            }
        }

        // 竖屏下方：源管理条 + 分组条 + 频道列表
        if (!controller.isFullscreen) {
            Row(
                modifier = Modifier.fillMaxWidth().background(MobileColors.Bar).padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier.weight(1f).clickable { showSourceDialog = true },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = controller.activeSource.name,
                        color = MobileColors.TextPrimary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.width(4.dp))
                    Icon(Icons.Rounded.SwapHoriz, contentDescription = "换源", tint = MobileColors.Accent, modifier = Modifier.size(16.dp))
                }
                IconButton(onClick = { showCustomDialog = true }, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Rounded.Link, contentDescription = "自定义源", tint = MobileColors.TextSecondary, modifier = Modifier.size(18.dp))
                }
                IconButton(onClick = { controller.ensureLoaded(forceReload = true) }, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Rounded.Refresh, contentDescription = "刷新", tint = MobileColors.TextSecondary, modifier = Modifier.size(18.dp))
                }
            }

            if (controller.groups.isNotEmpty()) {
                Row(
                    modifier = Modifier.fillMaxWidth().background(MobileColors.Bg).horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    controller.groups.forEachIndexed { idx, g ->
                        MobilePill("${g.name}(${g.channels.size})", selected = idx == controller.groupIndex) {
                            controller.selectGroup(idx)
                        }
                    }
                }
            }
            HorizontalDivider(color = MobileColors.Border.copy(alpha = 0.5f))

            if (controller.loading && controller.groups.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = MobileColors.Accent)
                }
            } else if (controller.error != null && controller.groups.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(controller.error ?: "加载失败", color = MobileColors.TextSecondary, fontSize = 13.sp)
                        Spacer(Modifier.height(10.dp))
                        Button(onClick = { controller.ensureLoaded(forceReload = true) }, colors = ButtonDefaults.buttonColors(containerColor = MobileColors.Accent)) {
                            Text("重试")
                        }
                    }
                }
            } else {
                val channels = currentGroup?.channels.orEmpty()
                LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    itemsIndexed(channels, key = { idx, ch -> "${controller.groupIndex}_${idx}_${ch.name}" }) { idx, ch ->
                        val selected = idx == controller.channelIndex && currentGroup?.name == controller.groups.getOrNull(controller.groupIndex)?.name
                        val health = remember(controller.healthTick, ch.name) { LiveHealthCache.channelStatus(ch) }
                        val epg = controller.epgMap[ch.name].orEmpty()
                        Row(
                            modifier = Modifier.fillMaxWidth()
                                .background(if (selected) MobileColors.AccentSoft else Color.Transparent)
                                .clickable { controller.playChannel(controller.groupIndex, idx) }
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("${idx + 1}", color = MobileColors.TextMuted, fontSize = 12.sp, modifier = Modifier.width(28.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = ch.name,
                                    color = if (selected) MobileColors.Accent else MobileColors.TextPrimary,
                                    fontSize = 14.sp,
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                )
                                if (epg.isNotBlank()) {
                                    Text(epg, color = MobileColors.TextMuted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                            val (tagText, tagColor) = when (health) {
                                StreamHealth.ALIVE -> "● 可播 · ${ch.streams.size}线" to Color(0xFF4ADE80)
                                StreamHealth.DEAD -> "暂不可用" to MobileColors.TextMuted
                                StreamHealth.UNKNOWN -> "${ch.streams.size} 线" to MobileColors.TextSecondary
                            }
                            Text(tagText, color = tagColor, fontSize = 11.sp)
                        }
                        HorizontalDivider(color = MobileColors.Border.copy(alpha = 0.35f))
                    }
                }
            }
        }
    }

    if (showSourceDialog) {
        AlertDialog(
            onDismissRequest = { showSourceDialog = false },
            containerColor = MobileColors.Surface,
            title = { Text("切换直播源", color = MobileColors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold) },
            text = {
                LazyColumn(modifier = Modifier.height(300.dp)) {
                    itemsIndexed(controller.sources) { _, src ->
                        val sel = src.url == controller.activeSource.url
                        Text(
                            text = src.name,
                            color = if (sel) MobileColors.Accent else MobileColors.TextPrimary,
                            fontSize = 13.sp,
                            fontWeight = if (sel) FontWeight.Bold else FontWeight.Normal,
                            modifier = Modifier.fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (sel) MobileColors.AccentSoft else Color.Transparent)
                                .clickable {
                                    showSourceDialog = false
                                    controller.loadSource(src)
                                }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                        )
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showSourceDialog = false }) { Text("关闭", color = MobileColors.TextSecondary) } },
        )
    }

    if (showCustomDialog) {
        var urlText by remember { mutableStateOf(MobileTvBoxRuntime.store.customLiveUrl) }
        AlertDialog(
            onDismissRequest = { showCustomDialog = false },
            containerColor = MobileColors.Surface,
            title = { Text("自定义直播源（M3U / TXT）", color = MobileColors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold) },
            text = {
                OutlinedTextField(
                    value = urlText,
                    onValueChange = { urlText = it },
                    placeholder = { Text("粘贴 http(s)://...m3u 或 txt 地址", fontSize = 12.sp) },
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = MobileColors.Accent,
                        unfocusedBorderColor = MobileColors.Border,
                        focusedTextColor = MobileColors.TextPrimary,
                        unfocusedTextColor = MobileColors.TextPrimary,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showCustomDialog = false
                        controller.setCustomLiveUrl(urlText)
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MobileColors.Accent),
                ) { Text("保存并加载") }
            },
            dismissButton = { TextButton(onClick = { showCustomDialog = false }) { Text("取消", color = MobileColors.TextSecondary) } },
        )
    }
}
