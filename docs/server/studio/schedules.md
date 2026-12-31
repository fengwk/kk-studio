# 定时任务与补偿调度

定时任务属于创建者（`schedule_creation.owner_user_id`），以本人身份运行。可以把巡检结果发到有权访问的协作空间，但只能选自己的 Agent 和执行环境。即使能手动在同事的环境中对话，也不能用它安排巡检。空间所有者不能代管成员的个人任务。

判断一次巡检为什么没进会话，先按[触发时间计算](../../../server/studio/src/main/java/fun/fengwk/kkstudio/studio/ScheduleTiming.java)找出应触发的时刻，再看[调度器](../../../server/studio/src/main/java/fun/fengwk/kkstudio/studio/ScheduleDispatcher.java)是否接受这个时刻。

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

夏令时切换时，跳过不存在的本地时刻；时钟回拨时，同一本地时刻只取第一次。重复定时任务从查询时刻向后搜索，跳过整个夏令时缺口。时区进入固定偏移或年度循环规则后，公历日期和星期每 400 年重复；搜完一个完整周期仍未命中即视为无未来触发点。创建启用中的定时任务、修改启用中的触发规则或时区、重新启用时必须算得出未来触发点，否则按无效配置拒绝（`INVALID_SCHEDULE`）。仅暂停时不必重新验证目标。修改已启用定时任务而不改变触发规则和时区时，若已有下次触发点就保留它。

### 错过多次时补哪一次

一次性和重复定时任务的 `catchUpMinutes` 均为 0–1440 分钟。接纳触发规则时，省略该字段等同于明确填写 10，重放校验也按这个值比较。存储中必须有明确的分钟数，读取时不补默认值。

- 设为 0 时只允许计划触发当分钟的正常调度，例如 9:00 的任务在 9:00:59.999 仍可提交，到 9:01:00 不再补跑。
- 正值按数据库当前时刻精确回溯指定分钟数，包含两个端点。例如每分钟触发一次的定时任务在 9:04:30 恢复调度，默认窗口内即使漏了多次，也只补最近的 9:04 一次。

## 三类目标模式

`agentId` 在 `target` 外指定。若 Agent 绑定了环境，必须与目标使用的环境一致。下表列的是请求字段；续聊和分支由 Server 从 `threadId` 查出所属会话，不要求调用方提交 `session_id`。

| `target.type` | `target` 的其他字段 | 触发时的行为 |
| --- | --- | --- |
| `NEW_SESSION` | 必填 `spaceId`、`environmentId` 和 `workspaceMode`，可选 `folderId`。`EXISTING` 必填绝对路径 `cwd`，`MANAGED` 不传目录 | 每次新建独立会话并原子提交首轮输入，不传 `threadId` |
| `CONTINUE` | 仅 `threadId` | 在原公开分支的实际目录继续工作 |
| `BRANCH` | 仅 `threadId` | 沿用原会话环境，创建公开分支并提交首轮输入。已有目录模式共享文件，托管模式以源分支当前文件建立独立工作树 |

后两种模式不传 `spaceId`，由会话放置推导空间。必须指向用户公开执行根，子代理线程不合格（`409 SCHEDULE_TARGET_CHANGED`）。[目标校验](../../../server/studio/src/main/java/fun/fengwk/kkstudio/studio/ScheduleTargets.java)检查成员资格和资产归属，已有分支的绑定环境也须自有，借用资产报 `403 SCHEDULE_OWN_ASSETS_REQUIRED`。Local Agent 绑定不符报 `LOCAL_ENVIRONMENT_MISMATCH`。

**暂停和删除目标的区别**：手动暂停或失去成员资格时保留目标；删除目标空间、文件夹或分支时，[撤权服务](../../../server/studio/src/main/java/fun/fengwk/kkstudio/studio/SpaceRevocations.java)在删除事务内按任务 ID 升序锁定所有直接引用的任务，包括已暂停任务，置 `enabled=false`，清空 `root_space_id`、`folder_id`、`session_id`、`thread_id`，递增版本并删除闹钟。

定义和运行历史仍在，`target.type` 也保留。对 `NEW_SESSION`，只有 `target.spaceId` 有值且 `folderId` 为空才表示空间根目录；两者都为空表示目标已解除。对 `CONTINUE` 和 `BRANCH`，解除后 `threadId` 为空。重新启用前须指定有效目标。

托管分支在快照前和最终接纳时都要确认源分支空闲、历史头未变且没有待保存的检查点。检查点未完成时返回 `WORKSPACE_CHECKPOINT_PENDING`，不使用旧版本代替。宿主机准备目录和文件快照时不持数据库锁。提交前重新核对权限、定时任务版本与宿主实例，工作区记录、首轮输入与定时任务结果在同一事务提交。

## 与 `durable_work` 协同及可逆暂停机制

下次触发时间只保存在 `durable_work('SCHEDULE', schedule_id).available_at`，下文称为闹钟。`kk-studio.harness.runtime.workers-enabled=true` 的节点运行自动调度器，每节点并发上限为 2，订阅唤醒通知并按 1 秒间隔轮询，认领租期为 2 分钟。

认领后，取补偿窗口内不早于闹钟时刻的最近触发点；没有符合条件的触发点时，以闹钟时刻判断是否记录过期。已有运行记录的触发点只把闹钟推进到当前时刻之后，不提交。其余触发点按下表自上而下匹配首个条件：

| 条件 | 准入动作 | 结果 |
| --- | --- | --- |
| 关联账号停用，或触发点不晚于账号的最近恢复时间 | `SKIP_OCCURRENCE` | 不写运行记录，推进到下一次未来触发；一次性定时任务移除闹钟 |
| 创建者失去成员或资产使用资格，或目标已删除 | `DISABLE` | 关闭定时任务并移除闹钟，不写运行记录 |
| 资格仍有效，但没有可补偿的触发点 | `RECORD_EXPIRED` | 整段过期时间只按闹钟时刻写一次 `SKIPPED / EXPIRED`，不设置开始时间；直接推进到当前时刻之后的首次触发，一次性定时任务移除闹钟 |
| 其余符合补偿条件的触发点 | `SUBMIT` | 准备回合，复核通过后提交 |

账号停用、恢复本身都不改 `enabled` 或闹钟。调度器检查创建者、Agent 所有者及环境所有者（续聊和分支取会话绑定环境），以相关账号的 `reenabled_at` 区分恢复前后的触发点。恢复之后的触发点仍可正常补跑。

移出成员同事务关闭其指向该空间的启用任务。资产删除后复核并关闭依赖任务。关闭后保留定义和历史，不新增 `NOT_SUBMITTED` 行。

### 准备期间权限发生变化

例如 9:00 的巡检已经开始准备目录，9:01 创建者的账号停用又恢复。提交前账号虽然可用，9:00 仍不晚于最近恢复时间，因此这次不提交也不写运行记录。若准备期间创建者退出目标空间，任务则会关闭。见[定时任务集成测试](../../../server/studio/src/test/java/fun/fengwk/kkstudio/studio/SchedulesPostgresIntegrationTest.java)。

宿主探测在事务外执行。准备前与提交前分别复核，防止准备期间权限或配置发生变化。按账号 → 空间及成员 → 个人资产 → 会话位置 → 定时任务的顺序加锁；提交、运行记录和本次认领的闹钟更新在同一事务中完成。一次性定时任务处理后没有下一次闹钟。

## 手动运行与提交结果

创建者可以立即运行已暂停或尚未到期的定时任务。手动运行不受补偿窗口限制，不消耗计划中的触发点；临时不可用时不推进闹钟，确认永久失权时仍关闭定时任务并返回原拒绝。用原 `Idempotency-Key` 重查结果仍要检查成员、空间、创建者与目标资格。若输出分支不可见，运行记录仍在，但列表隐藏 `outputThreadId`，手动重放不返回不可见的输出。

**运行记录说明是否提交给执行内核，不代表模型执行成功。** `SUBMITTED` 表示已提交；续聊目标正忙或分支源仍有执行未结束时记 `SKIPPED / BUSY`，不排队等待；环境离线等非失权提交失败记 `NOT_SUBMITTED`。

`(schedule_id, occurrence_key)` 唯一。自动触发按计划时刻去重，手动触发按发起账号和请求键去重。每次写入在同一事务中裁剪到最多 100 条，始终保留本次记录。新建会话或公开分支的触发还会按定时任务和发生项预约输出 ID，只有新预约可以准备宿主。该触发的运行记录被裁剪后，不会仅凭保留的创建预约重造运行记录或再次创建输出。预约未决不等于提交失败，不应换键重试。

托管新目标的预约摘要包含定时任务版本。已经记录目录准备意图且宿主结果未知时，不把该结果记为提交失败。自动调度保留未决预约，工作租期届满后仍按最近触发点和补跑窗口判定；只有同一触发点、同一版本且当前工作认领有效时才可恢复。准备租期届满后只能向原 Daemon 实例核实原目标，不能再次创建目录或快照。权限、来源状态、定时任务版本和认领仍须在接纳时复核。

## 创建幂等与删除事实

新建定时任务以请求头 `Idempotency-Key` 的规范小写 UUID 作为 `requestKey`，幂等范围是 `(owner_user_id, request_key)`。请求摘要是接纳后的草稿经严格 JSON 序列化得到的 SHA-256 十六进制，其中触发器补齐 `catchUpMinutes` 的默认值。定时任务定义表只保存当前定义；创建者、创建键、请求摘要和分配的定时任务 ID 保存在创建事实表 `schedule_creation` 中。创建事实不引用定时任务定义行，定时任务删除后仍保留，所以已删定时任务的创建键不会再次被使用；表结构、外键保留与索引见[Studio 数据模型](data-model.md)。

[创建服务](../../../server/studio/src/main/java/fun/fengwk/kkstudio/studio/Schedules.java)在 `READ_COMMITTED` 事务内按以下顺序处理：

1. 查个人创建事实，存在回执但定义已不存在表示已删除，返回 `409 SCHEDULE_DELETED`。接纳触发规则并解析目标；仅新请求计算下次触发时间。
2. 分配数字 `id`（JSON 为规范正十进制字符串），尝试插入创建事实。未插入时另起语句读取胜出记录。已删除返回 `409 SCHEDULE_DELETED`，摘要不同返回 `409 IDEMPOTENCY_KEY_REUSED`；一致则返回本人当前定义，不重新接纳目标或重建闹钟，读取时定义已不存在仍报已删除。
3. 插入成功才锁定并复核成员、个人资产和目标。启用时要求有未来触发点。同事务插入版本 `1` 的定义、同步 `SCHEDULE` 闹钟并登记 `schedules` 通知（载荷为用户 ID）。失败则连同占位一起回滚。

删除在同一事务内锁本人任务并核对 `expectedVersion`，再删闹钟、定义行（运行记录由外键级联删除），最后登记变更通知。定义删除行数不为 `1` 时回滚。迟到的编辑、暂停或再次删除返回 `404 RESOURCE_NOT_FOUND`。

## HTTP 路由速览

统一前缀 `/api/schedules`。只读写本人任务和运行记录，他人的 ID 返回 `404 RESOURCE_NOT_FOUND`。仅暂停（除版本外只传 `enabled=false`）锁本人任务核对版本，已暂停则不写入。其他编辑先校验快照版本，复核目标后锁任务再验版本，成功递增版本。

| 路径 | 方法 | 说明 |
| --- | --- | --- |
| 前缀本身 | `GET` / `POST` | 列表或新建；创建键按账号隔离，首次成功分配数字 `id`；同键同草稿返回当前定时任务，草稿不同返回 `409 IDEMPOTENCY_KEY_REUSED`，已删除创建键返回 `409 SCHEDULE_DELETED` |
| `/{id}` | `PATCH` / `DELETE` | 局部编辑或启停在请求体传 `expectedVersion`，删除在查询参数传；版本不符返回 `409 version_conflict`。删除同时清除闹钟和运行记录，保留创建事实（原创建键不可再用） |
| `/{id}/runs` | `GET` | 按计划时刻、ID 倒序，每页最多 5 条 `items`；将 `olderCursor` 作为下一页的 `before`，为空即结束。无效或跨定时任务游标返回 `INVALID_ARGUMENT` |
| `/{id}/runs` | `POST` | 手动运行一次；和新建定时任务一样，必须提供规范小写 UUID 请求头 `Idempotency-Key`。处理中定时任务被修改返回 `409 SCHEDULE_CHANGED`，目标会话的空间、环境或目录已变化返回 `409 TURN_PLACEMENT_CHANGED` |

执行期 `kk-cli user schedule` 按实际用户管理个人任务。`list`、`show`、`history` 查询要求 `READ`；`create` 新建、`run ID --key UUID` 立即运行及修改要求 `MANAGE_SCHEDULE`。`edit`、`enable`、`disable`、`delete` 使用 `--expect-version`，冲突时重新读取并确认。删除还要求 `DELETE` 和本人在 Web 确认。

## 参考文档

- [Studio 数据模型](data-model.md)：定时任务目标外键、提交记录保留顺序与删除条件
- [Durable Work](../work.md)：持久化任务队列、数据库时钟租约认领与唤醒语义

---

上级：[Studio](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
