import ActivityKit
import Foundation

/// 请假审批 Live Activity 的共享属性（App 与 Widget Extension 共用同一份定义）。
/// 静态属性在启动时固定，审批状态放 ContentState 里随刷新更新。
struct LeaveActivityAttributes: ActivityAttributes {
    struct ContentState: Codable, Hashable {
        /// examination_state：-1 审批中 / 0 待审批 / 1 已撤销 / 2 被驳回 / >=3 已通过
        var state: Int
        var stateText: String

        var isTerminal: Bool { state == 1 || state == 2 || state >= 3 }
    }

    var leaveId: String
    var typeText: String    // 事假 / 病假
    var beginText: String   // 如「12月22日 08:00」
    var endText: String
}

/// 主题色共享：App 把选择写进 App Group 的共享 UserDefaults，Widget 读不到时回退松墨绿。
/// 未签名 IPA 经第三方签名工具安装时 App Group 可能不生效，此时固定绿色（见交付说明）。
enum SharedTheme {
    static let appGroupId = "group.com.yukioooooo0.yige"
    static let storageKey = "app-theme"

    static var isWhiteTheme: Bool {
        UserDefaults(suiteName: appGroupId)?.string(forKey: storageKey) == "white"
    }

    static func store(themeRawValue: String) {
        UserDefaults(suiteName: appGroupId)?.set(themeRawValue, forKey: storageKey)
    }
}
