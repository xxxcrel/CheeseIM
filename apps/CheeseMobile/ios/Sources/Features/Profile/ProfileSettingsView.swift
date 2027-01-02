import SwiftUI

/// 「我的」设置页：账号信息、通知预览控制、本地数据清理与退出登录。
public struct ProfileSettingsView: View {
    @Bindable var router: AppRouter
    @AppStorage("cheeseim.hideNotificationPreview") private var hideNotificationPreview: Bool = true
    @State private var showWipeConfirmation: Bool = false

    public init(router: AppRouter) {
        self.router = router
    }

    public var body: some View {
        Form {
            if let identity = router.currentIdentity {
                Section("账号信息") {
                    LabeledContent("用户 ID", value: identity.userID)
                    LabeledContent("环境", value: identity.env)
                    LabeledContent("设备 ID", value: identity.deviceID)
                    LabeledContent("连接状态", value: router.connectionState.rawValue)
                }
            }

            Section("隐私与通知") {
                Toggle("默认隐藏通知正文预览", isOn: $hideNotificationPreview)
                Text("服务端推送采用通用提示与绑定标识白名单，点击后核对当前账号归属。")
                    .font(.caption)
                    .foregroundStyle(CheeseMobileTheme.secondaryInk)
            }

            Section("本地数据") {
                Button("清除本地历史与附件", role: .destructive) {
                    showWipeConfirmation = true
                }
                .frame(minHeight: CheeseMobileTheme.minTouchTarget)
            }

            Section {
                Button("退出登录", role: .destructive) {
                    Task { await router.signOut() }
                }
                .frame(minHeight: CheeseMobileTheme.minTouchTarget)
            }
        }
        .navigationTitle("我的")
        .confirmationDialog(
            "清除本地历史后，未发送消息与本地附件将无法恢复。",
            isPresented: $showWipeConfirmation,
            titleVisibility: .visible
        ) {
            Button("确认清除并退出", role: .destructive) {
                Task {
                    if let identity = router.currentIdentity {
                        try? router.credentialStore.wipeLocalData(for: identity)
                    }
                    await router.signOut()
                }
            }
            Button("取消", role: .cancel) {}
        }
    }
}
