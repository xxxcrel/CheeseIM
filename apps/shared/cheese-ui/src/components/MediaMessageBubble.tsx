import { useCallback, useEffect, useState } from "react";
import { createPortal } from "react-dom";
import {
  Download,
  ExternalLink,
  FileText,
  Film,
  Image as ImageIcon,
  Loader2,
  Mic,
  RotateCw,
  X,
  ZoomIn,
  ZoomOut,
} from "lucide-react";
import {
  ContentType,
  type AttachmentPayload,
  type MediaVariantName,
} from "../types/im";
import { formatFileSize } from "../utils/media";

export interface MediaMessageBubbleProps {
  contentType: number;
  payload: AttachmentPayload;
  isSelf: boolean;
  /** 外部批量预解析好的缩略图或原始下载 URL */
  resolvedThumbUrl?: string;
  onResolveUrl?: (mediaId: string, variant?: MediaVariantName) => Promise<string | null>;
  onErrorToast?: (text: string) => void;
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
  resolvedThumbUrl,
  onResolveUrl,
  onErrorToast,
}: MediaMessageBubbleProps) {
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
            background: isSelf ? "rgba(255,255,255,0.12)" : "var(--bg-surface)",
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
              style={{ color: isSelf ? "rgba(255,255,255,0.8)" : "var(--ink-tertiary)" }}
            >
              {loadingThumb ? (
                <Loader2 size={18} className="animate-spin" />
              ) : (
                <ImageIcon size={20} />
              )}
              <span>{loadingThumb ? "加载图片..." : "点击查看图片"}</span>
            </div>
          )}
        </button>

        {lightboxPortal}
      </>
    );
  }

  if (contentType === ContentType.VOICE) {
    return (
      <div className="flex flex-col gap-1.5 min-w-[200px]">
        {mediaPlayUrl ? (
          <audio src={mediaPlayUrl} controls autoPlay className="w-full h-9" />
        ) : (
          <button
            type="button"
            disabled={actionBusy}
            onClick={() => void handleLoadInlineMedia()}
            className="flex items-center gap-2.5 bg-transparent border-0 p-0 cursor-pointer text-left"
            style={{ color: "inherit" }}
          >
            <span
              className="w-8 h-8 rounded-full flex items-center justify-center shrink-0"
              style={{
                background: isSelf ? "rgba(255,255,255,0.2)" : "var(--accent-soft)",
                color: isSelf ? "#fff" : "var(--accent)",
              }}
            >
              {actionBusy ? <Loader2 size={15} className="animate-spin" /> : <Mic size={15} />}
            </span>
            <div className="min-w-0">
              <div className="text-[13px] font-medium truncate">
                {payload.fileName || "语音消息"}
              </div>
              <div className="text-[11px]" style={{ opacity: 0.78 }}>
                {payload.durationMs
                  ? `${Math.max(1, Math.round(payload.durationMs / 1000))}″`
                  : formatFileSize(payload.fileSize) || "点击播放"}
              </div>
            </div>
          </button>
        )}
      </div>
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
                background: isSelf ? "rgba(255,255,255,0.2)" : "var(--accent-soft)",
                color: isSelf ? "#fff" : "var(--accent)",
              }}
            >
              {actionBusy ? <Loader2 size={16} className="animate-spin" /> : <Film size={16} />}
            </span>
            <div className="min-w-0 flex-1">
              <div className="text-[13px] font-medium truncate">
                {payload.fileName || "视频消息"}
              </div>
              <div className="text-[11px]" style={{ opacity: 0.78 }}>
                {formatFileSize(payload.fileSize) || "点击播放视频"}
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
          background: isSelf ? "rgba(255,255,255,0.18)" : "var(--accent-soft)",
          color: isSelf ? "#fff" : "var(--accent)",
        }}
      >
        <FileText size={17} />
      </span>
      <div className="min-w-0 flex-1">
        <div className="text-[13px] font-medium truncate" title={payload.fileName || "附件文件"}>
          {payload.fileName || "附件文件"}
        </div>
        <div className="text-[11px] truncate" style={{ opacity: 0.78 }}>
          {formatFileSize(payload.fileSize) || payload.mimeType || "文件"}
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
          background: isSelf ? "rgba(255,255,255,0.2)" : "var(--bg-surface)",
          color: isSelf ? "#fff" : "var(--ink-primary)",
        }}
      >
        {actionBusy ? <Loader2 size={14} className="animate-spin" /> : <Download size={14} />}
      </button>
    </div>
  );
}
