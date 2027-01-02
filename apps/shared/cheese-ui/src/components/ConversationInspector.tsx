import { useMemo, useState } from "react";
import {
  Bell,
  BellOff,
  FileText,
  Image as ImageIcon,
  Mic,
  Pin,
  ShieldBan,
  Trash2,
  X,
} from "lucide-react";
import { useIMStore } from "../context/IMStoreContext";
import { InspectorSection, SurfaceCard, SyncWatermarkCard } from "../primitives";
import { ContentType, ReceiveOption } from "../types/im";
import { receiveOptionLabel } from "../utils/format";
import { GroupManagementSection } from "./GroupManagementSection";
import { Avatar } from "./ui/Avatar";
import {
  AdaptiveButton,
  AdaptiveSegmentedControl,
  AdaptiveSwitch,
} from "./ui/glass/AdaptiveControls";

type InspectorTab = "overview" | "settings";

export function ConversationInspector() {
  const inspectorOpen = useIMStore((s) => s.inspectorOpen);
  const setInspectorOpen = useIMStore((s) => s.setInspectorOpen);
  const conversations = useIMStore((s) => s.conversations);
  const activeConversationId = useIMStore((s) => s.activeConversationId);
  const activeMessages = useIMStore((s) => s.activeMessages);
  const roster = useIMStore((s) => s.roster);
  const userAvatars = useIMStore((s) => s.userAvatars);
  const setConversationPinned = useIMStore((s) => s.setConversationPinned);
  const setConversationReceiveOpt = useIMStore((s) => s.setConversationReceiveOpt);
  const deleteConversation = useIMStore((s) => s.deleteConversation);
  const blockUser = useIMStore((s) => s.blockUser);

  const [activeTab, setActiveTab] = useState<InspectorTab>("overview");
  const [confirmDelete, setConfirmDelete] = useState(false);

  const conv = useMemo(
    () => conversations.find((c) => c.conversationId === activeConversationId) ?? null,
    [conversations, activeConversationId],
  );

  const resourceStats = useMemo(() => {
    let files = 0;
    let images = 0;
    let voices = 0;
    for (const msg of activeMessages) {
      if (msg.revoked) continue;
      if (msg.contentType === ContentType.FILE) files += 1;
      else if (msg.contentType === ContentType.IMAGE || msg.contentType === ContentType.VIDEO) {
        images += 1;
      } else if (msg.contentType === ContentType.VOICE) voices += 1;
    }
    return { files, images, voices };
  }, [activeMessages]);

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
        className="h-[60px] px-4 shrink-0 flex items-center justify-between gap-2.5"
        style={{ borderBottom: "1px solid var(--border-hairline)" }}
      >
        <div className="flex-1 min-w-0">
          <AdaptiveSegmentedControl<InspectorTab>
            ariaLabel="会话详情标签"
            roleMode="tablist"
            fullWidth
            size="sm"
            value={activeTab}
            onValueChange={(next) => {
              setActiveTab(next);
              if (next !== "settings") {
                setConfirmDelete(false);
              }
            }}
            options={[
              { value: "overview", label: "概览" },
              { value: "settings", label: "设置" },
            ]}
          />
        </div>
        <AdaptiveButton
          variant="subtle"
          glassSize="sm"
          glassIconOnly
          aria-label="关闭会话详情"
          onClick={() => setInspectorOpen(false)}
          title="关闭"
        >
          <X size={16} strokeWidth={1.5} />
        </AdaptiveButton>
      </div>

      <div className="flex-1 overflow-y-auto p-4 space-y-5">
        {activeTab === "overview" ? (
          <>
            {/* 对象头部卡片 */}
            <SurfaceCard padding={16} radius={12} className="flex flex-col items-center text-center">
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
            </SurfaceCard>

            {/* 群聊资料、群公告、群成员权限与角色感知退群/解散 */}
            {conv.kind === "group" && !conv.dismissed && (
              <InspectorSection divider>
                <GroupManagementSection
                  groupId={conv.targetId}
                  fallbackName={conv.title || conv.targetId}
                  fallbackAvatarUrl={convAvatar}
                  dismissed={Boolean(conv.dismissed)}
                  compact
                  onGroupExited={() => setInspectorOpen(false)}
                />
              </InspectorSection>
            )}

            {/* 会话资源摘要（基于已加载的 activeMessages 本地聚合，无额外请求） */}
            <InspectorSection title="已加载资源" divider>
              <div className="grid grid-cols-3 gap-1.5">
                {[
                  {
                    label: "文件",
                    value: resourceStats.files,
                    icon: <FileText size={14} strokeWidth={1.5} />,
                  },
                  {
                    label: "图片/视频",
                    value: resourceStats.images,
                    icon: <ImageIcon size={14} strokeWidth={1.5} />,
                  },
                  {
                    label: "语音",
                    value: resourceStats.voices,
                    icon: <Mic size={14} strokeWidth={1.5} />,
                  },
                ].map((item) => (
                  <SurfaceCard
                    key={item.label}
                    padding="10px 8px"
                    radius={10}
                    className="flex flex-col items-center text-center gap-1"
                  >
                    <span style={{ color: "var(--ink-secondary)" }}>{item.icon}</span>
                    <span className="text-[13px] font-mono-tabular font-semibold">
                      {item.value}
                    </span>
                    <span className="text-[10.5px]" style={{ color: "var(--ink-tertiary)" }}>
                      {item.label}
                    </span>
                  </SurfaceCard>
                ))}
              </div>
            </InspectorSection>
          </>
        ) : (
          <>
            {/* 置顶与接收策略 */}
            <div className="space-y-3.5">
              <SurfaceCard
                padding="12px 14px"
                radius={10}
                className="flex items-center justify-between"
              >
                <span className="text-[13px] font-medium flex items-center gap-2">
                  <Pin size={14} strokeWidth={1.5} style={{ color: "var(--ink-secondary)" }} />
                  置顶此会话
                </span>
                <AdaptiveSwitch
                  checked={conv.pinned}
                  ariaLabel="置顶此会话"
                  onChange={(next) => void setConversationPinned(conv.conversationId, next)}
                />
              </SurfaceCard>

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
                    {
                      value: String(ReceiveOption.RECEIVE),
                      label: "正常",
                      icon: <Bell size={13} strokeWidth={1.5} />,
                    },
                    {
                      value: String(ReceiveOption.DO_NOT_DISTURB),
                      label: "勿扰",
                      icon: <BellOff size={13} strokeWidth={1.5} />,
                    },
                    {
                      value: String(ReceiveOption.BLOCK),
                      label: "屏蔽",
                      icon: <ShieldBan size={13} strokeWidth={1.5} />,
                    },
                  ]}
                />
              </div>
            </div>

            {/* 同步水位信息 */}
            <InspectorSection title="同步水位" divider>
              <SyncWatermarkCard
                items={[
                  { label: "Max Seq", value: conv.maxSeq },
                  { label: "已读水位", value: conv.readSeq },
                  { label: "对端送达", value: conv.peerDeliveredSeq },
                  { label: "对端已读", value: conv.peerReadSeq },
                ]}
              />
            </InspectorSection>

            {/* 单聊拉黑与删除会话 */}
            <InspectorSection divider>
              <div className="space-y-2.5">
                {conv.kind === "direct" && (
                  <AdaptiveButton
                    variant="secondary"
                    glassSize="md"
                    className="w-full"
                    onClick={() => void blockUser(conv.targetId)}
                  >
                    <ShieldBan size={14} strokeWidth={1.5} />
                    拉黑对方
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
                    <Trash2 size={14} strokeWidth={1.5} />
                    删除会话
                  </AdaptiveButton>
                )}
              </div>
            </InspectorSection>
          </>
        )}
      </div>
    </aside>
  );
}
