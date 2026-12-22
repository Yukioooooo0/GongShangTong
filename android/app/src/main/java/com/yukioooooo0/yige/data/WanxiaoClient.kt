package com.yukioooooo0.yige.data

import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.UUID
import javax.net.ssl.SSLException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.random.Random

/**
 * 完美校园（17wanxiao）客户端，逐行移植 iOS WanxiaoClient.swift
 * （源头为用户提供的 quickstart_standalone.py / v2.2.md 接口文档）。
 * 三套后端：原生协议（登录/余额）、智慧水电 H5（电表/水表）、
 * 智慧用水 H5（饮用水记录 + 热水开阀，docs/hot-water-api.md）。
 *
 * 凭据只经 SecureStore 落盘；session/key/token 不打日志。
 * 所有抛给上层的异常都是中文文案的 [AppException]（取消除外，
 * 抛 [CancellationException]，由 userFacingMessage() 映射为不展示）。
 */
class WanxiaoClient(
    session: String?,
    key: String?,
) {
    @Volatile var session: String? = session
        private set
    @Volatile var key: String? = key
        private set

    /**
     * 不自动跟随重定向：手动跟随，逐跳收 Cookie，且最终 URL 原样保留
     * fragment（智慧水电 authorize 的 params 在 fragment 里，含 %2B/%2F
     * 需原样传、不可 unquote）。Cookie 全实例共享（对齐 iOS
     * HTTPCookieStorage.shared），存内存不落盘。
     */
    private val http = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(25, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(25, java.util.concurrent.TimeUnit.SECONDS)
        .writeTimeout(25, java.util.concurrent.TimeUnit.SECONDS)
        .build()

    // ---- HTTP ----

    private data class HttpResult(val data: ByteArray, val finalUrl: String)

    private suspend fun request(
        url: String,
        method: String = "GET",
        headers: Map<String, String> = emptyMap(),
        body: ByteArray? = null,
        contentType: String? = null,
    ): HttpResult {
        var currentUrl = url
        var currentMethod = method
        var currentBody = body
        var redirects = 0
        while (true) {
            val builder = Request.Builder().url(currentUrl)
            for ((k, v) in headers) builder.header(k, v)
            cookieHeader()?.let { builder.header("Cookie", it) }
            if (currentMethod == "POST") {
                val mediaType = contentType?.toMediaType()
                builder.post((currentBody ?: ByteArray(0)).toRequestBody(mediaType))
            } else {
                builder.get()
            }
            val (data, statusCode, respHeaders) = try {
                execute(builder.build())
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                throw AppException(e.networkFailureMessage())
            }
            storeCookies(respHeaders)
            val location = respHeaders.firstOrNull {
                it.first.equals("location", ignoreCase = true)
            }?.second
            if (statusCode in 301..308 && statusCode != 304 && !location.isNullOrEmpty()) {
                if (++redirects > 10) throw AppException("服务器返回异常，请稍后重试")
                currentUrl = resolveUrl(currentUrl, location)
                // 301/302/303 后 POST 变 GET（与 URLSession 一致）；307/308 保持。
                if (statusCode == 301 || statusCode == 302 || statusCode == 303) {
                    currentMethod = "GET"
                    currentBody = null
                }
                continue
            }
            return HttpResult(data, currentUrl)
        }
    }

    /** OkHttp 异步执行，协程取消时取消 Call（对齐 iOS cancelled 内部信号）。 */
    private suspend fun execute(
        request: Request,
    ): Triple<ByteArray, Int, List<Pair<String, String>>> =
        suspendCancellableCoroutine { cont ->
            val call = http.newCall(request)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (!cont.isCancelled) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use {
                        val result = try {
                            Triple(
                                it.body?.bytes() ?: ByteArray(0),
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

    private fun resolveUrl(base: String, location: String): String = try {
        URI(base).resolve(location).toString()
    } catch (e: Exception) {
        location
    }

    private fun IOException.networkFailureMessage(): String = when (this) {
        is SocketTimeoutException -> "网络连接超时，请稍后重试"
        is UnknownHostException -> "连不上服务器，请检查网络后重试"
        is ConnectException -> "连不上服务器，请稍后重试"
        is SSLException -> "安全连接失败，请稍后重试"
        else -> "网络错误，请稍后重试"
    }

    /** form 编码：只保留 alphanumerics 与 -._~，其余百分号编码（对齐 iOS）。 */
    private fun formBody(fields: List<Pair<String, String>>): ByteArray {
        fun encode(s: String): String {
            val sb = StringBuilder()
            for (b in s.toByteArray(Charsets.UTF_8)) {
                val c = b.toInt().toChar()
                if (c.isLetterOrDigit() && c.code < 128 || c in "-._~") sb.append(c)
                else sb.append("%%%02X".format(b.toInt() and 0xFF))
            }
            return sb.toString()
        }
        return fields.joinToString("&") { (k, v) -> "${encode(k)}=${encode(v)}" }
            .toByteArray(Charsets.UTF_8)
    }

    // ---- 原生协议 ----

    suspend fun changeKey() {
        val keyPair = YigeCrypto.generateRSAKeyPair()
        val spki = keyPair.public.encoded // SubjectPublicKeyInfo DER
        val payload = compactJSON(JSONObject().put("key", spki.base64()))
        val (data, _) = request(
            ROOT + "cam_iface46/exchangeSecretkey.action",
            method = "POST",
            headers = mapOf("Content-Type" to "application/text"),
            body = payload,
            contentType = "application/text",
        )
        val text = String(data, Charsets.UTF_8).trim()
        val cipher = try {
            Base64.getDecoder().decode(text)
        } catch (e: Exception) {
            throw malformed()
        }
        val plain = YigeCrypto.rsaDecrypt(cipher, keyPair.private)
        val obj = parseJSON(plain) as? JSONObject ?: throw malformed()
        val newSession = obj.opt("session") as? String ?: throw malformed()
        val newKey = obj.opt("key") as? String ?: throw malformed()
        session = newSession
        key = newKey
    }

    /**
     * 原生协议调用。失败响应是明文 JSON（无 data 字段，文档 P5），先判断再解密；
     * 明文响应原样返回由调用方判成败（如「手机号已经注册。」），不要在这里抛错。
     */
    suspend fun call(method: String, plain: JSONObject): JSONObject {
        val sess = session ?: throw malformed()
        val k = key ?: throw malformed()
        val cipher = YigeCrypto.tripleDESEncrypt(compactJSON(plain), k)
        val body = compactJSON(
            JSONObject().put("session", sess).put("data", cipher.base64())
        )
        val (data, _) = request(
            ROOT + method,
            method = "POST",
            headers = mapOf(
                "Content-Type" to "application/text",
                "User-Agent" to UA_APP,
                "campusSign" to YigeCrypto.sha256Hex(body),
            ),
            body = body,
            contentType = "application/text",
        )
        val j = parseJSON(data) as? JSONObject ?: throw malformed()
        val dataField = j.opt("data") as? String ?: return j
        val cipherData = try {
            Base64.getDecoder().decode(dataField)
        } catch (e: Exception) {
            throw malformed()
        }
        val decrypted = YigeCrypto.tripleDESDecrypt(cipherData, k)
        val res = parseJSON(decrypted) as? JSONObject ?: throw malformed()
        asDict(res.opt("body"))?.let { res.put("body", it) }
        return res
    }

    // ---- 短信登录 ----

    suspend fun sendSMSCode(mobile: String, deviceId: String) {
        // 安卓登录页不单独调 changeKey：无会话时先换密钥（对齐 iOS LoginView）。
        if (session == null || key == null) changeKey()
        call(
            "cam_iface46/checkBeforeSendRegisterCode.action",
            JSONObject()
                .put("mobile", mobile)
                .put("requestMethod", "cam_iface46/checkBeforeSendRegisterCode.action"),
        )
        val res = call(
            "cam_iface46/gainMatrixCaptcha543.action",
            JSONObject()
                .put("action", "registAndLogin")
                .put("confirm", false)
                .put("deviceId", deviceId)
                .put("mobile", mobile)
                .put("requestMethod", "cam_iface46/gainMatrixCaptcha543.action")
                .put("type", "sms"),
        )
        throwIfFailed(res)
    }

    suspend fun smsLogin(mobile: String, deviceId: String, code: String): Account {
        if (session == null || key == null) changeKey()
        val res = call(
            "cam_iface46/registerUsersByTelAndLoginNew.action",
            JSONObject()
                .put("appCode", "M002")
                .put("deviceId", deviceId)
                .put("mobile", mobile)
                .put("netWork", "wifi")
                .put("qudao", "xiaomi")
                .put("requestMethod", "cam_iface46/registerUsersByTelAndLoginNew.action")
                .put("shebeixinghao", "e3q")
                .put("sms", code)
                .put("systemType", "android")
                .put("telephoneInfo", "12")
                .put("telephoneModel", "SM-S9280")
                .put("wanxiaoVersion", 1050837101),
        )
        val u = res.optJSONObject("user") ?: throw serverError(res)
        val cardInfo = u.optJSONArray("bindEcardInfo")?.optJSONObject(0)
        val cardNo = asString(asDict(cardInfo?.opt("param"))?.opt("cardNo"))
        // 登录成功立即整体落盘由调用方完成（文档 P6）；这里只组装账号。
        val seat = rechargeSeat(res, u)
        return Account(
            mobile = mobile,
            deviceId = deviceId,
            session = session ?: "",
            key = key ?: "",
            token = asString(u.opt("token")),
            userid = asDouble(u.opt("id")).toInt(),
            name = asString(u.opt("name")),
            customerid = asDouble(u.opt("customId")).toInt(),
            school = asString(u.opt("customName_")),
            cardNo = cardNo,
            outid = null,
            // 充值跳转入口随登录保存（goRechargeSeat）；没带时跳转走默认兜底。
            rechargeJumpEnabled = seat.first,
            rechargeJumpUrl = seat.second,
        )
    }

    /** token 静默重登（无需短信）。失败抛中文异常，AppState 据此保留原错误。 */
    suspend fun relogin(account: Account): Account {
        changeKey()
        val res = call(
            "cam_iface46/loginnew.action",
            JSONObject()
                .put("appCode", "M002")
                .put("deviceId", account.deviceId)
                .put("netWork", "wifi")
                .put("qudao", "xiaomi")
                .put("requestMethod", "cam_iface46/loginnew.action")
                .put("shebeixinghao", "e3q")
                .put("systemType", "android")
                .put("telephoneInfo", "12")
                .put("telephoneModel", "SM-S9280")
                .put("token", account.token)
                .put("type", "3")
                .put("userId", account.userid.toString())
                .put("userName", account.mobile)
                .put("wanxiaoVersion", 1050837101),
        )
        val u = res.optJSONObject("user") ?: throw serverError(res)
        val newToken = asString(u.opt("token"))
        val seat = rechargeSeat(res, u)
        return account.copy(
            session = session ?: account.session,
            key = key ?: account.key,
            token = newToken.ifEmpty { account.token },
            // 充值跳转入口：重登返回了就刷新，没返回保留旧值
            // （旧存档缺失时靠这次重登补取，补不到跳转走默认兜底）。
            rechargeJumpEnabled = seat.first ?: account.rechargeJumpEnabled,
            rechargeJumpUrl = seat.second ?: account.rechargeJumpUrl,
        )
    }

    /**
     * 解析登录响应里的充值跳转入口 goRechargeSeat {enabled, url}：
     * 可能挂在 user 下，也可能在响应顶层，值也可能是字符串化 JSON。
     * 解析不到返回 (null, null)，跳转时用默认入口兜底并记日志；
     * url 原样保存，是否可打开由 Account.rechargeJumpTarget 把关
     * （只认 wanxiao scheme）。
     */
    private fun rechargeSeat(
        res: JSONObject,
        user: JSONObject,
    ): Pair<Boolean?, String?> {
        val seat = asDict(user.opt("goRechargeSeat"))
            ?: asDict(res.opt("goRechargeSeat"))
            ?: return null to null
        val url = asString(seat.opt("url")).trim().ifEmpty { null }
        val enabled = Account.boolOrNull(seat.opt("enabled"))
        AppLog.log(
            "充值", "解析充值入口",
            "入口开关=" + when (enabled) {
                true -> "已开启"; false -> "未开启"; null -> "未返回"
            } + "，入口链接=" + if (url == null) "未返回" else "已返回",
        )
        return enabled to url
    }

    private fun throwIfFailed(res: JSONObject) {
        // code_ 成功为 int 0、失败为 string，统一转字符串比较（文档 P5）。
        val code = asString(res.opt("code_"))
        if (code.isNotEmpty() && code != "0") throw serverError(res)
        if (res.opt("result_") == false) throw serverError(res)
    }

    /**
     * 服务端错误：只透传中文 message_，英文原文不露。
     * 登录失效（code 100600 或文案明说）单独抛 [WanxiaoAuthExpiredException]，
     * 不把设备型号/(code:N) 等内部信息带到界面上。
     */
    private fun serverError(res: JSONObject): AppException {
        val code = asString(res.opt("code_"))
        val message = asString(res.opt("message_"))
        if (code == "100600" || message.contains("登录失效") ||
            message.contains("请重新登录")
        ) {
            return WanxiaoAuthExpiredException()
        }
        return AppException(
            if (message.containsChinese()) {
                message.substringBefore("，上次登录信息")
            } else {
                "请求失败，请稍后重试"
            }
        )
    }

    // ---- 校园卡余额 ----

    /** 原生业务通道（servicenew.action）外层结构，data 与 dataValue 放同样内容。 */
    private fun nativeServicePlain(
        account: Account,
        service: String,
        inner: JSONObject,
    ): JSONObject = JSONObject()
        .put("appcode", "M002")
        .put("customerid", account.customerid)
        .put("data", inner)
        .put("dataValue", inner)
        .put("deviceId", account.deviceId)
        .put("name", account.name)
        .put("nfcEnable", false)
        .put("qudao", "xiaomi")
        .put("requestMethod", "service_iface46/servicenew.action")
        .put("screenHeight", 1920)
        .put("screenWidth", 1080)
        .put("service", service)
        .put("serviceData", service)
        .put("systemType", "android")
        .put("telphoneinfo", "12")
        .put("telphonemodel", "SM-S9280")
        .put("userid", account.userid)
        .put("versioncode", "1050837101")
        .put("versionname", "5.8.37")

    private fun balancePlain(account: Account): JSONObject {
        val inner = JSONObject()
            .put("param", JSONObject())
            .put("command", "S01004")
            .put("subAppId", "102")
        return nativeServicePlain(account, "1001", inner)
    }

    /** 返回余额与 outid。body 含 idNo 明文 PII：不读取、不存储、不展示（文档 P7）。 */
    suspend fun queryBalance(account: Account): Pair<CardBalance, String> {
        val res = call("service_iface46/servicenew.action", balancePlain(account))
        val body = asDict(res.opt("body"))
        if (body == null || !body.has("mainFare")) throw serverError(res)
        val balance = CardBalance(
            mainFare = asDouble(body.opt("mainFare")),
            subsidyFare = asDouble(body.opt("subsidyFare")),
        )
        return balance to asString(body.opt("outid"))
    }

    // ---- 智慧水电 H5 ----

    suspend fun fetchElec(account: Account): ElecData {
        val authorize = "https://open.17wanxiao.com/api/authorize" +
            "?client_id=82505185e09042bc9cdb98eb2ede9b02&response_type=code" +
            "&redirect_uri=https%3A%2F%2Fxqh5.17wanxiao.com%2FsmartWaterAndElectricityService%2FOpenCampus%3Fnbapply%3D1" +
            "&versioncode=10543102&versionnum=1050837101" +
            "&customerId=${account.customerid}&systemType=Android&UAinfo=wanxiao" +
            "&versioncode=10589101&token=${account.session}"
        val h5Headers = mapOf(
            "User-Agent" to UA_H5,
            "x-requested-with" to "com.newcapec.mobile.ncp",
            "Origin" to "https://xqh5.17wanxiao.com",
            "Referer" to "https://xqh5.17wanxiao.com/userwaterelecmini/index.html",
        )
        val (_, finalUrl) = request(authorize, headers = h5Headers)
        val paramsIndex = finalUrl.indexOf("params=")
        if (paramsIndex < 0) throw malformed()
        val params = finalUrl.substring(paramsIndex + "params=".length)
            .split("&").first()

        val (loginData, _) = request(
            "$XQ/loginCheck",
            method = "POST",
            headers = h5Headers + mapOf(
                "Content-Type" to "application/x-www-form-urlencoded",
                "Accept" to "*/*",
            ),
            body = formBody(listOf("method" to "loginCheck", "data" to params)),
            contentType = "application/x-www-form-urlencoded",
        )
        val loginJSON = parseJSON(loginData) as? JSONObject ?: throw malformed()
        val resultData = loginJSON.opt("resultdata") as? String ?: throw malformed()
        val cipher = try {
            Base64.getDecoder().decode(resultData)
        } catch (e: Exception) {
            throw malformed()
        }
        val loginKey = keyFrom(
            timestamp = asString(loginJSON.opt("timestamp")),
            random = asString(loginJSON.opt("randomStr")),
        )
        val outerData = YigeCrypto.aesECBDecrypt(cipher, loginKey)
        val outer = parseJSON(outerData) as? JSONObject ?: throw malformed()
        val data = asDict(outer.opt("body"))?.optJSONObject("data") ?: throw malformed()
        val accountNum = asString(data.opt("outid"))
        val customerCode = asString(
            if (data.has("customerCode")) data.opt("customerCode")
            else data.opt("customerid")
        )
        val command = asString(data.opt("command")).ifEmpty { "JBSWaterElecService" }
        var jwt = cookieValue("smartWaterAndElectricityToken") ?: ""

        suspend fun service(cmd: String, extra: JSONObject = JSONObject()): JSONObject {
            val ts = System.currentTimeMillis().toString()
            val alphabet = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ"
            val rnd = (0 until 10).map { alphabet[Random.nextInt(alphabet.length)] }
                .joinToString("")
            val param = JSONObject()
                .put("cmd", cmd)
                .put("account", accountNum)
                .put("timestamp", ts)
            extra.keys().forEach { param.put(it, extra.opt(it)) }
            val inner = JSONObject()
                .put("param", String(compactJSON(param), Charsets.UTF_8))
                .put("customercode", customerCode)
                .put("method", cmd)
                .put("command", command)
            val jm = YigeCrypto.aesECBEncrypt(
                compactJSON(inner), keyFrom(timestamp = ts, random = rnd)
            )
            val (respData, _) = request(
                "$XQ/SWAEEncryptServlet",
                method = "POST",
                headers = h5Headers + mapOf(
                    "Content-Type" to "application/x-www-form-urlencoded",
                    "Authorization" to jwt,
                    "Accept" to "*/*",
                ),
                body = formBody(
                    listOf(
                        "jmData" to jm.base64(),
                        "randomStr" to rnd,
                        "timestamp" to ts,
                        "method" to cmd,
                    )
                ),
                contentType = "application/x-www-form-urlencoded",
            )
            cookieValue("smartWaterAndElectricityToken")?.let { jwt = it }
            val jr = parseJSON(respData) as? JSONObject ?: throw malformed()
            val jmData = jr.opt("jmData") as? String ?: throw malformed()
            val respCipher = try {
                Base64.getDecoder().decode(jmData)
            } catch (e: Exception) {
                throw malformed()
            }
            val respKey = keyFrom(
                timestamp = asString(jr.opt("timestamp")),
                random = asString(jr.opt("randomStr")),
            )
            val outData = YigeCrypto.aesECBDecrypt(respCipher, respKey)
            val out = parseJSON(outData) as? JSONObject ?: throw malformed()
            (out.opt("jwtToken") as? String)?.takeIf { it.isNotEmpty() }?.let { jwt = it }
            // JWT 失效时 result_ 为字符串 "false"（文档 P3），不能按布尔判断。
            if (asString(out.opt("result_")) == "false") throw serverError(out)
            return asDict(out.opt("body")) ?: JSONObject()
        }

        val bindRoom = service("getbindroom")
        val roomverify = bindRoom.opt("roomverify") as? String
        if (roomverify.isNullOrEmpty()) throw malformed()
        val index = service(
            "h5_getstuindexpage", JSONObject().put("roomverify", roomverify)
        )
        val mods = index.optJSONArray("modlist").mapObjects { it }

        // 本月用量（getusedetail 入参 businesstype 单 s、字符串，文档 P3）
        suspend fun monthUse(type: String): Double? = try {
            val detail = service(
                "getusedetail",
                JSONObject().put("businesstype", type).put("roomverify", roomverify),
            )
            asDouble(detail.opt("monthuse")) // 字符串（文档 P3）
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }

        suspend fun pick(type: String): Meter? {
            // modlist 的 bussnesstype（双 s）是整数 0/1（文档 P3）。
            val m = mods.firstOrNull { asString(it.opt("bussnesstype")) == type }
                ?: return null
            val week = m.optJSONArray("weekuselist").mapObjects { item ->
                asString(item.opt("date")) to asDouble(item.opt("use"))
            }
            return Meter(
                mac = asString(m.opt("mac")),
                name = asString(m.opt("devicename")),
                remaining = asDouble(m.opt("odd")),
                todayUse = asDouble(m.opt("todayuse")),
                price = asDouble(m.opt("price")), // price 是字符串（文档 P3）
                totalBuy = asDouble(m.opt("sumbuy")),
                isNormal = asString(m.opt("status")) == "1",
                week = week,
                monthUse = monthUse(type),
            )
        }

        return ElecData(
            room = asString(
                if (index.has("roomfullname")) index.opt("roomfullname")
                else bindRoom.opt("roomfullname")
            ),
            electricity = pick("0"),
            roomWaterMeter = pick("1"),
        )
    }

    // ---- 智慧用水 H5（饮用水记录 + 热水开阀共用通道）----

    /**
     * entrance 换到的 H5 票据：outid/source/uuid，JSESSIONID 在共享 Cookie 里。
     * customerCode/customerId/withhold/paycode 是蓝牙洗浴要用的 entrance
     * 回跳参数（有则捕获，没有为空串，调用方再用账号信息兜底）。
     */
    data class WaterH5Context(
        val outid: String,
        val source: String,
        val uuid: String,
        val customerCode: String = "",
        val customerId: String = "",
        val bluetoothWithhold: String = "",
        val bluetoothPaycode: String = "",
    )

    suspend fun waterContext(account: Account): WaterH5Context {
        val entrance = "$WATER_BASE/api/use-water/entrance" +
            "?source=wx&tVer=20260918&versionnum=1050837101" +
            "&customerId=${account.customerid}&systemType=Android&UAinfo=wanxiao" +
            "&versioncode=10589101&token=${account.session}"
        val (_, finalUrl) = request(entrance, headers = WATER_H5_HEADERS)
        val query = finalUrl.substringAfter('?', "").substringBefore('#')
            .split("&").mapNotNull { pair ->
                val i = pair.indexOf('=')
                if (i < 0) null else pair.substring(0, i) to
                    java.net.URLDecoder.decode(pair.substring(i + 1), "UTF-8")
            }.toMap()
        val outid = query["outid"] ?: ""
        val source = (query["source"] ?: "").ifEmpty { "wx" }
        // 蓝牙洗浴的 customer_code / customerid 优先取 entrance 回跳参数，
        // 键名大小写不一，逐个兜底（取不到时由洗浴控制器用账号信息兜底）。
        val customerCode = listOf("customerCode", "customer_code", "customercode")
            .firstNotNullOfOrNull { query[it]?.takeIf { v -> v.isNotEmpty() } } ?: ""
        val customerId = listOf("customerid", "customerId", "customer_id")
            .firstNotNullOfOrNull { query[it]?.takeIf { v -> v.isNotEmpty() } } ?: ""
        var uu = query["uuid"] ?: ""
        if (uu.isEmpty()) uu = customerCode
        if (uu.isEmpty()) uu = UUID.randomUUID().toString().lowercase()
        if (outid.isEmpty()) throw malformed()
        return WaterH5Context(
            outid = outid,
            source = source,
            uuid = uu,
            customerCode = customerCode,
            customerId = customerId,
            bluetoothWithhold = query["bluetooth_withhold"] ?: "",
            bluetoothPaycode = query["bluetooth_paycode"] ?: "",
        )
    }

    /** WXInvokFront 公共调用：encrypt 头 = AES-ECB("uuid-13位毫秒")。 */
    suspend fun waterInvoke(
        ctx: WaterH5Context,
        cmd: String,
        extra: JSONObject,
    ): JSONObject {
        val ts = System.currentTimeMillis().toString()
        val enc = YigeCrypto.aesECBEncrypt(
            "${ctx.uuid}-$ts".toByteArray(Charsets.UTF_8), WATER_KEY
        )
        val param = JSONObject()
            .put("cmd", cmd)
            .put("ver", "2.0")
            .put("source", ctx.source)
            .put("outid", ctx.outid)
        extra.keys().forEach { param.put(it, extra.opt(it)) }
        val (data, _) = request(
            "$WATER_BASE/api/use/water/h5/WXInvokFront/",
            method = "POST",
            headers = WATER_H5_HEADERS + mapOf(
                "encrypt" to enc.base64(),
                "timestamp" to ts,
                "uuid" to ctx.uuid,
                "Content-Type" to "application/x-www-form-urlencoded;charset=UTF-8",
                "Origin" to "https://xqh5.17wanxiao.com",
                "Referer" to "https://xqh5.17wanxiao.com/",
            ),
            body = formBody(
                listOf(
                    "param" to String(compactJSON(param), Charsets.UTF_8),
                    "source" to ctx.source,
                )
            ),
            contentType = "application/x-www-form-urlencoded;charset=UTF-8",
        )
        val jj = parseJSON(data) as? JSONObject ?: throw malformed()
        // 业务结果可能在字符串化的 body 里。
        return asDict(jj.opt("body")) ?: jj
    }

    suspend fun fetchDrinkingWater(account: Account): DrinkingWater {
        val ctx = waterContext(account)
        val month = SimpleDateFormat("yyyy-MM", Locale.US).format(Date())
        val tsFormatter = SimpleDateFormat("yyMMddHHmmss", Locale.US)

        val rawRecords = mutableListOf<JSONObject>()
        var totalFare = 0.0
        var page = 1
        while (page <= 20) {
            val res = waterInvoke(
                ctx, "getwaterconsume",
                JSONObject()
                    .put("page_index", page)
                    .put("month", month)
                    .put("page_rows", 50)
                    .put("outid", ctx.outid)
                    .put("timestamp", tsFormatter.format(Date())),
            )
            if (asString(res.opt("result")) != "0") {
                val message = asString(res.opt("message"))
                throw AppException(
                    if (message.containsChinese()) message else "请求失败，请稍后重试"
                )
            }
            val d = res.optJSONObject("data") ?: JSONObject()
            val batch = d.optJSONArray("data").mapObjects { it }
            rawRecords.addAll(batch)
            totalFare = asDouble(d.opt("totalfare"))
            val total = asDouble(d.opt("totalcount")).toInt()
            if (batch.isEmpty() || rawRecords.size >= total) break
            page += 1
        }

        // 文档 P2：sum_use 单位不固定（升/分钟），sum_time 可能是复合形式。
        // 带「升」后缀的数值实际以 0.1 升为单位，须 ÷10 才是升（证据链见
        // iOS WanxiaoClient.fetchDrinkingWater 注释，2026-12-21 真机对账）。
        // 计时计费记录（「30分钟」）不计入升数；翻页按 recno 去重防算大。
        val seenRecno = mutableSetOf<String>()
        val deduped = rawRecords.filter { x ->
            val recno = asString(x.opt("recno"))
            recno.isEmpty() || seenRecno.add(recno)
        }
        val records = deduped.map { x ->
            val sumUse = asString(x.opt("sum_use"))
            val liters = if (sumUse.endsWith("升")) {
                sumUse.dropLast(1).toDoubleOrNull()?.div(10)
            } else null
            WaterRecord(
                time = asString(
                    if (x.has("end_opdt")) x.opt("end_opdt") else x.opt("start_opdt")
                ),
                place = asString(x.opt("modname")),
                liters = liters,
                fare = asDouble(x.opt("opfare")),
                seconds = parseDuration(asString(x.opt("sum_time"))),
            )
        }
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val todayRecords = records.filter { it.time.startsWith(today) }
        return DrinkingWater(
            month = month,
            todayLiters = todayRecords.mapNotNull { it.liters }.sum(),
            todayCount = todayRecords.size,
            monthLiters = records.mapNotNull { it.liters }.sum(),
            monthCount = records.size,
            timedCount = records.count { it.liters == null },
            monthFare = if (totalFare > 0) totalFare else records.sumOf { it.fare },
            records = records,
        )
    }

    // ---- 热水开阀（zfb*，limittype=2；真实出水扣费，勿在测试中调用）----

    /** result 非 "0" 时抛服务端中文 message。 */
    private fun throwIfWaterFailed(res: JSONObject) {
        val result = asString(res.opt("result"))
        if (result.isNotEmpty() && result != "0") {
            val message = asString(res.opt("message"))
            throw AppException(
                if (message.containsChinese()) message else "请求失败，请稍后重试"
            )
        }
    }

    /** 卡余额 + 热水单次限额。 */
    suspend fun hotWaterInfo(ctx: WaterH5Context): HotWaterInfo {
        val bal = waterInvoke(
            ctx, "zfbgetcustoddfare", JSONObject().put("timestamp", ts14())
        )
        throwIfWaterFailed(bal)
        val limitRes = waterInvoke(
            ctx, "zfbquerylimit",
            JSONObject().put("limittype", 2).put("timestamp", ts14()),
        )
        throwIfWaterFailed(limitRes)
        val d = limitRes.optJSONObject("data") ?: JSONObject()
        return HotWaterInfo(
            balance = asDouble(bal.opt("oddfare")),
            limit = HotWaterLimit(
                maxFareFen = asDouble(d.opt("max_fare_limit")).toInt(),
                maxTimeMinutes = asDouble(d.opt("max_time_limit")).toInt(),
            ),
        )
    }

    /** 保存热水限额（金额分、时长分钟）。 */
    suspend fun saveHotWaterLimit(ctx: WaterH5Context, limit: HotWaterLimit) {
        val res = waterInvoke(
            ctx, "zfbsavelimit",
            JSONObject()
                .put("limittype", 2)
                .put("max_fare_limit", limit.maxFareFen)
                .put("max_time_limit", limit.maxTimeMinutes)
                .put("timestamp", ts14()),
        )
        throwIfWaterFailed(res)
    }

    /** opresult 判定（hot-water-api.md 4.3）：0 成功 / 2 处理中 / 9 占用 / 10 余额不足。 */
    private fun valveError(opresult: String, opmsg: String, termStatus: String): AppException =
        when (opresult) {
            "9" -> AppException("这台设备正被他人使用，请换一台空闲设备")
            "10" -> AppException("校园卡余额不足，请先充值")
            else -> when {
                opmsg.isNotEmpty() && opmsg.containsChinese() ->
                    AppException("开阀失败：$opmsg")
                termStatus == "2" || termStatus == "4" ->
                    AppException("设备异常，请换一台设备或用完美校园蓝牙开阀")
                termStatus == "3" ->
                    AppException("这台设备正被他人使用，请换一台空闲设备")
                else -> AppException("开阀失败，请确认终端码后重试")
            }
        }

    private data class ValveFields(
        val data: JSONObject,
        val opresult: String,
        val opmsg: String,
        val termStatus: String,
    )

    private fun valveFields(res: JSONObject): ValveFields {
        val d = res.optJSONObject("data") ?: JSONObject()
        // opresult/opmsg 可能在 data 里，也可能在顶层，两种都接。
        fun pick(name: String): String =
            asString(d.opt(name)).ifEmpty { asString(res.opt(name)) }
        return ValveFields(d, pick("opresult"), pick("opmsg"), pick("term_status"))
    }

    /**
     * 开阀：termcode（6 位终端码）与 qrContent（扫码内容最后一段）二选一。
     * opresult=2 处理中时立即轮询确认；拿到 termid/recno 即返回会话，
     * 使用中状态由调用方继续 5 秒轮询。
     */
    suspend fun openHotWaterValve(
        ctx: WaterH5Context,
        termcode: String?,
        qrContent: String?,
        limit: HotWaterLimit,
    ): HotWaterSession {
        val extra = JSONObject()
            .put("paycode", JSONObject.NULL)
            .put("max_fare_limit", limit.maxFareFen)
            .put("max_time_limit", limit.maxTimeMinutes)
            .put("scene", 1)
            .put("timestamp", ts14())
        val cmd: String
        if (termcode != null) {
            cmd = "zfbtermcodeopenvalve"
            extra.put("termcode", termcode)
        } else {
            cmd = "zfbscanopenvalve"
            extra.put("qrcontent", qrContent ?: "")
        }
        val res = waterInvoke(ctx, cmd, extra)
        throwIfWaterFailed(res)
        val fields = valveFields(res)
        val termid = asString(fields.data.opt("termid"))
        val recno = asString(fields.data.opt("recno"))
        return when (fields.opresult) {
            "0" -> {
                if (termid.isEmpty() || recno.isEmpty()) throw malformed()
                HotWaterSession(
                    termid = termid,
                    recno = recno,
                    startOpdt = asString(fields.data.opt("start_opdt")),
                    startedAtMillis = System.currentTimeMillis(),
                )
            }
            "2" -> {
                if (termid.isEmpty() || recno.isEmpty()) {
                    throw valveError(fields.opresult, fields.opmsg, fields.termStatus)
                }
                val session = HotWaterSession(
                    termid = termid,
                    recno = recno,
                    startOpdt = asString(fields.data.opt("start_opdt")),
                    startedAtMillis = System.currentTimeMillis(),
                )
                // 指令已下发：每秒轮询确认，直到 opresult=0 或 term_status=1；
                // 超时仍处理中也返回会话，交给使用中轮询继续确认。
                repeat(10) {
                    delay(1_000)
                    val status = pollHotWaterValve(ctx, session)
                    if (status.opresult == "0" || status.termStatus == "1") {
                        return session
                    }
                    if (status.opresult == "9" || status.opresult == "10") {
                        throw valveError(status.opresult, status.opmsg, status.termStatus)
                    }
                }
                session
            }
            else -> throw valveError(fields.opresult, fields.opmsg, fields.termStatus)
        }
    }

    /**
     * 轮询阀门/用水状态。withLimitType 时带 limittype=2（使用中轮询），
     * 关阀确认轮询不带（hot-water-api.md 4.5）。
     */
    suspend fun pollHotWaterValve(
        ctx: WaterH5Context,
        session: HotWaterSession,
        withLimitType: Boolean = true,
    ): HotWaterStatus {
        val extra = JSONObject()
            .put("termid", session.termid)
            .put("recno", session.recno)
            .put("timestamp", ts14())
        if (withLimitType) extra.put("limittype", 2)
        val res = waterInvoke(ctx, "zfbgetcontroltermbyrecno", extra)
        throwIfWaterFailed(res)
        val fields = valveFields(res)
        return HotWaterStatus(
            opresult = fields.opresult,
            opmsg = fields.opmsg,
            termStatus = fields.termStatus,
            endType = asString(fields.data.opt("end_type")),
            startOpdt = asString(fields.data.opt("start_opdt")),
            currentOpdt = asString(fields.data.opt("current_opdt")),
        )
    }

    /** 关阀（结束用水）。opresult=2 时每秒轮询确认（不带 limittype）。 */
    suspend fun closeHotWaterValve(ctx: WaterH5Context, session: HotWaterSession) {
        val res = waterInvoke(
            ctx, "zfbtermcodeclosevalve",
            JSONObject()
                .put("termid", session.termid)
                .put("recno", session.recno)
                .put("timestamp", ts14()),
        )
        val result = asString(res.opt("result"))
        if (result.isNotEmpty() && result != "0") {
            val message = asString(res.opt("message"))
            throw AppException(
                if (message.containsChinese()) "关阀失败：$message"
                else "关阀失败，请稍后再试"
            )
        }
        val fields = valveFields(res)
        if (fields.opresult == "0" || fields.termStatus == "0") return
        if (fields.opresult == "2") {
            repeat(6) {
                delay(1_000)
                val status = pollHotWaterValve(ctx, session, withLimitType = false)
                if (status.opresult == "0" || status.termStatus == "0") return
            }
        }
        throw AppException("关阀失败，请稍后再试")
    }

    // ---- 蓝牙洗浴（蓝牙水控，接口文档见仓库外《蓝牙洗浴接口文档》）----
    // 业务命令走 WXInvokFront（同热水通道）；帧编解码走 blueInvokFront：
    // 表单 method+param、无 encrypt/timestamp/uuid 头，响应直接是 JSON。

    /** blueInvokFront 公共调用：param.cmd 与 method 相同，响应不包 body。 */
    suspend fun blueInvoke(method: String, extra: JSONObject): JSONObject {
        val param = JSONObject().put("cmd", method)
        extra.keys().forEach { param.put(it, extra.opt(it)) }
        val (data, _) = request(
            "$WATER_BASE/api/use/water/h5/blueInvokFront",
            method = "POST",
            headers = WATER_H5_HEADERS + mapOf(
                "Content-Type" to "application/x-www-form-urlencoded;charset=UTF-8",
                "Origin" to "https://xqh5.17wanxiao.com",
                "Referer" to "https://xqh5.17wanxiao.com/",
            ),
            body = formBody(
                listOf(
                    "method" to method,
                    "param" to String(compactJSON(param), Charsets.UTF_8),
                )
            ),
            contentType = "application/x-www-form-urlencoded;charset=UTF-8",
        )
        val jj = parseJSON(data) as? JSONObject ?: throw malformed()
        // 文档说响应直接是结果对象；个别部署可能仍包一层 body
        // （{"result":200,"message":...,"body":{...}}，同 getWaterParam
        // 实测外壳）。外壳的 result 是数字状态码、帧 result 是 16 进制
        // 字符串：有 body 且顶层 result 不是帧字符串、顶层也没有
        // type/R1 时必须解 body，否则会把状态码 200 当帧写给终端、
        // 或把 type 读成 0 导致开阀应答永远对不上号。
        val body = asDict(jj.opt("body"))
        if (body != null) {
            val topResult = jj.opt("result")
            val topIsFrame = topResult is String &&
                topResult.length >= 8 &&
                topResult.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
            if (!topIsFrame && !jj.has("type") && !jj.has("R1")) return body
        }
        return jj
    }

    /**
     * customerid 等标识：纯数字时按整数传（与 iOS/H5 parseInt 后的值
     * 一致），非纯数字原样传字符串。安卓此前一律传字符串，下单等
     * 接口若按整数校验会直接 retcode 失败。
     */
    private fun idValue(raw: String): Any =
        raw.toLongOrNull() ?: raw

    /** 业务字段防御式查找：顶层 → data → body（外壳层级不一）。 */
    private fun bathField(res: JSONObject, name: String): Any? {
        if (res.has(name) && !res.isNull(name)) return res.opt(name)
        asDict(res.opt("data"))?.let {
            if (it.has(name) && !it.isNull(name)) return it.opt(name)
        }
        asDict(res.opt("body"))?.let {
            if (it.has(name) && !it.isNull(name)) return it.opt(name)
        }
        return null
    }

    /**
     * 取云端出帧（result 字段的 16 进制帧）；拿不到合法帧按服务器
     * 错误抛中文，文案带命令名以便与下单/断开失败区分。
     */
    suspend fun blueFrame(method: String, extra: JSONObject): String {
        val res = blueInvoke(method, extra)
        val frame = asString(res.opt("result")).trim()
        val isHexFrame = frame.length >= 8 && frame.length % 2 == 0 &&
            frame.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
        if (!isHexFrame) {
            // 命令名只进诊断日志（调用方记了阶段），上屏只给中文结论。
            throw AppException("服务器生成指令失败，请稍后重试")
        }
        return frame
    }

    /**
     * GetKey：取认证帧与 R1（R1 原样保留类型，之后每条命令带回）。
     * customer_code 传字符串、customerid 纯数字按整数（同 iOS）。
     */
    suspend fun bathGetKey(
        customerCode: String,
        customerid: String,
    ): Pair<String, Any?> {
        val res = blueInvoke(
            "GetKey",
            JSONObject()
                .put("customer_code", customerCode)
                .put("customerid", idValue(customerid)),
        )
        val frame = asString(res.opt("result")).trim()
        val r1 = res.opt("R1")
        val isHexFrame = frame.length >= 8 && frame.length % 2 == 0 &&
            frame.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
        if (!isHexFrame || r1 == null || asString(r1).isEmpty()) {
            throw AppException("服务器生成指令失败，请稍后重试")
        }
        return frame to r1
    }

    /**
     * 解析终端通知整帧。R1/R2 原样带回（类型不限于字符串），
     * 未知时传空串、键始终带上。
     */
    suspend fun blueNotiResult(dataHex: String, r1: Any?, r2: Any?): JSONObject {
        // R1/R2 键始终带上（未知时空串，同 iOS/H5）：缺键时云端
        // 可能直接解帧失败，type=1 认证应答就永远解析不出来。
        val extra = JSONObject()
            .put("data", dataHex)
            .put("R1", r1 ?: "")
            .put("R2", r2 ?: "")
        return blueInvoke("GetNotiResult", extra)
    }

    /**
     * retcode 判定：100 成功；失败透传中文 retmsg/message，
     * retcode 只进诊断日志（ServerCodeException.code），不上屏。
     * [requireRetcode] 时 retcode 缺失也算失败（下单必须明确成功，
     * 不能拿不到 retcode 就把空 totermdata 当成功往下走）。
     */
    private fun throwIfBathFailed(
        res: JSONObject,
        fallback: String,
        requireRetcode: Boolean = false,
    ) {
        val retcode = asString(bathField(res, "retcode"))
        if (retcode == "100") return
        if (retcode.isEmpty() && !requireRetcode) return
        val message = asString(bathField(res, "retmsg"))
            .ifEmpty { asString(bathField(res, "message")) }
            .ifEmpty { asString(bathField(res, "msg")) }
        throw ServerCodeException(
            if (message.containsChinese()) message else fallback,
            retcode.ifEmpty { "缺失" },
        )
    }

    /**
     * 平台默认蓝牙限额（getWaterParam）+ 代扣标记（若响应带）。
     * 返回限额（金额分/时长分钟）与 (withhold, paycode)。
     */
    suspend fun bathDefaultLimit(
        ctx: WaterH5Context,
    ): Triple<HotWaterLimit, String, String> {
        val res = waterInvoke(ctx, "getWaterParam", JSONObject())
        throwIfBathFailed(res, "获取洗浴限额失败，请稍后重试")
        val limit = HotWaterLimit(
            maxFareFen = asDouble(bathField(res, "water_maxopfare")).toInt(),
            maxTimeMinutes = asDouble(bathField(res, "water_maxtime")).toInt(),
        )
        return Triple(
            limit,
            asString(bathField(res, "bluetooth_withhold")),
            asString(bathField(res, "bluetooth_paycode")),
        )
    }

    /** 已绑定蓝牙水控终端列表（GetWaterTermList）。 */
    suspend fun bathDeviceList(
        ctx: WaterH5Context,
        customerid: String,
    ): List<BleBathDevice> {
        val res = waterInvoke(
            ctx, "GetWaterTermList",
            JSONObject()
                .put("customerid", idValue(customerid))
                .put("timestamp", System.currentTimeMillis()),
        )
        throwIfBathFailed(res, "获取洗浴设备失败，请稍后重试")
        val rec = res.optJSONArray("rec")
            ?: res.optJSONObject("data")?.optJSONArray("rec")
        return rec.mapObjects { item ->
            fun pick(vararg names: String): String =
                names.firstNotNullOfOrNull {
                    asString(item.opt(it)).takeIf { v -> v.isNotEmpty() }
                } ?: ""
            val rawTermName = pick("TERMNAME", "termname", "termName")
            BleBathDevice(
                // 终端码是 6 位数字，服务端若按数字返回会丢前导 0，补齐。
                termName = if (rawTermName.all { it.isDigit() } &&
                    rawTermName.length in 1..5
                ) {
                    rawTermName.padStart(6, '0')
                } else {
                    rawTermName
                },
                poscode = pick("POSCODE", "poscode"),
                memo = pick("MEMO", "memo"),
                id = pick("ID", "id"),
            )
        }
    }

    /**
     * 绑定 / 改备注 / 删除终端（EditWaterTerm，optype 0/1/2）。
     * 返回 (retcode, retmsg)：100 成功，200 已存在，由调用方判读。
     */
    suspend fun editBathDevice(
        ctx: WaterH5Context,
        optype: Int,
        poscodeDecimal: Long,
        customerid: String,
        memo: String,
        id: String,
    ): Pair<Int, String> {
        val extra = JSONObject()
            .put("optype", optype)
            .put("poscode", poscodeDecimal)
            .put("customerid", idValue(customerid))
            .put("outid", ctx.outid)
            .put("memo", memo)
            .put("timestamp", System.currentTimeMillis())
        val idNumber = id.toLongOrNull()
        if (idNumber != null) extra.put("id", idNumber) else extra.put("id", id)
        val res = waterInvoke(ctx, "EditWaterTerm", extra)
        return asDouble(bathField(res, "retcode")).toInt() to
            asString(bathField(res, "retmsg"))
                .ifEmpty { asString(bathField(res, "message")) }
    }

    /**
     * 蓝牙开阀下单（WaterPayRequest）：返回给终端的 totermdata 与卡余额（分）。
     * poscode/randomnum 是 16 进制字符串转成的十进制整数（调用方换算）；
     * customerid 纯数字按整数传（同 iOS）。retcode 必须明确为 100，
     * 失败透传服务端 retmsg（不再笼统报断开/服务器异常）。
     * oddfare 文档口径是分（整数）；若服务端实际回元的小数
     * （如 "3.22"，同 zfbgetcustoddfare 口径），按元换算成分，
     * 避免余额显示成 ¥0.03、余额校验判断失真。原始值随结果返回
     * 供诊断日志核对口径。
     */
    suspend fun bathPayRequest(
        ctx: WaterH5Context,
        customerid: String,
        poscodeDecimal: Long,
        poscodeRaw: String,
        randomnumDecimal: Long,
    ): BleBathOrder {
        val now = System.currentTimeMillis()
        val stamp = SimpleDateFormat("yyyyMMddHHmmss", Locale.US).format(Date(now))
        val outTradeNo = stamp + "%03d".format(now % 1000) + poscodeRaw +
            "%06d".format(Random.nextInt(1_000_000))
        val res = waterInvoke(
            ctx, "WaterPayRequest",
            JSONObject()
                .put("order_mode", "bluetoothwater")
                .put("customerid", idValue(customerid))
                .put("acccode", 216)
                .put("scene_info", "蓝牙水控ant_mini")
                .put("out_trade_no", outTradeNo)
                .put("opdt", SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                    .format(Date(now)))
                .put("poscode", poscodeDecimal)
                .put("randomnum", randomnumDecimal),
        )
        throwIfBathFailed(res, "下单失败，请重试", requireRetcode = true)
        val totermdata = asString(bathField(res, "totermdata"))
        if (totermdata.isEmpty()) {
            throw ServerCodeException(
                "下单失败：服务器没有返回开阀数据，请重试",
                asString(bathField(res, "retcode")),
            )
        }
        val oddfareRaw = bathField(res, "oddfare")
        val oddfareValue = asDouble(oddfareRaw)
        val oddfareFen = if (oddfareValue % 1.0 != 0.0) {
            // 非整数只能是元口径（分口径必为整数）。
            kotlin.math.round(oddfareValue * 100).toInt()
        } else {
            oddfareValue.toInt()
        }
        return BleBathOrder(
            totermdata = totermdata,
            oddfareFen = oddfareFen,
            retcode = asString(bathField(res, "retcode")),
            oddfareRaw = asString(oddfareRaw),
        )
    }

    /** 上传终端消费记录（WaterPayCommit）；retcode 100/300 视为成功。 */
    suspend fun bathPayCommit(ctx: WaterH5Context, record: String): Boolean {
        val res = waterInvoke(
            ctx, "WaterPayCommit",
            JSONObject().put("bluetooth_data", record),
        )
        val retcode = asString(bathField(res, "retcode"))
        return retcode == "100" || retcode == "300"
    }

    /** 上报用水异常（uploadAlertMsg），失败由调用方决定是否忽略。 */
    suspend fun uploadBathAlert(
        ctx: WaterH5Context,
        poscodeDecimal: Long,
        customerid: String,
        typeid: Int,
        opdt: String,
        alertmsg: String,
    ) {
        waterInvoke(
            ctx, "uploadAlertMsg",
            JSONObject()
                .put("poscode", poscodeDecimal)
                .put("customerid", idValue(customerid))
                .put("typeid", typeid)
                .put(
                    "opdt",
                    opdt.ifEmpty {
                        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                            .format(Date())
                    },
                )
                .put("title", "蓝牙水控上传异常")
                .put("alertmsg", alertmsg),
        )
    }

    // ---- JSON / 字段工具 ----

    private fun malformed() = AppException("服务器返回异常，请稍后重试")

    private fun compactJSON(obj: JSONObject): ByteArray =
        obj.toString().toByteArray(Charsets.UTF_8)

    private fun parseJSON(data: ByteArray): Any? = try {
        val text = String(data, Charsets.UTF_8).trim()
        when {
            text.startsWith("{") -> JSONObject(text)
            text.startsWith("[") -> JSONArray(text)
            else -> null
        }
    } catch (e: Exception) {
        null
    }

    /** 值可能是对象，也可能是字符串化的 JSON（body 字段）。 */
    private fun asDict(value: Any?): JSONObject? = when (value) {
        is JSONObject -> value
        is String -> parseJSON(value.toByteArray(Charsets.UTF_8)) as? JSONObject
        else -> null
    }

    /** 字段可能是字符串或数字（文档 P3），统一转 Double。 */
    private fun asDouble(value: Any?): Double = when (value) {
        is Number -> value.toDouble()
        is String -> value.toDoubleOrNull() ?: 0.0
        else -> 0.0
    }

    private fun asString(value: Any?): String = when (value) {
        is String -> value
        is Number -> {
            val d = value.toDouble()
            // 整数型数字不带 .0（bussnesstype/status 等靠字符串比较）。
            if (d == d.toLong().toDouble() && kotlin.math.abs(d) < 1e15) {
                d.toLong().toString()
            } else d.toString()
        }
        is Boolean -> value.toString()
        else -> ""
    }

    private fun String.containsChinese(): Boolean =
        any { it.code in 0x4E00..0x9FFF }

    private fun ByteArray.base64(): String = Base64.getEncoder().encodeToString(this)

    private fun <T> JSONArray?.mapObjects(transform: (JSONObject) -> T): List<T> {
        if (this == null) return emptyList()
        val out = ArrayList<T>(length())
        for (i in 0 until length()) optJSONObject(i)?.let { out.add(transform(it)) }
        return out
    }

    companion object {
        private const val ROOT = "https://app.17wanxiao.com/campus/"
        private const val UA_APP =
            "Dalvik/2.1.0 (Linux; U; Android 12; SM-S9280 Build/0f99503.1)"
        private const val UA_H5 =
            "Mozilla/5.0 (Linux; Android 12; SM-S9280 Build/V417IR; wv) " +
                "AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 " +
                "Chrome/110.0.5481.154 Mobile Safari/537.36 Wanxiao/5.8.9 Wmxy/5.8.37"
        private const val XQ = "https://xqh5.17wanxiao.com/smartWaterAndElectricityService"
        private const val WATER_BASE = "https://vwater.59wanmei.com/usewater"
        private val WATER_KEY = "wanmeixiaoyuan11".toByteArray(Charsets.UTF_8)

        private val WATER_H5_HEADERS = mapOf(
            "User-Agent" to UA_H5,
            "systemtype" to "Android",
            "uainfo" to "wanxiao",
            "versioncode" to "10589101",
            "versionnum" to "1050837101",
            "x-requested-with" to "com.newcapec.mobile.ncp",
        )

        /** key_from：ts 前/后 6 位 + 10 位 randomStr（与参考实现一致）。 */
        fun keyFrom(timestamp: String, random: String): ByteArray {
            var n = 0
            for (ch in timestamp) {
                n = (10 * n + (ch.digitToIntOrNull() ?: 0)) % 8
            }
            val prefix = if (n % 2 == 1) timestamp.take(6) else timestamp.takeLast(6)
            return (prefix + random).toByteArray(Charsets.UTF_8)
        }

        /** zfb* 命令的 param.timestamp 必须是 14 位 YYYYMMDDHHMMSS（hot-water-api.md 2.3）。 */
        fun ts14(): String =
            SimpleDateFormat("yyyyMMddHHmmss", Locale.US).format(Date())

        /** 解析 "45秒" / "7分钟14秒" / "30分钟" 为秒（文档 P2）。 */
        fun parseDuration(text: String): Int {
            var seconds = 0
            var number = ""
            var i = 0
            while (i < text.length) {
                val ch = text[i]
                when {
                    ch.isDigit() -> number += ch
                    text.startsWith("分钟", i) -> {
                        seconds += (number.toIntOrNull() ?: 0) * 60
                        number = ""
                        i += 1
                    }
                    ch == '秒' -> {
                        seconds += number.toIntOrNull() ?: 0
                        number = ""
                    }
                }
                i += 1
            }
            return seconds
        }

        // 共享 Cookie 存储（对齐 iOS HTTPCookieStorage.shared）：只存内存。
        private val cookies = mutableMapOf<String, String>()

        @Synchronized
        private fun storeCookies(headers: List<Pair<String, String>>) {
            for ((name, value) in headers) {
                if (!name.equals("set-cookie", ignoreCase = true)) continue
                val pair = value.split(";").firstOrNull()?.trim() ?: continue
                val eq = pair.indexOf('=')
                if (eq > 0) {
                    val cookieName = pair.substring(0, eq).trim()
                    val cookieValue = pair.substring(eq + 1).trim()
                    if (cookieValue.isEmpty()) cookies.remove(cookieName)
                    else cookies[cookieName] = cookieValue
                }
            }
        }

        @Synchronized
        private fun cookieHeader(): String? =
            if (cookies.isEmpty()) null
            else cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }

        @Synchronized
        private fun cookieValue(name: String): String? = cookies[name]
    }
}
