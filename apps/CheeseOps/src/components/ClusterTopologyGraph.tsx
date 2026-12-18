import { useMemo, useState } from "react";
import type { OpsListeningPort, OpsNodeView, OpsQueueListener } from "../api";

interface Props {
  nodes: OpsNodeView[];
  listeners: OpsQueueListener[];
  totalConnections: number;
  totalOnlineUsers: number;
  onSelectModule?: (moduleKey: string) => void;
}

interface ModuleSpec {
  key: string;
  label: string;
  role: string;
  x: number;
  y: number;
  w: number;
  h: number;
  listenerPrefix?: string;
}

interface NodePortEntry {
  nodeId: string;
  host: string;
  lifecycleState: string;
  reachable: boolean;
  ports: OpsListeningPort[];
}

const MODULE_SPECS: ModuleSpec[] = [
  { key: "postdesk", label: "postdesk", role: "HTTP 入口 / 鉴权", x: 200, y: 38, w: 210, h: 86 },
  { key: "postbook", label: "postbook", role: "名录 / 群 / 会话", x: 476, y: 34, w: 210, h: 64 },
  { key: "postdepot", label: "postdepot", role: "富媒体 / 对象存储", x: 476, y: 108, w: 210, h: 64 },
  { key: "postoffice", label: "postoffice", role: "TCP / WS 长连接网关", x: 200, y: 194, w: 210, h: 106 },
  {
    key: "postmaster",
    label: "postmaster",
    role: "定序 / 持久化 / 扩散",
    x: 476,
    y: 194,
    w: 210,
    h: 106,
    listenerPrefix: "postmaster-",
  },
  {
    key: "postman",
    label: "postman",
    role: "路由解析 / 在线直推",
    x: 748,
    y: 194,
    w: 196,
    h: 106,
    listenerPrefix: "push-delivery",
  },
  {
    key: "postbox",
    label: "postbox",
    role: "离线推送厂商舱壁",
    x: 748,
    y: 350,
    w: 196,
    h: 72,
    listenerPrefix: "push-offline",
  },
];

function protocolBadgeClass(protocol: string): string {
  switch (protocol.toUpperCase()) {
    case "HTTP":
      return "bg-sky-500/15 text-sky-300 border-sky-500/30";
    case "WS":
    case "TCP":
      return "bg-emerald-500/15 text-emerald-300 border-emerald-500/30";
    case "PUSH":
      return "bg-teal-500/15 text-teal-300 border-teal-500/30";
    case "DUBBO":
      return "bg-violet-500/15 text-violet-300 border-violet-500/30";
    case "OPS":
      return "bg-amber-500/15 text-amber-300 border-amber-500/30";
    default:
      return "bg-[#1c2331] text-[#c9d1d9] border-[#2a3344]";
  }
}

function resolveNodePortsForModule(
  node: OpsNodeView,
  moduleKey: string,
  isAllInOne: boolean,
): OpsListeningPort[] {
  const reported = node.info?.listeningPorts ?? [];
  if (reported.length > 0) {
    if (isAllInOne) {
      return reported.filter((p) => p.module === moduleKey);
    }
    return reported;
  }
  // 兼容尚未重启上报 listeningPorts 的旧进程：至少展示已探测到的管理端口
  if (!isAllInOne && node.managementPort > 0) {
    return [
      {
        module: node.module,
        port: node.managementPort,
        protocol: "OPS",
        purpose: "运维管理端口",
      },
    ];
  }
  return [];
}

function buildCompactPortLine(entries: NodePortEntry[], isAllInOne: boolean): string {
  const distinct = new Map<string, { protocol: string; ports: Set<number> }>();
  for (const entry of entries) {
    for (const p of entry.ports) {
      if (!distinct.has(p.protocol)) {
        distinct.set(p.protocol, { protocol: p.protocol, ports: new Set() });
      }
      distinct.get(p.protocol)!.ports.add(p.port);
    }
  }
  if (distinct.size === 0) {
    return isAllInOne ? "injvm 进程内调用" : "仅队列 / 内部消费";
  }
  const parts: string[] = [];
  for (const { protocol, ports } of distinct.values()) {
    const sorted = Array.from(ports).sort((a, b) => a - b);
    if (sorted.length <= 2) {
      parts.push(`${sorted.map((p) => `:${p}`).join("/")} ${protocol}`);
    } else {
      parts.push(`:${sorted[0]}..+${sorted.length - 1} ${protocol}`);
    }
  }
  const summary = parts.slice(0, 3).join(" · ");
  return parts.length > 3 ? `${summary}…` : summary;
}

export function ClusterTopologyGraph({
  nodes,
  listeners,
  totalConnections,
  totalOnlineUsers,
  onSelectModule,
}: Props) {
  const [selectedMod, setSelectedMod] = useState<string | null>(null);

  const allInOneNodes = useMemo(
    () => nodes.filter((n) => n.module === "all"),
    [nodes],
  );
  const isAllInOne = allInOneNodes.length > 0 && nodes.every((n) => n.module === "all");

  const moduleState = useMemo(() => {
    const map: Record<
      string,
      {
        instances: OpsNodeView[];
        nodePorts: NodePortEntry[];
        portSummary: string;
        healthy: number;
        draining: number;
        down: number;
        inFlight: number;
        anyPaused: boolean;
      }
    > = {};

    for (const spec of MODULE_SPECS) {
      const matched = isAllInOne
        ? allInOneNodes
        : nodes.filter((n) => n.module === spec.key);
      let healthy = 0;
      let draining = 0;
      let down = 0;
      const nodePorts: NodePortEntry[] = [];
      for (const n of matched) {
        if (!n.reachable) {
          down++;
        } else if (n.info?.lifecycleState === "DRAINING" || n.info?.lifecycleState === "STOPPING") {
          draining++;
        } else {
          healthy++;
        }
        nodePorts.push({
          nodeId: n.nodeId,
          host: n.managementHost,
          lifecycleState: n.reachable ? (n.info?.lifecycleState ?? "SERVING") : "不可达",
          reachable: n.reachable,
          ports: resolveNodePortsForModule(n, spec.key, isAllInOne),
        });
      }
      const modListeners = spec.listenerPrefix
        ? listeners.filter((l) => l.listenerId.startsWith(spec.listenerPrefix!))
        : [];
      const inFlight = modListeners.reduce((sum, l) => sum + (l.inFlight || 0), 0);
      const anyPaused = modListeners.some((l) => l.paused);
      map[spec.key] = {
        instances: matched,
        nodePorts,
        portSummary: buildCompactPortLine(nodePorts, isAllInOne),
        healthy,
        draining,
        down,
        inFlight,
        anyPaused,
      };
    }
    return map;
  }, [nodes, allInOneNodes, isAllInOne, listeners]);

  // 动态提取实际直推端口（多节点可能有多个不同端口）
  const directPushLabel = useMemo(() => {
    const pushPorts = new Set<number>();
    for (const entry of moduleState.postoffice?.nodePorts ?? []) {
      for (const p of entry.ports) {
        if (p.protocol === "PUSH") pushPorts.add(p.port);
      }
    }
    if (pushPorts.size === 0) return ":5149 在线直推";
    const sorted = Array.from(pushPorts).sort((a, b) => a - b);
    return `${sorted.map((p) => `:${p}`).join(" / ")} 在线直推`;
  }, [moduleState]);

  // 底部端口明细面板数据（支持全部或单模块筛选，多节点分别列出每个节点端口）
  const portOverviewGroups = useMemo(() => {
    const specs = selectedMod
      ? MODULE_SPECS.filter((s) => s.key === selectedMod)
      : MODULE_SPECS;

    const groups = specs
      .map((spec) => {
        const st = moduleState[spec.key];
        const entries = (st?.nodePorts ?? []).filter((e) => e.ports.length > 0 || !isAllInOne);
        return {
          moduleKey: spec.key,
          role: spec.role,
          entries,
        };
      })
      .filter((g) => g.entries.some((e) => e.ports.length > 0) || (!isAllInOne && g.entries.length > 0));

    // All-in-One 模式下补充展示宿主进程 OPS 管理端口
    if (isAllInOne && !selectedMod && allInOneNodes.length > 0) {
      const hostEntries: NodePortEntry[] = allInOneNodes.map((n) => {
        const reportedOps = (n.info?.listeningPorts ?? []).filter((p) => p.module === "all");
        const opsPorts =
          reportedOps.length > 0
            ? reportedOps
            : n.managementPort > 0
              ? [
                  {
                    module: "all",
                    port: n.managementPort,
                    protocol: "OPS",
                    purpose: "Actuator / 运维管理端口",
                  },
                ]
              : [];
        return {
          nodeId: n.nodeId,
          host: n.managementHost,
          lifecycleState: n.reachable ? (n.info?.lifecycleState ?? "SERVING") : "不可达",
          reachable: n.reachable,
          ports: opsPorts,
        };
      });
      groups.push({
        moduleKey: "all (宿主管控)",
        role: "单进程公共管理端口",
        entries: hostEntries,
      });
    }
    return groups;
  }, [selectedMod, moduleState, isAllInOne, allInOneNodes]);

  const flowActive = (fromKey: string, toKey: string) => {
    const from = moduleState[fromKey];
    const to = moduleState[toKey];
    if (!from || !to) return false;
    return from.healthy + from.draining > 0 && to.healthy > 0 && !to.anyPaused;
  };

  const hasReportedPorts = nodes.some((n) => (n.info?.listeningPorts?.length ?? 0) > 0);

  return (
    <div className="rounded-xl border border-[#1f2633] bg-[#0f131b] p-4 space-y-4">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <div>
          <div className="text-sm font-medium text-white">集群拓扑与消息数据流</div>
          <div className="text-[11px] text-[#8b949e] mt-0.5">
            {isAllInOne
              ? `All-in-One 单进程联调模式（${allInOneNodes[0]?.nodeId} · Chronicle / injvm），点击模块筛选节点与端口`
              : `集群分布式模式（Consul 目录发现 ${nodes.length} 个实例），点击模块筛选多节点端口明细`}
          </div>
        </div>
        <div className="flex items-center gap-3 text-[11px] text-[#8b949e]">
          <span className="inline-flex items-center gap-1.5">
            <span className="w-2 h-2 rounded-full bg-emerald-400" />
            SERVING
          </span>
          <span className="inline-flex items-center gap-1.5">
            <span className="w-2 h-2 rounded-full bg-amber-400" />
            DRAINING / 暂停
          </span>
          <span className="inline-flex items-center gap-1.5">
            <span className="w-2 h-2 rounded-full bg-red-400" />
            不可达
          </span>
        </div>
      </div>

      <div className="w-full overflow-x-auto">
        <svg viewBox="0 0 972 440" className="w-full min-w-[780px] h-auto select-none">
          <defs>
            <marker
              id="arrow-blue"
              viewBox="0 0 10 10"
              refX="9"
              refY="5"
              markerWidth="6"
              markerHeight="6"
              orient="auto-start-reverse"
            >
              <path d="M 0 1.5 L 10 5 L 0 8.5 z" fill="#58a6ff" />
            </marker>
            <marker
              id="arrow-green"
              viewBox="0 0 10 10"
              refX="9"
              refY="5"
              markerWidth="6"
              markerHeight="6"
              orient="auto-start-reverse"
            >
              <path d="M 0 1.5 L 10 5 L 0 8.5 z" fill="#3fb950" />
            </marker>
            <marker
              id="arrow-amber"
              viewBox="0 0 10 10"
              refX="9"
              refY="5"
              markerWidth="6"
              markerHeight="6"
              orient="auto-start-reverse"
            >
              <path d="M 0 1.5 L 10 5 L 0 8.5 z" fill="#d29922" />
            </marker>
            <marker
              id="arrow-muted"
              viewBox="0 0 10 10"
              refX="9"
              refY="5"
              markerWidth="6"
              markerHeight="6"
              orient="auto-start-reverse"
            >
              <path d="M 0 1.5 L 10 5 L 0 8.5 z" fill="#484f58" />
            </marker>
          </defs>

          {/* All-in-one 外框 */}
          {isAllInOne && (
            <g>
              <rect
                x="184"
                y="6"
                width="774"
                height="426"
                rx="14"
                fill="#111722"
                fillOpacity="0.45"
                stroke="#26334a"
                strokeDasharray="6 4"
                strokeWidth="1.2"
              />
              <text
                x="944"
                y="22"
                textAnchor="end"
                fill="#6e7681"
                fontSize="10"
                fontFamily="monospace"
              >
                HOST: {allInOneNodes[0]?.nodeId} ({allInOneNodes[0]?.managementHost}:
                {allInOneNodes[0]?.managementPort})
              </text>
            </g>
          )}

          {/* Client 入口 */}
          <g>
            <rect
              x="12"
              y="148"
              width="124"
              height="104"
              rx="10"
              fill="#141a26"
              stroke="#2a3548"
              strokeWidth="1.2"
            />
            <text x="74" y="182" textAnchor="middle" fill="#e6edf3" fontSize="12.5" fontWeight="600">
              Clients
            </text>
            <text x="74" y="201" textAnchor="middle" fill="#8b949e" fontSize="10">
              Web / Desk / TUI
            </text>
            <text
              x="74"
              y="228"
              textAnchor="middle"
              fill="#58a6ff"
              fontSize="10"
              fontFamily="monospace"
            >
              {totalConnections} 连接 · {totalOnlineUsers} 在线
            </text>
          </g>

          {/* 存储底座 */}
          <g>
            <rect
              x="476"
              y="350"
              width="210"
              height="72"
              rx="10"
              fill="#121824"
              stroke="#263042"
              strokeWidth="1.2"
            />
            <text x="581" y="381" textAnchor="middle" fill="#c9d1d9" fontSize="12" fontWeight="600">
              PostgreSQL + Redis
            </text>
            <text x="581" y="401" textAnchor="middle" fill="#8b949e" fontSize="10">
              业务库 / 历史分区 / 路由与号段
            </text>
          </g>

          {/* ==================== 全部直线直角转弯连线 ==================== */}

          {/* Client -> postdesk（直角上折） */}
          <path
            d="M 136 180 H 164 V 80 H 200"
            fill="none"
            stroke={moduleState.postdesk?.healthy ? "#58a6ff" : "#484f58"}
            strokeWidth="1.6"
            strokeDasharray="5 4"
            strokeLinejoin="miter"
            className={moduleState.postdesk?.healthy ? "ops-flow-line" : ""}
            markerEnd={moduleState.postdesk?.healthy ? "url(#arrow-blue)" : "url(#arrow-muted)"}
          />
          <text x="176" y="72" textAnchor="middle" fill="#8b949e" fontSize="9.5" fontFamily="monospace">
            HTTP
          </text>

          {/* Client -> postoffice（直角下折） */}
          <path
            d="M 136 220 H 164 V 246 H 200"
            fill="none"
            stroke={moduleState.postoffice?.healthy ? "#3fb950" : "#484f58"}
            strokeWidth="1.8"
            strokeDasharray="6 4"
            strokeLinejoin="miter"
            className={moduleState.postoffice?.healthy ? "ops-flow-line" : ""}
            markerEnd={moduleState.postoffice?.healthy ? "url(#arrow-green)" : "url(#arrow-muted)"}
          />
          <text x="176" y="262" textAnchor="middle" fill="#8b949e" fontSize="9.5" fontFamily="monospace">
            TCP/WS
          </text>

          {/* postdesk -> postbook（水平直线） */}
          <path
            d="M 410 66 H 476"
            fill="none"
            stroke={flowActive("postdesk", "postbook") ? "#58a6ff" : "#484f58"}
            strokeWidth="1.4"
            strokeDasharray="4 4"
            className={flowActive("postdesk", "postbook") ? "ops-flow-line" : ""}
            markerEnd={flowActive("postdesk", "postbook") ? "url(#arrow-blue)" : "url(#arrow-muted)"}
          />
          <text x="443" y="58" textAnchor="middle" fill="#8b949e" fontSize="9" fontFamily="monospace">
            RPC
          </text>

          {/* postdesk -> postdepot（直角下折） */}
          <path
            d="M 410 98 H 443 V 140 H 476"
            fill="none"
            stroke={flowActive("postdesk", "postdepot") ? "#58a6ff" : "#484f58"}
            strokeWidth="1.4"
            strokeDasharray="4 4"
            strokeLinejoin="miter"
            className={flowActive("postdesk", "postdepot") ? "ops-flow-line" : ""}
            markerEnd={flowActive("postdesk", "postdepot") ? "url(#arrow-blue)" : "url(#arrow-muted)"}
          />

          {/* postoffice -> postmaster (INGRESS 水平直线) */}
          <path
            d="M 410 246 H 476"
            fill="none"
            stroke={flowActive("postoffice", "postmaster") ? "#58a6ff" : "#d29922"}
            strokeWidth="2"
            strokeDasharray="6 4"
            className={flowActive("postoffice", "postmaster") ? "ops-flow-line" : ""}
            markerEnd={flowActive("postoffice", "postmaster") ? "url(#arrow-blue)" : "url(#arrow-amber)"}
          />
          <text x="443" y="238" textAnchor="middle" fill="#8b949e" fontSize="9" fontFamily="monospace">
            INGRESS
          </text>

          {/* postmaster -> postman (DELIVERY 水平直线) */}
          <path
            d="M 686 246 H 748"
            fill="none"
            stroke={flowActive("postmaster", "postman") ? "#58a6ff" : "#d29922"}
            strokeWidth="2"
            strokeDasharray="6 4"
            className={flowActive("postmaster", "postman") ? "ops-flow-line" : ""}
            markerEnd={flowActive("postmaster", "postman") ? "url(#arrow-blue)" : "url(#arrow-amber)"}
          />
          <text x="717" y="238" textAnchor="middle" fill="#8b949e" fontSize="9" fontFamily="monospace">
            DELIVERY
          </text>

          {/* postmaster -> PG/Redis (HISTORY 垂直直线) */}
          <path
            d="M 581 300 V 350"
            fill="none"
            stroke={moduleState.postmaster?.healthy ? "#58a6ff" : "#484f58"}
            strokeWidth="1.6"
            strokeDasharray="5 4"
            className={moduleState.postmaster?.healthy ? "ops-flow-line" : ""}
            markerEnd={moduleState.postmaster?.healthy ? "url(#arrow-blue)" : "url(#arrow-muted)"}
          />
          <text x="615" y="341" textAnchor="middle" fill="#8b949e" fontSize="9" fontFamily="monospace">
            HISTORY
          </text>

          {/* postman -> postbox (OFFLINE 垂直直线) */}
          <path
            d="M 846 300 V 350"
            fill="none"
            stroke={flowActive("postman", "postbox") ? "#58a6ff" : "#484f58"}
            strokeWidth="1.6"
            strokeDasharray="5 4"
            className={flowActive("postman", "postbox") ? "ops-flow-line" : ""}
            markerEnd={flowActive("postman", "postbox") ? "url(#arrow-blue)" : "url(#arrow-muted)"}
          />
          <text x="883" y="330" textAnchor="middle" fill="#8b949e" fontSize="9" fontFamily="monospace">
            OFFLINE
          </text>

          {/* postman -> postoffice (:5149 在线直推，正交直角 U 形回路) */}
          <path
            d="M 792 300 V 324 H 305 V 300"
            fill="none"
            stroke={flowActive("postman", "postoffice") ? "#3fb950" : "#484f58"}
            strokeWidth="1.7"
            strokeDasharray="5 4"
            strokeLinejoin="miter"
            className={flowActive("postman", "postoffice") ? "ops-flow-line" : ""}
            markerEnd={flowActive("postman", "postoffice") ? "url(#arrow-green)" : "url(#arrow-muted)"}
          />
          <text x="386" y="340" textAnchor="middle" fill="#3fb950" fontSize="9.5" fontFamily="monospace">
            {directPushLabel}
          </text>

          {/* ==================== 7 个服务模块卡片 ==================== */}
          {MODULE_SPECS.map((spec) => {
            const st = moduleState[spec.key];
            const total = st?.instances.length ?? 0;
            const isSelected = selectedMod === spec.key;
            const hasWarning = (st?.draining ?? 0) > 0 || (st?.anyPaused ?? false);
            const isDead = total === 0 || (st?.healthy === 0 && st?.draining === 0);
            const borderColor = isSelected
              ? "#58a6ff"
              : isDead
                ? "#f85149"
                : hasWarning
                  ? "#d29922"
                  : "#238636";

            return (
              <g
                key={spec.key}
                className="cursor-pointer"
                onClick={() => {
                  setSelectedMod((prev) => (prev === spec.key ? null : spec.key));
                  onSelectModule?.(spec.key);
                }}
              >
                <rect
                  x={spec.x}
                  y={spec.y}
                  width={spec.w}
                  height={spec.h}
                  rx="10"
                  fill={isSelected ? "#162033" : "#131924"}
                  stroke={borderColor}
                  strokeWidth={isSelected ? "2" : "1.3"}
                />
                <text
                  x={spec.x + 12}
                  y={spec.y + 21}
                  fill="#ffffff"
                  fontSize="12"
                  fontWeight="600"
                  fontFamily="monospace"
                >
                  {spec.label}
                </text>
                {/* 实例计数 */}
                <text
                  x={spec.x + spec.w - 10}
                  y={spec.y + 21}
                  textAnchor="end"
                  fill={isDead ? "#f85149" : hasWarning ? "#e3b341" : "#3fb950"}
                  fontSize="10.5"
                  fontFamily="monospace"
                >
                  {isAllInOne ? "内置" : `${st?.healthy ?? 0}/${total}`}
                </text>
                <text x={spec.x + 12} y={spec.y + 38} fill="#8b949e" fontSize="10">
                  {spec.role}
                </text>

                {/* 中间指标行（高卡片展示连接或在途数） */}
                {spec.key === "postoffice" && (
                  <text
                    x={spec.x + 12}
                    y={spec.y + 57}
                    fill="#58a6ff"
                    fontSize="10"
                    fontFamily="monospace"
                  >
                    连接 {totalConnections} · 在线 {totalOnlineUsers}
                  </text>
                )}
                {spec.listenerPrefix && spec.h >= 90 && (
                  <text
                    x={spec.x + 12}
                    y={spec.y + 57}
                    fill={st?.anyPaused ? "#e3b341" : "#8b949e"}
                    fontSize="10"
                    fontFamily="monospace"
                  >
                    {st?.anyPaused ? "消费已暂停" : `在途 ${st?.inFlight ?? 0}`}
                  </text>
                )}

                {/* 底部端口摘要条 */}
                <line
                  x1={spec.x + 10}
                  y1={spec.y + spec.h - 24}
                  x2={spec.x + spec.w - 10}
                  y2={spec.y + spec.h - 24}
                  stroke="#1f2633"
                  strokeWidth="1"
                />
                <text
                  x={spec.x + 12}
                  y={spec.y + spec.h - 9}
                  fill="#79c0ff"
                  fontSize="9"
                  fontFamily="monospace"
                >
                  {st?.portSummary}
                </text>

                {/* 多节点状态圆点阵列 */}
                {!isAllInOne && total > 1 && (
                  <g>
                    {st.instances.slice(0, 6).map((inst, idx) => {
                      const dotColor = !inst.reachable
                        ? "#f85149"
                        : inst.info?.lifecycleState === "DRAINING"
                          ? "#d29922"
                          : "#3fb950";
                      return (
                        <circle
                          key={inst.nodeId}
                          cx={spec.x + spec.w - 12 - idx * 9}
                          cy={spec.y + 53}
                          r="3"
                          fill={dotColor}
                        />
                      );
                    })}
                  </g>
                )}
              </g>
            );
          })}
        </svg>
      </div>

      {/* 服务与多节点监听端口明细 */}
      <div className="rounded-lg border border-[#1f2633] bg-[#0c1017] p-3.5 space-y-3">
        <div className="flex flex-wrap items-center justify-between gap-2">
          <div className="flex items-center gap-2">
            <span className="text-xs font-medium text-[#e6edf3]">
              {selectedMod ? `${selectedMod} 节点与监听端口` : "各服务监听端口与功能（多节点按实例分列）"}
            </span>
            {!hasReportedPorts && nodes.length > 0 && (
              <span className="text-[11px] text-amber-300/90">
                重启服务端后将自动上报全量业务端口（TCP/WS/HTTP/Dubbo）
              </span>
            )}
          </div>
          {selectedMod && (
            <button
              type="button"
              onClick={() => setSelectedMod(null)}
              className="text-[11px] text-[#58a6ff] hover:underline bg-transparent border-0 cursor-pointer"
            >
              显示全部服务
            </button>
          )}
        </div>

        {portOverviewGroups.length === 0 ? (
          <div className="text-xs text-[#8b949e]">当前无已上报监听端口</div>
        ) : (
          <div className="grid grid-cols-1 lg:grid-cols-2 gap-2.5">
            {portOverviewGroups.map((group) => (
              <div
                key={group.moduleKey}
                className="rounded-lg border border-[#1a2230] bg-[#111622] px-3 py-2.5 space-y-2"
              >
                <div className="flex items-center justify-between gap-2">
                  <span className="font-mono text-xs font-semibold text-white">{group.moduleKey}</span>
                  <span className="text-[11px] text-[#8b949e]">{group.role}</span>
                </div>

                <div className="space-y-1.5">
                  {group.entries.map((entry) => (
                    <div
                      key={`${group.moduleKey}:${entry.nodeId}`}
                      className="flex flex-wrap items-center justify-between gap-2 text-[11px] pt-1 border-t border-[#19202e] first:border-0 first:pt-0"
                    >
                      <div className="inline-flex items-center gap-1.5 min-w-0">
                        <span
                          className={`w-1.5 h-1.5 rounded-full shrink-0 ${
                            !entry.reachable
                              ? "bg-red-400"
                              : entry.lifecycleState === "DRAINING"
                                ? "bg-amber-400"
                                : "bg-emerald-400"
                          }`}
                        />
                        <span className="font-mono text-[#c9d1d9] truncate">{entry.nodeId}</span>
                        <span className="font-mono text-[#6e7681]">({entry.host})</span>
                      </div>
                      <div className="flex flex-wrap items-center gap-1.5">
                        {entry.ports.length === 0 ? (
                          <span className="font-mono text-[#6e7681]">无外部端口</span>
                        ) : (
                          entry.ports.map((p) => (
                            <span
                              key={`${entry.nodeId}:${p.protocol}:${p.port}`}
                              className={`inline-flex items-center gap-1 px-1.5 py-0.5 rounded border font-mono text-[10.5px] ${protocolBadgeClass(
                                p.protocol,
                              )}`}
                            >
                              <span className="font-semibold">:{p.port}</span>
                              <span className="opacity-80">{p.protocol}</span>
                              <span className="font-sans text-[#c9d1d9] opacity-90">{p.purpose}</span>
                            </span>
                          ))
                        )}
                      </div>
                    </div>
                  ))}
                </div>
              </div>
            ))}
          </div>
        )}
      </div>
    </div>
  );
}
