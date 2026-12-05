import React, { useEffect, useRef, useState } from "react";
import { useVirtualizer } from "@tanstack/react-virtual";
import {
  Check,
  CheckCheck,
  Clock3,
  ExternalLink,
  History,
  ImagePlus,
  Loader2,
  RotateCcw,
  SendHorizonal,
} from "lucide-react";
import { WindowService } from "../../bindings/github.com/cheeseim/cheesedesk/internal/service";
import type { MessageRecord } from "../../bindings/github.com/cheeseim/cheeseim-go-sdk/engine";
import { useDeskStore } from "../stores/deskStore";

interface ChatPaneProps {
  popoutMode?: boolean;
}

export const ChatPane: React.FC<ChatPaneProps> = ({ popoutMode = false }) => {
  const activeConversationId = useDeskStore((s) => s.activeConversationId);
  const conversations = useDeskStore((s) => s.conversations);
  const messages = useDeskStore((s) => s.activeMessages);
  const loadingMessages = useDeskStore((s) => s.loadingMessages);
  const loadingOlder = useDeskStore((s) => s.loadingOlder);
  const hasMoreOlder = useDeskStore((s) => s.hasMoreOlder);
  const typing = useDeskStore((s) => (s.activeConversationId ? s.typingByConv[s.activeConversationId] : undefined));

  const sendText = useDeskStore((s) => s.sendText);
  const revokeMessage = useDeskStore((s) => s.revokeMessage);
  const loadOlderMessages = useDeskStore((s) => s.loadOlderMessages);
  const sendTyping = useDeskStore((s) => s.sendTyping);
  const setToast = useDeskStore((s) => s.setToast);

  const [draft, setDraft] = useState("");
  const scrollRef = useRef<HTMLDivElement>(null);
  const lastMsgCountRef = useRef(0);

  const activeConv = conversations.find((c) => c.conversationId === activeConversationId);

  const virtualizer = useVirtualizer({
    count: messages.length,
    getScrollElement: () => scrollRef.current,
    estimateSize: () => 76,
    overscan: 8,
  });

  useEffect(() => {
    setDraft("");
  }, [activeConversationId]);

  useEffect(() => {
    if (messages.length > 0 && messages.length !== lastMsgCountRef.current) {
      const prevCount = lastMsgCountRef.current;
      lastMsgCountRef.current = messages.length;
      if (prevCount === 0 || messages.length - prevCount <= 5) {
        virtualizer.scrollToIndex(messages.length - 1, { align: "end" });
      }
    } else if (messages.length === 0) {
      lastMsgCountRef.current = 0;
    }
  }, [messages.length, virtualizer]);

  if (!activeConversationId) {
    return (
      <div className="flex-1 flex flex-col items-center justify-center text-slate-500 bg-slate-950/50">
        <div className="h-14 w-14 rounded-2xl bg-slate-900 border border-white/10 flex items-center justify-center text-amber-400 font-bold text-xl mb-3">
          C
        </div>
        <p className="text-sm text-slate-300 font-medium">选择一个会话开始聊天</p>
        <p className="text-xs text-slate-500 mt-1">按 ⌘K / Ctrl+K 可检索本地 SQLite FTS5 历史消息</p>
      </div>
    );
  }

  const handleSend = async () => {
    const text = draft.trim();
    if (!text) return;
    setDraft("");
    await sendText(activeConversationId, text);
  };

  return (
    <div className="flex-1 min-w-0 flex flex-col bg-slate-950/50">
      <div className="h-12 px-4 shrink-0 border-b border-white/10 flex items-center justify-between bg-slate-900/40">
        <div className="min-w-0">
          <div className="text-sm font-semibold text-slate-100 truncate">
            {activeConv?.title || activeConversationId}
          </div>
          <div className="text-[11px] font-mono text-slate-500 truncate">{activeConversationId}</div>
        </div>
        {!popoutMode && (
          <button
            type="button"
            onClick={() => void WindowService.OpenPopoutConversation(activeConversationId, activeConv?.title || activeConversationId)}
            className="px-2.5 py-1 rounded-lg border border-white/10 bg-slate-900 hover:bg-slate-800 text-xs text-slate-300 flex items-center gap-1.5 transition"
          >
            <ExternalLink className="h-3.5 w-3.5" />
            独立窗口
          </button>
        )}
      </div>

      <div ref={scrollRef} className="flex-1 overflow-y-auto px-4 py-3">
        {hasMoreOlder && messages.length > 0 && (
          <div className="flex justify-center mb-3">
            <button
              type="button"
              disabled={loadingOlder}
              onClick={() => void loadOlderMessages()}
              className="px-3 py-1 rounded-full bg-slate-900 border border-white/10 hover:border-amber-400/30 text-[11px] text-slate-400 hover:text-amber-300 flex items-center gap-1.5 transition"
            >
              {loadingOlder ? <Loader2 className="h-3 w-3 animate-spin" /> : <History className="h-3 w-3" />}
              加载更早消息
            </button>
          </div>
        )}

        {loadingMessages ? (
          <div className="h-full flex items-center justify-center text-xs text-slate-400 gap-2">
            <Loader2 className="h-4 w-4 animate-spin text-amber-400" />
            正在从本地 SQLite 与服务端同步消息...
          </div>
        ) : messages.length === 0 ? (
          <div className="h-full flex items-center justify-center text-xs text-slate-500">暂无消息记录</div>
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
                  className="pb-2.5"
                >
                  <MessageBubble
                    message={msg}
                    onRevoke={() => void revokeMessage(activeConversationId, msg.serverMsgId)}
                  />
                </div>
              );
            })}
          </div>
        )}
      </div>

      {typing && (
        <div className="px-4 py-1 text-[11px] text-emerald-400 bg-slate-950/80 border-t border-white/5">
          {typing.senderLabel || typing.senderId} 正在输入...
        </div>
      )}

      <div className="p-3 border-t border-white/10 bg-slate-900/50">
        <div className="rounded-2xl border border-white/10 bg-slate-950/80 focus-within:border-amber-400/50 transition p-2">
          <textarea
            rows={2}
            value={draft}
            onChange={(e) => {
              const val = e.target.value;
              setDraft(val);
              void sendTyping(activeConversationId, val.trim().length > 0);
            }}
            onBlur={() => void sendTyping(activeConversationId, false)}
            onKeyDown={(e) => {
              if (e.key === "Enter" && !e.shiftKey) {
                e.preventDefault();
                void handleSend();
              }
            }}
            placeholder="输入消息，Enter 发送，Shift+Enter 换行..."
            className="w-full bg-transparent px-2 py-1 text-sm text-slate-100 placeholder:text-slate-500 outline-none resize-none"
          />
          <div className="flex items-center justify-between pt-1.5 px-1">
            <button
              type="button"
              onClick={() =>
                setToast({
                  kind: "info",
                  text: "富媒体（图片/文件/语音）待服务端与 sdks/go 附件契约补齐后经 /local-media 接入",
                })
              }
              className="p-1.5 rounded-lg text-slate-400 hover:text-slate-200 hover:bg-white/5 transition"
              title="富媒体消息（预留接口）"
            >
              <ImagePlus className="h-4 w-4" />
            </button>
            <button
              type="button"
              disabled={!draft.trim()}
              onClick={() => void handleSend()}
              className="px-3.5 py-1.5 rounded-xl bg-amber-400 hover:bg-amber-300 disabled:opacity-40 text-slate-950 text-xs font-semibold flex items-center gap-1.5 transition"
            >
              发送
              <SendHorizonal className="h-3.5 w-3.5" />
            </button>
          </div>
        </div>
      </div>
    </div>
  );
};

const MessageBubble: React.FC<{ message: MessageRecord; onRevoke: () => void }> = ({ message, onRevoke }) => {
  const alignRight = message.self;

  return (
    <div className={`group flex flex-col ${alignRight ? "items-end" : "items-start"}`}>
      <div className="flex items-center gap-2 mb-1 px-1 text-[11px] text-slate-500">
        {!alignRight && <span className="text-slate-300 font-medium">{message.senderLabel || message.senderId}</span>}
        <span>{message.sendTime ? new Date(message.sendTime).toLocaleTimeString([], { hour: "2-digit", minute: "2-digit" }) : ""}</span>
        {message.seq > 0 && <span className="font-mono text-[10px] text-slate-600">#{message.seq}</span>}
      </div>

      <div className={`flex items-end gap-1.5 max-w-[78%] ${alignRight ? "flex-row-reverse" : "flex-row"}`}>
        <div
          className={`rounded-2xl px-3.5 py-2 text-sm leading-relaxed break-words whitespace-pre-wrap ${
            message.revoked
              ? "bg-slate-900/70 border border-white/5 text-slate-500 italic text-xs"
              : alignRight
                ? "bg-amber-400/90 text-slate-950 font-medium rounded-tr-sm"
                : "bg-slate-800/90 text-slate-100 border border-white/5 rounded-tl-sm"
          }`}
        >
          {message.revoked
            ? `${message.revokedBy ? `${message.revokedBy} 撤回了一条消息` : "消息已撤回"}`
            : message.content}
        </div>

        {alignRight && !message.revoked && (
          <div className="flex items-center gap-1 pb-1 shrink-0">
            <DeliveryBadge state={message.deliveryState} />
            {message.serverMsgId && (
              <button
                type="button"
                title="撤回消息（两分钟窗口内）"
                onClick={onRevoke}
                className="opacity-0 group-hover:opacity-100 p-1 rounded-md text-slate-500 hover:text-amber-300 hover:bg-white/5 transition"
              >
                <RotateCcw className="h-3 w-3" />
              </button>
            )}
          </div>
        )}
      </div>
    </div>
  );
};

const DeliveryBadge: React.FC<{ state?: string }> = ({ state }) => {
  switch (state) {
    case "sending":
      return (
        <span title="发送中" className="inline-flex">
          <Clock3 className="h-3.5 w-3.5 text-slate-500" />
        </span>
      );
    case "broker_accepted":
      return (
        <span title="服务端已受理" className="inline-flex">
          <Check className="h-3.5 w-3.5 text-slate-400" />
        </span>
      );
    case "delivered":
      return (
        <span title="已送达对方设备" className="inline-flex">
          <CheckCheck className="h-3.5 w-3.5 text-slate-300" />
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
