import SwiftUI

@main
struct YigeApp: App {
    @StateObject private var state = AppState()
    @StateObject private var themeManager = ThemeManager()
    @Environment(\.scenePhase) private var scenePhase

    init() {
        // 后台刷新任务必须在启动完成前注册。
        LeaveNotifier.registerBackgroundTask()
    }

    var body: some Scene {
        WindowGroup {
            RootView()
                .environmentObject(state)
                .environmentObject(themeManager)
                .environment(\.locale, Locale(identifier: "zh_CN"))
                .tint(Tokens.primary)
        }
        .onChange(of: scenePhase) { _, phase in
            if phase == .background {
                LeaveNotifier.scheduleBackgroundRefresh()
            } else if phase == .active {
                // 回前台静默刷新请假：登录过期会在请求层自动重登，用户无感。
                Task { await state.refreshLeave() }
            }
        }
    }
}

struct RootView: View {
    @EnvironmentObject private var state: AppState
    // 观察主题：切换后整棵视图树重绘，Tokens.primary 立即生效。
    @EnvironmentObject private var themeManager: ThemeManager
    @State private var availableUpdate: UpdateInfo?

    var body: some View {
        // 不强制登录：未登录也能进主界面，各页显示空状态与登录入口。
        TabView {
            TodayView()
                .tabItem { Label("首页", systemImage: "calendar.day.timeline.left") }
            PlaceholderView(title: "课表", icon: "calendar",
                            message: "课表接口即将接入")
                .tabItem { Label("课表", systemImage: "calendar") }
            LeaveView()
                .tabItem { Label("请假", systemImage: "doc.text") }
            LifeView()
                .tabItem { Label("生活", systemImage: "bolt") }
        }
        .tint(Tokens.primary)
        .task {
            await state.refresh()
            await state.refreshLeave()
        }
        // 启动静默检查更新：每天最多一次（跳过本次后下次启动再提醒，
        // 跳过此版本则该 build 不再提醒），失败完全静默，有新版才弹窗。
        .task {
            availableUpdate = await UpdateService.checkSilentlyIfDue()
        }
        .updateAlert(item: $availableUpdate)
    }
}

struct PlaceholderView: View {
    let title: String
    let icon: String
    let message: String

    var body: some View {
        NavigationStack {
            VStack(spacing: 14) {
                Image(systemName: icon)
                    .font(.system(size: 40, weight: .light))
                    .foregroundStyle(Tokens.textTertiary)
                Text(message)
                    .font(.subheadline)
                    .foregroundStyle(Tokens.textSecondary)
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .background(Tokens.background)
            .navigationTitle(title)
        }
    }
}
