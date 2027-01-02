import Foundation

/// 线程安全会话隔离客户端。
/// 负责维护单调 `sessionEpoch` 与 `revision`，过滤旧代际/旧版本事件（R07、R10），
/// 支持离线解锁（R13）、`intentID` 幂等入队（R12）与幂等 `close()`（R20）。
public actor CheeseIMClient: IMClient {
    private let bridge: any MobileCoreBridge
    private let broadcaster: EventBroadcaster
    private let encoder = JSONEncoder()
    private let decoder = JSONDecoder()

    private var handle: Int64?
    private var currentIdentity: VerifiedIdentity?
    private var sessionEpoch: Int64 = 0
    private var lastRevision: Int64 = 0
    private var connectionState: ConnectionState = .locked
    private var isClosed: Bool = false
    private var isForceLoggedOut: Bool = false
    private var pendingWaiters: [String: CheckedContinuation<Void, Never>] = [:]
    private var localIntentCache: [String: (fingerprint: String, localID: String)] = [:]

    public init(
        bridge: any MobileCoreBridge = GomobileBridgeAdapter(),
        eventBufferCapacity: Int = 64
    ) {
        self.bridge = bridge
        self.broadcaster = EventBroadcaster(bufferCapacity: eventBufferCapacity)
    }

    /// 当前会话代际号。
    public func currentEpoch() -> Int64 {
        sessionEpoch
    }

    /// 当前已接收的最新版本号。
    public func currentRevision() -> Int64 {
        lastRevision
    }

    /// 当前连接状态。
    public func currentState() -> ConnectionState {
        connectionState
    }

    public func openLocal(_ identity: VerifiedIdentity) async throws {
        try ensureNotClosed()
        guard !identity.isLoggedOut else {
            throw IMError(.localLocked, message: "账号已退出，需重新认证")
        }
        guard identity.isOfflineValid() else {
            throw IMError(.localIdentityExpired, message: "离线授权已过期或无效")
        }

        // 切号或重新打开时推进代际并释放旧句柄（R07）。
        if let oldHandle = handle {
            try? await bridge.close(handle: oldHandle)
            handle = nil
        }

        let newEpoch = max(sessionEpoch + 1, identity.sessionEpoch)
        sessionEpoch = newEpoch
        lastRevision = 0
        isForceLoggedOut = false
        localIntentCache.removeAll()

        let configData = try encoder.encode(identity)
        let bridgeHandle = try await bridge.start(configJSON: configData) { [weak self] data in
            Task {
                await self?.handleBridgeEvent(data: data, boundEpoch: newEpoch)
            }
        }
        handle = bridgeHandle
        currentIdentity = identity

        let request = BridgeRequestEnvelope(
            sessionEpoch: newEpoch,
            requestID: Self.makeRequestID(),
            operation: "open_local",
            payload: configData
        )
        do {
            _ = try await bridge.submit(handle: bridgeHandle, request: request)
            connectionState = .localOnly
        } catch {
            try? await bridge.close(handle: bridgeHandle)
            handle = nil
            currentIdentity = nil
            connectionState = .locked
            throw error
        }
    }

    public func connect(token: String) async throws {
        try ensureNotClosed()
        guard !isForceLoggedOut else {
            throw IMError(.localLocked, message: "当前代际已被强制退出，请重新认证")
        }
        let activeHandle = try requireHandle()
        struct ConnectPayload: Codable { let token: String }
        let payload = try encoder.encode(ConnectPayload(token: token))
        let request = BridgeRequestEnvelope(
            sessionEpoch: sessionEpoch,
            requestID: Self.makeRequestID(),
            operation: "connect",
            payload: payload
        )
        do {
            _ = try await bridge.submit(handle: activeHandle, request: request)
            connectionState = .online
        } catch let error as IMError where error.code == IMErrorCode.localIdentityMismatch.rawValue {
            // 服务端身份与本地库归属不匹配时立即隔离并关闭旧句柄（R13）。
            try? await bridge.close(handle: activeHandle)
            handle = nil
            currentIdentity = nil
            connectionState = .locked
            localIntentCache.removeAll()
            sessionEpoch += 1
            throw error
        }
    }

    public func resume() async throws {
        try ensureNotClosed()
        guard !isForceLoggedOut else {
            throw IMError(.localLocked, message: "当前代际已被强制退出，请重新认证")
        }
        let activeHandle = try requireHandle()
        let request = BridgeRequestEnvelope(
            sessionEpoch: sessionEpoch,
            requestID: Self.makeRequestID(),
            operation: "resume"
        )
        _ = try await bridge.submit(handle: activeHandle, request: request)
    }

    public func conversations(after: String? = nil, limit: Int = 50) async throws -> ConversationPage {
        try ensureNotClosed()
        let activeHandle = try requireHandle()
        struct Query: Codable {
            let after: String?
            let limit: Int
        }
        let payload = try encoder.encode(Query(after: after, limit: limit))
        let request = BridgeRequestEnvelope(
            sessionEpoch: sessionEpoch,
            requestID: Self.makeRequestID(),
            operation: "conversations",
            payload: payload
        )
        let data = try await bridge.submit(handle: activeHandle, request: request)
        return try decoder.decode(ConversationPage.self, from: data)
    }

    public func messages(in id: String, window: MessageWindow) async throws -> MessagePage {
        try ensureNotClosed()
        let activeHandle = try requireHandle()
        struct Query: Codable {
            let conversationID: String
            let window: MessageWindow
        }
        let payload = try encoder.encode(Query(conversationID: id, window: window))
        let request = BridgeRequestEnvelope(
            sessionEpoch: sessionEpoch,
            requestID: Self.makeRequestID(),
            operation: "messages",
            payload: payload
        )
        let data = try await bridge.submit(handle: activeHandle, request: request)
        return try decoder.decode(MessagePage.self, from: data)
    }

    public func enqueueText(_ text: String, in id: String, intentID: String) async throws -> String {
        try ensureNotClosed()
        let activeHandle = try requireHandle()
        let fingerprint = "text|\(id)|\(text)"
        if let cached = localIntentCache[intentID] {
            if cached.fingerprint != fingerprint {
                throw IMError(.idempotencyConflict, message: "同一 intentID 不可复用不同载荷")
            }
            return cached.localID
        }
        struct EnqueuePayload: Codable {
            let conversationID: String
            let text: String
            let intentID: String
        }
        let payload = try encoder.encode(
            EnqueuePayload(conversationID: id, text: text, intentID: intentID)
        )
        let request = BridgeRequestEnvelope(
            sessionEpoch: sessionEpoch,
            requestID: Self.makeRequestID(),
            operation: "enqueue_text",
            payload: payload
        )
        let data = try await bridge.submit(handle: activeHandle, request: request)
        let localID = try decoder.decode(String.self, from: data)
        localIntentCache[intentID] = (fingerprint: fingerprint, localID: localID)
        return localID
    }

    public func enqueueImage(_ file: AccountFile, in id: String, intentID: String) async throws -> String {
        try ensureNotClosed()
        let activeHandle = try requireHandle()
        let fingerprint = "image|\(id)|\(file.sha256)"
        if let cached = localIntentCache[intentID] {
            if cached.fingerprint != fingerprint {
                throw IMError(.idempotencyConflict, message: "同一 intentID 不可复用不同附件")
            }
            return cached.localID
        }
        struct EnqueueImagePayload: Codable {
            let conversationID: String
            let file: AccountFile
            let intentID: String
        }
        let payload = try encoder.encode(
            EnqueueImagePayload(conversationID: id, file: file, intentID: intentID)
        )
        let request = BridgeRequestEnvelope(
            sessionEpoch: sessionEpoch,
            requestID: Self.makeRequestID(),
            operation: "enqueue_image",
            payload: payload
        )
        let data = try await bridge.submit(handle: activeHandle, request: request)
        let localID = try decoder.decode(String.self, from: data)
        localIntentCache[intentID] = (fingerprint: fingerprint, localID: localID)
        return localID
    }

    public func markRead(in id: String, through seq: Int64) async throws {
        try ensureNotClosed()
        let activeHandle = try requireHandle()
        struct MarkReadPayload: Codable {
            let conversationID: String
            let throughSeq: Int64
        }
        let payload = try encoder.encode(MarkReadPayload(conversationID: id, throughSeq: seq))
        let request = BridgeRequestEnvelope(
            sessionEpoch: sessionEpoch,
            requestID: Self.makeRequestID(),
            operation: "mark_read",
            payload: payload
        )
        _ = try await bridge.submit(handle: activeHandle, request: request)
    }

    public func events() async -> AsyncStream<IMEvent> {
        await broadcaster.subscribe()
    }

    public func logout() async throws {
        if isClosed { return }
        let activeHandle = handle
        let closingEpoch = sessionEpoch
        sessionEpoch += 1
        lastRevision = 0
        currentIdentity = nil
        connectionState = .loggedOut
        isForceLoggedOut = true
        localIntentCache.removeAll()
        if let activeHandle {
            let request = BridgeRequestEnvelope(
                sessionEpoch: closingEpoch,
                requestID: Self.makeRequestID(),
                operation: "logout"
            )
            _ = try? await bridge.submit(handle: activeHandle, request: request)
            try? await bridge.close(handle: activeHandle)
            handle = nil
        }
    }

    public func close() async {
        guard !isClosed else { return }
        isClosed = true
        sessionEpoch += 1
        connectionState = .closed
        let waiters = pendingWaiters.values
        pendingWaiters.removeAll()
        for waiter in waiters {
            waiter.resume()
        }
        if let activeHandle = handle {
            handle = nil
            try? await bridge.close(handle: activeHandle)
        }
        currentIdentity = nil
        localIntentCache.removeAll()
        await broadcaster.finishAll()
    }

    /// 供测试或上层桥接注入事件，严格执行代际与单调版本过滤。
    func handleBridgeEvent(data: Data, boundEpoch: Int64) async {
        guard !isClosed else { return }
        guard let payload = try? decoder.decode(BridgeEventPayload.self, from: data),
              let event = payload.toIMEvent() else {
            return
        }
        // 丢弃旧代际事件（R07、R10）。
        guard boundEpoch == sessionEpoch, payload.sessionEpoch == sessionEpoch else {
            return
        }
        // 关键事件（强退/认证错误）不可被版本号过滤丢弃。
        if !event.isCritical {
            guard payload.revision > lastRevision else { return }
        }
        if payload.revision > lastRevision {
            lastRevision = payload.revision
        }
        switch event {
        case .connectionChanged(let state, _, _):
            connectionState = state
        case .forceLogout:
            isForceLoggedOut = true
            connectionState = .loggedOut
            sessionEpoch += 1
            lastRevision = 0
            localIntentCache.removeAll()
            if let activeHandle = handle {
                handle = nil
                try? await bridge.close(handle: activeHandle)
            }
            currentIdentity = nil
        default:
            break
        }
        await broadcaster.publish(event)
    }

    private func ensureNotClosed() throws {
        if isClosed {
            throw IMError(.localClientClosed, message: "客户端已关闭")
        }
    }

    private func requireHandle() throws -> Int64 {
        guard let handle else {
            throw IMError(.localLocked, message: "请先完成本地解锁")
        }
        return handle
    }

    private static func makeRequestID() -> String {
        let raw = UUID().uuidString.replacingOccurrences(of: "-", with: "")
        return String(raw.prefix(16)).lowercased()
    }
}
