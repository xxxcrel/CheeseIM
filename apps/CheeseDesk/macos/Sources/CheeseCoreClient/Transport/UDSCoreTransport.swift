import Foundation
import Darwin

/// 本地 IPC 协议错误。
public enum CoreIPCError: LocalizedError, Sendable {
    case notConnected
    case invalidSocketPath(String)
    case connectFailed(String)
    case remoteError(code: String, message: String)
    case decodeFailed(String)
    case connectionClosed

    public var errorDescription: String? {
        switch self {
        case .notConnected: return "未连接到本地 cheesecore 核心进程"
        case .invalidSocketPath(let p): return "无效套接字路径: \(p)"
        case .connectFailed(let msg): return "连接本地核心失败: \(msg)"
        case .remoteError(_, let msg): return msg
        case .decodeFailed(let msg): return "解析核心响应失败: \(msg)"
        case .connectionClosed: return "本地核心连接已断开"
        }
    }
}

/// Core 传输层抽象（桌面走 Unix Domain Socket，未来 iOS 可替换为进程内 XCFramework 桥接）。
public protocol CoreTransport: Sendable {
    func connect(socketPath: String) async throws
    func disconnect() async
    func call<Params: Encodable & Sendable, ResultType: Decodable & Sendable>(
        _ method: String,
        params: Params
    ) async throws -> ResultType
    func call<ResultType: Decodable & Sendable>(_ method: String) async throws -> ResultType
    var events: AsyncStream<CoreEvent> { get }
}

private struct EmptyParams: Encodable, Sendable {}

private struct WireRequest<P: Encodable>: Encodable {
    let id: UInt64
    let method: String
    let params: P
}

private struct WireRPCError: Decodable {
    let code: String
    let message: String
}

private struct WireProbe: Decodable {
    let id: UInt64?
    let event: String?
    let error: WireRPCError?
}

private struct WireResultBox<T: Decodable>: Decodable {
    let result: T?
}

private struct WireEventBox<T: Decodable>: Decodable {
    let data: T
}

/// 基于 POSIX Unix Domain Socket 的 NDJSON 双向 IPC 客户端。
public final class UDSCoreTransport: CoreTransport, @unchecked Sendable {
    private let lock = NSLock()
    private let writeQueue = DispatchQueue(label: "com.cheeseim.cheesedesk.ipc.write")
    private let readQueue = DispatchQueue(label: "com.cheeseim.cheesedesk.ipc.read")
    private var fd: Int32 = -1
    private var nextId: UInt64 = 1
    private var pending: [UInt64: CheckedContinuation<Data, Error>] = [:]

    private let eventStream: AsyncStream<CoreEvent>
    private let eventContinuation: AsyncStream<CoreEvent>.Continuation

    public var events: AsyncStream<CoreEvent> { eventStream }

    public init() {
        var cont: AsyncStream<CoreEvent>.Continuation!
        self.eventStream = AsyncStream<CoreEvent> { c in
            cont = c
        }
        self.eventContinuation = cont
    }

    public func connect(socketPath: String) async throws {
        var addr = sockaddr_un()
        addr.sun_family = sa_family_t(AF_UNIX)
        let maxLen = MemoryLayout.size(ofValue: addr.sun_path)
        let utf8 = Array(socketPath.utf8)
        guard utf8.count < maxLen else {
            throw CoreIPCError.invalidSocketPath(socketPath)
        }
        withUnsafeMutableBytes(of: &addr.sun_path) { rawBuf in
            rawBuf.initializeMemory(as: UInt8.self, repeating: 0)
            for (i, byte) in utf8.enumerated() {
                rawBuf[i] = byte
            }
        }

        let sock = Darwin.socket(AF_UNIX, SOCK_STREAM, 0)
        guard sock >= 0 else {
            throw CoreIPCError.connectFailed(String(cString: strerror(errno)))
        }

        let connectResult: Int32 = withUnsafePointer(to: &addr) { ptr in
            ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { sockPtr in
                Darwin.connect(sock, sockPtr, socklen_t(MemoryLayout<sockaddr_un>.size))
            }
        }
        guard connectResult == 0 else {
            let errText = String(cString: strerror(errno))
            Darwin.close(sock)
            throw CoreIPCError.connectFailed(errText)
        }

        let oldFd = lock.withLock { () -> Int32 in
            let prev = self.fd
            self.fd = sock
            return prev
        }
        if oldFd >= 0 {
            Darwin.close(oldFd)
        }

        startReadLoop(sock: sock)
    }

    public func disconnect() async {
        let (currentFd, waiters) = lock.withLock { () -> (Int32, [UInt64: CheckedContinuation<Data, Error>]) in
            let cur = fd
            fd = -1
            let w = pending
            pending.removeAll()
            return (cur, w)
        }

        if currentFd >= 0 {
            Darwin.shutdown(currentFd, SHUT_RDWR)
            Darwin.close(currentFd)
        }
        for (_, cont) in waiters {
            cont.resume(throwing: CoreIPCError.connectionClosed)
        }
    }

    public func call<ResultType: Decodable & Sendable>(_ method: String) async throws -> ResultType {
        try await call(method, params: EmptyParams())
    }

    public func call<Params: Encodable & Sendable, ResultType: Decodable & Sendable>(
        _ method: String,
        params: Params
    ) async throws -> ResultType {
        let (currentFd, reqId) = lock.withLock { () -> (Int32, UInt64) in
            let cur = fd
            let id = nextId
            nextId += 1
            return (cur, id)
        }

        guard currentFd >= 0 else {
            throw CoreIPCError.notConnected
        }

        var rawPayload = try JSONEncoder().encode(WireRequest(id: reqId, method: method, params: params))
        rawPayload.append(0x0A)
        let payload = rawPayload

        let rawLine: Data = try await withCheckedThrowingContinuation { continuation in
            let registered = lock.withLock { () -> Bool in
                if fd < 0 { return false }
                pending[reqId] = continuation
                return true
            }
            if !registered {
                continuation.resume(throwing: CoreIPCError.notConnected)
                return
            }

            writeQueue.async { [weak self] in
                guard let self else { return }
                let ok = self.writeAll(fd: currentFd, data: payload)
                if !ok {
                    self.failRequest(id: reqId, error: CoreIPCError.connectionClosed)
                }
            }
        }

        let decoder = JSONDecoder()
        let probe = try decoder.decode(WireProbe.self, from: rawLine)
        if let err = probe.error {
            throw CoreIPCError.remoteError(code: err.code, message: err.message)
        }
        do {
            let box = try decoder.decode(WireResultBox<ResultType>.self, from: rawLine)
            if let value = box.result {
                return value
            }
            // 允许空结果映射到 EmptyResult
            if let empty = EmptyResult() as? ResultType {
                return empty
            }
            throw CoreIPCError.decodeFailed("empty result for \(method)")
        } catch let e as CoreIPCError {
            throw e
        } catch {
            throw CoreIPCError.decodeFailed("\(method): \(error.localizedDescription)")
        }
    }

    private func writeAll(fd: Int32, data: Data) -> Bool {
        data.withUnsafeBytes { rawBuf in
            guard let base = rawBuf.baseAddress else { return true }
            var total = 0
            while total < rawBuf.count {
                let n = Darwin.write(fd, base.advanced(by: total), rawBuf.count - total)
                if n <= 0 {
                    if n < 0 && errno == EINTR { continue }
                    return false
                }
                total += n
            }
            return true
        }
    }

    private func startReadLoop(sock: Int32) {
        readQueue.async { [weak self] in
            guard let self else { return }
            var buffer = Data()
            var chunk = [UInt8](repeating: 0, count: 16 * 1024)
            while true {
                let n = Darwin.read(sock, &chunk, chunk.count)
                if n > 0 {
                    buffer.append(chunk, count: n)
                    while let newlineIndex = buffer.firstIndex(of: 0x0A) {
                        let line = buffer.subdata(in: buffer.startIndex..<newlineIndex)
                        buffer.removeSubrange(buffer.startIndex...newlineIndex)
                        if !line.isEmpty {
                            self.handleLine(line)
                        }
                    }
                } else if n < 0 && errno == EINTR {
                    continue
                } else {
                    break
                }
            }
            self.failAllPending(CoreIPCError.connectionClosed)
        }
    }

    private func handleLine(_ line: Data) {
        let decoder = JSONDecoder()
        guard let probe = try? decoder.decode(WireProbe.self, from: line) else {
            return
        }
        if let reqId = probe.id {
            lock.lock()
            let cont = pending.removeValue(forKey: reqId)
            lock.unlock()
            cont?.resume(returning: line)
            return
        }
        guard let eventName = probe.event else { return }
        switch eventName {
        case "session:state":
            if let box = try? decoder.decode(WireEventBox<SessionSnapshot>.self, from: line) {
                eventContinuation.yield(.sessionState(box.data))
            }
        case "chat:batch_update":
            if let box = try? decoder.decode(WireEventBox<ChatBatchEvent>.self, from: line) {
                eventContinuation.yield(.chatBatch(box.data))
            }
        case "chat:typing":
            if let box = try? decoder.decode(WireEventBox<TypingEvent>.self, from: line) {
                eventContinuation.yield(.typing(box.data))
            }
        case "roster:updated":
            if let box = try? decoder.decode(WireEventBox<RosterSnapshot>.self, from: line) {
                eventContinuation.yield(.rosterUpdated(box.data))
            }
        case "session:force_logout":
            if let box = try? decoder.decode(WireEventBox<ForceLogoutEvent>.self, from: line) {
                eventContinuation.yield(.forceLogout(box.data))
            }
        case "app:error":
            if let box = try? decoder.decode(WireEventBox<AppErrorEvent>.self, from: line) {
                eventContinuation.yield(.appError(box.data))
            }
        case "desk:incoming_notification":
            if let box = try? decoder.decode(WireEventBox<IncomingNotificationEvent>.self, from: line) {
                eventContinuation.yield(.incomingNotification(box.data))
            }
        default:
            break
        }
    }

    private func failRequest(id: UInt64, error: Error) {
        lock.lock()
        let cont = pending.removeValue(forKey: id)
        lock.unlock()
        cont?.resume(throwing: error)
    }

    private func failAllPending(_ error: Error) {
        lock.lock()
        let waiters = pending
        pending.removeAll()
        lock.unlock()
        for (_, cont) in waiters {
            cont.resume(throwing: error)
        }
    }
}

/// 无具体载荷的成功响应占位。
public struct EmptyResult: Codable, Sendable {
    public var ok: Bool?
    public init(ok: Bool? = true) { self.ok = ok }
}
