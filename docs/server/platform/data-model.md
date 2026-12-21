# Platform 数据模型

Platform 独占 PostgreSQL 中的 **34 张业务表**（完整 DDL 定义在唯一基线 [`V1__schema.sql`](../../../server/schema/src/main/resources/db/migration/V1__schema.sql)，由自动化架构门禁按表归属强制校验模块写权限，列清单受 `check.mjs` 自动核对）。

## 持久化表分层总览

```mermaid
---
title: Platform L2 与 L1 持久化表（21 表）
---
block-beta
  columns 1

  block:acct["L2 · 账号认证（2 表）"]
    columns 2
    U["studio_user"]:::info
    LS["login_session"]:::info
  end

  SS["L2 · 系统设置（1 表）：system_setting"]:::info

  block:cat["L2 · 个人目录（6 表）"]
    columns 3
    C1["provider"]
    C2["model"]
    C3["model_group_member"]
    C4["model_group_cooldown"]
    C5["agent"]
    C6["agent_subagent"]
  end

  block:env["L2 · 受管环境（2 表）"]
    columns 2
    E1["environment"]
    E2["environment_connection"]
  end

  block:plg["L2 · 插件宿主（3 表）"]
    columns 3
    P1["plugin_configuration"]
    P2["plugin_credential"]
    P3["plugin_auth_attempt"]
  end

  block:store["L2 · 对象存储（6 表）"]
    columns 2
    S1["storage_blob"]
    S2["storage_upload"]
    S3["storage_image_model_view"]
    S4["storage_object_cleanup"]
    S5["session_blob_ref"]
    S6["session_temp_archive"]
  end

  Clus["L1 · 集群节点租约（1 表）：cluster_node"]:::ok
```

```mermaid
---
title: 执行表
---
block-beta
  columns 1

  block:hcore["L3 · Harness 执行适配（10 表）"]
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
    H10["realtime_subscription"]
  end

  block:hdrv["L3 · Driver 私有（3 表）"]
    columns 2
    D1["builtin_model_invocation"]
    D2["local_thread_binding"]
    D3["local_turn_execution"]
  end
```

## 表清单与关键约束

| 分层与归属域 | 表清单 | 关键约束与索引要点 |
| --- | --- | --- |
| **L2 账号**（2） | `studio_user`、`login_session` | 用户名归一化唯一；会话表只存 token SHA-256 摘要与过期时间；停用写 `disabled_at` |
| **L2 设置**（1） | `system_setting` | 单行全局配置，版本号 CAS；`mux_static_key` 32 字节 X25519 私钥仅内部读写 |
| **L2 目录**（6） | `provider`、`model`、`model_group_member`、`model_group_cooldown`、`agent`、`agent_subagent` | 除冷却行外均带非空 `owner_user_id`，复合外键限制同所有者关联；冷却行通过 `(group_model_id, member_model_id, variant)` 引用成员，删除成员时级联删除冷却；生成列锁定模型组成员类型；`uk_agent_owner_name` 为部分唯一索引（`where deleted_at is null`）；子代理禁止自引用 |
| **L2 环境**（2） | `environment`、`environment_connection` | `uk_environment_owner_name` 为部分唯一索引；约束保证软删行无凭据与绑定码；连接表维护 `cluster_node_id`、`lease_token`、`daemon_instance_id`、`route_generation` 与 Noise 公钥 |
| **L2 存储**（6） | `storage_blob`、`storage_upload`、`storage_image_model_view`、`storage_object_cleanup`、`session_blob_ref`、`session_temp_archive` | 正引用 Blob 按 `(sha256, size_bytes)` 部分唯一去重；`upload_kind` 隔离 `BLOB` 与 `TEMP`；清理表按 `next_attempt_at` 安排 S3 删除 |
| **L2 插件**（3） | `plugin_configuration`、`plugin_credential`、`plugin_auth_attempt` | 主键均为 `(owner_user_id, plugin_id)`；配置与凭据各自维护独立乐观锁 `version`；凭据另含 `generation` 与刷新租约列 |
| **L1 集群**（1） | `cluster_node` | `id` 主键，仅登记合法 `https` 内部 origin 与数据库时钟 `lease_until` |
| **L3 执行适配**（10） | `harness_session`、`harness_entry`、`harness_thread`、`harness_thread_command`、`harness_tool_invocation`、`harness_thread_join`、`harness_thread_stop_receipt`、`harness_execution_exit`、`harness_env_operation_exit`、`realtime_subscription` | `harness_entry` 同 Session 父子复合外键与单 ROOT 唯一索引；专用撤权部分索引快速定位候选；两张退出表记录不可伪造的退出证据 |
| **L3 Driver 私有**（3） | `builtin_model_invocation`、`local_thread_binding`、`local_turn_execution` | 由 Builtin 与 Local 各自私有存储适配器通过注册工厂隔离表结构访问，并与公共 Harness 共享同一数据库物理事务 |

## 逐表字段结构（34 表）

### L2 账号认证（2 表）

#### `studio_user`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `id` | `uuid` | PK，`NOT NULL` | 用户账号唯一标识 |
| `username` | `varchar(32)` | `NOT NULL`，唯一 | 规范小写登录名 |
| `password_hash` | `varchar(256)` | `NOT NULL` | 加密后的口令哈希 |
| `role` | `varchar(16)` | `NOT NULL` | 系统角色：`ADMIN` 或 `USER` |
| `disabled_at` | `timestamptz(3)` | 可空 | 停用时间（非空表示停用） |
| `reenabled_at` | `timestamptz(3)` | 可空 | 最近一次从停用变为启用的时间，取数据库语句时间并截断到毫秒，仅用于判断排期触发点 |
| `authorization_epoch` | `bigint` | `NOT NULL`，非负，默认 `0` | 最近一次从启用变为停用时分配的序号。恢复、重复停用和其他资料修改均保持原值 |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 创建时间 |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 最近修改时间 |

`studio_authorization_epoch` 是账号共用的递增序列（`CACHE 1`）。持有目标账号写锁后，仅停用转换调用 `nextval`。序号允许因事务回滚出现间隔，不能重置或回退。执行准入只读序列当前值，首次分配前取 `0`。复核时只比较执行所依赖账号的序号，无关账号的停用不影响执行。

#### `login_session`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `token_hash` | `bytea` | PK，`NOT NULL` | 会话令牌 SHA-256 摘要 |
| `user_id` | `uuid` | `NOT NULL`，FK `studio_user` | 所属账号 ID |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 登录时间 |
| `expires_at` | `timestamptz(3)` | `NOT NULL` | 会话过期时刻（默认 30 天） |

### L2 系统设置（1 表）

#### `system_setting`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `id` | `bigint` | PK，`NOT NULL` | 单行固定主键（`1`） |
| `config` | `jsonb` | `NOT NULL` | 全局设置载荷（网络出站白名单、图片档位、STUN 配置等） |
| `mux_static_key` | `bytea` | 可空 | Server 32 字节 X25519 静态私钥（仅内部读写） |
| `version` | `bigint` | `NOT NULL`，默认 `0` | 乐观锁版本号（CAS） |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 创建时间 |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 最近修改时间 |

### L2 个人能力目录（6 表）

#### `provider`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `id` | `uuid` | PK，`NOT NULL` | 模型提供商唯一标识 |
| `owner_user_id` | `uuid` | `NOT NULL`，FK `studio_user` | 所有者账号 ID |
| `name` | `varchar(64)` | `NOT NULL` | 展示名称 |
| `name_key` | `text` | 生成列（NFKC 小写） | 同用户内唯一名校验键 |
| `description` | `text` | 可空 | 备注说明 |
| `provider_type` | `varchar(64)` | `NOT NULL` | 协议类型（`openai` / `openai_responses` / `anthropic` / `google`） |
| `base_url` | `varchar(512)` | 可空 | 自定义接口地址 |
| `credential` | `varchar(512)` | 可空 | API 凭据（数据库字段隔离存储，接口与日志绝不回显明文） |
| `config` | `jsonb` | `NOT NULL` | 超时、重试状态码等扩展配置 |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 创建时间 |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 最近修改时间 |
| `version` | `bigint` | `NOT NULL`，默认 `0` | 乐观锁版本号（CAS） |

#### `model`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `id` | `uuid` | PK，`NOT NULL` | 模型或模型组唯一标识 |
| `owner_user_id` | `uuid` | `NOT NULL`，FK `studio_user` | 所有者账号 ID |
| `name` | `varchar(128)` | `NOT NULL` | 展示名称 |
| `name_key` | `text` | 生成列（NFKC 小写） | 同用户内唯一名校验键 |
| `kind` | `varchar(16)` | `NOT NULL` | 类型：`MODEL`（单模型）或 `GROUP`（模型组） |
| `provider_id` | `uuid` | 可空，复合 FK 同用户 Provider | 单模型绑定的 Provider ID（组必空） |
| `model_id` | `varchar(256)` | 可空 | 上游模型 ID（组必空） |
| `description` | `text` | 可空 | 备注说明 |
| `config` | `jsonb` | 可空 | 单模型能力、上下文窗、变体与计价配置 |
| `group_config` | `jsonb` | 可空 | 模型组路由与冷却策略配置 |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 创建时间 |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 最近修改时间 |
| `version` | `bigint` | `NOT NULL`，默认 `0` | 乐观锁与模型组版本（CAS） |

#### `model_group_member`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `group_model_id` | `uuid` | 复合 PK | 所属模型组 ID |
| `position` | `integer` | 复合 PK | 组内有序优先级位置 |
| `owner_user_id` | `uuid` | `NOT NULL` | 冗余所有者 ID（复合外键锁定两端同所有者） |
| `member_model_id` | `uuid` | `NOT NULL` | 成员单模型 ID |
| `variant` | `varchar(64)` | `NOT NULL` | 选用的非空规范模型变体名（禁止空串或纯空白） |
| `group_kind` | `varchar(16)` | 生成列（恒为 `GROUP`） | 复合外键约束左端必为模型组 |
| `member_kind` | `varchar(16)` | 生成列（恒为 `MODEL`） | 复合外键约束右端必为单模型 |

#### `model_group_cooldown`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `group_model_id` | `uuid` | 复合 PK | 所属模型组 ID |
| `member_model_id` | `uuid` | 复合 PK | 触发冷却的成员单模型 ID |
| `variant` | `varchar(64)` | 复合 PK | 对应变体名 |
| `group_version` | `bigint` | `NOT NULL` | 冷却记录对应的模型组版本 |
| `cooldown_until` | `timestamptz(3)` | `NOT NULL` | 冷却截止时刻 |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 创建时间 |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 最近更新时间 |

#### `agent`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `id` | `uuid` | PK，`NOT NULL` | Agent 唯一标识 |
| `owner_user_id` | `uuid` | `NOT NULL`，FK `studio_user` | 所有者账号 ID |
| `name` | `varchar(64)` | `NOT NULL` | 展示名称 |
| `name_key` | `text` | 生成列（NFKC 小写） | 同用户活跃 Agent 唯一校验键 |
| `description` | `text` | 可空 | 简介与适用说明 |
| `driver` | `varchar(16)` | `NOT NULL` | 驱动类型：`builtin` 或 `local` |
| `default_model_id` | `uuid` | 可空 | Builtin 默认模型或模型组 ID（Local 与软删行必空） |
| `system_prompt` | `text` | 可空 | Builtin 系统提示词（Local 必空） |
| `config` | `jsonb` | `NOT NULL` | 工具集合、有序技能名称、压缩预算、Local 环境 ID、Runtime 与启动参数 |
| `deleted_at` | `timestamptz(3)` | 可空 | 软删时间（非空时释放活跃名额） |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 创建时间 |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 最近修改时间 |
| `version` | `bigint` | `NOT NULL`，默认 `0` | 乐观锁版本号（CAS） |

#### `agent_subagent`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `agent_id` | `uuid` | 复合 PK | 父 Agent ID |
| `subagent_id` | `uuid` | 复合 PK | 被委派子 Agent ID（禁止等于 `agent_id`） |
| `owner_user_id` | `uuid` | `NOT NULL` | 冗余所有者 ID（复合外键锁定两端同所有者） |

### L2 受管环境（2 表）

#### `environment`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `id` | `uuid` | PK，`NOT NULL` | Environment 的全局唯一 UUID（服务端生成，永不变更） |
| `owner_user_id` | `uuid` | `NOT NULL`，FK `studio_user` | 环境所有者的账号 UUID |
| `name` | `varchar(64)` | `NOT NULL` | Environment 显示名（非空、无首尾空白、不含斜杠、不超过 64 字符） |
| `name_key` | `text` | 生成列 | 名称经 NFKC 规范化、去首尾空白并转为小写的唯一键 |
| `description` | `varchar(512)` | 可空 | 卡片备注（最多 512 字符），保存后立即影响展示和提示词，不依赖 Daemon READY |
| `relay_only` | `boolean` | `NOT NULL`，默认 `false` | 仅 Environment 所有者允许 P2P 连接；其他用户只能通过 relay |
| `registration_token_hash` | `char(64)` | 可空 | Daemon 握手准入注册凭证的 SHA-256（小写十六进制）；明文只在创建、轮换与安装脚本中出现一次，不落库 |
| `config` | `jsonb` | `NOT NULL` | 该卡片的完整 Daemon 配置（JSON object）；Studio 数据库是唯一权威 |
| `bind_code_hash` | `char(64)` | 可空 | 一次性绑定 code 的 SHA-256；与 bind_code_expires_at 成对出现，兑换或配置变更后清空 |
| `bind_code_expires_at` | `timestamptz(3)` | 可空 | 绑定 code 的数据库时间失效点（有效期 30 分钟） |
| `deleted_at` | `timestamptz(3)` | 可空 | 软删除时间；为空表示活跃卡片，非空时仅保留历史会话与存储外键引用并释放名称唯一约束 |
| `version` | `bigint` | `NOT NULL`，默认 `0` | CAS 乐观锁版本：非负，从 0 开始，每次显式更新 +1；同时是完整配置快照版本 |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 创建时间（毫秒精度） |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 最后更新时间（毫秒精度），应用侧维护 |

#### `environment_connection`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `environment_id` | `uuid` | PK，`NOT NULL` | Environment 的全局唯一 UUID（PK，FK cascade） |
| `cluster_node_id` | `uuid` | `NOT NULL` | 无外键：租约持有者通过节点租约连接校验；当前持有该连接路由的 App 节点实例 UUID |
| `lease_token` | `uuid` | `NOT NULL` | 当前路由租约代币 UUID（每次接管/重绑生成新 token，fence 旧持有者） |
| `daemon_instance_id` | `uuid` | `NOT NULL` | 无外键：Daemon 进程不存储于 PostgreSQL；Daemon 进程实例 UUID（重启更换） |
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

### L2 对象存储与会话引用（6 表）

#### `storage_blob`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `id` | `uuid` | PK，`NOT NULL` | 正式不可变 Blob 标识（同时作 S3 对象键基础） |
| `sha256` | `char(64)` | `NOT NULL` | 内容 SHA-256 摘要 |
| `size_bytes` | `bigint` | `NOT NULL` | 字节大小 |
| `media_type` | `varchar(256)` | `NOT NULL` | 媒体探针确认后的真实 MIME 类型 |
| `width` | `integer` | 可空 | EXIF 校正后的图片/视频宽 |
| `height` | `integer` | 可空 | EXIF 校正后的图片/视频高 |
| `duration_ms` | `bigint` | 可空 | 音视频时长（毫秒） |
| `ref_count` | `bigint` | `NOT NULL` | 存活引用计数（归零即进入墓碑回收且永不复活） |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 创建时间 |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 最近引用变更时间 |

#### `storage_upload`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `id` | `uuid` | PK，`NOT NULL` | 上传预约或临时回执唯一标识 |
| `upload_kind` | `varchar(8)` | `NOT NULL`，默认 `'BLOB'` | 路径类型：`BLOB`（对象存储）或 `TEMP`（宿主机临时回执） |
| `owner_user_id` | `uuid` | 可空 | 预约人账号 ID |
| `candidate_blob_id` | `uuid` | 可空 | 预约阶段分配的候选 S3 对象 UUID |
| `blob_id` | `uuid` | 可空，FK `storage_blob` | 核验完成后绑定的正式 Blob ID |
| `filename` | `varchar(512)` | `NOT NULL` | 原始文件名 |
| `declared_media_type` | `varchar(256)` | `NOT NULL` | 声明的 MIME 类型 |
| `declared_size` | `bigint` | `NOT NULL` | 声明的字节数 |
| `declared_sha256` | `char(64)` | `NOT NULL` | 声明的内容 SHA-256 |
| `original_width` | `integer` | 可空 | 原始宽（图片探针回填） |
| `original_height` | `integer` | 可空 | 原始高 |
| `stored_width` | `integer` | 可空 | 标准化落盘宽 |
| `stored_height` | `integer` | 可空 | 标准化落盘高 |
| `presigned_put_expires_at` | `timestamptz(3)` | 可空 | 预签名 PUT 过期时刻 |
| `cleanup_requested_at` | `timestamptz(3)` | 可空 | 触发过期上传清理时间 |
| `cleanup_token` | `uuid` | 可空 | 后台清理认领令牌 |
| `cleanup_until` | `timestamptz(3)` | 可空 | 清理租约到期时刻 |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 创建时间 |
| `chat_space_id` | `uuid` | 可空 | `TEMP` 回执绑定的空间 ID |
| `harness_session_id` | `uuid` | 可空 | `TEMP` 回执绑定的会话 ID |
| `create_request_hash` | `char(64)` | 可空 | `TEMP` 回执创建幂等指纹 |
| `environment_id` | `uuid` | 可空 | `TEMP` 回执所在环境 ID |
| `cwd` | `text` | 可空 | `TEMP` 回执所在工作目录 |
| `managed_entry_id` | `uuid` | 可空 | 宿主机受管 Temp 条目 ID |
| `expires_at` | `timestamptz(3)` | 可空 | `TEMP` 回执过期时刻 |
| `consumed_at` | `timestamptz(3)` | 可空 | `TEMP` 回执被首轮消息消费的时刻 |

#### `storage_image_model_view`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `source_blob_id` | `uuid` | 复合 PK，FK `storage_blob` | 原图 Blob ID |
| `image_tier` | `varchar(16)` | 复合 PK | 派生档位（如 `720P` / `1080P`） |
| `view_blob_id` | `uuid` | `NOT NULL`，FK `storage_blob` | 派生缩放图 Blob ID |
| `original_width` | `integer` | `NOT NULL` | 原图宽 |
| `original_height` | `integer` | `NOT NULL` | 原图高 |
| `display_width` | `integer` | `NOT NULL` | 派生图展示宽 |
| `display_height` | `integer` | `NOT NULL` | 派生图展示高 |

#### `storage_object_cleanup`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `key` | `varchar(512)` | PK，`NOT NULL` | 待删除的 S3 对象键 |
| `next_attempt_at` | `timestamptz(3)` | `NOT NULL` | 下一次重试删除时刻 |
| `retire_after` | `timestamptz(3)` | `NOT NULL` | 可能仍有在途写入的截止时间。此前也可删除 S3 对象，但必须保留清理记录，截止后再次确认删除 |

#### `session_blob_ref`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `session_id` | `uuid` | 复合 PK，FK `harness_session` | 持有该附件的会话 ID |
| `blob_id` | `uuid` | 复合 PK，FK `storage_blob` | 被引用的正式 Blob ID |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 建立引用时间 |

#### `session_temp_archive`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `session_id` | `uuid` | 复合 PK，FK `harness_session` | 所属会话 ID |
| `receipt_id` | `uuid` | 复合 PK | 原临时上传回执 ID |
| `blob_id` | `uuid` | `NOT NULL`，FK `storage_blob` | 归档落盘后的正式 Blob ID |

### L2 插件宿主（3 表）

#### `plugin_configuration`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `owner_user_id` | `uuid` | 复合 PK，FK `studio_user` | 配置所属用户 ID |
| `plugin_id` | `varchar(64)` | 复合 PK | 插件唯一标识 |
| `version` | `bigint` | `NOT NULL` | 乐观锁与配置版本号（CAS） |
| `values_json` | `text` | `NOT NULL` | 严格 JSON 普通配置正文（≤ 64 KiB） |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 创建时间 |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 最近更新时间 |

#### `plugin_credential`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `owner_user_id` | `uuid` | 复合 PK，FK `studio_user` | 凭据所属用户 ID |
| `plugin_id` | `varchar(64)` | 复合 PK | 插件唯一标识 |
| `generation` | `uuid` | `NOT NULL`，默认 `gen_random_uuid()` | 凭据代次标识（防旧刷新写回） |
| `payload_json` | `text` | `NOT NULL` | 与普通配置隔离存储的秘密凭据 JSON 载荷（不提供应用层加密保证，接口与日志绝不回显） |
| `region` | `varchar(64)` | 可空 | 外部授权区域（如 `CN` / `EN`） |
| `expires_at` | `timestamptz(3)` | 可空 | 访问令牌过期时刻 |
| `next_refresh_at` | `timestamptz(3)` | 可空 | 下一次后台自动续期时刻 |
| `status` | `varchar(32)` | `NOT NULL` | 凭据状态：`CONNECTED`、`REFRESH_FAILED`、`REFRESH_UNCERTAIN` 或 `REAUTH_REQUIRED` |
| `last_refreshed_at` | `timestamptz(3)` | 可空 | 最近成功刷新时刻 |
| `last_refresh_error` | `text` | 可空 | 最近一次刷新失败诊断（已脱敏） |
| `refresh_lease_token` | `uuid` | 可空 | 后台刷新租约令牌 |
| `refresh_lease_until` | `timestamptz(3)` | 可空 | 后台刷新租约到期时刻 |
| `version` | `bigint` | `NOT NULL`，默认 `0` | 凭据乐观锁版本号 |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 创建时间 |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 最近更新时间 |

#### `plugin_auth_attempt`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `owner_user_id` | `uuid` | 复合 PK，FK `studio_user` | 发起授权的用户 ID |
| `plugin_id` | `varchar(64)` | 复合 PK | 目标插件 ID |
| `nonce_hash` | `char(64)` | `NOT NULL` | 回调防重放 nonce 的 SHA-256 摘要 |
| `config_version` | `bigint` | `NOT NULL` | 发起授权时的配置版本号 |
| `region` | `varchar(64)` | `NOT NULL` | 授权目标区域 |
| `expires_at` | `timestamptz(3)` | `NOT NULL` | 授权尝试过期时刻 |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 发起时间 |

### L1 集群租约（1 表）

#### `cluster_node`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `id` | `uuid` | PK，`NOT NULL` | 节点实例 UUID（PK），与 environment_connection.cluster_node_id 对应 |
| `internal_url` | `varchar(512)` | `NOT NULL` | 该节点对外可达的 HTTP(S) origin，仅用于内部单跳转发 |
| `lease_until` | `timestamptz(3)` | `NOT NULL` | 注册租约到期时间（毫秒精度），过期节点的路由不被选中 |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 创建时间（毫秒精度） |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 最后更新时间（毫秒精度），注册和心跳时维护 |

### L3 Harness 执行适配（10 表）

#### `harness_session`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `id` | `uuid` | PK，`NOT NULL` | 对话会话唯一标识 |
| `name` | `varchar(256)` | `NOT NULL` | 会话标题 |
| `created_at` | `timestamptz(3)` | `NOT NULL` | 创建时间 |

#### `harness_entry`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `id` | `uuid` | PK，`NOT NULL` | 不可变历史树节点唯一标识 |
| `session_id` | `uuid` | `NOT NULL`，FK `harness_session` | 所属会话 ID |
| `parent_entry_id` | `uuid` | 可空，同会话复合 FK | 父历史节点 ID（仅每会话唯一 `ROOT` 为空） |
| `entry_type` | `varchar(32)` | `NOT NULL` | 14 种节点类型（`ROOT`、`TURN_START`、`MESSAGE`、`TURN_END` 等） |
| `payload` | `jsonb` | `NOT NULL` | 节点结构化内容、消息块与冻结身份快照 |
| `path_turn_count` | `integer` | `NOT NULL` | 从根到本节点的累计回合数（O(1) 预算校验） |
| `path_tool_call_count` | `integer` | `NOT NULL` | 从根到本节点的累计工具调用数 |
| `created_at` | `timestamptz(3)` | `NOT NULL` | 追加时间 |
| `entry_seq` | `bigint` | 生成列（自增标识） | 全局追加序（用于历史分页与增量游标） |

#### `harness_thread`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `id` | `uuid` | PK，`NOT NULL` | 执行线程唯一标识 |
| `session_id` | `uuid` | `NOT NULL`，FK `harness_session` | 所属会话 ID |
| `parent_thread_id` | `uuid` | 可空，FK `harness_thread` | 父线程 ID（子代理线程非空） |
| `head_entry_id` | `uuid` | `NOT NULL` | 当前线程指向的最新历史节点 ID |
| `creation_request_hash` | `char(64)` | `NOT NULL` | 线程创建幂等指纹 |
| `name` | `varchar(256)` | `NOT NULL` | 线程或分支展示名 |
| `root_thread_id` | `uuid` | `NOT NULL` | 所属顶层公开执行根 ID |
| `yolo_enabled_by` | `uuid` | 可空 | 开启免审批（YOLO）的账号 ID |
| `kind` | `varchar(24)` | `NOT NULL` | 线程角色：`USER`、`SUBAGENT`、`COMPACTION` 或 `PLUGIN_TASK` |
| `constraints` | `jsonb` | `NOT NULL` | 最大回合与工具调用预算等执行约束 |
| `execution_control` | `varchar(16)` | `NOT NULL` | 执行控制态：`RUNNABLE` 或 `STOPPED` |
| `input_through_sequence` | `bigint` | `NOT NULL`，默认 `0` | 已纳入处理的最新输入命令序号 |
| `next_command_sequence` | `bigint` | `NOT NULL` | 下一条命令邮箱分配序号 |
| `version` | `bigint` | `NOT NULL` | 线程状态乐观锁版本号（CAS） |
| `created_at` | `timestamptz(3)` | `NOT NULL` | 创建时间 |
| `updated_at` | `timestamptz(3)` | `NOT NULL` | 最近更新时间 |

#### `harness_thread_command`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `thread_id` | `uuid` | 复合 PK，FK `harness_thread` | 目标线程 ID |
| `sequence` | `bigint` | 复合 PK | 线程内严格递增命令序号 |
| `command_type` | `varchar(32)` | `NOT NULL` | 命令类型（`USER_MESSAGE`、`CUSTOM_MESSAGE`、`SET_EXECUTION`、`NOTIFICATION`） |
| `submitted_by` | `uuid` | 可空 | 提交者账号 ID |
| `payload` | `jsonb` | `NOT NULL` | 命令载荷与冻结执行规格 |
| `idempotency_key` | `uuid` | `NOT NULL` | 命令幂等键 |
| `request_hash` | `char(64)` | `NOT NULL` | 命令规范请求指纹 |
| `applied_entry_id` | `uuid` | 可空 | 已被引擎消费落盘对应的历史节点 ID |
| `stop_request_id` | `uuid` | 可空 | 关联停止请求 ID |
| `cancelled_at` | `timestamptz(3)` | 可空 | 命令取消时刻 |
| `created_at` | `timestamptz(3)` | `NOT NULL` | 入队时间 |

#### `harness_tool_invocation`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `id` | `uuid` | PK，`NOT NULL` | 工具调用唯一标识 |
| `thread_id` | `uuid` | `NOT NULL`，FK `harness_thread` | 所属线程 ID |
| `turn_start_entry_id` | `uuid` | `NOT NULL` | 所属回合起点节点 ID |
| `assistant_entry_id` | `uuid` | `NOT NULL` | 发起该工具调用的助手消息节点 ID |
| `call_index` | `integer` | `NOT NULL` | 同一批次中的调用序号 |
| `call` | `jsonb` | `NOT NULL` | 工具名、调用 ID 与原始参数 |
| `binding` | `jsonb` | 可空 | 冻结的工具绑定规格与目标环境信息 |
| `status` | `varchar(32)` | `NOT NULL` | 调用态（`READY` / `WAITING_*` / `RUNNING` / 终态） |
| `attempt` | `integer` | `NOT NULL` | 执行尝试次数 |
| `approval` | `jsonb` | 可空 | 审批请求、diff 预览与用户批准/拒绝记录 |
| `result` | `jsonb` | 可空 | 工具成功输出载荷 |
| `error` | `jsonb` | 可空 | 工具失败三段式错误载荷 |
| `created_at` | `timestamptz(3)` | `NOT NULL` | 创建时间 |
| `updated_at` | `timestamptz(3)` | `NOT NULL` | 最近更新时间 |
| `input_receipt` | `jsonb` | 可空 | `ask_user` 问卷回答回执 |

#### `harness_thread_join`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `invocation_id` | `uuid` | PK，FK `harness_tool_invocation` | 父线程 `task` 工具调用 ID |
| `request_hash` | `char(64)` | `NOT NULL` | 委派请求指纹 |
| `parent_thread_id` | `uuid` | 可空 | 父线程 ID |
| `child_thread_id` | `uuid` | `NOT NULL`，FK `harness_thread` | 子代理线程 ID |
| `source_command_sequence` | `bigint` | `NOT NULL` | 投递给子线程的源命令序号 |
| `agent` | `varchar(256)` | `NOT NULL` | 目标子代理名 |
| `delivery` | `varchar(32)` | `NOT NULL` | 结算投递态 |
| `superseded_by_invocation_id` | `uuid` | 可空 | 被同父子对新续接替代时的后继调用 ID |
| `max_turns` | `integer` | 可空 | 阶段汇报软预算回合数 |
| `reminder_turn` | `bigint` | `NOT NULL`，默认 `0` | 已触发预算提醒的回合计数 |
| `terminal_entry_id` | `uuid` | 可空 | 子线程结算终态节点 ID |
| `final_answer_entry_id` | `uuid` | 可空 | 子线程最终回复节点 ID |
| `delivery_command_sequence` | `bigint` | 可空 | 结果投递序号 |
| `created_at` | `timestamptz(3)` | `NOT NULL` | 创建时间 |
| `updated_at` | `timestamptz(3)` | `NOT NULL` | 最近更新时间 |

#### `harness_thread_stop_receipt`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `thread_id` | `uuid` | 复合 PK，FK `harness_thread` | 被停止的线程 ID |
| `stop_request_id` | `uuid` | 复合 PK | 停止请求幂等 ID |
| `root_thread_id` | `uuid` | `NOT NULL` | 触发级联停止的根线程 ID |
| `root_stop_request_id` | `uuid` | `NOT NULL` | 根停止请求 ID |
| `stopped_turn_end_entry_id` | `uuid` | 可空 | 停止落盘对应的 `TURN_END(STOPPED)` 节点 ID |
| `created_at` | `timestamptz(3)` | `NOT NULL` | 记录时间 |

#### `harness_execution_exit`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `execution_id` | `uuid` | PK，`NOT NULL` | 物理执行实例唯一标识 |
| `thread_id` | `uuid` | `NOT NULL`，FK `harness_thread` | 所属线程 ID |
| `turn_start_entry_id` | `uuid` | 可空 | 所属回合起点节点 ID |
| `invocation_id` | `uuid` | `NOT NULL` | 关联调用或回合执行 ID |
| `attempt` | `integer` | `NOT NULL` | 尝试序号 |
| `owner_lease_token` | `uuid` | `NOT NULL` | 发起执行时的 Worker 租约令牌 |
| `kind` | `varchar(16)` | `NOT NULL` | 执行类别：`DRIVER`、`TOOL`、`LOCAL_TURN` 或 `REMOTE` |
| `parent_execution_id` | `uuid` | 可空 | 父物理执行 ID |
| `environment_id` | `uuid` | 可空 | 远端执行所在环境 ID |
| `capability` | `varchar(128)` | 可空 | 调用的宿主能力 ID |
| `state` | `varchar(32)` | `NOT NULL` | 6 种退出账本态（`UNCONFIRMED` / `ABANDONED` / 4 种真实退出证据） |
| `registered_at` | `timestamptz(3)` | `NOT NULL` | 登记时间 |
| `confirmed_at` | `timestamptz(3)` | 可空 | 拿到真实退出证据时刻 |
| `abandoned_at` | `timestamptz(3)` | 可空 | 用户显式放弃等待时刻 |
| `access_revoked_at` | `timestamptz(3)` | 可空 | 失权撤权触发时刻 |
| `reason` | `varchar(32)` | 可空 | 退出或撤权原因码（如 `ACCESS_REVOKED`） |

#### `harness_env_operation_exit`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `operation_id` | `uuid` | PK，`NOT NULL` | 跨环境操作唯一标识 |
| `kind` | `varchar(8)` | `NOT NULL` | 操作类型：`EXEC` 或 `COPY` |
| `source_execution_id` | `uuid` | `NOT NULL`，FK `harness_execution_exit` | 关联的 `REMOTE` 退出账本 ID |
| `source_environment_id` | `uuid` | `NOT NULL` | 发起操作的源环境 ID |
| `turn_id` | `uuid` | `NOT NULL` | 所属回合 ID |
| `copy_from_environment_id` | `uuid` | 可空 | 复制操作的来源环境 ID |
| `receipt_environment_id` | `uuid` | `NOT NULL` | 保存退出证据的目标环境 ID |
| `receipt_instance_id` | `uuid` | `NOT NULL` | 目标 Daemon 实例 ID |
| `probe_until` | `timestamptz(3)` | `NOT NULL` | 证据探测总预算截止时刻 |
| `next_probe_at` | `timestamptz(3)` | `NOT NULL` | 下一次重试探测时刻 |
| `probe_attempt` | `smallint` | `NOT NULL`，默认 `0` | 已探测次数 |
| `outcome` | `varchar(32)` | 可空 | 宿主机回执确认的终态结果 |
| `exit_code` | `bigint` | 可空 | 远端命令退出码 |

#### `realtime_subscription`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `thread_id` | `uuid` | PK，`NOT NULL` | 被订阅的 Thread UUID（复合 PK 前缀，FK cascade） |
| `cluster_node_id` | `uuid` | PK，`NOT NULL` | 无外键：租约持有者通过节点租约连接校验；订阅方节点实例 UUID；不设 FK，读取时连接 cluster_node 校验租约 |
| `lease_until` | `timestamptz(3)` | `NOT NULL` | 订阅租约到期时间（毫秒精度），由节点心跳按 45 秒节奏续租 |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 创建时间（毫秒精度） |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 最后更新时间（毫秒精度），应用侧维护 |

### L3 Driver 私有表（3 表）

#### `builtin_model_invocation`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `id` | `uuid` | PK，`NOT NULL` | Builtin 模型调用唯一标识 |
| `thread_id` | `uuid` | `NOT NULL`，FK `harness_thread` | 所属线程 ID |
| `turn_start_entry_id` | `uuid` | `NOT NULL` | 所属回合起点节点 ID |
| `request_head_entry_id` | `uuid` | `NOT NULL` | 组装上下文时的历史头节点 ID |
| `request_spec` | `jsonb` | `NOT NULL` | 准入瞬间冻结的模型、工具与组策略规格 |
| `status` | `varchar(16)` | `NOT NULL` | 6 态（`READY` / `RUNNING` / `SUCCEEDED` / `FAILED` / `CANCELLED` / `UNKNOWN`） |
| `attempt` | `integer` | `NOT NULL` | 尝试次数 |
| `stream_checkpoint` | `jsonb` | 可空 | 流式推理崩溃恢复检查点（约每 1500 ms 落盘） |
| `result` | `jsonb` | 可空 | 完整模型输出与用量计价结果 |
| `error` | `jsonb` | 可空 | 脱敏错误分类与诊断详情 |
| `result_entry_id` | `uuid` | 可空 | 物化写入的助手历史节点 ID |
| `failed_attempts` | `jsonb` | `NOT NULL` | 历史失败尝试摘要列表 |
| `group_execution` | `jsonb` | 可空 | 模型组成员轮询与切换进度 |
| `requested_at` | `timestamptz(3)` | 可空 | 实际发出上游请求时刻 |
| `created_at` | `timestamptz(3)` | `NOT NULL` | 创建时间 |
| `updated_at` | `timestamptz(3)` | `NOT NULL` | 最近更新时间 |

#### `local_thread_binding`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `thread_id` | `uuid` | PK，FK `harness_thread` | 关联执行线程 ID |
| `session_id` | `uuid` | `NOT NULL` | 所属会话 ID |
| `actor_user_id` | `uuid` | `NOT NULL` | 复用指纹：执行身份账号 ID |
| `agent_id` | `uuid` | `NOT NULL` | 复用指纹：Agent ID |
| `environment_id` | `uuid` | `NOT NULL` | 复用指纹：目标环境 ID |
| `cwd` | `text` | `NOT NULL` | 复用指纹：绝对工作目录 |
| `runtime` | `varchar(16)` | `NOT NULL` | 原生 Runtime 类型，取值受 [接入目录](../../../environment/localagent-bridge/runtime-ids.json) 约束 |
| `config_fingerprint` | `char(64)` | `NOT NULL` | 复用指纹：Agent 配置、运行时版本与追加技能清单摘要 |
| `last_head_entry_id` | `uuid` | `NOT NULL` | 上一轮结束时的历史头节点 ID |
| `native_session_id` | `text` | `NOT NULL` | 宿主机原生 CLI 会话 ID（仅作复用指纹，不授权限） |
| `last_context_hash` | `char(64)` | `NOT NULL` | 复用指纹：最近上下文哈希 |

#### `local_turn_execution`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `id` | `uuid` | PK，`NOT NULL` | Local 原生回合执行唯一标识 |
| `session_id` | `uuid` | `NOT NULL` | 所属会话 ID |
| `thread_id` | `uuid` | `NOT NULL`，FK `harness_thread` | 所属线程 ID |
| `turn_start_entry_id` | `uuid` | `NOT NULL` | 所属回合起点节点 ID |
| `turn_end_entry_id` | `uuid` | 可空 | 结算落盘的 `TURN_END` 节点 ID |
| `environment_id` | `uuid` | `NOT NULL` | 目标环境 ID |
| `frozen_plan` | `jsonb` | `NOT NULL` | 冻结的启动计划、输入与交接上下文（≤ 256 KiB） |
| `daemon_instance_id` | `uuid` | 可空 | 冻结的 Daemon 实例 ID |
| `route_generation` | `uuid` | 可空 | 冻结的路由代次 ID |
| `native_session_id` | `text` | 可空 | 宿主机返回的原生会话 ID |
| `stream_epoch` | `text` | 可空 | 当前事件流代次 |
| `event_cursor` | `bigint` | 可空 | 已持久化并 ACK 的最新事件游标 |
| `start_state` | `varchar(16)` | `NOT NULL`，默认 `'READY'` | 启动对账状态：`READY` → `STARTING` → `ACCEPTED`（终态由 `terminal_status` 记录） |
| `terminal_status` | `varchar(16)` | 可空 | 回合终态结论 |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 创建时间 |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 最近更新时间 |

## 参考文档

- [Schema](../schema.md)：PostgreSQL 17 唯一初始化基线、全库写权归属总账与全局建表约定

---

上级：[Platform](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
