import { useMemo, useState } from "react";
import {
  Bell,
  BellOff,
  Pin,
  ShieldBan,
  Trash2,
  X,
} from "lucide-react";
import { useIMStore } from "../context/IMStoreContext";
import { ReceiveOption } from "../types/im";
import { receiveOptionLabel } from "../utils/format";
import { GroupManagementSection } from "./GroupManagementSection";
import { Avatar } from "./ui/Avatar";
import {
  AdaptiveButton,
  AdaptiveSegmentedControl,
  AdaptiveSwitch,
} from "./ui/glass/AdaptiveControls";

export function ConversationInspector() {
  const inspectorOpen = useIMStore((s) => s.inspectorOpen);
  const setInspectorOpen = useIMStore((s) => s.setInspectorOpen);
  const conversations = useIMStore((s) => s.conversations);
  const activeConversationId = useIMStore((s) => s.activeConversationId);
  const roster = useIMStore((s) => s.roster);
  const userAvatars = useIMStore((s) => s.userAvatars);
  const setConversationPinned = useIMStore((s) => s.setConversationPinned);
  const setConversationReceiveOpt = useIMStore((s) => s.setConversationReceiveOpt);
  const deleteConversation = useIMStore((s) => s.deleteConversation);
  const blockUser = useIMStore((s) => s.blockUser);

  const [confirmDelete, setConfirmDelete] = useState(false);

  const conv = useMemo(
    () => conversations.find((c) => c.conversationId === activeConversationId) ?? null,
    [conversations, activeConversationId],
  );

  if (!inspectorOpen || !conv) return null;

  const convAvatar =
    conv.avatarUrl ||
    (conv.kind === "group"
      ? roster.groups.find((g) => g.groupId === conv.targetId)?.avatarUrl
      : userAvatars?.[conv.targetId] ||
        roster.friends.find((f) => f.userId === conv.targetId)?.avatarUrl);

  return (
    <aside
      aria-label="会话详情"
      className="w-[304px] shrink-0 h-full flex flex-col"
      style={{
        background: "var(--bg-sidebar)",
        borderLeft: "1px solid var(--border-hairline)",
      }}
    >
      <div
        className="h-[60px] px-4 shrink-0 flex items-center justify-between"
        style={{ borderBottom: "1px solid var(--border-hairline)" }}
      >
        <span className="text-[13.5px] font-semibold">
          {conv.kind === "group" ? "群聊详情与管理" : "会话详情"}
        </span>
        <AdaptiveButton
          variant="subtle"
          glassSize="sm"
          glassIconOnly
          aria-label="关闭会话详情"
          onClick={() => setInspectorOpen(false)}
          title="关闭"
        >
          <X size={16} />
        </AdaptiveButton>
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
            src={convAvatar}
            kind={conv.kind === "group" ? "group" : "user"}
            size="xl"
            className="w-12 h-12 rounded-[12px] text-sm mb-2.5"
          />
          <div className="text-[14px] font-semibold break-all">
            {conv.title || conv.targetId}
          </div>
          {conv.kind === "group" && conv.dismissed && (
            <span
              className="mt-1.5 text-[11px] font-medium px-2 py-0.5 rounded-full"
              style={{
                background: "var(--status-danger-bg)",
                color: "var(--status-danger)",
              }}
            >
              该群聊已解散
            </span>
          )}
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
            <AdaptiveSwitch
              checked={conv.pinned}
              ariaLabel="置顶此会话"
              onChange={(next) => void setConversationPinned(conv.conversationId, next)}
            />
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
            <AdaptiveSegmentedControl<string>
              ariaLabel="消息通知策略"
              fullWidth
              size="sm"
              value={String(conv.receiveOpt)}
              onValueChange={(next) =>
                void setConversationReceiveOpt(conv.conversationId, Number(next))
              }
              options={[
                { value: String(ReceiveOption.RECEIVE), label: "正常", icon: <Bell size={13} /> },
                {
                  value: String(ReceiveOption.DO_NOT_DISTURB),
                  label: "勿扰",
                  icon: <BellOff size={13} />,
                },
                { value: String(ReceiveOption.BLOCK), label: "屏蔽", icon: <ShieldBan size={13} /> },
              ]}
            />
          </div>
        </div>

        {/* 群聊资料、群公告、群成员权限与角色感知退群/解散 */}
        {conv.kind === "group" && !conv.dismissed && (
          <div className="pt-3.5" style={{ borderTop: "1px solid var(--border-hairline)" }}>
            <GroupManagementSection
              groupId={conv.targetId}
              fallbackName={conv.title || conv.targetId}
              fallbackAvatarUrl={convAvatar}
              dismissed={Boolean(conv.dismissed)}
              compact
              onGroupExited={() => setInspectorOpen(false)}
            />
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

        {/* 单聊拉黑与删除会话 */}
        <div className="space-y-2.5 pt-3.5" style={{ borderTop: "1px solid var(--border-hairline)" }}>
          {conv.kind === "direct" && (
            <AdaptiveButton
              variant="secondary"
              glassSize="md"
              className="w-full"
              onClick={() => void blockUser(conv.targetId)}
            >
              <ShieldBan size={14} />
              拉黑对方 ({conv.targetId})
            </AdaptiveButton>
          )}

          {confirmDelete ? (
            <div
              className="rounded-[12px] p-2.5 space-y-2"
              style={{
                background: "var(--status-danger-bg)",
                border: "1px solid var(--btn-danger-border)",
              }}
            >
              <p className="text-xs m-0 font-medium" style={{ color: "var(--status-danger)" }}>
                确认移除会话及本地缓存？
              </p>
              <div className="flex gap-2">
                <AdaptiveButton
                  variant="secondary"
                  glassSize="sm"
                  className="flex-1"
                  onClick={() => setConfirmDelete(false)}
                >
                  取消
                </AdaptiveButton>
                <AdaptiveButton
                  variant="danger"
                  glassSize="sm"
                  className="flex-1"
                  onClick={() => {
                    setConfirmDelete(false);
                    void deleteConversation(conv.conversationId);
                  }}
                >
                  确认删除
                </AdaptiveButton>
              </div>
            </div>
          ) : (
            <AdaptiveButton
              variant="danger"
              glassSize="md"
              className="w-full"
              onClick={() => setConfirmDelete(true)}
            >
              <Trash2 size={14} />
              删除会话
            </AdaptiveButton>
          )}
        </div>
      </div>
    </aside>
  );
}
