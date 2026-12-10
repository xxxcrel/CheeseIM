import { useEffect, useRef, useState } from "react";
import {
  ArrowUp,
  Code2,
  FileUp,
  Image as ImageIcon,
  Mic,
  Paperclip,
  Smile,
  X,
} from "lucide-react";
import type { SendKeyMode } from "../types/im";
import {
  AdaptiveButton,
  AdaptiveButtonGroup,
  AdaptiveCard,
  useLiquidGlassEnabled,
} from "./ui/glass/AdaptiveControls";

type ComposerPopover = "none" | "emoji" | "attach";

const EMOJI_GROUPS: Array<{ id: string; label: string; items: string[] }> = [
  {
    id: "common",
    label: "常用",
    items: [
      "😀", "😄", "😂", "🥹", "😊", "😉", "😎", "🤔",
      "😮", "😅", "😭", "😤", "🥳", "🤝", "👍", "👏",
      "🙏", "👌", "🔥", "✨", "🎉", "❤️", "💯", "🚀",
    ],
  },
  {
    id: "faces",
    label: "表情",
    items: [
      "🙂", "🙃", "😌", "😍", "🥰", "😋", "😜", "🤪",
      "🤨", "🧐", "🤓", "😏", "😴", "🤯", "😳", "🥺",
      "😬", "🫠", "🫡", "🤗", "🤭", "🤫", "😶", "🥱",
    ],
  },
  {
    id: "gestures",
    label: "手势",
    items: [
      "👋", "🤚", "✋", "🤙", "✌️", "🤞", "🤟", "🤘",
      "👊", "✊", "🤛", "🤜", "🙌", "🫶", "💪", "👀",
      "🫡", "🙇", "🤷", "🤦", "🙆", "🙅", "💅", "✍️",
    ],
  },
  {
    id: "objects",
    label: "工作",
    items: [
      "💻", "📱", "⌨️", "🖥️", "📎", "📌", "📝", "📁",
      "📊", "📈", "🔍", "🔔", "⏰", "☕", "🍵", "🍕",
      "⚡", "🌟", "🎯", "🏆", "🛠️", "🔒", "✅", "❌",
    ],
  },
];

export interface ReplyPreview {
  serverMsgId: string;
  senderName: string;
  preview: string;
}

export interface ChatComposerProps {
  conversationId: string;
  conversationTitle: string;
  draft: string;
  sendKey: SendKeyMode;
  replyTarget: ReplyPreview | null;
  focusTrigger: number;
  onDraftChange: (text: string) => void;
  onSend: (text: string) => void;
  onTyping: (starting: boolean) => void;
  onClearReply: () => void;
  onInfoToast: (text: string) => void;
}

/**
 * 会话输入区模块：封装自适应高度文本框、输入中状态节流、引用回复条、
 * 表情选择浮层与附件/代码扩展菜单。
 */
export function ChatComposer({
  conversationId,
  conversationTitle,
  draft,
  sendKey,
  replyTarget,
  focusTrigger,
  onDraftChange,
  onSend,
  onTyping,
  onClearReply,
  onInfoToast,
}: ChatComposerProps) {
  const [popover, setPopover] = useState<ComposerPopover>("none");
  const [emojiGroupId, setEmojiGroupId] = useState("common");
  const liquidGlass = useLiquidGlassEnabled();

  const areaRef = useRef<HTMLDivElement | null>(null);
  const textareaRef = useRef<HTMLTextAreaElement | null>(null);
  const typingStopTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);
  const lastTypingSentAtRef = useRef(0);

  // 切换会话时重置输入浮层、清理输入中计时器并聚焦输入框
  useEffect(() => {
    setPopover("none");
    if (textareaRef.current) {
      textareaRef.current.focus();
      textareaRef.current.style.height = "auto";
    }
    return () => {
      if (typingStopTimerRef.current) {
        clearTimeout(typingStopTimerRef.current);
        typingStopTimerRef.current = null;
      }
    };
  }, [conversationId]);

  // 点击引用回复时外部触发聚焦
  useEffect(() => {
    if (focusTrigger > 0) {
      textareaRef.current?.focus();
    }
  }, [focusTrigger]);

  // 根据草稿内容自适应调整输入框高度（单行起步，最高 132px）
  useEffect(() => {
    const el = textareaRef.current;
    if (!el) return;
    el.style.height = "auto";
    el.style.height = `${Math.min(el.scrollHeight, 132)}px`;
  }, [draft]);

  // 点击外部或按 Esc 关闭表情 / 附件浮层
  useEffect(() => {
    if (popover === "none") return;
    const onPointerDown = (e: MouseEvent) => {
      if (areaRef.current && !areaRef.current.contains(e.target as Node)) {
        setPopover("none");
      }
    };
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === "Escape") {
        setPopover("none");
      }
    };
    window.addEventListener("mousedown", onPointerDown);
    window.addEventListener("keydown", onKeyDown);
    return () => {
      window.removeEventListener("mousedown", onPointerDown);
      window.removeEventListener("keydown", onKeyDown);
    };
  }, [popover]);

  const handleTextChange = (val: string) => {
    onDraftChange(val);
    const now = Date.now();
    if (val.trim() && now - lastTypingSentAtRef.current > 3500) {
      lastTypingSentAtRef.current = now;
      onTyping(true);
    }
    if (typingStopTimerRef.current) clearTimeout(typingStopTimerRef.current);
    typingStopTimerRef.current = setTimeout(() => {
      onTyping(false);
    }, 4000);
  };

  const handleSend = () => {
    const trimmed = draft.trim();
    if (!trimmed) return;
    setPopover("none");
    if (typingStopTimerRef.current) {
      clearTimeout(typingStopTimerRef.current);
      typingStopTimerRef.current = null;
    }
    onTyping(false);
    onSend(trimmed);
  };

  const insertSnippet = (snippet: string, cursorBackOffset = 0) => {
    const el = textareaRef.current;
    if (!el) {
      handleTextChange(draft + snippet);
      return;
    }
    const start = el.selectionStart ?? draft.length;
    const end = el.selectionEnd ?? draft.length;
    const next = draft.slice(0, start) + snippet + draft.slice(end);
    handleTextChange(next);
    const nextPos = start + snippet.length - cursorBackOffset;
    requestAnimationFrame(() => {
      el.focus();
      el.setSelectionRange(nextPos, nextPos);
    });
  };

  const handleKeyDown = (e: React.KeyboardEvent<HTMLTextAreaElement>) => {
    if (e.nativeEvent.isComposing) return;
    if (sendKey === "enter") {
      if (e.key === "Enter" && !e.shiftKey) {
        e.preventDefault();
        handleSend();
      }
    } else if (e.key === "Enter" && (e.metaKey || e.ctrlKey)) {
      e.preventDefault();
      handleSend();
    }
  };

  const currentEmojiItems =
    (EMOJI_GROUPS.find((g) => g.id === emojiGroupId) ?? EMOJI_GROUPS[0]).items;

  return (
    <div
      ref={areaRef}
      className="relative shrink-0 px-5 pb-4 pt-1.5"
      style={{ background: "var(--bg-canvas-subtle)" }}
    >
      {/* 表情包浮层 */}
      {popover === "emoji" && (
        <AdaptiveCard
          role="dialog"
          aria-label="选择表情"
          glassTint={0.88}
          glassBlur={12}
          glassClassName="!rounded-[16px]"
          className="absolute bottom-[calc(100%-2px)] left-5 z-30 w-[332px] rounded-[14px] p-3 animate-modal-in"
          plainStyle={{
            background: "var(--bg-elevated)",
            border: "1px solid var(--border-strong)",
            boxShadow: "var(--shadow-floating)",
          }}
        >
          <div className="flex items-center gap-1 mb-2.5">
            {EMOJI_GROUPS.map((group) => {
              const active = group.id === emojiGroupId;
              return (
                <button
                  key={group.id}
                  type="button"
                  onClick={() => setEmojiGroupId(group.id)}
                  className="px-2.5 py-1 rounded-[7px] text-xs font-medium border-0 cursor-pointer transition-colors"
                  style={{
                    background: active ? "var(--accent-soft)" : "transparent",
                    color: active ? "var(--accent)" : "var(--ink-secondary)",
                  }}
                >
                  {group.label}
                </button>
              );
            })}
          </div>
          <div className="grid grid-cols-8 gap-1">
            {currentEmojiItems.map((emoji) => (
              <button
                key={emoji}
                type="button"
                onClick={() => insertSnippet(emoji)}
                className="emoji-cell-btn"
                title={`插入 ${emoji}`}
              >
                {emoji}
              </button>
            ))}
          </div>
        </AdaptiveCard>
      )}

      {/* 附件与高级输入菜单 */}
      {popover === "attach" && (
        <AdaptiveCard
          role="menu"
          aria-label="附件与更多功能"
          glassTint={0.88}
          glassBlur={12}
          glassClassName="!rounded-[16px]"
          className="absolute bottom-[calc(100%-2px)] left-14 z-30 w-[236px] rounded-[14px] p-1.5 animate-modal-in"
          plainStyle={{
            background: "var(--bg-elevated)",
            border: "1px solid var(--border-strong)",
            boxShadow: "var(--shadow-floating)",
          }}
        >
          <button
            type="button"
            role="menuitem"
            className="menu-item-btn"
            onClick={() => {
              setPopover("none");
              onInfoToast("图片上传功能规划中，后续将支持拖拽与原图预览");
            }}
          >
            <span className="inline-flex items-center gap-2.5 text-[13px]">
              <ImageIcon size={15} style={{ color: "var(--ink-secondary)" }} />
              发送图片
            </span>
            <span
              className="text-[10.5px] px-1.5 py-0.5 rounded-[5px]"
              style={{ background: "var(--bg-surface)", color: "var(--ink-tertiary)" }}
            >
              规划中
            </span>
          </button>

          <button
            type="button"
            role="menuitem"
            className="menu-item-btn"
            onClick={() => {
              setPopover("none");
              onInfoToast("文件传输功能规划中，后续将支持大文件上传与进度展示");
            }}
          >
            <span className="inline-flex items-center gap-2.5 text-[13px]">
              <FileUp size={15} style={{ color: "var(--ink-secondary)" }} />
              发送文件
            </span>
            <span
              className="text-[10.5px] px-1.5 py-0.5 rounded-[5px]"
              style={{ background: "var(--bg-surface)", color: "var(--ink-tertiary)" }}
            >
              规划中
            </span>
          </button>

          <button
            type="button"
            role="menuitem"
            className="menu-item-btn"
            onClick={() => {
              setPopover("none");
              onInfoToast("语音消息录制功能规划中");
            }}
          >
            <span className="inline-flex items-center gap-2.5 text-[13px]">
              <Mic size={15} style={{ color: "var(--ink-secondary)" }} />
              语音消息
            </span>
            <span
              className="text-[10.5px] px-1.5 py-0.5 rounded-[5px]"
              style={{ background: "var(--bg-surface)", color: "var(--ink-tertiary)" }}
            >
              规划中
            </span>
          </button>

          <div className="my-1 h-px" style={{ background: "var(--border-hairline)" }} />

          <button
            type="button"
            role="menuitem"
            className="menu-item-btn"
            onClick={() => {
              setPopover("none");
              insertSnippet("```\n\n```", 4);
            }}
          >
            <span className="inline-flex items-center gap-2.5 text-[13px]">
              <Code2 size={15} style={{ color: "var(--accent)" }} />
              插入代码块
            </span>
            <span className="text-[10.5px] font-mono-tabular" style={{ color: "var(--ink-tertiary)" }}>
              ```
            </span>
          </button>
        </AdaptiveCard>
      )}

      {/* 引用回复预览条 */}
      {replyTarget && (
        <div
          className="mb-2 px-3.5 py-2 rounded-[10px] flex items-center justify-between gap-2 text-xs"
          style={{
            background: "var(--bg-canvas)",
            border: "1px solid var(--border-hairline)",
            color: "var(--ink-secondary)",
            boxShadow: "var(--shadow-subtle)",
          }}
        >
          <div className="min-w-0 truncate">
            <span className="font-semibold" style={{ color: "var(--ink-primary)" }}>
              回复 {replyTarget.senderName}：
            </span>
            {replyTarget.preview}
          </div>
          <button
            type="button"
            aria-label="取消引用回复"
            onClick={onClearReply}
            className="p-1 rounded bg-transparent border-0 cursor-pointer"
            style={{ color: "var(--ink-tertiary)" }}
          >
            <X size={14} />
          </button>
        </div>
      )}

      {/* 悬浮输入胶囊 */}
      <div className={`composer-pill ${liquidGlass ? "p-1.5" : "pl-2.5 pr-2.5 py-2"} flex items-end gap-2.5`}>
        <div className={`flex items-center gap-0.5 shrink-0 ${liquidGlass ? "" : "pb-0.5"}`}>
          {liquidGlass ? (
            <AdaptiveButtonGroup
              ariaLabel="输入工具"
              glassSize="md"
              items={[
                {
                  key: "emoji",
                  ariaLabel: "表情包",
                  title: "表情",
                  active: popover === "emoji",
                  icon: <Smile size={18} />,
                  onClick: () => setPopover((prev) => (prev === "emoji" ? "none" : "emoji")),
                },
                {
                  key: "attach",
                  ariaLabel: "上传附件与更多功能",
                  title: "附件与更多功能",
                  active: popover === "attach",
                  icon: <Paperclip size={17} />,
                  onClick: () => setPopover((prev) => (prev === "attach" ? "none" : "attach")),
                },
              ]}
            />
          ) : (
            <>
              <button
                type="button"
                aria-label="表情包"
                aria-expanded={popover === "emoji"}
                title="表情"
                onClick={() => setPopover((prev) => (prev === "emoji" ? "none" : "emoji"))}
                className="editorial-icon-btn w-8 h-8"
                style={
                  popover === "emoji"
                    ? { background: "var(--accent-soft)", color: "var(--accent)" }
                    : undefined
                }
              >
                <Smile size={18} />
              </button>
              <button
                type="button"
                aria-label="上传附件与更多功能"
                aria-expanded={popover === "attach"}
                title="附件与更多功能"
                onClick={() => setPopover((prev) => (prev === "attach" ? "none" : "attach"))}
                className="editorial-icon-btn w-8 h-8"
                style={
                  popover === "attach"
                    ? { background: "var(--accent-soft)", color: "var(--accent)" }
                    : undefined
                }
              >
                <Paperclip size={17} />
              </button>
            </>
          )}
        </div>

        <textarea
          ref={textareaRef}
          rows={1}
          value={draft}
          aria-label="消息输入框"
          onChange={(e) => handleTextChange(e.target.value)}
          onKeyDown={handleKeyDown}
          placeholder={
            sendKey === "enter"
              ? `给 ${conversationTitle} 发消息（Enter 发送）...`
              : `给 ${conversationTitle} 发消息（⌘/Ctrl+Enter 发送）...`
          }
          className={`composer-textarea ${liquidGlass ? "py-[9px] px-1" : "py-1.5 px-1"}`}
        />

        {liquidGlass ? (
          <AdaptiveButton
            variant={draft.trim() ? "primary" : "subtle"}
            glassSize="md"
            glassIconOnly
            disabled={!draft.trim()}
            onClick={handleSend}
            aria-label="发送消息"
            title={
              sendKey === "enter"
                ? "发送（Enter 发送 · Shift+Enter 换行）"
                : "发送（⌘/Ctrl+Enter）"
            }
            className="shrink-0"
          >
            <ArrowUp size={18} strokeWidth={2.3} />
          </AdaptiveButton>
        ) : (
          <button
            type="button"
            disabled={!draft.trim()}
            onClick={handleSend}
            aria-label="发送消息"
            title={
              sendKey === "enter"
                ? "发送（Enter 发送 · Shift+Enter 换行）"
                : "发送（⌘/Ctrl+Enter）"
            }
            className="composer-send-btn"
          >
            <ArrowUp size={17} strokeWidth={2.3} />
          </button>
        )}
      </div>
    </div>
  );
}
