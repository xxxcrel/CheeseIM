import { useState } from "react";
import {
  extractStructuredError,
  formatErrorDisplay,
  normalizeAppLocale,
} from "../../../i18n/errors/index";
import { useIMStore } from "../context/IMStoreContext";
import { MemberPicker } from "./MemberPicker";
import { Avatar } from "./ui/Avatar";
import { ModalShell } from "./ui/ModalShell";
import { AdaptiveButton, AdaptiveInput } from "./ui/glass/AdaptiveControls";

/**
 * 发起群聊弹窗：参照现代桌面 IM 双栏选人体验（带头像、实时搜索、快捷输入 ID 与右侧已选列表）。
 */
export function CreateGroupModal() {
  const open = useIMStore((s) => s.createGroupOpen);
  const setOpen = useIMStore((s) => s.setCreateGroupOpen);
  const session = useIMStore((s) => s.session);
  const friends = useIMStore((s) => s.roster.friends);
  const userAvatars = useIMStore((s) => s.userAvatars);
  const createGroup = useIMStore((s) => s.createGroup);
  const showToast = useIMStore((s) => s.showToast);
  const locale = normalizeAppLocale(useIMStore((s) => s.preferences.locale));

  const [groupName, setGroupName] = useState("");
  const [selectedIds, setSelectedIds] = useState<string[]>([]);
  const [busy, setBusy] = useState(false);

  if (!open) return null;

  const handleClose = () => {
    if (busy) return;
    setOpen(false);
  };

  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    const resolvedName = groupName.trim();
    if (!resolvedName) return;
    setBusy(true);
    try {
      await createGroup(resolvedName, selectedIds);
      setGroupName("");
      setSelectedIds([]);
    } catch (err) {
      const info = extractStructuredError(err);
      showToast("error", formatErrorDisplay(locale, info), info);
    } finally {
      setBusy(false);
    }
  };

  return (
    <ModalShell
      open={open}
      onClose={handleClose}
      ariaLabel="发起群聊"
      title="发起群聊"
      maxWidthClass="max-w-[660px]"
    >
      <form onSubmit={handleSubmit} className="p-5 space-y-4">
        {/* 群名称与头像预览条 */}
        <div
          className="rounded-[12px] p-3 flex items-center gap-3"
          style={{
            background: "var(--bg-canvas-subtle)",
            border: "1px solid var(--border-hairline)",
          }}
        >
          <Avatar
            seed={groupName.trim() || "new-group"}
            label={groupName.trim() || "群"}
            kind="group"
            size="lg"
            className="w-11 h-11 rounded-[12px]"
          />
          <div className="flex-1 min-w-0">
            <label
              htmlFor="create-group-name"
              className="block text-[11.5px] font-medium mb-1"
              style={{ color: "var(--ink-secondary)" }}
            >
              群聊名称
            </label>
            <AdaptiveInput
              id="create-group-name"
              value={groupName}
              onValueChange={setGroupName}
              placeholder="例如：架构评审组、产品需求同步群"
              ariaLabel="群聊名称"
              autoFocus
            />
          </div>
        </div>

        {/* 双栏头像选人器 */}
        <MemberPicker
          friends={friends}
          selectedIds={selectedIds}
          onChange={setSelectedIds}
          disabledIds={session?.userId ? [session.userId] : []}
          disabledLabel="群主"
          avatarLookup={userAvatars}
        />

        {/* 底部提交栏 */}
        <div className="flex items-center justify-between gap-3 pt-1">
          <span className="text-xs" style={{ color: "var(--ink-tertiary)" }}>
            创建后你将自动成为群主 · 共 {selectedIds.length + 1} 人
          </span>
          <div className="flex items-center gap-2.5 shrink-0">
            <AdaptiveButton
              variant="secondary"
              glassSize="md"
              onClick={handleClose}
            >
              取消
            </AdaptiveButton>
            <AdaptiveButton
              type="submit"
              variant="primary"
              glassSize="md"
              disabled={busy || !groupName.trim()}
            >
              {busy ? "创建中..." : "创建群聊"}
            </AdaptiveButton>
          </div>
        </div>
      </form>
    </ModalShell>
  );
}
