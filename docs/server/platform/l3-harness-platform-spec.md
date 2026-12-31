# L3 Harness 平台适配规格

排查一次发送，先用[接纳条件](#回合接纳与控制权限)核对身份和请求键，再以回执中的分支和命令序号跟踪[命令终态](#命令终态与停止回执)。已接纳但看不到进度时，先查[分支快照与待办](#快照执行树与待办投影)，确认仍有正在运行的尝试后再请求[追帧](#流式追帧准入)。

## 持久化表与锁阶梯

分支、工具调用和模型调用的 `updatedAt` 不倒退。状态转换取旧值与本次时间中较晚者，允许同一毫秒多次更新；直接提交更早的值会被拒绝。这不改写真实请求、失败或租约的时间。缓存写入用量按 TTL 秒数分组，键必须是规范正十进制字符串，不能用前导零或正号重复表示同一秒数。

核心持久化表定义于 [`V1__schema.sql`](../../../server/schema/src/main/resources/db/migration/V1__schema.sql)：

| 分组 | 核心表 | 职责 |
| --- | --- | --- |
| **公共历史与线程** | `harness_session`、`harness_entry`、`harness_thread`、`harness_thread_command` | 不可变分支树历史（含 `path_turn_count` / `path_tool_call_count`）、线程控制与 `yolo_enabled_by_user_id`、带 `submitted_by_user_id` 的命令邮箱 |
| **冻结执行授权** | `harness_control_authorization` | 接纳事务按 `control_id` 一次写入发起人、空间、Agent 与所有者、Driver、有效放置、委派链；Entry 与命令只保存引用。以原 Session／Thread 为锚，同根压缩子 Thread 可复用，不得跨 Session 或执行根借用。删除分支时，仍被同会话历史引用的记录只保留历史身份 |
| **工作区检查点** | `workspace_checkpoint` | 以 `turn_end_entry_id` 标识一次采集，记录提交或不可用原因；两者均空时仍待处理 |
| **工具、委派与实时** | `harness_tool_invocation`、`harness_thread_join`、`realtime_subscription` | 工具 8 态与审批/输入载荷、父子线程持久 Join 契约（`invocation_id` 为子代理工具调用或压缩分支的发起身份，无外键）、跨节点实时订阅租约 |
| **后台任务与等待** | `harness_shell_job`、`harness_job_wait` | Shell 任务登记、期限、取消意图与终态，结果已投递且远端退出已确认后删除；Builtin 等待预约按父 Thread 保存，不是运行状态 |
| **退出账本与停止** | `harness_thread_stop_receipt`、`harness_execution_exit`、`harness_env_operation_exit` | 停止回执、5 类物理执行退出账本（`DRIVER` / `TOOL` / `LOCAL_EXECUTION` / `JOB` / `REMOTE`）、跨环境操作证据（`execution_id` 关联通用退出事实，源环境经 `source_execution_id` 读取；退出生命周期列为 `status`） |
| **资源与归档**（引用边由 L2 `storage` 写入；临时上传和归档由 `platform.temp` 写入） | `session_blob_ref`、`temp_upload`、`temp_upload_archive` | 会话级 Blob 持有引用边、受管 Temp 附件归档映射 |
| **调度邮箱**（Server 基础层 [`server/work`](../../../server/work/pom.xml) 写权） | `durable_work` | 共享后台工作队列，Harness 使用 `THREAD` / `MODEL` / `TOOL` / `JOB` / `JOB_WAIT` / `LOCAL_EXECUTION` / `WS_CHECKPOINT` |
| **Driver 私有表** | `builtin_model_invocation`、`local_thread_binding`、`local_execution`、`local_subagent`、`local_subagent_item` | Builtin 每次调用的请求规格与检查点；Local 准入准备、原生会话绑定、回合对账账本与子 Agent 执行过程 |

**强制锁阶梯**（逆序加锁即刻拒绝）：

```text
前置 advisory 锁：task 准入（仅子任务接纳） → tree（根 Thread 数字 ID 升序）
行锁阶梯：Session → Thread → Command → Driver 私有行 → Tool → Shell Job → Work
```

- 命令写入、Entry 物化、工具成功提交、手工压缩与会话创建对 Session 取 `FOR KEY SHARE`；删除、重命名与从已有分支创建分支取 `FOR UPDATE`。
- 写入外键引用 Session 的行也会锁定 Session，因此这类事务须先取执行树锁，或在锁 Thread 之前先锁 Session。
- Join 交付与 Stop 只锁目标子树与直接父；整树读取锁定同根 Thread 并读取 Command，不额外锁 Model / Tool。
- `HarnessStore.readSnapshot` 使用只读 `REPEATABLE_READ` 事务，不取得上述行锁。无外层事务时自行开启只读快照事务；已有外层事务时仅允许其隔离级别为 `REPEATABLE_READ` 或 `SERIALIZABLE`，否则抛 `IllegalStateException`。同一 Store 的嵌套回调仍被拒绝。

退出证据与跨环境操作通过外键保留所引用的环境行；删除环境时若仍被引用，沿用软删除路径，不删除执行退出证据。`EXEC` 的源环境与回执环境必须不同，此跨表约束在登记时校验。

### 提交后动作与锁释放

[PostgreSQL 存储适配](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/store/PostgresqlHarnessStore.java)的写回调使用 `REQUIRED`、`READ_COMMITTED`。同一外层物理事务中，先后进入的 Store 写回调共享锁记录；结束一次回调不重置锁序。提交前运行工作区检查点钩子并重新抛出已记录的数据库失败。

`afterCommit` 必须在 Store 事务回调内登记，否则抛 `IllegalStateException`。动作按登记顺序执行，回滚不执行。区分两个时点：

- Store 自己开启事务：提交成功并清理回调上下文后、`transaction` 返回前执行。
- 加入 Spring 外层事务：等外层真正提交，在 Spring `afterCommit` 中以 `NOT_SUPPORTED` 挂起原连接和锁记录。动作再进入 Store 写事务时，必须重新取得物理锁，写入独立提交，不借用已提交事务的锁。

### 命令终态与停止回执

命令身份是 `(threadId, sequence)`，幂等约束是 `(threadId, keyKind, idempotencyKey)`。同一条排队命令能否先被应用，再由停止操作改成取消？

```mermaid
---
title: 命令终态
---
flowchart TD
  Q[排队 · 保留载荷] -->|写入应用条目| A[已应用 · 清空载荷]
  Q -->|停止取消| C[已取消 · 保留载荷]
```

两条路径互斥，终态只允许精确重放。已应用（`APPLIED`）固定 `appliedEntryId`；已取消（`CANCELLED`）固定成对的 `stopRequestId` 和 `cancelledAt`，即使取消时间相同也不得换绑另一次停止。

[命令批量更新](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/store/PostgresqlCommandStore.java)先去除完全相同的更新，再按分支 ID、序号升序检查整批，全部通过才开始写入：

1. 同一身份有不同更新时抛 `IllegalArgumentException`，包括同批改绑停止请求。整批均未写入，不是最后一条覆盖前一条。
2. 命令必须存在且已持有分支与命令锁。创建与取消时间须为毫秒精度。类型、键种类、幂等键、请求摘要、创建时间、提交人不可改，除应用时清空外载荷不变。
3. `QUEUED` 更新只能进入上述两种终态。首次应用的条目必须属于同一会话；通知要求通知内容完全相同，其他命令要求条目具有执行身份且归本分支所有。

停止请求的根是本次停止的目标分支，不一定是整棵执行树的根。写回执前须锁定涉及的分支，整组必须包含目标自身且请求 ID 匹配，不能越出目标子树或重复 `(threadId, stopRequestId)`。逐条核对取消命令总数以及可恢复输入的序号、幂等键和类型；若提供停止边界条目，也要校验该条目。整组通过才插入。只有 `USER_MESSAGE` 退回草稿，正文以命令表保存的载荷为准。

[停止回执读取](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/store/PostgresqlStopReceiptStore.java)先按 `(rootThreadId, rootStopRequestId)` 取本次停止的回执集合，再将每条回执的 `(threadId, stopRequestId)` **成对**批查取消命令，按分支、序号排序并按原键分组。不同分支可以使用相同 UUID，不能只按 UUID 查或把两列独立组合。另按单个分支列出回执时，按 `created_at` 升序，同一时刻按 `stop_request_id` 升序。

## 历史条目批写与按会话删除

[历史条目存储](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/store/PostgresqlEntryStore.java)按会话翻页与按分支读取增量使用不同的游标规则。`loadPageBySession` 要求 `limit > 0`，首屏游标为空，续页先将本会话内的 `afterEntryId` 换成 `sequence`，只取序号更大的条目，按序号升序返回。游标不属于该会话时报错，不像分支快照那样回退全量。

复制写入与整会话删除各在单个事务内完成：

**Fork 批写（`insertForkEntries(rootEntryId, entries)`）**：`rootEntryId` 必须是已写入目标 Session 的 `ROOT`，`entries` 为不含该 ROOT 的连续复制链。写入前以已读取的根节点加 `entries` 构造一次 `EntryPath`，校验同 Session、唯一 ROOT、父链连续、ID 不重复以及回合起止与 `TURN_END` 匹配；校验失败抛 `IllegalArgumentException`，不执行 INSERT。空列表不执行 INSERT。

逐节点累计从 ROOT 起算的 `path_turn_count` 与 `path_tool_call_count`，每批 **256** 行批量插入 `harness_entry`。任一批次发生主键、外键或其他完整性冲突时映射为完整性异常并回滚整个事务。事务内路径缓存只写根路径与复制链末端（head）完整路径，后续单节点追加复用末端路径。

**按会话删除 Entry（`delete(sessionId)`）**：先驱逐当前事务中属于该根 Session 的路径缓存项，再执行单条 `delete from harness_entry where session_id = ?` 删除该 Session 全部分支的 Entry 并返回删除行数。自引用外键 `fk_harness_entry_parent` 为 `ON DELETE NO ACTION`，由 PostgreSQL 在语句结束时检查。调用方须先清理引用这些 Entry 的外部行（Thread `head_entry_id`、命令、工具调用、模型调用与 Join 等）。

`SessionDeletion.deleteBranch` 以公开分支为入口，锁定执行树和涉及的 Session，复核删除范围，再删除关联的 Join、命令、停止回执、工具、Shell 任务、Driver 私有行、退出记录与 Thread 行。同一 Session 还有其他执行根时，[删除分支行前](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/store/PostgresqlThreadStore.java)将原 `thread_id` 移至 `history_thread_id`，只供解析历史作者，不能再作为执行授权。[历史裁剪](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/store/PostgresqlEntryStore.java)清除不再可达的条目及失去引用的历史身份；最后一个公开分支删除时才释放该会话引用、删除全部 Entry 和 `harness_session`。独立 Fork 的历史不随来源删除。外键冲突回滚整个事务。

## 执行准备与任务分发

### 技能库与同步

`/api/platform/skill-packages` 仅管理登录用户的包。`GET` 列表与 `GET /{id}` 详情返回包定义、版本、令牌配置态和 `envKeys`，不返回令牌或变量值。

- `POST /preview` 接收 `packageId`、`repository`、`branch`、`accessToken`、`includePatterns`。新增必填地址（`owner/repo`、HTTPS 或 SSH 形式，统一为 HTTPS），分支缺省或为空取默认分支，令牌可省略或 SET。已有包按 ID 读取，地址不可改（`SKILL_REPOSITORY_ADDRESS_IMMUTABLE`），分支缺省或为空沿用现值，令牌也可 SET 或 CLEAR。预览返回仓库、分支、提交、版本、模式与技能列表。
- `includePatterns` 最多 128 项，去重后按技能名称整串匹配，区分大小写，取并集。`*` 匹配任意长度、`?` 匹配一个 Unicode 码点，其他字符按字面匹配。新建省略或显式传空数组取 `*`，更新省略沿用。模式与包名均限 1–128 码点，拒绝首尾空白、控制符及行段分隔符；包名另保留 `builtin`（不分大小写）。
- `POST` 保存另传 `name`、`commitId`（40 或 64 位小写十六进制），可传 `description`（最多 4096 个 UTF-16 单元，禁 NUL）、`env`（按键 `SET`、`KEEP`、`CLEAR`）。仅更新必传 `expectedVersion`。重新拉取发现提交不符报 `409 SKILL_REPOSITORY_CHANGED`；未匹配任何技能拒绝保存。每位用户的包名和仓库地址分别唯一。
- `DELETE /{id}?expectedVersion=` 在锁内复核版本，仍被环境引用报 `409 SKILL_PACKAGE_IN_USE`，删除成功释放 Blob 引用并返回 204。
- 拉取限时 120 秒，校验公网地址后固定 DNS 结果，禁用代理、重定向和宿主凭据。等待 DNS 时超时或被中断，调用方立即收到 `SKILL_SOURCE_TIMEOUT` 或 `SKILL_SOURCE_CANCELLED`。
- 每个节点有 4 个仓库读取名额，全部占用时新请求立即返回 503 `SKILL_SOURCE_BUSY`。每次读取占用一个名额，直至读取退出且已提交的 DNS 查询结束（成功或失败）。
- 下载限制 64 MiB，展开最多 128 MiB、4096 个文件、12 层目录、128 个技能。每个技能最多 512 个文件和 16 MiB，`SKILL.md` 最多 64 KiB。临时目录在读取结束时删除。
- [包服务](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/catalog/skill/SkillPackageService.java)在事务外读取提交树并暂存 ZIP。写事务锁所有者、复核版本，锁定暂存上传和涉及的 Blob，写入包、保留新引用、删除暂存记录；更新时释放旧引用并通知引用环境刷新配置。

**同步到宿主。** [连接节点](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/orchestration/relay/SkillRelay.java)在事务外等待宿主清单，按环境当前绑定计算计划。按 ID 对照名称、大小、SHA-256，缺失或不匹配的包传输安装，未选包不保留。单包上限 40 MiB；无效包、不可用包、安装失败分别为 `SKILL_PACKAGE_INVALID`、`SKILL_PACKAGE_UNAVAILABLE`、`SKILL_INSTALL_FAILED`。只读清单限时 30 秒，同步限时 180 秒，跨节点调用各多留 30 秒。超时报 `SKILL_SYNC_TIMEOUT`，不自动重放。

### 本地 Agent 的目标与技能

创建空会话、保存定时任务及准备执行时，Local 目标必须匹配 `agent.environmentId`，绑定错误返回 `LOCAL_ENVIRONMENT_MISMATCH`。权限仍分别核验。[回合准备](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/task/TurnPreparation.java)对有环境的 Builtin 非压缩回合读取宿主规则和技能上下文。Local 探测原生运行时，不请求项目技能清单；保存运行时版本、设置、能力和平台提示，不改写原生技能发现。显式原生权限参数使 `approvals` 为假。准备结果随回合保存在 `local_thread_binding`，首轮运行中即可读取能力，配置指纹变化时不续接或压缩旧会话。线程快照只在当前或最近一次自有回合由 Local 执行时返回这些能力。另选的模型由 Local 驱动在生成计划时应用，不写入准备结果。压缩要求 `compact` 能力，否则 `MANUAL_COMPACTION_UNAVAILABLE`。准备后在写事务中复核发起人、空间、位置和目标，不符报 `TURN_AUTHORIZATION_CHANGED`；其余选择或环境配置变化报 `TURN_SELECTION_CHANGED`。

### `WorkTargetType` 锁序与职责

| `WorkTargetType` | 归属 | 环境亲和 | 锁 `rank` | 职责 |
| --- | --- | --- | --- | --- |
| `THREAD` | `harness-runtime` | 否 | `0` | 消费命令邮箱、推进回合、合并工具批与压缩规划、结算 Join 与 Stop |
| `MODEL` | `harness-agent-builtin` | 否 | `1` | 驱动 Builtin 模型流式调用、检查点落盘与模型组重试降级 |
| `TOOL` | `harness-runtime` | 允许 | `2` | 派发内置/宿主/委派工具，处理审批、问卷、超时与终态写回 |
| `JOB` | `harness-runtime` | 必须 | `3` | 由持有目标环境连接的节点启动或重新挂接后台 shell，并提交任务终态 |
| `JOB_WAIT` | `harness-runtime` | 否 | `5` | 检查等待预约，仍符合条件时才投递一次提醒 |
| `LOCAL_EXECUTION` | `harness-agent-local` | 必须 | `30` | 向目标 Daemon 发起单次 `START`、订阅流式记录、对账控制与进程退出 |
| `WS_CHECKPOINT` | `platform/runtime` | 否 | `1000` | 以回合结束 Entry 为目标，采集托管工作区检查点；延后登记的 Work 排在业务 Work 锁之后 |

## 资源读取与跨节点推送

| 子域 | 精确限额与契约 |
| --- | --- |
| **模型图片物化** | 支持 `720P` / `1080P` / `ORIGINAL` 档位；单文件原始字节 ≤ **100 MiB**；单请求累计 data URI 字符数（含 MIME 前缀与 Base64 载荷）≤ **167772160 个字符** |
| **受管文件窗口读** | `TextReadWindow` 单次读取 `resource://files/<uuid>` ≤ **2000 行**且正文 ≤ **51200** 个 UTF-8 字节，自动判定二进制 |
| **跨节点实时缓冲** | 载荷 UTF-8 > **7900 字节**时暂存产生节点缓冲（单事件 ≤ **2 MiB**、最多 **256** 条、总计 ≤ **64 MiB**、有效期 **30 秒**），发紧凑 `REFERENCE` 经 `NodeRpc` 回拉，失败退化为 `RESYNC`。每个接收节点最多同时处理 **32** 个对话分支的回拉，另可排队 **1024** 个分支；队列满时拒绝新分支的回拉（`RESOLVER_REJECTED`），仅对该分支触发 `RESYNC`。 |
| **Relay / P2P 授权** | Connection grant 与 `file` / `exec` / `ide-data` stream grant 租期 **10 分钟**，每 **60 秒**续期 |

受管资源读取在同一个短只读事务中先校验会话持有关系，再查询 Blob 元数据并确认其为 `ACTIVE`。文本分支在该事务结束后读取 S3 对象流，临时引用的增加与释放各用独立短事务。媒体分支只返回引用，不读取对象内容。

### 模型内联读取与中断

[内联读取器](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/model/ProviderInlineBlobReader.java)按 Blob ID、媒体类型和字节数合并可缓存的并发读取。默认缓存单项权重上限 **8 MiB**，总权重 **100 MiB**；超过单项权重的读不缓存。命中缓存或复用已下载字节仍须满足本次内联预算。

下载默认共用 **2** 个许可。取得许可后为存储读取设置 **30 秒**期限，成功、失败或超时均释放许可。等待许可或同键结果时被中断，恢复中断标记并抛 `IllegalStateException`，不取消其他调用方在做的读取。共享读取失败时先移除缓存项，再把原失败交给等待者，下一次调用可重新读取。

### 实时消息积压与订阅关闭

- **跨节点回拉。** [实时总线](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/realtime/RealtimeBus.java)忽略本机产生的通知。引用回拉期间，同分支后续通知按到达顺序排队。入队前已有 **256** 条时保留队首，以 `LANE_OVERFLOW` 的 `RESYNC` 替换其余积压，再加入新通知。引用过期、内容不属于目标分支或回拉失败时只通知该分支重读；无法解码通知时要求本机所有订阅重读。
- **向浏览器投递。** [Web 订阅方](../../../server/web/src/main/java/fun/fengwk/kkstudio/web/events/ClientEventSubscriptions.java)对过大的分支或树快照改发 `snapshot-ref`。成功入队或同一分支投影的重复提示被合并，算作接受投递；发送队列满触发 `BACKPRESSURE`，已关闭或投递失败返回未接受，不推进该订阅游标。接受投递不证明浏览器已收到。
- **解绑。** [事件源](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/realtime/PostgresqlRealtimeEventSource.java)关闭单个订阅时先禁止新回调。在同一事件源的回调内解绑自己或其他订阅，不等在途回调，避免两个背压处理互相等待。回调外关闭则等待该订阅在途回调结束；等待被中断仍完成等待，随后恢复中断标记。

## 执行与数据流授权

### 执行资格与授权代次

[执行授权检查](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/access/ExecutionGrants.java)按冻结的回合身份查询当前事实，不比较业务授权代次。账号停用序号只用于区分连接资格，不能代替执行检查；远端执行代次用于标识一次实际派发。

- 发起人、Agent 所有者和环境所有者必须存在且启用。发起人仍是目标空间成员，资产未删除且归属匹配。
- 非自有根 Agent 与每个非自有环境均须直接共享给发起人，不要求资产所有者加入目标空间。委派链每条边都要存在，各 Agent 同属原所有者；不要求子 Agent 单独共享。
- 回合失权按 `ACCESS_REVOKED` 停止。若复核时资格已经恢复，不因曾被撤销而停止。跨环境操作另查额外目标与复制来源；只有这些环境失权时只标记该次执行，不关闭仍有资格的回合。

**复核时机与范围**

定期复核只对疑似失权的执行根开启停止事务。取得执行树与分支锁后重读回合身份及依赖。

1. 源事务提交后，Studio 模块（`@Order(20)`）和 Harness（`40`）的匹配监听器安排本机任务。Harness 在独立短事务中处理撤权，提交后发出取消信号，不等待真实退出。
2. `kk-studio.harness.runtime.workers-enabled=true` 时，Server 启动定期复核，首次延迟 1 秒，每轮结束 1 秒后取下一页，按根 ID 轮转，每页至多 32 个执行根。候选来自 `THREAD` 任务、未应用输入、活跃模型调用、未结束 Local 回合、未结算工具、后台任务或 Join，以及未标记失权的 `UNCONFIRMED` 执行和 `ABANDONED` 远端执行。
3. 每页在一个 `REPEATABLE_READ` 只读事务内批量核对身份与授权，不锁定正常执行根。事件与定期复核都从分支头定位正在执行、等待继续或已排队的回合，不遍历历史回合。尚未退出的执行按登记时关联的起点节点核对，不能用分支当前回合替代。
4. [定期复核](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/task/HarnessExecutionEligibilitySweep.java)读取页面失败时不移动游标。逐根处理前发现中断即返回，否则先推进游标再检查是否可疑；单根复核失败记录告警并继续。完整处理不足 32 项的一页后才从头轮转。

### 流级授权复核

- **账号停用**：目标节点在同一轮检查已登记授权、等待 Daemon 确认的授权及本地记录为停用的账号，每批最多 **128** 个账号。启停通知只请求提前读取账号状态；同一账号在读取期间收到新通知时丢弃该读结果。确认停用后，本机拒绝该账号的新授权并撤销已有授权；等候确认的授权若在停用期间确认，则补发撤销。账号查询异常时保留现有停用保护；确认启用后可签发新授权，原登录会话仍须单独有效。
- **原登录会话与执行授权**：目标节点在一轮结束 **15 秒**后检查本地 Grant Registry。浏览器文件与 IDE 授权必须仍属于同一个未过期登录，账号必须仍启用。每个 Daemon 实例在同一次加锁读取中取得已登记授权及等待确认的账号，另纳入本机记录的停用账号。每批一次读取账号资格及该批浏览器账号的有效登录会话；同一轮复用这些结果，不跨轮保留查询结果。执行、操作与环境资格分别按执行 ID、操作 ID 和操作者／环境／空间复用。跨环境复制的读、写两端均要求原执行及已登记操作有效，并要求操作者仍可使用复制的两个环境；远端 `exec` 还核对登记目标实例和环境使用资格。
- **文件访问**：周期检查在上一轮周期检查结束 **30 秒**后运行，沿用签发时的回执读取或上传资格校验。文件复核由独立单线程执行，不占用 P2P 与 Temp 的计时线程。空间权限变更和环境删除通知只请求复核，执行中的一轮之外最多等待一轮通知复核；检查失去访问资格的文件时也包含非活跃持有者。登出和停用仍触发快速撤销，非活跃文件不续期。
- **停止续期**：权威查询拒绝时停止续期并尝试撤销。查询异常时，相关持有者暂停续期；文件复核只把持有者标记为不在场，不尝试撤销。浏览器和执行复核各按实例批量更新续期标记，只更新本轮有结论且该实例仍有流的持有者，不恢复已结束或停用的持有者。执行持有者的续期标记由同一持有者共享，任一条未通过时暂停，待剩余授权通过复核后才恢复。浏览器登录查询失败后须重新签发才恢复续期。撤销未送达时，已下发的授权按最后一次续期后的 **10 分钟**租期到期；该租期不包含发现失权、排队或已发出的续期，复核间隔也不是最大撤销延迟。

## `/api/harness` HTTP 端点

请求校验见[请求转换器](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/http/HarnessRuntimeRequestMapper.java)，响应字段以[快照定义](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/dto/HarnessThreadSnapshotDTO.java)与[响应映射](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/response/HarnessRuntimeResponseMapper.java)为准。

| 分类 | 端点（前缀 `/api/harness`） | 用途 |
| --- | --- | --- |
| **回合与视图** | `POST /threads/{threadId}/turns`、`GET /threads/{threadId}`、`GET /threads/{threadId}/tree`、`GET /threads/{threadId}/local-models`、`GET /actor-threads` | 提交回合（必带 `Idempotency-Key`）、读线程快照（`afterEntryId`）与执行树、查 Local 模型、列当前用户最近执行根 |
| **控制与恢复** | `PUT /threads/{threadId}/yolo`、`POST /threads/{threadId}/stop`、`POST /threads/{threadId}/jobs/cancel`（请求体 `{controlId, source, jobId}`）、`GET /threads/{threadId}/compaction-availability`、`POST /threads/{threadId}/compact`、`POST /threads/{threadId}/executions/{executionId}/abandon` | 切换免审批、停止回合（精确 CAS）、停止单个后台任务、检查并触发手动压缩、显式放弃未确认退出账本 |
| **人工交互** | `PUT /threads/{threadId}/tool-invocations/{toolInvocationId}/approval`、`POST /threads/{threadId}/tool-invocations/{toolInvocationId}/input`、`GET /interactions`、`POST /threads/{threadId}/local-turns/{runId}/question`、`PUT /threads/{threadId}/local-turns/{runId}/approvals/{approvalId}` | 审批写/执行工具、提交问卷（`ANSWER`/`DECLINE`）、聚合待办交互、提交 Local 原生问题与审批决定 |
| **原生子 Agent** | `GET /threads/{threadId}/local-subagents`、`GET /threads/{threadId}/local-subagents/content` | 列出原生子 Agent、增量读取执行过程 |
| **资源访问** | `GET /files`、`POST /files/download-url`、`POST /files/preview-url` | 登录后传 `fileToken` 查询参数，读取受管资源或签发短期下载／预览地址 |
| **SYSTEM 正文** | `GET /sessions/{sessionId}/entries/{entryId}/system/{section}` | 按冻结身份和段落归属读取已保存正文 |
| **Builtin 调试** | `GET /builtin/threads/{threadId}/request-summary`、`GET /builtin/sessions/{sessionId}/entries/{entryId}/provider-request`、`POST /builtin/threads/{threadId}/stream-catchup` | 读取请求摘要与历史输出前的请求摘要（不含提示词、工具定义或冻结请求正文），主动触发检查点追帧 |

### 回合接纳与控制权限

业务 ID 在 Java／数据库为 `Long`／`bigint`，在 Harness JSON、路径和查询参数中用规范正十进制字符串（无符号、前导零或空白，范围 `1..2^63−1`），包括 `threadId`、`sessionId`、`controlId`、`invocationId`、`executionId`、`runId`、`entryId`、`agentId` 和 `modelId`。不要用 JavaScript 数值转换后再传。幂等键、`stopRequestId`、`decisionId`、问卷提交键及文件读取凭据 `fileToken` 保留 UUID；`jobId` 按来源解释，Local 原生标识不转为业务号。`deploymentId` 是部署 UUID，不是环境 ID，可由 `GET /api/auth/deployment` 获取。版本和序号不作业务身份使用。

操作者取自登录身份。能读快照不代表能控制执行。进入 Harness 锁序前，[使用权检查](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/access/SpaceAccess.java)先锁操作者与资产所有者账号，再按空间 ID 锁成员关系，按类型和 ID 锁资产，按父、子 Agent ID 锁委派关系，最后锁非自有资产的共享关系。平台随后锁定会话所在空间、环境和工作目录的对应记录。

使用权检查发现账号停用、缺少成员资格、资产已删除、缺少必要的共享或委派关系时返回 404。发现资产所有者在加锁前后变化返回 409 `ASSET_OWNER_CHANGED`。

| 请求 | 必填条件与结果 |
| --- | --- |
| 新回合 | `Idempotency-Key` 为 UUID，正文含 `contents`、`expectedHeadEntryId`、`agentId`，可带 `modelOverride`。分支头不符报 `TURN_HEAD_CHANGED`。合法重试返回原接纳回执，改用同一键提交不同请求报 `IDEMPOTENCY_KEY_REUSED`。HTTP 200 返回 `{sessionId, threadId, commandSequence, controlId}`，不等于已执行 |
| 追加消息 | 同样要求幂等键。正文只传 `controlId` 与 `contents`，不得混入新回合字段。已接纳的追加可在重新授权检查通过后重放回执；否则目标不活跃报 `TURN_TARGET_INACTIVE` |
| 手动压缩 | 只对执行根开放。空闲时传 `expectedHeadEntryId`，按新执行授权；活跃时传 `controlId`，按原回合授权。两字段必须且只能提供一个，接纳返回 202 |
| 切换免审批 | 必传 `yoloEnabled`。不带 `controlId` 时检查分支所在空间和环境使用权；带 `controlId` 时检查原回合授权。新执行根默认关闭免审批 |
| 停止 | 提交 `controlId`、`stopRequestId`、非负 `expectedVersion`。首次停止按分支版本比较，冲突原因 `STALE_VERSION`。同一停止请求先核对目标回合并重放已有回执，不再比较当前版本。成功返回 202 |
| 取消单个后台任务 | 正文必传 `jobId`、`source`（`KK` 或 `NATIVE`）与 `controlId`。`KK` 任务包括后台 Shell 和子 Agent；原生任务 ID 由其驱动解释。HTTP 先检查分支可见性，再由内核在树锁内核对任务和操作者；204 不证明任务已经退出 |
| 放弃退出确认 | 路径指定 `executionId`，正文传非负 `expectedVersion`。可指向子任务，按该执行原身份授权。首次放弃要求分支已停止且版本匹配；已放弃或已确认退出可重复提交 |

**原回合身份预读。** 指定 `controlId` 的免审批切换、停止以及工具审批和问卷提交，在进入 `READ_COMMITTED` 授权锁事务前，先调用 `requireThreadTurnIdentity(threadId, controlId)` 在只读 `REPEATABLE READ` 快照中无锁解析目标 Thread 的回合身份。解析先核对当前活动执行身份（`controlId` 相等时命中），否则沿当前 `headEntryId` 路径查找执行节点（`TURN_START`、`COMPACTION_START`、`NATIVE_LAUNCH`、`NATIVE_TERMINAL`），要求 `ownerThreadId` 等于该 Thread、`identity` 非空且 `identity.controlId` 相等。子 Thread 的活动回合可被指向子 Thread 的请求命中；根 Thread 不能使用子 Thread 的 `controlId`，继承自其他 Thread 的执行节点也不匹配。Thread 不存在返回 404，无匹配身份返回 409 `TURN_TARGET_INACTIVE`。预读不加行锁，也不授予执行权限；随后在锁事务内锁定当前使用权并执行原命令。

[原回合授权](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/access/HarnessTurnAuthorization.java)也适用于审批、问卷和 Local 原生问题。非发起人在该检查中得到 404。锁定当前使用权后，若空间、Agent 所有者、执行环境及其所有者、工作目录不再匹配，返回 409 `TURN_AUTHORIZATION_CHANGED`。委派任务检查根 Agent 共享和沿途每条委派关系，不要求逐个共享子 Agent。

**停止范围：** 仍检查发起人、当前使用权和原身份对应的资产与位置。HTTP 停止子 Thread 时，用执行根做放置授权，实际停止范围仍是请求中的 Thread 及其后代。Local 已发出的执行仍可观察和对账退出。

### 消息正文与附件

`contents` 必须为非空数组，不得有 `null` 元素。按 `type` 选择字段：

| 类型 | 字段与约束 |
| --- | --- |
| `TEXT` | 非空白 `text` |
| `ATTACHMENT` | 正十进制字符串 `uploadId`，可带 `imageTier` |
| `RESOURCE` | UUID `fileToken`、非空白 `name`，可带 `preview` 和 `imageTier`；不是 Blob ID |
| `TEMP_ATTACHMENT` | 正十进制字符串 `receiptId`；不接受宿主路径或 `managedEntryId` 代替 |

[`imageTier`](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/dto/HarnessImageInputTier.java) 的 JSON 值为 `720P`、`1080P` 或 `ORIGINAL`，不传 Java 枚举名 `P720`、`P1080`，图片缺省使用系统设置 `storageMedia.imageTier`；真实 MIME 非图片时不保留档位。正式文件 URI 为 `resource://files/<fileToken>`。浏览器用 `/api/harness/files?fileToken=…` 读取（可附 `download=true`），实际开始传输前再次核对原登录和文件凭据。执行内读取仍按会话持有关系授权，不以 URL 中的凭据替代执行资格。

### 临时附件消费与归档

[回执存储](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/temp/TempUploadReceiptRepository.java)只认 `expires_at > statement_timestamp()`，相等即过期。清理已消费及未消费的过期行时，按过期时间、ID 升序，每批最多 **16** 条，跳过已锁行，不访问宿主或对象存储。

[消费服务](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/temp/TempUploadReceiptService.java)先锁有效回执，再核对发送绑定（不匹配报 403 `TEMP_RECEIPT_BINDING_MISMATCH`），再检查是否已消费（409 `TEMP_RECEIPT_CONSUMED`）。更新消费记录时重新判断有效期；锁不到有效记录或条件更新未命中均报 404 `TEMP_RECEIPT_UNAVAILABLE`。读取已授权快照时若行仍在但已过期，报 404 `TEMP_RECEIPT_EXPIRED`。

`GET`／`POST /api/spaces/{spaceId}/sessions/{sessionId}/temp-attachments/{receiptId}/archive` 查询／创建归档，返回 `{archived}`；`GET` 同一路径加 `/download` 下载。查询和下载核对会话可见性，只按会话与回执查归档，不接受任意 Blob ID。已有归档不需要重新读取宿主；首次归档要求回执、放置环境与实际目录一致，`MANAGED` 按消费回执的执行根查实际工作区。传输在事务外，提交时重验放置并锁定回执，锁后再次查询有效期，消费会话不符报 403 `TEMP_ARCHIVE_SCOPE`。校验通过后在同一事务保留 Session 的 Blob 引用并登记归档。宿主回执过期不删除归档。

### 人工交互

| 请求 | 正文与结果 |
| --- | --- |
| Builtin 工具审批 | 必传 `controlId`、UUID `decisionId`、`decision`（`ALLOW`／`DENY`）；可带 `reason`（最多 1024 字符，空白同缺省）。返回更新后的工具调用。同次决定可重放，不同决定报冲突 |
| Builtin 问卷 | 按 `type` 选择 `ANSWER`／`DECLINE`，均必传 `controlId` 和 UUID `submissionId`。`ANSWER` 另带 `questionId`（须等于路径 `toolInvocationId`）和 `answers`（字符串数组的数组），`DECLINE` 不带答案 |
| Local 问题 | 必传 UUID `requestId`、原生 `questionId` 和 `answer`，按当前原生运行处理。每回合至多 32 个回答请求，答案规范化后至多 16 KiB |
| Local 审批 | 必传 UUID `decisionId`、`decision`（`ALLOW`／`DENY`）；拒绝可带 `reason`，最多 1024 字符且不含 NUL，允许时不使用该字段。成功返回 204 |

[Local 回答校验](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/local/LocalInteractionService.java)区分 `answer.kind`：`answered` 要求非空对象 `answers`，按题目 ID 匹配，拒绝重复题号的问卷和秘密答案；`declined` 只允许 `kind`，即使已接收的问卷中有重复题号也可无值拒答。

### 其他冲突原因

除表后说明的不可用错误外，以下 `reason` 随 HTTP `409` 返回；异步执行中发生时，写入对应回合或工具结果。

| 场景 | `reason` | 含义 |
| --- | --- | --- |
| 创建分支与 Fork | `THREAD_NAME_CONFLICT` | 会话内已有同名执行根 |
| 创建分支与 Fork | `THREAD_ID_REUSED` | 新分支或会话的 ID 已被使用 |
| 控制分支 | `MANUAL_THREAD_CONTROL_ROOT_REQUIRED` | 目标是内部分支，只能人工控制执行根 |
| 手动压缩 | `MANUAL_COMPACTION_UNAVAILABLE` | 当前不满足压缩条件，或没有可用的 Agent |
| 停止 | `STOP_REQUEST_ID_REUSED` | 停止请求 ID 已用于另一项停止操作 |
| 放弃等待 | `EXIT_ABANDON_NOT_APPLICABLE` | 执行不属于该分支，或分支尚未停止 |
| 审批 | `APPROVAL_NOT_APPLICABLE` | 目标不存在、不属于该分支或不再等待审批 |
| 审批 | `APPROVAL_DECISION_MISMATCH` | 重复提交与已保存的决定不同 |
| 问卷 | `INPUT_SUBMISSION_NOT_APPLICABLE` | 目标不存在、已取消或不再等待回答 |
| 问卷 | `INPUT_SUBMISSION_INVALID` | 答案不符合问卷 |
| 问卷 | `INPUT_SUBMISSION_MISMATCH` | 重复提交的身份、操作者或答案与已接受的不同 |
| 本地 Agent | `LOCAL_RUNTIME_UNSUPPORTED` | 未配置运行时，或执行环境未安装、不支持该运行时 |
| 本地 Agent 提问 | `LOCAL_QUESTION_ALREADY_ANSWERED` | 问题已有不同的回答请求 |
| 本地 Agent 提问 | `LOCAL_ANSWER_REQUEST_LIMIT` | 当前回合的回答请求已达上限 |
| 请求摘要 | `REQUEST_PREVIEW_UNAVAILABLE` | 所选记录没有可查看的模型请求 |
| 回合授权 | `TURN_PLACEMENT_CHANGED` | 会话的空间、环境或目录已变化，或 Local 回合缺少环境 |
| 临时附件发送 | `TEMP_RECEIPT_CONSUMED` | 上传回执已使用，需重新上传 |
| 临时附件登记 | `TEMP_RECEIPT_CONFLICT` | 同一附件重复登记时内容信息不同 |
| 临时附件写入 | `TEMP_PUBLISH_REJECTED` | Daemon 拒绝接收文件 |
| 临时附件写入 | `TEMP_PUBLISH_UNAVAILABLE` | 传输中断，或 Server 未能登记文件 |
| 临时附件归档 | `TEMP_ARCHIVE_UNAVAILABLE` | 宿主文件不可读取 |
| 临时附件归档 | `TEMP_CONTENT_CHANGED` | 文件大小或哈希与上传时不同 |

`TEMP_PUBLISH_UNAVAILABLE` 和 `TEMP_ARCHIVE_UNAVAILABLE` 因连接或 I/O 故障触发时，错误代码为 `unavailable`，其余为 `conflict`。

## 查询执行进度

### 快照、执行树与待办投影

分支快照的持久化版本只在 `thread.version` 返回，它表示 Thread 结构与控制状态版本，不是整个快照响应的 ETag（模型检查点可在 `thread.version` 不变时推进）。Thread 上绑定的环境名只在 `thread.branchSettings.agentEnvironmentName` 返回；执行树节点仍返回自身的 `agentEnvironmentName` 与当前执行方式 `driver`。

**线程快照事务与锁。** `GET /api/harness/threads/{threadId}`（含 `afterEntryId`）在只读 `REPEATABLE READ` 事务内先执行无锁可见性校验，再在同一事务读取快照。可见性失败返回 404 且不读取 Runtime；可见性判定与快照共享同一数据库快照，并发撤权或删除 Session 提交后不会混入旧权限与新数据。

`afterEntryId` 只裁剪 `entries`。判断能否追加看响应 `baseEntryId`，不要根据条目数量猜测。

| 请求游标 | 响应 `baseEntryId` | 返回的历史 |
| --- | --- | --- |
| 未指定、未知或不在当前路径 | `null` | 完整路径，替换旧历史 |
| 当前分支头的祖先 | 请求游标 | 该条目之后的增量 |
| 当前 `headEntryId` | 请求游标 | 空数组，仍要更新排队命令、输出、工具和退出状态 |

多游标 `getSnapshots` 同样在只读 `REPEATABLE READ` 事务内执行，按输入顺序返回等长列表，空游标列表返回空列表。同一事务内的多份快照共享 Thread、排队命令、Entry 当前状态、无锁 Driver 状态、generation、Tool 同批调用、Join 与退出事实，仅 Entry 切片按游标分别加载并缓存。全程不锁 Thread、命令、Driver 私有行或 Tool 行，不等待并发写事务的行锁，可返回并发提交前的完整旧态。费用、模型目录、环境名称与环境等待投影在快照事务外计算，不属于该一致性切面。

**控制命令回读。** 手动压缩、切换免审批与停止在写事务提交后，改用只读 `REPEATABLE READ` 事务先做可见性校验再用 `getCurrentThreadSnapshot` 回读当前状态。回读以当前 `headEntryId` 为游标，`entrySlice.entries` 恒为空，不加载完整历史链；费用和目录名称仍在回读事务外计算。停止响应中的回执来自停止操作，分支状态来自提交后的回读，允许同一分支版本已推进，不接受其他分支或更早版本。

### 待办分页

`GET /api/harness/interactions` 返回 `{items, nextCursor, freshnessAt}`，不返回总数。[待办查询](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/interaction/InteractionQueryService.java)在只读 `REPEATABLE_READ` 事务内按以下顺序处理：

1. `limit` 默认 **50**，范围 **1..100**。若指定 `rootThreadId`，先检查可见性（不可见报 404），再检查是否执行根（不是则参数错误）。过滤同时作用于待办和环境刷新时间。
2. `cursor` 缺省或空白从头开始，非空须为 `<非负 epoch 毫秒>:<正十进制 ID>`。从游标之后分别扫描人工交互、Local 问题、Local 审批和环境等待，每批 **200** 条，每个来源收集到 `limit + 1` 条可见项即停止读取该来源。
3. 按 `(createdAt, id)` 升序合并取前 `limit` 条。仅当还有可见项时，用本页最后一条的键生成 `nextCursor`，续页原样传回。不可见的尾项不产生游标；`freshnessAt` 是环境状态刷新提示，不是翻页位置。

### 流式追帧准入

`POST /api/harness/builtin/threads/{threadId}/stream-catchup` 成功固定返回 **202**（空响应体）。`invocationId` 必须是规范正十进制字符串、`attempt` 必须是正整数，非法请求形状返回 **400**。准入只读取窄投影 `GenerationAttempt(generationId, attempt, status)`，不装配完整快照，也不读取模型输出内容：

1. **准入事务与加锁**：在 `READ_COMMITTED` 事务内先锁定可见放置（Thread 不存在或不可见返回 **404**），再于同一事务锁定目标 Thread 行并读取当前 head 的 Entry 状态。无开放回合，或开放回合不属于本 Thread 可路由的 Driver 时返回空。
2. **窄查询**：有本 Thread 开放回合时由 Driver 查询当前尝试：
   - **Builtin**：单条查询 `builtin_model_invocation`，条件为 `thread_id` 等于目标 Thread、`turn_start_entry_id` 等于开放回合 ID、`request_head_entry_id = thread.headEntryId` 且 `result_entry_id is null`，返回 `id`、`attempt` 与映射后的状态：`READY` 无失败记录为 `READY`、有失败记录为 `WAITING_RETRY`；`RUNNING` 为 `RUNNING`；`SUCCEEDED` 为 `SUCCEEDED`；`FAILED` 为 `FAILED`；`CANCELLED` 为 `CANCELLED`；`UNKNOWN` 为 `BLOCKED`。
   - **Local**：查询本 Thread `terminal_status is null`、`journal.stop` 非 `'true'`（含缺失）且 `journal.checkpoint.openStep` 为对象的运行记录，按 `id` 升序取首条，投影为 `(runId, 1, RUNNING)`；无匹配行返回空。
3. **匹配条件与无操作结果**：只有窄投影非空、`generationId == invocationId`、`attempt` 等于请求值且 `status == RUNNING` 才准入通过。终态、`WAITING_RETRY`、已接管（当前 head 已推进使 `request_head_entry_id` 不等，或结果已写入）及过期 `attempt` 均直接返回 202，不创建 Entry、Command 或 Work，也不推进 `thread.version`。
4. **释放锁后分发**：准入事务提交并释放可见性锁与 Thread 行锁后，先请求本机执行者立即写检查点。本机无 active owner 受理且存在其他活跃节点时，向 PostgreSQL 通道 `harness_stream_catchup` 发布一次通知（单节点部署不发布）。接收节点只对自身 active owner 再核对一次尝试围栏。202 只表示请求已被接受，不承诺检查点已落盘；数据库查询或跨节点发布异常向上传播，不伪造成功。

### 当前用户最近执行事实

`GET /api/harness/actor-threads` 按当前登录用户返回最近 50 个执行根，并按空间可见性过滤。每项包含 `threadId`、`name`、`status`、`currentActorId`、`spaceId`、`spaceName`、`updatedAt` 与 `lastExecution`。`name` 采用「会话标题 · 分支名」，不按名称判断分支身份，供活动列表和浏览器通知识别是哪个会话。`status` 为 `RUNNING`、`WAITING`、`EXIT_PENDING` 或 `IDLE`。`lastExecution` 与当前状态独立；没有该用户在本分支已关闭的回合时为 null。

`lastExecution` 包含 `turnStartEntryId`（TURN_START ID；未进入回合时为 NATIVE_LAUNCH ID）、`endEntryId`（TURN_END 或 NATIVE_TERMINAL ID）、`outcome`（COMPLETED / FAILED / STOPPED / CANCELLED）与 `endedAt`（结束节点的 created_at，JSON 为 epoch 毫秒）。批量查询按自有起点的 sequence 倒序选取最近已关闭回合或未进入回合的原生启动；不采用其他成员或继承历史的结果。后续回合未关闭时保留上次结果。浏览器仅在线程空闲时判断是否通知。失败原因不下发，避免把敏感错误内容带入系统通知。

## 执行期 CLI 与共用服务

`ExecutionCall.operation` 是 `group.command`。普通业务命令的 `args` 先放可选主体，再放 `--name`／`value` 对；`--json` 由本地 CLI 处理。Server 从已认证的 Daemon 核对正数 `executionId`、`controlId`、`cwd` 与源环境，以当次执行的实际账号和空间授权。普通操作只有一个调用入口，接收已核实的执行身份、执行号、参数、可选调用标识和文件传输信息，以及重新查询同一执行的授权检查。仅 `mcp.call` 接受 `PluginTransfer`。`env.exec` 和 `env.cp` 的 `not-started` 回执单独核对来源环境、执行号、控制号及原操作，不要求原执行依然活跃；它不能携带文件传输信息，也不能签发新的操作。

Web 与执行期入口共用业务服务，CLI 不继承 Web 用户操作的所有权限。业务写入在事务内复核实际执行与目标；不可见、失权或目标不匹配时不回退到其他身份或空间。目录与定时任务写入先核实执行，在业务事务中完成操作和结果编码，提交前用独立的只读 `REPEATABLE_READ` 快照再核实来源执行。编码失败或最终复核未通过都回滚业务变更。

- **Thread 控制。** `thread.settings`、`thread.jobs` 面向空间内可见的公开执行根。`thread.yolo` 只允许关闭并核对分支版本；CLI 不能启用。`thread.jobs` 最多返回 100 条，超出时 `truncated=true`。原生 Job 不给可提交的取消 ID；`thread.cancel-job` 只接收 KK Job 的数字 ID 与精确的活动 `controlId`，并在写事务中重验。
- **代办交互。** `thread.interactions` 只列当前执行可代办的待办。按创建时间和交互 ID 排序，每页最多 100 项；`hasMore=true` 时返回 `nextCursor`，下一次用 `--cursor` 传回。游标仅定位，不代表授权，各页独立复核。`thread.approve`／`deny`／`answer`／`decline` 使用目标公开根、数字 `--interaction` 和 UUID `--key`。来源与目标必须属于同一空间和同一发起人，且 Agent 和 `controlId` 均不同。写事务同时重验来源与目标，在真正的子 Thread／原生运行上应用决定；只接受仍有效的请求或已有持久凭据的精确重放。Shell 审批不代替这项授权。
- **目录变更。** 文件夹和会话改名／移动使用名称、父级和排序参照等实际条件，不传目录版本。Thread 控制的版本条件独立于目录。
- **命令权限。** [操作表](../../../server/platform/daemon-server/src/main/java/fun/fengwk/kkstudio/platform/daemon/protocol/ExecutionCallOperations.java)逐项列出全部必需权限；发现与调用都受限。Builtin 还要求当前启用 `shell`。`skill.list`、`mcp.list` 要求 `READ`，`mcp.call`、`env.exec`、`env.cp` 要求 `COLLABORATE`。共享与撤销要求 `SHARE`。删除除 `DELETE` 外还要求：分支 `COLLABORATE`，空间和文件夹 `ORGANIZE`，定时任务 `MANAGE_SCHEDULE`，Agent `MANAGE_AGENT`，环境、Provider、单模型、模型组、MCP 和技能包 `MANAGE_RESOURCE`。CLI 不能编辑当前执行 Agent 或修改 Agent 的 `cliPermissions`。
- **本人确认。** 上述删除（`thread.delete`、`space.delete`、`folder.remove`、`schedule.remove` 和个人资产 `delete`）、`space.transfer`、`user.environment.share` 即使开启免审批也需要确认。不带 `--confirmation` 先校验并返回 `{confirmationRequired:true,requestId,confirmationPath}`，不执行业务动作。相同用户、执行、操作、目标的新请求替换旧请求，有效期 5 分钟。
- **确认与消费。** 本人登录 `/confirm-cli/{requestId}`，通过 `GET /api/me/cli-confirmations/{requestId}` 核对动作、目标、名称、受领人、是否最后分支与期限。`POST` 同址提交精确 `{name}`，仅成功时返回 `{confirmation}`；非本人、已确认或过期请求不可读（404）。将确认 UUID 仅交给可信来源，原命令追加 `--confirmation UUID`。写事务内[消费确认](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/account/CliConfirmations.java)核对用户、执行号、动作、目标、名称及适用的版本、受领人和最后分支标记。无效、过期或已消费报 `403 USER_CONFIRMATION_REQUIRED`，确认不替代业务资格与锁内检查。
- **错误与重试。** CLI 用结构化结果表达接纳或失败。看到 `HEAD_CHANGED` 先重新读取 `thread status`；看到 `UNKNOWN` 先查原请求回执或当前状态，不以新键盲目重发。等价请求用原键重放，参数改动应先确认原动作结果。

### 历史翻页与会话导出

`thread.history` 缺省查询来源执行根。目标必须是同空间可见的公开根，指定其他目标仍要检查来源根。历史读取使用只读 `REPEATABLE_READ` 事务，超时 **5 秒**。`--limit` 默认 **20**、范围 **1..100**；`--from` 排除锚点向更早处读取，`--around` 取含锚点的窗口，两者互斥。摘要每项最多 **160** 字符，详情 **2048**，窗口模式还按最坏 JSON 转义开销缩短正文。

[分页响应](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/orchestration/ExecutionThreadPage.java)按 **32 KiB** 预算预留 **512 字节**外层开销。历史沿分支路径从旧到新展示，续查使用 `nextFrom` 而非显示末项。受字节预算截断时 `omitted=BYTE_LIMIT`；扫描预算（**20000**，另读一条判定）耗尽时返回空页、无续查键且 `omitted=SCAN_LIMIT`；未耗尽但锚点无效则拒绝访问。

`session.export` 默认导出来源根会话。[导出服务](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/orchestration/SessionExportService.java)先核对执行并固定会话历史，再生成 Markdown。上传前和读到文件末尾时都复核执行与会话可见性；成功返回宿主 Temp 文件的 `path`。

### 异步委派与回执

`thread.send`、`thread.branch` 等派发操作先在宿主 I/O 前检查源执行及目标范围。来源必须是具有 `COLLABORATE` 权限的活动公开根，目标限同空间公开根；直接派发不能指向来源自身，已被派发的控制目标也不能再向外派发。接纳事务按来源 `controlId` 串行复核幂等键、请求内容、目标、权限和配额，每次来源执行最多登记 8 项，同时活跃目标最多 4 个，分别以 `DELEGATION_LIMIT_EXCEEDED`、`DELEGATION_CONCURRENCY_EXCEEDED` 拒绝。派发登记与目标命令接纳同事务提交。内部 `task` 子 Agent 由执行树 Join 编排，没有模型步数软预算。

`thread.wait` 按原键查询该来源登记的目标命令，等待 `0..15` 秒，返回 `status`、`timedOut` 和适用时的 `appliedEntryId`；命令离开 `QUEUED` 不表示整个目标执行结束。对新会话、分支及 Fork，幂等预约先固定目标 ID；只有新预约持有者进行宿主准备，接纳与预约确认一同提交。重放已接纳结果仍需当前权限；执行结果不明时不重复准备，已删除的目标不返回旧回执。

## SYSTEM 段落读取

`SYSTEM` 保存当次系统上下文的命名段落正文；首次记录为基线，后续记录仅保存变化段落、移除段落及工具变化。它属于紧随其后的 `TURN_START` 或 `NATIVE_LAUNCH`，不使用上一步的身份。

快照与历史接口不返回执行节点的冻结身份，只在 payload 中附带 `controlId`（步骤所属的执行）。

- **分支选择。** HTTP 分支设置（线程快照 `branchSettings`、执行树节点与 Entry `settings`）统一为 `{agentId, agentName, execution}`；`execution` 仅在用户另选模型时存在，形如 `{driver, settings, modelName}`，模型名为另选模型的当前名称（Builtin 按模型 ID 查目录，Local 取选择的模型）。Builtin 执行设置与请求覆盖使用 `modelId`（规范正十进制字符串）与 `variant`，不按模型名称解析。
- **当前配置。** 线程快照、树节点与分支设置额外返回当前执行方式 `driver`（Agent 已删除且未另选模型时为 `null`）和实际生效模型的 `modelName` 与 `variant`：Builtin 取目录中的当前名称和变体（变体未设置时仅当规划会使用模型默认变体才返回），Local 取模型与 effort，未设置时为 `null`。
- **历史记录。** 历史 Entry 的 `settings` 不包含这些当前值，当时使用的模型看每条回复的 `MESSAGE.modelName`。助手消息、压缩结果与失败尝试记录的模型选择按记录的模型 ID 查询当前模型目录并附带 `modelName`（模型已删除时为 `null`），不返回所有者与模型 ID 组合的内部身份。
- **上下文与压缩。** 线程快照附带 `contextWindow`（当前分支执行设置对应模型的上下文窗口）。Agent 或模型只有被删除或不存在时才没有名称或上限；所有者账号停用不影响名称、模型名与上下文上限。压缩回合另附 `compaction.childThreadId`，压缩卡片据此打开执行过程。

HTTP 快照与事件的 `payload.sections` 均为 `[{name, bytes}]`，`bytes` 是正文 UTF-8 字节数，所有者也不接收正文；保留 `baseline`、`removedSections` 与工具增删信息，其中新增工具只给名称，不含说明与参数结构。Markdown 历史导出和执行内的历史读取不输出 SYSTEM 正文。模型内部上下文重建不受此投影影响。

[请求摘要查询](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/builtin/query/RequestSummaryService.java)在只读 `REPEATABLE_READ` 事务内先核对当前分支或历史会话可见性，再读取对应路径。模型请求摘要返回历史消息角色及内容数量，`messages` 字段恒输出且没有可读开放回合或查看者不是冻结 Agent 所有者时为 `null`。历史请求预览只支持有请求元数据的 Builtin 助手消息或压缩结果；返回 `recordedAt`、`modelName`、`sourceHeadEntryId` 和 `messages`。不支持的 Entry 返回 409 `REQUEST_PREVIEW_UNAVAILABLE`，无权查看返回 403 `REQUEST_PREVIEW_PRIVATE`。两个端点都不物化 Provider 请求，不返回提示词、工具清单、子 Agent 配置或冻结请求正文，也不会重发外部调用。

`GET /api/harness/sessions/{sessionId}/entries/{entryId}/system/{section}` 返回 `{text}`。服务先验证会话可见性、Entry 归属、SYSTEM 类型及段落存在性，不存在返回 404；再按该 Entry 对应执行的冻结回合身份核对所有者，无权或无法确定所有者返回 403 `SYSTEM_SECTION_PRIVATE`：

| 段落 | 正文读取者 |
|---|---|
| `1-role` | 回合身份中的 Agent 所有者 |
| `4-skills`、`6-host-rules` | 回合身份放置环境中的环境所有者 |
| `2-harness`、`5-subagents`、`7-rules`、`8-environment`、`platform` | 回合发起人 |

Builtin 的 `2-harness` 仅在声明 Shell 时嵌入 CLI 指引；`8-environment` 仅渲染当前已知的操作系统、架构、工作目录，不注入空间／用户／Thread ID 或服务目录。声明 `task` 且有可用子 Agent 时才生成 `5-subagents`，其中只含名称与说明。

正文直接取该 Entry 的保存值，不重建，也不回填增量中未保存的段落。Agent 或环境删除不改变已保存的回合身份所有者授权；未知段落拒绝读取。`platform` 是本地 Agent 的平台说明段落，新建原生会话时写入。

## Job 投影、等待与执行工具

- **Job 视图与提醒。** Thread 快照的 `jobs` 列出未结束任务，按开始时间、`jobId` 排序。Builtin 的自有回合结束且父 Thread 进入 `WAITING` 时，按 `aiRuntime.jobWaitReminderMinutes` 安排一次检查（默认 15 分钟，0 关闭）。检查时重验原回合授权、预约与等待状态，仅在还有 `RUNNING` Job 时投递 `JOB_WAIT_REMINDER`，不取消任务、不证明退出；保留预约标记防止重放重复提醒。
- **工具绑定。** Builtin 请求按 Agent 工具配置与当次实际发起人的可用工具解析声明。Direct Tool 是插件的顶层贡献，冻结来源与定义；派发重新核对当前启用状态和绑定，不按同名工具替换。结果提交前再核对授权和定义，附件只接受本次调用暂存的上传。MCP 不是独立顶层工具，由 `kk-cli mcp list`／`call` 按执行资格发现和调用。
- **后台 Shell。** `timeout_seconds` 显式值必须是 `1..86400` 的整数，缺省前台 120 秒、后台 1800 秒。在工具准入时校验；`background` 缺省为 `false`，后台任务标题可选、最多 200 字符。获准的后台调用登记为 `JOB`，不等待 Shell 退出才结束该工具调用。在启用审批策略时，若 Shell 分析标记必须审核原始命令，命中拒绝规则则拒绝，否则要求审批，不按允许规则直接放行。
- **LSP 与 IDE。** 执行期 LSP 查询与管理走宿主本地语言服务；卸载还要求环境所有者资格。受管 IDE 浏览器数据通道按部署和视图绑定，续期检查原登录会话与环境资格；不以 IDE 草稿替换 Agent 或 LSP 的磁盘文件。

## 测试入口

- 接纳与重放：[提交服务测试](../../../server/platform/runtime/src/test/java/fun/fengwk/kkstudio/platform/harness/http/HarnessTurnSubmissionServiceTest.java)检查跳过重复准备与占用拒绝；[命令存储契约](../../../server/harness/runtime/src/test/java/fun/fengwk/kkstudio/harness/runtime/store/testing/HarnessStoreCommandContract.java)检查同批冲突后全部仍排队。
- 提交与停止：[锁记录测试](../../../server/platform/runtime/src/test/java/fun/fengwk/kkstudio/platform/harness/store/PostgresqlHarnessLockLedgerTest.java)验证回调重新加锁并独立落库；[停止回执测试](../../../server/platform/runtime/src/test/java/fun/fengwk/kkstudio/platform/harness/store/PostgresqlStopReceiptTest.java)验证禁止改绑、跨分支 UUID 碰撞与子树范围。
- 查询与交互：[待办测试](../../../server/platform/runtime/src/test/java/fun/fengwk/kkstudio/platform/interaction/InteractionQueryServiceTest.java)覆盖不可见尾项、续页与刷新范围；[Local 回答测试](../../../server/platform/runtime/src/test/java/fun/fengwk/kkstudio/platform/harness/local/LocalInteractionServiceTest.java)区分重复题号的作答和拒答。
- 中断与收尾：[内联读取测试](../../../server/platform/runtime/src/test/java/fun/fengwk/kkstudio/platform/harness/model/ProviderInlineBlobReaderTest.java)覆盖等待者中断、原失败传播与许可归还；[订阅并发测试](../../../server/platform/runtime/src/test/java/fun/fengwk/kkstudio/platform/harness/realtime/PostgresqlRealtimeEventSourceConcurrencyTest.java)覆盖背压回调交叉关闭及外部关闭等待。

## 参考文档

- [Schema](../schema.md)：PostgreSQL 17 唯一初始化基线、全库写权归属总账与全局建表约定
- [Common](../common.md)：领域错误模型、严格 JSON 编解码与统一输入 Schema

---

上级：[L3 Harness 平台适配与执行协调](l3-harness-platform.md) · [Platform](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
