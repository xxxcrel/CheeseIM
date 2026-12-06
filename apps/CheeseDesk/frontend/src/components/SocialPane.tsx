import React, { useMemo, useState } from "react";
import {
  Ban,
  Check,
  MessageCircle,
  Plus,
  RefreshCw,
  Search,
  ShieldCheck,
  UserPlus,
  Users,
  X,
} from "lucide-react";
import { RosterService } from "../../bindings/github.com/cheeseim/cheesedesk/internal/service";
import { avatarGradient, directConversationId, useDeskStore } from "../stores/deskStore";

type ContactSubTab = "friends" | "requests" | "blacklist";

export const SocialPane: React.FC<{ mode: "contacts" | "groups" }> = ({ mode }) => {
  const userId = useDeskStore((s) => s.userId);
  const roster = useDeskStore((s) => s.roster);
  const blacklist = useDeskStore((s) => s.blacklist);
  const selectConversation = useDeskStore((s) => s.selectConversation);
  const refreshRoster = useDeskStore((s) => s.refreshRoster);
  const blockUser = useDeskStore((s) => s.blockUser);
  const unblockUser = useDeskStore((s) => s.unblockUser);
  const setCreateGroupOpen = useDeskStore((s) => s.setCreateGroupOpen);
  const setToast = useDeskStore((s) => s.setToast);

  const [subTab, setSubTab] = useState<ContactSubTab>("friends");
  const [keyword, setKeyword] = useState("");
  const [friendId, setFriendId] = useState("");
  const [friendMsg, setFriendMsg] = useState("");
  const [blockInput, setBlockInput] = useState("");
  const [busy, setBusy] = useState(false);

  const friends = roster.friends ?? [];
  const incoming = roster.incomingRequests ?? [];
  const outgoing = roster.outgoingRequests ?? [];
  const groups = roster.groups ?? [];

  const q = keyword.trim().toLowerCase();
  const filteredFriends = useMemo(
    () =>
      !q
        ? friends
        : friends.filter(
            (f) =>
              (f.DisplayName || "").toLowerCase().includes(q) ||
              f.UserID.toLowerCase().includes(q),
          ),
    [friends, q],
  );
  const filteredGroups = useMemo(
    () =>
      !q
        ? groups
        : groups.filter(
            (g) =>
              (g.GroupName || "").toLowerCase().includes(q) ||
              g.GroupID.toLowerCase().includes(q),
          ),
    [groups, q],
  );

  const handleAddFriend = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!friendId.trim()) return;
    setBusy(true);
    try {
      await RosterService.AddFriend(friendId.trim(), friendMsg.trim());
      setFriendId("");
      setFriendMsg("");
      setToast({ kind: "info", text: "好友申请已发送" });
    } catch (err) {
      setToast({ kind: "error", text: String(err) });
    } finally {
      setBusy(false);
    }
  };

  const handleAction = async (fn: () => Promise<void>, successText: string) => {
    try {
      await fn();
      setToast({ kind: "info", text: successText });
    } catch (err) {
      setToast({ kind: "error", text: String(err) });
    }
  };

  return (
    <div className="flex-1 min-w-0 flex overflow-hidden">
      <div className="flex-1 min-w-0 rounded-[22px] lg-panel-content overflow-y-auto p-5 space-y-5">
        <div className="flex items-center justify-between gap-4 flex-wrap">
          <div>
            <h2 className="text-[15px] font-semibold tracking-tight lg-text-1">
              {mode === "contacts" ? "联系人与社交关系" : "我的群组"}
            </h2>
            <p className="text-xs lg-text-3 mt-0.5">
              {mode === "contacts"
                ? "支持好友申请、双向好友列表与黑名单管理"
                : "点击群组卡片进入群聊，或一键发起新群聊"}
            </p>
          </div>
          <div className="flex items-center gap-2">
            <div className="flex items-center gap-1.5 rounded-full lg-input px-3 py-1">
              <Search className="h-3.5 w-3.5 lg-text-3 shrink-0" />
              <input
                value={keyword}
                onChange={(e) => setKeyword(e.target.value)}
                placeholder={mode === "contacts" ? "筛选好友..." : "筛选群组..."}
                className="w-32 sm:w-44 bg-transparent text-xs lg-text-1 placeholder:opacity-50 outline-none select-text"
              />
              {keyword && (
                <button type="button" onClick={() => setKeyword("")} className="lg-text-3 hover:opacity-100">
                  <X className="h-3 w-3" />
                </button>
              )}
            </div>
            {mode === "groups" && (
              <button
                type="button"
                onClick={() => setCreateGroupOpen(true)}
                className="px-3.5 py-1.5 rounded-full lg-btn-primary text-xs font-semibold flex items-center gap-1.5"
              >
                <Plus className="h-3.5 w-3.5" />
                发起群聊
              </button>
            )}
            <button
              type="button"
              onClick={() => void refreshRoster()}
              className="px-3 py-1.5 rounded-full lg-pill text-xs font-medium flex items-center gap-1.5"
            >
              <RefreshCw className="h-3.5 w-3.5" />
              刷新
            </button>
          </div>
        </div>

        {mode === "contacts" ? (
          <>
            {/* 添加好友栏 */}
            <form onSubmit={handleAddFriend} className="rounded-2xl lg-card p-3.5 flex flex-wrap items-center gap-2.5">
              <div className="flex items-center gap-2 lg-text-2 text-xs font-medium shrink-0">
                <UserPlus className="h-4 w-4 text-amber-500" />
                添加好友
              </div>
              <input
                value={friendId}
                onChange={(e) => setFriendId(e.target.value)}
                placeholder="对方手机号 / User ID"
                className="flex-1 min-w-[160px] rounded-xl lg-input px-3 py-1.5 text-xs font-mono outline-none select-text"
              />
              <input
                value={friendMsg}
                onChange={(e) => setFriendMsg(e.target.value)}
                placeholder="验证附言（可选）"
                className="flex-1 min-w-[160px] rounded-xl lg-input px-3 py-1.5 text-xs outline-none select-text"
              />
              <button
                type="submit"
                disabled={busy || !friendId.trim()}
                className="px-4 py-1.5 rounded-xl lg-btn-primary disabled:opacity-40 text-xs font-semibold"
              >
                发送申请
              </button>
            </form>

            {/* 联系人分段胶囊 */}
            <div className="inline-flex p-1 rounded-2xl lg-input gap-1">
              {[
                { id: "friends" as ContactSubTab, label: `好友 (${friends.length})`, badge: 0 },
                { id: "requests" as ContactSubTab, label: `好友申请 (${incoming.length + outgoing.length})`, badge: incoming.length },
                { id: "blacklist" as ContactSubTab, label: `黑名单 (${blacklist.length})`, badge: 0 },
              ].map((t) => (
                <button
                  key={t.id}
                  type="button"
                  onClick={() => setSubTab(t.id)}
                  className={`px-3.5 py-1.5 rounded-xl text-xs font-medium transition flex items-center gap-1.5 ${
                    subTab === t.id ? "lg-pill-active" : "lg-text-3 hover:opacity-90"
                  }`}
                >
                  {t.label}
                  {t.badge > 0 && (
                    <span className="min-w-[16px] h-4 px-1 rounded-full bg-rose-500 text-white text-[10px] font-bold flex items-center justify-center">
                      {t.badge}
                    </span>
                  )}
                </button>
              ))}
            </div>

            {subTab === "friends" && (
              <section className="space-y-3">
                {filteredFriends.length === 0 ? (
                  <div className="rounded-2xl lg-card py-12 text-center text-xs lg-text-3">
                    {friends.length === 0 ? "暂无好友，在上方输入对方手机号发起申请" : "没有匹配的好友"}
                  </div>
                ) : (
                  <div className="grid grid-cols-1 md:grid-cols-2 lg:grid-cols-3 gap-2.5">
                    {filteredFriends.map((friend) => {
                      const blocked = blacklist.includes(friend.UserID);
                      return (
                        <div
                          key={friend.UserID}
                          className="rounded-2xl lg-card p-3 flex items-center justify-between gap-2.5"
                        >
                          <div className="flex items-center gap-2.5 min-w-0">
                            <div
                              className={`h-10 w-10 rounded-[13px] bg-gradient-to-br ${avatarGradient(friend.UserID)} text-white text-xs font-bold flex items-center justify-center shrink-0`}
                            >
                              {(friend.DisplayName || friend.UserID).slice(-2)}
                            </div>
                            <div className="min-w-0">
                              <div className="text-[13px] font-medium lg-text-1 truncate flex items-center gap-1.5">
                                {friend.DisplayName || friend.UserID}
                                {blocked && (
                                  <span className="text-[10px] px-1.5 py-0.5 rounded-full lg-badge-danger">
                                    黑名单
                                  </span>
                                )}
                              </div>
                              <div className="text-[11px] font-mono lg-text-3 truncate select-text">{friend.UserID}</div>
                            </div>
                          </div>
                          <div className="flex items-center gap-1 shrink-0">
                            <button
                              type="button"
                              onClick={() => void selectConversation(directConversationId(userId, friend.UserID))}
                              className="px-2.5 py-1.5 rounded-xl lg-pill-active text-xs font-medium flex items-center gap-1"
                            >
                              <MessageCircle className="h-3.5 w-3.5" /> 发消息
                            </button>
                            <button
                              type="button"
                              title={blocked ? "移出黑名单" : "加入黑名单"}
                              onClick={() => void (blocked ? unblockUser(friend.UserID) : blockUser(friend.UserID))}
                              className="p-1.5 rounded-xl lg-pill"
                            >
                              {blocked ? <ShieldCheck className="h-3.5 w-3.5 text-emerald-500" /> : <Ban className="h-3.5 w-3.5" />}
                            </button>
                          </div>
                        </div>
                      );
                    })}
                  </div>
                )}
              </section>
            )}

            {subTab === "requests" && (
              <div className="space-y-4">
                <section className="space-y-2">
                  <h3 className="text-xs font-semibold uppercase tracking-wider lg-text-3">
                    收到的申请 ({incoming.length})
                  </h3>
                  {incoming.length === 0 ? (
                    <div className="rounded-2xl lg-card py-8 text-center text-xs lg-text-3">暂无收到的好友申请</div>
                  ) : (
                    <div className="space-y-2">
                      {incoming.map((req) => (
                        <div
                          key={`${req.FromUserID}-${req.CreateTime}`}
                          className="rounded-2xl lg-card px-4 py-3 flex items-center justify-between gap-3"
                        >
                          <div className="flex items-center gap-3 min-w-0">
                            <div
                              className={`h-9 w-9 rounded-[12px] bg-gradient-to-br ${avatarGradient(req.FromUserID)} text-white text-xs font-bold flex items-center justify-center shrink-0`}
                            >
                              {req.FromUserID.slice(-2)}
                            </div>
                            <div className="min-w-0">
                              <div className="text-sm font-medium lg-text-1 truncate select-text">{req.FromUserID}</div>
                              <div className="text-xs lg-text-3 truncate">{req.RequestMessage || "请求添加你为好友"}</div>
                            </div>
                          </div>
                          <div className="flex items-center gap-1.5 shrink-0">
                            <button
                              type="button"
                              onClick={() =>
                                void handleAction(() => RosterService.AcceptFriendRequest(req.FromUserID), "已通过好友申请")
                              }
                              className="px-3 py-1.5 rounded-xl lg-btn-success text-xs font-medium flex items-center gap-1"
                            >
                              <Check className="h-3.5 w-3.5" /> 同意
                            </button>
                            <button
                              type="button"
                              onClick={() =>
                                void handleAction(() => RosterService.RejectFriendRequest(req.FromUserID), "已拒绝好友申请")
                              }
                              className="px-3 py-1.5 rounded-xl lg-btn-danger text-xs font-medium flex items-center gap-1"
                            >
                              <X className="h-3.5 w-3.5" /> 拒绝
                            </button>
                          </div>
                        </div>
                      ))}
                    </div>
                  )}
                </section>

                <section className="space-y-2">
                  <h3 className="text-xs font-semibold uppercase tracking-wider lg-text-3">
                    发出的申请 ({outgoing.length})
                  </h3>
                  {outgoing.length === 0 ? (
                    <div className="rounded-2xl lg-card py-8 text-center text-xs lg-text-3">暂无发出的好友申请</div>
                  ) : (
                    <div className="space-y-2">
                      {outgoing.map((req) => (
                        <div
                          key={`${req.ToUserID}-${req.CreateTime}`}
                          className="rounded-2xl lg-card px-4 py-3 flex items-center justify-between gap-3"
                        >
                          <div className="text-xs lg-text-2 truncate">
                            → <span className="font-medium lg-text-1 font-mono select-text">{req.ToUserID}</span>
                            {req.RequestMessage && <span className="lg-text-3"> · {req.RequestMessage}</span>}
                          </div>
                          <button
                            type="button"
                            onClick={() =>
                              void handleAction(() => RosterService.CancelFriendRequest(req.ToUserID), "已撤回申请")
                            }
                            className="px-3 py-1 rounded-full lg-pill text-xs shrink-0"
                          >
                            撤回
                          </button>
                        </div>
                      ))}
                    </div>
                  )}
                </section>
              </div>
            )}

            {subTab === "blacklist" && (
              <section className="space-y-3">
                <form
                  onSubmit={(e) => {
                    e.preventDefault();
                    if (!blockInput.trim()) return;
                    void blockUser(blockInput.trim()).then(() => setBlockInput(""));
                  }}
                  className="flex gap-2 max-w-md"
                >
                  <input
                    value={blockInput}
                    onChange={(e) => setBlockInput(e.target.value)}
                    placeholder="输入要拉黑的用户 ID..."
                    className="flex-1 rounded-xl lg-input px-3 py-1.5 text-xs font-mono outline-none select-text"
                  />
                  <button
                    type="submit"
                    disabled={!blockInput.trim()}
                    className="px-4 py-1.5 rounded-xl lg-btn-danger disabled:opacity-40 text-xs font-medium"
                  >
                    拉黑
                  </button>
                </form>

                {blacklist.length === 0 ? (
                  <div className="rounded-2xl lg-card py-12 text-center text-xs lg-text-3">黑名单为空</div>
                ) : (
                  <div className="grid grid-cols-1 md:grid-cols-2 lg:grid-cols-3 gap-2.5">
                    {blacklist.map((uid) => (
                      <div key={uid} className="rounded-2xl lg-card p-3 flex items-center justify-between gap-2.5">
                        <div className="flex items-center gap-2.5 min-w-0">
                          <div className="h-9 w-9 rounded-[12px] lg-badge-danger flex items-center justify-center shrink-0">
                            <Ban className="h-4 w-4" />
                          </div>
                          <span className="text-xs font-mono lg-text-1 truncate select-text">{uid}</span>
                        </div>
                        <button
                          type="button"
                          onClick={() => void unblockUser(uid)}
                          className="px-3 py-1 rounded-full lg-pill text-xs font-medium shrink-0"
                        >
                          移出
                        </button>
                      </div>
                    ))}
                  </div>
                )}
              </section>
            )}
          </>
        ) : (
          <div className="grid grid-cols-1 md:grid-cols-2 lg:grid-cols-3 gap-2.5">
            {filteredGroups.length === 0 ? (
              <div className="col-span-full rounded-2xl lg-card py-16 text-center space-y-3">
                <div className="text-xs lg-text-3">
                  {groups.length === 0 ? "暂无加入的群组" : "没有匹配的群组"}
                </div>
                {groups.length === 0 && (
                  <button
                    type="button"
                    onClick={() => setCreateGroupOpen(true)}
                    className="px-4 py-2 rounded-full lg-btn-primary text-xs font-semibold inline-flex items-center gap-1.5"
                  >
                    <Plus className="h-3.5 w-3.5" /> 立即创建群聊
                  </button>
                )}
              </div>
            ) : (
              filteredGroups.map((group) => (
                <div
                  key={group.GroupID}
                  className="rounded-2xl lg-card p-3.5 flex items-center justify-between gap-3"
                >
                  <div className="flex items-center gap-2.5 min-w-0">
                    <div className="h-10 w-10 rounded-[13px] bg-gradient-to-br from-sky-400 to-indigo-500 text-white flex items-center justify-center shrink-0 shadow-sm">
                      <Users className="h-4 w-4" />
                    </div>
                    <div className="min-w-0">
                      <div className="text-[13px] font-medium lg-text-1 truncate">{group.GroupName || group.GroupID}</div>
                      <div className="text-[11px] font-mono lg-text-3 truncate select-text">g:{group.GroupID}</div>
                    </div>
                  </div>
                  <button
                    type="button"
                    onClick={() => void selectConversation(`g:${group.GroupID}`)}
                    className="px-3 py-1.5 rounded-xl lg-pill-active text-xs font-medium shrink-0"
                  >
                    进入群聊
                  </button>
                </div>
              ))
            )}
          </div>
        )}
      </div>
    </div>
  );
};
