import * as vscode from "vscode";
import { normalizeTrustedBotUserIds } from "../shared/ciFormat";

const TRUSTED_BOT_OVERRIDES_KEY = "cheeseim.trustedBotOverrides.v1";

interface TrustedBotOverrides {
  added: string[];
  removed: string[];
}

function readOverrides(globalState?: vscode.Memento): TrustedBotOverrides {
  if (!globalState) {
    return { added: [], removed: [] };
  }
  const raw = globalState.get<unknown>(TRUSTED_BOT_OVERRIDES_KEY);
  if (!raw || typeof raw !== "object") {
    return { added: [], removed: [] };
  }
  const rec = raw as Partial<TrustedBotOverrides>;
  return {
    added: normalizeTrustedBotUserIds(rec.added),
    removed: normalizeTrustedBotUserIds(rec.removed),
  };
}

/**
 * 读取当前生效的可信 Bot 白名单：合并 User Settings 与 globalState 本地兜底覆写。
 */
export function readEffectiveTrustedBotUserIds(
  globalState?: vscode.Memento,
): string[] {
  const fromSettings = normalizeTrustedBotUserIds(
    vscode.workspace
      .getConfiguration("cheeseim")
      .get<string[]>("trustedBotUserIds"),
  );
  const overrides = readOverrides(globalState);
  const merged = new Set<string>([...fromSettings, ...overrides.added]);
  for (const id of overrides.removed) {
    merged.delete(id);
  }
  return Array.from(merged);
}

/**
 * 增删可信 Bot：优先写入 VS Code User Settings；若配置尚未注册或只读则自动落盘到 globalState，不中断流程。
 */
export async function updateTrustedBotUserId(
  action: "add" | "remove",
  botUserId: string,
  globalState?: vscode.Memento,
): Promise<string[]> {
  const botId = botUserId.trim();
  const current = readEffectiveTrustedBotUserIds(globalState);
  if (!botId) {
    return current;
  }
  const next =
    action === "add"
      ? Array.from(new Set([...current, botId]))
      : current.filter((id) => id !== botId);

  try {
    await vscode.workspace
      .getConfiguration("cheeseim")
      .update("trustedBotUserIds", next, vscode.ConfigurationTarget.Global);
    if (globalState) {
      await globalState.update(TRUSTED_BOT_OVERRIDES_KEY, undefined);
    }
    return next;
  } catch {
    if (globalState) {
      const prev = readOverrides(globalState);
      const added = new Set(prev.added);
      const removed = new Set(prev.removed);
      if (action === "add") {
        added.add(botId);
        removed.delete(botId);
      } else {
        added.delete(botId);
        removed.add(botId);
      }
      await globalState.update(TRUSTED_BOT_OVERRIDES_KEY, {
        added: Array.from(added),
        removed: Array.from(removed),
      });
    }
    return next;
  }
}
