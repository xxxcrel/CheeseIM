import React, { useState } from "react";
import { Check, MessageCircle, RefreshCw, UserPlus, Users, X } from "lucide-react";
import { RosterService } from "../../bindings/github.com/cheeseim/cheesedesk/internal/service";
import { directConversationId, useDeskStore } from "../stores/deskStore";

export const SocialPane: React.FC<{ mode: "contacts" | "groups" }> = ({ mode }) => {
  const userId = useDeskStore((s) => s.userId);
  const roster = useDeskStore((s) => s.roster);
  const selectConversation = useDeskStore((s) => s.selectConversation);
  const refreshRoster = useDeskStore((s) => s.refreshRoster);
  const setToast = useDeskStore((s) => s.setToast);

  const [friendId, setFriendId] = useState("");
  const [friendMsg, setFriendMsg] = useState("");
  const [busy, setBusy] = useState(false);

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
    <div className="flex-1 overflow-y-auto p-6 bg-slate-950/50 space-y-6">
      <div className="flex items-center justify-between">
        <div>
          <h2 className="text-base font-semibold text-slate-100">
            {mode === "contacts" ? "联系人与好友申请" : "我的群组"}
          </h2>
          <p className="text-xs text-slate-500 mt-0.5">
            {mode === "contacts"
              ? "好友申请通过 HTTP 控制面处理，TCP 70–72 通知自动触发刷新"
              : "点击群组即可进入对应 g:{groupId} 会话"}
          </p>
        </div>
        <button
          type="button"
          onClick={() => void refreshRoster()}
          className="px-3 py-1.5 rounded-xl border border-white/10 bg-slate-900 hover:bg-slate-800 text-xs text-slate-300 flex items-center gap-1.5"
        >
          <RefreshCw className="h-3.5 w-3.5" />
          刷新
        </button>
      </div>

      {mode === "contacts" ? (
        <>
          <form onSubmit={handleAddFriend} className="rounded-2xl border border-white/10 bg-slate-900/60 p-4 flex flex-wrap gap-2.5 items-center">
            <UserPlus className="h-4 w-4 text-amber-400 shrink-0" />
            <input
              value={friendId}
              onChange={(e) => setFriendId(e.target.value)}
              placeholder="目标 User ID"
              className="flex-1 min-w-[140px] rounded-xl bg-slate-950 border border-white/10 px-3 py-1.5 text-xs outline-none focus:border-amber-400/60"
            />
            <input
              value={friendMsg}
              onChange={(e) => setFriendMsg(e.target.value)}
              placeholder="验证附言（可选）"
              className="flex-1 min-w-[160px] rounded-xl bg-slate-950 border border-white/10 px-3 py-1.5 text-xs outline-none focus:border-amber-400/60"
            />
            <button
              type="submit"
              disabled={busy || !friendId.trim()}
              className="px-3.5 py-1.5 rounded-xl bg-amber-400 hover:bg-amber-300 disabled:opacity-50 text-slate-950 text-xs font-semibold"
            >
              添加好友
            </button>
          </form>

          {(roster.incomingRequests ?? []).length > 0 && (
            <section className="space-y-2">
              <h3 className="text-xs font-semibold uppercase tracking-wider text-slate-400">收到的申请</h3>
              <div className="space-y-2">
                {(roster.incomingRequests ?? []).map((req) => (
                  <div
                    key={`${req.FromUserID}-${req.CreateTime}`}
                    className="rounded-xl border border-white/10 bg-slate-900/70 px-4 py-3 flex items-center justify-between gap-3"
                  >
                    <div>
                      <div className="text-sm font-medium text-slate-100">{req.FromUserID}</div>
                      <div className="text-xs text-slate-400">{req.RequestMessage || "请求添加你为好友"}</div>
                    </div>
                    <div className="flex items-center gap-1.5">
                      <button
                        type="button"
                        onClick={() => void handleAction(() => RosterService.AcceptFriendRequest(req.FromUserID), "已通过好友申请")}
                        className="px-2.5 py-1 rounded-lg bg-emerald-500/20 text-emerald-300 hover:bg-emerald-500/30 text-xs flex items-center gap-1"
                      >
                        <Check className="h-3.5 w-3.5" /> 同意
                      </button>
                      <button
                        type="button"
                        onClick={() => void handleAction(() => RosterService.RejectFriendRequest(req.FromUserID), "已拒绝好友申请")}
                        className="px-2.5 py-1 rounded-lg bg-rose-500/20 text-rose-300 hover:bg-rose-500/30 text-xs flex items-center gap-1"
                      >
                        <X className="h-3.5 w-3.5" /> 拒绝
                      </button>
                    </div>
                  </div>
                ))}
              </div>
            </section>
          )}

          {(roster.outgoingRequests ?? []).length > 0 && (
            <section className="space-y-2">
              <h3 className="text-xs font-semibold uppercase tracking-wider text-slate-400">发出的申请</h3>
              <div className="space-y-2">
                {(roster.outgoingRequests ?? []).map((req) => (
                  <div
                    key={`${req.ToUserID}-${req.CreateTime}`}
                    className="rounded-xl border border-white/10 bg-slate-900/50 px-4 py-2.5 flex items-center justify-between gap-3"
                  >
                    <div className="text-xs text-slate-300">
                      → <span className="font-medium text-slate-100">{req.ToUserID}</span>
                      {req.RequestMessage && <span className="text-slate-400"> · {req.RequestMessage}</span>}
                    </div>
                    <button
                      type="button"
                      onClick={() => void handleAction(() => RosterService.CancelFriendRequest(req.ToUserID), "已撤回申请")}
                      className="px-2.5 py-1 rounded-lg border border-white/10 text-xs text-slate-400 hover:text-slate-200"
                    >
                      撤回
                    </button>
                  </div>
                ))}
              </div>
            </section>
          )}

          <section className="space-y-2">
            <h3 className="text-xs font-semibold uppercase tracking-wider text-slate-400">
              好友列表 ({(roster.friends ?? []).length})
            </h3>
            {(roster.friends ?? []).length === 0 ? (
              <div className="text-xs text-slate-500 py-6">暂无好友</div>
            ) : (
              <div className="grid grid-cols-1 md:grid-cols-2 gap-2.5">
                {(roster.friends ?? []).map((friend) => (
                  <div
                    key={friend.UserID}
                    className="rounded-xl border border-white/10 bg-slate-900/70 px-3.5 py-2.5 flex items-center justify-between gap-3"
                  >
                    <div className="min-w-0">
                      <div className="text-sm font-medium text-slate-100 truncate">
                        {friend.DisplayName || friend.UserID}
                      </div>
                      <div className="text-[11px] font-mono text-slate-500 truncate">{friend.UserID}</div>
                    </div>
                    <button
                      type="button"
                      onClick={() => void selectConversation(directConversationId(userId, friend.UserID))}
                      className="px-2.5 py-1.5 rounded-lg bg-amber-400/15 text-amber-300 hover:bg-amber-400/25 text-xs flex items-center gap-1 shrink-0"
                    >
                      <MessageCircle className="h-3.5 w-3.5" /> 发消息
                    </button>
                  </div>
                ))}
              </div>
            )}
          </section>
        </>
      ) : (
        <div className="grid grid-cols-1 md:grid-cols-2 gap-2.5">
          {(roster.groups ?? []).length === 0 ? (
            <div className="text-xs text-slate-500 py-6">暂无加入的群组</div>
          ) : (
            (roster.groups ?? []).map((group) => (
              <div
                key={group.GroupID}
                className="rounded-xl border border-white/10 bg-slate-900/70 px-4 py-3 flex items-center justify-between gap-3"
              >
                <div className="flex items-center gap-3 min-w-0">
                  <div className="h-9 w-9 rounded-xl bg-indigo-500/20 text-indigo-300 flex items-center justify-center shrink-0">
                    <Users className="h-4 w-4" />
                  </div>
                  <div className="min-w-0">
                    <div className="text-sm font-medium text-slate-100 truncate">{group.GroupName || group.GroupID}</div>
                    <div className="text-[11px] font-mono text-slate-500 truncate">g:{group.GroupID}</div>
                  </div>
                </div>
                <button
                  type="button"
                  onClick={() => void selectConversation(`g:${group.GroupID}`)}
                  className="px-2.5 py-1.5 rounded-lg bg-indigo-500/20 text-indigo-200 hover:bg-indigo-500/30 text-xs shrink-0"
                >
                  打开群聊
                </button>
              </div>
            ))
          )}
        </div>
      )}
    </div>
  );
};
