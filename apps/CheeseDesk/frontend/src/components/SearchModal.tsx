import React, { useEffect, useRef, useState } from "react";
import { MessageSquareText, Search, X } from "lucide-react";
import { SearchService } from "../../bindings/github.com/cheeseim/cheesedesk/internal/service";
import type { SearchHit } from "../../bindings/github.com/cheeseim/cheesedesk/internal/store";
import { useDeskStore } from "../stores/deskStore";

export const SearchModal: React.FC = () => {
  const open = useDeskStore((s) => s.searchOpen);
  const setOpen = useDeskStore((s) => s.setSearchOpen);
  const selectConversation = useDeskStore((s) => s.selectConversation);

  const [query, setQuery] = useState("");
  const [hits, setHits] = useState<SearchHit[]>([]);
  const [selectedIdx, setSelectedIdx] = useState(0);
  const [loading, setLoading] = useState(false);
  const inputRef = useRef<HTMLInputElement>(null);

  useEffect(() => {
    if (open) {
      setTimeout(() => inputRef.current?.focus(), 20);
    } else {
      setQuery("");
      setHits([]);
      setSelectedIdx(0);
    }
  }, [open]);

  useEffect(() => {
    if (!open) return;
    const onKey = (e: KeyboardEvent) => {
      if (e.key === "Escape") {
        setOpen(false);
      } else if (e.key === "ArrowDown" && hits.length > 0) {
        e.preventDefault();
        setSelectedIdx((i) => (i + 1) % hits.length);
      } else if (e.key === "ArrowUp" && hits.length > 0) {
        e.preventDefault();
        setSelectedIdx((i) => (i - 1 + hits.length) % hits.length);
      } else if (e.key === "Enter" && hits.length > 0) {
        e.preventDefault();
        const hit = hits[selectedIdx] ?? hits[0];
        if (hit) {
          setOpen(false);
          void selectConversation(hit.conversationId);
        }
      }
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [open, hits, selectedIdx, selectConversation, setOpen]);

  useEffect(() => {
    if (!open) return;
    const trimmed = query.trim();
    if (!trimmed) {
      setHits([]);
      setSelectedIdx(0);
      return;
    }
    const timer = window.setTimeout(async () => {
      setLoading(true);
      try {
        const res = await SearchService.SearchMessages(trimmed, "", 30);
        setHits(res ?? []);
        setSelectedIdx(0);
      } catch {
        setHits([]);
      } finally {
        setLoading(false);
      }
    }, 120);
    return () => window.clearTimeout(timer);
  }, [open, query]);

  if (!open) return null;

  return (
    <div
      className="fixed inset-0 z-50 bg-black/35 backdrop-blur-md flex items-start justify-center pt-20 px-4"
      onClick={() => setOpen(false)}
    >
      <div
        className="w-full max-w-xl rounded-[24px] lg-modal overflow-hidden"
        onClick={(e) => e.stopPropagation()}
      >
        <div className="flex items-center gap-3 px-4 py-3 border-b lg-divider">
          <Search className="h-4 w-4 text-amber-500 shrink-0" />
          <input
            ref={inputRef}
            value={query}
            onChange={(e) => setQuery(e.target.value)}
            placeholder="Spotlight 全局搜索本地 SQLite FTS5 聊天记录..."
            className="flex-1 bg-transparent text-sm lg-text-1 placeholder:opacity-50 outline-none select-text"
          />
          <kbd className="text-[10px] font-mono lg-text-3 px-1.5 py-0.5 rounded-md lg-pill">ESC</kbd>
          <button
            type="button"
            onClick={() => setOpen(false)}
            className="h-7 w-7 rounded-full lg-pill flex items-center justify-center"
          >
            <X className="h-3.5 w-3.5" />
          </button>
        </div>

        <div className="max-h-96 overflow-y-auto p-2 space-y-1">
          {loading && <div className="px-3 py-8 text-center text-xs lg-text-3">检索中...</div>}
          {!loading && query.trim() && hits.length === 0 && (
            <div className="px-3 py-10 text-center text-xs lg-text-3">未找到匹配的本地历史消息</div>
          )}
          {!loading && !query.trim() && (
            <div className="px-3 py-10 text-center text-xs lg-text-3">
              输入关键词检索当前账号离线 SQLite 聊天记录（↑/↓ 选择，Enter 直达会话，Esc 关闭）
            </div>
          )}
          {hits.map((hit, idx) => (
            <button
              key={`${hit.conversationId}-${hit.seq}-${idx}`}
              type="button"
              onMouseEnter={() => setSelectedIdx(idx)}
              onClick={() => {
                setOpen(false);
                void selectConversation(hit.conversationId);
              }}
              className={`w-full text-left rounded-2xl px-3.5 py-2.5 transition flex items-start gap-3 border ${
                idx === selectedIdx ? "lg-pill-active" : "border-transparent lg-row-hover"
              }`}
            >
              <MessageSquareText className="h-4 w-4 text-amber-500 mt-0.5 shrink-0" />
              <div className="min-w-0 flex-1">
                <div className="flex items-center justify-between gap-2 text-xs">
                  <span className="font-medium lg-text-1 truncate">
                    {hit.senderLabel || hit.senderId} · <span className="lg-text-3 font-mono">{hit.conversationId}</span>
                  </span>
                  <span className="text-[11px] lg-text-3 shrink-0 tabular-nums">
                    {hit.sendTime ? new Date(hit.sendTime).toLocaleString() : ""}
                  </span>
                </div>
                <p className="text-xs lg-text-2 mt-1 line-clamp-2 break-words">{hit.content}</p>
              </div>
            </button>
          ))}
        </div>
      </div>
    </div>
  );
};
