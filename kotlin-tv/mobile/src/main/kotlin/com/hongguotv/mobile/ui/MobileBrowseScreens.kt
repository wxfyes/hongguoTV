// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.mobile.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Clear
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hongguotv.core.ContentType
import com.hongguotv.core.RankBoard
import com.hongguotv.mobile.MobileViewModel

@Composable
fun MobileDiscoverScreen(vm: MobileViewModel) {
    var expanded by remember { mutableStateOf(true) }
    val groups = if (expanded) vm.discoverGroups else vm.discoverGroups.take(2)
    val activeFilterCount = vm.discoverSelection.values.size

    Column(Modifier.fillMaxSize()) {
        Row(
            modifier =
                Modifier.fillMaxWidth()
                    .background(MobileColors.Bar)
                    .padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "分类找剧",
                color = MobileColors.TextPrimary,
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.width(8.dp))
            if (activeFilterCount > 0) {
                TextButton(onClick = { vm.resetDiscoverFilters() }) {
                    Text("重置($activeFilterCount)", color = MobileColors.Gold, fontSize = 12.sp)
                }
            }
            Spacer(Modifier.weight(1f))
            if (vm.discoverGroups.size > 2) {
                Row(
                    modifier =
                        Modifier.clip(RoundedCornerShape(14.dp))
                            .clickable { expanded = !expanded }
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = if (expanded) "收起筛选" else "全部 ${vm.discoverGroups.size} 维筛选",
                        color = MobileColors.Accent,
                        fontSize = 12.sp,
                    )
                    Icon(
                        imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                        contentDescription = null,
                        tint = MobileColors.Accent,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }

        if (groups.isNotEmpty()) {
            Column(
                modifier =
                    Modifier.fillMaxWidth()
                        .background(MobileColors.Bar)
                        .padding(start = 14.dp, end = 14.dp, bottom = 10.dp),
                verticalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                groups.forEach { group ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = group.label,
                            color = MobileColors.TextMuted,
                            fontSize = 11.sp,
                            modifier = Modifier.width(34.dp),
                        )
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            val selectedId = vm.discoverSelection.values[group.type].orEmpty()
                            MobilePill(
                                text = "全部",
                                selected = selectedId.isEmpty(),
                                onClick = { vm.chooseDiscoverFilter(group.type, "") },
                            )
                            group.options.take(40).forEach { opt ->
                                MobilePill(
                                    text = opt.label,
                                    selected = selectedId == opt.id,
                                    onClick = { vm.chooseDiscoverFilter(group.type, opt.id) },
                                )
                            }
                        }
                    }
                }
            }
        }

        HorizontalDivider(color = MobileColors.Border.copy(alpha = 0.5f))
        MobileSeriesGrid(
            items = vm.discoverItems,
            isLoading = vm.discoverLoading,
            error = vm.discoverError,
            hasMore = vm.discoverNext != null,
            onLoadMore = { vm.loadDiscover(reset = false) },
            onRetry = { vm.loadDiscover(reset = vm.discoverItems.isEmpty()) },
            onSelect = { vm.openDetail(it) },
        )
    }
}

@Composable
fun MobileRankScreen(vm: MobileViewModel) {
    val snapshot = vm.rankSnapshots[vm.rankBoard]
    val items = snapshot?.filtered(vm.rankTopic).orEmpty()
    val topics = snapshot?.topics.orEmpty()

    Column(Modifier.fillMaxSize()) {
        Row(
            modifier =
                Modifier.fillMaxWidth()
                    .background(MobileColors.Bar)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                RankBoard.entries.forEach { board ->
                    MobilePill(
                        text = board.label,
                        selected = vm.rankBoard == board,
                        onClick = { vm.selectRankBoard(board) },
                    )
                }
            }
            IconButton(onClick = { vm.loadRank(vm.rankBoard, force = true) }, modifier = Modifier.size(34.dp)) {
                Icon(Icons.Rounded.Refresh, contentDescription = "刷新", tint = MobileColors.TextSecondary, modifier = Modifier.size(20.dp))
            }
        }

        if (topics.isNotEmpty()) {
            Row(
                modifier =
                    Modifier.fillMaxWidth()
                        .background(MobileColors.Bar)
                        .horizontalScroll(rememberScrollState())
                        .padding(start = 14.dp, end = 14.dp, bottom = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                MobilePill("全部题材", selected = vm.rankTopic.isEmpty()) { vm.rankTopic = "" }
                topics.take(24).forEach { topic ->
                    MobilePill(topic, selected = vm.rankTopic == topic) { vm.rankTopic = topic }
                }
            }
        }

        HorizontalDivider(color = MobileColors.Border.copy(alpha = 0.5f))
        MobileSeriesGrid(
            items = items,
            isLoading = vm.rankLoading,
            error = vm.rankError,
            hasMore = false,
            showRank = vm.rankTopic.isEmpty(),
            onRetry = { vm.loadRank(vm.rankBoard, force = true) },
            onSelect = { vm.openDetail(it) },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MobileSearchScreen(vm: MobileViewModel) {
    Column(Modifier.fillMaxSize()) {
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .background(MobileColors.Bar)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MobilePill("搜短剧", selected = !vm.searchScopeVod) {
                    vm.searchScopeVod = false
                    if (vm.searchQuery.isNotBlank()) vm.executeSearch(reset = true)
                }
                MobilePill("搜影视", selected = vm.searchScopeVod) {
                    vm.searchScopeVod = true
                    if (vm.searchQuery.isNotBlank()) vm.executeSearch(reset = true)
                }
                Spacer(Modifier.weight(1f))
                TextButton(onClick = { vm.executeSearch(reset = true) }) {
                    Text("搜索", color = MobileColors.Accent, fontWeight = FontWeight.Bold)
                }
            }
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = vm.searchQuery,
                    onValueChange = { vm.onSearchQueryChange(it) },
                    placeholder = {
                        Text(
                            if (vm.searchScopeVod) "搜电影 / 电视剧 / 动漫（支持首字母如 DPCQ）…" else "搜短剧 / 漫剧 / 长剧…",
                            color = MobileColors.TextMuted,
                            fontSize = 13.sp,
                        )
                    },
                    singleLine = true,
                    leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null, tint = MobileColors.TextSecondary) },
                    trailingIcon = {
                        if (vm.searchQuery.isNotEmpty()) {
                            IconButton(onClick = {
                                vm.onSearchQueryChange("")
                                vm.hasSearched = false
                                vm.searchItems = emptyList()
                            }) {
                                Icon(Icons.Rounded.Clear, contentDescription = "清空", tint = MobileColors.TextSecondary)
                            }
                        }
                    },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { vm.executeSearch() }),
                    colors =
                        OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = MobileColors.Accent,
                            unfocusedBorderColor = MobileColors.Border,
                            focusedTextColor = MobileColors.TextPrimary,
                            unfocusedTextColor = MobileColors.TextPrimary,
                            cursorColor = MobileColors.Accent,
                        ),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.weight(1f),
                )
            }
            if (!vm.searchScopeVod) {
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    ContentType.entries.forEach { type ->
                        MobilePill(
                            text = type.label,
                            selected = !vm.searchLongDrama && vm.searchType == type,
                            onClick = {
                                vm.searchLongDrama = false
                                vm.searchType = type
                                if (vm.searchQuery.isNotBlank()) vm.executeSearch(reset = true)
                            },
                        )
                    }
                    MobilePill(
                        text = "长剧",
                        selected = vm.searchLongDrama,
                        onClick = {
                            vm.searchLongDrama = true
                            if (vm.searchQuery.isNotBlank()) vm.executeSearch(reset = true)
                        },
                    )
                }
            }

            if (vm.searchSuggestions.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    vm.searchSuggestions.take(10).forEach { hint ->
                        Text(
                            text = hint,
                            color = MobileColors.TextPrimary,
                            fontSize = 12.sp,
                            modifier =
                                Modifier.clip(RoundedCornerShape(6.dp))
                                    .background(MobileColors.Elevated)
                                    .clickable { vm.executeSearch(hint, reset = true) }
                                    .padding(horizontal = 10.dp, vertical = 5.dp),
                        )
                    }
                }
            }
        }

        HorizontalDivider(color = MobileColors.Border.copy(alpha = 0.5f))
        if (!vm.hasSearched) {
            Column(Modifier.fillMaxSize().padding(16.dp)) {
                if (vm.searchHistory.isNotEmpty()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("最近搜索", color = MobileColors.TextSecondary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.weight(1f))
                        TextButton(onClick = { vm.clearSearchHistory() }) {
                            Icon(Icons.Rounded.DeleteOutline, contentDescription = null, tint = MobileColors.TextMuted, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("清空", color = MobileColors.TextMuted, fontSize = 12.sp)
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        vm.searchHistory.forEach { kw ->
                            MobilePill(kw, selected = false) { vm.executeSearch(kw, reset = true) }
                        }
                    }
                } else if (vm.searchScopeVod) {
            if (vm.vodSearchLoading) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator(color = MobileColors.Accent)
                        Spacer(Modifier.height(8.dp))
                        Text("正在聚合搜索全网影视站…", color = MobileColors.TextSecondary, fontSize = 12.sp)
                    }
                }
            } else if (vm.vodSearchError != null) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(vm.vodSearchError ?: "搜索失败", color = MobileColors.TextSecondary, fontSize = 13.sp)
                }
            } else if (vm.vodSearchItems.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("未找到「${vm.searchQuery}」相关影视", color = MobileColors.TextMuted, fontSize = 13.sp)
                }
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(3),
                    contentPadding = PaddingValues(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    items(vm.vodSearchItems, key = { "${it.siteKey}_${it.id}" }) { item ->
                        VodPosterCard(
                            title = item.title,
                            cover = item.cover,
                            badge = item.remarks,
                            subtitle = item.siteName,
                            onClick = { vm.openVodFromSearch(item) },
                        )
                    }
                }
            }
        } else {
                    Text("输入剧名或关键词开始搜索。", color = MobileColors.TextMuted, fontSize = 13.sp)
                }
            }
        } else if (vm.searchScopeVod) {
            if (vm.vodSearchLoading) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator(color = MobileColors.Accent)
                        Spacer(Modifier.height(8.dp))
                        Text("正在聚合搜索全网影视站…", color = MobileColors.TextSecondary, fontSize = 12.sp)
                    }
                }
            } else if (vm.vodSearchError != null) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(vm.vodSearchError ?: "搜索失败", color = MobileColors.TextSecondary, fontSize = 13.sp)
                }
            } else if (vm.vodSearchItems.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("未找到「${vm.searchQuery}」相关影视", color = MobileColors.TextMuted, fontSize = 13.sp)
                }
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(3),
                    contentPadding = PaddingValues(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    items(vm.vodSearchItems, key = { "${it.siteKey}_${it.id}" }) { item ->
                        VodPosterCard(
                            title = item.title,
                            cover = item.cover,
                            badge = item.remarks,
                            subtitle = item.siteName,
                            onClick = { vm.openVodFromSearch(item) },
                        )
                    }
                }
            }
        } else {
            MobileSeriesGrid(
                items = vm.searchItems,
                isLoading = vm.searchLoading,
                error = vm.searchError,
                hasMore = vm.searchHasMore,
                onLoadMore = { vm.executeSearch(reset = false) },
                onRetry = { vm.executeSearch(reset = vm.searchItems.isEmpty()) },
                onSelect = { vm.openDetail(it) },
                emptyText = "未找到「${vm.searchQuery}」相关剧集",
            )
        }
    }
}
