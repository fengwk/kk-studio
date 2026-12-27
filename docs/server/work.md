# Durable Work

对话执行和定时排期共用 [Work](../../server/work/pom.xml)。业务模块在写入业务变更的同一事务里登记待办，PostgreSQL 同时保存两者，无需另设消息队列。插件凭据刷新等任务使用各自的表和租约。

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
  - 产品应用：`SCHEDULE`（空间定时排期）

## 唤醒

新请求、完成、重排或释放后，只要任务行仍存在且已经到期，就在调用方**同一个数据库事务**内经 [`NotificationBus`](common.md#notificationbus) 登记 `durable_work` 提示。即使当前租约仍有效也会提示，但不会绕过认领条件。提交后才投递；回滚不发，未来到期的任务由轮询发现。

通知载荷为精确的 `target_kind` 字符串，用来低延迟唤醒对应类型的调度器。如果数据库 `LISTEN` 连接断开重连，框架会统一唤醒全部已装配调度器，同时每个调度器仍保留周期轮询补漏。

## 认领与写回

`request` 的延迟和 `reschedule` 的延迟必须是非负整毫秒，认领和续租时长至少 1 毫秒且为整毫秒。首次插入时固定 `required_environment_id`，包括空值。合并请求传空表示不变，传非空值必须与原值相同，否则抛出 `IllegalArgumentException`。插入冲突后锁行合并；若竞争事务已删行，重新尝试插入。

Platform 在认领事务内先查本节点可服务的环境集合，Work 只按集合过滤，不读 Platform 表。`claimNext` 不提供集合时只能认领不要求环境的任务。无候选返回空；成功返回目标 ID、认领时的唤醒版本、租约令牌、截止时刻与所需环境 ID。

认领在同一条递归 CTE 语句内完成候选筛选与单行加锁，再于同一事务内写回租约：

1. 候选集 `due` 限定同 `target_kind`、`available_at <= statement_timestamp()` 且 `lease_until` 为空或不晚于 `statement_timestamp()`。
2. 每轮分别从「无环境行」和「可服务环境数组中每个环境对应的行」各取一条 `(available_at, target_id)` 严格晚于上一轮已跳过位置的索引首行，合并后只保留全局 `(available_at, target_id)` 最小的一条。无环境行只走无环境部分索引，各环境只走该环境前缀索引，不扫描不可服务环境的前排积压。
3. 只对这一条候选按 `(target_kind, target_id)` 主键复核 `available_at`、`required_environment_id` 和租约仍有效后尝试 `FOR UPDATE SKIP LOCKED`。若该行已被其他事务锁定或复核不符，不加锁也不阻塞，在同一语句快照内从它的 `(available_at, target_id)` 之后继续下一轮；一旦加锁成功即停止递归。
4. 事务内将租约写回该行，租约起点为截断到毫秒的 `statement_timestamp()`（`date_trunc('milliseconds', statement_timestamp())`），截止点再加认领时长。

这套流程只锁定最终胜出的全局最早可认领行，不会因跳过被锁队首而锁住其他类型的队首，同时保留按 `(available_at, target_id)` 的全局顺序和跳锁能力。对应的认领部分索引如下：

- `idx_durable_work_available (target_kind, available_at, target_id)`，`where required_environment_id is null`：服务无环境任务候选。
- `idx_durable_work_environment_available (required_environment_id, target_kind, available_at, target_id)`，`where required_environment_id is not null`：服务按环境认领候选，其 `required_environment_id` 左前缀也供环境删除前检查「该环境是否仍有关联 Work」（该列无外键，Platform 直接查本表）。
- `idx_durable_work_lease_until (lease_until, target_kind, target_id)`（`where lease_until is not null`）：过期租约扫描。

`renew`、`complete`、`reschedule`、`finishUnchangedClaim` 在任务不存在时抛出 `IllegalStateException`，令牌不符或租约过期时抛出 `IllegalArgumentException`。调用方不能提交依赖该租约的业务变更。

| 操作 | 写回规则 |
| --- | --- |
| `renew` | 新截止点必须晚于原截止点才更新并返回 `true`，否则返回 `false` |
| `complete` | 删除后返回空；若有并发唤醒，返回清除租约后的记录 |
| `release` | 立即归还，不增加唤醒版本；失权返回 `false` |
| `releasePreservingDue` | 仅清除租约；失权或唤醒版本已变返回 `false` |
| `finishUnchangedClaim` | 要求唤醒版本未变，否则抛出 `IllegalArgumentException`。`following` 为空则删除，否则按指定的毫秒精度绝对时刻重排并释放租约 |
| `delete` | 按目标直接删除，不检查租约，返回是否删到记录，不用于持有者确认完成 |

`JOB` 的目标 ID 是 `harness_shell_job.id`，登记任务与请求带目标环境亲和性的 Work 在同一事务内提交。处理器复用内核的领取准入与心跳续租；任务结果和 Work 完成在同一事务内提交。节点移交时停止本地心跳并释放领取，不取消远端命令；接管节点只重新挂接原 invocation。READY 取消在原事务内立即结束并清除 Work；RUNNING 取消等待真实终态。环境无关的定时清扫处理长时间离线任务，跳过有效租约。模型以 `background=true` 调用 `shell` 时登记该任务，并立即返回启动结果。

## 接入契约与专用语义

| 机制 | 核心契约与保护边界 |
| --- | --- |
| **持久化与分发** | 源码位于 [`server/work/src/main/java/fun/fengwk/kkstudio/work`](../../server/work/src/main/java/fun/fengwk/kkstudio/work)，提供唯一的 `durable_work` SQL 实现、通知订阅辅助与限制并发数的分发器（ChatSpace 与 Harness 调度器共用）。停机时，ChatSpace 先停止领取，再限时等待已领取的任务结束或移交；Harness 启停由 Web 排空生命周期协调 |
| **事务内锁行（`lockClaimed`）** | 仅允许在活动数据库事务内调用；调用方必须**先锁业务行、再锁 `durable_work` 行**，避免与业务写事务产生逆序死锁。任务行不存在或令牌不匹配时返回空，不锁任务行。令牌匹配但在拿到锁后判定租约已过期时也返回空，包括等待行锁期间到期的情况；此时行锁仍保留到事务结束 |
| **环境亲和性过滤** | 声明了 `required_environment_id` 的任务，仅当目标环境未删除、归属账号启用、租约记录的归属账号授权代次仍匹配，且**当前 Server 节点**持有未过期的 `READY` 连接租约时才会被认领，确保任务只落到连着目标宿主机的节点上 |
| **定时排期（`SCHEDULE`）语义** | 下一次触发时刻唯一存于 `durable_work('SCHEDULE', id).available_at`；停机时用 `releasePreservingDue` 归还尚未开工的任务，避免改变原定触发时刻 |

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

---

上级：[Server](README.md) · [系统设计](../system-design.md)
