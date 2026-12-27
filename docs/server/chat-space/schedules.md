# 定时排期与补偿调度

假设你用同事共享的环境安排每天 9 点巡检。任务以**排期创建者（`owner_user_id`）**的身份执行。同事的账号停用时，排期保留，停用期间的巡检不补跑；同事取消共享时，你的排期会关闭，重新共享后仍要你手动启用。实现见 [`server/apps/chat-space`](../../../server/apps/chat-space/pom.xml)。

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

夏令时切换时，跳过不存在的本地时刻；时钟回拨时，同一本地时刻只取第一次。创建启用中的排期或重新启用时必须算得出未来触发点，否则按无效配置拒绝（`INVALID_SCHEDULE`）。仅暂停时不必重新验证目标。修改已启用排期而不改变触发规则和时区时，保留已有的下次触发点。

`catchUpMinutes` 为 0–1440 分钟，默认 10，0 表示不补跑错过的时刻。例如每分钟触发一次的排期在 9:04:30 恢复调度，默认窗口内即使漏了多次，也只补最近的 9:04 一次。

## 三类目标模式

`agentId` 在 `target` 外指定。若 Agent 绑定了环境，必须与目标使用的环境一致。下表列的是请求字段；续聊和分支由 Server 从 `threadId` 查出所属会话，不要求调用方提交 `session_id`。

| `target.type` | `target` 的其他字段 | 触发时的行为 |
| --- | --- | --- |
| `NEW_SESSION` | `environmentId`、`cwd`（Linux 或 Windows 绝对路径），可选 `groupId`，默认根目录 | 每次新建独立会话并原子提交首轮输入，不传 `threadId` |
| `CONTINUE` | 仅 `threadId` | 在原公开分支追加一轮输入 |
| `BRANCH` | 仅 `threadId` | 从源公开分支新建独立执行的公开分支并提交首轮输入，沿用原会话环境与工作目录 |

后两种模式要求本空间的用户执行根分支，不能指向子代理线程（`409 SCHEDULE_TARGET_CHANGED`）。排期暂停后仍引用目标；要删除目标分组或会话，先改选目标或删除排期。

## 与 `durable_work` 协同及可逆暂停机制

下次触发时间只保存在 `durable_work('SCHEDULE', schedule_id).available_at`，下文称为闹钟。`kk-studio.harness.runtime.workers-enabled=true` 的节点运行自动调度器，每节点并发上限为 2，订阅唤醒通知并按 1 秒间隔轮询，认领租期为 2 分钟。

认领后，取补偿窗口内不早于闹钟时刻的最近触发点；没有符合条件的触发点时，以闹钟时刻判断是否记录过期。已有运行记录的触发点只推进闹钟，不提交。其余触发点按下表自上而下匹配首个条件：

| 条件 | 准入动作 | 结果 |
| --- | --- | --- |
| 空间归档、关联账号停用，或触发点不晚于空间或账号的最近恢复时间 | `SKIP_OCCURRENCE` | 不写运行记录，推进到下一次未来触发；一次性排期移除闹钟 |
| 创建者失去成员或资产使用资格，或目标已删除 | `DISABLE` | 关闭排期并移除闹钟，不写运行记录 |
| 资格仍有效，但没有可补偿的触发点 | `RECORD_EXPIRED` | 写入 `SKIPPED / EXPIRED`，不设置开始时间，推进闹钟 |
| 其余符合补偿条件的触发点 | `SUBMIT` | 准备回合，复核通过后提交 |

归档、取消归档和账号停用、恢复本身都不改 `enabled` 或闹钟。调度器检查创建者、Agent 所有者及环境所有者（续聊和分支取会话绑定环境），以 `unarchived_at` 和相关账号的 `reenabled_at` 区分恢复前后的触发点。恢复之后的触发点仍可正常补跑。

移出成员会关闭本人创建的排期及依赖其共享的排期；取消共享只影响依赖该共享的其他成员，删除资产则包括资产所有者。关闭后保留定义和历史，不新增 `NOT_SUBMITTED` 行。

宿主探测在事务外执行。准备前与提交前分别复核，防止准备期间权限或配置发生变化。按账号 → 空间及成员 → 资产及共享 → 会话位置 → 排期的顺序加锁；提交、运行记录和本次认领的闹钟更新在同一事务中完成。一次性排期处理后没有下一次闹钟。

## 手动运行与提交结果

创建者可以立即运行已暂停或尚未到期的排期。手动运行不受补偿窗口限制，不消耗计划中的触发点；临时不可用时不推进闹钟，确认永久失权时仍关闭排期并返回原拒绝。重放前也要检查成员身份、空间未归档及排期创建者身份。

**运行记录说明是否提交给执行内核，不代表模型执行成功。** `SUBMITTED` 表示已提交；续聊目标正忙或分支源仍有执行未结束时记 `SKIPPED / BUSY`，不排队等待；环境离线等非失权提交失败记 `NOT_SUBMITTED`。

`(schedule_id, occurrence_key)` 唯一。自动触发按计划时刻去重，手动触发按发起账号和请求键去重。每次写入在同一事务中裁剪到最多 100 条，始终保留本次记录。记录被裁剪后，不能再靠原键查回该次结果。

## 创建幂等与删除事实

新建排期以请求头 `Idempotency-Key` 的规范小写 UUID 作为 `requestKey`，幂等范围是 `(actor_user_id, space_id, request_key)`。请求摘要是原始草稿严格 JSON 序列化字节的 SHA-256 十六进制。排期定义表只保存当前定义；创建键、请求摘要、分配的排期 ID 和删除标记保存在创建事实表 `chat_space_schedule_creation` 中。创建事实不引用排期定义行，排期删除后仍保留，所以已删排期的创建键不会再次被使用；表结构、外键保留与索引见[ChatSpace 数据模型](data-model.md)。

创建在 `READ_COMMITTED` 事务内按以下顺序处理：

1. 校验草稿后先查创建事实。若已存在且已标记删除，复核空间成员资格后返回 `409 SCHEDULE_DELETED`，不重建也不返回旧对象。
2. 复核成员、Agent 与目标权限后分配新的随机 UUID 作为排期 `id`，尝试插入创建事实占位。预约成功则在同一事务插入版本为 `1` 的排期定义、同步 `SCHEDULE` 闹钟并登记 `chat_space_changed` 通知；换用新创建键重建必然得到新 `id` 与初始版本。
3. 占位未插入说明并发同键已被抢先写入：另起一条语句读取已提交的胜出记录。已删除返回 `409 SCHEDULE_DELETED`（此分支不重复查成员）；草稿摘要不一致返回 `409 IDEMPOTENCY_KEY_REUSED`；摘要一致则按胜出 `schedule_id` 返回当前排期定义，若读取时已不存在同样返回 `409 SCHEDULE_DELETED`。

删除在同一事务内先锁成员并核对管理资格与 `expectedVersion`，再删闹钟、排期定义行（运行记录由外键级联删除）并标记创建事实的删除时间，最后登记变更通知。标记删除数或删除行数不为 `1` 时整笔回滚并报服务器内部错误。迟到的编辑、暂停或再次删除若找不到原 `id` 的排期行，返回 `404 RESOURCE_NOT_FOUND`，不会命中其他排期。

## HTTP 路由速览

统一前缀 `/api/chat-spaces/{spaceId}/schedules`。成员均可查看排期和运行记录；写操作要求空间未归档。创建者可管理自己的排期。空间 `OWNER` 对他人排期只能单独暂停（除版本外仅传 `enabled=false`）或删除，不可代为编辑、启用或手动运行（`403 SCHEDULE_OWNER_REQUIRED`）。

| 路径 | 方法 | 说明 |
| --- | --- | --- |
| 前缀本身 | `GET` / `POST` | 列表或新建；创建键按账号和空间隔离，首次成功分配随机 `id`；同键同草稿返回当前排期，草稿不同返回 `409 IDEMPOTENCY_KEY_REUSED`，已删除创建键返回 `409 SCHEDULE_DELETED` |
| `/{id}` | `PATCH` / `DELETE` | 局部编辑或启停在请求体传 `expectedVersion`，删除在查询参数传；版本不符返回 `409 version_conflict`。删除同时清除闹钟和运行记录，并在创建事实写入 `deleted_at`（原创建键不可再用） |
| `/{id}/runs` | `GET` | 按计划时刻、ID 倒序，每页最多 5 条 `items`；将 `olderCursor` 作为下一页的 `before`，为空即结束。无效或跨排期游标返回 `INVALID_ARGUMENT` |
| `/{id}/runs` | `POST` | 手动运行一次；和新建排期一样，必须提供规范小写 UUID 请求头 `Idempotency-Key` |

## 参考文档

- [ChatSpace 数据模型](data-model.md)：排期目标外键、提交记录保留顺序与删除条件
- [Durable Work](../work.md)：持久化任务队列、数据库时钟租约认领与唤醒语义

---

上级：[ChatSpace](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
