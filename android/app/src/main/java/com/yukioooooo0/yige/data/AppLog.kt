package com.yukioooooo0.yige.data

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException

/**
 * 全量日志（1.4.1 起，原洗浴诊断日志并入这里）：主要链路的请求结果与
 * 错误都记到同一份日志，账号页低调入口手动开关、查看、复制、清空。
 *
 * - 默认关闭，用户手动打开才记录；关着时 [log] 直接返回，完全不记录。
 * - 持久化到 SharedPreferences（普通存储，内容已脱敏），App 重启后仍在；
 *   最多保留最近 [MAX_LINES] 条，超了滚动丢最旧的。
 * - 每行只含时间、模块、动作、结果码/中文错误摘要。绝不记密码、token、
 *   密钥、证件号、蓝牙帧原文、完整手机号；调用方本就不传这些，
 *   [sanitize] 再做一层兜底脱敏（长数字串/长十六进制/敏感键值/链接）。
 * - 任意线程可调用（蓝牙回调、IO、主线程）：内部同步保护，
 *   日志失败绝不影响业务流程（全部吞掉异常）。
 */
object AppLog {
    private const val PREFS_NAME = "yige-state"
    private const val KEY_ENABLED = "app-log-enabled"
    private const val KEY_LINES = "app-log-lines"

    /** 旧洗浴诊断日志的存储键：首次初始化时并入全量日志后删除。 */
    private const val LEGACY_BATH_KEY = "ble-bath-last-diagnostic-log"

    private const val MAX_LINES = 500
    private const val MAX_LINE_CHARS = 300

    private val lock = Any()
    private var prefs: SharedPreferences? = null
    private val lines = mutableListOf<String>()

    /** 开关状态（Compose 可观察，账号页开关直接绑它）。 */
    var enabled by mutableStateOf(false)
        private set

    /** 全部日志文本（Compose 可观察，查看弹窗实时刷新）。 */
    var text by mutableStateOf("")
        private set

    /** 当前条数（Compose 可观察，账号页与查看弹窗实时显示）。 */
    var lineCount by mutableIntStateOf(0)
        private set

    fun init(context: Context) {
        synchronized(lock) {
            if (prefs != null) return
            val p = context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs = p
            enabled = p.getBoolean(KEY_ENABLED, false)
            val saved = p.getString(KEY_LINES, null)
            if (!saved.isNullOrEmpty()) {
                lines.addAll(saved.split("\n").filter { it.isNotEmpty() })
            }
            // 旧洗浴诊断日志是无条件记录的（含终端码/余额），未经用户
            // 开启不应带进新日志：直接删除，不迁移（与 iOS 一致）。
            // 之后洗浴日志只进全量日志、只在开关打开时记录。
            if (p.contains(LEGACY_BATH_KEY)) {
                p.edit().remove(LEGACY_BATH_KEY).apply()
            }
            trimLocked()
            text = lines.joinToString("\n")
            lineCount = lines.size
        }
    }

    /**
     * 手动开关。打开时记一条开启标记方便确认日志在工作；
     * 关闭后完全不记录（与 iOS 一致，不记关闭标记）。
     */
    fun updateEnabled(value: Boolean) {
        synchronized(lock) {
            if (enabled == value) return
            enabled = value
            prefs?.edit()?.putBoolean(KEY_ENABLED, value)?.apply()
            if (value) appendLocked("日志", "全量日志已开启", null)
        }
    }

    /** 记一条：[module] 模块、[action] 动作、[detail] 结果码/摘要（可空）。 */
    fun log(module: String, action: String, detail: String? = null) {
        if (!enabled) return
        try {
            synchronized(lock) {
                if (!enabled) return
                appendLocked(module, action, detail)
            }
        } catch (e: Exception) {
            // 日志绝不影响业务。
        }
    }

    /** 成功结果。 */
    fun success(module: String, action: String, detail: String? = null) {
        log(module, action, if (detail.isNullOrEmpty()) "成功" else "成功，$detail")
    }

    /**
     * 失败结果：只记中文错误摘要（[userFacingMessage] 出口）与服务端
     * 业务码（[ServerCodeException.code]，若有）；取消信号不记。
     */
    fun failure(module: String, action: String, error: Throwable) {
        if (error is CancellationException) return
        val message = error.userFacingMessage() ?: return
        val code = (error as? ServerCodeException)?.code
        val detail = if (code.isNullOrEmpty()) {
            "失败：$message"
        } else {
            "失败：$message（结果码=$code）"
        }
        log(module, action, detail)
    }

    /**
     * 已知非敏感的诊断数值（时间戳/时长等）的记录方式：每 4 位插入
     * 分隔符分段标注，如 1797·1234·567。这样原始值可完整还原用于
     * 排查，又不会被 [sanitize] 的「9 位以上连续数字隐藏」误伤；
     * 脱敏规则本身不放松，手机号/证件号等绝不能走这里——调用方
     * 必须先确认该字段只是时间/时长类诊断值。非纯数字（日期时间串
     * 除外，其数字段本就不足 9 位）只报形态与长度，不记原文。
     */
    fun diagnosticNumber(value: Any?): String {
        val raw = when (value) {
            null -> return "空"
            is Number -> {
                val d = value.toDouble()
                // 整数型浮点（如 1.797E9）还原成整数串再分段。
                if (d.isFinite() && d == kotlin.math.floor(d) &&
                    kotlin.math.abs(d) < 1e15
                ) {
                    d.toLong().toString()
                } else {
                    value.toString()
                }
            }
            is String -> value.trim()
            // JSONObject.NULL 等空值哨兵的 toString 为 "null"。
            else -> return if (value.toString() == "null") {
                "空"
            } else {
                "非数字(${value.javaClass.simpleName})"
            }
        }
        if (raw == "null") return "空"
        if (raw.isEmpty()) return "空"
        if (DATE_TIME_REGEX.matches(raw)) return raw
        if (!PLAIN_NUMBER_REGEX.matches(raw)) return "非纯数字(长=${raw.length})"
        val sign = if (raw.startsWith("-")) "-" else ""
        val unsigned = raw.removePrefix("-")
        val intPart = unsigned.substringBefore('.')
        val fracPart = unsigned.substringAfter('.', "")
        val grouped = groupDigits(intPart)
        val groupedFrac = if (fracPart.isEmpty()) "" else "." + groupDigits(fracPart)
        return sign + grouped + groupedFrac
    }

    /** 数字串每 4 位一组（从右往左分组，最左一组可不足 4 位）。 */
    private fun groupDigits(digits: String): String {
        if (digits.length <= 4) return digits
        val groups = mutableListOf<String>()
        var end = digits.length
        while (end > 0) {
            val start = maxOf(0, end - 4)
            groups.add(digits.substring(start, end))
            end = start
        }
        return groups.reversed().joinToString("·")
    }

    /** 清空全部日志（开关状态不变）。 */
    fun clear() {
        synchronized(lock) {
            lines.clear()
            text = ""
            lineCount = 0
            prefs?.edit()?.remove(KEY_LINES)?.apply()
        }
    }

    private fun appendLocked(module: String, action: String, detail: String?) {
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
            .format(Date())
        val body = if (detail.isNullOrEmpty()) action else "$action $detail"
        val line = "$time [$module] ${sanitize(body)}"
        lines.add(line.take(MAX_LINE_CHARS))
        trimLocked()
        val snapshot = lines.joinToString("\n")
        text = snapshot
        lineCount = lines.size
        prefs?.edit()?.putString(KEY_LINES, snapshot)?.apply()
    }

    private fun trimLocked() {
        while (lines.size > MAX_LINES) lines.removeAt(0)
    }

    /**
     * 兜底脱敏：调用方不传敏感内容，这里再拦一层，防服务端文案或
     * 未来新调用点把敏感串带进日志。
     * - 链接整体隐藏（可能带票据参数）；
     * - 敏感键值（password/token/session/jwt/cookie/secret/key/R1/R2/
     *   验证码 等）的值隐藏；retcode/resultcode 不受影响（词边界匹配）；
     * - 9 位以上连续数字隐藏（完整手机号、学号/证件号）；
     * - 24 位以上连续十六进制隐藏（帧原文、密钥、token）。
     */
    private fun sanitize(raw: String): String {
        var s = raw.replace('\n', ' ').replace('\r', ' ')
        s = URL_REGEX.replace(s, "链接已隐藏")
        s = SENSITIVE_KV_REGEX.replace(s) { "${it.groupValues[1]}=***" }
        s = LONG_HEX_REGEX.replace(s, "***")
        s = LONG_DIGITS_REGEX.replace(s, "***")
        return s
    }

    private val URL_REGEX = Regex("""https?://[^\s）)】]+""")
    private val SENSITIVE_KV_REGEX = Regex(
        """(?i)\b(password|passwd|pwd|token|session|jwt|cookie|secret|key|r1|r2|验证码)\s*[:=]\s*\S+"""
    )
    private val LONG_HEX_REGEX = Regex("""\b[0-9a-fA-F]{24,}\b""")
    private val LONG_DIGITS_REGEX = Regex("""\d{9,}""")
    private val PLAIN_NUMBER_REGEX = Regex("""-?\d+(\.\d+)?""")

    /** 日期/时间/时长串形态（数字段均不足 9 位，原文进日志不会被脱敏误伤）。 */
    private val DATE_TIME_REGEX = Regex(
        """\d{4}[-/]\d{1,2}[-/]\d{1,2}([ T]\d{1,2}:\d{2}(:\d{2})?)?""" +
            """|\d{1,3}:\d{2}(:\d{2})?"""
    )
}
