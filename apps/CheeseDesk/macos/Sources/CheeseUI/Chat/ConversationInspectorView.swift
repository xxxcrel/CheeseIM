import SwiftUI
import CheeseCoreClient

/// 右侧原生 macOS Inspector 会话详情抽屉。
public struct ConversationInspectorView: View {
    @Bindable var store: DeskStore
    public let conversationId: String

    @State private var memberInput = ""
    @State private var confirmDismiss = false
    @State private var confirmDelete = false

    @Environment(\.copyTextAction) private var copyText

    public init(store: DeskStore, conversationId: String) {
        self.store = store
        self.conversationId = conversationId
    }

    private var conversation: ConversationRecord? {
        store.conversations.first { $0.conversationId == conversationId }
    }

    private var isGroup: Bool {
        conversationId.hasPrefix("g:") || conversation?.kind == 1
    }

    private var groupId: String {
        isGroup ? String(conversationId.dropFirst(2)) : ""
    }

    private var peerUserId: String {
        guard conversationId.hasPrefix("s:") else { return "" }
        let parts = conversationId.split(separator: ":").map(String.init)
        guard parts.count == 3 else { return "" }
        return parts[1] == store.userId ? parts[2] : parts[1]
    }

    private var isBlocked: Bool {
        !peerUserId.isEmpty && store.blacklist.contains(peerUserId)
    }

    private var displayTitle: String {
        store.displayTitle(for: conversationId)
    }

    public var body: some View {
        ScrollView {
            VStack(spacing: 14) {
                // 身份摘要卡
                VStack(spacing: 8) {
                    DeskAvatarView(seed: conversationId, label: displayTitle, isGroup: isGroup, size: 54)
                    Text(displayTitle)
                        .font(.headline)
                    Button {
                        copyText(conversationId)
                        store.showToast("已复制会话 ID")
                    } label: {
                        Label(conversationId, systemImage: "doc.on.doc")
                            .font(.system(.caption2, design: .monospaced))
                            .foregroundStyle(.secondary)
                    }
                    .buttonStyle(.plain)

                    if let conv = conversation {
                        Text("MaxSeq #\(conv.serverMaxSeq) · Synced #\(conv.syncedMaxSeq)")
                            .font(.system(.caption2, design: .monospaced))
                            .foregroundStyle(.tertiary)
                    }
                }
                .frame(maxWidth: .infinity)
                .padding(14)
                .adaptiveGlass(in: RoundedRectangle(cornerRadius: 16, style: .continuous))

                // 置顶与消息策略
                VStack(alignment: .leading, spacing: 12) {
                    Toggle("置顶此会话", isOn: Binding(
                        get: { conversation?.pinned ?? false },
                        set: { next in Task { await store.setConversationPinned(conversationId, pinned: next) } }
                    ))
                    .disabled(conversation == nil)

                    Divider()

                    VStack(alignment: .leading, spacing: 6) {
                        Text("消息提醒策略")
                            .font(.caption.weight(.medium))
                            .foregroundStyle(.secondary)
                        LiquidGlassSegmentedControl(
                            options: [
                                GlassTabOption(value: 0, title: "正常"),
                                GlassTabOption(value: 2, title: "免打扰"),
                                GlassTabOption(value: 1, title: "屏蔽")
                            ],
                            selection: Binding<Int>(
                                get: { conversation?.receiveOpt ?? ((conversation?.notNotify ?? false) ? 2 : 0) },
                                set: { opt in Task { await store.setConversationReceiveOpt(conversationId, receiveOpt: opt) } }
                            ),
                            compact: true
                        )
                        .disabled(conversation == nil)
                        .opacity(conversation == nil ? 0.5 : 1)
                    }

                    if conversation == nil {
                        Text("发送首条消息创建会话后可设置置顶与提醒策略")
                            .font(.caption2)
                            .foregroundStyle(.secondary)
                    }
                }
                .padding(14)
                .adaptiveGlass(in: RoundedRectangle(cornerRadius: 16, style: .continuous))

                if !isGroup && !peerUserId.isEmpty {
                    VStack(alignment: .leading, spacing: 8) {
                        Text("隐私与黑名单")
                            .font(.caption.weight(.medium))
                            .foregroundStyle(.secondary)
                        Button(role: isBlocked ? nil : .destructive) {
                            Task {
                                if isBlocked {
                                    await store.unblockUser(peerUserId)
                                } else {
                                    await store.blockUser(peerUserId)
                                }
                            }
                        } label: {
                            Label(isBlocked ? "移出黑名单" : "加入黑名单", systemImage: isBlocked ? "checkmark.shield" : "hand.raised")
                                .frame(maxWidth: .infinity)
                        }
                        .adaptiveGlassButton()
                    }
                    .padding(14)
                    .adaptiveGlass(in: RoundedRectangle(cornerRadius: 16, style: .continuous))
                }

                if isGroup && !groupId.isEmpty {
                    VStack(alignment: .leading, spacing: 10) {
                        Text("群成员管理")
                            .font(.caption.weight(.medium))
                            .foregroundStyle(.secondary)
                        TextField("成员 ID（逗号或空格分隔）", text: $memberInput)
                            .textFieldStyle(.roundedBorder)
                            .font(.system(.caption, design: .monospaced))
                        HStack(spacing: 8) {
                            Button("邀请入群") {
                                let ids = parsedMemberIds()
                                memberInput = ""
                                Task { await store.addGroupMembers(groupId: groupId, userIds: ids) }
                            }
                            .adaptiveGlassButton()
                            .disabled(parsedMemberIds().isEmpty)

                            Button("移除成员") {
                                let ids = parsedMemberIds()
                                memberInput = ""
                                Task { await store.removeGroupMembers(groupId: groupId, userIds: ids) }
                            }
                            .adaptiveGlassButton()
                            .disabled(parsedMemberIds().isEmpty)
                        }
                        Divider()
                        Button("解散该群聊...", role: .destructive) {
                            confirmDismiss = true
                        }
                        .adaptiveGlassButton()
                        .frame(maxWidth: .infinity)
                    }
                    .padding(14)
                    .adaptiveGlass(in: RoundedRectangle(cornerRadius: 16, style: .continuous))
                }

                if conversation != nil {
                    Button("从会话列表移除", role: .destructive) {
                        confirmDelete = true
                    }
                    .adaptiveGlassButton()
                    .frame(maxWidth: .infinity)
                }
            }
            .padding(14)
        }
        .confirmationDialog("解散群聊", isPresented: $confirmDismiss) {
            Button("确认解散", role: .destructive) {
                Task { await store.dismissGroup(groupId) }
            }
            Button("取消", role: .cancel) {}
        } message: {
            Text("确定解散群聊「\(displayTitle)」吗？解散后所有成员将无法继续发消息。")
        }
        .confirmationDialog("删除会话", isPresented: $confirmDelete) {
            Button("删除", role: .destructive) {
                Task { await store.deleteConversation(conversationId) }
            }
            Button("取消", role: .cancel) {}
        } message: {
            Text("确定从会话列表移除「\(displayTitle)」吗？历史消息仍保留在服务端。")
        }
    }

    private func parsedMemberIds() -> [String] {
        memberInput
            .components(separatedBy: CharacterSet(charactersIn: ",， \t\n"))
            .map { $0.trimmingCharacters(in: .whitespaces) }
            .filter { !$0.isEmpty }
    }
}
