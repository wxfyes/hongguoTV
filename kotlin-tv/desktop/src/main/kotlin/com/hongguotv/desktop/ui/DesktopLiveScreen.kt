// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.desktop.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.material.icons.rounded.PictureInPictureAlt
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
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hongguotv.core.live.LiveChannel
import com.hongguotv.core.live.LiveEpgService
import com.hongguotv.core.live.LiveGroup
import com.hongguotv.core.live.LiveHealthCache
import com.hongguotv.core.live.LiveHealthChecker
import com.hongguotv.core.live.LiveParser
import com.hongguotv.core.live.LiveSource
import com.hongguotv.core.live.LiveStream
import com.hongguotv.core.live.StreamHealth
import com.hongguotv.desktop.DesktopPlaybackOwner
import com.hongguotv.desktop.DesktopViewModel
import java.io.Closeable
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class DesktopLiveController(private val vm: DesktopViewModel) : Closeable {
    private val checker = LiveHealthChecker(vm.repo.http)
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
    var healthTick by mutableIntStateOf(0)
    var epgText by mutableStateOf("")
    var epgMap by mutableStateOf<Map<String, String>>(emptyMap())

    private var activeChannel: LiveChannel? = null
    private var activeStreamUrl: String = ""
    private var loadJob: Job? = null
    private var timeoutJob: Job? = null

    fun ensureLoaded(forceReload: Boolean = false) {
        rebuildSources()
        if (!forceReload && groups.isNotEmpty()) {
            if (vm.playbackOwner != DesktopPlaybackOwner.LIVE && activeChannel != null) {
                playChannel(groupIndex, channelIndex)
            }
            return
        }
        val savedUrl = vm.store.loadMediaPrefs().optString("live_source_url", "")
        val chosen = sources.firstOrNull { it.url == savedUrl } ?: sources.first()
        loadSource(chosen)
    }

    private fun rebuildSources() {
        val list = mutableListOf<LiveSource>()
        val custom = vm.store.loadMediaPrefs().optString("live_custom_url", "").trim()
        if (custom.isNotEmpty()) list += LiveSource("自定义直播源", custom)
        list += LiveParser.DEFAULT_SOURCES
        sources = list.distinctBy { it.url }
    }

    fun setCustomLiveUrl(url: String) {
        val clean = url.trim()
        vm.store.updateMediaPref("live_custom_url", clean)
        rebuildSources()
        if (clean.isNotEmpty()) loadSource(sources.first())
    }

    fun loadSource(source: LiveSource) {
        activeSource = source
        vm.store.updateMediaPref("live_source_url", source.url)
        loadJob?.cancel()
        loading = true
        error = null
        statusText = "正在聚合全国电视直播源…"
        loadJob = vm.scope.launch {
            val res = withContext(Dispatchers.IO) { runCatching { LiveParser.fetch(vm.repo.http, source) } }
            loading = false
            res.onSuccess { fetched ->
                groups = fetched
                val prefs = vm.store.loadMediaPrefs()
                val lastG = prefs.optString("live_last_group", "")
                val lastC = prefs.optString("live_last_channel", "")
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

    fun selectGroup(gIdx: Int) {
        if (gIdx !in groups.indices) return
        groupIndex = gIdx
        precheckGroup(groups[gIdx])
    }

    private fun precheckGroup(group: LiveGroup) {
        checker.precheckChannels(group.channels, maxChannels = 24) { _, _, _ ->
            vm.scope.launch { healthTick++ }
        }
        group.channels.take(18).forEach { ch ->
            LiveEpgService.fetchNowNextAsync(vm.repo.http, ch.name) { res ->
                val compact = res?.formatCompact().orEmpty()
                if (compact.isNotEmpty()) vm.scope.launch { epgMap = epgMap + (ch.name to compact) }
            }
        }
    }

    fun playChannel(gIdx: Int, cIdx: Int) {
        val g = groups.getOrNull(gIdx) ?: return
        val ch = g.channels.getOrNull(cIdx) ?: return
        groupIndex = gIdx
        channelIndex = cIdx
        activeChannel = ch
        vm.store.updateMediaPref("live_last_group", g.name)
        vm.store.updateMediaPref("live_last_channel", ch.name)
        val ticket = switchGen.incrementAndGet()

        epgText = LiveEpgService.peekNowNext(ch.name)?.formatShort().orEmpty()
        LiveEpgService.fetchNowNextAsync(vm.repo.http, ch.name) { res ->
            vm.scope.launch {
                if (activeChannel?.name == ch.name) epgText = res?.formatShort().orEmpty()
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
        statusText = "正在 8 线竞速优选 ${ch.name}…"
        checker.raceBestStreamAsync(ch) { best, idx, _ ->
            vm.scope.launch {
                if (ticket != switchGen.get()) return@launch
                streamIndex = idx
                startStream(best, ticket)
            }
        }
    }

    fun switchNextChannel(delta: Int) {
        val g = groups.getOrNull(groupIndex) ?: return
        if (g.channels.isEmpty()) return
        val next = (channelIndex + delta + g.channels.size) % g.channels.size
        playChannel(groupIndex, next)
    }

    fun switchNextStreamManual() {
        val ch = activeChannel ?: return
        val ordered = LiveHealthCache.orderedStreams(ch.streams)
        if (ordered.size <= 1) {
            vm.showToast("当前频道仅有一条线路")
            return
        }
        streamIndex = (streamIndex + 1) % ordered.size
        vm.showToast("切换至线路 ${streamIndex + 1}/${ordered.size}")
        startStream(ordered[streamIndex], switchGen.incrementAndGet())
    }

    fun onPlaybackError() {
        if (activeStreamUrl.isNotBlank()) {
            LiveHealthCache.put(activeStreamUrl, alive = false, latencyMs = 9999L)
            healthTick++
        }
        tryNextStream()
    }

    fun onPlayingReady() {
        timeoutJob?.cancel()
        statusText = ""
        if (activeStreamUrl.isNotBlank()) {
            LiveHealthCache.put(activeStreamUrl, alive = true, latencyMs = 220L)
            healthTick++
        }
    }

    private fun tryNextStream() {
        val ch = activeChannel ?: return
        val ordered = LiveHealthCache.orderedStreams(ch.streams)
        val next = ordered.firstOrNull { it.url != activeStreamUrl && LiveHealthCache.get(it.url)?.status != StreamHealth.DEAD }
        if (next == null) {
            statusText = "${ch.name} 当前线路暂不可用，请换其他频道"
            return
        }
        streamIndex = ordered.indexOfFirst { it.url == next.url }.coerceAtLeast(0)
        startStream(next, switchGen.incrementAndGet())
    }

    private fun startStream(stream: LiveStream, ticket: Int) {
        if (ticket != switchGen.get()) return
        activeStreamUrl = stream.url
        statusText = "正在连接 ${activeChannel?.name.orEmpty()}（线路 ${streamIndex + 1}）…"
        vm.claimPlayback(DesktopPlaybackOwner.LIVE)
        val playUrl = if ((stream.headers.isNotEmpty() || stream.url.startsWith("https://", true)) && stream.url.startsWith("http", true)) {
            vm.videoServer.mountProxyStream(vm.repo.http, stream.url, stream.headers, stripM3u8Ads = false)
        } else {
            stream.url
        }
        vm.player.play(playUrl, startPositionMs = 0L, rate = 1.0f, headers = stream.headers)

        timeoutJob?.cancel()
        timeoutJob = vm.scope.launch {
            delay(5_000L)
            if (ticket == switchGen.get() && vm.playbackOwner == DesktopPlaybackOwner.LIVE && !vm.player.isPlaying) {
                LiveHealthCache.put(stream.url, alive = false, latencyMs = 9999L)
                healthTick++
                tryNextStream()
            }
        }
    }

    fun currentTitleLabel(): String {
        val ch = activeChannel ?: return "电视直播"
        return "${ch.name} · 线路 ${streamIndex + 1}/${ch.streams.size}"
    }

    override fun close() {
        loadJob?.cancel()
        timeoutJob?.cancel()
        checker.close()
    }
}

@Composable
fun DesktopLiveScreen(vm: DesktopViewModel) {
    val ctrl = vm.liveController
    var showSourceDialog by remember { mutableStateOf(false) }
    var showCustomDialog by remember { mutableStateOf(false) }
    var showFullscreenDrawer by remember { mutableStateOf(false) }
    var drawerGroupIdx by remember { mutableIntStateOf(ctrl.groupIndex) }

    LaunchedEffect(Unit) { ctrl.ensureLoaded() }
    LaunchedEffect(vm.player.isPlaying, vm.player.frame, ctrl.statusText) {
        if (vm.playbackOwner == DesktopPlaybackOwner.LIVE && vm.player.isPlaying && vm.player.frame != null && ctrl.statusText.isNotEmpty()) {
            ctrl.onPlayingReady()
        }
    }

    val player = vm.player
    val currentGroup = ctrl.groups.getOrNull(ctrl.groupIndex)
    val currentChannel = currentGroup?.channels?.getOrNull(ctrl.channelIndex)

    Row(Modifier.fillMaxSize().background(CinemaColors.Bg)) {
        // 左侧宽屏实时直播画布
        Box(
            modifier = Modifier.weight(1f).fillMaxHeight().background(Color.Black).pointerInput(vm.isFullscreen, showFullscreenDrawer) {
                detectTapGestures(
                    onTap = {
                        if (showFullscreenDrawer) showFullscreenDrawer = false
                        else player.togglePlayPause()
                    },
                    onDoubleTap = { vm.isFullscreen = !vm.isFullscreen },
                )
            },
            contentAlignment = Alignment.Center,
        ) {
            val bmp = player.frame
            if (bmp != null) {
                Image(bitmap = bmp, contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
            }
            if (!player.isPlaying && ctrl.statusText.isBlank()) {
                Box(modifier = Modifier.size(64.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.55f)), contentAlignment = Alignment.Center) {
                    Icon(Icons.Rounded.PlayArrow, contentDescription = null, tint = Color.White, modifier = Modifier.size(38.dp))
                }
            }
            if (ctrl.statusText.isNotBlank() || player.isBuffering) {
                Row(
                    modifier = Modifier.clip(RoundedCornerShape(16.dp)).background(Color.Black.copy(alpha = 0.72f)).padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(color = CinemaColors.Accent, modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(10.dp))
                    Text(ctrl.statusText.ifBlank { "缓冲中…" }, color = Color.White, fontSize = 13.sp)
                }
            }

            // 底部台标 + EPG 实时预告 + 换线 / 选台 / 纯净置顶小窗 / 全屏
            Row(
                modifier = Modifier.fillMaxWidth()
                    .align(Alignment.BottomCenter)
                    .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.84f))))
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "${currentChannel?.name ?: "电视直播"}   ·  线路 ${ctrl.streamIndex + 1}/${currentChannel?.streams?.size ?: 0}",
                        color = Color.White,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    if (ctrl.epgText.isNotBlank()) {
                        Text(ctrl.epgText, color = CinemaColors.Gold, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                if (vm.isFullscreen) {
                    TextButton(onClick = { drawerGroupIdx = ctrl.groupIndex; showFullscreenDrawer = !showFullscreenDrawer }) {
                        Icon(Icons.Rounded.List, contentDescription = "选台", tint = Color.White, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("节目单", color = Color.White, fontSize = 13.sp)
                    }
                }
                TextButton(onClick = { ctrl.switchNextStreamManual() }) {
                    Text("换线路", color = CinemaColors.Gold, fontSize = 13.sp)
                }
                IconButton(onClick = { vm.enterCleanMode() }) {
                    Icon(Icons.Rounded.PictureInPictureAlt, contentDescription = "纯净置顶小窗", tint = Color.White)
                }
                IconButton(onClick = { vm.isFullscreen = !vm.isFullscreen }) {
                    Icon(if (vm.isFullscreen) Icons.Rounded.FullscreenExit else Icons.Rounded.Fullscreen, contentDescription = "全屏", tint = Color.White)
                }
            }

            // 全屏左侧半透明换台抽屉（牢记当前分组）
            if (vm.isFullscreen && showFullscreenDrawer) {
                val dg = ctrl.groups.getOrNull(drawerGroupIdx)
                Row(
                    modifier = Modifier.align(Alignment.CenterStart).fillMaxHeight().width(390.dp).background(Color(0xEB101420)).padding(10.dp),
                ) {
                    LazyColumn(modifier = Modifier.width(120.dp).fillMaxHeight()) {
                        itemsIndexed(ctrl.groups) { gIdx, g ->
                            val sel = gIdx == drawerGroupIdx
                            Text(
                                text = g.name,
                                color = if (sel) CinemaColors.Accent else CinemaColors.TextPrimary,
                                fontSize = 13.sp,
                                fontWeight = if (sel) FontWeight.Bold else FontWeight.Normal,
                                modifier = Modifier.fillMaxWidth()
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(if (sel) CinemaColors.AccentSoft else Color.Transparent)
                                    .clickable { drawerGroupIdx = gIdx }
                                    .padding(horizontal = 10.dp, vertical = 10.dp),
                            )
                        }
                    }
                    Spacer(Modifier.width(8.dp))
                    LazyColumn(modifier = Modifier.weight(1f).fillMaxHeight()) {
                        itemsIndexed(dg?.channels.orEmpty()) { cIdx, ch ->
                            val sel = drawerGroupIdx == ctrl.groupIndex && cIdx == ctrl.channelIndex
                            val health = remember(ctrl.healthTick, ch.name) { LiveHealthCache.channelStatus(ch) }
                            Row(
                                modifier = Modifier.fillMaxWidth()
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(if (sel) CinemaColors.AccentSoft else Color.Transparent)
                                    .clickable { ctrl.playChannel(drawerGroupIdx, cIdx); showFullscreenDrawer = false }
                                    .padding(horizontal = 10.dp, vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(ch.name, color = if (sel) CinemaColors.Accent else Color.White, fontSize = 13.sp, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (health == StreamHealth.ALIVE) Text("●可播", color = Color(0xFF4ADE80), fontSize = 11.sp)
                            }
                        }
                    }
                }
            }
        }

        // 右侧机顶盒节目单面板（全屏隐藏）
        if (!vm.isFullscreen) {
            Column(modifier = Modifier.width(340.dp).fillMaxHeight().background(CinemaColors.Sidebar)) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(modifier = Modifier.weight(1f).clickable { showSourceDialog = true }, verticalAlignment = Alignment.CenterVertically) {
                        Text(ctrl.activeSource.name, color = CinemaColors.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Spacer(Modifier.width(4.dp))
                        Icon(Icons.Rounded.SwapHoriz, contentDescription = "换源", tint = CinemaColors.Accent, modifier = Modifier.size(16.dp))
                    }
                    IconButton(onClick = { showCustomDialog = true }, modifier = Modifier.size(30.dp)) {
                        Icon(Icons.Rounded.Link, contentDescription = "自定义直播源", tint = CinemaColors.TextSecondary, modifier = Modifier.size(18.dp))
                    }
                    IconButton(onClick = { ctrl.ensureLoaded(forceReload = true) }, modifier = Modifier.size(30.dp)) {
                        Icon(Icons.Rounded.Refresh, contentDescription = "刷新", tint = CinemaColors.TextSecondary, modifier = Modifier.size(18.dp))
                    }
                }

                if (ctrl.groups.isNotEmpty()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        ctrl.groups.forEachIndexed { idx, g ->
                            SelectablePill("${g.name}(${g.channels.size})", selected = idx == ctrl.groupIndex) { ctrl.selectGroup(idx) }
                        }
                    }
                }
                HorizontalDivider(color = CinemaColors.Border.copy(alpha = 0.5f))

                if (ctrl.loading && ctrl.groups.isEmpty()) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(color = CinemaColors.Accent)
                    }
                } else if (ctrl.error != null && ctrl.groups.isEmpty()) {
                    Box(Modifier.fillMaxSize().padding(20.dp), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(ctrl.error ?: "加载失败", color = CinemaColors.TextSecondary, fontSize = 13.sp)
                            Spacer(Modifier.height(10.dp))
                            Button(onClick = { ctrl.ensureLoaded(forceReload = true) }, colors = ButtonDefaults.buttonColors(containerColor = CinemaColors.Accent)) {
                                Text("重试")
                            }
                        }
                    }
                } else {
                    val channels = currentGroup?.channels.orEmpty()
                    LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth()) {
                        itemsIndexed(channels, key = { idx, ch -> "${ctrl.groupIndex}_${idx}_${ch.name}" }) { idx, ch ->
                            val selected = idx == ctrl.channelIndex
                            val health = remember(ctrl.healthTick, ch.name) { LiveHealthCache.channelStatus(ch) }
                            val epg = ctrl.epgMap[ch.name].orEmpty()
                            Row(
                                modifier = Modifier.fillMaxWidth()
                                    .background(if (selected) CinemaColors.AccentSoft else Color.Transparent)
                                    .clickable { ctrl.playChannel(ctrl.groupIndex, idx) }
                                    .padding(horizontal = 14.dp, vertical = 11.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text("${idx + 1}", color = CinemaColors.TextMuted, fontSize = 12.sp, modifier = Modifier.width(26.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = ch.name,
                                        color = if (selected) CinemaColors.Accent else CinemaColors.TextPrimary,
                                        fontSize = 13.sp,
                                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (epg.isNotBlank()) {
                                        Text(epg, color = CinemaColors.TextMuted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                                val (tagText, tagColor) = when (health) {
                                    StreamHealth.ALIVE -> "● 可播 · ${ch.streams.size}线" to Color(0xFF4ADE80)
                                    StreamHealth.DEAD -> "暂不可用" to CinemaColors.TextMuted
                                    StreamHealth.UNKNOWN -> "${ch.streams.size}线" to CinemaColors.TextSecondary
                                }
                                Text(tagText, color = tagColor, fontSize = 11.sp)
                            }
                            HorizontalDivider(color = CinemaColors.Border.copy(alpha = 0.3f))
                        }
                    }
                }
            }
        }
    }

    if (showSourceDialog) {
        AlertDialog(
            onDismissRequest = { showSourceDialog = false },
            containerColor = CinemaColors.Surface,
            title = { Text("切换电视直播源", color = CinemaColors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold) },
            text = {
                LazyColumn(modifier = Modifier.height(300.dp)) {
                    itemsIndexed(ctrl.sources) { _, src ->
                        val sel = src.url == ctrl.activeSource.url
                        Text(
                            text = src.name,
                            color = if (sel) CinemaColors.Accent else CinemaColors.TextPrimary,
                            fontSize = 13.sp,
                            modifier = Modifier.fillMaxWidth()
                                .clip(RoundedCornerShape(6.dp))
                                .background(if (sel) CinemaColors.AccentSoft else Color.Transparent)
                                .clickable { showSourceDialog = false; ctrl.loadSource(src) }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                        )
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showSourceDialog = false }) { Text("关闭", color = CinemaColors.TextSecondary) } },
        )
    }

    if (showCustomDialog) {
        var urlText by remember { mutableStateOf(vm.store.loadMediaPrefs().optString("live_custom_url", "")) }
        AlertDialog(
            onDismissRequest = { showCustomDialog = false },
            containerColor = CinemaColors.Surface,
            title = { Text("自定义直播源（M3U / TXT）", color = CinemaColors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold) },
            text = {
                OutlinedTextField(
                    value = urlText,
                    onValueChange = { urlText = it },
                    placeholder = { Text("粘贴 http(s)://...m3u 或 txt 地址") },
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = CinemaColors.Accent,
                        unfocusedBorderColor = CinemaColors.Border,
                        focusedTextColor = CinemaColors.TextPrimary,
                        unfocusedTextColor = CinemaColors.TextPrimary,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                Button(
                    onClick = { showCustomDialog = false; ctrl.setCustomLiveUrl(urlText) },
                    colors = ButtonDefaults.buttonColors(containerColor = CinemaColors.Accent),
                ) { Text("保存并加载") }
            },
            dismissButton = { TextButton(onClick = { showCustomDialog = false }) { Text("取消", color = CinemaColors.TextSecondary) } },
        )
    }
}
