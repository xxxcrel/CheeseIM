/**
 * Cheese Amber 核心色值常量（与 src/styles/tokens.css 保持一致，供 Canvas/JS 运行时复用）。
 */
export const CHEESE_AMBER_TOKENS = {
  accent: "#f5b800",
  dark: {
    accent: "#f5b800",
    accentHover: "#ffc71f",
    accentSoft: "rgba(245, 184, 0, 0.14)",
    accentRing: "rgba(245, 184, 0, 0.30)",
    selectionBg: "rgba(245, 184, 0, 0.12)",
    selectionBorder: "rgba(245, 184, 0, 0.42)",
    selectionInk: "#fde047",
    inkOnAccent: "#181404",
    bubbleOutBg: "rgba(245, 184, 0, 0.14)",
    bubbleOutBorder: "rgba(245, 184, 0, 0.40)",
    bubbleOutInk: "#fefce8",
    statusRead: "#f5b800",
  },
  light: {
    accent: "#f5b800",
    accentHover: "#e5ac00",
    accentSoft: "rgba(245, 184, 0, 0.14)",
    accentRing: "rgba(180, 83, 9, 0.24)",
    selectionBg: "rgba(245, 184, 0, 0.12)",
    selectionBorder: "rgba(180, 83, 9, 0.38)",
    selectionInk: "#b45309",
    inkOnAccent: "#181404",
    bubbleOutBg: "rgba(245, 184, 0, 0.15)",
    bubbleOutBorder: "rgba(180, 83, 9, 0.32)",
    bubbleOutInk: "#1c1917",
    statusRead: "#b45309",
  },
} as const;

export {
  InspectorSection,
  SurfaceCard,
  SyncWatermarkCard,
  type InspectorSectionProps,
  type SurfaceCardProps,
  type SyncWatermarkCardProps,
  type SyncWatermarkItem,
} from "./InspectorPrimitives";

export {
  BUILTIN_BOT_ICON_PRESETS,
  BotBrandAvatar,
  BotBrandIcon,
  getBotIconMeta,
  isAgentBot,
  isBotUserId,
  isOwnedBotUserId,
  resolveBotIconPreset,
  type BotBrandAvatarProps,
  type BotBrandIconProps,
  type BotIconMeta,
  type BotIconPreset,
} from "./BotIcons";

export { EMOJI_GROUPS, type EmojiGroup } from "./EmojiCatalog";

export { UnreadBadge, type UnreadBadgeProps } from "./UnreadBadge";

export { formatStructuredMessagePreview } from "./StructuredPreview";

export {
  AgentMarkdown,
  collectSupersededAgentTaskMsgIds,
  parseFileLinkTarget,
  type AgentMarkdownProps,
  type FileLinkTarget,
} from "./AgentMarkdown";

export {
  AgentChangesSummaryBar,
  AgentStepsDisclosure,
  type AgentChangesSummaryBarProps,
  type AgentFileChange,
  type AgentStepItem,
  type AgentStepKind,
  type AgentStepsDisclosureProps,
} from "./AgentActivityBars";
