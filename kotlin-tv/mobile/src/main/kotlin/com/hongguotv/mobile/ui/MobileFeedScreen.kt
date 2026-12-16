// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.mobile.ui

import android.view.ViewGroup
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.BookmarkBorder
import androidx.compose.material.icons.rounded.ChatBubbleOutline
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.List
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Subtitles
import androidx.compose.material.icons.rounded.SubtitlesOff
import androidx.compose.material.icons.rounded.ThumbUp
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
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
import com.hongguotv.mobile.MobileFeedChannel
import com.hongguotv.mobile.MobileViewModel
import kotlin.math.roundToInt

private enum class FeedSheet {
    NONE,
    EPISODES,
    COMMENTS,
}

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
fun MobileFeedScreen(vm: MobileViewModel) {
    val series = vm.currentFeedSeries
    val detail = vm.playingDetail?.takeIf { series != null && it.series.id == series.id }
    val hint = series?.let { vm.feedHints[it.id] }
    val totalEpisodes =
        maxOf(detail?.episodes?.size ?: 0, hint?.episodeCount ?: 0)

    var sheet by remember { mutableStateOf(FeedSheet.NONE) }
    var dragging by remember { mutableStateOf(false) }
    var dragValue by remember { mutableFloatStateOf(0f) }

    val duration = vm.durationMs.coerceAtLeast(1L)

    Box(
        modifier =
            Modifier.fillMaxSize()
                .background(Color.Black)
                .pointerInput(series?.id, vm.feedIndex) {
                    detectTapGestures(
                        onTap = {
                            if (sheet != FeedSheet.NONE) sheet = FeedSheet.NONE
                            else vm.togglePlayPause()
                        },
                        onDoubleTap = {
                            if (series != null) vm.toggleFavorite(series)
                        },
                    )
                }
                .pointerInput(series?.id, vm.feedIndex, sheet) {
                    var totalDragY = 0f
                    detectVerticalDragGestures(
                        onDragStart = { totalDragY = 0f },
                        onVerticalDrag = { _, dragAmount -> totalDragY += dragAmount },
                        onDragEnd = {
                            if (sheet == FeedSheet.NONE) {
                                if (totalDragY < -110f) vm.nextFeedSeries()
                                else if (totalDragY > 110f) vm.previousFeedSeries()
                            }
                        },
                    )
                },
    ) {
        // 1. 全屏推荐视频播放画面
        if (series != null) {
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
                        if (vm.settings.fillPortraitScreen) AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                        else AspectRatioFrameLayout.RESIZE_MODE_FIT
                },
                modifier = Modifier.fillMaxSize(),
            )
        }

        // 2. 顶部与底部渐暗遮罩，保证文字清晰可读
        Box(
            modifier =
                Modifier.fillMaxWidth()
                    .height(108.dp)
                    .align(Alignment.TopCenter)
                    .background(
                        Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.72f), Color.Transparent))
                    ),
        )
        Box(
            modifier =
                Modifier.fillMaxWidth()
                    .height(230.dp)
                    .align(Alignment.BottomCenter)
                    .background(
                        Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.88f)))
                    ),
        )

        // 3. 滚动弹幕覆盖层
        if (vm.settings.danmakuEnabled && vm.danmakuItems.isNotEmpty() && series != null) {
            FeedDanmakuOverlay(
                items = vm.danmakuItems,
                positionMs = vm.positionMs,
                modifier = Modifier.fillMaxSize().padding(top = 64.dp, bottom = 190.dp),
            )
        }

        // 4. 暂停时中央半透明播放大图标（抖音 / 红果官方同款交互）
        if (series != null && !vm.isPlaying && !vm.playerLoading && !vm.isBuffering && vm.playerError == null) {
            Box(
                modifier =
                    Modifier.align(Alignment.Center)
                        .size(68.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.45f))
                        .clickable { vm.togglePlayPause() },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.PlayArrow,
                    contentDescription = "继续播放",
                    tint = Color.White.copy(alpha = 0.92f),
                    modifier = Modifier.size(44.dp),
                )
            }
        }

        // 5. 加载 / 缓冲 / 错误提示
        if (vm.feedLoading && series == null) {
            Column(
                modifier = Modifier.align(Alignment.Center),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                CircularProgressIndicator(color = MobileColors.Accent)
                Spacer(Modifier.height(10.dp))
                Text("正在获取「${vm.feedChannel.label}」热播推荐…", color = Color.White, fontSize = 13.sp)
            }
        } else if (vm.feedError != null && series == null) {
            Column(
                modifier = Modifier.align(Alignment.Center).padding(28.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(vm.feedError.orEmpty(), color = MobileColors.TextSecondary, fontSize = 13.sp)
                Spacer(Modifier.height(12.dp))
                Button(
                    onClick = { vm.loadFeed(reset = true) },
                    colors = ButtonDefaults.buttonColors(containerColor = MobileColors.Accent),
                ) { Text("重试加载推荐") }
            }
        } else if (vm.playerLoading || vm.showBufferingIndicator) {
            Column(
                modifier =
                    Modifier.align(Alignment.Center)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color.Black.copy(alpha = 0.65f))
                        .padding(horizontal = 18.dp, vertical = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                CircularProgressIndicator(color = MobileColors.Accent, modifier = Modifier.size(26.dp), strokeWidth = 3.dp)
                Spacer(Modifier.height(8.dp))
                Text(vm.playerStatusText.ifBlank { "正在缓冲…" }, color = Color.White, fontSize = 12.sp)
            }
        } else if (vm.playerError != null && series != null) {
            Column(
                modifier =
                    Modifier.align(Alignment.Center)
                        .padding(horizontal = 24.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(MobileColors.Surface.copy(alpha = 0.95f))
                        .border(1.dp, MobileColors.Border, RoundedCornerShape(12.dp))
                        .padding(18.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text("这部剧暂时加载失败", color = MobileColors.TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(6.dp))
                Text(vm.playerError.orEmpty(), color = MobileColors.TextSecondary, fontSize = 12.sp)
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = { vm.playFeedAt(vm.feedIndex) },
                        colors = ButtonDefaults.buttonColors(containerColor = MobileColors.Elevated),
                    ) { Text("重试") }
                    Button(
                        onClick = { vm.nextFeedSeries() },
                        colors = ButtonDefaults.buttonColors(containerColor = MobileColors.Accent),
                    ) { Text("下一部") }
                }
            }
        }

        // 6. 顶部悬浮频道栏：推荐 / 真人剧 / AI剧 / 漫剧 + 刷新
        Row(
            modifier =
                Modifier.fillMaxWidth()
                    .align(Alignment.TopCenter)
                    .padding(horizontal = 12.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                MobileFeedChannel.entries.forEach { ch ->
                    val selected = vm.feedChannel == ch
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier =
                            Modifier.clickable { vm.switchFeedChannel(ch) }
                                .padding(horizontal = 2.dp, vertical = 2.dp),
                    ) {
                        Text(
                            text = ch.label,
                            color = if (selected) Color.White else Color.White.copy(alpha = 0.68f),
                            fontSize = if (selected) 17.sp else 15.sp,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                            style = TextStyle(shadow = Shadow(color = Color.Black.copy(alpha = 0.8f), blurRadius = 4f)),
                        )
                        Spacer(Modifier.height(3.dp))
                        Box(
                            modifier =
                                Modifier.width(if (selected) 20.dp else 0.dp)
                                    .height(3.dp)
                                    .clip(RoundedCornerShape(2.dp))
                                    .background(if (selected) MobileColors.Accent else Color.Transparent),
                        )
                    }
                }
            }
            IconButton(onClick = { vm.refreshFeed() }, modifier = Modifier.size(34.dp)) {
                Icon(Icons.Rounded.Refresh, contentDescription = "刷新推荐", tint = Color.White, modifier = Modifier.size(20.dp))
            }
        }

        // 7. 右侧悬浮快捷交互栏（收藏、选集、评论、弹幕、上下切换）
        if (series != null && sheet == FeedSheet.NONE) {
            val fav = vm.isFavorite(series.id)
            Column(
                modifier =
                    Modifier.align(Alignment.BottomEnd)
                        .padding(end = 10.dp, bottom = 58.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                FeedSideButton(
                    icon = if (fav) Icons.Rounded.Bookmark else Icons.Rounded.BookmarkBorder,
                    label = if (fav) "已追剧" else "追剧",
                    tint = if (fav) MobileColors.Accent else Color.White,
                ) { vm.toggleFavorite(series) }

                FeedSideButton(
                    icon = Icons.Rounded.List,
                    label = if (totalEpisodes > 0) "全${totalEpisodes}集" else "选集",
                ) { sheet = FeedSheet.EPISODES }

                FeedSideButton(
                    icon = Icons.Rounded.ChatBubbleOutline,
                    label = if (vm.episodeComments.isNotEmpty()) "${vm.episodeComments.size}" else "评论",
                ) { sheet = FeedSheet.COMMENTS }

                FeedSideButton(
                    icon = if (vm.settings.danmakuEnabled) Icons.Rounded.Subtitles else Icons.Rounded.SubtitlesOff,
                    label = if (vm.settings.danmakuEnabled) "弹幕" else "无弹幕",
                    tint = if (vm.settings.danmakuEnabled) MobileColors.Accent else Color.White.copy(alpha = 0.7f),
                ) {
                    val next = !vm.settings.danmakuEnabled
                    vm.updateSettings(vm.settings.copy(danmakuEnabled = next))
                    vm.showToast(if (next) "已开启弹幕" else "已关闭弹幕")
                }

                // 快捷上一部/下一部按钮（同时支持直接手势上下滑）
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Box(
                        modifier =
                            Modifier.size(32.dp)
                                .clip(CircleShape)
                                .background(Color.Black.copy(alpha = 0.45f))
                                .clickable { vm.previousFeedSeries() },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(Icons.Rounded.KeyboardArrowUp, contentDescription = "上一部", tint = Color.White, modifier = Modifier.size(20.dp))
                    }
                    Box(
                        modifier =
                            Modifier.size(32.dp)
                                .clip(CircleShape)
                                .background(Color.Black.copy(alpha = 0.45f))
                                .clickable { vm.nextFeedSeries() },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(Icons.Rounded.KeyboardArrowDown, contentDescription = "下一部", tint = Color.White, modifier = Modifier.size(20.dp))
                    }
                }
            }
        }

        // 8. 左下角剧集信息 + 「看全集」按钮 + 底部贴边细进度条
        if (series != null) {
            Column(
                modifier =
                    Modifier.fillMaxWidth()
                        .align(Alignment.BottomStart)
                        .padding(start = 14.dp, end = 14.dp, bottom = 6.dp),
            ) {
                Column(modifier = Modifier.fillMaxWidth(0.78f)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Surface(
                            color = MobileColors.Accent,
                            shape = RoundedCornerShape(4.dp),
                        ) {
                            Text(
                                text = "第 1 集",
                                color = Color.White,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                        Text(
                            text = series.title,
                            color = Color.White,
                            fontSize = 17.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = TextStyle(shadow = Shadow(color = Color.Black, blurRadius = 4f)),
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    val sub =
                        buildString {
                            if (totalEpisodes > 0) append("全 $totalEpisodes 集 · ")
                            else if (series.badge.isNotBlank()) append("${series.badge} · ")
                            append("看完本集自动进第 2 集 · 上滑换剧")
                        }
                    Text(
                        text = sub,
                        color = MobileColors.Gold,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (series.description.isNotBlank() || series.tags.isNotBlank()) {
                        Spacer(Modifier.height(3.dp))
                        Text(
                            text = series.description.ifBlank { series.tags },
                            color = Color.White.copy(alpha = 0.82f),
                            fontSize = 12.sp,
                            lineHeight = 16.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Surface(
                            color = MobileColors.Accent,
                            shape = RoundedCornerShape(18.dp),
                            modifier = Modifier.clickable { vm.enterFullDramaFromFeed(0, keepCurrentIfFirst = true) },
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(Icons.Rounded.PlayArrow, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(3.dp))
                                Text(
                                    text = if (totalEpisodes > 0) "看全集 ($totalEpisodes 集)" else "进入正剧看全集",
                                    color = Color.White,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                        Surface(
                            color = Color.White.copy(alpha = 0.16f),
                            shape = RoundedCornerShape(18.dp),
                            modifier = Modifier.clickable { vm.openDetail(series) },
                        ) {
                            Text(
                                text = "简介",
                                color = Color.White,
                                fontSize = 12.sp,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            )
                        }
                    }
                }

                Spacer(Modifier.height(4.dp))
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        formatDuration(if (dragging) (dragValue * duration).toLong() else vm.positionMs),
                        color = Color.White.copy(alpha = 0.78f),
                        fontSize = 10.sp,
                        modifier = Modifier.width(36.dp),
                    )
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
                        modifier = Modifier.weight(1f).height(20.dp),
                    )
                    Text(
                        formatDuration(vm.durationMs),
                        color = Color.White.copy(alpha = 0.65f),
                        fontSize = 10.sp,
                        modifier = Modifier.width(36.dp).padding(start = 4.dp),
                    )
                }
            }
        }

        // 9. 底部半屏选集 / 评论面板
        if (sheet != FeedSheet.NONE && series != null) {
            Box(
                modifier = Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.45f)).clickable { sheet = FeedSheet.NONE },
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
                            text = if (sheet == FeedSheet.EPISODES) "选集 · ${series.title}" else "评论 · ${series.title}",
                            color = MobileColors.TextPrimary,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(onClick = { sheet = FeedSheet.NONE }) {
                            Icon(Icons.Rounded.Close, contentDescription = "关闭", tint = MobileColors.TextSecondary)
                        }
                    }
                    HorizontalDivider(color = MobileColors.Border.copy(alpha = 0.5f))
                    if (sheet == FeedSheet.EPISODES) {
                        FeedEpisodesSheet(vm) { idx ->
                            sheet = FeedSheet.NONE
                            vm.enterFullDramaFromFeed(idx, keepCurrentIfFirst = idx == 0)
                        }
                    } else {
                        FeedCommentsSheet(vm)
                    }
                }
            }
        }
    }
}

@Composable
private fun FeedSideButton(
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
private fun FeedDanmakuOverlay(
    items: List<MobileDanmaku>,
    positionMs: Long,
    modifier: Modifier = Modifier,
) {
    val travelMs = 8000L
    val visible = items.filter { (positionMs - it.timeMs) in 0L..travelMs }.take(15)
    if (visible.isEmpty()) return

    BoxWithConstraints(modifier = modifier) {
        val widthPx = constraints.maxWidth.toFloat().coerceAtLeast(1f)
        visible.forEach { item ->
            val progress = (positionMs - item.timeMs).toFloat() / travelMs.toFloat()
            val xOffset = ((1.0f - progress * 1.4f) * widthPx).roundToInt()
            Text(
                text = item.text,
                color = Color.White.copy(alpha = 0.85f),
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                style = TextStyle(shadow = Shadow(color = Color.Black.copy(alpha = 0.85f), blurRadius = 4f)),
                modifier = Modifier.padding(top = (25.dp) * item.track).offset { IntOffset(xOffset, 0) },
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FeedEpisodesSheet(vm: MobileViewModel, onPickEpisode: (Int) -> Unit) {
    val detail = vm.playingDetail
    val episodes = detail?.episodes.orEmpty()
    if (episodes.size <= 1) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                CircularProgressIndicator(color = MobileColors.Accent, modifier = Modifier.size(24.dp))
                Spacer(Modifier.height(8.dp))
                Text("正在获取全集目录…", color = MobileColors.TextSecondary, fontSize = 12.sp)
            }
        }
        return
    }
    Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(14.dp)) {
        Text("共 ${episodes.size} 集 · 点击任意集直接进入正剧播放", color = MobileColors.TextSecondary, fontSize = 12.sp)
        Spacer(Modifier.height(10.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            episodes.indices.forEach { idx ->
                val cur = idx == vm.playingEpisodeIndex
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = if (cur) MobileColors.Accent else MobileColors.Elevated,
                    border = if (cur) null else BorderStroke(1.dp, MobileColors.Border),
                    modifier =
                        Modifier.width(56.dp)
                            .height(38.dp)
                            .clickable { onPickEpisode(idx) },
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
private fun FeedCommentsSheet(vm: MobileViewModel) {
    val list = vm.episodeComments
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
