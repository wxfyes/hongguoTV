// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.desktop.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.window.WindowDraggableArea
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.OpenInFull
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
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
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.WindowScope
import com.hongguotv.desktop.DanmakuItem
import com.hongguotv.desktop.DesktopViewModel
import kotlin.math.roundToInt

/**
 * 纯净无黑边画面模式：
 * - 无系统标题栏、无左右黑边、满铺纯画面
 * - 鼠标移出画面时隐藏一切按钮与文字，只保留 100% 干净视频
 * - 鼠标移入时轻浮现置顶 / 恢复窗口 / 切集 / 进度条，按住画面任意拖动窗口
 */
@Composable
fun WindowScope.CleanPlayerViewport(
    vm: DesktopViewModel,
    onRequestClose: () -> Unit,
) {
    val player = vm.player
    val detail = vm.playingDetail
    var hovered by remember { mutableStateOf(false) }
    var dragging by remember { mutableStateOf(false) }
    var dragValue by remember { mutableFloatStateOf(0f) }
    var lastWheelAt by remember { mutableLongStateOf(0L) }

    val duration = player.durationMs.coerceAtLeast(1L)
    val showOverlay = hovered || !player.isPlaying || dragging

    WindowDraggableArea(modifier = Modifier.fillMaxSize()) {
        Box(
            modifier =
                Modifier.fillMaxSize()
                    .background(Color.Black)
                    .pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) {
                                val event = awaitPointerEvent()
                                when (event.type) {
                                    PointerEventType.Enter, PointerEventType.Move -> hovered = true
                                    PointerEventType.Exit -> hovered = false
                                    PointerEventType.Scroll -> {
                                        val deltaY = event.changes.firstOrNull()?.scrollDelta?.y ?: 0f
                                        val now = System.currentTimeMillis()
                                        if (now - lastWheelAt > 420L) {
                                            if (deltaY > 0.2f) {
                                                lastWheelAt = now
                                                if (vm.isPlayerVisible) vm.playNextEpisode() else vm.nextFeedSeries()
                                            } else if (deltaY < -0.2f) {
                                                lastWheelAt = now
                                                if (vm.isPlayerVisible) vm.playPreviousEpisode() else vm.previousFeedSeries()
                                            }
                                        }
                                    }
                                    else -> Unit
                                }
                            }
                        }
                    }
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) { player.togglePlayPause() },
        ) {
            // 1. 满铺零黑边视频画面
            val frame = player.frame
            if (frame != null) {
                Image(
                    bitmap = frame,
                    contentDescription = "纯净画面",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }

            // 2. 滚动弹幕（若用户开启）
            if (vm.settings.danmakuEnabled && vm.danmakuItems.isNotEmpty() && frame != null) {
                CleanDanmakuOverlay(
                    items = vm.danmakuItems,
                    positionMs = player.positionMs,
                    opacity = vm.settings.danmakuOpacity,
                    modifier = Modifier.fillMaxSize().padding(top = 42.dp, bottom = 72.dp),
                )
            }

            // 3. 缓冲加载指示（仅真正缓冲超过 450ms 时出现）
            if (vm.playerLoading || player.isBuffering) {
                CircularProgressIndicator(
                    color = CinemaColors.Accent,
                    modifier = Modifier.align(Alignment.Center).size(28.dp),
                    strokeWidth = 3.dp,
                )
            }

            // 4. 仅鼠标移入或暂停时浮现极简控制条，鼠标移开 100% 纯画面
            if (showOverlay) {
                // 顶部极简栏：标题 + 置顶 + 恢复大窗 + 关闭
                Row(
                    modifier =
                        Modifier.fillMaxWidth()
                            .align(Alignment.TopCenter)
                            .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.72f), Color.Transparent)))
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text =
                            buildString {
                                append(detail?.series?.title ?: vm.currentFeedSeries?.title ?: "")
                                if (detail != null && detail.episodes.isNotEmpty()) {
                                    append(" · 第${vm.playingEpisodeIndex + 1}集")
                                }
                            },
                        color = Color.White,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(6.dp))
                    CleanCircleButton(
                        active = vm.isAlwaysOnTop,
                        onClick = {
                            vm.isAlwaysOnTop = !vm.isAlwaysOnTop
                            vm.showToast(if (vm.isAlwaysOnTop) "已置顶窗口" else "已取消置顶")
                        },
                    ) {
                        Icon(
                            Icons.Rounded.PushPin,
                            contentDescription = "置顶窗口",
                            tint = if (vm.isAlwaysOnTop) CinemaColors.Accent else Color.White,
                            modifier = Modifier.size(15.dp),
                        )
                    }
                    Spacer(Modifier.width(6.dp))
                    CleanCircleButton(
                        onClick = { vm.exitCleanMode() },
                    ) {
                        Icon(
                            Icons.Rounded.OpenInFull,
                            contentDescription = "恢复正常窗口",
                            tint = Color.White,
                            modifier = Modifier.size(15.dp),
                        )
                    }
                    Spacer(Modifier.width(6.dp))
                    CleanCircleButton(
                        onClick = onRequestClose,
                    ) {
                        Icon(
                            Icons.Rounded.Close,
                            contentDescription = "关闭",
                            tint = Color.White,
                            modifier = Modifier.size(15.dp),
                        )
                    }
                }

                // 底部极简控制条
                Column(
                    modifier =
                        Modifier.fillMaxWidth()
                            .align(Alignment.BottomCenter)
                            .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.78f))))
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                ) {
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
                                inactiveTrackColor = Color.White.copy(alpha = 0.3f),
                            ),
                        modifier = Modifier.fillMaxWidth().height(18.dp),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CleanCircleButton(
                            onClick = { if (vm.isPlayerVisible) vm.playPreviousEpisode() else vm.previousFeedSeries() },
                        ) {
                            Icon(Icons.Rounded.SkipPrevious, contentDescription = "上一集", tint = Color.White, modifier = Modifier.size(16.dp))
                        }
                        Spacer(Modifier.width(6.dp))
                        CleanCircleButton(onClick = { player.togglePlayPause() }) {
                            Icon(
                                if (player.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                contentDescription = "播放/暂停",
                                tint = Color.White,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        Spacer(Modifier.width(6.dp))
                        CleanCircleButton(
                            onClick = { if (vm.isPlayerVisible) vm.playNextEpisode() else vm.nextFeedSeries() },
                        ) {
                            Icon(Icons.Rounded.SkipNext, contentDescription = "下一集", tint = Color.White, modifier = Modifier.size(16.dp))
                        }
                        Spacer(Modifier.weight(1f))
                        Text(
                            text = "${formatDuration(player.positionMs)} / ${formatDuration(player.durationMs)}",
                            color = Color.White.copy(alpha = 0.78f),
                            fontSize = 10.sp,
                        )
                    }
                }
            }

            // 轻提示 Toast
            val toast = vm.toastMessage
            if (toast != null) {
                Surface(
                    color = Color.Black.copy(alpha = 0.78f),
                    shape = RoundedCornerShape(14.dp),
                    modifier =
                        Modifier.align(Alignment.BottomCenter)
                            .padding(bottom = 52.dp)
                            .border(1.dp, Color.White.copy(alpha = 0.15f), RoundedCornerShape(14.dp)),
                ) {
                    Text(
                        text = toast,
                        color = Color.White,
                        fontSize = 11.sp,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun CleanCircleButton(
    active: Boolean = false,
    onClick: () -> Unit,
    content: @Composable () -> Unit,
) {
    Box(
        modifier =
            Modifier.size(28.dp)
                .clip(CircleShape)
                .background(if (active) CinemaColors.AccentSoft else Color.Black.copy(alpha = 0.45f))
                .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        content()
    }
}

@Composable
private fun CleanDanmakuOverlay(
    items: List<DanmakuItem>,
    positionMs: Long,
    opacity: Float,
    modifier: Modifier = Modifier,
) {
    val travelMs = 8000L
    val visible = items.filter { (positionMs - it.timeMs) in 0L..travelMs }.take(12)
    if (visible.isEmpty()) return

    BoxWithConstraints(modifier = modifier) {
        val widthPx = constraints.maxWidth.toFloat().coerceAtLeast(1f)
        visible.forEach { item ->
            val progress = (positionMs - item.timeMs).toFloat() / travelMs.toFloat()
            val xOffset = ((1.0f - progress * 1.35f) * widthPx).roundToInt()
            Text(
                text = item.text,
                color = Color.White.copy(alpha = opacity.coerceIn(0.3f, 1.0f)),
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                style = TextStyle(shadow = Shadow(color = Color.Black.copy(alpha = 0.85f), blurRadius = 4f)),
                modifier = Modifier.padding(top = (24.dp) * (item.track % 4)).offset { IntOffset(xOffset, 0) },
            )
        }
    }
}
