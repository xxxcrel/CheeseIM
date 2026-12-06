import React, { useEffect, useRef, useState } from "react";
import { Check, Loader2, Users, X } from "lucide-react";
import { avatarGradient, useDeskStore } from "../stores/deskStore";

export const CreateGroupModal: React.FC = () => {
  const open = useDeskStore((s) => s.createGroupOpen);
  const setOpen = useDeskStore((s) => s.setCreateGroupOpen);
  const friends = useDeskStore((s) => s.roster.friends ?? []);
  const createGroup = useDeskStore((s) => s.createGroup);

  const [groupName, setGroupName] = useState("");
  const [selected, setSelected] = useState<string[]>([]);
  const [extraIds, setExtraIds] = useState("");
  const [submitting, setSubmitting] = useState(false);
  const nameRef = useRef<HTMLInputElement>(null);

  useEffect(() => {
    if (open) {
      setTimeout(() => nameRef.current?.focus(), 20);
    } else {
      setGroupName("");
      setSelected([]);
      setExtraIds("");
      setSubmitting(false);
    }
  }, [open]);

  useEffect(() => {
    if (!open) return;
    const onKey = (e: KeyboardEvent) => {
      if (e.key === "Escape") setOpen(false);
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [open, setOpen]);

  if (!open) return null;

  const toggleFriend = (uid: string) => {
    setSelected((prev) => (prev.includes(uid) ? prev.filter((id) => id !== uid) : [...prev, uid]));
  };

  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!groupName.trim()) return;
    setSubmitting(true);
    const extras = extraIds
      .split(/[,，\s]+/)
      .map((s) => s.trim())
      .filter(Boolean);
    await createGroup(groupName.trim(), [...selected, ...extras]);
    setSubmitting(false);
  };

  return (
    <div
      className="fixed inset-0 z-50 bg-black/35 backdrop-blur-md flex items-center justify-center p-4"
      onClick={() => setOpen(false)}
    >
      <div
        className="w-full max-w-md rounded-[24px] lg-modal overflow-hidden"
        onClick={(e) => e.stopPropagation()}
      >
        <div className="px-5 py-3.5 border-b lg-divider flex items-center justify-between">
          <div className="flex items-center gap-2.5">
            <div className="h-8 w-8 rounded-xl bg-gradient-to-br from-sky-400 to-indigo-500 flex items-center justify-center text-white shadow-sm">
              <Users className="h-4 w-4" />
            </div>
            <div>
              <h2 className="text-sm font-semibold lg-text-1">发起群聊</h2>
              <p className="text-[11px] lg-text-3">经 S2S 建群并自动初始化群会话</p>
            </div>
          </div>
          <button
            type="button"
            onClick={() => setOpen(false)}
            className="h-7 w-7 rounded-full lg-pill flex items-center justify-center"
          >
            <X className="h-3.5 w-3.5" />
          </button>
        </div>

        <form onSubmit={handleSubmit} className="p-5 space-y-4">
          <label className="block space-y-1.5">
            <span className="text-xs font-medium lg-text-2">群聊名称</span>
            <input
              ref={nameRef}
              value={groupName}
              onChange={(e) => setGroupName(e.target.value)}
              placeholder="例如：产品研发讨论群"
              className="w-full rounded-2xl lg-input px-3.5 py-2 text-sm outline-none select-text"
              required
            />
          </label>

          <div className="space-y-1.5">
            <div className="flex items-center justify-between text-xs">
              <span className="font-medium lg-text-2">选择好友成员</span>
              <span className="lg-text-3">已选 {selected.length} 人</span>
            </div>
            <div className="max-h-44 overflow-y-auto rounded-2xl lg-input p-1.5 space-y-1">
              {friends.length === 0 ? (
                <div className="py-5 text-center text-xs lg-text-3">暂无好友，可在下方手动输入手机号 / UserID</div>
              ) : (
                friends.map((f) => {
                  const checked = selected.includes(f.UserID);
                  return (
                    <button
                      key={f.UserID}
                      type="button"
                      onClick={() => toggleFriend(f.UserID)}
                      className={`w-full rounded-xl px-2.5 py-2 flex items-center justify-between gap-2.5 transition border ${
                        checked ? "lg-pill-active" : "border-transparent lg-row-hover"
                      }`}
                    >
                      <div className="flex items-center gap-2.5 min-w-0">
                        <div
                          className={`h-7 w-7 rounded-full bg-gradient-to-br ${avatarGradient(f.UserID)} text-white text-xs font-semibold flex items-center justify-center shrink-0`}
                        >
                          {(f.DisplayName || f.UserID).slice(-2)}
                        </div>
                        <div className="text-left min-w-0">
                          <div className="text-xs font-medium lg-text-1 truncate">{f.DisplayName || f.UserID}</div>
                          <div className="text-[10px] font-mono lg-text-3 truncate">{f.UserID}</div>
                        </div>
                      </div>
                      <div
                        style={{ borderColor: checked ? undefined : "var(--lg-border-strong)" }}
                        className={`h-5 w-5 rounded-full border flex items-center justify-center transition ${
                          checked ? "bg-amber-400 border-amber-400 text-slate-950" : ""
                        }`}
                      >
                        {checked && <Check className="h-3 w-3" />}
                      </div>
                    </button>
                  );
                })
              )}
            </div>
          </div>

          <label className="block space-y-1.5">
            <span className="text-xs font-medium lg-text-2">额外成员 ID（可选，逗号或空格分隔）</span>
            <input
              value={extraIds}
              onChange={(e) => setExtraIds(e.target.value)}
              placeholder="例如 13800138002, 13800138003"
              className="w-full rounded-2xl lg-input px-3.5 py-2 text-xs font-mono outline-none select-text"
            />
          </label>

          <div className="flex items-center justify-end gap-2 pt-1">
            <button
              type="button"
              onClick={() => setOpen(false)}
              className="px-4 py-2 rounded-full lg-pill text-xs font-medium"
            >
              取消
            </button>
            <button
              type="submit"
              disabled={submitting || !groupName.trim()}
              className="px-5 py-2 rounded-full lg-btn-primary disabled:opacity-40 text-xs font-semibold flex items-center gap-1.5"
            >
              {submitting && <Loader2 className="h-3.5 w-3.5 animate-spin" />}
              创建群聊
            </button>
          </div>
        </form>
      </div>
    </div>
  );
};
