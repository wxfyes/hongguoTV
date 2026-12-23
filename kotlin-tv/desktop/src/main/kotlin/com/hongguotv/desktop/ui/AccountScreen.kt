// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.desktop.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material.icons.rounded.AccountCircle
import androidx.compose.material.icons.rounded.Logout
import androidx.compose.material.icons.rounded.QrCode2
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SystemUpdateAlt
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hongguotv.core.PlaybackDeviceSession
import com.hongguotv.core.PlaybackRouteTag
import com.hongguotv.desktop.DesktopBuildConfig
import com.hongguotv.desktop.DesktopViewModel
import java.awt.Desktop
import java.net.URI

private enum class AccountSubTab(val label: String) {
    LOCAL_HISTORY("本机观看历史"),
    LOCAL_FAVORITES("本机收藏"),
    CLOUD_HISTORY("云端历史"),
    CLOUD_FAVORITES("云端收藏"),
    CLOUD_RESERVATIONS("云端预约"),
    SETTINGS("设置与更新"),
}

@Composable
fun AccountScreen(vm: DesktopViewModel) {
    var subTab by remember { mutableStateOf(AccountSubTab.LOCAL_HISTORY) }

    Column(Modifier.fillMaxSize()) {
        // 顶部账号状态横幅
        Row(
            modifier =
                Modifier.fillMaxWidth()
                    .background(CinemaColors.Sidebar)
                    .padding(horizontal = 24.dp, vertical = 18.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Rounded.AccountCircle,
                contentDescription = null,
                tint = if (vm.credentials != null) CinemaColors.Accent else CinemaColors.TextMuted,
                modifier = Modifier.size(44.dp),
            )
            Spacer(Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = vm.cloudProfile?.nickname?.ifBlank { "红果用户" } ?: "未登录红果账号",
                    color = CinemaColors.TextPrimary,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                )
                Spacer(Modifier.height(3.dp))
                Text(
                    text =
                        if (vm.credentials != null) "已开启云端收藏、历史续播与预约同步"
                        else "扫码登录红果短剧账号后，可与手机/电视端云端同步观看历史与收藏",
                    color = CinemaColors.TextSecondary,
                    fontSize = 12.sp,
                )
            }
            if (vm.credentials != null) {
                OutlinedButton(
                    onClick = { vm.refreshCloudData() },
                    border = BorderStroke(1.dp, CinemaColors.Border),
                ) {
                    Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("同步云端", color = CinemaColors.TextPrimary)
                }
                Spacer(Modifier.width(10.dp))
                OutlinedButton(
                    onClick = { vm.logout() },
                    border = BorderStroke(1.dp, CinemaColors.Border),
                ) {
                    Icon(Icons.Rounded.Logout, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("退出登录", color = CinemaColors.TextSecondary)
                }
            } else {
                Button(
                    onClick = { vm.openLoginDialog() },
                    colors = ButtonDefaults.buttonColors(containerColor = CinemaColors.Accent),
                    shape = RoundedCornerShape(10.dp),
                ) {
                    Icon(Icons.Rounded.QrCode2, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("扫码 / 短信登录", fontWeight = FontWeight.SemiBold)
                }
            }
        }

        // 子标签栏
        Row(
            modifier =
                Modifier.fillMaxWidth()
                    .background(CinemaColors.Bg)
                    .padding(horizontal = 24.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            AccountSubTab.entries.forEach { tab ->
                SelectablePill(
                    text = tab.label,
                    selected = subTab == tab,
                    onClick = { subTab = tab },
                )
            }
        }
        HorizontalDivider(color = CinemaColors.Border.copy(alpha = 0.5f))

        when (subTab) {
            AccountSubTab.LOCAL_HISTORY -> {
                SeriesGrid(
                    items =
                        vm.localHistory.map { h ->
                            h.series.copy(
                                badge = "第 ${h.episodeIndex + 1} 集 · ${formatDuration(h.positionMs)}",
                            )
                        },
                    loader = vm.imageLoader,
                    isLoading = false,
                    error = null,
                    hasMore = false,
                    onRetry = {},
                    onSelect = { series ->
                        val h = vm.localHistory.firstOrNull { it.series.id == series.id }
                        if (h != null) vm.playFromHistory(h.series, h.episodeIndex, h.positionMs)
                        else vm.openDetail(series)
                    },
                    emptyText = "还没有本机观看历史，去推荐页挑一部短剧吧",
                )
            }

            AccountSubTab.LOCAL_FAVORITES -> {
                SeriesGrid(
                    items = vm.localFavorites,
                    loader = vm.imageLoader,
                    isLoading = false,
                    error = null,
                    hasMore = false,
                    onRetry = {},
                    onSelect = { vm.openDetail(it) },
                    emptyText = "还没有本机收藏的剧集",
                )
            }

            AccountSubTab.CLOUD_HISTORY -> {
                if (vm.credentials == null) {
                    NeedLoginPlaceholder { vm.openLoginDialog() }
                } else {
                    SeriesGrid(
                        items =
                            vm.cloudHistory.map { h ->
                                h.series.copy(
                                    badge = "第 ${h.episodeIndex + 1} 集 · ${formatDuration(h.position)}",
                                )
                            },
                        loader = vm.imageLoader,
                        isLoading = vm.cloudLoading,
                        error = vm.cloudError,
                        hasMore = false,
                        onRetry = { vm.refreshCloudData() },
                        onSelect = { series ->
                            val h = vm.cloudHistory.firstOrNull { it.series.id == series.id }
                            if (h != null) vm.playFromHistory(h.series, h.episodeIndex, h.position)
                            else vm.openDetail(series)
                        },
                        emptyText = "云端暂无观看历史",
                    )
                }
            }

            AccountSubTab.CLOUD_FAVORITES -> {
                if (vm.credentials == null) {
                    NeedLoginPlaceholder { vm.openLoginDialog() }
                } else {
                    SeriesGrid(
                        items = vm.cloudFavorites.map { it.series },
                        loader = vm.imageLoader,
                        isLoading = vm.cloudLoading,
                        error = vm.cloudError,
                        hasMore = false,
                        onRetry = { vm.refreshCloudData() },
                        onSelect = { vm.openDetail(it) },
                        emptyText = "云端暂无收藏",
                    )
                }
            }

            AccountSubTab.CLOUD_RESERVATIONS -> {
                if (vm.credentials == null) {
                    NeedLoginPlaceholder { vm.openLoginDialog() }
                } else {
                    val combined =
                        vm.cloudOnlineReservations.map {
                            it.series.copy(badge = "已上线 · ${it.publishText}".trimEnd(' ', '·'))
                        } +
                            vm.cloudUpcomingReservations.map {
                                it.series.copy(badge = "待上线 · ${it.publishText}".trimEnd(' ', '·'))
                            }
                    SeriesGrid(
                        items = combined,
                        loader = vm.imageLoader,
                        isLoading = vm.cloudLoading,
                        error = vm.cloudError,
                        hasMore = false,
                        onRetry = { vm.refreshCloudData() },
                        onSelect = { vm.openDetail(it) },
                        emptyText = "云端暂无预约剧集",
                    )
                }
            }

            AccountSubTab.SETTINGS -> {
                SettingsPanel(vm)
            }
        }
    }

    if (vm.showLoginDialog) {
        LoginDialog(vm)
    }
}

@Composable
private fun NeedLoginPlaceholder(onLogin: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text("登录后可查看红果云端收藏、历史与预约", color = CinemaColors.TextSecondary, fontSize = 14.sp)
        Spacer(Modifier.height(14.dp))
        Button(
            onClick = onLogin,
            colors = ButtonDefaults.buttonColors(containerColor = CinemaColors.Accent),
        ) { Text("立即登录红果账号") }
    }
}

@Composable
private fun SettingsPanel(vm: DesktopViewModel) {
    val s = vm.settings
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        SettingsCard(title = "播放与弹幕设置") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("默认最高清晰度", color = CinemaColors.TextPrimary, fontSize = 14.sp, modifier = Modifier.weight(1f))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(720, 1080, 2160).forEach { q ->
                        SelectablePill(
                            text = if (q == 2160) "最高" else "${q}P",
                            selected = s.maxQuality == q,
                            onClick = { vm.updateSettings(s.copy(maxQuality = q)) },
                        )
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("播放线路", color = CinemaColors.TextPrimary, fontSize = 14.sp, modifier = Modifier.weight(1f))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PlaybackRouteTag.entries.forEach { tag ->
                        val healthSuffix =
                            when (PlaybackDeviceSession.shared.routeHealthy(tag)) {
                                true -> " ✓"
                                false -> " ×"
                                null -> ""
                            }
                        SelectablePill(
                            text = tag.label + healthSuffix,
                            selected = s.playbackRoute == tag.name,
                            onClick = {
                                vm.updateSettings(s.copy(playbackRoute = tag.name))
                                vm.showToast("已切换播放线路：${tag.label}")
                            },
                        )
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("开启时间轴滚动弹幕", color = CinemaColors.TextPrimary, fontSize = 14.sp, modifier = Modifier.weight(1f))
                Switch(
                    checked = s.danmakuEnabled,
                    onCheckedChange = { vm.updateSettings(s.copy(danmakuEnabled = it)) },
                    colors = SwitchDefaults.colors(checkedTrackColor = CinemaColors.Accent),
                )
            }
            Spacer(Modifier.height(8.dp))
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("播完自动连播下一集", color = CinemaColors.TextPrimary, fontSize = 14.sp, modifier = Modifier.weight(1f))
                Switch(
                    checked = s.autoNextEpisode,
                    onCheckedChange = { vm.updateSettings(s.copy(autoNextEpisode = it)) },
                    colors = SwitchDefaults.colors(checkedTrackColor = CinemaColors.Accent),
                )
            }
            Spacer(Modifier.height(8.dp))
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("播完自动连播下一季 / 相似剧", color = CinemaColors.TextPrimary, fontSize = 14.sp, modifier = Modifier.weight(1f))
                Switch(
                    checked = s.autoNextSeries,
                    onCheckedChange = { vm.updateSettings(s.copy(autoNextSeries = it)) },
                    colors = SwitchDefaults.colors(checkedTrackColor = CinemaColors.Accent),
                )
            }
            Spacer(Modifier.height(12.dp))
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("启动默认页面", color = CinemaColors.TextPrimary, fontSize = 14.sp, modifier = Modifier.weight(1f))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("HOME" to "短剧", "VOD" to "影视", "LIVE" to "直播").forEach { (key, label) ->
                        SelectablePill(
                            text = label,
                            selected = s.startupTab == key,
                            onClick = {
                                vm.updateSettings(s.copy(startupTab = key))
                                vm.showToast("下次启动默认进入：$label")
                            },
                        )
                    }
                }
            }
        }

        SettingsCard(title = "桌面版更新与运行环境") {
            Text(
                text = "${DesktopBuildConfig.APP_NAME}  v${DesktopBuildConfig.VERSION}",
                color = CinemaColors.TextPrimary,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = "播放器解码引擎：${vm.player.runtimeSource}",
                color = if (vm.player.isAvailable) CinemaColors.Gold else CinemaColors.Accent,
                fontSize = 13.sp,
            )
            if (vm.player.runtimeError != null) {
                Spacer(Modifier.height(4.dp))
                Text(vm.player.runtimeError.orEmpty(), color = CinemaColors.Accent, fontSize = 12.sp)
            }
            Spacer(Modifier.height(10.dp))
            Text(
                text = vm.updateStatus,
                color = CinemaColors.TextSecondary,
                fontSize = 13.sp,
            )
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(
                    onClick = { vm.checkDesktopUpdate(silent = false) },
                    enabled = !vm.updateChecking,
                    border = BorderStroke(1.dp, CinemaColors.Border),
                ) {
                    Icon(Icons.Rounded.SystemUpdateAlt, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(if (vm.updateChecking) "检查中…" else "检查新版", color = CinemaColors.TextPrimary)
                }
                val rel = vm.updateInfo
                if (rel != null) {
                    Button(
                        onClick = { openInBrowser(rel.acceleratedAssetUrl ?: rel.assetUrl ?: rel.releaseUrl) },
                        colors = ButtonDefaults.buttonColors(containerColor = CinemaColors.Accent),
                    ) {
                        Text("国内高速下载 v${rel.version}")
                    }
                    OutlinedButton(
                        onClick = { openInBrowser(rel.assetUrl ?: rel.releaseUrl) },
                        border = BorderStroke(1.dp, CinemaColors.Border),
                    ) {
                        Text("GitHub 原链", color = CinemaColors.TextSecondary)
                    }
                }
            }
            Spacer(Modifier.height(14.dp))
            Text(
                text = "项目维护：https://github.com/${DesktopBuildConfig.REPOSITORY}（GPL-3.0，基于 N3urda/hongguoTV core 协议层）",
                color = CinemaColors.TextMuted,
                fontSize = 12.sp,
            )
        }
    }
}

@Composable
private fun SettingsCard(title: String, content: @Composable () -> Unit) {
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(CinemaColors.Surface)
                .border(1.dp, CinemaColors.Border, RoundedCornerShape(12.dp))
                .padding(20.dp),
    ) {
        Text(title, color = CinemaColors.TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(14.dp))
        content()
    }
}

@Composable
private fun LoginDialog(vm: DesktopViewModel) {
    var mode by remember { mutableIntStateOf(0) } // 0 = 扫码, 1 = 短信
    var phone by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = { vm.closeLoginDialog() },
        containerColor = CinemaColors.Surface,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("登录红果短剧账号", color = CinemaColors.TextPrimary, fontWeight = FontWeight.Bold)
                Spacer(Modifier.weight(1f))
                SelectablePill("扫码登录", selected = mode == 0) {
                    mode = 0
                    if (vm.qrImage == null) vm.startQrLogin()
                }
                SelectablePill("短信登录", selected = mode == 1) { mode = 1 }
            }
        },
        text = {
            Column(
                modifier = Modifier.width(380.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (mode == 0) {
                    Box(
                        modifier =
                            Modifier.size(210.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(Color.White)
                                .padding(12.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        val img = vm.qrImage
                        if (img != null) {
                            Image(bitmap = img, contentDescription = "红果登录二维码", modifier = Modifier.fillMaxSize())
                        } else {
                            CircularProgressIndicator(color = CinemaColors.Accent)
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    Text(vm.loginStatus, color = CinemaColors.TextSecondary, fontSize = 13.sp)
                    Spacer(Modifier.height(8.dp))
                    TextButton(onClick = { vm.startQrLogin() }) {
                        Text("刷新二维码", color = CinemaColors.Accent)
                    }
                } else {
                    OutlinedTextField(
                        value = phone,
                        onValueChange = { phone = it },
                        label = { Text("手机号") },
                        singleLine = true,
                        colors =
                            OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = CinemaColors.Accent,
                                unfocusedBorderColor = CinemaColors.Border,
                                focusedTextColor = CinemaColors.TextPrimary,
                                unfocusedTextColor = CinemaColors.TextPrimary,
                            ),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedTextField(
                            value = code,
                            onValueChange = { code = it },
                            label = { Text("验证码") },
                            singleLine = true,
                            colors =
                                OutlinedTextFieldDefaults.colors(
                                    focusedBorderColor = CinemaColors.Accent,
                                    unfocusedBorderColor = CinemaColors.Border,
                                    focusedTextColor = CinemaColors.TextPrimary,
                                    unfocusedTextColor = CinemaColors.TextPrimary,
                                ),
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedButton(
                            onClick = { vm.sendSmsCode(phone) },
                            enabled = !vm.loginBusy,
                            border = BorderStroke(1.dp, CinemaColors.Border),
                        ) { Text("发送验证码", color = CinemaColors.TextPrimary) }
                    }
                    Spacer(Modifier.height(12.dp))
                    if (vm.loginStatus.isNotBlank()) {
                        Text(vm.loginStatus, color = CinemaColors.TextSecondary, fontSize = 12.sp)
                        Spacer(Modifier.height(8.dp))
                    }
                    Button(
                        onClick = { vm.verifySmsCode(code) },
                        enabled = !vm.loginBusy && code.isNotBlank(),
                        colors = ButtonDefaults.buttonColors(containerColor = CinemaColors.Accent),
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("确认登录") }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { vm.closeLoginDialog() }) {
                Text("关闭", color = CinemaColors.TextSecondary)
            }
        },
    )
}

private fun openInBrowser(url: String) {
    runCatching {
        if (Desktop.isDesktopSupported()) Desktop.getDesktop().browse(URI(url))
    }
}
