import type { OpsConnectionDistribution } from "../api";

const PALETTE = ["#58a6ff", "#3fb950", "#d29922", "#f778ba", "#a371f7", "#39c5cf"];

export function ConnectionCharts({ data }: { data: OpsConnectionDistribution }) {
  const platformEntries = Object.entries(data.byPlatform).sort((a, b) => b[1] - a[1]);
  const transportEntries = Object.entries(data.byTransport).sort((a, b) => b[1] - a[1]);
  const platformTotal = platformEntries.reduce((sum, [, v]) => sum + v, 0);
  const transportTotal = transportEntries.reduce((sum, [, v]) => sum + v, 0);
  const maxNodeConn = Math.max(1, ...data.nodes.map((n) => n.totalConnections));

  // 构建 SVG 环形图切片
  const radius = 44;
  const circumference = 2 * Math.PI * radius;
  let offsetAcc = 0;
  const donutSegments = platformEntries.map(([label, count], idx) => {
    const ratio = platformTotal > 0 ? count / platformTotal : 0;
    const dash = ratio * circumference;
    const segment = {
      label,
      count,
      ratio,
      color: PALETTE[idx % PALETTE.length],
      dashArray: `${dash} ${circumference - dash}`,
      dashOffset: -offsetAcc,
    };
    offsetAcc += dash;
    return segment;
  });

  return (
    <div className="space-y-4">
      <div className="grid grid-cols-1 lg:grid-cols-2 gap-4">
        {/* 平台分布环形图 + 水平进度条 */}
        <div className="rounded-xl border border-[#1f2633] bg-[#0f131b] p-4">
          <div className="text-sm font-medium text-white mb-4">按客户端平台分布</div>
          {platformEntries.length === 0 ? (
            <div className="text-xs text-[#8b949e] py-8 text-center">当前无活跃长连接</div>
          ) : (
            <div className="flex flex-col sm:flex-row items-center gap-6">
              <div className="relative w-28 h-28 shrink-0">
                <svg viewBox="0 0 112 112" className="w-full h-full -rotate-90">
                  <circle
                    cx="56"
                    cy="56"
                    r={radius}
                    fill="none"
                    stroke="#1c2331"
                    strokeWidth="12"
                  />
                  {donutSegments.map((seg) => (
                    <circle
                      key={seg.label}
                      cx="56"
                      cy="56"
                      r={radius}
                      fill="none"
                      stroke={seg.color}
                      strokeWidth="12"
                      strokeDasharray={seg.dashArray}
                      strokeDashoffset={seg.dashOffset}
                    />
                  ))}
                </svg>
                <div className="absolute inset-0 flex flex-col items-center justify-center">
                  <div className="text-base font-mono font-semibold text-white">{platformTotal}</div>
                  <div className="text-[10px] text-[#8b949e]">总连接</div>
                </div>
              </div>

              <div className="flex-1 w-full space-y-2.5">
                {donutSegments.map((seg) => (
                  <div key={seg.label} className="space-y-1">
                    <div className="flex items-center justify-between text-xs">
                      <span className="inline-flex items-center gap-2 text-[#c9d1d9]">
                        <span
                          className="w-2.5 h-2.5 rounded-sm shrink-0"
                          style={{ background: seg.color }}
                        />
                        {seg.label}
                      </span>
                      <span className="font-mono text-white">
                        {seg.count}{" "}
                        <span className="text-[#8b949e] text-[11px]">
                          ({Math.round(seg.ratio * 100)}%)
                        </span>
                      </span>
                    </div>
                    <div className="h-1.5 rounded-full bg-[#1a2130] overflow-hidden">
                      <div
                        className="h-full rounded-full"
                        style={{ width: `${Math.max(4, seg.ratio * 100)}%`, background: seg.color }}
                      />
                    </div>
                  </div>
                ))}
              </div>
            </div>
          )}
        </div>

        {/* 传输协议双段对比条 + 指标 */}
        <div className="rounded-xl border border-[#1f2633] bg-[#0f131b] p-4 flex flex-col justify-between">
          <div>
            <div className="text-sm font-medium text-white mb-4">按传输协议分布（TCP / WebSocket）</div>
            {transportEntries.length === 0 ? (
              <div className="text-xs text-[#8b949e] py-8 text-center">当前无活跃长连接</div>
            ) : (
              <div className="space-y-4">
                <div className="h-3 rounded-full bg-[#1a2130] overflow-hidden flex">
                  {transportEntries.map(([label, count], idx) => {
                    const pct = transportTotal > 0 ? (count / transportTotal) * 100 : 0;
                    return (
                      <div
                        key={label}
                        style={{
                          width: `${pct}%`,
                          background: idx === 0 ? "#58a6ff" : "#3fb950",
                        }}
                        title={`${label}: ${count}`}
                      />
                    );
                  })}
                </div>
                <div className="space-y-2">
                  {transportEntries.map(([label, count], idx) => {
                    const pct = transportTotal > 0 ? Math.round((count / transportTotal) * 100) : 0;
                    return (
                      <div
                        key={label}
                        className="flex items-center justify-between text-xs px-3 py-2 rounded-lg bg-[#121722] border border-[#1f2633]"
                      >
                        <span className="inline-flex items-center gap-2 uppercase text-[#c9d1d9]">
                          <span
                            className="w-2.5 h-2.5 rounded-full"
                            style={{ background: idx === 0 ? "#58a6ff" : "#3fb950" }}
                          />
                          {label}
                        </span>
                        <span className="font-mono font-semibold text-white">
                          {count} <span className="text-[#8b949e] font-normal">({pct}%)</span>
                        </span>
                      </div>
                    );
                  })}
                </div>
              </div>
            )}
          </div>
          <div className="mt-4 pt-3 border-t border-[#1f2633] flex items-center justify-between text-xs text-[#8b949e]">
            <span>去重在线用户数</span>
            <span className="font-mono font-semibold text-white">{data.totalOnlineUsers}</span>
          </div>
        </div>
      </div>

      {/* 各网关节点负载对比 */}
      {data.nodes.length > 0 && (
        <div className="rounded-xl border border-[#1f2633] bg-[#0f131b] p-4 space-y-3">
          <div className="text-sm font-medium text-white">各网关节点连接负载</div>
          <div className="space-y-2.5">
            {data.nodes.map((node) => {
              const widthPct = Math.max(4, Math.round((node.totalConnections / maxNodeConn) * 100));
              return (
                <div key={node.nodeId} className="space-y-1">
                  <div className="flex items-center justify-between text-xs">
                    <span className="font-mono text-white">{node.nodeId}</span>
                    <span className="font-mono text-[#8b949e]">
                      {node.totalConnections} 连接 · {node.onlineUsers} 在线用户
                    </span>
                  </div>
                  <div className="h-2 rounded-full bg-[#1a2130] overflow-hidden">
                    <div
                      className="h-full rounded-full bg-[#58a6ff]"
                      style={{ width: `${widthPct}%` }}
                    />
                  </div>
                </div>
              );
            })}
          </div>
        </div>
      )}
    </div>
  );
}
