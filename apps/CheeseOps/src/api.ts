export interface OpsListeningPort {
  module: string;
  port: number;
  protocol: string;
  purpose: string;
}

export interface OpsNodeInfo {
  nodeId: string;
  module: string;
  applicationName: string;
  clusterId: string;
  version: string;
  gitSha: string;
  startedAtMs: number;
  lifecycleState: string;
  readinessUp: boolean;
  runtimeConfigVersion: number;
  filterRuleVersion: number;
  activeConnections: number;
  onlineUsers: number;
  activeLogOverrides?: Record<string, string>;
  listeningPorts?: OpsListeningPort[];
}

export interface OpsNodeView {
  nodeId: string;
  module: string;
  applicationName?: string;
  clusterId?: string;
  managementHost: string;
  managementPort: number;
  discoverySource: string;
  reachable: boolean;
  probeError?: string;
  info?: OpsNodeInfo;
}

export interface OpsOverviewResponse {
  totalNodes: number;
  reachableNodes: number;
  totalConnections: number;
  totalOnlineUsers: number;
  moduleCounts: Record<string, number>;
  dltAvailable: boolean;
  externalLinks: Record<string, string>;
  nodes: OpsNodeView[];
}

export interface OpsConnectionDistribution {
  totalConnections: number;
  totalOnlineUsers: number;
  byPlatform: Record<string, number>;
  byTransport: Record<string, number>;
  nodes: Array<{
    nodeId: string;
    totalConnections: number;
    onlineUsers: number;
    byPlatform: Record<string, number>;
    byTransport: Record<string, number>;
  }>;
}

export interface OpsQueueListener {
  nodeId: string;
  module: string;
  listenerId: string;
  topic: string;
  backend: string;
  supportsPause: boolean;
  paused: boolean;
  inFlight: number;
}

export interface OpsLifecycleResponse {
  nodeId: string;
  previousState: string;
  currentState: string;
  accepted: boolean;
  message: string;
}

export interface OpsRuntimeConfigItem {
  key: string;
  module: string;
  group: string;
  groupDesc: string;
  description: string;
  valueType: "BOOLEAN" | "INTEGER" | "LONG" | "STRING";
  currentValue: unknown;
  defaultValue: unknown;
  confirmRequired: boolean;
  minValue?: number | null;
  maxValue?: number | null;
  allowedValues?: string[];
}

export interface OpsRuntimeConfigVersion {
  moduleKey: string;
  version: number;
  snapshotJson: string;
  publishStatus: number;
  operatorName: string;
  reason: string;
  createdAt: number;
  publishedAt?: number | null;
}

export interface OpsFilterRule {
  ruleId?: number;
  ruleName: string;
  ruleType: number;
  pattern: string;
  action: number;
  enabled: boolean;
  updatedBy?: string;
  updatedAt?: number;
}

export interface OpsDiagnosticsResponse {
  kind: string;
  targetId: string;
  nodes: Array<Record<string, unknown>>;
}

export interface OpsDltRecord {
  partition: number;
  offset: number;
  timestamp: number;
  keyFingerprint?: string;
  payloadSizeBytes?: number;
  payloadChecksum?: string;
  errorSummary?: string;
}

export interface OpsQueueLagResponse {
  kafkaAvailable: boolean;
  groups: Array<{
    groupId: string;
    topic: string;
    totalLag?: number;
    error?: string;
    partitions?: Array<{
      partition: number;
      committedOffset: number;
      endOffset: number;
      lag: number;
    }>;
  }>;
}

export interface OpsMarkedFilterHit {
  streamId: string;
  serverMsgId?: string;
  conversationId?: string;
  senderId?: string;
  ruleId?: string;
  occurredAtMs?: string;
}

export interface OpsDltPage {
  records?: OpsDltRecord[];
  items?: OpsDltRecord[];
  nextOffset?: number;
}

export interface OpsAuditLog {
  auditId: string;
  operatorName: string;
  capability: string;
  targetType: string;
  targetId: string;
  paramsJson: string;
  reason?: string;
  status: number;
  errorMessage?: string;
  createdAt: number;
  completedAt?: number;
}

async function requestJson<T>(path: string, init?: RequestInit): Promise<T> {
  const resp = await fetch(`/ops-api/v1${path}`, {
    ...init,
    headers: {
      "Content-Type": "application/json",
      "X-Ops-Operator": "dev",
      ...(init?.headers ?? {}),
    },
  });
  if (!resp.ok) {
    const detail = await resp.text().catch(() => "");
    throw new Error(detail || `HTTP ${resp.status}`);
  }
  return (await resp.json()) as T;
}

export const opsApi = {
  getOverview: () => requestJson<OpsOverviewResponse>("/overview"),
  getConnectionDistribution: () => requestJson<OpsConnectionDistribution>("/connections/distribution"),
  listAuditLogs: (limit = 50) => requestJson<OpsAuditLog[]>(`/audit?limit=${limit}`),
  updateLogLevel: (
    nodeId: string,
    payload: { loggerName: string; level: string; ttlSeconds: number; reason?: string },
  ) =>
    requestJson(`/nodes/${encodeURIComponent(nodeId)}/log-level`, {
      method: "PUT",
      body: JSON.stringify(payload),
    }),
  updateLifecycle: (
    nodeId: string,
    payload: { action: "DRAIN" | "STOP"; deadlineMs?: number; reason?: string },
  ) =>
    requestJson<OpsLifecycleResponse>(`/nodes/${encodeURIComponent(nodeId)}/lifecycle`, {
      method: "PUT",
      body: JSON.stringify(payload),
    }),
  listQueueListeners: () => requestJson<OpsQueueListener[]>("/queues/listeners"),
  getQueueLag: () => requestJson<OpsQueueLagResponse>("/queues/lag"),
  listMarkedFilterHits: (limit = 30) =>
    requestJson<OpsMarkedFilterHit[]>(`/filter/marked?limit=${limit}`),
  updateQueueListenerState: (
    nodeId: string,
    listenerId: string,
    payload: { paused: boolean; reason?: string },
  ) =>
    requestJson<OpsQueueListener>(
      `/queues/listeners/${encodeURIComponent(nodeId)}/${encodeURIComponent(listenerId)}/state`,
      {
        method: "PUT",
        body: JSON.stringify(payload),
      },
    ),
  getRuntimeConfigSchema: () => requestJson<OpsRuntimeConfigItem[]>("/runtime-config/schema"),
  listRuntimeConfigVersions: (limit = 20) =>
    requestJson<OpsRuntimeConfigVersion[]>(`/runtime-config/versions?limit=${limit}`),
  publishRuntimeConfig: (
    moduleKey: string,
    payload: { values: Record<string, unknown>; reason?: string },
  ) =>
    requestJson<OpsRuntimeConfigVersion>(`/runtime-config/${encodeURIComponent(moduleKey)}`, {
      method: "PUT",
      body: JSON.stringify(payload),
    }),
  rollbackRuntimeConfig: (moduleKey: string, version: number, reason?: string) =>
    requestJson<OpsRuntimeConfigVersion>(
      `/runtime-config/${encodeURIComponent(moduleKey)}/rollback/${version}${
        reason ? `?reason=${encodeURIComponent(reason)}` : ""
      }`,
      { method: "POST" },
    ),
  listFilterRules: () => requestJson<OpsFilterRule[]>("/filter/rules"),
  createFilterRule: (rule: OpsFilterRule, reason?: string) =>
    requestJson<OpsFilterRule>(
      `/filter/rules${reason ? `?reason=${encodeURIComponent(reason)}` : ""}`,
      {
        method: "POST",
        body: JSON.stringify(rule),
      },
    ),
  updateFilterRule: (ruleId: number, rule: OpsFilterRule, reason?: string) =>
    requestJson<OpsFilterRule>(
      `/filter/rules/${ruleId}${reason ? `?reason=${encodeURIComponent(reason)}` : ""}`,
      {
        method: "PUT",
        body: JSON.stringify(rule),
      },
    ),
  deleteFilterRule: (ruleId: number, reason?: string) =>
    requestJson(
      `/filter/rules/${ruleId}${reason ? `?reason=${encodeURIComponent(reason)}` : ""}`,
      { method: "DELETE" },
    ),
  publishFilterRules: (reason?: string) =>
    requestJson<{ version: number; ruleCount: number; regexCount: number; appliedNodes: number }>(
      `/filter/publish${reason ? `?reason=${encodeURIComponent(reason)}` : ""}`,
      { method: "POST" },
    ),
  diagnoseEntity: (kind: "user" | "conversation" | "message", targetId: string) =>
    requestJson<OpsDiagnosticsResponse>(
      `/diagnostics/${kind}/${encodeURIComponent(targetId)}`,
    ),
  repairSeqCache: (conversationId: string, reason?: string) =>
    requestJson<{ conversationId: string; redisKey: string; evicted: boolean }>(
      `/repair/seq-cache/${encodeURIComponent(conversationId)}${
        reason ? `?reason=${encodeURIComponent(reason)}` : ""
      }`,
      { method: "POST" },
    ),
  listDltRecords: (topic: string, partition: number, after = -1, limit = 50) =>
    requestJson<OpsDltPage>(
      `/dlt/${encodeURIComponent(topic)}/partitions/${partition}?after=${after}&limit=${limit}`,
    ),
  redriveDltRecord: (
    topic: string,
    partition: number,
    offset: number,
    payload: { expectedChecksum: string; reason: string },
  ) =>
    requestJson(
      `/dlt/${encodeURIComponent(topic)}/partitions/${partition}/offsets/${offset}/redrive`,
      {
        method: "POST",
        body: JSON.stringify(payload),
      },
    ),
};
