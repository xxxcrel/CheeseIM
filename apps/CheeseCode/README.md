# CheeseIM for VS Code

CheeseIM Desktop extension for VS Code (`cheeseim-vscode`).

## Features (P0)

- Phone mock sign-in for testing (`手机号登录（测试模式）`, default password = last 6 digits of phone, matching CheeseWeb) and IM Token sign-in with OS-backed `SecretStorage`, isolated per endpoint pair and account
- Conversations sidebar (`cheeseim.conversations`) with built-in Contacts tab (friends, incoming/outgoing friend requests, joined groups), editor chat panel (`cheeseim.chat`), and movable side chat view (`cheeseim.sideChat`)
- Basic IM social commands: add friend (`cheeseim.addFriend`), handle friend requests (`cheeseim.manageFriendRequests`), start direct chat (`cheeseim.startDirectChat`), and create group (`cheeseim.createGroup`)
- Copy a message, reply with a quote, or recall your own sent message in the chat view.
- Open personal settings from the sidebar to edit your nickname and avatar, change chat preferences, review online devices, or inspect the connection.
- Project group bindings per Git repository (`cheeseim.manageProjectGroups`)
- Selection sharing (`Send Selection to CheeseIM`), read-only commit location, commit summary sharing (`cheeseim.shareCommit`), and redacted log sharing (`cheeseim.shareLog`)

## Configuration

All settings use `scope: "application"` (user-level only):

- `cheeseim.apiBaseUrl`: HTTP API base URL (default: `http://127.0.0.1:18079`; remote requires `https://`)
- `cheeseim.wsUrl`: WebSocket URL (default: `ws://127.0.0.1:5147/ws`; remote requires `wss://`)
- `cheeseim.devServerApiSecret`: S2S secret used by test-phase phone mock login (default matches CheeseWeb; disable/use IM Token login in production). Must match server `CHEESEIM_SERVER_API_SECRET`, otherwise login fails with error code `1009`.
- `cheeseim.sendKey` selects Enter (default) or Ctrl/Cmd+Enter to send.
- `cheeseim.density` selects comfortable (default) or compact message spacing.
- `cheeseim.maxMessageBytes`: Max UTF-8 bytes per message (default `16384`, range `1024–65536`)
- `cheeseim.logRedactionPatterns`: Additional regex patterns for log redaction

## Scripts

Run from `apps/`:

```bash
npm run typecheck -w cheeseim-vscode
npm test -w cheeseim-vscode
npm run build -w cheeseim-vscode
npm run test:host -w cheeseim-vscode
npm run package:vsix -w cheeseim-vscode
```
