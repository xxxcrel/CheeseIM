import Foundation

#if canImport(CheeseIMCore)
import CheeseIMCore

private final class GomobileEventSinkBox: NSObject, BindingEventSinkProtocol, @unchecked Sendable {
    private let handler: @Sendable (Data) -> Void

    init(handler: @escaping @Sendable (Data) -> Void) {
        self.handler = handler
    }

    func onEvent(_ eventJSON: Data?) {
        guard let eventJSON else { return }
        handler(eventJSON)
    }
}

/// 接入 `CheeseIMCore.xcframework` 的默认生产桥接适配器。
public final class GomobileBridgeAdapter: MobileCoreBridge, @unchecked Sendable {
    private let encoder = JSONEncoder()

    public init() {}

    public func start(
        configJSON: Data,
        eventHandler: @escaping @Sendable (Data) -> Void
    ) async throws -> Int64 {
        let sink = GomobileEventSinkBox(handler: eventHandler)
        var handle: Int64 = 0
        try BindingStart(configJSON, sink, &handle)
        return handle
    }

    public func submit(handle: Int64, request: BridgeRequestEnvelope) async throws -> Data {
        let payload = try encoder.encode(request)
        var error: NSError?
        // 当 gomobile 导出的 Submit 为异步回执或同步返回 JSON 时在此统一解包。
        let ok = BindingSubmit(handle, payload, &error)
        if !ok {
            if let error {
                throw IMError.fromRawCode(error.code, message: error.localizedDescription, requestID: request.requestID)
            }
            throw IMError(.localBridgeBusy, message: "桥接队列已满或请求被拒绝", requestID: request.requestID)
        }
        return Data()
    }

    public func cancel(handle: Int64, requestID: String) async throws {
        try BindingCancel(handle, requestID)
    }

    public func close(handle: Int64) async throws {
        try BindingClose(handle)
    }
}
#else
/// 未链接 `CheeseIMCore.xcframework` 时的占位适配器；明确拒绝调用并保留错误语义。
public final class GomobileBridgeAdapter: MobileCoreBridge, Sendable {
    public init() {}

    public func start(
        configJSON: Data,
        eventHandler: @escaping @Sendable (Data) -> Void
    ) async throws -> Int64 {
        throw IMError(.localProtocolIncompatible, message: "当前构建未包含 CheeseIMCore.xcframework")
    }

    public func submit(handle: Int64, request: BridgeRequestEnvelope) async throws -> Data {
        throw IMError(.localProtocolIncompatible, message: "当前构建未包含 CheeseIMCore.xcframework", requestID: request.requestID)
    }

    public func cancel(handle: Int64, requestID: String) async throws {
        throw IMError(.localProtocolIncompatible, message: "当前构建未包含 CheeseIMCore.xcframework", requestID: requestID)
    }

    public func close(handle: Int64) async throws {
        // 幂等关闭空实现。
    }
}
#endif
