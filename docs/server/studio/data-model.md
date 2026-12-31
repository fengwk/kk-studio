# Studio 数据模型

[Studio](../../../server/studio/pom.xml) 写入空间与目录、任务、工作台结构以及宿主操作记录。会话、分支和消息由 Harness 保存；资产配置和用户间的授权由 Platform 保存。完整约束见 [PostgreSQL 基线](../../../server/schema/src/main/resources/db/migration/V1__schema.sql)。

## 一致性约束

- 每个空间恰好一个所有者。创建空间和添加首位成员在同一事务中，提交时由复合外键核对；转让只更换所有者，不移除原成员。删除空间前先验证为空并清理终态创建回执。
- 文件夹和会话各自排序，根级父引用为 NULL。修改位置时先锁空间行，按同一空间的父链排除环。仅文件夹名按 NFKC、首尾去空格和小写归一后要求同级唯一。排序键在事务提交时检查唯一性，根级 NULL 也参与比较。
- 分支删除核对完整名称和是否最后分支。创建回执只标记本次删除的分支；最后分支才移除会话放置并压紧同级序号。仅托管目录登记清理，宿主确认前保留原坐标和待办。
- 任务创建请求按用户和请求键去重；回执比任务保留更久。空间根目录、文件夹、公开分支三个目标互斥；目标删除时在同一事务停用任务、清引用、移除闹钟。失去成员资格会停用任务但不清引用，重新加入不自动启用。输出分支删除不删除运行历史。
- 标签按用户和位置唯一。整棵布局和绑定一起做版本比较，移动时受影响标签一并递增版本。布局中的引用不是访问凭证，恢复内容时按当前资格重新解析。

## 逐表字段

### `space`

协作目录，所有者必须是现有成员。

| 字段 | 类型 | 约束 | 说明 |
| --- | --- | --- | --- |
| `id` | `bigint` | 主键，复合 FK `space_member` | 空间 ID |
| `title` | `varchar(256)` | 非空 | 空间名称 |
| `owner_user_id` | `bigint` | 非空，复合 FK `space_member` | 唯一所有者的账号 ID |
| `version` | `bigint` | 非空，默认 `0` | 乐观锁版本 |
| `created_at` | `timestamptz(3)` | 非空，默认 `current_timestamp` | 创建时间 |
| `updated_at` | `timestamptz(3)` | 非空，默认 `current_timestamp` | 最近更新时间 |

### `space_member`

空间与成员的当前关系。

| 字段 | 类型 | 约束 | 说明 |
| --- | --- | --- | --- |
| `space_id` | `bigint` | 非空，FK `space` | 所属空间 ID |
| `user_id` | `bigint` | 非空，FK `user_account` | 成员账号 ID |
| `created_at` | `timestamptz(3)` | 非空，默认 `current_timestamp` | 加入时间 |

### `space_command_dispatch`

同空间公开根执行控制之间的显式委派控制关联（按来源控制标识关联目标命令与目标控制标识）。

| 字段 | 类型 | 约束 | 说明 |
| --- | --- | --- | --- |
| `source_control_id` | `bigint` | 非空 | 无外键：来源控制删除后仍须保留委派记录，防止目标继续派发 |
| `command_key` | `uuid` | 非空 | 委派指令幂等键（--key），在同一来源控制内唯一 |
| `request_hash` | `char(64)` | 非空 | 委派请求参数哈希；精确重放要求与首次请求完全一致 |
| `source_thread_id` | `bigint` | 可空，FK `harness_thread` | 来源公开根 Thread ID；来源深删时置空并保留委派链记录，避免仍在运行的目标控制绕过递归限制 |
| `actor_user_id` | `bigint` | 非空，FK `user_account` | 发起委派并获授权的账号 ID |
| `space_id` | `bigint` | 非空，FK `space` | 委派约束空间 ID（来源与目标必须同属该空间） |
| `target_thread_id` | `bigint` | 非空，复合 FK `harness_thread_command` | 目标公开根 Thread ID |
| `target_sequence` | `bigint` | 非空，复合 FK `harness_thread_command` | 已派发目标命令序号；与目标 Thread 共同唯一归属一条委派记录 |
| `target_control_id` | `bigint` | 非空，FK `harness_control_authorization` | 目标命令所属控制标识 |
| `starts_control` | `boolean` | 非空 | 本次指令是否新建目标执行控制；仅新建控制的派发授权停止该控制，append 不授权 |
| `created_at` | `timestamptz(3)` | 非空，默认 `current_timestamp` | 创建时间 |

### `space_folder`

空间内的文件夹，父子必须同空间，移动时持有空间锁防环。

| 字段 | 类型 | 约束 | 说明 |
| --- | --- | --- | --- |
| `id` | `bigint` | 主键 | 文件夹 ID |
| `space_id` | `bigint` | 非空，FK `space`，复合 FK `space_folder` | 所属空间 ID |
| `parent_id` | `bigint` | 可空，复合 FK `space_folder` | 同一空间内的父文件夹，根级为空 |
| `name` | `varchar(256)` | 非空 | 同级唯一的文件夹名 |
| `position` | `integer` | 非空 | 同级文件夹中从零开始的顺序 |
| `created_at` | `timestamptz(3)` | 非空，默认 `current_timestamp` | 创建时间 |
| `updated_at` | `timestamptz(3)` | 非空，默认 `current_timestamp` | 最近更新时间 |

### `space_creation`

跨事务创建预约与结果墓碑；保留首次目标，重放不重新准备宿主。

| 字段 | 类型 | 约束 | 说明 |
| --- | --- | --- | --- |
| `space_id` | `bigint` | 非空，FK `space` | 目标空间 |
| `actor_user_id` | `bigint` | 非空，FK `user_account` | 创建请求账号 |
| `kind` | `varchar(16)` | 非空 | 会话、Fork、分支或定时任务 |
| `scope_id` | `bigint` | 非空 | 无外键：按创建种类指向目标空间、来源 Thread 或定时任务，来源删除后仍保留请求作用域 |
| `request_key` | `uuid` | 非空 | 作用域内请求键 |
| `request_hash` | `char(64)` | 非空 | 规范请求 SHA-256 摘要 |
| `session_id` | `bigint` | 非空 | 无外键：接纳前预留或复用的 Session ID，永久删除后保留墓碑 |
| `thread_id` | `bigint` | 非空 | 无外键：接纳前首次预留的目标 Thread ID，永久删除后保留墓碑 |
| `owner_token` | `uuid` | 可空 | 准备持有者的随机票据 |
| `lease_until` | `timestamptz(3)` | 可空 | 准备租期上界；过期不能自动重做 |
| `checkout_environment_id` | `bigint` | 可空 | 无外键：准备时托管目标环境，环境撤除后仍保留未知证据 |
| `checkout_daemon_instance_id` | `uuid` | 可空 | 无外键：准备时受信 Daemon 代次，只用于同代核实，不绑定连接行生命周期 |
| `checkout_source_head` | `bigint` | 可空 | 准备时来源头；无外键：保留历史证据，不绑定来源条目生命周期 |
| `checkout_from_commit` | `varchar(64)` | 可空 | 发出托管 checkout 时选定的提交；非从版本分叉时为空 |
| `checkout_current_files` | `boolean` | 可空 | 是否按当前文件快照准备，接纳时仍需复核来源空闲 |
| `state` | `varchar(16)` | 非空 | 准备中、已接纳、已终止、已永久删除 |
| `created_at` | `timestamptz(3)` | 非空，默认 `current_timestamp` | 预约时间 |
| `updated_at` | `timestamptz(3)` | 非空，默认 `current_timestamp` | 状态更新时间 |

### `space_session`

Session 在空间中的唯一放置；标题保留在 Session。

| 字段 | 类型 | 约束 | 说明 |
| --- | --- | --- | --- |
| `session_id` | `bigint` | 非空，FK `harness_session` | 所属 Session ID |
| `space_id` | `bigint` | 非空，FK `space`，复合 FK `space_folder` | 所属 Space |
| `folder_id` | `bigint` | 可空，复合 FK `space_folder` | 同一空间内的文件夹，根级为空 |
| `position` | `integer` | 非空 | 同级 Session 序列中从零开始的顺序 |
| `environment_id` | `bigint` | 非空，FK `environment` | Session 创建时绑定的环境；删除被引用的环境受限 |
| `cwd` | `text` | 可空 | EXISTING 绑定的共享工作目录；MANAGED 恒为 NULL，实际目录按公开 Thread 记录 |
| `workspace_mode` | `varchar(16)` | 非空 | 目录模式：MANAGED 托管分支目录，EXISTING 共享已有目录 |
| `created_by_user_id` | `bigint` | 非空，FK `user_account` | 创建该放置的账号 |
| `created_at` | `timestamptz(3)` | 非空，默认 `current_timestamp` | 创建时间 |
| `updated_at` | `timestamptz(3)` | 非空，默认 `current_timestamp` | 更新时间 |

### `space_rebuild_confirmation`

Owner 对托管会话工作区重建的单次确认，每个会话仅保留该操作者最近一次预览。

| 字段 | 类型 | 约束 | 说明 |
| --- | --- | --- | --- |
| `space_id` | `bigint` | 非空，复合 FK `space_member` | 所属空间 |
| `actor_id` | `bigint` | 非空，复合 FK `space_member` | 发起重建预览的 Owner |
| `session_id` | `bigint` | 非空，复合 FK `harness_thread` | 受重建影响的会话 |
| `thread_id` | `bigint` | 非空，复合 FK `harness_thread` | 发起重建的目标分支 |
| `token` | `uuid` | 非空 | 随机单次确认令牌 |
| `scope_hash` | `varchar(64)` | 非空 | 宿主、工作区状态与公开分支范围摘要 |
| `expires_at` | `timestamptz` | 非空 | 数据库时钟计算的确认截止时间 |
| `created_at` | `timestamptz(3)` | 非空，默认 `current_timestamp` | 创建时间 |
| `updated_at` | `timestamptz(3)` | 非空，默认 `current_timestamp` | 最近一次预览更新时间 |

### `space_thread_workspace`

MANAGED Session 各公开根 Thread 的实际托管工作目录与初始文件版本。

| 字段 | 类型 | 约束 | 说明 |
| --- | --- | --- | --- |
| `session_id` | `bigint` | 非空，复合 FK `space_session`，复合 FK `harness_thread` | 所属 Session ID；与 Thread 复合外键强制同 Session |
| `thread_id` | `bigint` | 非空，复合 FK `harness_thread` | 公开根 Thread ID；每个 Thread 一棵托管工作树 |
| `cwd` | `text` | 非空 | Daemon 返回并冻结的实际绝对工作目录 |
| `initial_commit` | `text` | 非空 | 该公开 Thread 工作树准备完成时的初始 Git 提交 ID |
| `created_at` | `timestamptz(3)` | 非空，默认 `current_timestamp` | 创建时间 |
| `workspace_mode` | `varchar(16)` | 生成列，复合 FK `space_session` | 固定为 MANAGED，复合外键只允许引用托管会话 |

### `space_workspace_cleanup`

已确认删除的 MANAGED 分支清理依据；仅在宿主确认完成后随 Work 同事务移除。

| 字段 | 类型 | 约束 | 说明 |
| --- | --- | --- | --- |
| `thread_id` | `bigint` | 主键 | 无外键：删除的公开分支 ID，WS_CLEANUP 的目标 |
| `session_id` | `bigint` | 非空 | 无外键：原会话 ID，最后任务等待同会话其他任务完成 |
| `environment_id` | `bigint` | 非空 | 无外键：原环境 ID，必须匹配 Work 路由 |
| `cwd` | `text` | 非空 | 原受管目录，仅用于核对仍共用的路径，不作为宿主删除参数 |
| `last_session` | `boolean` | 非空 | 删除最后公开分支，允许清理会话 |
| `created_at` | `timestamptz(3)` | 非空，默认 `current_timestamp` | 登记时间 |

### `schedule_creation`

个人定时任务创建回执，删除任务后仍保留以防重复创建。

| 字段 | 类型 | 约束 | 说明 |
| --- | --- | --- | --- |
| `schedule_id` | `bigint` | 主键 | 无外键：预分配的任务 ID，删除任务后仍保留 |
| `owner_user_id` | `bigint` | 非空，FK `user_account` | 创建者账号 ID |
| `request_key` | `uuid` | 非空 | 用户内唯一的创建请求键 |
| `request_hash` | `char(64)` | 非空 | 创建请求参数摘要 |
| `created_at` | `timestamptz(3)` | 非空，默认 `current_timestamp` | 创建时间 |

### `schedule`

个人定时任务，目标删除后停用并清空引用。

| 字段 | 类型 | 约束 | 说明 |
| --- | --- | --- | --- |
| `id` | `bigint` | 主键，FK `schedule_creation` | 定时任务 ID |
| `title` | `varchar(256)` | 非空 | 任务标题 |
| `message` | `text` | 非空 | 触发时提交的指令正文 |
| `enabled` | `boolean` | 非空 | 启用标志，失效后不会自动恢复 |
| `trigger` | `jsonb` | 非空 | 一次性或重复触发规则 |
| `time_zone` | `text` | 非空 | IANA 时区 ID |
| `version` | `bigint` | 非空，默认 `1` | 配置版本，从 1 开始 |
| `agent_id` | `bigint` | 非空，FK `agent` | 创建者自有的 Agent ID |
| `target_kind` | `varchar(16)` | 非空 | 目标类型：NEW_SESSION、BRANCH 或 CONTINUE |
| `root_space_id` | `bigint` | 可空，FK `space` | 新会话目标为根目录时的空间 ID |
| `folder_id` | `bigint` | 可空，FK `space_folder` | 新会话目标文件夹 ID |
| `session_id` | `bigint` | 可空，FK `space_session`，复合 FK `harness_thread` | 续聊或分支所在的会话 ID |
| `thread_id` | `bigint` | 可空，复合 FK `harness_thread` | 续聊或分支的公开 Thread ID |
| `environment_id` | `bigint` | 可空，FK `environment` | 新会话使用的自有环境 ID |
| `workspace_mode` | `varchar(16)` | 可空 | 新会话的工作区模式 |
| `cwd` | `text` | 可空 | 绑定已有目录时的绝对路径 |
| `created_at` | `timestamptz(3)` | 非空，默认 `current_timestamp` | 创建时间 |
| `updated_at` | `timestamptz(3)` | 非空，默认 `current_timestamp` | 最近更新时间 |

### `schedule_run`

定时任务触发历史，执行账号由创建回执确定。

| 字段 | 类型 | 约束 | 说明 |
| --- | --- | --- | --- |
| `id` | `bigint` | 主键 | 历史记录 ID |
| `schedule_id` | `bigint` | 非空，FK `schedule` | 定时任务 ID |
| `occurrence_key` | `text` | 非空 | 幂等触发键 |
| `scheduled_at` | `timestamptz(3)` | 非空 | 计划触发时间 |
| `started_at` | `timestamptz(3)` | 可空 | 实际开始时间 |
| `outcome` | `varchar(16)` | 非空 | 提交结果 |
| `reason` | `text` | 可空 | 未提交或跳过的原因 |
| `output_thread_id` | `bigint` | 可空，FK `harness_thread` | 提交目标分支 ID，分支删除时置空 |
| `created_at` | `timestamptz(3)` | 非空，默认 `current_timestamp` | 创建时间 |

### `workbench_tab`

用户级工作台标签，跨端同步结构和内容绑定。

| 字段 | 类型 | 约束 | 说明 |
| --- | --- | --- | --- |
| `id` | `bigint` | 主键 | 标签 ID |
| `user_id` | `bigint` | 非空，FK `user_account` | 所属用户 ID |
| `title` | `varchar(256)` | 可空 | 自定义标题，未命名时为空 |
| `position` | `integer` | 非空 | 从零开始的排列位置 |
| `layout` | `jsonb` | 非空 | 分窗布局树和内容引用，不含焦点、滚动、草稿或租约 |
| `version` | `bigint` | 非空，默认 `1` | 乐观锁版本，重排涉及的标签各自递增 |
| `created_at` | `timestamptz(3)` | 非空，默认 `current_timestamp` | 创建时间 |
| `updated_at` | `timestamptz(3)` | 非空，默认 `current_timestamp` | 最近更新时间 |

### `space_thread_operation`

公开 Thread 的持久操作占用：行存在即排他，跨事务宿主操作期间不持有数据库锁。

| 字段 | 类型 | 约束 | 说明 |
| --- | --- | --- | --- |
| `thread_id` | `bigint` | 非空，FK `harness_thread` | 被占用的公开根 Thread ID；主键保证同一 Thread 同时只属于一个未释放操作 |
| `operation_id` | `bigint` | 非空 | 无外键：一次操作实例的 ID，无独立操作父表；同次多目标占用共享该值并按其删除释放，无操作行即未占用 |
| `space_id` | `bigint` | 非空，FK `space` | 操作所属 Space；空间删除时释放残留占用 |
| `kind` | `varchar(32)` | 非空 | 占用操作类型：WORKSPACE_REBUILD 基线重建 |
| `actor_user_id` | `bigint` | 非空，FK `user_account` | 发起并授权本次占用的账号 ID |
| `created_at` | `timestamptz(3)` | 非空，默认 `current_timestamp` | 占用创建时间（毫秒精度） |
| `updated_at` | `timestamptz(3)` | 非空，默认 `current_timestamp` | 占用最近一次创建或接管时间（毫秒精度） |

## 参考文档

- [Schema](../schema.md)：PostgreSQL 17 基线与写入归属

---

上级：[Studio](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
