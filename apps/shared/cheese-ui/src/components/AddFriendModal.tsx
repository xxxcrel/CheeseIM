import { useEffect, useState } from "react";
import { MessageSquare, UserPlus } from "lucide-react";
import { useIMStore } from "../context/IMStoreContext";
import { ModalShell } from "./ui/ModalShell";

type ModalTab = "friend" | "direct";

export function AddFriendModal() {
  const open = useIMStore((s) => s.addFriendOpen);
  const setOpen = useIMStore((s) => s.setAddFriendOpen);
  const sendFriendRequest = useIMStore((s) => s.sendFriendRequest);
  const openDirectChat = useIMStore((s) => s.openDirectChat);
  const showToast = useIMStore((s) => s.showToast);

  const [tab, setTab] = useState<ModalTab>("friend");
  const [targetUserId, setTargetUserId] = useState("");
  const [message, setMessage] = useState("你好，请通过好友验证");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    if (open) {
      setError(null);
      setTargetUserId("");
      setTab("friend");
    }
  }, [open]);

  if (!open) return null;

  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    const uid = targetUserId.trim();
    if (!uid) {
      setError("请输入对方 User ID");
      return;
    }
    setError(null);
    setBusy(true);
    try {
      if (tab === "friend") {
        await sendFriendRequest(uid, message.trim() || "你好，请求添加你为好友");
        setOpen(false);
      } else {
        setOpen(false);
        await openDirectChat(uid, uid);
      }
    } catch (err) {
      const msg = err instanceof Error ? err.message : "操作失败";
      setError(msg);
      showToast("error", msg);
    } finally {
      setBusy(false);
    }
  };

  return (
    <ModalShell
      open={open}
      onClose={() => setOpen(false)}
      ariaLabel="添加好友或发起聊天"
      title="添加好友"
      maxWidthClass="max-w-[420px]"
    >
        <div className="p-5 space-y-4">
          <div className="segmented-control segmented-control--full" role="tablist">
            <button
              type="button"
              role="tab"
              aria-selected={tab === "friend"}
              onClick={() => {
                setTab("friend");
                setError(null);
              }}
              className={`segmented-item flex items-center justify-center gap-1.5 py-1.5 ${
                tab === "friend" ? "segmented-item--active" : ""
              }`}
            >
              <UserPlus size={13} />
              加为好友
            </button>
            <button
              type="button"
              role="tab"
              aria-selected={tab === "direct"}
              onClick={() => {
                setTab("direct");
                setError(null);
              }}
              className={`segmented-item flex items-center justify-center gap-1.5 py-1.5 ${
                tab === "direct" ? "segmented-item--active" : ""
              }`}
            >
              <MessageSquare size={13} />
              直接发起单聊
            </button>
          </div>

          <form onSubmit={handleSubmit} className="space-y-3.5">
            <div>
              <label
                htmlFor="add-friend-uid"
                className="block text-xs font-medium mb-1.5"
                style={{ color: "var(--ink-secondary)" }}
              >
                对方 User ID / 手机号
              </label>
              <input
                id="add-friend-uid"
                className="editorial-input font-mono-tabular"
                value={targetUserId}
                onChange={(e) => setTargetUserId(e.target.value)}
                placeholder="例如 13800138002"
                autoFocus
              />
            </div>

            {tab === "friend" && (
              <div>
                <label
                  htmlFor="add-friend-msg"
                  className="block text-xs font-medium mb-1.5"
                  style={{ color: "var(--ink-secondary)" }}
                >
                  验证消息
                </label>
                <textarea
                  id="add-friend-msg"
                  rows={2}
                  className="editorial-input resize-none"
                  value={message}
                  onChange={(e) => setMessage(e.target.value)}
                  placeholder="填写打招呼或验证附言"
                />
              </div>
            )}

            {error && (
              <div
                className="px-3 py-2 rounded-[8px] text-xs"
                style={{
                  background: "var(--status-danger-bg)",
                  color: "var(--status-danger)",
                }}
              >
                {error}
              </div>
            )}

            <div className="flex items-center justify-end gap-2 pt-1">
              <button
                type="button"
                className="editorial-btn-secondary text-xs"
                onClick={() => setOpen(false)}
              >
                取消
              </button>
              <button
                type="submit"
                disabled={busy || !targetUserId.trim()}
                className="editorial-btn-primary text-xs"
              >
                {tab === "friend"
                  ? busy
                    ? "发送中..."
                    : "发送好友申请"
                  : "进入单聊"}
              </button>
            </div>
          </form>
        </div>
    </ModalShell>
  );
}
