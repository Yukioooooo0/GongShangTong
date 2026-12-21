package com.yukioooooo0.yige.screens

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.yukioooooo0.yige.data.AppLog
import com.yukioooooo0.yige.data.AppState
import com.yukioooooo0.yige.data.WanxiaoClient
import com.yukioooooo0.yige.data.userFacingMessage
import com.yukioooooo0.yige.ui.InfoAlert
import com.yukioooooo0.yige.ui.LocalTokens
import com.yukioooooo0.yige.ui.PrimaryButton
import com.yukioooooo0.yige.ui.digitsOnly
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.UUID

/** 完美校园短信登录（对齐 iOS LoginView）：手机号 + 验证码，发送成功才开始 60 秒倒计时。 */
@Composable
fun LoginSheet(state: AppState, onDismiss: () -> Unit) {
    val t = LocalTokens.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    // 重新登录时预填上次手机号，少输一遍。
    var mobile by remember { mutableStateOf(state.account?.mobile ?: "") }
    var code by remember { mutableStateOf("") }
    var codeSent by remember { mutableStateOf(false) }
    var showSentAlert by remember { mutableStateOf(false) }
    var countdown by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var alertMessage by remember { mutableStateOf<String?>(null) }

    // 同一个 client 贯穿发码与登录（会话/密钥状态在 client 内）。
    val client = remember { WanxiaoClient(null, null) }
    // deviceId 生成一次存 SharedPreferences 复用。
    val deviceId = remember {
        val prefs = context.getSharedPreferences("yige-login", Context.MODE_PRIVATE)
        prefs.getString("device-id", null) ?: UUID.randomUUID().toString().also { generated ->
            prefs.edit().putString("device-id", generated).apply()
        }
    }

    LaunchedEffect(countdown) {
        if (countdown > 0) {
            delay(1000)
            countdown -= 1
        }
    }

    Column(
        Modifier
            .fillMaxWidth()
            .imePadding()
            .navigationBarsPadding()
            .padding(horizontal = 24.dp)
            .padding(bottom = 32.dp),
    ) {
        Row {
            Spacer(Modifier.weight(1f))
            Icon(
                Icons.Filled.Cancel, contentDescription = "关闭",
                tint = t.textTertiary,
                modifier = Modifier.size(28.dp).clickable { onDismiss() },
            )
        }
        Spacer(Modifier.height(42.dp))
        // 2×2 格子图标（周格的缩小版）
        Column {
            Row {
                GridCell(filled = true)
                Spacer(Modifier.width(4.dp))
                GridCell(filled = false)
            }
            Spacer(Modifier.height(4.dp))
            Row {
                GridCell(filled = false)
                Spacer(Modifier.width(4.dp))
                GridCell(filled = false)
            }
        }
        Spacer(Modifier.height(16.dp))
        Text("工商通", color = t.textPrimary, fontSize = 40.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(4.dp))
        Text(
            "课表、请假、水电，一格装下一天的校园生活",
            color = t.textSecondary, fontSize = 15.sp,
        )
        Spacer(Modifier.height(36.dp))

        // 普通键盘（可自由切换自己的输入法，不强制九宫格），只保留数字。
        YigeTextField(
            value = mobile,
            onValueChange = { mobile = digitsOnly(it, 11) },
            placeholder = "手机号",
            containerColor = t.card,
        )
        Spacer(Modifier.height(12.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            YigeTextField(
                value = code,
                onValueChange = { code = digitsOnly(it, 6) },
                placeholder = "短信验证码",
                containerColor = t.card,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(10.dp))
            val canSend = countdown == 0 && !busy && mobile.length >= 11
            Text(
                if (countdown > 0) "${countdown}s" else "获取验证码",
                color = if (canSend) t.primary else t.textTertiary,
                fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .clickable(enabled = canSend) {
                        busy = true
                        scope.launch {
                            try {
                                client.sendSMSCode(mobile, deviceId)
                                AppLog.success("完美校园", "发送短信验证码")
                                codeSent = true
                                showSentAlert = true
                                countdown = 60
                            } catch (e: Exception) {
                                AppLog.failure("完美校园", "发送短信验证码", e)
                                alertMessage = e.userFacingMessage()
                            } finally {
                                busy = false
                            }
                        }
                    }
                    .padding(4.dp),
            )
        }
        Spacer(Modifier.height(20.dp))

        PrimaryButton(
            text = if (busy) "请稍候…" else "登录完美校园",
            enabled = !busy && codeSent && code.isNotEmpty(),
        ) {
            busy = true
            scope.launch {
                try {
                    val account = client.smsLogin(mobile, deviceId, code)
                    // 登录成功立即落盘并刷新（验证码一次性、每日配额有限）。
                    state.onLoggedIn(account)
                    busy = false
                    onDismiss()
                } catch (e: Exception) {
                    AppLog.failure("完美校园", "短信登录", e)
                    busy = false
                    alertMessage = e.userFacingMessage()
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        Text(
            "使用完美校园账号短信登录，凭据保存在本机加密存储。",
            color = t.textTertiary, fontSize = 12.sp,
        )
    }

    if (showSentAlert) {
        InfoAlert(
            title = "验证码已发送",
            message = "注意查收短信。",
            onDismiss = { showSentAlert = false },
        )
    }
    alertMessage?.let { message ->
        InfoAlert(title = "提示", message = message, onDismiss = { alertMessage = null })
    }
}

@Composable
private fun GridCell(filled: Boolean) {
    val t = LocalTokens.current
    Box(
        Modifier
            .size(22.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(if (filled) t.primary else t.primary.copy(alpha = 0.18f)),
    )
}
