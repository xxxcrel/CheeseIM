import Foundation

/// 经 `CheeseIMClient` 校验代际与版本后分发的事件。
public enum IMEvent: Sendable, Equatable {
    case connectionChanged(state: ConnectionState, sessionEpoch: Int64, revision: Int64)
    case conversationsUpdated(items: [ConversationSummary], sessionEpoch: Int64, revision: Int64)
    case messagesUpdated(conversationID: String, items: [MessageItem], sessionEpoch: Int64, revision: Int64)
    case forceLogout(reason: String, sessionEpoch: Int64, revision: Int64)
    case authError(IMError, sessionEpoch: Int64, revision: Int64)
    case resyncRequired(conversationID: String?, reason: String, sessionEpoch: Int64, revision: Int64)

    public var sessionEpoch: Int64 {
        switch self {
        case .connectionChanged(_, let epoch, _),
             .conversationsUpdated(_, let epoch, _),
             .messagesUpdated(_, _, let epoch, _),
             .forceLogout(_, let epoch, _),
             .authError(_, let epoch, _),
             .resyncRequired(_, _, let epoch, _):
            return epoch
        }
    }

    public var revision: Int64 {
        switch self {
        case .connectionChanged(_, _, let rev),
             .conversationsUpdated(_, _, let rev),
             .messagesUpdated(_, _, _, let rev),
             .forceLogout(_, _, let rev),
             .authError(_, _, let rev),
             .resyncRequired(_, _, _, let rev):
            return rev
        }
    }

    /// 强退与认证错误不可被合并或因缓冲满静默丢弃。
    public var isCritical: Bool {
        switch self {
        case .forceLogout, .authError:
            return true
        default:
            return false
        }
    }
}

/// 跨桥请求信封元数据，对齐 §5 契约。
public struct BridgeRequestEnvelope: Sendable, Codable, Equatable {
    public let version: Int
    public let sessionEpoch: Int64
    public let requestID: String
    public let operation: String
    public let payload: Data

    public init(
        version: Int = 1,
        sessionEpoch: Int64,
        requestID: String,
        operation: String,
        payload: Data = Data()
    ) {
        self.version = version
        self.sessionEpoch = sessionEpoch
        self.requestID = requestID
        self.operation = operation
        self.payload = payload
    }
}
