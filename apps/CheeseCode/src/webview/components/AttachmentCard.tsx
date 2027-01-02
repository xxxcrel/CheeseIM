import React, { useEffect, useState } from "react";
import { createPortal } from "react-dom";
import {
  Download,
  RotateCw,
  X,
  ZoomIn,
  ZoomOut,
} from "lucide-react";
import type {
  AttachmentMediaPayload,
  AttachmentMediaVariant,
  AttachmentProjection,
  MessageProjection,
} from "../../shared/events";

export interface AttachmentCardProps {
  message: MessageProjection;
  attachment: AttachmentProjection;
  media?: AttachmentMediaPayload;
  onLoadMedia: (ref: {
    localId: string;
    serverMsgId?: string;
    variant?: AttachmentMediaVariant;
  }) => void;
  onDownload: (ref: { localId: string; serverMsgId?: string }) => void;
}

function formatBytes(bytes?: number): string {
  if (!bytes || bytes <= 0) return "";
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
}

function formatDuration(durationMs?: number): string {
  if (!durationMs || durationMs <= 0) return "";
  const totalSec = Math.max(1, Math.round(durationMs / 100) / 10);
  if (totalSec < 60) {
    return `${totalSec.toFixed(totalSec < 10 ? 1 : 0)}s`;
  }
  const mins = Math.floor(totalSec / 60);
  const secs = Math.round(totalSec % 60);
  return `${mins}:${String(secs).padStart(2, "0")}`;
}

export const AttachmentCard: React.FC<AttachmentCardProps> = ({
  message,
  attachment,
  media,
  onLoadMedia,
  onDownload,
}) => {
  const [requested, setRequested] = useState(false);
  const [originalRequested, setOriginalRequested] = useState(false);
  const [lastValidDataUrl, setLastValidDataUrl] = useState<string | undefined>(
    media?.dataUrl,
  );
  const [lightboxOpen, setLightboxOpen] = useState(false);
  const [zoom, setZoom] = useState(1);
  const [rotation, setRotation] = useState(0);

  useEffect(() => {
    if (media?.dataUrl) {
      setLastValidDataUrl(media.dataUrl);
    }
  }, [media?.dataUrl]);

  useEffect(() => {
    if (!lightboxOpen) return;
    const handleKeyDown = (event: KeyboardEvent) => {
      if (event.key === "Escape") {
        setLightboxOpen(false);
      } else if (event.key === "+" || event.key === "=") {
        setZoom((z) => Math.min(4, Number((z + 0.25).toFixed(2))));
      } else if (event.key === "-") {
        setZoom((z) => Math.max(0.25, Number((z - 0.25).toFixed(2))));
      } else if (event.key === "0") {
        setZoom(1);
        setRotation(0);
      } else if (event.key === "r" || event.key === "R") {
        setRotation((deg) => (deg + 90) % 360);
      }
    };
    window.addEventListener("keydown", handleKeyDown);
    return () => window.removeEventListener("keydown", handleKeyDown);
  }, [lightboxOpen]);

  // 图片自动加载缩略图预览（失败或未命中时 Host 自动回退原图）。
  useEffect(() => {
    if (attachment.kind !== "image" || media?.dataUrl || media?.error || requested) {
      return;
    }
    setRequested(true);
    onLoadMedia({
      localId: message.localId,
      serverMsgId: message.serverMsgId,
      variant: "thumbnail",
    });
  }, [
    attachment.kind,
    media?.dataUrl,
    media?.error,
    message.localId,
    message.serverMsgId,
    onLoadMedia,
    requested,
  ]);

  const handleLoadInline = (variant: AttachmentMediaVariant = "original") => {
    setRequested(true);
    if (variant === "original") {
      setOriginalRequested(true);
    }
    onLoadMedia({
      localId: message.localId,
      serverMsgId: message.serverMsgId,
      variant,
    });
  };

  const handleOpenLightbox = () => {
    if (!displayDataUrl) return;
    setZoom(1);
    setRotation(0);
    setLightboxOpen(true);
    if (!originalRequested) {
      setOriginalRequested(true);
      onLoadMedia({
        localId: message.localId,
        serverMsgId: message.serverMsgId,
        variant: "original",
      });
    }
  };

  const handleDownload = () => {
    onDownload({
      localId: message.localId,
      serverMsgId: message.serverMsgId,
    });
  };

  const sizeLabel = formatBytes(attachment.fileSize);
  const durationLabel = formatDuration(attachment.durationMs);
  const displayName = attachment.fileName || attachment.attachmentId;
  const displayDataUrl = media?.dataUrl || lastValidDataUrl;
  const isLoading = requested && !displayDataUrl && !media?.error;

  if (attachment.kind === "image") {
    return (
      <div className="attachment-card attachment-card-image">
        {displayDataUrl ? (
          <button
            type="button"
            className="attachment-image-trigger"
            onClick={handleOpenLightbox}
            title="点击查看大图"
            aria-label={`查看大图 ${displayName}`}
          >
            <img
              className="attachment-image-preview"
              src={displayDataUrl}
              alt={displayName}
              loading="lazy"
            />
          </button>
        ) : (
          <div className="attachment-image-placeholder">
            <span>
              {media?.error
                ? media.error
                : isLoading
                  ? "正在加载图片…"
                  : displayName}
            </span>
          </div>
        )}
        <div className="attachment-meta-row">
          <span className="attachment-name" title={displayName}>
            {displayName}
          </span>
          {sizeLabel && <span className="attachment-size">{sizeLabel}</span>}
        </div>
        <div className="attachment-actions">
          {displayDataUrl ? (
            <button
              type="button"
              className="btn-secondary btn-xs"
              onClick={handleOpenLightbox}
            >
              查看大图
            </button>
          ) : (
            <button
              type="button"
              className="btn-secondary btn-xs"
              onClick={() => handleLoadInline("original")}
            >
              {media?.error ? "重试加载" : "加载预览"}
            </button>
          )}
          <button
            type="button"
            className="btn-secondary btn-xs"
            onClick={handleDownload}
          >
            保存图片
          </button>
        </div>

        {lightboxOpen &&
          displayDataUrl &&
          createPortal(
            <div
              className="image-lightbox-backdrop"
              role="dialog"
              aria-modal="true"
              aria-label={`图片预览 ${displayName}`}
              onClick={() => setLightboxOpen(false)}
              onWheel={(event) => {
                event.preventDefault();
                const delta = event.deltaY < 0 ? 0.15 : -0.15;
                setZoom((z) =>
                  Math.min(4, Math.max(0.25, Number((z + delta).toFixed(2)))),
                );
              }}
            >
              <div
                className="image-lightbox-bar"
                onClick={(event) => event.stopPropagation()}
              >
                <span className="image-lightbox-title" title={displayName}>
                  {displayName}
                  {sizeLabel ? ` · ${sizeLabel}` : ""}
                </span>
                <div className="image-lightbox-controls">
                  <button
                    type="button"
                    className="image-lightbox-btn"
                    title="缩小 (-)"
                    aria-label="缩小"
                    onClick={() =>
                      setZoom((z) => Math.max(0.25, Number((z - 0.25).toFixed(2))))
                    }
                  >
                    <ZoomOut size={15} />
                  </button>
                  <button
                    type="button"
                    className="image-lightbox-btn image-lightbox-zoom-label"
                    title="重置缩放 (0)"
                    aria-label="重置缩放"
                    onClick={() => {
                      setZoom(1);
                      setRotation(0);
                    }}
                  >
                    {Math.round(zoom * 100)}%
                  </button>
                  <button
                    type="button"
                    className="image-lightbox-btn"
                    title="放大 (+)"
                    aria-label="放大"
                    onClick={() =>
                      setZoom((z) => Math.min(4, Number((z + 0.25).toFixed(2))))
                    }
                  >
                    <ZoomIn size={15} />
                  </button>
                  <button
                    type="button"
                    className="image-lightbox-btn"
                    title="顺时针旋转 90° (R)"
                    aria-label="旋转"
                    onClick={() => setRotation((deg) => (deg + 90) % 360)}
                  >
                    <RotateCw size={15} />
                  </button>
                  <button
                    type="button"
                    className="image-lightbox-btn"
                    title="保存图片"
                    aria-label="保存图片"
                    onClick={handleDownload}
                  >
                    <Download size={15} />
                  </button>
                  <button
                    type="button"
                    className="image-lightbox-btn"
                    title="关闭 (Esc)"
                    aria-label="关闭预览"
                    onClick={() => setLightboxOpen(false)}
                  >
                    <X size={16} />
                  </button>
                </div>
              </div>

              <div
                className="image-lightbox-stage"
                onClick={(event) => event.stopPropagation()}
              >
                <img
                  className="image-lightbox-img"
                  src={displayDataUrl}
                  alt={displayName}
                  style={{
                    transform: `scale(${zoom}) rotate(${rotation}deg)`,
                  }}
                />
              </div>
            </div>,
            document.body,
          )}
      </div>
    );
  }

  if (attachment.kind === "voice") {
    return (
      <div className="attachment-card attachment-card-voice">
        <div className="attachment-header-row">
          <span className="badge badge-attachment-voice">语音</span>
          {durationLabel && <span className="badge">{durationLabel}</span>}
          {sizeLabel && <span className="attachment-size">{sizeLabel}</span>}
        </div>
        <div className="attachment-name" title={displayName}>
          {displayName}
        </div>
        {media?.dataUrl && (
          <audio
            className="attachment-audio-player"
            controls
            autoPlay
            src={media.dataUrl}
          />
        )}
        {media?.error && <div className="attachment-error">{media.error}</div>}
        <div className="attachment-actions">
          {!media?.dataUrl && (
            <button
              type="button"
              className="btn-primary btn-xs"
              disabled={isLoading}
              onClick={() => handleLoadInline("original")}
            >
              {isLoading ? "加载中…" : "播放语音"}
            </button>
          )}
          <button
            type="button"
            className="btn-secondary btn-xs"
            onClick={handleDownload}
          >
            保存音频
          </button>
        </div>
      </div>
    );
  }

  if (attachment.kind === "video") {
    return (
      <div className="attachment-card attachment-card-video">
        <div className="attachment-header-row">
          <span className="badge badge-attachment-video">视频</span>
          {durationLabel && <span className="badge">{durationLabel}</span>}
          {sizeLabel && <span className="attachment-size">{sizeLabel}</span>}
        </div>
        <div className="attachment-name" title={displayName}>
          {displayName}
        </div>
        {media?.dataUrl && (
          <video
            className="attachment-video-player"
            controls
            src={media.dataUrl}
          />
        )}
        {media?.error && <div className="attachment-error">{media.error}</div>}
        <div className="attachment-actions">
          {!media?.dataUrl && (
            <button
              type="button"
              className="btn-primary btn-xs"
              disabled={isLoading}
              onClick={() => handleLoadInline("original")}
            >
              {isLoading ? "加载中…" : "预览播放"}
            </button>
          )}
          <button
            type="button"
            className="btn-secondary btn-xs"
            onClick={handleDownload}
          >
            保存视频
          </button>
        </div>
      </div>
    );
  }

  return (
    <div className="attachment-card attachment-card-file">
      <div className="attachment-header-row">
        <span className="badge">文件</span>
        {attachment.mimeType && (
          <span className="attachment-size" title={attachment.mimeType}>
            {attachment.mimeType}
          </span>
        )}
        {sizeLabel && <span className="attachment-size">{sizeLabel}</span>}
      </div>
      <div className="attachment-name" title={displayName}>
        {displayName}
      </div>
      <div className="attachment-actions">
        <button
          type="button"
          className="btn-primary btn-xs"
          onClick={handleDownload}
        >
          下载保存
        </button>
      </div>
    </div>
  );
};
