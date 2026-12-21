import SwiftUI

/// 6 位终端码格子输入：一格一个数字，当前位（下一个待填的格子）高亮。
/// 键盘输入由格子底下隐藏的 TextField 承接（普通键盘、可自由切换输入法，
/// 只留数字、最多 6 位；无键盘完成按钮）；输满 6 位自动收键盘。
/// 点某个格子从该位重新输入（该位及之后清空），删除键逐位回退。
/// 热水卡与洗浴卡共用同一组件，值由调用方持有。
struct TermcodeCells: View {
    @Binding var code: String
    var disabled = false
    /// 调用方需要主动收键盘时传入自己的 FocusState 绑定，不传则内部管理。
    var focusBinding: FocusState<Bool>.Binding?
    @FocusState private var internalFocused: Bool

    private var focused: FocusState<Bool>.Binding {
        focusBinding ?? $internalFocused
    }

    var body: some View {
        ZStack {
            TextField("", text: $code)
                .keyboardType(.default)
                .autocorrectionDisabled()
                .textInputAutocapitalization(.never)
                .focused(focused)
                .foregroundStyle(.clear)
                .tint(.clear)
                .opacity(0.01)
                .frame(height: 48)
                .onChange(of: code) { _, newValue in
                    // 普通键盘可自由切换输入法，内容只留数字、最多 6 位。
                    let digits = String(
                        newValue.filter { $0.isASCII && $0.isNumber }.prefix(6))
                    if digits != newValue {
                        code = digits
                    }
                    // 输满 6 位自动收键盘（点格子删改时位数不足，不会触发；
                    // 另一处卡片改值时本处未聚焦，也不会误收）。
                    if digits.count == 6 && focused.wrappedValue {
                        focused.wrappedValue = false
                    }
                }
            HStack(spacing: 6) {
                ForEach(0..<6, id: \.self) { index in
                    cell(index)
                }
            }
        }
        .disabled(disabled)
    }

    private func cell(_ index: Int) -> some View {
        let digit: String? = index < code.count
            ? String(code[code.index(code.startIndex, offsetBy: index)])
            : nil
        // 当前位：键盘打开时下一个待填的格子。
        let isCurrent = focused.wrappedValue && index == code.count
        return Button {
            tapCell(index)
        } label: {
            Text(digit ?? "")
                .font(.title3.weight(.semibold))
                .monospacedDigit()
                .foregroundStyle(Tokens.textPrimary)
                .frame(maxWidth: .infinity)
                .frame(height: 48)
                .background(Tokens.background,
                            in: RoundedRectangle(cornerRadius: 12,
                                                 style: .continuous))
                .overlay(
                    RoundedRectangle(cornerRadius: 12, style: .continuous)
                        .stroke(isCurrent ? Tokens.primary : Tokens.hairline,
                                lineWidth: isCurrent ? 1.5 : 0.5))
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(
            "终端码第 \(index + 1) 位\(digit.map { "，\($0)" } ?? "，空")")
    }

    private func tapCell(_ index: Int) {
        // 点已填的格子：从该位起清空重新输入；点空格子只打开键盘接着输。
        if index < code.count {
            code = String(code.prefix(index))
        }
        focused.wrappedValue = true
    }
}
