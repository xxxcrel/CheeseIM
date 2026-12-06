<div align="center">

# CheeseIM

**A Modular, Self-Hostable Instant Messaging System Built for High-Concurrency Evolution**

Java 25 Distributed Messaging Server · Go Client SDK · CheeseBox TUI

[![Java](https://img.shields.io/badge/Java-25-orange?style=flat-square)](server/build.gradle)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-4.2.0-6DB33F?style=flat-square)](server/build.gradle)
[![Dubbo](https://img.shields.io/badge/Apache%20Dubbo-3.3.7-1890FF?style=flat-square)](server/build.gradle)
[![Go SDK](https://img.shields.io/badge/Go%20SDK-1.26-00ADD8?style=flat-square)](sdks/go/go.mod)
[![Wire](https://img.shields.io/badge/Wire-Protobuf%20TCP%2FWS-5B4FFF?style=flat-square)](server/common/common-api/src/main/proto/message_protocol.proto)
[![License](https://img.shields.io/badge/License-MIT-lightgrey?style=flat-square)](LICENSE)

[简体中文](README.md) · [Architecture & Invariants](#architecture--invariants) · [High-Concurrency Design](#high-concurrency-hot-path-design) · [Quick Start](#quick-start) · [Capabilities](#capabilities) · [Modules](#modules--repository-layout) · [Docs](#development--documentation)

</div>

---

CheeseIM splits real-time messaging along a clear **post-office domain model**: `postoffice` handles persistent TCP/WS connections and node-local dispatch, `postbox` accepts messages and serves history queries, `postmaster` orchestrates ordering, block persistence, and group fanout, and `postman` handles targeted online routing and offline push compensation. The same codebase runs in a single JVM (`bootstrap-all`) for local development and as independent microservices over Kafka, Redis Cluster, and MongoDB in cluster mode.

```text
Client ──TCP/WS (Protobuf)──> postoffice ──> postbox ──INGRESS──> postmaster ──DELIVERY──> postman ──> postoffice ──> Client
                                                                       │                       │
                                                                       ├─ ConversationSeqAllocator (Lua + Mongo $inc)
                                                                       ├─ HISTORY ──> Mongo 100-msg block storage
                                                                       └─ GROUP_FANOUT ──> keyset paginated fanout
```

---

## Architecture & Invariants

### Core Engineering Invariants

| Area | Design Constraint | Implementation |
| --- | --- | --- |
| **Single Wire Contract** | TCP and WebSocket share typed `message_protocol.proto` binary frames with zero JSON command fallbacks; the gateway overwrites authoritative `sender/source/platform` fields and enforces payload byte limits. | [`message_protocol.proto`](server/common/common-api/src/main/proto/message_protocol.proto) · [`ChatMessageHandler`](server/services/postoffice/src/main/java/com/cheeseocean/im/postoffice/handler/ChatMessageHandler.java) |
| **Monotonic Ordering & Idempotency** | Conversation `seq` is allocated exclusively through range-buffered `ConversationSeqAllocator` (Redis Lua + Mongo `$inc`); `readSeq` and `deliveredSeq` advance via `_id`-only unordered Mongo `$max` bulk writes, preventing regressions and E11000 retry loops. | [`ConversationSeqAllocator`](server/common/common-core/src/main/java/com/cheeseocean/im/common/core/store/sequence/conversation/ConversationSeqAllocator.java) · [`UserConversationSyncPointRepositoryImpl`](server/infra/storage-business/src/main/java/com/cheeseocean/im/common/core/business/mongo/impl/UserConversationSyncPointRepositoryImpl.java) |
| **Hot-Path Isolation** | Native Netty Epoll + `SO_REUSEPORT` on Linux (KQueue on macOS, NIO fallback) with shared EventLoops; in-lease heartbeats reply directly on the EventLoop; disconnect remote Redis cleanup runs outside shard locks; `KICKOFF` uses a dedicated control priority queue. | [`NettyTransportSupport`](server/services/postoffice/src/main/java/com/cheeseocean/im/postoffice/server/NettyTransportSupport.java) · [`NodeDeliveryPoller`](server/services/postoffice/src/main/java/com/cheeseocean/im/postoffice/delivery/NodeDeliveryPoller.java) |
| **Redis Cluster Safety & Bounded Memory** | Cross-slot batches execute via Lettuce async fanout + `EVALSHA` (per-shard `NOSCRIPT` fallback); terminal `delivery:pending` entries immediately `HDEL event` with a 10-minute TTL; `uc:*` hot cursors carry a configurable 7-day TTL backed by MongoDB. | [`RedisClusterSafeBatchExecutor`](server/infra/infra-state/src/main/java/com/cheeseocean/im/infra/state/redis/RedisClusterSafeBatchExecutor.java) · [`RedisNodeDeliveryPendingStore`](server/services/postman/src/main/java/com/cheeseocean/im/postman/state/RedisNodeDeliveryPendingStore.java) |
| **Fail-Closed Authorization** | Conversation access is validated from canonical IDs (`s:/n:`) and real-time group membership (`findInGroups` batch query for multi-group lists) with zero positive authorization caching. | [`ConversationPermissionServiceImpl`](server/services/business/src/main/java/com/cheeseocean/im/business/service/permission/ConversationPermissionServiceImpl.java) |
| **Build-Time Boundary Gates** | `./gradlew check` enforces 4 architecture boundary gates (History / Queue / BusinessStorage / State) plus code convention checks, blocking direct storage/driver imports from feature modules. | [`server/build.gradle`](server/build.gradle) |

### Service Overview

![CheeseIM Service Overview](docs/assets/cheeseim-architecture.en.svg)

- **Control Plane**: `api-server` fronts HTTP traffic, delegating to `authcenter` (auth / WS tickets) and `business` (social / ACL / sync); history and revoke route to `postbox` and `postmaster`.
- **Messaging Backbone**: `postoffice → postbox → INGRESS → postmaster → DELIVERY → postman`; `postmaster` runs batch inbox claims, monotonic `seq` allocation, block history writes, and normal-group fanout.
- **Delivery & Fallback**: `postman` reads Redis online routes directly and enqueues to each `gatewayNode`; `postoffice` drains via sharded workers, falling back to 5-vendor offline push.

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
    participant B as postbox
    participant Q as QueueAdapter (Kafka / Chronicle)
    participant M as postmaster
    participant P as postman
    participant R as Redis
    participant DB as MongoDB
    participant Recv as Recipient

    Note over S,G: One-time WS ticket authentication completed
    S->>G: CHAT_SEND (Protobuf)
    G->>B: MessageSender.sendMessage
    B->>Q: Publish INGRESS
    par Sender acceptance
        Q-->>B: Publish confirmed
        B-->>G: Stable serverMsgId
        G-->>S: CHAT_SEND_ACK / BROKER_ACCEPTED
    and Asynchronous processing
        Q-->>M: Consume INGRESS (full batch)
        M->>M: Claim inbox & bind monotonic conversation seq
        M->>Q: Publish HISTORY
        M->>Q: Publish DELIVERY
        par Targeted online delivery
            Q-->>P: Consume DELIVERY
            P->>R: Direct read online:user:v2:{uid}
            P->>R: Enqueue delivery:node:{gatewayNode}
            G->>R: CLAIM_BATCH (control priority -> ready)
            G-->>Recv: CHAT_RECV (Protobuf)
        and Block history persistence
            Q-->>M: Consume HISTORY
            M->>DB: Unordered BulkWrite (100-msg blocks + id mappings)
        end
    end
```

The `HISTORY` consumer resides in `postmaster`; broker ACK, block persistence, and online delivery execute asynchronously. Queue semantics are documented in [infra-queue/ARCH.md](server/infra/infra-queue/ARCH.md).

</details>

---

## High-Concurrency Hot-Path Design

Full architecture specification in [MILLION_SCALE_REDESIGN.md](server/docs/architecture/MILLION_SCALE_REDESIGN.md):

| Area | Design |
| --- | --- |
| **Redis Cluster Batching** | `RedisClusterSafeBatchExecutor` replaces cross-slot `executePipelined`; routes, login leases, caches, and ingress inbox execute via `EVALSHA` + per-shard `NOSCRIPT` fallback |
| **Storage & Login Path** | `updateReadSeq` uses `_id`-only `$max` unordered bulk writes; sharded multi-worker `ReadSeq`/`DeliverySeq` bulk writers; deterministic `eventId` + 7-day TTL for delivery control events; batched group `advanceUserMaxSeqBatch`; single `findInGroups` permission batching |
| **Gateway Transport** | Native Epoll/KQueue + shared EventLoop; OS autotuned socket buffers, `backlog=16384`, WS zlib compression off by default, 15s pre-auth timeout, `@Sharable` handler reuse; lock-free remote Redis cleanup; EventLoop heartbeat fast-path; Murmur3 jittered lease renewal |
| **Kafka Throughput Model** | Per-topic partition configuration (`.DLT` inherits main topic count); configurable non-2PC idempotent publishing and `AckMode.BATCH`; `groupByKey=false` full-batch delivery on `IngressEventListener` |
| **Concurrent Delivery Plane** | Dedicated `KICKOFF` control priority queue, `CLAIM_BATCH` (64/batch) + adaptive backoff (1–20ms), isolated control worker + user-sharded concurrent delivery workers; direct Redis route reader in `postman`; `delivery:pending` terminal payload eviction & 10-minute TTL |
| **Hot-State Governance & Metrics** | 7-day TTL on `uc:*` / `conv:maxSeq:*`, exponential idle backoff in `ControlEventDeliveryScheduler`, jittered exponential backoff in `ConversationSeqAllocator`, low-cardinality gateway & delivery batch metrics |

---

## Quick Start

### 1. Run the Full Two-User E2E Loop in One Command

Prerequisites: **JDK 25 · Go 1.26.0 · Docker & Docker Compose**. From the repository root:

```bash
./distro/docker/run-cheesebox-e2e.sh
```

This script starts a single-node MongoDB replica set and Redis, configures local test secrets, launches `bootstrap-all`, and runs a live two-user integration test:
**Login → WS ticket → TCP auth → send & broker ACK → peer receive → delivery/read receipts → revoke → persisted history verification.**

> Services stop automatically on exit. Set `CHEESEIM_E2E_KEEP_MIDDLEWARE=1` to keep MongoDB and Redis running for interactive debugging.

### 2. Interactive Chat with CheeseBox TUI

Start an initialized MongoDB **replica set** and Redis (conversation creation uses MongoDB transactions, so a non-replica-set standalone MongoDB is insufficient):

**Terminal 1 — Start the all-in-one server:**

```bash
export CHEESEIM_AUTH_JWT_SECRET='local-jwt-secret-at-least-32-bytes'
export CHEESEIM_LOGIN_ASSERTION_ENABLED=true
export CHEESEIM_LOGIN_ASSERTION_SECRET='local-integration-secret-at-least-32-bytes'
export MONGODB_URI='mongodb://127.0.0.1:27017/cheese_im?replicaSet=rs0'

cd server && ./gradlew :bootstrap-all:bootRun
```

**Terminal 2 — Mint a one-time assertion and launch CheeseBox:**

```bash
export CHEESEIM_LOGIN_ASSERTION_SECRET='local-integration-secret-at-least-32-bytes'
cd apps/CheeseBox
go run ./cmd/dev-assertion -user user-1
go run ./cmd/cheesebox
```

Sign in with `user-1` and the generated assertion (single-use, 60s TTL). Open a second terminal as `user-2` and run `/chat user-1` to exchange live messages.

| Local Endpoint | Default Address | Wire Protocol |
| --- | --- | --- |
| HTTP Control Plane | `http://127.0.0.1:18079` | REST JSON |
| TCP Real-Time Gateway | `127.0.0.1:5148` | Binary Protobuf Frame |
| WebSocket Gateway | `ws://127.0.0.1:5147/ws` | Binary WebSocket Protobuf Frame |

<details>
<summary><strong>Expand: HTTP Login & WS Ticket Examples (curl)</strong></summary>

Server login requires a signed `identityAssertion`; supplying `userId` alone is rejected:

```bash
curl -sS -X POST http://127.0.0.1:18079/api/auth/login \
  -H 'Content-Type: application/json' \
  -d "{\"userId\":\"user-1\",\"identityAssertion\":\"${IDENTITY_ASSERTION}\",\"platformId\":1,\"deviceId\":\"dev-user-1\",\"clientVersion\":\"dev\"}"

# Exchange accessToken for a single-use connection ticket
curl -sS -X POST http://127.0.0.1:18079/api/im/ws-ticket \
  -H "Authorization: Bearer ${ACCESS_TOKEN}"
```

See [docs/client-runbook.md](docs/client-runbook.md) for replica-set setup and troubleshooting.

</details>

---

## Capabilities

| Domain | Architecture & Features |
| --- | --- |
| **Auth & Connections** | Trusted assertion + jti replay protection, refresh family rotation & reuse detection, one-time WS ticket, unified TCP/WS Protobuf, EventLoop heartbeat fast-path, priority kickoff |
| **Messaging & Groups** | Private chat, normal-group async keyset fanout, super-group read-on-pull, stable `serverMsgId`, range-allocated `seq`, 100-msg block history, node-targeted delivery |
| **Sync & Control Events** | Conversation list/settings, seq-range pull, read snapshots, delivery/read/revoke/typing notifications, control-event cursor catch-up |
| **Social** | Friend requests/approvals, friend lists, blacklist enforcement, group membership & real-time permission queries |
| **Offline Push** | Adapters for APNs, FCM, Huawei, Xiaomi, JPush (disabled by default), Lua daily quota reservation |
| **Clients** | Go Client SDK, CheeseBox TUI text messaging, automated two-user E2E |
| **Cloud-Native & Ops** | Docker Compose / Helm Chart, Micrometer + Prometheus metrics, `ops-cli` DLT redrive, k6 & chaos scripts |

---

## Modules & Repository Layout

```text
CheeseIM/
├── server/          Java 25 · Spring Boot 4 · Dubbo 3 · Gradle (16 submodules in 4 layers)
│   ├── common/      common-api · common-core
│   ├── infra/       infra-queue · infra-state · storage-history · storage-business · config
│   ├── services/    api-server · authcenter · business · postoffice · postbox · postmaster · postman
│   └── runtime/     bootstrap-all · ops-cli
├── sdks/go/         General-purpose Go Client SDK (zero Java dependencies)
├── apps/CheeseBox/  Terminal IM client built on the Go SDK + local assertion tool
├── distro/          Docker Compose · Helm Chart · Mongo migrations · E2E scripts
└── docs/            Protocol specs · deployment · runbooks · architecture & audits
```

### 7 Independently Deployable Services

| Service | Responsibility | Architecture Snapshot |
| --- | --- | --- |
| `api-server` | HTTP controllers, facades, auth principal resolution, rate limiting & idempotency | [`ARCH.md`](server/services/api-server/ARCH.md) |
| `authcenter` | Assertion login, JWT / refresh token families, session state, and WS tickets | [`ARCH.md`](server/services/authcenter/ARCH.md) |
| `business` | Users, friends, blacklists, groups, conversations, real-time permissions, sync cursors, control outbox | [`ARCH.md`](server/services/business/ARCH.md) |
| `postoffice` | Netty TCP/WS gateway, connection lifecycle, online routes, login leases, node delivery consumer | [`ARCH.md`](server/services/postoffice/ARCH.md) |
| `postbox` | Message send ingress, send inbox idempotency, `INGRESS` publishing, history queries | [`ARCH.md`](server/services/postbox/ARCH.md) |
| `postmaster` | Full-batch `INGRESS` orchestration, monotonic `seq`, `HISTORY` block writer, normal-group fanout | [`ARCH.md`](server/services/postmaster/ARCH.md) |
| `postman` | Direct Redis route lookup, delivery outcome aggregation, control compensation, 5-vendor offline push | [`ARCH.md`](server/services/postman/ARCH.md) |

<details>
<summary><strong>Expand: 9 Shared Libraries, Infrastructure Adapters & Entrypoints</strong></summary>

| Module | Role |
| --- | --- |
| `common/common-api` | Shared RPC / domain / event / enum contracts and the single Protobuf source |
| `common/common-core` | Repository / Queue / Cache / State ports, models, and `ConversationSeqAllocator` |
| `infra/infra-queue` | Kafka / Chronicle Queue runtime adapters, partition contract validation, DLT handling |
| `infra/infra-state` | Redis / RocksDB adapters, `RedisClusterSafeBatchExecutor`, and node-queue Lua scripts |
| `infra/storage-history` | MongoDB block history (`message_block`) and ID mapping (`message_id_mapping`) persistence |
| `infra/storage-business` | MongoDB persistence for users, friends, groups, conversations, sync points, control events |
| `infra/config` | Module and profile (`all-in-one` / `cluster` / `redis-cluster`) YAML configuration |
| `runtime/bootstrap-all` | Single-JVM local development runner (Chronicle + Dubbo injvm; requires Mongo & Redis) |
| `runtime/ops-cli` | Standalone CLI for inspecting and selectively redriving DLT records |

</details>

### Runtime Modes

| Mode | Queue & RPC | Intended Use |
| --- | --- | --- |
| `all-in-one` | Chronicle Queue + Dubbo injvm + local Redis/Mongo | Fast local development and two-client E2E debugging |
| `standalone` | Configurable queue + Consul + Dubbo | Running split services locally to verify service boundaries |
| `cluster` | Kafka + Consul + Dubbo + Redis Cluster/Sentinel + Mongo replica/sharded | Multi-replica deployment, capacity testing, and failover drills |

---

## Development & Documentation

### Build & Verification Commands

```bash
# Full Java verification suite + architecture boundary & code convention gates
cd server && ./gradlew check

# Go SDK tests & build
cd sdks/go && go test ./... && go build ./...

# CheeseBox TUI tests & build
cd apps/CheeseBox && go test ./... && go build ./...
```

### Documentation Map

| Topic | Entrypoint |
| --- | --- |
| Full documentation map & status | [docs/INDEX.md](docs/INDEX.md) |
| Architecture assessment & million-scale redesign | [ASSESSMENT.md](server/docs/architecture/ASSESSMENT.md) · [MILLION_SCALE_REDESIGN.md](server/docs/architecture/MILLION_SCALE_REDESIGN.md) |
| Review & remediation ledger | [review-remediation-plan-2026-09-30.md](docs/review-remediation-plan-2026-09-30.md) |
| Wire protocol & TCP/WS framing | [docs/PROTOCOL.md](docs/PROTOCOL.md) · [TCP_PROTOCOL.md](server/services/postoffice/docs/TCP_PROTOCOL.md) |
| Client debugging & E2E runbook | [docs/client-runbook.md](docs/client-runbook.md) |
| Deployment modes & Helm chart | [docs/DEPLOYMENT.md](docs/DEPLOYMENT.md) · [Helm README](distro/helm/cheeseim/README.md) |
| Observability, DLT, DR & performance | [observability.md](docs/observability.md) · [dlt-runbook.md](docs/dlt-runbook.md) · [disaster-recovery.md](docs/disaster-recovery.md) · [perf README](server/perf/README.md) |
| Architecture diagrams (ZH / EN / HTML) | [cheeseim-architecture.svg](docs/assets/cheeseim-architecture.svg) · [cheeseim-architecture.en.svg](docs/assets/cheeseim-architecture.en.svg) · [cheeseim-architecture.html](docs/assets/cheeseim-architecture.html) |
| AI coding agent guidelines | [AGENTS.md](AGENTS.md) |

License: [MIT](LICENSE)
