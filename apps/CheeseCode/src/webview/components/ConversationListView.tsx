import React, { useEffect, useMemo, useRef, useState } from "react";
import {
  formatStructuredMessagePreview,
  UnreadBadge,
} from "@cheeseim/ui/primitives";
import type {
  ConnectionPhase,
  ConversationProjection,
  FriendRequestActionKind,
  RosterPayload,
  SessionStatusPayload,
  UiActionKind,
} from "../../shared/events";
import { getAvatarTone, getInitials } from "../avatar";
import {
  IconBellOff,
  IconPin,
  IconPlus,
  IconRefreshCw,
  IconSearch,
  IconSettings,
  IconUserPlus,
  IconUsers,
} from "./Icons";

export interface ConversationListViewProps {
  session: SessionStatusPayload;
  conversations: ConversationProjection[];
  roster: RosterPayload;
  loading: boolean;
  error?: string;
  activeConversationId?: string;
  compact?: boolean;
  onOpen: (conversationId: string) => void;
  onOpenDirect: (targetUserId: string, title?: string) => void;
  onOpenGroup: (groupId: string, groupName?: string) => void;
  onFriendRequestAction: (
    action: FriendRequestActionKind,
    friendUserId: string,
  ) => void;
  onUiAction: (action: UiActionKind) => void;
}

type FilterTab = "all" | "unread" | "group" | "agent" | "contacts";

const STATUS_META: Record<ConnectionPhase, { label: string; tone: string }> = {
  connected: { label: "已连接", tone: "ok" },
  connecting: { label: "连接中", tone: "pending" },
  authenticating: { label: "正在认证", tone: "pending" },
  reconnecting: { label: "重连中", tone: "warn" },
  disconnected: { label: "离线", tone: "offline" },
  signed_out: { label: "未登录", tone: "offline" },
  auth_error: { label: "鉴权失败", tone: "error" },
};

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
  roster,
  loading,
  error,
  activeConversationId,
  compact = false,
  onOpen,
  onOpenDirect,
  onOpenGroup,
  onFriendRequestAction,
  onUiAction,
}) => {
  const [search, setSearch] = useState("");
  const [filter, setFilter] = useState<FilterTab>("all");
  const [focusedIndex, setFocusedIndex] = useState<number>(-1);
  const [plusMenuOpen, setPlusMenuOpen] = useState(false);
  const searchInputRef = useRef<HTMLInputElement>(null);
  const plusMenuRef = useRef<HTMLDivElement>(null);

  useEffect(() => {
    if (!plusMenuOpen) return;
    const handleOutside = (e: MouseEvent) => {
      if (plusMenuRef.current && !plusMenuRef.current.contains(e.target as Node)) {
        setPlusMenuOpen(false);
      }
    };
    window.addEventListener("mousedown", handleOutside);
    return () => window.removeEventListener("mousedown", handleOutside);
  }, [plusMenuOpen]);

  const statusMeta = STATUS_META[session.phase];
  const hasFilters = search.trim().length > 0 || (filter !== "all" && filter !== "contacts");

  const pendingIncomingRequests = useMemo(
    () => roster.incomingRequests.filter((r) => r.status === 0),
    [roster.incomingRequests],
  );
  const pendingOutgoingRequests = useMemo(
    () => roster.outgoingRequests.filter((r) => r.status === 0),
    [roster.outgoingRequests],
  );

  const filteredContacts = useMemo(() => {
    const query = search.trim().toLowerCase();
    const matchText = (text: string) => !query || text.toLowerCase().includes(query);
    return {
      incoming: pendingIncomingRequests.filter((r) =>
        matchText(`${r.fromUserId}\n${r.requestMessage}`),
      ),
      outgoing: pendingOutgoingRequests.filter((r) =>
        matchText(`${r.toUserId}\n${r.requestMessage}`),
      ),
      friends: roster.friends.filter((f) =>
        matchText(`${f.displayName}\n${f.userId}`),
      ),
      groups: roster.groups.filter((g) =>
        matchText(`${g.groupName}\n${g.groupId}`),
      ),
    };
  }, [pendingIncomingRequests, pendingOutgoingRequests, roster.friends, roster.groups, search]);

  const { projectGroups, recentConversations, flatList } = useMemo(() => {
    const query = search.trim().toLowerCase();

    const matchesFilter = (c: ConversationProjection): boolean => {
      if (filter === "unread" && c.unreadCount <= 0) {
        return false;
      }
      if (filter === "group" && c.kind !== "group") {
        return false;
      }
      if (filter === "agent") {
        const isAgentConv =
          c.title.includes("[CheeseIM Agent Thread]") ||
          c.lastMessagePreview.includes("[CheeseIM Agent Thread]") ||
          /\bagent\b/i.test(c.title);
        if (!isAgentConv) return false;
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

    const tone = getAvatarTone(item.targetId || item.conversationId);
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
          style={{ backgroundColor: tone.bg, color: tone.fg }}
          aria-hidden="true"
        >
          {item.kind === "group" ? (
            <IconUsers size={16} />
          ) : (
            getInitials(item.title)
          )}
        </div>
        <div className="conv-body">
          <div className="conv-row-top">
            <span className="conv-title-wrap">
              <span className="conv-title" title={item.title}>
                {item.title}
              </span>
              {item.pinned && (
                <span className="conv-indicator-pin" title="已置顶">
                  <IconPin size={11} />
                </span>
              )}
              {(item.receiveOpt === 1 || item.receiveOpt === 2) && (
                <span className="conv-indicator-mute" title={item.receiveOpt === 1 ? "已屏蔽" : "免打扰"}>
                  <IconBellOff size={11} />
                </span>
              )}
            </span>
            <span className="conv-time">
              {formatConversationTime(item.lastMessageTime)}
            </span>
          </div>
          <div className="conv-row-bottom">
            {(() => {
              const friendlyPreview = formatStructuredMessagePreview(
                item.lastMessagePreview,
              );
              return (
                <span className="conv-preview" title={friendlyPreview}>
                  {friendlyPreview || (item.kind === "group" ? "群聊" : "单聊")}
                </span>
              );
            })()}
            <span className="conv-tags">
              {item.isDefaultProjectGroup && (
                <span className="badge badge-default-group">默认</span>
              )}
              {item.unreadCount > 0 && (
                <UnreadBadge
                  count={item.unreadCount}
                  size="md"
                  muted={item.receiveOpt === 1 || item.receiveOpt === 2}
                />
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
        <div className="conv-user-chip" title={session.userId || statusMeta.label}>
          {session.avatarDataUrl ? (
            <img className="conv-user-avatar" src={session.avatarDataUrl} alt="" />
          ) : session.userId ? (
            (() => {
              const userTone = getAvatarTone(`u:${session.userId}`);
              return (
                <span
                  className="conv-user-avatar"
                  style={{ backgroundColor: userTone.bg, color: userTone.fg }}
                  aria-hidden="true"
                >
                  {getInitials(session.displayName || session.userId)}
                </span>
              );
            })()
          ) : (
            <span className="brand-mark" aria-hidden="true" />
          )}
          <span className="conv-user-name">
            {session.displayName || session.userId || "CheeseIM"}
          </span>
          <span
            className={`conv-status-dot status-${statusMeta.tone}`}
            title={statusMeta.label}
            aria-label={statusMeta.label}
          />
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
              className="btn-icon"
              onClick={() => onUiAction("refreshConversations")}
              title="刷新会话"
              aria-label="刷新会话"
            >
              <IconRefreshCw size={14} />
            </button>
          )}
          <button
            type="button"
            className="btn-icon"
            onClick={() => onUiAction("openSettingsPanel")}
            title="个人设置"
            aria-label="个人设置"
          >
            <IconSettings size={15} />
          </button>
        </div>
      </header>

      <div className="conv-toolbar">
        <div className="conv-search-row">
          <div className="conv-search-wrap">
            <IconSearch size={13} className="conv-search-icon" />
            <input
              ref={searchInputRef}
              type="search"
              className="conv-search"
              placeholder={
                filter === "contacts"
                  ? "搜索好友、群聊或申请…"
                  : "搜索会话标题或消息…"
              }
              value={search}
              onChange={(e) => {
                setSearch(e.target.value);
                setFocusedIndex(-1);
              }}
              aria-label={filter === "contacts" ? "搜索通讯录" : "搜索会话"}
            />
          </div>
          {!isAuthBlocked && (
            <div className="conv-plus-wrap" ref={plusMenuRef}>
              <button
                type="button"
                className="conv-plus-btn"
                disabled={session.phase !== "connected"}
                onClick={() => setPlusMenuOpen((v) => !v)}
                aria-label="新建或添加"
                aria-expanded={plusMenuOpen}
                title="添加好友或创建群聊"
              >
                <IconPlus size={15} />
              </button>
              {plusMenuOpen && (
                <div className="conv-plus-menu" role="menu">
                  <button
                    type="button"
                    role="menuitem"
                    className="conv-plus-menu-item"
                    onClick={() => {
                      setPlusMenuOpen(false);
                      onUiAction("addFriend");
                    }}
                  >
                    <IconUserPlus size={13} />
                    <span>添加好友</span>
                  </button>
                  <button
                    type="button"
                    role="menuitem"
                    className="conv-plus-menu-item"
                    onClick={() => {
                      setPlusMenuOpen(false);
                      onUiAction("createGroup");
                    }}
                  >
                    <IconUsers size={13} />
                    <span>创建群聊</span>
                  </button>
                  <button
                    type="button"
                    role="menuitem"
                    className="conv-plus-menu-item"
                    onClick={() => {
                      setPlusMenuOpen(false);
                      onUiAction("createAgentThread");
                    }}
                  >
                    <IconPlus size={13} />
                    <span>新建 Thread</span>
                  </button>
                </div>
              )}
            </div>
          )}
        </div>
        <div className="conv-segmented" role="tablist" aria-label="会话筛选">
          {(
            [
              ["all", "全部"],
              ["unread", "未读"],
              ["group", "群聊"],
              ["agent", "Agent"],
              ["contacts", "通讯录"],
            ] as const
          ).map(([key, label]) => (
            <button
              type="button"
              key={key}
              role="tab"
              aria-selected={filter === key}
              className={
                filter === key
                  ? "conv-seg-tab conv-seg-tab-active"
                  : "conv-seg-tab"
              }
              onClick={() => {
                setFilter(key);
                setFocusedIndex(-1);
                if (key === "contacts" && session.phase === "connected") {
                  onUiAction("refreshRoster");
                }
              }}
            >
              <span>{label}</span>
              {key === "contacts" && pendingIncomingRequests.length > 0 && (
                <UnreadBadge
                  count={pendingIncomingRequests.length}
                  size="sm"
                  ariaLabel={`${pendingIncomingRequests.length} 条待处理好友申请`}
                />
              )}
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
                  onClick={() => onUiAction("openVscodeSettings")}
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
                onClick={() => onUiAction("openVscodeSettings")}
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

        {!isAuthBlocked && filter === "contacts" ? (
          <div className="contacts-panel" aria-label="通讯录">
            {(filteredContacts.incoming.length > 0 ||
              filteredContacts.outgoing.length > 0) && (
              <section className="conv-section" aria-label="好友申请">
                <div className="conv-section-header">
                  <span className="conv-section-title">
                    好友申请 ({filteredContacts.incoming.length + filteredContacts.outgoing.length})
                  </span>
                </div>
                {filteredContacts.incoming.map((req) => (
                  <div
                    key={`in-${req.fromUserId}`}
                    className="contact-request-card"
                  >
                    <div className="contact-request-main">
                      <span className="conv-title" title={req.fromUserId}>
                        {req.fromUserId}
                      </span>
                      <span className="badge badge-pending">收到申请</span>
                    </div>
                    {req.requestMessage && (
                      <div className="contact-request-msg" title={req.requestMessage}>
                        {req.requestMessage}
                      </div>
                    )}
                    <div className="contact-request-actions">
                      <button
                        type="button"
                        className="btn-primary btn-xs"
                        disabled={session.phase !== "connected"}
                        onClick={() =>
                          onFriendRequestAction("accept", req.fromUserId)
                        }
                      >
                        同意
                      </button>
                      <button
                        type="button"
                        className="btn-secondary btn-xs"
                        disabled={session.phase !== "connected"}
                        onClick={() =>
                          onFriendRequestAction("reject", req.fromUserId)
                        }
                      >
                        拒绝
                      </button>
                    </div>
                  </div>
                ))}
                {filteredContacts.outgoing.map((req) => (
                  <div
                    key={`out-${req.toUserId}`}
                    className="contact-request-card"
                  >
                    <div className="contact-request-main">
                      <span className="conv-title" title={req.toUserId}>
                        {req.toUserId}
                      </span>
                      <span className="badge">待对方确认</span>
                    </div>
                    {req.requestMessage && (
                      <div className="contact-request-msg" title={req.requestMessage}>
                        {req.requestMessage}
                      </div>
                    )}
                    <div className="contact-request-actions">
                      <button
                        type="button"
                        className="btn-secondary btn-xs"
                        disabled={session.phase !== "connected"}
                        onClick={() =>
                          onFriendRequestAction("cancel", req.toUserId)
                        }
                      >
                        撤回
                      </button>
                    </div>
                  </div>
                ))}
              </section>
            )}

            <section className="conv-section" aria-label="好友列表">
              <div className="conv-section-header">
                <span className="conv-section-title">
                  好友 ({filteredContacts.friends.length})
                </span>
                <button
                  type="button"
                  className="btn-ghost btn-xs"
                  disabled={session.phase !== "connected"}
                  onClick={() => onUiAction("addFriend")}
                >
                  添加
                </button>
              </div>
              {filteredContacts.friends.length > 0 ? (
                filteredContacts.friends.map((friend) => {
                  const tone = getAvatarTone(friend.userId);
                  return (
                  <button
                    type="button"
                    key={friend.userId}
                    className="conv-item"
                    onClick={() => onOpenDirect(friend.userId, friend.displayName)}
                  >
                    <div
                      className="conv-avatar"
                      style={{ backgroundColor: tone.bg, color: tone.fg }}
                      aria-hidden="true"
                    >
                      {getInitials(friend.displayName || friend.userId)}
                    </div>
                    <div className="conv-body">
                      <div className="conv-row-top">
                        <span className="conv-title" title={friend.displayName}>
                          {friend.displayName || friend.userId}
                        </span>
                      </div>
                      <div className="conv-row-bottom">
                        <span className="conv-preview" title={friend.userId}>
                          {friend.userId}
                        </span>
                        <span className="conv-tags">
                          <span className="badge">发消息</span>
                        </span>
                      </div>
                    </div>
                  </button>
                  );
                })
              ) : (
                <div className="conv-section-empty">
                  {search.trim()
                    ? "没有匹配的好友。"
                    : "暂无好友，点击右上角「添加」发送好友申请。"}
                </div>
              )}
            </section>

            <section className="conv-section" aria-label="我的群聊">
              <div className="conv-section-header">
                <span className="conv-section-title">
                  我的群聊 ({filteredContacts.groups.length})
                </span>
                <button
                  type="button"
                  className="btn-ghost btn-xs"
                  disabled={session.phase !== "connected"}
                  onClick={() => onUiAction("createGroup")}
                >
                  新建
                </button>
              </div>
              {filteredContacts.groups.length > 0 ? (
                filteredContacts.groups.map((group) => {
                  const tone = getAvatarTone(group.groupId);
                  return (
                  <button
                    type="button"
                    key={group.groupId}
                    className="conv-item"
                    onClick={() => onOpenGroup(group.groupId, group.groupName)}
                  >
                    <div
                      className="conv-avatar"
                      style={{ backgroundColor: tone.bg, color: tone.fg }}
                      aria-hidden="true"
                    >
                      <IconUsers size={16} />
                    </div>
                    <div className="conv-body">
                      <div className="conv-row-top">
                        <span className="conv-title" title={group.groupName}>
                          {group.groupName || group.groupId}
                        </span>
                      </div>
                      <div className="conv-row-bottom">
                        <span className="conv-preview" title={group.groupId}>
                          群 ID · {group.groupId}
                        </span>
                        <span className="conv-tags">
                          <span className="badge">进群聊</span>
                        </span>
                      </div>
                    </div>
                  </button>
                  );
                })
              ) : (
                <div className="conv-section-empty">
                  {search.trim()
                    ? "没有匹配的群聊。"
                    : "暂未加入任何群聊，点击右上角「新建」发起群聊。"}
                </div>
              )}
            </section>
          </div>
        ) : (
          <>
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
                  {hasFilters
                    ? "没有符合筛选条件的会话。"
                    : "暂无会话，你可以先添加好友或创建群聊。"}
                </p>
                <div className="state-actions">
                  {hasFilters ? (
                    <button
                      type="button"
                      className="btn-secondary btn-xs"
                      onClick={handleClearFilters}
                    >
                      清除筛选
                    </button>
                  ) : (
                    <>
                      <button
                        type="button"
                        className="btn-primary btn-xs"
                        disabled={session.phase !== "connected"}
                        onClick={() => onUiAction("addFriend")}
                      >
                        + 添加好友
                      </button>
                      <button
                        type="button"
                        className="btn-secondary btn-xs"
                        disabled={session.phase !== "connected"}
                        onClick={() => onUiAction("createGroup")}
                      >
                        + 创建群聊
                      </button>
                    </>
                  )}
                </div>
              </div>
            )}
          </>
        )}
      </div>
    </div>
  );
};
