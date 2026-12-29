# Schema

[`V1__schema.sql`](../../server/schema/src/main/resources/db/migration/V1__schema.sql) 定义 PostgreSQL 17 空库的初始结构。生产服务与隔离测试共用这份基线。业务判断由 Server 执行，数据库通过声明式约束保证数据一致性。`public` 下不创建自定义函数、存储过程或用户触发器。**修改基线或 Flyway 校验和不会更新已初始化的表结构。** 重建数据库前须确认操作范围并保留备份。

50 张业务表（不含 Flyway 历史表）分别由 ChatSpace、Platform Runtime 和 Work 写入。下表按用途列出表名；完整列定义见各模块的规格，`check.mjs` 核对文档列清单与 SQL 是否一致。

```mermaid
---
title: 写入归属
---
block-beta
  columns 1

  CS["Server L4 · ChatSpace（13 表）：chat_space*"]:::info

  block:plat["Server L3 · Platform Runtime（44 表）"]
    columns 1
    block:p3["Platform L3 · Harness 与 Driver（18 表）"]
      columns 3
      HR["Harness 适配与订阅（13）<br>harness_* · realtime_subscription<br>workspace_checkpoint"]
      DR["Driver 私有（5）<br>builtin_* · local_*"]
    end
    block:p2["Platform L2 · 核心业务域与临时上传（25 表）"]
      columns 3
      Acc["账号认证<br>2 表"]
      Sys["设置与传输身份<br>2 表"]
      Cat["个人目录<br>9 表"]
      Env["受管环境<br>2 表"]
      Plg["插件宿主<br>3 表"]
      Stg["对象存储<br>5 表"]
      ORC["临时上传<br>2 表"]
    end
    Cls["Platform L1 · 集群节点租约（1 表）：cluster_node"]
  end

  Wrk["Server L1 · Work（1 表）：durable_work"]:::ok
```

## 业务表清单

| 分区 | 表清单 |
| --- | --- |
| **ChatSpace（13）** | `chat_space`、`chat_space_member`、`chat_space_environment`、`chat_space_agent`、`chat_space_group`、`chat_space_session`、`chat_space_schedule`、`chat_space_schedule_creation`、`chat_space_schedule_run`、`chat_space_thread_operation`、`chat_space_thread_workspace`、`chat_space_delegation`、`chat_space_merge` |
| **Platform 的 Harness 适配（13）** | `harness_session`、`harness_entry`、`harness_thread`、`workspace_checkpoint`、`harness_control_authorization`、`realtime_subscription`、`harness_thread_command`、`harness_tool_invocation`、`harness_thread_join`、`harness_thread_stop_receipt`、`harness_execution_exit`、`harness_env_operation_exit`、`harness_shell_job` |
| **Driver 私有（5）** | `builtin_model_invocation`、`local_thread_binding`、`local_execution`、`local_subagent`、`local_subagent_item` |
| **临时上传（2）** | `temp_upload`、`temp_upload_archive`（`platform.temp` 写入） |
| **账号认证（2）** | `studio_user`、`login_session` |
| **系统设置与传输身份（2）** | `system_setting`、`system_identity` |
| **个人目录（9）** | `provider`、`model`、`model_group_member`、`model_group_cooldown`、`agent`、`agent_subagent`、`skill_repository`、`skill`、`agent_skill` |
| **受管环境（2）** | `environment`、`environment_connection` |
| **插件宿主（3）** | `plugin_configuration`、`plugin_credential`、`plugin_auth_attempt` |
| **对象存储（5）** | `storage_blob`、`storage_upload`、`storage_image_model_view`、`storage_object_cleanup`、`session_blob_ref` |
| **集群节点租约（1）** | `cluster_node`（Platform L1 集群租约） |
| **持久任务调度（1）** | `durable_work`（Work 模块独占写入） |

`harness_shell_job.deadline_at` 在登记时按创建时间加时限冻结，非空且不可修改；等待启动与运行共用这一期限。`idx_harness_shell_job_deadline(deadline_at, id)` 仅索引 READY/RUNNING 行，供环境无关的超期清扫使用；锁后复核有效租约，终态更新与删除 Work 在同一事务提交。

`harness_execution_exit.kind = JOB` 表示后台 shell 的 Daemon 退出事实：必须绑定环境且没有父执行，允许保存 `process.exec` 能力标识以便重新挂接。它与 `LOCAL_EXECUTION` 一样不能用 Studio 或本地所有者退出代替远端退出证据；放弃等待与撤权标记均保留在后续真实确认的记录上。

`harness_control_authorization` 在接纳事务内冻结账号、空间、Agent、委派链与环境。`harness_entry` 和 `harness_thread_command` 的 `identity` 字段只存控制目标 UUID。撤权先按冻结依赖筛选，再核对执行树归属与当前授权代次。与原 Thread 关联的延迟外键允许同一事务先写历史，提交时必须存在所属 Thread。

## 建表约定

全库表结构遵守以下约定。[`check.mjs`](../../scripts/dev/verify/repository/check.mjs) 检查外键方向、无外键说明、`on delete` 声明、时间列及其维护、注释和字段文档；命名与冗余由评审保证。

1. **外键沿模块依赖方向**：每张表只有一个写入模块。外键只能指向本模块或其 Maven 依赖模块拥有的表：Work 只引用 Work；Platform Runtime 引用 Platform Runtime 与 Work；ChatSpace 可以引用自身、Platform Runtime 和 Work。下层表记录上层实体时只保存 ID，例如 Platform Runtime 表中的 `space_id`。
2. **引用列与无外键说明**：引用列命名为 `[<角色>_]<实体>_id`，指向允许引用的表时必须建外键。不建外键的 `_id` 列，注释以「无外键：」开头并写明原因。只有以下几类可以不建外键：不在 PostgreSQL 中的身份（Daemon 实例、原生会话、类路径插件、上游模型、没有独立表的请求或回合、预分配的 Blob）；方向规则禁止的引用；多态目标；由租约联查校验的租约持有节点；有意比目标保留更久的历史身份。
3. **删除规则**：每个外键都写明 `on delete`，默认 `restrict`。`cascade` 只用于父行的组成部分，应用删除父行时不另行删除它们；`set null` 只用于有意保留的历史行，例如排期运行记录的产出分支；`no action` 只用于需要语句末检查的场景，即一条 DELETE 删除整棵自引用树，或同一语句级联删除引用行，定义前用 `-- 语句末检查：` 注释写明原因。同一关系只有一条删除路径：数据库级联或应用删除，二者不并存。
4. **时间列**：每张表都有 `created_at timestamptz(3) not null default current_timestamp`，插入通常依赖默认值，台账等需要固定时刻的写入显式提供。原地更新（UPDATE 或 upsert）的表有同样定义的 `updated_at`，每条生产 UPDATE 都维护它；只插入的表没有 `updated_at`。业务判断使用语义时间列，不读取 `updated_at`；列表按最近更新排序除外。
5. **命名**：同一含义在全库使用同一列名（见[命名词典](#命名词典)），列名不重复所在表名，`_id` 后缀只用于身份。JSON 一律使用 `jsonb`，列名不带 `_json` 后缀；摘要一律为 `char(64)` 小写十六进制并带格式检查。
6. **不存冗余**：不保存恒等于其他列或可由其他列、其他表推导的值。例外仅限生成的外键辅助列（如 `model_group_member.group_kind`）、规范化名称键 `name_key`、为有界读取物化的计数（`harness_entry.path_*_count`），以及来源会变化时冻结的快照（注释写明快照）。不可变快照与可变状态分列存放。每个索引服务于生产查询或外键引用侧，不保留重叠索引。父表行会被生产代码物理删除的外键必须有以该外键列开头的索引；可空列用 `where <列> is not null` 的部分索引，`studio_user` 只停用不删除，指向它的外键不要求；由查询 `pg_constraint` / `pg_index` 的测试保证，不维护手写清单。
7. **注释与字段文档**：每张表和每一列都有中文注释。各模块字段表的「类型」与 SQL 类型一致，「说明」与列注释逐字一致。

### 命名词典

| 含义 | 列名 |
| --- | --- |
| 账号 | `user_id`、`<角色>_user_id`（`owner_`、`actor_`、`created_by_`、`shared_by_`、`submitted_by_`、`yolo_enabled_by_`、`default_for_`） |
| 会话、对话分支、条目 | `session_id`；`thread_id`、`<角色>_thread_id`；`<角色>_entry_id` |
| 执行环境 | `environment_id`、`<角色>_environment_id` |
| 集群节点（App 实例） | `cluster_node.id`；引用列 `cluster_node_id` |
| Daemon 进程实例 | `daemon_instance_id`、`<角色>_daemon_instance_id` |
| 协作空间（`chat_space.id`） | `space_id` |
| 空间分组 | `group_id`、`parent_group_id` |
| Blob、临时上传 | `blob_id`、`<角色>_blob_id`；`temp_upload_id` |
| 模型、Provider、Agent | `<角色>_model_id`、`provider_id`、`agent_id`、`subagent_id`；上游模型标识 `upstream_model_id` |
| 授权序号 | `authorization_epoch`、`<角色>_authorization_epoch` |
| 任务目标 | `target_kind`、`target_id` |
| 变体、生命周期、最终结果 | `kind`；`status`（一行有两套状态时用 `<阶段>_status`）；`outcome` |
| 原因码、失败详情、成功结果 | `reason`；`error`；`result` |
| 乐观并发与变更计数 | `version`、`<范围>_version`；另一行版本的快照 `<实体>_version` |
| 时刻、窗口结束、租约 | `<事件>_at`；`<用途>_until`；`<用途>_lease_token` 与 `<用途>_lease_until`（行本身是租约时为 `lease_token`、`lease_until`） |
| 幂等 | `idempotency_key`（客户端去重键）、`request_hash`（各表约定的规范化请求或创建请求 SHA-256）、`request_id`（同时标识请求实体的客户端 ID） |
| 摘要 | 内容摘要 `sha256`；用途摘要 `<内容>_hash` |
| JSON 内容 | 实体配置 `config`；类型化内容 `payload` |
| 名称 | `name`（被引用的标识名）、`title`（不用于引用的标题）、`description`（自由文本） |
| 顺序 | 可调整的同级顺序 `position`；不可变来源数组中的槽位 `<内容>_index`；追加顺序 `sequence` |
| 大小、时长、次数 | `<内容>_bytes`；`<内容>_ms`；`attempt` |

## 所有权、共享和放置

不同模块共享以下约定，具体约束以各表定义为准：

1. **主键与时钟**：多数实体用应用生成的 UUID，关系表常用复合主键；`system_setting` 与 `system_identity` 分别固定为 `id = 1`。租约与调度以数据库时钟为准：`statement_timestamp()` 取语句开始时间，需要检查即时状态的操作用 `clock_timestamp()`。JSON 内容的具体语义由写入模块校验。
2. **个人所有权与 NFKC 唯一命名**：个人资产表（`provider`、`model`、`agent`、`environment`）均带非空 `owner_user_id`，对外改名不影响内部 `(owner_user_id, id)` 复合外键关联。唯一名称键统一使用生成列 `lower(btrim(normalize(name, NFKC)))`；支持软删的表采用 `where deleted_at is null` 部分唯一索引，软删后立即释放同名名额。Agent 使用 `(owner_user_id, environment_id, name_key) nulls not distinct where deleted_at is null` 唯一索引：同一环境内名称唯一，不同环境允许同名；内置 Agent 的空环境视为同一分组，允许与本地 Agent 同名。
3. **跨表保护与 `SAVEPOINT` 软删降级**：会话放置、排期等历史引用通过 `ON DELETE RESTRICT` 保护。在线环境、仍被活跃 Agent 引用的子代理不能删除。通过前置检查后，删除 Environment 或 Agent 时先建 `SAVEPOINT` 尝试物理删除；遇外键冲突（`23503`）则回滚到保存点并软删，释放名称。`durable_work.route_key` 不建外键，仍有 Work 要求该环境时直接软删。环境还要清除注册令牌和绑定码，Agent 则解除默认模型和指向子代理的引用。
4. **同级排序与全局单次放置**：支持同级重排的目录与分组表使用 `UNIQUE NULLS NOT DISTINCT ... DEFERRABLE INITIALLY DEFERRED` 延迟唯一约束，允许在单事务内无冲突交换顺序。`chat_space_session` 以 `session_id` 为主键，每个会话只能放在一个空间的一个位置。
5. **路径隔离与只存摘要**：正式对象存储与宿主机临时上传回执分别保存在 `storage_upload` 和 `temp_upload`，按表隔离。登录会话令牌、环境注册令牌与一次性绑定码在库内只存 SHA-256 哈希摘要，绝不落明文。

### 授权关系与保留期限

- `chat_space.default_for_user_id` 唯一，非空时 `archived_at` 必须为空。`version` 与 `tree_version` 分别记录空间配置和目录结构变更。
- `chat_space_schedule_creation` 记录排期创建事实，唯一键为 `(actor_user_id, space_id, request_key)`。它的 `schedule_id` 不设指向 `chat_space_schedule` 的外键，作为有意比排期定义保留更久的历史身份，在排期物理删除后仍保留并以 `deleted_at` 标记删除；指向 `chat_space` 的外键配有 `idx_chat_space_schedule_creation_space(space_id)`。
- `chat_space_agent` 和 `chat_space_environment` 用两组复合外键同时验证共享者是空间成员且拥有该资产。物理删除成员关系或资产时，数据库级联删除对应共享。
- `studio_authorization_epoch` 为账号停用、加入空间、建立共享和配置子代理关系分配序号。`studio_user.authorization_epoch` 初始为 0，只在启用转停用时更新。修改成员角色不改变加入序号；移除后重新加入、取消后重新共享都取得新序号。`environment_connection.owner_authorization_epoch` 与所有者当前值不符时，连接租约失效。
- `temp_upload_archive` 以 `(session_id, temp_upload_id)` 为主键，不引用有期限的 `temp_upload` 行。存档通过 `(session_id, blob_id)` 引用 `session_blob_ref`，随会话的 Blob 引用级联删除。

## 命令与历史约束

`harness_thread_command.payload` 仅在 `applied_entry_id` 为空时保留。已应用的命令指向历史条目，已取消的命令保留正文；`applied_entry_id` 与 `cancelled_at` 由 CHECK 约束互斥。通知正文不含 `message`：`JOB_RESULT` 必须携带 `job` 对象；`TASK_BUDGET` 只携带 `used` 和 `budget` 两个整数，不含 `job`。

`harness_thread_join.reminder_turn` 记录上次软预算提醒时的已用步骤数，初始为 `0`，每次提醒单调递增。`harness_thread_join` 以 `terminal_entry_id IS NULL` 判定结果尚未冻结；按父线程检索未冻结结果使用仅覆盖这些记录的部分索引，按子线程检索使用完整索引。每条 Join 都有父线程，`final_answer_entry_id` 和 `delivery_command_sequence` 仅随 `terminal_entry_id` 出现。Join 不保存请求指纹；`harness_thread.request_hash` 仅 `USER` Thread 非空。

本地原生会话绑定保存准备结果（含运行时类型、版本、能力）和配置指纹；平台说明与技能清单并入该指纹，不另存上下文哈希，Runtime 类型只在准备结果中保存一份。

`plugin_auth_attempt` 的覆盖写入视为一次新发起，同时重置 `created_at` 与 `updated_at`，发起、更新时间与 `expires_at` 取自同一数据库语句时刻，认领与消费也按数据库时钟判断是否过期；CHECK 约束要求 `expires_at` 晚于 `created_at` 且 `updated_at` 不早于 `created_at`。

消息历史统一使用 message、assistantMetadata 与 toolResultMetadata 三个组件。原生工具调用保存在助手消息内容中，工具结果使用独立 TOOL 消息，结果的 `toolCallId` 与展示内容只保存在 `tool_result` 内容里；`toolResultMetadata` 仅保存 invocation/assistant 身份、`callIndex`、`status`、`reason` 与输入回执，合成结果由 `reason=HISTORY_CUT` 与缺失 `invocationId` 表达。平台提示词使用 SYSTEM 段落。

## Seed 与自动化验证

生产环境仅加载 `classpath:db/migration`（唯一基线 [`V1__schema.sql`](../../server/schema/src/main/resources/db/migration/V1__schema.sql)），不预置账号、个人目录或空间。测试与本地隔离环境按需附加 `classpath:db/seed/<profile>`：

| 目录 | 文件与用途 |
| --- | --- |
| `disposable` | [`R__disposable_admin_seed.sql`](../../server/schema/src/main/resources/db/seed/disposable/R__disposable_admin_seed.sql)：预置公开本地测试账号 `kkstudio` / `kkstudio` |
| `e2e` | [`R__e2e_seed.sql`](../../server/schema/src/main/resources/db/seed/e2e/R__e2e_seed.sql)：预置测试账号的 Provider、Model、BuiltinAgent、测试 Environment 与工具审批覆盖（可与 `disposable` 联用） |
| `fixture` | [`R__fixture_seed.sql`](../../server/schema/src/main/resources/db/seed/fixture/R__fixture_seed.sql)：供集成测试加载离线 stub Provider、Model 与 Agent |

这些初始化脚本不预置协作空间。账号和目录数据用稳定 UUID 重复写入。[`FreshInstallSchemaContractTest.java`](../../server/schema/src/test/java/fun/fengwk/kkstudio/schema/FreshInstallSchemaContractTest.java) 在隔离 PostgreSQL 17 中校验 `V1__schema.sql` 的完整表清单、表注释、指定约束与关键部分索引；[`PricingSchemaContractTest.java`](../../server/schema/src/test/java/fun/fengwk/kkstudio/schema/PricingSchemaContractTest.java) 在各自空库中验证三类 Seed 的执行。

---

上级：[Server](README.md) · [系统设计](../system-design.md)
