import React from "react";
import type { SharePreviewProjection } from "../../shared/events";

export interface SharePreviewPanelProps {
  preview: SharePreviewProjection;
  onCancel: (previewId: string) => void;
  onLogEdit: (previewId: string, editedText: string) => void;
}

const KIND_LABELS: Record<SharePreviewProjection["kind"], string> = {
  code: "代码片段预览",
  commit: "提交摘要预览",
  diff: "Diff 改动块预览",
  log: "脱敏日志预览",
};

export const SharePreviewPanel: React.FC<SharePreviewPanelProps> = ({
  preview,
  onCancel,
  onLogEdit,
}) => {
  const overLimit = preview.byteLength > preview.maxBytes;
  const targetKindLabel = preview.targetKind === "group" ? "群聊" : "单聊";

  return (
    <section
      className="share-preview-panel"
      aria-label={KIND_LABELS[preview.kind]}
    >
      <div className="share-preview-header">
        <div className="share-preview-title-row">
          <span className="share-preview-title">{KIND_LABELS[preview.kind]}</span>
          <span className="badge badge-variant">{preview.badge}</span>
        </div>
        <button
          type="button"
          className="btn-secondary btn-xs"
          onClick={() => onCancel(preview.previewId)}
        >
          取消预览
        </button>
      </div>

      <div className="share-preview-target">
        <span className="badge badge-target">{targetKindLabel}</span>
        <span className="share-preview-target-name" title={preview.targetName}>
          {preview.targetName}
        </span>
        <span className="share-preview-target-id" title={preview.targetId}>
          ({preview.targetId})
        </span>
      </div>

      <div className="share-preview-stats">
        <span className={overLimit ? "byte-count byte-count-over" : "byte-count"}>
          {preview.byteLength} / {preview.maxBytes} B
        </span>
        {preview.redactionSummary && preview.redactionSummary.length > 0 && (
          <div className="redaction-summary">
            <span>已脱敏：</span>
            {preview.redactionSummary.map((item) => (
              <span className="badge badge-redaction" key={item.category}>
                {item.category} ×{item.count}
              </span>
            ))}
          </div>
        )}
      </div>

      {preview.hasAmbiguityWarning && (
        <div className="share-preview-warning" role="alert">
          内容包含与协议结束标记冲突的独立行，请修改后再发送。
        </div>
      )}

      {preview.kind === "log" ? (
        <textarea
          className="share-preview-textarea"
          value={preview.finalText}
          onChange={(e) => onLogEdit(preview.previewId, e.target.value)}
          aria-label="编辑脱敏日志预览（修改后将由宿主重新脱敏校验）"
          rows={6}
          spellCheck={false}
        />
      ) : (
        <pre className="code-card-pre share-preview-pre">
          <code className="code-card-code">{preview.finalText}</code>
        </pre>
      )}

      <div className="share-preview-note">
        发送需在 VS Code 原生确认对话框中核对并确认；此预览不会写入普通聊天草稿。
      </div>
    </section>
  );
};
