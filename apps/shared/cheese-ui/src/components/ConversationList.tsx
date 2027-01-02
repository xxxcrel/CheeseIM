import { useMemo, useState } from "react";
import { BellOff, Pin, Plus, Search, ShieldBan } from "lucide-react";
import { normalizeAppLocale } from "../../../i18n/errors/index";
import { useIMStore } from "../context/IMStoreContext";
import { ReceiveOption, type ConversationRecord } from "../types/im";
import { formatListTimestamp } from "../utils/format";
import { resolveConversationPreview } from "../utils/preview";
import { Avatar } from "./ui/Avatar";
import {
  AdaptiveButton,
  AdaptiveSegmentedControl,
  useLiquidGlassEnabled,
} from "./ui/glass/AdaptiveControls";

type ConvFilter = "all" | "unread" | "groups";

export function ConversationList() {
  const conversations = useIMStore((s) => s.conversations);
  const activeConversationId = useIMStore((s) => s.activeConversationId);
  const session = useIMStore((s) => s.session);
  const roster = useIMStore((s) => s.roster);
  const userAvatars = useIMStore((s) => s.userAvatars);
  const draftsByConv = useIMStore((s) => s.draftsByConv);
  const typingByConv = useIMStore((s) => s.typingByConv);
  const density = useIMStore((s) => s.preferences.density);
  const locale = normalizeAppLocale(useIMStore((s) => s.preferences.locale));
  const selectConversation = useIMStore((s) => s.selectConversation);
  const setConversationPinned = useIMStore((s) => s.setConversationPinned);
  const setSearchOpen = useIMStore((s) => s.setSearchOpen);
  const setCreateGroupOpen = useIMStore((s) => s.setCreateGroupOpen);
  const liquidGlass = useLiquidGlassEnabled();

  const [filter, setFilter] = useState<ConvFilter>("all");

  const filtered = useMemo(() => {
    if (filter === "unread") return conversations.filter((c) => c.unreadCount > 0);
    if (filter === "groups") return conversations.filter((c) => c.kind === "group");
    return conversations;
  }, [conversations, filter]);

  const unreadTotalCount = useMemo(
    () => conversations.filter((c) => c.unreadCount > 0).length,
    [conversations],
  );

  const pinned = filtered.filter((c) => c.pinned);
  const regular = filtered.filter((c) => !c.pinned);

  const renderRow = (conv: ConversationRecord) => {
    const active = conv.conversationId === activeConversationId;
    const draft = draftsByConv[conv.conversationId];
    const typing = typingByConv[conv.conversationId];
    const isMuted = conv.receiveOpt === ReceiveOption.DO_NOT_DISTURB;
    const isBlocked = conv.receiveOpt === ReceiveOption.BLOCK;
    const isDismissed = conv.kind === "group" && Boolean(conv.dismissed);
    const previewText = resolveConversationPreview(conv, locale, session?.userId);

    return (
      <div
        key={conv.conversationId}
        role="button"
        tabIndex={0}
        onClick={() => void selectConversation(conv.conversationId)}
        onKeyDown={(e) => {
          if (e.key === "Enter" || e.key === " ") {
            e.preventDefault();
            void selectConversation(conv.conversationId);
          }
        }}
        className={`relative group flex items-center gap-3 px-3 rounded-[11px] cursor-pointer transition-all ${
          density === "compact" ? "py-2" : "py-2.5"
        } ${active ? "conv-item-active" : "conv-item-idle"}`}
      >
        <Avatar
          seed={conv.targetId || conv.conversationId}
          label={conv.title || conv.targetId}
          src={
            conv.avatarUrl ||
            (conv.kind === "group"
              ? roster.groups.find((g) => g.groupId === conv.targetId)?.avatarUrl
              : userAvatars?.[conv.targetId] ||
                roster.friends.find((f) => f.userId === conv.targetId)?.avatarUrl)
          }
          kind={conv.kind === "group" ? "group" : "user"}
          size="lg"
          className="w-10 h-10"
        />

        {/* 会话内容摘要 */}
        <div className="min-w-0 flex-1">
          <div className="flex items-center justify-between gap-2">
            <span
              className="text-[13.5px] font-semibold truncate flex items-center gap-1.5"
              style={{ color: "var(--ink-primary)" }}
            >
              <span className="truncate">{conv.title || conv.targetId}</span>
              {isDismissed && (
                <span
                  className="text-[10px] font-medium px-1 py-0.5 rounded-[4px] shrink-0 leading-none"
                  style={{
                    background: "var(--status-danger-bg)",
                    color: "var(--status-danger)",
                  }}
                >
                  已解散
                </span>
              )}
              {conv.pinned && (
                <Pin size={11} className="shrink-0" style={{ color: "var(--ink-tertiary)" }} />
              )}
            </span>
            <span
              className="text-[11.5px] shrink-0 font-mono-tabular"
              style={{ color: active ? "var(--selection-ink)" : "var(--ink-tertiary)" }}
            >
              {formatListTimestamp(conv.lastMessageTime)}
            </span>
          </div>

          <div className="flex items-center justify-between gap-2 mt-0.5">
            <span
              className="text-[12.5px] truncate"
              style={{
                color: isDismissed
                  ? "var(--ink-tertiary)"
                  : typing
                    ? "var(--accent)"
                    : draft
                      ? "var(--status-warn)"
                      : "var(--ink-secondary)",
              }}
            >
              {isDismissed
                ? previewText || (locale === "en-US" ? "Group dismissed" : "该群聊已解散")
                : typing
                  ? locale === "en-US"
                    ? "Typing..."
                    : "对方正在输入..."
                  : draft
                    ? `${locale === "en-US" ? "[Draft]" : "[草稿]"} ${draft}`
                    : previewText || (locale === "en-US" ? "No messages yet" : "暂无消息")}
            </span>

            <div className="flex items-center gap-1.5 shrink-0">
              <button
                type="button"
                aria-label={conv.pinned ? "取消置顶" : "置顶会话"}
                title={conv.pinned ? "取消置顶" : "置顶"}
                onClick={(e) => {
                  e.stopPropagation();
                  void setConversationPinned(conv.conversationId, !conv.pinned);
                }}
                className="hidden group-hover:inline-flex focus-visible:inline-flex items-center justify-center p-1 rounded-[6px] bg-transparent border-0 cursor-pointer"
                style={{ color: conv.pinned ? "var(--accent)" : "var(--ink-tertiary)" }}
              >
                <Pin size={12} />
              </button>
              {isBlocked && (
                <ShieldBan size={13} style={{ color: "var(--ink-tertiary)" }} />
              )}
              {isMuted && !isBlocked && (
                <BellOff size={13} style={{ color: "var(--ink-tertiary)" }} />
              )}
              {conv.unreadCount > 0 && (
                <span
                  className={`count-pill ${
                    isMuted ? "" : active ? "count-pill--accent" : ""
                  }`}
                  style={
                    !isMuted && !active
                      ? {
                          background: "var(--unread-badge-bg)",
                          borderColor: "transparent",
                          color: "var(--unread-badge-ink)",
                        }
                      : undefined
                  }
                >
                  {conv.unreadCount > 99 ? "99+" : conv.unreadCount}
                </span>
              )}
            </div>
          </div>
        </div>
      </div>
    );
  };

  return (
    <section
      aria-label="会话列表"
      className="w-[300px] shrink-0 h-full flex flex-col"
      style={{
        background: "var(--bg-sidebar)",
        borderRight: "1px solid var(--border-hairline)",
      }}
    >
      {/* 顶部标题、搜索与新建群组 */}
      <div
        className={`px-3.5 shrink-0 wails-drag ${
          liquidGlass ? "pt-2.5 pb-3 space-y-2.5" : "pt-3 pb-2.5 space-y-2.5"
        }`}
        style={{ borderBottom: "1px solid var(--border-hairline)" }}
      >
        <div className="flex items-center gap-2">
          {liquidGlass ? (
            <>
              <AdaptiveButton
                variant="secondary"
                glassSize="md"
                onClick={() => setSearchOpen(true)}
                aria-label="搜索会话与消息"
                className="flex-1 min-w-0 !justify-between !px-3.5 !font-normal text-[13px]"
                glassClassName="!text-[var(--ink-secondary)]"
              >
                <span className="flex items-center gap-2 truncate">
                  <Search size={14} style={{ color: "var(--ink-tertiary)" }} />
                  <span>搜索会话与消息</span>
                </span>
                <kbd
                  className="text-[11px] px-2 py-0.5 rounded-full font-mono-tabular"
                  style={{
                    background: "var(--bg-surface)",
                    color: "var(--ink-tertiary)",
                    border: "1px solid var(--border-hairline)",
                  }}
                >
                  ⌘K
                </kbd>
              </AdaptiveButton>
              <AdaptiveButton
                variant="secondary"
                glassSize="md"
                glassIconOnly
                onClick={() => setCreateGroupOpen(true)}
                aria-label="新建群聊"
                title="新建群聊"
                glassClassName="!text-[var(--ink-secondary)]"
              >
                <Plus size={16} />
              </AdaptiveButton>
            </>
          ) : (
            <>
              <button
                type="button"
                onClick={() => setSearchOpen(true)}
                aria-label="搜索会话与消息"
                className="flex-1 h-9 px-3 rounded-[9px] flex items-center justify-between text-[13px] cursor-pointer transition-colors"
                style={{
                  background: "var(--bg-input)",
                  border: "1px solid var(--border-hairline)",
                  color: "var(--ink-secondary)",
                }}
              >
                <span className="flex items-center gap-2 truncate">
                  <Search size={14} style={{ color: "var(--ink-tertiary)" }} />
                  <span>搜索会话与消息</span>
                </span>
                <kbd className="kbd-cap font-mono-tabular">⌘K</kbd>
              </button>
              <button
                type="button"
                onClick={() => setCreateGroupOpen(true)}
                aria-label="新建群聊"
                title="新建群聊"
                className="editorial-icon-btn h-9 w-9 shrink-0"
                style={{
                  background: "var(--bg-input)",
                  border: "1px solid var(--border-hairline)",
                }}
              >
                <Plus size={16} />
              </button>
            </>
          )}
        </div>

        {/* 筛选分段条（等宽三等分） */}
        <AdaptiveSegmentedControl<ConvFilter>
          ariaLabel="会话筛选"
          roleMode="tablist"
          fullWidth
          size="sm"
          value={filter}
          onValueChange={setFilter}
          options={[
            { value: "all", label: "全部" },
            {
              value: "unread",
              label: unreadTotalCount > 0 ? `未读 (${unreadTotalCount})` : "未读",
            },
            { value: "groups", label: "群聊" },
          ]}
        />
      </div>

      {/* 会话列表 */}
      <div className="flex-1 overflow-y-auto px-2 py-2 space-y-0.5">
        {filtered.length === 0 ? (
          <div className="px-4 py-12 text-center">
            <p className="text-[13px] font-medium m-0" style={{ color: "var(--ink-tertiary)" }}>
              {filter === "unread"
                ? "没有未读会话"
                : filter === "groups"
                  ? "暂未加入任何群聊"
                  : "暂无会话"}
            </p>
          </div>
        ) : (
          <>
            {pinned.length > 0 && (
              <div className="mb-2">
                <div
                  className="px-3 pt-1 pb-1 text-[11px] font-semibold tracking-wide"
                  style={{ color: "var(--ink-tertiary)" }}
                >
                  置顶会话
                </div>
                <div className="space-y-0.5">{pinned.map(renderRow)}</div>
              </div>
            )}
            {regular.length > 0 && (
              <div>
                {pinned.length > 0 && (
                  <div
                    className="px-3 pt-1.5 pb-1 text-[11px] font-semibold tracking-wide"
                    style={{ color: "var(--ink-tertiary)" }}
                  >
                    最近沟通
                  </div>
                )}
                <div className="space-y-0.5">{regular.map(renderRow)}</div>
              </div>
            )}
          </>
        )}
      </div>
    </section>
  );
}
