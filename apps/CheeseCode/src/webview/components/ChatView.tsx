import React, {
  useCallback,
  useEffect,
  useLayoutEffect,
  useMemo,
  useRef,
  useState,
} from "react";
import type {
  ConnectionPhase,
  ConversationProjection,
  MessageDeliveryState,
  MessageProjection,
  SessionStatusPayload,
  SharePreviewProjection,
  UiActionKind,
} from "../../shared/events";
import { CodeCard } from "./CodeCard";
import { ConversationListView } from "./ConversationListView";
import { SharePreviewPanel } from "./SharePreviewPanel";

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
  conversationsLoading: boolean;
  conversationsError?: string;
  messagesState: MessagesState | null;
  draft: DraftState | null;
  sharePreview: SharePreviewProjection | null;
  onOpenConversation: (conversationId: string) => void;
  onLoadOlder: (earliestSeq: number) => void;
  onDraftChange: (draftVersion: number, text: string) => void;
  onSendText: (draftVersion: number) => void;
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
  onUiAction: (action: UiActionKind) => void;
}

const DELIVERY_META: Record<MessageDeliveryState, { icon: string; label: string }> = {
  sending: { icon: "◔", label: "发送中" },
  broker_accepted: { icon: "◌", label: "已受理" },
  sent: { icon: "✓", label: "已提交" },
  committed: { icon: "✓", label: "已提交" },
  delivered: { icon: "✓✓", label: "已送达" },
  read: { icon: "✓✓", label: "已读" },
  failed: { icon: "!", label: "发送失败" },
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

export const ChatView: React.FC<ChatViewProps> = ({
  viewKind,
  session,
  conversations,
  conversationsLoading,
  conversationsError,
  messagesState,
  draft,
  sharePreview,
  onOpenConversation,
  onLoadOlder,
  onDraftChange,
  onSendText,
  onRetryMessage,
  onFocusChange,
  onAtBottomChange,
  onCancelPreview,
  onLogPreviewEdit,
  onLocate,
  onUiAction,
}) => {
  const rootRef = useRef<HTMLDivElement>(null);
  const scrollRef = useRef<HTMLDivElement>(null);
  const textareaRef = useRef<HTMLTextAreaElement>(null);

  const [isCompact, setIsCompact] = useState<boolean>(viewKind === "sideChat");
  const [showPicker, setShowPicker] = useState<boolean>(false);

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
    };
    updateWidth(el.getBoundingClientRect().width);
    const observer = new ResizeObserver((entries) => {
      for (const entry of entries) {
        updateWidth(entry.contentRect.width);
      }
    });
    observer.observe(el);
    return () => observer.disconnect();
  }, []);

  // Release double-send lock when draftVersion advances or text changes
  useEffect(() => {
    if (
      sendingDraftVersion !== null &&
      draft &&
      draft.draftVersion !== sendingDraftVersion
    ) {
      setSendingDraftVersion(null);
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
    draft!.editable &&
    session.phase === "connected" &&
    draft!.text.trim().length > 0 &&
    sendingDraftVersion !== draft!.draftVersion;

  const submitDraft = () => {
    if (!draft || !canSend) {
      return;
    }
    setSendingDraftVersion(draft.draftVersion);
    onSendText(draft.draftVersion);
  };

  const handleComposerKeyDown = (e: React.KeyboardEvent<HTMLTextAreaElement>) => {
    if (e.key === "Escape") {
      if (isCompact) {
        e.preventDefault();
        setShowPicker(true);
      } else {
        textareaRef.current?.blur();
      }
      return;
    }

    if (e.key === "Enter" && !e.shiftKey) {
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
          loading={conversationsLoading}
          error={conversationsError}
          activeConversationId={messagesState?.conversationId}
          compact={isCompact}
          onOpen={handleOpenFromPicker}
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

  return (
    <div
      ref={rootRef}
      className={isCompact ? "chat-shell chat-compact" : "chat-shell"}
      onKeyDown={(e) => {
        if (e.key === "Escape" && isCompact && document.activeElement !== textareaRef.current) {
          setShowPicker(true);
        }
      }}
    >
      <header className="chat-header">
        <div className="chat-header-left">
          {isCompact && (
            <button
              type="button"
              className="btn-ghost btn-xs chat-back-btn"
              onClick={() => setShowPicker(true)}
              aria-label="返回会话列表"
            >
              ← 返回
            </button>
          )}
          <div className="chat-header-info">
            <span className="chat-title" title={messagesState.title}>
              {messagesState.title}
            </span>
            <span className="chat-subtitle">
              {messagesState.kind === "group" ? "群聊" : "单聊"}
              {!isCompact && messagesState.targetId ? ` · ${messagesState.targetId}` : ""}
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
        </div>
      </header>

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

        {messagesState.items.map((msg, idx) => {
          const prev = idx > 0 ? messagesState.items[idx - 1] : null;
          const dateLabel = formatDateDivider(msg.sendTime);
          const prevDateLabel = prev ? formatDateDivider(prev.sendTime) : null;
          const showDateDivider = dateLabel !== prevDateLabel;
          const grouped =
            !showDateDivider &&
            prev !== null &&
            prev.senderId === msg.senderId &&
            prev.isSelf === msg.isSelf &&
            msg.sendTime - prev.sendTime < 5 * 60 * 1000;

          const delivery = DELIVERY_META[msg.deliveryState];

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
                ]
                  .filter(Boolean)
                  .join(" ")}
                data-local-id={msg.localId}
              >
                {!grouped && (
                  <div className="msg-meta">
                    <span className="msg-sender">{msg.senderName || msg.senderId}</span>
                    <span className="msg-time">
                      {formatMessageTime(msg.sendTime, isCompact)}
                    </span>
                  </div>
                )}

                <div className="msg-bubble">
                  {msg.revoked ? (
                    <div className="msg-revoked">
                      {msg.revokeOperatorName
                        ? `${msg.revokeOperatorName} 撤回了一条消息`
                        : "该消息已被撤回"}
                    </div>
                  ) : (
                    <>
                      <CodeCard message={msg} onLocate={onLocate} />
                      <PlainTextOrNothing message={msg} />
                    </>
                  )}
                </div>

                {msg.isSelf && !msg.revoked && (
                  <div
                    className={`msg-status msg-status-${msg.deliveryState}`}
                  >
                    <span aria-hidden="true">{delivery.icon}</span>
                    <span>{delivery.label}</span>
                    {msg.deliveryState === "failed" && msg.failReason && (
                      <span className="msg-fail-reason">{msg.failReason}</span>
                    )}
                    {msg.deliveryState === "failed" &&
                      msg.canRetry &&
                      msg.clientMsgId && (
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
              </article>
            </React.Fragment>
          );
        })}
      </div>

      <footer className="chat-composer">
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
        <div className="composer-row">
          <textarea
            ref={textareaRef}
            className="composer-textarea"
            value={draftText}
            onChange={(e) => {
              if (!draft) {
                return;
              }
              onDraftChange(draft.draftVersion, e.target.value);
            }}
            onKeyDown={handleComposerKeyDown}
            onCompositionStart={handleCompositionStart}
            onCompositionEnd={handleCompositionEnd}
            disabled={!draftEditable || session.phase !== "connected"}
            placeholder={
              session.phase !== "connected"
                ? phaseHint || "离线中…"
                : "输入消息，Enter 发送，Shift+Enter 换行"
            }
            rows={isCompact ? 2 : 3}
            aria-label="输入消息"
          />
          <button
            type="button"
            className="btn-primary composer-send-btn"
            disabled={!canSend}
            onClick={submitDraft}
          >
            {sendingDraftVersion !== null && sendingDraftVersion === draft?.draftVersion
              ? "发送中"
              : "发送"}
          </button>
        </div>
      </footer>
    </div>
  );
};

// Avoid re-running parseShareMessage inside ChatView unnecessarily by delegating plain-text check cleanly.
import { parseShareMessage } from "../../shared/shareFormat";

const PlainTextOrNothing: React.FC<{ message: MessageProjection }> = ({
  message,
}) => {
  const isShareCard = useMemo(
    () => parseShareMessage(message.text) !== null,
    [message.text],
  );
  if (isShareCard) {
    return null;
  }
  return <div className="msg-text">{message.text}</div>;
};
