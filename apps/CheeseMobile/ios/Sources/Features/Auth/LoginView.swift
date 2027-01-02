import CheeseIMSDK
import SwiftUI

/// 登录与重新认证入口。
/// 未验证身份、离线授权过期或被强退时应用保持锁定，仅展示本页。
public struct LoginView: View {
    @Bindable var router: AppRouter
    @State private var userID: String = ""
    @State private var env: String = "dev"
    @State private var token: String = ""
    @State private var isSubmitting: Bool = false

    public init(router: AppRouter) {
        self.router = router
    }

    public var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 20) {
                    VStack(alignment: .leading, spacing: 6) {
                        Text("CheeseIM")
                            .font(.largeTitle.bold())
                            .foregroundStyle(CheeseMobileTheme.primaryInk)
                        Text("使用业务后端代签的会话凭证登录")
                            .font(.subheadline)
                            .foregroundStyle(CheeseMobileTheme.secondaryInk)
                    }
                    .padding(.top, 28)

                    VStack(spacing: 14) {
                        TextField("环境标识（如 dev / prod）", text: $env)
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()
                            .padding(12)
                            .background(CheeseMobileTheme.sidebarBackground)
                            .clipShape(RoundedRectangle(cornerRadius: 12, style: .continuous))

                        TextField("用户 ID", text: $userID)
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()
                            .padding(12)
                            .background(CheeseMobileTheme.sidebarBackground)
                            .clipShape(RoundedRectangle(cornerRadius: 12, style: .continuous))

                        SecureField("业务代签 IM 凭证", text: $token)
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()
                            .padding(12)
                            .background(CheeseMobileTheme.sidebarBackground)
                            .clipShape(RoundedRectangle(cornerRadius: 12, style: .continuous))
                    }

                    if let errorMessage = router.activeErrorMessage {
                        Label(errorMessage, systemImage: "exclamationmark.triangle.fill")
                            .font(.footnote)
                            .foregroundStyle(CheeseMobileTheme.statusDanger)
                            .accessibilityLabel("错误提示：\(errorMessage)")
                    }

                    Button {
                        Task { await submitLogin() }
                    } label: {
                        HStack {
                            Spacer()
                            if isSubmitting {
                                ProgressView()
                                    .tint(CheeseMobileTheme.onAccent)
                            } else {
                                Text("登录")
                                    .font(.headline)
                                    .foregroundStyle(CheeseMobileTheme.onAccent)
                            }
                            Spacer()
                        }
                        .frame(minHeight: CheeseMobileTheme.minTouchTarget)
                        .background(CheeseMobileTheme.accent)
                        .clipShape(RoundedRectangle(cornerRadius: 12, style: .continuous))
                    }
                    .disabled(isSubmitting || userID.trimmingCharacters(in: .whitespaces).isEmpty || token.isEmpty)
                    .accessibilityHint("提交凭证并解锁本地账号库")
                }
                .padding(.horizontal, 20)
            }
            .background(CheeseMobileTheme.canvasBackground)
            .navigationTitle("登录")
            .navigationBarTitleDisplayMode(.inline)
        }
    }

    private func submitLogin() async {
        isSubmitting = true
        defer { isSubmitting = false }
        let trimmedUser = userID.trimmingCharacters(in: .whitespacesAndNewlines)
        let deviceID = "ios-\(UIDevice.current.identifierForVendor?.uuidString.prefix(12) ?? "sim")"
        let identity = VerifiedIdentity(
            env: env.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? "dev" : env,
            appID: "cheeseim",
            userID: trimmedUser,
            deviceID: String(deviceID),
            platformID: 1,
            offlineAuthorizedUntil: Date().addingTimeInterval(24 * 3600),
            isLoggedOut: false,
            sessionEpoch: 1
        )
        await router.signIn(identity: identity, token: token)
    }
}
