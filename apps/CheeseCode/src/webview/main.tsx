import React, { useCallback, useEffect, useState } from "react";
import { createRoot } from "react-dom/client";
import type {
  ConversationProjection,
  HostErrorAction,
  HostErrorPayload,
  HostToWebviewMessage,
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

function readViewKind(): ViewKind {
  const raw = document.getElementById("root")?.dataset.view;
  if (raw === "conversations" || raw === "chat" || raw === "sideChat") {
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
  const [messagesState, setMessagesState] = useState<MessagesState | null>(null);
  const [draft, setDraft] = useState<DraftState | null>(null);
  const [sharePreview, setSharePreview] = useState<SharePreviewProjection | null>(
    null,
  );
  const [hostError, setHostError] = useState<HostErrorPayload | null>(null);

  useEffect(() => {
    const stopListening = vscodeBridge.startListening();
    const unsubscribe = vscodeBridge.subscribe((msg: HostToWebviewMessage) => {
      switch (msg.type) {
        case "sessionStatus":
          setSession(msg.payload);
          break;
        case "conversations":
          setConversations(msg.payload.items);
          setConversationsLoading(msg.payload.loading);
          setConversationsError(msg.payload.error);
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

  const handleSendText = useCallback((draftVersion: number) => {
    vscodeBridge.sendText(draftVersion);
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
      vscodeBridge.uiAction("refreshConversations");
    } else if (action === "clearFilter") {
      vscodeBridge.uiAction("clearFilters");
    }
    setHostError(null);
  }, []);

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

      {viewKind === "conversations" ? (
        <ConversationListView
          session={session}
          conversations={conversations}
          loading={conversationsLoading}
          error={conversationsError}
          activeConversationId={messagesState?.conversationId}
          onOpen={handleOpen}
          onUiAction={handleUiAction}
        />
      ) : (
        <ChatView
          viewKind={viewKind}
          session={session}
          conversations={conversations}
          conversationsLoading={conversationsLoading}
          conversationsError={conversationsError}
          messagesState={messagesState}
          draft={draft}
          sharePreview={sharePreview}
          onOpenConversation={handleOpen}
          onLoadOlder={handleLoadOlder}
          onDraftChange={handleDraftChange}
          onSendText={handleSendText}
          onRetryMessage={handleRetryMessage}
          onFocusChange={handleFocusChange}
          onAtBottomChange={handleAtBottomChange}
          onCancelPreview={handleCancelPreview}
          onLogPreviewEdit={handleLogPreviewEdit}
          onLocate={handleLocate}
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
