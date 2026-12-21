package com.yukioooooo0.yige.screens

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Shower
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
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
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.yukioooooo0.yige.data.AppState
import com.yukioooooo0.yige.data.BleBathController
import com.yukioooooo0.yige.data.BleBathDevice
import com.yukioooooo0.yige.data.HotWaterLimit
import com.yukioooooo0.yige.ui.ConfirmAlert
import com.yukioooooo0.yige.ui.InfoAlert
import com.yukioooooo0.yige.ui.LocalTokens
import com.yukioooooo0.yige.ui.PrimaryButton
import com.yukioooooo0.yige.ui.StatusChip
import com.yukioooooo0.yige.ui.YigeCard
import com.yukioooooo0.yige.ui.digitsOnly
import com.yukioooooo0.yige.ui.formatMoney
import kotlin.math.roundToInt

/**
 * 洗浴卡（蓝牙水控，与在线热水是两套流程）：生活页热水卡之后单独一张，
 * 首页不加；未登录完美校园时整卡不显示（生活页只在已登录分支里放它）。
 * 已绑定设备点按连接，输 6 位终端码绑定新设备；开阀/结束/删除/余额
 * 不足都走居中确认弹窗；蓝牙权限与开关问题给中文引导。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun BleBathCard(state: AppState) {
    val t = LocalTokens.current
    val context = LocalContext.current
    val controller = state.bleBath
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current

    var addCode by remember { mutableStateOf("") }
    var showAdd by remember { mutableStateOf(false) }
    var showLimitEditor by remember { mutableStateOf(false) }
    var pendingStart by remember { mutableStateOf(false) }
    var pendingEnd by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<BleBathDevice?>(null) }
    var renameTarget by remember { mutableStateOf<BleBathDevice?>(null) }
    var renameText by remember { mutableStateOf("") }
    var localAlert by remember { mutableStateOf<String?>(null) }
    var showDiagnostics by remember { mutableStateOf(false) }

    // 蓝牙就绪检查：权限 → 蓝牙开关 →（旧版安卓）定位开关，过了才执行动作。
    var pendingBleAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    var showPermissionGuide by remember { mutableStateOf(false) }
    var showBluetoothOffGuide by remember { mutableStateOf(false) }
    var showLocationOffGuide by remember { mutableStateOf(false) }

    fun dismissKeyboard() {
        focusManager.clearFocus()
        keyboardController?.hide()
    }

    fun bluetoothAdapter(): BluetoothAdapter? =
        (context.getSystemService(BluetoothManager::class.java))?.adapter

    fun runPendingBleAction() {
        val action = pendingBleAction
        pendingBleAction = null
        action?.invoke()
    }

    fun checkBluetoothThenRun() {
        val adapter = bluetoothAdapter()
        if (adapter == null) {
            pendingBleAction = null
            localAlert = "这台手机不支持蓝牙，无法使用蓝牙洗浴。"
            return
        }
        val enabled = try {
            adapter.isEnabled
        } catch (e: SecurityException) {
            showPermissionGuide = true
            return
        }
        if (!enabled) {
            showBluetoothOffGuide = true
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            // Android 11 及以下：蓝牙扫描还要求定位开关打开。
            val locationManager =
                context.getSystemService(LocationManager::class.java)
            val locationOn = try {
                locationManager != null && (
                    locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                        locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
                    )
            } catch (e: Exception) {
                true
            }
            if (!locationOn) {
                showLocationOffGuide = true
                return
            }
        }
        runPendingBleAction()
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { result ->
        if (result.values.all { it }) {
            checkBluetoothThenRun()
        } else {
            showPermissionGuide = true
        }
    }

    val enableBluetoothLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        val enabled = try {
            bluetoothAdapter()?.isEnabled == true
        } catch (e: SecurityException) {
            false
        }
        if (enabled) {
            checkBluetoothThenRun()
        } else {
            pendingBleAction = null
            localAlert = "蓝牙还没有打开，打开蓝牙后点设备重新连接。"
        }
    }

    fun ensureBleReady(action: () -> Unit) {
        dismissKeyboard()
        pendingBleAction = action
        val required = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        val missing = required.filter {
            ContextCompat.checkSelfPermission(context, it) !=
                PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            checkBluetoothThenRun()
        } else {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    LaunchedEffect(state.isLoggedIn) {
        if (state.isLoggedIn) controller.load()
    }
    LaunchedEffect(controller.phase) {
        if (controller.phase == BleBathController.Phase.Idle ||
            controller.phase == BleBathController.Phase.Using
        ) {
            addCode = ""
            showAdd = false
            showLimitEditor = false
        }
    }

    YigeCard {
        Column {
            Row(
                Modifier.combinedClickable(
                    onClick = {},
                    onLongClick = { showDiagnostics = true },
                ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Filled.Shower, contentDescription = null, tint = t.waterBlue)
                Spacer(Modifier.width(8.dp))
                Text(
                    "洗浴", color = t.textPrimary, fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.width(8.dp))
                Text("蓝牙水控", color = t.textTertiary, fontSize = 13.sp)
                Spacer(Modifier.weight(1f))
                when (controller.phase) {
                    BleBathController.Phase.Using -> StatusChip("使用中", t.primary)
                    BleBathController.Phase.Idle -> StatusChip("空闲中", t.waterBlue)
                    BleBathController.Phase.Connecting,
                    BleBathController.Phase.Starting,
                    BleBathController.Phase.Ending,
                    -> CircularProgressIndicator(
                        color = t.primary, modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                    )
                    BleBathController.Phase.List -> {
                        if (controller.isLoading) {
                            CircularProgressIndicator(
                                color = t.primary, modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                            )
                        }
                    }
                }
            }

            controller.notice?.let { notice ->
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
                        Icons.Filled.CheckCircle, contentDescription = null,
                        tint = t.primary, modifier = Modifier.size(18.dp),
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
                            .clickable { controller.notice = null },
                    )
                }
            }

            Spacer(Modifier.height(12.dp))
            when (controller.phase) {
                BleBathController.Phase.List -> BathListView(
                    controller = controller,
                    addCode = addCode,
                    onAddCodeChange = { addCode = it },
                    showAdd = showAdd,
                    onShowAddChange = { showAdd = it },
                    showLimitEditor = showLimitEditor,
                    onShowLimitEditorChange = { showLimitEditor = it },
                    onConnect = { device ->
                        ensureBleReady { controller.connect(device) }
                    },
                    onBind = { code ->
                        ensureBleReady { controller.bindNewDevice(code) }
                    },
                    onRename = { device ->
                        renameTarget = device
                        renameText = device.memo
                    },
                    onDelete = { device -> pendingDelete = device },
                )
                BleBathController.Phase.Connecting -> BathBusyView(
                    statusText = controller.statusText,
                    hint = "请靠近洗浴设备，保持蓝牙打开",
                    actionText = "取消连接",
                    onAction = { controller.cancelConnecting() },
                )
                BleBathController.Phase.Idle -> BathIdleView(
                    controller = controller,
                    showLimitEditor = showLimitEditor,
                    onShowLimitEditorChange = { showLimitEditor = it },
                    onStart = {
                        dismissKeyboard()
                        pendingStart = true
                    },
                    onDisconnect = { controller.disconnectIdle() },
                )
                BleBathController.Phase.Starting -> BathBusyView(
                    statusText = controller.statusText,
                    hint = "请靠近洗浴设备，不要关闭蓝牙",
                    actionText = if (controller.pendingLowBalance != null) {
                        "取消"
                    } else {
                        null
                    },
                    onAction = { controller.resolveLowBalance(false) },
                )
                BleBathController.Phase.Using -> BathUsingView(
                    controller = controller,
                    onEnd = { pendingEnd = true },
                )
                BleBathController.Phase.Ending -> BathBusyView(
                    statusText = controller.statusText,
                    hint = "正在关阀并上传消费记录，请稍等",
                    actionText = null,
                    onAction = {},
                )
            }

            Spacer(Modifier.height(10.dp))
            Text(
                "诊断日志（长按标题也可打开）",
                color = t.textTertiary, fontSize = 12.sp,
                modifier = Modifier
                    .clickable { showDiagnostics = true }
                    .padding(4.dp),
            )
        }
    }

    if (showDiagnostics) {
        BleBathDiagnosticsDialog(
            controller = controller,
            onDismiss = { showDiagnostics = false },
        )
    }

    // ---- 居中确认弹窗 ----
    if (pendingStart) {
        val limit = controller.effectiveLimit
        ConfirmAlert(
            title = "开始洗浴？",
            message = "${controller.connectedDeviceName}，${limit.summaryText}。" +
                "开阀后设备出水并按量扣费。",
            confirmText = "开始使用",
            onConfirm = {
                pendingStart = false
                controller.startUse()
            },
            onDismiss = { pendingStart = false },
        )
    }
    if (pendingEnd) {
        ConfirmAlert(
            title = "结束用水？",
            message = "将关阀并上传本次消费记录，当前消费 " +
                "${formatMoney(controller.amountFen / 100.0)}。",
            confirmText = "结束用水",
            destructive = true,
            onConfirm = {
                pendingEnd = false
                controller.endUse()
            },
            onDismiss = { pendingEnd = false },
        )
    }
    pendingDelete?.let { device ->
        ConfirmAlert(
            title = "删除这台设备？",
            message = "删除「${device.displayName}」后，再次使用需要重新输入" +
                "六位终端码绑定。",
            confirmText = "删除",
            destructive = true,
            onConfirm = {
                pendingDelete = null
                controller.deleteDevice(device)
            },
            onDismiss = { pendingDelete = null },
        )
    }
    controller.pendingLowBalance?.let { (oddfareFen, limit) ->
        ConfirmAlert(
            title = "余额低于限额",
            message = "余额低于单次最大消费限额，是否继续使用？" +
                "（卡余额 ${formatMoney(oddfareFen / 100.0)}，" +
                "单次限额 ${limit.fareYuanText}）",
            confirmText = "继续使用",
            onConfirm = { controller.resolveLowBalance(true) },
            onDismiss = { controller.resolveLowBalance(false) },
        )
    }
    renameTarget?.let { device ->
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = {
                Text("修改备注", color = t.textPrimary, fontWeight = FontWeight.Bold)
            },
            text = {
                Column {
                    Text(
                        "给终端码 ${device.termName} 起个好认的名字，留空恢复默认。",
                        color = t.textSecondary, fontSize = 14.sp,
                    )
                    Spacer(Modifier.height(12.dp))
                    YigeTextField(
                        value = renameText,
                        onValueChange = { renameText = it.take(20) },
                        placeholder = "例如：宿舍楼下浴室",
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    renameTarget = null
                    controller.renameDevice(device, renameText)
                }) {
                    Text("保存", color = t.primary)
                }
            },
            dismissButton = {
                TextButton(onClick = { renameTarget = null }) {
                    Text("取消", color = t.textSecondary)
                }
            },
            containerColor = t.card,
            shape = RoundedCornerShape(20.dp),
        )
    }
    if (showPermissionGuide) {
        ConfirmAlert(
            title = "需要蓝牙权限",
            message = "连接洗浴设备需要蓝牙权限" +
                (if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
                    "和定位权限"
                } else {
                    ""
                }) +
                "。请在系统设置里允许工商通使用后，再点设备连接。",
            confirmText = "去设置",
            onConfirm = {
                showPermissionGuide = false
                pendingBleAction = null
                val intent = Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", context.packageName, null),
                )
                context.startActivity(intent)
            },
            onDismiss = {
                showPermissionGuide = false
                pendingBleAction = null
            },
        )
    }
    if (showBluetoothOffGuide) {
        ConfirmAlert(
            title = "蓝牙还没有打开",
            message = "洗浴设备通过蓝牙连接，请先打开手机蓝牙。",
            confirmText = "打开蓝牙",
            onConfirm = {
                showBluetoothOffGuide = false
                enableBluetoothLauncher.launch(
                    Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)
                )
            },
            onDismiss = {
                showBluetoothOffGuide = false
                pendingBleAction = null
            },
        )
    }
    if (showLocationOffGuide) {
        ConfirmAlert(
            title = "定位还没有打开",
            message = "这台手机的系统版本要求打开定位开关才能扫描蓝牙设备" +
                "（工商通不会用它定位你）。请打开定位后重新点设备连接。",
            confirmText = "去开启",
            onConfirm = {
                showLocationOffGuide = false
                pendingBleAction = null
                context.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
            },
            onDismiss = {
                showLocationOffGuide = false
                pendingBleAction = null
            },
        )
    }
    controller.alert?.let { message ->
        InfoAlert(
            title = "提示", message = message,
            onDismiss = { controller.alert = null },
        )
    }
    localAlert?.let { message ->
        InfoAlert(title = "提示", message = message, onDismiss = { localAlert = null })
    }
}

/** 设备列表：限额、已绑定设备、绑定新设备。 */
@Composable
private fun BathListView(
    controller: BleBathController,
    addCode: String,
    onAddCodeChange: (String) -> Unit,
    showAdd: Boolean,
    onShowAddChange: (Boolean) -> Unit,
    showLimitEditor: Boolean,
    onShowLimitEditorChange: (Boolean) -> Unit,
    onConnect: (BleBathDevice) -> Unit,
    onBind: (String) -> Unit,
    onRename: (BleBathDevice) -> Unit,
    onDelete: (BleBathDevice) -> Unit,
) {
    val t = LocalTokens.current
    Column {
        BathLimitSummary(controller) { onShowLimitEditorChange(true) }
        if (showLimitEditor) {
            Spacer(Modifier.height(12.dp))
            BathLimitEditor(controller) { onShowLimitEditorChange(false) }
        }
        Spacer(Modifier.height(14.dp))

        controller.loadError?.let { error ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    error, color = t.brickRed, fontSize = 13.sp,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    "重试", color = t.primary, fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .clickable { controller.load(force = true) }
                        .padding(4.dp),
                )
            }
            Spacer(Modifier.height(12.dp))
        }

        when {
            controller.isLoading && controller.devices.isEmpty() -> Text(
                "正在加载洗浴设备…", color = t.textSecondary, fontSize = 15.sp,
            )
            controller.devices.isEmpty() -> Text(
                "还没有绑定洗浴设备，输入设备显示的六位数字绑定后即可使用。",
                color = t.textSecondary, fontSize = 14.sp,
            )
            else -> {
                Text(
                    "当前设备", color = t.textSecondary, fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                )
                Spacer(Modifier.height(8.dp))
                controller.devices.forEachIndexed { index, device ->
                    if (index > 0) Spacer(Modifier.height(8.dp))
                    BathDeviceRow(
                        device = device,
                        enabled = !controller.isEditingDevice,
                        onConnect = { onConnect(device) },
                        onRename = { onRename(device) },
                        onDelete = { onDelete(device) },
                    )
                }
            }
        }

        Spacer(Modifier.height(14.dp))
        if (controller.devices.isNotEmpty() && !showAdd) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(t.primary.copy(alpha = 0.10f))
                    .clickable { onShowAddChange(true) }
                    .padding(vertical = 12.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    Icons.Filled.Add, contentDescription = null, tint = t.primary,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    "绑定新设备", color = t.primary, fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        } else {
            Text(
                "请输入设备显示区域的六位数字",
                color = t.textSecondary, fontSize = 13.sp,
            )
            Spacer(Modifier.height(10.dp))
            TermcodeBoxes(
                code = addCode,
                enabled = true,
                onCodeChange = onAddCodeChange,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(12.dp))
            PrimaryButton(
                text = "绑定并连接",
                enabled = addCode.length == 6,
                onClick = { onBind(addCode) },
            )
            if (controller.devices.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Text(
                    "收起", color = t.textTertiary, fontSize = 13.sp,
                    modifier = Modifier
                        .clickable { onShowAddChange(false) }
                        .padding(4.dp),
                )
            }
        }
    }
}

@Composable
private fun BathDeviceRow(
    device: BleBathDevice,
    enabled: Boolean,
    onConnect: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    val t = LocalTokens.current
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(t.background)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(36.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(t.waterBlue.copy(alpha = 0.12f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Filled.Bluetooth, contentDescription = null,
                    tint = t.waterBlue, modifier = Modifier.size(20.dp),
                )
            }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    device.displayName, color = t.textPrimary, fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    "终端码 ${device.termName}",
                    color = t.textTertiary, fontSize = 12.sp,
                )
            }
            Text(
                "连接", color = if (enabled) t.primary else t.textTertiary,
                fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .clickable(enabled = enabled) { onConnect() }
                    .padding(horizontal = 8.dp, vertical = 6.dp),
            )
        }
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "改备注", color = t.textTertiary, fontSize = 12.sp,
                modifier = Modifier
                    .clickable(enabled = enabled) { onRename() }
                    .padding(horizontal = 6.dp, vertical = 4.dp),
            )
            Text(
                "删除", color = t.brickRed, fontSize = 12.sp,
                modifier = Modifier
                    .clickable(enabled = enabled) { onDelete() }
                    .padding(horizontal = 6.dp, vertical = 4.dp),
            )
        }
    }
}

/** 限额摘要行：金额/时长 + 来源（本地/平台默认）+ 修改入口。 */
@Composable
private fun BathLimitSummary(
    controller: BleBathController,
    onEdit: () -> Unit,
) {
    val t = LocalTokens.current
    val limit = controller.effectiveLimit
    Row(verticalAlignment = Alignment.CenterVertically) {
        StatColumn(limit.fareYuanText, "单次限额", Modifier.weight(1f))
        StatColumn("${limit.maxTimeMinutes} 分钟", "单次时长", Modifier.weight(1f))
        Column(
            Modifier.weight(1f),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                if (controller.localLimit != null) "本地限额" else "平台默认",
                color = t.textPrimary, fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(3.dp))
            Text(
                "修改限额", color = t.primary, fontSize = 12.sp,
                modifier = Modifier.clickable { onEdit() }.padding(2.dp),
            )
        }
    }
}

/** 本地限额编辑：金额（元）/时长（分钟），保存到本机，不影响热水限额。 */
@Composable
private fun BathLimitEditor(
    controller: BleBathController,
    onDone: () -> Unit,
) {
    val t = LocalTokens.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    var fareText by remember {
        mutableStateOf("%.2f".format(controller.effectiveLimit.maxFareFen / 100.0))
    }
    var minutesText by remember {
        mutableStateOf("${controller.effectiveLimit.maxTimeMinutes}")
    }
    var errorText by remember { mutableStateOf<String?>(null) }

    fun dismissKeyboard() {
        focusManager.clearFocus()
        keyboardController?.hide()
    }

    Column {
        Text(
            "修改洗浴单次限额（保存在本机，与热水限额互不影响）",
            color = t.textSecondary, fontSize = 13.sp,
        )
        Spacer(Modifier.height(10.dp))
        Row {
            Column(Modifier.weight(1f)) {
                Text("金额（元）", color = t.textTertiary, fontSize = 12.sp)
                Spacer(Modifier.height(4.dp))
                YigeTextField(
                    value = fareText,
                    onValueChange = { fareText = decimalOnly(it) },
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
                    value = minutesText,
                    onValueChange = { minutesText = digitsOnly(it, 5) },
                    placeholder = "时长（分钟）",
                    textAlignCenter = true,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
        errorText?.let { error ->
            Spacer(Modifier.height(8.dp))
            Text(error, color = t.brickRed, fontSize = 13.sp)
        }
        Spacer(Modifier.height(10.dp))
        val fareFen = ((fareText.toDoubleOrNull() ?: 0.0) * 100).roundToInt()
        val minutes = minutesText.toIntOrNull() ?: 0
        Row {
            Box(
                Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(14.dp))
                    .background(t.background)
                    .clickable {
                        dismissKeyboard()
                        onDone()
                    }
                    .padding(vertical = 12.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text("取消", color = t.textSecondary, fontSize = 15.sp)
            }
            Spacer(Modifier.width(10.dp))
            PrimaryButton(
                text = "保存限额",
                enabled = fareFen > 0 && minutes > 0,
                modifier = Modifier.weight(1f),
                onClick = {
                    dismissKeyboard()
                    if (fareFen > 0xFFFF || minutes > 0xFFFF) {
                        errorText = "限额过大，请调小后重试"
                    } else if (
                        controller.saveLocalLimit(HotWaterLimit(fareFen, minutes))
                    ) {
                        onDone()
                    }
                },
            )
        }
    }
}

/** 已连接空闲：设备名 + 限额 + 开始使用 / 断开连接。 */
@Composable
private fun BathIdleView(
    controller: BleBathController,
    showLimitEditor: Boolean,
    onShowLimitEditorChange: (Boolean) -> Unit,
    onStart: () -> Unit,
    onDisconnect: () -> Unit,
) {
    val t = LocalTokens.current
    Column {
        Text(
            controller.connectedDeviceName, color = t.textPrimary, fontSize = 16.sp,
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            "终端码 ${controller.connectedTermCode} · 空闲中",
            color = t.textTertiary, fontSize = 12.sp,
        )
        Spacer(Modifier.height(12.dp))
        BathLimitSummary(controller) { onShowLimitEditorChange(true) }
        if (showLimitEditor) {
            Spacer(Modifier.height(12.dp))
            BathLimitEditor(controller) { onShowLimitEditorChange(false) }
        }
        Spacer(Modifier.height(14.dp))
        PrimaryButton(text = "开始使用", onClick = onStart)
        Spacer(Modifier.height(10.dp))
        Box(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(t.background)
                .clickable { onDisconnect() }
                .padding(vertical = 13.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text("断开连接", color = t.textSecondary, fontSize = 15.sp)
        }
        Spacer(Modifier.height(10.dp))
        Text(
            "开始后设备出水并按量扣费，到限额或限时自动停水",
            color = t.textTertiary, fontSize = 12.sp,
        )
    }
}

/** 使用中：当前消费金额 + 已用时长 + 结束用水。 */
@Composable
private fun BathUsingView(
    controller: BleBathController,
    onEnd: () -> Unit,
) {
    val t = LocalTokens.current
    val elapsedSeconds = if (controller.usageStartedAtMillis > 0) {
        rememberElapsedSeconds(controller.usageStartedAtMillis)
    } else {
        0L
    }
    Column {
        Text(
            controller.connectedDeviceName, color = t.textSecondary, fontSize = 14.sp,
        )
        Spacer(Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.Bottom) {
            Text(
                formatMoney(controller.amountFen / 100.0),
                color = t.textPrimary, fontSize = 40.sp, fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.width(10.dp))
            Text(
                "当前消费", color = t.textTertiary, fontSize = 12.sp,
                modifier = Modifier.padding(bottom = 8.dp),
            )
        }
        Spacer(Modifier.height(12.dp))
        Row {
            StatColumn(elapsedText(elapsedSeconds), "已用时长", Modifier.weight(1f))
            StatColumn(
                controller.effectiveLimit.fareYuanText, "单次限额",
                Modifier.weight(1f),
            )
            val balanceFen = controller.cardBalanceFen
            if (balanceFen != null) {
                StatColumn(
                    formatMoney(balanceFen / 100.0), "卡余额（开阀前）",
                    Modifier.weight(1f),
                )
            } else {
                StatColumn(
                    "${controller.effectiveLimit.maxTimeMinutes} 分钟", "单次时长",
                    Modifier.weight(1f),
                )
            }
        }
        if (controller.isContinue) {
            Spacer(Modifier.height(10.dp))
            Text(
                "这是上次未结束的用水，金额和时长已同步",
                color = t.textTertiary, fontSize = 12.sp,
            )
        }
        Spacer(Modifier.height(14.dp))
        Box(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(t.brickRed)
                .clickable { onEnd() }
                .padding(vertical = 14.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                "结束用水", color = Color.White, fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
            )
        }
        Spacer(Modifier.height(10.dp))
        Text(
            "到限额或限时会自动停水；结束时会上传消费记录并断开连接",
            color = t.textTertiary, fontSize = 12.sp,
        )
    }
}

/** 连接/下单/关阀等进行中状态。 */
@Composable
private fun BathBusyView(
    statusText: String,
    hint: String,
    actionText: String?,
    onAction: () -> Unit,
) {
    val t = LocalTokens.current
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Spacer(Modifier.height(6.dp))
        CircularProgressIndicator(
            color = t.primary, modifier = Modifier.size(28.dp), strokeWidth = 3.dp,
        )
        Spacer(Modifier.height(12.dp))
        Text(
            statusText.ifEmpty { "请稍等…" }, color = t.textPrimary, fontSize = 16.sp,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.height(4.dp))
        Text(hint, color = t.textTertiary, fontSize = 12.sp)
        if (actionText != null) {
            Spacer(Modifier.height(12.dp))
            Text(
                actionText, color = t.brickRed, fontSize = 15.sp,
                modifier = Modifier.clickable { onAction() }.padding(6.dp),
            )
        }
        Spacer(Modifier.height(6.dp))
    }
}

/**
 * 洗浴诊断日志查看：最近一次会话（持久化，重启后仍在），可复制/清除。
 * 内容只有命令/帧长/type/resultcode/retcode/断开状态码，
 * 不含 R1/R2 与任何凭据，可放心发给开发者排查。
 * 洗浴卡长按标题、卡底入口、账号页入口共用。
 */
@Composable
fun BleBathDiagnosticsDialog(
    controller: BleBathController,
    onDismiss: () -> Unit,
) {
    val t = LocalTokens.current
    val clipboard = LocalClipboardManager.current
    var copied by remember { mutableStateOf(false) }
    val logText = controller.diagnosticLog
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text("洗浴诊断日志", color = t.textPrimary, fontWeight = FontWeight.Bold)
        },
        text = {
            Column {
                Text(
                    "最近一次洗浴会话记录，不含密钥和凭据。",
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
                            logText.ifEmpty { "还没有记录，连接一次洗浴设备后这里会有日志。" },
                            color = t.textSecondary, fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.verticalScroll(rememberScrollState()),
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
                        controller.clearDiagnosticLog()
                        copied = false
                    },
                    enabled = logText.isNotEmpty(),
                ) {
                    Text("清除", color = t.brickRed)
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
