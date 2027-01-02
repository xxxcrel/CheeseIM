import { useEffect, useState, type ReactNode } from "react";
import { UsersRound } from "lucide-react";
import { useOptionalIMStoreApi } from "../../context/IMStoreContext";
import {
  BotBrandIcon,
  getBotIconMeta,
  isBotUserId,
  resolveBotIconPreset,
  type BotIconPreset,
} from "../../primitives/BotIcons";
import { getAvatarTone, getInitials } from "../../utils/format";

export type AvatarSize = "xs" | "sm" | "md" | "lg" | "xl";

const SIZE_STYLES: Record<AvatarSize, { box: string; icon: number }> = {
  xs: { box: "w-7 h-7 rounded-[8px] text-[11px]", icon: 13 },
  sm: { box: "w-8 h-8 rounded-[9px] text-xs", icon: 15 },
  md: { box: "w-[34px] h-[34px] rounded-[10px] text-xs", icon: 15 },
  lg: { box: "w-9 h-9 rounded-[10px] text-[13px]", icon: 16 },
  xl: { box: "w-14 h-14 rounded-[16px] text-[19px] tracking-tight", icon: 22 },
};

const AVATAR_URL_TTL_MS = 4 * 60 * 1000;
const resolvedMediaCache = new Map<string, { url: string; expiresAt: number }>();
const pendingMediaRequests = new Map<string, Promise<string | null>>();

function useResolvedAvatarSrc(rawSrc?: string): string {
  const storeApi = useOptionalIMStoreApi();
  const trimmed = (rawSrc || "").trim();
  const isMediaRef = trimmed.startsWith("media:");
  const mediaId = isMediaRef ? trimmed.slice("media:".length).trim() : "";

  const [resolvedUrl, setResolvedUrl] = useState<string>(() => {
    if (!trimmed) return "";
    if (!isMediaRef) return trimmed;
    const hit = resolvedMediaCache.get(mediaId);
    return hit && hit.expiresAt > Date.now() ? hit.url : "";
  });

  useEffect(() => {
    if (!trimmed) {
      setResolvedUrl("");
      return;
    }
    if (!isMediaRef) {
      setResolvedUrl(trimmed);
      return;
    }
    if (!mediaId) {
      setResolvedUrl("");
      return;
    }
    const cached = resolvedMediaCache.get(mediaId);
    if (cached && cached.expiresAt > Date.now()) {
      setResolvedUrl(cached.url);
      return;
    }
    const resolver = storeApi?.getState().getMediaDownloadUrl;
    if (!resolver) {
      setResolvedUrl("");
      return;
    }
    let cancelled = false;
    let task = pendingMediaRequests.get(mediaId);
    if (!task) {
      task = resolver(mediaId, "original")
        .then((url) => {
          if (url) {
            resolvedMediaCache.set(mediaId, {
              url,
              expiresAt: Date.now() + AVATAR_URL_TTL_MS,
            });
          }
          return url;
        })
        .catch(() => null)
        .finally(() => {
          pendingMediaRequests.delete(mediaId);
        });
      pendingMediaRequests.set(mediaId, task);
    }
    void task.then((url) => {
      if (!cancelled) {
        setResolvedUrl(url || "");
      }
    });
    return () => {
      cancelled = true;
    };
  }, [trimmed, isMediaRef, mediaId, storeApi]);

  return resolvedUrl;
}

export interface AvatarProps {
  /** 用于确定性着色的种子（通常为 userId / groupId / conversationId） */
  seed: string;
  /** 用于提取头像缩写字符的文本（通常为昵称或手机号） */
  label?: string;
  /** 头像图片 URL 或 media:{mediaId} 引用（支持自动解析签名下载链接，加载失败回退缩写） */
  src?: string;
  size?: AvatarSize;
  kind?: "user" | "group" | "bot";
  /** 显式指定内置 Bot 品牌图标预设（可选；未指定时按 seed/label/botSource 自动识别） */
  botPreset?: BotIconPreset;
  /** CI / Webhook 来源标识，用于匹配 GitHub / GitLab / Jenkins 等内置图标 */
  botSource?: string;
  /** 空态兜底图标（当 seed 与 label 均为空时展示） */
  emptyIcon?: ReactNode;
  /** 是否显示外圈描边环（用于登录卡片头像预览等强调位） */
  ring?: boolean;
  className?: string;
}

/**
 * 统一头像原语：优先渲染真实头像图片（自动解析 media: 对象存储引用），
 * 缺失或加载失败时平滑回退到低饱和度确定性色板缩写或群聊图标。
 */
export function Avatar({
  seed,
  label,
  src,
  size = "lg",
  kind = "user",
  botPreset,
  botSource,
  emptyIcon,
  ring = false,
  className = "",
}: AvatarProps) {
  const effectiveLabel = (label ?? seed).trim();
  const hasIdentity = Boolean(seed.trim() || effectiveLabel);
  const isBot =
    kind === "bot" || (kind === "user" && (Boolean(botPreset) || Boolean(botSource) || isBotUserId(seed)));
  const resolvedBotPreset = isBot
    ? botPreset ??
      resolveBotIconPreset({
        userId: seed,
        displayName: effectiveLabel,
        source: botSource,
      })
    : null;
  const botMeta = resolvedBotPreset ? getBotIconMeta(resolvedBotPreset) : null;
  const tone = getAvatarTone(seed.trim() || effectiveLabel || "CheeseIM");
  const spec = SIZE_STYLES[size];
  const resolvedSrc = useResolvedAvatarSrc(src);
  const [imgBroken, setImgBroken] = useState(false);

  useEffect(() => {
    setImgBroken(false);
  }, [resolvedSrc]);

  const showImage = Boolean(resolvedSrc && !imgBroken);

  return (
    <div
      className={`${spec.box} shrink-0 overflow-hidden flex items-center justify-center font-semibold select-none transition-colors ${className}`}
      style={{
        background: showImage
          ? "var(--bg-surface)"
          : botMeta
            ? botMeta.bg
            : hasIdentity
              ? tone.bg
              : "var(--bg-surface)",
        color: botMeta
          ? botMeta.fg
          : hasIdentity
            ? tone.fg
            : "var(--ink-tertiary)",
        border: !showImage && botMeta ? `1px solid ${botMeta.border}` : undefined,
        boxShadow: ring
          ? "0 0 0 4px var(--bg-canvas), 0 0 0 5px var(--border-hairline)"
          : undefined,
      }}
    >
      {showImage ? (
        <img
          src={resolvedSrc}
          alt={effectiveLabel || "头像"}
          className="w-full h-full object-cover block"
          onError={() => setImgBroken(true)}
        />
      ) : kind === "group" ? (
        <UsersRound size={spec.icon} />
      ) : resolvedBotPreset ? (
        <BotBrandIcon preset={resolvedBotPreset} size={spec.icon + 1} />
      ) : hasIdentity ? (
        getInitials(effectiveLabel)
      ) : (
        emptyIcon ?? null
      )}
    </div>
  );
}
