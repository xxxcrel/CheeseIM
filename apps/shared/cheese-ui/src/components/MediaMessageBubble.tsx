import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { createPortal } from "react-dom";
import {
  Download,
  ExternalLink,
  FileText,
  Film,
  Image as ImageIcon,
  Loader2,
  Pause,
  Play,
  RotateCw,
  X,
  ZoomIn,
  ZoomOut,
} from "lucide-react";
import {
  ContentType,
  type AppLocale,
  type AttachmentPayload,
  type MediaVariantName,
} from "../types/im";
import { formatFileSize } from "../utils/media";

export interface MediaMessageBubbleProps {
  contentType: number;
  payload: AttachmentPayload;
  isSelf: boolean;
  locale?: AppLocale;
  /** 外部批量预解析好的缩略图或原始下载 URL */
  resolvedThumbUrl?: string;
  onResolveUrl?: (mediaId: string, variant?: MediaVariantName) => Promise<string | null>;
  onErrorToast?: (text: string) => void;
}

/** 全局当前正在播放的语音 Audio 实例，保证同一时刻仅一条语音发声。 */
let activeVoiceAudio: HTMLAudioElement | null = null;

function buildVoiceWaveform(seed: string, barCount = 18): number[] {
  let hash = 2166136261;
  for (let i = 0; i < seed.length; i++) {
    hash ^= seed.charCodeAt(i);
    hash = Math.imul(hash, 16777619);
  }
  const bars: number[] = [];
  for (let i = 0; i < barCount; i++) {
    hash = Math.imul(hash ^ (i + 17), 16777619);
    const v = ((hash >>> 0) % 100) / 100;
    // 两侧稍低、中间起伏更自然的包络曲线
    const env = 0.45 + 0.55 * Math.sin(((i + 0.5) / barCount) * Math.PI);
    bars.push(Math.max(0.22, Math.min(1, (0.3 + v * 0.7) * env)));
  }
  return bars;
}

function resolvePlayableAudioMime(
  payloadMime?: string,
  responseMime?: string | null,
  fileName?: string,
): string {
  const candidates = [payloadMime, responseMime ?? undefined];
  for (const raw of candidates) {
    const clean = (raw || "").split(";")[0].trim().toLowerCase();
    if (clean.startsWith("audio/")) {
      return clean;
    }
    if (clean === "video/webm") {
      return "audio/webm";
    }
    if (clean === "video/mp4") {
      return "audio/mp4";
    }
  }
  const lower = (fileName || "").toLowerCase();
  if (lower.endsWith(".ogg") || lower.endsWith(".oga")) return "audio/ogg";
  if (lower.endsWith(".m4a") || lower.endsWith(".mp4")) return "audio/mp4";
  if (lower.endsWith(".mp3")) return "audio/mpeg";
  if (lower.endsWith(".wav")) return "audio/wav";
  return "audio/webm";
}

function VoiceMessagePlayer({
  payload,
  isSelf,
  isEn,
  onResolveUrl,
  onErrorToast,
}: {
  payload: AttachmentPayload;
  isSelf: boolean;
  isEn: boolean;
  onResolveUrl?: (mediaId: string, variant?: MediaVariantName) => Promise<string | null>;
  onErrorToast?: (text: string) => void;
}) {
  const [loading, setLoading] = useState(false);
  const [playing, setPlaying] = useState(false);
  const [audioObjectUrl, setAudioObjectUrl] = useState<string | null>(null);
  const [durationSec, setDurationSec] = useState<number>(() =>
    payload.durationMs && payload.durationMs > 0 ? payload.durationMs / 1000 : 0,
  );
  const [currentSec, setCurrentSec] = useState(0);
  const audioRef = useRef<HTMLAudioElement | null>(null);
  const objectUrlRef = useRef<string | null>(null);
  const bars = useMemo(() => buildVoiceWaveform(payload.attachmentId || "voice"), [payload.attachmentId]);

  useEffect(() => {
    return () => {
      const audio = audioRef.current;
      if (audio) {
        audio.pause();
        if (activeVoiceAudio === audio) {
          activeVoiceAudio = null;
        }
      }
      if (objectUrlRef.current) {
        URL.revokeObjectURL(objectUrlRef.current);
        objectUrlRef.current = null;
      }
    };
  }, []);

  const ensureAudioElement = useCallback(
    (url: string) => {
      if (audioRef.current && audioRef.current.src === url) {
        return audioRef.current;
      }
      if (audioRef.current) {
        audioRef.current.pause();
      }
      const audio = new Audio(url);
      audio.preload = "auto";
      audio.onloadedmetadata = () => {
        if (Number.isFinite(audio.duration) && audio.duration > 0) {
          setDurationSec(audio.duration);
        }
      };
      audio.ontimeupdate = () => {
        setCurrentSec(audio.currentTime || 0);
        if (Number.isFinite(audio.duration) && audio.duration > 0) {
          setDurationSec(audio.duration);
        }
      };
      audio.onplay = () => {
        if (activeVoiceAudio && activeVoiceAudio !== audio) {
          activeVoiceAudio.pause();
        }
        activeVoiceAudio = audio;
        setPlaying(true);
      };
      audio.onpause = () => {
        if (activeVoiceAudio === audio) {
          activeVoiceAudio = null;
        }
        setPlaying(false);
      };
      audio.onended = () => {
        if (activeVoiceAudio === audio) {
          activeVoiceAudio = null;
        }
        setPlaying(false);
        setCurrentSec(0);
      };
      audio.onerror = () => {
        setPlaying(false);
        onErrorToast?.("语音播放失败");
      };
      audioRef.current = audio;
      return audio;
    },
    [onErrorToast],
  );

  const handleTogglePlay = useCallback(async () => {
    if (loading) return;
    if (playing && audioRef.current) {
      audioRef.current.pause();
      return;
    }
    let playableUrl = audioObjectUrl;
    if (!playableUrl) {
      if (!onResolveUrl) {
        onErrorToast?.("当前宿主暂未支持语音播放");
        return;
      }
      setLoading(true);
      try {
        const signedUrl = await onResolveUrl(payload.attachmentId, "original");
        if (!signedUrl) {
          onErrorToast?.("语音加载失败");
          return;
        }
        // 拉取音频二进制并规范化 audio/* MIME 构造本地 Blob URL，
        // 避免 nosniff + video/webm、Content-Disposition: attachment 或无 Range 响应导致 <audio> 播放失败。
        const resp = await fetch(signedUrl);
        if (!resp.ok) {
          onErrorToast?.(`语音下载失败 (${resp.status})`);
          return;
        }
        const rawBuf = await resp.arrayBuffer();
        const audioMime = resolvePlayableAudioMime(
          payload.mimeType,
          resp.headers.get("content-type"),
          payload.fileName,
        );
        const blob = new Blob([rawBuf], { type: audioMime });
        if (objectUrlRef.current) {
          URL.revokeObjectURL(objectUrlRef.current);
        }
        playableUrl = URL.createObjectURL(blob);
        objectUrlRef.current = playableUrl;
        setAudioObjectUrl(playableUrl);
      } catch (err) {
        console.warn("[VoiceMessagePlayer] failed to load voice blob:", err);
        onErrorToast?.("语音加载失败，请重试");
        return;
      } finally {
        setLoading(false);
      }
    }
    const audio = ensureAudioElement(playableUrl);
    try {
      await audio.play();
    } catch (err) {
      console.warn("[VoiceMessagePlayer] audio.play() failed:", err);
      onErrorToast?.("语音播放失败，请重试");
    }
  }, [
    loading,
    playing,
    audioObjectUrl,
    onResolveUrl,
    payload.attachmentId,
    payload.mimeType,
    payload.fileName,
    ensureAudioElement,
    onErrorToast,
  ]);

  const handleSeek = (ratio: number) => {
    const audio = audioRef.current;
    if (!audio || !Number.isFinite(audio.duration) || audio.duration <= 0) {
      void handleTogglePlay();
      return;
    }
    const clamped = Math.max(0, Math.min(1, ratio));
    audio.currentTime = audio.duration * clamped;
    setCurrentSec(audio.currentTime);
  };

  const progress = durationSec > 0 ? Math.min(1, currentSec / durationSec) : 0;
  const displaySeconds = playing
    ? Math.max(1, Math.ceil(Math.max(0, durationSec - currentSec)))
    : durationSec > 0
      ? Math.max(1, Math.round(durationSec))
      : 0;
  // 按语音时长动态伸缩气泡宽度（1s ~ 60s -> 156px ~ 244px）
  const bubbleWidth = Math.round(156 + Math.min(60, Math.max(1, durationSec || 3)) * 1.45);

  return (
    <div
      className="flex items-center gap-2.5 select-none"
      style={{ width: `${bubbleWidth}px`, maxWidth: "100%" }}
    >
      <button
        type="button"
        disabled={loading}
        onClick={() => void handleTogglePlay()}
        aria-label={playing ? "暂停语音" : "播放语音"}
        className="w-8 h-8 rounded-full flex items-center justify-center shrink-0 cursor-pointer transition-transform active:scale-95"
        style={{
          background: isSelf ? "var(--btn-primary-bg)" : "var(--accent-soft)",
          border: isSelf ? "1px solid var(--btn-primary-border)" : "1px solid transparent",
          color: isSelf ? "var(--btn-primary-ink)" : "var(--selection-ink)",
        }}
      >
        {loading ? (
          <Loader2 size={14} className="animate-spin" />
        ) : playing ? (
          <Pause size={14} fill="currentColor" />
        ) : (
          <Play size={14} fill="currentColor" className="translate-x-[1px]" />
        )}
      </button>

      <div
        className="flex-1 h-6 flex items-center gap-[2.5px] cursor-pointer"
        role="slider"
        aria-label="语音播放进度"
        aria-valuemin={0}
        aria-valuemax={Math.round(durationSec || 0)}
        aria-valuenow={Math.round(currentSec)}
        onClick={(e) => {
          const rect = e.currentTarget.getBoundingClientRect();
          if (rect.width > 0) {
            handleSeek((e.clientX - rect.left) / rect.width);
          }
        }}
      >
        {bars.map((heightRatio, idx) => {
          const barProgress = (idx + 0.5) / bars.length;
          const active = playing ? barProgress <= progress : false;
          return (
            <span
              key={idx}
              className="flex-1 rounded-full transition-colors duration-100"
              style={{
                height: `${Math.round(5 + heightRatio * 15)}px`,
                background: isSelf
                  ? active
                    ? "var(--selection-ink)"
                    : "var(--selection-border)"
                  : active
                    ? "var(--accent)"
                    : "var(--border-strong)",
              }}
            />
          );
        })}
      </div>

      <span
        className="text-[11.5px] font-mono-tabular shrink-0 min-w-[24px] text-right"
        style={{ opacity: 0.85 }}
      >
        {displaySeconds > 0 ? `${displaySeconds}″` : isEn ? "Voice" : "语音"}
      </span>
    </div>
  );
}

/**
 * 富媒体消息气泡渲染组件：
 * - 图片：气泡内展示缩略图，点击通过 React Portal 全屏弹出灯箱（支持点空白处/Esc关闭、缩放、旋转、下载原图）；
 * - 文件 / 语音 / 视频：按需申请短期下载授权进行下载或内嵌播放。
 */
export function MediaMessageBubble({
  contentType,
  payload,
  isSelf,
  locale = "zh-CN",
  resolvedThumbUrl,
  onResolveUrl,
  onErrorToast,
}: MediaMessageBubbleProps) {
  const isEn = locale === "en-US";
  const [thumbUrl, setThumbUrl] = useState<string | null>(resolvedThumbUrl ?? null);
  const [loadingThumb, setLoadingThumb] = useState(false);
  const [lightboxOpen, setLightboxOpen] = useState(false);
  const [originalUrl, setOriginalUrl] = useState<string | null>(null);
  const [loadingOriginal, setLoadingOriginal] = useState(false);
  const [zoom, setZoom] = useState(1);
  const [rotation, setRotation] = useState(0);
  const [mediaPlayUrl, setMediaPlayUrl] = useState<string | null>(null);
  const [actionBusy, setActionBusy] = useState(false);

  useEffect(() => {
    if (resolvedThumbUrl) {
      setThumbUrl(resolvedThumbUrl);
    }
  }, [resolvedThumbUrl]);

  useEffect(() => {
    if (contentType !== ContentType.IMAGE || thumbUrl || !onResolveUrl) {
      return;
    }
    let cancelled = false;
    setLoadingThumb(true);
    void onResolveUrl(payload.attachmentId, "thumbnail")
      .then((url) => {
        if (!cancelled && url) {
          setThumbUrl(url);
        }
      })
      .finally(() => {
        if (!cancelled) {
          setLoadingThumb(false);
        }
      });
    return () => {
      cancelled = true;
    };
  }, [contentType, payload.attachmentId, thumbUrl, onResolveUrl]);

  const closeLightbox = useCallback(() => {
    setLightboxOpen(false);
    setZoom(1);
    setRotation(0);
  }, []);

  // 灯箱打开期间监听 Esc / +/- / 0 快捷键
  useEffect(() => {
    if (!lightboxOpen) {
      return;
    }
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === "Escape") {
        e.preventDefault();
        closeLightbox();
      } else if (e.key === "+" || e.key === "=") {
        e.preventDefault();
        setZoom((z) => Math.min(4, Number((z + 0.25).toFixed(2))));
      } else if (e.key === "-") {
        e.preventDefault();
        setZoom((z) => Math.max(0.5, Number((z - 0.25).toFixed(2))));
      } else if (e.key === "0") {
        e.preventDefault();
        setZoom(1);
        setRotation(0);
      }
    };
    window.addEventListener("keydown", onKeyDown);
    return () => window.removeEventListener("keydown", onKeyDown);
  }, [lightboxOpen, closeLightbox]);

  const handleOpenImageLightbox = async () => {
    setZoom(1);
    setRotation(0);
    setLightboxOpen(true);

    if (originalUrl || !onResolveUrl) {
      return;
    }
    setLoadingOriginal(true);
    try {
      const url = await onResolveUrl(payload.attachmentId, "original");
      if (!url) {
        onErrorToast?.("暂无权限或原图已不可用");
        if (!thumbUrl) {
          closeLightbox();
        }
        return;
      }
      setOriginalUrl(url);
    } catch {
      onErrorToast?.("获取原图链接失败，请稍后重试");
      if (!thumbUrl) {
        closeLightbox();
      }
    } finally {
      setLoadingOriginal(false);
    }
  };

  const handleDownloadFile = async () => {
    if (!onResolveUrl) {
      return;
    }
    setActionBusy(true);
    try {
      const url = await onResolveUrl(payload.attachmentId, "original");
      if (!url) {
        onErrorToast?.("暂无权限或文件已不可用");
        return;
      }
      window.open(url, "_blank", "noopener,noreferrer");
    } catch {
      onErrorToast?.("获取下载链接失败，请稍后重试");
    } finally {
      setActionBusy(false);
    }
  };

  const handleLoadInlineMedia = async () => {
    if (!onResolveUrl) {
      return;
    }
    setActionBusy(true);
    try {
      const url = await onResolveUrl(payload.attachmentId, "original");
      if (!url) {
        onErrorToast?.("暂无权限或媒体已不可用");
        return;
      }
      setMediaPlayUrl(url);
    } catch {
      onErrorToast?.("加载媒体失败，请稍后重试");
    } finally {
      setActionBusy(false);
    }
  };

  if (contentType === ContentType.IMAGE) {
    const aspectRatio =
      payload.width && payload.height && payload.width > 0 && payload.height > 0
        ? Math.min(2.2, Math.max(0.45, payload.width / payload.height))
        : 4 / 3;
    const activePreviewUrl = originalUrl || thumbUrl;

    const lightboxPortal =
      lightboxOpen && typeof document !== "undefined"
        ? createPortal(
            <div
              role="dialog"
              aria-modal="true"
              aria-label="图片全屏预览"
              className="fixed inset-0 z-[9999] flex flex-col items-center justify-center select-none animate-modal-in"
              style={{
                background: "rgba(8, 10, 14, 0.84)",
                backdropFilter: "blur(10px)",
                WebkitBackdropFilter: "blur(10px)",
              }}
              onClick={closeLightbox}
              onWheel={(e) => {
                e.preventDefault();
                const delta = e.deltaY < 0 ? 0.15 : -0.15;
                setZoom((z) => Math.min(4, Math.max(0.5, Number((z + delta).toFixed(2)))));
              }}
            >
              {/* 顶部信息栏（点击空白处关闭，点击按钮阻止冒泡） */}
              <div className="fixed top-4 left-5 right-5 z-10 flex items-center justify-between pointer-events-none">
                <div
                  className="pointer-events-auto px-3 py-1.5 rounded-full text-xs text-white/90 truncate max-w-[60vw]"
                  style={{ background: "rgba(255, 255, 255, 0.12)" }}
                  onClick={(e) => e.stopPropagation()}
                >
                  <span>{payload.fileName || "图片预览"}</span>
                  {payload.width && payload.height ? (
                    <span className="ml-2 text-white/60">
                      {payload.width} × {payload.height}
                    </span>
                  ) : null}
                  {payload.fileSize ? (
                    <span className="ml-2 text-white/60">{formatFileSize(payload.fileSize)}</span>
                  ) : null}
                </div>

                <button
                  type="button"
                  aria-label="关闭预览"
                  title="关闭 (Esc)"
                  onClick={(e) => {
                    e.stopPropagation();
                    closeLightbox();
                  }}
                  className="pointer-events-auto w-9 h-9 rounded-full flex items-center justify-center text-white border-0 cursor-pointer transition-colors hover:bg-white/25"
                  style={{ background: "rgba(255, 255, 255, 0.14)" }}
                >
                  <X size={18} />
                </button>
              </div>

              {/* 中央图片画布：仅点击图片本体不关闭，点击周围暗色遮罩任意区域均关闭 */}
              <div className="flex items-center justify-center w-full h-full p-14 overflow-hidden">
                {activePreviewUrl ? (
                  <img
                    src={activePreviewUrl}
                    alt={payload.fileName || "图片预览"}
                    draggable={false}
                    onClick={(e) => e.stopPropagation()}
                    onDoubleClick={(e) => {
                      e.stopPropagation();
                      setZoom((z) => (z === 1 ? 2 : 1));
                    }}
                    className="max-w-[86vw] max-h-[78vh] rounded-[10px] object-contain shadow-2xl transition-transform duration-150 ease-out cursor-zoom-in"
                    style={{
                      transform: `scale(${zoom}) rotate(${rotation}deg)`,
                      cursor: zoom > 1 ? "zoom-out" : "zoom-in",
                    }}
                  />
                ) : (
                  <div
                    className="flex flex-col items-center gap-2 text-white/80 text-sm"
                    onClick={(e) => e.stopPropagation()}
                  >
                    <Loader2 size={26} className="animate-spin" />
                    <span>正在加载原图...</span>
                  </div>
                )}
              </div>

              {/* 底部悬浮操作胶囊 */}
              <div
                className="fixed bottom-6 left-1/2 -translate-x-1/2 z-10 flex items-center gap-1 px-2.5 py-1.5 rounded-full text-white shadow-xl"
                style={{
                  background: "rgba(24, 27, 34, 0.82)",
                  border: "1px solid rgba(255, 255, 255, 0.14)",
                }}
                onClick={(e) => e.stopPropagation()}
              >
                <button
                  type="button"
                  title="缩小 (-)"
                  aria-label="缩小"
                  onClick={() => setZoom((z) => Math.max(0.5, Number((z - 0.25).toFixed(2))))}
                  className="w-8 h-8 rounded-full flex items-center justify-center bg-transparent hover:bg-white/15 text-white border-0 cursor-pointer"
                >
                  <ZoomOut size={16} />
                </button>
                <button
                  type="button"
                  title="重置缩放 (0)"
                  onClick={() => {
                    setZoom(1);
                    setRotation(0);
                  }}
                  className="px-2 h-8 rounded-full text-xs font-mono-tabular bg-transparent hover:bg-white/15 text-white/90 border-0 cursor-pointer min-w-[48px]"
                >
                  {Math.round(zoom * 100)}%
                </button>
                <button
                  type="button"
                  title="放大 (+)"
                  aria-label="放大"
                  onClick={() => setZoom((z) => Math.min(4, Number((z + 0.25).toFixed(2))))}
                  className="w-8 h-8 rounded-full flex items-center justify-center bg-transparent hover:bg-white/15 text-white border-0 cursor-pointer"
                >
                  <ZoomIn size={16} />
                </button>
                <button
                  type="button"
                  title="旋转 90°"
                  aria-label="旋转"
                  onClick={() => setRotation((r) => (r + 90) % 360)}
                  className="w-8 h-8 rounded-full flex items-center justify-center bg-transparent hover:bg-white/15 text-white border-0 cursor-pointer"
                >
                  <RotateCw size={15} />
                </button>

                <div className="w-px h-4 mx-1 bg-white/20" />

                {loadingOriginal ? (
                  <span className="inline-flex items-center gap-1.5 px-2.5 text-xs text-white/75">
                    <Loader2 size={14} className="animate-spin" />
                    加载原图
                  </span>
                ) : activePreviewUrl ? (
                  <>
                    <a
                      href={activePreviewUrl}
                      target="_blank"
                      rel="noopener noreferrer"
                      title="新标签页打开"
                      aria-label="新标签页打开"
                      className="w-8 h-8 rounded-full flex items-center justify-center hover:bg-white/15 text-white no-underline"
                    >
                      <ExternalLink size={15} />
                    </a>
                    <a
                      href={activePreviewUrl}
                      download={payload.fileName || "image"}
                      target="_blank"
                      rel="noopener noreferrer"
                      title="下载原图"
                      className="inline-flex items-center gap-1.5 px-3 h-8 rounded-full text-xs font-medium bg-white/15 hover:bg-white/25 text-white no-underline"
                    >
                      <Download size={14} />
                      下载原图
                    </a>
                  </>
                ) : null}
              </div>
            </div>,
            document.body,
          )
        : null;

    return (
      <>
        <button
          type="button"
          onClick={() => void handleOpenImageLightbox()}
          className="relative block overflow-hidden rounded-[10px] border-0 p-0 cursor-zoom-in bg-transparent text-left transition-opacity hover:opacity-95"
          style={{
            width: 224,
            minHeight: 112,
            maxHeight: 280,
            aspectRatio: `${aspectRatio}`,
            background: isSelf ? "var(--accent-soft)" : "var(--bg-surface)",
          }}
          title={payload.fileName || "点击全屏预览"}
        >
          {thumbUrl ? (
            <img
              src={thumbUrl}
              alt={payload.fileName || "图片消息"}
              loading="lazy"
              className="w-full h-full object-cover block"
            />
          ) : (
            <div
              className="w-full h-full flex flex-col items-center justify-center gap-1.5 text-xs"
              style={{ color: isSelf ? "var(--selection-ink)" : "var(--ink-tertiary)" }}
            >
              {loadingThumb ? (
                <Loader2 size={18} className="animate-spin" />
              ) : (
                <ImageIcon size={20} />
              )}
              <span>{loadingThumb ? (isEn ? "Loading image..." : "加载图片...") : isEn ? "View image" : "点击查看图片"}</span>
            </div>
          )}
        </button>

        {lightboxPortal}
      </>
    );
  }

  if (contentType === ContentType.VOICE) {
    return (
      <VoiceMessagePlayer
        payload={payload}
        isSelf={isSelf}
        isEn={isEn}
        onResolveUrl={onResolveUrl}
        onErrorToast={onErrorToast}
      />
    );
  }

  if (contentType === ContentType.VIDEO) {
    return (
      <div className="flex flex-col gap-1.5 w-[240px]">
        {mediaPlayUrl ? (
          <video
            src={mediaPlayUrl}
            controls
            autoPlay
            className="w-full max-h-[260px] rounded-[8px] bg-black"
          />
        ) : (
          <button
            type="button"
            disabled={actionBusy}
            onClick={() => void handleLoadInlineMedia()}
            className="flex items-center gap-2.5 bg-transparent border-0 p-0 cursor-pointer text-left"
            style={{ color: "inherit" }}
          >
            <span
              className="w-9 h-9 rounded-[9px] flex items-center justify-center shrink-0"
              style={{
                background: isSelf ? "var(--accent-soft)" : "var(--accent-soft)",
                color: isSelf ? "var(--selection-ink)" : "var(--selection-ink)",
              }}
            >
              {actionBusy ? <Loader2 size={16} className="animate-spin" /> : <Film size={16} />}
            </span>
            <div className="min-w-0 flex-1">
              <div className="text-[13px] font-medium truncate">
                {payload.fileName || (isEn ? "Video message" : "视频消息")}
              </div>
              <div className="text-[11px]" style={{ opacity: 0.78 }}>
                {formatFileSize(payload.fileSize) || (isEn ? "Click to play video" : "点击播放视频")}
              </div>
            </div>
          </button>
        )}
      </div>
    );
  }

  return (
    <div className="flex items-center gap-2.5 min-w-[220px] max-w-[280px]">
      <span
        className="w-9 h-9 rounded-[9px] flex items-center justify-center shrink-0"
        style={{
          background: "var(--accent-soft)",
          color: "var(--selection-ink)",
        }}
      >
        <FileText size={17} />
      </span>
      <div className="min-w-0 flex-1">
        <div className="text-[13px] font-medium truncate" title={payload.fileName || (isEn ? "Attachment" : "附件文件")}>
          {payload.fileName || (isEn ? "Attachment" : "附件文件")}
        </div>
        <div className="text-[11px] truncate" style={{ opacity: 0.78 }}>
          {formatFileSize(payload.fileSize) || payload.mimeType || (isEn ? "File" : "文件")}
        </div>
      </div>
      <button
        type="button"
        disabled={actionBusy}
        onClick={() => void handleDownloadFile()}
        aria-label="下载文件"
        title="下载文件"
        className="w-7 h-7 rounded-[7px] flex items-center justify-center border-0 cursor-pointer shrink-0"
        style={{
          background: isSelf ? "var(--accent-soft)" : "var(--bg-surface)",
          color: isSelf ? "var(--ink-bubble-out)" : "var(--ink-primary)",
        }}
      >
        {actionBusy ? <Loader2 size={14} className="animate-spin" /> : <Download size={14} />}
      </button>
    </div>
  );
}
