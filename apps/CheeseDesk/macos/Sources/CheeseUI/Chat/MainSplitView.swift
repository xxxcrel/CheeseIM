import SwiftUI
import CheeseCoreClient

/// 原生 macOS NavigationSplitView 主界面（完整接入 macOS 26 Liquid Glass 侧栏、工具栏、搜索与内嵌设置页）。
public struct MainSplitView: View {
    @Bindable var store: DeskStore
    @State private var sidebarSearch = ""
    @State private var confirmLogout = false
    @State private var lastNonSettingsTab: DeskNavTab = .chats

    public init(store: DeskStore) {
        self.store = store
    }

    public var body: some View {
        NavigationSplitView {
            Group {
                if store.navTab != .settings {
                    VStack(spacing: 8) {
                        // 顶部主栏目原生 Liquid Glass 滑动胶囊切换（消息 / 联系人）
                        LiquidGlassSegmentedControl(
                            options: [
                                GlassTabOption(value: .chats, title: "消息", systemImage: "bubble.left.and.bubble.right.fill", badge: store.totalUnreadCount),
                                GlassTabOption(value: .contacts, title: "联系人", systemImage: "person.2.fill", badge: store.roster.incomingRequests.count)
                            ],
                            selection: $store.navTab,
                            iconOnly: true
                        )
                        .padding(.horizontal, 10)
                        .padding(.top, 6)

                        switch store.navTab {
                        case .chats:
                            ConversationListView(store: store, searchText: $sidebarSearch)
                        case .contacts:
                            ContactsSidebarSummaryView(store: store)
                        case .settings:
                            EmptyView()
                        }
                    }
                    .searchable(text: $sidebarSearch, placement: .sidebar, prompt: sidebarSearchPrompt)
                } else {
                    SettingsSidebarView(store: store)
                }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top)
            .safeAreaInset(edge: .bottom, spacing: 0) {
                HStack {
                    Button {
                        withAnimation(.spring(response: 0.25, dampingFraction: 0.85)) {
                            if store.navTab == .settings {
                                store.navTab = lastNonSettingsTab
                            } else {
                                lastNonSettingsTab = store.navTab
                                store.navTab = .settings
                            }
                        }
                    } label: {
                        Image(systemName: store.navTab == .settings ? "gearshape.fill" : "gearshape")
                            .font(.system(size: 14, weight: .medium))
                            .frame(width: 24, height: 24)
                    }
                    .adaptiveGlassButton()
                    .buttonBorderShape(.circle)
                    .tint(store.navTab == .settings ? Color.cheeseAccent : nil)
                    .help("桌面设置 (⌘,)")

                    Spacer()

                    connectionStatusPill
                }
                .padding(.horizontal, 12)
                .padding(.vertical, 10)
            }
            .onChange(of: store.navTab) { _, next in
                sidebarSearch = ""
                if next != .settings {
                    lastNonSettingsTab = next
                }
            }
            .navigationSplitViewColumnWidth(min: 256, ideal: 294, max: 360)
            .toolbar {
                if store.navTab != .settings {
                    ToolbarItem(placement: .automatic) {
                        Button {
                            store.createGroupSheetOpen = true
                        } label: {
                            Image(systemName: "plus")
                        }
                        .help("发起群聊 (⌘N)")
                    }
                }
            }
        } detail: {
            detailContent
                .inspector(isPresented: Binding(
                    get: { store.navTab == .chats && store.inspectorOpen },
                    set: { store.inspectorOpen = $0 }
                )) {
                    if let cid = store.activeConversationId {
                        ConversationInspectorView(store: store, conversationId: cid)
                            .inspectorColumnWidth(min: 244, ideal: 278, max: 340)
                    } else {
                        ContentUnavailableView("未选择会话", systemImage: "info.circle")
                    }
                }
        }
        .toolbar {
            ToolbarItemGroup(placement: .automatic) {
                Button {
                    store.searchSheetOpen = true
                } label: {
                    Label("搜索", systemImage: "magnifyingglass")
                }
                .help("Spotlight 全局搜索 (⌘K)")

                Menu {
                    Text("当前账号：\(store.userId)")
                    Divider()
                    Button("桌面设置...") {
                        store.navTab = .settings
                    }
                    Button("重新连接网关") {
                        Task { await store.reconnect() }
                    }
                    Button("刷新联系人与群组") {
                        Task { await store.refreshRoster() }
                    }
                    Divider()
                    Button("退出登录...", role: .destructive) {
                        confirmLogout = true
                    }
                } label: {
                    Label("账号", systemImage: "person.crop.circle")
                }
                .menuIndicator(.hidden)
                .help("账号操作（\(store.userId)）")
            }
        }
        .overlay {
            if store.searchSheetOpen {
                floatingOverlay(onDismiss: { store.searchSheetOpen = false }) {
                    SpotlightSearchSheet(store: store, onClose: { store.searchSheetOpen = false })
                }
            } else if store.createGroupSheetOpen {
                floatingOverlay(onDismiss: { store.createGroupSheetOpen = false }) {
                    CreateGroupSheet(store: store, onClose: { store.createGroupSheetOpen = false })
                }
            }
        }
        .animation(.easeOut(duration: 0.16), value: store.searchSheetOpen)
        .animation(.easeOut(duration: 0.16), value: store.createGroupSheetOpen)
        .confirmationDialog("退出当前账号", isPresented: $confirmLogout) {
            Button("退出登录", role: .destructive) {
                Task { await store.logout() }
            }
            Button("取消", role: .cancel) {}
        } message: {
            Text("确定退出账号 \(store.userId) 并吊销当前设备 IM Token 吗？")
        }
        .overlay(alignment: .bottomTrailing) {
            if let toast = store.toast {
                HStack(spacing: 8) {
                    Image(systemName: toast.kind == .error ? "xmark.octagon.fill" : toast.kind == .warn ? "exclamationmark.triangle.fill" : "checkmark.circle.fill")
                        .foregroundStyle(toast.kind == .error ? .red : toast.kind == .warn ? .orange : Color.cheeseAccent)
                    Text(toast.text)
                        .font(.caption.weight(.medium))
                }
                .padding(.horizontal, 14)
                .padding(.vertical, 9)
                .adaptiveGlass(in: Capsule())
                .shadow(color: .black.opacity(0.18), radius: 12, y: 6)
                .padding(18)
                .transition(.move(edge: .bottom).combined(with: .opacity))
            }
        }
        .animation(.spring(duration: 0.24), value: store.toast)
    }

    private var sidebarSearchPrompt: String {
        switch store.navTab {
        case .chats: return "筛选会话..."
        case .contacts: return "筛选联系人..."
        case .settings: return ""
        }
    }

    @ViewBuilder
    private func floatingOverlay<Content: View>(
        onDismiss: @escaping () -> Void,
        @ViewBuilder content: () -> Content
    ) -> some View {
        ZStack {
            Color.black.opacity(0.20)
                .ignoresSafeArea()
                .contentShape(Rectangle())
                .onTapGesture {
                    withAnimation(.easeOut(duration: 0.16)) {
                        onDismiss()
                    }
                }

            content()
                .background {
                    Color.clear
                        .contentShape(RoundedRectangle(cornerRadius: 20, style: .continuous))
                        .onTapGesture {}
                }
                .adaptiveGlass(in: RoundedRectangle(cornerRadius: 20, style: .continuous))
                .shadow(color: .black.opacity(0.26), radius: 30, y: 14)
        }
        .transition(.opacity)
    }

    @ViewBuilder
    private var detailContent: some View {
        switch store.navTab {
        case .chats:
            if let activeId = store.activeConversationId {
                ChatDetailView(store: store, conversationId: activeId)
            } else {
                ContentUnavailableView(
                    "选择一个会话开始聊天",
                    systemImage: "bubble.left.and.bubble.right.fill",
                    description: Text("按 ⌘K 检索离线 SQLite 聊天记录，右键会话或气泡可呼出原生菜单")
                )
            }
        case .contacts:
            ContactsDetailView(store: store, searchText: sidebarSearch)
        case .settings:
            SettingsDetailView(store: store)
        }
    }

    @ViewBuilder
    private var connectionStatusPill: some View {
        if store.connectionState == "connected" {
            HStack(spacing: 6) {
                Circle()
                    .fill(Color.green)
                    .frame(width: 7, height: 7)
                    .shadow(color: Color.green.opacity(0.65), radius: 3)
                Text("在线")
                    .font(.system(size: 12, weight: .medium))
                    .foregroundStyle(.secondary)
            }
            .padding(.horizontal, 10)
            .padding(.vertical, 6)
            .adaptiveGlass(in: Capsule())
            .help("网关已连接（\(store.userId)）")
        } else if store.connectionState == "connecting" || store.connectionState == "syncing" {
            HStack(spacing: 6) {
                ProgressView()
                    .controlSize(.mini)
                Text(store.connectionState == "syncing" ? "同步中" : "连接中")
                    .font(.system(size: 12, weight: .medium))
                    .foregroundStyle(.orange)
            }
            .padding(.horizontal, 10)
            .padding(.vertical, 6)
            .adaptiveGlass(in: Capsule())
        } else {
            Button {
                Task { await store.reconnect() }
            } label: {
                HStack(spacing: 5) {
                    Circle()
                        .fill(Color.red)
                        .frame(width: 7, height: 7)
                    Text("已断开 · 重连")
                        .font(.system(size: 12, weight: .medium))
                }
            }
            .adaptiveGlassButton()
            .controlSize(.small)
            .help("点击重新连接 CheeseIM 网关")
        }
    }
}

private struct ContactsSidebarSummaryView: View {
    @Bindable var store: DeskStore

    var body: some View {
        List(selection: $store.contactsSection) {
            Section("联系人") {
                Label {
                    Text(ContactsSection.friends.title)
                } icon: {
                    Image(systemName: ContactsSection.friends.systemImage)
                        .foregroundStyle(Color.cheeseAccent)
                }
                .badge(Text("\(store.roster.friends.count)"))
                .tag(ContactsSection.friends)

                Label {
                    Text(ContactsSection.requests.title)
                } icon: {
                    Image(systemName: ContactsSection.requests.systemImage)
                        .foregroundStyle(.orange)
                }
                .badge(Text("\(store.roster.incomingRequests.count)"))
                .tag(ContactsSection.requests)

                Label {
                    Text(ContactsSection.blacklist.title)
                } icon: {
                    Image(systemName: ContactsSection.blacklist.systemImage)
                        .foregroundStyle(.red)
                }
                .badge(Text("\(store.blacklist.count)"))
                .tag(ContactsSection.blacklist)
            }
        }
        .listStyle(.sidebar)
    }
}
