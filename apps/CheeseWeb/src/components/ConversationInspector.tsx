import { useMemo, useState } from "react";
import {
  Bell,
  BellOff,
  Pin,
  ShieldBan,
  Trash2,
  UserMinus,
  UserPlus,
  X,
} from "lucide-react";
import { useWebStore } from "../store/webStore";
import { ReceiveOption } from "../types/im";
import { receiveOptionLabel } from "../utils/format";
import { Avatar } from "./ui/Avatar";

export function ConversationInspector() {
  const inspectorOpen = useWebStore((s) => s.inspectorOpen);
  const setInspectorOpen = useWebStore((s) => s.setInspectorOpen);
  const conversations = useWebStore((s) => s.conversations);
  const activeConversationId = useWebStore((s) => s.activeConversationId);
  const setConversationPinned = useWebStore((s) => s.setConversationPinned);
  const setConversationReceiveOpt = useWebStore((s) => s.setConversationReceiveOpt);
  const deleteConversation = useWebStore((s) => s.deleteConversation);
  const blockUser = useWebStore((s) => s.blockUser);
  const addGroupMembers = useWebStore((s) => s.addGroupMembers);
  const removeGroupMembers = useWebStore((s) => s.removeGroupMembers);
  const dismissGroup = useWebStore((s) => s.dismissGroup);

  const [memberInput, setMemberInput] = useState("");
  const [busy, setBusy] = useState(false);
  const [confirmAction, setConfirmAction] = useState<null | "delete" | "dismiss">(null);

  const conv = useMemo(
    () => conversations.find((c) => c.conversationId === activeConversationId) ?? null,
    [conversations, activeConversationId],
  );

  if (!inspectorOpen || !conv) return null;

  const parseUserIds = () =>
    memberInput
      .split(/[\s,，]+/)
      .map((s) => s.trim())
      .filter(Boolean);

  const handleGroupOp = async (mode: "add" | "remove") => {
    const ids = parseUserIds();
    if (ids.length === 0) return;
    setBusy(true);
    try {
      if (mode === "add") {
        await addGroupMembers(conv.targetId, ids);
      } else {
        await removeGroupMembers(conv.targetId, ids);
      }
      setMemberInput("");
    } finally {
      setBusy(false);
    }
  };

  return (
    <aside
      aria-label="会话详情"
      className="w-[288px] shrink-0 h-full flex flex-col"
      style={{
        background: "var(--bg-sidebar)",
        borderLeft: "1px solid var(--border-hairline)",
      }}
    >
      <div
        className="h-14 px-4 shrink-0 flex items-center justify-between"
        style={{ borderBottom: "1px solid var(--border-hairline)" }}
      >
        <span className="text-[13.5px] font-semibold">会话详情</span>
        <button
          type="button"
          className="editorial-icon-btn"
          aria-label="关闭会话详情"
          onClick={() => setInspectorOpen(false)}
          title="关闭"
        >
          <X size={16} />
        </button>
      </div>

      <div className="flex-1 overflow-y-auto p-4 space-y-5">
        {/* 对象头部卡片 */}
        <div
          className="rounded-[12px] p-4 flex flex-col items-center text-center"
          style={{
            background: "var(--bg-canvas)",
            border: "1px solid var(--border-hairline)",
          }}
        >
          <Avatar
            seed={conv.targetId || conv.conversationId}
            label={conv.title || conv.targetId}
            kind={conv.kind === "group" ? "group" : "user"}
            size="xl"
            className="w-12 h-12 rounded-[12px] text-sm mb-2.5"
          />
          <div className="text-[14px] font-semibold break-all">
            {conv.title || conv.targetId}
          </div>
          <div
            className="text-[11.5px] font-mono-tabular break-all mt-1"
            style={{ color: "var(--ink-tertiary)" }}
          >
            {conv.conversationId}
          </div>
        </div>

        {/* 置顶与接收策略 */}
        <div className="space-y-3.5">
          <div
            className="rounded-[10px] px-3.5 py-3 flex items-center justify-between"
            style={{
              background: "var(--bg-canvas)",
              border: "1px solid var(--border-hairline)",
            }}
          >
            <span className="text-[13px] font-medium flex items-center gap-2">
              <Pin size={14} style={{ color: "var(--ink-secondary)" }} />
              置顶此会话
            </span>
            <button
              type="button"
              role="switch"
              aria-checked={conv.pinned}
              aria-label="置顶此会话"
              onClick={() => void setConversationPinned(conv.conversationId, !conv.pinned)}
              className={`toggle-switch ${conv.pinned ? "toggle-switch--on" : ""}`}
            >
              <span className="toggle-switch__thumb" />
            </button>
          </div>

          <div className="space-y-2">
            <div className="flex items-center justify-between text-xs px-0.5">
              <span className="font-medium" style={{ color: "var(--ink-secondary)" }}>
                消息通知策略
              </span>
              <span style={{ color: "var(--ink-tertiary)" }}>
                {receiveOptionLabel(conv.receiveOpt)}
              </span>
            </div>
            <div className="grid grid-cols-3 gap-1.5">
              {[
                { opt: ReceiveOption.RECEIVE, label: "正常", icon: Bell },
                { opt: ReceiveOption.DO_NOT_DISTURB, label: "勿扰", icon: BellOff },
                { opt: ReceiveOption.BLOCK, label: "屏蔽", icon: ShieldBan },
              ].map((item) => {
                const Icon = item.icon;
                const active = conv.receiveOpt === item.opt;
                return (
                  <button
                    key={item.opt}
                    type="button"
                    aria-pressed={active}
                    onClick={() => void setConversationReceiveOpt(conv.conversationId, item.opt)}
                    className="flex flex-col items-center justify-center gap-1 py-2.5 rounded-[9px] text-xs font-medium cursor-pointer transition-colors"
                    style={{
                      background: active ? "var(--accent-soft)" : "var(--bg-canvas)",
                      color: active ? "var(--accent)" : "var(--ink-secondary)",
                      border: `1px solid ${active ? "var(--accent)" : "var(--border-hairline)"}`,
                    }}
                  >
                    <Icon size={14} />
                    {item.label}
                  </button>
                );
              })}
            </div>
          </div>
        </div>

        {/* 群成员运维（仅群聊） */}
        {conv.kind === "group" && (
          <div className="space-y-2.5 pt-3.5" style={{ borderTop: "1px solid var(--border-hairline)" }}>
            <div className="text-xs font-semibold" style={{ color: "var(--ink-secondary)" }}>
              群成员管理
            </div>
            <input
              aria-label="群成员 User ID"
              className="editorial-input font-mono-tabular text-xs"
              value={memberInput}
              onChange={(e) => setMemberInput(e.target.value)}
              placeholder="输入 User ID，逗号分隔"
            />
            <div className="grid grid-cols-2 gap-2">
              <button
                type="button"
                disabled={busy || !memberInput.trim()}
                onClick={() => void handleGroupOp("add")}
                className="editorial-btn-secondary text-xs py-2"
              >
                <UserPlus size={13} />
                邀请成员
              </button>
              <button
                type="button"
                disabled={busy || !memberInput.trim()}
                onClick={() => void handleGroupOp("remove")}
                className="editorial-btn-secondary text-xs py-2"
              >
                <UserMinus size={13} />
                移除成员
              </button>
            </div>
          </div>
        )}

        {/* 同步水位信息 */}
        <div className="space-y-2 pt-3.5" style={{ borderTop: "1px solid var(--border-hairline)" }}>
          <div className="text-xs font-semibold" style={{ color: "var(--ink-secondary)" }}>
            同步水位
          </div>
          <div className="grid grid-cols-3 gap-1.5">
            {[
              { label: "Max Seq", value: conv.maxSeq },
              { label: "已读水位", value: conv.readSeq },
              { label: "对端已读", value: conv.peerReadSeq },
            ].map((stat) => (
              <div
                key={stat.label}
                className="px-2.5 py-2 rounded-[8px]"
                style={{
                  background: "var(--bg-canvas)",
                  border: "1px solid var(--border-hairline)",
                }}
              >
                <div className="text-[11px]" style={{ color: "var(--ink-tertiary)" }}>
                  {stat.label}
                </div>
                <div className="text-[13px] font-mono-tabular font-semibold mt-0.5">
                  {stat.value}
                </div>
              </div>
            ))}
          </div>
        </div>

        {/* 危险操作（带内联二次确认） */}
        <div className="space-y-2 pt-3.5" style={{ borderTop: "1px solid var(--border-hairline)" }}>
          {conv.kind === "direct" && (
            <button
              type="button"
              onClick={() => void blockUser(conv.targetId)}
              className="editorial-btn-secondary w-full text-xs"
            >
              <ShieldBan size={13} />
              拉黑对方 ({conv.targetId})
            </button>
          )}

          {conv.kind === "group" &&
            (confirmAction === "dismiss" ? (
              <div
                className="rounded-[9px] p-2.5 space-y-2"
                style={{
                  background: "var(--status-danger-bg)",
                  border: "1px solid var(--status-danger)",
                }}
              >
                <p className="text-xs m-0 font-medium" style={{ color: "var(--status-danger)" }}>
                  确认解散此群聊？此操作不可撤销。
                </p>
                <div className="flex gap-1.5">
                  <button
                    type="button"
                    className="editorial-btn-secondary flex-1 text-xs py-1"
                    onClick={() => setConfirmAction(null)}
                  >
                    取消
                  </button>
                  <button
                    type="button"
                    className="editorial-btn-danger flex-1 text-xs py-1"
                    onClick={() => {
                      setConfirmAction(null);
                      void dismissGroup(conv.targetId);
                    }}
                  >
                    确认解散
                  </button>
                </div>
              </div>
            ) : (
              <button
                type="button"
                onClick={() => setConfirmAction("dismiss")}
                className="editorial-btn-danger w-full text-xs"
              >
                <Trash2 size={13} />
                解散群聊
              </button>
            ))}

          {confirmAction === "delete" ? (
            <div
              className="rounded-[9px] p-2.5 space-y-2"
              style={{
                background: "var(--status-danger-bg)",
                border: "1px solid var(--status-danger)",
              }}
            >
              <p className="text-xs m-0 font-medium" style={{ color: "var(--status-danger)" }}>
                确认移除会话及本地缓存？
              </p>
              <div className="flex gap-1.5">
                <button
                  type="button"
                  className="editorial-btn-secondary flex-1 text-xs py-1"
                  onClick={() => setConfirmAction(null)}
                >
                  取消
                </button>
                <button
                  type="button"
                  className="editorial-btn-danger flex-1 text-xs py-1"
                  onClick={() => {
                    setConfirmAction(null);
                    void deleteConversation(conv.conversationId);
                  }}
                >
                  确认删除
                </button>
              </div>
            </div>
          ) : (
            <button
              type="button"
              onClick={() => setConfirmAction("delete")}
              className="editorial-btn-danger w-full text-xs"
            >
              <Trash2 size={13} />
              删除会话
            </button>
          )}
        </div>
      </div>
    </aside>
  );
}
