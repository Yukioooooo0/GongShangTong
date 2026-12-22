import Foundation

/// 完美校园（17wanxiao）客户端，移植自 quickstart_standalone.py 参考实现。
/// 三套后端：原生协议（余额）、智慧水电 H5（电表/水表）、饮用水 H5。
final class WanxiaoClient {
    static let root = "https://app.17wanxiao.com/campus/"
    static let uaApp = "Dalvik/2.1.0 (Linux; U; Android 12; SM-S9280 Build/0f99503.1)"
    static let uaH5 = "Mozilla/5.0 (Linux; Android 12; SM-S9280 Build/V417IR; wv) "
        + "AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/110.0.5481.154 "
        + "Mobile Safari/537.36 Wanxiao/5.8.9 Wmxy/5.8.37"
    static let xq = "https://xqh5.17wanxiao.com/smartWaterAndElectricityService"
    static let waterBase = "https://vwater.59wanmei.com/usewater"
    static let waterKey = Data("wanmeixiaoyuan11".utf8)

    private let http: URLSession
    private(set) var session: String?
    private(set) var key: String?

    init(session: String? = nil, key: String? = nil) {
        self.session = session
        self.key = key
        let config = URLSessionConfiguration.ephemeral
        config.httpCookieStorage = HTTPCookieStorage.shared
        config.httpShouldSetCookies = true
        self.http = URLSession(configuration: config)
    }

    // MARK: - JSON 工具（紧凑、UTF-8，等价 Python ensure_ascii=False）

    static func compactJSON(_ obj: Any) throws -> Data {
        try JSONSerialization.data(withJSONObject: obj, options: [])
    }

    static func parseJSON(_ data: Data) throws -> Any {
        try JSONSerialization.jsonObject(with: data, options: [])
    }

    static func asDict(_ value: Any?) -> [String: Any]? {
        if let dict = value as? [String: Any] { return dict }
        if let str = value as? String,
           let data = str.data(using: .utf8),
           let obj = try? parseJSON(data) {
            return obj as? [String: Any]
        }
        return nil
    }

    /// 字段可能是字符串或数字（P3），统一转 Double。
    static func asDouble(_ value: Any?) -> Double {
        if let n = value as? NSNumber { return n.doubleValue }
        if let s = value as? String { return Double(s) ?? 0 }
        return 0
    }

    static func asString(_ value: Any?) -> String {
        if let s = value as? String { return s }
        if let n = value as? NSNumber { return n.stringValue }
        return ""
    }

    /// 布尔字段可能是 Bool / 数字 / "true"/"false" 字符串（P3），
    /// 缺失或无法识别返回 nil（与明确的 false 区分）。
    static func asBool(_ value: Any?) -> Bool? {
        if let b = value as? Bool { return b }
        if let n = value as? NSNumber { return n.boolValue }
        if let s = value as? String {
            switch s.lowercased() {
            case "true", "1", "yes": return true
            case "false", "0", "no": return false
            default: return nil
            }
        }
        return nil
    }

    // MARK: - HTTP

    func request(_ urlString: String, method: String = "GET",
                         headers: [String: String] = [:],
                         body: Data? = nil) async throws -> (data: Data, finalURL: URL) {
        guard let url = URL(string: urlString) else {
            throw WanxiaoError.malformed("bad url")
        }
        var req = URLRequest(url: url)
        req.httpMethod = method
        req.httpBody = body
        req.timeoutInterval = 25
        for (k, v) in headers { req.setValue(v, forHTTPHeaderField: k) }
        do {
            let (data, response) = try await http.data(for: req)
            return (data, response.url ?? url)
        } catch is CancellationError {
            // 取消是内部信号（视图消失/重复刷新），不包成网络错误展示。
            throw WanxiaoError.cancelled
        } catch let error as URLError where error.code == .cancelled {
            throw WanxiaoError.cancelled
        } catch {
            throw WanxiaoError.transport(error.networkFailureMessage)
        }
    }

    func formBody(_ fields: [(String, String)]) -> Data {
        let encoded = fields.map { k, v in
            "\(k)=\(v.addingPercentEncoding(withAllowedCharacters: .alphanumerics.union(CharacterSet(charactersIn: "-._~"))) ?? v)"
        }.joined(separator: "&")
        return Data(encoded.utf8)
    }

    // MARK: - 原生协议

    func changeKey() async throws {
        let (privateKey, spki) = try YigeCrypto.generateRSAKeyPair()
        let payload = try Self.compactJSON(["key": spki.base64EncodedString()])
        let (data, _) = try await request(
            Self.root + "cam_iface46/exchangeSecretkey.action",
            method: "POST",
            headers: ["Content-Type": "application/text"],
            body: payload)
        let text = String(decoding: data, as: UTF8.self)
            .trimmingCharacters(in: .whitespacesAndNewlines)
        guard let cipher = Data(base64Encoded: text) else {
            throw WanxiaoError.malformed("exchangeSecretkey response")
        }
        let plain = try YigeCrypto.rsaDecrypt(cipher, privateKey: privateKey)
        guard let obj = try Self.parseJSON(plain) as? [String: Any],
              let session = obj["session"] as? String,
              let key = obj["key"] as? String else {
            throw WanxiaoError.malformed("exchangeSecretkey payload")
        }
        self.session = session
        self.key = key
    }

    /// 原生协议调用。失败响应是明文 JSON（无 data 字段，P5），先判断再解密。
    func call(_ method: String, plain: [String: Any]) async throws -> [String: Any] {
        guard let session, let key else { throw WanxiaoError.malformed("no session") }
        let plainData = try Self.compactJSON(plain)
        let cipher = try YigeCrypto.tripleDESEncrypt(plainData, key: key)
        let body = try Self.compactJSON([
            "session": session,
            "data": cipher.base64EncodedString(),
        ])
        let (data, _) = try await request(
            Self.root + method, method: "POST",
            headers: [
                "Content-Type": "application/text",
                "User-Agent": Self.uaApp,
                "campusSign": YigeCrypto.sha256Hex(body),
            ],
            body: body)
        guard let j = try Self.parseJSON(data) as? [String: Any] else {
            throw WanxiaoError.malformed("native response")
        }
        guard let dataField = j["data"] as? String else {
            // 明文响应（P5）：成功与失败都可能是明文（如 checkBeforeSend 的
            // 「手机号已经注册。」、发码成功提示），原样返回由调用方判成败，
            // 与 Python 参考实现一致，不要在这里抛错中断流程。
            return j
        }
        guard let cipherData = Data(base64Encoded: dataField) else {
            throw WanxiaoError.malformed("native data base64")
        }
        let decrypted = try YigeCrypto.tripleDESDecrypt(cipherData, key: key)
        guard var res = try Self.parseJSON(decrypted) as? [String: Any] else {
            throw WanxiaoError.malformed("native decrypted")
        }
        if let bodyDict = Self.asDict(res["body"]) {
            res["body"] = bodyDict
        }
        return res
    }

    // MARK: - 短信登录

    func sendSMSCode(mobile: String, deviceId: String) async throws {
        _ = try await call("cam_iface46/checkBeforeSendRegisterCode.action", plain: [
            "mobile": mobile,
            "requestMethod": "cam_iface46/checkBeforeSendRegisterCode.action",
        ])
        let res = try await call("cam_iface46/gainMatrixCaptcha543.action", plain: [
            "action": "registAndLogin",
            "confirm": false,
            "deviceId": deviceId,
            "mobile": mobile,
            "requestMethod": "cam_iface46/gainMatrixCaptcha543.action",
            "type": "sms",
        ])
        try Self.throwIfFailed(res)
    }

    func smsLogin(mobile: String, deviceId: String, code: String) async throws -> Account {
        let res = try await call("cam_iface46/registerUsersByTelAndLoginNew.action", plain: [
            "appCode": "M002",
            "deviceId": deviceId,
            "mobile": mobile,
            "netWork": "wifi",
            "qudao": "xiaomi",
            "requestMethod": "cam_iface46/registerUsersByTelAndLoginNew.action",
            "shebeixinghao": "e3q",
            "sms": code,
            "systemType": "android",
            "telephoneInfo": "12",
            "telephoneModel": "SM-S9280",
            "wanxiaoVersion": 1050837101,
        ])
        guard let u = res["user"] as? [String: Any] else {
            throw WanxiaoError.server(
                code: Self.asString(res["code_"]),
                message: Self.asString(res["message_"]))
        }
        let cardInfo = (u["bindEcardInfo"] as? [[String: Any]])?.first
        let cardNo = Self.asString(Self.asDict(cardInfo?["param"])?["cardNo"])
        let seat = Self.rechargeSeat(user: u, response: res)
        // 登录成功立即整体落盘由调用方完成（P6）；这里只组装账号。
        return Account(
            mobile: mobile,
            deviceId: deviceId,
            session: session ?? "",
            key: key ?? "",
            token: Self.asString(u["token"]),
            userid: Int(Self.asDouble(u["id"])),
            name: Self.asString(u["name"]),
            customerid: Int(Self.asDouble(u["customId"])),
            school: Self.asString(u["customName_"]),
            cardNo: cardNo,
            outid: nil,
            rechargeSeatEnabled: seat.enabled,
            rechargeSeatURL: seat.url)
    }

    /// token 静默重登（无需短信），结果进全量日志（不记 token/手机号）。
    func relogin(account: inout Account) async throws -> Bool {
        do {
            let ok = try await performRelogin(account: &account)
            AppLog.shared.log(
                module: "完美校园", action: "静默重登",
                result: ok ? "成功" : "未成功（服务端未返回账号）")
            return ok
        } catch {
            AppLog.shared.logError(
                module: "完美校园", action: "静默重登", error: error)
            throw error
        }
    }

    /// 100600 为通用登录失效（P4）。
    private func performRelogin(account: inout Account) async throws -> Bool {
        try await changeKey()
        let res = try await call("cam_iface46/loginnew.action", plain: [
            "appCode": "M002",
            "deviceId": account.deviceId,
            "netWork": "wifi",
            "qudao": "xiaomi",
            "requestMethod": "cam_iface46/loginnew.action",
            "shebeixinghao": "e3q",
            "systemType": "android",
            "telephoneInfo": "12",
            "telephoneModel": "SM-S9280",
            "token": account.token,
            "type": "3",
            "userId": String(account.userid),
            "userName": account.mobile,
            "wanxiaoVersion": 1050837101,
        ])
        guard let u = res["user"] as? [String: Any] else {
            // token 也失效（如被其他设备顶掉）：抛登录失效，
            // AppState 据此落到未登录状态等重新登录。
            let code = Self.asString(res["code_"])
            let message = Self.asString(res["message_"])
            if code == "100600" || message.contains("登录失效")
                || message.contains("请重新登录") {
                throw WanxiaoError.server(code: code, message: message)
            }
            return false
        }
        account.session = session ?? account.session
        account.key = key ?? account.key
        let newToken = Self.asString(u["token"])
        if !newToken.isEmpty { account.token = newToken }
        // 充值跳转入口随每次静默重登刷新（旧账号缺失时靠这里补齐）；
        // 本次没返回则保留旧值，始终没有时跳转用默认地址兜底。
        let seat = Self.rechargeSeat(user: u, response: res)
        if let enabled = seat.enabled {
            account.rechargeSeatEnabled = enabled
        }
        if let url = seat.url {
            account.rechargeSeatURL = url
        }
        return true
    }

    /// 登录响应里的充值跳转入口 goRechargeSeat {enabled, url}：
    /// 可能挂在 user 对象或响应顶层，两处都找；url 只认非空字符串。
    /// 缺失返回 (nil, nil)，跳转时用默认地址兜底并记全量日志。
    static func rechargeSeat(user: [String: Any],
                             response: [String: Any])
        -> (enabled: Bool?, url: String?) {
        guard let seat = asDict(user["goRechargeSeat"])
                ?? asDict(response["goRechargeSeat"]) else {
            return (nil, nil)
        }
        let url = asString(seat["url"])
            .trimmingCharacters(in: .whitespacesAndNewlines)
        return (asBool(seat["enabled"]), url.isEmpty ? nil : url)
    }

    private static func throwIfFailed(_ res: [String: Any]) throws {
        // code_ 成功为 int 0、失败为 string，统一转字符串比较（P5）。
        let code = asString(res["code_"])
        if !code.isEmpty && code != "0" {
            throw WanxiaoError.server(code: code, message: asString(res["message_"]))
        }
        if let result = res["result_"] as? Bool, !result {
            throw WanxiaoError.server(code: code, message: asString(res["message_"]))
        }
    }

    // MARK: - 校园卡余额

    /// servicenew.action 外层结构：data 与 dataValue 放同样内容。
    private func servicePlain(account: Account, service: String,
                              inner: [String: Any]) -> [String: Any] {
        [
            "appcode": "M002",
            "customerid": account.customerid,
            "data": inner,
            "dataValue": inner,
            "deviceId": account.deviceId,
            "name": account.name,
            "nfcEnable": false,
            "qudao": "xiaomi",
            "requestMethod": "service_iface46/servicenew.action",
            "screenHeight": 1920,
            "screenWidth": 1080,
            "service": service,
            "serviceData": service,
            "systemType": "android",
            "telphoneinfo": "12",
            "telphonemodel": "SM-S9280",
            "userid": account.userid,
            "versioncode": "1050837101",
            "versionname": "5.8.37",
        ]
    }

    private func balancePlain(account: Account) -> [String: Any] {
        servicePlain(account: account, service: "1001", inner: [
            "param": [String: Any](), "command": "S01004", "subAppId": "102",
        ])
    }

    /// 返回余额与 outid。body 含 idNo 明文 PII：不读取、不存储、不展示（P7）。
    func queryBalance(account: Account) async throws -> (balance: CardBalance, outid: String) {
        let res = try await call("service_iface46/servicenew.action",
                                 plain: balancePlain(account: account))
        guard let body = Self.asDict(res["body"]), body["mainFare"] != nil else {
            throw WanxiaoError.server(
                code: Self.asString(res["code_"]),
                message: Self.asString(res["message_"]))
        }
        let balance = CardBalance(
            mainFare: Self.asDouble(body["mainFare"]),
            subsidyFare: Self.asDouble(body["subsidyFare"]))
        return (balance, Self.asString(body["outid"]))
    }

    // MARK: - 智慧水电 H5

    /// key_from：ts 前/后 6 位 + 10 位 randomStr（与参考实现一致）。
    static func keyFrom(timestamp: String, random: String) -> Data {
        var n = 0
        for ch in timestamp {
            n = (10 * n + (ch.wholeNumberValue ?? 0)) % 8
        }
        let prefix = n % 2 == 1 ? String(timestamp.prefix(6)) : String(timestamp.suffix(6))
        return Data((prefix + random).utf8)
    }

    func fetchElec(account: Account) async throws -> ElecData {
        let authorize = "https://open.17wanxiao.com/api/authorize"
            + "?client_id=82505185e09042bc9cdb98eb2ede9b02&response_type=code"
            + "&redirect_uri=https%3A%2F%2Fxqh5.17wanxiao.com%2FsmartWaterAndElectricityService%2FOpenCampus%3Fnbapply%3D1"
            + "&versioncode=10543102&versionnum=1050837101"
            + "&customerId=\(account.customerid)&systemType=Android&UAinfo=wanxiao"
            + "&versioncode=10589101&token=\(account.session)"
        let h5Headers = [
            "User-Agent": Self.uaH5,
            "x-requested-with": "com.newcapec.mobile.ncp",
            "Origin": "https://xqh5.17wanxiao.com",
            "Referer": "https://xqh5.17wanxiao.com/userwaterelecmini/index.html",
        ]
        let (_, finalURL) = try await request(authorize, headers: h5Headers)
        // params 在 fragment 中，且含 %2B/%2F 需原样传、不可 unquote。
        let finalString = finalURL.absoluteString
        guard let range = finalString.range(of: "params=") else {
            throw WanxiaoError.malformed("authorize 无 params（session 可能已失效）")
        }
        let params = String(finalString[range.upperBound...].split(separator: "&").first ?? "")

        let (loginData, _) = try await request(
            Self.xq + "/loginCheck", method: "POST",
            headers: h5Headers.merging([
                "Content-Type": "application/x-www-form-urlencoded",
                "Accept": "*/*",
            ]) { _, new in new },
            body: formBody([("method", "loginCheck"), ("data", params)]))
        guard let loginJSON = try Self.parseJSON(loginData) as? [String: Any],
              let resultData = loginJSON["resultdata"] as? String,
              let cipher = Data(base64Encoded: resultData) else {
            throw WanxiaoError.malformed("loginCheck 响应")
        }
        let loginKey = Self.keyFrom(
            timestamp: Self.asString(loginJSON["timestamp"]),
            random: Self.asString(loginJSON["randomStr"]))
        let outerData = try YigeCrypto.aesECBDecrypt(cipher, key: loginKey)
        guard let outer = try Self.parseJSON(outerData) as? [String: Any],
              let body = Self.asDict(outer["body"]),
              let data = body["data"] as? [String: Any] else {
            throw WanxiaoError.malformed("loginCheck 解密")
        }
        let accountNum = Self.asString(data["outid"])
        let customerCode = Self.asString(data["customerCode"] ?? data["customerid"])
        let command = Self.asString(data["command"]).isEmpty
            ? "JBSWaterElecService" : Self.asString(data["command"])
        var jwt = cookieValue(name: "smartWaterAndElectricityToken") ?? ""

        func service(_ cmd: String, extra: [String: Any] = [:]) async throws -> [String: Any] {
            let ts = String(Int(Date().timeIntervalSince1970 * 1000))
            let alphabet = Array("0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ")
            let rnd = String((0..<10).map { _ in alphabet.randomElement()! })
            var param: [String: Any] = ["cmd": cmd, "account": accountNum, "timestamp": ts]
            for (k, v) in extra { param[k] = v }
            let inner: [String: Any] = [
                "param": String(decoding: try Self.compactJSON(param), as: UTF8.self),
                "customercode": customerCode,
                "method": cmd,
                "command": command,
            ]
            let jm = try YigeCrypto.aesECBEncrypt(
                try Self.compactJSON(inner),
                key: Self.keyFrom(timestamp: ts, random: rnd))
            let (respData, _) = try await request(
                Self.xq + "/SWAEEncryptServlet", method: "POST",
                headers: h5Headers.merging([
                    "Content-Type": "application/x-www-form-urlencoded",
                    "Authorization": jwt,
                    "Accept": "*/*",
                ]) { _, new in new },
                body: formBody([
                    ("jmData", jm.base64EncodedString()),
                    ("randomStr", rnd),
                    ("timestamp", ts),
                    ("method", cmd),
                ]))
            if let newJWT = cookieValue(name: "smartWaterAndElectricityToken") {
                jwt = newJWT
            }
            guard let jr = try Self.parseJSON(respData) as? [String: Any],
                  let jmData = jr["jmData"] as? String,
                  let respCipher = Data(base64Encoded: jmData) else {
                throw WanxiaoError.malformed("SWAE \(cmd) 响应")
            }
            let respKey = Self.keyFrom(
                timestamp: Self.asString(jr["timestamp"]),
                random: Self.asString(jr["randomStr"]))
            let outData = try YigeCrypto.aesECBDecrypt(respCipher, key: respKey)
            guard let out = try Self.parseJSON(outData) as? [String: Any] else {
                throw WanxiaoError.malformed("SWAE \(cmd) 解密")
            }
            if let token = out["jwtToken"] as? String, !token.isEmpty { jwt = token }
            // JWT 失效时 result_ 为字符串 "false"（P3），不能按布尔判断。
            if Self.asString(out["result_"]) == "false" {
                throw WanxiaoError.server(
                    code: Self.asString(out["code_"]),
                    message: Self.asString(out["message_"]))
            }
            return Self.asDict(out["body"]) ?? [:]
        }

        let bindRoom = try await service("getbindroom")
        guard let roomverify = bindRoom["roomverify"] as? String, !roomverify.isEmpty else {
            throw WanxiaoError.malformed("getbindroom 无 roomverify")
        }
        let index = try await service("h5_getstuindexpage", extra: ["roomverify": roomverify])
        let mods = index["modlist"] as? [[String: Any]] ?? []

        func pick(_ type: String) -> Meter? {
            // modlist 的 bussnesstype（双 s）是整数 0/1（P3）。
            guard let m = mods.first(where: { Self.asString($0["bussnesstype"]) == type }) else {
                return nil
            }
            let week = (m["weekuselist"] as? [[String: Any]] ?? []).map {
                (date: Self.asString($0["date"]), use: Self.asDouble($0["use"]))
            }
            return Meter(
                mac: Self.asString(m["mac"]),
                name: Self.asString(m["devicename"]),
                remaining: Self.asDouble(m["odd"]),
                todayUse: Self.asDouble(m["todayuse"]),
                price: Self.asDouble(m["price"]),   // price 是字符串（P3）
                totalBuy: Self.asDouble(m["sumbuy"]),
                isNormal: Self.asString(m["status"]) == "1",
                week: week,
                monthUse: nil)
        }

        var elec = ElecData(
            room: Self.asString(index["roomfullname"] ?? bindRoom["roomfullname"]),
            electricity: pick("0"),
            roomWaterMeter: pick("1"))

        // 本月用量（getusedetail 入参 businesstype 单 s、字符串，P3）
        for (type, isElec) in [("0", true), ("1", false)] {
            if let detail = try? await service(
                "getusedetail",
                extra: ["businesstype": type, "roomverify": roomverify]) {
                let monthUse = Self.asDouble(detail["monthuse"])  // 字符串（P3）
                if isElec { elec.electricity?.monthUse = monthUse }
                else { elec.roomWaterMeter?.monthUse = monthUse }
            }
        }
        return elec
    }

    private func cookieValue(name: String) -> String? {
        HTTPCookieStorage.shared.cookies?.first { $0.name == name }?.value
    }

    // MARK: - 智慧用水 H5（饮用水记录 + 热水开阀共用通道）

    /// entrance 换到的 H5 票据：outid/source/uuid，JSESSIONID 在共享 Cookie 存储里。
    /// customerCode/customerId 是蓝牙洗浴 GetKey 等命令要的标识：
    /// entrance 跳转 query 里有就原样带出，没有时由蓝牙层用账号信息兜底
    /// （customer_code 用学校 customId，customerid 用 outid 学号）。
    struct WaterH5Context {
        var outid: String
        var source: String
        var uuid: String
        var customerCode: String = ""
        var customerId: String = ""
    }

    static let waterH5Headers = [
        "User-Agent": uaH5,
        "systemtype": "Android",
        "uainfo": "wanxiao",
        "versioncode": "10589101",
        "versionnum": "1050837101",
        "x-requested-with": "com.newcapec.mobile.ncp",
    ]

    func waterContext(account: Account) async throws -> WaterH5Context {
        let entrance = Self.waterBase + "/api/use-water/entrance"
            + "?source=wx&tVer=20260918&versionnum=1050837101"
            + "&customerId=\(account.customerid)&systemType=Android&UAinfo=wanxiao"
            + "&versioncode=10589101&token=\(account.session)"
        let (_, finalURL) = try await request(entrance, headers: Self.waterH5Headers)
        let query = URLComponents(url: finalURL, resolvingAgainstBaseURL: false)?
            .queryItems ?? []
        func q(_ name: String) -> String {
            query.first { $0.name == name }?.value ?? ""
        }
        let outid = q("outid")
        let source = q("source").isEmpty ? "wx" : q("source")
        var uu = q("uuid")
        if uu.isEmpty { uu = q("customerCode") }
        if uu.isEmpty { uu = UUID().uuidString.lowercased() }
        guard !outid.isEmpty else {
            throw WanxiaoError.malformed("智慧用水 entrance 无 outid（session 可能已失效）")
        }
        var customerCode = q("customerCode")
        if customerCode.isEmpty { customerCode = q("customer_code") }
        var customerId = q("customerid")
        if customerId.isEmpty { customerId = q("customerId") }
        return WaterH5Context(outid: outid, source: source, uuid: uu,
                              customerCode: customerCode,
                              customerId: customerId)
    }

    /// WXInvokFront 公共调用：encrypt 头 = AES-ECB("uuid-13位毫秒")。
    func waterInvoke(_ ctx: WaterH5Context, cmd: String,
                     extra: [String: Any]) async throws -> [String: Any] {
        let ts = String(Int(Date().timeIntervalSince1970 * 1000))
        let enc = try YigeCrypto.aesECBEncrypt(
            Data("\(ctx.uuid)-\(ts)".utf8), key: Self.waterKey)
        var param: [String: Any] = [
            "cmd": cmd, "ver": "2.0", "source": ctx.source, "outid": ctx.outid,
        ]
        for (k, v) in extra { param[k] = v }
        let (data, _) = try await request(
            Self.waterBase + "/api/use/water/h5/WXInvokFront/",
            method: "POST",
            headers: Self.waterH5Headers.merging([
                "encrypt": enc.base64EncodedString(),
                "timestamp": ts,
                "uuid": ctx.uuid,
                "Content-Type": "application/x-www-form-urlencoded;charset=UTF-8",
                "Origin": "https://xqh5.17wanxiao.com",
                "Referer": "https://xqh5.17wanxiao.com/",
            ]) { _, new in new },
            body: formBody([
                ("param", String(decoding: try Self.compactJSON(param), as: UTF8.self)),
                ("source", ctx.source),
            ]))
        guard let jj = try Self.parseJSON(data) as? [String: Any] else {
            throw WanxiaoError.malformed("WXInvokFront 响应")
        }
        // 业务结果可能在字符串化的 body 里。
        return Self.asDict(jj["body"]) ?? jj
    }

    /// zfb* 命令的 param.timestamp 必须是 14 位 YYYYMMDDHHMMSS，
    /// 12 位会返回运行时异常（hot-water-api.md 2.3）。
    static func ts14() -> String {
        let f = DateFormatter()
        f.dateFormat = "yyyyMMddHHmmss"
        f.locale = Locale(identifier: "en_US_POSIX")
        return f.string(from: Date())
    }

    func fetchDrinkingWater(account: Account) async throws -> DrinkingWater {
        let ctx = try await waterContext(account: account)
        let outid = ctx.outid
        func invoke(_ cmd: String, extra: [String: Any]) async throws -> [String: Any] {
            try await waterInvoke(ctx, cmd: cmd, extra: extra)
        }

        let monthFormatter = DateFormatter()
        monthFormatter.dateFormat = "yyyy-MM"
        let month = monthFormatter.string(from: Date())
        let tsFormatter = DateFormatter()
        tsFormatter.dateFormat = "yyMMddHHmmss"

        var rawRecords: [[String: Any]] = []
        var totalFare = 0.0
        var page = 1
        while page <= 20 {
            let res = try await invoke("getwaterconsume", extra: [
                "page_index": page,
                "month": month,
                "page_rows": 50,
                "outid": outid,
                "timestamp": tsFormatter.string(from: Date()),
            ])
            guard Self.asString(res["result"]) == "0" else {
                throw WanxiaoError.server(
                    code: Self.asString(res["result"]),
                    message: Self.asString(res["message"]))
            }
            let d = res["data"] as? [String: Any] ?? [:]
            let batch = d["data"] as? [[String: Any]] ?? []
            rawRecords.append(contentsOf: batch)
            totalFare = Self.asDouble(d["totalfare"])
            let total = Int(Self.asDouble(d["totalcount"]))
            if batch.isEmpty || rawRecords.count >= total { break }
            page += 1
        }

        // P2：sum_use 单位不固定（升/分钟），sum_time 可能是复合形式。
        // 带「升」后缀的数值实际以 0.1 升为单位，须 ÷10 才是升。证据链
        // （v2.2.md 实测 + 2026-12-21 真机数据）：
        // - 样例 6.6「升」/¥0.08，会话 00:30:23→00:31:25（62 秒）：
        //   ÷10 后 0.66 升、¥0.12/升、流速 0.64 升/分钟，均合理；
        //   ÷100 后 ¥1.21/升，远超校园开水价（约 ¥0.07–0.4/升）。
        // - 计时记录 7 分 14 秒/¥0.95 即 ¥0.131/分钟：按 ÷10 单价
        //   ¥0.12–0.17/升反推流速 0.8–1.1 升/分钟，与饮水台标准
        //   流速 0.8–1.2 升/分钟吻合；÷100 反推仅 0.1 升/分钟，不成立。
        // - 本月计量记录均值约 1.09 升/次（÷10），符合接一壶/一瓶水；
        //   ÷100 仅 109 毫升/次，不成立。
        // 今日升数偏大通常是多次接水累加，
        // 不是换算问题；跨零点结束的会话按 end_opdt 计入结束日。
        // 翻页按 recno 去重（P2），防重复页把今日/本月算大。
        var seenRecno = Set<String>()
        let deduped = rawRecords.filter { x in
            let recno = Self.asString(x["recno"])
            return recno.isEmpty || seenRecno.insert(recno).inserted
        }
        let records: [WaterRecord] = deduped.map { x in
            let sumUse = Self.asString(x["sum_use"])
            let liters: Double? = sumUse.hasSuffix("升")
                ? Double(sumUse.dropLast()).map { $0 / 10 } : nil
            return WaterRecord(
                time: Self.asString(x["end_opdt"] ?? x["start_opdt"]),
                place: Self.asString(x["modname"]),
                liters: liters,
                fare: Self.asDouble(x["opfare"]),
                seconds: Self.parseDuration(Self.asString(x["sum_time"])))
        }
        let todayFormatter = DateFormatter()
        todayFormatter.dateFormat = "yyyy-MM-dd"
        let today = todayFormatter.string(from: Date())
        let todayRecords = records.filter { $0.time.hasPrefix(today) }
        return DrinkingWater(
            month: month,
            todayLiters: todayRecords.compactMap(\.liters).reduce(0, +),
            todayCount: todayRecords.count,
            monthLiters: records.compactMap(\.liters).reduce(0, +),
            monthCount: records.count,
            timedCount: records.filter { $0.liters == nil }.count,
            monthFare: totalFare > 0 ? totalFare : records.map(\.fare).reduce(0, +),
            records: records)
    }

    // MARK: - 热水开阀（zfb*，limittype=2；真实出水扣费，勿在测试中调用）

    /// result 非 "0" 时抛服务端中文 message。
    private static func throwIfWaterFailed(_ res: [String: Any]) throws {
        let result = asString(res["result"])
        if !result.isEmpty && result != "0" {
            let message = asString(res["message"])
            throw WanxiaoError.server(
                code: result,
                message: message.isEmpty ? "请求失败，请稍后重试" : message)
        }
    }

    /// 卡余额 + 热水单次限额。
    func hotWaterInfo(_ ctx: WaterH5Context) async throws -> HotWaterInfo {
        let bal = try await waterInvoke(ctx, cmd: "zfbgetcustoddfare",
                                        extra: ["timestamp": Self.ts14()])
        try Self.throwIfWaterFailed(bal)
        let limitRes = try await waterInvoke(ctx, cmd: "zfbquerylimit", extra: [
            "limittype": 2, "timestamp": Self.ts14(),
        ])
        try Self.throwIfWaterFailed(limitRes)
        let d = limitRes["data"] as? [String: Any] ?? [:]
        return HotWaterInfo(
            balance: Self.asDouble(bal["oddfare"]),
            limit: HotWaterLimit(
                maxFareFen: Int(Self.asDouble(d["max_fare_limit"])),
                maxTimeMinutes: Int(Self.asDouble(d["max_time_limit"]))))
    }

    /// 保存热水限额（金额分、时长分钟）。
    func saveHotWaterLimit(_ ctx: WaterH5Context, limit: HotWaterLimit) async throws {
        let res = try await waterInvoke(ctx, cmd: "zfbsavelimit", extra: [
            "limittype": 2,
            "max_fare_limit": limit.maxFareFen,
            "max_time_limit": limit.maxTimeMinutes,
            "timestamp": Self.ts14(),
        ])
        try Self.throwIfWaterFailed(res)
    }

    /// opresult 判定（hot-water-api.md 4.3）：0 成功 / 2 处理中 /
    /// 9 他人使用 / 10 余额不足 / 其他失败看 opmsg。
    private static func valveError(opresult: String, opmsg: String,
                                   termStatus: String) -> WanxiaoError {
        switch opresult {
        case "9":
            return .server(code: opresult, message: "这台设备正被他人使用，请换一台空闲设备")
        case "10":
            return .server(code: opresult, message: "校园卡余额不足，请先充值")
        default:
            if !opmsg.isEmpty, opmsg.containsChineseCharacter {
                return .server(code: opresult, message: "开阀失败：\(opmsg)")
            }
            if termStatus == "2" || termStatus == "4" {
                return .server(code: opresult, message: "设备异常，请换一台设备或用完美校园蓝牙开阀")
            }
            if termStatus == "3" {
                return .server(code: opresult, message: "这台设备正被他人使用，请换一台空闲设备")
            }
            return .server(code: opresult, message: "开阀失败，请确认终端码后重试")
        }
    }

    private static func valveFields(_ res: [String: Any])
        -> (data: [String: Any], opresult: String, opmsg: String, termStatus: String) {
        let d = res["data"] as? [String: Any] ?? [:]
        // opresult/opmsg 可能在 data 里，也可能在顶层，两种都接。
        let opresult = asString(d["opresult"]).isEmpty
            ? asString(res["opresult"]) : asString(d["opresult"])
        let opmsg = asString(d["opmsg"]).isEmpty
            ? asString(res["opmsg"]) : asString(d["opmsg"])
        let termStatus = asString(d["term_status"]).isEmpty
            ? asString(res["term_status"]) : asString(d["term_status"])
        return (d, opresult, opmsg, termStatus)
    }

    /// 开阀：termcode（6 位终端码）与 qrContent（扫码内容最后一段）二选一。
    /// opresult=2 处理中时立即轮询确认；拿到 termid/recno 即返回会话，
    /// 使用中状态由调用方继续 5 秒轮询。
    func openHotWaterValve(_ ctx: WaterH5Context, termcode: String?,
                           qrContent: String?,
                           limit: HotWaterLimit) async throws -> HotWaterSession {
        var extra: [String: Any] = [
            "paycode": NSNull(),
            "max_fare_limit": limit.maxFareFen,
            "max_time_limit": limit.maxTimeMinutes,
            "scene": 1,
            "timestamp": Self.ts14(),
        ]
        let cmd: String
        if let termcode {
            cmd = "zfbtermcodeopenvalve"
            extra["termcode"] = termcode
        } else {
            cmd = "zfbscanopenvalve"
            extra["qrcontent"] = qrContent ?? ""
        }
        let res = try await waterInvoke(ctx, cmd: cmd, extra: extra)
        try Self.throwIfWaterFailed(res)
        let fields = Self.valveFields(res)
        let termid = Self.asString(fields.data["termid"])
        let recno = Self.asString(fields.data["recno"])
        switch fields.opresult {
        case "0":
            guard !termid.isEmpty, !recno.isEmpty else {
                throw WanxiaoError.malformed("开阀成功但无 termid/recno")
            }
            return HotWaterSession(
                termid: termid, recno: recno,
                startOpdt: Self.asString(fields.data["start_opdt"]),
                startedAt: Date())
        case "2":
            guard !termid.isEmpty, !recno.isEmpty else {
                throw Self.valveError(opresult: fields.opresult,
                                      opmsg: fields.opmsg,
                                      termStatus: fields.termStatus)
            }
            let session = HotWaterSession(
                termid: termid, recno: recno,
                startOpdt: Self.asString(fields.data["start_opdt"]),
                startedAt: Date())
            // 指令已下发：每秒轮询确认，直到 opresult=0 或 term_status=1；
            // 超时仍处理中也返回会话，交给使用中轮询继续确认。
            for _ in 0..<10 {
                try await Task.sleep(nanoseconds: 1_000_000_000)
                let status = try await pollHotWaterValve(ctx, session: session)
                if status.opresult == "0" || status.termStatus == "1" {
                    return session
                }
                if status.opresult == "9" || status.opresult == "10" {
                    throw Self.valveError(opresult: status.opresult,
                                          opmsg: status.opmsg,
                                          termStatus: status.termStatus)
                }
            }
            return session
        default:
            throw Self.valveError(opresult: fields.opresult,
                                  opmsg: fields.opmsg,
                                  termStatus: fields.termStatus)
        }
    }

    /// 轮询阀门/用水状态。withLimitType 时带 limittype=2（使用中轮询），
    /// 关阀确认轮询不带（hot-water-api.md 4.5）。
    func pollHotWaterValve(_ ctx: WaterH5Context, session: HotWaterSession,
                           withLimitType: Bool = true) async throws -> HotWaterStatus {
        var extra: [String: Any] = [
            "termid": session.termid,
            "recno": session.recno,
            "timestamp": Self.ts14(),
        ]
        if withLimitType { extra["limittype"] = 2 }
        let res = try await waterInvoke(ctx, cmd: "zfbgetcontroltermbyrecno",
                                        extra: extra)
        try Self.throwIfWaterFailed(res)
        let fields = Self.valveFields(res)
        return HotWaterStatus(
            opresult: fields.opresult,
            opmsg: fields.opmsg,
            termStatus: fields.termStatus,
            endType: Self.asString(fields.data["end_type"]),
            startOpdt: Self.asString(fields.data["start_opdt"]),
            currentOpdt: Self.asString(fields.data["current_opdt"]))
    }

    /// 关阀（结束用水）。opresult=2 时每秒轮询确认（不带 limittype），
    /// opresult=0 或 term_status=0 视为关阀完成。
    func closeHotWaterValve(_ ctx: WaterH5Context,
                            session: HotWaterSession) async throws {
        let res = try await waterInvoke(ctx, cmd: "zfbtermcodeclosevalve", extra: [
            "termid": session.termid,
            "recno": session.recno,
            "timestamp": Self.ts14(),
        ])
        let result = Self.asString(res["result"])
        if !result.isEmpty && result != "0" {
            let message = Self.asString(res["message"])
            throw WanxiaoError.server(
                code: result,
                message: message.isEmpty ? "关阀失败，请稍后再试" : "关阀失败：\(message)")
        }
        let fields = Self.valveFields(res)
        if fields.opresult == "0" || fields.termStatus == "0" { return }
        if fields.opresult == "2" {
            for _ in 0..<6 {
                try await Task.sleep(nanoseconds: 1_000_000_000)
                let status = try await pollHotWaterValve(
                    ctx, session: session, withLimitType: false)
                if status.opresult == "0" || status.termStatus == "0" {
                    return
                }
            }
        }
        throw WanxiaoError.server(code: fields.opresult,
                                  message: "关阀失败，请稍后再试")
    }

    /// 解析 "45秒" / "7分钟14秒" / "30分钟" 为秒（P2）。
    static func parseDuration(_ text: String) -> Int {
        var seconds = 0
        var number = ""
        var i = text.startIndex
        while i < text.endIndex {
            let ch = text[i]
            if ch.isNumber {
                number.append(ch)
            } else if text[i...].hasPrefix("分钟") {
                seconds += (Int(number) ?? 0) * 60
                number = ""
                i = text.index(i, offsetBy: 1)
            } else if ch == "秒" {
                seconds += Int(number) ?? 0
                number = ""
            }
            i = text.index(after: i)
        }
        return seconds
    }
}
