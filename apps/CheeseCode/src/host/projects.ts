import * as fs from "node:fs";
import * as path from "node:path";
import * as vscode from "vscode";
import type { GroupRecord } from "@cheeseim/sdk";
import type {
  ActiveProjectContext,
  GitReadOnlyAdapter,
  ProjectBinding,
  ProjectGroupService,
  SessionService,
} from "./contracts";

export const BINDINGS_STORAGE_KEY = "cheeseim.projectBindings.v1";
export const CONFIRMED_REMOTES_STORAGE_KEY = "cheeseim.confirmedRemotes.v1";

const DEFAULT_PORTS: Readonly<Record<string, string>> = {
  "http:": "80",
  "https:": "443",
  "ssh:": "22",
  "git:": "9418",
};

const SUPPORTED_SCHEMES: ReadonlySet<string> = new Set([
  "http:",
  "https:",
  "ssh:",
  "git:",
]);

/**
 * Normalizes a Git remote URL into a canonical host[:port]/path identifier.
 *
 * - Strips userinfo, query string, fragment, trailing slash, and trailing `.git`.
 * - Lowercases host only; preserves non-default port and path case.
 * - Distinguishes forks and never falls back to a directory basename.
 * - Returns `null` for local paths or unparseable URLs.
 */
export function canonicalizeGitRemoteUrl(rawUrl: string): string | null {
  if (typeof rawUrl !== "string") {
    return null;
  }
  const trimmed = rawUrl.trim();
  if (trimmed.length === 0) {
    return null;
  }

  // Reject local filesystem paths and file:// URLs.
  if (
    trimmed.startsWith("/") ||
    trimmed.startsWith("./") ||
    trimmed.startsWith("../") ||
    trimmed.startsWith("~/") ||
    trimmed.startsWith("\\") ||
    /^[A-Za-z]:[\\/]/.test(trimmed) ||
    /^file:\/\//i.test(trimmed)
  ) {
    return null;
  }

  // SCP-like syntax: [user@]host:path (no scheme separator "://").
  if (!trimmed.includes("://")) {
    const scpMatch = /^(?:[^@\s/:]+@)?(\[[0-9a-fA-F:]+\]|[A-Za-z0-9.-]+):(.+)$/.exec(
      trimmed,
    );
    if (!scpMatch) {
      return null;
    }
    const rawHost = scpMatch[1].toLowerCase();
    const rawPathPart = scpMatch[2];
    const cleanPath = normalizeRemotePath(stripQueryAndFragment(rawPathPart));
    if (!cleanPath) {
      return null;
    }
    return `${rawHost}/${cleanPath}`;
  }

  // Reject dot-segments before URL normalization silently collapses them.
  const preQuery = stripQueryAndFragment(trimmed);
  const schemeEnd = preQuery.indexOf("://");
  if (schemeEnd >= 0) {
    const afterHostStart = preQuery.indexOf("/", schemeEnd + 3);
    if (afterHostStart >= 0) {
      const rawPathBeforeNorm = preQuery.slice(afterHostStart);
      if (rawPathBeforeNorm.split("/").some((seg) => seg === "." || seg === "..")) {
        return null;
      }
    }
  }

  // Standard URL with scheme.
  let parsed: URL;
  try {
    parsed = new URL(trimmed);
  } catch {
    return null;
  }

  const scheme = parsed.protocol.toLowerCase();
  if (!SUPPORTED_SCHEMES.has(scheme)) {
    return null;
  }
  if (!parsed.hostname) {
    return null;
  }

  const host = parsed.hostname.toLowerCase();
  const defaultPort = DEFAULT_PORTS[scheme];
  const port = parsed.port && parsed.port !== defaultPort ? `:${parsed.port}` : "";
  const cleanPath = normalizeRemotePath(parsed.pathname);
  if (!cleanPath) {
    return null;
  }

  return `${host}${port}/${cleanPath}`;
}

function stripQueryAndFragment(input: string): string {
  const qIdx = input.indexOf("?");
  const hIdx = input.indexOf("#");
  let end = input.length;
  if (qIdx >= 0 && qIdx < end) end = qIdx;
  if (hIdx >= 0 && hIdx < end) end = hIdx;
  return input.slice(0, end);
}

function normalizeRemotePath(rawPath: string): string | null {
  if (!rawPath || rawPath.includes("\\")) {
    return null;
  }
  let cleaned = rawPath.replace(/^\/+/, "").replace(/\/+$/, "");
  if (cleaned.endsWith(".git")) {
    cleaned = cleaned.slice(0, -4).replace(/\/+$/, "");
  }
  if (cleaned.length === 0) {
    return null;
  }
  const segments = cleaned.split("/");
  for (const seg of segments) {
    if (seg.length === 0 || seg === "." || seg === "..") {
      return null;
    }
  }
  return cleaned;
}

function normalizeEndpoint(endpoint: string): string {
  return endpoint.trim().replace(/\/+$/, "").toLowerCase();
}

/**
 * Collision-resistant storage key scoped by API/WS endpoint, userId, and repoKey.
 */
export function buildBindingStorageKey(
  apiBaseUrl: string,
  wsUrl: string,
  userId: string,
  repoKey: string,
): string {
  return JSON.stringify([
    normalizeEndpoint(apiBaseUrl),
    normalizeEndpoint(wsUrl),
    userId,
    repoKey,
  ]);
}

/**
 * Removes a groupId from a binding while strictly enforcing the A5 invariant:
 * if the removed group was the default, defaultGroupId becomes `null`
 * (never auto-promotes the next group in list).
 */
export function removeGroupFromBinding(
  binding: ProjectBinding,
  groupId: string,
): ProjectBinding {
  const nextGroupIds = binding.groupIds.filter((id) => id !== groupId);
  const nextDefault =
    binding.defaultGroupId === groupId
      ? null
      : binding.defaultGroupId && nextGroupIds.includes(binding.defaultGroupId)
        ? binding.defaultGroupId
        : null;
  return {
    ...binding,
    groupIds: nextGroupIds,
    defaultGroupId: nextDefault,
  };
}

/**
 * Ensures `defaultGroupId` is either present in `groupIds` or `null`.
 */
export function normalizeBinding(binding: ProjectBinding): ProjectBinding {
  const uniqueIds = Array.from(
    new Set(binding.groupIds.filter((id) => typeof id === "string" && id.length > 0)),
  );
  const defaultGroupId =
    binding.defaultGroupId && uniqueIds.includes(binding.defaultGroupId)
      ? binding.defaultGroupId
      : null;
  return {
    ...binding,
    groupIds: uniqueIds,
    defaultGroupId,
  };
}

function safeRealpath(fsPath: string): string {
  try {
    return fs.realpathSync(fsPath);
  } catch {
    return path.resolve(fsPath);
  }
}

function isInsideDir(targetPath: string, dirPath: string): boolean {
  const rel = path.relative(dirPath, targetPath);
  return rel === "" || (!rel.startsWith("..") && !path.isAbsolute(rel));
}

function getTrustedFileFolders(): readonly vscode.WorkspaceFolder[] {
  if (!vscode.workspace.isTrusted) {
    return [];
  }
  const folders = vscode.workspace.workspaceFolders;
  if (!folders || folders.length === 0) {
    return [];
  }
  return folders.filter((f) => f.uri.scheme === "file");
}

interface RemoteCandidateProvider {
  getRemoteCandidatesForFile?(uri: vscode.Uri): string[];
}

export class ProjectGroupStore implements ProjectGroupService {
  private readonly bindingsEmitter = new vscode.EventEmitter<void>();
  private readonly disposables: vscode.Disposable[] = [];

  constructor(
    private readonly context: vscode.ExtensionContext,
    private readonly session: SessionService,
    private readonly git: GitReadOnlyAdapter,
  ) {
    this.disposables.push(this.bindingsEmitter);
    this.disposables.push(
      this.session.onGroupDismissed((groupId) => {
        void this.handleGroupDismissed(groupId);
      }),
    );
  }

  onDidChangeBindings(listener: () => void): vscode.Disposable {
    return this.bindingsEmitter.event(listener);
  }

  private readBindingsMap(): Record<string, ProjectBinding> {
    const raw = this.context.globalState.get<Record<string, ProjectBinding>>(
      BINDINGS_STORAGE_KEY,
    );
    if (!raw || typeof raw !== "object") {
      return {};
    }
    return { ...raw };
  }

  private async writeBindingsMap(
    map: Record<string, ProjectBinding>,
  ): Promise<void> {
    // Intentionally NEVER registered with setKeysForSync.
    await this.context.globalState.update(BINDINGS_STORAGE_KEY, map);
    this.bindingsEmitter.fire();
  }

  private readConfirmedRemotes(): Record<string, string> {
    const raw = this.context.globalState.get<Record<string, string>>(
      CONFIRMED_REMOTES_STORAGE_KEY,
    );
    if (!raw || typeof raw !== "object") {
      return {};
    }
    return { ...raw };
  }

  private async writeConfirmedRemote(
    canonicalRepoRoot: string,
    remoteKey: string,
  ): Promise<void> {
    const map = this.readConfirmedRemotes();
    map[canonicalRepoRoot] = remoteKey;
    await this.context.globalState.update(CONFIRMED_REMOTES_STORAGE_KEY, map);
    this.bindingsEmitter.fire();
  }

  private lookupBinding(repoKey: string): ProjectBinding | null {
    const snap = this.session.getSnapshot();
    if (!snap.userId || !snap.endpoints) {
      return null;
    }
    const key = buildBindingStorageKey(
      snap.endpoints.apiBaseUrl,
      snap.endpoints.wsUrl,
      snap.userId,
      repoKey,
    );
    const map = this.readBindingsMap();
    const binding = map[key];
    return binding ? normalizeBinding(binding) : null;
  }

  private async resolveContextForUri(
    uri: vscode.Uri,
  ): Promise<ActiveProjectContext | null> {
    const trustedFolders = getTrustedFileFolders();
    if (trustedFolders.length === 0 || uri.scheme !== "file") {
      return null;
    }

    const realTarget = safeRealpath(uri.fsPath);
    const matchingFolder = trustedFolders.find((f) =>
      isInsideDir(realTarget, safeRealpath(f.uri.fsPath)),
    );
    if (!matchingFolder) {
      return null;
    }

    const resolved = this.git.isGitAvailable()
      ? await this.git.getRepositoryForFile(uri)
      : null;

    if (resolved) {
      const canonicalRepoRoot = safeRealpath(resolved.repoRootPath);
      const remoteProvider = this.git as GitReadOnlyAdapter & RemoteCandidateProvider;
      const candidates = remoteProvider.getRemoteCandidatesForFile
        ? remoteProvider.getRemoteCandidatesForFile(uri)
        : [];

      if (candidates.length > 1) {
        const confirmed = this.readConfirmedRemotes()[canonicalRepoRoot];
        if (confirmed && candidates.includes(confirmed)) {
          return {
            repoRootPath: canonicalRepoRoot,
            repoKey: confirmed,
            displayLabel: confirmed,
            isLocalOnly: false,
            binding: this.lookupBinding(confirmed),
          };
        }
        // Multiple distinct remotes and no user confirmation yet:
        // NEVER silently assume the first remote!
        return null;
      }

      const repoKey = resolved.isLocalOnly
        ? `local:${canonicalRepoRoot}`
        : resolved.repoKey;
      return {
        repoRootPath: canonicalRepoRoot,
        repoKey,
        displayLabel: resolved.displayLabel,
        isLocalOnly: resolved.isLocalOnly,
        binding: this.lookupBinding(repoKey),
      };
    }

    // No Git repo (or Git unavailable): local-only directory binding.
    const canonicalFolderRoot = safeRealpath(matchingFolder.uri.fsPath);
    const repoKey = `local:${canonicalFolderRoot}`;
    return {
      repoRootPath: canonicalFolderRoot,
      repoKey,
      displayLabel: matchingFolder.name,
      isLocalOnly: true,
      binding: this.lookupBinding(repoKey),
    };
  }

  async getActiveContext(): Promise<ActiveProjectContext | null> {
    const trustedFolders = getTrustedFileFolders();
    if (trustedFolders.length === 0) {
      return null;
    }

    const activeEditor = vscode.window.activeTextEditor;
    if (activeEditor && activeEditor.document.uri.scheme === "file") {
      const ctx = await this.resolveContextForUri(activeEditor.document.uri);
      if (ctx) {
        return ctx;
      }
    }

    if (trustedFolders.length === 1) {
      return this.resolveContextForUri(trustedFolders[0].uri);
    }

    // Multi-root with no active editor: do not silently guess.
    return null;
  }

  async getBindingForActiveContext(): Promise<ProjectBinding | null> {
    const active = await this.getActiveContext();
    return active?.binding ?? null;
  }

  private isKeyForCurrentAccount(
    storageKey: string,
    apiBaseUrl: string,
    wsUrl: string,
    userId: string,
  ): boolean {
    try {
      const parsed = JSON.parse(storageKey) as unknown;
      if (!Array.isArray(parsed) || parsed.length !== 4) {
        return false;
      }
      return (
        parsed[0] === normalizeEndpoint(apiBaseUrl) &&
        parsed[1] === normalizeEndpoint(wsUrl) &&
        parsed[2] === userId
      );
    } catch {
      return false;
    }
  }

  private async removeGroupFromCurrentAccountBindings(
    groupId: string,
  ): Promise<boolean> {
    const snap = this.session.getSnapshot();
    if (!snap.userId || !snap.endpoints) {
      return false;
    }
    const map = this.readBindingsMap();
    let changed = false;

    for (const [key, binding] of Object.entries(map)) {
      if (
        !this.isKeyForCurrentAccount(
          key,
          snap.endpoints.apiBaseUrl,
          snap.endpoints.wsUrl,
          snap.userId,
        )
      ) {
        continue;
      }
      if (
        binding.groupIds.includes(groupId) ||
        binding.defaultGroupId === groupId
      ) {
        map[key] = removeGroupFromBinding(binding, groupId);
        changed = true;
      }
    }

    if (changed) {
      await this.writeBindingsMap(map);
    }
    return changed;
  }

  async verifyGroupMembership(
    groupId: string,
  ): Promise<
    | { ok: true; groupName: string }
    | { ok: false; reason: "not_member" | "unavailable"; message: string }
  > {
    let groups: GroupRecord[];
    try {
      groups = await this.session.listJoinedGroups();
    } catch {
      // Transient failure / offline / timeout: NEVER unbind!
      return {
        ok: false,
        reason: "unavailable",
        message: "无法核验群成员资格（网络或服务暂不可用），未修改项目群绑定。",
      };
    }

    const found = groups.find((g) => g.groupId === groupId);
    if (found) {
      return { ok: true, groupName: found.groupName };
    }

    // Confirmed absent from complete joined group list -> unbind without fallback.
    await this.removeGroupFromCurrentAccountBindings(groupId);
    return {
      ok: false,
      reason: "not_member",
      message: `当前账号已不在群聊 (${groupId}) 中，已从项目群绑定移除。`,
    };
  }

  async handleGroupDismissed(groupId: string): Promise<void> {
    await this.removeGroupFromCurrentAccountBindings(groupId);
  }

  async toggleGroupBinding(groupId: string): Promise<boolean> {
    if (!vscode.workspace.isTrusted) {
      throw new Error("当前工作区未受信任，已禁用项目群绑定。");
    }
    const snap = this.session.getSnapshot();
    if (!snap.userId || !snap.endpoints) {
      throw new Error("请先登录 CheeseIM。");
    }
    const ctx = await this.getActiveContext();
    if (!ctx) {
      throw new Error("当前未检测到可用的本地项目上下文。");
    }
    const storageKey = buildBindingStorageKey(
      snap.endpoints.apiBaseUrl,
      snap.endpoints.wsUrl,
      snap.userId,
      ctx.repoKey,
    );
    const map = this.readBindingsMap();
    const existing: ProjectBinding = map[storageKey]
      ? normalizeBinding(map[storageKey])
      : {
          repoKey: ctx.repoKey,
          displayLabel: ctx.displayLabel,
          isLocalOnly: ctx.isLocalOnly,
          groupIds: [],
          defaultGroupId: null,
        };
    const isBound = existing.groupIds.includes(groupId);
    const next = isBound
      ? removeGroupFromBinding(existing, groupId)
      : normalizeBinding({
          ...existing,
          groupIds: [...existing.groupIds, groupId],
        });
    map[storageKey] = next;
    await this.writeBindingsMap(map);
    return !isBound;
  }

  async toggleDefaultGroup(groupId: string): Promise<boolean> {
    if (!vscode.workspace.isTrusted) {
      throw new Error("当前工作区未受信任，已禁用项目群绑定。");
    }
    const snap = this.session.getSnapshot();
    if (!snap.userId || !snap.endpoints) {
      throw new Error("请先登录 CheeseIM。");
    }
    const ctx = await this.getActiveContext();
    if (!ctx) {
      throw new Error("当前未检测到可用的本地项目上下文。");
    }
    const storageKey = buildBindingStorageKey(
      snap.endpoints.apiBaseUrl,
      snap.endpoints.wsUrl,
      snap.userId,
      ctx.repoKey,
    );
    const map = this.readBindingsMap();
    const existing: ProjectBinding = map[storageKey]
      ? normalizeBinding(map[storageKey])
      : {
          repoKey: ctx.repoKey,
          displayLabel: ctx.displayLabel,
          isLocalOnly: ctx.isLocalOnly,
          groupIds: [],
          defaultGroupId: null,
        };
    const willBeDefault = existing.defaultGroupId !== groupId;
    const nextGroupIds = willBeDefault
      ? Array.from(new Set([...existing.groupIds, groupId]))
      : existing.groupIds;
    map[storageKey] = normalizeBinding({
      ...existing,
      groupIds: nextGroupIds,
      defaultGroupId: willBeDefault ? groupId : null,
    });
    await this.writeBindingsMap(map);
    return willBeDefault;
  }

  async manageProjectGroupsCommand(): Promise<void> {
    if (!vscode.workspace.isTrusted) {
      void vscode.window.showErrorMessage(
        "当前工作区未受信任，已禁用项目群绑定。",
      );
      return;
    }

    const snap = this.session.getSnapshot();
    if (!snap.userId || !snap.endpoints) {
      void vscode.window.showErrorMessage("请先登录 CheeseIM 后再管理项目群。");
      return;
    }

    const trustedFolders = getTrustedFileFolders();
    if (trustedFolders.length === 0) {
      void vscode.window.showInformationMessage("当前没有可用的本地工作区目录。");
      return;
    }

    let targetUri: vscode.Uri;
    const activeEditor = vscode.window.activeTextEditor;
    if (activeEditor && activeEditor.document.uri.scheme === "file") {
      targetUri = activeEditor.document.uri;
    } else if (trustedFolders.length === 1) {
      targetUri = trustedFolders[0].uri;
    } else {
      const pickedFolder = await vscode.window.showQuickPick(
        trustedFolders.map((folder) => ({
          label: folder.name,
          description: folder.uri.fsPath,
          folder,
        })),
        {
          title: "选择要关联项目群的工作区目录",
          placeHolder: "当前存在多个工作区根目录，请手动选择",
        },
      );
      if (!pickedFolder) {
        return;
      }
      targetUri = pickedFolder.folder.uri;
    }

    // Check for multi-remote ambiguity before building binding.
    const remoteProvider = this.git as GitReadOnlyAdapter & RemoteCandidateProvider;
    const candidates =
      this.git.isGitAvailable() && remoteProvider.getRemoteCandidatesForFile
        ? remoteProvider.getRemoteCandidatesForFile(targetUri)
        : [];
    const resolved = this.git.isGitAvailable()
      ? await this.git.getRepositoryForFile(targetUri)
      : null;

    if (candidates.length > 1 && resolved) {
      const canonicalRepoRoot = safeRealpath(resolved.repoRootPath);
      const confirmed = this.readConfirmedRemotes()[canonicalRepoRoot];
      if (!confirmed || !candidates.includes(confirmed)) {
        const pickedRemote = await vscode.window.showQuickPick(
          candidates.map((remoteKey) => ({
            label: remoteKey,
            description: "确认作为此仓库的唯一标识",
            remoteKey,
          })),
          {
            title: "检测到多个 Git 远端",
            placeHolder: "请选择要用于项目群绑定的远端仓库标识",
          },
        );
        if (!pickedRemote) {
          return;
        }
        await this.writeConfirmedRemote(
          canonicalRepoRoot,
          pickedRemote.remoteKey,
        );
      }
    }

    const ctx = await this.resolveContextForUri(targetUri);
    if (!ctx) {
      return;
    }

    let joinedGroups: GroupRecord[];
    try {
      joinedGroups = await this.session.listJoinedGroups();
    } catch {
      void vscode.window.showErrorMessage("获取已加入群聊列表失败，请稍后重试。");
      return;
    }

    const storageKey = buildBindingStorageKey(
      snap.endpoints.apiBaseUrl,
      snap.endpoints.wsUrl,
      snap.userId,
      ctx.repoKey,
    );
    const map = this.readBindingsMap();
    const existing: ProjectBinding = map[storageKey]
      ? normalizeBinding(map[storageKey])
      : {
          repoKey: ctx.repoKey,
          displayLabel: ctx.displayLabel,
          isLocalOnly: ctx.isLocalOnly,
          groupIds: [],
          defaultGroupId: null,
        };

    const action = await vscode.window.showQuickPick(
      [
        {
          label: "管理绑定群聊",
          description: `当前已绑定 ${existing.groupIds.length} 个群`,
          id: "groups" as const,
        },
        {
          label: "设置或清除默认项目群",
          description: existing.defaultGroupId
            ? `当前默认: ${existing.defaultGroupId}`
            : "当前未设置默认群",
          id: "default" as const,
        },
      ],
      {
        title: `项目群管理：${ctx.displayLabel}`,
      },
    );
    if (!action) {
      return;
    }

    if (action.id === "groups") {
      const items: Array<vscode.QuickPickItem & { groupId: string }> =
        joinedGroups.map((g) => ({
          label: g.groupName,
          description: g.groupId,
          picked: existing.groupIds.includes(g.groupId),
          groupId: g.groupId,
        }));
      const selected = (await vscode.window.showQuickPick(items, {
        title: `选择关联到 ${ctx.displayLabel} 的群聊`,
        canPickMany: true,
        placeHolder: "勾选要绑定的群聊",
      })) as Array<vscode.QuickPickItem & { groupId: string }> | undefined;
      if (!selected) {
        return;
      }
      const nextGroupIds = selected.map((s) => s.groupId);
      const nextDefault =
        existing.defaultGroupId && nextGroupIds.includes(existing.defaultGroupId)
          ? existing.defaultGroupId
          : null;
      map[storageKey] = {
        ...existing,
        groupIds: nextGroupIds,
        defaultGroupId: nextDefault,
      };
      await this.writeBindingsMap(map);
      void vscode.window.showInformationMessage(
        `已更新项目群绑定（共 ${nextGroupIds.length} 个群）。`,
      );
      return;
    }

    const defaultCandidates: Array<{
      label: string;
      description?: string;
      groupId: string | null;
    }> = [
      {
        label: "不设置默认项目群",
        description: "每次分享时手动选择",
        groupId: null,
      },
      ...existing.groupIds.map((gid) => {
        const found = joinedGroups.find((g) => g.groupId === gid);
        return {
          label: found ? found.groupName : gid,
          description: gid,
          groupId: gid,
        };
      }),
    ];

    const pickedDefault = await vscode.window.showQuickPick(defaultCandidates, {
      title: `设置 ${ctx.displayLabel} 的默认项目群`,
    });
    if (!pickedDefault) {
      return;
    }
    map[storageKey] = normalizeBinding({
      ...existing,
      defaultGroupId: pickedDefault.groupId,
    });
    await this.writeBindingsMap(map);
    void vscode.window.showInformationMessage(
      pickedDefault.groupId
        ? `已将默认项目群设为 ${pickedDefault.label}。`
        : "已清除默认项目群。",
    );
  }

  dispose(): void {
    for (const d of this.disposables) {
      d.dispose();
    }
    this.disposables.length = 0;
  }
}
