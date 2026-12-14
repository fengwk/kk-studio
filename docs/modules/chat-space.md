# ChatSpace 模块

ChatSpace 的成员可共同维护目录。OWNER 管理空间和成员，至少保留一名 OWNER；Studio 的 ADMIN 身份不改变空间权限。`ChatSpaceService.openWorkbench` 首次调用时创建个人默认空间及 OWNER 成员关系，归档和恢复只改变普通空间的列表状态，不修改共享、放置和排期。

## 准入与目录

平台 `ChatSpaceAccess` 组合 `ChatSpaceRelations` 的成员、共享、放置事实与个人资产查询。`canUseEnv` 和 `canUseAgent` 检查账号、成员（有空间时）、资产可用状态，以及自有或直接共享；个人入口只接受自有。查询结果不代替接受事务中的授权。`lockUse` 在调用方的 Read Committed 事务中一次锁定 Actor、发现的全部资产所有者、空间与成员、资产、实际依赖的共享边，返回资格来源及资产所有者。调用方随后才锁放置、排期或 Harness；宿主 I/O 必须在持锁事务外。`visiblePlacement` 与 `visiblePlacements` 只验证账号启用且是放置所在空间的成员，不因空间归档而隐藏内容，也不代表可以使用放置中的 Environment。Harness 交互列表按扫描页批量判定根 Session 的可见性；`lockVisiblePlacement` 在事务结束前保护成员资格和放置。

同级先列分组，再列会话与 Canvas，两段独立排序。根目录与分组内均可创建 Canvas。目录写入在空间排他锁内检查 `tree_version`，移动分组不能形成环；放置移动只改变分组和位置。Session 所属空间、Environment、cwd 和 Canvas 身份不随整理改变。Canvas 新建在同一事务中保存文档、放置和创建回执；重放相同请求返回初次创建的树版本。深删同时检查目录版本和 Canvas revision；文档拒绝删除时，放置及排序不变。

## HTTP 与工作台

`GET /api/chat-spaces` 列出当前账号的空间并确保默认空间存在。`POST /api/chat-spaces` 新建空间，`PATCH /{spaceId}` 改名，`PUT /{spaceId}/archive` 切换归档状态（以上相对 `/api/chat-spaces`）。改名和归档校验 `expectedVersion`。工作台在归档确认中列出本空间仍启用的定时任务。`GET /{spaceId}/members` 列出成员及角色，`PUT` / `DELETE /{spaceId}/members/{userId}` 管理成员，`DELETE /{spaceId}/membership` 退出；`GET /{spaceId}/user-directory` 只返回启用账号的 `id` 与 `username`。

`GET /{spaceId}/environments` 列出自己的环境与共享到本空间的环境，返回 `ChatSpaceEnvironmentDTO`：`id`、`name`、`ownerId`、`sharedInSpace`、`status`、`ready`、`statusExpiresAt` 和 `capabilities`。连接状态和能力与个人环境摘要使用同一套平台计算：仅当前连接为 `READY` 时，`capabilities` 列出 Studio 实现的全部能力及各自的协商启用状态（`name`、`enabled`）；其他状态返回空数组。空间视图不包含环境私有配置或错误详情。`GET /{spaceId}/agents` 按名称、Agent ID 升序列出当前账号自有且可用的 Agent，以及其他成员明确共享且可用的 Agent，返回 `id`、`ownerId`、`sharedInSpace`、`name`、`description`、`driver`、`runtime`，不返回私有配置。归档 Agent 和所有者已禁用的 Agent 不会出现在列表中。对 `/environments/{id}` 或 `/agents/{id}` 执行 `PUT` / `DELETE` 以共享或撤回本人资产。独立 IDE 使用自有环境；在 IDE open 请求中显式指定 `chatSpaceId` 可使用该空间的共享环境，视图数据授权按绑定的空间复核。

`GET /{spaceId}/tree` 返回 `treeVersion` 以及扁平 `groups`、`items`，由 `parentId` / `groupId` 与 `position` 还原分组和内容序列。WebSocket 的 `chat-space-tree` 资源用同一 `treeVersion` 作游标：初次订阅发送全量基线，带 `afterTreeVersion` 重连时仅在 actor/space 有界缓存保留精确基线时发送聚合 delta；否则返回 `resync`。Delta 包含 `fromCursor`、变更的 groups/items 与删除 ID；通知只提示服务端重读权威投影，不保证交付。超单帧预算时发 `snapshot-ref`，客户端回读该 HTTP 树。通过 `/groups` 及 `/groups/{groupId}` 创建、改名、删除分组，通过 `/groups/{groupId}/position` 或 `/items/{id}/position` 移动和排序（`PUT`、零基同级索引）。同级位置在树版本校验后的同一事务内批量更新；跨组移动同时重排来源和目标。`/canvases` 创建需要 `Idempotency-Key`；`PATCH` / `DELETE /canvases/{id}` 同时校验 `expectedTreeVersion` 与 `expectedRevision`。版本使用十进制字符串，过期版本返回 HTTP 409。

工作台创建 Canvas 时将名称、目标分组和树版本与幂等键一起保存。未收到确定回执时，名称只读，用户可以重发原请求或取消；服务端明确拒绝后允许修改再提交。空间改名发生版本冲突时保留已输入的名称，由用户核对后重试。

### 会话与定时任务

工作台的新建会话表单只提交标题、Agent、Environment、宿主工作目录及可选分组，不上传附件或发送消息。进入返回的 Thread 后，用户在 Composer 中上传附件并发送第一条消息。直接调用 HTTP 接口时也可以将首条消息与创建请求一同提交。

`POST /{spaceId}/sessions` 接收 `Idempotency-Key`、标题、可选分组、Environment、绝对 cwd、Agent 和可选首条消息。新建会话与 `NEW_SESSION` 定时任务目标使用同一 cwd 校验：Studio 在事务外调用在线宿主的 `fs.read`（`path: cwd`、`limit: 1`），以成功结果的 `details.kind: directory` 确认目录。Daemon 只枚举 cwd 的直接条目，不遍历子树；Studio 不返回条目或宿主诊断。会话创建随后在同一个事务中复核资格、持久化不可变的 Environment/cwd、建立执行根，并在有首条消息时接纳回合。回执包含 Session、Thread、创建后树版本及可选 `initialCommandId`。相同请求重放返回原回执，改用同键提交不同内容返回冲突。首条消息的 Temp 回执绑定 Actor、空间、创建键、Environment 和 cwd，在回合接纳事务中消费。

`POST /{spaceId}/threads/{sourceId}/branches` 在同一会话下新建执行根并接纳首条消息，要求提供当前 `expectedHeadEntryId` 或合法的历史 `turnEndEntryId`，两者只能选一个。树目录按会话列出全部公开执行分支，每条分支可独立打开和恢复。`PATCH` / `DELETE /{spaceId}/sessions/{id}` 校验 `expectedTreeVersion`，不要求使用其 Environment；深删拒绝未结算执行或仍被排期使用的会话；成功时按 Harness 给出的会话闭包移除本空间内已有的放置并收拢同级排序。未放置的子会话不占目录位置，深删不会删除宿主文件。

[计划任务编辑器](../../frontend/src/features/chat-space/ScheduleEditor.tsx)和列表共用[触发时间定义](../../frontend/src/features/chat-space/schedule-trigger.ts)，使编辑时的默认值、星期选择和列表中的时间描述一致。`/{spaceId}/schedules` 管理排期。触发支持一次性日期时间，以及 DAILY、WEEKDAYS、WEEKLY、HOURLY 或五字段 CRON 重复计划；时间按有效 IANA 时区计算，不存在的夏令时本地时刻跳过，重复时刻取较早 instant。`catchUpMinutes` 可设为 0–1440，缺省 10；调度器恢复时只补最近一次、且仅在其仍落于该窗口内，较早遗漏触发不会逐个补跑。`NEW_SESSION` 指定 Environment、cwd 和可选分组，`CONTINUE` 与 `BRANCH` 指定已有公开执行根；每种目标都指定 Agent 和消息，由创建者身份触发，空间 OWNER 也可以暂停或删除。运行在准备前记录来源 head，准入时按 head 校验：忙时记录 `SKIPPED (BUSY)`，永久失权时暂停并删除排期 Work，保留已有运行历史。`/schedules/preview` 预览最多三个触发时间，`GET /schedules/{id}/runs` 按 `before` 游标分页读取计划时间、开始时间、Actor、结果、原因和可选输出 Thread；`POST` 同一路径以幂等键手动运行。Run 记录的是提交、跳过或未提交结果，不是模型完成状态。

编辑排期时先无锁确认当前成员是创建者并检查版本，再解析目标；其他成员统一收到 `SCHEDULE_OWNER_REQUIRED`，不取决于所提交的目标。编辑与触发使用同一锁序：账号 → 空间及成员 → 资产及共享关系 → 会话放置（如有）→ 排期行，之后才更新 Work 或进入 Harness 准入。目标资格在对应锁下复核；锁定排期后再次检查创建者与版本，仅当预读和锁定行都匹配请求版本、且请求未提供的 Agent 与目标字段值在两次读取中一致时，才沿用这些值。仅暂停的请求不解析目标，按账号 → 空间及成员 → 排期行的顺序加锁，仍允许创建者或空间 OWNER 操作。

## 执行目录

执行中的 `kk-cli space inspect` 查看本次执行的空间、`environmentId`、`cwd` 及顶层目录。传入 `--cursor <childrenCursor>` 展开分组或会话；展开会话只显示公开执行分支。每页最多 100 行，`parentId` 表示当前展开的对象；传入 `--cursor <nextCursor>` 继续同级目录，`nextCursor` 为 `null` 表示已读完。展开和翻页都须有当前空间的有效执行与访问资格。

## 撤权与失效通知

撤权与执行准入在账号、空间、资产及共享关系的锁上串行。一次撤权按冻结执行身份中的授权依赖批量选取 Harness 执行根、插件提示任务和 Canvas Function Run；放置与排期不用于发现执行根，只用于目录/排期自身的配置处理及锁范围。Stop 意图与业务撤权在同一事务内提交；失去资格的启用排期会暂停并删除排期 Work。重新加入、重新共享或重新启用账号不会恢复已停止的执行。

成员退出或移除撤销该空间的 `Membership(space, actor)` 以及级联删除的各条 `Share`；只命中该成员在该空间的资格，不影响其在其他空间的执行或别人的自有资产。取消共享仅撤销那一条 `Share(space, kind, asset, owner)`，不影响所有者自用；委派后的执行按冻结根授权判断。归档 Agent 或 Environment 全局撤销对应 `Asset(kind, id)`，包括冻结委派链的父/子 Agent 端点；Environment 也覆盖作为 REMOTE 操作目标的环境。硬删除仅接受已归档且无数据库引用的资产，不承担撤权；Agent 可恢复但不会恢复共享或已撤销的执行资格，Environment 归档后不可恢复。删除委派边只撤销准确的 `(owner, parentAgent, childAgent)` 边及依赖它的子树，不因父回合或兄弟仅声明过该边而停止。

账号停用撤销该账号作为 Actor、资产所有者和委派所有者的资格；其 Agent/Environment 资产以及这些 Environment 作为 REMOTE 目标的资格一并失效，共享行仍可保留。Harness 回合身份从冻结的 Actor、Agent/所有者、Environment、授权来源空间、OWNED/SHARED 来源与委派链判断，不以当前放置补造授权。REMOTE 目标失权只围栏匹配的 REMOTE 操作；若源回合仍有资格，不因此停止源回合。Canvas Run 的直接依赖是 Actor 与其冻结的空间成员资格；只有仍活跃的已接受插件提示任务，其实际失效才沿精确 `(nodeId, requestId)` 上提到对应 Run，不把可选 Agent 配置、已完成提示历史或同空间其他资源算作依赖。

- `chat_space_changed`：载荷是空间 UUID。Web 事件流在 `chat-space`（指定空间 ID）和 `chat-spaces`（当前账号的列表，不携带空间 ID）资源上发送 `changed`，数据为空对象；消费端重新读取授权视图。
- `chat_space_access`：成员退出或移除为 `<space UUID>:member:<user UUID>`；取消共享为 `<space UUID>:environment:<environment UUID>` 或 `<space UUID>:agent:<agent UUID>`；资产归档为 `archive:<environment|agent>:<asset UUID>`，账号停用为 `disabled:<user UUID>`。订阅方需要复核所依赖的资格，而不是只按通知中的用户过滤。

`ProductAccessRevocation` 在执行平台写入前取得账号和受影响空间锁；归档删除共享边，停用保留共享边但不再授权。通知由 `NotificationBus` 在提交后投递，仅用于加快失效；重连或检测到缺口时重新读取当前状态。

上级：[系统设计](../system-design.md)。
