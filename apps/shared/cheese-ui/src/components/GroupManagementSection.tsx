import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import {
  ArrowRightLeft,
  Bot,
  Camera,
  ChevronDown,
  ChevronUp,
  Crown,
  Edit3,
  LogOut,
  Megaphone,
  MicOff,
  RefreshCw,
  Search,
  Shield,
  Sparkles,
  Trash2,
  UserMinus,
  UserPlus,
  Volume2,
} from "lucide-react";
import {
  extractStructuredError,
  formatErrorDisplay,
  normalizeAppLocale,
  type StructuredErrorInfo,
} from "../../../i18n/errors/index";
import { useIMStore } from "../context/IMStoreContext";
import { isAgentBot, isBotUserId, isOwnedBotUserId } from "../primitives/BotIcons";
import {
  canManageGroupMember,
  GroupMemberRole,
  isGroupAdminOrOwner,
  type GroupDetailRecord,
  type GroupMemberRecord,
} from "../types/im";
import { InviteGroupMembersModal } from "./InviteGroupMembersModal";
import { Avatar } from "./ui/Avatar";
import { AdaptiveButton, AdaptiveInput } from "./ui/glass/AdaptiveControls";

export interface GroupManagementSectionProps {
  groupId: string;
  fallbackName: string;
  fallbackAvatarUrl?: string;
  dismissed?: boolean;
  /** 紧凑模式（用于 288px 会话详情侧栏）；默认 false 用于通讯录宽卡 */
  compact?: boolean;
  /** 群解散或退群后的回调 */
  onGroupExited?: () => void;
}

function isBotMember(member: GroupMemberRecord): boolean {
  return isBotUserId(member.userId);
}

function formatRoleLabel(roleLevel: number): string {
  if (roleLevel === GroupMemberRole.OWNER) return "群主";
  if (roleLevel === GroupMemberRole.ADMIN) return "管理员";
  return "成员";
}

function formatMuteRemaining(muteEndTime: number, now: number): string {
  const diffMs = muteEndTime - now;
  if (diffMs <= 0) return "";
  const mins = Math.ceil(diffMs / 60000);
  if (mins < 60) return `禁言剩 ${mins} 分钟`;
  const hours = Math.ceil(mins / 60);
  if (hours < 24) return `禁言剩 ${hours} 小时`;
  return `禁言剩 ${Math.ceil(hours / 24)} 天`;
}

/**
 * 角色感知的群资料、群公告、群成员权限（设管理/禁言/踢人/转让群主/退群/解散）统一面板。
 */
export function GroupManagementSection({
  groupId,
  fallbackName,
  fallbackAvatarUrl,
  dismissed = false,
  compact = false,
  onGroupExited,
}: GroupManagementSectionProps) {
  const session = useIMStore((s) => s.session);
  const roster = useIMStore((s) => s.roster);
  const userAvatars = useIMStore((s) => s.userAvatars);
  const getGroupDetail = useIMStore((s) => s.getGroupDetail);
  const listGroupMembers = useIMStore((s) => s.listGroupMembers);
  const updateGroupInfo = useIMStore((s) => s.updateGroupInfo);
  const removeGroupMembers = useIMStore((s) => s.removeGroupMembers);
  const dismissGroup = useIMStore((s) => s.dismissGroup);
  const leaveGroup = useIMStore((s) => s.leaveGroup);
  const setGroupMemberRole = useIMStore((s) => s.setGroupMemberRole);
  const muteGroupMember = useIMStore((s) => s.muteGroupMember);
  const transferGroupOwner = useIMStore((s) => s.transferGroupOwner);
  const updateMyGroupNickname = useIMStore((s) => s.updateMyGroupNickname);
  const renameGroupBot = useIMStore((s) => s.renameGroupBot);
  const deleteGroupBot = useIMStore((s) => s.deleteGroupBot);
  const uploadAvatar = useIMStore((s) => s.uploadAvatar);
  const showToast = useIMStore((s) => s.showToast);
  const locale = normalizeAppLocale(useIMStore((s) => s.preferences.locale));

  const [detail, setDetail] = useState<GroupDetailRecord | null>(null);
  const [members, setMembers] = useState<GroupMemberRecord[]>([]);
  const [loading, setLoading] = useState(false);
  const [loadErrorInfo, setLoadErrorInfo] = useState<StructuredErrorInfo | null>(null);
  const loadError = loadErrorInfo ? formatErrorDisplay(locale, loadErrorInfo) : null;
  const [busy, setBusy] = useState(false);
  const [inviteOpen, setInviteOpen] = useState(false);
  const [memberSearch, setMemberSearch] = useState("");
  const [expandedMemberId, setExpandedMemberId] = useState<string | null>(null);

  const [editingInfo, setEditingInfo] = useState(false);
  const [editName, setEditName] = useState("");
  const [editNotice, setEditNotice] = useState("");
  const [editIntro, setEditIntro] = useState("");

  const [editingMyNick, setEditingMyNick] = useState(false);
  const [myNickInput, setMyNickInput] = useState("");
  const [editingBotId, setEditingBotId] = useState<string | null>(null);
  const [botNameInput, setBotNameInput] = useState("");
  const [confirmDeleteBotId, setConfirmDeleteBotId] = useState<string | null>(null);

  const [confirmDanger, setConfirmDanger] = useState<null | "dismiss" | "leave" | `transfer:${string}`>(null);
  const avatarInputRef = useRef<HTMLInputElement | null>(null);

  const loadGroupState = useCallback(async () => {
    if (!groupId || dismissed) return;
    if (!getGroupDetail || !listGroupMembers) {
      setLoadErrorInfo({ trustedMessage: "当前客户端版本尚未加载群详情接口，请刷新页面" });
      return;
    }
    setLoading(true);
    setLoadErrorInfo(null);
    try {
      const [d, m] = await Promise.all([
        getGroupDetail(groupId),
        listGroupMembers(groupId),
      ]);
      setDetail(d);
      setMembers(m ?? []);
      if (d) {
        setEditName(d.groupName || fallbackName);
        setEditNotice(d.notification || "");
        setEditIntro(d.introduction || "");
      }
      const me = (m ?? []).find((item) => item.userId === session?.userId);
      setMyNickInput(me?.groupNickname || "");
    } catch (err) {
      setLoadErrorInfo(extractStructuredError(err));
    } finally {
      setLoading(false);
    }
  }, [groupId, dismissed, getGroupDetail, listGroupMembers, fallbackName, session?.userId]);

  useEffect(() => {
    setEditingInfo(false);
    setEditingMyNick(false);
    setEditingBotId(null);
    setBotNameInput("");
    setConfirmDeleteBotId(null);
    setExpandedMemberId(null);
    setConfirmDanger(null);
    setMemberSearch("");
    void loadGroupState();
  }, [loadGroupState]);

  const myRoleLevel = detail?.myRoleLevel ?? GroupMemberRole.MEMBER;
  const isOwner = myRoleLevel === GroupMemberRole.OWNER;
  const canEditGroup = isGroupAdminOrOwner(myRoleLevel);
  const effectiveName = detail?.groupName || fallbackName;
  const effectiveAvatar = detail?.avatarUrl || fallbackAvatarUrl || "";
  const now = Date.now();

  const existingMemberIds = useMemo(
    () => members.map((m) => m.userId),
    [members],
  );

  const { agentMembers, ciBotMembers, humanMembers } = useMemo(() => {
    const agents: GroupMemberRecord[] = [];
    const ciBots: GroupMemberRecord[] = [];
    const humans: GroupMemberRecord[] = [];
    for (const member of members) {
      if (isBotMember(member)) {
        if (isAgentBot({ userId: member.userId, displayName: member.displayName })) {
          agents.push(member);
        } else {
          ciBots.push(member);
        }
      } else {
        humans.push(member);
      }
    }
    return { agentMembers: agents, ciBotMembers: ciBots, humanMembers: humans };
  }, [members]);

  const filteredMembers = useMemo(() => {
    const q = memberSearch.trim().toLowerCase();
    if (!q) return humanMembers;
    return humanMembers.filter(
      (m) =>
        m.userId.toLowerCase().includes(q) ||
        m.displayName.toLowerCase().includes(q) ||
        (m.userNickname || "").toLowerCase().includes(q),
    );
  }, [humanMembers, memberSearch]);

  const runAction = async (fn: () => Promise<void>, refreshAfter = true) => {
    setBusy(true);
    try {
      await fn();
      if (refreshAfter) {
        await loadGroupState();
      }
    } catch (err) {
      const info = extractStructuredError(err);
      showToast("error", formatErrorDisplay(locale, info), info);
    } finally {
      setBusy(false);
    }
  };

  const handleSaveGroupInfo = async () => {
    if (!updateGroupInfo || !editName.trim()) return;
    await runAction(async () => {
      await updateGroupInfo(groupId, {
        groupName: editName.trim(),
        notification: editNotice.trim(),
        introduction: editIntro.trim(),
      });
      setEditingInfo(false);
    });
  };

  const handleUploadGroupAvatar = async (file: File) => {
    if (!uploadAvatar || !updateGroupInfo) return;
    if (!file.type.startsWith("image/")) {
      showToast("warn", "请选择图片文件作为群头像");
      return;
    }
    await runAction(async () => {
      const avatarUrl = await uploadAvatar(file);
      await updateGroupInfo(groupId, { avatarUrl });
    });
  };

  const handleSaveMyNickname = async () => {
    if (!updateMyGroupNickname) return;
    await runAction(async () => {
      await updateMyGroupNickname(groupId, myNickInput.trim());
      setEditingMyNick(false);
    });
  };

  const handleSaveBotName = async (botUserId: string) => {
    if (!renameGroupBot || !botNameInput.trim()) return;
    await runAction(async () => {
      await renameGroupBot(groupId, botUserId, botNameInput.trim());
      setEditingBotId(null);
      setBotNameInput("");
    });
  };

  const handleDeleteBot = async (botUserId: string) => {
    if (!deleteGroupBot) return;
    await runAction(async () => {
      await deleteGroupBot(groupId, botUserId);
      setConfirmDeleteBotId(null);
    });
  };

  if (dismissed) {
    return null;
  }

  return (
    <div className="space-y-4">
      {/* 群身份与群资料卡片 */}
      <div
        className={compact ? "rounded-[11px] p-3 space-y-2.5" : "rounded-[12px] p-5 space-y-3.5"}
        style={{
          background: "var(--bg-canvas)",
          border: "1px solid var(--border-hairline)",
          boxShadow: compact ? undefined : "var(--shadow-subtle)",
        }}
      >
        <div className="flex items-center justify-between gap-2">
          <div className="flex items-center gap-2 min-w-0">
            <span
              className="inline-flex items-center gap-1 px-2 py-0.5 rounded-full text-[11px] font-medium"
              style={{
                background: !detail
                  ? "var(--bg-surface)"
                  : isOwner
                    ? "var(--selection-bg)"
                    : canEditGroup
                      ? "var(--status-ok-bg)"
                      : "var(--bg-surface)",
                color: !detail
                  ? "var(--ink-tertiary)"
                  : isOwner
                    ? "var(--selection-ink)"
                    : canEditGroup
                      ? "var(--status-ok)"
                      : "var(--ink-secondary)",
                border: detail && isOwner ? "1px solid var(--selection-border)" : "1px solid transparent",
              }}
            >
              {detail && isOwner ? <Crown size={11} /> : detail && canEditGroup ? <Shield size={11} /> : null}
              {detail ? `我的角色：${formatRoleLabel(myRoleLevel)}` : loading ? "正在加载群资料..." : "群资料未加载"}
            </span>
            {detail && (
              <span className="text-[11px] font-mono-tabular" style={{ color: "var(--ink-tertiary)" }}>
                {detail.memberCount} 人
              </span>
            )}
          </div>
          <div className="flex items-center gap-1 shrink-0">
            {canEditGroup && updateGroupInfo && (
              <button
                type="button"
                onClick={() => setEditingInfo((v) => !v)}
                className="px-2 py-1 rounded-[7px] text-[11px] font-medium flex items-center gap-1 bg-transparent border-0 cursor-pointer transition-colors hover:bg-[var(--bg-hover)]"
                style={{ color: "var(--accent)" }}
              >
                <Edit3 size={12} />
                {editingInfo ? "收起" : "编辑"}
              </button>
            )}
            <button
              type="button"
              aria-label="刷新群资料"
              title="刷新群资料"
              disabled={loading}
              onClick={() => void loadGroupState()}
              className="p-1 rounded-[7px] bg-transparent border-0 cursor-pointer transition-colors hover:bg-[var(--bg-hover)]"
              style={{ color: "var(--ink-tertiary)" }}
            >
              <RefreshCw size={12} className={loading ? "animate-spin" : ""} />
            </button>
          </div>
        </div>

        {loadError && (
          <div
            className="rounded-[8px] px-2.5 py-2 text-[11.5px] flex items-center justify-between gap-2"
            style={{
              background: "var(--status-danger-bg)",
              border: "1px solid var(--status-danger)",
              color: "var(--status-danger)",
            }}
          >
            <span className="min-w-0 break-words">加载失败：{loadError}</span>
            <button
              type="button"
              onClick={() => void loadGroupState()}
              className="editorial-btn-chip shrink-0"
            >
              重试
            </button>
          </div>
        )}

        {/* 群公告与简介 */}
        {!editingInfo ? (
          <div className="space-y-1.5">
            <div
              className="rounded-[8px] px-2.5 py-2 text-xs"
              style={{
                background: "var(--bg-canvas-subtle)",
                border: "1px solid var(--border-hairline)",
              }}
            >
              <div
                className="flex items-center gap-1.5 text-[11px] font-semibold mb-1"
                style={{ color: "var(--ink-secondary)" }}
              >
                <Megaphone size={12} />
                群公告
              </div>
              <p
                className="m-0 leading-relaxed whitespace-pre-wrap break-words"
                style={{
                  color: detail?.notification ? "var(--ink-primary)" : "var(--ink-tertiary)",
                }}
              >
                {detail?.notification || "暂无群公告"}
              </p>
            </div>
            {detail?.introduction && (
              <p
                className="m-0 text-[11.5px] leading-relaxed px-0.5 break-words"
                style={{ color: "var(--ink-secondary)" }}
              >
                简介：{detail.introduction}
              </p>
            )}
          </div>
        ) : (
          <div className="space-y-2.5 pt-1">
            {uploadAvatar && (
              <div className="flex items-center gap-2.5">
                <Avatar
                  seed={groupId}
                  label={effectiveName}
                  src={effectiveAvatar}
                  kind="group"
                  size="md"
                />
                <input
                  ref={avatarInputRef}
                  type="file"
                  accept="image/*"
                  className="hidden"
                  onChange={(e) => {
                    const file = e.target.files?.[0];
                    e.target.value = "";
                    if (file) void handleUploadGroupAvatar(file);
                  }}
                />
                <AdaptiveButton
                  variant="secondary"
                  glassSize="sm"
                  disabled={busy}
                  onClick={() => avatarInputRef.current?.click()}
                >
                  <Camera size={12} />
                  更换群头像
                </AdaptiveButton>
              </div>
            )}

            <div>
              <label className="block text-[11px] mb-1" style={{ color: "var(--ink-secondary)" }}>
                群名称
              </label>
              <AdaptiveInput
                value={editName}
                onValueChange={setEditName}
                ariaLabel="群名称"
                placeholder="输入群名称"
                inputClassName="text-xs"
              />
            </div>

            <div>
              <label className="block text-[11px] mb-1" style={{ color: "var(--ink-secondary)" }}>
                群公告
              </label>
              <textarea
                value={editNotice}
                onChange={(e) => setEditNotice(e.target.value)}
                rows={2}
                placeholder="发布群公告，所有成员可见"
                className="w-full rounded-[9px] px-2.5 py-2 text-xs resize-none outline-none"
                style={{
                  background: "var(--bg-input)",
                  border: "1px solid var(--border-hairline)",
                  color: "var(--ink-primary)",
                }}
              />
            </div>

            <div>
              <label className="block text-[11px] mb-1" style={{ color: "var(--ink-secondary)" }}>
                群简介
              </label>
              <AdaptiveInput
                value={editIntro}
                onValueChange={setEditIntro}
                ariaLabel="群简介"
                placeholder="一句话介绍群聊用途"
                inputClassName="text-xs"
              />
            </div>

            <div className="flex justify-end gap-2">
              <AdaptiveButton
                variant="secondary"
                glassSize="sm"
                onClick={() => setEditingInfo(false)}
              >
                取消
              </AdaptiveButton>
              <AdaptiveButton
                variant="primary"
                glassSize="sm"
                disabled={busy || !editName.trim()}
                onClick={() => void handleSaveGroupInfo()}
              >
                保存资料
              </AdaptiveButton>
            </div>
          </div>
        )}

        {/* 我的群昵称 */}
        {updateMyGroupNickname && (
          <div
            className="pt-2 flex items-center justify-between gap-2"
            style={{ borderTop: "1px solid var(--border-hairline)" }}
          >
            {editingMyNick ? (
              <div className="flex items-center gap-1.5 w-full">
                <AdaptiveInput
                  value={myNickInput}
                  onValueChange={setMyNickInput}
                  ariaLabel="我在本群的昵称"
                  placeholder="留空则使用默认昵称"
                  inputClassName="text-xs"
                  className="flex-1 min-w-0"
                />
                <AdaptiveButton
                  variant="primary"
                  glassSize="sm"
                  disabled={busy}
                  onClick={() => void handleSaveMyNickname()}
                >
                  保存
                </AdaptiveButton>
                <AdaptiveButton
                  variant="secondary"
                  glassSize="sm"
                  onClick={() => setEditingMyNick(false)}
                >
                  取消
                </AdaptiveButton>
              </div>
            ) : (
              <>
                <span className="text-xs" style={{ color: "var(--ink-secondary)" }}>
                  我在本群的昵称
                </span>
                <button
                  type="button"
                  onClick={() => setEditingMyNick(true)}
                  className="text-xs font-medium bg-transparent border-0 cursor-pointer flex items-center gap-1 truncate max-w-[140px]"
                  style={{ color: "var(--ink-primary)" }}
                >
                  <span className="truncate">{myNickInput || "未设置"}</span>
                  <Edit3 size={11} style={{ color: "var(--ink-tertiary)" }} />
                </button>
              </>
            )}
          </div>
        )}
      </div>

      {/* 群 Agent 分区 */}
      {agentMembers.length > 0 && (
        <div
          className={compact ? "space-y-2" : "rounded-[12px] p-5 space-y-3"}
          style={
            compact
              ? undefined
              : {
                  background: "var(--bg-canvas)",
                  border: "1px solid var(--border-hairline)",
                  boxShadow: "var(--shadow-subtle)",
                }
          }
        >
          <div className="flex items-center justify-between gap-2 px-0.5">
            <span
              className="text-xs font-semibold inline-flex items-center gap-1.5"
              style={{ color: "var(--ink-secondary)" }}
            >
              <Sparkles size={13} />
              群 Agent ({agentMembers.length})
            </span>
          </div>

          <div
            className="rounded-[10px] divide-y overflow-hidden"
            style={{
              background: compact ? "var(--bg-canvas)" : "var(--bg-canvas-subtle)",
              border: "1px solid var(--border-hairline)",
            }}
          >
            {agentMembers.map((agent) => {
              const manageable = canManageGroupMember(myRoleLevel, agent.roleLevel);
              const isOwnedBot = isOwnedBotUserId(agent.userId, session?.userId);
              const canRename = Boolean(renameGroupBot) && (manageable || isOwnedBot);
              const canDelete = Boolean(deleteGroupBot) && isOwnedBot;
              const isRenaming = editingBotId === agent.userId;
              const isConfirmingDelete = confirmDeleteBotId === agent.userId;
              return (
                <div
                  key={agent.userId}
                  className="px-2.5 py-2 space-y-1.5"
                  style={{ borderColor: "var(--border-hairline)" }}
                >
                  <div className="flex items-center justify-between gap-2">
                    <div className="flex items-center gap-2.5 min-w-0 flex-1">
                      <Avatar
                        seed={agent.userId}
                        label={agent.displayName || agent.userId}
                        src={agent.avatarUrl || userAvatars?.[agent.userId]}
                        kind="bot"
                        size="sm"
                      />
                      <div className="min-w-0 flex-1">
                        <div className="text-[12.5px] font-medium truncate" title={agent.displayName}>
                          {agent.displayName}
                        </div>
                        <div className="flex items-center gap-1.5 mt-0.5">
                          <span
                            className="text-[10px] px-1.5 py-0.5 rounded-[4px] leading-none font-medium shrink-0"
                            style={{
                              background: "var(--selection-bg)",
                              color: "var(--selection-ink)",
                            }}
                          >
                            Agent
                          </span>
                          <span
                            className="text-[10.5px] font-mono-tabular truncate"
                            style={{ color: "var(--ink-tertiary)" }}
                          >
                            {agent.userId}
                          </span>
                        </div>
                      </div>
                    </div>

                    <div className="flex items-center gap-1 shrink-0">
                      {canRename && (
                        <button
                          type="button"
                          disabled={busy}
                          title="修改名称"
                          aria-label={`重命名 ${agent.displayName}`}
                          onClick={() => {
                            setConfirmDeleteBotId(null);
                            if (isRenaming) {
                              setEditingBotId(null);
                              setBotNameInput("");
                            } else {
                              setEditingBotId(agent.userId);
                              setBotNameInput(agent.displayName);
                            }
                          }}
                          className="editorial-btn-chip"
                        >
                          <Edit3 size={11} />
                          改名
                        </button>
                      )}
                      {canDelete && (
                        <button
                          type="button"
                          disabled={busy}
                          title="永久删除并吊销该 Agent"
                          aria-label={`删除 ${agent.displayName}`}
                          onClick={() => {
                            setEditingBotId(null);
                            setConfirmDeleteBotId(isConfirmingDelete ? null : agent.userId);
                          }}
                          className="editorial-btn-chip editorial-btn-chip--danger"
                        >
                          <Trash2 size={11} />
                          删除
                        </button>
                      )}
                      {manageable && (
                        <button
                          type="button"
                          disabled={busy}
                          onClick={() =>
                            void runAction(async () => {
                              await removeGroupMembers(groupId, [agent.userId]);
                            })
                          }
                          className="editorial-btn-chip editorial-btn-chip--danger"
                        >
                          <UserMinus size={11} />
                          移出
                        </button>
                      )}
                    </div>
                  </div>

                  {isConfirmingDelete && (
                    <div
                      className="flex items-center justify-between gap-2 px-2 py-1.5 rounded-[7px] text-[11px]"
                      style={{
                        background: "var(--status-danger-bg, rgba(239, 68, 68, 0.10))",
                        color: "var(--status-danger, #dc2626)",
                      }}
                    >
                      <span className="truncate">永久吊销凭证并下线？</span>
                      <div className="flex items-center gap-1 shrink-0">
                        <AdaptiveButton
                          variant="danger"
                          glassSize="sm"
                          disabled={busy}
                          onClick={() => void handleDeleteBot(agent.userId)}
                        >
                          确认删除
                        </AdaptiveButton>
                        <AdaptiveButton
                          variant="secondary"
                          glassSize="sm"
                          onClick={() => setConfirmDeleteBotId(null)}
                        >
                          取消
                        </AdaptiveButton>
                      </div>
                    </div>
                  )}

                  {isRenaming && (
                    <div className="flex items-center gap-1.5 pt-1">
                      <AdaptiveInput
                        value={botNameInput}
                        onValueChange={setBotNameInput}
                        ariaLabel="Agent 新名称"
                        placeholder="输入新名称"
                        inputClassName="text-xs"
                        className="flex-1 min-w-0"
                      />
                      <AdaptiveButton
                        variant="primary"
                        glassSize="sm"
                        disabled={busy || !botNameInput.trim()}
                        onClick={() => void handleSaveBotName(agent.userId)}
                      >
                        保存
                      </AdaptiveButton>
                      <AdaptiveButton
                        variant="secondary"
                        glassSize="sm"
                        onClick={() => {
                          setEditingBotId(null);
                          setBotNameInput("");
                        }}
                      >
                        取消
                      </AdaptiveButton>
                    </div>
                  )}
                </div>
              );
            })}
          </div>
        </div>
      )}

      {/* 群机器人分区（CI / Webhook / 通知 Bot） */}
      {ciBotMembers.length > 0 && (
        <div
          className={compact ? "space-y-2" : "rounded-[12px] p-5 space-y-3"}
          style={
            compact
              ? undefined
              : {
                  background: "var(--bg-canvas)",
                  border: "1px solid var(--border-hairline)",
                  boxShadow: "var(--shadow-subtle)",
                }
          }
        >
          <div className="flex items-center justify-between gap-2 px-0.5">
            <span
              className="text-xs font-semibold inline-flex items-center gap-1.5"
              style={{ color: "var(--ink-secondary)" }}
            >
              <Bot size={13} />
              群机器人 ({ciBotMembers.length})
            </span>
          </div>

          <div
            className="rounded-[10px] divide-y overflow-hidden"
            style={{
              background: compact ? "var(--bg-canvas)" : "var(--bg-canvas-subtle)",
              border: "1px solid var(--border-hairline)",
            }}
          >
            {ciBotMembers.map((bot) => {
              const manageable = canManageGroupMember(myRoleLevel, bot.roleLevel);
              const isOwnedBot = isOwnedBotUserId(bot.userId, session?.userId);
              const canRename = Boolean(renameGroupBot) && (manageable || isOwnedBot);
              const canDelete = Boolean(deleteGroupBot) && isOwnedBot;
              const isRenaming = editingBotId === bot.userId;
              const isConfirmingDelete = confirmDeleteBotId === bot.userId;
              return (
                <div
                  key={bot.userId}
                  className="px-2.5 py-2 space-y-1.5"
                  style={{ borderColor: "var(--border-hairline)" }}
                >
                  <div className="flex items-center justify-between gap-2">
                    <div className="flex items-center gap-2.5 min-w-0 flex-1">
                      <Avatar
                        seed={bot.userId}
                        label={bot.displayName || bot.userId}
                        src={bot.avatarUrl || userAvatars?.[bot.userId]}
                        kind="bot"
                        size="sm"
                      />
                      <div className="min-w-0 flex-1">
                        <div className="text-[12.5px] font-medium truncate" title={bot.displayName}>
                          {bot.displayName}
                        </div>
                        <div className="flex items-center gap-1.5 mt-0.5">
                          <span
                            className="text-[10px] px-1.5 py-0.5 rounded-[4px] leading-none font-medium shrink-0"
                            style={{
                              background: "var(--bg-surface)",
                              color: "var(--ink-secondary)",
                              border: "1px solid var(--border-hairline)",
                            }}
                          >
                            Bot
                          </span>
                          <span
                            className="text-[10.5px] font-mono-tabular truncate"
                            style={{ color: "var(--ink-tertiary)" }}
                          >
                            {bot.userId}
                          </span>
                        </div>
                      </div>
                    </div>

                    <div className="flex items-center gap-1 shrink-0">
                      {canRename && (
                        <button
                          type="button"
                          disabled={busy}
                          title="修改名称"
                          aria-label={`重命名 ${bot.displayName}`}
                          onClick={() => {
                            setConfirmDeleteBotId(null);
                            if (isRenaming) {
                              setEditingBotId(null);
                              setBotNameInput("");
                            } else {
                              setEditingBotId(bot.userId);
                              setBotNameInput(bot.displayName);
                            }
                          }}
                          className="editorial-btn-chip"
                        >
                          <Edit3 size={11} />
                          改名
                        </button>
                      )}
                      {canDelete && (
                        <button
                          type="button"
                          disabled={busy}
                          title="永久删除并吊销该 Bot"
                          aria-label={`删除 ${bot.displayName}`}
                          onClick={() => {
                            setEditingBotId(null);
                            setConfirmDeleteBotId(isConfirmingDelete ? null : bot.userId);
                          }}
                          className="editorial-btn-chip editorial-btn-chip--danger"
                        >
                          <Trash2 size={11} />
                          删除
                        </button>
                      )}
                      {manageable && (
                        <button
                          type="button"
                          disabled={busy}
                          onClick={() =>
                            void runAction(async () => {
                              await removeGroupMembers(groupId, [bot.userId]);
                            })
                          }
                          className="editorial-btn-chip editorial-btn-chip--danger"
                        >
                          <UserMinus size={11} />
                          移出
                        </button>
                      )}
                    </div>
                  </div>

                  {isConfirmingDelete && (
                    <div
                      className="flex items-center justify-between gap-2 px-2 py-1.5 rounded-[7px] text-[11px]"
                      style={{
                        background: "var(--status-danger-bg, rgba(239, 68, 68, 0.10))",
                        color: "var(--status-danger, #dc2626)",
                      }}
                    >
                      <span className="truncate">永久吊销凭证并下线？</span>
                      <div className="flex items-center gap-1 shrink-0">
                        <AdaptiveButton
                          variant="danger"
                          glassSize="sm"
                          disabled={busy}
                          onClick={() => void handleDeleteBot(bot.userId)}
                        >
                          确认删除
                        </AdaptiveButton>
                        <AdaptiveButton
                          variant="secondary"
                          glassSize="sm"
                          onClick={() => setConfirmDeleteBotId(null)}
                        >
                          取消
                        </AdaptiveButton>
                      </div>
                    </div>
                  )}

                  {isRenaming && (
                    <div className="flex items-center gap-1.5 pt-1">
                      <AdaptiveInput
                        value={botNameInput}
                        onValueChange={setBotNameInput}
                        ariaLabel="Bot 新名称"
                        placeholder="输入新名称"
                        inputClassName="text-xs"
                        className="flex-1 min-w-0"
                      />
                      <AdaptiveButton
                        variant="primary"
                        glassSize="sm"
                        disabled={busy || !botNameInput.trim()}
                        onClick={() => void handleSaveBotName(bot.userId)}
                      >
                        保存
                      </AdaptiveButton>
                      <AdaptiveButton
                        variant="secondary"
                        glassSize="sm"
                        onClick={() => {
                          setEditingBotId(null);
                          setBotNameInput("");
                        }}
                      >
                        取消
                      </AdaptiveButton>
                    </div>
                  )}
                </div>
              );
            })}
          </div>
        </div>
      )}

      {/* 群成员列表与权限操作 */}
      <div
        className={compact ? "space-y-2" : "rounded-[12px] p-5 space-y-3"}
        style={
          compact
            ? undefined
            : {
                background: "var(--bg-canvas)",
                border: "1px solid var(--border-hairline)",
                boxShadow: "var(--shadow-subtle)",
              }
        }
      >
        <div className="flex items-center justify-between gap-2 px-0.5">
          <span className="text-xs font-semibold" style={{ color: "var(--ink-secondary)" }}>
            群成员 ({humanMembers.length})
          </span>
          <AdaptiveButton
            variant="secondary"
            glassSize="sm"
            onClick={() => setInviteOpen(true)}
          >
            <UserPlus size={12} />
            邀请成员
          </AdaptiveButton>
        </div>

        {humanMembers.length > 5 && (
          <div className="input-shell h-8 px-2.5 rounded-[8px] flex items-center gap-1.5">
            <Search size={12} style={{ color: "var(--ink-tertiary)" }} />
            <input
              value={memberSearch}
              onChange={(e) => setMemberSearch(e.target.value)}
              placeholder="筛选群成员"
              aria-label="筛选群成员"
              className="plain-input w-full text-xs"
            />
          </div>
        )}

        <div
          className={`rounded-[10px] divide-y overflow-y-auto ${compact ? "max-h-[260px]" : "max-h-[320px]"}`}
          style={{
            background: compact ? "var(--bg-canvas)" : "var(--bg-canvas-subtle)",
            border: "1px solid var(--border-hairline)",
          }}
        >
          {filteredMembers.length === 0 ? (
            <div className="px-3 py-6 text-center text-xs" style={{ color: "var(--ink-tertiary)" }}>
              {loading ? "加载群成员..." : "暂无匹配的群成员"}
            </div>
          ) : (
            filteredMembers.map((member) => {
              const isSelf = member.userId === session?.userId;
              const isMuted = member.muteEndTime > now;
              const manageable = !isSelf && canManageGroupMember(myRoleLevel, member.roleLevel);
              const canTransfer = isOwner && !isSelf && Boolean(transferGroupOwner);
              const canToggleAdmin = isOwner && !isSelf && Boolean(setGroupMemberRole);
              const hasActions = manageable || canTransfer || canToggleAdmin;
              const expanded = expandedMemberId === member.userId;

              return (
                <div
                  key={member.userId}
                  className="px-2.5 py-2"
                  style={{ borderColor: "var(--border-hairline)" }}
                >
                  <div className="flex items-center justify-between gap-2">
                    <div className="flex items-center gap-2.5 min-w-0">
                      <Avatar
                        seed={member.userId}
                        label={member.displayName || member.userId}
                        src={
                          member.avatarUrl ||
                          userAvatars?.[member.userId] ||
                          (isSelf ? session?.avatarUrl : undefined) ||
                          roster.friends.find((f) => f.userId === member.userId)?.avatarUrl
                        }
                        size="sm"
                      />
                      <div className="min-w-0">
                        <div className="flex items-center gap-1.5">
                          <span className="text-[12.5px] font-medium truncate">
                            {member.displayName}
                          </span>
                          {isSelf && (
                            <span
                              className="text-[10px] px-1 py-0.5 rounded-[4px] leading-none shrink-0"
                              style={{
                                background: "var(--bg-surface)",
                                color: "var(--ink-tertiary)",
                              }}
                            >
                              我
                            </span>
                          )}
                          {member.roleLevel === GroupMemberRole.OWNER && (
                            <span
                              className="text-[10px] px-1.5 py-0.5 rounded-[4px] leading-none font-medium shrink-0"
                              style={{
                                background: "var(--selection-bg)",
                                color: "var(--selection-ink)",
                              }}
                            >
                              群主
                            </span>
                          )}
                          {member.roleLevel === GroupMemberRole.ADMIN && (
                            <span
                              className="text-[10px] px-1.5 py-0.5 rounded-[4px] leading-none font-medium shrink-0"
                              style={{
                                background: "var(--status-ok-bg)",
                                color: "var(--status-ok)",
                              }}
                            >
                              管理员
                            </span>
                          )}
                        </div>
                        <div className="flex items-center gap-1.5 mt-0.5">
                          <span
                            className="text-[10.5px] font-mono-tabular truncate"
                            style={{ color: "var(--ink-tertiary)" }}
                          >
                            {member.userId}
                          </span>
                          {isMuted && (
                            <span
                              className="text-[10px] px-1 py-0.5 rounded-[4px] leading-none shrink-0"
                              style={{
                                background: "var(--status-warn-bg)",
                                color: "var(--status-warn)",
                              }}
                            >
                              {formatMuteRemaining(member.muteEndTime, now)}
                            </span>
                          )}
                        </div>
                      </div>
                    </div>

                    {hasActions && (
                      <button
                        type="button"
                        aria-label={`管理 ${member.displayName}`}
                        onClick={() =>
                          setExpandedMemberId((prev) => (prev === member.userId ? null : member.userId))
                        }
                        className="px-2 py-1 rounded-[7px] text-[11px] flex items-center gap-0.5 bg-transparent border-0 cursor-pointer shrink-0 transition-colors hover:bg-[var(--bg-hover)]"
                        style={{ color: "var(--ink-secondary)" }}
                      >
                        管理
                        {expanded ? <ChevronUp size={12} /> : <ChevronDown size={12} />}
                      </button>
                    )}
                  </div>

                  {/* 成员权限操作展开栏 */}
                  {expanded && hasActions && (
                    <div
                      className="mt-2 pt-2 flex flex-wrap gap-1.5"
                      style={{ borderTop: "1px dashed var(--border-hairline)" }}
                    >
                      {canToggleAdmin && (
                        <button
                          type="button"
                          disabled={busy}
                          onClick={() =>
                            void runAction(async () => {
                              const nextRole =
                                member.roleLevel === GroupMemberRole.ADMIN
                                  ? GroupMemberRole.MEMBER
                                  : GroupMemberRole.ADMIN;
                              await setGroupMemberRole!(groupId, member.userId, nextRole);
                            })
                          }
                          className="editorial-btn-chip"
                        >
                          <Shield size={11} />
                          {member.roleLevel === GroupMemberRole.ADMIN ? "取消管理员" : "设为管理员"}
                        </button>
                      )}

                      {manageable && muteGroupMember && (
                        isMuted ? (
                          <button
                            type="button"
                            disabled={busy}
                            onClick={() =>
                              void runAction(async () => {
                                await muteGroupMember(groupId, member.userId, 0);
                              })
                            }
                            className="editorial-btn-chip editorial-btn-chip--ok"
                          >
                            <Volume2 size={11} />
                            解除禁言
                          </button>
                        ) : (
                          <>
                            <button
                              type="button"
                              disabled={busy}
                              onClick={() =>
                                void runAction(async () => {
                                  await muteGroupMember(groupId, member.userId, 600);
                                })
                              }
                              className="editorial-btn-chip"
                            >
                              <MicOff size={11} />
                              禁言10分
                            </button>
                            <button
                              type="button"
                              disabled={busy}
                              onClick={() =>
                                void runAction(async () => {
                                  await muteGroupMember(groupId, member.userId, 3600);
                                })
                              }
                              className="editorial-btn-chip"
                            >
                              <MicOff size={11} />
                              禁言1小时
                            </button>
                          </>
                        )
                      )}

                      {canTransfer && (
                        confirmDanger === `transfer:${member.userId}` ? (
                          <button
                            type="button"
                            disabled={busy}
                            onClick={() =>
                              void runAction(async () => {
                                setConfirmDanger(null);
                                await transferGroupOwner!(groupId, member.userId);
                                setExpandedMemberId(null);
                              })
                            }
                            className="editorial-btn-chip editorial-btn-chip--warn"
                          >
                            确认转让给 TA
                          </button>
                        ) : (
                          <button
                            type="button"
                            disabled={busy}
                            onClick={() => setConfirmDanger(`transfer:${member.userId}`)}
                            className="editorial-btn-chip"
                          >
                            <ArrowRightLeft size={11} />
                            转让群主
                          </button>
                        )
                      )}

                      {manageable && (
                        <button
                          type="button"
                          disabled={busy}
                          onClick={() =>
                            void runAction(async () => {
                              await removeGroupMembers(groupId, [member.userId]);
                              setExpandedMemberId(null);
                            })
                          }
                          className="editorial-btn-chip editorial-btn-chip--danger"
                        >
                          <UserMinus size={11} />
                          移出群聊
                        </button>
                      )}
                    </div>
                  )}
                </div>
              );
            })
          )}
        </div>
      </div>

      {/* 底部退出 / 解散区（严格按群主权限区分） */}
      {detail && (
      <div
        className={
          compact
            ? "space-y-2 pt-3"
            : "rounded-[12px] px-5 py-4"
        }
        style={
          compact
            ? { borderTop: "1px solid var(--border-hairline)" }
            : {
                background: "var(--bg-canvas)",
                border: "1px solid var(--border-hairline)",
                boxShadow: "var(--shadow-subtle)",
              }
        }
      >
        {isOwner ? (
          confirmDanger === "dismiss" ? (
            <div
              className="rounded-[12px] p-2.5 space-y-2"
              style={{
                background: "var(--status-danger-bg)",
                border: "1px solid var(--btn-danger-border)",
              }}
            >
              <p className="text-xs m-0 font-medium" style={{ color: "var(--status-danger)" }}>
                确认解散「{effectiveName}」？所有成员将收到解散通知且不可恢复。
              </p>
              <div className="flex gap-2">
                <AdaptiveButton
                  variant="secondary"
                  glassSize="sm"
                  className="flex-1"
                  onClick={() => setConfirmDanger(null)}
                >
                  取消
                </AdaptiveButton>
                <AdaptiveButton
                  variant="danger"
                  glassSize="sm"
                  className="flex-1"
                  disabled={busy}
                  onClick={() =>
                    void runAction(async () => {
                      setConfirmDanger(null);
                      await dismissGroup(groupId);
                      onGroupExited?.();
                    }, false)
                  }
                >
                  确认解散
                </AdaptiveButton>
              </div>
            </div>
          ) : compact ? (
            <div className="space-y-1.5">
              <AdaptiveButton
                variant="danger"
                glassSize="md"
                className="w-full"
                onClick={() => setConfirmDanger("dismiss")}
              >
                <Trash2 size={14} />
                解散群聊
              </AdaptiveButton>
              <p className="text-[11px] m-0 text-center" style={{ color: "var(--ink-tertiary)" }}>
                仅群主可解散群聊；如需退群请先转让群主
              </p>
            </div>
          ) : (
            <div className="flex items-center justify-between gap-4">
              <div>
                <div className="text-[13px] font-medium" style={{ color: "var(--ink-primary)" }}>
                  解散群聊
                </div>
                <div className="text-[11.5px] mt-0.5" style={{ color: "var(--ink-tertiary)" }}>
                  仅群主可解散群聊；若需本人退群请先将群主转让给其他成员
                </div>
              </div>
              <AdaptiveButton
                variant="danger"
                glassSize="md"
                className="shrink-0"
                onClick={() => setConfirmDanger("dismiss")}
              >
                <Trash2 size={14} />
                解散群聊
              </AdaptiveButton>
            </div>
          )
        ) : leaveGroup ? (
          confirmDanger === "leave" ? (
            <div
              className="rounded-[12px] p-2.5 space-y-2"
              style={{
                background: "var(--status-danger-bg)",
                border: "1px solid var(--btn-danger-border)",
              }}
            >
              <p className="text-xs m-0 font-medium" style={{ color: "var(--status-danger)" }}>
                确认退出群聊「{effectiveName}」？
              </p>
              <div className="flex gap-2">
                <AdaptiveButton
                  variant="secondary"
                  glassSize="sm"
                  className="flex-1"
                  onClick={() => setConfirmDanger(null)}
                >
                  取消
                </AdaptiveButton>
                <AdaptiveButton
                  variant="danger"
                  glassSize="sm"
                  className="flex-1"
                  disabled={busy}
                  onClick={() =>
                    void runAction(async () => {
                      setConfirmDanger(null);
                      await leaveGroup(groupId);
                      onGroupExited?.();
                    }, false)
                  }
                >
                  确认退出
                </AdaptiveButton>
              </div>
            </div>
          ) : compact ? (
            <AdaptiveButton
              variant="danger"
              glassSize="md"
              className="w-full"
              onClick={() => setConfirmDanger("leave")}
            >
              <LogOut size={14} />
              退出群聊
            </AdaptiveButton>
          ) : (
            <div className="flex items-center justify-between gap-4">
              <div>
                <div className="text-[13px] font-medium" style={{ color: "var(--ink-primary)" }}>
                  退出群聊
                </div>
                <div className="text-[11.5px] mt-0.5" style={{ color: "var(--ink-tertiary)" }}>
                  退出后将不再接收该群聊的新消息
                </div>
              </div>
              <AdaptiveButton
                variant="danger"
                glassSize="md"
                className="shrink-0"
                onClick={() => setConfirmDanger("leave")}
              >
                <LogOut size={14} />
                退出群聊
              </AdaptiveButton>
            </div>
          )
        ) : null}
      </div>
      )}

      <InviteGroupMembersModal
        open={inviteOpen}
        groupId={groupId}
        groupName={effectiveName}
        existingMemberIds={existingMemberIds}
        onClose={() => setInviteOpen(false)}
        onInvited={() => void loadGroupState()}
      />
    </div>
  );
}
