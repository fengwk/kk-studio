# ChatSpace 数据模型

[ChatSpace](../../../server/apps/chat-space/pom.xml) 独占写入下列 16 张表。查谁能进入空间，看成员表；查能借用哪些资产，看共享表；查会话放在哪里，看会话放置表。定时任务定义、创建事实与提交记录分开保存。完整约束见 [`V1__schema.sql`](../../../server/schema/src/main/resources/db/migration/V1__schema.sql)。

## 16 张表结构关系

删除一条记录前，沿箭头反向查谁还依赖它。图中只列成员、目录和定时任务的主要外键，箭头指向被引用的行。

```mermaid
---
title: 空间数据
---
flowchart TD
  A[共享环境或智能体] -->|分享人| M[空间成员]
  M --> S[空间]
  R[定时任务运行] --> D[定时任务定义]
  D -->|续聊或分支| P[会话放置]
  W[托管分支目录] --> P
  P --> G[空间分组]
  G --> S
```

定时任务创建事实不依赖定义行，会话创建预约也不依赖结果会话行。删除结果不会释放原请求键。分支操作、确认凭据等其余关系按下表查。

## 表清单与关键约束

| 表名 | 主键与唯一约束 | 外键与核心不变量 |
| --- | --- | --- |
| `chat_space` | `id`；`default_for_user_id` 唯一（可空） | 记录 `title`、`version`、`archived_at`；默认空间禁止归档 |
| `chat_space_member` | `(space_id, user_id)` | `role` 限 `OWNER` / `MEMBER`；删成员时经复合外键级联清理该成员共享出的环境与 Agent |
| `chat_space_environment` | `(space_id, environment_id)` | 复合外键同时校验分享人是空间成员且为环境所有者；环境物理删时级联清理 |
| `chat_space_agent` | `(space_id, agent_id)` | 同上，校验分享人既是空间成员又是 Agent 所有者 |
| `chat_space_group` | `id`；`(space_id, id)` 唯一；同父、同类型的归一化名唯一，`position` 延迟唯一 | 复合外键保证父子同空间；仅 `ROOT` 和 `TRASH` 无父级、无位置；数据库禁止以自身为父，应用持 `ROOT` 行锁沿父链排除间接环 |
| `chat_space_thread_workspace` | `thread_id` 主键；`(session_id, thread_id)` 引用同会话分支，`(session_id, workspace_mode)` 引用托管会话 | 记录托管分支的实际工作目录和初始提交；删除分支或会话放置时级联删除 |
| `chat_space_delegation` | `(source_control_id, command_key)` 主键，目标命令唯一 | 只记录公开分支间已接纳的委派；来源删除不解除目标的递归限制 |
| `chat_space_merge` | `id` 主键，`(space_id, idempotency_key)` 唯一 | 同一托管会话的两个不同公开根，目标指令通过控制标识跟踪 |
| `chat_space_thread_operation` | `thread_id` 主键；按 `operation_id` 释放 | 重建占用会话全部公开分支，合并同时占用来源与目标 |
| `chat_space_session` | `session_id` 主键；`(space_id, session_id)` 和 `(session_id, workspace_mode)` 分别唯一，供定时任务和托管工作区引用；同级 `position` 延迟唯一 | 必填同空间的 `group_id`（根级指向 `ROOT`）、`environment_id`（`ON DELETE RESTRICT`）和 `workspace_mode`，仅已有目录填写 `cwd` |
| `chat_space_creation` | `(space_id, actor_user_id, kind, scope_id, request_key)` 主键，`thread_id` 唯一 | 保存跨事务创建的请求摘要、首次预留目标与结果；仅 `PREPARING` 持有准备票据和租期。目标永久删除后保留墓碑 |
| `chat_space_trash_confirmation` | `(space_id, actor_id, session_id)` 主键 | 保存 Owner 待提交的删除确认与范围；会话放置或成员关系删除时级联清理。外键只校验成员关系，Owner 资格由应用复核 |
| `chat_space_rebuild_confirmation` | `(space_id, actor_id, session_id)` 主键，`token` 唯一 | 保留该 Owner 对同一会话最近一次重建预览；令牌单次使用，按数据库时钟校验期限。成员关系或对应分支删除时级联清理 |
| `chat_space_schedule` | `id` | `owner_user_id` 引用 `studio_user`。账号停用不改 `enabled`，创建者退出空间则关闭定时任务并保留历史；按 `target_kind` 校验 `NEW_SESSION` / `CONTINUE` / `BRANCH` 必填列；`id` 是创建时分配的正整数，请求摘要保存在 `chat_space_schedule_creation` |
| `chat_space_schedule_creation` | `schedule_id`；`(actor_user_id, space_id, request_key)` 唯一 | 保存创建草稿摘要、结果定时任务 ID 与可选 `deleted_at`；不引用 `chat_space_schedule`，定时任务删除后仍保留；`actor_user_id` 与 `space_id` 外键均为 `ON DELETE RESTRICT`；`request_hash` 限 64 位小写十六进制 |
| `chat_space_schedule_run` | `id`；`(schedule_id, occurrence_key)` 唯一 | 记录 `actor_user_id`、`scheduled_at`、提交结果和可选的产出分支；保留本次写入及其余按 `(created_at, id)` 降序的前 99 条；查询则按 `(scheduled_at, id)` 降序。因归档或账号停用跳过的触发点不写行 |

查定时任务创建记录时，按请求键去重的约束是 `uk_chat_space_schedule_creation_request`，按空间查询的索引是 `idx_chat_space_schedule_creation_space`。

普通分组和会话各自按非负 `position` 排序，连续编号由应用维护。分组名称和两类位置约束使用 `NULLS NOT DISTINCT`；位置约束延迟到提交时校验，允许在同一事务内交换位置。服务将根级放置映射到真实的 `ROOT` 分组；垃圾箱 `TRASH` 不在普通目录中展示。

`idx_chat_space_schedule_enabled` 只索引启用定时任务的 `id`，供已删除资产的依赖检查按 ID 翻页。

定时任务的目标引用即使在 `enabled = false` 时也有效。`(space_id, group_id)` 和 `(space_id, session_id)` 分别引用本空间的分组和会话放置，`(session_id, thread_id)` 引用该会话的分支。三者均为 `ON DELETE RESTRICT`。这与运行记录的产出分支不同：删除产出只清空链接，不删除记录。

## 逐表字段结构

以下列出 ChatSpace 16 张表的全部列定义（与 `V1__schema.sql` 保持同步并受 `check.mjs` 自动校验）。

### `chat_space`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `id` | `bigint` | PK，`NOT NULL`，正数 | ChatSpace ID，也是空间树的标识 |
| `title` | `varchar(256)` | `NOT NULL` | 空间名称 |
| `default_for_user_id` | `bigint` | 可空，唯一，FK `studio_user`，正数 | 该用户唯一的默认空间；默认空间不可归档 |
| `archived_at` | `timestamptz(3)` | 可空 | 归档时间；为空表示活跃 |
| `unarchived_at` | `timestamptz(3)` | 可空 | 最近一次取消归档时间；从未取消归档时为空 |
| `version` | `bigint` | `NOT NULL`，默认 `0` | 空间配置版本，不因目录结构变化递增 |
| `created_at` | `timestamptz(3)` | `NOT NULL DEFAULT current_timestamp` | 创建时间 |
| `updated_at` | `timestamptz(3)` | `NOT NULL DEFAULT current_timestamp` | 更新时间 |

### `chat_space_member`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `authorization_epoch` | `bigint` | `NOT NULL`，默认由 `studio_authorization_epoch` 分配新序号 | 本次加入时的授权序号，角色更新不改变序号 |
| `space_id` | `bigint` | 复合 PK，FK `chat_space`，正数 | 所属空间 ID |
| `user_id` | `bigint` | 复合 PK，FK `studio_user`，正数 | 成员账号 ID |
| `role` | `varchar(16)` | `NOT NULL` | 空间角色：`OWNER` 或 `MEMBER` |
| `created_at` | `timestamptz(3)` | `NOT NULL DEFAULT current_timestamp` | 创建时间 |
| `updated_at` | `timestamptz(3)` | `NOT NULL DEFAULT current_timestamp` | 更新时间 |

### `chat_space_environment`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `authorization_epoch` | `bigint` | `NOT NULL`，默认由 `studio_authorization_epoch` 分配新序号 | 本次环境共享建立时的授权序号 |
| `space_id` | `bigint` | 复合 PK，正数 | 共享目标空间 ID |
| `environment_id` | `bigint` | 复合 PK，正数 | 被共享的 Environment ID |
| `shared_by_user_id` | `bigint` | `NOT NULL`，正数 | 分享人账号 ID（复合外键同时校验成员身份与环境所有权） |
| `created_at` | `timestamptz(3)` | `NOT NULL DEFAULT current_timestamp` | 创建时间 |

### `chat_space_agent`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `authorization_epoch` | `bigint` | `NOT NULL`，默认由 `studio_authorization_epoch` 分配新序号 | 本次 Agent 共享建立时的授权序号 |
| `space_id` | `bigint` | 复合 PK，正数 | 共享目标空间 ID |
| `agent_id` | `bigint` | 复合 PK，正数 | 被共享的 Agent ID |
| `shared_by_user_id` | `bigint` | `NOT NULL`，正数 | 分享人账号 ID（复合外键同时校验成员身份与 Agent 所有权） |
| `created_at` | `timestamptz(3)` | `NOT NULL DEFAULT current_timestamp` | 创建时间 |

### `chat_space_group`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `id` | `bigint` | PK，`NOT NULL`，正数 | 分组 ID |
| `space_id` | `bigint` | `NOT NULL`，FK `chat_space`，正数 | 所属 ChatSpace |
| `parent_group_id` | `bigint` | 可空，复合 FK 同空间分组，正数 | 同一空间的父分组；仅 ROOT 和 TRASH 无父级 |
| `kind` | `varchar(16)` | `NOT NULL`，默认 `'NORMAL'`，限 `ROOT`、`TRASH`、`NORMAL` | ROOT 普通目录根；TRASH 垃圾箱；NORMAL 普通分组 |
| `name` | `varchar(256)` | `NOT NULL` | 分组名称 |
| `name_key` | `text` | 生成列（NFKC、去首尾空格、转小写） | 同级名称键：lower(btrim(normalize(name, NFKC))) |
| `position` | `integer` | `NORMAL` 必填且非负，`ROOT` / `TRASH` 必空 | 同级分组中从零开始的顺序 |
| `created_at` | `timestamptz(3)` | `NOT NULL DEFAULT current_timestamp` | 创建时间 |
| `updated_at` | `timestamptz(3)` | `NOT NULL DEFAULT current_timestamp` | 更新时间 |

### `chat_space_creation`

`kind` 限 `SESSION`、`FORK`、`BRANCH`、`SCHEDULE`。前两种以目标空间为 `scope_id`，后两种分别以来源分支、定时任务为作用域。[预约判定](../../../server/apps/chat-space/src/main/java/fun/fengwk/kkstudio/chatspace/ChatSpaceCreations.java)在取得当前资格、锁定同键记录后先比摘要，不符返回 `409 IDEMPOTENCY_KEY_REUSED`。摘要一致才按状态处理：

| 状态 | 同键请求的结果 |
| --- | --- |
| `PREPARING` | 仅在数据库租期届满、已记准备意图、环境及适用的原会话匹配时换发两分钟核实票据，不重做宿主写入；否则 `409 CREATION_IN_PROGRESS` |
| `ACCEPTED` | 在放置行上取共享锁，目标仍在本空间且不在垃圾箱才重放，否则 404 |
| `ABORTED` | `409 CREATION_ABORTED`，不重新准备 |
| `DELETED` | 404，不重建目标 |

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `space_id` | `bigint` | 复合 PK，FK `chat_space`，`ON DELETE RESTRICT`，正数 | 目标空间 |
| `actor_user_id` | `bigint` | 复合 PK，FK `studio_user`，`ON DELETE RESTRICT`，正数 | 创建请求账号 |
| `kind` | `varchar(16)` | 复合 PK | 会话、Fork、分支或定时任务 |
| `scope_id` | `bigint` | 复合 PK，正数 | 无外键：按创建种类指向目标空间、来源 Thread 或定时任务，来源删除后仍保留请求作用域 |
| `request_key` | `uuid` | 复合 PK | 作用域内请求键 |
| `request_hash` | `char(64)` | `NOT NULL`，`CHECK (request_hash ~ '^[0-9a-f]{64}$')` | 规范请求 SHA-256 摘要 |
| `session_id` | `bigint` | `NOT NULL`，正数 | 无外键：接纳前预留或复用的 Session ID，永久删除后保留墓碑 |
| `thread_id` | `bigint` | `NOT NULL`，唯一，正数 | 无外键：接纳前首次预留的目标 Thread ID，永久删除后保留墓碑 |
| `owner_token` | `uuid` | 可空 | 准备持有者的随机票据 |
| `lease_until` | `timestamptz(3)` | 可空 | 准备租期上界；过期不能自动重做 |
| `checkout_environment_id` | `bigint` | 可空，正数 | 无外键：准备时托管目标环境，环境撤除后仍保留未知证据 |
| `checkout_daemon_instance_id` | `uuid` | 可空 | 无外键：准备时受信 Daemon 代次，只用于同代核实，不绑定连接行生命周期 |
| `checkout_source_head` | `bigint` | 可空，正数 | 准备时来源头；无外键：保留历史证据，不绑定来源条目生命周期 |
| `checkout_from_commit` | `varchar(64)` | 可空，40 或 64 位小写十六进制 | 发出托管 checkout 时选定的提交；非从版本分叉时为空 |
| `checkout_current_files` | `boolean` | 可空 | 是否按当前文件快照准备，接纳时仍需复核来源空闲 |
| `state` | `varchar(16)` | `NOT NULL`；`PREPARING`、`ACCEPTED`、`ABORTED` 或 `DELETED` | 准备中、已接纳、已终止、已永久删除 |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认 `current_timestamp` | 预约时间 |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认 `current_timestamp` | 状态更新时间 |

仅 `PREPARING` 持有成对的票据和租期。五个 `checkout_*` 字段全空表示没有记录托管目录准备意图；记录时必须处于 `PREPARING`，同时填写环境、宿主代次和当前文件标志。`SESSION` 不带来源头和选定提交；`FORK` 和 `BRANCH` 必须有来源头。使用当前文件快照时必须有来源头和选定提交。进入终态时清空全部准备字段。

### `chat_space_session`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `session_id` | `bigint` | PK，FK `harness_session`，正数 | 所属 Session ID |
| `space_id` | `bigint` | `NOT NULL`，FK `chat_space`，正数 | 所属 ChatSpace |
| `group_id` | `bigint` | `NOT NULL`，复合 FK 同空间分组，正数 | 同一空间内的实际分组，根级指向 ROOT |
| `position` | `integer` | `NOT NULL` | 分组内 Session 序列中从零开始的顺序 |
| `environment_id` | `bigint` | `NOT NULL`，FK `environment`，正数 | Session 创建时绑定的环境；删除被引用的环境受限 |
| `cwd` | `text` | 可空 | EXISTING 绑定的共享工作目录；MANAGED 恒为 NULL，实际目录按公开 Thread 记录 |
| `workspace_mode` | `varchar(16)` | `NOT NULL` | 目录模式：MANAGED 托管分支目录，EXISTING 共享已有目录 |
| `created_by_user_id` | `bigint` | `NOT NULL`，FK `studio_user`，正数 | 创建该放置的账号 |
| `created_at` | `timestamptz(3)` | `NOT NULL DEFAULT current_timestamp` | 创建时间 |
| `updated_at` | `timestamptz(3)` | `NOT NULL DEFAULT current_timestamp` | 更新时间 |

### `chat_space_trash_confirmation`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `space_id` | `bigint` | 复合 PK，复合 FK `chat_space_session`，`ON DELETE CASCADE`，复合 FK `chat_space_member`，`ON DELETE CASCADE`，正数 | 所属 ChatSpace |
| `session_id` | `bigint` | 复合 PK，复合 FK `chat_space_session`，`ON DELETE CASCADE`，正数 | 待删除的主会话 |
| `actor_id` | `bigint` | 复合 PK，复合 FK `chat_space_member`，`ON DELETE CASCADE`，正数 | 请求确认的空间 Owner |
| `token` | `uuid` | `NOT NULL` | 本次确认的随机令牌 |
| `scope_hash` | `char(64)` | `NOT NULL` | 待删除会话和执行分支的范围摘要 |
| `placed_session_ids` | `bigint[]` | `NOT NULL`，非空数组，元素必须是正数且不得为 `NULL` | 删除范围内独立放置的会话 ID，用于恢复时撤销确认 |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认 `current_timestamp` | 创建时间 |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认 `current_timestamp` | 更新时间 |

### `chat_space_rebuild_confirmation`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `space_id` | `bigint` | 复合 PK，复合 FK `chat_space_member`，`ON DELETE CASCADE`，正数 | 所属空间 |
| `actor_id` | `bigint` | 复合 PK，复合 FK `chat_space_member`，`ON DELETE CASCADE`，正数 | 发起重建预览的 Owner |
| `session_id` | `bigint` | 复合 PK，复合 FK `harness_thread`，`ON DELETE CASCADE`，正数 | 受重建影响的会话 |
| `thread_id` | `bigint` | `NOT NULL`，复合 FK `harness_thread`，`ON DELETE CASCADE`，正数 | 发起重建的目标分支 |
| `token` | `uuid` | `NOT NULL`，唯一 | 随机单次确认令牌 |
| `scope_hash` | `varchar(64)` | `NOT NULL`，`CHECK (scope_hash ~ '^[0-9a-f]{64}$')` | 宿主、工作区状态与公开分支范围摘要 |
| `expires_at` | `timestamptz` | `NOT NULL` | 数据库时钟计算的确认截止时间 |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认 `current_timestamp` | 创建时间 |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认 `current_timestamp` | 最近一次预览更新时间 |

### `chat_space_thread_workspace`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `session_id` | `bigint` | `NOT NULL`，复合 FK `chat_space_session`、`harness_thread`，正数 | 所属 Session ID；与 Thread 复合外键强制同 Session |
| `thread_id` | `bigint` | PK，复合 FK `harness_thread`，正数 | 公开根 Thread ID；每个 Thread 一棵托管工作树 |
| `cwd` | `text` | `NOT NULL`，非空白 | Daemon 返回并冻结的实际绝对工作目录 |
| `initial_commit` | `text` | `NOT NULL`，40 或 64 位小写十六进制 | 该公开 Thread 工作树准备完成时的初始 Git 提交 ID |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 创建时间 |
| `workspace_mode` | `varchar(16)` | 生成列，复合 FK `chat_space_session`，有工作区时禁止把会话改为 `EXISTING` | 固定为 MANAGED，复合外键只允许引用托管会话 |

### `chat_space_delegation`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `source_control_id` | `bigint` | 复合 PK，正数 | 无外键：来源控制删除后仍须保留委派记录，防止目标继续派发 |
| `command_key` | `uuid` | 复合 PK | 委派指令幂等键（--key），在同一来源控制内唯一 |
| `request_hash` | `char(64)` | `NOT NULL` | 委派请求参数哈希；精确重放要求与首次请求完全一致 |
| `source_thread_id` | `bigint` | 可空，FK `harness_thread`，正数 | 来源公开根 Thread ID；来源深删时置空并保留委派链记录，避免仍在运行的目标控制绕过递归限制 |
| `actor_user_id` | `bigint` | `NOT NULL`，FK `studio_user`，正数 | 发起委派并获授权的账号 ID |
| `space_id` | `bigint` | `NOT NULL`，FK `chat_space`，正数 | 委派约束空间 ID（来源与目标必须同属该空间） |
| `target_thread_id` | `bigint` | `NOT NULL`，复合 FK `harness_thread_command`，正数 | 目标公开根 Thread ID |
| `target_sequence` | `bigint` | `NOT NULL`，复合 FK `harness_thread_command`，正数 | 已派发目标命令序号；与目标 Thread 共同唯一归属一条委派记录 |
| `target_control_id` | `bigint` | `NOT NULL`，FK `harness_control_authorization`，正数 | 目标命令所属控制标识 |
| `starts_control` | `boolean` | `NOT NULL` | 本次指令是否新建目标执行控制；仅新建控制的派发授权停止该控制，append 不授权 |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 创建时间 |

### `chat_space_merge`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `id` | `bigint` | PK，正数 | 合并操作 ID，同时作为 chat_space_thread_operation.operation_id |
| `space_id` | `bigint` | `NOT NULL`，FK `chat_space`，正数 | 所属 ChatSpace ID |
| `session_id` | `bigint` | `NOT NULL`，复合 FK `harness_thread`，正数 | 合并所属托管 Session ID；复合外键同时绑定来源与目标 Thread 所属 Session |
| `actor_user_id` | `bigint` | `NOT NULL`，FK `studio_user`，正数 | 发起合并的账号 ID |
| `idempotency_key` | `uuid` | `NOT NULL` | 创建请求 Idempotency-Key UUID，同一空间内唯一 |
| `request_hash` | `char(64)` | `NOT NULL` | 规范化合并请求参数的 64 位小写十六进制 SHA-256 摘要 |
| `source_thread_id` | `bigint` | `NOT NULL`，复合 FK `harness_thread`，正数 | 来源公开根 Thread ID；与 session_id 组成外键，Thread 深删时级联清理本记录 |
| `target_thread_id` | `bigint` | `NOT NULL`，复合 FK `harness_thread`，正数 | 目标公开根 Thread ID；与 session_id 组成外键，Thread 深删时级联清理本记录 |
| `source_head_entry_id` | `bigint` | `NOT NULL`，正数 | 无外键：用户确认的来源 head Entry ID，可为 TURN_END、STOP、SETTINGS、通知或 ROOT；固定材料历史切点 |
| `target_head_entry_id` | `bigint` | `NOT NULL`，正数 | 无外键：用户确认的目标 head Entry ID，可为非 TURN_END；首次派发必须匹配 |
| `source_commit` | `varchar(64)` | 可空 | 准入后在事务外通过 HostWorkspace.snapshot 固定的来源真实文件提交 |
| `target_before` | `varchar(64)` | 可空 | 准入后在事务外通过 HostWorkspace.snapshot 固定的目标合并前真实文件提交 |
| `target_after` | `varchar(64)` | 可空 | 合并结束时目标自身路径末次可用检查点提交；无可靠提交时为空 |
| `agent_id` | `bigint` | `NOT NULL`，正数 | 无外键：准入锁内确认的目标分支选定 Agent ID；Agent 删除不抹除执行参数快照 |
| `instructions` | `text` | `NOT NULL` | 用户合并要求原文，非空白且最多 8192 UTF-16 字符 |
| `status` | `varchar(16)` | `NOT NULL` | 执行状态：PREPARING、EXECUTING、COMPLETED、STOPPED 或 FAILED |
| `control_id` | `bigint` | 可空，正数 | 无外键：已接纳合并的控制引用 ID（跨续作回合保持不变），未派发时为空 |
| `prepare_attempt` | `integer` | `NOT NULL`，默认 0 | PREPARING 阶段临时失败的已有次数；用于有界重试并在超限后落 FAILED |
| `reason` | `varchar(128)` | 可空 | 稳定大写结局原因码；STOPPED/FAILED 必填，不保存内部异常原文 |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 创建时间（毫秒精度） |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 最后更新时间（毫秒精度），原地更新时同步维护 |

### `chat_space_thread_operation`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `thread_id` | `bigint` | PK，FK `harness_thread`，正数 | 被占用的公开根 Thread ID；主键保证同一 Thread 同时只属于一个未释放操作 |
| `operation_id` | `bigint` | `NOT NULL`，正数 | 无外键：一次操作实例的 ID，无独立操作父表；同次多目标占用共享该值并按其删除释放，无操作行即未占用 |
| `space_id` | `bigint` | `NOT NULL`，FK `chat_space`，正数 | 操作所属 ChatSpace；空间删除时释放残留占用 |
| `kind` | `varchar(32)` | `NOT NULL` | 占用操作类型：WORKSPACE_REBUILD 基线重建、WORKSPACE_MERGE 工作区合并 |
| `actor_user_id` | `bigint` | `NOT NULL`，FK `studio_user`，正数 | 发起并授权本次占用的账号 ID |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 占用创建时间（毫秒精度） |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 占用最近一次创建或接管时间（毫秒精度） |

### `chat_space_schedule`

[触发时间计算](../../../server/apps/chat-space/src/main/java/fun/fengwk/kkstudio/chatspace/ScheduleTiming.java)用 Java 的 `ZoneId.of` 解析 `time_zone`。填写地区时区（如 `Asia/Shanghai`）时，按该地区的时区规则解释触发时刻。

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `id` | `bigint` | PK，`NOT NULL`，正数 | 定时任务唯一标识 |
| `space_id` | `bigint` | `NOT NULL`，FK `chat_space`，正数 | 所属 ChatSpace |
| `title` | `varchar(256)` | `NOT NULL` | 定时任务标题 |
| `message` | `text` | `NOT NULL` | 触发时提交的指令正文 |
| `enabled` | `boolean` | `NOT NULL` | 是否启用（空间归档或账号停用时不改此位） |
| `trigger` | `jsonb` | `NOT NULL`，必须是 JSON 对象 | 一次性或重复触发规则 |
| `time_zone` | `text` | `NOT NULL`，非空白 | IANA 时区 ID |
| `owner_user_id` | `bigint` | `NOT NULL`，FK `studio_user`，正数 | 创建者账号；不依赖成员关系，以便移除成员后暂停任务仍可保留 |
| `version` | `bigint` | `NOT NULL`，默认 `1` | 配置版本，从 1 开始 |
| `target_kind` | `varchar(16)` | `NOT NULL` | 目标类型：NEW_SESSION、BRANCH 或 CONTINUE |
| `group_id` | `bigint` | 可空，复合 FK 同空间分组，正数 | `NEW_SESSION` 目标分组（其余模式必空） |
| `agent_id` | `bigint` | `NOT NULL`，FK `agent`，正数 | 执行所用的 Agent ID（三种模式均必填） |
| `environment_id` | `bigint` | FK `environment`，`NEW_SESSION` 必填且为正数，否则必空 | `NEW_SESSION` 绑定环境（其余模式必空） |
| `workspace_mode` | `varchar(16)` | `NEW_SESSION` 必填，否则必空 | `NEW_SESSION` 工作区模式：MANAGED 或 EXISTING（其余模式必空） |
| `cwd` | `text` | 可空 | `NEW_SESSION` 且 `workspace_mode = EXISTING` 时的用户绝对目录（其余模式及 MANAGED 必空） |
| `session_id` | `bigint` | 复合 FK `chat_space_session`、`harness_thread`；`CONTINUE` / `BRANCH` 必填且为正数 | `CONTINUE` / `BRANCH` 目标会话 ID（`NEW_SESSION` 必空） |
| `thread_id` | `bigint` | 复合 FK `harness_thread`；`CONTINUE` / `BRANCH` 必填且为正数 | `CONTINUE` / `BRANCH` 目标线程 ID（`NEW_SESSION` 必空） |
| `created_at` | `timestamptz(3)` | `NOT NULL DEFAULT current_timestamp` | 创建时间 |
| `updated_at` | `timestamptz(3)` | `NOT NULL DEFAULT current_timestamp` | 更新时间 |

### `chat_space_schedule_creation`

`schedule_id` 保存首次创建分配的数字定时任务 ID；客户端的 UUID 写入 `request_key`，用于在账号和空间范围内判定重放。[创建服务](../../../server/apps/chat-space/src/main/java/fun/fengwk/kkstudio/chatspace/ChatSpaceSchedules.java)对首次接纳的草稿计算 `request_hash`，不是对原始 HTTP 字节计算。省略 `catchUpMinutes` 和显式填写默认值 10 得到相同摘要；后续编辑不更新该摘要。

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `schedule_id` | `bigint` | PK，`NOT NULL`，正数 | 无外键：定时任务删除后仍需保留创建事实，拒绝原请求重放；首次创建分配的数字定时任务 ID |
| `actor_user_id` | `bigint` | `NOT NULL`，FK `studio_user`，`ON DELETE RESTRICT`，正数 | 创建账号标识 |
| `space_id` | `bigint` | `NOT NULL`，FK `chat_space`，`ON DELETE RESTRICT`，正数 | 所属空间标识 |
| `request_key` | `uuid` | `NOT NULL` | 账号在空间内的创建幂等键 |
| `request_hash` | `char(64)` | `NOT NULL`，64 位小写十六进制检查 | 原始创建草稿序列化后的 SHA-256 十六进制摘要 |
| `deleted_at` | `timestamptz(3)` | 可空 | 定时任务删除时间，空表示未删除 |
| `created_at` | `timestamptz(3)` | `NOT NULL DEFAULT current_timestamp` | 创建时间 |
| `updated_at` | `timestamptz(3)` | `NOT NULL DEFAULT current_timestamp` | 更新时间 |

### `chat_space_schedule_run`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `id` | `bigint` | PK，`NOT NULL`，正数 | 单次运行记录唯一标识 |
| `schedule_id` | `bigint` | `NOT NULL`，FK `chat_space_schedule`，`ON DELETE CASCADE`，正数 | 删除定时任务时一并删除提交记录 |
| `actor_user_id` | `bigint` | `NOT NULL`，FK `studio_user`，正数 | 本次手动运行或定时触发的任务创建者账号 |
| `occurrence_key` | `text` | `NOT NULL`，与 `schedule_id` 联合唯一 | 自动触发按预定触发时刻去重；手动触发按发起账号和请求键去重 |
| `scheduled_at` | `timestamptz(3)` | `NOT NULL` | 计划触发时刻 |
| `started_at` | `timestamptz(3)` | 可空 | 实际开始处理时刻 |
| `outcome` | `varchar(16)` | `NOT NULL` | 提交结局：`SUBMITTED`、`SKIPPED` 或 `NOT_SUBMITTED` |
| `reason` | `text` | 可空 | 跳过或未提交的稳定原因码 |
| `output_thread_id` | `bigint` | 可空，FK `harness_thread`，`ON DELETE SET NULL`，正数 | 成功提交后可选的产出 Thread；删除产出时清空链接 |
| `created_at` | `timestamptz(3)` | `NOT NULL DEFAULT current_timestamp` | 创建时间 |

## 与下层表的联动边界

- **`durable_work`**：有下次触发点的定时任务只在 `('SCHEDULE', schedule_id)` 行的 `available_at` 保存该时刻。账号停用、恢复或空间归档不改闹钟，到期时再判断能否提交。暂停或删除定时任务则在同一事务中删除任务行。撤权批量关闭定时任务时按定时任务 ID 升序锁定受影响的启用行，置 `enabled=false` 并递增 `version`。
- **`temp_upload`**：临时上传回执绑定账号、空间、环境和工作目录。已有分支按会话与公开根分支绑定，新建会话或分支按创建幂等键摘要预绑定。接纳时校验目标，消费后单独记录所属会话和实际分支，不改写原始目标。目标分支或消费分支删除时级联清除回执；已归档的文件引用按会话保留，不依赖回执。过期扫描同时回收已消费与未消费的回执。
- **`environment` 与 `agent`**：会话放置行引用环境，定时任务引用 Agent、目标环境或已有会话和分支，外键使用 `ON DELETE RESTRICT`。删除环境或 Agent 遇到历史引用时，所属模块回滚到 `SAVEPOINT` 后软删，保留引用并释放名称。

## 参考文档

- [Schema](../schema.md)：PostgreSQL 17 唯一初始化基线、全库写权归属总账与全局建表约定

---

上级：[ChatSpace](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
