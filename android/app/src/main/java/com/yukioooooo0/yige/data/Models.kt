package com.yukioooooo0.yige.data

import org.json.JSONObject

/** 完美校园账号（存加密存储）。不含 idNo 等 PII。字段对齐 iOS Account。 */
data class Account(
    var mobile: String,
    var deviceId: String,
    var session: String,
    var key: String,
    var token: String,
    var userid: Int,
    var name: String,
    var customerid: Int,
    var school: String,
    var cardNo: String,
    var outid: String? = null,
    // 充值相关登录字段（loginnew 返回）：haveThirdPay 是否开通第三方充值、
    // caskDesk 是否收银台模式（下单带 type:"4"）、idType 即登录返回的 type。
    // 旧账号存档没有这三个字段，为 null；充值前静默重登补取（AppState）。
    var haveThirdPay: Boolean? = null,
    var caskDesk: Boolean? = null,
    var idType: Int? = null,
) {
    /** 充值字段是否齐全；缺失时充值前先静默重登补取。 */
    val hasRechargeFields: Boolean
        get() = haveThirdPay != null && caskDesk != null && idType != null

    fun toJson(): String = JSONObject().apply {
        put("mobile", mobile); put("deviceId", deviceId); put("session", session)
        put("key", key); put("token", token); put("userid", userid)
        put("name", name); put("customerid", customerid); put("school", school)
        put("cardNo", cardNo); put("outid", outid ?: JSONObject.NULL)
        put("haveThirdPay", haveThirdPay ?: JSONObject.NULL)
        put("caskDesk", caskDesk ?: JSONObject.NULL)
        put("idType", idType ?: JSONObject.NULL)
    }.toString()

    companion object {
        fun fromJson(s: String): Account? = try {
            val o = JSONObject(s)
            Account(
                mobile = o.optString("mobile"), deviceId = o.optString("deviceId"),
                session = o.optString("session"), key = o.optString("key"),
                token = o.optString("token"), userid = o.optInt("userid"),
                name = o.optString("name"), customerid = o.optInt("customerid"),
                school = o.optString("school"), cardNo = o.optString("cardNo"),
                outid = if (o.isNull("outid")) null else o.optString("outid").ifEmpty { null },
                haveThirdPay = boolOrNull(o.opt("haveThirdPay")),
                caskDesk = boolOrNull(o.opt("caskDesk")),
                idType = intOrNull(o.opt("idType")),
            )
        } catch (e: Exception) { null }

        /** 登录字段类型不一（布尔/字符串/数字都出现过），统一宽容解析；缺失为 null。 */
        fun boolOrNull(value: Any?): Boolean? = when (value) {
            is Boolean -> value
            is Number -> value.toInt() != 0
            is String -> when (value.trim().lowercase()) {
                "true", "1" -> true
                "false", "0" -> false
                else -> null
            }
            else -> null
        }

        fun intOrNull(value: Any?): Int? = when (value) {
            is Number -> value.toInt()
            is String -> value.trim().toIntOrNull()
                ?: value.trim().toDoubleOrNull()?.toInt()
            else -> null
        }
    }
}

/** 请假平台账号（存加密存储，密码不回显、不打日志）。 */
data class LeaveCredential(val studentId: String, val password: String) {
    fun toJson(): String = JSONObject().apply {
        put("studentId", studentId); put("password", password)
    }.toString()

    companion object {
        fun fromJson(s: String): LeaveCredential? = try {
            val o = JSONObject(s)
            LeaveCredential(o.optString("studentId"), o.optString("password"))
        } catch (e: Exception) { null }
    }
}

data class CardBalance(val mainFare: Double, val subsidyFare: Double) {
    val total: Double get() = mainFare + subsidyFare
    // 注意：lastFareDate 是后端刷新时间，不是消费时间，不展示（文档 P1）。
}

// ---- 校园卡充值（第三方支付，只走银盛 H5 一条线）----

/**
 * 充值渠道（SY_CZ_NEW001 的 gateways 项）。gatewayName 是接口原样名称
 * （如「银盛H5」），界面不改名；下单时 gateway_id/gateway_type/
 * isPrepay/popupflag 原样回传。
 */
data class RechargeGateway(
    val gatewayId: String,
    val gatewayName: String,
    val gatewayType: String,
    val payType: String,
    val isPrepay: Boolean,
    val popupflag: Boolean,
)

/**
 * 下单（SY_CZ002）后解析出的收银台入口，形态不定，三种都接：
 * 直接链接、表单（action + 字段）、整段 HTML 表单页。
 * 链接可能是 https 收银台，也可能是 alipays:// 等外部 scheme，
 * 由界面层决定 WebView 打开还是交系统打开。
 */
sealed interface RechargeCheckout {
    data class Url(val url: String) : RechargeCheckout
    data class Form(
        val action: String,
        val method: String,
        val fields: List<Pair<String, String>>,
    ) : RechargeCheckout
    data class Html(val html: String) : RechargeCheckout
}

data class Meter(
    val mac: String,
    val name: String,
    val remaining: Double,   // 电表剩余度数 / 水表剩余吨数
    val todayUse: Double,
    val price: Double,
    val totalBuy: Double,
    val isNormal: Boolean,
    val week: List<Pair<String, Double>>,
    val monthUse: Double?,
) {
    /** 预计可用天数：按近 7 天平均用量估算，无数据返回 null。 */
    val estimatedDays: Double?
        get() {
            val uses = week.map { it.second }.filter { it > 0 }
            if (uses.isEmpty()) return null
            val avg = uses.sum() / uses.size
            return if (avg > 0) remaining / avg else null
        }
}

data class ElecData(
    val room: String,
    val electricity: Meter?,
    val roomWaterMeter: Meter?,
) {
    /** 平原一卡通_海棠苑_6A2层_6A211房间 -> 海棠苑-6A211房间（对齐 iOS 展示）。 */
    val roomShort: String
        get() {
            val parts = room.split("_")
            if (parts.size < 4) return room
            return "${parts[1]}-${parts[3]}"
        }
}

data class WaterRecord(
    val time: String,
    val place: String,
    val liters: Double?,     // 计时计费记录为 null（文档 P2）
    val fare: Double,
    val seconds: Int,
)

data class DrinkingWater(
    val month: String,
    val todayLiters: Double,
    val todayCount: Int,
    val monthLiters: Double,
    val monthCount: Int,
    val timedCount: Int,
    val monthFare: Double,
    val records: List<WaterRecord>,
)

// ---- 智慧用水 · 热水开阀（docs/hot-water-api.md）----

data class HotWaterLimit(val maxFareFen: Int, val maxTimeMinutes: Int) {
    val isSet: Boolean get() = maxFareFen > 0 && maxTimeMinutes > 0
    val fareYuanText: String get() = "¥%.2f".format(maxFareFen / 100.0)
    /** 限额统一文案：首页折叠行、展开卡、开阀确认共用同一说法。 */
    val summaryText: String get() = "单次限额 $fareYuanText · 单次时长 $maxTimeMinutes 分钟"
}

data class HotWaterInfo(val balance: Double, val limit: HotWaterLimit)

data class HotWaterSession(
    val termid: String,
    val recno: String,
    val startOpdt: String,
    val startedAtMillis: Long,
) {
    fun toJson(): String = JSONObject().apply {
        put("termid", termid); put("recno", recno)
        put("startOpdt", startOpdt); put("startedAtMillis", startedAtMillis)
    }.toString()

    companion object {
        fun fromJson(s: String): HotWaterSession? = try {
            val o = JSONObject(s)
            HotWaterSession(
                o.optString("termid"), o.optString("recno"),
                o.optString("startOpdt"), o.optLong("startedAtMillis"),
            )
        } catch (e: Exception) { null }
    }
}

// ---- 智慧用水 · 蓝牙洗浴（蓝牙水控）----

/**
 * 已绑定蓝牙水控终端（GetWaterTermList 的 rec 项）。
 * termName 是设备显示的 6 位终端码（BLE 广播名 BT<码>）；poscode/id 原样保留字符串，
 * 需要十进制整数时由调用方换算（绑定时 poscode 是 16 进制字符串）。
 * 蓝牙限额复用 [HotWaterLimit]（同为金额分/时长分钟），但存在手机本地。
 */
data class BleBathDevice(
    val termName: String,
    val poscode: String,
    val memo: String,
    val id: String,
) {
    val displayName: String get() = memo.ifEmpty { "洗浴设备 $termName" }
}

/**
 * 蓝牙开阀下单结果（WaterPayRequest）：totermdata 写终端，oddfareFen 卡余额（分）。
 * retcode/oddfareRaw 只进诊断日志（核对服务端单位口径），不上屏。
 */
data class BleBathOrder(
    val totermdata: String,
    val oddfareFen: Int,
    val retcode: String = "",
    val oddfareRaw: String = "",
)

data class HotWaterStatus(
    val opresult: String,
    val opmsg: String,
    val termStatus: String,
    val endType: String,
    val startOpdt: String,
    val currentOpdt: String,
) {
    val isRunning: Boolean get() = endType == "0" && termStatus == "1"
}

// ---- 请假平台 ----

data class LeaveStudent(val name: String, val className: String, val xqId: String)

data class LeaveRecord(
    val id: String,
    val type: Int,           // 1 事假 / 2 病假
    val state: Int,          // -1 审批中 / 0 待审批 / 1 已撤销 / 2 被驳回 / >=3 已通过
    val hours: Double?,
    val gateType: Int,       // 1 出校门 / 2 不出
    val applyTime: String,
    val beginTime: String,
    val endTime: String,
) {
    val typeText: String get() = if (type == 1) "事假" else "病假"
    val isPending: Boolean get() = state == -1 || state == 0
    /** 已同意（已通过）：state >= 3。已撤销（1）/被驳回（2）/审批中都不算。 */
    val isApproved: Boolean get() = state >= 3
    val stateText: String
        get() = when {
            state == -1 -> "审批中"
            state == 0 -> "待审批"
            state == 1 -> "已撤销"
            state == 2 -> "被驳回"
            else -> "已通过"
        }
}

data class LeaveDetail(
    val submitter: String,
    val state: Int,
    val type: Int,
    val gateType: Int,
    val hours: Double?,
    val phone: String,
    val beginTime: String,
    val endTime: String,
    val applyTime: String,
    val parentKnown: Int,
    val parentPhone: String,
    val reason: String,
    val approver: String?,
    val approveTime: String?,
) {
    val typeText: String get() = if (type == 1) "事假" else "病假"
}

data class LeaveSubmission(
    val type: Int,
    val gateType: Int,
    val phone: String,
    val startMillis: Long,
    val endMillis: Long,
    val parentKnown: Int,
    val parentPhone: String,
    val note: String,
)

/** 销假列表项。id 为请假 id；state null=待销假 / 0 待审批 / 1 已撤销 / 2 被驳回 / 3 已通过。 */
data class EliminateRecord(
    val id: String,
    val state: Int?,
    val type: Int,
    val hours: Double?,
    val gateType: Int,
    val applyTime: String,
    val beginTime: String,
    val endTime: String,
) {
    val typeText: String get() = if (type == 1) "事假" else "病假"
    val isWaiting: Boolean get() = state == null
    val stateText: String
        get() = when (state) {
            null -> "待销假"
            0 -> "销假待审批"
            1 -> "销假已撤销"
            2 -> "销假被驳回"
            else -> "已销假"
        }
}

data class EliminateDetail(
    val xjid: String?,
    val state: Int?,
    val submitter: String,
    val type: Int,
    val gateType: Int,
    val hours: Double?,
    val beginTime: String,
    val endTime: String,
    val applyTime: String,
    val reason: String,
    val approver: String?,
    val approveTime: String?,
)

// ---- 错误（全 App 统一中文出口，英文/内部标记绝不上屏）----

open class AppException(message: String) : Exception(message)

/**
 * 带服务端业务码（retcode 等）的错误：message 是上屏中文文案，
 * code 只进诊断日志，不上屏（内部标记不上 UI 的既有规则）。
 */
class ServerCodeException(message: String, val code: String) : AppException(message)

/**
 * 完美校园登录失效（code 100600 通用失效码：被其他设备顶掉/token 过期）。
 * 文案固定简洁中文，服务端带的设备型号/(code:N) 等内部信息不上屏；
 * AppState 据此落到未登录状态（清会话、保留账号信息等重新登录）。
 */
class WanxiaoAuthExpiredException : AppException("登录已失效，请重新登录")

private fun String.containsChinese(): Boolean =
    any { it.code in 0x4E00..0x9FFF }

/**
 * 展示给用户的中文文案。取消信号返回 null（调用方不展示）；
 * 服务端中文 msg 原样保留；不含中文的描述一律换通用中文。
 */
fun Throwable.userFacingMessage(): String? {
    if (this is kotlinx.coroutines.CancellationException) return null
    val msg = message
    if (msg != null && msg.containsChinese()) {
        // 截掉服务端文案尾巴里的上次登录时间/设备型号等内部信息。
        return msg.substringBefore("，上次登录信息")
    }
    return when (this) {
        is java.net.SocketTimeoutException -> "网络连接超时，请稍后重试"
        is java.net.UnknownHostException -> "连不上服务器，请检查网络后重试"
        is java.net.ConnectException -> "连不上服务器，请稍后重试"
        is javax.net.ssl.SSLException -> "安全连接失败，请稍后重试"
        is java.io.IOException -> "网络错误，请稍后重试"
        else -> "操作失败，请稍后重试"
    }
}
