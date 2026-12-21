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
    /// 校准后的显示起点：只在服务端 consumptionTime 经多形态判定
    /// 合理、且与本地计时不冲突时才写入（见 pollOnce 的校准规则）；
    /// nil 时用 sessionStartedAt 本地计时。绝不把未经校验的服务端
    /// 原始值直接当 Unix 秒还原起点（1.4.0 实测 consumptionTime
    /// 实为已用时长秒，当起点还原会显示约 57 年）。
    @Published private(set) var consumptionStart: Date?
    /// 本地计时起点：开阀成功时刻（继续上次用水时为连接时刻，
    /// 只作服务端校准失败时的兜底）。
    @Published private(set) var sessionStartedAt: Date?
    @Published private(set) var isContinue = false
    /// 开阀帧已（将）写入终端：此后不许「取消并断开」，
    /// 否则终端可能已出水而 App 断开无人轮询/结束。
    @Published private(set) var isOpeningValve = false
    @Published private(set) var finishedAmountFen = 0
    @Published private(set) var finishedDurationSeconds = 0
    var dependenciesProvider: ((_ force: Bool) async throws -> BathDependencies)?

    var isBusy: Bool {
        phase == .connecting || phase == .starting || phase == .ending
    }

    /// 使用中已用时长（秒）的唯一显示出口：优先校准起点，其次本地
    /// 开阀时刻；任一算出负数或超过 24 小时都视为异常不许上屏，
    /// 回退到另一个起点，两个都异常时钳制到 0...86400。
    func displayElapsedSeconds(at now: Date) -> Int {
        for start in [consumptionStart, sessionStartedAt] {
            guard let start else { continue }
            let elapsed = now.timeIntervalSince(start)
            if elapsed >= 0, elapsed <= 86_400 {
                return Int(elapsed)
            }
        }
        if let sessionStartedAt {
            let elapsed = now.timeIntervalSince(sessionStartedAt)
            return min(86_400, max(0, Int(elapsed)))
        }
        return 0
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
    /// 写帧串行化：同一时刻只允许一帧在写，保活帧与开阀帧的
    /// 分包绝不交错、writeWaiter 不被覆盖（Android 版 writeMutex 同理）。
    private var writeGateBusy = false
    private var writeGateQueue: [WaiterBox<Void>] = []
    /// cleanup 时递增：旧写帧的 defer 释放不得误放新会话的写门。
    private var writeGateEpoch = 0
    /// 有命令帧正在等终端应答（exchange 进行中）：保活此时跳过不写，
    /// 避免保活应答抢占开阀应答的等待队列。
    private var exchangeActive = false
    /// 使用中轮询的 HTTP 出帧开始时刻：看门狗在出帧期间暂停计时
    /// （上限 15 秒），5 秒无通知只在等终端应答阶段判定。
    private var pollFetchStartedAt: Date?
    private var keepAliveGen = -1
    private var keepAliveRunId = 0
    private var keepAliveCount = 0
    private var pollErrorCount = 0
    /// 本次用水是否已用服务端时长校准过显示起点。
    private var hasCalibratedConsumptionStart = false
    /// 使用中轮询计数与上次已记日志的时间字段判定签名（限频日志）。
    private var pollStatusCount = 0
    private var lastLoggedTimeSignature = ""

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
            } catch let retryError {
                if retryError.isCancellationSignal { return }
                logError("加载限额与已绑定设备", retryError)
                loadError = retryError.userFacingMessage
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
            // 限额取不到时不沿用旧会话的代扣标记（可能已换账号），
            // 宁可多走一次余额校验，也不跳过校验直接开阀。
            withhold = false
            platformLimit = BathLimit(maxFareFen: 1000, maxTimeMinutes: 60)
        }
        applyEffectiveLimit()
        devices = try await deps.client.bathBoundDevices(
            deps.ctx, customerid: customerid)
        log("加载完成 已绑定设备=\(devices.count)台 限额=\(limit?.maxFareFen ?? 0)分/\(limit?.maxTimeMinutes ?? 0)分钟")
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
            // 超出 4 位 hex 协议上限的旧本地限额视为脏数据，回落平台默认。
            if local.isSet, local.maxFareFen <= 0xFFFF,
               local.maxTimeMinutes <= 1440 {
                limit = local
                isLocalLimit = true
                return
            }
        }
        limit = platformLimit
        isLocalLimit = false
    }

    func saveLimit(_ newLimit: BathLimit) {
        guard newLimit.isSet, !customerCode.isEmpty,
              newLimit.maxFareFen <= 0xFFFF,
              newLimit.maxTimeMinutes <= 1440 else { return }
        let obj: [String: Any] = [
            "max_fare_limit": newLimit.maxFareFen,
            "max_time_limit": newLimit.maxTimeMinutes,
        ]
        if let data = try? JSONSerialization.data(withJSONObject: obj) {
            UserDefaults.standard.set(data, forKey: localLimitKey)
        }
        limit = newLimit
        isLocalLimit = true
        log("保存本地限额 \(newLimit.maxFareFen)分/\(newLimit.maxTimeMinutes)分钟")
        notice = "蓝牙限额已保存到本机"
    }

    func resetLimitToPlatform() {
        UserDefaults.standard.removeObject(forKey: localLimitKey)
        limit = platformLimit
        isLocalLimit = false
        log("恢复平台默认限额")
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
        beginDiagnosticSession(termcode: termcode)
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
                    withhold = false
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
            log("认证成功 status=\(auth.status) 限额=\(limit?.maxFareFen ?? 0)分/\(limit?.maxTimeMinutes ?? 0)分钟 代扣=\(withhold)")
            statusText = "正在检查离线记录…"
            try await uploadOfflineRecordIfNeeded(deps: deps, gen: gen)
            if bind {
                statusText = "正在绑定设备…"
                let code = try await deps.client.bathEditDevice(
                    deps.ctx, optype: 0,
                    poscode: WanxiaoClient.intFromHex(poscode),
                    customerid: customerid, memo: "", id: "0")
                try check(gen)
                log("绑定设备结果码=\(code)")
                notice = code == 200 ? "该设备已存在，可直接使用" : "绑定成功"
                if let list = try? await deps.client.bathBoundDevices(
                    deps.ctx, customerid: customerid) {
                    devices = list
                }
            }
            // 终端状态：空闲进控制页；自己使用中继续；他人使用中提示并断开。
            log("终端状态 status=\(auth.status) 绑定=\(bind)")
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
            hasCalibratedConsumptionStart = false
            lastLoggedTimeSignature = ""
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
            logError("连接", error)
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
        log("GetKey 出帧成功 帧长=\(key.frame.count / 2)字节")
        r1 = key.r1
        r2 = ""
        let res = try await exchange(
            label: "GetKey", frameHex: key.frame, expectedType: 1,
            gen: gen, timeout: 10)
        // resultcode 缺失时 intField 默认 0 会误判认证成功，必须先验存在。
        guard res["resultcode"] != nil,
              Self.intField(res, "resultcode") == 0 else {
            throw BathError.message(
                "权限认证未通过（终端返回码 \(Self.intField(res, "resultcode"))），请稍后重试")
        }
        r2 = WanxiaoClient.asString(res["R2"])
        authenticationRandom = WanxiaoClient.asString(res["authenticationRandom"])
        poscode = WanxiaoClient.asString(res["poscode"])
        guard !r2.isEmpty, !poscode.isEmpty,
              !authenticationRandom.isEmpty else {
            throw BathError.message("设备认证失败，请靠近设备后重试")
        }
        return (Self.intField(res, "status"),
                WanxiaoClient.asString(res["customerid"]))
    }

    /// GetLog 查离线记录：有记录先上传平台，再回执终端（type=6）。
    private func uploadOfflineRecordIfNeeded(deps: BathDependencies,
                                             gen: Int) async throws {
        let frame = try await fetchFrame(
            deps: deps, method: "GetLog", stage: "检查离线记录", extra: [
                "poscode": poscode, "R1": r1, "R2": r2,
            ])
        try check(gen)
        let res = try await exchange(
            label: "GetLog", frameHex: frame, expectedType: 2,
            gen: gen, timeout: 10)
        guard Self.intField(res, "resultcode") == 1 else { return }
        let record = Self.recordString(res["record"])
        guard !record.isEmpty else { return }
        try await deps.client.bathWaterPayCommit(deps.ctx, record: record)
        try check(gen)
        try await sendRecordUploadResult(deps: deps, gen: gen)
    }

    private func sendRecordUploadResult(deps: BathDependencies,
                                        gen: Int) async throws {
        let frame = try await fetchFrame(
            deps: deps, method: "recordUploadResult", stage: "确认消费记录",
            extra: [
                "poscode": poscode, "uploadResult": 0, "R1": r1, "R2": r2,
            ])
        try check(gen)
        _ = try await exchange(
            label: "recordUploadResult", frameHex: frame, expectedType: 6,
            gen: gen, timeout: 10)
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
        guard phase == .connectedIdle, let deps else { return }
        guard let limit else {
            log("开始使用被拒：限额未加载")
            errorMessage = "洗浴限额未加载，请返回重试"
            return
        }
        let gen = generation
        errorMessage = nil
        notice = nil
        phase = .starting
        statusText = "正在下单…"
        // 保活贯穿下单 + 余额确认全程（与 Android 版一致）：旧版一进
        // starting 就停保活，下单 HTTP 慢或余额弹窗等用户确认时，
        // 终端空闲超时会主动断开，表现为「点开始使用一会蓝牙已断开」。
        // 保活只在开阀帧真正写入前停（openValve 内），且写帧串行化 +
        // exchange 期间跳过，不会与开阀帧交错或抢应答。
        startKeepAlive(gen: gen)
        log("开始使用：下单中 限额=\(limit.maxFareFen)分/\(limit.maxTimeMinutes)分钟")
        do {
            let order = try await deps.client.bathWaterPayRequest(
                deps.ctx, customerid: customerid, poscodeHex: poscode,
                authenticationRandomHex: authenticationRandom)
            try check(gen)
            log("WaterPayRequest 成功 retcode=\(order.retcode) oddfare=\(order.balanceFen)分 totermdata长=\(order.orderData.count)字符")
            // 余额校验（预留代扣用户跳过）：0 提示充值，低于限额确认继续。
            if !withhold, order.balanceFen <= 0 {
                phase = .connectedIdle
                statusText = ""
                log("余额为 0，提示充值，不开阀")
                alert = BathAlert(
                    kind: .info, title: "提示",
                    message: "您当前卡余额 \(Self.yuanText(order.balanceFen)) 元，请充值后使用")
                return
            }
            if !withhold, order.balanceFen < limit.maxFareFen {
                pendingOrderData = order.orderData
                statusText = "等待确认…"
                log("余额 \(order.balanceFen)分 低于限额 \(limit.maxFareFen)分，弹确认弹窗（保活继续）")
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
            handleStartFailure(error, gen: gen)
        }
    }

    /// 余额低于限额弹窗点了「继续使用」。
    func confirmLowBalance() async {
        guard phase == .starting, let deps,
              let orderData = pendingOrderData else {
            log("余额确认继续被忽略：状态已变化 phase=\(phase)")
            return
        }
        pendingOrderData = nil
        let gen = generation
        log("余额确认：继续使用，开阀中")
        do {
            try await openValve(orderData: orderData, deps: deps, gen: gen)
        } catch let error where error.isCancellationSignal {
            return
        } catch {
            handleStartFailure(error, gen: gen)
        }
    }

    /// 余额低于限额弹窗点了「取消」：订单不开阀，回到空闲保活。
    func cancelLowBalance() {
        guard phase == .starting else { return }
        log("余额确认：取消，回到空闲")
        pendingOrderData = nil
        phase = .connectedIdle
        statusText = ""
        startKeepAlive(gen: generation)
    }

    /// 开始使用失败收尾，按原因区分：终端已断开 → 清理回列表；
    /// 下单失败/开阀失败/等应答超时但连接还在 → 回空闲可直接重试，
    /// 不再一律报「蓝牙连接已断开」。
    private func handleStartFailure(_ error: Error, gen: Int) {
        guard gen == generation, phase == .starting else { return }
        logError("开始使用", error)
        let stillConnected = peripheral?.state == .connected
        if (error as? BathError)?.isTerminalDisconnected == true
            || !stillConnected {
            cleanup()
            phase = .idle
            statusText = ""
            errorMessage = error.userFacingMessage
            return
        }
        phase = .connectedIdle
        statusText = ""
        startKeepAlive(gen: gen)
        errorMessage = error.userFacingMessage
    }

    private func openValve(orderData: String, deps: BathDependencies,
                           gen: Int) async throws {
        guard let limit else {
            throw BathError.message("洗浴限额未加载，请返回重试")
        }
        statusText = "正在开阀…"
        // GetOrderno 出帧是 HTTP，期间保活照常；帧到手、真正写终端前
        // 才停保活，避免保活帧与开阀帧交错/保活应答抢 type=3 等待。
        let frame = try await fetchFrame(
            deps: deps, method: "GetOrderno", stage: "开阀", extra: [
                "poscode": poscode,
                "limitTime": WanxiaoClient.hex4(limit.maxTimeMinutes),
                "limitMoney": WanxiaoClient.hex4(limit.maxFareFen),
                "orderData": orderData,
                "R1": r1, "R2": r2,
            ])
        try check(gen)
        stopKeepAlive()
        isOpeningValve = true
        defer { isOpeningValve = false }
        let res: [String: Any]
        do {
            res = try await exchange(
                label: "GetOrderno", frameHex: frame, expectedType: 3,
                gen: gen, timeout: 10)
        } catch let error as BathError where error.isTerminalTimeout {
            // 开阀帧已写入但应答没回来：终端可能已出水，不能简单重试下单。
            throw BathError.message(
                "开阀应答超时：若已出水请断开重连查看使用状态，否则请重试")
        }
        let resultCode = Self.intField(res, "resultcode")
        // resultcode 缺失默认 0 会误报开阀成功进轮询，必须先验存在。
        guard res["resultcode"] != nil, resultCode == 0 else {
            throw BathError.message(
                "开阀失败（终端返回码 \(resultCode)），请稍后重试")
        }
        log("开阀成功，进入使用中轮询")
        amountFen = 0
        consumptionStart = nil
        hasCalibratedConsumptionStart = false
        lastLoggedTimeSignature = ""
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

    /// 空闲保活：每 4 秒一帧 keepConnecting，空闲与 starting
    /// （下单/余额确认/GetOrderno 出帧）期间都跑，开阀帧写入前才停。
    /// 周期按「上次写完起 4 秒」补偿 HTTP 出帧耗时，旧版固定睡 4 秒
    /// 再出帧，实际间隔 4 秒+HTTP，逼近终端空闲断开阈值。
    /// 已在跑（同代次）时重复调用不重置计时。
    private func startKeepAlive(gen: Int) {
        if keepAliveTask != nil, keepAliveGen == gen { return }
        stopKeepAlive()
        keepAliveGen = gen
        keepAliveRunId += 1
        let runId = keepAliveRunId
        keepAliveTask = Task { [weak self] in
            // 自行退出时清引用，否则幂等判断会挡住同代次重启。
            defer {
                if let self, self.keepAliveRunId == runId {
                    self.keepAliveTask = nil
                    self.keepAliveGen = -1
                }
            }
            var delaySeconds = 4.0
            while !Task.isCancelled {
                try? await Task.sleep(
                    nanoseconds: UInt64(delaySeconds * 1_000_000_000))
                guard let self, !Task.isCancelled,
                      gen == self.generation,
                      self.phase == .connectedIdle
                        || self.phase == .starting,
                      let deps = self.deps else { return }
                // 命令帧等应答期间不写保活，避免应答串扰；短等后重试。
                if self.exchangeActive || self.writeGateBusy {
                    delaySeconds = 1
                    continue
                }
                let cycleStarted = Date()
                do {
                    let frame = try await deps.client.blueFrame(
                        method: "keepConnecting", extra: [
                            "poscode": self.poscode,
                            "R1": self.r1, "R2": self.r2,
                        ])
                    // 出帧 HTTP 期间状态可能已变（开阀/断开/取消）：
                    // 写之前必须复查，旧版不复查会把保活帧写进开阀流程。
                    guard !Task.isCancelled, gen == self.generation,
                          self.phase == .connectedIdle
                            || self.phase == .starting,
                          !self.exchangeActive else {
                        delaySeconds = 1
                        continue
                    }
                    let written = try await self.writeFrame(
                        frame, label: "keepConnecting",
                        gen: gen, skipIfBusy: true)
                    if written {
                        self.keepAliveCount += 1
                        if self.keepAliveCount == 1
                            || self.keepAliveCount % 15 == 0 {
                            self.log("keepConnecting 已写第 \(self.keepAliveCount) 帧")
                        }
                    }
                    let elapsed = Date().timeIntervalSince(cycleStarted)
                    delaySeconds = max(1, 4 - elapsed)
                } catch let error where error.isCancellationSignal {
                    return
                } catch {
                    // 保活单次失败不单独报错：真断开时断开回调统一提示；
                    // 2 秒后重试，别等满 4 秒让终端先超时。
                    self.logError("keepConnecting", error)
                    delaySeconds = 2
                }
            }
        }
    }

    private func stopKeepAlive() {
        keepAliveTask?.cancel()
        keepAliveTask = nil
        keepAliveGen = -1
        keepAliveRunId += 1
    }

    private func startPolling(gen: Int) {
        pollTask?.cancel()
        pollTask = Task { [weak self] in
            while !Task.isCancelled {
                guard let self, gen == self.generation,
                      self.phase == .using else { return }
                let cycleStarted = Date()
                await self.pollOnce(gen: gen)
                // 717ms 是轮询周期而非轮询间隔：扣除本轮耗时，
                // 旧版每轮再睡满 717ms，实际周期远超文档值。
                let elapsed = Date().timeIntervalSince(cycleStarted)
                let rest = max(0.1, 0.717 - elapsed)
                try? await Task.sleep(
                    nanoseconds: UInt64(rest * 1_000_000_000))
            }
        }
    }

    private func pollOnce(gen: Int) async {
        guard let deps else { return }
        do {
            // HTTP 出帧期间看门狗暂停（pollFetchStartedAt），
            // 出帧慢不再误判「5 秒无通知」断开用水。
            pollFetchStartedAt = Date()
            let frame: String
            do {
                frame = try await deps.client.blueFrame(
                    method: "GetControlStatus", extra: [
                        "poscode": poscode, "R1": r1, "R2": r2,
                    ])
            } catch {
                pollFetchStartedAt = nil
                throw error
            }
            pollFetchStartedAt = nil
            try check(gen)
            guard phase == .using else { return }
            let res = try await exchange(
                label: "GetControlStatus", frameHex: frame, expectedType: 4,
                gen: gen, timeout: 5, quiet: true)
            guard gen == generation, phase == .using else { return }
            pollErrorCount = 0
            let controlStatus = Self.intField(res, "waterControlStatus")
            if controlStatus != 0 {
                // 异常：提示描述、上报平台、自动走结束流程。
                let desc = WanxiaoClient.asString(res["waterControlStatusDesc"])
                let message = desc.containsChineseCharacter
                    ? desc : "用水异常，已自动结束"
                log("用水异常 waterControlStatus=\(controlStatus) \(message)")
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
            applyConsumptionTime(res["consumptionTime"], now: Date())
        } catch let error where error.isCancellationSignal {
            return
        } catch let error as BathError where error.isTerminalTimeout {
            // 等终端应答 5 秒超时：按无应答断开（与看门狗同一判定）。
            handleTimeout(gen: gen)
        } catch {
            // HTTP 偶发失败不中断用水，下一轮再查；
            // 若持续无通知，看门狗会在 5 秒后断开。日志限频防刷屏。
            pollErrorCount += 1
            if pollErrorCount == 1 || pollErrorCount % 10 == 0 {
                logError("GetControlStatus 第\(pollErrorCount)次", error)
            }
        }
    }

    private func startWatchdog(gen: Int) {
        watchdogTask?.cancel()
        watchdogTask = Task { [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 500_000_000)
                guard let self, !Task.isCancelled,
                      gen == self.generation,
                      self.phase == .using else { return }
                let now = Date()
                guard now.timeIntervalSince(self.lastNotificationAt) > 5
                else { continue }
                // HTTP 出帧在途时暂停判定（上限 15 秒防 HTTP 挂死永不断开）：
                // 5 秒无通知只应在等终端应答阶段计时。
                if let fetchStarted = self.pollFetchStartedAt,
                   now.timeIntervalSince(fetchStarted) <= 15 {
                    continue
                }
                self.handleTimeout(gen: gen)
                return
            }
        }
    }

    private func handleTimeout(gen: Int) {
        guard gen == generation, phase == .using else { return }
        log("使用中连续 5 秒无终端通知，判定超时断开")
        cleanup()
        phase = .idle
        statusText = ""
        errorMessage = "连续 5 秒未收到终端应答，已断开连接；"
            + "用水记录会在下次连接时自动上传"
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
            let frame = try await fetchFrame(
                deps: deps, method: "EndConsumption", stage: "关阀", extra: [
                    "poscode": poscode, "R1": r1, "R2": r2,
                ])
            try check(gen)
            let res = try await exchange(
                label: "EndConsumption", frameHex: frame, expectedType: 5,
                gen: gen, timeout: 10)
            // 本次时长在关阀应答到达时定格（不含之后上传记录耗时）：
            // 服务端 time 同样多形态判定，合理才采用，否则本地计时。
            let endNow = Date()
            let endReading = Self.elapsedReading(
                raw: res["time"], now: endNow, startedAt: startedAt,
                isEndField: true)
            let localElapsed = endNow.timeIntervalSince(startedAt)
            let sessionElapsed = sessionStartedAt.map {
                endNow.timeIntervalSince($0)
            } ?? localElapsed
            var chosenElapsed = localElapsed
            var durationSource = "本地计时"
            if let endReading,
               isContinue
                || abs(endReading.elapsedSeconds - sessionElapsed) <= 180 {
                chosenElapsed = endReading.elapsedSeconds
                durationSource = "服务端time(\(endReading.kind))"
            }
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
            finishedDurationSeconds = min(
                86_400, max(0, Int(chosenElapsed.rounded())))
            let endServerSeconds = endReading.map {
                Int($0.elapsedSeconds.rounded())
            } ?? -1
            log("结束使用成功 消费=\(finalAmountFen)分"
                + " 时长=\(finishedDurationSeconds)秒 采用=\(durationSource)"
                + " time原始=\(Self.rawTimeFieldDescription(res["time"]))"
                + " 类型判定=\(endReading?.kind ?? "无法识别")"
                + " 服务端时长=\(endServerSeconds)秒"
                + " 本地时长=\(Int(localElapsed.rounded()))秒")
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
            logError("结束使用", error)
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
        // 开阀帧已写入：断开会让已出水的终端无人管理，等应答/轮询收尾。
        guard !isOpeningValve else { return }
        log("用户主动断开 phase=\(phase)")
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
                customerid: customerid, memo: device.memo,
                id: device.platformId)
            devices.removeAll { $0.id == device.id }
            log("删除已绑定设备成功")
            notice = "已删除设备"
            await load()
        } catch let error where error.isCancellationSignal {
            return
        } catch {
            logError("删除已绑定设备", error)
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
        withhold = false
        isOpeningValve = false
        // 全量日志不在这里清：它默认关闭、由用户手动开启，
        // 退出/失效正是要排查的时刻，清空与否由用户在账号页决定。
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
        for box in writeGateQueue {
            box.resume(throwing: BathError.cancelled)
        }
        writeGateQueue = []
        writeGateBusy = false
        writeGateEpoch += 1
        exchangeActive = false
        pollFetchStartedAt = nil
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
        isOpeningValve = false
    }

    private func check(_ gen: Int) throws {
        if Task.isCancelled || gen != generation {
            throw BathError.cancelled
        }
    }

    // MARK: - 日志（并入全量日志 AppLog，记录点与原诊断日志一致；
    // 只记命令名、帧长度、应答 type/resultcode 与错误，
    // 严禁记 R1/R2、totermdata、帧原文与任何凭据/token）

    private func beginDiagnosticSession(termcode: String) {
        keepAliveCount = 0
        pollErrorCount = 0
        pollStatusCount = 0
        lastLoggedTimeSignature = ""
        log("会话开始 终端码=\(termcode)")
    }

    private func log(_ text: String) {
        AppLog.shared.log(module: "洗浴蓝牙", action: text, result: "")
    }

    /// 错误进日志：结果码 + 中文摘要，脱敏规则见 AppLog.errorSummary。
    private func logError(_ stage: String, _ error: Error) {
        AppLog.shared.logError(module: "洗浴蓝牙", action: stage, error: error)
    }

    /// 云端出帧统一入口：记命令名、耗时、帧字节数（不记帧原文），
    /// 失败换成带阶段的中文文案（命令名只进日志，不上屏）。
    private func fetchFrame(deps: BathDependencies, method: String,
                            stage: String, extra: [String: Any])
        async throws -> String {
        let started = Date()
        do {
            let frame = try await deps.client.blueFrame(
                method: method, extra: extra)
            let ms = Int(Date().timeIntervalSince(started) * 1000)
            log("\(method) 出帧成功 帧长=\(frame.count / 2)字节 耗时=\(ms)ms")
            return frame
        } catch {
            logError("\(method) 出帧", error)
            if error.isCancellationSignal { throw error }
            if let wanxiao = error as? WanxiaoError,
               case .server(_, let message) = wanxiao,
               message.containsChineseCharacter {
                throw BathError.message("\(stage)失败：\(message)")
            }
            throw BathError.message("\(stage)失败：服务器出帧异常，请稍后重试")
        }
    }

    // MARK: - 洗浴时长判定（consumptionTime / time 多形态兼容）
    //
    // 文档（docs/bluetooth-shower-api.md 5.4/5.5）称 consumptionTime
    // 是计费起点 Unix 秒、time 是结束 Unix 秒，前端用 now-该值算时长；
    // 但 1.4.0 真机实测显示 499408:13:34（约 57 年）——显示秒数恰约
    // 等于当前 Unix 时间戳，说明实际下发的 consumptionTime 是已用
    // 时长秒（小数值），被旧代码当起点还原后 now-时长≈当前时间戳。
    // 因此两个字段都不再信任文档的单一形态，按量级判定：
    //   0...86400            已用时长秒
    //   86400...86400000     已用时长毫秒
    //   接近当前 Unix 秒     起点/结束时刻（秒）
    //   接近当前 Unix 毫秒   起点/结束时刻（毫秒，微秒同理）
    //   日期字符串/紧凑日期  起点/结束时刻
    //   HH:mm:ss、X分Y秒     已用时长
    // 其余量级一律无法识别：不校准、不上屏，回退本地计时。
    // 本地计时优先：新开阀时服务端时长与本地差超过 180 秒不校准
    // （防字段实为分钟等其它单位时把显示带偏）；继续上次用水时本地
    // 起点未知，服务端合理值直接校准。原始值记全量日志供下次核对。

    /// 一次时长判读结果：已用秒数 + 判定形态（进日志）。
    private struct BathTimeReading {
        var elapsedSeconds: Double
        var kind: String
    }

    private enum BathTimeValue {
        case duration(seconds: Double, kind: String)
        case instant(Date, kind: String)
    }

    /// 使用中轮询的 consumptionTime 处理：判读 → 与本地计时比对 →
    /// 合理才校准显示起点；原始值与判定限频记全量日志（首轮、
    /// 判定变化、每 100 轮），不刷爆 500 条上限。
    private func applyConsumptionTime(_ raw: Any?, now: Date) {
        pollStatusCount += 1
        let reading = Self.elapsedReading(
            raw: raw, now: now, startedAt: sessionStartedAt,
            isEndField: false)
        let localElapsed = sessionStartedAt.map {
            now.timeIntervalSince($0)
        }
        var decision = "无法识别不校准"
        if let reading {
            let diff = localElapsed.map {
                abs(reading.elapsedSeconds - $0)
            }
            if isContinue || diff == nil || (diff ?? 0) <= 180 {
                let currentElapsed = consumptionStart.map {
                    now.timeIntervalSince($0)
                }
                // 首次校准，或与已校准显示漂移超过 10 秒才重校准，
                // 避免服务端整数秒每轮抖动让显示秒数来回跳。
                if !hasCalibratedConsumptionStart
                    || currentElapsed == nil
                    || abs(reading.elapsedSeconds
                           - (currentElapsed ?? 0)) > 10 {
                    consumptionStart = now.addingTimeInterval(
                        -reading.elapsedSeconds)
                    hasCalibratedConsumptionStart = true
                    decision = "已校准显示起点"
                } else {
                    decision = "与显示一致不重校准"
                }
            } else {
                decision = "与本地计时差过大不校准"
            }
        }
        let signature = "\(reading?.kind ?? "无法识别")/\(decision)"
        if pollStatusCount == 1
            || signature != lastLoggedTimeSignature
            || pollStatusCount % 100 == 0 {
            lastLoggedTimeSignature = signature
            let serverSeconds = reading.map {
                Int($0.elapsedSeconds.rounded())
            } ?? -1
            let localSeconds = localElapsed.map {
                Int($0.rounded())
            } ?? -1
            log("GetControlStatus consumptionTime原始="
                + Self.rawTimeFieldDescription(raw)
                + " 类型判定=\(reading?.kind ?? "无法识别")"
                + " 服务端已用=\(serverSeconds)秒"
                + " 本地已用=\(localSeconds)秒"
                + " \(decision)")
        }
    }

    /// 把原始字段判读成已用时长：duration 形态直接是时长；
    /// instant 形态在 consumptionTime 里是起点（now-起点），
    /// 在结束 time 里是结束时刻（结束-起点）。结果钳制校验：
    /// 负数（容忍 5 分钟时钟偏差钳到 0）或超 24 小时视为无效。
    private static func elapsedReading(raw: Any?, now: Date,
                                       startedAt: Date?,
                                       isEndField: Bool)
        -> BathTimeReading? {
        guard let value = classifyBathTime(raw: raw, now: now)
        else { return nil }
        let elapsed: Double
        let kind: String
        switch value {
        case .duration(let seconds, let durationKind):
            elapsed = seconds
            kind = durationKind
        case .instant(let date, let instantKind):
            if isEndField {
                guard let startedAt else { return nil }
                elapsed = date.timeIntervalSince(startedAt)
            } else {
                elapsed = now.timeIntervalSince(date)
            }
            kind = instantKind
        }
        guard elapsed >= -300, elapsed <= 86_400 else { return nil }
        return BathTimeReading(
            elapsedSeconds: max(0, elapsed), kind: kind)
    }

    private static func classifyBathTime(raw: Any?, now: Date)
        -> BathTimeValue? {
        if let text = raw as? String {
            let trimmed = text.trimmingCharacters(
                in: .whitespacesAndNewlines)
            guard !trimmed.isEmpty else { return nil }
            if let duration = durationStringSeconds(trimmed) {
                return .duration(seconds: duration, kind: "时长字符串")
            }
            if let number = Double(trimmed) {
                return classifyBathNumber(number, now: now)
            }
            if trimmed.lowercased().hasPrefix("0x"),
               let hex = Int64(trimmed.dropFirst(2), radix: 16) {
                return classifyBathNumber(Double(hex), now: now)
            }
            if let date = bathDateString(trimmed) {
                return .instant(date, kind: "日期字符串")
            }
            return nil
        }
        if let number = raw as? NSNumber {
            return classifyBathNumber(number.doubleValue, now: now)
        }
        return nil
    }

    private static func classifyBathNumber(_ value: Double, now: Date)
        -> BathTimeValue? {
        guard value.isFinite, value >= 0 else { return nil }
        if value <= 86_400 {
            return .duration(seconds: value, kind: "时长秒")
        }
        if value <= 86_400_000 {
            return .duration(seconds: value / 1000, kind: "时长毫秒")
        }
        // 紧凑日期 yyyyMMddHHmmss（14 位，如 20261221221000）。
        if value >= 20_000_000_000_000, value < 21_000_000_000_000,
           let date = bathDateString(String(Int64(value))) {
            return .instant(date, kind: "紧凑日期")
        }
        let nowSeconds = now.timeIntervalSince1970
        // 起点最多 24 小时前、结束时刻不晚于现在 5 分钟（时钟偏差）。
        for (divisor, kind) in [(1.0, "Unix秒"), (1_000.0, "Unix毫秒"),
                                (1_000_000.0, "Unix微秒")] {
            let seconds = value / divisor
            if seconds >= nowSeconds - 86_400,
               seconds <= nowSeconds + 300 {
                return .instant(
                    Date(timeIntervalSince1970: seconds), kind: kind)
            }
        }
        return nil
    }

    /// "HH:mm:ss" / "mm:ss" / "X分Y秒" / "X小时Y分Z秒" → 秒。
    private static func durationStringSeconds(_ text: String) -> Double? {
        if text.contains(":") {
            let parts = text.split(separator: ":").map(String.init)
            guard parts.count == 2 || parts.count == 3,
                  parts.allSatisfy({ Double($0) != nil }) else {
                return nil
            }
            let numbers = parts.compactMap { Double($0) }
            return numbers.count == 3
                ? numbers[0] * 3600 + numbers[1] * 60 + numbers[2]
                : numbers[0] * 60 + numbers[1]
        }
        if text.contains("分") || text.contains("秒")
            || text.contains("小时") {
            var total = 0.0
            var matched = false
            for (unit, factor) in [("小时", 3600.0), ("分", 60.0),
                                   ("秒", 1.0)] {
                guard let range = text.range(of: unit) else { continue }
                let before = text[..<range.lowerBound]
                var digitChars: [Character] = []
                for ch in before.reversed() {
                    if ch.isNumber || ch == "." {
                        digitChars.append(ch)
                    } else {
                        break
                    }
                }
                if let number = Double(String(digitChars.reversed())) {
                    total += number * factor
                    matched = true
                }
            }
            return matched ? total : nil
        }
        return nil
    }

    private static func bathDateString(_ text: String) -> Date? {
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.timeZone = TimeZone(identifier: "Asia/Shanghai")
            ?? .current
        for format in ["yyyy-MM-dd HH:mm:ss", "yyyy/MM/dd HH:mm:ss",
                       "yyyy-MM-dd'T'HH:mm:ss", "yyyyMMddHHmmss"] {
            formatter.dateFormat = format
            if let date = formatter.date(from: text) { return date }
        }
        return nil
    }

    /// 原始字段值的日志描述：类型 + 原值。长数字按千分位分组，
    /// 避免被 AppLog 中央脱敏的「13 位以上数字串」规则误隐藏
    /// （时间字段不是凭据，下次核对必须能看到原值）。
    private static func rawTimeFieldDescription(_ raw: Any?) -> String {
        guard let raw else { return "缺失" }
        if let text = raw as? String {
            return "字符串\"\(groupedDigits(text))\""
        }
        if let number = raw as? NSNumber {
            let value = number.doubleValue
            let plain = value == value.rounded()
                && abs(value) < 1e15
                ? String(Int64(value)) : String(value)
            return "数字\(groupedDigits(plain))"
        }
        if let dict = raw as? [String: Any] {
            return "对象(键:\(dict.keys.sorted().joined(separator: ",")))"
        }
        if let list = raw as? [Any] {
            return "数组(\(list.count)项)"
        }
        return "其它类型"
    }

    private static func groupedDigits(_ text: String) -> String {
        let isAllDigits = !text.isEmpty
            && text.allSatisfy { $0.isNumber }
        guard isAllDigits, text.count > 4 else { return text }
        var result = ""
        for (index, ch) in text.reversed().enumerated() {
            if index > 0, index % 3 == 0 { result = "," + result }
            result = String(ch) + result
        }
        return result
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
            log("复用系统已连接设备 \(existing.name ?? "")")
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
            log("扫描到设备 \(found.name ?? "")")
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

    /// 写帧并等指定 type 应答。超时只计「帧写完 → 终端应答到达」，
    /// 下单/GetOrderno 出帧等 HTTP 不在计时内；杂帧（保活应答等）
    /// 丢弃且其解帧耗时不吃超时预算（总延长上限 5 秒）。
    /// quiet=true 用于使用中轮询，常规成功不刷诊断日志。
    private func exchange(label: String, frameHex: String,
                          expectedType: Int, gen: Int, timeout: Double,
                          quiet: Bool = false)
        async throws -> [String: Any] {
        guard let deps else { throw BathError.cancelled }
        try check(gen)
        if exchangeActive {
            log("\(label) exchange 与上一命令重叠（上一应答可能被抢）")
        }
        exchangeActive = true
        expectingFrames = true
        queuedFrames = []
        // 先登记等待器再写帧，避免终端应答太快被当成无主通知丢掉。
        var box = WaiterBox<Data>()
        frameWaiter = box
        defer {
            if gen == generation {
                exchangeActive = false
                expectingFrames = false
                if !queuedFrames.isEmpty {
                    log("\(label) 结束时丢弃排队杂帧 \(queuedFrames.count) 个")
                }
                queuedFrames = []
                if frameWaiter === box { frameWaiter = nil }
            }
        }
        do {
            _ = try await writeFrame(
                frameHex, label: label, gen: gen, skipIfBusy: false,
                quiet: quiet)
        } catch {
            box.resume(throwing: BathError.cancelled)
            throw error
        }
        if !quiet {
            log("\(label) 已写帧，等待 type=\(expectedType) 应答（超时 \(Int(timeout)) 秒）")
        }
        var deadline = Date().addingTimeInterval(timeout)
        var extensionBudget = 5.0
        var lastNotiError: Error?
        while true {
            let frameData: Data
            if !queuedFrames.isEmpty {
                frameData = queuedFrames.removeFirst()
            } else {
                let remaining = deadline.timeIntervalSinceNow
                guard remaining > 0 else {
                    log("\(label) 等 type=\(expectedType) 超时 组包缓冲=\(rxBuffer.count)字节")
                    if let lastNotiError { throw lastNotiError }
                    throw BathError.terminalTimeout
                }
                scheduleTimeout(
                    box, seconds: remaining,
                    error: BathError.terminalTimeout)
                do {
                    frameData = try await box.wait()
                } catch let error as BathError
                    where error.isTerminalTimeout {
                    log("\(label) 等 type=\(expectedType) 超时 组包缓冲=\(rxBuffer.count)字节")
                    if let lastNotiError { throw lastNotiError }
                    throw error
                }
            }
            try check(gen)
            let notiStarted = Date()
            let res: [String: Any]
            do {
                res = try await deps.client.bathNotiResult(
                    dataHex: Self.hexString(frameData), r1: r1, r2: r2)
            } catch {
                if error.isCancellationSignal { throw error }
                // 杂帧解帧失败不误杀本命令：记日志、延长预算、继续等；
                // 若最终超时，把这个解帧错误报出去而非笼统超时。
                logError("\(label) GetNotiResult（帧长\(frameData.count)字节）",
                         error)
                lastNotiError = error
                let spent = Date().timeIntervalSince(notiStarted) + 1
                let extend = min(spent, extensionBudget)
                extensionBudget -= extend
                deadline = deadline.addingTimeInterval(extend)
                box = WaiterBox<Data>()
                frameWaiter = box
                continue
            }
            try check(gen)
            let type = Self.intField(res, "type")
            let resultCode = Self.intField(res, "resultcode")
            if type == expectedType {
                if !quiet {
                    log("\(label) 应答 type=\(type) resultcode=\(resultCode) 帧长=\(frameData.count)字节")
                }
                return res
            }
            // 保活等其他应答混进来时丢弃，继续等本命令的应答；
            // 解帧耗时不计入等应答超时。
            log("\(label) 收到杂帧 type=\(type) resultcode=\(resultCode)，丢弃继续等 type=\(expectedType)")
            let spent = Date().timeIntervalSince(notiStarted) + 1
            let extend = min(spent, extensionBudget)
            extensionBudget -= extend
            deadline = deadline.addingTimeInterval(extend)
            box = WaiterBox<Data>()
            frameWaiter = box
        }
    }

    /// 写帧（串行化）：16 进制长度 ≤40 一次写入；更长按 32 字符切块，
    /// 每块加 4 字节头，间隔 100ms 依次写入。分包公式与文档逐字一致：
    /// "ff" + 整帧[14:16] + 总包数hex + 当前包序号hex（0 起）
    /// + 本包字节数hex(2位) + 本包数据，每包 20 字节 = 默认 MTU 载荷。
    /// skipIfBusy=true（保活）时写门被占直接跳过返回 false，不排队
    /// 挤到开阀帧后面；命令帧排队等写门，保证分包不交错。
    @discardableResult
    private func writeFrame(_ frameHex: String, label: String, gen: Int,
                            skipIfBusy: Bool, quiet: Bool = false)
        async throws -> Bool {
        guard let peripheral, let writeCharacteristic else {
            throw BathError.terminalDisconnected(
                "蓝牙连接已断开（写入时连接不存在），请重新连接")
        }
        let packets = try Self.writePackets(frameHex: frameHex)
        if skipIfBusy, writeGateBusy || exchangeActive {
            return false
        }
        let epoch = writeGateEpoch
        if writeGateBusy {
            let gateBox = WaiterBox<Void>()
            writeGateQueue.append(gateBox)
            try await gateBox.wait()
        } else {
            writeGateBusy = true
        }
        defer {
            if epoch == writeGateEpoch {
                if writeGateQueue.isEmpty {
                    writeGateBusy = false
                } else {
                    writeGateQueue.removeFirst().resume(returning: ())
                }
            }
        }
        guard gen == generation, peripheral.state == .connected else {
            throw BathError.terminalDisconnected(
                "蓝牙连接已断开（写入前连接已失效），请重新连接")
        }
        let props = writeCharacteristic.properties
        let type: CBCharacteristicWriteType =
            props.contains(.write) ? .withResponse : .withoutResponse
        if !quiet {
            log("\(label) 写帧 \(packets.count)包 包长=\(packets.map { String($0.count) }.joined(separator: ","))字节 写类型=\(type == .withResponse ? "withResponse" : "withoutResponse") 特征属性=\(props.rawValue) 最大写长=\(peripheral.maximumWriteValueLength(for: type))")
        }
        for (index, packet) in packets.enumerated() {
            if type == .withResponse {
                let box = WaiterBox<Void>()
                writeWaiter = box
                peripheral.writeValue(packet, for: writeCharacteristic,
                                      type: type)
                scheduleTimeout(box, seconds: 5,
                                error: BathError.message(
                                    "蓝牙写入失败（终端未确认写入），请靠近设备后重试"))
                do {
                    try await box.wait()
                } catch {
                    if writeWaiter === box { writeWaiter = nil }
                    logError("\(label) 写第\(index + 1)/\(packets.count)包",
                             error)
                    throw error
                }
                if writeWaiter === box { writeWaiter = nil }
            } else {
                // withoutResponse 写在 canSend=false 时会被系统静默丢弃，
                // 必须等到可发再写，等不到就明确报错而非假装写成功。
                var waited = 0
                while !peripheral.canSendWriteWithoutResponse, waited < 40 {
                    try await Task.sleep(nanoseconds: 50_000_000)
                    waited += 1
                }
                guard peripheral.canSendWriteWithoutResponse else {
                    log("\(label) 写第\(index + 1)/\(packets.count)包失败：withoutResponse 通道忙")
                    throw BathError.message(
                        "蓝牙写入失败，请靠近设备后重试")
                }
                peripheral.writeValue(packet, for: writeCharacteristic,
                                      type: type)
            }
            if index < packets.count - 1 {
                try await Task.sleep(nanoseconds: 100_000_000)
            }
        }
        return true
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
        // 总包数/序号各占 1 个 hex 位（文档公式），超过 15 包头会错位，
        // 宁可明确报错也不写坏帧给终端。
        guard chunks.count <= 15 else {
            throw BathError.message("服务器返回数据过长，无法发送，请稍后重试")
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
    /// 粘包/半包/噪声字节都在这里处理。长度字节语义已由认证应答
    /// （type=1 能正常解出）验证；半包卡住时 exchange 超时日志会带
    /// 组包缓冲字节数，便于判断是终端没应答还是组包没收齐。
    private func ingestNotification(_ data: Data) {
        lastNotificationAt = Date()
        rxBuffer.append(data)
        if rxBuffer.count > 512 {
            // 长度字节被噪声污染时缓冲会无限等下去，超限清掉重新对齐。
            log("通知组包缓冲超限（\(rxBuffer.count)字节），清空重新对齐")
            rxBuffer = Data()
            return
        }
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
        } else {
            // 空闲保活的应答等无主帧直接丢弃，不污染下一条命令；
            // 记一笔便于确认保活到底有没有应答帧。
            log("收到无主通知帧 帧长=\(frame.count)字节，已丢弃")
        }
    }

    /// 终端主动断开（didDisconnect 且非主动取消）：按阶段区分文案，
    /// 系统错误码进日志（7=外设断开等），不再一律「蓝牙连接已断开」。
    private func handleUnexpectedDisconnect(error: Error?) {
        guard phase == .connecting || phase == .connectedIdle
                || phase == .starting || phase == .using
                || phase == .ending else { return }
        let stage = phase
        let codeText = error.map {
            " 系统错误=\(($0 as NSError).domain)/\(($0 as NSError).code)"
        } ?? ""
        log("终端主动断开 phase=\(stage)\(codeText)")
        let openingValve = isOpeningValve
        cleanup()
        phase = .idle
        statusText = ""
        switch stage {
        case .using, .ending:
            errorMessage = "终端断开了蓝牙连接，用水记录会在下次连接时自动上传"
        case .starting:
            // 开阀帧已写入时不能断言未出水：终端可能已开阀。
            errorMessage = openingValve
                ? "开阀过程中终端断开了蓝牙连接：若已出水请重新连接查看使用状态"
                : "开阀前终端断开了蓝牙连接，未出水，请重新连接后重试"
        case .connecting:
            errorMessage = "连接过程中终端断开了蓝牙连接，请靠近设备后重试"
        default:
            errorMessage = "终端断开了蓝牙连接，请重新连接"
        }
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
            // unknown/resetting 是系统瞬态，不据此拆掉进行中的会话。
            if central.state == .poweredOff
                || central.state == .unauthorized
                || central.state == .unsupported,
               phase != .idle, phase != .finished {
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
            handleUnexpectedDisconnect(error: error)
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
            if error == nil, let writeCharacteristic,
               let notifyCharacteristic {
                log("特征发现 FF01属性=\(writeCharacteristic.properties.rawValue) FF02属性=\(notifyCharacteristic.properties.rawValue) 最大写长with=\(peripheral.maximumWriteValueLength(for: .withResponse)) without=\(peripheral.maximumWriteValueLength(for: .withoutResponse))")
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
            } else if let error {
                log("didWrite 失败 系统错误=\((error as NSError).domain)/\((error as NSError).code)")
                box?.resume(throwing: BathError.message(
                    "蓝牙写入失败（终端拒绝写入），请靠近设备后重试"))
            }
        }
    }
}
