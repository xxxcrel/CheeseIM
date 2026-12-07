import { useEffect, useMemo, useRef } from "react";
import { useVirtualizer } from "@tanstack/react-virtual";
import {
  AlertCircle,
  Check,
  CheckCheck,
  Clock,
  CornerUpLeft,
  Loader2,
  PanelRight,
  Send,
  Undo2,
  UsersRound,
  X,
} from "lucide-react";
import { useWebStore } from "../store/webStore";
import type { MessageRecord } from "../types/im";
import {
  formatDateDivider,
  formatMessageTime,
  getInitials,
  isSameCalendarDay,
} from "../utils/format";

type TimelineRow =
  | { type: "date"; key: string; label: string }
  | {
      type: "message";
      key: string;
      msg: MessageRecord;
      isSelf: boolean;
      groupedWithPrev: boolean;
    };

export function ChatPane() {
  const session = useWebStore((s) => s.session);
  const conversations = useWebStore((s) => s.conversations);
  const activeConversationId = useWebStore((s) => s.activeConversationId);
  const activeMessages = useWebStore((s) => s.activeMessages);
  const loadingMessages = useWebStore((s) => s.loadingMessages);
  const loadingOlder = useWebStore((s) => s.loadingOlder);
  const hasMoreOlder = useWebStore((s) => s.hasMoreOlder);
  const typingByConv = useWebStore((s) => s.typingByConv);
  const draftsByConv = useWebStore((s) => s.draftsByConv);
  const replyTarget = useWebStore((s) => s.replyTarget);
  const inspectorOpen = useWebStore((s) => s.inspectorOpen);
  const preferences = useWebStore((s) => s.preferences);

  const setInspectorOpen = useWebStore((s) => s.setInspectorOpen);
  const setDraft = useWebStore((s) => s.setDraft);
  const setReplyTarget = useWebStore((s) => s.setReplyTarget);
  const sendText = useWebStore((s) => s.sendText);
  const revokeMessage = useWebStore((s) => s.revokeMessage);
  const loadOlderMessages = useWebStore((s) => s.loadOlderMessages);
  const sendTyping = useWebStore((s) => s.sendTyping);

  const activeConv = useMemo(
    () => conversations.find((c) => c.conversationId === activeConversationId) ?? null,
    [conversations, activeConversationId],
  );

  const rows = useMemo<TimelineRow[]>(() => {
    const out: TimelineRow[] = [];
    let prevMsg: MessageRecord | null = null;
    for (const msg of activeMessages) {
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

      out.push({
        type: "message",
        key: msg.localId,
        msg,
        isSelf: msg.senderId === session?.userId,
        groupedWithPrev,
      });
      prevMsg = msg;
    }
    return out;
  }, [activeMessages, session?.userId]);

  const scrollParentRef = useRef<HTMLDivElement | null>(null);
  const lastTypingSentAtRef = useRef<number>(0);
  const typingStopTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);
  const prevRowCountRef = useRef<number>(0);
  const prevConvIdRef = useRef<string>("");

  const virtualizer = useVirtualizer({
    count: rows.length,
    getScrollElement: () => scrollParentRef.current,
    estimateSize: (index) => (rows[index]?.type === "date" ? 34 : 68),
    overscan: 8,
  });

  // 切换会话或新消息到达时滚到底部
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
    return () => {
      if (typingStopTimerRef.current) clearTimeout(typingStopTimerRef.current);
    };
  }, [activeConversationId]);

  if (!activeConv) {
    return (
      <main
        className="flex-1 h-full flex flex-col items-center justify-center p-8"
        style={{ background: "var(--bg-canvas)" }}
      >
        <div className="max-w-xs text-center">
          <div
            className="w-10 h-10 mx-auto mb-3 rounded-[8px] flex items-center justify-center text-sm font-semibold"
            style={{ background: "var(--bg-surface)", color: "var(--ink-secondary)" }}
          >
            IM
          </div>
          <p className="text-sm font-medium m-0" style={{ color: "var(--ink-primary)" }}>
            选择一个会话开始沟通
          </p>
          <p className="text-xs mt-1.5 m-0" style={{ color: "var(--ink-secondary)" }}>
            按 <kbd className="font-mono-tabular px-1 py-0.5 rounded" style={{ background: "var(--bg-surface)" }}>⌘K</kbd> 快速检索会话或缓存消息。
          </p>
        </div>
      </main>
    );
  }

  const draft = draftsByConv[activeConv.conversationId] ?? "";
  const typing = typingByConv[activeConv.conversationId];

  const handleDraftChange = (val: string) => {
    setDraft(activeConv.conversationId, val);
    const now = Date.now();
    if (val.trim() && now - lastTypingSentAtRef.current > 3500) {
      lastTypingSentAtRef.current = now;
      sendTyping(activeConv.conversationId, true);
    }
    if (typingStopTimerRef.current) clearTimeout(typingStopTimerRef.current);
    typingStopTimerRef.current = setTimeout(() => {
      sendTyping(activeConv.conversationId, false);
    }, 3000);
  };

  const handleSend = () => {
    if (!draft.trim()) return;
    if (typingStopTimerRef.current) {
      clearTimeout(typingStopTimerRef.current);
      typingStopTimerRef.current = null;
    }
    sendTyping(activeConv.conversationId, false);
    void sendText(activeConv.conversationId, draft);
  };

  const handleKeyDown = (e: React.KeyboardEvent<HTMLTextAreaElement>) => {
    if (e.nativeEvent.isComposing) return;
    if (preferences.sendKey === "enter") {
      if (e.key === "Enter" && !e.shiftKey) {
        e.preventDefault();
        handleSend();
      }
    } else if (e.key === "Enter" && (e.metaKey || e.ctrlKey)) {
      e.preventDefault();
      handleSend();
    }
  };

  const renderDeliveryBadge = (msg: MessageRecord) => {
    if (msg.deliveryState === "failed") {
      return (
        <span className="inline-flex items-center gap-0.5" style={{ color: "var(--status-danger)" }} title="发送失败">
          <AlertCircle size={12} />
        </span>
      );
    }
    if (msg.deliveryState === "sending") {
      return (
        <span title="发送中" style={{ color: "var(--ink-tertiary)" }}>
          <Clock size={11} />
        </span>
      );
    }
    if (msg.deliveryState === "read") {
      return (
        <span title="对方已读" style={{ color: "var(--accent)" }}>
          <CheckCheck size={13} />
        </span>
      );
    }
    if (msg.deliveryState === "delivered") {
      return (
        <span title="已送达" style={{ color: "var(--ink-tertiary)" }}>
          <CheckCheck size={13} />
        </span>
      );
    }
    return (
      <span title="服务端已受理" style={{ color: "var(--ink-tertiary)" }}>
        <Check size={12} />
      </span>
    );
  };

  return (
    <main
      className="flex-1 min-w-0 h-full flex flex-col"
      style={{ background: "var(--bg-canvas)" }}
    >
      {/* 会话顶栏 */}
      <header
        className="h-12 px-4 shrink-0 flex items-center justify-between gap-3"
        style={{ borderBottom: "1px solid var(--border-hairline)" }}
      >
        <div className="min-w-0 flex items-center gap-2.5">
          <div
            className="w-7 h-7 rounded-[6px] shrink-0 flex items-center justify-center text-xs font-medium"
            style={{ background: "var(--bg-surface)", color: "var(--ink-primary)" }}
          >
            {activeConv.kind === "group" ? (
              <UsersRound size={14} />
            ) : (
              getInitials(activeConv.title || activeConv.targetId)
            )}
          </div>
          <div className="min-w-0">
            <div className="flex items-center gap-2">
              <h2 className="text-sm font-semibold truncate m-0">
                {activeConv.title || activeConv.targetId}
              </h2>
              <span
                className="text-[11px] px-1.5 py-0.2 rounded font-mono-tabular"
                style={{ background: "var(--bg-surface)", color: "var(--ink-secondary)" }}
              >
                {activeConv.kind === "group" ? "群聊" : "单聊"}
              </span>
            </div>
          </div>
        </div>

        <div className="flex items-center gap-2 shrink-0">
          <span
            className="text-[11px] font-mono-tabular hidden sm:inline"
            style={{ color: "var(--ink-tertiary)" }}
          >
            seq {activeConv.maxSeq}
          </span>
          <button
            type="button"
            className="editorial-icon-btn"
            title={inspectorOpen ? "收起会话详情" : "展开会话详情"}
            onClick={() => setInspectorOpen(!inspectorOpen)}
            style={
              inspectorOpen
                ? { background: "var(--accent-soft)", color: "var(--accent)" }
                : undefined
            }
          >
            <PanelRight size={16} />
          </button>
        </div>
      </header>

      {/* 虚拟化消息区 */}
      <div ref={scrollParentRef} className="flex-1 overflow-y-auto px-5 py-4">
        {hasMoreOlder && (
          <div className="flex justify-center mb-3">
            <button
              type="button"
              disabled={loadingOlder}
              onClick={() => void loadOlderMessages()}
              className="editorial-btn-secondary text-xs py-1 px-3"
            >
              {loadingOlder ? (
                <>
                  <Loader2 size={12} className="animate-spin" />
                  正在加载更早消息...
                </>
              ) : (
                "加载更早消息"
              )}
            </button>
          </div>
        )}

        {loadingMessages && rows.length === 0 ? (
          <div className="py-12 flex items-center justify-center gap-2 text-xs" style={{ color: "var(--ink-secondary)" }}>
            <Loader2 size={14} className="animate-spin" />
            正在同步会话历史...
          </div>
        ) : rows.length === 0 ? (
          <div className="py-12 text-center text-xs" style={{ color: "var(--ink-tertiary)" }}>
            暂无消息记录，发送第一条消息开始对话。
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
                    <div className="flex items-center justify-center py-2.5">
                      <span
                        className="text-[11px] px-2.5 py-0.5 rounded-full tabular-nums"
                        style={{ background: "var(--bg-surface)", color: "var(--ink-tertiary)" }}
                      >
                        {row.label}
                      </span>
                    </div>
                  ) : row.msg.revoked ? (
                    <div className="flex justify-center py-1.5">
                      <span
                        className="text-xs px-2.5 py-1 rounded-[6px]"
                        style={{ background: "var(--bg-surface)", color: "var(--ink-tertiary)" }}
                      >
                        {row.msg.revokeOperatorUserId === session?.userId
                          ? "你撤回了一条消息"
                          : `${row.msg.revokeOperatorName || row.msg.senderName || "对方"} 撤回了一条消息`}
                      </span>
                    </div>
                  ) : (
                    <div
                      className={`group flex gap-2.5 ${row.isSelf ? "flex-row-reverse" : "flex-row"} ${
                        row.groupedWithPrev
                          ? preferences.density === "compact"
                            ? "pt-0.5 pb-0.5"
                            : "pt-1 pb-1"
                          : preferences.density === "compact"
                            ? "pt-2.5 pb-0.5"
                            : "pt-3.5 pb-1"
                      }`}
                    >
                      {/* 头像占位或显示 */}
                      <div className="w-7 shrink-0">
                        {!row.groupedWithPrev && (
                          <div
                            className="w-7 h-7 rounded-[6px] flex items-center justify-center text-[11px] font-medium"
                            style={{
                              background: row.isSelf ? "var(--ink-primary)" : "var(--bg-surface)",
                              color: row.isSelf ? "var(--bg-canvas)" : "var(--ink-primary)",
                            }}
                          >
                            {getInitials(row.msg.senderName || row.msg.senderId)}
                          </div>
                        )}
                      </div>

                      {/* 气泡与元信息 */}
                      <div
                        className={`max-w-[72%] flex flex-col ${
                          row.isSelf ? "items-end" : "items-start"
                        }`}
                      >
                        {!row.groupedWithPrev && (
                          <div className="flex items-center gap-2 mb-1 px-0.5">
                            <span
                              className="text-[11px] font-medium"
                              style={{ color: "var(--ink-secondary)" }}
                            >
                              {row.isSelf ? "我" : row.msg.senderName || row.msg.senderId}
                            </span>
                            <span
                              className="text-[11px] tabular-nums"
                              style={{ color: "var(--ink-tertiary)" }}
                            >
                              {formatMessageTime(row.msg.sendTime)}
                            </span>
                          </div>
                        )}

                        <div className={`flex items-end gap-1.5 ${row.isSelf ? "flex-row-reverse" : "flex-row"}`}>
                          <div
                            className="px-3 py-2 rounded-[8px] text-[13.5px] leading-relaxed whitespace-pre-wrap break-words"
                            style={{
                              background: row.isSelf ? "var(--bg-bubble-out)" : "var(--bg-bubble-in)",
                              color: row.isSelf ? "var(--ink-on-accent)" : "var(--ink-primary)",
                            }}
                          >
                            {row.msg.replyToPreview && (
                              <div
                                className="mb-1.5 pl-2 py-0.5 text-xs rounded-[3px] truncate max-w-[260px]"
                                style={{
                                  borderLeft: row.isSelf
                                    ? "2px solid rgba(255,255,255,0.6)"
                                    : "2px solid var(--accent)",
                                  opacity: 0.85,
                                }}
                              >
                                {row.msg.replyToPreview}
                              </div>
                            )}
                            {row.msg.text}
                          </div>

                          {/* 悬停操作按钮 */}
                          <div className="opacity-0 group-hover:opacity-100 flex items-center gap-0.5 transition-opacity">
                            {row.msg.serverMsgId && (
                              <button
                                type="button"
                                title="引用回复"
                                onClick={() =>
                                  setReplyTarget({
                                    serverMsgId: row.msg.serverMsgId,
                                    senderName: row.msg.senderName || row.msg.senderId,
                                    preview: row.msg.text,
                                  })
                                }
                                className="p-1 rounded bg-transparent border-0 cursor-pointer"
                                style={{ color: "var(--ink-tertiary)" }}
                              >
                                <CornerUpLeft size={13} />
                              </button>
                            )}
                            {row.isSelf && row.msg.serverMsgId && (
                              <button
                                type="button"
                                title="撤回消息"
                                onClick={() =>
                                  void revokeMessage(activeConv.conversationId, row.msg.serverMsgId)
                                }
                                className="p-1 rounded bg-transparent border-0 cursor-pointer"
                                style={{ color: "var(--ink-tertiary)" }}
                              >
                                <Undo2 size={13} />
                              </button>
                            )}
                          </div>
                        </div>

                        {row.isSelf && (
                          <div className="flex items-center gap-1 mt-0.5 px-0.5">
                            {row.msg.seq > 0 && (
                              <span
                                className="text-[10px] font-mono-tabular"
                                style={{ color: "var(--ink-tertiary)" }}
                              >
                                #{row.msg.seq}
                              </span>
                            )}
                            {renderDeliveryBadge(row.msg)}
                          </div>
                        )}
                      </div>
                    </div>
                  )}
                </div>
              );
            })}
          </div>
        )}
      </div>

      {/* 输入中提示 + 回复条 + 输入框 */}
      <div
        className="shrink-0 px-4 py-3"
        style={{ borderTop: "1px solid var(--border-hairline)", background: "var(--bg-canvas)" }}
      >
        {typing && (
          <div className="text-xs mb-1.5 px-1" style={{ color: "var(--accent)" }}>
            {typing.senderId} 正在输入...
          </div>
        )}

        {replyTarget && (
          <div
            className="mb-2 px-2.5 py-1.5 rounded-[6px] flex items-center justify-between gap-2 text-xs"
            style={{ background: "var(--bg-surface)", color: "var(--ink-secondary)" }}
          >
            <div className="min-w-0 truncate">
              <span className="font-medium" style={{ color: "var(--ink-primary)" }}>
                回复 {replyTarget.senderName}：
              </span>
              {replyTarget.preview}
            </div>
            <button
              type="button"
              onClick={() => setReplyTarget(null)}
              className="p-0.5 bg-transparent border-0 cursor-pointer"
              style={{ color: "var(--ink-tertiary)" }}
            >
              <X size={13} />
            </button>
          </div>
        )}

        <div
          className="rounded-[8px] p-2 flex flex-col gap-2"
          style={{
            background: "var(--bg-sidebar)",
            border: "1px solid var(--border-hairline)",
          }}
        >
          <textarea
            rows={2}
            value={draft}
            onChange={(e) => handleDraftChange(e.target.value)}
            onKeyDown={handleKeyDown}
            placeholder={
              preferences.sendKey === "enter"
                ? "输入消息，Enter 发送，Shift+Enter 换行"
                : "输入消息，⌘/Ctrl+Enter 发送"
            }
            className="w-full resize-none bg-transparent border-0 outline-none text-[13.5px] leading-relaxed"
            style={{ color: "var(--ink-primary)" }}
          />
          <div className="flex items-center justify-between">
            <span className="text-[11px]" style={{ color: "var(--ink-tertiary)" }}>
              {preferences.sendKey === "enter" ? "Enter 发送 · Shift+Enter 换行" : "⌘/Ctrl+Enter 发送"}
            </span>
            <button
              type="button"
              disabled={!draft.trim()}
              onClick={handleSend}
              className="editorial-btn-primary py-1 px-3 text-xs"
            >
              <Send size={13} />
              发送
            </button>
          </div>
        </div>
      </div>
    </main>
  );
}
