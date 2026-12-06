import SwiftUI
import CheeseCoreClient

/// 会话过滤标签。
public enum ConversationFilterTab: String, CaseIterable, Sendable {
    case all = "全部"
    case unread = "未读"
    case groups = "群聊"
}

/// 左侧原生 Liquid Glass 侧边栏会话列表。
public struct ConversationListView: View {
    @Bindable var store: DeskStore
    @Binding var searchText: String
    @State private var filterTab: ConversationFilterTab = .all
    @State private var pendingDeleteConv: ConversationRecord?

    @Environment(\.copyTextAction) private var copyText
    @Environment(\.openPopoutAction) private var openPopout

    public init(store: DeskStore, searchText: Binding<String>) {
        self.store = store
        self._searchText = searchText
    }

    private var filtered: [ConversationRecord] {
        let q = searchText.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        return store.conversations.filter { c in
            if filterTab == .unread && c.unreadCount <= 0 { return false }
            if filterTab == .groups && !c.isGroup { return false }
            if q.isEmpty { return true }
            return store.displayTitle(for: c.conversationId).lowercased().contains(q)
                || c.conversationId.lowercased().contains(q)
                || c.lastMessagePreview.lowercased().contains(q)
        }
    }

    public var body: some View {
        VStack(spacing: 8) {
            LiquidGlassSegmentedControl(
                options: [
                    GlassTabOption(value: ConversationFilterTab.all, title: "全部"),
                    GlassTabOption(value: ConversationFilterTab.unread, title: "未读"),
                    GlassTabOption(value: ConversationFilterTab.groups, title: "群聊")
                ],
                selection: $filterTab,
                compact: true
            )
            .padding(.horizontal, 10)
            .padding(.top, 2)

            if filtered.isEmpty {
                ContentUnavailableView(
                    filterTab == .unread ? "没有未读会话" : filterTab == .groups ? "暂无群聊" : "暂无会话",
                    systemImage: filterTab == .groups ? "person.3" : "bubble.left.and.bubble.right",
                    description: Text(filterTab == .groups ? "点击右上角 + 发起第一个群聊" : "从联系人发起单聊或等待新消息")
                )
                .frame(maxWidth: .infinity, maxHeight: .infinity)
            } else {
                List(filtered, selection: Binding<String?>(
                    get: { store.activeConversationId },
                    set: { next in
                        if let next, next != store.activeConversationId {
                            Task { await store.selectConversation(next) }
                        }
                    }
                )) { conv in
                    ConversationRowView(
                        conv: conv,
                        resolvedTitle: store.displayTitle(for: conv.conversationId),
                        typing: store.typingByConv[conv.conversationId],
                        draft: store.activeConversationId == conv.conversationId ? "" : (store.draftsByConv[conv.conversationId] ?? "")
                    )
                    .tag(conv.conversationId)
                    .contextMenu {
                        if conv.unreadCount > 0 {
                            Button("标为已读") {
                                Task { await store.markConversationRead(conv.conversationId) }
                            }
                        }
                        Button(conv.pinned ? "取消置顶" : "置顶会话") {
                            Task { await store.setConversationPinned(conv.conversationId, pinned: !conv.pinned) }
                        }
                        Button(conv.isMuted ? "恢复消息提醒" : "开启免打扰") {
                            Task { await store.setConversationReceiveOpt(conv.conversationId, receiveOpt: conv.isMuted ? 0 : 2) }
                        }
                        Button("在独立窗口打开") {
                            openPopout(conv.conversationId, store.displayTitle(for: conv.conversationId))
                        }
                        Button("复制会话 ID") {
                            copyText(conv.conversationId)
                            store.showToast("已复制会话 ID")
                        }
                        Divider()
                        Button("删除会话...", role: .destructive) {
                            pendingDeleteConv = conv
                        }
                    }
                }
                .listStyle(.sidebar)
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top)
        .confirmationDialog(
            "删除会话",
            isPresented: Binding(
                get: { pendingDeleteConv != nil },
                set: { if !$0 { pendingDeleteConv = nil } }
            ),
            presenting: pendingDeleteConv
        ) { conv in
            Button("从列表移除", role: .destructive) {
                Task { await store.deleteConversation(conv.conversationId) }
            }
            Button("取消", role: .cancel) {}
        } message: { conv in
            Text("确定从列表移除「\(store.displayTitle(for: conv.conversationId))」吗？服务端历史消息仍会保留。")
        }
    }
}

private struct ConversationRowView: View {
    let conv: ConversationRecord
    let resolvedTitle: String
    let typing: TypingEvent?
    let draft: String

    var body: some View {
        HStack(spacing: 10) {
            ZStack(alignment: .topTrailing) {
                DeskAvatarView(seed: conv.conversationId, label: resolvedTitle, isGroup: conv.isGroup, size: 38)
                if conv.pinned {
                    Image(systemName: "pin.fill")
                        .font(.system(size: 8, weight: .bold))
                        .foregroundStyle(.black)
                        .padding(3)
                        .background(Color.cheeseAccent, in: Circle())
                        .offset(x: 4, y: -4)
                }
            }

            VStack(alignment: .leading, spacing: 3) {
                HStack(spacing: 4) {
                    Text(resolvedTitle)
                        .font(.system(size: 13, weight: .semibold))
                        .lineLimit(1)
                    if conv.isMuted {
                        Image(systemName: "bell.slash.fill")
                            .font(.system(size: 10))
                            .foregroundStyle(.secondary)
                    }
                    Spacer()
                    if conv.lastMessageTime > 0 {
                        Text(formatShortTime(conv.lastMessageTime))
                            .font(.system(size: 10).monospacedDigit())
                            .foregroundStyle(.secondary)
                    }
                }

                HStack(spacing: 6) {
                    Group {
                        if let typing, !typing.cleared {
                            Text("\(typing.senderLabel ?? typing.senderId ?? "对方") 正在输入...")
                                .foregroundStyle(.green)
                        } else if !draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                            Text("[草稿] \(draft)")
                                .foregroundStyle(.red)
                        } else {
                            Text(conv.lastMessagePreview.isEmpty ? "点击开始对话" : conv.lastMessagePreview)
                                .foregroundStyle(.secondary)
                        }
                    }
                    .font(.system(size: 11.5))
                    .lineLimit(1)

                    Spacer()

                    if conv.unreadCount > 0 {
                        Text(conv.unreadCount > 99 ? "99+" : "\(conv.unreadCount)")
                            .font(.system(size: 10, weight: .bold).monospacedDigit())
                            .foregroundStyle(conv.isMuted ? .white : .black)
                            .padding(.horizontal, 6)
                            .padding(.vertical, 2)
                            .background(conv.isMuted ? Color.secondary.opacity(0.6) : Color.cheeseAccent, in: Capsule())
                    }
                }
            }
        }
        .padding(.vertical, 3)
    }

    private func formatShortTime(_ ms: Int64) -> String {
        let date = Date(timeIntervalSince1970: TimeInterval(ms) / 1000.0)
        if Calendar.current.isDateInToday(date) {
            return date.formatted(date: .omitted, time: .shortened)
        }
        return date.formatted(.dateTime.month(.defaultDigits).day(.defaultDigits))
    }
}
