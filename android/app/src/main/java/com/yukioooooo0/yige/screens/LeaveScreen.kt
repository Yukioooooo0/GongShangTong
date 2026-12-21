package com.yukioooooo0.yige.screens

import android.content.res.Configuration
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccessTime
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Verified
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.yukioooooo0.yige.data.AppState
import com.yukioooooo0.yige.data.EliminateDetail
import com.yukioooooo0.yige.data.EliminateRecord
import com.yukioooooo0.yige.data.LeaveDetail
import com.yukioooooo0.yige.data.LeaveRecord
import com.yukioooooo0.yige.data.LeaveSubmission
import com.yukioooooo0.yige.data.userFacingMessage
import com.yukioooooo0.yige.ui.ConfirmAlert
import com.yukioooooo0.yige.ui.FieldLabel
import com.yukioooooo0.yige.ui.InfoAlert
import com.yukioooooo0.yige.ui.LocalTokens
import com.yukioooooo0.yige.ui.PrimaryButton
import com.yukioooooo0.yige.ui.StatusChip
import com.yukioooooo0.yige.ui.YigeCard
import com.yukioooooo0.yige.ui.YigeSegmented
import com.yukioooooo0.yige.ui.digitsOnly
import com.yukioooooo0.yige.ui.formatHours
import com.yukioooooo0.yige.ui.shortDate
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** 请假状态胶囊颜色：待审批/审批中琥珀、已通过主题色、被驳回砖红、已撤销灰（首页小条共用）。 */
@Composable
internal fun leaveStateColor(state: Int): Color {
    val t = LocalTokens.current
    return when (state) {
        -1, 0 -> t.amber
        1 -> t.textTertiary
        2 -> t.brickRed
        else -> t.primary
    }
}

/** 请假页（对齐 iOS LeaveView）：状态卡、待销假/销假审批中提醒、申请、审批中与历史列表、详情与销假。 */
@Composable
fun LeaveScreen(state: AppState) {
    // 同文件内导航状态切换，不引入 navigation 库。
    var selected by remember { mutableStateOf<LeaveRecord?>(null) }

    LaunchedEffect(Unit) { state.refreshLeave() }

    val record = selected
    if (record != null) {
        BackHandler { selected = null }
        LeaveDetailScreen(state, record, onBack = { selected = null })
    } else {
        LeaveListScreen(state, onOpenRecord = { selected = it })
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LeaveListScreen(state: AppState, onOpenRecord: (LeaveRecord) -> Unit) {
    val t = LocalTokens.current
    var showApply by remember { mutableStateOf(false) }

    val waitingEliminate = state.waitingEliminateRecords
    val pendingEliminate = state.pendingEliminateRecords
    val pendingRecords = state.leaveRecords.filter { it.isPending }
    val historyRecords = state.leaveRecords.filter { !it.isPending }
    val approvedCount = state.leaveRecords.count { it.state >= 3 }

    PullToRefreshBox(
        isRefreshing = state.isLoadingLeave,
        onRefresh = { state.refreshLeave() },
        modifier = Modifier.fillMaxSize().statusBarsPadding(),
    ) {
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item {
                Column {
                    Text(
                        state.leaveStudent?.className ?: "学生工作处",
                        color = t.textSecondary, fontSize = 15.sp,
                    )
                    Text(
                        "请假", color = t.textPrimary, fontSize = 34.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
            if (!state.hasLeaveCredential) {
                item {
                    YigeCard {
                        Column {
                            Icon(
                                Icons.Filled.Description, contentDescription = null,
                                tint = t.textTertiary, modifier = Modifier.size(32.dp),
                            )
                            Spacer(Modifier.height(10.dp))
                            Text(
                                "还没有添加请假账号", color = t.textPrimary, fontSize = 17.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Spacer(Modifier.height(6.dp))
                            Text(
                                "到首页右上角头像的账号页，添加请假平台的学号和密码，这里就能看请假记录、直接申请请假。",
                                color = t.textSecondary, fontSize = 15.sp,
                            )
                        }
                    }
                }
            } else {
                state.leaveError?.let { error ->
                    item { ErrorBanner(error) { state.refreshLeave() } }
                }
                // 状态卡：在校状态 + 本学期统计。
                item {
                    YigeCard {
                        Column {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    if (onLeaveNow(state.leaveRecords)) "请假中" else "在校 · 正常",
                                    color = t.textPrimary, fontSize = 17.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Spacer(Modifier.weight(1f))
                                if (state.isLoadingLeave) {
                                    CircularProgressIndicator(
                                        color = t.primary, modifier = Modifier.size(18.dp),
                                        strokeWidth = 2.dp,
                                    )
                                }
                            }
                            Spacer(Modifier.height(12.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                StatColumn(
                                    "${state.leaveRecords.size}", "本学期请假",
                                    Modifier.weight(1f), valueSize = 20,
                                )
                                Box(Modifier.width(1.dp).height(36.dp).background(t.hairline))
                                StatColumn(
                                    "$approvedCount", "已通过",
                                    Modifier.weight(1f), valueSize = 20,
                                )
                                Box(Modifier.width(1.dp).height(36.dp).background(t.hairline))
                                StatColumn(
                                    "${pendingRecords.size}", "审批中",
                                    Modifier.weight(1f), valueSize = 20,
                                )
                            }
                        }
                    }
                }
                // 待销假提醒卡（琥珀）：点记录进详情提交销假。
                if (waitingEliminate.isNotEmpty()) {
                    item {
                        EliminateReminderCard(
                            icon = Icons.Filled.Error,
                            title = "有 ${waitingEliminate.size} 条待销假",
                            chipText = "待销假",
                            hint = "返校后记得销假，点下面记录进详情提交。",
                            items = waitingEliminate,
                            onOpen = { onOpenRecord(leaveRecordFor(state, it)) },
                        )
                    }
                }
                // 销假审批中提醒卡（同款）：已提交等审批，通过后自动消失。
                if (pendingEliminate.isNotEmpty()) {
                    item {
                        EliminateReminderCard(
                            icon = Icons.Filled.AccessTime,
                            title = "有 ${pendingEliminate.size} 条销假审批中",
                            chipText = "销假审批中",
                            hint = "销假申请已提交，等待老师审批，通过后这里自动消失。",
                            items = pendingEliminate,
                            onOpen = { onOpenRecord(leaveRecordFor(state, it)) },
                        )
                    }
                }
                item {
                    PrimaryButton("申请请假") { showApply = true }
                }
                if (pendingRecords.isNotEmpty()) {
                    item { SectionTitle("审批中 · ${pendingRecords.size} 条") }
                    items(pendingRecords.size) { index ->
                        LeaveRecordRow(pendingRecords[index]) {
                            onOpenRecord(pendingRecords[index])
                        }
                    }
                }
                item { SectionTitle("记录 · 本学期") }
                if (historyRecords.isEmpty()) {
                    item {
                        YigeCard {
                            Text(
                                if (state.isLoadingLeave) "正在加载…" else "暂无请假记录",
                                color = t.textSecondary, fontSize = 15.sp,
                            )
                        }
                    }
                } else {
                    items(historyRecords.size) { index ->
                        LeaveRecordRow(historyRecords[index]) {
                            onOpenRecord(historyRecords[index])
                        }
                    }
                }
            }
        }
    }

    if (showApply) {
        ModalBottomSheet(
            onDismissRequest = { showApply = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = t.background,
        ) {
            LeaveApplySheet(state, onDismiss = { showApply = false })
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    val t = LocalTokens.current
    Text(
        text, color = t.textPrimary, fontSize = 17.sp, fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(top = 4.dp),
    )
}

@Composable
private fun EliminateReminderCard(
    icon: ImageVector,
    title: String,
    chipText: String,
    hint: String,
    items: List<EliminateRecord>,
    onOpen: (EliminateRecord) -> Unit,
) {
    val t = LocalTokens.current
    YigeCard {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(icon, contentDescription = null, tint = t.amber)
                Spacer(Modifier.width(8.dp))
                Text(
                    title, color = t.textPrimary, fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.weight(1f))
                StatusChip(chipText, t.amber)
            }
            Spacer(Modifier.height(8.dp))
            Text(hint, color = t.textSecondary, fontSize = 13.sp)
            items.forEach { item ->
                Spacer(Modifier.height(6.dp))
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable { onOpen(item) }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "${item.typeText} · ${shortDate(item.beginTime)} — ${shortDate(item.endTime)}",
                        color = t.textPrimary, fontSize = 15.sp,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(
                        Icons.Filled.ChevronRight, contentDescription = null,
                        tint = t.textTertiary, modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun LeaveRecordRow(record: LeaveRecord, onClick: () -> Unit) {
    val t = LocalTokens.current
    val subtitle = buildList {
        add("${shortDate(record.beginTime)} — ${shortDate(record.endTime)}")
        record.hours?.let { add(formatHours(it)) }
        if (record.gateType == 1) add("出校门")
    }.joinToString(" · ")
    YigeCard(onClick = onClick) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    "${record.typeText} · ${shortDate(record.beginTime)}",
                    color = t.textPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(3.dp))
                Text(subtitle, color = t.textTertiary, fontSize = 13.sp)
            }
            Spacer(Modifier.width(8.dp))
            StatusChip(record.stateText, leaveStateColor(record.state))
            Spacer(Modifier.width(4.dp))
            Icon(
                Icons.Filled.ChevronRight, contentDescription = null,
                tint = t.textTertiary, modifier = Modifier.size(18.dp),
            )
        }
    }
}

/** 销假提醒点进详情：优先用请假列表里的同一条，没有则用销假项拼一条已通过记录。 */
private fun leaveRecordFor(state: AppState, item: EliminateRecord): LeaveRecord =
    state.leaveRecords.firstOrNull { it.id == item.id } ?: LeaveRecord(
        id = item.id, type = item.type, state = 3, hours = item.hours,
        gateType = item.gateType, applyTime = item.applyTime,
        beginTime = item.beginTime, endTime = item.endTime,
    )

/** 有已通过且当前时间落在请假区间内，视为请假中。 */
private fun onLeaveNow(records: List<LeaveRecord>): Boolean {
    val format = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
    val now = System.currentTimeMillis()
    return records.any { record ->
        if (record.state < 3) return@any false
        val begin = runCatching { format.parse(record.beginTime)?.time }.getOrNull()
        val end = runCatching { format.parse(record.endTime)?.time }.getOrNull()
        begin != null && end != null && now in begin..end
    }
}

// ---- 申请请假弹层 ----

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LeaveApplySheet(state: AppState, onDismiss: () -> Unit) {
    val t = LocalTokens.current
    val scope = rememberCoroutineScope()

    var type by remember { mutableIntStateOf(1) }          // 1 事假 / 2 病假
    var gateType by remember { mutableIntStateOf(1) }      // 1 出校门 / 2 不出
    var startMillis by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var endMillis by remember {
        mutableLongStateOf(System.currentTimeMillis() + 8 * 3600 * 1000L)
    }
    var phone by remember { mutableStateOf("") }
    var parentKnown by remember { mutableIntStateOf(1) }   // 1 是 / 2 否
    var parentPhone by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    var submitting by remember { mutableStateOf(false) }
    var alertMessage by remember { mutableStateOf<String?>(null) }

    // 时间选择：先日期后时间；pickerFor 0=开始 1=结束，nonce 保证每次打开状态新鲜。
    var datePickerFor by remember { mutableStateOf<Int?>(null) }
    var timePickerFor by remember { mutableStateOf<Int?>(null) }
    var pickerNonce by remember { mutableIntStateOf(0) }

    Column(
        Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .imePadding()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp)
            .padding(bottom = 24.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "取消", color = t.textSecondary, fontSize = 16.sp,
                modifier = Modifier.clickable { onDismiss() }.padding(4.dp),
            )
            Spacer(Modifier.weight(1f))
            Text(
                "申请请假", color = t.textPrimary, fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.weight(1f))
            // 与左侧「取消」等宽占位，标题居中。
            Text("取消", color = Color.Transparent, fontSize = 16.sp, modifier = Modifier.padding(4.dp))
        }
        Spacer(Modifier.height(14.dp))

        FieldLabel("请假类型")
        Spacer(Modifier.height(8.dp))
        YigeSegmented(
            options = listOf("事假", "病假"),
            selectedIndex = type - 1,
            onSelect = { type = it + 1 },
        )
        Spacer(Modifier.height(14.dp))

        FieldLabel("是否出校门")
        Spacer(Modifier.height(8.dp))
        YigeSegmented(
            options = listOf("出校门", "不出校门"),
            selectedIndex = gateType - 1,
            onSelect = { gateType = it + 1 },
        )
        Spacer(Modifier.height(14.dp))

        YigeCard {
            Column {
                TimeRow("开始时间", startMillis) {
                    pickerNonce++
                    datePickerFor = 0
                }
                Spacer(Modifier.height(6.dp))
                Box(Modifier.fillMaxWidth().height(1.dp).background(t.hairline))
                Spacer(Modifier.height(6.dp))
                TimeRow("结束时间", endMillis) {
                    pickerNonce++
                    datePickerFor = 1
                }
            }
        }
        Spacer(Modifier.height(14.dp))

        YigeTextField(
            value = phone,
            onValueChange = { phone = digitsOnly(it) },
            placeholder = "联系电话",
            containerColor = t.card,
        )
        Spacer(Modifier.height(14.dp))

        FieldLabel("家长是否知晓")
        Spacer(Modifier.height(8.dp))
        YigeSegmented(
            options = listOf("是", "否"),
            selectedIndex = parentKnown - 1,
            onSelect = { parentKnown = it + 1 },
        )
        Spacer(Modifier.height(14.dp))

        YigeTextField(
            value = parentPhone,
            onValueChange = { parentPhone = digitsOnly(it) },
            placeholder = "家长电话",
            containerColor = t.card,
        )
        Spacer(Modifier.height(14.dp))

        Row(verticalAlignment = Alignment.CenterVertically) {
            FieldLabel("请假事由")
            Spacer(Modifier.weight(1f))
            Text(
                "${note.length}/150",
                color = if (note.length > 150) t.brickRed else t.textTertiary,
                fontSize = 12.sp,
            )
        }
        Spacer(Modifier.height(8.dp))
        YigeTextField(
            value = note,
            onValueChange = { note = it },
            placeholder = "请假事由",
            containerColor = t.card,
            singleLine = false,
            minLines = 4,
        )
        Spacer(Modifier.height(20.dp))

        PrimaryButton(
            text = if (submitting) "提交中…" else "提交请假",
            enabled = !submitting,
        ) {
            // 全部必填，逐项校验；失败保留表单内容，弹窗显示中文原因。
            val trimmedPhone = phone.trim()
            val trimmedParentPhone = parentPhone.trim()
            val trimmedNote = note.trim()
            alertMessage = when {
                trimmedPhone.isEmpty() -> "请填写联系电话"
                trimmedParentPhone.isEmpty() -> "请填写家长电话"
                trimmedNote.isEmpty() -> "请填写请假事由"
                trimmedNote.length > 150 -> "请假事由最多 150 字"
                endMillis <= startMillis -> "结束时间要晚于开始时间"
                else -> null
            }
            if (alertMessage == null) {
                submitting = true
                scope.launch {
                    try {
                        state.submitLeave(
                            LeaveSubmission(
                                type = type,
                                gateType = gateType,
                                phone = trimmedPhone,
                                startMillis = startMillis,
                                endMillis = endMillis,
                                parentKnown = parentKnown,
                                parentPhone = trimmedParentPhone,
                                note = trimmedNote,
                            ),
                        )
                        submitting = false
                        onDismiss()
                    } catch (e: Exception) {
                        submitting = false
                        alertMessage = e.userFacingMessage()
                    }
                }
            }
        }
    }

    // 日期/时间选择器强制中文 locale（按钮与月份文案）。
    val configuration = LocalConfiguration.current
    val zhConfiguration = remember(configuration) {
        Configuration(configuration).apply { setLocale(Locale.CHINA) }
    }
    CompositionLocalProvider(LocalConfiguration provides zhConfiguration) {
        datePickerFor?.let { target ->
            key(target, pickerNonce) {
                val current = if (target == 0) startMillis else endMillis
                val datePickerState = rememberDatePickerState(
                    initialSelectedDateMillis = utcMidnightMillis(current),
                )
                DatePickerDialog(
                    onDismissRequest = { datePickerFor = null },
                    confirmButton = {
                        TextButton(onClick = {
                            datePickerState.selectedDateMillis?.let { picked ->
                                val combined = combineDateWithTime(picked, current)
                                if (target == 0) startMillis = combined else endMillis = combined
                            }
                            datePickerFor = null
                            pickerNonce++
                            timePickerFor = target
                        }) { Text("确定", color = t.primary) }
                    },
                    dismissButton = {
                        TextButton(onClick = { datePickerFor = null }) {
                            Text("取消", color = t.textSecondary)
                        }
                    },
                ) {
                    DatePicker(state = datePickerState, showModeToggle = false)
                }
            }
        }
        timePickerFor?.let { target ->
            key(target, pickerNonce) {
                val current = if (target == 0) startMillis else endMillis
                val cal = Calendar.getInstance().apply { timeInMillis = current }
                val timePickerState = rememberTimePickerState(
                    initialHour = cal.get(Calendar.HOUR_OF_DAY),
                    initialMinute = cal.get(Calendar.MINUTE),
                    is24Hour = true,
                )
                androidx.compose.material3.AlertDialog(
                    onDismissRequest = { timePickerFor = null },
                    title = {
                        Text(
                            if (target == 0) "开始时间" else "结束时间",
                            color = t.textPrimary, fontWeight = FontWeight.Bold,
                        )
                    },
                    text = { TimePicker(state = timePickerState) },
                    confirmButton = {
                        TextButton(onClick = {
                            val updated = Calendar.getInstance().apply {
                                timeInMillis = current
                                set(Calendar.HOUR_OF_DAY, timePickerState.hour)
                                set(Calendar.MINUTE, timePickerState.minute)
                                set(Calendar.SECOND, 0)
                            }.timeInMillis
                            if (target == 0) startMillis = updated else endMillis = updated
                            timePickerFor = null
                        }) { Text("确定", color = t.primary) }
                    },
                    dismissButton = {
                        TextButton(onClick = { timePickerFor = null }) {
                            Text("取消", color = t.textSecondary)
                        }
                    },
                    containerColor = t.card,
                    shape = RoundedCornerShape(20.dp),
                )
            }
        }
    }

    alertMessage?.let { message ->
        InfoAlert(title = "提示", message = message, onDismiss = { alertMessage = null })
    }
}

@Composable
private fun TimeRow(label: String, millis: Long, onClick: () -> Unit) {
    val t = LocalTokens.current
    // 显示「2026年12月21日 02:43」。
    val text = SimpleDateFormat("yyyy年M月d日 HH:mm", Locale.CHINA).format(Date(millis))
    Row(
        Modifier.fillMaxWidth().clickable { onClick() }.padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = t.textPrimary, fontSize = 16.sp)
        Spacer(Modifier.weight(1f))
        Text(text, color = t.textSecondary, fontSize = 16.sp)
        Spacer(Modifier.width(4.dp))
        Icon(
            Icons.Filled.ChevronRight, contentDescription = null,
            tint = t.textTertiary, modifier = Modifier.size(18.dp),
        )
    }
}

/** 本地日期对应的 UTC 零点毫秒（Material3 DatePicker 的约定）。 */
private fun utcMidnightMillis(localMillis: Long): Long {
    val local = Calendar.getInstance().apply { timeInMillis = localMillis }
    return Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
        clear()
        set(
            local.get(Calendar.YEAR),
            local.get(Calendar.MONTH),
            local.get(Calendar.DAY_OF_MONTH),
        )
    }.timeInMillis
}

/** 把 DatePicker 选中的日期（UTC 零点）与原有时刻合并为本地毫秒。 */
private fun combineDateWithTime(dateUtcMillis: Long, baseMillis: Long): Long {
    val utc = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
        timeInMillis = dateUtcMillis
    }
    return Calendar.getInstance().apply {
        timeInMillis = baseMillis
        set(Calendar.YEAR, utc.get(Calendar.YEAR))
        set(Calendar.MONTH, utc.get(Calendar.MONTH))
        set(Calendar.DAY_OF_MONTH, utc.get(Calendar.DAY_OF_MONTH))
        set(Calendar.SECOND, 0)
    }.timeInMillis
}

// ---- 请假详情 ----

@Composable
private fun LeaveDetailScreen(state: AppState, record: LeaveRecord, onBack: () -> Unit) {
    val t = LocalTokens.current
    val scope = rememberCoroutineScope()

    var detail by remember(record.id) { mutableStateOf<LeaveDetail?>(null) }
    var eliminate by remember(record.id) { mutableStateOf<EliminateDetail?>(null) }
    var loadError by remember(record.id) { mutableStateOf<String?>(null) }
    var showRevokeConfirm by remember { mutableStateOf(false) }
    var showEliminateConfirm by remember { mutableStateOf(false) }
    var showEliminateRevokeConfirm by remember { mutableStateOf(false) }
    var revoking by remember { mutableStateOf(false) }
    var eliminateBusy by remember { mutableStateOf(false) }
    var alertMessage by remember { mutableStateOf<String?>(null) }

    suspend fun loadEliminate() {
        // 拉销假详情：待销假走等待接口，已提交走详情接口；失败不挡请假详情展示。
        val waiting = state.eliminateRecordFor(record.id)?.isWaiting ?: true
        eliminate = runCatching { state.eliminateDetail(record.id, waiting) }.getOrNull()
    }

    LaunchedEffect(record.id) {
        try {
            val loaded = state.leaveDetail(record.id)
            detail = loaded
            if (loaded.state >= 3) loadEliminate()
        } catch (e: Exception) {
            loadError = e.userFacingMessage()
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                Icons.Filled.ArrowBack, contentDescription = "返回",
                tint = t.primary,
                modifier = Modifier.size(28.dp).clickable { onBack() }.padding(2.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                "请假详情", color = t.textPrimary, fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }

        // 头部卡
        YigeCard {
            Row(verticalAlignment = Alignment.Top) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "${record.typeText} · ${record.stateText}",
                        color = t.textPrimary, fontSize = 20.sp, fontWeight = FontWeight.Bold,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "${record.beginTime} — ${record.endTime}",
                        color = t.textSecondary, fontSize = 13.sp,
                    )
                }
                Spacer(Modifier.width(8.dp))
                StatusChip(record.stateText, leaveStateColor(record.state))
            }
        }

        val loadedDetail = detail
        when {
            loadedDetail != null -> {
                YigeCard {
                    Column {
                        DetailRow("提交人", loadedDetail.submitter)
                        DetailRow("请假类型", loadedDetail.typeText)
                        DetailRow(
                            "是否出校门",
                            if (loadedDetail.gateType == 1) "出校门" else "不出校门",
                        )
                        loadedDetail.hours?.let { DetailRow("请假时长", formatHours(it)) }
                        DetailRow("开始时间", loadedDetail.beginTime)
                        DetailRow("结束时间", loadedDetail.endTime)
                        DetailRow("提交时间", loadedDetail.applyTime)
                        DetailRow("联系电话", loadedDetail.phone)
                        DetailRow(
                            "家长是否知晓",
                            if (loadedDetail.parentKnown == 1) "是" else "否",
                        )
                        DetailRow("家长电话", loadedDetail.parentPhone)
                        DetailRow("请假事由", loadedDetail.reason)
                        loadedDetail.approver?.let { DetailRow("审批人", it) }
                        loadedDetail.approveTime?.let { DetailRow("审批时间", it) }
                    }
                }
                if (loadedDetail.state >= 3) {
                    CancellationCard(
                        state = state,
                        record = record,
                        eliminate = eliminate,
                        busy = eliminateBusy,
                        onSubmitClick = { showEliminateConfirm = true },
                        onRevokeClick = { showEliminateRevokeConfirm = true },
                    )
                }
                if (loadedDetail.state == 0) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .background(t.card)
                            .border(1.dp, t.hairline, RoundedCornerShape(16.dp))
                            .clickable(enabled = !revoking) { showRevokeConfirm = true }
                            .padding(vertical = 15.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            if (revoking) "撤销中…" else "撤销申请",
                            color = t.brickRed, fontSize = 16.sp, fontWeight = FontWeight.Bold,
                        )
                    }
                }
            }
            loadError != null -> YigeCard {
                Text(loadError ?: "", color = t.brickRed, fontSize = 14.sp)
            }
            else -> Box(
                Modifier.fillMaxWidth().padding(vertical = 24.dp),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(color = t.primary)
            }
        }
    }

    if (showRevokeConfirm) {
        ConfirmAlert(
            title = "撤销这条请假申请？",
            message = "撤销后这条请假申请作废，如需请假要重新申请。",
            confirmText = "撤销申请",
            destructive = true,
            onConfirm = {
                showRevokeConfirm = false
                revoking = true
                scope.launch {
                    try {
                        state.revokeLeave(record.id)
                        revoking = false
                        onBack()
                    } catch (e: Exception) {
                        revoking = false
                        alertMessage = e.userFacingMessage()
                    }
                }
            },
            onDismiss = { showRevokeConfirm = false },
        )
    }

    val elimState = eliminate?.state ?: state.eliminateRecordFor(record.id)?.state
    if (showEliminateConfirm) {
        ConfirmAlert(
            title = if (elimState == 1 || elimState == 2) {
                "再次提交销假申请？"
            } else {
                "提交销假申请？"
            },
            message = "提交后等待老师审批销假。",
            confirmText = "提交销假",
            onConfirm = {
                showEliminateConfirm = false
                eliminateBusy = true
                scope.launch {
                    try {
                        if (elimState == 1 || elimState == 2) {
                            // 再次提交要 xjid，先取销假详情拿到。
                            var xjid = eliminate?.xjid
                            if (xjid == null) {
                                val fetched = state.eliminateDetail(record.id, waiting = false)
                                eliminate = fetched
                                xjid = fetched.xjid
                            }
                            if (xjid == null) {
                                alertMessage = "没拿到销假编号，请下拉刷新后重试"
                            } else {
                                state.resubmitEliminate(xjid, record.id)
                                loadEliminate()
                            }
                        } else {
                            state.submitEliminate(record.id)
                            loadEliminate()
                        }
                    } catch (e: Exception) {
                        alertMessage = e.userFacingMessage()
                    } finally {
                        eliminateBusy = false
                    }
                }
            },
            onDismiss = { showEliminateConfirm = false },
        )
    }
    if (showEliminateRevokeConfirm) {
        ConfirmAlert(
            title = "撤销这条销假申请？",
            message = "撤销后可重新提交销假。",
            confirmText = "撤销销假",
            destructive = true,
            onConfirm = {
                showEliminateRevokeConfirm = false
                eliminateBusy = true
                scope.launch {
                    try {
                        var xjid = eliminate?.xjid
                        if (xjid == null) {
                            val fetched = state.eliminateDetail(record.id, waiting = false)
                            eliminate = fetched
                            xjid = fetched.xjid
                        }
                        if (xjid == null) {
                            alertMessage = "没拿到销假编号，请下拉刷新后重试"
                        } else {
                            state.revokeEliminate(xjid)
                            loadEliminate()
                        }
                    } catch (e: Exception) {
                        alertMessage = e.userFacingMessage()
                    } finally {
                        eliminateBusy = false
                    }
                }
            },
            onDismiss = { showEliminateRevokeConfirm = false },
        )
    }
    alertMessage?.let { message ->
        InfoAlert(title = "提示", message = message, onDismiss = { alertMessage = null })
    }
}

@Composable
private fun DetailRow(label: String, value: String) {
    val t = LocalTokens.current
    Row(
        Modifier.fillMaxWidth().padding(vertical = 9.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Text(label, color = t.textSecondary, fontSize = 15.sp, modifier = Modifier.width(92.dp))
        Spacer(Modifier.width(12.dp))
        Text(
            value.ifEmpty { "—" }, color = t.textPrimary, fontSize = 15.sp,
            modifier = Modifier.weight(1f),
        )
    }
}

/** 销假卡：按销假状态显示待销假/待审批/已撤销/被驳回/已销假与对应操作。 */
@Composable
private fun CancellationCard(
    state: AppState,
    record: LeaveRecord,
    eliminate: EliminateDetail?,
    busy: Boolean,
    onSubmitClick: () -> Unit,
    onRevokeClick: () -> Unit,
) {
    val t = LocalTokens.current
    val elimState = eliminate?.state ?: state.eliminateRecordFor(record.id)?.state
    val (stateText, hint) = when (elimState) {
        null -> "待销假" to "请假已通过，返校后提交销假"
        0 -> "销假待审批" to "销假申请已提交，等待审批"
        1 -> "销假已撤销" to "销假申请已撤销，可再次提交"
        2 -> "销假被驳回" to "销假申请被驳回，可再次提交"
        else -> "已销假" to "销假已完成"
    }
    val color = when (elimState) {
        null, 0 -> t.amber
        1 -> t.textTertiary
        2 -> t.brickRed
        else -> t.primary
    }
    YigeCard {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Filled.Verified, contentDescription = null, tint = color,
                    modifier = Modifier.width(22.dp),
                )
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        "销假", color = t.textPrimary, fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(hint, color = t.textSecondary, fontSize = 13.sp)
                }
                Spacer(Modifier.width(8.dp))
                StatusChip(stateText, color)
            }
            eliminate?.approver?.let { approver ->
                Spacer(Modifier.height(10.dp))
                Text(
                    "销假审批人 $approver" +
                        (eliminate.approveTime?.let { " · $it" } ?: ""),
                    color = t.textTertiary, fontSize = 13.sp,
                )
            }
            when (elimState) {
                null -> {
                    Spacer(Modifier.height(12.dp))
                    PrimaryButton(
                        text = if (busy) "提交中…" else "提交销假",
                        enabled = !busy,
                        onClick = onSubmitClick,
                    )
                }
                0 -> {
                    Spacer(Modifier.height(12.dp))
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(t.brickRed.copy(alpha = 0.1f))
                            .clickable(enabled = !busy) { onRevokeClick() }
                            .padding(vertical = 12.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            if (busy) "撤销中…" else "撤销销假申请",
                            color = t.brickRed, fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
                1, 2 -> {
                    Spacer(Modifier.height(12.dp))
                    PrimaryButton(
                        text = if (busy) "提交中…" else "再次提交销假",
                        enabled = !busy,
                        onClick = onSubmitClick,
                    )
                }
                else -> Unit // 已销假：只显示审批人/时间，无操作。
            }
        }
    }
}
