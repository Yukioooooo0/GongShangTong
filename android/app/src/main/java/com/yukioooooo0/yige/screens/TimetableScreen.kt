package com.yukioooooo0.yige.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.yukioooooo0.yige.ui.LocalTokens
import com.yukioooooo0.yige.ui.YigeCard

/** 课表占位页（对齐 iOS PlaceholderView）：课表接口接入后显示课程。 */
@Composable
fun TimetableScreen() {
    val t = LocalTokens.current
    LazyColumn(
        Modifier.fillMaxSize().statusBarsPadding(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item {
            Column {
                Text("本学期", color = t.textSecondary, fontSize = 15.sp)
                Text(
                    "课表", color = t.textPrimary, fontSize = 34.sp, fontWeight = FontWeight.Bold,
                )
            }
        }
        item {
            YigeCard {
                Column(
                    Modifier.fillMaxSize().padding(vertical = 24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(
                        Icons.Filled.CalendarMonth, contentDescription = null,
                        tint = t.textTertiary, modifier = Modifier.size(40.dp),
                    )
                    Spacer(Modifier.height(14.dp))
                    Text(
                        "课表接口即将接入", color = t.textPrimary, fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "课表接入后，这里会显示你的课程安排，首页「今天的一天」也会串起全天课程。",
                        color = t.textSecondary, fontSize = 15.sp,
                    )
                }
            }
        }
    }
}
