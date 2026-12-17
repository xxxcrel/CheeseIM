import { useState } from "react";
import { useIMStore } from "../context/IMStoreContext";
import { MemberPicker } from "./MemberPicker";
import { ModalShell } from "./ui/ModalShell";
import { AdaptiveButton } from "./ui/glass/AdaptiveControls";

export interface InviteGroupMembersModalProps {
  open: boolean;
  groupId: string;
  groupName: string;
  existingMemberIds: string[];
  onClose: () => void;
  onInvited?: () => void;
}

/**
 * 群聊邀请新成员弹窗，复用 IM 双栏头像选人器并自动标记已在群内成员。
 */
export function InviteGroupMembersModal({
  open,
  groupId,
  groupName,
  existingMemberIds,
  onClose,
  onInvited,
}: InviteGroupMembersModalProps) {
  const friends = useIMStore((s) => s.roster.friends);
  const userAvatars = useIMStore((s) => s.userAvatars);
  const addGroupMembers = useIMStore((s) => s.addGroupMembers);
  const showToast = useIMStore((s) => s.showToast);

  const [selectedIds, setSelectedIds] = useState<string[]>([]);
  const [busy, setBusy] = useState(false);

  if (!open) return null;

  const handleClose = () => {
    if (busy) return;
    setSelectedIds([]);
    onClose();
  };

  const handleConfirm = async () => {
    if (selectedIds.length === 0) return;
    setBusy(true);
    try {
      await addGroupMembers(groupId, selectedIds);
      setSelectedIds([]);
      onInvited?.();
      onClose();
    } catch (err) {
      showToast("error", err instanceof Error ? err.message : "邀请成员失败");
    } finally {
      setBusy(false);
    }
  };

  return (
    <ModalShell
      open={open}
      onClose={handleClose}
      ariaLabel={`邀请成员加入 ${groupName}`}
      title={`邀请成员 · ${groupName}`}
      maxWidthClass="max-w-[640px]"
    >
      <div className="p-5 space-y-4">
        <MemberPicker
          friends={friends}
          selectedIds={selectedIds}
          onChange={setSelectedIds}
          disabledIds={existingMemberIds}
          disabledLabel="已在群内"
          avatarLookup={userAvatars}
        />

        <div className="flex items-center justify-between gap-3 pt-1">
          <span className="text-xs" style={{ color: "var(--ink-tertiary)" }}>
            {selectedIds.length > 0
              ? `将邀请 ${selectedIds.length} 位新成员以普通成员身份入群`
              : "支持从好友中勾选或直接输入 User ID"}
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
              variant="primary"
              glassSize="md"
              disabled={busy || selectedIds.length === 0}
              onClick={() => void handleConfirm()}
            >
              {busy ? "邀请中..." : `确认邀请${selectedIds.length > 0 ? ` (${selectedIds.length})` : ""}`}
            </AdaptiveButton>
          </div>
        </div>
      </div>
    </ModalShell>
  );
}
