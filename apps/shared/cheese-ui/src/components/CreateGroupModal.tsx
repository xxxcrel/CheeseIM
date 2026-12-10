import { useState } from "react";
import { useIMStore } from "../context/IMStoreContext";
import { ModalShell } from "./ui/ModalShell";
import {
  AdaptiveButton,
  AdaptiveCheckbox,
  AdaptiveInput,
} from "./ui/glass/AdaptiveControls";

export function CreateGroupModal() {
  const open = useIMStore((s) => s.createGroupOpen);
  const setOpen = useIMStore((s) => s.setCreateGroupOpen);
  const friends = useIMStore((s) => s.roster.friends);
  const createGroup = useIMStore((s) => s.createGroup);
  const showToast = useIMStore((s) => s.showToast);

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
    <ModalShell
      open={open}
      onClose={() => setOpen(false)}
      ariaLabel="创建群聊"
      title="创建群聊"
      maxWidthClass="max-w-[440px]"
    >
        <form onSubmit={handleSubmit} className="p-5 space-y-4">
          <div>
            <label className="block text-xs font-medium mb-1.5" style={{ color: "var(--ink-secondary)" }}>
              群名称
            </label>
            <AdaptiveInput
              value={groupName}
              onValueChange={setGroupName}
              placeholder="例如：架构评审组"
              ariaLabel="群名称"
              autoFocus
            />
          </div>

          {friends.length > 0 && (
            <div>
              <div className="text-xs font-medium mb-1.5" style={{ color: "var(--ink-secondary)" }}>
                从好友中选择成员（已选 {selectedIds.length} 人）
              </div>
              <div
                className="max-h-36 overflow-y-auto rounded-[12px] divide-y"
                style={{ border: "1px solid var(--border-hairline)" }}
              >
                {friends.map((f) => {
                  const checked = selectedIds.includes(f.userId);
                  return (
                    <div
                      key={f.userId}
                      onClick={() => toggleFriend(f.userId)}
                      className="px-3 py-2 flex items-center justify-between gap-2 text-xs cursor-pointer"
                      style={{ borderColor: "var(--border-hairline)" }}
                    >
                      <span className="truncate">
                        {f.displayName || f.userId}{" "}
                        <span className="font-mono-tabular" style={{ color: "var(--ink-tertiary)" }}>
                          ({f.userId})
                        </span>
                      </span>
                      <span onClick={(e) => e.stopPropagation()} className="shrink-0">
                        <AdaptiveCheckbox
                          checked={checked}
                          onChange={() => toggleFriend(f.userId)}
                          ariaLabel={`选择 ${f.displayName || f.userId}`}
                        />
                      </span>
                    </div>
                  );
                })}
              </div>
            </div>
          )}

          <div>
            <label className="block text-xs font-medium mb-1.5" style={{ color: "var(--ink-secondary)" }}>
              额外成员 User ID（可选，逗号或空格分隔）
            </label>
            <AdaptiveInput
              value={extraIds}
              onValueChange={setExtraIds}
              placeholder="13800138002, 13800138003"
              ariaLabel="额外成员 User ID"
              inputClassName="font-mono-tabular"
            />
          </div>

          <div className="flex items-center justify-end gap-3 pt-2">
            <AdaptiveButton
              variant="secondary"
              glassSize="md"
              plainClassName="text-xs"
              onClick={() => setOpen(false)}
            >
              取消
            </AdaptiveButton>
            <AdaptiveButton
              type="submit"
              variant="primary"
              glassSize="md"
              plainClassName="text-xs"
              disabled={busy || !groupName.trim()}
            >
              {busy ? "创建中..." : "创建群聊"}
            </AdaptiveButton>
          </div>
        </form>
    </ModalShell>
  );
}
