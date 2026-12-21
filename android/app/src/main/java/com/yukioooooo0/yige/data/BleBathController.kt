package com.yukioooooo0.yige.data

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.json.JSONObject

/**
 * 蓝牙洗浴（蓝牙水控）状态机：绑定/连接 → 密钥交换 → 离线记录同步 →
 * 空闲保活 / 继续用水 → 下单开阀 → 状态轮询 → 结束上传 → 断开。
 * 流程与判定按《完美校园 · 蓝牙洗浴接口文档》实现；HTTP 复用完美校园
 * 智慧用水 H5 通道（entrance/JSESSIONID/outid/uuid/encrypt 头），
 * 帧编解码走 blueInvokFront（无 encrypt 头）。
 *
 * 通知帧由单一收集协程顺序交云端 GetNotiResult 解析，再按 type 分发给
 * 等待者；保活等无等待者的应答直接忽略，不会串到下单/轮询的等待上。
 * 所有状态只在主线程协程里改；蓝牙回调只完成 Deferred / 发通道。
 */
class BleBathController(
    context: Context,
    private val accountProvider: () -> Account?,
    private val contextProvider: suspend (Boolean) -> WanxiaoClient.WaterH5Context,
    private val clientProvider: () -> WanxiaoClient,
) {

    enum class Phase { List, Connecting, Idle, Starting, Using, Ending }

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val prefs
        get() = appContext.getSharedPreferences("yige-state", Context.MODE_PRIVATE)

    var phase by mutableStateOf(Phase.List)
        private set
    var isLoading by mutableStateOf(false)
        private set
    var isEditingDevice by mutableStateOf(false)
        private set
    var loadError by mutableStateOf<String?>(null)
        private set
    var notice by mutableStateOf<String?>(null)
    var alert by mutableStateOf<String?>(null)
    var devices by mutableStateOf<List<BleBathDevice>>(emptyList())
        private set
    var platformLimit by mutableStateOf<HotWaterLimit?>(null)
        private set
    var localLimit by mutableStateOf<HotWaterLimit?>(null)
        private set
    var connectedDeviceName by mutableStateOf("")
        private set
    var connectedTermCode by mutableStateOf("")
        private set
    var statusText by mutableStateOf("")
        private set
    var amountFen by mutableIntStateOf(0)
        private set
    var cardBalanceFen by mutableStateOf<Int?>(null)
        private set
    var usageStartedAtMillis by mutableLongStateOf(0L)
        private set
    var isContinue by mutableStateOf(false)
        private set

    /** 余额低于单次限额、等用户确认继续时非空：(卡余额分, 本次限额)。 */
    var pendingLowBalance by mutableStateOf<Pair<Int, HotWaterLimit>?>(null)
        private set

    /** 本次有效限额：本地保存优先，其次平台默认，最后文档实测默认值。 */
    val effectiveLimit: HotWaterLimit
        get() = localLimit?.takeIf { it.isSet }
            ?: platformLimit?.takeIf { it.isSet }
            ?: HotWaterLimit(DEFAULT_MAX_FARE_FEN, DEFAULT_MAX_TIME_MINUTES)

    // ---- 会话内部状态（不展示）----
    private var connection: BleWaterConnection? = null
    private var ctx: WanxiaoClient.WaterH5Context? = null
    private var customerCode: String = ""
    private var customerid: String = ""
    private var bluetoothWithhold: String = ""
    private var bluetoothPaycode: String = ""
    private var r1: Any? = null
    private var r2: Any? = null
    private var poscodeRaw: String = ""
    private var authenticationRandom: String = ""
    private var loadedFor: String? = null

    /** 会话代次：清理时递增，过期协程/回调据此不再改状态。 */
    private var generation: Int = 0

    private var loadJob: Job? = null
    private var editJob: Job? = null
    private var connectJob: Job? = null
    private var startJob: Job? = null
    private var endJob: Job? = null
    private var collectorJob: Job? = null
    private var keepAliveJob: Job? = null
    private var pollJob: Job? = null
    private var watchdogJob: Job? = null

    private val waiters = mutableMapOf<Int, CompletableDeferred<JSONObject>>()
    private var lowBalanceDeferred: CompletableDeferred<Boolean>? = null

    // ---- 加载：平台默认限额 + 已绑定终端 + 本地限额 ----

    fun load(force: Boolean = false) {
        val account = accountProvider() ?: return
        if (account.session.isEmpty()) return
        if (isLoading || phase != Phase.List) return
        if (!force && loadedFor == account.mobile + "|" + account.customerid) return
        loadJob = scope.launch {
            isLoading = true
            try {
                try {
                    fetchList(forceContext = false)
                } catch (e: Exception) {
                    if (e.userFacingMessage() == null) throw e
                    // entrance 票据可能过期：强制重新 entrance 再试一次（同热水）。
                    fetchList(forceContext = true)
                }
                loadError = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                loadError = e.userFacingMessage()
            } finally {
                isLoading = false
            }
        }
    }

    private suspend fun fetchList(forceContext: Boolean) {
        val account = accountProvider() ?: throw AppException("请先登录完美校园")
        val context = contextProvider(forceContext)
        ctx = context
        resolveIds(context, account)
        val client = clientProvider()
        val (limit, withhold, paycode) = client.bathDefaultLimit(context)
        if (limit.isSet) platformLimit = limit
        if (withhold.isNotEmpty()) bluetoothWithhold = withhold
        if (paycode.isNotEmpty()) bluetoothPaycode = paycode
        val fetchedDevices = client.bathDeviceList(context, customerid)
        // 加载期间退出/换账号：旧账号数据不落到新状态上。
        if (accountProvider()?.mobile != account.mobile) {
            throw CancellationException()
        }
        devices = fetchedDevices
        localLimit = readLocalLimit()
        loadedFor = account.mobile + "|" + account.customerid
    }

    /**
     * customer_code / customerid 来源：优先 entrance 回跳参数
     * （customerCode / customerid），取不到时 customerid 用登录账号的
     * customId、customer_code 也用它兜底；代扣标记同理取 entrance，
     * getWaterParam 响应带时再覆盖。
     */
    private fun resolveIds(
        context: WanxiaoClient.WaterH5Context,
        account: Account,
    ) {
        customerid = context.customerId.ifEmpty { account.customerid.toString() }
        customerCode = context.customerCode.ifEmpty { account.customerid.toString() }
        if (context.bluetoothWithhold.isNotEmpty()) {
            bluetoothWithhold = context.bluetoothWithhold
        }
        if (context.bluetoothPaycode.isNotEmpty()) {
            bluetoothPaycode = context.bluetoothPaycode
        }
    }

    // ---- 本地限额（同 H5：存手机本地，键 ble-max-limit<customerCode><customerid>）----

    private fun localLimitKeys(): List<String> {
        val account = accountProvider()
        val exact = "ble-max-limit$customerCode$customerid"
        val fallback = "ble-max-limit" + (account?.customerid?.toString() ?: customerid)
        return listOf(exact, fallback).distinct()
    }

    private fun readLocalLimit(): HotWaterLimit? {
        for (key in localLimitKeys()) {
            val raw = prefs.getString(key, null) ?: continue
            val limit = try {
                val obj = JSONObject(raw)
                HotWaterLimit(
                    maxFareFen = obj.optInt("max_fare_limit"),
                    maxTimeMinutes = obj.optInt("max_time_limit"),
                )
            } catch (e: Exception) {
                null
            }
            if (limit != null && limit.isSet) return limit
        }
        return null
    }

    /** 保存本地限额（金额分/时长分钟）；使用中不允许改。返回是否保存成功。 */
    fun saveLocalLimit(limit: HotWaterLimit): Boolean {
        if (phase == Phase.Using || phase == Phase.Ending || phase == Phase.Starting) {
            return false
        }
        if (!limit.isSet ||
            limit.maxFareFen > 0xFFFF || limit.maxTimeMinutes > 0xFFFF
        ) {
            alert = "限额不合理，请检查金额和时长后重试"
            return false
        }
        localLimit = limit
        val raw = JSONObject()
            .put("max_fare_limit", limit.maxFareFen)
            .put("max_time_limit", limit.maxTimeMinutes)
            .toString()
        // 精确键与账号兜底键都写，entrance 参数齐全与否都能读回。
        val editor = prefs.edit()
        localLimitKeys().forEach { editor.putString(it, raw) }
        editor.apply()
        notice = "洗浴限额已保存在本机"
        return true
    }

    // ---- 连接 / 绑定 ----

    fun connect(device: BleBathDevice) {
        if (phase != Phase.List) return
        // 同步切状态防连点双跑（协程启动前 phase 就已不是 List）。
        phase = Phase.Connecting
        statusText = "正在查找并连接洗浴设备…"
        connectJob = scope.launch { connectInternal(device.termName, device, isBind = false) }
    }

    fun bindNewDevice(termCode: String) {
        if (phase != Phase.List || termCode.length != 6) return
        phase = Phase.Connecting
        statusText = "正在查找并连接洗浴设备…"
        connectJob = scope.launch { connectInternal(termCode, null, isBind = true) }
    }

    fun cancelConnecting() {
        if (phase != Phase.Connecting) return
        connectJob?.cancel()
        cleanupConnection()
        phase = Phase.List
        statusText = ""
    }

    fun disconnectIdle() {
        if (phase != Phase.Idle) return
        cleanupConnection()
        phase = Phase.List
        statusText = ""
        load(force = true)
    }

    private suspend fun connectInternal(
        termCode: String,
        device: BleBathDevice?,
        isBind: Boolean,
    ) {
        val account = accountProvider()
        if (account == null || account.session.isEmpty()) {
            phase = Phase.List
            statusText = ""
            alert = "请先登录完美校园"
            return
        }
        generation += 1
        val gen = generation
        notice = null
        alert = null
        val conn = BleWaterConnection(appContext)
        connection = conn
        conn.onDisconnected = {
            scope.launch { handleUnexpectedDisconnect(gen) }
        }
        collectorJob = scope.launch { collectFrames(conn, gen) }
        try {
            conn.scanAndConnect(termCode)
            val context = contextProvider(false)
            ctx = context
            resolveIds(context, account)
            val client = clientProvider()

            statusText = "正在认证…"
            val getKey = client.blueInvoke(
                "GetKey",
                JSONObject()
                    .put("customer_code", customerCode)
                    .put("customerid", customerid),
            )
            val getKeyFrame = jsonString(getKey.opt("result"))
            r1 = getKey.opt("R1")
            if (getKeyFrame.isEmpty() || r1 == null || jsonString(r1).isEmpty()) {
                throw AppException("服务器出现错误，请稍后重试")
            }
            val auth = exchange(conn, TYPE_GET_KEY, getKeyFrame, EXCHANGE_TIMEOUT_MS)
            if (jsonInt(auth.opt("resultcode")) != 0) {
                throw AppException("权限认证未通过，请稍后重试")
            }
            r2 = auth.opt("R2")
            poscodeRaw = jsonString(auth.opt("poscode"))
            authenticationRandom = jsonString(auth.opt("authenticationRandom"))
            val terminalStatus = jsonInt(auth.opt("status"))
            val terminalCustomer = jsonString(auth.opt("customerid"))
            if (poscodeRaw.isEmpty()) {
                throw AppException("设备返回异常，请稍后重试")
            }

            statusText = "正在同步用水记录…"
            syncOfflineRecord(conn, client, context)

            if (isBind) {
                statusText = "正在绑定设备…"
                val (retcode, retmsg) = client.editBathDevice(
                    ctx = context,
                    optype = 0,
                    poscodeDecimal = parseHexLong(poscodeRaw),
                    customerid = customerid,
                    memo = "",
                    id = "0",
                )
                when (retcode) {
                    100 -> notice = "绑定成功"
                    200 -> notice = "该设备已存在，已为你连接"
                    else -> throw AppException(
                        if (retmsg.containsChinese()) retmsg
                        else "绑定失败，请稍后重试"
                    )
                }
                refreshDevicesBestEffort(client, context)
            }

            connectedTermCode = termCode
            connectedDeviceName = devices.firstOrNull { it.termName == termCode }
                ?.displayName ?: device?.displayName ?: "洗浴设备 $termCode"
            cardBalanceFen = null
            amountFen = 0

            when {
                terminalStatus == 1 && !isOwnTerminalCustomer(terminalCustomer) -> {
                    cleanupConnection()
                    phase = Phase.List
                    statusText = ""
                    alert = "水控器当前正在使用中，请稍后再试"
                }
                terminalStatus == 1 -> {
                    // 自己上次没断开、还在用水：直接进使用中，轮询同步金额/时长。
                    isContinue = true
                    usageStartedAtMillis = System.currentTimeMillis()
                    phase = Phase.Using
                    statusText = "使用中"
                    notice = "已恢复上次用水，正在同步金额和时长"
                    startPolling()
                    startWatchdog()
                }
                else -> {
                    isContinue = false
                    phase = Phase.Idle
                    statusText = "空闲中"
                    startKeepAlive()
                }
            }
        } catch (e: CancellationException) {
            if (gen == generation) {
                cleanupConnection()
                phase = Phase.List
                statusText = ""
            }
            throw e
        } catch (e: Exception) {
            if (gen != generation) return
            cleanupConnection()
            phase = Phase.List
            statusText = ""
            alert = e.userFacingMessage() ?: "连接失败，请稍后重试"
        }
    }

    /** 查终端离线记录：有记录先上传平台，再回执终端（GetLog → type2/type6）。 */
    private suspend fun syncOfflineRecord(
        conn: BleWaterConnection,
        client: WanxiaoClient,
        context: WanxiaoClient.WaterH5Context,
    ) {
        val frame = client.blueFrame("GetLog", blueParams())
        val noti = exchange(conn, TYPE_GET_LOG, frame, EXCHANGE_TIMEOUT_MS)
        if (jsonInt(noti.opt("resultcode")) != 1) return
        val record = jsonRecord(noti.opt("record"))
        if (record.isEmpty()) throw AppException("服务器出现错误，请稍后重试")
        val committed = client.bathPayCommit(context, record)
        if (!committed) throw AppException("服务器出现错误，请稍后重试")
        val ackFrame = client.blueFrame(
            "recordUploadResult",
            blueParams().put("uploadResult", 0),
        )
        exchange(conn, TYPE_RECORD_ACK, ackFrame, EXCHANGE_TIMEOUT_MS)
    }

    private suspend fun refreshDevicesBestEffort(
        client: WanxiaoClient,
        context: WanxiaoClient.WaterH5Context,
    ) {
        try {
            devices = client.bathDeviceList(context, customerid)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 列表刷新失败不拖垮已建立的连接，下次下拉刷新再同步。
        }
    }

    // ---- 开始使用：下单 → 余额校验 → 开阀 ----

    fun startUse() {
        if (phase != Phase.Idle) return
        phase = Phase.Starting
        statusText = "正在下单…"
        startJob = scope.launch { startUseInternal() }
    }

    fun resolveLowBalance(confirmed: Boolean) {
        lowBalanceDeferred?.complete(confirmed)
    }

    private suspend fun startUseInternal() {
        val gen = generation
        val conn = connection ?: return
        val account = accountProvider() ?: return
        phase = Phase.Starting
        statusText = "正在下单…"
        notice = null
        alert = null
        try {
            val context = contextProvider(false)
            ctx = context
            resolveIds(context, account)
            val client = clientProvider()
            val limit = effectiveLimit
            if (!limit.isSet) throw AppException("请先设置洗浴单次限额")
            val order = client.bathPayRequest(
                ctx = context,
                customerid = customerid,
                poscodeDecimal = parseHexLong(poscodeRaw),
                poscodeRaw = poscodeRaw,
                randomnumDecimal = parseHexLong(authenticationRandom),
            )
            cardBalanceFen = order.oddfareFen
            // 预留代扣用户跳过余额校验（文档 5.3）。
            val skipBalanceCheck =
                bluetoothWithhold == "true" && bluetoothPaycode == "9999"
            if (!skipBalanceCheck && order.oddfareFen <= 0) {
                backToIdle()
                alert = "您当前卡余额 ${moneyText(order.oddfareFen)}，请充值后使用"
                return
            }
            if (!skipBalanceCheck && order.oddfareFen < limit.maxFareFen) {
                statusText = "等待确认…"
                val deferred = CompletableDeferred<Boolean>()
                lowBalanceDeferred = deferred
                pendingLowBalance = order.oddfareFen to limit
                val confirmed = try {
                    deferred.await()
                } finally {
                    pendingLowBalance = null
                    if (lowBalanceDeferred === deferred) lowBalanceDeferred = null
                }
                if (gen != generation) return
                if (!confirmed) {
                    backToIdle()
                    return
                }
            }
            statusText = "正在开阀…"
            val frame = client.blueFrame(
                "GetOrderno",
                blueParams()
                    .put("limitTime", hex4(limit.maxTimeMinutes))
                    .put("limitMoney", hex4(limit.maxFareFen))
                    .put("orderData", order.totermdata),
            )
            val noti = exchange(conn, TYPE_ORDER, frame, EXCHANGE_TIMEOUT_MS)
            if (jsonInt(noti.opt("resultcode")) != 0) {
                backToIdle()
                alert = "开阀失败，请稍后重试"
                return
            }
            stopKeepAlive()
            isContinue = false
            amountFen = 0
            usageStartedAtMillis = System.currentTimeMillis()
            phase = Phase.Using
            statusText = "使用中"
            notice = "开阀成功"
            startPolling()
            startWatchdog()
        } catch (e: CancellationException) {
            if (gen == generation) {
                cleanupConnection()
                phase = Phase.List
                statusText = ""
            }
            throw e
        } catch (e: Exception) {
            if (gen != generation) return
            alert = e.userFacingMessage() ?: "开阀失败，请稍后重试"
            if (connection == null || connection?.isClosed == true) {
                cleanupConnection()
                phase = Phase.List
                statusText = ""
            } else {
                backToIdle()
            }
        }
    }

    private fun backToIdle() {
        phase = Phase.Idle
        statusText = "空闲中"
        startKeepAlive()
    }

    // ---- 使用中轮询 / 保活 / 超时 ----

    private fun startKeepAlive() {
        if (keepAliveJob?.isActive == true) return
        val gen = generation
        keepAliveJob = scope.launch {
            while (gen == generation &&
                (phase == Phase.Idle || phase == Phase.Starting)
            ) {
                delay(KEEP_ALIVE_INTERVAL_MS)
                if (gen != generation ||
                    (phase != Phase.Idle && phase != Phase.Starting)
                ) {
                    break
                }
                val conn = connection ?: break
                if (conn.isClosed) break
                try {
                    val frame = clientProvider().blueFrame("keepConnecting", blueParams())
                    conn.writeFrame(frame)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // 保活单次失败（网络/写帧）不立刻断开；真断开由
                    // GATT 回调处理，用户点开始使用时也会暴露问题。
                    if (conn.isClosed) break
                }
            }
        }
    }

    private fun stopKeepAlive() {
        keepAliveJob?.cancel()
        keepAliveJob = null
    }

    private fun startPolling() {
        if (pollJob?.isActive == true) return
        val gen = generation
        pollJob = scope.launch {
            while (gen == generation && phase == Phase.Using) {
                val cycleStart = System.currentTimeMillis()
                var succeeded = false
                try {
                    val conn = connection ?: break
                    val frame = clientProvider()
                        .blueFrame("GetControlStatus", blueParams())
                    val noti = exchange(conn, TYPE_CONTROL_STATUS, frame, POLL_TIMEOUT_MS)
                    if (gen != generation || phase != Phase.Using) break
                    succeeded = true
                    val waterStatus = jsonInt(noti.opt("waterControlStatus"))
                    if (waterStatus != 0) {
                        handleWaterAnomaly(noti, waterStatus)
                        break
                    }
                    amountFen = jsonInt(noti.opt("consumptionAmount"))
                    val consumptionTime = jsonLong(noti.opt("consumptionTime"))
                    if (consumptionTime > 0) {
                        val startEpochMillis = if (consumptionTime > 1_000_000_000_000L) {
                            consumptionTime
                        } else {
                            consumptionTime * 1000
                        }
                        val elapsed = System.currentTimeMillis() - startEpochMillis
                        // 计费起点合理（0～24 小时内）才用它还原已用时长。
                        if (elapsed in 0..24 * 60 * 60 * 1000L) {
                            usageStartedAtMillis = startEpochMillis
                        }
                    }
                    statusText = "使用中"
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // 单轮失败继续下一轮；连续无通知由 5 秒看门狗断开，
                    // 真断开由 GATT 回调处理，不在这里误杀用水显示。
                    if (gen != generation || phase != Phase.Using) break
                }
                val elapsedCycle = System.currentTimeMillis() - cycleStart
                val wait = if (succeeded) {
                    (POLL_INTERVAL_MS - elapsedCycle).coerceAtLeast(0)
                } else {
                    (POLL_INTERVAL_MS - elapsedCycle).coerceAtLeast(300)
                }
                if (wait > 0) delay(wait)
            }
        }
    }

    private fun stopPolling() {
        pollJob?.cancel()
        pollJob = null
    }

    /** 用水异常：提示 → 上报平台 → 自动结束（文档 5.4/5.6）。 */
    private fun handleWaterAnomaly(noti: JSONObject, waterStatus: Int) {
        val desc = jsonString(noti.opt("waterControlStatusDesc"))
        alert = if (desc.containsChinese()) desc else "用水出现异常，已自动结束"
        val context = ctx
        val poscodeDecimal = parseHexLong(poscodeRaw)
        val customer = customerid
        val opdt = jsonString(noti.opt("opdt"))
        if (context != null) {
            scope.launch {
                try {
                    clientProvider().uploadBathAlert(
                        ctx = context,
                        poscodeDecimal = poscodeDecimal,
                        customerid = customer,
                        typeid = waterStatus,
                        opdt = opdt,
                        alertmsg = desc.ifEmpty { "蓝牙水控用水异常" },
                    )
                } catch (e: Exception) {
                    // 异常上报失败不阻断自动结束。
                }
            }
        }
        endUse()
    }

    private fun startWatchdog() {
        if (watchdogJob?.isActive == true) return
        val gen = generation
        watchdogJob = scope.launch {
            while (gen == generation && phase == Phase.Using) {
                delay(500)
                if (gen != generation || phase != Phase.Using) break
                val conn = connection ?: break
                val last = conn.lastNotificationAtMillis
                if (last > 0 &&
                    System.currentTimeMillis() - last > NOTIFICATION_TIMEOUT_MS
                ) {
                    cleanupConnection()
                    phase = Phase.List
                    statusText = ""
                    alert = "与洗浴设备的连接已超时，已断开。" +
                        "用水可能仍在继续，请靠近设备重新连接查看。"
                    load(force = true)
                    break
                }
            }
        }
    }

    private fun stopWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = null
    }

    // ---- 结束用水 ----

    fun endUse() {
        if (phase != Phase.Using) return
        phase = Phase.Ending
        statusText = "正在关阀，请稍后…"
        endJob = scope.launch { endUseInternal() }
    }

    private suspend fun endUseInternal() {
        val gen = generation
        val conn = connection ?: return
        phase = Phase.Ending
        statusText = "正在关阀，请稍后…"
        notice = null
        stopPolling()
        stopWatchdog()
        stopKeepAlive()
        try {
            delay(600)
            val context = ctx ?: contextProvider(false).also { ctx = it }
            val client = clientProvider()
            val frame = client.blueFrame("EndConsumption", blueParams())
            val noti = exchange(conn, TYPE_END, frame, EXCHANGE_TIMEOUT_MS)
            val resultcode = jsonInt(noti.opt("resultcode"))
            val amount = jsonInt(noti.opt("amount"))
            if (amount > 0) amountFen = amount
            val elapsedText = elapsedText(
                (System.currentTimeMillis() - usageStartedAtMillis) / 1000
            )
            if (resultcode == 1) {
                val record = jsonRecord(noti.opt("record"))
                if (record.isEmpty()) {
                    throw AppException("服务器出现错误，请稍后重试")
                }
                statusText = "正在上传用水记录…"
                val committed = client.bathPayCommit(context, record)
                if (!committed) {
                    cleanupConnection()
                    phase = Phase.List
                    statusText = ""
                    alert = "服务器出现错误，请稍后重试"
                    load(force = true)
                    return
                }
                // 记录回执：已上传成功，设备确认超时不阻断结束流程。
                try {
                    val ackFrame = client.blueFrame(
                        "recordUploadResult",
                        blueParams().put("uploadResult", 0),
                    )
                    exchange(conn, TYPE_RECORD_ACK, ackFrame, EXCHANGE_TIMEOUT_MS)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // 忽略：下次连接 GetLog 会再同步，平台对重复记录回 300。
                }
            }
            cleanupConnection()
            phase = Phase.List
            statusText = ""
            notice = if (amount > 0) {
                "用水已结束，本次消费 ${moneyText(amount)}，用时 $elapsedText"
            } else {
                "用水已结束，用时 $elapsedText"
            }
            load(force = true)
        } catch (e: CancellationException) {
            if (gen == generation) {
                cleanupConnection()
                phase = Phase.List
                statusText = ""
            }
            throw e
        } catch (e: Exception) {
            if (gen != generation) return
            cleanupConnection()
            phase = Phase.List
            statusText = ""
            val message = e.userFacingMessage() ?: "结束用水失败，请稍后重试"
            alert = message +
                "用水可能仍在继续，请靠近设备重新连接查看。"
            load(force = true)
        }
    }

    // ---- 设备管理（改备注 / 删除）----

    fun renameDevice(device: BleBathDevice, memo: String) {
        editDevice(device, optype = 1, memo = memo.trim(), successNotice = "备注已修改")
    }

    fun deleteDevice(device: BleBathDevice) {
        editDevice(device, optype = 2, memo = device.memo, successNotice = "设备已删除")
    }

    private fun editDevice(
        device: BleBathDevice,
        optype: Int,
        memo: String,
        successNotice: String,
    ) {
        if (phase != Phase.List || isEditingDevice) return
        val account = accountProvider() ?: return
        editJob = scope.launch {
            isEditingDevice = true
            try {
                val context = contextProvider(false)
                ctx = context
                resolveIds(context, account)
                val (retcode, retmsg) = clientProvider().editBathDevice(
                    ctx = context,
                    optype = optype,
                    poscodeDecimal = devicePoscodeDecimal(device.poscode),
                    customerid = customerid,
                    memo = memo,
                    id = device.id,
                )
                if (retcode == 100) {
                    notice = successNotice
                    load(force = true)
                } else {
                    alert = if (retmsg.containsChinese()) retmsg
                    else "操作失败，请稍后重试"
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                alert = e.userFacingMessage() ?: "操作失败，请稍后重试"
            } finally {
                isEditingDevice = false
            }
        }
    }

    // ---- 通知分发 / 帧交换 ----

    private suspend fun collectFrames(conn: BleWaterConnection, gen: Int) {
        for (frame in conn.frames) {
            if (gen != generation) break
            val noti = try {
                clientProvider().blueNotiResult(frame, r1, r2)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 解析失败无法判断 type：唤醒全部等待者让其走失败/重试，
                // 避免握手/开阀一直挂到超时。
                failWaiters(
                    AppException(e.userFacingMessage() ?: "服务器出现错误，请稍后重试")
                )
                continue
            }
            val type = jsonInt(noti.opt("type"))
            val waiter = waiters.remove(type)
            // 无等待者的应答（如保活回帧）直接忽略，不串扰其他流程。
            waiter?.complete(noti)
        }
    }

    /**
     * 写一帧并等指定 type 的应答。先登记等待者再写帧，
     * 避免应答比登记先到而被当作无主帧丢弃。
     */
    private suspend fun exchange(
        conn: BleWaterConnection,
        expectedType: Int,
        frameHex: String,
        timeoutMs: Long,
    ): JSONObject {
        val deferred = CompletableDeferred<JSONObject>()
        waiters.put(expectedType, deferred)?.cancel()
        try {
            conn.writeFrame(frameHex)
            return withTimeout(timeoutMs) { deferred.await() }
        } catch (e: TimeoutCancellationException) {
            if (!currentCoroutineContext().isActive) throw e
            throw AppException("洗浴设备没有响应，请靠近设备后重试")
        } finally {
            if (waiters[expectedType] === deferred) waiters.remove(expectedType)
        }
    }

    private fun failWaiters(error: Exception) {
        val pending = waiters.values.toList()
        waiters.clear()
        pending.forEach { deferred ->
            if (!deferred.isCompleted) deferred.completeExceptionally(error)
        }
    }

    private fun handleUnexpectedDisconnect(gen: Int) {
        if (gen != generation) return
        // 连接/握手阶段的失败由 connectInternal 的异常路径统一提示。
        if (phase == Phase.Connecting || phase == Phase.List) return
        val wasUsing = phase == Phase.Using || phase == Phase.Ending
        cleanupConnection()
        phase = Phase.List
        statusText = ""
        alert = if (wasUsing) {
            "与洗浴设备的连接已断开。用水可能仍在继续，请靠近设备重新连接查看。"
        } else {
            "与洗浴设备的连接已断开，请重新连接"
        }
        load(force = true)
    }

    /**
     * 释放连接与全部会话协程（保活/轮询/看门狗/收集），唤醒等待者。
     * 不取消连接/下单/结束协程本身（它们可能正调用本方法收尾），
     * 那些由 cancelConnecting/reset 显式取消。
     */
    private fun cleanupConnection() {
        generation += 1
        stopKeepAlive()
        stopPolling()
        stopWatchdog()
        collectorJob?.cancel()
        collectorJob = null
        failWaiters(AppException("与洗浴设备的连接已断开，请重新连接"))
        lowBalanceDeferred?.complete(false)
        lowBalanceDeferred = null
        pendingLowBalance = null
        connection?.onDisconnected = null
        connection?.close()
        connection = null
        r1 = null
        r2 = null
        poscodeRaw = ""
        authenticationRandom = ""
        connectedDeviceName = ""
        connectedTermCode = ""
        isContinue = false
        amountFen = 0
        usageStartedAtMillis = 0L
    }

    /** 退出登录/登录失效/换账号：断开并清掉全部洗浴状态。 */
    fun reset() {
        loadJob?.cancel()
        editJob?.cancel()
        connectJob?.cancel()
        startJob?.cancel()
        endJob?.cancel()
        cleanupConnection()
        phase = Phase.List
        statusText = ""
        devices = emptyList()
        platformLimit = null
        localLimit = null
        loadError = null
        notice = null
        alert = null
        cardBalanceFen = null
        loadedFor = null
        ctx = null
        customerCode = ""
        customerid = ""
        bluetoothWithhold = ""
        bluetoothPaycode = ""
    }

    // ---- 字段工具 ----

    private fun blueParams(): JSONObject {
        val params = JSONObject().put("poscode", poscodeRaw)
        if (r1 != null) params.put("R1", r1)
        if (r2 != null) params.put("R2", r2)
        return params
    }

    private fun isOwnTerminalCustomer(terminalCustomer: String): Boolean {
        if (terminalCustomer.isEmpty()) return false
        val candidates = listOf(customerid, customerCode, ctx?.outid ?: "")
            .filter { it.isNotEmpty() }
        if (candidates.any { it.equals(terminalCustomer, ignoreCase = true) }) {
            return true
        }
        // 终端回的 customerid 是 16 进制字符串，与十进制 id 换算后比。
        val terminalDecimal = parseHexLong(terminalCustomer)
        return candidates.any { it.toLongOrNull() == terminalDecimal }
    }

    private fun jsonString(value: Any?): String = when (value) {
        is String -> value
        is Number -> {
            val d = value.toDouble()
            if (d == d.toLong().toDouble() && kotlin.math.abs(d) < 1e15) {
                d.toLong().toString()
            } else {
                d.toString()
            }
        }
        is Boolean -> value.toString()
        else -> ""
    }

    private fun jsonInt(value: Any?): Int = when (value) {
        is Number -> value.toInt()
        is String -> value.toIntOrNull() ?: value.toDoubleOrNull()?.toInt() ?: 0
        else -> 0
    }

    private fun jsonLong(value: Any?): Long = when (value) {
        is Number -> value.toLong()
        is String -> value.toLongOrNull() ?: value.toDoubleOrNull()?.toLong() ?: 0L
        else -> 0L
    }

    /** record 可能是字符串，也可能是对象/数组，上传时统一成字符串。 */
    private fun jsonRecord(value: Any?): String = when (value) {
        is String -> value
        is JSONObject -> value.toString()
        is org.json.JSONArray -> value.toString()
        else -> jsonString(value)
    }

    private fun String.containsChinese(): Boolean =
        any { it.code in 0x4E00..0x9FFF }

    private fun moneyText(fen: Int): String = "¥%.2f".format(fen / 100.0)

    private fun elapsedText(seconds: Long): String {
        val safe = seconds.coerceAtLeast(0)
        return if (safe >= 3600) {
            "%d:%02d:%02d".format(safe / 3600, safe % 3600 / 60, safe % 60)
        } else {
            "%02d:%02d".format(safe / 60, safe % 60)
        }
    }

    companion object {
        // GetNotiResult 的 type：1 认证 / 2 查记录 / 3 开阀 / 4 查状态 /
        // 5 结束 / 6 记录回执。
        private const val TYPE_GET_KEY = 1
        private const val TYPE_GET_LOG = 2
        private const val TYPE_ORDER = 3
        private const val TYPE_CONTROL_STATUS = 4
        private const val TYPE_END = 5
        private const val TYPE_RECORD_ACK = 6

        private const val EXCHANGE_TIMEOUT_MS = 8_000L
        private const val POLL_TIMEOUT_MS = 4_000L
        private const val POLL_INTERVAL_MS = 717L
        private const val KEEP_ALIVE_INTERVAL_MS = 4_000L
        private const val NOTIFICATION_TIMEOUT_MS = 5_000L

        // getWaterParam 实测默认：1000 分 / 60 分钟（文档 5.0）。
        private const val DEFAULT_MAX_FARE_FEN = 1000
        private const val DEFAULT_MAX_TIME_MINUTES = 60

        /** 16 进制字符串转十进制（poscode / authenticationRandom / customerid）。 */
        internal fun parseHexLong(hex: String): Long {
            val clean = hex.trim().removePrefix("0x").removePrefix("0X")
            if (clean.isEmpty()) return 0L
            return clean.toLongOrNull(16) ?: 0L
        }

        /**
         * 已绑定列表里 POSCODE 的十进制值：纯数字按十进制（平台存的即
         * 绑定时换算后的值），带 16 进制字母才按 16 进制换算。
         */
        internal fun devicePoscodeDecimal(poscode: String): Long {
            val clean = poscode.trim()
            if (clean.isEmpty()) return 0L
            return if (clean.all { it.isDigit() }) {
                clean.toLongOrNull() ?: 0L
            } else {
                parseHexLong(clean)
            }
        }

        /** limitTime/limitMoney：4 位小写 16 进制（60 分钟 → "003c"）。 */
        internal fun hex4(value: Int): String =
            value.coerceIn(0, 0xFFFF).toString(16).padStart(4, '0')
    }
}
