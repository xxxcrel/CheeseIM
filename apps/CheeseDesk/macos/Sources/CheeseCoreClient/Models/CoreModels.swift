import Foundation

/// 连接默认参数快照（对应 core.AuthDefaults）。
public struct AuthDefaults: Codable, Sendable, Equatable {
    public var apiBaseUrl: String
    public var tcpAddr: String
    public var deviceId: String
    public var platform: String

    public init(apiBaseUrl: String = "http://127.0.0.1:18079", tcpAddr: String = "127.0.0.1:5148", deviceId: String = "", platform: String = "macos") {
        self.apiBaseUrl = apiBaseUrl
        self.tcpAddr = tcpAddr
        self.deviceId = deviceId
        self.platform = platform
    }
}

/// 当前引擎连接会话快照（对应 engine.SessionSnapshot）。
public struct SessionSnapshot: Codable, Sendable, Equatable {
    public var state: String
    public var userId: String

    public init(state: String = "logged_out", userId: String = "") {
        self.state = state
        self.userId = userId
    }
}

/// 会话摘要与高水位模型（对应 engine.ConversationRecord）。
public struct ConversationRecord: Codable, Sendable, Identifiable, Equatable {
    public var id: String { conversationId }

    public var conversationId: String
    public var title: String
    public var subtitle: String?
    public var kind: Int
    public var lastMessagePreview: String
    public var lastMessageTime: Int64
    public var unreadCount: Int
    public var syncedMaxSeq: Int64
    public var serverMaxSeq: Int64
    public var peerDeliveredSeq: Int64
    public var peerReadSeq: Int64
    public var pinned: Bool
    public var notNotify: Bool
    public var receiveOpt: Int

    public var isGroup: Bool {
        conversationId.hasPrefix("g:") || kind == 1
    }

    public var isMuted: Bool {
        notNotify || receiveOpt == 2 || receiveOpt == 1
    }

    public var displayTitle: String {
        title.isEmpty ? conversationId : title
    }

    public init(
        conversationId: String,
        title: String = "",
        subtitle: String? = nil,
        kind: Int = 0,
        lastMessagePreview: String = "",
        lastMessageTime: Int64 = 0,
        unreadCount: Int = 0,
        syncedMaxSeq: Int64 = 0,
        serverMaxSeq: Int64 = 0,
        peerDeliveredSeq: Int64 = 0,
        peerReadSeq: Int64 = 0,
        pinned: Bool = false,
        notNotify: Bool = false,
        receiveOpt: Int = 0
    ) {
        self.conversationId = conversationId
        self.title = title
        self.subtitle = subtitle
        self.kind = kind
        self.lastMessagePreview = lastMessagePreview
        self.lastMessageTime = lastMessageTime
        self.unreadCount = unreadCount
        self.syncedMaxSeq = syncedMaxSeq
        self.serverMaxSeq = serverMaxSeq
        self.peerDeliveredSeq = peerDeliveredSeq
        self.peerReadSeq = peerReadSeq
        self.pinned = pinned
        self.notNotify = notNotify
        self.receiveOpt = receiveOpt
    }

    enum CodingKeys: String, CodingKey {
        case conversationId, title, subtitle, kind, lastMessagePreview, lastMessageTime
        case unreadCount, syncedMaxSeq, serverMaxSeq, peerDeliveredSeq, peerReadSeq
        case pinned, notNotify, receiveOpt
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        conversationId = try c.decodeIfPresent(String.self, forKey: .conversationId) ?? ""
        title = try c.decodeIfPresent(String.self, forKey: .title) ?? ""
        subtitle = try c.decodeIfPresent(String.self, forKey: .subtitle)
        kind = try c.decodeIfPresent(Int.self, forKey: .kind) ?? 0
        lastMessagePreview = try c.decodeIfPresent(String.self, forKey: .lastMessagePreview) ?? ""
        lastMessageTime = try c.decodeIfPresent(Int64.self, forKey: .lastMessageTime) ?? 0
        unreadCount = try c.decodeIfPresent(Int.self, forKey: .unreadCount) ?? 0
        syncedMaxSeq = try c.decodeIfPresent(Int64.self, forKey: .syncedMaxSeq) ?? 0
        serverMaxSeq = try c.decodeIfPresent(Int64.self, forKey: .serverMaxSeq) ?? 0
        peerDeliveredSeq = try c.decodeIfPresent(Int64.self, forKey: .peerDeliveredSeq) ?? 0
        peerReadSeq = try c.decodeIfPresent(Int64.self, forKey: .peerReadSeq) ?? 0
        pinned = try c.decodeIfPresent(Bool.self, forKey: .pinned) ?? false
        notNotify = try c.decodeIfPresent(Bool.self, forKey: .notNotify) ?? false
        receiveOpt = try c.decodeIfPresent(Int.self, forKey: .receiveOpt) ?? 0
    }
}

/// 标准消息模型（对应 engine.MessageRecord）。
public struct MessageRecord: Codable, Sendable, Identifiable, Equatable {
    public var id: String {
        if !serverMsgId.isEmpty { return "s:\(serverMsgId)" }
        if !clientMsgId.isEmpty { return "c:\(clientMsgId)" }
        return "q:\(conversationId):\(seq):\(sendTime)"
    }

    public var recordId: String
    public var conversationId: String
    public var seq: Int64
    public var clientMsgId: String
    public var serverMsgId: String
    public var senderId: String
    public var senderLabel: String
    public var contentType: Int32
    public var content: String
    public var selfFlag: Bool
    public var sendTime: Int64
    public var createTime: Int64
    public var deliveryState: String
    public var revoked: Bool
    public var revokedBy: String
    public var revokedAt: Int64
    public var mutationVersion: Int64

    enum CodingKeys: String, CodingKey {
        case recordId = "id"
        case conversationId, seq, clientMsgId, serverMsgId, senderId, senderLabel
        case contentType, content
        case selfFlag = "self"
        case sendTime, createTime, deliveryState, revoked, revokedBy, revokedAt, mutationVersion
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        recordId = try c.decodeIfPresent(String.self, forKey: .recordId) ?? ""
        conversationId = try c.decodeIfPresent(String.self, forKey: .conversationId) ?? ""
        seq = try c.decodeIfPresent(Int64.self, forKey: .seq) ?? 0
        clientMsgId = try c.decodeIfPresent(String.self, forKey: .clientMsgId) ?? ""
        serverMsgId = try c.decodeIfPresent(String.self, forKey: .serverMsgId) ?? ""
        senderId = try c.decodeIfPresent(String.self, forKey: .senderId) ?? ""
        senderLabel = try c.decodeIfPresent(String.self, forKey: .senderLabel) ?? ""
        contentType = try c.decodeIfPresent(Int32.self, forKey: .contentType) ?? 101
        content = try c.decodeIfPresent(String.self, forKey: .content) ?? ""
        selfFlag = try c.decodeIfPresent(Bool.self, forKey: .selfFlag) ?? false
        sendTime = try c.decodeIfPresent(Int64.self, forKey: .sendTime) ?? 0
        createTime = try c.decodeIfPresent(Int64.self, forKey: .createTime) ?? 0
        deliveryState = try c.decodeIfPresent(String.self, forKey: .deliveryState) ?? ""
        revoked = try c.decodeIfPresent(Bool.self, forKey: .revoked) ?? false
        revokedBy = try c.decodeIfPresent(String.self, forKey: .revokedBy) ?? ""
        revokedAt = try c.decodeIfPresent(Int64.self, forKey: .revokedAt) ?? 0
        mutationVersion = try c.decodeIfPresent(Int64.self, forKey: .mutationVersion) ?? 0
    }
}

/// 好友记录（sdks/go/types.Friend 无 json tag，按 PascalCase 序列化）。
public struct FriendRecord: Codable, Sendable, Identifiable, Equatable {
    public var id: String { userId }
    public var userId: String
    public var displayName: String
    public var avatarUrl: String

    enum CodingKeys: String, CodingKey {
        case userId = "UserID"
        case displayName = "DisplayName"
        case avatarUrl = "AvatarURL"
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        userId = try c.decodeIfPresent(String.self, forKey: .userId) ?? ""
        displayName = try c.decodeIfPresent(String.self, forKey: .displayName) ?? ""
        avatarUrl = try c.decodeIfPresent(String.self, forKey: .avatarUrl) ?? ""
    }
}

/// 好友申请记录（sdks/go/types.FriendRequest）。
public struct FriendRequestRecord: Codable, Sendable, Identifiable, Equatable {
    public var id: String { "\(fromUserId)->\(toUserId):\(createTime)" }
    public var fromUserId: String
    public var toUserId: String
    public var requestMessage: String
    public var status: Int
    public var createTime: Int64

    enum CodingKeys: String, CodingKey {
        case fromUserId = "FromUserID"
        case toUserId = "ToUserID"
        case requestMessage = "RequestMessage"
        case status = "Status"
        case createTime = "CreateTime"
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        fromUserId = try c.decodeIfPresent(String.self, forKey: .fromUserId) ?? ""
        toUserId = try c.decodeIfPresent(String.self, forKey: .toUserId) ?? ""
        requestMessage = try c.decodeIfPresent(String.self, forKey: .requestMessage) ?? ""
        status = try c.decodeIfPresent(Int.self, forKey: .status) ?? 0
        createTime = try c.decodeIfPresent(Int64.self, forKey: .createTime) ?? 0
    }
}

/// 群组记录（sdks/go/types.Group）。
public struct GroupRecord: Codable, Sendable, Identifiable, Equatable {
    public var id: String { groupId }
    public var groupId: String
    public var groupName: String
    public var avatarUrl: String

    enum CodingKeys: String, CodingKey {
        case groupId = "GroupID"
        case groupName = "GroupName"
        case avatarUrl = "AvatarURL"
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        groupId = try c.decodeIfPresent(String.self, forKey: .groupId) ?? ""
        groupName = try c.decodeIfPresent(String.self, forKey: .groupName) ?? ""
        avatarUrl = try c.decodeIfPresent(String.self, forKey: .avatarUrl) ?? ""
    }
}

/// 社交关系快照（对应 engine.RosterSnapshot）。
public struct RosterSnapshot: Codable, Sendable, Equatable {
    public var friends: [FriendRecord]
    public var incomingRequests: [FriendRequestRecord]
    public var outgoingRequests: [FriendRequestRecord]
    public var groups: [GroupRecord]

    public init(
        friends: [FriendRecord] = [],
        incomingRequests: [FriendRequestRecord] = [],
        outgoingRequests: [FriendRequestRecord] = [],
        groups: [GroupRecord] = []
    ) {
        self.friends = friends
        self.incomingRequests = incomingRequests
        self.outgoingRequests = outgoingRequests
        self.groups = groups
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        friends = try c.decodeIfPresent([FriendRecord].self, forKey: .friends) ?? []
        incomingRequests = try c.decodeIfPresent([FriendRequestRecord].self, forKey: .incomingRequests) ?? []
        outgoingRequests = try c.decodeIfPresent([FriendRequestRecord].self, forKey: .outgoingRequests) ?? []
        groups = try c.decodeIfPresent([GroupRecord].self, forKey: .groups) ?? []
    }
}

/// 建群返回摘要（对应 bizauth.CreatedGroup）。
public struct CreatedGroup: Codable, Sendable, Equatable {
    public var groupId: String
    public var groupName: String
    public var membershipVersion: Int64
    public var memberCount: Int
}

/// FTS5 本地历史搜索命中项（对应 store.SearchHit）。
public struct SearchHit: Codable, Sendable, Identifiable, Equatable {
    public var id: String { "\(conversationId):\(seq):\(serverMsgId)" }
    public var conversationId: String
    public var seq: Int64
    public var serverMsgId: String
    public var senderId: String
    public var senderLabel: String
    public var content: String
    public var sendTime: Int64
}

/// 桌面端偏好设置（对应 config.Preferences）。
public struct DeskPreferences: Codable, Sendable, Equatable {
    public var theme: String
    public var glassIntensity: String
    public var density: String
    public var fontSize: String
    public var sendKey: String
    public var soundEnabled: Bool
    public var desktopNotifications: Bool
    public var releaseWebViewOnClose: Bool

    public init(
        theme: String = "system",
        glassIntensity: String = "standard",
        density: String = "comfortable",
        fontSize: String = "md",
        sendKey: String = "enter",
        soundEnabled: Bool = true,
        desktopNotifications: Bool = true,
        releaseWebViewOnClose: Bool = true
    ) {
        self.theme = theme
        self.glassIntensity = glassIntensity
        self.density = density
        self.fontSize = fontSize
        self.sendKey = sendKey
        self.soundEnabled = soundEnabled
        self.desktopNotifications = desktopNotifications
        self.releaseWebViewOnClose = releaseWebViewOnClose
    }
}

/// 运行时诊断信息（对应 core.DiagnosticsInfo）。
public struct DiagnosticsInfo: Codable, Sendable, Equatable {
    public var userId: String
    public var deviceId: String
    public var platform: String
    public var connectionState: String
    public var apiBaseUrl: String
    public var tcpAddr: String
    public var dataDir: String
    public var sqliteSizeBytes: Int64
    public var appVersion: String
}

/// 送达回执增量（sdks/go/types.DeliveryUpdate）。
public struct DeliveryUpdate: Codable, Sendable, Equatable {
    public var conversationId: String
    public var recipientId: String
    public var deviceId: String
    public var deliveredSeq: Int64
    public var updatedAt: Int64

    enum CodingKeys: String, CodingKey {
        case conversationId = "ConversationID"
        case recipientId = "RecipientID"
        case deviceId = "DeviceID"
        case deliveredSeq = "DeliveredSeq"
        case updatedAt = "UpdatedAt"
    }
}

/// 已读回执增量（sdks/go/types.ReadUpdate）。
public struct ReadUpdate: Codable, Sendable, Equatable {
    public var conversationId: String
    public var readerId: String
    public var readSeq: Int64
    public var updatedAt: Int64

    enum CodingKeys: String, CodingKey {
        case conversationId = "ConversationID"
        case readerId = "ReaderID"
        case readSeq = "ReadSeq"
        case updatedAt = "UpdatedAt"
    }
}

/// 撤回增量（sdks/go/types.RevokeUpdate）。
public struct RevokeUpdate: Codable, Sendable, Equatable {
    public var conversationId: String
    public var serverMsgId: String
    public var operatorUserId: String
    public var operatorName: String
    public var revokedAt: Int64
    public var mutationVersion: Int64

    enum CodingKeys: String, CodingKey {
        case conversationId = "ConversationID"
        case serverMsgId = "ServerMsgID"
        case operatorUserId = "OperatorUserID"
        case operatorName = "OperatorName"
        case revokedAt = "RevokedAt"
        case mutationVersion = "MutationVersion"
    }
}

/// 24ms 合批事件载荷（对应 core.ChatBatchEvent）。
public struct ChatBatchEvent: Codable, Sendable {
    public var conversations: [ConversationRecord]?
    public var removedConversations: [String]?
    public var messagesByConv: [String: [MessageRecord]]?
    public var deliveryUpdates: [DeliveryUpdate]?
    public var readUpdates: [ReadUpdate]?
    public var revokeUpdates: [RevokeUpdate]?
}

/// 输入中事件（对应 core.TypingEvent）。
public struct TypingEvent: Codable, Sendable, Equatable {
    public var conversationId: String
    public var senderId: String?
    public var senderLabel: String?
    public var expiresAt: Int64?
    public var cleared: Bool
}

/// 强踢下线事件（对应 core.ForceLogoutEvent）。
public struct ForceLogoutEvent: Codable, Sendable, Equatable {
    public var reason: String
    public var sessionId: String
    public var deviceId: String
    public var occurredAt: Int64
}

/// 后台错误事件（对应 core.AppErrorEvent）。
public struct AppErrorEvent: Codable, Sendable, Equatable {
    public var conversationId: String?
    public var message: String
}

/// 桌面新消息通知摘要事件（对应 ipc.EventIncomingNotification）。
public struct IncomingNotificationEvent: Codable, Sendable, Equatable {
    public var conversationId: String
    public var convTitle: String
    public var senderLabel: String
    public var body: String
}

/// 核心推送事件强类型联合。
public enum CoreEvent: Sendable {
    case sessionState(SessionSnapshot)
    case chatBatch(ChatBatchEvent)
    case typing(TypingEvent)
    case rosterUpdated(RosterSnapshot)
    case forceLogout(ForceLogoutEvent)
    case appError(AppErrorEvent)
    case incomingNotification(IncomingNotificationEvent)
}
