import Foundation
import Observation

/// 导航主栏位标识。
public enum DeskNavTab: String, CaseIterable, Identifiable, Sendable {
    case chats
    case contacts
    case settings

    public var id: String { rawValue }

    public var title: String {
        switch self {
        case .chats: return "消息"
        case .contacts: return "联系人"
        case .settings: return "设置"
        }
    }

    public var systemImage: String {
        switch self {
        case .chats: return "bubble.left.and.bubble.right"
        case .contacts: return "person.2"
        case .settings: return "gearshape"
        }
    }
}

/// 联系人侧边栏目录项。
public enum ContactsSection: String, CaseIterable, Identifiable, Sendable {
    case friends
    case requests
    case blacklist

    public var id: String { rawValue }

    public var title: String {
        switch self {
        case .friends: return "全部好友"
        case .requests: return "好友申请"
        case .blacklist: return "黑名单"
        }
    }

    public var systemImage: String {
        switch self {
        case .friends: return "person.2"
        case .requests: return "person.badge.clock"
        case .blacklist: return "hand.raised"
        }
    }
}

/// 主窗口内嵌设置页子目录。
public enum SettingsSection: String, CaseIterable, Identifiable, Sendable {
    case appearance
    case notifications
    case account
    case diagnostics

    public var id: String { rawValue }

    public var title: String {
        switch self {
        case .appearance: return "外观"
        case .notifications: return "消息与通知"
        case .account: return "账号与安全"
        case .diagnostics: return "存储与诊断"
        }
    }

    public var subtitle: String {
        switch self {
        case .appearance: return "主题、排版密度与字号"
        case .notifications: return "全局接收策略、通知与快捷键"
        case .account: return "昵称修改、设备踢线与退出"
        case .diagnostics: return "SQLite 占用与连接协议"
        }
    }

    public var systemImage: String {
        switch self {
        case .appearance: return "sparkles"
        case .notifications: return "bell.badge"
        case .account: return "person.badge.shield.checkmark"
        case .diagnostics: return "internaldrive"
        }
    }
}

/// 轻提示模型。
public struct DeskToast: Identifiable, Sendable, Equatable {
    public enum Kind: Sendable, Equatable { case info, warn, error }
    public let id = UUID()
    public let kind: Kind
    public let text: String
}

/// CheeseDesk 原生端单一状态源，负责桥接 CoreTransport RPC 与实时推送事件流。
@MainActor
@Observable
public final class DeskStore {
    public let transport: any CoreTransport

    public var isCoreReady = false
    public var bootError: String?

    public var defaults = AuthDefaults()
    public var connectionState = "logged_out"
    public var userId = ""
    public var navTab: DeskNavTab = .chats
    public var contactsSection: ContactsSection = .friends
    public var settingsSection: SettingsSection = .appearance

    public var conversations: [ConversationRecord] = []
    public var activeConversationId: String? = nil
    public var messagesByConv: [String: [MessageRecord]] = [:]
    public var loadingMessages = false
    public var loadingOlder = false
    public var hasMoreOlderByConv: [String: Bool] = [:]
    public var typingByConv: [String: TypingEvent] = [:]
    public var draftsByConv: [String: String] = [:]

    public var roster = RosterSnapshot()
    public var blacklist: [String] = []
    public var userReceiveOpt: Int = 0
    public var preferences = DeskPreferences()
    public var diagnostics: DiagnosticsInfo? = nil

    public var inspectorOpen = false
    public var searchSheetOpen = false
    public var createGroupSheetOpen = false
    public var toast: DeskToast? = nil
    public var forceLogoutNotice: String? = nil

    /// 由宿主注入的新消息原生通知派发回调。
    public var onIncomingNotification: ((IncomingNotificationEvent) -> Void)?
    /// 由宿主注入的未读角标同步回调。
    public var onUnreadTotalChanged: ((Int) -> Void)?

    private var eventLoopTask: Task<Void, Never>?
    private var toastClearTask: Task<Void, Never>?
    private var lastMarkedReadSeqByConv: [String: Int64] = [:]

    public init(transport: any CoreTransport = UDSCoreTransport()) {
        self.transport = transport
    }

    public var isLoggedIn: Bool {
        connectionState != "logged_out" && !userId.isEmpty
    }

    public var totalUnreadCount: Int {
        guard isLoggedIn else { return 0 }
        return conversations.reduce(0) { sum, conv in
            sum + (conv.isMuted ? 0 : max(0, conv.unreadCount))
        }
    }

    public var activeConversation: ConversationRecord? {
        guard let activeConversationId else { return nil }
        return conversations.first { $0.conversationId == activeConversationId }
    }

    public var activeMessages: [MessageRecord] {
        guard let activeConversationId else { return [] }
        return messagesByConv[activeConversationId] ?? []
    }

    public func connect(socketPath: String) async {
        do {
            try await transport.connect(socketPath: socketPath)
            isCoreReady = true
            bootError = nil
            startEventLoop()
            await hydrate()
        } catch {
            bootError = error.localizedDescription
            isCoreReady = false
        }
    }

    public func shutdown() async {
        eventLoopTask?.cancel()
        eventLoopTask = nil
        _ = try? await transport.call("system.shutdown") as EmptyResult
        await transport.disconnect()
    }

    public func showToast(_ text: String, kind: DeskToast.Kind = .info) {
        toast = DeskToast(kind: kind, text: text)
        toastClearTask?.cancel()
        toastClearTask = Task { [weak self] in
            try? await Task.sleep(for: .seconds(3.2))
            if !Task.isCancelled {
                self?.toast = nil
            }
        }
    }

    // MARK: - Bootstrap & Auth

    public func hydrate() async {
        do {
            defaults = try await transport.call("auth.getDefaults")
            preferences = try await transport.call("settings.getPreferences")
            let session: SessionSnapshot = try await transport.call("auth.getSession")
            connectionState = session.state
            userId = session.userId

            if isLoggedIn {
                await hydrateSignedInData()
            } else {
                onUnreadTotalChanged?(0)
            }
        } catch {
            showToast("初始化核心状态失败: \(error.localizedDescription)", kind: .error)
        }
    }

    private func hydrateSignedInData() async {
        do {
            let convs: [ConversationRecord] = (try? await transport.call("chat.listConversations")) ?? []
            conversations = sortConversations(convs)
            roster = (try? await transport.call("roster.get")) ?? RosterSnapshot()
            blacklist = (try? await transport.call("roster.listBlacklist")) ?? []
            userReceiveOpt = (try? await transport.call("settings.getUserReceiveOption")) ?? 0
            diagnostics = try? await transport.call("settings.getDiagnostics")
            syncBadge()

            if activeConversationId == nil, let first = conversations.first {
                await selectConversation(first.conversationId)
            }
        }
    }

    public func loginWithPhone(phone: String, password: String, apiBaseUrl: String, tcpAddr: String) async throws {
        struct Params: Encodable, Sendable {
            let phone: String
            let password: String
            let apiBaseUrl: String
            let tcpAddr: String
        }
        forceLogoutNotice = nil
        let session: SessionSnapshot = try await transport.call(
            "auth.loginWithPhone",
            params: Params(phone: phone, password: password, apiBaseUrl: apiBaseUrl, tcpAddr: tcpAddr)
        )
        connectionState = session.state
        userId = session.userId
        await hydrateSignedInData()
    }

    public func loginWithToken(imToken: String, apiBaseUrl: String, tcpAddr: String) async throws {
        struct Params: Encodable, Sendable {
            let imToken: String
            let apiBaseUrl: String
            let tcpAddr: String
        }
        forceLogoutNotice = nil
        let session: SessionSnapshot = try await transport.call(
            "auth.loginWithToken",
            params: Params(imToken: imToken, apiBaseUrl: apiBaseUrl, tcpAddr: tcpAddr)
        )
        connectionState = session.state
        userId = session.userId
        await hydrateSignedInData()
    }

    public func reconnect() async {
        do {
            let session: SessionSnapshot = try await transport.call("auth.reconnect")
            connectionState = session.state
            userId = session.userId
            await hydrateSignedInData()
            showToast("已重新连接并完成增量同步")
        } catch {
            showToast("重连失败: \(error.localizedDescription)", kind: .error)
        }
    }

    public func logout() async {
        _ = try? await transport.call("auth.logout") as EmptyResult
        connectionState = "logged_out"
        userId = ""
        conversations = []
        activeConversationId = nil
        messagesByConv = [:]
        typingByConv = [:]
        draftsByConv = [:]
        lastMarkedReadSeqByConv = [:]
        roster = RosterSnapshot()
        blacklist = []
        inspectorOpen = false
        onUnreadTotalChanged?(0)
    }

    // MARK: - Chat Operations

    public func selectConversation(_ conversationId: String) async {
        navTab = .chats
        activeConversationId = conversationId
        loadingMessages = true
        defer { loadingMessages = false }

        struct OpenParams: Encodable, Sendable {
            let conversationId: String
            let limit: Int
        }
        do {
            let msgs: [MessageRecord] = try await transport.call(
                "chat.openConversation",
                params: OpenParams(conversationId: conversationId, limit: 60)
            )
            messagesByConv[conversationId] = msgs
            hasMoreOlderByConv[conversationId] = msgs.count >= 60
            await markReadIfNeeded(conversationId)
            let refreshed: [ConversationRecord] = (try? await transport.call("chat.listConversations")) ?? conversations
            conversations = sortConversations(refreshed)
            syncBadge()
        } catch {
            showToast("加载会话失败: \(error.localizedDescription)", kind: .error)
        }
    }

    /// 当用户打开或聚焦会话且存在未上报的更高 seq 时，自动向服务端发送 CHAT_READ。
    public func markReadIfNeeded(_ conversationId: String) async {
        guard isLoggedIn, !conversationId.isEmpty else { return }
        let conv = conversations.first(where: { $0.conversationId == conversationId })
        let maxMsgSeq = messagesByConv[conversationId]?.map(\.seq).max() ?? 0
        let targetSeq = max(conv?.serverMaxSeq ?? 0, max(conv?.syncedMaxSeq ?? 0, maxMsgSeq))
        guard targetSeq > 0 else { return }

        let hasUnread = (conv?.unreadCount ?? 0) > 0
        if !hasUnread, targetSeq <= (lastMarkedReadSeqByConv[conversationId] ?? 0) {
            return
        }
        lastMarkedReadSeqByConv[conversationId] = targetSeq

        struct Params: Encodable, Sendable {
            let conversationId: String
            let readSeq: Int64
        }
        do {
            _ = try await transport.call("chat.markRead", params: Params(conversationId: conversationId, readSeq: targetSeq)) as EmptyResult
            if let idx = conversations.firstIndex(where: { $0.conversationId == conversationId }) {
                conversations[idx].unreadCount = 0
            }
            syncBadge()
        } catch {
            if lastMarkedReadSeqByConv[conversationId] == targetSeq {
                lastMarkedReadSeqByConv.removeValue(forKey: conversationId)
            }
        }
    }

    /// 优先用群组名录 / 好友名录解析展示标题，避免群会话回退为原始群 ID。
    public func displayTitle(for conversationId: String) -> String {
        if conversationId.hasPrefix("g:") {
            let gid = String(conversationId.dropFirst(2))
            if let group = roster.groups.first(where: { $0.groupId == gid }), !group.groupName.isEmpty {
                return group.groupName
            }
            if let conv = conversations.first(where: { $0.conversationId == conversationId }),
               !conv.title.isEmpty, conv.title != gid, conv.title != conversationId {
                return conv.title
            }
            return gid.isEmpty ? conversationId : gid
        }
        if let conv = conversations.first(where: { $0.conversationId == conversationId }), !conv.displayTitle.isEmpty {
            return conv.displayTitle
        }
        if conversationId.hasPrefix("s:") {
            let parts = conversationId.split(separator: ":").map(String.init)
            if parts.count == 3 {
                let peer = parts[1] == userId ? parts[2] : parts[1]
                if let friend = roster.friends.first(where: { $0.userId == peer }), !friend.displayName.isEmpty {
                    return friend.displayName
                }
                return peer
            }
        }
        return conversationId
    }

    public func loadOlderMessages(for conversationId: String) async {
        guard !loadingOlder else { return }
        guard let oldestSeq = messagesByConv[conversationId]?.first?.seq, oldestSeq > 1 else {
            hasMoreOlderByConv[conversationId] = false
            return
        }
        loadingOlder = true
        defer { loadingOlder = false }
        struct Params: Encodable, Sendable {
            let conversationId: String
            let beforeSeq: Int64
            let limit: Int
        }
        do {
            let older: [MessageRecord] = try await transport.call(
                "chat.loadOlderMessages",
                params: Params(conversationId: conversationId, beforeSeq: oldestSeq, limit: 40)
            )
            if older.isEmpty {
                hasMoreOlderByConv[conversationId] = false
                return
            }
            var existing = messagesByConv[conversationId] ?? []
            existing = mergeMessages(existing: existing, incoming: older)
            messagesByConv[conversationId] = existing
            hasMoreOlderByConv[conversationId] = older.count >= 40
        } catch {
            showToast("加载历史消息失败: \(error.localizedDescription)", kind: .error)
        }
    }

    public func sendText(conversationId: String, text: String) async {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return }
        draftsByConv[conversationId] = ""
        struct Params: Encodable, Sendable {
            let conversationId: String
            let text: String
        }
        do {
            let sent: MessageRecord = try await transport.call(
                "chat.sendText",
                params: Params(conversationId: conversationId, text: trimmed)
            )
            messagesByConv[conversationId] = mergeMessages(
                existing: messagesByConv[conversationId] ?? [],
                incoming: [sent]
            )
        } catch {
            draftsByConv[conversationId] = trimmed
            showToast("发送失败: \(error.localizedDescription)", kind: .error)
        }
    }

    public func sendTyping(conversationId: String, starting: Bool) {
        struct Params: Encodable, Sendable {
            let conversationId: String
            let starting: Bool
        }
        Task {
            _ = try? await transport.call("chat.sendTyping", params: Params(conversationId: conversationId, starting: starting)) as EmptyResult
        }
    }

    public func revokeMessage(conversationId: String, serverMsgId: String) async {
        guard !serverMsgId.isEmpty else { return }
        struct Params: Encodable, Sendable {
            let conversationId: String
            let serverMsgId: String
            let reason: String
        }
        do {
            _ = try await transport.call(
                "chat.revokeMessage",
                params: Params(conversationId: conversationId, serverMsgId: serverMsgId, reason: "")
            ) as EmptyResult
        } catch {
            showToast("撤回失败: \(error.localizedDescription)", kind: .error)
        }
    }

    public func setConversationPinned(_ conversationId: String, pinned: Bool) async {
        struct Params: Encodable, Sendable {
            let conversationId: String
            let pinned: Bool
        }
        do {
            _ = try await transport.call("chat.setConversationPinned", params: Params(conversationId: conversationId, pinned: pinned)) as EmptyResult
            if let idx = conversations.firstIndex(where: { $0.conversationId == conversationId }) {
                conversations[idx].pinned = pinned
                conversations = sortConversations(conversations)
            }
            showToast(pinned ? "已置顶会话" : "已取消置顶")
        } catch {
            showToast("置顶操作失败: \(error.localizedDescription)", kind: .error)
        }
    }

    public func setConversationReceiveOpt(_ conversationId: String, receiveOpt: Int) async {
        struct Params: Encodable, Sendable {
            let conversationId: String
            let receiveOpt: Int
        }
        do {
            _ = try await transport.call("chat.setConversationReceiveOpt", params: Params(conversationId: conversationId, receiveOpt: receiveOpt)) as EmptyResult
            if let idx = conversations.firstIndex(where: { $0.conversationId == conversationId }) {
                conversations[idx].receiveOpt = receiveOpt
                conversations[idx].notNotify = (receiveOpt == 2 || receiveOpt == 1)
            }
            syncBadge()
            let label = receiveOpt == 2 ? "已开启免打扰" : receiveOpt == 1 ? "已屏蔽会话" : "已恢复消息提醒"
            showToast(label)
        } catch {
            showToast("修改提醒策略失败: \(error.localizedDescription)", kind: .error)
        }
    }

    public func markConversationRead(_ conversationId: String) async {
        guard let conv = conversations.first(where: { $0.conversationId == conversationId }) else { return }
        let seq = max(conv.serverMaxSeq, conv.syncedMaxSeq)
        struct Params: Encodable, Sendable {
            let conversationId: String
            let readSeq: Int64
        }
        do {
            if seq > 0 {
                _ = try await transport.call("chat.markRead", params: Params(conversationId: conversationId, readSeq: seq)) as EmptyResult
            }
            if let idx = conversations.firstIndex(where: { $0.conversationId == conversationId }) {
                conversations[idx].unreadCount = 0
            }
            syncBadge()
        } catch {
            showToast("标记已读失败: \(error.localizedDescription)", kind: .error)
        }
    }

    public func deleteConversation(_ conversationId: String) async {
        struct Params: Encodable, Sendable { let conversationId: String }
        do {
            _ = try await transport.call("chat.deleteConversation", params: Params(conversationId: conversationId)) as EmptyResult
            conversations.removeAll { $0.conversationId == conversationId }
            messagesByConv.removeValue(forKey: conversationId)
            if activeConversationId == conversationId {
                activeConversationId = conversations.first?.conversationId
            }
            syncBadge()
            showToast("已移除会话")
        } catch {
            showToast("移除会话失败: \(error.localizedDescription)", kind: .error)
        }
    }

    // MARK: - Roster, Blacklist & Groups

    public func refreshRoster() async {
        do {
            roster = try await transport.call("roster.refresh")
            blacklist = (try? await transport.call("roster.listBlacklist")) ?? blacklist
        } catch {
            showToast("刷新联系人失败: \(error.localizedDescription)", kind: .error)
        }
    }

    public func addFriend(userId: String, message: String) async {
        struct Params: Encodable, Sendable {
            let friendUserId: String
            let message: String
        }
        do {
            _ = try await transport.call("roster.addFriend", params: Params(friendUserId: userId, message: message)) as EmptyResult
            showToast("好友申请已发送")
            await refreshRoster()
        } catch {
            showToast("添加好友失败: \(error.localizedDescription)", kind: .error)
        }
    }

    public func acceptFriendRequest(from userId: String) async {
        struct Params: Encodable, Sendable { let friendUserId: String }
        do {
            _ = try await transport.call("roster.acceptFriendRequest", params: Params(friendUserId: userId)) as EmptyResult
            showToast("已通过好友申请")
            await refreshRoster()
        } catch {
            showToast("通过好友失败: \(error.localizedDescription)", kind: .error)
        }
    }

    public func rejectFriendRequest(from userId: String) async {
        struct Params: Encodable, Sendable { let friendUserId: String }
        do {
            _ = try await transport.call("roster.rejectFriendRequest", params: Params(friendUserId: userId)) as EmptyResult
            showToast("已拒绝好友申请")
            await refreshRoster()
        } catch {
            showToast("操作失败: \(error.localizedDescription)", kind: .error)
        }
    }

    public func cancelFriendRequest(to userId: String) async {
        struct Params: Encodable, Sendable { let friendUserId: String }
        do {
            _ = try await transport.call("roster.cancelFriendRequest", params: Params(friendUserId: userId)) as EmptyResult
            showToast("已撤回好友申请")
            await refreshRoster()
        } catch {
            showToast("操作失败: \(error.localizedDescription)", kind: .error)
        }
    }

    public func blockUser(_ targetUserId: String) async {
        struct Params: Encodable, Sendable { let targetUserId: String }
        do {
            _ = try await transport.call("roster.blockUser", params: Params(targetUserId: targetUserId)) as EmptyResult
            blacklist = (try? await transport.call("roster.listBlacklist")) ?? (blacklist + [targetUserId])
            showToast("已加入黑名单")
        } catch {
            showToast("拉黑失败: \(error.localizedDescription)", kind: .error)
        }
    }

    public func unblockUser(_ targetUserId: String) async {
        struct Params: Encodable, Sendable { let targetUserId: String }
        do {
            _ = try await transport.call("roster.unblockUser", params: Params(targetUserId: targetUserId)) as EmptyResult
            blacklist = (try? await transport.call("roster.listBlacklist")) ?? blacklist.filter { $0 != targetUserId }
            showToast("已移出黑名单")
        } catch {
            showToast("移出黑名单失败: \(error.localizedDescription)", kind: .error)
        }
    }

    public func createGroup(name: String, memberUserIds: [String]) async {
        struct Params: Encodable, Sendable {
            let groupName: String
            let memberUserIds: [String]
        }
        do {
            let created: CreatedGroup = try await transport.call(
                "roster.createGroup",
                params: Params(groupName: name, memberUserIds: memberUserIds)
            )
            createGroupSheetOpen = false
            await refreshRoster()
            await selectConversation("g:\(created.groupId)")
            showToast("群聊「\(created.groupName)」已创建")
        } catch {
            showToast("创建群聊失败: \(error.localizedDescription)", kind: .error)
        }
    }

    public func addGroupMembers(groupId: String, userIds: [String]) async {
        struct Params: Encodable, Sendable {
            let groupId: String
            let userIds: [String]
        }
        do {
            _ = try await transport.call("roster.addGroupMembers", params: Params(groupId: groupId, userIds: userIds)) as EmptyResult
            showToast("已邀请 \(userIds.count) 名成员入群")
        } catch {
            showToast("邀请入群失败: \(error.localizedDescription)", kind: .error)
        }
    }

    public func removeGroupMembers(groupId: String, userIds: [String]) async {
        struct Params: Encodable, Sendable {
            let groupId: String
            let userIds: [String]
        }
        do {
            _ = try await transport.call("roster.removeGroupMembers", params: Params(groupId: groupId, userIds: userIds)) as EmptyResult
            showToast("已移除 \(userIds.count) 名群成员")
        } catch {
            showToast("移除成员失败: \(error.localizedDescription)", kind: .error)
        }
    }

    public func dismissGroup(_ groupId: String) async {
        struct Params: Encodable, Sendable { let groupId: String }
        do {
            _ = try await transport.call("roster.dismissGroup", params: Params(groupId: groupId)) as EmptyResult
            let convId = "g:\(groupId)"
            conversations.removeAll { $0.conversationId == convId }
            if activeConversationId == convId {
                activeConversationId = conversations.first?.conversationId
                inspectorOpen = false
            }
            await refreshRoster()
            showToast("群聊已解散")
        } catch {
            showToast("解散群聊失败: \(error.localizedDescription)", kind: .error)
        }
    }

    // MARK: - Search & Settings

    public func searchMessages(query: String, conversationId: String = "", limit: Int = 30) async -> [SearchHit] {
        let trimmed = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return [] }
        struct Params: Encodable, Sendable {
            let query: String
            let conversationId: String
            let limit: Int
        }
        return (try? await transport.call(
            "search.messages",
            params: Params(query: trimmed, conversationId: conversationId, limit: limit)
        )) ?? []
    }

    public func savePreferences(_ update: (inout DeskPreferences) -> Void) async {
        var next = preferences
        update(&next)
        preferences = next
        do {
            preferences = try await transport.call("settings.savePreferences", params: next)
        } catch {
            showToast("保存偏好失败: \(error.localizedDescription)", kind: .error)
        }
    }

    public func updateUserReceiveOption(_ opt: Int) async {
        struct Params: Encodable, Sendable { let receiveOpt: Int }
        do {
            _ = try await transport.call("settings.updateUserReceiveOption", params: Params(receiveOpt: opt)) as EmptyResult
            userReceiveOpt = opt
            showToast("全局接收策略已同步到服务端")
        } catch {
            showToast("更新全局策略失败: \(error.localizedDescription)", kind: .error)
        }
    }

    public func updateNickname(_ nickname: String) async {
        struct Params: Encodable, Sendable { let nickname: String }
        do {
            _ = try await transport.call("settings.updateNickname", params: Params(nickname: nickname)) as EmptyResult
            showToast("昵称已更新")
        } catch {
            showToast("更新昵称失败: \(error.localizedDescription)", kind: .error)
        }
    }

    public func kickoffAllDevices() async {
        do {
            _ = try await transport.call("settings.kickoffAllDevices") as EmptyResult
            showToast("已下发全端强制下线指令")
        } catch {
            showToast("全端下线失败: \(error.localizedDescription)", kind: .error)
        }
    }

    public func kickoffDevice(_ deviceId: String) async {
        struct Params: Encodable, Sendable { let deviceId: String }
        do {
            _ = try await transport.call("settings.kickoffDevice", params: Params(deviceId: deviceId)) as EmptyResult
            showToast("已踢出设备 \(deviceId)")
        } catch {
            showToast("踢出设备失败: \(error.localizedDescription)", kind: .error)
        }
    }

    public func refreshDiagnostics() async {
        diagnostics = try? await transport.call("settings.getDiagnostics")
    }

    public func directConversationId(peerUserId: String) -> String {
        userId <= peerUserId ? "s:\(userId):\(peerUserId)" : "s:\(peerUserId):\(userId)"
    }

    // MARK: - Event Stream Application

    private func startEventLoop() {
        eventLoopTask?.cancel()
        eventLoopTask = Task { [weak self] in
            guard let self else { return }
            for await event in transport.events {
                if Task.isCancelled { break }
                self.apply(event: event)
            }
        }
    }

    private func apply(event: CoreEvent) {
        switch event {
        case .sessionState(let snap):
            connectionState = snap.state
            if !snap.userId.isEmpty { userId = snap.userId }
            syncBadge()

        case .chatBatch(let batch):
            applyChatBatch(batch)

        case .typing(let ev):
            if !userId.isEmpty, ev.senderId == userId {
                return
            }
            if ev.cleared {
                typingByConv.removeValue(forKey: ev.conversationId)
            } else {
                typingByConv[ev.conversationId] = ev
            }

        case .rosterUpdated(let r):
            roster = r

        case .forceLogout(let ev):
            connectionState = "logged_out"
            userId = ""
            conversations = []
            activeConversationId = nil
            messagesByConv = [:]
            lastMarkedReadSeqByConv = [:]
            forceLogoutNotice = "当前会话已被强制下线（\(ev.reason)）"
            onUnreadTotalChanged?(0)

        case .appError(let err):
            showToast(err.message, kind: .error)

        case .incomingNotification(let notif):
            onIncomingNotification?(notif)
        }
    }

    private func applyChatBatch(_ batch: ChatBatchEvent) {
        if let upserts = batch.conversations {
            var map = Dictionary(uniqueKeysWithValues: conversations.map { ($0.conversationId, $0) })
            for conv in upserts {
                map[conv.conversationId] = conv
            }
            conversations = sortConversations(Array(map.values))
        }
        if let removed = batch.removedConversations, !removed.isEmpty {
            let rmSet = Set(removed)
            conversations.removeAll { rmSet.contains($0.conversationId) }
            for cid in removed {
                messagesByConv.removeValue(forKey: cid)
            }
            if let active = activeConversationId, rmSet.contains(active) {
                activeConversationId = conversations.first?.conversationId
            }
        }
        if let byConv = batch.messagesByConv {
            for (convId, incoming) in byConv {
                let existing = messagesByConv[convId] ?? []
                messagesByConv[convId] = mergeMessages(existing: existing, incoming: incoming)
            }
        }
        if let deliveries = batch.deliveryUpdates {
            for d in deliveries {
                if var list = messagesByConv[d.conversationId] {
                    for i in list.indices where list[i].selfFlag && list[i].seq > 0 && list[i].seq <= d.deliveredSeq && list[i].deliveryState != "read" {
                        list[i].deliveryState = "delivered"
                    }
                    messagesByConv[d.conversationId] = list
                }
            }
        }
        if let reads = batch.readUpdates {
            for r in reads {
                // 忽略自己多端同步回来的已读通知，仅对方已读才将自己发出的消息标为 read
                guard !r.readerId.isEmpty, r.readerId != userId else { continue }
                if var list = messagesByConv[r.conversationId] {
                    for i in list.indices where list[i].selfFlag && list[i].seq > 0 && list[i].seq <= r.readSeq {
                        list[i].deliveryState = "read"
                    }
                    messagesByConv[r.conversationId] = list
                }
            }
        }
        if let revokes = batch.revokeUpdates {
            for rv in revokes {
                if var list = messagesByConv[rv.conversationId] {
                    for i in list.indices where list[i].serverMsgId == rv.serverMsgId {
                        list[i].revoked = true
                        list[i].revokedBy = rv.operatorName.isEmpty ? rv.operatorUserId : rv.operatorName
                        list[i].revokedAt = rv.revokedAt
                    }
                    messagesByConv[rv.conversationId] = list
                }
            }
        }
        syncBadge()
    }

    private func syncBadge() {
        onUnreadTotalChanged?(totalUnreadCount)
    }

    private func sortConversations(_ items: [ConversationRecord]) -> [ConversationRecord] {
        items.sorted { a, b in
            if a.pinned != b.pinned { return a.pinned && !b.pinned }
            if a.lastMessageTime != b.lastMessageTime { return a.lastMessageTime > b.lastMessageTime }
            return a.conversationId < b.conversationId
        }
    }

    private func mergeMessages(existing: [MessageRecord], incoming: [MessageRecord]) -> [MessageRecord] {
        var result = existing
        for msg in incoming {
            if let idx = result.firstIndex(where: { m in
                (!msg.serverMsgId.isEmpty && m.serverMsgId == msg.serverMsgId) ||
                (!msg.clientMsgId.isEmpty && m.clientMsgId == msg.clientMsgId)
            }) {
                result[idx] = msg
            } else {
                result.append(msg)
            }
        }
        result.sort { a, b in
            if a.seq > 0 && b.seq > 0 && a.seq != b.seq { return a.seq < b.seq }
            if a.sendTime != b.sendTime { return a.sendTime < b.sendTime }
            return a.id < b.id
        }
        return result
    }
}
