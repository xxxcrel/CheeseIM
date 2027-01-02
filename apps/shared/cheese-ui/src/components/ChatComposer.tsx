import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import {
  ArrowUp,
  Code2,
  FileUp,
  Image as ImageIcon,
  Loader2,
  Mic,
  Paperclip,
  Smile,
  Trash2,
  X,
} from "lucide-react";
import {
  BotBrandAvatar,
  EMOJI_GROUPS,
  isAgentBot,
  resolveBotIconPreset,
} from "../primitives";
import type { MediaTypeName, SendKeyMode } from "../types/im";
import { inferMediaTypeFromFile } from "../utils/media";
import {
  AdaptiveButton,
  AdaptiveButtonGroup,
  AdaptiveCard,
  useLiquidGlassEnabled,
} from "./ui/glass/AdaptiveControls";

type ComposerPopover = "none" | "emoji" | "attach";

export interface ReplyPreview {
  serverMsgId: string;
  senderName: string;
  preview: string;
}

export interface MentionCandidate {
  userId: string;
  displayName: string;
  isBot?: boolean;
}

export interface ChatComposerProps {
  conversationId: string;
  conversationTitle: string;
  draft: string;
  sendKey: SendKeyMode;
  replyTarget: ReplyPreview | null;
  focusTrigger: number;
  mentionCandidates?: MentionCandidate[];
  onDraftChange: (text: string) => void;
  onSend: (text: string) => void;
  onSendFile?: (
    file: File,
    mediaType?: MediaTypeName,
    meta?: { durationMs?: number },
  ) => Promise<void> | void;
  onTyping: (starting: boolean) => void;
  onClearReply: () => void;
  onInfoToast: (text: string) => void;
  /** 输入框底部的紧凑胶囊栏（个人 Agent Thread 切换引擎 / Worktree / 权限 / /new） */
  footerBar?: React.ReactNode;
}

const MAX_VOICE_DURATION_MS = 60_000;
const MIN_VOICE_DURATION_MS = 800;
const VOICE_WAVE_BAR_COUNT = 20;

const PREFERRED_VOICE_MIMES: Array<{ mime: string; ext: string }> = [
  { mime: "audio/webm;codecs=opus", ext: "webm" },
  { mime: "audio/webm", ext: "webm" },
  { mime: "audio/ogg;codecs=opus", ext: "ogg" },
  { mime: "audio/mp4", ext: "m4a" },
];

function pickVoiceMime(): { mime: string; ext: string } {
  if (typeof MediaRecorder !== "undefined" && typeof MediaRecorder.isTypeSupported === "function") {
    for (const candidate of PREFERRED_VOICE_MIMES) {
      if (MediaRecorder.isTypeSupported(candidate.mime)) {
        return candidate;
      }
    }
  }
  return { mime: "audio/webm", ext: "webm" };
}

function formatRecordingTimer(ms: number): string {
  const totalSec = Math.max(0, Math.floor(ms / 1000));
  const min = Math.floor(totalSec / 60);
  const sec = totalSec % 60;
  return `${min}:${sec < 10 ? "0" : ""}${sec}`;
}

/**
 * 会话输入区模块：封装自适应高度文本框、输入中状态节流、引用回复条、
 * 表情选择浮层、语音录制控制条与附件/代码扩展菜单。
 */
export function ChatComposer({
  conversationId,
  conversationTitle,
  draft,
  sendKey,
  replyTarget,
  focusTrigger,
  mentionCandidates,
  onDraftChange,
  onSend,
  onSendFile,
  onTyping,
  onClearReply,
  onInfoToast,
  footerBar,
}: ChatComposerProps) {
  const [popover, setPopover] = useState<ComposerPopover>("none");
  const [emojiGroupId, setEmojiGroupId] = useState("common");
  const [mentionMatch, setMentionMatch] = useState<{ start: number; end: number; query: string } | null>(null);
  const [mentionIndex, setMentionIndex] = useState(0);
  const [uploadingFile, setUploadingFile] = useState(false);
  const [recordingVoice, setRecordingVoice] = useState(false);
  const [recordingMs, setRecordingMs] = useState(0);
  const [waveBars, setWaveBars] = useState<number[]>(() =>
    Array.from({ length: VOICE_WAVE_BAR_COUNT }, () => 0.18),
  );
  const liquidGlass = useLiquidGlassEnabled();

  const areaRef = useRef<HTMLDivElement | null>(null);
  const textareaRef = useRef<HTMLTextAreaElement | null>(null);
  const imageInputRef = useRef<HTMLInputElement | null>(null);
  const fileInputRef = useRef<HTMLInputElement | null>(null);
  const typingStopTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);
  const lastTypingSentAtRef = useRef(0);

  const mediaRecorderRef = useRef<MediaRecorder | null>(null);
  const mediaStreamRef = useRef<MediaStream | null>(null);
  const audioCtxRef = useRef<AudioContext | null>(null);
  const audioChunksRef = useRef<Blob[]>([]);
  const recordStartedAtRef = useRef(0);
  const recordTimerRef = useRef<ReturnType<typeof setInterval> | null>(null);
  const waveRafRef = useRef<number | null>(null);
  const recordActionRef = useRef<"send" | "cancel">("cancel");
  const recordMimeRef = useRef<{ mime: string; ext: string }>({ mime: "audio/webm", ext: "webm" });

  const cleanupRecordingResources = useCallback(() => {
    if (recordTimerRef.current) {
      clearInterval(recordTimerRef.current);
      recordTimerRef.current = null;
    }
    if (waveRafRef.current != null) {
      cancelAnimationFrame(waveRafRef.current);
      waveRafRef.current = null;
    }
    if (audioCtxRef.current) {
      void audioCtxRef.current.close().catch(() => {});
      audioCtxRef.current = null;
    }
    if (mediaStreamRef.current) {
      for (const track of mediaStreamRef.current.getTracks()) {
        track.stop();
      }
      mediaStreamRef.current = null;
    }
    mediaRecorderRef.current = null;
    setRecordingVoice(false);
    setRecordingMs(0);
    setWaveBars(Array.from({ length: VOICE_WAVE_BAR_COUNT }, () => 0.18));
  }, []);

  const stopVoiceRecording = useCallback(
    (action: "send" | "cancel") => {
      recordActionRef.current = action;
      const recorder = mediaRecorderRef.current;
      if (recorder && recorder.state !== "inactive") {
        try {
          recorder.stop();
          return;
        } catch {
          // 异常时直接清理资源
        }
      }
      cleanupRecordingResources();
    },
    [cleanupRecordingResources],
  );

  // 切换会话或组件卸载时重置输入浮层、中止未完成录音并清理输入中计时器
  useEffect(() => {
    setPopover("none");
    if (mediaRecorderRef.current && mediaRecorderRef.current.state !== "inactive") {
      recordActionRef.current = "cancel";
      try {
        mediaRecorderRef.current.stop();
      } catch {
        cleanupRecordingResources();
      }
    } else {
      cleanupRecordingResources();
    }
    if (textareaRef.current) {
      textareaRef.current.focus();
      textareaRef.current.style.height = "auto";
    }
    return () => {
      if (typingStopTimerRef.current) {
        clearTimeout(typingStopTimerRef.current);
        typingStopTimerRef.current = null;
      }
      recordActionRef.current = "cancel";
      if (mediaRecorderRef.current && mediaRecorderRef.current.state !== "inactive") {
        try {
          mediaRecorderRef.current.stop();
        } catch {
          // 忽略卸载时停止异常
        }
      }
      cleanupRecordingResources();
    };
  }, [conversationId, cleanupRecordingResources]);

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

  const handleFileChosen = async (
    file: File | null | undefined,
    mediaType?: MediaTypeName,
    meta?: { durationMs?: number },
  ) => {
    if (!file || !onSendFile) {
      return;
    }
    setPopover("none");
    setUploadingFile(true);
    try {
      await onSendFile(file, mediaType, meta);
    } finally {
      setUploadingFile(false);
    }
  };

  const handleStartVoiceRecording = async () => {
    if (!onSendFile) {
      onInfoToast("当前宿主暂未启用语音发送");
      return;
    }
    if (uploadingFile || recordingVoice) {
      return;
    }
    if (
      typeof navigator === "undefined" ||
      !navigator.mediaDevices ||
      typeof navigator.mediaDevices.getUserMedia !== "function" ||
      typeof MediaRecorder === "undefined"
    ) {
      onInfoToast("当前浏览器环境不支持语音录制（需 HTTPS 或 localhost）");
      return;
    }
    setPopover("none");
    try {
      const stream = await navigator.mediaDevices.getUserMedia({
        audio: {
          echoCancellation: true,
          noiseSuppression: true,
          autoGainControl: true,
        },
      });
      const chosen = pickVoiceMime();
      recordMimeRef.current = chosen;
      mediaStreamRef.current = stream;
      audioChunksRef.current = [];
      recordActionRef.current = "cancel";

      const recorder = chosen.mime
        ? new MediaRecorder(stream, { mimeType: chosen.mime })
        : new MediaRecorder(stream);
      mediaRecorderRef.current = recorder;

      recorder.ondataavailable = (ev) => {
        if (ev.data && ev.data.size > 0) {
          audioChunksRef.current.push(ev.data);
        }
      };

      recorder.onstop = () => {
        const action = recordActionRef.current;
        const durationMs = Math.max(0, Date.now() - recordStartedAtRef.current);
        const chunks = audioChunksRef.current;
        const { mime, ext } = recordMimeRef.current;
        audioChunksRef.current = [];
        cleanupRecordingResources();

        if (action !== "send") {
          return;
        }
        if (durationMs < MIN_VOICE_DURATION_MS) {
          onInfoToast("说话时间太短，已取消发送");
          return;
        }
        const blobMime = (mime || "audio/webm").split(";")[0];
        const blob = new Blob(chunks, { type: blobMime });
        if (blob.size <= 0) {
          onInfoToast("未采集到有效语音数据");
          return;
        }
        const stamp = new Date().toISOString().replace(/[-:TZ.]/g, "").slice(0, 14);
        const file = new File([blob], `voice-${stamp}.${ext}`, { type: blobMime });
        void handleFileChosen(file, "VOICE", { durationMs });
      };

      recorder.onerror = () => {
        cleanupRecordingResources();
        onInfoToast("录音异常中断，请重试");
      };

      // 实时频谱采样（AudioContext 不可用时平滑退化为静态占位）
      try {
        const AudioCtx =
          window.AudioContext ||
          (window as unknown as { webkitAudioContext?: typeof AudioContext }).webkitAudioContext;
        if (AudioCtx) {
          const ctx = new AudioCtx();
          const source = ctx.createMediaStreamSource(stream);
          const analyser = ctx.createAnalyser();
          analyser.fftSize = 64;
          source.connect(analyser);
          audioCtxRef.current = ctx;
          const freqData = new Uint8Array(analyser.frequencyBinCount);
          let lastSampleAt = 0;
          const sampleWave = (ts: number) => {
            if (!mediaRecorderRef.current) return;
            if (ts - lastSampleAt >= 75) {
              lastSampleAt = ts;
              analyser.getByteFrequencyData(freqData);
              let sum = 0;
              for (let i = 0; i < freqData.length; i++) {
                sum += freqData[i];
              }
              const avg = freqData.length > 0 ? sum / freqData.length / 255 : 0;
              const normalized = Math.min(1, Math.max(0.16, avg * 2.4));
              setWaveBars((prev) => [...prev.slice(1), normalized]);
            }
            waveRafRef.current = requestAnimationFrame(sampleWave);
          };
          waveRafRef.current = requestAnimationFrame(sampleWave);
        }
      } catch {
        // 忽略波形采样失败，不影响正常录音
      }

      recordStartedAtRef.current = Date.now();
      setRecordingMs(0);
      setRecordingVoice(true);
      recorder.start(200);

      recordTimerRef.current = setInterval(() => {
        const elapsed = Date.now() - recordStartedAtRef.current;
        setRecordingMs(elapsed);
        if (elapsed >= MAX_VOICE_DURATION_MS) {
          stopVoiceRecording("send");
        }
      }, 200);
    } catch (err) {
      cleanupRecordingResources();
      const name = err instanceof Error ? err.name : "";
      if (name === "NotAllowedError" || name === "PermissionDeniedError") {
        onInfoToast("麦克风权限被拒绝，请在浏览器地址栏允许访问麦克风");
      } else if (name === "NotFoundError" || name === "DevicesNotFoundError") {
        onInfoToast("未检测到可用的麦克风设备");
      } else {
        onInfoToast("无法启动录音，请检查麦克风设备与权限");
      }
    }
  };

  const handlePaste = (e: React.ClipboardEvent<HTMLTextAreaElement>) => {
    if (!onSendFile || uploadingFile) {
      return;
    }
    const items = e.clipboardData?.items;
    if (!items) {
      return;
    }
    for (let i = 0; i < items.length; i++) {
      const item = items[i];
      if (item.kind === "file") {
        const file = item.getAsFile();
        if (file) {
          e.preventDefault();
          void handleFileChosen(file, file.type.startsWith("image/") ? "IMAGE" : undefined);
          return;
        }
      }
    }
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

  const filteredMentions = useMemo(() => {
    if (!mentionMatch || !mentionCandidates || mentionCandidates.length === 0) {
      return [];
    }
    const q = mentionMatch.query.toLowerCase();
    return mentionCandidates
      .filter(
        (c) =>
          !q ||
          c.displayName.toLowerCase().includes(q) ||
          c.userId.toLowerCase().includes(q),
      )
      .slice(0, 8);
  }, [mentionMatch, mentionCandidates]);

  const detectMention = (text: string, caret: number) => {
    if (!mentionCandidates || mentionCandidates.length === 0) {
      setMentionMatch(null);
      return;
    }
    const before = text.slice(0, caret);
    const match = before.match(/(?:^|\s)@([^\s@]{0,32})$/);
    if (!match) {
      setMentionMatch(null);
      return;
    }
    const query = match[1];
    const start = caret - query.length - 1;
    setMentionMatch({ start, end: caret, query });
    setMentionIndex(0);
  };

  const applyMention = (candidate: MentionCandidate) => {
    if (!mentionMatch) return;
    const token = `@${candidate.displayName} `;
    const next =
      draft.slice(0, mentionMatch.start) + token + draft.slice(mentionMatch.end);
    const nextPos = mentionMatch.start + token.length;
    setMentionMatch(null);
    handleTextChange(next);
    requestAnimationFrame(() => {
      textareaRef.current?.focus();
      textareaRef.current?.setSelectionRange(nextPos, nextPos);
    });
  };

  const handleKeyDown = (e: React.KeyboardEvent<HTMLTextAreaElement>) => {
    if (e.nativeEvent.isComposing) return;
    if (filteredMentions.length > 0) {
      if (e.key === "ArrowDown") {
        e.preventDefault();
        setMentionIndex((idx) => (idx + 1) % filteredMentions.length);
        return;
      }
      if (e.key === "ArrowUp") {
        e.preventDefault();
        setMentionIndex(
          (idx) => (idx - 1 + filteredMentions.length) % filteredMentions.length,
        );
        return;
      }
      if (e.key === "Enter" || e.key === "Tab") {
        e.preventDefault();
        applyMention(filteredMentions[Math.min(mentionIndex, filteredMentions.length - 1)]);
        return;
      }
      if (e.key === "Escape") {
        e.preventDefault();
        setMentionMatch(null);
        return;
      }
    }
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
      className="relative z-20 shrink-0 px-5 pb-4 pt-1.5"
      onDragOver={(e) => {
        if (onSendFile) {
          e.preventDefault();
        }
      }}
      onDrop={(e) => {
        if (!onSendFile || uploadingFile) {
          return;
        }
        const file = e.dataTransfer?.files?.[0];
        if (file) {
          e.preventDefault();
          void handleFileChosen(file);
        }
      }}
    >
      <input
        ref={imageInputRef}
        type="file"
        accept="image/*"
        className="hidden"
        onChange={(e) => {
          const f = e.target.files?.[0];
          e.target.value = "";
          if (f) {
            void handleFileChosen(f, inferMediaTypeFromFile(f));
          }
        }}
      />
      <input
        ref={fileInputRef}
        type="file"
        className="hidden"
        onChange={(e) => {
          const f = e.target.files?.[0];
          e.target.value = "";
          void handleFileChosen(f, "FILE");
        }}
      />
      {/* @ 提及补全浮层（Bot 置顶 + 群成员） */}
      {filteredMentions.length > 0 && (
        <div
          role="listbox"
          aria-label="提及机器人或群成员"
          className="absolute bottom-[calc(100%-2px)] left-5 z-30 w-[264px] max-h-[240px] overflow-y-auto rounded-[12px] p-1.5"
          style={{
            background: "var(--bg-elevated)",
            border: "1px solid var(--border-strong)",
            boxShadow: "var(--shadow-floating)",
          }}
        >
          {filteredMentions.map((item, idx) => {
            const selected = idx === mentionIndex;
            return (
              <button
                key={item.userId}
                type="button"
                role="option"
                aria-selected={selected}
                onMouseDown={(e) => {
                  e.preventDefault();
                  applyMention(item);
                }}
                className="w-full px-2 py-1.5 rounded-[8px] flex items-center gap-2 text-left cursor-pointer border-0 transition-colors"
                style={{
                  background: selected ? "var(--selection-bg)" : "transparent",
                  color: selected ? "var(--selection-ink)" : "var(--ink-primary)",
                }}
              >
                {item.isBot ? (
                  <BotBrandAvatar
                    preset={resolveBotIconPreset({
                      userId: item.userId,
                      displayName: item.displayName,
                    })}
                    size={22}
                    radius={6}
                  />
                ) : (
                  <span
                    className="w-[22px] h-[22px] rounded-[6px] inline-flex items-center justify-center text-[10px] font-semibold shrink-0"
                    style={{
                      background: "var(--bg-surface)",
                      color: "var(--ink-secondary)",
                    }}
                  >
                    {item.displayName.slice(0, 1).toUpperCase()}
                  </span>
                )}
                <span className="text-[12px] font-medium truncate flex-1">
                  {item.displayName}
                </span>
                {item.isBot && (() => {
                  const agent = isAgentBot({
                    userId: item.userId,
                    displayName: item.displayName,
                  });
                  return (
                    <span
                      className="text-[9.5px] px-1.5 py-0.5 rounded-[4px] font-semibold shrink-0 leading-none"
                      style={
                        agent
                          ? {
                              background: "var(--selection-bg)",
                              color: "var(--selection-ink)",
                            }
                          : {
                              background: "var(--bg-surface)",
                              color: "var(--ink-secondary)",
                            }
                      }
                    >
                      {agent ? "Agent" : "Bot"}
                    </span>
                  );
                })()}
              </button>
            );
          })}
        </div>
      )}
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
                  className="px-2.5 py-1 rounded-[7px] text-xs font-medium cursor-pointer transition-colors"
                  style={{
                    background: active ? "var(--selection-bg)" : "transparent",
                    border: active ? "1px solid var(--selection-border)" : "1px solid transparent",
                    color: active ? "var(--selection-ink)" : "var(--ink-secondary)",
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
            disabled={uploadingFile}
            onClick={() => {
              if (!onSendFile) {
                setPopover("none");
                onInfoToast("当前宿主暂未启用图片上传");
                return;
              }
              setPopover("none");
              imageInputRef.current?.click();
            }}
          >
            <span className="inline-flex items-center gap-2.5 text-[13px]">
              <ImageIcon size={15} style={{ color: "var(--accent)" }} />
              发送图片
            </span>
            <span className="text-[10.5px]" style={{ color: "var(--ink-tertiary)" }}>
              原图 / 缩略图
            </span>
          </button>

          <button
            type="button"
            role="menuitem"
            className="menu-item-btn"
            disabled={uploadingFile}
            onClick={() => {
              if (!onSendFile) {
                setPopover("none");
                onInfoToast("当前宿主暂未启用文件传输");
                return;
              }
              setPopover("none");
              fileInputRef.current?.click();
            }}
          >
            <span className="inline-flex items-center gap-2.5 text-[13px]">
              <FileUp size={15} style={{ color: "var(--accent)" }} />
              发送文件
            </span>
            <span className="text-[10.5px]" style={{ color: "var(--ink-tertiary)" }}>
              支持分片上传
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

      {/* 两层一体圆角输入盒 */}
      {recordingVoice ? (
        <div
          className={`composer-pill ${liquidGlass ? "p-2" : "px-3 py-2.5"} flex items-center gap-2.5`}
          role="region"
          aria-label="正在录制语音消息"
        >
          <button
            type="button"
            aria-label="取消录音"
            title="取消录音"
            onClick={() => stopVoiceRecording("cancel")}
            className="editorial-icon-btn w-8 h-8 shrink-0"
            style={{ color: "var(--status-danger)" }}
          >
            <Trash2 size={16} strokeWidth={1.5} />
          </button>

          <div className="flex-1 min-w-0 flex items-center gap-3 px-2">
            <span className="inline-flex items-center gap-1.5 shrink-0 text-xs font-medium" style={{ color: "var(--status-danger)" }}>
              <span
                className="w-2 h-2 rounded-full animate-pulse"
                style={{ background: "var(--status-danger)" }}
              />
              正在录音
            </span>

            <div className="flex-1 h-7 flex items-center justify-center gap-[3px] overflow-hidden" aria-hidden="true">
              {waveBars.map((level, idx) => (
                <span
                  key={idx}
                  className="w-[3px] rounded-full transition-[height] duration-75"
                  style={{
                    height: `${Math.round(5 + level * 20)}px`,
                    background: "var(--accent)",
                    opacity: 0.45 + level * 0.55,
                  }}
                />
              ))}
            </div>

            <span
              className="text-xs font-mono-tabular shrink-0"
              style={{ color: "var(--ink-secondary)" }}
            >
              {formatRecordingTimer(recordingMs)} / 1:00
            </span>
          </div>

          {liquidGlass ? (
            <AdaptiveButton
              variant="primary"
              glassSize="md"
              glassIconOnly
              onClick={() => stopVoiceRecording("send")}
              aria-label="发送语音"
              title="停止并发送语音"
              className="shrink-0"
            >
              <ArrowUp size={18} strokeWidth={2.2} />
            </AdaptiveButton>
          ) : (
            <button
              type="button"
              onClick={() => stopVoiceRecording("send")}
              aria-label="发送语音"
              title="停止并发送语音"
              className="composer-send-btn"
            >
              <ArrowUp size={17} strokeWidth={2.2} />
            </button>
          )}
        </div>
      ) : (
        <div
          className="composer-pill flex flex-col overflow-hidden"
          style={liquidGlass ? { borderRadius: 16 } : undefined}
        >
          {/* 上层工具栏：靠左排布 1.5px 单色线框图标 */}
          <div
            className="flex items-center justify-between gap-2 px-2.5 h-9 shrink-0"
            style={{ borderBottom: "1px solid var(--border-hairline)" }}
          >
            <div className="flex items-center gap-0.5">
              {liquidGlass ? (
                <AdaptiveButtonGroup
                  ariaLabel="输入工具"
                  glassSize="sm"
                  items={[
                    {
                      key: "emoji",
                      ariaLabel: "表情包",
                      title: "表情",
                      active: popover === "emoji",
                      icon: <Smile size={16} strokeWidth={1.5} />,
                      onClick: () => setPopover((prev) => (prev === "emoji" ? "none" : "emoji")),
                    },
                    {
                      key: "attach",
                      ariaLabel: "上传附件与更多功能",
                      title: "附件与更多功能",
                      active: popover === "attach",
                      icon: <Paperclip size={16} strokeWidth={1.5} />,
                      onClick: () => setPopover((prev) => (prev === "attach" ? "none" : "attach")),
                    },
                    ...(onSendFile
                      ? [
                          {
                            key: "voice",
                            ariaLabel: "录制语音消息",
                            title: "录制语音消息",
                            disabled: uploadingFile,
                            icon: <Mic size={16} strokeWidth={1.5} />,
                            onClick: () => void handleStartVoiceRecording(),
                          },
                        ]
                      : []),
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
                    className="editorial-icon-btn !w-7 !h-7 !rounded-[7px]"
                    style={
                      popover === "emoji"
                        ? { background: "var(--accent-soft)", color: "var(--selection-ink)" }
                        : undefined
                    }
                  >
                    <Smile size={16} strokeWidth={1.5} />
                  </button>
                  <button
                    type="button"
                    aria-label="上传附件与更多功能"
                    aria-expanded={popover === "attach"}
                    title="附件与更多功能"
                    onClick={() => setPopover((prev) => (prev === "attach" ? "none" : "attach"))}
                    className="editorial-icon-btn !w-7 !h-7 !rounded-[7px]"
                    style={
                      popover === "attach"
                        ? { background: "var(--accent-soft)", color: "var(--selection-ink)" }
                        : undefined
                    }
                  >
                    <Paperclip size={16} strokeWidth={1.5} />
                  </button>
                  {onSendFile && (
                    <button
                      type="button"
                      disabled={uploadingFile}
                      onClick={() => void handleStartVoiceRecording()}
                      aria-label="录制语音消息"
                      title="录制语音消息"
                      className="editorial-icon-btn !w-7 !h-7 !rounded-[7px]"
                    >
                      <Mic size={16} strokeWidth={1.5} />
                    </button>
                  )}
                </>
              )}
            </div>

            {uploadingFile && (
              <span
                className="inline-flex items-center gap-1.5 text-[11px] shrink-0 pr-1"
                style={{ color: "var(--ink-tertiary)" }}
                title="正在上传媒体附件"
              >
                <Loader2 size={13} className="animate-spin" />
                正在上传...
              </span>
            )}
          </div>

          {/* 下层输入区：干净文本框 + 右下角圆形半透明芝士黄发送按钮 */}
          <div className="flex items-end gap-2.5 px-3 pt-2 pb-2">
            <textarea
              ref={textareaRef}
              rows={2}
              value={draft}
              aria-label="消息输入框"
              onChange={(e) => {
                handleTextChange(e.target.value);
                detectMention(e.target.value, e.target.selectionStart ?? e.target.value.length);
              }}
              onClick={(e) =>
                detectMention(e.currentTarget.value, e.currentTarget.selectionStart ?? e.currentTarget.value.length)
              }
              onKeyDown={handleKeyDown}
              onPaste={handlePaste}
              placeholder={
                uploadingFile
                  ? "正在上传附件..."
                  : sendKey === "enter"
                    ? `给 ${conversationTitle} 发消息（Enter 发送，支持粘贴/拖拽图片文件）...`
                    : `给 ${conversationTitle} 发消息（⌘/Ctrl+Enter 发送）...`
              }
              className="composer-textarea py-0.5 px-0.5 min-h-[42px]"
            />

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
              <ArrowUp size={16} strokeWidth={2} />
            </button>
          </div>
          {footerBar}
        </div>
      )}
    </div>
  );
}
