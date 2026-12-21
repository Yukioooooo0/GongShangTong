package com.yukioooooo0.yige.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.CreditCard
import androidx.compose.material.icons.filled.LocalCafe
import androidx.compose.material.icons.filled.WaterDrop
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.yukioooooo0.yige.data.AppState
import com.yukioooooo0.yige.data.DrinkingWater
import com.yukioooooo0.yige.data.Meter
import com.yukioooooo0.yige.ui.LocalTokens
import com.yukioooooo0.yige.ui.LoginPromptCard
import com.yukioooooo0.yige.ui.StatusChip
import com.yukioooooo0.yige.ui.YigeCard
import com.yukioooooo0.yige.ui.formatMoney

/** 生活页（对齐 iOS LifeView）：电费/水费大卡、饮用水、热水完整卡、校园卡余额。无 7 天用电图表。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LifeScreen(state: AppState, onLogin: () -> Unit) {
    val t = LocalTokens.current
    // 在组合顶层读取状态，保证变化触发重组（LazyColumn DSL 内的读取不一定被追踪）。
    val loggedIn = state.isLoggedIn
    val errorMessage = state.errorMessage
    val elec = state.elec
    val drinkingWater = state.drinkingWater
    val balance = state.balance
    PullToRefreshBox(
        isRefreshing = state.isRefreshing || state.isLoadingHotWater,
        onRefresh = {
            state.refresh()
            state.loadHotWater()
        },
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
                        state.elec?.roomShort ?: "宿舍水电",
                        color = t.textSecondary, fontSize = 15.sp,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "生活", color = t.textPrimary, fontSize = 34.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        Spacer(Modifier.weight(1f))
                        if (state.isRefreshing) {
                            CircularProgressIndicator(
                                color = t.primary, modifier = Modifier.size(22.dp),
                                strokeWidth = 2.dp,
                            )
                        }
                    }
                }
            }
            if (!loggedIn) {
                item {
                    LoginPromptCard(
                        title = "尚未登录完美校园",
                        message = "登录后这里会显示电费、水费、饮用水与校园卡余额。",
                        onLogin = onLogin,
                    )
                }
            } else {
                errorMessage?.let { error ->
                    item { ErrorBanner(error) { state.refresh() } }
                }
                if (elec != null) {
                    elec.electricity?.let { meter ->
                        item {
                            MeterCard(meter, "电费", Icons.Filled.Bolt, "度", t.amber)
                        }
                    }
                    elec.roomWaterMeter?.let { meter ->
                        item {
                            MeterCard(meter, "水费", Icons.Filled.WaterDrop, "吨", t.waterBlue)
                        }
                    }
                } else if (!state.isRefreshing) {
                    item {
                        YigeCard {
                            Text(
                                "暂无水电数据，下拉刷新",
                                color = t.textSecondary, fontSize = 15.sp,
                            )
                        }
                    }
                }
                drinkingWater?.let { water ->
                    item { DrinkingCard(water) }
                }
                item { HotWaterCard(state, collapsible = false) }
                balance?.let { balance ->
                    item {
                        YigeCard {
                            Column {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(
                                        Icons.Filled.CreditCard, contentDescription = null,
                                        tint = t.primary,
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        "校园卡余额", color = t.textPrimary, fontSize = 17.sp,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Spacer(Modifier.weight(1f))
                                    if (balance.total < 10) {
                                        StatusChip("余额偏低", t.amber)
                                    }
                                }
                                Spacer(Modifier.height(10.dp))
                                Text(
                                    formatMoney(balance.total), color = t.textPrimary,
                                    fontSize = 34.sp, fontWeight = FontWeight.Bold,
                                )
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    "主账户 ${formatMoney(balance.mainFare)} · " +
                                        "补助 ${formatMoney(balance.subsidyFare)}",
                                    color = t.textSecondary, fontSize = 13.sp,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 电费/水费大卡：大号数字 + ≈¥ + 20 格刻度条 + 今日/本月/预计可用 + 充足胶囊。 */
@Composable
private fun MeterCard(meter: Meter, title: String, icon: ImageVector, unit: String, color: Color) {
    val t = LocalTokens.current
    val low = (meter.estimatedDays ?: 99.0) < 3
    // 刻度比例：剩余 / 累计购买量，钳制 0..1。
    val fraction = if (meter.totalBuy > 0) {
        (meter.remaining / meter.totalBuy).coerceIn(0.0, 1.0)
    } else {
        0.0
    }
    YigeCard {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(icon, contentDescription = null, tint = color)
                Spacer(Modifier.width(8.dp))
                Text(
                    title, color = t.textPrimary, fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.width(8.dp))
                Text(meter.name, color = t.textTertiary, fontSize = 13.sp)
                Spacer(Modifier.weight(1f))
                StatusChip(if (low) "余额偏低" else "充足", if (low) t.amber else t.primary)
            }
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.Bottom) {
                Text(
                    "%.2f".format(meter.remaining), color = t.textPrimary,
                    fontSize = 40.sp, fontWeight = FontWeight.Bold,
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    unit, color = t.textSecondary, fontSize = 15.sp,
                    modifier = Modifier.padding(bottom = 7.dp),
                )
                Spacer(Modifier.weight(1f))
                Text(
                    "≈ ${formatMoney(meter.remaining * meter.price)}",
                    color = t.textSecondary, fontSize = 15.sp,
                    modifier = Modifier.padding(bottom = 7.dp),
                )
            }
            Spacer(Modifier.height(10.dp))
            MeterScale(fraction, color)
            Spacer(Modifier.height(10.dp))
            Row {
                Text(
                    buildString {
                        append("今日已用 %.1f %s".format(meter.todayUse, unit))
                        meter.monthUse?.let { append(" · 本月 %.1f %s".format(it, unit)) }
                    },
                    color = t.textSecondary, fontSize = 13.sp,
                )
                Spacer(Modifier.weight(1f))
                meter.estimatedDays?.let { days ->
                    Text(
                        "预计可用 %.1f 天".format(days),
                        color = if (low) t.amber else t.textSecondary, fontSize = 13.sp,
                    )
                }
            }
        }
    }
}

/** 20 格电表刻度条。 */
@Composable
private fun MeterScale(fraction: Double, color: Color) {
    Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        for (i in 0 until 20) {
            Box(
                Modifier
                    .weight(1f)
                    .height(14.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(if (i / 20.0 < fraction) color else color.copy(alpha = 0.15f)),
            )
        }
    }
}

/** 饮用水卡：今日/本月升数、次数、消费 + 最近 5 条明细。 */
@Composable
private fun DrinkingCard(water: DrinkingWater) {
    val t = LocalTokens.current
    YigeCard {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.LocalCafe, contentDescription = null, tint = t.waterBlue)
                Spacer(Modifier.width(8.dp))
                Text(
                    "饮用水", color = t.textPrimary, fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.weight(1f))
                Text(water.month, color = t.textTertiary, fontSize = 13.sp)
            }
            Spacer(Modifier.height(10.dp))
            Row {
                StatColumn("%.1f L".format(water.todayLiters), "今日", Modifier.weight(1f))
                StatColumn("%.1f L".format(water.monthLiters), "本月", Modifier.weight(1f))
                StatColumn("${water.monthCount} 次", "本月次数", Modifier.weight(1f))
                StatColumn(formatMoney(water.monthFare), "本月消费", Modifier.weight(1f))
            }
            if (water.timedCount > 0) {
                Spacer(Modifier.height(8.dp))
                Text(
                    "含 ${water.timedCount} 条计时计费记录（不计入升数）",
                    color = t.textTertiary, fontSize = 12.sp,
                )
            }
            // 最近记录明细：今日升数由哪几次接水累加，一眼可核对。
            val recent = water.records.sortedByDescending { it.time }.take(5)
            if (recent.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                HorizontalDivider(color = t.hairline)
                recent.forEach { record ->
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            record.time.drop(5).take(11),
                            color = t.textSecondary, fontSize = 12.sp,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            record.place, color = t.textTertiary, fontSize = 12.sp,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            record.liters?.let { litersText(it) } ?: "计时",
                            color = t.textPrimary, fontSize = 12.sp,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(formatMoney(record.fare), color = t.textSecondary, fontSize = 12.sp)
                    }
                }
            }
        }
    }
}

/** 升数文案：不足 1 升显示毫升，避免 0.2 L 这种看不出量级的数。 */
private fun litersText(liters: Double): String =
    if (liters < 1) "%.0f mL".format(liters * 1000) else "%.2f L".format(liters)
