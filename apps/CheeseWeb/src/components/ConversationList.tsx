import { BellOff, Pin, Plus, Search, ShieldBan, UsersRound } from "lucide-react";
import { useWebStore } from "../store/webStore";
import { ReceiveOption, type ConversationRecord } from "../types/im";
import { formatListTimestamp, getInitials } from "../utils/format";

export function ConversationList() {
  const conversations = useWebStore((s) => s.conversations);
  const activeConversationId = useWebStore((s) => s.activeConversationId);
  const draftsByConv = useWebStore((s) => s.draftsByConv);
  const typingByConv = useWebStore((s) => s.typingByConv);
  const density = useWebStore((s) => s.preferences.density);
  const selectConversation = useWebStore((s) => s.selectConversation);
  const setConversationPinned = useWebStore((s) => s.setConversationPinned);
  const setSearchOpen = useWebStore((s) => s.setSearchOpen);
  const setCreateGroupOpen = useWebStore((s) => s.setCreateGroupOpen);

  const pinned = conversations.filter((c) => c.pinned);
  const regular = conversations.filter((c) => !c.pinned);

  const renderRow = (conv: ConversationRecord) => {
    const active = conv.conversationId === activeConversationId;
    const draft = draftsByConv[conv.conversationId];
    const typing = typingByConv[conv.conversationId];
    const isMuted = conv.receiveOpt === ReceiveOption.DO_NOT_DISTURB;
    const isBlocked = conv.receiveOpt === ReceiveOption.BLOCK;

    return (
      <div
        key={conv.conversationId}
        onClick={() => void selectConversation(conv.conversationId)}
        className={`group flex items-center gap-2.5 px-2.5 rounded-[7px] cursor-pointer transition-colors ${
          density === "compact" ? "py-1.5" : "py-2"
        }`}
        style={{
          background: active ? "var(--accent-soft)" : "transparent",
        }}
        onMouseEnter={(e) => {
          if (!active) e.currentTarget.style.background = "var(--bg-surface)";
        }}
        onMouseLeave={(e) => {
          if (!active) e.currentTarget.style.background = "transparent";
        }}
      >
        {/* 头像 */}
        <div
          className="w-8 h-8 rounded-[6px] shrink-0 flex items-center justify-center text-xs font-medium"
          style={{
            background: active ? "var(--accent)" : "var(--bg-surface-hover)",
            color: active ? "var(--ink-on-accent)" : "var(--ink-primary)",
          }}
        >
          {conv.kind === "group" ? <UsersRound size={14} /> : getInitials(conv.title || conv.targetId)}
        </div>

        {/* 文本 */}
        <div className="min-w-0 flex-1">
          <div className="flex items-center justify-between gap-2">
            <span
              className="text-[13px] font-medium truncate"
              style={{ color: "var(--ink-primary)" }}
            >
              {conv.title || conv.targetId}
            </span>
            <span
              className="text-[11px] shrink-0 tabular-nums"
              style={{ color: "var(--ink-tertiary)" }}
            >
              {formatListTimestamp(conv.lastMessageTime)}
            </span>
          </div>

          <div className="flex items-center justify-between gap-2 mt-0.5">
            <span
              className="text-xs truncate"
              style={{
                color: typing
                  ? "var(--accent)"
                  : draft
                    ? "var(--status-warn)"
                    : "var(--ink-secondary)",
              }}
            >
              {typing
                ? "对方正在输入..."
                : draft
                  ? `[草稿] ${draft}`
                  : conv.lastMessagePreview || "暂无消息"}
            </span>

            <div className="flex items-center gap-1 shrink-0">
              {isBlocked && (
                <ShieldBan size={12} style={{ color: "var(--ink-tertiary)" }} />
              )}
              {isMuted && !isBlocked && (
                <BellOff size={12} style={{ color: "var(--ink-tertiary)" }} />
              )}
              {conv.unreadCount > 0 && (
                <span
                  className="min-w-[18px] h-[18px] px-1 rounded-full text-[11px] font-medium flex items-center justify-center tabular-nums"
                  style={{
                    background: isMuted ? "var(--border-strong)" : "var(--accent)",
                    color: isMuted ? "var(--ink-primary)" : "var(--ink-on-accent)",
                  }}
                >
                  {conv.unreadCount > 99 ? "99+" : conv.unreadCount}
                </span>
              )}
              <button
                type="button"
                title={conv.pinned ? "取消置顶" : "置顶"}
                onClick={(e) => {
                  e.stopPropagation();
                  void setConversationPinned(conv.conversationId, !conv.pinned);
                }}
                className="opacity-0 group-hover:opacity-100 p-0.5 rounded bg-transparent border-0 cursor-pointer transition-opacity"
                style={{ color: conv.pinned ? "var(--accent)" : "var(--ink-tertiary)" }}
              >
                <Pin size={12} />
              </button>
            </div>
          </div>
        </div>
      </div>
    );
  };

  return (
    <section
      className="w-[280px] shrink-0 h-full flex flex-col"
      style={{
        background: "var(--bg-sidebar)",
        borderRight: "1px solid var(--border-hairline)",
      }}
    >
      {/* 顶部搜索与新建群组 */}
      <div
        className="h-12 px-3 flex items-center gap-1.5 shrink-0"
        style={{ borderBottom: "1px solid var(--border-hairline)" }}
      >
        <button
          type="button"
          onClick={() => setSearchOpen(true)}
          className="flex-1 h-8 px-2.5 rounded-[6px] flex items-center justify-between text-xs cursor-pointer transition-colors"
          style={{
            background: "var(--bg-canvas)",
            border: "1px solid var(--border-hairline)",
            color: "var(--ink-secondary)",
          }}
        >
          <span className="flex items-center gap-1.5">
            <Search size={13} />
            搜索会话与消息
          </span>
          <kbd
            className="text-[10px] px-1 py-0.5 rounded font-mono-tabular"
            style={{ background: "var(--bg-surface)", color: "var(--ink-tertiary)" }}
          >
            ⌘K
          </kbd>
        </button>

        <button
          type="button"
          className="editorial-icon-btn shrink-0"
          title="创建群聊"
          onClick={() => setCreateGroupOpen(true)}
        >
          <Plus size={16} />
        </button>
      </div>

      {/* 会话列表 */}
      <div className="flex-1 overflow-y-auto px-2 py-2 space-y-3">
        {conversations.length === 0 ? (
          <div className="px-3 py-10 text-center">
            <p className="text-xs m-0" style={{ color: "var(--ink-secondary)" }}>
              暂无会话记录
            </p>
            <p className="text-[11px] mt-1 m-0" style={{ color: "var(--ink-tertiary)" }}>
              可在联系人中发起单聊，或点击右上角创建群聊。
            </p>
          </div>
        ) : (
          <>
            {pinned.length > 0 && (
              <div>
                <div
                  className="px-2.5 pb-1 text-[11px] font-medium flex items-center gap-1"
                  style={{ color: "var(--ink-tertiary)" }}
                >
                  <Pin size={10} />
                  置顶会话
                </div>
                <div className="space-y-0.5">{pinned.map(renderRow)}</div>
              </div>
            )}

            {regular.length > 0 && (
              <div>
                {pinned.length > 0 && (
                  <div
                    className="px-2.5 pb-1 text-[11px] font-medium"
                    style={{ color: "var(--ink-tertiary)" }}
                  >
                    全部会话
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
