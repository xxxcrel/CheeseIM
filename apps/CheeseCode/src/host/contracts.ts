import type * as vscode from "vscode";
import type {
  CheeseSyncEngine,
  ConversationRecord,
  GroupRecord,
  MessageRecord,
} from "@cheeseim/sdk";
import type { ConnectionPhase, SharePreviewProjection } from "../shared/events";

export interface EndpointPair {
  apiBaseUrl: string;
  wsUrl: string;
}

export interface AuthAccountSnapshot {
  epoch: number;
  phase: ConnectionPhase;
  userId?: string;
  displayName?: string;
  endpoints?: EndpointPair;
  endpointsConfigured: boolean;
  errorMessage?: string;
  canRetry?: boolean;
}

export interface SessionService {
  getEpoch(): number;
  getSnapshot(): AuthAccountSnapshot;
  isConnected(): boolean;
  getToken(): string | null;
  getEngine(): CheeseSyncEngine | null;
  getConversations(): ConversationRecord[];
  getMessages(conversationId: string): MessageRecord[];
  ensureStarted(): Promise<void>;
  signInInteractive(): Promise<boolean>;
  signOutInteractive(): Promise<void>;
  openConversation(conversationId: string, title?: string): Promise<MessageRecord[]>;
  loadOlderMessages(conversationId: string): Promise<{ added: number; hasMore: boolean; reachedLocalLimit: boolean }>;
  sendText(conversationId: string, text: string): Promise<MessageRecord>;
  retryFailedMessage(conversationId: string, clientMsgId: string): Promise<MessageRecord>;
  listJoinedGroups(): Promise<GroupRecord[]>;
  ensureGroupConversation(groupId: string, groupName: string): ConversationRecord | null;
  setActiveReadConversation(conversationId: string): void;
  markReadUpTo(conversationId: string, renderedMaxSeq: number): Promise<void>;
  onStateChange(listener: () => void): vscode.Disposable;
  onMessagesChange(listener: (conversationId: string) => void): vscode.Disposable;
  onGroupDismissed(listener: (groupId: string, groupName?: string) => void): vscode.Disposable;
  dispose(): Promise<void>;
}

export interface ProjectBinding {
  repoKey: string;
  displayLabel: string;
  isLocalOnly: boolean;
  groupIds: string[];
  defaultGroupId: string | null;
}

export interface ActiveProjectContext {
  repoRootPath: string;
  repoKey: string;
  displayLabel: string;
  isLocalOnly: boolean;
  binding: ProjectBinding | null;
}

export interface ProjectGroupService {
  getActiveContext(): Promise<ActiveProjectContext | null>;
  getBindingForActiveContext(): Promise<ProjectBinding | null>;
  manageProjectGroupsCommand(): Promise<void>;
  verifyGroupMembership(groupId: string): Promise<
    | { ok: true; groupName: string }
    | { ok: false; reason: "not_member" | "unavailable"; message: string }
  >;
  handleGroupDismissed(groupId: string): Promise<void>;
  onDidChangeBindings(listener: () => void): vscode.Disposable;
  dispose(): void;
}

export interface ResolvedRepoFile {
  repoRootPath: string;
  repoKey: string;
  displayLabel: string;
  isLocalOnly: boolean;
  relativePath: string;
  isCleanAtHead: boolean;
  headCommitHash: string | null;
}

export interface CommitSummaryItem {
  hash: string;
  shortHash: string;
  message: string;
  authorDate?: Date;
}

export interface GitReadOnlyAdapter {
  isGitAvailable(): boolean;
  getRepositoryForFile(uri: vscode.Uri): Promise<ResolvedRepoFile | null>;
  locateFromMessage(msg: MessageRecord): Promise<void>;
  listRecentCommits(repoRoot: string, maxCount?: number): Promise<CommitSummaryItem[]>;
  dispose(): void;
}

export interface SharePreviewSink {
  showPreview(preview: SharePreviewProjection | null): void;
  focusChatForConversation(conversationId: string): Promise<void>;
}

export interface ShareService {
  shareSelectionCommand(): Promise<void>;
  shareCommitCommand(): Promise<void>;
  shareLogCommand(): Promise<void>;
  cancelPreview(previewId: string): void;
  editLogPreview(previewId: string, editedText: string): void;
  invalidateAllPreviews(reason?: string): void;
  dispose(): void;
}

export interface ExtensionRuntimeServices {
  session: SessionService;
  projects: ProjectGroupService;
  git: GitReadOnlyAdapter;
  share: ShareService;
  views: SharePreviewSink & { dispose(): void };
  outputChannel: vscode.OutputChannel;
}
