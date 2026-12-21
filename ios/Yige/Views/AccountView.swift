import SwiftUI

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
                state.logout()
            }
            Button("取消", role: .cancel) {}
        } message: {
            Text("退出后首页和生活页不再显示校园卡与水电数据，可随时重新登录。")
        }
        .alert("清除请假账号？", isPresented: $showClearLeaveConfirm) {
            Button("清除", role: .destructive) {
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
        VStack(alignment: .leading, spacing: 12) {
            sectionHeader(icon: "arrow.down.circle", title: "版本更新")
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
    }

    /// 手动检查：有新版弹更新弹窗，已是最新/失败给中文提示，不露英文错误。
    private func checkUpdateManually() async {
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
