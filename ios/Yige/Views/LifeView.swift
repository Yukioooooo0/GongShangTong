import SwiftUI

struct LifeView: View {
    @EnvironmentObject private var state: AppState

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 14) {
                    header
                    if !state.isLoggedIn {
                        LoginPromptCard(
                            message: "登录后这里会显示电费、水费、饮用水与校园卡余额。")
                    } else {
                    if let error = state.errorMessage {
                        Text(error)
                            .font(.footnote)
                            .foregroundStyle(Tokens.brickRed)
                    }
                    if let elec = state.elec {
                        if let meter = elec.electricity {
                            meterCard(meter, title: "电费", icon: "bolt",
                                      unit: "度", color: Tokens.amber)
                        }
                        if let meter = elec.roomWaterMeter {
                            meterCard(meter, title: "水费", icon: "drop",
                                      unit: "吨", color: Tokens.waterBlue)
                        }
                    } else if !state.isRefreshing {
                        emptyCard("暂无水电数据，下拉刷新")
                    }
                    if let water = state.drinkingWater {
                        drinkingCard(water)
                    }
                    HotWaterCard()
                    if let balance = state.balance {
                        cardBalanceCard(balance)
                    }
                    if let updated = state.lastUpdated {
                        Text("更新于 \(updated.formatted(date: .omitted, time: .shortened))")
                            .font(.caption)
                            .foregroundStyle(Tokens.textTertiary)
                            .frame(maxWidth: .infinity, alignment: .center)
                    }
                    }
                }
                .padding(16)
            }
            .background(Tokens.background)
            .navigationBarHidden(true)
            .scrollDismissesKeyboard(.interactively)
            .refreshable {
                await state.refresh()
                await state.loadHotWater()
            }
        }
    }

    private var header: some View {
        VStack(alignment: .leading, spacing: 2) {
            Text(state.elec?.roomShort ?? "宿舍水电")
                .font(.subheadline)
                .foregroundStyle(Tokens.textSecondary)
            HStack {
                Text("生活")
                    .font(.system(size: 34, weight: .bold))
                    .foregroundStyle(Tokens.textPrimary)
                Spacer()
                if state.isRefreshing {
                    ProgressView()
                }
            }
        }
    }

    private func emptyCard(_ text: String) -> some View {
        Text(text)
            .font(.subheadline)
            .foregroundStyle(Tokens.textSecondary)
            .frame(maxWidth: .infinity)
            .padding(20)
            .yigeCard()
    }

    /// 电费/水费大卡：大号等宽数字 + 20 格电表刻度条 + 预计可用天数。
    private func meterCard(_ meter: Meter, title: String, icon: String,
                           unit: String, color: Color) -> some View {
        let low = (meter.estimatedDays ?? 99) < 3
        // 刻度比例：剩余 / 累计购买量，钳制 0...1。
        let fraction = meter.totalBuy > 0
            ? min(max(meter.remaining / meter.totalBuy, 0), 1) : 0
        return VStack(alignment: .leading, spacing: 10) {
            HStack(spacing: 8) {
                Image(systemName: icon).foregroundStyle(color)
                Text(title)
                    .font(.headline)
                    .foregroundStyle(Tokens.textPrimary)
                Text(meter.name)
                    .font(.footnote)
                    .foregroundStyle(Tokens.textTertiary)
                Spacer()
                StatusPill(text: low ? "余额偏低" : "充足",
                           color: low ? Tokens.amber : Tokens.primary)
            }
            HStack(alignment: .firstTextBaseline, spacing: 4) {
                Text(String(format: "%.2f", meter.remaining))
                    .font(.system(size: 40, weight: .bold))
                    .monospacedDigit()
                    .foregroundStyle(Tokens.textPrimary)
                Text(unit)
                    .font(.subheadline)
                    .foregroundStyle(Tokens.textSecondary)
                Spacer()
                Text(String(format: "≈ ¥%.2f", meter.remaining * meter.price))
                    .font(.subheadline)
                    .monospacedDigit()
                    .foregroundStyle(Tokens.textSecondary)
            }
            MeterScale(fraction: fraction, color: color)
            HStack {
                Text("今日已用 \(String(format: "%.1f", meter.todayUse)) \(unit)")
                if let monthUse = meter.monthUse {
                    Text("· 本月 \(String(format: "%.1f", monthUse)) \(unit)")
                }
                Spacer()
                if let days = meter.estimatedDays {
                    Text("预计可用 \(String(format: "%.1f", days)) 天")
                        .foregroundStyle(low ? Tokens.amber : Tokens.textSecondary)
                }
            }
            .font(.footnote)
            .monospacedDigit()
            .foregroundStyle(Tokens.textSecondary)
        }
        .padding(16)
        .yigeCard()
    }

    private func drinkingCard(_ water: DrinkingWater) -> some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(spacing: 8) {
                Image(systemName: "cup.and.saucer").foregroundStyle(Tokens.waterBlue)
                Text("饮用水")
                    .font(.headline)
                    .foregroundStyle(Tokens.textPrimary)
                Spacer()
                Text(water.month)
                    .font(.footnote)
                    .foregroundStyle(Tokens.textTertiary)
            }
            HStack(spacing: 0) {
                stat(value: String(format: "%.1f L", water.todayLiters), label: "今日")
                stat(value: String(format: "%.1f L", water.monthLiters), label: "本月")
                stat(value: "\(water.monthCount) 次", label: "本月次数")
                stat(value: String(format: "¥%.2f", water.monthFare), label: "本月消费")
            }
            if water.timedCount > 0 {
                Text("含 \(water.timedCount) 条计时计费记录（不计入升数）")
                    .font(.caption)
                    .foregroundStyle(Tokens.textTertiary)
            }
            // 最近记录明细：今日升数由哪几次接水累加，一眼可核对。
            let recent = Array(water.records.sorted { $0.time > $1.time }.prefix(5))
            if !recent.isEmpty {
                Divider().overlay(Tokens.hairline)
                ForEach(Array(recent.enumerated()), id: \.offset) { _, r in
                    HStack(spacing: 8) {
                        Text(String(r.time.dropFirst(5).prefix(11)))
                            .font(.caption)
                            .monospacedDigit()
                            .foregroundStyle(Tokens.textSecondary)
                        Text(r.place)
                            .font(.caption)
                            .foregroundStyle(Tokens.textTertiary)
                            .lineLimit(1)
                        Spacer()
                        Text(r.liters.map { Self.litersText($0) } ?? "计时")
                            .font(.caption)
                            .monospacedDigit()
                            .foregroundStyle(Tokens.textPrimary)
                        Text(String(format: "¥%.2f", r.fare))
                            .font(.caption)
                            .monospacedDigit()
                            .foregroundStyle(Tokens.textSecondary)
                    }
                }
            }
        }
        .padding(16)
        .yigeCard()
    }

    /// 升数文案：不足 1 升显示毫升，避免 0.2 L 这种看不出量级的数。
    private static func litersText(_ liters: Double) -> String {
        liters < 1
            ? String(format: "%.0f mL", liters * 1000)
            : String(format: "%.2f L", liters)
    }

    private func stat(value: String, label: String) -> some View {
        VStack(spacing: 3) {
            Text(value)
                .font(.headline)
                .monospacedDigit()
                .foregroundStyle(Tokens.textPrimary)
            Text(label)
                .font(.caption)
                .foregroundStyle(Tokens.textTertiary)
        }
        .frame(maxWidth: .infinity)
    }

    private func cardBalanceCard(_ balance: CardBalance) -> some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(spacing: 8) {
                Image(systemName: "creditcard").foregroundStyle(Tokens.primary)
                Text("校园卡余额")
                    .font(.headline)
                    .foregroundStyle(Tokens.textPrimary)
                Spacer()
                if balance.total < 10 {
                    StatusPill(text: "余额偏低", color: Tokens.amber)
                }
            }
            Text(String(format: "¥%.2f", balance.total))
                .font(.system(size: 34, weight: .bold))
                .monospacedDigit()
                .foregroundStyle(Tokens.textPrimary)
            Text("主账户 ¥\(String(format: "%.2f", balance.mainFare)) · 补助 ¥\(String(format: "%.2f", balance.subsidyFare))")
                .font(.footnote)
                .monospacedDigit()
                .foregroundStyle(Tokens.textSecondary)
        }
        .padding(16)
        .yigeCard()
    }
}
