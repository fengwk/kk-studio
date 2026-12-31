# Platform 数据模型

按写入职责查找 Platform 管理的 51 张 PostgreSQL 表：先看分层和关键约束，再按表名查字段、类型与默认值。完整约束见 [`V1__schema.sql`](../../../server/schema/src/main/resources/db/migration/V1__schema.sql)。架构检查按表归属限制写入模块，`check.mjs` 核对列清单。

## 持久化表分层总览

表名决定谁可以写，外键不转移写权。下列路径相对 [Platform 源码](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform)，具体前缀见[归属规则](../../../scripts/dev/verify/repository/rules/tables.mjs)。跨包读表也要遵守分层依赖；`user_login_session`、`system_identity`、`snowflake_id_worker` 和两组驱动私有表禁止跨包读取。

- L1：节点由 `cluster` 写入，发号槽位归 `persistence/id`。
- L2：账号归 `account`，设置与传输身份归 `settings`。个人目录按 `provider`、`model`、`agent`、`skill` 前缀分别归 `catalog/provider`、`catalog/model`、`catalog/definition`、`catalog/skill`。`agent_share` 归 Agent 管理，`environment_share` 与 `mcp_server` 归环境管理。

```mermaid
---
title: 管理表
---
block-beta
  columns 1

  Clus["L1 · 集群节点租约（1 表）：cluster_node"]:::ok
  Ids["L1 · 发号槽位（1 表）：snowflake_id_worker"]:::ok

  block:acct["L2 · 账号认证（3 表）"]
    columns 2
    U["user_account"]:::info
    LS["user_login_session"]:::info
    CL["user_cli_confirmation"]:::info
  end

  SS["L2 · 设置与传输身份：system_setting、system_identity"]:::info

  block:cat["L2 · 个人目录（8 表）"]
    columns 2
    C1["provider"]
    C2["model"]
    C3["model_group_member"]
    C4["model_group_cooldown"]
    C5["agent"]
    C6["agent_subagent"]
    C7["skill_package"]
    C8["agent_share"]
  end

```

L2 环境归 `environment`，插件归 `pluginhost/persistence`。`storage/persistence` 管理正式对象和会话文件引用，`temp` 管理宿主上传与归档。为何删除回执不会删掉正式文件？下图箭头从带外键的表指向被引用的表。

```mermaid
---
title: 归档依赖
---
flowchart TD
  R["临时上传回执"] --> T["目标或消费分支"]
  R --> E["环境卡片"]
  A["归档记录"] --> F["会话文件引用"]
  F --> S["会话"]
  F --> B["正式文件"]
```

[归档记录](#temp_upload_archive)只保留历史回执号，不以它作外键。决定归档存续的是[会话文件引用](#session_blob_ref)，不是[回执](#temp_upload)是否过期。

L3 的 `harness_*` 和 `workspace_checkpoint` 由 `harness/store` 写入，订阅归 `harness/realtime`。驱动私有表分别归 `harness/builtin/store` 和 `harness/local`。

```mermaid
---
title: 执行表
---
block-beta
  columns 1

  block:hcore["L3 · Harness 执行适配（14 表）"]
    columns 2
    H1["harness_session"]
    H2["harness_entry"]
    H3["harness_thread"]
    H4["harness_thread_command"]
    H5["harness_tool_invocation"]
    H6["harness_thread_join"]
    H7["harness_thread_stop_receipt"]
    H8["harness_execution_exit"]
    H9["harness_env_operation_exit"]
    H10["harness_shell_job"]
    H11["realtime_subscription"]
    H12["workspace_checkpoint"]
    H13["harness_control_authorization"]
    H14["harness_job_wait"]
  end

  block:hdrv["L3 · Driver 私有（5 表）"]
    columns 2
    D1["builtin_model_invocation"]
    D2["local_thread_binding"]
    D3["local_execution"]
    D4["local_subagent"]
    D5["local_subagent_item"]
  end

```

## 表清单与关键约束

| 分层与归属域 | 表清单 | 关键约束与索引要点 |
| --- | --- | --- |
| **L2 账号**（3） | `user_account`、`user_login_session`、`user_cli_confirmation` | 用户名归一化唯一；停用写 `disabled_at`；登录令牌与 CLI 一次性确认码只存摘要，预览请求号不是确认码 |
| **L2 设置**（2） | `system_setting`、`system_identity` | 全局配置按版本更新；传输身份独立初始化，多个节点只认同一条记录 |
| **L2 目录**（8） | `provider`、`model`、`model_group_member`、`model_group_cooldown`、`agent`、`agent_subagent`、`skill_package`、`agent_share` | 除直授和冷却行外均带非空 `owner_user_id`，复合外键限制同所有者关联；冷却行通过 `(group_model_id, member_model_id, variant)` 引用成员，删除成员时级联删除冷却；生成列锁定模型组成员类型；`uk_agent_owner_name` 在 `(owner_user_id, environment_id, name_key)` 上使用 `nulls not distinct` 部分唯一索引（`where deleted_at is null`）；子代理禁止自引用 |
| **L2 环境**（6） | `environment`、`environment_connection`、`environment_share`、`mcp_server`、`environment_mcp_server`、`environment_skill_package` | `uk_environment_owner_name` 为部分唯一索引；约束保证软删行无凭据与绑定码；连接表维护 `cluster_node_id`、`lease_token`、`daemon_instance_id`、`route_generation` 与 Noise 公钥 |
| **L2 存储**（6） | `storage_blob`、`storage_upload`、`storage_image_model_view`、`storage_object_cleanup`、`session_blob_ref`、`storage_file_grant` | 正引用 Blob 按 `(sha256, size_bytes)` 部分唯一去重；文件读取授权不增加引用计数；`storage_upload` 只保存 Blob 上传，清理候选由三个按租约与请求状态拆分的部分索引分别支撑；清理表按 `next_attempt_at` 安排 S3 删除 |
| **L2 插件**（3） | `plugin_configuration`、`plugin_credential`、`plugin_auth_attempt` | 主键均为 `(owner_user_id, plugin_id)`；配置与凭据各自维护独立乐观锁 `version`；凭据另含 `generation` 与刷新租约列 |
| **L1 集群**（1） | `cluster_node` | `id` 主键，仅登记合法 `https` 内部 origin 与数据库时钟 `lease_until` |
| **L1 发号**（1） | `snowflake_id_worker` | 预置 256 个发号槽位；Server 认领并续期发号时间窗，槽号不是节点 ID |
| **L3 执行适配**（14） | `harness_session`、`harness_entry`、`harness_thread`、`workspace_checkpoint`、`harness_control_authorization`、`harness_thread_command`、`harness_tool_invocation`、`harness_thread_join`、`harness_thread_stop_receipt`、`harness_execution_exit`、`harness_env_operation_exit`、`harness_shell_job`、`harness_job_wait`、`realtime_subscription` | `harness_entry` 同 Session 父子复合外键与单 ROOT 唯一索引；`harness_control_authorization` 保存控制身份与归属，按数字控制 ID 关联命令和历史；两张退出表区分实际退出确认与等待放弃等处置 |
| **L3 Driver 私有**（5） | `builtin_model_invocation`、`local_thread_binding`、`local_execution`、`local_subagent`、`local_subagent_item` | 由 Builtin 与 Local 各自私有存储适配器通过注册工厂隔离表结构访问，并与公共 Harness 共享同一数据库物理事务 |
| **L2 临时上传**（2，`platform.temp` 写入） | `temp_upload`、`temp_upload_archive` | 宿主临时文件回执与会话内归档；回执随目标分支或消费分支级联删除，全部回执由过期扫描回收；归档随会话 Blob 引用删除 |

## 逐表字段结构（51 表）

PK 表示主键，FK 表示外键，CAS 表示比较预期版本后才写入。排查环境可用性时先查[卡片](#environment)，再查[连接](#environment_connection)；排查附件时从[上传预约](#storage_upload)的实际 `blob_id` 追到[正式对象](#storage_blob)，不要直接使用预分配的 `candidate_blob_id`。

### L2 账号认证（3 表）

登录名必须唯一且匹配 `^[a-z0-9][a-z0-9._-]{0,31}$`。会话有效期 30 天由应用在登录时计算并写入 `expires_at`，数据库没有为该列设置默认值。

#### `user_account`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `id` | `bigint` | PK，`NOT NULL`，正数 | 用户账号唯一标识 |
| `username` | `varchar(32)` | `NOT NULL` | 规范小写登录名 |
| `password_hash` | `varchar(256)` | `NOT NULL` | 加密后的口令哈希 |
| `role` | `varchar(16)` | `NOT NULL` | 系统角色：`ADMIN` 或 `USER` |
| `disabled_at` | `timestamptz(3)` | 可空 | 停用时间（非空表示停用） |
| `reenabled_at` | `timestamptz(3)` | 可空 | 最近一次从停用变为启用的时间，取数据库语句时间并截断到毫秒，仅用于判断定时任务触发点 |
| `authorization_epoch` | `bigint` | `NOT NULL`，默认 `0` | 最近一次从启用变为停用时分配的序号。恢复、重复停用和其他资料修改均保持原值 |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 创建时间 |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 最近修改时间 |

#### `user_login_session`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `token_hash` | `char(64)` | PK，`NOT NULL` | 会话令牌 SHA-256 小写十六进制摘要，不保存明文令牌 |
| `user_id` | `bigint` | `NOT NULL`，FK `user_account`，正数 | 所属账号 ID |
| `expires_at` | `timestamptz(3)` | `NOT NULL` | 会话过期时刻（默认 30 天） |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 登录时间 |

#### `user_cli_confirmation`

登录用户为当前 CLI 执行确认的一次性操作，预览请求号不能用作确认码。

| 字段 | 类型 | 约束 | 说明 |
| --- | --- | --- | --- |
| `request_id` | `uuid` | 主键 | 无外键：随机生成的预览请求号，不是业务对象 ID |
| `user_id` | `bigint` | 非空，FK `user_account` | 唯一能确认该请求的账号 |
| `execution_id` | `bigint` | 非空 | 无外键：发起操作的短期执行标识，由执行入口复核当前资格 |
| `operation` | `text` | 非空 | 待确认的 CLI 操作 |
| `target_id` | `bigint` | 非空 | 无外键：不同操作对应不同资源，由业务服务在锁内核验 |
| `name` | `text` | 非空 | 必须原样输入的目标名称，分支使用完整会话名和分支名 |
| `version` | `bigint` | 可空 | 带版本资源在预览时的版本 |
| `recipient_id` | `bigint` | 可空，FK `user_account` | 转让或共享的接收账号 |
| `last_branch` | `boolean` | 可空 | 删除分支是否同时删除会话，其他操作为空 |
| `token_hash` | `char(64)` | 可空 | 确认后生成的一次性码摘要，未确认时为空 |
| `expires_at` | `timestamptz(3)` | 非空 | 请求过期时间，确认不延长有效期 |
| `created_at` | `timestamptz(3)` | 非空，默认 `current_timestamp` | 首次请求时间 |
| `updated_at` | `timestamptz(3)` | 非空，默认 `current_timestamp` | 最近请求或确认时间 |

### L2 设置与传输身份（2 表）

#### `system_setting`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `id` | `bigint` | PK，固定为 `1` | 单行固定主键（`1`） |
| `config` | `jsonb` | `NOT NULL` | 全局设置载荷（网络出站白名单、图片档位、STUN 配置等） |
| `version` | `bigint` | `NOT NULL`，默认 `0` | 乐观锁版本号（CAS） |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 创建时间 |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 最近修改时间 |

#### `system_identity`

`deployment_id` 由部署持久保存，用于隔离不同部署中的同号对象。它与传输私钥不是同一个字段，不具备认证能力。

| 列 | 类型 | 约束 | 说明 |
| --- | --- | --- | --- |
| `id` | `bigint` | 主键，固定为 1 | 单行固定主键（`1`） |
| `deployment_id` | `uuid` | `NOT NULL`，默认 `gen_random_uuid()` | 无外键：部署作用域，隔离不同部署的同号业务对象，不作凭据 |
| `mux_static_key` | `bytea` | `NOT NULL`，32 字节 | Server 32 字节 X25519 静态私钥（仅内部读写） |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 身份首次写入时间（初始化后不再原地更新） |

### L2 个人能力目录（8 表）

#### `provider`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `id` | `bigint` | PK，`NOT NULL`，正数 | 模型提供商唯一标识 |
| `owner_user_id` | `bigint` | `NOT NULL`，FK `user_account`，正数 | 所有者账号 ID |
| `name` | `varchar(64)` | `NOT NULL` | 展示名称 |
| `name_key` | `text` | 生成列（NFKC 小写） | 同用户内唯一名校验键 |
| `description` | `text` | 可空 | 备注说明 |
| `kind` | `varchar(64)` | `NOT NULL` | 协议类型（openai / openai_responses / anthropic / google） |
| `base_url` | `varchar(512)` | 可空 | 自定义接口地址 |
| `credential` | `varchar(512)` | 可空 | API 凭据（数据库字段隔离存储，接口与日志绝不回显明文） |
| `model_call_timeout_millis` | `bigint` | 可空 | 模型调用总超时（毫秒）；空表示使用产品默认值 |
| `model_call_idle_timeout_millis` | `bigint` | 可空 | 模型调用空闲超时（毫秒）；空表示使用产品默认值 |
| `http_retry_status_codes` | `integer[]` | 可空 | HTTP 重试状态码白名单；空表示继承系统名单，空数组表示不自动重试任何 HTTP 错误 |
| `version` | `bigint` | `NOT NULL`，默认 `0` | 乐观锁版本号（CAS） |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 创建时间 |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 最近修改时间 |

#### `model`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `id` | `bigint` | PK，`NOT NULL`，正数 | 模型或模型组唯一标识 |
| `owner_user_id` | `bigint` | `NOT NULL`，FK `user_account`，正数 | 所有者账号 ID |
| `name` | `varchar(128)` | `NOT NULL` | 所有者内的逻辑模型名；单 Model 与 Model Group 共用同一名称空间 |
| `name_key` | `text` | 生成列（NFKC 小写） | 同用户内唯一名校验键 |
| `kind` | `varchar(16)` | `NOT NULL` | MODEL 或 GROUP；决定提供商、上游模型标识与配置形状 |
| `provider_id` | `bigint` | 可空，复合 FK 同用户 Provider，正数 | 单模型绑定的 Provider ID（组必空） |
| `upstream_model_id` | `varchar(256)` | 可空 | 无外键：上游模型身份不存于 PostgreSQL；MODEL 发往上游 Provider 的真实 wire 模型标识：非空白、无环绕空白、≤256；与逻辑 name 独立且不唯一；GROUP 为 null |
| `description` | `text` | 可空 | 备注说明 |
| `config` | `jsonb` | `NOT NULL` | 按 kind 存储单模型能力、变体与计价配置或模型组降级与冷却策略；组成员只存于 model_group_member |
| `version` | `bigint` | `NOT NULL`，默认 `0` | 乐观锁与模型组版本（CAS） |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 创建时间 |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 最近修改时间 |

#### `model_group_member`

`position` 非负且在组内唯一。同一成员模型可使用不同变体入组，组内的模型与变体组合不可重复。

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `group_model_id` | `bigint` | 复合 PK，复合 FK `model`，正数 | 所属模型组 ID |
| `position` | `integer` | 复合 PK | 组内有序优先级位置 |
| `owner_user_id` | `bigint` | `NOT NULL`，复合 FK `model`，正数 | 冗余所有者 ID（复合外键锁定两端同所有者） |
| `member_model_id` | `bigint` | `NOT NULL`，复合 FK `model`，正数 | 成员单模型 ID |
| `variant` | `varchar(64)` | `NOT NULL` | 选用的非空规范模型变体名（禁止空串或纯空白） |
| `group_kind` | `varchar(16)` | 生成列（恒为 `GROUP`），复合 FK `model` | 复合外键约束左端必为模型组 |
| `member_kind` | `varchar(16)` | 生成列（恒为 `MODEL`），复合 FK `model` | 复合外键约束右端必为单模型 |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 创建时间 |

#### `model_group_cooldown`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `group_model_id` | `bigint` | 复合 PK，复合 FK `model_group_member`，正数 | 所属模型组 ID |
| `member_model_id` | `bigint` | 复合 PK，复合 FK `model_group_member`，正数 | 触发冷却的成员单模型 ID |
| `variant` | `varchar(64)` | 复合 PK，复合 FK `model_group_member` | 对应变体名 |
| `group_version` | `bigint` | `NOT NULL` | 写入时冻结的组配置版本快照；组配置变更后旧版本冷却不参与选择 |
| `cooldown_until` | `timestamptz(3)` | `NOT NULL` | 冷却截止时刻 |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 创建时间 |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 最近更新时间 |

#### `agent`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `id` | `bigint` | PK，`NOT NULL`，正数 | Agent 唯一标识 |
| `owner_user_id` | `bigint` | `NOT NULL`，FK `user_account`，正数 | 所有者账号 ID |
| `name` | `varchar(64)` | `NOT NULL` | 展示名称 |
| `name_key` | `text` | 生成列（NFKC 小写） | 同用户同环境内活跃 Agent 唯一校验键 |
| `description` | `text` | 可空 | 简介与适用说明 |
| `driver` | `varchar(16)` | `NOT NULL` | 驱动类型：builtin 或 local |
| `environment_id` | `bigint` | 可空，复合 FK 同用户 Environment，正数 | Local 绑定的执行环境；Builtin 为空，环境软删除后保留绑定直至所有者重新绑定 |
| `default_model_id` | `bigint` | 可空，复合 FK `model`，正数 | Builtin 默认模型或模型组 ID（Local 与软删行必空） |
| `system_prompt` | `text` | 可空 | Builtin 系统提示词（Local 必空） |
| `variant` | `text` | 可空 | Builtin 模型变体名（Local 必空） |
| `tools` | `text[]` | `NOT NULL`，默认 `'{}'` | Builtin 可选工具名列表（Local 必空，元素不含空值） |
| `cli_permissions` | `text[]` | 非空，默认 `{READ}` | 执行 CLI 的权限上限，默认仅 READ，空数组表示不授权 |
| `runtime` | `text` | 可空 | Local 执行运行时（Builtin 必空，Local 必填） |
| `runtime_model` | `text` | 可空 | Local 模型名（Builtin 必空） |
| `effort` | `text` | 可空 | Local 思考强度（Builtin 必空） |
| `native_agent` | `text` | 可空 | Local 原生代理名（Builtin 必空） |
| `launch_args` | `text[]` | `NOT NULL`，默认 `'{}'` | Local 启动参数列表（Builtin 必空，元素不含空值） |
| `deleted_at` | `timestamptz(3)` | 可空 | 软删时间（非空时释放活跃名额） |
| `version` | `bigint` | `NOT NULL`，默认 `0` | 乐观锁版本号（CAS） |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 创建时间 |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 最近修改时间 |

#### `agent_subagent`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `agent_id` | `bigint` | 复合 PK，复合 FK `agent`，正数 | 父 Agent ID |
| `subagent_id` | `bigint` | 复合 PK，复合 FK `agent`，正数 | 被委派子 Agent ID（禁止等于 agent_id） |
| `owner_user_id` | `bigint` | `NOT NULL`，复合 FK `agent`，正数 | 冗余所有者 ID（复合外键锁定两端同所有者） |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 创建时间 |

#### `agent_share`

用户直接授予另一用户使用 Agent 的权限。

| 字段 | 类型 | 约束 | 说明 |
| --- | --- | --- | --- |
| `agent_id` | `bigint` | 非空，FK `agent` | 共享的 Agent ID |
| `user_id` | `bigint` | 非空，FK `user_account` | 接收授权的账号 ID |
| `created_at` | `timestamptz(3)` | 非空，默认 `current_timestamp` | 授权时间 |
| `cli_permissions` | `text[]` | 非空，默认 `'{READ}'` | 接收者为自己启用的 CLI 权限，实际与 Agent 上限取交集 |
| `updated_at` | `timestamptz(3)` | 非空，默认 `current_timestamp` | 最近修改时间 |

#### `skill_package`

一个 Git 仓库的技能包，更新替换整个 ZIP 并转移 Blob 引用。

| 字段 | 类型 | 约束 | 说明 |
| --- | --- | --- | --- |
| `id` | `bigint` | 主键 | 技能包 ID |
| `owner_user_id` | `bigint` | 非空，FK `user_account` | 所有者账号 ID |
| `name` | `varchar(128)` | 非空 | 同一所有者内唯一的包名 |
| `description` | `text` | 非空，默认 `''` | 技能包说明 |
| `repository` | `text` | 非空 | Git 仓库 HTTPS 地址 |
| `branch` | `text` | 非空 | 跟踪的分支短名 |
| `access_token` | `varchar(4096)` | 可空 | 私有仓库访问令牌，不回显 |
| `commit_id` | `varchar(64)` | 非空 | 无外键：本次手动更新固定的 Git 提交 |
| `include_patterns` | `text[]` | 非空，默认 `'{*}'` | 按技能名称匹配的模式集合 |
| `env` | `jsonb` | 非空，默认 `'{}'` | 仅下发运行进程的包变量，不进入 ZIP |
| `blob_id` | `bigint` | 非空，FK `storage_blob` | 当前整包 ZIP 的对象 ID |
| `version` | `bigint` | 非空，默认 `0` | 乐观锁版本 |
| `created_at` | `timestamptz(3)` | 非空，默认 `current_timestamp` | 创建时间 |
| `updated_at` | `timestamptz(3)` | 非空，默认 `current_timestamp` | 最近更新时间 |

### L2 受管环境（6 表）

#### `environment`

创建卡片不会发放注册令牌。安装命令携带的是一次性绑定码，Daemon 通过[绑定服务](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/environment/EnvironmentService.java)兑换后才取得注册令牌。

- 普通配置更新不改注册令牌摘要或绑定码。`relay_only = true` 只限制非所有者使用点对点连接（P2P）。
- 签发绑定码替换原码摘要并重新计时，不增加版本。兑换成功写入新注册令牌摘要，同时清空绑定码及其截止时间。软删除清空这三列。
- 配置更新、兑换成功、软删除各使 `version` 加一。

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `id` | `bigint` | PK，`NOT NULL`，正数 | Environment 的全局唯一 ID（服务端生成，永不变更） |
| `owner_user_id` | `bigint` | `NOT NULL`，FK `user_account`，正数 | 环境所有者的账号 ID |
| `name` | `varchar(64)` | `NOT NULL` | Environment 显示名（非空、无首尾空白、不含斜杠、不超过 64 字符） |
| `name_key` | `text` | 生成列 | 名称经 NFKC 规范化、去首尾空白并转为小写的唯一键 |
| `description` | `varchar(512)` | 可空 | 卡片备注（最多 512 字符），保存后立即影响展示，不依赖 Daemon READY |
| `relay_only` | `boolean` | `NOT NULL`，默认 `false` | 仅 Environment 所有者允许 P2P 连接；其他用户只能通过 relay |
| `registration_token_hash` | `char(64)` | 可空 | Daemon 握手准入注册凭证的 SHA-256（小写十六进制）；仅在绑定码兑换成功时返回新令牌明文，不落库 |
| `config` | `jsonb` | `NOT NULL` | 该卡片的完整 Daemon 配置（JSON object）；Studio 数据库是唯一权威 |
| `bind_code_hash` | `char(64)` | 可空 | 一次性绑定码的 SHA-256；与 bind_code_expires_at 成对出现，重新签发时替换，兑换成功或软删除时清空 |
| `bind_code_expires_at` | `timestamptz(3)` | 可空 | 绑定 code 的数据库时间失效点（有效期 30 分钟） |
| `deleted_at` | `timestamptz(3)` | 可空 | 软删除时间；为空表示活跃卡片。仍被其他记录引用或仍有待执行任务要求该环境时改为软删除，并释放名称唯一约束 |
| `version` | `bigint` | `NOT NULL`，默认 `0` | CAS 乐观锁版本：非负，从 0 开始，每次显式更新 +1；同时是完整配置快照版本 |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 创建时间（毫秒精度） |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 最后更新时间（毫秒精度），应用侧维护 |

#### `environment_connection`

先按环境号找连接，按 `daemon_instance_id` 核对宿主进程，再看 `cluster_node_id` 决定是否转发。只有跨节点转发才要求有效的节点租约；本机连接仍须通过连接租约和账号授权检查。

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `environment_id` | `bigint` | PK，`NOT NULL`，FK `environment`，正数 | Environment 的全局唯一 ID（PK，FK cascade） |
| `cluster_node_id` | `uuid` | `NOT NULL` | 无外键：读取时连接 cluster_node 校验节点租约；当前持有连接路由的节点 ID |
| `lease_token` | `uuid` | `NOT NULL` | 当前路由租约代币 UUID（每次接管/重绑生成新 token，fence 旧持有者） |
| `daemon_instance_id` | `uuid` | `NOT NULL` | 无外键：Daemon 进程不存储于 PostgreSQL；连接对应的进程实例 ID，重启时更换 |
| `route_generation` | `uuid` | `NOT NULL` | 每次接受注册生成的新路由 UUID；与 daemon_instance_id 和 Noise 握手公钥原子登记 |
| `daemon_public_key` | `bytea` | `NOT NULL` | Daemon 握手公钥，固定 32 字节 |
| `status` | `varchar(32)` | `NOT NULL` | 路由状态：CONNECTING / READY |
| `ready_metadata` | `jsonb` | 可空 | 最近一次被接受的 READY 宿主 metadata（daemonVersion + hostInfo JSON object）；断线或重新 CONNECTING 时保留，从未 READY 时为 null |
| `enabled_capabilities` | `jsonb` | 可空 | 当前连接的已协商能力名数组；null 表示尚无有效选择，空数组表示已明确选择零项 |
| `capability_configuration_problems` | `jsonb` | `NOT NULL`，默认 `[]` | 当前 READY 连接的去敏能力配置失败数组；非 READY 连接为空数组 |
| `recent_events` | `jsonb` | `NOT NULL`，默认 `[]` | 最近 200 条连接运维事件（JSON array，元素只有时间、级别、类型与去敏消息）；不保存 stdout、凭据或签名地址 |
| `last_seen_at` | `timestamptz(3)` | `NOT NULL` | 最后活跃时间（毫秒精度） |
| `lease_until` | `timestamptz(3)` | `NOT NULL` | 租约到期时间（毫秒精度），必须晚于 last_seen_at |
| `owner_authorization_epoch` | `bigint` | `NOT NULL`，默认 `0` | 准入时冻结的归属账号授权代次；与当前账号值不同则租约失效 |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 创建时间（毫秒精度） |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 最后更新时间（毫秒精度），应用侧维护 |

#### `environment_share`

环境运行权限直授，不包含修改或再共享权限。

| 字段 | 类型 | 约束 | 说明 |
| --- | --- | --- | --- |
| `environment_id` | `bigint` | 非空，FK `environment` | 共享的环境 ID |
| `user_id` | `bigint` | 非空，FK `user_account` | 接收授权的账号 ID |
| `created_at` | `timestamptz(3)` | 非空，默认 `current_timestamp` | 授权时间 |

#### `mcp_server`

个人 MCP 服务定义，只有选中的同主环境可用。

| 字段 | 类型 | 约束 | 说明 |
| --- | --- | --- | --- |
| `id` | `bigint` | 主键 | 服务 ID |
| `owner_user_id` | `bigint` | 非空，FK `user_account` | 所有者账号 ID |
| `name` | `varchar(128)` | 非空 | 同一所有者内唯一的服务名 |
| `config` | `jsonb` | 非空 | 服务配置，含私有变量和请求头 |
| `version` | `bigint` | 非空，默认 `0` | 乐观锁版本 |
| `created_at` | `timestamptz(3)` | 非空，默认 `current_timestamp` | 创建时间 |
| `updated_at` | `timestamptz(3)` | 非空，默认 `current_timestamp` | 最近更新时间 |

#### `environment_mcp_server`

环境启用的同一用户 MCP 服务。

| 字段 | 类型 | 约束 | 说明 |
| --- | --- | --- | --- |
| `environment_id` | `bigint` | 非空，FK `environment` | 环境 ID |
| `mcp_server_id` | `bigint` | 非空，FK `mcp_server` | 选中的服务 ID |
| `created_at` | `timestamptz(3)` | 非空，默认 `current_timestamp` | 绑定时间 |
| `position` | `integer` | 非空 | 服务排列顺序 |

#### `environment_skill_package`

环境有序安装的同一用户技能包。

| 字段 | 类型 | 约束 | 说明 |
| --- | --- | --- | --- |
| `environment_id` | `bigint` | 非空，FK `environment` | 环境 ID |
| `skill_package_id` | `bigint` | 非空，FK `skill_package` | 选中的技能包 ID |
| `position` | `integer` | 非空 | 安装顺序，后面的包覆盖同名变量 |
| `created_at` | `timestamptz(3)` | 非空，默认 `current_timestamp` | 绑定时间 |

### L2 对象存储与会话引用（6 表）

#### `storage_blob`

`media_type` 不能单独证明媒体解析成功。探针跳过或解析失败时取对象 Content-Type，缺失或空白用 `application/octet-stream`，宽高与时长为空。

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `id` | `bigint` | PK，`NOT NULL`，正数 | 正式不可变 Blob 标识（同时作 S3 对象键基础） |
| `sha256` | `char(64)` | `NOT NULL` | 内容 SHA-256 摘要 |
| `size_bytes` | `bigint` | `NOT NULL` | 字节大小 |
| `media_type` | `varchar(256)` | `NOT NULL` | 媒体探针判定的 MIME 类型；不读取正文时采用对象元数据 |
| `width` | `integer` | 可空 | EXIF 校正后的图片/视频宽 |
| `height` | `integer` | 可空 | EXIF 校正后的图片/视频高 |
| `duration_ms` | `bigint` | 可空 | 音视频时长（毫秒） |
| `ref_count` | `bigint` | `NOT NULL` | 存活引用计数（归零即进入墓碑回收且永不复活） |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 创建时间 |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 最近引用变更时间 |

#### `storage_file_grant`

正式文件地址 `resource://files/<UUID>` 中的 UUID 是读取令牌，不是数字 `blob_id`。授权表只存令牌摘要并映射到 Blob；读取仍须经过平台鉴权。签发不延长文件保留期。最后一条会话引用移除时撤销授权，不等 Blob 引用归零；物理删除 Blob 也会级联清除授权。

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `token_hash` | `char(64)` | PK，`NOT NULL`，`CHECK (token_hash ~ '^[0-9a-f]{64}$')` | 随机文件令牌规范文本的 SHA-256 摘要 |
| `blob_id` | `bigint` | `NOT NULL`，FK `storage_blob`，`ON DELETE CASCADE` | 授权读取的正式 Blob |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认 `current_timestamp` | 首次签发时间 |

#### `storage_upload`

`candidate_blob_id` 唯一，但去重后实际绑定的 `blob_id` 可以不同。未进入清理且未过期时，`blob_id` 为空表示 `PENDING`，非空表示 `READY`。过期按 `created_at` 和现行上传有效期判断，与 PUT 签名到期时间分开。主动取消也会设置 `cleanup_requested_at`。清理租约的令牌与截止时间必须同时为空或同时有值。

**上传声明的校验顺序：**

1. 字节：`declared_size_bytes` 非空且不小于 0。规范化类型以 `image/` 开头时，预约或暂存要求 `0 < sizeBytes <= 100 MiB`（104857600 字节）。非图片允许 0 字节和超过 100 MiB；此时媒体探针只用 HEAD 元数据，不读取正文。
2. 格式与尺寸：用户直传图片必填原始和上传两组宽高。只要声明尺寸，就必须四项全为正整数，类型为 `image/jpeg`、`image/png`、`image/webp`、`image/gif`、`image/heic` 或 `image/heif`。原始像素数最多 4000 万，上传像素数不得超过原始像素数。
3. 完成或复用：核对声明的图片类型和上传宽高。服务端暂存可省略尺寸，探测结果记在 `storage_blob`，不回填上传声明。

后台清理候选查询只读列出候选（不写库、不加行锁）：三条互斥分支各自按 `due_at, id` 升序预取 `limit` 条，合并后再按 `due_at, id` 升序截取前 `limit` 条（`expiryCutoff` 按同一上传有效期快照换算）。各分支的 `due_at`、过滤条件与部分索引如下：

- 到期未清理上传，`due_at = created_at`：条件为 `cleanup_lease_token IS NULL AND cleanup_requested_at IS NULL AND created_at <= expiryCutoff`，由 `idx_storage_upload_cleanup_expiry (created_at, id)`（条件 `cleanup_lease_token IS NULL AND cleanup_requested_at IS NULL`）支撑。
- 显式请求清理，`due_at = cleanup_requested_at`：条件为 `cleanup_lease_token IS NULL AND cleanup_requested_at IS NOT NULL`，由 `idx_storage_upload_cleanup_requested (cleanup_requested_at, id)`（条件 `cleanup_lease_token IS NULL AND cleanup_requested_at IS NOT NULL`）支撑。
- 清理租约已到期可重试，`due_at = coalesce(cleanup_requested_at, created_at)`：条件为 `cleanup_lease_token IS NOT NULL AND cleanup_lease_until <= now`，由 `idx_storage_upload_cleanup_retry (cleanup_lease_until)`（条件 `cleanup_lease_token IS NOT NULL`）支撑。

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `id` | `bigint` | PK，`NOT NULL`，正数 | 上传预约唯一标识 |
| `owner_user_id` | `bigint` | 可空，FK `user_account`，正数 | 预约人账号 ID；服务端发起的上传为空 |
| `candidate_blob_id` | `bigint` | `NOT NULL`，正数 | 无外键：预分配 Blob 标识，完成上传时才创建对应记录 |
| `blob_id` | `bigint` | 可空，FK `storage_blob`，正数 | 核验完成后绑定的正式 Blob ID |
| `filename` | `varchar(512)` | `NOT NULL` | 原始文件名 |
| `declared_media_type` | `varchar(256)` | `NOT NULL` | 声明的 MIME 类型 |
| `declared_size_bytes` | `bigint` | `NOT NULL` | 声明的字节数 |
| `declared_sha256` | `char(64)` | `NOT NULL` | 声明的内容 SHA-256 |
| `original_width` | `integer` | 可空 | 预约时声明的缩放前图片宽度（像素） |
| `original_height` | `integer` | 可空 | 预约时声明的缩放前图片高度（像素） |
| `stored_width` | `integer` | 可空 | 预约时声明的上传图片宽度（像素） |
| `stored_height` | `integer` | 可空 | 预约时声明的上传图片高度（像素） |
| `presigned_put_expires_at` | `timestamptz(3)` | 可空 | 预签名 PUT 过期时刻 |
| `cleanup_requested_at` | `timestamptz(3)` | 可空 | 显式请求清理上传的时间；按创建时间自然过期时可为空 |
| `cleanup_lease_token` | `uuid` | 可空 | 后台清理认领令牌 |
| `cleanup_lease_until` | `timestamptz(3)` | 可空 | 清理租约到期时刻 |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 创建时间 |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 最后更新时间 |

#### `storage_image_model_view`

只有 `720P` 和 `1080P` 可登记视图，派生图与源图必须是不同的 Blob。尺寸为图片解码器生成视图时的快照；原始 Blob 的探针尺寸可为空，因此不从 Blob 尺寸推导。原图引用归零后由后台回收在短事务内删除视图关系并释放派生图引用，归零的派生图在后续回收轮次删除。派生图 Blob 索引用于外键检查是否仍被视图关系引用。

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `source_blob_id` | `bigint` | 复合 PK，`NOT NULL`，FK `storage_blob`，正数 | 原图 Blob ID |
| `image_tier` | `varchar(16)` | 复合 PK，`NOT NULL` | 派生档位（如 `720P` / `1080P`） |
| `view_blob_id` | `bigint` | `NOT NULL`，FK `storage_blob`，正数 | 派生缩放图 Blob ID |
| `original_width` | `integer` | `NOT NULL` | 原图宽 |
| `original_height` | `integer` | `NOT NULL` | 原图高 |
| `display_width` | `integer` | `NOT NULL` | 派生图展示宽 |
| `display_height` | `integer` | `NOT NULL` | 派生图展示高 |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 创建时间 |

#### `storage_object_cleanup`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `key` | `varchar(512)` | PK，`NOT NULL` | 待删除的 S3 对象键 |
| `next_attempt_at` | `timestamptz(3)` | `NOT NULL` | 下一次重试删除时刻 |
| `retirable_at` | `timestamptz(3)` | `NOT NULL` | 可能仍有在途写入的截止时间。此前也可删除 S3 对象，但必须保留清理记录，截止后再次确认删除 |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 创建时间 |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 最后更新时间 |

#### `session_blob_ref`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `session_id` | `bigint` | 复合 PK，`NOT NULL`，FK `harness_session`，正数 | 持有该附件的会话 ID |
| `blob_id` | `bigint` | 复合 PK，`NOT NULL`，FK `storage_blob`，正数 | 被引用的正式 Blob ID |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 建立引用时间 |

### L2 插件宿主（3 表）

#### `plugin_configuration`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `owner_user_id` | `bigint` | 复合 PK，FK `user_account`，正数 | 配置所属用户 ID |
| `plugin_id` | `varchar(64)` | 复合 PK | 无外键：插件安装身份存于 classpath，不存于 PostgreSQL |
| `config` | `json` | `NOT NULL` | 按插件 Schema 归一化的普通配置 JSON 对象，文本表示不超过 64 KiB |
| `version` | `bigint` | `NOT NULL` | 乐观锁与配置版本号（CAS） |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 创建时间 |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 最近更新时间 |

#### `plugin_credential`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `owner_user_id` | `bigint` | 复合 PK，FK `user_account`，正数 | 凭据所属用户 ID |
| `plugin_id` | `varchar(64)` | 复合 PK | 无外键：插件安装身份存于 classpath，不存于 PostgreSQL |
| `payload` | `json` | `NOT NULL` | 凭据载荷 JSON 对象；与普通配置隔离存储，接口与日志绝不回显 |
| `auth_kind` | `varchar(16)` | `NOT NULL` | 凭据认证策略种类：STATIC_KEY 静态密钥不刷新，INTERACTIVE 交互凭据按策略刷新 |
| `region` | `varchar(64)` | 可空 | 外部路由区域（如 CN / EN），仅作路由不作凭据种类判定 |
| `expires_at` | `timestamptz(3)` | 可空 | 访问令牌过期时刻（仅 INTERACTIVE） |
| `next_refresh_at` | `timestamptz(3)` | 可空 | 下一次后台自动续期时刻（仅 INTERACTIVE） |
| `status` | `varchar(32)` | `NOT NULL` | 凭据状态：CONNECTED、REFRESH_FAILED、REFRESH_UNCERTAIN 或 REAUTH_REQUIRED |
| `last_refreshed_at` | `timestamptz(3)` | 可空 | 最近成功刷新时刻 |
| `last_refresh_error` | `text` | 可空 | 最近一次刷新失败诊断（已脱敏） |
| `refresh_lease_token` | `uuid` | 可空 | 后台刷新租约令牌 |
| `refresh_lease_until` | `timestamptz(3)` | 可空 | 后台刷新租约到期时刻 |
| `generation` | `uuid` | `NOT NULL`，默认 `gen_random_uuid()` | 凭据代次标识（防旧刷新写回） |
| `version` | `bigint` | `NOT NULL`，默认 `0` | 凭据乐观锁版本号 |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 创建时间 |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 最近更新时间 |

#### `plugin_auth_attempt`

每个账号和插件只保留最近一次授权尝试。只有在 `state_hash` 非空且认领摘要、终态均为空时，`verifier` 才必须存在；其他情况下必须为空；落终态时不得保留认领摘要。终态只表明这一次授权的结果。

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `owner_user_id` | `bigint` | 复合 PK，FK `user_account`，正数 | 发起授权的用户 ID |
| `plugin_id` | `varchar(64)` | 复合 PK | 无外键：插件安装身份存于 classpath，不存于 PostgreSQL |
| `nonce_hash` | `char(64)` | `NOT NULL`，64 位小写十六进制 | 管理面尝试句柄摘要 |
| `claim_hash` | `char(64)` | 可空，非空时为 64 位小写十六进制 | 内部一次性认领句柄摘要 |
| `config_version` | `bigint` | `NOT NULL`，正数 | 发起授权时的配置版本号 |
| `region` | `varchar(64)` | 可空，非空时长度为 1–64 | 授权目标区域 |
| `state_hash` | `char(64)` | 可空，唯一，非空时为 64 位小写十六进制 | OAuth state 和预期回调目标的绑定摘要 |
| `verifier` | `varchar(43)` | 可空，非空时匹配 `^[A-Za-z0-9_-]{43}$` | 仅服务端需要的 PKCE verifier，认领时清空 |
| `outcome` | `varchar(16)` | 可空，非空时为 `SUCCEEDED`、`FAILED` 或 `UNCERTAIN` | 本次尝试的终态，非当前凭据状态 |
| `expires_at` | `timestamptz(3)` | `NOT NULL`，CHECK 晚于 created_at | 授权尝试过期时刻 |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 发起时间 |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 最近更新时间 |

### L1 集群租约（1 表）

#### `cluster_node`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `id` | `uuid` | PK，`NOT NULL` | 节点实例 UUID（PK），与 environment_connection.cluster_node_id 对应 |
| `internal_url` | `varchar(512)` | `NOT NULL` | 该节点对外可达的 HTTPS origin，仅用于内部单跳转发 |
| `lease_until` | `timestamptz(3)` | `NOT NULL` | 注册租约到期时间（毫秒精度），过期节点的路由不被选中 |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 创建时间（毫秒精度） |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 最后更新时间（毫秒精度），注册和心跳时维护 |

### L1 发号槽位（1 表）

#### `snowflake_id_worker`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `worker_id` | `smallint` | PK，`NOT NULL`，`CHECK (worker_id between 0 and 255)` | 无外键：Snowflake 发号槽位的固定编号（0–255），不是集群节点引用 |
| `owner_token` | `uuid` | 可空 | 当前认领代次的随机 UUID，初始为空 |
| `until_ms` | `bigint` | `NOT NULL`，默认 `0`，`CHECK (until_ms >= 0)` | 发号时间窗的排他上界（Unix 毫秒），也是该槽下任最早可用毫秒 |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认 `current_timestamp` | 槽位初始化时间 |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认 `current_timestamp` | 槽位创建或最近一次成功认领、续期的时间 |

### L3 Harness 执行适配（14 表）

#### `harness_session`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `id` | `bigint` | PK，`NOT NULL`，正数 | Session 的全局唯一 ID（创建后不可变） |
| `title` | `varchar(256)` | `NOT NULL` | Session 显示名称：应用保证非空、单行且至多 256 个 Unicode 码点，并由应用生成默认名或手动重命名（check 只防御空白串） |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | Session 创建时间（毫秒精度，创建后不可变） |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 记录最后更新时间（毫秒精度） |

#### `harness_entry`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `id` | `bigint` | PK，`NOT NULL`，正数 | Entry 的全局唯一 ID |
| `session_id` | `bigint` | `NOT NULL`，FK `harness_session`，正数 | 所属 Session |
| `parent_entry_id` | `bigint` | 可空，同会话复合 FK，正数 | 父 Entry；ROOT 为 null，其余必须非 null 且不能指向自身 |
| `kind` | `varchar(32)` | `NOT NULL` | 历史记录的类型，决定 payload 结构；取值受表约束限制 |
| `payload` | `jsonb` | `NOT NULL` | 按 kind 编码的不可变 JSON 对象；执行身份只引用控制标识，不内嵌平台授权数据 |
| `path_turn_count` | `integer` | `NOT NULL` | 物化路径聚合：从 ROOT 到本 Entry（含本 Entry）的 INPUT 与 CONTINUATION 回合起始数，供有界成本读取 |
| `path_tool_call_count` | `integer` | `NOT NULL` | 物化路径聚合：从 ROOT 到本 Entry（含本 Entry）的 ASSISTANT 消息工具调用数，供有界成本读取 |
| `sequence` | `bigint` | `NOT NULL`，自增标识（identity） | 数据库分配的追加序号：同一 Session 内严格递增且父先于子，只用于创建序读取与 keyset 分页 |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | Entry 创建时间（毫秒精度，不承担排序） |

按 `kind` 读 `payload`（取值见 `ck_harness_entry_kind`）：

- **会话与设置**：`ROOT` 是根，`SYSTEM` 和 `SETTINGS` 保存系统上下文与设置。
- **模型回合**：`TURN_START` 保存执行设置，`TURN_END` 结束回合。`MODEL_ATTEMPT_FAILURE` 记录尝试失败，区别于 `ASSISTANT_ERROR`、`ASSISTANT_ABORTED`。
- **消息**：`MESSAGE` 保存文本、思考、工具调用或结果。`CUSTOM_MESSAGE` 只含 `message`（USER 角色的 `AgentMessage`）。
- **压缩**：`COMPACTION_START` 保存 mode、trigger、cut 和子执行，`COMPACTION_END` 保存 compactionStartEntryId、outcome、continueModel、reason。两者之间可有 `COMPACTION` 摘要；压缩协调不是模型回合。原生压缩另记为 `NATIVE_COMPACTION`。
- **本地执行**：`NATIVE_LAUNCH` 保存 settings、ownerThreadId 和 USER input；`NATIVE_TERMINAL` 保存 ownerThreadId、status、终止 error 和 unansweredInput。两者都不是模型回合。
- **停止和通知**：`STOP` 只保存原因（USER_STOP 或 ACCESS_REVOKED）和 ownerThreadId，不开启或关闭回合。`NOTIFICATION` 只存结构化结果：JOB_RESULT 含 job 对象，JOB_WAIT_REMINDER 含 waitReminder 快照。

`TURN_START`、`COMPACTION_START`、`NATIVE_LAUNCH` 和 `NATIVE_TERMINAL` 的 `identity` 非空时只保存 `harness_control_authorization.control_id` 的字符串，不内嵌平台授权身份、提示词、模型配置或工具定义。

#### `harness_thread`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `id` | `bigint` | PK，`NOT NULL`，正数 | Thread 的全局唯一 ID |
| `session_id` | `bigint` | `NOT NULL`，FK `harness_session`，正数 | 所属 Session（创建后不可变） |
| `parent_thread_id` | `bigint` | 可空，FK `harness_thread`，正数 | 不可变父 Thread ID（无父/根 Thread 为 null，禁止指向自身） |
| `head_entry_id` | `bigint` | `NOT NULL`，复合 FK `harness_entry`，正数 | 当前 head Entry（必须存在且属于 thread.session_id 的 Session） |
| `request_hash` | `char(64)` | 可空，仅 USER 非空 | USER Thread 初始创建请求的 64 位小写 SHA-256 身份键（创建后不可变，不对产品 DTO 暴露）；非 USER 为 null |
| `name` | `varchar(256)` | `NOT NULL` | Thread 显示名称：应用保证非空、单行且至多 256 个 Unicode 码点，并由应用生成默认名或手动重命名（check 只防御空白串） |
| `root_thread_id` | `bigint` | `NOT NULL`，FK `harness_thread`，正数 | 不可变执行根 ID（根 Thread 指向自身），供树锁与整树读取 |
| `yolo_enabled_by_user_id` | `bigint` | 可空，FK `user_account`，正数 | 启用执行根 YOLO 的用户 ID；null 表示关闭，子 Thread 恒为 null，有效值取自执行根 |
| `kind` | `varchar(24)` | `NOT NULL` | 不可变 Thread 用途：USER / SUBAGENT / COMPACTION |
| `max_output_tokens` | `integer` | 仅 COMPACTION 非空，其余 kind 为 NULL | 不可变输出 token 上限；仅 COMPACTION Thread 非空且大于 0，其余 kind 必须为 null |
| `execution_control` | `varchar(16)` | `NOT NULL` | 持久执行控制状态（RUNNABLE/STOPPED） |
| `input_through_sequence` | `bigint` | `NOT NULL`，默认 `0` | 已被普通 INPUT 接纳或确定性拒绝的输入序号水位（>= 0，初值 0，< next_command_sequence） |
| `next_command_sequence` | `bigint` | `NOT NULL` | 下一条 Command 的 sequence（从 1 递增） |
| `version` | `bigint` | `NOT NULL` | 并发控制版本：任何对外字段变化必须 +1 |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | Thread 创建时间（毫秒精度） |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | Thread 最后更新时间（毫秒精度） |

`request_hash` 仅 `USER` Thread 非空且等于 64 位小写十六进制创建指纹；`COMPACTION` Thread 的 `max_output_tokens` 非空且大于 0，其余 kind 为 `NULL`，自动压缩仅对非 `COMPACTION` Thread 允许。

#### `workspace_checkpoint`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `session_id` | `bigint` | `NOT NULL`，复合 FK `harness_entry`、`harness_thread`，正数 | 所属 Harness Session |
| `turn_end_entry_id` | `bigint` | PK，复合 FK `harness_entry`，正数 | 对应真实公开 Turn 的 TURN_END Entry |
| `thread_id` | `bigint` | `NOT NULL`，复合 FK `harness_thread`，正数 | 拥有该托管工作目录的公开根 Thread，用于捕获期间围栏同工作区新 Turn |
| `environment_id` | `bigint` | 可空，正数 | 无外键：捕获时托管工作区所在 Environment ID；无放置 SPI 时可能为空 |
| `daemon_instance_id` | `uuid` | 可空 | 无外键：回合闭合事务冻结的 READY Daemon 实例 ID；待捕获时非空，执行前复核未换路由 |
| `commit_id` | `varchar(64)` | 可空，40 或 64 位小写十六进制 | 无外键：HostWorkspace.snapshot 以 turn_end_entry_id 幂等返回的 Git commit ID；未成功捕获时为 null |
| `unavailable_reason` | `varchar(64)` | 可空，非空时不得为空白 | 无可靠检查点的稳定原因码；与 commit_id 互斥，二者皆空表示待捕获 |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 检查点登记时间（毫秒精度） |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 捕获结果或不可用原因落库时间（毫秒精度） |

同一分支最多有一个待保存的检查点。关闭回合的事务登记检查点并请求 `WS_CHECKPOINT`，宿主机在事务外保存文件。下一回合须等检查点写入版本或失败原因后才能开始。后台工具或子任务仍可能写文件时，直接记录不可用原因，不用稍后的文件冒充回合结束时的版本。

#### `harness_control_authorization`

同一控制目标可以跨多个回合。冻结记录只证明当时的归属，不代表现在仍有权限。接纳后即使已应用命令清空了正文，历史仍可按控制目标核对原操作者。

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `control_id` | `bigint` | PK，正数 | 无外键：现有控制目标 ID（Java TurnIdentity.controlId），作为控制授权快照主键一次性创建后不可变 |
| `session_id` | `bigint` | `NOT NULL`，复合 FK `harness_thread`，正数 | 锚定原 Thread 所属 Session ID（与 thread_id 组成到 harness_thread(session_id,id) 的延迟外键，ON DELETE CASCADE） |
| `thread_id` | `bigint` | 可空，复合 FK `harness_thread` | 执行锚点，同根压缩子线程可复用，原分支删除转为历史记录时清空 |
| `history_thread_id` | `bigint` | 与 `thread_id` 恰有一列非空 | 无外键：已删除的原分支 ID，仅在同会话不可变历史中解析原作者 |
| `updated_at` | `timestamptz(3)` | 非空，默认当前时间 | 快照创建或转为只读历史的时间 |
| `actor_id` | `bigint` | `NOT NULL`，FK `user_account`，正数 | 冻结的发起操作人账号 ID（外键引用 user_account），历史归属不随账号状态或 Thread 当前用户改写 |
| `space_id` | `bigint` | `NOT NULL`，正数 | 无外键：冻结的空间 ID；不随 Thread 当前空间配置改写 |
| `agent_id` | `bigint` | `NOT NULL`，正数 | 无外键：冻结的执行 Agent ID；资产可物理删除，不以强外键阻塞资产清理 |
| `agent_owner_id` | `bigint` | `NOT NULL`，FK `user_account`，正数 | 冻结的 Agent 所有者账号 ID（外键引用 user_account） |
| `driver_id` | `text` | `NOT NULL`，非空白 | 无外键：冻结的 Driver 标识，非外部表引用 |
| `environment_id` | `bigint` | 可空，正数 | 无外键：冻结的有效目标 Environment ID；环境可删除或软删，由撤销校验而非外键拦截 |
| `environment_owner_id` | `bigint` | 可空，FK `user_account`，正数 | 冻结的环境所有者账号 ID（外键引用 user_account）；与 environment_id 同时为空或同时非空 |
| `cwd` | `text` | 可空 | 冻结的有效工作目录；placement 三项同时为空或同时非空 |
| `delegation_path` | `bigint[]` | `NOT NULL` | 从根 Agent 到父 Agent 的不可变委派链 BIGINT 数组（不含当前执行 Agent） |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 控制授权快照写入时间（毫秒精度，创建后不可变） |

#### `harness_thread_command`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `thread_id` | `bigint` | 复合 PK，FK `harness_thread`，正数 | 所属 Thread |
| `sequence` | `bigint` | 复合 PK，正数 | Thread 内单调递增序号（与身份一起构成主键） |
| `kind` | `varchar(32)` | `NOT NULL` | Command payload 类型 |
| `submitted_by_user_id` | `bigint` | 可空，FK `user_account`，正数 | 用户提交者；纯内部命令可以为空 |
| `payload` | `jsonb` | 可空 | 排队中或已取消时为 JSON 对象，已应用时必须为空；identity 字段只保存 harness_control_authorization.control_id 引用字符串 |
| `key_kind` | `varchar(24)` | `NOT NULL`，默认 `'EXTERNAL'`；另允许 `SUBAGENT_INPUT`、`JOB_RESULT`、`SCHEDULE` | 由服务端确定的幂等用途，外部请求不能指定内部用途 |
| `idempotency_key` | `uuid` | `NOT NULL`，`(thread_id, key_kind, idempotency_key)` 唯一 | 同一 Thread 相同用途内唯一的幂等请求键 |
| `request_hash` | `char(64)` | `NOT NULL` | 客户端 raw 命令（含 ordered contents 与 uploadId）的 canonical SHA-256（64 小写 hex）；同 idempotencyKey 重放必须精确匹配 |
| `applied_entry_id` | `bigint` | 可空，FK `harness_entry`，正数 | APPLIED 时应用的 Entry；与 cancelled_at 互斥 |
| `stop_request_id` | `uuid` | 可空 | 无外键：Stop 请求身份无独立数据表；CANCELLED 时取消它的 Stop stopRequestId（queued-only receipt 幂等键）；与 cancelled_at 成对 |
| `cancelled_at` | `timestamptz(3)` | 可空 | CANCELLED 时间 |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | Command 创建时间（毫秒精度） |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 记录最后更新时间（毫秒精度） |

#### `harness_tool_invocation`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `id` | `bigint` | PK，`NOT NULL`，正数 | ToolInvocation 的全局唯一 ID |
| `thread_id` | `bigint` | `NOT NULL`，FK `harness_thread`，正数 | 公共归属 ThreadId；执行前按当前 Agent 重新核对工具与子 Agent 权限，调用绑定记录当次调用事实，不依赖 ModelInvocation |
| `turn_start_entry_id` | `bigint` | `NOT NULL`，FK `harness_entry`，正数 | 公共归属 TurnStart；必须属于 thread_id 且是 assistant_entry_id 所在分支的 open turn |
| `assistant_entry_id` | `bigint` | `NOT NULL`，FK `harness_entry`，正数 | 携带对应 ToolCall 的 Assistant MESSAGE Entry，必须位于同一 Thread/Session 与 Turn 分支 |
| `task_child_thread_id` | `bigint` | 可空，`CHECK (task_child_thread_id > 0 and task_child_thread_id not in (id, thread_id))` | 无外键：新建子任务前预留的目标分支号，重放保持不变，其他调用为空 |
| `call_index` | `integer` | `NOT NULL` | assistant 消息内 tool call 的下标（从 0 递增） |
| `call` | `jsonb` | `NOT NULL` | 冻结的 ToolCall（JSON object） |
| `binding` | `jsonb` | 可空 | 冻结的 tool binding（JSON object，仅在 immediate FAILED attempt=0 槽位可空） |
| `status` | `varchar(32)` | `NOT NULL` | 生命周期状态（含 WAITING_APPROVAL 与 WAITING_INPUT） |
| `attempt` | `integer` | `NOT NULL` | 已确认的 start 尝试次数（从 0 递增） |
| `approval` | `jsonb` | 可空 | 审批记录（JSON object，可空） |
| `result` | `jsonb` | 可空 | terminal 成功结果（JSON object，与 error 互斥） |
| `error` | `jsonb` | 可空 | terminal 失败错误（JSON object，与 result 互斥） |
| `input_receipt` | `jsonb` | 可空 | 交互回执（JSON object，可空）：submissionId/actorId/acceptedAt 的存在与终态关联由应用维护 |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 创建时间（毫秒精度） |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 最后更新时间（毫秒精度） |

#### `harness_job_wait`

不是 Thread 状态。每个线程至多一行，记录进入等待的回合和控制身份；处理完提醒或关闭提醒时仍保留该标记，避免同一回合因重放重复预约。处理 `JOB_WAIT` 时须复核当前仍是同一等待回合，并且仍有运行中的任务，才提交提醒。

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `thread_id` | `bigint` | PK，`NOT NULL`，FK `harness_thread`，`ON DELETE CASCADE`，正数 | 预约属主线程 |
| `turn_start_entry_id` | `bigint` | `NOT NULL`，正数 | 无外键：进入等待时该线程刚关闭的回合入口，历史可被重写 |
| `control_id` | `bigint` | `NOT NULL`，正数 | 无外键：进入等待时冻结的执行身份，仅用于与当前回合比较 |
| `started_at` | `timestamptz(3)` | `NOT NULL` | 实际进入等待的时间 |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认 `current_timestamp` | 首条预约记录创建时间 |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认 `current_timestamp` | 预约记录最近更新时间 |

#### `harness_thread_join`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `invocation_id` | `bigint` | PK，正数 | 无外键：子代理工具调用或压缩分支的发起身份 ID；Join 的全局唯一 ID（主键） |
| `parent_thread_id` | `bigint` | `NOT NULL`，FK `harness_thread`，复合 FK `harness_thread_command`，正数 | 父 Thread ID |
| `child_thread_id` | `bigint` | `NOT NULL`，FK `harness_thread`，复合 FK `harness_thread_command`，正数 | 目标子 Thread ID |
| `source_command_sequence` | `bigint` | `NOT NULL`，复合 FK `harness_thread_command`，正数 | 子 Thread 接受源 prompt 的 command sequence |
| `title` | `varchar(200)` | `NOT NULL`，`CHECK (btrim(title) <> '')` | 任务标题：规范化空白后非空，至多 200 字符 |
| `tool_call_id` | `varchar(256)` | 可空 | 无外键：模型生成的外部工具调用 ID，非工具发起时为空 |
| `delivery` | `varchar(32)` | `NOT NULL` | 结算后的交付方式：NOTIFY_PARENT 投递父通知；SETTLE_OWNER_TURN 冻结结果并唤醒父 Thread 的开放 Turn owner |
| `terminal_entry_id` | `bigint` | 可空，FK `harness_entry`，正数 | 冻结的 terminal Entry ID（可空，非空表示 matched） |
| `final_answer_entry_id` | `bigint` | 可空，FK `harness_entry`，正数 | 可空的最终回答 Entry ID（仅 terminal_entry_id 非空时可非空） |
| `delivery_command_sequence` | `bigint` | 可空，复合 FK `harness_thread_command` | 向父 Thread 投递结果 NOTIFICATION 的 command sequence（非空必须已 matched） |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 创建时间（毫秒精度） |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 最后更新时间（毫秒精度） |

`harness_thread_join` 不保存请求指纹：子代理重放按 `invocation_id` 或子 Thread 命令幂等键判定。

#### `harness_thread_stop_receipt`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `thread_id` | `bigint` | 复合 PK，FK `harness_thread`，正数 | 所属 Thread |
| `stop_request_id` | `uuid` | 复合 PK | 无外键：Stop 请求身份无独立数据表；本次 Stop 在该 Thread 上的请求 ID；目标 Thread 的回执与 root_stop_request_id 相等 |
| `root_thread_id` | `bigint` | `NOT NULL`，FK `harness_thread`，正数 | 本次 Stop 的目标 Thread，即停止子树的根 |
| `root_stop_request_id` | `uuid` | `NOT NULL` | 无外键：Stop 请求身份无独立数据表；本次 Stop 在目标 Thread 上收到的请求 ID |
| `stop_boundary_entry_id` | `bigint` | 可空，FK `harness_entry`，非空唯一，正数 | 本次 Stop 的停止边界 Entry：纯控制停止为 STOP Entry，在途 Turn 收尾为 STOPPED TURN_END；无自有边界时可空 |
| `cancel_reason` | `varchar(16)` | `NOT NULL` | 该节点停止请求来源：USER、MODEL、OWNER_STOPPED、ACCESS_REVOKED；级联与撤权结果不唤醒 |
| `actor_id` | `bigint` | 可空，正数 | 无外键：由调用方提供的停止主体，仅用于显式停止请求的重放校验 |
| `control_id` | `bigint` | 可空，正数 | 无外键：停止目标可在控制授权持久化前取消；与 actor_id 成对保存原控制 ID |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 回执创建时间（毫秒精度） |

#### `harness_shell_job`

后台 shell 的请求、状态、首次取消意图与有界结果；运行中取消投影为 STOPPING，不另存停止状态。登记时在 Thread 锁内精确限制每线程 16 个 READY/RUNNING；每环境 32 个使用无锁行计数，允许并发登记短暂超额。两个限制统一定义于 `ShellJobLimits`。

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `id` | `bigint` | PK，`NOT NULL`，正数 | 任务身份；无外键：预分配的后台 shell 调用身份，也是退出记录身份 |
| `thread_id` | `bigint` | `NOT NULL`，FK `harness_thread`，正数 | 所属 Thread |
| `turn_start_entry_id` | `bigint` | `NOT NULL`，FK `harness_entry`，正数 | 发起回合的 TURN_START Entry |
| `environment_id` | `bigint` | `NOT NULL`，FK `environment`，正数 | 冻结的执行环境 |
| `tool_call_id` | `varchar(256)` | 可空 | 无外键：上游模型生成的工具调用身份 |
| `title` | `varchar(200)` | `NOT NULL` | 后台 shell 标题 |
| `request` | `jsonb` | `NOT NULL` | 冻结的执行请求 |
| `status` | `varchar(16)` | `NOT NULL` | 任务状态：READY、RUNNING、SUCCEEDED、FAILED、TIMED_OUT、CANCELLED、UNKNOWN |
| `cancel_reason` | `varchar(16)` | 可空 | 首次取消原因：USER、MODEL、OWNER_STOPPED、ACCESS_REVOKED |
| `result` | `jsonb` | 可空 | 有界执行结果 |
| `delivery_command_sequence` | `bigint` | 可空 | 结果交付的命令序号 |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 登记时间 |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 最近修改时间 |
| `started_at` | `timestamptz(3)` | 可空 | 执行开始时间 |
| `ended_at` | `timestamptz(3)` | 可空 | 首次终态时间 |
| `deadline_at` | `timestamptz(3)` | `NOT NULL` | 登记时冻结的截止时间；包含等待启动与运行时间 |

后台 shell 通过 `JOB` Work 执行，Job ID 与 Daemon invocation ID、JOB 退出记录 ID 相同。READY 仅在未取消且期限未到时转 RUNNING；只有 Transport 明确保证首次调用未发送，才允许 RUNNING 回到 READY，保留 deadline 与取消意图。其余 RUNNING 恢复只挂接原调用，不重放命令。

终态结果使用现有工具结果 JSON，保留 `process.exec` 的输出与 details，编码后不超过 1 MiB。终态先落库；`delivery_command_sequence` 为空表示待交付。终态回调与任务更新、Work 完成同事务，向所属线程写入恰好一条 `JOB_RESULT` 通知命令：RUNNABLE 线程唤醒推进，STOPPED 线程直接固化历史。回执已投递且退出已确认后删除任务行，否则由退出确认事务删除。取消意图不代表进程已经退出；超过 deadline 加 1 分钟仍无真实终态时记 UNKNOWN，保留未确认退出事实。

未结束行的部分索引 `idx_harness_shell_job_deadline(deadline_at, id)` 支持环境无关的批量超期清扫。候选排除有效 Work 租约，逐项事务按 Thread → ShellJob → Work 加锁后再次核对。deadline 加 2 分钟后，无有效租约的 READY 记 TIMED_OUT、RUNNING 记 UNKNOWN，并删除 Work；READY 取消在原事务内立即记 CANCELLED。READY 的未确认退出事实确认为 NOT_STARTED，RUNNING 不推断物理退出。三条终态入口共用同一事务内回调。

#### `harness_execution_exit`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `execution_id` | `bigint` | PK，`NOT NULL`，正数 | 无外键：执行代次无独立数据表；这一具体执行代次的不可变身份 |
| `thread_id` | `bigint` | `NOT NULL`，FK `harness_thread`，正数 | 所属 Thread；按 Thread 查询，不依赖 open turn |
| `turn_start_entry_id` | `bigint` | 可空，FK `harness_entry`，正数 | 所属 TURN_START Entry；测试或可信未归属事实可空 |
| `invocation_id` | `bigint` | `NOT NULL`，正数 | 无外键：关联多态的逻辑 Driver 或 Tool 调用 |
| `attempt` | `integer` | `NOT NULL` | 该 invocation 的具体执行代次，从 1 开始 |
| `owner_lease_token` | `uuid` | `NOT NULL` | 登记时持有的 Work lease token UUID |
| `kind` | `varchar(16)` | `NOT NULL` | DRIVER、TOOL、Local 原生执行受管范围 LOCAL_EXECUTION、后台 shell JOB 或跨环境 REMOTE |
| `parent_execution_id` | `bigint` | 可空，FK `harness_execution_exit`，正数 | REMOTE 的父执行代次；调用方验证父范围与来源 |
| `environment_id` | `bigint` | 可空，FK `environment`，正数 | Daemon 受管执行所在 Environment ID；Studio 本地执行为空 |
| `capability` | `varchar(128)` | 可空 | REMOTE 或 JOB 调用能力标识；其他执行为空 |
| `status` | `varchar(32)` | `NOT NULL` | 退出证据：未确认、Studio 退出、本地所有者退出、远端 ACK、确定未启动，或用户显式放弃（ABANDONED 不代表物理退出） |
| `confirmed_at` | `timestamptz(3)` | 可空 | 真实退出证据确认时间（毫秒精度）；未确认或放弃时为空 |
| `abandoned_at` | `timestamptz(3)` | 可空 | 用户显式放弃确认的时间（毫秒精度）；只有 ABANDONED 必填，后续真实确认保留 |
| `access_revoked_at` | `timestamptz(3)` | 可空 | 访问资格撤销标记时间（毫秒精度）；与真实退出证据正交，不改变执行状态 |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 登记时间（毫秒精度） |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 记录最后更新时间（毫秒精度） |

#### `harness_env_operation_exit`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `execution_id` | `bigint` | PK，`NOT NULL`，FK `harness_execution_exit`，正数 | 稳定操作 ID，与通用 REMOTE 退出事实共用主键 |
| `kind` | `varchar(8)` | `NOT NULL` | 受管命令 EXEC 或文件发布 COPY |
| `source_execution_id` | `bigint` | `NOT NULL`，正数，FK `harness_execution_exit`，默认提交时检查 | 发起操作的原受管执行 ID，不从父退出事实推断 |
| `request_key` | `uuid` | `NOT NULL`，与 `source_execution_id` 联合唯一 | 发起宿主生成的请求键，已接纳请求重放仅核对原操作 |
| `request_hash` | `char(64)` | `NOT NULL`，`CHECK (request_hash ~ '^[0-9a-f]{64}$')` | 规范请求内容摘要，用于拒绝同键不同参数 |
| `control_id` | `bigint` | `NOT NULL`，正数 | 无外键：源执行的控制目标 ID，跨回合保持不变，不是历史条目 ID |
| `copy_from_environment_id` | `bigint` | 可空，FK `environment`，正数 | COPY 的文件来源 Environment；EXEC 为空 |
| `receipt_environment_id` | `bigint` | `NOT NULL`，FK `environment`，正数 | 实际执行命令或发布文件的证据宿主 Environment |
| `receipt_daemon_instance_id` | `uuid` | `NOT NULL` | 无外键：Daemon 实例不存储于 PostgreSQL；受理时所绑定的 Daemon 进程实例 UUID，连接代次变化不改写 |
| `probe_until` | `timestamptz(3)` | `NOT NULL` | 目标证据的有界查询期限，不代表操作退出 |
| `next_probe_at` | `timestamptz(3)` | `NOT NULL` | 下次查询的最早时间 |
| `probe_attempt` | `integer` | `NOT NULL`，默认 `0` | 有上限的查询退避级别 |
| `outcome` | `varchar(32)` | 可空 | 能证实的终态；证据未取得时为空 |
| `exit_code` | `bigint` | 可空 | 存在时仅为原生进程真实退出码，无符号 32 位 |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 记录创建时间（毫秒精度） |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 记录最后更新时间（毫秒精度） |

删除已结束的分支时，来源执行和远端执行的退出记录会一起删除。远端退出记录按 `execution_id` 级联删除操作记录；`source_execution_id` 在事务提交时校验，避免依赖两行的删除顺序。如果仍有操作引用该来源，事务不能提交。

#### `realtime_subscription`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `thread_id` | `bigint` | 复合 PK，`NOT NULL`，FK `harness_thread`，正数 | 被订阅的 Thread ID（复合 PK 前缀，FK cascade） |
| `cluster_node_id` | `uuid` | 复合 PK，`NOT NULL` | 无外键：读取时连接 cluster_node 校验节点租约；订阅方节点 ID |
| `lease_until` | `timestamptz(3)` | `NOT NULL` | 订阅租约到期时间（毫秒精度），每次节点心跳顺延一个节点租约时长 |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 创建时间（毫秒精度） |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 最后更新时间（毫秒精度），应用侧维护 |

### L3 Driver 私有表（5 表）

#### `builtin_model_invocation`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `id` | `bigint` | PK，`NOT NULL`，正数 | ModelInvocation 的全局唯一 ID |
| `thread_id` | `bigint` | `NOT NULL`，FK `harness_thread`，正数 | 所属 Thread |
| `turn_start_entry_id` | `bigint` | `NOT NULL`，FK `harness_entry`，正数 | 本次 turn 的 TURN_START Entry |
| `request_head_entry_id` | `bigint` | `NOT NULL`，FK `harness_entry`，正数 | 创建时的 Thread head（request 头 Entry CAS 快照） |
| `request_spec` | `jsonb` | `NOT NULL` | 本次模型调用的不可变请求规格（JSON object），按调用时当前 Agent 规划，重试沿用；系统指令由 systemSections 按自然键顺序推导 |
| `status` | `varchar(16)` | `NOT NULL` | 生命周期状态 |
| `attempt` | `integer` | `NOT NULL` | 已持久化 RUNNING 的执行次数（从 0 递增，先于请求发出） |
| `stream_checkpoint` | `jsonb` | 可空 | RUNNING 流式断点（JSON object，可空） |
| `result` | `jsonb` | 可空 | terminal 成功结果（ProviderResponse JSON object，usage 仅保留规范化 token 事实，与 error 互斥） |
| `error` | `jsonb` | 可空 | terminal 失败错误（JSON object，与 result 互斥） |
| `result_entry_id` | `bigint` | 可空，FK `harness_entry`，正数 | 结果 Entry（Assistant、AssistantError、AssistantAborted、COMPACTION），全局唯一 |
| `failed_attempts` | `jsonb` | `NOT NULL` | 由 retry policy 驱动的 append-only TRANSIENT 失败 attempt 历史（JSON array） |
| `group_progress` | `jsonb` | 可空 | Model Group 当前成员游标与该成员普通重试计数（JSON object，仅 memberIndex 与 memberAttempts，单 Model 为 null） |
| `requested_at` | `timestamptz(3)` | 可空 | 当前已确认 Provider 调用的发起时间；成功历史 metadata 记录实际请求时刻 |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 创建时间（毫秒精度） |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 最后更新时间（毫秒精度） |

#### `local_thread_binding`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `thread_id` | `bigint` | PK，FK `harness_thread`，正数 | 关联执行线程 ID |
| `session_id` | `bigint` | `NOT NULL`，复合 FK `harness_thread`、`harness_entry`，正数 | 所属会话 ID |
| `actor_user_id` | `bigint` | `NOT NULL`，FK `user_account`，正数 | 复用指纹：执行身份账号 ID |
| `agent_id` | `bigint` | `NOT NULL`，FK `agent`，正数 | 复用指纹：Agent ID |
| `environment_id` | `bigint` | `NOT NULL`，FK `environment`，正数 | 复用指纹：目标环境 ID |
| `cwd` | `text` | `NOT NULL` | 复用指纹：绝对工作目录 |
| `preparation` | `jsonb` | `NOT NULL` | 准入准备结果：运行时设置（含 Runtime 类型）、版本、能力、平台提示词与技能提示词 |
| `config_hash` | `char(64)` | `NOT NULL` | 复用指纹：准入准备结果与执行选择的规范摘要 |
| `last_head_entry_id` | `bigint` | 可空，复合 FK `harness_entry`，正数 | 上一轮结束时的历史头节点 ID；与 native_session_id 同时为空或同时非空 |
| `native_session_id` | `text` | 可空 | 无外键：原生运行时或路由身份不存储于数据库；宿主机原生 CLI 会话 ID（仅作复用指纹，不授权限）；与 last_head_entry_id 同时为空或同时非空 |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 创建时间 |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 最近更新时间 |

#### `local_execution`

`event_cursor` 与 `stream_epoch` 必须同时为空或同时有值，游标非负。

步骤动作在调用方事务中追加历史，整批仅更新一次线程 head 与版本。本地追加输入命令的 applied 条目引用写入这些用户消息的 TURN_START；未得到模型答复就结束时引用保留该输入的 NATIVE_TERMINAL。任务回执只写 NOTIFICATION，不创建命令或请求 Work。运行结束或停止且确认退出或未启动后，在同一事务中删除执行记录和对应的 `LOCAL_EXECUTION` 工作。

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `id` | `bigint` | PK，`NOT NULL`，正数 | Local 原生执行（原生进程运行）唯一标识与 runId，不是逻辑 TurnIdentity.controlId |
| `session_id` | `bigint` | `NOT NULL`，复合 FK `harness_thread`、`harness_entry`，正数 | 所属会话 ID |
| `thread_id` | `bigint` | `NOT NULL`，FK `harness_thread`，正数 | 所属线程 ID |
| `launch_entry_id` | `bigint` | `NOT NULL`，复合 FK `harness_entry`，正数 | 启动原生执行时的起点 Entry ID：普通输入为 NATIVE_LAUNCH，手动原生压缩为 COMPACTION_START |
| `terminal_entry_id` | `bigint` | 可空，复合 FK `harness_entry`，正数 | 执行结算落盘的最终事实 Entry ID：TURN_END，手动原生压缩为 COMPACTION_END，未进入模型回合时为 NATIVE_TERMINAL |
| `last_turn_end_entry_id` | `bigint` | 可空，复合 FK `harness_entry`，正数 | 最近一个闭合边界的 Entry ID：TURN_END，手动原生压缩为 COMPACTION_END |
| `environment_id` | `bigint` | `NOT NULL`，FK `environment`，正数 | 目标环境 ID |
| `plan` | `jsonb` | `NOT NULL` | 不可变启动计划快照；接受时由 Server 按文本量预估，协议计划序列化后 256 KiB 上限由 Daemon 校验 |
| `journal` | `jsonb` | `NOT NULL`，默认空对象 | 可变执行日志：嵌套步骤检查点 checkpoint、交互记录与回执 |
| `daemon_instance_id` | `uuid` | 可空 | 无外键：原生运行时或路由身份不存储于数据库；冻结的 Daemon 实例 ID |
| `route_generation` | `uuid` | 可空 | 无外键：原生运行时或路由身份不存储于数据库；冻结的路由代次 ID |
| `native_session_id` | `text` | 可空 | 无外键：原生运行时或路由身份不存储于数据库；宿主机返回的原生会话 ID，检查点不重复保存 |
| `stream_epoch` | `text` | 可空 | 已提交事件流代次 |
| `event_cursor` | `bigint` | 可空 | 已提交的最新事件游标；提交后再发送 ACK，不表示宿主已收到确认 |
| `start_status` | `varchar(16)` | `NOT NULL`，默认 `'READY'` | 启动对账状态：READY → STARTING → ACCEPTED（终态由 terminal_status 记录） |
| `terminal_status` | `varchar(16)` | 可空 | 原生执行终态结论 |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 创建时间 |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 最近更新时间 |

#### `local_subagent`

保存原生子 Agent 的执行过程，仅供查看。它不是 Thread，执行记录清理后仍保留，随 Thread 删除。`status = RUNNING` 时 `ended_at` 必须为空，其他状态必须有值。

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `run_id` | `bigint` | 联合 PK，`NOT NULL`，正数 | 无外键：所属 Local 原生执行 ID，执行记录确认退出后会删除 |
| `subagent_id` | `varchar(256)` | 联合 PK，`NOT NULL` | 无外键：原生运行时或路由身份不存储于数据库；同一次执行内唯一的原生子 Agent 标识 |
| `session_id` | `bigint` | `NOT NULL`，复合 FK `harness_thread`，正数 | 所属会话 ID |
| `thread_id` | `bigint` | `NOT NULL`，复合 FK `harness_thread`，正数 | 启动它的线程 ID |
| `parent_id` | `varchar(256)` | 可空 | 无外键：上级子 Agent 标识；由主 Agent 启动时为空，上级没有可展示内容时可能没有对应行 |
| `tool_call_id` | `varchar(256)` | 可空 | 无外键：启动它的原生工具调用 ID；运行时未提供时为空 |
| `title` | `varchar(200)` | 可空 | 任务标题 |
| `status` | `varchar(16)` | `NOT NULL` | 原生报告的状态；执行结束时仍未报告结束的记为 UNKNOWN |
| `incomplete` | `boolean` | `NOT NULL`，默认 false | 是否有内容因大小限制或积压而未保存 |
| `ended_at` | `timestamptz(3)` | 可空 | 收到结束状态的时间 |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 首次收到内容的时间 |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 最近更新时间 |

#### `local_subagent_item`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `run_id` | `bigint` | 联合 PK，复合 FK `local_subagent`，正数 | 所属 Local 原生执行 ID |
| `subagent_id` | `varchar(256)` | 联合 PK，复合 FK `local_subagent` | 所属子 Agent 标识 |
| `item_index` | `integer` | 联合 PK，非负 | 出现顺序；工具状态变化时更新同一行 |
| `revision` | `bigint` | `NOT NULL`，大于 0 | 最近写入该行的事件游标，用于增量读取 |
| `kind` | `varchar(16)` | `NOT NULL` | 内容类型：文字、思考、工具 |
| `content` | `jsonb` | `NOT NULL`，JSON object | 文字与思考为 text；工具为调用参数、结果与截断信息 |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 首次保存的时间 |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 最近更新时间 |

### L2 临时上传（2 表）

#### `temp_upload`

`id` 是数字回执号，`managed_entry_id` 是宿主在环境内管理的 UUID 句柄，与 `environment_id` 组成唯一键。消费记录的会话、分支与时间同时写入；原上传目标不变。目标和消费归属各以 `(session_id, thread_id)` 关联分支并级联删除回执，消费外键延迟到提交时校验。

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `id` | `bigint` | PK，`NOT NULL`，正数 | Server 分配的上传回执号 |
| `managed_entry_id` | `uuid` | `NOT NULL` | 无外键：宿主卡片内的原始临时文件句柄 |
| `owner_user_id` | `bigint` | `NOT NULL`，FK `user_account`，正数 | 上传者账号 ID |
| `space_id` | `bigint` | `NOT NULL`，正数 | 无外键：空间由应用存储，经空间 SPI 校验 |
| `target_session_id` | `bigint` | 可空，复合 FK `harness_thread`，正数 | 原始目标公开根 Thread 所属 Session ID，与 target_thread_id 成对存在；创建预绑定时为空 |
| `target_thread_id` | `bigint` | 可空，复合 FK `harness_thread`，正数 | 原始目标公开根 Thread ID（应用经 ThreadWorkspaces 核对），目标移除时级联清理回执但不动已归档引用 |
| `creation_key_hash` | `char(64)` | 可空 | 新建或分支创建幂等键与账号及空间绑定的 SHA-256 摘要；既有目标上传时为空 |
| `consumed_session_id` | `bigint` | 可空，复合 FK `harness_thread`，`ON DELETE CASCADE`，正数 | 消费该回执的 Harness 会话归属 ID，未消费时为空，不反推原始上传目标 |
| `consumed_thread_id` | `bigint` | 可空，复合 FK `harness_thread`，`ON DELETE CASCADE`，正数 | 接受该回执的实际公开根 Thread ID，用于核对首次归档的冻结目录；未消费时为空 |
| `environment_id` | `bigint` | `NOT NULL`，FK `environment`，正数 | 宿主文件所在环境 ID |
| `cwd` | `text` | `NOT NULL` | 上传时的工作目录 |
| `filename` | `varchar(512)` | `NOT NULL` | 宿主文件名 |
| `declared_media_type` | `varchar(256)` | `NOT NULL` | 上传方声明的媒体类型，宿主不探测文件格式 |
| `size_bytes` | `bigint` | `NOT NULL` | 宿主已校验的文件字节数 |
| `sha256` | `char(64)` | `NOT NULL` | 宿主已校验的文件 SHA-256 小写十六进制摘要 |
| `expires_at` | `timestamptz(3)` | `NOT NULL` | 宿主文件过期时间 |
| `consumed_at` | `timestamptz(3)` | 可空 | 发送接受时间，未消费时为空 |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 创建时间 |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 最后更新时间 |

#### `temp_upload_archive`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `session_id` | `bigint` | 复合 PK，`NOT NULL`，复合 FK `session_blob_ref`，正数 | 所属会话 ID |
| `temp_upload_id` | `bigint` | 复合 PK，`NOT NULL`，正数 | 无外键：历史上传标识，存档在回执到期删除后保留 |
| `blob_id` | `bigint` | `NOT NULL`，复合 FK `session_blob_ref`，正数 | 归档落盘后的正式 Blob ID |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 创建时间 |

## 参考文档

- [Schema](../schema.md)：PostgreSQL 17 唯一初始化基线、全库写权归属总账与全局建表约定

---

上级：[Platform](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
