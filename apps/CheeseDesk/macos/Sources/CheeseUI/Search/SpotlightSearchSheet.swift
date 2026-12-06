import SwiftUI
import CheeseCoreClient

/// Spotlight 风格全局离线 SQLite FTS5 搜索弹窗（⌘K）。
public struct SpotlightSearchSheet: View {
    @Bindable var store: DeskStore
    public let onClose: (() -> Void)?
    @Environment(\.dismiss) private var dismiss

    @State private var query = ""
    @State private var hits: [SearchHit] = []
    @State private var loading = false
    @FocusState private var fieldFocused: Bool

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
        VStack(spacing: 0) {
            HStack(spacing: 10) {
                Image(systemName: "magnifyingglass")
                    .font(.title3)
                    .foregroundStyle(Color.cheeseAccent)
                TextField("搜索本地聊天记录...", text: $query)
                    .textFieldStyle(.plain)
                    .font(.title3)
                    .focused($fieldFocused)
                if loading {
                    ProgressView().controlSize(.small)
                }
                if !query.isEmpty {
                    Button {
                        query = ""
                    } label: {
                        Image(systemName: "xmark.circle.fill")
                            .foregroundStyle(.secondary)
                    }
                    .buttonStyle(.plain)
                }
            }
            .padding(16)

            Divider()

            if query.trimmingCharacters(in: .whitespaces).isEmpty {
                ContentUnavailableView(
                    "输入关键词检索本地历史",
                    systemImage: "doc.text.magnifyingglass"
                )
                .frame(height: 260)
            } else if hits.isEmpty && !loading {
                ContentUnavailableView("未找到匹配消息", systemImage: "magnifyingglass")
                    .frame(height: 260)
            } else {
                List(hits) { hit in
                    Button {
                        close()
                        Task { await store.selectConversation(hit.conversationId) }
                    } label: {
                        VStack(alignment: .leading, spacing: 4) {
                            HStack {
                                Text(hit.senderLabel.isEmpty ? hit.senderId : hit.senderLabel)
                                    .font(.subheadline.weight(.semibold))
                                Text(hit.conversationId)
                                    .font(.system(.caption2, design: .monospaced))
                                    .foregroundStyle(.secondary)
                                Spacer()
                                if hit.sendTime > 0 {
                                    Text(Date(timeIntervalSince1970: TimeInterval(hit.sendTime) / 1000.0).formatted(date: .abbreviated, time: .shortened))
                                        .font(.caption2)
                                        .foregroundStyle(.tertiary)
                                }
                            }
                            Text(hit.content)
                                .font(.caption)
                                .foregroundStyle(.secondary)
                                .lineLimit(2)
                        }
                        .padding(.vertical, 3)
                    }
                    .buttonStyle(.plain)
                }
                .scrollContentBackground(.hidden)
                .frame(height: 300)
            }
        }
        .frame(width: 540)
        .background {
            Button("") { close() }
                .keyboardShortcut(.cancelAction)
                .opacity(0)
                .frame(width: 0, height: 0)
        }
        .onAppear {
            fieldFocused = true
        }
        .task(id: query) {
            let trimmed = query.trimmingCharacters(in: .whitespaces)
            guard !trimmed.isEmpty else {
                hits = []
                return
            }
            try? await Task.sleep(for: .milliseconds(120))
            if Task.isCancelled { return }
            loading = true
            hits = await store.searchMessages(query: trimmed)
            loading = false
        }
    }
}
