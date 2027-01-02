import React, { useMemo, useState } from "react";
import {
  BotBrandAvatar,
  isAgentBot,
  isBotUserId,
  isOwnedBotUserId,
  resolveBotIconPreset,
} from "@cheeseim/ui/primitives";
import type {
  ConversationActionKind,
  ConversationDetailPayload,
  GroupMemberActionKind,
  MessageProjection,
  SessionStatusPayload,
} from "../../shared/events";
import { parseShareMessage } from "../../shared/shareFormat";
import { getAvatarTone, getInitials } from "../avatar";
import {
  IconActivity,
  IconBell,
  IconBellOff,
  IconCheck,
  IconChevronLeft,
  IconCopy,
  IconEdit3,
  IconFileText,
  IconFolderGit2,
  IconPin,
  IconPlus,
  IconRefreshCw,
  IconSearch,
  IconShield,
  IconShieldBan,
  IconSparkles,
  IconTrash2,
  IconUserMinus,
  IconUsers,
  IconVolume2,
  IconVolumeX,
  IconX,
} from "./Icons";

export interface ConversationSettingsPanelProps {
  detail: ConversationDetailPayload | null;
  messages: MessageProjection[];
  session: SessionStatusPayload;
  overlay: boolean;
  onClose: () => void;
  onRefresh: () => void;
  onUpdatePref: (patch: { pinned?: boolean; recvMsgOpt?: 0 | 1 | 2 }) => void;
  onConversationAction: (action: ConversationActionKind) => void;
  onGroupMemberAction: (action: GroupMemberActionKind, userId: string) => void;
  onCopyText?: (text: string) => void;
  onManageTrustedBot?: (action: "add" | "remove", botUserId: string) => void;
}

type InspectorTab = "overview" | "settings";

function roleLabel(roleLevel: number): string {
  if (roleLevel === 2) return "群主";
  if (roleLevel === 3) return "管理员";
  return "";
}

function roleRank(roleLevel: number): number {
  if (roleLevel === 2) return 3;
  if (roleLevel === 3) return 2;
  return 1;
}

export const ConversationSettingsPanel: React.FC<
  ConversationSettingsPanelProps
> = ({
  detail,
  messages,
  session,
  overlay,
  onClose,
  onRefresh,
  onUpdatePref,
  onConversationAction,
  onGroupMemberAction,
  onCopyText,
  onManageTrustedBot,
}) => {
  const [tab, setTab] = useState<InspectorTab>("overview");
  const [memberSearch, setMemberSearch] = useState("");
  const [botInput, setBotInput] = useState("");
  const [copiedKey, setCopiedKey] = useState<string | null>(null);
  const [confirmDanger, setConfirmDanger] = useState<
    "deleteConversation" | "leaveGroup" | "dismissGroup" | null
  >(null);

  const copySnippet = (key: string, value: string) => {
    onCopyText?.(value);
    setCopiedKey(key);
    window.setTimeout(() => {
      setCopiedKey((prev) => (prev === key ? null : prev));
    }, 1200);
  };

  const isGroup = detail?.kind === "group";
  const myRoleLevel = detail?.groupDetail?.myRoleLevel ?? 1;
  const isOwner = myRoleLevel === 2;
  const isAdmin = myRoleLevel === 3;
  const canManageGroup = isOwner || isAdmin;
  const canEditProjectBind = Boolean(isGroup && session.workspaceTrusted);

  const resourceCounts = useMemo(() => {
    let files = 0;
    let media = 0;
    let codeShares = 0;
    for (const msg of messages) {
      if (msg.revoked) continue;
      if (msg.attachment) {
        if (
          msg.attachment.kind === "image" ||
          msg.attachment.kind === "video" ||
          msg.attachment.kind === "voice"
        ) {
          media += 1;
        } else {
          files += 1;
        }
      } else if (parseShareMessage(msg.text) !== null) {
        codeShares += 1;
      }
    }
    return { files, media, codeShares };
  }, [messages]);

  const trustedBotSet = useMemo(
    () => new Set(session.trustedBotUserIds ?? []),
    [session.trustedBotUserIds],
  );

  const isBotAccount = (userId: string) =>
    isBotUserId(userId, session.trustedBotUserIds);

  const { agentMembers, ciBotMembers, botMembers, humanMembers } = useMemo(() => {
    const members = detail?.members ?? [];
    const sorted = [...members].sort((a, b) => {
      const rankDiff = roleRank(b.roleLevel) - roleRank(a.roleLevel);
      if (rankDiff !== 0) return rankDiff;
      return a.displayName.localeCompare(b.displayName);
    });
    const bots = sorted.filter((m) => isBotAccount(m.userId));
    const agents = bots.filter((m) =>
      isAgentBot({ userId: m.userId, displayName: m.displayName }),
    );
    const ciBots = bots.filter(
      (m) => !isAgentBot({ userId: m.userId, displayName: m.displayName }),
    );
    const humans = sorted.filter((m) => !isBotAccount(m.userId));
    return {
      agentMembers: agents,
      ciBotMembers: ciBots,
      botMembers: bots,
      humanMembers: humans,
    };
  }, [detail?.members, trustedBotSet]);

  const filteredMembers = useMemo(() => {
    const q = memberSearch.trim().toLowerCase();
    if (!q) return humanMembers;
    return humanMembers.filter(
      (m) =>
        m.displayName.toLowerCase().includes(q) ||
        m.userId.toLowerCase().includes(q),
    );
  }, [humanMembers, memberSearch]);

  const handleDangerClick = (
    action: "deleteConversation" | "leaveGroup" | "dismissGroup",
  ) => {
    if (confirmDanger === action) {
      setConfirmDanger(null);
      onConversationAction(action);
      return;
    }
    setConfirmDanger(action);
  };

  return (
    <aside
      className={
        overlay ? "inspector-panel inspector-overlay" : "inspector-panel"
      }
      aria-label="会话详情与设置"
    >
      <div className="inspector-header">
        <div className="inspector-header-left">
          {overlay && (
            <button
              type="button"
              className="btn-icon btn-xs"
              onClick={onClose}
              aria-label="返回聊天"
            >
              <IconChevronLeft size={15} />
            </button>
          )}
          <span className="inspector-header-title">
            {isGroup ? "群聊详情" : "会话详情"}
          </span>
        </div>
        <div className="inspector-header-actions">
          <button
            type="button"
            className="btn-icon btn-xs"
            onClick={onRefresh}
            title="刷新详情"
            aria-label="刷新详情"
          >
            <IconRefreshCw size={13} />
          </button>
          {!overlay && (
            <button
              type="button"
              className="btn-icon btn-xs"
              onClick={onClose}
              title="关闭面板"
              aria-label="关闭面板"
            >
              <IconX size={14} />
            </button>
          )}
        </div>
      </div>

      <div className="inspector-segmented" role="tablist" aria-label="详情选项卡">
        <button
          type="button"
          role="tab"
          aria-selected={tab === "overview"}
          className={
            tab === "overview"
              ? "segmented-tab segmented-tab-active"
              : "segmented-tab"
          }
          onClick={() => {
            setTab("overview");
            setConfirmDanger(null);
          }}
        >
          概览
        </button>
        <button
          type="button"
          role="tab"
          aria-selected={tab === "settings"}
          className={
            tab === "settings"
              ? "segmented-tab segmented-tab-active"
              : "segmented-tab"
          }
          onClick={() => setTab("settings")}
        >
          设置
        </button>
      </div>

      <div className="inspector-scroll">
        {!detail ? (
          <div className="inspector-empty">正在加载会话信息…</div>
        ) : tab === "overview" ? (
          <div className="inspector-body">
            <div className="inspector-profile-card">
              {(() => {
                const pTone = getAvatarTone(
                  detail.targetId || detail.conversationId,
                );
                return (
                  <div
                    className="inspector-avatar"
                    style={{ backgroundColor: pTone.bg, color: pTone.fg }}
                    aria-hidden="true"
                  >
                    {isGroup ? (
                      <IconUsers size={18} />
                    ) : (
                      getInitials(detail.title)
                    )}
                  </div>
                );
              })()}
              <div className="inspector-profile-meta">
                <div className="inspector-profile-title" title={detail.title}>
                  {detail.title}
                </div>
                <div className="inspector-profile-sub">
                  <span>{isGroup ? "群聊" : "单聊"}</span>
                  {detail.targetId && <span>· {detail.targetId}</span>}
                </div>
                {isGroup && detail.groupDetail && (
                  <div className="inspector-profile-sub">
                    {detail.groupDetail.memberCount} 名成员
                    {detail.dismissed && (
                      <span className="inspector-tag-danger"> · 已解散</span>
                    )}
                  </div>
                )}
              </div>
            </div>

            {detail.error && (
              <div className="inspector-error-note">{detail.error}</div>
            )}

            {isGroup && (
              <section className="inspector-section">
                <div className="inspector-section-head">
                  <span className="inspector-section-title">群公告</span>
                  {canManageGroup && !detail.dismissed && (
                    <button
                      type="button"
                      className="btn-icon btn-xs"
                      onClick={() => onConversationAction("editGroupNotice")}
                      title="编辑群公告"
                      aria-label="编辑群公告"
                    >
                      <IconEdit3 size={12} />
                    </button>
                  )}
                </div>
                <div className="inspector-notice-box">
                  {detail.groupDetail?.notification?.trim() || "暂无群公告"}
                </div>
              </section>
            )}

            <section className="inspector-section">
              <div className="inspector-section-head">
                <span className="inspector-section-title">会话资源</span>
              </div>
              <div className="inspector-stats-grid">
                <div className="inspector-stat-card">
                  <span className="inspector-stat-value">
                    {resourceCounts.files}
                  </span>
                  <span className="inspector-stat-label">文件</span>
                </div>
                <div className="inspector-stat-card">
                  <span className="inspector-stat-value">
                    {resourceCounts.media}
                  </span>
                  <span className="inspector-stat-label">媒体</span>
                </div>
                <div className="inspector-stat-card">
                  <span className="inspector-stat-value">
                    {resourceCounts.codeShares}
                  </span>
                  <span className="inspector-stat-label">代码/提交</span>
                </div>
              </div>
            </section>

            {isGroup && (
              <section className="inspector-section">
                <div className="inspector-section-head">
                  <span className="inspector-section-title">
                    <IconSparkles size={12} /> 群 Agent ({agentMembers.length})
                  </span>
                  {!detail.dismissed && session.workspaceTrusted && (
                    <button
                      type="button"
                      className="btn-icon btn-xs"
                      onClick={() => onConversationAction("attachLocalAgent")}
                      title="接入本机 Agent（Claude / Codex / OpenCode / API）"
                      aria-label="接入本机 Agent"
                    >
                      <IconPlus size={13} />
                    </button>
                  )}
                </div>
                {agentMembers.length === 0 ? (
                  <div className="inspector-bot-empty">
                    暂未接入 AI Agent，点击右上角 <strong>+</strong> 自动探测并接入本机 Agent。
                  </div>
                ) : (
                  <div className="inspector-member-list">
                    {agentMembers.map((agent) => {
                      const trusted = trustedBotSet.has(agent.userId);
                      const botPreset = resolveBotIconPreset({
                        userId: agent.userId,
                        displayName: agent.displayName,
                      });
                      const canKickBot =
                        !detail.dismissed &&
                        canManageGroup &&
                        roleRank(myRoleLevel) > roleRank(agent.roleLevel);
                      const isOwnedAgent = isOwnedBotUserId(
                        agent.userId,
                        session.userId,
                      );
                      const canRenameBot =
                        !detail.dismissed && (canKickBot || isOwnedAgent);
                      const canDeleteBot = !detail.dismissed && isOwnedAgent;
                      return (
                        <div key={agent.userId} className="inspector-bot-card-row">
                          {agent.avatarDataUrl ? (
                            <img
                              className="inspector-member-avatar-img"
                              src={agent.avatarDataUrl}
                              alt=""
                            />
                          ) : (
                            <BotBrandAvatar
                              preset={botPreset}
                              size={28}
                              radius={8}
                            />
                          )}
                          <div className="inspector-bot-card-body">
                            <div className="inspector-bot-card-top">
                              <span
                                className="inspector-member-name"
                                title={`${agent.displayName} (${agent.userId})`}
                              >
                                {agent.displayName}
                              </span>
                              <div className="inspector-member-actions">
                                {canRenameBot && (
                                  <button
                                    type="button"
                                    className="btn-icon btn-xs"
                                    title="重命名 Agent"
                                    aria-label={`重命名 ${agent.displayName}`}
                                    onClick={() =>
                                      onGroupMemberAction("rename", agent.userId)
                                    }
                                  >
                                    <IconEdit3 size={12} />
                                  </button>
                                )}
                                {onManageTrustedBot && (
                                  <button
                                    type="button"
                                    className="btn-secondary btn-xs"
                                    onClick={() =>
                                      onManageTrustedBot(
                                        trusted ? "remove" : "add",
                                        agent.userId,
                                      )
                                    }
                                  >
                                    {trusted ? "取消信任" : "信任"}
                                  </button>
                                )}
                                {canDeleteBot && (
                                  <button
                                    type="button"
                                    className="btn-icon btn-xs btn-icon-danger"
                                    title="删除并永久吊销 Agent"
                                    aria-label={`删除 ${agent.displayName}`}
                                    onClick={() =>
                                      onGroupMemberAction("deleteBot", agent.userId)
                                    }
                                  >
                                    <IconTrash2 size={12} />
                                  </button>
                                )}
                                {canKickBot && (
                                  <button
                                    type="button"
                                    className="btn-icon btn-xs btn-icon-danger"
                                    title="移出群聊"
                                    onClick={() =>
                                      onGroupMemberAction("kick", agent.userId)
                                    }
                                  >
                                    <IconUserMinus size={12} />
                                  </button>
                                )}
                              </div>
                            </div>
                            <div className="inspector-bot-card-badges">
                              <span className="badge badge-amber-soft">Agent</span>
                              <span
                                className={
                                  trusted ? "badge badge-bot-trusted" : "badge"
                                }
                              >
                                {trusted ? "已信任" : "未信任"}
                              </span>
                            </div>
                          </div>
                        </div>
                      );
                    })}
                  </div>
                )}
              </section>
            )}

            {isGroup && ciBotMembers.length > 0 && (
              <section className="inspector-section">
                <div className="inspector-section-head">
                  <span className="inspector-section-title">
                    <IconActivity size={12} /> 群机器人 ({ciBotMembers.length})
                  </span>
                </div>
                <div className="inspector-member-list">
                  {ciBotMembers.map((bot) => {
                    const trusted = trustedBotSet.has(bot.userId);
                    const botPreset = resolveBotIconPreset({
                      userId: bot.userId,
                      displayName: bot.displayName,
                    });
                    const canKickBot =
                      !detail.dismissed &&
                      canManageGroup &&
                      roleRank(myRoleLevel) > roleRank(bot.roleLevel);
                    const isOwnedBot = isOwnedBotUserId(
                      bot.userId,
                      session.userId,
                    );
                    const canRenameBot =
                      !detail.dismissed && (canKickBot || isOwnedBot);
                    const canDeleteBot = !detail.dismissed && isOwnedBot;
                    return (
                      <div key={bot.userId} className="inspector-bot-card-row">
                        {bot.avatarDataUrl ? (
                          <img
                            className="inspector-member-avatar-img"
                            src={bot.avatarDataUrl}
                            alt=""
                          />
                        ) : (
                          <BotBrandAvatar
                            preset={botPreset}
                            size={28}
                            radius={8}
                          />
                        )}
                        <div className="inspector-bot-card-body">
                          <div className="inspector-bot-card-top">
                            <span
                              className="inspector-member-name"
                              title={`${bot.displayName} (${bot.userId})`}
                            >
                              {bot.displayName}
                            </span>
                            <div className="inspector-member-actions">
                              {canRenameBot && (
                                <button
                                  type="button"
                                  className="btn-icon btn-xs"
                                  title="重命名 Bot"
                                  aria-label={`重命名 ${bot.displayName}`}
                                  onClick={() =>
                                    onGroupMemberAction("rename", bot.userId)
                                  }
                                >
                                  <IconEdit3 size={12} />
                                </button>
                              )}
                              {onManageTrustedBot && (
                                <button
                                  type="button"
                                  className="btn-secondary btn-xs"
                                  onClick={() =>
                                    onManageTrustedBot(
                                      trusted ? "remove" : "add",
                                      bot.userId,
                                    )
                                  }
                                >
                                  {trusted ? "取消信任" : "信任"}
                                </button>
                              )}
                              {canDeleteBot && (
                                <button
                                  type="button"
                                  className="btn-icon btn-xs btn-icon-danger"
                                  title="删除并永久吊销 Bot"
                                  aria-label={`删除 ${bot.displayName}`}
                                  onClick={() =>
                                    onGroupMemberAction("deleteBot", bot.userId)
                                  }
                                >
                                  <IconTrash2 size={12} />
                                </button>
                              )}
                              {canKickBot && (
                                <button
                                  type="button"
                                  className="btn-icon btn-xs btn-icon-danger"
                                  title="移出群聊"
                                  onClick={() =>
                                    onGroupMemberAction("kick", bot.userId)
                                  }
                                >
                                  <IconUserMinus size={12} />
                                </button>
                              )}
                            </div>
                          </div>
                          <div className="inspector-bot-card-badges">
                            <span className="badge badge-bot">Bot</span>
                            <span
                              className={
                                trusted ? "badge badge-bot-trusted" : "badge"
                              }
                            >
                              {trusted ? "已信任" : "未信任"}
                            </span>
                          </div>
                        </div>
                      </div>
                    );
                  })}
                </div>
              </section>
            )}

            {isGroup && (
              <section className="inspector-section">
                <div className="inspector-section-head">
                  <span className="inspector-section-title">
                    群成员 ({humanMembers.length})
                  </span>
                  {!detail.dismissed && (
                    <button
                      type="button"
                      className="btn-icon btn-xs"
                      onClick={() => onConversationAction("inviteGroupMembers")}
                      title="邀请成员"
                      aria-label="邀请成员"
                    >
                      <IconPlus size={13} />
                    </button>
                  )}
                </div>

                <div className="inspector-search-box">
                  <IconSearch size={12} className="inspector-search-icon" />
                  <input
                    type="search"
                    className="inspector-search-input"
                    placeholder="搜索成员…"
                    value={memberSearch}
                    onChange={(e) => setMemberSearch(e.target.value)}
                    aria-label="搜索群成员"
                  />
                </div>

                <div className="inspector-member-list">
                  {detail.loading && (!detail.members || detail.members.length === 0) ? (
                    <div className="inspector-empty-sm">正在加载成员…</div>
                  ) : filteredMembers.length === 0 ? (
                    <div className="inspector-empty-sm">没有匹配的成员</div>
                  ) : (
                    filteredMembers.map((m) => {
                      const isSelf = Boolean(
                        session.userId && m.userId === session.userId,
                      );
                      const memberAvatar =
                        m.avatarDataUrl ??
                        (isSelf ? session.avatarDataUrl ?? undefined : undefined);
                      const memberTone = getAvatarTone(m.userId);
                      const badge = roleLabel(m.roleLevel);
                      const canManageTarget =
                        !detail.dismissed &&
                        !isSelf &&
                        canManageGroup &&
                        roleRank(myRoleLevel) > roleRank(m.roleLevel);

                      return (
                        <div key={m.userId} className="inspector-member-row">
                          <div className="inspector-member-info">
                            {memberAvatar ? (
                              <img
                                className="inspector-member-avatar-img"
                                src={memberAvatar}
                                alt=""
                              />
                            ) : (
                              <span
                                className="inspector-member-avatar"
                                style={{
                                  backgroundColor: memberTone.bg,
                                  color: memberTone.fg,
                                }}
                                aria-hidden="true"
                              >
                                {getInitials(m.displayName || m.userId)}
                              </span>
                            )}
                            <span
                              className="inspector-member-name"
                              title={m.userId}
                            >
                              {m.displayName}
                            </span>
                            {badge && (
                              <span
                                className={
                                  m.roleLevel === 2
                                    ? "badge badge-amber-soft"
                                    : "badge"
                                }
                              >
                                {badge}
                              </span>
                            )}
                            {m.muted && (
                              <span className="inspector-muted-icon" title="已禁言">
                                <IconVolumeX size={11} />
                              </span>
                            )}
                          </div>
                          {canManageTarget && (
                            <div className="inspector-member-actions">
                              {isOwner && (
                                <button
                                  type="button"
                                  className="btn-icon btn-xs"
                                  title={
                                    m.roleLevel === 3
                                      ? "取消管理员"
                                      : "设为管理员"
                                  }
                                  onClick={() =>
                                    onGroupMemberAction(
                                      m.roleLevel === 3
                                        ? "unsetAdmin"
                                        : "setAdmin",
                                      m.userId,
                                    )
                                  }
                                >
                                  <IconShield size={12} />
                                </button>
                              )}
                              <button
                                type="button"
                                className="btn-icon btn-xs"
                                title={m.muted ? "解除禁言" : "禁言 1 小时"}
                                onClick={() =>
                                  onGroupMemberAction(
                                    m.muted ? "unmute" : "mute",
                                    m.userId,
                                  )
                                }
                              >
                                {m.muted ? (
                                  <IconVolume2 size={12} />
                                ) : (
                                  <IconVolumeX size={12} />
                                )}
                              </button>
                              <button
                                type="button"
                                className="btn-icon btn-xs btn-icon-danger"
                                title="移出群聊"
                                onClick={() =>
                                  onGroupMemberAction("kick", m.userId)
                                }
                              >
                                <IconUserMinus size={12} />
                              </button>
                            </div>
                          )}
                        </div>
                      );
                    })
                  )}
                </div>
              </section>
            )}
          </div>
        ) : (
          <div className="inspector-body">
            <section className="inspector-section inspector-section-compact">
              <div className="inspector-setting-row">
                <div className="inspector-setting-label">
                  <IconPin size={13} />
                  <span>置顶此会话</span>
                </div>
                <button
                  type="button"
                  role="switch"
                  aria-checked={detail.pinned}
                  className={
                    detail.pinned ? "amber-switch amber-switch-on" : "amber-switch"
                  }
                  onClick={() => onUpdatePref({ pinned: !detail.pinned })}
                >
                  <span className="amber-switch-thumb" />
                </button>
              </div>
            </section>

            <div className="inspector-setting-block">
              <div className="inspector-setting-head">
                <span className="inspector-setting-label inspector-setting-label-muted">
                  {detail.receiveOpt === 0 ? (
                    <IconBell size={13} />
                  ) : (
                    <IconBellOff size={13} />
                  )}
                  <span>消息通知策略</span>
                </span>
                <span className="inspector-setting-state">
                  {detail.receiveOpt === 0
                    ? "正常接收"
                    : detail.receiveOpt === 2
                      ? "勿扰"
                      : "已屏蔽"}
                </span>
              </div>
              <div className="inspector-segmented inspector-segmented-sm">
                {(
                  [
                    [0, "正常"],
                    [2, "勿扰"],
                    [1, "屏蔽"],
                  ] as const
                ).map(([opt, label]) => (
                  <button
                    key={opt}
                    type="button"
                    className={
                      detail.receiveOpt === opt
                        ? "segmented-tab segmented-tab-active"
                        : "segmented-tab"
                    }
                    onClick={() => onUpdatePref({ recvMsgOpt: opt })}
                  >
                    {label}
                  </button>
                ))}
              </div>
            </div>

            {canEditProjectBind && (
              <section className="inspector-section">
                <div className="inspector-section-head">
                  <span className="inspector-section-title">
                    <IconFolderGit2 size={12} /> 工作区绑定
                  </span>
                </div>
                <div className="inspector-setting-row">
                  <span className="inspector-setting-text">关联到当前项目</span>
                  <button
                    type="button"
                    role="switch"
                    aria-checked={detail.isProjectGroup}
                    className={
                      detail.isProjectGroup
                        ? "amber-switch amber-switch-on"
                        : "amber-switch"
                    }
                    onClick={() => onConversationAction("toggleProjectBind")}
                  >
                    <span className="amber-switch-thumb" />
                  </button>
                </div>
                <div className="inspector-setting-row">
                  <span className="inspector-setting-text">设为默认项目群</span>
                  <button
                    type="button"
                    role="switch"
                    aria-checked={detail.isDefaultProjectGroup}
                    className={
                      detail.isDefaultProjectGroup
                        ? "amber-switch amber-switch-on"
                        : "amber-switch"
                    }
                    onClick={() => onConversationAction("toggleDefaultProject")}
                  >
                    <span className="amber-switch-thumb" />
                  </button>
                </div>
              </section>
            )}

            {isGroup && !detail.dismissed && (
              <section className="inspector-section">
                <button
                  type="button"
                  className="inspector-action-row"
                  onClick={() => onConversationAction("editMyGroupNick")}
                >
                  <span className="inspector-setting-label">
                    <IconEdit3 size={13} />
                    <span>我在本群的昵称</span>
                  </span>
                  <span className="inspector-action-hint">修改</span>
                </button>
              </section>
            )}

            <section className="inspector-section">
              <div className="inspector-section-head">
                <span className="inspector-section-title">
                  <IconFileText size={12} /> 同步水位
                </span>
              </div>
              <div className="watermark-grid">
                <div className="watermark-cell">
                  <span className="watermark-label">Max Seq</span>
                  <span className="watermark-value">{detail.maxSeq}</span>
                </div>
                <div className="watermark-cell">
                  <span className="watermark-label">已读水位</span>
                  <span className="watermark-value">{detail.readSeq}</span>
                </div>
                <div className="watermark-cell">
                  <span className="watermark-label">对端送达</span>
                  <span className="watermark-value">
                    {detail.peerDeliveredSeq}
                  </span>
                </div>
                <div className="watermark-cell">
                  <span className="watermark-label">对端已读</span>
                  <span className="watermark-value">{detail.peerReadSeq}</span>
                </div>
              </div>
            </section>

            {isGroup && (
              <section className="inspector-section">
                <div className="inspector-section-head">
                  <span className="inspector-section-title">
                    <IconActivity size={12} /> 群机器人与 CI 集成
                  </span>
                  <button
                    type="button"
                    className="btn-secondary btn-xs link-card-btn"
                    onClick={() => copySnippet("gid", detail.targetId)}
                  >
                    {copiedKey === "gid" ? (
                      <IconCheck size={11} />
                    ) : (
                      <IconCopy size={11} />
                    )}
                    <span>{copiedKey === "gid" ? "已复制" : "复制群 ID"}</span>
                  </button>
                </div>

                {botMembers.length > 0 ? (
                  <div className="inspector-bot-list">
                    {botMembers.map((bot) => {
                      const trusted = trustedBotSet.has(bot.userId);
                      const botPreset = resolveBotIconPreset({
                        userId: bot.userId,
                        displayName: bot.displayName,
                      });
                      return (
                        <div key={bot.userId} className="inspector-bot-row">
                          <div className="inspector-bot-meta">
                            {bot.avatarDataUrl ? (
                              <img
                                className="inspector-member-avatar-img inspector-member-avatar-sm"
                                src={bot.avatarDataUrl}
                                alt=""
                              />
                            ) : (
                              <BotBrandAvatar
                                preset={botPreset}
                                size={24}
                                radius={7}
                              />
                            )}
                            <span className="inspector-member-name" title={bot.userId}>
                              {bot.displayName}
                            </span>
                            <span className="badge badge-bot">Bot</span>
                            <span className="inspector-bot-uid">{bot.userId}</span>
                          </div>
                          {onManageTrustedBot && (
                            <button
                              type="button"
                              className="btn-secondary btn-xs"
                              onClick={() =>
                                onManageTrustedBot(
                                  trusted ? "remove" : "add",
                                  bot.userId,
                                )
                              }
                            >
                              {trusted ? "已信任" : "设为可信"}
                            </button>
                          )}
                        </div>
                      );
                    })}
                  </div>
                ) : (
                  <div className="inspector-bot-empty">
                    当前群暂未加入机器人，可配置下方接入片段并拉入 Bot 账号。
                  </div>
                )}

                <div className="ci-helper-group-id" title={detail.targetId}>
                  群 ID: <code>{detail.targetId}</code>
                </div>

                <div className="ci-helper-templates">
                  <button
                    type="button"
                    className="btn-secondary btn-xs link-card-btn"
                    onClick={() =>
                      copySnippet(
                        "cfg",
                        JSON.stringify(
                          {
                            repo: session.activeRepoKey || "github.com/owner/repo",
                            group_id: detail.targetId,
                            sources: ["github-actions", "gitlab-ci", "gitea-actions"],
                            webhook_secret_env: "CHEESEBOT_WEBHOOK_SECRET",
                            trusted_domains: session.trustedHostingDomains || [
                              "github.com",
                              "gitlab.com",
                              "gitee.com",
                            ],
                          },
                          null,
                          2,
                        ),
                      )
                    }
                  >
                    {copiedKey === "cfg" ? <IconCheck size={11} /> : <IconCopy size={11} />}
                    <span>{copiedKey === "cfg" ? "已复制" : "复制 cheesebot.json"}</span>
                  </button>
                  <button
                    type="button"
                    className="btn-secondary btn-xs link-card-btn"
                    onClick={() =>
                      copySnippet(
                        "gha",
                        [
                          "- name: Notify CheeseIM",
                          "  if: always()",
                          "  working-directory: apps/CheeseBot",
                          "  env:",
                          "    CHEESEBOT_BOT_TOKEN: ${{ secrets.CHEESEIM_BOT_TOKEN }}",
                          "  run: |",
                          `    go run ./cmd/cheesebot send-ci --group-id "${detail.targetId}" --source github-actions --project "\${{ github.server_url }}/\${{ github.repository }}" --pipeline "\${{ github.workflow }}" --status succeeded --run-id "\${{ github.run_id }}" --version "\${{ github.run_number }}"`,
                        ].join("\n"),
                      )
                    }
                  >
                    {copiedKey === "gha" ? <IconCheck size={11} /> : <IconCopy size={11} />}
                    <span>{copiedKey === "gha" ? "已复制" : "复制 Actions YAML"}</span>
                  </button>
                  <button
                    type="button"
                    className="btn-secondary btn-xs link-card-btn"
                    onClick={() =>
                      copySnippet(
                        "card",
                        `go run ./cmd/cheesebot send-card --group-id "${detail.targetId}" --template release --tone violet --title "v1.0.0 发布完成" --badge "Release" --metric "单测|100% 通过" --field "版本|v1.0.0" --action "查看 Release|https://github.com/owner/repo/releases/tag/v1.0.0"`,
                      )
                    }
                  >
                    {copiedKey === "card" ? <IconCheck size={11} /> : <IconCopy size={11} />}
                    <span>{copiedKey === "card" ? "已复制" : "复制富文本卡片命令"}</span>
                  </button>
                  <button
                    type="button"
                    className="btn-secondary btn-xs link-card-btn"
                    onClick={() =>
                      copySnippet(
                        "agent",
                        JSON.stringify(
                          {
                            agent: {
                              enabled: true,
                              owner_user_id: session.userId || "your_user_id",
                              mention_prefix: "@Agent",
                              allowed_group_ids: [detail.targetId],
                              mode: "propose_diff",
                              runner: "cli_claude",
                              rate_limit_per_hour: 20,
                              max_duration_sec: 120,
                              ledger_file: "./cheeseagent-ledger.json",
                            },
                          },
                          null,
                          2,
                        ),
                      )
                    }
                  >
                    {copiedKey === "agent" ? <IconCheck size={11} /> : <IconCopy size={11} />}
                    <span>{copiedKey === "agent" ? "已复制" : "复制 Agent 编排配置"}</span>
                  </button>
                </div>

                {onManageTrustedBot && (
                  <div className="ci-helper-bots">
                    <div className="ci-helper-bot-chips">
                      {(session.trustedBotUserIds ?? []).map((botId) => (
                        <span className="badge ci-bot-chip" key={botId}>
                          <span>{botId}</span>
                          <button
                            type="button"
                            className="ci-bot-chip-x"
                            aria-label={`移除可信 Bot ${botId}`}
                            onClick={() => onManageTrustedBot("remove", botId)}
                          >
                            <IconX size={10} />
                          </button>
                        </span>
                      ))}
                    </div>
                    <div className="ci-helper-bot-input-row">
                      <input
                        type="text"
                        className="inspector-search-input ci-bot-input"
                        placeholder="ci_bot"
                        value={botInput}
                        onChange={(e) => setBotInput(e.target.value)}
                        aria-label="可信 Bot 用户 ID"
                      />
                      <button
                        type="button"
                        className="btn-secondary btn-xs"
                        disabled={!botInput.trim()}
                        onClick={() => {
                          const id = botInput.trim();
                          if (!id) return;
                          onManageTrustedBot("add", id);
                          setBotInput("");
                        }}
                      >
                        信任 Bot
                      </button>
                    </div>
                  </div>
                )}
              </section>
            )}

            <section className="inspector-section inspector-danger-zone">
              {!isGroup && (
                <button
                  type="button"
                  className="btn-secondary inspector-action-btn"
                  onClick={() =>
                    onConversationAction(
                      detail.blocked ? "unblockPeer" : "blockPeer",
                    )
                  }
                >
                  <IconShieldBan size={13} />
                  <span>{detail.blocked ? "移出黑名单" : "拉黑对方"}</span>
                </button>
              )}

              {isGroup && !detail.dismissed && !isOwner && (
                <button
                  type="button"
                  className={
                    confirmDanger === "leaveGroup"
                      ? "inspector-danger-btn inspector-danger-confirm"
                      : "inspector-danger-btn"
                  }
                  onClick={() => handleDangerClick("leaveGroup")}
                >
                  <IconTrash2 size={13} />
                  <span>
                    {confirmDanger === "leaveGroup"
                      ? "再次点击确认退出群聊"
                      : "退出群聊"}
                  </span>
                </button>
              )}

              {isGroup && !detail.dismissed && isOwner && (
                <button
                  type="button"
                  className={
                    confirmDanger === "dismissGroup"
                      ? "inspector-danger-btn inspector-danger-confirm"
                      : "inspector-danger-btn"
                  }
                  onClick={() => handleDangerClick("dismissGroup")}
                >
                  <IconTrash2 size={13} />
                  <span>
                    {confirmDanger === "dismissGroup"
                      ? "再次点击确认解散群聊"
                      : "解散群聊"}
                  </span>
                </button>
              )}

              <button
                type="button"
                className={
                  confirmDanger === "deleteConversation"
                    ? "inspector-danger-btn inspector-danger-confirm"
                    : "inspector-danger-btn"
                }
                onClick={() => handleDangerClick("deleteConversation")}
              >
                <IconTrash2 size={13} />
                <span>
                  {confirmDanger === "deleteConversation"
                    ? "再次点击确认删除会话"
                    : "删除会话"}
                </span>
              </button>
            </section>
          </div>
        )}
      </div>
    </aside>
  );
};
