import CheeseIMSDK
import SwiftUI

/// 消息会话列表页。
/// 展示置顶、未读、草稿与发送失败语义；断网/本地只读时显示连接状态条。
public struct ConversationListView: View {
    @Bindable var router: AppRouter
    @State private var searchText: String = ""

    public init(router: AppRouter) {
        self.router = router
    }

    private var filteredConversations: [ConversationSummary] {
        let query = searchText.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !query.isEmpty else { return router.conversations }
        return router.conversations.filter {
            $0.title.localizedCaseInsensitiveContains(query) ||
            $0.preview.localizedCaseInsensitiveContains(query)
        }
    }

    public var body: some View {
        List {
            if let statusBanner {
                Section {
                    HStack(spacing: 8) {
                        Image(systemName: statusBanner.icon)
                            .foregroundStyle(statusBanner.color)
                        Text(statusBanner.text)
                            .font(.footnote)
                            .foregroundStyle(CheeseMobileTheme.primaryInk)
                        Spacer()
                    }
                    .padding(.vertical, 4)
                    .accessibilityElement(children: .combine)
                }
            }

            if filteredConversations.isEmpty {
                ContentUnavailableView(
                    searchText.isEmpty ? "暂无会话" : "未找到匹配会话",
                    systemImage: "message",
                    description: Text(searchText.isEmpty ? "连接恢复后将自动同步会话列表" : "尝试更换搜索关键词")
                )
                .listRowBackground(Color.clear)
            } else {
                ForEach(filteredConversations) { conv in
                    NavigationLink(
                        value: ConversationRoute.chat(
                            conversationID: conv.conversationID,
                            title: conv.title,
                            anchorSeq: nil
                        )
                    ) {
                        ConversationRowView(conversation: conv)
                    }
                    .frame(minHeight: CheeseMobileTheme.minTouchTarget)
                }
            }
        }
        .listStyle(.plain)
        .background(CheeseMobileTheme.canvasBackground)
        .navigationTitle("消息")
        .searchable(text: $searchText, prompt: "搜索会话或消息摘要")
        .refreshable {
            try? await router.client.resume()
            await router.reloadConversations()
        }
    }

    private var statusBanner: (icon: String, text: String, color: Color)? {
        switch router.connectionState {
        case .localOnly:
            return ("wifi.slash", "当前离线，仅显示本地缓存与待发队列", CheeseMobileTheme.statusWarning)
        case .reconnecting:
            return ("arrow.triangle.2.circlepath", "正在重连并核对增量…", CheeseMobileTheme.statusWarning)
        case .connecting:
            return ("network", "正在连接服务…", CheeseMobileTheme.secondaryInk)
        default:
            return nil
        }
    }
}

private struct ConversationRowView: View {
    let conversation: ConversationSummary

    var body: some View {
        HStack(alignment: .center, spacing: 12) {
            ZStack {
                Circle()
                    .fill(CheeseMobileTheme.accent.opacity(0.18))
                    .frame(width: 44, height: 44)
                Image(systemName: conversation.isGroup ? "person.3.fill" : "person.fill")
                    .foregroundStyle(CheeseMobileTheme.onAccent)
                    .accessibilityHidden(true)
            }

            VStack(alignment: .leading, spacing: 4) {
                HStack(spacing: 6) {
                    if conversation.isPinned {
                        Image(systemName: "pin.fill")
                            .font(.caption2)
                            .foregroundStyle(CheeseMobileTheme.statusWarning)
                            .accessibilityLabel("已置顶")
                    }
                    Text(conversation.title)
                        .font(.headline)
                        .foregroundStyle(CheeseMobileTheme.primaryInk)
                        .lineLimit(1)
                    Spacer()
                    Text(Self.formatTimestamp(conversation.updatedAtMillis))
                        .font(.caption)
                        .foregroundStyle(CheeseMobileTheme.secondaryInk)
                }

                HStack(spacing: 6) {
                    if conversation.hasFailedSend {
                        Image(systemName: "exclamationmark.circle.fill")
                            .font(.caption)
                            .foregroundStyle(CheeseMobileTheme.statusDanger)
                            .accessibilityLabel("存在发送失败消息")
                    }
                    if let draft = conversation.draft, !draft.isEmpty {
                        Text("[草稿] \(draft)")
                            .font(.subheadline)
                            .foregroundStyle(CheeseMobileTheme.statusWarning)
                            .lineLimit(1)
                    } else if conversation.isSyncing {
                        Text("同步中…")
                            .font(.subheadline)
                            .foregroundStyle(CheeseMobileTheme.secondaryInk)
                            .lineLimit(1)
                    } else {
                        Text(conversation.preview.isEmpty ? " " : conversation.preview)
                            .font(.subheadline)
                            .foregroundStyle(CheeseMobileTheme.secondaryInk)
                            .lineLimit(1)
                    }
                    Spacer()
                    if conversation.unreadCount > 0 {
                        Text(conversation.unreadCount > 99 ? "99+" : "\(conversation.unreadCount)")
                            .font(.caption2.bold())
                            .foregroundStyle(.white)
                            .padding(.horizontal, 6)
                            .padding(.vertical, 2)
                            .background(Capsule().fill(CheeseMobileTheme.unreadBadge))
                            .accessibilityLabel("未读 \(conversation.unreadCount) 条")
                    }
                }
            }
        }
        .padding(.vertical, 4)
    }

    private static func formatTimestamp(_ millis: Int64) -> String {
        guard millis > 0 else { return "" }
        let date = Date(timeIntervalSince1970: TimeInterval(millis) / 1000.0)
        let formatter = DateFormatter()
        formatter.dateFormat = Calendar.current.isDateInToday(date) ? "HH:mm" : "MM/dd"
        return formatter.string(from: date)
    }
}
