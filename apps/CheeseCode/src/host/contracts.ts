import type * as vscode from "vscode";
import type {
  CheeseSyncEngine,
  ConversationRecord,
  DiagnosticsSnapshot,
  GroupDetailRecord,
  GroupMemberRecord,
  GroupRecord,
  MessageRecord,
  OnlineDeviceRecord,
  RosterSnapshot,
  UserBotRecord,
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
  sendText(
    conversationId: string,
    text: string,
    replyTo?: { serverMsgId: string; preview: string },
  ): Promise<MessageRecord>;
  revokeMessage?(conversationId: string, serverMsgId: string): Promise<void>;
  getMyProfile?(): Promise<{ userId: string; nickname: string; avatarUrl: string }>;
  updateMyProfile?(patch: {
    nickname?: string;
    avatarUrl?: string;
  }): Promise<{ userId: string; nickname: string; avatarUrl: string }>;
  uploadAvatarFile?(filePath: string): Promise<{ avatarUrl: string; dataUrl?: string }>;
  getAvatarDataUrl?(): string | undefined;
  getCachedAvatarRef?(avatarRef: string): string | undefined;
  resolveAvatarRef?(avatarRef: string): Promise<string | undefined>;
  getUserSettings?(): Promise<{ receiveOpt: number }>;
  updateUserSettings?(receiveOpt: number): Promise<void>;
  listOnlineDevices?(): Promise<OnlineDeviceRecord[]>;
  listMyBots?(): Promise<UserBotRecord[]>;
  createMyBot?(payload: {
    displayName: string;
    iconPreset?: string;
    ttlSeconds?: number;
  }): Promise<UserBotRecord>;
  updateMyBot?(
    botUserId: string,
    patch: { displayName?: string; iconPreset?: string; status?: "active" | "paused" },
  ): Promise<UserBotRecord>;
  rotateMyBotToken?(botUserId: string, ttlSeconds?: number): Promise<UserBotRecord>;
  deleteMyBot?(botUserId: string): Promise<void>;
  kickoffDevice?(deviceId: string): Promise<void>;
  kickoffAllDevices?(): Promise<void>;
  getDiagnostics?(): DiagnosticsSnapshot | null;
  sendAttachmentFile(conversationId: string, filePath: string): Promise<MessageRecord>;
  fetchAttachmentBytes(
    attachmentId: string,
    variant?: "thumbnail" | "original",
    maxBytes?: number,
  ): Promise<{ bytes: Uint8Array; mimeType: string }>;
  retryFailedMessage(conversationId: string, clientMsgId: string): Promise<MessageRecord>;
  listJoinedGroups(): Promise<GroupRecord[]>;
  getRoster(): RosterSnapshot;
  refreshRoster(): Promise<RosterSnapshot>;
  sendFriendRequest(friendUserId: string, requestMessage: string): Promise<void>;
  acceptFriendRequest(friendUserId: string): Promise<void>;
  rejectFriendRequest(friendUserId: string): Promise<void>;
  cancelFriendRequest(friendUserId: string): Promise<void>;
  createGroup(groupName: string, memberUserIds: string[]): Promise<GroupDetailRecord>;
  ensureDirectConversation(targetUserId: string, title?: string): ConversationRecord | null;
  ensureGroupConversation(groupId: string, groupName: string): ConversationRecord | null;
  addFriendInteractive(): Promise<boolean>;
  createGroupInteractive(): Promise<GroupDetailRecord | null>;
  manageFriendRequestsInteractive(): Promise<void>;
  startDirectChatInteractive(): Promise<{ conversationId: string; title: string } | null>;
  setActiveReadConversation(conversationId: string): void;
  markReadUpTo(conversationId: string, renderedMaxSeq: number): Promise<void>;
  updateConversationSettings?(
    conversationId: string,
    patch: { pinned?: boolean; recvMsgOpt?: 0 | 1 | 2 },
  ): Promise<void>;
  deleteConversation?(conversationId: string): Promise<void>;
  getGroupDetail?(groupId: string): Promise<GroupDetailRecord>;
  listGroupMembers?(groupId: string): Promise<GroupMemberRecord[]>;
  updateGroupInfo?(
    groupId: string,
    patch: { groupName?: string; notification?: string; introduction?: string },
  ): Promise<GroupDetailRecord>;
  inviteGroupMembers?(groupId: string, userIds: string[]): Promise<void>;
  removeGroupMembers?(groupId: string, userIds: string[]): Promise<void>;
  updateGroupMemberRole?(
    groupId: string,
    userId: string,
    roleLevel: number,
  ): Promise<void>;
  muteGroupMember?(
    groupId: string,
    userId: string,
    muteSeconds: number,
  ): Promise<void>;
  updateMyGroupNickname?(groupId: string, nickname: string): Promise<void>;
  updateGroupMemberNickname?(
    groupId: string,
    userId: string,
    nickname: string,
  ): Promise<void>;
  leaveGroup?(groupId: string): Promise<void>;
  dismissGroup?(groupId: string): Promise<void>;
  listBlacklist?(): Promise<string[]>;
  blockUser?(targetUserId: string): Promise<void>;
  unblockUser?(targetUserId: string): Promise<void>;
  onStateChange(listener: () => void): vscode.Disposable;
  onRosterChange(listener: () => void): vscode.Disposable;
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
  toggleGroupBinding?(groupId: string): Promise<boolean>;
  toggleDefaultGroup?(groupId: string): Promise<boolean>;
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

export interface DiffHunkItem {
  oldStart: number;
  oldLines: number;
  newStart: number;
  newLines: number;
  header: string;
  body: string;
  summary: string;
}

export interface ExtractedDiffResult {
  ok: true;
  oldPath: string;
  newPath: string;
  baseRev?: string;
  headRev?: string;
  hunks: DiffHunkItem[];
}

export interface ExtractedDiffError {
  ok: false;
  reason: "empty" | "binary" | "error";
  message: string;
}

export interface ChangedFileItem {
  relativePath: string;
  staged: boolean;
  unstaged: boolean;
}

export interface GitReadOnlyAdapter {
  isGitAvailable(): boolean;
  getRepositoryForFile(uri: vscode.Uri): Promise<ResolvedRepoFile | null>;
  locateFromMessage(msg: MessageRecord): Promise<void>;
  listRecentCommits(repoRoot: string, maxCount?: number): Promise<CommitSummaryItem[]>;
  listChangedFiles?(repoRoot: string): Promise<ChangedFileItem[]>;
  extractDiffHunks?(
    repoRoot: string,
    relPath: string,
    source: "working" | "staged" | "commits",
    commitPair?: { baseRev: string; headRev: string },
  ): Promise<ExtractedDiffResult | ExtractedDiffError>;
  dispose(): void;
}

export interface SharePreviewSink {
  showPreview(preview: SharePreviewProjection | null): void;
  focusChatForConversation(conversationId: string): Promise<void>;
}

export interface ShareService {
  shareSelectionCommand(): Promise<void>;
  shareCommitCommand(preferredConversationId?: string): Promise<void>;
  shareDiffHunkCommand?(preferredConversationId?: string): Promise<void>;
  shareLogCommand(preferredConversationId?: string): Promise<void>;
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
