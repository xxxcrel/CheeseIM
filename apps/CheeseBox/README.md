# CheeseBox

CheeseBox is the Bubble Tea terminal client for CheeseIM, built on top of `sdks/go` and `sdks/go/engine`.

## Capabilities

- **Authentication**:
  - **IM Token mode**: paste a stateless HS256 IM Token issued by your business backend, or enter a `userId` with `CHEESEIM_TOKEN_SECRET` set to mint a local dev token.
  - **Quick Dev (S2S) mode** (`F2` / `Ctrl+E` on login): sync a dev user and request an IM Token via `POST /api/server/tokens` when `CHEESEIM_SERVER_API_SECRET` is configured.
- **Realtime Messaging & Sync** (via `sdks/go/engine`):
  - TCP Binary Protobuf messaging with `sending (⋯) → broker_accepted (✓) → delivered (✓✓) → read (✓✓ colored)` high-watermark status.
  - Coverage-tracked seq history sync, reconnect gap repair, and cursor-based offline read/delivery/revoke control-event recovery.
  - Server-initiated force logout with in-memory session cleanup while preserving user-scoped local history.
- **Conversations & Messages**:
  - Pin/unpin (`/pin`, `/unpin`, `p`), mute/unmute (`/mute`, `/unmute`, `m`), delete with confirmation (`/delconv` → `/delconv confirm`), revoke (`/revoke [serverMsgId|last] [reason]`, `r`), load older history (`/older`, `[`), and local message search (`/find <keyword>`).
- **Social, Blacklist & Groups**:
  - Friends list, incoming/outgoing friend requests (`/addfriend`, `/requests`, `/accept`, `/reject`, `/cancel`), blacklist (`/block`, `/unblock`, `/blacklist`), and S2S group management (`/group create|add|remove|dismiss`).
- **User Settings & Device Security**:
  - Global receive option (`/recvopt <0|1|2>` or `n`/`b`/`d` in Settings), device kickoff (`/kick <deviceId>`, `/kickall`), and token-revoking sign-out (`/logout` or `L` in Settings).

## Layout & Themes

- **Top bar**: `CheeseBox` wordmark, live connection pill (`● ONLINE` / `◌ SYNCING` / `○ OFFLINE`), `userId@deviceId`, total unread count, tab strip (`[1] Chats`, `[2] Contacts`, `[3] Settings`, `[4] Logs`), and active theme tag.
- **Themes** (`Ctrl+T`): `slate` (default dark), `paper` (light), `mono` (high-contrast monochrome for SSH/low-color terminals).
- **Locale** (`Ctrl+L`): `zh-CN` / `en-US`.
- **Help** (`?`): two-column keybinding and slash-command cheatsheet.

## Configuration

| Environment Variable | Default | Purpose |
| --- | --- | --- |
| `CHEESEBOX_API_BASE_URL` | `http://127.0.0.1:18079` | CheeseIM HTTP API endpoint |
| `CHEESEBOX_TCP_ADDR` | `127.0.0.1:5148` | CheeseIM TCP gateway address |
| `CHEESEBOX_DEVICE_ID` | `cheesebox-dev` | Device identifier (`did`) |
| `CHEESEBOX_PLATFORM` | `cli` | Platform identifier (`pid=8`) |
| `CHEESEIM_TOKEN_SECRET` | _(unset)_ | Optional local HS256 dev token signing secret (>=32 bytes) |
| `CHEESEIM_SERVER_API_SECRET` | _(unset)_ | Optional S2S secret for Quick Dev login and `/group` commands |

## Run & Test

```bash
cd apps/CheeseBox
go test -race ./...
go run ./cmd/cheesebox
```
