// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.desktop.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BrokenImage
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hongguotv.core.Series
import com.hongguotv.desktop.ImageLoader
import kotlinx.coroutines.flow.distinctUntilChanged

@Composable
fun NetworkPoster(
    url: String,
    loader: ImageLoader,
    modifier: Modifier = Modifier,
    contentDescription: String? = null,
) {
    var bitmap by remember(url) { mutableStateOf<ImageBitmap?>(loader.cached(url)) }
    LaunchedEffect(url) {
        if (bitmap == null && url.isNotBlank()) {
            bitmap = loader.load(url)
        }
    }
    Box(
        modifier = modifier.background(CinemaColors.SurfaceElevated),
        contentAlignment = Alignment.Center,
    ) {
        val img = bitmap
        if (img != null) {
            Image(
                bitmap = img,
                contentDescription = contentDescription,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Icon(
                imageVector = Icons.Rounded.BrokenImage,
                contentDescription = null,
                tint = CinemaColors.TextMuted.copy(alpha = 0.45f),
                modifier = Modifier.size(32.dp),
            )
        }
    }
}

@Composable
fun SeriesCard(
    series: Series,
    loader: ImageLoader,
    rankIndex: Int? = null,
    subtext: String? = null,
    onClick: () -> Unit,
) {
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(CinemaColors.Surface)
                .border(1.dp, CinemaColors.Border.copy(alpha = 0.6f), RoundedCornerShape(10.dp))
                .clickable(onClick = onClick)
                .padding(bottom = 10.dp),
    ) {
        Box(
            modifier =
                Modifier.fillMaxWidth()
                    .aspectRatio(0.72f)
                    .clip(RoundedCornerShape(topStart = 10.dp, topEnd = 10.dp)),
        ) {
            NetworkPoster(
                url = series.cover,
                loader = loader,
                contentDescription = series.title,
                modifier = Modifier.fillMaxSize(),
            )
            Box(
                modifier =
                    Modifier.fillMaxWidth()
                        .height(56.dp)
                        .align(Alignment.BottomCenter)
                        .background(
                            Brush.verticalGradient(
                                listOf(Color.Transparent, Color.Black.copy(alpha = 0.78f))
                            )
                        )
            )
            if (rankIndex != null) {
                val badgeBg =
                    when (rankIndex) {
                        1 -> Color(0xFFE53935)
                        2 -> Color(0xFFFB8C00)
                        3 -> Color(0xFFFDD835)
                        else -> Color.Black.copy(alpha = 0.68f)
                    }
                val badgeFg = if (rankIndex == 3) Color.Black else Color.White
                Box(
                    modifier =
                        Modifier.align(Alignment.TopStart)
                            .padding(8.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .background(badgeBg)
                            .padding(horizontal = 7.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = "#$rankIndex",
                        color = badgeFg,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
            if (series.badge.isNotBlank()) {
                Box(
                    modifier =
                        Modifier.align(Alignment.BottomEnd)
                            .padding(8.dp)
                            .clip(RoundedCornerShape(5.dp))
                            .background(Color.Black.copy(alpha = 0.72f))
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = series.badge,
                        color = Color.White,
                        fontSize = 11.sp,
                    )
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = series.title,
            color = CinemaColors.TextPrimary,
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 10.dp),
        )
        val caption = subtext ?: series.tags.ifBlank { series.description }
        if (caption.isNotBlank()) {
            Spacer(Modifier.height(3.dp))
            Text(
                text = caption,
                color = CinemaColors.TextSecondary,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 10.dp),
            )
        }
    }
}

@Composable
fun SeriesGrid(
    items: List<Series>,
    loader: ImageLoader,
    isLoading: Boolean,
    error: String?,
    hasMore: Boolean,
    showRank: Boolean = false,
    onLoadMore: (() -> Unit)? = null,
    onRetry: () -> Unit,
    onSelect: (Series) -> Unit,
    emptyText: String = "暂无内容",
) {
    if (items.isEmpty() && isLoading) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(color = CinemaColors.Accent)
        }
        return
    }
    if (items.isEmpty() && error != null) {
        ErrorState(error, onRetry)
        return
    }
    if (items.isEmpty()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(emptyText, color = CinemaColors.TextSecondary, fontSize = 15.sp)
        }
        return
    }

    val gridState = rememberLazyGridState()
    val latestOnLoadMore by rememberUpdatedState(onLoadMore)
    var lastAutoLoadKey by remember { mutableStateOf("") }
    val currentListKey = "${items.firstOrNull()?.id.orEmpty()}:${items.size}"

    // 滚动接近底部（剩余 <= 1 行）或大屏首屏不足满屏时自动无感加载下一页，带同状态防重保护
    LaunchedEffect(gridState, currentListKey, hasMore, isLoading, error) {
        if (!hasMore || isLoading || error != null || latestOnLoadMore == null) return@LaunchedEffect
        snapshotFlow {
            val info = gridState.layoutInfo
            val total = info.totalItemsCount
            val lastVisible = info.visibleItemsInfo.lastOrNull()?.index ?: -1
            total > 0 && lastVisible >= total - 9
        }.distinctUntilChanged().collect { nearBottom ->
            if (nearBottom && lastAutoLoadKey != currentListKey) {
                lastAutoLoadKey = currentListKey
                latestOnLoadMore?.invoke()
            }
        }
    }

    LazyVerticalGrid(
        state = gridState,
        columns = GridCells.Adaptive(minSize = 164.dp),
        contentPadding = PaddingValues(horizontal = 24.dp, vertical = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        itemsIndexed(items, key = { _, item -> item.id }) { idx, item ->
            SeriesCard(
                series = item,
                loader = loader,
                rankIndex = if (showRank) idx + 1 else null,
                onClick = { onSelect(item) },
            )
        }
        if (hasMore || isLoading || error != null) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    when {
                        isLoading -> {
                            CircularProgressIndicator(
                                color = CinemaColors.Accent,
                                modifier = Modifier.size(22.dp),
                                strokeWidth = 2.dp,
                            )
                            Spacer(Modifier.width(10.dp))
                            Text("正在加载更多…", color = CinemaColors.TextSecondary, fontSize = 13.sp)
                        }
                        error != null -> {
                            Text(error, color = CinemaColors.Accent, fontSize = 13.sp)
                            Spacer(Modifier.width(12.dp))
                            OutlinedButton(onClick = onRetry) { Text("重试") }
                        }
                        hasMore && onLoadMore != null -> {
                            OutlinedButton(
                                onClick = {
                                    lastAutoLoadKey = ""
                                    onLoadMore()
                                },
                                border = BorderStroke(1.dp, CinemaColors.Border),
                            ) {
                                Text("加载更多", color = CinemaColors.TextPrimary)
                            }
                        }
                    }
                }
            }
        } else if (items.size >= 12) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Box(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 14.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("— 已经到底啦 —", color = CinemaColors.TextMuted, fontSize = 12.sp)
                }
            }
        }
    }
}

@Composable
fun ErrorState(message: String, onRetry: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(message, color = CinemaColors.TextSecondary, fontSize = 14.sp)
        Spacer(Modifier.height(14.dp))
        Button(
            onClick = onRetry,
            colors = ButtonDefaults.buttonColors(containerColor = CinemaColors.Accent),
        ) {
            Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text("重新加载")
        }
    }
}

@Composable
fun SelectablePill(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = if (selected) CinemaColors.Accent else CinemaColors.SurfaceElevated,
        border =
            if (selected) null
            else BorderStroke(1.dp, CinemaColors.Border.copy(alpha = 0.7f)),
        modifier = Modifier.clickable(onClick = onClick),
    ) {
        Text(
            text = text,
            color = if (selected) Color.White else CinemaColors.TextSecondary,
            fontSize = 13.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
        )
    }
}

/**
 * 桌面端通用横向滚动：既支持触控板横向滑动，也支持普通鼠标滚轮直接上下滚实现丝滑左右滚动。
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun Modifier.desktopHorizontalScroll(state: ScrollState = rememberScrollState()): Modifier =
    this.horizontalScroll(state).onPointerEvent(PointerEventType.Scroll) { event ->
        val change = event.changes.firstOrNull() ?: return@onPointerEvent
        val delta = if (kotlin.math.abs(change.scrollDelta.y) >= kotlin.math.abs(change.scrollDelta.x)) {
            change.scrollDelta.y
        } else {
            change.scrollDelta.x
        }
        if (delta != 0f) {
            state.dispatchRawDelta(delta * 96f)
            change.consume()
        }
    }
