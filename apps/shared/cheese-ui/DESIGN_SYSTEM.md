# `@cheeseim/ui` 跨端设计系统规范

> 适用端：`apps/CheeseWeb`（Web 端）、`apps/CheeseDesk/frontend`（macOS / Windows / Linux 全平台 Wails v3 桌面端），以及复用 `./tokens.css` 与 `./primitives` 的其它前端应用。

## 1. 设计目标与视觉主题

`@cheeseim/ui` 采用两套语义令牌主题（**默认 `dark` 碳黑琥珀**），覆盖明/暗及跟随系统模式，核心令牌独立维护于 `src/styles/tokens.css`：

| 主题模式 | 主题名 | 主画布 (`--bg-canvas`) | 侧栏 (`--bg-sidebar`) | 表面 (`--bg-surface`) | 主强调色 (`--accent`) |
| --- | --- | --- | --- | --- | --- |
| Dark (`data-theme="dark"`, 默认) | Obsidian Amber | `#0c0c10` | `#0a0a0d` | `#14141a` | `#f5b800` |
| Light (`data-theme="light"`) | Warm Amber | `#ffffff` | `#f5f6f8` | `#eceff3` | `#f5b800` |

选中态、气泡与高光令牌：
- 列表/菜单/搜索高亮选中：`--selection-bg` + `1px solid var(--selection-border)` + `--selection-ink`（Cheese Amber 透底与琥珀描边）
- 己方消息气泡：半透明 Cheese Amber `--bg-bubble-out` + `1px solid var(--bg-bubble-out-border)` + `--ink-bubble-out`（暗色 `#fefce8`，浅色 `#1c1917`）
- 主按钮与强调前景：`--ink-on-accent: #181404`
- 浮层与按钮微高光：`--rim-highlight`（顶部 1px 内高光线）与 `--shadow-primary-btn`

语义状态色：
- 消息已读（双勾）：`--status-read`（暗色 `#f5b800` / 浅色 `#b45309`）
- 成功/在线：`--status-ok`（`#15803d` / `#34d399`）
- 警告/重连/勿扰：`--status-warn`（`#b45309` / `#fbbf24`）
- 危险/失败/未读：`--status-danger`（`#b91c1c` / `#f87171`）

## 2. 跨端壳层边界

所有业务视图组件、令牌、图标尺寸与交互规则在 `@cheeseim/ui` 中保持一致，仅在宿主壳层保留平台差异：

| 维度 | `CheeseWeb`（Web 端） | `CheeseDesk/frontend`（全平台桌面端） |
| --- | --- | --- |
| 窗口容器 | 居中悬浮舞台 `.web-stage` + `.web-app-shell`（圆角 16px、自适应壁纸留白） | 满屏桌面容器 `.desk-shell`（`100vw × 100vh`，原生 OS 窗口边框与标题栏） |
| 舞台扩展 | `StageBackdrop`（照片/动态光学/纯色壁纸）+ `DynamicIslandPill` 顶栏状态岛 | 无舞台壁纸；支持 `#/popout/:convId` 独立会话小窗与系统托盘/红点角标 |
| 连接参数 | HTTP API + WebSocket + S2S Secret | HTTP API + TCP Gateway（Go Core） |
| 全文搜索 | IndexedDB 本地消息缓存检索 | Go Core SQLite FTS5 全文检索 |
| 设置扩展 | 外观分区挂载舞台壁纸选择器 | 聊天与通知分区挂载「系统通知横幅」与「关闭主窗释放界面内存」开关 |

## 3. 空间布局与网格

主工作区采用固定四栏骨架：

```
[ NavRail 56px ] [ List/Directory 300px ] [ Main Canvas flex-1 ] [ Inspector 304px (可选) ]
```

- **NavRail（56px）**：用户头像与连接指示点、消息会话（含未读角标）、通讯录（含待处理好友申请角标）、快速检索、主题切换、设置。
- **次级栏（300px）**：会话列表（全部/未读/群聊筛选 + 新建群聊）、通讯录目录（好友/群聊/申请/黑名单 + 添加好友）、设置栏目目录，三者严格同宽对齐。
- **主画布（flex-1）**：虚拟化消息时间轴（`@tanstack/react-virtual`）+ 两层一体圆角输入盒 `ChatComposer`（上层 1.5px 线框工具栏，下层输入框 + 右下角半透明 Cheese Amber 发送按钮）；3 分钟内同发送方连续消息自动分组折叠元信息与气泡圆角；支持代码、Commit、Diff、PR/Issue、CI 与声明式 Bot 卡片的只读跨端渲染（`utils/devCards.ts`）。
- **右抽屉（304px）**：双页签 `ConversationInspector`（`概览` | `设置`）。`概览` 展示对象头部、群聊管理（含独立的「群机器人」分区与群成员管理）及本地已加载资源统计；`设置` 展示置顶开关、通知策略、2×2 同步水位网格及拉黑/删除危险操作。

## 4. 字体与动效约束

- 正文字体：`Plus Jakarta Sans`, `PingFang SC`, `Hiragino Sans GB`, `Microsoft YaHei`, sans-serif
- 等宽数字：`.font-mono-tabular`（`JetBrains Mono`, `tabular-nums`），用于时间戳、未读数、ID 与诊断指标
- 登录品牌字标：`.brand-wordmark`（`Instrument Serif`, Georgia, serif）
- 无障碍与减弱动效：完整响应 `@media (prefers-reduced-motion: reduce)`；交互控件提供显式 `:focus-visible` 焦点环。

## 5. 目录结构与导出契约

```
apps/shared/cheese-ui/
├── package.json              # 包名 @cheeseim/ui，导出 . / ./tokens.css / ./styles.css / ./primitives / ./types / ./utils
├── DESIGN_SYSTEM.md          # 本文档
└── src/
    ├── index.ts              # 统一业务组件导出入口
    ├── primitives/           # 零 SDK / 零 Store / 零 Tailwind 依赖的纯展示原语与令牌常量
    ├── styles/
    │   ├── tokens.css        # Obsidian Amber / Warm Amber CSS 变量单一事实来源
    │   └── theme.css         # @import "./tokens.css" + 共享组件样式层
    ├── types/im.ts           # 协议枚举、ViewModel、IMUIStore 与 IMPlatformConfig 契约
    ├── utils/format.ts       # 主题解析、时间/字节格式化、头像色板与会话辅助函数
    ├── context/IMStoreContext.tsx  # IMStoreProvider / useIMStore / useIMPlatform
    └── components/           # 全部共享业务视图与基础 UI 组件
```

宿主侧使用 Tailwind CSS v4 时，必须在入口 CSS 中声明 `@source` 指向 `shared/cheese-ui/src` 以生成共享组件所需的原子类。
