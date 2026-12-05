# Workspace 交互与底层链路

每个用户动作只走一条路径。本文按动作说明前端状态、接口、服务端事务、事件与失败反馈。持久模型和接口边界见[Workspace 产品设计与模型](workspace-design.md)；Workspace 与成员契约以生成的 `WorkspaceDTO`、`WorkspaceMemberDTO`、`WorkspaceCreateDTO`、`WorkspacePatchDTO` 为准，定义见[生成的接口类型](../frontend/src/shared/api/generated/contracts.ts)。工作台接口的完整路径为 `/api/workspaces/{workspaceId}/…`，正文中的工作台路径是其相对路径；管理接口使用 `/api/admin/workspaces`。

## 三类前端状态

| 状态 | 内容 | 保存在 |
| --- | --- | --- |
| 布局 | 窗格树、窗格绑定、聚焦窗格、目录展开、侧栏宽度 | 浏览器本地，按用户和空间 ID 分开；布局快照无效时使用默认单窗格 |
| 草稿 | 新会话和 Thread 输入框里尚未发送的内容 | 窗格内存，可持久化的输入保存在浏览器 |
| 服务端快照 | 当前用户、空间列表、目录树、定时任务、执行记录页、Thread 快照、画布文档 | 查询缓存；拓扑变化按版本读取目录，Thread 状态由公开根摘要增量更新 |

所有请求都凭登录 cookie 认证。工作台资源须同时属于当前用户有成员关系的 Workspace；管理员管理权不隐式提供成员访问权。访问无权、未放置或不存在的资源均返回 404。业务写入在接受事务内复验账号和成员资格。写操作另外遵守同一组规则：

- 创建类请求带 `Idempotency-Key`。结果未知时沿用原键及请求体；资源存在时重放原结果，物理删除后同一键可用派生的 ID 再次创建。
- 目录结构写入带 `expectedTreeVersion`，配置写入带 `expectedVersion`。冲突时重新读取，保留用户正在输入的内容。
- 成功后以响应和随后的事件为准，客户端不推测其它浏览器的结果。

## 登录与账户

**登录与退出**

- 前端：未登录时整页显示登录，只有用户名、密码和「登录」。成功后读取成员空间列表，进入原地址或最近打开且仍可访问的空间；没有已分配空间时显示未分配空态，不自动创建。
- 接口：`POST /api/auth/login`；`POST /api/auth/logout`。两者都校验 Studio Origin；登录成功写入 HttpOnly Cookie。
- 失败：用户不存在、密码错误和账号禁用都返回 `INVALID_CREDENTIALS`，提示「用户名或密码错误」。
- 退出：头像菜单的「退出登录」。有未发送的内容时先确认；成功后清空查询缓存、关闭本页的实时连接并显示登录。布局按用户保存在本机，下次登录恢复。

**登录失效**

- 请求返回 `NOT_AUTHENTICATED`，或实时连接因登录失效被关闭时，在当前页面上方显示登录框。用同一用户登录后留在原处，未发送的内容保留，失败的写操作不自动重发；换成其他用户登录时重新载入页面，不保留上一个用户的任何状态。

**修改密码**

- 前端：头像菜单的「修改密码」，填写当前密码和两次新密码；错误标在对应字段。
- 接口：`PUT /api/auth/password`。
- 事务：锁用户行 → 校验当前密码 → 写入新哈希 → 删除该用户的其它登录。
- 失败：当前密码错误返回 `WRONG_PASSWORD`。

**管理用户（管理员）**

- 前端：设置 → 系统 → 用户。卡片显示首字母头像和用户名，管理员带「管理员」标记；「新建用户」填写用户名、密码和角色；卡片上的「编辑」修改用户名、角色、账号状态和密码，密码留空表示不变。改自己的用户名时头像随之更新。禁用前确认会撤销登录、暂停定时任务；禁用自己的账号成功后返回登录页。
- 接口：`GET/POST /api/users`、`PATCH /api/users/{id}`。
- 事务：改名校验用户名唯一；改角色或账号状态时用同一把用户管理事务锁，确认至少一名管理员仍启用。禁用时删除全部登录并暂停该账号各空间的定时任务，不改历史记录和已提交回合。重新启用不自动恢复任务。只重置密码时删除全部登录，不暂停任务。
- 失败：`USERNAME_EXISTS` 标在用户名字段，`LAST_ADMIN` 标在角色或账号状态字段。管理员把自己降为普通用户后，设置只剩「界面」。

## 只改浏览器的动作

这些动作不调用接口、不发事件：

| 动作 | 结果 |
| --- | --- |
| 拆分（标题聚焦时按 `v`/`s`，或点拆分按钮） | 当前窗格变成拆分节点，新窗格获得焦点并显示「新会话」；放不下两个最小窗格时该方向不可用并说明原因。 |
| 关闭窗格 | 兄弟子树替换父节点；窗格里有未发送内容时先确认。资源和 Thread 不受影响。 |
| 拖动窗格字母交换 | 两个窗格交换绑定，比例不变。 |
| 拖动分隔线、方向键、双击 | 比例在允许范围内调整；双击回到最接近 1/2 的位置。 |
| 全屏和退出全屏 | 只隐藏侧栏和其它窗格，不保存。 |
| 窄屏切换窗格 | 用标题菜单选择要显示的窗格；保存的布局不变。 |
| 展开或折叠目录、Session | 按空间保存。 |
| 切换「目录 / 状态 / 定时」、筛选目录 | 临时状态；筛选期间不能拖拽。 |

## 打开资源

侧栏发起的打开只有一条流程，来源包括目录行、目录菜单里的「新建会话」和「新建画布」、状态行、执行记录、环境图标和公开资源深链：

1. **选窗格。** 当前窗格是空的「新会话」时直接打开。否则冻结窗格并显示 A–H：按字母或点击字母选择，`Enter` 选当前窗格，`Esc` 取消；窄屏显示缩略布局。
2. **替换。** 目标窗格有未发送内容时先确认。同一 Thread，或同一环境的同一功能，已在别的窗格打开时移到目标窗格，原窗格回到「新会话」。画布可以在多个窗格各开一个视角。
3. **加载。** Thread 读取 Harness 快照并订阅 `thread`；画布读取文档并订阅 `canvas`；VS Code 先复验环境已就绪且有该功能，再通过现有 IDE 视图绑定打开。
4. **目录不动。** 打开不改变目录的选中行和展开状态。

工作区以 `PaneTarget` 绑定窗格：`draft`（`draftId`、可选 `folderId`）、`thread`（`threadId`）、`canvas`（`canvasId`、数字 `viewSlot`）或 `vscode`（`environmentId`、`viewId`）。同一 Canvas 新开视角时分配最小空闲槽位（0–7）；每个视角用 `canvasId/slot` 隔离选择、视口、草稿和待确认命令。函数运行的未决请求则按 Canvas 和节点共享。

深链 `?thread=` 先读取 `GET /threads/{id}` 得到所属 Session 和标题；`?canvas=` 在当前目录快照中确认属于该空间。资源不存在时提示不可用，布局不变。资源被删除后，绑定它的窗格在下一次目录对账时回到「新会话」。

窗格里的动作在原窗格继续：发送首条消息、分支、从回合末尾新建会话以及查看子 Agent 或压缩执行都不走选择流程。内部执行的查看层只在所属 Thread 窗格打开，不生成公开深链；返回后恢复前一层。

## 会话与 Thread

P2c 当前仍由 Workspace 负责 Session 创建与初始放置；新建 Session 的首条消息继续随 Session、ROOT、main Thread 与资源放置在同一接受事务中创建，不改走 Harness turns 接口。

**发送首条消息**

- 前端：窗格目标是 `PaneTarget` 的 `{ kind: 'draft', draftId, folderId? }`。发送前保存本次请求，发送期间锁定输入；收到接受回执后将目标替换为 `{ kind: 'thread', threadId }` 并清除草稿。未收到结果时，在同一标签页刷新仍显示「重试」；不自动重发，手动重试沿用原请求。可为本次会话选择 Agent；未选择时使用 Workspace 默认 Agent，不改变该默认值。
- 接口：`POST /sessions` 创建 Session，初次发送用草稿 ID；`SessionCreateDTO.agentName` 可指定本次会话 Agent，不改变 Workspace 默认值。若服务端明确返回 `IDEMPOTENCY_KEY_REUSED`，保留输入并恢复编辑；用户再次发送时才生成新键。
- 事务：校验当前成员、目录归属及本次 Agent（未指定时使用空间默认值）→ Harness 创建 Session、ROOT（根设置含 Agent 名称）和 `main` Thread，并接受首条命令 → 写入目录归属。Session 标题取首条消息的前 40 个字符。
- 事件：`tree`；之后正文经 `thread` 订阅推送。
- 失败：目录已被删除时返回 `INVALID_FOLDER`，保留输入并要求改选目录。

**在 Thread 里发送、排队和停止**

- 前端：`ThreadPanel` 的 Composer。没有活动回合时以 Start 提交；活动回合中发送以 Append 排队到后续输入；Stop 绑定发起时的回合并撤回其队列。
- 接口：`POST /api/harness/threads/{threadId}/turns` 必带 `Idempotency-Key`。Start 请求为 `{expectedHeadEntryId, agentId, modelOverride?, contents}`，Append 为 `{turnId, contents}`；成功返回 200 和 `{sessionId, threadId, commandSequence, turnId}`，精确重试沿用原键和请求体。停止为 `POST /api/harness/threads/{threadId}/stop`，请求含 `{turnId, stopRequestId, expectedVersion}`，返回 202。
- 事务：平台先锁定并校验目标授权与放置，再由 Runtime 在接受事务内校验 Start 的 head 或 Append 的活动 turn/Actor，写入命令、冻结身份并请求执行。停止校验 turn 与 expectedVersion，取同一执行树的锁，锁住目标及其全部后代，撤回排队命令后按 Driver → 工具 → 执行的顺序结束执行。
- 事件：正文走 `thread`；状态变化发 `threads`，载荷为 `{change:'threads',treeVersion,thread}`，其中 `thread` 是一个公开执行根的 `WorkspaceThreadDTO`。目录版本相同且目标已存在时，用完整摘要替换旧行，无须补齐中间 Thread 版本。子执行可以在相同根版本下改变状态或最近活动时间。没有基线、目录版本超前、目标不存在、载荷无效、收到 `resync` 或重连时全量读取目录恢复。结构或可见树投影变化递增 `treeVersion`，只在新版本高于本地版本时触发完整读取。
- 失败：命令要求更换 Agent 时拒绝；版本冲突时重新读取快照。

**审批与问卷**

- 发现：侧栏顶部的「待处理」通过 `GET /api/harness/interactions` 汇总当前用户被分配的 Workspace（含归档）中的交互，按执行根合并记录，每行显示所属空间。「状态」的「需要你」只列当前空间，来自目录树的状态投影。
- 打开：点击待处理条目时，先复验成员关系及 Thread 归属，进入该空间并恢复其布局，再走统一的窗格打开流程；已归档时保持归档状态，不取消归档。子 Agent 发起的交互显示在所属执行根的卡片里，提交仍使用实际发起的 Thread 和工具调用 ID。
- 处理：只在 Thread 输入框上方的交互卡片提交。发送后暂时禁用卡片；收到冲突时回读实际待办，移除已处理的项，仍待处理时解锁。
- 接口：审批为 `PUT /api/harness/threads/{threadId}/tool-invocations/{toolInvocationId}/approval`，回答为同一路径下的 `POST …/input`；二者都提交所属 `turnId`，审批用 `decisionId` 幂等，问卷用 `submissionId` 幂等。
- 事务：校验 turn 与原始工具调用身份后，只锁目标 Thread 行，再锁同一批工具调用，写入决定并请求后续执行；不锁执行根。
- 事件：当前 Thread 走 `thread`；空间状态发 `threads`，增量更新公开执行根摘要；「待处理」用 `interactions` 刷新同一登录用户的待办，重连后重新读取。处理完根下全部人工交互后移出待办。
- 插件后台任务：只在管理员的「待处理」末尾显示，打开后在窗格里处理。它们不属于任何空间，没有深链。

**从回合末尾分支或新建会话**

- 前端：回合末尾的两个按钮各打开名称框，建议名分别是「分支 N」和「原标题 · 分叉」。若输入框有未发送内容，须先在名称框中确认不带入这些内容才能创建；取消不发请求。成功后在当前窗格打开新的 Thread，展开所在目录并聚焦输入框。
- 接口：`POST /sessions/{id}/branches` 或 `POST /sessions/{id}/forks`，请求体为 `{sourceThreadId, turnEndEntryId, title}`，带 `Idempotency-Key`。
- 分支事务：锁 Session 行 → 校验切点是源 Thread 可见路径上的 `TURN_END`，分支名在 Session 内唯一 → 创建以该切点为 head 的公开根 Thread，复制切点处的设置；不调用模型。
- 新会话事务：锁空间行 → 把有效上下文复制到新 Session（新 ID、重写内部引用、为引用的 Blob 登记持有）→ 在源 Session 所在目录的最上面写目录边 → `tree_version` 加一。
- 事件：分支发 `threads`，新会话发 `tree`。
- 失败：切点无效返回 `INVALID_TURN_END`；分支重名返回 `THREAD_NAME_EXISTS`，名称框保持打开。

**改名**

- 前端：在目录行内改名（`r` 或 `F2`），`Enter` 提交、`Esc` 取消；冲突时保留输入并重新读取。
- 接口：Thread 为 `PATCH /threads/{id}`（`{title, expectedVersion}`），Session 为 `PATCH /resources/SESSION/{id}`（`{title}`）。
- 事务：Thread 改名依次锁定空间、Session 和 Thread，并校验 `expectedVersion`；返回的执行状态与改名使用同一可重复读事务。序列化冲突回滚并返回可重试的 `409`，不会自动覆盖新版本。Session 标题写入 Harness Session，实际改名时递增 `tree_version`；Thread 改名只递增 Thread 行版本。
- 事件：Session 改名发 `tree`；Thread 标题随 `threads` 公开根摘要增量更新。

**删除 Thread 或 Session**

- 前端：`d`、`Delete` 或菜单，确认后提交。服务端拒绝时显示原因和可打开的相关对象；成功后从目录移除，绑定它的窗格回到「新会话」。删除最后一个公开 Thread 改为删除 Session。
- 接口：`DELETE /threads/{id}?expectedTreeVersion=…&expectedVersion=…`；`DELETE /sessions/{id}?expectedTreeVersion=…`。
- 事务：锁空间行 → 取执行闭包的 Harness 锁（执行树、Session、全部 Thread、命令、Driver、工具、执行）→ 复验已结算、没有待处理交互、没有定时任务引用 → 删除闭包，回收不可达的历史和独占附件引用 → 删除 Session 时一并删除目录边 → `tree_version` 加一。
- 事件：`tree`。
- 失败：`EXECUTION_NOT_SETTLED`、`RESOURCE_IN_USE`（列出引用它的定时任务）或 `code: version_conflict`。

## 目录

**新建顶层目录或子目录**

- 前端：筛选框右侧的 `+`，或目录「…」里的「新建子目录」。筛选被清空，新行以改名输入框出现，`Enter` 提交、`Esc` 取消。
- 接口：`POST /folders`，请求体为 `{parentId, name, expectedTreeVersion}`。
- 事务：锁空间行 → 校验父目录属于该空间、同级名称唯一 → 追加到同级目录末尾 → `tree_version` 加一。
- 事件：`tree`。
- 失败：重名时保留名称供修改。目录或画布创建未收到结果时，编辑器保留名称、原树版本与幂等键；重试原样发送。只有明确的树版本冲突才重新读取，并由用户按最新目录确认。

**新建会话、新建画布**

- 新建会话：打开 `{ kind: 'draft', draftId, folderId? }` pane target，走打开流程，不调用接口；首条消息发送后才创建。
- 新建画布：名称框确认后调用 `POST /canvases`（`{folderId, title, expectedTreeVersion}`）。事务锁空间行，由 Canvas 创建文档，再在所在目录最上面写目录边，`tree_version` 加一，发 `tree`。创建成功后展开所在目录，然后走打开流程；取消选择窗格时画布仍在目录里。

**移动和排序**

- 前端：桌面直接拖拽，触屏按住约 380ms 后拖拽。放在目录中间是移入，放在行的边缘是插到该行前后。以服务端返回的目录树为准，冲突时重新读取并提示。
- 接口：目录为 `PATCH /folders/{id}`（`{parentId?, beforeId?, expectedTreeVersion}`），资源为 `PATCH /resources/{kind}/{id}`（`{folderId?, beforeId?, expectedTreeVersion}`）。
- 事务：锁空间行 → 校验同一空间、不成环 → 在可延迟唯一约束下重排两侧顺序 → `tree_version` 加一。
- 事件：`tree`。

**改名和删除目录**

- 改名：`PATCH /folders/{id}`（`{name}`），校验同级唯一；实际改名时递增 `tree_version` 并发 `tree`。
- 删除：只允许空目录。确认后调用 `DELETE /folders/{id}?expectedTreeVersion=…`；不是最后一个顶层目录、也没有定时任务以它为新建位置时才删除。失败为 `FOLDER_NOT_EMPTY`、`LAST_ROOT_FOLDER` 或 `RESOURCE_IN_USE`。

**删除画布**

- 接口：`DELETE /canvases/{id}?expectedTreeVersion=…&expectedRevision=…`。
- 事务：锁空间行 → 按文档、节点、运行、执行的顺序加锁 → 有 `READY`、`RUNNING` 或 `UNKNOWN` 的运行时拒绝 → 释放运行固定的资源，删除节点、分组、运行状态和资源关联 → 删除目录边和文档 → `tree_version` 加一。文件对象异步回收。
- 事件：`tree`；绑定该画布的窗格回到「新会话」。

## Workspace 与成员

管理员在系统设置中使用 `/api/admin/workspaces` 创建和维护 Workspace；创建后没有成员。管理员可读取全量空间元数据并管理成员，成员名单通过 `GET /api/admin/workspaces/{workspaceId}/members` 获取。对 `/api/admin/workspaces/{workspaceId}/members/{userId}` 的 `PUT` 分配成员，`DELETE` 移除成员，两者成功返回 204。管理权限不构成成员资格；管理员须显式加入空间，才能访问其目录、对话、画布或任务。

工作台调用 `GET /api/workspaces` 获取当前用户的 Workspace 列表；无分配时显示「尚未分配工作空间」，不会自动创建。列表包含归档项；归档不撤销成员关系，成员仍可显式打开并使用归档空间。空间内操作使用 `/api/workspaces/{workspaceId}/…`，由服务端校验成员及目标资源归属。分配、移除和空间元数据变化后，客户端经 `{kind:'workspaces'}` 列表订阅重读；变更提示数据为 `change:'workspaces'`。空间内更新走 `{kind:'workspace',id:workspaceId}` 订阅。待处理来源字段 `source.kind` 区分 `WORKSPACE` 与 `AGENT_TASK`。

成员移除后，新请求与实时推送必须重新授权；已被接受的执行不因此自动取消。附件访问还要求 Session/Canvas 实际持有 Blob；空间成员关系或知道 Blob ID 都不能代替持有关系。上传预约、完成、取消和消费仍由上传者控制，成员不能消费他人的私人上传。撤权后不再签发新的预签名地址，已签发的地址仍可在有效期内使用。

## 定时任务

**新建与编辑**

定时任务属于 Workspace，自动执行身份由非空 `ScheduleDTO.runAsUserId` 表示。创建时由服务端将当前成员设为执行人，不接受指定其他账号。成员移除后，其负责的该空间任务暂停；账号禁用时，同账号负责的各空间任务暂停。重新加入或重新启用不会自动恢复任务。

用 `GET /schedules` 读取任务，`POST /schedules/preview` 试算未来三次，`POST /schedules` 创建，`PATCH /schedules/{id}` 带 `expectedVersion` 更新。只有仍是成员的执行账号可以编辑自动配置或启用任务。成员可对暂停的任务单独提交 `{expectedVersion, runAsSelf:true}` 接手；确认配置后再启用，历史记录不随接手改写。遇版本冲突时回读任务并保留输入，由用户重新确认。

**启停、立即运行和删除**

- 暂停：成员用 `PATCH /schedules/{id}` 关闭自动触发，不停止已提交回合。
- 立即运行：任一成员用 `POST /schedules/{id}/runs` 以本人身份触发，暂停任务也可运行。不改自动执行人或排期；结果未知时保留原 `Idempotency-Key`，不自动重发。
- 删除：成员确认后用 `DELETE /schedules/{id}?expectedVersion=…` 删除任务、Work 和运行记录，保留已经产生的 Session/Thread。

**执行记录**

- 展开时调用 `GET /schedules/{id}/runs` 取最新五条；「较早」带上 `before` 游标，「较新」由前端保存的本次游标返回。游标按 `(scheduledAt,id)` 倒序分页，不查总数、不使用偏移量。一次只展开一个任务，收起后丢弃游标。
- 收到 `schedules` 实时帧（数据 `{scheduleId}`）时，仍在首页则重新读取首页；已经翻页则保持当前页，避免页边界跳动。
- 点击带 Thread 的记录走打开流程；Thread 已被删除时记录保留并显示「Thread 已删除」。

**自动触发**

下一次待处理排期只存于 `durable_work.available_at`，任务摘要将它投影为 `nextDueAt`；没有 Work 时返回 `null`。Worker 领取到期 Work 后，在业务事务内复验执行账号、成员资格、规则和租约，再触发并推进或移除 Work。运行记录的 `actorUserId` 是当次手动请求人或自动执行账号，记录提交结果而非模型完成。

## 环境

- 列表：沿用现有的环境接口和 `environments` 订阅，圆点按就绪、连接中、离线或不可用显示。只有就绪且具备 VS Code 功能的环境显示打开按钮。
- 打开 VS Code：目标为 `{kind: 'vscode', environmentId, viewId}`。先复验环境可用性，侧栏打开与工作台原生 New Window 共用同一窗格打开流程，始终分配独立 `viewId`，当前窗格为干净「新会话」时直接打开，否则进入窗格选择器（不自动拆分，也不移动既有窗格或继承其目录）。窗格实际放置后才发起认领；最多八窗格，放置失败不创建服务端视图。隐藏或全屏时工作台保持挂载；关闭或替换窗格前按现有退出确认释放视图。
- 失败：环境不再就绪时提示不可用，布局不变；视图绑定失败的状态显示在窗格内。

## 设置

进入设置跳转到 `/settings/:section`，工作区布局保留；左箭头回到原空间。普通用户只看到「界面」，直接打开其它分类时回到偏好设置。Agent、模型、提供商和环境编辑沿用现有接口和未保存确认；系统设置由现有 schema 和聚合版本驱动；同步沿用导出、导入预检和确认流程。设置不订阅空间事件。
