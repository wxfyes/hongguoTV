// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.desktop.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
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
import com.hongguotv.desktop.DesktopPlaybackOwner
import com.hongguotv.desktop.DesktopViewModel
import java.awt.Cursor
import java.awt.MouseInfo
import java.awt.Point
import java.awt.Rectangle
import kotlin.math.roundToInt

private enum class ResizeEdge(val cursorType: Int) {
    LEFT(Cursor.W_RESIZE_CURSOR),
    RIGHT(Cursor.E_RESIZE_CURSOR),
    TOP(Cursor.N_RESIZE_CURSOR),
    BOTTOM(Cursor.S_RESIZE_CURSOR),
    TOP_LEFT(Cursor.NW_RESIZE_CURSOR),
    TOP_RIGHT(Cursor.NE_RESIZE_CURSOR),
    BOTTOM_LEFT(Cursor.SW_RESIZE_CURSOR),
    BOTTOM_RIGHT(Cursor.SE_RESIZE_CURSOR),
}

/**
 * 纯净无黑边画面模式：
 * - 无系统标题栏、无左右黑边、满铺纯画面
 * - 按住画面任意位置丝滑拖动移动窗口；单击画面暂停/继续（互不冲突）
 * - 四边与四角均支持鼠标拖拽自由调整大小（鼠标移至边缘自动切换缩放箭头，并记忆大小与位置）
 * - 鼠标移出画面时隐藏一切按钮与文字，只保留 100% 干净视频
 */
@Composable
fun WindowScope.CleanPlayerViewport(
    vm: DesktopViewModel,
    onRequestClose: () -> Unit,
    onWindowUserAdjusted: () -> Unit,
) {
    val player = vm.player
    val detail = vm.playingDetail
    var hovered by remember { mutableStateOf(false) }
    var draggingSlider by remember { mutableStateOf(false) }
    var dragValue by remember { mutableFloatStateOf(0f) }
    var lastWheelAt by remember { mutableLongStateOf(0L) }

    val duration = player.durationMs.coerceAtLeast(1L)
    val showOverlay = hovered || !player.isPlaying || draggingSlider

    val aspectRatio =
        if (player.videoWidth > 0 && player.videoHeight > 0)
            (player.videoWidth.toFloat() / player.videoHeight.toFloat()).coerceIn(0.42f, 2.2f)
        else 9f / 16f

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
                // 单击暂停/继续
                .pointerInput(Unit) {
                    detectTapGestures(
                        onTap = { player.togglePlayPause() },
                        onDoubleTap = { vm.exitCleanMode() },
                    )
                }
                // 按住画面任意位置拖拽移动窗口（使用屏幕绝对坐标，60fps 跟手零抖动）
                .pointerInput(Unit) {
                    var startMouse: Point? = null
                    var startWinLoc: Point? = null
                    detectDragGestures(
                        onDragStart = {
                            startMouse = MouseInfo.getPointerInfo()?.location
                            startWinLoc = window.location
                        },
                        onDragEnd = {
                            startMouse = null
                            startWinLoc = null
                        },
                        onDragCancel = {
                            startMouse = null
                            startWinLoc = null
                        },
                        onDrag = { change, _ ->
                            change.consume()
                            val curMouse = MouseInfo.getPointerInfo()?.location ?: return@detectDragGestures
                            val originMouse = startMouse ?: return@detectDragGestures
                            val originLoc = startWinLoc ?: return@detectDragGestures
                            val dx = curMouse.x - originMouse.x
                            val dy = curMouse.y - originMouse.y
                            window.setLocation(originLoc.x + dx, originLoc.y + dy)
                            onWindowUserAdjusted()
                        },
                    )
                },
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

        // 2.5 暂停时居中半透明播放图标
        if (frame != null && !player.isPlaying && !vm.playerLoading && !player.isBuffering && vm.playerError == null) {
            Box(
                modifier =
                    Modifier.align(Alignment.Center)
                        .size(60.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.46f))
                        .clickable { player.togglePlayPause() },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.PlayArrow,
                    contentDescription = "继续播放",
                    tint = Color.White.copy(alpha = 0.92f),
                    modifier = Modifier.size(38.dp),
                )
            }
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
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text =
                        when (vm.playbackOwner) {
                            DesktopPlaybackOwner.VOD -> vm.vodController.currentTitleLabel()
                            DesktopPlaybackOwner.LIVE -> vm.liveController.currentTitleLabel()
                            DesktopPlaybackOwner.DRAMA -> buildString {
                                append(detail?.series?.title ?: vm.currentFeedSeries?.title ?: "")
                                if (detail != null && detail.episodes.isNotEmpty()) {
                                    append(" · 第${vm.playingEpisodeIndex + 1}集")
                                }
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
                        .padding(start = 12.dp, end = 16.dp, top = 6.dp, bottom = 10.dp),
            ) {
                Slider(
                    value = if (draggingSlider) dragValue else (player.positionMs.toFloat() / duration.toFloat()).coerceIn(0f, 1f),
                    onValueChange = {
                        draggingSlider = true
                        dragValue = it
                    },
                    onValueChangeFinished = {
                        draggingSlider = false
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

        // 5. 四边 + 四角隐形缩放热区（支持自由拉大拉小，拖拽四角自动保持视频比例零黑边）
        val edgeThickness = 8.dp
        val cornerSize = 18.dp

        ResizeHandle(ResizeEdge.LEFT, aspectRatio, onWindowUserAdjusted, Modifier.align(Alignment.CenterStart).fillMaxHeight().width(edgeThickness))
        ResizeHandle(ResizeEdge.RIGHT, aspectRatio, onWindowUserAdjusted, Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(edgeThickness))
        ResizeHandle(ResizeEdge.TOP, aspectRatio, onWindowUserAdjusted, Modifier.align(Alignment.TopCenter).fillMaxWidth().height(edgeThickness))
        ResizeHandle(ResizeEdge.BOTTOM, aspectRatio, onWindowUserAdjusted, Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(edgeThickness))

        ResizeHandle(ResizeEdge.TOP_LEFT, aspectRatio, onWindowUserAdjusted, Modifier.align(Alignment.TopStart).size(cornerSize))
        ResizeHandle(ResizeEdge.TOP_RIGHT, aspectRatio, onWindowUserAdjusted, Modifier.align(Alignment.TopEnd).size(cornerSize))
        ResizeHandle(ResizeEdge.BOTTOM_LEFT, aspectRatio, onWindowUserAdjusted, Modifier.align(Alignment.BottomStart).size(cornerSize))
        ResizeHandle(ResizeEdge.BOTTOM_RIGHT, aspectRatio, onWindowUserAdjusted, Modifier.align(Alignment.BottomEnd).size(cornerSize))

        // 右下角微弱缩放角标提示（仅鼠标移入时可见）
        if (showOverlay) {
            Box(
                modifier =
                    Modifier.align(Alignment.BottomEnd)
                        .padding(3.dp)
                        .size(10.dp)
                        .border(1.5.dp, Color.White.copy(alpha = 0.55f), RoundedCornerShape(bottomEnd = 3.dp)),
            )
        }

        // 6. 轻提示 Toast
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

@Composable
private fun WindowScope.ResizeHandle(
    edge: ResizeEdge,
    aspectRatio: Float,
    onWindowUserAdjusted: () -> Unit,
    modifier: Modifier,
) {
    Box(
        modifier =
            modifier
                .pointerHoverIcon(PointerIcon(Cursor.getPredefinedCursor(edge.cursorType)))
                .pointerInput(edge, aspectRatio) {
                    var startMouse: Point? = null
                    var startBounds: Rectangle? = null
                    detectDragGestures(
                        onDragStart = {
                            startMouse = MouseInfo.getPointerInfo()?.location
                            startBounds = window.bounds
                        },
                        onDragEnd = {
                            startMouse = null
                            startBounds = null
                        },
                        onDragCancel = {
                            startMouse = null
                            startBounds = null
                        },
                        onDrag = { change, _ ->
                            change.consume()
                            val cur = MouseInfo.getPointerInfo()?.location ?: return@detectDragGestures
                            val origin = startMouse ?: return@detectDragGestures
                            val b = startBounds ?: return@detectDragGestures
                            val dx = cur.x - origin.x
                            val dy = cur.y - origin.y

                            val minW = 220
                            val minH = 300
                            val maxW = 1920
                            val maxH = 1400

                            var x = b.x
                            var y = b.y
                            var w = b.width
                            var h = b.height

                            when (edge) {
                                ResizeEdge.RIGHT -> {
                                    w = (b.width + dx).coerceIn(minW, maxW)
                                    h = (w / aspectRatio).roundToInt().coerceIn(minH, maxH)
                                }
                                ResizeEdge.LEFT -> {
                                    val newW = (b.width - dx).coerceIn(minW, maxW)
                                    x = b.x + (b.width - newW)
                                    w = newW
                                    h = (w / aspectRatio).roundToInt().coerceIn(minH, maxH)
                                }
                                ResizeEdge.BOTTOM -> {
                                    h = (b.height + dy).coerceIn(minH, maxH)
                                    w = (h * aspectRatio).roundToInt().coerceIn(minW, maxW)
                                }
                                ResizeEdge.TOP -> {
                                    val newH = (b.height - dy).coerceIn(minH, maxH)
                                    y = b.y + (b.height - newH)
                                    h = newH
                                    w = (h * aspectRatio).roundToInt().coerceIn(minW, maxW)
                                }
                                ResizeEdge.BOTTOM_RIGHT -> {
                                    h = (b.height + dy).coerceIn(minH, maxH)
                                    w = (h * aspectRatio).roundToInt().coerceIn(minW, maxW)
                                }
                                ResizeEdge.BOTTOM_LEFT -> {
                                    h = (b.height + dy).coerceIn(minH, maxH)
                                    val newW = (h * aspectRatio).roundToInt().coerceIn(minW, maxW)
                                    x = b.x + (b.width - newW)
                                    w = newW
                                }
                                ResizeEdge.TOP_RIGHT -> {
                                    val newH = (b.height - dy).coerceIn(minH, maxH)
                                    y = b.y + (b.height - newH)
                                    h = newH
                                    w = (h * aspectRatio).roundToInt().coerceIn(minW, maxW)
                                }
                                ResizeEdge.TOP_LEFT -> {
                                    val newH = (b.height - dy).coerceIn(minH, maxH)
                                    val newW = (newH * aspectRatio).roundToInt().coerceIn(minW, maxW)
                                    x = b.x + (b.width - newW)
                                    y = b.y + (b.height - newH)
                                    w = newW
                                    h = newH
                                }
                            }
                            window.setBounds(x, y, w, h)
                            onWindowUserAdjusted()
                        },
                    )
                },
    )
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
