package com.yukioooooo0.yige.ui

import android.content.Context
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.draw.clip
import androidx.compose.ui.window.Dialog
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.yukioooooo0.yige.data.UpdateCheckResult
import com.yukioooooo0.yige.data.UpdateChecker
import com.yukioooooo0.yige.data.UpdateInfo
import com.yukioooooo0.yige.data.userFacingMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 更新流程状态机：检查 → 居中弹窗 →（安装权限引导）→ 下载进度 → 系统安装。
 * 首页静默检查与账号页手动检查各持一个实例，共用 [UpdateDialogs] 渲染。
 * 所有提示都是中文，不露英文错误。
 */
class UpdateController(
    private val context: Context,
    private val scope: CoroutineScope,
) {
    /** 手动检查进行中（账号页行内转圈）。 */
    var checking by mutableStateOf(false)
        private set

    /** 发现的新版（非空时弹更新弹窗）。 */
    var available by mutableStateOf<UpdateInfo?>(null)
        private set

    /** 下载中（非空时弹进度弹窗，值为 0..100，null 表示总大小未知）。 */
    var downloadPercent by mutableStateOf<Int?>(null)
        private set
    var downloading by mutableStateOf(false)
        private set

    /** 下载切备用线路时的中文提示（显示在进度弹窗里）。 */
    var downloadNote by mutableStateOf<String?>(null)
        private set

    /** 需要先去设置开启安装权限（非空时弹引导弹窗，值为待更新版本）。 */
    var permissionGuideFor by mutableStateOf<UpdateInfo?>(null)
        private set

    /** 纯提示弹窗（已是最新 / 检查失败）。 */
    var infoMessage by mutableStateOf<String?>(null)
        private set

    /** 下载失败弹窗（可重试，值为待重试版本）。 */
    var downloadFailedFor by mutableStateOf<UpdateInfo?>(null)
        private set

    private var downloadJob: Job? = null

    /** 启动静默检查：每天最多一次，失败/已最新完全静默，只有新版才弹窗。 */
    fun checkSilently() {
        scope.launch {
            val result = UpdateChecker.check(context, manual = false)
            if (result is UpdateCheckResult.Available) {
                available = result.info
            }
        }
    }

    /** 账号页手动检查：失败/已最新都给中文提示。 */
    fun checkManually() {
        if (checking || downloading) return
        checking = true
        scope.launch {
            try {
                when (val result = UpdateChecker.check(context, manual = true)) {
                    is UpdateCheckResult.Available -> available = result.info
                    UpdateCheckResult.UpToDate -> {
                        val (_, name) = UpdateChecker.currentVersion(context)
                        infoMessage = "当前已是最新版本（$name）。"
                    }
                    else -> infoMessage = "检查更新失败，请检查网络后重试。"
                }
            } finally {
                checking = false
            }
        }
    }

    /** 点「立即更新」：没开安装权限先引导去设置，开了直接下载。 */
    fun startUpdate(info: UpdateInfo) {
        available = null
        downloadFailedFor = null
        if (!UpdateChecker.canInstallPackages(context)) {
            permissionGuideFor = info
            return
        }
        download(info)
    }

    /** 引导弹窗点「去设置」：跳系统设置，回来后由 [onResume] 接着下载。 */
    fun openInstallSettings() {
        try {
            context.startActivity(UpdateChecker.installPermissionIntent(context))
        } catch (e: Exception) {
            permissionGuideFor = null
            infoMessage = "无法打开系统设置，请在设置里允许工商通安装应用后重试。"
        }
    }

    fun dismissPermissionGuide() {
        permissionGuideFor = null
    }

    /** 从系统设置回来：权限已开则自动开始刚才的下载。 */
    fun onResume() {
        val pending = permissionGuideFor ?: return
        if (UpdateChecker.canInstallPackages(context)) {
            permissionGuideFor = null
            download(pending)
        }
    }

    /** 「跳过本次更新」（点弹窗外/返回同此）：关弹窗，清检查节流，下次启动再提醒。 */
    fun skipThisTime() {
        available = null
        UpdateChecker.remindNextLaunch(context)
    }

    /** 「跳过此版本」：记住该 versionCode，静默检查不再提醒它（手动检查仍弹窗）。 */
    fun skipThisVersion(info: UpdateInfo) {
        available = null
        UpdateChecker.skipVersion(context, info.versionCode)
    }

    fun dismissInfo() {
        infoMessage = null
    }

    fun dismissDownloadFailed() {
        downloadFailedFor = null
    }

    fun cancelDownload() {
        downloadJob?.cancel()
    }

    private fun download(info: UpdateInfo) {
        if (downloading) return
        downloading = true
        downloadPercent = null
        downloadNote = null
        downloadJob = scope.launch {
            try {
                val apk = UpdateChecker.downloadApk(
                    context, info,
                    onProgress = { percent -> downloadPercent = percent },
                    onSourceSwitch = { note -> downloadNote = note },
                )
                downloading = false
                try {
                    context.startActivity(UpdateChecker.installIntent(context, apk))
                } catch (e: Exception) {
                    infoMessage = "无法打开系统安装器，请稍后重试。"
                }
            } catch (e: CancellationException) {
                downloading = false
                throw e
            } catch (e: Exception) {
                downloading = false
                // 下载失败给可重试弹窗；文案已是中文（AppException），兜底也走中文映射。
                val msg = e.userFacingMessage()
                if (msg == null || msg.contains("下载")) {
                    downloadFailedFor = info
                } else {
                    infoMessage = msg
                }
            }
        }
    }
}

@Composable
fun rememberUpdateController(): UpdateController {
    val context = LocalContext.current
    // 用独立作用域：账号页弹窗关掉时下载不被连带取消，下完照常拉起系统安装。
    return remember {
        UpdateController(
            context.applicationContext,
            CoroutineScope(SupervisorJob() + Dispatchers.Main),
        )
    }
}

/** 更新相关居中弹窗（与现有 ConfirmAlert 同风格：卡片底、20dp 圆角、主题色）。 */
@Composable
fun UpdateDialogs(controller: UpdateController) {
    val t = LocalTokens.current
    val context = LocalContext.current

    // 从系统设置开启安装权限回来后，接着下载。
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, controller) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) controller.onResume()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    controller.available?.let { info ->
        val (_, currentName) = UpdateChecker.currentVersion(context)
        // 三个选项的居中弹窗：与 ConfirmAlert 同风格（卡片底、20dp 圆角、主题色），
        // 主按钮全宽，两个跳过选项并排次按钮。点弹窗外/返回 = 跳过本次更新。
        Dialog(onDismissRequest = { controller.skipThisTime() }) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(20.dp))
                    .background(t.card)
                    .border(1.dp, t.hairline, RoundedCornerShape(20.dp))
                    .padding(24.dp),
            ) {
                Text(
                    "发现新版本", color = t.textPrimary, fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                )
                Spacer(Modifier.height(12.dp))
                Column(
                    Modifier
                        .heightIn(max = 300.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    Text(
                        "工商通 ${info.versionName} 已发布（当前 $currentName）",
                        color = t.textPrimary, fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (info.notes.isNotBlank()) {
                        Spacer(Modifier.height(10.dp))
                        Text(info.notes, color = t.textSecondary, fontSize = 15.sp)
                    }
                }
                Spacer(Modifier.height(20.dp))
                PrimaryButton("立即更新") { controller.startUpdate(info) }
                Spacer(Modifier.height(10.dp))
                Row(Modifier.fillMaxWidth()) {
                    SecondaryButton(
                        "跳过本次更新",
                        Modifier.weight(1f),
                    ) { controller.skipThisTime() }
                    Spacer(Modifier.width(10.dp))
                    SecondaryButton(
                        "跳过此版本",
                        Modifier.weight(1f),
                    ) { controller.skipThisVersion(info) }
                }
            }
        }
    }

    controller.permissionGuideFor?.let {
        AlertDialog(
            onDismissRequest = { controller.dismissPermissionGuide() },
            title = { Text("需要安装权限", color = t.textPrimary, fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    "更新需要在系统设置里允许工商通安装应用。开启后返回本页，会自动开始下载。",
                    color = t.textSecondary,
                )
            },
            confirmButton = {
                TextButton(onClick = { controller.openInstallSettings() }) {
                    Text("去设置", color = t.primary, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { controller.dismissPermissionGuide() }) {
                    Text("取消", color = t.textSecondary)
                }
            },
            containerColor = t.card,
            shape = RoundedCornerShape(20.dp),
        )
    }

    if (controller.downloading) {
        val percent = controller.downloadPercent
        AlertDialog(
            // 下载中不许点空白关掉，只能点取消，避免误触中断。
            onDismissRequest = {},
            title = { Text("正在下载更新", color = t.textPrimary, fontWeight = FontWeight.Bold) },
            text = {
                Column(Modifier.fillMaxWidth()) {
                    if (percent != null) {
                        LinearProgressIndicator(
                            progress = { percent / 100f },
                            modifier = Modifier.fillMaxWidth(),
                            color = t.primary,
                            trackColor = t.primary.copy(alpha = 0.15f),
                        )
                        Spacer(Modifier.height(10.dp))
                        Text(
                            controller.downloadNote?.let { "$percent% · $it" } ?: "$percent%",
                            color = t.textSecondary, fontSize = 15.sp,
                        )
                    } else {
                        LinearProgressIndicator(
                            modifier = Modifier.fillMaxWidth(),
                            color = t.primary,
                            trackColor = t.primary.copy(alpha = 0.15f),
                        )
                        Spacer(Modifier.height(10.dp))
                        Text(
                            controller.downloadNote ?: "正在下载…",
                            color = t.textSecondary, fontSize = 15.sp,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { controller.cancelDownload() }) {
                    Text("取消", color = t.textSecondary)
                }
            },
            containerColor = t.card,
            shape = RoundedCornerShape(20.dp),
        )
    }

    controller.downloadFailedFor?.let { info ->
        AlertDialog(
            onDismissRequest = { controller.dismissDownloadFailed() },
            title = { Text("下载失败", color = t.textPrimary, fontWeight = FontWeight.Bold) },
            text = { Text("更新包没下完，请检查网络后重试。", color = t.textSecondary) },
            confirmButton = {
                TextButton(onClick = { controller.startUpdate(info) }) {
                    Text("重试", color = t.primary, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { controller.dismissDownloadFailed() }) {
                    Text("取消", color = t.textSecondary)
                }
            },
            containerColor = t.card,
            shape = RoundedCornerShape(20.dp),
        )
    }

    controller.infoMessage?.let { message ->
        InfoAlert(title = "提示", message = message, onDismiss = { controller.dismissInfo() })
    }
}

/** 更新弹窗的次按钮：浅底 + 次级文字色，与账号页次按钮同形态。 */
@Composable
private fun SecondaryButton(text: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val t = LocalTokens.current
    Box(
        modifier
            .clip(RoundedCornerShape(14.dp))
            .background(t.background)
            .border(1.dp, t.hairline, RoundedCornerShape(14.dp))
            .clickable { onClick() }
            .padding(vertical = 12.dp),
        contentAlignment = androidx.compose.ui.Alignment.Center,
    ) {
        Text(text, color = t.textSecondary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
    }
}
