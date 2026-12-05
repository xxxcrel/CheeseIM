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
  const [loading, setLoading] = useState(false);
  const inputRef = useRef<HTMLInputElement>(null);

  useEffect(() => {
    if (open) {
      setTimeout(() => inputRef.current?.focus(), 20);
    } else {
      setQuery("");
      setHits([]);
    }
  }, [open]);

  useEffect(() => {
    if (!open) return;
    const trimmed = query.trim();
    if (!trimmed) {
      setHits([]);
      return;
    }
    const timer = window.setTimeout(async () => {
      setLoading(true);
      try {
        const res = await SearchService.SearchMessages(trimmed, "", 30);
        setHits(res ?? []);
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
      className="fixed inset-0 z-50 bg-slate-950/70 backdrop-blur-sm flex items-start justify-center pt-20 px-4"
      onClick={() => setOpen(false)}
    >
      <div
        className="w-full max-w-xl rounded-2xl border border-white/10 bg-slate-900 shadow-2xl overflow-hidden"
        onClick={(e) => e.stopPropagation()}
      >
        <div className="flex items-center gap-2.5 px-4 py-3 border-b border-white/10">
          <Search className="h-4 w-4 text-amber-400 shrink-0" />
          <input
            ref={inputRef}
            value={query}
            onChange={(e) => setQuery(e.target.value)}
            placeholder="搜索本地 SQLite FTS5 聊天记录..."
            className="flex-1 bg-transparent text-sm text-slate-100 placeholder:text-slate-500 outline-none"
          />
          <button
            type="button"
            onClick={() => setOpen(false)}
            className="p-1 rounded-lg text-slate-400 hover:text-slate-100 hover:bg-white/5"
          >
            <X className="h-4 w-4" />
          </button>
        </div>

        <div className="max-h-96 overflow-y-auto p-2 space-y-1">
          {loading && <div className="px-3 py-6 text-center text-xs text-slate-400">检索中...</div>}
          {!loading && query.trim() && hits.length === 0 && (
            <div className="px-3 py-8 text-center text-xs text-slate-500">未找到匹配的本地历史消息</div>
          )}
          {!loading && !query.trim() && (
            <div className="px-3 py-8 text-center text-xs text-slate-500">
              输入关键词检索当前账号的离线 SQLite 聊天记录（自动排除已撤回消息）
            </div>
          )}
          {hits.map((hit, idx) => (
            <button
              key={`${hit.conversationId}-${hit.seq}-${idx}`}
              type="button"
              onClick={() => {
                setOpen(false);
                void selectConversation(hit.conversationId);
              }}
              className="w-full text-left rounded-xl px-3 py-2.5 hover:bg-white/5 transition flex items-start gap-3"
            >
              <MessageSquareText className="h-4 w-4 text-slate-400 mt-0.5 shrink-0" />
              <div className="min-w-0 flex-1">
                <div className="flex items-center justify-between gap-2 text-xs">
                  <span className="font-medium text-slate-200 truncate">
                    {hit.senderLabel || hit.senderId} · <span className="text-slate-400 font-mono">{hit.conversationId}</span>
                  </span>
                  <span className="text-[11px] text-slate-500 shrink-0">
                    {hit.sendTime ? new Date(hit.sendTime).toLocaleString() : ""}
                  </span>
                </div>
                <p className="text-xs text-slate-300 mt-1 line-clamp-2 break-words">{hit.content}</p>
              </div>
            </button>
          ))}
        </div>
      </div>
    </div>
  );
};
