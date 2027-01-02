import Foundation

/// 消息投递与持久化状态。
public enum MessageDeliveryState: String, Sendable, Codable, Equatable {
    /// 本地已入队，尚未尝试网络发送。
    case queued
    /// 正在尝试发往网关。
    case sending
    /// 网关已受理 INGRESS，等待历史提交确认。
    case brokerAccepted
    /// 发送结果未知（超时/断线/重启），等待按原 ID 核对。
    case pendingConfirm
    /// 历史事务已提交，已获得正式 seq。
    case sent
    /// 单聊对端设备已确认送达。
    case delivered
    /// 单聊对端已读水位覆盖。
    case read
    /// 确定未提交或被拒收，保留失败原因。
    case failed
}

/// 消息内容类型。
public enum MessageContentKind: String, Sendable, Codable, Equatable {
    case text
    case image
    case system
    case unknown
}

/// 稳定行标识消息模型；原生列表 diff 与锚点恢复以 `localID` 为主键。
public struct MessageItem: Sendable, Codable, Equatable, Identifiable, Hashable {
    public var id: String { localID }
    /// 本地稳定主键，ACK 或历史合并时保持不变。
    public let localID: String
    /// 客户端幂等发送意图 ID。
    public let intentID: String?
    public let conversationID: String
    public let senderID: String
    /// 服务端历史事务分配的正式序号；未提交本地消息为 nil。
    public let seq: Int64?
    public let serverMsgID: String?
    public let clientMsgID: String?
    public let kind: MessageContentKind
    public let text: String
    public let attachment: AccountFile?
    public let createdAtMillis: Int64
    public let deliveryState: MessageDeliveryState
    public let revoked: Bool
    public let failureCode: Int?
    public let failureReason: String?

    public init(
        localID: String,
        intentID: String? = nil,
        conversationID: String,
        senderID: String,
        seq: Int64? = nil,
        serverMsgID: String? = nil,
        clientMsgID: String? = nil,
        kind: MessageContentKind = .text,
        text: String = "",
        attachment: AccountFile? = nil,
        createdAtMillis: Int64,
        deliveryState: MessageDeliveryState,
        revoked: Bool = false,
        failureCode: Int? = nil,
        failureReason: String? = nil
    ) {
        self.localID = localID
        self.intentID = intentID
        self.conversationID = conversationID
        self.senderID = senderID
        self.seq = seq
        self.serverMsgID = serverMsgID
        self.clientMsgID = clientMsgID
        self.kind = kind
        self.text = text
        self.attachment = attachment
        self.createdAtMillis = createdAtMillis
        self.deliveryState = deliveryState
        self.revoked = revoked
        self.failureCode = failureCode
        self.failureReason = failureReason
    }

    /// 撤回态展示文本不暴露原正文。
    public var displayText: String {
        if revoked {
            return "消息已撤回"
        }
        switch kind {
        case .text, .system:
            return text
        case .image:
            return text.isEmpty ? "[图片]" : text
        case .unknown:
            return "[暂不支持的消息类型]"
        }
    }
}

/// 消息查询窗口；无 `seq` 的本地消息不得作为历史翻页边界。
public enum MessageWindow: Sendable, Codable, Equatable, Hashable {
    case latest(limit: Int)
    case before(seq: Int64, limit: Int)
    case after(seq: Int64, limit: Int)
    case around(seq: Int64, limit: Int)

    public var limit: Int {
        switch self {
        case .latest(let limit),
             .before(_, let limit),
             .after(_, let limit),
             .around(_, let limit):
            return max(1, limit)
        }
    }
}

/// 消息窗口分页结果。
public struct MessagePage: Sendable, Codable, Equatable {
    public let conversationID: String
    public let items: [MessageItem]
    public let hasOlder: Bool
    public let hasNewer: Bool
    public let revision: Int64

    public init(
        conversationID: String,
        items: [MessageItem],
        hasOlder: Bool,
        hasNewer: Bool,
        revision: Int64
    ) {
        self.conversationID = conversationID
        self.items = items
        self.hasOlder = hasOlder
        self.hasNewer = hasNewer
        self.revision = revision
    }
}
