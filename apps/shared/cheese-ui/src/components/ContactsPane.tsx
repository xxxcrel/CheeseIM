import { useMemo, useState } from "react";
import {
  Bell,
  Check,
  ChevronRight,
  MessageSquare,
  RefreshCw,
  Search,
  ShieldBan,
  Trash2,
  UserMinus,
  UserPlus,
  Users,
  UsersRound,
  X,
} from "lucide-react";
import { useIMStore } from "../context/IMStoreContext";
import { FriendRequestStatus, type FriendRecord, type GroupRecord } from "../types/im";
import { Avatar } from "./ui/Avatar";
import {
  AdaptiveButton,
  AdaptiveButtonGroup,
  AdaptiveInput,
  AdaptiveSegmentedControl,
  useLiquidGlassEnabled,
} from "./ui/glass/AdaptiveControls";

type RosterTab = "friends" | "groups";

type DetailSelection =
  | { kind: "none" }
  | { kind: "requests" }
  | { kind: "blacklist" }
  | { kind: "friend"; userId: string }
  | { kind: "group"; groupId: string };

export function ContactsPane() {
  const roster = useIMStore((s) => s.roster);
  const blacklist = useIMStore((s) => s.blacklist);
  const refreshRoster = useIMStore((s) => s.refreshRoster);
  const openDirectChat = useIMStore((s) => s.openDirectChat);
  const openGroupChat = useIMStore((s) => s.openGroupChat);
  const acceptFriendRequest = useIMStore((s) => s.acceptFriendRequest);
  const rejectFriendRequest = useIMStore((s) => s.rejectFriendRequest);
  const cancelFriendRequest = useIMStore((s) => s.cancelFriendRequest);
  const blockUser = useIMStore((s) => s.blockUser);
  const unblockUser = useIMStore((s) => s.unblockUser);
  const addGroupMembers = useIMStore((s) => s.addGroupMembers);
  const removeGroupMembers = useIMStore((s) => s.removeGroupMembers);
  const dismissGroup = useIMStore((s) => s.dismissGroup);
  const setAddFriendOpen = useIMStore((s) => s.setAddFriendOpen);
  const setCreateGroupOpen = useIMStore((s) => s.setCreateGroupOpen);
  const liquidGlass = useLiquidGlassEnabled();

  const [tab, setTab] = useState<RosterTab>("friends");
  const [filterText, setFilterText] = useState("");
  const [selection, setSelection] = useState<DetailSelection>({ kind: "none" });
  const [memberInput, setMemberInput] = useState("");
  const [memberBusy, setMemberBusy] = useState(false);
  const [confirmDanger, setConfirmDanger] = useState(false);

  const pendingIncomingCount = useMemo(
    () => roster.incomingRequests.filter((r) => r.status === FriendRequestStatus.PENDING).length,
    [roster.incomingRequests],
  );

  const keyword = filterText.trim().toLowerCase();

  const filteredFriends = useMemo(() => {
    if (!keyword) return roster.friends;
    return roster.friends.filter(
      (f) =>
        f.userId.toLowerCase().includes(keyword) ||
        (f.displayName || "").toLowerCase().includes(keyword),
    );
  }, [roster.friends, keyword]);

  const filteredGroups = useMemo(() => {
    if (!keyword) return roster.groups;
    return roster.groups.filter(
      (g) =>
        g.groupId.toLowerCase().includes(keyword) ||
        (g.groupName || "").toLowerCase().includes(keyword),
    );
  }, [roster.groups, keyword]);

  const selectedFriend: FriendRecord | null =
    selection.kind === "friend"
      ? (roster.friends.find((f) => f.userId === selection.userId) ?? null)
      : null;

  const selectedGroup: GroupRecord | null =
    selection.kind === "group"
      ? (roster.groups.find((g) => g.groupId === selection.groupId) ?? null)
      : null;

  const handleGroupMemberOp = async (groupId: string, mode: "add" | "remove") => {
    const ids = memberInput
      .split(/[\s,，]+/)
      .map((s) => s.trim())
      .filter(Boolean);
    if (ids.length === 0) return;
    setMemberBusy(true);
    try {
      if (mode === "add") {
        await addGroupMembers(groupId, ids);
      } else {
        await removeGroupMembers(groupId, ids);
      }
      setMemberInput("");
    } finally {
      setMemberBusy(false);
    }
  };

  return (
    <div className="flex-1 min-w-0 h-full flex">
      {/* 左侧 QQ 风格通讯录目录（300px，与会话列表同宽） */}
      <section
        aria-label="通讯录列表"
        className="w-[300px] shrink-0 h-full flex flex-col"
        style={{
          background: "var(--bg-sidebar)",
          borderRight: "1px solid var(--border-hairline)",
        }}
      >
        {/* 顶部搜索 + 加好友 / 建群 */}
        <div
          className="h-[60px] px-3.5 shrink-0 flex items-center wails-drag"
          style={{ borderBottom: "1px solid var(--border-hairline)" }}
        >
          <div className="flex items-center gap-2 w-full">
            {liquidGlass ? (
              <>
                <AdaptiveInput
                  value={filterText}
                  onValueChange={setFilterText}
                  placeholder="搜索好友 / 群聊"
                  ariaLabel="搜索好友或群聊"
                  size="md"
                  start={<Search size={14} style={{ color: "var(--ink-tertiary)" }} />}
                  className="flex-1 min-w-0"
                  glassClassName="!bg-white dark:!bg-[#1b2030]"
                />
                <AdaptiveButtonGroup
                  ariaLabel="添加好友与创建群聊"
                  glassSize="md"
                  items={[
                    {
                      key: "add-friend",
                      ariaLabel: "添加好友",
                      title: "添加好友",
                      icon: <UserPlus size={15} />,
                      onClick: () => setAddFriendOpen(true),
                    },
                    {
                      key: "create-group",
                      ariaLabel: "创建群聊",
                      title: "创建群聊",
                      icon: <UsersRound size={15} />,
                      onClick: () => setCreateGroupOpen(true),
                    },
                  ]}
                />
              </>
            ) : (
              <>
                <div className="input-shell flex-1 h-9 px-2.5 rounded-[9px] flex items-center gap-2">
                  <Search size={14} style={{ color: "var(--ink-tertiary)" }} />
                  <input
                    aria-label="搜索好友或群聊"
                    value={filterText}
                    onChange={(e) => setFilterText(e.target.value)}
                    placeholder="搜索好友 / 群聊"
                    className="plain-input w-full text-[13px]"
                  />
                  {filterText && (
                    <button
                      type="button"
                      aria-label="清空搜索"
                      onClick={() => setFilterText("")}
                      className="p-0.5 bg-transparent border-0 cursor-pointer"
                      style={{ color: "var(--ink-tertiary)" }}
                    >
                      <X size={13} />
                    </button>
                  )}
                </div>

                <button
                  type="button"
                  onClick={() => setAddFriendOpen(true)}
                  aria-label="添加好友"
                  title="添加好友"
                  className="editorial-icon-btn h-9 w-9 shrink-0"
                  style={{
                    background: "var(--bg-canvas)",
                    border: "1px solid var(--border-hairline)",
                  }}
                >
                  <UserPlus size={15} />
                </button>

                <button
                  type="button"
                  onClick={() => setCreateGroupOpen(true)}
                  aria-label="创建群聊"
                  title="创建群聊"
                  className="editorial-icon-btn h-9 w-9 shrink-0"
                  style={{
                    background: "var(--bg-canvas)",
                    border: "1px solid var(--border-hairline)",
                  }}
                >
                  <UsersRound size={15} />
                </button>
              </>
            )}
          </div>
        </div>

        {/* 通知与黑名单快捷入口 */}
        <div
          className="px-2 py-2 space-y-0.5 shrink-0"
          style={{ borderBottom: "1px solid var(--border-hairline)" }}
        >
          <button
            type="button"
            onClick={() => {
              setConfirmDanger(false);
              setSelection({ kind: "requests" });
            }}
            className={`w-full px-3 py-2.5 rounded-[10px] flex items-center justify-between gap-2 cursor-pointer text-left transition-all ${
              selection.kind === "requests" ? "conv-item-active" : "conv-item-idle"
            }`}
          >
            <span className="flex items-center gap-2.5 min-w-0">
              <span
                className="w-8 h-8 rounded-[9px] flex items-center justify-center shrink-0"
                style={{ background: "var(--status-warn-bg)", color: "var(--status-warn)" }}
              >
                <Bell size={15} />
              </span>
              <span className="text-[13.5px] font-medium" style={{ color: "var(--ink-primary)" }}>
                好友通知
              </span>
            </span>
            <span className="flex items-center gap-1.5 shrink-0">
              {pendingIncomingCount > 0 && (
                <span
                  className="min-w-[18px] h-[18px] px-1.5 rounded-full text-[11px] font-semibold flex items-center justify-center tabular-nums"
                  style={{ background: "var(--accent)", color: "var(--ink-on-accent)" }}
                >
                  {pendingIncomingCount}
                </span>
              )}
              <ChevronRight size={14} style={{ color: "var(--ink-tertiary)" }} />
            </span>
          </button>

          <button
            type="button"
            onClick={() => {
              setConfirmDanger(false);
              setSelection({ kind: "blacklist" });
            }}
            className={`w-full px-3 py-2.5 rounded-[10px] flex items-center justify-between gap-2 cursor-pointer text-left transition-all ${
              selection.kind === "blacklist" ? "conv-item-active" : "conv-item-idle"
            }`}
          >
            <span className="flex items-center gap-2.5 min-w-0">
              <span
                className="w-8 h-8 rounded-[9px] flex items-center justify-center shrink-0"
                style={{ background: "var(--bg-surface)", color: "var(--ink-secondary)" }}
              >
                <ShieldBan size={15} />
              </span>
              <span className="text-[13.5px] font-medium" style={{ color: "var(--ink-primary)" }}>
                黑名单
              </span>
            </span>
            <span className="flex items-center gap-1.5 shrink-0">
              {blacklist.length > 0 && (
                <span className="text-xs font-mono-tabular" style={{ color: "var(--ink-tertiary)" }}>
                  {blacklist.length}
                </span>
              )}
              <ChevronRight size={14} style={{ color: "var(--ink-tertiary)" }} />
            </span>
          </button>
        </div>

        {/* QQ 风格 好友 / 群聊 切换 Tab（等宽二等分居中） */}
        <div className="px-3 pt-2.5 pb-2 shrink-0 flex items-center gap-1.5">
          <AdaptiveSegmentedControl<RosterTab>
            ariaLabel="通讯录分类"
            roleMode="tablist"
            fullWidth
            size="sm"
            value={tab}
            onValueChange={setTab}
            className="flex-1"
            options={[
              { value: "friends", label: `好友 (${roster.friends.length})` },
              { value: "groups", label: `群聊 (${roster.groups.length})` },
            ]}
          />
          <AdaptiveButton
            variant="subtle"
            glassSize="sm"
            glassIconOnly
            aria-label="刷新通讯录"
            title="刷新通讯录"
            onClick={() => void refreshRoster()}
            className="shrink-0"
            plainClassName="h-8 w-8"
          >
            <RefreshCw size={14} />
          </AdaptiveButton>
        </div>

        {/* 好友 / 群聊 列表区 */}
        <div className="flex-1 overflow-y-auto px-2 pb-2 space-y-0.5">
          {tab === "friends" ? (
            filteredFriends.length === 0 ? (
              <div className="px-4 py-12 text-center space-y-2">
                <p className="text-[13px] font-medium m-0" style={{ color: "var(--ink-secondary)" }}>
                  {keyword ? "未找到匹配好友" : "暂无好友"}
                </p>
                {!keyword && (
                  <AdaptiveButton
                    variant="secondary"
                    glassSize="sm"
                    plainClassName="text-xs"
                    onClick={() => setAddFriendOpen(true)}
                  >
                    <UserPlus size={13} />
                    添加好友
                  </AdaptiveButton>
                )}
              </div>
            ) : (
              filteredFriends.map((f) => {
                const active = selection.kind === "friend" && selection.userId === f.userId;
                return (
                  <button
                    key={f.userId}
                    type="button"
                    onClick={() => {
                      setConfirmDanger(false);
                      setSelection({ kind: "friend", userId: f.userId });
                    }}
                    onDoubleClick={() => void openDirectChat(f.userId, f.displayName || f.userId)}
                    className={`w-full px-3 py-2.5 rounded-[10px] flex items-center gap-3 text-left cursor-pointer transition-all ${
                      active ? "conv-item-active" : "conv-item-idle"
                    }`}
                  >
                    <Avatar seed={f.userId} label={f.displayName || f.userId} size="lg" />
                    <div className="min-w-0 flex-1">
                      <div
                        className="text-[13.5px] font-medium truncate"
                        style={{ color: "var(--ink-primary)" }}
                      >
                        {f.displayName || f.userId}
                      </div>
                      <div
                        className="text-[11.5px] font-mono-tabular truncate"
                        style={{ color: "var(--ink-tertiary)" }}
                      >
                        {f.userId}
                      </div>
                    </div>
                  </button>
                );
              })
            )
          ) : filteredGroups.length === 0 ? (
            <div className="px-4 py-12 text-center space-y-2">
              <p className="text-[13px] font-medium m-0" style={{ color: "var(--ink-secondary)" }}>
                {keyword ? "未找到匹配群聊" : "暂未加入群聊"}
              </p>
              {!keyword && (
                <AdaptiveButton
                  variant="secondary"
                  glassSize="sm"
                  plainClassName="text-xs"
                  onClick={() => setCreateGroupOpen(true)}
                >
                  <UsersRound size={13} />
                  创建群聊
                </AdaptiveButton>
              )}
            </div>
          ) : (
            filteredGroups.map((g) => {
              const active = selection.kind === "group" && selection.groupId === g.groupId;
              return (
                <button
                  key={g.groupId}
                  type="button"
                  onClick={() => {
                    setConfirmDanger(false);
                    setMemberInput("");
                    setSelection({ kind: "group", groupId: g.groupId });
                  }}
                  onDoubleClick={() => void openGroupChat(g.groupId, g.groupName)}
                  className={`w-full px-3 py-2.5 rounded-[10px] flex items-center gap-3 text-left cursor-pointer transition-all ${
                    active ? "conv-item-active" : "conv-item-idle"
                  }`}
                >
                  <Avatar seed={g.groupId} label={g.groupName} kind="group" size="lg" />
                  <div className="min-w-0 flex-1">
                    <div
                      className="text-[13.5px] font-medium truncate"
                      style={{ color: "var(--ink-primary)" }}
                    >
                      {g.groupName}
                    </div>
                    <div
                      className="text-[11.5px] font-mono-tabular truncate"
                      style={{ color: "var(--ink-tertiary)" }}
                    >
                      {g.groupId}
                    </div>
                  </div>
                </button>
              );
            })
          )}
        </div>
      </section>

      {/* 右侧详情与通知区 */}
      <main
        className="flex-1 min-w-0 h-full overflow-y-auto"
        style={{ background: "var(--bg-canvas-subtle)" }}
      >
        {/* 1. 好友通知视图 */}
        {selection.kind === "requests" && (
          <div className="max-w-2xl mx-auto p-6 space-y-6">
            <div className="flex items-center justify-between">
              <h1 className="text-[16px] font-semibold m-0">好友通知</h1>
              <AdaptiveButton
                variant="primary"
                glassSize="md"
                plainClassName="text-xs"
                onClick={() => setAddFriendOpen(true)}
              >
                <UserPlus size={14} />
                添加好友
              </AdaptiveButton>
            </div>

            <section className="space-y-2.5">
              <h2 className="text-xs font-semibold m-0" style={{ color: "var(--ink-secondary)" }}>
                收到的申请 ({roster.incomingRequests.length})
              </h2>
              {roster.incomingRequests.length === 0 ? (
                <div
                  className="rounded-[12px] p-8 text-center text-xs"
                  style={{
                    background: "var(--bg-canvas)",
                    border: "1px solid var(--border-hairline)",
                    color: "var(--ink-tertiary)",
                  }}
                >
                  暂无收到的好友申请
                </div>
              ) : (
                <div
                  className="rounded-[12px] divide-y overflow-hidden"
                  style={{
                    background: "var(--bg-canvas)",
                    border: "1px solid var(--border-hairline)",
                    boxShadow: "var(--shadow-subtle)",
                  }}
                >
                  {roster.incomingRequests.map((req) => (
                      <div
                        key={`in-${req.fromUserId}-${req.createTime}`}
                        className="px-4 py-3.5 flex items-center justify-between gap-3"
                        style={{ borderColor: "var(--border-hairline)" }}
                      >
                        <div className="flex items-center gap-3 min-w-0">
                          <Avatar seed={req.fromUserId} label={req.fromUserId} size="lg" className="w-10 h-10" />
                          <div className="min-w-0">
                            <div className="text-[13.5px] font-semibold font-mono-tabular truncate">
                              {req.fromUserId}
                            </div>
                            <div
                              className="text-xs truncate mt-0.5"
                              style={{ color: "var(--ink-secondary)" }}
                            >
                              {req.requestMessage || "请求添加你为好友"}
                            </div>
                          </div>
                        </div>
                        {req.status === FriendRequestStatus.PENDING ? (
                          <div className="flex items-center gap-2 shrink-0">
                            <AdaptiveButton
                              variant="primary"
                              glassSize="sm"
                              plainClassName="text-xs py-1.5 px-3"
                              onClick={() => void acceptFriendRequest(req.fromUserId)}
                            >
                              <Check size={13} />
                              同意
                            </AdaptiveButton>
                            <AdaptiveButton
                              variant="secondary"
                              glassSize="sm"
                              plainClassName="text-xs py-1.5 px-3"
                              onClick={() => void rejectFriendRequest(req.fromUserId)}
                            >
                              <X size={13} />
                              拒绝
                            </AdaptiveButton>
                          </div>
                        ) : (
                          <span className="text-xs shrink-0" style={{ color: "var(--ink-tertiary)" }}>
                            {req.status === FriendRequestStatus.ACCEPTED ? "已同意" : "已拒绝"}
                          </span>
                        )}
                      </div>
                    ))}
                </div>
              )}
            </section>

            {roster.outgoingRequests.length > 0 && (
              <section className="space-y-2.5">
                <h2 className="text-xs font-semibold m-0" style={{ color: "var(--ink-secondary)" }}>
                  我发出的申请 ({roster.outgoingRequests.length})
                </h2>
                <div
                  className="rounded-[12px] divide-y overflow-hidden"
                  style={{
                    background: "var(--bg-canvas)",
                    border: "1px solid var(--border-hairline)",
                    boxShadow: "var(--shadow-subtle)",
                  }}
                >
                  {roster.outgoingRequests.map((req) => (
                      <div
                        key={`out-${req.toUserId}-${req.createTime}`}
                        className="px-4 py-3.5 flex items-center justify-between gap-3"
                        style={{ borderColor: "var(--border-hairline)" }}
                      >
                        <div className="flex items-center gap-3 min-w-0">
                          <Avatar seed={req.toUserId} label={req.toUserId} size="lg" className="w-10 h-10" />
                          <div className="min-w-0">
                            <div className="text-[13.5px] font-semibold font-mono-tabular truncate">
                              {req.toUserId}
                            </div>
                            <div
                              className="text-xs truncate mt-0.5"
                              style={{ color: "var(--ink-secondary)" }}
                            >
                              {req.requestMessage || "等待对方验证"}
                            </div>
                          </div>
                        </div>
                        {req.status === FriendRequestStatus.PENDING ? (
                          <AdaptiveButton
                            variant="secondary"
                            glassSize="sm"
                            className="shrink-0"
                            plainClassName="text-xs py-1.5"
                            onClick={() => void cancelFriendRequest(req.toUserId)}
                          >
                            撤回申请
                          </AdaptiveButton>
                        ) : (
                          <span className="text-xs shrink-0" style={{ color: "var(--ink-tertiary)" }}>
                            {req.status === FriendRequestStatus.ACCEPTED ? "已通过" : "已拒绝"}
                          </span>
                        )}
                      </div>
                    ))}
                </div>
              </section>
            )}
          </div>
        )}

        {/* 2. 黑名单视图 */}
        {selection.kind === "blacklist" && (
          <div className="max-w-2xl mx-auto p-6 space-y-5">
            <h1 className="text-[16px] font-semibold m-0">
              黑名单{blacklist.length > 0 ? ` (${blacklist.length})` : ""}
            </h1>
            {blacklist.length === 0 ? (
              <div
                className="rounded-[12px] p-10 text-center text-xs"
                style={{
                  background: "var(--bg-canvas)",
                  border: "1px solid var(--border-hairline)",
                  color: "var(--ink-tertiary)",
                }}
              >
                黑名单为空
              </div>
            ) : (
              <div
                className="rounded-[12px] divide-y overflow-hidden"
                style={{
                  background: "var(--bg-canvas)",
                  border: "1px solid var(--border-hairline)",
                  boxShadow: "var(--shadow-subtle)",
                }}
              >
                {blacklist.map((uid) => (
                    <div
                      key={uid}
                      className="px-4 py-3 flex items-center justify-between gap-3"
                      style={{ borderColor: "var(--border-hairline)" }}
                    >
                      <div className="flex items-center gap-3 min-w-0">
                        <Avatar seed={uid} label={uid} size="lg" />
                        <span className="text-[13.5px] font-mono-tabular truncate">{uid}</span>
                      </div>
                      <AdaptiveButton
                        variant="secondary"
                        glassSize="sm"
                        plainClassName="text-xs py-1.5"
                        onClick={() => void unblockUser(uid)}
                      >
                        移出黑名单
                      </AdaptiveButton>
                    </div>
                  ))}
              </div>
            )}
          </div>
        )}

        {/* 3. QQ 风格好友名片详情 */}
        {selection.kind === "friend" && selectedFriend && (
          <div className="h-full flex items-center justify-center p-6">
                <div
                  className="w-full max-w-[400px] rounded-[16px] p-7 space-y-6"
                  style={{
                    background: "var(--bg-canvas)",
                    border: "1px solid var(--border-hairline)",
                    boxShadow: "var(--shadow-floating)",
                  }}
                >
                  <div className="flex items-center gap-4">
                    <Avatar
                      seed={selectedFriend.userId}
                      label={selectedFriend.displayName || selectedFriend.userId}
                      size="xl"
                      className="w-16 h-16 text-xl"
                    />
                    <div className="min-w-0">
                      <h2 className="text-[18px] font-semibold m-0 truncate">
                        {selectedFriend.displayName || selectedFriend.userId}
                      </h2>
                      <p
                        className="text-xs font-mono-tabular mt-1 m-0"
                        style={{ color: "var(--ink-secondary)" }}
                      >
                        ID: {selectedFriend.userId}
                      </p>
                    </div>
                  </div>

                  <div
                    className="pt-4 space-y-2.5 text-xs"
                    style={{ borderTop: "1px solid var(--border-hairline)" }}
                  >
                    <div className="flex items-center justify-between">
                      <span style={{ color: "var(--ink-tertiary)" }}>关系状态</span>
                      <span className="font-medium" style={{ color: "var(--status-ok)" }}>
                        互为好友
                      </span>
                    </div>
                    <div className="flex items-center justify-between">
                      <span style={{ color: "var(--ink-tertiary)" }}>账号标识</span>
                      <span className="font-mono-tabular">{selectedFriend.userId}</span>
                    </div>
                  </div>

                  <div className="space-y-2.5 pt-2">
                    <AdaptiveButton
                      variant="primary"
                      glassSize="md"
                      className="w-full"
                      plainClassName="py-2.5"
                      onClick={() =>
                        void openDirectChat(
                          selectedFriend.userId,
                          selectedFriend.displayName || selectedFriend.userId,
                        )
                      }
                    >
                      <MessageSquare size={15} />
                      发消息
                    </AdaptiveButton>

                    {confirmDanger ? (
                      <div className="flex items-center gap-3">
                        <AdaptiveButton
                          variant="secondary"
                          glassSize="md"
                          className="flex-1"
                          plainClassName="text-xs"
                          onClick={() => setConfirmDanger(false)}
                        >
                          取消
                        </AdaptiveButton>
                        <AdaptiveButton
                          variant="danger"
                          glassSize="md"
                          className="flex-1"
                          plainClassName="text-xs"
                          onClick={() => {
                            setConfirmDanger(false);
                            void blockUser(selectedFriend.userId);
                          }}
                        >
                          确认拉黑
                        </AdaptiveButton>
                      </div>
                    ) : (
                      <AdaptiveButton
                        variant="secondary"
                        glassSize="md"
                        className="w-full"
                        plainClassName="text-xs"
                        onClick={() => setConfirmDanger(true)}
                      >
                        <ShieldBan size={14} />
                        加入黑名单
                      </AdaptiveButton>
                    )}
                  </div>
                </div>
          </div>
        )}

        {/* 4. QQ 风格群聊资料与成员管理 */}
        {selection.kind === "group" && selectedGroup && (
          <div className="h-full flex items-center justify-center p-6">
                <div
                  className="w-full max-w-[440px] rounded-[16px] p-7 space-y-5"
                  style={{
                    background: "var(--bg-canvas)",
                    border: "1px solid var(--border-hairline)",
                    boxShadow: "var(--shadow-floating)",
                  }}
                >
                  <div className="flex items-center gap-4">
                    <Avatar
                      seed={selectedGroup.groupId}
                      label={selectedGroup.groupName}
                      kind="group"
                      size="xl"
                      className="w-16 h-16"
                    />
                    <div className="min-w-0">
                      <h2 className="text-[18px] font-semibold m-0 truncate">
                        {selectedGroup.groupName}
                      </h2>
                      <p
                        className="text-xs font-mono-tabular mt-1 m-0"
                        style={{ color: "var(--ink-secondary)" }}
                      >
                        Group ID: {selectedGroup.groupId}
                      </p>
                    </div>
                  </div>

                  <AdaptiveButton
                    variant="primary"
                    glassSize="md"
                    className="w-full"
                    plainClassName="py-2.5"
                    onClick={() =>
                      void openGroupChat(selectedGroup.groupId, selectedGroup.groupName)
                    }
                  >
                    <MessageSquare size={15} />
                    进入群聊
                  </AdaptiveButton>

                  <div
                    className="pt-4 space-y-2.5"
                    style={{ borderTop: "1px solid var(--border-hairline)" }}
                  >
                    <div className="text-xs font-semibold" style={{ color: "var(--ink-secondary)" }}>
                      群成员管理
                    </div>
                    <AdaptiveInput
                      ariaLabel="群成员 User ID"
                      value={memberInput}
                      onValueChange={setMemberInput}
                      placeholder="输入 User ID，多个用逗号分隔"
                      inputClassName="font-mono-tabular text-xs"
                    />
                    <div className="grid grid-cols-2 gap-2.5">
                      <AdaptiveButton
                        variant="secondary"
                        glassSize="md"
                        plainClassName="text-xs"
                        disabled={memberBusy || !memberInput.trim()}
                        onClick={() => void handleGroupMemberOp(selectedGroup.groupId, "add")}
                      >
                        <UserPlus size={14} />
                        邀请成员
                      </AdaptiveButton>
                      <AdaptiveButton
                        variant="secondary"
                        glassSize="md"
                        plainClassName="text-xs"
                        disabled={memberBusy || !memberInput.trim()}
                        onClick={() => void handleGroupMemberOp(selectedGroup.groupId, "remove")}
                      >
                        <UserMinus size={14} />
                        移除成员
                      </AdaptiveButton>
                    </div>
                  </div>

                  <div className="pt-2">
                    {confirmDanger ? (
                      <div className="flex items-center gap-3">
                        <AdaptiveButton
                          variant="secondary"
                          glassSize="md"
                          className="flex-1"
                          plainClassName="text-xs"
                          onClick={() => setConfirmDanger(false)}
                        >
                          取消
                        </AdaptiveButton>
                        <AdaptiveButton
                          variant="danger"
                          glassSize="md"
                          className="flex-1"
                          plainClassName="text-xs"
                          onClick={() => {
                            setConfirmDanger(false);
                            setSelection({ kind: "none" });
                            void dismissGroup(selectedGroup.groupId);
                          }}
                        >
                          确认解散群聊
                        </AdaptiveButton>
                      </div>
                    ) : (
                      <AdaptiveButton
                        variant="danger"
                        glassSize="md"
                        className="w-full"
                        plainClassName="text-xs"
                        onClick={() => setConfirmDanger(true)}
                      >
                        <Trash2 size={14} />
                        解散群聊
                      </AdaptiveButton>
                    )}
                  </div>
                </div>
          </div>
        )}

        {/* 5. 默认空态引导 */}
        {(selection.kind === "none" ||
          (selection.kind === "friend" && !selectedFriend) ||
          (selection.kind === "group" && !selectedGroup)) && (
          <div className="h-full flex flex-col items-center justify-center p-8 text-center">
            <div
              className="w-12 h-12 rounded-[12px] flex items-center justify-center mb-3.5"
              style={{
                background: "var(--bg-surface)",
                color: "var(--ink-secondary)",
                border: "1px solid var(--border-hairline)",
              }}
            >
              <Users size={22} strokeWidth={1.75} />
            </div>
            <p className="text-[14.5px] font-semibold m-0" style={{ color: "var(--ink-primary)" }}>
              通讯录
            </p>
            <div className="flex items-center gap-3 mt-4">
              <AdaptiveButton
                variant="primary"
                glassSize="md"
                plainClassName="text-xs"
                onClick={() => setAddFriendOpen(true)}
              >
                <UserPlus size={14} />
                添加好友
              </AdaptiveButton>
              <AdaptiveButton
                variant="secondary"
                glassSize="md"
                plainClassName="text-xs"
                onClick={() => setCreateGroupOpen(true)}
              >
                <UsersRound size={14} />
                创建群聊
              </AdaptiveButton>
            </div>
          </div>
        )}
      </main>
    </div>
  );
}
