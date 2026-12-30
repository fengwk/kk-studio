# L1 集群与通信基础

同一用户的浏览器和 Daemon 可能连在不同的 Server 节点上。平台 L1 用租约定位节点，用节点间调用（RPC）取得结果。状态变化时，本机通过事务事件处理后续工作，各节点通过数据库通知得知需要刷新。两者的失败处理不同。

[平台源码](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform)中的 `cluster`、`events`、`notification`、`persistence`、`secret`、`i18n` 均不依赖平台 L2 或 L3。

## 业务发号与部署作用域

业务实体编号在 PostgreSQL 用 `bigint`，Server 用 `Long`；跨端按规范正十进制字符串传输，不转成 JavaScript `Number`。编号不是访问凭据，也不保证无空洞或按提交顺序递增。部署 ID、集群节点实例、请求幂等键、路由代次、租约令牌与文件读取凭据仍是各自用途的 UUID，不使用业务发号器。

每个 Server 进程（包括单节点）在数据库初始化后从同一权威 PostgreSQL 写库认领一个 `snowflake_id_worker` 槽位。数据库预置 256 个槽位（0–255）：按数据库时钟选取已到排他上界的槽位，跳过正在加锁的行。认领生成新的 owner UUID；续期须核对相同槽位、owner UUID、已确认上界，且只能在尚未到期时推进上界。时间窗长 45 秒，每次维护结束后隔 15 秒再执行；认领与续期用独立短事务，确认提交后才采用新窗口。该槽位与 `cluster_node` 无关。

### 取得槽位后如何发号

[发号器](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/persistence/id/SnowflakeIdGenerator.java)在本机内存发号，不逐次查库：42 位毫秒差以 `2026-01-01T00:00:00Z` 为起点，后接 8 位槽位和 9 位同毫秒序号，跳过零值。

时间由数据库采样并以本机单调时钟推进；往返耗时计入有效期，本机时钟前跳只会缩短窗口。序号耗尽时最多等待 50 毫秒预算；窗口失效或等待耗尽就拒绝发号，不改用随机值。续期提交结果不明时不能使用新上界；停机也不提前释放已提交的上界。

启动拿不到可用窗口会失败：检查写库连接、数据库时钟和槽位占用，不应手工重置槽位。不同部署可能分配相同数字，跨部署的宿主数据须使用部署 UUID 隔离。

## 集群节点租约与心跳回收

**按配置开启集群模式**：节点启动时，仅当同时配置了 `kk-studio.cluster.internal-url` 与 `kk-studio.cluster.secret` 时才向 `cluster_node` 注册本机内部地址；缺省保持单节点模式，绝不从 HTTP `Host` 头猜测节点地址。

节点心跳遇到慢订阅时，下一次续租会被拖住吗？

```mermaid
---
title: 心跳维护
---
flowchart TD
  A["节点续租或补登"] -->|成功| B{"上轮维护结束？"}
  B -->|是| C["异步续租本机订阅"]
  B -->|否| D["不追加维护任务"]
  C -->|全部成功| E["检查是否到回收时间"]
```

[节点生命周期](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/cluster/ClusterNodeLifecycle.java)只通过接口调度订阅维护，订阅状态由 L3 的 [实时订阅服务](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/realtime/RealtimeSubscriptionService.java)管理。下一次节点心跳不等待维护完成。

- **注册与节点续租**：启用跨节点路由时，`heartbeat-interval`（默认 15 秒）至少为 1 毫秒且必须短于 `node-lease`（默认 45 秒）。首次注册失败只记录警告，下一次心跳重试。启用后由 2 个守护线程（`cluster-lease-*`）的定时池按固定间隔触发心跳。每次心跳先同步续约本机节点（记录不存在则重新注册）；续约失败记警告并跳过本轮订阅维护。
- **回收时机**：回收与停机释放互斥执行：租约到期即不能作为远端路由，删除节点记录则要等到过期时间超过一个 `node-lease`。回收在独立短事务内先清理过期订阅再回收离线节点；启动后首次维护即可清理，此后两次尝试至少间隔 60 秒，每批最多删除 128 个节点并跳过已锁定的行。
- **停机先后顺序**：集群生命周期相位为 `Integer.MAX_VALUE - 2`（低于执行内核排空相位 `Integer.MAX_VALUE - 1`），保证启动时先注册节点、停机时先排空执行再释放订阅与注销节点。停机先停止心跳触发并关闭定时池，再与在途回收互斥地释放本机全部订阅租约并注销节点；注销失败仍依赖租约自然到期。

### 实时订阅租约的批量续租与并发边界

本节点实时订阅租约保存在 `realtime_subscription`（主键 `(thread_id, cluster_node_id)`），租约时长与 `node-lease` 相同（默认 45 秒），数据库时间判断使用 `statement_timestamp()`。远端订阅只有同时满足订阅租约未过期且对应 `cluster_node` 租约未过期才有效。续租与查询规则如下：

- **分段加锁**：本机活跃订阅按 `threadId` 散列到 4096 个分段锁。注册、释放引用、删除已释放租约和续租只锁对应 Thread 的分段；一次操作涉及多个分段时按分段下标升序加锁，避免死锁。
- **分批与代次核对**：续租先快照当前本地订阅，按每批 128 个 Thread 处理；停机释放开始后提前停止后续批次。每批拿到分段锁后，只处理在册实例与快照相同的条目。注销后再注册的 Thread 对应新实例，旧快照不会复活已注销租约或覆盖新注册租约。
- **先批量续租、后逐行补登**：先把所有批次各用一条 `UPDATE` 续租（每条语句以 `FOR UPDATE SKIP LOCKED` 只选可立即锁住的行，不等待其他事务），全部批次完成后再逐行补登未续到的条目（行缺失或正被会话删除锁定）。补登用单条 `INSERT ... ON CONFLICT DO UPDATE` 独立提交，只持有该 Thread 自己的分段锁并复核代次；某行被删除事务锁住时只阻塞该行及其分段，不拖延其他批次续期。批量语句本身失败时，整批标记为续租失败。
- **失败标记与补偿同步**：续租失败的条目若尚未标记中断，则标记中断、记录警告并收集补偿 `resync` 回调，本轮整体返回失败。续租成功的条目若此前标记中断，或距上次续租起点不短于一个租期，也补一次 `resync` 回调并清除标记；续租起点时间记为对应 SQL 执行前的本地单调时钟时间。所有 `resync` 回调都在释放分段锁后执行，避免与订阅资源锁形成锁序反转；回调异常只记警告，不重试也不影响其他回调。
- **远端订阅查询**：远端订阅判定使用 1 秒 LRU 缓存（上限 4096 条）。缓存只在独立的短锁内读写，SQL 查询在锁外执行，慢查询不阻塞本机注册、注销或续租。查询返回写缓存前会确认本机订阅未停止且缓存中没有更新结果；SQL 异常向上抛出，不退化为「没有远端订阅」。
- **停机释放**：释放本机订阅时按固定顺序锁住全部分段锁，排空在途批次 SQL 与并发注册/释放后标记已释放，再清空本地表和远端缓存，最后删除数据库中本节点的全部订阅租约；此后迟到的注册或续租均为空操作。

### 节点租约和环境连接租约分开判断

`cluster_node.id` 标识节点实例，环境连接和实时订阅通过 `cluster_node_id` 引用它。注册与心跳更新 `updated_at`，但节点是否有效取决于 `lease_until` 是否晚于数据库语句开始时间。

L1 提供有效节点的内部地址，回收节点时不锁定或删除 `environment_connection`。L2 环境域在一条 SQL 中读取连接并左连节点。本机连接不要求节点注册；远端节点以同一 ID 重新注册后，仍满足连接租约和账号要求的环境才可重新路由。

## 跨节点内部认证与有界 RPC

多节点之间直接通过受认证的复用连接通信，采用双层防护：**TLS 保护机密性与服务端身份，HMAC-SHA256 验证请求来自共享密钥持有者并防止重放**：

| 机制 | 精确约束 |
| --- | --- |
| **强制 HTTPS 直连** | `kk-studio.cluster.internal-url` 必须是 HTTPS 源地址，只允许主机、可选端口和可选尾斜线，不得含用户信息、其他路径、查询串或片段，否则启动失败。直连客户端不继承 JVM 或后端代理，`kk-studio.cluster.ssl-bundle` 留空时使用 JVM 默认信任 |
| **HMAC 防重放** | 对请求方法、路径（含查询串）、目标节点、时间戳与 nonce 做 HMAC-SHA256 签名，校验时间戳偏差（默认 **30 秒**）并拒绝时间窗内的重复 nonce |
| **连接复用** | [节点间 Mux](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/cluster/NodeMuxConnections.java) 的握手路径含来源节点 ID 和发布版本，因而也受签名保护。两端必须为不同节点且版本一致。连接握手限时 5 秒，空闲 60 秒后关闭 |
| **节点 RPC** | [NodeRpc](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/cluster/NodeRpc.java) 按过程限制请求和响应字节数。调用方指定总超时，接收方另行限时，默认 35 秒，可按过程覆盖 |

节点认证不能代替用户授权，具体业务模块负责检查权限。环境域处理宿主准备、运行态查询、升级和 Daemon 授权同步与吊销。L3 处理授权与 P2P 信令。IDE 控制命令和超大实时消息回拉也使用这条通道。

## 领域事件与提交后清理顺序

账号停用、资产失效和空间撤权由各自负责的模块加锁并提交，无需在账号或资产事务中再锁空间。L1 定义撤权事件 `PlatformAccessRevokedEvent` 和恢复事件 `PlatformAccountEnabledEvent`，上层按事件类型处理：

| 事件 | 发布来源 | 携带事实与下游语义 |
| --- | --- | --- |
| `UserDisabled` | L2 账号服务 | `userId`；刷新空间访问状态，停止已失去资格的执行。环境节点直接订阅 `studio_account_disabled` 并复核本机连接 |
| `PlatformAccountEnabledEvent` | L2 账号服务 | `userId`；刷新空间访问状态。定时任务到期时自行校验资格，停用和恢复均保留闹钟 |
| `AssetUnavailable` | L2 环境 / 目录服务 | `type`（`ENVIRONMENT` / `AGENT`）、`assetId`、`ownerId`、`sharedSpaceIds`（Agent 删除前被共享到的空间，用于刷新这些空间的技能；环境删除时为空） |
| `AgentDelegationRemoved` | L2 目录服务 | `ownerId`、`parentAgentId`、`removedSubagentIds`（列表） |
| `ScopeAccessChanged` | ChatSpace | `scopeId`、可空的 `removedMemberId` 和 `assetOwnerId`、`revokedAgentIds`、`revokedEnvironmentIds` |

领域事件通常在源事务内发布，提交后（`AFTER_COMMIT`）才调用匹配的监听器。没有事务时直接调用。`@Order` 决定监听器的调用顺序，不保证所有后台任务依次完成：

- 技能刷新监听器先在回调中找出受影响的环境，再交给独立的两个工作线程，最多排队 256 项。慢速上传不会阻塞执行撤权。
- ChatSpace 和 Harness 把后续处理提交到同一个单线程队列，按实际入队顺序逐项执行，各自使用独立短事务。发布方不等待任务结束。具体顺序和失权判定见[执行资格与授权代次](l3-harness-platform-spec.md#执行资格与授权代次)。

单线程队列最多等待 256 项。处理失败或队列已满、关闭导致拒绝时，节点记录日志，不回滚源事务、不阻止后续处理、不重放。专用线程的生命周期先于撤权事件发布组件启动，晚于这些组件停止。节点关闭时最多等待 5 秒处理队列中的任务；超时后记录并丢弃尚未开始的任务，并请求中断正在运行的任务。

## 双通道通知总线（`notification`）

- **发布与投递。** `NotificationBus` 在调用方的 JDBC 事务内执行 `pg_notify`。每条载荷最多 7999 个 UTF-8 字节，超出时[通知总线](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/notification/PostgresNotificationBus.java)拒绝发布。PostgreSQL 在提交后才投递，回滚则不投递。通知可能丢失，不能用是否收到了通知判断账号是否有效。
- **订阅与恢复。** 首次订阅或重连时先完成 `LISTEN`，再调用订阅方的 `resync`，避免先读取再监听而漏掉中间的变化。同批通知中回调抛出异常的订阅者各补一次 `resync`。订阅方按需重读状态或唤醒调度器，通知总线不重放历史消息。监听连接归还连接池前执行 `UNLISTEN *` 并清空 JDBC 待投递通知；清理失败则中止该连接。
- **双 `LISTEN` 物理隔离**：高频执行流（`harness_realtime`、`harness_stream_catchup`）独占一条数据库连接；控制通知（系统设置、环境、插件、登出、空间权限、Work 唤醒等）共用另一条连接，减少高频文本流对控制消息的影响。控制回调在该监听线程执行，耗时回调可能延迟同通道其他通知；Job 等待提醒是内核登记的持久任务，不是通知总线的定时器。
- **通用分发原语**：提供进程内订阅登记与失效通知，供各层直接复用。

## 横切基础能力

- **数据库异常翻译（`persistence`）**：固定面向 PostgreSQL 的 Spring `SQLErrorCodeSQLExceptionTranslator`（数据库故障时不额外取连接读元数据，将唯一键冲突映射为 `DuplicateKeyException`），并提供外键冲突分类器（`23503`）与 `timestamptz ↔ Instant` 显式类型转换。
- **凭据更新原语（`secret`）**：提供全平台统一的凭据修改三态（`KEEP` / `SET` / `CLEAR`）与脱敏投影结构。
- **多语言提示（`i18n`）**：按请求语言环境解析用户可见消息与领域错误标题，内置中英文资源包。

## 并发回归入口

- 改心跳调度时，用 [ClusterNodeLifecycleTest](../../../server/platform/runtime/src/test/java/fun/fengwk/kkstudio/platform/cluster/ClusterNodeLifecycleTest.java) 检查慢订阅不阻塞节点续租、续租失败跳过回收、停机先释放订阅再注销节点。
- 改订阅批次或锁序时，沿 [RealtimeSubscriptionServiceTest](../../../server/platform/runtime/src/test/java/fun/fengwk/kkstudio/platform/harness/realtime/RealtimeSubscriptionServiceTest.java) 检查续租和注销并发时旧快照的处理。

## 参考文档

- [Platform 数据模型](data-model.md)：Platform 持久化表的分层归属、索引约束与完整字段结构
- [Mux](../../mux.md)：双向多路复用线协议、Noise IK 加密与三层流控规则
- [Common](../common.md)：领域错误模型、严格 JSON 编解码与统一输入 Schema

---

上级：[Platform](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
