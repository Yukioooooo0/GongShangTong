package com.yukioooooo0.yige.ui

import android.content.Context
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

/** 主题色：松墨绿（默认）/ 黑白。只控制 primary 及其上文字，其他颜色不变；白天/黑夜跟随系统。 */
enum class AppTheme(val displayName: String) {
    GREEN("松墨绿"),
    WHITE("黑白"),
}

object ThemeStore {
    private const val PREFS = "yige-theme"
    private const val KEY = "app-theme"

    var theme by mutableStateOf(AppTheme.GREEN)
        private set

    fun init(context: Context) {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY, AppTheme.GREEN.name)
        theme = runCatching { AppTheme.valueOf(raw ?: "") }.getOrDefault(AppTheme.GREEN)
    }

    fun set(context: Context, value: AppTheme) {
        theme = value
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY, value.name).apply()
    }
}

/** 「一格」设计令牌：粉笔灰白底 + 松墨绿主色，无渐变。数值对齐 iOS DesignTokens。 */
data class Tokens(
    val background: Color,
    val card: Color,
    val primary: Color,
    val onPrimary: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textTertiary: Color,
    val amber: Color,
    val waterBlue: Color,
    val brickRed: Color,
    val hairline: Color,
    val dark: Boolean,
)

fun tokensFor(theme: AppTheme, dark: Boolean): Tokens {
    val primary = when {
        theme == AppTheme.GREEN && !dark -> Color(0xFF1D6B57)
        theme == AppTheme.GREEN && dark -> Color(0xFF5FC3A6)
        theme == AppTheme.WHITE && !dark -> Color(0xFF1A1A1A)
        else -> Color(0xFFFFFFFF)
    }
    val onPrimary = when {
        theme == AppTheme.GREEN && dark -> Color(0xFF0B2E25)
        theme == AppTheme.WHITE && dark -> Color(0xFF1A1A1A)
        else -> Color(0xFFFFFFFF)
    }
    return Tokens(
        background = if (dark) Color(0xFF0E1412) else Color(0xFFF1F4F1),
        card = if (dark) Color(0xFF18211E) else Color(0xFFFFFFFF),
        primary = primary,
        onPrimary = onPrimary,
        textPrimary = if (dark) Color(0xFFE8EFEA) else Color(0xFF14201B),
        textSecondary = if (dark) Color(0xFFA7B5AC) else Color(0xFF4C5A53),
        textTertiary = if (dark) Color(0xFF718078) else Color(0xFF7F8C85),
        amber = if (dark) Color(0xFFE0A458) else Color(0xFFB86E0C),
        waterBlue = if (dark) Color(0xFF6FA8D8) else Color(0xFF2F6FB0),
        brickRed = if (dark) Color(0xFFE07A6A) else Color(0xFFC2402F),
        hairline = (if (dark) Color(0xFFE8EFEA) else Color(0xFF14201B)).copy(alpha = 0.08f),
        dark = dark,
    )
}

val LocalTokens = staticCompositionLocalOf<Tokens> {
    error("LocalTokens 未提供")
}

@Composable
fun YigeTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val tokens = tokensFor(ThemeStore.theme, dark)
    val scheme = if (dark) {
        darkColorScheme(
            primary = tokens.primary, onPrimary = tokens.onPrimary,
            background = tokens.background, surface = tokens.card,
            onBackground = tokens.textPrimary, onSurface = tokens.textPrimary,
        )
    } else {
        lightColorScheme(
            primary = tokens.primary, onPrimary = tokens.onPrimary,
            background = tokens.background, surface = tokens.card,
            onBackground = tokens.textPrimary, onSurface = tokens.textPrimary,
        )
    }
    CompositionLocalProvider(LocalTokens provides tokens) {
        MaterialTheme(colorScheme = scheme, content = content)
    }
}
