package com.yukioooooo0.yige.screens

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.LocalFireDepartment
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.yukioooooo0.yige.data.AppState
import com.yukioooooo0.yige.data.HotWaterInfo
import com.yukioooooo0.yige.data.HotWaterLimit
import com.yukioooooo0.yige.data.HotWaterSession
import com.yukioooooo0.yige.data.userFacingMessage
import com.yukioooooo0.yige.ui.ConfirmAlert
import com.yukioooooo0.yige.ui.InfoAlert
import com.yukioooooo0.yige.ui.LocalTokens
import com.yukioooooo0.yige.ui.PrimaryButton
import com.yukioooooo0.yige.ui.StatusChip
import com.yukioooooo0.yige.ui.YigeCard
import com.yukioooooo0.yige.ui.digitsOnly
import com.yukioooooo0.yige.ui.formatMoney
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

private sealed interface PendingOpen {
    data class Termcode(val code: String) : PendingOpen
    data class Scan(val content: String) : PendingOpen // qrcontent：扫码内容按 _ 分割的最后一段
}

/**
 * 热水卡（对齐 iOS HotWaterCard）：余额/限额、6 位终端码或扫码开阀、使用中计时与结束用水。
 * 开阀是真实出水扣费的写操作，开阀前居中确认弹窗。
 * collapsible 时（首页热水行）默认只显示一行状态，点行原地展开；状态都在 AppState，与生活页同步。
 */
@Composable
fun HotWaterCard(state: AppState, collapsible: Boolean) {
    val t = LocalTokens.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var expanded by remember { mutableStateOf(false) }
    val isExpanded = !collapsible || expanded

    // 终端码在 AppState 统一持有并持久化，首页折叠行与生活页共用同一保存值。
    var pendingOpen by remember { mutableStateOf<PendingOpen?>(null) }
    var alertMessage by remember { mutableStateOf<String?>(null) }
    var showLimitEditor by remember { mutableStateOf(false) }
    var limitFareText by remember { mutableStateOf("") }
    var limitMinutesText by remember { mutableStateOf("") }

    LaunchedEffect(Unit) { state.loadHotWater() }

    // 扫码（zxing）：先自己请求相机权限，被拒给中文说明，不让英文/系统文案上屏。
    val scanLauncher = rememberLauncherForActivityResult(ScanContract()) { result ->
        val scanned = result.contents
        if (scanned != null) {
            // qrcontent 取扫码内容按 _ 分割的最后一段。
            pendingOpen = PendingOpen.Scan(scanned.split("_").last())
        }
    }
    fun launchScanner() {
        scanLauncher.launch(
            ScanOptions()
                .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                .setPrompt("扫描热水设备上的二维码")
                .setBeepEnabled(false)
                .setOrientationLocked(true),
        )
    }
    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            launchScanner()
        } else {
            alertMessage = "没有相机权限，无法扫码。请在系统设置里允许工商通使用相机，或直接输入 6 位终端码开阀。"
        }
    }
    fun startScan() {
        val granted = ContextCompat.checkSelfPermission(
            context, Manifest.permission.CAMERA,
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) launchScanner() else cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
    }

    if (!isExpanded) {
        // 折叠行：「热水」与展开态同字号字重颜色，右侧状态 + 展开箭头，点行原地展开。
        YigeCard(onClick = { expanded = true }) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.LocalFireDepartment, contentDescription = null, tint = t.amber)
                Spacer(Modifier.width(8.dp))
                Text(
                    "热水", color = t.textPrimary, fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.weight(1f))
                CollapsedStatus(state)
                Spacer(Modifier.width(4.dp))
                Icon(
                    Icons.Filled.KeyboardArrowDown, contentDescription = "展开热水",
                    tint = t.textTertiary,
                )
            }
        }
    } else {
        YigeCard {
            Column {
                // 头部
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        Icons.Filled.LocalFireDepartment, contentDescription = null, tint = t.amber,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        "热水", color = t.textPrimary, fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.weight(1f))
                    when {
                        state.hotWaterSession != null -> StatusChip("使用中", t.primary)
                        state.isLoadingHotWater || state.isHotWaterBusy ->
                            CircularProgressIndicator(
                                color = t.primary, modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                            )
                    }
                    if (collapsible) {
                        Spacer(Modifier.width(4.dp))
                        Icon(
                            Icons.Filled.KeyboardArrowUp, contentDescription = "收起热水",
                            tint = t.textTertiary,
                            modifier = Modifier
                                .size(28.dp)
                                .clickable { expanded = false }
                                .padding(2.dp),
                        )
                    }
                }

                state.hotWaterNotice?.let { notice ->
                    Spacer(Modifier.height(12.dp))
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(t.primary.copy(alpha = 0.10f))
                            .padding(12.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Icon(
                            Icons.Filled.CheckCircle, contentDescription = null, tint = t.primary,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            notice, color = t.textSecondary, fontSize = 13.sp,
                            modifier = Modifier.weight(1f),
                        )
                        Icon(
                            Icons.Filled.Close, contentDescription = "关闭提示",
                            tint = t.textTertiary, modifier = Modifier
                                .size(18.dp)
                                .clickable { state.hotWaterNotice = null },
                        )
                    }
                }

                Spacer(Modifier.height(12.dp))
                val session = state.hotWaterSession
                if (session != null) {
                    UsingView(state, session) { alertMessage = it }
                } else {
                    IdleView(
                        state = state,
                        termcode = state.hotWaterTermcode,
                        onTermcodeChange = { state.updateHotWaterTermcode(it) },
                        onScan = { startScan() },
                        onOpenClick = {
                            pendingOpen = PendingOpen.Termcode(state.hotWaterTermcode)
                        },
                        showLimitEditor = showLimitEditor,
                        onShowLimitEditor = { info ->
                            limitFareText = "%.2f".format(info.limit.maxFareFen / 100.0)
                            limitMinutesText = "${info.limit.maxTimeMinutes}"
                            showLimitEditor = true
                        },
                        onCancelLimitEditor = { showLimitEditor = false },
                        limitFareText = limitFareText,
                        onLimitFareChange = { limitFareText = decimalOnly(it) },
                        limitMinutesText = limitMinutesText,
                        onLimitMinutesChange = { limitMinutesText = digitsOnly(it, 8) },
                        onSaveLimit = {
                            scope.launch {
                                val fareFen =
                                    ((limitFareText.toDoubleOrNull() ?: 0.0) * 100).roundToInt()
                                val minutes = limitMinutesText.toIntOrNull() ?: 0
                                if (fareFen <= 0 || minutes <= 0) return@launch
                                try {
                                    state.saveHotWaterLimit(HotWaterLimit(fareFen, minutes))
                                    showLimitEditor = false
                                } catch (e: Exception) {
                                    alertMessage = e.userFacingMessage()
                                }
                            }
                        },
                        onPrefillDefaultLimit = {
                            if (limitFareText.isEmpty()) {
                                limitFareText = "10"
                                limitMinutesText = "10"
                            }
                        },
                    )
                }

                state.hotWaterError?.let { error ->
                    if (state.hotWaterSession == null) {
                        Spacer(Modifier.height(12.dp))
                        Text(error, color = t.brickRed, fontSize = 13.sp)
                    }
                }
            }
        }
    }

    // 开阀确认（居中弹窗）：终端码/扫码 + 限额 + 扣费说明。
    pendingOpen?.let { pending ->
        val limit = state.hotWaterInfo?.limit
        val limitText = if (limit?.isSet == true) limit.summaryText else "单次限额未设置"
        val message = when (pending) {
            is PendingOpen.Termcode ->
                "终端码 ${pending.code}，$limitText。开阀后设备出水并按量扣费。"
            is PendingOpen.Scan ->
                "扫码开阀，$limitText。开阀后设备出水并按量扣费。"
        }
        ConfirmAlert(
            title = "开阀出水？",
            message = message,
            confirmText = "开阀",
            onConfirm = {
                pendingOpen = null
                scope.launch {
                    try {
                        when (pending) {
                            // 开阀成功不清终端码：已持久化保存，下次直接用。
                            is PendingOpen.Termcode ->
                                state.openHotWater(termcode = pending.code, qrContent = null)
                            is PendingOpen.Scan ->
                                state.openHotWater(termcode = null, qrContent = pending.content)
                        }
                    } catch (e: Exception) {
                        alertMessage = e.userFacingMessage()
                    }
                }
            },
            onDismiss = { pendingOpen = null },
        )
    }
    alertMessage?.let { message ->
        InfoAlert(title = "提示", message = message, onDismiss = { alertMessage = null })
    }
}

@Composable
private fun CollapsedStatus(state: AppState) {
    val t = LocalTokens.current
    val session = state.hotWaterSession
    val info = state.hotWaterInfo
    when {
        session != null -> {
            Text(
                elapsedText(rememberElapsedSeconds(session.startedAtMillis)),
                color = t.textPrimary, fontSize = 17.sp, fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.width(8.dp))
            StatusChip("使用中", t.primary)
        }
        info != null && info.limit.isSet -> Text(
            info.limit.summaryText, color = t.textSecondary, fontSize = 13.sp,
        )
        info != null -> Text("未设置限额", color = t.textSecondary, fontSize = 13.sp)
        else -> Text("输码/扫码开阀", color = t.textSecondary, fontSize = 13.sp)
    }
}

/** 未使用：三列统计 + 限额设置区 / 输码扫码开阀。 */
@Composable
private fun IdleView(
    state: AppState,
    termcode: String,
    onTermcodeChange: (String) -> Unit,
    onScan: () -> Unit,
    onOpenClick: () -> Unit,
    showLimitEditor: Boolean,
    onShowLimitEditor: (HotWaterInfo) -> Unit,
    onCancelLimitEditor: () -> Unit,
    limitFareText: String,
    onLimitFareChange: (String) -> Unit,
    limitMinutesText: String,
    onLimitMinutesChange: (String) -> Unit,
    onSaveLimit: () -> Unit,
    onPrefillDefaultLimit: () -> Unit,
) {
    val t = LocalTokens.current
    val info = state.hotWaterInfo
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    // 点开阀/扫码/保存/取消前先收键盘，避免键盘盖住确认弹窗或残留不退。
    fun dismissKeyboard() {
        focusManager.clearFocus()
        keyboardController?.hide()
    }
    when {
        info != null -> {
            Row {
                StatColumn(formatMoney(info.balance), "卡余额", Modifier.weight(1f))
                StatColumn(
                    if (info.limit.isSet) info.limit.fareYuanText else "未设置",
                    "单次限额", Modifier.weight(1f),
                )
                StatColumn(
                    if (info.limit.isSet) "${info.limit.maxTimeMinutes} 分钟" else "—",
                    "单次时长", Modifier.weight(1f),
                )
            }
            Spacer(Modifier.height(12.dp))
            if (!info.limit.isSet || showLimitEditor) {
                // 限额为 0（未设置）时直接显示设置区。
                LaunchedEffect(info.limit.isSet) {
                    if (!info.limit.isSet) onPrefillDefaultLimit()
                }
                Text(
                    if (info.limit.isSet) {
                        "修改热水单次限额"
                    } else {
                        "还没有设置热水限额，先设置单次限额再开阀"
                    },
                    color = t.textSecondary, fontSize = 13.sp,
                )
                Spacer(Modifier.height(10.dp))
                Row {
                    Column(Modifier.weight(1f)) {
                        Text("金额（元）", color = t.textTertiary, fontSize = 12.sp)
                        Spacer(Modifier.height(4.dp))
                        YigeTextField(
                            value = limitFareText,
                            onValueChange = onLimitFareChange,
                            placeholder = "金额（元）",
                            textAlignCenter = true,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text("时长（分钟）", color = t.textTertiary, fontSize = 12.sp)
                        Spacer(Modifier.height(4.dp))
                        YigeTextField(
                            value = limitMinutesText,
                            onValueChange = onLimitMinutesChange,
                            placeholder = "时长（分钟）",
                            textAlignCenter = true,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                val limitInputValid =
                    (limitFareText.toDoubleOrNull() ?: 0.0) > 0 &&
                        (limitMinutesText.toIntOrNull() ?: 0) > 0
                Row {
                    if (info.limit.isSet) {
                        Box(
                            Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(14.dp))
                                .background(t.background)
                                .clickable {
                                    dismissKeyboard()
                                    onCancelLimitEditor()
                                }
                                .padding(vertical = 12.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text("取消", color = t.textSecondary, fontSize = 15.sp)
                        }
                        Spacer(Modifier.width(10.dp))
                    }
                    PrimaryButton(
                        text = if (state.isHotWaterBusy) "保存中…" else "保存限额",
                        enabled = limitInputValid && !state.isHotWaterBusy,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            dismissKeyboard()
                            onSaveLimit()
                        },
                    )
                }
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TermcodeBoxes(
                        code = termcode,
                        enabled = !state.isHotWaterBusy,
                        onCodeChange = onTermcodeChange,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(10.dp))
                    Box(
                        Modifier
                            .size(56.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(t.primary.copy(alpha = 0.10f))
                            .clickable(enabled = !state.isHotWaterBusy) {
                                dismissKeyboard()
                                onScan()
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            Icons.Filled.QrCodeScanner, contentDescription = "扫码开阀",
                            tint = t.primary,
                        )
                    }
                }
                Spacer(Modifier.height(12.dp))
                val canOpen = termcode.length == 6 && !state.isHotWaterBusy && info.limit.isSet
                PrimaryButton(
                    text = if (state.isHotWaterBusy) "开阀中…" else "开阀出水",
                    enabled = canOpen,
                    onClick = {
                        dismissKeyboard()
                        onOpenClick()
                    },
                )
                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "输入设备上的 6 位终端码，或扫码开阀；终端码会自动保存",
                        color = t.textTertiary, fontSize = 12.sp,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        "修改限额", color = t.primary, fontSize = 12.sp,
                        modifier = Modifier.clickable {
                            dismissKeyboard()
                            onShowLimitEditor(info)
                        }.padding(4.dp),
                    )
                }
            }
        }
        state.isLoadingHotWater -> Text(
            "正在加载热水信息…", color = t.textSecondary, fontSize = 15.sp,
        )
        else -> Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "热水信息加载失败", color = t.textSecondary, fontSize = 15.sp,
                modifier = Modifier.weight(1f),
            )
            Text(
                "重试", color = t.primary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.clickable { state.loadHotWater() }.padding(4.dp),
            )
        }
    }
}

/**
 * 6 位终端码格子输入：一格一个数字，当前位（聚焦时）主题色描边高亮。
 * 隐藏的 BasicTextField 覆盖整行承接输入：普通键盘（不强制九宫格、可自由切换输入法）、
 * 无键盘完成按钮、只留数字；点任意格子即聚焦重新输入，删除后重输；
 * 输满 6 位自动清焦点并隐藏软键盘。
 */
@Composable
internal fun TermcodeBoxes(
    code: String,
    enabled: Boolean,
    onCodeChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val t = LocalTokens.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    var focused by remember { mutableStateOf(false) }
    // 当前位：未满是下一位；已满停在最后一位，删掉即可改最后一位。
    val activeIndex = code.length.coerceAtMost(5)
    Box(modifier) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (i in 0 until 6) {
                val isActive = focused && i == activeIndex
                Box(
                    Modifier
                        .weight(1f)
                        .height(56.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(t.background)
                        .border(
                            if (isActive) 2.dp else 1.dp,
                            if (isActive) t.primary else t.hairline,
                            RoundedCornerShape(12.dp),
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        code.getOrNull(i)?.toString() ?: "",
                        color = t.textPrimary, fontSize = 22.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
        BasicTextField(
            // 光标恒在末尾：逐位输入、退格删末位，行为与验证码格子一致。
            value = TextFieldValue(text = code, selection = TextRange(code.length)),
            onValueChange = { newValue ->
                val digits = digitsOnly(newValue.text, 6)
                if (digits != code) {
                    onCodeChange(digits)
                    if (digits.length == 6) {
                        focusManager.clearFocus()
                        keyboardController?.hide()
                    }
                }
            },
            modifier = Modifier
                .matchParentSize()
                .alpha(0f)
                .onFocusChanged { focused = it.isFocused }
                .semantics { contentDescription = "6 位终端码" },
            enabled = enabled,
            singleLine = true,
            textStyle = TextStyle(color = Color.Transparent, fontSize = 22.sp),
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Text,
                autoCorrect = false,
                imeAction = ImeAction.None,
            ),
            cursorBrush = SolidColor(Color.Transparent),
        )
    }
}

/** 使用中：大号计时 + 开始时间/限额 + 结束用水。 */
@Composable
private fun UsingView(
    state: AppState,
    session: HotWaterSession,
    onError: (String?) -> Unit,
) {
    val t = LocalTokens.current
    val scope = rememberCoroutineScope()
    Column {
        Text(
            elapsedText(rememberElapsedSeconds(session.startedAtMillis)),
            color = t.textPrimary, fontSize = 40.sp, fontWeight = FontWeight.Bold,
        )
        Text("已用时长", color = t.textTertiary, fontSize = 12.sp)
        Spacer(Modifier.height(12.dp))
        Row {
            StatColumn(startTimeText(session), "开始时间", Modifier.weight(1f))
            state.hotWaterInfo?.limit?.takeIf { it.isSet }?.let { limit ->
                StatColumn(limit.fareYuanText, "单次限额", Modifier.weight(1f))
                StatColumn("${limit.maxTimeMinutes} 分钟", "单次时长", Modifier.weight(1f))
            }
        }
        Spacer(Modifier.height(12.dp))
        Box(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(t.brickRed.copy(alpha = if (state.isHotWaterBusy) 0.4f else 1f))
                .clickable(enabled = !state.isHotWaterBusy) {
                    scope.launch {
                        try {
                            state.closeHotWater()
                        } catch (e: Exception) {
                            onError(e.userFacingMessage())
                        }
                    }
                }
                .padding(vertical = 14.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                if (state.isHotWaterBusy) "关阀中…" else "结束用水",
                color = ColorWhite, fontSize = 16.sp, fontWeight = FontWeight.Bold,
            )
        }
        Spacer(Modifier.height(10.dp))
        Text(
            "到限时或限额会自动停水；扣费稍后在消费明细中查询",
            color = t.textTertiary, fontSize = 12.sp,
        )
    }
}

private val ColorWhite = androidx.compose.ui.graphics.Color.White

/** 已用时长显示上限 24 小时（秒）：上游起点异常时钳制，不显示几十万小时。 */
internal const val MAX_ELAPSED_SECONDS = 24L * 60 * 60

/** 每秒刷新的已用秒数（使用中计时，热水与蓝牙洗浴共用）。 */
@Composable
internal fun rememberElapsedSeconds(startedAtMillis: Long): Long {
    var now by remember(startedAtMillis) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(startedAtMillis) {
        while (true) {
            now = System.currentTimeMillis()
            delay(1000)
        }
    }
    // 起点缺失（0）或在未来时按 0 显示，不拿当前 Unix 时间冒充已用时长；
    // 起点异常久远时钳制到 24 小时上限。
    if (startedAtMillis <= 0 || startedAtMillis > now) return 0L
    return ((now - startedAtMillis) / 1000).coerceIn(0, MAX_ELAPSED_SECONDS)
}

internal fun elapsedText(seconds: Long): String {
    val safe = seconds.coerceIn(0, MAX_ELAPSED_SECONDS)
    return "%02d:%02d".format(safe / 60, safe % 60)
}

private fun startTimeText(session: HotWaterSession): String {
    // 服务端 startOpdt 形如 "2026-12-21 03:10:00"，只显示时分。
    val parts = session.startOpdt.split(" ")
    if (parts.size == 2 && parts[1].length >= 5) return parts[1].take(5)
    return SimpleDateFormat("HH:mm", Locale.CHINA).format(Date(session.startedAtMillis))
}

/** 金额输入过滤：数字 + 只保留第一个小数点，最多 8 位（普通键盘）。 */
internal fun decimalOnly(input: String): String {
    val filtered = input.filter { it in '0'..'9' || it == '.' }
    val parts = filtered.split(".")
    val joined = if (parts.size > 2) {
        parts[0] + "." + parts.drop(1).joinToString("")
    } else {
        filtered
    }
    return joined.take(8)
}
