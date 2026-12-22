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
    /// 已发起充值跳转、等从官方完美校园返回后刷新余额（一次性）。
    private var awaitingRechargeReturn = false
    private var rechargeNoticeTask: Task<Void, Never>?
    /// 充值跳转返回后的低调提示（最新余额），几秒后自动消失。
    @Published var rechargeNotice: String?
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
        awaitingRechargeReturn = false
        rechargeNoticeTask?.cancel()
        rechargeNotice = nil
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
        awaitingRechargeReturn = false
        rechargeNoticeTask?.cancel()
        rechargeNotice = nil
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
                                       error: error)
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
                                           error: error)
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

    // MARK: - 校园卡充值（跳转官方完美校园）

    /// 登录响应没给充值入口时用的默认地址（官方充值页）。
    static let defaultRechargeURLString =
        "wanxiao://17wanxiao.com?page=chargeMoney"

    /// 充值跳转地址：优先登录返回的入口，只认官方 App 的 scheme；
    /// 缺失或不可用时用默认地址兜底并记全量日志（不记完整地址，
    /// 防里面夹带参数）。
    func officialRechargeURL() -> URL {
        if let raw = account?.rechargeSeatURL,
           let url = URL(string: raw),
           url.scheme?.lowercased() == "wanxiao" {
            return url
        }
        AppLog.shared.log(
            module: "充值", action: "跳转地址兜底",
            result: account?.rechargeSeatURL == nil
                ? "登录未返回充值入口，使用默认地址"
                : "登录返回的充值入口不可用，使用默认地址")
        // 默认地址是写死的合法 URL。
        return URL(string: Self.defaultRechargeURLString)!
    }

    /// 开始打开官方完美校园充值页（打开前调用，防回前台时标记
    /// 还没落上）：记日志，并等回前台刷新余额；打开失败由
    /// markRechargeJumpFailed 清掉标记。
    func markRechargeJumpStarted() {
        awaitingRechargeReturn = true
        let enabled = account?.rechargeSeatEnabled
        AppLog.shared.log(
            module: "充值", action: "跳转完美校园充值",
            result: "打开官方充值页 入口启用="
                + (enabled == nil ? "未知" : (enabled! ? "是" : "否")))
    }

    /// 没能打开官方 App（未安装等）：只记日志，提示由入口按钮弹窗。
    func markRechargeJumpFailed() {
        awaitingRechargeReturn = false
        AppLog.shared.log(
            module: "充值", action: "跳转完美校园充值",
            result: "失败 没能打开官方应用（可能未安装）")
    }

    /// 回到前台时调用：此前发起过充值跳转才刷新校园卡余额，
    /// 并低调提示最新余额；没发起过则什么都不做。
    func handleForegroundAfterRechargeJump() async {
        guard awaitingRechargeReturn else { return }
        awaitingRechargeReturn = false
        AppLog.shared.log(
            module: "充值", action: "从官方充值页返回",
            result: "开始刷新校园卡余额")
        if let balance = await refreshCardBalance() {
            showRechargeNotice(
                "校园卡余额 ¥\(String(format: "%.2f", balance.total))")
        } else if isLoggedIn {
            // 失效时 markSessionExpired 已给提示，这里不重复打扰。
            showRechargeNotice("暂时没刷新到最新余额，下拉可重试")
        }
    }

    private func showRechargeNotice(_ text: String) {
        rechargeNotice = text
        rechargeNoticeTask?.cancel()
        rechargeNoticeTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: 3_500_000_000)
            guard !Task.isCancelled else { return }
            self?.rechargeNotice = nil
        }
    }

    /// 只刷新校园卡余额（不刷水电/饮用水），成功返回最新余额；
    /// 会话失效时静默重登重试一次，救不回来落到未登录状态。
    func refreshCardBalance() async -> CardBalance? {
        guard var acc = account, isLoggedIn else { return nil }
        do {
            return try await queryAndStoreBalance(acc)
        } catch let error as WanxiaoError where error.isAuthExpired {
            AppLog.shared.log(module: "充值", action: "刷新校园卡余额",
                              result: "会话失效，静默重登后重试一次")
            do {
                guard try await WanxiaoClient().relogin(account: &acc)
                else {
                    markSessionExpired()
                    return nil
                }
            } catch let reloginError as WanxiaoError
                where reloginError.isAuthExpired {
                markSessionExpired()
                return nil
            } catch {
                AppLog.shared.logError(module: "充值",
                                       action: "刷新校园卡余额",
                                       error: error)
                return nil
            }
            account = acc
            KeychainStore.save(acc)
            do {
                return try await queryAndStoreBalance(acc)
            } catch {
                AppLog.shared.logError(module: "充值",
                                       action: "刷新校园卡余额",
                                       error: error)
                if let wanxiao = error as? WanxiaoError,
                   wanxiao.isAuthExpired {
                    markSessionExpired()
                }
                return nil
            }
        } catch {
            AppLog.shared.logError(module: "充值",
                                   action: "刷新校园卡余额", error: error)
            return nil
        }
    }

    private func queryAndStoreBalance(_ acc: Account) async throws
        -> CardBalance {
        let (bal, outid) = try await WanxiaoClient(
            session: acc.session, key: acc.key)
            .queryBalance(account: acc)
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
