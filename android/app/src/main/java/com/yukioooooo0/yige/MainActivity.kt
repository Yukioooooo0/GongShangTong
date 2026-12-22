package com.yukioooooo0.yige

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Home
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.yukioooooo0.yige.data.AppLog
import com.yukioooooo0.yige.data.AppState
import com.yukioooooo0.yige.data.SecureStore
import com.yukioooooo0.yige.screens.AccountSheet
import com.yukioooooo0.yige.screens.HomeScreen
import com.yukioooooo0.yige.screens.LeaveScreen
import com.yukioooooo0.yige.screens.LifeScreen
import com.yukioooooo0.yige.screens.LoginSheet
import com.yukioooooo0.yige.screens.TimetableScreen
import com.yukioooooo0.yige.ui.InfoAlert
import com.yukioooooo0.yige.ui.LocalTokens
import com.yukioooooo0.yige.ui.ThemeStore
import com.yukioooooo0.yige.ui.UpdateDialogs
import com.yukioooooo0.yige.ui.rememberUpdateController
import com.yukioooooo0.yige.ui.YigeTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLog.init(this)
        SecureStore.init(this)
        ThemeStore.init(this)
        enableEdgeToEdge()
        setContent {
            YigeTheme {
                RootView()
            }
        }
    }
}

private data class TabDef(val label: String, val icon: ImageVector)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RootView() {
    val context = LocalContext.current
    val state = remember { AppState(context.applicationContext) }
    var selectedTab by remember { mutableIntStateOf(0) }
    var showAccount by remember { mutableStateOf(false) }
    var showLogin by remember { mutableStateOf(false) }
    val t = LocalTokens.current

    // 启动与回前台自动刷新（过期静默重登，用户无感）。
    LaunchedEffect(Unit) {
        state.refresh()
        state.loadHotWater()
        state.refreshLeave()
    }
    // 启动静默检查更新（每天最多一次，失败完全静默，有新版才居中弹窗）。
    val updateController = rememberUpdateController()
    LaunchedEffect(Unit) {
        updateController.checkSilently()
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                state.refreshLeave()
                // 从官方完美校园充值页回来：自动刷新余额并提示最新余额。
                state.onAppResumed()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
    }

    val tabs = listOf(
        TabDef("首页", Icons.Filled.Home),
        TabDef("课表", Icons.Filled.CalendarMonth),
        TabDef("请假", Icons.Filled.Description),
        TabDef("生活", Icons.Filled.Bolt),
    )

    Box(
        Modifier
            .fillMaxSize()
            .background(t.background)
    ) {
        Box(Modifier.fillMaxSize().padding(bottom = 86.dp)) {
            when (selectedTab) {
                0 -> HomeScreen(
                    state = state,
                    onOpenAccount = { showAccount = true },
                    onLogin = { showLogin = true },
                )
                1 -> TimetableScreen()
                2 -> LeaveScreen(state = state)
                else -> LifeScreen(state = state, onLogin = { showLogin = true })
            }
        }

        // 底部悬浮 Tab 栏（对齐 iOS 玻璃 Tab 的形态，实底卡片）。
        Row(
            Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 10.dp)
                .fillMaxWidth()
                .clip(RoundedCornerShape(50))
                .background(t.card)
                .padding(6.dp)
        ) {
            tabs.forEachIndexed { index, tab ->
                val selected = index == selectedTab
                Column(
                    Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(50))
                        .background(
                            if (selected) t.primary.copy(alpha = 0.16f)
                            else androidx.compose.ui.graphics.Color.Transparent
                        )
                        .clickable { selectedTab = index }
                        .padding(vertical = 7.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(
                        tab.icon, contentDescription = tab.label,
                        tint = if (selected) t.primary else t.textTertiary,
                    )
                    Text(
                        tab.label, fontSize = 12.sp,
                        color = if (selected) t.primary else t.textTertiary,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                    )
                }
            }
        }
    }

    if (showAccount) {
        ModalBottomSheet(
            onDismissRequest = { showAccount = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = t.background,
        ) {
            AccountSheet(
                state = state,
                onDismiss = { showAccount = false },
                onLogin = { showLogin = true },
            )
        }
    }
    if (showLogin) {
        ModalBottomSheet(
            onDismissRequest = { showLogin = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = t.background,
        ) {
            LoginSheet(state = state, onDismiss = { showLogin = false })
        }
    }
    UpdateDialogs(updateController)
    // 充值返回后的余额提示（居中弹窗；与更新弹窗同时存在时本弹窗在上层，
    // 关掉后更新弹窗仍在，不会被吞）。
    state.rechargeNotice?.let { notice ->
        InfoAlert(
            title = "校园卡余额",
            message = notice,
            onDismiss = { state.rechargeNotice = null },
        )
    }
}
