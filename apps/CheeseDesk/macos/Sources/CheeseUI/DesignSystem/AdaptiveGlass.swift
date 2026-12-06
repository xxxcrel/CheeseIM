import SwiftUI
import CheeseCoreClient

/// 根据用户偏好解析 SwiftUI ColorScheme（system 返回 nil 以跟随 macOS 外观）。
public func resolvedColorScheme(for theme: String) -> ColorScheme? {
    switch theme {
    case "dark": return .dark
    case "light": return .light
    default: return nil
    }
}

/// 根据字号偏好返回消息正文字号。
public func messageFontSize(for pref: String) -> CGFloat {
    switch pref {
    case "sm": return 12.5
    case "lg": return 15.0
    default: return 13.5
    }
}

/// 自适应 macOS 26 原生 Liquid Glass 修饰器；macOS 14/15 自动降级为系统 Material。
public struct AdaptiveGlassModifier<S: InsettableShape>: ViewModifier {
    let shape: S
    let interactive: Bool
    let tint: Color?

    public init(shape: S, interactive: Bool = false, tint: Color? = nil) {
        self.shape = shape
        self.interactive = interactive
        self.tint = tint
    }

    public func body(content: Content) -> some View {
        if #available(macOS 26.0, *) {
            content.glassEffect(makeGlass(), in: shape)
        } else {
            content
                .background(.ultraThinMaterial, in: shape)
                .overlay(
                    shape.strokeBorder(.white.opacity(0.16), lineWidth: 0.75)
                )
        }
    }

    @available(macOS 26.0, *)
    private func makeGlass() -> Glass {
        var g = Glass.regular
        if let tint {
            g = g.tint(tint)
        }
        if interactive {
            g = g.interactive()
        }
        return g
    }
}

public extension View {
    /// 统一挂载 macOS 26 原生 `.glassEffect()`，低版本自动降级为 `.ultraThinMaterial`。
    func adaptiveGlass<S: InsettableShape>(
        in shape: S,
        interactive: Bool = false,
        tint: Color? = nil
    ) -> some View {
        modifier(AdaptiveGlassModifier(shape: shape, interactive: interactive, tint: tint))
    }

    /// 兼容版本包装的原生玻璃容器（macOS 26+ 使用 GlassEffectContainer 驱动相邻玻璃元素融合折射）。
    @ViewBuilder
    func adaptiveGlassContainer(spacing: CGFloat = 12) -> some View {
        if #available(macOS 26.0, *) {
            GlassEffectContainer(spacing: spacing) {
                self
            }
        } else {
            self
        }
    }

    /// macOS 26+ 原生液态玻璃次级按钮样式，低版本回退为 `.bordered`。
    @ViewBuilder
    func adaptiveGlassButton() -> some View {
        if #available(macOS 26.0, *) {
            self.buttonStyle(.glass)
        } else {
            self.buttonStyle(.bordered)
        }
    }

    /// macOS 26+ 原生液态玻璃强调按钮样式，低版本回退为 `.borderedProminent`。
    @ViewBuilder
    func adaptiveGlassProminentButton() -> some View {
        if #available(macOS 26.0, *) {
            self.buttonStyle(.glassProminent)
        } else {
            self.buttonStyle(.borderedProminent)
        }
    }

    /// macOS 26+ 滚动边缘柔和羽化，令消息内容平滑融入上下方液态玻璃工具栏与输入栏。
    @ViewBuilder
    func adaptiveSoftScrollEdge() -> some View {
        if #available(macOS 26.0, *) {
            self.scrollEdgeEffectStyle(.soft, for: .all)
        } else {
            self
        }
    }
}

/// 液态玻璃滑动胶囊切换器的单个选项描述。
public struct GlassTabOption<Value: Hashable & Sendable>: Identifiable {
    public var id: Value { value }
    public let value: Value
    public let title: String
    public let systemImage: String?
    public let badge: Int

    public init(value: Value, title: String, systemImage: String? = nil, badge: Int = 0) {
        self.value = value
        self.title = title
        self.systemImage = systemImage
        self.badge = badge
    }
}

/// macOS 26 原生 Liquid Glass 液态滑动胶囊 Tab 切换器（替代旧式 NSSegmentedControl）。
public struct LiquidGlassSegmentedControl<Value: Hashable & Sendable>: View {
    public let options: [GlassTabOption<Value>]
    @Binding public var selection: Value
    public let iconOnly: Bool
    public let compact: Bool

    @Namespace private var glassNS

    public init(
        options: [GlassTabOption<Value>],
        selection: Binding<Value>,
        iconOnly: Bool = false,
        compact: Bool = false
    ) {
        self.options = options
        self._selection = selection
        self.iconOnly = iconOnly
        self.compact = compact
    }

    public var body: some View {
        let itemHeight: CGFloat = compact ? 26 : 32
        HStack(spacing: 2) {
            ForEach(options) { option in
                let isSelected = option.value == selection
                Button {
                    withAnimation(.spring(response: 0.28, dampingFraction: 0.82)) {
                        selection = option.value
                    }
                } label: {
                    Color.clear
                        .frame(maxWidth: .infinity)
                        .frame(height: itemHeight)
                        .overlay {
                            HStack(spacing: 4) {
                                if let systemImage = option.systemImage {
                                    Image(systemName: systemImage)
                                        .font(.system(size: compact ? 12 : 14, weight: isSelected ? .semibold : .medium))
                                }
                                if !iconOnly || option.systemImage == nil {
                                    Text(option.title)
                                        .font(.system(size: compact ? 11.5 : 12.5, weight: isSelected ? .semibold : .medium))
                                        .lineLimit(1)
                                }
                                if option.badge > 0 {
                                    Text(option.badge > 99 ? "99+" : "\(option.badge)")
                                        .font(.system(size: 9.5, weight: .bold).monospacedDigit())
                                        .foregroundStyle(.white)
                                        .padding(.horizontal, 4.5)
                                        .padding(.vertical, 1)
                                        .background(Color.red, in: Capsule())
                                }
                            }
                            .foregroundStyle(isSelected ? Color.primary : Color.primary.opacity(0.68))
                            .padding(.horizontal, compact ? 6 : 8)
                        }
                        .background {
                            if isSelected {
                                activeGlassPill
                            }
                        }
                        .contentShape(Capsule())
                }
                .buttonStyle(.plain)
                .help(option.title)
            }
        }
        .padding(3)
        .fixedSize(horizontal: false, vertical: true)
        .background(
            Capsule()
                .fill(.primary.opacity(0.08))
                .overlay(Capsule().strokeBorder(.primary.opacity(0.10), lineWidth: 0.5))
        )
    }

    @ViewBuilder
    private var activeGlassPill: some View {
        if #available(macOS 26.0, *) {
            Capsule()
                .fill(Color.cheeseAccent.opacity(0.24))
                .glassEffect(.regular, in: Capsule())
                .matchedGeometryEffect(id: "active-glass-pill", in: glassNS)
        } else {
            Capsule()
                .fill(.regularMaterial)
                .overlay(Capsule().strokeBorder(Color.cheeseAccent.opacity(0.35), lineWidth: 0.75))
                .shadow(color: .black.opacity(0.10), radius: 3, y: 1)
                .matchedGeometryEffect(id: "active-glass-pill", in: glassNS)
        }
    }
}

/// 按标识稳定生成渐变圆角头像，与 CheeseDesk 视觉识别保持一致。
public struct DeskAvatarView: View {
    public let seed: String
    public let label: String
    public let isGroup: Bool
    public let size: CGFloat

    public init(seed: String, label: String, isGroup: Bool = false, size: CGFloat = 38) {
        self.seed = seed
        self.label = label
        self.isGroup = isGroup
        self.size = size
    }

    public var body: some View {
        let colors = isGroup ? [Color.cyan, Color.indigo] : gradientColors(for: seed)
        ZStack {
            RoundedRectangle(cornerRadius: size * 0.32, style: .continuous)
                .fill(LinearGradient(colors: colors, startPoint: .topLeading, endPoint: .bottomTrailing))
            if isGroup {
                Image(systemName: "person.3.fill")
                    .font(.system(size: size * 0.36, weight: .semibold))
                    .foregroundStyle(.white)
            } else {
                Text(String(label.suffix(2)).uppercased())
                    .font(.system(size: size * 0.34, weight: .bold, design: .rounded))
                    .foregroundStyle(.white)
            }
        }
        .frame(width: size, height: size)
        .shadow(color: colors[0].opacity(0.28), radius: 4, y: 2)
    }

    private func gradientColors(for key: String) -> [Color] {
        let palettes: [[Color]] = [
            [.orange, .pink],
            [.blue, .cyan],
            [.indigo, .purple],
            [.mint, .teal],
            [.amber, .orange],
            [.pink, .purple]
        ]
        var hash = 0
        for scalar in key.unicodeScalars {
            hash = (hash &* 31) &+ Int(scalar.value)
        }
        return palettes[abs(hash) % palettes.count]
    }
}

public extension Color {
    static let amber = Color(red: 0.96, green: 0.72, blue: 0.25)
    static let cheeseAccent = Color(red: 0.95, green: 0.66, blue: 0.14)
}

/// 跨平台剪贴板复制回调环境键（由 macOS 宿主注入 NSPasteboard 实现，保持 CheeseUI 零 AppKit 依赖）。
private struct CopyTextActionKey: EnvironmentKey {
    static let defaultValue: @MainActor @Sendable (String) -> Void = { _ in }
}

private struct OpenPopoutActionKey: EnvironmentKey {
    static let defaultValue: @MainActor @Sendable (String, String) -> Void = { _, _ in }
}

public extension EnvironmentValues {
    var copyTextAction: @MainActor @Sendable (String) -> Void {
        get { self[CopyTextActionKey.self] }
        set { self[CopyTextActionKey.self] = newValue }
    }

    var openPopoutAction: @MainActor @Sendable (String, String) -> Void {
        get { self[OpenPopoutActionKey.self] }
        set { self[OpenPopoutActionKey.self] = newValue }
    }
}
