import Combine
import CoreBluetooth
import Foundation

/// 蓝牙洗浴的连接依赖：账号 + 完美校园客户端 + 智慧用水 H5 票据，
/// 由 AppState 注入（复用热水同一条 entrance/JSESSIONID 通道）。
struct BathDependencies {
    var account: Account
    var client: WanxiaoClient
    var ctx: WanxiaoClient.WaterH5Context
}

/// 洗浴卡居中弹窗：普通提示，或余额低于限额时的继续确认。
struct BathAlert: Identifiable {
    enum Kind { case info, lowBalanceConfirm }
    let id = UUID()
    var kind: Kind
    var title: String
    var message: String
}

/// 蓝牙洗浴状态机：扫描/连接 BLE 水控终端，云端出帧/解帧（见
/// BluetoothBathClient），本类负责 BLE 读写、长帧分包、通知组包，
/// 以及空闲保活、使用中轮询、异常自动结束、超时断开。
///
/// 标识来源（接口文档只给了参数名，这里定死并在交付说明里注明）：
/// - customer_code：entrance 跳转 query 的 customerCode，
///   没有时用账号的学校 customId；
/// - customerid：entrance query 的 customerid（与学校 id 不同时才认），
///   否则用 outid（学号，智慧用水所有业务命令都以它标识用户）；
/// - 终端 status 里的 customerid（16 进制）与上面 customerid、outid、
///   账号 userid 任一数值相等即判定为自己使用中。
@MainActor
final class BluetoothBathManager: NSObject, ObservableObject {
    enum Phase: Equatable {
        case idle            // 未连接：已绑定列表 + 输码绑定
        case connecting      // 扫描/连接/认证/查离线记录/绑定中
        case connectedIdle   // 已连接且空闲，4 秒保活，等开始使用
        case starting        // 下单/余额校验/开阀中
        case using           // 使用中，717ms 轮询状态
        case ending          // 关阀/上传记录中
        case finished        // 本次结束，展示消费汇总
    }

    @Published private(set) var phase: Phase = .idle
    @Published private(set) var statusText = ""
    @Published private(set) var devices: [BathDevice] = []
    @Published private(set) var isLoading = false
    @Published private(set) var loadError: String?
    @Published var errorMessage: String?
    @Published var notice: String?
    @Published var alert: BathAlert?
    /// 当前生效限额（本地保存优先，否则平台默认）；nil = 还没加载。
    @Published private(set) var limit: BathLimit?
    @Published private(set) var platformLimit: BathLimit?
    @Published private(set) var isLocalLimit = false
    /// 蓝牙状态；nil = 还没创建过 CBCentralManager（不提前弹权限）。
    @Published private(set) var bluetoothState: CBManagerState?
    @Published private(set) var connectedDeviceName = ""
    @Published private(set) var amountFen = 0
    /// 计费起点（终端 consumptionTime 还原）；nil 时用 sessionStartedAt 计时。
    @Published private(set) var consumptionStart: Date?
    @Published private(set) var sessionStartedAt: Date?
    @Published private(set) var isContinue = false
    @Published private(set) var finishedAmountFen = 0
    @Published private(set) var finishedDurationSeconds = 0

    var dependenciesProvider: ((_ force: Bool) async throws -> BathDependencies)?

    var isBusy: Bool {
        phase == .connecting || phase == .starting || phase == .ending
    }

    // 会话参数（连接成功后填充，断开即清）
    private var deps: BathDependencies?
    private var customerCode = ""
    private var customerid = ""
    private var selfIdCandidates: [Int64] = []
    private var r1 = ""
    private var r2 = ""
    private var poscode = ""
    private var authenticationRandom = ""
    private var withhold = false
    private var pendingOrderData: String?
    private var lastNotificationAt = Date.distantPast

    // BLE 对象与等待器
    private var central: CBCentralManager?
    private var peripheral: CBPeripheral?
    private var writeCharacteristic: CBCharacteristic?
    private var notifyCharacteristic: CBCharacteristic?
    private var targetNames: Set<String> = []
    private var intentionalDisconnect = false
    private var expectingFrames = false
    private var queuedFrames: [Data] = []
    private var rxBuffer = Data()
    private var scanWaiter: WaiterBox<CBPeripheral>?
    private var connectWaiter: WaiterBox<Void>?
    private var discoverWaiter: WaiterBox<Void>?
    private var notifyWaiter: WaiterBox<Void>?
    private var writeWaiter: WaiterBox<Void>?
    private var frameWaiter: WaiterBox<Data>?

    // 后台循环与代次（断开/取消时递增，旧异步流程自动失效）
    private var keepAliveTask: Task<Void, Never>?
    private var pollTask: Task<Void, Never>?
    private var watchdogTask: Task<Void, Never>?
    private var generation = 0

    private static let serviceUUID = CBUUID(string: "FF12")
    private static let writeUUID = CBUUID(string: "FF01")
    private static let notifyUUID = CBUUID(string: "FF02")

    /// 设备 GATT 里可能是短 UUID（FF12）也可能是完整 128 位形式，两种都认。
    private static func uuidMatches(_ uuid: CBUUID, _ short: String) -> Bool {
        let value = uuid.uuidString.uppercased()
        return value == short
            || value == "0000\(short)-0000-1000-8000-00805F9B34FB"
    }

    // MARK: - 加载（默认限额 + 已绑定列表）

    func load() async {
        guard !isLoading, phase == .idle || phase == .finished else { return }
        isLoading = true
        defer { isLoading = false }
        do {
            try await performLoad(force: false)
            loadError = nil
        } catch let error where error.isCancellationSignal {
            return
        } catch {
            // 票据可能过期：重新 entrance 再试一次（与热水加载一致）。
            do {
                try await performLoad(force: true)
                loadError = nil
            } catch let retryError where retryError.isCancellationSignal {
                return
            } catch {
                loadError = error.userFacingMessage
            }
        }
    }

    private func performLoad(force: Bool) async throws {
        let deps = try await fetchDependencies(force: force)
        self.deps = deps
        resolveIds(deps)
        // 平台默认限额拿不到时用文档实测默认值兜底，不拖垮设备列表。
        if let result = try? await deps.client.bathDefaultLimit(deps.ctx) {
            platformLimit = result.limit
            withhold = result.withhold
        } else if platformLimit == nil {
            platformLimit = BathLimit(maxFareFen: 1000, maxTimeMinutes: 60)
        }
        applyEffectiveLimit()
        devices = try await deps.client.bathBoundDevices(
            deps.ctx, customerid: customerid)
    }

    private func fetchDependencies(force: Bool) async throws -> BathDependencies {
        guard let dependenciesProvider else {
            throw BathError.message("请先登录完美校园")
        }
        return try await dependenciesProvider(force)
    }

    private func resolveIds(_ deps: BathDependencies) {
        customerCode = deps.ctx.customerCode.isEmpty
            ? String(deps.account.customerid) : deps.ctx.customerCode
        let entranceId = deps.ctx.customerId
        customerid = (!entranceId.isEmpty
                      && entranceId != String(deps.account.customerid))
            ? entranceId : deps.ctx.outid
        selfIdCandidates = [customerid, deps.ctx.outid,
                            String(deps.account.userid)]
            .compactMap { Int64($0) }
    }

    // MARK: - 本地限额（金额分/时长分钟，只存本机）

    private var localLimitKey: String {
        // 与 H5 的 localStorage 键同名：ble-max-limit<customerCode><customerid>
        "ble-max-limit\(customerCode)\(customerid)"
    }

    private func applyEffectiveLimit() {
        if let data = UserDefaults.standard.data(forKey: localLimitKey),
           let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any] {
            let local = BathLimit(
                maxFareFen: Int(WanxiaoClient.asDouble(obj["max_fare_limit"])),
                maxTimeMinutes: Int(WanxiaoClient.asDouble(obj["max_time_limit"])))
            if local.isSet {
                limit = local
                isLocalLimit = true
                return
            }
        }
        limit = platformLimit
        isLocalLimit = false
    }

    func saveLimit(_ newLimit: BathLimit) {
        guard newLimit.isSet, !customerCode.isEmpty else { return }
        let obj: [String: Any] = [
            "max_fare_limit": newLimit.maxFareFen,
            "max_time_limit": newLimit.maxTimeMinutes,
        ]
        if let data = try? JSONSerialization.data(withJSONObject: obj) {
            UserDefaults.standard.set(data, forKey: localLimitKey)
        }
        limit = newLimit
        isLocalLimit = true
        notice = "蓝牙限额已保存到本机"
    }

    func resetLimitToPlatform() {
        UserDefaults.standard.removeObject(forKey: localLimitKey)
        limit = platformLimit
        isLocalLimit = false
        notice = "已恢复平台默认限额"
    }

    // MARK: - 连接已绑定设备 / 输码绑定新设备

    func connect(device: BathDevice) async {
        await connect(termcode: device.termName, bind: false)
    }

    func bind(termcode: String) async {
        await connect(termcode: termcode, bind: true)
    }

    private func connect(termcode: String, bind: Bool) async {
        guard phase == .idle || phase == .finished else { return }
        generation += 1
        let gen = generation
        errorMessage = nil
        notice = nil
        alert = nil
        phase = .connecting
        statusText = "正在准备…"
        connectedDeviceName = "终端码 \(termcode)"
        do {
            let deps = try await fetchDependencies(force: false)
            try check(gen)
            self.deps = deps
            resolveIds(deps)
            if limit == nil {
                if let result = try? await deps.client.bathDefaultLimit(deps.ctx) {
                    platformLimit = result.limit
                    withhold = result.withhold
                } else if platformLimit == nil {
                    platformLimit = BathLimit(maxFareFen: 1000, maxTimeMinutes: 60)
                }
                applyEffectiveLimit()
            }
            try await ensureBluetoothReady(gen: gen)
            statusText = "正在搜索设备…"
            let found = try await scan(termcode: termcode, gen: gen)
            try check(gen)
            statusText = "正在连接设备…"
            try await openConnection(found, gen: gen)
            try check(gen)
            statusText = "正在认证…"
            let auth = try await authenticate(deps: deps, gen: gen)
            statusText = "正在检查离线记录…"
            try await uploadOfflineRecordIfNeeded(deps: deps, gen: gen)
            if bind {
                statusText = "正在绑定设备…"
                let code = try await deps.client.bathEditDevice(
                    deps.ctx, optype: 0,
                    poscode: WanxiaoClient.intFromHex(poscode),
                    customerid: customerid, memo: "", id: "0")
                try check(gen)
                notice = code == 200 ? "该设备已存在，可直接使用" : "绑定成功"
                if let list = try? await deps.client.bathBoundDevices(
                    deps.ctx, customerid: customerid) {
                    devices = list
                }
            }
            // 终端状态：空闲进控制页；自己使用中继续；他人使用中提示并断开。
            if auth.status == 1, !isSelf(auth.terminalCustomerId) {
                cleanup()
                phase = .idle
                alert = BathAlert(
                    kind: .info, title: "提示",
                    message: "水控器当前正在使用中，请稍后再试")
                return
            }
            amountFen = 0
            consumptionStart = nil
            sessionStartedAt = Date()
            lastNotificationAt = Date()
            if auth.status == 1 {
                isContinue = true
                phase = .using
                statusText = ""
                notice = "已恢复上次用水"
                startPolling(gen: gen)
                startWatchdog(gen: gen)
            } else {
                isContinue = false
                phase = .connectedIdle
                statusText = ""
                startKeepAlive(gen: gen)
            }
        } catch let error where error.isCancellationSignal {
            // 用户取消/退出清理：cleanup 已由取消方完成，不展示。
            if gen == generation, phase == .connecting {
                cleanup()
                phase = .idle
            }
        } catch {
            guard gen == generation else { return }
            cleanup()
            phase = .idle
            errorMessage = error.userFacingMessage
        }
    }

    /// GetKey 密钥交换：写认证帧，等 type=1 应答，保存 R2/poscode 等。
    private func authenticate(deps: BathDependencies, gen: Int)
        async throws -> (status: Int, terminalCustomerId: String) {
        let key = try await deps.client.bathGetKey(
            customerCode: customerCode, customerid: customerid)
        try check(gen)
        r1 = key.r1
        r2 = ""
        let res = try await exchange(
            frameHex: key.frame, expectedType: 1, gen: gen, timeout: 10)
        guard Self.intField(res, "resultcode") == 0 else {
            throw BathError.message("权限认证未通过，请稍后重试")
        }
        r2 = WanxiaoClient.asString(res["R2"])
        authenticationRandom = WanxiaoClient.asString(res["authenticationRandom"])
        poscode = WanxiaoClient.asString(res["poscode"])
        guard !r2.isEmpty, !poscode.isEmpty else {
            throw BathError.message("设备认证失败，请靠近设备后重试")
        }
        return (Self.intField(res, "status"),
                WanxiaoClient.asString(res["customerid"]))
    }

    /// GetLog 查离线记录：有记录先上传平台，再回执终端（type=6）。
    private func uploadOfflineRecordIfNeeded(deps: BathDependencies,
                                             gen: Int) async throws {
        let frame = try await deps.client.blueFrame(method: "GetLog", extra: [
            "poscode": poscode, "R1": r1, "R2": r2,
        ])
        try check(gen)
        let res = try await exchange(
            frameHex: frame, expectedType: 2, gen: gen, timeout: 10)
        guard Self.intField(res, "resultcode") == 1 else { return }
        let record = Self.recordString(res["record"])
        guard !record.isEmpty else { return }
        try await deps.client.bathWaterPayCommit(deps.ctx, record: record)
        try check(gen)
        try await sendRecordUploadResult(deps: deps, gen: gen)
    }

    private func sendRecordUploadResult(deps: BathDependencies,
                                        gen: Int) async throws {
        let frame = try await deps.client.blueFrame(
            method: "recordUploadResult", extra: [
                "poscode": poscode, "uploadResult": 0, "R1": r1, "R2": r2,
            ])
        try check(gen)
        _ = try await exchange(
            frameHex: frame, expectedType: 6, gen: gen, timeout: 10)
    }

    private func isSelf(_ terminalCustomerId: String) -> Bool {
        let raw = terminalCustomerId.trimmingCharacters(in: .whitespaces)
        if let hexValue = Int64(raw, radix: 16),
           selfIdCandidates.contains(hexValue) {
            return true
        }
        if let decimalValue = Int64(raw),
           selfIdCandidates.contains(decimalValue) {
            return true
        }
        return false
    }

    // MARK: - 开始使用（下单 → 余额校验 → 开阀）

    func start() async {
        guard phase == .connectedIdle, let deps, let limit else { return }
        let gen = generation
        errorMessage = nil
        notice = nil
        phase = .starting
        statusText = "正在下单…"
        stopKeepAlive()
        do {
            let order = try await deps.client.bathWaterPayRequest(
                deps.ctx, customerid: customerid, poscodeHex: poscode,
                authenticationRandomHex: authenticationRandom)
            try check(gen)
            // 余额校验（预留代扣用户跳过）：0 提示充值，低于限额确认继续。
            if !withhold, order.balanceFen <= 0 {
                phase = .connectedIdle
                statusText = ""
                startKeepAlive(gen: gen)
                alert = BathAlert(
                    kind: .info, title: "提示",
                    message: "您当前卡余额 \(Self.yuanText(order.balanceFen)) 元，请充值后使用")
                return
            }
            if !withhold, order.balanceFen < limit.maxFareFen {
                pendingOrderData = order.orderData
                statusText = "等待确认…"
                alert = BathAlert(
                    kind: .lowBalanceConfirm, title: "提示",
                    message: "余额低于单次最大消费限额，是否继续使用？"
                        + "当前余额 \(Self.yuanText(order.balanceFen)) 元，"
                        + "单次限额 \(limit.fareYuanText)。")
                return
            }
            try await openValve(orderData: order.orderData, deps: deps, gen: gen)
        } catch let error where error.isCancellationSignal {
            return
        } catch {
            guard gen == generation, phase == .starting else { return }
            phase = .connectedIdle
            statusText = ""
            startKeepAlive(gen: gen)
            errorMessage = error.userFacingMessage
        }
    }

    /// 余额低于限额弹窗点了「继续使用」。
    func confirmLowBalance() async {
        guard phase == .starting, let deps,
              let orderData = pendingOrderData else { return }
        pendingOrderData = nil
        let gen = generation
        do {
            try await openValve(orderData: orderData, deps: deps, gen: gen)
        } catch let error where error.isCancellationSignal {
            return
        } catch {
            guard gen == generation, phase == .starting else { return }
            phase = .connectedIdle
            statusText = ""
            startKeepAlive(gen: gen)
            errorMessage = error.userFacingMessage
        }
    }

    /// 余额低于限额弹窗点了「取消」：订单不开阀，回到空闲保活。
    func cancelLowBalance() {
        guard phase == .starting else { return }
        pendingOrderData = nil
        phase = .connectedIdle
        statusText = ""
        startKeepAlive(gen: generation)
    }

    private func openValve(orderData: String, deps: BathDependencies,
                           gen: Int) async throws {
        guard let limit else {
            throw BathError.message("洗浴限额未加载，请返回重试")
        }
        statusText = "正在开阀…"
        let frame = try await deps.client.blueFrame(method: "GetOrderno", extra: [
            "poscode": poscode,
            "limitTime": WanxiaoClient.hex4(limit.maxTimeMinutes),
            "limitMoney": WanxiaoClient.hex4(limit.maxFareFen),
            "orderData": orderData,
            "R1": r1, "R2": r2,
        ])
        try check(gen)
        let res = try await exchange(
            frameHex: frame, expectedType: 3, gen: gen, timeout: 10)
        guard Self.intField(res, "resultcode") == 0 else {
            throw BathError.message("开阀失败，请稍后重试")
        }
        amountFen = 0
        consumptionStart = nil
        sessionStartedAt = Date()
        lastNotificationAt = Date()
        isContinue = false
        phase = .using
        statusText = ""
        notice = "开阀成功"
        startPolling(gen: gen)
        startWatchdog(gen: gen)
    }

    // MARK: - 使用中轮询 / 保活 / 超时看门狗

    private func startKeepAlive(gen: Int) {
        stopKeepAlive()
        keepAliveTask = Task { [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 4_000_000_000)
                guard let self, !Task.isCancelled,
                      gen == self.generation,
                      self.phase == .connectedIdle,
                      let deps = self.deps else { return }
                // 保活帧写失败不单独报错：真断开时断开回调会统一提示。
                if let frame = try? await deps.client.blueFrame(
                    method: "keepConnecting", extra: [
                        "poscode": self.poscode, "R1": self.r1, "R2": self.r2,
                    ]) {
                    try? await self.writeFrame(frame)
                }
            }
        }
    }

    private func stopKeepAlive() {
        keepAliveTask?.cancel()
        keepAliveTask = nil
    }

    private func startPolling(gen: Int) {
        pollTask?.cancel()
        pollTask = Task { [weak self] in
            while !Task.isCancelled {
                guard let self, gen == self.generation,
                      self.phase == .using else { return }
                await self.pollOnce(gen: gen)
                try? await Task.sleep(nanoseconds: 717_000_000)
            }
        }
    }

    private func pollOnce(gen: Int) async {
        guard let deps else { return }
        do {
            let frame = try await deps.client.blueFrame(
                method: "GetControlStatus", extra: [
                    "poscode": poscode, "R1": r1, "R2": r2,
                ])
            try check(gen)
            guard phase == .using else { return }
            let res = try await exchange(
                frameHex: frame, expectedType: 4, gen: gen, timeout: 5)
            guard gen == generation, phase == .using else { return }
            let controlStatus = Self.intField(res, "waterControlStatus")
            if controlStatus != 0 {
                // 异常：提示描述、上报平台、自动走结束流程。
                let desc = WanxiaoClient.asString(res["waterControlStatusDesc"])
                let message = desc.containsChineseCharacter
                    ? desc : "用水异常，已自动结束"
                try? await deps.client.bathUploadAlert(
                    deps.ctx, poscodeHex: poscode, customerid: customerid,
                    typeid: controlStatus,
                    opdt: WanxiaoClient.asString(res["opdt"]),
                    alertmsg: message)
                requestEnd(abnormalMessage: message)
                return
            }
            amountFen = Int(WanxiaoClient.asDouble(
                res["consumptionAmount"]).rounded())
            let startSeconds = WanxiaoClient.asDouble(res["consumptionTime"])
            if startSeconds > 0 {
                let seconds = startSeconds > 1e12
                    ? startSeconds / 1000 : startSeconds
                consumptionStart = Date(timeIntervalSince1970: seconds)
            }
        } catch let error where error.isCancellationSignal {
            return
        } catch let error as BathError {
            // 5 秒等不到终端应答：按超时断开（看门狗的同一判定）。
            if case .message(let text) = error, text == Self.timeoutMessage {
                handleTimeout(gen: gen)
            }
        } catch {
            // HTTP 偶发失败不中断用水，下一轮再查；
            // 若持续无通知，看门狗会在 5 秒后断开。
        }
    }

    private static let timeoutMessage = "蓝牙连接超时，已断开，请靠近设备后重试"

    private func startWatchdog(gen: Int) {
        watchdogTask?.cancel()
        watchdogTask = Task { [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 500_000_000)
                guard let self, !Task.isCancelled,
                      gen == self.generation,
                      self.phase == .using else { return }
                if Date().timeIntervalSince(self.lastNotificationAt) > 5 {
                    self.handleTimeout(gen: gen)
                    return
                }
            }
        }
    }

    private func handleTimeout(gen: Int) {
        guard gen == generation, phase == .using else { return }
        cleanup()
        phase = .idle
        errorMessage = Self.timeoutMessage
            + "；用水记录会在下次连接时自动上传"
    }

    // MARK: - 结束使用（关阀 → 上传记录 → 回执 → 断开）

    func requestEnd(abnormalMessage: String? = nil) {
        guard phase == .using else { return }
        phase = .ending
        statusText = "正在关阀，请稍后…"
        errorMessage = nil
        pollTask?.cancel()
        pollTask = nil
        watchdogTask?.cancel()
        watchdogTask = nil
        generation += 1
        let gen = generation
        Task { [weak self] in
            await self?.performEnd(gen: gen, abnormalMessage: abnormalMessage)
        }
    }

    private func performEnd(gen: Int, abnormalMessage: String?) async {
        guard let deps else {
            cleanup()
            phase = .idle
            return
        }
        let startedAt = consumptionStart ?? sessionStartedAt ?? Date()
        do {
            try await Task.sleep(nanoseconds: 600_000_000)
            try check(gen)
            let frame = try await deps.client.blueFrame(
                method: "EndConsumption", extra: [
                    "poscode": poscode, "R1": r1, "R2": r2,
                ])
            try check(gen)
            let res = try await exchange(
                frameHex: frame, expectedType: 5, gen: gen, timeout: 10)
            var finalAmountFen = amountFen
            if Self.intField(res, "resultcode") == 1 {
                let endAmount = Int(WanxiaoClient.asDouble(
                    res["amount"]).rounded())
                if endAmount > 0 { finalAmountFen = endAmount }
                let record = Self.recordString(res["record"])
                if !record.isEmpty {
                    // 上传失败按文档断开并提示服务器错误。
                    try await deps.client.bathWaterPayCommit(
                        deps.ctx, record: record)
                    try check(gen)
                    statusText = "正在确认消费记录…"
                    // 回执失败不推翻已上传的记录，照常断开收尾。
                    try? await sendRecordUploadResult(deps: deps, gen: gen)
                }
            }
            finishedAmountFen = finalAmountFen
            finishedDurationSeconds = max(
                0, Int(Date().timeIntervalSince(startedAt)))
            cleanup()
            phase = .finished
            statusText = ""
            notice = nil
            if let abnormalMessage {
                alert = BathAlert(
                    kind: .info, title: "提示",
                    message: abnormalMessage + "，已自动结束用水")
            }
        } catch let error where error.isCancellationSignal {
            return
        } catch {
            guard gen == generation else { return }
            cleanup()
            phase = .idle
            statusText = ""
            errorMessage = error.userFacingMessage
        }
    }

    /// 结束汇总点「知道了」后回到设备列表。
    func dismissFinished() {
        guard phase == .finished else { return }
        phase = .idle
        notice = nil
    }

    // MARK: - 断开 / 删除设备 / 退出清理

    /// 用户主动断开（空闲已连接或连接中取消）。使用中不提供此入口，
    /// 避免绕过结束流程丢记录。
    func disconnect() {
        guard phase == .connectedIdle || phase == .connecting
                || phase == .starting else { return }
        cleanup()
        phase = .idle
        statusText = ""
        notice = "已断开连接"
    }

    func deleteDevice(_ device: BathDevice) async {
        guard phase == .idle || phase == .finished else { return }
        errorMessage = nil
        do {
            let deps = try await fetchDependencies(force: false)
            resolveIds(deps)
            // 列表 POSCODE 是平台存的十进制值；解析不出时按 16 进制兜底。
            let poscodeValue = Int64(device.poscode)
                ?? WanxiaoClient.intFromHex(device.poscode)
            try await deps.client.bathEditDevice(
                deps.ctx, optype: 2, poscode: poscodeValue,
                customerid: customerid, memo: device.memo, id: device.id)
            devices.removeAll { $0.id == device.id && !$0.id.isEmpty }
            notice = "已删除设备"
            await load()
        } catch let error where error.isCancellationSignal {
            return
        } catch {
            errorMessage = error.userFacingMessage
        }
    }

    /// 登录失效/退出登录：断开蓝牙并清掉账号相关展示，本地限额保留。
    func resetForLogout() {
        cleanup()
        phase = .idle
        statusText = ""
        devices = []
        limit = nil
        platformLimit = nil
        isLocalLimit = false
        loadError = nil
        errorMessage = nil
        notice = nil
        alert = nil
        deps = nil
        customerCode = ""
        customerid = ""
    }

    /// 统一清理：停循环、唤醒等待器（取消信号）、断开外设、清会话密钥。
    /// 调用方负责随后设置 phase 与提示文案。
    private func cleanup() {
        generation += 1
        // 旧提示/弹窗一并清掉，调用方在 cleanup 后设置新的提示文案。
        errorMessage = nil
        notice = nil
        alert = nil
        stopKeepAlive()
        pollTask?.cancel()
        pollTask = nil
        watchdogTask?.cancel()
        watchdogTask = nil
        scanWaiter?.resume(throwing: BathError.cancelled)
        scanWaiter = nil
        connectWaiter?.resume(throwing: BathError.cancelled)
        connectWaiter = nil
        discoverWaiter?.resume(throwing: BathError.cancelled)
        discoverWaiter = nil
        notifyWaiter?.resume(throwing: BathError.cancelled)
        notifyWaiter = nil
        writeWaiter?.resume(throwing: BathError.cancelled)
        writeWaiter = nil
        frameWaiter?.resume(throwing: BathError.cancelled)
        frameWaiter = nil
        expectingFrames = false
        queuedFrames = []
        rxBuffer = Data()
        central?.stopScan()
        if let peripheral {
            intentionalDisconnect = true
            peripheral.delegate = nil
            central?.cancelPeripheralConnection(peripheral)
        }
        peripheral = nil
        writeCharacteristic = nil
        notifyCharacteristic = nil
        targetNames = []
        r1 = ""
        r2 = ""
        poscode = ""
        authenticationRandom = ""
        pendingOrderData = nil
        isContinue = false
    }

    private func check(_ gen: Int) throws {
        if Task.isCancelled || gen != generation {
            throw BathError.cancelled
        }
    }

    // MARK: - 字段解析小工具

    private static func intField(_ dict: [String: Any], _ key: String) -> Int {
        Int(WanxiaoClient.asDouble(dict[key]).rounded())
    }

    private static func yuanText(_ fen: Int) -> String {
        String(format: "%.2f", Double(fen) / 100)
    }

    /// record 可能是字符串，也可能是对象/数组（防御式转 JSON 字符串）。
    private static func recordString(_ value: Any?) -> String {
        if let text = value as? String { return text }
        if let value, JSONSerialization.isValidJSONObject(value),
           let data = try? JSONSerialization.data(withJSONObject: value) {
            return String(decoding: data, as: UTF8.self)
        }
        return ""
    }

    // MARK: - BLE 基础（状态/扫描/连接/发现/订阅）

    private func ensureCentral() -> CBCentralManager {
        if let central { return central }
        // 不用系统蓝牙未开弹窗，统一走卡片里的中文引导。
        let manager = CBCentralManager(
            delegate: self, queue: .main,
            options: [CBCentralManagerOptionShowPowerAlertKey: false])
        central = manager
        bluetoothState = manager.state
        return manager
    }

    /// 用户点连接/绑定时才创建 CBCentralManager（此时才弹蓝牙权限），
    /// 等状态明确后按未开/未授权/不支持给中文引导。
    private func ensureBluetoothReady(gen: Int) async throws {
        let manager = ensureCentral()
        var waited = 0
        while manager.state == .unknown || manager.state == .resetting {
            try check(gen)
            if waited >= 300 { break }   // 最多等 30 秒（等用户点权限弹窗）
            try await Task.sleep(nanoseconds: 100_000_000)
            waited += 1
        }
        bluetoothState = manager.state
        switch manager.state {
        case .poweredOn:
            return
        case .poweredOff:
            throw BathError.message(
                "蓝牙未开启，请打开蓝牙后重试（可从屏幕右上角下滑打开控制中心）")
        case .unauthorized:
            throw BathError.message(
                "未获得蓝牙权限，请在系统设置中允许工商通使用蓝牙后重试")
        case .unsupported:
            throw BathError.message("这台设备不支持蓝牙，无法使用蓝牙洗浴")
        default:
            throw BathError.message("蓝牙暂不可用，请稍后重试")
        }
    }

    /// 扫描广播名 BT<终端码> / BT-water(<终端码>)，10 秒超时。
    private func scan(termcode: String, gen: Int) async throws -> CBPeripheral {
        let manager = ensureCentral()
        targetNames = ["bt\(termcode)", "bt-water(\(termcode))"]
        // 系统已连接的同名设备直接复用，省一次扫描。
        let connected = manager.retrieveConnectedPeripherals(
            withServices: [Self.serviceUUID])
        if let existing = connected.first(where: {
            targetNames.contains(($0.name ?? "").lowercased())
        }) {
            return existing
        }
        let box = WaiterBox<CBPeripheral>()
        scanWaiter = box
        manager.scanForPeripherals(
            withServices: nil,
            options: [CBCentralManagerScanOptionAllowDuplicatesKey: false])
        scheduleTimeout(box, seconds: 10,
                        error: BathError.message(
                            "未找到设备，请确认终端码并靠近设备后重试"))
        do {
            let found = try await box.wait()
            manager.stopScan()
            if scanWaiter === box { scanWaiter = nil }
            try check(gen)
            return found
        } catch {
            manager.stopScan()
            if scanWaiter === box { scanWaiter = nil }
            throw error
        }
    }

    private func openConnection(_ found: CBPeripheral, gen: Int) async throws {
        let manager = ensureCentral()
        peripheral = found
        found.delegate = self
        intentionalDisconnect = false
        if found.state != .connected {
            let box = WaiterBox<Void>()
            connectWaiter = box
            manager.connect(found, options: nil)
            scheduleTimeout(box, seconds: 10,
                            error: BathError.message(
                                "连接设备超时，请靠近设备后重试"))
            do {
                try await box.wait()
            } catch {
                if connectWaiter === box { connectWaiter = nil }
                throw error
            }
            if connectWaiter === box { connectWaiter = nil }
        }
        try check(gen)
        statusText = "正在连接设备…"
        let discoverBox = WaiterBox<Void>()
        discoverWaiter = discoverBox
        found.discoverServices([Self.serviceUUID])
        scheduleTimeout(discoverBox, seconds: 10,
                        error: BathError.message(
                            "连接设备失败，请靠近设备后重试"))
        do {
            try await discoverBox.wait()
        } catch {
            if discoverWaiter === discoverBox { discoverWaiter = nil }
            throw error
        }
        if discoverWaiter === discoverBox { discoverWaiter = nil }
        try check(gen)
        guard let notifyCharacteristic else {
            throw BathError.message("设备不支持蓝牙洗浴，请确认终端码后重试")
        }
        if !notifyCharacteristic.isNotifying {
            let notifyBox = WaiterBox<Void>()
            notifyWaiter = notifyBox
            found.setNotifyValue(true, for: notifyCharacteristic)
            scheduleTimeout(notifyBox, seconds: 5,
                            error: BathError.message(
                                "连接设备失败，请靠近设备后重试"))
            do {
                try await notifyBox.wait()
            } catch {
                if notifyWaiter === notifyBox { notifyWaiter = nil }
                throw error
            }
            if notifyWaiter === notifyBox { notifyWaiter = nil }
        }
        rxBuffer = Data()
        queuedFrames = []
    }

    private func scheduleTimeout<T>(_ box: WaiterBox<T>, seconds: Double,
                                    error: Error) {
        Task { [weak box] in
            try? await Task.sleep(
                nanoseconds: UInt64(seconds * 1_000_000_000))
            box?.resume(throwing: error)
        }
    }

    // MARK: - 帧交换（写帧 → 等通知组包 → 云端解帧，按 type 对号）

    private func exchange(frameHex: String, expectedType: Int,
                          gen: Int, timeout: Double)
        async throws -> [String: Any] {
        guard let deps else { throw BathError.cancelled }
        try check(gen)
        expectingFrames = true
        queuedFrames = []
        // 先登记等待器再写帧，避免终端应答太快被当成无主通知丢掉。
        var box = WaiterBox<Data>()
        frameWaiter = box
        defer {
            if gen == generation {
                expectingFrames = false
                queuedFrames = []
                if frameWaiter === box { frameWaiter = nil }
            }
        }
        do {
            try await writeFrame(frameHex)
        } catch {
            box.resume(throwing: BathError.cancelled)
            throw error
        }
        let deadline = Date().addingTimeInterval(timeout)
        while true {
            let frameData: Data
            if !queuedFrames.isEmpty {
                frameData = queuedFrames.removeFirst()
            } else {
                let remaining = deadline.timeIntervalSinceNow
                guard remaining > 0 else {
                    throw BathError.message(Self.timeoutMessage)
                }
                scheduleTimeout(
                    box, seconds: remaining,
                    error: BathError.message(Self.timeoutMessage))
                frameData = try await box.wait()
            }
            try check(gen)
            let res = try await deps.client.bathNotiResult(
                dataHex: Self.hexString(frameData), r1: r1, r2: r2)
            try check(gen)
            if Self.intField(res, "type") == expectedType {
                return res
            }
            // 保活等其他应答混进来时丢弃，继续等本命令的应答。
            box = WaiterBox<Data>()
            frameWaiter = box
        }
    }

    /// 写帧：16 进制长度 ≤40 一次写入；更长按 32 字符切块，
    /// 每块加 4 字节头（ff + 整帧第 8 字节 + 总包数/序号 + 本包字节数），
    /// 间隔 100ms 依次写入。
    private func writeFrame(_ frameHex: String) async throws {
        guard let peripheral, let writeCharacteristic else {
            throw BathError.message("蓝牙连接已断开，请靠近设备后重试")
        }
        let packets = try Self.writePackets(frameHex: frameHex)
        let type: CBCharacteristicWriteType =
            writeCharacteristic.properties.contains(.write)
            ? .withResponse : .withoutResponse
        for (index, packet) in packets.enumerated() {
            if type == .withResponse {
                let box = WaiterBox<Void>()
                writeWaiter = box
                peripheral.writeValue(packet, for: writeCharacteristic,
                                      type: type)
                scheduleTimeout(box, seconds: 5,
                                error: BathError.message(
                                    "蓝牙写入失败，请靠近设备后重试"))
                do {
                    try await box.wait()
                } catch {
                    if writeWaiter === box { writeWaiter = nil }
                    throw error
                }
                if writeWaiter === box { writeWaiter = nil }
            } else {
                var waited = 0
                while !peripheral.canSendWriteWithoutResponse, waited < 20 {
                    try await Task.sleep(nanoseconds: 50_000_000)
                    waited += 1
                }
                peripheral.writeValue(packet, for: writeCharacteristic,
                                      type: type)
            }
            if index < packets.count - 1 {
                try await Task.sleep(nanoseconds: 100_000_000)
            }
        }
    }

    static func writePackets(frameHex: String) throws -> [Data] {
        let hex = frameHex.lowercased()
            .filter { !$0.isWhitespace }
        guard hex.count % 2 == 0, !hex.isEmpty,
              hex.allSatisfy({ $0.isHexDigit }) else {
            throw BathError.message("服务器返回异常，请稍后重试")
        }
        if hex.count <= 40 {
            return [data(fromHex: hex)]
        }
        let chunks = stride(from: 0, to: hex.count, by: 32).map { start -> String in
            let from = hex.index(hex.startIndex, offsetBy: start)
            let to = hex.index(from, offsetBy: min(32, hex.count - start))
            return String(hex[from..<to])
        }
        let markerStart = hex.index(hex.startIndex, offsetBy: 14)
        let marker = String(hex[markerStart..<hex.index(markerStart, offsetBy: 2)])
        return chunks.enumerated().map { index, chunk in
            let header = "ff" + marker
                + String(format: "%x%x", chunks.count, index)
                + String(format: "%02x", chunk.count / 2)
            return data(fromHex: header + chunk)
        }
    }

    static func data(fromHex hex: String) -> Data {
        var data = Data(capacity: hex.count / 2)
        var index = hex.startIndex
        while index < hex.endIndex {
            let next = hex.index(index, offsetBy: 2)
            data.append(UInt8(hex[index..<next], radix: 16) ?? 0)
            index = next
        }
        return data
    }

    static func hexString(_ data: Data) -> String {
        data.map { String(format: "%02x", $0) }.joined()
    }

    /// 通知组包：一帧以 aa 开头，第 2 字节是整帧长度，收齐才交付；
    /// 粘包/半包/噪声字节都在这里处理。
    private func ingestNotification(_ data: Data) {
        lastNotificationAt = Date()
        rxBuffer.append(data)
        while rxBuffer.count >= 2 {
            guard rxBuffer[rxBuffer.startIndex] == 0xAA else {
                rxBuffer.removeFirst()
                continue
            }
            let length = Int(rxBuffer[rxBuffer.index(after: rxBuffer.startIndex)])
            guard length >= 2 else {
                rxBuffer.removeFirst()
                continue
            }
            guard rxBuffer.count >= length else { return }
            let frame = Data(rxBuffer.prefix(length))
            rxBuffer.removeFirst(length)
            deliverFrame(frame)
        }
    }

    private func deliverFrame(_ frame: Data) {
        if let box = frameWaiter {
            frameWaiter = nil
            box.resume(returning: frame)
        } else if expectingFrames {
            queuedFrames.append(frame)
        }
        // 空闲保活的应答等无主帧直接丢弃，不污染下一条命令。
    }

    private func handleUnexpectedDisconnect() {
        guard phase == .connecting || phase == .connectedIdle
                || phase == .starting || phase == .using
                || phase == .ending else { return }
        let wasUsing = phase == .using || phase == .ending
        cleanup()
        phase = .idle
        statusText = ""
        errorMessage = wasUsing
            ? "蓝牙连接已断开，用水记录会在下次连接时自动上传"
            : "蓝牙连接已断开，请靠近设备后重试"
    }
}

/// 一次性等待器：BLE 回调/超时/取消三方谁先到谁唤醒，只唤醒一次。
@MainActor
private final class WaiterBox<T> {
    private var continuation: CheckedContinuation<T, Error>?
    private var result: Result<T, Error>?

    func wait() async throws -> T {
        if let result { return try result.get() }
        return try await withCheckedThrowingContinuation { continuation in
            MainActor.assumeIsolated { self.continuation = continuation }
        }
    }

    func resume(returning value: T) {
        finish(.success(value))
    }

    func resume(throwing error: Error) {
        finish(.failure(error))
    }

    private func finish(_ outcome: Result<T, Error>) {
        guard result == nil else { return }
        result = outcome
        continuation?.resume(with: outcome)
        continuation = nil
    }
}

// MARK: - CBCentralManagerDelegate / CBPeripheralDelegate
// 回调都在主队列（central 创建时指定 .main），assumeIsolated 同步处理，
// 保证通知组包顺序不被打乱。

extension BluetoothBathManager: CBCentralManagerDelegate {
    nonisolated func centralManagerDidUpdateState(_ central: CBCentralManager) {
        MainActor.assumeIsolated {
            bluetoothState = central.state
            if central.state != .poweredOn, phase != .idle, phase != .finished {
                // 蓝牙被关/权限被收回：按断开处理并给中文引导。
                let message: String
                switch central.state {
                case .poweredOff:
                    message = "蓝牙已关闭，连接已断开；请打开蓝牙后重试"
                case .unauthorized:
                    message = "未获得蓝牙权限，请在系统设置中允许工商通使用蓝牙后重试"
                default:
                    message = "蓝牙暂不可用，连接已断开，请稍后重试"
                }
                cleanup()
                phase = .idle
                statusText = ""
                errorMessage = message
            }
        }
    }

    nonisolated func centralManager(
        _ central: CBCentralManager,
        didDiscover peripheral: CBPeripheral,
        advertisementData: [String: Any], rssi RSSI: NSNumber) {
        MainActor.assumeIsolated {
            guard scanWaiter != nil else { return }
            let localName = advertisementData[
                CBAdvertisementDataLocalNameKey] as? String
            let names = [peripheral.name, localName].compactMap { $0 }
            guard names.contains(where: { targetNames.contains($0.lowercased()) }) else {
                return
            }
            let box = scanWaiter
            scanWaiter = nil
            box?.resume(returning: peripheral)
        }
    }

    nonisolated func centralManager(_ central: CBCentralManager,
                                    didConnect peripheral: CBPeripheral) {
        MainActor.assumeIsolated {
            guard peripheral === self.peripheral else { return }
            let box = connectWaiter
            connectWaiter = nil
            box?.resume(returning: ())
        }
    }

    nonisolated func centralManager(_ central: CBCentralManager,
                                    didFailToConnect peripheral: CBPeripheral,
                                    error: Error?) {
        MainActor.assumeIsolated {
            guard peripheral === self.peripheral else { return }
            let box = connectWaiter
            connectWaiter = nil
            box?.resume(throwing: BathError.message(
                "连接设备失败，请靠近设备后重试"))
        }
    }

    nonisolated func centralManager(_ central: CBCentralManager,
                                    didDisconnectPeripheral peripheral: CBPeripheral,
                                    error: Error?) {
        MainActor.assumeIsolated {
            guard peripheral === self.peripheral else { return }
            if intentionalDisconnect {
                intentionalDisconnect = false
                return
            }
            handleUnexpectedDisconnect()
        }
    }
}

extension BluetoothBathManager: CBPeripheralDelegate {
    nonisolated func peripheral(_ peripheral: CBPeripheral,
                                didDiscoverServices error: Error?) {
        MainActor.assumeIsolated {
            guard peripheral === self.peripheral else { return }
            guard error == nil,
                  let service = peripheral.services?.first(where: {
                      Self.uuidMatches($0.uuid, "FF12")
                  }) else {
                let box = discoverWaiter
                discoverWaiter = nil
                box?.resume(throwing: BathError.message(
                    "设备不支持蓝牙洗浴，请确认终端码后重试"))
                return
            }
            peripheral.discoverCharacteristics(
                [Self.writeUUID, Self.notifyUUID], for: service)
        }
    }

    nonisolated func peripheral(
        _ peripheral: CBPeripheral,
        didDiscoverCharacteristicsFor service: CBService, error: Error?) {
        MainActor.assumeIsolated {
            guard peripheral === self.peripheral else { return }
            let characteristics = service.characteristics ?? []
            writeCharacteristic = characteristics.first {
                Self.uuidMatches($0.uuid, "FF01")
            }
            notifyCharacteristic = characteristics.first {
                Self.uuidMatches($0.uuid, "FF02")
            }
            let box = discoverWaiter
            discoverWaiter = nil
            if error == nil, writeCharacteristic != nil,
               notifyCharacteristic != nil {
                box?.resume(returning: ())
            } else {
                box?.resume(throwing: BathError.message(
                    "设备不支持蓝牙洗浴，请确认终端码后重试"))
            }
        }
    }

    nonisolated func peripheral(
        _ peripheral: CBPeripheral,
        didUpdateNotificationStateFor characteristic: CBCharacteristic,
        error: Error?) {
        MainActor.assumeIsolated {
            guard peripheral === self.peripheral,
                  Self.uuidMatches(characteristic.uuid, "FF02") else { return }
            let box = notifyWaiter
            notifyWaiter = nil
            if error == nil, characteristic.isNotifying {
                box?.resume(returning: ())
            } else {
                box?.resume(throwing: BathError.message(
                    "连接设备失败，请靠近设备后重试"))
            }
        }
    }

    nonisolated func peripheral(
        _ peripheral: CBPeripheral,
        didUpdateValueFor characteristic: CBCharacteristic, error: Error?) {
        MainActor.assumeIsolated {
            guard peripheral === self.peripheral,
                  Self.uuidMatches(characteristic.uuid, "FF02"),
                  error == nil, let value = characteristic.value else { return }
            ingestNotification(value)
        }
    }

    nonisolated func peripheral(
        _ peripheral: CBPeripheral,
        didWriteValueFor characteristic: CBCharacteristic, error: Error?) {
        MainActor.assumeIsolated {
            guard peripheral === self.peripheral,
                  Self.uuidMatches(characteristic.uuid, "FF01") else { return }
            let box = writeWaiter
            writeWaiter = nil
            if error == nil {
                box?.resume(returning: ())
            } else {
                box?.resume(throwing: BathError.message(
                    "蓝牙写入失败，请靠近设备后重试"))
            }
        }
    }
}
