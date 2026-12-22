package com.yukioooooo0.yige.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material.icons.filled.WaterDrop
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.yukioooooo0.yige.data.AppState
import com.yukioooooo0.yige.data.LeaveRecord
import com.yukioooooo0.yige.ui.LocalTokens
import com.yukioooooo0.yige.ui.LoginPromptCard
import com.yukioooooo0.yige.ui.StatusChip
import com.yukioooooo0.yige.ui.YigeCard
import com.yukioooooo0.yige.ui.formatMoney
import com.yukioooooo0.yige.ui.shortDate
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

// ---- 各屏共用的小组件（同包 internal，避免重复定义）----

/** 错误横幅：中文文案 + 重试（首页/生活/请假共用）。 */
@Composable
internal fun ErrorBanner(message: String, onRetry: () -> Unit) {
    val t = LocalTokens.current
    YigeCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Filled.WarningAmber, contentDescription = null, tint = t.brickRed)
            Spacer(Modifier.width(10.dp))
            Text(
                message, color = t.textPrimary, fontSize = 14.sp,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(10.dp))
            Text(
                "重试", color = t.primary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.clickable { onRetry() }.padding(4.dp),
            )
        }
    }
}

/** 统计列：大数字 + 小标签（生活/热水/请假共用）。 */
@Composable
internal fun StatColumn(
    value: String,
    label: String,
    modifier: Modifier = Modifier,
    valueSize: Int = 17,
) {
    val t = LocalTokens.current
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, color = t.textPrimary, fontSize = valueSize.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(3.dp))
        Text(label, color = t.textTertiary, fontSize = 12.sp)
    }
}

/**
 * 统一输入框：普通键盘（可自由切换输入法，不强制九宫格）、无键盘完成按钮。
 * 数字过滤由调用方在 onValueChange 里用 digitsOnly 完成。
 */
@Composable
internal fun YigeTextField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    containerColor: Color? = null,
    singleLine: Boolean = true,
    minLines: Int = 1,
    keyboardType: KeyboardType = KeyboardType.Text,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    textAlignCenter: Boolean = false,
    fontSize: Int = 16,
    fontWeight: FontWeight = FontWeight.Normal,
) {
    val t = LocalTokens.current
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        placeholder = { Text(placeholder, color = t.textTertiary, fontSize = fontSize.sp) },
        modifier = modifier.fillMaxWidth(),
        singleLine = singleLine,
        minLines = minLines,
        shape = RoundedCornerShape(14.dp),
        textStyle = androidx.compose.ui.text.TextStyle(
            color = t.textPrimary,
            fontSize = fontSize.sp,
            fontWeight = fontWeight,
            textAlign = if (textAlignCenter) {
                androidx.compose.ui.text.style.TextAlign.Center
            } else {
                androidx.compose.ui.text.style.TextAlign.Start
            },
        ),
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType, autoCorrect = false),
        visualTransformation = visualTransformation,
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = t.primary,
            unfocusedBorderColor = t.hairline,
            focusedContainerColor = containerColor ?: t.background,
            unfocusedContainerColor = containerColor ?: t.background,
            cursorColor = t.primary,
        ),
    )
}

/** 首页（对齐 iOS TodayView）：日期小字 + 余额 + 头像、周格、生活卡、热水折叠行、请假小条、日脊占位。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(state: AppState, onOpenAccount: () -> Unit, onLogin: () -> Unit) {
    val t = LocalTokens.current
    var showRecharge by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { state.loadHotWater() }
    // 在组合顶层读取状态，保证变化触发重组（LazyColumn DSL 内的读取不一定被追踪）。
    val loggedIn = state.isLoggedIn
    val errorMessage = state.errorMessage
    val leaveNotice = homeLeaveNotice(state.leaveRecords)

    PullToRefreshBox(
        isRefreshing = state.isRefreshing || state.isLoadingHotWater || state.isLoadingLeave,
        onRefresh = {
            state.refresh()
            state.loadHotWater()
            state.refreshLeave()
        },
        modifier = Modifier.fillMaxSize().statusBarsPadding(),
    ) {
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item { HomeHeader(state, onOpenAccount) { showRecharge = true } }
            item { WeekStrip() }
            if (loggedIn) {
                errorMessage?.let { error ->
                    item { ErrorBanner(error) { state.refresh() } }
                }
                item { LifeStrip(state) }
                item { HotWaterCard(state, collapsible = true) }
            } else {
                item {
                    LoginPromptCard(
                        title = if (state.sessionExpired) "登录已失效" else "尚未登录完美校园",
                        message = if (state.sessionExpired) {
                            "登录已失效，请重新登录后查看。"
                        } else {
                            "登录后这里会显示宿舍水电余额与热水状态。"
                        },
                        onLogin = onLogin,
                        buttonText = if (state.sessionExpired) "重新登录" else "登录完美校园",
                    )
                }
            }
            // 请假通知条只在有符合条件的申请时出现（无则整条不显示，不占间距）。
            leaveNotice?.let { record ->
                item { LeaveStrip(record) }
            }
            item { TimelinePlaceholder() }
        }
    }

    // 校园卡充值（跳转版）：未登录不显示入口，登录失效时自动收起；
    // 点击先居中确认，再打开官方完美校园充值页。
    // 登录失效时清掉待弹的确认，免得重新登录后突然弹窗。
    LaunchedEffect(loggedIn) { if (!loggedIn) showRecharge = false }
    RechargeJumpDialogs(
        state = state,
        showConfirm = showRecharge && loggedIn,
        onDismiss = { showRecharge = false },
    )
}

@Composable
private fun HomeHeader(
    state: AppState,
    onOpenAccount: () -> Unit,
    onRecharge: () -> Unit,
) {
    val t = LocalTokens.current
    val dateText = SimpleDateFormat("M月d日 EEEE", Locale.CHINA).format(Date())
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(dateText, color = t.textSecondary, fontSize = 15.sp)
        Spacer(Modifier.weight(1f))
        if (state.isLoggedIn) {
            state.balance?.let { balance ->
                Text(
                    formatMoney(balance.total), color = t.textSecondary,
                    fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.width(8.dp))
            }
            // 余额旁充值入口（未登录不显示）。
            Box(
                Modifier
                    .clip(RoundedCornerShape(50))
                    .background(t.primary)
                    .clickable { onRecharge() }
                    .padding(horizontal = 12.dp, vertical = 5.dp),
            ) {
                Text(
                    "充值", color = t.onPrimary, fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            Spacer(Modifier.width(10.dp))
        }
        // 头像只在首页右上角：已登录姓名首字主题色底，未登录人形图标。
        val account = state.account
        if (account != null) {
            Box(
                Modifier
                    .size(38.dp)
                    .clip(CircleShape)
                    .background(t.primary)
                    .clickable { onOpenAccount() },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    account.name.take(1).ifEmpty { "格" },
                    color = t.onPrimary, fontSize = 17.sp, fontWeight = FontWeight.SemiBold,
                )
            }
        } else {
            Icon(
                Icons.Filled.AccountCircle, contentDescription = "账号",
                tint = t.textSecondary,
                modifier = Modifier.size(38.dp).clickable { onOpenAccount() },
            )
        }
    }
}

/** 周格：7 格周条（周一起），今天整格主题色填充。 */
@Composable
private fun WeekStrip() {
    val t = LocalTokens.current
    val cal = Calendar.getInstance()
    val todayDayOfMonth = cal.get(Calendar.DAY_OF_MONTH)
    // Calendar.DAY_OF_WEEK: 1=周日 … 7=周六；换算到周一的偏移。
    val offsetToMonday = (cal.get(Calendar.DAY_OF_WEEK) + 5) % 7
    cal.add(Calendar.DAY_OF_MONTH, -offsetToMonday)
    val names = listOf("一", "二", "三", "四", "五", "六", "日")
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (i in 0 until 7) {
            val day = cal.get(Calendar.DAY_OF_MONTH)
            val isToday = i == offsetToMonday && day == todayDayOfMonth
            Column(
                Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (isToday) t.primary else t.card)
                    .border(1.dp, t.hairline, RoundedCornerShape(12.dp))
                    .padding(vertical = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    names[i], fontSize = 11.sp,
                    color = if (isToday) t.onPrimary else t.textSecondary,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    "$day", fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                    color = if (isToday) t.onPrimary else t.textSecondary,
                )
            }
            cal.add(Calendar.DAY_OF_MONTH, 1)
        }
    }
}

/** 生活小条：房间 + 电费度数 / 水费吨数，偏低时琥珀胶囊。 */
@Composable
private fun LifeStrip(state: AppState) {
    val t = LocalTokens.current
    YigeCard {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "生活", color = t.textPrimary, fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                state.elec?.let { elec ->
                    Spacer(Modifier.width(8.dp))
                    Text(elec.roomShort, color = t.textTertiary, fontSize = 13.sp)
                }
                Spacer(Modifier.weight(1f))
                if (state.isRefreshing) {
                    CircularProgressIndicator(
                        color = t.primary, modifier = Modifier.size(18.dp), strokeWidth = 2.dp,
                    )
                }
            }
            val elec = state.elec
            if (elec != null) {
                elec.electricity?.let { meter ->
                    Spacer(Modifier.height(10.dp))
                    MeterRow(
                        Icons.Filled.Bolt, "电费", "%.1f 度".format(meter.remaining),
                        low = (meter.estimatedDays ?: 99.0) < 3, color = t.amber,
                    )
                }
                elec.roomWaterMeter?.let { meter ->
                    Spacer(Modifier.height(10.dp))
                    MeterRow(
                        Icons.Filled.WaterDrop, "水费", "%.1f 吨".format(meter.remaining),
                        low = (meter.estimatedDays ?: 99.0) < 3, color = t.waterBlue,
                    )
                }
            } else {
                Spacer(Modifier.height(6.dp))
                Text(
                    if (state.isRefreshing) "正在加载…" else "暂无水电数据，下拉刷新",
                    color = t.textSecondary, fontSize = 15.sp,
                    modifier = Modifier.padding(vertical = 6.dp),
                )
            }
        }
    }
}

@Composable
private fun MeterRow(icon: ImageVector, title: String, value: String, low: Boolean, color: Color) {
    val t = LocalTokens.current
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, contentDescription = null, tint = color, modifier = Modifier.width(22.dp))
        Spacer(Modifier.width(10.dp))
        Text(title, color = t.textSecondary, fontSize = 15.sp)
        Spacer(Modifier.weight(1f))
        if (low) {
            StatusChip("偏低", t.amber)
            Spacer(Modifier.width(8.dp))
        }
        Text(value, color = t.textPrimary, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
    }
}

/**
 * 首页请假通知条要显示的那一条：只认最近 7 天内、已同意（已通过）且还没到期
 * （结束时间未过）的申请；已撤销/被驳回/审批中/已过期都不显示，无符合的整条不出现。
 * 「最近 7 天」按请假区间与 [现在-7天, 现在+7天] 相交算（结合未到期，等价于
 * 开始时间不晚于 7 天后且结束时间未过）：正在请假中的、7 天内开始的都显示，
 * 更远的将来请假临近时再出现。多条符合时取开始最早的一条（进行中的优先于将来的）。
 * 时间解析不出的记录无法确认未到期，不显示。请假页列表不受此过滤影响。
 */
private fun homeLeaveNotice(records: List<LeaveRecord>): LeaveRecord? {
    val now = System.currentTimeMillis()
    val windowEnd = now + 7L * 24 * 60 * 60 * 1000
    return records
        .filter { it.isApproved }
        .mapNotNull { record ->
            val begin = parseLeaveMillis(record.beginTime) ?: return@mapNotNull null
            val end = parseLeaveMillis(record.endTime) ?: return@mapNotNull null
            if (end > now && begin <= windowEnd) record to begin else null
        }
        .minByOrNull { it.second }
        ?.first
}

/** 请假时间 "yyyy-MM-dd HH:mm:ss"（容忍无秒/只有日期）；解析不出返回 null。 */
private fun parseLeaveMillis(text: String): Long? {
    for (pattern in listOf("yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd HH:mm", "yyyy-MM-dd")) {
        val format = SimpleDateFormat(pattern, Locale.US)
        format.isLenient = false
        val parsed = runCatching { format.parse(text)?.time }.getOrNull()
        if (parsed != null) return parsed
    }
    return null
}

/** 请假通知条：只显示 homeLeaveNotice 选出的那一条已通过、未到期的申请。 */
@Composable
private fun LeaveStrip(record: LeaveRecord) {
    val t = LocalTokens.current
    YigeCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                Icons.Filled.Description, contentDescription = null, tint = t.primary,
                modifier = Modifier.width(22.dp),
            )
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    "请假", color = t.textPrimary, fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    "${record.typeText} · ${shortDate(record.beginTime)} — " +
                        shortDate(record.endTime),
                    color = t.textSecondary, fontSize = 13.sp,
                )
            }
            Spacer(Modifier.width(8.dp))
            StatusChip(record.stateText, leaveStateColor(record.state))
        }
    }
}

/** 日脊时间轴占位：课表接入后在此串起全天课程。 */
@Composable
private fun TimelinePlaceholder() {
    val t = LocalTokens.current
    val timeText = SimpleDateFormat("HH:mm", Locale.CHINA).format(Date())
    YigeCard {
        Column {
            Text(
                "今天的一天", color = t.textPrimary, fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(10.dp))
            Row {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.padding(top = 4.dp),
                ) {
                    Box(Modifier.size(9.dp).clip(CircleShape).background(t.primary))
                    Box(Modifier.width(2.dp).height(44.dp).background(t.hairline))
                    Box(
                        Modifier.size(9.dp).clip(CircleShape)
                            .border(1.5.dp, t.textTertiary, CircleShape),
                    )
                }
                Spacer(Modifier.width(12.dp))
                Column {
                    Text(
                        "现在 $timeText", color = t.textPrimary, fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(22.dp))
                    Text(
                        "课表接入后，这里会串起全天课程",
                        color = t.textTertiary, fontSize = 13.sp,
                    )
                }
            }
        }
    }
}
