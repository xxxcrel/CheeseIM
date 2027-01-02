import * as crypto from "node:crypto";
import * as path from "node:path";
import * as vscode from "vscode";
import type {
  RedactionSummaryItem,
  SharePreviewProjection,
} from "../shared/events";
import {
  DEFAULT_MAX_MESSAGE_BYTES,
  encodeCodeShare,
  encodeCommitShare,
  encodeDiffShare,
  encodeLogShare,
  type DiffSource,
  type TextRange,
} from "../shared/shareFormat";
import {
  detectSensitiveCodeContent,
  sanitizeLogInput,
} from "../shared/logSanitizer";
import { resolveSafeWorkspaceFile } from "./git";
import type {
  GitReadOnlyAdapter,
  ProjectGroupService,
  SessionService,
  SharePreviewSink,
  ShareService,
} from "./contracts";

const SENSITIVE_EXACT_NAMES: ReadonlySet<string> = new Set([
  ".env",
  "id_rsa",
  "id_ed25519",
  "id_ecdsa",
  "id_dsa",
  "credentials.json",
  ".npmrc",
  ".netrc",
  ".pypirc",
  ".pgpass",
]);

const SENSITIVE_EXTS: ReadonlySet<string> = new Set([
  ".pem",
  ".key",
  ".p12",
  ".pfx",
]);

/**
 * Blocks obvious sensitive configuration/credential files from code/log sharing.
 */
export function isSensitiveFilePath(relPath: string): boolean {
  if (typeof relPath !== "string" || relPath.length === 0) {
    return false;
  }
  const segments = relPath.split(/[/\\]/);
  const baseName = (segments[segments.length - 1] ?? "").toLowerCase();
  if (baseName.length === 0) {
    return false;
  }
  if (SENSITIVE_EXACT_NAMES.has(baseName)) {
    return true;
  }
  if (baseName.startsWith(".env.")) {
    return true;
  }
  if (
    baseName.startsWith("id_rsa.") ||
    baseName.startsWith("id_ed25519.") ||
    baseName.startsWith("id_ecdsa.") ||
    baseName.startsWith("id_dsa.")
  ) {
    return true;
  }
  if (baseName.startsWith("secrets.") || baseName.startsWith("secret.")) {
    return true;
  }
  if (baseName.startsWith("credentials.")) {
    return true;
  }
  const ext = path.extname(baseName);
  if (SENSITIVE_EXTS.has(ext)) {
    return true;
  }
  return false;
}

interface PendingPreview {
  previewId: string;
  kind: "code" | "commit" | "diff" | "log";
  epoch: number;
  generation: number;
  targetConversationId: string;
  targetKind: "direct" | "group";
  targetName: string;
  targetId: string;
  finalText: string;
  byteLength: number;
  maxBytes: number;
  badge: string;
  redactionSummary?: RedactionSummaryItem[];
  hasAmbiguityWarning?: boolean;
  docUri?: string;
  docVersion?: number;
  repoKey?: string;
  consuming: boolean;
  consumed: boolean;
  invalidated: boolean;
}

interface TargetConversationChoice {
  conversationId: string;
  kind: "direct" | "group";
  name: string;
  targetId: string;
}

function getEffectiveMaxBytes(): number {
  const cfg = vscode.workspace.getConfiguration("cheeseim");
  const configured = cfg.get<number>(
    "maxMessageBytes",
    DEFAULT_MAX_MESSAGE_BYTES,
  );
  if (typeof configured !== "number" || !Number.isFinite(configured)) {
    return DEFAULT_MAX_MESSAGE_BYTES;
  }
  return Math.min(Math.floor(configured), DEFAULT_MAX_MESSAGE_BYTES);
}

function getCustomRedactionPatterns(): string[] {
  const cfg = vscode.workspace.getConfiguration("cheeseim");
  const raw = cfg.get<string[]>("logRedactionPatterns", []);
  return Array.isArray(raw) ? raw : [];
}

function isWholeFileSelection(
  doc: vscode.TextDocument,
  selection: vscode.Selection,
): boolean {
  if (doc.lineCount <= 1) {
    return false;
  }
  if (selection.start.line !== 0 || selection.start.character !== 0) {
    return false;
  }
  const lastLineIdx = doc.lineCount - 1;
  const lastLineLen = doc.lineAt(lastLineIdx).text.length;
  return (
    selection.end.line === lastLineIdx &&
    selection.end.character >= lastLineLen
  );
}

function selectionToTextRange(selection: vscode.Selection): TextRange {
  return {
    startLine: selection.start.line + 1,
    startCol: selection.start.character + 1,
    endLine: selection.end.line + 1,
    endCol: selection.end.character + 1,
  };
}

function toProjection(preview: PendingPreview): SharePreviewProjection {
  return {
    previewId: preview.previewId,
    kind: preview.kind,
    targetConversationId: preview.targetConversationId,
    targetKind: preview.targetKind,
    targetName: preview.targetName,
    targetId: preview.targetId,
    finalText: preview.finalText,
    byteLength: preview.byteLength,
    maxBytes: preview.maxBytes,
    badge: preview.badge,
    redactionSummary: preview.redactionSummary,
    hasAmbiguityWarning: preview.hasAmbiguityWarning,
  };
}

export class ShareController implements ShareService {
  private readonly activePreviews = new Map<string, PendingPreview>();
  private readonly disposables: vscode.Disposable[] = [];

  constructor(
    private readonly session: SessionService,
    private readonly projects: ProjectGroupService,
    private readonly git: GitReadOnlyAdapter,
    private readonly previewSink: SharePreviewSink,
  ) {
    this.disposables.push(
      vscode.workspace.onDidChangeTextDocument((ev) => {
        const uriStr = ev.document.uri.toString();
        for (const preview of this.activePreviews.values()) {
          if (
            preview.docUri === uriStr &&
            preview.docVersion !== undefined &&
            ev.document.version !== preview.docVersion
          ) {
            this.invalidatePreview(preview.previewId, "文档已修改，预览已失效");
          }
        }
      }),
    );

    this.disposables.push(
      vscode.workspace.onDidCloseTextDocument((doc) => {
        const uriStr = doc.uri.toString();
        for (const preview of this.activePreviews.values()) {
          if (preview.docUri === uriStr) {
            this.invalidatePreview(preview.previewId, "文档已关闭，预览已失效");
          }
        }
      }),
    );

    this.disposables.push(
      this.session.onStateChange(() => {
        const snap = this.session.getSnapshot();
        if (!this.session.isConnected() || snap.phase === "signed_out") {
          this.invalidateAllPreviews("连接断开或账号变更，预览已失效");
          return;
        }
        const currentEpoch = this.session.getEpoch();
        for (const preview of this.activePreviews.values()) {
          if (preview.epoch !== currentEpoch) {
            this.invalidatePreview(preview.previewId, "会话已切换，预览已失效");
          }
        }
      }),
    );
  }

  private invalidatePreview(previewId: string, _reason?: string): void {
    const preview = this.activePreviews.get(previewId);
    if (!preview) return;
    preview.invalidated = true;
    this.activePreviews.delete(previewId);
    this.previewSink.showPreview(null);
  }

  invalidateAllPreviews(_reason?: string): void {
    for (const preview of this.activePreviews.values()) {
      preview.invalidated = true;
    }
    this.activePreviews.clear();
    this.previewSink.showPreview(null);
  }

  cancelPreview(previewId: string): void {
    this.invalidatePreview(previewId);
  }

  editLogPreview(previewId: string, editedText: string): void {
    const preview = this.activePreviews.get(previewId);
    if (
      !preview ||
      preview.kind !== "log" ||
      preview.consumed ||
      preview.invalidated
    ) {
      return;
    }

    // Invalidate any prior confirmation round immediately.
    preview.generation += 1;

    const sanitized = sanitizeLogInput(editedText, getCustomRedactionPatterns());
    if (sanitized.blocked) {
      this.invalidatePreview(previewId);
      void vscode.window.showErrorMessage(
        sanitized.blockReason ?? "检测到敏感内容，已禁止发送。",
      );
      return;
    }
    if (!sanitized.hasEffectiveContent) {
      this.invalidatePreview(previewId);
      void vscode.window.showWarningMessage("脱敏后日志内容为空，已取消分享。");
      return;
    }

    const encoded = encodeLogShare(
      { sanitizedBody: sanitized.sanitizedText },
      preview.maxBytes,
    );
    if (!encoded.ok) {
      void vscode.window.showErrorMessage(encoded.message);
      return;
    }

    preview.finalText = encoded.text;
    preview.byteLength = encoded.byteLength;
    preview.redactionSummary = sanitized.hits.map((h) => ({
      category: h.category,
      count: h.count,
    }));

    this.previewSink.showPreview(toProjection(preview));
  }

  private ensureSignedInAndConnected(): boolean {
    const snap = this.session.getSnapshot();
    if (!snap.userId || !this.session.isConnected()) {
      void vscode.window.showErrorMessage("请先登录并连接到 CheeseIM。");
      return false;
    }
    return true;
  }

  private async pickTargetConversation(
    preferredConversationId?: string,
  ): Promise<TargetConversationChoice | null> {
    const binding = await this.projects.getBindingForActiveContext();
    const defaultGroupId = binding?.defaultGroupId ?? null;
    const conversations = this.session
      .getConversations()
      .filter((c) => c.kind === "direct" || c.kind === "group");

    const items: Array<
      vscode.QuickPickItem & {
        choice: TargetConversationChoice;
        priority: number;
      }
    > = conversations.map((c) => {
      const kind = c.kind === "group" ? "group" : "direct";
      const isPreferred =
        Boolean(preferredConversationId) &&
        c.conversationId === preferredConversationId;
      const isDefault = kind === "group" && defaultGroupId === c.targetId;
      const kindLabel = kind === "group" ? "群聊" : "单聊";
      const priority = isPreferred ? 2 : isDefault ? 1 : 0;
      const label = isPreferred
        ? `$(comment-discussion) ${c.title}`
        : isDefault
          ? `$(star-full) ${c.title}`
          : c.title;
      const detail = isPreferred
        ? isDefault
          ? "当前聊天会话 · 默认项目群"
          : "当前聊天会话（直接回车发送到这里）"
        : isDefault
          ? "默认项目群（临时切换不会修改默认设置）"
          : undefined;
      return {
        label,
        description: `${kindLabel} · ${c.targetId}`,
        detail,
        priority,
        choice: {
          conversationId: c.conversationId,
          kind,
          name: c.title,
          targetId: c.targetId,
        },
      };
    });

    // Include bound groups that may not yet be in the open conversation list.
    if (binding && binding.groupIds.length > 0) {
      const existingGroupIds = new Set(
        conversations.filter((c) => c.kind === "group").map((c) => c.targetId),
      );
      try {
        const joined = await this.session.listJoinedGroups();
        for (const g of joined) {
          if (
            binding.groupIds.includes(g.groupId) &&
            !existingGroupIds.has(g.groupId)
          ) {
            const isDefault = defaultGroupId === g.groupId;
            items.push({
              label: isDefault ? `$(star-full) ${g.groupName}` : g.groupName,
              description: `群聊 · ${g.groupId}`,
              detail: isDefault
                ? "默认项目群（临时切换不会修改默认设置）"
                : "项目绑定群",
              priority: isDefault ? 1 : 0,
              choice: {
                conversationId: "",
                kind: "group",
                name: g.groupName,
                targetId: g.groupId,
              },
            });
          }
        }
      } catch {
        // Ignore; user can still pick from local conversations.
      }
    }

    if (items.length === 0) {
      void vscode.window.showWarningMessage("当前没有可用的目标会话。");
      return null;
    }

    items.sort((a, b) => b.priority - a.priority);

    const picked = await vscode.window.showQuickPick(items, {
      title: "选择分享目标会话",
      placeHolder: preferredConversationId
        ? "已置顶当前聊天会话，回车即可发往当前会话"
        : defaultGroupId
          ? `已置顶默认项目群 (${defaultGroupId})`
          : "选择要发送到的群聊或单聊",
    });
    if (!picked) {
      return null;
    }

    const choice = picked.choice;
    if (choice.kind === "group" && !choice.conversationId) {
      const conv = this.session.ensureGroupConversation(
        choice.targetId,
        choice.name,
      );
      if (!conv) {
        void vscode.window.showErrorMessage("无法创建群聊会话，请稍后重试。");
        return null;
      }
      choice.conversationId = conv.conversationId;
    }
    return choice;
  }

  private async confirmAndSendPreview(preview: PendingPreview): Promise<void> {
    this.activePreviews.set(preview.previewId, preview);
    this.previewSink.showPreview(toProjection(preview));

    const kindLabel = preview.targetKind === "group" ? "群聊" : "单聊";
    const detailLines = [
      `目标：${preview.targetName} (${kindLabel} · ${preview.targetId})`,
      `类型：${preview.badge}`,
      `大小：${preview.byteLength} / ${preview.maxBytes} 字节`,
    ];
    if (preview.redactionSummary && preview.redactionSummary.length > 0) {
      const summary = preview.redactionSummary
        .map((s) => `${s.category}×${s.count}`)
        .join(", ");
      detailLines.push(`脱敏统计：${summary}`);
    }

    const confirmBtn = "确认发送";
    const choice = await vscode.window.showInformationMessage(
      `确认发送分享内容到「${preview.targetName}」？`,
      { modal: true, detail: detailLines.join("\n") },
      confirmBtn,
    );

    if (choice !== confirmBtn) {
      this.invalidatePreview(preview.previewId);
      return;
    }

    // Synchronous atomic guard against double-click / concurrent confirm.
    const current = this.activePreviews.get(preview.previewId);
    if (
      !current ||
      current.consumed ||
      current.invalidated ||
      current.consuming ||
      current.generation !== preview.generation
    ) {
      return;
    }
    current.consuming = true;

    try {
      // Async re-checks before sending.
      if (
        this.session.getEpoch() !== current.epoch ||
        !this.session.isConnected()
      ) {
        this.invalidatePreview(current.previewId);
        void vscode.window.showErrorMessage("连接状态或账号已变更，已取消发送。");
        return;
      }

      if (current.docUri !== undefined && current.docVersion !== undefined) {
        const activeDoc = vscode.window.activeTextEditor?.document;
        if (
          activeDoc &&
          activeDoc.uri.toString() === current.docUri &&
          activeDoc.version !== current.docVersion
        ) {
          this.invalidatePreview(current.previewId);
          void vscode.window.showWarningMessage("源文件已修改，已取消发送。");
          return;
        }
      }

      if (current.repoKey) {
        const activeCtx = await this.projects.getActiveContext();
        if (activeCtx?.repoKey && activeCtx.repoKey !== current.repoKey) {
          this.invalidatePreview(current.previewId);
          void vscode.window.showWarningMessage(
            "当前仓库上下文已变更，已取消发送。",
          );
          return;
        }
      }

      if (current.targetKind === "group") {
        const membership = await this.projects.verifyGroupMembership(
          current.targetId,
        );
        if (!membership.ok) {
          this.invalidatePreview(current.previewId);
          void vscode.window.showErrorMessage(membership.message);
          return;
        }
      }

      // Final synchronous single-use consumption check.
      if (current.consumed || current.invalidated) {
        return;
      }
      current.consumed = true;
      this.activePreviews.delete(current.previewId);
      this.previewSink.showPreview(null);

      await this.session.sendText(current.targetConversationId, current.finalText);
      await this.previewSink.focusChatForConversation(
        current.targetConversationId,
      );
    } finally {
      current.consuming = false;
    }
  }

  async shareSelectionCommand(): Promise<void> {
    if (!vscode.workspace.isTrusted) {
      void vscode.window.showErrorMessage(
        "当前工作区未受信任，已禁用代码选区分享。",
      );
      return;
    }
    if (!this.ensureSignedInAndConnected()) {
      return;
    }

    const editor = vscode.window.activeTextEditor;
    if (!editor) {
      void vscode.window.showWarningMessage("请先在编辑器中选中一段代码。");
      return;
    }
    if (editor.selections.length !== 1) {
      void vscode.window.showWarningMessage("仅支持单个连续选区分享。");
      return;
    }
    const selection = editor.selection;
    if (selection.isEmpty) {
      void vscode.window.showWarningMessage("当前选区为空。");
      return;
    }

    const doc = editor.document;
    if (doc.isUntitled || doc.uri.scheme !== "file") {
      void vscode.window.showWarningMessage(
        "仅支持分享已保存的本地工作区文件选区。",
      );
      return;
    }

    const repoFile = this.git.isGitAvailable()
      ? await this.git.getRepositoryForFile(doc.uri)
      : null;
    const safe = resolveSafeWorkspaceFile(
      doc.uri,
      vscode.workspace.workspaceFolders,
      repoFile?.repoRootPath ?? null,
    );
    if (!safe.ok) {
      void vscode.window.showErrorMessage(`拒绝分享：${safe.reason}`);
      return;
    }

    if (isSensitiveFilePath(safe.relativePath)) {
      void vscode.window.showErrorMessage("检测到敏感配置文件，已禁止分享。");
      return;
    }

    if (isWholeFileSelection(doc, selection)) {
      void vscode.window.showWarningMessage(
        "禁止整文件分享，请缩小选区后重试。",
      );
      return;
    }

    // Read ONLY the selected text (never full document or process.env).
    const rawText = doc.getText(selection);
    const snapshotEpoch = this.session.getEpoch();
    const snapshotDocVersion = doc.version;
    const snapshotDocUri = doc.uri.toString();
    const snapshotLang = doc.languageId || "text";
    const snapshotRange = selectionToTextRange(selection);

    const sensitiveHits = detectSensitiveCodeContent(rawText);
    if (sensitiveHits.length > 0) {
      const labels = sensitiveHits.map((h) => h.label).join("、");
      void vscode.window.showErrorMessage(
        `检测到敏感内容（${labels}），已禁止发送。`,
      );
      return;
    }

    const activeCtx = await this.projects.getActiveContext();
    const repoKey =
      repoFile && !repoFile.isLocalOnly && activeCtx && !activeCtx.isLocalOnly
        ? activeCtx.repoKey
        : undefined;

    let includeRepoCoord = false;
    if (repoFile && repoKey) {
      const modePick = await vscode.window.showQuickPick(
        [
          {
            label: "附带仓库坐标（可定位）",
            description: `${repoKey} · ${safe.relativePath}`,
            include: true,
          },
          {
            label: "仅发送代码片段",
            description: "不包含仓库标识和文件路径",
            include: false,
          },
        ],
        { title: "选择分享模式" },
      );
      if (!modePick) {
        return;
      }
      includeRepoCoord = modePick.include;
    }

    const target = await this.pickTargetConversation();
    if (!target) {
      return;
    }

    const maxBytes = getEffectiveMaxBytes();
    let encoded;
    let badge: string;

    if (includeRepoCoord && repoFile && repoKey) {
      if (repoFile.isCleanAtHead && repoFile.headCommitHash) {
        encoded = encodeCodeShare(
          {
            variant: "commit",
            lang: snapshotLang,
            repo: repoKey,
            path: safe.relativePath,
            rev: repoFile.headCommitHash,
            range: snapshotRange,
            body: rawText,
          },
          maxBytes,
        );
        badge = `提交 ${repoFile.headCommitHash.slice(0, 7)}`;
      } else {
        encoded = encodeCodeShare(
          {
            variant: "snapshot",
            lang: snapshotLang,
            repo: repoKey,
            path: safe.relativePath,
            range: snapshotRange,
            body: rawText,
          },
          maxBytes,
        );
        badge = "工作区快照";
      }
    } else {
      encoded = encodeCodeShare(
        {
          variant: "snippet",
          lang: snapshotLang,
          body: rawText,
        },
        maxBytes,
      );
      badge = "仅片段";
    }

    if (!encoded.ok) {
      void vscode.window.showErrorMessage(encoded.message);
      return;
    }

    const preview: PendingPreview = {
      previewId: crypto.randomUUID(),
      kind: "code",
      epoch: snapshotEpoch,
      generation: 1,
      targetConversationId: target.conversationId,
      targetKind: target.kind,
      targetName: target.name,
      targetId: target.targetId,
      finalText: encoded.text,
      byteLength: encoded.byteLength,
      maxBytes,
      badge: encoded.degradedToSnippet ? "仅片段（已降级）" : badge,
      docUri: snapshotDocUri,
      docVersion: snapshotDocVersion,
      repoKey: includeRepoCoord ? repoKey : undefined,
      consuming: false,
      consumed: false,
      invalidated: false,
    };

    await this.confirmAndSendPreview(preview);
  }

  async shareCommitCommand(preferredConversationId?: string): Promise<void> {
    if (!vscode.workspace.isTrusted) {
      void vscode.window.showErrorMessage(
        "当前工作区未受信任，已禁用提交分享。",
      );
      return;
    }
    if (!this.ensureSignedInAndConnected()) {
      return;
    }
    if (!this.git.isGitAvailable()) {
      void vscode.window.showErrorMessage("Git 扩展不可用，无法分享提交摘要。");
      return;
    }

    const activeCtx = await this.projects.getActiveContext();
    if (!activeCtx || activeCtx.isLocalOnly) {
      void vscode.window.showWarningMessage(
        "当前仓库缺少已确认的远端标识，无法分享提交摘要。",
      );
      return;
    }

    const commits = await this.git.listRecentCommits(activeCtx.repoRootPath, 20);
    if (commits.length === 0) {
      void vscode.window.showInformationMessage("未找到可分享的提交记录。");
      return;
    }

    const pickedCommit = await vscode.window.showQuickPick(
      commits.map((c) => {
        const subject = c.message.split(/\r?\n/)[0] ?? c.message;
        return {
          label: `$(git-commit) ${c.shortHash} ${subject}`,
          description: c.authorDate?.toISOString().slice(0, 10),
          subject,
          commit: c,
        };
      }),
      { title: "选择要分享的提交" },
    );
    if (!pickedCommit) {
      return;
    }

    const commit = pickedCommit.commit;
    const sensitiveHits = detectSensitiveCodeContent(commit.message);
    if (sensitiveHits.length > 0) {
      const labels = sensitiveHits.map((h) => h.label).join("、");
      void vscode.window.showErrorMessage(
        `提交信息包含敏感内容（${labels}），已禁止发送。`,
      );
      return;
    }

    const target = await this.pickTargetConversation(preferredConversationId);
    if (!target) {
      return;
    }

    const maxBytes = getEffectiveMaxBytes();
    const encoded = encodeCommitShare(
      {
        repo: activeCtx.repoKey,
        rev: commit.hash,
        subject: pickedCommit.subject,
      },
      maxBytes,
    );
    if (!encoded.ok) {
      void vscode.window.showErrorMessage(encoded.message);
      return;
    }

    const preview: PendingPreview = {
      previewId: crypto.randomUUID(),
      kind: "commit",
      epoch: this.session.getEpoch(),
      generation: 1,
      targetConversationId: target.conversationId,
      targetKind: target.kind,
      targetName: target.name,
      targetId: target.targetId,
      finalText: encoded.text,
      byteLength: encoded.byteLength,
      maxBytes,
      badge: `提交 ${commit.shortHash}`,
      repoKey: activeCtx.repoKey,
      consuming: false,
      consumed: false,
      invalidated: false,
    };

    await this.confirmAndSendPreview(preview);
  }

  async shareDiffHunkCommand(preferredConversationId?: string): Promise<void> {
    if (!vscode.workspace.isTrusted) {
      void vscode.window.showErrorMessage(
        "当前工作区未受信任，已禁用 Diff 分享。",
      );
      return;
    }
    if (!this.ensureSignedInAndConnected()) {
      return;
    }
    if (!this.git.isGitAvailable() || typeof this.git.extractDiffHunks !== "function") {
      void vscode.window.showErrorMessage("Git 扩展不可用，无法提取 Diff 改动块。");
      return;
    }

    const activeCtx = await this.projects.getActiveContext();
    if (!activeCtx) {
      void vscode.window.showWarningMessage("当前未检测到可用的本地 Git 仓库。");
      return;
    }

    let relPath: string | undefined;
    let cursorLine1: number | undefined;
    const editor = vscode.window.activeTextEditor;
    if (editor && !editor.document.isUntitled && editor.document.uri.scheme === "file") {
      const safe = resolveSafeWorkspaceFile(
        editor.document.uri,
        vscode.workspace.workspaceFolders,
        activeCtx.repoRootPath,
      );
      if (safe.ok) {
        relPath = safe.relativePath;
        cursorLine1 = editor.selection.active.line + 1;
      }
    }

    if (!relPath && typeof this.git.listChangedFiles === "function") {
      const changed = await this.git.listChangedFiles(activeCtx.repoRootPath);
      if (changed.length === 0) {
        void vscode.window.showInformationMessage("当前仓库暂无工作树或暂存区改动文件。");
        return;
      }
      const pickedFile = await vscode.window.showQuickPick(
        changed.map((f) => ({
          label: path.basename(f.relativePath),
          description: f.relativePath,
          detail: [
            f.staged ? "暂存区" : "",
            f.unstaged ? "工作树" : "",
          ]
            .filter(Boolean)
            .join(" · "),
          file: f,
        })),
        { title: "选择要分享 Diff 的文件" },
      );
      if (!pickedFile) {
        return;
      }
      relPath = pickedFile.file.relativePath;
    }

    if (!relPath) {
      void vscode.window.showWarningMessage("请先打开一个仓库内文件或确保存在改动文件。");
      return;
    }

    if (isSensitiveFilePath(relPath)) {
      void vscode.window.showErrorMessage("检测到敏感配置文件，已禁止分享 Diff。");
      return;
    }

    const sourcePick = await vscode.window.showQuickPick(
      [
        { label: "工作树改动", description: "git diff", source: "working" as DiffSource },
        { label: "暂存区改动", description: "git diff --cached", source: "staged" as DiffSource },
        { label: "对比两个提交", description: "git diff <base> <head>", source: "commits" as DiffSource },
      ],
      { title: `选择 Diff 来源：${relPath}` },
    );
    if (!sourcePick) {
      return;
    }

    let commitPair: { baseRev: string; headRev: string } | undefined;
    if (sourcePick.source === "commits") {
      const commits = await this.git.listRecentCommits(activeCtx.repoRootPath, 20);
      if (commits.length < 2) {
        void vscode.window.showWarningMessage("仓库提交数量不足 2 个，无法对比两个提交。");
        return;
      }
      const basePick = await vscode.window.showQuickPick(
        commits.map((c) => ({
          label: `$(git-commit) ${c.shortHash} ${c.message.split(/\r?\n/)[0] ?? c.message}`,
          description: c.authorDate?.toISOString().slice(0, 10),
          commit: c,
        })),
        { title: "选择基准提交 (base)" },
      );
      if (!basePick) return;
      const headPick = await vscode.window.showQuickPick(
        commits
          .filter((c) => c.hash !== basePick.commit.hash)
          .map((c) => ({
            label: `$(git-commit) ${c.shortHash} ${c.message.split(/\r?\n/)[0] ?? c.message}`,
            description: c.authorDate?.toISOString().slice(0, 10),
            commit: c,
          })),
        { title: "选择目标提交 (head)" },
      );
      if (!headPick) return;
      commitPair = { baseRev: basePick.commit.hash, headRev: headPick.commit.hash };
    }

    const extracted = await this.git.extractDiffHunks(
      activeCtx.repoRootPath,
      relPath,
      sourcePick.source,
      commitPair,
    );
    if (!extracted.ok) {
      void vscode.window.showWarningMessage(extracted.message);
      return;
    }

    let selectedHunk = extracted.hunks[0];
    if (extracted.hunks.length > 1) {
      const cursorHunkIdx =
        cursorLine1 !== undefined
          ? extracted.hunks.findIndex(
              (h) =>
                cursorLine1! >= h.newStart &&
                cursorLine1! <= h.newStart + Math.max(0, h.newLines - 1),
            )
          : -1;
      const ordered =
        cursorHunkIdx > 0
          ? [
              extracted.hunks[cursorHunkIdx],
              ...extracted.hunks.filter((_, idx) => idx !== cursorHunkIdx),
            ]
          : extracted.hunks;
      const pickedHunk = await vscode.window.showQuickPick(
        ordered.map((h, idx) => ({
          label: idx === 0 && cursorHunkIdx >= 0 ? `$(target) ${h.header}` : h.header,
          description: h.summary,
          hunk: h,
        })),
        { title: `选择单个改动块（共 ${extracted.hunks.length} 个 Hunk）` },
      );
      if (!pickedHunk) return;
      selectedHunk = pickedHunk.hunk;
    }

    const sensitiveHits = detectSensitiveCodeContent(selectedHunk.body);
    if (sensitiveHits.length > 0) {
      const labels = sensitiveHits.map((h) => h.label).join("、");
      void vscode.window.showErrorMessage(
        `Diff 内容包含敏感信息（${labels}），已禁止发送。`,
      );
      return;
    }

    let includeRepoId = !activeCtx.isLocalOnly;
    if (!activeCtx.isLocalOnly) {
      const coordPick = await vscode.window.showQuickPick(
        [
          { label: "附带仓库标识", description: activeCtx.repoKey, include: true },
          { label: "隐藏仓库标识", description: "仅分享相对路径与 Diff 块", include: false },
        ],
        { title: "选择 Diff 元数据选项" },
      );
      if (!coordPick) return;
      includeRepoId = coordPick.include;
    }

    const target = await this.pickTargetConversation(preferredConversationId);
    if (!target) {
      return;
    }

    const maxBytes = getEffectiveMaxBytes();
    const encoded = encodeDiffShare(
      {
        source: sourcePick.source,
        ...(includeRepoId ? { repo: activeCtx.repoKey } : {}),
        oldPath: extracted.oldPath,
        newPath: extracted.newPath,
        ...(extracted.baseRev ? { baseRev: extracted.baseRev } : {}),
        ...(extracted.headRev ? { headRev: extracted.headRev } : {}),
        oldStart: selectedHunk.oldStart,
        oldLines: selectedHunk.oldLines,
        newStart: selectedHunk.newStart,
        newLines: selectedHunk.newLines,
        body: selectedHunk.body,
      },
      maxBytes,
    );
    if (!encoded.ok) {
      void vscode.window.showErrorMessage(encoded.message);
      return;
    }

    const sourceBadge =
      sourcePick.source === "commits"
        ? "Diff 提交对比"
        : sourcePick.source === "staged"
          ? "Diff 暂存区"
          : "Diff 工作树";
    const preview: PendingPreview = {
      previewId: crypto.randomUUID(),
      kind: "diff",
      epoch: this.session.getEpoch(),
      generation: 1,
      targetConversationId: target.conversationId,
      targetKind: target.kind,
      targetName: target.name,
      targetId: target.targetId,
      finalText: encoded.text,
      byteLength: encoded.byteLength,
      maxBytes,
      badge: sourceBadge,
      repoKey: includeRepoId ? activeCtx.repoKey : undefined,
      consuming: false,
      consumed: false,
      invalidated: false,
    };

    await this.confirmAndSendPreview(preview);
  }

  async shareLogCommand(preferredConversationId?: string): Promise<void> {
    if (!this.ensureSignedInAndConnected()) {
      return;
    }

    const sourceOptions: Array<{
      label: string;
      id: "selection" | "clipboard";
    }> = [];

    const editor = vscode.window.activeTextEditor;
    if (
      vscode.workspace.isTrusted &&
      editor &&
      !editor.selection.isEmpty &&
      editor.document.uri.scheme === "file"
    ) {
      sourceOptions.push({
        label: "从当前编辑器选区脱敏",
        id: "selection",
      });
    }
    sourceOptions.push({
      label: "粘贴日志（从剪贴板读取一次）",
      id: "clipboard",
    });

    const sourcePick = await vscode.window.showQuickPick(sourceOptions, {
      title: "选择日志来源",
    });
    if (!sourcePick) {
      return;
    }

    let rawLog: string;
    if (sourcePick.id === "selection") {
      if (!vscode.workspace.isTrusted || !editor) {
        void vscode.window.showErrorMessage("当前工作区未受信任或无活动选区。");
        return;
      }
      const repoFile = this.git.isGitAvailable()
        ? await this.git.getRepositoryForFile(editor.document.uri)
        : null;
      const safe = resolveSafeWorkspaceFile(
        editor.document.uri,
        vscode.workspace.workspaceFolders,
        repoFile?.repoRootPath ?? null,
      );
      if (!safe.ok) {
        void vscode.window.showErrorMessage(`拒绝读取选区：${safe.reason}`);
        return;
      }
      if (isSensitiveFilePath(safe.relativePath)) {
        void vscode.window.showErrorMessage("检测到敏感配置文件，已禁止读取。");
        return;
      }
      rawLog = editor.document.getText(editor.selection);
    } else {
      // Read clipboard ONCE on explicit user action; never poll.
      rawLog = await vscode.env.clipboard.readText();
    }

    // Sanitize immediately in host memory and drop raw reference.
    const sanitized = sanitizeLogInput(rawLog, getCustomRedactionPatterns());
    rawLog = "";

    if (sanitized.blocked) {
      void vscode.window.showErrorMessage(
        sanitized.blockReason ?? "检测到私钥或高危敏感信息，已禁止发送。",
      );
      return;
    }
    if (!sanitized.hasEffectiveContent) {
      void vscode.window.showWarningMessage(
        "脱敏后日志没有有效内容，已取消分享。",
      );
      return;
    }

    const target = await this.pickTargetConversation(preferredConversationId);
    if (!target) {
      return;
    }

    const maxBytes = getEffectiveMaxBytes();
    const encoded = encodeLogShare(
      { sanitizedBody: sanitized.sanitizedText },
      maxBytes,
    );
    if (!encoded.ok) {
      void vscode.window.showErrorMessage(encoded.message);
      return;
    }

    const preview: PendingPreview = {
      previewId: crypto.randomUUID(),
      kind: "log",
      epoch: this.session.getEpoch(),
      generation: 1,
      targetConversationId: target.conversationId,
      targetKind: target.kind,
      targetName: target.name,
      targetId: target.targetId,
      finalText: encoded.text,
      byteLength: encoded.byteLength,
      maxBytes,
      badge: "脱敏日志",
      redactionSummary: sanitized.hits.map((h) => ({
        category: h.category,
        count: h.count,
      })),
      consuming: false,
      consumed: false,
      invalidated: false,
    };

    await this.confirmAndSendPreview(preview);
  }

  dispose(): void {
    this.invalidateAllPreviews();
    for (const d of this.disposables) {
      d.dispose();
    }
    this.disposables.length = 0;
  }
}
