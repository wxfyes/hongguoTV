// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.mobile.ui

import android.view.ViewGroup
import androidx.annotation.OptIn
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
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
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.BookmarkBorder
import androidx.compose.material.icons.rounded.ChatBubbleOutline
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.List
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.ScreenRotation
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material.icons.rounded.Subtitles
import androidx.compose.material.icons.rounded.SubtitlesOff
import androidx.compose.material.icons.rounded.ThumbUp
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.hongguotv.mobile.MobileDanmaku
import com.hongguotv.mobile.MobileViewModel
import kotlin.math.roundToInt

private enum class MobileSheet {
    NONE,
    EPISODES,
    COMMENTS,
}

@OptIn(UnstableApi::class)
@Composable
fun MobilePlayerScreen(vm: MobileViewModel) {
    val detail = vm.playingDetail
    var showControls by remember { mutableStateOf(true) }
    var sheet by remember { mutableStateOf(MobileSheet.NONE) }
    var showQualityMenu by remember { mutableStateOf(false) }
    var showRateMenu by remember { mutableStateOf(false) }
    var dragging by remember { mutableStateOf(false) }
    var dragValue by remember { mutableFloatStateOf(0f) }

    val duration = vm.durationMs.coerceAtLeast(1L)
    val currentPos = if (dragging) (dragValue * duration).toLong() else vm.positionMs

    Box(
        modifier =
            Modifier.fillMaxSize()
                .background(Color.Black)
                .pointerInput(Unit) {
                    detectTapGestures(
                        onTap = {
                            if (sheet != MobileSheet.NONE) sheet = MobileSheet.NONE
                            else vm.togglePlayPause()
                        },
                        onDoubleTap = {
                            if (sheet == MobileSheet.NONE) {
                                showControls = !showControls
                            }
                        },
                    )
                }
                .pointerInput(detail?.series?.id, vm.playingEpisodeIndex) {
                    var totalDragY = 0f
                    detectVerticalDragGestures(
                        onDragStart = { totalDragY = 0f },
                        onVerticalDrag = { _, dragAmount -> totalDragY += dragAmount },
                        onDragEnd = {
                            if (sheet == MobileSheet.NONE) {
                                if (totalDragY < -140f) vm.playNextEpisode()
                                else if (totalDragY > 140f) vm.playPreviousEpisode()
                            }
                        },
                    )
                },
    ) {
        // 1. ExoPlayer 硬件直解画面
        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    player = vm.exoPlayer
                    useController = false
                    keepScreenOn = true
                    layoutParams =
                        ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        )
                }
            },
            update = { view ->
                view.player = vm.exoPlayer
                view.resizeMode =
                    if (!vm.isLandscapePlayer && vm.settings.fillPortraitScreen)
                        AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                    else AspectRatioFrameLayout.RESIZE_MODE_FIT
            },
            modifier = Modifier.fillMaxSize(),
        )

        // 2. 实时滚动弹幕覆盖层
        if (vm.settings.danmakuEnabled && vm.danmakuItems.isNotEmpty()) {
            MobileDanmakuOverlay(
                items = vm.danmakuItems,
                positionMs = vm.positionMs,
                modifier = Modifier.fillMaxSize().padding(top = 68.dp, bottom = 140.dp),
            )
        }

        // 2.5 暂停时中央半透明播放图标（无论是否处于干净全屏模式，单击暂停即显示，再单击继续播放）
        if (!vm.isPlaying && !vm.playerLoading && !vm.showBufferingIndicator && vm.playerError == null && sheet == MobileSheet.NONE) {
            Box(
                modifier =
                    Modifier.align(Alignment.Center)
                        .size(72.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.46f))
                        .clickable { vm.togglePlayPause() },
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

        // 3. 缓冲 / 错误浮层（无感连播短暂过渡不闪烁提示）
        if (vm.playerLoading || vm.showBufferingIndicator) {
            Column(
                modifier =
                    Modifier.align(Alignment.Center)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color.Black.copy(alpha = 0.7f))
                        .padding(horizontal = 20.dp, vertical = 14.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                CircularProgressIndicator(color = MobileColors.Accent, modifier = Modifier.size(28.dp), strokeWidth = 3.dp)
                Spacer(Modifier.height(8.dp))
                Text(vm.playerStatusText.ifBlank { "缓冲中…" }, color = Color.White, fontSize = 12.sp)
            }
        }

        if (vm.playerError != null) {
            Column(
                modifier =
                    Modifier.align(Alignment.Center)
                        .padding(horizontal = 24.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(MobileColors.Surface.copy(alpha = 0.95f))
                        .border(1.dp, MobileColors.Border, RoundedCornerShape(12.dp))
                        .padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text("播放遇到问题", color = MobileColors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(6.dp))
                Text(vm.playerError.orEmpty(), color = MobileColors.TextSecondary, fontSize = 12.sp)
                Spacer(Modifier.height(14.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (detail != null) {
                        Button(
                            onClick = {
                                if (detail.episodes.isEmpty()) {
                                    vm.playFromHistory(detail.series, vm.playingEpisodeIndex, vm.positionMs)
                                } else {
                                    vm.playSeries(detail, vm.playingEpisodeIndex, vm.positionMs)
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = MobileColors.Accent),
                        ) { Text("重试") }
                    }
                    Button(
                        onClick = { vm.closePlayer() },
                        colors = ButtonDefaults.buttonColors(containerColor = MobileColors.Elevated),
                    ) { Text("返回") }
                }
            }
        }

        // 4. 顶部栏（干净全屏下隐藏，双击屏幕可随时切回）
        if (showControls) {
            Row(
                modifier =
                    Modifier.fillMaxWidth()
                        .align(Alignment.TopCenter)
                        .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.78f), Color.Transparent)))
                        .padding(horizontal = 8.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = { vm.closePlayer() }) {
                    Icon(Icons.Rounded.ArrowBack, contentDescription = "返回", tint = Color.White)
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text =
                            buildString {
                                append(detail?.series?.title ?: "加载中")
                                if (detail != null && detail.episodes.isNotEmpty()) {
                                    append(" · 第 ${vm.playingEpisodeIndex + 1}/${detail.episodes.size} 集")
                                }
                            },
                        color = Color.White,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val rend = vm.playingRendition
                    if (rend != null) {
                        Text(
                            text = "${if (rend.quality > 0) "${rend.quality}P" else "默认"} · 上下滑切集 · 单击暂停 · 双击干净全屏",
                            color = Color.White.copy(alpha = 0.65f),
                            fontSize = 10.sp,
                        )
                    }
                }
                IconButton(onClick = { vm.isLandscapePlayer = !vm.isLandscapePlayer }) {
                    Icon(Icons.Rounded.ScreenRotation, contentDescription = "旋转屏幕", tint = Color.White)
                }
            }
        } else {
            // 隐藏控制栏时左上角仍保留柔和的返回按钮，方便长辈随时返回上一页
            Box(
                modifier =
                    Modifier.align(Alignment.TopStart)
                        .padding(start = 10.dp, top = 10.dp)
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.35f))
                        .clickable { vm.closePlayer() },
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Rounded.ArrowBack, contentDescription = "返回", tint = Color.White.copy(alpha = 0.85f), modifier = Modifier.size(20.dp))
            }
        }

        // 5. 右侧快捷操作栏（竖屏刷短剧风格）
        if (showControls && sheet == MobileSheet.NONE) {
            Column(
                modifier =
                    Modifier.align(Alignment.CenterEnd)
                        .padding(end = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                if (detail != null) {
                    val fav = vm.isFavorite(detail.series.id)
                    PlayerSideAction(
                        icon = if (fav) Icons.Rounded.Bookmark else Icons.Rounded.BookmarkBorder,
                        label = if (fav) "已藏" else "收藏",
                        tint = if (fav) MobileColors.Accent else Color.White,
                    ) { vm.toggleFavorite(detail.series) }
                }
                PlayerSideAction(
                    icon = Icons.Rounded.List,
                    label = "选集",
                ) { sheet = MobileSheet.EPISODES }
                PlayerSideAction(
                    icon = Icons.Rounded.ChatBubbleOutline,
                    label = if (vm.episodeComments.isNotEmpty()) "${vm.episodeComments.size}" else "评论",
                ) { sheet = MobileSheet.COMMENTS }
                PlayerSideAction(
                    icon = if (vm.settings.danmakuEnabled) Icons.Rounded.Subtitles else Icons.Rounded.SubtitlesOff,
                    label = if (vm.settings.danmakuEnabled) "弹幕开" else "弹幕关",
                    tint = if (vm.settings.danmakuEnabled) MobileColors.Accent else Color.White.copy(alpha = 0.7f),
                ) {
                    val next = !vm.settings.danmakuEnabled
                    vm.updateSettings(vm.settings.copy(danmakuEnabled = next))
                    vm.showToast(if (next) "已开启弹幕" else "已关闭弹幕")
                }
            }
        }

        // 6. 底部进度条与控制栏（干净全屏下隐藏）
        if (showControls) {
            Column(
                modifier =
                    Modifier.fillMaxWidth()
                        .align(Alignment.BottomCenter)
                        .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.86f))))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
            ) {
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(formatDuration(currentPos), color = Color.White, fontSize = 11.sp, modifier = Modifier.width(42.dp))
                    Slider(
                        value = if (dragging) dragValue else (vm.positionMs.toFloat() / duration.toFloat()).coerceIn(0f, 1f),
                        onValueChange = {
                            dragging = true
                            dragValue = it
                        },
                        onValueChangeFinished = {
                            dragging = false
                            vm.seekTo((dragValue * duration).toLong())
                        },
                        colors =
                            SliderDefaults.colors(
                                thumbColor = MobileColors.Accent,
                                activeTrackColor = MobileColors.Accent,
                                inactiveTrackColor = Color.White.copy(alpha = 0.28f),
                            ),
                        modifier = Modifier.weight(1f).height(26.dp),
                    )
                    Text(
                        formatDuration(vm.durationMs),
                        color = Color.White.copy(alpha = 0.75f),
                        fontSize = 11.sp,
                        modifier = Modifier.width(42.dp).padding(start = 6.dp),
                    )
                }

                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { vm.playPreviousEpisode() }, modifier = Modifier.size(36.dp)) {
                        Icon(Icons.Rounded.SkipPrevious, contentDescription = "上一集", tint = Color.White)
                    }
                    IconButton(onClick = { vm.togglePlayPause() }, modifier = Modifier.size(40.dp)) {
                        Icon(
                            imageVector = if (vm.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                            contentDescription = "播放/暂停",
                            tint = Color.White,
                            modifier = Modifier.size(28.dp),
                        )
                    }
                    IconButton(onClick = { vm.playNextEpisode() }, modifier = Modifier.size(36.dp)) {
                        Icon(Icons.Rounded.SkipNext, contentDescription = "下一集", tint = Color.White)
                    }

                    Spacer(Modifier.weight(1f))

                    // 铺满/原比例切换（竖屏）
                    if (!vm.isLandscapePlayer) {
                        Surface(
                            color = Color.White.copy(alpha = 0.16f),
                            shape = RoundedCornerShape(6.dp),
                            modifier =
                                Modifier.clickable {
                                    val next = !vm.settings.fillPortraitScreen
                                    vm.updateSettings(vm.settings.copy(fillPortraitScreen = next))
                                    vm.showToast(if (next) "竖屏铺满" else "原始比例")
                                },
                        ) {
                            Text(
                                text = if (vm.settings.fillPortraitScreen) "铺满" else "原比例",
                                color = Color.White,
                                fontSize = 11.sp,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                    }

                    // 清晰度
                    val renditions =
                        vm.playingLadder
                            ?.let { it.qualityUpgrades + it.renditions }
                            ?.distinctBy { "${it.quality}-${it.codec}" }
                            ?.sortedByDescending { it.quality }
                            .orEmpty()
                    if (renditions.isNotEmpty()) {
                        Box {
                            Surface(
                                color = Color.White.copy(alpha = 0.16f),
                                shape = RoundedCornerShape(6.dp),
                                modifier = Modifier.clickable { showQualityMenu = true },
                            ) {
                                Text(
                                    text = vm.playingRendition?.quality?.takeIf { it > 0 }?.let { "${it}P" } ?: "自动",
                                    color = Color.White,
                                    fontSize = 11.sp,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                )
                            }
                            DropdownMenu(expanded = showQualityMenu, onDismissRequest = { showQualityMenu = false }) {
                                renditions.forEach { r ->
                                    DropdownMenuItem(
                                        text = {
                                            Text(
                                                text = "${if (r.quality > 0) "${r.quality}P" else "默认"} (${r.codec.uppercase().ifBlank { "MP4" }})",
                                                color = if (r.url == vm.playingRendition?.url) MobileColors.Accent else MobileColors.TextPrimary,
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

                    // 倍速
                    Box {
                        Surface(
                            color = Color.White.copy(alpha = 0.16f),
                            shape = RoundedCornerShape(6.dp),
                            modifier = Modifier.clickable { showRateMenu = true },
                        ) {
                            Text(
                                text = "${vm.settings.playbackRate}x",
                                color = Color.White,
                                fontSize = 11.sp,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            )
                        }
                        DropdownMenu(expanded = showRateMenu, onDismissRequest = { showRateMenu = false }) {
                            listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f).forEach { rate ->
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            "${rate}x",
                                            color = if (vm.settings.playbackRate == rate) MobileColors.Accent else MobileColors.TextPrimary,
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
                }
            }
        }

        // 7. 底部弹出选集 / 评论半屏面板
        if (sheet != MobileSheet.NONE) {
            Box(
                modifier = Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.45f)).clickable { sheet = MobileSheet.NONE },
            ) {
                Column(
                    modifier =
                        Modifier.align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .fillMaxHeight(0.58f)
                            .clip(RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp))
                            .background(MobileColors.Bar)
                            .clickable(enabled = false) {},
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = if (sheet == MobileSheet.EPISODES) "选集目录" else "本集评论与剧评",
                            color = MobileColors.TextPrimary,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(onClick = { sheet = MobileSheet.NONE }) {
                            Icon(Icons.Rounded.Close, contentDescription = "关闭", tint = MobileColors.TextSecondary)
                        }
                    }
                    HorizontalDivider(color = MobileColors.Border.copy(alpha = 0.5f))
                    if (sheet == MobileSheet.EPISODES) {
                        MobileEpisodesSheet(vm) { sheet = MobileSheet.NONE }
                    } else {
                        MobileCommentsSheet(vm)
                    }
                }
            }
        }
    }
}

@Composable
private fun PlayerSideAction(
    icon: ImageVector,
    label: String,
    tint: Color = Color.White,
    onClick: () -> Unit,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.clickable(onClick = onClick),
    ) {
        Box(
            modifier = Modifier.size(40.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.42f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, contentDescription = label, tint = tint, modifier = Modifier.size(22.dp))
        }
        Spacer(Modifier.height(2.dp))
        Text(
            text = label,
            color = Color.White,
            fontSize = 10.sp,
            style = TextStyle(shadow = Shadow(color = Color.Black, blurRadius = 3f)),
        )
    }
}

@Composable
private fun MobileDanmakuOverlay(
    items: List<MobileDanmaku>,
    positionMs: Long,
    modifier: Modifier = Modifier,
) {
    val travelMs = 8000L
    val visible = items.filter { (positionMs - it.timeMs) in 0L..travelMs }.take(18)
    if (visible.isEmpty()) return

    BoxWithConstraints(modifier = modifier) {
        val widthPx = constraints.maxWidth.toFloat().coerceAtLeast(1f)
        visible.forEach { item ->
            val progress = (positionMs - item.timeMs).toFloat() / travelMs.toFloat()
            val xOffset = ((1.0f - progress * 1.4f) * widthPx).roundToInt()
            Text(
                text = item.text,
                color = Color.White.copy(alpha = 0.88f),
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                style = TextStyle(shadow = Shadow(color = Color.Black.copy(alpha = 0.85f), blurRadius = 4f)),
                modifier = Modifier.padding(top = (26.dp) * item.track).offset { IntOffset(xOffset, 0) },
            )
        }
    }
}

@kotlin.OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MobileEpisodesSheet(vm: MobileViewModel, onPicked: () -> Unit) {
    val detail = vm.playingDetail ?: return
    Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(14.dp)) {
        Text(
            "共 ${detail.episodes.size} 集 · 当前第 ${vm.playingEpisodeIndex + 1} 集",
            color = MobileColors.TextSecondary,
            fontSize = 12.sp,
        )
        Spacer(Modifier.height(10.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            detail.episodes.indices.forEach { idx ->
                val cur = idx == vm.playingEpisodeIndex
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = if (cur) MobileColors.Accent else MobileColors.Elevated,
                    border = if (cur) null else BorderStroke(1.dp, MobileColors.Border),
                    modifier =
                        Modifier.width(56.dp)
                            .height(38.dp)
                            .clickable {
                                vm.playSeries(detail, idx, 0L)
                                onPicked()
                            },
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text(
                            text = "${idx + 1}",
                            color = if (cur) Color.White else MobileColors.TextPrimary,
                            fontSize = 13.sp,
                            fontWeight = if (cur) FontWeight.Bold else FontWeight.Normal,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MobileCommentsSheet(vm: MobileViewModel) {
    var showReviews by remember { mutableStateOf(false) }
    val list = if (showReviews) vm.seriesReviews else vm.episodeComments

    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            MobilePill("本集评论 (${vm.episodeComments.size})", selected = !showReviews) { showReviews = false }
            MobilePill("剧评 (${vm.seriesReviews.size})", selected = showReviews) { showReviews = true }
            if (vm.commentsRating > 0) {
                Spacer(Modifier.weight(1f))
                Text("★ ${"%.1f".format(vm.commentsRating)}", color = MobileColors.Gold, fontSize = 12.sp, fontWeight = FontWeight.Bold)
            }
        }
        HorizontalDivider(color = MobileColors.Border.copy(alpha = 0.4f))
        when {
            vm.commentsLoading -> {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = MobileColors.Accent, modifier = Modifier.size(22.dp))
                }
            }
            list.isEmpty() -> {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("暂无公开评论", color = MobileColors.TextMuted, fontSize = 13.sp)
                }
            }
            else -> {
                LazyColumn(
                    modifier = Modifier.fillMaxSize().padding(horizontal = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    item { Spacer(Modifier.height(4.dp)) }
                    items(list, key = { it.id }) { c ->
                        Column(
                            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(MobileColors.Surface).padding(10.dp),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(c.author, color = MobileColors.Gold, fontSize = 12.sp, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (c.likes > 0) {
                                    Icon(Icons.Rounded.ThumbUp, contentDescription = null, tint = MobileColors.TextMuted, modifier = Modifier.size(11.dp))
                                    Spacer(Modifier.width(3.dp))
                                    Text("${c.likes}", color = MobileColors.TextMuted, fontSize = 11.sp)
                                }
                            }
                            Spacer(Modifier.height(4.dp))
                            Text(c.content, color = MobileColors.TextPrimary, fontSize = 13.sp, lineHeight = 18.sp)
                        }
                    }
                    item { Spacer(Modifier.height(10.dp)) }
                }
            }
        }
    }
}
