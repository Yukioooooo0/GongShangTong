import SwiftUI

struct TodayView: View {
    @EnvironmentObject private var state: AppState

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 14) {
                    header
                    WeekStrip()
                    if state.isLoggedIn {
                        if let error = state.errorMessage {
                            errorCard(error)
                        }
                        lifeStrip
                        hotWaterStrip
                    } else {
                        LoginPromptCard(
                            message: "登录后这里会显示宿舍水电余额与热水状态。")
                    }
                    if highlightedLeave != nil {
                        leaveStrip
                    }
                    timelinePlaceholder
                }
                .padding(16)
            }
            .background(Tokens.background)
            .navigationBarHidden(true)
            .scrollDismissesKeyboard(.interactively)
            .refreshable {
                await state.refresh()
                await state.loadHotWater()
                await state.refreshLeave()
            }
            .task { await state.loadHotWater() }
        }
    }

    private var header: some View {
        HStack(alignment: .center) {
            Text(dateText)
                .font(.subheadline)
                .foregroundStyle(Tokens.textSecondary)
            Spacer()
            HStack(spacing: 10) {
                if state.isLoggedIn, let balance = state.balance {
                    Text(String(format: "¥%.2f", balance.total))
                        .font(.subheadline.weight(.semibold))
                        .monospacedDigit()
                        .foregroundStyle(Tokens.textSecondary)
                }
                // 校园卡充值入口（余额旁）：未登录完美校园不显示。
                RechargeEntryButton()
                AccountButton()
            }
        }
    }

    private var dateText: String {
        let f = DateFormatter()
        f.locale = Locale(identifier: "zh_CN")
        f.dateFormat = "M月d日 EEEE"
        return f.string(from: Date())
    }

    private func errorCard(_ message: String) -> some View {
        HStack(spacing: 10) {
            Image(systemName: "exclamationmark.triangle")
                .foregroundStyle(Tokens.brickRed)
            Text(message)
                .font(.footnote)
                .foregroundStyle(Tokens.textPrimary)
            Spacer()
            Button("重试") { Task { await state.refresh() } }
                .font(.footnote.weight(.semibold))
                .foregroundStyle(Tokens.primary)
        }
        .padding(14)
        .yigeCard()
    }

    /// 生活小条：水费 / 电费余额，偏低时琥珀提示。
    private var lifeStrip: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack {
                Text("生活")
                    .font(.headline)
                    .foregroundStyle(Tokens.textPrimary)
                if let room = state.elec?.roomShort {
                    Text(room)
                        .font(.footnote)
                        .foregroundStyle(Tokens.textTertiary)
                }
                Spacer()
                if state.isRefreshing {
                    ProgressView().controlSize(.small)
                }
            }
            if let elec = state.elec {
                if let meter = elec.electricity {
                    meterRow(icon: "bolt", title: "电费",
                             value: String(format: "%.1f 度", meter.remaining),
                             low: (meter.estimatedDays ?? 99) < 3,
                             color: Tokens.amber)
                }
                if let meter = elec.roomWaterMeter {
                    meterRow(icon: "drop", title: "水费",
                             value: String(format: "%.1f 吨", meter.remaining),
                             low: (meter.estimatedDays ?? 99) < 3,
                             color: Tokens.waterBlue)
                }
            } else {
                Text(state.isRefreshing ? "正在加载…" : "暂无水电数据，下拉刷新")
                    .font(.subheadline)
                    .foregroundStyle(Tokens.textSecondary)
                    .padding(.vertical, 6)
            }
        }
        .padding(16)
        .yigeCard()
    }

    private func meterRow(icon: String, title: String, value: String,
                          low: Bool, color: Color) -> some View {
        HStack(spacing: 10) {
            Image(systemName: icon)
                .foregroundStyle(color)
                .frame(width: 22)
            Text(title)
                .font(.subheadline)
                .foregroundStyle(Tokens.textSecondary)
            Spacer()
            if low {
                StatusPill(text: "偏低", color: Tokens.amber)
            }
            Text(value)
                .font(.headline)
                .monospacedDigit()
                .foregroundStyle(Tokens.textPrimary)
        }
    }

    /// 热水行：点开原地展开输码/扫码开阀、使用中计时、结束用水，
    /// 与生活页热水卡共用同一份状态（AppState），两处同步。
    private var hotWaterStrip: some View {
        HotWaterCard(collapsible: true)
    }

    /// 请假通知条：只显示已通过（examination_state >= 3）、还没到期
    /// （结束时间未过）且开始时间在 7 天内的一条；已撤销/审批中/被驳回/
    /// 已过期不显示。没有符合的记录时整条不出现。请假页列表不受影响。
    private var leaveStrip: some View {
        HStack(spacing: 10) {
            Image(systemName: "doc.text")
                .foregroundStyle(Tokens.primary)
                .frame(width: 22)
            VStack(alignment: .leading, spacing: 2) {
                Text("请假")
                    .font(.subheadline.weight(.semibold))
                    .foregroundStyle(Tokens.textPrimary)
                Text(leaveStripText)
                    .font(.footnote)
                    .foregroundStyle(Tokens.textSecondary)
            }
            Spacer()
            if let record = highlightedLeave {
                StatusPill(text: LeaveStateStyle.text(record.state),
                           color: LeaveStateStyle.color(record.state))
            }
        }
        .padding(16)
        .yigeCard()
    }

    /// 符合通知条条件的一条：已通过、结束时间未过、开始时间不晚于
    /// 7 天后（请假区间与最近 7 天窗口相交）。多条符合取开始最早的一条。
    /// 时间解析不出的记录无法确认条件，不显示。
    private var highlightedLeave: LeaveRecord? {
        let now = Date()
        let windowEnd = now.addingTimeInterval(7 * 24 * 60 * 60)
        let parser = DateFormatter()
        parser.locale = Locale(identifier: "en_US_POSIX")
        parser.dateFormat = "yyyy-MM-dd HH:mm:ss"
        var best: (record: LeaveRecord, begin: Date)?
        for record in state.leaveRecords {
            guard record.state >= 3,
                  let begin = parser.date(from: record.beginTime),
                  begin <= windowEnd,
                  let end = parser.date(from: record.endTime),
                  end > now
            else { continue }
            if best == nil || begin < best!.begin {
                best = (record, begin)
            }
        }
        return best?.record
    }

    private var leaveStripText: String {
        guard let record = highlightedLeave else { return "" }
        return "\(record.typeText) · \(shortBeginText(record.beginTime)) 开始"
    }

    /// 开始时间短文案：M月d日 HH:mm，解析不出时原样显示。
    private func shortBeginText(_ text: String) -> String {
        let parser = DateFormatter()
        parser.locale = Locale(identifier: "en_US_POSIX")
        parser.dateFormat = "yyyy-MM-dd HH:mm:ss"
        guard let date = parser.date(from: text) else { return text }
        let out = DateFormatter()
        out.locale = Locale(identifier: "zh_CN")
        out.dateFormat = "M月d日 HH:mm"
        return out.string(from: date)
    }

    /// 日脊时间轴占位：课表接入后在此串起全天课程。
    private var timelinePlaceholder: some View {
        VStack(alignment: .leading, spacing: 10) {
            Text("今天的一天")
                .font(.headline)
                .foregroundStyle(Tokens.textPrimary)
            HStack(alignment: .top, spacing: 12) {
                VStack(spacing: 0) {
                    Circle().fill(Tokens.primary).frame(width: 9, height: 9)
                    Rectangle().fill(Tokens.hairline).frame(width: 1.5, height: 44)
                    Circle().stroke(Tokens.textTertiary, lineWidth: 1.5)
                        .frame(width: 9, height: 9)
                }
                .padding(.top, 4)
                VStack(alignment: .leading, spacing: 22) {
                    Text("现在 \(timeText)")
                        .font(.subheadline.weight(.semibold))
                        .monospacedDigit()
                        .foregroundStyle(Tokens.textPrimary)
                    Text("课表接入后，这里会串起全天课程")
                        .font(.footnote)
                        .foregroundStyle(Tokens.textTertiary)
                }
            }
        }
        .padding(16)
        .yigeCard()
    }

    private var timeText: String {
        let f = DateFormatter()
        f.dateFormat = "HH:mm"
        return f.string(from: Date())
    }
}
