# CheeseMobile

CheeseIM 原生移动端工程。架构约束与验收基线见 [CheeseMobile 原生移动端架构设计](../../docs/CheeseMobile-Architecture.md)。

## 目录结构

```text
apps/CheeseMobile/
├── README.md
└── ios/
    ├── project.yml                                    # XcodeGen 工程描述（iOS 18.0+，引用 ../../../sdks/swift）
    └── Sources/
        ├── App/CheeseMobileApp.swift                  # 应用入口与三标签根容器
        ├── Auth/KeychainCredentialStore.swift         # Keychain 凭据、离线授权校验与账号目录隔离
        ├── Design/CheeseMobileTheme.swift             # 共享 Cheese Amber 令牌（#f5b800 / #181404）与材质降级
        ├── Navigation/AppRouter.swift                 # 独立 NavigationStack 路由与通知归属校验
        └── Features/
            ├── Auth/LoginView.swift                   # 登录与重新认证页面
            ├── Conversations/ConversationListView.swift
            ├── Chat/ChatTimelineViewController.swift  # UIKit DiffableDataSource、锚点恢复与 200 条窗口裁剪
            ├── Chat/ChatComposerView.swift            # UITextView 多行自适应与 IME 组合态保护
            ├── Chat/ChatScreen.swift
            ├── Contacts/ContactsView.swift
            └── Profile/ProfileSettingsView.swift
```

## 依赖关系

- Swift Package：`sdks/swift`（`CheeseIMSDK`），通过 `MobileCoreBridge` 协议解耦 `CheeseIMCore.xcframework` 与离线测试实现 `InMemoryMobileBridge`。
- Go 移动端核心：`sdks/mobile`（SQLite 存储与 `gomobile` 薄绑定），产物接入方式见 `sdks/mobile/README.md`。
- 设计令牌：`apps/shared/cheese-ui/src/styles/tokens.css`。

## 本地构建与验证

```bash
# Swift SDK 离线单元测试
cd sdks/swift && swift test

# 使用 XcodeGen 生成 iOS 工程（需本地安装 xcodegen）
cd apps/CheeseMobile/ios && xcodegen generate
```

## 验证状态

- **已通过（离线）**：
  - `cd sdks/swift && swift test`（8/8 通过，覆盖 R07 切号隔离、R10 强退旧代际静音、R12 `intentID` 幂等与载荷冲突拒绝、R13 离线有效/过期/已退出解锁及错误账号拦截、R20 并发关闭与 100 次生命周期回归）。
  - `swiftc -typecheck -target arm64-apple-ios18.0-simulator -swift-version 6`（`CheeseIMSDK` 与 `apps/CheeseMobile/ios/Sources/**/*.swift` 零语法/类型错误）。
- **待验证**：真机 / 模拟器 `CheeseIMCore.xcframework` 绑定联调、真实网关 TLS 与代签登录（R14）、APNs 令牌登记/轮换/解绑与跨账号通知隔离（R15）、大图分片上传恢复（R19）以及 1 万会话 / 100 万消息性能预算测量。
