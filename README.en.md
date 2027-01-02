<div align="center">

# CheeseIM

**A Modular, Self-Hostable Instant Messaging System Built for High-Concurrency Evolution**

Distributed Messaging Server · Go / TypeScript Client SDKs · CheeseWeb / CheeseDesk / CheeseCode / CheeseBox / CheeseBot / CheeseOps Applications

[![Java](https://img.shields.io/badge/Java-25-orange?style=flat-square)](server/build.gradle)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-4.2.0-6DB33F?style=flat-square)](server/build.gradle)
[![Dubbo](https://img.shields.io/badge/Apache%20Dubbo-3.3.7-1890FF?style=flat-square)](server/build.gradle)
[![Go SDK](https://img.shields.io/badge/Go%20SDK-1.26-00ADD8?style=flat-square)](sdks/go/go.mod)
[![Wire](https://img.shields.io/badge/Wire-Protobuf%20TCP%2FWS-5B4FFF?style=flat-square)](server/common/common-api/src/main/proto/message_protocol.proto)
[![License](https://img.shields.io/badge/License-MIT-lightgrey?style=flat-square)](LICENSE)

[简体中文](README.md) · [Client Showcase](#client-showcase) · [Operations Console](#operations-console) · [Architecture](#architecture) · [Quick Start](#quick-start) · [Repository & Tests](#repository--tests) · [Documentation Map](#documentation-map)

</div>

---

- **Post-Office Domain Model**: Cleanly separates front desk (`postdesk`), directory & ledger (`postbook`), parcel depot (`postdepot`), edge connections (`postoffice`), ordering, history and online delivery (`postmaster`), and offline push (`postman`) across both single-process dev and distributed clusters.
- **Unified Persistent Connection Protocol**: Uses Protobuf as a single cross-platform binary contract over both TCP and WebSocket transports for low-latency real-time messaging.
- **PostgreSQL Storage**: Business and history domains use PostgreSQL and can run in separate databases. MySQL and MongoDB are not supported by the current mainline.
- **Standalone Operations Console**: Runs independently without impacting live messaging traffic, offering cluster visibility, live configuration updates with rollback, content filtering management, graceful node draining, and everyday diagnostics.

---

## Client Showcase

Desktop (`CheeseDesk`), web (`CheeseWeb`), IDE collaboration (`CheeseCode`), and terminal (`CheeseBox`) clients interoperate in real time over a unified communication protocol, delivering a consistent multi-device messaging and developer workflow experience.

<table>
  <tr>
    <td width="50%" align="center">
      <img src="docs/assets/demo/cheesecode-dark.jpg" alt="CheeseCode VS Code Extension Dark Mode" />
      <br />
      <sub><strong>CheeseCode (VS Code · Dark)</strong> · CI pipeline aggregation, rich bot cards & code navigation</sub>
    </td>
    <td width="50%" align="center">
      <img src="docs/assets/demo/cheesecode-light.jpg" alt="CheeseCode VS Code Extension Light Mode" />
      <br />
      <sub><strong>CheeseCode (VS Code · Light)</strong> · Warm Amber theme, dedicated group bots & side chat</sub>
    </td>
  </tr>
  <tr>
    <td width="50%" align="center">
      <img src="docs/assets/demo/cheesedesk-chat.jpg" alt="CheeseDesk Chat View" />
      <br />
      <sub><strong>CheeseDesk</strong> · Immersive chat, read receipts & message revoke</sub>
    </td>
    <td width="50%" align="center">
      <img src="docs/assets/demo/cheesedesk-contacts.png" alt="CheeseDesk Contacts" />
      <br />
      <sub><strong>CheeseDesk</strong> · Friends, groups & blacklist directory</sub>
    </td>
  </tr>
  <tr>
    <td width="50%" align="center">
      <img src="docs/assets/demo/cheeseweb-chat.jpg" alt="CheeseWeb Live Chat" />
      <br />
      <sub><strong>CheeseWeb</strong> · Aurora stage backdrop & live messaging</sub>
    </td>
    <td width="50%" align="center">
      <img src="docs/assets/demo/cheeseweb-settings.jpg" alt="Unified Appearance Settings" />
      <br />
      <sub><strong>Unified Appearance Settings</strong> · Themes & serene wallpapers</sub>
    </td>
  </tr>
  <tr>
    <td width="50%" align="center">
      <img src="docs/assets/demo/cheesebox-chat.jpg" alt="CheeseBox TUI Chat" />
      <br />
      <sub><strong>CheeseBox TUI</strong> · Hairline split workspace, delivery/read watermarks & floating composer</sub>
    </td>
    <td width="50%" align="center">
      <img src="docs/assets/demo/cheesebox-palette.jpg" alt="CheeseBox TUI Command Palette" />
      <br />
      <sub><strong>CheeseBox TUI</strong> · <code>Ctrl+K</code> command palette & quick switcher</sub>
    </td>
  </tr>
</table>

---

## Operations Console

CheeseOps is a standalone operations console decoupled from core messaging traffic—maintenance or downtime never disrupts live chats, covering day-to-day cluster monitoring, configuration updates, and node management.

<table>
  <tr>
    <td colspan="2" align="center">
      <img src="docs/assets/demo/cheeseops-overview.png" alt="CheeseOps Cluster Topology and Live Port Matrix" />
      <br />
      <sub><strong>Cluster Overview & Topology</strong> · Real-time six-service data flow, per-node listening ports & observability links</sub>
    </td>
  </tr>
  <tr>
    <td width="50%" align="center">
      <img src="docs/assets/demo/cheeseops-config.jpg" alt="CheeseOps Runtime Tunable Configuration and Rollback" />
      <br />
      <sub><strong>Dynamic Config & Rollback</strong> · Annotation-driven <code>@RuntimeTunable</code> discovery, group filters & one-click version rollback</sub>
    </td>
    <td width="50%" align="center">
      <img src="docs/assets/demo/cheeseops-filter.png" alt="CheeseOps Content Filter Rules and Hot Dispatch" />
      <br />
      <sub><strong>Content Filtering</strong> · Aho-Corasick keyword & RE2J regex hot-push with <code>BLOCK/MARK</code> actions & hit stream</sub>
    </td>
  </tr>
  <tr>
    <td width="50%" align="center">
      <img src="docs/assets/demo/cheeseops-connections.png" alt="CheeseOps Gateway Connection Distribution" />
      <br />
      <sub><strong>Connection Distribution</strong> · Platform breakdown, TCP / WebSocket split & per-gateway load bars</sub>
    </td>
    <td width="50%" align="center">
      <img src="docs/assets/demo/cheeseops-nodes.png" alt="CheeseOps Node Directory, Drain, and Log Level Control" />
      <br />
      <sub><strong>Node Drain & Log Levels</strong> · Graceful <code>SERVER_GOAWAY</code> migration & TTL-bounded temporary log overrides</sub>
    </td>
  </tr>
</table>

---

## Architecture

![CheeseIM Service Overview](docs/assets/cheeseim-architecture.en.svg)

### Six Independently Deployable Services

| Service | Responsibility | Docs |
| --- | --- | --- |
| `postdesk` | Front desk: HTTP control plane, token authentication, server-to-server admin APIs & tiered rate limiting | [`ARCH`](server/services/postdesk/ARCH.md) · [`DESIGN`](server/services/postdesk/docs/DESIGN.md) |
| `postbook` | Directory & ledger: users, friends, blacklists, groups, inbox (`postbox`) with conversation sync and receipts & real-time access control | [`ARCH`](server/services/postbook/ARCH.md) · [`DESIGN`](server/services/postbook/docs/DESIGN.md) |
| `postdepot` | Parcel depot: object storage abstraction (S3 / local), presigned direct upload/download, media authorization & async thumbnails | [`ARCH`](server/services/postdepot/ARCH.md) · [`DESIGN`](server/docs/architecture/MEDIA_STORAGE.md) |
| `postoffice` | Main hall: high-throughput TCP / WebSocket gateway, online route registry & async message ingress | [`ARCH`](server/services/postoffice/ARCH.md) · [`DESIGN`](server/services/postoffice/docs/DESIGN.md) |
| `postmaster` | PostMaster: per-conversation sequencing, history, fanout, direct push and offline handoff | [`ARCH`](server/services/postmaster/ARCH.md) · [`DESIGN`](server/services/postmaster/docs/DESIGN.md) |
| `postman` | Mail carrier: stateless offline push service, distributed lease scheduling & isolated multi-vendor push channels | [`ARCH`](server/services/postman/ARCH.md) · [`DESIGN`](server/services/postman/docs/DESIGN.md) |

### Key Design Highlights

- **Decoupled End-to-End Receipt Semantics**: Built on a binary Protobuf protocol with server-enforced sender identity, separating **broker acceptance**, **device delivery**, and **user read** receipts. Group permission checks can reject a message after broker acceptance; online notification and history lookup reconcile that state.
- **Strict Conversation Ordering & Micro-Batch Persistence**: A single history transaction assigns per-conversation sequence numbers and commits messages, identity mappings and attachment metadata across conversations.
- **Tiered Group Fanout**: Normal groups use async paginated write fanout for immediacy, while super-groups switch to read-on-pull with throttled cursor sync to eliminate hot-group write amplification.
- **Targeted Direct Push & Multi-Vendor Offline Push**: Dispatches in-process with zero overhead in single-process mode and uses multiplexed framed direct push with adaptive circuit breaking in clusters; offline messages route to major vendor push channels (APNs / FCM / Huawei / Xiaomi / JPush).
- **PostgreSQL Storage**: Business and history domains use PostgreSQL, either in one database or split across PostgreSQL databases. Other storage adapters are outside the current supported set; see [ASSESSMENT.md](server/docs/architecture/ASSESSMENT.md) and [STORAGE.md](server/docs/architecture/STORAGE.md).

<details>
<summary><strong>Expand: Persisted Message End-to-End Sequence</strong></summary>

```mermaid
sequenceDiagram
    participant S as Sender
    participant G as postoffice
    participant Q as Message Queue (Kafka / Chronicle)
    participant M as postmaster
    participant B as postman
    participant R as Redis
    participant DB as PostgreSQL
    participant Recv as Recipient

    Note over S,G: IM Token authentication completed
    S->>G: Send message (Protobuf)
    G->>G: Auth & permission pipeline
    G->>Q: Async publish ingress
    par Sender acceptance
        Q-->>G: Broker ACK
        G-->>S: Send ACK (accepted)
    and Asynchronous processing
        Q-->>M: Batch consume ingress
        M->>DB: commitBatch (identity, seq, message, mapping, attachment metadata)
        DB-->>M: Committed snapshot
        M->>M: Prepare conversation and update watermarks
        M->>R: Look up online routes
        M->>G: Direct push committed message
        G-->>Recv: Deliver message (Protobuf)
        opt Offline push eligible
            M->>Q: Publish OFFLINE_PUSH
            Q-->>B: Dispatch to multi-vendor push channels
        end
    end
```

For a persistent direct message, the send ACK confirms queue acceptance. `postmaster` commits history before direct push or offline handoff. Device delivery and read receipts are separate confirmations. See [infra-queue/ARCH.md](server/infra/infra-queue/ARCH.md) and [infra-queue/docs/DESIGN.md](server/infra/infra-queue/docs/DESIGN.md) for queue semantics.

</details>

---

## Quick Start

### 1. Run Two-User E2E in One Command

Prerequisites: **JDK 25 · Go 1.26.0 · Docker & Docker Compose**.

```bash
./distro/docker/run-cheesebox-e2e.sh
```

Starts PostgreSQL, Redis, and `posthub`, then verifies **IM Token issuance → TCP auth → send & ACK → peer receive → delivery/read receipts → revoke → persisted history**. Set `CHEESEIM_E2E_KEEP_MIDDLEWARE=1` to keep middleware running after exit.

### 2. Run Server & Clients Locally

Run `./start.py standalone` for posthub or `./start.py standard` for six separate services. `./start.py cluster` activates the cluster profile. Update old split-service settings from `standalone` to `standard` before upgrading. See the [deployment guide](docs/DEPLOYMENT.md).

Uses **PostgreSQL** + Redis as the primary setup (apply `distro/postgres/schema-{business,history}.sql` first):

```bash
# Initialize PostgreSQL schemas (including cheeseim_ops control-plane tables)
psql -h 127.0.0.1 -U postgres -d cheese_im -f distro/postgres/schema-business.sql
psql -h 127.0.0.1 -U postgres -d cheese_im -f distro/postgres/schema-history.sql
psql -h 127.0.0.1 -U postgres -d cheese_im -f distro/postgres/schema-ops.sql

# Terminal 1: Start standalone server
export CHEESEIM_TOKEN_SECRET='cheeseim-dev-token-secret-change-in-production-32bytes'
export CHEESEIM_SERVER_API_SECRET='cheeseim-dev-server-secret-change-in-production-32bytes'
export CHEESEIM_STORAGE_TYPE=postgres
export CHEESEIM_POSTGRES_URL='jdbc:postgresql://127.0.0.1:5432/cheese_im'
export CHEESEIM_POSTGRES_USERNAME=postgres
export CHEESEIM_POSTGRES_PASSWORD=postgres
cd server && ./gradlew :posthub:bootRun

# Terminal 2: Launch CheeseBox TUI (defaults to Quick Dev sign-in)
cd apps/CheeseBox && go run ./cmd/cheesebox

# Optional: Launch CheeseWeb / CheeseDesk for multi-client testing
cd apps/CheeseWeb && npm run dev
cd apps/CheeseDesk && wails3 dev -config ./build/config.yml -port 9245

# Optional: Launch ops-center control plane & CheeseOps console
cd server && ./gradlew :ops-center:bootRun
cd apps/CheeseOps && npm run dev
```

<details>
<summary><strong>Expand: Split the PostgreSQL History Database / S2S Token Issuance</strong></summary>

The supported storage engine is PostgreSQL. Set `CHEESEIM_HISTORY_POSTGRES_URL` to place the history domain in a separate PostgreSQL database; see [STORAGE.md](server/docs/architecture/STORAGE.md):

```bash
# Optional: separate PostgreSQL history database
export CHEESEIM_HISTORY_POSTGRES_URL='jdbc:postgresql://127.0.0.1:5432/cheese_im_history'
```

Mint an IM Token via the server-to-server admin API:

```bash
curl -sS -X POST http://127.0.0.1:18079/api/server/tokens \
  -H 'Content-Type: application/json' \
  -H "X-IM-Server-Secret: ${CHEESEIM_SERVER_API_SECRET}" \
  -d '{"userId":"user-1","deviceId":"dev-user-1","platformId":1}'
```

</details>

| Local Endpoint | Default Address | Protocol |
| --- | --- | --- |
| HTTP Control Plane | `http://127.0.0.1:18079` | REST JSON |
| TCP Gateway | `127.0.0.1:5148` | TCP (Protobuf) |
| WebSocket Gateway | `ws://127.0.0.1:5147/ws` | WebSocket (Protobuf) |
| Ops Control Plane API | `http://127.0.0.1:18090` | REST JSON (loopback) |
| CheeseOps Console | `http://127.0.0.1:5180` | Web UI (proxied to `ops-center`) |

---

## Repository & Tests

```text
CheeseIM/
├── server/          Java 25 · Spring Boot 4 · Dubbo 3 distributed messaging server & ops-center / ops-agent
├── sdks/            Cross-platform Go Client SDK (sdks/go) & TypeScript SDK (sdks/ts, Browser & Node.js)
├── apps/            CheeseDesk · CheeseWeb · CheeseCode (VS Code) · CheeseBot (CI/Card bridge) · CheeseBox · CheeseOps & @cheeseim/ui shared library
├── distro/          Docker Compose · Helm Chart · multi-database schemas · Prometheus/Grafana ops rules & E2E scripts
└── docs/            Full doc index · wire protocol · IDE collaboration spec · deployment, observability & operations runbooks
```

```bash
cd server && ./gradlew check                              # Java server tests + 9 architecture & convention gates
cd sdks/go && go test ./... && go build ./...             # Go SDK
cd sdks/ts && npm test && npm run build                   # TypeScript SDK
cd apps/CheeseBox && go test -race ./...                  # CheeseBox TUI
cd apps/CheeseBot && go test -race ./...                  # CheeseBot CI & rich bot card bridge
cd apps/CheeseDesk && go test -race ./internal/... ./cmd/... # CheeseDesk Go Core
cd apps/CheeseWeb && npm test && npm run build            # CheeseWeb
cd apps && npm run typecheck -w cheeseim-vscode && npm test -w cheeseim-vscode && npm run build -w cheeseim-vscode # CheeseCode
cd apps && npm --workspace=@cheeseim/ops run build        # CheeseOps
```

---

## Documentation Map

| Topic | Entrypoint |
| --- | --- |
| Full documentation index | [docs/INDEX.md](docs/INDEX.md) |
| Architecture, storage spec & benchmarks | [ASSESSMENT.md](server/docs/architecture/ASSESSMENT.md) · [STORAGE.md](server/docs/architecture/STORAGE.md) · [BENCHMARKS.md](server/docs/architecture/BENCHMARKS.md) |
| Wire protocol & TCP/WS framing | [docs/PROTOCOL.md](docs/PROTOCOL.md) · [TCP_PROTOCOL.md](server/services/postoffice/docs/TCP_PROTOCOL.md) |
| IDE collaboration, CI bridge & design system | [VSCODE_EXTENSION.md](docs/VSCODE_EXTENSION.md) · [CheeseCode README](apps/CheeseCode/README.md) · [CheeseBot README](apps/CheeseBot/README.md) · [DESIGN_SYSTEM.md](apps/shared/cheese-ui/DESIGN_SYSTEM.md) |
| Deployment, Helm chart & client runbook | [docs/DEPLOYMENT.md](docs/DEPLOYMENT.md) · [Helm README](distro/helm/cheeseim/README.md) · [docs/CLIENT_RUNBOOK.md](docs/CLIENT_RUNBOOK.md) |
| Observability, ops-center, DLT, DR & performance | [OPS_CENTER.md](server/docs/architecture/OPS_CENTER.md) · [OBSERVABILITY.md](docs/OBSERVABILITY.md) · [DLT_RUNBOOK.md](docs/DLT_RUNBOOK.md) · [DISASTER_RECOVERY.md](docs/DISASTER_RECOVERY.md) · [perf README](server/perf/README.md) |
| AI coding agent guidelines | [AGENTS.md](AGENTS.md) · [server/AGENTS.md](server/AGENTS.md) |

License: [MIT](LICENSE)
