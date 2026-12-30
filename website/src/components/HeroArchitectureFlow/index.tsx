import React, { useState } from 'react';
import clsx from 'clsx';
import useBaseUrl from '@docusaurus/useBaseUrl';
import { useHistory } from '@docusaurus/router';
import Translate, { translate } from '@docusaurus/Translate';
import styles from './styles.module.css';

type FlowKind = 'ingress' | 'direct' | 'offline' | 'control';

type NodeId =
  | 'clients'
  | 'postoffice'
  | 'control'
  | 'postmaster'
  | 'storage'
  | 'fanout'
  | 'postman';

interface FlowTone {
  stroke: string;
  pillBg: string;
  pillBorder: string;
  pillText: string;
  markerId: string;
}

const FLOW_TONES: Record<FlowKind, FlowTone> = {
  ingress: {
    stroke: '#60a5fa',
    pillBg: 'rgba(59, 130, 246, 0.16)',
    pillBorder: 'rgba(96, 165, 250, 0.42)',
    pillText: '#93c5fd',
    markerId: 'hero-arrow-ingress',
  },
  direct: {
    stroke: '#34d399',
    pillBg: 'rgba(16, 185, 129, 0.16)',
    pillBorder: 'rgba(52, 211, 153, 0.45)',
    pillText: '#6ee7b7',
    markerId: 'hero-arrow-direct',
  },
  offline: {
    stroke: '#fbbf24',
    pillBg: 'rgba(245, 158, 11, 0.16)',
    pillBorder: 'rgba(251, 191, 36, 0.45)',
    pillText: '#fcd34d',
    markerId: 'hero-arrow-offline',
  },
  control: {
    stroke: '#a78bfa',
    pillBg: 'rgba(139, 92, 246, 0.16)',
    pillBorder: 'rgba(167, 139, 250, 0.42)',
    pillText: '#c4b5fd',
    markerId: 'hero-arrow-control',
  },
};

interface ArchNode {
  id: NodeId;
  title: string;
  descId: string;
  desc: string;
  tag: string;
  tagWidth: number;
  tone: FlowKind;
  x: number;
  y: number;
  w: number;
  h: number;
  to: string;
}

interface ArchEdge {
  id: string;
  from: NodeId;
  to: NodeId;
  kind: FlowKind;
  d: string;
  startPort: [number, number];
  endPort: [number, number];
  packetDash: string;
  delay: string;
  label?: {
    text: string;
    x: number;
    y: number;
    w: number;
  };
}

/* 624x422 平面无交叉拓扑：左侧为实时消息主干与内网直推回流轨，右侧为控制面、存储与离线推送 */
const NODES: ArchNode[] = [
  {
    id: 'clients',
    title: 'Clients',
    descId: 'home.hero.flow.clients',
    desc: 'CheeseWeb · CheeseDesk · CheeseBox · Go SDK',
    tag: 'PROTOBUF',
    tagWidth: 58,
    tone: 'ingress',
    x: 124,
    y: 14,
    w: 428,
    h: 52,
    to: '/docs/applications/overview',
  },
  {
    id: 'postoffice',
    title: 'postoffice',
    descId: 'home.hero.pipeline.postoffice',
    desc: '长连接接入 · HS256 鉴权 · 在线路由',
    tag: 'GATEWAY',
    tagWidth: 52,
    tone: 'ingress',
    x: 68,
    y: 112,
    w: 232,
    h: 66,
    to: '/docs/server/postoffice',
  },
  {
    id: 'control',
    title: 'Control plane',
    descId: 'home.hero.pipeline.control',
    desc: 'postdesk · postbook · postdepot',
    tag: 'HTTP',
    tagWidth: 36,
    tone: 'control',
    x: 376,
    y: 112,
    w: 232,
    h: 66,
    to: '/docs/server/overview',
  },
  {
    id: 'postmaster',
    title: 'postmaster',
    descId: 'home.hero.pipeline.postmaster',
    desc: '事务定序 · 批量提交 · 在线直推',
    tag: 'CORE',
    tagWidth: 40,
    tone: 'ingress',
    x: 68,
    y: 226,
    w: 232,
    h: 66,
    to: '/docs/server/postmaster',
  },
  {
    id: 'storage',
    title: 'PostgreSQL · Redis',
    descId: 'home.hero.flow.storage',
    desc: '消息历史 · 会话水位 · 在线路由',
    tag: 'STATE',
    tagWidth: 44,
    tone: 'control',
    x: 376,
    y: 226,
    w: 232,
    h: 66,
    to: '/docs/server/storage',
  },
  {
    id: 'fanout',
    title: 'group-fanout',
    descId: 'home.hero.pipeline.fanout',
    desc: '普通群成员页 · postmaster 消费',
    tag: 'QUEUE',
    tagWidth: 46,
    tone: 'ingress',
    x: 68,
    y: 340,
    w: 232,
    h: 66,
    to: '/docs/server/postmaster',
  },
  {
    id: 'postman',
    title: 'postman',
    descId: 'home.hero.pipeline.postman',
    desc: '零 DB 推送 · APNs / FCM / OEM',
    tag: 'OFFLINE',
    tagWidth: 50,
    tone: 'offline',
    x: 376,
    y: 340,
    w: 232,
    h: 66,
    to: '/docs/server/postman',
  },
];

const EDGES: ArchEdge[] = [
  {
    id: 'clients-postoffice',
    from: 'clients',
    to: 'postoffice',
    kind: 'ingress',
    d: 'M 170 66 L 170 105',
    startPort: [170, 66],
    endPort: [170, 112],
    packetDash: '26 110',
    delay: '0s',
    label: { text: 'TCP / WS', x: 248, y: 89, w: 58 },
  },
  {
    id: 'postoffice-clients',
    from: 'postoffice',
    to: 'clients',
    kind: 'direct',
    d: 'M 198 112 L 198 73',
    startPort: [198, 112],
    endPort: [198, 66],
    packetDash: '26 110',
    delay: '1.75s',
  },
  {
    id: 'clients-control',
    from: 'clients',
    to: 'control',
    kind: 'control',
    d: 'M 492 66 L 492 105',
    startPort: [492, 66],
    endPort: [492, 112],
    packetDash: '26 110',
    delay: '0.3s',
    label: { text: 'HTTP / JSON', x: 434, y: 89, w: 72 },
  },
  {
    id: 'postoffice-postmaster',
    from: 'postoffice',
    to: 'postmaster',
    kind: 'ingress',
    d: 'M 184 178 L 184 219',
    startPort: [184, 178],
    endPort: [184, 226],
    packetDash: '24 110',
    delay: '0.45s',
    label: { text: 'ingress', x: 230, y: 202, w: 56 },
  },
  {
    id: 'control-storage',
    from: 'control',
    to: 'storage',
    kind: 'control',
    d: 'M 492 178 L 492 219',
    startPort: [492, 178],
    endPort: [492, 226],
    packetDash: '24 110',
    delay: '0.9s',
    label: { text: 'SYNC / DB', x: 440, y: 202, w: 62 },
  },
  {
    id: 'postmaster-storage',
    from: 'postmaster',
    to: 'storage',
    kind: 'control',
    d: 'M 300 259 L 369 259',
    startPort: [300, 259],
    endPort: [376, 259],
    packetDash: '20 110',
    delay: '0.9s',
    label: { text: 'SEQ / DB', x: 338, y: 243, w: 54 },
  },
  {
    id: 'postmaster-fanout',
    from: 'postmaster',
    to: 'fanout',
    kind: 'ingress',
    d: 'M 132 292 L 132 333',
    startPort: [132, 292],
    endPort: [132, 340],
    packetDash: '24 110',
    delay: '0.95s',
  },
  {
    id: 'fanout-postmaster',
    from: 'fanout',
    to: 'postmaster',
    kind: 'ingress',
    d: 'M 160 340 L 160 299',
    startPort: [160, 340],
    endPort: [160, 292],
    packetDash: '24 110',
    delay: '1.2s',
  },
  {
    id: 'postmaster-postoffice',
    from: 'postmaster',
    to: 'postoffice',
    kind: 'direct',
    d: 'M 68 259 L 42 259 Q 30 259 30 247 L 30 157 Q 30 145 42 145 L 61 145',
    startPort: [68, 259],
    endPort: [68, 145],
    packetDash: '11 110',
    delay: '1.35s',
    label: { text: 'DIRECT', x: 30, y: 202, w: 46 },
  },
  {
    id: 'postmaster-postman',
    from: 'postmaster',
    to: 'postman',
    kind: 'offline',
    d: 'M 250 292 V 304 Q 250 316 262 316 H 480 Q 492 316 492 328 V 333',
    startPort: [250, 292],
    endPort: [492, 340],
    packetDash: '20 110',
    delay: '1.35s',
    label: { text: 'offlinepush', x: 371, y: 316, w: 78 },
  },
];

function NodeCardItem({
  node,
  activeNode,
  onHover,
}: {
  node: ArchNode;
  activeNode: NodeId | null;
  onHover: (id: NodeId | null) => void;
}): React.JSX.Element {
  const history = useHistory();
  const href = useBaseUrl(node.to);
  const tone = FLOW_TONES[node.tone];
  const isSelected = activeNode === node.id;
  const isConnected =
    activeNode !== null &&
    (isSelected ||
      EDGES.some(
        (edge) =>
          (edge.from === activeNode && edge.to === node.id) ||
          (edge.to === activeNode && edge.from === node.id),
      ));
  const isDimmed = activeNode !== null && !isConnected;
  const desc = translate({ id: node.descId, message: node.desc });
  const isClients = node.id === 'clients';

  return (
    <a
      href={href}
      className={clsx(styles.nodeLink, isSelected && styles.nodeSelected)}
      aria-label={`${node.title} — ${desc}`}
      onClick={(e) => {
        if (!e.metaKey && !e.ctrlKey && !e.shiftKey && !e.altKey) {
          e.preventDefault();
          history.push(href);
        }
      }}
      onMouseEnter={() => onHover(node.id)}
      onMouseLeave={() => onHover(null)}
      onFocus={() => onHover(node.id)}
      onBlur={() => onHover(null)}>
      <g className={clsx(styles.nodeGroup, isDimmed && styles.nodeDimmed)}>
        <rect
          x={node.x}
          y={node.y}
          width={node.w}
          height={node.h}
          rx={11}
          className={styles.nodeCard}
          style={
            isSelected
              ? {
                  stroke: tone.stroke,
                  filter: `drop-shadow(0 0 10px ${tone.pillBg})`,
                }
              : undefined
          }
        />

        {/* 左侧状态指示灯 */}
        <circle
          cx={node.x + 16}
          cy={node.y + (isClients ? 20 : 23)}
          r={3.2}
          fill={tone.stroke}
        />

        {/* 服务标题 */}
        <text
          x={node.x + 26}
          y={node.y + (isClients ? 24 : 27)}
          className={styles.nodeTitle}>
          {node.title}
        </text>

        {/* 右上角角色徽章 */}
        <rect
          x={node.x + node.w - node.tagWidth - 11}
          y={node.y + (isClients ? 11 : 14)}
          width={node.tagWidth}
          height={17}
          rx={8.5}
          fill={tone.pillBg}
          stroke={tone.pillBorder}
          strokeWidth={0.8}
        />
        <text
          x={node.x + node.w - node.tagWidth / 2 - 11}
          y={node.y + (isClients ? 19.5 : 22.5)}
          fill={tone.pillText}
          className={styles.nodeTagText}>
          {node.tag}
        </text>

        {/* 职责说明 */}
        <text
          x={node.x + 14}
          y={node.y + (isClients ? 41 : 49)}
          className={styles.nodeDesc}>
          {desc}
        </text>
      </g>
    </a>
  );
}

/**
 * 首页 Hero 右侧交互式数据流架构组件：展示实时上行、定序落库、内网直推回流、离线推送与控制面五类路径。
 */
export default function HeroArchitectureFlow(): React.JSX.Element {
  const [activeNode, setActiveNode] = useState<NodeId | null>(null);

  return (
    <div
      className={styles.frame}
      aria-label={translate({
        id: 'home.hero.flow.ariaLabel',
        message: 'CheeseIM 实时数据流架构图',
      })}>
      <div className={styles.header}>
        <span className={styles.headerTitle}>
          <span className={styles.liveDot} aria-hidden="true" />
          <Translate id="home.hero.pipeline.wire">message_protocol.proto · 二进制帧</Translate>
        </span>
        <span className={styles.headerPorts}>TCP · WS Binary</span>
      </div>

      <div className={styles.canvasWrap}>
        <svg
          className={styles.svg}
          viewBox="0 0 624 422"
          role="img"
          aria-label={translate({
            id: 'home.hero.flow.ariaLabel',
            message: 'CheeseIM 实时数据流架构图',
          })}>
          <defs>
            <pattern id="hero-flow-grid" width="20" height="20" patternUnits="userSpaceOnUse">
              <circle cx="10" cy="10" r="0.85" fill="rgba(148, 163, 184, 0.16)" />
            </pattern>

            <linearGradient id="hero-node-bg" x1="0" y1="0" x2="0" y2="1">
              <stop offset="0%" stopColor="rgba(30, 41, 59, 0.88)" />
              <stop offset="100%" stopColor="rgba(15, 23, 42, 0.92)" />
            </linearGradient>

            <linearGradient id="hero-node-bg-hover" x1="0" y1="0" x2="0" y2="1">
              <stop offset="0%" stopColor="rgba(37, 52, 78, 0.95)" />
              <stop offset="100%" stopColor="rgba(19, 30, 50, 0.96)" />
            </linearGradient>

            <filter id="hero-flow-glow" x="-30%" y="-30%" width="160%" height="160%">
              <feGaussianBlur stdDeviation="2.2" result="blur" />
              <feMerge>
                <feMergeNode in="blur" />
                <feMergeNode in="SourceGraphic" />
              </feMerge>
            </filter>

            {(Object.keys(FLOW_TONES) as FlowKind[]).map((kind) => {
              const tone = FLOW_TONES[kind];
              return (
                <marker
                  key={kind}
                  id={tone.markerId}
                  viewBox="0 0 8 8"
                  refX="6.2"
                  refY="4"
                  markerWidth="6.5"
                  markerHeight="6.5"
                  orient="auto-start-reverse">
                  <path d="M 0.8 1.2 L 7 4 L 0.8 6.8 z" fill={tone.stroke} />
                </marker>
              );
            })}
          </defs>

          <rect x="0" y="0" width="624" height="422" fill="url(#hero-flow-grid)" />

          {/* 数据流连线层（轨道 + 流动虚线 + 光斑脉冲） */}
          <g>
            {EDGES.map((edge) => {
              const tone = FLOW_TONES[edge.kind];
              const isRelated =
                activeNode !== null && (edge.from === activeNode || edge.to === activeNode);
              const isDimmed = activeNode !== null && !isRelated;

              return (
                <g
                  key={edge.id}
                  className={clsx(
                    styles.edgeGroup,
                    isRelated && styles.edgeActive,
                    isDimmed && styles.edgeDimmed,
                  )}>
                  <path d={edge.d} stroke={tone.stroke} className={styles.edgeTrack} />
                  <path
                    d={edge.d}
                    stroke={tone.stroke}
                    markerEnd={`url(#${tone.markerId})`}
                    className={styles.edgeDash}
                  />
                  <path
                    d={edge.d}
                    pathLength={100}
                    stroke={tone.stroke}
                    strokeDasharray={edge.packetDash}
                    filter="url(#hero-flow-glow)"
                    className={styles.edgePacket}
                    style={{ animationDelay: edge.delay }}
                  />
                  <circle cx={edge.startPort[0]} cy={edge.startPort[1]} r={2.4} fill={tone.stroke} />
                  <circle cx={edge.endPort[0]} cy={edge.endPort[1]} r={2.4} fill={tone.stroke} />

                  {edge.label ? (
                    <g>
                      <rect
                        x={edge.label.x - edge.label.w / 2}
                        y={edge.label.y - 8.5}
                        width={edge.label.w}
                        height={17}
                        rx={8.5}
                        stroke={tone.pillBorder}
                        className={styles.edgeLabelRect}
                      />
                      <text
                        x={edge.label.x}
                        y={edge.label.y}
                        fill={tone.pillText}
                        className={styles.edgeLabelText}>
                        {edge.label.text}
                      </text>
                    </g>
                  ) : null}
                </g>
              );
            })}
          </g>

          {/* 可交互服务节点卡片层 */}
          <g>
            {NODES.map((node) => (
              <NodeCardItem
                key={node.id}
                node={node}
                activeNode={activeNode}
                onHover={setActiveNode}
              />
            ))}
          </g>
        </svg>
      </div>

      <div className={styles.legend}>
        <span className={styles.legendItem}>
          <span
            className={styles.legendLine}
            style={{
              backgroundImage:
                'repeating-linear-gradient(90deg, #60a5fa 0 6px, transparent 6px 10px)',
            }}
          />
          <Translate id="home.hero.flow.legend.ingress">上行与定序</Translate>
        </span>
        <span className={styles.legendItem}>
          <span
            className={styles.legendLine}
            style={{
              backgroundImage:
                'repeating-linear-gradient(90deg, #34d399 0 6px, transparent 6px 10px)',
            }}
          />
          <Translate id="home.hero.flow.legend.direct">内网在线直推</Translate>
        </span>
        <span className={styles.legendItem}>
          <span
            className={styles.legendLine}
            style={{
              backgroundImage:
                'repeating-linear-gradient(90deg, #fbbf24 0 6px, transparent 6px 10px)',
            }}
          />
          <Translate id="home.hero.flow.legend.offline">离线推送</Translate>
        </span>
        <span className={styles.legendItem}>
          <span
            className={styles.legendLine}
            style={{
              backgroundImage:
                'repeating-linear-gradient(90deg, #a78bfa 0 6px, transparent 6px 10px)',
            }}
          />
          <Translate id="home.hero.flow.legend.control">控制面与存储</Translate>
        </span>
      </div>
    </div>
  );
}
