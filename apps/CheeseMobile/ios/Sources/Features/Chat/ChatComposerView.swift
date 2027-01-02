import SwiftUI
import UIKit

/// 原生多行自适应输入控件，严格拦截中文输入法组合态（`markedTextRange != nil`）误发送。
public struct ChatComposerTextView: UIViewRepresentable {
    @Binding var text: String
    let onSend: () -> Void

    public init(text: Binding<String>, onSend: @escaping () -> Void) {
        self._text = text
        self.onSend = onSend
    }

    public func makeCoordinator() -> Coordinator {
        Coordinator(text: $text, onSend: onSend)
    }

    public func makeUIView(context: Context) -> UITextView {
        let textView = UITextView()
        textView.delegate = context.coordinator
        textView.font = .preferredFont(forTextStyle: .body)
        textView.adjustsFontForContentSizeCategory = true
        textView.backgroundColor = .clear
        textView.textColor = CheeseMobileTheme.primaryInkUI
        textView.returnKeyType = .send
        textView.isScrollEnabled = false
        textView.textContainerInset = UIEdgeInsets(top: 10, left: 6, bottom: 10, right: 6)
        textView.setContentCompressionResistancePriority(.defaultLow, for: .horizontal)
        textView.accessibilityLabel = "消息输入框"
        return textView
    }

    public func updateUIView(_ uiView: UITextView, context: Context) {
        if uiView.markedTextRange == nil && uiView.text != text {
            uiView.text = text
        }
        // 多行超过 120pt 时切换内部滚动，防止遮挡时间线。
        let fittingHeight = uiView.sizeThatFits(CGSize(width: uiView.bounds.width, height: .greatestFiniteMagnitude)).height
        uiView.isScrollEnabled = fittingHeight > 120
    }

    public final class Coordinator: NSObject, UITextViewDelegate {
        @Binding var text: String
        let onSend: () -> Void

        init(text: Binding<String>, onSend: @escaping () -> Void) {
            self._text = text
            self.onSend = onSend
        }

        public func textViewDidChange(_ textView: UITextView) {
            guard textView.markedTextRange == nil else { return }
            text = textView.text
        }

        public func textView(
            _ textView: UITextView,
            shouldChangeTextIn range: NSRange,
            replacementText replacement: String
        ) -> Bool {
            // 组合输入态（例如拼音候选）禁止把回车当作发送。
            if replacement == "\n" && textView.markedTextRange == nil {
                let trimmed = textView.text.trimmingCharacters(in: .whitespacesAndNewlines)
                if !trimmed.isEmpty {
                    text = trimmed
                    onSend()
                }
                return false
            }
            return true
        }
    }
}

/// 单层玻璃输入栏容器，兼容 Reduce Transparency 与 ≥ 44×44 pt 触控区。
public struct ChatComposerView: View {
    @Binding var draftText: String
    let onSend: () -> Void
    let onPickImage: () -> Void

    public init(
        draftText: Binding<String>,
        onSend: @escaping () -> Void,
        onPickImage: @escaping () -> Void
    ) {
        self._draftText = draftText
        self.onSend = onSend
        self.onPickImage = onPickImage
    }

    private var canSend: Bool {
        !draftText.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }

    public var body: some View {
        HStack(alignment: .bottom, spacing: 8) {
            Button(action: onPickImage) {
                Image(systemName: "photo")
                    .font(.title3)
                    .foregroundStyle(CheeseMobileTheme.secondaryInk)
                    .cheeseTouchTarget()
            }
            .accessibilityLabel("选择图片")

            ChatComposerTextView(text: $draftText, onSend: onSend)
                .frame(minHeight: CheeseMobileTheme.minTouchTarget, maxHeight: 120)

            Button(action: onSend) {
                Image(systemName: "arrow.up.circle.fill")
                    .font(.title2)
                    .foregroundStyle(canSend ? CheeseMobileTheme.accent : CheeseMobileTheme.secondaryInk.opacity(0.45))
                    .cheeseTouchTarget()
            }
            .disabled(!canSend)
            .accessibilityLabel("发送消息")
        }
        .padding(.horizontal, 8)
        .padding(.vertical, 6)
        .cheeseGlassSurface(cornerRadius: 22)
        .padding(.horizontal, 12)
        .padding(.vertical, 8)
    }
}
