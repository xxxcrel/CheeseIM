import SwiftUI
import CheeseCoreClient

/// 原生 macOS Liquid Glass 手机号登录页面。
public struct LoginView: View {
    @Bindable var store: DeskStore

    private let historyStore = LoginHistoryStore()

    @State private var phone = ""
    @State private var password = ""
    @State private var rememberPassword = true
    @State private var showPassword = false
    @State private var history: [LoginHistoryRecord] = []
    @State private var showHistory = false
    @State private var autofilledPhone: String?

    @State private var apiBaseUrl = "http://127.0.0.1:18079"
    @State private var tcpAddr = "127.0.0.1:5148"
    @State private var showServerConfig = false
    @State private var submitting = false
    @State private var errorMessage: String?

    public init(store: DeskStore) {
        self.store = store
    }

    public var body: some View {
        ZStack {
            LinearGradient(
                colors: [
                    Color.blue.opacity(0.14),
                    Color.cheeseAccent.opacity(0.10),
                    Color.indigo.opacity(0.12)
                ],
                startPoint: .topLeading,
                endPoint: .bottomTrailing
            )
            .ignoresSafeArea()

            VStack(spacing: 18) {
                VStack(spacing: 10) {
                    DeskAvatarView(
                        seed: phone.isEmpty ? "cheese" : phone,
                        label: phone.count >= 4 ? String(phone.suffix(4)) : "IM",
                        size: 56
                    )
                    Text("CheeseDesk")
                        .font(.title2.weight(.semibold))
                }
                .padding(.top, 6)

                if let notice = store.forceLogoutNotice {
                    Label(notice, systemImage: "exclamationmark.triangle.fill")
                        .font(.caption)
                        .foregroundStyle(.orange)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .padding(10)
                        .background(Color.orange.opacity(0.12), in: RoundedRectangle(cornerRadius: 12))
                }

                if let errorMessage {
                    Label(errorMessage, systemImage: "xmark.octagon.fill")
                        .font(.caption)
                        .foregroundStyle(.red)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .padding(10)
                        .background(Color.red.opacity(0.12), in: RoundedRectangle(cornerRadius: 12))
                }

                VStack(spacing: 12) {
                    fieldBox {
                        Image(systemName: "phone")
                            .font(.subheadline)
                            .foregroundStyle(.secondary)
                            .frame(width: 18)

                        TextField("手机号", text: $phone)
                            .textFieldStyle(.plain)
                            .font(.system(.body, design: .monospaced))
                            .onChange(of: phone) { _, newValue in
                                syncPasswordFromHistory(for: newValue)
                            }

                        if !history.isEmpty {
                            Button {
                                showHistory.toggle()
                            } label: {
                                Image(systemName: showHistory ? "chevron.up" : "chevron.down")
                                    .font(.caption.weight(.semibold))
                                    .foregroundStyle(.secondary)
                                    .frame(width: 22, height: 22)
                                    .contentShape(Rectangle())
                            }
                            .buttonStyle(.plain)
                            .help("历史登录账号")
                            .popover(isPresented: $showHistory, arrowEdge: .bottom) {
                                historyPopover
                            }
                        }
                    }

                    fieldBox {
                        Image(systemName: "lock")
                            .font(.subheadline)
                            .foregroundStyle(.secondary)
                            .frame(width: 18)

                        Group {
                            if showPassword {
                                TextField("密码", text: $password)
                            } else {
                                SecureField("密码", text: $password)
                            }
                        }
                        .textFieldStyle(.plain)
                        .font(.system(.body, design: .monospaced))

                        Button {
                            showPassword.toggle()
                        } label: {
                            Image(systemName: showPassword ? "eye.slash" : "eye")
                                .font(.subheadline)
                                .foregroundStyle(.secondary)
                                .frame(width: 22, height: 22)
                                .contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)
                        .help(showPassword ? "隐藏密码" : "显示密码")
                    }

                    HStack {
                        Toggle("记住密码", isOn: $rememberPassword)
                            .toggleStyle(.checkbox)
                            .font(.caption)
                            .foregroundStyle(.secondary)
                        Spacer()
                    }
                    .padding(.horizontal, 2)
                }

                Button {
                    Task { await submit() }
                } label: {
                    HStack(spacing: 6) {
                        if submitting {
                            ProgressView()
                                .controlSize(.small)
                        }
                        Text(submitting ? "登录中..." : "登录")
                            .fontWeight(.semibold)
                    }
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 5)
                }
                .adaptiveGlassProminentButton()
                .tint(Color.cheeseAccent)
                .controlSize(.large)
                .disabled(submitting || !store.isCoreReady || phone.trimmingCharacters(in: .whitespaces).isEmpty || password.isEmpty)
                .keyboardShortcut(.defaultAction)
            }
            .padding(26)
            .frame(width: 360)
            .overlay(alignment: .topLeading) {
                Button {
                    showServerConfig.toggle()
                } label: {
                    Image(systemName: "server.rack")
                        .font(.subheadline.weight(.medium))
                        .frame(width: 20, height: 20)
                }
                .adaptiveGlassButton()
                .buttonBorderShape(.circle)
                .controlSize(.small)
                .help("服务器配置")
                .padding(14)
                .popover(isPresented: $showServerConfig, arrowEdge: .bottom) {
                    serverConfigPopover
                }
            }
            .adaptiveGlass(in: RoundedRectangle(cornerRadius: 26, style: .continuous))
            .shadow(color: .black.opacity(0.20), radius: 26, y: 12)
        }
        .onAppear {
            apiBaseUrl = store.defaults.apiBaseUrl
            tcpAddr = store.defaults.tcpAddr
            loadHistoryAndAutofill()
        }
        .onChange(of: store.defaults) { _, next in
            apiBaseUrl = next.apiBaseUrl
            tcpAddr = next.tcpAddr
        }
    }

    @ViewBuilder
    private func fieldBox<Content: View>(@ViewBuilder content: () -> Content) -> some View {
        HStack(spacing: 8) {
            content()
        }
        .padding(.horizontal, 12)
        .frame(maxWidth: .infinity)
        .frame(height: 38)
        .background(.background.opacity(0.55), in: RoundedRectangle(cornerRadius: 11, style: .continuous))
        .overlay {
            RoundedRectangle(cornerRadius: 11, style: .continuous)
                .strokeBorder(.primary.opacity(0.12), lineWidth: 1)
        }
    }

    private var historyPopover: some View {
        VStack(alignment: .leading, spacing: 4) {
            Text("历史登录")
                .font(.caption.weight(.semibold))
                .foregroundStyle(.secondary)
                .padding(.horizontal, 8)
                .padding(.top, 4)

            ForEach(history) { item in
                HStack(spacing: 8) {
                    Button {
                        applyHistoryRecord(item)
                        showHistory = false
                    } label: {
                        HStack(spacing: 8) {
                            DeskAvatarView(
                                seed: item.phone,
                                label: String(item.phone.suffix(4)),
                                size: 24
                            )
                            Text(item.phone)
                                .font(.system(.subheadline, design: .monospaced))
                                .foregroundStyle(.primary)
                            Spacer()
                            if item.rememberPassword, let saved = item.savedPassword, !saved.isEmpty {
                                Image(systemName: "key.fill")
                                    .font(.caption2)
                                    .foregroundStyle(.secondary)
                            }
                        }
                        .padding(.vertical, 5)
                        .padding(.horizontal, 8)
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)

                    Button {
                        removeHistoryRecord(item)
                    } label: {
                        Image(systemName: "xmark")
                            .font(.caption2.weight(.semibold))
                            .foregroundStyle(.secondary)
                            .frame(width: 20, height: 20)
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .help("移除此账号")
                }
                .background(
                    phone.trimmingCharacters(in: .whitespaces) == item.phone
                        ? Color.cheeseAccent.opacity(0.12)
                        : Color.clear,
                    in: RoundedRectangle(cornerRadius: 8, style: .continuous)
                )
            }
        }
        .padding(8)
        .frame(width: 260)
    }

    private var serverConfigPopover: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text("服务器配置")
                .font(.headline)

            VStack(alignment: .leading, spacing: 4) {
                Text("HTTP API")
                    .font(.caption)
                    .foregroundStyle(.secondary)
                TextField("http://127.0.0.1:18079", text: $apiBaseUrl)
                    .textFieldStyle(.roundedBorder)
                    .font(.system(.caption, design: .monospaced))
            }

            VStack(alignment: .leading, spacing: 4) {
                Text("TCP 网关")
                    .font(.caption)
                    .foregroundStyle(.secondary)
                TextField("127.0.0.1:5148", text: $tcpAddr)
                    .textFieldStyle(.roundedBorder)
                    .font(.system(.caption, design: .monospaced))
            }

            HStack {
                Button("恢复默认") {
                    apiBaseUrl = store.defaults.apiBaseUrl
                    tcpAddr = store.defaults.tcpAddr
                }
                .adaptiveGlassButton()
                .controlSize(.small)

                Spacer()

                Button("完成") {
                    showServerConfig = false
                }
                .adaptiveGlassProminentButton()
                .tint(Color.cheeseAccent)
                .controlSize(.small)
            }
        }
        .padding(16)
        .frame(width: 280)
    }

    private func loadHistoryAndAutofill() {
        history = historyStore.load()
        if phone.isEmpty, let latest = history.first {
            applyHistoryRecord(latest)
        }
    }

    private func applyHistoryRecord(_ record: LoginHistoryRecord) {
        phone = record.phone
        rememberPassword = record.rememberPassword
        if record.rememberPassword, let saved = record.savedPassword, !saved.isEmpty {
            password = saved
            autofilledPhone = record.phone
        } else {
            password = ""
            autofilledPhone = nil
        }
    }

    private func syncPasswordFromHistory(for rawPhone: String) {
        let normalized = rawPhone.trimmingCharacters(in: .whitespacesAndNewlines)
        if let matched = history.first(where: { $0.phone == normalized }) {
            rememberPassword = matched.rememberPassword
            if matched.rememberPassword, let saved = matched.savedPassword, !saved.isEmpty {
                password = saved
                autofilledPhone = matched.phone
            } else if autofilledPhone != nil {
                password = ""
                autofilledPhone = nil
            }
        } else if autofilledPhone != nil {
            password = ""
            autofilledPhone = nil
        }
    }

    private func removeHistoryRecord(_ record: LoginHistoryRecord) {
        history = historyStore.remove(phone: record.phone)
        if autofilledPhone == record.phone {
            password = ""
            autofilledPhone = nil
        }
        if history.isEmpty {
            showHistory = false
        }
    }

    private func submit() async {
        errorMessage = nil
        submitting = true
        defer { submitting = false }

        let currentPhone = phone.trimmingCharacters(in: .whitespacesAndNewlines)
        let currentPassword = password
        let shouldRemember = rememberPassword

        do {
            try await store.loginWithPhone(
                phone: currentPhone,
                password: currentPassword,
                apiBaseUrl: apiBaseUrl,
                tcpAddr: tcpAddr
            )
            history = historyStore.recordLogin(
                phone: currentPhone,
                password: currentPassword,
                rememberPassword: shouldRemember
            )
        } catch {
            errorMessage = error.localizedDescription
        }
    }
}
