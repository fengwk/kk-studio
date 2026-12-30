# 目录树与资源管理

创建会话要选两个位置：工作台里的分组（Group）决定成员在哪里找到会话，宿主机上的工作目录（`cwd`）决定智能体在哪里读写文件。分组也可作为定时任务新建会话的位置。移动会话只改变目录位置，不移动宿主文件，也不改变工作目录。

## 目录树结构、排序与防环

以下 HTTP 路径均相对 `/api/chat-spaces/{spaceId}`。`GET /tree` 返回 `{groups, sessions}`。空间、会话、分支、目录、环境等业务 ID 在 JSON 中是规范正十进制字符串；`position` 是从零开始的整数。根目录在 JSON 中用 `null` 表示，不暴露内部 `ROOT`、`TRASH` 分组。垃圾箱会话不出现在普通目录和会话放置查询中。

`groups` 的条目为 `{id, parentId, name, position}`。`sessions` 的条目为 `{id, groupId, position, title, threads, environmentId, workspaceMode, cwd, createdByUserId}`，其中 `id` 是会话 ID，`threads` 只列公开分支，可为空数组。每个公开分支包含 `id`、`title` 和实际工作目录 `cwd`；托管会话的会话级 `cwd` 为 `null`。

同级分组和会话各自连续排序，界面先列分组。数据库延迟校验两套位置唯一约束，允许在一个事务里互换位置。同级分组名按 Unicode NFKC 规范化、去首尾空格并转小写后比较，创建、改名和跨组移动均不允许重名。

[目录列表加锁](../../../server/apps/chat-space/src/main/java/fun/fengwk/kkstudio/chatspace/ChatSpaceDirectory.java)涉及根列表或跨父级移动分组时先锁根行，再按分组 ID 升序取得相关非根列表的事务级咨询锁。跨父级移动还要沿父链拒绝环（`409 GROUP_CYCLE`）。列表锁与列表中各项的行锁分开。

### 目录实时同步

目录没有全局写入版本。提交变更后发出 `chat_space_changed`。`chat-space-tree` 按 `subscriptionId` 隔离各次订阅，不携带目录版本或游标。正常情况下先发送 `{groups, sessions}` 快照，再相对于该订阅已入队的目录发送 `{groups, sessions, removedGroupIds, removedSessionIds}` 增量。

如果投影过大，Server 用 `snapshot-ref` 提示工作台通过 HTTP 回读。回读期间又有变更怎么办？

```mermaid
---
title: 回读交错
---
sequenceDiagram
  participant W as 工作台
  participant S as Server
  S->>W: 提示回读
  W->>S: 请求完整目录
  S->>W: 再次提示回读
  S-->>W: 第一份目录
  W->>W: 丢弃这份结果
  W->>S: 再请求一次
  S-->>W: 返回完整目录
```

[工作台订阅逻辑](../../../client/web/src/features/chat-space/useChatSpaceRealtime.ts)在回读模式下忽略增量，多次重叠提示只追加一次回读。订阅重置会取消在途回读。实时模式缺少快照时收到增量要重新订阅；失权则清空目录并报告，不能继续沿用旧数据。跨节点提交与断线重订见[目录投影集成测试](../../../server/web/src/test/java/fun/fengwk/kkstudio/web/events/ChatSpaceTreeProjectionPostgresIntegrationTest.java)。

## 协作编辑与垃圾箱

未归档空间的成员均可整理目录，不要求是会话创建者。改名只核对原名称或标题，移动只核对原父级和目标参照，不因无关编辑拒绝请求。若当前值已是所请求的名称，改名不再写入；同级原位移动也不写入。收到 `409 DIRECTORY_CHANGED` 或 `409 DIRECTORY_ANCHOR_CHANGED` 时，刷新目录并重新确认原值和目标位置再提交。

| 目录操作 | 方法与路径 | 处理方式 |
| --- | --- | --- |
| 创建分组 | `POST /groups` | 传 `name` 和可选 `parentId`（根为 `null`）；追加到同级末尾，返回 `{id}` |
| 分组改名 | `PATCH /groups/{id}` | 传 `name` 和 `expectedName`；新名称同创建规则，去掉首尾空白后为 1–256 个 Unicode 码点，不含控制字符 |
| 移动分组 | `PUT /groups/{id}/position` | 必传 `parentId`、`expectedParentId`（可为 `null`）；排除自身后，用 `beforeId` 或 `afterId` 指定同类型目标同级项，最多填一个，都不填则追加 |
| 删除分组 | `DELETE /groups/{id}` | 仅删除空分组。不递归，仍有子分组、会话或定时任务指向它时返回 `409 GROUP_NOT_EMPTY` |
| 会话改名 | `PATCH /sessions/{id}` | 传 `title` 和 `expectedTitle`；锁定放置行后由执行内核更新标题 |
| 移动会话 | `PUT /sessions/{id}/position` | 必传 `groupId`、`expectedGroupId`（可为 `null`）；参照规则同移动分组，但只接受目标同级会话。先锁目录列表，再按会话 ID 升序锁受影响的放置行 |
| 移入垃圾箱 | `DELETE /sessions/{id}` | 查询参数 `expectedGroupId` 为原分组 ID，根目录传 `root`。成功后保留原会话 ID、历史和工作区，移出普通目录 |

仅空间 `OWNER` 可查看、恢复或永久删除垃圾箱条目；恢复和永久删除还要求空间未归档。`chat-space-trash` 仅发变化提示，不携带条目，收到后重新读取列表。

| 垃圾箱操作 | 方法与路径 | 处理方式 |
| --- | --- | --- |
| 列表 | `GET /trash` | 按位置升序列出 `{sessionId, title, position}`。`limit` 默认 20，范围 1–100；下一页用上页最后一项的 `sessionId` 作 `from`，该项不在当前垃圾箱时返回 404 |
| 恢复 | `POST /trash/{id}/restore` | 必传 `parentId`（`null` 为根），放到目标列表末尾，保留原会话身份，不自动恢复到原分组 |
| 预览永久删除 | `POST /trash/{id}/delete-confirmation` | 返回受影响的会话、分支和 UUID `confirmation`，由用户确认范围 |
| 永久删除 | `DELETE /trash/{id}` | 请求头 `Trash-Confirmation` 传上一步凭据。锁定后复核角色、目标、标题和删除范围；凭据不匹配或范围变化时返回 `409 TRASH_CONFIRMATION_REQUIRED`，需重新预览。执行内核与目录在同一事务删除会话及子树、命令、工具调用、退出账本、正式 Blob 引用和放置记录，并保留已删创建凭据的标记；不删除宿主文件 |

移入垃圾箱和永久删除都要求受影响的执行已收敛（含已排队回合），并且没有工作区操作占用；否则分别返回 `EXECUTION_NOT_SETTLED` 或 `THREAD_OPERATION_CONFLICT`。删除范围若包含其他独立放置的会话，移入垃圾箱会拒绝；永久删除要求范围内所有独立放置项都在该垃圾箱，否则返回 `SESSION_DELETION_SCOPE`。有定时任务引用时返回 `SESSION_SCHEDULE_TARGET`，先改选目标或删除定时任务；暂停定时任务不会解除引用。

## 新建会话、Branch 与 Fork

新建会话要在可写空间选择可用的 Agent 和就绪环境，即使暂不发送消息也一样。新建与 Fork 都要指定 `workspaceMode`：`EXISTING` 填写宿主机上已存在的绝对目录 `cwd`；`MANAGED` 不传 `cwd`，由 Daemon 创建独立工作树，不自动退回已有目录模式。宿主机操作在数据库事务外执行，接纳前复核权限与宿主实例。环境离线（`ENVIRONMENT_OFFLINE`）、探测失败（`CWD_PROBE_FAILED`）和目录无效（`cwd` 校验失败）分别处理；Agent 或授权在准备期间变化时，出现 `409 TURN_SELECTION_CHANGED` 应重新确认选择。

| 操作 | 路由与核心行为 |
| --- | --- |
| **新建 Session** | `POST /sessions`，指定 `title`、`agentId`、`environmentId`、目录模式和可选 `groupId`。有 `contents` 时原子提交首轮输入，并消费其中引用的宿主 Temp 上传回执；不传则只创建会话及首个公开分支。两种情况均返回 `{sessionId, threadId}` |
| **新建公开分支（Branch）** | `POST /threads/{sourceId}/branches`，指定 `title`、`agentId` 和首轮 `contents`。`expectedHeadEntryId` 和 `turnEndEntryId` 二选一，切点必须是源历史路径上的 `TURN_END`；前者还要求当前头一致。头已变化返回 `409 TURN_HEAD_CHANGED`，切点不在路径上或非回合结束节点返回 `409 INVALID_TURN_END`；刷新历史后重新确认切点。新分支留在同一会话和环境，返回首轮提交回执（`sessionId`、`threadId`、`commandSequence`、`controlId`） |
| **复制会话（Fork）** | `POST /forks`，指定 `sourceSessionId`、`sourceThreadId`、`turnEndEntryId` 和新 `title`，从可见公开分支的回合末尾复制到可写目标空间。可指定目标 `groupId`，默认根目录并纳入请求摘要；工作台对话框默认沿用当前空间及源会话的分组。需选新环境和目录模式，不要求 Agent，也不提交回合。只复制截至切点的历史并在同一事务保留正式 Blob 引用，不复制宿主文件，也不迁移授权、YOLO 或 Temp 附件。返回 `{sessionId, threadId}` |

已有目录的 Branch 共享文件，不接受 `useCurrentFiles=true`。托管 Branch 从当前头开始时用当前文件快照；从指定历史切点开始时优先用该切点的检查点。历史文件版本不可用（`409 WORKSPACE_COMMIT_UNAVAILABLE`）时，只在用户明确选择 `useCurrentFiles=true` 后才允许用当前文件替代；这不会改变对话切点。使用当前文件快照前和接纳时都复核源分支历史头与执行状态，不能把正在变化的工作区当成稳定切点。

## 创建预约与结果重放

三种创建请求都带规范小写 UUID `Idempotency-Key`。服务端先在短事务预检资格并预约目标 ID，只有新预约持有者才可在提交后准备宿主。预约以空间、操作者、操作种类、作用域和请求键区分：Session、Fork 的作用域为目标空间，Branch 为源分支，定时任务派生创建为定时任务。创建分支时沿用原会话 ID，创建会话时分配独立 ID；新分支 ID 均由服务端分配，不从请求键推导。

同一请求再次到达时，[预约服务](../../../server/apps/chat-space/src/main/java/fun/fengwk/kkstudio/chatspace/ChatSpaceCreations.java)在行锁内先比较请求摘要，再判断状态；并发插入未胜出时用新的 `READ_COMMITTED` 语句读取胜出行。

- `PREPARING`：预约已提交，所有权凭据和租期由数据库校验，租期为两分钟。同键同请求在租期内返回 `409 CREATION_IN_PROGRESS`。租期届满不能证明宿主操作未执行；未记录托管目录准备意图的预约仍返回该错误。
- `ACCEPTED`：同一事务复核预约所有权、权限和准备结果，提交会话或分支、可选首轮输入及目录变动。持有原键和原请求重放只取原结果，不再准备目录或发送消息；仍须满足当前资格，投入垃圾箱或已看不见的目标不返回结果。
- `ABORTED` / `DELETED`：明确未开始宿主写入的失败可标记终止，原键返回 `409 CREATION_ABORTED`；永久删除目标后保留删除事实，同请求返回 404。相同作用域下用同键提交不同摘要返回 `409 IDEMPOTENCY_KEY_REUSED`。

托管目录 `PREPARE` 或 `FORK` 发出前，持有者在独立短事务内记录环境、Daemon 代次、适用的来源头、选定提交和是否使用当前文件。宿主调用不持数据库锁。响应丢失时，原持有者可立即核实结果；租期届满后，同键同请求的调用方通过资格检查后，可在行锁内换领两分钟的核实票据。旧票据不能再更新或接纳预约。

[创建重放测试](../../../server/apps/chat-space/src/test/java/fun/fengwk/kkstudio/chatspace/ChatSpaceCreationReplayPostgresTest.java)覆盖了过期持有者与接管者并发、Fork 丢失回包和分支快照恢复。恢复时只能在原环境、原 Daemon 代次对原目标执行 `INSPECT`，不能重做快照、建目录或改选文件版本。必须确认目录可用、提交有效且与指定提交一致（若有）。没有查到目录也不能排除迟到的写入，结果不明时保留预约，不换键补建。核实成功后按原流程接纳，再次检查权限、宿主代次、来源头及有效租约；使用当前文件时还须确认来源仍空闲。

## 查看文件版本与重建基线

读取者须为当前空间成员，并有权使用对应环境。Server 只向可见公开分支提供工作区信息。

| 请求 | 行为 |
| --- | --- |
| `GET /environments/{environmentId}/workspace-capability` | 返回 `available`；不可用时由用户选择其他环境或已有目录 |
| `GET /threads/{threadId}/workspace` | 返回 `mode`、`cwd`、`commit`、`unavailableReason` 与 `rebuildable`。只有托管版本明确失效时才提示重建；离线、超时或无法验证归属不表示可重建 |
| `GET /threads/{threadId}/workspace/checkpoints/{turnEndEntryId}` | 先确认回合结束位置在当前分支历史路径上，再读取该检查点的提交或不可用原因 |
| `POST /threads/{threadId}/workspace/rebuild-confirmation` | 仅活跃空间的 `OWNER` 可预览。返回目标会话、分支、环境、目录、原因、受占用的分支及 UUID `confirmation`；凭据有效期 5 分钟 |
| `POST /threads/{threadId}/workspace/rebuild` | 用户确认后在正文传 `confirmation`。Server 重新验证角色和环境使用权，把凭据与当前范围、分支历史头和宿主实例比对，在占用事务内消费。过期或范围变化返回 `409 WORKSPACE_CONFIRMATION_REQUIRED` 时重新预览 |

`rebuildable` 不是写入许可。重建从现有文件建立新的基线，不重建丢失的工作目录，不恢复历史版本或重指向旧检查点。Git 对象库由会话共享，所以重建要占用该会话的全部公开分支；若存在忙碌分支或待保存检查点（`409 WORKSPACE_THREAD_BUSY`），等执行与保存收敛后再预览。只缺分支时可保留完好的暂存区；共用仓库丢失时，只存在于暂存区的数据不能从工作文件找回，其他分支也可能需要各自重建。

Server 在占用事务内按目标分支登记 `WS_REBUILD` 恢复任务，2 分钟后到期。宿主签发的一次性操作票据不同于用户确认凭据。取得宿主票据后仍要核对权限、实例和占用归属。若结果不确定，只有宿主确认撤销旧票据并等到在途重建退出才释放占用。恢复任务接管时先更换操作 ID，再请求撤销；离线或未确认时保留占用，1 分钟后重试。恢复任务不重新执行重建。

工作区操作占用公开分支期间，新发送、追加、手动压缩、定时输入、Branch、Fork 和删除所属会话不能并发写入。Server 检查资格后，在同一事务内按执行树、会话、分支的顺序加锁并检查占用；冲突返回 `409 THREAD_OPERATION_CONFLICT`。已接纳请求的精确重放、读取和停止不受该占用阻挡。宿主操作不持数据库行锁。

### 由目标分支的 Agent 合并

`POST /threads/{threadId}/workspace/merge` 的路径指定目标分支。请求头必填 `Idempotency-Key`，正文为 `sourceThreadId`、`sourceHeadEntryId`、`targetHeadEntryId` 和非空 `instructions`（最多 8192 个 UTF-16 代码单元）。两个分支须为同一托管会话内不同的公开根，均空闲且无待保存的检查点。两边历史头必须匹配，不限于回合结束节点。

- `PREPARING`：占用双方，分别固定当前文件版本，准备供目标 Agent 使用的差异材料。准备失败不提交模型请求。
- `EXECUTING`：以目标分支的 Agent 提交一次受控输入。后续工具调用和续写仍属于本次合并。等执行树空闲、退出确认和检查点处理结束后，按目标分支自身的历史路径判定结果。
- `COMPLETED`、`STOPPED`、`FAILED`：释放双方占用。完成不表示全部改动都已采纳；停止或失败不自动回滚文件。`targetAfter` 不是「新建检查点」的证明，没有新检查点时可能仍引用已有版本。

`GET /threads/{threadId}/workspace/merge` 返回该分支参与的活动合并 `active` 和最近终态 `last`。网络中断后，在原目标用原键和原正文重放 POST，才能确认该次提交的归属。GET 不能替代幂等重放。

## 远端目录浏览与执行期操作

`POST /environments/{environmentId}/directories` 通过 Daemon 只读列举宿主机目录，供新建会话或 Fork 选择绝对路径。目录浏览服务在宿主请求前和成功返回后分别用短只读事务检查环境使用资格，等待 Daemon 期间不占用事务。失权返回 404，环境未就绪返回 `409 ENVIRONMENT_OFFLINE`；成功响应禁止缓存（`no-store`）。

在有效执行上下文中，用 `kk-cli space show` 查看当前空间与公开会话位置；`space list` 不带参数时列出集合，用 `space list topics` 或指定分组、会话 ID 列举直接子项，也可列出 `agents` 和 `environments`。`space info` 查看可见资源，`space find` 按名称搜索；`user show` 返回当前实际执行用户的 ID 和用户名。列表和搜索有明确目标时可用 `--from` 和 `--limit` 翻页（默认 20，范围 1–100）。

分组、会话、垃圾箱写操作与工作台共用业务权限；`session create` 只建会话和首个公开分支，不发消息。`workspace inspect/checkpoint/diff` 只读，检查点与差异使用历史中的 `TURN_END` ID，不接受任意 Git 提交。`trash delete` 不带凭据时只返回删除范围，不签发凭据；用户须在工作台预览并确认。`workspace rebuild` 不带凭据时返回范围和确认凭据，应把影响范围交给用户确认后再提交；拿到凭据本身不等于用户已同意。

跨会话委派使用 `thread send` 或 `thread branch`，不会赋予目标超出用户权限的访问。用 `thread status` 获取历史头或活动控制 ID：启动要求头与 Agent，追加要求匹配活动控制；`thread branch` 从指定回合末尾以源 Agent 提交首轮输入。`thread wait` 按源控制、目标分支及原请求键查询派发的接纳进度（0–15 秒，默认 10 秒），不是等待模型回复。`thread stop` 仍按用户原有停止权限请求停止指定控制，不表示进程已经退出。

## 参考文档

- [ChatSpace 数据模型](data-model.md)：空间业务表的字段、唯一索引、外键与下层表联动
- [kk-cli 命令参考](../../environment/kk-cli.md)：Environment Daemon 的运维与执行期命令参考

---

上级：[ChatSpace](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
