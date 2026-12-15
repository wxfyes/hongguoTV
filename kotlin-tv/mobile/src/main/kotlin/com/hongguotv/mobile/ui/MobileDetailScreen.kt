// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.mobile.ui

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
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.hongguotv.core.Detail
import com.hongguotv.mobile.MobileViewModel

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MobileDetailScreen(detail: Detail, vm: MobileViewModel) {
    val series = detail.series
    val fav = vm.isFavorite(series.id)
    val history = vm.localHistory.firstOrNull { it.series.id == series.id }
    var selectedGroup by remember(series.id) { mutableIntStateOf(0) }
    val groupSize = 20
    val totalEpisodes = detail.episodes.size
    val groupCount = if (totalEpisodes == 0) 0 else (totalEpisodes + groupSize - 1) / groupSize

    Column(Modifier.fillMaxSize().background(MobileColors.Bg)) {
        Row(
            modifier = Modifier.fillMaxWidth().background(MobileColors.Bar).padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { vm.closeDetail() }) {
                Icon(Icons.Rounded.ArrowBack, contentDescription = "返回", tint = MobileColors.TextPrimary)
            }
            Text(
                text = series.title,
                color = MobileColors.TextPrimary,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
        HorizontalDivider(color = MobileColors.Border.copy(alpha = 0.5f))

        Column(
            modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        ) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                AsyncImage(
                    model = series.cover,
                    contentDescription = series.title,
                    contentScale = ContentScale.Crop,
                    modifier =
                        Modifier.width(114.dp)
                            .height(160.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(MobileColors.Elevated),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = series.title,
                        color = MobileColors.TextPrimary,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(6.dp))
                    val meta =
                        listOfNotNull(
                            if (totalEpisodes > 0) "全 $totalEpisodes 集" else series.badge.takeIf { it.isNotBlank() },
                            series.tags.takeIf { it.isNotBlank() },
                        ).joinToString(" · ")
                    if (meta.isNotBlank()) {
                        Text(meta, color = MobileColors.Gold, fontSize = 12.sp, maxLines = 2)
                        Spacer(Modifier.height(6.dp))
                    }
                    Text(
                        text = series.description.ifBlank { "暂无简介" },
                        color = MobileColors.TextSecondary,
                        fontSize = 12.sp,
                        lineHeight = 18.sp,
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Spacer(Modifier.height(16.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(
                    onClick = {
                        if (history != null && totalEpisodes > 0) {
                            vm.playSeries(detail, history.episodeIndex, history.positionMs)
                        } else {
                            vm.playSeries(detail, 0, 0L)
                        }
                    },
                    enabled = totalEpisodes > 0,
                    colors = ButtonDefaults.buttonColors(containerColor = MobileColors.Accent),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.weight(1f).height(44.dp),
                ) {
                    Icon(Icons.Rounded.PlayArrow, contentDescription = null)
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = if (history != null) "续播第 ${history.episodeIndex + 1} 集" else "播放第 1 集",
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                OutlinedButton(
                    onClick = { vm.toggleFavorite(series) },
                    border = BorderStroke(1.dp, if (fav) MobileColors.Accent else MobileColors.Border),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.height(44.dp),
                ) {
                    Icon(
                        imageVector = if (fav) Icons.Rounded.Bookmark else Icons.Rounded.BookmarkBorder,
                        contentDescription = null,
                        tint = if (fav) MobileColors.Accent else MobileColors.TextPrimary,
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(if (fav) "已藏" else "收藏", color = if (fav) MobileColors.Accent else MobileColors.TextPrimary)
                }
            }

            Spacer(Modifier.height(22.dp))
            Text("选集", color = MobileColors.TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(10.dp))

            when {
                vm.detailLoading && totalEpisodes == 0 -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(color = MobileColors.Accent, modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                        Text("正在加载分集…", color = MobileColors.TextSecondary, fontSize = 13.sp)
                    }
                }
                vm.detailError != null && totalEpisodes == 0 -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(vm.detailError.orEmpty(), color = MobileColors.Accent, fontSize = 13.sp)
                        Spacer(Modifier.width(8.dp))
                        OutlinedButton(onClick = { vm.openDetail(series) }) { Text("重试") }
                    }
                }
                totalEpisodes > 0 -> {
                    if (groupCount > 1) {
                        Row(
                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            for (g in 0 until groupCount) {
                                val start = g * groupSize + 1
                                val end = minOf((g + 1) * groupSize, totalEpisodes)
                                MobilePill("$start-$end", selected = selectedGroup == g) { selectedGroup = g }
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                    }
                    val startIdx = selectedGroup.coerceIn(0, (groupCount - 1).coerceAtLeast(0)) * groupSize
                    val endIdx = minOf(startIdx + groupSize, totalEpisodes)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        for (idx in startIdx until endIdx) {
                            val watched = history?.episodeIndex == idx
                            Box(
                                modifier =
                                    Modifier.width(58.dp)
                                        .height(38.dp)
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(if (watched) MobileColors.AccentSoft else MobileColors.Elevated)
                                        .border(
                                            1.dp,
                                            if (watched) MobileColors.Accent else MobileColors.Border,
                                            RoundedCornerShape(8.dp),
                                        )
                                        .clickable { vm.playSeries(detail, idx, 0L) },
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = "${idx + 1}",
                                    color = if (watched) MobileColors.Accent else MobileColors.TextPrimary,
                                    fontSize = 13.sp,
                                    fontWeight = if (watched) FontWeight.Bold else FontWeight.Medium,
                                )
                            }
                        }
                    }
                }
            }

            if (vm.activeRelated.isNotEmpty()) {
                Spacer(Modifier.height(24.dp))
                Text("相关季与同系列", color = MobileColors.TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    vm.activeRelated.forEach { work ->
                        Column(
                            modifier =
                                Modifier.width(114.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(MobileColors.Surface)
                                    .clickable {
                                        if (work.upcoming) vm.reserveRelatedWork(work)
                                        else vm.openDetail(work.series)
                                    }
                                    .padding(bottom = 8.dp),
                        ) {
                            AsyncImage(
                                model = work.series.cover,
                                contentDescription = work.series.title,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxWidth().height(152.dp).background(MobileColors.Elevated),
                            )
                            Spacer(Modifier.height(6.dp))
                            Text(
                                text = work.series.title,
                                color = MobileColors.TextPrimary,
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 6.dp),
                            )
                            Row(
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                if (work.upcoming) {
                                    Icon(Icons.Rounded.NotificationsActive, contentDescription = null, tint = MobileColors.Gold, modifier = Modifier.size(12.dp))
                                    Spacer(Modifier.width(3.dp))
                                }
                                Text(
                                    text = work.label,
                                    color = if (work.upcoming) MobileColors.Gold else MobileColors.TextSecondary,
                                    fontSize = 10.sp,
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
