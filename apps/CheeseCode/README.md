# CheeseIM for VS Code

CheeseIM Desktop extension for VS Code (`cheeseim-vscode`).

## Features (P0)

- Token sign-in with OS-backed `SecretStorage`, isolated per endpoint pair and account
- Conversations sidebar (`cheeseim.conversations`), editor chat panel (`cheeseim.chat`), and movable side chat view (`cheeseim.sideChat`)
- Project group bindings per Git repository (`cheeseim.manageProjectGroups`)
- Selection sharing (`Send Selection to CheeseIM`), read-only commit location, commit summary sharing (`cheeseim.shareCommit`), and redacted log sharing (`cheeseim.shareLog`)

## Configuration

All settings use `scope: "application"` (user-level only):

- `cheeseim.apiBaseUrl`: HTTP API base URL (local: `http://127.0.0.1:18079`; remote requires `https://`)
- `cheeseim.wsUrl`: WebSocket URL (local: `ws://127.0.0.1:5147/ws`; remote requires `wss://`)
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
