# Schema 模块

[`V1__schema.sql`](../../schema/src/main/resources/db/migration/V1__schema.sql) 是 PostgreSQL 17 的唯一 Flyway 基线。Web 和隔离的契约测试使用同一份 SQL。基线共 **50 张表**，不含 Flyway 历史表；下表按职责分区，不表示 PostgreSQL 物理分区。

| 区域 | 表 |
| --- | --- |
| 存储（4） | `storage_blob`、`storage_upload`、`storage_image_model_view`、`storage_object_cleanup` |
| 平台内核（18） | `studio_user`、`login_session`、`environment`、`environment_connection`、`cluster_node`、`system_setting`、`harness_session`、`harness_entry`、`harness_thread`、`realtime_subscription`、`harness_thread_command`、`harness_tool_invocation`、`harness_thread_join`、`harness_thread_stop_receipt`、`harness_execution_exit`、`harness_env_operation_exit`、`session_blob_ref`、`session_temp_archive` |
| 调度（1） | `durable_work`（Work 模块独占写入） |
| 个人目录和插件（9） | `provider`、`model`、`model_group_member`、`model_group_cooldown`、`agent`、`agent_subagent`、`plugin_configuration`、`plugin_credential`、`plugin_auth_attempt` |
| Driver 私有（3） | `builtin_model_invocation`、`local_thread_binding`、`local_turn_execution` |
| 产品（15） | `canvas_document`、`canvas_group`、`canvas_node`、`canvas_resource`、`canvas_function_run`、`canvas_function_resource_pin`、`canvas_command_dedup`；`chat_space`、`chat_space_member`、`chat_space_environment`、`chat_space_agent`、`chat_space_group`、`chat_space_item`、`chat_space_schedule`、`chat_space_schedule_run` |

实体以应用分配的 UUID 标识，关系使用对应职责的复合键。时间戳使用 `timestamptz(3)`。结构化载荷以 JSON object 为边界；完整类型、状态转换和事务授权由写入方校验。参见[架构设计](../architecture-refactor.md#9-schema)。

## 所有权、共享和放置

- `provider`、`model`、`agent`、`environment` 具有非空 `owner_user_id`，按 `(owner_user_id, id)` 提供引用目标。名称键由数据库生成（`lower(btrim(normalize(name, NFKC)))`），在所有者内唯一。插件配置、凭据和认证尝试分别以 `(owner_user_id, plugin_id)` 为主键，配置代次仍由 `version` / `config_version` 做 CAS。秘密与普通配置分开保存。
- 单模型 `MODEL` 的 `provider_id` 必须引用同所有者的 Provider；`model_id` 是发给该上游的文本标识。模型组 `GROUP` 不设 Provider；`group_config` 只保存 `fallbackStatusCodes`、`cooldownSeconds` 等策略，成员只写入 `model_group_member`。成员按位置排序；生成列固定引用端类型 `GROUP` 和 `MODEL`，两端必须是同一所有者。`variant` 非空、区分大小写且去掉首尾空白；同一模型可以用多个 variant，存在性由 Catalog 校验。冷却绑定精确 `(group_model_id, member_model_id, variant)`，成员删除时级联清除；只读取当前 `group_version` 的冷却。
- `agent.driver` 为 `builtin` 或 `local`。Builtin 的 `default_model_id` 引用同所有者的模型或组，`config` 记录 `tools`、`skills` 和可选 `variant`。Local 的 `default_model_id` 与 `system_prompt` 为空，配置记录 `runtime`、`model`、`effort`、`nativeAgent`、`launchArgs`。SQL 只要求 `config` 为 JSON object。委派边 `agent_subagent` 两端同所有者且禁止自身引用；应用校验 Driver 规则。
- 成员角色是 `OWNER` 或 `MEMBER`。首次读取空间列表时由应用创建唯一的 `default_for_user_id` 空间及其 OWNER 成员行；默认空间不能归档。空间锁内维护最后一名 OWNER 不退出或降级。只有 Environment 和 Agent 可以共享：共享表同时验证 `shared_by_user_id` 是空间成员且拥有资产；删除成员或资产时级联删除对应共享。空间成员借用资产不改变所有者。
- `chat_space_item.id` 由 `coalesce(harness_session_id, canvas_id)` 生成；会话和 Canvas 各自只能放置一次。会话行必填 `environment_id`、`cwd`，Canvas 行两者为空。Environment 必须先归档才能硬删除；会话和定时规则的引用仍会阻止硬删除。归档时由应用断开连接、清除共享和令牌，保留会话绑定。内容创建人通过 `created_by_user_id` 记录；可选 `create_request_hash` 与 `created_tree_version` 成对记录创建回执，`initial_command_id` 只用于会话。
- 分组的父组、内容的所在组必须同空间。根级用 `NULL` 表示；组和内容各有一套 `UNIQUE NULLS NOT DISTINCT ... DEFERRABLE INITIALLY DEFERRED` 的位置约束，可在一个事务内交换位置。会话和 Canvas 共用内容序列，分组独立排序；应用持空间锁检查分组无环并推进 `tree_version`。

`canvas_function_run.actor_user_id` 必填，来源是已接受的操作。Canvas 节点、资源和执行 pin 的同画布关系由复合外键保护；执行期间的 pin 与 Blob 引用计数是不同的事实。

## 调度、连接与回合

`durable_work` 的键为 `(target_type, target_id)`，通过 `available_at` 调度、`wake_version` 和成对的租约令牌/期限实现并发领取。业务目标由应用在同一事务中维护，不设多态外键；可选的 `required_environment_id` 关联环境亲和性。Work 的通知只是唤醒提示。

`chat_space_schedule.owner_user_id` 是执行身份，引用账号而非成员，所以成员移除后仍可保留暂停规则。三种 `target_type` 都要求 `agent_id`：

| 目标 | 所需引用 |
| --- | --- |
| `NEW_SESSION` | 环境与 cwd 必填，`group_id` 可空（根），不填源会话或 Thread。 |
| `CONTINUE`、`BRANCH` | 源 `harness_session_id`、`thread_id` 必填，不填组、环境或 cwd；外键校验空间放置与 Thread 属于源会话。 |

规则按空间、所有者、Agent、直接 Environment 和源 Session 建索引，可按依赖定位并暂停启用规则；续作/分支的环境经 `chat_space_item.environment_id` 反向定位。下一次可运行时间只存 `durable_work('SCHEDULE', id).available_at`。Run 按 `(schedule_id, occurrence_key)` 去重，记录 `SUBMITTED`、`SKIPPED` 或 `NOT_SUBMITTED`，不代表模型结果。

`environment.bind_code_hash` 与 `bind_code_expires_at` 成对出现，每行最多保存一个待兑换码，签发时按数据库语句时间设置 30 分钟有效期；注册令牌与绑定码都只保存摘要。成功兑换原子清除绑定码及截止时间、替换注册令牌摘要并推进版本。未登记或归档允许 `registration_token_hash` 为空，归档行不得有有效凭据。`environment_connection` 的 UUID `daemon_instance_id` 随 Daemon 进程更换，UUID `route_generation` 每次接受注册重建；这两项与 Noise 公钥 `daemon_public_key`（原始 32 字节 `bytea`）在租约 CAS 下原子更新。路由只选择当前未过期的 `READY` 连接。Studio 的原始 32 字节 X25519 私钥在 `system_setting.mux_static_key` 中由服务端初始化，不进入设置 API 或配置同步；公开设置 JSON 含 `mux.stunUrls`：默认 Cloudflare 公共 STUN，设为空列表即不使用公网 STUN。

Harness 命令保留序号与幂等键，`submitted_by` 留存账号；纯内部命令可空。允许的命令类型为 `USER_MESSAGE`、`CUSTOM_MESSAGE`、`SET_EXECUTION`、`NOTIFICATION`。Entry JSON 由 Harness 编解码器维护：`TURN_START` 保存或引用冻结的接受快照，`MESSAGE` 可携带 `injectedContext` 和 `NativeToolCall`。`TURN_END` 的 `STOPPED` 结果以 `reason=USER_STOP` 记录用户显式停止，以 `reason=ACCESS_REVOKED` 记录平台撤销访问资格触发的系统停止；两者均保留关闭请求 ID，其他回合结局沿用各自 reason 约束。`entry_seq` 用于按追加顺序分页，不是业务身份。`path_turn_count` 与 `path_tool_call_count` 分别记录从 ROOT 到当前 Entry 路径（含当前 Entry）的 INPUT/CONTINUATION 回合起始数和 ASSISTANT 消息工具调用数；两者非负，由追加写入方按父 Entry 累积。

状态视图按 `payload #>> '{identity,actorId}'` 查找活动。`idx_harness_thread_command_actor` 索引未取消的命令（包括已应用的命令）；归属以载荷中的持久回合身份为准，而非 `submitted_by`。`idx_harness_thread_join_parent_pending` 按父 Thread 定位尚无 terminal Entry 且未被取代的 Join；`idx_local_turn_execution_thread_open` 按 Thread 定位尚未记录结束 Entry 的 Local turn execution。`idx_harness_entry_turn_actor` 只索引 `TURN_START`，按 Actor、`ownerThreadId` 和 `entry_seq` 倒序定位 Thread 自己的回合；`idx_harness_entry_turn_end_start` 按 `turnStartEntryId` 和 `session_id` 定点读取相应 `TURN_END`。

撤权先查冻结身份中的依赖：`idx_harness_entry_revocation_keys` 和 `idx_harness_command_revocation_keys` 按 Actor、Agent 所有者、Agent 和放置环境筛选候选；`idx_harness_entry_revocation_edges` 和 `idx_harness_command_revocation_edges` 按委派边筛选。Entry 索引覆盖带冻结身份的 `TURN_START`，Command 索引覆盖带冻结身份且未应用、未取消的命令。候选仍需按冻结授权精确复核。

- `local_thread_binding` 以 `thread_id` 为主键，随 Thread 删除；记录 `(thread_id, actor_user_id, agent_id, environment_id, cwd, runtime, config_fingerprint, last_head_entry_id)`、`native_session_id` 与 `last_context_hash`。两个哈希是小写十六进制 SHA-256，历史 head 与 Thread 同 Session。记录的资产 ID 是复用快照，不授予权限。
- `local_turn_execution.id` 是稳定 `turnId`，对应 Work `('LOCAL_TURN', id)`。`session_id` 将 Thread 和起止 Entry 约束到同一 Session。`frozen_plan` 是不可变计划；`start_state` 为 `READY`、`STARTING`、`ACCEPTED`。首次启动准入从 `READY` 进入 `STARTING` 时冻结原 `daemon_instance_id`、`route_generation`，后续对账沿用原身份。`native_session_id` 可稍后填入；UUID `stream_epoch` 与非负 `event_cursor` 成对保存。逻辑终态 `SUCCEEDED`、`FAILED`、`CANCELLED`、`UNKNOWN` 与 `turn_end_entry_id` 一起提交。
- `harness_execution_exit` 按具体 `execution_id` 独立记账，并用可空 `turn_start_entry_id` 精确关联所属 `TURN_START`（受外键约束）；真实 Studio `DRIVER`、`TOOL` 登记必须提供由执行调用冻结的回合锚点，不能从当前 head 推断，远端子执行继承父事实的锚点。`LOCAL_TURN` 表示 Daemon 回合受管范围；`REMOTE` 表示按父 `execution_id` 关联的远端执行，Local 回合发起的跨环境操作以该 `LOCAL_TURN` 为父代次。Studio 范围仍使用 `DRIVER`、`TOOL`。`UNCONFIRMED` 无证据时间，`ABANDONED` 记 `abandoned_at`；已确认证据（`STUDIO_EXITED`、`OWNER_EXITED`、`REMOTE_ACKNOWLEDGED`、`NOT_STARTED`）记 `confirmed_at`，可保留先前的放弃时间。访问资格撤销单独记为 `reason=ACCESS_REVOKED` 和 `access_revoked_at`，不改变执行状态或退出证据。逻辑回合结束不代表退出，父范围身份与证据来源由应用复核。

- `harness_env_operation_exit` 以 `pk_harness_env_operation_exit` 约束 `operation_id`，与 env exec/cp 的 REMOTE 退出事实共用该键，固定发起执行、回合及发起环境；COPY 另存 `copy_from_environment_id`，`receipt_environment_id` 固定提供回执的目标证据宿主（EXEC 目标或 COPY 发布目标），`receipt_instance_id` 固定其 Daemon 实例。`harness_execution_exit.environment_id` 对这些 env 操作同样只表示证据宿主，不表示授权依赖；本地发布时宿主可与发起环境相同。端点资格按冻结 Actor 与资产不可变 owner 推导，相等为 OWNED，否则 SHARED；共享授权空间使用冻结身份中的 `authorizationSource.spaceId`。撤权候选来自两个索引：`idx_harness_env_operation_exit_copy_from` 按复制来源查找；`idx_harness_exit_revocation_environment` 按证据宿主查找未撤权的 `UNCONFIRMED` 或 `ABANDONED` REMOTE 退出事实。Studio 用 `idx_harness_env_operation_exit_due` 按证据宿主及实例查找结果尚为空且已到下次探测时间的操作；匹配的真实结果才与退出证据同事务保存。查询截止、缺失或不可达都不构成退出。

## 上传回执与正式 Blob

`storage_upload.upload_kind` 把两条写入路径分开：

| 种类 | 必填或禁填事实 | 消费与清理 |
| --- | --- | --- |
| `BLOB`（默认） | `candidate_blob_id` 必填，Temp 专用列为空。S3 上传列与 `blob_id` 保持正式上传语义；`blob_id` 为空为 PENDING，非空为 READY。 | 只有验证内容或当前有效持有证明后才绑定 Blob；所有正式上传读写和 cleanup claim 过滤 `upload_kind = 'BLOB'`。S3 清理租约与对象墓碑仍按各自时限回收。 |
| `TEMP` | `owner_user_id`、`chat_space_id`、`environment_id`、`cwd`、`managed_entry_id`、`expires_at` 必填。未消费时按上传目标二选一：已有 Session 登记 `harness_session_id`，新 Session 登记 `create_request_hash`。消费后 `harness_session_id` 必填，已有的创建摘要保留。没有 `candidate_blob_id`、`blob_id`、图片变换和 S3 上传清理字段。 | 会话的空间和 Environment 由放置外键校验。`storage_upload.create_request_hash` 是 Studio 派生的上传绑定摘要，不同于 `chat_space_item` 的完整创建请求摘要。发送事务复核上传者、路径及准确目标，锁定未消费且未过期的回执，同时写入目标 `harness_session_id` 和发送接受时间 `consumed_at`。按 `expires_at` 索引查找过期回执；Daemon 管理 Temp 文件的生命周期。 |

两类共用文件名、声明媒体类型、大小和摘要。Blob 按 `(sha256, size_bytes)` 对正引用行去重；去重命中不是读取授权。正式会话附件以 `session_blob_ref` 持有 Blob，Canvas 以资源行持有；`storage_image_model_view` 只登记实际持有的 `720P` 或 `1080P` 派生图，`ORIGINAL` 使用原件。Temp 不自动产生 Blob 或派生视图。保存到会话时，`session_temp_archive` 把原回执 ID 映射到该会话持有的 Blob；映射随 `session_blob_ref` 删除，不依赖回执继续存在。

## Seed 与验证

生产仅加载 `classpath:db/migration`，不预置账号、个人目录或 ChatSpace。测试和隔离环境按用途附加 `classpath:db/seed/<profile>`：

| 目录 | 用途 |
| --- | --- |
| `disposable` | 预置公开本地测试账号 `kkstudio` / `kkstudio`。 |
| `e2e` | 预置测试账号拥有的 Provider、Model、BuiltinAgent 和测试 Environment，以及工具审批覆盖。可与 `disposable` 一起使用。 |
| `fixture` | 集成测试显式加载，为同一测试账号提供离线 stub Provider、Model、Agent。 |
| `canvas-test` | 短化测试栈的上传超时；需要测试账号时同时加载 `disposable`。 |

目录 seed 用稳定 UUID 更新测试数据，不删除已经被引用的资产；不预置空间。`FreshInstallSchemaContractTest` 用隔离 PostgreSQL 17 验证 V1 的完整表清单、表注释、数据库约束和关键部分索引，`PricingSchemaContractTest` 在各自的空 schema 中执行四类 seed。运行方式及共享数据库变更流程见[开发与测试](../operations/development-and-testing.md)。

上级：[系统设计](../system-design.md)。
