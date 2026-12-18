# L1 集群与通信基础

L1 是 `platform-runtime` 的最底层（源码位于 [`server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform`](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform) 下的 `cluster`、`events`、`notification`、`persistence`、`secret`、`i18n` 6 个包）。它完全不含业务与产品语义，也不向上依赖任何 L2 或 L3 模块，只为上层提供单机与多节点集群共用的基础通信与协调能力。

## 集群节点租约与心跳回收

- **按配置开启集群模式**：节点启动时，仅当同时配置了 `kk-studio.cluster.internal-url` 与 `kk-studio.cluster.secret` 时才向 `cluster_node` 注册本机内部地址；缺省保持单节点模式，绝不从 HTTP `Host` 头猜测节点地址。
- **心跳续租与定期回收**：每次心跳（默认 **15 秒**）先续约 `cluster_node` 租约（默认 **45 秒**，若行丢失立即补偿注册），再经 L1 钩子续约本机实时订阅。两者均成功后按 **60 秒**间隔在独立短事务中清理过期订阅与离线节点。
- **停机先后顺序**：集群生命周期相位为 `Integer.MAX_VALUE - 1`（低于执行内核排空相位 `Integer.MAX_VALUE`），保证启动时先注册节点、停机时先排空执行再释放订阅与注销节点。

## 跨节点内部认证与有界 RPC

多节点之间直接通过受认证的复用连接通信，采用双层防护：**TLS 保护机密性与服务端身份，HMAC-SHA256 保护调用方身份与防重放**：

| 机制 | 精确约束 |
| --- | --- |
| **强制 HTTPS 直连** | `kk-studio.cluster.internal-url` 仅接受 `https://`（非 `https` 直接拒绝启动）；专用直连客户端不继承 JVM 或后端代理，通过 `kk-studio.cluster.ssl-bundle` 独立配置信任证书 |
| **HMAC 防重放** | 对请求方法、路径（含查询串）与目标节点做 HMAC-SHA256 签名，校验时间戳偏差（默认 **30 秒**）并拒绝时间窗内的重复 nonce |
| **有界节点 RPC（`NodeRpc`）** | 在节点间 Mux 连接上提供强类型、限长、有界超时的过程调用传输；受管环境域实现环境查询、宿主准备、运行态与更新路由及 Daemon Grant 同步/吊销处理器，L3 实现授权与 P2P 信令处理，另支撑 IDE 控制命令及超大实时载荷回拉 |

## 领域事件契约与异步清理顺序

为了实现「最短状态路径」（账号停用、资产失效、空间撤权各自只锁并提交本域变更，不跨层反锁上层空间），L1 定义了两类标准不可变领域事件（`PlatformAccessRevokedEvent` 与 `PlatformAccountEnabledEvent`），并同步定义通用流游标订阅记录 `SourceSubscribed`：

| 事件 | 发布来源 | 携带事实与下游语义 |
| --- | --- | --- |
| `UserDisabled` | L2 账号服务 | `userId`；可逆暂停（ChatSpace 仅卸下 `durable_work` 闹钟，保留排期 `enabled`） |
| `PlatformAccountEnabledEvent` | L2 账号服务 | `userId`；账号恢复启用时，ChatSpace 复核资格后自动重新装回有效排期闹钟 |
| `AssetUnavailable` | L2 环境 / 目录服务 | `type`（`ENVIRONMENT` / `AGENT`）、`assetId`、`ownerId` |
| `AgentDelegationRemoved` | L2 目录服务 | `ownerId`、`parentAgentId`、`removedSubagentIds`（列表） |
| `ScopeAccessChanged` | L4 空间撤权 | `scopeId`、`removedMemberId`、`assetOwnerId`、`revokedAgentIds`、`revokedEnvironmentIds` |

所有跨层监听器均在源事务提交后（`AFTER_COMMIT`）开启新的独立短事务（`REQUIRES_NEW`），按固定优先级顺序执行：

```mermaid
---
title: 撤权事件执行顺序
---
flowchart TD
  Pub["源域短事务提交"] --> E["发布撤权领域事件<br>AccessRevoked"]
  E --> O1["@Order(10) Environment<br>断开旧连接"]
  O1 --> O2["@Order(20) ChatSpace<br>清理共享 · 停排期"]
  O2 --> O3["@Order(30) Canvas<br>停止函数运行"]
  O3 --> O4["@Order(40) Harness<br>停止活跃回合"]
```

## 双通道通知总线（`notification`）

- **事务感知提示**：实现 Common 的 `NotificationBus`，发布动作登记在调用方当前事务中，提交后投递、回滚自动取消；通知始终允许丢失，断线重连或发现缺口时合并触发订阅方 `resync` 回调重读数据库。
- **双 `LISTEN` 物理隔离**：高频执行流（`harness_realtime`、`harness_stream_catchup`）独占一条数据库连接；控制通知（系统设置、环境、插件、登出、空间权限、Work 唤醒等）共用另一条连接，杜绝高频文本流阻塞控制消息。
- **通用分发原语**：提供业务无关的进程内订阅登记、游标推送与失效封装，供各层直接复用。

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
