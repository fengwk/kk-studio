# L1 集群与通信基础

同一用户的浏览器和 Daemon 可能连在不同的 Server 节点上。平台 L1 用租约定位节点，用节点间调用（RPC）取得结果。状态变化时，本机通过事务事件处理后续工作，各节点通过数据库通知得知需要刷新。两者的失败处理不同。

[平台源码](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform)中的 `cluster`、`events`、`notification`、`persistence`、`secret`、`i18n` 均不依赖平台 L2 或 L3。

## 集群节点租约与心跳回收

- **按配置开启集群模式**：节点启动时，仅当同时配置了 `kk-studio.cluster.internal-url` 与 `kk-studio.cluster.secret` 时才向 `cluster_node` 注册本机内部地址；缺省保持单节点模式，绝不从 HTTP `Host` 头猜测节点地址。
- **心跳续租与定期回收**：每次心跳（默认 **15 秒**）先续约 `cluster_node` 租约（默认 **45 秒**，若行丢失立即补偿注册），再经 L1 钩子续约本机实时订阅。两者均成功后按 **60 秒**间隔在独立短事务中清理过期订阅与离线节点。
- **停机先后顺序**：集群生命周期相位为 `Integer.MAX_VALUE - 2`（低于执行内核排空相位 `Integer.MAX_VALUE - 1`），保证启动时先注册节点、停机时先排空执行再释放订阅与注销节点。

`cluster_node.id` 是节点实例身份，环境连接与实时订阅用 `cluster_node_id` 引用并在读取时连接节点租约校验。节点每次注册或心跳同时维护 `updated_at`，不单独保存重复的心跳时间；有效性仍按 `lease_until` 判断。离线节点回收只依据 `cluster_node` 自身租约，不锁定或检查 `environment_connection`；连接行保留，节点按同一 ID 重新登记后，未过期连接立即恢复路由与实时订阅。

L1 `cluster` 只维护节点自身事实：注册、心跳、注销、回收与 `ClusterNodeRegistry.liveInternalOrigin`。Environment owner 路由由 L2 环境域解析，在同一条 SQL 中读取 `environment_connection` 并左连 `cluster_node`，不把环境连接表访问放进 L1。

## 跨节点内部认证与有界 RPC

多节点之间直接通过受认证的复用连接通信，采用双层防护：**TLS 保护机密性与服务端身份，HMAC-SHA256 保护调用方身份与防重放**：

| 机制 | 精确约束 |
| --- | --- |
| **强制 HTTPS 直连** | `kk-studio.cluster.internal-url` 仅接受 `https://`（非 `https` 直接拒绝启动）；专用直连客户端不继承 JVM 或后端代理，通过 `kk-studio.cluster.ssl-bundle` 独立配置信任证书 |
| **HMAC 防重放** | 对请求方法、路径（含查询串）、目标节点、时间戳与 nonce 做 HMAC-SHA256 签名，校验时间戳偏差（默认 **30 秒**）并拒绝时间窗内的重复 nonce |
| **有界节点 RPC（`NodeRpc`）** | 在节点间 Mux 连接上提供强类型、限长、有界超时的过程调用传输；受管环境域实现环境查询、宿主准备、运行态与更新路由及 Daemon Grant 同步/吊销处理器，L3 实现授权与 P2P 信令处理，另支撑 IDE 控制命令及超大实时载荷回拉 |

## 领域事件与提交后清理顺序

账号停用、资产失效和空间撤权由各自负责的模块加锁并提交，无需在账号或资产事务中再锁空间。L1 定义撤权事件 `PlatformAccessRevokedEvent` 和恢复事件 `PlatformAccountEnabledEvent`，上层按事件类型处理：

| 事件 | 发布来源 | 携带事实与下游语义 |
| --- | --- | --- |
| `UserDisabled` | L2 账号服务 | `userId`；刷新空间访问状态，停止已失去资格的执行。环境节点直接订阅 `studio_account_disabled` 并复核本机连接 |
| `PlatformAccountEnabledEvent` | L2 账号服务 | `userId`；刷新空间访问状态。排期到期时自行校验资格，停用和恢复均保留闹钟 |
| `AssetUnavailable` | L2 环境 / 目录服务 | `type`（`ENVIRONMENT` / `AGENT`）、`assetId`、`ownerId`、`sharedSpaceIds`（Agent 删除前被共享到的空间，用于刷新这些空间的技能；环境删除时为空） |
| `AgentDelegationRemoved` | L2 目录服务 | `ownerId`、`parentAgentId`、`removedSubagentIds`（列表） |
| `ScopeAccessChanged` | ChatSpace | `scopeId`、可空的 `removedMemberId` 和 `assetOwnerId`、`revokedAgentIds`、`revokedEnvironmentIds` |

领域事件在源事务内发布。提交后（`AFTER_COMMIT`），发布节点按 `@Order` 将匹配的处理放入本机队列，不等待处理完成。未在事务内发布的事件直接入队。专用线程按入队顺序逐项执行，各模块使用独立的短事务，同一线程不同时持有多个连接。并发提交之间以实际入队顺序为准；同一事件的模块撤权顺序见 [Harness 平台规格](l3-harness-platform-spec.md#网关实时流与授权参数)。

队列最多等待 256 项。处理失败或队列已满、关闭导致拒绝时，节点记录日志，不回滚源事务、不阻止后续处理、不重放。专用线程的生命周期先于撤权事件发布组件启动，晚于这些组件停止。节点关闭时最多等待 5 秒处理队列中的任务；超时后记录并丢弃尚未开始的任务，并请求中断正在运行的任务。

## 双通道通知总线（`notification`）

- **发布与投递。** `NotificationBus` 在调用方的 JDBC 事务内执行 `pg_notify`。PostgreSQL 在提交后才投递，回滚则不投递。通知可能丢失，不能用是否收到了通知判断账号是否有效。
- **订阅与恢复。** 首次订阅或重连时先完成 `LISTEN`，再调用订阅方的 `resync`，避免先读取再监听而漏掉中间的变化。同批通知中回调抛出异常的订阅者各补一次 `resync`。订阅方按需重读状态或唤醒调度器，通知总线不重放历史消息。
- **双 `LISTEN` 物理隔离**：高频执行流（`harness_realtime`、`harness_stream_catchup`）独占一条数据库连接；控制通知（系统设置、环境、插件、登出、空间权限、Work 唤醒等）共用另一条连接，减少高频文本流对控制消息的影响。
- **通用分发原语**：提供进程内订阅登记、流游标记录 `SourceSubscribed`、游标推送与失效通知，供各层直接复用。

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
