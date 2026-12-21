import SwiftUI

/// 可用更新：来自更新源 version.json 的 ios 字段。
struct UpdateInfo: Identifiable {
    let version: String
    let build: Int
    /// 多源下载地址（镜像在前、直连在后），打开前逐个探测可用源。
    let ipaURLs: [URL]
    let notes: String

    var id: Int { build }
}

/// 内置更新检查。
///
/// 更新源是公开仓库 GongShangTong 的 version.json，只读 ios 字段；
/// 以 build（CURRENT_PROJECT_VERSION）大小判断是否有新版，
/// version 只用于展示。GitHub 在国内常连不上，version.json 与下载
/// 链接都多源备用、逐个尝试。检查失败一律由调用方决定静默还是
/// 中文提示，这里不把任何英文错误带到界面上。
enum UpdateService {
    /// version.json 多源（2026-12-21 实测可达），依次尝试，每源 8 秒超时。
    private static let versionURLs = [
        "https://cdn.jsdelivr.net/gh/Yukioooooo0/GongShangTong@main/version.json",
        "https://gh-proxy.com/https://raw.githubusercontent.com/Yukioooooo0/GongShangTong/main/version.json",
        "https://ghproxy.imciel.com/https://raw.githubusercontent.com/Yukioooooo0/GongShangTong/main/version.json",
        "https://raw.githubusercontent.com/Yukioooooo0/GongShangTong/main/version.json",
    ].compactMap { URL(string: $0) }

    /// 给 GitHub 直连链接加的加速镜像前缀（实测可达），生成下载备用源。
    private static let mirrorPrefixes = [
        "https://gh-proxy.com/",
    ]
    private static let lastCheckKey = "update-last-check-at"
    /// 已「跳过此版本」的 build 号；静默检查不再提醒它及更低版本。
    private static let skippedBuildKey = "update-skipped-build"

    /// 当前版本号（MARKETING_VERSION），读不到时不展示假版本。
    static var currentVersion: String {
        Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "未知"
    }

    /// 当前构建号（CURRENT_PROJECT_VERSION）。
    static var currentBuild: Int {
        Int(Bundle.main.infoDictionary?["CFBundleVersion"] as? String ?? "") ?? 0
    }

    private struct Payload: Decodable {
        struct IOS: Decodable {
            let version: String
            let build: Int
            let ipaUrl: String
            let ipaUrls: [String]?
            let notes: String?
        }
        let ios: IOS
    }

    /// 拉取更新源；有新版返回 UpdateInfo，已是最新返回 nil，失败抛错。
    /// 这里不要过滤已跳过的版本：账号页手动检查即使跳过过也要弹窗，
    /// 跳过过滤只做在启动静默检查里。
    static func fetchUpdate() async throws -> UpdateInfo? {
        // 多源并行拉取，取 build 最高的一份。不能「哪个先通就用哪个」：
        // jsDelivr 等 CDN 可能缓存着旧版，先返回旧版会把更新吞掉。
        let results = await withTaskGroup(
            of: Result<UpdateInfo, Error>.self
        ) { group in
            for source in versionURLs {
                group.addTask {
                    do {
                        return .success(try await fetchUpdate(from: source))
                    } catch {
                        return .failure(error)
                    }
                }
            }
            var collected: [Result<UpdateInfo, Error>] = []
            for await result in group { collected.append(result) }
            return collected
        }
        let updates = results.compactMap { try? $0.get() }
        guard let latest = updates.max(by: { $0.build < $1.build }) else {
            // 全部源失败：抛第一个错误，调用方决定静默还是中文提示。
            for result in results {
                if case .failure(let error) = result {
                    AppLog.shared.logError(
                        module: "更新", action: "拉取更新源（全部失败）",
                        error: error)
                    throw error
                }
            }
            AppLog.shared.log(module: "更新", action: "拉取更新源",
                              result: "失败 无可用源")
            throw URLError(.badServerResponse)
        }
        AppLog.shared.log(
            module: "更新", action: "拉取更新源",
            result: "成功源=\(updates.count)/\(versionURLs.count) 最高版本=\(latest.version)(build \(latest.build)) 当前build=\(currentBuild) \(latest.build > currentBuild ? "有新版" : "已是最新")")
        return latest.build > currentBuild ? latest : nil
    }

    private static func fetchUpdate(from source: URL) async throws -> UpdateInfo {
        // 加时间戳绕过 CDN 缓存，避免刚发版查不到。
        var components = URLComponents(url: source, resolvingAgainstBaseURL: false)
        components?.queryItems = [URLQueryItem(
            name: "t", value: String(Int(Date().timeIntervalSince1970)))]
        var request = URLRequest(url: components?.url ?? source)
        request.cachePolicy = .reloadIgnoringLocalCacheData
        request.timeoutInterval = 8
        let (data, response) = try await URLSession.shared.data(for: request)
        guard let http = response as? HTTPURLResponse, http.statusCode == 200 else {
            throw URLError(.badServerResponse)
        }
        let ios = try JSONDecoder().decode(Payload.self, from: data).ios
        // 只打开 https 下载链接；优先 ipaUrls 数组，缺失时按 ipaUrl
        // 自动生成镜像变体（镜像在前、直连兜底），兼容旧格式。
        var rawURLs = (ios.ipaUrls ?? []).filter { $0.hasPrefix("https://") }
        if rawURLs.isEmpty, ios.ipaUrl.hasPrefix("https://") {
            rawURLs = mirrorPrefixes.map { $0 + ios.ipaUrl } + [ios.ipaUrl]
        }
        var seen = Set<String>()
        let urls = rawURLs.filter { seen.insert($0).inserted }
            .compactMap { URL(string: $0) }
        guard !urls.isEmpty else { throw URLError(.badURL) }
        return UpdateInfo(version: ios.version, build: ios.build,
                          ipaURLs: urls, notes: ios.notes ?? "")
    }

    /// 打开下载链接前逐个探测（HEAD，6 秒超时），返回第一个通的；
    /// 全不通时返回直连链接让浏览器自己试，不把用户卡死在 App 里。
    static func reachableDownloadURL(from urls: [URL]) async -> URL? {
        for (index, url) in urls.enumerated() {
            var request = URLRequest(url: url)
            request.httpMethod = "HEAD"
            request.timeoutInterval = 6
            if let (_, response) = try? await URLSession.shared.data(for: request),
               let http = response as? HTTPURLResponse,
               (200..<400).contains(http.statusCode) {
                AppLog.shared.log(
                    module: "更新", action: "探测下载源",
                    result: "第\(index + 1)/\(urls.count)个源可用 HTTP=\(http.statusCode)")
                return url
            }
        }
        AppLog.shared.log(module: "更新", action: "探测下载源",
                          result: "全部源探测失败，使用直连链接")
        return urls.last
    }

    /// 启动静默检查：每天最多一次，失败完全静默（返回 nil）。
    /// 已「跳过此版本」的 build 不再提醒，出更高 build 才提醒。
    static func checkSilentlyIfDue() async -> UpdateInfo? {
        let defaults = UserDefaults.standard
        if let last = defaults.object(forKey: lastCheckKey) as? Date,
           Calendar.current.isDateInToday(last) {
            AppLog.shared.log(module: "更新", action: "启动静默检查",
                              result: "跳过（今日已检查）")
            return nil
        }
        AppLog.shared.log(module: "更新", action: "启动静默检查",
                          result: "开始")
        // 先记时间再请求：失败当天也不反复重试打扰。
        defaults.set(Date(), forKey: lastCheckKey)
        do {
            guard let update = try await fetchUpdate() else { return nil }
            // 没跳过过时 integer 返回 0，任何新版 build 都大于它，正常提醒。
            guard update.build > defaults.integer(forKey: skippedBuildKey) else {
                AppLog.shared.log(
                    module: "更新", action: "启动静默检查",
                    result: "新版 build \(update.build) 已被跳过，不提醒")
                return nil
            }
            AppLog.shared.log(
                module: "更新", action: "启动静默检查",
                result: "发现新版 \(update.version)(build \(update.build))，将弹窗提醒")
            return update
        } catch {
            // 失败细节已由 fetchUpdate 记日志，这里只记静默处理。
            AppLog.shared.log(module: "更新", action: "启动静默检查",
                              result: "失败，已静默忽略")
            return nil
        }
    }

    /// 手动检查同样记入当天已检查，避免随后启动又重复弹窗。
    static func markCheckedToday() {
        UserDefaults.standard.set(Date(), forKey: lastCheckKey)
    }

    /// 「跳过本次更新」：清掉当天已检查记录，下次启动静默检查
    /// 会重新拉取并再次提醒，不被每天一次的节流挡住。
    static func skipThisTime() {
        AppLog.shared.log(module: "更新", action: "跳过本次更新",
                          result: "下次启动再提醒")
        UserDefaults.standard.removeObject(forKey: lastCheckKey)
    }

    /// 「跳过此版本」：记住该 build，之后启动静默检查不再提醒
    /// 这个版本，出更高 build 再提醒；账号页手动检查不受影响。
    static func skipVersion(build: Int) {
        AppLog.shared.log(module: "更新", action: "跳过此版本",
                          result: "build=\(build)")
        UserDefaults.standard.set(build, forKey: skippedBuildKey)
    }
}

/// 新版弹窗：居中 .alert，与现有确认弹窗一致。
/// 三个选项：「立即更新」打开下载链接；「跳过本次更新」下次启动
/// 再提醒；「跳过此版本」这个 build 不再静默提醒（手动检查仍弹窗）。
/// 文案如实说明：点「立即更新」只是打开下载链接，
/// 下载后要用签名工具安装，不假装能直接在 App 内升级。
private struct UpdateAlertModifier: ViewModifier {
    @Binding var update: UpdateInfo?
    @Environment(\.openURL) private var openURL

    func body(content: Content) -> some View {
        content.alert(
            "发现新版本 \(update?.version ?? "")",
            isPresented: Binding(
                get: { update != nil },
                set: { if !$0 { update = nil } })
        ) {
            // 三个按钮常驻（不随 update 变 nil 而消失），关弹窗动画中不闪空。
            Button("立即更新") {
                AppLog.shared.log(module: "更新", action: "立即更新",
                                  result: "探测下载源后打开链接")
                if let info = update {
                    // 先探测哪个源能通再打开，避免跳到打不开的 GitHub 页面。
                    Task {
                        if let url = await UpdateService.reachableDownloadURL(
                            from: info.ipaURLs) {
                            openURL(url)
                        }
                    }
                }
            }
            // 跳过本次是原「稍后」的替代，作 cancel：无障碍退出手势也走它，
            // 只推迟到下次启动，不会误跳过整个版本。
            Button("跳过本次更新", role: .cancel) {
                UpdateService.skipThisTime()
            }
            Button("跳过此版本") {
                if let info = update { UpdateService.skipVersion(build: info.build) }
            }
        } message: {
            if let info = update {
                Text(message(for: info))
            }
        }
    }

    private func message(for info: UpdateInfo) -> String {
        let notes = info.notes.trimmingCharacters(in: .whitespacesAndNewlines)
        let howTo = "点击「立即更新」会打开下载链接，下载后请用签名工具安装新版。"
        return notes.isEmpty ? howTo : "\(notes)\n\n\(howTo)"
    }
}

extension View {
    func updateAlert(item: Binding<UpdateInfo?>) -> some View {
        modifier(UpdateAlertModifier(update: item))
    }
}
