import React, { useMemo, useRef, useState } from "react";
import { useVirtualizer } from "@tanstack/react-virtual";
import {
  BellOff,
  MoreHorizontal,
  Pin,
  Plus,
  Search,
  Users,
  X,
} from "lucide-react";
import { WindowService } from "../../bindings/github.com/cheeseim/cheesedesk/internal/service";
import { avatarGradient, useDeskStore } from "../stores/deskStore";

type ConvFilter = "all" | "unread" | "groups";

export const ConversationList: React.FC = () => {
  const conversations = useDeskStore((s) => s.conversations);
  const activeConversationId = useDeskStore((s) => s.activeConversationId);
  const typingByConv = useDeskStore((s) => s.typingByConv);
  const draftsByConv = useDeskStore((s) => s.draftsByConv);
  const selectConversation = useDeskStore((s) => s.selectConversation);
  const setCreateGroupOpen = useDeskStore((s) => s.setCreateGroupOpen);

  const [filterText, setFilterText] = useState("");
  const [filterTab, setFilterTab] = useState<ConvFilter>("all");
  const scrollRef = useRef<HTMLDivElement>(null);

  const filtered = useMemo(() => {
    const q = filterText.trim().toLowerCase();
    return conversations.filter((c) => {
      if (filterTab === "unread" && c.unreadCount <= 0) return false;
      if (filterTab === "groups" && !c.conversationId.startsWith("g:") && c.kind !== 1) return false;
      if (!q) return true;
      return (
        (c.title || "").toLowerCase().includes(q) ||
        c.conversationId.toLowerCase().includes(q) ||
        (c.lastMessagePreview || "").toLowerCase().includes(q)
      );
    });
  }, [conversations, filterText, filterTab]);

  const unreadTotal = useMemo(
    () => conversations.reduce((sum, c) => sum + (c.unreadCount > 0 ? 1 : 0), 0),
    [conversations],
  );

  const rowVirtualizer = useVirtualizer({
    count: filtered.length,
    getScrollElement: () => scrollRef.current,
    estimateSize: () => 68,
    overscan: 6,
  });

  const openNativeMenu = (
    x: number,
    y: number,
    convId: string,
    title: string,
    pinned: boolean,
    muted: boolean,
    unread: number,
  ) => {
    void WindowService.ShowConversationContextMenu(x, y, convId, title, pinned, muted, unread);
  };

  return (
    <aside className="w-[288px] shrink-0 rounded-[22px] lg-panel flex flex-col overflow-hidden">
      {/* 搜索框与分组筛选 */}
      <div className="p-2.5 space-y-2 border-b lg-divider">
        <div className="flex items-center gap-1.5">
          <div className="flex-1 flex items-center gap-2 rounded-xl lg-input px-2.5 py-1.5">
            <Search className="h-3.5 w-3.5 lg-text-3 shrink-0" />
            <input
              value={filterText}
              onChange={(e) => setFilterText(e.target.value)}
              placeholder="筛选会话..."
              className="w-full bg-transparent text-xs lg-text-1 placeholder:opacity-50 outline-none"
            />
            {filterText && (
              <button
                type="button"
                onClick={() => setFilterText("")}
                className="lg-text-3 hover:opacity-100 shrink-0"
                title="清空筛选"
              >
                <X className="h-3 w-3" />
              </button>
            )}
          </div>
          <button
            type="button"
            title="发起群聊 (⌘N)"
            onClick={() => setCreateGroupOpen(true)}
            className="h-[30px] w-[30px] rounded-xl lg-pill flex items-center justify-center shrink-0"
          >
            <Plus className="h-4 w-4" />
          </button>
        </div>

        <div className="grid grid-cols-3 gap-1 p-0.5 rounded-xl lg-input">
          {[
            { id: "all" as ConvFilter, label: "全部" },
            { id: "unread" as ConvFilter, label: unreadTotal > 0 ? `未读 (${unreadTotal})` : "未读" },
            { id: "groups" as ConvFilter, label: "群聊" },
          ].map((tab) => (
            <button
              key={tab.id}
              type="button"
              onClick={() => setFilterTab(tab.id)}
              className={`py-1 rounded-[10px] text-[11px] font-medium transition ${
                filterTab === tab.id ? "lg-pill-active" : "lg-text-3 hover:opacity-90"
              }`}
            >
              {tab.label}
            </button>
          ))}
        </div>
      </div>

      {/* 虚拟滚动会话列表 */}
      <div ref={scrollRef} className="flex-1 overflow-y-auto px-2 py-1.5">
        {filtered.length === 0 ? (
          <div className="py-16 text-center space-y-2.5">
            <div className="text-xs lg-text-3">
              {filterTab === "unread" ? "没有未读会话" : filterTab === "groups" ? "暂无群聊" : "暂无会话"}
            </div>
            {filterTab === "groups" && (
              <button
                type="button"
                onClick={() => setCreateGroupOpen(true)}
                className="px-3 py-1.5 rounded-full lg-pill text-[11px] font-medium"
              >
                + 发起第一个群聊
              </button>
            )}
          </div>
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
              const draftText = !isActive ? (draftsByConv[conv.conversationId] ?? "").trim() : "";
              const isGroup = conv.conversationId.startsWith("g:") || conv.kind === 1;
              const displayTitle = conv.title || conv.conversationId;
              const isMuted = conv.notNotify || conv.receiveOpt === 2 || conv.receiveOpt === 1;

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
                    onContextMenu={(e) => {
                      e.preventDefault();
                      openNativeMenu(
                        Math.round(e.clientX),
                        Math.round(e.clientY),
                        conv.conversationId,
                        displayTitle,
                        Boolean(conv.pinned),
                        isMuted,
                        conv.unreadCount,
                      );
                    }}
                    onKeyDown={(e) => {
                      if (e.key === "Enter") void selectConversation(conv.conversationId);
                    }}
                    className={`group h-full rounded-[15px] px-2.5 py-2 flex items-center gap-2.5 cursor-pointer border transition ${
                      isActive ? "lg-pill-active" : "border-transparent lg-row-hover"
                    }`}
                  >
                    {/* 头像 */}
                    <div className="relative shrink-0">
                      <div
                        className={`h-10 w-10 rounded-[14px] bg-gradient-to-br ${
                          isGroup ? "from-sky-400 to-indigo-500" : avatarGradient(conv.conversationId)
                        } text-white flex items-center justify-center text-xs font-bold shadow-sm`}
                      >
                        {isGroup ? <Users className="h-4 w-4" /> : displayTitle.slice(-2).toUpperCase()}
                      </div>
                      {conv.pinned && (
                        <span className="absolute -top-1 -right-1 h-4 w-4 rounded-full bg-amber-400 text-slate-950 flex items-center justify-center shadow-sm">
                          <Pin className="h-2.5 w-2.5" />
                        </span>
                      )}
                    </div>

                    {/* 摘要 */}
                    <div className="min-w-0 flex-1">
                      <div className="flex items-center justify-between gap-1.5">
                        <span className="text-[13px] font-semibold lg-text-1 truncate flex items-center gap-1">
                          {displayTitle}
                          {isMuted && <BellOff className="h-3 w-3 lg-text-3 shrink-0" />}
                        </span>
                        <span className="text-[10px] lg-text-3 shrink-0 tabular-nums">
                          {formatShortTime(conv.lastMessageTime)}
                        </span>
                      </div>

                      <div className="flex items-center justify-between gap-1.5 mt-0.5">
                        <span className="text-[11.5px] truncate lg-text-2">
                          {typing ? (
                            <span className="text-emerald-500 font-medium">{typing.senderLabel} 正在输入...</span>
                          ) : draftText ? (
                            <span>
                              <span className="text-rose-500 font-medium mr-1">[草稿]</span>
                              {draftText}
                            </span>
                          ) : (
                            conv.lastMessagePreview || "点击开始对话"
                          )}
                        </span>

                        <div className="flex items-center gap-1 shrink-0">
                          {conv.unreadCount > 0 && (
                            <span
                              className={`min-w-[18px] h-[18px] px-1.5 rounded-full text-[10px] font-bold flex items-center justify-center tabular-nums ${
                                isMuted
                                  ? "bg-slate-500/45 text-white"
                                  : "bg-amber-400 text-slate-950 shadow-sm"
                              }`}
                            >
                              {conv.unreadCount > 99 ? "99+" : conv.unreadCount}
                            </span>
                          )}
                          <button
                            type="button"
                            title="更多操作（原生右键菜单）"
                            onClick={(e) => {
                              e.stopPropagation();
                              openNativeMenu(
                                Math.round(e.clientX),
                                Math.round(e.clientY),
                                conv.conversationId,
                                displayTitle,
                                Boolean(conv.pinned),
                                isMuted,
                                conv.unreadCount,
                              );
                            }}
                            className="opacity-0 group-hover:opacity-100 h-5 w-5 rounded-md lg-row-hover flex items-center justify-center lg-text-3 hover:opacity-100 transition"
                          >
                            <MoreHorizontal className="h-3.5 w-3.5" />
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
    </aside>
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
