// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.mobile.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.material.icons.rounded.CleaningServices
import androidx.compose.material.icons.rounded.Logout
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SystemUpdateAlt
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hongguotv.core.PlaybackDeviceSession
import com.hongguotv.core.PlaybackRouteTag
import com.hongguotv.mobile.BuildConfig
import com.hongguotv.mobile.MobileViewModel

private enum class MobileAccountTab(val label: String) {
    LOCAL_HISTORY("本机历史"),
    LOCAL_FAVS("本机收藏"),
    CLOUD_HISTORY("云端历史"),
    CLOUD_FAVS("云端收藏"),
    CLOUD_RESERVES("云端预约"),
    SETTINGS("设置更新"),
}

@Composable
fun MobileAccountScreen(vm: MobileViewModel) {
    var subTab by remember { mutableStateOf(MobileAccountTab.LOCAL_HISTORY) }

    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().background(MobileColors.Bar).padding(horizontal = 14.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Rounded.AccountCircle,
                contentDescription = null,
                tint = if (vm.credentials != null) MobileColors.Accent else MobileColors.TextMuted,
                modifier = Modifier.size(40.dp),
            )
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = vm.cloudProfile?.nickname?.ifBlank { "红果用户" } ?: "未登录红果账号",
                    color = MobileColors.TextPrimary,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = if (vm.credentials != null) "云端收藏、历史与预约已同步" else "登录后与电视/桌面端同步记录",
                    color = MobileColors.TextSecondary,
                    fontSize = 11.sp,
                )
            }
            if (vm.credentials != null) {
                IconButton(onClick = { vm.refreshCloudData() }) {
                    Icon(Icons.Rounded.Refresh, contentDescription = "同步", tint = MobileColors.TextPrimary)
                }
                IconButton(onClick = { vm.logout() }) {
                    Icon(Icons.Rounded.Logout, contentDescription = "退出", tint = MobileColors.TextSecondary)
                }
            } else {
                Button(
                    onClick = { vm.openLoginDialog() },
                    colors = ButtonDefaults.buttonColors(containerColor = MobileColors.Accent),
                    shape = RoundedCornerShape(10.dp),
                ) { Text("登录", fontSize = 13.sp) }
            }
        }

        Row(
            modifier =
                Modifier.fillMaxWidth()
                    .background(MobileColors.Bg)
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            MobileAccountTab.entries.forEach { tab ->
                MobilePill(tab.label, selected = subTab == tab) { subTab = tab }
            }
        }
        HorizontalDivider(color = MobileColors.Border.copy(alpha = 0.5f))

        when (subTab) {
            MobileAccountTab.LOCAL_HISTORY -> {
                MobileSeriesGrid(
                    items = vm.localHistory.map { it.series.copy(badge = "第${it.episodeIndex + 1}集 · ${formatDuration(it.positionMs)}") },
                    isLoading = false,
                    error = null,
                    hasMore = false,
                    onRetry = {},
                    onSelect = { s ->
                        val h = vm.localHistory.firstOrNull { it.series.id == s.id }
                        if (h != null) vm.playFromHistory(h.series, h.episodeIndex, h.positionMs) else vm.openDetail(s)
                    },
                    emptyText = "暂无本机观看历史",
                )
            }
            MobileAccountTab.LOCAL_FAVS -> {
                MobileSeriesGrid(
                    items = vm.localFavorites,
                    isLoading = false,
                    error = null,
                    hasMore = false,
                    onRetry = {},
                    onSelect = { vm.openDetail(it) },
                    emptyText = "暂无本机收藏",
                )
            }
            MobileAccountTab.CLOUD_HISTORY -> {
                if (vm.credentials == null) NeedMobileLogin { vm.openLoginDialog() }
                else MobileSeriesGrid(
                    items = vm.cloudHistory.map { it.series.copy(badge = "第${it.episodeIndex + 1}集 · ${formatDuration(it.position)}") },
                    isLoading = vm.cloudLoading,
                    error = vm.cloudError,
                    hasMore = false,
                    onRetry = { vm.refreshCloudData() },
                    onSelect = { s ->
                        val h = vm.cloudHistory.firstOrNull { it.series.id == s.id }
                        if (h != null) vm.playFromHistory(h.series, h.episodeIndex, h.position) else vm.openDetail(s)
                    },
                    emptyText = "云端暂无观看历史",
                )
            }
            MobileAccountTab.CLOUD_FAVS -> {
                if (vm.credentials == null) NeedMobileLogin { vm.openLoginDialog() }
                else MobileSeriesGrid(
                    items = vm.cloudFavorites.map { it.series },
                    isLoading = vm.cloudLoading,
                    error = vm.cloudError,
                    hasMore = false,
                    onRetry = { vm.refreshCloudData() },
                    onSelect = { vm.openDetail(it) },
                    emptyText = "云端暂无收藏",
                )
            }
            MobileAccountTab.CLOUD_RESERVES -> {
                if (vm.credentials == null) NeedMobileLogin { vm.openLoginDialog() }
                else {
                    val items =
                        vm.cloudOnlineReservations.map { it.series.copy(badge = "已上线") } +
                            vm.cloudUpcomingReservations.map { it.series.copy(badge = "待上线") }
                    MobileSeriesGrid(
                        items = items,
                        isLoading = vm.cloudLoading,
                        error = vm.cloudError,
                        hasMore = false,
                        onRetry = { vm.refreshCloudData() },
                        onSelect = { vm.openDetail(it) },
                        emptyText = "云端暂无预约",
                    )
                }
            }
            MobileAccountTab.SETTINGS -> MobileSettingsPanel(vm)
        }
    }

    if (vm.showLoginDialog) {
        MobileLoginDialog(vm)
    }
}

@Composable
private fun NeedMobileLogin(onLogin: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().padding(28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text("登录红果账号即可同步云端记录", color = MobileColors.TextSecondary, fontSize = 14.sp)
        Spacer(Modifier.height(12.dp))
        Button(onClick = onLogin, colors = ButtonDefaults.buttonColors(containerColor = MobileColors.Accent)) {
            Text("立即登录")
        }
    }
}

@Composable
private fun MobileSettingsPanel(vm: MobileViewModel) {
    val s = vm.settings
    LaunchedEffect(Unit) { vm.refreshCacheSize() }
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(MobileColors.Surface)
                    .border(1.dp, MobileColors.Border, RoundedCornerShape(12.dp))
                    .padding(16.dp),
        ) {
            Text("播放与弹幕", color = MobileColors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(12.dp))
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("默认最高画质", color = MobileColors.TextPrimary, fontSize = 13.sp, modifier = Modifier.weight(1f))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(720, 1080, 2160).forEach { q ->
                        MobilePill(if (q == 2160) "最高" else "${q}P", selected = s.maxQuality == q) {
                            vm.updateSettings(s.copy(maxQuality = q))
                        }
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            Text("播放线路", color = MobileColors.TextPrimary, fontSize = 13.sp)
            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                PlaybackRouteTag.entries.forEach { tag ->
                    val suffix =
                        when (PlaybackDeviceSession.shared.routeHealthy(tag)) {
                            true -> " ✓"
                            false -> " ×"
                            null -> ""
                        }
                    MobilePill(tag.label + suffix, selected = s.playbackRoute == tag.name) {
                        vm.updateSettings(s.copy(playbackRoute = tag.name))
                        vm.showToast("已切换线路：${tag.label}")
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            SettingToggle("开启滚动弹幕", s.danmakuEnabled) { vm.updateSettings(s.copy(danmakuEnabled = it)) }
            SettingToggle("播完自动连播下一集", s.autoNextEpisode) { vm.updateSettings(s.copy(autoNextEpisode = it)) }
            SettingToggle("播完自动连播下一季 / 相似剧", s.autoNextSeries) { vm.updateSettings(s.copy(autoNextSeries = it)) }
            SettingToggle("竖屏短剧默认铺满屏幕", s.fillPortraitScreen) { vm.updateSettings(s.copy(fillPortraitScreen = it)) }
            Spacer(Modifier.height(10.dp))
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("启动默认页", color = MobileColors.TextPrimary, fontSize = 13.sp, modifier = Modifier.weight(1f))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("HOME" to "短剧", "VOD" to "影视", "LIVE" to "直播").forEach { (key, label) ->
                        MobilePill(label, selected = s.startupTab == key) {
                            vm.updateSettings(s.copy(startupTab = key))
                            vm.showToast("下次启动默认进入：$label")
                        }
                    }
                }
            }
        }

        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(MobileColors.Surface)
                    .border(1.dp, MobileColors.Border, RoundedCornerShape(12.dp))
                    .padding(16.dp),
        ) {
            Text("存储与缓存清理", color = MobileColors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(6.dp))
            Text(
                text = "图片缓存上限 40 MB（内存上限 15%），清理不影响登录、收藏与观看历史。",
                color = MobileColors.TextMuted,
                fontSize = 11.sp,
            )
            Spacer(Modifier.height(12.dp))
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("当前缓存占用", color = MobileColors.TextSecondary, fontSize = 12.sp)
                    Text(vm.cacheSizeText, color = MobileColors.Gold, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                }
                OutlinedButton(
                    onClick = { vm.clearAppCache() },
                    enabled = !vm.cacheClearing,
                    border = BorderStroke(1.dp, MobileColors.Accent),
                ) {
                    Icon(
                        Icons.Rounded.CleaningServices,
                        contentDescription = null,
                        tint = MobileColors.Accent,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(if (vm.cacheClearing) "清理中…" else "一键清理缓存", color = MobileColors.Accent)
                }
            }
        }

        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(MobileColors.Surface)
                    .border(1.dp, MobileColors.Border, RoundedCornerShape(12.dp))
                    .padding(16.dp),
        ) {
            Text("关于与更新", color = MobileColors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(8.dp))
            Text("红果短剧 手机版 v${BuildConfig.VERSION_NAME}", color = MobileColors.TextPrimary, fontSize = 14.sp)
            Spacer(Modifier.height(4.dp))
            Text(vm.updateStatus, color = MobileColors.TextSecondary, fontSize = 12.sp)
            if (vm.updateDownloading) {
                Spacer(Modifier.height(8.dp))
                LinearProgressIndicator(
                    progress = { vm.updateProgress / 100f },
                    color = MobileColors.Accent,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(
                    onClick = { vm.checkMobileUpdate(silent = false) },
                    enabled = !vm.updateChecking && !vm.updateDownloading,
                    border = BorderStroke(1.dp, MobileColors.Border),
                ) {
                    Icon(Icons.Rounded.SystemUpdateAlt, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(if (vm.updateChecking) "检查中…" else "检查更新", color = MobileColors.TextPrimary)
                }
                if (vm.updateInfo != null) {
                    Button(
                        onClick = { vm.downloadAndInstallUpdate() },
                        enabled = !vm.updateDownloading,
                        colors = ButtonDefaults.buttonColors(containerColor = MobileColors.Accent),
                    ) { Text(if (vm.updateDownloading) "下载中 ${vm.updateProgress}%" else "下载安装 v${vm.updateInfo?.version}") }
                }
            }
        }
    }
}

@Composable
private fun SettingToggle(title: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, color = MobileColors.TextPrimary, fontSize = 13.sp, modifier = Modifier.weight(1f))
        Switch(
            checked = checked,
            onCheckedChange = onChange,
            colors = SwitchDefaults.colors(checkedTrackColor = MobileColors.Accent),
        )
    }
}

@Composable
private fun MobileLoginDialog(vm: MobileViewModel) {
    var mode by remember { mutableIntStateOf(1) } // 手机端默认短信登录更方便，也可切扫码
    var phone by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = { vm.closeLoginDialog() },
        containerColor = MobileColors.Surface,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("登录红果", color = MobileColors.TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.weight(1f))
                MobilePill("短信", selected = mode == 1) { mode = 1 }
                MobilePill("扫码", selected = mode == 0) {
                    mode = 0
                    if (vm.qrBitmap == null) vm.startQrLogin()
                }
            }
        },
        text = {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                if (mode == 0) {
                    Box(
                        modifier = Modifier.size(180.dp).clip(RoundedCornerShape(10.dp)).background(Color.White).padding(10.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        val bmp = vm.qrBitmap
                        if (bmp != null) Image(bitmap = bmp.asImageBitmap(), contentDescription = "二维码", modifier = Modifier.fillMaxSize())
                        else CircularProgressIndicator(color = MobileColors.Accent)
                    }
                    Spacer(Modifier.height(10.dp))
                    Text(vm.loginStatus, color = MobileColors.TextSecondary, fontSize = 12.sp)
                    TextButton(onClick = { vm.startQrLogin() }) { Text("刷新二维码", color = MobileColors.Accent) }
                } else {
                    OutlinedTextField(
                        value = phone,
                        onValueChange = { phone = it },
                        label = { Text("手机号") },
                        singleLine = true,
                        colors =
                            OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = MobileColors.Accent,
                                unfocusedBorderColor = MobileColors.Border,
                                focusedTextColor = MobileColors.TextPrimary,
                                unfocusedTextColor = MobileColors.TextPrimary,
                            ),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedTextField(
                            value = code,
                            onValueChange = { code = it },
                            label = { Text("验证码") },
                            singleLine = true,
                            colors =
                                OutlinedTextFieldDefaults.colors(
                                    focusedBorderColor = MobileColors.Accent,
                                    unfocusedBorderColor = MobileColors.Border,
                                    focusedTextColor = MobileColors.TextPrimary,
                                    unfocusedTextColor = MobileColors.TextPrimary,
                                ),
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedButton(
                            onClick = { vm.sendSmsCode(phone) },
                            enabled = !vm.loginBusy,
                            border = BorderStroke(1.dp, MobileColors.Border),
                        ) { Text("发送", color = MobileColors.TextPrimary, fontSize = 12.sp) }
                    }
                    if (vm.loginStatus.isNotBlank()) {
                        Spacer(Modifier.height(8.dp))
                        Text(vm.loginStatus, color = MobileColors.TextSecondary, fontSize = 12.sp)
                    }
                    Spacer(Modifier.height(10.dp))
                    Button(
                        onClick = { vm.verifySmsCode(code) },
                        enabled = !vm.loginBusy && code.isNotBlank(),
                        colors = ButtonDefaults.buttonColors(containerColor = MobileColors.Accent),
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("确认登录") }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { vm.closeLoginDialog() }) { Text("关闭", color = MobileColors.TextSecondary) }
        },
    )
}
