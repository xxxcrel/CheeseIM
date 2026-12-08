# CheeseWeb Design System

CheeseWeb 的前端视觉系统、布局骨架、交互规范与模块边界契约。跨端共享设计令牌、交互原语与业务视图已抽离至 `@cheeseim/ui`（见 `apps/shared/cheese-ui/DESIGN_SYSTEM.md`、`apps/shared/cheese-ui/src/styles/theme.css`），本工程仅维护 Web 舞台、壁纸引擎与顶栏灵动状态胶囊扩展。

---

## 1. 视觉定位与核心约束

- **双态美学体系**：
  - **Light（Warm Alabaster）**：暖白工作画布（`#ffffff` / `#f5f6f8`）配深炭黑左导航轨（`#161920`），无白色外描边，仅靠多层物理阴影承载悬浮层次。
  - **Dark（Obsidian Optics）**：曜石光学暗色层级（`#050608` 舞台 → `#080a0f` 导航轨 → `#0d0f16` 侧栏 → `#11141d` 画布），外框采用 `1px rgba(255, 255, 255, 0.1)` 冷白微描边。
- **硬约束**：
  - 禁止蓝紫霓虹渐变、无意义玻璃拟态堆叠、以及在业务组件中散落裸 hex 颜色（统一走 CSS 语义 Token）。
  - 禁止使用原始 Emoji 充当结构性 UI 图标（统一使用 `lucide-react` 矢量图标；Emoji 仅限聊天消息内容与表情选择器）。
  - 禁止在空态、设置分区、弹窗标题下堆砌解释性副标题与操作说教文案，界面控件须自解释。
  - 所有组件自定义 CSS 必须归入 `@layer base` 或 `@layer components`，禁止无层级规则覆盖 Tailwind v4 工具类；禁止在 JSX 中通过 `onMouseEnter` / `onMouseLeave` 直接写 DOM `style.background`。

---

## 2. 颜色与对比度 Token（WCAG AA >= 4.5:1）

| Token | Light（Warm Alabaster） | Dark（Obsidian Optics） | 用途 |
| --- | --- | --- | --- |
| `--stage-solid-bg` | `#e7ebf0` | `#050608` | 舞台底色 |
| `--bg-rail` | `#161920` | `#080a0f` | 左侧 60px 固定深色导航轨 |
| `--bg-sidebar` | `#f5f6f8` | `#0d0f16` | 300px 二级侧栏（会话 / 通讯录 / 设置） |
| `--bg-canvas` | `#ffffff` | `#11141d` | 主画布、表单卡片、激活态列表项 |
| `--bg-canvas-subtle` | `#fafbfc` | `#0f121a` | 消息时间轴与设置右侧底板 |
| `--bg-surface` | `#eceff3` | `#181c27` | 分段容器底槽、图标悬停底色、标签底色 |
| `--bg-elevated` | `#ffffff` | `#171b26` | 表情面板、附件菜单、消息悬停操作胶囊 |
| `--bg-bubble-in` | `#ffffff` | `#1a1f2c` | 对方消息气泡（配 `--bg-bubble-in-border` 1px 描边） |
| `--bg-bubble-out` | `#1d4ed8` | `#2563eb` | 己方消息气泡 |
| `--ink-primary` | `#111827` | `#f7f8f8` | 主标题、消息正文 |
| `--ink-secondary` | `#4b5563` | `#a1a8b8` | 次要信息、消息预览、已送达图标 |
| `--ink-tertiary` | `#64748b` | `#8a8f98` | 时间戳、占位符、弱辅助项 |
| `--accent` | `#1d4ed8` | `#5b93ff` | 主按钮、发送按钮、未读角标、焦点环 |
| `--status-ok` | `#15803d` | `#34d399` | 在线状态、己方消息「已读」双勾 |
| `--status-warn` | `#b45309` | `#fbbf24` | 重连提示、草稿标记 |
| `--status-danger` | `#b91c1c` | `#f87171` | 断线、发送失败、危险操作 |

---

## 3. 字体与数字排版

| 角色 | 字体族 | 规格 | 用途 |
| --- | --- | --- | --- |
| 品牌字标（`.brand-wordmark`） | `Instrument Serif` | `46px / 400 / -0.015em` | 登录卡片上方居中 `CheeseWeb` 标识 |
| 界面与正文 | `Plus Jakarta Sans` → `PingFang SC` / `Noto Sans SC` | 主标题 `15px/600` · 气泡 `14px/1.52` · 列表标题 `13.5px/600` · 辅助 `12px` | 全站界面与消息文本 |
| 等宽数字（`.font-mono-tabular`） | `JetBrains Mono` + `tabular-nums` | `11px–14px` | 时间戳、手机号、User ID、延迟毫秒数与诊断指标 |

---

## 4. 舞台、壳层与三栏骨架

### 4.1 居中悬浮工作台
- **舞台（`.web-stage`）**：占满视口，底层挂载 `StageBackdrop`（12 套预设：4 张静谧壁纸 + 3 套动态光学背景 `dyn-beam` / `dyn-aurora` / `dyn-grid` + 5 套纯色画布，叠加极细光学微颗粒层）；动态光束在页面不可见或 `prefers-reduced-motion` 下自动暂停。
- **顶部灵动胶囊（`DynamicIslandPill`）**：固定于工作台上方 `12px`，展示实时网关连通态、RTT 延迟、待处理好友申请快捷芯片，以及一键切换背景与明暗主题。
- **主工作台容器（`.web-shell`）**：`min(94vw, 1260px) × min(88vh, 840px)`，`18px` 圆角（支持 `corner-shape: superellipse(2)` 渐进增强）；宽度 `<= 920px` 自动隐藏灵动胶囊并全屏铺满。

### 4.2 统一三栏尺寸契约
| 栏目 | 宽度 | 内容 |
| --- | --- | --- |
| 左导航轨（`NavRail`） | `60px`（固定） | 顶部：用户头像 + 在线角标；上部主导航：`消息`、`通讯录`；底部工具区：断线重连（按需）、明暗切换、`设置`（置底） |
| 二级目录侧栏 | `300px`（三页同宽） | 消息页：`ConversationList`（等宽三段筛选 `全部 / 未读 / 群聊` + 悬浮卡片选中态）；通讯录页：`ContactsPane` 左侧栏（搜索 + 加好友/建群 + 通知/黑名单入口 + 等宽两段 `好友 / 群聊`）；设置页：`SettingsPane` 左侧 5 大设置栏目目录 + 底部账号摘要 |
| 主内容画布 | `flex-1`（自适应） | 消息页：`ChatPane` + 可折叠右侧 `ConversationInspector`；通讯录页：好友名片 / 群资料 / 申请审批 / 黑名单；设置页：对应设置分区表单 |

---

## 5. 核心界面解剖

### 5.1 登录页（`LoginView`）
- `CheeseWeb` 美术字标位于卡片**上方居中**，根据舞台明暗自适应文字色与光晕。
- 登录卡片规格：`max-w-[400px]` × `min-h-[388px]`，顶部角标栏左上角放置连接配置入口（含 HTTP/WS/S2S 配置与 IM Token 直连），右上角放置背景与主题快捷图标。
- 主视图自上而下：动态账号头像预览（`56×56` 带描边环，随输入实时变换尾号与配色）→ 带左侧提示与细分割线的 `账号` / `密码` 复合框（`h-12`，密码内置显隐切换）→ 主登录按钮（`h-12`）→ 底部轻量操作行（`记住账号` + `IM Token 登录`）。

### 5.2 聊天气泡与输入区（`ChatPane` + `ChatComposer`）
- **气泡排版**：
  - 头像位于气泡侧上方，与气泡顶边齐平（存在顶部时间行时通过 `pt-[18px]` 精准对齐）；气泡四角中靠近头像的顶角微收至 `4px`，连续消息组（同发送者 3 分钟内）衔接角为 `6px`。
  - 时间戳（及群聊对方首条发送者名称）置于气泡**上方**，气泡内部只承载消息正文与引用块。
  - 己方消息投递状态位于气泡**左下侧**：发送中（时钟）、已发送（弱灰单勾）、已送达（高可见中性灰双勾）、对方已读（翡翠绿加粗双勾 `var(--status-ok)`）、失败（红色告警）。悬停操作胶囊（复制 / 引用回复 / 撤回）位于状态图标外侧并垂直居中。
- **已读回执可见性语义**：
  - 收到对方消息立即发送 `DeliveryAck`（推进「已送达」）；
  - 仅当同时满足 `navTab === "chats"`、`activeConversationId === convId`、`document.visibilityState === "visible"` 且 `document.hasFocus()` 时自动发送已读回执；否则累加未读计数与提示音，待用户切回会话或聚焦窗口时由 `syncActiveConversationRead()` 补发。
- **底部输入胶囊（`ChatComposer`）**：
  - 单行起步、随内容自动增高至 `132px` 的 `.composer-pill`；
  - 左侧集成表情包选择器（4 分类光标插入）与附件/高级功能菜单（预留图片、文件、语音入口，支持代码块模板插入），右侧为圆形发送按钮。

---

## 6. 共享原语与模块职责

| 模块路径 | 职责 |
| --- | --- |
| `src/index.css` | 双主题 Token、`@layer base` 重置、`@layer components` 交互原语（`.input-shell`、`.plain-input`、`.editorial-*`、`.rail-nav-btn`、`.segmented-control--full`、`.composer-*`、`.menu-item-btn`、`.emoji-cell-btn`） |
| `src/components/ui/Avatar.tsx` | 全站统一头像原语（确定性色板、缩写提取、群聊图标、多尺寸与描边环） |
| `src/components/ui/ModalShell.tsx` | 全站统一悬浮弹窗壳层（遮罩、入场动效、标题栏与外部点击关闭） |
| `src/components/ChatComposer.tsx` | 会话输入区（草稿、输入中节流、引用条、表情面板与附件菜单） |
| `src/components/ChatPane.tsx` | 会话顶栏、虚拟化消息时间轴、气泡布局与快捷操作 |
| `src/components/StageBackdrop.tsx` | 12 套舞台背景与 Canvas 动态光束渲染器 |
| `src/components/DynamicIslandPill.tsx` | 顶部悬浮连接状态与快捷外观胶囊 |
| `src/engine/syncEngine.ts` + `src/store/webStore.ts` | 会话/消息同步、离线缓存、可见性感知的已读水位推进 |

---

## 7. 预交付核查清单

- [x] 全站图标统一 `lucide-react` SVG，无结构性 Emoji 图标。
- [x] 所有自定义样式归属 `@layer base` / `@layer components`，无内联 JS 悬停样式 hack。
- [x] 全站头像与弹窗分别收敛至 `Avatar` / `ModalShell`，无重复实现。
- [x] Light / Dark 双模式正文、气泡、状态图标对比度满足 WCAG AA `>= 4.5:1`。
- [x] 危险操作（删除会话 / 拉黑 / 解散群聊 / 全端下线）采用内联二次确认。
- [x] 已读回执受前台可见性与焦点状态约束，非当前对话不误发已读。
- [x] 遵守 `prefers-reduced-motion` 且响应式窄屏（`<= 920px`）自动平滑铺满视口。
