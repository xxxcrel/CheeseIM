import SwiftUI
import CheeseCoreClient

private let quickEmojis = [
    "😀", "😂", "🥰", "😎", "🤔", "😭", "👍", "👏",
    "🙏", "🔥", "🎉", "❤️", "👌", "🚀", "✨", "👀",
    "💯", "🤝", "☕", "🧀"
]

/// 主聊天详情视图：消息滚动流 + 原生 Liquid Glass 悬浮输入胶囊（消息从下方实时折射穿过）。
public struct ChatDetailView: View {
    @Bindable var store: DeskStore
    public let conversationId: String
    public let popoutMode: Bool

    @State private var emojiPopoverOpen = false
    @FocusState private var composerFocused: Bool

    @Environment(\.copyTextAction) private var copyText
    @Environment(\.openPopoutAction) private var openPopout
    @Environment(\.controlActiveState) private var controlActiveState

    public init(store: DeskStore, conversationId: String, popoutMode: Bool = false) {
        self.store = store
        self.conversationId = conversationId
        self.popoutMode = popoutMode
    }

    private var conversation: ConversationRecord? {
        store.conversations.first { $0.conversationId == conversationId }
    }

    private var messages: [MessageRecord] {
        store.messagesByConv[conversationId] ?? []
    }

    private var isGroup: Bool {
        conversationId.hasPrefix("g:") || conversation?.kind == 1
    }

    private var displayTitle: String {
        store.displayTitle(for: conversationId)
    }

    private var isCompact: Bool {
        store.preferences.density == "compact"
    }

    private var draftBinding: Binding<String> {
        Binding(
            get: { store.draftsByConv[conversationId] ?? "" },
            set: { next in
                store.draftsByConv[conversationId] = next
                store.sendTyping(conversationId: conversationId, starting: !next.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
            }
        )
    }

    public var body: some View {
        ScrollViewReader { proxy in
            ScrollView {
                LazyVStack(spacing: isCompact ? 5 : 9) {
                    if store.hasMoreOlderByConv[conversationId] == true, !messages.isEmpty {
                        Button {
                            Task { await store.loadOlderMessages(for: conversationId) }
                        } label: {
                            HStack(spacing: 6) {
                                if store.loadingOlder {
                                    ProgressView().controlSize(.mini)
                                } else {
                                    Image(systemName: "clock.arrow.circlepath")
                                }
                                Text("加载更早历史消息")
                            }
                            .font(.caption)
                            .padding(.horizontal, 12)
                            .padding(.vertical, 5)
                            .adaptiveGlass(in: Capsule(), interactive: true)
                        }
                        .buttonStyle(.plain)
                        .padding(.top, 8)
                    }

                    if store.loadingMessages && messages.isEmpty {
                        ProgressView("正在同步消息...")
                            .padding(.top, 80)
                    } else if messages.isEmpty {
                        ContentUnavailableView(
                            "暂无消息记录",
                            systemImage: "ellipsis.bubble",
                            description: Text("发一句招呼开始对话吧")
                        )
                        .padding(.top, 80)
                    } else {
                        ForEach(Array(messages.enumerated()), id: \.element.id) { idx, msg in
                            let prev = idx > 0 ? messages[idx - 1] : nil
                            let showDate = shouldShowDateDivider(prev: prev?.sendTime, curr: msg.sendTime)
                            let grouped = !showDate
                                && prev != nil
                                && !(prev?.revoked ?? false)
                                && !msg.revoked
                                && prev?.selfFlag == msg.selfFlag
                                && prev?.senderId == msg.senderId
                                && abs(msg.sendTime - (prev?.sendTime ?? 0)) < 3 * 60 * 1000

                            if showDate && msg.sendTime > 0 {
                                Text(formatDateDivider(msg.sendTime))
                                    .font(.caption2)
                                    .foregroundStyle(.secondary)
                                    .padding(.horizontal, 10)
                                    .padding(.vertical, 3)
                                    .adaptiveGlass(in: Capsule())
                                    .padding(.vertical, 6)
                            }

                            MessageBubbleRow(
                                message: msg,
                                compact: isCompact,
                                grouped: grouped,
                                showSenderName: isGroup,
                                fontSize: messageFontSize(for: store.preferences.fontSize),
                                onCopyText: {
                                    copyText(msg.content)
                                    store.showToast("已复制到剪贴板")
                                },
                                onCopyMsgId: {
                                    copyText(msg.serverMsgId)
                                    store.showToast("已复制消息 ID")
                                },
                                onRevoke: {
                                    Task { await store.revokeMessage(conversationId: conversationId, serverMsgId: msg.serverMsgId) }
                                }
                            )
                            .id(msg.id)
                        }
                    }

                    if let typing = store.typingByConv[conversationId], !typing.cleared {
                        HStack(spacing: 6) {
                            Image(systemName: "ellipsis.bubble.fill")
                                .symbolEffect(.pulse)
                                .foregroundStyle(.green)
                            Text("\(typing.senderLabel ?? typing.senderId ?? "对方") 正在输入...")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                            Spacer()
                        }
                        .padding(.top, 4)
                    }

                    Color.clear.frame(height: 12).id("bottom-anchor")
                }
                .padding(.horizontal, 18)
                .padding(.vertical, 12)
            }
            .onChange(of: messages.count) { _, _ in
                withAnimation(.easeOut(duration: 0.18)) {
                    proxy.scrollTo("bottom-anchor", anchor: .bottom)
                }
                if controlActiveState == .key {
                    Task { await store.markReadIfNeeded(conversationId) }
                }
            }
            .onAppear {
                proxy.scrollTo("bottom-anchor", anchor: .bottom)
                if controlActiveState == .key {
                    Task { await store.markReadIfNeeded(conversationId) }
                }
            }
            .onChange(of: controlActiveState) { _, next in
                if next == .key {
                    Task { await store.markReadIfNeeded(conversationId) }
                }
            }
            .onChange(of: composerFocused) { _, focused in
                if focused {
                    Task { await store.markReadIfNeeded(conversationId) }
                }
            }
            .simultaneousGesture(TapGesture().onEnded {
                Task { await store.markReadIfNeeded(conversationId) }
            })
            .adaptiveSoftScrollEdge()
            // 原生 Liquid Glass 悬浮输入栏：使用 safeAreaInset 让滚动消息从其下方实时折射穿过
            .safeAreaInset(edge: .bottom) {
                composerBar
                    .padding(.horizontal, 16)
                    .padding(.bottom, 12)
                    .padding(.top, 4)
            }
        }
        .navigationTitle(displayTitle)
        .navigationSubtitle(conversationId)
        .toolbar {
            ToolbarItemGroup(placement: .automatic) {
                if let conv = conversation {
                    Button {
                        Task { await store.setConversationPinned(conversationId, pinned: !conv.pinned) }
                    } label: {
                        Image(systemName: conv.pinned ? "pin.fill" : "pin")
                    }
                    .help(conv.pinned ? "取消置顶" : "置顶会话")

                    Button {
                        Task { await store.setConversationReceiveOpt(conversationId, receiveOpt: conv.isMuted ? 0 : 2) }
                    } label: {
                        Image(systemName: conv.isMuted ? "bell.slash.fill" : "bell")
                    }
                    .help(conv.isMuted ? "恢复消息提醒" : "开启免打扰")
                }

                if !popoutMode {
                    Button {
                        openPopout(conversationId, displayTitle)
                    } label: {
                        Image(systemName: "arrow.up.right.square")
                    }
                    .help("在独立窗口打开")

                    Button {
                        store.inspectorOpen.toggle()
                    } label: {
                        Image(systemName: "sidebar.right")
                    }
                    .help("会话详情 (⌘I)")
                }
            }
        }
    }

    private var composerBar: some View {
        HStack(alignment: .bottom, spacing: 10) {
            Button {
                emojiPopoverOpen.toggle()
            } label: {
                Image(systemName: "face.smiling")
                    .font(.system(size: 17))
                    .frame(width: 32, height: 32)
            }
            .buttonStyle(.plain)
            .adaptiveGlass(in: Circle(), interactive: true)
            .popover(isPresented: $emojiPopoverOpen, arrowEdge: .top) {
                LazyVGrid(columns: Array(repeating: GridItem(.fixed(36)), count: 5), spacing: 6) {
                    ForEach(quickEmojis, id: \.self) { em in
                        Button(em) {
                            store.draftsByConv[conversationId] = (store.draftsByConv[conversationId] ?? "") + em
                            emojiPopoverOpen = false
                            composerFocused = true
                        }
                        .buttonStyle(.plain)
                        .font(.title3)
                        .frame(width: 34, height: 34)
                    }
                }
                .padding(10)
            }

            TextField(
                store.preferences.sendKey == "mod_enter"
                    ? "输入消息，⌘ + Enter 发送..."
                    : "输入消息，Enter 发送...",
                text: draftBinding,
                axis: .vertical
            )
            .textFieldStyle(.plain)
            .lineLimit(1...5)
            .font(.system(size: messageFontSize(for: store.preferences.fontSize)))
            .focused($composerFocused)
            .padding(.horizontal, 14)
            .padding(.vertical, 9)
            .adaptiveGlass(in: RoundedRectangle(cornerRadius: 20, style: .continuous))
            .onSubmit {
                if store.preferences.sendKey != "mod_enter" {
                    sendCurrentDraft()
                }
            }

            Button {
                sendCurrentDraft()
            } label: {
                Image(systemName: "arrow.up")
                    .font(.system(size: 14, weight: .bold))
                    .foregroundStyle(canSend ? .black : .secondary)
                    .frame(width: 34, height: 34)
            }
            .buttonStyle(.plain)
            .adaptiveGlass(
                in: Circle(),
                interactive: true,
                tint: canSend ? Color.cheeseAccent : nil
            )
            .disabled(!canSend)
            .keyboardShortcut(.return, modifiers: store.preferences.sendKey == "mod_enter" ? [.command] : [])
        }
        .adaptiveGlassContainer(spacing: 10)
    }

    private var canSend: Bool {
        !(store.draftsByConv[conversationId] ?? "").trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }

    private func sendCurrentDraft() {
        let text = store.draftsByConv[conversationId] ?? ""
        Task { await store.sendText(conversationId: conversationId, text: text) }
    }

    private func shouldShowDateDivider(prev: Int64?, curr: Int64) -> Bool {
        guard curr > 0 else { return false }
        guard let prev, prev > 0 else { return true }
        let d1 = Date(timeIntervalSince1970: TimeInterval(prev) / 1000.0)
        let d2 = Date(timeIntervalSince1970: TimeInterval(curr) / 1000.0)
        return !Calendar.current.isDate(d1, inSameDayAs: d2)
    }

    private func formatDateDivider(_ ms: Int64) -> String {
        let d = Date(timeIntervalSince1970: TimeInterval(ms) / 1000.0)
        if Calendar.current.isDateInToday(d) { return "今天" }
        if Calendar.current.isDateInYesterday(d) { return "昨天" }
        return d.formatted(.dateTime.month().day())
    }
}

private struct MessageBubbleRow: View {
    let message: MessageRecord
    let compact: Bool
    let grouped: Bool
    let showSenderName: Bool
    let fontSize: CGFloat
    let onCopyText: () -> Void
    let onCopyMsgId: () -> Void
    let onRevoke: () -> Void

    var body: some View {
        HStack(alignment: .bottom, spacing: 6) {
            if message.selfFlag { Spacer(minLength: 64) }

            VStack(alignment: message.selfFlag ? .trailing : .leading, spacing: compact ? 2 : 4) {
                if !grouped {
                    HStack(spacing: 6) {
                        if !message.selfFlag && (showSenderName || !message.senderLabel.isEmpty) {
                            Text(message.senderLabel.isEmpty ? message.senderId : message.senderLabel)
                                .font(.caption2.weight(.medium))
                                .foregroundStyle(.secondary)
                        }
                        if message.sendTime > 0 {
                            Text(Date(timeIntervalSince1970: TimeInterval(message.sendTime) / 1000.0).formatted(date: .omitted, time: .shortened))
                                .font(.caption2.monospacedDigit())
                                .foregroundStyle(.tertiary)
                        }
                    }
                    .padding(.horizontal, 4)
                }

                HStack(alignment: .bottom, spacing: 5) {
                    if message.selfFlag && !message.revoked {
                        deliveryIcon
                    }

                    bubbleContent
                        .contextMenu {
                            if !message.revoked {
                                Button("复制文本", action: onCopyText)
                                if !message.serverMsgId.isEmpty {
                                    Button("复制消息 ID", action: onCopyMsgId)
                                }
                                if message.selfFlag && !message.serverMsgId.isEmpty {
                                    Divider()
                                    Button("撤回消息", role: .destructive, action: onRevoke)
                                }
                            }
                        }
                }
            }

            if !message.selfFlag { Spacer(minLength: 64) }
        }
    }

    @ViewBuilder
    private var bubbleContent: some View {
        if message.revoked {
            Text(message.revokedBy.isEmpty ? "消息已撤回" : "\(message.revokedBy) 撤回了一条消息")
                .font(.caption.italic())
                .foregroundStyle(.secondary)
                .padding(.horizontal, 12)
                .padding(.vertical, 6)
                .adaptiveGlass(in: Capsule())
        } else if message.selfFlag {
            Text(message.content)
                .font(.system(size: fontSize, weight: .medium))
                .foregroundStyle(.primary)
                .textSelection(.enabled)
                .padding(.horizontal, compact ? 11 : 14)
                .padding(.vertical, compact ? 6 : 8.5)
                .adaptiveGlass(
                    in: RoundedRectangle(cornerRadius: 17, style: .continuous),
                    tint: Color.cheeseAccent.opacity(0.45)
                )
        } else {
            Text(message.content)
                .font(.system(size: fontSize))
                .textSelection(.enabled)
                .padding(.horizontal, compact ? 11 : 14)
                .padding(.vertical, compact ? 6 : 8.5)
                .adaptiveGlass(in: RoundedRectangle(cornerRadius: 17, style: .continuous))
        }
    }

    @ViewBuilder
    private var deliveryIcon: some View {
        switch message.deliveryState {
        case "sending":
            Image(systemName: "clock")
                .font(.system(size: 10))
                .foregroundStyle(.tertiary)
        case "broker_accepted":
            Image(systemName: "checkmark")
                .font(.system(size: 10))
                .foregroundStyle(.secondary)
        case "delivered":
            Image(systemName: "checkmark.circle")
                .font(.system(size: 11))
                .foregroundStyle(.secondary)
        case "read":
            Image(systemName: "checkmark.circle.fill")
                .font(.system(size: 11))
                .foregroundStyle(Color.cheeseAccent)
        default:
            EmptyView()
        }
    }
}
