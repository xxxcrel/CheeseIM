import XCTest
@testable import CheeseIMSDK

final class ModelCodingTests: XCTestCase {
    func testErrorCatalogMappingAndUnknownCode() throws {
        XCTAssertEqual(IMError.fromRawCode(1003, message: "expired").action, .reauthenticate)
        XCTAssertEqual(IMError.fromRawCode(1006, message: "rate limited").action, .backoff)
        XCTAssertEqual(IMError.fromRawCode(1007, message: "conflict").action, .reject)
        XCTAssertEqual(IMError.fromRawCode(1701, message: "not auth").action, .reconnect)
        XCTAssertEqual(IMError.fromRawCode(1703, message: "draining").action, .reconnect)
        XCTAssertEqual(IMError.fromRawCode(1902, message: "unavailable").action, .backoff)

        let unknown = IMError.fromRawCode(99999, message: "future code", requestID: "req-1", retryAfter: 5, httpStatus: 503)
        XCTAssertEqual(unknown.code, 99999)
        XCTAssertEqual(unknown.action, .unknown)
        XCTAssertEqual(unknown.requestID, "req-1")
        XCTAssertEqual(unknown.retryAfter, 5)
        XCTAssertEqual(unknown.httpStatus, 503)

        let data = try JSONEncoder().encode(unknown)
        let decoded = try JSONDecoder().decode(IMError.self, from: data)
        XCTAssertEqual(decoded, unknown)
    }

    func testConversationCursorRoundTrip() {
        let cursor = ConversationCursor(pinned: true, updatedAtMillis: 1_735_000_000_123, conversationID: "s:a:b")
        let decoded = ConversationCursor.decode(cursor.encoded)
        XCTAssertEqual(decoded, cursor)
        XCTAssertNil(ConversationCursor.decode("invalid"))
    }

    func testMessageDisplayTextHidesRevokedContent() {
        let msg = MessageItem(
            localID: "loc-1",
            conversationID: "s:a:b",
            senderID: "a",
            seq: 10,
            kind: .text,
            text: "敏感原文",
            createdAtMillis: 1000,
            deliveryState: .sent,
            revoked: true
        )
        XCTAssertEqual(msg.displayText, "消息已撤回")
    }
}
