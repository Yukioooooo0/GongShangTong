package com.yukioooooo0.yige.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

val CardRadius = 22.dp

@Composable
fun YigeCard(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    val t = LocalTokens.current
    var m = modifier
        .fillMaxWidth()
        .clip(RoundedCornerShape(CardRadius))
        .background(t.card)
        .border(1.dp, t.hairline, RoundedCornerShape(CardRadius))
    if (onClick != null) m = m.clickable { onClick() }
    Box(m.padding(18.dp)) { content() }
}

/** 状态胶囊：语义色浅底 + 同色文字。 */
@Composable
fun StatusChip(text: String, color: Color) {
    Box(
        Modifier
            .clip(RoundedCornerShape(50))
            .background(color.copy(alpha = 0.14f))
            .padding(horizontal = 10.dp, vertical = 4.dp)
    ) {
        Text(text, color = color, fontSize = 13.sp, fontWeight = FontWeight.Medium)
    }
}

/** 自定义分段控件：轨道卡片底，选中项主题色实底（对齐 iOS YigeSegmented，非系统灰）。 */
@Composable
fun YigeSegmented(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val t = LocalTokens.current
    Row(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(50))
            .background(t.background)
            .border(1.dp, t.hairline, RoundedCornerShape(50))
            .padding(4.dp)
    ) {
        options.forEachIndexed { index, label ->
            val selected = index == selectedIndex
            val bg by animateColorAsState(
                if (selected) t.primary else Color.Transparent, label = "segBg"
            )
            val fg by animateColorAsState(
                if (selected) t.onPrimary else t.textSecondary, label = "segFg"
            )
            Box(
                Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(50))
                    .background(bg)
                    .clickable { onSelect(index) }
                    .padding(vertical = 10.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    label, color = fg, fontSize = 15.sp,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                )
            }
        }
    }
}

@Composable
fun PrimaryButton(
    text: String,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val t = LocalTokens.current
    Box(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(if (enabled) t.primary else t.primary.copy(alpha = 0.35f))
            .clickable(enabled = enabled) { onClick() }
            .padding(vertical = 15.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            color = if (enabled) t.onPrimary else t.onPrimary.copy(alpha = 0.6f),
            fontSize = 16.sp, fontWeight = FontWeight.Bold,
        )
    }
}

/** 居中确认弹窗（全 App 统一，不用锚定式菜单）。 */
@Composable
fun ConfirmAlert(
    title: String,
    message: String,
    confirmText: String,
    destructive: Boolean = false,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val t = LocalTokens.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title, color = t.textPrimary, fontWeight = FontWeight.Bold) },
        text = { Text(message, color = t.textSecondary) },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(confirmText, color = if (destructive) t.brickRed else t.primary)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消", color = t.textSecondary)
            }
        },
        containerColor = t.card,
        shape = RoundedCornerShape(20.dp),
    )
}

@Composable
fun InfoAlert(title: String, message: String, onDismiss: () -> Unit) {
    val t = LocalTokens.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title, color = t.textPrimary, fontWeight = FontWeight.Bold) },
        text = { Text(message, color = t.textSecondary) },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("好", color = t.primary) }
        },
        containerColor = t.card,
        shape = RoundedCornerShape(20.dp),
    )
}

/** 未登录空状态卡：不强制登录，点按钮弹窗登录。 */
@Composable
fun LoginPromptCard(
    title: String,
    message: String,
    onLogin: () -> Unit,
    buttonText: String = "登录完美校园",
) {
    val t = LocalTokens.current
    YigeCard {
        Column {
            Text(title, color = t.textPrimary, fontSize = 17.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(6.dp))
            Text(message, color = t.textSecondary, fontSize = 14.sp)
            Spacer(Modifier.height(14.dp))
            PrimaryButton(buttonText, onClick = onLogin)
        }
    }
}

@Composable
fun FieldLabel(text: String) {
    val t = LocalTokens.current
    Text(text, color = t.textSecondary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
}

/** 普通键盘、只留数字（不过滤输入法切换；对齐 iOS 规则）。 */
fun digitsOnly(input: String, maxLength: Int = Int.MAX_VALUE): String =
    input.filter { it in '0'..'9' }.take(maxLength)

fun formatMoney(value: Double): String = "¥%.2f".format(value)

fun formatHours(hours: Double?): String =
    if (hours == null) "" else "%.1f 小时".format(hours)

/** "2026-11-27 12:39:01" -> "11月27日" */
fun shortDate(dateTime: String): String {
    val parts = dateTime.split(" ").firstOrNull()?.split("-") ?: return dateTime
    if (parts.size < 3) return dateTime
    return "${parts[1].trimStart('0')}月${parts[2].trimStart('0')}日"
}
