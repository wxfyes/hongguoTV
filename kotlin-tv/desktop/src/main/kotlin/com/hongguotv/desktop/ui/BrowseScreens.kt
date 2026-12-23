// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.desktop.ui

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
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Clear
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hongguotv.core.ContentType
import com.hongguotv.core.RankBoard
import com.hongguotv.desktop.DesktopViewModel

@Composable
fun HomeScreen(vm: DesktopViewModel) {
    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "精选推荐",
                color = CinemaColors.TextPrimary,
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.width(20.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ContentType.entries.forEach { type ->
                    SelectablePill(
                        text = type.label,
                        selected = vm.homeType == type,
                        onClick = { vm.switchHomeType(type) },
                    )
                }
                SelectablePill(
                    text = "AI 剧专区",
                    selected = false,
                    onClick = { vm.openDiscoverAiGenre() },
                )
                SelectablePill(
                    text = "长剧专区",
                    selected = false,
                    onClick = { vm.openDiscoverLongDramaGenre() },
                )
            }
            Spacer(Modifier.weight(1f))
            SelectablePill(
                text = "切回沉浸刷剧",
                selected = true,
                onClick = { vm.toggleHomeFeedMode(true) },
            )
            Spacer(Modifier.width(8.dp))
            IconButton(onClick = { vm.loadHome(reset = true) }) {
                Icon(Icons.Rounded.Refresh, contentDescription = "刷新", tint = CinemaColors.TextSecondary)
            }
        }
        HorizontalDivider(color = CinemaColors.Border.copy(alpha = 0.5f))
        SeriesGrid(
            items = vm.homeItems,
            loader = vm.imageLoader,
            isLoading = vm.homeLoading,
            error = vm.homeError,
            hasMore = vm.homeHasMore,
            onLoadMore = { vm.loadHome(reset = false) },
            onRetry = { vm.loadHome(reset = vm.homeItems.isEmpty()) },
            onSelect = { vm.openDetail(it) },
        )
    }
}

@Composable
fun DiscoverScreen(vm: DesktopViewModel) {
    var expandAllFilters by remember { mutableStateOf(true) }
    val visibleGroups =
        if (expandAllFilters) vm.discoverGroups else vm.discoverGroups.take(3)

    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "分类片库",
                color = CinemaColors.TextPrimary,
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.width(14.dp))
            if (vm.discoverGroups.size > 3) {
                TextButton(onClick = { expandAllFilters = !expandAllFilters }) {
                    Text(
                        text = if (expandAllFilters) "收起筛选 (${vm.discoverGroups.size}维)" else "展开全部筛选 (${vm.discoverGroups.size}维)",
                        color = CinemaColors.Accent,
                        fontSize = 12.sp,
                    )
                }
            }
            Spacer(Modifier.weight(1f))
            IconButton(onClick = { vm.loadDiscover(reset = true) }) {
                Icon(Icons.Rounded.Refresh, contentDescription = "刷新", tint = CinemaColors.TextSecondary)
            }
        }

        if (visibleGroups.isNotEmpty()) {
            Column(
                modifier =
                    Modifier.fillMaxWidth()
                        .background(CinemaColors.Sidebar)
                        .padding(horizontal = 24.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                visibleGroups.forEach { group ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = group.label,
                            color = CinemaColors.TextMuted,
                            fontSize = 12.sp,
                            modifier = Modifier.width(44.dp),
                        )
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            val selectedId = vm.discoverSelection.values[group.type].orEmpty()
                            SelectablePill(
                                text = "全部",
                                selected = selectedId.isEmpty(),
                                onClick = { vm.chooseDiscoverFilter(group.type, "") },
                            )
                            group.options.take(40).forEach { opt ->
                                SelectablePill(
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

        HorizontalDivider(color = CinemaColors.Border.copy(alpha = 0.5f))
        SeriesGrid(
            items = vm.discoverItems,
            loader = vm.imageLoader,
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
fun RankScreen(vm: DesktopViewModel) {
    val snapshot = vm.rankSnapshots[vm.rankBoard]
    val items = snapshot?.filtered(vm.rankTopic).orEmpty()
    val topics = snapshot?.topics.orEmpty()

    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "热门榜单",
                color = CinemaColors.TextPrimary,
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.width(20.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                RankBoard.entries.forEach { board ->
                    SelectablePill(
                        text = board.label,
                        selected = vm.rankBoard == board,
                        onClick = { vm.selectRankBoard(board) },
                    )
                }
            }
            Spacer(Modifier.weight(1f))
            if (snapshot?.ranking?.updatedText?.isNotBlank() == true) {
                Text(
                    text = snapshot.ranking.updatedText,
                    color = CinemaColors.TextMuted,
                    fontSize = 12.sp,
                )
                Spacer(Modifier.width(8.dp))
            }
            IconButton(onClick = { vm.loadRank(vm.rankBoard, force = true) }) {
                Icon(Icons.Rounded.Refresh, contentDescription = "刷新", tint = CinemaColors.TextSecondary)
            }
        }

        if (topics.isNotEmpty()) {
            Row(
                modifier =
                    Modifier.fillMaxWidth()
                        .background(CinemaColors.Sidebar)
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 24.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SelectablePill(
                    text = "全部题材",
                    selected = vm.rankTopic.isEmpty(),
                    onClick = { vm.rankTopic = "" },
                )
                topics.take(20).forEach { topic ->
                    SelectablePill(
                        text = topic,
                        selected = vm.rankTopic == topic,
                        onClick = { vm.rankTopic = topic },
                    )
                }
            }
        }

        HorizontalDivider(color = CinemaColors.Border.copy(alpha = 0.5f))
        SeriesGrid(
            items = items,
            loader = vm.imageLoader,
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
fun SearchScreen(vm: DesktopViewModel) {
    Column(Modifier.fillMaxSize()) {
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .background(CinemaColors.Sidebar)
                    .padding(horizontal = 24.dp, vertical = 16.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedTextField(
                    value = vm.searchQuery,
                    onValueChange = { vm.onSearchQueryChange(it) },
                    placeholder = {
                        Text(
                            if (vm.searchScopeVod) "搜索电影 / 电视剧 / 动漫（支持首字母如 DPCQ），回车聚合搜索…" else "输入剧名、演员或关键词，回车搜索…",
                            color = CinemaColors.TextMuted,
                        )
                    },
                    singleLine = true,
                    leadingIcon = {
                        Icon(Icons.Rounded.Search, contentDescription = null, tint = CinemaColors.TextSecondary)
                    },
                    trailingIcon = {
                        if (vm.searchQuery.isNotEmpty()) {
                            IconButton(onClick = {
                                vm.onSearchQueryChange("")
                                vm.hasSearched = false
                                vm.searchItems = emptyList()
                            }) {
                                Icon(Icons.Rounded.Clear, contentDescription = "清空", tint = CinemaColors.TextSecondary)
                            }
                        }
                    },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { vm.executeSearch() }),
                    colors =
                        OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = CinemaColors.Accent,
                            unfocusedBorderColor = CinemaColors.Border,
                            focusedTextColor = CinemaColors.TextPrimary,
                            unfocusedTextColor = CinemaColors.TextPrimary,
                            cursorColor = CinemaColors.Accent,
                        ),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.weight(1f),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    SelectablePill("搜短剧", selected = !vm.searchScopeVod) {
                        vm.searchScopeVod = false
                        if (vm.searchQuery.isNotBlank()) vm.executeSearch(reset = true)
                    }
                    SelectablePill("搜影视", selected = vm.searchScopeVod) {
                        vm.searchScopeVod = true
                        if (vm.searchQuery.isNotBlank()) vm.executeSearch(reset = true)
                    }
                    if (!vm.searchScopeVod) {
                        ContentType.entries.forEach { type ->
                            SelectablePill(
                                text = type.label,
                                selected = !vm.searchLongDrama && vm.searchType == type,
                                onClick = {
                                    vm.searchLongDrama = false
                                    vm.searchType = type
                                    if (vm.searchQuery.isNotBlank()) vm.executeSearch(reset = true)
                                },
                            )
                        }
                        SelectablePill(
                            text = "长剧",
                            selected = vm.searchLongDrama,
                            onClick = {
                                vm.searchLongDrama = true
                                if (vm.searchQuery.isNotBlank()) vm.executeSearch(reset = true)
                            },
                        )
                    }
                }
                Button(
                    onClick = { vm.executeSearch(reset = true) },
                    colors = ButtonDefaults.buttonColors(containerColor = CinemaColors.Accent),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.height(50.dp),
                ) {
                    Text("搜索", fontWeight = FontWeight.SemiBold)
                }
            }

            if (vm.searchSuggestions.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    vm.searchSuggestions.take(10).forEach { hint ->
                        Text(
                            text = hint,
                            color = CinemaColors.TextPrimary,
                            fontSize = 13.sp,
                            modifier =
                                Modifier.clip(RoundedCornerShape(8.dp))
                                    .background(CinemaColors.SurfaceElevated)
                                    .clickable { vm.executeSearch(hint, reset = true) }
                                    .padding(horizontal = 12.dp, vertical = 6.dp),
                        )
                    }
                }
            }
        }

        HorizontalDivider(color = CinemaColors.Border.copy(alpha = 0.5f))

        if (!vm.hasSearched) {
            Column(Modifier.fillMaxSize().padding(24.dp)) {
                if (vm.searchHistory.isNotEmpty()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "最近搜索",
                            color = CinemaColors.TextSecondary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Spacer(Modifier.weight(1f))
                        TextButton(onClick = { vm.clearSearchHistory() }) {
                            Icon(
                                Icons.Rounded.DeleteOutline,
                                contentDescription = null,
                                tint = CinemaColors.TextMuted,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(Modifier.width(4.dp))
                            Text("清空", color = CinemaColors.TextMuted, fontSize = 12.sp)
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        vm.searchHistory.forEach { kw ->
                            SelectablePill(
                                text = kw,
                                selected = false,
                                onClick = { vm.executeSearch(kw, reset = true) },
                            )
                        }
                    }
                } else if (vm.searchScopeVod) {
            if (vm.vodSearchLoading) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator(color = CinemaColors.Accent)
                        Spacer(Modifier.height(10.dp))
                        Text("正在并行聚合搜索全网影视资源站…", color = CinemaColors.TextSecondary, fontSize = 13.sp)
                    }
                }
            } else if (vm.vodSearchError != null) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(vm.vodSearchError ?: "搜索失败", color = CinemaColors.TextSecondary, fontSize = 14.sp)
                }
            } else if (vm.vodSearchItems.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("没有找到与「${vm.searchQuery}」相关的影视资源", color = CinemaColors.TextMuted, fontSize = 14.sp)
                }
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(minSize = 156.dp),
                    contentPadding = PaddingValues(20.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    items(vm.vodSearchItems, key = { "${it.siteKey}_${it.id}" }) { item ->
                        DesktopVodCard(
                            title = item.title,
                            cover = item.cover,
                            badge = item.remarks,
                            subtitle = item.siteName,
                            loader = vm.imageLoader,
                            onClick = { vm.openVodFromSearch(item) },
                        )
                    }
                }
            }
        } else {
                    Text(
                        "输入关键词即可搜索红果短剧 / 漫剧 / 长剧，支持自动联想词。",
                        color = CinemaColors.TextMuted,
                        fontSize = 14.sp,
                    )
                }
            }
        } else if (vm.searchScopeVod) {
            if (vm.vodSearchLoading) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator(color = CinemaColors.Accent)
                        Spacer(Modifier.height(10.dp))
                        Text("正在并行聚合搜索全网影视资源站…", color = CinemaColors.TextSecondary, fontSize = 13.sp)
                    }
                }
            } else if (vm.vodSearchError != null) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(vm.vodSearchError ?: "搜索失败", color = CinemaColors.TextSecondary, fontSize = 14.sp)
                }
            } else if (vm.vodSearchItems.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("没有找到与「${vm.searchQuery}」相关的影视资源", color = CinemaColors.TextMuted, fontSize = 14.sp)
                }
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(minSize = 156.dp),
                    contentPadding = PaddingValues(20.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    items(vm.vodSearchItems, key = { "${it.siteKey}_${it.id}" }) { item ->
                        DesktopVodCard(
                            title = item.title,
                            cover = item.cover,
                            badge = item.remarks,
                            subtitle = item.siteName,
                            loader = vm.imageLoader,
                            onClick = { vm.openVodFromSearch(item) },
                        )
                    }
                }
            }
        } else {
            SeriesGrid(
                items = vm.searchItems,
                loader = vm.imageLoader,
                isLoading = vm.searchLoading,
                error = vm.searchError,
                hasMore = vm.searchHasMore,
                onLoadMore = { vm.executeSearch(reset = false) },
                onRetry = { vm.executeSearch(reset = vm.searchItems.isEmpty()) },
                onSelect = { vm.openDetail(it) },
                emptyText = "没有找到与「${vm.searchQuery}」相关的剧集",
            )
        }
    }
}
