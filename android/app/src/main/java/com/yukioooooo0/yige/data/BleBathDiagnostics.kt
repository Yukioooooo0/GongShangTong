package com.yukioooooo0.yige.data

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 蓝牙洗浴诊断日志：只记流程节点（命令名、帧长度/包数、应答
 * type/resultcode、retcode、余额分、断开状态码、错误文案），
 * 绝不记 R1/R2、凭据、totermdata、消费记录和帧内容本身。
 *
 * 每次连接（绑定/连接）开始新会话并清空上一会话；每行即时持久化到
 * SharedPreferences，App 被杀/重启后仍能查看最近一次会话。
 * 行数封顶，超了丢最旧的（保活/轮询只记失败与首成功，不会刷屏）。
 */
class BleBathDiagnostics(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences("yige-state", Context.MODE_PRIVATE)
    private val lines = mutableListOf<String>()
    private var sessionStartedAtMillis: Long = 0L

    /** 日志变更回调（控制器据此刷新 Compose 状态），在调用线程触发。 */
    @Volatile var onChanged: ((String) -> Unit)? = null

    init {
        val saved = prefs.getString(PREF_KEY, null)
        if (!saved.isNullOrEmpty()) {
            lines.addAll(saved.split("\n").filter { it.isNotEmpty() })
        }
    }

    val text: String
        @Synchronized get() = lines.joinToString("\n")

    /** 开始新会话：清空上一会话，写会话头。termCode 是设备显示码，非凭据。 */
    @Synchronized
    fun beginSession(termCode: String, isBind: Boolean) {
        lines.clear()
        sessionStartedAtMillis = System.currentTimeMillis()
        appendLocked(
            "会话开始 ${if (isBind) "绑定" else "连接"} 终端码=$termCode " +
                SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                    .format(Date(sessionStartedAtMillis))
        )
        persistLocked()
    }

    @Synchronized
    fun log(message: String) {
        if (sessionStartedAtMillis == 0L) {
            sessionStartedAtMillis = System.currentTimeMillis()
        }
        val elapsedSeconds =
            (System.currentTimeMillis() - sessionStartedAtMillis) / 1000.0
        appendLocked("+%6.1fs %s".format(Locale.US, elapsedSeconds, message))
        persistLocked()
    }

    @Synchronized
    fun clear() {
        lines.clear()
        sessionStartedAtMillis = 0L
        prefs.edit().remove(PREF_KEY).apply()
        onChanged?.invoke("")
    }

    private fun appendLocked(line: String) {
        // 单行封顶，防止服务端长文案把日志撑爆。
        lines.add(line.take(MAX_LINE_CHARS))
        while (lines.size > MAX_LINES) lines.removeAt(0)
    }

    private fun persistLocked() {
        val snapshot = lines.joinToString("\n")
        prefs.edit().putString(PREF_KEY, snapshot).apply()
        onChanged?.invoke(snapshot)
    }

    companion object {
        private const val PREF_KEY = "ble-bath-last-diagnostic-log"
        private const val MAX_LINES = 400
        private const val MAX_LINE_CHARS = 300
    }
}
