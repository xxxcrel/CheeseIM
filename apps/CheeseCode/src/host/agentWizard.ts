import * as vscode from "vscode";
import {
  detectLocalAgents,
  type LocalAgentMode,
  type LocalAgentRunnerKind,
  type LocalAgentRuntime,
  type ManagedLocalAgentConfig,
} from "./agentRuntime";
import type { SessionService } from "./contracts";
import { AgentDaemonClient } from "./agentDaemonClient";
import { updateTrustedBotUserId } from "./trustedBots";

interface EnginePickItem extends vscode.QuickPickItem {
  kindChoice: "existing" | "new" | "acp_install" | "manage_delete";
  existingBotUserId?: string;
  runner?: LocalAgentRunnerKind;
  binaryPath?: string;
  iconPreset?: string;
  defaultName?: string;
  installHint?: string;
}

/**
 * 30 秒无感接入向导：
 * 优先探测本机 ACP 守护进程 `/v1/agents/detect`（缺失 adapter 提供安装命令复制），
 * 并回退探测本机 Claude / Codex / OpenCode / Ollama CLI 或自定义 API Key。
 */
export async function runSetupLocalAgentWizard(
  session: SessionService,
  runtime: LocalAgentRuntime,
  targetGroupId?: string,
  globalState?: vscode.Memento,
  daemonClient?: AgentDaemonClient,
): Promise<boolean> {
  const snap = session.getSnapshot();
  if (!session.isConnected() || !snap.userId || !snap.endpoints) {
    void vscode.window.showWarningMessage("CheeseIM: 请先登录并连接服务端后再接入本机 Agent。");
    return false;
  }
  if (!session.createMyBot) {
    void vscode.window.showWarningMessage("CheeseIM: 当前会话服务未启用自助 Bot 接口。");
    return false;
  }

  const detected = detectLocalAgents();
  const acpEngines = daemonClient
    ? await daemonClient.detectEngines().catch(() => [])
    : [];
  const localConfigs = runtime.getConfigs().filter((c) => c.ownerUserId === snap.userId);
  const picks: EnginePickItem[] = [];

  // 1. 已托管的本机 Agent 可直接一键接入到其他群
  for (const existing of localConfigs) {
    picks.push({
      label: `$(plug) 复用已有 Agent · ${existing.displayName}`,
      description: `${existing.runner} · ${runtime.isRunning(existing.botUserId) ? "运行中" : "已离线"}`,
      detail: `Bot ID: ${existing.botUserId}${targetGroupId ? " · 点击直接拉入当前群" : ""}`,
      kindChoice: "existing",
      existingBotUserId: existing.botUserId,
    });
  }

  // 2. 守护进程探测到的 ACP 标准引擎（优先展示，缺失 adapter 提供安装命令复制）
  for (const eng of acpEngines) {
    if (eng.present) {
      picks.push({
        label: `$(sparkle) ACP · ${eng.label}`,
        description: "已就绪（支持双宿主与真逐字流）",
        detail: eng.binaryPath || eng.binary || eng.id,
        kindChoice: "new",
        runner:
          eng.id.includes("agy")
            ? "cli_agy"
            : eng.id.includes("codex")
              ? "cli_codex"
              : eng.id.includes("claude")
                ? "cli_claude"
                : eng.id.includes("opencode")
                  ? "cli_opencode"
                  : "openai_compat",
        binaryPath: eng.binaryPath,
        iconPreset: "agent",
        defaultName: eng.label,
      });
    } else if (eng.installHint) {
      picks.push({
        label: `$(cloud-download) ACP · ${eng.label}（未安装）`,
        description: "点击复制安装命令",
        detail: eng.installHint,
        kindChoice: "acp_install",
        defaultName: eng.label,
        installHint: eng.installHint,
      });
    }
  }

  // 3. 自动探测到的本机 Coding Agent（离线/兜底）
  for (const item of detected) {
    picks.push({
      label: `${item.present ? "$(sparkle)" : "$(terminal)"} ${item.label}`,
      description: item.present ? "已探测到本机安装" : "未在 PATH 检测到（可手动指定路径）",
      detail: item.binaryPath || `执行器: ${item.runner}`,
      kindChoice: "new",
      runner: item.runner,
      binaryPath: item.binaryPath,
      iconPreset: item.iconPreset,
      defaultName: item.label,
    });
  }

  // 4. 自定义 OpenAI / Gemini / DeepSeek / vLLM 兼容 API
  picks.push({
    label: "$(cloud) 自定义 OpenAI / Gemini / 私有模型 API",
    description: "填 Base URL + API Key + Model（Key 仅存系统钥匙串）",
    detail: "适用于公网 API 或企业内网 vLLM / Ollama / 模型网关",
    kindChoice: "new",
    runner: "openai_compat",
    iconPreset: "agent",
    defaultName: "AI Agent",
  });

  // 5. 管理与删除已创建的个人 Agent / Bot（含已移出群的孤立 Bot）
  if (session.deleteMyBot) {
    picks.push({
      label: "$(trash) 删除已创建的 Agent / Bot",
      description: "永久吊销凭证、强制下线并清理本地配置",
      detail: "释放个人 10 个活跃 Bot 配额并移除钥匙串密钥",
      kindChoice: "manage_delete",
    });
  }

  const chosen = await vscode.window.showQuickPick(picks, {
    title: "CheeseIM: 无感接入本机 Agent（第 1/2 步：选择引擎）",
    placeHolder: "选择已探测到的本机 Agent 或自定义 API 模型",
    ignoreFocusOut: true,
  });
  if (!chosen) return false;

  if (chosen.kindChoice === "manage_delete" && session.deleteMyBot) {
    const endpointKey = `${snap.endpoints.apiBaseUrl}|${snap.endpoints.wsUrl}`;
    const remoteBots = session.listMyBots
      ? await session.listMyBots().catch(() => [])
      : [];
    const merged = new Map<string, { botUserId: string; displayName: string; detail: string }>();
    for (const r of remoteBots) {
      merged.set(r.botUserId, {
        botUserId: r.botUserId,
        displayName: r.displayName || r.botUserId,
        detail: `${r.online ? "在线" : "离线"} · ${r.botUserId}`,
      });
    }
    for (const c of localConfigs) {
      if (!merged.has(c.botUserId)) {
        merged.set(c.botUserId, {
          botUserId: c.botUserId,
          displayName: c.displayName || c.botUserId,
          detail: `本地配置 · ${c.runner} · ${c.botUserId}`,
        });
      }
    }
    const items = Array.from(merged.values());
    if (items.length === 0) {
      void vscode.window.showInformationMessage("CheeseIM: 当前账号下暂无可删除的 Agent / Bot。");
      return false;
    }
    const picked = await vscode.window.showQuickPick(
      items.map((it) => ({
        label: `$(trash) ${it.displayName}`,
        detail: it.detail,
        botUserId: it.botUserId,
        displayName: it.displayName,
      })),
      {
        title: "CheeseIM: 选择要永久删除的 Agent / Bot",
        placeHolder: "删除后凭证立即吊销且不可恢复",
        ignoreFocusOut: true,
      },
    );
    if (!picked) return false;
    const confirm = await vscode.window.showWarningMessage(
      `永久删除「${picked.displayName}」？`,
      {
        modal: true,
        detail: "将吊销服务端 Bot 凭证、断开在线连接，并删除本地配置与钥匙串凭据。",
      },
      "永久删除",
    );
    if (confirm !== "永久删除") return false;
    await session.deleteMyBot(picked.botUserId).catch(() => {});
    if (targetGroupId && session.removeGroupMembers) {
      await session.removeGroupMembers(targetGroupId, [picked.botUserId]).catch(() => {});
    }
    await updateTrustedBotUserId("remove", picked.botUserId, globalState).catch(() => {});
    await runtime.deleteBot(picked.botUserId, endpointKey);
    await daemonClient?.deleteProfile(picked.botUserId).catch(() => {});
    void vscode.window.showInformationMessage(`CheeseIM: 已永久删除「${picked.displayName}」`);
    return true;
  }

  if (chosen.kindChoice === "acp_install" && chosen.installHint) {
    await vscode.env.clipboard.writeText(chosen.installHint);
    void vscode.window.showInformationMessage(
      `CheeseIM: 已复制 ${chosen.defaultName ?? "ACP"} 安装命令，在终端执行后重新检测即可。`,
    );
    return false;
  }

  const endpointKey = `${snap.endpoints.apiBaseUrl}|${snap.endpoints.wsUrl}`;

  if (chosen.kindChoice === "existing" && chosen.existingBotUserId) {
    const cfg = localConfigs.find((c) => c.botUserId === chosen.existingBotUserId);
    if (!cfg) return false;
    if (targetGroupId) {
      await runtime.attachGroup(cfg.botUserId, targetGroupId);
      if (session.inviteGroupMembers) {
        await session.inviteGroupMembers(targetGroupId, [cfg.botUserId]).catch(() => {});
      }
    }
    await updateTrustedBotUserId("add", cfg.botUserId, globalState);
    await runtime.startBot(cfg, snap.endpoints);
    void vscode.window.showInformationMessage(
      `CheeseIM: ${cfg.displayName} 已在线就绪，输入 @${cfg.mentionName} 即可远程操控。`,
    );
    return true;
  }

  const runner = chosen.runner ?? "openai_compat";
  let binaryPath = chosen.binaryPath;
  let apiBaseUrl: string | undefined;
  let model: string | undefined;
  let apiKey: string | undefined;

  if (runner === "openai_compat") {
    const isOllama = chosen.defaultName?.includes("Ollama");
    const baseInput = await vscode.window.showInputBox({
      title: "CheeseIM: 模型 API Base URL",
      value: isOllama ? "http://127.0.0.1:11434/v1" : "https://api.openai.com/v1",
      prompt: "输入 OpenAI 兼容接口地址（不含 /chat/completions）",
      ignoreFocusOut: true,
    });
    if (!baseInput?.trim()) return false;
    apiBaseUrl = baseInput.trim();

    const modelInput = await vscode.window.showInputBox({
      title: "CheeseIM: 模型名称",
      value: isOllama ? "qwen2.5-coder" : "gpt-4o-mini",
      prompt: "输入要调用的模型 ID",
      ignoreFocusOut: true,
    });
    if (!modelInput?.trim()) return false;
    model = modelInput.trim();

    const keyInput = await vscode.window.showInputBox({
      title: "CheeseIM: API Key（仅存本机钥匙串，Ollama 可留空）",
      password: true,
      prompt: "输入模型 API Key；本机 Ollama 无鉴权可直接回车跳过",
      ignoreFocusOut: true,
    });
    if (keyInput === undefined) return false;
    apiKey = keyInput.trim() || undefined;
  } else if (!binaryPath) {
    const pathInput = await vscode.window.showInputBox({
      title: `CheeseIM: 指定 ${chosen.defaultName} 可执行文件路径`,
      prompt: "输入本机 CLI 绝对路径",
      placeHolder: "/usr/local/bin/claude",
      ignoreFocusOut: true,
    });
    if (!pathInput?.trim()) return false;
    binaryPath = pathInput.trim();
  }

  const modePick = await vscode.window.showQuickPick<
    vscode.QuickPickItem & { mode: LocalAgentMode }
  >(
    [
      {
        label: "$(shield) 提案 + 拥有者审批（推荐）",
        description: "你本人直接执行；群友触发时先发审批卡，需你点击「批准执行」",
        mode: "propose_diff",
      },
      {
        label: "$(eye) 仅只读分析",
        description: "群成员均可直接触发只读分析，无写入/命令面",
        mode: "readonly",
      },
    ],
    {
      title: "CheeseIM: 共享与安全档位（第 2/2 步）",
      placeHolder: "选择该 Agent 在群内的执行权限策略",
      ignoreFocusOut: true,
    },
  );
  if (!modePick) return false;

  const displayName =
    (await vscode.window.showInputBox({
      title: "CheeseIM: Agent 群内显示名称",
      value: chosen.defaultName || "My Agent",
      prompt: "群内将通过 @此名称 触发该 Agent",
      ignoreFocusOut: true,
    }))?.trim() || chosen.defaultName || "My Agent";

  const created = await session.createMyBot({
    displayName,
    iconPreset: chosen.iconPreset || "agent",
  });
  if (!created.botUserId || !created.token) {
    throw new Error("服务端未返回 Bot 凭证");
  }

  await runtime.saveBotToken(endpointKey, created.botUserId, created.token);
  if (apiKey) {
    await runtime.saveBotApiKey(created.botUserId, apiKey);
  }

  const cleanGroupId = targetGroupId ? targetGroupId.replace(/^g:/, "").trim() : "";
  const cfg: ManagedLocalAgentConfig = {
    botUserId: created.botUserId,
    ownerUserId: snap.userId,
    displayName: created.displayName || displayName,
    iconPreset: created.iconPreset || chosen.iconPreset || "agent",
    runner,
    binaryPath,
    apiBaseUrl,
    model,
    mode: modePick.mode,
    mentionName: displayName.replace(/\s+/g, ""),
    allowedGroupIds: cleanGroupId ? [cleanGroupId] : [],
    paused: false,
    workdir: vscode.workspace.workspaceFolders?.[0]?.uri.fsPath,
  };
  await runtime.upsertConfig(cfg);
  await updateTrustedBotUserId("add", created.botUserId, globalState);

  if (cleanGroupId && session.inviteGroupMembers) {
    await session.inviteGroupMembers(cleanGroupId, [created.botUserId]);
  }
  await runtime.startBot(cfg, snap.endpoints);

  void vscode.window.showInformationMessage(
    cleanGroupId
      ? `CheeseIM: ${cfg.displayName} 已自动加入当前群并上线！输入 @${cfg.mentionName} 即可操控。`
      : `CheeseIM: ${cfg.displayName} 已创建并上线！可在任意群的「群机器人」中一键接入。`,
  );
  return true;
}
