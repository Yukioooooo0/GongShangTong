import Foundation

/// 蓝牙洗浴（蓝牙水控）的 HTTP 部分，流程见接口文档《蓝牙洗浴接口说明》。
/// 两个通道：
/// - 业务命令走 WXInvokFront（与在线热水同一条 H5 通道，encrypt 头）；
/// - 蓝牙帧编解码走 blueInvokFront（无 encrypt 头，表单 method+param，
///   响应直接是 JSON）。云端只出帧/解帧，BLE 读写在 BluetoothBathManager。
extension WanxiaoClient {

    // MARK: - 参数小工具

    /// customerid 等标识：纯数字时按整数传（与 H5 里 parseInt 后的值一致），
    /// 非纯数字（学号带字母等）原样传字符串。
    static func idValue(_ raw: String) -> Any {
        if let number = Int64(raw) { return number }
        return raw
    }

    /// 16 进制字符串转整数（poscode/authenticationRandom 下单时用）。
    static func intFromHex(_ hex: String) -> Int64 {
        Int64(hex.trimmingCharacters(in: .whitespaces), radix: 16) ?? 0
    }

    /// 限额转 4 位 16 进制（GetOrderno 的 limitTime/limitMoney）。
    static func hex4(_ value: Int) -> String {
        // 4 位 hex 上限 0xFFFF：超限钳制，绝不生成超长 limit 字段写给终端。
        String(format: "%04x", min(max(0, value), 0xFFFF))
    }

    private static func retcode(_ res: [String: Any]) -> Int {
        Int(asDouble(res["retcode"]))
    }

    /// retmsg/message 里的中文原文；没有中文时给通用文案，绝不露英文/内部信息。
    private static func serverMessage(_ res: [String: Any],
                                      fallback: String) -> String {
        for key in ["retmsg", "message", "msg"] {
            let text = asString(res[key])
            if text.containsChineseCharacter { return text }
        }
        return fallback
    }

    // MARK: - 业务命令（WXInvokFront）

    /// 平台默认蓝牙限额 + 预留代扣标记（bluetooth_withhold/paycode，
    /// 代扣用户下单后跳过余额校验；字段不在响应里时按普通用户处理）。
    func bathDefaultLimit(_ ctx: WaterH5Context)
        async throws -> (limit: BathLimit, withhold: Bool) {
        let res = try await waterInvoke(ctx, cmd: "getWaterParam", extra: [:])
        let limit = BathLimit(
            maxFareFen: Int(Self.asDouble(res["water_maxopfare"])),
            maxTimeMinutes: Int(Self.asDouble(res["water_maxtime"])))
        guard limit.isSet else {
            throw WanxiaoError.server(
                code: Self.asString(res["retcode"]),
                message: Self.serverMessage(res, fallback: "获取洗浴限额失败，请稍后重试"))
        }
        let withhold = Self.asString(res["bluetooth_withhold"]) == "true"
            && Self.asString(res["bluetooth_paycode"]) == "9999"
        return (limit, withhold)
    }

    /// 已绑定终端列表。响应 {count, rec:[{TERMNAME,POSCODE,MEMO,ID}]}，
    /// 字段大小写/嵌套层级按防御式解析（body 已由 waterInvoke 解开一层）。
    func bathBoundDevices(_ ctx: WaterH5Context, customerid: String)
        async throws -> [BathDevice] {
        let res = try await waterInvoke(ctx, cmd: "GetWaterTermList", extra: [
            "customerid": Self.idValue(customerid),
            "timestamp": Int64(Date().timeIntervalSince1970 * 1000),
        ])
        let rows = (res["rec"] as? [[String: Any]])
            ?? ((res["data"] as? [String: Any])?["rec"] as? [[String: Any]])
            ?? (res["list"] as? [[String: Any]])
            ?? []
        if rows.isEmpty, Self.retcode(res) != 0, Self.retcode(res) != 100 {
            throw WanxiaoError.server(
                code: Self.asString(res["retcode"]),
                message: Self.serverMessage(res, fallback: "获取已绑定设备失败，请稍后重试"))
        }
        return rows.map { row in
            func field(_ keys: [String]) -> String {
                for key in keys {
                    let value = Self.asString(row[key])
                    if !value.isEmpty { return value }
                }
                return ""
            }
            return BathDevice(
                platformId: field(["ID", "id"]),
                termName: field(["TERMNAME", "termname", "termName"]),
                poscode: field(["POSCODE", "poscode"]),
                memo: field(["MEMO", "memo"]))
        }.filter { !$0.termName.isEmpty }
        // 平台偶发重复行会让列表身份冲突、删除删错行：按终端码去重留首行。
        .reduce(into: [BathDevice]()) { result, device in
            if !result.contains(where: { $0.termName == device.termName }) {
                result.append(device)
            }
        }
    }

    /// 绑定/删除终端（optype 0 绑定 / 2 删除）。返回 retcode：
    /// 100 成功，200 已存在；其他抛中文错误。
    @discardableResult
    func bathEditDevice(_ ctx: WaterH5Context, optype: Int,
                        poscode: Int64, customerid: String,
                        memo: String, id: String) async throws -> Int {
        let res = try await waterInvoke(ctx, cmd: "EditWaterTerm", extra: [
            "optype": optype,
            "poscode": poscode,
            "customerid": Self.idValue(customerid),
            "outid": ctx.outid,
            "memo": memo,
            "id": Self.idValue(id.isEmpty ? "0" : id),
            "timestamp": Int64(Date().timeIntervalSince1970 * 1000),
        ])
        let code = Self.retcode(res)
        guard code == 100 || code == 200 else {
            throw WanxiaoError.server(
                code: Self.asString(res["retcode"]),
                message: Self.serverMessage(
                    res, fallback: optype == 2 ? "删除设备失败，请稍后重试"
                                               : "绑定设备失败，请稍后重试"))
        }
        return code
    }

    /// 蓝牙开阀下单：拿 totermdata（给终端的下单数据）和 oddfare（余额，分）。
    /// 失败一律带「下单失败」前缀 + 服务端 retmsg，与蓝牙断开/开阀失败区分；
    /// retcode 一并返回供诊断日志记录（不含 totermdata 原文）。
    func bathWaterPayRequest(_ ctx: WaterH5Context, customerid: String,
                             poscodeHex: String,
                             authenticationRandomHex: String)
        async throws -> (orderData: String, balanceFen: Int, retcode: Int) {
        let now = Date()
        let stamp = DateFormatter()
        stamp.dateFormat = "yyyyMMddHHmmss"
        stamp.locale = Locale(identifier: "en_US_POSIX")
        let millis = Int(now.timeIntervalSince1970 * 1000) % 1000
        let random6 = String(format: "%06d", Int.random(in: 0..<1_000_000))
        let outTradeNo = stamp.string(from: now)
            + String(format: "%03d", millis) + poscodeHex + random6
        let opdtFormatter = DateFormatter()
        opdtFormatter.dateFormat = "yyyy-MM-dd HH:mm:ss"
        opdtFormatter.locale = Locale(identifier: "en_US_POSIX")
        let res = try await waterInvoke(ctx, cmd: "WaterPayRequest", extra: [
            "order_mode": "bluetoothwater",
            "customerid": Self.idValue(customerid),
            "acccode": 216,
            "scene_info": "蓝牙水控ant_mini",
            "out_trade_no": outTradeNo,
            "opdt": opdtFormatter.string(from: now),
            "poscode": Self.intFromHex(poscodeHex),
            "randomnum": Self.intFromHex(authenticationRandomHex),
        ])
        let code = Self.retcode(res)
        guard code == 100 else {
            let retmsg = Self.serverMessage(res, fallback: "")
            throw WanxiaoError.server(
                code: Self.asString(res["retcode"]),
                message: retmsg.isEmpty ? "下单失败，请重试"
                                        : "下单失败：\(retmsg)")
        }
        let orderData = Self.asString(res["totermdata"])
        guard !orderData.isEmpty else {
            throw WanxiaoError.server(
                code: Self.asString(res["retcode"]),
                message: "下单失败：服务器未返回开阀数据，请重试")
        }
        // oddfare 缺失时 asDouble 会给 0，误报「余额 0 请充值」；缺失按
        // 下单数据不完整处理。oddfare 单位分，字符串/数字都认。
        guard res["oddfare"] != nil else {
            throw WanxiaoError.server(
                code: Self.asString(res["retcode"]),
                message: "下单失败：服务器未返回余额，请重试")
        }
        return (orderData, Int(Self.asDouble(res["oddfare"]).rounded()), code)
    }

    /// 上传终端消费记录。retcode 100/300 视为成功，其他抛错。
    func bathWaterPayCommit(_ ctx: WaterH5Context, record: String) async throws {
        let res = try await waterInvoke(ctx, cmd: "WaterPayCommit", extra: [
            "bluetooth_data": record,
        ])
        let code = Self.retcode(res)
        guard code == 100 || code == 300 else {
            throw WanxiaoError.server(
                code: Self.asString(res["retcode"]),
                message: "服务器出现错误，请稍后重试")
        }
    }

    /// 用水异常上报（waterControlStatus 非 0 时）。失败不阻断结束流程，
    /// 调用方用 try? 吞掉即可。
    func bathUploadAlert(_ ctx: WaterH5Context, poscodeHex: String,
                         customerid: String, typeid: Int,
                         opdt: String, alertmsg: String) async throws {
        _ = try await waterInvoke(ctx, cmd: "uploadAlertMsg", extra: [
            "poscode": Self.intFromHex(poscodeHex),
            "customerid": Self.idValue(customerid),
            "typeid": typeid,
            "opdt": opdt,
            "title": "蓝牙水控上传异常",
            "alertmsg": alertmsg,
        ])
    }

    // MARK: - 蓝牙帧编解码（blueInvokFront，无 encrypt 头）

    /// 表单 method+param，param 是紧凑 JSON 且 cmd 与 method 相同。
    /// JSESSIONID 靠共享 Cookie 存储带上（entrance 时已种下）。
    func blueInvoke(method: String, extra: [String: Any])
        async throws -> [String: Any] {
        var param: [String: Any] = ["cmd": method]
        for (key, value) in extra { param[key] = value }
        let paramText = String(
            decoding: try Self.compactJSON(param), as: UTF8.self)
        let (data, _) = try await request(
            Self.waterBase + "/api/use/water/h5/blueInvokFront",
            method: "POST",
            headers: Self.waterH5Headers.merging([
                "Content-Type": "application/x-www-form-urlencoded;charset=UTF-8",
                "Origin": "https://xqh5.17wanxiao.com",
                "Referer": "https://xqh5.17wanxiao.com/",
            ]) { _, new in new },
            body: formBody([("method", method), ("param", paramText)]))
        guard let res = (try? Self.parseJSON(data)) as? [String: Any] else {
            throw WanxiaoError.malformed("blueInvokFront \(method) 响应")
        }
        // 文档说响应直接是结果对象；防御式地再解一层 body（有 result/type 时不解）。
        if res["result"] == nil, res["type"] == nil,
           let body = Self.asDict(res["body"]) {
            return body
        }
        return res
    }

    /// 出帧：返回要原样写进终端 FF01 的 16 进制帧。
    func blueFrame(method: String, extra: [String: Any]) async throws -> String {
        let res = try await blueInvoke(method: method, extra: extra)
        let frame = Self.asString(res["result"])
            .trimmingCharacters(in: .whitespacesAndNewlines)
        guard !frame.isEmpty else {
            // 服务端若带了中文 retmsg/message 原样透出（调用方再加阶段前缀），
            // 没有才按响应异常处理；method 名只进诊断日志，不上屏。
            let retmsg = Self.serverMessage(res, fallback: "")
            if !retmsg.isEmpty {
                throw WanxiaoError.server(
                    code: Self.asString(res["retcode"]), message: retmsg)
            }
            throw WanxiaoError.malformed("blueInvokFront \(method) 无 result 帧")
        }
        return frame
    }

    /// GetKey：取认证帧和 R1。customer_code 是学校代码，
    /// customerid 是用水系统里的用户标识（来源见 BluetoothBathManager）。
    func bathGetKey(customerCode: String, customerid: String)
        async throws -> (frame: String, r1: String) {
        let res = try await blueInvoke(method: "GetKey", extra: [
            "customer_code": customerCode,
            "customerid": Self.idValue(customerid),
        ])
        let frame = Self.asString(res["result"])
            .trimmingCharacters(in: .whitespacesAndNewlines)
        let r1 = Self.asString(res["R1"])
        guard !frame.isEmpty, !r1.isEmpty else {
            let retmsg = Self.serverMessage(res, fallback: "")
            if !retmsg.isEmpty {
                throw WanxiaoError.server(
                    code: Self.asString(res["retcode"]), message: retmsg)
            }
            throw WanxiaoError.malformed("GetKey 无 result/R1")
        }
        return (frame, r1)
    }

    /// 解帧：整帧 16 进制交给云端，返回带 type 的解析对象。
    func bathNotiResult(dataHex: String, r1: String, r2: String)
        async throws -> [String: Any] {
        try await blueInvoke(method: "GetNotiResult", extra: [
            "data": dataHex,
            "R1": r1,
            "R2": r2,
        ])
    }
}
