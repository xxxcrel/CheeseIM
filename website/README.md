# CheeseIM Documentation Website

CheeseIM 官方开发者文档站点，基于 **Docusaurus 3 + React + TypeScript + MDX + Mermaid** 构建，自动部署至 GitHub Pages（`https://xxxcrel.github.io/CheeseIM/`）。

## 本地开发与校验

前置要求：Node.js 20+（CI 使用 Node.js 22 LTS）。

```bash
cd website
npm install
npm run start        # 启动本地预览（自动同步 docs/assets）
npm run typecheck    # TypeScript 类型检查
npm run check:translations  # 检查英文文档、侧栏分类和界面翻译键
npm run build        # 生产静态构建（同时检查死链）
npm run serve        # 预览构建产物
```

## 单一事实源与资产映射

站点不重复维护静态图片资产，`prestart` / `prebuild` 自动运行 `scripts/sync-assets.mjs` 从仓库根目录 `docs/assets/` 同步架构图与客户端截图。

| 网站分区 | 仓内权威事实源 |
| --- | --- |
| 快速开始与联调 | `README.md`、`docs/CLIENT_RUNBOOK.md`、`distro/docker/run-cheesebox-e2e.sh` |
| 核心概念与架构 | `server/docs/architecture/ASSESSMENT.md`、`server/docs/architecture/STORAGE.md`、`docs/PROTOCOL.md` |
| 七大服务端与基础层 | `server/services/*/ARCH.md` + `docs/DESIGN.md`、`server/infra/*/ARCH.md` + `docs/DESIGN.md`、`server/runtime/*/ARCH.md` |
| Go SDK 接入与参考 | `sdks/go/client/client.go`、`sdks/go/engine/engine.go`、`sdks/go/types/types.go`、`sdks/go/AGENTS.md` |
| 多端应用（Apps） | `apps/CheeseWeb/arch.md`、`apps/CheeseDesk/arch.md`、`apps/CheeseBox/arch.md`、`apps/shared/cheese-ui/DESIGN_SYSTEM.md` |
| 部署、监控、压测与灾备 | `docs/DEPLOYMENT.md`、`docs/OBSERVABILITY.md`、`server/docs/architecture/BENCHMARKS.md`、`docs/DLT_RUNBOOK.md`、`docs/DISASTER_RECOVERY.md`、`distro/helm/cheeseim/README.md` |
| 协议与数据库参考 | `server/common/common-api/src/main/proto/message_protocol.proto`、`server/services/postoffice/docs/TCP_PROTOCOL.md`、`distro/postgres/schema-*.sql` |

## 内容维护规范

- 代码实现是接口与行为的唯一事实来源，禁止虚构未实现的 API、配置项或压测数据。
- 所有功能状态通过 `<StatusBadge status="implemented | validated | experimental | planned" />` 显式区分。
- 涉及接口、协议、配置或架构演进的 PR 请同步检查对应站点文档并执行 `npm run typecheck && npm run build`。

## 双语文档与阅读布局

中文文档放在 `docs/`，英文版在 `i18n/en/docusaurus-plugin-content-docs/current/` 保持相同相对路径。生产构建前自动检查缺页、空白或原样复制的文档、侧栏分类及静态界面翻译键。正文增删、术语和图表语义由中英文作者同步复核。

桌面端目录展开时宽度为 17.5rem 至 20rem，正文列占满剩余空间。连续正文最大宽度为 72rem，导语为 80rem，图表与代码块可占满正文列。文档列达到 72rem 时，四项及以上的学习要点分两列显示。宽表首列固定，表格滚动区支持键盘聚焦。桌面右侧目录在 1400px 以下默认收起，可随时展开。移动端使用页内目录。
