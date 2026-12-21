import SwiftUI

struct LoginView: View {
    @EnvironmentObject private var state: AppState
    @State private var mobile = ""
    @State private var code = ""
    @State private var codeSent = false
    @State private var showSentAlert = false
    @State private var countdown = 0
    @State private var busy = false
    @State private var errorText: String?
    @State private var client: WanxiaoClient?
    @State private var deviceId = UUID().uuidString
    @FocusState private var focusedField: Field?

    private enum Field {
        case mobile, code
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            Spacer().frame(height: 70)
            // 2×2 格子图标（周格的缩小版）
            VStack(spacing: 4) {
                HStack(spacing: 4) {
                    cell(filled: true); cell(filled: false)
                }
                HStack(spacing: 4) {
                    cell(filled: false); cell(filled: false)
                }
            }
            Text("工商通")
                .font(.system(size: 40, weight: .bold))
                .foregroundStyle(Tokens.textPrimary)
                .padding(.top, 16)
            Text("课表、请假、水电，一格装下一天的校园生活")
                .font(.subheadline)
                .foregroundStyle(Tokens.textSecondary)
                .padding(.top, 4)

            VStack(spacing: 12) {
                // 普通键盘（可自由切换自己的输入法，不强制九宫格），只保留数字。
                TextField("手机号", text: $mobile)
                    .keyboardType(.default)
                    .textContentType(.telephoneNumber)
                    .autocorrectionDisabled()
                    .textInputAutocapitalization(.never)
                    .focused($focusedField, equals: .mobile)
                    .onChange(of: mobile) { _, newValue in
                        let digits = String(
                            newValue.filter { $0.isASCII && $0.isNumber }
                                .prefix(11))
                        if digits != newValue { mobile = digits }
                    }
                    .padding(14)
                    .background(Tokens.card, in: RoundedRectangle(cornerRadius: 14))
                HStack(spacing: 10) {
                    TextField("短信验证码", text: $code)
                        .keyboardType(.default)
                        .textContentType(.oneTimeCode)
                        .autocorrectionDisabled()
                        .textInputAutocapitalization(.never)
                        .focused($focusedField, equals: .code)
                        .onChange(of: code) { _, newValue in
                            let digits = newValue.filter {
                                $0.isASCII && $0.isNumber
                            }
                            if digits != newValue { code = digits }
                        }
                        .padding(14)
                        .background(Tokens.card, in: RoundedRectangle(cornerRadius: 14))
                    Button(countdown > 0 ? "\(countdown)s" : "获取验证码") {
                        Task { await sendCode() }
                    }
                    .font(.subheadline.weight(.semibold))
                    .foregroundStyle(countdown > 0 ? Tokens.textTertiary : Tokens.primary)
                    .disabled(countdown > 0 || busy || mobile.count < 11)
                }
            }
            .padding(.top, 36)

            if let errorText {
                Text(errorText)
                    .font(.footnote)
                    .foregroundStyle(Tokens.brickRed)
                    .padding(.top, 12)
            }

            Button {
                Task { await login() }
            } label: {
                Text(busy ? "请稍候…" : "登录完美校园")
                    .font(.headline)
                    .foregroundStyle(Tokens.onPrimary)
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 15)
                    .background(Tokens.primary, in: RoundedRectangle(cornerRadius: 16))
            }
            .disabled(busy || !codeSent || code.isEmpty)
            .opacity(busy || !codeSent || code.isEmpty ? 0.5 : 1)
            .padding(.top, 20)

            Text("使用完美校园账号短信登录，凭据保存在本机钥匙串。")
                .font(.caption)
                .foregroundStyle(Tokens.textTertiary)
                .padding(.top, 12)
            Spacer()
        }
        .padding(.horizontal, 24)
        .background(Tokens.background)
        .onAppear {
            // 重新登录时预填上次手机号，少输一遍。
            if mobile.isEmpty, let saved = state.account?.mobile {
                mobile = saved
            }
        }
        .toolbar {
        }
        .alert("验证码已发送", isPresented: $showSentAlert) {
            Button("好", role: .cancel) {}
        } message: {
            Text("注意查收短信。")
        }
    }

    private func cell(filled: Bool) -> some View {
        RoundedRectangle(cornerRadius: 6)
            .fill(filled ? Tokens.primary : Tokens.primary.opacity(0.18))
            .frame(width: 22, height: 22)
    }

    private func sendCode() async {
        busy = true
        errorText = nil
        defer { busy = false }
        do {
            let c = WanxiaoClient()
            try await c.changeKey()
            try await c.sendSMSCode(
                mobile: mobile,
                deviceId: state.account?.deviceId ?? deviceId)
            client = c
            codeSent = true
            AppLog.shared.log(module: "完美校园", action: "发送短信验证码",
                              result: "成功")
            showSentAlert = true
            countdown = 60
            Task {
                while countdown > 0 {
                    try? await Task.sleep(nanoseconds: 1_000_000_000)
                    countdown -= 1
                }
            }
        } catch {
            AppLog.shared.logError(module: "完美校园",
                                   action: "发送短信验证码", error: error)
            errorText = error.userFacingMessage
        }
    }

    private func login() async {
        guard let client else { return }
        busy = true
        errorText = nil
        defer { busy = false }
        do {
            let account = try await client.smsLogin(
                mobile: mobile,
                deviceId: state.account?.deviceId ?? deviceId, code: code)
            // 登录成功立即整体落盘（验证码一次性、每日配额有限，P6）。
            AppLog.shared.log(module: "完美校园", action: "短信登录",
                              result: "成功")
            KeychainStore.save(account)
            state.account = account
            state.errorMessage = nil
            await state.refresh()
            await state.loadHotWater()
        } catch {
            AppLog.shared.logError(module: "完美校园", action: "短信登录",
                                   error: error)
            errorText = error.userFacingMessage
        }
    }
}
