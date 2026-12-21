package com.yukioooooo0.yige.data

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.yukioooooo0.yige.MainActivity
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

/**
 * 请假审批提醒：本地通知 + 后台刷新轮询 + 审批中常驻通知（安卓替代 iOS 灵动岛）。
 *
 * 没有服务器推送：状态变化靠 WorkManager 周期任务定期拉请假列表、
 * 与本地缓存的状态对比发现。后台间隔由系统决定（WorkManager 周期任务最短
 * 15 分钟，实际可能延迟、合并甚至不执行，厂商省电策略影响更大），
 * 不是实时推送；前台每次刷新请假列表也会做同样的对比。
 */
object LeaveNotifier {

    private const val PREFS_NAME = "yige-leave-notifier"
    private const val KEY_REMINDER_ENABLED = "leave-reminder-enabled"
    private const val KEY_STATE_CACHE = "leave-state-cache"
    private const val WORK_NAME = "leave-refresh"

    private const val CHANNEL_ID = "leave-approval"
    private const val CHANNEL_NAME = "请假审批提醒"
    private const val ONGOING_NOTIFICATION_ID = 7101

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun reminderEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_REMINDER_ENABLED, false)

    fun setReminderEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_REMINDER_ENABLED, enabled).apply()
        if (enabled) {
            scheduleBackgroundRefresh(context)
        } else {
            WorkManager.getInstance(context.applicationContext).cancelUniqueWork(WORK_NAME)
        }
        // 常驻通知是灵动岛的替代，与提醒开关无关（对齐 iOS Live Activity 不受开关控制），
        // 关闭提醒不撤常驻通知。
    }

    // ---- 状态对比（前台刷新与后台刷新共用）----

    /**
     * 与缓存对比：之前审批中、现在终态的记录发本地通知；
     * 同步维护审批中常驻通知；最后把最新状态写入缓存。
     * 首次运行（无缓存）只建缓存不通知，避免把历史记录全报一遍。
     */
    fun process(context: Context, records: List<LeaveRecord>) {
        val prefs = prefs(context)
        val cached: Map<String, Int>? = if (prefs.contains(KEY_STATE_CACHE)) {
            parseStateCache(prefs.getString(KEY_STATE_CACHE, null))
        } else {
            null
        }
        if (cached != null && reminderEnabled(context)) {
            for (record in records) {
                val old = cached[record.id] ?: continue
                // 之前还在审批、且状态确实变了才通知。
                if ((old != -1 && old != 0) || record.state == old) continue
                when {
                    record.state == 2 -> notifyResult(
                        context,
                        record,
                        title = "请假被驳回",
                        body = "${record.typeText}（${shortDate(record.beginTime)}）" +
                            "已被驳回，打开工商通查看详情。",
                    )
                    record.state >= 3 -> notifyResult(
                        context,
                        record,
                        title = "请假已通过",
                        body = "${record.typeText}（${shortDate(record.beginTime)}）" +
                            "已通过审批，返校后记得销假。",
                    )
                    else -> Unit // 撤销等其它变化不通知（对齐 iOS）
                }
            }
        }
        val latest = JSONObject()
        for (record in records) {
            if (record.id.isNotEmpty()) latest.put(record.id, record.state)
        }
        prefs.edit().putString(KEY_STATE_CACHE, latest.toString()).apply()
        updateOngoingNotification(context, records)
    }

    /** 提交请假成功后更新常驻通知（状态缓存已由提交后的刷新 process 写入）。 */
    fun onLeaveSubmitted(context: Context, records: List<LeaveRecord>) {
        updateOngoingNotification(context, records)
    }

    private fun parseStateCache(raw: String?): Map<String, Int> {
        if (raw.isNullOrEmpty()) return emptyMap()
        return try {
            val obj = JSONObject(raw)
            val out = HashMap<String, Int>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                out[key] = obj.optInt(key)
            }
            out
        } catch (e: Exception) {
            emptyMap()
        }
    }

    // ---- 审批中常驻通知（安卓替代灵动岛）----

    /**
     * 有审批中/待审批记录时发 ongoing 通知（类型/状态/起止），无则取消。
     * 静默更新、不重复提醒；用户划不掉，状态到终态后由下一次 process 取消。
     */
    private fun updateOngoingNotification(context: Context, records: List<LeaveRecord>) {
        val pending = records.filter { it.isPending }
        val manager = NotificationManagerCompat.from(context)
        if (pending.isEmpty()) {
            manager.cancel(ONGOING_NOTIFICATION_ID)
            return
        }
        if (!canPostNotifications(context)) return
        ensureChannel(context)

        val lines = pending.map { record ->
            "${record.typeText} · ${record.stateText} · " +
                "${shortDateTime(record.beginTime)} – ${shortDateTime(record.endTime)}"
        }
        val title = if (pending.size == 1) "请假${pending[0].stateText}"
            else "请假审批中（共 ${pending.size} 条）"
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(lines.first())
            .setStyle(NotificationCompat.BigTextStyle().bigText(lines.joinToString("\n")))
            .setContentIntent(openAppIntent(context, ONGOING_NOTIFICATION_ID))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .build()
        manager.notify(ONGOING_NOTIFICATION_ID, notification)
    }

    // ---- 审批结果通知 ----

    private fun notifyResult(context: Context, record: LeaveRecord, title: String, body: String) {
        if (!canPostNotifications(context)) return
        ensureChannel(context)
        // 同一条记录只保留一条结果通知，重复对比不叠加。
        val id = 10000 + (("leave-" + record.id).hashCode() and 0x3FFFFFFF)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(openAppIntent(context, id))
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .build()
        NotificationManagerCompat.from(context).notify(id, notification)
    }

    private fun openAppIntent(context: Context, requestCode: Int): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        return PendingIntent.getActivity(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun ensureChannel(context: Context) {
        // minSdk 26，通知渠道必有。
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            CHANNEL_NAME,
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = "请假审批通过或被驳回时提醒，并显示审批中的请假"
        }
        manager.createNotificationChannel(channel)
    }

    /** Android 13+ 无通知权限时静默不发（权限申请由 UI 层负责）。 */
    private fun canPostNotifications(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 33) return true
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
    }

    // ---- 后台刷新 ----

    /**
     * 排 WorkManager 周期任务拉请假列表对比状态。
     * 周期取系统允许的最短 15 分钟；实际执行时机由系统决定（可能延迟、
     * 合并或在省电策略下不执行），无服务器推送，不是实时提醒。
     * 未开提醒时不排；重复调用不重置已有周期（KEEP）。
     */
    fun scheduleBackgroundRefresh(context: Context) {
        if (!reminderEnabled(context)) return
        val request = PeriodicWorkRequestBuilder<LeaveRefreshWorker>(15, TimeUnit.MINUTES)
            .setInitialDelay(15, TimeUnit.MINUTES)
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
            )
            .build()
        WorkManager.getInstance(context.applicationContext)
            .enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, request)
    }

    // ---- 日期文案 ----

    private fun shortDate(text: String): String = format(text, "M月d日")

    private fun shortDateTime(text: String): String = format(text, "M月d日 HH:mm")

    private fun format(text: String, pattern: String): String {
        val parser = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val date = try {
            parser.parse(text)
        } catch (e: Exception) {
            null
        } ?: return text
        return SimpleDateFormat(pattern, Locale.CHINA).format(date)
    }
}

/**
 * 后台拉一次请假列表做状态对比。无账号/未开提醒直接成功结束；失败静默
 * （不重试、不通知，下个周期或前台刷新再对比）。
 */
class LeaveRefreshWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        if (!LeaveNotifier.reminderEnabled(applicationContext)) return Result.success()
        // Worker 可能在没有 MainActivity 的进程里跑，加密存储需先初始化。
        SecureStore.init(applicationContext)
        AppLog.init(applicationContext)
        val credential = SecureStore.loadLeaveCredential() ?: return Result.success()
        return try {
            val client = LeaveClient()
            val student = client.studentInfo(credential)
            val records = client.list(credential, student.xqId)
            LeaveNotifier.process(applicationContext, records)
            AppLog.success("请假", "后台刷新请假列表", "共 ${records.size} 条")
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.failure("请假", "后台刷新请假列表", e)
            Result.success() // 失败静默
        }
    }
}
