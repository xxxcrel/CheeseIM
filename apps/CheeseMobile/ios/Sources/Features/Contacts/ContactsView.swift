import SwiftUI

/// 联系人占位与分组列表视图。
public struct ContactsView: View {
    @Bindable var router: AppRouter

    public init(router: AppRouter) {
        self.router = router
    }

    public var body: some View {
        List {
            Section("当前账号") {
                if let identity = router.currentIdentity {
                    VStack(alignment: .leading, spacing: 4) {
                        Text(identity.userID)
                            .font(.headline)
                        Text("环境：\(identity.env) · 设备：\(identity.deviceID)")
                            .font(.caption)
                            .foregroundStyle(CheeseMobileTheme.secondaryInk)
                    }
                    .padding(.vertical, 4)
                }
            }

            Section("联系人与群聊") {
                ContentUnavailableView(
                    "联系人目录待同步",
                    systemImage: "person.2",
                    description: Text("连接服务端后按分组展示好友与已加入群聊")
                )
            }
        }
        .navigationTitle("联系人")
    }
}
