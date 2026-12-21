import SwiftUI

/// 主题色：绿色（默认，松墨绿）/ 白色（白天近黑、黑夜纯白）。
/// 只控制 primary 及其上文字，其他颜色不变；白天/黑夜跟随系统。
enum AppTheme: String, CaseIterable {
    case green
    case white

    var displayName: String {
        switch self {
        case .green: return "松墨绿"
        case .white: return "黑白"
        }
    }

    static let storageKey = "app-theme"

    static var current: AppTheme {
        AppTheme(rawValue: UserDefaults.standard.string(forKey: storageKey) ?? "") ?? .green
    }
}

/// 主题选择状态：切换后 RootView 与账号页观察它，全 App 立即重绘。
final class ThemeManager: ObservableObject {
    @Published var theme: AppTheme {
        didSet {
            UserDefaults.standard.set(theme.rawValue, forKey: AppTheme.storageKey)
            // 同步给 Widget Extension（灵动岛主题色）；App Group 不生效时回退绿色。
            SharedTheme.store(themeRawValue: theme.rawValue)
        }
    }

    init() { theme = AppTheme.current }
}

/// 「一格」设计令牌：粉笔灰白底 + 松墨绿主色，无渐变。
enum Tokens {
    static let background = Color(light: 0xF1F4F1, dark: 0x0E1412)
    static let card = Color(light: 0xFFFFFF, dark: 0x18211E)
    /// 主题色：随所选主题 + 系统深浅色动态取值。
    static var primary: Color {
        themed(greenLight: 0x1D6B57, greenDark: 0x5FC3A6,
               whiteLight: 0x1A1A1A, whiteDark: 0xFFFFFF)
    }
    /// primary 实底上的文字/图标色，保证对比度：
    /// 绿主题白天白字、黑夜亮绿底配深绿字；白主题白天白字、黑夜白底黑字。
    static var onPrimary: Color {
        themed(greenLight: 0xFFFFFF, greenDark: 0x0B2E25,
               whiteLight: 0xFFFFFF, whiteDark: 0x1A1A1A)
    }
    static let textPrimary = Color(light: 0x14201B, dark: 0xE8EFEA)
    static let textSecondary = Color(light: 0x4C5A53, dark: 0xA7B5AC)
    static let textTertiary = Color(light: 0x7F8C85, dark: 0x718078)
    static let amber = Color(light: 0xB86E0C, dark: 0xE0A458)
    static let waterBlue = Color(light: 0x2F6FB0, dark: 0x6FA8D8)
    static let brickRed = Color(light: 0xC2402F, dark: 0xE07A6A)
    static let hairline = Color(light: 0x14201B, dark: 0xE8EFEA).opacity(0.08)
    static let cardRadius: CGFloat = 22

    private static func themed(greenLight: UInt32, greenDark: UInt32,
                               whiteLight: UInt32, whiteDark: UInt32) -> Color {
        Color(uiColor: UIColor { traits in
            let dark = traits.userInterfaceStyle == .dark
            let hex: UInt32
            switch AppTheme.current {
            case .green: hex = dark ? greenDark : greenLight
            case .white: hex = dark ? whiteDark : whiteLight
            }
            return UIColor(
                red: CGFloat((hex >> 16) & 0xFF) / 255,
                green: CGFloat((hex >> 8) & 0xFF) / 255,
                blue: CGFloat(hex & 0xFF) / 255,
                alpha: 1)
        })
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

struct CardModifier: ViewModifier {
    func body(content: Content) -> some View {
        content
            .background(Tokens.card)
            .clipShape(RoundedRectangle(cornerRadius: Tokens.cardRadius, style: .continuous))
            .overlay(
                RoundedRectangle(cornerRadius: Tokens.cardRadius, style: .continuous)
                    .stroke(Tokens.hairline, lineWidth: 0.5))
            .shadow(color: .black.opacity(0.04), radius: 8, x: 0, y: 2)
    }
}

extension View {
    func yigeCard() -> some View { modifier(CardModifier()) }
}

/// 状态胶囊：浅色底 + 深色字。
struct StatusPill: View {
    let text: String
    let color: Color
    var body: some View {
        Text(text)
            .font(.caption.weight(.semibold))
            .foregroundStyle(color)
            .padding(.horizontal, 8)
            .padding(.vertical, 3)
            .background(color.opacity(0.12), in: Capsule())
    }
}

/// 自定义分段控件：「一格」风格，轨道卡片底，选中项松墨绿实底白字。
struct YigeSegmented<Value: Hashable>: View {
    @Binding var selection: Value
    let options: [(value: Value, label: String)]

    var body: some View {
        HStack(spacing: 4) {
            ForEach(options, id: \.value) { option in
                let selected = option.value == selection
                Button {
                    withAnimation(.easeInOut(duration: 0.18)) {
                        selection = option.value
                    }
                } label: {
                    Text(option.label)
                        .font(.subheadline.weight(selected ? .semibold : .regular))
                        .foregroundStyle(selected ? Tokens.onPrimary : Tokens.textSecondary)
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 9)
                        .background(selected ? Tokens.primary : Color.clear,
                                    in: RoundedRectangle(cornerRadius: 11, style: .continuous))
                        .contentShape(RoundedRectangle(cornerRadius: 11, style: .continuous))
                }
                .buttonStyle(.plain)
            }
        }
        .padding(4)
        .background(Tokens.card, in: RoundedRectangle(cornerRadius: 15, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 15, style: .continuous)
                .stroke(Tokens.hairline, lineWidth: 0.5))
    }
}

/// 电表刻度条：20 格横向刻度，filled 为 0...1。
struct MeterScale: View {
    let fraction: Double
    let color: Color
    var body: some View {
        HStack(spacing: 3) {
            ForEach(0..<20, id: \.self) { i in
                RoundedRectangle(cornerRadius: 2)
                    .fill(Double(i) / 20 < fraction ? color : color.opacity(0.15))
                    .frame(height: 14)
            }
        }
    }
}

/// 周格：7 个方格的周条，今天整格墨绿。
struct WeekStrip: View {
    var body: some View {
        let cal = Calendar(identifier: .gregorian)
        let today = cal.startOfDay(for: Date())
        // 本周周一
        let weekday = cal.component(.weekday, from: today) // 1=周日
        let offsetToMonday = (weekday + 5) % 7
        let monday = cal.date(byAdding: .day, value: -offsetToMonday, to: today) ?? today
        let names = ["一", "二", "三", "四", "五", "六", "日"]
        return HStack(spacing: 6) {
            ForEach(0..<7, id: \.self) { i in
                let day = cal.date(byAdding: .day, value: i, to: monday) ?? monday
                let isToday = cal.isDate(day, inSameDayAs: today)
                VStack(spacing: 2) {
                    Text(names[i]).font(.caption2)
                    Text("\(cal.component(.day, from: day))")
                        .font(.subheadline.weight(.semibold))
                        .monospacedDigit()
                }
                .frame(maxWidth: .infinity)
                .padding(.vertical, 8)
                .foregroundStyle(isToday ? Tokens.onPrimary : Tokens.textSecondary)
                .background(isToday ? Tokens.primary : Tokens.card,
                            in: RoundedRectangle(cornerRadius: 12, style: .continuous))
                .overlay(
                    RoundedRectangle(cornerRadius: 12, style: .continuous)
                        .stroke(Tokens.hairline, lineWidth: 0.5))
            }
        }
    }
}
