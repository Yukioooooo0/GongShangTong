package com.yukioooooo0.yige.screens

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.CreditCard
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.yukioooooo0.yige.R
import com.yukioooooo0.yige.data.AppLog
import com.yukioooooo0.yige.data.AppState
import com.yukioooooo0.yige.data.LeaveCredential
import com.yukioooooo0.yige.data.LeaveNotifier
import com.yukioooooo0.yige.data.SecureStore
import com.yukioooooo0.yige.data.UpdateChecker
import com.yukioooooo0.yige.ui.AppTheme
import com.yukioooooo0.yige.ui.ConfirmAlert
import com.yukioooooo0.yige.ui.InfoAlert
import com.yukioooooo0.yige.ui.LocalTokens
import com.yukioooooo0.yige.ui.PrimaryButton
import com.yukioooooo0.yige.ui.StatusChip
import com.yukioooooo0.yige.ui.ThemeStore
import com.yukioooooo0.yige.ui.UpdateDialogs
import com.yukioooooo0.yige.ui.YigeCard
import com.yukioooooo0.yige.ui.rememberUpdateController

/** 账号页（对齐 iOS AccountView）：完美校园、请假平台、审批提醒、主题色、检查更新。 */
@Composable
fun AccountSheet(state: AppState, onDismiss: () -> Unit, onLogin: () -> Unit) {
    val t = LocalTokens.current
    val context = LocalContext.current

    var leaveCredential by remember { mutableStateOf(SecureStore.loadLeaveCredential()) }
    var editingLeave by remember { mutableStateOf(false) }
    var studentId by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var showLogoutConfirm by remember { mutableStateOf(false) }
    var showClearLeaveConfirm by remember { mutableStateOf(false) }
    var alertMessage by remember { mutableStateOf<String?>(null) }
    var showAppLog by remember { mutableStateOf(false) }
    val updateController = rememberUpdateController()

    Column(
        Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .imePadding()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp)
            .padding(bottom = 24.dp),
    ) {
        Box(Modifier.fillMaxWidth()) {
            Text(
                "账号", color = t.textPrimary, fontSize = 17.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.align(Alignment.Center),
            )
            Text(
                "完成", color = t.primary, fontSize = 16.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .clickable { onDismiss() }
                    .padding(4.dp),
            )
        }
        Spacer(Modifier.height(14.dp))

        // ---- 完美校园 ----
        YigeCard {
            Column {
                SectionHeader(Icons.Filled.CreditCard, "完美校园")
                Spacer(Modifier.height(12.dp))
                val account = state.account
                if (account != null) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier.size(42.dp).clip(CircleShape).background(t.primary),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                account.name.take(1).ifEmpty { "格" },
                                color = t.onPrimary, fontSize = 17.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                account.name, color = t.textPrimary, fontSize = 17.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(account.mobile, color = t.textSecondary, fontSize = 15.sp)
                        }
                        if (state.isLoggedIn) {
                            StatusChip("已登录", t.primary)
                        } else {
                            StatusChip("未登录", t.amber)
                        }
                    }
                    if (state.sessionExpired) {
                        Spacer(Modifier.height(10.dp))
                        Text(
                            "登录已失效，请重新登录后查看水电与热水。",
                            color = t.textSecondary, fontSize = 15.sp,
                        )
                        Spacer(Modifier.height(12.dp))
                        PrimaryButton("重新登录", onClick = onLogin)
                    }
                    Spacer(Modifier.height(12.dp))
                    DestructiveButton("退出登录") { showLogoutConfirm = true }
                } else {
                    Text(
                        "登录后可查看校园卡余额与宿舍水电。",
                        color = t.textSecondary, fontSize = 15.sp,
                    )
                    Spacer(Modifier.height(12.dp))
                    PrimaryButton("登录完美校园", onClick = onLogin)
                }
            }
        }
        Spacer(Modifier.height(14.dp))

        // ---- 请假平台 ----
        YigeCard {
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.Description, contentDescription = null, tint = t.primary)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        "请假平台", color = t.textPrimary, fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.weight(1f))
                    StatusChip("已接入", t.primary)
                }
                Spacer(Modifier.height(12.dp))
                val credential = leaveCredential
                if (credential != null && !editingLeave) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("学号", color = t.textSecondary, fontSize = 15.sp)
                        Spacer(Modifier.weight(1f))
                        Text(
                            credential.studentId, color = t.textPrimary, fontSize = 17.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "密码已保存在本机加密存储，请假页会自动登录使用。",
                        color = t.textTertiary, fontSize = 13.sp,
                    )
                    Spacer(Modifier.height(12.dp))
                    Row {
                        Box(
                            Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(14.dp))
                                .background(t.primary.copy(alpha = 0.1f))
                                .clickable {
                                    studentId = credential.studentId
                                    password = ""
                                    editingLeave = true
                                }
                                .padding(vertical = 11.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                "更换账号", color = t.primary, fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                        Spacer(Modifier.width(10.dp))
                        Box(
                            Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(14.dp))
                                .background(t.brickRed.copy(alpha = 0.1f))
                                .clickable { showClearLeaveConfirm = true }
                                .padding(vertical = 11.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                "清除", color = t.brickRed, fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                } else {
                    Text(
                        "填写请假平台的学号和密码，保存在本机加密存储。",
                        color = t.textSecondary, fontSize = 15.sp,
                    )
                    Spacer(Modifier.height(12.dp))
                    // 普通键盘（可自由切换输入法）；学号不强制纯数字，不过滤字母。
                    YigeTextField(
                        value = studentId,
                        onValueChange = { studentId = it },
                        placeholder = "学号",
                    )
                    Spacer(Modifier.height(10.dp))
                    // 密码不回显。
                    YigeTextField(
                        value = password,
                        onValueChange = { password = it },
                        placeholder = "密码",
                        keyboardType = KeyboardType.Password,
                        visualTransformation = PasswordVisualTransformation(),
                    )
                    Spacer(Modifier.height(12.dp))
                    PrimaryButton(
                        text = "保存请假账号",
                        enabled = studentId.trim().isNotEmpty() && password.isNotEmpty(),
                    ) {
                        val saved = LeaveCredential(studentId.trim(), password)
                        SecureStore.saveLeaveCredential(saved)
                        leaveCredential = saved
                        password = ""
                        editingLeave = false
                        state.syncLeaveCredentialFlag()
                        state.refreshLeave()
                    }
                    if (editingLeave) {
                        Spacer(Modifier.height(10.dp))
                        Text(
                            "取消", color = t.textSecondary, fontSize = 15.sp,
                            modifier = Modifier
                                .align(Alignment.CenterHorizontally)
                                .clickable {
                                    password = ""
                                    editingLeave = false
                                }
                                .padding(4.dp),
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(14.dp))

        // ---- 请假审批提醒 ----
        var reminderEnabled by remember {
            mutableStateOf(LeaveNotifier.reminderEnabled(context))
        }
        val notificationPermissionLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.RequestPermission(),
        ) { granted ->
            if (!granted) {
                // 权限被拒如实说明并把开关退回，避免开着却收不到通知。
                reminderEnabled = false
                LeaveNotifier.setReminderEnabled(context, false)
                alertMessage = "通知权限未开启，审批提醒无法弹出。可在系统设置里允许工商通发送通知。"
            }
        }
        YigeCard {
            Column {
                SectionHeader(Icons.Filled.Notifications, "请假审批提醒")
                Spacer(Modifier.height(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            "审批结果通知", color = t.textPrimary, fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            "请假通过或被驳回时发通知",
                            color = t.textSecondary, fontSize = 13.sp,
                        )
                    }
                    Spacer(Modifier.width(10.dp))
                    Switch(
                        checked = reminderEnabled,
                        onCheckedChange = { enabled ->
                            reminderEnabled = enabled
                            LeaveNotifier.setReminderEnabled(context, enabled)
                            if (enabled) {
                                if (Build.VERSION.SDK_INT >= 33 &&
                                    ContextCompat.checkSelfPermission(
                                        context, Manifest.permission.POST_NOTIFICATIONS,
                                    ) != PackageManager.PERMISSION_GRANTED
                                ) {
                                    notificationPermissionLauncher.launch(
                                        Manifest.permission.POST_NOTIFICATIONS,
                                    )
                                }
                                LeaveNotifier.scheduleBackgroundRefresh(context)
                            }
                        },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = t.onPrimary,
                            checkedTrackColor = t.primary,
                            uncheckedThumbColor = t.textTertiary,
                            uncheckedTrackColor = t.background,
                            uncheckedBorderColor = t.hairline,
                        ),
                    )
                }
                Spacer(Modifier.height(10.dp))
                Text(
                    "没有服务器推送，靠后台定期检查，通知可能延迟；打开 App 时也会立即检查。",
                    color = t.textTertiary, fontSize = 13.sp,
                )
            }
        }
        Spacer(Modifier.height(14.dp))

        // ---- 主题色 ----
        YigeCard {
            Column {
                SectionHeader(Icons.Filled.Palette, "主题色")
                Spacer(Modifier.height(12.dp))
                Row {
                    ThemeOption(AppTheme.GREEN, Modifier.weight(1f))
                    Spacer(Modifier.width(12.dp))
                    ThemeOption(AppTheme.WHITE, Modifier.weight(1f))
                }
                Spacer(Modifier.height(10.dp))
                Text(
                    "只改变主题色，白天与黑夜跟随系统自动切换。",
                    color = t.textTertiary, fontSize = 13.sp,
                )
            }
        }
        Spacer(Modifier.height(14.dp))

        // ---- 检查更新 ----
        YigeCard {
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.SystemUpdate, contentDescription = null, tint = t.primary)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        "关于", color = t.textPrimary, fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.weight(1f))
                    Row(
                        Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .clickable {
                                try {
                                    context.startActivity(
                                        Intent(
                                            Intent.ACTION_VIEW,
                                            Uri.parse(
                                                "https://github.com/Yukioooooo0/GongShangTong",
                                            ),
                                        ),
                                    )
                                } catch (e: Exception) {
                                    alertMessage = "无法打开浏览器，请稍后重试。"
                                }
                            }
                            .padding(horizontal = 4.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            painterResource(R.drawable.ic_github_mark),
                            contentDescription = "GitHub 仓库",
                            tint = t.textPrimary,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(5.dp))
                        Text(
                            "喜欢可以点个 Star",
                            color = t.textSecondary, fontSize = 12.sp,
                        )
                    }
                }
                Spacer(Modifier.height(12.dp))
                val (_, currentVersionName) = UpdateChecker.currentVersion(context)
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(t.background)
                        .clickable(enabled = !updateController.checking) {
                            updateController.checkManually()
                        }
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            "检查更新", color = t.textPrimary, fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            "当前版本 $currentVersionName",
                            color = t.textSecondary, fontSize = 13.sp,
                        )
                    }
                    if (updateController.checking) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            color = t.primary,
                            strokeWidth = 2.dp,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("正在检查…", color = t.textSecondary, fontSize = 13.sp)
                    } else {
                        Icon(
                            Icons.Filled.ChevronRight, contentDescription = "检查更新",
                            tint = t.textTertiary, modifier = Modifier.size(20.dp),
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                Text(
                    "启动时每天自动检查一次，也可以随时在这里手动检查。",
                    color = t.textTertiary, fontSize = 13.sp,
                )
            }
        }
        // ---- 全量日志（低调入口，默认关，手动打开才记录）----
        Spacer(Modifier.height(14.dp))
        YigeCard {
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            "全量日志", color = t.textPrimary, fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            if (AppLog.enabled) {
                                "记录中 · 已记录 ${AppLog.lineCount} 条"
                            } else {
                                "已关闭，不记录任何日志"
                            },
                            color = t.textSecondary, fontSize = 13.sp,
                        )
                    }
                    Spacer(Modifier.width(10.dp))
                    Switch(
                        checked = AppLog.enabled,
                        onCheckedChange = { AppLog.updateEnabled(it) },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = t.onPrimary,
                            checkedTrackColor = t.primary,
                            uncheckedThumbColor = t.textTertiary,
                            uncheckedTrackColor = t.background,
                            uncheckedBorderColor = t.hairline,
                        ),
                    )
                }
                Spacer(Modifier.height(10.dp))
                Text(
                    "出问题时打开开关，复现一次后查看并复制日志发给开发者。" +
                        "只记时间、模块和结果，不记密码、验证码和手机号；" +
                        "最多保留最近 500 条。",
                    color = t.textTertiary, fontSize = 13.sp,
                )
                Spacer(Modifier.height(10.dp))
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(t.background)
                        .clickable { showAppLog = true }
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "查看日志", color = t.textPrimary, fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(
                        Icons.Filled.ChevronRight, contentDescription = "查看日志",
                        tint = t.textTertiary, modifier = Modifier.size(20.dp),
                    )
                }
            }
        }
    }

    if (showLogoutConfirm) {
        ConfirmAlert(
            title = "退出完美校园登录？",
            message = "退出后首页和生活页不再显示校园卡与水电数据，可随时重新登录。",
            confirmText = "退出登录",
            destructive = true,
            onConfirm = {
                showLogoutConfirm = false
                state.logout()
            },
            onDismiss = { showLogoutConfirm = false },
        )
    }
    if (showClearLeaveConfirm) {
        ConfirmAlert(
            title = "清除请假账号？",
            message = "本机保存的学号密码会被删除，请假页将无法自动登录。",
            confirmText = "清除",
            destructive = true,
            onConfirm = {
                showClearLeaveConfirm = false
                SecureStore.clearLeaveCredential()
                leaveCredential = null
                studentId = ""
                password = ""
                state.syncLeaveCredentialFlag()
            },
            onDismiss = { showClearLeaveConfirm = false },
        )
    }
    alertMessage?.let { message ->
        InfoAlert(title = "提示", message = message, onDismiss = { alertMessage = null })
    }
    UpdateDialogs(updateController)
    if (showAppLog) {
        AppLogDialog(onDismiss = { showAppLog = false })
    }
}

@Composable
private fun SectionHeader(icon: ImageVector, title: String) {
    val t = LocalTokens.current
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, contentDescription = null, tint = t.primary)
        Spacer(Modifier.width(8.dp))
        Text(title, color = t.textPrimary, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun DestructiveButton(text: String, onClick: () -> Unit) {
    val t = LocalTokens.current
    Box(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(t.brickRed.copy(alpha = 0.1f))
            .clickable { onClick() }
            .padding(vertical = 11.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = t.brickRed, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
    }
}

/** 主题色卡：圆点固定展示该主题标志色，选中勾 + 主题色描边，点选立即生效。 */
@Composable
private fun ThemeOption(theme: AppTheme, modifier: Modifier = Modifier) {
    val t = LocalTokens.current
    val context = LocalContext.current
    val selected = ThemeStore.theme == theme
    val dotColor = when (theme) {
        AppTheme.GREEN -> if (t.dark) Color(0xFF5FC3A6) else Color(0xFF1D6B57)
        AppTheme.WHITE -> if (t.dark) Color(0xFFFFFFFF) else Color(0xFF1A1A1A)
    }
    Row(
        modifier
            .clip(RoundedCornerShape(14.dp))
            .background(t.background)
            .border(
                width = if (selected) 1.5.dp else 1.dp,
                color = if (selected) t.primary else t.hairline,
                shape = RoundedCornerShape(14.dp),
            )
            .clickable { ThemeStore.set(context, theme) }
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(26.dp)
                .clip(CircleShape)
                .background(dotColor)
                .border(1.dp, t.hairline, CircleShape),
        )
        Spacer(Modifier.width(10.dp))
        Text(
            theme.displayName, color = t.textPrimary, fontSize = 15.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            modifier = Modifier.weight(1f),
        )
        if (selected) {
            Icon(
                Icons.Filled.CheckCircle, contentDescription = "已选中",
                tint = t.primary, modifier = Modifier.size(20.dp),
            )
        }
    }
}

/**
 * 全量日志查看：最近 500 条（持久化，重启后仍在），可复制/清空。
 * 内容只有时间、模块、动作、结果码/中文错误摘要，
 * 不含密码/token/密钥/证件号/帧原文/完整手机号，可放心发给开发者排查。
 */
@Composable
private fun AppLogDialog(onDismiss: () -> Unit) {
    val t = LocalTokens.current
    val clipboard = LocalClipboardManager.current
    var copied by remember { mutableStateOf(false) }
    val logText = AppLog.text
    val scrollState = rememberScrollState()
    // 打开时滚到最新一条（日志按时间从旧到新排列）。
    LaunchedEffect(Unit) { scrollState.scrollTo(scrollState.maxValue) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text("全量日志", color = t.textPrimary, fontWeight = FontWeight.Bold)
        },
        text = {
            Column {
                Text(
                    if (AppLog.enabled) {
                        "记录中 · 共 ${AppLog.lineCount} 条，不含密码和手机号。"
                    } else {
                        "记录已关闭 · 共 ${AppLog.lineCount} 条，不含密码和手机号。"
                    },
                    color = t.textSecondary, fontSize = 13.sp,
                )
                Spacer(Modifier.height(10.dp))
                Box(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = 380.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(t.background)
                        .padding(10.dp),
                ) {
                    SelectionContainer {
                        Text(
                            logText.ifEmpty {
                                "还没有记录。打开全量日志开关，复现一次问题后" +
                                    "这里会有日志，可复制发给开发者排查。"
                            },
                            color = t.textSecondary, fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.verticalScroll(scrollState),
                        )
                    }
                }
                if (copied) {
                    Spacer(Modifier.height(8.dp))
                    Text("已复制到剪贴板", color = t.primary, fontSize = 13.sp)
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    clipboard.setText(AnnotatedString(logText))
                    copied = true
                },
                enabled = logText.isNotEmpty(),
            ) {
                Text("复制日志", color = t.primary)
            }
        },
        dismissButton = {
            Row {
                TextButton(
                    onClick = {
                        AppLog.clear()
                        copied = false
                    },
                    enabled = logText.isNotEmpty(),
                ) {
                    Text("清空", color = t.brickRed)
                }
                TextButton(onClick = onDismiss) {
                    Text("关闭", color = t.textSecondary)
                }
            }
        },
        containerColor = t.card,
        shape = RoundedCornerShape(20.dp),
    )
}
