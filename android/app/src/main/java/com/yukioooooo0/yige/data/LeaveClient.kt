package com.yukioooooo0.yige.data

import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.net.ssl.SSLException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Call
import okhttp3.Callback
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * 请假平台（banpai-stu）客户端，逐行移植 iOS LeaveClient.swift。
 * 接口形状见 iOS 工程 docs/leave-api.md。
 *
 * 双重鉴权：登录下发的 JSESSIONID Cookie + 业务接口 POST 参数 jwt（2 小时有效）。
 * 密码/JWT/Cookie 不打日志；JWT 与 Cookie 只存内存，过期用加密存储里的账号密码重登。
 * 所有抛给上层的异常都是中文文案的 [AppException]（取消除外，抛 [CancellationException]，
 * 由 userFacingMessage() 映射为不展示）；内部过期标记绝不进 message。
 */
class LeaveClient {

    private val base = "http://221.176.144.130:9980/banpai-stu"

    @Volatile private var jwt: String? = null
    @Volatile private var jsessionId: String? = null
    @Volatile private var loggedInStudentId: String? = null
    @Volatile private var loginAtMillis: Long? = null

    /** 串行化业务调用，避免并发请求互相覆盖 jwt/cookie（对齐 AppState 的串行刷新）。 */
    private val mutex = Mutex()

    /**
     * 不跟随重定向：会话失效时服务端 302 跳登录页，跟随过去会拿到登录页 HTML，
     * 还可能把 POST 变成 GET；直接把 302 交回来按过期处理更干净。
     * Cookie 手动管理（只认登录下发的 JSESSIONID），不用 OkHttp 的 CookieJar。
     */
    private val http = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
        .writeTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
        .build()

    /**
     * 会话/JWT 过期的内部信号：先触发自动重登重试；重试后仍过期才转成中文
     * [AppException] 展示。message 恒为 null，内部标记不外露；
     * [serverMsg] 是服务端 msg（可空），仅用于重试失败后如实提示。
     */
    private class AuthExpired(val serverMsg: String?) : Exception()

    // ---- 对外接口 ----

    suspend fun studentInfo(credential: LeaveCredential): LeaveStudent {
        val data = call("/login/stuinfo", emptyMap(), credential)
        return LeaveStudent(
            name = asString(data.opt("name")),
            className = asString(data.opt("bjmc")),
            xqId = asString(data.opt("xqId")),
        )
    }

    suspend fun list(credential: LeaveCredential, xqId: String): List<LeaveRecord> {
        val res = callRaw("/leave/list", mapOf("xqId" to xqId), credential)
        return res.optJSONArray("data").mapObjects { item ->
            LeaveRecord(
                id = asString(item.opt("id")),
                type = asInt(item.opt("leave_type")),
                state = asInt(item.opt("examination_state")),
                hours = asDouble(item.opt("qjts")),
                gateType = asInt(item.opt("gate_type")),
                applyTime = asString(item.opt("applyTime")),
                beginTime = asString(item.opt("beginTime")),
                endTime = asString(item.opt("endTime")),
            )
        }
    }

    suspend fun detail(credential: LeaveCredential, id: String): LeaveDetail {
        val data = call("/leave/info", mapOf("id" to id), credential)
        val approver = asString(data.opt("shy"))
        val approveTime = asString(data.opt("shTime"))
        return LeaveDetail(
            submitter = asString(data.opt("tjr")),
            state = asInt(data.opt("examination_state")),
            type = asInt(data.opt("leave_type")),
            gateType = asInt(data.opt("gate_type")),
            hours = asDouble(data.opt("qjts")),
            phone = asString(data.opt("phone")),
            beginTime = asString(data.opt("beginTime")),
            endTime = asString(data.opt("endTime")),
            applyTime = asString(data.opt("applyTime")),
            parentKnown = asInt(data.opt("parentKnown")),
            parentPhone = asString(data.opt("parentPhone")),
            reason = asString(data.opt("leave_reason")),
            approver = approver.ifEmpty { null },
            approveTime = approveTime.ifEmpty { null },
        )
    }

    suspend fun submit(credential: LeaveCredential, submission: LeaveSubmission) {
        // 本地时区格式化（与 iOS DateFormatter 默认时区一致）。
        val f = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        call(
            "/leave/save",
            mapOf(
                "type" to submission.type.toString(),
                "gateType" to submission.gateType.toString(),
                "phone" to submission.phone,
                "startdate" to f.format(Date(submission.startMillis)),
                "enddate" to f.format(Date(submission.endMillis)),
                "parentKnown" to submission.parentKnown.toString(),
                "parentPhone" to submission.parentPhone,
                "note" to submission.note,
            ),
            credential,
        )
    }

    suspend fun revoke(credential: LeaveCredential, id: String) {
        call("/leave/revoke", mapOf("id" to id), credential)
    }

    // ---- 销假（/eliminate/*，形状见 docs/leave-api.md）----

    suspend fun eliminateList(credential: LeaveCredential, xqId: String): List<EliminateRecord> {
        val res = callRaw("/eliminate/list", mapOf("xqId" to xqId), credential)
        return res.optJSONArray("data").mapObjects { item ->
            EliminateRecord(
                id = asString(item.opt("id")),
                state = asOptionalInt(item.opt("examinationstate")),
                type = asInt(item.opt("leave_type")),
                hours = asDouble(item.opt("qjts")),
                gateType = asInt(item.opt("gate_type")),
                applyTime = asString(item.opt("applyTime")),
                beginTime = asString(item.opt("beginTime")),
                endTime = asString(item.opt("endTime")),
            )
        }
    }

    /** 待销假详情（提交销假前确认信息）。 */
    suspend fun eliminateWaitingDetail(credential: LeaveCredential, id: String): EliminateDetail {
        val data = call("/eliminate/dxjInfo", mapOf("id" to id), credential)
        return parseEliminateDetail(data)
    }

    /** 已提交销假的详情（含 xjid 与审批信息）。 */
    suspend fun eliminateDetail(credential: LeaveCredential, id: String): EliminateDetail {
        val data = call("/eliminate/Info", mapOf("id" to id), credential)
        return parseEliminateDetail(data)
    }

    /** 提交销假申请，qjid 为请假 id。 */
    suspend fun submitEliminate(credential: LeaveCredential, qjid: String) {
        call("/eliminate/save", mapOf("qjid" to qjid), credential)
    }

    /** 撤销销假审核（仅待审批），xjid 为销假 id。 */
    suspend fun revokeEliminate(credential: LeaveCredential, xjid: String) {
        call("/eliminate/revoke", mapOf("xjid" to xjid), credential)
    }

    /** 销假被驳回/已撤销后再次提交。 */
    suspend fun resubmitEliminate(credential: LeaveCredential, xjid: String, qjid: String) {
        call("/eliminate/update", mapOf("xjid" to xjid, "qjid" to qjid), credential)
    }

    private fun parseEliminateDetail(data: JSONObject): EliminateDetail {
        val xjid = asString(data.opt("xjid"))
        val approver = asString(data.opt("shy"))
        val approveTime = asString(data.opt("shsj")).ifEmpty { asString(data.opt("shTime")) }
        return EliminateDetail(
            xjid = xjid.ifEmpty { null },
            // zt 缺失才回退 examinationstate；zt 显式 null 即待销假（对齐 iOS 的 ?? 语义）。
            state = asOptionalInt(
                if (data.has("zt")) data.opt("zt") else data.opt("examinationstate")
            ),
            submitter = asString(data.opt("tjr")),
            type = asInt(if (data.has("qjlx")) data.opt("qjlx") else data.opt("leave_type")),
            gateType = asInt(data.opt("gate_type")),
            hours = asDouble(data.opt("qjts")),
            beginTime = asString(data.opt("beginTime")).ifEmpty { asString(data.opt("kssj")) },
            endTime = asString(data.opt("endTime")).ifEmpty { asString(data.opt("jssj")) },
            applyTime = asString(data.opt("tjTime")).ifEmpty { asString(data.opt("applyTime")) },
            reason = asString(data.opt("qjyy")).ifEmpty { asString(data.opt("leave_reason")) },
            approver = approver.ifEmpty { null },
            approveTime = approveTime.ifEmpty { null },
        )
    }

    // ---- 登录与鉴权 ----

    private suspend fun login(credential: LeaveCredential) {
        // 先清旧鉴权：重登失败或没下发新 Cookie 时，绝不能拿过期的旧 Cookie/JWT 重试。
        jwt = null
        jsessionId = null
        loggedInStudentId = null
        loginAtMillis = null
        val (res, headers) = try {
            post(
                "/login/login",
                mapOf("number" to credential.studentId, "password" to credential.password),
                withAuth = false,
            )
        } catch (e: AuthExpired) {
            // 登录接口本身被跳登录页/返回非 JSON，对用户只说登录失败。
            AppLog.log("请假", "登录请假平台", "失败：登录接口返回异常")
            throw AppException("请假平台登录失败，请稍后重试")
        } catch (e: Exception) {
            // 网络等错误已是中文文案（取消信号由 AppLog 跳过）。
            AppLog.failure("请假", "登录请假平台", e)
            throw e
        }
        // Set-Cookie 头名大小写不保证，逐个键大小写不敏感地找。
        for ((name, value) in headers) {
            if (!name.equals("set-cookie", ignoreCase = true)) continue
            val parsed = parseCookie(value, "JSESSIONID") ?: continue
            jsessionId = parsed
            break
        }
        val code = asInt(res.opt("code"))
        if (code == 1001) {
            AppLog.log("请假", "登录请假平台", "失败：需先修改密码（结果码=1001）")
            jwt = null
            throw AppException("请假平台要求先修改密码，请到网页端登录改密后再用")
        }
        val token = res.opt("data") as? String
        if (code != 200 || token.isNullOrEmpty()) {
            jwt = null
            val msg = asString(res.opt("msg"))
            // 登录接口 code 300 = 密码错误（见 docs/leave-api.md）。
            // 这是唯一需要用户介入的情况：提示去账号页更新保存的账号密码。
            if (code == 300 || msg.contains("密码") || msg.contains("账号")
                || msg.contains("学号")
            ) {
                throw AppException("请假账号或密码不正确，请到首页右上角账号页更新")
            }
            AppLog.log(
                "请假", "登录请假平台",
                "失败：${if (msg.containsChinese()) msg else "服务端拒绝"}（结果码=$code）",
            )
            // 只透传服务端中文 msg，英文原文不露。
            throw AppException(
                if (msg.containsChinese()) msg else "请假平台登录失败，请稍后重试"
            )
        }
        jwt = token
        loggedInStudentId = credential.studentId
        loginAtMillis = System.currentTimeMillis()
        AppLog.success("请假", "登录请假平台", "结果码=200")
    }

    /**
     * 业务调用：过期一律静默重登，用户无感。
     * JWT 有效期 2 小时，超过 100 分钟主动重登；会话 Cookie 失效（302）或
     * JWT 被拒（code 300 参数丢失等）时用保存的学号密码重登并重试原请求，
     * 最多重登三次。只有密码本身错误时 login 才会把错误抛给用户。
     */
    private suspend fun callRaw(
        path: String,
        params: Map<String, String>,
        credential: LeaveCredential,
    ): JSONObject = mutex.withLock {
        val loginAt = loginAtMillis
        val jwtStale = loginAt == null ||
            System.currentTimeMillis() - loginAt > 100L * 60 * 1000
        if (jwt == null || loggedInStudentId != credential.studentId || jwtStale) {
            login(credential)
        }
        var relogins = 0
        while (true) {
            try {
                return@withLock businessCall(path, params)
            } catch (e: AuthExpired) {
                relogins += 1
                if (relogins > 3) {
                    AppLog.log("请假", "静默重登", "失败：重试 3 次仍登录失效")
                    throw authExpiredForUser(e)
                }
                AppLog.log("请假", "登录失效", "静默重登重试（第 $relogins 次）")
                delay(500)
                login(credential)
            }
        }
        // 循环只会以 return 或 throw 退出，此行仅为满足返回类型。
        throw AppException("登录状态已过期，请重试一次")
    }

    /** 同 callRaw，但直接返回 data 对象（stuinfo/info/save/revoke 用）。 */
    private suspend fun call(
        path: String,
        params: Map<String, String>,
        credential: LeaveCredential,
    ): JSONObject {
        val res = callRaw(path, params, credential)
        return res.optJSONObject("data") ?: JSONObject()
    }

    private suspend fun businessCall(path: String, params: Map<String, String>): JSONObject {
        val all = params + ("jwt" to (jwt ?: ""))
        val (res, _) = post(path, all, withAuth = true)
        val code = asInt(res.opt("code"))
        if (code == 200) return res
        val msg = asString(res.opt("msg"))
        // JWT 过期/失效时服务端错误码未实测：参数丢失（300）与登录失效类文案都按过期处理，
        // 由上层重登重试；仍失败则以中文文案提示（带服务端 msg，见 authExpiredForUser）。
        if (code == 300 || msg.contains("jwt", ignoreCase = true) || msg.contains("登录")
            || msg.contains("失效") || msg.contains("过期")
        ) {
            throw AuthExpired(msg.ifEmpty { null })
        }
        AppLog.log(
            "请假", "请求 $path",
            "失败：${if (msg.containsChinese()) msg else "服务端拒绝"}（结果码=$code）",
        )
        // 只透传服务端中文 msg；不含中文（含内部标记）换通用中文，不带错误码。
        throw AppException(if (msg.containsChinese()) msg else "请求失败，请稍后重试")
    }

    /**
     * 重登重试耗尽后的用户文案：只透传服务端中文 msg；
     * 「参数丢失」、英文或含内部标记（如 jwt 原文）一律换友好中文。
     */
    private fun authExpiredForUser(e: AuthExpired): AppException {
        val msg = e.serverMsg
        return if (msg != null && msg != "参数丢失" && msg.containsChinese()
            && !msg.contains("jwt", ignoreCase = true)
        ) {
            AppException(msg)
        } else {
            AppException("登录状态已过期，请重试一次")
        }
    }

    // ---- HTTP ----

    /**
     * POST form-urlencoded。返回 JSON 对象与全部响应头（名-值对，保留大小写与重复头，
     * 供登录解析 Set-Cookie）。302/301 与非 JSON 一律按会话失效抛 [AuthExpired]；
     * 网络错误映射为中文 [AppException]；协程取消抛 [CancellationException]。
     */
    private suspend fun post(
        path: String,
        params: Map<String, String>,
        withAuth: Boolean,
    ): Pair<JSONObject, List<Pair<String, String>>> {
        val form = FormBody.Builder().apply {
            // 与 iOS 一致按键排序后编码（服务端不依赖顺序，仅为行为对齐）。
            for ((key, value) in params.toSortedMap()) add(key, value)
        }.build()
        val request = Request.Builder()
            .url(base + path)
            .post(form)
            .header("Content-Type", "application/x-www-form-urlencoded")
            .apply {
                if (withAuth) jsessionId?.let { header("Cookie", "JSESSIONID=$it") }
            }
            .build()

        val (bodyText, statusCode, headers) = try {
            execute(request)
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            throw AppException(e.networkFailureMessage())
        }
        // 无会话 Cookie 时页面路由 302 跳登录页；业务接口出现 302 即会话失效。
        if (statusCode == 302 || statusCode == 301) throw AuthExpired(null)
        val json = try {
            JSONObject(bodyText)
        } catch (e: Exception) {
            // 非 JSON 多半是被跳到登录页 HTML，按会话失效处理。
            throw AuthExpired(null)
        }
        return json to headers
    }

    /** OkHttp 异步执行，协程取消时取消 Call（对齐 iOS 的 cancelled 内部信号）。 */
    private suspend fun execute(
        request: Request,
    ): Triple<String, Int, List<Pair<String, String>>> =
        suspendCancellableCoroutine<Triple<String, Int, List<Pair<String, String>>>> { cont ->
            val call = http.newCall(request)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    // 已取消时协程已以 CancellationException 结束，不再 resume。
                    if (!cont.isCancelled) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use {
                        val result = try {
                            Triple(
                                it.body?.string() ?: "",
                                it.code,
                                it.headers.map { h -> h.first to h.second },
                            )
                        } catch (e: IOException) {
                            if (!cont.isCancelled) cont.resumeWithException(e)
                            return
                        }
                        if (!cont.isCancelled) cont.resume(result)
                    }
                }
            })
        }

    /** 按异常类型映射的中文网络文案（对齐 iOS Error.networkFailureMessage）。 */
    private fun IOException.networkFailureMessage(): String = when (this) {
        is SocketTimeoutException -> "网络连接超时，请稍后重试"
        is UnknownHostException -> "连不上服务器，请检查网络后重试"
        is ConnectException -> "连不上服务器，请稍后重试"
        is SSLException -> "安全连接失败，请稍后重试"
        else -> "网络错误，请稍后重试"
    }

    private fun parseCookie(header: String, name: String): String? {
        for (part in header.split(";")) {
            val pair = part.trim()
            if (pair.startsWith("$name=")) return pair.substring(name.length + 1)
        }
        return null
    }

    private fun String.containsChinese(): Boolean =
        any { it.code in 0x4E00..0x9FFF }

    // ---- 字段类型容错（真实响应未实测，数字/字符串都接）----

    private fun asString(value: Any?): String = when (value) {
        is String -> value
        is Number -> value.toString()
        is Boolean -> value.toString()
        else -> "" // 缺失 / JSONObject.NULL / 对象数组
    }

    private fun asInt(value: Any?): Int = when (value) {
        is Number -> value.toInt()
        is String -> value.toIntOrNull() ?: value.toDoubleOrNull()?.toInt() ?: 0
        else -> 0
    }

    /** null/缺失/空字符串返回 null（销假 examinationstate 的 null=待销假靠这个区分）。 */
    private fun asOptionalInt(value: Any?): Int? = when (value) {
        is Number -> value.toInt()
        is String -> {
            val t = value.trim()
            if (t.isEmpty() || t == "null") null
            else t.toIntOrNull() ?: t.toDoubleOrNull()?.toInt() ?: 0
        }
        else -> null
    }

    private fun asDouble(value: Any?): Double? = when (value) {
        is Number -> value.toDouble()
        is String -> value.toDoubleOrNull()
        else -> null
    }

    private fun <T> JSONArray?.mapObjects(transform: (JSONObject) -> T): List<T> {
        if (this == null) return emptyList()
        val out = ArrayList<T>(length())
        for (i in 0 until length()) {
            optJSONObject(i)?.let { out.add(transform(it)) }
        }
        return out
    }
}
