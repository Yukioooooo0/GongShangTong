import Foundation

/// 完美校园账号（存 Keychain）。不含 idNo 等 PII。
struct Account: Codable {
    var mobile: String
    var deviceId: String
    var session: String
    var key: String
    var token: String
    var userid: Int
    var name: String
    var customerid: Int
    var school: String
    var cardNo: String
    var outid: String?
    // 校园卡第三方充值（登录响应 user 对象）：haveThirdPay 是否开通、
    // caskDesk 收银台模式（下单带 type:"4"）、type 卡类型（下单 idType）。
    // 全部可选：旧版本存下的账号没有这三个字段，解码不失败，
    // 缺失时由 AppState 静默重登补取。
    var haveThirdPay: Bool?
    var caskDesk: Bool?
    var rechargeIdType: Int?
}

/// 请假平台账号（存 Keychain，密码不回显、不打日志）。
struct LeaveCredential: Codable {
    var studentId: String
    var password: String
}

struct CardBalance {
    var mainFare: Double
    var subsidyFare: Double
    var total: Double { mainFare + subsidyFare }
    // 注意：lastFareDate 是后端刷新时间（约 60s 节流），不是消费时间，不展示（P1）。
}

// MARK: - 校园卡充值（第三方渠道，SY_CZ_NEW001 / SY_CZ002）

/// 第三方充值渠道（SY_CZ_NEW001 的 gateways 一行）。
/// name 用接口返回原样展示，不改名、不加后缀。
struct RechargeGateway: Identifiable, Equatable {
    var gatewayId: String
    var name: String
    var gatewayType: String
    var payType: String
    var isPrepay: Bool
    var popupFlag: Bool
    var iconURL: URL?

    var id: String { gatewayId + "|" + gatewayType }
}

/// 下单后打开付款的方式：H5 收银台链接，或自动提交的表单 HTML。
enum RechargePayTarget: Equatable {
    case url(URL)
    case html(String)
}

/// 一次下单的结果：付款目标 + 诊断字段名清单（只有字段名，
/// 不含签名全文/凭据，解析失败时供截图排查）。
struct RechargeOrder {
    var target: RechargePayTarget
    var diagnosticFields: [String]
}

/// 充值专属错误：关联值都是已写好的中文，可直接展示。
enum RechargeError: LocalizedError {
    /// 下单成功但没解析出收银台链接/表单。diagnostic 只有字段名清单。
    case noPayTarget(diagnostic: String)

    var errorDescription: String? {
        switch self {
        case .noPayTarget:
            return "订单已创建，但没能打开付款页面，请稍后重试；"
                + "如已扣款请勿重复充值，先下拉刷新核对余额"
        }
    }
}

struct Meter {
    var mac: String
    var name: String
    var remaining: Double   // odd：电表为剩余度数，水表为剩余吨数
    var todayUse: Double
    var price: Double
    var totalBuy: Double    // sumbuy
    var isNormal: Bool
    var week: [(date: String, use: Double)]
    var monthUse: Double?   // getusedetail 返回，字符串转数值（P3）

    /// 预计可用天数：按近 7 天平均用量估算，无数据返回 nil。
    var estimatedDays: Double? {
        let uses = week.map(\.use).filter { $0 > 0 }
        guard !uses.isEmpty else { return nil }
        let avg = uses.reduce(0, +) / Double(uses.count)
        guard avg > 0 else { return nil }
        return remaining / avg
    }
}

struct ElecData {
    var room: String        // roomfullname 原始四级格式 校区_楼栋_楼层_房间
    var roomShort: String {
        // 平原一卡通_海棠苑_6A2层_6A211房间 -> 海棠苑 6A211
        let parts = room.split(separator: "_").map(String.init)
        guard parts.count >= 4 else { return room }
        let roomName = parts[3].replacingOccurrences(of: "房间", with: "")
        return "\(parts[1]) \(roomName)"
    }
    var electricity: Meter?
    var roomWaterMeter: Meter?
}

struct WaterRecord {
    var time: String
    var place: String
    var liters: Double?     // 计时计费记录为 nil（P2）
    var fare: Double
    var seconds: Int
}

struct DrinkingWater {
    var month: String
    var todayLiters: Double
    var todayCount: Int
    var monthLiters: Double     // 仅按升计费记录之和（P2）
    var monthCount: Int
    var timedCount: Int         // 计时计费记录数（P2）
    var monthFare: Double
    var records: [WaterRecord]
}

// MARK: - 智慧用水 · 热水开阀（docs/hot-water-api.md）

/// 热水单次限额：金额单位分、时长单位分钟（zfbquerylimit limittype=2）。
struct HotWaterLimit: Equatable {
    var maxFareFen: Int
    var maxTimeMinutes: Int
    var isSet: Bool { maxFareFen > 0 && maxTimeMinutes > 0 }
    var fareYuanText: String { String(format: "¥%.2f", Double(maxFareFen) / 100) }
    /// 限额统一文案：首页折叠行、展开卡、开阀确认共用同一说法。
    var summaryText: String { "单次限额 \(fareYuanText) · 单次时长 \(maxTimeMinutes) 分钟" }
}

struct HotWaterInfo {
    var balance: Double         // zfbgetcustoddfare 的 oddfare，元
    var limit: HotWaterLimit
}

/// 一次开阀会话：termid/recno 后续轮询与关阀必带。
struct HotWaterSession: Codable, Equatable {
    var termid: String
    var recno: String
    var startOpdt: String       // 服务端开始时间字符串
    var startedAt: Date         // 本地计时起点
}

/// zfbgetcontroltermbyrecno 轮询状态。
struct HotWaterStatus {
    var opresult: String
    var opmsg: String
    var termStatus: String      // 1 使用中 / 0 空闲 / 2,4 异常 / 3 他人使用
    var endType: String         // "0" 未结束，非 "0" 已结束
    var startOpdt: String
    var currentOpdt: String

    /// 仍在用水：end_type == "0" 且 term_status == "1"。
    var isRunning: Bool { endType == "0" && termStatus == "1" }
}

// MARK: - 智慧用水 · 蓝牙洗浴（蓝牙水控）

/// 蓝牙洗浴单次限额：金额单位分、时长单位分钟。
/// 与在线热水不同，蓝牙限额只保存在手机本地（见 BluetoothBathManager），
/// 默认值来自平台 getWaterParam。
struct BathLimit: Equatable {
    var maxFareFen: Int
    var maxTimeMinutes: Int
    var isSet: Bool { maxFareFen > 0 && maxTimeMinutes > 0 }
    var fareYuanText: String { String(format: "¥%.2f", Double(maxFareFen) / 100) }
    var summaryText: String { "单次限额 \(fareYuanText) · 单次时长 \(maxTimeMinutes) 分钟" }
}

/// 平台已绑定的蓝牙水控终端（GetWaterTermList 的 rec 一行）。
struct BathDevice: Identifiable, Equatable {
    var platformId: String  // 平台记录 ID（EditWaterTerm 删除/改名用，可为空）
    /// SwiftUI 身份：平台 ID 可能为空/重复，拼终端码防 ForEach 身份冲突。
    var id: String { "\(platformId)|\(termName)" }
    var termName: String    // TERMNAME：设备显示的 6 位终端码，蓝牙广播名 BT<termName>
    var poscode: String     // POSCODE：终端编号（原样保留，连接后以 GetKey 应答为准）
    var memo: String        // MEMO：备注名，可为空

    var displayName: String {
        memo.isEmpty ? "终端码 \(termName)" : memo
    }
}

/// 蓝牙洗浴错误：关联值都是已写好的中文文案，可直接展示；
/// cancelled 是内部信号（用户取消连接/退出登录清理），不展示。
enum BathError: LocalizedError {
    case message(String)
    /// 等终端应答超时（连接可能还在，与「终端主动断开」区分展示）。
    case terminalTimeout
    /// 终端主动断开/写入时连接已不存在（关联值是带阶段的中文文案）。
    case terminalDisconnected(String)
    case cancelled

    var errorDescription: String? {
        switch self {
        case .message(let text): return text
        case .terminalTimeout:
            return "等待终端应答超时，请靠近设备后重试"
        case .terminalDisconnected(let text): return text
        case .cancelled: return "请求已取消"
        }
    }

    var isTerminalDisconnected: Bool {
        if case .terminalDisconnected = self { return true }
        return false
    }

    var isTerminalTimeout: Bool {
        if case .terminalTimeout = self { return true }
        return false
    }

    var isCancelled: Bool {
        if case .cancelled = self { return true }
        return false
    }
}

enum WanxiaoError: LocalizedError {
    case server(code: String, message: String)
    /// 关联值是已映射好的中文文案（见 Error.networkFailureMessage），不含英文原文。
    case transport(String)
    case malformed(String)
    /// 请求被取消（视图消失/重复刷新互相取消），内部信号，不展示给用户。
    case cancelled

    /// 登录失效（code 100600 通用失效码，或文案明说需重新登录）：
    /// 被其他设备顶掉、token 过期都走这里，App 据此落到未登录状态。
    var isAuthExpired: Bool {
        if case .server(let code, let message) = self {
            return code == "100600"
                || message.contains("登录失效")
                || message.contains("请重新登录")
        }
        return false
    }

    var errorDescription: String? {
        switch self {
        case .server(_, let message):
            // 失效文案服务端会带上次登录时间/设备型号/(code:N) 等内部信息，
            // 一律换成简洁中文；其他服务端文案也截掉「上次登录信息」尾巴。
            if isAuthExpired { return "登录已失效，请重新登录" }
            let cleaned = message
                .components(separatedBy: "，上次登录信息").first ?? message
            return cleaned.isEmpty ? "请求失败，请稍后重试" : cleaned
        case .transport(let s): return s
        case .malformed: return "服务器返回异常，请稍后重试"
        case .cancelled: return "请求已取消"
        }
    }

    var isCancelled: Bool {
        if case .cancelled = self { return true }
        return false
    }
}

// MARK: - 错误文案（全 App 统一出口）
//
// 规则：英文/内部标记绝不上屏。所有 catch 展示错误时只用 userFacingMessage，
// 不直接拼 error.localizedDescription（URLError/Crypto/JSON 错误原文都是英文）。

extension Error {
    /// 是否为「请求被取消」的内部信号：吞掉，不展示、不弹横幅。
    var isCancellationSignal: Bool {
        if self is CancellationError { return true }
        if let urlError = self as? URLError, urlError.code == .cancelled {
            return true
        }
        if let wanxiao = self as? WanxiaoError, wanxiao.isCancelled {
            return true
        }
        if let leave = self as? LeaveError, leave.isCancelled {
            return true
        }
        if let bath = self as? BathError, bath.isCancelled {
            return true
        }
        return false
    }

    /// 按 URLError code 映射的中文网络文案；非 URLError 给通用中文。
    var networkFailureMessage: String {
        guard let urlError = self as? URLError else {
            return "网络错误，请稍后重试"
        }
        switch urlError.code {
        case .timedOut:
            return "网络连接超时，请稍后重试"
        case .notConnectedToInternet:
            return "没有网络连接，请检查网络后重试"
        case .networkConnectionLost:
            return "网络连接已断开，请稍后重试"
        case .cannotConnectToHost, .cannotFindHost, .dnsLookupFailed:
            return "连不上服务器，请稍后重试"
        case .badServerResponse, .resourceUnavailable, .cannotLoadFromNetwork:
            return "服务器暂时不可用，请稍后重试"
        case .secureConnectionFailed, .serverCertificateUntrusted,
             .serverCertificateHasBadDate, .serverCertificateNotYetValid,
             .serverCertificateHasUnknownRoot, .clientCertificateRejected,
             .clientCertificateRequired:
            return "安全连接失败，请稍后重试"
        case .internationalRoamingOff, .callIsActive, .dataNotAllowed:
            return "当前网络不可用，请检查网络后重试"
        case .cancelled:
            return "请求已取消"
        default:
            return "网络错误，请稍后重试"
        }
    }

    /// 展示给用户的中文文案。取消信号返回 nil（调用方赋 nil 即不展示）；
    /// 服务端中文 msg 原样保留；不含中文的描述（英文原文/内部标记/空串）
    /// 一律换成通用中文，绝不露英文。
    var userFacingMessage: String? {
        if isCancellationSignal { return nil }
        if self is URLError { return networkFailureMessage }
        if let desc = (self as? LocalizedError)?.errorDescription,
           desc.containsChineseCharacter {
            return desc
        }
        return "操作失败，请稍后重试"
    }
}

extension String {
    var containsChineseCharacter: Bool {
        unicodeScalars.contains { (0x4E00...0x9FFF).contains($0.value) }
    }
}
