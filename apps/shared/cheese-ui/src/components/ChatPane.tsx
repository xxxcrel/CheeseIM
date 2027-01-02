import { useEffect, useMemo, useRef, useState } from "react";
import { useVirtualizer } from "@tanstack/react-virtual";
import {
  AlertCircle,
  Check,
  CheckCheck,
  Clock,
  Copy,
  CornerUpLeft,
  ExternalLink,
  Loader2,
  MessageSquare,
  PanelRight,
  Search,
  Trash2,
  Undo2,
  Users,
} from "lucide-react";
import {
  formatErrorDisplay,
  normalizeAppLocale,
  resolveErrorMessage,
} from "../../../i18n/errors/index";
import { resolvePreviewText } from "../../../i18n/preview/index";
import { useIMPlatform, useIMStore } from "../context/IMStoreContext";
import {
  AgentStepsDisclosure,
} from "../primitives/AgentActivityBars";
import {
  AgentMarkdown,
  collectSupersededAgentTaskMsgIds,
  type FileLinkTarget,
} from "../primitives/AgentMarkdown";
import { isBotUserId } from "../primitives/BotIcons";
import {
  ContentType,
  isAgentThreadConversation,
  type AgentDiffSummary,
  type AgentPermissionMode,
  type MessageRecord,
} from "../types/im";
import {
  formatDateDivider,
  formatMessageTime,
  isSameCalendarDay,
  resolveEffectiveTheme,
} from "../utils/format";
import {
  extractTrustedDevLinks,
  parseDevShareMessage,
} from "../utils/devShareCards";
import { formatMediaPreview, parseAttachmentPayload } from "../utils/media";
import { resolveMessagePreview } from "../utils/preview";
import { ChatComposer, type MentionCandidate } from "./ChatComposer";
import { DevLinkCardList, DevShareCard } from "./DevShareCard";
import { MediaMessageBubble } from "./MediaMessageBubble";
import { StageBackdrop } from "./StageBackdrop";
import { Avatar } from "./ui/Avatar";
import {
  AdaptiveButton,
  AdaptiveButtonGroup,
  AdaptiveCard,
  type AdaptiveActionItem,
} from "./ui/glass/AdaptiveControls";

type TimelineRow =
  | { type: "date"; key: string; label: string }
  | {
      type: "message";
      key: string;
      msg: MessageRecord;
      isSelf: boolean;
      groupedWithPrev: boolean;
      groupedWithNext: boolean;
    };

function computeBubbleRadius(
  isSelf: boolean,
  groupedWithPrev: boolean,
  groupedWithNext: boolean,
): string {
  const r = "14px";
  const tip = "4px";
  const mid = "6px";
  if (isSelf) {
    const tr = groupedWithPrev ? mid : tip;
    const br = groupedWithNext ? mid : r;
    return `${r} ${tr} ${br} ${r}`;
  }
  const tl = groupedWithPrev ? mid : tip;
  const bl = groupedWithNext ? mid : r;
  return `${tl} ${r} ${r} ${bl}`;
}

function DeliveryBadge({
  state,
  locale,
  failedTitle,
}: {
  state: MessageRecord["deliveryState"];
  locale: "zh-CN" | "en-US";
  failedTitle?: string;
}) {
  const isEn = locale === "en-US";
  switch (state) {
    case "failed":
      return (
        <span
          title={failedTitle || (isEn ? "Failed to send" : "发送失败")}
          aria-label={failedTitle || (isEn ? "Failed to send" : "发送失败")}
          className="inline-flex items-center"
          style={{ color: "var(--status-danger)" }}
        >
          <AlertCircle size={14} strokeWidth={2.2} />
        </span>
      );
    case "sending":
      return (
        <span
          title={isEn ? "Sending" : "发送中"}
          aria-label={isEn ? "Sending" : "发送中"}
          className="inline-flex items-center"
          style={{ color: "var(--ink-tertiary)" }}
        >
          <Clock size={13} strokeWidth={2} />
        </span>
      );
    case "read":
      return (
        <span
          title={isEn ? "Read" : "对方已读"}
          aria-label={isEn ? "Read" : "对方已读"}
          className="inline-flex items-center"
          style={{ color: "var(--status-read)" }}
        >
          <CheckCheck size={15} strokeWidth={2.5} />
        </span>
      );
    case "delivered":
      return (
        <span
          title={isEn ? "Delivered" : "已送达"}
          aria-label={isEn ? "Delivered" : "已送达"}
          className="inline-flex items-center"
          style={{ color: "var(--ink-secondary)" }}
        >
          <CheckCheck size={15} strokeWidth={2.2} />
        </span>
      );
    case "broker_accepted":
      return (
        <span
          title={isEn ? "Accepted" : "已受理"}
          aria-label={isEn ? "Accepted" : "已受理"}
          className="inline-flex items-center"
          style={{ color: "var(--ink-tertiary)" }}
        >
          <Check size={14} strokeWidth={2.2} />
        </span>
      );
    case "sent":
    case "committed":
    default:
      return (
        <span
          title={isEn ? "Sent" : "已发送"}
          aria-label={isEn ? "Sent" : "已发送"}
          className="inline-flex items-center"
          style={{ color: "var(--ink-tertiary)" }}
        >
          <Check size={14} strokeWidth={2.2} />
        </span>
      );
  }
}

function resolveFailedMessageReason(
  msg: MessageRecord,
  failedMessageErrors: Record<string, import("../../../i18n/errors/index").StructuredErrorInfo> | undefined,
  locale: "zh-CN" | "en-US",
): string {
  const errInfo =
    (msg.clientMsgId ? failedMessageErrors?.[msg.clientMsgId] : undefined) ??
    (msg.serverMsgId ? failedMessageErrors?.[msg.serverMsgId] : undefined) ??
    failedMessageErrors?.[msg.localId];
  if (errInfo) {
    return formatErrorDisplay(locale, errInfo);
  }
  if ((msg.errorCode && msg.errorCode > 0) || (msg.errorReason && msg.errorReason.trim())) {
    return formatErrorDisplay(locale, {
      code: msg.errorCode,
      trustedMessage: msg.errorReason?.trim() || undefined,
      kind: msg.errorCode && msg.errorCode > 0 ? "platform" : "unknown",
      fallbackKey: "FAILED_MESSAGE_GENERIC",
    });
  }
  return resolveErrorMessage(locale, {
    fallbackKey: "FAILED_MESSAGE_GENERIC",
  });
}

export interface ChatPaneProps {
  /** 独立小窗模式（如桌面端 Popout 窗口），隐藏右侧详情与全局搜索入口 */
  popoutMode?: boolean;
}

/**
 * 会话主画布：负责顶栏状态、虚拟化消息时间轴与消息快捷操作；
 * 底部输入、表情包与附件扩展交由 ChatComposer 独立承担。
 */
export function ChatPane({ popoutMode = false }: ChatPaneProps) {
  const platform = useIMPlatform();
  const session = useIMStore((s) => s.session);
  const conversations = useIMStore((s) => s.conversations);
  const activeConversationId = useIMStore((s) => s.activeConversationId);
  const activeMessages = useIMStore((s) => s.activeMessages);
  const loadingMessages = useIMStore((s) => s.loadingMessages);
  const loadingOlder = useIMStore((s) => s.loadingOlder);
  const hasMoreOlder = useIMStore((s) => s.hasMoreOlder);
  const typingByConv = useIMStore((s) => s.typingByConv);
  const draftsByConv = useIMStore((s) => s.draftsByConv);
  const replyTarget = useIMStore((s) => s.replyTarget);
  const inspectorOpen = useIMStore((s) => s.inspectorOpen);
  const preferences = useIMStore((s) => s.preferences);
  const roster = useIMStore((s) => s.roster);
  const userAvatars = useIMStore((s) => s.userAvatars);
  const failedMessageErrors = useIMStore((s) => s.failedMessageErrors);
  const agentThreads = useIMStore((s) => s.agentThreads);
  const liveAgentTurns = useIMStore((s) => s.liveAgentTurns);
  const agentEngines = useIMStore((s) => s.agentEngines);
  const updateAgentThread = useIMStore((s) => s.updateAgentThread);
  const resetAgentThread = useIMStore((s) => s.resetAgentThread);
  const resolveAgentPermission = useIMStore((s) => s.resolveAgentPermission);
  const reviewThreadDiff = useIMStore((s) => s.reviewThreadDiff);
  const commitThreadWorktree = useIMStore((s) => s.commitThreadWorktree);
  const mergeThreadWorktree = useIMStore((s) => s.mergeThreadWorktree);
  const cleanupThreadWorktree = useIMStore((s) => s.cleanupThreadWorktree);
  const locale = normalizeAppLocale(preferences.locale);

  const setInspectorOpen = useIMStore((s) => s.setInspectorOpen);
  const setSearchOpen = useIMStore((s) => s.setSearchOpen);
  const setNavTab = useIMStore((s) => s.setNavTab);
  const setDraft = useIMStore((s) => s.setDraft);
  const setReplyTarget = useIMStore((s) => s.setReplyTarget);
  const sendText = useIMStore((s) => s.sendText);
  const sendMediaFile = useIMStore((s) => s.sendMediaFile);
  const getMediaDownloadUrl = useIMStore((s) => s.getMediaDownloadUrl);
  const batchResolveMediaUrls = useIMStore((s) => s.batchResolveMediaUrls);
  const revokeMessage = useIMStore((s) => s.revokeMessage);
  const deleteConversation = useIMStore((s) => s.deleteConversation);
  const loadOlderMessages = useIMStore((s) => s.loadOlderMessages);
  const listGroupMembers = useIMStore((s) => s.listGroupMembers);
  const sendTyping = useIMStore((s) => s.sendTyping);
  const showToast = useIMStore((s) => s.showToast);

  const [copiedId, setCopiedId] = useState<string | null>(null);
  const [hoveredMsgId, setHoveredMsgId] = useState<string | null>(null);
  const [composerFocusTick, setComposerFocusTick] = useState(0);
  const [thumbUrlsByMediaId, setThumbUrlsByMediaId] = useState<Record<string, string>>({});
  const requestedThumbIdsRef = useRef<Set<string>>(new Set());
  const [mentionCandidates, setMentionCandidates] = useState<MentionCandidate[]>([]);
  const [diffDrawer, setDiffDrawer] = useState<AgentDiffSummary | null>(null);

  const activeConv = useMemo(
    () => conversations.find((c) => c.conversationId === activeConversationId) ?? null,
    [conversations, activeConversationId],
  );

  useEffect(() => {
    if (!activeConv || activeConv.kind !== "group" || !listGroupMembers) {
      setMentionCandidates([]);
      return;
    }
    let cancelled = false;
    void listGroupMembers(activeConv.targetId)
      .then((members) => {
        if (cancelled) return;
        const list: MentionCandidate[] = (members ?? [])
          .filter((m) => m.userId !== session?.userId)
          .map((m) => ({
            userId: m.userId,
            displayName: m.displayName || m.userNickname || m.userId,
            isBot: isBotUserId(m.userId),
          }))
          .sort((a, b) => Number(Boolean(b.isBot)) - Number(Boolean(a.isBot)));
        setMentionCandidates(list);
      })
      .catch(() => {
        if (!cancelled) setMentionCandidates([]);
      });
    return () => {
      cancelled = true;
    };
  }, [activeConv?.conversationId, activeConv?.kind, activeConv?.targetId, listGroupMembers, session?.userId]);

  const activeAgentTasks = useMemo(() => {
    const byTask = new Map<
      string,
      { taskId: string; title: string; stage: string; status: string; version: number }
    >();
    for (const msg of activeMessages) {
      if (msg.revoked || msg.contentType !== ContentType.TEXT) continue;
      const parsed = parseDevShareMessage(msg.text);
      if (!parsed || parsed.kind !== "card" || !parsed.taskId || !parsed.status) continue;
      const ver = parsed.version ?? 0;
      const prev = byTask.get(parsed.taskId);
      if (!prev || ver >= prev.version) {
        byTask.set(parsed.taskId, {
          taskId: parsed.taskId,
          title: parsed.title,
          stage: parsed.stage || parsed.status,
          status: parsed.status,
          version: ver,
        });
      }
    }
    return Array.from(byTask.values()).filter(
      (t) => t.status === "running" || t.status === "waiting_approval",
    );
  }, [activeMessages]);

  const supersededAgentMsgIds = useMemo(
    () =>
      collectSupersededAgentTaskMsgIds(
        activeMessages.map((m) => ({
          id: m.localId,
          text: m.text,
          revoked: m.revoked,
        })),
      ),
    [activeMessages],
  );

  const visibleMessages = useMemo(
    () => activeMessages.filter((m) => !supersededAgentMsgIds.has(m.localId)),
    [activeMessages, supersededAgentMsgIds],
  );

  const rows = useMemo<TimelineRow[]>(() => {
    const out: TimelineRow[] = [];
    for (let i = 0; i < visibleMessages.length; i++) {
      const msg = visibleMessages[i];
      const prevMsg = i > 0 ? visibleMessages[i - 1] : null;
      const nextMsg = i + 1 < visibleMessages.length ? visibleMessages[i + 1] : null;

      if (!prevMsg || !isSameCalendarDay(prevMsg.sendTime, msg.sendTime)) {
        out.push({
          type: "date",
          key: `date-${msg.sendTime}-${msg.localId}`,
          label: formatDateDivider(msg.sendTime),
        });
      }

      const groupedWithPrev =
        prevMsg !== null &&
        !prevMsg.revoked &&
        !msg.revoked &&
        prevMsg.senderId === msg.senderId &&
        isSameCalendarDay(prevMsg.sendTime, msg.sendTime) &&
        msg.sendTime - prevMsg.sendTime < 3 * 60 * 1000;

      const groupedWithNext =
        nextMsg !== null &&
        !nextMsg.revoked &&
        !msg.revoked &&
        nextMsg.senderId === msg.senderId &&
        isSameCalendarDay(msg.sendTime, nextMsg.sendTime) &&
        nextMsg.sendTime - msg.sendTime < 3 * 60 * 1000;

      out.push({
        type: "message",
        key: msg.localId,
        msg,
        isSelf: msg.senderId === session?.userId,
        groupedWithPrev,
        groupedWithNext,
      });
    }
    return out;
  }, [visibleMessages, session?.userId]);

  const scrollParentRef = useRef<HTMLDivElement | null>(null);
  const prevRowCountRef = useRef(0);
  const prevConvIdRef = useRef("");

  const virtualizer = useVirtualizer({
    count: rows.length,
    getScrollElement: () => scrollParentRef.current,
    estimateSize: (index) => (rows[index]?.type === "date" ? 38 : 72),
    overscan: 8,
  });

  useEffect(() => {
    const convChanged = prevConvIdRef.current !== activeConversationId;
    const grew = rows.length > prevRowCountRef.current;
    prevConvIdRef.current = activeConversationId;
    prevRowCountRef.current = rows.length;

    if (rows.length > 0 && (convChanged || (grew && !loadingOlder))) {
      requestAnimationFrame(() => {
        virtualizer.scrollToIndex(rows.length - 1, { align: "end" });
      });
    }
  }, [activeConversationId, rows.length, loadingOlder, virtualizer]);

  useEffect(() => {
    requestedThumbIdsRef.current.clear();
  }, [activeConversationId]);

  useEffect(() => {
    if (!batchResolveMediaUrls || activeMessages.length === 0) {
      return;
    }
    const missingIds: string[] = [];
    for (const msg of activeMessages) {
      if (msg.revoked || msg.contentType !== ContentType.IMAGE) {
        continue;
      }
      const parsed = parseAttachmentPayload(msg.contentType, msg.text);
      if (parsed && !requestedThumbIdsRef.current.has(parsed.attachmentId)) {
        requestedThumbIdsRef.current.add(parsed.attachmentId);
        missingIds.push(parsed.attachmentId);
      }
    }
    if (missingIds.length === 0) {
      return;
    }
    let cancelled = false;
    void batchResolveMediaUrls(missingIds, "thumbnail").then((resolved) => {
      if (cancelled || !resolved || Object.keys(resolved).length === 0) {
        return;
      }
      setThumbUrlsByMediaId((prev) => ({ ...prev, ...resolved }));
    });
    return () => {
      cancelled = true;
    };
  }, [activeMessages, batchResolveMediaUrls]);

  const effectiveTheme = resolveEffectiveTheme(preferences.theme);
  const desktopWallpaper =
    platform.variant === "desktop" && preferences.wallpaper && preferences.wallpaper !== "none"
      ? preferences.wallpaper
      : null;

  if (!activeConv) {
    return (
      <main
        className="relative flex-1 h-full flex flex-col items-center justify-center p-8 overflow-hidden"
        style={{ background: "var(--bg-canvas-subtle)" }}
      >
        {desktopWallpaper && (
          <StageBackdrop
            wallpaper={desktopWallpaper}
            effectiveTheme={effectiveTheme}
            surface="chat"
          />
        )}
        <AdaptiveCard
          glassEnabled={Boolean(desktopWallpaper)}
          glassTint={effectiveTheme === "dark" ? 0.56 : 0.76}
          glassBlur={6}
          glassLive={Boolean(desktopWallpaper && desktopWallpaper.startsWith("dyn-"))}
          className="relative z-10 max-w-sm text-center space-y-4 px-7 py-6 rounded-[16px]"
          plainStyle={
            desktopWallpaper
              ? {
                  background: "var(--bg-canvas)",
                  border: "1px solid var(--border-hairline)",
                  boxShadow: "var(--shadow-floating)",
                }
              : undefined
          }
        >
          <div
            className="w-12 h-12 mx-auto rounded-[12px] flex items-center justify-center"
            style={{
              background: "var(--bg-surface)",
              color: "var(--ink-secondary)",
              border: "1px solid var(--border-hairline)",
            }}
          >
            <MessageSquare size={22} strokeWidth={1.75} />
          </div>
          <h2 className="text-[15px] font-semibold m-0" style={{ color: "var(--ink-primary)" }}>
            选择一个会话开始沟通
          </h2>
          {!popoutMode && (
            <div className="flex items-center justify-center gap-2.5 pt-1">
              <AdaptiveButton
                variant="secondary"
                glassMaterial={desktopWallpaper ? "clear" : "tinted"}
                glassSize="md"
                onClick={() => setSearchOpen(true)}
              >
                <Search size={14} />
                快速检索 (⌘K)
              </AdaptiveButton>
              <AdaptiveButton
                variant="secondary"
                glassMaterial={desktopWallpaper ? "clear" : "tinted"}
                glassSize="md"
                onClick={() => setNavTab("contacts")}
              >
                <Users size={14} />
                查看联系人
              </AdaptiveButton>
            </div>
          )}
        </AdaptiveCard>
      </main>
    );
  }

  const draft = draftsByConv[activeConv.conversationId] ?? "";
  const typing = typingByConv[activeConv.conversationId];
  const convTitle = activeConv.title || activeConv.targetId;

  const handleCopy = async (msg: MessageRecord) => {
    try {
      const parsed = !msg.revoked ? parseDevShareMessage(msg.text) : null;
      const textToCopy =
        parsed?.kind === "card"
          ? parsed.body?.trim() ||
            [parsed.title, parsed.subtitle].filter(Boolean).join("\n")
          : msg.text;
      await navigator.clipboard.writeText(textToCopy);
      setCopiedId(msg.localId);
      setTimeout(() => setCopiedId((prev) => (prev === msg.localId ? null : prev)), 1400);
    } catch {
      showToast("warn", "复制失败，请检查系统剪贴板权限");
    }
  };

  const handleCopyPlainText = (text: string) => {
    void navigator.clipboard
      .writeText(text)
      .then(() => showToast("info", "已复制到剪贴板"))
      .catch(() => showToast("warn", "复制失败，请检查系统剪贴板权限"));
  };

  const handleOpenFileLink = (target: FileLinkTarget) => {
    const loc =
      target.line !== undefined
        ? target.endLine !== undefined && target.endLine !== target.line
          ? `${target.path}:${target.line}-${target.endLine}`
          : `${target.path}:${target.line}`
        : target.path;
    handleCopyPlainText(loc);
  };

  const isDismissedGroup = activeConv.kind === "group" && Boolean(activeConv.dismissed);
  const activeThreadMeta = activeConversationId ? agentThreads?.[activeConversationId] : undefined;
  const isActiveAgentThread = isAgentThreadConversation(activeConv, agentThreads);
  const activeLiveTurn = useMemo(() => {
    if (!activeConversationId) return null;
    const live = liveAgentTurns?.[activeConversationId];
    if (!live) return null;
    const hasTerminalPersisted = activeMessages.some((m) => {
      if (m.revoked || m.contentType !== ContentType.TEXT) return false;
      const parsed = parseDevShareMessage(m.text);
      if (!parsed || parsed.kind !== "card" || parsed.taskId !== live.taskId) return false;
      return (
        parsed.status === "succeeded" ||
        parsed.status === "failed" ||
        parsed.status === "cancelled" ||
        parsed.status === "timed_out"
      );
    });
    return hasTerminalPersisted ? null : live;
  }, [activeConversationId, liveAgentTurns, activeMessages]);

  const handleReviewDiff = () => {
    if (!activeConv || !reviewThreadDiff) return;
    void reviewThreadDiff(activeConv.conversationId).then((res) => {
      if (res) setDiffDrawer(res);
    });
  };

  const handleCommitWorktree = () => {
    if (!activeConv || !commitThreadWorktree) return;
    const message = window.prompt("输入 Commit 提交说明", "chore: apply agent changes");
    if (message && message.trim()) {
      void commitThreadWorktree(activeConv.conversationId, message.trim());
    }
  };

  const handleMergeWorktree = () => {
    if (!activeConv || !mergeThreadWorktree) return;
    void mergeThreadWorktree(activeConv.conversationId);
  };

  const handleCleanupWorktree = () => {
    if (!activeConv || !cleanupThreadWorktree) return;
    if (window.confirm("确定清理当前 Thread 的 Git Worktree 吗？")) {
      void cleanupThreadWorktree(activeConv.conversationId, false);
    }
  };

  const activeAgentFooterBar =
    isActiveAgentThread && activeThreadMeta && updateAgentThread ? (
      <div
        className="px-3 py-1.5 flex items-center justify-between gap-2 flex-wrap text-[11px]"
        style={{ borderTop: "1px solid var(--border-hairline)" }}
      >
        <div className="flex items-center gap-1.5 flex-wrap">
          <select
            aria-label="切换 Agent 引擎"
            value={activeThreadMeta.activeAgentId}
            onChange={(e) =>
              void updateAgentThread(activeConv.conversationId, {
                activeAgentId: e.target.value,
              })
            }
            className="px-2 py-0.5 rounded-full text-[11px] font-medium cursor-pointer"
            style={{
              background: "var(--bg-surface)",
              color: "var(--ink-primary)",
              border: "1px solid var(--border-hairline)",
            }}
          >
            {(agentEngines && agentEngines.length > 0
              ? agentEngines
              : [
                  { id: "agy", displayName: "agy" },
                  { id: "opencode", displayName: "opencode" },
                  { id: "claude_acp", displayName: "claude-acp" },
                  { id: "codex_acp", displayName: "codex-acp" },
                ]
            ).map((eng) => (
              <option key={eng.id} value={eng.id}>
                {eng.displayName}
              </option>
            ))}
          </select>
          <button
            type="button"
            onClick={() =>
              void updateAgentThread(activeConv.conversationId, {
                useWorktree: !activeThreadMeta.useWorktree,
              })
            }
            className="px-2 py-0.5 rounded-full text-[11px] font-medium cursor-pointer"
            style={{
              background: activeThreadMeta.useWorktree
                ? "var(--selection-bg)"
                : "var(--bg-surface)",
              color: activeThreadMeta.useWorktree
                ? "var(--selection-ink)"
                : "var(--ink-secondary)",
              border: activeThreadMeta.useWorktree
                ? "1px solid var(--selection-border)"
                : "1px solid var(--border-hairline)",
            }}
          >
            {activeThreadMeta.useWorktree ? "Worktree" : "当前目录"}
          </button>
          <select
            aria-label="切换权限档位"
            value={activeThreadMeta.permissionMode}
            onChange={(e) =>
              void updateAgentThread(activeConv.conversationId, {
                permissionMode: e.target.value as AgentPermissionMode,
              })
            }
            className="px-2 py-0.5 rounded-full text-[11px] font-medium cursor-pointer"
            style={{
              background: "var(--bg-surface)",
              color: "var(--ink-primary)",
              border: "1px solid var(--border-hairline)",
            }}
          >
            <option value="plan">Plan</option>
            <option value="ask">Ask</option>
            <option value="auto">Auto</option>
          </select>
        </div>
        {resetAgentThread && (
          <button
            type="button"
            onClick={() => void resetAgentThread(activeConv.conversationId)}
            className="px-2 py-0.5 rounded-full text-[11px] font-medium font-mono cursor-pointer"
            title="重置 ACP 上下文并清空本会话审批白名单"
            style={{
              background: "transparent",
              color: "var(--ink-tertiary)",
              border: "1px solid var(--border-hairline)",
            }}
          >
            /new
          </button>
        )}
      </div>
    ) : undefined;

  return (
    <main
      className="flex-1 min-w-0 h-full flex flex-col"
      style={{ background: "var(--bg-canvas)" }}
    >
      <header
        className={`h-[60px] ${
          popoutMode && platform.immersiveMacTitlebar ? "pl-[82px] pr-5" : "px-5"
        } shrink-0 flex items-center justify-between gap-3 wails-drag`}
        style={{
          borderBottom: "1px solid var(--border-hairline)",
          background: "var(--bg-canvas)",
        }}
      >
        <div className="min-w-0 flex items-center gap-3">
          <Avatar
            seed={activeConv.targetId || activeConv.conversationId}
            label={convTitle}
            src={
              activeConv.avatarUrl ||
              (activeConv.kind === "group"
                ? roster.groups.find((g) => g.groupId === activeConv.targetId)?.avatarUrl
                : userAvatars?.[activeConv.targetId] ||
                  roster.friends.find((f) => f.userId === activeConv.targetId)?.avatarUrl)
            }
            kind={activeConv.kind === "group" ? "group" : "user"}
            size="lg"
          />
          <div className="min-w-0">
            <div className="flex items-center gap-2">
              <h2 className="text-[15px] font-semibold truncate m-0 leading-tight">{convTitle}</h2>
              <span
                className="text-[11px] font-medium px-1.5 py-0.5 rounded-[5px]"
                style={{
                  background: "var(--bg-surface)",
                  color: "var(--ink-secondary)",
                }}
              >
                {activeConv.kind === "group" ? "群聊" : "单聊"}
              </span>
              {isDismissedGroup && (
                <span
                  className="text-[11px] font-medium px-1.5 py-0.5 rounded-[5px]"
                  style={{
                    background: "var(--status-danger-bg)",
                    color: "var(--status-danger)",
                  }}
                >
                  已解散
                </span>
              )}
            </div>
            {!isDismissedGroup && typing && (
              <div
                className="flex items-center gap-1.5 text-xs mt-0.5"
                style={{ color: "var(--accent)" }}
              >
                <span>正在输入</span>
                <span className="inline-flex items-center gap-0.5">
                  <span className="typing-dot" />
                  <span className="typing-dot" />
                  <span className="typing-dot" />
                </span>
              </div>
            )}
          </div>
        </div>

        {!popoutMode && (
          <AdaptiveButtonGroup
            ariaLabel="会话操作"
            glassSize="md"
            items={[
              ...(platform.allowPopoutWindow && platform.onOpenPopout
                ? [
                    {
                      key: "popout",
                      ariaLabel: "在独立窗口打开",
                      title: "在独立窗口打开",
                      icon: <ExternalLink size={15} />,
                      onClick: () => platform.onOpenPopout?.(activeConv.conversationId, convTitle),
                    },
                  ]
                : []),
              {
                key: "search",
                ariaLabel: "搜索消息",
                title: "搜索消息 (⌘K)",
                icon: <Search size={16} />,
                onClick: () => setSearchOpen(true),
              },
              {
                key: "inspector",
                ariaLabel: inspectorOpen ? "收起会话详情" : "展开会话详情",
                title: inspectorOpen ? "收起会话详情" : "展开会话详情",
                active: inspectorOpen,
                icon: <PanelRight size={17} />,
                onClick: () => setInspectorOpen(!inspectorOpen),
              },
            ]}
          />
        )}
      </header>

      {activeAgentTasks.length > 0 && !isDismissedGroup && (
        <div
          className="shrink-0 px-5 py-1.5 flex items-center gap-2 flex-wrap text-xs"
          style={{
            background: "var(--bg-canvas-subtle)",
            borderBottom: "1px solid var(--border-hairline)",
          }}
        >
          {activeAgentTasks.map((task) => (
            <div
              key={task.taskId}
              className="inline-flex items-center gap-2 px-2.5 py-1 rounded-[7px]"
              style={{
                background: "var(--selection-bg)",
                border: "1px solid var(--selection-border)",
                color: "var(--ink-primary)",
              }}
            >
              <span
                className="w-2 h-2 rounded-full shrink-0"
                style={{
                  background:
                    task.status === "waiting_approval" ? "#f59e0b" : "#34d399",
                }}
              />
              <span className="font-medium truncate max-w-[200px]">
                {task.title}
              </span>
              <span
                className="font-mono text-[10.5px]"
                style={{ color: "var(--ink-tertiary)" }}
              >
                {task.stage}
              </span>
              <button
                type="button"
                onClick={() =>
                  void sendText(
                    activeConv.conversationId,
                    `/agent cancel ${task.taskId}`,
                  )
                }
                className="px-1.5 py-0.5 rounded-[5px] text-[10.5px] cursor-pointer border-0"
                style={{
                  background: "var(--bg-surface)",
                  color: "var(--ink-secondary)",
                }}
              >
                取消
              </button>
            </div>
          ))}
        </div>
      )}

      <div
        className="relative isolate flex flex-col flex-1 min-h-0 overflow-hidden"
        data-chat-wallpaper={desktopWallpaper ? "on" : undefined}
        style={{ background: "var(--bg-canvas-subtle)" }}
      >
        {desktopWallpaper && (
          <StageBackdrop
            wallpaper={desktopWallpaper}
            effectiveTheme={effectiveTheme}
            surface="chat"
          />
        )}
        <div
          ref={scrollParentRef}
          className="relative z-10 min-h-0 flex-1 overflow-y-auto px-5 py-4"
        >
        {hasMoreOlder && (
          <div className="flex justify-center mb-4">
            <AdaptiveButton
              variant="secondary"
              glassSize="sm"
              glassMaterial={desktopWallpaper ? "clear" : "tinted"}
              disabled={loadingOlder}
              onClick={() => void loadOlderMessages()}
            >
              {loadingOlder ? (
                <>
                  <Loader2 size={13} className="animate-spin" />
                  正在加载更早消息...
                </>
              ) : (
                "加载更早消息"
              )}
            </AdaptiveButton>
          </div>
        )}

        {loadingMessages && rows.length === 0 ? (
          <div
            className="py-16 flex items-center justify-center gap-2 text-[13px]"
            style={{ color: "var(--ink-secondary)" }}
          >
            <Loader2 size={15} className="animate-spin" />
            正在同步会话历史...
          </div>
        ) : rows.length === 0 ? (
          <div className="py-16 text-center">
            <p className="text-[13px] font-medium m-0" style={{ color: "var(--ink-tertiary)" }}>
              暂无消息
            </p>
          </div>
        ) : (
          <div
            style={{
              height: `${virtualizer.getTotalSize()}px`,
              width: "100%",
              position: "relative",
            }}
          >
            {virtualizer.getVirtualItems().map((virtualRow) => {
              const row = rows[virtualRow.index];
              if (!row) return null;

              return (
                <div
                  key={row.key}
                  data-index={virtualRow.index}
                  ref={virtualizer.measureElement}
                  style={{
                    position: "absolute",
                    top: 0,
                    left: 0,
                    width: "100%",
                    transform: `translateY(${virtualRow.start}px)`,
                  }}
                >
                  {row.type === "date" ? (
                    <div className="flex items-center justify-center py-3">
                      <span
                        className="text-[11.5px] font-medium px-3 py-0.5 rounded-full tabular-nums"
                        style={{
                          background: "var(--bg-surface)",
                          color: "var(--ink-tertiary)",
                        }}
                      >
                        {row.label}
                      </span>
                    </div>
                  ) : row.msg.revoked ||
                    row.msg.previewType?.trim().toUpperCase() === "REVOKE" ||
                    row.msg.contentType === ContentType.REVOKE_NOTIFY ? (
                    <div className="flex justify-center py-2">
                      <span
                        className="text-xs px-3 py-1 rounded-full"
                        style={{
                          background: "var(--bg-surface)",
                          color: "var(--ink-tertiary)",
                        }}
                      >
                        {(() => {
                          const operatorId = row.msg.revokeOperatorUserId || row.msg.senderId;
                          const isSelfRevoke = Boolean(
                            operatorId && session?.userId && operatorId === session.userId,
                          );
                          if (isSelfRevoke || row.msg.previewType?.trim().toUpperCase() === "REVOKE" || activeConv.kind === "direct") {
                            return resolvePreviewText({
                              previewType: "REVOKE",
                              isSelf: isSelfRevoke,
                              locale,
                              fallbackText: row.msg.text,
                            });
                          }
                          const friendDisplay = operatorId
                            ? roster.friends.find((f) => f.userId === operatorId)?.displayName
                            : undefined;
                          const explicitOperatorName =
                            row.msg.revokeOperatorName && row.msg.revokeOperatorName !== operatorId
                              ? row.msg.revokeOperatorName
                              : undefined;
                          const explicitSenderName =
                            row.msg.senderId === operatorId &&
                            row.msg.senderName &&
                            row.msg.senderName !== operatorId
                              ? row.msg.senderName
                              : undefined;
                          const label =
                            friendDisplay ||
                            explicitOperatorName ||
                            explicitSenderName ||
                            row.msg.revokeOperatorName ||
                            row.msg.senderName;
                          if (!label) {
                            return resolvePreviewText({
                              previewType: "REVOKE",
                              isSelf: false,
                              locale,
                              fallbackText: row.msg.text,
                            });
                          }
                          return locale === "en-US"
                            ? `${label} recalled a message`
                            : `${label} 撤回了一条消息`;
                        })()}
                      </span>
                    </div>
                  ) : row.msg.previewType?.trim().toUpperCase() === "SYSTEM" ||
                    row.msg.contentType === ContentType.SYSTEM_NOTIFY ? (
                    <div className="flex justify-center py-2">
                      <span
                        className="text-xs px-3 py-1 rounded-full"
                        style={{
                          background: "var(--bg-surface)",
                          color: "var(--ink-tertiary)",
                        }}
                      >
                        {resolvePreviewText({
                          previewType: "SYSTEM",
                          isSelf: row.isSelf,
                          locale,
                          fallbackText: row.msg.text,
                        })}
                      </span>
                    </div>
                  ) : (
                    (() => {
                      const bubbleRadius = computeBubbleRadius(
                        row.isSelf,
                        row.groupedWithPrev,
                        row.groupedWithNext,
                      );
                      const showGroupSenderName =
                        activeConv.kind === "group" && !row.isSelf && !row.groupedWithPrev;
                      const showMetaRow = !row.groupedWithPrev;
                      const msgActions: AdaptiveActionItem[] = [
                        {
                          key: "copy",
                          ariaLabel: "复制消息",
                          title: copiedId === row.msg.localId ? "已复制" : "复制",
                          icon:
                            copiedId === row.msg.localId ? (
                              <Check size={13} style={{ color: "var(--status-ok)" }} />
                            ) : (
                              <Copy size={13} />
                            ),
                          onClick: () => void handleCopy(row.msg),
                        },
                        ...(!isDismissedGroup &&
                        row.msg.serverMsgId &&
                        row.msg.deliveryState !== "failed"
                          ? [
                              {
                                key: "reply",
                                ariaLabel: "引用回复",
                                title: "引用回复",
                                icon: <CornerUpLeft size={13} />,
                                onClick: () => {
                                  setReplyTarget({
                                    serverMsgId: row.msg.serverMsgId,
                                    senderName: row.msg.senderName || row.msg.senderId,
                                    preview:
                                      resolveMessagePreview(row.msg, locale, session?.userId) ||
                                      formatMediaPreview(row.msg.contentType, row.msg.text),
                                  });
                                  setComposerFocusTick((n) => n + 1);
                                },
                              },
                            ]
                          : []),
                        ...(!isDismissedGroup &&
                        row.isSelf &&
                        row.msg.serverMsgId &&
                        row.msg.deliveryState !== "failed"
                          ? [
                              {
                                key: "revoke",
                                ariaLabel: "撤回消息",
                                title: "撤回消息",
                                danger: true,
                                icon: <Undo2 size={13} />,
                                onClick: () =>
                                  void revokeMessage(
                                    activeConv.conversationId,
                                    row.msg.serverMsgId,
                                  ),
                              },
                            ]
                          : []),
                      ];
                      const failedReason =
                        row.isSelf && row.msg.deliveryState === "failed"
                          ? resolveFailedMessageReason(row.msg, failedMessageErrors, locale)
                          : undefined;
                      const useGlassActions =
                        Boolean(preferences.liquidGlass) && hoveredMsgId === row.msg.localId;
                      return (
                        <div
                          onMouseEnter={
                            preferences.liquidGlass
                              ? () => setHoveredMsgId(row.msg.localId)
                              : undefined
                          }
                          onMouseLeave={
                            preferences.liquidGlass
                              ? () =>
                                  setHoveredMsgId((prev) =>
                                    prev === row.msg.localId ? null : prev,
                                  )
                              : undefined
                          }
                          onFocus={
                            preferences.liquidGlass
                              ? () => setHoveredMsgId(row.msg.localId)
                              : undefined
                          }
                          className={`group flex items-start gap-2.5 ${row.isSelf ? "flex-row-reverse" : "flex-row"} ${
                            row.groupedWithPrev
                              ? preferences.density === "compact"
                                ? "pt-0.5 pb-0.5"
                                : "pt-1 pb-0.5"
                              : preferences.density === "compact"
                                ? "pt-2.5 pb-0.5"
                                : "pt-3.5 pb-0.5"
                          }`}
                        >
                          <div className={`w-[34px] shrink-0 ${showMetaRow ? "pt-[18px]" : ""}`}>
                            {!row.groupedWithPrev && (() => {
                              const parsedShare =
                                row.msg.contentType === ContentType.TEXT && !row.msg.revoked
                                  ? parseDevShareMessage(row.msg.text)
                                  : null;
                              const ciSource =
                                parsedShare?.kind === "ci" ? parsedShare.source : undefined;
                              return (
                                <Avatar
                                  seed={row.msg.senderId || row.msg.senderName}
                                  label={row.msg.senderName || row.msg.senderId}
                                  src={
                                    row.isSelf
                                      ? session?.avatarUrl
                                      : userAvatars?.[row.msg.senderId] ||
                                        roster.friends.find((f) => f.userId === row.msg.senderId)?.avatarUrl
                                  }
                                  botSource={ciSource}
                                  size="md"
                                />
                              );
                            })()}
                          </div>

                          <div
                            className={`max-w-[72%] flex flex-col ${
                              row.isSelf ? "items-end" : "items-start"
                            }`}
                          >
                            {showMetaRow && (
                              <div
                                className={`flex items-center gap-1.5 mb-1 px-0.5 h-[14px] leading-none ${
                                  row.isSelf ? "flex-row-reverse" : "flex-row"
                                }`}
                              >
                                {showGroupSenderName && (
                                  <span
                                    className="text-[11.5px] font-medium"
                                    style={{ color: "var(--ink-secondary)" }}
                                  >
                                    {row.msg.senderName || row.msg.senderId}
                                  </span>
                                )}
                                <span
                                  className="text-[11px] font-mono-tabular"
                                  style={{ color: "var(--ink-tertiary)" }}
                                >
                                  {formatMessageTime(row.msg.sendTime)}
                                </span>
                              </div>
                            )}

                            <div
                              className={`flex items-end gap-1.5 ${
                                row.isSelf ? "flex-row-reverse" : "flex-row"
                              }`}
                            >
                              {(() => {
                                const parsedTextCard =
                                  !parseAttachmentPayload(row.msg.contentType, row.msg.text) &&
                                  (!row.msg.previewType ||
                                    row.msg.previewType.trim().toUpperCase() === "TEXT") &&
                                  row.msg.contentType !== ContentType.LOCATION
                                    ? parseDevShareMessage(row.msg.text)
                                    : null;
                                const isAgentConversationCard =
                                  parsedTextCard?.kind === "card" && Boolean(parsedTextCard.taskId);

                                if (isAgentConversationCard && parsedTextCard) {
                                  return (
                                    <div className="w-full min-w-[240px] max-w-full py-0.5">
                                      <DevShareCard
                                        parsed={parsedTextCard}
                                        onExecuteCommand={
                                          !isDismissedGroup
                                            ? (cmd) =>
                                                void sendText(
                                                  activeConv.conversationId,
                                                  cmd,
                                                )
                                            : undefined
                                        }
                                        onOpenFileLink={handleOpenFileLink}
                                        onCopyText={handleCopyPlainText}
                                        onReviewChanges={reviewThreadDiff ? handleReviewDiff : undefined}
                                        onCommitChanges={
                                          commitThreadWorktree ? handleCommitWorktree : undefined
                                        }
                                        onMergeChanges={
                                          mergeThreadWorktree ? handleMergeWorktree : undefined
                                        }
                                        onCleanupChanges={
                                          cleanupThreadWorktree ? handleCleanupWorktree : undefined
                                        }
                                      />
                                    </div>
                                  );
                                }

                                return (
                                  <div
                                    className="px-3.5 py-2 text-[14px] leading-[1.52] whitespace-pre-wrap break-words"
                                    style={{
                                      borderRadius: bubbleRadius,
                                      background: row.isSelf
                                        ? "var(--bg-bubble-out)"
                                        : "var(--bg-bubble-in)",
                                      color: row.isSelf
                                        ? "var(--ink-bubble-out)"
                                        : "var(--ink-primary)",
                                      border: row.isSelf
                                        ? "1px solid var(--bg-bubble-out-border)"
                                        : "1px solid var(--bg-bubble-in-border)",
                                      boxShadow: "var(--shadow-subtle)",
                                    }}
                                  >
                                    {row.msg.replyToPreview && (
                                      <div
                                        className="mb-1.5 px-2.5 py-1 text-xs rounded-[6px] truncate max-w-[280px]"
                                        style={{
                                          background: row.isSelf
                                            ? "var(--accent-soft)"
                                            : "var(--bg-surface)",
                                          color: row.isSelf
                                            ? "var(--ink-bubble-out)"
                                            : "var(--ink-secondary)",
                                          borderLeft: row.isSelf
                                            ? "2px solid var(--accent)"
                                            : "none",
                                        }}
                                      >
                                        {row.msg.replyToPreview}
                                      </div>
                                    )}
                                    {(() => {
                                      const attachment = parseAttachmentPayload(
                                        row.msg.contentType,
                                        row.msg.text,
                                      );
                                      if (attachment) {
                                        return (
                                          <MediaMessageBubble
                                            contentType={row.msg.contentType}
                                            payload={attachment}
                                            isSelf={row.isSelf}
                                            locale={locale}
                                            resolvedThumbUrl={thumbUrlsByMediaId[attachment.attachmentId]}
                                            onResolveUrl={getMediaDownloadUrl}
                                            onErrorToast={(text) => showToast("error", text)}
                                          />
                                        );
                                      }
                                      const rawPreviewType = row.msg.previewType?.trim().toUpperCase();
                                      if (
                                        (rawPreviewType && rawPreviewType !== "TEXT") ||
                                        row.msg.contentType === ContentType.LOCATION
                                      ) {
                                        return resolveMessagePreview(row.msg, locale, session?.userId);
                                      }
                                      if (parsedTextCard) {
                                        return (
                                          <DevShareCard
                                            parsed={parsedTextCard}
                                            onExecuteCommand={
                                              !isDismissedGroup
                                                ? (cmd) =>
                                                    void sendText(
                                                      activeConv.conversationId,
                                                      cmd,
                                                    )
                                                : undefined
                                            }
                                            onOpenFileLink={handleOpenFileLink}
                                            onCopyText={handleCopyPlainText}
                                          />
                                        );
                                      }
                                      const devLinks = extractTrustedDevLinks(row.msg.text);
                                      if (devLinks.length > 0) {
                                        return (
                                          <>
                                            {row.msg.text}
                                            <DevLinkCardList links={devLinks} />
                                          </>
                                        );
                                      }
                                      return row.msg.text;
                                    })()}
                                  </div>
                                );
                              })()}

                              {row.isSelf && (
                                <div className="shrink-0 pb-1">
                                  <DeliveryBadge
                                    state={row.msg.deliveryState}
                                    locale={locale}
                                    failedTitle={failedReason}
                                  />
                                </div>
                              )}

                              {useGlassActions ? (
                                <AdaptiveButtonGroup
                                  ariaLabel="消息快捷操作"
                                  glassMaterial={desktopWallpaper ? "clear" : "tinted"}
                                  glassSize="sm"
                                  items={msgActions}
                                  className="self-center"
                                />
                              ) : (
                                <div className="msg-actions-pill self-center opacity-0 group-hover:opacity-100 focus-within:opacity-100 transition-opacity">
                                  {msgActions.map((act) => (
                                    <button
                                      key={act.key}
                                      type="button"
                                      aria-label={act.ariaLabel}
                                      title={act.title}
                                      onClick={act.onClick}
                                      className={`msg-action-btn ${act.danger ? "msg-action-btn--danger" : ""}`}
                                    >
                                      {act.icon}
                                    </button>
                                  ))}
                                </div>
                              )}
                            </div>
                            {failedReason && (
                              <div
                                role="alert"
                                className="mt-1 px-1 text-[11.5px] leading-snug text-right max-w-full break-words"
                                style={{ color: "var(--status-danger)" }}
                              >
                                {failedReason}
                              </div>
                            )}
                          </div>
                        </div>
                      );
                    })()
                  )}
                </div>
              );
            })}
          </div>
        )}

        {activeLiveTurn && (
          <div className="mt-3 px-2 py-2 space-y-2">
            <div className="flex items-center gap-2 text-[12px]" style={{ color: "var(--ink-secondary)" }}>
              <span
                className="w-2 h-2 rounded-full shrink-0 animate-pulse"
                style={{ background: "#f5b800" }}
              />
              <span className="font-medium" style={{ color: "var(--ink-primary)" }}>
                {activeLiveTurn.agentName}
              </span>
              <span style={{ color: "var(--ink-tertiary)" }}>
                {activeLiveTurn.status === "waiting_approval" ? "等待审批" : "正在输出..."}
              </span>
            </div>
            {activeLiveTurn.steps.length > 0 && (
              <AgentStepsDisclosure
                steps={activeLiveTurn.steps}
                running={activeLiveTurn.status === "running"}
                compact
              />
            )}
            {activeLiveTurn.streamingText && (
              <AgentMarkdown
                content={activeLiveTurn.streamingText}
                onOpenFileLink={handleOpenFileLink}
                onCopyText={handleCopyPlainText}
              />
            )}
            {activeLiveTurn.pendingPermission && (
              <div
                className="p-2.5 rounded-[9px] space-y-2"
                style={{
                  background: "var(--selection-bg)",
                  border: "1px solid var(--selection-border)",
                }}
              >
                <div className="text-[12px] font-medium" style={{ color: "var(--ink-primary)" }}>
                  {activeLiveTurn.pendingPermission.title}
                </div>
                {activeLiveTurn.pendingPermission.detail && (
                  <div
                    className="text-[11px] font-mono break-words"
                    style={{ color: "var(--ink-secondary)" }}
                  >
                    {activeLiveTurn.pendingPermission.detail}
                  </div>
                )}
                <div className="flex items-center gap-2 flex-wrap">
                  {(
                    [
                      ["once", "允许一次"],
                      ["session", "本会话始终允许"],
                      ["deny", "拒绝"],
                    ] as const
                  ).map(([decision, label]) => (
                    <button
                      key={decision}
                      type="button"
                      onClick={() => {
                        const perm = activeLiveTurn.pendingPermission!;
                        if (resolveAgentPermission) {
                          void resolveAgentPermission(
                            perm.nonce,
                            decision,
                            activeConv.conversationId,
                            perm.taskId,
                          );
                        } else {
                          void sendText(
                            activeConv.conversationId,
                            `/agent perm ${perm.taskId} ${perm.nonce} ${decision}`,
                          );
                        }
                      }}
                      className="px-2.5 py-1 rounded-[6px] text-[11.5px] font-medium cursor-pointer"
                      style={
                        decision === "deny"
                          ? {
                              background: "var(--status-danger-bg)",
                              color: "var(--status-danger)",
                              border: "1px solid rgba(239, 68, 68, 0.28)",
                            }
                          : decision === "session"
                            ? {
                                background: "var(--status-ok-bg)",
                                color: "var(--status-ok)",
                                border: "1px solid rgba(16, 185, 129, 0.30)",
                              }
                            : {
                                background: "var(--bg-elevated)",
                                color: "var(--selection-ink)",
                                border: "1px solid var(--selection-border)",
                              }
                      }
                    >
                      {label}
                    </button>
                  ))}
                </div>
              </div>
            )}
          </div>
        )}
        </div>

        {diffDrawer && (
          <div
            className="relative z-10 shrink-0 max-h-64 overflow-y-auto px-4 py-3 space-y-2"
            style={{
              background: "var(--bg-surface)",
              borderTop: "1px solid var(--border-hairline)",
            }}
          >
            <div className="flex items-center justify-between gap-2">
              <span className="text-[12px] font-semibold" style={{ color: "var(--ink-primary)" }}>
                Worktree Diff ({diffDrawer.files.length} files · {diffDrawer.baseRev.slice(0, 8)})
              </span>
              <button
                type="button"
                onClick={() => setDiffDrawer(null)}
                className="px-2 py-0.5 rounded-[5px] text-[11px] cursor-pointer"
                style={{
                  background: "var(--bg-elevated)",
                  color: "var(--ink-secondary)",
                  border: "1px solid var(--border-hairline)",
                }}
              >
                关闭
              </button>
            </div>
            <pre
              className="m-0 p-2 rounded-[6px] text-[11.5px] font-mono overflow-x-auto whitespace-pre"
              style={{
                background: "var(--bg-elevated)",
                color: "var(--ink-primary)",
                border: "1px solid var(--border-hairline)",
              }}
            >
              {diffDrawer.patch || "暂无差异"}
            </pre>
          </div>
        )}

        {isDismissedGroup ? (
          <div
            role="status"
            className="relative z-10 shrink-0 px-5 py-4 flex items-center justify-between gap-4"
            style={{
              background: "var(--bg-canvas)",
              borderTop: "1px solid var(--border-hairline)",
            }}
          >
            <div
              className="flex items-center gap-2 text-[13px] min-w-0"
              style={{ color: "var(--ink-secondary)" }}
            >
              <AlertCircle
                size={16}
                className="shrink-0"
                style={{ color: "var(--status-danger)" }}
              />
              <span className="truncate">该群聊已解散，无法继续发送消息，历史记录仍可查看。</span>
            </div>
            <AdaptiveButton
              variant="danger"
              glassSize="sm"
              className="shrink-0"
              onClick={() => void deleteConversation(activeConv.conversationId)}
            >
              <Trash2 size={13} />
              移除会话
            </AdaptiveButton>
          </div>
        ) : (
          <ChatComposer
            conversationId={activeConv.conversationId}
            conversationTitle={convTitle}
            draft={draft}
            sendKey={preferences.sendKey}
            replyTarget={replyTarget}
            focusTrigger={composerFocusTick}
            mentionCandidates={mentionCandidates}
            onDraftChange={(val) => setDraft(activeConv.conversationId, val)}
            onSend={(text) => void sendText(activeConv.conversationId, text)}
            onSendFile={
              sendMediaFile
                ? (file, mediaType, meta) =>
                    sendMediaFile(activeConv.conversationId, file, mediaType, meta)
                : undefined
            }
            onTyping={(starting) => void sendTyping(activeConv.conversationId, starting)}
            onClearReply={() => setReplyTarget(null)}
            onInfoToast={(msg) => showToast("info", msg)}
            footerBar={activeAgentFooterBar}
          />
        )}
      </div>
    </main>
  );
}
