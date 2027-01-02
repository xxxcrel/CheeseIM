import { useMemo, useState } from "react";
import { Check, Search, UserPlus, UsersRound, X } from "lucide-react";
import type { FriendRecord } from "../types/im";
import { Avatar } from "./ui/Avatar";

export interface MemberPickerProps {
  friends: FriendRecord[];
  selectedIds: string[];
  onChange: (nextIds: string[]) => void;
  /** 不可勾选的用户 ID（如本人或已在群内的成员） */
  disabledIds?: string[];
  /** 已在群内标签文案 */
  disabledLabel?: string;
  /** 面板高度样式 */
  heightClass?: string;
  /** 可选头像查找表（补充非好友或实时头像） */
  avatarLookup?: Record<string, string>;
}

/**
 * IM 通用双栏选人组件（参照微信 / 飞书桌面端交互）：
 * 左侧支持按昵称/ID 实时搜索、头像勾选及输入 User ID 快速添加；
 * 右侧展示已选成员头像清单并支持一键移除。
 */
export function MemberPicker({
  friends,
  selectedIds,
  onChange,
  disabledIds = [],
  disabledLabel = "已在群内",
  heightClass = "h-[310px]",
  avatarLookup,
}: MemberPickerProps) {
  const [query, setQuery] = useState("");

  const disabledSet = useMemo(
    () => new Set(disabledIds.map((id) => id.trim()).filter(Boolean)),
    [disabledIds],
  );
  const selectedSet = useMemo(() => new Set(selectedIds), [selectedIds]);
  const friendById = useMemo(
    () => new Map(friends.map((f) => [f.userId, f])),
    [friends],
  );

  const trimmedQuery = query.trim();
  const lowerQuery = trimmedQuery.toLowerCase();

  const filteredFriends = useMemo(() => {
    if (!lowerQuery) return friends;
    return friends.filter(
      (f) =>
        f.userId.toLowerCase().includes(lowerQuery) ||
        (f.displayName || "").toLowerCase().includes(lowerQuery),
    );
  }, [friends, lowerQuery]);

  const canQuickAddManualId = useMemo(() => {
    if (!trimmedQuery || /\s/.test(trimmedQuery)) return false;
    if (disabledSet.has(trimmedQuery) || selectedSet.has(trimmedQuery)) return false;
    return !friendById.has(trimmedQuery);
  }, [trimmedQuery, disabledSet, selectedSet, friendById]);

  const toggleUser = (userId: string) => {
    if (disabledSet.has(userId)) return;
    if (selectedSet.has(userId)) {
      onChange(selectedIds.filter((id) => id !== userId));
    } else {
      onChange([...selectedIds, userId]);
    }
  };

  const addManualUser = (rawId: string) => {
    const clean = rawId.trim();
    if (!clean || disabledSet.has(clean) || selectedSet.has(clean)) return;
    onChange([...selectedIds, clean]);
    setQuery("");
  };

  return (
    <div
      className="rounded-[12px] overflow-hidden grid grid-cols-1 sm:grid-cols-[1.15fr_0.85fr]"
      style={{
        background: "var(--bg-canvas)",
        border: "1px solid var(--border-hairline)",
      }}
    >
      {/* 左栏：搜索与联系人勾选列表 */}
      <div
        className={`flex flex-col min-h-0 ${heightClass}`}
        style={{ borderRight: "1px solid var(--border-hairline)" }}
      >
        <div
          className="p-2.5 shrink-0"
          style={{ borderBottom: "1px solid var(--border-hairline)" }}
        >
          <div className="input-shell h-8 px-2.5 rounded-[8px] flex items-center gap-2">
            <Search size={13} style={{ color: "var(--ink-tertiary)" }} />
            <input
              type="text"
              value={query}
              onChange={(e) => setQuery(e.target.value)}
              onKeyDown={(e) => {
                if (e.key === "Enter" && canQuickAddManualId) {
                  e.preventDefault();
                  addManualUser(trimmedQuery);
                }
              }}
              placeholder="搜索好友或输入 User ID"
              aria-label="搜索好友或输入 User ID"
              className="plain-input w-full text-[12.5px]"
            />
            {query && (
              <button
                type="button"
                aria-label="清空搜索"
                onClick={() => setQuery("")}
                className="p-0.5 bg-transparent border-0 cursor-pointer"
                style={{ color: "var(--ink-tertiary)" }}
              >
                <X size={12} />
              </button>
            )}
          </div>
        </div>

        <div className="flex-1 overflow-y-auto p-1.5 space-y-0.5">
          {canQuickAddManualId && (
            <button
              type="button"
              onClick={() => addManualUser(trimmedQuery)}
              className="w-full px-2.5 py-2 rounded-[9px] flex items-center gap-2.5 text-left cursor-pointer transition-colors"
              style={{
                background: "var(--selection-bg)",
                border: "1px solid var(--selection-border)",
              }}
            >
              <span
                className="w-8 h-8 rounded-[9px] flex items-center justify-center shrink-0"
                style={{
                  background: "var(--btn-primary-bg)",
                  border: "1px solid var(--btn-primary-border)",
                  color: "var(--btn-primary-ink)",
                }}
              >
                <UserPlus size={14} />
              </span>
              <span className="min-w-0 flex-1">
                <span
                  className="block text-[12.5px] font-medium truncate"
                  style={{ color: "var(--selection-ink)" }}
                >
                  添加用户 ID「{trimmedQuery}」
                </span>
                <span className="block text-[11px]" style={{ color: "var(--ink-tertiary)" }}>
                  按 Enter 或点击直接加入右侧已选列表
                </span>
              </span>
            </button>
          )}

          {filteredFriends.length === 0 && !canQuickAddManualId ? (
            <div className="h-full flex flex-col items-center justify-center px-4 py-8 text-center">
              <p className="text-xs font-medium m-0" style={{ color: "var(--ink-secondary)" }}>
                {trimmedQuery ? "未匹配到好友" : "暂无好友"}
              </p>
              <p className="text-[11px] mt-1 m-0" style={{ color: "var(--ink-tertiary)" }}>
                可直接在上方搜索框输入任意 User ID 添加
              </p>
            </div>
          ) : (
            filteredFriends.map((friend) => {
              const isDisabled = disabledSet.has(friend.userId);
              const isSelected = selectedSet.has(friend.userId);
              const avatarUrl = friend.avatarUrl || avatarLookup?.[friend.userId];
              return (
                <button
                  key={friend.userId}
                  type="button"
                  disabled={isDisabled}
                  onClick={() => toggleUser(friend.userId)}
                  className={`w-full px-2.5 py-2 rounded-[9px] flex items-center gap-2.5 text-left transition-all ${
                    isDisabled
                      ? "opacity-55 cursor-not-allowed"
                      : isSelected
                        ? "cursor-pointer conv-item-active"
                        : "cursor-pointer conv-item-idle"
                  }`}
                >
                  <span
                    aria-hidden="true"
                    className="w-[18px] h-[18px] rounded-[6px] shrink-0 flex items-center justify-center transition-colors"
                    style={{
                      background: isSelected || isDisabled ? "var(--accent)" : "var(--bg-input)",
                      border: `1px solid ${
                        isSelected || isDisabled ? "var(--accent)" : "var(--border-strong)"
                      }`,
                      opacity: isDisabled ? 0.45 : 1,
                      color: "var(--ink-on-accent)",
                    }}
                  >
                    {(isSelected || isDisabled) && <Check size={12} strokeWidth={2.6} />}
                  </span>

                  <Avatar
                    seed={friend.userId}
                    label={friend.displayName || friend.userId}
                    src={avatarUrl}
                    size="sm"
                  />

                  <span className="min-w-0 flex-1">
                    <span
                      className="block text-[13px] font-medium truncate"
                      style={{ color: "var(--ink-primary)" }}
                    >
                      {friend.displayName || friend.userId}
                    </span>
                    <span
                      className="block text-[11px] font-mono-tabular truncate"
                      style={{ color: "var(--ink-tertiary)" }}
                    >
                      {friend.userId}
                    </span>
                  </span>

                  {isDisabled && (
                    <span
                      className="text-[10.5px] px-1.5 py-0.5 rounded-[5px] shrink-0"
                      style={{
                        background: "var(--bg-surface)",
                        color: "var(--ink-tertiary)",
                      }}
                    >
                      {disabledLabel}
                    </span>
                  )}
                </button>
              );
            })
          )}
        </div>
      </div>

      {/* 右栏：已选成员预览清单 */}
      <div
        className={`flex flex-col min-h-0 ${heightClass}`}
        style={{ background: "var(--bg-canvas-subtle)" }}
      >
        <div
          className="h-[52px] px-3 shrink-0 flex items-center justify-between"
          style={{ borderBottom: "1px solid var(--border-hairline)" }}
        >
          <span className="text-xs font-semibold" style={{ color: "var(--ink-secondary)" }}>
            已选成员 ({selectedIds.length})
          </span>
          {selectedIds.length > 0 && (
            <button
              type="button"
              onClick={() => onChange([])}
              className="text-[11.5px] bg-transparent border-0 cursor-pointer hover:underline"
              style={{ color: "var(--accent)" }}
            >
              清空
            </button>
          )}
        </div>

        <div className="flex-1 overflow-y-auto p-2 space-y-1">
          {selectedIds.length === 0 ? (
            <div className="h-full flex flex-col items-center justify-center text-center px-4">
              <div
                className="w-10 h-10 rounded-[12px] flex items-center justify-center mb-2"
                style={{
                  background: "var(--bg-surface)",
                  color: "var(--ink-tertiary)",
                }}
              >
                <UsersRound size={18} />
              </div>
              <p className="text-xs m-0" style={{ color: "var(--ink-tertiary)" }}>
                从左侧点选好友或搜索 ID 加入
              </p>
            </div>
          ) : (
            selectedIds.map((uid) => {
              const friend = friendById.get(uid);
              const label = friend?.displayName || uid;
              const avatarUrl = friend?.avatarUrl || avatarLookup?.[uid];
              return (
                <div
                  key={uid}
                  className="px-2.5 py-1.5 rounded-[9px] flex items-center justify-between gap-2"
                  style={{
                    background: "var(--bg-canvas)",
                    border: "1px solid var(--border-hairline)",
                  }}
                >
                  <div className="flex items-center gap-2 min-w-0">
                    <Avatar seed={uid} label={label} src={avatarUrl} size="xs" />
                    <div className="min-w-0">
                      <div className="text-[12.5px] font-medium truncate">{label}</div>
                      <div
                        className="text-[10.5px] font-mono-tabular truncate"
                        style={{ color: "var(--ink-tertiary)" }}
                      >
                        {friend ? uid : "通过 User ID 添加"}
                      </div>
                    </div>
                  </div>
                  <button
                    type="button"
                    aria-label={`移除 ${label}`}
                    onClick={() => onChange(selectedIds.filter((id) => id !== uid))}
                    className="w-6 h-6 rounded-[6px] flex items-center justify-center bg-transparent border-0 cursor-pointer shrink-0 transition-colors hover:bg-[var(--bg-hover)]"
                    style={{ color: "var(--ink-tertiary)" }}
                  >
                    <X size={13} />
                  </button>
                </div>
              );
            })
          )}
        </div>
      </div>
    </div>
  );
}
