package com.yukioooooo0.yige.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** 更新源里的一条安卓新版信息（version.json 的 android 节点）。 */
data class UpdateInfo(
    val versionCode: Long,
    val versionName: String,
    val apkUrl: String,
    val notes: String,
)

/** 一次检查的结果。失败不带英文细节，文案由 UI 层统一给中文。 */
sealed interface UpdateCheckResult {
    data class Available(val info: UpdateInfo) : UpdateCheckResult
    data object UpToDate : UpdateCheckResult
    data object Failed : UpdateCheckResult

    /** 静默检查未到间隔（每天最多一次），本次跳过。 */
    data object Skipped : UpdateCheckResult
}

/**
 * 内置更新检查：读 GitHub 上的 version.json，对比 versionCode。
 * 更新源：https://raw.githubusercontent.com/Yukioooooo0/GongShangTong/main/version.json
 * 结构 {"android":{"versionCode":2,"versionName":"1.1.0","apkUrl":"https://...","notes":"..."},...}
 * 版本号约定见仓库 README：每发一版 versionCode +1、versionName 递增，并同步更新 version.json。
 */
object UpdateChecker {

    private const val VERSION_URL =
        "https://raw.githubusercontent.com/Yukioooooo0/GongShangTong/main/version.json"
    private const val PREFS_NAME = "yige-update"
    private const val KEY_LAST_CHECK_AT = "last_check_at"
    private const val KEY_SKIPPED_VERSION_CODE = "skipped_version_code"
    private const val SILENT_INTERVAL_MS = 24L * 60 * 60 * 1000

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    /** 当前安装版本：versionCode to versionName。 */
    fun currentVersion(context: Context): Pair<Long, String> {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        val code = if (Build.VERSION.SDK_INT >= 28) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION") info.versionCode.toLong()
        }
        return code to (info.versionName ?: "")
    }

    private fun prefs(context: Context) = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /**
     * 「跳过此版本」：记住该 versionCode，之后启动静默检查不再提醒这个版本
     * （出更高版本仍会提醒）；手动检查不受影响，照常弹窗。
     */
    fun skipVersion(context: Context, versionCode: Long) {
        prefs(context).edit().putLong(KEY_SKIPPED_VERSION_CODE, versionCode).apply()
    }

    /**
     * 「跳过本次更新」：清掉上次检查时间，让下次启动的静默检查不被
     * 「每天最多一次」挡住，能再次提醒。无更新/失败时节流照常生效。
     */
    fun remindNextLaunch(context: Context) {
        prefs(context).edit().remove(KEY_LAST_CHECK_AT).apply()
    }

    /**
     * 检查更新。[manual] 为 false 时是启动静默检查：距上次检查不足一天直接跳过，
     * 且已「跳过此版本」的版本不再提醒；手动检查不受间隔与跳过记录限制。
     * 两种检查都会刷新「上次检查时间」，避免手动查完当天启动又弹一次
     * （用户点「跳过本次更新」时会清掉它，见 [remindNextLaunch]）。
     * 失败返回 [UpdateCheckResult.Failed]，不抛异常。
     */
    suspend fun check(context: Context, manual: Boolean): UpdateCheckResult {
        val prefs = prefs(context)
        val now = System.currentTimeMillis()
        if (!manual) {
            val last = prefs.getLong(KEY_LAST_CHECK_AT, 0L)
            if (last > 0 && now - last < SILENT_INTERVAL_MS) {
                return UpdateCheckResult.Skipped
            }
        }
        prefs.edit().putLong(KEY_LAST_CHECK_AT, now).apply()
        return try {
            val info = fetchLatest()
            val (currentCode, _) = currentVersion(context)
            val skippedCode = prefs.getLong(KEY_SKIPPED_VERSION_CODE, 0L)
            when {
                info.versionCode <= currentCode -> UpdateCheckResult.UpToDate
                // 静默检查不提醒已跳过的版本；手动检查照常弹窗。
                !manual && info.versionCode <= skippedCode -> UpdateCheckResult.Skipped
                else -> UpdateCheckResult.Available(info)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            UpdateCheckResult.Failed
        }
    }

    private suspend fun fetchLatest(): UpdateInfo = withContext(Dispatchers.IO) {
        // raw.githubusercontent 有 CDN 缓存，加时间戳绕过，避免刚发版查不到。
        val request = Request.Builder()
            .url("$VERSION_URL?t=${System.currentTimeMillis()}")
            .header("Cache-Control", "no-cache")
            .build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("http ${response.code}")
            val body = response.body?.string() ?: throw IOException("empty body")
            val android = JSONObject(body).optJSONObject("android")
                ?: throw IOException("no android node")
            val apkUrl = android.optString("apkUrl")
            // 只接受 HTTPS 下载地址，防止更新源被改后下到明文包。
            if (!apkUrl.startsWith("https://")) throw IOException("bad apk url")
            UpdateInfo(
                versionCode = android.optLong("versionCode", -1L),
                versionName = android.optString("versionName"),
                apkUrl = apkUrl,
                notes = android.optString("notes"),
            )
        }
    }

    /**
     * 下载 APK 到缓存目录，[onProgress] 回调 0..100 的百分比，
     * 服务端没给总大小时回调 null（不确定进度）。可取消：取消时中断网络请求并删半成品。
     * 失败抛中文 [AppException]。
     */
    suspend fun downloadApk(
        context: Context,
        info: UpdateInfo,
        onProgress: (Int?) -> Unit,
    ): File {
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        val target = File(dir, "yige-${info.versionCode}.apk")
        val part = File(dir, "yige-${info.versionCode}.apk.part")
        // 清掉旧版本残留，避免缓存越积越大。
        dir.listFiles()?.forEach { if (it != target && it != part) it.delete() }

        val request = Request.Builder().url(info.apkUrl).build()
        try {
            suspendCancellableCoroutine<Unit> { cont ->
                val call = http.newCall(request)
                cont.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (cont.isActive) cont.resumeWithException(e)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        try {
                            response.use {
                                if (!it.isSuccessful) {
                                    throw IOException("http ${it.code}")
                                }
                                val body = it.body ?: throw IOException("empty body")
                                val total = body.contentLength()
                                var downloaded = 0L
                                var lastPercent = -1
                                body.byteStream().use { input ->
                                    part.outputStream().use { output ->
                                        val buffer = ByteArray(64 * 1024)
                                        while (true) {
                                            val read = input.read(buffer)
                                            if (read < 0) break
                                            output.write(buffer, 0, read)
                                            downloaded += read
                                            val percent = if (total > 0) {
                                                (downloaded * 100 / total).toInt()
                                                    .coerceIn(0, 100)
                                            } else {
                                                null
                                            }
                                            if (percent != lastPercent) {
                                                lastPercent = percent ?: -1
                                                onProgress(percent)
                                            }
                                        }
                                    }
                                }
                                if (downloaded <= 0 ||
                                    (total > 0 && downloaded != total)
                                ) {
                                    throw IOException("incomplete download")
                                }
                            }
                            if (cont.isActive) cont.resume(Unit)
                        } catch (e: Exception) {
                            if (cont.isActive) cont.resumeWithException(e)
                        }
                    }
                })
            }
        } catch (e: CancellationException) {
            part.delete()
            throw e
        } catch (e: Exception) {
            part.delete()
            throw AppException("下载失败，请检查网络后重试")
        }

        // 简单完整性校验：APK 是 zip，头两字节应为 PK；不对就当下载失败，不拿坏包去安装。
        val magicOk = try {
            part.inputStream().use { it.read() == 'P'.code && it.read() == 'K'.code }
        } catch (e: Exception) {
            false
        }
        if (!magicOk || !part.renameTo(target)) {
            part.delete()
            throw AppException("下载失败，请检查网络后重试")
        }
        return target
    }

    /** 是否已允许本 App 安装未知来源应用（REQUEST_INSTALL_PACKAGES 的实际开关）。 */
    fun canInstallPackages(context: Context): Boolean =
        context.packageManager.canRequestPackageInstalls()

    /** 去系统设置开启「允许安装未知应用」的 Intent。 */
    fun installPermissionIntent(context: Context): Intent =
        Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}"),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** 调系统安装器安装已下载的 APK（FileProvider 共享缓存文件）。 */
    fun installIntent(context: Context, apk: File): Intent {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apk,
        )
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }
}
