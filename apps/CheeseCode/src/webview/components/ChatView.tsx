import {
  BotBrandAvatar,
  EMOJI_GROUPS,
  formatStructuredMessagePreview,
  isAgentBot,
  isBotUserId,
  resolveBotIconPreset,
} from "@cheeseim/ui/primitives";
import { Copy, CornerUpLeft, Smile, Undo2 } from "lucide-react";
import React, {
  useCallback,
  useEffect,
  useLayoutEffect,
  useMemo,
  useRef,
  useState,
} from "react";
import type {
  AgentPermissionMode,
  AgentThreadMetaPayload,
  AttachmentMediaPayload,
  AttachmentMediaVariant,
  ConnectionPhase,
  ConversationActionKind,
  ConversationDetailPayload,
  ConversationProjection,
  FriendRequestActionKind,
  GroupMemberActionKind,
  LiveAgentTurnPayload,
  MessageDeliveryState,
  MessageProjection,
  ReplyToPayload,
  RosterPayload,
  SessionStatusPayload,
  SharePreviewProjection,
  UiActionKind,
} from "../../shared/events";
import {
  collectSupersededAgentTaskMsgIds,
  type FileLinkTarget,
} from "@cheeseim/ui/primitives";
import { parseBotCardMessage } from "../../shared/cardFormat";
import {
  isTrustedCiSender,
  normalizeTrustedBotUserIds,
  parseCiMessage,
} from "../../shared/ciFormat";
import { parseShareMessage } from "../../shared/shareFormat";
import { BotCard } from "./BotCard";
import { CiCard } from "./CiCard";
import { CiStatusBar } from "./CiStatusBar";
import { getAvatarTone, getInitials } from "../avatar";
import { AttachmentCard } from "./AttachmentCard";
import { CodeCard } from "./CodeCard";
import { ConversationListView } from "./ConversationListView";
import { ConversationSettingsPanel } from "./ConversationSettingsPanel";
import {
  IconArrowUp,
  IconCheck,
  IconCheckCheck,
  IconChevronLeft,
  IconFileText,
  IconGitCommit,
  IconGitCompare,
  IconPanelRight,
  IconPaperclip,
  IconUsers,
  IconX,
} from "./Icons";
import { SharePreviewPanel } from "./SharePreviewPanel";
import { LinkCardList } from "./LinkCard";

import "./chat-actions.css";

export interface MessagesState {
  conversationId: string;
  title: string;
  kind: "direct" | "group";
  targetId: string;
  items: MessageProjection[];
  hasMore: boolean;
  reachedLocalLimit: boolean;
  loadingOlder: boolean;
  olderError?: string;
  anchorLocalId?: string;
  revision: number;
}

export interface DraftState {
  conversationId: string;
  draftVersion: number;
  text: string;
  editable: boolean;
  conflict?: boolean;
}

export interface ChatViewProps {
  viewKind: "chat" | "sideChat";
  session: SessionStatusPayload;
  conversations: ConversationProjection[];
  roster: RosterPayload;
  conversationsLoading: boolean;
  conversationsError?: string;
  messagesState: MessagesState | null;
  draft: DraftState | null;
  conversationDetail: ConversationDetailPayload | null;
  sharePreview: SharePreviewProjection | null;
  attachmentMediaByLocalId: Record<string, AttachmentMediaPayload>;
  onOpenConversation: (conversationId: string) => void;
  onOpenDirect: (targetUserId: string, title?: string) => void;
  onOpenGroup: (groupId: string, groupName?: string) => void;
  onFriendRequestAction: (
    action: FriendRequestActionKind,
    friendUserId: string,
  ) => void;
  onLoadOlder: (earliestSeq: number) => void;
  onDraftChange: (draftVersion: number, text: string) => void;
  onSendText: (draftVersion: number, replyTo?: ReplyToPayload) => void;
  onCopyText: (text: string) => void;
  onRevokeMessage: (conversationId: string, serverMsgId: string) => void;
  onRetryMessage: (clientMsgId: string) => void;
  onFocusChange: (focused: boolean) => void;
  onAtBottomChange: (
    atBottom: boolean,
    renderedMaxSeq: number,
    revision: number,
  ) => void;
  onCancelPreview: (previewId: string) => void;
  onLogPreviewEdit: (previewId: string, editedText: string) => void;
  onLocate: (ref: { serverMsgId?: string; localId: string }) => void;
  onOpenExternalLink: (url: string) => void;
  onOpenFileLink?: (target: FileLinkTarget) => void;
  onReviewAgentChanges?: (paths: string[]) => void;
  onManageTrustedBot: (action: "add" | "remove", botUserId: string) => void;
  onExecuteAgentCommand?: (command: string, replyToMsgId?: string) => void;
  agentThreads?: AgentThreadMetaPayload[];
  liveAgentTurns?: LiveAgentTurnPayload[];
  agentDaemonConnected?: boolean;
  onUpdateAgentThread?: (patch: {
    conversationId: string;
    activeAgentId?: string;
    permissionMode?: AgentPermissionMode;
    useWorktree?: boolean;
  }) => void;
  onResetAgentThread?: (conversationId: string) => void;
  onResolveAgentPermission?: (nonce: string, decision: "once" | "session" | "deny") => void;
  onThreadWorktreeAction?: (params: {
    conversationId: string;
    action: "commit" | "merge" | "cleanup" | "diff";
    message?: string;
    force?: boolean;
  }) => void;
  onLoadAttachmentMedia: (ref: {
    localId: string;
    serverMsgId?: string;
    variant?: AttachmentMediaVariant;
  }) => void;
  onDownloadAttachment: (ref: { localId: string; serverMsgId?: string }) => void;
  onLoadConversationDetail: () => void;
  onUpdateConversationPref: (patch: {
    pinned?: boolean;
    recvMsgOpt?: 0 | 1 | 2;
  }) => void;
  onConversationAction: (action: ConversationActionKind) => void;
  onGroupMemberAction: (action: GroupMemberActionKind, userId: string) => void;
  onUiAction: (action: UiActionKind) => void;
}

const DELIVERY_META: Record<MessageDeliveryState, { label: string }> = {
  sending: { label: "发送中" },
  broker_accepted: { label: "已受理" },
  sent: { label: "已提交" },
  committed: { label: "已提交" },
  delivered: { label: "已送达" },
  read: { label: "已读" },
  failed: { label: "发送失败" },
};

const PHASE_HINT: Partial<Record<ConnectionPhase, string>> = {
  connecting: "连接中…",
  authenticating: "正在认证…",
  reconnecting: "正在重连…",
  disconnected: "离线，无法发送",
  signed_out: "未登录",
  auth_error: "鉴权失败，请重新登录",
};

function formatDateDivider(ts: number): string {
  const d = new Date(ts);
  const now = new Date();
  const todayStart = new Date(now.getFullYear(), now.getMonth(), now.getDate()).getTime();
  const msgDayStart = new Date(d.getFullYear(), d.getMonth(), d.getDate()).getTime();
  const diffDays = Math.round((todayStart - msgDayStart) / 86400000);
  if (diffDays === 0) {
    return "今天";
  }
  if (diffDays === 1) {
    return "昨天";
  }
  return `${d.getFullYear()}年${d.getMonth() + 1}月${d.getDate()}日`;
}

function formatMessageTime(ts: number, compact: boolean): string {
  if (!ts) {
    return "";
  }
  const d = new Date(ts);
  const hh = String(d.getHours()).padStart(2, "0");
  const mm = String(d.getMinutes()).padStart(2, "0");
  if (compact) {
    return `${hh}:${mm}`;
  }
  const ss = String(d.getSeconds()).padStart(2, "0");
  return `${hh}:${mm}:${ss}`;
}

const MEDIA_LABELS = { image: "图片", voice: "语音", video: "视频", file: "文件" };

function messageContent(message: MessageProjection): string {
  if (message.attachment) {
    return message.attachment.fileName || MEDIA_LABELS[message.attachment.kind];
  }
  const share = parseShareMessage(message.text);
  if (!share) return formatStructuredMessagePreview(message.text, message.senderName);
  return share.kind === "commit" ? share.subject : share.body;
}

export const ChatView: React.FC<ChatViewProps> = ({
  viewKind,
  session,
  conversations,
  roster,
  conversationsLoading,
  conversationsError,
  messagesState,
  draft,
  conversationDetail,
  sharePreview,
  attachmentMediaByLocalId,
  onOpenConversation,
  onOpenDirect,
  onOpenGroup,
  onFriendRequestAction,
  onLoadOlder,
  onDraftChange,
  onSendText,
  onCopyText,
  onRevokeMessage,
  onRetryMessage,
  onFocusChange,
  onAtBottomChange,
  onCancelPreview,
  onLogPreviewEdit,
  onLocate,
  onOpenExternalLink,
  onOpenFileLink,
  onReviewAgentChanges,
  onManageTrustedBot,
  onExecuteAgentCommand,
  agentThreads,
  liveAgentTurns,
  agentDaemonConnected,
  onUpdateAgentThread,
  onResetAgentThread,
  onResolveAgentPermission,
  onThreadWorktreeAction,
  onLoadAttachmentMedia,
  onDownloadAttachment,
  onLoadConversationDetail,
  onUpdateConversationPref,
  onConversationAction,
  onGroupMemberAction,
  onUiAction,
}) => {
  const rootRef = useRef<HTMLDivElement>(null);
  const scrollRef = useRef<HTMLDivElement>(null);
  const composerRef = useRef<HTMLElement>(null);
  const textareaRef = useRef<HTMLTextAreaElement>(null);

  const [isCompact, setIsCompact] = useState<boolean>(viewKind === "sideChat");
  const [isWideInspector, setIsWideInspector] = useState<boolean>(
    viewKind !== "sideChat",
  );
  const [showPicker, setShowPicker] = useState<boolean>(false);
  const [showInspector, setShowInspector] = useState<boolean>(false);
  const [showEmojiPicker, setShowEmojiPicker] = useState<boolean>(false);
  const [emojiGroupId, setEmojiGroupId] = useState<string>(EMOJI_GROUPS[0].id);
  const [mentionMatch, setMentionMatch] = useState<{
    start: number;
    end: number;
    query: string;
  } | null>(null);
  const [mentionIndex, setMentionIndex] = useState<number>(0);

  const [replyId, setReplyId] = useState<string>();
  const [copiedLocalId, setCopiedLocalId] = useState<string | null>(null);
  const [confirmRevokeId, setConfirmRevokeId] = useState<string | null>(null);
  const copyTimerRef = useRef<number | null>(null);
  const revokeConfirmTimerRef = useRef<number | null>(null);
  const activeReply = replyId
    ? messagesState?.items.find((msg) => msg.serverMsgId === replyId && !msg.revoked)
    : undefined;
  const clearReply = () => {
    setReplyId(undefined);
    textareaRef.current?.focus();
  };
  const useModEnter = session.sendKey === "mod+enter";
  const sendHint = useModEnter ? "Ctrl/Cmd+Enter 发送，Enter 换行" : "Enter 发送，Shift+Enter 换行";

  const activeAgentThread = useMemo(() => {
    if (!messagesState?.conversationId) return undefined;
    return (agentThreads ?? []).find(
      (t) => t.conversationId === messagesState.conversationId,
    );
  }, [agentThreads, messagesState?.conversationId]);

  const visibleLiveTurns = useMemo(() => {
    if (!messagesState?.conversationId || !liveAgentTurns?.length) return [];
    const terminalTaskIds = new Set<string>();
    for (const m of messagesState.items) {
      if (!m.text || m.revoked) continue;
      if (
        m.text.includes("status=succeeded") ||
        m.text.includes("status=failed") ||
        m.text.includes("status=cancelled")
      ) {
        const match = m.text.match(/taskId=([^\s\n]+)/);
        if (match?.[1]) terminalTaskIds.add(match[1]);
      }
    }
    return liveAgentTurns.filter(
      (turn) =>
        turn.conversationId === messagesState.conversationId &&
        !terminalTaskIds.has(turn.taskId),
    );
  }, [liveAgentTurns, messagesState?.conversationId, messagesState?.items]);

  useEffect(() => {
    setReplyId(undefined);
    setSendingDraftVersion(null);
    setCopiedLocalId(null);
    setConfirmRevokeId(null);
    setShowEmojiPicker(false);
    setMentionMatch(null);
  }, [messagesState?.conversationId, session.userId]);

  const mentionCandidates = useMemo(() => {
    if (messagesState?.kind !== "group") return [];
    const members = conversationDetail?.members ?? [];
    const seen = new Set<string>();
    const list: Array<{ userId: string; displayName: string; isBot: boolean }> = [];
    for (const m of members) {
      if (m.userId === session.userId || seen.has(m.userId)) continue;
      seen.add(m.userId);
      list.push({
        userId: m.userId,
        displayName: m.displayName || m.userId,
        isBot: isBotUserId(m.userId, session.trustedBotUserIds),
      });
    }
    for (const botId of session.trustedBotUserIds ?? []) {
      if (!seen.has(botId)) {
        seen.add(botId);
        list.push({ userId: botId, displayName: botId, isBot: true });
      }
    }
    return list.sort((a, b) => Number(b.isBot) - Number(a.isBot));
  }, [
    messagesState?.kind,
    conversationDetail?.members,
    session.userId,
    session.trustedBotUserIds,
  ]);

  const filteredMentions = useMemo(() => {
    if (!mentionMatch || mentionCandidates.length === 0) return [];
    const q = mentionMatch.query.toLowerCase();
    return mentionCandidates
      .filter(
        (c) =>
          !q ||
          c.displayName.toLowerCase().includes(q) ||
          c.userId.toLowerCase().includes(q),
      )
      .slice(0, 8);
  }, [mentionMatch, mentionCandidates]);

  const activeAgentTasks = useMemo(() => {
    const items = messagesState?.items ?? [];
    const allowlist = normalizeTrustedBotUserIds(session.trustedBotUserIds);
    const byTask = new Map<
      string,
      { taskId: string; title: string; stage: string; status: string; version: number; localId: string }
    >();
    for (const msg of items) {
      if (msg.revoked || msg.attachment) continue;
      if (allowlist.length > 0 && !isTrustedCiSender(msg.senderId, allowlist)) continue;
      const parsed = parseBotCardMessage(msg.text);
      if (!parsed || !parsed.taskId || !parsed.status) continue;
      const ver = parsed.version ?? 0;
      const prev = byTask.get(parsed.taskId);
      if (!prev || ver >= prev.version) {
        byTask.set(parsed.taskId, {
          taskId: parsed.taskId,
          title: parsed.title,
          stage: parsed.stage || parsed.status,
          status: parsed.status,
          version: ver,
          localId: msg.localId,
        });
      }
    }
    return Array.from(byTask.values()).filter(
      (t) => t.status === "running" || t.status === "waiting_approval",
    );
  }, [messagesState?.items, session.trustedBotUserIds]);

  const detectMention = (text: string, caret: number) => {
    if (mentionCandidates.length === 0) {
      setMentionMatch(null);
      return;
    }
    const before = text.slice(0, caret);
    const m = before.match(/(?:^|\s)@([^\s@]{0,32})$/);
    if (!m) {
      setMentionMatch(null);
      return;
    }
    const query = m[1];
    setMentionMatch({ start: caret - query.length - 1, end: caret, query });
    setMentionIndex(0);
  };

  const applyMention = (candidate: { userId: string; displayName: string }) => {
    if (!mentionMatch || !draft || !draft.editable) return;
    const token = `@${candidate.displayName} `;
    const current = draft.text ?? "";
    const next =
      current.slice(0, mentionMatch.start) + token + current.slice(mentionMatch.end);
    const caret = mentionMatch.start + token.length;
    setMentionMatch(null);
    onDraftChange(draft.draftVersion, next);
    window.requestAnimationFrame(() => {
      textareaRef.current?.focus();
      textareaRef.current?.setSelectionRange(caret, caret);
    });
  };

  useEffect(() => {
    if (!showEmojiPicker) return;
    const handlePointerDown = (event: MouseEvent) => {
      if (
        composerRef.current &&
        !composerRef.current.contains(event.target as Node)
      ) {
        setShowEmojiPicker(false);
      }
    };
    const handleKeyDown = (event: KeyboardEvent) => {
      if (event.key === "Escape") {
        setShowEmojiPicker(false);
      }
    };
    window.addEventListener("mousedown", handlePointerDown);
    window.addEventListener("keydown", handleKeyDown);
    return () => {
      window.removeEventListener("mousedown", handlePointerDown);
      window.removeEventListener("keydown", handleKeyDown);
    };
  }, [showEmojiPicker]);

  const handleInsertEmoji = (emoji: string) => {
    if (!draft || !draft.editable) return;
    const el = textareaRef.current;
    const current = draft.text ?? "";
    const start = el ? el.selectionStart ?? current.length : current.length;
    const end = el ? el.selectionEnd ?? start : start;
    const next = current.slice(0, start) + emoji + current.slice(end);
    onDraftChange(draft.draftVersion, next);
    window.requestAnimationFrame(() => {
      if (!textareaRef.current) return;
      textareaRef.current.focus();
      const caret = start + emoji.length;
      textareaRef.current.setSelectionRange(caret, caret);
    });
  };

  useEffect(() => {
    return () => {
      if (copyTimerRef.current !== null) window.clearTimeout(copyTimerRef.current);
      if (revokeConfirmTimerRef.current !== null) window.clearTimeout(revokeConfirmTimerRef.current);
    };
  }, []);

  const handleCopyMessage = (msg: MessageProjection) => {
    const parsedCard = !msg.revoked ? parseBotCardMessage(msg.text) : null;
    const textToCopy = parsedCard
      ? parsedCard.body.trim() ||
        [parsedCard.title, parsedCard.subtitle].filter(Boolean).join("\n")
      : messageContent(msg);
    onCopyText(textToCopy);
    setCopiedLocalId(msg.localId);
    if (copyTimerRef.current !== null) window.clearTimeout(copyTimerRef.current);
    copyTimerRef.current = window.setTimeout(() => setCopiedLocalId(null), 1200);
  };

  const handleRevokeClick = (conversationId: string, serverMsgId: string) => {
    if (confirmRevokeId !== serverMsgId) {
      setConfirmRevokeId(serverMsgId);
      if (revokeConfirmTimerRef.current !== null) window.clearTimeout(revokeConfirmTimerRef.current);
      revokeConfirmTimerRef.current = window.setTimeout(() => setConfirmRevokeId(null), 3000);
      return;
    }
    setConfirmRevokeId(null);
    if (revokeConfirmTimerRef.current !== null) window.clearTimeout(revokeConfirmTimerRef.current);
    onRevokeMessage(conversationId, serverMsgId);
  };

  // IME composition guard (§1.3 / A10)
  const isComposingRef = useRef<boolean>(false);
  const justEndedCompositionRef = useRef<boolean>(false);
  const compositionTimerRef = useRef<number | null>(null);

  // Anti-double-send lock keyed by draftVersion
  const [sendingDraftVersion, setSendingDraftVersion] = useState<number | null>(null);

  // Scroll anchor state for pagination (A2)
  const anchorRef = useRef<{ localId: string; offsetTop: number } | null>(null);
  const prevConvIdRef = useRef<string | null>(null);
  const wasAtBottomRef = useRef<boolean>(true);
  const lastAtBottomReportRef = useRef<{
    atBottom: boolean;
    renderedMaxSeq: number;
    revision: number;
  } | null>(null);

  // Observe container width for responsive compact (< 420px) vs wide (>= 420px)
  useEffect(() => {
    const el = rootRef.current;
    if (!el || typeof ResizeObserver === "undefined") {
      return;
    }
    const updateWidth = (width: number) => {
      setIsCompact(width < 420);
      setIsWideInspector(viewKind !== "sideChat" && width >= 680);
    };
    updateWidth(el.getBoundingClientRect().width);
    const observer = new ResizeObserver((entries) => {
      for (const entry of entries) {
        updateWidth(entry.contentRect.width);
      }
    });
    observer.observe(el);
    return () => observer.disconnect();
  }, [viewKind]);

  // Fetch conversation detail when inspector opens or active conversation changes.
  useEffect(() => {
    if (showInspector && messagesState?.conversationId) {
      onLoadConversationDetail();
    }
  }, [showInspector, messagesState?.conversationId, onLoadConversationDetail]);

  // Release double-send lock when draftVersion advances or text changes
  useEffect(() => {
    if (
      sendingDraftVersion !== null &&
      draft &&
      draft.draftVersion !== sendingDraftVersion
    ) {
      setSendingDraftVersion(null);
      if (!draft.text) setReplyId(undefined);
    }
  }, [draft, sendingDraftVersion]);

  // Clear composition timer on unmount
  useEffect(() => {
    return () => {
      if (compositionTimerRef.current !== null) {
        window.clearTimeout(compositionTimerRef.current);
      }
    };
  }, []);

  // Report focus / blur (A3)
  useEffect(() => {
    const handleFocus = () => onFocusChange(true);
    const handleBlur = () => onFocusChange(false);
    window.addEventListener("focus", handleFocus);
    window.addEventListener("blur", handleBlur);
    onFocusChange(document.hasFocus());
    return () => {
      window.removeEventListener("focus", handleFocus);
      window.removeEventListener("blur", handleBlur);
    };
  }, [onFocusChange]);

  const computeAndReportAtBottom = useCallback(() => {
    const scroller = scrollRef.current;
    if (!scroller || !messagesState) {
      return;
    }
    const distance = scroller.scrollHeight - scroller.scrollTop - scroller.clientHeight;
    const atBottom = distance <= 24;
    wasAtBottomRef.current = atBottom;

    let renderedMaxSeq = 0;
    for (const item of messagesState.items) {
      if (item.seq > renderedMaxSeq) {
        renderedMaxSeq = item.seq;
      }
    }

    const prev = lastAtBottomReportRef.current;
    if (
      prev &&
      prev.atBottom === atBottom &&
      prev.renderedMaxSeq === renderedMaxSeq &&
      prev.revision === messagesState.revision
    ) {
      return;
    }
    lastAtBottomReportRef.current = {
      atBottom,
      renderedMaxSeq,
      revision: messagesState.revision,
    };
    onAtBottomChange(atBottom, renderedMaxSeq, messagesState.revision);
  }, [messagesState, onAtBottomChange]);

  // Restore scroll anchor after prepending older messages or stick to bottom (A2 + A3)
  useLayoutEffect(() => {
    const scroller = scrollRef.current;
    if (!scroller || !messagesState) {
      return;
    }

    const convChanged = prevConvIdRef.current !== messagesState.conversationId;
    if (convChanged) {
      prevConvIdRef.current = messagesState.conversationId;
      anchorRef.current = null;
      lastAtBottomReportRef.current = null;
      scroller.scrollTop = scroller.scrollHeight;
      wasAtBottomRef.current = true;
    } else if (anchorRef.current) {
      const { localId, offsetTop } = anchorRef.current;
      const target = scroller.querySelector<HTMLElement>(
        `[data-local-id="${CSS.escape(localId)}"]`,
      );
      if (target) {
        const scrollerRect = scroller.getBoundingClientRect();
        const targetRect = target.getBoundingClientRect();
        const newOffset = targetRect.top - scrollerRect.top;
        scroller.scrollTop += newOffset - offsetTop;
      }
      if (!messagesState.loadingOlder) {
        anchorRef.current = null;
      }
    } else if (wasAtBottomRef.current) {
      scroller.scrollTop = scroller.scrollHeight;
    }

    const rafId = window.requestAnimationFrame(() => {
      computeAndReportAtBottom();
    });
    return () => window.cancelAnimationFrame(rafId);
  }, [messagesState, computeAndReportAtBottom]);

  const supersededAgentIds = useMemo(() => {
    if (!messagesState) return new Set<string>();
    return collectSupersededAgentTaskMsgIds(
      messagesState.items.map((m) => ({
        id: m.localId,
        text: m.text,
        revoked: m.revoked,
      })),
    );
  }, [messagesState]);

  const visibleMessages = useMemo(() => {
    if (!messagesState) return [];
    if (supersededAgentIds.size === 0) return messagesState.items;
    return messagesState.items.filter((m) => !supersededAgentIds.has(m.localId));
  }, [messagesState, supersededAgentIds]);

  const earliestSeq = useMemo(() => {
    if (!messagesState) {
      return 0;
    }
    let min = Number.POSITIVE_INFINITY;
    for (const item of messagesState.items) {
      if (item.seq > 0 && item.seq < min) {
        min = item.seq;
      }
    }
    return Number.isFinite(min) ? min : 0;
  }, [messagesState]);

  const triggerLoadOlder = useCallback(() => {
    if (
      !messagesState ||
      !messagesState.hasMore ||
      messagesState.reachedLocalLimit ||
      messagesState.loadingOlder ||
      earliestSeq <= 0
    ) {
      return;
    }
    const scroller = scrollRef.current;
    if (scroller) {
      const scrollerRect = scroller.getBoundingClientRect();
      const rows = scroller.querySelectorAll<HTMLElement>("[data-local-id]");
      for (const row of rows) {
        const rect = row.getBoundingClientRect();
        if (rect.bottom > scrollerRect.top) {
          const localId = row.dataset.localId;
          if (localId) {
            anchorRef.current = {
              localId,
              offsetTop: rect.top - scrollerRect.top,
            };
          }
          break;
        }
      }
    }
    onLoadOlder(earliestSeq);
  }, [earliestSeq, messagesState, onLoadOlder]);

  const handleScroll = () => {
    const scroller = scrollRef.current;
    if (!scroller || !messagesState) {
      return;
    }
    if (
      scroller.scrollTop <= 48 &&
      messagesState.hasMore &&
      !messagesState.reachedLocalLimit &&
      !messagesState.loadingOlder
    ) {
      triggerLoadOlder();
    }
    computeAndReportAtBottom();
  };

  const canSend =
    Boolean(draft) &&
    Boolean(messagesState) &&
    draft!.conversationId === messagesState!.conversationId &&
    draft!.editable &&
    session.phase === "connected" &&
    draft!.text.trim().length > 0 &&
    sendingDraftVersion !== draft!.draftVersion;

  const submitDraft = () => {
    if (!draft || !canSend) {
      return;
    }
    setSendingDraftVersion(draft.draftVersion);
    const replyTo = activeReply?.serverMsgId
      ? { serverMsgId: activeReply.serverMsgId, preview: messageContent(activeReply).slice(0, 80) }
      : undefined;
    onSendText(draft.draftVersion, replyTo);
  };

  const handleComposerKeyDown = (e: React.KeyboardEvent<HTMLTextAreaElement>) => {
    if (filteredMentions.length > 0 && !isComposingRef.current) {
      if (e.key === "ArrowDown") {
        e.preventDefault();
        setMentionIndex((idx) => (idx + 1) % filteredMentions.length);
        return;
      }
      if (e.key === "ArrowUp") {
        e.preventDefault();
        setMentionIndex(
          (idx) => (idx - 1 + filteredMentions.length) % filteredMentions.length,
        );
        return;
      }
      if (e.key === "Enter" || e.key === "Tab") {
        e.preventDefault();
        applyMention(
          filteredMentions[Math.min(mentionIndex, filteredMentions.length - 1)],
        );
        return;
      }
      if (e.key === "Escape") {
        e.preventDefault();
        setMentionMatch(null);
        return;
      }
    }
    if (e.key === "Escape") {
      if (activeReply) {
        e.preventDefault();
        e.stopPropagation();
        clearReply();
        return;
      }
      if (isCompact) {
        e.preventDefault();
        setShowPicker(true);
      } else {
        textareaRef.current?.blur();
      }
      return;
    }

    const modPressed = e.ctrlKey || e.metaKey;
    if (e.key === "Enter" && !e.shiftKey && !e.altKey && modPressed === useModEnter) {
      // Strict IME composition guard: never send while selecting Chinese/Japanese/Korean candidates.
      const nativeEvent = e.nativeEvent;
      if (
        isComposingRef.current ||
        nativeEvent.isComposing ||
        nativeEvent.keyCode === 229 ||
        justEndedCompositionRef.current
      ) {
        return;
      }
      e.preventDefault();
      submitDraft();
    }
  };

  const handleCompositionStart = () => {
    isComposingRef.current = true;
    justEndedCompositionRef.current = false;
    if (compositionTimerRef.current !== null) {
      window.clearTimeout(compositionTimerRef.current);
      compositionTimerRef.current = null;
    }
  };

  const handleCompositionEnd = () => {
    isComposingRef.current = false;
    justEndedCompositionRef.current = true;
    if (compositionTimerRef.current !== null) {
      window.clearTimeout(compositionTimerRef.current);
    }
    compositionTimerRef.current = window.setTimeout(() => {
      justEndedCompositionRef.current = false;
      compositionTimerRef.current = null;
    }, 50);
  };

  const handleOpenFromPicker = (conversationId: string) => {
    setShowPicker(false);
    onOpenConversation(conversationId);
  };

  const handleOpenDirectFromPicker = (targetUserId: string, title?: string) => {
    setShowPicker(false);
    onOpenDirect(targetUserId, title);
  };

  const handleOpenGroupFromPicker = (groupId: string, groupName?: string) => {
    setShowPicker(false);
    onOpenGroup(groupId, groupName);
  };

  // Embedded conversation picker when compact user clicks Back or no conversation is open
  if (showPicker || (!messagesState && viewKind === "sideChat")) {
    return (
      <div
        ref={rootRef}
        className={isCompact ? "chat-shell chat-compact" : "chat-shell"}
      >
        <ConversationListView
          session={session}
          conversations={conversations}
          roster={roster}
          loading={conversationsLoading}
          error={conversationsError}
          activeConversationId={messagesState?.conversationId}
          compact={isCompact}
          onOpen={handleOpenFromPicker}
          onOpenDirect={handleOpenDirectFromPicker}
          onOpenGroup={handleOpenGroupFromPicker}
          onFriendRequestAction={onFriendRequestAction}
          onUiAction={onUiAction}
        />
      </div>
    );
  }

  if (!messagesState) {
    return (
      <div
        ref={rootRef}
        className={isCompact ? "chat-shell chat-compact" : "chat-shell"}
      >
        <div className="state-banner chat-empty-state">
          <p className="state-title">未打开会话</p>
          <p className="state-desc">请从左侧会话列表中选择一个会话开始交流。</p>
          <div className="state-actions">
            <button
              type="button"
              className="btn-secondary btn-sm"
              onClick={() => setShowPicker(true)}
            >
              选择会话
            </button>
          </div>
        </div>
      </div>
    );
  }

  const phaseHint = PHASE_HINT[session.phase];
  const draftText = draft?.text ?? "";
  const draftEditable = draft?.editable ?? false;

  const canReturnToList = viewKind === "sideChat" || isCompact;
  const returnToList = () => {
    setShowInspector(false);
    setShowPicker(true);
  };

  return (
    <div
      ref={rootRef}
      className={isCompact ? "chat-shell chat-compact" : "chat-shell"}
      data-density={session.density ?? "comfortable"}
      onKeyDown={(e) => {
        if (e.key === "Escape" && canReturnToList && document.activeElement !== textareaRef.current) {
          returnToList();
        }
      }}
    >
      <header className="chat-header">
        <div className="chat-header-left">
          {canReturnToList && (
            <button
              type="button"
              className="btn-icon btn-xs chat-back-btn"
              onClick={returnToList}
              aria-label="返回会话列表"
              title="返回会话列表"
            >
              <IconChevronLeft size={16} />
            </button>
          )}
          {(() => {
            const hTone = getAvatarTone(
              messagesState.targetId || messagesState.conversationId,
            );
            return (
              <div
                className="chat-header-avatar"
                style={{ backgroundColor: hTone.bg, color: hTone.fg }}
                aria-hidden="true"
              >
                {messagesState.kind === "group" ? (
                  <IconUsers size={16} />
                ) : (
                  getInitials(messagesState.title)
                )}
              </div>
            );
          })()}
          <div className="chat-header-title-row">
            <span className="chat-title" title={messagesState.title}>
              {messagesState.title}
            </span>
            <span className="chat-kind-pill">
              {messagesState.kind === "group" ? "群聊" : "单聊"}
            </span>
          </div>
        </div>
        <div className="chat-header-right">
          {phaseHint && (
            <span className="status-pill status-warn">
              <span className="status-dot" aria-hidden="true" />
              <span>{phaseHint}</span>
            </span>
          )}
          <button
            type="button"
            className={
              showInspector
                ? "btn-icon btn-icon-active"
                : "btn-icon"
            }
            onClick={() => setShowInspector((v) => !v)}
            aria-label="会话详情与设置"
            aria-pressed={showInspector}
            title="会话详情与设置"
          >
            <IconPanelRight size={16} />
          </button>
        </div>
      </header>

      <CiStatusBar
        messages={messagesState.items}
        trustedBotUserIds={session.trustedBotUserIds}
        trustedDomains={session.trustedHostingDomains}
        onJumpToMessage={(localId) => {
          const scroller = scrollRef.current;
          const target = scroller?.querySelector<HTMLElement>(
            `[data-local-id="${CSS.escape(localId)}"]`,
          );
          target?.scrollIntoView({ behavior: "smooth", block: "center" });
        }}
        onOpenExternalLink={onOpenExternalLink}
      />

      {activeAgentTasks.length > 0 && (
        <div className="agent-task-bar" role="status" aria-label="运行中的 Agent 任务">
          {activeAgentTasks.map((task) => (
            <div key={task.taskId} className="agent-task-chip">
              <span
                className={
                  task.status === "waiting_approval"
                    ? "agent-task-dot agent-task-dot-wait"
                    : "agent-task-dot agent-task-dot-run"
                }
              />
              <button
                type="button"
                className="agent-task-jump"
                onClick={() => {
                  const scroller = scrollRef.current;
                  const target = scroller?.querySelector<HTMLElement>(
                    `[data-local-id="${CSS.escape(task.localId)}"]`,
                  );
                  target?.scrollIntoView({ behavior: "smooth", block: "center" });
                }}
                title={`${task.title} (${task.taskId})`}
              >
                <span className="agent-task-title">{task.title}</span>
                <span className="agent-task-stage">{task.stage}</span>
              </button>
              {onExecuteAgentCommand && session.phase === "connected" && (
                <button
                  type="button"
                  className="btn-secondary btn-xs"
                  onClick={() =>
                    onExecuteAgentCommand(`/agent cancel ${task.taskId}`)
                  }
                >
                  取消
                </button>
              )}
            </div>
          ))}
        </div>
      )}

      <div className="chat-workspace">
        <div className="chat-main-column">
          {sharePreview && (
            <SharePreviewPanel
              preview={sharePreview}
              onCancel={onCancelPreview}
              onLogEdit={onLogPreviewEdit}
            />
          )}

          <div
            ref={scrollRef}
            className="chat-messages-scroll"
            onScroll={handleScroll}
            role="log"
            aria-label="消息记录"
          >
        <div className="chat-history-top">
          {messagesState.loadingOlder && (
            <span className="history-hint">正在加载更早消息…</span>
          )}
          {!messagesState.loadingOlder && messagesState.olderError && (
            <div className="history-error">
              <span>{messagesState.olderError}</span>
              <button
                type="button"
                className="btn-secondary btn-xs"
                onClick={triggerLoadOlder}
              >
                重试
              </button>
            </div>
          )}
          {!messagesState.loadingOlder &&
            !messagesState.olderError &&
            messagesState.hasMore &&
            !messagesState.reachedLocalLimit && (
              <button
                type="button"
                className="btn-ghost btn-xs"
                onClick={triggerLoadOlder}
              >
                加载更早消息
              </button>
            )}
          {messagesState.reachedLocalLimit && (
            <span className="history-hint">已达到本地显示上限（最近 200 条）</span>
          )}
          {!messagesState.hasMore &&
            !messagesState.reachedLocalLimit &&
            messagesState.items.length > 0 && (
              <span className="history-hint">已加载全部历史消息</span>
            )}
        </div>

        {messagesState.items.length === 0 && (
          <div className="state-banner">
            <p className="state-desc">暂无消息，发送第一条消息开始沟通。</p>
          </div>
        )}

        {visibleMessages.map((msg, idx) => {
          const parsedAgentCard = !msg.revoked
            ? parseBotCardMessage(msg.text)
            : null;
          const isAgentCard = Boolean(parsedAgentCard?.taskId);
          const prev = idx > 0 ? visibleMessages[idx - 1] : null;
          const dateLabel = formatDateDivider(msg.sendTime);
          const prevDateLabel = prev ? formatDateDivider(prev.sendTime) : null;
          const showDateDivider = dateLabel !== prevDateLabel;
          const grouped =
            !showDateDivider &&
            prev !== null &&
            !prev.revoked &&
            !msg.revoked &&
            prev.senderId === msg.senderId &&
            prev.isSelf === msg.isSelf &&
            msg.sendTime - prev.sendTime < 5 * 60 * 1000;

          if (msg.revoked) {
            const isSelfRevoke =
              msg.isSelf ||
              Boolean(
                session.userId &&
                  msg.revokeOperatorName &&
                  (msg.revokeOperatorName === session.userId ||
                    msg.revokeOperatorName === session.displayName),
              );
            const revokeLabel = isSelfRevoke
              ? "你撤回了一条消息"
              : msg.revokeOperatorName
                ? `${msg.revokeOperatorName} 撤回了一条消息`
                : msg.senderName
                  ? `${msg.senderName} 撤回了一条消息`
                  : "该消息已被撤回";

            return (
              <React.Fragment key={msg.localId}>
                {showDateDivider && (
                  <div className="date-divider">
                    <span>{dateLabel}</span>
                  </div>
                )}
                <div className="msg-revoked-row" data-local-id={msg.localId}>
                  <span className="msg-revoked-pill">{revokeLabel}</span>
                </div>
              </React.Fragment>
            );
          }

          const delivery = DELIVERY_META[msg.deliveryState];
          const canReply = Boolean(msg.serverMsgId && !msg.revoked && msg.deliveryState !== "failed");
          const senderTone = getAvatarTone(msg.senderId || msg.senderName);
          const parsedCi = !msg.revoked && !msg.attachment ? parseCiMessage(msg.text) : null;
          const isBotSender =
            Boolean(parsedCi) ||
            isBotUserId(msg.senderId, session.trustedBotUserIds);
          const memberAvatar = conversationDetail?.members?.find(
            (m) => m.userId === msg.senderId,
          )?.avatarDataUrl;
          const senderAvatarDataUrl =
            memberAvatar ??
            (msg.isSelf ? session.avatarDataUrl ?? undefined : undefined);

          return (
            <React.Fragment key={msg.localId}>
              {showDateDivider && (
                <div className="date-divider">
                  <span>{dateLabel}</span>
                </div>
              )}
              <article
                className={[
                  "msg-row",
                  msg.isSelf ? "msg-row-self" : "msg-row-other",
                  grouped ? "msg-row-grouped" : "",
                  isAgentCard ? "msg-row-agent" : "",
                ]
                  .filter(Boolean)
                  .join(" ")}
                data-local-id={msg.localId}
                onContextMenu={(event) => {
                  const firstAction = event.currentTarget.querySelector<HTMLButtonElement>(".msg-actions button");
                  if (firstAction && !window.getSelection()?.toString()) {
                    event.preventDefault();
                    firstAction.focus({ preventScroll: true });
                  }
                }}
              >
                {!grouped ? (
                  senderAvatarDataUrl ? (
                    <img
                      className="msg-avatar msg-avatar-img"
                      src={senderAvatarDataUrl}
                      alt=""
                    />
                  ) : isBotSender ? (
                    <BotBrandAvatar
                      className="msg-avatar-bot"
                      preset={resolveBotIconPreset({
                        userId: msg.senderId,
                        displayName: msg.senderName,
                        source: parsedCi?.source,
                      })}
                      size={30}
                      radius={9}
                    />
                  ) : (
                    <div
                      className="msg-avatar"
                      style={{ backgroundColor: senderTone.bg, color: senderTone.fg }}
                      aria-hidden="true"
                    >
                      {getInitials(msg.senderName || msg.senderId)}
                    </div>
                  )
                ) : (
                  <div className="msg-avatar-spacer" aria-hidden="true" />
                )}

                <div className="msg-content">
                  {!grouped && (
                    <div className="msg-meta">
                      {messagesState.kind === "group" && !msg.isSelf && (
                        <span className="msg-sender">
                          {msg.senderName || msg.senderId}
                        </span>
                      )}
                      <span className="msg-time">
                        {formatMessageTime(msg.sendTime, true)}
                      </span>
                    </div>
                  )}

                  <div className="msg-bubble-line">
                    {msg.isSelf && !msg.revoked && (
                      <span
                        className={`msg-tick msg-status-${msg.deliveryState}`}
                        title={delivery.label}
                        aria-label={delivery.label}
                      >
                        {msg.deliveryState === "read" ||
                        msg.deliveryState === "delivered" ? (
                          <IconCheckCheck size={14} />
                        ) : msg.deliveryState === "sent" ||
                          msg.deliveryState === "committed" ||
                          msg.deliveryState === "broker_accepted" ? (
                          <IconCheck size={13} />
                        ) : null}
                      </span>
                    )}

                    <div className={isAgentCard ? "msg-bubble msg-bubble-agent" : "msg-bubble"}>
                      {!msg.revoked && msg.replyToMsgId && (
                        <blockquote className="msg-quote">{msg.replyToPreview || "引用消息"}</blockquote>
                      )}
                      {msg.revoked ? (
                        <div className="msg-revoked">
                          {msg.revokeOperatorName
                            ? `${msg.revokeOperatorName} 撤回了一条消息`
                            : "该消息已被撤回"}
                        </div>
                      ) : msg.attachment ? (
                        <AttachmentCard
                          message={msg}
                          attachment={msg.attachment}
                          media={attachmentMediaByLocalId[msg.localId]}
                          onLoadMedia={onLoadAttachmentMedia}
                          onDownload={onDownloadAttachment}
                        />
                      ) : (
                        <>
                          <BotCard
                            message={msg}
                            trustedBotUserIds={session.trustedBotUserIds}
                            trustedDomains={session.trustedHostingDomains}
                            onOpenExternalLink={onOpenExternalLink}
                            onOpenFileLink={onOpenFileLink}
                            onReviewAgentChanges={onReviewAgentChanges}
                            onExecuteCommand={
                              session.phase === "connected"
                                ? onExecuteAgentCommand
                                : undefined
                            }
                            onCopyText={onCopyText}
                          />
                          <CiCard
                            message={msg}
                            trustedBotUserIds={session.trustedBotUserIds}
                            trustedDomains={session.trustedHostingDomains}
                            onOpenExternalLink={onOpenExternalLink}
                            onCopyText={onCopyText}
                          />
                          <CodeCard message={msg} onLocate={onLocate} />
                          <PlainTextOrNothing
                            message={msg}
                            trustedBotUserIds={session.trustedBotUserIds}
                            trustedDomains={session.trustedHostingDomains}
                            activeRepoKey={session.activeRepoKey}
                            onOpenExternalLink={onOpenExternalLink}
                            onCopyText={onCopyText}
                          />
                        </>
                      )}
                    </div>
                    {!msg.revoked && (
                      <div role="group" aria-label="消息操作" className="msg-actions">
                        <button
                          type="button"
                          title={copiedLocalId === msg.localId ? "已复制" : "复制"}
                          aria-label={copiedLocalId === msg.localId ? "已复制" : "复制消息"}
                          onClick={() => handleCopyMessage(msg)}
                        >
                          {copiedLocalId === msg.localId ? <IconCheck size={13} /> : <Copy size={13} />}
                        </button>
                        {canReply && (
                          <button type="button" title="引用回复" aria-label="引用回复" disabled={!draftEditable || session.phase !== "connected"}
                            onClick={() => { setReplyId(msg.serverMsgId); textareaRef.current?.focus(); }}>
                            <CornerUpLeft size={13} />
                          </button>
                        )}
                        {msg.isSelf && canReply && (
                          <button
                            type="button"
                            className={
                              confirmRevokeId === msg.serverMsgId
                                ? "msg-revoke-action msg-revoke-confirm"
                                : "msg-revoke-action"
                            }
                            title={confirmRevokeId === msg.serverMsgId ? "再次点击确认撤回" : "撤回消息"}
                            aria-label={confirmRevokeId === msg.serverMsgId ? "确认撤回消息" : "撤回消息"}
                            disabled={session.phase !== "connected"}
                            onClick={() => handleRevokeClick(messagesState.conversationId, msg.serverMsgId!)}
                          >
                            {confirmRevokeId === msg.serverMsgId ? "确认?" : <Undo2 size={13} />}
                          </button>
                        )}
                      </div>
                    )}
                  </div>

                  {msg.isSelf && !msg.revoked && msg.deliveryState === "failed" && (
                    <div className="msg-status msg-status-failed">
                      <span>{delivery.label}</span>
                      {msg.failReason && (
                        <span className="msg-fail-reason">{msg.failReason}</span>
                      )}
                      {msg.canRetry && msg.clientMsgId && (
                        <button
                          type="button"
                          className="btn-secondary btn-xs msg-retry-btn"
                          onClick={() => onRetryMessage(msg.clientMsgId!)}
                        >
                          重试
                        </button>
                      )}
                    </div>
                  )}
                </div>
              </article>
            </React.Fragment>
          );
        })}
        {visibleLiveTurns.map((turn) => (
          <div key={turn.taskId} className="agent-live-turn-card" role="status">
            <div className="agent-live-turn-header">
              <span>{turn.agentName}</span>
              <span className="agent-live-turn-status">
                {turn.status === "waiting_approval"
                  ? "等待审批"
                  : turn.status === "running"
                    ? "执行中…"
                    : turn.status === "succeeded"
                      ? "已完成"
                      : turn.status === "cancelled"
                        ? "已取消"
                        : "执行失败"}
              </span>
            </div>
            {turn.steps.length > 0 && (
              <div className="agent-live-turn-steps">
                {turn.steps.slice(-5).map((step, idx) => (
                  <div key={`${step.kind}-${idx}`}>· {step.label}</div>
                ))}
              </div>
            )}
            {turn.streamingText && (
              <div className="agent-live-turn-text">{turn.streamingText}</div>
            )}
            {turn.pendingPermission && (
              <div className="agent-perm-card">
                <div className="agent-perm-summary">
                  <strong>{turn.pendingPermission.toolName}</strong>：{turn.pendingPermission.summary}
                </div>
                <div className="agent-perm-actions">
                  <button
                    type="button"
                    className="agent-perm-btn-allow"
                    onClick={() =>
                      onResolveAgentPermission?.(turn.pendingPermission!.nonce, "once")
                    }
                  >
                    允许一次
                  </button>
                  <button
                    type="button"
                    className="agent-perm-btn-session"
                    onClick={() =>
                      onResolveAgentPermission?.(turn.pendingPermission!.nonce, "session")
                    }
                  >
                    本会话始终允许
                  </button>
                  <button
                    type="button"
                    className="agent-perm-btn-deny"
                    onClick={() =>
                      onResolveAgentPermission?.(turn.pendingPermission!.nonce, "deny")
                    }
                  >
                    拒绝
                  </button>
                </div>
              </div>
            )}
          </div>
        ))}
          </div>

          <footer className="chat-composer" ref={composerRef}>
            {filteredMentions.length > 0 && (
              <div
                className="mention-popover"
                role="listbox"
                aria-label="提及机器人或群成员"
              >
                {filteredMentions.map((item, idx) => (
                  <button
                    key={item.userId}
                    type="button"
                    role="option"
                    aria-selected={idx === mentionIndex}
                    className={
                      idx === mentionIndex
                        ? "mention-item mention-item-active"
                        : "mention-item"
                    }
                    onMouseDown={(e) => {
                      e.preventDefault();
                      applyMention(item);
                    }}
                  >
                    {item.isBot ? (
                      <BotBrandAvatar
                        preset={resolveBotIconPreset({
                          userId: item.userId,
                          displayName: item.displayName,
                        })}
                        size={20}
                        radius={6}
                      />
                    ) : (
                      <span className="mention-avatar-fallback" aria-hidden="true">
                        {getInitials(item.displayName)}
                      </span>
                    )}
                    <span className="mention-name">{item.displayName}</span>
                    {item.isBot && (
                      <span
                        className={
                          isAgentBot({
                            userId: item.userId,
                            displayName: item.displayName,
                          })
                            ? "badge badge-amber-soft"
                            : "badge badge-bot"
                        }
                      >
                        {isAgentBot({
                          userId: item.userId,
                          displayName: item.displayName,
                        })
                          ? "Agent"
                          : "Bot"}
                      </span>
                    )}
                  </button>
                ))}
              </div>
            )}
            {showEmojiPicker && (
              <div
                className="emoji-popover"
                role="dialog"
                aria-label="选择表情"
              >
                <div className="emoji-tabs" role="tablist" aria-label="表情分类">
                  {EMOJI_GROUPS.map((group) => (
                    <button
                      key={group.id}
                      type="button"
                      role="tab"
                      aria-selected={emojiGroupId === group.id}
                      className={
                        emojiGroupId === group.id
                          ? "emoji-tab emoji-tab-active"
                          : "emoji-tab"
                      }
                      onClick={() => setEmojiGroupId(group.id)}
                    >
                      {group.label}
                    </button>
                  ))}
                </div>
                <div className="emoji-grid">
                  {(
                    EMOJI_GROUPS.find((g) => g.id === emojiGroupId) ??
                    EMOJI_GROUPS[0]
                  ).items.map((emoji) => (
                    <button
                      key={emoji}
                      type="button"
                      className="emoji-item"
                      onClick={() => handleInsertEmoji(emoji)}
                      aria-label={`插入表情 ${emoji}`}
                    >
                      {emoji}
                    </button>
                  ))}
                </div>
              </div>
            )}
            {!draftEditable && (
              <div className="composer-readonly-note">
                当前视图为只读（草稿正在另一窗口编辑，聚焦此处后可接管编辑）。
              </div>
            )}
            {draft?.conflict && (
              <div className="composer-readonly-note composer-conflict-note">
                检测到草稿版本冲突，已同步为最新内容。
              </div>
            )}
            <div className="composer-box">
              {activeReply && (
                <div className="composer-reply">
                  <span><strong>回复 {activeReply.senderName || activeReply.senderId}</strong> {messageContent(activeReply).slice(0, 80)}</span>
                  <button type="button" className="btn-icon btn-xs" aria-label="取消引用" title="取消引用"
                    onClick={clearReply}>
                    <IconX size={14} />
                  </button>
                </div>
              )}
              <div className="composer-box-toolbar" aria-label="快捷分享工具栏">
                <button
                  type="button"
                  className={
                    showEmojiPicker
                      ? "composer-tool-icon-btn composer-tool-icon-btn-active"
                      : "composer-tool-icon-btn"
                  }
                  disabled={!draftEditable}
                  onClick={() => setShowEmojiPicker((prev) => !prev)}
                  title="插入表情"
                  aria-label="插入表情"
                  aria-expanded={showEmojiPicker}
                >
                  <Smile size={15} strokeWidth={1.6} />
                  {!isCompact && <span>表情</span>}
                </button>
                <button
                  type="button"
                  className="composer-tool-icon-btn"
                  disabled={session.phase !== "connected"}
                  onClick={() => onUiAction("sendAttachment")}
                  title="发送图片、语音、视频或文件"
                  aria-label="发送附件"
                >
                  <IconPaperclip size={15} />
                  {!isCompact && <span>附件</span>}
                </button>
                <button
                  type="button"
                  className="composer-tool-icon-btn"
                  disabled={
                    session.phase !== "connected" ||
                    !session.workspaceTrusted ||
                    !session.gitAvailable
                  }
                  onClick={() => onUiAction("shareCommit")}
                  title={
                    !session.workspaceTrusted
                      ? "未受信任工作区已禁用提交分享"
                      : !session.gitAvailable
                        ? "当前工作区未检测到 Git 仓库"
                        : "选择最近 Commit 摘要分享到会话"
                  }
                  aria-label="分享 Commit"
                >
                  <IconGitCommit size={15} />
                  {!isCompact && <span>Commit</span>}
                </button>
                <button
                  type="button"
                  className="composer-tool-icon-btn"
                  disabled={
                    session.phase !== "connected" ||
                    !session.workspaceTrusted ||
                    !session.gitAvailable
                  }
                  onClick={() => onUiAction("shareDiff")}
                  title={
                    !session.workspaceTrusted
                      ? "未受信任工作区已禁用 Diff 分享"
                      : !session.gitAvailable
                        ? "当前工作区未检测到 Git 仓库"
                        : "选择单文件单个 Diff Hunk 分享到会话"
                  }
                  aria-label="分享 Diff 改动块"
                >
                  <IconGitCompare size={15} />
                  {!isCompact && <span>Diff</span>}
                </button>
                <button
                  type="button"
                  className="composer-tool-icon-btn"
                  disabled={
                    session.phase !== "connected" || !session.workspaceTrusted
                  }
                  onClick={() => onUiAction("shareLog")}
                  title={
                    !session.workspaceTrusted
                      ? "未受信任工作区已禁用日志分享"
                      : "从选区或剪贴板自动脱敏后分享日志"
                  }
                  aria-label="分享脱敏日志"
                >
                  <IconFileText size={15} />
                  {!isCompact && <span>脱敏日志</span>}
                </button>
              </div>
              <div className="composer-box-body">
                <textarea
                  ref={textareaRef}
                  className="composer-textarea"
                  value={draftText}
                  onChange={(e) => {
                    if (!draft) {
                      return;
                    }
                    onDraftChange(draft.draftVersion, e.target.value);
                    detectMention(
                      e.target.value,
                      e.target.selectionStart ?? e.target.value.length,
                    );
                  }}
                  onClick={(e) =>
                    detectMention(
                      e.currentTarget.value,
                      e.currentTarget.selectionStart ?? e.currentTarget.value.length,
                    )
                  }
                  onKeyDown={handleComposerKeyDown}
                  onCompositionStart={handleCompositionStart}
                  onCompositionEnd={handleCompositionEnd}
                  disabled={!draftEditable}
                  placeholder={
                    session.phase !== "connected"
                      ? "离线中，可继续编辑草稿，重连后发送…"
                      : activeAgentThread
                        ? `直接向 ${activeAgentThread.activeAgentId} 发指令（免 @，${sendHint}）…`
                        : `给 ${messagesState.title} 发消息（${sendHint}）…`
                  }
                  rows={isCompact ? 2 : 2}
                  aria-label="输入消息"
                />
                <button
                  type="button"
                  className={
                    canSend
                      ? "composer-send-btn-amber"
                      : "composer-send-btn-ghost"
                  }
                  disabled={!canSend}
                  onClick={submitDraft}
                  title="发送消息"
                  aria-label="发送消息"
                >
                  <IconArrowUp size={16} />
                </button>
              </div>
            </div>
            {activeAgentThread && (
              <div className="agent-capsule-bar" aria-label="Agent Thread 控制栏">
                <select
                  className="agent-capsule-select"
                  value={activeAgentThread.activeAgentId}
                  aria-label="切换 Agent 引擎"
                  onChange={(e) =>
                    onUpdateAgentThread?.({
                      conversationId: activeAgentThread.conversationId,
                      activeAgentId: e.target.value,
                    })
                  }
                >
                  <option value="agy">Antigravity (agy)</option>
                  <option value="opencode">OpenCode</option>
                  <option value="claude-code-acp">Claude Code</option>
                  <option value="codex-acp">Codex</option>
                </select>
                <select
                  className="agent-capsule-select"
                  value={activeAgentThread.permissionMode}
                  aria-label="切换权限档位"
                  onChange={(e) =>
                    onUpdateAgentThread?.({
                      conversationId: activeAgentThread.conversationId,
                      permissionMode: e.target.value as AgentPermissionMode,
                    })
                  }
                >
                  <option value="plan">Plan 只读</option>
                  <option value="ask">Ask 审批</option>
                  <option value="auto">Auto 自动</option>
                </select>
                <button
                  type="button"
                  className={
                    activeAgentThread.useWorktree
                      ? "agent-capsule-btn"
                      : "agent-capsule-btn-muted"
                  }
                  onClick={() =>
                    onUpdateAgentThread?.({
                      conversationId: activeAgentThread.conversationId,
                      useWorktree: !activeAgentThread.useWorktree,
                    })
                  }
                >
                  {activeAgentThread.useWorktree ? "Worktree" : "当前目录"}
                </button>
                <button
                  type="button"
                  className="agent-capsule-btn-muted"
                  onClick={() => onResetAgentThread?.(activeAgentThread.conversationId)}
                  title="重置 ACP 会话上下文"
                >
                  /new
                </button>
                {(activeAgentThread.useWorktree || activeAgentThread.worktreePath) && (
                  <>
                    <button
                      type="button"
                      className="agent-capsule-btn"
                      onClick={() =>
                        onThreadWorktreeAction?.({
                          conversationId: activeAgentThread.conversationId,
                          action: "diff",
                        })
                      }
                    >
                      Review
                    </button>
                    <button
                      type="button"
                      className="agent-capsule-btn-muted"
                      onClick={() =>
                        onThreadWorktreeAction?.({
                          conversationId: activeAgentThread.conversationId,
                          action: "commit",
                        })
                      }
                    >
                      提交
                    </button>
                    <button
                      type="button"
                      className="agent-capsule-btn-muted"
                      onClick={() =>
                        onThreadWorktreeAction?.({
                          conversationId: activeAgentThread.conversationId,
                          action: "merge",
                        })
                      }
                    >
                      合并
                    </button>
                    <button
                      type="button"
                      className="agent-capsule-btn-muted"
                      onClick={() =>
                        onThreadWorktreeAction?.({
                          conversationId: activeAgentThread.conversationId,
                          action: "cleanup",
                        })
                      }
                    >
                      清理
                    </button>
                  </>
                )}
                {agentDaemonConnected === false && (
                  <span className="agent-live-turn-status">守护进程离线</span>
                )}
              </div>
            )}
          </footer>
        </div>

        {showInspector && (
          <ConversationSettingsPanel
            detail={
              conversationDetail &&
              conversationDetail.conversationId === messagesState.conversationId
                ? conversationDetail
                : null
            }
            messages={messagesState.items}
            session={session}
            overlay={!isWideInspector}
            onClose={() => setShowInspector(false)}
            onRefresh={onLoadConversationDetail}
            onUpdatePref={onUpdateConversationPref}
            onConversationAction={onConversationAction}
            onGroupMemberAction={onGroupMemberAction}
            onCopyText={onCopyText}
            onManageTrustedBot={onManageTrustedBot}
          />
        )}
      </div>
    </div>
  );
};

const PlainTextOrNothing: React.FC<{
  message: MessageProjection;
  trustedBotUserIds?: string[];
  trustedDomains?: string[];
  activeRepoKey?: string;
  onOpenExternalLink: (url: string) => void;
  onCopyText: (text: string) => void;
}> = ({
  message,
  trustedBotUserIds,
  trustedDomains,
  activeRepoKey,
  onOpenExternalLink,
  onCopyText,
}) => {
  const isShareCard = useMemo(
    () => parseShareMessage(message.text) !== null,
    [message.text],
  );
  const isHandledByCiCard = useMemo(() => {
    if (parseCiMessage(message.text) === null && parseBotCardMessage(message.text) === null) {
      return false;
    }
    const allowlist = normalizeTrustedBotUserIds(trustedBotUserIds);
    return allowlist.length === 0 || isTrustedCiSender(message.senderId, allowlist);
  }, [message.senderId, message.text, trustedBotUserIds]);

  if (isShareCard || isHandledByCiCard) {
    return null;
  }
  return (
    <>
      <div className="msg-text">{message.text}</div>
      <LinkCardList
        text={message.text}
        trustedDomains={trustedDomains}
        activeRepoKey={activeRepoKey}
        onOpenExternalLink={onOpenExternalLink}
        onCopyText={onCopyText}
      />
    </>
  );
};
