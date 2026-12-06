import SwiftUI
import CheeseCoreClient

/// 联系人、好友申请与黑名单管理页。
public struct ContactsDetailView: View {
    @Bindable var store: DeskStore
    public let searchText: String

    @State private var friendId = ""
    @State private var friendMsg = ""
    @State private var blockInput = ""

    public init(store: DeskStore, searchText: String = "") {
        self.store = store
        self.searchText = searchText
    }

    private var normalizedQuery: String {
        searchText.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
    }

    private var filteredFriends: [FriendRecord] {
        let q = normalizedQuery
        guard !q.isEmpty else { return store.roster.friends }
        return store.roster.friends.filter {
            $0.displayName.lowercased().contains(q) || $0.userId.lowercased().contains(q)
        }
    }

    private var filteredIncoming: [FriendRequestRecord] {
        let q = normalizedQuery
        guard !q.isEmpty else { return store.roster.incomingRequests }
        return store.roster.incomingRequests.filter {
            $0.fromUserId.lowercased().contains(q) || $0.requestMessage.lowercased().contains(q)
        }
    }

    private var filteredOutgoing: [FriendRequestRecord] {
        let q = normalizedQuery
        guard !q.isEmpty else { return store.roster.outgoingRequests }
        return store.roster.outgoingRequests.filter {
            $0.toUserId.lowercased().contains(q) || $0.requestMessage.lowercased().contains(q)
        }
    }

    private var filteredBlacklist: [String] {
        let q = normalizedQuery
        guard !q.isEmpty else { return store.blacklist }
        return store.blacklist.filter { $0.lowercased().contains(q) }
    }

    public var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 18) {
                HStack {
                    VStack(alignment: .leading, spacing: 3) {
                        Text("联系人与社交关系")
                            .font(.title3.weight(.semibold))
                        Text("支持双向好友管理、申请审批与黑名单")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                    Spacer()
                    Button {
                        Task { await store.refreshRoster() }
                    } label: {
                        Label("刷新", systemImage: "arrow.clockwise")
                    }
                    .adaptiveGlassButton()
                }

                if store.contactsSection != .blacklist {
                    // 添加好友栏
                    HStack(spacing: 10) {
                        Image(systemName: "person.badge.plus")
                            .foregroundStyle(Color.cheeseAccent)
                        TextField("对方手机号 / User ID", text: $friendId)
                            .textFieldStyle(.roundedBorder)
                            .font(.system(.body, design: .monospaced))
                        TextField("验证附言（可选）", text: $friendMsg)
                            .textFieldStyle(.roundedBorder)
                        Button("发送申请") {
                            let target = friendId.trimmingCharacters(in: .whitespaces)
                            let msg = friendMsg.trimmingCharacters(in: .whitespaces)
                            guard !target.isEmpty else { return }
                            friendId = ""
                            friendMsg = ""
                            Task { await store.addFriend(userId: target, message: msg) }
                        }
                        .adaptiveGlassProminentButton()
                        .tint(Color.cheeseAccent)
                        .disabled(friendId.trimmingCharacters(in: .whitespaces).isEmpty)
                    }
                    .padding(14)
                    .adaptiveGlass(in: RoundedRectangle(cornerRadius: 16, style: .continuous))
                }

                switch store.contactsSection {
                case .friends:
                    if filteredFriends.isEmpty {
                        ContentUnavailableView(
                            normalizedQuery.isEmpty ? "暂无好友" : "未找到匹配好友",
                            systemImage: "person.2",
                            description: Text(normalizedQuery.isEmpty ? "在上方输入手机号或 User ID 发送申请" : "换个关键词试试")
                        )
                        .padding(.top, 30)
                    } else {
                        LazyVGrid(columns: [GridItem(.adaptive(minimum: 250), spacing: 12)], spacing: 12) {
                            ForEach(filteredFriends) { friend in
                                let blocked = store.blacklist.contains(friend.userId)
                                HStack(spacing: 10) {
                                    DeskAvatarView(seed: friend.userId, label: friend.displayName.isEmpty ? friend.userId : friend.displayName, size: 40)
                                    VStack(alignment: .leading, spacing: 2) {
                                        Text(friend.displayName.isEmpty ? friend.userId : friend.displayName)
                                            .font(.subheadline.weight(.semibold))
                                            .lineLimit(1)
                                        Text(friend.userId)
                                            .font(.system(.caption2, design: .monospaced))
                                            .foregroundStyle(.secondary)
                                    }
                                    Spacer()
                                    Button("发消息") {
                                        Task { await store.selectConversation(store.directConversationId(peerUserId: friend.userId)) }
                                    }
                                    .adaptiveGlassProminentButton()
                                    .tint(Color.cheeseAccent)
                                    .controlSize(.small)

                                    Button {
                                        Task {
                                            if blocked {
                                                await store.unblockUser(friend.userId)
                                            } else {
                                                await store.blockUser(friend.userId)
                                            }
                                        }
                                    } label: {
                                        Image(systemName: blocked ? "checkmark.shield" : "hand.raised")
                                    }
                                    .buttonStyle(.bordered)
                                    .controlSize(.small)
                                    .help(blocked ? "移出黑名单" : "加入黑名单")
                                }
                                .padding(12)
                                .adaptiveGlass(in: RoundedRectangle(cornerRadius: 16, style: .continuous))
                            }
                        }
                    }

                case .requests:
                    VStack(alignment: .leading, spacing: 14) {
                        Text("收到的申请 (\(filteredIncoming.count))")
                            .font(.caption.weight(.semibold))
                            .foregroundStyle(.secondary)
                        if filteredIncoming.isEmpty {
                            Text(normalizedQuery.isEmpty ? "暂无收到的好友申请" : "未找到匹配的收到申请")
                                .font(.caption)
                                .foregroundStyle(.tertiary)
                        } else {
                            ForEach(filteredIncoming) { req in
                                HStack {
                                    DeskAvatarView(seed: req.fromUserId, label: req.fromUserId, size: 36)
                                    VStack(alignment: .leading, spacing: 2) {
                                        Text(req.fromUserId).font(.subheadline.weight(.medium))
                                        Text(req.requestMessage.isEmpty ? "请求添加你为好友" : req.requestMessage)
                                            .font(.caption)
                                            .foregroundStyle(.secondary)
                                    }
                                    Spacer()
                                    Button("同意") {
                                        Task { await store.acceptFriendRequest(from: req.fromUserId) }
                                    }
                                    .buttonStyle(.borderedProminent)
                                    .tint(.green)
                                    .controlSize(.small)

                                    Button("拒绝", role: .destructive) {
                                        Task { await store.rejectFriendRequest(from: req.fromUserId) }
                                    }
                                    .buttonStyle(.bordered)
                                    .controlSize(.small)
                                }
                                .padding(12)
                                .adaptiveGlass(in: RoundedRectangle(cornerRadius: 14, style: .continuous))
                            }
                        }

                        Divider()

                        Text("发出的申请 (\(filteredOutgoing.count))")
                            .font(.caption.weight(.semibold))
                            .foregroundStyle(.secondary)
                        if filteredOutgoing.isEmpty {
                            Text(normalizedQuery.isEmpty ? "暂无发出的好友申请" : "未找到匹配的发出申请")
                                .font(.caption)
                                .foregroundStyle(.tertiary)
                        } else {
                            ForEach(filteredOutgoing) { req in
                                HStack {
                                    Text("→ \(req.toUserId)")
                                        .font(.system(.subheadline, design: .monospaced))
                                    if !req.requestMessage.isEmpty {
                                        Text("· \(req.requestMessage)")
                                            .font(.caption)
                                            .foregroundStyle(.secondary)
                                    }
                                    Spacer()
                                    Button("撤回") {
                                        Task { await store.cancelFriendRequest(to: req.toUserId) }
                                    }
                                    .buttonStyle(.bordered)
                                    .controlSize(.small)
                                }
                                .padding(12)
                                .adaptiveGlass(in: RoundedRectangle(cornerRadius: 14, style: .continuous))
                            }
                        }
                    }

                case .blacklist:
                    VStack(alignment: .leading, spacing: 12) {
                        HStack(spacing: 8) {
                            TextField("输入要拉黑的用户 ID...", text: $blockInput)
                                .textFieldStyle(.roundedBorder)
                                .font(.system(.body, design: .monospaced))
                                .frame(maxWidth: 280)
                            Button("拉黑", role: .destructive) {
                                let uid = blockInput.trimmingCharacters(in: .whitespaces)
                                guard !uid.isEmpty else { return }
                                blockInput = ""
                                Task { await store.blockUser(uid) }
                            }
                            .buttonStyle(.bordered)
                            .disabled(blockInput.trimmingCharacters(in: .whitespaces).isEmpty)
                        }

                        if filteredBlacklist.isEmpty {
                            Text(normalizedQuery.isEmpty ? "黑名单为空" : "未找到匹配的黑名单用户")
                                .font(.caption)
                                .foregroundStyle(.tertiary)
                                .padding(.top, 16)
                        } else {
                            ForEach(filteredBlacklist, id: \.self) { uid in
                                HStack {
                                    Image(systemName: "hand.raised.fill").foregroundStyle(.red)
                                    Text(uid).font(.system(.subheadline, design: .monospaced))
                                    Spacer()
                                    Button("移出") {
                                        Task { await store.unblockUser(uid) }
                                    }
                                    .buttonStyle(.bordered)
                                    .controlSize(.small)
                                }
                                .padding(12)
                                .adaptiveGlass(in: RoundedRectangle(cornerRadius: 14, style: .continuous))
                            }
                        }
                    }
                }
            }
            .padding(22)
        }
        .adaptiveSoftScrollEdge()
        .navigationTitle(store.contactsSection.title)
    }
}

/// 群组管理主视图。
public struct GroupsDetailView: View {
    @Bindable var store: DeskStore
    public let searchText: String

    public init(store: DeskStore, searchText: String = "") {
        self.store = store
        self.searchText = searchText
    }

    private var normalizedQuery: String {
        searchText.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
    }

    private var filteredGroups: [GroupRecord] {
        let q = normalizedQuery
        guard !q.isEmpty else { return store.roster.groups }
        return store.roster.groups.filter {
            $0.groupName.lowercased().contains(q) || $0.groupId.lowercased().contains(q)
        }
    }

    public var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                HStack {
                    VStack(alignment: .leading, spacing: 3) {
                        Text("我的群组")
                            .font(.title3.weight(.semibold))
                        Text("点击群组卡片进入群聊，或发起新群聊")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                    Spacer()
                    Button {
                        store.createGroupSheetOpen = true
                    } label: {
                        Label("发起群聊", systemImage: "plus")
                    }
                    .adaptiveGlassProminentButton()
                    .tint(Color.cheeseAccent)
                }

                if filteredGroups.isEmpty {
                    ContentUnavailableView(
                        normalizedQuery.isEmpty ? "暂无加入的群组" : "未找到匹配群组",
                        systemImage: "person.3",
                        description: Text(normalizedQuery.isEmpty ? "点击右上角「发起群聊」创建第一个群组" : "换个关键词试试")
                    )
                    .padding(.top, 40)
                } else {
                    LazyVGrid(columns: [GridItem(.adaptive(minimum: 260), spacing: 12)], spacing: 12) {
                        ForEach(filteredGroups) { group in
                            HStack(spacing: 12) {
                                DeskAvatarView(seed: group.groupId, label: group.groupName, isGroup: true, size: 42)
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(group.groupName.isEmpty ? group.groupId : group.groupName)
                                        .font(.subheadline.weight(.semibold))
                                        .lineLimit(1)
                                    Text("g:\(group.groupId)")
                                        .font(.system(.caption2, design: .monospaced))
                                        .foregroundStyle(.secondary)
                                }
                                Spacer()
                                Button("进入群聊") {
                                    Task { await store.selectConversation("g:\(group.groupId)") }
                                }
                                .buttonStyle(.borderedProminent)
                                .tint(Color.cheeseAccent)
                                .controlSize(.small)
                            }
                            .padding(14)
                            .adaptiveGlass(in: RoundedRectangle(cornerRadius: 16, style: .continuous))
                        }
                    }
                }
            }
            .padding(22)
        }
        .adaptiveSoftScrollEdge()
        .navigationTitle("群组")
    }
}

/// 发起群聊浮层面板。
public struct CreateGroupSheet: View {
    @Bindable var store: DeskStore
    public let onClose: (() -> Void)?
    @Environment(\.dismiss) private var dismiss

    @State private var groupName = ""
    @State private var selectedFriendIds: Set<String> = []
    @State private var extraIds = ""
    @State private var submitting = false

    public init(store: DeskStore, onClose: (() -> Void)? = nil) {
        self.store = store
        self.onClose = onClose
    }

    private func close() {
        if let onClose {
            onClose()
        } else {
            dismiss()
        }
    }

    public var body: some View {
        VStack(alignment: .leading, spacing: 16) {
            HStack {
                Label("发起群聊", systemImage: "person.3.fill")
                    .font(.headline)
                Spacer()
            }

            TextField("群聊名称，例如：产品研发讨论群", text: $groupName)
                .textFieldStyle(.roundedBorder)

            VStack(alignment: .leading, spacing: 6) {
                Text("选择好友成员（已选 \(selectedFriendIds.count) 人）")
                    .font(.caption.weight(.medium))
                    .foregroundStyle(.secondary)
                List(store.roster.friends) { friend in
                    let isSelected = selectedFriendIds.contains(friend.userId)
                    Button {
                        if isSelected {
                            selectedFriendIds.remove(friend.userId)
                        } else {
                            selectedFriendIds.insert(friend.userId)
                        }
                    } label: {
                        HStack {
                            DeskAvatarView(seed: friend.userId, label: friend.displayName.isEmpty ? friend.userId : friend.displayName, size: 28)
                            Text(friend.displayName.isEmpty ? friend.userId : friend.displayName)
                            Text(friend.userId)
                                .font(.system(.caption2, design: .monospaced))
                                .foregroundStyle(.secondary)
                            Spacer()
                            Image(systemName: isSelected ? "checkmark.circle.fill" : "circle")
                                .foregroundStyle(isSelected ? Color.cheeseAccent : .secondary)
                        }
                    }
                    .buttonStyle(.plain)
                }
                .scrollContentBackground(.hidden)
                .frame(height: 150)
                .background(.primary.opacity(0.05), in: RoundedRectangle(cornerRadius: 10, style: .continuous))
            }

            TextField("额外成员 ID（可选，逗号或空格分隔）", text: $extraIds)
                .textFieldStyle(.roundedBorder)
                .font(.system(.caption, design: .monospaced))

            HStack {
                Spacer()
                Button {
                    Task {
                        submitting = true
                        let extras = extraIds
                            .components(separatedBy: CharacterSet(charactersIn: ",， \t\n"))
                            .map { $0.trimmingCharacters(in: .whitespaces) }
                            .filter { !$0.isEmpty }
                        await store.createGroup(
                            name: groupName.trimmingCharacters(in: .whitespaces),
                            memberUserIds: Array(selectedFriendIds) + extras
                        )
                        submitting = false
                    }
                } label: {
                    HStack {
                        if submitting { ProgressView().controlSize(.small) }
                        Text("创建群聊")
                    }
                }
                .adaptiveGlassProminentButton()
                .tint(Color.cheeseAccent)
                .disabled(submitting || groupName.trimmingCharacters(in: .whitespaces).isEmpty)
                .keyboardShortcut(.defaultAction)
            }
        }
        .padding(20)
        .frame(width: 440)
        .background {
            Button("") { close() }
                .keyboardShortcut(.cancelAction)
                .opacity(0)
                .frame(width: 0, height: 0)
        }
    }
}
