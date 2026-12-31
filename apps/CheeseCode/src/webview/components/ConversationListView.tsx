import React, { useMemo, useRef, useState } from "react";
import type {
  ConnectionPhase,
  ConversationProjection,
  SessionStatusPayload,
  UiActionKind,
} from "../../shared/events";

export interface ConversationListViewProps {
  session: SessionStatusPayload;
  conversations: ConversationProjection[];
  loading: boolean;
  error?: string;
  activeConversationId?: string;
  compact?: boolean;
  onOpen: (conversationId: string) => void;
  onUiAction: (action: UiActionKind) => void;
}

type FilterTab = "all" | "unread" | "group";

const STATUS_META: Record<ConnectionPhase, { label: string; tone: string }> = {
  connected: { label: "已连接", tone: "ok" },
  connecting: { label: "连接中", tone: "pending" },
  authenticating: { label: "正在认证", tone: "pending" },
  reconnecting: { label: "重连中", tone: "warn" },
  disconnected: { label: "离线", tone: "offline" },
  signed_out: { label: "未登录", tone: "offline" },
  auth_error: { label: "鉴权失败", tone: "error" },
};

const AVATAR_PALETTE = [
  "#d97706",
  "#2563eb",
  "#059669",
  "#7c3aed",
  "#db2777",
  "#0891b2",
  "#4f46e5",
  "#ca8a04",
];

function avatarColor(seed: string): string {
  let hash = 0;
  for (let i = 0; i < seed.length; i++) {
    hash = (hash * 31 + seed.charCodeAt(i)) | 0;
  }
  const idx = Math.abs(hash) % AVATAR_PALETTE.length;
  return AVATAR_PALETTE[idx];
}

function getInitials(title: string): string {
  const trimmed = title.trim();
  if (!trimmed) {
    return "?";
  }
  const parts = trimmed.split(/\s+/).filter(Boolean);
  if (parts.length >= 2) {
    return (parts[0][0] + parts[1][0]).toUpperCase();
  }
  return trimmed.slice(0, 2).toUpperCase();
}

function formatConversationTime(ts: number): string {
  if (!ts) {
    return "";
  }
  const d = new Date(ts);
  const now = new Date();
  const sameDay =
    d.getFullYear() === now.getFullYear() &&
    d.getMonth() === now.getMonth() &&
    d.getDate() === now.getDate();
  if (sameDay) {
    return `${String(d.getHours()).padStart(2, "0")}:${String(d.getMinutes()).padStart(2, "0")}`;
  }
  return `${d.getMonth() + 1}/${d.getDate()}`;
}

export const ConversationListView: React.FC<ConversationListViewProps> = ({
  session,
  conversations,
  loading,
  error,
  activeConversationId,
  compact = false,
  onOpen,
  onUiAction,
}) => {
  const [search, setSearch] = useState("");
  const [filter, setFilter] = useState<FilterTab>("all");
  const [focusedIndex, setFocusedIndex] = useState<number>(-1);
  const searchInputRef = useRef<HTMLInputElement>(null);

  const statusMeta = STATUS_META[session.phase];
  const hasFilters = search.trim().length > 0 || filter !== "all";

  const { projectGroups, recentConversations, flatList } = useMemo(() => {
    const query = search.trim().toLowerCase();

    const matchesFilter = (c: ConversationProjection): boolean => {
      if (filter === "unread" && c.unreadCount <= 0) {
        return false;
      }
      if (filter === "group" && c.kind !== "group") {
        return false;
      }
      if (query) {
        const hay = `${c.title}\n${c.lastMessagePreview}`.toLowerCase();
        if (!hay.includes(query)) {
          return false;
        }
      }
      return true;
    };

    const showProjectSection =
      session.workspaceTrusted && Boolean(session.activeProjectLabel);

    const boundSet = new Set(session.boundGroupIds);
    const proj: ConversationProjection[] = [];
    const recent: ConversationProjection[] = [];
    const seen = new Set<string>();

    for (const item of conversations) {
      if (!matchesFilter(item)) {
        continue;
      }
      if (seen.has(item.conversationId)) {
        continue;
      }
      seen.add(item.conversationId);

      const isBoundProject =
        showProjectSection &&
        (item.isProjectGroup ||
          item.isDefaultProjectGroup ||
          boundSet.has(item.targetId) ||
          boundSet.has(item.conversationId));

      if (isBoundProject) {
        proj.push(item);
      } else {
        recent.push(item);
      }
    }

    // Default project group first.
    proj.sort((a, b) => {
      if (a.isDefaultProjectGroup !== b.isDefaultProjectGroup) {
        return a.isDefaultProjectGroup ? -1 : 1;
      }
      return b.lastMessageTime - a.lastMessageTime;
    });

    return {
      projectGroups: proj,
      recentConversations: recent,
      flatList: [...proj, ...recent],
    };
  }, [conversations, filter, search, session.activeProjectLabel, session.boundGroupIds, session.workspaceTrusted]);

  const handleClearFilters = () => {
    setSearch("");
    setFilter("all");
    setFocusedIndex(-1);
    searchInputRef.current?.focus();
  };

  const handleKeyDown = (e: React.KeyboardEvent<HTMLDivElement>) => {
    if (e.key === "Escape") {
      if (search.length > 0) {
        e.preventDefault();
        setSearch("");
        setFocusedIndex(-1);
      } else if (document.activeElement === searchInputRef.current) {
        searchInputRef.current?.blur();
      }
      return;
    }

    if (flatList.length === 0) {
      return;
    }

    if (e.key === "ArrowDown") {
      e.preventDefault();
      setFocusedIndex((prev) => (prev + 1) % flatList.length);
    } else if (e.key === "ArrowUp") {
      e.preventDefault();
      setFocusedIndex((prev) => (prev <= 0 ? flatList.length - 1 : prev - 1));
    } else if (
      e.key === "Enter" &&
      focusedIndex >= 0 &&
      focusedIndex < flatList.length
    ) {
      e.preventDefault();
      onOpen(flatList[focusedIndex].conversationId);
    }
  };

  const renderItem = (item: ConversationProjection, index: number) => {
    const isActive = item.conversationId === activeConversationId;
    const isFocused = index === focusedIndex;
    const classes = [
      "conv-item",
      isActive ? "conv-item-active" : "",
      isFocused ? "conv-item-focused" : "",
    ]
      .filter(Boolean)
      .join(" ");

    return (
      <button
        type="button"
        key={item.conversationId}
        className={classes}
        onClick={() => {
          setFocusedIndex(index);
          onOpen(item.conversationId);
        }}
        role="option"
        aria-selected={isActive || isFocused}
      >
        <div
          className="conv-avatar"
          style={{ backgroundColor: avatarColor(item.conversationId) }}
          aria-hidden="true"
        >
          {getInitials(item.title)}
        </div>
        <div className="conv-body">
          <div className="conv-row-top">
            <span className="conv-title" title={item.title}>
              {item.title}
            </span>
            <span className="conv-time">
              {formatConversationTime(item.lastMessageTime)}
            </span>
          </div>
          <div className="conv-row-bottom">
            <span className="conv-preview" title={item.lastMessagePreview}>
              {item.lastMessagePreview || (item.kind === "group" ? "群聊" : "单聊")}
            </span>
            <span className="conv-tags">
              {item.isDefaultProjectGroup && (
                <span className="badge badge-default-group">默认</span>
              )}
              {item.unreadCount > 0 && (
                <span
                  className="badge badge-unread"
                  aria-label={`未读 ${item.unreadCount} 条`}
                >
                  {item.unreadCount > 99 ? "99+" : item.unreadCount}
                </span>
              )}
            </span>
          </div>
        </div>
      </button>
    );
  };

  const isAuthBlocked =
    session.phase === "signed_out" || session.phase === "auth_error";

  return (
    <div
      className={compact ? "conv-view conv-view-compact" : "conv-view"}
      onKeyDown={handleKeyDown}
    >
      <header className="conv-header">
        <div className="brand-group">
          <span className="brand-mark" aria-hidden="true" />
          <span className="brand-name">CheeseIM</span>
          <span className={`status-pill status-${statusMeta.tone}`}>
            <span className="status-dot" aria-hidden="true" />
            <span>{statusMeta.label}</span>
          </span>
        </div>
        <div className="header-actions">
          {isAuthBlocked ? (
            <button
              type="button"
              className="btn-primary btn-xs"
              onClick={() => onUiAction("signIn")}
            >
              登录
            </button>
          ) : (
            <button
              type="button"
              className="btn-ghost btn-xs"
              onClick={() => onUiAction("refreshConversations")}
              title="刷新会话"
            >
              刷新
            </button>
          )}
          <button
            type="button"
            className="btn-ghost btn-xs"
            onClick={() => onUiAction("openSettings")}
            title="打开设置"
          >
            设置
          </button>
        </div>
      </header>

      <div className="conv-toolbar">
        <input
          ref={searchInputRef}
          type="search"
          className="conv-search"
          placeholder="搜索会话标题或消息…"
          value={search}
          onChange={(e) => {
            setSearch(e.target.value);
            setFocusedIndex(-1);
          }}
          aria-label="搜索会话"
        />
        <div className="filter-tabs" role="tablist" aria-label="会话筛选">
          {(
            [
              ["all", "全部"],
              ["unread", "未读"],
              ["group", "群聊"],
            ] as const
          ).map(([key, label]) => (
            <button
              type="button"
              key={key}
              role="tab"
              aria-selected={filter === key}
              className={filter === key ? "filter-tab filter-tab-active" : "filter-tab"}
              onClick={() => {
                setFilter(key);
                setFocusedIndex(-1);
              }}
            >
              {label}
            </button>
          ))}
        </div>
      </div>

      <div className="conv-list-scroll" role="listbox" aria-label="会话列表">
        {session.phase === "signed_out" && (
          <div className="state-banner">
            <p className="state-title">尚未登录 CheeseIM</p>
            <p className="state-desc">
              {session.endpointsConfigured
                ? "支持手机号（测试模式，默认密码后 6 位）或 IM Token 登录，查看会话、接收实时消息并分享代码片段。"
                : "请先在设置中配置 CheeseIM API 与 WebSocket 地址。"}
            </p>
            <div className="state-actions">
              {session.endpointsConfigured ? (
                <button
                  type="button"
                  className="btn-primary btn-sm"
                  onClick={() => onUiAction("signIn")}
                >
                  立即登录
                </button>
              ) : (
                <button
                  type="button"
                  className="btn-primary btn-sm"
                  onClick={() => onUiAction("openSettings")}
                >
                  打开设置
                </button>
              )}
            </div>
          </div>
        )}

        {session.phase === "auth_error" && (
          <div className="state-banner state-banner-error" role="alert">
            <p className="state-title">鉴权失败</p>
            <p className="state-desc">
              {session.errorMessage || "登录状态已失效，请重新登录。"}
            </p>
            <div className="state-actions">
              <button
                type="button"
                className="btn-primary btn-sm"
                onClick={() => onUiAction("signIn")}
              >
                重新登录
              </button>
              <button
                type="button"
                className="btn-secondary btn-sm"
                onClick={() => onUiAction("openSettings")}
              >
                检查设置
              </button>
            </div>
          </div>
        )}

        {session.phase === "disconnected" && (
          <div className="state-banner state-banner-warn">
            <p className="state-title">当前处于离线状态</p>
            <p className="state-desc">
              {session.errorMessage || "网络连接已断开，恢复后将自动同步最新消息。"}
            </p>
            {session.canRetry && (
              <div className="state-actions">
                <button
                  type="button"
                  className="btn-secondary btn-sm"
                  onClick={() => onUiAction("refreshConversations")}
                >
                  重试连接
                </button>
              </div>
            )}
          </div>
        )}

        {error && !isAuthBlocked && (
          <div className="state-banner state-banner-error" role="alert">
            <p className="state-desc">{error}</p>
            <div className="state-actions">
              <button
                type="button"
                className="btn-secondary btn-xs"
                onClick={() => onUiAction("refreshConversations")}
              >
                重试
              </button>
            </div>
          </div>
        )}

        {loading && conversations.length === 0 && !isAuthBlocked && (
          <div className="state-banner">
            <p className="state-desc">正在同步会话列表…</p>
          </div>
        )}

        {session.workspaceTrusted && session.activeProjectLabel && !isAuthBlocked && (
          <section className="conv-section" aria-label="当前项目群">
            <div className="conv-section-header">
              <span className="conv-section-title" title={session.activeProjectLabel}>
                当前项目 · {session.activeProjectLabel}
              </span>
              <button
                type="button"
                className="btn-ghost btn-xs"
                onClick={() => onUiAction("manageProjectGroups")}
              >
                关联项目群
              </button>
            </div>
            {projectGroups.length > 0 ? (
              projectGroups.map((item, idx) => renderItem(item, idx))
            ) : (
              <div className="conv-section-empty">
                尚未关联项目群，点击右上角「关联项目群」快速绑定。
              </div>
            )}
          </section>
        )}

        {!isAuthBlocked && (
          <section className="conv-section" aria-label="最近会话">
            <div className="conv-section-header">
              <span className="conv-section-title">最近会话</span>
            </div>
            {recentConversations.map((item, idx) =>
              renderItem(item, projectGroups.length + idx),
            )}
          </section>
        )}

        {!loading && !isAuthBlocked && flatList.length === 0 && (
          <div className="state-banner">
            <p className="state-desc">
              {hasFilters ? "没有符合筛选条件的会话。" : "暂无会话。"}
            </p>
            {hasFilters && (
              <div className="state-actions">
                <button
                  type="button"
                  className="btn-secondary btn-xs"
                  onClick={handleClearFilters}
                >
                  清除筛选
                </button>
              </div>
            )}
          </div>
        )}
      </div>
    </div>
  );
};
