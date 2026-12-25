# Durable Work

对话执行、画布函数和定时排期共用 [Work](../../server/work/pom.xml)。业务模块在写入业务变更的同一事务里登记待办，PostgreSQL 同时保存两者，无需另设消息队列。插件凭据刷新等任务使用各自的表和租约。

`durable_work` 只记录**哪个目标、最早何时需要处理**。每个 `(target_kind, target_id)` 至多一行。例如，同一对话分支有两条新命令，命令仍分别保存，但只需唤醒一次。后台执行者（Worker）认领后重新读取业务状态，决定接下来做什么。

## 调度状态机与核心不变量

```mermaid
---
title: 任务认领
---
flowchart TD
  Req["写入或合并请求<br>wake_version+1<br>取更早到期时间"] --> Due["到期且无有效租约"]
  Due --> Claim["Worker 并发认领<br>FOR UPDATE SKIP LOCKED"]
  Claim --> Run["事务外执行 · 定期续租"]
  Run -- "完成（期间无新唤醒）" --> Del["删除任务行"]
  Run -- "完成时已有新唤醒" --> ReDue["释放租约，保留待办"]
  Run -- "需要重排" --> Later["释放租约，更新到期时间"]
```

- **数据库单一时钟**：到期时刻（`available_at`）、租约截止点与到期判断均取 PostgreSQL 服务器时钟。写入的时刻取 `statement_timestamp()` 并截断到毫秒，认领时的到期与租约比较取未截断的 `statement_timestamp()`，即时唤醒判定取 `clock_timestamp()`。租约签发与常规延迟重试只传相对时长 `Duration`，消除多台 Server 之间的系统时钟漂移；`SCHEDULE` 等日历任务通过 `requestAt` 登记毫秒精度的绝对时刻（`Instant`）。
- **并发唤醒（`wake_version`）**：新行版本从 1 开始。后续请求把版本加 1，保留较早的到期时间，不打断当前租约。完成时，若版本和认领时相同就删行，若不同只清除租约。重排时，版本相同则采用指定时间，版本不同则取现有时间与指定时间中较早的一个，避免把并发请求推迟。
- **租约归属**：持有者操作先锁任务行，再用独立语句读取数据库时间。只有 `lease_token` 匹配且 `lease_until` 严格晚于该时间，才算仍持有租约。续租的新截止点和相对重排的到期时间也以这次读取为起点。租约过期后，即使还未被接管，旧持有者也不能写回。
- **目标类型按模块注册**：队列本身不耦合任何业务，要求 `target_kind` 匹配 `^[A-Z][A-Z0-9_]{0,15}$`：
  - Harness 内核：`THREAD`（线程推进）、`TOOL`（工具调用）、`JOB`（后台 shell 执行）
  - 执行驱动：`MODEL`（Builtin 模型调用）、`LOCAL_TURN`（Local 原生回合）
  - 产品应用：`CANVAS_RUN`（画布函数运行）、`SCHEDULE`（空间定时排期）

## 唤醒

新请求、完成、重排或释放后，只要任务行仍存在且已经到期，就在调用方**同一个数据库事务**内经 [`NotificationBus`](common.md#notificationbus) 登记 `durable_work` 提示。即使当前租约仍有效也会提示，但不会绕过认领条件。提交后才投递；回滚不发，未来到期的任务由轮询发现。

通知载荷为精确的 `target_kind` 字符串，用来低延迟唤醒对应类型的调度器。如果数据库 `LISTEN` 连接断开重连，框架会统一唤醒全部已装配调度器，同时每个调度器仍保留周期轮询补漏。

Platform 在 claim 的同一物理事务内、候选查询之前，读取本节点持有的 READY 环境路由集合，要求租约有效、环境未删除、所有者启用且授权代次匹配。Work 不读取 Platform 表，仅按该集合过滤 `required_environment_id`；无亲和性的任务照常认领。

`JOB` 的目标 ID 是 `harness_shell_job.id`，登记任务与请求带目标环境亲和性的 Work 在同一事务内提交。处理器复用内核的领取准入与心跳续租；任务结果和 Work 完成在同一事务内提交。节点移交时停止本地心跳并释放领取，不取消远端命令；接管节点只重新挂接原 invocation。READY 取消在原事务内立即结束并清除 Work；RUNNING 取消等待真实终态。环境无关的定时清扫处理长时间离线任务，跳过有效租约。模型以 `background=true` 调用 `shell` 时登记该任务，并立即返回启动结果。

## 接入契约与专用语义

| 机制 | 核心契约与保护边界 |
| --- | --- |
| **持久化与分发骨架** | 源码位于 [`server/work/src/main/java/fun/fengwk/kkstudio/work`](../../server/work/src/main/java/fun/fengwk/kkstudio/work)，提供唯一的 `durable_work` SQL 实现、通知订阅辅助与有界并发分发骨架（Canvas、ChatSpace 与 Harness 调度器共用）。停机时，Canvas 与 ChatSpace 先停止领取，再限时等待已领取的任务结束或移交；Harness 启停由 Web 排空生命周期协调 |
| **事务内锁行（`lockClaimed`）** | 仅允许在活动数据库事务内调用；调用方必须**先锁业务行、再锁 `durable_work` 行**，避免与业务写事务产生逆序死锁。任务行不存在或令牌不匹配时返回空，不锁任务行。令牌匹配但在拿到锁后判定租约已过期时也返回空，包括等待行锁期间到期的情况；此时行锁仍保留到事务结束 |
| **环境亲和性过滤** | 声明了 `required_environment_id` 的任务，仅当目标环境未删除、归属账号启用、租约记录的归属账号授权代次仍匹配，且**当前 Server 节点**持有未过期的 `READY` 连接租约时才会被认领，确保任务只落到连着目标宿主机的节点上 |
| **定时排期（`SCHEDULE`）语义** | 下一次触发时刻唯一存于 `durable_work('SCHEDULE', id).available_at`；停机时用 `releasePreservingDue` 归还尚未开工的任务，须租约仍有效且唤醒版本未变。成功时仅清除租约字段，保留 `available_at` 与 `wake_version` |

## 持久化表字段结构

`work` 模块独占写入 [`V1__schema.sql`](../../server/schema/src/main/resources/db/migration/V1__schema.sql) 中的 `durable_work` 表（列清单受 `check.mjs` 自动核对）。

### `durable_work`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `target_kind` | `varchar(16)` | PK，`NOT NULL` | 模块定义的 target 类型，1–16 个大写字母、数字或下划线，首字符为字母 |
| `target_id` | `uuid` | PK，`NOT NULL` | 无外键：目标可属于不同业务表；与 target_kind 共同标识任务目标 |
| `available_at` | `timestamptz(3)` | `NOT NULL` | 最早可被 claim 的时间（毫秒精度） |
| `wake_version` | `bigint` | `NOT NULL` | wake 计数（从 1 递增） |
| `lease_token` | `uuid` | 可空 | 当前 lease token UUID（与 lease_until 同时存在或同时缺失） |
| `lease_until` | `timestamptz(3)` | 可空 | 当前 lease 到期时间（毫秒精度） |
| `required_environment_id` | `uuid` | 可空 | 无外键：Work 不依赖 Platform；任务所需环境 ID，非空时仅持有其有效 READY 路由的节点可认领 |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 创建时间（毫秒精度） |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 最后更新时间（毫秒精度），应用侧维护 |

## 验证入口

真实 PostgreSQL 集成测试位于 [`DurableWorkStoreIntegrationTest`](../../server/work/src/test/java/fun/fengwk/kkstudio/work/DurableWorkStoreIntegrationTest.java)，覆盖唤醒合并、到期认领、租约过期接管、版本校验、环境亲和性与事务回滚撤销通知。

## 参考文档

- [Common](common.md)：领域错误模型、严格 JSON 编解码与统一输入 Schema

---

上级：[Server](README.md) · [系统设计](../system-design.md)
