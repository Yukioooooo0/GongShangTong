import SwiftUI
import WebKit

/// 校园卡充值入口按钮：首页余额旁与生活页校园卡卡片共用。
/// 未登录完美校园时不显示（调用方也已按登录态控制，这里再兜底一层）。
struct RechargeEntryButton: View {
    @EnvironmentObject private var state: AppState
    @State private var showRecharge = false

    var body: some View {
        if state.isLoggedIn {
            Button {
                showRecharge = true
            } label: {
                Text("充值")
                    .font(.footnote.weight(.semibold))
                    .foregroundStyle(Tokens.onPrimary)
                    .padding(.horizontal, 12)
                    .padding(.vertical, 5)
                    .background(Tokens.primary, in: Capsule())
                    .contentShape(Capsule())
            }
            .buttonStyle(.plain)
            .accessibilityLabel("校园卡充值")
            .sheet(isPresented: $showRecharge) {
                RechargeView()
                    .environmentObject(state)
            }
        }
    }
}

/// 校园卡充值页：选金额 + 选渠道（SY_CZ_NEW001 查得，名称原样展示），
/// 居中弹窗确认金额后才下单（SY_CZ002），再打开 H5 收银台付款；
/// 返回后刷新校园卡余额核对到账。
struct RechargeView: View {
    @EnvironmentObject private var state: AppState
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var scenePhase

    private let presets: [Double] = [10, 20, 50, 100]
    @State private var selectedPreset: Double?
    @State private var customText = ""
    @FocusState private var customFocused: Bool

    @State private var gateways: [RechargeGateway] = []
    @State private var selectedGatewayId: String?
    @State private var isLoadingGateways = false
    @State private var gatewayError: String?

    @State private var isOrdering = false
    @State private var isCheckingArrival = false
    @State private var activeAlert: ActiveAlert?
    @State private var payPresentation: PayPresentation?
    /// 已唤起支付宝等外部 App：回到本 App 时自动核对一次到账。
    @State private var externalAppOpened = false
    @State private var isAutoChecking = false
    /// 到账核对代次：手动关闭与回前台自动核对竞态时只有最新一次能弹窗，
    /// 防「已到账/暂未到账」两个弹窗互相覆盖或被吞。
    @State private var arrivalCheckGeneration = 0

    private enum ActiveAlert: Identifiable {
        case confirm
        case message(title: String, text: String)
        var id: String {
            switch self {
            case .confirm: return "confirm"
            case .message(let title, let text): return "msg-\(title)-\(text)"
            }
        }
    }

    struct PayPresentation: Identifiable {
        let id = UUID()
        var target: RechargePayTarget
        var gatewayName: String
        var amount: Double
        var balanceBefore: Double
    }

    private var amount: Double? {
        if !customText.isEmpty { return Double(customText) }
        return selectedPreset
    }

    private var amountIsValid: Bool {
        guard let amount else { return false }
        return amount > 0 && amount <= 10000
    }

    /// 金额字符串：整数不带小数（如 "10"），小数保留有效位（如 "50.5"）。
    private var amountText: String {
        guard let amount else { return "" }
        var text = String(format: "%.2f", amount)
        while text.hasSuffix("0") { text.removeLast() }
        if text.hasSuffix(".") { text.removeLast() }
        return text
    }

    private var selectedGateway: RechargeGateway? {
        gateways.first { $0.id == selectedGatewayId }
    }

    private var thirdPayNotOpened: Bool {
        state.account?.haveThirdPay == false
    }

    private var canSubmit: Bool {
        amountIsValid && selectedGateway != nil
            && !isOrdering && !isLoadingGateways && !thirdPayNotOpened
    }

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 14) {
                    balanceCard
                    amountCard
                    gatewayCard
                    Text("付款在所选渠道的收银台完成，充值到账以校园卡余额为准；付款后返回本页会自动核对余额。")
                        .font(.footnote)
                        .foregroundStyle(Tokens.textTertiary)
                        .padding(.horizontal, 4)
                }
                .padding(16)
            }
            .background(Tokens.background)
            .scrollDismissesKeyboard(.interactively)
            .navigationTitle("校园卡充值")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarLeading) {
                    Button("关闭") { dismiss() }
                        .foregroundStyle(Tokens.primary)
                        // 下单/核对中不许关页：订单已创建却看不到收银台，
                        // 会误以为没下单而重复充值。
                        .disabled(isOrdering || isCheckingArrival)
                }
            }
            .safeAreaInset(edge: .bottom) { submitBar }
        }
        .interactiveDismissDisabled(
            isOrdering || isCheckingArrival || payPresentation != nil)
        .task { await loadGateways() }
        .alert(item: $activeAlert) { alert in
            switch alert {
            case .confirm:
                return Alert(
                    title: Text("确认充值？"),
                    message: Text(confirmMessage),
                    primaryButton: .default(Text("确认下单")) {
                        Task { await placeOrder() }
                    },
                    secondaryButton: .cancel(Text("取消")))
            case .message(let title, let text):
                return Alert(
                    title: Text(title),
                    message: Text(text),
                    dismissButton: .default(Text("好")))
            }
        }
        .fullScreenCover(item: $payPresentation) { presentation in
            PaySheet(
                presentation: presentation,
                onExternalAppOpened: { externalAppOpened = true },
                onClose: { closePaySheet(presentation) })
        }
        .onChange(of: scenePhase) { _, phase in
            // 从支付宝等外部 App 回来：自动核对到账，到账直接关收银台提示。
            guard phase == .active, externalAppOpened,
                  let presentation = payPresentation, !isAutoChecking
            else { return }
            isAutoChecking = true
            // 一次性：未到账也不在每次回前台重复查余额，手动关收银台会再核对。
            externalAppOpened = false
            arrivalCheckGeneration += 1
            let generation = arrivalCheckGeneration
            Task {
                let result = await state.checkRechargeArrival(
                    balanceBefore: presentation.balanceBefore,
                    amount: presentation.amount)
                isAutoChecking = false
                guard generation == arrivalCheckGeneration else { return }
                if result.arrived {
                    payPresentation = nil
                    try? await Task.sleep(nanoseconds: 450_000_000)
                    activeAlert = .message(
                        title: "充值已到账",
                        text: arrivalText(result.balance))
                }
            }
        }
    }

    private var confirmMessage: String {
        let gatewayName = selectedGateway?.name ?? ""
        return "充值金额 ¥\(String(format: "%.2f", amount ?? 0))"
            + (gatewayName.isEmpty ? "" : "，渠道：\(gatewayName)")
            + "。确认后将创建订单并打开付款页面。"
    }

    private func arrivalText(_ balance: CardBalance?) -> String {
        if let balance {
            return "校园卡当前余额 ¥\(String(format: "%.2f", balance.total))。"
        }
        return "校园卡余额已更新，下拉刷新可核对。"
    }

    // MARK: - 卡片

    private var balanceCard: some View {
        HStack(spacing: 8) {
            Image(systemName: "creditcard").foregroundStyle(Tokens.primary)
            Text("校园卡余额")
                .font(.headline)
                .foregroundStyle(Tokens.textPrimary)
            Spacer()
            if let balance = state.balance {
                Text(String(format: "¥%.2f", balance.total))
                    .font(.headline)
                    .monospacedDigit()
                    .foregroundStyle(Tokens.textPrimary)
            } else {
                Text("暂未加载")
                    .font(.subheadline)
                    .foregroundStyle(Tokens.textSecondary)
            }
        }
        .padding(16)
        .yigeCard()
    }

    private var amountCard: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text("充值金额")
                .font(.headline)
                .foregroundStyle(Tokens.textPrimary)
            LazyVGrid(
                columns: Array(repeating: GridItem(.flexible(), spacing: 10),
                               count: 4),
                spacing: 10) {
                ForEach(presets, id: \.self) { preset in
                    let selected = customText.isEmpty
                        && selectedPreset == preset
                    Button {
                        selectedPreset = preset
                        customText = ""
                        customFocused = false
                    } label: {
                        Text("¥\(Int(preset))")
                            .font(.headline)
                            .monospacedDigit()
                            .foregroundStyle(
                                selected ? Tokens.onPrimary
                                    : Tokens.textPrimary)
                            .frame(maxWidth: .infinity)
                            .padding(.vertical, 13)
                            .background(
                                selected ? Tokens.primary
                                    : Tokens.background,
                                in: RoundedRectangle(
                                    cornerRadius: 14, style: .continuous))
                            .contentShape(RoundedRectangle(
                                cornerRadius: 14, style: .continuous))
                    }
                    .buttonStyle(.plain)
                }
            }
            HStack(spacing: 6) {
                Text("¥")
                    .font(.headline)
                    .foregroundStyle(Tokens.textSecondary)
                // 普通键盘（可自由切换输入法），只保留数字与一个小数点。
                TextField("自定义金额", text: $customText)
                    .keyboardType(.default)
                    .autocorrectionDisabled()
                    .textInputAutocapitalization(.never)
                    .focused($customFocused)
                    .font(.headline)
                    .monospacedDigit()
                    .onChange(of: customText) { _, newValue in
                        let filtered = Self.filteredAmountText(newValue)
                        if filtered != newValue { customText = filtered }
                        if !filtered.isEmpty { selectedPreset = nil }
                    }
                if !customText.isEmpty {
                    Button {
                        customText = ""
                    } label: {
                        Image(systemName: "xmark.circle.fill")
                            .foregroundStyle(Tokens.textTertiary)
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel("清空自定义金额")
                }
            }
            .padding(.horizontal, 14)
            .padding(.vertical, 12)
            .background(Tokens.background,
                        in: RoundedRectangle(cornerRadius: 14,
                                             style: .continuous))
            if let amount, !amountIsValid {
                Text(amount <= 0 ? "充值金额要大于 0 元"
                        : "单次充值金额不能超过 10000 元")
                    .font(.footnote)
                    .foregroundStyle(Tokens.brickRed)
            }
        }
        .padding(16)
        .yigeCard()
    }

    /// 只留数字与一个小数点，小数最多两位，整数部分最多五位。
    static func filteredAmountText(_ raw: String) -> String {
        var result = ""
        var seenDot = false
        var fractionDigits = 0
        var integerDigits = 0
        for ch in raw {
            if ch.isASCII && ch.isNumber {
                if seenDot {
                    guard fractionDigits < 2 else { continue }
                    fractionDigits += 1
                } else {
                    guard integerDigits < 5 else { continue }
                    integerDigits += 1
                }
                result.append(ch)
            } else if ch == "." && !seenDot && !result.isEmpty {
                seenDot = true
                result.append(ch)
            }
        }
        return result
    }

    @ViewBuilder
    private var gatewayCard: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text("充值渠道")
                .font(.headline)
                .foregroundStyle(Tokens.textPrimary)
            if thirdPayNotOpened {
                Text("该账号未开通第三方充值，暂时无法在这里充值。")
                    .font(.subheadline)
                    .foregroundStyle(Tokens.textSecondary)
            } else if isLoadingGateways {
                HStack(spacing: 8) {
                    ProgressView().controlSize(.small)
                    Text("正在查询充值渠道…")
                        .font(.subheadline)
                        .foregroundStyle(Tokens.textSecondary)
                }
            } else if let gatewayError {
                HStack(spacing: 8) {
                    Text(gatewayError)
                        .font(.subheadline)
                        .foregroundStyle(Tokens.brickRed)
                    Spacer()
                    Button("重试") { Task { await loadGateways() } }
                        .font(.subheadline.weight(.semibold))
                        .foregroundStyle(Tokens.primary)
                }
            } else if gateways.isEmpty {
                Text("暂无可用充值渠道，请稍后再试。")
                    .font(.subheadline)
                    .foregroundStyle(Tokens.textSecondary)
            } else {
                ForEach(gateways) { gateway in
                    gatewayRow(gateway)
                }
            }
        }
        .padding(16)
        .yigeCard()
    }

    private func gatewayRow(_ gateway: RechargeGateway) -> some View {
        let selected = gateway.id == selectedGatewayId
        return Button {
            selectedGatewayId = gateway.id
        } label: {
            HStack(spacing: 10) {
                if let iconURL = gateway.iconURL {
                    AsyncImage(url: iconURL) { image in
                        image.resizable().scaledToFit()
                    } placeholder: {
                        Image(systemName: "creditcard")
                            .foregroundStyle(Tokens.textTertiary)
                    }
                    .frame(width: 26, height: 26)
                } else {
                    Image(systemName: "creditcard")
                        .foregroundStyle(Tokens.primary)
                        .frame(width: 26, height: 26)
                }
                // 渠道名用接口返回原样，不改名不加后缀。
                Text(gateway.name)
                    .font(.body)
                    .foregroundStyle(Tokens.textPrimary)
                Spacer()
                Image(systemName: selected
                        ? "checkmark.circle.fill" : "circle")
                    .foregroundStyle(selected ? Tokens.primary
                        : Tokens.textTertiary)
            }
            .padding(.vertical, 6)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
    }

    private var submitBar: some View {
        Button {
            customFocused = false
            activeAlert = .confirm
        } label: {
            HStack(spacing: 8) {
                if isOrdering || isCheckingArrival {
                    ProgressView()
                        .controlSize(.small)
                        .tint(Tokens.onPrimary)
                }
                Text(submitTitle)
                    .font(.headline)
            }
            .foregroundStyle(Tokens.onPrimary)
            .frame(maxWidth: .infinity)
            .padding(.vertical, 15)
            .background(Tokens.primary,
                        in: RoundedRectangle(cornerRadius: 16,
                                             style: .continuous))
        }
        .buttonStyle(.plain)
        .disabled(!canSubmit || isCheckingArrival)
        .opacity(canSubmit && !isCheckingArrival ? 1 : 0.5)
        .padding(.horizontal, 16)
        .padding(.vertical, 10)
        .background(Tokens.background)
    }

    private var submitTitle: String {
        if isOrdering { return "正在下单…" }
        if isCheckingArrival { return "正在核对到账…" }
        if let amount, amountIsValid {
            return "确认充值 ¥\(String(format: "%.2f", amount))"
        }
        return "确认充值"
    }

    // MARK: - 流程

    private func loadGateways() async {
        guard !isLoadingGateways else { return }
        if thirdPayNotOpened { return }
        isLoadingGateways = true
        defer { isLoadingGateways = false }
        do {
            gateways = try await state.loadRechargeGateways()
            gatewayError = nil
            if selectedGateway == nil {
                selectedGatewayId = gateways.first?.id
            }
        } catch {
            if let message = error.userFacingMessage {
                gatewayError = message
            }
        }
    }

    /// 居中确认弹窗点「确认下单」后才走到这里（真实待支付订单）。
    private func placeOrder() async {
        guard let gateway = selectedGateway, let amount,
              amountIsValid, !isOrdering else { return }
        isOrdering = true
        defer { isOrdering = false }
        // 先拿到当前余额作到账核对基线；查不到就不下单，
        // 避免付款后无从判断是否到账（此时订单尚未创建）。
        guard let balanceBefore = await state.refreshCardBalance()?.total
        else {
            try? await Task.sleep(nanoseconds: 350_000_000)
            activeAlert = .message(
                title: "提示",
                text: "暂时查不到当前校园卡余额，请稍后重试再充值")
            return
        }
        do {
            let order = try await state.createRechargeOrder(
                gateway: gateway, amountText: amountText)
            externalAppOpened = false
            payPresentation = PayPresentation(
                target: order.target,
                gatewayName: gateway.name,
                amount: amount,
                balanceBefore: balanceBefore)
        } catch let error as RechargeError {
            try? await Task.sleep(nanoseconds: 350_000_000)
            if case .noPayTarget(let diagnostic) = error {
                activeAlert = .message(
                    title: "提示",
                    text: (error.userFacingMessage ?? "打开付款页面失败")
                        + (diagnostic.isEmpty ? ""
                            : "\n诊断字段：\(diagnostic)"))
            }
        } catch {
            try? await Task.sleep(nanoseconds: 350_000_000)
            if let message = error.userFacingMessage {
                activeAlert = .message(title: "下单失败", text: message)
            }
        }
    }

    /// 关闭收银台（手动关闭或渠道回跳）后刷新余额核对到账。
    private func closePaySheet(_ presentation: PayPresentation) {
        guard payPresentation?.id == presentation.id else { return }
        externalAppOpened = false
        payPresentation = nil
        isCheckingArrival = true
        arrivalCheckGeneration += 1
        let generation = arrivalCheckGeneration
        Task {
            try? await Task.sleep(nanoseconds: 450_000_000)
            let result = await state.checkRechargeArrival(
                balanceBefore: presentation.balanceBefore,
                amount: presentation.amount)
            isCheckingArrival = false
            guard generation == arrivalCheckGeneration else { return }
            if result.arrived {
                activeAlert = .message(
                    title: "充值已到账",
                    text: arrivalText(result.balance))
            } else {
                activeAlert = .message(
                    title: "暂未查到到账",
                    text: "如果已经付款成功，到账可能稍有延迟，"
                        + "请稍后下拉刷新核对余额；未确认到账前请勿重复充值。")
            }
        }
    }
}

// MARK: - H5 收银台

/// 收银台全屏页：顶部渠道名 + 关闭按钮，关闭后由充值页核对到账。
private struct PaySheet: View {
    let presentation: RechargeView.PayPresentation
    var onExternalAppOpened: () -> Void
    var onClose: () -> Void

    @State private var isLoading = true
    @State private var loadError: String?

    var body: some View {
        NavigationStack {
            ZStack {
                PayWebView(
                    target: presentation.target,
                    isLoading: $isLoading,
                    onExternalAppOpened: onExternalAppOpened,
                    onReturnJump: onClose,
                    onLoadError: { loadError = $0 })
                    .ignoresSafeArea(edges: .bottom)
                if isLoading {
                    ProgressView()
                        .controlSize(.large)
                        .padding(18)
                        .background(.ultraThinMaterial,
                                    in: RoundedRectangle(cornerRadius: 16))
                }
            }
            .navigationTitle(presentation.gatewayName)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarLeading) {
                    Button("关闭") { onClose() }
                        .foregroundStyle(Tokens.primary)
                }
            }
            .alert("提示", isPresented: Binding(
                get: { loadError != nil },
                set: { if !$0 { loadError = nil } })) {
                Button("好", role: .cancel) { loadError = nil }
            } message: {
                Text(loadError ?? "")
            }
        }
    }
}

/// WKWebView 收银台：http/https 在页内打开；支付宝等非 http 外部
/// scheme 交系统打开（唤起对应 App）；完美校园回跳 scheme 视为
/// 付款结束回跳，关闭收银台回充值页核对到账。
private struct PayWebView: UIViewRepresentable {
    let target: RechargePayTarget
    @Binding var isLoading: Bool
    var onExternalAppOpened: () -> Void
    var onReturnJump: () -> Void
    var onLoadError: (String) -> Void

    func makeCoordinator() -> Coordinator {
        Coordinator(parent: self)
    }

    func makeUIView(context: Context) -> WKWebView {
        let config = WKWebViewConfiguration()
        config.allowsInlineMediaPlayback = true
        let webView = WKWebView(frame: .zero, configuration: config)
        webView.navigationDelegate = context.coordinator
        webView.uiDelegate = context.coordinator
        webView.customUserAgent = WanxiaoClient.uaH5
        webView.allowsBackForwardNavigationGestures = true
        switch target {
        case .url(let url):
            if Self.isBlockedScheme(url) {
                webView.loadHTMLString(Self.externalHintHTML, baseURL: nil)
            } else if Self.isExternalScheme(url) {
                // 下单直接返回支付宝 scheme：交系统打开，页内留提示。
                context.coordinator.openExternal(url)
                webView.loadHTMLString(Self.externalHintHTML, baseURL: nil)
            } else {
                webView.load(URLRequest(url: url))
            }
        case .html(let html):
            webView.loadHTMLString(
                html, baseURL: URL(string: "https://app.17wanxiao.com/"))
        }
        return webView
    }

    func updateUIView(_ webView: WKWebView, context: Context) {
        context.coordinator.parent = self
    }

    static func isExternalScheme(_ url: URL) -> Bool {
        guard let scheme = url.scheme?.lowercased() else { return false }
        return !["http", "https", "about", "data", "blob",
                 "javascript"].contains(scheme)
    }

    /// 收银台页面不该唤起的系统 scheme（拨号/短信/设置等）：
    /// 拦截不打开，付款类 scheme（支付宝等）照常交系统。
    static func isBlockedScheme(_ url: URL) -> Bool {
        guard let scheme = url.scheme?.lowercased() else { return false }
        return ["tel", "telprompt", "sms", "mailto", "facetime",
                "facetime-audio", "itms-apps", "app-settings",
                "prefs"].contains(scheme)
    }

    /// 完美校园自有回跳 scheme：付款结束回跳，关收银台核对到账。
    static func isReturnScheme(_ url: URL) -> Bool {
        guard let scheme = url.scheme?.lowercased() else { return false }
        return ["wanxiao", "wmxy", "newcapec", "ncp"].contains(scheme)
    }

    private static let externalHintHTML = """
        <!DOCTYPE html><html><head><meta charset="utf-8">
        <meta name="viewport" content="width=device-width, initial-scale=1">
        </head><body>
        <p style="font-family:-apple-system,sans-serif;color:#666;
        text-align:center;margin-top:80px;padding:0 24px">
        已为你打开付款应用，完成付款后回到这里，关闭本页即可核对到账。</p>
        </body></html>
        """

    final class Coordinator: NSObject, WKNavigationDelegate, WKUIDelegate {
        var parent: PayWebView

        init(parent: PayWebView) { self.parent = parent }

        func openExternal(_ url: URL) {
            // 延后一拍：makeUIView 阶段直接改 SwiftUI 状态会触发警告。
            let notify = parent.onExternalAppOpened
            DispatchQueue.main.async { notify() }
            UIApplication.shared.open(url, options: [:]) { [weak self] ok in
                if !ok {
                    DispatchQueue.main.async {
                        self?.parent.onLoadError(
                            "没能打开付款应用，请确认已安装后重试，"
                                + "或关闭本页重新充值")
                    }
                }
            }
        }

        func webView(_ webView: WKWebView,
                     decidePolicyFor navigationAction: WKNavigationAction,
                     decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {
            guard let url = navigationAction.request.url else {
                decisionHandler(.allow)
                return
            }
            if PayWebView.isReturnScheme(url) {
                decisionHandler(.cancel)
                DispatchQueue.main.async { self.parent.onReturnJump() }
                return
            }
            if PayWebView.isBlockedScheme(url) {
                decisionHandler(.cancel)
                return
            }
            if PayWebView.isExternalScheme(url) {
                // alipays://、alipay:// 等：交系统打开，不在页内加载。
                decisionHandler(.cancel)
                openExternal(url)
                return
            }
            decisionHandler(.allow)
        }

        /// window.open 新窗口：外部 scheme 交系统，http 链接在当前页打开。
        func webView(_ webView: WKWebView,
                     createWebViewWith configuration: WKWebViewConfiguration,
                     for navigationAction: WKNavigationAction,
                     windowFeatures: WKWindowFeatures) -> WKWebView? {
            if let url = navigationAction.request.url {
                if PayWebView.isReturnScheme(url) {
                    DispatchQueue.main.async { self.parent.onReturnJump() }
                } else if PayWebView.isBlockedScheme(url) {
                    // 拨号/设置类 scheme 不打开。
                } else if PayWebView.isExternalScheme(url) {
                    openExternal(url)
                } else {
                    webView.load(navigationAction.request)
                }
            }
            return nil
        }

        func webView(_ webView: WKWebView,
                     didStartProvisionalNavigation navigation: WKNavigation!) {
            parent.isLoading = true
        }

        func webView(_ webView: WKWebView,
                     didFinish navigation: WKNavigation!) {
            parent.isLoading = false
        }

        func webView(_ webView: WKWebView,
                     didFail navigation: WKNavigation!,
                     withError error: Error) {
            handleFailure(error)
        }

        func webView(_ webView: WKWebView,
                     didFailProvisionalNavigation navigation: WKNavigation!,
                     withError error: Error) {
            handleFailure(error)
        }

        private func handleFailure(_ error: Error) {
            parent.isLoading = false
            let nsError = error as NSError
            // 取消/外部 scheme 拦截引发的帧加载中断不是真失败，不提示。
            if nsError.code == NSURLErrorCancelled { return }
            if nsError.domain == "WebKitErrorDomain" && nsError.code == 102 {
                return
            }
            AppLog.shared.log(
                module: "充值", action: "收银台页面加载",
                result: "失败 \(nsError.domain) \(nsError.code)")
            parent.onLoadError("付款页面加载失败，请检查网络后关闭本页重试；"
                + "如已扣款请勿重复充值，先核对校园卡余额")
        }

        // 收银台 JS 弹窗：不处理会卡住付款流程，统一用系统弹窗呈现。
        func webView(_ webView: WKWebView,
                     runJavaScriptAlertPanelWithMessage message: String,
                     initiatedByFrame frame: WKFrameInfo,
                     completionHandler: @escaping () -> Void) {
            presentJSAlert(title: nil, message: message,
                           actions: [("好", .default)]) { _ in
                completionHandler()
            }
        }

        func webView(_ webView: WKWebView,
                     runJavaScriptConfirmPanelWithMessage message: String,
                     initiatedByFrame frame: WKFrameInfo,
                     completionHandler: @escaping (Bool) -> Void) {
            presentJSAlert(title: nil, message: message,
                           actions: [("取消", .cancel),
                                     ("确定", .default)]) { index in
                completionHandler(index == 1)
            }
        }

        func webView(_ webView: WKWebView,
                     runJavaScriptTextInputPanelWithPrompt prompt: String,
                     defaultText: String?,
                     initiatedByFrame frame: WKFrameInfo,
                     completionHandler: @escaping (String?) -> Void) {
            let alert = UIAlertController(
                title: nil, message: prompt, preferredStyle: .alert)
            alert.addTextField { $0.text = defaultText }
            alert.addAction(UIAlertAction(
                title: "取消", style: .cancel) { _ in
                completionHandler(nil)
            })
            alert.addAction(UIAlertAction(
                title: "确定", style: .default) { _ in
                completionHandler(alert.textFields?.first?.text)
            })
            guard let presenter = UIApplication.shared.connectedScenes
                .compactMap({ $0 as? UIWindowScene })
                .flatMap(\.windows)
                .first(where: \.isKeyWindow)?
                .rootViewController else {
                completionHandler(nil)
                return
            }
            var top = presenter
            while let presented = top.presentedViewController {
                top = presented
            }
            top.present(alert, animated: true)
        }

        private func presentJSAlert(
            title: String?, message: String,
            actions: [(String, UIAlertAction.Style)],
            completion: @escaping (Int) -> Void
        ) {
            let alert = UIAlertController(
                title: title, message: message, preferredStyle: .alert)
            for (index, action) in actions.enumerated() {
                alert.addAction(UIAlertAction(
                    title: action.0, style: action.1) { _ in
                    completion(index)
                })
            }
            guard let presenter = UIApplication.shared.connectedScenes
                .compactMap({ $0 as? UIWindowScene })
                .flatMap(\.windows)
                .first(where: \.isKeyWindow)?
                .rootViewController else {
                completion(actions.count - 1)
                return
            }
            var top = presenter
            while let presented = top.presentedViewController {
                top = presented
            }
            top.present(alert, animated: true)
        }
    }
}
