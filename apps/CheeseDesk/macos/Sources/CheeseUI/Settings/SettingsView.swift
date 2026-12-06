import SwiftUI
import CheeseCoreClient

/// 主窗口侧边栏设置目录列表（与 macOS 系统设置一致的原生侧栏导航体验）。
public struct SettingsSidebarView: View {
    @Bindable var store: DeskStore

    public init(store: DeskStore) {
        self.store = store
    }

    public var body: some View {
        List(selection: $store.settingsSection) {
            Section("设置") {
                ForEach(SettingsSection.allCases) { sec in
                    Label {
                        Text(sec.title)
                    } icon: {
                        Image(systemName: sec.systemImage)
                            .foregroundStyle(Color.cheeseAccent)
                    }
                    .tag(sec)
                }
            }
        }
        .listStyle(.sidebar)
    }
}

/// 主窗口详情区设置内容视图。
public struct SettingsDetailView: View {
    @Bindable var store: DeskStore
    @State private var nickname = ""
    @State private var targetDeviceId = ""
    @State private var confirmKickoffAll = false
    @State private var confirmLogout = false

    @Environment(\.copyTextAction) private var copyText

    public init(store: DeskStore) {
        self.store = store
    }

    public var body: some View {
        Group {
            switch store.settingsSection {
            case .appearance:
                appearanceView
            case .notifications:
                notificationsView
            case .account:
                accountView
            case .diagnostics:
                diagnosticsView
            }
        }
        .adaptiveSoftScrollEdge()
        .navigationTitle(store.settingsSection.title)
        .onAppear {
            Task { await store.refreshDiagnostics() }
        }
    }

    private var appearanceView: some View {
        Form {
            Section("气泡预览") {
                VStack(spacing: 8) {
                    HStack {
                        Text("你好，这是一条收到的消息")
                            .font(.system(size: messageFontSize(for: store.preferences.fontSize)))
                            .padding(.horizontal, 13)
                            .padding(.vertical, 8)
                            .adaptiveGlass(in: RoundedRectangle(cornerRadius: 16, style: .continuous))
                        Spacer()
                    }
                    HStack {
                        Spacer()
                        Text("这是一条发出的消息")
                            .font(.system(size: messageFontSize(for: store.preferences.fontSize), weight: .medium))
                            .foregroundStyle(.primary)
                            .padding(.horizontal, 13)
                            .padding(.vertical, 8)
                            .adaptiveGlass(
                                in: RoundedRectangle(cornerRadius: 16, style: .continuous),
                                tint: Color.cheeseAccent.opacity(0.45)
                            )
                    }
                }
                .padding(.vertical, 6)
            }

            Section("主题与排版") {
                LabeledContent("主题模式") {
                    LiquidGlassSegmentedControl(
                        options: [
                            GlassTabOption(value: "system", title: "跟随系统", systemImage: "display"),
                            GlassTabOption(value: "dark", title: "深色玻璃", systemImage: "moon.fill"),
                            GlassTabOption(value: "light", title: "浅色玻璃", systemImage: "sun.max.fill")
                        ],
                        selection: Binding(
                            get: { store.preferences.theme },
                            set: { next in Task { await store.savePreferences { $0.theme = next } } }
                        ),
                        compact: true
                    )
                    .frame(width: 280)
                }

                LabeledContent("消息密度") {
                    LiquidGlassSegmentedControl(
                        options: [
                            GlassTabOption(value: "comfortable", title: "舒适"),
                            GlassTabOption(value: "compact", title: "紧凑")
                        ],
                        selection: Binding(
                            get: { store.preferences.density },
                            set: { next in Task { await store.savePreferences { $0.density = next } } }
                        ),
                        compact: true
                    )
                    .frame(width: 180)
                }

                LabeledContent("消息字号") {
                    LiquidGlassSegmentedControl(
                        options: [
                            GlassTabOption(value: "sm", title: "小"),
                            GlassTabOption(value: "md", title: "标准"),
                            GlassTabOption(value: "lg", title: "大")
                        ],
                        selection: Binding(
                            get: { store.preferences.fontSize },
                            set: { next in Task { await store.savePreferences { $0.fontSize = next } } }
                        ),
                        compact: true
                    )
                    .frame(width: 210)
                }
            }
        }
        .formStyle(.grouped)
        .adaptiveSoftScrollEdge()
    }

    private var notificationsView: some View {
        Form {
            Section("服务端全局消息接收策略") {
                LabeledContent("全局策略") {
                    LiquidGlassSegmentedControl(
                        options: [
                            GlassTabOption(value: 0, title: "正常接收"),
                            GlassTabOption(value: 2, title: "全局勿扰"),
                            GlassTabOption(value: 1, title: "全局屏蔽")
                        ],
                        selection: Binding(
                            get: { store.userReceiveOpt },
                            set: { opt in Task { await store.updateUserReceiveOption(opt) } }
                        ),
                        compact: true
                    )
                    .frame(width: 260)
                }
            }

            Section("原生 macOS 通知与输入") {
                Toggle("macOS 通知中心横幅", isOn: Binding(
                    get: { store.preferences.desktopNotifications },
                    set: { v in Task { await store.savePreferences { $0.desktopNotifications = v } } }
                ))
                Toggle("新消息提示音", isOn: Binding(
                    get: { store.preferences.soundEnabled },
                    set: { v in Task { await store.savePreferences { $0.soundEnabled = v } } }
                ))
                LabeledContent("发送快捷键") {
                    LiquidGlassSegmentedControl(
                        options: [
                            GlassTabOption(value: "enter", title: "Enter 发送"),
                            GlassTabOption(value: "mod_enter", title: "⌘ + Enter")
                        ],
                        selection: Binding(
                            get: { store.preferences.sendKey },
                            set: { v in Task { await store.savePreferences { $0.sendKey = v } } }
                        ),
                        compact: true
                    )
                    .frame(width: 220)
                }
            }
        }
        .formStyle(.grouped)
        .adaptiveSoftScrollEdge()
    }

    private var accountView: some View {
        Form {
            Section("当前账号") {
                HStack(spacing: 12) {
                    DeskAvatarView(seed: store.userId, label: store.userId.isEmpty ? "IM" : store.userId, size: 42)
                    VStack(alignment: .leading, spacing: 2) {
                        Text(store.userId.isEmpty ? "未登录" : store.userId)
                            .font(.headline)
                        Text("状态：\(store.connectionState) · 设备：\(store.diagnostics?.deviceId ?? store.defaults.deviceId)")
                            .font(.system(.caption, design: .monospaced))
                            .foregroundStyle(.secondary)
                    }
                    Spacer()
                    Button("立即重连") {
                        Task { await store.reconnect() }
                    }
                    .adaptiveGlassButton()
                }
                .padding(.vertical, 4)

                HStack {
                    TextField("输入新昵称...", text: $nickname)
                    Button("保存昵称") {
                        let clean = nickname.trimmingCharacters(in: .whitespaces)
                        guard !clean.isEmpty else { return }
                        nickname = ""
                        Task { await store.updateNickname(clean) }
                    }
                    .adaptiveGlassProminentButton()
                    .tint(Color.cheeseAccent)
                    .disabled(nickname.trimmingCharacters(in: .whitespaces).isEmpty || !store.isLoggedIn)
                }
            }

            Section("多端安全控制") {
                HStack {
                    TextField("目标设备 ID（例如 desk-xxxx）", text: $targetDeviceId)
                        .font(.system(.body, design: .monospaced))
                    Button("踢出设备") {
                        let id = targetDeviceId.trimmingCharacters(in: .whitespaces)
                        guard !id.isEmpty else { return }
                        targetDeviceId = ""
                        Task { await store.kickoffDevice(id) }
                    }
                    .adaptiveGlassButton()
                    .disabled(targetDeviceId.trimmingCharacters(in: .whitespaces).isEmpty || !store.isLoggedIn)
                }

                HStack {
                    Button("强制全端下线...", role: .destructive) {
                        confirmKickoffAll = true
                    }
                    .adaptiveGlassButton()
                    .disabled(!store.isLoggedIn)

                    Spacer()

                    Button("退出当前账号...", role: .destructive) {
                        confirmLogout = true
                    }
                    .adaptiveGlassButton()
                    .disabled(!store.isLoggedIn)
                }
            }
        }
        .formStyle(.grouped)
        .adaptiveSoftScrollEdge()
        .confirmationDialog("强制全端下线", isPresented: $confirmKickoffAll) {
            Button("确认全端下线", role: .destructive) {
                Task { await store.kickoffAllDevices() }
            }
            Button("取消", role: .cancel) {}
        } message: {
            Text("将吊销当前账号所有已签发 IM Token 并踢下线全部终端，是否继续？")
        }
        .confirmationDialog("退出当前账号", isPresented: $confirmLogout) {
            Button("退出登录", role: .destructive) {
                Task { await store.logout() }
            }
            Button("取消", role: .cancel) {}
        } message: {
            Text("确定退出账号 \(store.userId) 并吊销当前设备 IM Token 吗？")
        }
    }

    private var diagnosticsView: some View {
        Form {
            Section("运行与存储诊断") {
                LabeledContent("客户端架构", value: "SwiftUI 原生 Liquid Glass + Go cheesecore (UDS)")
                LabeledContent("HTTP API", value: store.diagnostics?.apiBaseUrl ?? store.defaults.apiBaseUrl)
                LabeledContent("TCP 网关", value: store.diagnostics?.tcpAddr ?? store.defaults.tcpAddr)
                LabeledContent("设备 ID") {
                    HStack {
                        Text(store.diagnostics?.deviceId ?? store.defaults.deviceId)
                            .font(.system(.caption, design: .monospaced))
                            .textSelection(.enabled)
                        Button {
                            copyText(store.diagnostics?.deviceId ?? store.defaults.deviceId)
                            store.showToast("已复制设备 ID")
                        } label: {
                            Image(systemName: "doc.on.doc")
                        }
                        .buttonStyle(.borderless)
                    }
                }
                LabeledContent("本地数据目录") {
                    HStack {
                        Text(store.diagnostics?.dataDir ?? "-")
                            .font(.system(.caption, design: .monospaced))
                            .lineLimit(1)
                            .truncationMode(.middle)
                            .textSelection(.enabled)
                        Button {
                            if let dir = store.diagnostics?.dataDir {
                                copyText(dir)
                                store.showToast("已复制数据目录路径")
                            }
                        } label: {
                            Image(systemName: "doc.on.doc")
                        }
                        .buttonStyle(.borderless)
                    }
                }
                LabeledContent("SQLite 磁盘占用", value: ByteCountFormatter.string(fromByteCount: store.diagnostics?.sqliteSizeBytes ?? 0, countStyle: .file))
            }
        }
        .formStyle(.grouped)
        .adaptiveSoftScrollEdge()
    }
}
