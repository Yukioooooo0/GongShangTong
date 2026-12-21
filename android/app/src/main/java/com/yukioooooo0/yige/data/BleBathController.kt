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

    /**
     * 洗浴日志并入全量日志（[AppLog]，账号页开关打开才记录）：
     * 只含命令/帧长/type/resultcode/retcode/断开状态码，无 R1/R2/凭据。
     */
    private fun log(message: String) = AppLog.log("洗浴蓝牙", message)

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

    /** 开始使用所处阶段（下单/等确认/开阀），断开时据此区分提示与日志。 */
    private var startStage: String = ""

    // 看门狗与状态轮询的配合：HTTP 取帧在途时不算终端无应答（封顶
    // 10 秒，网络真死仍会断开）；取帧完成后给一轮应答宽限期。
    private var pollFetchStartedAtMillis: Long = 0L
    private var pollGraceUntilMillis: Long = 0L

    // ---- 加载：平台默认限额 + 已绑定终端 + 本地限额 ----

    fun load(force: Boolean = false) {
        val account = accountProvider() ?: return
        if (account.session.isEmpty()) return
        if (isLoading || phase != Phase.List) return
        if (!force && loadedFor == account.mobile + "|" + account.customerid) return
        // 同步置忙防连点/下拉刷新与 LaunchedEffect 同帧双跑两份加载。
        isLoading = true
        loadJob = scope.launch {
            try {
                try {
                    fetchList(forceContext = false)
                } catch (e: Exception) {
                    if (e.userFacingMessage() == null) throw e
                    // entrance 票据可能过期：强制重新 entrance 再试一次（同热水）。
                    fetchList(forceContext = true)
                }
                loadError = null
                log("加载设备列表成功（${devices.size} 台）")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("加载设备列表失败：${describeError(e)}")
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
        log("用户取消连接")
        connectJob?.cancel()
        cleanupConnection()
        phase = Phase.List
        statusText = ""
    }

    fun disconnectIdle() {
        if (phase != Phase.Idle) return
        log("用户在空闲中断开连接")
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
        startStage = ""
        log("会话开始 ${if (isBind) "绑定" else "连接"} 终端码=$termCode")
        val conn = BleWaterConnection(appContext)
        connection = conn
        conn.onEvent = { message -> log(message) }
        conn.onDisconnected = { status ->
            scope.launch { handleUnexpectedDisconnect(gen, status) }
        }
        collectorJob = scope.launch { collectFrames(conn, gen) }
        try {
            conn.scanAndConnect(termCode)
            val context = contextProvider(false)
            ctx = context
            resolveIds(context, account)
            val client = clientProvider()

            statusText = "正在认证…"
            log("GetKey 取认证帧（customerid 长度=${customerid.length}）")
            val (getKeyFrame, getKeyR1) = client.bathGetKey(customerCode, customerid)
            r1 = getKeyR1
            log("GetKey 帧长=${getKeyFrame.length / 2}字节，写终端等 type=1")
            val auth = exchange(conn, TYPE_GET_KEY, getKeyFrame, EXCHANGE_TIMEOUT_MS)
            log(
                "认证应答 type=1 resultcode=${jsonInt(auth.opt("resultcode"))}" +
                    " status=${jsonInt(auth.opt("status"))}" +
                    " poscode长度=${jsonString(auth.opt("poscode")).length}" +
                    " random长度=${jsonString(auth.opt("authenticationRandom")).length}"
            )
            if (jsonInt(auth.opt("resultcode")) != 0) {
                // resultcode 已进诊断日志，上屏只给中文结论。
                throw AppException("权限认证未通过，请稍后重试")
            }
            r2 = auth.opt("R2")
            poscodeRaw = jsonString(auth.opt("poscode"))
            authenticationRandom = jsonString(auth.opt("authenticationRandom"))
            val terminalStatus = jsonInt(auth.opt("status"))
            val terminalCustomer = jsonString(auth.opt("customerid"))
            // R2/random 缺失时后续帧/下单必失败，认证阶段就明确报错，
            // 不要带着空密钥进空闲、等开阀才笼统失败。
            if (poscodeRaw.isEmpty() || authenticationRandom.isEmpty() ||
                r2 == null || r2 == JSONObject.NULL ||
                jsonString(r2).isEmpty()
            ) {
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
                log("EditWaterTerm 绑定 retcode=$retcode")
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

            if (conn.isClosed) {
                throw AppException("与洗浴设备的连接已断开，请重新连接")
            }
            connectedTermCode = termCode
            connectedDeviceName = devices.firstOrNull { it.termName == termCode }
                ?.displayName ?: device?.displayName ?: "洗浴设备 $termCode"
            cardBalanceFen = null
            amountFen = 0

            log("终端状态 status=$terminalStatus，限额=${limitText(effectiveLimit)}")
            when {
                terminalStatus == 1 && !isOwnTerminalCustomer(terminalCustomer) -> {
                    log("他人使用中，断开")
                    cleanupConnection()
                    phase = Phase.List
                    statusText = ""
                    alert = "水控器当前正在使用中，请稍后再试"
                }
                terminalStatus == 1 -> {
                    // 自己上次没断开、还在用水：直接进使用中，轮询同步金额/时长。
                    log("恢复上次用水（isContinue），进使用中轮询")
                    isContinue = true
                    usageStartedAtMillis = System.currentTimeMillis()
                    phase = Phase.Using
                    statusText = "使用中"
                    notice = "已恢复上次用水，正在同步金额和时长"
                    startPolling()
                    startWatchdog()
                }
                else -> {
                    log("空闲中，启动 4 秒保活，等用户开始使用")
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
            log("连接流程失败：${describeError(e)}")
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
        log("GetLog 应答 type=2 resultcode=${jsonInt(noti.opt("resultcode"))}")
        if (jsonInt(noti.opt("resultcode")) != 1) return
        log("终端有离线记录，上传平台")
        val record = jsonRecord(noti.opt("record"))
        if (record.isEmpty()) throw AppException("服务器出现错误，请稍后重试")
        val committed = client.bathPayCommit(context, record)
        if (!committed) throw AppException("服务器出现错误，请稍后重试")
        // 记录已上传成功，回执超时不阻断连接（同结束流程）：
        // 终端没收到回执会在下次连接再报记录，平台回 300 去重。
        try {
            val ackFrame = client.blueFrame(
                "recordUploadResult",
                blueParams().put("uploadResult", 0),
            )
            exchange(conn, TYPE_RECORD_ACK, ackFrame, EXCHANGE_TIMEOUT_MS)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("离线记录回执未确认（不阻断连接）：${describeError(e)}")
        }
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
        log("余额低于限额确认：用户${if (confirmed) "继续使用" else "取消"}")
        lowBalanceDeferred?.complete(confirmed)
    }

    private suspend fun startUseInternal() {
        val gen = generation
        val conn = connection
        val account = accountProvider()
        if (conn == null || account == null) {
            // 不能把 phase 留在 Starting 无人收尾（界面会一直转圈）。
            cleanupConnection()
            phase = Phase.List
            statusText = ""
            alert = "与洗浴设备的连接已断开，请重新连接"
            return
        }
        phase = Phase.Starting
        statusText = "正在下单…"
        notice = null
        alert = null
        // 保活在下单 HTTP + 余额确认等待期间继续跑（终端空闲太久会
        // 主动断开，iOS 此前下单即停保活、等确认时被终端断开）；
        // 真正写开阀帧前再停保活并等其收尾，避免保活帧与开阀帧
        // 抢终端/抢通知（见下方 stopKeepAliveAndJoin）。
        startStage = "下单"
        log("开始使用：HTTP 下单 WaterPayRequest（保活继续）")
        try {
            val context = contextProvider(false)
            // 下单 HTTP 期间终端断开/退出登录会 cleanup 并递增代次：
            // 过期流程立即停，不要再弹余额确认或写开阀帧。
            if (gen != generation) return
            ctx = context
            resolveIds(context, account)
            val client = clientProvider()
            val limit = effectiveLimit
            if (!limit.isSet) throw AppException("请先设置洗浴单次限额")
            log(
                "下单参数 poscode十进制=${parseHexLong(poscodeRaw)}" +
                    " random长度=${authenticationRandom.length}" +
                    " 限额=${limitText(limit)}"
            )
            val order = client.bathPayRequest(
                ctx = context,
                customerid = customerid,
                poscodeDecimal = parseHexLong(poscodeRaw),
                poscodeRaw = poscodeRaw,
                randomnumDecimal = parseHexLong(authenticationRandom),
            )
            if (gen != generation) return
            cardBalanceFen = order.oddfareFen
            log(
                "下单成功 retcode=${order.retcode}" +
                    " oddfare原始=${order.oddfareRaw} 余额=${order.oddfareFen}分" +
                    " totermdata长度=${order.totermdata.length}"
            )
            // 预留代扣用户跳过余额校验（文档 5.3）。
            val skipBalanceCheck =
                bluetoothWithhold == "true" && bluetoothPaycode == "9999"
            if (!skipBalanceCheck && order.oddfareFen <= 0) {
                log("余额不足（${order.oddfareFen}分），回空闲提示充值")
                backToIdle()
                alert = "您当前卡余额 ${moneyText(order.oddfareFen)}，请充值后使用"
                return
            }
            if (!skipBalanceCheck && order.oddfareFen < limit.maxFareFen) {
                startStage = "等待余额确认"
                statusText = "等待确认…"
                log(
                    "余额 ${order.oddfareFen}分 低于限额 ${limit.maxFareFen}分，" +
                        "弹确认弹窗等用户决定（保活继续）"
                )
                val deferred = CompletableDeferred<Boolean>()
                lowBalanceDeferred = deferred
                pendingLowBalance = order.oddfareFen to limit
                // 等确认封顶 2 分钟：用户切走页面/弹窗被收起时不能
                // 让保活与 Starting 状态无限挂着，超时按取消回空闲。
                val confirmed = try {
                    kotlinx.coroutines.withTimeoutOrNull(
                        LOW_BALANCE_CONFIRM_TIMEOUT_MS,
                    ) { deferred.await() } ?: false
                } finally {
                    pendingLowBalance = null
                    if (lowBalanceDeferred === deferred) lowBalanceDeferred = null
                }
                if (gen != generation) return
                if (!confirmed) {
                    log("用户取消，订单不开阀，回空闲保活")
                    backToIdle()
                    return
                }
            }
            startStage = "开阀"
            statusText = "正在开阀…"
            // 开阀帧写入前停保活并等在途保活帧写完：保活与开阀同抢
            // 终端会让终端丢弃/断开，保活应答的云端解帧也会堵住
            // type=3 应答的分发。
            stopKeepAliveAndJoin()
            if (gen != generation) return
            if (conn.isClosed) {
                throw AppException("与洗浴设备的连接已断开，请重新连接")
            }
            log(
                "GetOrderno 取开阀帧 limitTime=${hex4(limit.maxTimeMinutes)}" +
                    " limitMoney=${hex4(limit.maxFareFen)}"
            )
            val frame = client.blueFrame(
                "GetOrderno",
                blueParams()
                    .put("limitTime", hex4(limit.maxTimeMinutes))
                    .put("limitMoney", hex4(limit.maxFareFen))
                    .put("orderData", order.totermdata),
            )
            log("GetOrderno 帧长=${frame.length / 2}字节，写终端等 type=3")
            val noti = exchange(conn, TYPE_ORDER, frame, EXCHANGE_TIMEOUT_MS)
            val resultcode = jsonInt(noti.opt("resultcode"))
            log("开阀应答 type=3 resultcode=$resultcode")
            if (resultcode != 0) {
                backToIdle()
                alert = "开阀失败，请稍后重试"
                return
            }
            isContinue = false
            amountFen = 0
            usageStartedAtMillis = System.currentTimeMillis()
            phase = Phase.Using
            statusText = "使用中"
            notice = "开阀成功"
            startStage = ""
            log("开阀成功，进使用中轮询（717ms 查状态，5 秒无通知看门狗）")
            conn.touchNotificationBaseline()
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
            // 下单失败显示服务端 retmsg、开阀超时/断开各有文案，
            // 不再笼统报「蓝牙连接已断开」。
            log("开始使用失败（阶段=$startStage）：${describeError(e)}")
            alert = e.userFacingMessage() ?: "开阀失败，请稍后重试"
            if (connection == null || connection?.isClosed == true) {
                cleanupConnection()
                phase = Phase.List
                statusText = ""
            } else {
                backToIdle()
            }
        } finally {
            if (gen == generation && phase != Phase.Starting) startStage = ""
        }
    }

    private fun backToIdle() {
        phase = Phase.Idle
        statusText = "空闲中"
        startStage = ""
        startKeepAlive()
    }

    private fun limitText(limit: HotWaterLimit): String =
        "${limit.maxFareFen}分/${limit.maxTimeMinutes}分钟"

    /** 错误进诊断日志的描述：文案 + 服务端业务码（若有），无凭据。 */
    private fun describeError(e: Exception): String {
        val code = (e as? ServerCodeException)?.code
        val message = e.userFacingMessage() ?: e.javaClass.simpleName
        return if (code.isNullOrEmpty()) message else "$message（retcode=$code）"
    }

    // ---- 使用中轮询 / 保活 / 超时 ----

    /**
     * 空闲保活：每 4 秒 keepConnecting。空闲与「下单/等余额确认」
     * 期间都跑（防终端空闲断开）；写开阀帧前由 startUseInternal
     * 停掉并 join 收尾，使用中靠 717ms 状态轮询保活、不再发保活帧。
     */
    private fun startKeepAlive() {
        if (keepAliveJob?.isActive == true) return
        val gen = generation
        keepAliveJob = scope.launch {
            var sent = 0
            var failures = 0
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
                    conn.writeFrame(frame, "keepConnecting")
                    sent += 1
                    if (sent == 1) {
                        log("保活帧已发送（帧长=${frame.length / 2}字节，之后每 4 秒）")
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // 保活单次失败（网络/写帧）不立刻断开；真断开由
                    // GATT 回调处理，用户点开始使用时也会暴露问题。
                    failures += 1
                    if (failures <= 3) {
                        log("保活失败第${failures}次：${describeError(e)}")
                    }
                    if (conn.isClosed) break
                }
            }
            if (sent > 1 || failures > 0) {
                log("保活停止：共发送 $sent 次，失败 $failures 次")
            }
        }
    }

    private fun stopKeepAlive() {
        keepAliveJob?.cancel()
        keepAliveJob = null
    }

    /** 停保活并等在途保活帧写完，之后才写开阀帧（防两帧抢终端）。 */
    private suspend fun stopKeepAliveAndJoin() {
        val job = keepAliveJob
        keepAliveJob = null
        job?.cancel()
        job?.join()
    }

    private fun startPolling() {
        if (pollJob?.isActive == true) return
        val gen = generation
        pollJob = scope.launch {
            var firstSuccessLogged = false
            var failures = 0
            // consumptionTime 诊断日志限频：判定形态变化时记，形态不变
            // 每分钟记一条快照（717ms 一轮逐条记会冲掉全量日志）。
            var lastConsumptionVerdictKind = ""
            var lastConsumptionLoggedAtMillis = 0L
            while (gen == generation && phase == Phase.Using) {
                val cycleStart = System.currentTimeMillis()
                var succeeded = false
                try {
                    val conn = connection ?: break
                    // 不再每轮刷新通知基线：终端真无应答时那样会让
                    // 5 秒看门狗永远不触发。取帧在途/应答宽限由
                    // pollFetchStartedAtMillis/pollGraceUntilMillis 表达。
                    pollFetchStartedAtMillis = System.currentTimeMillis()
                    val frame = try {
                        val fetched = clientProvider()
                            .blueFrame("GetControlStatus", blueParams())
                        // 宽限只给成功取帧后等应答的这一轮；取帧
                        // 连续失败时不续宽限，看门狗照常断开。
                        pollGraceUntilMillis =
                            System.currentTimeMillis() + POLL_TIMEOUT_MS
                        fetched
                    } finally {
                        pollFetchStartedAtMillis = 0L
                    }
                    val noti = exchange(conn, TYPE_CONTROL_STATUS, frame, POLL_TIMEOUT_MS)
                    if (gen != generation || phase != Phase.Using) break
                    succeeded = true
                    if (!firstSuccessLogged) {
                        firstSuccessLogged = true
                        log(
                            "状态轮询首轮成功 type=4" +
                                " 金额=${jsonInt(noti.opt("consumptionAmount"))}分"
                        )
                        // 字段名清单（只有名字、无值）：consumptionTime
                        // 缺失或改名时靠这条定位，不用猜。
                        log("状态轮询 type=4 字段=${noti.keys().asSequence().joinToString(",")}")
                    }
                    val waterStatus = jsonInt(noti.opt("waterControlStatus"))
                    if (waterStatus != 0) {
                        handleWaterAnomaly(noti, waterStatus)
                        break
                    }
                    amountFen = jsonInt(noti.opt("consumptionAmount"))
                    // consumptionTime 形态不定：可能是计费起点时间戳
                    // （秒/毫秒），也可能是小数值已用时长（秒/毫秒）。
                    // 逐形态判定（见 classifyConsumptionTime），异常值
                    // 保留本地起点，绝不把 Unix 秒当时长显示。
                    val rawConsumptionTime = noti.opt("consumptionTime")
                    val nowMillis = System.currentTimeMillis()
                    val verdict = classifyConsumptionTime(rawConsumptionTime, nowMillis)
                    if (verdict.kind != lastConsumptionVerdictKind ||
                        nowMillis - lastConsumptionLoggedAtMillis >= 60_000L
                    ) {
                        lastConsumptionVerdictKind = verdict.kind
                        lastConsumptionLoggedAtMillis = nowMillis
                        log(
                            "状态轮询 consumptionTime原始值=" +
                                AppLog.diagnosticNumber(rawConsumptionTime) +
                                " 类型=${jsonTypeName(rawConsumptionTime)}" +
                                " 判定=${verdict.description}"
                        )
                    }
                    verdict.startMillis?.let { usageStartedAtMillis = it }
                    statusText = "使用中"
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // 单轮失败继续下一轮；连续无通知由 5 秒看门狗断开，
                    // 真断开由 GATT 回调处理，不在这里误杀用水显示。
                    failures += 1
                    if (failures <= 3) {
                        log("状态轮询失败第${failures}次：${describeError(e)}")
                    }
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
        log("用水异常 waterControlStatus=$waterStatus，上报并自动结束")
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
        // 基线从进使用中算起，不用空闲期的旧通知时间误触发。
        connection?.touchNotificationBaseline()
        val gen = generation
        watchdogJob = scope.launch {
            while (gen == generation && phase == Phase.Using) {
                delay(500)
                if (gen != generation || phase != Phase.Using) break
                val conn = connection ?: break
                val last = conn.lastNotificationAtMillis
                val now = System.currentTimeMillis()
                val fetchInFlight = pollFetchStartedAtMillis > 0 &&
                    now - pollFetchStartedAtMillis < POLL_FETCH_WATCHDOG_CAP_MS
                if (last > 0 &&
                    now - last > NOTIFICATION_TIMEOUT_MS &&
                    now > pollGraceUntilMillis && !fetchInFlight
                ) {
                    log("5 秒无通知超时（看门狗），主动断开")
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
        val conn = connection
        if (conn == null) {
            cleanupConnection()
            phase = Phase.List
            statusText = ""
            alert = "与洗浴设备的连接已断开。用水可能仍在继续，" +
                "请靠近设备重新连接查看。"
            return
        }
        phase = Phase.Ending
        statusText = "正在关阀，请稍后…"
        notice = null
        log("结束用水：停轮询/看门狗，写 EndConsumption 等 type=5")
        val polling = pollJob
        stopPolling()
        stopWatchdog()
        stopKeepAlive()
        try {
            // 等在途状态轮询帧写完再写关阀帧，防两帧抢终端。
            polling?.cancel()
            polling?.join()
            delay(600)
            val context = ctx ?: contextProvider(false).also { ctx = it }
            val client = clientProvider()
            val frame = client.blueFrame("EndConsumption", blueParams())
            val noti = exchange(conn, TYPE_END, frame, EXCHANGE_TIMEOUT_MS)
            val resultcode = jsonInt(noti.opt("resultcode"))
            val amount = jsonInt(noti.opt("amount"))
            if (amount > 0) amountFen = amount
            // 关阀应答的 time 原始值只读取记录、不采用：它到底是时长
            // 还是时间戳未经真机证实，最终用时仍按本地起点算（钳制
            // 见 elapsedText 与下方起点合理性检查），避免再把 Unix
            // 秒当时长显示成几十万小时。判定描述只为对照日志形态。
            val rawEndTime = noti.opt("time")
            val endVerdict = classifyConsumptionTime(
                rawEndTime, System.currentTimeMillis(),
            )
            log(
                "关阀应答 type=5 resultcode=$resultcode 金额=${amount}分" +
                    " time原始值=${AppLog.diagnosticNumber(rawEndTime)}" +
                    " 类型=${jsonTypeName(rawEndTime)}" +
                    " 形态判定=${endVerdict.description}（仅记录不采用）"
            )
            log("关阀应答 type=5 字段=${noti.keys().asSequence().joinToString(",")}")
            val nowMillis = System.currentTimeMillis()
            val localElapsedMillis = nowMillis - usageStartedAtMillis
            val elapsedText = elapsedText(
                if (usageStartedAtMillis > 0 &&
                    localElapsedMillis in 0..MAX_USAGE_ELAPSED_MS
                ) {
                    localElapsedMillis / 1000
                } else {
                    // 起点缺失/异常（如被清零）：用时按 0 显示，
                    // 不拿当前 Unix 时间冒充已用时长。
                    log(
                        "结束用时本地起点异常（起点=" +
                            AppLog.diagnosticNumber(usageStartedAtMillis) +
                            "），用时按 0 显示"
                    )
                    0L
                }
            )
            if (resultcode == 1) {
                val record = jsonRecord(noti.opt("record"))
                if (record.isEmpty()) {
                    throw AppException("服务器出现错误，请稍后重试")
                }
                statusText = "正在上传用水记录…"
                log("上传消费记录 WaterPayCommit（记录长度=${record.length}）")
                val committed = client.bathPayCommit(context, record)
                log("WaterPayCommit 结果=${if (committed) "成功" else "失败"}")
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
            // 上传期间已断开/退出：断开提示已由断开处理给出，
            // 不要再叠一条「已结束」通知与之矛盾。
            if (gen != generation) return
            log("用水结束流程完成，断开")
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
            log("结束用水失败：${describeError(e)}")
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
        isEditingDevice = true
        editJob = scope.launch {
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
                log("EditWaterTerm optype=$optype retcode=$retcode")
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
                log("EditWaterTerm optype=$optype 失败：${describeError(e)}")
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
            // 云端解帧偶发网络失败时重试一次；仍失败只丢这一帧并记日志，
            // 不再唤醒全部等待者——保活应答解帧失败不该误杀正在等的
            // 开阀 type=3，等待者由各自的超时文案收尾。
            var noti: JSONObject? = null
            var lastError: Exception? = null
            for (attempt in 1..2) {
                try {
                    noti = clientProvider().blueNotiResult(frame, r1, r2)
                    break
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    lastError = e
                    if (attempt == 1) delay(300)
                }
            }
            if (noti == null) {
                log(
                    "GetNotiResult 解帧失败（帧长=${frame.length / 2}字节，" +
                        "重试后仍失败）：${lastError?.let { describeError(it) }}"
                )
                continue
            }
            // 解帧 HTTP 期间会话已清理/换了新会话：旧帧绝不能分发给
            // 新会话的等待者（waiters 是跨会话共用的一张表）。
            if (gen != generation) break
            val type = jsonInt(noti.opt("type"))
            val waiter = waiters.remove(type)
            val resultcode = jsonInt(noti.opt("resultcode"))
            // 防刷屏：使用中轮询（type=4，717ms 一轮）与无等待者的保活
            // 回帧成功不逐条记，否则 500 条全量日志几分钟就被冲掉；
            // 轮询首轮成功与失败在 startPolling 里另记，异常码照记。
            val routine = resultcode == 0 &&
                (type == TYPE_CONTROL_STATUS || waiter == null)
            if (!routine) {
                log(
                    "解帧 type=$type resultcode=$resultcode" +
                        if (waiter != null) " → 交等待者" else "（无等待者，忽略）"
                )
            }
            // 无等待者的应答（如保活回帧）直接忽略，不串扰其他流程。
            waiter?.complete(noti)
        }
    }

    /**
     * 写一帧并等指定 type 的应答。先登记等待者再写帧，
     * 避免应答比登记先到而被当作无主帧丢弃。
     * 超时文案按命令区分（开阀 type=3 超时 ≠ 终端断开 ≠ 下单失败）。
     */
    private suspend fun exchange(
        conn: BleWaterConnection,
        expectedType: Int,
        frameHex: String,
        timeoutMs: Long,
    ): JSONObject {
        val label = typeLabel(expectedType)
        val deferred = CompletableDeferred<JSONObject>()
        waiters.put(expectedType, deferred)?.cancel()
        try {
            conn.writeFrame(frameHex, label)
            return withTimeout(timeoutMs) { deferred.await() }
        } catch (e: TimeoutCancellationException) {
            if (!currentCoroutineContext().isActive) throw e
            log("$label 等 type=$expectedType 应答超时（${timeoutMs}ms）")
            throw AppException(
                "${label}指令已发送，但终端没有应答，请靠近设备后重试"
            )
        } finally {
            if (waiters[expectedType] === deferred) waiters.remove(expectedType)
        }
    }

    private fun typeLabel(type: Int): String = when (type) {
        TYPE_GET_KEY -> "认证"
        TYPE_GET_LOG -> "同步记录"
        TYPE_ORDER -> "开阀"
        TYPE_CONTROL_STATUS -> "查询状态"
        TYPE_END -> "关阀"
        TYPE_RECORD_ACK -> "记录回执"
        else -> "蓝牙"
    }

    private fun failWaiters(error: Exception) {
        val pending = waiters.values.toList()
        waiters.clear()
        pending.forEach { deferred ->
            if (!deferred.isCompleted) deferred.completeExceptionally(error)
        }
    }

    /**
     * 终端/系统主动断开（非本 App 主动 close）：按所处阶段区分提示，
     * GATT status 进日志（19=终端主动断开、8=连接超时、62=连接失败等）。
     * 连接/握手阶段只唤醒等待者，由 connectInternal 统一提示，
     * 避免认证交换一直挂到超时才报错。
     */
    private fun handleUnexpectedDisconnect(gen: Int, status: Int) {
        if (gen != generation) return
        val phaseAtDisconnect = phase
        val stageAtDisconnect = startStage
        log(
            "终端断开连接 GATT status=$status" +
                "（${disconnectReason(status)}）阶段=$phaseAtDisconnect" +
                if (stageAtDisconnect.isNotEmpty()) "/$stageAtDisconnect" else ""
        )
        if (phase == Phase.Connecting || phase == Phase.List) {
            failWaiters(
                AppException(
                    "终端在连接过程中断开了蓝牙（${disconnectReason(status)}），请重新连接"
                )
            )
            return
        }
        cleanupConnection()
        phase = Phase.List
        statusText = ""
        alert = when {
            phaseAtDisconnect == Phase.Starting &&
                stageAtDisconnect == "等待余额确认" ->
                "等待余额确认时终端断开了蓝牙连接，未开阀，请重新连接"
            phaseAtDisconnect == Phase.Starting ->
                "终端在${stageAtDisconnect.ifEmpty { "开始使用" }}过程中断开了" +
                    "蓝牙连接，未收到开阀应答，请重新连接"
            phaseAtDisconnect == Phase.Using ||
                phaseAtDisconnect == Phase.Ending ->
                "与洗浴设备的连接已断开（${disconnectReason(status)}）。" +
                    "用水可能仍在继续，请靠近设备重新连接查看。"
            else ->
                "终端断开了蓝牙连接（${disconnectReason(status)}），请重新连接"
        }
        load(force = true)
    }

    private fun disconnectReason(status: Int): String = when (status) {
        19 -> "终端主动断开"
        8 -> "连接超时"
        62, 61, 60 -> "连接失败"
        133 -> "蓝牙连接错误"
        0 -> "正常断开"
        // 具体 status 只进诊断日志，上屏不带内部状态码。
        else -> "连接中断"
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
        startStage = ""
        pollFetchStartedAtMillis = 0L
        pollGraceUntilMillis = 0L
        isContinue = false
        amountFen = 0
        usageStartedAtMillis = 0L
    }

    /**
     * 退出登录/登录失效/换账号：断开并清掉全部洗浴状态。
     * 全量日志由用户开关控制，不随退出清除（账号页可查看/手动清空）。
     */
    fun reset() {
        loadJob?.cancel()
        editJob?.cancel()
        connectJob?.cancel()
        startJob?.cancel()
        endJob?.cancel()
        cleanupConnection()
        phase = Phase.List
        statusText = ""
        isLoading = false
        isEditingDevice = false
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
        if (r1 != null && r1 != JSONObject.NULL) params.put("R1", r1)
        if (r2 != null && r2 != JSONObject.NULL) params.put("R2", r2)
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

    /** consumptionTime/time 的形态判定结果：[startMillis] 非空才可采用为计费起点。 */
    private data class ConsumptionTimeVerdict(
        val kind: String,
        val startMillis: Long?,
        val description: String,
    )

    /**
     * 判定 consumptionTime（轮询）/ time（结束）的形态，返回可采用的
     * 计费起点。真机曾把 Unix 秒当时长显示成 499408:13:34，根源是
     * 形态没分清就直接套公式；这里逐形态识别、全部封顶 24 小时：
     * - 时间戳秒/毫秒：还原起点距今 0～24 小时内才采用；
     * - 小数值已用时长：>86400 且 ≤86400000 只能是毫秒时长；
     *   ≤86400 时秒/毫秒两种读法都成立（毫秒读法 ≤86.4 秒），
     *   新开阀时本地起点可信、取与本地已用更接近的读法；恢复上次
     *   用水时本地起点不可信，默认按秒读，但秒读法超过单次限时
     *   +30 分钟宽限时改按毫秒读（真时长到限时会自动停水，
     *   不可能远超限时；毫秒时长超过 86.4 秒后本就无歧义）；
     * - 缺失/非数字/非正/超出以上全部范围：不采用，保留本地起点。
     */
    private fun classifyConsumptionTime(
        raw: Any?,
        nowMillis: Long,
    ): ConsumptionTimeVerdict {
        val value = when (raw) {
            is Number -> raw.toLong()
            is String -> raw.trim().toLongOrNull()
                ?: raw.trim().toDoubleOrNull()?.toLong()
            else -> null
        } ?: return ConsumptionTimeVerdict(
            "missing", null, "缺失或非数字，保留本地起点",
        )
        if (value <= 0) {
            return ConsumptionTimeVerdict(
                "nonpositive", null, "非正值，保留本地起点",
            )
        }
        // 时间戳形态（先判大数值，避免把 Unix 秒误读成时长）。
        if (value in (nowMillis - MAX_USAGE_ELAPSED_MS) / 1000..nowMillis / 1000) {
            return ConsumptionTimeVerdict(
                "epoch-seconds", value * 1000,
                "计费起点时间戳(秒)，已用${(nowMillis - value * 1000) / 1000}秒",
            )
        }
        if (value in nowMillis - MAX_USAGE_ELAPSED_MS..nowMillis) {
            return ConsumptionTimeVerdict(
                "epoch-millis", value,
                "计费起点时间戳(毫秒)，已用${(nowMillis - value) / 1000}秒",
            )
        }
        // 小数值已用时长形态。
        if (value > MAX_USAGE_ELAPSED_SECONDS &&
            value <= MAX_USAGE_ELAPSED_MS
        ) {
            return ConsumptionTimeVerdict(
                "duration-millis", nowMillis - value,
                "已用时长(毫秒)，已用${value / 1000}秒",
            )
        }
        if (value <= MAX_USAGE_ELAPSED_SECONDS) {
            val secondsElapsedMillis = value * 1000
            val localElapsedMillis = nowMillis - usageStartedAtMillis
            val useMillis = if (!isContinue && usageStartedAtMillis > 0 &&
                localElapsedMillis in 0..MAX_USAGE_ELAPSED_MS
            ) {
                // 新开阀：本地起点可信，取更接近本地已用的读法；
                // 值 <1000 时优先按秒（毫秒读法不足 1 秒，首轮
                // 轮询的本地已用本就接近 0，接近程度不可靠）。
                value >= 1000 &&
                    kotlin.math.abs(value - localElapsedMillis) <
                    kotlin.math.abs(secondsElapsedMillis - localElapsedMillis)
            } else {
                // 恢复用水：默认按秒；秒读法远超单次限时才改按毫秒。
                value > effectiveLimit.maxTimeMinutes * 60L + 1800L
            }
            return if (useMillis) {
                ConsumptionTimeVerdict(
                    "duration-millis-small", nowMillis - value,
                    "已用时长(毫秒)，已用${value / 1000}秒",
                )
            } else {
                ConsumptionTimeVerdict(
                    "duration-seconds", nowMillis - secondsElapsedMillis,
                    "已用时长(秒)，已用${value}秒",
                )
            }
        }
        return ConsumptionTimeVerdict(
            "out-of-range", null, "超出时间戳与时长合理范围，保留本地起点",
        )
    }

    /** JSON 值的类型名（诊断日志用，只报类型不报内容）。 */
    private fun jsonTypeName(value: Any?): String = when (value) {
        null, JSONObject.NULL -> "缺失"
        is String -> "字符串"
        is Number -> "数字(${value.javaClass.simpleName})"
        is Boolean -> "布尔"
        is JSONObject -> "对象"
        is org.json.JSONArray -> "数组"
        else -> value.javaClass.simpleName
    }

    private fun elapsedText(seconds: Long): String {
        // 上限钳制 24 小时：任何上游异常都不能再显示几十万小时。
        val safe = seconds.coerceIn(0, MAX_USAGE_ELAPSED_SECONDS)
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

        private const val EXCHANGE_TIMEOUT_MS = 10_000L
        private const val POLL_TIMEOUT_MS = 4_000L
        private const val POLL_INTERVAL_MS = 717L
        private const val KEEP_ALIVE_INTERVAL_MS = 4_000L
        private const val NOTIFICATION_TIMEOUT_MS = 5_000L
        private const val POLL_FETCH_WATCHDOG_CAP_MS = 10_000L
        private const val LOW_BALANCE_CONFIRM_TIMEOUT_MS = 120_000L

        // getWaterParam 实测默认：1000 分 / 60 分钟（文档 5.0）。
        private const val DEFAULT_MAX_FARE_FEN = 1000
        private const val DEFAULT_MAX_TIME_MINUTES = 60

        /** 单次用水已用时长合理上限 24 小时（判定与显示钳制共用）。 */
        private const val MAX_USAGE_ELAPSED_SECONDS = 24L * 60 * 60
        private const val MAX_USAGE_ELAPSED_MS = MAX_USAGE_ELAPSED_SECONDS * 1000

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
