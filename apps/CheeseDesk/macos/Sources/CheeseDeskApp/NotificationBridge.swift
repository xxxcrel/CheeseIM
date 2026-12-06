import AppKit
import Foundation
import UserNotifications
import CheeseCoreClient

/// 原生 macOS 通知中心桥接（仅在 .app Bundle 运行时启用，支持前台聚焦静默与点击直达会话）。
@MainActor
public final class NotificationBridge: NSObject, @preconcurrency UNUserNotificationCenterDelegate {
    private weak var store: DeskStore?
    private let enabled: Bool

    public init(store: DeskStore) {
        self.store = store
        self.enabled = Bundle.main.bundleIdentifier != nil && Bundle.main.bundleURL.pathExtension == "app"
        super.init()
        if enabled {
            let center = UNUserNotificationCenter.current()
            center.delegate = self
            center.requestAuthorization(options: [.alert, .sound, .badge]) { _, _ in }
        }
    }

    public func deliver(_ event: IncomingNotificationEvent) {
        guard enabled, let store else { return }
        guard store.preferences.desktopNotifications else { return }
        // 主窗口已激活且正停留在目标会话时静默过滤
        if NSApp.isActive && store.activeConversationId == event.conversationId {
            return
        }

        let content = UNMutableNotificationContent()
        content.title = event.senderLabel.isEmpty ? (event.convTitle.isEmpty ? "新消息" : event.convTitle) : event.senderLabel
        if !event.convTitle.isEmpty && event.convTitle != content.title {
            content.subtitle = event.convTitle
        }
        content.body = event.body
        content.threadIdentifier = event.conversationId
        content.userInfo = ["conversationId": event.conversationId]
        if store.preferences.soundEnabled {
            content.sound = .default
        }

        let req = UNNotificationRequest(
            identifier: "im-\(UUID().uuidString)",
            content: content,
            trigger: nil
        )
        UNUserNotificationCenter.current().add(req)
    }

    public func userNotificationCenter(
        _ center: UNUserNotificationCenter,
        didReceive response: UNNotificationResponse,
        withCompletionHandler completionHandler: @escaping () -> Void
    ) {
        if let convId = response.notification.request.content.userInfo["conversationId"] as? String, !convId.isEmpty {
            NSApp.activate(ignoringOtherApps: true)
            if let store {
                Task { @MainActor in
                    await store.selectConversation(convId)
                }
            }
        }
        completionHandler()
    }
}
