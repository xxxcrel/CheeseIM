# M05 真实分布式集群压测与 Chaos 验证报告

## 1. 硬件与中间件拓扑

- **宿主机**：macOS ARM64（Apple Silicon，8 核 CPU，16 GiB RAM）；所有进程同机部署，**结论仅代表单机全栈分布式集群实测，不外推至多机百万级连接容量**。
- **运行时与中间件版本**：
  - JDK：Eclipse Adoptium OpenJDK 25.0.3+9（JVM 堆限制 `-Xms128m -Xmx384m`/服务）
  - MongoDB：**8.0.20** 分片集群（`cfgRS` 1 节点 `:27101` + `shard1RS` 3 节点副本集 `:27111/:27112/:27113` + `shard2RS` `:27121` + `mongos` `:27100`）；执行 `distro/mongo/ensure-im-indexes.js`（37 个索引）与 `distro/mongo/enable-im-sharding.js`（11 张分片集合，重复执行幂等）
  - Redis：**7.4.12** Cluster（3 主 3 从，`:7001..:7006`，16384 槽，`cluster_state:ok`）
  - Kafka：**4.2.0** KRaft 单 Broker（`:9092`），经 `distro/create-im-topics.sh` 预建 10 个主题（5 主主题 + 5 `.DLT`，6 分区，RF=1，minISR=1）
  - Consul：**2.1.1**（`:8500`，单机同 IP 8 服务场景配置 `limits.http_max_conns_per_client = 4000`）
  - 压测工具：`k6 v0.55.0`、`mongosh 2.3.8`、Node.js `v24.14.1`
- **CheeseIM 集群部署**（`--spring.profiles.active=cluster,redis-cluster`）：
  - 8 个独立进程：`authcenter`（`:19084`/`20884`）、`business`（`:18085`/`19085`/`20885`）、`postmaster`（`:19081`/`20881`）、`postbox`（`:19082`/`20882`）、`postman`（`:19083`/`20883`）、`postoffice-1`（WS `:5147`/TCP `:5148`/直连推流 `:5149`/mgmt `:19080`/`20880`）、`postoffice-2`（WS `:5247`/TCP `:5248`/直连推流 `:5249`/mgmt `:19180`/`20886`）、`api-server`（HTTP `:18079`/mgmt `:19079`）
  - 启用特性：`CHEESEIM_POSTOFFICE_LOGIN_LEASE_ENFORCE=true`、`CHEESEIM_API_LOCAL_AUTH_ENABLED=true`、`CHEESEIM_MONGO_TRANSACTIONS_ENABLED=true`、Netty `kqueue` 传输与直连推流（`gateway:push:node:postoffice-1/2`）

## 2. 跨节点功能与 Mongo 分片验证

1. **跨节点在线投递**：`alice` 连 `postoffice-1:5147`，`bob` 连 `postoffice-2:5247`，经 `/api/auth/login` → `/api/im/ws-ticket` → 二进制 Protobuf WS 鉴权后双向发送各 5 条消息，全部经 `NettyGatewayPushTransport` 直连送达（`a2b=5/5, b2a=5/5`），`CHAT_DELIVERY` 与 `CHAT_READ` 水位同步推进。
2. **跨节点同端互踢**：`alice` 同终端（`platformId=1`）在 `postoffice-2:5247` 建立新连接后，全局 `LoginLeaseStore` + 跨节点 `KICKOFF_REQ` 将 `postoffice-1` 旧连接驱逐关闭（code `1000`），后续发往 `alice` 的消息精确投递至 `postoffice-2` 新连接。
3. **分片路由与执行计划**（`mongos:27100` `explain("executionStats")`）：
   - `message_block(conversationId, blockNo)`：单分片命中 `idx_message_block_conversation_block`，`hasCOLLSCAN=false`，`docsExamined=1, nReturned=1`
   - `message_id_mapping(serverMsgId)`：单分片命中 `idx_message_mapping_server_msg_id`，`hasCOLLSCAN=false`，`docsExamined=1, nReturned=1`
   - `user_conversation_sync_point(userId, conversationId)`：单分片命中 `idx_user_conv`，`hasCOLLSCAN=false`，`docsExamined=1, nReturned=1`
   - `device_conversation_delivery(userId, deviceId, conversationId)`：单分片命中 `user_device_conversation`，`hasCOLLSCAN=false`，`docsExamined=1, nReturned=1`
   - `conversation(ownerUserId, conversationId)`：单分片命中 `uniq_owner_conversation`，`hasCOLLSCAN=false`，`docsExamined=1, nReturned=1`
4. **哈希分片分布实测**（全轮测试后）：
   - `message_block`：236 文档（`shard1RS=127`, `shard2RS=109`）
   - `message_id_mapping`：7,984 文档（`shard1RS=4,021`, `shard2RS=3,963`）
   - `conversation_sequence`：236 文档（`shard1RS=127`, `shard2RS=109`）

## 3. k6 WebSocket 压测实测数据

脚本：`server/perf/k6/ws-im.js`，验收：`server/perf/k6/verify-summary.mjs`（每条接收消息同步回发 `CHAT_DELIVERY` + `CHAT_READ`）。

| 轮次 | 拓扑与 Kafka 配置 | 规模与时长 | `sent` | `accepted` | `received` | `dup` | `protoErr` | `brokerAck` 延迟 (min / med / p95 / max) | Mongo `mapping`（去重） | `verify-summary` |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| `m05smoke3` | 单网关 `:5147`，`transactional-send=true` | 20 VU, 20 msg/s, hold 20s | 380 | 380 (100%) | 380 (100%) | 0 | 0 | 18ms / 169ms / 1.15s / 1.52s | 380 (380) | **PASS** |
| `m05load100` | 双网关跨节点，`transactional-send=true`, `ack=RECORD` | 100 VU, 60 msg/s, hold 30s | 1740 | 1710 (98.3%) | 1375 (80.4%) | 0 | 0 | 14ms / 52.5ms / 4.41s / 9.21s | 1710 (1710) | FAIL（2PC 尾部积压） |
| `m05load100_notx` | 双网关跨节点，`transactional-send=false`, `ack=BATCH` | 100 VU, 100 msg/s, hold 30s | 2900 | 2346 (80.9%) | 2331 (99.4%) | 0 | 0 | 9ms / 20ms / 9.66s / 15.24s | 2349 (2349) | FAIL（网关分片过载） |
| `m05load100_pass` | 双网关跨节点，`transactional-send=false`, `ack=BATCH` | 100 VU, 50 msg/s, hold 30s | 1450 | 1421 (98.0%) | 1421 (100%) | 0 | 0 | 7ms / 161ms / 5.90s / 11.51s | 1421 (1421) | FAIL（热分片偏斜） |
| `m05baseline60` | 双网关跨节点，`transactional-send=false`, `ack=BATCH` | 60 VU, 30 msg/s, hold 30s | 868 | 868 (100%) | 868 (100%) | 0 | 0 | 6ms / 21ms / 373ms / 1.00s | 868 (868) | **PASS** |

**性能瓶颈实测结论**：

1. **Kafka 2PC 事务开销**：单 Broker 下开启 `KAFKA_TRANSACTIONAL_SEND=true` 时，`postbox` 发送均耗 23.0ms、`postmaster` 发 `history`/`delivery` 均耗 34.7–36.7ms（占 `ingress` 批处理总耗时 78.8%），导致 `m05load100` 尾部 335 条消息在 5s 排空窗口关闭后才送达并转离线推（`1375 + 335 = 1710` 精确守恒，零丢失）。关闭 2PC 并切换 `ack=BATCH` 后（保留幂等 Producer + `acks=all`），`postbox` 均耗降至 4.69ms、`postmaster` 降至 6.2ms，ACK 中位延迟降至 20–21ms。
2. **网关分片执行器队头阻塞**：`postoffice` 当前将同一用户的 `CHAT_SEND`、`CHAT_DELIVERY`、`CHAT_READ` 串行提交至同一 16 分片单线程执行器（`postoffice-business-<shard>-1`）。在 `m05load100_pass`（50 msg/s × 3 同步 RPC ≈ 150 RPC/s）下，`postoffice-2` 的 6 号分片集中命中 9 个活跃用户，同步 `CHAT_DELIVERY`/`CHAT_READ` RPC 阻塞同分片末尾 29 条 `CHAT_SEND` 至连接关闭；所有进入 `postbox` 的 1,421 条消息均实现 100% 跨节点送达与 Mongo 落库。

## 4. 四项 Chaos 故障注入实测结果

全部通过 `server/perf/chaos/run-chaos.sh`（`CONFIRM_CHAOS=yes`）在 20 VU 双网关活跃流量（10 msg/s）下执行：

| 场景 | 故障注入与恢复窗口 | `sent` | `accepted` | `received` | `dup` | `protoErr` | Mongo `mapping`（去重） | 恢复与不变量验证 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| `postoffice-restart` | `kill -9 postoffice-2`，5s 后重启（12s 恢复就绪） | 171 | 171 | 51（存活网关） | 0 | 1 | 171 (171) | 零丢 ACK 消息、零重复；`postoffice-2` 就绪后跨节点 5/5 投递与互踢恢复 |
| `redis-short-outage` | `kill -9` Redis Cluster 主节点 `:7001`，10s 窗口触发主从切换并拉回 | 340 | 298 | 297 | 0 | 42 | 298 (298) | `298 + 42 = 340` 严丝合缝快速失败，零假成功、零重复；集群恢复 `cluster_state:ok`（16384 槽、6 节点） |
| `kafka-broker-unavailable` | 停止 Kafka 4.2.0 Broker 8s（窗口总计 13s）后重启 | 391 | 365 | 391 | 0 | 26 | 391 (391) | 宕机期 26 条触发 Dubbo 5s 超时显式报错，Broker 恢复后 Producer 重试落盘并全部送达，零丢失、零重复 |
| `mongo-primary-stepdown` | `shard1RS` 主节点 `:27111` 执行 `rs.stepDown(15)`，选举 `:27112` 为新主 | 340 | 340 | 340 | 0 | 0 | 340 (340) | **通过 `verify-summary.mjs`**（100% 接受/送达/ACK、零重复、`readSeq > maxSeq` 异常数 = 0），所有 write-behind writer 积压归零 |

全轮 Prometheus 累计指标确认：`postman` 经 Netty 直连推流成功 `5,743` 次（`postoffice-2` 崩溃期间回退 `42` 次），`business` 已读推进 `6,153` 次，所有异步批写器（`user_max_seq`/`delivery_seq`/`read_seq`）收尾积压均为 `inflight=0, queued=0`。

## 5. 实测暴露并同步修复的集群缺陷

1. **Spring Boot 4.2 Mongo 配置前缀变更**：`application-cluster.yml`、`application-ops.yml` 及 `module-{authcenter,business,postbox,postmaster}.yml` 仍使用 `spring.data.mongodb.uri` / 旧版 `host`/`port`，导致独立服务静默回退连接 `localhost:27017`；已统一迁移至 `spring.mongodb.uri`。
2. **`common.yml` Dubbo 端口覆盖竞态**：`spring.config.import` 使 `common.yml` 优先级高于模块配置，原 `dubbo.protocol.port: -1` 覆盖了固定端口 `20880..20885` 引发端口碰撞；已从 `common.yml` 移除（`application-all.yml` 保留 `-1`）。
3. **独立 `bootJar` 缺失 SLF4J Provider**：`server/build.gradle` 公共依赖补齐 `runtimeOnly 'ch.qos.logback:logback-classic'`，消除独立包启动异常静默丢日志问题。
4. **`infra-state` 自动装配顺序缺陷**：`StateStoreAutoConfigurer`、`IdempotencyStoreAutoConfiguration`、`CacheAutoConfigurer` 与 `ConversationSeqAllocatorConfigurer` 缺失 `afterName = "org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration"`（及 `ConversationSequenceRepository` 条件守卫），导致 `StringRedisTemplate` 尚未注册时 `LoginLeaseStore`、`OnlineRouteService`、`IdempotencyStore` 被误判跳过。
5. **Dubbo 3 + Consul 应用级发现映射缺失**：官方 `dubbo-metadata-report-consul`（升级至 `3.3.1` 仍）未实现 `registerServiceAppMapping` / `getServiceAppMapping`；在 `:config` 新增基于 Consul KV CAS 的 `ConsulMappingMetadataReport`（SPI `consul-mapping`），打通 `register-mode: instance` 应用级服务发现并规避 Consul Service Meta 512 字符上限。
6. **Dubbo Hessian2 严格序列化缺口**：`common-api` 中 7 个 RPC DTO（`AuthenticationCommand`、`AuthenticationResult`、`RegisterUserRequest`、`UpdateUserInfoRequest`、`SetConversationRequest`、`Blacklist`、`ConversationPermissionRequest`）补齐 `Serializable`。
7. **分片集合 Upsert 缺失分片键（Mongo Error 61）**：`UserConversationSyncPointRepositoryImpl` 与 `DeviceConversationDeliveryRepositoryImpl` 的 upsert 查询补齐完整分片键（`userId` / `deviceId` / `conversationId`）。
8. **脚本兼容性修复**：`distro/mongo/enable-im-sharding.js` 兼容 `mongosh 2.x` 并对齐 `ttl_fanout_job_expire_at` 索引名；`server/perf/k6/ws-im.js` 修复 Goja `utf8Encode`、`binaryMessage` 事件监听与收尾排空；`server/perf/k6/verify-summary.mjs` 兼容 k6 `--summary-export` JSON 结构。
