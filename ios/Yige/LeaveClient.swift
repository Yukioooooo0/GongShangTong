import Foundation

/// 请假平台（banpai-stu）客户端。接口形状见 docs/leave-api.md。
/// 双重鉴权：登录下发的 JSESSIONID Cookie + 业务接口 POST 参数 jwt（2 小时有效）。
/// 密码/JWT/Cookie 不打日志；JWT 与 Cookie 只存内存，过期用 Keychain 里的账号密码重登。

enum LeaveError: LocalizedError {
    case noCredential
    case needPasswordChange
    /// 请求被取消（视图消失/重复刷新互相取消），内部信号，不展示给用户。
    case cancelled
    /// 会话/JWT 过期：内部先触发自动重登重试；重试后仍过期才展示，
    /// 文案必须是中文友好提示，绝不把内部标记露给用户。
    /// 关联值是服务端 msg（可空），用于重试失败后如实提示。
    case authExpired(String?)
    case server(String)
    /// 关联值是已映射好的中文文案（见 Error.networkFailureMessage），不含英文原文。
    case transport(String)
    case malformed(String)

    var errorDescription: String? {
        switch self {
        case .noCredential: return "还没有添加请假账号"
        case .needPasswordChange: return "请假平台要求先修改密码，请到网页端登录改密后再用"
        case .cancelled: return "请求已取消"
        case .authExpired(let msg):
            // 只透传服务端中文 msg；英文/内部标记（如 jwt 相关原文）不露。
            if let msg, msg != "参数丢失", msg.containsChineseCharacter {
                return msg
            }
            return "登录状态已过期，请重试一次"
        case .server(let msg):
            return msg.isEmpty ? "请求失败，请稍后重试" : msg
        case .transport(let s): return s
        case .malformed: return "服务器返回异常，请稍后重试"
        }
    }

    var isCancelled: Bool {
        if case .cancelled = self { return true }
        return false
    }

    var isAuthExpired: Bool {
        if case .authExpired = self { return true }
        return false
    }
}

struct LeaveStudent {
    var name: String
    var className: String
    var xqId: String
}

struct LeaveRecord: Identifiable {
    var id: String
    var type: Int           // 1 事假 / 2 病假
    var state: Int          // -1 审批中 / 0 待审批 / 1 已撤销 / 2 被驳回 / >=3 已通过
    var hours: Double?      // qjts 请假时长（小时）
    var gateType: Int       // 1 出校门 / 2 不出
    var applyTime: String
    var beginTime: String
    var endTime: String

    var typeText: String { type == 1 ? "事假" : "病假" }
    var isPending: Bool { state == -1 || state == 0 }
}

struct LeaveDetail {
    var submitter: String
    var state: Int
    var type: Int
    var gateType: Int
    var hours: Double?
    var phone: String
    var beginTime: String
    var endTime: String
    var applyTime: String
    var parentKnown: Int    // 1 是 / 2 否
    var parentPhone: String
    var reason: String
    var approver: String?
    var approveTime: String?

    var typeText: String { type == 1 ? "事假" : "病假" }
}

struct LeaveSubmission {
    var type: Int           // 1 事假 / 2 病假
    var gateType: Int       // 1 出校门 / 2 不出
    var phone: String
    var start: Date
    var end: Date
    var parentKnown: Int    // 1 是 / 2 否
    var parentPhone: String
    var note: String
}

/// 销假列表项（/eliminate/list）。id 为请假 id；
/// examinationstate（无下划线）null=待销假 / 0 待审批 / 1 已撤销 / 2 被驳回 / 3 已通过。
struct EliminateRecord: Identifiable {
    var id: String          // 请假 id（qjid）
    var state: Int?         // nil = 待销假
    var type: Int
    var hours: Double?
    var gateType: Int
    var applyTime: String
    var beginTime: String
    var endTime: String

    var typeText: String { type == 1 ? "事假" : "病假" }
    var isWaiting: Bool { state == nil }
    var stateText: String {
        switch state {
        case nil: return "待销假"
        case 0: return "销假待审批"
        case 1: return "销假已撤销"
        case 2: return "销假被驳回"
        default: return "已销假"
        }
    }
}

/// 销假详情（dxjInfo 待销假 / Info 已提交，字段名两套都容错接）。
struct EliminateDetail {
    var xjid: String?       // 销假 id（Info 返回，撤销/再次提交要用）
    var state: Int?         // zt：nil 待销假 / 0 待审批 / 1 已撤销 / 2 被驳回 / 3 已通过
    var submitter: String
    var type: Int
    var gateType: Int
    var hours: Double?
    var beginTime: String
    var endTime: String
    var applyTime: String
    var reason: String
    var approver: String?
    var approveTime: String?
}

final class LeaveClient {
    private let base = "http://221.176.144.130:9980/banpai-stu"
    private var jwt: String?
    private var jsessionId: String?
    private var loggedInStudentId: String?
    private var loginAt: Date?

    /// 不跟随重定向：会话失效时服务端 302 跳登录页，跟随过去会拿到登录页 HTML，
    /// 还可能把 POST 变成 GET；直接把 302 交回来按过期处理更干净。
    private final class NoRedirectDelegate: NSObject, URLSessionTaskDelegate {
        func urlSession(_ session: URLSession, task: URLSessionTask,
                        willPerformHTTPRedirection response: HTTPURLResponse,
                        newRequest request: URLRequest,
                        completionHandler: @escaping (URLRequest?) -> Void) {
            completionHandler(nil)
        }
    }
    private let redirectDelegate = NoRedirectDelegate()

    private lazy var session: URLSession = {
        let config = URLSessionConfiguration.ephemeral
        config.timeoutIntervalForRequest = 20
        // Cookie 手动管理（只认登录下发的 JSESSIONID），不用系统 Cookie 存储。
        config.httpCookieStorage = nil
        config.httpShouldSetCookies = false
        return URLSession(configuration: config, delegate: redirectDelegate,
                          delegateQueue: nil)
    }()

    // MARK: - 对外接口

    func studentInfo(credential: LeaveCredential) async throws -> LeaveStudent {
        let data = try await call("/login/stuinfo", params: [:], credential: credential)
        return LeaveStudent(
            name: Self.asString(data["name"]),
            className: Self.asString(data["bjmc"]),
            xqId: Self.asString(data["xqId"]))
    }

    func list(credential: LeaveCredential, xqId: String) async throws -> [LeaveRecord] {
        let res = try await callRaw("/leave/list", params: ["xqId": xqId],
                                    credential: credential)
        let items = res["data"] as? [[String: Any]] ?? []
        return items.map { item in
            LeaveRecord(
                id: Self.asString(item["id"]),
                type: Self.asInt(item["leave_type"]),
                state: Self.asInt(item["examination_state"]),
                hours: Self.asDouble(item["qjts"]),
                gateType: Self.asInt(item["gate_type"]),
                applyTime: Self.asString(item["applyTime"]),
                beginTime: Self.asString(item["beginTime"]),
                endTime: Self.asString(item["endTime"]))
        }
    }

    func detail(credential: LeaveCredential, id: String) async throws -> LeaveDetail {
        let data = try await call("/leave/info", params: ["id": id],
                                  credential: credential)
        let approver = Self.asString(data["shy"])
        let approveTime = Self.asString(data["shTime"])
        return LeaveDetail(
            submitter: Self.asString(data["tjr"]),
            state: Self.asInt(data["examination_state"]),
            type: Self.asInt(data["leave_type"]),
            gateType: Self.asInt(data["gate_type"]),
            hours: Self.asDouble(data["qjts"]),
            phone: Self.asString(data["phone"]),
            beginTime: Self.asString(data["beginTime"]),
            endTime: Self.asString(data["endTime"]),
            applyTime: Self.asString(data["applyTime"]),
            parentKnown: Self.asInt(data["parentKnown"]),
            parentPhone: Self.asString(data["parentPhone"]),
            reason: Self.asString(data["leave_reason"]),
            approver: approver.isEmpty ? nil : approver,
            approveTime: approveTime.isEmpty ? nil : approveTime)
    }

    func submit(credential: LeaveCredential, _ s: LeaveSubmission) async throws {
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX")
        f.dateFormat = "yyyy-MM-dd HH:mm:ss"
        _ = try await call("/leave/save", params: [
            "type": String(s.type),
            "gateType": String(s.gateType),
            "phone": s.phone,
            "startdate": f.string(from: s.start),
            "enddate": f.string(from: s.end),
            "parentKnown": String(s.parentKnown),
            "parentPhone": s.parentPhone,
            "note": s.note,
        ], credential: credential)
    }

    func revoke(credential: LeaveCredential, id: String) async throws {
        _ = try await call("/leave/revoke", params: ["id": id],
                           credential: credential)
    }

    // MARK: - 销假（/eliminate/*，形状见 docs/leave-api.md）

    func eliminateList(credential: LeaveCredential,
                       xqId: String) async throws -> [EliminateRecord] {
        let res = try await callRaw("/eliminate/list", params: ["xqId": xqId],
                                    credential: credential)
        let items = res["data"] as? [[String: Any]] ?? []
        return items.map { item in
            EliminateRecord(
                id: Self.asString(item["id"]),
                state: Self.asOptionalInt(item["examinationstate"]),
                type: Self.asInt(item["leave_type"]),
                hours: Self.asDouble(item["qjts"]),
                gateType: Self.asInt(item["gate_type"]),
                applyTime: Self.asString(item["applyTime"]),
                beginTime: Self.asString(item["beginTime"]),
                endTime: Self.asString(item["endTime"]))
        }
    }

    /// 待销假详情（提交销假前确认信息）。
    func eliminateWaitingDetail(credential: LeaveCredential,
                                id: String) async throws -> EliminateDetail {
        let data = try await call("/eliminate/dxjInfo", params: ["id": id],
                                  credential: credential)
        return Self.parseEliminateDetail(data)
    }

    /// 已提交销假的详情（含 xjid 与审批信息）。
    func eliminateDetail(credential: LeaveCredential,
                         id: String) async throws -> EliminateDetail {
        let data = try await call("/eliminate/Info", params: ["id": id],
                                  credential: credential)
        return Self.parseEliminateDetail(data)
    }

    /// 提交销假申请，qjid 为请假 id。
    func submitEliminate(credential: LeaveCredential, qjid: String) async throws {
        _ = try await call("/eliminate/save", params: ["qjid": qjid],
                           credential: credential)
    }

    /// 撤销销假审核（仅待审批），xjid 为销假 id。
    func revokeEliminate(credential: LeaveCredential, xjid: String) async throws {
        _ = try await call("/eliminate/revoke", params: ["xjid": xjid],
                           credential: credential)
    }

    /// 销假被驳回/已撤销后再次提交。
    func resubmitEliminate(credential: LeaveCredential,
                           xjid: String, qjid: String) async throws {
        _ = try await call("/eliminate/update",
                           params: ["xjid": xjid, "qjid": qjid],
                           credential: credential)
    }

    private static func parseEliminateDetail(_ data: [String: Any]) -> EliminateDetail {
        let xjid = asString(data["xjid"])
        let approver = asString(data["shy"])
        let approveTime = asString(data["shsj"]).isEmpty
            ? asString(data["shTime"]) : asString(data["shsj"])
        return EliminateDetail(
            xjid: xjid.isEmpty ? nil : xjid,
            state: asOptionalInt(data["zt"] ?? data["examinationstate"]),
            submitter: asString(data["tjr"]),
            type: asInt(data["qjlx"] ?? data["leave_type"]),
            gateType: asInt(data["gate_type"]),
            hours: asDouble(data["qjts"]),
            beginTime: asString(data["beginTime"]).isEmpty
                ? asString(data["kssj"]) : asString(data["beginTime"]),
            endTime: asString(data["endTime"]).isEmpty
                ? asString(data["jssj"]) : asString(data["endTime"]),
            applyTime: asString(data["tjTime"]).isEmpty
                ? asString(data["applyTime"]) : asString(data["tjTime"]),
            reason: asString(data["qjyy"]).isEmpty
                ? asString(data["leave_reason"]) : asString(data["qjyy"]),
            approver: approver.isEmpty ? nil : approver,
            approveTime: approveTime.isEmpty ? nil : approveTime)
    }

    // MARK: - 登录与鉴权

    /// 登录结果进全量日志（绝不记学号/密码/JWT/Cookie）。
    private func login(credential: LeaveCredential) async throws {
        do {
            try await performLogin(credential: credential)
            AppLog.shared.log(module: "请假", action: "登录", result: "成功")
        } catch {
            AppLog.shared.logError(module: "请假", action: "登录",
                                   error: error)
            throw error
        }
    }

    private func performLogin(credential: LeaveCredential) async throws {
        // 先清旧鉴权：重登失败或没下发新 Cookie 时，绝不能拿过期的旧 Cookie/JWT 重试。
        jwt = nil
        jsessionId = nil
        loggedInStudentId = nil
        loginAt = nil
        let res: [String: Any]
        let headers: [AnyHashable: Any]
        do {
            (res, headers) = try await post("/login/login", params: [
                "number": credential.studentId,
                "password": credential.password,
            ], withAuth: false)
        } catch let error as LeaveError where error.isAuthExpired {
            // 登录接口本身被跳登录页/返回非 JSON，对用户只说登录失败。
            throw LeaveError.server("请假平台登录失败，请稍后重试")
        }
        // Set-Cookie 头名大小写不保证，逐个键大小写不敏感地找。
        for (key, value) in headers {
            guard let name = key as? String,
                  name.lowercased() == "set-cookie",
                  let cookie = value as? String,
                  let parsed = Self.parseCookie(cookie, name: "JSESSIONID")
            else { continue }
            jsessionId = parsed
            break
        }
        let code = Self.asInt(res["code"])
        if code == 1001 {
            jwt = nil
            throw LeaveError.needPasswordChange
        }
        guard code == 200, let token = res["data"] as? String, !token.isEmpty else {
            jwt = nil
            let msg = Self.asString(res["msg"])
            // 登录接口 code 300 = 密码错误（见 docs/leave-api.md）。
            // 这是唯一需要用户介入的情况：提示去账号页更新保存的账号密码。
            if code == 300 || msg.contains("密码") || msg.contains("账号")
                || msg.contains("学号") {
                throw LeaveError.server(
                    "请假账号或密码不正确，请到首页右上角账号页更新")
            }
            throw LeaveError.server(msg.isEmpty ? "请假平台登录失败，请稍后重试" : msg)
        }
        jwt = token
        loggedInStudentId = credential.studentId
        loginAt = Date()
    }

    /// 业务调用：过期一律静默重登，用户无感。
    /// JWT 有效期 2 小时，超过 100 分钟主动重登；会话 Cookie 失效（302）或
    /// JWT 被拒（code 300 参数丢失等）时用保存的学号密码重登并重试原请求，
    /// 最多重登三次。只有密码本身错误时 login 才会把错误抛给用户。
    private func callRaw(_ path: String, params: [String: String],
                         credential: LeaveCredential) async throws -> [String: Any] {
        let jwtStale = loginAt.map { Date().timeIntervalSince($0) > 100 * 60 } ?? true
        if jwt == nil || loggedInStudentId != credential.studentId || jwtStale {
            try await login(credential: credential)
        }
        var relogins = 0
        while true {
            do {
                return try await businessCall(path, params: params)
            } catch let error as LeaveError where error.isAuthExpired {
                relogins += 1
                AppLog.shared.log(
                    module: "请假", action: "会话过期自动重登",
                    result: "第\(relogins)次 接口=\(path)")
                guard relogins <= 3 else { throw error }
                try? await Task.sleep(nanoseconds: 500_000_000)
                try await login(credential: credential)
            }
        }
    }

    /// 同 callRaw，但直接返回 data 对象（stuinfo/info/save/revoke 用）。
    private func call(_ path: String, params: [String: String],
                      credential: LeaveCredential) async throws -> [String: Any] {
        let res = try await callRaw(path, params: params, credential: credential)
        return res["data"] as? [String: Any] ?? [:]
    }

    private func businessCall(_ path: String,
                              params: [String: String]) async throws -> [String: Any] {
        var all = params
        all["jwt"] = jwt ?? ""
        let (res, _) = try await post(path, params: all, withAuth: true)
        let code = Self.asInt(res["code"])
        if code == 200 { return res }
        let msg = Self.asString(res["msg"])
        // JWT 过期/失效时服务端错误码未实测：参数丢失（300）与登录失效类文案都按过期处理，
        // 由上层重登重试；仍失败则以 authExpired 的中文文案提示（带服务端 msg）。
        if code == 300 || msg.contains("jwt") || msg.contains("登录")
            || msg.contains("失效") || msg.contains("过期") {
            throw LeaveError.authExpired(msg.isEmpty ? nil : msg)
        }
        throw LeaveError.server(msg.isEmpty ? "请求失败（\(code)）" : msg)
    }

    // MARK: - HTTP

    private func post(_ path: String, params: [String: String],
                      withAuth: Bool) async throws -> ([String: Any], [AnyHashable: Any]) {
        guard let url = URL(string: base + path) else {
            throw LeaveError.malformed("url")
        }
        var request = URLRequest(url: url)
        request.httpMethod = "POST"
        request.httpShouldHandleCookies = false
        request.setValue("application/x-www-form-urlencoded",
                         forHTTPHeaderField: "Content-Type")
        if withAuth, let jsessionId {
            request.setValue("JSESSIONID=\(jsessionId)", forHTTPHeaderField: "Cookie")
        }
        request.httpBody = Self.formEncode(params).data(using: .utf8)

        let data: Data
        let response: URLResponse
        do {
            (data, response) = try await session.data(for: request)
        } catch is CancellationError {
            throw LeaveError.cancelled
        } catch let error as URLError where error.code == .cancelled {
            throw LeaveError.cancelled
        } catch {
            throw LeaveError.transport(error.networkFailureMessage)
        }
        guard let http = response as? HTTPURLResponse else {
            throw LeaveError.malformed("response")
        }
        // 无会话 Cookie 时页面路由 302 跳登录页；业务接口出现 302 即会话失效。
        if http.statusCode == 302 || http.statusCode == 301 {
            throw LeaveError.authExpired(nil)
        }
        guard let obj = try? JSONSerialization.jsonObject(with: data),
              let dict = obj as? [String: Any] else {
            // 非 JSON 多半是被跳到登录页 HTML，按会话失效处理。
            throw LeaveError.authExpired(nil)
        }
        return (dict, http.allHeaderFields)
    }

    private static func formEncode(_ params: [String: String]) -> String {
        var allowed = CharacterSet.alphanumerics
        allowed.insert(charactersIn: "-._~")
        return params
            .sorted { $0.key < $1.key }
            .map { key, value in
                let k = key.addingPercentEncoding(withAllowedCharacters: allowed) ?? key
                let v = value.addingPercentEncoding(withAllowedCharacters: allowed) ?? value
                return "\(k)=\(v)"
            }
            .joined(separator: "&")
    }

    private static func parseCookie(_ header: String, name: String) -> String? {
        for part in header.split(separator: ";") {
            let pair = part.trimmingCharacters(in: .whitespaces)
            if pair.hasPrefix(name + "=") {
                return String(pair.dropFirst(name.count + 1))
            }
        }
        return nil
    }

    // MARK: - 字段类型容错（真实响应未实测，数字/字符串都接）

    static func asString(_ value: Any?) -> String {
        switch value {
        case let s as String: return s
        case let n as NSNumber: return n.stringValue
        default: return ""
        }
    }

    static func asInt(_ value: Any?) -> Int {
        switch value {
        case let n as NSNumber: return n.intValue
        case let s as String: return Int(s) ?? Int(Double(s) ?? 0)
        default: return 0
        }
    }

    /// null/缺失/空字符串返回 nil（销假 examinationstate 的 null=待销假靠这个区分）。
    static func asOptionalInt(_ value: Any?) -> Int? {
        switch value {
        case let n as NSNumber: return n.intValue
        case let s as String:
            let t = s.trimmingCharacters(in: .whitespaces)
            if t.isEmpty || t == "null" { return nil }
            return Int(t) ?? Int(Double(t) ?? 0)
        default: return nil
        }
    }

    static func asDouble(_ value: Any?) -> Double? {
        switch value {
        case let n as NSNumber: return n.doubleValue
        case let s as String: return Double(s)
        default: return nil
        }
    }
}
