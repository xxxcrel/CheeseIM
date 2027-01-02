import React, { useEffect, useState } from "react";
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
    onLoadMedia({
      localId: message.localId,
      serverMsgId: message.serverMsgId,
      variant,
    });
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
  const isLoading = requested && !media?.dataUrl && !media?.error;

  if (attachment.kind === "image") {
    return (
      <div className="attachment-card attachment-card-image">
        {media?.dataUrl ? (
          <img
            className="attachment-image-preview"
            src={media.dataUrl}
            alt={displayName}
            loading="lazy"
          />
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
          {!media?.dataUrl && (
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
