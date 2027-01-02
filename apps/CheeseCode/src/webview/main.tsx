import React, { useCallback, useEffect, useState } from "react";
import { createRoot } from "react-dom/client";
import type {
  AgentPermissionMode,
  AgentThreadMetaPayload,
  AttachmentMediaPayload,
  AttachmentMediaVariant,
  ConversationActionKind,
  ConversationDetailPayload,
  ConversationProjection,
  FriendRequestActionKind,
  GroupMemberActionKind,
  HostErrorAction,
  HostErrorPayload,
  HostToWebviewMessage,
  LiveAgentTurnPayload,
  ReplyToPayload,
  RosterPayload,
  SettingsStatePayload,
  SessionStatusPayload,
  SharePreviewProjection,
  UiActionKind,
  ViewKind,
} from "../shared/events";
import {
  ChatView,
  type DraftState,
  type MessagesState,
} from "./components/ChatView";
import { ConversationListView } from "./components/ConversationListView";
import { SettingsPanel } from "./components/SettingsPanel";
import { vscodeBridge } from "./vscodeApi";
import "./styles.css";

const INITIAL_SESSION: SessionStatusPayload = {
  phase: "signed_out",
  endpointsConfigured: false,
  workspaceTrusted: false,
  gitAvailable: false,
  boundGroupIds: [],
  unreadTotal: 0,
};

const INITIAL_ROSTER: RosterPayload = {
  friends: [],
  incomingRequests: [],
  outgoingRequests: [],
  groups: [],
  loading: false,
};

function readViewKind(): ViewKind {
  const raw = document.getElementById("root")?.dataset.view;
  if (raw === "conversations" || raw === "chat" || raw === "sideChat" || raw === "settings") {
    return raw;
  }
  return "conversations";
}

const ERROR_ACTION_LABELS: Record<HostErrorAction, string> = {
  retry: "重试",
  signIn: "登录",
  openSettings: "设置",
  clearFilter: "清除筛选",
  dismiss: "关闭",
};

const App: React.FC<{ viewKind: ViewKind }> = ({ viewKind }) => {
  const [session, setSession] = useState<SessionStatusPayload>(INITIAL_SESSION);
  const [conversations, setConversations] = useState<ConversationProjection[]>([]);
  const [conversationsLoading, setConversationsLoading] = useState<boolean>(false);
  const [conversationsError, setConversationsError] = useState<string | undefined>(
    undefined,
  );
  const [activeConversationId, setActiveConversationId] = useState<
    string | undefined
  >(undefined);
  const [roster, setRoster] = useState<RosterPayload>(INITIAL_ROSTER);
  const [messagesState, setMessagesState] = useState<MessagesState | null>(null);
  const [draft, setDraft] = useState<DraftState | null>(null);
  const [conversationDetail, setConversationDetail] =
    useState<ConversationDetailPayload | null>(null);
  const [sharePreview, setSharePreview] = useState<SharePreviewProjection | null>(
    null,
  );
  const [attachmentMediaByLocalId, setAttachmentMediaByLocalId] = useState<
    Record<string, AttachmentMediaPayload>
  >({});
  const [settings, setSettings] = useState<SettingsStatePayload | null>(null);
  const [hostError, setHostError] = useState<HostErrorPayload | null>(null);
  const [agentThreads, setAgentThreads] = useState<AgentThreadMetaPayload[]>([]);
  const [liveAgentTurns, setLiveAgentTurns] = useState<LiveAgentTurnPayload[]>([]);
  const [agentDaemonConnected, setAgentDaemonConnected] = useState<boolean>(false);

  useEffect(() => {
    const stopListening = vscodeBridge.startListening();
    let sessionEpoch = -1;
    const unsubscribe = vscodeBridge.subscribe((msg: HostToWebviewMessage) => {
      switch (msg.type) {
        case "sessionStatus": {
          const sameEpoch = msg.epoch === sessionEpoch;
          if (!sameEpoch && sessionEpoch !== -1) {
            setMessagesState(null);
            setDraft(null);
            setConversationDetail(null);
            setSharePreview(null);
            setAttachmentMediaByLocalId({});
            setSettings(null);
            setHostError(null);
            setConversations([]);
            setActiveConversationId(undefined);
            setConversationsError(undefined);
            setRoster(INITIAL_ROSTER);
            setAgentThreads([]);
            setLiveAgentTurns([]);
            setAgentDaemonConnected(false);
          }
          sessionEpoch = msg.epoch;
          setSession(previous => ({
            ...msg.payload,
            avatarDataUrl: sameEpoch && previous.userId === msg.payload.userId && msg.payload.avatarDataUrl === undefined
              ? previous.avatarDataUrl : msg.payload.avatarDataUrl,
          }));
          break;
        }
        case "settingsState":
          setSettings(msg.payload);
          break;
        case "conversations":
          setConversations(msg.payload.items);
          setConversationsLoading(msg.payload.loading);
          setConversationsError(msg.payload.error);
          setActiveConversationId(msg.payload.activeConversationId);
          break;
        case "roster":
          setRoster(msg.payload);
          break;
        case "messages":
          setMessagesState({
            ...msg.payload,
            revision: msg.revision,
          });
          break;
        case "draftChanged":
          setDraft(msg.payload);
          break;
        case "sharePreview":
          setSharePreview(msg.payload.preview);
          break;
        case "attachmentMedia":
          setAttachmentMediaByLocalId((prev) => ({
            ...prev,
            [msg.payload.localId]: msg.payload,
          }));
          break;
        case "conversationDetail":
          setConversationDetail(msg.payload);
          break;
        case "agentWorkbench":
          setAgentThreads(msg.payload.threads);
          setLiveAgentTurns(msg.payload.liveTurns);
          setAgentDaemonConnected(msg.payload.daemonConnected);
          break;
        case "error":
          setHostError(msg.payload);
          break;
      }
    });

    vscodeBridge.ready(viewKind);

    return () => {
      unsubscribe();
      stopListening();
    };
  }, [viewKind]);

  const handleOpen = useCallback((conversationId: string) => {
    vscodeBridge.open(conversationId);
  }, []);

  const handleOpenDirect = useCallback((targetUserId: string, title?: string) => {
    vscodeBridge.openDirect(targetUserId, title);
  }, []);

  const handleOpenGroup = useCallback((groupId: string, groupName?: string) => {
    vscodeBridge.openGroup(groupId, groupName);
  }, []);

  const handleFriendRequestAction = useCallback(
    (action: FriendRequestActionKind, friendUserId: string) => {
      vscodeBridge.friendRequestAction(action, friendUserId);
    },
    [],
  );

  const handleUiAction = useCallback((action: UiActionKind) => {
    vscodeBridge.uiAction(action);
  }, []);

  const handleLoadOlder = useCallback((earliestSeq: number) => {
    vscodeBridge.older(earliestSeq);
  }, []);

  const handleDraftChange = useCallback((draftVersion: number, text: string) => {
    setDraft((prev) => (prev ? { ...prev, text } : prev));
    vscodeBridge.draft(draftVersion, text);
  }, []);

  const handleSendText = useCallback((draftVersion: number, replyTo?: ReplyToPayload) => {
    vscodeBridge.sendText(draftVersion, replyTo);
  }, []);

  const handleRetryMessage = useCallback((clientMsgId: string) => {
    vscodeBridge.retry(clientMsgId);
  }, []);

  const handleFocusChange = useCallback((focused: boolean) => {
    vscodeBridge.focus(focused);
  }, []);

  const handleAtBottomChange = useCallback(
    (atBottom: boolean, renderedMaxSeq: number, revision: number) => {
      vscodeBridge.atBottom(atBottom, renderedMaxSeq, revision);
    },
    [],
  );

  const handleCancelPreview = useCallback((previewId: string) => {
    vscodeBridge.cancelPreview(previewId);
  }, []);

  const handleLogPreviewEdit = useCallback(
    (previewId: string, editedText: string) => {
      vscodeBridge.logPreviewEdit(previewId, editedText);
    },
    [],
  );

  const handleLocate = useCallback(
    (ref: { serverMsgId?: string; localId: string }) => {
      vscodeBridge.locate(ref);
    },
    [],
  );

  const handleOpenExternalLink = useCallback((url: string) => {
    vscodeBridge.openExternalLink(url);
  }, []);

  const handleOpenFileLink = useCallback(
    (target: { path: string; line?: number; endLine?: number }) => {
      vscodeBridge.openFileLink({
        path: target.path,
        line: target.line,
        endLine: target.endLine,
      });
    },
    [],
  );

  const handleReviewAgentChanges = useCallback((paths: string[]) => {
    vscodeBridge.reviewAgentChanges(paths);
  }, []);

  const handleManageTrustedBot = useCallback(
    (action: "add" | "remove", botUserId: string) => {
      vscodeBridge.manageTrustedBot(action, botUserId);
    },
    [],
  );

  const handleExecuteAgentCommand = useCallback(
    (command: string, replyToMsgId?: string) => {
      vscodeBridge.executeAgentCommand(command, replyToMsgId);
    },
    [],
  );

  const handleUpdateAgentThread = useCallback(
    (patch: {
      conversationId: string;
      activeAgentId?: string;
      permissionMode?: AgentPermissionMode;
      useWorktree?: boolean;
    }) => {
      vscodeBridge.updateAgentThread(patch);
    },
    [],
  );

  const handleResetAgentThread = useCallback((conversationId: string) => {
    vscodeBridge.resetAgentThread(conversationId);
  }, []);

  const handleResolveAgentPermission = useCallback(
    (nonce: string, decision: "once" | "session" | "deny") => {
      vscodeBridge.resolveAgentPermission(nonce, decision);
    },
    [],
  );

  const handleThreadWorktreeAction = useCallback(
    (params: {
      conversationId: string;
      action: "commit" | "merge" | "cleanup" | "diff";
      message?: string;
      force?: boolean;
    }) => {
      vscodeBridge.threadWorktreeAction(params);
    },
    [],
  );

  const handleLoadAttachmentMedia = useCallback(
    (ref: {
      localId: string;
      serverMsgId?: string;
      variant?: AttachmentMediaVariant;
    }) => {
      vscodeBridge.loadAttachmentMedia(ref);
    },
    [],
  );

  const handleDownloadAttachment = useCallback(
    (ref: { localId: string; serverMsgId?: string }) => {
      vscodeBridge.downloadAttachment(ref);
    },
    [],
  );

  const handleLoadConversationDetail = useCallback(() => {
    vscodeBridge.loadConversationDetail();
  }, []);

  const handleUpdateConversationPref = useCallback(
    (patch: { pinned?: boolean; recvMsgOpt?: 0 | 1 | 2 }) => {
      vscodeBridge.updateConversationPref(patch);
    },
    [],
  );

  const handleConversationAction = useCallback(
    (action: ConversationActionKind) => {
      vscodeBridge.conversationAction(action);
    },
    [],
  );

  const handleGroupMemberAction = useCallback(
    (action: GroupMemberActionKind, userId: string) => {
      vscodeBridge.groupMemberAction(action, userId);
    },
    [],
  );

  const handleErrorAction = useCallback((action: HostErrorAction) => {
    if (action === "dismiss") {
      setHostError(null);
      return;
    }
    if (action === "signIn") {
      vscodeBridge.uiAction("signIn");
    } else if (action === "openSettings") {
      vscodeBridge.uiAction("openSettings");
    } else if (action === "retry") {
      if (viewKind === "settings") vscodeBridge.loadSettingsState();
      else vscodeBridge.uiAction("refreshConversations");
    } else if (action === "clearFilter") {
      vscodeBridge.uiAction("clearFilters");
    }
    setHostError(null);
  }, [viewKind]);

  return (
    <div className="app-root" data-view-kind={viewKind}>
      {hostError && (
        <div className="host-error-banner" role="alert">
          <span className="host-error-text">{hostError.message}</span>
          <div className="host-error-actions">
            {hostError.actions.map((action) => (
              <button
                key={action}
                type="button"
                className="btn-secondary btn-xs"
                onClick={() => handleErrorAction(action)}
              >
                {ERROR_ACTION_LABELS[action]}
              </button>
            ))}
          </div>
        </div>
      )}

      {viewKind === "settings" ? (
        <SettingsPanel key={settings?.userId || ""} settings={settings} />
      ) : viewKind === "conversations" ? (
        <ConversationListView
          session={session}
          conversations={conversations}
          roster={roster}
          loading={conversationsLoading}
          error={conversationsError}
          activeConversationId={activeConversationId}
          onOpen={handleOpen}
          onOpenDirect={handleOpenDirect}
          onOpenGroup={handleOpenGroup}
          onFriendRequestAction={handleFriendRequestAction}
          onUiAction={handleUiAction}
        />
      ) : (
        <ChatView
          viewKind={viewKind}
          session={session}
          conversations={conversations}
          roster={roster}
          conversationsLoading={conversationsLoading}
          conversationsError={conversationsError}
          messagesState={messagesState}
          draft={draft}
          conversationDetail={conversationDetail}
          sharePreview={sharePreview}
          attachmentMediaByLocalId={attachmentMediaByLocalId}
          onOpenConversation={handleOpen}
          onOpenDirect={handleOpenDirect}
          onOpenGroup={handleOpenGroup}
          onFriendRequestAction={handleFriendRequestAction}
          onLoadOlder={handleLoadOlder}
          onDraftChange={handleDraftChange}
          onSendText={handleSendText}
          onCopyText={(text) => vscodeBridge.copyText(text)}
          onRevokeMessage={(conversationId, serverMsgId) => vscodeBridge.revokeMessage(conversationId, serverMsgId)}
          onRetryMessage={handleRetryMessage}
          onFocusChange={handleFocusChange}
          onAtBottomChange={handleAtBottomChange}
          onCancelPreview={handleCancelPreview}
          onLogPreviewEdit={handleLogPreviewEdit}
          onLocate={handleLocate}
          onOpenExternalLink={handleOpenExternalLink}
          onOpenFileLink={handleOpenFileLink}
          onReviewAgentChanges={handleReviewAgentChanges}
          onManageTrustedBot={handleManageTrustedBot}
          onExecuteAgentCommand={handleExecuteAgentCommand}
          agentThreads={agentThreads}
          liveAgentTurns={liveAgentTurns}
          agentDaemonConnected={agentDaemonConnected}
          onUpdateAgentThread={handleUpdateAgentThread}
          onResetAgentThread={handleResetAgentThread}
          onResolveAgentPermission={handleResolveAgentPermission}
          onThreadWorktreeAction={handleThreadWorktreeAction}
          onLoadAttachmentMedia={handleLoadAttachmentMedia}
          onDownloadAttachment={handleDownloadAttachment}
          onLoadConversationDetail={handleLoadConversationDetail}
          onUpdateConversationPref={handleUpdateConversationPref}
          onConversationAction={handleConversationAction}
          onGroupMemberAction={handleGroupMemberAction}
          onUiAction={handleUiAction}
        />
      )}
    </div>
  );
};

const rootEl = document.getElementById("root");
if (rootEl) {
  const viewKind = readViewKind();
  createRoot(rootEl).render(
    <React.StrictMode>
      <App viewKind={viewKind} />
    </React.StrictMode>,
  );
}
