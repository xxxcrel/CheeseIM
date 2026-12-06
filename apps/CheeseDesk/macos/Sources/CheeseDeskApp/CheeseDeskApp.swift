import AppKit
import SwiftUI
import CheeseCoreClient
import CheeseUI

/// 独立会话副窗入参。
struct PopoutConversation: Codable, Hashable {
    let conversationId: String
    let title: String
}

/// 管理应用激活策略、关闭主窗保持后台常驻以及退出时优雅回收 cheesecore。
@MainActor
final class CheeseDeskAppDelegate: NSObject, NSApplicationDelegate {
    var coreManager: CoreProcessManager?
    var store: DeskStore?

    func applicationDidFinishLaunching(_ notification: Notification) {
        NSApp.setActivationPolicy(.regular)
        NSApp.activate(ignoringOtherApps: true)
    }

    func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool {
        // 关闭主窗后保持 cheesecore TCP 长连接与系统通知常驻；仅 ⌘Q 退出
        false
    }

    func applicationWillTerminate(_ notification: Notification) {
        coreManager?.stop()
    }
}

@main
struct CheeseDeskApp: App {
    @NSApplicationDelegateAdaptor(CheeseDeskAppDelegate.self) private var appDelegate
    @Environment(\.openWindow) private var openWindow

    @State private var store = DeskStore()
    @State private var coreManager = CoreProcessManager()
    @State private var notificationBridge: NotificationBridge?
    @State private var booted = false

    var body: some Scene {
        WindowGroup("CheeseDesk") {
            RootShellView(store: store, booted: booted)
                .background(SeamlessWindowAccessor(hideTitle: !store.isLoggedIn, movableByBackground: !store.isLoggedIn))
                .toolbarBackground(.hidden, for: .windowToolbar)
                .preferredColorScheme(resolvedColorScheme(for: store.preferences.theme))
                .environment(\.copyTextAction) { text in
                    let pb = NSPasteboard.general
                    pb.clearContents()
                    pb.setString(text, forType: .string)
                }
                .environment(\.openPopoutAction) { convId, title in
                    openWindow(id: "popout", value: PopoutConversation(conversationId: convId, title: title))
                }
                .task {
                    guard !booted else { return }
                    booted = true
                    appDelegate.coreManager = coreManager
                    appDelegate.store = store

                    let bridge = NotificationBridge(store: store)
                    notificationBridge = bridge
                    store.onIncomingNotification = { ev in
                        bridge.deliver(ev)
                    }
                    store.onUnreadTotalChanged = { unread in
                        if unread <= 0 {
                            NSApp.dockTile.badgeLabel = nil
                        } else {
                            NSApp.dockTile.badgeLabel = unread > 99 ? "99+" : "\(unread)"
                        }
                    }

                    do {
                        let socketPath = try await coreManager.start()
                        await store.connect(socketPath: socketPath)
                    } catch {
                        store.bootError = error.localizedDescription
                    }
                }
        }
        .defaultSize(width: 1180, height: 760)
        .windowToolbarStyle(.unified)
        .commands {
            CommandGroup(replacing: .appSettings) {
                Button("设置...") {
                    store.navTab = .settings
                }
                .keyboardShortcut(",", modifiers: .command)
                .disabled(!store.isLoggedIn)
            }

            CommandMenu("会话") {
                Button("全局搜索...") {
                    store.searchSheetOpen = true
                }
                .keyboardShortcut("k", modifiers: .command)
                .disabled(!store.isLoggedIn)

                Button("发起群聊...") {
                    store.createGroupSheetOpen = true
                }
                .keyboardShortcut("n", modifiers: .command)
                .disabled(!store.isLoggedIn)

                Divider()

                Button("消息会话") { store.navTab = .chats }
                    .keyboardShortcut("1", modifiers: .command)
                    .disabled(!store.isLoggedIn)
                Button("联系人与黑名单") { store.navTab = .contacts }
                    .keyboardShortcut("2", modifiers: .command)
                    .disabled(!store.isLoggedIn)
                Button("桌面设置") { store.navTab = .settings }
                    .keyboardShortcut("3", modifiers: .command)
                    .disabled(!store.isLoggedIn)

                Divider()

                Button("重新连接网关") {
                    Task { await store.reconnect() }
                }
                .keyboardShortcut("r", modifiers: .command)
                .disabled(!store.isLoggedIn)
            }

            CommandGroup(after: .sidebar) {
                Button("切换会话详情栏") {
                    store.inspectorOpen.toggle()
                }
                .keyboardShortcut("i", modifiers: .command)
                .disabled(!store.isLoggedIn)

                Button("切换深色 / 浅色玻璃") {
                    let next = store.preferences.theme == "light" ? "dark" : "light"
                    Task { await store.savePreferences { $0.theme = next } }
                }
                .keyboardShortcut("t", modifiers: [.command, .shift])
            }
        }

        // 独立轻量会话副窗
        WindowGroup("独立会话", id: "popout", for: PopoutConversation.self) { $payload in
            Group {
                if let payload {
                    ChatDetailView(store: store, conversationId: payload.conversationId, popoutMode: true)
                        .task {
                            await store.selectConversation(payload.conversationId)
                        }
                } else {
                    ContentUnavailableView("无效会话", systemImage: "exclamationmark.triangle")
                }
            }
            .background(SeamlessWindowAccessor(hideTitle: false, movableByBackground: false))
            .toolbarBackground(.hidden, for: .windowToolbar)
            .preferredColorScheme(resolvedColorScheme(for: store.preferences.theme))
            .environment(\.copyTextAction) { text in
                let pb = NSPasteboard.general
                pb.clearContents()
                pb.setString(text, forType: .string)
            }
        }
        .defaultSize(width: 580, height: 680)
        .windowToolbarStyle(.unified)
    }
}

private struct RootShellView: View {
    @Bindable var store: DeskStore
    let booted: Bool

    var body: some View {
        Group {
            if let bootError = store.bootError {
                ContentUnavailableView(
                    "无法启动本地核心进程",
                    systemImage: "exclamationmark.octagon",
                    description: Text(bootError)
                )
            } else if !store.isCoreReady {
                VStack(spacing: 12) {
                    ProgressView()
                    Text("正在启动 cheesecore...")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)
            } else if store.isLoggedIn {
                MainSplitView(store: store)
            } else {
                LoginView(store: store)
            }
        }
        .frame(minWidth: 880, minHeight: 580)
    }
}

/// 将标题栏/工具栏与主内容融合为无分割线的一体化窗口外观。
private struct SeamlessWindowAccessor: NSViewRepresentable {
    let hideTitle: Bool
    let movableByBackground: Bool

    func makeNSView(context: Context) -> NSView {
        let view = NSView()
        DispatchQueue.main.async {
            apply(to: view.window)
        }
        return view
    }

    func updateNSView(_ nsView: NSView, context: Context) {
        DispatchQueue.main.async {
            apply(to: nsView.window)
        }
    }

    private func apply(to window: NSWindow?) {
        guard let window else { return }
        window.styleMask.insert(.fullSizeContentView)
        window.titlebarAppearsTransparent = true
        window.titlebarSeparatorStyle = .none
        window.titleVisibility = hideTitle ? .hidden : .visible
        window.isMovableByWindowBackground = movableByBackground
    }
}
