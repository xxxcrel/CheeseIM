import { useEffect, useMemo, useState } from "react";
import { MessageSquare, Search, UsersRound, X } from "lucide-react";
import { useWebStore } from "../store/webStore";
import { formatListTimestamp } from "../utils/format";

interface SearchHit {
  key: string;
  kind: "conversation" | "message";
  conversationId: string;
  title: string;
  snippet: string;
  timestamp: number;
  isGroup: boolean;
}

export function SearchModal() {
  const open = useWebStore((s) => s.searchOpen);
  const setOpen = useWebStore((s) => s.setSearchOpen);
  const conversations = useWebStore((s) => s.conversations);
  const getAllCachedMessages = useWebStore((s) => s.getAllCachedMessages);
  const selectConversation = useWebStore((s) => s.selectConversation);

  const [query, setQuery] = useState("");
  const [selectedIndex, setSelectedIndex] = useState(0);

  useEffect(() => {
    if (open) {
      setQuery("");
      setSelectedIndex(0);
    }
  }, [open]);

  const hits = useMemo<SearchHit[]>(() => {
    if (!open) return [];
    const q = query.trim().toLowerCase();
    const convMap = new Map(conversations.map((c) => [c.conversationId, c]));
    const out: SearchHit[] = [];

    for (const c of conversations) {
      const hay = `${c.title} ${c.targetId} ${c.conversationId} ${c.lastMessagePreview}`.toLowerCase();
      if (!q || hay.includes(q)) {
        out.push({
          key: `conv-${c.conversationId}`,
          kind: "conversation",
          conversationId: c.conversationId,
          title: c.title || c.targetId,
          snippet: c.lastMessagePreview || c.conversationId,
          timestamp: c.lastMessageTime,
          isGroup: c.kind === "group",
        });
      }
    }

    if (q) {
      const cached = getAllCachedMessages();
      let msgHits = 0;
      for (const [convId, msgs] of Object.entries(cached)) {
        const conv = convMap.get(convId);
        for (let i = msgs.length - 1; i >= 0; i--) {
          const m = msgs[i];
          if (m.revoked || !m.text) continue;
          if (m.text.toLowerCase().includes(q)) {
            out.push({
              key: `msg-${m.localId}`,
              kind: "message",
              conversationId: convId,
              title: conv?.title || convId,
              snippet: `${m.senderName || m.senderId}: ${m.text}`,
              timestamp: m.sendTime,
              isGroup: conv?.kind === "group",
            });
            msgHits += 1;
            if (msgHits >= 30) break;
          }
        }
        if (msgHits >= 30) break;
      }
    }

    return out.slice(0, 40);
  }, [open, query, conversations, getAllCachedMessages]);

  if (!open) return null;

  const choose = (hit: SearchHit) => {
    setOpen(false);
    void selectConversation(hit.conversationId);
  };

  const handleKeyDown = (e: React.KeyboardEvent<HTMLInputElement>) => {
    if (e.key === "ArrowDown") {
      e.preventDefault();
      setSelectedIndex((idx) => Math.min(Math.max(0, hits.length - 1), idx + 1));
    } else if (e.key === "ArrowUp") {
      e.preventDefault();
      setSelectedIndex((idx) => Math.max(0, idx - 1));
    } else if (e.key === "Enter" && hits[selectedIndex]) {
      e.preventDefault();
      choose(hits[selectedIndex]);
    } else if (e.key === "Escape") {
      setOpen(false);
    }
  };

  return (
    <div
      className="fixed inset-0 z-50 flex items-start justify-center pt-[12vh] p-4"
      style={{ background: "rgba(0, 0, 0, 0.45)" }}
      onClick={() => setOpen(false)}
    >
      <div
        className="w-full max-w-[540px] rounded-[8px] overflow-hidden"
        style={{
          background: "var(--bg-canvas)",
          border: "1px solid var(--border-hairline)",
          boxShadow: "var(--shadow-modal)",
        }}
        onClick={(e) => e.stopPropagation()}
      >
        <div
          className="h-11 px-3.5 flex items-center gap-2.5"
          style={{ borderBottom: "1px solid var(--border-hairline)" }}
        >
          <Search size={15} style={{ color: "var(--ink-tertiary)" }} />
          <input
            className="flex-1 bg-transparent border-0 outline-none text-sm"
            style={{ color: "var(--ink-primary)" }}
            value={query}
            onChange={(e) => {
              setQuery(e.target.value);
              setSelectedIndex(0);
            }}
            onKeyDown={handleKeyDown}
            placeholder="搜索会话名称、User ID 或已缓存消息内容..."
            autoFocus
          />
          <button type="button" className="editorial-icon-btn" onClick={() => setOpen(false)}>
            <X size={14} />
          </button>
        </div>

        <div className="max-h-[360px] overflow-y-auto p-1.5">
          {hits.length === 0 ? (
            <div className="py-10 text-center text-xs" style={{ color: "var(--ink-tertiary)" }}>
              未找到匹配结果
            </div>
          ) : (
            hits.map((hit, idx) => {
              const active = idx === selectedIndex;
              return (
                <button
                  key={hit.key}
                  type="button"
                  onClick={() => choose(hit)}
                  onMouseEnter={() => setSelectedIndex(idx)}
                  className="w-full text-left px-3 py-2 rounded-[6px] flex items-center justify-between gap-3 cursor-pointer border-0"
                  style={{
                    background: active ? "var(--accent-soft)" : "transparent",
                    color: "var(--ink-primary)",
                  }}
                >
                  <div className="flex items-center gap-2.5 min-w-0">
                    <span style={{ color: active ? "var(--accent)" : "var(--ink-tertiary)" }}>
                      {hit.isGroup ? <UsersRound size={14} /> : <MessageSquare size={14} />}
                    </span>
                    <div className="min-w-0">
                      <div className="flex items-center gap-1.5">
                        <span className="text-xs font-medium truncate">{hit.title}</span>
                        <span
                          className="text-[10px] px-1 rounded"
                          style={{ background: "var(--bg-surface)", color: "var(--ink-tertiary)" }}
                        >
                          {hit.kind === "conversation" ? "会话" : "消息"}
                        </span>
                      </div>
                      <div
                        className="text-xs truncate mt-0.5"
                        style={{ color: "var(--ink-secondary)" }}
                      >
                        {hit.snippet}
                      </div>
                    </div>
                  </div>
                  <span
                    className="text-[11px] shrink-0 tabular-nums"
                    style={{ color: "var(--ink-tertiary)" }}
                  >
                    {formatListTimestamp(hit.timestamp)}
                  </span>
                </button>
              );
            })
          )}
        </div>
      </div>
    </div>
  );
}
