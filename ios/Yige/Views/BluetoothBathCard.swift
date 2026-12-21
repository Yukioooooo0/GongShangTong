import SwiftUI
import UIKit

/// 生活页「洗浴」卡：蓝牙水控（与在线热水是两套流程，热水卡之后单独一张）。
/// 已绑定终端点按连接，输 6 位码绑定新终端；连接后空闲保活，
/// 开始使用经下单/余额校验后蓝牙开阀，使用中显示金额与时长，
/// 结束时关阀并上传消费记录。状态机在 BluetoothBathManager。
/// 未登录完美校园时整卡不显示（LifeView 只在已登录分支里放它，与热水一致）。
struct BluetoothBathCard: View {
    @ObservedObject var bath: BluetoothBathManager
    @State private var bindCode = ""
    @FocusState private var bindCodeFocused: Bool
    @State private var showLimitEditor = false
    @State private var showDiagnosticLog = false
    @State private var logCopied = false
    /// 全卡只挂一个 alert：旧版三个 .alert 叠在同一视图上，
    /// 「开始洗浴？」确认后紧接着的余额确认弹窗会被 SwiftUI 吞掉，
    /// 状态机卡在等待确认、保活停掉，终端超时断开。
    /// 现在所有弹窗进同一队列，逐个呈现，前一个关闭后隔 350ms 再弹下一个。
    @State private var activeAlert: CardAlert?
    @State private var queuedAlerts: [CardAlert] = []
    @State private var alertDismissing = false
    @State private var alertPresentScheduled = false

    private enum CardAlert: Identifiable {
        case startConfirm
        case bath(BathAlert)
        case deleteDevice(BathDevice)

        var id: String {
            switch self {
            case .startConfirm: return "start-confirm"
            case .bath(let alert): return "bath-\(alert.id)"
            case .deleteDevice(let device):
                return "delete-\(device.termName)-\(device.id)"
            }
        }
    }
    @State private var limitFareText = ""
    @State private var limitMinutesText = ""

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            header
                .contentShape(Rectangle())
                .onLongPressGesture {
                    logCopied = false
                    showDiagnosticLog = true
                }
            if let notice = bath.notice {
                noticeRow(notice)
            }
            if let guidance = bluetoothGuidance {
                guidanceRow(guidance)
            }
            content
            if let error = bath.errorMessage {
                Text(error)
                    .font(.footnote)
                    .foregroundStyle(Tokens.brickRed)
            }
            diagnosticLogRow
        }
        .padding(16)
        .yigeCard()
        .task { await bath.load() }
        .alert(item: $activeAlert) { cardAlert in
            alertContent(cardAlert)
        }
        .onChange(of: activeAlert?.id) { oldId, newId in
            if oldId != nil, newId == nil { presentNextAlert() }
        }
        .onChange(of: bath.alert?.id) { _, _ in
            consumeBathAlert()
        }
        .onAppear {
            consumeBathAlert()
        }
        .onChange(of: bath.phase) { _, newPhase in
            // 已断开/已结束时，排队或正显示的余额确认已失效，撤掉防误点。
            if newPhase == .idle || newPhase == .finished {
                queuedAlerts.removeAll { queued in
                    if case .bath(let alert) = queued {
                        return alert.kind == .lowBalanceConfirm
                    }
                    return false
                }
                if case .bath(let alert)? = activeAlert,
                   alert.kind == .lowBalanceConfirm {
                    activeAlert = nil
                }
            }
        }
    }

    private func consumeBathAlert() {
        guard let alert = bath.alert else { return }
        bath.alert = nil
        enqueue(.bath(alert))
    }

    private func enqueue(_ cardAlert: CardAlert) {
        queuedAlerts.append(cardAlert)
        schedulePresentAlert()
    }

    /// 延迟 350ms 再呈现：前一个弹窗的关闭动画期间直接设置新弹窗
    /// 会被 SwiftUI 静默吞掉（余额确认正是这样丢的）。
    private func schedulePresentAlert() {
        guard activeAlert == nil, !alertDismissing,
              !alertPresentScheduled else { return }
        alertPresentScheduled = true
        Task { @MainActor in
            try? await Task.sleep(nanoseconds: 350_000_000)
            alertPresentScheduled = false
            if activeAlert == nil, !alertDismissing,
               !queuedAlerts.isEmpty {
                activeAlert = queuedAlerts.removeFirst()
            }
        }
    }

    private func presentNextAlert() {
        alertDismissing = true
        Task { @MainActor in
            try? await Task.sleep(nanoseconds: 350_000_000)
            alertDismissing = false
            schedulePresentAlert()
        }
    }

    private func alertContent(_ cardAlert: CardAlert) -> Alert {
        switch cardAlert {
        case .startConfirm:
            return Alert(
                title: Text("开始洗浴？"),
                message: Text(startConfirmMessage),
                primaryButton: .default(Text("开始使用")) {
                    Task { await bath.start() }
                },
                secondaryButton: .cancel(Text("取消")))
        case .bath(let alert):
            switch alert.kind {
            case .lowBalanceConfirm:
                return Alert(
                    title: Text(alert.title),
                    message: Text(alert.message),
                    primaryButton: .default(Text("继续使用")) {
                        Task { await bath.confirmLowBalance() }
                    },
                    secondaryButton: .cancel(Text("取消")) {
                        bath.cancelLowBalance()
                    })
            case .info:
                return Alert(
                    title: Text(alert.title),
                    message: Text(alert.message),
                    dismissButton: .default(Text("好")))
            }
        case .deleteDevice(let device):
            return Alert(
                title: Text("删除设备？"),
                message: Text("将从已绑定列表中删除\(device.displayName)，"
                              + "之后可重新输码绑定。"),
                primaryButton: .destructive(Text("删除")) {
                    Task { await bath.deleteDevice(device) }
                },
                secondaryButton: .cancel(Text("取消")))
        }
    }

    private var diagnosticLogRow: some View {
        HStack {
            Spacer()
            Button {
                logCopied = false
                showDiagnosticLog = true
            } label: {
                Label("诊断日志", systemImage: "doc.text.magnifyingglass")
                    .font(.caption)
                    .foregroundStyle(Tokens.textTertiary)
            }
            .buttonStyle(.plain)
        }
        .sheet(isPresented: $showDiagnosticLog) {
            diagnosticLogSheet
        }
    }

    private var diagnosticLogSheet: some View {
        NavigationStack {
            ScrollView {
                Text(bath.diagnosticLogText.isEmpty
                     ? "暂无诊断日志。连接一次洗浴设备后，这里会记录最近一次会话的每一步，可复制发给开发者排查。"
                     : bath.diagnosticLogText)
                    .font(.system(.caption, design: .monospaced))
                    .textSelection(.enabled)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding()
            }
            .navigationTitle("洗浴诊断日志")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarLeading) {
                    Button("关闭") { showDiagnosticLog = false }
                }
                ToolbarItem(placement: .topBarTrailing) {
                    Button(logCopied ? "已复制" : "复制") {
                        UIPasteboard.general.string = bath.diagnosticLogText
                        logCopied = true
                    }
                    .disabled(bath.diagnosticLogText.isEmpty)
                }
            }
        }
    }

    private var startConfirmMessage: String {
        let limitText = bath.limit?.summaryText ?? "单次限额未加载"
        return "\(bath.connectedDeviceName)，\(limitText)。"
            + "开阀后设备出水并按量扣费。"
    }

    private var header: some View {
        HStack(spacing: 8) {
            Image(systemName: "shower.fill").foregroundStyle(Tokens.waterBlue)
            Text("洗浴")
                .font(.headline)
                .foregroundStyle(Tokens.textPrimary)
            Text("蓝牙水控")
                .font(.footnote)
                .foregroundStyle(Tokens.textTertiary)
            Spacer()
            switch bath.phase {
            case .using:
                StatusPill(text: "使用中", color: Tokens.primary)
            case .connectedIdle:
                StatusPill(text: "空闲中", color: Tokens.primary)
            case .connecting, .starting, .ending:
                ProgressView()
            case .idle, .finished:
                EmptyView()
            }
        }
    }

    @ViewBuilder
    private var content: some View {
        switch bath.phase {
        case .idle:
            idleView
        case .connecting, .starting, .ending:
            busyView
        case .connectedIdle:
            connectedIdleView
        case .using:
            usingView
        case .finished:
            finishedView
        }
    }

    // MARK: - 未连接：限额 / 已绑定设备 / 输码绑定

    @ViewBuilder
    private var idleView: some View {
        if bath.isLoading, bath.limit == nil, bath.devices.isEmpty {
            Text("正在加载洗浴信息…")
                .font(.subheadline)
                .foregroundStyle(Tokens.textSecondary)
        } else {
            if let loadError = bath.loadError {
                HStack {
                    Text(loadError)
                        .font(.footnote)
                        .foregroundStyle(Tokens.brickRed)
                    Spacer()
                    Button("重试") {
                        Task { await bath.load() }
                    }
                    .font(.subheadline.weight(.semibold))
                    .foregroundStyle(Tokens.primary)
                }
            }
            limitRow
            if showLimitEditor {
                limitEditor
            }
            if !bath.devices.isEmpty {
                VStack(spacing: 8) {
                    ForEach(bath.devices) { device in
                        deviceRow(device)
                    }
                }
            } else if !bath.isLoading {
                Text("还没有绑定蓝牙水控设备，输入设备上的六位数字绑定")
                    .font(.footnote)
                    .foregroundStyle(Tokens.textTertiary)
            }
            Divider().overlay(Tokens.hairline)
            VStack(alignment: .leading, spacing: 10) {
                Text("绑定新设备")
                    .font(.subheadline.weight(.semibold))
                    .foregroundStyle(Tokens.textPrimary)
                TermcodeCells(code: $bindCode,
                              disabled: bath.isBusy,
                              focusBinding: $bindCodeFocused)
                Button {
                    bindCodeFocused = false
                    let code = bindCode
                    Task {
                        await bath.bind(termcode: code)
                        if bath.phase != .idle {
                            bindCode = ""
                        }
                    }
                } label: {
                    Text("绑定并连接")
                        .font(.headline)
                        .foregroundStyle(Tokens.onPrimary)
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 14)
                        .background(Tokens.primary.opacity(
                            bindCode.count == 6 && !bath.isBusy ? 1 : 0.35),
                                    in: RoundedRectangle(cornerRadius: 16,
                                                         style: .continuous))
                }
                .buttonStyle(.plain)
                .disabled(bindCode.count != 6 || bath.isBusy)
                Text("请输入设备显示区域的六位数字，靠近设备并保持蓝牙开启")
                    .font(.caption)
                    .foregroundStyle(Tokens.textTertiary)
            }
        }
    }

    @ViewBuilder
    private var limitRow: some View {
        if let limit = bath.limit {
            HStack(spacing: 0) {
                stat(value: limit.fareYuanText, label: "单次限额")
                stat(value: "\(limit.maxTimeMinutes) 分钟", label: "单次时长")
                stat(value: bath.isLocalLimit ? "本机保存" : "平台默认",
                     label: "限额来源")
            }
            HStack {
                Text("蓝牙限额保存在本机，不影响热水限额")
                    .font(.caption)
                    .foregroundStyle(Tokens.textTertiary)
                Spacer()
                Button(showLimitEditor ? "收起" : "修改限额") {
                    bindCodeFocused = false
                    if !showLimitEditor {
                        limitFareText = String(
                            format: "%.2f", Double(limit.maxFareFen) / 100)
                        limitMinutesText = "\(limit.maxTimeMinutes)"
                    }
                    showLimitEditor.toggle()
                }
                .font(.caption)
                .foregroundStyle(Tokens.primary)
            }
        }
    }

    private var limitEditor: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(spacing: 10) {
                limitField(title: "金额（元）", text: $limitFareText,
                           decimal: true)
                limitField(title: "时长（分钟）", text: $limitMinutesText,
                           decimal: false)
            }
            HStack(spacing: 10) {
                if bath.isLocalLimit {
                    Button("恢复默认") {
                        bath.resetLimitToPlatform()
                        showLimitEditor = false
                    }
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
                    let fareFen = Int(
                        ((Double(limitFareText) ?? 0) * 100).rounded())
                    let minutes = Int(limitMinutesText) ?? 0
                    guard fareFen > 0, minutes > 0 else { return }
                    bath.saveLimit(BathLimit(maxFareFen: fareFen,
                                             maxTimeMinutes: minutes))
                    showLimitEditor = false
                } label: {
                    Text("保存限额")
                        .font(.headline)
                        .foregroundStyle(Tokens.onPrimary)
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 12)
                        .background(Tokens.primary.opacity(
                            limitInputValid ? 1 : 0.35),
                                    in: RoundedRectangle(cornerRadius: 14,
                                                         style: .continuous))
                }
                .buttonStyle(.plain)
                .disabled(!limitInputValid)
            }
        }
    }

    private var limitInputValid: Bool {
        (Double(limitFareText) ?? 0) > 0 && (Int(limitMinutesText) ?? 0) > 0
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
                            in: RoundedRectangle(cornerRadius: 12,
                                                 style: .continuous))
                .overlay(
                    RoundedRectangle(cornerRadius: 12, style: .continuous)
                        .stroke(Tokens.hairline, lineWidth: 0.5))
                .onChange(of: text.wrappedValue) { _, newValue in
                    var filtered = newValue.filter {
                        ($0.isASCII && $0.isNumber) || (decimal && $0 == ".")
                    }
                    if decimal {
                        let parts = filtered.split(
                            separator: ".", omittingEmptySubsequences: false)
                        if parts.count > 2 {
                            filtered = parts[0] + "."
                                + parts.dropFirst().joined()
                        }
                    }
                    text.wrappedValue = String(filtered.prefix(8))
                }
        }
        .frame(maxWidth: .infinity)
    }

    private func deviceRow(_ device: BathDevice) -> some View {
        Button {
            bindCodeFocused = false
            Task { await bath.connect(device: device) }
        } label: {
            HStack(spacing: 10) {
                Image(systemName: "shower.fill")
                    .foregroundStyle(Tokens.waterBlue)
                    .frame(width: 40, height: 40)
                    .background(Tokens.waterBlue.opacity(0.10),
                                in: RoundedRectangle(cornerRadius: 12,
                                                     style: .continuous))
                VStack(alignment: .leading, spacing: 2) {
                    Text(device.displayName)
                        .font(.subheadline.weight(.semibold))
                        .foregroundStyle(Tokens.textPrimary)
                    Text(device.memo.isEmpty
                         ? "蓝牙水控终端"
                         : "终端码 \(device.termName)")
                        .font(.caption)
                        .monospacedDigit()
                        .foregroundStyle(Tokens.textTertiary)
                }
                Spacer()
                Text("连接")
                    .font(.subheadline.weight(.semibold))
                    .foregroundStyle(Tokens.primary)
                Image(systemName: "chevron.right")
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(Tokens.textTertiary)
            }
            .padding(10)
            .background(Tokens.background,
                        in: RoundedRectangle(cornerRadius: 14,
                                             style: .continuous))
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .disabled(bath.isBusy)
        .contextMenu {
            Button(role: .destructive) {
                enqueue(.deleteDevice(device))
            } label: {
                Label("删除设备", systemImage: "trash")
            }
        }
    }

    // MARK: - 连接中 / 空闲已连接 / 使用中 / 已结束

    private var busyView: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack(spacing: 10) {
                ProgressView()
                Text(bath.statusText.isEmpty ? "请稍候…" : bath.statusText)
                    .font(.subheadline)
                    .foregroundStyle(Tokens.textSecondary)
            }
            Text(bath.connectedDeviceName)
                .font(.footnote)
                .foregroundStyle(Tokens.textTertiary)
            if bath.phase == .connecting {
                Button("取消连接") {
                    bath.disconnect()
                }
                .font(.subheadline)
                .foregroundStyle(Tokens.textSecondary)
            }
            if bath.phase == .starting {
                // 等待确认/下单卡住时的逃生口，不必等终端超时断开。
                Button("取消并断开") {
                    bath.disconnect()
                }
                .font(.subheadline)
                .foregroundStyle(Tokens.textSecondary)
            }
        }
    }

    private var connectedIdleView: some View {
        VStack(alignment: .leading, spacing: 12) {
            VStack(alignment: .leading, spacing: 2) {
                Text("空闲中")
                    .font(.system(size: 34, weight: .bold))
                    .foregroundStyle(Tokens.textPrimary)
                Text(bath.connectedDeviceName)
                    .font(.footnote)
                    .foregroundStyle(Tokens.textTertiary)
            }
            if let limit = bath.limit {
                HStack(spacing: 0) {
                    stat(value: limit.fareYuanText, label: "单次限额")
                    stat(value: "\(limit.maxTimeMinutes) 分钟",
                         label: "单次时长")
                }
            }
            Button {
                enqueue(.startConfirm)
            } label: {
                Text("开始使用")
                    .font(.headline)
                    .foregroundStyle(Tokens.onPrimary)
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 14)
                    .background(Tokens.primary,
                                in: RoundedRectangle(cornerRadius: 16,
                                                     style: .continuous))
            }
            .buttonStyle(.plain)
            HStack {
                Text("保持蓝牙开启并靠近设备")
                    .font(.caption)
                    .foregroundStyle(Tokens.textTertiary)
                Spacer()
                Button("断开连接") {
                    bath.disconnect()
                }
                .font(.caption)
                .foregroundStyle(Tokens.textSecondary)
            }
        }
    }

    private var usingView: some View {
        VStack(alignment: .leading, spacing: 12) {
            TimelineView(.periodic(
                from: bath.consumptionStart ?? bath.sessionStartedAt ?? Date(),
                by: 1)) { context in
                let start = bath.consumptionStart ?? bath.sessionStartedAt
                let elapsed = start.map {
                    max(0, Int(context.date.timeIntervalSince($0)))
                } ?? 0
                VStack(alignment: .leading, spacing: 2) {
                    Text(elapsedText(elapsed))
                        .font(.system(size: 40, weight: .bold))
                        .monospacedDigit()
                        .foregroundStyle(Tokens.textPrimary)
                    Text(bath.isContinue ? "已用时长（继续上次用水）" : "已用时长")
                        .font(.caption)
                        .foregroundStyle(Tokens.textTertiary)
                }
            }
            HStack(spacing: 0) {
                stat(value: String(format: "¥%.2f",
                                   Double(bath.amountFen) / 100),
                     label: "当前消费")
                if let limit = bath.limit {
                    stat(value: limit.fareYuanText, label: "单次限额")
                    stat(value: "\(limit.maxTimeMinutes) 分钟",
                         label: "单次时长")
                }
            }
            Button {
                bath.requestEnd()
            } label: {
                Text("结束使用")
                    .font(.headline)
                    .foregroundStyle(Tokens.onPrimary)
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 14)
                    .background(Tokens.brickRed,
                                in: RoundedRectangle(cornerRadius: 16,
                                                     style: .continuous))
            }
            .buttonStyle(.plain)
            Text("保持蓝牙开启、不要关闭 App；到限时或限额会自动停水")
                .font(.caption)
                .foregroundStyle(Tokens.textTertiary)
        }
    }

    private var finishedView: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack(spacing: 8) {
                Image(systemName: "checkmark.circle.fill")
                    .foregroundStyle(Tokens.primary)
                Text("用水已结束")
                    .font(.headline)
                    .foregroundStyle(Tokens.textPrimary)
            }
            HStack(spacing: 0) {
                stat(value: String(format: "¥%.2f",
                                   Double(bath.finishedAmountFen) / 100),
                     label: "本次消费")
                stat(value: elapsedText(bath.finishedDurationSeconds),
                     label: "本次时长")
            }
            Button {
                bath.dismissFinished()
            } label: {
                Text("知道了")
                    .font(.headline)
                    .foregroundStyle(Tokens.onPrimary)
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 14)
                    .background(Tokens.primary,
                                in: RoundedRectangle(cornerRadius: 16,
                                                     style: .continuous))
            }
            .buttonStyle(.plain)
            Text("扣费稍后在消费明细中查询")
                .font(.caption)
                .foregroundStyle(Tokens.textTertiary)
        }
    }

    // MARK: - 提示行 / 蓝牙引导

    private func noticeRow(_ notice: String) -> some View {
        HStack(alignment: .top, spacing: 8) {
            Image(systemName: "checkmark.circle.fill")
                .foregroundStyle(Tokens.primary)
            Text(notice)
                .font(.footnote)
                .foregroundStyle(Tokens.textSecondary)
            Spacer()
            Button {
                bath.notice = nil
            } label: {
                Image(systemName: "xmark")
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(Tokens.textTertiary)
            }
            .buttonStyle(.plain)
        }
        .padding(12)
        .background(Tokens.primary.opacity(0.10),
                    in: RoundedRectangle(cornerRadius: 14,
                                         style: .continuous))
    }

    private var bluetoothGuidance: (text: String, showSettings: Bool)? {
        guard bath.phase == .idle || bath.phase == .finished else {
            return nil
        }
        switch bath.bluetoothState {
        case .poweredOff:
            return ("蓝牙未开启，连接洗浴设备前请先打开蓝牙"
                    + "（可从屏幕右上角下滑打开控制中心）", false)
        case .unauthorized:
            return ("未获得蓝牙权限，请在系统设置中允许工商通使用蓝牙", true)
        case .unsupported:
            return ("这台设备不支持蓝牙，无法使用蓝牙洗浴", false)
        default:
            return nil
        }
    }

    private func guidanceRow(_ guidance: (text: String, showSettings: Bool))
        -> some View {
        HStack(alignment: .top, spacing: 8) {
            Image(systemName: "antenna.radiowaves.left.and.right")
                .foregroundStyle(Tokens.amber)
            Text(guidance.text)
                .font(.footnote)
                .foregroundStyle(Tokens.textSecondary)
            Spacer()
            if guidance.showSettings {
                Button("去设置") {
                    if let url = URL(
                        string: UIApplication.openSettingsURLString) {
                        UIApplication.shared.open(url)
                    }
                }
                .font(.footnote.weight(.semibold))
                .foregroundStyle(Tokens.primary)
            }
        }
        .padding(12)
        .background(Tokens.amber.opacity(0.10),
                    in: RoundedRectangle(cornerRadius: 14,
                                         style: .continuous))
    }

    private func elapsedText(_ seconds: Int) -> String {
        if seconds >= 3600 {
            return String(format: "%d:%02d:%02d",
                          seconds / 3600, (seconds / 60) % 60, seconds % 60)
        }
        return String(format: "%02d:%02d", seconds / 60, seconds % 60)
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
}
