<div align="center">

# CheeseIM

**A Modular, Self-Hostable Instant Messaging System Built for High-Concurrency Evolution**

Java 17 Distributed Messaging Server · Go Client SDK · CheeseBox TUI

[![Java](https://img.shields.io/badge/Java-17-orange?style=flat-square)](server/build.gradle)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.2.4-6DB33F?style=flat-square)](server/build.gradle)
[![Dubbo](https://img.shields.io/badge/Apache%20Dubbo-3.2.8-1890FF?style=flat-square)](server/build.gradle)
[![Go SDK](https://img.shields.io/badge/Go%20SDK-1.24-00ADD8?style=flat-square)](sdks/go/go.mod)
[![Wire](https://img.shields.io/badge/Wire-Protobuf%20TCP%2FWS-5B4FFF?style=flat-square)](server/common-api/src/main/proto/message_protocol.proto)
[![License](https://img.shields.io/badge/License-MIT-lightgrey?style=flat-square)](LICENSE)

[简体中文](README.md) · [Architecture & Invariants](#architecture--invariants) · [Million-Scale Design](#million-scale-evolution-design) · [Quick Start](#quick-start) · [Capabilities & Scope](#capabilities--verification-boundaries) · [Modules](#modules--repository-layout) · [Docs](#development--documentation)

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

> **Project Status**: Core messaging flows, the million-scale architectural redesign (`M1M-01 ~ M1M-06`), and 4 Gradle architecture boundary gates are implemented and verified by deterministic unit tests and local E2E runs. Real multi-node 1M-connection load testing and distributed chaos drills have not yet been executed; see [ASSESSMENT.md](server/docs/architecture/ASSESSMENT.md) and the [Remediation Plan](docs/review-remediation-plan-2026-09-30.md) for explicit verification boundaries.

---

## Architecture & Invariants

### Core Engineering Invariants

| Area | Design Constraint | Implementation |
| --- | --- | --- |
| **Single Wire Contract** | TCP and WebSocket share typed `message_protocol.proto` binary frames with zero JSON command fallbacks; the gateway overwrites authoritative `sender/source/platform` fields and enforces payload byte limits. | [`message_protocol.proto`](server/common-api/src/main/proto/message_protocol.proto) · [`ChatMessageHandler`](server/postoffice/src/main/java/com/cheeseocean/im/postoffice/handler/ChatMessageHandler.java) |
| **Monotonic Ordering & Idempotency** | Conversation `seq` is allocated exclusively through range-buffered `ConversationSeqAllocator` (Redis Lua + Mongo `$inc`); `readSeq` and `deliveredSeq` advance via `_id`-only unordered Mongo `$max` bulk writes, preventing regressions and E11000 retry loops. | [`ConversationSeqAllocator`](server/common-core/src/main/java/com/cheeseocean/im/common/core/store/sequence/conversation/ConversationSeqAllocator.java) · [`UserConversationSyncPointRepositoryImpl`](server/storage-business/src/main/java/com/cheeseocean/im/common/core/business/mongo/impl/UserConversationSyncPointRepositoryImpl.java) |
| **Hot-Path Isolation** | Native Netty Epoll + `SO_REUSEPORT` on Linux (KQueue on macOS, NIO fallback) with shared EventLoops; in-lease heartbeats reply directly on the EventLoop; disconnect remote Redis cleanup runs outside shard locks; `KICKOFF` uses a dedicated control priority queue. | [`NettyTransportSupport`](server/postoffice/src/main/java/com/cheeseocean/im/postoffice/server/NettyTransportSupport.java) · [`NodeDeliveryPoller`](server/postoffice/src/main/java/com/cheeseocean/im/postoffice/delivery/NodeDeliveryPoller.java) |
| **Redis Cluster Safety & Bounded Memory** | Cross-slot batches execute via Lettuce async fanout + `EVALSHA` (per-shard `NOSCRIPT` fallback); terminal `delivery:pending` entries immediately `HDEL event` with a 10-minute TTL; `uc:*` hot cursors carry a configurable 7-day TTL backed by MongoDB. | [`RedisClusterSafeBatchExecutor`](server/infra-state/src/main/java/com/cheeseocean/im/infra/state/redis/RedisClusterSafeBatchExecutor.java) · [`RedisNodeDeliveryPendingStore`](server/postman/src/main/java/com/cheeseocean/im/postman/state/RedisNodeDeliveryPendingStore.java) |
| **Fail-Closed Authorization** | Conversation access is validated from canonical IDs (`s:/n:`) and real-time group membership (`findInGroups` batch query for multi-group lists) with zero positive authorization caching. | [`ConversationPermissionServiceImpl`](server/business/src/main/java/com/cheeseocean/im/business/service/permission/ConversationPermissionServiceImpl.java) |
| **Build-Time Boundary Gates** | `./gradlew check` enforces 4 module-boundary checks (History / Queue / BusinessStorage / State), blocking feature modules from bypassing ports to import storage or Redis/RocksDB drivers directly. | [`server/build.gradle`](server/build.gradle) |

### Service Overview

![CheeseIM Service Overview: HTTP control plane, async messaging backbone, targeted online delivery, and shared infrastructure](docs/assets/cheeseim-architecture.svg)

> **How to read this diagram**: Solid lines indicate synchronous transport / RPC, dashed lines indicate async queues, and gray nodes denote shared storage or external push vendors. This is a logical service view rather than a mandatory per-process deployment layout.

1. **Control Plane**: Clients authenticate, request one-time WS tickets, manage social relationships, and run incremental sync via `api-server`. Auth lives in `authcenter`, domain data & permissions in `business`, and history/revoke queries route to `postbox` and `postmaster`.
2. **Messaging Backbone**: Messages flow through `postoffice → postbox → INGRESS → postmaster → DELIVERY → postman`. `postmaster` consumes full multi-key batches, claims the ingress inbox, allocates monotonic conversation `seq`, and advances hot/persisted watermarks.
3. **Targeted Delivery & Offline Catch-Up**: `postman` reads online routes directly from Redis via `DirectRedisOnlineRouteReader` (falling back to Dubbo when Redis is absent) and pushes into each `gatewayNode`'s queue; `postoffice` drains via `CLAIM_BATCH` across user-sharded workers, triggering vendor offline push only when a user is offline or all nodes fail.

### What Does Message Success Mean?

| Ack / Receipt | Guaranteed | Not Yet Guaranteed |
| --- | --- | --- |
| `CHAT_SEND_ACK / BROKER_ACCEPTED` | Entry point accepted the message into the queue with a stable `serverMsgId` | History persisted to MongoDB or received by peer |
| Device delivery receipt `CHAT_DELIVERY` | Recipient device explicitly confirmed delivery high-watermark (after local persist in CheeseBox) | Read by the user |
| Read receipt `CHAT_READ` | User conversation `readSeq` cursor advanced monotonically | Rendered on every active device |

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

The `HISTORY` consumer resides in `postmaster`; sender ACK, history persistence, and online delivery proceed asynchronously without assuming persistence completes before delivery. Kafka and Chronicle share the same queue port with different durability guarantees; see [infra-queue/ARCH.md](server/infra-queue/ARCH.md).

</details>

---

## Million-Scale Evolution Design

Core bottlenecks identified for 1M-connection / high-throughput scale have been redesigned and verified at the code and deterministic test level (full architecture spec, pre-implementation review, and tiered acceptance criteria in [MILLION_SCALE_REDESIGN.md](server/docs/architecture/MILLION_SCALE_REDESIGN.md)):

| Workstream | Key Redesign | Code-Level Status |
| --- | --- | --- |
| **M1M-01 · Redis Cluster Batching** | `RedisClusterSafeBatchExecutor` replaces cross-slot `executePipelined`; routes, login leases, caches, and ingress inbox execute via `EVALSHA` + per-shard `NOSCRIPT` fallback | Implemented & unit-tested |
| **M1M-02 · Storage & Login N+1** | Eliminated `updateReadSeq` E11000 loop via `_id` + `$max` bulk writes; sharded multi-worker `ReadSeq`/`DeliverySeq` bulk writers; deterministic `eventId` + 7-day TTL for delivery control events; batched group `advanceUserMaxSeqBatch`; single `findInGroups` permission batching | Implemented & unit-tested |
| **M1M-03 · C100K+ Gateway Transport** | Native Epoll/KQueue + shared EventLoop; OS autotuned socket buffers, `backlog=16384`, WS zlib compression off by default, 15s pre-auth timeout, `@Sharable` handler reuse; lock-free remote Redis cleanup; EventLoop heartbeat fast-path; Murmur3 jittered lease renewal | Implemented & unit-tested |
| **M1M-04 · Kafka Throughput Model** | Per-topic partition overrides (`.DLT` inherits main topic count); configurable non-2PC idempotent publishing and `AckMode.BATCH`; `groupByKey=false` full-batch delivery on `IngressEventListener` | Implemented & unit-tested |
| **M1M-05 · Concurrent Delivery Plane** | Dedicated `KICKOFF` control priority queue, `CLAIM_BATCH` (64/batch) + adaptive backoff (1–20ms), isolated control worker + user-sharded concurrent delivery workers; direct Redis route reader in `postman`; `delivery:pending` terminal payload eviction & 10-minute TTL | Implemented & unit-tested |
| **M1M-06 · Hot-State Hygiene & Metrics** | Configurable 7-day TTL on `uc:*` / `conv:maxSeq:*`, exponential idle backoff in `ControlEventDeliveryScheduler`, jittered exponential backoff in `ConversationSeqAllocator`, low-cardinality gateway & delivery batch metrics | Implemented & unit-tested |

> **Verification Boundary**: The table above covers **Tier-A deterministic code verification**. **Tier-B real-cluster verification** (3-master Redis Cluster, sharded MongoDB, 10-node Linux Epoll 1M-connection soak & chaos drills) and Phase-2 direct `postman → postoffice` streaming push remain ahead for real distributed test environments.

---

## Quick Start

### 1. Run the Full Two-User E2E Loop in One Command

Prerequisites: **JDK 17 · Go 1.24.2 · Docker & Docker Compose**. From the repository root:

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

## Capabilities & Verification Boundaries

| Domain | Implemented Today | Known Gaps / Ongoing Verification |
| --- | --- | --- |
| **Auth & Connections** | Trusted assertion + jti replay protection, refresh family rotation & reuse detection, one-time WS ticket, unified TCP/WS Protobuf, EventLoop heartbeat fast-path, priority kickoff | Security cache monotonic version, concurrent device revocation, and cluster failover drills |
| **Messaging & Groups** | Private chat, normal-group async keyset fanout, super-group read-on-pull, stable `serverMsgId`, range-allocated `seq`, 100-msg block history, node-targeted delivery | Exact unread cold recovery, legacy ID mapping migration, cross-resource recovery |
| **Sync & Control Events** | Conversation list/settings, seq-range pull, read snapshots, delivery/read/revoke/typing notifications, cursor catch-up | SDK event overflow handling, connection generation fencing, control snapshot restore |
| **Social** | Friend requests/approvals, friend lists, blacklist enforcement, group membership & permission queries | Global user receive-preference write path |
| **Offline Push** | Real SDK adapters for APNs, FCM, Huawei, Xiaomi, JPush (disabled by default), Lua daily quota reservation | Live vendor credentials, canonical payload alignment, and retry-lease loop |
| **Clients** | Go Client SDK, CheeseBox TUI text messaging, automated two-user E2E | Rich-media upload credentials and TUI media rendering |
| **Operations** | Docker / Helm baseline, Micrometer + Prometheus metrics, `ops-cli` DLT redrive, k6 & chaos scripts | Deployment baselines do not substitute for live multi-node 1M capacity soak tests |

---

## Modules & Repository Layout

```text
CheeseIM/
├── server/          Java 17 · Spring Boot 3 · Dubbo 3 · Gradle (16 submodules)
├── sdks/go/         General-purpose Go Client SDK (zero Java dependencies)
├── apps/CheeseBox/  Terminal IM client built on the Go SDK + local assertion tool
├── distro/          Docker Compose · Helm Chart · Mongo migrations · E2E scripts
└── docs/            Protocol specs · deployment · runbooks · architecture & audits
```

### 7 Independently Deployable Services

| Service | Responsibility | Architecture Snapshot |
| --- | --- | --- |
| `api-server` | HTTP controllers, facades, auth principal resolution, rate limiting & idempotency | [`ARCH.md`](server/api-server/ARCH.md) |
| `authcenter` | Assertion login, JWT / refresh token families, session state, and WS tickets | [`ARCH.md`](server/authcenter/ARCH.md) |
| `business` | Users, friends, blacklists, groups, conversations, real-time permissions, sync cursors, control outbox | [`ARCH.md`](server/business/ARCH.md) |
| `postoffice` | Netty TCP/WS gateway, connection lifecycle, online routes, login leases, node delivery consumer | [`ARCH.md`](server/postoffice/ARCH.md) |
| `postbox` | Message send ingress, send inbox idempotency, `INGRESS` publishing, history queries | [`ARCH.md`](server/postbox/ARCH.md) |
| `postmaster` | Full-batch `INGRESS` orchestration, monotonic `seq`, `HISTORY` block writer, normal-group fanout | [`ARCH.md`](server/postmaster/ARCH.md) |
| `postman` | Direct Redis route lookup, delivery outcome aggregation, control compensation, 5-vendor offline push | [`ARCH.md`](server/postman/ARCH.md) |

<details>
<summary><strong>Expand: 9 Shared Libraries, Infrastructure Adapters & Entrypoints</strong></summary>

| Module | Role |
| --- | --- |
| `common-api` | Shared RPC / domain / event / enum contracts and the single Protobuf source |
| `common-core` | Repository / Queue / Cache / State ports, models, and `ConversationSeqAllocator` |
| `infra-queue` | Kafka / Chronicle Queue runtime adapters, partition contract validation, DLT handling |
| `infra-state` | Redis / RocksDB adapters, `RedisClusterSafeBatchExecutor`, and node-queue Lua scripts |
| `storage-history` | MongoDB block history (`message_block`) and ID mapping (`message_id_mapping`) persistence |
| `storage-business` | MongoDB persistence for users, friends, groups, conversations, sync points, control events |
| `config` | Module and profile (`all-in-one` / `cluster` / `redis-cluster`) YAML configuration |
| `bootstrap-all` | Single-JVM local development runner (Chronicle + Dubbo injvm; requires Mongo & Redis) |
| `ops-cli` | Standalone CLI for inspecting and selectively redriving DLT records |

</details>

### Runtime Modes

| Mode | Queue & RPC | Intended Use |
| --- | --- | --- |
| `all-in-one` | Chronicle Queue + Dubbo injvm + local Redis/Mongo | Fast local development and two-client E2E debugging |
| `standalone` | Configurable queue + Nacos + Dubbo | Running split services locally to verify service boundaries |
| `cluster` | Kafka + Nacos + Dubbo + Redis Cluster/Sentinel + Mongo replica/sharded | Multi-replica deployment, capacity testing, and failover drills |

---

## Development & Documentation

### Build & Verification Commands

```bash
# Full Java verification suite + all 4 architecture boundary gates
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
| Wire protocol & TCP/WS framing | [docs/PROTOCOL.md](docs/PROTOCOL.md) · [TCP_PROTOCOL.md](server/postoffice/docs/TCP_PROTOCOL.md) |
| Client debugging & E2E runbook | [docs/client-runbook.md](docs/client-runbook.md) |
| Deployment modes & Helm chart | [docs/DEPLOYMENT.md](docs/DEPLOYMENT.md) · [Helm README](distro/helm/cheeseim/README.md) |
| Observability, DLT, DR & performance | [observability.md](docs/observability.md) · [dlt-runbook.md](docs/dlt-runbook.md) · [disaster-recovery.md](docs/disaster-recovery.md) · [perf README](server/perf/README.md) |
| AI coding agent guidelines | [AGENTS.md](AGENTS.md) |

The architecture diagram source lives at [docs/assets/cheeseim-architecture.svg](docs/assets/cheeseim-architecture.svg) (offline preview: [cheeseim-architecture.html](docs/assets/cheeseim-architecture.html)). Licensed under the [MIT License](LICENSE).
