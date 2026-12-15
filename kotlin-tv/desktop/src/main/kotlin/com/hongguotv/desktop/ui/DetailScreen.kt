// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.desktop.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.BookmarkBorder
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hongguotv.core.Detail
import com.hongguotv.desktop.DesktopViewModel

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DetailScreen(detail: Detail, vm: DesktopViewModel) {
    val series = detail.series
    val fav = vm.isFavorite(series.id)
    val history = vm.localHistory.firstOrNull { it.series.id == series.id }
    var selectedGroup by remember(series.id) { mutableIntStateOf(0) }
    val groupSize = 20
    val totalEpisodes = detail.episodes.size
    val groupCount = if (totalEpisodes == 0) 0 else (totalEpisodes + groupSize - 1) / groupSize

    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { vm.closeDetail() }) {
                Icon(Icons.Rounded.ArrowBack, contentDescription = "返回", tint = CinemaColors.TextPrimary)
            }
            Spacer(Modifier.width(6.dp))
            Text(
                text = series.title,
                color = CinemaColors.TextPrimary,
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        HorizontalDivider(color = CinemaColors.Border.copy(alpha = 0.5f))

        Column(
            modifier =
                Modifier.fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(24.dp),
        ) {
            // 顶部剧集信息卡
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(24.dp),
            ) {
                NetworkPoster(
                    url = series.cover,
                    loader = vm.imageLoader,
                    contentDescription = series.title,
                    modifier =
                        Modifier.width(180.dp)
                            .height(252.dp)
                            .clip(RoundedCornerShape(12.dp)),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = series.title,
                        color = CinemaColors.TextPrimary,
                        fontSize = 26.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    Spacer(Modifier.height(8.dp))
                    val meta =
                        listOfNotNull(
                            if (totalEpisodes > 0) "全 $totalEpisodes 集" else series.badge.takeIf { it.isNotBlank() },
                            series.tags.takeIf { it.isNotBlank() },
                        ).joinToString("  ·  ")
                    if (meta.isNotBlank()) {
                        Text(meta, color = CinemaColors.Gold, fontSize = 13.sp)
                        Spacer(Modifier.height(10.dp))
                    }
                    Text(
                        text = series.description.ifBlank { "暂无简介" },
                        color = CinemaColors.TextSecondary,
                        fontSize = 14.sp,
                        lineHeight = 22.sp,
                        maxLines = 5,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(20.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Button(
                            onClick = {
                                if (history != null && totalEpisodes > 0) {
                                    vm.playSeries(detail, history.episodeIndex, history.positionMs)
                                } else {
                                    vm.playSeries(detail, 0, 0L)
                                }
                            },
                            enabled = totalEpisodes > 0,
                            colors = ButtonDefaults.buttonColors(containerColor = CinemaColors.Accent),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.height(44.dp),
                        ) {
                            Icon(Icons.Rounded.PlayArrow, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text =
                                    if (history != null) "续播第 ${history.episodeIndex + 1} 集"
                                    else "立即播放第 1 集",
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                        OutlinedButton(
                            onClick = { vm.toggleFavorite(series) },
                            border = BorderStroke(1.dp, if (fav) CinemaColors.Accent else CinemaColors.Border),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.height(44.dp),
                        ) {
                            Icon(
                                imageVector = if (fav) Icons.Rounded.Bookmark else Icons.Rounded.BookmarkBorder,
                                contentDescription = null,
                                tint = if (fav) CinemaColors.Accent else CinemaColors.TextPrimary,
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = if (fav) "已收藏" else "加入收藏",
                                color = if (fav) CinemaColors.Accent else CinemaColors.TextPrimary,
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(28.dp))

            // 选集区
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "选集列表",
                    color = CinemaColors.TextPrimary,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.width(12.dp))
                if (totalEpisodes > 0) {
                    Text("共 $totalEpisodes 集", color = CinemaColors.TextMuted, fontSize = 13.sp)
                }
            }
            Spacer(Modifier.height(12.dp))

            when {
                vm.detailLoading && totalEpisodes == 0 -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(
                            color = CinemaColors.Accent,
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.dp,
                        )
                        Spacer(Modifier.width(10.dp))
                        Text("正在加载分集目录…", color = CinemaColors.TextSecondary, fontSize = 13.sp)
                    }
                }
                vm.detailError != null && totalEpisodes == 0 -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(vm.detailError.orEmpty(), color = CinemaColors.Accent, fontSize = 13.sp)
                        Spacer(Modifier.width(12.dp))
                        OutlinedButton(onClick = { vm.openDetail(series) }) { Text("重试") }
                    }
                }
                totalEpisodes > 0 -> {
                    if (groupCount > 1) {
                        Row(
                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            for (g in 0 until groupCount) {
                                val start = g * groupSize + 1
                                val end = minOf((g + 1) * groupSize, totalEpisodes)
                                SelectablePill(
                                    text = "$start-$end",
                                    selected = selectedGroup == g,
                                    onClick = { selectedGroup = g },
                                )
                            }
                        }
                        Spacer(Modifier.height(12.dp))
                    }
                    val startIdx = selectedGroup.coerceIn(0, (groupCount - 1).coerceAtLeast(0)) * groupSize
                    val endIdx = minOf(startIdx + groupSize, totalEpisodes)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        for (idx in startIdx until endIdx) {
                            val isLastWatched = history?.episodeIndex == idx
                            Box(
                                modifier =
                                    Modifier.width(68.dp)
                                        .height(40.dp)
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(
                                            if (isLastWatched) CinemaColors.AccentSoft
                                            else CinemaColors.SurfaceElevated
                                        )
                                        .border(
                                            1.dp,
                                            if (isLastWatched) CinemaColors.Accent else CinemaColors.Border,
                                            RoundedCornerShape(8.dp),
                                        )
                                        .clickable { vm.playSeries(detail, idx, 0L) },
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = "${idx + 1}",
                                    color = if (isLastWatched) CinemaColors.Accent else CinemaColors.TextPrimary,
                                    fontSize = 14.sp,
                                    fontWeight = if (isLastWatched) FontWeight.Bold else FontWeight.Medium,
                                )
                            }
                        }
                    }
                }
            }

            // 相关季 / 同系列推荐
            if (vm.activeRelated.isNotEmpty()) {
                Spacer(Modifier.height(32.dp))
                Text(
                    text = "相关季与同系列作品",
                    color = CinemaColors.TextPrimary,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    vm.activeRelated.forEach { work ->
                        Column(
                            modifier =
                                Modifier.width(154.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(CinemaColors.Surface)
                                    .border(1.dp, CinemaColors.Border, RoundedCornerShape(10.dp))
                                    .clickable {
                                        if (work.upcoming) vm.reserveRelatedWork(work)
                                        else vm.openDetail(work.series)
                                    }
                                    .padding(bottom = 10.dp),
                        ) {
                            NetworkPoster(
                                url = work.series.cover,
                                loader = vm.imageLoader,
                                modifier =
                                    Modifier.fillMaxWidth()
                                        .height(210.dp)
                                        .clip(RoundedCornerShape(topStart = 10.dp, topEnd = 10.dp)),
                            )
                            Spacer(Modifier.height(8.dp))
                            Text(
                                text = work.series.title,
                                color = CinemaColors.TextPrimary,
                                fontSize = 13.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 8.dp),
                            )
                            Spacer(Modifier.height(4.dp))
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                if (work.upcoming) {
                                    Icon(
                                        Icons.Rounded.NotificationsActive,
                                        contentDescription = null,
                                        tint = CinemaColors.Gold,
                                        modifier = Modifier.size(13.dp),
                                    )
                                    Spacer(Modifier.width(4.dp))
                                }
                                Text(
                                    text = work.label,
                                    color = if (work.upcoming) CinemaColors.Gold else CinemaColors.TextSecondary,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
