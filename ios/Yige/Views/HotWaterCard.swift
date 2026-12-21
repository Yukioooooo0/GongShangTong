import SwiftUI

/// 生活页「热水」卡：余额/限额、6 位终端码或扫码开阀、使用中计时与结束用水。
/// 开阀/关阀是真实出水扣费的写操作，开阀前居中 alert 确认。
/// collapsible 时（首页热水行）默认只显示一行状态，点开原地展开操作；
/// 状态都在 AppState，与生活页同一张卡完全同步。
struct HotWaterCard: View {
    @EnvironmentObject private var state: AppState
    var collapsible = false
    @State private var expanded = false

    private var isExpanded: Bool { !collapsible || expanded }

    @State private var termcode = ""
    @State private var showScanner = false
    @State private var pendingOpen: PendingOpen?
    @State private var alertMessage: String?
    @State private var showLimitEditor = false
    @State private var limitFareText = ""
    @State private var limitMinutesText = ""

    private enum PendingOpen: Identifiable {
        case termcode(String)
        case scan(String)   // qrcontent（扫码内容按 _ 分割的最后一段）
        var id: String {
            switch self {
            case .termcode(let code): return "term-\(code)"
            case .scan(let content): return "scan-\(content)"
            }
        }
    }

    var body: some View {
        Group {
            if isExpanded {
                expandedBody
            } else {
                collapsedRow
            }
        }
        .task { await state.loadHotWater() }
        .sheet(isPresented: $showScanner) {
            QRScannerView { scanned in
                // qrcontent 取扫码内容按 _ 分割的最后一段。
                let content = scanned.split(separator: "_").last.map(String.init) ?? scanned
                pendingOpen = .scan(content)
            }
        }
        .alert(item: $pendingOpen) { pending in
            Alert(
                title: Text("开阀出水？"),
                message: Text(confirmMessage(pending)),
                primaryButton: .default(Text("开阀")) {
                    Task { await open(pending) }
                },
                secondaryButton: .cancel(Text("取消")))
        }
        .alert("提示", isPresented: Binding(
            get: { alertMessage != nil },
            set: { if !$0 { alertMessage = nil } })) {
            Button("好", role: .cancel) { alertMessage = nil }
        } message: {
            Text(alertMessage ?? "")
        }
    }

    private var expandedBody: some View {
        VStack(alignment: .leading, spacing: 12) {
            header
            if let notice = state.hotWaterNotice {
                noticeRow(notice)
            }
            if let session = state.hotWaterSession {
                usingView(session)
            } else {
                idleView
            }
            if let error = state.hotWaterError, state.hotWaterSession == nil {
                Text(error)
                    .font(.footnote)
                    .foregroundStyle(Tokens.brickRed)
            }
        }
        .padding(16)
        .yigeCard()
    }

    /// 首页折叠行：热水 + 右侧状态（使用中已用时长 / 单次限额 / 输码扫码提示）。
    private var collapsedRow: some View {
        Button {
            withAnimation(.easeInOut(duration: 0.25)) { expanded = true }
        } label: {
            HStack(spacing: 8) {
                Image(systemName: "flame")
                    .foregroundStyle(Tokens.amber)
                Text("热水")
                    .font(.headline)
                    .foregroundStyle(Tokens.textPrimary)
                Spacer()
                collapsedStatus
                Image(systemName: "chevron.down")
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(Tokens.textTertiary)
            }
            .padding(16)
            .yigeCard()
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
    }

    @ViewBuilder
    private var collapsedStatus: some View {
        if let session = state.hotWaterSession {
            TimelineView(.periodic(from: session.startedAt, by: 1)) { context in
                let elapsed = max(0, Int(context.date.timeIntervalSince(session.startedAt)))
                Text(elapsedText(elapsed))
                    .font(.headline)
                    .monospacedDigit()
                    .foregroundStyle(Tokens.textPrimary)
            }
            StatusPill(text: "使用中", color: Tokens.primary)
        } else if let info = state.hotWaterInfo, info.limit.isSet {
            Text(info.limit.summaryText)
                .font(.footnote)
                .monospacedDigit()
                .foregroundStyle(Tokens.textSecondary)
        } else if state.hotWaterInfo != nil {
            Text("未设置限额")
                .font(.footnote)
                .foregroundStyle(Tokens.textSecondary)
        } else {
            Text("输码/扫码开阀")
                .font(.footnote)
                .foregroundStyle(Tokens.textSecondary)
        }
    }

    private var header: some View {
        HStack(spacing: 8) {
            Image(systemName: "flame").foregroundStyle(Tokens.amber)
            Text("热水")
                .font(.headline)
                .foregroundStyle(Tokens.textPrimary)
            Spacer()
            if state.hotWaterSession != nil {
                StatusPill(text: "使用中", color: Tokens.primary)
            } else if state.isLoadingHotWater || state.isHotWaterBusy {
                ProgressView()
            }
            if collapsible {
                Button {
                    withAnimation(.easeInOut(duration: 0.25)) { expanded = false }
                } label: {
                    Image(systemName: "chevron.up")
                        .font(.caption.weight(.semibold))
                        .foregroundStyle(Tokens.textTertiary)
                        .frame(width: 28, height: 28)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel("收起热水")
            }
        }
    }

    private func noticeRow(_ notice: String) -> some View {
        HStack(alignment: .top, spacing: 8) {
            Image(systemName: "checkmark.circle.fill")
                .foregroundStyle(Tokens.primary)
            Text(notice)
                .font(.footnote)
                .foregroundStyle(Tokens.textSecondary)
            Spacer()
            Button {
                state.hotWaterNotice = nil
            } label: {
                Image(systemName: "xmark")
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(Tokens.textTertiary)
            }
            .buttonStyle(.plain)
        }
        .padding(12)
        .background(Tokens.primary.opacity(0.10),
                    in: RoundedRectangle(cornerRadius: 14, style: .continuous))
    }

    // MARK: - 未使用

    @ViewBuilder
    private var idleView: some View {
        if let info = state.hotWaterInfo {
            HStack(spacing: 0) {
                stat(value: String(format: "¥%.2f", info.balance), label: "卡余额")
                stat(value: info.limit.isSet ? info.limit.fareYuanText : "未设置",
                     label: "单次限额")
                stat(value: info.limit.isSet ? "\(info.limit.maxTimeMinutes) 分钟" : "—",
                     label: "单次时长")
            }
            if !info.limit.isSet || showLimitEditor {
                limitEditor(info)
            } else {
                HStack(spacing: 10) {
                    termcodeField
                    Button {
                        showScanner = true
                    } label: {
                        Image(systemName: "qrcode.viewfinder")
                            .font(.title3)
                            .foregroundStyle(Tokens.primary)
                            .frame(width: 48, height: 48)
                            .background(Tokens.primary.opacity(0.10),
                                        in: RoundedRectangle(cornerRadius: 14,
                                                             style: .continuous))
                    }
                    .buttonStyle(.plain)
                    .disabled(state.isHotWaterBusy)
                }
                Button {
                    pendingOpen = .termcode(termcode)
                } label: {
                    Text(state.isHotWaterBusy ? "开阀中…" : "开阀出水")
                        .font(.headline)
                        .foregroundStyle(Tokens.onPrimary)
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 14)
                        .background(Tokens.primary.opacity(canOpen ? 1 : 0.35),
                                    in: RoundedRectangle(cornerRadius: 16,
                                                         style: .continuous))
                }
                .buttonStyle(.plain)
                .disabled(!canOpen)
                HStack {
                    Text("输入设备上的 6 位终端码，或扫码开阀")
                        .font(.caption)
                        .foregroundStyle(Tokens.textTertiary)
                    Spacer()
                    Button("修改限额") {
                        limitFareText = String(format: "%.2f",
                                               Double(info.limit.maxFareFen) / 100)
                        limitMinutesText = "\(info.limit.maxTimeMinutes)"
                        showLimitEditor = true
                    }
                    .font(.caption)
                    .foregroundStyle(Tokens.primary)
                }
            }
        } else if state.isLoadingHotWater {
            Text("正在加载热水信息…")
                .font(.subheadline)
                .foregroundStyle(Tokens.textSecondary)
        } else {
            HStack {
                Text("热水信息加载失败")
                    .font(.subheadline)
                    .foregroundStyle(Tokens.textSecondary)
                Spacer()
                Button("重试") {
                    Task { await state.loadHotWater() }
                }
                .font(.subheadline.weight(.semibold))
                .foregroundStyle(Tokens.primary)
            }
        }
    }

    private var canOpen: Bool {
        termcode.count == 6 && !state.isHotWaterBusy
            && (state.hotWaterInfo?.limit.isSet ?? false)
    }

    private var termcodeField: some View {
        TextField("6 位终端码", text: $termcode)
            .font(.title3.weight(.semibold))
            .monospacedDigit()
            .multilineTextAlignment(.center)
            .padding(.vertical, 12)
            .background(Tokens.background,
                        in: RoundedRectangle(cornerRadius: 14, style: .continuous))
            .overlay(
                RoundedRectangle(cornerRadius: 14, style: .continuous)
                    .stroke(Tokens.hairline, lineWidth: 0.5))
            .onChange(of: termcode) { _, newValue in
                // 普通键盘可自由切换输入法，内容只留数字、最多 6 位。
                let digits = newValue.filter { $0.isASCII && $0.isNumber }
                termcode = String(digits.prefix(6))
            }
    }

    private func limitEditor(_ info: HotWaterInfo) -> some View {
        VStack(alignment: .leading, spacing: 10) {
            Text(info.limit.isSet
                 ? "修改热水单次限额"
                 : "还没有设置热水限额，先设置单次限额再开阀")
                .font(.footnote)
                .foregroundStyle(Tokens.textSecondary)
            HStack(spacing: 10) {
                limitField(title: "金额（元）", text: $limitFareText, decimal: true)
                limitField(title: "时长（分钟）", text: $limitMinutesText, decimal: false)
            }
            HStack(spacing: 10) {
                if info.limit.isSet {
                    Button("取消") { showLimitEditor = false }
                        .font(.subheadline)
                        .foregroundStyle(Tokens.textSecondary)
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 12)
                        .background(Tokens.background,
                                    in: RoundedRectangle(cornerRadius: 14,
                                                         style: .continuous))
                        .buttonStyle(.plain)
                }
                Button {
                    Task { await saveLimit() }
                } label: {
                    Text(state.isHotWaterBusy ? "保存中…" : "保存限额")
                        .font(.headline)
                        .foregroundStyle(Tokens.onPrimary)
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 12)
                        .background(Tokens.primary.opacity(limitInputValid ? 1 : 0.35),
                                    in: RoundedRectangle(cornerRadius: 14,
                                                         style: .continuous))
                }
                .buttonStyle(.plain)
                .disabled(!limitInputValid || state.isHotWaterBusy)
            }
        }
        .onAppear {
            if limitFareText.isEmpty && !info.limit.isSet {
                limitFareText = "10"
                limitMinutesText = "10"
            }
        }
    }

    private func limitField(title: String, text: Binding<String>,
                            decimal: Bool) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(title)
                .font(.caption)
                .foregroundStyle(Tokens.textTertiary)
            TextField(title, text: text)
                .font(.headline)
                .monospacedDigit()
                .multilineTextAlignment(.center)
                .padding(.vertical, 10)
                .background(Tokens.background,
                            in: RoundedRectangle(cornerRadius: 12, style: .continuous))
                .overlay(
                    RoundedRectangle(cornerRadius: 12, style: .continuous)
                        .stroke(Tokens.hairline, lineWidth: 0.5))
                .onChange(of: text.wrappedValue) { _, newValue in
                    var filtered = newValue.filter {
                        ($0.isASCII && $0.isNumber) || (decimal && $0 == ".")
                    }
                    if decimal {
                        // 只保留第一个小数点。
                        let parts = filtered.split(separator: ".",
                                                   omittingEmptySubsequences: false)
                        if parts.count > 2 {
                            filtered = parts[0] + "." + parts.dropFirst().joined()
                        }
                    }
                    text.wrappedValue = String(filtered.prefix(8))
                }
        }
        .frame(maxWidth: .infinity)
    }

    private var limitInputValid: Bool {
        (Double(limitFareText) ?? 0) > 0 && (Int(limitMinutesText) ?? 0) > 0
    }

    private func saveLimit() async {
        let fareFen = Int(((Double(limitFareText) ?? 0) * 100).rounded())
        let minutes = Int(limitMinutesText) ?? 0
        guard fareFen > 0, minutes > 0 else { return }
        do {
            try await state.saveHotWaterLimit(
                HotWaterLimit(maxFareFen: fareFen, maxTimeMinutes: minutes))
            showLimitEditor = false
        } catch {
            alertMessage = error.userFacingMessage
        }
    }

    // MARK: - 使用中

    private func usingView(_ session: HotWaterSession) -> some View {
        VStack(alignment: .leading, spacing: 12) {
            TimelineView(.periodic(from: session.startedAt, by: 1)) { context in
                let elapsed = max(0, Int(context.date.timeIntervalSince(session.startedAt)))
                VStack(alignment: .leading, spacing: 2) {
                    Text(elapsedText(elapsed))
                        .font(.system(size: 40, weight: .bold))
                        .monospacedDigit()
                        .foregroundStyle(Tokens.textPrimary)
                    Text("已用时长")
                        .font(.caption)
                        .foregroundStyle(Tokens.textTertiary)
                }
            }
            HStack(spacing: 0) {
                stat(value: startTimeText(session), label: "开始时间")
                if let limit = state.hotWaterInfo?.limit, limit.isSet {
                    stat(value: limit.fareYuanText, label: "单次限额")
                    stat(value: "\(limit.maxTimeMinutes) 分钟", label: "单次时长")
                }
            }
            Button {
                Task { await close() }
            } label: {
                Text(state.isHotWaterBusy ? "关阀中…" : "结束用水")
                    .font(.headline)
                    .foregroundStyle(Tokens.onPrimary)
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 14)
                    .background(Tokens.brickRed.opacity(state.isHotWaterBusy ? 0.4 : 1),
                                in: RoundedRectangle(cornerRadius: 16,
                                                     style: .continuous))
            }
            .buttonStyle(.plain)
            .disabled(state.isHotWaterBusy)
            Text("到限时或限额会自动停水；扣费稍后在消费明细中查询")
                .font(.caption)
                .foregroundStyle(Tokens.textTertiary)
        }
    }

    private func elapsedText(_ seconds: Int) -> String {
        String(format: "%02d:%02d", seconds / 60, seconds % 60)
    }

    private func startTimeText(_ session: HotWaterSession) -> String {
        // 服务端 start_opdt 形如 "2026-12-21 03:10:00"，只显示时分。
        let parts = session.startOpdt.split(separator: " ")
        if parts.count == 2 {
            return String(parts[1].prefix(5))
        }
        return session.startedAt.formatted(date: .omitted, time: .shortened)
    }

    private func stat(value: String, label: String) -> some View {
        VStack(spacing: 3) {
            Text(value)
                .font(.headline)
                .monospacedDigit()
                .foregroundStyle(Tokens.textPrimary)
            Text(label)
                .font(.caption)
                .foregroundStyle(Tokens.textTertiary)
        }
        .frame(maxWidth: .infinity)
    }

    // MARK: - 动作

    private func confirmMessage(_ pending: PendingOpen) -> String {
        let limit = state.hotWaterInfo?.limit
        let limitText = limit?.isSet == true
            ? limit!.summaryText
            : "单次限额未设置"
        switch pending {
        case .termcode(let code):
            return "终端码 \(code)，\(limitText)。开阀后设备出水并按量扣费。"
        case .scan:
            return "扫码开阀，\(limitText)。开阀后设备出水并按量扣费。"
        }
    }

    private func open(_ pending: PendingOpen) async {
        do {
            switch pending {
            case .termcode(let code):
                try await state.openHotWater(termcode: code, qrContent: nil)
                termcode = ""
            case .scan(let content):
                try await state.openHotWater(termcode: nil, qrContent: content)
            }
        } catch {
            alertMessage = error.userFacingMessage
        }
    }

    private func close() async {
        do {
            try await state.closeHotWater()
        } catch {
            alertMessage = error.userFacingMessage
        }
    }
}
