import Combine
import Foundation

/// 全量诊断日志：默认关闭，用户在账号页手动打开后才记录。
///
/// - 关闭时 `log` 直接返回：不写内存、不写文件，完全不记录。
/// - 开启后记录各主要链路的请求结果与错误（完美校园登录/静默重登/
///   刷新/水电/饮用水/热水/洗浴蓝牙/充值、请假、更新检查），
///   持久化到 Application Support 下的文件，最多保留最近 500 条、
///   总量不超过 200KB，超出滚动删最旧的。
/// - 只记时间、模块、动作、结果码/中文错误摘要。调用方不得传入
///   密码/token/密钥/证件号/帧原文/完整手机号；这里再做一层中央
///   脱敏兜底（键值对敏感字段、手机号、证件号、长令牌串一律隐藏），
///   双保险防某处误传。
/// - 原洗浴诊断日志已并入这里（记录点不变，改走本类）；旧版无条件
///   记录的 `bath-diagnostic-log` 在首次初始化时直接删除，不迁移
///   （那批日志未经用户开启，不应带进新日志）。
final class AppLog: ObservableObject {
    static let shared = AppLog()

    /// 开关状态（账号页 Toggle 绑定）；持久化在 UserDefaults，默认关。
    @Published private(set) var isEnabled = false
    /// 日志内容变化计数：查看页观察它刷新文本（合并多次写入的通知）。
    @Published private(set) var revision = 0

    private static let enabledKey = "app-log-enabled"
    private static let maxLines = 500
    private static let maxBytes = 200 * 1024
    private static let maxLineLength = 600

    private let lock = NSLock()
    private var enabledFlag: Bool
    private var lines: [String] = []
    private var byteCount = 0
    private var publishPending = false
    private let fileURL: URL?
    /// 只在持锁时使用（append 内），无需担心跨线程格式化。
    private let formatter: DateFormatter = {
        let f = DateFormatter()
        f.dateFormat = "yyyy-MM-dd HH:mm:ss.SSS"
        f.locale = Locale(identifier: "en_US_POSIX")
        return f
    }()

    private init() {
        let enabled = UserDefaults.standard.bool(forKey: Self.enabledKey)
        isEnabled = enabled
        enabledFlag = enabled
        fileURL = Self.makeFileURL()
        // 旧洗浴诊断日志无条件记录、含终端码/余额：直接删，不迁移。
        UserDefaults.standard.removeObject(forKey: "bath-diagnostic-log")
        // 载入已有日志（关闭状态下也允许查看/复制/清空旧记录）。
        if let fileURL,
           let data = try? Data(contentsOf: fileURL),
           let text = String(data: data, encoding: .utf8) {
            var loaded = text
                .split(separator: "\n", omittingEmptySubsequences: true)
                .map(String.init)
            if loaded.count > Self.maxLines {
                loaded.removeFirst(loaded.count - Self.maxLines)
            }
            lines = loaded
            byteCount = loaded.reduce(0) { $0 + $1.utf8.count + 1 }
            while byteCount > Self.maxBytes, lines.count > 1 {
                byteCount -= lines.removeFirst().utf8.count + 1
            }
        }
    }

    private static func makeFileURL() -> URL? {
        FileManager.default
            .urls(for: .applicationSupportDirectory, in: .userDomainMask)
            .first?
            .appendingPathComponent("AppLog", isDirectory: true)
            .appendingPathComponent("app.log")
    }

    // MARK: - 开关

    /// 账号页开关调用。开启时记一条开启标记方便确认日志在工作；
    /// 关闭不记（关着完全不记录，含关闭动作本身）。
    func setEnabled(_ enabled: Bool) {
        lock.lock()
        let changed = enabledFlag != enabled
        enabledFlag = enabled
        lock.unlock()
        UserDefaults.standard.set(enabled, forKey: Self.enabledKey)
        if Thread.isMainThread {
            isEnabled = enabled
        } else {
            DispatchQueue.main.async { [weak self] in
                self?.isEnabled = enabled
            }
        }
        if enabled, changed {
            log(module: "日志", action: "全量日志已开启", result: "")
        }
    }

    // MARK: - 记录

    /// 记一条：`时间 [模块] 动作 结果`。result 只放结果码/计数/
    /// 中文摘要，绝不放凭据与原文（中央脱敏再兜底一层）。
    func log(module: String, action: String, result: String) {
        let parts = [action, result]
            .filter { !$0.isEmpty }
            .joined(separator: " ")
        append("[\(module)] \(parts)")
    }

    /// 记一次失败：结果码 + 中文错误摘要（见 errorSummary 的脱敏规则）。
    /// 取消是内部信号，记「已取消」不算失败。
    func logError(module: String, action: String, error: Error) {
        if error.isCancellationSignal {
            log(module: module, action: action, result: "已取消")
        } else {
            log(module: module, action: action,
                result: "失败 \(Self.errorSummary(error))")
        }
    }

    private func append(_ message: String) {
        lock.lock()
        // 关闭时完全不记录：不格式化、不脱敏、不碰文件。
        guard enabledFlag else {
            lock.unlock()
            return
        }
        var line = "\(formatter.string(from: Date())) \(Self.scrub(message))"
        if line.count > Self.maxLineLength {
            line = String(line.prefix(Self.maxLineLength)) + "…"
        }
        lines.append(line)
        byteCount += line.utf8.count + 1
        var trimmed = false
        while lines.count > Self.maxLines
            || (byteCount > Self.maxBytes && lines.count > 1) {
            byteCount -= lines.removeFirst().utf8.count + 1
            trimmed = true
        }
        if trimmed {
            rewriteFileLocked()
        } else {
            appendToFileLocked(line)
        }
        lock.unlock()
        schedulePublish()
    }

    // MARK: - 查看 / 清空

    var lineCount: Int {
        lock.lock()
        defer { lock.unlock() }
        return lines.count
    }

    func text() -> String {
        lock.lock()
        defer { lock.unlock() }
        return lines.joined(separator: "\n")
    }

    func clear() {
        lock.lock()
        lines = []
        byteCount = 0
        if let fileURL {
            try? FileManager.default.removeItem(at: fileURL)
        }
        lock.unlock()
        schedulePublish()
    }

    // MARK: - 持久化（调用时已持锁）

    private func appendToFileLocked(_ line: String) {
        guard let fileURL else { return }
        let data = Data((line + "\n").utf8)
        do {
            try FileManager.default.createDirectory(
                at: fileURL.deletingLastPathComponent(),
                withIntermediateDirectories: true)
            if FileManager.default.fileExists(atPath: fileURL.path) {
                let handle = try FileHandle(forWritingTo: fileURL)
                defer { try? handle.close() }
                try handle.seekToEnd()
                try handle.write(contentsOf: data)
            } else {
                try data.write(to: fileURL, options: .atomic)
            }
        } catch {
            // 日志写失败不影响业务；内存里仍有，查看页照常显示。
        }
    }

    private func rewriteFileLocked() {
        guard let fileURL else { return }
        do {
            try FileManager.default.createDirectory(
                at: fileURL.deletingLastPathComponent(),
                withIntermediateDirectories: true)
            let text = lines.isEmpty ? "" : lines.joined(separator: "\n") + "\n"
            try Data(text.utf8).write(to: fileURL, options: .atomic)
        } catch {
            // 同 appendToFileLocked：静默失败，不拖垮业务。
        }
    }

    /// 合并高频写入（如洗浴轮询）的 UI 刷新通知到主线程一次。
    private func schedulePublish() {
        lock.lock()
        let pending = publishPending
        publishPending = true
        lock.unlock()
        guard !pending else { return }
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            self.lock.lock()
            self.publishPending = false
            self.lock.unlock()
            self.revision += 1
        }
    }

    // MARK: - 脱敏

    /// 错误摘要：只取结果码与已清洗的中文文案。
    /// - 完美校园服务端错误：结果码 + userFacingMessage（已去掉
    ///   登录失效文案里的上次登录信息尾巴）；
    /// - malformed 只记内部标签（命令名/阶段名，不含字段值）；
    /// - 充值无付款目标记脱敏结构摘要（字段名 + extJson
    ///   结构，不含签名/字段值全文）；
    /// - 网络错误记中文映射 + URLError 码；
    /// - 其他错误只认含中文的描述，否则记 NSError 域/码，
    ///   绝不原样记英文原文里可能夹带的参数。
    static func errorSummary(_ error: Error) -> String {
        if error.isCancellationSignal { return "已取消" }
        if let wanxiao = error as? WanxiaoError {
            switch wanxiao {
            case .server(let code, _):
                let message = wanxiao.userFacingMessage ?? "请求失败"
                return code.isEmpty ? message : "结果码=\(code) \(message)"
            case .transport(let message):
                return message
            case .malformed(let label):
                return "服务器返回异常 [\(label)]"
            case .cancelled:
                return "已取消"
            }
        }
        if let leave = error as? LeaveError {
            switch leave {
            case .malformed(let label):
                return "服务器返回异常 [\(label)]"
            case .authExpired:
                return "登录过期 \(leave.userFacingMessage ?? "")"
            default:
                return leave.userFacingMessage ?? "请求失败"
            }
        }
        if let recharge = error as? RechargeError {
            switch recharge {
            case .noPayTarget(let diagnostic):
                let message = recharge.userFacingMessage
                    ?? "暂时无法打开付款页，请稍后重试"
                return diagnostic.isEmpty
                    ? message
                    : "\(message) 诊断摘要=\(String(diagnostic.prefix(440)))"
            }
        }
        if let bath = error as? BathError {
            return bath.userFacingMessage ?? "洗浴操作失败"
        }
        if let urlError = error as? URLError {
            return "\(urlError.networkFailureMessage) URLError=\(urlError.code.rawValue)"
        }
        if let message = error.userFacingMessage,
           message != "操作失败，请稍后重试" {
            return message
        }
        let nsError = error as NSError
        return "操作失败（\(nsError.domain) \(nsError.code)）"
    }

    /// 中央脱敏兜底：敏感键值对、JWT、证件号、完整手机号、
    /// 长数字串（卡号等）、长令牌串一律隐藏。正常埋点不该触发，
    /// 触发说明某处误传了不该记的内容。
    private static let scrubRules: [(NSRegularExpression, String)] = {
        let rules: [(String, String)] = [
            // password/token/session/jwt/cookie/secret/key/sign/R1/R2/
            // totermdata/验证码/sms/code 等键值对（词边界防误伤
            // retcode/resultcode 这类正常结果码）。
            (#"(?i)\b(password|passwd|pwd|token|session|jwt|cookie|secret|key|sign|signature|r1|r2|totermdata|验证码|sms|code)\b\s*[:=]\s*[^\s,，;；]+"#,
             "$1=[已隐藏]"),
            // JWT 三段式。
            (#"eyJ[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+"#,
             "[已隐藏]"),
            // 证件号（17 位数字 + 校验位）。
            (#"(?<!\d)\d{17}[\dXx](?![\dXx])"#, "[证件号已隐藏]"),
            // 完整手机号。
            (#"(?<!\d)1[3-9]\d{9}(?!\d)"#, "[手机号已隐藏]"),
            // 长数字串（卡号/长学号等）。
            (#"\d{13,}"#, "[数字已隐藏]"),
            // 长令牌/签名/帧原文类字符串。
            (#"[A-Za-z0-9+/=_-]{32,}"#, "[已隐藏]"),
        ]
        return rules.compactMap { pattern, template in
            guard let regex = try? NSRegularExpression(pattern: pattern)
            else { return nil }
            return (regex, template)
        }
    }()

    private static func scrub(_ text: String) -> String {
        var result = text
        for (regex, template) in scrubRules {
            result = regex.stringByReplacingMatches(
                in: result,
                range: NSRange(result.startIndex..., in: result),
                withTemplate: template)
        }
        return result
    }
}
