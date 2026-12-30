# 定时排期与补偿调度

假设你用同事共享的环境安排每天 9 点巡检。任务以**排期创建者（`owner_user_id`）**的身份执行。同事的账号停用时，排期保留，停用期间的巡检不补跑；同事取消共享时，你的排期会关闭，重新共享后仍要你手动启用。

判断一次巡检为什么没进会话，先按[触发时间计算](../../../server/apps/chat-space/src/main/java/fun/fengwk/kkstudio/chatspace/ScheduleTiming.java)找出应触发的时刻，再看[调度器](../../../server/apps/chat-space/src/main/java/fun/fengwk/kkstudio/chatspace/ChatSpaceScheduleDispatcher.java)是否接受这个时刻。

## 触发规则、时区与补偿窗口

创建时传 `title`、`message`、`enabled`、`trigger`、`timeZone`、`agentId` 和 `target`。标题不能为空白或含控制字符，去掉首尾空白后最多 256 个 UTF-16 代码单元。消息不能为空白。`timeZone` 使用 Server 支持的时区 ID，例如 `Asia/Shanghai`。

`trigger` 通过 `type` 区分一次性与重复触发。除可选的 `catchUpMinutes` 外，只填写对应行的字段；`time` 用 24 小时制 `HH:mm`。

| `type` | `frequency` | 其他必填字段 |
| --- | --- | --- |
| `ONCE` | 不填 | `localDate`（如 `2026-12-01`）、`time` |
| `REPEAT` | `DAILY` 或 `WEEKDAYS` | `time`；后者只在周一至周五触发 |
| `REPEAT` | `WEEKLY` | `time`、`weekday`（如 `MONDAY`） |
| `REPEAT` | `HOURLY` | `minute`（0–59） |
| `REPEAT` | `CRON` | `cron`，五段表达式；Server 在开头补秒位 `0` 后按 Spring Cron 解析 |

夏令时切换时，跳过不存在的本地时刻；时钟回拨时，同一本地时刻只取第一次。重复排期从查询时刻向后搜索，跳过整个夏令时缺口。时区进入固定偏移或年度循环规则后，公历日期和星期每 400 年重复；搜完一个完整周期仍未命中即视为无未来触发点。创建启用中的排期、修改启用中的触发规则或时区、重新启用时必须算得出未来触发点，否则按无效配置拒绝（`INVALID_SCHEDULE`）。仅暂停时不必重新验证目标。修改已启用排期而不改变触发规则和时区时，若已有下次触发点就保留它。

### 错过多次时补哪一次

一次性和重复排期的 `catchUpMinutes` 均为 0–1440 分钟。接纳触发规则时，省略该字段等同于明确填写 10，重放校验也按这个值比较。存储中必须有明确的分钟数，读取时不补默认值。

- 设为 0 时只允许计划触发当分钟的正常调度，例如 9:00 的任务在 9:00:59.999 仍可提交，到 9:01:00 不再补跑。
- 正值按数据库当前时刻精确回溯指定分钟数，包含两个端点。例如每分钟触发一次的排期在 9:04:30 恢复调度，默认窗口内即使漏了多次，也只补最近的 9:04 一次。

## 三类目标模式

`agentId` 在 `target` 外指定。若 Agent 绑定了环境，必须与目标使用的环境一致。下表列的是请求字段；续聊和分支由 Server 从 `threadId` 查出所属会话，不要求调用方提交 `session_id`。

| `target.type` | `target` 的其他字段 | 触发时的行为 |
| --- | --- | --- |
| `NEW_SESSION` | 必填 `environmentId` 和 `workspaceMode`，可选 `groupId`。`EXISTING` 必填绝对路径 `cwd`，`MANAGED` 不传目录 | 每次新建独立会话并原子提交首轮输入，不传 `threadId` |
| `CONTINUE` | 仅 `threadId` | 在原公开分支的实际目录继续工作 |
| `BRANCH` | 仅 `threadId` | 沿用原会话环境，创建公开分支并提交首轮输入。已有目录模式共享文件，托管模式以源分支当前文件建立独立工作树 |

后两种模式要求本空间的用户执行根分支，不能指向子代理线程（`409 SCHEDULE_TARGET_CHANGED`）。排期暂停后仍引用目标；要删除目标分组、把会话移入垃圾箱或永久删除会话，先改选目标或删除排期。不能把垃圾箱会话设为排期目标。

托管分支在快照前和最终接纳时都要确认源分支空闲、历史头未变且没有待保存的检查点。检查点未完成时返回 `WORKSPACE_CHECKPOINT_PENDING`，不使用旧版本代替。宿主机准备目录和文件快照时不持数据库锁。提交前重新核对权限、排期版本与宿主实例，工作区记录、首轮输入与排期结果在同一事务提交。

## 与 `durable_work` 协同及可逆暂停机制

下次触发时间只保存在 `durable_work('SCHEDULE', schedule_id).available_at`，下文称为闹钟。`kk-studio.harness.runtime.workers-enabled=true` 的节点运行自动调度器，每节点并发上限为 2，订阅唤醒通知并按 1 秒间隔轮询，认领租期为 2 分钟。

认领后，取补偿窗口内不早于闹钟时刻的最近触发点；没有符合条件的触发点时，以闹钟时刻判断是否记录过期。已有运行记录的触发点只把闹钟推进到当前时刻之后，不提交。其余触发点按下表自上而下匹配首个条件：

| 条件 | 准入动作 | 结果 |
| --- | --- | --- |
| 空间归档、关联账号停用，或触发点不晚于空间或账号的最近恢复时间 | `SKIP_OCCURRENCE` | 不写运行记录，推进到下一次未来触发；一次性排期移除闹钟 |
| 创建者失去成员或资产使用资格，或目标已删除 | `DISABLE` | 关闭排期并移除闹钟，不写运行记录 |
| 资格仍有效，但没有可补偿的触发点 | `RECORD_EXPIRED` | 整段过期时间只按闹钟时刻写一次 `SKIPPED / EXPIRED`，不设置开始时间；直接推进到当前时刻之后的首次触发，一次性排期移除闹钟 |
| 其余符合补偿条件的触发点 | `SUBMIT` | 准备回合，复核通过后提交 |

归档、取消归档和账号停用、恢复本身都不改 `enabled` 或闹钟。调度器检查创建者、Agent 所有者及环境所有者（续聊和分支取会话绑定环境），以 `unarchived_at` 和相关账号的 `reenabled_at` 区分恢复前后的触发点。恢复之后的触发点仍可正常补跑。

移出成员会关闭本人创建的排期及依赖其共享的排期；取消共享只影响依赖该共享的其他成员，删除资产则包括资产所有者。关闭后保留定义和历史，不新增 `NOT_SUBMITTED` 行。

### 准备期间权限发生变化

例如 9:00 的巡检已经开始准备目录，9:01 共享者的账号停用又恢复。提交前账号虽然可用，9:00 仍不晚于最近恢复时间，因此这次不提交也不写运行记录。若准备期间改为取消共享，依赖它的排期则会关闭。见[排期集成测试](../../../server/apps/chat-space/src/test/java/fun/fengwk/kkstudio/chatspace/ChatSpaceSchedulesPostgresIntegrationTest.java)。

宿主探测在事务外执行。准备前与提交前分别复核，防止准备期间权限或配置发生变化。按账号 → 空间及成员 → 资产及共享 → 会话位置 → 排期的顺序加锁；提交、运行记录和本次认领的闹钟更新在同一事务中完成。一次性排期处理后没有下一次闹钟。

## 手动运行与提交结果

创建者可以立即运行已暂停或尚未到期的排期。手动运行不受补偿窗口限制，不消耗计划中的触发点；临时不可用时不推进闹钟，确认永久失权时仍关闭排期并返回原拒绝。用原 `Idempotency-Key` 重查结果仍要检查成员、空间、创建者与目标资格。若输出会话在垃圾箱，运行记录仍在，但列表隐藏 `outputThreadId`，手动重放返回 404；恢复后仍须通过当前资格检查。

**运行记录说明是否提交给执行内核，不代表模型执行成功。** `SUBMITTED` 表示已提交；续聊目标正忙或分支源仍有执行未结束时记 `SKIPPED / BUSY`，不排队等待；环境离线等非失权提交失败记 `NOT_SUBMITTED`。

`(schedule_id, occurrence_key)` 唯一。自动触发按计划时刻去重，手动触发按发起账号和请求键去重。每次写入在同一事务中裁剪到最多 100 条，始终保留本次记录。新建会话或公开分支的触发还会按排期和发生项预约输出 ID，只有新预约可以准备宿主。该触发的运行记录被裁剪后，不会仅凭保留的创建预约重造运行记录或再次创建输出。预约未决不等于提交失败，不应换键重试。

托管新目标的预约摘要包含排期版本。已经记录目录准备意图且宿主结果未知时，不把该结果记为提交失败。自动调度保留未决预约，工作租期届满后仍按最近触发点和补跑窗口判定；只有同一触发点、同一版本且当前工作认领有效时才可恢复。准备租期届满后只能向原 Daemon 实例核实原目标，不能再次创建目录或快照。权限、来源状态、排期版本和认领仍须在接纳时复核。

## 创建幂等与删除事实

新建排期以请求头 `Idempotency-Key` 的规范小写 UUID 作为 `requestKey`，幂等范围是 `(actor_user_id, space_id, request_key)`。请求摘要是接纳后的草稿经严格 JSON 序列化得到的 SHA-256 十六进制，其中触发器补齐 `catchUpMinutes` 的默认值。排期定义表只保存当前定义；创建键、请求摘要、分配的排期 ID 和删除标记保存在创建事实表 `chat_space_schedule_creation` 中。创建事实不引用排期定义行，排期删除后仍保留，所以已删排期的创建键不会再次被使用；表结构、外键保留与索引见[ChatSpace 数据模型](data-model.md)。

[创建服务](../../../server/apps/chat-space/src/main/java/fun/fengwk/kkstudio/chatspace/ChatSpaceSchedules.java)在 `READ_COMMITTED` 事务内按以下顺序处理：

1. 先检查空间成员资格，再校验草稿、查询创建事实。若已存在且已标记删除，直接返回 `409 SCHEDULE_DELETED`，不重建也不返回旧对象。
2. 接纳触发规则并解析目标。没有创建事实时先计算下次触发时间，重放时跳过这一步。复核成员、Agent 与目标权限后分配新的数字排期 `id`（JSON 为规范正十进制字符串），尝试插入创建事实占位。预约成功则在同一事务插入版本为 `1` 的排期定义、同步 `SCHEDULE` 闹钟并登记 `chat_space_changed` 通知；换用新创建键重建会得到新 `id` 与初始版本。
3. 占位未插入说明并发同键已被抢先写入：另起一条语句读取已提交的胜出记录。已删除返回 `409 SCHEDULE_DELETED`（此分支不重复查成员）；草稿摘要不一致返回 `409 IDEMPOTENCY_KEY_REUSED`；摘要一致则按胜出 `schedule_id` 返回当前排期定义，若读取时已不存在同样返回 `409 SCHEDULE_DELETED`。

删除在同一事务内先锁成员并核对管理资格与 `expectedVersion`，再删闹钟、排期定义行（运行记录由外键级联删除）并标记创建事实的删除时间，最后登记变更通知。标记删除数或删除行数不为 `1` 时整笔回滚并报服务器内部错误。迟到的编辑、暂停或再次删除若找不到原 `id` 的排期行，返回 `404 RESOURCE_NOT_FOUND`，不会命中其他排期。

## HTTP 路由速览

统一前缀 `/api/chat-spaces/{spaceId}/schedules`。成员均可查看排期和运行记录；写操作要求空间未归档。创建者可管理自己的排期。空间 `OWNER` 对他人排期只能单独暂停（除版本外仅传 `enabled=false`）或删除，不可代为编辑、启用或手动运行（`403 SCHEDULE_OWNER_REQUIRED`）。

| 路径 | 方法 | 说明 |
| --- | --- | --- |
| 前缀本身 | `GET` / `POST` | 列表或新建；创建键按账号和空间隔离，首次成功分配数字 `id`；同键同草稿返回当前排期，草稿不同返回 `409 IDEMPOTENCY_KEY_REUSED`，已删除创建键返回 `409 SCHEDULE_DELETED` |
| `/{id}` | `PATCH` / `DELETE` | 局部编辑或启停在请求体传 `expectedVersion`，删除在查询参数传；版本不符返回 `409 version_conflict`。删除同时清除闹钟和运行记录，并在创建事实写入 `deleted_at`（原创建键不可再用） |
| `/{id}/runs` | `GET` | 按计划时刻、ID 倒序，每页最多 5 条 `items`；将 `olderCursor` 作为下一页的 `before`，为空即结束。无效或跨排期游标返回 `INVALID_ARGUMENT` |
| `/{id}/runs` | `POST` | 手动运行一次；和新建排期一样，必须提供规范小写 UUID 请求头 `Idempotency-Key`。处理中排期被修改返回 `409 SCHEDULE_CHANGED`，目标会话的空间、环境或目录已变化返回 `409 TURN_PLACEMENT_CHANGED` |

执行期可用 `kk-cli schedule` 列表、查看、新建、编辑、启停或删除当前空间的排期；编辑等变更以 `schedule info` 返回的版本为准，发生 `version_conflict` 时刷新并重新确认。CLI 按实际执行用户检查与 Web 相同的管理权限；立即运行使用上述 HTTP 入口。

## 参考文档

- [ChatSpace 数据模型](data-model.md)：排期目标外键、提交记录保留顺序与删除条件
- [Durable Work](../work.md)：持久化任务队列、数据库时钟租约认领与唤醒语义

---

上级：[ChatSpace](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
