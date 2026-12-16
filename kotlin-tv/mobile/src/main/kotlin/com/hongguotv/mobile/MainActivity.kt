// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.mobile

import android.content.pm.ActivityInfo
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccountCircle
import androidx.compose.material.icons.rounded.Category
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Leaderboard
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.hongguotv.mobile.ui.HongguoMobileTheme
import com.hongguotv.mobile.ui.MobileAccountScreen
import com.hongguotv.mobile.ui.MobileColors
import com.hongguotv.mobile.ui.MobileDetailScreen
import com.hongguotv.mobile.ui.MobileDiscoverScreen
import com.hongguotv.mobile.ui.MobileFeedScreen
import com.hongguotv.mobile.ui.MobilePlayerScreen
import com.hongguotv.mobile.ui.MobileRankScreen
import com.hongguotv.mobile.ui.MobileSearchScreen

class MainActivity : ComponentActivity() {
    private lateinit var vm: MobileViewModel

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        vm = MobileViewModel(applicationContext)

        setContent {
            LaunchedEffect(vm.isPlayerVisible, vm.isLandscapePlayer) {
                requestedOrientation =
                    if (vm.isPlayerVisible && vm.isLandscapePlayer)
                        ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                    else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                // 始终保持系统状态栏（电量/时间/通知）与底部导航键（返回/桌面/多任务）常驻可见，避免长辈退不出或漏接电话
                keepSystemBarsVisible()
            }

            BackHandler(enabled = vm.isPlayerVisible || vm.activeDetail != null) {
                when {
                    vm.isPlayerVisible && vm.isLandscapePlayer -> vm.isLandscapePlayer = false
                    vm.isPlayerVisible -> vm.closePlayer()
                    vm.activeDetail != null -> vm.closeDetail()
                }
            }

            HongguoMobileTheme {
                MobileAppRoot(vm)
            }
        }
    }

    private fun keepSystemBarsVisible() {
        WindowCompat.setDecorFitsSystemWindows(window, true)
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.show(WindowInsetsCompat.Type.systemBars())
        // 深色底栏配浅色白色图标，电量、时间和底部三大金刚按键高对比清晰可见
        controller.isAppearanceLightStatusBars = false
        controller.isAppearanceLightNavigationBars = false
    }

    override fun onPause() {
        super.onPause()
        if (::vm.isInitialized) {
            vm.exoPlayer.pause()
        }
    }

    override fun onDestroy() {
        if (::vm.isInitialized) vm.close()
        super.onDestroy()
    }
}

@Composable
private fun MobileAppRoot(vm: MobileViewModel) {
    val navIcons: Map<MobileTab, ImageVector> =
        mapOf(
            MobileTab.HOME to Icons.Rounded.Home,
            MobileTab.DISCOVER to Icons.Rounded.Category,
            MobileTab.RANK to Icons.Rounded.Leaderboard,
            MobileTab.SEARCH to Icons.Rounded.Search,
            MobileTab.ACCOUNT to Icons.Rounded.AccountCircle,
        )

    Box(modifier = Modifier.fillMaxSize().background(MobileColors.Bg).systemBarsPadding()) {
        if (vm.isPlayerVisible) {
            MobilePlayerScreen(vm)
        } else if (vm.activeDetail != null) {
            MobileDetailScreen(vm.activeDetail!!, vm)
        } else {
            Scaffold(
                containerColor = MobileColors.Bg,
                bottomBar = {
                    NavigationBar(containerColor = MobileColors.Bar) {
                        MobileTab.entries.forEach { tab ->
                            val selected = vm.currentTab == tab
                            NavigationBarItem(
                                selected = selected,
                                onClick = { vm.selectTab(tab) },
                                icon = {
                                    Icon(
                                        imageVector = navIcons[tab] ?: Icons.Rounded.Home,
                                        contentDescription = tab.label,
                                    )
                                },
                                label = { Text(tab.label, fontSize = 11.sp) },
                                colors =
                                    NavigationBarItemDefaults.colors(
                                        selectedIconColor = MobileColors.Accent,
                                        selectedTextColor = MobileColors.Accent,
                                        unselectedIconColor = MobileColors.TextSecondary,
                                        unselectedTextColor = MobileColors.TextSecondary,
                                        indicatorColor = MobileColors.AccentSoft,
                                    ),
                            )
                        }
                    }
                },
            ) { innerPadding ->
                Box(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
                    when (vm.currentTab) {
                        MobileTab.HOME -> MobileFeedScreen(vm)
                        MobileTab.DISCOVER -> MobileDiscoverScreen(vm)
                        MobileTab.RANK -> MobileRankScreen(vm)
                        MobileTab.SEARCH -> MobileSearchScreen(vm)
                        MobileTab.ACCOUNT -> MobileAccountScreen(vm)
                    }
                }
            }
        }

        val toast = vm.toastMessage
        if (toast != null) {
            Surface(
                color = MobileColors.Elevated.copy(alpha = 0.95f),
                shape = RoundedCornerShape(18.dp),
                shadowElevation = 6.dp,
                modifier =
                    Modifier.align(Alignment.BottomCenter)
                        .padding(bottom = if (vm.isPlayerVisible) 88.dp else 82.dp)
                        .border(1.dp, MobileColors.Border, RoundedCornerShape(18.dp)),
            ) {
                Text(
                    text = toast,
                    color = Color.White,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
        }
    }
}
