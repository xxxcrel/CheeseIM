import React, { useMemo, useRef, useState } from "react";
import { useVirtualizer } from "@tanstack/react-virtual";
import { ExternalLink, Pin, Search, Trash2, Users } from "lucide-react";
import { WindowService } from "../../bindings/github.com/cheeseim/cheesedesk/internal/service";
import { useDeskStore } from "../stores/deskStore";

export const ConversationList: React.FC = () => {
  const conversations = useDeskStore((s) => s.conversations);
  const activeConversationId = useDeskStore((s) => s.activeConversationId);
  const typingByConv = useDeskStore((s) => s.typingByConv);
  const selectConversation = useDeskStore((s) => s.selectConversation);
  const deleteConversation = useDeskStore((s) => s.deleteConversation);
  const setSearchOpen = useDeskStore((s) => s.setSearchOpen);

  const [filter, setFilter] = useState("");
  const scrollRef = useRef<HTMLDivElement>(null);

  const filtered = useMemo(() => {
    const q = filter.trim().toLowerCase();
    if (!q) return conversations;
    return conversations.filter(
      (c) =>
        c.title.toLowerCase().includes(q) ||
        c.conversationId.toLowerCase().includes(q) ||
        c.lastMessagePreview.toLowerCase().includes(q),
    );
  }, [conversations, filter]);

  const rowVirtualizer = useVirtualizer({
    count: filtered.length,
    getScrollElement: () => scrollRef.current,
    estimateSize: () => 68,
    overscan: 6,
  });

  return (
    <div className="w-72 shrink-0 flex flex-col border-r border-white/10 bg-slate-900/60">
      <div className="p-3 space-y-2 border-b border-white/5">
        <div className="flex items-center gap-1.5">
          <div className="flex-1 flex items-center gap-2 rounded-xl bg-slate-950/70 border border-white/10 px-2.5 py-1.5">
            <Search className="h-3.5 w-3.5 text-slate-500 shrink-0" />
            <input
              value={filter}
              onChange={(e) => setFilter(e.target.value)}
              placeholder="筛选会话..."
              className="w-full bg-transparent text-xs text-slate-100 placeholder:text-slate-500 outline-none"
            />
          </div>
          <button
            type="button"
            title="全局聊天搜索 (⌘K)"
            onClick={() => setSearchOpen(true)}
            className="px-2 py-1.5 rounded-xl bg-slate-950/70 border border-white/10 text-[11px] font-mono text-slate-400 hover:text-amber-300 hover:border-amber-400/30 transition"
          >
            ⌘K
          </button>
        </div>
      </div>

      <div ref={scrollRef} className="flex-1 overflow-y-auto px-2 py-1.5">
        {filtered.length === 0 ? (
          <div className="py-12 text-center text-xs text-slate-500">暂无会话</div>
        ) : (
          <div
            style={{
              height: `${rowVirtualizer.getTotalSize()}px`,
              width: "100%",
              position: "relative",
            }}
          >
            {rowVirtualizer.getVirtualItems().map((virtualRow) => {
              const conv = filtered[virtualRow.index];
              const isActive = conv.conversationId === activeConversationId;
              const typing = typingByConv[conv.conversationId];
              const isGroup = conv.conversationId.startsWith("g:") || conv.kind === 1;
              return (
                <div
                  key={conv.conversationId}
                  style={{
                    position: "absolute",
                    top: 0,
                    left: 0,
                    width: "100%",
                    height: `${virtualRow.size}px`,
                    transform: `translateY(${virtualRow.start}px)`,
                  }}
                  className="py-0.5"
                >
                  <div
                    role="button"
                    tabIndex={0}
                    onClick={() => void selectConversation(conv.conversationId)}
                    onKeyDown={(e) => {
                      if (e.key === "Enter") void selectConversation(conv.conversationId);
                    }}
                    className={`group h-full rounded-xl px-2.5 py-2 flex items-center gap-2.5 cursor-pointer transition border ${
                      isActive
                        ? "bg-amber-400/12 border-amber-400/30 text-slate-50"
                        : "border-transparent hover:bg-white/5 text-slate-200"
                    }`}
                  >
                    <div
                      className={`h-10 w-10 rounded-xl shrink-0 flex items-center justify-center text-sm font-semibold ${
                        isGroup
                          ? "bg-indigo-500/20 text-indigo-300 border border-indigo-400/20"
                          : "bg-slate-800 text-amber-300 border border-white/10"
                      }`}
                    >
                      {isGroup ? <Users className="h-4 w-4" /> : (conv.title || "?").slice(0, 1).toUpperCase()}
                    </div>

                    <div className="min-w-0 flex-1">
                      <div className="flex items-center justify-between gap-1">
                        <span className="text-xs font-medium truncate flex items-center gap-1">
                          {conv.pinned && <Pin className="h-3 w-3 text-amber-400 shrink-0" />}
                          {conv.title || conv.conversationId}
                        </span>
                        <span className="text-[10px] text-slate-500 shrink-0">
                          {formatShortTime(conv.lastMessageTime)}
                        </span>
                      </div>

                      <div className="flex items-center justify-between gap-1.5 mt-1">
                        <span className="text-[11px] truncate text-slate-400">
                          {typing ? (
                            <span className="text-emerald-400">{typing.senderLabel} 正在输入...</span>
                          ) : (
                            conv.lastMessagePreview || conv.conversationId
                          )}
                        </span>

                        <div className="flex items-center gap-1 shrink-0">
                          {conv.unreadCount > 0 && (
                            <span className="min-w-[18px] h-[18px] px-1.5 rounded-full bg-amber-400 text-slate-950 text-[10px] font-bold flex items-center justify-center">
                              {conv.unreadCount > 99 ? "99+" : conv.unreadCount}
                            </span>
                          )}
                          <button
                            type="button"
                            title="独立窗口打开"
                            onClick={(e) => {
                              e.stopPropagation();
                              void WindowService.OpenPopoutConversation(conv.conversationId, conv.title);
                            }}
                            className="hidden group-hover:flex p-1 rounded-md hover:bg-white/10 text-slate-400 hover:text-slate-100"
                          >
                            <ExternalLink className="h-3 w-3" />
                          </button>
                          <button
                            type="button"
                            title="删除会话"
                            onClick={(e) => {
                              e.stopPropagation();
                              void deleteConversation(conv.conversationId);
                            }}
                            className="hidden group-hover:flex p-1 rounded-md hover:bg-rose-500/20 text-slate-400 hover:text-rose-300"
                          >
                            <Trash2 className="h-3 w-3" />
                          </button>
                        </div>
                      </div>
                    </div>
                  </div>
                </div>
              );
            })}
          </div>
        )}
      </div>
    </div>
  );
};

function formatShortTime(ts?: number): string {
  if (!ts) return "";
  const d = new Date(ts);
  const now = new Date();
  if (d.toDateString() === now.toDateString()) {
    return d.toLocaleTimeString([], { hour: "2-digit", minute: "2-digit" });
  }
  return `${d.getMonth() + 1}/${d.getDate()}`;
}
