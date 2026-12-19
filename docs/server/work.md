# Durable Work

KK Studio 不引入独立的 Redis、Kafka 或 RabbitMQ 消息队列，而是通过 [`server/work`](../../server/work/pom.xml) 复用 PostgreSQL 的单张 `durable_work` 表作为全仓统一的持久化后台任务邮箱。

每个 `(target_type, target_id)` 在表中**至多存在一行**，只表达一件事：「这个目标需要在某个时刻被处理一次」。真正的业务状态始终留在各自领域表里，后台 Worker 认领到任务后必须重读当前业务状态再决定动作。

## 调度状态机与核心不变量

```mermaid
---
title: durable_work 状态流转
---
flowchart TD
  Req["写入或合并请求<br>wake_version+1<br>取更早到期时间"] --> Due["到期且无有效租约"]
  Due --> Claim["Worker 并发认领<br>FOR UPDATE SKIP LOCKED"]
  Claim --> Run["事务外执行 · 定期续租"]
  Run -- "完成（期间无新唤醒）" --> Del["删除任务行"]
  Run -- "完成（期间有新唤醒）" --> ReDue["释放租约 · 立即可领"]
  Run -- "需要重试或延迟" --> Later["释放租约 · 推迟 delay"]
```

- **数据库单一时钟**：到期时刻（`available_at`）、租约截止点与到期判断均取 PostgreSQL 服务器时钟（`statement_timestamp()` 截断到毫秒，即时唤醒判定取 `clock_timestamp()`）。租约签发与常规延迟重试只传相对时长 `Duration`，消除多台 Server 之间的系统时钟漂移；`SCHEDULE` 等日历任务支持通过 `requestAt` / `rescheduleAt` 传入毫秒精度绝对 `Instant`。
- **不吞并发唤醒（`wake_version`）**：Worker 正在处理任务期间，如果同一目标又来了新请求，数据库会把 `wake_version` 加 1。任务完成时只有版本号未变化才删除该行；版本号已变则保留行并立即释放租约，确保新变更立刻被再处理一次。
- **租约令牌防乱序写回**：续租（`renew`）、完成（`complete`）、重排（`reschedule`）与事务内锁行（`lockClaimed`）均严格核对 `lease_token` 与租约未过期。一旦节点卡顿导致租约过期被其他节点接管，旧节点的迟到写回会被直接拒绝。
- **目标类型按模块注册**：队列本身不耦合任何业务，只要求 `target_type` 为 ≤ 16 字符的大写标识：
  - Harness 内核：`THREAD`（线程推进）、`TOOL`（工具调用）
  - 执行驱动：`MODEL`（Builtin 模型调用）、`LOCAL_TURN`（Local 原生回合）
  - 产品应用：`CANVAS_RUN`（画布函数运行）、`SCHEDULE`（空间定时排期）

## 唤醒

请求入队、有新唤醒的完成、重排与显式释放，都会在调用方**同一个数据库事务**内经 Common 的 [`NotificationBus`](common.md#notificationbus) 登记一条 `durable_work` 通知（提交后发送、回滚不发；尚未到期的未来任务不额外发通知）。

通知载荷为精确的 `target_type` 字符串，用来低延迟唤醒对应类型的调度器。如果数据库 `LISTEN` 连接断开重连，框架会统一唤醒全部已装配调度器，同时每个调度器仍保留周期轮询补漏。

## 接入契约与专用语义

| 机制 | 核心契约与保护边界 |
| --- | --- |
| **持久化与分发骨架** | 源码位于 [`server/work/src/main/java/fun/fengwk/kkstudio/work`](../../server/work/src/main/java/fun/fengwk/kkstudio/work)，提供唯一的 `durable_work` SQL 实现、通知订阅辅助与有界并发分发骨架（Canvas、ChatSpace 与 Harness 调度器共用；Harness 启停另由 Web 排空生命周期协调） |
| **事务内锁序（`lockClaimed`）** | 仅允许在活动数据库事务内调用；调用方必须**先锁业务行、再锁 `durable_work` 行**，避免与业务写事务产生逆序死锁 |
| **环境亲和性过滤** | 声明了 `required_environment_id` 的任务，仅当目标环境未删除、归属账号启用、租约记录的归属账号授权代次仍匹配，且**当前 Server 节点**持有未过期的 `READY` 连接租约时才会被认领，确保任务只落到连着目标宿主机的节点上 |
| **定时排期（`SCHEDULE`）语义** | 下一次触发时刻唯一存于 `durable_work('SCHEDULE', id).available_at`；节点停机归还尚未开工的认领时，仅清除租约字段，保持 `available_at` 与 `wake_version` 原封不动 |

## 持久化表字段结构

`work` 模块独占写入 [`V1__schema.sql`](../../server/schema/src/main/resources/db/migration/V1__schema.sql) 中的 `durable_work` 表（列清单受 `check.mjs` 自动核对）。

### `durable_work`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `target_type` | `varchar(16)` | 复合 PK，`NOT NULL` | 任务类别标识（如 `THREAD`、`TOOL`、`MODEL`、`LOCAL_TURN`、`CANVAS_RUN`、`SCHEDULE`） |
| `target_id` | `uuid` | 复合 PK，`NOT NULL` | 目标业务实体 UUID（同目标合并去重） |
| `available_at` | `timestamptz(3)` | `NOT NULL` | 数据库时钟下最早可认领时刻 |
| `wake_version` | `bigint` | `NOT NULL` | 并发唤醒单调版本号（防吞唤醒） |
| `lease_token` | `uuid` | 可空 | 当前认领租约令牌（防迟到写回） |
| `lease_until` | `timestamptz(3)` | 可空 | 当前租约到期时刻（与 `lease_token` 成对维护） |
| `required_environment_id` | `uuid` | 可空 | 环境亲和性约束（仅持有该环境 `READY` 租约的节点可认领） |

## 验证入口

真实 PostgreSQL 集成测试位于 [`DurableWorkStoreIntegrationTest`](../../server/work/src/test/java/fun/fengwk/kkstudio/work/DurableWorkStoreIntegrationTest.java)，覆盖唤醒合并、到期认领、租约过期接管、版本校验、环境亲和性与事务回滚撤销通知。

## 参考文档

- [Common](common.md)：领域错误模型、严格 JSON 编解码与统一输入 Schema

---

上级：[Server](README.md) · [系统设计](../system-design.md)
