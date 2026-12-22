package com.yukioooooo0.yige.screens

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.yukioooooo0.yige.data.AppState
import com.yukioooooo0.yige.ui.ConfirmAlert
import com.yukioooooo0.yige.ui.InfoAlert

/**
 * 校园卡充值（跳转版）：入口点击先居中确认，确认后打开官方完美校园
 * 充值页付款；付完回来 AppState 自动刷新余额并提示。打不开（未装
 * 官方应用等）居中弹窗中文提示。App 内不再选金额、不再下单。
 */
@Composable
fun RechargeJumpDialogs(
    state: AppState,
    showConfirm: Boolean,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var failure by remember { mutableStateOf<String?>(null) }

    if (showConfirm) {
        ConfirmAlert(
            title = "去完美校园充值？",
            message = "将打开完美校园的校园卡充值页面，在那里完成付款。" +
                "付完回到这里会自动刷新余额。",
            confirmText = "打开完美校园",
            onConfirm = {
                onDismiss()
                failure = state.launchRechargeJump(context)
            },
            onDismiss = onDismiss,
        )
    }
    failure?.let { message ->
        InfoAlert(
            title = "打不开完美校园",
            message = message,
            onDismiss = { failure = null },
        )
    }
}
