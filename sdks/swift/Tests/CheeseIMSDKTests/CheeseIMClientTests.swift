import XCTest
@testable import CheeseIMSDK

final class CheeseIMClientTests: XCTestCase {
    private func makeIdentity(
        userID: String,
        env: String = "dev",
        deviceID: String = "ios-dev-01",
        offlineValid: Bool = true,
        isLoggedOut: Bool = false,
        epoch: Int64 = 1
    ) -> VerifiedIdentity {
        let deadline = offlineValid
            ? Date().addingTimeInterval(3600)
            : Date().addingTimeInterval(-60)
        return VerifiedIdentity(
            env: env,
            appID: "cheeseim",
            userID: userID,
            deviceID: deviceID,
            platformID: 1,
            offlineAuthorizedUntil: deadline,
            isLoggedOut: isLoggedOut,
            sessionEpoch: epoch
        )
    }

    /// R07：从账号 A 切到账号 B 后，旧代际/旧版本事件必须被丢弃，B 的会话与消息不含 A 的数据。
    func testAccountSwitchIsolatesOldEpochEvents_R07() async throws {
        let bridge = InMemoryMobileBridge()
        let idA = makeIdentity(userID: "user-a", epoch: 1)
        let idB = makeIdentity(userID: "user-b", epoch: 2)

        await bridge.seed(
            accountScopeKey: idA.accountScopeKey,
            conversations: [
                ConversationSummary(conversationID: "s:user-a:peer", title: "A的会话", updatedAtMillis: 100, preview: "secret-a")
            ]
        )
        await bridge.seed(
            accountScopeKey: idB.accountScopeKey,
            conversations: [
                ConversationSummary(conversationID: "s:user-b:peer", title: "B的会话", updatedAtMillis: 200, preview: "hello-b")
            ]
        )

        let client = CheeseIMClient(bridge: bridge)
        let stream = await client.events()
        let collector = Task<[IMEvent], Never> {
            var collected: [IMEvent] = []
            for await event in stream {
                collected.append(event)
            }
            return collected
        }

        try await client.openLocal(idA)
        let epochA = await client.currentEpoch()

        try await client.openLocal(idB)
        let epochB = await client.currentEpoch()
        XCTAssertGreaterThan(epochB, epochA)

        // 模拟 A 账号迟到回调与旧版本事件注入。
        let staleEvent = BridgeEventPayload(
            kind: .messagesUpdated,
            sessionEpoch: epochA,
            revision: 999,
            conversationID: "s:user-a:peer",
            messages: [
                MessageItem(
                    localID: "stale-a-1",
                    conversationID: "s:user-a:peer",
                    senderID: "user-a",
                    text: "secret-a",
                    createdAtMillis: 100,
                    deliveryState: .sent
                )
            ]
        )
        let staleData = try JSONEncoder().encode(staleEvent)
        await client.handleBridgeEvent(data: staleData, boundEpoch: epochA)

        // 合法 B 账号事件应正常通过。
        let validEvent = BridgeEventPayload(
            kind: .messagesUpdated,
            sessionEpoch: epochB,
            revision: 10,
            conversationID: "s:user-b:peer",
            messages: [
                MessageItem(
                    localID: "b-1",
                    conversationID: "s:user-b:peer",
                    senderID: "user-b",
                    text: "hello-b",
                    createdAtMillis: 201,
                    deliveryState: .sent
                )
            ]
        )
        let validData = try JSONEncoder().encode(validEvent)
        await client.handleBridgeEvent(data: validData, boundEpoch: epochB)

        // 旧版本号事件必须被丢弃。
        let olderRevEvent = BridgeEventPayload(
            kind: .messagesUpdated,
            sessionEpoch: epochB,
            revision: 9,
            conversationID: "s:user-b:peer",
            messages: []
        )
        await client.handleBridgeEvent(data: try JSONEncoder().encode(olderRevEvent), boundEpoch: epochB)

        let pageB = try await client.conversations(after: nil, limit: 20)
        XCTAssertEqual(pageB.items.map(\.conversationID), ["s:user-b:peer"])

        await client.close()
        let received = await collector.value
        XCTAssertFalse(received.contains { event in
            if case .messagesUpdated(let cid, _, _, _) = event {
                return cid == "s:user-a:peer"
            }
            return false
        })
        XCTAssertTrue(received.contains { event in
            if case .messagesUpdated(let cid, _, let epoch, let rev) = event {
                return cid == "s:user-b:peer" && epoch == epochB && rev == 10
            }
            return false
        })
        XCTAssertFalse(received.contains { event in
            if case .messagesUpdated(_, _, let epoch, let rev) = event {
                return epoch == epochB && rev == 9
            }
            return false
        })
    }

    /// R10：收到 FORCE_LOGOUT 后立即废止旧代际，后续旧凭证连接与旧事件均被拒绝/静音。
    func testForceLogoutSilencesOldEpoch_R10() async throws {
        let bridge = InMemoryMobileBridge()
        let identity = makeIdentity(userID: "user-1", epoch: 1)
        let client = CheeseIMClient(bridge: bridge)

        try await client.openLocal(identity)
        let oldEpoch = await client.currentEpoch()

        let forceLogout = BridgeEventPayload(
            kind: .forceLogout,
            sessionEpoch: oldEpoch,
            revision: 5,
            reason: "remote_revoke"
        )
        await client.handleBridgeEvent(data: try JSONEncoder().encode(forceLogout), boundEpoch: oldEpoch)

        let state = await client.currentState()
        XCTAssertEqual(state, .loggedOut)

        do {
            try await client.connect(token: "old-token")
            XCTFail("强退后旧代际不应允许重新连接")
        } catch let error as IMError {
            XCTAssertEqual(error.code, IMErrorCode.localLocked.rawValue)
            XCTAssertEqual(error.action, .reauthenticate)
        }

        do {
            try await client.resume()
            XCTFail("强退后旧代际不应允许 resume")
        } catch let error as IMError {
            XCTAssertEqual(error.code, IMErrorCode.localLocked.rawValue)
        }

        await client.close()
    }

    /// R12：同一 intentID 重复入队返回同一 localID；更换载荷时拒绝复用。
    func testEnqueueTextIdempotencyAndConflict_R12() async throws {
        let bridge = InMemoryMobileBridge()
        let identity = makeIdentity(userID: "user-1")
        let convID = "s:user-1:user-2"
        await bridge.seed(
            accountScopeKey: identity.accountScopeKey,
            conversations: [
                ConversationSummary(conversationID: convID, title: "对方", updatedAtMillis: 100)
            ]
        )

        let client = CheeseIMClient(bridge: bridge)
        try await client.openLocal(identity)

        let first = try await client.enqueueText("你好", in: convID, intentID: "intent-fixed-001")
        let duplicate = try await client.enqueueText("你好", in: convID, intentID: "intent-fixed-001")
        XCTAssertEqual(first, duplicate)

        do {
            _ = try await client.enqueueText("改了正文", in: convID, intentID: "intent-fixed-001")
            XCTFail("同一 intentID 更换正文必须拒绝")
        } catch let error as IMError {
            XCTAssertEqual(error.code, IMErrorCode.idempotencyConflict.rawValue)
            XCTAssertEqual(error.action, .reject)
        }

        let page = try await client.messages(in: convID, window: .latest(limit: 20))
        XCTAssertEqual(page.items.count, 1)
        XCTAssertEqual(page.items.first?.localID, first)
        XCTAssertEqual(page.items.first?.deliveryState, .queued)
        await client.close()
    }

    /// R13：离线仅有效身份可解锁并排队；过期/已退出保持锁定；联网返回错误账号时隔离旧库。
    func testOfflineUnlockAndAccountMismatchGuard_R13() async throws {
        let bridge = InMemoryMobileBridge()
        let expired = makeIdentity(userID: "user-1", offlineValid: false)
        let loggedOut = makeIdentity(userID: "user-1", offlineValid: true, isLoggedOut: true)
        let valid = makeIdentity(userID: "user-1", offlineValid: true)
        let convID = "s:user-1:peer"

        await bridge.seed(
            accountScopeKey: valid.accountScopeKey,
            conversations: [
                ConversationSummary(conversationID: convID, title: "缓存会话", updatedAtMillis: 500)
            ]
        )
        await bridge.registerToken("token-wrong-user", userID: "user-other")

        let client = CheeseIMClient(bridge: bridge)

        do {
            try await client.openLocal(expired)
            XCTFail("过期身份应拒绝离线解锁")
        } catch let error as IMError {
            XCTAssertEqual(error.code, IMErrorCode.localIdentityExpired.rawValue)
        }

        do {
            try await client.openLocal(loggedOut)
            XCTFail("已退出身份应拒绝离线解锁")
        } catch let error as IMError {
            XCTAssertEqual(error.code, IMErrorCode.localLocked.rawValue)
        }

        try await client.openLocal(valid)
        let state = await client.currentState()
        XCTAssertEqual(state, .localOnly)
        let localID = try await client.enqueueText("离线消息", in: convID, intentID: "offline-intent-1")
        XCTAssertFalse(localID.isEmpty)

        // 联网返回错误账号必须隔离并回到锁定态。
        do {
            try await client.connect(token: "token-wrong-user")
            XCTFail("错误账号必须被拦截")
        } catch let error as IMError {
            XCTAssertEqual(error.code, IMErrorCode.localIdentityMismatch.rawValue)
        }
        let lockedState = await client.currentState()
        XCTAssertEqual(lockedState, .locked)

        let active = await bridge.activeHandleCount()
        XCTAssertEqual(active, 0)
        await client.close()
    }

    /// R20：并发关闭幂等 + 100 次连续 open/close 无句柄泄漏。
    func testConcurrentCloseAndHundredLifecycleCycles_R20() async throws {
        let bridge = InMemoryMobileBridge()

        for index in 0..<100 {
            let client = CheeseIMClient(bridge: bridge)
            let identity = makeIdentity(userID: "cycle-user", epoch: Int64(index + 1))
            try await client.openLocal(identity)
            await withTaskGroup(of: Void.self) { group in
                for _ in 0..<4 {
                    group.addTask {
                        await client.close()
                    }
                }
            }
            let state = await client.currentState()
            XCTAssertEqual(state, .closed)
        }

        let remainingHandles = await bridge.activeHandleCount()
        XCTAssertEqual(remainingHandles, 0)
    }
}
