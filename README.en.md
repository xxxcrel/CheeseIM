<div align="center">

# CheeseIM

**A Modular, Self-Hostable Instant Messaging System Built for High-Concurrency Evolution**

Distributed Messaging Server · Go Client SDK · CheeseWeb / CheeseDesk / CheeseBox Clients

[![Java](https://img.shields.io/badge/Java-25-orange?style=flat-square)](server/build.gradle)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-4.2.0-6DB33F?style=flat-square)](server/build.gradle)
[![Dubbo](https://img.shields.io/badge/Apache%20Dubbo-3.3.7-1890FF?style=flat-square)](server/build.gradle)
[![Go SDK](https://img.shields.io/badge/Go%20SDK-1.26-00ADD8?style=flat-square)](sdks/go/go.mod)
[![Wire](https://img.shields.io/badge/Wire-Protobuf%20TCP%2FWS-5B4FFF?style=flat-square)](server/common/common-api/src/main/proto/message_protocol.proto)
[![License](https://img.shields.io/badge/License-MIT-lightgrey?style=flat-square)](LICENSE)

[简体中文](README.md) · [Client Showcase](#client-showcase) · [Architecture](#architecture) · [Quick Start](#quick-start) · [Repository & Tests](#repository--tests) · [Documentation Map](#documentation-map)

</div>

---

- **Post-Office Domain Model**: Cleanly separates front desk (`postdesk`), directory & ledger (`postbook`), parcel depot (`postdepot`), edge connections (`postoffice`), ordering & history (`postmaster`), intranet online delivery (`postman`), and offline push (`postbox`) across both single-JVM dev and multi-node clusters.
- **Single Protobuf Wire Contract**: TCP and WebSocket share binary `message_protocol.proto` frames with zero JSON command fallbacks across web, desktop, and terminal clients.
- **Extensible Storage Layer**: **PostgreSQL** serves as the primary storage implementation (type-safe jOOQ DSL + 32-way partitioning/Citus), with pluggable MySQL 8.0+ and MongoDB adapters via `common-core` repository ports and `cheeseim.storage.type`, supporting physical business/history DB separation.

---

## Client Showcase

CheeseDesk (Go Core + Wails v3), CheeseWeb (React 19, sharing `@cheeseim/ui`), and CheeseBox (Bubble Tea TUI) interoperate in real time over the same Protobuf protocol.

<table>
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
      <sub><strong>Unified Settings (<code>@cheeseim/ui</code>)</strong> · Themes & serene wallpapers</sub>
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

## Architecture

![CheeseIM Service Overview](docs/assets/cheeseim-architecture.en.svg)

### Seven Independently Deployable Services

| Service | Responsibility | Docs |
| --- | --- | --- |
| `postdesk` | Front desk: HTTP edge, stateless HS256 token verification, `/api/server/**` S2S admin plane & post-verification rate limiting | [`ARCH`](server/services/postdesk/ARCH.md) · [`DESIGN`](server/services/postdesk/docs/DESIGN.md) |
| `postbook` | Directory & ledger: users, friends, blacklists, groups, conversation sync, delivery/read watermarks & zero-cache real-time ACLs | [`ARCH`](server/services/postbook/ARCH.md) · [`DESIGN`](server/services/postbook/docs/DESIGN.md) |
| `postdepot` | Parcel depot: object storage (S3 / Local), presigned direct upload/download, conversation authz, async thumbnails & orphan cleanup | [`ARCH`](server/services/postdepot/ARCH.md) · [`DESIGN`](server/docs/architecture/MEDIA_STORAGE.md) |
| `postoffice` | Main hall: Netty TCP/WS gateway (Epoll/KQueue), 3-pool isolation, online routes (600s TTL) & local async send | [`ARCH`](server/services/postoffice/ARCH.md) · [`DESIGN`](server/services/postoffice/docs/DESIGN.md) |
| `postmaster` | Postmaster: range-buffered `seq`, full-batch `INGRESS`, batched `HISTORY` persistence, `durableSeq` & group fanout | [`ARCH`](server/services/postmaster/ARCH.md) · [`DESIGN`](server/services/postmaster/docs/DESIGN.md) |
| `postman` | Carrier: intranet multiplexed direct push (`:5149`), AIMD circuit breaking, sharded control-event compensation & batched `OFFLINE_PUSH` | [`ARCH`](server/services/postman/ARCH.md) · [`DESIGN`](server/services/postman/docs/DESIGN.md) |
| `postbox` | Mailbox: zero-DB offline push service, Redis lease state machine, per-vendor 24-concurrency bulkhead & 5-vendor SDK routing | [`ARCH`](server/services/postbox/ARCH.md) · [`DESIGN`](server/services/postbox/docs/DESIGN.md) |

### Key Design Highlights

- **Protocol & Receipt Semantics**: Unified binary Protobuf over TCP/WS with gateway-enforced sender identity; `CHAT_SEND_ACK` (broker accepted), `CHAT_DELIVERY` (device persisted), and `CHAT_READ` (user read cursor) are strictly decoupled.
- **Monotonic Ordering & Batch Writes**: `ConversationSeqAllocator` reserves monotonic `seq` ranges via Redis Lua + primary storage; `postmaster` merges cross-conversation history batches and monotonically advances `durableSeq`.
- **Tiered Group Fanout**: Normal groups use async keyset-paginated write fanout; super-groups use read-on-pull with throttled cursor-rotated nudges to prevent hot-group write amplification.
- **Direct-Push Resilience & Offline Bulkhead**: Zero-loopback in-process dispatch in single-JVM mode and multiplexed `:5149` framed direct push with single-probe recovery in clusters; offline or unreachable messages batch into `postbox` (APNs / FCM / Huawei / Xiaomi / JPush).
- **Extensible Storage & 1M DAU Baseline**: Built with PostgreSQL as the primary implementation (`storage-jdbc` + `storage-postgres`) and extensible to MySQL 8.0+ / MongoDB via unified storage SPI (`cheeseim.storage.type` + `enabled-domains`); see [ASSESSMENT.md](server/docs/architecture/ASSESSMENT.md), [STORAGE.md](server/docs/architecture/STORAGE.md), and [BENCHMARKS.md](server/docs/architecture/BENCHMARKS.md).

<details>
<summary><strong>Expand: Persisted Message End-to-End Sequence</strong></summary>

```mermaid
sequenceDiagram
    participant S as Sender
    participant G as postoffice nodes
    participant Q as QueueAdapter (Kafka / Chronicle)
    participant M as postmaster
    participant P as postman
    participant B as postbox
    participant R as Redis
    participant DB as Storage (PostgreSQL / Pluggable)
    participant Recv as Recipient

    Note over S,G: Stateless HS256 IM Token authentication completed
    S->>G: CHAT_SEND (Protobuf)
    G->>G: LocalMessageSendService (MessageSendPipeline)
    G->>Q: sendAsync INGRESS
    par Sender acceptance
        Q-->>G: Broker ACK (async callback)
        G-->>S: CHAT_SEND_ACK / BROKER_ACCEPTED
    and Asynchronous processing
        Q-->>M: Consume INGRESS (full batch)
        M->>M: Claim inbox, prefetch mappings & bind monotonic seq
        M->>Q: Publish HISTORY
        M->>Q: Publish DELIVERY
        par Targeted online delivery
            Q-->>P: Consume DELIVERY (batch)
            P->>R: Batch read online:user:v2:{uid}
            P->>G: Multiplexed Netty direct push (:5149)
            G-->>Recv: CHAT_RECV (Protobuf)
            opt Recipient offline / unreachable
                P->>Q: Publish batch OFFLINE_PUSH
                Q-->>B: Consume OFFLINE_PUSH -> 5 vendor SDKs
            end
        and Batch history persistence
            Q-->>M: Consume HISTORY (batch)
            M->>DB: Cross-conversation batch write (history + mappings)
        end
    end
```

The `HISTORY` consumer resides in `postmaster`; broker ACK, batch history persistence, and online delivery execute asynchronously. See [infra-queue/ARCH.md](server/infra/infra-queue/ARCH.md) and [infra-queue/docs/DESIGN.md](server/infra/infra-queue/docs/DESIGN.md) for queue semantics.

</details>

---

## Quick Start

### 1. Run Two-User E2E in One Command

Prerequisites: **JDK 25 · Go 1.26.0 · Docker & Docker Compose**.

```bash
./distro/docker/run-cheesebox-e2e.sh
```

Starts a single-node MongoDB replica set, Redis, and `bootstrap-all`, then verifies **IM Token issuance → TCP auth → send & ACK → peer receive → delivery/read receipts → revoke → persisted history**. Set `CHEESEIM_E2E_KEEP_MIDDLEWARE=1` to keep middleware running after exit.

### 2. Run Server & Clients Locally

Uses **PostgreSQL** + Redis as the primary setup (apply `distro/postgres/schema-{business,history}.sql` first):

```bash
# Initialize PostgreSQL schemas
psql -h 127.0.0.1 -U postgres -d cheese_im -f distro/postgres/schema-business.sql
psql -h 127.0.0.1 -U postgres -d cheese_im -f distro/postgres/schema-history.sql

# Terminal 1: Start all-in-one server
export CHEESEIM_TOKEN_SECRET='cheeseim-dev-token-secret-change-in-production-32bytes'
export CHEESEIM_SERVER_API_SECRET='cheeseim-dev-server-secret-change-in-production-32bytes'
export CHEESEIM_STORAGE_TYPE=postgres
export CHEESEIM_POSTGRES_URL='jdbc:postgresql://127.0.0.1:5432/cheese_im'
export CHEESEIM_POSTGRES_USERNAME=postgres
export CHEESEIM_POSTGRES_PASSWORD=postgres
cd server && ./gradlew :bootstrap-all:bootRun

# Terminal 2: Launch CheeseBox TUI (defaults to Quick Dev sign-in)
cd apps/CheeseBox && go run ./cmd/cheesebox

# Optional: Launch CheeseWeb / CheeseDesk for multi-client testing
cd apps/CheeseWeb && npm run dev
cd apps/CheeseDesk && wails3 dev -config ./build/config.yml -port 9245
```

<details>
<summary><strong>Expand: Switch Storage Adapters (MySQL / MongoDB) / S2S Token Issuance</strong></summary>

Switch storage adapters via `CHEESEIM_STORAGE_TYPE` (`postgres` / `mysql` / `mongo`); see [STORAGE.md](server/docs/architecture/STORAGE.md):

```bash
# MySQL 8.0+ (apply distro/mysql/schema-{business,history}.sql first)
export CHEESEIM_STORAGE_TYPE=mysql
export CHEESEIM_MYSQL_URL='jdbc:mysql://127.0.0.1:3306/cheese_im'

# MongoDB
export CHEESEIM_STORAGE_TYPE=mongo
export MONGODB_URI='mongodb://127.0.0.1:27017/cheese_im?replicaSet=rs0'
```

Mint a stateless HS256 IM Token via the S2S admin plane:

```bash
curl -sS -X POST http://127.0.0.1:18079/api/server/tokens \
  -H 'Content-Type: application/json' \
  -H "X-IM-Server-Secret: ${CHEESEIM_SERVER_API_SECRET}" \
  -d '{"userId":"user-1","deviceId":"dev-user-1","platformId":1}'
```

</details>

| Local Endpoint | Default Address | Wire Protocol |
| --- | --- | --- |
| HTTP Control Plane | `http://127.0.0.1:18079` | REST JSON |
| TCP Gateway | `127.0.0.1:5148` | Binary Protobuf Frame |
| WebSocket Gateway | `ws://127.0.0.1:5147/ws` | Binary WebSocket Protobuf Frame |

---

## Repository & Tests

```text
CheeseIM/
├── server/          Java 25 · Spring Boot 4 · Dubbo 3 (common / infra / services / runtime, 20 submodules)
├── sdks/go/         General-purpose Go Client SDK (zero Java dependencies)
├── apps/            CheeseBox (TUI) · CheeseDesk (Go Core + Wails v3) · CheeseWeb (React 19) · shared/cheese-ui
├── distro/          Docker Compose · Helm Chart · PostgreSQL (primary) / MySQL / Mongo scripts · E2E scripts
└── docs/            Full doc index · wire protocol · deployment, observability, DLT & DR runbooks
```

```bash
cd server && ./gradlew check                              # Java server tests + 7 architecture & convention gates
cd sdks/go && go test ./... && go build ./...             # Go SDK
cd apps/CheeseBox && go test -race ./...                  # CheeseBox TUI
cd apps/CheeseDesk && go test -race ./internal/... ./cmd/... # CheeseDesk Go Core
cd apps/CheeseWeb && npm test && npm run build            # CheeseWeb
```

---

## Documentation Map

| Topic | Entrypoint |
| --- | --- |
| Full documentation index | [docs/INDEX.md](docs/INDEX.md) |
| Architecture, storage spec & benchmarks | [ASSESSMENT.md](server/docs/architecture/ASSESSMENT.md) · [STORAGE.md](server/docs/architecture/STORAGE.md) · [BENCHMARKS.md](server/docs/architecture/BENCHMARKS.md) |
| Wire protocol & TCP/WS framing | [docs/PROTOCOL.md](docs/PROTOCOL.md) · [TCP_PROTOCOL.md](server/services/postoffice/docs/TCP_PROTOCOL.md) |
| Deployment, Helm chart & client runbook | [docs/DEPLOYMENT.md](docs/DEPLOYMENT.md) · [Helm README](distro/helm/cheeseim/README.md) · [docs/CLIENT_RUNBOOK.md](docs/CLIENT_RUNBOOK.md) |
| Observability, DLT, DR & performance | [OBSERVABILITY.md](docs/OBSERVABILITY.md) · [DLT_RUNBOOK.md](docs/DLT_RUNBOOK.md) · [DISASTER_RECOVERY.md](docs/DISASTER_RECOVERY.md) · [perf README](server/perf/README.md) |
| AI coding agent guidelines | [AGENTS.md](AGENTS.md) · [server/AGENTS.md](server/AGENTS.md) |

License: [MIT](LICENSE)
