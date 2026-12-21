import Foundation

@MainActor
final class AppState: ObservableObject {
    @Published var account: Account?
    @Published var balance: CardBalance?
    @Published var elec: ElecData?
    @Published var drinkingWater: DrinkingWater?
    @Published var isRefreshing = false
    @Published var errorMessage: String?
    @Published var lastUpdated: Date?

    // 智慧用水 · 热水开阀
    @Published var hotWaterInfo: HotWaterInfo?
    @Published var hotWaterSession: HotWaterSession?   // 非 nil = 使用中
    @Published var isHotWaterBusy = false               // 开阀/关阀/保存限额中
    @Published var isLoadingHotWater = false
    @Published var hotWaterError: String?
    @Published var hotWaterNotice: String?              // 结束/关阀成功提示
    /// 热水 6 位终端码：首页折叠行与生活页共用同一份，改动即持久化到
    /// UserDefaults（设备上的公开编号，非凭据，不进 Keychain）。
    /// 部分输入也保存，下次打开原样填回；清空则删掉保存值。
    @Published var hotWaterTermcode = "" {
        didSet {
            if hotWaterTermcode.isEmpty {
                UserDefaults.standard.removeObject(
                    forKey: Self.hotWaterTermcodeKey)
            } else {
                UserDefaults.standard.set(
                    hotWaterTermcode, forKey: Self.hotWaterTermcodeKey)
            }
        }
    }
    private var waterContext: WanxiaoClient.WaterH5Context?
    /// 充值字段已尝试静默重登补取（服务端仍不返回时不反复重登，
    /// 用默认值继续查渠道）；退出/失效时清掉。
    private var rechargeFieldsAttempted = false
    private var hotWaterPollTask: Task<Void, Never>?
    /// 热水轮询连续失败只记首条进日志，避免 5 秒一条刷满。
    private var hotWaterPollFailureLogged = false

    // 智慧用水 · 蓝牙洗浴（状态机自带 BLE，依赖由这里注入）
    let bluetoothBath = BluetoothBathManager()
    private static let hotWaterSessionKey = "hot-water-session"
    private static let hotWaterTermcodeKey = "hot-water-termcode"

    // 请假平台
    @Published var hasLeaveCredential = false
    @Published var leaveStudent: LeaveStudent?
    @Published var leaveRecords: [LeaveRecord] = []
    @Published var eliminateRecords: [EliminateRecord] = []
    @Published var leaveError: String?
    @Published var isLoadingLeave = false
    private let leaveClient = LeaveClient()
    // 刷新串行化：并发调用共享同一个任务，避免互相取消报 cancelled。
    private var refreshTask: Task<Void, Never>?
    private var leaveRefreshTask: Task<Void, Never>?

    init() {
        account = KeychainStore.load()
        hasLeaveCredential = KeychainStore.loadLeaveCredential() != nil
        // 恢复上次保存的终端码（只认数字、最多 6 位，防旧数据脏值）。
        let savedTermcode = UserDefaults.standard.string(
            forKey: Self.hotWaterTermcodeKey) ?? ""
        hotWaterTermcode = String(
            savedTermcode.filter { $0.isASCII && $0.isNumber }.prefix(6))
        bluetoothBath.dependenciesProvider = { [weak self] force in
            guard let self, let account = self.account, self.isLoggedIn else {
                throw BathError.message("请先登录完美校园")
            }
            let ctx = try await self.ensureWaterContext(force: force)
            return BathDependencies(
                account: account,
                client: WanxiaoClient(session: account.session,
                                      key: account.key),
                ctx: ctx)
        }
    }

    /// 已登录 = 有账号且会话还在。登录失效时清掉会话但保留账号信息
    /// （姓名/手机号方便重新登录），此时 isLoggedIn 为 false：
    /// 热水卡/首页热水行隐藏，账号页徽标显示「未登录」。
    var isLoggedIn: Bool {
        guard let account else { return false }
        return !account.session.isEmpty
    }

    /// 曾登录但会话已失效（账号信息还在，等重新登录）。
    var sessionExpired: Bool { account != nil && !isLoggedIn }

    /// 统一日志包装：成功记结果、失败记结果码/中文摘要后原样抛回。
    /// success 只拼计数/状态类信息，绝不拼凭据与个人标识。
    private func logged<T>(module: String, action: String,
                           success: (T) -> String = { _ in "成功" },
                           operation: @MainActor () async throws -> T)
        async throws -> T {
        do {
            let value = try await operation()
            AppLog.shared.log(module: module, action: action,
                              result: success(value))
            return value
        } catch {
            AppLog.shared.logError(module: module, action: action,
                                   error: error)
            throw error
        }
    }

    /// 落到未登录状态：清失效会话/密钥/token 与已加载数据，
    /// 保留账号信息（姓名/手机号/deviceId）方便重新登录。
    func markSessionExpired() {
        guard var acc = account else { return }
        if !acc.session.isEmpty {
            AppLog.shared.log(module: "完美校园", action: "登录失效",
                              result: "落到未登录状态")
        }
        acc.session = ""
        acc.key = ""
        acc.token = ""
        account = acc
        KeychainStore.save(acc)
        balance = nil
        elec = nil
        drinkingWater = nil
        hotWaterPollTask?.cancel()
        hotWaterPollTask = nil
        hotWaterInfo = nil
        hotWaterSession = nil
        hotWaterError = nil
        hotWaterNotice = nil
        waterContext = nil
        rechargeFieldsAttempted = false
        bluetoothBath.resetForLogout()
        UserDefaults.standard.removeObject(forKey: Self.hotWaterSessionKey)
        errorMessage = "登录已失效，请重新登录"
    }

    func logout() {
        KeychainStore.clear()
        account = nil
        balance = nil
        elec = nil
        drinkingWater = nil
        hotWaterPollTask?.cancel()
        hotWaterPollTask = nil
        hotWaterInfo = nil
        hotWaterSession = nil
        hotWaterError = nil
        hotWaterNotice = nil
        waterContext = nil
        rechargeFieldsAttempted = false
        bluetoothBath.resetForLogout()
        UserDefaults.standard.removeObject(forKey: Self.hotWaterSessionKey)
    }

    /// 加载蓝牙洗浴默认限额与已绑定设备（生活页出现/下拉刷新时调用，
    /// 连接中或使用中时状态机内部会跳过，不打断用水）。
    func loadBluetoothBath() async {
        guard isLoggedIn else { return }
        await bluetoothBath.load()
    }

    // MARK: - 热水开阀

    /// 拿（或复用）智慧用水 H5 票据；force 时重新 entrance。
    private func ensureWaterContext(force: Bool = false)
        async throws -> WanxiaoClient.WaterH5Context {
        if !force, let waterContext { return waterContext }
        guard let account else {
            throw WanxiaoError.server(code: "", message: "请先登录完美校园")
        }
        let client = WanxiaoClient(session: account.session, key: account.key)
        do {
            let ctx = try await client.waterContext(account: account)
            waterContext = ctx
            AppLog.shared.log(module: "智慧用水", action: "获取H5票据",
                              result: "成功\(force ? "（强制刷新）" : "")")
            return ctx
        } catch {
            AppLog.shared.logError(module: "智慧用水", action: "获取H5票据",
                                   error: error)
            throw error
        }
    }

    private var hotWaterClient: WanxiaoClient {
        WanxiaoClient(session: account?.session, key: account?.key)
    }

    /// 加载热水余额/限额；若有未结束的开阀会话（App 被杀后重进），恢复轮询。
    func loadHotWater() async {
        guard isLoggedIn, !isLoadingHotWater else { return }
        isLoadingHotWater = true
        defer { isLoadingHotWater = false }
        do {
            let ctx = try await ensureWaterContext()
            hotWaterInfo = try await hotWaterClient.hotWaterInfo(ctx)
            hotWaterError = nil
            logHotWaterLoaded()
        } catch let error where error.isCancellationSignal {
            return
        } catch {
            // 票据可能过期：重新 entrance 再试一次。
            do {
                let ctx = try await ensureWaterContext(force: true)
                hotWaterInfo = try await hotWaterClient.hotWaterInfo(ctx)
                hotWaterError = nil
                logHotWaterLoaded()
            } catch let retryError where retryError.isCancellationSignal {
                return
            } catch {
                AppLog.shared.logError(module: "热水", action: "加载热水信息",
                                       error: retryError)
                hotWaterError = error.userFacingMessage
            }
        }
        restoreHotWaterSessionIfNeeded()
    }

    private func logHotWaterLoaded() {
        let limit = hotWaterInfo?.limit
        AppLog.shared.log(
            module: "热水", action: "加载热水信息",
            result: "成功 限额=\(limit?.maxFareFen ?? 0)分/\(limit?.maxTimeMinutes ?? 0)分钟")
    }

    private func restoreHotWaterSessionIfNeeded() {
        guard hotWaterSession == nil,
              let data = UserDefaults.standard.data(forKey: Self.hotWaterSessionKey),
              let saved = try? JSONDecoder().decode(HotWaterSession.self, from: data)
        else { return }
        hotWaterSession = saved
        startHotWaterPolling()
    }

    private func persistHotWaterSession() {
        if let hotWaterSession,
           let data = try? JSONEncoder().encode(hotWaterSession) {
            UserDefaults.standard.set(data, forKey: Self.hotWaterSessionKey)
        } else {
            UserDefaults.standard.removeObject(forKey: Self.hotWaterSessionKey)
        }
    }

    /// 开阀（真实出水扣费）：termcode 与 qrContent 二选一。
    func openHotWater(termcode: String?, qrContent: String?) async throws {
        guard !isHotWaterBusy, hotWaterSession == nil else { return }
        guard let limit = hotWaterInfo?.limit, limit.isSet else {
            throw WanxiaoError.server(code: "", message: "请先设置热水单次限额")
        }
        isHotWaterBusy = true
        defer { isHotWaterBusy = false }
        do {
            let ctx = try await ensureWaterContext()
            let session = try await hotWaterClient.openHotWaterValve(
                ctx, termcode: termcode, qrContent: qrContent, limit: limit)
            hotWaterSession = session
            hotWaterNotice = nil
            hotWaterError = nil
            persistHotWaterSession()
            startHotWaterPolling()
            AppLog.shared.log(
                module: "热水", action: "开阀",
                result: "成功 方式=\(qrContent == nil ? "终端码" : "扫码")")
        } catch {
            AppLog.shared.logError(module: "热水", action: "开阀",
                                   error: error)
            throw error
        }
    }

    /// 使用中每 5 秒轮询；自动结束（到限时/限费/异常）时清会话并提示。
    private func startHotWaterPolling() {
        hotWaterPollTask?.cancel()
        hotWaterPollTask = Task { [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 5_000_000_000)
                guard let self, !Task.isCancelled,
                      let session = self.hotWaterSession else { return }
                do {
                    let ctx = try await self.ensureWaterContext()
                    let status = try await self.hotWaterClient
                        .pollHotWaterValve(ctx, session: session)
                    self.hotWaterPollFailureLogged = false
                    if !status.isRunning {
                        AppLog.shared.log(
                            module: "热水", action: "轮询确认用水结束",
                            result: "termStatus=\(status.termStatus) endType=\(status.endType)")
                        self.finishHotWater(
                            notice: "用水已结束，扣费稍后在消费明细中查询")
                        return
                    }
                } catch let error where error.isCancellationSignal {
                    return
                } catch {
                    if !self.hotWaterPollFailureLogged {
                        self.hotWaterPollFailureLogged = true
                        AppLog.shared.logError(module: "热水",
                                               action: "使用中轮询",
                                               error: error)
                    }
                    // 轮询失败不中断使用中状态，下一轮再试；
                    // 票据过期时下轮 ensure 会复用旧票据，强制刷新一次。
                    self.waterContext = nil
                }
            }
        }
    }

    private func finishHotWater(notice: String) {
        AppLog.shared.log(module: "热水", action: "用水结束", result: notice)
        hotWaterPollTask?.cancel()
        hotWaterPollTask = nil
        hotWaterSession = nil
        hotWaterNotice = notice
        persistHotWaterSession()
        Task { await loadHotWater() }
    }

    /// 结束用水（关阀 + 轮询确认）。
    func closeHotWater() async throws {
        guard let session = hotWaterSession, !isHotWaterBusy else { return }
        isHotWaterBusy = true
        defer { isHotWaterBusy = false }
        do {
            let ctx = try await ensureWaterContext()
            try await hotWaterClient.closeHotWaterValve(ctx, session: session)
        } catch {
            AppLog.shared.logError(module: "热水", action: "关阀",
                                   error: error)
            throw error
        }
        finishHotWater(notice: "关阀成功，您的用水信息请稍后在消费明细中查询")
    }

    /// 保存热水限额后刷新余额/限额展示。
    func saveHotWaterLimit(_ limit: HotWaterLimit) async throws {
        guard !isHotWaterBusy else { return }
        isHotWaterBusy = true
        defer { isHotWaterBusy = false }
        do {
            let ctx = try await ensureWaterContext()
            try await hotWaterClient.saveHotWaterLimit(ctx, limit: limit)
            hotWaterInfo = try await hotWaterClient.hotWaterInfo(ctx)
            AppLog.shared.log(
                module: "热水", action: "保存限额",
                result: "成功 \(limit.maxFareFen)分/\(limit.maxTimeMinutes)分钟")
        } catch {
            AppLog.shared.logError(module: "热水", action: "保存限额",
                                   error: error)
            throw error
        }
    }

    /// 刷新全部数据；并发调用共享同一任务（不互相取消），
    /// session 失效时先 token 静默重登再重试一次。
    func refresh() async {
        if let refreshTask {
            await refreshTask.value
            return
        }
        let task = Task { await self.performRefresh() }
        refreshTask = task
        await task.value
        refreshTask = nil
    }

    private func performRefresh() async {
        guard var acc = account, isLoggedIn, !isRefreshing else { return }
        isRefreshing = true
        defer { isRefreshing = false }
        do {
            try await loadAll(account: acc)
            AppLog.shared.log(module: "完美校园", action: "刷新全部数据",
                              result: "成功")
        } catch let error where error.isCancellationSignal {
            // 取消是内部信号：不显示横幅、不触发重登。
            return
        } catch {
            AppLog.shared.logError(module: "完美校园",
                                   action: "刷新全部数据（将尝试静默重登）",
                                   error: error)
            // 静默重登后重试
            let client = WanxiaoClient()
            var reloginExpired = false
            var relogged = false
            do {
                relogged = try await client.relogin(account: &acc)
            } catch let reloginError as WanxiaoError
                where reloginError.isAuthExpired {
                reloginExpired = true
            } catch {
                // 其他重登失败保留原错误展示。
            }
            if relogged {
                account = acc
                KeychainStore.save(acc)
                do {
                    try await loadAll(account: acc)
                    errorMessage = nil
                    AppLog.shared.log(module: "完美校园",
                                      action: "静默重登后刷新",
                                      result: "成功")
                    return
                } catch let retryError where retryError.isCancellationSignal {
                    return
                } catch {
                    AppLog.shared.logError(module: "完美校园",
                                           action: "静默重登后刷新",
                                           error: retryError)
                    if let wanxiao = error as? WanxiaoError,
                       wanxiao.isAuthExpired {
                        markSessionExpired()
                    } else {
                        errorMessage = error.userFacingMessage
                    }
                    return
                }
            }
            // 重登过程被取消时也不把原错误弹成横幅。
            if Task.isCancelled { return }
            // 静默重登救不回来的登录失效：落到未登录状态等重新登录，
            // 不再顶着「已登录」显示热水卡和失效横幅。
            if reloginExpired
                || (error as? WanxiaoError)?.isAuthExpired == true {
                markSessionExpired()
            } else {
                errorMessage = error.userFacingMessage
            }
        }
    }

    private func loadAll(account acc: Account) async throws {
        let client = WanxiaoClient(session: acc.session, key: acc.key)
        let (bal, outid): (balance: CardBalance, outid: String)
        do {
            (bal, outid) = try await client.queryBalance(account: acc)
        } catch {
            AppLog.shared.logError(module: "完美校园",
                                   action: "查询校园卡余额", error: error)
            throw error
        }
        AppLog.shared.log(module: "完美校园", action: "查询校园卡余额",
                          result: "成功")
        balance = bal
        if !outid.isEmpty, var updated = account {
            updated.outid = outid
            account = updated
            KeychainStore.save(updated)
        }
        // 水电与饮用水任一失败不拖垮整页，错误单独提示。
        var firstError: Error?
        do {
            elec = try await client.fetchElec(account: acc)
            AppLog.shared.log(
                module: "水电", action: "加载水电",
                result: "成功 电表=\(elec?.electricity == nil ? "无" : "有") 水表=\(elec?.roomWaterMeter == nil ? "无" : "有")")
        } catch let error where error.isCancellationSignal { /* 取消不提示 */ }
        catch {
            AppLog.shared.logError(module: "水电", action: "加载水电",
                                   error: error)
            firstError = error
        }
        do {
            drinkingWater = try await client.fetchDrinkingWater(account: acc)
            AppLog.shared.log(
                module: "饮用水", action: "加载饮用水",
                result: "成功 今日=\(drinkingWater?.todayCount ?? 0)次 本月=\(drinkingWater?.monthCount ?? 0)次")
        } catch let error where error.isCancellationSignal { /* 取消不提示 */ }
        catch {
            AppLog.shared.logError(module: "饮用水", action: "加载饮用水",
                                   error: error)
            if firstError == nil { firstError = error }
        }
        lastUpdated = Date()
        if let firstError { throw firstError }
        errorMessage = nil
    }

    // MARK: - 校园卡充值（第三方渠道）

    /// 充值字段（haveThirdPay/caskDesk/type）缺失时静默重登补取并落盘；
    /// 字段齐全直接返回当前账号。未登录/重登失败抛中文错误。
    private func ensureRechargeAccount() async throws -> Account {
        guard var acc = account, isLoggedIn else {
            throw WanxiaoError.server(code: "", message: "请先登录完美校园")
        }
        if rechargeFieldsAttempted
            || (acc.haveThirdPay != nil && acc.caskDesk != nil
                && acc.rechargeIdType != nil) {
            return acc
        }
        AppLog.shared.log(module: "充值", action: "补取充值字段",
                          result: "字段缺失，静默重登补取")
        let client = WanxiaoClient()
        do {
            guard try await client.relogin(account: &acc) else {
                throw WanxiaoError.server(
                    code: "", message: "登录状态已失效，请重新登录后再充值")
            }
        } catch let error as WanxiaoError where error.isAuthExpired {
            markSessionExpired()
            throw error
        }
        rechargeFieldsAttempted = true
        account = acc
        KeychainStore.save(acc)
        return acc
    }

    /// 会话失效时静默重登后重试一次（查渠道可安全重试；下单只在
    /// 服务端明确报登录失效——订单未创建——时才重试，网络错误不重试，
    /// 防重复下单）。
    private func withRechargeRetry<T>(
        _ operation: (Account) async throws -> T
    ) async throws -> T {
        let acc = try await ensureRechargeAccount()
        do {
            return try await operation(acc)
        } catch let error as WanxiaoError where error.isAuthExpired {
            AppLog.shared.log(module: "充值", action: "会话失效",
                              result: "静默重登后重试一次")
            guard var fresh = account else { throw error }
            let client = WanxiaoClient()
            do {
                guard try await client.relogin(account: &fresh) else {
                    markSessionExpired()
                    throw error
                }
            } catch let reloginError as WanxiaoError
                where reloginError.isAuthExpired {
                markSessionExpired()
                throw reloginError
            }
            account = fresh
            KeychainStore.save(fresh)
            return try await operation(fresh)
        }
    }

    func loadRechargeGateways() async throws -> [RechargeGateway] {
        try await logged(
            module: "充值", action: "查询充值渠道",
            success: { gateways in
                "成功 \(gateways.count)个："
                    + gateways.map(\.name).joined(separator: "、")
            }
        ) {
            try await withRechargeRetry { acc in
                try await WanxiaoClient(session: acc.session, key: acc.key)
                    .fetchRechargeGateways(account: acc)
            }
        }
    }

    func createRechargeOrder(gateway: RechargeGateway,
                             amountText: String) async throws -> RechargeOrder {
        try await logged(
            module: "充值", action: "创建充值订单",
            success: { order in
                let target: String
                switch order.target {
                case .url: target = "收银台链接"
                case .html: target = "收银台表单"
                }
                return "成功 渠道=\(gateway.name) 金额=\(amountText)元 付款方式=\(target)"
            }
        ) {
            try await withRechargeRetry { acc in
                try await WanxiaoClient(session: acc.session, key: acc.key)
                    .createRechargeOrder(account: acc, gateway: gateway,
                                         amountText: amountText)
            }
        }
    }

    /// 只刷新校园卡余额（不刷水电/饮用水），成功返回最新余额。
    func refreshCardBalance() async -> CardBalance? {
        guard isLoggedIn else { return nil }
        // 会话失效时静默重登重试一次（与查渠道/下单一致），
        // 否则充值前查不到余额会被误判为不能充值、到账也核对不了。
        let bal: CardBalance
        let outid: String
        do {
            (bal, outid) = try await withRechargeRetry { acc in
                try await WanxiaoClient(session: acc.session, key: acc.key)
                    .queryBalance(account: acc)
            }
        } catch {
            AppLog.shared.logError(module: "充值",
                                   action: "刷新校园卡余额", error: error)
            return nil
        }
        AppLog.shared.log(
            module: "充值", action: "刷新校园卡余额",
            result: "成功 余额=¥\(String(format: "%.2f", bal.total))")
        balance = bal
        if !outid.isEmpty, var updated = account {
            updated.outid = outid
            account = updated
            KeychainStore.save(updated)
        }
        return bal
    }

    /// 付款后核对到账：立即查一次，未到账再隔几秒重试，
    /// 余额涨幅达到充值金额算到账。
    /// 返回 (是否到账, 最新余额)；查询失败返回 (false, 当前已知余额)。
    func checkRechargeArrival(balanceBefore: Double,
                              amount: Double) async -> (arrived: Bool,
                                                         balance: CardBalance?) {
        AppLog.shared.log(
            module: "充值", action: "核对到账",
            result: "开始 充值前余额=¥\(String(format: "%.2f", balanceBefore)) 金额=¥\(String(format: "%.2f", amount))")
        for delay in [0, 2, 4] as [UInt64] {
            if delay > 0 {
                try? await Task.sleep(nanoseconds: delay * 1_000_000_000)
            }
            guard let bal = await refreshCardBalance() else { continue }
            if bal.total >= balanceBefore + amount - 0.01 {
                AppLog.shared.log(module: "充值", action: "核对到账",
                                  result: "已到账")
                return (true, bal)
            }
        }
        AppLog.shared.log(module: "充值", action: "核对到账",
                          result: "暂未查到到账")
        return (false, balance)
    }

    // MARK: - 请假平台

    /// 账号页增删请假账号后同步标记；无账号时清空请假数据。
    func syncLeaveCredentialFlag() {
        hasLeaveCredential = KeychainStore.loadLeaveCredential() != nil
        if !hasLeaveCredential {
            leaveStudent = nil
            leaveRecords = []
            eliminateRecords = []
            leaveError = nil
        }
    }

    /// 待销假的记录（examinationstate 为 null）。
    var waitingEliminateRecords: [EliminateRecord] {
        eliminateRecords.filter { $0.isWaiting }
    }

    func eliminateRecord(forLeaveId id: String) -> EliminateRecord? {
        eliminateRecords.first { $0.id == id }
    }

    /// 并发调用共享同一刷新任务，避免互相取消报 cancelled。
    func refreshLeave() async {
        if let leaveRefreshTask {
            await leaveRefreshTask.value
            return
        }
        let task = Task { await self.performRefreshLeave() }
        leaveRefreshTask = task
        await task.value
        leaveRefreshTask = nil
    }

    private func performRefreshLeave() async {
        syncLeaveCredentialFlag()
        guard let credential = KeychainStore.loadLeaveCredential(),
              !isLoadingLeave else { return }
        isLoadingLeave = true
        defer { isLoadingLeave = false }
        do {
            let student = try await leaveClient.studentInfo(credential: credential)
            leaveStudent = student
            leaveRecords = try await leaveClient.list(
                credential: credential, xqId: student.xqId)
            leaveError = nil
            // 销假列表失败不拖垮请假页（保留旧数据，不弹横幅），
            // 但失败要进日志，否则排查时无从知道销假列表没刷出来。
            do {
                eliminateRecords = try await leaveClient.eliminateList(
                    credential: credential, xqId: student.xqId)
            } catch let error where error.isCancellationSignal {
                // 取消不记失败。
            } catch {
                AppLog.shared.logError(module: "请假", action: "加载销假列表",
                                       error: error)
            }
            AppLog.shared.log(
                module: "请假", action: "刷新请假列表",
                result: "成功 请假=\(leaveRecords.count)条 销假=\(eliminateRecords.count)条")
            // 状态变化通知 + Live Activity 同步。
            await LeaveNotifier.process(records: leaveRecords)
        } catch let error where error.isCancellationSignal {
            return
        } catch {
            AppLog.shared.logError(module: "请假", action: "刷新请假列表",
                                   error: error)
            leaveError = error.userFacingMessage
        }
    }

    func leaveDetail(id: String) async throws -> LeaveDetail {
        guard let credential = KeychainStore.loadLeaveCredential() else {
            throw LeaveError.noCredential
        }
        return try await logged(module: "请假", action: "查看请假详情") {
            try await leaveClient.detail(credential: credential, id: id)
        }
    }

    func submitLeave(_ submission: LeaveSubmission) async throws {
        guard let credential = KeychainStore.loadLeaveCredential() else {
            throw LeaveError.noCredential
        }
        // 只记类型/是否出校，绝不记手机号、家长电话与请假事由。
        try await logged(
            module: "请假", action: "提交请假",
            success: { _ in
                "成功 类型=\(submission.type == 1 ? "事假" : "病假") 出校=\(submission.gateType == 1 ? "是" : "否")"
            }
        ) {
            try await leaveClient.submit(credential: credential, submission)
        }
        await refreshLeave()
        // 提交成功：请求通知权限（开着提醒时）、启动灵动岛、排后台刷新。
        if LeaveNotifier.reminderEnabled {
            LeaveNotifier.requestAuthorization()
            LeaveNotifier.scheduleBackgroundRefresh()
        }
        // 刚提交的是最新一条审批中记录（列表按提交时间倒序取第一条 pending）。
        if let latest = leaveRecords.first(where: { $0.isPending }) {
            LeaveNotifier.startLiveActivity(for: latest)
        }
    }

    func revokeLeave(id: String) async throws {
        guard let credential = KeychainStore.loadLeaveCredential() else {
            throw LeaveError.noCredential
        }
        try await logged(module: "请假", action: "撤销请假") {
            try await leaveClient.revoke(credential: credential, id: id)
        }
        await refreshLeave()
    }

    // MARK: - 销假

    func eliminateDetail(id: String, waiting: Bool) async throws -> EliminateDetail {
        guard let credential = KeychainStore.loadLeaveCredential() else {
            throw LeaveError.noCredential
        }
        return try await logged(module: "请假", action: "查看销假详情") {
            if waiting {
                return try await leaveClient.eliminateWaitingDetail(
                    credential: credential, id: id)
            }
            return try await leaveClient.eliminateDetail(
                credential: credential, id: id)
        }
    }

    func submitEliminate(qjid: String) async throws {
        guard let credential = KeychainStore.loadLeaveCredential() else {
            throw LeaveError.noCredential
        }
        try await logged(module: "请假", action: "提交销假") {
            try await leaveClient.submitEliminate(
                credential: credential, qjid: qjid)
        }
        await refreshLeave()
    }

    func revokeEliminate(xjid: String) async throws {
        guard let credential = KeychainStore.loadLeaveCredential() else {
            throw LeaveError.noCredential
        }
        try await logged(module: "请假", action: "撤销销假") {
            try await leaveClient.revokeEliminate(
                credential: credential, xjid: xjid)
        }
        await refreshLeave()
    }

    func resubmitEliminate(xjid: String, qjid: String) async throws {
        guard let credential = KeychainStore.loadLeaveCredential() else {
            throw LeaveError.noCredential
        }
        try await logged(module: "请假", action: "再次提交销假") {
            try await leaveClient.resubmitEliminate(
                credential: credential, xjid: xjid, qjid: qjid)
        }
        await refreshLeave()
    }
}
