import { useState } from "react";
import { X } from "lucide-react";
import { useWebStore } from "../store/webStore";

export function CreateGroupModal() {
  const open = useWebStore((s) => s.createGroupOpen);
  const setOpen = useWebStore((s) => s.setCreateGroupOpen);
  const friends = useWebStore((s) => s.roster.friends);
  const createGroup = useWebStore((s) => s.createGroup);
  const showToast = useWebStore((s) => s.showToast);

  const [groupName, setGroupName] = useState("");
  const [selectedIds, setSelectedIds] = useState<string[]>([]);
  const [extraIds, setExtraIds] = useState("");
  const [busy, setBusy] = useState(false);

  if (!open) return null;

  const toggleFriend = (uid: string) => {
    setSelectedIds((prev) =>
      prev.includes(uid) ? prev.filter((id) => id !== uid) : [...prev, uid],
    );
  };

  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!groupName.trim()) return;
    const manual = extraIds
      .split(/[\s,，]+/)
      .map((s) => s.trim())
      .filter(Boolean);
    const members = Array.from(new Set([...selectedIds, ...manual]));
    setBusy(true);
    try {
      await createGroup(groupName.trim(), members);
      setGroupName("");
      setSelectedIds([]);
      setExtraIds("");
    } catch (err) {
      showToast("error", err instanceof Error ? err.message : "创建群聊失败");
    } finally {
      setBusy(false);
    }
  };

  return (
    <div
      className="fixed inset-0 z-50 flex items-center justify-center p-4"
      style={{ background: "rgba(0, 0, 0, 0.45)" }}
      onClick={() => setOpen(false)}
    >
      <div
        className="w-full max-w-[440px] rounded-[8px] overflow-hidden"
        style={{
          background: "var(--bg-canvas)",
          border: "1px solid var(--border-hairline)",
          boxShadow: "var(--shadow-modal)",
        }}
        onClick={(e) => e.stopPropagation()}
      >
        <div
          className="h-11 px-4 flex items-center justify-between"
          style={{ borderBottom: "1px solid var(--border-hairline)" }}
        >
          <span className="text-sm font-semibold">创建群聊</span>
          <button type="button" className="editorial-icon-btn" onClick={() => setOpen(false)}>
            <X size={15} />
          </button>
        </div>

        <form onSubmit={handleSubmit} className="p-4 space-y-4">
          <div>
            <label className="block text-xs font-medium mb-1" style={{ color: "var(--ink-secondary)" }}>
              群名称
            </label>
            <input
              className="editorial-input"
              value={groupName}
              onChange={(e) => setGroupName(e.target.value)}
              placeholder="例如：架构评审组"
              autoFocus
            />
          </div>

          {friends.length > 0 && (
            <div>
              <div className="text-xs font-medium mb-1.5" style={{ color: "var(--ink-secondary)" }}>
                从好友中选择成员（已选 {selectedIds.length} 人）
              </div>
              <div
                className="max-h-36 overflow-y-auto rounded-[6px] divide-y"
                style={{ border: "1px solid var(--border-hairline)" }}
              >
                {friends.map((f) => {
                  const checked = selectedIds.includes(f.userId);
                  return (
                    <label
                      key={f.userId}
                      className="px-3 py-2 flex items-center justify-between text-xs cursor-pointer"
                      style={{ borderColor: "var(--border-hairline)" }}
                    >
                      <span className="truncate">
                        {f.displayName || f.userId}{" "}
                        <span className="font-mono-tabular" style={{ color: "var(--ink-tertiary)" }}>
                          ({f.userId})
                        </span>
                      </span>
                      <input
                        type="checkbox"
                        checked={checked}
                        onChange={() => toggleFriend(f.userId)}
                      />
                    </label>
                  );
                })}
              </div>
            </div>
          )}

          <div>
            <label className="block text-xs font-medium mb-1" style={{ color: "var(--ink-secondary)" }}>
              额外成员 User ID（可选，逗号或空格分隔）
            </label>
            <input
              className="editorial-input font-mono-tabular"
              value={extraIds}
              onChange={(e) => setExtraIds(e.target.value)}
              placeholder="13800138002, 13800138003"
            />
          </div>

          <div className="flex items-center justify-end gap-2 pt-2">
            <button
              type="button"
              className="editorial-btn-secondary text-xs"
              onClick={() => setOpen(false)}
            >
              取消
            </button>
            <button
              type="submit"
              disabled={busy || !groupName.trim()}
              className="editorial-btn-primary text-xs"
            >
              {busy ? "创建中..." : "创建群聊"}
            </button>
          </div>
        </form>
      </div>
    </div>
  );
}
