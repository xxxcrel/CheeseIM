import { useState } from "react";
import {
  Check,
  MessageSquare,
  Plus,
  RefreshCw,
  ShieldBan,
  Trash2,
  UserPlus,
  UsersRound,
  X,
} from "lucide-react";
import { useWebStore } from "../store/webStore";
import { FriendRequestStatus } from "../types/im";
import { getInitials } from "../utils/format";

interface ContactsPaneProps {
  mode: "contacts" | "groups";
}

export function ContactsPane({ mode }: ContactsPaneProps) {
  const roster = useWebStore((s) => s.roster);
  const blacklist = useWebStore((s) => s.blacklist);
  const refreshRoster = useWebStore((s) => s.refreshRoster);
  const openDirectChat = useWebStore((s) => s.openDirectChat);
  const openGroupChat = useWebStore((s) => s.openGroupChat);
  const sendFriendRequest = useWebStore((s) => s.sendFriendRequest);
  const acceptFriendRequest = useWebStore((s) => s.acceptFriendRequest);
  const rejectFriendRequest = useWebStore((s) => s.rejectFriendRequest);
  const cancelFriendRequest = useWebStore((s) => s.cancelFriendRequest);
  const blockUser = useWebStore((s) => s.blockUser);
  const unblockUser = useWebStore((s) => s.unblockUser);
  const setCreateGroupOpen = useWebStore((s) => s.setCreateGroupOpen);
  const dismissGroup = useWebStore((s) => s.dismissGroup);
  const showToast = useWebStore((s) => s.showToast);

  const [friendIdInput, setFriendIdInput] = useState("");
  const [friendMsgInput, setFriendMsgInput] = useState("你好，请通过好友验证");
  const [directChatInput, setDirectChatInput] = useState("");
  const [submitting, setSubmitting] = useState(false);

  const handleAddFriend = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!friendIdInput.trim()) return;
    setSubmitting(true);
    try {
      await sendFriendRequest(friendIdInput, friendMsgInput);
      setFriendIdInput("");
    } catch (err) {
      showToast("error", err instanceof Error ? err.message : "发送好友申请失败");
    } finally {
      setSubmitting(false);
    }
  };

  if (mode === "groups") {
    return (
      <main className="flex-1 h-full overflow-y-auto p-6" style={{ background: "var(--bg-canvas)" }}>
        <div className="max-w-3xl mx-auto space-y-6">
          <div className="flex items-center justify-between">
            <div>
              <h1 className="text-base font-semibold m-0">群组</h1>
              <p className="text-xs mt-1 m-0" style={{ color: "var(--ink-secondary)" }}>
                共加入 {roster.groups.length} 个群聊
              </p>
            </div>
            <div className="flex items-center gap-2">
              <button
                type="button"
                className="editorial-btn-secondary text-xs"
                onClick={() => void refreshRoster()}
              >
                <RefreshCw size={13} />
                刷新
              </button>
              <button
                type="button"
                className="editorial-btn-primary text-xs"
                onClick={() => setCreateGroupOpen(true)}
              >
                <Plus size={14} />
                创建群聊
              </button>
            </div>
          </div>

          {roster.groups.length === 0 ? (
            <div
              className="rounded-[8px] p-8 text-center"
              style={{ border: "1px solid var(--border-hairline)", background: "var(--bg-sidebar)" }}
            >
              <p className="text-xs m-0" style={{ color: "var(--ink-secondary)" }}>
                暂无群聊，点击右上角「创建群聊」发起新群组。
              </p>
            </div>
          ) : (
            <div
              className="rounded-[8px] divide-y"
              style={{
                border: "1px solid var(--border-hairline)",
                borderColor: "var(--border-hairline)",
              }}
            >
              {roster.groups.map((g) => (
                <div
                  key={g.groupId}
                  className="px-4 py-3 flex items-center justify-between gap-3"
                  style={{ borderColor: "var(--border-hairline)" }}
                >
                  <div className="flex items-center gap-3 min-w-0">
                    <div
                      className="w-8 h-8 rounded-[6px] flex items-center justify-center shrink-0"
                      style={{ background: "var(--bg-surface)", color: "var(--ink-primary)" }}
                    >
                      <UsersRound size={15} />
                    </div>
                    <div className="min-w-0">
                      <div className="text-sm font-medium truncate">{g.groupName}</div>
                      <div
                        className="text-xs font-mono-tabular truncate"
                        style={{ color: "var(--ink-tertiary)" }}
                      >
                        {g.groupId}
                      </div>
                    </div>
                  </div>
                  <div className="flex items-center gap-1.5 shrink-0">
                    <button
                      type="button"
                      className="editorial-btn-secondary text-xs py-1"
                      onClick={() => void openGroupChat(g.groupId, g.groupName)}
                    >
                      <MessageSquare size={13} />
                      进入聊天
                    </button>
                    <button
                      type="button"
                      className="editorial-btn-danger text-xs py-1"
                      title="解散群聊"
                      onClick={() => void dismissGroup(g.groupId)}
                    >
                      <Trash2 size={13} />
                    </button>
                  </div>
                </div>
              ))}
            </div>
          )}
        </div>
      </main>
    );
  }

  return (
    <main className="flex-1 h-full overflow-y-auto p-6" style={{ background: "var(--bg-canvas)" }}>
      <div className="max-w-3xl mx-auto space-y-6">
        <div className="flex items-center justify-between">
          <div>
            <h1 className="text-base font-semibold m-0">联系人</h1>
            <p className="text-xs mt-1 m-0" style={{ color: "var(--ink-secondary)" }}>
              管理好友关系、验证申请与黑名单。
            </p>
          </div>
          <button
            type="button"
            className="editorial-btn-secondary text-xs"
            onClick={() => void refreshRoster()}
          >
            <RefreshCw size={13} />
            刷新列表
          </button>
        </div>

        {/* 快速操作：添加好友 / 直接发起单聊 */}
        <div className="grid grid-cols-1 md:grid-cols-2 gap-4">
          <form
            onSubmit={handleAddFriend}
            className="rounded-[8px] p-4 space-y-2.5"
            style={{ background: "var(--bg-sidebar)", border: "1px solid var(--border-hairline)" }}
          >
            <div className="text-xs font-semibold flex items-center gap-1.5">
              <UserPlus size={14} />
              添加好友
            </div>
            <input
              className="editorial-input font-mono-tabular"
              value={friendIdInput}
              onChange={(e) => setFriendIdInput(e.target.value)}
              placeholder="对方 User ID（如手机号）"
            />
            <input
              className="editorial-input"
              value={friendMsgInput}
              onChange={(e) => setFriendMsgInput(e.target.value)}
              placeholder="验证附言"
            />
            <button
              type="submit"
              disabled={submitting || !friendIdInput.trim()}
              className="editorial-btn-primary text-xs"
            >
              发送好友申请
            </button>
          </form>

          <div
            className="rounded-[8px] p-4 space-y-2.5 flex flex-col justify-between"
            style={{ background: "var(--bg-sidebar)", border: "1px solid var(--border-hairline)" }}
          >
            <div className="space-y-2.5">
              <div className="text-xs font-semibold flex items-center gap-1.5">
                <MessageSquare size={14} />
                按 User ID 发起单聊
              </div>
              <input
                className="editorial-input font-mono-tabular"
                value={directChatInput}
                onChange={(e) => setDirectChatInput(e.target.value)}
                placeholder="输入对方 User ID"
              />
            </div>
            <div>
              <button
                type="button"
                disabled={!directChatInput.trim()}
                onClick={() => {
                  const id = directChatInput.trim();
                  if (!id) return;
                  setDirectChatInput("");
                  void openDirectChat(id, id);
                }}
                className="editorial-btn-secondary text-xs"
              >
                打开单聊会话
              </button>
            </div>
          </div>
        </div>

        {/* 好友列表 */}
        <section className="space-y-2">
          <h2 className="text-xs font-semibold m-0" style={{ color: "var(--ink-secondary)" }}>
            好友列表 ({roster.friends.length})
          </h2>
          {roster.friends.length === 0 ? (
            <div
              className="rounded-[8px] p-5 text-xs text-center"
              style={{ border: "1px solid var(--border-hairline)", color: "var(--ink-tertiary)" }}
            >
              暂无好友
            </div>
          ) : (
            <div
              className="rounded-[8px] divide-y"
              style={{ border: "1px solid var(--border-hairline)" }}
            >
              {roster.friends.map((f) => (
                <div
                  key={f.userId}
                  className="px-4 py-2.5 flex items-center justify-between gap-3"
                  style={{ borderColor: "var(--border-hairline)" }}
                >
                  <div className="flex items-center gap-2.5 min-w-0">
                    <div
                      className="w-7 h-7 rounded-[6px] flex items-center justify-center text-xs font-medium shrink-0"
                      style={{ background: "var(--bg-surface)", color: "var(--ink-primary)" }}
                    >
                      {getInitials(f.displayName || f.userId)}
                    </div>
                    <div className="min-w-0">
                      <div className="text-sm font-medium truncate">{f.displayName || f.userId}</div>
                      <div className="text-[11px] font-mono-tabular" style={{ color: "var(--ink-tertiary)" }}>
                        {f.userId}
                      </div>
                    </div>
                  </div>
                  <div className="flex items-center gap-1.5 shrink-0">
                    <button
                      type="button"
                      className="editorial-btn-secondary text-xs py-1"
                      onClick={() => void openDirectChat(f.userId, f.displayName || f.userId)}
                    >
                      发消息
                    </button>
                    <button
                      type="button"
                      className="editorial-icon-btn"
                      title="拉黑"
                      onClick={() => void blockUser(f.userId)}
                    >
                      <ShieldBan size={14} />
                    </button>
                  </div>
                </div>
              ))}
            </div>
          )}
        </section>

        {/* 收到的好友申请 */}
        {roster.incomingRequests.length > 0 && (
          <section className="space-y-2">
            <h2 className="text-xs font-semibold m-0" style={{ color: "var(--ink-secondary)" }}>
              收到的好友申请 ({roster.incomingRequests.length})
            </h2>
            <div
              className="rounded-[8px] divide-y"
              style={{ border: "1px solid var(--border-hairline)" }}
            >
              {roster.incomingRequests.map((req) => (
                <div
                  key={`${req.fromUserId}-${req.createTime}`}
                  className="px-4 py-2.5 flex items-center justify-between gap-3"
                  style={{ borderColor: "var(--border-hairline)" }}
                >
                  <div className="min-w-0">
                    <div className="text-sm font-medium font-mono-tabular">{req.fromUserId}</div>
                    <div className="text-xs truncate" style={{ color: "var(--ink-secondary)" }}>
                      {req.requestMessage || "请求添加你为好友"}
                    </div>
                  </div>
                  {req.status === FriendRequestStatus.PENDING ? (
                    <div className="flex items-center gap-1.5 shrink-0">
                      <button
                        type="button"
                        className="editorial-btn-primary text-xs py-1 px-2.5"
                        onClick={() => void acceptFriendRequest(req.fromUserId)}
                      >
                        <Check size={13} />
                        接受
                      </button>
                      <button
                        type="button"
                        className="editorial-btn-secondary text-xs py-1 px-2.5"
                        onClick={() => void rejectFriendRequest(req.fromUserId)}
                      >
                        <X size={13} />
                        拒绝
                      </button>
                    </div>
                  ) : (
                    <span className="text-xs" style={{ color: "var(--ink-tertiary)" }}>
                      {req.status === FriendRequestStatus.ACCEPTED ? "已通过" : "已拒绝"}
                    </span>
                  )}
                </div>
              ))}
            </div>
          </section>
        )}

        {/* 发出的好友申请 */}
        {roster.outgoingRequests.length > 0 && (
          <section className="space-y-2">
            <h2 className="text-xs font-semibold m-0" style={{ color: "var(--ink-secondary)" }}>
              发出的好友申请 ({roster.outgoingRequests.length})
            </h2>
            <div
              className="rounded-[8px] divide-y"
              style={{ border: "1px solid var(--border-hairline)" }}
            >
              {roster.outgoingRequests.map((req) => (
                <div
                  key={`${req.toUserId}-${req.createTime}`}
                  className="px-4 py-2.5 flex items-center justify-between gap-3"
                  style={{ borderColor: "var(--border-hairline)" }}
                >
                  <div className="min-w-0">
                    <div className="text-sm font-medium font-mono-tabular">{req.toUserId}</div>
                    <div className="text-xs truncate" style={{ color: "var(--ink-secondary)" }}>
                      {req.requestMessage || "等待对方确认"}
                    </div>
                  </div>
                  {req.status === FriendRequestStatus.PENDING ? (
                    <button
                      type="button"
                      className="editorial-btn-secondary text-xs py-1"
                      onClick={() => void cancelFriendRequest(req.toUserId)}
                    >
                      撤回申请
                    </button>
                  ) : (
                    <span className="text-xs" style={{ color: "var(--ink-tertiary)" }}>
                      {req.status === FriendRequestStatus.ACCEPTED ? "已通过" : "已拒绝"}
                    </span>
                  )}
                </div>
              ))}
            </div>
          </section>
        )}

        {/* 黑名单 */}
        {blacklist.length > 0 && (
          <section className="space-y-2">
            <h2 className="text-xs font-semibold m-0" style={{ color: "var(--ink-secondary)" }}>
              黑名单 ({blacklist.length})
            </h2>
            <div
              className="rounded-[8px] divide-y"
              style={{ border: "1px solid var(--border-hairline)" }}
            >
              {blacklist.map((uid) => (
                <div
                  key={uid}
                  className="px-4 py-2.5 flex items-center justify-between"
                  style={{ borderColor: "var(--border-hairline)" }}
                >
                  <span className="text-sm font-mono-tabular">{uid}</span>
                  <button
                    type="button"
                    className="editorial-btn-secondary text-xs py-1"
                    onClick={() => void unblockUser(uid)}
                  >
                    移出黑名单
                  </button>
                </div>
              ))}
            </div>
          </section>
        )}
      </div>
    </main>
  );
}
