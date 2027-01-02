import Foundation

/// 会话复合分页游标（置顶降序、更新时间降序、会话 ID 升序）。
public struct ConversationCursor: Sendable, Codable, Equatable, Hashable {
    public let pinned: Bool
    public let updatedAtMillis: Int64
    public let conversationID: String

    public init(pinned: Bool, updatedAtMillis: Int64, conversationID: String) {
        self.pinned = pinned
        self.updatedAtMillis = updatedAtMillis
        self.conversationID = conversationID
    }

    /// 序列化为不透明字符串游标。
    public var encoded: String {
        let flag = pinned ? "1" : "0"
        return "\(flag):\(updatedAtMillis):\(conversationID)"
    }

    /// 解析复合游标字符串。
    public static func decode(_ raw: String) -> ConversationCursor? {
        let parts = raw.split(separator: ":", maxSplits: 2, omittingEmptySubsequences: false)
        guard parts.count == 3,
              let millis = Int64(parts[1]),
              !parts[2].isEmpty else {
            return nil
        }
        return ConversationCursor(
            pinned: parts[0] == "1",
            updatedAtMillis: millis,
            conversationID: String(parts[2])
        )
    }
}

/// 会话列表摘要模型。
public struct ConversationSummary: Sendable, Codable, Equatable, Identifiable, Hashable {
    public var id: String { conversationID }
    public let conversationID: String
    public let title: String
    public let isGroup: Bool
    public let isPinned: Bool
    public let isMuted: Bool
    public let updatedAtMillis: Int64
    public let preview: String
    public let unreadCount: Int
    public let readSeq: Int64
    public let peerReadSeq: Int64
    public let peerDeliveredSeq: Int64
    public let serverMaxSeq: Int64
    public let draft: String?
    public let hasFailedSend: Bool
    public let isSyncing: Bool

    public init(
        conversationID: String,
        title: String,
        isGroup: Bool = false,
        isPinned: Bool = false,
        isMuted: Bool = false,
        updatedAtMillis: Int64,
        preview: String = "",
        unreadCount: Int = 0,
        readSeq: Int64 = 0,
        peerReadSeq: Int64 = 0,
        peerDeliveredSeq: Int64 = 0,
        serverMaxSeq: Int64 = 0,
        draft: String? = nil,
        hasFailedSend: Bool = false,
        isSyncing: Bool = false
    ) {
        self.conversationID = conversationID
        self.title = title
        self.isGroup = isGroup
        self.isPinned = isPinned
        self.isMuted = isMuted
        self.updatedAtMillis = updatedAtMillis
        self.preview = preview
        self.unreadCount = unreadCount
        self.readSeq = readSeq
        self.peerReadSeq = peerReadSeq
        self.peerDeliveredSeq = peerDeliveredSeq
        self.serverMaxSeq = serverMaxSeq
        self.draft = draft
        self.hasFailedSend = hasFailedSend
        self.isSyncing = isSyncing
    }
}

/// 会话分页结果，携带数据代际与版本号供快照合并裁决。
public struct ConversationPage: Sendable, Codable, Equatable {
    public let items: [ConversationSummary]
    public let nextCursor: String?
    public let hasMore: Bool
    public let revision: Int64

    public init(
        items: [ConversationSummary],
        nextCursor: String?,
        hasMore: Bool,
        revision: Int64
    ) {
        self.items = items
        self.nextCursor = nextCursor
        self.hasMore = hasMore
        self.revision = revision
    }
}
