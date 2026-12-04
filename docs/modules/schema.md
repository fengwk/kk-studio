# Schema 模块

[`V1__schema.sql`](../../schema/src/main/resources/db/migration/V1__schema.sql)
是 PostgreSQL 唯一的初始基线，定义当前表、列、外键、索引与 CHECK，不使用通知触发器。
Web 和集成测试使用同一份 Flyway 资源。模块提供 SQL 与契约测试，
依赖 scope 见 [`schema/pom.xml`](../../schema/pom.xml)。

## 加载 baseline 与 seed

各 profile 从唯一的 V1 baseline 初始化结构，再按 profile 加载 repeatable seed：

| profile | Flyway 资源 |
| --- | --- |
| prod | `classpath:db/migration` |
| dev | migration + [disposable admin seed](../../schema/src/main/resources/db/seed/disposable/R__disposable_admin_seed.sql) |
| e2e | migration + disposable admin seed + [e2e seed](../../schema/src/main/resources/db/seed/e2e/R__e2e_seed.sql) |
| canvas-test | migration + disposable admin seed + [canvas-test seed](../../schema/src/main/resources/db/seed/canvas-test/R__canvas_test_seed.sql) |

`prod` 不预置管理员或 Catalog。Web 启动时在 schema 初始化后为没有用户的库创建首个管理员，不修改现有账号。管理员配置见[首次安装](../operations/deployment.md#首次安装)。

`dev`、`e2e` 与 `canvas-test` 只用于隔离环境，使用公开测试账号 `kkstudio` / `kkstudio`。
`e2e` 还预置模型目录和受控审批规则，`canvas-test` 则加载测试栈设置。
[fixture seed](../../schema/src/main/resources/db/seed/fixture/R__fixture_seed.sql)
只供集成测试显式加载，提供离线 stub Catalog。seed 重复执行保持确定性。
`system_setting` seed 行是默认聚合的唯一事实源；测试用 `SystemSettingsTestFixture` 校验 codec 与数据库 seed 一致。

## 数据区域与维护入口

按 V1 的 `CREATE TABLE` 计，基线共 **46 张表**：共享存储 4 张，平台内核 17 张，目录、插件与 Driver 存储 12 张，产品 13 张（Canvas 7 张、Workspace 6 张）。这是数据库表数，不含索引、测试夹具或 Flyway 自己的历史表。

| V1 分段 | 表与事实 | 语义事实源 |
| --- | --- | --- |
| 1 共享基础 | storage_blob、storage_upload、storage_image_model_view、storage_object_cleanup：全局内容寻址、上传契约、图片档位模型视图与有界对象删除墓碑；`ref_count` 是 Blob 唯一生命周期事实 | [Storage](platform.md#storageblob-与-resource) |
| 2 平台内核存储 | `studio_user`、`login_session`；environment、environment_connection、cluster_node、system_setting；harness_session/entry/thread/thread_command/realtime_subscription/tool_invocation/execution_exit/thread_join/thread_stop_receipt；durable_work；session_blob_ref | [Environment](harness-environment.md)、[Harness Runtime](harness-runtime.md)、[Durable Work](work.md)、[Storage](platform.md#storageblob-与-resource) |
| 3 平台 Driver 存储 | provider、model（MODEL/GROUP 共用名称空间）、model_group_cooldown、agent、skill_package、skill_package_git_source；plugin_configuration、plugin_credential、plugin_auth_attempt；mcp_server、mcp_tool；builtin_model_invocation | [Platform Catalog](platform.md#catalog)、[Plugin 配置存储](platform.md#plugin-配置存储)、[Platform MCP](platform.md#mcp-server-与运行时工具目录) |
| 4 产品 | Canvas：canvas_document/group/node/resource/function_run/function_resource_pin/command_dedup；Workspace：workspace、workspace_member、workspace_folder、workspace_resource、workspace_schedule、workspace_schedule_run | [Canvas](canvas.md)、[Workspace](workspace.md) |

```text
storage_blob
  <-- storage_upload
  <-- session_blob_ref >-- harness_session
  <-- skill_package
  <-- canvas_resource

environment --0..1 environment_connection
cluster_node
system_setting

harness_session
  +--< harness_entry
  +--< harness_thread --< realtime_subscription
  |       +--< harness_thread_command
  |       +--< harness_thread_join
  |       +--< harness_thread_stop_receipt >-- harness_entry
  |       +--< harness_execution_exit（REMOTE 记录环境身份，不设到 environment 的外键）
  |       +--< harness_tool_invocation
  |       +--< builtin_model_invocation >-- harness_entry
  +--< session_blob_ref

canvas_document
  +--< canvas_group
  +--< canvas_node --? canvas_group
  |       +--< canvas_resource >--? storage_blob
  |       +--0..1 canvas_function_run
  |                   +--< canvas_function_resource_pin >-- canvas_resource
  +--< canvas_command_dedup

studio_user --< workspace_member >-- workspace
workspace --< workspace_folder --< workspace_resource
                                     +-- harness_session 或 canvas_document（二选一且唯一放置）
workspace --< workspace_schedule --< workspace_schedule_run
workspace_schedule --? durable_work('SCHEDULE', schedule_id)

```

`durable_work` 通过 `(target_type, target_id)` 表示各模块的调度目标，目标 ID 不设到具体业务表的外键；
可选的 `required_environment_id` 引用 Environment。Workspace 定时任务以 `workspace_schedule` 保存规则、时区和 NEW_SESSION/BRANCH/CONTINUE 目标；`run_as_user_id` 引用账号而非成员行，撤权后仍保留原执行身份。启用任务的待处理时间只保存在对应 `durable_work.available_at`，不在规则表重复保存。`workspace_schedule_run` 按 occurrence key 去重，记录触发/提交结果以及当次 `actor_user_id`，不代表模型完成状态。
Canvas Resource 与 pin 使用同画布外键，Run 保存 requestId，调度与租约保存在 `durable_work`。
父链区间、权限、workflow 合法性和输出完整性由应用验证。表、列的准确清单与约束名直接查 V1。
约束行为由 schema 模块的 fresh-install 探针在真实 PostgreSQL 上逐条验证。
Platform Driver 分段声明 `builtin_model_invocation`；`durable_work.target_type` 只校验
`^[A-Z][A-Z0-9_]{0,15}$` 的格式，不枚举各模块的类型常量。

## 账号关联与资源归属

V1 没有通用的“用户拥有资源”表。直接引用 `studio_user.id` 的外键一共五处，回答的是五个不同的问题：

| 外键字段 | 这条关系能证明什么 |
| --- | --- |
| `login_session.user_id` | 这次浏览器登录属于谁；它不是存放对话的 `harness_session`。 |
| `workspace_member.user_id` | 谁可以进入该 Workspace；与 `workspace_id` 组成主键，不表示谁拥有空间。 |
| `storage_upload.owner_user_id` | 谁能完成、取消或消费这次上传；受信服务端暂存时可为空，不表示谁拥有最终 Blob。 |
| `workspace_schedule.run_as_user_id` | 自动触发时以谁的身份提交；移除成员后身份保留，但其启用任务会暂停。 |
| `workspace_schedule_run.actor_user_id` | 本次采用的账号身份。自动到点由调度器触发，记规则当时的 `run_as_user_id`；手动「立即运行」记点击者。它不是触发来源，也不证明已提交或完成执行。 |

`workspace_resource` 是**内容放置**，不是用户授权表。它通过同空间的目录外键放置一个 Session 或一份 Canvas；Thread 的空间从 Session 推导。空间绑定的是同一份内容，而不是每人一份副本。上传被消费后，读取附件看当前成员资格和 Session/Canvas 的 Blob 持有关系，不看原上传者。系统插件后台根是[单独判定的例外](../workspace-membership.md#一条授权路径覆盖所有资源)。

环境和模型是**运行时使用的资源**，并未放置在空间目录：

| 资源 | V1 中的身份和引用 | 不表示什么 |
| --- | --- | --- |
| Environment | `environment.id` 是卡片 UUID，`name` 全局唯一；`workspace.default_environment_id` 是可空外键。`environment_connection.owner_node_id` 是当前持有连接租约的服务节点。 | 默认环境不是授权；持有连接的节点不是拥有主机的用户。没有环境的个人 owner、共享范围或空间授权行。 |
| Agent | `agent.name` 是全局主键。空间可引用默认 Agent，Session 的放置行固定 `agent_name`。Builtin 模型、工具、Skill 和子 Agent 的配置引用由应用解释。 | 引用 Agent 不代表空间拥有或能修改 Agent，也不授予 Provider 凭据。 |
| Model / Group | `model.name` 是单模型与模型组共用的主键。单模型以外键引用 `provider.name`；Variant 在单模型配置中，组成员在有序 JSON 中。 | 空间没有模型授权清单，也没有每人一套 Variant。 |
| Provider | `provider.name` 标识一条全局连接，凭据属于这条连接。每次 [Model attempt](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/model/DatabaseProviderResolutionService.java) 按所选 Provider 读取当前凭据。 | 没有个人密钥绑定、付款人或扣费账本；历史用量和读取时估算的价格不能当作个人账单。 |

因此，成员、放置、持有、执行人和目录引用都有各自清晰的约束。现有表足以表达“管理员配置一套全局目录、用户共享空间内容”，但**无法表达“这是我的环境，只有我和指定空间能用”**。要改变使用范围，不能只在列表上过滤或将默认值解释为授权。[成员使用路径](../workspace-membership.md#从登录到使用执行资源)说明这些区别在产品中如何体现。

## 类型与命名

- 账号、空间、环境、Session、Thread 和 Canvas 等实体使用 `uuid`。Provider、Model、Agent 等目录对象以名称为主键；成员、持有边和 Work 等关系使用与其语义相符的复合键。通用创建/更新时间列命名为 `created_at` / `updated_at`，连接心跳使用
  `last_seen_at`；业务时点列（如 `expires_at`、`registered_at`、`abandoned_at`）保留语义名。所有时间列均为 `timestamptz(3)`。
- 乐观锁统一 `bigint version`；`plugin_configuration.version` 与 `plugin_auth_attempt.config_version` 是配置 CAS 的同一代次。
- 租约令牌统一 `uuid`：`durable_work.lease_token`、`plugin_credential.refresh_lease_token`、`harness_execution_exit.owner_lease_token`、`storage_upload.cleanup_token`。
- 结构化载荷使用 `jsonb`；需要保留原始文本预算的 Plugin 配置使用严格 JSON object 的 `text`。

## 数据库兜底的不变量

实体 UUID 和业务版本由应用生成。复合外键保持 Entry 父链、Thread head、
Run 区间和节点资源属于同一聚合；Workspace 成员以 `(workspace_id, user_id)` 唯一关联空间与账号，成员资格不由管理员角色推导；文件夹与资源的 position 唯一约束为 `DEFERRABLE INITIALLY DEFERRED`，允许同一事务调整顺序并在提交时检查唯一性。CHECK 约束防御形状，业务授权与转换由 service 决定。
Agent、Environment 等目录名称的 canonical 化只在应用写入路径完成，数据库只兜底长度、首尾空白与 `/` 等形状约束。
所有外键为即时校验，删除依赖由应用按明确顺序处理；MCP 工具随所属 server 级联删除，`mcp_tool.name` 由数据库约束前缀 `mcp_<server_name>_` 与规范化小写段格式。

`login_session.token_hash` 是 bearer token 的 SHA-256 摘要，明文不入库；会话属于 `studio_user`，账号删除时级联删除，账号禁用和会话过期由认证查询拒绝。Plugin 配置每个 pluginId 一行，`version` 为正并以 CAS 推进。`values_json` 是 text：
数据库要求严格 JSON object、对象键唯一及最多 65,536 UTF-8 字节。应用按 Schema 校验并补默认值，
存储规范化的紧凑文本，同时逐值保留大整数、精确小数与超范围指数。秘密只在 `plugin_credential.payload_json` 中，
替换已存在的凭据时推进 `version`。每个新建凭据行由数据库分配独立的 `generation`，防止旧请求的拒绝回执命中删除后重建的凭据。
`plugin_auth_attempt` 每个插件至多一行：prepare 在锁定当前 `plugin_configuration` 行后记录该最新
`config_version`、region 与过期时刻，并只保存公开 authAttemptId 的摘要。认领时在配置行锁保护下核验版本与有效期，
将摘要替换为仅服务端持有的 claim 摘要；插件认证 handler 在事务外执行。最终事务再次核验 claim 摘要精确匹配、
配置版本未变且尝试未过期，再消费尝试并保存凭据。disconnect 同事务删除尝试与凭据，不推进配置版本。

Canvas Resource 的 blob/text 恰好一个非空，owner/index 成对且槽位唯一。
Run 以 node_id 保存当前/最后执行，数据库约束状态枚举；状态与错误字段的组合由应用校验，
调度与租约由 `durable_work` 持有；
INPUT/OUTPUT pin 保护执行资源生命周期。UNKNOWN 保留资源并等待核查，具体恢复见 Canvas Infra。
引用连线从 Function args 投影。

`harness_entry.entry_seq` 是数据库分配的追加序号（identity），同一 Session 内严格递增且父先于子，只用于创建序读取与 keyset 分页，不是业务身份。Harness 命令按 sequence 与 idempotencyKey 唯一，Thread 持有 `execution_control`（`RUNNABLE`/`STOPPED`）与 `input_through_sequence` 输入水位；`harness_execution_exit` 每个具体 Driver/Tool/Remote 代次一行，以不可变 identity（thread/invocation/attempt/lease/kind/parent）关联，保存 `UNCONFIRMED`、四类真实退出之一（`STUDIO_EXITED`、`OWNER_EXITED`、`REMOTE_ACKNOWLEDGED`、`NOT_STARTED`）或显式 `ABANDONED`，不随 Invocation 删除。`ABANDONED` 只带 `abandoned_at`，真实证据只带 `confirmed_at`；真实证据替换放弃时保留原 `abandoned_at`，两种时间都不得早于 `registered_at`，但彼此没有先后约束。仅 DRIVER/TOOL 可确认 `STUDIO_EXITED` 与 `OWNER_EXITED`，仅 REMOTE 可确认 `REMOTE_ACKNOWLEDGED`；`OWNER_EXITED` 只表示本地所有者已不可能继续执行，不是 finally、业务成功或远端停止的证明。REMOTE 代次必须携带 `environment_id`，DRIVER/TOOL 该列必须为 NULL。部分索引 `idx_harness_execution_exit_unconfirmed_remote` 支持按环境查询 `UNCONFIRMED` 远端代次。远端代次必须挂同 Thread/invocation/attempt/lease 的 TOOL 或 DRIVER 父代。Join 固定 `terminal_entry_id`/`final_answer_entry_id` 回执与交付坐标；Stop 在 `harness_thread_stop_receipt` 按 `(thread_id, stop_request_id)` 保存逐 Thread 回执；`(root_thread_id, root_stop_request_id)` 标识原始停止集合，联合索引支持按该根对检索并按 Thread 排序；取消计数与人工输入由命令表派生。
同一 Session 的执行根（`parent_thread_id IS NULL`）按规范化后的名称精确唯一，部分唯一索引 `uk_harness_thread_root_name` 裁决并发创建与重命名；冲突返回 HTTP 409、reason `THREAD_NAME_CONFLICT`。跨 Session 或子代理同名不受此约束，精确创建重放仍返回已有身份，不再次插入。
`agent.execution` 为可空 JSONB（应用写入必填）；非空对象恰含
`driver` 和对象类型的 `settings`。具体 settings、注册 Driver 和模型引用由应用校验，
Builtin 模型引用通过按 driver 过滤的索引与同事务行锁保护，不依赖数据库外键。
Work lease 成对，环境亲和性由各模块声明。Fill First 模型组的有序成员保存在 `model.group_config`，成员 Variant、立即降级状态码与
固定冷却秒数由应用 codec 校验；`model_group_cooldown` 只保存 `(组, 成员模型, 成员 Variant)`
的冷却截止时间和写入时的组版本。组配置变更使旧版本冷却不再参与选择。组本身没有价格列，
费用按实际执行的单模型配置读取。Harness 的 Entry `payload` jsonb 保存 assistant 用量（`stopReason` / `usage` / 可选 `decodeDurationMillis`）与压缩摘要等事实，schema 不设金额或价格列；费用由应用在读取时按当前 catalog 现算。
`environment.daemon_config` 必须是 JSON object；数据库只兜底这一形状，字段结构与取值由
应用 codec 在读写时严格校验（`studioUrl` 必填，`bashExecutable`、`lsp`、`proxyUrl` 可空），
非法数据在读取时明确拒绝。卡片备注保存在独立的 `note` 列，最多 512 字符，空值存为 NULL。
`environment.install_code_hash` 与 `install_code_expires_at` 成对出现（CHECK 约束同时为 NULL 或同时非空）：
前者只保存随机一次性安装 code 的 SHA-256 摘要，后者保存数据库时间下的 UTC 失效点（固定五分钟）。
签发按版本 CAS 覆盖旧值且不推进版本；兑换要求摘要匹配、严格未过期且目标 OS 合法，成功后原子清空两列、
轮换注册凭证摘要并推进版本；修改 `daemon_config` 或注册凭证的任何 UPDATE 在同一语句中清空它们，
只修改 `note` 不清空。该摘要不参与配置导出，不保存 code 明文。
`environment_connection.ready_metadata` 保存最近一次被接受的 READY `{daemonVersion, hostInfo}`
（hostInfo 只含 OS、架构、时区、用户名、HOME、临时目录），断线保留。
Environment 的当前运行状态与更新进度不入库：`appliedVersion`、`proxyUrl`、配置错误与更新进度只存在于
Daemon 内存与 Server 当前控制代际的缓存，不持久化更新历史与历史查询。

Blob 的 `ref_count` 是唯一生命周期事实：正数表示可用，零表示待删除；不另存状态字段。内容以 hash/size 和正引用部分唯一。
PENDING upload 的 candidate id 在 complete 创建 Blob 后才绑定真实外键；上传用 MIME 声明格式，不另存格式字段；四个图片尺寸同为空或同为正值，由上传契约校验。签发过预签名 PUT 的上传行在
`presigned_put_expires_at` 持久化最新签名失效时刻。对象清理墓碑与最后数据库事实消失同事务登记并携带
`retire_after`，后台在截止前复扫以清理迟到写入，在数据库时间达到 `retire_after` 后完成确认删除并按
CAS 条件移除墓碑；存储写入本身的阻断仍属于对象存储能力边界。

通知只作提交后回读/唤醒提示。应用推进 Thread/Canvas 版本事实，并由该写路径在同一事务内对数据库连接执行内建 `pg_notify`（提交后才投递，回滚静默）。
Plugin 配置与凭据写入也在同一事务发出 `plugin_changed`。
执行树与工具交互提示（`harness_thread_tree`、`harness_tool_interaction`）的 payload 定位真实执行根；环境失效提示 `environment_changed` 的 payload 是 Environment ID。它们同样由写入口发布，通知本身不推进、也不伪造任何 Thread version。恢复依赖权威行、poll 和租约，而非通知保存。

## 修改结构

当前 Schema 由唯一的 V1 baseline `schema/src/main/resources/db/migration/V1__schema.sql` 定义。数据库初始化、共享环境变更、维护窗口、备份保密与恢复步骤以
[共享数据库重建](../operations/development-and-testing.md#共享数据库重建) 为准。
本模块文档描述最终结构，操作指南负责数据库变更流程。
需要重建时，通过产品 YAML 同步保留配置，在空库应用当前 Schema 后导入；
UUID、行版本、连接和执行状态不随配置文件恢复，完整运行数据恢复依赖数据库与对象存储备份。
产品 YAML 不包含 Plugin 认证秘密；秘密保留与恢复需要数据库备份，不能只导出 YAML 后清空数据库。

新增 seed 数据放入对应 repeatable SQL，保持幂等并使用公开占位值。
并发或旁路写入可违反的不变量用 CHECK/unique/FK 兜底，策略校验保留在应用层。

## 测试入口

[`FreshInstallSchemaContractTest`](../../schema/src/test/java/fun/fengwk/kkstudio/schema/FreshInstallSchemaContractTest.java)
在隔离 PostgreSQL 执行 baseline，检查快照与 SQL 探针。
[Platform schema 测试](../../platform/runtime/src/test/java/fun/fengwk/kkstudio/platform/harness/persistence/postgresql)
覆盖精确表/列/外键/索引、非法事实、Blob 引用、删除语义和 seed 幂等。
命令和数据库测试基座见 [开发与测试](../operations/development-and-testing.md)。

上级：[系统设计](../system-design.md)。相关文档：[Platform](platform.md)、[Web](web.md)、
[Canvas](canvas.md)、[Workspace](workspace.md)。
