// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.desktop.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material.icons.rounded.ChatBubbleOutline
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CropFree
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.FullscreenExit
import androidx.compose.material.icons.rounded.List
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material.icons.rounded.Subtitles
import androidx.compose.material.icons.rounded.SubtitlesOff
import androidx.compose.material.icons.rounded.ThumbUp
import androidx.compose.material.icons.rounded.VolumeOff
import androidx.compose.material.icons.rounded.VolumeUp
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hongguotv.desktop.DanmakuItem
import com.hongguotv.desktop.DesktopViewModel
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

private enum class PlayerDrawer {
    NONE,
    EPISODES,
    COMMENTS,
}

@Composable
fun PlayerScreen(vm: DesktopViewModel) {
    val player = vm.player
    val detail = vm.playingDetail
    var drawer by remember { mutableStateOf(PlayerDrawer.NONE) }
    var showControls by remember { mutableStateOf(true) }
    var lastPointerActivityAt by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var showRateMenu by remember { mutableStateOf(false) }
    var showQualityMenu by remember { mutableStateOf(false) }
    var draggingProgress by remember { mutableStateOf(false) }
    var dragSliderValue by remember { mutableFloatStateOf(0f) }

    // 播放中鼠标静止 3 秒自动隐藏顶底控制栏，移动鼠标立即浮现
    LaunchedEffect(lastPointerActivityAt, player.isPlaying, draggingProgress, showRateMenu, showQualityMenu) {
        if (player.isPlaying && !draggingProgress && !showRateMenu && !showQualityMenu) {
            delay(3000)
            showControls = false
        } else {
            showControls = true
        }
    }

    val duration = player.durationMs.coerceAtLeast(1L)
    val currentPos =
        if (draggingProgress) (dragSliderValue * duration).toLong() else player.positionMs

    Row(modifier = Modifier.fillMaxSize().background(Color.Black)) {
        // 左侧主视频渲染与叠加层
        Box(
            modifier =
                Modifier.weight(1f)
                    .fillMaxHeight()
                    .pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) {
                                val event = awaitPointerEvent()
                                when (event.type) {
                                    PointerEventType.Enter, PointerEventType.Move -> {
                                        showControls = true
                                        lastPointerActivityAt = System.currentTimeMillis()
                                    }
                                    PointerEventType.Exit -> {
                                        if (player.isPlaying && !draggingProgress && !showRateMenu && !showQualityMenu) {
                                            showControls = false
                                        }
                                    }
                                    else -> Unit
                                }
                            }
                        }
                    }
                    .pointerInput(Unit) {
                        detectTapGestures(
                            onTap = {
                                lastPointerActivityAt = System.currentTimeMillis()
                                player.togglePlayPause()
                            },
                            onDoubleTap = { vm.enterCleanMode() },
                        )
                    },
        ) {
            // 1. 视频画面
            val frame = player.frame
            if (frame != null) {
                Image(
                    bitmap = frame,
                    contentDescription = "视频画面",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize(),
                )
            }

            // 2. 实时滚动弹幕覆盖层（基于播放器当前毫秒时间轴）
            if (vm.settings.danmakuEnabled && vm.danmakuItems.isNotEmpty() && frame != null) {
                DanmakuOverlay(
                    items = vm.danmakuItems,
                    positionMs = player.positionMs,
                    opacity = vm.settings.danmakuOpacity,
                    modifier = Modifier.fillMaxSize().padding(top = 56.dp, bottom = 96.dp),
                )
            }

            // 2.5 暂停时居中半透明播放图标
            if (frame != null && !player.isPlaying && !vm.playerLoading && !player.isBuffering && vm.playerError == null) {
                Box(
                    modifier =
                        Modifier.align(Alignment.Center)
                            .size(72.dp)
                            .clip(CircleShape)
                            .background(Color.Black.copy(alpha = 0.48f))
                            .clickable { player.togglePlayPause() },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.PlayArrow,
                        contentDescription = "继续播放",
                        tint = Color.White.copy(alpha = 0.92f),
                        modifier = Modifier.size(46.dp),
                    )
                }
            }

            // 3. 加载/缓冲/错误浮层
            if (vm.playerLoading || player.isBuffering) {
                Column(
                    modifier =
                        Modifier.align(Alignment.Center)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color.Black.copy(alpha = 0.72f))
                            .padding(horizontal = 24.dp, vertical = 18.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    CircularProgressIndicator(
                        color = CinemaColors.Accent,
                        modifier = Modifier.size(30.dp),
                        strokeWidth = 3.dp,
                    )
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = vm.playerStatusText.ifBlank { "缓冲中…" },
                        color = Color.White,
                        fontSize = 13.sp,
                    )
                }
            }

            if (vm.playerError != null) {
                Column(
                    modifier =
                        Modifier.align(Alignment.Center)
                            .clip(RoundedCornerShape(12.dp))
                            .background(CinemaColors.Surface.copy(alpha = 0.95f))
                            .border(1.dp, CinemaColors.Border, RoundedCornerShape(12.dp))
                            .padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text("播放遇到问题", color = CinemaColors.TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(8.dp))
                    Text(vm.playerError.orEmpty(), color = CinemaColors.TextSecondary, fontSize = 13.sp)
                    Spacer(Modifier.height(16.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (detail != null) {
                            Button(
                                onClick = {
                                    if (detail.episodes.isEmpty()) {
                                        vm.playFromHistory(detail.series, vm.playingEpisodeIndex, player.positionMs)
                                    } else {
                                        vm.playSeries(detail, vm.playingEpisodeIndex, player.positionMs)
                                    }
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = CinemaColors.Accent),
                            ) { Text("重试当前集") }
                        }
                        Button(
                            onClick = { vm.closePlayer() },
                            colors = ButtonDefaults.buttonColors(containerColor = CinemaColors.SurfaceElevated),
                        ) { Text("返回") }
                    }
                }
            }

            // 4. 顶部标题栏
            if (showControls || !player.isPlaying) {
                Row(
                    modifier =
                        Modifier.fillMaxWidth()
                            .align(Alignment.TopCenter)
                            .background(
                                Brush.verticalGradient(
                                    listOf(Color.Black.copy(alpha = 0.82f), Color.Transparent)
                                )
                            )
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = { vm.closePlayer() }) {
                        Icon(Icons.Rounded.ArrowBack, contentDescription = "返回", tint = Color.White)
                    }
                    Spacer(Modifier.width(6.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text =
                                buildString {
                                    append(detail?.series?.title ?: "正在加载")
                                    if (detail != null && detail.episodes.isNotEmpty()) {
                                        append("  ·  第 ${vm.playingEpisodeIndex + 1} / ${detail.episodes.size} 集")
                                    }
                                },
                            color = Color.White,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val rend = vm.playingRendition
                        if (rend != null) {
                            Text(
                                text = "${if (rend.quality > 0) "${rend.quality}P" else "默认"} · ${rend.codec.uppercase().ifBlank { "MP4" }} · 单击暂停 / 双击纯净无黑边 / 空格暂停 / ←→快进退 / F全屏 / D弹幕",
                                color = Color.White.copy(alpha = 0.65f),
                                fontSize = 11.sp,
                            )
                        }
                    }
                    // 选集与评论抽屉切换
                    IconButton(onClick = {
                        drawer = if (drawer == PlayerDrawer.EPISODES) PlayerDrawer.NONE else PlayerDrawer.EPISODES
                    }) {
                        Icon(
                            Icons.Rounded.List,
                            contentDescription = "选集",
                            tint = if (drawer == PlayerDrawer.EPISODES) CinemaColors.Accent else Color.White,
                        )
                    }
                    IconButton(onClick = {
                        drawer = if (drawer == PlayerDrawer.COMMENTS) PlayerDrawer.NONE else PlayerDrawer.COMMENTS
                    }) {
                        Icon(
                            Icons.Rounded.ChatBubbleOutline,
                            contentDescription = "评论",
                            tint = if (drawer == PlayerDrawer.COMMENTS) CinemaColors.Accent else Color.White,
                        )
                    }
                }
            }

            // 5. 底部悬浮播放控制栏
            if (showControls || !player.isPlaying) {
                Column(
                    modifier =
                        Modifier.fillMaxWidth()
                            .align(Alignment.BottomCenter)
                            .background(
                                Brush.verticalGradient(
                                    listOf(Color.Transparent, Color.Black.copy(alpha = 0.88f))
                                )
                            )
                            .padding(horizontal = 20.dp, vertical = 12.dp),
                ) {
                    // 进度条
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            formatDuration(currentPos),
                            color = Color.White,
                            fontSize = 12.sp,
                            modifier = Modifier.width(52.dp),
                        )
                        Slider(
                            value =
                                if (draggingProgress) dragSliderValue
                                else (player.positionMs.toFloat() / duration.toFloat()).coerceIn(0f, 1f),
                            onValueChange = {
                                draggingProgress = true
                                dragSliderValue = it
                            },
                            onValueChangeFinished = {
                                draggingProgress = false
                                player.seekTo((dragSliderValue * duration).toLong())
                            },
                            colors =
                                SliderDefaults.colors(
                                    thumbColor = CinemaColors.Accent,
                                    activeTrackColor = CinemaColors.Accent,
                                    inactiveTrackColor = Color.White.copy(alpha = 0.28f),
                                ),
                            modifier = Modifier.weight(1f).height(26.dp),
                        )
                        Text(
                            formatDuration(player.durationMs),
                            color = Color.White.copy(alpha = 0.78f),
                            fontSize = 12.sp,
                            modifier = Modifier.width(52.dp).padding(start = 8.dp),
                        )
                    }

                    // 按钮行
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconButton(onClick = { vm.playPreviousEpisode() }) {
                            Icon(Icons.Rounded.SkipPrevious, contentDescription = "上一集", tint = Color.White)
                        }
                        IconButton(onClick = { player.togglePlayPause() }) {
                            Icon(
                                imageVector = if (player.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                contentDescription = "播放/暂停",
                                tint = Color.White,
                                modifier = Modifier.size(30.dp),
                            )
                        }
                        IconButton(onClick = { vm.playNextEpisode() }) {
                            Icon(Icons.Rounded.SkipNext, contentDescription = "下一集", tint = Color.White)
                        }

                        Spacer(Modifier.width(12.dp))

                        // 音量
                        IconButton(onClick = { player.toggleMute() }) {
                            Icon(
                                imageVector = if (player.isMuted || player.volume == 0) Icons.Rounded.VolumeOff else Icons.Rounded.VolumeUp,
                                contentDescription = "静音",
                                tint = Color.White,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                        Slider(
                            value = if (player.isMuted) 0f else player.volume.toFloat(),
                            onValueChange = {
                                val v = it.roundToInt()
                                player.setVolumeLevel(v)
                                vm.updateSettings(vm.settings.copy(volume = v))
                            },
                            valueRange = 0f..150f,
                            colors =
                                SliderDefaults.colors(
                                    thumbColor = Color.White,
                                    activeTrackColor = Color.White,
                                    inactiveTrackColor = Color.White.copy(alpha = 0.25f),
                                ),
                            modifier = Modifier.width(100.dp).height(24.dp),
                        )

                        Spacer(Modifier.weight(1f))

                        // 弹幕开关
                        IconButton(onClick = {
                            val next = !vm.settings.danmakuEnabled
                            vm.updateSettings(vm.settings.copy(danmakuEnabled = next))
                            vm.showToast(if (next) "已开启弹幕" else "已关闭弹幕")
                        }) {
                            Icon(
                                imageVector = if (vm.settings.danmakuEnabled) Icons.Rounded.Subtitles else Icons.Rounded.SubtitlesOff,
                                contentDescription = "弹幕",
                                tint = if (vm.settings.danmakuEnabled) CinemaColors.Accent else Color.White.copy(alpha = 0.6f),
                            )
                        }

                        // 清晰度切换
                        val renditions =
                            vm.playingLadder
                                ?.let { it.qualityUpgrades + it.renditions }
                                ?.distinctBy { "${it.quality}-${it.codec}" }
                                ?.sortedByDescending { it.quality }
                                .orEmpty()
                        if (renditions.isNotEmpty()) {
                            Box {
                                Surface(
                                    color = Color.White.copy(alpha = 0.14f),
                                    shape = RoundedCornerShape(6.dp),
                                    modifier = Modifier.clickable { showQualityMenu = true },
                                ) {
                                    Text(
                                        text = vm.playingRendition?.quality?.takeIf { it > 0 }?.let { "${it}P" } ?: "自动",
                                        color = Color.White,
                                        fontSize = 12.sp,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                    )
                                }
                                DropdownMenu(
                                    expanded = showQualityMenu,
                                    onDismissRequest = { showQualityMenu = false },
                                ) {
                                    renditions.forEach { r ->
                                        val label =
                                            "${if (r.quality > 0) "${r.quality}P" else "默认"} (${r.codec.uppercase().ifBlank { "MP4" }})"
                                        DropdownMenuItem(
                                            text = {
                                                Text(
                                                    text = label,
                                                    color =
                                                        if (r.url == vm.playingRendition?.url) CinemaColors.Accent
                                                        else CinemaColors.TextPrimary,
                                                )
                                            },
                                            onClick = {
                                                showQualityMenu = false
                                                vm.switchRendition(r)
                                            },
                                        )
                                    }
                                }
                            }
                            Spacer(Modifier.width(8.dp))
                        }

                        // 倍速菜单
                        Box {
                            Surface(
                                color = Color.White.copy(alpha = 0.14f),
                                shape = RoundedCornerShape(6.dp),
                                modifier = Modifier.clickable { showRateMenu = true },
                            ) {
                                Text(
                                    text = "${player.playbackRate}x",
                                    color = Color.White,
                                    fontSize = 12.sp,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                )
                            }
                            DropdownMenu(
                                expanded = showRateMenu,
                                onDismissRequest = { showRateMenu = false },
                            ) {
                                listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f).forEach { rate ->
                                    DropdownMenuItem(
                                        text = {
                                            Text(
                                                "${rate}x",
                                                color = if (player.playbackRate == rate) CinemaColors.Accent else CinemaColors.TextPrimary,
                                            )
                                        },
                                        onClick = {
                                            showRateMenu = false
                                            vm.updateSettings(vm.settings.copy(playbackRate = rate))
                                        },
                                    )
                                }
                            }
                        }

                        Spacer(Modifier.width(6.dp))

                        // 全屏按钮
                        IconButton(onClick = { vm.isFullscreen = !vm.isFullscreen }) {
                            Icon(
                                imageVector = if (vm.isFullscreen) Icons.Rounded.FullscreenExit else Icons.Rounded.Fullscreen,
                                contentDescription = "全屏",
                                tint = Color.White,
                            )
                        }

                        // 最右下角：一键切换纯净无黑边画面模式（去掉黑边和标题栏，贴合竖屏画面）
                        IconButton(onClick = { vm.toggleCleanMode() }) {
                            Icon(
                                imageVector = Icons.Rounded.CropFree,
                                contentDescription = "纯净无黑边模式",
                                tint = CinemaColors.Gold,
                            )
                        }
                    }
                }
            }
        }

        // 右侧选集 / 评论抽屉
        if (drawer != PlayerDrawer.NONE) {
            Column(
                modifier =
                    Modifier.width(340.dp)
                        .fillMaxHeight()
                        .background(CinemaColors.Sidebar)
                        .border(1.dp, CinemaColors.Border),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = if (drawer == PlayerDrawer.EPISODES) "选集目录" else "本集评论与剧评",
                        color = CinemaColors.TextPrimary,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(onClick = { drawer = PlayerDrawer.NONE }) {
                        Icon(Icons.Rounded.Close, contentDescription = "关闭", tint = CinemaColors.TextSecondary)
                    }
                }
                HorizontalDivider(color = CinemaColors.Border.copy(alpha = 0.6f))
                if (drawer == PlayerDrawer.EPISODES && detail != null) {
                    EpisodesDrawerContent(vm)
                } else {
                    CommentsDrawerContent(vm)
                }
            }
        }
    }
}

@Composable
private fun DanmakuOverlay(
    items: List<DanmakuItem>,
    positionMs: Long,
    opacity: Float,
    modifier: Modifier = Modifier,
) {
    val travelMs = 8500L
    val visible =
        items.filter { item ->
            val elapsed = positionMs - item.timeMs
            elapsed in 0L..travelMs
        }.take(24)
    if (visible.isEmpty()) return

    BoxWithConstraints(modifier = modifier) {
        val widthPx = constraints.maxWidth.toFloat().coerceAtLeast(1f)
        val laneHeight = 32.dp
        visible.forEach { item ->
            val progress = (positionMs - item.timeMs).toFloat() / travelMs.toFloat()
            val xOffset = ((1.0f - progress * 1.35f) * widthPx).roundToInt()
            Text(
                text = item.text,
                color = Color.White.copy(alpha = opacity),
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                style =
                    TextStyle(
                        shadow = Shadow(color = Color.Black.copy(alpha = 0.85f), blurRadius = 4f),
                    ),
                modifier =
                    Modifier.padding(top = laneHeight * item.track)
                        .offset { IntOffset(xOffset, 0) },
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EpisodesDrawerContent(vm: DesktopViewModel) {
    val detail = vm.playingDetail ?: return
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
    ) {
        Text(
            text = "共 ${detail.episodes.size} 集 · 当前第 ${vm.playingEpisodeIndex + 1} 集",
            color = CinemaColors.TextSecondary,
            fontSize = 12.sp,
        )
        Spacer(Modifier.height(12.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            detail.episodes.indices.forEach { idx ->
                val current = idx == vm.playingEpisodeIndex
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = if (current) CinemaColors.Accent else CinemaColors.SurfaceElevated,
                    border = if (current) null else BorderStroke(1.dp, CinemaColors.Border),
                    modifier =
                        Modifier.width(54.dp)
                            .height(36.dp)
                            .clickable { vm.playSeries(detail, idx, 0L) },
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text(
                            text = "${idx + 1}",
                            color = if (current) Color.White else CinemaColors.TextPrimary,
                            fontSize = 13.sp,
                            fontWeight = if (current) FontWeight.Bold else FontWeight.Normal,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CommentsDrawerContent(vm: DesktopViewModel) {
    var showSeriesReviews by remember { mutableStateOf(false) }
    val list = if (showSeriesReviews) vm.seriesReviews else vm.episodeComments

    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SelectablePill(
                text = "本集评论 (${vm.episodeComments.size})",
                selected = !showSeriesReviews,
                onClick = { showSeriesReviews = false },
            )
            SelectablePill(
                text = "剧评 (${vm.seriesReviews.size})",
                selected = showSeriesReviews,
                onClick = { showSeriesReviews = true },
            )
            if (vm.commentsRating > 0) {
                Spacer(Modifier.weight(1f))
                Text(
                    text = "★ ${"%.1f".format(vm.commentsRating)}",
                    color = CinemaColors.Gold,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
        HorizontalDivider(color = CinemaColors.Border.copy(alpha = 0.5f))

        when {
            vm.commentsLoading -> {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = CinemaColors.Accent, modifier = Modifier.size(24.dp))
                }
            }
            list.isEmpty() -> {
                Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                    Text("暂无公开评论", color = CinemaColors.TextMuted, fontSize = 13.sp)
                }
            }
            else -> {
                LazyColumn(
                    modifier = Modifier.fillMaxSize().padding(horizontal = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    item { Spacer(Modifier.height(4.dp)) }
                    items(list, key = { it.id }) { comment ->
                        Column(
                            modifier =
                                Modifier.fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(CinemaColors.Surface)
                                    .padding(12.dp),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = comment.author,
                                    color = CinemaColors.Gold,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                    modifier = Modifier.weight(1f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (comment.likes > 0) {
                                    Icon(
                                        Icons.Rounded.ThumbUp,
                                        contentDescription = null,
                                        tint = CinemaColors.TextMuted,
                                        modifier = Modifier.size(12.dp),
                                    )
                                    Spacer(Modifier.width(4.dp))
                                    Text("${comment.likes}", color = CinemaColors.TextMuted, fontSize = 11.sp)
                                }
                            }
                            Spacer(Modifier.height(6.dp))
                            Text(
                                text = comment.content,
                                color = CinemaColors.TextPrimary,
                                fontSize = 13.sp,
                                lineHeight = 19.sp,
                            )
                        }
                    }
                    item { Spacer(Modifier.height(12.dp)) }
                }
            }
        }
    }
}
