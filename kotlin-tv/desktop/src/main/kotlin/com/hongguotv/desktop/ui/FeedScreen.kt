// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.desktop.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.BookmarkBorder
import androidx.compose.material.icons.rounded.CropFree
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.List
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Subtitles
import androidx.compose.material.icons.rounded.SubtitlesOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.graphics.vector.ImageVector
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
import com.hongguotv.desktop.DesktopFeedChannel
import com.hongguotv.desktop.DesktopViewModel
import kotlin.math.roundToInt

@Composable
fun FeedScreen(vm: DesktopViewModel) {
    val player = vm.player
    val series = vm.currentFeedSeries
    val detail = vm.playingDetail?.takeIf { series != null && it.series.id == series.id }
    val hint = series?.let { vm.feedHints[it.id] }
    val totalEpisodes = maxOf(detail?.episodes?.size ?: 0, hint?.episodeCount ?: 0)

    var dragging by remember { mutableStateOf(false) }
    var dragValue by remember { mutableFloatStateOf(0f) }
    var lastWheelAt by remember { mutableLongStateOf(0L) }

    val duration = player.durationMs.coerceAtLeast(1L)

    Box(
        modifier =
            Modifier.fillMaxSize()
                .background(Color.Black)
                .pointerInput(series?.id, vm.feedIndex) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent()
                            if (event.type == PointerEventType.Scroll) {
                                val deltaY = event.changes.firstOrNull()?.scrollDelta?.y ?: 0f
                                val now = System.currentTimeMillis()
                                if (now - lastWheelAt > 450L) {
                                    if (deltaY > 0.2f) {
                                        lastWheelAt = now
                                        vm.nextFeedSeries()
                                    } else if (deltaY < -0.2f) {
                                        lastWheelAt = now
                                        vm.previousFeedSeries()
                                    }
                                }
                            }
                        }
                    }
                }
                .pointerInput(series?.id) {
                    detectTapGestures(
                        onTap = { if (series != null) player.togglePlayPause() },
                        onDoubleTap = { if (series != null) vm.enterCleanMode() },
                    )
                },
    ) {
        // 1. 视频画面
        val frame = player.frame
        if (frame != null && series != null) {
            Image(
                bitmap = frame,
                contentDescription = "推荐短剧画面",
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize(),
            )
        }

        // 2. 顶底渐暗遮罩
        Box(
            modifier =
                Modifier.fillMaxWidth()
                    .height(100.dp)
                    .align(Alignment.TopCenter)
                    .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.78f), Color.Transparent))),
        )
        Box(
            modifier =
                Modifier.fillMaxWidth()
                    .height(220.dp)
                    .align(Alignment.BottomCenter)
                    .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.88f)))),
        )

        // 3. 弹幕覆盖层
        if (vm.settings.danmakuEnabled && vm.danmakuItems.isNotEmpty() && frame != null) {
            DesktopFeedDanmaku(
                items = vm.danmakuItems,
                positionMs = player.positionMs,
                opacity = vm.settings.danmakuOpacity,
                modifier = Modifier.fillMaxSize().padding(top = 64.dp, bottom = 180.dp),
            )
        }

        // 4. 暂停时居中播放按钮
        if (series != null && !player.isPlaying && !vm.playerLoading && !player.isBuffering && vm.playerError == null) {
            Box(
                modifier =
                    Modifier.align(Alignment.Center)
                        .size(72.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.48f))
                        .clickable { player.togglePlayPause() },
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Rounded.PlayArrow, contentDescription = "继续播放", tint = Color.White, modifier = Modifier.size(46.dp))
            }
        }

        // 5. 加载 / 缓冲 / 错误状态
        if (vm.feedLoading && series == null) {
            Column(modifier = Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                CircularProgressIndicator(color = CinemaColors.Accent)
                Spacer(Modifier.height(10.dp))
                Text("正在获取「${vm.feedChannel.label}」热播推荐…", color = Color.White, fontSize = 14.sp)
            }
        } else if (vm.feedError != null && series == null) {
            Column(modifier = Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(vm.feedError.orEmpty(), color = CinemaColors.TextSecondary, fontSize = 14.sp)
                Spacer(Modifier.height(12.dp))
                Button(
                    onClick = { vm.loadFeed(reset = true) },
                    colors = ButtonDefaults.buttonColors(containerColor = CinemaColors.Accent),
                ) { Text("重新加载推荐") }
            }
        } else if (vm.playerLoading || player.isBuffering) {
            Column(
                modifier =
                    Modifier.align(Alignment.Center)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color.Black.copy(alpha = 0.68f))
                        .padding(horizontal = 22.dp, vertical = 14.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                CircularProgressIndicator(color = CinemaColors.Accent, modifier = Modifier.size(28.dp), strokeWidth = 3.dp)
                Spacer(Modifier.height(8.dp))
                Text(vm.playerStatusText.ifBlank { "缓冲中…" }, color = Color.White, fontSize = 13.sp)
            }
        } else if (vm.playerError != null && series != null) {
            Column(
                modifier =
                    Modifier.align(Alignment.Center)
                        .clip(RoundedCornerShape(12.dp))
                        .background(CinemaColors.Surface.copy(alpha = 0.95f))
                        .border(1.dp, CinemaColors.Border, RoundedCornerShape(12.dp))
                        .padding(22.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text("当前推荐剧集加载失败", color = CinemaColors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(6.dp))
                Text(vm.playerError.orEmpty(), color = CinemaColors.TextSecondary, fontSize = 12.sp)
                Spacer(Modifier.height(14.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = { vm.playFeedAt(vm.feedIndex) },
                        colors = ButtonDefaults.buttonColors(containerColor = CinemaColors.SurfaceElevated),
                    ) { Text("重试") }
                    Button(
                        onClick = { vm.nextFeedSeries() },
                        colors = ButtonDefaults.buttonColors(containerColor = CinemaColors.Accent),
                    ) { Text("下一部") }
                }
            }
        }

        // 6. 顶部悬浮频道栏：推荐 / 真人剧 / AI剧 / 漫剧 + 刷新 + 切海报墙
        Row(
            modifier =
                Modifier.fillMaxWidth()
                    .align(Alignment.TopCenter)
                    .padding(horizontal = 24.dp, vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(18.dp), verticalAlignment = Alignment.CenterVertically) {
                DesktopFeedChannel.entries.forEach { ch ->
                    val selected = vm.feedChannel == ch
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.clickable { vm.switchFeedChannel(ch) }.padding(vertical = 2.dp),
                    ) {
                        Text(
                            text = ch.label,
                            color = if (selected) Color.White else Color.White.copy(alpha = 0.68f),
                            fontSize = if (selected) 18.sp else 15.sp,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                            style = TextStyle(shadow = Shadow(color = Color.Black, blurRadius = 4f)),
                        )
                        Spacer(Modifier.height(4.dp))
                        Box(
                            modifier =
                                Modifier.width(if (selected) 24.dp else 0.dp)
                                    .height(3.dp)
                                    .clip(RoundedCornerShape(2.dp))
                                    .background(if (selected) CinemaColors.Accent else Color.Transparent),
                        )
                    }
                }
            }
            Spacer(Modifier.weight(1f))
            Surface(
                color = Color.White.copy(alpha = 0.14f),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.clickable { vm.enterCleanMode() },
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Rounded.CropFree, contentDescription = null, tint = CinemaColors.Gold, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(5.dp))
                    Text("纯净无黑边", color = Color.White, fontSize = 12.sp)
                }
            }
            Spacer(Modifier.width(8.dp))
            Surface(
                color = Color.White.copy(alpha = 0.14f),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.clickable { vm.toggleHomeFeedMode(false) },
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Rounded.GridView, contentDescription = null, tint = Color.White, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(5.dp))
                    Text("海报墙", color = Color.White, fontSize = 12.sp)
                }
            }
            Spacer(Modifier.width(8.dp))
            IconButton(onClick = { vm.refreshFeed() }) {
                Icon(Icons.Rounded.Refresh, contentDescription = "刷新推荐", tint = Color.White)
            }
        }

        // 7. 右侧悬浮操作栏
        if (series != null) {
            val fav = vm.isFavorite(series.id)
            Column(
                modifier = Modifier.align(Alignment.CenterEnd).padding(end = 22.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                DesktopFeedAction(
                    icon = Icons.Rounded.KeyboardArrowUp,
                    label = "上一部",
                ) { vm.previousFeedSeries() }

                DesktopFeedAction(
                    icon = Icons.Rounded.KeyboardArrowDown,
                    label = "下一部",
                    tint = CinemaColors.Accent,
                ) { vm.nextFeedSeries() }

                DesktopFeedAction(
                    icon = if (fav) Icons.Rounded.Bookmark else Icons.Rounded.BookmarkBorder,
                    label = if (fav) "已追剧" else "追剧",
                    tint = if (fav) CinemaColors.Accent else Color.White,
                ) { vm.toggleFavorite(series) }

                DesktopFeedAction(
                    icon = Icons.Rounded.List,
                    label = if (totalEpisodes > 0) "全${totalEpisodes}集" else "正剧",
                ) { vm.enterFullDramaFromFeed(0, keepCurrentIfFirst = true) }

                DesktopFeedAction(
                    icon = if (vm.settings.danmakuEnabled) Icons.Rounded.Subtitles else Icons.Rounded.SubtitlesOff,
                    label = if (vm.settings.danmakuEnabled) "弹幕开" else "弹幕关",
                    tint = if (vm.settings.danmakuEnabled) CinemaColors.Accent else Color.White.copy(alpha = 0.7f),
                ) {
                    val next = !vm.settings.danmakuEnabled
                    vm.updateSettings(vm.settings.copy(danmakuEnabled = next))
                    vm.showToast(if (next) "已开启弹幕" else "已关闭弹幕")
                }
            }
        }

        // 8. 左下角剧集信息 + 「进入正剧看全集」 + 底部细进度条
        if (series != null) {
            Column(
                modifier =
                    Modifier.fillMaxWidth()
                        .align(Alignment.BottomStart)
                        .padding(horizontal = 24.dp, vertical = 14.dp),
            ) {
                Column(modifier = Modifier.fillMaxWidth(0.76f)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Surface(color = CinemaColors.Accent, shape = RoundedCornerShape(4.dp)) {
                            Text(
                                text = "第 1 集",
                                color = Color.White,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                            )
                        }
                        Text(
                            text = series.title,
                            color = Color.White,
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = TextStyle(shadow = Shadow(color = Color.Black, blurRadius = 4f)),
                        )
                    }
                    Spacer(Modifier.height(5.dp))
                    val sub =
                        buildString {
                            if (totalEpisodes > 0) append("全 $totalEpisodes 集 · ")
                            else if (series.badge.isNotBlank()) append("${series.badge} · ")
                            append("看完自动进第 2 集 · 滚轮或 ↑↓ 切剧 · 空格暂停 · 回车看全集")
                        }
                    Text(text = sub, color = CinemaColors.Gold, fontSize = 12.sp, maxLines = 1)
                    if (series.description.isNotBlank() || series.tags.isNotBlank()) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = series.description.ifBlank { series.tags },
                            color = Color.White.copy(alpha = 0.82f),
                            fontSize = 13.sp,
                            lineHeight = 18.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(
                            onClick = { vm.enterFullDramaFromFeed(0, keepCurrentIfFirst = true) },
                            colors = ButtonDefaults.buttonColors(containerColor = CinemaColors.Accent),
                            shape = RoundedCornerShape(18.dp),
                        ) {
                            Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(
                                text = if (totalEpisodes > 0) "进入正剧 · 看全 $totalEpisodes 集" else "进入正剧看全集",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                        Surface(
                            color = Color.White.copy(alpha = 0.16f),
                            shape = RoundedCornerShape(18.dp),
                            modifier = Modifier.clickable { vm.openDetail(series) },
                        ) {
                            Text(
                                text = "详情简介",
                                color = Color.White,
                                fontSize = 13.sp,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                            )
                        }
                    }
                }

                Spacer(Modifier.height(8.dp))
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        formatDuration(if (dragging) (dragValue * duration).toLong() else player.positionMs),
                        color = Color.White.copy(alpha = 0.8f),
                        fontSize = 11.sp,
                        modifier = Modifier.width(44.dp),
                    )
                    Slider(
                        value = if (dragging) dragValue else (player.positionMs.toFloat() / duration.toFloat()).coerceIn(0f, 1f),
                        onValueChange = {
                            dragging = true
                            dragValue = it
                        },
                        onValueChangeFinished = {
                            dragging = false
                            player.seekTo((dragValue * duration).toLong())
                        },
                        colors =
                            SliderDefaults.colors(
                                thumbColor = CinemaColors.Accent,
                                activeTrackColor = CinemaColors.Accent,
                                inactiveTrackColor = Color.White.copy(alpha = 0.25f),
                            ),
                        modifier = Modifier.weight(1f).height(22.dp),
                    )
                    Text(
                        formatDuration(player.durationMs),
                        color = Color.White.copy(alpha = 0.7f),
                        fontSize = 11.sp,
                        modifier = Modifier.width(44.dp).padding(start = 6.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun DesktopFeedAction(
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
            modifier = Modifier.size(44.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.5f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, contentDescription = label, tint = tint, modifier = Modifier.size(24.dp))
        }
        Spacer(Modifier.height(3.dp))
        Text(
            text = label,
            color = Color.White,
            fontSize = 11.sp,
            style = TextStyle(shadow = Shadow(color = Color.Black, blurRadius = 3f)),
        )
    }
}

@Composable
private fun DesktopFeedDanmaku(
    items: List<DanmakuItem>,
    positionMs: Long,
    opacity: Float,
    modifier: Modifier = Modifier,
) {
    val travelMs = 9000L
    val visible = items.filter { (positionMs - it.timeMs) in 0L..travelMs }.take(20)
    if (visible.isEmpty()) return

    BoxWithConstraints(modifier = modifier) {
        val widthPx = constraints.maxWidth.toFloat().coerceAtLeast(1f)
        visible.forEach { item ->
            val progress = (positionMs - item.timeMs).toFloat() / travelMs.toFloat()
            val xOffset = ((1.0f - progress * 1.35f) * widthPx).roundToInt()
            Text(
                text = item.text,
                color = Color.White.copy(alpha = opacity.coerceIn(0.3f, 1.0f)),
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                style = TextStyle(shadow = Shadow(color = Color.Black.copy(alpha = 0.85f), blurRadius = 4f)),
                modifier = Modifier.padding(top = (28.dp) * item.track).offset { IntOffset(xOffset, 0) },
            )
        }
    }
}
