import { execFile } from "node:child_process";
import * as crypto from "node:crypto";
import * as fs from "node:fs";
import * as path from "node:path";
import { promisify } from "node:util";
import * as vscode from "vscode";
import type { MessageRecord } from "@cheeseim/sdk";
import type { API, Commit, GitExtension, Repository } from "../types/vscode-git";
import {
  isValidFullCommitHex,
  normalizeToLf,
  parseShareMessage,
  type TextRange,
  validateRelativeRepoPath,
} from "../shared/shareFormat";
import { canonicalizeGitRemoteUrl } from "./projects";
import type {
  CommitSummaryItem,
  GitReadOnlyAdapter,
  ResolvedRepoFile,
} from "./contracts";

export const READONLY_SCHEME = "cheeseim-readonly";
const execFileAsync = promisify(execFile);
const MAX_COMMIT_SHOW_BYTES = 4 * 1024 * 1024;
const COMMIT_SHOW_TIMEOUT_MS = 10_000;
const MAX_READONLY_DOC_CACHE = 512;
const MAX_MULTI_DIFF_FILES = 200;

export interface CommitChangedFile {
  status: "A" | "M" | "D" | "R" | "C" | "T";
  oldPath?: string;
  newPath?: string;
}

/**
 * 解析 `git diff-tree --no-commit-id --name-status -r -m --first-parent --root -M` 输出。
 */
export function parseDiffTreeNameStatus(stdout: string): CommitChangedFile[] {
  const results: CommitChangedFile[] = [];
  for (const rawLine of stdout.split(/\r?\n/)) {
    if (!rawLine.trim()) continue;
    const parts = rawLine.split("\t");
    if (parts.length < 2) continue;
    const code = parts[0].trim().charAt(0).toUpperCase();
    if (code === "R" || code === "C") {
      if (parts.length >= 3 && parts[1] && parts[2]) {
        results.push({
          status: code,
          oldPath: parts[1],
          newPath: parts[2],
        });
      }
      continue;
    }
    const filePath = parts[1];
    if (!filePath) continue;
    if (code === "A") {
      results.push({ status: "A", newPath: filePath });
    } else if (code === "D") {
      results.push({ status: "D", oldPath: filePath });
    } else if (code === "M" || code === "T") {
      results.push({ status: code, oldPath: filePath, newPath: filePath });
    } else {
      results.push({ status: "M", oldPath: filePath, newPath: filePath });
    }
  }
  return results;
}

function formatFallbackCommitShow(commit: Commit, note?: string): string {
  const lines: string[] = [`commit ${commit.hash}`];
  if (commit.parents && commit.parents.length > 0) {
    lines.push(`Parents: ${commit.parents.join(" ")}`);
  }
  if (commit.authorName || commit.authorEmail) {
    const author = [
      commit.authorName || "",
      commit.authorEmail ? `<${commit.authorEmail}>` : "",
    ]
      .filter(Boolean)
      .join(" ");
    lines.push(`Author: ${author}`);
  }
  if (commit.authorDate) {
    lines.push(`Date:   ${commit.authorDate.toISOString()}`);
  }
  lines.push("");
  for (const msgLine of commit.message.split(/\r?\n/)) {
    lines.push(`    ${msgLine}`);
  }
  if (note) {
    lines.push("", `# ${note}`);
  }
  lines.push("");
  return lines.join("\n");
}

export type SafeFileResolution =
  | {
      ok: true;
      realFilePath: string;
      workspaceFolderRoot: string;
      repoRoot: string | null;
      relativePath: string;
    }
  | {
      ok: false;
      reason: string;
    };

function isStrictlyInside(target: string, root: string): boolean {
  const rel = path.relative(root, target);
  if (rel === "") return false;
  return !rel.startsWith("..") && !path.isAbsolute(rel);
}

/**
 * Validates that a local file URI is inside a trusted workspace folder AND
 * (when provided) inside the Git repository root AFTER symlink resolution.
 */
export function resolveSafeWorkspaceFile(
  fileUri: vscode.Uri,
  workspaceFolders: readonly vscode.WorkspaceFolder[] | undefined,
  repoRoot: string | null,
  realpathFn: (p: string) => string = fs.realpathSync,
): SafeFileResolution {
  if (fileUri.scheme !== "file") {
    return { ok: false, reason: "仅支持本地 file: 文件" };
  }
  if (!workspaceFolders || workspaceFolders.length === 0) {
    return { ok: false, reason: "当前没有打开的工作区目录" };
  }

  let realFilePath: string;
  try {
    realFilePath = realpathFn(fileUri.fsPath);
  } catch {
    return { ok: false, reason: "无法解析文件路径（文件不存在或无权限）" };
  }

  let matchedFolderRoot: string | null = null;
  for (const folder of workspaceFolders) {
    if (folder.uri.scheme !== "file") continue;
    let realFolder: string;
    try {
      realFolder = realpathFn(folder.uri.fsPath);
    } catch {
      continue;
    }
    if (isStrictlyInside(realFilePath, realFolder)) {
      matchedFolderRoot = realFolder;
      break;
    }
  }

  if (!matchedFolderRoot) {
    return {
      ok: false,
      reason: "文件位于受信任工作区之外（或通过符号链接逃逸）",
    };
  }

  let realRepoRoot: string | null = null;
  if (repoRoot) {
    try {
      realRepoRoot = realpathFn(repoRoot);
    } catch {
      return { ok: false, reason: "无法解析 Git 仓库根目录" };
    }
    if (!isStrictlyInside(realFilePath, realRepoRoot)) {
      return {
        ok: false,
        reason: "文件位于 Git 仓库之外（或通过符号链接逃逸）",
      };
    }
  }

  const baseRoot = realRepoRoot ?? matchedFolderRoot;
  const relOsPath = path.relative(baseRoot, realFilePath);
  const relativePath = relOsPath.split(path.sep).join("/");

  if (!validateRelativeRepoPath(relativePath)) {
    return { ok: false, reason: "仓库相对路径不合法" };
  }

  return {
    ok: true,
    realFilePath,
    workspaceFolderRoot: matchedFolderRoot,
    repoRoot: realRepoRoot,
    relativePath,
  };
}

/**
 * Extracts a 1-based line, 1-based UTF-16 code unit column half-open range
 * `[start, end)` from LF-normalized text. Returns `null` if out of bounds.
 */
export function extractHalfOpenRange(
  textLf: string,
  range: TextRange,
): string | null {
  const lines = textLf.split("\n");
  if (
    range.startLine < 1 ||
    range.endLine < 1 ||
    range.startLine > lines.length ||
    range.endLine > lines.length
  ) {
    return null;
  }

  const startLineText = lines[range.startLine - 1];
  const endLineText = lines[range.endLine - 1];

  if (
    range.startCol < 1 ||
    range.startCol > startLineText.length + 1 ||
    range.endCol < 1 ||
    range.endCol > endLineText.length + 1
  ) {
    return null;
  }

  const startOffset = lineColToOffset(lines, range.startLine, range.startCol);
  const endOffset = lineColToOffset(lines, range.endLine, range.endCol);
  if (endOffset <= startOffset) {
    return null;
  }
  return textLf.slice(startOffset, endOffset);
}

function lineColToOffset(lines: string[], line1: number, col1: number): number {
  let offset = 0;
  for (let i = 0; i < line1 - 1; i += 1) {
    offset += lines[i].length + 1;
  }
  return offset + (col1 - 1);
}

function offsetToLineCol(
  lineStarts: number[],
  offset: number,
): { line1: number; col1: number } {
  let low = 0;
  let high = lineStarts.length - 1;
  while (low <= high) {
    const mid = (low + high) >> 1;
    if (lineStarts[mid] <= offset) {
      low = mid + 1;
    } else {
      high = mid - 1;
    }
  }
  const lineIdx = Math.max(0, low - 1);
  return {
    line1: lineIdx + 1,
    col1: offset - lineStarts[lineIdx] + 1,
  };
}

/**
 * Finds all exact occurrences of `needleLf` inside `contentLf` (both LF-normalized)
 * and returns their 1-based half-open TextRange positions.
 */
export function findAllExactOccurrences(
  contentLf: string,
  needleLf: string,
): TextRange[] {
  if (needleLf.length === 0) {
    return [];
  }
  const lineStarts: number[] = [0];
  for (let i = 0; i < contentLf.length; i += 1) {
    if (contentLf.charCodeAt(i) === 10) {
      lineStarts.push(i + 1);
    }
  }

  const results: TextRange[] = [];
  let fromIndex = 0;
  while (fromIndex <= contentLf.length - needleLf.length) {
    const idx = contentLf.indexOf(needleLf, fromIndex);
    if (idx < 0) break;
    const start = offsetToLineCol(lineStarts, idx);
    const end = offsetToLineCol(lineStarts, idx + needleLf.length);
    results.push({
      startLine: start.line1,
      startCol: start.col1,
      endLine: end.line1,
      endCol: end.col1,
    });
    fromIndex = idx + 1;
  }
  return results;
}

function textRangeToVscodeRange(range: TextRange): vscode.Range {
  return new vscode.Range(
    range.startLine - 1,
    range.startCol - 1,
    range.endLine - 1,
    range.endCol - 1,
  );
}

function isFileInRepoChanges(repo: Repository, targetFsPath: string): boolean {
  let realTarget: string;
  try {
    realTarget = fs.realpathSync(targetFsPath);
  } catch {
    realTarget = path.resolve(targetFsPath);
  }

  const lists = [
    repo.state.indexChanges ?? [],
    repo.state.workingTreeChanges ?? [],
    repo.state.mergeChanges ?? [],
  ];
  for (const list of lists) {
    for (const change of list) {
      const candidates = [change.uri, change.originalUri, change.renameUri];
      for (const uri of candidates) {
        if (!uri || uri.scheme !== "file") continue;
        let realChange: string;
        try {
          realChange = fs.realpathSync(uri.fsPath);
        } catch {
          realChange = path.resolve(uri.fsPath);
        }
        if (realChange === realTarget) {
          return true;
        }
      }
    }
  }
  return false;
}

function getRepoCanonicalRemotes(repo: Repository): string[] {
  const keys = new Set<string>();
  for (const remote of repo.state.remotes ?? []) {
    const raw = remote.fetchUrl || remote.pushUrl;
    if (!raw) continue;
    const key = canonicalizeGitRemoteUrl(raw);
    if (key) keys.add(key);
  }
  return Array.from(keys);
}

function safeRealpath(fsPath: string): string {
  try {
    return fs.realpathSync(fsPath);
  } catch {
    return path.resolve(fsPath);
  }
}

export class GitReadOnlyService implements GitReadOnlyAdapter {
  private readonly readonlyContents = new Map<
    string,
    string | (() => Promise<string>)
  >();
  private readonly disposables: vscode.Disposable[] = [];
  private readonly highlightDecoration: vscode.TextEditorDecorationType;

  constructor() {
    this.highlightDecoration = vscode.window.createTextEditorDecorationType({
      isWholeLine: false,
      backgroundColor: "rgba(255, 213, 79, 0.25)",
      border: "1px solid rgba(255, 193, 7, 0.6)",
    });
    this.disposables.push(this.highlightDecoration);

    const provider: vscode.TextDocumentContentProvider = {
      provideTextDocumentContent: async (
        uri: vscode.Uri,
      ): Promise<string | null> => {
        const params = new URLSearchParams(uri.query);
        const id = params.get("id");
        if (!id) {
          return null;
        }
        const entry = this.readonlyContents.get(id);
        if (entry === undefined) {
          return null;
        }
        if (typeof entry === "string") {
          return entry;
        }
        try {
          const loaded = await entry();
          this.readonlyContents.set(id, loaded);
          return loaded;
        } catch {
          return "";
        }
      },
    };

    this.disposables.push(
      vscode.workspace.registerTextDocumentContentProvider(
        READONLY_SCHEME,
        provider,
      ),
    );
  }

  private getGitApi(): API | null {
    try {
      const ext = vscode.extensions.getExtension<GitExtension>("vscode.git");
      if (!ext || !ext.isActive || !ext.exports?.enabled) {
        return null;
      }
      return ext.exports.getAPI(1);
    } catch {
      return null;
    }
  }

  isGitAvailable(): boolean {
    return this.getGitApi() !== null;
  }

  getRemoteCandidatesForFile(uri: vscode.Uri): string[] {
    if (uri.scheme !== "file") {
      return [];
    }
    const api = this.getGitApi();
    if (!api) {
      return [];
    }
    const repo = api.getRepository(uri);
    if (!repo || repo.rootUri.scheme !== "file") {
      return [];
    }
    return getRepoCanonicalRemotes(repo);
  }

  async getRepositoryForFile(uri: vscode.Uri): Promise<ResolvedRepoFile | null> {
    if (uri.scheme !== "file") {
      return null;
    }
    const api = this.getGitApi();
    if (!api) {
      return null;
    }
    const repo = api.getRepository(uri);
    if (!repo || repo.rootUri.scheme !== "file") {
      return null;
    }

    const repoRootPath = safeRealpath(repo.rootUri.fsPath);
    const remotes = getRepoCanonicalRemotes(repo);
    const isLocalOnly = remotes.length === 0;
    const repoKey = remotes.length === 1 ? remotes[0] : `local:${repoRootPath}`;
    const displayLabel =
      remotes.length === 1 ? remotes[0] : path.basename(repoRootPath);

    // When uri is the repo root itself (e.g. from ProjectGroupStore folder lookup),
    // return repo metadata without requiring a strict file relativePath.
    const safe = resolveSafeWorkspaceFile(
      uri,
      vscode.workspace.workspaceFolders,
      repo.rootUri.fsPath,
    );
    if (!safe.ok) {
      if (safeRealpath(uri.fsPath) === repoRootPath) {
        return {
          repoRootPath,
          repoKey,
          displayLabel,
          isLocalOnly,
          relativePath: "",
          isCleanAtHead: false,
          headCommitHash: null,
        };
      }
      return null;
    }

    const headHash = repo.state.HEAD?.commit;
    let isCleanAtHead = false;
    let headCommitHash: string | null = null;

    if (
      typeof headHash === "string" &&
      isValidFullCommitHex(headHash) &&
      !isFileInRepoChanges(repo, safe.realFilePath)
    ) {
      try {
        const committedRaw = await repo.show(headHash, safe.relativePath);
        const committedLf = normalizeToLf(committedRaw);
        let currentRaw: string;
        try {
          const doc = await vscode.workspace.openTextDocument(
            vscode.Uri.file(safe.realFilePath),
          );
          if (doc.isDirty) {
            currentRaw = "";
          } else {
            currentRaw = doc.getText();
          }
        } catch {
          currentRaw = await fs.promises.readFile(safe.realFilePath, "utf8");
        }
        if (currentRaw && normalizeToLf(currentRaw) === committedLf) {
          isCleanAtHead = true;
          headCommitHash = headHash;
        }
      } catch {
        isCleanAtHead = false;
      }
    }

    return {
      repoRootPath,
      repoKey,
      displayLabel,
      isLocalOnly,
      relativePath: safe.relativePath,
      isCleanAtHead,
      headCommitHash,
    };
  }

  async listRecentCommits(
    repoRoot: string,
    maxCount: number = 20,
  ): Promise<CommitSummaryItem[]> {
    const api = this.getGitApi();
    if (!api) {
      return [];
    }
    const repo = api.getRepository(vscode.Uri.file(repoRoot));
    if (!repo) {
      return [];
    }
    const commits = await repo.log({ maxEntries: maxCount });
    return commits.map((c) => ({
      hash: c.hash,
      shortHash: c.hash.slice(0, 7),
      message: c.message,
      authorDate: c.authorDate,
    }));
  }

  private async pickMatchingRepo(repoKey: string): Promise<Repository | null> {
    const api = this.getGitApi();
    if (!api) {
      void vscode.window.showErrorMessage("Git 扩展不可用，无法定位仓库版本。");
      return null;
    }

    const matches: Repository[] = [];
    for (const repo of api.repositories) {
      if (repo.rootUri.scheme !== "file") continue;
      const remotes = getRepoCanonicalRemotes(repo);
      if (remotes.includes(repoKey)) {
        matches.push(repo);
      }
    }

    if (matches.length === 0) {
      void vscode.window.showWarningMessage(
        `本地未找到匹配的仓库：${repoKey}`,
      );
      return null;
    }

    if (matches.length === 1) {
      return matches[0];
    }

    // Multiple local clones of the same remote: NEVER silently pick first!
    const picked = await vscode.window.showQuickPick(
      matches.map((repo) => ({
        label: path.basename(repo.rootUri.fsPath),
        description: repo.rootUri.fsPath,
        repo,
      })),
      {
        title: "检测到多个匹配的本地仓库副本",
        placeHolder: "请选择要用于定位的本地仓库",
      },
    );
    return picked ? picked.repo : null;
  }

  private storeReadonlyContent(
    contentOrLoader: string | (() => Promise<string>),
  ): string {
    if (this.readonlyContents.size >= MAX_READONLY_DOC_CACHE) {
      const oldestKey = this.readonlyContents.keys().next().value;
      if (oldestKey) {
        this.readonlyContents.delete(oldestKey);
      }
    }
    const token = crypto.randomUUID();
    this.readonlyContents.set(token, contentOrLoader);
    return token;
  }

  private createReadonlyFileUri(
    displayPath: string,
    contentOrLoader: string | (() => Promise<string>),
  ): vscode.Uri {
    const token = this.storeReadonlyContent(contentOrLoader);
    const normalized = displayPath.replace(/^\/+/, "");
    return vscode.Uri.from({
      scheme: READONLY_SCHEME,
      path: `/${normalized}`,
      query: `id=${encodeURIComponent(token)}`,
    });
  }

  private async loadFileAtCommit(
    repo: Repository,
    rev: string,
    relPath: string,
  ): Promise<string> {
    try {
      const content = await repo.show(rev, relPath);
      return normalizeToLf(content);
    } catch {
      const gitPath = this.getGitApi()?.git?.path?.trim() || "git";
      const cwd = repo.rootUri.fsPath;
      if (!fs.existsSync(cwd)) {
        return "";
      }
      try {
        const { stdout } = await execFileAsync(
          gitPath,
          ["-c", "core.quotePath=false", "show", `${rev}:${relPath}`],
          {
            cwd,
            maxBuffer: MAX_COMMIT_SHOW_BYTES,
            timeout: COMMIT_SHOW_TIMEOUT_MS,
            encoding: "utf8",
          },
        );
        return normalizeToLf(stdout);
      } catch {
        return "";
      }
    }
  }

  private async listCommitChangedFiles(
    repo: Repository,
    commit: Commit,
  ): Promise<CommitChangedFile[]> {
    const gitPath = this.getGitApi()?.git?.path?.trim() || "git";
    const cwd = repo.rootUri.fsPath;
    if (!fs.existsSync(cwd)) {
      return [];
    }
    try {
      const { stdout } = await execFileAsync(
        gitPath,
        [
          "-c",
          "core.quotePath=false",
          "diff-tree",
          "--no-commit-id",
          "--name-status",
          "-r",
          "-m",
          "--first-parent",
          "--root",
          "-M",
          commit.hash,
        ],
        {
          cwd,
          maxBuffer: MAX_COMMIT_SHOW_BYTES,
          timeout: COMMIT_SHOW_TIMEOUT_MS,
          encoding: "utf8",
        },
      );
      return parseDiffTreeNameStatus(stdout);
    } catch {
      return [];
    }
  }

  private async openReadOnlyPatchDocument(
    repo: Repository,
    commit: Commit,
  ): Promise<void> {
    const shortRev = commit.hash.slice(0, 7);
    const content = await this.runReadOnlyGitShow(repo, commit);
    const readonlyUri = this.createReadonlyFileUri(
      `commit-${shortRev}.diff`,
      content,
    );
    const readonlyDoc = await vscode.workspace.openTextDocument(readonlyUri);
    await vscode.window.showTextDocument(readonlyDoc, {
      selection: new vscode.Range(0, 0, 0, 0),
      preview: true,
    });
  }

  private buildCommitFileDiffUris(
    repo: Repository,
    commit: Commit,
    file: CommitChangedFile,
  ): {
    displayPath: string;
    resourceUri: vscode.Uri;
    leftUri: vscode.Uri;
    rightUri: vscode.Uri;
  } {
    const displayPath = file.newPath || file.oldPath || "unknown";
    const parentHash =
      Array.isArray(commit.parents) && commit.parents.length > 0
        ? commit.parents[0]
        : undefined;

    const leftPath = file.oldPath || displayPath;
    const rightPath = file.newPath || displayPath;

    const leftUri =
      file.status === "A" || !parentHash || !file.oldPath
        ? this.createReadonlyFileUri(leftPath, "")
        : this.createReadonlyFileUri(leftPath, () =>
            this.loadFileAtCommit(repo, parentHash, file.oldPath!),
          );

    const rightUri =
      file.status === "D" || !file.newPath
        ? this.createReadonlyFileUri(rightPath, "")
        : this.createReadonlyFileUri(rightPath, () =>
            this.loadFileAtCommit(repo, commit.hash, file.newPath!),
          );

    const resourceUri = vscode.Uri.file(
      path.join(repo.rootUri.fsPath, ...displayPath.split("/")),
    );
    return { displayPath, resourceUri, leftUri, rightUri };
  }

  private async openCommitInNativeDiff(
    repo: Repository,
    commit: Commit,
  ): Promise<void> {
    const shortRev = commit.hash.slice(0, 7);
    const subject = (commit.message.split(/\r?\n/)[0] || shortRev).trim();
    const changedFiles = await this.listCommitChangedFiles(repo, commit);

    if (changedFiles.length === 0) {
      await this.openReadOnlyPatchDocument(repo, commit);
      await this.promptCopyCommitId(
        `已在只读视图打开提交 ${shortRev}（${commit.hash}）`,
        commit.hash,
        "info",
      );
      return;
    }

    if (changedFiles.length === 1) {
      const entry = this.buildCommitFileDiffUris(repo, commit, changedFiles[0]);
      const title = `${path.basename(entry.displayPath)} (${shortRev} · ${subject})`;
      await vscode.commands.executeCommand(
        "vscode.diff",
        entry.leftUri,
        entry.rightUri,
        title,
      );
      await this.promptCopyCommitId(
        `已打开提交 ${shortRev} 的 Diff 视图（${entry.displayPath}）`,
        commit.hash,
        "info",
      );
      return;
    }

    const limitedFiles = changedFiles.slice(0, MAX_MULTI_DIFF_FILES);
    const entries = limitedFiles.map((f) => ({
      file: f,
      ...this.buildCommitFileDiffUris(repo, commit, f),
    }));
    const resources: Array<[vscode.Uri, vscode.Uri, vscode.Uri]> = entries.map(
      (e) => [e.resourceUri, e.leftUri, e.rightUri],
    );

    const multiTitle = `Commit ${shortRev}: ${subject}`;
    try {
      await vscode.commands.executeCommand("vscode.changes", multiTitle, resources);
      const countNote =
        changedFiles.length > MAX_MULTI_DIFF_FILES
          ? `共 ${changedFiles.length} 个文件，已展示前 ${MAX_MULTI_DIFF_FILES} 个`
          : `共 ${changedFiles.length} 个文件`;
      await this.promptCopyCommitId(
        `已打开提交 ${shortRev} 的多文件 Diff 视图（${countNote}）`,
        commit.hash,
        "info",
      );
      return;
    } catch {
      // Fallback for older VS Code builds without `vscode.changes`: let user pick a file for `vscode.diff`.
    }

    interface DiffFilePick extends vscode.QuickPickItem {
      entry?: (typeof entries)[number];
      patchFallback?: boolean;
    }
    const items: DiffFilePick[] = [
      ...entries.map((e) => ({
        label: `[${e.file.status}] ${path.basename(e.displayPath)}`,
        description: e.displayPath,
        entry: e,
      })),
      {
        label: "$(diff) 查看完整 git show 补丁文档",
        description: `commit-${shortRev}.diff`,
        patchFallback: true,
      },
    ];
    const picked = await vscode.window.showQuickPick(items, {
      title: `Commit ${shortRev}: 选择要对比的文件（共 ${changedFiles.length} 个）`,
      placeHolder: "选择文件打开 VS Code 左右对比 Diff",
      matchOnDescription: true,
    });
    if (!picked) {
      return;
    }
    if (picked.patchFallback || !picked.entry) {
      await this.openReadOnlyPatchDocument(repo, commit);
      return;
    }
    await vscode.commands.executeCommand(
      "vscode.diff",
      picked.entry.leftUri,
      picked.entry.rightUri,
      `${path.basename(picked.entry.displayPath)} (${shortRev})`,
    );
  }

  private async runReadOnlyGitShow(
    repo: Repository,
    commit: Commit,
  ): Promise<string> {
    const gitPath = this.getGitApi()?.git?.path?.trim() || "git";
    const cwd = repo.rootUri.fsPath;
    if (!fs.existsSync(cwd)) {
      return formatFallbackCommitShow(commit);
    }

    const baseArgs = [
      "-c",
      "core.quotePath=false",
      "show",
      "--no-color",
      "--no-ext-diff",
      "--no-textconv",
    ];

    try {
      const { stdout } = await execFileAsync(
        gitPath,
        [...baseArgs, "--stat", "--patch", commit.hash],
        {
          cwd,
          maxBuffer: MAX_COMMIT_SHOW_BYTES,
          timeout: COMMIT_SHOW_TIMEOUT_MS,
          encoding: "utf8",
        },
      );
      if (stdout && stdout.trim().length > 0) {
        return normalizeToLf(stdout);
      }
    } catch (err) {
      const code = (err as { code?: string })?.code;
      // Large commit patch exceeded buffer or timed out: degrade gracefully to --stat summary.
      if (code === "ERR_CHILD_PROCESS_STDIO_MAXBUFFER" || code === "ETIMEDOUT") {
        try {
          const { stdout: statOut } = await execFileAsync(
            gitPath,
            [...baseArgs, "--stat", commit.hash],
            {
              cwd,
              maxBuffer: MAX_COMMIT_SHOW_BYTES,
              timeout: COMMIT_SHOW_TIMEOUT_MS,
              encoding: "utf8",
            },
          );
          if (statOut && statOut.trim().length > 0) {
            return (
              normalizeToLf(statOut).trimEnd() +
              "\n\n# 该提交 Diff 超过 4 MB 预览上限，仅展示提交信息与文件变更统计；可在终端执行 git show 查看完整补丁。\n"
            );
          }
        } catch {
          // Fall through to metadata fallback.
        }
      }
    }

    return formatFallbackCommitShow(commit);
  }

  private async promptCopyCommitId(
    message: string,
    fullHash: string,
    level: "warning" | "info" = "warning",
  ): Promise<void> {
    const copyAction = "复制完整提交 ID";
    const choice =
      level === "info"
        ? await vscode.window.showInformationMessage(message, copyAction)
        : await vscode.window.showWarningMessage(message, copyAction);
    if (choice === copyAction) {
      await vscode.env.clipboard.writeText(fullHash);
    }
  }

  private async revealAndHighlight(
    doc: vscode.TextDocument,
    range: vscode.Range,
  ): Promise<void> {
    const editor = await vscode.window.showTextDocument(doc, {
      selection: range,
      preview: true,
    });
    editor.revealRange(range, vscode.TextEditorRevealType.InCenter);
    editor.setDecorations(this.highlightDecoration, [range]);
  }

  async locateFromMessage(msg: MessageRecord): Promise<void> {
    if (!vscode.workspace.isTrusted) {
      void vscode.window.showErrorMessage(
        "当前工作区未受信任，已禁用代码定位。",
      );
      return;
    }
    if (msg.revoked) {
      void vscode.window.showWarningMessage("该消息已撤回，无法定位。");
      return;
    }

    const parsed = parseShareMessage(msg.text);
    if (!parsed) {
      void vscode.window.showInformationMessage(
        "该消息不包含可定位的代码或提交信息。",
      );
      return;
    }

    if (parsed.kind === "code" && parsed.variant === "commit") {
      if (!isValidFullCommitHex(parsed.rev)) {
        void vscode.window.showErrorMessage("提交 ID 格式不合法，已拒绝定位。");
        return;
      }
      if (!validateRelativeRepoPath(parsed.path)) {
        void vscode.window.showErrorMessage("文件路径不合法，已拒绝定位。");
        return;
      }

      const repo = await this.pickMatchingRepo(parsed.repo);
      if (!repo) return;

      const shortRev = parsed.rev.slice(0, 7);
      let commitRaw: string;
      try {
        commitRaw = await repo.show(parsed.rev, parsed.path);
      } catch {
        await this.promptCopyCommitId(
          `本地缺少该版本 (${shortRev})`,
          parsed.rev,
        );
        return;
      }

      const commitLf = normalizeToLf(commitRaw);
      const extracted = extractHalfOpenRange(commitLf, parsed.range);
      const expectedBody = normalizeToLf(parsed.body);

      if (extracted === null || extracted !== expectedBody) {
        await this.promptCopyCommitId(
          `版本 (${shortRev}) 内容与分享片段不匹配，已取消定位（不进行模糊回退）。`,
          parsed.rev,
        );
        return;
      }

      const targetRange = textRangeToVscodeRange(parsed.range);

      // Check if local file is identical & clean; if so open real file.
      const localUri = vscode.Uri.file(
        path.join(repo.rootUri.fsPath, ...parsed.path.split("/")),
      );
      const safe = resolveSafeWorkspaceFile(
        localUri,
        vscode.workspace.workspaceFolders,
        repo.rootUri.fsPath,
      );
      if (safe.ok && !isFileInRepoChanges(repo, safe.realFilePath)) {
        try {
          const localDoc = await vscode.workspace.openTextDocument(
            vscode.Uri.file(safe.realFilePath),
          );
          if (
            !localDoc.isDirty &&
            normalizeToLf(localDoc.getText()) === commitLf
          ) {
            await this.revealAndHighlight(localDoc, targetRange);
            return;
          }
        } catch {
          // Fall through to read-only commit view.
        }
      }

      // Open verified read-only commit snapshot without touching working tree/HEAD.
      const token = this.storeReadonlyContent(commitLf);
      const readonlyUri = vscode.Uri.from({
        scheme: READONLY_SCHEME,
        path: `/${parsed.path}`,
        query: `id=${encodeURIComponent(token)}`,
      });
      const readonlyDoc = await vscode.workspace.openTextDocument(readonlyUri);
      await this.revealAndHighlight(readonlyDoc, targetRange);
      void vscode.window.showInformationMessage(
        `已在只读视图打开提交 ${shortRev} 的 ${parsed.path}（未修改本地工作区）`,
      );
      return;
    }

    if (parsed.kind === "code" && parsed.variant === "snapshot") {
      if (!validateRelativeRepoPath(parsed.path)) {
        void vscode.window.showErrorMessage("文件路径不合法，已拒绝定位。");
        return;
      }

      const repo = await this.pickMatchingRepo(parsed.repo);
      if (!repo) return;

      const localUri = vscode.Uri.file(
        path.join(repo.rootUri.fsPath, ...parsed.path.split("/")),
      );
      const safe = resolveSafeWorkspaceFile(
        localUri,
        vscode.workspace.workspaceFolders,
        repo.rootUri.fsPath,
      );
      if (!safe.ok) {
        void vscode.window.showErrorMessage(
          `无法安全打开目标文件：${safe.reason}`,
        );
        return;
      }

      let contentRaw: string;
      let docToOpen: vscode.TextDocument | undefined;
      try {
        const opened = await vscode.workspace.openTextDocument(
          vscode.Uri.file(safe.realFilePath),
        );
        docToOpen = opened;
        contentRaw = opened.getText();
      } catch {
        try {
          contentRaw = await fs.promises.readFile(safe.realFilePath, "utf8");
        } catch {
          void vscode.window.showWarningMessage("本地未找到目标文件。");
          return;
        }
      }

      const contentLf = normalizeToLf(contentRaw);
      const needleLf = normalizeToLf(parsed.body);
      const matches = findAllExactOccurrences(contentLf, needleLf);

      if (matches.length === 0) {
        void vscode.window.showWarningMessage("本地未找到唯一匹配");
        return;
      }
      if (matches.length > 1) {
        void vscode.window.showWarningMessage(
          `发现 ${matches.length} 处相同片段，已取消跳转`,
        );
        return;
      }

      const doc =
        docToOpen ??
        (await vscode.workspace.openTextDocument(
          vscode.Uri.file(safe.realFilePath),
        ));
      await this.revealAndHighlight(doc, textRangeToVscodeRange(matches[0]));
      void vscode.window.showInformationMessage("本地匹配（工作区快照）");
      return;
    }

    if (parsed.kind === "commit") {
      if (!isValidFullCommitHex(parsed.rev)) {
        void vscode.window.showErrorMessage("提交 ID 格式不合法。");
        return;
      }
      const repo = await this.pickMatchingRepo(parsed.repo);
      if (!repo) return;

      const shortRev = parsed.rev.slice(0, 7);
      try {
        const commit = await repo.getCommit(parsed.rev);
        await this.openCommitInNativeDiff(repo, commit);
      } catch {
        await this.promptCopyCommitId(
          `本地缺少该版本 (${shortRev})`,
          parsed.rev,
        );
      }
      return;
    }

    void vscode.window.showInformationMessage(
      "当前版本暂不支持直接定位该消息类型。",
    );
  }

  dispose(): void {
    this.readonlyContents.clear();
    for (const d of this.disposables) {
      d.dispose();
    }
    this.disposables.length = 0;
  }
}
