# CheeseBot

`apps/CheeseBot` 是独立于 `server/` 的轻量 Go 单二进制（Go 1.26，仅依赖标准库与 `sdks/go`），负责将公网或内网 CI 事件规范化为 `[CheeseIM CI v1]` 文本并经独立 Bot 账号投递到静态白名单群聊。

## 子命令

### `send-ci`

一次性直推 CLI，适合 GitHub Actions / GitLab CI / Gitea / Jenkins 任务尾步调用：

```bash
export CHEESEBOT_BOT_TOKEN="<bot-im-token>"
cheesebot send-ci \
  -api-base-url https://im.example.com \
  -tcp-addr im.example.com:8088 \
  -group-id 10001 \
  -source github-actions \
  -project github.com/team/order \
  -pipeline build-81 \
  -status failed \
  -run-id run-81 \
  -version 4 \
  -branch main \
  -rev 0123456789abcdef0123456789abcdef01234567 \
  -duration 2m14s \
  -url https://github.com/team/order/actions/runs/81 \
  -summary "Unit tests failed in RetryHandlerTest"
```

### `send-card`

发送声明式 `[CheeseIM Card v1]` 富文本卡片，支持四种模板：`alert`、`release`、`digest`、`custom`，以及六种色调：`amber`、`emerald`、`rose`、`sky`、`violet`、`slate`。确定性 ID 为 `"cd:" + sha256[:13]`（严格 16 字节，适配 TCP 帧头上限）。

```bash
export CHEESEBOT_BOT_TOKEN="<bot-im-token>"
cheesebot send-card \
  -api-base-url https://im.example.com \
  -tcp-addr im.example.com:8088 \
  -group-id 10001 \
  -template release \
  -tone violet \
  -title "CheeseCode v0.6.0 发布完成" \
  -badge "Release" \
  -metric "单测|82 通过" \
  -metric "产物|370 KB" \
  -field "版本|v0.6.0" \
  -field "安装包|cheeseim-vscode-0.6.0.vsix" \
  -action "查看 Release|https://github.com/cheeseocean/CheeseIM/releases/tag/cheesecode-v0.6.0" \
  -body $'- 新增 **Bot 富文本卡片**\n- 支持 `alert` / `release` / `digest` / `custom`'
```

也支持 `-card-file <path.json>` 从 JSON 文件加载卡片内容，并用命令行参数覆盖字段。

### `serve`

常驻 Webhook 接收器，监听 `/webhooks/github`、`/webhooks/gitlab`、`/webhooks/gitea` 与 `/healthz`：

```bash
export CHEESEBOT_BOT_TOKEN="<bot-im-token>"
export GITHUB_WEBHOOK_SECRET="<github-secret>"
export GITLAB_WEBHOOK_TOKEN="<gitlab-token>"
cheesebot serve -c cheesebot.json
```

配置示例见 `cheesebot.example.json`。所有凭据均通过环境变量名引用，不在配置文件落盘。

## 安全与幂等边界

- **静态白名单路由**：仅命中 `projects` 配置的 `(source, repo) -> group_id` 允许发送；未登记仓库返回 `403`。
- **验签失败零发送**：GitHub（`X-Hub-Signature-256` HMAC-SHA256）、GitLab（`X-Gitlab-Token` 常数时间比对）、Gitea（`X-Gitea-Signature` HMAC-SHA256）验签失败返回 `401`。
- **URL 约束**：仅允许无 userinfo、无控制字符的 HTTPS 回调链接；命中 `trusted_domains` 之外的 URL 会被丢弃。
- **确定性去重与状态演进**：`clientMsgId = "ci:" + sha256(source|project|pipeline|runId|version|status)[:13]`（16 字节，严格匹配 TCP 帧 `requestID` 上限）；本地原子 JSON 状态文件记录已发送集合与各流水线最新 `(version, status)`，`failed -> succeeded` 自动映射为 `recovered`，乱序低版本不会回退最新状态。
- **P3 门禁占位**：`internal/agent.Guard` 预留群白名单、`@Bot` 前缀、忽略 Bot/自身消息与 `serverMsgId` 幂等去重。
