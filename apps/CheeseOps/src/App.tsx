import { useCallback, useEffect, useMemo, useState } from "react";
import {
  Activity,
  AlertTriangle,
  BarChart3,
  ExternalLink,
  FileClock,
  Flame,
  Languages,
  Layers,
  Network,
  Pause,
  Play,
  Plus,
  Power,
  RefreshCw,
  RotateCcw,
  Save,
  Search,
  Server,
  ShieldAlert,
  SlidersHorizontal,
  Trash2,
  UploadCloud,
  Users,
  Workflow,
  Wrench,
} from "lucide-react";
import {
  extractStructuredError,
  formatErrorDisplay,
  normalizeAppLocale,
  type AppLocale,
  type StructuredErrorInfo,
} from "../../shared/i18n/errors/index";
import {
  opsApi,
  type OpsAuditLog,
  type OpsConnectionDistribution,
  type OpsDiagnosticsResponse,
  type OpsDltRecord,
  type OpsFilterRule,
  type OpsMarkedFilterHit,
  type OpsNodeView,
  type OpsOverviewResponse,
  type OpsQueueLagResponse,
  type OpsQueueListener,
  type OpsRuntimeConfigItem,
  type OpsRuntimeConfigVersion,
} from "./api";
import { ClusterTopologyGraph } from "./components/ClusterTopologyGraph";
import { ConnectionCharts } from "./components/ConnectionCharts";

type NavKey =
  | "overview"
  | "nodes"
  | "queues"
  | "config"
  | "filter"
  | "diagnostics"
  | "dlt"
  | "connections"
  | "audit";

function formatTime(ms?: number): string {
  if (!ms) return "-";
  return new Date(ms).toLocaleString("zh-CN", { hour12: false });
}

const OPS_LOCALE_KEY = "cheeseops:locale:v1";

function loadOpsLocale(): AppLocale {
  try {
    return normalizeAppLocale(localStorage.getItem(OPS_LOCALE_KEY));
  } catch {
    return "zh-CN";
  }
}

export function App() {
  const [locale, setLocale] = useState<AppLocale>(loadOpsLocale);
  const [tab, setTab] = useState<NavKey>("overview");
  const [overview, setOverview] = useState<OpsOverviewResponse | null>(null);
  const [connections, setConnections] = useState<OpsConnectionDistribution | null>(null);
  const [listeners, setListeners] = useState<OpsQueueListener[]>([]);
  const [queueLag, setQueueLag] = useState<OpsQueueLagResponse | null>(null);
  const [markedHits, setMarkedHits] = useState<OpsMarkedFilterHit[]>([]);
  const [configItems, setConfigItems] = useState<OpsRuntimeConfigItem[]>([]);
  const [configGroupFilter, setConfigGroupFilter] = useState<string>("ALL");
  const [configDrafts, setConfigDrafts] = useState<Record<string, string>>({});
  const [configVersions, setConfigVersions] = useState<OpsRuntimeConfigVersion[]>([]);
  const [filterRules, setFilterRules] = useState<OpsFilterRule[]>([]);
  const [newRuleName, setNewRuleName] = useState("");
  const [newRuleType, setNewRuleType] = useState(1);
  const [newRulePattern, setNewRulePattern] = useState("");
  const [newRuleAction, setNewRuleAction] = useState(1);
  const [diagKind, setDiagKind] = useState<"user" | "conversation" | "message">("user");
  const [diagTargetId, setDiagTargetId] = useState("");
  const [diagResult, setDiagResult] = useState<OpsDiagnosticsResponse | null>(null);
  const [dltTopic, setDltTopic] = useState("ingress");
  const [dltPartition, setDltPartition] = useState(0);
  const [dltRecords, setDltRecords] = useState<OpsDltRecord[]>([]);
  const [audits, setAudits] = useState<OpsAuditLog[]>([]);
  const [loading, setLoading] = useState(false);
  const [busyKey, setBusyKey] = useState<string | null>(null);
  const [errorInfo, setErrorInfo] = useState<StructuredErrorInfo | null>(null);
  const [notice, setNotice] = useState<string | null>(null);

  const error = useMemo(
    () => (errorInfo ? formatErrorDisplay(locale, errorInfo) : null),
    [errorInfo, locale],
  );

  const toggleLocale = () => {
    const next: AppLocale = locale === "zh-CN" ? "en-US" : "zh-CN";
    setLocale(next);
    try {
      localStorage.setItem(OPS_LOCALE_KEY, next);
    } catch {
      // ignore storage errors
    }
  };

  const [logTargetNode, setLogTargetNode] = useState<OpsNodeView | null>(null);
  const [loggerName, setLoggerName] = useState("postoffice");
  const [logLevel, setLogLevel] = useState("DEBUG");
  const [ttlSeconds, setTtlSeconds] = useState(300);
  const [logReason, setLogReason] = useState("");
  const [logSubmitting, setLogSubmitting] = useState(false);

  const refresh = useCallback(async () => {
    setLoading(true);
    setErrorInfo(null);
    try {
      const [ov, conn, listenerList, lagResp, schemaList, versionList, ruleList, markedList, auditList] =
        await Promise.all([
          opsApi.getOverview(),
          opsApi.getConnectionDistribution(),
          opsApi.listQueueListeners(),
          opsApi.getQueueLag(),
          opsApi.getRuntimeConfigSchema(),
          opsApi.listRuntimeConfigVersions(20),
          opsApi.listFilterRules(),
          opsApi.listMarkedFilterHits(30),
          opsApi.listAuditLogs(50),
        ]);
      setOverview(ov);
      setConnections(conn);
      setListeners(listenerList);
      setQueueLag(lagResp);
      setConfigItems(schemaList);
      const nextDrafts: Record<string, string> = {};
      for (const item of schemaList) {
        nextDrafts[`${item.module}:${item.key}`] = String(item.currentValue ?? "");
      }
      setConfigDrafts(nextDrafts);
      setConfigVersions(versionList);
      setFilterRules(ruleList);
      setMarkedHits(markedList);
      setAudits(auditList);
    } catch (err) {
      setErrorInfo(extractStructuredError(err));
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    void refresh();
  }, [refresh]);

  const configGroups = useMemo(() => {
    const map = new Map<string, { group: string; groupDesc: string; count: number }>();
    for (const item of configItems) {
      const existing = map.get(item.group);
      if (existing) {
        existing.count += 1;
      } else {
        map.set(item.group, {
          group: item.group,
          groupDesc: item.groupDesc || item.group,
          count: 1,
        });
      }
    }
    return Array.from(map.values());
  }, [configItems]);

  const filteredConfigItems = useMemo(() => {
    if (configGroupFilter === "ALL") return configItems;
    return configItems.filter((item) => item.group === configGroupFilter);
  }, [configItems, configGroupFilter]);

  const handleDrainNode = async (node: OpsNodeView) => {
    const confirmed = window.confirm(
      `确认对节点 ${node.nodeId} (${node.module}) 执行优雅排空（DRAIN）？网关连接将收到 SERVER_GOAWAY 并平滑迁移。`,
    );
    if (!confirmed) return;
    setBusyKey(`drain:${node.nodeId}`);
    setErrorInfo(null);
    try {
      await opsApi.updateLifecycle(node.nodeId, {
        action: "DRAIN",
        deadlineMs: 30000,
        reason: "CheeseOps 控制台触发优雅排空",
      });
      await refresh();
    } catch (err) {
      setErrorInfo(extractStructuredError(err));
    } finally {
      setBusyKey(null);
    }
  };

  const handleToggleListener = async (listener: OpsQueueListener) => {
    const nextPaused = !listener.paused;
    setBusyKey(`queue:${listener.nodeId}:${listener.listenerId}`);
    setErrorInfo(null);
    try {
      await opsApi.updateQueueListenerState(listener.nodeId, listener.listenerId, {
        paused: nextPaused,
        reason: nextPaused ? "CheeseOps 控制台暂停消费" : "CheeseOps 控制台恢复消费",
      });
      await refresh();
    } catch (err) {
      setErrorInfo(extractStructuredError(err));
    } finally {
      setBusyKey(null);
    }
  };

  const handleSaveConfigItem = async (item: OpsRuntimeConfigItem) => {
    const draftKey = `${item.module}:${item.key}`;
    const rawValue = configDrafts[draftKey] ?? String(item.currentValue ?? "");
    if (item.confirmRequired) {
      const ok = window.confirm(
        `高风险配置变更确认：将 ${item.module} 的 ${item.key} 修改为 "${rawValue}"？`,
      );
      if (!ok) return;
    }
    let parsedValue: unknown = rawValue;
    if (item.valueType === "BOOLEAN") {
      parsedValue = rawValue === "true";
    } else if (item.valueType === "INTEGER" || item.valueType === "LONG") {
      parsedValue = Number(rawValue);
    }
    setBusyKey(`cfg:${draftKey}`);
    setErrorInfo(null);
    setNotice(null);
    try {
      const ver = await opsApi.publishRuntimeConfig(item.module, {
        values: { [item.key]: parsedValue },
        reason: `CheeseOps 修改 ${item.key}`,
      });
      setNotice(`配置 ${item.key} 已发布生效（v${ver.version}）`);
      await refresh();
    } catch (err) {
      setErrorInfo(extractStructuredError(err));
    } finally {
      setBusyKey(null);
    }
  };

  const handleRollbackConfig = async (ver: OpsRuntimeConfigVersion) => {
    const ok = window.confirm(`确认将模块 ${ver.moduleKey} 回滚至版本 v${ver.version}？`);
    if (!ok) return;
    setBusyKey(`rollback:${ver.moduleKey}:${ver.version}`);
    setErrorInfo(null);
    setNotice(null);
    try {
      const next = await opsApi.rollbackRuntimeConfig(
        ver.moduleKey,
        ver.version,
        `CheeseOps 回滚至 v${ver.version}`,
      );
      setNotice(`模块 ${ver.moduleKey} 已回滚并生成新版本 v${next.version}`);
      await refresh();
    } catch (err) {
      setErrorInfo(extractStructuredError(err));
    } finally {
      setBusyKey(null);
    }
  };

  const handleCreateFilterRule = async () => {
    if (!newRulePattern.trim()) return;
    setBusyKey("filter:create");
    setErrorInfo(null);
    setNotice(null);
    try {
      await opsApi.createFilterRule(
        {
          ruleName: newRuleName.trim() || newRulePattern.trim().slice(0, 24),
          ruleType: newRuleType,
          pattern: newRulePattern.trim(),
          action: newRuleAction,
          enabled: true,
        },
        "CheeseOps 新增内容过滤规则",
      );
      setNewRuleName("");
      setNewRulePattern("");
      setNotice("规则已保存，点击「发布规则快照」下发至网关生效");
      await refresh();
    } catch (err) {
      setErrorInfo(extractStructuredError(err));
    } finally {
      setBusyKey(null);
    }
  };

  const handleToggleFilterRule = async (rule: OpsFilterRule) => {
    if (!rule.ruleId) return;
    setBusyKey(`filter:toggle:${rule.ruleId}`);
    setErrorInfo(null);
    try {
      await opsApi.updateFilterRule(
        rule.ruleId,
        { ...rule, enabled: !rule.enabled },
        rule.enabled ? "禁用过滤规则" : "启用过滤规则",
      );
      await refresh();
    } catch (err) {
      setErrorInfo(extractStructuredError(err));
    } finally {
      setBusyKey(null);
    }
  };

  const handleDeleteFilterRule = async (ruleId: number) => {
    if (!window.confirm(`确认删除过滤规则 #${ruleId}？`)) return;
    setBusyKey(`filter:del:${ruleId}`);
    setErrorInfo(null);
    try {
      await opsApi.deleteFilterRule(ruleId, "CheeseOps 删除过滤规则");
      await refresh();
    } catch (err) {
      setErrorInfo(extractStructuredError(err));
    } finally {
      setBusyKey(null);
    }
  };

  const handlePublishFilterRules = async () => {
    setBusyKey("filter:publish");
    setErrorInfo(null);
    setNotice(null);
    try {
      const res = await opsApi.publishFilterRules("CheeseOps 控制台发布内容过滤规则");
      setNotice(`规则快照 v${res.version} 已下发（生效规则 ${res.ruleCount} 条，节点 ${res.appliedNodes} 个）`);
      await refresh();
    } catch (err) {
      setErrorInfo(extractStructuredError(err));
    } finally {
      setBusyKey(null);
    }
  };

  const handleDiagnose = async () => {
    if (!diagTargetId.trim()) return;
    setBusyKey("diag:run");
    setErrorInfo(null);
    setNotice(null);
    try {
      const res = await opsApi.diagnoseEntity(diagKind, diagTargetId.trim());
      setDiagResult(res);
    } catch (err) {
      setErrorInfo(extractStructuredError(err));
    } finally {
      setBusyKey(null);
    }
  };

  const handleRepairSeqCache = async () => {
    const cid = diagTargetId.trim();
    if (!cid) return;
    if (!window.confirm(`确认驱逐会话 ${cid} 的 Redis Seq 缓存？下次分配将自动从主库安全重新预留号段。`)) {
      return;
    }
    setBusyKey("diag:repair");
    setErrorInfo(null);
    setNotice(null);
    try {
      const res = await opsApi.repairSeqCache(cid, "CheeseOps 控制台手动驱逐会话 seq 缓存");
      setNotice(`已处理 ${res.redisKey}（evicted=${String(res.evicted)}）`);
      await refresh();
    } catch (err) {
      setErrorInfo(extractStructuredError(err));
    } finally {
      setBusyKey(null);
    }
  };

  const handleLoadDlt = async () => {
    setBusyKey("dlt:load");
    setErrorInfo(null);
    setNotice(null);
    try {
      const page = await opsApi.listDltRecords(dltTopic, dltPartition, -1, 50);
      setDltRecords(page.records ?? []);
    } catch (err) {
      setErrorInfo(extractStructuredError(err));
    } finally {
      setBusyKey(null);
    }
  };

  const handleRedriveDlt = async (rec: OpsDltRecord) => {
    const reason = window.prompt(
      `单条受控重放 ${dltTopic}#${rec.partition}@${rec.offset}，请输入必填重放原因：`,
      "排查修复后手动重放",
    );
    if (!reason || !reason.trim()) return;
    setBusyKey(`dlt:redrive:${rec.offset}`);
    setErrorInfo(null);
    setNotice(null);
    try {
      await opsApi.redriveDltRecord(dltTopic, rec.partition, rec.offset, {
        expectedChecksum: rec.payloadChecksum ?? "",
        reason: reason.trim(),
      });
      setNotice(`已重放 ${dltTopic}#${rec.partition}@${rec.offset}`);
      await refresh();
    } catch (err) {
      setErrorInfo(extractStructuredError(err));
    } finally {
      setBusyKey(null);
    }
  };

  const handleApplyLogLevel = async () => {
    if (!logTargetNode || !loggerName.trim()) return;
    setLogSubmitting(true);
    setErrorInfo(null);
    try {
      await opsApi.updateLogLevel(logTargetNode.nodeId, {
        loggerName: loggerName.trim(),
        level: logLevel,
        ttlSeconds,
        reason: logReason.trim() || "开发期临时诊断",
      });
      setLogTargetNode(null);
      setLogReason("");
      await refresh();
    } catch (err) {
      setErrorInfo(extractStructuredError(err));
    } finally {
      setLogSubmitting(false);
    }
  };

  return (
    <div className="min-h-screen flex bg-[#0b0e14] text-[#e6edf3]">
      <aside className="w-60 shrink-0 border-r border-[#1f2633] bg-[#0f131b] p-4 flex flex-col gap-6">
        <div>
          <div className="text-sm font-semibold tracking-wide text-white">CheeseOps</div>
          <div className="text-xs text-[#8b949e] mt-0.5">CheeseIM 运维管理中心</div>
        </div>

        <nav className="flex flex-col gap-1">
          {[
            { key: "overview" as const, label: "集群总览", icon: <Activity size={16} /> },
            { key: "nodes" as const, label: "节点与排空", icon: <Server size={16} /> },
            { key: "queues" as const, label: "队列消费", icon: <Layers size={16} /> },
            { key: "config" as const, label: "动态配置", icon: <Wrench size={16} /> },
            { key: "filter" as const, label: "内容过滤", icon: <ShieldAlert size={16} /> },
            { key: "diagnostics" as const, label: "实体诊断", icon: <Search size={16} /> },
            { key: "dlt" as const, label: "DLT 死信", icon: <AlertTriangle size={16} /> },
            { key: "connections" as const, label: "连接分布", icon: <Users size={16} /> },
            { key: "audit" as const, label: "操作审计", icon: <FileClock size={16} /> },
          ].map((item) => {
            const active = tab === item.key;
            return (
              <button
                key={item.key}
                type="button"
                onClick={() => setTab(item.key)}
                className={`flex items-center gap-2.5 px-3 py-2 rounded-lg text-sm text-left cursor-pointer border-0 transition-colors ${
                  active
                    ? "bg-[#1f6feb]/20 text-[#58a6ff] font-medium"
                    : "bg-transparent text-[#8b949e] hover:bg-[#161b26] hover:text-white"
                }`}
              >
                {item.icon}
                {item.label}
              </button>
            );
          })}
        </nav>

        {overview?.externalLinks && (
          <div className="mt-auto pt-4 border-t border-[#1f2633] flex flex-col gap-1">
            <div className="text-[11px] uppercase tracking-wider text-[#6e7681] px-2 mb-1">外部观测工具</div>
            {[
              { key: "grafana", label: "Grafana", icon: <BarChart3 size={14} className="text-orange-400" /> },
              { key: "kafkaUi", label: "Kafka", icon: <Workflow size={14} className="text-sky-400" /> },
              { key: "consulUi", label: "Consul", icon: <Network size={14} className="text-pink-400" /> },
              { key: "prometheus", label: "Prometheus", icon: <Flame size={14} className="text-amber-400" /> },
            ]
              .filter((item) => Boolean(overview.externalLinks[item.key]))
              .map((item) => (
                <a
                  key={item.key}
                  href={overview.externalLinks[item.key]}
                  target="_blank"
                  rel="noreferrer"
                  className="flex items-center justify-between px-2.5 py-1.5 rounded-md text-xs text-[#c9d1d9] hover:text-white hover:bg-[#161b26] transition-colors"
                >
                  <span className="inline-flex items-center gap-2">
                    {item.icon}
                    <span>{item.label}</span>
                  </span>
                  <ExternalLink size={12} className="text-[#6e7681]" />
                </a>
              ))}
          </div>
        )}
      </aside>

      <main className="flex-1 min-w-0 p-6 space-y-6">
        <header className="flex items-center justify-between gap-4">
          <div>
            <h1 className="text-lg font-semibold m-0">
              {tab === "overview" && "集群总览"}
              {tab === "nodes" && "节点目录、生命周期排空与日志调级"}
              {tab === "queues" && "消息队列消费暂停与恢复"}
              {tab === "config" && "注解驱动动态配置与版本回滚"}
              {tab === "filter" && "消息内容过滤规则与热下发"}
              {tab === "diagnostics" && "只读实体诊断与受审计状态修复"}
              {tab === "dlt" && "Kafka 死信队列（DLT）查询与单条受控重放"}
              {tab === "connections" && "网关在线连接分布"}
              {tab === "audit" && "控制面写操作审计"}
            </h1>
            <p className="text-xs text-[#8b949e] mt-1 mb-0">
              内网回环模式 · 仅探测节点管理端口 /ops/**，控制面停机对业务零传导
            </p>
          </div>
          <div className="flex items-center gap-2">
            <button
              type="button"
              onClick={toggleLocale}
              className="inline-flex items-center gap-1.5 px-3 py-1.5 rounded-lg text-xs font-medium bg-[#161b26] border border-[#2a3344] text-[#e6edf3] hover:bg-[#1e2636] cursor-pointer"
            >
              <Languages size={13} />
              {locale === "zh-CN" ? "中文" : "EN"}
            </button>
            <button
              type="button"
              onClick={() => void refresh()}
              disabled={loading}
              className="inline-flex items-center gap-1.5 px-3 py-1.5 rounded-lg text-xs font-medium bg-[#161b26] border border-[#2a3344] text-[#e6edf3] hover:bg-[#1e2636] cursor-pointer disabled:opacity-50"
            >
              <RefreshCw size={13} className={loading ? "animate-spin" : ""} />
              {locale === "en-US" ? "Refresh" : "刷新"}
            </button>
          </div>
        </header>

        {error && (
          <div className="rounded-lg border border-red-500/40 bg-red-500/10 px-4 py-3 text-xs text-red-300 space-y-1">
            <div>{error}</div>
            {errorInfo && (errorInfo.code || errorInfo.httpStatus || errorInfo.requestId) && (
              <div className="text-[11px] font-mono text-red-200/80">
                {[
                  errorInfo.httpStatus ? `HTTP ${errorInfo.httpStatus}` : "",
                  errorInfo.code ? `Code ${errorInfo.code}` : "",
                  errorInfo.requestId ? `RequestId ${errorInfo.requestId}` : "",
                ]
                  .filter(Boolean)
                  .join(" · ")}
              </div>
            )}
            {errorInfo?.fieldErrors && errorInfo.fieldErrors.length > 0 && (
              <div className="text-[11px] font-mono text-red-200/80">
                {errorInfo.fieldErrors.map((f) => `${f.field}: ${f.code}`).join(", ")}
              </div>
            )}
          </div>
        )}

        {notice && (
          <div className="rounded-lg border border-emerald-500/40 bg-emerald-500/10 px-4 py-3 text-xs text-emerald-300">
            {notice}
          </div>
        )}

        {tab === "overview" && overview && (
          <section className="space-y-5">
            <div className="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-4 gap-4">
              <StatCard
                label="节点可达比"
                value={`${overview.reachableNodes} / ${overview.totalNodes}`}
              />
              <StatCard label="集群活跃连接数" value={String(overview.totalConnections)} />
              <StatCard label="网关去重在线用户" value={String(overview.totalOnlineUsers)} />
              <StatCard
                label="DLT 查询能力"
                value={overview.dltAvailable ? "Kafka 可用" : "仅 Kafka 可用"}
              />
            </div>

            <ClusterTopologyGraph
              nodes={overview.nodes}
              listeners={listeners}
              totalConnections={overview.totalConnections}
              totalOnlineUsers={overview.totalOnlineUsers}
            />
          </section>
        )}

        {tab === "nodes" && (
          <section className="rounded-xl border border-[#1f2633] bg-[#0f131b] overflow-hidden">
            <table className="w-full text-left border-collapse text-xs">
              <thead>
                <tr className="border-b border-[#1f2633] text-[#8b949e] bg-[#121722]">
                  <th className="py-2.5 px-4">节点 ID</th>
                  <th className="py-2.5 px-4">模块</th>
                  <th className="py-2.5 px-4">管理端点</th>
                  <th className="py-2.5 px-4">状态</th>
                  <th className="py-2.5 px-4">连接 / 在线</th>
                  <th className="py-2.5 px-4">版本</th>
                  <th className="py-2.5 px-4 text-right">操作</th>
                </tr>
              </thead>
              <tbody>
                {(overview?.nodes ?? []).map((node) => (
                  <tr key={node.nodeId} className="border-b border-[#19202c] last:border-0">
                    <td className="py-2.5 px-4 font-mono text-white">{node.nodeId}</td>
                    <td className="py-2.5 px-4">{node.module}</td>
                    <td className="py-2.5 px-4 font-mono text-[#8b949e]">
                      {node.managementHost}:{node.managementPort}
                    </td>
                    <td className="py-2.5 px-4">
                      {node.reachable ? (
                        <span className="px-2 py-0.5 rounded-full bg-emerald-500/15 text-emerald-300">
                          {node.info?.lifecycleState ?? "SERVING"}
                        </span>
                      ) : (
                        <span className="px-2 py-0.5 rounded-full bg-red-500/15 text-red-300">
                          不可达
                        </span>
                      )}
                    </td>
                    <td className="py-2.5 px-4 font-mono">
                      {node.info ? `${node.info.activeConnections} / ${node.info.onlineUsers}` : "-"}
                    </td>
                    <td className="py-2.5 px-4 font-mono text-[#8b949e]">
                      {node.info ? `${node.info.version} (${node.info.gitSha})` : "-"}
                    </td>
                    <td className="py-2.5 px-4 text-right">
                      <div className="inline-flex items-center gap-2">
                        <button
                          type="button"
                          disabled={
                            !node.reachable ||
                            node.info?.lifecycleState === "DRAINING" ||
                            node.info?.lifecycleState === "STOPPING" ||
                            busyKey === `drain:${node.nodeId}`
                          }
                          onClick={() => void handleDrainNode(node)}
                          className="inline-flex items-center gap-1 px-2.5 py-1 rounded bg-amber-500/15 border border-amber-500/40 text-xs text-amber-200 hover:bg-amber-500/25 cursor-pointer disabled:opacity-40"
                        >
                          <Power size={12} />
                          排空
                        </button>
                        <button
                          type="button"
                          disabled={!node.reachable}
                          onClick={() => {
                            setLogTargetNode(node);
                            setLoggerName(node.module === "all" ? "postoffice" : node.module);
                          }}
                          className="inline-flex items-center gap-1 px-2.5 py-1 rounded bg-[#161b26] border border-[#2a3344] text-xs text-[#e6edf3] hover:bg-[#1e2636] cursor-pointer disabled:opacity-40"
                        >
                          <SlidersHorizontal size={12} />
                          日志调级
                        </button>
                      </div>
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </section>
        )}

        {tab === "queues" && (
          <section className="space-y-4">
            <div className="rounded-xl border border-[#1f2633] bg-[#0f131b] p-4">
              <div className="text-xs font-medium text-[#c9d1d9] mb-2">
                Kafka 消费组积压（Partition Lag）
              </div>
              {!queueLag?.kafkaAvailable ? (
                <div className="text-xs text-[#8b949e]">
                  当前非 Kafka 队列后端（Chronicle all-in-one 模式），Kafka Lag 仅在集群 Kafka 模式可用。
                </div>
              ) : (
                <div className="grid grid-cols-1 md:grid-cols-3 gap-3">
                  {queueLag.groups.map((g) => (
                    <div
                      key={g.groupId}
                      className="rounded-lg bg-[#121722] border border-[#1f2633] p-3 text-xs"
                    >
                      <div className="font-mono text-white">{g.groupId}</div>
                      <div className="text-[11px] text-[#8b949e] mt-0.5">topic: {g.topic}</div>
                      <div className="mt-2 font-mono text-sm font-semibold text-[#58a6ff]">
                        {g.error ? `错误: ${g.error}` : `Total Lag: ${g.totalLag ?? 0}`}
                      </div>
                    </div>
                  ))}
                </div>
              )}
            </div>

            <div className="rounded-xl border border-[#1f2633] bg-[#0f131b] overflow-hidden">
            <table className="w-full text-left border-collapse text-xs">
              <thead>
                <tr className="border-b border-[#1f2633] text-[#8b949e] bg-[#121722]">
                  <th className="py-2.5 px-4">节点</th>
                  <th className="py-2.5 px-4">监听 ID</th>
                  <th className="py-2.5 px-4">Topic</th>
                  <th className="py-2.5 px-4">后端</th>
                  <th className="py-2.5 px-4">在途数</th>
                  <th className="py-2.5 px-4">状态</th>
                  <th className="py-2.5 px-4 text-right">操作</th>
                </tr>
              </thead>
              <tbody>
                {listeners.length === 0 ? (
                  <tr>
                    <td colSpan={7} className="py-6 px-4 text-center text-[#8b949e]">
                      当前无活跃队列监听器
                    </td>
                  </tr>
                ) : (
                  listeners.map((listener) => {
                    const key = `queue:${listener.nodeId}:${listener.listenerId}`;
                    return (
                      <tr
                        key={`${listener.nodeId}:${listener.listenerId}`}
                        className="border-b border-[#19202c] last:border-0"
                      >
                        <td className="py-2.5 px-4 font-mono text-white">{listener.nodeId}</td>
                        <td className="py-2.5 px-4 font-mono text-[#c9d1d9]">{listener.listenerId}</td>
                        <td className="py-2.5 px-4 font-mono text-[#8b949e]">{listener.topic}</td>
                        <td className="py-2.5 px-4 uppercase text-[#8b949e]">{listener.backend}</td>
                        <td className="py-2.5 px-4 font-mono">{listener.inFlight}</td>
                        <td className="py-2.5 px-4">
                          {listener.paused ? (
                            <span className="px-2 py-0.5 rounded-full bg-amber-500/15 text-amber-300">
                              已暂停
                            </span>
                          ) : (
                            <span className="px-2 py-0.5 rounded-full bg-emerald-500/15 text-emerald-300">
                              消费中
                            </span>
                          )}
                        </td>
                        <td className="py-2.5 px-4 text-right">
                          <button
                            type="button"
                            disabled={!listener.supportsPause || busyKey === key}
                            onClick={() => void handleToggleListener(listener)}
                            className="inline-flex items-center gap-1 px-2.5 py-1 rounded bg-[#161b26] border border-[#2a3344] text-xs text-[#e6edf3] hover:bg-[#1e2636] cursor-pointer disabled:opacity-40"
                          >
                            {listener.paused ? <Play size={12} /> : <Pause size={12} />}
                            {listener.paused ? "恢复" : "暂停"}
                          </button>
                        </td>
                      </tr>
                    );
                  })
                )}
              </tbody>
            </table>
            </div>
          </section>
        )}

        {tab === "config" && (
          <section className="space-y-5">
            {configGroups.length > 0 && (
              <div className="flex flex-wrap items-center gap-2">
                <button
                  type="button"
                  onClick={() => setConfigGroupFilter("ALL")}
                  className={`px-3 py-1.5 rounded-lg text-xs cursor-pointer border transition-colors ${
                    configGroupFilter === "ALL"
                      ? "bg-[#1f6feb]/20 border-[#1f6feb]/50 text-[#79c0ff] font-medium"
                      : "bg-[#0f131b] border-[#1f2633] text-[#8b949e] hover:text-white hover:border-[#2a3344]"
                  }`}
                >
                  全部 ({configItems.length})
                </button>
                {configGroups.map((g) => (
                  <button
                    key={g.group}
                    type="button"
                    onClick={() => setConfigGroupFilter(g.group)}
                    className={`px-3 py-1.5 rounded-lg text-xs cursor-pointer border transition-colors ${
                      configGroupFilter === g.group
                        ? "bg-[#1f6feb]/20 border-[#1f6feb]/50 text-[#79c0ff] font-medium"
                        : "bg-[#0f131b] border-[#1f2633] text-[#8b949e] hover:text-white hover:border-[#2a3344]"
                    }`}
                  >
                    {g.groupDesc} ({g.count})
                  </button>
                ))}
              </div>
            )}
            <div className="rounded-xl border border-[#1f2633] bg-[#0f131b] overflow-hidden">
              <div className="max-h-[54vh] overflow-y-auto">
              <table className="w-full text-left border-collapse text-xs">
                <thead className="sticky top-0 z-10">
                  <tr className="border-b border-[#1f2633] text-[#8b949e] bg-[#121722]">
                    <th className="py-2.5 px-4">分组 / 模块</th>
                    <th className="py-2.5 px-4">配置键与说明</th>
                    <th className="py-2.5 px-4">当前值 / 调整</th>
                    <th className="py-2.5 px-4 text-right">操作</th>
                  </tr>
                </thead>
                <tbody>
                  {filteredConfigItems.length === 0 ? (
                    <tr>
                      <td colSpan={4} className="py-6 px-4 text-center text-[#8b949e]">
                        当前无在线节点暴露 @RuntimeTunable 配置项
                      </td>
                    </tr>
                  ) : (
                    filteredConfigItems.map((item) => {
                      const draftKey = `${item.module}:${item.key}`;
                      const draftVal = configDrafts[draftKey] ?? String(item.currentValue ?? "");
                      return (
                        <tr key={draftKey} className="border-b border-[#19202c] last:border-0">
                          <td className="py-2.5 px-4">
                            <div className="text-white font-medium">{item.groupDesc}</div>
                            <div className="text-[11px] font-mono text-[#8b949e]">{item.module}</div>
                          </td>
                          <td className="py-2.5 px-4">
                            <div className="text-white font-medium flex items-center gap-1.5">
                              <span>{item.description}</span>
                              {item.confirmRequired && (
                                <span className="px-1.5 py-0.5 rounded bg-amber-500/15 text-amber-300 text-[10px]">
                                  高风险
                                </span>
                              )}
                            </div>
                            <div className="font-mono text-[11px] text-[#8b949e] mt-0.5">
                              <span>{item.key}</span>
                              {item.minValue != null && item.maxValue != null
                                ? ` · 范围 ${item.minValue}..${item.maxValue}`
                                : ""}
                            </div>
                          </td>
                          <td className="py-2.5 px-4">
                            {item.valueType === "BOOLEAN" ? (
                              <select
                                value={draftVal}
                                onChange={(e) =>
                                  setConfigDrafts((prev) => ({ ...prev, [draftKey]: e.target.value }))
                                }
                                className="rounded bg-[#161b26] border border-[#2a3344] px-2 py-1 text-xs text-white"
                              >
                                <option value="true">true（开启）</option>
                                <option value="false">false（关闭）</option>
                              </select>
                            ) : item.allowedValues && item.allowedValues.length > 0 ? (
                              <select
                                value={draftVal}
                                onChange={(e) =>
                                  setConfigDrafts((prev) => ({ ...prev, [draftKey]: e.target.value }))
                                }
                                className="rounded bg-[#161b26] border border-[#2a3344] px-2 py-1 text-xs text-white font-mono"
                              >
                                {item.allowedValues.map((opt) => (
                                  <option key={opt} value={opt}>
                                    {opt}
                                  </option>
                                ))}
                              </select>
                            ) : (
                              <input
                                type={
                                  item.valueType === "INTEGER" || item.valueType === "LONG"
                                    ? "number"
                                    : "text"
                                }
                                value={draftVal}
                                onChange={(e) =>
                                  setConfigDrafts((prev) => ({ ...prev, [draftKey]: e.target.value }))
                                }
                                className="w-40 rounded bg-[#161b26] border border-[#2a3344] px-2 py-1 text-xs text-white font-mono"
                              />
                            )}
                          </td>
                          <td className="py-2.5 px-4 text-right">
                            <button
                              type="button"
                              disabled={busyKey === `cfg:${draftKey}`}
                              onClick={() => void handleSaveConfigItem(item)}
                              className="inline-flex items-center gap-1 px-2.5 py-1 rounded bg-[#1f6feb]/25 border border-[#1f6feb]/50 text-xs text-[#79c0ff] hover:bg-[#1f6feb]/35 cursor-pointer disabled:opacity-40"
                            >
                              <Save size={12} />
                              发布生效
                            </button>
                          </td>
                        </tr>
                      );
                    })
                  )}
                </tbody>
              </table>
              </div>
            </div>

            <div className="rounded-xl border border-[#1f2633] bg-[#0f131b] overflow-hidden">
              <div className="px-4 py-3 border-b border-[#1f2633] text-xs font-medium text-[#c9d1d9]">
                发布版本历史（支持一键回滚）
              </div>
              <div className="max-h-[260px] overflow-y-auto">
              <table className="w-full text-left border-collapse text-xs">
                <thead className="sticky top-0 z-10">
                  <tr className="border-b border-[#1f2633] text-[#8b949e] bg-[#121722]">
                    <th className="py-2 px-4">模块 / 版本</th>
                    <th className="py-2 px-4">状态</th>
                    <th className="py-2 px-4">快照内容</th>
                    <th className="py-2 px-4">操作人 / 时间</th>
                    <th className="py-2 px-4 text-right">回滚</th>
                  </tr>
                </thead>
                <tbody>
                  {configVersions.length === 0 ? (
                    <tr>
                      <td colSpan={5} className="py-5 px-4 text-center text-[#8b949e]">
                        暂无发布历史
                      </td>
                    </tr>
                  ) : (
                    configVersions.map((ver) => (
                      <tr
                        key={`${ver.moduleKey}:${ver.version}`}
                        className="border-b border-[#19202c] last:border-0"
                      >
                        <td className="py-2 px-4 font-mono text-white">
                          {ver.moduleKey} v{ver.version}
                        </td>
                        <td className="py-2 px-4">
                          {ver.publishStatus === 2 ? (
                            <span className="px-2 py-0.5 rounded-full bg-emerald-500/15 text-emerald-300">
                              PUBLISHED
                            </span>
                          ) : ver.publishStatus === 1 ? (
                            <span className="px-2 py-0.5 rounded-full bg-amber-500/15 text-amber-300">
                              PUBLISHING
                            </span>
                          ) : (
                            <span className="px-2 py-0.5 rounded-full bg-red-500/15 text-red-300">
                              FAILED
                            </span>
                          )}
                        </td>
                        <td className="py-2 px-4 font-mono text-[#8b949e] max-w-md truncate">
                          {ver.snapshotJson}
                        </td>
                        <td className="py-2 px-4 text-[#8b949e]">
                          {ver.operatorName} · {formatTime(ver.createdAt)}
                        </td>
                        <td className="py-2 px-4 text-right">
                          <button
                            type="button"
                            disabled={busyKey === `rollback:${ver.moduleKey}:${ver.version}`}
                            onClick={() => void handleRollbackConfig(ver)}
                            className="inline-flex items-center gap-1 px-2 py-1 rounded bg-[#161b26] border border-[#2a3344] text-xs text-[#e6edf3] hover:bg-[#1e2636] cursor-pointer disabled:opacity-40"
                          >
                            <RotateCcw size={12} />
                            回滚
                          </button>
                        </td>
                      </tr>
                    ))
                  )}
                </tbody>
              </table>
              </div>
            </div>
          </section>
        )}

        {tab === "filter" && (
          <section className="space-y-4">
            <div className="rounded-xl border border-[#1f2633] bg-[#0f131b] p-4 flex flex-wrap items-end gap-3">
              <div className="flex flex-col gap-1">
                <label className="text-[11px] text-[#8b949e]">规则名称</label>
                <input
                  value={newRuleName}
                  onChange={(e) => setNewRuleName(e.target.value)}
                  placeholder="如：违禁引流词"
                  className="w-40 rounded bg-[#161b26] border border-[#2a3344] px-2.5 py-1.5 text-xs text-white"
                />
              </div>
              <div className="flex flex-col gap-1">
                <label className="text-[11px] text-[#8b949e]">匹配类型</label>
                <select
                  value={newRuleType}
                  onChange={(e) => setNewRuleType(Number(e.target.value))}
                  className="rounded bg-[#161b26] border border-[#2a3344] px-2.5 py-1.5 text-xs text-white"
                >
                  <option value={1}>KEYWORD (Aho-Corasick)</option>
                  <option value={2}>REGEX (RE2J ≤200)</option>
                </select>
              </div>
              <div className="flex flex-col gap-1 flex-1 min-w-52">
                <label className="text-[11px] text-[#8b949e]">匹配内容 / 正则表达式</label>
                <input
                  value={newRulePattern}
                  onChange={(e) => setNewRulePattern(e.target.value)}
                  placeholder="输入关键词或 RE2 表达式"
                  className="rounded bg-[#161b26] border border-[#2a3344] px-2.5 py-1.5 text-xs text-white font-mono"
                />
              </div>
              <div className="flex flex-col gap-1">
                <label className="text-[11px] text-[#8b949e]">处置动作</label>
                <select
                  value={newRuleAction}
                  onChange={(e) => setNewRuleAction(Number(e.target.value))}
                  className="rounded bg-[#161b26] border border-[#2a3344] px-2.5 py-1.5 text-xs text-white"
                >
                  <option value={1}>BLOCK（拦截拒发）</option>
                  <option value={2}>MARK（放行标记）</option>
                </select>
              </div>
              <button
                type="button"
                disabled={busyKey === "filter:create" || !newRulePattern.trim()}
                onClick={() => void handleCreateFilterRule()}
                className="inline-flex items-center gap-1 px-3 py-1.5 rounded bg-[#161b26] border border-[#2a3344] text-xs text-white hover:bg-[#1e2636] cursor-pointer disabled:opacity-40"
              >
                <Plus size={13} />
                新增规则
              </button>
              <button
                type="button"
                disabled={busyKey === "filter:publish"}
                onClick={() => void handlePublishFilterRules()}
                className="inline-flex items-center gap-1 px-3 py-1.5 rounded bg-emerald-500/20 border border-emerald-500/40 text-xs text-emerald-200 hover:bg-emerald-500/30 cursor-pointer disabled:opacity-40"
              >
                <UploadCloud size={13} />
                发布规则快照
              </button>
            </div>

            <div className="rounded-xl border border-[#1f2633] bg-[#0f131b] overflow-hidden">
              <table className="w-full text-left border-collapse text-xs">
                <thead>
                  <tr className="border-b border-[#1f2633] text-[#8b949e] bg-[#121722]">
                    <th className="py-2.5 px-4">ID / 名称</th>
                    <th className="py-2.5 px-4">类型</th>
                    <th className="py-2.5 px-4">匹配表达式</th>
                    <th className="py-2.5 px-4">动作</th>
                    <th className="py-2.5 px-4">状态</th>
                    <th className="py-2.5 px-4 text-right">操作</th>
                  </tr>
                </thead>
                <tbody>
                  {filterRules.length === 0 ? (
                    <tr>
                      <td colSpan={6} className="py-6 px-4 text-center text-[#8b949e]">
                        暂无过滤规则
                      </td>
                    </tr>
                  ) : (
                    filterRules.map((rule) => (
                      <tr key={rule.ruleId} className="border-b border-[#19202c] last:border-0">
                        <td className="py-2.5 px-4">
                          <div className="text-white">{rule.ruleName || "-"}</div>
                          <div className="font-mono text-[11px] text-[#8b949e]">#{rule.ruleId}</div>
                        </td>
                        <td className="py-2.5 px-4 font-mono">
                          {rule.ruleType === 1 ? "KEYWORD" : "REGEX"}
                        </td>
                        <td className="py-2.5 px-4 font-mono text-[#c9d1d9]">{rule.pattern}</td>
                        <td className="py-2.5 px-4">
                          {rule.action === 1 ? (
                            <span className="px-2 py-0.5 rounded-full bg-red-500/15 text-red-300">
                              BLOCK
                            </span>
                          ) : (
                            <span className="px-2 py-0.5 rounded-full bg-amber-500/15 text-amber-300">
                              MARK
                            </span>
                          )}
                        </td>
                        <td className="py-2.5 px-4">
                          {rule.enabled ? (
                            <span className="px-2 py-0.5 rounded-full bg-emerald-500/15 text-emerald-300">
                              启用
                            </span>
                          ) : (
                            <span className="px-2 py-0.5 rounded-full bg-[#2a3344] text-[#8b949e]">
                              停用
                            </span>
                          )}
                        </td>
                        <td className="py-2.5 px-4 text-right">
                          <div className="inline-flex items-center gap-2">
                            <button
                              type="button"
                              disabled={busyKey === `filter:toggle:${rule.ruleId}`}
                              onClick={() => void handleToggleFilterRule(rule)}
                              className="px-2 py-1 rounded bg-[#161b26] border border-[#2a3344] text-xs text-[#e6edf3] hover:bg-[#1e2636] cursor-pointer"
                            >
                              {rule.enabled ? "停用" : "启用"}
                            </button>
                            <button
                              type="button"
                              disabled={!rule.ruleId || busyKey === `filter:del:${rule.ruleId}`}
                              onClick={() => rule.ruleId && void handleDeleteFilterRule(rule.ruleId)}
                              className="inline-flex items-center gap-1 px-2 py-1 rounded bg-red-500/15 border border-red-500/30 text-xs text-red-300 hover:bg-red-500/25 cursor-pointer"
                            >
                              <Trash2 size={12} />
                              删除
                            </button>
                          </div>
                        </td>
                      </tr>
                    ))
                  )}
                </tbody>
              </table>
            </div>

            <div className="rounded-xl border border-[#1f2633] bg-[#0f131b] overflow-hidden">
              <div className="px-4 py-3 border-b border-[#1f2633] text-xs font-medium text-[#c9d1d9]">
                近期 MARK 放行标记采样线索（Redis Stream: ops:filter:marked，零正文）
              </div>
              <table className="w-full text-left border-collapse text-xs">
                <thead>
                  <tr className="border-b border-[#1f2633] text-[#8b949e] bg-[#121722]">
                    <th className="py-2 px-4">时间</th>
                    <th className="py-2 px-4">规则 ID</th>
                    <th className="py-2 px-4">消息 ID</th>
                    <th className="py-2 px-4">会话 / 发送者</th>
                  </tr>
                </thead>
                <tbody>
                  {markedHits.length === 0 ? (
                    <tr>
                      <td colSpan={4} className="py-5 px-4 text-center text-[#8b949e]">
                        暂无 MARK 命中线索
                      </td>
                    </tr>
                  ) : (
                    markedHits.map((hit) => (
                      <tr key={hit.streamId} className="border-b border-[#19202c] last:border-0">
                        <td className="py-2 px-4 text-[#8b949e]">
                          {formatTime(hit.occurredAtMs ? Number(hit.occurredAtMs) : undefined)}
                        </td>
                        <td className="py-2 px-4 font-mono text-amber-300">#{hit.ruleId}</td>
                        <td className="py-2 px-4 font-mono text-white">{hit.serverMsgId}</td>
                        <td className="py-2 px-4 font-mono text-[#8b949e]">
                          {hit.conversationId} · {hit.senderId}
                        </td>
                      </tr>
                    ))
                  )}
                </tbody>
              </table>
            </div>
          </section>
        )}

        {tab === "diagnostics" && (
          <section className="space-y-4">
            <div className="rounded-xl border border-[#1f2633] bg-[#0f131b] p-4 flex flex-wrap items-end gap-3">
              <div className="flex flex-col gap-1">
                <label className="text-[11px] text-[#8b949e]">诊断维度（零正文泄漏）</label>
                <select
                  value={diagKind}
                  onChange={(e) => setDiagKind(e.target.value as "user" | "conversation" | "message")}
                  className="rounded bg-[#161b26] border border-[#2a3344] px-2.5 py-1.5 text-xs text-white"
                >
                  <option value="user">用户（userId）</option>
                  <option value="conversation">会话（conversationId）</option>
                  <option value="message">消息（msgId）</option>
                </select>
              </div>
              <div className="flex flex-col gap-1 flex-1 min-w-60">
                <label className="text-[11px] text-[#8b949e]">目标 ID</label>
                <input
                  value={diagTargetId}
                  onChange={(e) => setDiagTargetId(e.target.value)}
                  placeholder="输入 userId / s:u1:u2 / serverMsgId"
                  className="rounded bg-[#161b26] border border-[#2a3344] px-2.5 py-1.5 text-xs text-white font-mono"
                />
              </div>
              <button
                type="button"
                disabled={busyKey === "diag:run" || !diagTargetId.trim()}
                onClick={() => void handleDiagnose()}
                className="inline-flex items-center gap-1 px-3 py-1.5 rounded bg-[#1f6feb]/25 border border-[#1f6feb]/50 text-xs text-[#79c0ff] hover:bg-[#1f6feb]/35 cursor-pointer disabled:opacity-40"
              >
                <Search size={13} />
                只读诊断
              </button>
              {diagKind === "conversation" && (
                <button
                  type="button"
                  disabled={busyKey === "diag:repair" || !diagTargetId.trim()}
                  onClick={() => void handleRepairSeqCache()}
                  className="inline-flex items-center gap-1 px-3 py-1.5 rounded bg-amber-500/15 border border-amber-500/40 text-xs text-amber-200 hover:bg-amber-500/25 cursor-pointer disabled:opacity-40"
                >
                  <RotateCcw size={13} />
                  驱逐 Seq 缓存
                </button>
              )}
            </div>

            {diagResult && (
              <div className="rounded-xl border border-[#1f2633] bg-[#0f131b] p-4 space-y-3">
                <div className="text-xs font-medium text-[#c9d1d9]">
                  诊断结果：{diagResult.kind} / <span className="font-mono">{diagResult.targetId}</span>
                </div>
                <pre className="m-0 rounded-lg bg-[#0b0e14] border border-[#1f2633] p-3 text-[11px] font-mono text-[#c9d1d9] overflow-auto max-h-96">
                  {JSON.stringify(diagResult.nodes, null, 2)}
                </pre>
              </div>
            )}
          </section>
        )}

        {tab === "dlt" && (
          <section className="space-y-4">
            <div className="rounded-xl border border-[#1f2633] bg-[#0f131b] p-4 flex flex-wrap items-end gap-3">
              <div className="flex flex-col gap-1">
                <label className="text-[11px] text-[#8b949e]">源 Topic</label>
                <select
                  value={dltTopic}
                  onChange={(e) => setDltTopic(e.target.value)}
                  className="rounded bg-[#161b26] border border-[#2a3344] px-2.5 py-1.5 text-xs text-white font-mono"
                >
                  <option value="ingress">ingress</option>
                  <option value="history">history</option>
                  <option value="delivery">delivery</option>
                  <option value="group-fanout">group-fanout</option>
                  <option value="offline-push">offline-push</option>
                </select>
              </div>
              <div className="flex flex-col gap-1">
                <label className="text-[11px] text-[#8b949e]">Partition</label>
                <input
                  type="number"
                  min={0}
                  value={dltPartition}
                  onChange={(e) => setDltPartition(Number(e.target.value))}
                  className="w-24 rounded bg-[#161b26] border border-[#2a3344] px-2.5 py-1.5 text-xs text-white font-mono"
                />
              </div>
              <button
                type="button"
                disabled={busyKey === "dlt:load"}
                onClick={() => void handleLoadDlt()}
                className="inline-flex items-center gap-1 px-3 py-1.5 rounded bg-[#1f6feb]/25 border border-[#1f6feb]/50 text-xs text-[#79c0ff] hover:bg-[#1f6feb]/35 cursor-pointer disabled:opacity-40"
              >
                <Search size={13} />
                查询死信记录
              </button>
              {!overview?.dltAvailable && (
                <span className="text-xs text-amber-300">
                  当前非 Kafka 队列后端，DLT 查询仅在 Kafka 模式可用
                </span>
              )}
            </div>

            <div className="rounded-xl border border-[#1f2633] bg-[#0f131b] overflow-hidden">
              <table className="w-full text-left border-collapse text-xs">
                <thead>
                  <tr className="border-b border-[#1f2633] text-[#8b949e] bg-[#121722]">
                    <th className="py-2.5 px-4">Offset</th>
                    <th className="py-2.5 px-4">时间</th>
                    <th className="py-2.5 px-4">Key 指纹 / Checksum</th>
                    <th className="py-2.5 px-4">异常摘要（零正文）</th>
                    <th className="py-2.5 px-4 text-right">操作</th>
                  </tr>
                </thead>
                <tbody>
                  {dltRecords.length === 0 ? (
                    <tr>
                      <td colSpan={5} className="py-6 px-4 text-center text-[#8b949e]">
                        暂无 DLT 死信记录（点击「查询死信记录」拉取）
                      </td>
                    </tr>
                  ) : (
                    dltRecords.map((rec) => (
                      <tr key={`${rec.partition}:${rec.offset}`} className="border-b border-[#19202c] last:border-0">
                        <td className="py-2.5 px-4 font-mono text-white">
                          #{rec.partition}@{rec.offset}
                        </td>
                        <td className="py-2.5 px-4 text-[#8b949e]">{formatTime(rec.timestamp)}</td>
                        <td className="py-2.5 px-4 font-mono text-[#8b949e]">
                          <div>{rec.keyFingerprint || "-"}</div>
                          <div className="text-[10px]">{rec.payloadChecksum?.slice(0, 16) || "-"}</div>
                        </td>
                        <td className="py-2.5 px-4 text-red-300 max-w-md truncate">
                          {rec.errorSummary || "-"}
                        </td>
                        <td className="py-2.5 px-4 text-right">
                          <button
                            type="button"
                            disabled={busyKey === `dlt:redrive:${rec.offset}`}
                            onClick={() => void handleRedriveDlt(rec)}
                            className="inline-flex items-center gap-1 px-2.5 py-1 rounded bg-amber-500/15 border border-amber-500/40 text-xs text-amber-200 hover:bg-amber-500/25 cursor-pointer disabled:opacity-40"
                          >
                            <RotateCcw size={12} />
                            单条重放
                          </button>
                        </td>
                      </tr>
                    ))
                  )}
                </tbody>
              </table>
            </div>
          </section>
        )}

        {tab === "connections" && connections && (
          <section>
            <ConnectionCharts data={connections} />
          </section>
        )}

        {tab === "audit" && (
          <section className="rounded-xl border border-[#1f2633] bg-[#0f131b] overflow-hidden">
            <table className="w-full text-left border-collapse text-xs">
              <thead>
                <tr className="border-b border-[#1f2633] text-[#8b949e] bg-[#121722]">
                  <th className="py-2.5 px-4">时间</th>
                  <th className="py-2.5 px-4">操作人</th>
                  <th className="py-2.5 px-4">能力点</th>
                  <th className="py-2.5 px-4">目标</th>
                  <th className="py-2.5 px-4">状态</th>
                  <th className="py-2.5 px-4">原因</th>
                </tr>
              </thead>
              <tbody>
                {audits.length === 0 ? (
                  <tr>
                    <td colSpan={6} className="py-6 px-4 text-center text-[#8b949e]">
                      暂无写操作审计记录
                    </td>
                  </tr>
                ) : (
                  audits.map((item) => (
                    <tr key={item.auditId} className="border-b border-[#19202c] last:border-0">
                      <td className="py-2.5 px-4 font-mono text-[#8b949e]">
                        {formatTime(item.createdAt)}
                      </td>
                      <td className="py-2.5 px-4">{item.operatorName}</td>
                      <td className="py-2.5 px-4 font-mono">{item.capability}</td>
                      <td className="py-2.5 px-4 font-mono">
                        {item.targetType}:{item.targetId}
                      </td>
                      <td className="py-2.5 px-4">
                        {item.status === 2 ? (
                          <span className="text-emerald-300">成功</span>
                        ) : item.status === 3 ? (
                          <span className="text-red-300">失败</span>
                        ) : (
                          <span className="text-amber-300">执行中</span>
                        )}
                      </td>
                      <td className="py-2.5 px-4 text-[#8b949e]">{item.reason || "-"}</td>
                    </tr>
                  ))
                )}
              </tbody>
            </table>
          </section>
        )}
      </main>

      {logTargetNode && (
        <div className="fixed inset-0 bg-black/60 flex items-center justify-center p-4 z-50">
          <div className="w-full max-w-md rounded-xl border border-[#2a3344] bg-[#0f131b] p-5 space-y-4">
            <div className="text-sm font-semibold">
              临时日志调级 · <span className="font-mono">{logTargetNode.nodeId}</span>
            </div>
            <div className="space-y-3 text-xs">
              <label className="block space-y-1">
                <span className="text-[#8b949e]">Logger 名称</span>
                <input
                  value={loggerName}
                  onChange={(e) => setLoggerName(e.target.value)}
                  className="w-full px-3 py-2 rounded-lg bg-[#161b26] border border-[#2a3344] text-white"
                />
              </label>
              <div className="grid grid-cols-2 gap-3">
                <label className="block space-y-1">
                  <span className="text-[#8b949e]">目标级别</span>
                  <select
                    value={logLevel}
                    onChange={(e) => setLogLevel(e.target.value)}
                    className="w-full px-3 py-2 rounded-lg bg-[#161b26] border border-[#2a3344] text-white"
                  >
                    <option value="TRACE">TRACE</option>
                    <option value="DEBUG">DEBUG</option>
                    <option value="INFO">INFO</option>
                    <option value="WARN">WARN</option>
                    <option value="ERROR">ERROR</option>
                  </select>
                </label>
                <label className="block space-y-1">
                  <span className="text-[#8b949e]">自动回滚 TTL（秒）</span>
                  <input
                    type="number"
                    min={60}
                    max={3600}
                    value={ttlSeconds}
                    onChange={(e) => setTtlSeconds(Number(e.target.value) || 300)}
                    className="w-full px-3 py-2 rounded-lg bg-[#161b26] border border-[#2a3344] text-white"
                  />
                </label>
              </div>
              <label className="block space-y-1">
                <span className="text-[#8b949e]">变更原因</span>
                <input
                  value={logReason}
                  onChange={(e) => setLogReason(e.target.value)}
                  placeholder="例如：排查消息投递超时"
                  className="w-full px-3 py-2 rounded-lg bg-[#161b26] border border-[#2a3344] text-white"
                />
              </label>
            </div>
            <div className="flex justify-end gap-2 pt-2">
              <button
                type="button"
                onClick={() => setLogTargetNode(null)}
                className="px-3 py-1.5 rounded-lg text-xs bg-[#161b26] border border-[#2a3344] text-[#8b949e] cursor-pointer"
              >
                取消
              </button>
              <button
                type="button"
                disabled={logSubmitting}
                onClick={() => void handleApplyLogLevel()}
                className="px-3 py-1.5 rounded-lg text-xs font-medium bg-[#1f6feb] text-white border-0 cursor-pointer disabled:opacity-50"
              >
                {logSubmitting ? "应用中..." : "确认应用"}
              </button>
            </div>
          </div>
        </div>
      )}
    </div>
  );
}

function StatCard({ label, value }: { label: string; value: string }) {
  return (
    <div className="rounded-xl border border-[#1f2633] bg-[#0f131b] p-4">
      <div className="text-xs text-[#8b949e]">{label}</div>
      <div className="text-2xl font-semibold font-mono text-white mt-1.5">{value}</div>
    </div>
  );
}
