# Schema

[`V1__schema.sql`](../../server/schema/src/main/resources/db/migration/V1__schema.sql) 定义 PostgreSQL 17 空库的初始结构。生产服务与隔离测试共用这份基线。业务判断由 Server 执行，数据库通过声明式约束保证数据一致性。`public` 下不创建自定义函数、存储过程或用户触发器。**修改基线或 Flyway 校验和不会更新已初始化的表结构。** 重建数据库前须确认操作范围并保留备份。

## 从表名找到写入模块

一次提交可以同时修改分支和待办，为什么不能由同一个模块直接更新两张表？事务决定哪些变化一起提交，表归属决定谁能写 SQL。下图连线表示写入归属，括号内是表数。

```mermaid
---
title: 写入归属
---
flowchart TD
  A[应用表（66）] --> C[Studio（14）]
  A --> P[Platform Runtime（51）]
  A --> W[Work（1）]
  P --> H[执行与驱动（19）]
  P --> B[业务与上传（30）]
  P --> I[基础设施（2）]
```

例如，`harness_thread` 的写入者是 Platform Runtime，而 `durable_work` 只能经 Work 写入。总数包含基础设施表，不含 Flyway 维护的 `flyway_schema_history` 和序列。

改列时先查[表归属规则](../../scripts/dev/verify/repository/rules/tables.mjs)，再按[字段核对规则](../../scripts/dev/verify/repository/rules/schema.mjs)同步写入模块的规格：`docs/server/studio/data-model.md`、`docs/server/platform/data-model.md` 或 `docs/server/work.md`。核对的是这些规格中的逐列定义，不是下面的用途索引。

## 表清单

| 分区 | 表清单 |
| --- | --- |
| **Studio（14）** | `space`、`space_member`、`space_command_dispatch`、`space_folder`、`space_creation`、`space_session`、`space_rebuild_confirmation`、`space_thread_workspace`、`space_workspace_cleanup`、`schedule_creation`、`schedule`、`schedule_run`、`workbench_tab`、`space_thread_operation` |
| **Platform 的 Harness 适配（14）** | `harness_session`、`harness_entry`、`harness_thread`、`workspace_checkpoint`、`harness_control_authorization`、`realtime_subscription`、`harness_thread_command`、`harness_tool_invocation`、`harness_thread_join`、`harness_thread_stop_receipt`、`harness_execution_exit`、`harness_env_operation_exit`、`harness_shell_job`、`harness_job_wait` |
| **Driver 私有（5）** | `builtin_model_invocation`、`local_thread_binding`、`local_execution`、`local_subagent`、`local_subagent_item` |
| **临时上传（2）** | `temp_upload`、`temp_upload_archive`（`platform.temp` 写入） |
| **账号认证（3）** | `user_account`、`user_login_session`、`user_cli_confirmation` |
| **系统设置与传输身份（2）** | `system_setting`、`system_identity` |
| **个人目录（8）** | `provider`、`model`、`model_group_member`、`model_group_cooldown`、`agent`、`agent_subagent`、`skill_package`、`agent_share` |
| **受管环境（6）** | `environment`、`environment_connection`、`environment_share`、`mcp_server`、`environment_mcp_server`、`environment_skill_package` |
| **插件宿主（3）** | `plugin_configuration`、`plugin_credential`、`plugin_auth_attempt` |
| **对象存储（6）** | `storage_blob`、`storage_upload`、`storage_image_model_view`、`storage_object_cleanup`、`session_blob_ref`、`storage_file_grant` |
| **集群节点租约（1）** | `cluster_node`（Platform L1 集群租约） |
| **发号槽位（1）** | `snowflake_id_worker`（Platform L1 `persistence.id`） |
| **持久任务调度（1）** | `durable_work`（Work 模块独占写入） |

### 后台执行、退出与授权

`harness_shell_job.deadline_at` 在登记时按创建时间加时限冻结，非空且不可修改；等待启动与运行共用这一期限。`idx_harness_shell_job_deadline(deadline_at, id)` 仅索引 READY/RUNNING 行，供环境无关的超期清扫使用；锁后复核有效租约，终态更新与删除 Work 在同一事务提交。

`harness_execution_exit.kind = JOB` 表示后台 shell 的 Daemon 退出事实：必须绑定环境且没有父执行，允许保存 `process.exec` 能力标识以便重新挂接。它与 `LOCAL_EXECUTION` 一样不能用 Studio 或本地所有者退出代替远端退出证据；放弃等待与撤权标记均保留在后续真实确认的记录上。

`harness_control_authorization` 在接纳事务内冻结账号、空间、Agent、委派链与环境。`harness_entry` 与 `harness_thread_command` 中的 JSON `identity` 若非空，只存 `control_id` 的正十进制字符串。检查权限时以当前成员、所有权、用户直授和子代理关系为准。分支删除后，仍被其他分支引用的历史保留原控制 ID，快照改用 `history_thread_id` 标识原作者，不能用于执行。

## 建表约定

全库表结构遵守以下约定。[`check.mjs`](../../scripts/dev/verify/repository/check.mjs) 检查外键方向、无外键说明、`on delete` 声明、时间列及其维护、注释和字段文档；命名与冗余由评审保证。

1. **外键沿模块依赖方向**：每张表只有一个写入模块。外键只能指向本模块或其 Maven 依赖模块拥有的表：Work 只引用 Work；Platform Runtime 引用 Platform Runtime 与 Work；Studio 可以引用自身、Platform Runtime 和 Work。下层表记录上层实体时只保存 ID，例如 Platform Runtime 表中的 `space_id`。
2. **引用列与无外键说明**：引用列命名为 `[<角色>_]<实体>_id`，指向允许引用的表时必须建外键。不建外键的 `_id` 列，注释以「无外键：」开头并写明原因。只有以下几类可以不建外键：不在 PostgreSQL 中的身份（Daemon 实例、原生会话、类路径插件、上游模型、没有独立表的请求或回合、预分配的 Blob）；方向规则禁止的引用；多态目标；由租约联查校验的租约持有节点；有意比目标保留更久的历史身份。
3. **删除规则**：每个外键都写明 `on delete`，默认 `restrict`。`cascade` 只用于父行的组成部分，应用删除父行时不另行删除它们；`set null` 只用于有意保留的历史行，例如定时任务运行记录的产出分支；`no action` 用于同一语句删除整棵自引用树等需要语句末检查的场景。空间所有者的成员资格和远端操作的来源执行外键还加了 `deferrable initially deferred`，默认在事务提交时核对。定义前用 `-- 语句末检查` 开头的注释说明检查时机和理由。Agent、环境的直授及环境的技能包、MCP 绑定是例外：外键声明 `cascade`，但资产可能只做软删除，服务在尝试物理删除前就清除这些关系。
4. **时间列**：每张表都有 `created_at timestamptz(3) not null default current_timestamp`，插入通常依赖默认值，台账等需要固定时刻的写入显式提供。原地更新（UPDATE 或 upsert）的表有同样定义的 `updated_at`，每条生产 UPDATE 都维护它；只插入的表没有 `updated_at`。业务判断使用语义时间列，不读取 `updated_at`；列表按最近更新排序除外。
5. **命名**：同一含义在全库使用同一列名（见[命名词典](#命名词典)），列名不重复所在表名，`_id` 后缀只用于身份。JSON 使用 `jsonb`，但 `plugin_configuration.config` 与 `plugin_credential.payload` 用 `json` 保留原文并检查键唯一性，列名不带 `_json` 后缀；SHA-256 摘要使用小写十六进制，类型和数据库格式检查以各列定义为准。
6. **不存冗余**：不保存恒等于其他列或可由其他列、其他表推导的值。例外仅限生成的外键辅助列（如 `model_group_member.group_kind`）、规范化名称键 `name_key`、为有界读取物化的计数（`harness_entry.path_*_count`），以及来源会变化时冻结的快照（注释写明快照）。不可变快照与可变状态分列存放。每个索引服务于生产查询或外键引用侧，不保留重叠索引。父表行会被生产代码物理删除的外键必须有以该外键列开头的索引；可空列用 `where <列> is not null` 的部分索引，`user_account` 只停用不删除，指向它的外键不要求；由查询 `pg_constraint` / `pg_index` 的测试保证，不维护手写清单。
7. **注释与字段文档**：每张表和每一列都有中文注释。各模块字段表的「类型」与 SQL 类型一致，「说明」与列注释逐字一致。

### 命名词典

| 含义 | 列名 |
| --- | --- |
| 账号 | `user_id`、`<角色>_user_id`（`owner_`、`actor_`、`created_by_`、`submitted_by_`、`yolo_enabled_by_`）；执行授权、停止回执与重建确认使用 `actor_id`，CLI 确认的接收者用 `recipient_id` |
| 会话、对话分支、条目 | `session_id`；`thread_id`、`<角色>_thread_id`；`<角色>_entry_id` |
| 执行环境 | `environment_id`、`<角色>_environment_id` |
| 集群节点（App 实例） | `cluster_node.id`；引用列 `cluster_node_id` |
| Daemon 进程实例 | `daemon_instance_id`、`<角色>_daemon_instance_id` |
| 协作空间（`space.id`） | `space_id`；定时任务直接指向空间根目录时用 `root_space_id` |
| 空间文件夹 | `folder_id`、`parent_id` |
| Blob、临时上传 | `blob_id`、`<角色>_blob_id`；`temp_upload_id` |
| 模型、Provider、Agent | `<角色>_model_id`、`provider_id`、`agent_id`、`subagent_id`；上游模型标识 `upstream_model_id` |
| 连接失效序号 | `authorization_epoch`、`<角色>_authorization_epoch` |
| 任务目标 | `target_kind`、`target_id` |
| 变体、生命周期、最终结果 | `kind`；`status`（一行有两套状态时用 `<阶段>_status`）；`outcome` |
| 原因码、失败详情、成功结果 | `reason`；`error`；`result` |
| 乐观并发与变更计数 | `version`、`<范围>_version`；另一行版本的快照 `<实体>_version` |
| 时刻、窗口结束、租约 | `<事件>_at`；`<用途>_until`；`<用途>_lease_token` 与 `<用途>_lease_until`（行本身是租约时为 `lease_token`、`lease_until`） |
| 幂等 | `idempotency_key`（分支命令按分支、键种类去重）、`request_key`（会话创建按空间、操作者、种类、作用域去重，定时任务创建按所有者去重，跨环境操作按源执行去重）、`request_hash`（各表约定的规范化请求或创建请求 SHA-256）、`request_id`（CLI 确认的预览请求号） |
| 摘要 | 内容摘要 `sha256`；用途摘要 `<内容>_hash` |
| JSON 内容 | 实体配置 `config`；类型化内容 `payload` |
| 名称 | `name`（被引用的标识名）、`title`（不用于引用的标题）、`description`（自由文本） |
| 顺序 | 可调整的同级顺序 `position`；不可变来源数组中的槽位 `<内容>_index`；追加顺序 `sequence` |
| 大小、时长、次数 | `<内容>_bytes`；`<内容>_ms`；`attempt` |

## 所有权、共享和放置

不同模块共享以下约定，具体约束以各表定义为准：

1. **业务身份**：账号、Space、Session、Thread、Entry、Environment、控制与执行、Blob 等 KK 业务 ID 使用正值 `bigint`，由应用分配；Java 使用 `Long`，对外 JSON 字段和路径使用规范正十进制字符串，不能用浮点数中转。关系表常用复合主键。`system_setting` 与 `system_identity` 的 `id` 各固定为 `1`；`snowflake_id_worker.worker_id` 是固定槽号，Entry 追加序号、版本与计数也不是业务 ID。
2. **非业务身份与令牌**：部署作用域 `system_identity.deployment_id`、节点与 Daemon 实例、路由和凭据代次、租约、请求幂等键、确认令牌和宿主临时文件句柄保留 UUID。部署 UUID 只隔离不同部署的同号对象，不作凭据。`resource://files/<UUID>` 的 UUID 是读取令牌，库内只存其摘要并关联数字 Blob ID。插件、上游模型、原生会话和 Git 提交等外部标识按各自类型保存。
3. **时钟**：租约与调度以数据库时钟为准：`statement_timestamp()` 取语句开始时间，需要检查即时状态的操作用 `clock_timestamp()`。JSON 内容的具体语义由写入模块校验。
4. **个人所有权与 NFKC 唯一命名**：个人资产表（`provider`、`model`、`agent`、`environment`）均带非空 `owner_user_id`，对外改名不影响内部 `(owner_user_id, id)` 复合外键关联。唯一名称键统一使用生成列 `lower(btrim(normalize(name, NFKC)))`；支持软删的表采用 `where deleted_at is null` 部分唯一索引，软删后立即释放同名名额。Agent 使用 `(owner_user_id, environment_id, name_key) nulls not distinct where deleted_at is null` 唯一索引：同一环境内名称唯一，不同环境允许同名；内置 Agent 的空环境视为同一分组，允许与本地 Agent 同名。
5. **跨表保护与删除顺序**：会话放置、定时任务等历史引用通过 `ON DELETE RESTRICT` 保护。删除时按以下顺序判断：
   - 在线环境、仍被活跃 Agent 引用的子代理不能删除。
   - [`EnvironmentRepository`](../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/environment/EnvironmentRepository.java) 先经 Work 检查 `durable_work.route_key`。该列没有外键，仍有待办依赖该环境时直接软删，不尝试物理删除。
   - 其余通过前置检查的环境和 [Agent](../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/catalog/definition/AgentRepository.java) 先建保存点（`SAVEPOINT`）尝试物理删除。遇外键冲突（`23503`）才回滚到保存点并软删，释放名称。环境还要清除注册令牌和绑定码，Agent 则解除默认模型和指向子代理的引用。
6. **同级排序与全局单次放置**：支持同级重排的会话与文件夹表使用 `UNIQUE NULLS NOT DISTINCT ... DEFERRABLE INITIALLY DEFERRED` 延迟唯一约束，允许在单事务内无冲突交换顺序。`space_session` 以 `session_id` 为主键，每个会话只能放在一个空间的一个位置，根级放置的 `folder_id` 为空。
7. **路径隔离与只存摘要**：正式对象存储与宿主机临时上传回执分别保存在 `storage_upload` 和 `temp_upload`，按表隔离。登录会话令牌、环境注册令牌与一次性绑定码在库内只存 SHA-256 哈希摘要，绝不落明文。

### 授权关系与保留期限

- `user_cli_confirmation` 将请求号和一次性验证码分开。用户只能以本人身份查看未确认请求并逐字确认，确认后仅存验证码摘要。有效期自请求起 5 分钟，重复请求替换旧请求号及验证码。同一事务内按执行、目标、名称、版本、接收者和范围核对并消费，业务回滚则消费也回滚。
- `space.owner_user_id` 必须引用同一空间内的成员。账号创建时一并建立普通空间，之后允许既不拥有也不加入任何空间。
- `schedule_creation` 以 `(owner_user_id, request_key)` 去重。任务删除后仍保留原 ID 和请求摘要。线程目标用 `(session_id, thread_id)` 复合外键绑定实际会话。
- `workbench_tab` 按用户而非空间保存标签顺序、布局和内容引用。标签可跨空间，保存分支或环境引用不授予访问权。焦点、滚动、草稿与连接租约不写入 `layout`。
- `agent_share` 和 `environment_share` 只记录用户直授。空间成员变化不增减直授。环境按位置关联同主技能包和 MCP 服务；同主校验由服务执行。
- `account_disable_sequence` 仅用于账号停用。`user_account.authorization_epoch` 初始为 0，只在启用转停用时更新。`environment_connection.owner_authorization_epoch` 与所有者当前值不符时，连接租约失效。
- `temp_upload_archive` 以 `(session_id, temp_upload_id)` 为主键，不引用有期限的 `temp_upload` 行。存档通过 `(session_id, blob_id)` 引用 `session_blob_ref`，随会话的 Blob 引用级联删除。

## 命令与历史约束

`harness_thread_command.payload` 仅在 `applied_entry_id` 为空时保留。已应用的命令指向历史条目，已取消的命令保留正文；`applied_entry_id` 与 `cancelled_at` 由 CHECK 约束互斥。通知正文不含 `message`：`JOB_RESULT` 必须携带 `job` 对象且不得带 `waitReminder`；`JOB_WAIT_REMINDER` 必须携带 `waitReminder` 对象且不得带 `job`。

`harness_job_wait` 单独保存等待提醒的回合预约，不是 Thread 或 Join 的状态。`harness_thread_join` 以 `terminal_entry_id IS NULL` 判定结果尚未冻结；按父线程检索未冻结结果使用仅覆盖这些记录的部分索引，按子线程检索使用完整索引。每条 Join 都有父线程，`final_answer_entry_id` 和 `delivery_command_sequence` 仅随 `terminal_entry_id` 出现。Join 不保存请求指纹；`harness_thread.request_hash` 仅 `USER` Thread 非空。

本地原生会话绑定保存准备结果（含运行时类型、版本、能力）和配置指纹；[本地驱动](../../server/harness/agent-local/src/main/java/fun/fengwk/kkstudio/harness/local/LocalAgentDriver.java)用规范化的准备结果（含平台提示）和本次执行的覆盖配置计算指纹，不另存技能清单或上下文哈希。Runtime 类型只在准备结果中保存一份。

### 插件授权时钟

`plugin_auth_attempt` 的覆盖写入视为一次新发起，同时重置 `created_at` 与 `updated_at`，发起、更新时间与 `expires_at` 取自同一数据库语句时刻，认领与消费也按数据库时钟判断是否过期；CHECK 约束要求 `expires_at` 晚于 `created_at` 且 `updated_at` 不早于 `created_at`。

### 消息内容与元数据

消息历史统一使用 message、assistantMetadata 与 toolResultMetadata 三个组件。原生工具调用保存在助手消息内容中，工具结果使用独立 TOOL 消息，结果的 `toolCallId` 与展示内容只保存在 `tool_result` 内容里；`toolResultMetadata` 仅保存 invocation/assistant 身份、`callIndex`、`status`、`reason` 与输入回执，合成结果由 `reason=HISTORY_CUT` 与缺失 `invocationId` 表达。平台提示词使用 SYSTEM 段落。

## Seed 与自动化验证

生产环境仅加载 `classpath:db/migration`（唯一基线 [`V1__schema.sql`](../../server/schema/src/main/resources/db/migration/V1__schema.sql)），预置系统设置与 256 个发号槽位，不预置账号、个人目录或空间。测试与本地隔离环境按需附加 `classpath:db/seed/<profile>`：

| 目录 | 文件与用途 |
| --- | --- |
| `disposable` | [`R__disposable_admin_seed.sql`](../../server/schema/src/main/resources/db/seed/disposable/R__disposable_admin_seed.sql)：预置公开本地测试账号 `kkstudio` / `kkstudio` |
| `e2e` | [`R__e2e_seed.sql`](../../server/schema/src/main/resources/db/seed/e2e/R__e2e_seed.sql)：预置测试账号的 Provider、Model、BuiltinAgent、测试 Environment 与工具审批覆盖（可与 `disposable` 联用） |
| `fixture` | [`R__fixture_seed.sql`](../../server/schema/src/main/resources/db/seed/fixture/R__fixture_seed.sql)：供集成测试加载离线 stub Provider、Model 与 Agent |

这些初始化脚本不预置协作空间。账号和目录数据使用固定数字 ID。

- **空库约束**：[`FreshInstallSchemaContractTest.java`](../../server/schema/src/test/java/fun/fengwk/kkstudio/schema/FreshInstallSchemaContractTest.java) 在隔离 PostgreSQL 17 中校验 `V1__schema.sql` 的完整表清单、表注释、指定约束与关键部分索引。新增约束时对照 [SQL 探针](../../server/schema/src/test/resources/fun/fengwk/kkstudio/schema/fresh-install-probes.sql) 检查非法写入是否被数据库拒绝。外键引用侧索引由测试直接查询系统目录核对。
- **隔离数据**：[`PricingSchemaContractTest.java`](../../server/schema/src/test/java/fun/fengwk/kkstudio/schema/PricingSchemaContractTest.java) 在各自空库中验证三类 Seed 的执行。

---

上级：[Server](README.md) · [系统设计](../system-design.md)
