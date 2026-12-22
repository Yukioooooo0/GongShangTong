import SwiftUI
import UIKit

/// 校园卡充值入口按钮：首页余额旁与生活页校园卡卡片共用。
/// 点按先居中弹窗说明，再打开官方完美校园充值页付款；
/// 付完回到本 App 会自动刷新校园卡余额并低调提示。
/// 未登录完美校园时不显示（调用方也已按登录态控制，这里再兜底一层）。
struct RechargeEntryButton: View {
    @EnvironmentObject private var state: AppState
    @State private var activeAlert: ActiveAlert?

    /// 全按钮只挂一个居中弹窗：确认与未安装提示轮流用，
    /// 防两个弹窗叠在同一视图上互相吞（见蓝牙洗浴卡的教训）。
    private enum ActiveAlert: Identifiable {
        case confirm
        case notInstalled
        var id: String {
            switch self {
            case .confirm: return "confirm"
            case .notInstalled: return "not-installed"
            }
        }
    }

    var body: some View {
        if state.isLoggedIn {
            Button {
                activeAlert = .confirm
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
            .alert(item: $activeAlert) { alert in
                switch alert {
                case .confirm:
                    return Alert(
                        title: Text("去完美校园充值？"),
                        message: Text("将打开完美校园的充值页面完成付款，"
                            + "付完回到这里会自动刷新校园卡余额。"),
                        primaryButton: .default(Text("打开完美校园")) {
                            openOfficialRecharge()
                        },
                        secondaryButton: .cancel(Text("取消")))
                case .notInstalled:
                    return Alert(
                        title: Text("没能打开完美校园"),
                        message: Text("请先安装完美校园应用，再回来充值。"),
                        dismissButton: .default(Text("好")))
                }
            }
        }
    }

    private func openOfficialRecharge() {
        let url = state.officialRechargeURL()
        guard UIApplication.shared.canOpenURL(url) else {
            state.markRechargeJumpFailed()
            showNotInstalledAlert()
            return
        }
        state.markRechargeJumpStarted()
        UIApplication.shared.open(url, options: [:]) { ok in
            guard !ok else { return }
            DispatchQueue.main.async {
                state.markRechargeJumpFailed()
                showNotInstalledAlert()
            }
        }
    }

    /// 等确认弹窗关掉再弹提示，防新弹窗被正在关闭的旧弹窗吞掉。
    private func showNotInstalledAlert() {
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.35) {
            activeAlert = .notInstalled
        }
    }
}
