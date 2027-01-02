import CheeseIMSDK
import SwiftUI

/// CheeseMobile iPhone 应用入口。
@main
public struct CheeseMobileApp: App {
    @State private var router: AppRouter

    public init() {
        #if canImport(CheeseIMCore)
        let client = CheeseIMClient(bridge: GomobileBridgeAdapter())
        #else
        let client = CheeseIMClient(bridge: InMemoryMobileBridge())
        #endif
        _router = State(initialValue: AppRouter(client: client))
    }

    public var body: some Scene {
        WindowGroup {
            Group {
                if router.isAuthenticated {
                    MainTabShellView(router: router)
                } else {
                    LoginView(router: router)
                }
            }
            .tint(CheeseMobileTheme.accent)
            .task {
                await router.bootstrap()
            }
        }
    }
}

/// 三标签根容器，各标签持有独立 `NavigationStack`。
struct MainTabShellView: View {
    @Bindable var router: AppRouter

    var body: some View {
        TabView(selection: $router.selectedTab) {
            NavigationStack(path: $router.messagesPath) {
                ConversationListView(router: router)
                    .navigationDestination(for: ConversationRoute.self) { route in
                        switch route {
                        case .chat(let conversationID, let title, let anchorSeq):
                            ChatScreen(
                                router: router,
                                conversationID: conversationID,
                                title: title,
                                initialAnchorSeq: anchorSeq
                            )
                            .toolbar(.hidden, for: .tabBar)
                        }
                    }
            }
            .tabItem {
                Label("消息", systemImage: "message")
            }
            .tag(MainTab.messages)

            NavigationStack(path: $router.contactsPath) {
                ContactsView(router: router)
            }
            .tabItem {
                Label("联系人", systemImage: "person.2")
            }
            .tag(MainTab.contacts)

            NavigationStack(path: $router.profilePath) {
                ProfileSettingsView(router: router)
            }
            .tabItem {
                Label("我的", systemImage: "person.crop.circle")
            }
            .tag(MainTab.profile)
        }
    }
}
