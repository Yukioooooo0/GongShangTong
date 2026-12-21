import ActivityKit
import SwiftUI
import WidgetKit

/// 请假审批 Live Activity：灵动岛紧凑/展开/最小化 + 锁屏横幅。
/// 设计沿用「一格」：松墨绿主题色（白色主题经 App Group 共享，读不到回退绿色），
/// 待审批琥珀、已通过绿、被驳回红、已撤销灰。
struct LeaveLiveActivity: Widget {
    var body: some WidgetConfiguration {
        ActivityConfiguration(for: LeaveActivityAttributes.self) { context in
            // 锁屏 / 无灵动岛设备的横幅
            HStack(spacing: 12) {
                stateIcon(context.state.state)
                    .font(.title3)
                    .foregroundStyle(stateColor(context.state.state))
                VStack(alignment: .leading, spacing: 2) {
                    Text("\(context.attributes.typeText) · \(context.state.stateText)")
                        .font(.headline)
                    Text("\(context.attributes.beginText) — \(context.attributes.endText)")
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                        .monospacedDigit()
                }
                Spacer()
                Text("工商通")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
            .padding(16)
            .activityBackgroundTint(Color(light: 0xF1F4F1, dark: 0x0E1412))
            .activitySystemActionForegroundColor(themePrimary)
        } dynamicIsland: { context in
            DynamicIsland {
                DynamicIslandExpandedRegion(.leading) {
                    HStack(spacing: 6) {
                        stateIcon(context.state.state)
                            .foregroundStyle(stateColor(context.state.state))
                        Text(context.attributes.typeText)
                            .font(.headline)
                    }
                }
                DynamicIslandExpandedRegion(.trailing) {
                    Text(context.state.stateText)
                        .font(.headline)
                        .foregroundStyle(stateColor(context.state.state))
                }
                DynamicIslandExpandedRegion(.bottom) {
                    Text("\(context.attributes.beginText) — \(context.attributes.endText)")
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                        .monospacedDigit()
                }
            } compactLeading: {
                stateIcon(context.state.state)
                    .foregroundStyle(stateColor(context.state.state))
            } compactTrailing: {
                Text(context.state.stateText)
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(stateColor(context.state.state))
            } minimal: {
                stateIcon(context.state.state)
                    .foregroundStyle(stateColor(context.state.state))
            }
            .keylineTint(themePrimary)
        }
    }

    private func stateIcon(_ state: Int) -> Image {
        switch state {
        case 2: return Image(systemName: "xmark.seal.fill")
        case 1: return Image(systemName: "arrow.uturn.backward.circle.fill")
        case 3...: return Image(systemName: "checkmark.seal.fill")
        default: return Image(systemName: "hourglass.circle.fill")
        }
    }

    private func stateColor(_ state: Int) -> Color {
        switch state {
        case -1, 0: return Color(light: 0xB86E0C, dark: 0xE0A458)   // 琥珀
        case 1: return Color(light: 0x7F8C85, dark: 0x718078)       // 灰
        case 2: return Color(light: 0xC2402F, dark: 0xE07A6A)       // 砖红
        default: return themePrimary                                  // 已通过用主题色
        }
    }

    /// 主题色：白色主题白天近黑/黑夜纯白；绿色主题松墨绿。
    private var themePrimary: Color {
        SharedTheme.isWhiteTheme
            ? Color(light: 0x1A1A1A, dark: 0xFFFFFF)
            : Color(light: 0x1D6B57, dark: 0x5FC3A6)
    }
}

extension Color {
    init(light: UInt32, dark: UInt32) {
        self.init(uiColor: UIColor { traits in
            let hex = traits.userInterfaceStyle == .dark ? dark : light
            return UIColor(
                red: CGFloat((hex >> 16) & 0xFF) / 255,
                green: CGFloat((hex >> 8) & 0xFF) / 255,
                blue: CGFloat(hex & 0xFF) / 255,
                alpha: 1)
        })
    }
}
