import CheeseIMSDK
import PhotosUI
import SwiftUI
import UIKit

/// 聊天详情页容器：将 SwiftUI 输入区与 UIKit `ChatTimelineViewController` 组合。
public struct ChatScreen: View {
    @Bindable var router: AppRouter
    let conversationID: String
    let title: String
    let initialAnchorSeq: Int64?

    @State private var messages: [MessageItem] = []
    @State private var draftText: String = ""
    @State private var hasOlder: Bool = false
    @State private var isLoadingOlder: Bool = false
    @State private var preservingAnchor: Bool = false
    @State private var selectedPhotoItem: PhotosPickerItem?
    @State private var showPhotoPicker: Bool = false

    public init(
        router: AppRouter,
        conversationID: String,
        title: String,
        initialAnchorSeq: Int64? = nil
    ) {
        self.router = router
        self.conversationID = conversationID
        self.title = title
        self.initialAnchorSeq = initialAnchorSeq
    }

    public var body: some View {
        VStack(spacing: 0) {
            ChatTimelineRepresentable(
                currentUserID: router.currentIdentity?.userID ?? "",
                messages: messages,
                preservingAnchor: preservingAnchor,
                onLoadOlder: {
                    Task { await loadOlderMessages() }
                }
            )

            ChatComposerView(
                draftText: $draftText,
                onSend: {
                    Task { await sendCurrentDraft() }
                },
                onPickImage: {
                    showPhotoPicker = true
                }
            )
        }
        .background(CheeseMobileTheme.canvasBackground)
        .navigationTitle(title)
        .navigationBarTitleDisplayMode(.inline)
        .photosPicker(isPresented: $showPhotoPicker, selection: $selectedPhotoItem, matching: .images)
        .task {
            await loadInitialWindow()
        }
        .task {
            let stream = await router.client.events()
            for await event in stream {
                if case .messagesUpdated(let cid, _, _, _) = event, cid == conversationID {
                    await refreshLatestWindow()
                }
            }
        }
        .onChange(of: selectedPhotoItem) { _, newItem in
            guard let newItem else { return }
            Task { await handlePickedPhoto(newItem) }
        }
    }

    private func loadInitialWindow() async {
        let window: MessageWindow = initialAnchorSeq.map { .around(seq: $0, limit: 50) } ?? .latest(limit: 50)
        do {
            let page = try await router.client.messages(in: conversationID, window: window)
            preservingAnchor = false
            messages = page.items
            hasOlder = page.hasOlder
            if let lastSeq = page.items.compactMap(\.seq).max() {
                try? await router.client.markRead(in: conversationID, through: lastSeq)
            }
        } catch {
            router.activeErrorMessage = error.localizedDescription
        }
    }

    private func refreshLatestWindow() async {
        do {
            let page = try await router.client.messages(in: conversationID, window: .latest(limit: 50))
            preservingAnchor = false
            messages = page.items
            hasOlder = page.hasOlder
        } catch {
            // 刷新失败保留已有可见窗口。
        }
    }

    private func loadOlderMessages() async {
        guard hasOlder, !isLoadingOlder,
              let oldestSeq = messages.compactMap(\.seq).min() else {
            return
        }
        isLoadingOlder = true
        defer { isLoadingOlder = false }
        do {
            let page = try await router.client.messages(
                in: conversationID,
                window: .before(seq: oldestSeq, limit: 50)
            )
            guard !page.items.isEmpty else {
                hasOlder = false
                return
            }
            preservingAnchor = true
            let existingIDs = Set(messages.map(\.localID))
            let olderUnique = page.items.filter { !existingIDs.contains($0.localID) }
            messages = olderUnique + messages
            hasOlder = page.hasOlder
        } catch {
            // 分页失败保留原锚点与已加载内容。
        }
    }

    private func sendCurrentDraft() async {
        let content = draftText.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !content.isEmpty else { return }
        let intentID = UUID().uuidString.replacingOccurrences(of: "-", with: "").prefix(16)
        do {
            _ = try await router.client.enqueueText(content, in: conversationID, intentID: String(intentID))
            draftText = ""
            await refreshLatestWindow()
        } catch {
            // 入队失败必须保留用户输入，禁止发包（R01）。
            router.activeErrorMessage = error.localizedDescription
        }
    }

    private func handlePickedPhoto(_ item: PhotosPickerItem) async {
        selectedPhotoItem = nil
        guard let data = try? await item.loadTransferable(type: Data.self),
              let identity = router.currentIdentity,
              let accountDir = try? router.credentialStore.accountDirectory(for: identity) else {
            return
        }
        let mediaDir = accountDir.appendingPathComponent("media", isDirectory: true)
        try? FileManager.default.createDirectory(at: mediaDir, withIntermediateDirectories: true)
        let filename = "\(UUID().uuidString.lowercased()).jpg"
        let tempURL = mediaDir.appendingPathComponent("\(filename).tmp")
        let finalURL = mediaDir.appendingPathComponent(filename)
        do {
            try data.write(to: tempURL, options: .atomic)
            try FileManager.default.moveItem(at: tempURL, to: finalURL)
            let file = AccountFile(
                relativePath: "media/\(filename)",
                mimeType: "image/jpeg",
                byteSize: Int64(data.count),
                sha256: filename
            )
            let intentID = UUID().uuidString.replacingOccurrences(of: "-", with: "").prefix(16)
            _ = try await router.client.enqueueImage(file, in: conversationID, intentID: String(intentID))
            await refreshLatestWindow()
        } catch {
            try? FileManager.default.removeItem(at: tempURL)
            router.activeErrorMessage = error.localizedDescription
        }
    }
}

private struct ChatTimelineRepresentable: UIViewControllerRepresentable {
    let currentUserID: String
    let messages: [MessageItem]
    let preservingAnchor: Bool
    let onLoadOlder: () -> Void

    func makeUIViewController(context: Context) -> ChatTimelineViewController {
        let controller = ChatTimelineViewController(currentUserID: currentUserID)
        controller.onLoadOlder = onLoadOlder
        return controller
    }

    func updateUIViewController(_ uiViewController: ChatTimelineViewController, context: Context) {
        uiViewController.currentUserID = currentUserID
        uiViewController.onLoadOlder = onLoadOlder
        uiViewController.applyMessages(messages, preservingAnchor: preservingAnchor)
    }
}
