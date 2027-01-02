import Foundation

/// 跨语言核心桥接协议，解耦 XCFramework 与离线回归测试。
/// 仅暴露启动、提交、取消、关闭及单一事件回调，禁止暴露 Go channel、context 或数据库句柄。
public protocol MobileCoreBridge: Sendable {
    /// 启动会话句柄并绑定单一事件接收器。
    func start(
        configJSON: Data,
        eventHandler: @escaping @Sendable (Data) -> Void
    ) async throws -> Int64

    /// 提交带代际与请求号的 JSON 信封；队列满时应同步抛出 `.localBridgeBusy`。
    func submit(handle: Int64, request: BridgeRequestEnvelope) async throws -> Data

    /// 取消指定在途请求。
    func cancel(handle: Int64, requestID: String) async throws

    /// 幂等关闭会话句柄，停止接单并等待写入与回调退出后释放。
    func close(handle: Int64) async throws
}

/// 跨桥内部事件载荷。
public struct BridgeEventPayload: Sendable, Codable, Equatable {
    public enum Kind: String, Sendable, Codable {
        case connectionChanged
        case conversationsUpdated
        case messagesUpdated
        case forceLogout
        case authError
        case resyncRequired
    }

    public let kind: Kind
    public let sessionEpoch: Int64
    public let revision: Int64
    public let state: ConnectionState?
    public let conversationID: String?
    public let conversations: [ConversationSummary]?
    public let messages: [MessageItem]?
    public let reason: String?
    public let error: IMError?

    public init(
        kind: Kind,
        sessionEpoch: Int64,
        revision: Int64,
        state: ConnectionState? = nil,
        conversationID: String? = nil,
        conversations: [ConversationSummary]? = nil,
        messages: [MessageItem]? = nil,
        reason: String? = nil,
        error: IMError? = nil
    ) {
        self.kind = kind
        self.sessionEpoch = sessionEpoch
        self.revision = revision
        self.state = state
        self.conversationID = conversationID
        self.conversations = conversations
        self.messages = messages
        self.reason = reason
        self.error = error
    }

    /// 转换为上层强类型事件。
    public func toIMEvent() -> IMEvent? {
        switch kind {
        case .connectionChanged:
            guard let state else { return nil }
            return .connectionChanged(state: state, sessionEpoch: sessionEpoch, revision: revision)
        case .conversationsUpdated:
            return .conversationsUpdated(
                items: conversations ?? [],
                sessionEpoch: sessionEpoch,
                revision: revision
            )
        case .messagesUpdated:
            guard let conversationID else { return nil }
            return .messagesUpdated(
                conversationID: conversationID,
                items: messages ?? [],
                sessionEpoch: sessionEpoch,
                revision: revision
            )
        case .forceLogout:
            return .forceLogout(
                reason: reason ?? "账号已在其他设备登录",
                sessionEpoch: sessionEpoch,
                revision: revision
            )
        case .authError:
            let err = error ?? IMError(.tokenInvalid, message: reason ?? "认证失败")
            return .authError(err, sessionEpoch: sessionEpoch, revision: revision)
        case .resyncRequired:
            return .resyncRequired(
                conversationID: conversationID,
                reason: reason ?? "需要重同步",
                sessionEpoch: sessionEpoch,
                revision: revision
            )
        }
    }
}
