// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.mobile.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.hongguotv.core.Series
import kotlinx.coroutines.flow.distinctUntilChanged

@Composable
fun MobilePosterCard(
    series: Series,
    rankIndex: Int? = null,
    onClick: () -> Unit,
) {
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .background(MobileColors.Surface)
                .clickable(onClick = onClick)
                .padding(bottom = 8.dp),
    ) {
        Box(
            modifier =
                Modifier.fillMaxWidth()
                    .aspectRatio(0.72f)
                    .clip(RoundedCornerShape(topStart = 8.dp, topEnd = 8.dp))
                    .background(MobileColors.Elevated),
        ) {
            AsyncImage(
                model = series.cover,
                contentDescription = series.title,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
            Box(
                modifier =
                    Modifier.fillMaxWidth()
                        .height(42.dp)
                        .align(Alignment.BottomCenter)
                        .background(
                            Brush.verticalGradient(
                                listOf(Color.Transparent, Color.Black.copy(alpha = 0.78f))
                            )
                        )
            )
            if (rankIndex != null) {
                val bg =
                    when (rankIndex) {
                        1 -> Color(0xFFE53935)
                        2 -> Color(0xFFFB8C00)
                        3 -> Color(0xFFFDD835)
                        else -> Color.Black.copy(alpha = 0.65f)
                    }
                Box(
                    modifier =
                        Modifier.align(Alignment.TopStart)
                            .padding(5.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .background(bg)
                            .padding(horizontal = 5.dp, vertical = 1.dp),
                ) {
                    Text(
                        text = "#$rankIndex",
                        color = if (rankIndex == 3) Color.Black else Color.White,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
            if (series.badge.isNotBlank()) {
                Box(
                    modifier =
                        Modifier.align(Alignment.BottomEnd)
                            .padding(5.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .background(Color.Black.copy(alpha = 0.7f))
                            .padding(horizontal = 5.dp, vertical = 1.dp),
                ) {
                    Text(text = series.badge, color = Color.White, fontSize = 10.sp, maxLines = 1)
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = series.title,
            color = MobileColors.TextPrimary,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 6.dp),
        )
        val caption = series.tags.ifBlank { series.description }
        if (caption.isNotBlank()) {
            Spacer(Modifier.height(2.dp))
            Text(
                text = caption,
                color = MobileColors.TextMuted,
                fontSize = 10.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 6.dp),
            )
        }
    }
}

@Composable
fun MobileSeriesGrid(
    items: List<Series>,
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
            CircularProgressIndicator(color = MobileColors.Accent)
        }
        return
    }
    if (items.isEmpty() && error != null) {
        MobileErrorView(error, onRetry)
        return
    }
    if (items.isEmpty()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(emptyText, color = MobileColors.TextSecondary, fontSize = 14.sp)
        }
        return
    }

    val gridState = rememberLazyGridState()
    val latestOnLoadMore by rememberUpdatedState(onLoadMore)
    var lastAutoLoadKey by remember { mutableStateOf("") }
    val currentListKey = "${items.firstOrNull()?.id.orEmpty()}:${items.size}"

    // 滑动接近底部（剩余 <= 2 行）自动无感加载下一页，带同状态防重保护
    LaunchedEffect(gridState, currentListKey, hasMore, isLoading, error) {
        if (!hasMore || isLoading || error != null || latestOnLoadMore == null) return@LaunchedEffect
        snapshotFlow {
            val info = gridState.layoutInfo
            val total = info.totalItemsCount
            val lastVisible = info.visibleItemsInfo.lastOrNull()?.index ?: -1
            total > 0 && lastVisible >= total - 6
        }.distinctUntilChanged().collect { nearBottom ->
            if (nearBottom && lastAutoLoadKey != currentListKey) {
                lastAutoLoadKey = currentListKey
                latestOnLoadMore?.invoke()
            }
        }
    }

    LazyVerticalGrid(
        state = gridState,
        columns = GridCells.Fixed(3),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        itemsIndexed(items, key = { _, item -> item.id }) { idx, item ->
            MobilePosterCard(
                series = item,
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
                                color = MobileColors.Accent,
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.dp,
                            )
                            Spacer(Modifier.width(8.dp))
                            Text("正在加载更多…", color = MobileColors.TextSecondary, fontSize = 12.sp)
                        }
                        error != null -> {
                            Text(error, color = MobileColors.Accent, fontSize = 12.sp)
                            Spacer(Modifier.width(8.dp))
                            OutlinedButton(onClick = onRetry) { Text("重试") }
                        }
                        hasMore && onLoadMore != null -> {
                            OutlinedButton(
                                onClick = {
                                    lastAutoLoadKey = ""
                                    onLoadMore()
                                },
                                border = BorderStroke(1.dp, MobileColors.Border),
                            ) { Text("加载更多", color = MobileColors.TextPrimary, fontSize = 13.sp) }
                        }
                    }
                }
            }
        } else if (items.size >= 12) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Box(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("— 已经到底啦 —", color = MobileColors.TextMuted, fontSize = 11.sp)
                }
            }
        }
    }
}

@Composable
fun MobileErrorView(message: String, onRetry: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().padding(28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(message, color = MobileColors.TextSecondary, fontSize = 14.sp)
        Spacer(Modifier.height(12.dp))
        Button(
            onClick = onRetry,
            colors = ButtonDefaults.buttonColors(containerColor = MobileColors.Accent),
        ) {
            Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text("重新加载")
        }
    }
}

@Composable
fun MobilePill(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = if (selected) MobileColors.Accent else MobileColors.Elevated,
        border = if (selected) null else BorderStroke(1.dp, MobileColors.Border.copy(alpha = 0.6f)),
        modifier = Modifier.clickable(onClick = onClick),
    ) {
        Text(
            text = text,
            color = if (selected) Color.White else MobileColors.TextSecondary,
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
        )
    }
}
