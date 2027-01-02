import Foundation

/// 用于离线单元测试与界面预览的内存确定性桥接实现。
/// 按账号隔离内存状态，支持显式注入事件以验证代际隔离、离线解锁、幂等入队与并发取消。
public actor InMemoryMobileBridge: MobileCoreBridge {
    private struct Session {
        let handle: Int64
        var eventHandler: @Sendable (Data) -> Void
        var closed: Bool = false
        var identity: VerifiedIdentity?
        var connectionState: ConnectionState = .locked
        var revision: Int64 = 0
        var conversations: [String: ConversationSummary] = [:]
        var messagesByConversation: [String: [MessageItem]] = [:]
        var intentToLocalID: [String: String] = [:]
        var intentFingerprints: [String: String] = [:]
        var nextLocalSeq: Int64 = 1
    }

    private var nextHandle: Int64 = 1
    private var sessions: [Int64: Session] = [:]
    private var persistedByAccount: [String: ([String: ConversationSummary], [String: [MessageItem]], [String: String], [String: String])] = [:]
    private var expectedAuthUserIDByToken: [String: String] = [:]
    private var shouldRejectNextConnect: IMError?
    private let encoder = JSONEncoder()
    private let decoder = JSONDecoder()

    public init() {}

    /// 预置账号会话与消息快照，用于测试与预览。
    public func seed(
        accountScopeKey: String,
        conversations: [ConversationSummary],
        messages: [String: [MessageItem]] = [:]
    ) {
        var convMap: [String: ConversationSummary] = [:]
        for conv in conversations {
            convMap[conv.conversationID] = conv
        }
        persistedByAccount[accountScopeKey] = (convMap, messages, [:], [:])
    }

    /// 配置指定令牌在 `connect` 时返回的服务端用户 ID，用于验证错误账号拦截（R13）。
    public func registerToken(_ token: String, userID: String) {
        expectedAuthUserIDByToken[token] = userID
    }

    /// 注入下一次 `connect` 失败错误。
    public func failNextConnect(with error: IMError?) {
        shouldRejectNextConnect = error
    }

    /// 获取当前仍处于打开状态的句柄数量，用于生命周期泄漏回归。
    public func activeHandleCount() -> Int {
        sessions.count
    }

    /// 向指定句柄主动注入桥接事件，用于验证旧代际/旧版本过滤（R07、R10）。
    public func emitEvent(_ payload: BridgeEventPayload, to handle: Int64) {
        guard let session = sessions[handle], !session.closed else { return }
        guard let data = try? encoder.encode(payload) else { return }
        session.eventHandler(data)
    }

    public func start(
        configJSON: Data,
        eventHandler: @escaping @Sendable (Data) -> Void
    ) async throws -> Int64 {
        let handle = nextHandle
        nextHandle += 1
        sessions[handle] = Session(handle: handle, eventHandler: eventHandler)
        return handle
    }

    public func submit(handle: Int64, request: BridgeRequestEnvelope) async throws -> Data {
        guard var session = sessions[handle], !session.closed else {
            throw IMError(.localClientClosed, message: "会话句柄已关闭", requestID: request.requestID)
        }

        switch request.operation {
        case "open_local":
            let identity = try decoder.decode(VerifiedIdentity.self, from: request.payload)
            guard !identity.isLoggedOut else {
                throw IMError(.localLocked, message: "账号已退出，需重新认证", requestID: request.requestID)
            }
            guard identity.isOfflineValid() else {
                throw IMError(.localIdentityExpired, message: "离线授权已过期或无效", requestID: request.requestID)
            }
            session.identity = identity
            session.connectionState = .localOnly
            let stored = persistedByAccount[identity.accountScopeKey] ?? ([:], [:], [:], [:])
            session.conversations = stored.0
            session.messagesByConversation = stored.1
            session.intentToLocalID = stored.2
            session.intentFingerprints = stored.3
            session.revision += 1
            sessions[handle] = session
            emit(
                BridgeEventPayload(
                    kind: .connectionChanged,
                    sessionEpoch: request.sessionEpoch,
                    revision: session.revision,
                    state: .localOnly
                ),
                handler: session.eventHandler
            )
            return Data()

        case "connect":
            guard let identity = session.identity else {
                throw IMError(.localLocked, message: "尚未完成本地解锁", requestID: request.requestID)
            }
            if let error = shouldRejectNextConnect {
                shouldRejectNextConnect = nil
                throw error
            }
            struct ConnectPayload: Codable { let token: String }
            let payload = try decoder.decode(ConnectPayload.self, from: request.payload)
            if payload.token.isEmpty {
                throw IMError(.tokenInvalid, message: "凭证为空", requestID: request.requestID)
            }
            if let authUserID = expectedAuthUserIDByToken[payload.token], authUserID != identity.userID {
                session.connectionState = .locked
                sessions[handle] = session
                throw IMError(
                    .localIdentityMismatch,
                    message: "服务端返回账号与本地库归属不匹配",
                    requestID: request.requestID
                )
            }
            session.connectionState = .online
            session.revision += 1
            sessions[handle] = session
            emit(
                BridgeEventPayload(
                    kind: .connectionChanged,
                    sessionEpoch: request.sessionEpoch,
                    revision: session.revision,
                    state: .online
                ),
                handler: session.eventHandler
            )
            return Data()

        case "resume":
            guard session.identity != nil else {
                throw IMError(.localLocked, message: "尚未完成本地解锁", requestID: request.requestID)
            }
            session.revision += 1
            let state: ConnectionState = session.connectionState == .online ? .online : .localOnly
            session.connectionState = state
            sessions[handle] = session
            emit(
                BridgeEventPayload(
                    kind: .resyncRequired,
                    sessionEpoch: request.sessionEpoch,
                    revision: session.revision,
                    reason: "resume_refresh"
                ),
                handler: session.eventHandler
            )
            return Data()

        case "conversations":
            struct Query: Codable {
                let after: String?
                let limit: Int
            }
            let query = try decoder.decode(Query.self, from: request.payload)
            let sorted = session.conversations.values.sorted { lhs, rhs in
                if lhs.isPinned != rhs.isPinned { return lhs.isPinned && !rhs.isPinned }
                if lhs.updatedAtMillis != rhs.updatedAtMillis { return lhs.updatedAtMillis > rhs.updatedAtMillis }
                return lhs.conversationID < rhs.conversationID
            }
            let filtered: [ConversationSummary]
            if let afterRaw = query.after, let cursor = ConversationCursor.decode(afterRaw) {
                filtered = sorted.filter { item in
                    if item.isPinned != cursor.pinned {
                        return !item.isPinned && cursor.pinned
                    }
                    if item.updatedAtMillis != cursor.updatedAtMillis {
                        return item.updatedAtMillis < cursor.updatedAtMillis
                    }
                    return item.conversationID > cursor.conversationID
                }
            } else {
                filtered = sorted
            }
            let pageLimit = max(1, query.limit)
            let items = Array(filtered.prefix(pageLimit))
            let hasMore = filtered.count > pageLimit
            let nextCursor = items.last.map {
                ConversationCursor(
                    pinned: $0.isPinned,
                    updatedAtMillis: $0.updatedAtMillis,
                    conversationID: $0.conversationID
                ).encoded
            }
            let page = ConversationPage(
                items: items,
                nextCursor: hasMore ? nextCursor : nil,
                hasMore: hasMore,
                revision: session.revision
            )
            return try encoder.encode(page)

        case "messages":
            struct Query: Codable {
                let conversationID: String
                let window: MessageWindow
            }
            let query = try decoder.decode(Query.self, from: request.payload)
            let all = (session.messagesByConversation[query.conversationID] ?? []).sorted { lhs, rhs in
                switch (lhs.seq, rhs.seq) {
                case let (l?, r?): return l < r
                case (nil, _?): return false
                case (_?, nil): return true
                case (nil, nil): return lhs.createdAtMillis < rhs.createdAtMillis
                }
            }
            let limit = query.window.limit
            let result: [MessageItem]
            var hasOlder = false
            var hasNewer = false
            switch query.window {
            case .latest:
                result = Array(all.suffix(limit))
                hasOlder = all.count > result.count
            case .before(let seq, _):
                let older = all.filter { ($0.seq ?? Int64.max) < seq }
                result = Array(older.suffix(limit))
                hasOlder = older.count > result.count
                hasNewer = all.contains { ($0.seq ?? -1) >= seq }
            case .after(let seq, _):
                let newer = all.filter { ($0.seq ?? Int64.max) > seq }
                result = Array(newer.prefix(limit))
                hasOlder = all.contains { ($0.seq ?? Int64.max) <= seq }
                hasNewer = newer.count > result.count
            case .around(let seq, _):
                let half = max(1, limit / 2)
                let idx = all.firstIndex { ($0.seq ?? -1) >= seq } ?? max(0, all.count - 1)
                let start = max(0, idx - half)
                let end = min(all.count, idx + half + (limit % 2))
                result = all.isEmpty ? [] : Array(all[start..<end])
                hasOlder = start > 0
                hasNewer = end < all.count
            }
            let page = MessagePage(
                conversationID: query.conversationID,
                items: result,
                hasOlder: hasOlder,
                hasNewer: hasNewer,
                revision: session.revision
            )
            return try encoder.encode(page)

        case "enqueue_text":
            guard let identity = session.identity else {
                throw IMError(.localLocked, message: "尚未完成本地解锁", requestID: request.requestID)
            }
            struct EnqueuePayload: Codable {
                let conversationID: String
                let text: String
                let intentID: String
            }
            let payload = try decoder.decode(EnqueuePayload.self, from: request.payload)
            if payload.intentID.isEmpty || payload.conversationID.isEmpty {
                throw IMError(.invalidParam, message: "会话 ID 或 intentID 不能为空", requestID: request.requestID)
            }
            let fingerprint = "text|\(payload.conversationID)|\(payload.text)"
            if let existingLocalID = session.intentToLocalID[payload.intentID] {
                if session.intentFingerprints[payload.intentID] != fingerprint {
                    throw IMError(
                        .idempotencyConflict,
                        message: "同一 intentID 不可复用不同载荷",
                        requestID: request.requestID
                    )
                }
                return try encoder.encode(existingLocalID)
            }
            let localID = "local-\(session.nextLocalSeq)"
            session.nextLocalSeq += 1
            let nowMillis = Int64(Date().timeIntervalSince1970 * 1000)
            let deliveryState: MessageDeliveryState = session.connectionState == .online ? .sent : .queued
            let existingMessages = session.messagesByConversation[payload.conversationID] ?? []
            let nextSeq: Int64? = deliveryState == .sent
                ? (existingMessages.compactMap(\.seq).max() ?? 0) + 1
                : nil
            let item = MessageItem(
                localID: localID,
                intentID: payload.intentID,
                conversationID: payload.conversationID,
                senderID: identity.userID,
                seq: nextSeq,
                serverMsgID: nextSeq.map { "srv-\(payload.conversationID)-\($0)" },
                clientMsgID: String(payload.intentID.prefix(16)),
                kind: .text,
                text: payload.text,
                createdAtMillis: nowMillis,
                deliveryState: deliveryState
            )
            session.messagesByConversation[payload.conversationID, default: []].append(item)
            session.intentToLocalID[payload.intentID] = localID
            session.intentFingerprints[payload.intentID] = fingerprint
            if let existingConv = session.conversations[payload.conversationID] {
                session.conversations[payload.conversationID] = ConversationSummary(
                    conversationID: existingConv.conversationID,
                    title: existingConv.title,
                    isGroup: existingConv.isGroup,
                    isPinned: existingConv.isPinned,
                    isMuted: existingConv.isMuted,
                    updatedAtMillis: nowMillis,
                    preview: payload.text,
                    unreadCount: existingConv.unreadCount,
                    readSeq: existingConv.readSeq,
                    peerReadSeq: existingConv.peerReadSeq,
                    peerDeliveredSeq: existingConv.peerDeliveredSeq,
                    serverMaxSeq: max(existingConv.serverMaxSeq, nextSeq ?? 0),
                    draft: nil,
                    hasFailedSend: existingConv.hasFailedSend,
                    isSyncing: existingConv.isSyncing
                )
            }
            session.revision += 1
            sessions[handle] = session
            persist(&session)
            emit(
                BridgeEventPayload(
                    kind: .messagesUpdated,
                    sessionEpoch: request.sessionEpoch,
                    revision: session.revision,
                    conversationID: payload.conversationID,
                    messages: [item]
                ),
                handler: session.eventHandler
            )
            return try encoder.encode(localID)

        case "enqueue_image":
            guard let identity = session.identity else {
                throw IMError(.localLocked, message: "尚未完成本地解锁", requestID: request.requestID)
            }
            struct EnqueueImagePayload: Codable {
                let conversationID: String
                let file: AccountFile
                let intentID: String
            }
            let payload = try decoder.decode(EnqueueImagePayload.self, from: request.payload)
            let fingerprint = "image|\(payload.conversationID)|\(payload.file.sha256)"
            if let existingLocalID = session.intentToLocalID[payload.intentID] {
                if session.intentFingerprints[payload.intentID] != fingerprint {
                    throw IMError(
                        .idempotencyConflict,
                        message: "同一 intentID 不可复用不同附件",
                        requestID: request.requestID
                    )
                }
                return try encoder.encode(existingLocalID)
            }
            let localID = "local-\(session.nextLocalSeq)"
            session.nextLocalSeq += 1
            let nowMillis = Int64(Date().timeIntervalSince1970 * 1000)
            let item = MessageItem(
                localID: localID,
                intentID: payload.intentID,
                conversationID: payload.conversationID,
                senderID: identity.userID,
                kind: .image,
                text: "",
                attachment: payload.file,
                createdAtMillis: nowMillis,
                deliveryState: .queued
            )
            session.messagesByConversation[payload.conversationID, default: []].append(item)
            session.intentToLocalID[payload.intentID] = localID
            session.intentFingerprints[payload.intentID] = fingerprint
            session.revision += 1
            sessions[handle] = session
            persist(&session)
            emit(
                BridgeEventPayload(
                    kind: .messagesUpdated,
                    sessionEpoch: request.sessionEpoch,
                    revision: session.revision,
                    conversationID: payload.conversationID,
                    messages: [item]
                ),
                handler: session.eventHandler
            )
            return try encoder.encode(localID)

        case "mark_read":
            struct MarkReadPayload: Codable {
                let conversationID: String
                let throughSeq: Int64
            }
            let payload = try decoder.decode(MarkReadPayload.self, from: request.payload)
            if let conv = session.conversations[payload.conversationID] {
                let newReadSeq = max(conv.readSeq, payload.throughSeq)
                let messages = session.messagesByConversation[payload.conversationID] ?? []
                let unreadAfter = messages.filter { msg in
                    guard let seq = msg.seq else { return false }
                    return seq > newReadSeq && msg.senderID != session.identity?.userID
                }.count
                session.conversations[payload.conversationID] = ConversationSummary(
                    conversationID: conv.conversationID,
                    title: conv.title,
                    isGroup: conv.isGroup,
                    isPinned: conv.isPinned,
                    isMuted: conv.isMuted,
                    updatedAtMillis: conv.updatedAtMillis,
                    preview: conv.preview,
                    unreadCount: unreadAfter,
                    readSeq: newReadSeq,
                    peerReadSeq: conv.peerReadSeq,
                    peerDeliveredSeq: conv.peerDeliveredSeq,
                    serverMaxSeq: conv.serverMaxSeq,
                    draft: conv.draft,
                    hasFailedSend: conv.hasFailedSend,
                    isSyncing: conv.isSyncing
                )
                session.revision += 1
                sessions[handle] = session
                persist(&session)
            }
            return Data()

        case "logout":
            session.connectionState = .loggedOut
            session.identity = nil
            session.conversations = [:]
            session.messagesByConversation = [:]
            session.revision += 1
            sessions[handle] = session
            emit(
                BridgeEventPayload(
                    kind: .connectionChanged,
                    sessionEpoch: request.sessionEpoch,
                    revision: session.revision,
                    state: .loggedOut
                ),
                handler: session.eventHandler
            )
            return Data()

        default:
            throw IMError(.invalidParam, message: "不支持的桥接操作: \(request.operation)", requestID: request.requestID)
        }
    }

    public func cancel(handle: Int64, requestID: String) async throws {
        guard sessions[handle] != nil else { return }
    }

    public func close(handle: Int64) async throws {
        guard var session = sessions[handle] else { return }
        session.closed = true
        persist(&session)
        sessions.removeValue(forKey: handle)
    }

    private func persist(_ session: inout Session) {
        guard let identity = session.identity else { return }
        persistedByAccount[identity.accountScopeKey] = (
            session.conversations,
            session.messagesByConversation,
            session.intentToLocalID,
            session.intentFingerprints
        )
    }

    private func emit(_ payload: BridgeEventPayload, handler: @escaping @Sendable (Data) -> Void) {
        guard let data = try? encoder.encode(payload) else { return }
        handler(data)
    }
}
