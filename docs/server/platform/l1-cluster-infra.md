# L1 集群与通信基础

同一用户的浏览器和 Daemon 可能连在不同的 Server 节点上。平台 L1 用租约定位节点，用节点间调用（RPC）取得结果。状态变化时，本机通过事务事件处理后续工作，各节点通过数据库通知得知需要刷新。两者的失败处理不同。

[平台源码](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform)中的 `cluster`、`events`、`notification`、`persistence`、`secret`、`i18n` 均不依赖平台 L2 或 L3。

## 集群节点租约与心跳回收

- **按配置开启集群模式**：节点启动时，仅当同时配置了 `kk-studio.cluster.internal-url` 与 `kk-studio.cluster.secret` 时才向 `cluster_node` 注册本机内部地址；缺省保持单节点模式，绝不从 HTTP `Host` 头猜测节点地址。
- **注册与节点续租**：启用跨节点路由时，`heartbeat-interval`（默认 15 秒）至少为 1 毫秒且必须短于 `node-lease`（默认 45 秒）。首次注册失败会记录警告，下一次心跳重试。生命周期使用 2 个守护线程（`cluster-lease-*`）的定时池按固定间隔触发心跳；每次心跳在生命周期锁内同步续约本机节点（记录不存在则重新注册），失败记警告并跳过本轮订阅维护。节点续租本身不等待订阅续租或回收。
- **异步订阅维护与回收**：节点续约成功后，只有上一轮维护已完成才向该定时池提交新一轮异步维护（上一轮未完成则合并本次触发，不堆积任务）。维护内先调用订阅批量续租，仅当续租整体返回成功时才尝试到期回收。回收使用独立的 `reapLock` 与生命周期锁隔离：租约到期即不能作为远端路由，删除节点记录则要等到过期时间超过一个 `node-lease`。订阅续租成功后，节点在独立短事务内先清理过期订阅，再回收离线节点。首次成功心跳即可清理，此后两次尝试至少间隔 60 秒。每批最多删除 128 个节点，跳过已锁定的行。
- **停机先后顺序**：集群生命周期相位为 `Integer.MAX_VALUE - 2`（低于执行内核排空相位 `Integer.MAX_VALUE - 1`），保证启动时先注册节点、停机时先排空执行再释放订阅与注销节点。停机时先将 `running` 置为 `false` 并关闭定时执行器，再在 `reapLock` 下释放本机全部订阅租约并注销节点（与在途回收互斥）；注销失败仍依赖租约自然到期。

### 实时订阅租约的批量续租与并发边界

本节点实时订阅租约保存在 `realtime_subscription`（主键 `(thread_id, cluster_node_id)`），租约时长与 `node-lease` 相同（默认 45 秒），时间判断使用数据库 `statement_timestamp()`。远端订阅只有同时满足订阅租约未过期且对应 `cluster_node` 租约未过期才有效。同步与续租规则如下：

- **分段串行代替全局锁**：本机活跃订阅保存在 `ConcurrentHashMap`，按 `threadId` 散列到 4096 个分段锁（stripe）之一。注册、释放引用、删除已释放租约和批量续租只锁对应 Thread 的分段；批量处理按排序后的去重分段下标顺序加锁，避免死锁。
- **分批与代次校验**：`renewLocalSubscriptions` 先快照当前本地条目，按每批 128 个 Thread 处理，处理过程中若 `released` 置位则提前停止。每批拿到分段锁后，只保留 `localThreads.get(threadId)` 仍等于快照中同一个 `LocalThread` 实例的条目。注销后再注册的 Thread 对应新实例，因此旧批次不会复活已注销租约，也不会覆盖新注册的续租。
- **批量续租与逐行补登**：先对所有批次各执行一条 `UPDATE` 续租现有行（同样每批至多 128 个），其中 `FOR UPDATE SKIP LOCKED` 只选能立即锁住的行，不等待其他事务。会话删除会级联锁住多条订阅行，批量语句若持有一行再等待另一行，双方可能互相死锁。所有批次的批量续租全部完成后，才处理未续到的条目（行缺失或正被锁定）：每条在只持有该 Thread 单个分段锁并复核 `LocalThread` 代次与 `released` 的状态下执行 `INSERT ... ON CONFLICT DO UPDATE`，各自独立提交，失败只影响对应 Thread。因此某行被删除事务锁住时只阻塞该行补登，不持有批次分段锁、也不拖延后续批次的健康租约续期；批量语句本身失败时，整批标记为中断。
- **单行失败状态与补偿 resync**：对续租失败且尚未标记 `interrupted` 的条目，置 `interrupted = true` 并收集其 `onResync` 回调，逐个记录警告，本轮整体返回 `false`。续租成功的条目若此前为 `interrupted` 或距上次续租起点已超过一个租期，也补一次 `resync` 回调并清除标记；条目的 `lastRenewedAtNanos` 记为对应 SQL 开始前的本地时间。所有 `resync` 回调都在释放分段锁之后执行，避免与 Hub 资源锁形成锁序反转。
- **远端订阅查询不持锁执行 SQL**：`hasRemoteSubscription` 的 1 秒 LRU 缓存（上限 4096 条）只在独立 `cacheLock` 内读写；缓存未命中的 SQL 在锁外执行，慢查询不阻塞本机注册、注销或续租。查询返回后重新进入 `cacheLock` 写缓存前，会确认尚未 `released` 且缓存中没有更新的结果；SQL 异常直接向上抛出，绝不退化为「没有远端订阅」。
- **停机终态释放**：`releaseLocalSubscriptions` 按固定顺序锁住全部 4096 个分段锁，先排空所有在途批次 SQL 和并发注册/释放，再置 `released = true`、清空本地表并在 `cacheLock` 下清空远端缓存，最后删除数据库中本节点的全部订阅租约。此后迟到的注册或续租均为空操作。

**节点租约和环境连接租约分开判断。** `cluster_node.id` 标识节点实例，环境连接和实时订阅通过 `cluster_node_id` 引用它。注册与心跳更新 `updated_at`，但节点是否有效取决于 `lease_until` 是否晚于数据库语句开始时间。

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
| `PlatformAccountEnabledEvent` | L2 账号服务 | `userId`；刷新空间访问状态。排期到期时自行校验资格，停用和恢复均保留闹钟 |
| `AssetUnavailable` | L2 环境 / 目录服务 | `type`（`ENVIRONMENT` / `AGENT`）、`assetId`、`ownerId`、`sharedSpaceIds`（Agent 删除前被共享到的空间，用于刷新这些空间的技能；环境删除时为空） |
| `AgentDelegationRemoved` | L2 目录服务 | `ownerId`、`parentAgentId`、`removedSubagentIds`（列表） |
| `ScopeAccessChanged` | ChatSpace | `scopeId`、可空的 `removedMemberId` 和 `assetOwnerId`、`revokedAgentIds`、`revokedEnvironmentIds` |

领域事件通常在源事务内发布，提交后（`AFTER_COMMIT`）才调用匹配的监听器。没有事务时直接调用。`@Order` 决定监听器的调用顺序，不保证所有后台任务依次完成：

- 技能刷新监听器先在回调中找出受影响的环境，再交给独立的两个工作线程，最多排队 256 项。慢速上传不会阻塞执行撤权。
- ChatSpace 和 Harness 把后续处理提交到同一个单线程队列，按实际入队顺序逐项执行，各自使用独立短事务。发布方不等待任务结束。具体顺序和失权判定见[执行资格与授权代次](l3-harness-platform-spec.md#执行资格与授权代次)。

单线程队列最多等待 256 项。处理失败或队列已满、关闭导致拒绝时，节点记录日志，不回滚源事务、不阻止后续处理、不重放。专用线程的生命周期先于撤权事件发布组件启动，晚于这些组件停止。节点关闭时最多等待 5 秒处理队列中的任务；超时后记录并丢弃尚未开始的任务，并请求中断正在运行的任务。

## 双通道通知总线（`notification`）

- **发布与投递。** `NotificationBus` 在调用方的 JDBC 事务内执行 `pg_notify`。PostgreSQL 在提交后才投递，回滚则不投递。通知可能丢失，不能用是否收到了通知判断账号是否有效。
- **订阅与恢复。** 首次订阅或重连时先完成 `LISTEN`，再调用订阅方的 `resync`，避免先读取再监听而漏掉中间的变化。同批通知中回调抛出异常的订阅者各补一次 `resync`。订阅方按需重读状态或唤醒调度器，通知总线不重放历史消息。
- **双 `LISTEN` 物理隔离**：高频执行流（`harness_realtime`、`harness_stream_catchup`）独占一条数据库连接；控制通知（系统设置、环境、插件、登出、空间权限、Work 唤醒等）共用另一条连接，减少高频文本流对控制消息的影响。
- **通用分发原语**：提供进程内订阅登记与失效通知，供各层直接复用。

## 横切基础能力

- **数据库异常翻译（`persistence`）**：固定面向 PostgreSQL 的 Spring `SQLErrorCodeSQLExceptionTranslator`（数据库故障时不额外取连接读元数据，将唯一键冲突映射为 `DuplicateKeyException`），并提供外键冲突分类器（`23503`）与 `timestamptz ↔ Instant` 显式类型转换。
- **凭据更新原语（`secret`）**：提供全平台统一的凭据修改三态（`KEEP` / `SET` / `CLEAR`）与脱敏投影结构。
- **多语言提示（`i18n`）**：按请求语言环境解析用户可见消息与领域错误标题，内置中英文资源包。

## 参考文档

- [Platform 数据模型](data-model.md)：Platform 持久化表的分层归属、索引约束与完整字段结构
- [Mux](../../mux.md)：双向多路复用线协议、Noise IK 加密与三层流控规则
- [Common](../common.md)：领域错误模型、严格 JSON 编解码与统一输入 Schema

---

上级：[Platform](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
