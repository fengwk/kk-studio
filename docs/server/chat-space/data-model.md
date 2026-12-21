# ChatSpace 数据模型

[ChatSpace](../../../server/apps/chat-space/pom.xml) 独占写入下列 8 张表。查谁能进入空间，看成员表；查能借用哪些资产，看共享表；查会话和画布放在哪里，看目录项。排期定义与提交记录分开保存。完整约束见 [`V1__schema.sql`](../../../server/schema/src/main/resources/db/migration/V1__schema.sql)。

## 8 张表结构关系

```mermaid
---
title: 空间数据
---
block-beta
  columns 1

  Root["chat_space（协作空间根表）"]

  block:acl["成员与资产共享（3 表）"]
    columns 3
    M["chat_space_member"]:::info
    SE["chat_space_environment"]
    SA["chat_space_agent"]
  end

  block:tree["目录树（2 表）"]
    columns 2
    G["chat_space_group"]:::info
    I["chat_space_item"]:::info
  end

  block:sched["定时排期（2 表）"]
    columns 2
    SC["chat_space_schedule"]
    SR["chat_space_schedule_run"]
  end

  Root --> acl
  Root --> tree
  Root --> sched
```

## 表清单与关键约束

| 表名 | 主键与唯一约束 | 外键与核心不变量 |
| --- | --- | --- |
| `chat_space` | `id`；`default_for_user_id` 唯一（可空） | 记录 `title`、`version`、`tree_version`、`archived_at`；默认空间禁止归档 |
| `chat_space_member` | `(chat_space_id, user_id)` | `role` 限 `OWNER` / `MEMBER`；删成员时经复合外键级联清理该成员共享出的环境与 Agent |
| `chat_space_environment` | `(chat_space_id, environment_id)` | 复合外键同时校验分享人是空间成员且为环境所有者；环境物理删时级联清理 |
| `chat_space_agent` | `(chat_space_id, agent_id)` | 同上，校验分享人既是空间成员又是 Agent 所有者 |
| `chat_space_group` | `id`；同父分组归一化名唯一；同级 `position` 延迟唯一 | 复合外键保证父子同空间；根目录 `parent_id` 为空；名称唯一天然防重，无多余幂等列 |
| `chat_space_item` | 生成列 `id = coalesce(harness_session_id, canvas_id)`；会话/画布各全局唯一；同级 `position` 延迟唯一 | 会话与画布严格二选一；会话行必填 `environment_id`（`ON DELETE RESTRICT`）与 `cwd`，画布行两者必空；可选保存创建幂等摘要与初始命令 ID |
| `chat_space_schedule` | `id` | `owner_user_id` 引用 `studio_user`。账号停用不改 `enabled`，创建者退出空间则关闭排期并保留历史；按 `target_type` 校验 `NEW_SESSION` / `CONTINUE` / `BRANCH` 必填列；带创建幂等摘要 |
| `chat_space_schedule_run` | `id`；`(schedule_id, occurrence_key)` 唯一 | 记录 `actor_user_id`、`scheduled_at`、`time_zone`、提交结果和可选的产出分支。因归档或账号停用跳过的触发点不写行 |

## 逐表字段结构

以下列出 ChatSpace 8 张表的全部列定义（与 `V1__schema.sql` 保持同步并受 `check.mjs` 自动校验）。

### `chat_space`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `id` | `uuid` | PK，`NOT NULL` | 协作空间唯一标识 |
| `title` | `varchar(256)` | `NOT NULL` | 空间标题 |
| `default_for_user_id` | `uuid` | 可空，唯一，FK `studio_user` | 非空表示该用户的唯一默认空间（不可归档） |
| `archived_at` | `timestamptz(3)` | 可空 | 归档时间；非空表示已归档（只读） |
| `unarchived_at` | `timestamptz(3)` | 可空 | 最近一次取消归档时间，排期据此跳过恢复前的触发点 |
| `version` | `bigint` | `NOT NULL`，默认 `0` | 空间元数据乐观锁版本号（CAS） |
| `tree_version` | `bigint` | `NOT NULL`，默认 `0` | 目录树结构单调版本号（用于前端增量追帧） |

### `chat_space_member`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `chat_space_id` | `uuid` | 复合 PK，FK `chat_space` | 所属空间 ID |
| `user_id` | `uuid` | 复合 PK，FK `studio_user` | 成员账号 ID |
| `role` | `varchar(16)` | `NOT NULL` | 空间角色：`OWNER` 或 `MEMBER` |

### `chat_space_environment`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `chat_space_id` | `uuid` | 复合 PK | 共享目标空间 ID |
| `environment_id` | `uuid` | 复合 PK | 被共享的 Environment ID |
| `shared_by_user_id` | `uuid` | `NOT NULL` | 分享人账号 ID（复合外键同时校验成员身份与环境所有权） |

### `chat_space_agent`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `chat_space_id` | `uuid` | 复合 PK | 共享目标空间 ID |
| `agent_id` | `uuid` | 复合 PK | 被共享的 Agent ID |
| `shared_by_user_id` | `uuid` | `NOT NULL` | 分享人账号 ID（复合外键同时校验成员身份与 Agent 所有权） |

### `chat_space_group`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `id` | `uuid` | PK，`NOT NULL` | 分组（文件夹）唯一标识 |
| `chat_space_id` | `uuid` | `NOT NULL`，FK `chat_space` | 所属空间 ID |
| `parent_id` | `uuid` | 可空，复合 FK 同空间分组 | 父分组 ID；为空表示位于空间根目录 |
| `name` | `varchar(256)` | `NOT NULL` | 分组展示名 |
| `name_key` | `text` | 生成列（NFKC 小写去空白） | 同父分组下唯一重名校验键 |
| `position` | `integer` | `NOT NULL` | 同级排序位置（延迟唯一约束支持单事务重排） |

### `chat_space_item`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `id` | `uuid` | PK，生成列 | `coalesce(harness_session_id, canvas_id)`，保证全库单次放置 |
| `chat_space_id` | `uuid` | `NOT NULL`，FK `chat_space` | 所属空间 ID |
| `group_id` | `uuid` | 可空，复合 FK 同空间分组 | 所在分组 ID；为空表示位于根目录 |
| `position` | `integer` | `NOT NULL` | 同级排序位置（延迟唯一约束支持单事务重排） |
| `harness_session_id` | `uuid` | 可空，唯一，FK `harness_session` | 关联会话 ID（与 `canvas_id` 严格二选一） |
| `canvas_id` | `uuid` | 可空，唯一，FK `canvas_document` | 关联画布 ID（与 `harness_session_id` 严格二选一） |
| `environment_id` | `uuid` | 可空，FK `environment` | 会话绑定环境 ID（会话必填、画布必空，`ON DELETE RESTRICT`） |
| `cwd` | `text` | 可空 | 会话绑定绝对工作目录（会话必填、画布必空） |
| `created_by_user_id` | `uuid` | `NOT NULL`，FK `studio_user` | 创建者账号 ID |
| `create_request_hash` | `char(64)` | 可空 | 新建/Fork 请求 SHA-256 指纹（用于精确幂等重放） |
| `created_tree_version` | `bigint` | 可空 | 创建成功时的目录版本号（幂等重放回填） |
| `initial_command_id` | `uuid` | 可空 | 新建会话带首轮输入时的初始命令 ID |

### `chat_space_schedule`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `id` | `uuid` | PK，`NOT NULL` | 定时排期唯一标识 |
| `chat_space_id` | `uuid` | `NOT NULL`，FK `chat_space` | 所属空间 ID |
| `title` | `varchar(256)` | `NOT NULL` | 排期标题 |
| `message` | `text` | `NOT NULL` | 触发时提交的指令正文 |
| `enabled` | `boolean` | `NOT NULL` | 是否启用（空间归档或账号停用时不改此位） |
| `trigger` | `jsonb` | `NOT NULL` | 触发规则（`ONCE` / `REPEAT` 规范 JSON） |
| `time_zone` | `text` | `NOT NULL` | IANA 时区 ID |
| `owner_user_id` | `uuid` | `NOT NULL`，FK `studio_user` | 排期创建者账号 ID |
| `version` | `bigint` | `NOT NULL`，默认 `1` | 乐观锁版本号（CAS） |
| `create_request_hash` | `char(64)` | `NOT NULL` | 创建请求幂等指纹 |
| `target_type` | `varchar(16)` | `NOT NULL` | 目标模式：`NEW_SESSION`、`CONTINUE` 或 `BRANCH` |
| `group_id` | `uuid` | 可空，复合 FK 同空间分组 | `NEW_SESSION` 目标分组（其余模式必空） |
| `agent_id` | `uuid` | `NOT NULL`，FK `agent` | 执行所用的 Agent ID（三种模式均必填） |
| `environment_id` | `uuid` | 可空，FK `environment` | `NEW_SESSION` 绑定环境（其余模式必空） |
| `cwd` | `text` | 可空 | `NEW_SESSION` 工作目录（其余模式必空） |
| `harness_session_id` | `uuid` | 可空 | `CONTINUE` / `BRANCH` 目标会话 ID（`NEW_SESSION` 必空） |
| `thread_id` | `uuid` | 可空 | `CONTINUE` / `BRANCH` 目标线程 ID（`NEW_SESSION` 必空） |

### `chat_space_schedule_run`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `id` | `uuid` | PK，`NOT NULL` | 单次运行记录唯一标识 |
| `schedule_id` | `uuid` | `NOT NULL`，FK `chat_space_schedule`，`ON DELETE CASCADE` | 删除排期时一并删除提交记录 |
| `actor_user_id` | `uuid` | `NOT NULL`，FK `studio_user` | 实际执行身份账号 ID |
| `occurrence_key` | `text` | `NOT NULL`，与 `schedule_id` 联合唯一 | 触发点或手动运行唯一去重键 |
| `scheduled_at` | `timestamptz(3)` | `NOT NULL` | 计划触发时刻 |
| `started_at` | `timestamptz(3)` | 可空 | 实际开始处理时刻 |
| `time_zone` | `text` | `NOT NULL` | 本次触发使用的时区快照 |
| `result` | `varchar(16)` | `NOT NULL` | 提交结局：`SUBMITTED`、`SKIPPED` 或 `NOT_SUBMITTED` |
| `reason` | `text` | 可空 | 跳过或未提交的稳定原因码 |
| `output_thread_id` | `uuid` | 可空，FK `harness_thread`，`ON DELETE SET NULL` | 本次提交产生或命中的分支 ID，分支删除后清空 |

## 与下层表的联动边界

- **`durable_work`**：有下次触发点的排期只在 `('SCHEDULE', schedule_id)` 行的 `available_at` 保存该时刻。账号停用、恢复或空间归档不改闹钟，到期时再判断能否提交。暂停或删除排期则在同一事务中删除任务行。
- **`temp_upload`**：临时上传回执绑定空间、环境和工作目录。消费前必须在已有会话 ID 与新建会话请求摘要中二选一；消费后必须有会话 ID。空间和环境绑定由编排层校验；会话外键级联删除回执，过期扫描同时回收已消费与未消费的回执。
- **`environment` 与 `agent`**：会话目录项引用环境，排期引用 Agent、目标环境或已有会话和分支，外键使用 `ON DELETE RESTRICT`。删除环境或 Agent 遇到历史引用时，所属模块回滚到 `SAVEPOINT` 后软删，保留引用并释放名称。

## 参考文档

- [Schema](../schema.md)：PostgreSQL 17 唯一初始化基线、全库写权归属总账与全局建表约定

---

上级：[ChatSpace](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
