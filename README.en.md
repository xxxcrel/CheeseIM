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

[简体中文](README.md) · [Client Showcase](#client-showcase) · [Architecture & Invariants](#architecture--invariants) · [High-Concurrency Design](#high-concurrency-hot-path-design) · [Quick Start](#quick-start) · [Capabilities](#capabilities) · [Modules](#modules--repository-layout) · [Docs](#development--documentation)

</div>

---

CheeseIM separates real-time messaging along a clear **post-office domain model**:
- `postoffice` handles persistent TCP/WS connections, local async message ingress, and node-local dispatch.
- `postmaster` orchestrates ordering, history reads/writes, S2S `MessageSender`, and group fanout.
- `postman` runs inside the private intranet for batched online route lookup, multiplexed direct push, and control-event compensation.
- `postbox` runs as an isolated offline-push mailbox service integrating APNs, FCM, Huawei, Xiaomi, and JPush.
- `bootstrap-all` provides single-JVM local development (with zero-loopback in-process online delivery and zero-MongoDB runtime support), alongside independent microservices over Kafka, Redis Cluster, and MongoDB / PostgreSQL / MySQL 8.0+ in cluster mode.

```text
Client ──TCP/WS (Protobuf)──> postoffice ──INGRESS (async)──> postmaster ──DELIVERY──> postman ──> postoffice ──> Client
                                                                  │                       │
                                                                  ├─ ConversationSeqAllocator (Lua + Storage atomic increment)
                                                                  ├─ HISTORY (batch) ──> Pluggable Storage (MongoDB / PostgreSQL / MySQL)
                                                                  ├─ GROUP_FANOUT ──> keyset paginated fanout
                                                                  └─ OFFLINE_PUSH ──> postbox ──> APNs/FCM/Huawei/Xiaomi/JPush
```

---

## Client Showcase

CheeseWeb (React 19), CheeseDesk (Go Core + Wails v3 sharing the `@cheeseim/ui` design system and curated serene wallpapers), and CheeseBox (Bubble Tea TUI) interoperate in real time over the same Protobuf wire protocol.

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
      <img src="docs/assets/demo/cheeseweb-settings.jpg" alt="Unified Appearance & Wallpaper Settings" />
      <br />
      <sub><strong>Unified Settings (<code>@cheeseim/ui</code>)</strong> · Themes & curated serene wallpapers</sub>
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

## Architecture & Invariants

### Core Engineering Invariants

| Area | Design Constraint | Implementation |
| --- | --- | --- |
| **Single Wire Contract** | TCP and WebSocket share typed `message_protocol.proto` binary frames with zero JSON command fallbacks; the gateway overwrites authoritative `sender/source/platform` fields and enforces payload byte limits. | [`message_protocol.proto`](server/common/common-api/src/main/proto/message_protocol.proto) · [`ChatMessageHandler`](server/services/postoffice/src/main/java/com/cheeseocean/im/postoffice/handler/ChatMessageHandler.java) |
| **Monotonic Ordering & Idempotency** | Conversation `seq` is allocated exclusively through range-buffered `ConversationSeqAllocator` (Redis Lua + atomic storage increment); `readSeq` and `deliveredSeq` advance monotonically in batches (`_id`-only unordered `$max` bulk writes on MongoDB; dialect atomic `GREATEST` upsert on PostgreSQL / MySQL), preventing regressions and conflict retry loops. | [`ConversationSeqAllocator`](server/common/common-core/src/main/java/com/cheeseocean/im/common/core/store/sequence/conversation/ConversationSeqAllocator.java) · [`UserConversationSyncPointRepositoryImpl`](server/infra/storage-mongo/src/main/java/com/cheeseocean/im/storage/mongo/business/impl/UserConversationSyncPointRepositoryImpl.java) |
| **Pluggable Storage Engines** | Online runtime enforces a single global storage engine via `cheeseim.storage.type` (`mongo`, `postgres`, or `mysql`) with per-process domain gating (`enabled-domains`); the shared relational core uses DDL-driven jOOQ type-safe SQL DSL across PostgreSQL and MySQL, while `StorageMongoAutoConfigurationFilter` excludes all Spring Boot Mongo auto-configurations when MongoDB is unused, with unified Actuator `storage` readiness probing. | [`StorageEngineType`](server/common/common-core/src/main/java/com/cheeseocean/im/common/core/storage/StorageEngineType.java) · [`StorageMongoAutoConfigurationFilter`](server/common/common-core/src/main/java/com/cheeseocean/im/common/core/storage/StorageMongoAutoConfigurationFilter.java) · [`SqlDialect`](server/infra/storage-jdbc/src/main/java/com/cheeseocean/im/storage/jdbc/dialect/SqlDialect.java) |
| **Hot-Path Isolation & Direct-Push Resilience** | Native Netty Epoll + `SO_REUSEPORT` on Linux (KQueue on macOS, NIO fallback) with shared EventLoops; in-lease heartbeats reply directly on the EventLoop; disconnect remote Redis cleanup runs outside shard locks; `LocalAwareGatewayPushTransport` handles zero-loopback in-process delivery in single-JVM mode, while `NettyGatewayPushTransport` multiplexes cross-node pushes with separate fast-trip link failures, timeout AIMD concurrency shedding, and CAS single-probe `HALF_OPEN` recovery. | [`NettyTransportSupport`](server/services/postoffice/src/main/java/com/cheeseocean/im/postoffice/server/NettyTransportSupport.java) · [`LocalAwareGatewayPushTransport`](server/common/common-core/src/main/java/com/cheeseocean/im/common/core/gateway/LocalAwareGatewayPushTransport.java) · [`NettyGatewayPushTransport`](server/common/common-core/src/main/java/com/cheeseocean/im/common/core/gateway/NettyGatewayPushTransport.java) |
| **Redis Cluster Safety & Bounded Memory** | Cross-slot batches execute via Lettuce async fanout + `EVALSHA` (per-shard `NOSCRIPT` fallback); `uc:*` and `conv:maxSeq:*` hot cursors carry a configurable 7-day TTL backed by persistent storage; cluster `idem:*` keys use a 15-minute TTL. | [`RedisClusterSafeBatchExecutor`](server/infra/infra-state/src/main/java/com/cheeseocean/im/infra/state/redis/RedisClusterSafeBatchExecutor.java) · [`GatewayPushServer`](server/services/postoffice/src/main/java/com/cheeseocean/im/postoffice/push/GatewayPushServer.java) |
| **Fail-Closed Authorization** | Conversation access is validated from canonical IDs (`s:/n:`) and real-time group membership (`findInGroups` batch query for multi-group lists) with zero positive authorization caching. | [`ConversationPermissionServiceImpl`](server/services/business/src/main/java/com/cheeseocean/im/business/service/permission/ConversationPermissionServiceImpl.java) |
| **Build-Time Boundary Gates** | `./gradlew check` enforces 6 architecture boundary gates (History / Queue / BusinessStorage / State / ModuleDependencyGraph / PackageOwnership) plus code convention checks, blocking direct storage/driver imports from feature modules. | [`server/build.gradle`](server/build.gradle) |

### Service Overview

![CheeseIM Service Overview](docs/assets/cheeseim-architecture.en.svg)

- **Control Plane**: `api-server` fronts HTTP traffic with stateless HS256 IM Token verification (`ImTokenAuthenticator` + Redis `TokenRevocationStore`), exposes the `/api/server/**` S2S admin plane, and delegates to `business` (social / ACL / sync); history queries, revoke, and S2S message send route to `postmaster`.
- **Messaging Backbone**: `postoffice → INGRESS → postmaster → DELIVERY → postman`; `postoffice` embeds the stateless `MessageSendPipeline` for local async enqueue without an extra gateway-to-ingress Dubbo hop, while `postmaster` runs full-batch inbox claims, monotonic `seq` allocation, batched history writes, and normal-group fanout.
- **Delivery & Offline Isolation**: `postman` stays purely inside the intranet, batch-reading Redis online routes; single-JVM mode delivers directly in-process via `LocalAwareGatewayPushTransport`, while cluster mode pushes concurrently over multiplexed Netty channels (`NettyGatewayPushTransport` → `GatewayPushServer:5149`). Offline or unreachable deliveries emit batched `OFFLINE_PUSH` events consumed by the independent `postbox` service for 5-vendor push.

### Delivery & Receipt Semantics

| Ack / Receipt | Semantics | Boundary |
| --- | --- | --- |
| `CHAT_SEND_ACK / BROKER_ACCEPTED` | Entry point accepted the message into the queue with a stable `serverMsgId` | Decoupled from history persistence and peer delivery |
| `CHAT_DELIVERY` | Recipient device confirmed delivery high-watermark (after local persist in CheeseBox) | Distinct from read state |
| `CHAT_READ` | User conversation `readSeq` cursor advanced monotonically | Synchronized asynchronously to other devices |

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
    participant DB as Storage (Mongo / PG / MySQL)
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

The `HISTORY` consumer resides in `postmaster`; broker ACK, batch history persistence, and online delivery execute asynchronously. Queue semantics are documented in [infra-queue/ARCH.md](server/infra/infra-queue/ARCH.md).

</details>

---

## High-Concurrency Hot-Path Design

Full optimization trajectory, bottleneck eliminations, and 10k-connection PostgreSQL 17 empirical benchmarks in [OPTIMIZATION_PATH_AND_BENCHMARKS.md](server/docs/architecture/OPTIMIZATION_PATH_AND_BENCHMARKS.md), [MILLION_DAU_TRANSFORMATION_DESIGN.md](server/docs/architecture/MILLION_DAU_TRANSFORMATION_DESIGN.md), and [CODE_SIMPLIFICATION_DESIGN.md](server/docs/architecture/CODE_SIMPLIFICATION_DESIGN.md):

| Area | Design |
| --- | --- |
| **Redis Cluster Batching** | `RedisClusterSafeBatchExecutor` replaces cross-slot `executePipelined`; batched route `HGETALL` (`findByUsers`), login leases, caches, and ingress inbox execute via `EVALSHA` + per-shard `NOSCRIPT` fallback |
| **Storage & Login Path** | Batched `HistoryEventListener` (`batchSize=200`) merges cross-conversation writes (unordered `BulkOperations` on MongoDB / jOOQ batch upserts on PostgreSQL & MySQL) and monotonically advances `durableSeq`; PostgreSQL production DDL sets `fillfactor=70`, `reWriteBatchedInserts=true`, and ships 32-partition/Citus templates; unified single-pipeline `IngressEventListener` prefetches persisted mappings once per batch; sharded multi-worker `ReadSeq`/`DeliverySeq` bulk writers; single `findInGroups` permission batching |
| **Gateway Transport** | Native Epoll/KQueue + shared EventLoop; `LocalConnectionRegistry` isolates in-memory indexes and 1024 shard locks while `ConnectionManager` moves remote Redis I/O off-lock with async cross-node eviction; `AuthAdmissionLimiter` token bucket + `statusExecutor` isolation preventing HOL blocking; `ShardedPeriodicBatchBuffer` unifies heartbeat & Murmur3-jittered lease renewal; local async send (`sendAsync` + per-connection `max-inflight-sends-per-conn=16` 429 backpressure); `RedisDeliveryDedupStore` L1 terminal short-circuit |
| **Kafka & Chronicle Throughput** | Cluster per-topic partitions default to 64 (`ingress`/`history`/`group-fanout`/`offlinepush`) and 128 (`delivery`, `.DLT` inherits), non-2PC idempotent publishing + `AckMode.BATCH`, `groupByKey=false` batched consumers with per-record index fault isolation, non-retryable fast-path DLT, and `SmartLifecycle` graceful drain; Chronicle uses partitioned local workers with progressive backoff retry |
| **Online Delivery & Offline Mailbox** | Zero-loopback in-process delivery in single-JVM mode via `LocalAwareGatewayPushTransport`; cross-node pure binary Protobuf direct push (`GatewayPushServer :5149` + `NettyGatewayPushTransport` with 64-item batch framing, fast-trip link failures, timeout AIMD shedding, and single-probe `HALF_OPEN`) with unreachable fast-fallback to batched `OFFLINE_PUSH`; isolated `postbox` separates batch orchestration and vendor dispatch pools with per-vendor `Semaphore` bulkheads and Android OEM routing |
| **Hot-State & Shared Primitives** | 7 bounded L1 caches unified on `BoundedLocalCache`; 7-day TTL on `uc:*` / `conv:maxSeq:*`; 16-shard control-event compensation with first-pass offline convergence; throttled `SuperGroupSeqNudgeService` for super-groups; low-cardinality Micrometer metrics |

---

## Quick Start

### 1. Run the Full Two-User E2E Loop in One Command

Prerequisites: **JDK 25 · Go 1.26.0 · Docker & Docker Compose**. From the repository root:

```bash
./distro/docker/run-cheesebox-e2e.sh
```

This script starts a single-node MongoDB replica set and Redis, configures local test secrets, launches `bootstrap-all`, and runs a live two-user integration test:
**Stateless IM Token issuance → TCP auth → send & broker ACK → peer receive → delivery/read receipts → revoke → persisted history verification.**

> Services stop automatically on exit. Set `CHEESEIM_E2E_KEEP_MIDDLEWARE=1` to keep MongoDB and Redis running for interactive debugging.

### 2. Run the Server and Multi-Platform Clients (CheeseBox / CheeseWeb / CheeseDesk)

The server defaults to MongoDB (**replica set** required when Mongo transactions are enabled) + Redis, and also runs purely on PostgreSQL or MySQL 8.0+ with zero MongoDB runtime (`CHEESEIM_STORAGE_TYPE=postgres` / `mysql`):

**Terminal 1 — Start the all-in-one server (default MongoDB):**

```bash
export CHEESEIM_TOKEN_SECRET='cheeseim-dev-token-secret-change-in-production-32bytes'
export CHEESEIM_SERVER_API_SECRET='cheeseim-dev-server-secret-change-in-production-32bytes'
export MONGODB_URI='mongodb://127.0.0.1:27017/cheese_im?replicaSet=rs0'

cd server && ./gradlew :bootstrap-all:bootRun
```

<details>
<summary><strong>Expand: Start <code>bootstrap-all</code> with PostgreSQL (Zero MongoDB)</strong></summary>

Initialize the business and history schemas (MySQL 8.0+ DDL lives under `distro/mysql/`):

```bash
psql -h 127.0.0.1 -U postgres -d cheese_im -f distro/postgres/schema-business.sql
psql -h 127.0.0.1 -U postgres -d cheese_im -f distro/postgres/schema-history.sql
```

Launch `bootstrap-all` without a running MongoDB instance (optionally split history onto a dedicated homogeneous instance via `cheeseim.storage.postgres.history-url`):

```bash
export CHEESEIM_TOKEN_SECRET='cheeseim-dev-token-secret-change-in-production-32bytes'
export CHEESEIM_SERVER_API_SECRET='cheeseim-dev-server-secret-change-in-production-32bytes'
export CHEESEIM_STORAGE_TYPE=postgres
export CHEESEIM_POSTGRES_URL='jdbc:postgresql://127.0.0.1:5432/cheese_im'
export CHEESEIM_POSTGRES_USERNAME=postgres
export CHEESEIM_POSTGRES_PASSWORD=postgres

cd server && ./gradlew :bootstrap-all:bootRun
```

</details>

**Terminal 2 — Launch CheeseBox TUI:**

```bash
cd apps/CheeseBox
go run ./cmd/cheesebox
```

CheeseBox defaults to **Quick Dev** sign-in (enter a user ID / phone and optional nickname); press `F2` / `Ctrl+E` to switch to `IM Token` mode, or `F3` / `Ctrl+O` to edit API / TCP endpoints and S2S secret. Inside the workspace, use `Ctrl+K` for the command palette, `/` for interactive slash command completion, `f` to filter conversations, and `Ctrl+O` to toggle the conversation inspector.

**Optional — Launch CheeseWeb and CheeseDesk for three-client testing:**

```bash
# CheeseWeb (default http://127.0.0.1:5173/)
cd apps/CheeseWeb && npm run dev

# CheeseDesk desktop client (Go Core + Wails v3)
cd apps/CheeseDesk && wails3 dev -config ./build/config.yml -port 9245
```

| Local Endpoint | Default Address | Wire Protocol |
| --- | --- | --- |
| HTTP Control Plane | `http://127.0.0.1:18079` | REST JSON |
| TCP Real-Time Gateway | `127.0.0.1:5148` | Binary Protobuf Frame |
| WebSocket Gateway | `ws://127.0.0.1:5147/ws` | Binary WebSocket Protobuf Frame |

<details>
<summary><strong>Expand: S2S IM Token Issuance Example (curl)</strong></summary>

Application backends can mint stateless HS256 IM Tokens via `/api/server/tokens` (authenticated with `X-IM-Server-Secret`); clients present the same token to both the HTTP control plane and TCP/WS gateways:

```bash
curl -sS -X POST http://127.0.0.1:18079/api/server/tokens \
  -H 'Content-Type: application/json' \
  -H "X-IM-Server-Secret: ${CHEESEIM_SERVER_API_SECRET}" \
  -d '{"userId":"user-1","deviceId":"dev-user-1","platformId":1}'
```

See [docs/client-runbook.md](docs/client-runbook.md) for replica-set setup and troubleshooting.

</details>

---

## Capabilities

| Domain | Architecture & Features |
| --- | --- |
| **Auth & Connections** | Stateless HS256 IM Token (dual-key rotation) + Redis single-key revocation, `/api/server/**` S2S admin plane, unified TCP/WS Protobuf, EventLoop heartbeat fast-path, direct Netty kickoff |
| **Messaging & Groups** | Private chat, normal-group async keyset fanout, super-group read-on-pull, stable `serverMsgId`, range-allocated `seq`, pluggable history storage (Mongo 100-msg blocks or PostgreSQL / MySQL relational tables), single-JVM zero-loopback fast-path & cross-node direct push |
| **Pluggable Storage** | Single global online engine switching across `MongoDB`, `PostgreSQL`, and `MySQL 8.0+` with homogeneous physical business/history DB split, automatic zero-MongoDB runtime filtering, unified `storage` readiness probe, and authoritative dual-domain DDL scripts |
| **Sync & Control Events** | Conversation list/settings, seq-range pull, read snapshots, delivery/read/revoke/typing notifications, control-event cursor catch-up |
| **Social** | Friend requests/approvals, friend lists, blacklist enforcement, group membership & real-time permission queries |
| **Offline Push** | Adapters for APNs, FCM, Huawei, Xiaomi, JPush (disabled by default), Lua daily quota reservation |
| **Clients** | Go Client SDK (`engine` sync state machine & local title/nickname reconciliation), CheeseBox TUI (True-Color hairline workspace, `Ctrl+K` command palette, `/` slash menu), CheeseWeb & CheeseDesk cross-platform desktop (Go Core + Wails v3 sharing `@cheeseim/ui` and serene wallpapers), automated two-user E2E |
| **Cloud-Native & Ops** | Docker Compose / Helm Chart, Micrometer + Prometheus metrics, `ops-cli` DLT redrive, k6 & chaos scripts |

---

## Modules & Repository Layout

```text
CheeseIM/
├── server/          Java 25 · Spring Boot 4 · Dubbo 3 · Gradle (17 submodules in 4 layers)
│   ├── common/      common-api · common-core
│   ├── infra/       infra-queue · infra-state · storage-mongo · storage-jdbc · storage-postgres · storage-mysql · config
│   ├── services/    api-server · business · postoffice · postbox · postmaster · postman
│   └── runtime/     bootstrap-all · ops-cli
├── sdks/go/         General-purpose Go Client SDK (zero Java dependencies)
├── apps/CheeseBox/  Terminal IM client built on the Go SDK + local IM Token generator
├── apps/CheeseDesk/ Cross-platform lightweight desktop client (Go Core + Wails v3 + `@cheeseim/ui`)
├── apps/CheeseWeb/  Web client (React 19 + WebSocket Binary Protobuf + `@cheeseim/ui`)
├── apps/shared/     Shared cross-platform UI design system and components (`@cheeseim/ui`)
├── distro/          Docker Compose · Helm Chart · Mongo / PostgreSQL / MySQL scripts · E2E scripts
└── docs/            Protocol specs · deployment · runbooks · architecture & audits
```

### 6 Independently Deployable Services

| Service | Responsibility | Architecture Snapshot |
| --- | --- | --- |
| `api-server` | HTTP controllers, facades, stateless IM Token verification, S2S admin plane, rate limiting & idempotency | [`ARCH.md`](server/services/api-server/ARCH.md) |
| `business` | Users, friends, blacklists, groups, conversations, real-time permissions, sync cursors, control outbox | [`ARCH.md`](server/services/business/ARCH.md) |
| `postoffice` | Netty TCP/WS gateway, local async send ingress, connection lifecycle, online routes, login leases, direct-push receiver | [`ARCH.md`](server/services/postoffice/ARCH.md) |
| `postbox` | Isolated offline-push mailbox service: `OFFLINE_PUSH` consumer, push lease state machine, daily quotas, 5-vendor SDKs | [`ARCH.md`](server/services/postbox/ARCH.md) |
| `postmaster` | Full-batch `INGRESS` orchestration, monotonic `seq`, batched `HISTORY` writer, history queries, S2S `MessageSender`, normal-group fanout | [`ARCH.md`](server/services/postmaster/ARCH.md) |
| `postman` | Intranet-only online delivery: batched Redis route lookup, in-process fast-path / multiplexed Netty direct push, control compensation, batched `OFFLINE_PUSH` producer | [`ARCH.md`](server/services/postman/ARCH.md) |

<details>
<summary><strong>Expand: 11 Shared Libraries, Infrastructure Adapters & Entrypoints</strong></summary>

| Module | Role |
| --- | --- |
| `common/common-api` | Shared RPC / domain / event / enum contracts and the single Protobuf source |
| `common/common-core` | Repository / Queue / Cache / State ports, storage engine SPI & zero-Mongo auto-config filter, stateless send pipeline (`MessageSendPipeline`), `LocalAwareGatewayPushTransport` / `NettyGatewayPushTransport`, stateless IM Token codec, and `ConversationSeqAllocator` |
| `infra/infra-queue` | Kafka / Chronicle Queue runtime adapters, partition contract validation, progressive retry backoff, DLT handling |
| `infra/infra-state` | Redis runtime adapters, `RedisClusterSafeBatchExecutor`, and revocation/seq Lua scripts |
| `infra/storage-mongo` | MongoDB business and block-history storage adapter (`message_block`, business repositories & transactions, gated by `enabled-domains`) |
| `infra/storage-jdbc` | Driver-agnostic relational storage core (DDL-driven jOOQ type-safe SQL DSL, `SqlDialect` SPI, Hikari pool lifecycle, full business + history repositories, retention scheduler, and contract TCK) |
| `infra/storage-postgres` | PostgreSQL dialect adapter, dual-domain auto-configuration (shared pool or dedicated history DB), and HOT-tuned production DDL |
| `infra/storage-mysql` | MySQL 8.0+ dialect adapter, dual-domain auto-configuration, and dual-domain DDL |
| `infra/config` | Module and profile (`all-in-one` / `cluster` / `redis-cluster`) YAML configuration and `cheeseim.storage.*` wiring |
| `runtime/bootstrap-all` | Single-JVM local runner (Chronicle + Dubbo injvm + in-process direct push; supports MongoDB / PostgreSQL / MySQL + Redis) |
| `runtime/ops-cli` | Standalone CLI for inspecting and selectively redriving DLT records across all storage engines |

</details>

### Runtime Modes

| Mode | Queue & RPC | Intended Use |
| --- | --- | --- |
| `all-in-one` | Chronicle Queue + Dubbo injvm + local Redis + Mongo / PostgreSQL / MySQL | Fast local development, two-client E2E debugging, and single-node 10k benchmarks |
| `standalone` | Configurable queue + Consul + Dubbo | Running split services locally to verify service boundaries |
| `cluster` | Kafka + Consul + Dubbo + Redis Cluster/Sentinel + Mongo / PostgreSQL / MySQL | Multi-replica deployment, capacity testing, and failover drills |

---

## Development & Documentation

### Build & Verification Commands

```bash
# Full Java verification suite + architecture boundary & code convention gates
cd server && ./gradlew check

# Go SDK tests & build
cd sdks/go && go test ./... && go build ./...

# CheeseBox TUI tests & build
cd apps/CheeseBox && go test -race ./... && go build ./...

# CheeseDesk Go Core tests
cd apps/CheeseDesk && go test -race ./internal/... ./cmd/...

# CheeseWeb tests & build
cd apps/CheeseWeb && npm test && npm run build
```

### Documentation Map

| Topic | Entrypoint |
| --- | --- |
| Full documentation map & status | [docs/INDEX.md](docs/INDEX.md) |
| Architecture, optimization path & benchmarks | [ASSESSMENT.md](server/docs/architecture/ASSESSMENT.md) · [OPTIMIZATION_PATH_AND_BENCHMARKS.md](server/docs/architecture/OPTIMIZATION_PATH_AND_BENCHMARKS.md) · [STORAGE_ARCHITECTURE_AND_HARDENING_DESIGN.md](server/docs/architecture/STORAGE_ARCHITECTURE_AND_HARDENING_DESIGN.md) · [MILLION_DAU_TRANSFORMATION_DESIGN.md](server/docs/architecture/MILLION_DAU_TRANSFORMATION_DESIGN.md) · [CODE_SIMPLIFICATION_DESIGN.md](server/docs/architecture/CODE_SIMPLIFICATION_DESIGN.md) |
| Review & remediation ledger | [review-remediation-plan-2026-09-30.md](docs/review-remediation-plan-2026-09-30.md) |
| Wire protocol & TCP/WS framing | [docs/PROTOCOL.md](docs/PROTOCOL.md) · [TCP_PROTOCOL.md](server/services/postoffice/docs/TCP_PROTOCOL.md) |
| Client debugging & E2E runbook | [docs/client-runbook.md](docs/client-runbook.md) |
| Deployment modes & Helm chart | [docs/DEPLOYMENT.md](docs/DEPLOYMENT.md) · [Helm README](distro/helm/cheeseim/README.md) |
| Observability, DLT, DR & performance | [observability.md](docs/observability.md) · [dlt-runbook.md](docs/dlt-runbook.md) · [disaster-recovery.md](docs/disaster-recovery.md) · [perf README](server/perf/README.md) · [10k TCP Benchmark Guide](server/perf/tcp-1w/README.md) |
| Architecture diagrams (ZH / EN / HTML) | [cheeseim-architecture.svg](docs/assets/cheeseim-architecture.svg) · [cheeseim-architecture.en.svg](docs/assets/cheeseim-architecture.en.svg) · [cheeseim-architecture.html](docs/assets/cheeseim-architecture.html) |
| AI coding agent guidelines | [AGENTS.md](AGENTS.md) |

License: [MIT](LICENSE)
