// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.desktop

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccountCircle
import androidx.compose.material.icons.rounded.Category
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Leaderboard
import androidx.compose.material.icons.rounded.LiveTv
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.hongguotv.desktop.ui.AccountScreen
import com.hongguotv.desktop.ui.CinemaColors
import com.hongguotv.desktop.ui.CleanPlayerViewport
import com.hongguotv.desktop.ui.DesktopLiveScreen
import com.hongguotv.desktop.ui.DesktopVodScreen
import com.hongguotv.desktop.ui.DetailScreen
import com.hongguotv.desktop.ui.DiscoverScreen
import com.hongguotv.desktop.ui.FeedScreen
import com.hongguotv.desktop.ui.HomeScreen
import com.hongguotv.desktop.ui.HongguoDesktopTheme
import com.hongguotv.desktop.ui.PlayerScreen
import com.hongguotv.desktop.ui.RankScreen
import com.hongguotv.desktop.ui.SearchScreen
import java.awt.Dimension
import org.jetbrains.skia.Image as SkiaImage

fun main() = application {
    val vm = remember { DesktopViewModel() }
    val windowState =
        rememberWindowState(
            size = DpSize(1280.dp, 820.dp),
            position = WindowPosition(Alignment.Center),
        )
    val cleanWindowState =
        rememberWindowState(
            size = DpSize(430.dp, 764.dp),
            position = WindowPosition(Alignment.Center),
        )
    var cleanUserAdjusted by remember { mutableStateOf(false) }
    val appIcon = remember { loadAppLogoPainter() }

    val handleExitApp: () -> Unit = {
        // 后台清理并立即退出，兜底确保不残留僵尸进程
        Thread(
            {
                runCatching { vm.close() }
                Thread.sleep(600)
                Runtime.getRuntime().halt(0)
            },
            "hongguo-app-close",
        ).apply { isDaemon = true }.start()
        exitApplication()
    }

    LaunchedEffect(vm.isFullscreen) {
        windowState.placement =
            if (vm.isFullscreen) WindowPlacement.Fullscreen else WindowPlacement.Floating
    }

    // 首次进入纯净无黑边模式时，按当前视频真实比例自动贴合窗口尺寸；用户手动缩放/移动后保留用户习惯
    LaunchedEffect(vm.isCleanMode, vm.player.videoWidth, vm.player.videoHeight) {
        if (vm.isCleanMode && !cleanUserAdjusted) {
            val vw = vm.player.videoWidth
            val vh = vm.player.videoHeight
            val ratio =
                if (vw > 0 && vh > 0) (vw.toFloat() / vh.toFloat()).coerceIn(0.42f, 2.2f)
                else 9f / 16f
            val targetH = if (ratio < 1f) 760f else 540f
            val targetW = (targetH * ratio).coerceIn(300f, 1180f)
            cleanWindowState.size = DpSize(targetW.dp, targetH.dp)
        }
    }

    DisposableEffect(Unit) {
        onDispose { vm.close() }
    }

    if (vm.isCleanMode) {
        Window(
            onCloseRequest = handleExitApp,
            state = cleanWindowState,
            title = DesktopBuildConfig.APP_NAME,
            icon = appIcon,
            undecorated = true,
            alwaysOnTop = vm.isAlwaysOnTop,
            onPreviewKeyEvent = { event ->
                if (event.type != KeyEventType.KeyDown) return@Window false
                when (event.key) {
                    Key.Spacebar -> {
                        vm.player.togglePlayPause()
                        true
                    }
                    Key.Escape, Key.C -> {
                        vm.exitCleanMode()
                        true
                    }
                    Key.DirectionRight -> {
                        vm.player.seekRelative(5000L)
                        true
                    }
                    Key.DirectionLeft -> {
                        vm.player.seekRelative(-5000L)
                        true
                    }
                    Key.DirectionDown, Key.N -> {
                        when (vm.playbackOwner) {
                            DesktopPlaybackOwner.VOD -> vm.vodController.playNextEpisode(false)
                            DesktopPlaybackOwner.LIVE -> vm.liveController.switchNextChannel(1)
                            DesktopPlaybackOwner.DRAMA -> if (vm.isPlayerVisible) vm.playNextEpisode() else vm.nextFeedSeries()
                        }
                        true
                    }
                    Key.DirectionUp, Key.P -> {
                        when (vm.playbackOwner) {
                            DesktopPlaybackOwner.VOD -> vm.vodController.playPreviousEpisode()
                            DesktopPlaybackOwner.LIVE -> vm.liveController.switchNextChannel(-1)
                            DesktopPlaybackOwner.DRAMA -> if (vm.isPlayerVisible) vm.playPreviousEpisode() else vm.previousFeedSeries()
                        }
                        true
                    }
                    Key.D -> {
                        val next = !vm.settings.danmakuEnabled
                        vm.updateSettings(vm.settings.copy(danmakuEnabled = next))
                        vm.showToast(if (next) "已开启弹幕" else "已关闭弹幕")
                        true
                    }
                    else -> false
                }
            },
        ) {
            window.minimumSize = Dimension(220, 300)
            HongguoDesktopTheme {
                CleanPlayerViewport(
                    vm = vm,
                    onRequestClose = handleExitApp,
                    onWindowUserAdjusted = { cleanUserAdjusted = true },
                )
            }
        }
    } else {
        Window(
            onCloseRequest = handleExitApp,
            state = windowState,
            title = DesktopBuildConfig.APP_NAME,
            icon = appIcon,
            onPreviewKeyEvent = { event ->
                if (event.type != KeyEventType.KeyDown) return@Window false
                if (vm.isFeedActive) {
                    return@Window when (event.key) {
                        Key.Spacebar -> {
                            vm.player.togglePlayPause()
                            true
                        }
                        Key.DirectionDown, Key.N -> {
                            vm.nextFeedSeries()
                            true
                        }
                        Key.DirectionUp, Key.P -> {
                            vm.previousFeedSeries()
                            true
                        }
                        Key.Enter -> {
                            vm.enterFullDramaFromFeed(0, keepCurrentIfFirst = true)
                            true
                        }
                        Key.C -> {
                            vm.enterCleanMode()
                            true
                        }
                        Key.D -> {
                            val next = !vm.settings.danmakuEnabled
                            vm.updateSettings(vm.settings.copy(danmakuEnabled = next))
                            vm.showToast(if (next) "已开启弹幕" else "已关闭弹幕")
                            true
                        }
                        else -> false
                    }
                }
                val vodPlaying = vm.currentTab == NavTab.VOD && vm.vodController.activeItem != null
                val livePlaying = vm.currentTab == NavTab.LIVE
                if (!vm.isPlayerVisible && !vodPlaying && !livePlaying) return@Window false
                when (event.key) {
                    Key.Spacebar -> {
                        vm.player.togglePlayPause()
                        true
                    }
                    Key.DirectionRight -> {
                        if (!livePlaying) vm.player.seekRelative(5000L)
                        true
                    }
                    Key.DirectionLeft -> {
                        if (!livePlaying) vm.player.seekRelative(-5000L)
                        true
                    }
                    Key.DirectionUp -> {
                        if (livePlaying) {
                            vm.liveController.switchNextChannel(-1)
                        } else {
                            val next = (vm.player.volume + 10).coerceAtMost(150)
                            vm.player.setVolumeLevel(next)
                            vm.updateSettings(vm.settings.copy(volume = next))
                            vm.showToast("音量 $next%")
                        }
                        true
                    }
                    Key.DirectionDown -> {
                        if (livePlaying) {
                            vm.liveController.switchNextChannel(1)
                        } else {
                            val next = (vm.player.volume - 10).coerceAtLeast(0)
                            vm.player.setVolumeLevel(next)
                            vm.updateSettings(vm.settings.copy(volume = next))
                            vm.showToast("音量 $next%")
                        }
                        true
                    }
                    Key.C -> {
                        vm.enterCleanMode()
                        true
                    }
                    Key.F -> {
                        vm.isFullscreen = !vm.isFullscreen
                        true
                    }
                    Key.Escape -> {
                        when {
                            vm.isFullscreen -> vm.isFullscreen = false
                            vodPlaying -> vm.vodController.closeVod()
                            vm.isPlayerVisible -> vm.closePlayer()
                        }
                        true
                    }
                    Key.D -> {
                        if (vm.isPlayerVisible) {
                            val next = !vm.settings.danmakuEnabled
                            vm.updateSettings(vm.settings.copy(danmakuEnabled = next))
                            vm.showToast(if (next) "已开启弹幕" else "已关闭弹幕")
                        }
                        true
                    }
                    Key.N -> {
                        when {
                            vodPlaying -> vm.vodController.playNextEpisode(false)
                            livePlaying -> vm.liveController.switchNextChannel(1)
                            else -> vm.playNextEpisode()
                        }
                        true
                    }
                    Key.P -> {
                        when {
                            vodPlaying -> vm.vodController.playPreviousEpisode()
                            livePlaying -> vm.liveController.switchNextChannel(-1)
                            else -> vm.playPreviousEpisode()
                        }
                        true
                    }
                    else -> false
                }
            },
        ) {
            window.minimumSize = Dimension(960, 640)
            HongguoDesktopTheme {
                DesktopAppShell(vm, appIcon)
            }
        }
    }
}

@Composable
private fun DesktopAppShell(vm: DesktopViewModel, appIcon: BitmapPainter?) {
    Box(modifier = Modifier.fillMaxSize().background(CinemaColors.Bg)) {
        if (vm.isPlayerVisible) {
            PlayerScreen(vm)
        } else {
            val hideSidebar = vm.isFullscreen && (vm.currentTab == NavTab.LIVE || (vm.currentTab == NavTab.VOD && vm.vodController.activeItem != null))
            Row(modifier = Modifier.fillMaxSize()) {
                if (!hideSidebar) SidebarNav(vm, appIcon)
                Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                    val detail = vm.activeDetail
                    if (detail != null) {
                        DetailScreen(detail, vm)
                    } else {
                        when (vm.currentTab) {
                            NavTab.HOME -> if (vm.homeFeedMode) FeedScreen(vm) else HomeScreen(vm)
                            NavTab.DISCOVER -> DiscoverScreen(vm)
                            NavTab.RANK -> RankScreen(vm)
                            NavTab.VOD -> DesktopVodScreen(vm)
                            NavTab.LIVE -> DesktopLiveScreen(vm)
                            NavTab.SEARCH -> SearchScreen(vm)
                            NavTab.ACCOUNT -> AccountScreen(vm)
                        }
                    }
                }
            }
        }

        // 全局轻提示 Toast
        val toast = vm.toastMessage
        if (toast != null) {
            Surface(
                color = CinemaColors.SurfaceElevated.copy(alpha = 0.95f),
                shape = RoundedCornerShape(20.dp),
                shadowElevation = 8.dp,
                modifier =
                    Modifier.align(Alignment.BottomCenter)
                        .padding(bottom = 28.dp)
                        .border(1.dp, CinemaColors.Border, RoundedCornerShape(20.dp)),
            ) {
                Text(
                    text = toast,
                    color = CinemaColors.TextPrimary,
                    fontSize = 13.sp,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp),
                )
            }
        }
    }
}

@Composable
private fun SidebarNav(vm: DesktopViewModel, appIcon: BitmapPainter?) {
    Column(
        modifier =
            Modifier.width(188.dp)
                .fillMaxHeight()
                .background(CinemaColors.Sidebar)
                .padding(horizontal = 14.dp, vertical = 20.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 6.dp),
        ) {
            if (appIcon != null) {
                Image(
                    painter = appIcon,
                    contentDescription = "Logo",
                    modifier = Modifier.size(34.dp).clip(RoundedCornerShape(8.dp)),
                )
                Spacer(Modifier.width(10.dp))
            }
            Column {
                Text(
                    text = "红果 TV",
                    color = CinemaColors.TextPrimary,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = "桌面版 v${DesktopBuildConfig.VERSION}",
                    color = CinemaColors.TextMuted,
                    fontSize = 11.sp,
                )
            }
        }

        Spacer(Modifier.height(28.dp))

        val navIcons: Map<NavTab, ImageVector> =
            mapOf(
                NavTab.HOME to Icons.Rounded.Home,
                NavTab.DISCOVER to Icons.Rounded.Category,
                NavTab.RANK to Icons.Rounded.Leaderboard,
                NavTab.VOD to Icons.Rounded.Movie,
                NavTab.LIVE to Icons.Rounded.LiveTv,
                NavTab.SEARCH to Icons.Rounded.Search,
                NavTab.ACCOUNT to Icons.Rounded.AccountCircle,
            )

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            NavTab.entries.forEach { tab ->
                val selected = vm.currentTab == tab && vm.activeDetail == null
                Row(
                    modifier =
                        Modifier.fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (selected) CinemaColors.AccentSoft else Color.Transparent)
                            .clickable { vm.selectTab(tab) }
                            .padding(horizontal = 12.dp, vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = navIcons[tab] ?: Icons.Rounded.Home,
                        contentDescription = tab.label,
                        tint = if (selected) CinemaColors.Accent else CinemaColors.TextSecondary,
                        modifier = Modifier.size(20.dp),
                    )
                    Spacer(Modifier.width(12.dp))
                    Text(
                        text = tab.label,
                        color = if (selected) CinemaColors.Accent else CinemaColors.TextPrimary,
                        fontSize = 14.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    )
                }
            }
        }

        Spacer(Modifier.weight(1f))

        if (vm.updateInfo != null) {
            Surface(
                color = CinemaColors.AccentSoft,
                shape = RoundedCornerShape(10.dp),
                modifier =
                    Modifier.fillMaxWidth()
                        .clickable { vm.selectTab(NavTab.ACCOUNT) },
            ) {
                Text(
                    text = "发现新版 v${vm.updateInfo?.version}",
                    color = CinemaColors.Accent,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                )
            }
            Spacer(Modifier.height(10.dp))
        }

        Text(
            text = vm.cloudProfile?.nickname?.let { "已登录：$it" } ?: "未登录 · 点击「我的」扫码",
            color = CinemaColors.TextMuted,
            fontSize = 11.sp,
            modifier = Modifier.padding(horizontal = 6.dp),
        )
    }
}

private fun loadAppLogoPainter(): BitmapPainter? =
    runCatching {
        val stream = DesktopBuildConfig::class.java.getResourceAsStream("/logo.png") ?: return null
        val bytes = stream.use { it.readBytes() }
        BitmapPainter(SkiaImage.makeFromEncoded(bytes).toComposeImageBitmap())
    }.getOrNull()
