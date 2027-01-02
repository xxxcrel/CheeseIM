import Foundation

/// 多订阅者有界事件分发器；缓冲溢出时投递 `resyncRequired` 事件，不静默丢弃关键事件。
actor EventBroadcaster {
    private let bufferCapacity: Int
    private var subscribers: [UUID: AsyncStream<IMEvent>.Continuation] = [:]

    init(bufferCapacity: Int = 64) {
        self.bufferCapacity = max(1, bufferCapacity)
    }

    func subscribe() -> AsyncStream<IMEvent> {
        let id = UUID()
        let capacity = bufferCapacity
        return AsyncStream(bufferingPolicy: .bufferingOldest(capacity)) { continuation in
            subscribers[id] = continuation
            continuation.onTermination = { [weak self] _ in
                Task {
                    await self?.removeSubscriber(id)
                }
            }
        }
    }

    func publish(_ event: IMEvent) {
        var overflowIDs: [UUID] = []
        for (id, continuation) in subscribers {
            let result = continuation.yield(event)
            if case .dropped = result {
                if event.isCritical {
                    overflowIDs.append(id)
                } else {
                    overflowIDs.append(id)
                }
            }
        }
        guard !overflowIDs.isEmpty else { return }
        let resync = IMEvent.resyncRequired(
            conversationID: nil,
            reason: "event_buffer_overflow",
            sessionEpoch: event.sessionEpoch,
            revision: event.revision
        )
        for id in overflowIDs {
            subscribers[id]?.yield(resync)
        }
    }

    func finishAll() {
        let all = subscribers.values
        subscribers.removeAll()
        for continuation in all {
            continuation.finish()
        }
    }

    private func removeSubscriber(_ id: UUID) {
        subscribers.removeValue(forKey: id)
    }
}
