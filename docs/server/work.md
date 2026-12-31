# Durable Work

对话执行和定时任务共用 [Work](../../server/work/pom.xml)。业务模块在写入业务变更的同一事务里登记待办，PostgreSQL 同时保存两者，无需另设消息队列。插件凭据刷新等任务使用各自的表和租约。

`durable_work` 只记录**哪个目标、最早何时需要处理**。每个 `(target_kind, target_id)` 至多一行。例如，同一对话分支有两条新命令，命令仍分别保存，但只需唤醒一次。后台执行者（Worker）认领后重新读取业务状态，决定接下来做什么。

## 调度状态机与核心不变量

认领只取得一段时间内的处理权（租约）。如果执行期间同一目标又收到命令，旧执行者还能删掉任务吗？

```mermaid
---
title: 任务认领
---
flowchart TD
  A[到期且无有效租约] --> B[认领并记下唤醒版本]
  B --> C{完成时仍持有租约？}
  C -->|否| D[拒绝旧执行者写回]
  C -->|是| E{唤醒版本有变化？}
  E -->|否| F[删除任务行]
  E -->|是| G[清除租约，保留待办]
```

认领事务结束后再执行任务，长任务定期续租。完成时租约决定能否写回，唤醒版本决定能否删行。执行者失联时无需等待它主动归还，租约到期后其他符合条件的执行者可重新认领。

- **数据库单一时钟**：到期时刻（`available_at`）、租约截止点与到期判断均取 PostgreSQL 服务器时钟。写入的时刻取 `statement_timestamp()` 并截断到毫秒，认领时的到期与租约比较取未截断的 `statement_timestamp()`，即时唤醒判定取 `clock_timestamp()`。租约签发与常规延迟重试只传相对时长 `Duration`，消除多台 Server 之间的系统时钟漂移；`SCHEDULE` 等日历任务通过 `requestAt` 登记毫秒精度的绝对时刻（`Instant`）。
- **并发唤醒（`wake_version`）**：新行版本从 1 开始。后续请求把版本加 1，保留较早的到期时间，不打断当前租约。完成时，若版本和认领时相同就删行，若不同只清除租约。重排时，版本相同则采用指定时间，版本不同则取现有时间与指定时间中较早的一个，避免把并发请求推迟。
- **租约归属**：持有者操作先锁任务行，再用独立语句读取数据库时间。只有 `lease_token` 匹配且 `lease_until` 严格晚于该时间，才算仍持有租约。续租的新截止点和相对重排的到期时间也以这次读取为起点。租约过期后，即使还未被接管，旧持有者也不能写回。

### 目标与业务记录

**目标类型按模块注册**：队列本身不耦合任何业务，要求 `target_kind` 匹配 `^[A-Z][A-Z0-9_]{0,15}$`：

- Harness 内核：`THREAD`（线程推进）、`TOOL`（工具调用）、`JOB`（后台 shell 执行）、`JOB_WAIT`（按线程检查是否投递等待提醒）
- Platform 执行适配：`WS_CHECKPOINT`（按 `TURN_END` Entry ID 捕获托管文件检查点）
- 执行驱动：`MODEL`（Builtin 模型调用）、`LOCAL_EXECUTION`（Local 原生回合）
- Studio：`SCHEDULE`（按个人定时任务 ID 触发）、`WS_REBUILD`（按分支 ID 恢复未释放的重建占用）、`WS_CLEANUP`（按已删除的公开分支 ID 清理托管工作目录）。[清理任务](../../server/studio/src/main/java/fun/fengwk/kkstudio/studio/ManagedWorkspaceCleanup.java)在删除事务内登记，按环境路由，不清理用户指定的已有目录。

## 唤醒

新请求、完成、重排或释放后，只要任务行仍存在且已经到期，就在调用方**同一个数据库事务**内经 [`NotificationBus`](common.md#notificationbus) 登记 `durable_work` 提示。即使当前租约仍有效也会提示，但不会绕过认领条件。提交后才投递；回滚不发，未来到期的任务由轮询发现。

通知载荷为精确的 `target_kind` 字符串，用来低延迟唤醒对应类型的调度器。如果数据库 `LISTEN` 连接断开重连，框架会统一唤醒全部已装配调度器，同时每个调度器仍保留周期轮询补漏。

## 认领与写回

`request` 的延迟和 `reschedule` 的延迟必须是非负整毫秒，认领和续租时长至少 1 毫秒且为整毫秒。首次插入时固定 `route_key`，包括空值。合并请求传空表示不变，传非空值必须与原值相同，否则抛出 `IllegalArgumentException`。插入冲突后锁行合并；若竞争事务已删行，重新尝试插入。

Platform 在认领事务内把本节点可服务的环境 ID 作为路由键集合交给 Work。目标 ID 与非空路由键都是正值 `bigint`。Work 只比较路由键，不解释环境状态，也不读 Platform 表；租约令牌仍为 UUID。`claimNext` 不提供集合时只能认领无路由键的任务。无候选返回空；成功返回目标 ID、认领时的唤醒版本、租约令牌、截止时刻与路由键。

### 如何跳过被锁的队首

[`DurableWorkStore.claimNext`](../../server/work/src/main/java/fun/fengwk/kkstudio/work/DurableWorkStore.java) 在同一条递归公共表表达式（CTE）语句内完成候选筛选与单行加锁，再于同一事务内写回租约：

1. 只考虑同 `target_kind`、`available_at <= statement_timestamp()` 且 `lease_until` 为空或不晚于 `statement_timestamp()` 的记录。
2. 每轮分别从「无环境行」和「每个可服务环境对应的行」各取一条 `(available_at, target_id)` 严格晚于上一轮已跳过位置的索引首行，取全局最小的一条作为唯一候选。无环境行与各环境行分别走对应部分索引前缀，不扫描不可服务环境的前排积压。
3. 对该候选按 `(target_kind, target_id)` 主键复核 `available_at`、`route_key` 及租约仍满足认领条件后尝试 `FOR UPDATE SKIP LOCKED`。行被锁定或复核不符时不加锁、不阻塞，在同一语句快照内从它的 `(available_at, target_id)` 之后继续；一旦加锁成功即停止递归。因此只锁定胜出的全局最早可认领行，不锁住被跳过的队首。
4. 在同一事务内将租约写回该行，租约起点为截断到毫秒的 `statement_timestamp()`（`date_trunc('milliseconds', statement_timestamp())`），截止点加认领时长。

对应的认领部分索引如下：

- `idx_durable_work_available (target_kind, available_at, target_id)`，`where route_key is null`：服务无环境任务候选。
- `idx_durable_work_route_available (route_key, target_kind, available_at, target_id)`，`where route_key is not null`：服务按环境认领候选，其 `route_key` 左前缀也供环境删除前检查「该环境是否仍有关联 Work」（该列无外键，Platform 通过 Work 的只读接口查询）。

租约是否过期在选取候选和按主键复核时判断，不按到期时间全表调度。租约字段不参与索引，续租若能在原数据页中写入新行版本，PostgreSQL 可以复用已有索引项（HOT 更新）。

### 认领后业务目标已不存在

`target_id` 没有外键。Harness 的 PostgreSQL 适配器 [`PostgresqlWorkStore`](../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/store/PostgresqlWorkStore.java) 在返回任务前检查目标。目标不存在就删除该待办、记录警告并继续找下一条。单次 `claimNext` 清理到第 64 条时，登记该类型的唤醒并返回空。因此**返回空不一定表示队列已空**。这一步属于 Platform，不是通用 Work 的认领条件。

### 持有者写回与失权

`renew`、`complete`、`reschedule`、`finishUnchangedClaim` 在任务不存在时抛出 `IllegalStateException`，令牌不符或租约过期时抛出 `IllegalArgumentException`。调用方不能提交依赖该租约的业务变更。

| 操作 | 写回规则 |
| --- | --- |
| `renew` | 新截止点必须晚于原截止点才更新并返回 `true`，否则返回 `false` |
| `complete` | 删除后返回空；若有并发唤醒，返回清除租约后的记录 |
| `reschedule` | 释放租约，按锁后数据库时间加延迟重排；若有并发唤醒，保留两个到期时间中较早的一个 |
| `release` | 立即归还，不增加唤醒版本；失权返回 `false` |
| `releasePreservingDue` | 仅清除租约；失权或唤醒版本已变返回 `false` |
| `finishUnchangedClaim` | 要求唤醒版本未变，否则抛出 `IllegalArgumentException`。`following` 为空则删除，否则按指定的毫秒精度绝对时刻重排并释放租约 |
| `delete` | 按目标直接删除，不检查租约，返回是否删到记录，不用于持有者确认完成 |

`JOB` 的目标 ID 是 `harness_shell_job.id`。业务登记与带目标环境亲和性的 Work 请求同事务提交，结果与 Work 完成也同事务提交。节点移交只停止本地心跳、释放租约，不取消远端执行；接管只重新挂接原调用。READY 取消时同事务清除 Work；RUNNING 取消不等于执行已结束。环境无关的超期清扫跳过有效租约。

## 接入契约与专用语义

| 机制 | 核心契约与保护边界 |
| --- | --- |
| **持久化与分发** | 源码位于 [`server/work/src/main/java/fun/fengwk/kkstudio/work`](../../server/work/src/main/java/fun/fengwk/kkstudio/work)，提供唯一的 `durable_work` SQL 实现、通知订阅辅助与限制并发数的分发器（Studio 与 Harness 调度器共用）。停机时，Studio 先停止领取，再等待已领取的任务结束，最多 10 秒，超时中断；Harness 的排空与移交由 Web 生命周期独立协调 |
| **事务内锁行（`lockClaimed`）** | 仅允许在活动数据库事务内调用；调用方必须**先锁业务行、再锁 `durable_work` 行**，避免与业务写事务产生逆序死锁。任务行不存在或令牌不匹配时返回空，不锁任务行。令牌匹配但在拿到锁后判定租约已过期时也返回空，包括等待行锁期间到期的情况；此时行锁仍保留到事务结束 |
| **环境亲和性过滤** | 声明了 `route_key` 的任务，仅当目标环境未删除、归属账号启用、租约记录的 `owner_authorization_epoch` 与账号当前的 `authorization_epoch` 一致，且**当前 Server 节点**持有未过期的 `READY` 连接租约时才会被认领，确保任务只落到连着目标宿主机的节点上 |
| **定时任务（`SCHEDULE`）语义** | 下一次触发时刻唯一存于 `durable_work('SCHEDULE', id).available_at`；停机时用 `releasePreservingDue` 归还尚未开工的任务，避免改变原定触发时刻 |

## 持久化表字段结构

`work` 模块独占写入 [`V1__schema.sql`](../../server/schema/src/main/resources/db/migration/V1__schema.sql) 中的 `durable_work` 表（列清单受 `check.mjs` 自动核对）。

### `durable_work`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `target_kind` | `varchar(16)` | PK，`NOT NULL` | 模块定义的 target 类型，1–16 个大写字母、数字或下划线，首字符为字母 |
| `target_id` | `bigint` | PK，`NOT NULL`，正数 | 无外键：目标可属于不同业务表；与 target_kind 共同标识任务目标 |
| `available_at` | `timestamptz(3)` | `NOT NULL` | 最早可被 claim 的时间（毫秒精度） |
| `wake_version` | `bigint` | `NOT NULL`，正数 | wake 计数（从 1 递增） |
| `lease_token` | `uuid` | 可空 | 当前 lease token UUID（与 lease_until 同时存在或同时缺失） |
| `lease_until` | `timestamptz(3)` | 可空 | 当前 lease 到期时间（毫秒精度） |
| `route_key` | `bigint` | 可空，正数 | 无外键：可选不透明 ID 路由键，含义由平台适配器决定；非空时仅可服务集合包含该路由键的节点可认领 |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 创建时间（毫秒精度） |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 最后更新时间（毫秒精度），应用侧维护 |

## 验证入口

- **认领与失权**：[`DurableWorkStoreIntegrationTest`](../../server/work/src/test/java/fun/fengwk/kkstudio/work/DurableWorkStoreIntegrationTest.java) 在真实 PostgreSQL 上覆盖唤醒合并、到期认领、租约过期接管、版本校验、环境亲和性与事务回滚撤销通知。重点检查等待行锁期间租约到期后，旧执行者不能提交。
- **并发选行**：[`DurableWorkClaimConcurrencyTest`](../../server/work/src/test/java/fun/fengwk/kkstudio/work/DurableWorkClaimConcurrencyTest.java) 验证路由集合重叠时不重复、不漏领，同一到期时间下跳过被锁队首且只锁胜出行。
- **业务目标**：[`PostgresqlWorkTest`](../../server/platform/runtime/src/test/java/fun/fengwk/kkstudio/platform/harness/store/PostgresqlWorkTest.java) 验证清除目标已不存在的 `JOB` 后仍能认领后续有效任务。

---

上级：[Server](README.md) · [系统设计](../system-design.md)
