# CheeseBox

CheeseBox is the Bubble Tea terminal client for CheeseIM, built on top of `sdks/go` and `sdks/go/engine`.

## Capabilities

- **Authentication**:
  - **Quick Dev mode** (default): sync a dev user and request an IM Token via `POST /api/server/tokens` (defaults to the `all-in-one` dev secret; overridable via `CHEESEIM_SERVER_API_SECRET` or `F3` / `Ctrl+O` Connection Settings).
  - **IM Token mode** (`F2` / `Ctrl+E` on login): paste a stateless HS256 IM Token issued by your business backend, or enter a `userId` with `CHEESEIM_TOKEN_SECRET` set to mint a local dev token.
- **Realtime Messaging & Sync** (via `sdks/go/engine`):
  - TCP Binary Protobuf messaging with `sending (⋯) → broker_accepted (✓) → delivered (✓✓) → read (✓✓ colored)` high-watermark status.
  - Coverage-tracked seq history sync, reconnect gap repair, and read/delivery snapshot sync and versioned message mutation recovery. Direct single-chat messages are persisted before delivery ACK; pending ACKs replay with the same operation ID after reconnect.
  - Server-initiated force logout with in-memory session cleanup while preserving user-scoped local history.
- **Conversations & Messages**:
  - Pin/unpin (`/pin`, `/unpin`, `p`), mute/unmute (`/mute`, `/unmute`, `m`), delete with confirmation (`/delconv` → `/delconv confirm`), revoke (`/revoke [serverMsgId|last] [reason]`, `r`), load older history (`/older`, `[`), and local message search (`/find <keyword>`).
- **Social, Blacklist & Groups**:
  - Friends list, incoming/outgoing friend requests (`/addfriend`, `/requests`, `/accept`, `/reject`, `/cancel`), blacklist (`/block`, `/unblock`, `/blacklist`), and S2S group management (`/group create|add|remove|dismiss`).
- **User Settings & Device Security**:
  - Global receive option (`/recvopt <0|1|2>` or `n`/`b`/`d` in Settings), device kickoff (`/kick <deviceId>`, `/kickall`), and token-revoking sign-out (`/logout` or `L` in Settings).

## Layout & Themes

- **Minimalist Hairline Workspace**: borderless hairline split (`─` / `│`) with a bottom rounded Composer Box (`❯`), live `MSG`/`CMD` mode badge, and floating typing indicator.
- **Command Palette (`Ctrl+K`)**: instant search & jump across conversations, friends, groups, cached messages, and workspace actions.
- **Interactive Slash Menu (`/`)**: floating command completion popup directly above the composer (`↑`/`↓` select, `Tab` complete, `Enter` run).
- **Conversation Filters & Inspector**: inline `All / Unread / Groups` filter (`f`), collapsible right conversation inspector (`Ctrl+O` / `i`), calendar date dividers, and 3-minute same-sender message grouping.
- **Contacts & Settings**: two-column Contacts detail panel (`Enter` chat/accept, `x` reject/cancel/unblock, `b` block) and cursor-navigable Settings (`↑`/`↓` + `Enter`).
- **Themes** (`Ctrl+T`): `slate` (Obsidian Optics dark, True-Color), `paper` (Warm Alabaster light), `mono` (high-contrast monochrome for SSH/low-color terminals).
- **Locale** (`Ctrl+L`): `zh-CN` / `en-US`.
- **Help** (`?`): centered two-column keybinding and slash-command cheatsheet.

## Configuration

| Environment Variable | Default | Purpose |
| --- | --- | --- |
| `CHEESEBOX_API_BASE_URL` | `http://127.0.0.1:18079` | CheeseIM HTTP API endpoint |
| `CHEESEBOX_TCP_ADDR` | `127.0.0.1:5148` | CheeseIM TCP gateway address |
| `CHEESEBOX_DEVICE_ID` | `cheesebox-dev` | Device identifier (`did`) |
| `CHEESEBOX_PLATFORM` | `cli` | Platform identifier (`pid=8`) |
| `CHEESEIM_TOKEN_SECRET` | _(unset)_ | Optional local HS256 dev token signing secret (>=32 bytes) |
| `CHEESEIM_SERVER_API_SECRET` | `cheeseim-dev-server-secret-change-in-production-32bytes` | S2S secret for Quick Dev login and `/group` commands (editable in `F3` / `Ctrl+O` Connection Settings) |

## Run & Test

```bash
cd apps/CheeseBox
go test -race ./...
go run ./cmd/cheesebox
```
