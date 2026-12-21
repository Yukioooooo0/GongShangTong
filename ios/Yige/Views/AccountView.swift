import SwiftUI
import UIKit
import UniformTypeIdentifiers

/// 右上角账号按钮：各 Tab 共用，点击打开「账号」页。
struct AccountButton: View {
    @EnvironmentObject private var state: AppState
    @State private var showAccount = false

    var body: some View {
        Button {
            showAccount = true
        } label: {
            if state.isLoggedIn {
                Text(String(state.account?.name.prefix(1) ?? "格"))
                    .font(.headline)
                    .foregroundStyle(Tokens.onPrimary)
                    .frame(width: 38, height: 38)
                    .background(Tokens.primary, in: Circle())
            } else {
                Image(systemName: "person.crop.circle")
                    .font(.system(size: 30, weight: .light))
                    .foregroundStyle(Tokens.textSecondary)
                    .frame(width: 38, height: 38)
            }
        }
        .accessibilityLabel("账号")
        .sheet(isPresented: $showAccount) {
            AccountView()
                .environmentObject(state)
        }
    }
}

/// 未登录空状态卡：说明 + 「登录完美校园」入口（sheet 打开登录页）。
struct LoginPromptCard: View {
    @EnvironmentObject private var state: AppState
    let message: String
    @State private var showLogin = false

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(spacing: 8) {
                Image(systemName: "person.crop.circle.badge.questionmark")
                    .foregroundStyle(Tokens.primary)
                Text(state.sessionExpired ? "登录已失效" : "尚未登录完美校园")
                    .font(.headline)
                    .foregroundStyle(Tokens.textPrimary)
            }
            Text(message)
                .font(.subheadline)
                .foregroundStyle(Tokens.textSecondary)
            Button {
                showLogin = true
            } label: {
                Text("登录完美校园")
                    .font(.subheadline.weight(.semibold))
                    .foregroundStyle(Tokens.onPrimary)
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 11)
                    .background(Tokens.primary, in: RoundedRectangle(cornerRadius: 14))
            }
        }
        .padding(16)
        .yigeCard()
        .sheet(isPresented: $showLogin) {
            LoginSheet()
                .environmentObject(state)
        }
    }
}

/// 登录页 sheet 包装：带关闭按钮，登录成功自动关闭。
struct LoginSheet: View {
    @EnvironmentObject private var state: AppState
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        ZStack(alignment: .topTrailing) {
            LoginView()
            Button {
                dismiss()
            } label: {
                Image(systemName: "xmark.circle.fill")
                    .font(.system(size: 26))
                    .foregroundStyle(Tokens.textTertiary)
            }
            .accessibilityLabel("关闭")
            .padding(.top, 16)
            .padding(.trailing, 20)
        }
        .onChange(of: state.isLoggedIn) { _, loggedIn in
            if loggedIn { dismiss() }
        }
    }
}

/// 「账号」页：完美校园与请假平台两个账号区块。
struct AccountView: View {
    @EnvironmentObject private var state: AppState
    @EnvironmentObject private var themeManager: ThemeManager
    @Environment(\.dismiss) private var dismiss
    @State private var showLogin = false
    @State private var leaveCredential: LeaveCredential?
    @State private var editingLeave = false
    @State private var studentId = ""
    @State private var password = ""
    @State private var showLogoutConfirm = false
    @State private var showClearLeaveConfirm = false
    @State private var checkingUpdate = false
    @State private var availableUpdate: UpdateInfo?
    @State private var updateMessage: UpdateMessage?
    @State private var showAppLog = false
    @ObservedObject private var appLog = AppLog.shared

    /// 手动检查的中文结果提示（已是最新 / 检查失败）。
    private struct UpdateMessage: Identifiable {
        let title: String
        let message: String
        var id: String { title }
    }
    @FocusState private var focusedField: Field?

    private enum Field {
        case studentId, password
    }

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 14) {
                    wanxiaoSection
                    leaveSection
                    reminderSection
                    themeSection
                    updateSection
                }
                .padding(16)
            }
            .scrollDismissesKeyboard(.interactively)
            .background(Tokens.background)
            .navigationTitle("账号")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    Button("完成") { dismiss() }
                        .foregroundStyle(Tokens.primary)
                }
            }
        }
        .onAppear {
            leaveCredential = KeychainStore.loadLeaveCredential()
        }
        .sheet(isPresented: $showLogin) {
            LoginSheet()
                .environmentObject(state)
        }
        // 确认弹窗统一居中 .alert，不用 confirmationDialog（顶部气泡位置异常）。
        .alert("退出完美校园登录？", isPresented: $showLogoutConfirm) {
            Button("退出登录", role: .destructive) {
                AppLog.shared.log(module: "账号", action: "退出完美校园登录",
                                  result: "已操作")
                state.logout()
            }
            Button("取消", role: .cancel) {}
        } message: {
            Text("退出后首页和生活页不再显示校园卡与水电数据，可随时重新登录。")
        }
        .alert("清除请假账号？", isPresented: $showClearLeaveConfirm) {
            Button("清除", role: .destructive) {
                AppLog.shared.log(module: "账号", action: "清除请假账号",
                                  result: "已操作")
                KeychainStore.clearLeaveCredential()
                leaveCredential = nil
                state.syncLeaveCredentialFlag()
                studentId = ""
                password = ""
            }
            Button("取消", role: .cancel) {}
        } message: {
            Text("本机保存的学号密码会被删除，请假页将无法自动登录。")
        }
        .updateAlert(item: $availableUpdate)
        .alert(
            updateMessage?.title ?? "",
            isPresented: Binding(
                get: { updateMessage != nil },
                set: { if !$0 { updateMessage = nil } })
        ) {
            Button("好", role: .cancel) {}
        } message: {
            if let result = updateMessage {
                Text(result.message)
            }
        }
    }

    // MARK: - 完美校园

    private var wanxiaoSection: some View {
        VStack(alignment: .leading, spacing: 12) {
            sectionHeader(icon: "creditcard", title: "完美校园")
            if let account = state.account {
                HStack(spacing: 12) {
                    Text(String(account.name.prefix(1)))
                        .font(.headline)
                        .foregroundStyle(Tokens.onPrimary)
                        .frame(width: 42, height: 42)
                        .background(Tokens.primary, in: Circle())
                    VStack(alignment: .leading, spacing: 2) {
                        Text(account.name)
                            .font(.headline)
                            .foregroundStyle(Tokens.textPrimary)
                        Text(account.mobile)
                            .font(.subheadline)
                            .monospacedDigit()
                            .foregroundStyle(Tokens.textSecondary)
                    }
                    Spacer()
                    if state.isLoggedIn {
                        StatusPill(text: "已登录", color: Tokens.primary)
                    } else {
                        StatusPill(text: "未登录", color: Tokens.amber)
                    }
                }
                if state.sessionExpired {
                    Text("登录已失效，请重新登录后查看水电与热水。")
                        .font(.subheadline)
                        .foregroundStyle(Tokens.textSecondary)
                    Button {
                        showLogin = true
                    } label: {
                        Text("重新登录")
                            .font(.subheadline.weight(.semibold))
                            .foregroundStyle(Tokens.onPrimary)
                            .frame(maxWidth: .infinity)
                            .padding(.vertical, 11)
                            .background(Tokens.primary,
                                        in: RoundedRectangle(cornerRadius: 14))
                    }
                }
                Button(role: .destructive) {
                    showLogoutConfirm = true
                } label: {
                    Text("退出登录")
                        .font(.subheadline.weight(.semibold))
                        .foregroundStyle(Tokens.brickRed)
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 11)
                        .background(Tokens.brickRed.opacity(0.1),
                                    in: RoundedRectangle(cornerRadius: 14))
                }
            } else {
                Text("登录后可查看校园卡余额与宿舍水电。")
                    .font(.subheadline)
                    .foregroundStyle(Tokens.textSecondary)
                Button {
                    showLogin = true
                } label: {
                    Text("登录完美校园")
                        .font(.subheadline.weight(.semibold))
                        .foregroundStyle(Tokens.onPrimary)
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 11)
                        .background(Tokens.primary, in: RoundedRectangle(cornerRadius: 14))
                }
            }
        }
        .padding(16)
        .yigeCard()
    }

    // MARK: - 请假平台

    private var leaveSection: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack(spacing: 8) {
                Image(systemName: "doc.text")
                    .foregroundStyle(Tokens.primary)
                Text("请假平台")
                    .font(.headline)
                    .foregroundStyle(Tokens.textPrimary)
                Spacer()
                StatusPill(text: "已接入", color: Tokens.primary)
            }
            if let credential = leaveCredential, !editingLeave {
                HStack(spacing: 10) {
                    Text("学号")
                        .font(.subheadline)
                        .foregroundStyle(Tokens.textSecondary)
                    Spacer()
                    Text(credential.studentId)
                        .font(.headline)
                        .monospacedDigit()
                        .foregroundStyle(Tokens.textPrimary)
                }
                Text("密码已保存在本机钥匙串，请假页会自动登录使用。")
                    .font(.footnote)
                    .foregroundStyle(Tokens.textTertiary)
                HStack(spacing: 10) {
                    Button {
                        studentId = credential.studentId
                        password = ""
                        editingLeave = true
                    } label: {
                        Text("更换账号")
                            .font(.subheadline.weight(.semibold))
                            .foregroundStyle(Tokens.primary)
                            .frame(maxWidth: .infinity)
                            .padding(.vertical, 11)
                            .background(Tokens.primary.opacity(0.1),
                                        in: RoundedRectangle(cornerRadius: 14))
                    }
                    Button(role: .destructive) {
                        showClearLeaveConfirm = true
                    } label: {
                        Text("清除")
                            .font(.subheadline.weight(.semibold))
                            .foregroundStyle(Tokens.brickRed)
                            .frame(maxWidth: .infinity)
                            .padding(.vertical, 11)
                            .background(Tokens.brickRed.opacity(0.1),
                                        in: RoundedRectangle(cornerRadius: 14))
                    }
                }
            } else {
                Text("填写请假平台的学号和密码，保存在本机钥匙串。")
                    .font(.subheadline)
                    .foregroundStyle(Tokens.textSecondary)
                // 普通键盘（可自由切换输入法）；学号不强制纯数字，不过滤字母。
                TextField("学号", text: $studentId)
                    .keyboardType(.default)
                    .textContentType(.username)
                    .autocorrectionDisabled()
                    .textInputAutocapitalization(.never)
                    .focused($focusedField, equals: .studentId)
                    .padding(14)
                    .background(Tokens.background, in: RoundedRectangle(cornerRadius: 14))
                SecureField("密码", text: $password)
                    .textContentType(.password)
                    .autocorrectionDisabled()
                    .textInputAutocapitalization(.never)
                    .focused($focusedField, equals: .password)
                    .padding(14)
                    .background(Tokens.background, in: RoundedRectangle(cornerRadius: 14))
                Button {
                    let credential = LeaveCredential(
                        studentId: studentId.trimmingCharacters(in: .whitespaces),
                        password: password)
                    KeychainStore.saveLeaveCredential(credential)
                    AppLog.shared.log(module: "账号", action: "保存请假账号",
                                      result: "已保存到钥匙串")
                    leaveCredential = credential
                    Task { await state.refreshLeave() }
                    password = ""
                    editingLeave = false
                } label: {
                    Text("保存请假账号")
                        .font(.subheadline.weight(.semibold))
                        .foregroundStyle(Tokens.onPrimary)
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 11)
                        .background(Tokens.primary, in: RoundedRectangle(cornerRadius: 14))
                }
                .disabled(studentId.trimmingCharacters(in: .whitespaces).isEmpty
                          || password.isEmpty)
                .opacity(studentId.trimmingCharacters(in: .whitespaces).isEmpty
                         || password.isEmpty ? 0.5 : 1)
                if editingLeave {
                    Button("取消") {
                        password = ""
                        editingLeave = false
                    }
                    .font(.subheadline)
                    .foregroundStyle(Tokens.textSecondary)
                    .frame(maxWidth: .infinity)
                }
            }
        }
        .padding(16)
        .yigeCard()
    }

    // MARK: - 请假审批提醒

    @State private var reminderEnabled = LeaveNotifier.reminderEnabled

    private var reminderSection: some View {
        VStack(alignment: .leading, spacing: 12) {
            sectionHeader(icon: "bell", title: "请假审批提醒")
            Toggle(isOn: $reminderEnabled) {
                VStack(alignment: .leading, spacing: 2) {
                    Text("审批结果通知")
                        .font(.subheadline.weight(.semibold))
                        .foregroundStyle(Tokens.textPrimary)
                    Text("请假通过或被驳回时发通知，灵动岛同步显示审批状态")
                        .font(.footnote)
                        .foregroundStyle(Tokens.textSecondary)
                }
            }
            .tint(Tokens.primary)
            .onChange(of: reminderEnabled) { _, enabled in
                LeaveNotifier.reminderEnabled = enabled
                if enabled {
                    LeaveNotifier.requestAuthorization()
                    LeaveNotifier.scheduleBackgroundRefresh()
                }
            }
            Text("没有服务器推送，靠后台定期检查，通知可能延迟；打开 App 时也会立即检查。")
                .font(.footnote)
                .foregroundStyle(Tokens.textTertiary)
        }
        .padding(16)
        .yigeCard()
    }

    // MARK: - 主题色

    private var themeSection: some View {
        VStack(alignment: .leading, spacing: 12) {
            sectionHeader(icon: "paintpalette", title: "主题色")
            HStack(spacing: 12) {
                themeOption(.green)
                themeOption(.white)
            }
            Text("只改变主题色，白天与黑夜跟随系统自动切换。")
                .font(.footnote)
                .foregroundStyle(Tokens.textTertiary)
        }
        .padding(16)
        .yigeCard()
    }

    private func themeOption(_ theme: AppTheme) -> some View {
        let selected = themeManager.theme == theme
        // 色卡圆点固定展示该主题的标志色，不随当前主题变。
        let dotColor: Color = theme == .green
            ? Color(light: 0x1D6B57, dark: 0x5FC3A6)
            : Color(light: 0x1A1A1A, dark: 0xFFFFFF)
        return Button {
            withAnimation(.easeInOut(duration: 0.18)) {
                themeManager.theme = theme
            }
        } label: {
            HStack(spacing: 10) {
                Circle()
                    .fill(dotColor)
                    .frame(width: 26, height: 26)
                    .overlay(Circle().stroke(Tokens.hairline, lineWidth: 0.5))
                Text(theme.displayName)
                    .font(.subheadline.weight(selected ? .semibold : .regular))
                    .foregroundStyle(Tokens.textPrimary)
                Spacer()
                if selected {
                    Image(systemName: "checkmark.circle.fill")
                        .foregroundStyle(Tokens.primary)
                }
            }
            .padding(.horizontal, 14)
            .padding(.vertical, 12)
            .background(Tokens.background, in: RoundedRectangle(cornerRadius: 14))
            .overlay(
                RoundedRectangle(cornerRadius: 14)
                    .stroke(selected ? Tokens.primary : Tokens.hairline,
                            lineWidth: selected ? 1.5 : 0.5))
            .contentShape(RoundedRectangle(cornerRadius: 14))
        }
        .buttonStyle(.plain)
        .accessibilityLabel("主题色 \(theme.displayName)")
        .accessibilityAddTraits(selected ? .isSelected : [])
    }

    // MARK: - 版本更新

    private var updateSection: some View {
        VStack(alignment: .leading, spacing: 8) {
            VStack(alignment: .leading, spacing: 12) {
                HStack(spacing: 8) {
                    sectionHeader(icon: "arrow.down.circle", title: "版本更新")
                    Spacer()
                    githubLink
                }
                HStack(spacing: 10) {
                    Text("当前版本")
                        .font(.subheadline)
                        .foregroundStyle(Tokens.textSecondary)
                    Spacer()
                    Text(UpdateService.currentVersion)
                        .font(.headline)
                        .monospacedDigit()
                        .foregroundStyle(Tokens.textPrimary)
                }
                Button {
                    Task { await checkUpdateManually() }
                } label: {
                    HStack(spacing: 8) {
                        if checkingUpdate {
                            ProgressView()
                                .tint(Tokens.primary)
                        }
                        Text(checkingUpdate ? "正在检查…" : "检查更新")
                            .font(.subheadline.weight(.semibold))
                            .foregroundStyle(Tokens.primary)
                    }
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 11)
                    .background(Tokens.primary.opacity(0.1),
                                in: RoundedRectangle(cornerRadius: 14))
                }
                .disabled(checkingUpdate)
                .opacity(checkingUpdate ? 0.6 : 1)
            }
            .padding(16)
            .yigeCard()
            appLogRow
        }
    }

    /// 版本卡右上角：GitHub 图标 + 小字，点开项目仓库。
    @ViewBuilder
    private var githubLink: some View {
        // 常量地址也不强解包：解析失败就不显示入口，绝不崩。
        if let url = URL(string: "https://github.com/Yukioooooo0/GongShangTong") {
        Link(destination: url) {
            HStack(spacing: 6) {
                GitHubMark()
                    .fill(Tokens.textPrimary)
                    .frame(width: 22, height: 21.6)
                Text("喜欢可以点个 Star")
                    .font(.caption)
                    .lineLimit(1)
                    .minimumScaleFactor(0.8)
                    .foregroundStyle(Tokens.textSecondary)
            }
            .padding(.vertical, 2)
            .contentShape(Rectangle())
        }
        .accessibilityLabel("在 GitHub 上给工商通点个 Star")
        }
    }

    /// 全量日志入口：版本卡下方小字，低调不打扰。
    /// 开关默认关，关着完全不记录；用户排查问题时手动打开，
    /// 操作一遍后点「查看」复制日志发给开发者。
    private var appLogRow: some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack(spacing: 8) {
                Label("全量日志", systemImage: "doc.text.magnifyingglass")
                    .font(.caption)
                    .foregroundStyle(Tokens.textTertiary)
                Spacer()
                Toggle("", isOn: Binding(
                    get: { appLog.isEnabled },
                    set: { appLog.setEnabled($0) }))
                    .labelsHidden()
                    .tint(Tokens.primary)
                    .accessibilityLabel("全量日志开关")
                Button("查看") {
                    showAppLog = true
                }
                .font(.caption)
                .foregroundStyle(Tokens.textSecondary)
            }
            Text("默认关闭，关闭时完全不记录。开启后记录登录、刷新、水电、饮用水、热水、洗浴、充值、请假与更新检查的结果和错误，已脱敏（不记密码、令牌、证件号），最多保留最近 500 条。")
                .font(.caption)
                .foregroundStyle(Tokens.textTertiary)
        }
        .padding(.horizontal, 4)
        .sheet(isPresented: $showAppLog) {
            AppLogView()
        }
    }

    /// 手动检查：有新版弹更新弹窗，已是最新/失败给中文提示，不露英文错误。
    private func checkUpdateManually() async {
        AppLog.shared.log(module: "更新", action: "手动检查更新", result: "开始")
        checkingUpdate = true
        defer { checkingUpdate = false }
        UpdateService.markCheckedToday()
        do {
            if let update = try await UpdateService.fetchUpdate() {
                availableUpdate = update
            } else {
                updateMessage = UpdateMessage(
                    title: "已是最新版本",
                    message: "当前版本 \(UpdateService.currentVersion) 已是最新。")
            }
        } catch {
            updateMessage = UpdateMessage(
                title: "检查更新失败",
                message: "暂时无法检查更新，请检查网络后重试。")
        }
    }

    private func sectionHeader(icon: String, title: String) -> some View {
        HStack(spacing: 8) {
            Image(systemName: icon)
                .foregroundStyle(Tokens.primary)
            Text(title)
                .font(.headline)
                .foregroundStyle(Tokens.textPrimary)
        }
    }
}

/// GitHub 官方 mark（Octocat）矢量形状：坐标取自官方 github-mark.svg
/// 的 98×96 画布，单色填充，深浅色由填充色决定。
private struct GitHubMark: Shape {
    func path(in rect: CGRect) -> Path {
        func pt(_ x: CGFloat, _ y: CGFloat) -> CGPoint {
            CGPoint(x: rect.minX + x / 98 * rect.width,
                    y: rect.minY + y / 96 * rect.height)
        }
        var p = Path()
        p.move(to: pt(48.854, 0))
        p.addCurve(to: pt(0, 49.217), control1: pt(21.839, 0), control2: pt(0, 22.027))
        p.addCurve(to: pt(33.405, 95.907), control1: pt(0, 70.973), control2: pt(13.993, 89.389))
        p.addCurve(to: pt(36.721, 93.545), control1: pt(35.832, 96.397), control2: pt(36.721, 94.848))
        p.addCurve(to: pt(36.641, 84.418), control1: pt(36.721, 92.404), control2: pt(36.641, 88.493))
        p.addCurve(to: pt(20.221, 78.551), control1: pt(23.051, 87.352), control2: pt(20.221, 78.551))
        p.addCurve(to: pt(14.801, 71.381), control1: pt(18.037, 72.847), control2: pt(14.801, 71.381))
        p.addCurve(to: pt(15.125, 68.366), control1: pt(10.353, 68.366), control2: pt(15.125, 68.366))
        p.addCurve(to: pt(22.648, 73.418), control1: pt(20.059, 68.692), control2: pt(22.648, 73.418))
        p.addCurve(to: pt(36.883, 77.492), control1: pt(27.015, 80.914), control2: pt(34.052, 78.796))
        p.addCurve(to: pt(39.957, 70.892), control1: pt(37.287, 74.314), control2: pt(38.582, 72.114))
        p.addCurve(to: pt(17.714, 46.609), control1: pt(29.118, 69.751), control2: pt(17.714, 65.514))
        p.addCurve(to: pt(22.728, 33.409), control1: pt(17.714, 41.231), control2: pt(19.654, 36.831))
        p.addCurve(to: pt(23.214, 20.371), control1: pt(22.243, 32.187), control2: pt(20.544, 27.134))
        p.addCurve(to: pt(36.64, 25.423), control1: pt(23.214, 20.371), control2: pt(27.339, 19.067))
        p.addCurve(to: pt(48.854, 23.793), control1: pt(40.622, 24.346), control2: pt(44.729, 23.798))
        p.addCurve(to: pt(61.067, 25.423), control1: pt(52.979, 23.793), control2: pt(57.184, 24.364))
        p.addCurve(to: pt(74.494, 20.371), control1: pt(70.369, 19.067), control2: pt(74.494, 20.371))
        p.addCurve(to: pt(74.979, 33.409), control1: pt(77.164, 27.134), control2: pt(75.464, 32.187))
        p.addCurve(to: pt(79.994, 46.609), control1: pt(78.134, 36.831), control2: pt(79.994, 41.231))
        p.addCurve(to: pt(57.67, 70.892), control1: pt(79.994, 65.514), control2: pt(68.59, 69.669))
        p.addCurve(to: pt(60.986, 80.018), control1: pt(59.45, 72.44), control2: pt(60.986, 75.373))
        p.addCurve(to: pt(60.906, 93.544), control1: pt(60.986, 86.618), control2: pt(60.906, 91.915))
        p.addCurve(to: pt(64.222, 95.906), control1: pt(60.906, 94.848), control2: pt(61.796, 96.396))
        p.addCurve(to: pt(97.627, 49.215), control1: pt(83.634, 89.386), control2: pt(97.627, 70.971))
        p.addCurve(to: pt(48.854, 0), control1: pt(97.707, 22.027), control2: pt(75.788, 0))
        p.closeSubpath()
        return p
    }
}

/// 全量日志查看页：可查看/复制/清空。入口只在账号页版本卡下方。
private struct AppLogView: View {
    @ObservedObject private var appLog = AppLog.shared
    @Environment(\.dismiss) private var dismiss
    @State private var logCopied = false
    @State private var showClearConfirm = false

    var body: some View {
        NavigationStack {
            ScrollView {
                Text(appLog.lineCount == 0
                     ? "暂无日志。在账号页打开「全量日志」开关后，操作 App，这里会记录各功能的结果和错误，可复制发给开发者排查。关闭开关后不再记录，已记录的仍可查看、复制或清空。"
                     : appLog.text())
                    .font(.system(.caption, design: .monospaced))
                    .textSelection(.enabled)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding()
            }
            .onChange(of: appLog.revision) { _, _ in
                // 日志在查看期间更新了，旧的「已复制」不再成立。
                logCopied = false
            }
            .navigationTitle("全量日志")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarLeading) {
                    Button("关闭") { dismiss() }
                }
                ToolbarItemGroup(placement: .topBarTrailing) {
                    Button("清空", role: .destructive) {
                        showClearConfirm = true
                    }
                    .disabled(appLog.lineCount == 0)
                    Button(logCopied ? "已复制" : "复制") {
                        // 日志只进本机剪贴板（不经 Handoff 同步到
                        // 其他设备），10 分钟后自动过期。
                        UIPasteboard.general.setItems(
                            [[UTType.plainText.identifier:
                                appLog.text()]],
                            options: [
                                .localOnly: true,
                                .expirationDate:
                                    Date().addingTimeInterval(600),
                            ])
                        logCopied = true
                    }
                    .disabled(appLog.lineCount == 0)
                }
            }
            // 确认弹窗统一居中 .alert，不用 confirmationDialog。
            .alert("清空全量日志？", isPresented: $showClearConfirm) {
                Button("清空", role: .destructive) {
                    appLog.clear()
                    logCopied = false
                }
                Button("取消", role: .cancel) {}
            } message: {
                Text("本机保存的日志会被删除，无法恢复。")
            }
        }
    }
}
