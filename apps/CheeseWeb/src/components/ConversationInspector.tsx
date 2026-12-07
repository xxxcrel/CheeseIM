import { useMemo, useState } from "react";
import { Bell, BellOff, Pin, ShieldBan, Trash2, UserMinus, UserPlus, X } from "lucide-react";
import { useWebStore } from "../store/webStore";
import { ReceiveOption } from "../types/im";
import { receiveOptionLabel } from "../utils/format";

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
      className="w-[280px] shrink-0 h-full flex flex-col"
      style={{
        background: "var(--bg-sidebar)",
        borderLeft: "1px solid var(--border-hairline)",
      }}
    >
      <div
        className="h-12 px-4 shrink-0 flex items-center justify-between"
        style={{ borderBottom: "1px solid var(--border-hairline)" }}
      >
        <span className="text-xs font-semibold">会话详情</span>
        <button
          type="button"
          className="editorial-icon-btn"
          onClick={() => setInspectorOpen(false)}
          title="关闭"
        >
          <X size={15} />
        </button>
      </div>

      <div className="flex-1 overflow-y-auto p-4 space-y-5">
        {/* 基本信息 */}
        <div className="space-y-1.5">
          <div className="text-sm font-semibold">{conv.title || conv.targetId}</div>
          <div className="text-xs font-mono-tabular break-all" style={{ color: "var(--ink-secondary)" }}>
            {conv.conversationId}
          </div>
          <div className="grid grid-cols-3 gap-1.5 pt-2">
            <div
              className="px-2 py-1.5 rounded-[6px]"
              style={{ background: "var(--bg-canvas)", border: "1px solid var(--border-hairline)" }}
            >
              <div className="text-[10px]" style={{ color: "var(--ink-tertiary)" }}>Max Seq</div>
              <div className="text-xs font-mono-tabular font-medium">{conv.maxSeq}</div>
            </div>
            <div
              className="px-2 py-1.5 rounded-[6px]"
              style={{ background: "var(--bg-canvas)", border: "1px solid var(--border-hairline)" }}
            >
              <div className="text-[10px]" style={{ color: "var(--ink-tertiary)" }}>已读水位</div>
              <div className="text-xs font-mono-tabular font-medium">{conv.readSeq}</div>
            </div>
            <div
              className="px-2 py-1.5 rounded-[6px]"
              style={{ background: "var(--bg-canvas)", border: "1px solid var(--border-hairline)" }}
            >
              <div className="text-[10px]" style={{ color: "var(--ink-tertiary)" }}>对端已读</div>
              <div className="text-xs font-mono-tabular font-medium">{conv.peerReadSeq}</div>
            </div>
          </div>
        </div>

        {/* 置顶与接收选项 */}
        <div className="space-y-3 pt-3" style={{ borderTop: "1px solid var(--border-hairline)" }}>
          <div className="flex items-center justify-between">
            <span className="text-xs flex items-center gap-1.5">
              <Pin size={13} style={{ color: "var(--ink-secondary)" }} />
              置顶会话
            </span>
            <button
              type="button"
              onClick={() => void setConversationPinned(conv.conversationId, !conv.pinned)}
              className="editorial-btn-secondary py-1 px-2.5 text-xs"
            >
              {conv.pinned ? "取消置顶" : "置顶"}
            </button>
          </div>

          <div className="space-y-1.5">
            <div className="text-xs" style={{ color: "var(--ink-secondary)" }}>
              消息接收策略（当前：{receiveOptionLabel(conv.receiveOpt)}）
            </div>
            <div className="grid grid-cols-3 gap-1">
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
                    onClick={() => void setConversationReceiveOpt(conv.conversationId, item.opt)}
                    className="flex flex-col items-center justify-center gap-1 py-2 rounded-[6px] text-[11px] cursor-pointer transition-colors"
                    style={{
                      background: active ? "var(--accent-soft)" : "var(--bg-canvas)",
                      color: active ? "var(--accent)" : "var(--ink-secondary)",
                      border: `1px solid ${active ? "var(--accent)" : "var(--border-hairline)"}`,
                    }}
                  >
                    <Icon size={13} />
                    {item.label}
                  </button>
                );
              })}
            </div>
          </div>
        </div>

        {/* 群成员运维（仅群聊） */}
        {conv.kind === "group" && (
          <div className="space-y-2.5 pt-3" style={{ borderTop: "1px solid var(--border-hairline)" }}>
            <div className="text-xs font-medium">群成员操作</div>
            <input
              className="editorial-input font-mono-tabular text-xs"
              value={memberInput}
              onChange={(e) => setMemberInput(e.target.value)}
              placeholder="输入用户 ID，逗号分隔"
            />
            <div className="grid grid-cols-2 gap-1.5">
              <button
                type="button"
                disabled={busy || !memberInput.trim()}
                onClick={() => void handleGroupOp("add")}
                className="editorial-btn-secondary text-xs py-1.5"
              >
                <UserPlus size={13} />
                邀请成员
              </button>
              <button
                type="button"
                disabled={busy || !memberInput.trim()}
                onClick={() => void handleGroupOp("remove")}
                className="editorial-btn-secondary text-xs py-1.5"
              >
                <UserMinus size={13} />
                移除成员
              </button>
            </div>
          </div>
        )}

        {/* 危险操作 */}
        <div className="space-y-2 pt-3" style={{ borderTop: "1px solid var(--border-hairline)" }}>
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
          {conv.kind === "group" && (
            <button
              type="button"
              onClick={() => void dismissGroup(conv.targetId)}
              className="editorial-btn-danger w-full text-xs"
            >
              <Trash2 size={13} />
              解散群聊
            </button>
          )}
          <button
            type="button"
            onClick={() => void deleteConversation(conv.conversationId)}
            className="editorial-btn-danger w-full text-xs"
          >
            <Trash2 size={13} />
            删除会话
          </button>
        </div>
      </div>
    </aside>
  );
}
