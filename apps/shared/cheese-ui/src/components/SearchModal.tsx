import { useEffect, useMemo, useState } from "react";
import { Loader2, MessageSquare, Search, UsersRound, X } from "lucide-react";
import { normalizeAppLocale } from "../../../i18n/errors/index";
import { useIMStore } from "../context/IMStoreContext";
import type { SearchMessageHit } from "../types/im";
import { formatListTimestamp } from "../utils/format";
import { resolveConversationPreview } from "../utils/preview";
import { ModalShell } from "./ui/ModalShell";
import { AdaptiveButton } from "./ui/glass/AdaptiveControls";

interface SearchHit {
  key: string;
  kind: "conversation" | "message";
  conversationId: string;
  title: string;
  snippet: string;
  timestamp: number;
  isGroup: boolean;
}

/**
 * 全局快速搜索弹窗：瞬时匹配会话，并异步调用宿主 searchMessages（Web 本地缓存 / Desk SQLite FTS5）。
 */
export function SearchModal() {
  const open = useIMStore((s) => s.searchOpen);
  const setOpen = useIMStore((s) => s.setSearchOpen);
  const conversations = useIMStore((s) => s.conversations);
  const session = useIMStore((s) => s.session);
  const locale = normalizeAppLocale(useIMStore((s) => s.preferences.locale));
  const searchMessages = useIMStore((s) => s.searchMessages);
  const selectConversation = useIMStore((s) => s.selectConversation);

  const [query, setQuery] = useState("");
  const [selectedIndex, setSelectedIndex] = useState(0);
  const [messageHits, setMessageHits] = useState<SearchMessageHit[]>([]);
  const [searching, setSearching] = useState(false);

  useEffect(() => {
    if (open) {
      setQuery("");
      setSelectedIndex(0);
      setMessageHits([]);
      setSearching(false);
    }
  }, [open]);

  useEffect(() => {
    if (!open) return;
    const trimmed = query.trim();
    if (!trimmed) {
      setMessageHits([]);
      setSearching(false);
      return;
    }

    let cancelled = false;
    setSearching(true);
    const timer = window.setTimeout(() => {
      void searchMessages(trimmed)
        .then((res) => {
          if (!cancelled) {
            setMessageHits(res ?? []);
            setSearching(false);
          }
        })
        .catch(() => {
          if (!cancelled) {
            setMessageHits([]);
            setSearching(false);
          }
        });
    }, 100);

    return () => {
      cancelled = true;
      window.clearTimeout(timer);
    };
  }, [open, query, searchMessages]);

  const hits = useMemo<SearchHit[]>(() => {
    if (!open) return [];
    const q = query.trim().toLowerCase();
    const out: SearchHit[] = [];

    for (const c of conversations) {
      const preview = resolveConversationPreview(c, locale, session?.userId);
      const hay = `${c.title} ${c.targetId} ${c.conversationId} ${c.lastMessagePreview} ${preview}`.toLowerCase();
      if (!q || hay.includes(q)) {
        out.push({
          key: `conv-${c.conversationId}`,
          kind: "conversation",
          conversationId: c.conversationId,
          title: c.title || c.targetId,
          snippet: preview || c.conversationId,
          timestamp: c.lastMessageTime,
          isGroup: c.kind === "group",
        });
      }
    }

    if (q) {
      for (const hit of messageHits) {
        out.push({
          key: hit.key,
          kind: "message",
          conversationId: hit.conversationId,
          title: hit.title,
          snippet: hit.snippet,
          timestamp: hit.timestamp,
          isGroup: hit.isGroup,
        });
      }
    }

    return out.slice(0, 40);
  }, [open, query, conversations, messageHits, locale, session?.userId]);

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
    <ModalShell
      open={open}
      onClose={() => setOpen(false)}
      ariaLabel="快速搜索会话与消息"
      maxWidthClass="max-w-[540px]"
      align="top"
    >
      <div
        className="h-12 px-4 flex items-center gap-2.5"
        style={{ borderBottom: "1px solid var(--border-hairline)" }}
      >
        {searching ? (
          <Loader2 size={16} className="animate-spin" style={{ color: "var(--accent)" }} />
        ) : (
          <Search size={16} style={{ color: "var(--ink-tertiary)" }} />
        )}
        <input
          aria-label="搜索关键词"
          className="plain-input flex-1 text-[14px]"
          value={query}
          onChange={(e) => {
            setQuery(e.target.value);
            setSelectedIndex(0);
          }}
          onKeyDown={handleKeyDown}
          placeholder="搜索会话名称、User ID 或历史消息内容..."
          autoFocus
        />
        <AdaptiveButton
          variant="subtle"
          glassSize="sm"
          glassIconOnly
          aria-label="关闭搜索"
          title="关闭"
          onClick={() => setOpen(false)}
        >
          <X size={15} />
        </AdaptiveButton>
      </div>

      <div className="max-h-[360px] overflow-y-auto p-2 space-y-0.5">
        {hits.length === 0 ? (
          <div className="py-10 text-center text-xs" style={{ color: "var(--ink-tertiary)" }}>
            {searching ? "正在检索..." : "未找到匹配结果"}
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
                className="w-full text-left px-3 py-2 rounded-[9px] flex items-center justify-between gap-3 cursor-pointer transition-colors"
                style={{
                  background: active ? "var(--selection-bg)" : "transparent",
                  border: active
                    ? "1px solid var(--selection-border)"
                    : "1px solid transparent",
                  color: "var(--ink-primary)",
                }}
              >
                <div className="flex items-center gap-2.5 min-w-0">
                  <span style={{ color: active ? "var(--selection-ink)" : "var(--ink-tertiary)" }}>
                    {hit.isGroup ? <UsersRound size={14} /> : <MessageSquare size={14} />}
                  </span>
                  <div className="min-w-0">
                    <div className="flex items-center gap-1.5">
                      <span className="text-xs font-medium truncate">{hit.title}</span>
                      <span
                        className="text-[10px] px-1.5 py-0.5 rounded-[5px] leading-none"
                        style={{
                          background: active ? "var(--selection-bg)" : "var(--bg-surface)",
                          color: active ? "var(--selection-ink)" : "var(--ink-tertiary)",
                          border: `1px solid ${active ? "var(--selection-border)" : "var(--border-hairline)"}`,
                        }}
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
                  className="text-[11px] shrink-0 font-mono-tabular"
                  style={{ color: active ? "var(--selection-ink)" : "var(--ink-tertiary)" }}
                >
                  {formatListTimestamp(hit.timestamp)}
                </span>
              </button>
            );
          })
        )}
      </div>
    </ModalShell>
  );
}
