import ActivityKit
import BackgroundTasks
import Foundation
import UserNotifications

/// 请假审批提醒：本地通知 + 后台刷新轮询 + Live Activity 同步。
///
/// 没有服务器推送：状态变化靠 BGAppRefreshTask 定期拉请假列表、
/// 与本地缓存的状态对比发现。后台刷新间隔由系统决定（通常几十分钟到数小时，
/// 也可能不执行），不是实时推送；前台每次刷新请假列表也会做同样的对比。
enum LeaveNotifier {
    static let reminderEnabledKey = "leave-reminder-enabled"
    static let stateCacheKey = "leave-state-cache"
    static let backgroundTaskId = "com.yukioooooo0.yige.leave-refresh"

    static var reminderEnabled: Bool {
        get { UserDefaults.standard.bool(forKey: reminderEnabledKey) }
        set { UserDefaults.standard.set(newValue, forKey: reminderEnabledKey) }
    }

    // MARK: - 通知权限与发送

    static func requestAuthorization() {
        UNUserNotificationCenter.current()
            .requestAuthorization(options: [.alert, .sound, .badge]) { _, _ in }
    }

    private static func notify(title: String, body: String, id: String) {
        let content = UNMutableNotificationContent()
        content.title = title
        content.body = body
        content.sound = .default
        let request = UNNotificationRequest(
            identifier: "leave-\(id)-\(Int(Date().timeIntervalSince1970))",
            content: content, trigger: nil)
        UNUserNotificationCenter.current().add(request)
    }

    // MARK: - 状态对比（前台刷新与后台刷新共用）

    /// 与缓存对比：之前审批中、现在终态的记录发本地通知；
    /// 同步更新 Live Activity；最后把最新状态写入缓存。
    /// 首次运行（无缓存）只建缓存不通知，避免把历史记录全报一遍。
    static func process(records: [LeaveRecord]) async {
        let defaults = UserDefaults.standard
        let cached = defaults.dictionary(forKey: stateCacheKey) as? [String: Int]
        var latest: [String: Int] = [:]
        for record in records where !record.id.isEmpty {
            latest[record.id] = record.state
        }
        if let cached, reminderEnabled {
            for record in records {
                guard let old = cached[record.id],
                      old == -1 || old == 0,          // 之前还在审批
                      record.state != old else { continue }
                switch record.state {
                case 2:
                    notify(title: "请假被驳回",
                           body: "\(record.typeText)（\(shortDate(record.beginTime))）已被驳回，打开工商通查看详情。",
                           id: record.id)
                case 3...:
                    notify(title: "请假已通过",
                           body: "\(record.typeText)（\(shortDate(record.beginTime))）已通过审批，返校后记得销假。",
                           id: record.id)
                default:
                    break
                }
            }
        }
        defaults.set(latest, forKey: stateCacheKey)
        await syncLiveActivities(records: records)
    }

    // MARK: - Live Activity

    /// 提交请假成功后启动（已有同一条的 Activity 则更新）。
    static func startLiveActivity(for record: LeaveRecord) {
        guard ActivityAuthorizationInfo().areActivitiesEnabled else { return }
        let state = LeaveActivityAttributes.ContentState(
            state: record.state, stateText: LeaveStateStyle.text(record.state))
        if let existing = Activity<LeaveActivityAttributes>.activities
            .first(where: { $0.attributes.leaveId == record.id }) {
            Task { await existing.update(ActivityContent(state: state, staleDate: nil)) }
            return
        }
        let attributes = LeaveActivityAttributes(
            leaveId: record.id,
            typeText: record.typeText,
            beginText: shortDateTime(record.beginTime),
            endText: shortDateTime(record.endTime))
        _ = try? Activity.request(
            attributes: attributes,
            content: ActivityContent(state: state, staleDate: nil),
            pushType: nil)
    }

    /// 刷新后同步所有进行中的 Activity：状态变了就更新；
    /// 到终态（通过/驳回/撤销）结束并在锁屏保留 1 小时。
    static func syncLiveActivities(records: [LeaveRecord]) async {
        for activity in Activity<LeaveActivityAttributes>.activities {
            guard let record = records.first(where: { $0.id == activity.attributes.leaveId })
            else { continue }
            let state = LeaveActivityAttributes.ContentState(
                state: record.state, stateText: LeaveStateStyle.text(record.state))
            if state.isTerminal {
                await activity.end(
                    ActivityContent(state: state, staleDate: nil),
                    dismissalPolicy: .after(Date().addingTimeInterval(3600)))
            } else if activity.content.state != state {
                await activity.update(ActivityContent(state: state, staleDate: nil))
            }
        }
    }

    // MARK: - 后台刷新

    /// 必须在 App 启动完成前注册（YigeApp.init 调用）。
    static func registerBackgroundTask() {
        BGTaskScheduler.shared.register(
            forTaskWithIdentifier: backgroundTaskId, using: nil) { task in
            guard let refreshTask = task as? BGAppRefreshTask else {
                task.setTaskCompleted(success: false)
                return
            }
            handleBackgroundRefresh(refreshTask)
        }
    }

    /// 排下一次后台刷新（最早 30 分钟后，实际时机系统决定）。
    static func scheduleBackgroundRefresh() {
        guard reminderEnabled else { return }
        let request = BGAppRefreshTaskRequest(identifier: backgroundTaskId)
        request.earliestBeginDate = Date(timeIntervalSinceNow: 30 * 60)
        try? BGTaskScheduler.shared.submit(request)
    }

    private static func handleBackgroundRefresh(_ task: BGAppRefreshTask) {
        scheduleBackgroundRefresh()
        let work = Task {
            let ok = await fetchAndProcess()
            task.setTaskCompleted(success: ok)
        }
        task.expirationHandler = { work.cancel() }
    }

    /// 后台拉一次请假列表做状态对比。无账号/未开提醒直接成功结束。
    private static func fetchAndProcess() async -> Bool {
        guard reminderEnabled,
              let credential = KeychainStore.loadLeaveCredential() else { return true }
        let client = LeaveClient()
        do {
            let student = try await client.studentInfo(credential: credential)
            let records = try await client.list(credential: credential,
                                                xqId: student.xqId)
            await process(records: records)
            return true
        } catch {
            return false
        }
    }

    // MARK: - 日期文案

    private static func shortDate(_ text: String) -> String {
        format(text, pattern: "M月d日")
    }

    private static func shortDateTime(_ text: String) -> String {
        format(text, pattern: "M月d日 HH:mm")
    }

    private static func format(_ text: String, pattern: String) -> String {
        let parser = DateFormatter()
        parser.locale = Locale(identifier: "en_US_POSIX")
        parser.dateFormat = "yyyy-MM-dd HH:mm:ss"
        guard let date = parser.date(from: text) else { return text }
        let out = DateFormatter()
        out.locale = Locale(identifier: "zh_CN")
        out.dateFormat = pattern
        return out.string(from: date)
    }
}
