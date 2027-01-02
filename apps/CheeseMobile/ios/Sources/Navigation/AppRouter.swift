import CheeseIMSDK
import Foundation
import Observation
import SwiftUI

/// 一级导航标签（对齐 §4.1：消息 / 联系人 / 我的）。
public enum MainTab: Hashable, Sendable {
    case messages
    case contacts
    case profile
}

/// 会话页导航目的地。
public enum ConversationRoute: Hashable, Sendable {
    case chat(conversationID: String, title: String, anchorSeq: Int64? = nil)
}

/// 通知跳转解析结果；不包含正文，仅携带归属绑定与定位参数。
public struct NotificationTarget: Sendable, Equatable {
    public let accountScopeKey: String
    public let conversationID: String
    public let conversationTitle: String
    public let seq: Int64?

    public init(
        accountScopeKey: String,
        conversationID: String,
        conversationTitle: String,
        seq: Int64? = nil
    ) {
        self.accountScopeKey = accountScopeKey
        self.conversationID = conversationID
        self.conversationTitle = conversationTitle
        self.seq = seq
    }
}

/// 应用全局路由与会话状态持有者。
/// 每个一级标签维护独立 `NavigationPath`，点击通知前先校验账号归属绑定。
@MainActor
@Observable
public final class AppRouter {
    public var selectedTab: MainTab = .messages
    public var messagesPath = NavigationPath()
    public var contactsPath = NavigationPath()
    public var profilePath = NavigationPath()

    public var isAuthenticated: Bool = false
    public var currentIdentity: VerifiedIdentity?
    public var connectionState: ConnectionState = .locked
    public var conversations: [ConversationSummary] = []
    public var activeErrorMessage: String?

    public let client: any IMClient
    public let credentialStore: KeychainCredentialStore
    private var eventTask: Task<Void, Never>?

    public init(
        client: any IMClient,
        credentialStore: KeychainCredentialStore = KeychainCredentialStore()
    ) {
        self.client = client
        self.credentialStore = credentialStore
    }

    /// 启动时尝试使用 Keychain 中仍有效的身份离线解锁本地首屏（R13）。
    public func bootstrap() async {
        guard let saved = credentialStore.loadActive(),
              saved.identity.isOfflineValid() else {
            isAuthenticated = false
            connectionState = .locked
            return
        }
        do {
            try await client.openLocal(saved.identity)
            currentIdentity = saved.identity
            isAuthenticated = true
            connectionState = .localOnly
            startEventSubscription()
            await reloadConversations()
            try? await client.connect(token: saved.token)
        } catch {
            isAuthenticated = false
            currentIdentity = nil
            connectionState = .locked
            activeErrorMessage = error.localizedDescription
        }
    }

    /// 业务登录后保存凭证、解锁本地库并建立在线连接。
    public func signIn(identity: VerifiedIdentity, token: String) async {
        activeErrorMessage = nil
        do {
            try credentialStore.save(.init(identity: identity, token: token))
            try await client.openLocal(identity)
            currentIdentity = identity
            isAuthenticated = true
            connectionState = .localOnly
            startEventSubscription()
            await reloadConversations()
            try await client.connect(token: token)
            connectionState = .online
        } catch {
            activeErrorMessage = error.localizedDescription
        }
    }

    /// 刷新会话列表首屏。
    public func reloadConversations() async {
        do {
            let page = try await client.conversations(after: nil, limit: 50)
            conversations = page.items
        } catch {
            activeErrorMessage = error.localizedDescription
        }
    }

    /// 统一通知点击路由：仅当通知归属匹配当前已验证账号时执行跳转，不自动换号（R15）。
    public func handleNotification(_ target: NotificationTarget) {
        guard isAuthenticated,
              let identity = currentIdentity,
              identity.accountScopeKey == target.accountScopeKey else {
            return
        }
        selectedTab = .messages
        messagesPath = NavigationPath()
        messagesPath.append(
            ConversationRoute.chat(
                conversationID: target.conversationID,
                title: target.conversationTitle,
                anchorSeq: target.seq
            )
        )
    }

    /// 主动退出并清理本地登录态与路由栈。
    public func signOut() async {
        eventTask?.cancel()
        eventTask = nil
        if let identity = currentIdentity {
            credentialStore.revoke(accountScopeKey: identity.accountScopeKey)
        }
        try? await client.logout()
        isAuthenticated = false
        currentIdentity = nil
        conversations = []
        connectionState = .loggedOut
        messagesPath = NavigationPath()
        contactsPath = NavigationPath()
        profilePath = NavigationPath()
    }

    private func startEventSubscription() {
        eventTask?.cancel()
        eventTask = Task { [weak self] in
            guard let self else { return }
            let stream = await self.client.events()
            for await event in stream {
                if Task.isCancelled { break }
                await self.apply(event)
            }
        }
    }

    private func apply(_ event: IMEvent) async {
        switch event {
        case .connectionChanged(let state, _, _):
            connectionState = state
        case .conversationsUpdated(let items, _, _):
            conversations = items
        case .messagesUpdated:
            await reloadConversations()
        case .forceLogout(let reason, _, _):
            if let identity = currentIdentity {
                credentialStore.revoke(accountScopeKey: identity.accountScopeKey)
            }
            isAuthenticated = false
            currentIdentity = nil
            conversations = []
            connectionState = .loggedOut
            activeErrorMessage = reason
            messagesPath = NavigationPath()
            contactsPath = NavigationPath()
            profilePath = NavigationPath()
        case .authError(let error, _, _):
            activeErrorMessage = error.message
        case .resyncRequired:
            await reloadConversations()
        }
    }
}
