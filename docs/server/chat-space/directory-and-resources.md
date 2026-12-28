# 目录树与资源管理

工作台的分组（`Group`）用来整理会话，也可以指定为排期新建会话的位置。把会话移到另一个分组，既不会移动宿主文件，也不会改变会话的工作目录。

未归档空间的成员都可以整理目录，不要求是会话创建者。分组编辑及会话移动、改名或删除校验 `expectedTreeVersion`（非负十进制整数字符串，无多余前导零）。版本冲突时应重新读取目录，按新列表确认位置后再提交。新建会话、Branch 和 Fork 使用请求幂等键，不要求客户端提供树版本。实际变更推进 `tree_version`，重放创建回执或原地不动的排序请求不会重复推进。

## 目录树结构、排序与防环

`GET /api/chat-spaces/{spaceId}/tree` 返回 `{treeVersion, groups, sessions}`。`chat-space-tree` 事件既能发送相同结构的快照，也能发送增量；增量通过 `fromCursor` 指明基于哪一帧，列出变更项和删除的 ID。每个会话包含 `id`（会话 UUID）、`groupId`（根目录为 `null`）、`position`、`title`、`threads`（公开分支数组，可为 `[]`）、`environmentId`、`workspaceMode`、`cwd` 和 `createdByUserId`。每个公开分支包含 `id`、`title` 和实际目录 `cwd`；托管会话的会话级 `cwd` 为空。

- **同级两段排序**：同一父分组（或根目录）下，分组按 `position` 从 `0` 连续递增，会话同样从 `0` 连续递增；界面展示时始终先列分组、再列会话。
- **延迟唯一约束**：分组与会话的同级位置唯一约束均声明为数据库延迟校验（`DEFERRABLE INITIALLY DEFERRED`），允许在单事务内直接重排或互换顺序而不会在中途触发冲突。
- **防环与重名保护**：移动分组前持空间锁沿父链上溯，拒绝把分组移到自身或子孙目录之下（`409 GROUP_CYCLE`）。同级分组名归一化后不区分大小写，创建、改名和跨组移动时均不能重名。
- **实时变更推送**：目录变更提交后发布 `chat_space_changed` 通知，驱动浏览器工作台按版本合并增量或刷新快照。

以下路径相对 `/api/chat-spaces/{spaceId}`。删除用查询参数传 `expectedTreeVersion`，其余目录编辑用请求体传递。

| 目录操作 | 方法与路径 | 处理方式 |
| --- | --- | --- |
| 创建分组 | `POST /groups` | 传 `name` 和可选 `parentId`，追加到同级末尾；父分组为空表示根目录 |
| 分组改名 | `PATCH /groups/{id}` | 创建和改名都对 `name` 去掉首尾空白，保留 1–256 个 Unicode 码点，不允许控制字符 |
| 移动分组 | `PUT /groups/{id}/position` | 传目标 `parentId` 和 `position`，先排除自身，再按目标同级分组数选择插入位置，从 0 到末尾均可 |
| 删除分组 | `DELETE /groups/{id}` | 不递归删除。仍有子分组、会话或排期指向它时返回 `409 GROUP_NOT_EMPTY` |
| 会话改名 | `PATCH /sessions/{id}` | 传 `title`，锁定会话位置，由执行内核更新标题，推进树版本 |

## Session 新建、Branch、Fork 与深删

首次创建会话，即使暂不发消息，也要在可写空间选好可用的 Agent 和已就绪的执行环境（可自有或共享）。新建与 Fork 均须指定 `workspaceMode`。选择 `EXISTING` 时，Daemon 验证 `cwd` 是宿主机上存在的绝对目录；选择 `MANAGED` 时不传 `cwd`，由 Daemon 创建工作树。宿主机操作在事务外执行，提交前复核权限和宿主实例。环境离线（`ENVIRONMENT_OFFLINE`）、探测失败（`CWD_PROBE_FAILED`）与目录无效（`cwd` 校验失败）要分开处理。

```mermaid
---
title: 创建会话
---
flowchart TD
  Req["HTTP 请求<br>Idempotency-Key"] --> Probe["事务外探测<br>Env READY · cwd"]
  Probe --> Lock["短事务加锁<br>账号 · 空间 · 资产"]
  Lock --> Commit["写入 Session / Thread<br>会话放置 · tree_version"]
  Commit --> Notify["发布 chat_space_changed"]
```

| 操作 | 路由与核心行为 |
| --- | --- |
| **新建 Session** | `POST /api/chat-spaces/{spaceId}/sessions`（必填规范小写 UUID `Idempotency-Key`）：支持携带可选首轮输入原子提交，同时消费对应宿主 Temp 上传回执，并登记请求摘要与目录版本号支持精确幂等重放；携带首轮输入时，重放返回本次请求的 `Idempotency-Key` 作为初始命令 ID，不携带输入时返回空值 |
| **新建公开分支（Branch）** | `POST /api/chat-spaces/{spaceId}/threads/{sourceId}/branches`（校验 `Idempotency-Key`）：指定 Agent 和首轮输入，从当前分支头（`expectedHeadEntryId`）或指定回合末尾（`turnEndEntryId`）二选一起步。在同一会话新建独立执行的对话分支（`Thread`），沿用原环境。已有目录共享文件；托管模式按切点建立独立工作树。历史文件版本缺失时返回 `409 WORKSPACE_COMMIT_UNAVAILABLE`，仅在明确确认 `useCurrentFiles=true` 后才使用当前文件，其他请求传 `false` |
| **复制会话（Fork）** | `POST /api/chat-spaces/{spaceId}/forks`（校验 `Idempotency-Key`）：从可见源会话复制到可写目标空间，需指定目标环境和目录模式，不复制源工作区文件，不要求 Agent，也不提交回合。可跨空间指定目标分组 `groupId`（默认根目录，纳入幂等指纹）；前端弹窗默认保持在当前空间并继承源会话所在文件夹。复制历史至指定 `turnEndEntryId` 并同事务保留正式 Blob 引用，不迁移授权、YOLO 或 Temp 附件 |
| **移动会话** | `PUT /api/chat-spaces/{spaceId}/sessions/{id}/position`，请求体 `ChatSpaceSessionPositionDTO` 包含 `expectedTreeVersion`、`groupId`（根目录为 `null`）和 `position`。锁空间并核对成员资格、可写状态与树版本，版本冲突返回 `409 version_conflict`。目标分组和会话必须属于该空间。先排除被移动会话，再取目标会话序列的插入位置，范围为 `0` 到序列长度（含）。跨组移入分组时先锁目标分组，再按会话 ID 升序锁受影响的会话放置行，重排相关序列并返回树版本 |
| **深删会话** | `DELETE /api/chat-spaces/{spaceId}/sessions/{id}` 锁定空间和受影响的会话位置，委托执行内核在同一事务删除会话及子会话、分支树、命令、工具调用、退出账本、Blob 引用与目录放置行，并补齐同级位置；宿主机上的文件保留 |

新建会话时，同一请求键换用不同请求内容会收到 `409 IDEMPOTENCY_KEY_REUSED`。准备与提交之间 Agent 或授权发生变化，可能返回 `409 TURN_SELECTION_CHANGED`，需重新确认选择。

删除会话前，先改掉或删除指向它的排期，否则返回 `409 SESSION_SCHEDULE_TARGET`。**暂停排期不会解除对分组或会话的引用。** 若执行尚未结束（包括已排队的回合），删除会被拒绝（`EXECUTION_NOT_SETTLED`），目录版本和会话绑定不变。

## 查看文件版本与重建基线

以下路径以 `/api/chat-spaces/{spaceId}` 为前缀。读取者须为当前空间成员，并有权使用对应环境。Server 只向可见公开分支提供工作区信息。

| 请求 | 行为 |
| --- | --- |
| `GET /environments/{environmentId}/workspace-capability` | 返回 `available`。不可用时由用户选择其他环境或已有目录，不自动切换 |
| `GET /threads/{threadId}/workspace` | 返回 `mode`、`cwd`、`commit`、`unavailableReason` 与 `rebuildable`。只有托管版本明确失效时才提示重建，离线或检查超时不表示版本损坏 |
| `GET /threads/{threadId}/workspace/checkpoints/{turnEndEntryId}` | 先确认回合结束位置在当前分支历史路径上，再读取同一条检查点的提交或不可用原因 |
| `POST /threads/{threadId}/workspace/rebuild` | 用户确认后发送 `{"confirm":true}`。Server 复核权限、分支空闲、无待保存版本和操作占用，向原宿主实例请求从当前文件建立新基线 |

`rebuildable` 只表示检查时的文件状态，不是写入许可。重建不恢复已经丢失的历史版本，也不会让旧检查点指向新文件。因为 Git 对象库由同一会话共用，重建前须确认该会话全部公开分支都空闲、无待保存的检查点，并一起占用。若共用仓库已损坏，其他分支可能也需要各自建立新基线。

Server 在占用事务内登记 `WS_REBUILD` 恢复任务，以目标分支为键，2 分钟后到期。取得宿主的一次性票据后，Server 再核对权限、实例和占用归属。重建结果不确定时，只有宿主确认已撤销旧票据并等到在途重建退出，才可释放占用。恢复任务接管时先更换操作 ID，再向宿主请求撤销；离线或未确认时保留占用，1 分钟后重试。恢复任务不重新执行重建。

工作区操作占用公开分支期间，普通发送、追加、手动压缩、定时输入、分叉、Fork 和删除所属会话不能与它并发写入。Server 先核验权限，再在同一事务中按执行树、会话、分支的顺序加锁并检查占用；冲突返回 `409 THREAD_OPERATION_CONFLICT`。已接纳请求的精确重放、读取和停止不受占用限制。宿主操作期间不持有数据库行锁。

### 由目标分支的 Agent 合并

`POST /threads/{threadId}/workspace/merge` 的路径指定目标分支。请求头必填 `Idempotency-Key`，正文为 `sourceThreadId`、`sourceHeadEntryId`、`targetHeadEntryId` 和非空 `instructions`（最多 8192 个 UTF-16 代码单元）。两个分支须为同一托管会话内不同的公开根，均空闲且无待保存的检查点。两边历史头必须匹配，不限于回合结束节点。

- `PREPARING`：占用双方，分别固定当前文件版本，按用户要求准备差异材料。准备失败不提交模型请求。
- `EXECUTING`：以目标分支的 Agent 提交一次受控输入。后续工具调用和续写仍属于本次合并。等执行树空闲、退出确认和检查点处理结束后，按目标分支自身的历史路径判定结果。
- `COMPLETED`、`STOPPED`、`FAILED`：释放双方占用。完成表示目标执行结束，不表示全部改动都已采纳；停止或失败不自动回滚已写入的文件。

`GET /threads/{threadId}/workspace/merge` 返回该分支参与的活动合并 `active` 和最近终态 `last`。网络中断后，只有在原目标以原键和原正文重放 POST，才能确认本次请求的归属。GET 不能替代幂等重放。

## 远端目录浏览与执行期 `space inspect`

- **宿主机目录浏览**：`POST /api/chat-spaces/{spaceId}/environments/{environmentId}/directories` 通过 Daemon 只读列举宿主机目录，供新建会话或 Fork 选择绝对工作目录。调用前和返回前都核验环境使用资格，失权返回 404；环境未就绪返回 `409 ENVIRONMENT_OFFLINE`。成功响应禁止缓存（`no-store`）。
- **执行期空间巡检（`kk-cli space inspect`）**：注册为平台执行期操作 `space.inspect`，校验当前执行归属与空间放置一致后，按每页 **100** 条的严格游标（`<space>:<scope>:<parentId>:<afterKind>:<afterId>`）只读分页返回本空间的分组、会话与公开分支元数据，杜绝跨空间越权读取（完整参数见 [kk-cli 命令参考](../../environment/kk-cli.md#11-space--查看当前协作空间目录)）。

## 参考文档

- [ChatSpace 数据模型](data-model.md)：ChatSpace 业务表的完整字段结构、唯一索引、外键级联与下层表联动
- [kk-cli 命令参考](../../environment/kk-cli.md)：Environment Daemon 唯一可执行文件的运维与执行期命令参考

---

上级：[ChatSpace](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
