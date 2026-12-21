package com.yukioooooo0.yige.data

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 全 App 状态（对齐 iOS AppState）：完美校园、热水、请假三块。
 * 刷新串行化、取消信号不展示、过期静默重登。
 */
class AppState(private val appContext: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    var account by mutableStateOf<Account?>(SecureStore.loadAccount())
        private set
    var balance by mutableStateOf<CardBalance?>(null)
        private set
    var elec by mutableStateOf<ElecData?>(null)
        private set
    var drinkingWater by mutableStateOf<DrinkingWater?>(null)
        private set
    var isRefreshing by mutableStateOf(false)
        private set
    var errorMessage by mutableStateOf<String?>(null)

    // 热水
    var hotWaterInfo by mutableStateOf<HotWaterInfo?>(null)
        private set
    var hotWaterSession by mutableStateOf<HotWaterSession?>(null)
        private set
    var isHotWaterBusy by mutableStateOf(false)
        private set
    var isLoadingHotWater by mutableStateOf(false)
        private set
    var hotWaterError by mutableStateOf<String?>(null)
    var hotWaterNotice by mutableStateOf<String?>(null)

    /**
     * 热水 6 位终端码：首页折叠行与生活页共用同一份，持久化保存（设备码非凭据，
     * 存普通 SharedPreferences），下次打开自动填好；退出登录不清除。
     */
    var hotWaterTermcode by mutableStateOf(
        appContext.getSharedPreferences("yige-state", Context.MODE_PRIVATE)
            .getString(HOT_WATER_TERMCODE_KEY, null)
            .orEmpty().filter { it in '0'..'9' }.take(6)
    )
        private set
    private var waterContext: WanxiaoClient.WaterH5Context? = null
    private var hotWaterPollJob: Job? = null

    /** 蓝牙洗浴状态机（只在生活页展示，首页不加）；复用热水同一 H5 通道。 */
    val bleBath = BleBathController(
        context = appContext,
        accountProvider = { account },
        contextProvider = { force -> ensureWaterContext(force) },
        clientProvider = { hotWaterClient() },
    )

    // 请假
    var hasLeaveCredential by mutableStateOf(SecureStore.loadLeaveCredential() != null)
        private set
    var leaveStudent by mutableStateOf<LeaveStudent?>(null)
        private set
    var leaveRecords by mutableStateOf<List<LeaveRecord>>(emptyList())
        private set
    var eliminateRecords by mutableStateOf<List<EliminateRecord>>(emptyList())
        private set
    var leaveError by mutableStateOf<String?>(null)
    var isLoadingLeave by mutableStateOf(false)
        private set
    private val leaveClient = LeaveClient()

    private var refreshJob: Job? = null
    private var leaveRefreshJob: Job? = null

    /**
     * 已登录 = 有账号且会话还在。登录失效时清掉会话但保留账号信息
     * （姓名/手机号方便重新登录），此时 isLoggedIn 为 false：
     * 热水卡/首页热水行隐藏，账号页徽标显示「未登录」。
     */
    val isLoggedIn: Boolean get() = account?.session?.isNotEmpty() == true

    /** 曾登录但会话已失效（账号信息还在，等重新登录）。 */
    val sessionExpired: Boolean get() = account != null && !isLoggedIn

    /**
     * 落到未登录状态：清失效会话/密钥/token 与已加载数据，
     * 保留账号信息（姓名/手机号/deviceId）方便重新登录。
     */
    fun markSessionExpired() {
        val acc = account ?: return
        val cleared = acc.copy(session = "", key = "", token = "")
        account = cleared
        SecureStore.saveAccount(cleared)
        balance = null; elec = null; drinkingWater = null
        hotWaterPollJob?.cancel(); hotWaterPollJob = null
        hotWaterInfo = null; hotWaterSession = null
        hotWaterError = null; hotWaterNotice = null
        waterContext = null
        bleBath.reset()
        prefs.edit().remove(HOT_WATER_SESSION_KEY).apply()
        errorMessage = "登录已失效，请重新登录"
    }

    private val prefs get() =
        appContext.getSharedPreferences("yige-state", Context.MODE_PRIVATE)

    fun onLoggedIn(acc: Account) {
        bleBath.reset()
        account = acc
        SecureStore.saveAccount(acc)
        errorMessage = null
        refresh()
        loadHotWater()
    }

    fun logout() {
        SecureStore.clearAccount()
        account = null
        balance = null; elec = null; drinkingWater = null
        hotWaterPollJob?.cancel(); hotWaterPollJob = null
        hotWaterInfo = null; hotWaterSession = null
        hotWaterError = null; hotWaterNotice = null
        waterContext = null
        bleBath.reset()
        prefs.edit().remove(HOT_WATER_SESSION_KEY).apply()
    }

    // ---- 热水 ----

    /** 更新终端码（只留数字、最多 6 位）并立即持久化；清空时删掉保存值。 */
    fun updateHotWaterTermcode(code: String) {
        val clean = code.filter { it in '0'..'9' }.take(6)
        if (clean == hotWaterTermcode) return
        hotWaterTermcode = clean
        if (clean.isEmpty()) {
            prefs.edit().remove(HOT_WATER_TERMCODE_KEY).apply()
        } else {
            prefs.edit().putString(HOT_WATER_TERMCODE_KEY, clean).apply()
        }
    }

    private suspend fun ensureWaterContext(force: Boolean = false): WanxiaoClient.WaterH5Context {
        if (!force) waterContext?.let { return it }
        val acc = account ?: throw AppException("请先登录完美校园")
        val ctx = WanxiaoClient(acc.session, acc.key).waterContext(acc)
        waterContext = ctx
        return ctx
    }

    private fun hotWaterClient() = WanxiaoClient(account?.session, account?.key)

    fun loadHotWater() {
        if (!isLoggedIn || isLoadingHotWater) return
        scope.launch {
            isLoadingHotWater = true
            try {
                val ctx = ensureWaterContext()
                hotWaterInfo = hotWaterClient().hotWaterInfo(ctx)
                hotWaterError = null
            } catch (e: Exception) {
                if (e.userFacingMessage() == null) return@launch
                try {
                    val ctx = ensureWaterContext(force = true)
                    hotWaterInfo = hotWaterClient().hotWaterInfo(ctx)
                    hotWaterError = null
                } catch (retry: Exception) {
                    hotWaterError = retry.userFacingMessage()
                }
            } finally {
                isLoadingHotWater = false
            }
            restoreHotWaterSessionIfNeeded()
        }
    }

    private fun restoreHotWaterSessionIfNeeded() {
        if (hotWaterSession != null) return
        val saved = prefs.getString(HOT_WATER_SESSION_KEY, null)
            ?.let { HotWaterSession.fromJson(it) } ?: return
        hotWaterSession = saved
        startHotWaterPolling()
    }

    private fun persistHotWaterSession() {
        val s = hotWaterSession
        if (s != null) prefs.edit().putString(HOT_WATER_SESSION_KEY, s.toJson()).apply()
        else prefs.edit().remove(HOT_WATER_SESSION_KEY).apply()
    }

    /** 开阀（真实出水扣费）：termcode 与 qrContent 二选一。失败抛中文异常。 */
    suspend fun openHotWater(termcode: String?, qrContent: String?) {
        if (isHotWaterBusy || hotWaterSession != null) return
        val limit = hotWaterInfo?.limit
        if (limit == null || !limit.isSet) throw AppException("请先设置热水单次限额")
        isHotWaterBusy = true
        try {
            val ctx = ensureWaterContext()
            hotWaterSession = hotWaterClient().openHotWaterValve(ctx, termcode, qrContent, limit)
            hotWaterNotice = null
            hotWaterError = null
            persistHotWaterSession()
            startHotWaterPolling()
        } finally {
            isHotWaterBusy = false
        }
    }

    private fun startHotWaterPolling() {
        hotWaterPollJob?.cancel()
        hotWaterPollJob = scope.launch {
            while (true) {
                delay(5_000)
                val session = hotWaterSession ?: return@launch
                try {
                    val ctx = ensureWaterContext()
                    val status = hotWaterClient().pollHotWaterValve(ctx, session)
                    if (!status.isRunning) {
                        finishHotWater("用水已结束，扣费稍后在消费明细中查询")
                        return@launch
                    }
                } catch (e: Exception) {
                    if (e.userFacingMessage() == null) return@launch
                    waterContext = null // 下轮重新 entrance
                }
            }
        }
    }

    private fun finishHotWater(notice: String) {
        hotWaterPollJob?.cancel(); hotWaterPollJob = null
        hotWaterSession = null
        hotWaterNotice = notice
        persistHotWaterSession()
        loadHotWater()
    }

    suspend fun closeHotWater() {
        val session = hotWaterSession ?: return
        if (isHotWaterBusy) return
        isHotWaterBusy = true
        try {
            val ctx = ensureWaterContext()
            hotWaterClient().closeHotWaterValve(ctx, session)
            finishHotWater("关阀成功，您的用水信息请稍后在消费明细中查询")
        } finally {
            isHotWaterBusy = false
        }
    }

    suspend fun saveHotWaterLimit(limit: HotWaterLimit) {
        if (isHotWaterBusy) return
        isHotWaterBusy = true
        try {
            val ctx = ensureWaterContext()
            hotWaterClient().saveHotWaterLimit(ctx, limit)
            hotWaterInfo = hotWaterClient().hotWaterInfo(ctx)
        } finally {
            isHotWaterBusy = false
        }
    }

    // ---- 完美校园刷新 ----

    fun refresh() {
        if (refreshJob?.isActive == true) return
        refreshJob = scope.launch { performRefresh() }
    }

    private suspend fun performRefresh() {
        val acc = account ?: return
        if (!isLoggedIn) return
        if (isRefreshing) return
        isRefreshing = true
        try {
            loadAll(acc)
        } catch (e: Exception) {
            if (e.userFacingMessage() == null) return
            var reloginExpired = false
            val relogged = try {
                WanxiaoClient(null, null).relogin(acc)
            } catch (re: WanxiaoAuthExpiredException) {
                reloginExpired = true
                null
            } catch (re: Exception) {
                null
            }
            if (relogged != null) {
                account = relogged
                SecureStore.saveAccount(relogged)
                try {
                    loadAll(relogged)
                    errorMessage = null
                    return
                } catch (retry: Exception) {
                    if (retry is WanxiaoAuthExpiredException) {
                        markSessionExpired()
                    } else {
                        errorMessage = retry.userFacingMessage()
                    }
                    return
                }
            }
            // 静默重登救不回来的登录失效：落到未登录状态等重新登录，
            // 不再顶着「已登录」显示热水卡和失效横幅。
            if (e is WanxiaoAuthExpiredException || reloginExpired) {
                markSessionExpired()
            } else {
                errorMessage = e.userFacingMessage()
            }
        } finally {
            isRefreshing = false
        }
    }

    private suspend fun loadAll(acc: Account) {
        val client = WanxiaoClient(acc.session, acc.key)
        val (bal, outid) = client.queryBalance(acc)
        balance = bal
        if (outid.isNotEmpty() && account != null) {
            val updated = account!!.copy(outid = outid)
            account = updated
            SecureStore.saveAccount(updated)
        }
        var firstError: Exception? = null
        try { elec = client.fetchElec(acc) }
        catch (e: Exception) { if (e.userFacingMessage() != null) firstError = e }
        try { drinkingWater = client.fetchDrinkingWater(acc) }
        catch (e: Exception) {
            if (e.userFacingMessage() != null && firstError == null) firstError = e
        }
        if (firstError != null) throw firstError
        errorMessage = null
    }

    // ---- 请假 ----

    fun syncLeaveCredentialFlag() {
        hasLeaveCredential = SecureStore.loadLeaveCredential() != null
        if (!hasLeaveCredential) {
            leaveStudent = null
            leaveRecords = emptyList()
            eliminateRecords = emptyList()
            leaveError = null
        }
    }

    val waitingEliminateRecords: List<EliminateRecord>
        get() = eliminateRecords.filter { it.isWaiting }

    /** 已提交、销假审批中的记录（提醒卡用，通过后自动消失）。 */
    val pendingEliminateRecords: List<EliminateRecord>
        get() = eliminateRecords.filter { it.state == 0 }

    fun eliminateRecordFor(leaveId: String): EliminateRecord? =
        eliminateRecords.firstOrNull { it.id == leaveId }

    fun refreshLeave() {
        if (leaveRefreshJob?.isActive == true) return
        leaveRefreshJob = scope.launch { performRefreshLeave() }
    }

    private suspend fun performRefreshLeave() {
        syncLeaveCredentialFlag()
        val credential = SecureStore.loadLeaveCredential() ?: return
        if (isLoadingLeave) return
        isLoadingLeave = true
        try {
            val student = leaveClient.studentInfo(credential)
            leaveStudent = student
            leaveRecords = leaveClient.list(credential, student.xqId)
            leaveError = null
            try {
                eliminateRecords = leaveClient.eliminateList(credential, student.xqId)
            } catch (e: Exception) {
                // 销假列表失败不拖垮请假页
            }
            LeaveNotifier.process(appContext, leaveRecords)
        } catch (e: Exception) {
            leaveError = e.userFacingMessage()
        } finally {
            isLoadingLeave = false
        }
    }

    private fun credentialOrThrow(): LeaveCredential =
        SecureStore.loadLeaveCredential() ?: throw AppException("还没有添加请假账号")

    suspend fun leaveDetail(id: String): LeaveDetail =
        leaveClient.detail(credentialOrThrow(), id)

    suspend fun submitLeave(submission: LeaveSubmission) {
        leaveClient.submit(credentialOrThrow(), submission)
        refreshLeave()
        leaveRefreshJob?.join()
        if (LeaveNotifier.reminderEnabled(appContext)) {
            LeaveNotifier.scheduleBackgroundRefresh(appContext)
        }
        LeaveNotifier.onLeaveSubmitted(appContext, leaveRecords)
    }

    suspend fun revokeLeave(id: String) {
        leaveClient.revoke(credentialOrThrow(), id)
        refreshLeave()
    }

    suspend fun eliminateDetail(id: String, waiting: Boolean): EliminateDetail {
        val credential = credentialOrThrow()
        return if (waiting) leaveClient.eliminateWaitingDetail(credential, id)
        else leaveClient.eliminateDetail(credential, id)
    }

    suspend fun submitEliminate(qjid: String) {
        leaveClient.submitEliminate(credentialOrThrow(), qjid)
        refreshLeave()
    }

    suspend fun revokeEliminate(xjid: String) {
        leaveClient.revokeEliminate(credentialOrThrow(), xjid)
        refreshLeave()
    }

    suspend fun resubmitEliminate(xjid: String, qjid: String) {
        leaveClient.resubmitEliminate(credentialOrThrow(), xjid, qjid)
        refreshLeave()
    }

    companion object {
        private const val HOT_WATER_SESSION_KEY = "hot-water-session"
        private const val HOT_WATER_TERMCODE_KEY = "hot-water-termcode"
    }
}
