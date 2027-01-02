import SwiftUI
import UIKit

/// CheeseMobile 共享设计令牌（严格对齐 `apps/shared/cheese-ui/src/styles/tokens.css`）。
/// 主强调色为 `#f5b800`，强调色前景文字为 `#181404`。
public enum CheeseMobileTheme {
    // 品牌色令牌
    public static let accentHex = 0xF5B800
    public static let onAccentHex = 0x181404

    public static let accent = Color(hex: accentHex)
    public static let onAccent = Color(hex: onAccentHex)
    public static let accentUI = UIColor(hex: accentHex)
    public static let onAccentUI = UIColor(hex: onAccentHex)

    /// 最小可点击触控区域（pt）。
    public static let minTouchTarget: CGFloat = 44

    /// 浅/深色自适应语义表面与文字颜色。
    public static let canvasBackground = Color(uiColor: UIColor.dynamic(
        light: UIColor(hex: 0xFFFFFF),
        dark: UIColor(hex: 0x0E0E12)
    ))

    public static let sidebarBackground = Color(uiColor: UIColor.dynamic(
        light: UIColor(hex: 0xF5F6F8),
        dark: UIColor(hex: 0x0A0A0D)
    ))

    public static let hairlineBorder = Color(uiColor: UIColor.dynamic(
        light: UIColor(hex: 0xE5E7EB),
        dark: UIColor(hex: 0x26262E)
    ))

    public static let primaryInk = Color(uiColor: UIColor.dynamic(
        light: UIColor(hex: 0x111827),
        dark: UIColor(hex: 0xF3F4F6)
    ))

    public static let secondaryInk = Color(uiColor: UIColor.dynamic(
        light: UIColor(hex: 0x4B5563),
        dark: UIColor(hex: 0x9CA3AF)
    ))

    public static let unreadBadge = Color(uiColor: UIColor(hex: 0xEF4444))
    public static let statusDanger = Color(uiColor: UIColor.dynamic(
        light: UIColor(hex: 0xB91C1C),
        dark: UIColor(hex: 0xF87171)
    ))
    public static let statusWarning = Color(uiColor: UIColor.dynamic(
        light: UIColor(hex: 0xB45309),
        dark: UIColor(hex: 0xFCD34D)
    ))
    public static let statusOK = Color(uiColor: UIColor.dynamic(
        light: UIColor(hex: 0x15803D),
        dark: UIColor(hex: 0x4ADE80)
    ))

    // 消息气泡实色背景（禁用透明玻璃以保障可读性与滚动性能）。
    public static let incomingBubbleUI = UIColor.dynamic(
        light: UIColor(hex: 0xFFFFFF),
        dark: UIColor(hex: 0x1C1C22)
    )
    public static let incomingBubbleBorderUI = UIColor.dynamic(
        light: UIColor(hex: 0xE5E7EB),
        dark: UIColor(hex: 0x2E2E38)
    )
    public static let outgoingBubbleUI = UIColor.dynamic(
        light: UIColor(hex: 0xFFF3C4),
        dark: UIColor(hex: 0x3A2E06)
    )
    public static let outgoingBubbleBorderUI = UIColor.dynamic(
        light: UIColor(hex: 0xE0B84C),
        dark: UIColor(hex: 0x7A5E0B)
    )
    public static let primaryInkUI = UIColor.dynamic(
        light: UIColor(hex: 0x111827),
        dark: UIColor(hex: 0xF3F4F6)
    )
    public static let secondaryInkUI = UIColor.dynamic(
        light: UIColor(hex: 0x4B5563),
        dark: UIColor(hex: 0x9CA3AF)
    )
    public static let composerSolidSurfaceUI = UIColor.dynamic(
        light: UIColor(hex: 0xF4F5F8),
        dark: UIColor(hex: 0x17171C)
    )

    /// 依据系统减少动态效果设置返回动画配置。
    public static func standardAnimation(reduceMotion: Bool) -> Animation? {
        reduceMotion ? nil : .easeInOut(duration: 0.2)
    }
}

public extension Color {
    init(hex: Int, alpha: Double = 1.0) {
        let r = Double((hex >> 16) & 0xFF) / 255.0
        let g = Double((hex >> 8) & 0xFF) / 255.0
        let b = Double(hex & 0xFF) / 255.0
        self.init(.sRGB, red: r, green: g, blue: b, opacity: alpha)
    }
}

public extension UIColor {
    convenience init(hex: Int, alpha: CGFloat = 1.0) {
        let r = CGFloat((hex >> 16) & 0xFF) / 255.0
        let g = CGFloat((hex >> 8) & 0xFF) / 255.0
        let b = CGFloat(hex & 0xFF) / 255.0
        self.init(red: r, green: g, blue: b, alpha: alpha)
    }

    static func dynamic(light: UIColor, dark: UIColor) -> UIColor {
        UIColor { traits in
            traits.userInterfaceStyle == .dark ? dark : light
        }
    }
}

/// 单层玻璃容器修饰器：iOS 26+ 使用系统玻璃材质，低版本或开启减少透明度时优雅降级为实色表面。
public struct CheeseGlassSurfaceModifier: ViewModifier {
    @Environment(\.accessibilityReduceTransparency) private var reduceTransparency
    let cornerRadius: CGFloat

    public init(cornerRadius: CGFloat = 18) {
        self.cornerRadius = cornerRadius
    }

    public func body(content: Content) -> some View {
        if reduceTransparency {
            content
                .background(
                    RoundedRectangle(cornerRadius: cornerRadius, style: .continuous)
                        .fill(CheeseMobileTheme.sidebarBackground)
                )
                .overlay(
                    RoundedRectangle(cornerRadius: cornerRadius, style: .continuous)
                        .stroke(CheeseMobileTheme.hairlineBorder, lineWidth: 1)
                )
        } else {
            content
                .background(
                    RoundedRectangle(cornerRadius: cornerRadius, style: .continuous)
                        .fill(.ultraThinMaterial)
                )
                .overlay(
                    RoundedRectangle(cornerRadius: cornerRadius, style: .continuous)
                        .stroke(CheeseMobileTheme.hairlineBorder.opacity(0.6), lineWidth: 0.75)
                )
        }
    }
}

public extension View {
    /// 应用单层玻璃材质（自动兼容减少透明度）。
    func cheeseGlassSurface(cornerRadius: CGFloat = 18) -> some View {
        modifier(CheeseGlassSurfaceModifier(cornerRadius: cornerRadius))
    }

    /// 保证主要交互元素的最小触控区域 ≥ 44×44 pt。
    func cheeseTouchTarget() -> some View {
        frame(minWidth: CheeseMobileTheme.minTouchTarget, minHeight: CheeseMobileTheme.minTouchTarget)
    }
}
