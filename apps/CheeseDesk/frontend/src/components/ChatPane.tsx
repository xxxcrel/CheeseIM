import React, { useEffect, useMemo, useRef, useState } from "react";
import { useVirtualizer } from "@tanstack/react-virtual";
import {
  ArrowDown,
  Ban,
  Bell,
  BellOff,
  Check,
  CheckCheck,
  Clock3,
  Copy,
  ExternalLink,
  History,
  Info,
  Loader2,
  Pin,
  RotateCcw,
  SendHorizonal,
  ShieldCheck,
  Smile,
  Trash2,
  UserMinus,
  UserPlus,
  Users,
  X,
} from "lucide-react";
import { WindowService } from "../../bindings/github.com/cheeseim/cheesedesk/internal/service";
import type { ConversationRecord, MessageRecord } from "../../bindings/github.com/cheeseim/cheeseim-go-sdk/engine";
import { avatarGradient, useDeskStore } from "../stores/deskStore";

const QUICK_EMOJIS = [
  "😀", "😂", "🥰", "😎", "🤔", "😭", "👍", "👏",
  "🙏", "🔥", "🎉", "❤️", "👌", "🚀", "✨", "👀",
  "💯", "🤝", "☕", "🧀",
];

interface ChatPaneProps {
  popoutMode?: boolean;
}

export const ChatPane: React.FC<ChatPaneProps> = ({ popoutMode = false }) => {
  const userId = useDeskStore((s) => s.userId);
  const activeConversationId = useDeskStore((s) => s.activeConversationId);
  const conversations = useDeskStore((s) => s.conversations);
  const messages = useDeskStore((s) => s.activeMessages);
  const loadingMessages = useDeskStore((s) => s.loadingMessages);
  const loadingOlder = useDeskStore((s) => s.loadingOlder);
  const hasMoreOlder = useDeskStore((s) => s.hasMoreOlder);
  const typing = useDeskStore((s) => (s.activeConversationId ? s.typingByConv[s.activeConversationId] : undefined));
  const draftsByConv = useDeskStore((s) => s.draftsByConv);
  const preferences = useDeskStore((s) => s.preferences);
  const inspectorOpen = useDeskStore((s) => s.inspectorOpen);
  const blacklist = useDeskStore((s) => s.blacklist);

  const setDraft = useDeskStore((s) => s.setDraft);
  const setInspectorOpen = useDeskStore((s) => s.setInspectorOpen);
  const sendText = useDeskStore((s) => s.sendText);
  const revokeMessage = useDeskStore((s) => s.revokeMessage);
  const loadOlderMessages = useDeskStore((s) => s.loadOlderMessages);
  const sendTyping = useDeskStore((s) => s.sendTyping);
  const setConversationPinned = useDeskStore((s) => s.setConversationPinned);
  const setConversationReceiveOpt = useDeskStore((s) => s.setConversationReceiveOpt);
  const deleteConversation = useDeskStore((s) => s.deleteConversation);
  const blockUser = useDeskStore((s) => s.blockUser);
  const unblockUser = useDeskStore((s) => s.unblockUser);
  const addGroupMembers = useDeskStore((s) => s.addGroupMembers);
  const removeGroupMembers = useDeskStore((s) => s.removeGroupMembers);
  const dismissGroup = useDeskStore((s) => s.dismissGroup);
  const setToast = useDeskStore((s) => s.setToast);

  const [emojiOpen, setEmojiOpen] = useState(false);
  const [showScrollBottom, setShowScrollBottom] = useState(false);
  const scrollRef = useRef<HTMLDivElement>(null);
  const textareaRef = useRef<HTMLTextAreaElement>(null);
  const emojiRef = useRef<HTMLDivElement>(null);
  const lastMsgCountRef = useRef(0);

  const activeConv = conversations.find((c) => c.conversationId === activeConversationId);
  const draft = activeConversationId ? (draftsByConv[activeConversationId] ?? "") : "";
  const isGroup = activeConversationId.startsWith("g:") || activeConv?.kind === 1;
  const isCompact = preferences.density === "compact";

  const peerUserId = useMemo(() => {
    if (!activeConversationId.startsWith("s:")) return "";
    const parts = activeConversationId.split(":");
    if (parts.length !== 3) return "";
    return parts[1] === userId ? parts[2] : parts[1];
  }, [activeConversationId, userId]);

  const groupId = isGroup ? activeConversationId.replace(/^g:/, "") : "";
  const isBlocked = peerUserId ? blacklist.includes(peerUserId) : false;

  const virtualizer = useVirtualizer({
    count: messages.length,
    getScrollElement: () => scrollRef.current,
    estimateSize: () => (isCompact ? 54 : 70),
    overscan: 10,
  });

  useEffect(() => {
    setEmojiOpen(false);
  }, [activeConversationId]);

  // 点击外部或按 Esc 收起表情浮层
  useEffect(() => {
    if (!emojiOpen) return;
    const onDown = (e: MouseEvent) => {
      if (emojiRef.current && !emojiRef.current.contains(e.target as Node)) {
        setEmojiOpen(false);
      }
    };
    const onKey = (e: KeyboardEvent) => {
      if (e.key === "Escape") setEmojiOpen(false);
    };
    window.addEventListener("mousedown", onDown);
    window.addEventListener("keydown", onKey);
    return () => {
      window.removeEventListener("mousedown", onDown);
      window.removeEventListener("keydown", onKey);
    };
  }, [emojiOpen]);

  // 自动适配输入框高度（单行至约 5 行）
  useEffect(() => {
    const el = textareaRef.current;
    if (!el) return;
    el.style.height = "auto";
    el.style.height = `${Math.min(120, Math.max(40, el.scrollHeight))}px`;
  }, [draft, activeConversationId]);

  useEffect(() => {
    if (messages.length > 0 && messages.length !== lastMsgCountRef.current) {
      const prevCount = lastMsgCountRef.current;
      lastMsgCountRef.current = messages.length;
      if (prevCount === 0 || messages.length - prevCount <= 5) {
        virtualizer.scrollToIndex(messages.length - 1, { align: "end" });
        setShowScrollBottom(false);
      }
    } else if (messages.length === 0) {
      lastMsgCountRef.current = 0;
    }
  }, [messages.length, virtualizer]);

  if (!activeConversationId) {
    return (
      <section className="flex-1 min-w-0 rounded-[22px] lg-panel-content flex flex-col items-center justify-center p-8 text-center">
        <div className="h-14 w-14 rounded-[18px] bg-gradient-to-br from-amber-400 to-orange-500 flex items-center justify-center text-slate-950 font-bold text-xl shadow-lg mb-4">
          C
        </div>
        <p className="text-[15px] font-semibold lg-text-1">选择一个会话开始聊天</p>
        <p className="text-xs lg-text-3 mt-1.5 max-w-xs leading-relaxed">
          右键会话或气泡可呼出原生 macOS 菜单；按 ⌘K 可进行本地 SQLite FTS5 全文搜索
        </p>
      </section>
    );
  }

  const displayTitle = activeConv?.title || peerUserId || activeConversationId;
  const isMuted = Boolean(activeConv?.notNotify || activeConv?.receiveOpt === 2 || activeConv?.receiveOpt === 1);

  const handleSend = async () => {
    const text = draft.trim();
    if (!text) return;
    await sendText(activeConversationId, text);
  };

  const handleScroll = () => {
    const el = scrollRef.current;
    if (!el) return;
    const distanceToBottom = el.scrollHeight - el.scrollTop - el.clientHeight;
    setShowScrollBottom(distanceToBottom > 220);
  };

  const handleCopy = (text: string, label = "已复制到系统剪贴板") => {
    void WindowService.CopyText(text).then((ok) => {
      if (!ok) {
        void navigator.clipboard?.writeText(text);
      }
      setToast({ kind: "info", text: label });
    });
  };

  return (
    <div className="flex-1 min-w-0 flex gap-2.5 overflow-hidden">
      {/* 主聊天玻璃阅读画布 */}
      <section className="flex-1 min-w-0 rounded-[22px] lg-panel-content flex flex-col overflow-hidden relative">
        {/* 顶部会话标题栏（空白区可拖动窗口） */}
        <div className="h-[54px] px-4 shrink-0 border-b lg-divider flex items-center justify-between gap-3 wails-drag">
          <div className="flex items-center gap-2.5 min-w-0 wails-nodrag">
            <div
              className={`h-9 w-9 rounded-[13px] bg-gradient-to-br ${
                isGroup ? "from-sky-400 to-indigo-500" : avatarGradient(activeConversationId)
              } text-white flex items-center justify-center text-xs font-bold shadow-sm shrink-0`}
            >
              {isGroup ? <Users className="h-4 w-4" /> : displayTitle.slice(-2).toUpperCase()}
            </div>
            <div className="min-w-0">
              <div className="text-[13.5px] font-semibold lg-text-1 truncate flex items-center gap-1.5">
                {displayTitle}
                {activeConv?.pinned && <Pin className="h-3 w-3 text-amber-400 shrink-0" />}
                {isMuted && <BellOff className="h-3 w-3 lg-text-3 shrink-0" />}
                {isBlocked && (
                  <span className="px-1.5 py-0.5 rounded-full lg-badge-danger text-[10px]">
                    已拉黑
                  </span>
                )}
              </div>
              <div className="text-[11px] font-mono lg-text-3 truncate">
                {typing ? (
                  <span className="text-emerald-500 font-medium">{typing.senderLabel || typing.senderId} 正在输入...</span>
                ) : (
                  activeConversationId
                )}
              </div>
            </div>
          </div>

          <div className="flex items-center gap-1.5 shrink-0 wails-nodrag">
            <button
              type="button"
              title={activeConv?.pinned ? "取消置顶" : "置顶会话"}
              onClick={() => void setConversationPinned(activeConversationId, !activeConv?.pinned)}
              className={`h-7 w-7 rounded-full flex items-center justify-center transition ${
                activeConv?.pinned ? "lg-pill-active" : "lg-pill"
              }`}
            >
              <Pin className="h-3.5 w-3.5" />
            </button>
            <button
              type="button"
              title={isMuted ? "恢复消息提醒" : "开启会话免打扰"}
              onClick={() => void setConversationReceiveOpt(activeConversationId, isMuted ? 0 : 2)}
              className={`h-7 w-7 rounded-full flex items-center justify-center transition ${
                isMuted ? "lg-pill-active" : "lg-pill"
              }`}
            >
              {isMuted ? <BellOff className="h-3.5 w-3.5" /> : <Bell className="h-3.5 w-3.5" />}
            </button>
            {!popoutMode && (
              <>
                <button
                  type="button"
                  title="独立窗口打开"
                  onClick={() => void WindowService.OpenPopoutConversation(activeConversationId, displayTitle)}
                  className="h-7 w-7 rounded-full lg-pill flex items-center justify-center"
                >
                  <ExternalLink className="h-3.5 w-3.5" />
                </button>
                <button
                  type="button"
                  title="会话详情与设置 (⌘I)"
                  onClick={() => setInspectorOpen(!inspectorOpen)}
                  className={`h-7 w-7 rounded-full flex items-center justify-center transition ${
                    inspectorOpen ? "lg-pill-active" : "lg-pill"
                  }`}
                >
                  <Info className="h-3.5 w-3.5" />
                </button>
              </>
            )}
          </div>
        </div>

        {/* 消息视口包裹容器（精准锚定回到底部胶囊） */}
        <div className="relative flex-1 min-h-0 flex flex-col">
          <div ref={scrollRef} onScroll={handleScroll} className="flex-1 overflow-y-auto px-5 py-3.5">
            {hasMoreOlder && messages.length > 0 && (
              <div className="flex justify-center mb-3.5">
                <button
                  type="button"
                  disabled={loadingOlder}
                  onClick={() => void loadOlderMessages()}
                  className="px-3.5 py-1 rounded-full lg-pill text-[11px] flex items-center gap-1.5"
                >
                  {loadingOlder ? <Loader2 className="h-3 w-3 animate-spin" /> : <History className="h-3 w-3" />}
                  加载更早历史消息
                </button>
              </div>
            )}

            {loadingMessages ? (
              <div className="h-full flex items-center justify-center text-xs lg-text-2 gap-2">
                <Loader2 className="h-4 w-4 animate-spin text-amber-400" />
                正在同步本地 SQLite 与服务端消息...
              </div>
            ) : messages.length === 0 ? (
              <div className="h-full flex flex-col items-center justify-center gap-1.5 text-xs lg-text-3">
                <span>暂无消息记录</span>
                <span className="text-[11px] opacity-75">发一句招呼开始对话吧</span>
              </div>
            ) : (
              <div
                style={{
                  height: `${virtualizer.getTotalSize()}px`,
                  width: "100%",
                  position: "relative",
                }}
              >
                {virtualizer.getVirtualItems().map((row) => {
                  const msg = messages[row.index];
                  const prevMsg = row.index > 0 ? messages[row.index - 1] : undefined;
                  const showDate = shouldShowDateDivider(prevMsg?.sendTime, msg.sendTime);
                  const groupedWithPrev =
                    !showDate &&
                    prevMsg != null &&
                    !prevMsg.revoked &&
                    !msg.revoked &&
                    prevMsg.self === msg.self &&
                    prevMsg.senderId === msg.senderId &&
                    Math.abs((msg.sendTime || 0) - (prevMsg.sendTime || 0)) < 3 * 60 * 1000;

                  return (
                    <div
                      key={`${msg.serverMsgId || msg.clientMsgId || msg.seq}-${row.index}`}
                      data-index={row.index}
                      ref={virtualizer.measureElement}
                      style={{
                        position: "absolute",
                        top: 0,
                        left: 0,
                        width: "100%",
                        transform: `translateY(${row.start}px)`,
                      }}
                      className={groupedWithPrev ? (isCompact ? "pb-1" : "pb-1.5") : isCompact ? "pb-2" : "pb-3"}
                    >
                      {showDate && msg.sendTime > 0 && (
                        <div className="flex justify-center my-2.5">
                          <span className="px-3 py-0.5 rounded-full lg-pill text-[10px]">
                            {formatDateDivider(msg.sendTime)}
                          </span>
                        </div>
                      )}
                      <MessageBubble
                        message={msg}
                        compact={isCompact}
                        grouped={groupedWithPrev}
                        showSenderName={isGroup}
                        onContextMenu={(x, y) => {
                          if (msg.revoked) return;
                          void WindowService.ShowMessageContextMenu(
                            x,
                            y,
                            activeConversationId,
                            msg.serverMsgId || "",
                            msg.content,
                            Boolean(msg.self && msg.serverMsgId),
                          );
                        }}
                        onCopy={() => handleCopy(msg.content)}
                        onRevoke={() => void revokeMessage(activeConversationId, msg.serverMsgId)}
                      />
                    </div>
                  );
                })}
              </div>
            )}
          </div>

          {/* 回到底部浮动玻璃胶囊 */}
          {showScrollBottom && (
            <button
              type="button"
              onClick={() => {
                if (messages.length > 0) {
                  virtualizer.scrollToIndex(messages.length - 1, { align: "end" });
                  setShowScrollBottom(false);
                }
              }}
              className="absolute right-5 bottom-3 z-20 px-3 py-1.5 rounded-full lg-modal text-xs font-medium lg-text-1 flex items-center gap-1.5 hover:scale-[1.02] transition"
            >
              <ArrowDown className="h-3.5 w-3.5 text-amber-400" />
              回到底部
            </button>
          )}
        </div>

        {/* 输入中液态波浪气泡 */}
        {typing && (
          <div className="px-5 pb-1 flex items-center gap-2 text-[11px] lg-text-2">
            <span className="inline-flex items-center gap-1 px-2.5 py-1 rounded-full lg-pill">
              <span className="h-1.5 w-1.5 rounded-full bg-emerald-400 lg-typing-dot" />
              <span className="h-1.5 w-1.5 rounded-full bg-emerald-400 lg-typing-dot" />
              <span className="h-1.5 w-1.5 rounded-full bg-emerald-400 lg-typing-dot" />
            </span>
            <span>{typing.senderLabel || typing.senderId} 正在输入...</span>
          </div>
        )}

        {/* 底部悬浮玻璃输入胶囊 */}
        <div className="px-3.5 pb-3 pt-1.5 relative">
          {emojiOpen && (
            <div
              ref={emojiRef}
              className="absolute left-4 bottom-[calc(100%-4px)] z-30 w-64 rounded-2xl lg-modal p-2 grid grid-cols-5 gap-1"
            >
              {QUICK_EMOJIS.map((em) => (
                <button
                  key={em}
                  type="button"
                  onClick={() => {
                    setDraft(activeConversationId, draft + em);
                    setEmojiOpen(false);
                    textareaRef.current?.focus();
                  }}
                  className="h-9 rounded-xl lg-row-hover text-lg flex items-center justify-center transition"
                >
                  {em}
                </button>
              ))}
            </div>
          )}

          <div className="rounded-[18px] lg-input px-3 py-2">
            <textarea
              ref={textareaRef}
              rows={1}
              value={draft}
              onChange={(e) => {
                const val = e.target.value;
                setDraft(activeConversationId, val);
                void sendTyping(activeConversationId, val.trim().length > 0);
              }}
              onBlur={() => void sendTyping(activeConversationId, false)}
              onKeyDown={(e) => {
                const modSend = preferences.sendKey === "mod_enter";
                if (modSend) {
                  if (e.key === "Enter" && (e.metaKey || e.ctrlKey)) {
                    e.preventDefault();
                    void handleSend();
                  }
                } else if (e.key === "Enter" && !e.shiftKey) {
                  e.preventDefault();
                  void handleSend();
                }
              }}
              placeholder={
                preferences.sendKey === "mod_enter"
                  ? "输入消息，⌘/Ctrl + Enter 发送..."
                  : "输入消息，Enter 发送，Shift + Enter 换行..."
              }
              className="w-full bg-transparent py-1 text-[13.5px] lg-text-1 placeholder:opacity-50 outline-none resize-none leading-relaxed select-text"
            />
            <div className="flex items-center justify-between pt-1">
              <div className="flex items-center gap-2">
                <button
                  type="button"
                  onClick={() => setEmojiOpen((v) => !v)}
                  className={`h-7 w-7 rounded-full flex items-center justify-center transition ${
                    emojiOpen ? "lg-pill-active" : "lg-row-hover lg-text-2"
                  }`}
                  title="常用表情"
                >
                  <Smile className="h-4 w-4" />
                </button>
                <span className="text-[10.5px] lg-text-3 hidden sm:inline">
                  {preferences.sendKey === "mod_enter" ? "⌘↵ 发送" : "↵ 发送 · ⇧↵ 换行"}
                </span>
              </div>
              <button
                type="button"
                disabled={!draft.trim()}
                onClick={() => void handleSend()}
                className="px-3.5 py-1.5 rounded-full lg-btn-primary disabled:opacity-40 text-xs font-semibold flex items-center gap-1.5"
              >
                发送
                <SendHorizonal className="h-3.5 w-3.5" />
              </button>
            </div>
          </div>
        </div>
      </section>

      {/* 右侧可折叠会话详情 Inspector 玻璃抽屉 */}
      {!popoutMode && inspectorOpen && (
        <ConversationInspector
          conversation={activeConv}
          conversationId={activeConversationId}
          displayTitle={displayTitle}
          isGroup={isGroup}
          groupId={groupId}
          peerUserId={peerUserId}
          isBlocked={isBlocked}
          onClose={() => setInspectorOpen(false)}
          onCopyId={() => handleCopy(activeConversationId, "已复制会话 ID")}
          onTogglePin={(next) => void setConversationPinned(activeConversationId, next)}
          onChangeReceiveOpt={(opt) => void setConversationReceiveOpt(activeConversationId, opt)}
          onBlock={() => void blockUser(peerUserId)}
          onUnblock={() => void unblockUser(peerUserId)}
          onAddMembers={(ids) => void addGroupMembers(groupId, ids)}
          onRemoveMembers={(ids) => void removeGroupMembers(groupId, ids)}
          onDismissGroup={() => {
            void WindowService.ConfirmAction(
              "解散群聊",
              `确定解散群聊「${displayTitle}」吗？解散后所有成员将无法继续发消息。`,
              "确认解散",
              "取消",
              true,
            ).then((ok) => {
              if (ok) void dismissGroup(groupId);
            });
          }}
          onDeleteConversation={() => {
            void WindowService.ConfirmAction(
              "删除会话",
              `确定从会话列表移除「${displayTitle}」吗？历史消息仍保留在服务端。`,
              "删除",
              "取消",
              true,
            ).then((ok) => {
              if (ok) void deleteConversation(activeConversationId);
            });
          }}
        />
      )}
    </div>
  );
};

const ConversationInspector: React.FC<{
  conversation?: ConversationRecord;
  conversationId: string;
  displayTitle: string;
  isGroup: boolean;
  groupId: string;
  peerUserId: string;
  isBlocked: boolean;
  onClose: () => void;
  onCopyId: () => void;
  onTogglePin: (pinned: boolean) => void;
  onChangeReceiveOpt: (opt: number) => void;
  onBlock: () => void;
  onUnblock: () => void;
  onAddMembers: (ids: string[]) => void;
  onRemoveMembers: (ids: string[]) => void;
  onDismissGroup: () => void;
  onDeleteConversation: () => void;
}> = ({
  conversation,
  conversationId,
  displayTitle,
  isGroup,
  groupId,
  peerUserId,
  isBlocked,
  onClose,
  onCopyId,
  onTogglePin,
  onChangeReceiveOpt,
  onBlock,
  onUnblock,
  onAddMembers,
  onRemoveMembers,
  onDismissGroup,
  onDeleteConversation,
}) => {
  const [memberInput, setMemberInput] = useState("");
  const currentOpt = conversation?.receiveOpt ?? (conversation?.notNotify ? 2 : 0);

  const parseIds = () =>
    memberInput
      .split(/[,，\s]+/)
      .map((s) => s.trim())
      .filter(Boolean);

  return (
    <aside className="w-[272px] shrink-0 rounded-[22px] lg-panel flex flex-col overflow-hidden">
      <div className="h-[54px] px-4 border-b lg-divider flex items-center justify-between">
        <span className="text-xs font-semibold lg-text-1">会话详情</span>
        <button
          type="button"
          onClick={onClose}
          className="h-7 w-7 rounded-full lg-pill flex items-center justify-center"
        >
          <X className="h-3.5 w-3.5" />
        </button>
      </div>

      <div className="flex-1 overflow-y-auto p-3.5 space-y-3">
        {/* 身份卡片 */}
        <div className="rounded-2xl lg-card p-3.5 flex flex-col items-center text-center">
          <div
            className={`h-13 w-13 rounded-[16px] bg-gradient-to-br ${
              isGroup ? "from-sky-400 to-indigo-500" : avatarGradient(conversationId)
            } text-white flex items-center justify-center text-base font-bold shadow-md mb-2`}
          >
            {isGroup ? <Users className="h-5 w-5" /> : displayTitle.slice(-2).toUpperCase()}
          </div>
          <div className="text-sm font-semibold lg-text-1">{displayTitle}</div>
          <button
            type="button"
            onClick={onCopyId}
            title="点击复制会话 ID"
            className="text-[11px] font-mono lg-text-3 hover:opacity-100 mt-0.5 break-all inline-flex items-center gap-1 select-text"
          >
            {conversationId}
            <Copy className="h-2.5 w-2.5 shrink-0 opacity-65" />
          </button>
          {conversation && (
            <div className="mt-2 flex items-center gap-2 text-[10px] font-mono lg-text-3">
              <span>MaxSeq #{conversation.serverMaxSeq || 0}</span>
              <span>·</span>
              <span>Synced #{conversation.syncedMaxSeq || 0}</span>
            </div>
          )}
        </div>

        {/* 会话置顶 */}
        <div className="rounded-2xl lg-card p-3 flex items-center justify-between">
          <span className="text-xs font-medium lg-text-1 flex items-center gap-2">
            <Pin className="h-3.5 w-3.5 text-amber-400" />
            置顶此会话
          </span>
          <button
            type="button"
            role="switch"
            aria-checked={Boolean(conversation?.pinned)}
            onClick={() => onTogglePin(!conversation?.pinned)}
            className={`relative h-5 w-9 rounded-full transition ${
              conversation?.pinned ? "bg-amber-400" : "bg-slate-500/35"
            }`}
          >
            <span
              className={`absolute top-0.5 left-0.5 h-4 w-4 rounded-full bg-white shadow-sm transition-transform ${
                conversation?.pinned ? "translate-x-4" : "translate-x-0"
              }`}
            />
          </button>
        </div>

        {/* 会话级接收选项 */}
        <div className="rounded-2xl lg-card p-3 space-y-2">
          <div className="text-xs font-medium lg-text-1">消息提醒策略</div>
          <div className="grid grid-cols-3 gap-1">
            {[
              { code: 0, label: "正常" },
              { code: 2, label: "免打扰" },
              { code: 1, label: "屏蔽" },
            ].map((opt) => (
              <button
                key={opt.code}
                type="button"
                onClick={() => onChangeReceiveOpt(opt.code)}
                className={`py-1.5 rounded-xl text-[11px] font-medium transition ${
                  currentOpt === opt.code ? "lg-pill-active" : "lg-pill"
                }`}
              >
                {opt.label}
              </button>
            ))}
          </div>
        </div>

        {/* 单聊：黑名单管理 */}
        {!isGroup && peerUserId && (
          <div className="rounded-2xl lg-card p-3 space-y-2">
            <div className="text-xs font-medium lg-text-1">隐私与黑名单</div>
            <button
              type="button"
              onClick={isBlocked ? onUnblock : onBlock}
              className={`w-full py-2 rounded-xl text-xs font-medium flex items-center justify-center gap-1.5 ${
                isBlocked ? "lg-btn-success" : "lg-btn-danger"
              }`}
            >
              {isBlocked ? <ShieldCheck className="h-3.5 w-3.5" /> : <Ban className="h-3.5 w-3.5" />}
              {isBlocked ? "移出黑名单" : "加入黑名单"}
            </button>
          </div>
        )}

        {/* 群聊：成员管理与解散 */}
        {isGroup && groupId && (
          <div className="rounded-2xl lg-card p-3 space-y-2.5">
            <div className="text-xs font-medium lg-text-1">群成员管理</div>
            <input
              value={memberInput}
              onChange={(e) => setMemberInput(e.target.value)}
              placeholder="成员 ID（逗号或空格分隔）"
              className="w-full rounded-xl lg-input px-2.5 py-2 text-xs font-mono outline-none select-text"
            />
            <div className="grid grid-cols-2 gap-1.5">
              <button
                type="button"
                disabled={parseIds().length === 0}
                onClick={() => {
                  const ids = parseIds();
                  if (ids.length > 0) {
                    onAddMembers(ids);
                    setMemberInput("");
                  }
                }}
                className="py-1.5 rounded-xl lg-pill disabled:opacity-40 text-[11px] font-medium flex items-center justify-center gap-1"
              >
                <UserPlus className="h-3 w-3" /> 邀请入群
              </button>
              <button
                type="button"
                disabled={parseIds().length === 0}
                onClick={() => {
                  const ids = parseIds();
                  if (ids.length > 0) {
                    onRemoveMembers(ids);
                    setMemberInput("");
                  }
                }}
                className="py-1.5 rounded-xl lg-pill disabled:opacity-40 text-[11px] font-medium flex items-center justify-center gap-1"
              >
                <UserMinus className="h-3 w-3" /> 移除成员
              </button>
            </div>

            <div className="pt-2 border-t lg-divider">
              <button
                type="button"
                onClick={onDismissGroup}
                className="w-full py-1.5 rounded-xl lg-btn-danger text-xs font-medium"
              >
                解散该群聊...
              </button>
            </div>
          </div>
        )}

        {/* 删除会话 */}
        <button
          type="button"
          onClick={onDeleteConversation}
          className="w-full py-2 rounded-2xl lg-btn-danger text-xs font-medium flex items-center justify-center gap-1.5"
        >
          <Trash2 className="h-3.5 w-3.5" />
          从会话列表移除
        </button>
      </div>
    </aside>
  );
};

const MessageBubble: React.FC<{
  message: MessageRecord;
  compact: boolean;
  grouped: boolean;
  showSenderName: boolean;
  onContextMenu: (x: number, y: number) => void;
  onCopy: () => void;
  onRevoke: () => void;
}> = ({ message, compact, grouped, showSenderName, onContextMenu, onCopy, onRevoke }) => {
  const alignRight = message.self;

  return (
    <div className={`group flex flex-col ${alignRight ? "items-end" : "items-start"}`}>
      {!grouped && (
        <div className={`flex items-center gap-1.5 px-1 text-[10.5px] lg-text-3 ${compact ? "mb-0.5" : "mb-1"}`}>
          {!alignRight && (showSenderName || message.senderLabel) && (
            <span className="lg-text-2 font-medium">{message.senderLabel || message.senderId}</span>
          )}
          <span className="tabular-nums">
            {message.sendTime ? new Date(message.sendTime).toLocaleTimeString([], { hour: "2-digit", minute: "2-digit" }) : ""}
          </span>
        </div>
      )}

      <div className={`flex items-end gap-1.5 max-w-[76%] ${alignRight ? "flex-row-reverse" : "flex-row"}`}>
        <div
          onContextMenu={(e) => {
            if (message.revoked) return;
            e.preventDefault();
            onContextMenu(Math.round(e.clientX), Math.round(e.clientY));
          }}
          className={`leading-relaxed break-words whitespace-pre-wrap select-text cursor-text ${
            compact ? "px-3 py-1.5" : "px-3.5 py-2"
          } ${
            message.revoked
              ? "rounded-2xl lg-pill italic text-xs select-none"
              : alignRight
                ? `lg-bubble-self font-medium ${grouped ? "rounded-[18px] rounded-r-md" : "rounded-[18px] rounded-tr-md"}`
                : `lg-bubble-peer ${grouped ? "rounded-[18px] rounded-l-md" : "rounded-[18px] rounded-tl-md"}`
          }`}
        >
          {message.revoked
            ? `${message.revokedBy ? `${message.revokedBy} 撤回了一条消息` : "消息已撤回"}`
            : message.content}
        </div>

        {/* 悬浮操作与回执状态 */}
        <div className="flex items-center gap-1 pb-0.5 shrink-0">
          {alignRight && !message.revoked && <DeliveryBadge state={message.deliveryState} />}
          {!message.revoked && (
            <div className="opacity-0 group-hover:opacity-100 flex items-center gap-0.5 rounded-full lg-pill px-1 py-0.5 transition">
              <button
                type="button"
                title="复制文本"
                onClick={onCopy}
                className="p-1 rounded-full lg-row-hover lg-text-2"
              >
                <Copy className="h-3 w-3" />
              </button>
              {alignRight && message.serverMsgId && (
                <button
                  type="button"
                  title="撤回消息（两分钟内）"
                  onClick={onRevoke}
                  className="p-1 rounded-full lg-row-hover hover:text-amber-500 lg-text-2"
                >
                  <RotateCcw className="h-3 w-3" />
                </button>
              )}
            </div>
          )}
        </div>
      </div>
    </div>
  );
};

const DeliveryBadge: React.FC<{ state?: string }> = ({ state }) => {
  switch (state) {
    case "sending":
      return (
        <span title="发送中" className="inline-flex">
          <Clock3 className="h-3.5 w-3.5 lg-text-3" />
        </span>
      );
    case "broker_accepted":
      return (
        <span title="服务端已受理" className="inline-flex">
          <Check className="h-3.5 w-3.5 lg-text-3" />
        </span>
      );
    case "delivered":
      return (
        <span title="已送达对方设备" className="inline-flex">
          <CheckCheck className="h-3.5 w-3.5 lg-text-2" />
        </span>
      );
    case "read":
      return (
        <span title="对方已读" className="inline-flex">
          <CheckCheck className="h-3.5 w-3.5 text-amber-400" />
        </span>
      );
    default:
      return null;
  }
};

function shouldShowDateDivider(prevTs?: number, currTs?: number): boolean {
  if (!currTs) return false;
  if (!prevTs) return true;
  return new Date(prevTs).toDateString() !== new Date(currTs).toDateString();
}

function formatDateDivider(ts: number): string {
  const d = new Date(ts);
  const now = new Date();
  if (d.toDateString() === now.toDateString()) return "今天";
  const yesterday = new Date(now);
  yesterday.setDate(now.getDate() - 1);
  if (d.toDateString() === yesterday.toDateString()) return "昨天";
  return `${d.getMonth() + 1}月${d.getDate()}日`;
}
