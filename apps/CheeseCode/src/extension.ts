import * as vscode from "vscode";
import { AgentDaemonClient } from "./host/agentDaemonClient";
import { LocalAgentRuntime } from "./host/agentRuntime";
import { runSetupLocalAgentWizard } from "./host/agentWizard";
import type {
  ExtensionRuntimeServices,
  SharePreviewSink,
} from "./host/contracts";
import { GitReadOnlyService } from "./host/git";
import { ProjectGroupStore } from "./host/projects";
import { SessionController } from "./host/session";
import { ShareController } from "./host/share";
import { ViewsController } from "./host/views";

let activeServices: ExtensionRuntimeServices | null = null;

function requireTrustedWorkspace(featureLabel: string): boolean {
  if (vscode.workspace.isTrusted) {
    return true;
  }
  void vscode.window.showWarningMessage(
    `CheeseIM: 当前处于未受信任工作区，已禁用“${featureLabel}”。请先信任工作区后再试。`,
  );
  return false;
}

export function activate(context: vscode.ExtensionContext): ExtensionRuntimeServices {
  const outputChannel = vscode.window.createOutputChannel("CheeseIM");
  const safeLog = (msg: string) => {
    outputChannel.appendLine(`[${new Date().toISOString()}] ${msg}`);
  };

  let viewsRef: ViewsController | null = null;
  const previewSinkProxy: SharePreviewSink = {
    showPreview(preview) {
      viewsRef?.showPreview(preview);
    },
    async focusChatForConversation(conversationId: string) {
      if (viewsRef) {
        await viewsRef.focusChatForConversation(conversationId);
      }
    },
  };

  const git = new GitReadOnlyService();
  const session = new SessionController(context, { logger: safeLog });
  const projects = new ProjectGroupStore(context, session, git);
  const share = new ShareController(session, projects, git, previewSinkProxy);
  const agentRuntime = new LocalAgentRuntime(context, outputChannel);
  const agentDaemon = new AgentDaemonClient({ logger: safeLog });

  let lastAgentOwnerKey = "";
  context.subscriptions.push(
    session.onStateChange(() => {
      const snap = session.getSnapshot();
      if (snap.phase === "connected" && snap.userId && snap.endpoints) {
        const key = `${snap.userId}|${snap.endpoints.apiBaseUrl}|${snap.endpoints.wsUrl}`;
        if (key !== lastAgentOwnerKey) {
          lastAgentOwnerKey = key;
          void agentRuntime.startAllForOwner(snap.userId, snap.endpoints);
        }
      } else if (snap.phase === "signed_out" || snap.phase === "auth_error") {
        lastAgentOwnerKey = "";
        void agentRuntime.stopAll();
      }
    }),
  );

  const runSetupLocalAgent = async (groupId?: unknown) => {
    if (!requireTrustedWorkspace("接入本机 Agent")) return;
    await runSetupLocalAgentWizard(
      session,
      agentRuntime,
      typeof groupId === "string" ? groupId : undefined,
      context.globalState,
      agentDaemon,
    );
  };

  const runManageProjectGroups = async () => {
    if (!requireTrustedWorkspace("关联项目群")) return;
    await projects.manageProjectGroupsCommand();
  };
  const runShareSelection = async () => {
    if (!requireTrustedWorkspace("分享代码选区")) return;
    await share.shareSelectionCommand();
  };
  const runShareCommit = async (preferredConversationId?: unknown) => {
    if (!requireTrustedWorkspace("分享提交摘要")) return;
    await share.shareCommitCommand(
      typeof preferredConversationId === "string"
        ? preferredConversationId
        : undefined,
    );
  };
  const runShareDiff = async (preferredConversationId?: unknown) => {
    if (!requireTrustedWorkspace("分享 Diff 改动块")) return;
    await share.shareDiffHunkCommand(
      typeof preferredConversationId === "string"
        ? preferredConversationId
        : undefined,
    );
  };
  const runShareLog = async (preferredConversationId?: unknown) => {
    if (!requireTrustedWorkspace("分享脱敏日志")) return;
    await share.shareLogCommand(
      typeof preferredConversationId === "string"
        ? preferredConversationId
        : undefined,
    );
  };

  const views = new ViewsController({
    extensionUri: context.extensionUri,
    globalState: context.globalState,
    session,
    projects,
    git,
    share,
    outputChannel,
    onManageProjectGroups: runManageProjectGroups,
    onShareCommit: runShareCommit,
    onShareDiff: runShareDiff,
    onShareLog: runShareLog,
    onSetupLocalAgent: runSetupLocalAgent,
    onRenameBot: async (botUserId, displayName) => {
      await agentRuntime.renameBot(botUserId, displayName);
    },
    onDeleteBot: async (botUserId) => {
      const snap = session.getSnapshot();
      const endpointKey = snap.endpoints
        ? `${snap.endpoints.apiBaseUrl}|${snap.endpoints.wsUrl}`
        : undefined;
      await agentRuntime.deleteBot(botUserId, endpointKey);
      await agentDaemon.deleteProfile(botUserId).catch(() => {});
    },
    agentDaemon,
  });
  viewsRef = views;

  // Register WebviewViewProviders (lazy initialization: no auto-login in activate).
  context.subscriptions.push(
    vscode.window.registerWebviewViewProvider(
      "cheeseim.conversations",
      views.conversationsProvider,
      { webviewOptions: { retainContextWhenHidden: false } },
    ),
    vscode.window.registerWebviewViewProvider(
      "cheeseim.sideChat",
      views.sideChatProvider,
      { webviewOptions: { retainContextWhenHidden: false } },
    ),
  );

  // Register all cheeseim.* commands.
  context.subscriptions.push(
    vscode.commands.registerCommand("cheeseim.openSettings", () => views.openSettingsPanel()),
    vscode.commands.registerCommand("cheeseim.signIn", async () => {
      await session.signInInteractive();
    }),
    vscode.commands.registerCommand("cheeseim.signOut", async () => {
      await session.signOutInteractive();
    }),
    vscode.commands.registerCommand("cheeseim.switchConversation", async () => {
      await views.switchConversationCommand();
    }),
    vscode.commands.registerCommand("cheeseim.openSideChat", async () => {
      await views.openSideChatCommand();
    }),
    vscode.commands.registerCommand("cheeseim.addFriend", async () => {
      await session.addFriendInteractive();
    }),
    vscode.commands.registerCommand("cheeseim.createGroup", async () => {
      await views.createGroupCommand();
    }),
    vscode.commands.registerCommand("cheeseim.manageFriendRequests", async () => {
      await session.manageFriendRequestsInteractive();
    }),
    vscode.commands.registerCommand("cheeseim.startDirectChat", async () => {
      await views.startDirectChatCommand();
    }),
    vscode.commands.registerCommand("cheeseim.manageProjectGroups", runManageProjectGroups),
    vscode.commands.registerCommand("cheeseim.shareSelection", runShareSelection),
    vscode.commands.registerCommand("cheeseim.shareCommit", runShareCommit),
    vscode.commands.registerCommand("cheeseim.shareDiffHunk", runShareDiff),
    vscode.commands.registerCommand("cheeseim.shareLog", runShareLog),
    vscode.commands.registerCommand("cheeseim.setupLocalAgent", runSetupLocalAgent),
  );

  // Refresh status & project context when workspace trust is granted, without breaking open chats.
  context.subscriptions.push(
    vscode.workspace.onDidGrantWorkspaceTrust(() => {
      safeLog("workspace.trustGranted");
      void projects.getActiveContext().catch(() => {});
      void views.showPreview(null);
      share.invalidateAllPreviews("工作区信任状态已变更，请重新发起分享");
    }),
  );

  context.subscriptions.push(
    outputChannel,
    agentRuntime,
    agentDaemon,
    views,
    share,
    projects,
    git,
    new vscode.Disposable(() => {
      void agentRuntime.stopAll();
      void session.dispose();
    }),
  );

  const services: ExtensionRuntimeServices = {
    session,
    projects,
    git,
    share,
    views,
    outputChannel,
  };
  activeServices = services;
  return services;
}

export async function deactivate(): Promise<void> {
  const services = activeServices;
  activeServices = null;
  if (!services) {
    return;
  }
  await services.session.dispose().catch(() => {});
}
