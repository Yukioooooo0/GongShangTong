import SwiftUI

/// 请假状态文案与胶囊颜色（examination_state 枚举见 docs/leave-api.md）。
enum LeaveStateStyle {
    static func text(_ state: Int) -> String {
        switch state {
        case -1: return "审批中"
        case 0: return "待审批"
        case 1: return "已撤销"
        case 2: return "被驳回"
        default: return "已通过"
        }
    }

    static func color(_ state: Int) -> Color {
        switch state {
        case -1, 0: return Tokens.amber
        case 1: return Tokens.textTertiary
        case 2: return Tokens.brickRed
        default: return Tokens.primary
        }
    }
}

struct LeaveView: View {
    @EnvironmentObject private var state: AppState
    @State private var showApply = false

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 14) {
                    header
                    if state.hasLeaveCredential {
                        if let error = state.leaveError {
                            errorCard(error)
                        }
                        statusCard
                        waitingEliminateSection
                        pendingEliminateSection
                        applyButton
                        pendingSection
                        historySection
                    } else {
                        emptyCard
                    }
                }
                .padding(16)
            }
            .background(Tokens.background)
            .navigationBarHidden(true)
            .refreshable { await state.refreshLeave() }
            .task { await state.refreshLeave() }
            .sheet(isPresented: $showApply) {
                LeaveApplyView()
                    .environmentObject(state)
            }
        }
    }

    private var header: some View {
        HStack(alignment: .top) {
            VStack(alignment: .leading, spacing: 2) {
                Text(state.leaveStudent?.className ?? "学生工作处")
                    .font(.subheadline)
                    .foregroundStyle(Tokens.textSecondary)
                Text("请假")
                    .font(.system(size: 34, weight: .bold))
                    .foregroundStyle(Tokens.textPrimary)
            }
            Spacer()
        }
    }

    private var emptyCard: some View {
        VStack(alignment: .leading, spacing: 10) {
            Image(systemName: "doc.text")
                .font(.system(size: 32, weight: .light))
                .foregroundStyle(Tokens.textTertiary)
            Text("还没有添加请假账号")
                .font(.headline)
                .foregroundStyle(Tokens.textPrimary)
            Text("到首页右上角头像的账号页，添加请假平台的学号和密码，这里就能看请假记录、直接申请请假。")
                .font(.subheadline)
                .foregroundStyle(Tokens.textSecondary)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(16)
        .yigeCard()
    }

    private func errorCard(_ message: String) -> some View {
        HStack(spacing: 10) {
            Image(systemName: "exclamationmark.triangle")
                .foregroundStyle(Tokens.brickRed)
            Text(message)
                .font(.footnote)
                .foregroundStyle(Tokens.textPrimary)
            Spacer()
            Button("重试") { Task { await state.refreshLeave() } }
                .font(.footnote.weight(.semibold))
                .foregroundStyle(Tokens.primary)
        }
        .padding(14)
        .yigeCard()
    }

    /// 顶部状态卡：在校状态 + 本学期统计。
    private var statusCard: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack {
                Text(onLeaveNow ? "请假中" : "在校 · 正常")
                    .font(.headline)
                    .foregroundStyle(Tokens.textPrimary)
                Spacer()
                if state.isLoadingLeave {
                    ProgressView().controlSize(.small)
                }
            }
            HStack(spacing: 0) {
                stat(value: "\(state.leaveRecords.count)", label: "本学期请假")
                Divider().frame(height: 36)
                stat(value: "\(approvedCount)", label: "已通过")
                Divider().frame(height: 36)
                stat(value: "\(pendingRecords.count)", label: "审批中")
            }
        }
        .padding(16)
        .yigeCard()
    }

    private func stat(value: String, label: String) -> some View {
        VStack(spacing: 2) {
            Text(value)
                .font(.title3.weight(.bold))
                .monospacedDigit()
                .foregroundStyle(Tokens.textPrimary)
            Text(label)
                .font(.caption)
                .foregroundStyle(Tokens.textTertiary)
        }
        .frame(maxWidth: .infinity)
    }

    private var approvedCount: Int {
        state.leaveRecords.filter { $0.state >= 3 }.count
    }

    private var pendingRecords: [LeaveRecord] {
        state.leaveRecords.filter { $0.isPending }
    }

    private var historyRecords: [LeaveRecord] {
        state.leaveRecords.filter { !$0.isPending }
    }

    /// 有已通过且当前时间落在请假区间内，视为请假中。
    private var onLeaveNow: Bool {
        let now = Date()
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX")
        f.dateFormat = "yyyy-MM-dd HH:mm:ss"
        return state.leaveRecords.contains { record in
            guard record.state >= 3,
                  let begin = f.date(from: record.beginTime),
                  let end = f.date(from: record.endTime) else { return false }
            return begin <= now && now <= end
        }
    }

    private var applyButton: some View {
        Button {
            showApply = true
        } label: {
            Text("申请请假")
                .font(.headline)
                .foregroundStyle(Tokens.onPrimary)
                .frame(maxWidth: .infinity)
                .padding(.vertical, 15)
                .background(Tokens.primary, in: RoundedRectangle(cornerRadius: 16))
        }
    }

    /// 待销假提醒：有待销假时在状态卡下提示，点进详情提交销假。
    @ViewBuilder
    private var waitingEliminateSection: some View {
        let waiting = state.waitingEliminateRecords
        if !waiting.isEmpty {
            VStack(alignment: .leading, spacing: 10) {
                HStack(spacing: 8) {
                    Image(systemName: "exclamationmark.circle.fill")
                        .foregroundStyle(Tokens.amber)
                    Text("有 \(waiting.count) 条待销假")
                        .font(.headline)
                        .foregroundStyle(Tokens.textPrimary)
                    Spacer()
                    StatusPill(text: "待销假", color: Tokens.amber)
                }
                Text("返校后记得销假，点下面记录进详情提交。")
                    .font(.footnote)
                    .foregroundStyle(Tokens.textSecondary)
                ForEach(waiting) { item in
                    NavigationLink {
                        LeaveDetailView(record: leaveRecord(for: item))
                    } label: {
                        HStack(spacing: 8) {
                            Text("\(item.typeText) · \(shortDateText(item.beginTime)) — \(shortDateText(item.endTime))")
                                .font(.subheadline)
                                .foregroundStyle(Tokens.textPrimary)
                            Spacer()
                            Image(systemName: "chevron.right")
                                .font(.caption.weight(.semibold))
                                .foregroundStyle(Tokens.textTertiary)
                        }
                        .padding(.vertical, 4)
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                }
            }
            .padding(16)
            .yigeCard()
        }
    }

    /// 销假审批中提醒：已提交销假、等老师审批时显示，销假通过后消失。
    /// 样式与待销假提醒卡一致，点记录进详情。
    @ViewBuilder
    private var pendingEliminateSection: some View {
        let pending = state.eliminateRecords.filter { $0.state == 0 }
        if !pending.isEmpty {
            VStack(alignment: .leading, spacing: 10) {
                HStack(spacing: 8) {
                    Image(systemName: "clock.fill")
                        .foregroundStyle(Tokens.amber)
                    Text("有 \(pending.count) 条销假审批中")
                        .font(.headline)
                        .foregroundStyle(Tokens.textPrimary)
                    Spacer()
                    StatusPill(text: "销假审批中", color: Tokens.amber)
                }
                Text("销假申请已提交，等待老师审批，通过后这里自动消失。")
                    .font(.footnote)
                    .foregroundStyle(Tokens.textSecondary)
                ForEach(pending) { item in
                    NavigationLink {
                        LeaveDetailView(record: leaveRecord(for: item))
                    } label: {
                        HStack(spacing: 8) {
                            Text("\(item.typeText) · \(shortDateText(item.beginTime)) — \(shortDateText(item.endTime))")
                                .font(.subheadline)
                                .foregroundStyle(Tokens.textPrimary)
                            Spacer()
                            Image(systemName: "chevron.right")
                                .font(.caption.weight(.semibold))
                                .foregroundStyle(Tokens.textTertiary)
                        }
                        .padding(.vertical, 4)
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                }
            }
            .padding(16)
            .yigeCard()
        }
    }

    private func leaveRecord(for item: EliminateRecord) -> LeaveRecord {
        if let match = state.leaveRecords.first(where: { $0.id == item.id }) {
            return match
        }
        return LeaveRecord(id: item.id, type: item.type, state: 3,
                           hours: item.hours, gateType: item.gateType,
                           applyTime: item.applyTime,
                           beginTime: item.beginTime, endTime: item.endTime)
    }

    private func shortDateText(_ text: String) -> String {
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX")
        f.dateFormat = "yyyy-MM-dd HH:mm:ss"
        guard let date = f.date(from: text) else { return text }
        let out = DateFormatter()
        out.locale = Locale(identifier: "zh_CN")
        out.dateFormat = "M月d日"
        return out.string(from: date)
    }

    @ViewBuilder
    private var pendingSection: some View {
        if !pendingRecords.isEmpty {
            sectionTitle("审批中 · \(pendingRecords.count) 条")
            ForEach(pendingRecords) { record in
                NavigationLink {
                    LeaveDetailView(record: record)
                } label: {
                    LeaveRecordRow(record: record)
                }
                .buttonStyle(.plain)
            }
        }
    }

    @ViewBuilder
    private var historySection: some View {
        sectionTitle("记录 · 本学期")
        if historyRecords.isEmpty {
            Text(state.isLoadingLeave ? "正在加载…" : "暂无请假记录")
                .font(.subheadline)
                .foregroundStyle(Tokens.textSecondary)
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(16)
                .yigeCard()
        } else {
            ForEach(historyRecords) { record in
                NavigationLink {
                    LeaveDetailView(record: record)
                } label: {
                    LeaveRecordRow(record: record)
                }
                .buttonStyle(.plain)
            }
        }
    }

    private func sectionTitle(_ text: String) -> some View {
        Text(text)
            .font(.headline)
            .foregroundStyle(Tokens.textPrimary)
            .padding(.top, 4)
    }
}

struct LeaveRecordRow: View {
    let record: LeaveRecord

    var body: some View {
        HStack(spacing: 12) {
            VStack(alignment: .leading, spacing: 3) {
                Text("\(record.typeText) · \(shortDate(record.beginTime))")
                    .font(.subheadline.weight(.semibold))
                    .foregroundStyle(Tokens.textPrimary)
                Text(subtitle)
                    .font(.footnote)
                    .foregroundStyle(Tokens.textTertiary)
            }
            Spacer()
            StatusPill(text: LeaveStateStyle.text(record.state),
                       color: LeaveStateStyle.color(record.state))
            Image(systemName: "chevron.right")
                .font(.caption.weight(.semibold))
                .foregroundStyle(Tokens.textTertiary)
        }
        .padding(16)
        .yigeCard()
    }

    private var subtitle: String {
        var parts = ["\(shortDate(record.beginTime)) — \(shortDate(record.endTime))"]
        if let hours = record.hours {
            parts.append(String(format: "%.1f 小时", hours))
        }
        if record.gateType == 1 { parts.append("出校门") }
        return parts.joined(separator: " · ")
    }

    /// "2026-12-22 08:00:00" -> "12月22日"
    private func shortDate(_ text: String) -> String {
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX")
        f.dateFormat = "yyyy-MM-dd HH:mm:ss"
        guard let date = f.date(from: text) else { return text }
        let out = DateFormatter()
        out.locale = Locale(identifier: "zh_CN")
        out.dateFormat = "M月d日"
        return out.string(from: date)
    }
}

// MARK: - 申请请假弹层

struct LeaveApplyView: View {
    @EnvironmentObject private var state: AppState
    @Environment(\.dismiss) private var dismiss

    @State private var type = 1                 // 1 事假 / 2 病假
    @State private var gateType = 1             // 1 出校门 / 2 不出
    @State private var start = Date()
    @State private var end = Date().addingTimeInterval(8 * 3600)
    @State private var phone = ""
    @State private var parentKnown = 1          // 1 是 / 2 否
    @State private var parentPhone = ""
    @State private var note = ""
    @State private var submitting = false
    @State private var alertMessage: String?
    @FocusState private var focusedField: Field?

    private enum Field {
        case phone, parentPhone, note
    }

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 14) {
                    fieldLabel("请假类型")
                    YigeSegmented(selection: $type,
                                  options: [(1, "事假"), (2, "病假")])

                    fieldLabel("是否出校门")
                    YigeSegmented(selection: $gateType,
                                  options: [(1, "出校门"), (2, "不出校门")])

                    VStack(spacing: 0) {
                        DatePicker("开始时间", selection: $start)
                            .padding(.vertical, 6)
                        Divider()
                        DatePicker("结束时间", selection: $end)
                            .padding(.vertical, 6)
                    }
                    .padding(.horizontal, 14)
                    .yigeCard()

                    textField("联系电话", text: $phone, field: .phone)

                    fieldLabel("家长是否知晓")
                    YigeSegmented(selection: $parentKnown,
                                  options: [(1, "是"), (2, "否")])

                    textField("家长电话", text: $parentPhone, field: .parentPhone)

                    VStack(alignment: .leading, spacing: 6) {
                        HStack {
                            fieldLabel("请假事由")
                            Spacer()
                            Text("\(note.count)/150")
                                .font(.caption)
                                .monospacedDigit()
                                .foregroundStyle(note.count > 150
                                                 ? Tokens.brickRed : Tokens.textTertiary)
                        }
                        TextEditor(text: $note)
                            .focused($focusedField, equals: .note)
                            .frame(minHeight: 90)
                            .scrollContentBackground(.hidden)
                            .padding(8)
                            .background(Tokens.card,
                                        in: RoundedRectangle(cornerRadius: 14))
                            .overlay(
                                RoundedRectangle(cornerRadius: 14)
                                    .stroke(Tokens.hairline, lineWidth: 0.5))
                    }

                    Button {
                        Task { await submit() }
                    } label: {
                        Text(submitting ? "提交中…" : "提交请假")
                            .font(.headline)
                            .foregroundStyle(Tokens.onPrimary)
                            .frame(maxWidth: .infinity)
                            .padding(.vertical, 15)
                            .background(Tokens.primary,
                                        in: RoundedRectangle(cornerRadius: 16))
                    }
                    .disabled(submitting)
                    .opacity(submitting ? 0.6 : 1)
                    .padding(.top, 6)
                }
                .padding(16)
            }
            .scrollDismissesKeyboard(.interactively)
            .background(Tokens.background)
            .navigationTitle("申请请假")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarLeading) {
                    Button("取消") { dismiss() }
                }
            }
            .alert("提示", isPresented: Binding(
                get: { alertMessage != nil },
                set: { if !$0 { alertMessage = nil } })) {
                Button("好", role: .cancel) {}
            } message: {
                Text(alertMessage ?? "")
            }
        }
    }

    private func fieldLabel(_ text: String) -> some View {
        Text(text)
            .font(.subheadline.weight(.semibold))
            .foregroundStyle(Tokens.textSecondary)
    }

    /// 电话输入框：普通键盘（可自由切换输入法），输入时只保留数字。
    private func textField(_ placeholder: String, text: Binding<String>,
                           field: Field) -> some View {
        TextField(placeholder, text: text)
            .keyboardType(.default)
            .onChange(of: text.wrappedValue) { _, newValue in
                let digits = newValue.filter { $0.isASCII && $0.isNumber }
                if digits != newValue {
                    text.wrappedValue = digits
                }
            }
            .focused($focusedField, equals: field)
            .padding(14)
            .background(Tokens.card, in: RoundedRectangle(cornerRadius: 14))
            .overlay(
                RoundedRectangle(cornerRadius: 14)
                    .stroke(Tokens.hairline, lineWidth: 0.5))
    }

    private func submit() async {
        // 全部必填，逐项校验（原网页 gateType 校验失效的 bug 不复刻）。
        let trimmedPhone = phone.trimmingCharacters(in: .whitespaces)
        let trimmedParentPhone = parentPhone.trimmingCharacters(in: .whitespaces)
        let trimmedNote = note.trimmingCharacters(in: .whitespacesAndNewlines)
        if trimmedPhone.isEmpty {
            alertMessage = "请填写联系电话"
            return
        }
        if trimmedParentPhone.isEmpty {
            alertMessage = "请填写家长电话"
            return
        }
        if trimmedNote.isEmpty {
            alertMessage = "请填写请假事由"
            return
        }
        if trimmedNote.count > 150 {
            alertMessage = "请假事由最多 150 字"
            return
        }
        if end <= start {
            alertMessage = "结束时间要晚于开始时间"
            return
        }
        submitting = true
        defer { submitting = false }
        do {
            try await state.submitLeave(LeaveSubmission(
                type: type,
                gateType: gateType,
                phone: trimmedPhone,
                start: start,
                end: end,
                parentKnown: parentKnown,
                parentPhone: trimmedParentPhone,
                note: trimmedNote))
            dismiss()
        } catch {
            alertMessage = error.userFacingMessage
        }
    }
}

// MARK: - 请假详情

struct LeaveDetailView: View {
    @EnvironmentObject private var state: AppState
    @Environment(\.dismiss) private var dismiss
    let record: LeaveRecord

    @State private var detail: LeaveDetail?
    @State private var eliminate: EliminateDetail?
    @State private var loadError: String?
    @State private var showRevokeConfirm = false
    @State private var showEliminateConfirm = false
    @State private var showEliminateRevokeConfirm = false
    @State private var revoking = false
    @State private var eliminateBusy = false
    @State private var alertMessage: String?

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                headerCard
                if let detail {
                    infoCard(detail)
                    if detail.state >= 3 {
                        cancellationCard
                    }
                    if detail.state == 0 {
                        revokeButton
                    }
                } else if let loadError {
                    Text(loadError)
                        .font(.footnote)
                        .foregroundStyle(Tokens.brickRed)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .padding(16)
                        .yigeCard()
                } else {
                    HStack {
                        Spacer()
                        ProgressView()
                        Spacer()
                    }
                    .padding(.vertical, 24)
                }
            }
            .padding(16)
        }
        .background(Tokens.background)
        .navigationTitle("请假详情")
        .navigationBarTitleDisplayMode(.inline)
        .task { await load() }
        // 确认弹窗统一用居中 .alert：confirmationDialog 在 iPhone 上
        // 会锚定成顶部气泡（LIANG 真机截图），位置异常。
        .alert("撤销这条请假申请？", isPresented: $showRevokeConfirm) {
            Button("撤销申请", role: .destructive) {
                Task { await revoke() }
            }
            Button("取消", role: .cancel) {}
        } message: {
            Text("撤销后这条请假申请作废，如需请假要重新申请。")
        }
        .alert(eliminateConfirmTitle, isPresented: $showEliminateConfirm) {
            Button("提交销假") {
                Task { await submitEliminate() }
            }
            Button("取消", role: .cancel) {}
        } message: {
            Text("提交后等待老师审批销假。")
        }
        .alert("撤销这条销假申请？", isPresented: $showEliminateRevokeConfirm) {
            Button("撤销销假", role: .destructive) {
                Task { await revokeEliminate() }
            }
            Button("取消", role: .cancel) {}
        } message: {
            Text("撤销后可重新提交销假。")
        }
        .alert("提示", isPresented: Binding(
            get: { alertMessage != nil },
            set: { if !$0 { alertMessage = nil } })) {
            Button("好", role: .cancel) {}
        } message: {
            Text(alertMessage ?? "")
        }
    }

    private var headerCard: some View {
        HStack(alignment: .top) {
            VStack(alignment: .leading, spacing: 4) {
                Text("\(record.typeText) · \(LeaveStateStyle.text(record.state))")
                    .font(.title3.weight(.bold))
                    .foregroundStyle(Tokens.textPrimary)
                Text("\(record.beginTime) — \(record.endTime)")
                    .font(.footnote)
                    .monospacedDigit()
                    .foregroundStyle(Tokens.textSecondary)
            }
            Spacer()
            StatusPill(text: LeaveStateStyle.text(record.state),
                       color: LeaveStateStyle.color(record.state))
        }
        .padding(16)
        .yigeCard()
    }

    private func infoCard(_ detail: LeaveDetail) -> some View {
        VStack(spacing: 0) {
            row("提交人", detail.submitter)
            row("请假类型", detail.typeText)
            row("是否出校门", detail.gateType == 1 ? "出校门" : "不出校门")
            if let hours = detail.hours {
                row("请假时长", String(format: "%.1f 小时", hours))
            }
            row("开始时间", detail.beginTime)
            row("结束时间", detail.endTime)
            row("提交时间", detail.applyTime)
            row("联系电话", detail.phone)
            row("家长是否知晓", detail.parentKnown == 1 ? "是" : "否")
            row("家长电话", detail.parentPhone)
            row("请假事由", detail.reason)
            if let approver = detail.approver {
                row("审批人", approver)
            }
            if let approveTime = detail.approveTime {
                row("审批时间", approveTime)
            }
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 6)
        .yigeCard()
    }

    private func row(_ label: String, _ value: String) -> some View {
        HStack(alignment: .top, spacing: 12) {
            Text(label)
                .font(.subheadline)
                .foregroundStyle(Tokens.textSecondary)
                .frame(width: 92, alignment: .leading)
            Text(value.isEmpty ? "—" : value)
                .font(.subheadline)
                .foregroundStyle(Tokens.textPrimary)
            Spacer()
        }
        .padding(.vertical, 9)
    }

    /// 销假卡：按销假状态显示待销假/待审批/已撤销/被驳回/已销假与对应操作。
    private var cancellationCard: some View {
        let item = state.eliminateRecord(forLeaveId: record.id)
        let elimState = eliminate?.state ?? item?.state
        return VStack(alignment: .leading, spacing: 12) {
            HStack(spacing: 10) {
                Image(systemName: "checkmark.seal")
                    .foregroundStyle(eliminateColor(elimState))
                    .frame(width: 22)
                VStack(alignment: .leading, spacing: 2) {
                    Text("销假")
                        .font(.subheadline.weight(.semibold))
                        .foregroundStyle(Tokens.textPrimary)
                    Text(eliminateHint(elimState))
                        .font(.footnote)
                        .foregroundStyle(Tokens.textSecondary)
                }
                Spacer()
                StatusPill(text: eliminateStateText(elimState),
                           color: eliminateColor(elimState))
            }
            if let eliminate, let approver = eliminate.approver {
                Text("销假审批人 \(approver)\(eliminate.approveTime.map { " · \($0)" } ?? "")")
                    .font(.footnote)
                    .foregroundStyle(Tokens.textTertiary)
            }
            eliminateAction(elimState)
        }
        .padding(16)
        .yigeCard()
    }

    private func eliminateStateText(_ elimState: Int?) -> String {
        switch elimState {
        case nil: return "待销假"
        case 0: return "销假待审批"
        case 1: return "销假已撤销"
        case 2: return "销假被驳回"
        default: return "已销假"
        }
    }

    private func eliminateColor(_ elimState: Int?) -> Color {
        switch elimState {
        case nil, 0: return Tokens.amber
        case 1: return Tokens.textTertiary
        case 2: return Tokens.brickRed
        default: return Tokens.primary
        }
    }

    private func eliminateHint(_ elimState: Int?) -> String {
        switch elimState {
        case nil: return "请假已通过，返校后提交销假"
        case 0: return "销假申请已提交，等待审批"
        case 1: return "销假申请已撤销，可再次提交"
        case 2: return "销假申请被驳回，可再次提交"
        default: return "销假已完成"
        }
    }

    @ViewBuilder
    private func eliminateAction(_ elimState: Int?) -> some View {
        switch elimState {
        case nil:
            eliminateButton(title: eliminateBusy ? "提交中…" : "提交销假") {
                showEliminateConfirm = true
            }
        case 0:
            Button(role: .destructive) {
                showEliminateRevokeConfirm = true
            } label: {
                Text(eliminateBusy ? "撤销中…" : "撤销销假申请")
                    .font(.subheadline.weight(.semibold))
                    .foregroundStyle(Tokens.brickRed)
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 12)
                    .background(Tokens.brickRed.opacity(0.1),
                                in: RoundedRectangle(cornerRadius: 14))
            }
            .disabled(eliminateBusy)
        case 1, 2:
            eliminateButton(title: eliminateBusy ? "提交中…" : "再次提交销假") {
                showEliminateConfirm = true
            }
        default:
            EmptyView()
        }
    }

    private func eliminateButton(title: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Text(title)
                .font(.subheadline.weight(.semibold))
                .foregroundStyle(Tokens.onPrimary)
                .frame(maxWidth: .infinity)
                .padding(.vertical, 12)
                .background(Tokens.primary, in: RoundedRectangle(cornerRadius: 14))
        }
        .disabled(eliminateBusy)
        .opacity(eliminateBusy ? 0.6 : 1)
    }

    private var eliminateConfirmTitle: String {
        let elimState = eliminate?.state
            ?? state.eliminateRecord(forLeaveId: record.id)?.state
        return elimState == 1 || elimState == 2
            ? "再次提交销假申请？" : "提交销假申请？"
    }

    private func submitEliminate() async {
        eliminateBusy = true
        defer { eliminateBusy = false }
        do {
            let elimState = eliminate?.state
                ?? state.eliminateRecord(forLeaveId: record.id)?.state
            if elimState == 1 || elimState == 2 {
                // 再次提交要 xjid，先取销假详情拿到。
                var xjid = eliminate?.xjid
                if xjid == nil {
                    let fetched = try await state.eliminateDetail(
                        id: record.id, waiting: false)
                    eliminate = fetched
                    xjid = fetched.xjid
                }
                guard let xjid else {
                    alertMessage = "没拿到销假编号，请下拉刷新后重试"
                    return
                }
                try await state.resubmitEliminate(xjid: xjid, qjid: record.id)
            } else {
                try await state.submitEliminate(qjid: record.id)
            }
            await loadEliminate()
        } catch {
            alertMessage = error.userFacingMessage
        }
    }

    private func revokeEliminate() async {
        eliminateBusy = true
        defer { eliminateBusy = false }
        do {
            var xjid = eliminate?.xjid
            if xjid == nil {
                let fetched = try await state.eliminateDetail(
                    id: record.id, waiting: false)
                eliminate = fetched
                xjid = fetched.xjid
            }
            guard let xjid else {
                alertMessage = "没拿到销假编号，请下拉刷新后重试"
                return
            }
            try await state.revokeEliminate(xjid: xjid)
            await loadEliminate()
        } catch {
            alertMessage = error.userFacingMessage
        }
    }

    private var revokeButton: some View {
        Button(role: .destructive) {
            showRevokeConfirm = true
        } label: {
            Text(revoking ? "撤销中…" : "撤销申请")
                .font(.headline)
                .foregroundStyle(Tokens.brickRed)
                .frame(maxWidth: .infinity)
                .padding(.vertical, 15)
                .background(Tokens.card, in: RoundedRectangle(cornerRadius: 16))
                .overlay(
                    RoundedRectangle(cornerRadius: 16)
                        .stroke(Tokens.hairline, lineWidth: 0.5))
        }
        .disabled(revoking)
        .opacity(revoking ? 0.6 : 1)
    }

    private func load() async {
        do {
            detail = try await state.leaveDetail(id: record.id)
            if (detail?.state ?? record.state) >= 3 {
                await loadEliminate()
            }
        } catch let error as LeaveError where error.isCancelled {
            return
        } catch is CancellationError {
            return
        } catch {
            loadError = error.userFacingMessage
        }
    }

    /// 拉销假详情：待销假走 dxjInfo，已提交走 Info；失败不挡请假详情展示。
    private func loadEliminate() async {
        let waiting = state.eliminateRecord(forLeaveId: record.id)?.isWaiting ?? true
        eliminate = try? await state.eliminateDetail(id: record.id, waiting: waiting)
    }

    private func revoke() async {
        revoking = true
        defer { revoking = false }
        do {
            try await state.revokeLeave(id: record.id)
            dismiss()
        } catch {
            alertMessage = error.userFacingMessage
        }
    }
}
