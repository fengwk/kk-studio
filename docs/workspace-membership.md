# 共享 Workspace 与数据库精简

**系统管理员分配空间，成员使用空间；放入目录的 Session 和 Canvas 各自只归属一个空间，未消费的用户上传仍属于上传者。** 分配给第二个人，是让他访问同一份对话和画布，不是复制数据。移除第一个人，是撤销他的访问和未来的自动运行，不是删除他的贡献。

本文说明当前代码中的成员访问、定时执行、存储约束和空库切换路径。所有 Studio 节点共用一份 PostgreSQL Schema。账号仍只有 `ADMIN` / `USER` 两种角色，空间不另设 owner、访客、读写等级或资源 ACL。表结构以[唯一 V1 基线](../schema/src/main/resources/db/migration/V1__schema.sql)为准；现有部署切换前须按下文验证备份并获得授权。

## 管理权与内容访问权

| 操作 | 准入条件 |
| --- | --- |
| 列出所有空间及成员；创建、改名、归档、恢复、设置空间默认值、分配成员 | 已启用的 `ADMIN`；只返回管理所需元数据 |
| 列出我的空间 | 仅返回当前登录用户有成员行的空间；管理员也一样 |
| 打开目录、对话、画布、查看待办和历史；创建、编辑、移动、运行或删除内容 | 是对应空间成员，并满足对象自己的版本、归属、执行状态等条件 |
| 用某个 Agent、模型变体或 Environment 发起会话 | 是空间成员；Agent/Model 摘要与 Environment 所有者授权的可选目录均不包含凭据 |
| 管理 Provider、Model、Agent、Plugin 目录 | `ADMIN`；不需要、也不授予任何空间成员资格 |
| 个人 Config Sync | 普通用户和管理员都只同步当前用户拥有的配置；不需要、也不授予任何空间成员资格 |
| 管理 Environment 卡片、签发绑定码和归档 | 该 Environment 的所有者；`ADMIN` 没有额外访问权限 |
| 处理系统插件后台任务 | `ADMIN`，且目标有明确的系统插件任务来源；不是任意未放置的 Session |

例如管理员 M 建立 W，分配给 A、B：M 能看 W 的名称、默认配置和成员，但不能打开 W 的目录树；A 的消息由 B 在同一 Thread 中看到。M 只有**显式**把自己分配给 W，才和其他成员一样获得访问权。这是防止隐式越权的边界，不是对能自行授权的系统管理员的物理隔离。

空间可以没有成员，一个用户也可以没有空间。创建账号、首次登录和创建空间都不隐式分配成员。归档是整理列表，不是撤权：归档空间仍保留成员、内容、待办和定时任务，已分配成员可显式打开。允许归档最后一个活跃空间。停用账号撤销登录、暂停相关任务；不删除该账号的分配。重新启用后可以按现有分配登录使用，但任务不自动恢复。

## 从登录到使用执行资源

1. **拿到账号不等于拿到工作台。** 管理员在[账号管理](../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/account/http/StudioAccountController.java)建号，没有普通用户自助注册入口。登录后[首页](../frontend/src/app/WorkspaceRoute.tsx)从“我的空间”选最近使用的活跃空间，没有分配则显示空态。它不创建个人空间；管理员也必须被分配才有空间正文。
2. **空间提供内容，目录提供能力。** 成员在空间目录发出首条消息，[创建服务](../apps/workspace/src/main/java/fun/fengwk/kkstudio/workspace/WorkspaceSessions.java)在同一事务建立 Session、根 Thread 和放置关系。可以选可用的 Agent、模型和 Environment，不指定时使用相应的空间或 Agent 默认值；Environment 的读写和绑定码签发由卡片所有者授权。Agent 必须有效；Environment 可空，不使用宿主能力时不必安装 Daemon。其他成员随后可以读写这份会话，不会因此获得全局目录的管理权。
3. **连接一台主机涉及三种身份。** Environment 卡片由创建它的 User 所有；只有所有者能读取或修改卡片、签发五分钟绑定码及归档，`ADMIN` 不获得额外权限。目标主机通过 `kk-cli daemon bind --studio <origin> --env <uuid>` 兑换绑定码，Daemon 随后以卡片凭据连接，不使用人的 Studio 登录会话。`POST /api/daemon/bind` 无需浏览器 Cookie，兑换失败统一返回 `401 BIND_CODE_INVALID`。IDE 另验当前登录用户、浏览器使用意图和视图绑定；它不授予对 Environment 的所有权。
4. **使用模型不等于掌握密钥。** 成员看到[Agent 和模型摘要](../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/catalog/http/CatalogSummaryController.java)，不直接配置 Provider。Builtin 在每个回合解析当前模型或组；模型请求使用实际 Provider 连接的凭据。定时任务按自动执行人或当次手动操作者授权，但这个身份不决定要使用哪一把 Provider 密钥。

直接引用用户的五个外键及其区别见 [Schema：账号关联与资源归属](modules/schema.md#账号关联与资源归属)。

## 最终数据模型

```text
studio_user ──< login_session
     │
     └──< workspace_member >── workspace
                                 ├── workspace_folder ──< workspace_resource → Session 或 Canvas
                                 └── workspace_schedule ──< workspace_schedule_run
                                          │
                                          ├── run_as_user_id → studio_user
                                          └── 0 或 1 个 durable_work('SCHEDULE', schedule_id)
```

- **`workspace`**：保留 UUID、名称、规范化名称键、归档时间、默认 Agent/Environment/YOLO、配置 `version`、目录 `tree_version`、创建请求摘要。移除 `owner_user_id`。名称按原有去首尾空白及大小写规则**全系统唯一**，归档仍占名；成员用 ID 而非名称定位。管理员创建请求携 `Idempotency-Key`；按操作、认证管理员及请求键派生稳定创建身份，核对原始请求摘要，同一事务创建一个默认根目录，不写成员行。管理员身份用于请求去重，不是空间所有权。
- **`workspace_member`**：仅 `workspace_id`、`user_id`，均非空。主键 `(workspace_id, user_id)`；反向索引 `(user_id, workspace_id)` 用于“我的空间”。两列分别外键到空间和用户。删除成员行只撤销分配；没有 `owner`、角色、状态、成员数缓存或资源级成员副本。用户禁用不是用户删除，首版不提供硬删账号或空间的管理入口。
- **目录与资源**：所有原空间外键指向 `workspace`。成员共用一套目录顺序、Session/Canvas 归属边和执行历史；资源只能在同一空间内移动。保留类型恰一项、领域外键、同空间复合外键、唯一归属和同级排序约束。成员变化无需改写任何内容或附件行。
- **定时规则**：`workspace_schedule.run_as_user_id UUID NOT NULL` 外键到 `studio_user`，不外键到成员行；移出成员后必须能够保留原任务并显示其暂停状态。对启用任务按 `(run_as_user_id, workspace_id, id)` 建部分索引，支持定向暂停。`workspace_schedule_run.actor_user_id UUID NOT NULL REFERENCES studio_user(id)` 保存本次手动请求人或自动触发所绑定的账号，不跟随后续接手而改变；`SKIPPED` 不表示该账号实际执行过模型调用。
- **身份与配置**：`studio_user`、`login_session` 结构及固定 30 天登录有效期不变；Cookie 不携带成员列表。`storage_upload.owner_user_id` 是上传者身份，照常保留。Environment 使用 `owner_user_id` 归 User 所有，环境版本用于配置 CAS，不作为权限票据；其他资源按各自领域的所有权和授权规则管理。`tree_version` 管目录版本。

## 对外接口和工作台

管理员在「设置 → 系统 → 工作空间」创建空间，从现有账号中选择成员，逐人添加或移除。创建成功停在管理页，不自动打开新空间。工作台只负责选择和使用已分配的空间；两个列表不是同一个查询加前端过滤。

| 入口 | 契约 |
| --- | --- |
| `GET /api/admin/workspaces`；`POST /api/admin/workspaces` | 管理员读全量空间元数据，或带请求键创建；新空间零成员 |
| `PATCH /api/admin/workspaces/{workspaceId}` | 带 `expectedVersion` 更新名称、归档状态或默认值；冲突返回 409 |
| `GET /api/admin/workspaces/{workspaceId}/members` | 只为管理页返回分配名单和最小账号摘要；不加载树、待办、会话或附件 |
| `PUT` / `DELETE /api/admin/workspaces/{workspaceId}/members/{userId}` | 对单个分配关系执行“有”或“无”，重复同一操作不产生额外副作用；添加时要求账号启用。并发修改不同人不覆盖；结果未知先重读，不自动重放相反操作 |
| `GET /api/workspaces` | 我的空间摘要，包含可显式访问的归档项；没有分配返回 `200 []` |
| `/api/workspaces/{workspaceId}/…` | 树、目录、Session/分支、Canvas 放置、Thread 定位、定时任务等工作台接口；空间 ID 和目标资源归属必须一致 |
| 单个 Thread、Session、Canvas、会话附件和 IDE 附件的领域入口 | 原领域负责内容或命令；服务端从目标解析 Workspace 并校验成员，不以客户端传入的空间 ID、角色或用户 ID 授权 |

[账号过滤器](../web/src/main/java/fun/fengwk/kkstudio/web/StudioAccountFilter.java)将 `/api/admin` 纳入管理员边界。未登录返回 401，普通用户直接调用管理接口返回 403。访问未分配、未放置或不存在的工作台资源统一返回 404；不先通过错误详情、版本冲突或幂等回执透露对象存在。写入仍要求现有精确同源检查。成员名单来自 Workspace，批量用户名/启用状态来自账号服务；Workspace 不接管账号表的 SQL。Agent/Model 摘要和 `GET /api/canvas/functions` 是供已登录用户选择能力的目录；Environment 只按所有者授权读取，不返回凭据；运行某个 Canvas Function 则必须校验具体画布。

页面统一 `/workspaces/:workspaceId`，Thread 深链为 `/workspaces/:workspaceId?thread=…`；首选空间仅是按用户保存的提示，必须命中本次成员列表。无成员显示「尚未分配工作空间」，只有归档项则显示归档入口。两种空态都保留账号和设置入口；管理员即便零成员也能进入管理页，普通用户没有创建按钮。对于明确但无权的深链，显示不可访问，不用其他空间冒充目标。

**选择本次会话使用的 Agent，不等于修改空间默认 Agent。** 新建 Session 请求支持 `agentName`，未提供时使用空间默认 Agent。模型变体按所选 Agent 的设置解析，不新增空间默认模型列；环境和 YOLO 沿用本次显式值优先、空间默认值次之的规则。若两处都没有可用 Agent，让成员在草稿中选择，不要求先获得管理员权限。选择按服务端目录与 Driver 能力校验，在接受首条命令时冻结；改全局配置和改空间默认值仍只限管理员。已存在会话的固定 Agent 不被覆盖。

产品实体统一为 `Workspace`，实体 DTO 用 `id`，其他 DTO 的空间引用和 URL 参数用 `workspaceId`。待办用 `source` 区分 `WORKSPACE` 和 `AGENT_TASK`，通用事件信封只保留自己的 `id`。旧客户端的路由、订阅类型和本地状态键不在当前接口契约内。

## 一条授权路径覆盖所有资源

账号服务回答“谁在请求、账号是否有效”；Workspace 回答“资源放在哪里、此人是不是成员”；Harness/Canvas 回答“目标是否属于所指的执行和资源、当前能否操作”。三个问题缺一不可。

1. 平台保留 [ResourceAccess](../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/orchestration/ResourceAccess.java) 作为面向产品资源的授权入口。[现有归属端口](../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/orchestration/ResourceOwnership.java)改为窄的 Workspace 归属与成员查询，由 [Workspace 查询实现](../apps/workspace/src/main/java/fun/fengwk/kkstudio/workspace/WorkspaceResourceOwnership.java)提供。Session/Canvas 通过放置边解析；Thread/子执行通过实际执行根解析其 Session。例如待办的一页有 30 个根：Harness 批量取根 ID、根 Session 和类型，Workspace 按去重后的 `session_id` 集合查放置，按 `workspace_id` 和当前 `user_id` 左连成员。查询内部能区分「未放置」和「已放置但不是成员」，无需为 30 个根分别加载快照、名单或做 30 次授权。Harness 内核不认识成员表，Canvas/IDE 不自行复制成员 SQL。
2. 业务入口先验证权限，再读正文、回放幂等结果或接受写入。对「空间 + 对象」还须核验同空间，对「Thread + Entry / Invocation / Blob」还须核验父子或持有关系。目录树、Thread 快照/流补读/执行树/Debug、历史请求预览、发送/Stop/压缩/YOLO、审批/问卷、branch/fork、Canvas 快照/命令/Function 启停和 UNKNOWN 核查、定时任务及记录都走此边界。创建 Session/Canvas 时以目标空间授权，领域对象与放置边同事务落库。会消费个人上传或绑定执行人的创建请求，把认证用户计入确定性请求身份，再核对原始 payload 摘要；另一成员使用相同请求键不会被记作原请求人。空间成员身份不赋予查看全局配置凭据的权限，Debug 和请求预览也不例外。
3. 插件例外是**正向证明**：由 Harness 从持久事实确认实际执行根的 `ThreadKind` 为系统创建时写入的 `PLUGIN_TASK`，当前目标属于该根，且根 Session 没有产品放置，才允许管理员走插件任务操作。已放置但非成员，与未放置是两种不同结果；归属端口缺失、查询失败、普通孤立 Session 均不能当作插件任务。只有 Session/Entry ID 的接口也须能证明相应归属，否则拒绝。管理员无成员时，插件待办可从管理员入口独立处理，不借用某个成员的空间。见[插件任务创建](../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/prompt/PluginPromptTaskService.java)。
4. [待办查询](../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/interaction/InteractionQueryService.java)按页批量解析候选执行根和 Session，再批量查成员关系；人工等待、环境等待、条目、总数、分组和后续页使用同一可见范围。服务端可以扫描过滤掉的候选；对外下一页游标只编码最后一条可见项，确认还有可见项才返回游标。`freshnessAt` 只考虑可见等待的状态变化，不暴露其他空间的 ID、标题、数量或下次活动时间。精确 `rootThreadId` 查询、订阅提示及点击后的深链同样鉴权。审批和问卷的决策人从登录取得，保留原决定、答案和版本的精确重放语义；两人并发回答不能得到两份成功决定。
5. 上传预约、完成、取消、消费 READY 上传仍只认上传者。消费在原业务事务中为 Session 或 Canvas 建立持有边之后，其他成员才可读取。签发原件/预览、服务端 raw 内容及 IDE 打开附件均核验**当前成员 + 指定 Session/Canvas 真正持有 Blob + Blob 可用**；相同 hash、知道 Blob ID 或同属一个空间均不能代替持有边。已签发的 S3 下载 URL 受签名截止时间约束，撤权后不再签发，不承诺让旧链接或已下载字节即时消失。见[上传消费](../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/orchestration/HarnessCommandAcceptanceOrchestrator.java)、[附件取址](../web/src/main/java/fun/fengwk/kkstudio/web/HarnessResourceController.java)。

Workspace 授权隔离的是 Studio 内的数据，不是宿主操作系统。普通 IDE 视图仍绑定登录用户、浏览器和视图代次，不是空间共同财产；从空间向 IDE 发送附件时必须同时满足成员和本人视图授权，跨节点在执行端复核。移出空间不会把个人视图转给其他人，也不强杀有未保存内容的编辑器。共享 Environment 上的工具、LSP、终端和 VS Code 仍受 Daemon 的 OS 账号权限控制；不同信任边界应使用隔离的宿主账号或 Environment。见[宿主边界](modules/daemon.md)和[受管 IDE 方案](workspace-implementation.md)。

### 撤权与在途写入如何判定先后

**以接受业务写入的数据库事务为界，不以 HTTP 到达时间为界。** [MVC 拦截器](../web/src/main/java/fun/fengwk/kkstudio/web/ResourceAccessConfiguration.java)可以提前拒绝，但通过拦截器不代表后续事务仍有权限。

- 普通资源写先由账号层对用户行 `FOR SHARE` 复验启用，再对成员行 `FOR SHARE`，持有到该物理事务结束。共享锁允许同一成员在两个 Thread 并行写，账号停用或成员删除则必须等待。需要改变目录结构的操作，先取所需 Workspace 行的 `FOR UPDATE` 再锁成员；普通 Thread/Canvas 内容写不需要为整个空间加排他锁。取得产品锁后，再进入已有的 Harness 执行树/Session/Thread 锁或 Canvas 文档/运行锁；Work 在其既定位置锁定。资源 ID 定位可先作只读提示，但不能替代锁内校验。
- 管理写在事务内按当前角色复验 `ADMIN`。有多个账号时按 UUID 稳定顺序锁定管理员与受影响账号（同人一次），再锁 Workspace 和目标成员行；删除成员与暂停其任务在同一事务完成。账号停用沿用账号层已有管理锁和[同事务暂停回调](../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/account/AccountScheduleSuspension.java)，先锁用户，再按稳定顺序锁受影响的空间、任务，最后处理 Work。多行先取齐上层锁，不在持有下层锁时回头升级或补上层锁。可重复读事务遇到撤权竞争导致序列化失败时回滚，不沿用旧快照重试授权。
- 成员操作先取得共享锁：业务提交在撤权之前有效；撤权先完成：随后尝试的写入拿不到成员行，零命令、零运行、零附件持有。持续 Worker 处理的是已接受的业务，不伪造取消；新的人工操作必须再次准入。首轮写、幂等重放、失败后另开的事务都要遵守这条规则。读取用单条带成员条件的查询，或在同一一致快照内完成授权和取数；缓存不是授权。普通成员请求不持有账号管理全局锁。
- 把检查放在**已有短事务内**：例如 [Canvas Run](../apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/infra/function/CanvasFunctionService.java) 先提交取消状态，再做外部 best-effort cancel；Thread 写后读取要求一致快照时，在提交后按读取契约授权，不把整个请求、网络 I/O 或 WS 发送包在数据库锁里。外部执行结果未知不自动重提。

## 定时任务：执行身份与待触发时间分别只有一个来源

`workspace_schedule` 保存规则和自动执行身份，`durable_work.available_at` 是唯一的下一次**待处理排期**。`workspace_schedule_run` 记录触发或提交结果，不是模型完成结果。所有节点按同一[数据库时间与 Work 租约](modules/work.md)处理任务。

| 操作 | 执行身份与排期 |
| --- | --- |
| 创建 | 当前成员就是 `runAsUserId`，服务端按认证身份填写，不允许指定别人；创建去重范围含空间和创建者。启用时在同一事务建 Work，禁用时无 Work |
| 修改或启用 | 只有当前执行账号本人且仍为成员，才可改自动运行的内容、目标、时间或启用任务。规则和时区不变时保留原排期；改期或从暂停启用时重算。替换 Work 以作废旧 claim，即使只改消息也不能复用原 claim |
| 暂停、接手 | 成员可暂停或删除任务。需要接替时，先暂停，再由新执行人显式对暂停任务提交 `PATCH {expectedVersion, runAsSelf:true}`；该动作只认当前成员自己，不和改规则/启用混发。接手后仍暂停，检查配置后才启用。没有任意用户间的代办授权 |
| 移除成员、禁用账户 | 同一事务暂停指定范围内该账号的启用任务，推进其配置版本、删除对应 Work 并通知。移除成员只作用于该空间；禁用账户覆盖其所有空间。保留任务、原执行人和记录；不影响其他人的排期，重新加入也不自动启用 |
| 手动运行 | 任一当前成员以本人身份点击，暂停的任务也可运行，不改自动执行人、不改排期。手动 occurrence 以「当前账号 + 请求键」区分，自动 occurrence 以规则选定的 UTC 时刻区分；仍用 `(schedule_id, occurrence_key)` 唯一和确定性 Harness 提交键 |

[定时任务服务](../apps/workspace/src/main/java/fun/fengwk/kkstudio/workspace/WorkspaceSchedules.java)和[规则仓储](../apps/workspace/src/main/java/fun/fengwk/kkstudio/workspace/ScheduleRepository.java)遵循以下事务约定：

1. 列表和详情从对应的 SCHEDULE Work 投影 `nextDueAt`，已领取的 Work 也参与投影；`lease_until` 只表示租约截止。无 Work 返回 null；一次性任务处理完可保持 `enabled=true` 而没有下一次。联查锁规则用 `FOR UPDATE OF s`，不提前锁 Work 行。
2. [通用 Work](../work/src/main/java/fun/fengwk/kkstudio/work/DurableWorkStore.java) 对已有行的 `requestAt` 只会取更早值；改期继续在同一事务删旧建新。配置版本与 `wakeVersion` 不是一回事：重建的 Work 可从 1 开始，旧 Worker 必须同时受随机租约 token、版本及数据库截止时间约束。claim、续租和接管不改排期。调度器归还未开工的 `SCHEDULE` 时，用明确的“只释放租约，保留 due”操作：锁行后取数据库时间，token 失配或过期返回未释放，只清租约字段，不改 wake 或 due；沿用已有通知。复用 Work 模块的写入口，不改[其他 Work 的 release 语义](../common/src/main/java/fun/fengwk/kkstudio/common/work/WorkState.java)，不新增第二个调度器。
3. 自动任务先在独立短事务 claim。业务事务先只读定位本次 `workspaceId/runAsUserId`，按账号 → 空间 → 成员 → 任务取锁，复验当前执行人、账号启用、成员存在、规则启用、Work 到期及此次 claim。此身份不要求交互式登录。若执行人、规则或 claim 已换，旧 Worker 无副作用退出。若仍是同一启用规则和有效 claim，但账号已停用或已非成员，则由调度器在原事务暂停规则、递增版本、撤销此 Work 并通知；不提交命令、不生成虚假的运行记录，也不让失效任务反复被领取。数据库不可用不等于失去资格，失败回滚。
4. 保留[补跑与时区算法](../apps/workspace/src/main/java/fun/fengwk/kkstudio/workspace/ScheduleTiming.java)：排期是下界，不一定等于 `scheduled_at`。每分钟任务从 10:00 等到 10:05，最多补最近的 10:05；区间 `[now − 10min, now]` 内没有不早于 due 的规则时刻，则以原 due 记 `SKIPPED/EXPIRED`。不更改夏令时、目标未结算时跳过等规则。正常路径在同一物理事务接受 Harness 命令、写 run、推进到下一时刻或删除 Work；最终锁 Work 后以新的数据库时间复验租约，失权则全部回滚。
5. 已知提交拒绝先回滚可能写入的 Harness 事实；第二个短事务重新授权、核验原 claim/执行人并按原 occurrence 去重，才记 `NOT_SUBMITTED`。该路径从被拒绝那次的 `scheduled_at` 推进，不吞掉两事务间新到期的一次；若已被撤权/接管，不用旧身份补写结果。手动拒绝也按原操作人与请求重放。`ScheduleDTO.runAsUserId` 和 `ScheduleRunDTO.actorUserId` 分别展示配置身份和当次身份；暂停、改名、接手不重写历史。任务被显式删除时，沿用其运行记录随任务删除的既有生命周期。

## 实时撤权与客户端状态

每个标签页继续一条 `/ws/client` Mux 连接，在 `events` 流上复用 Thread、执行树、Canvas、Workspace、待办等订阅。PG 通知是加速失效的提示，不是授权证明。

- **我的列表**订阅 `{kind:'workspaces'}`，不接受客户端 `userId`，线上事件不含成员名单、空间标题或 ID。分配/撤销在同一事务发含目标用户和空间的**内部**通知；各节点只让当事人的标签页重读列表及待办。改名、归档、默认值变化，刷新该空间所有现成员的列表，不只刷新操作者。建零成员空间不广播给普通用户。管理页用独立查询键，进入、返回焦点和管理写入后回读，不借用成员列表。
- **空间内事件**订阅 `{kind:'workspace',id:workspaceId}`。成员共享目录和目录中可见的 Thread 单行摘要；目录版本一致且行存在时可跨 Thread 版本应用，普通状态变更额外完整 tree GET 为零。缺基线、结构变更、断线或 resync 才恢复权威快照。不同成员同时操作仍用现有 Thread/Canvas 版本、命令回执和冲突提示，不引入协同编辑协议。
- **授权到发送端**：[事件处理器](../web/src/main/java/fun/fengwk/kkstudio/web/events/ClientWebSocketHandler.java)的订阅/refresh 检查及周期复核，不能单独保护已经排队的正文。[有界发送队列](../web/src/main/java/fun/fengwk/kkstudio/web/events/EventStreamSender.java)的受保护条目需携带服务端解析的资源作用域和本地订阅身份。撤销通知使对应订阅、初始快照、排队帧及迟到投影作废；保留其他空间订阅。通知延迟或丢失时，在把受保护帧交给传输前按主库当前登录/成员或插件授权做最终准入；可集合核验本批**已就绪**的连接和作用域，不把阳性结果缓存供未来帧使用。含根 ID 的待办提示和快照引用也属于受保护数据。核验由事件流的发送任务串行执行，不阻塞 LISTEN、Jetty 回调或持连接锁等待数据库；背压/查权失败时停止受保护投递，不降级成“沿用旧权”。
- **断线与竞态**：LISTEN 重连、浏览器重连或 refresh 时先重验身份和可见范围，再请求/发送全量快照；过时订阅句柄的异步结果不能复活旧订阅。跨节点回拉的大载荷也必须经过最终用户准入。以传输前最后一次主库授权快照为界：撤权提交后发起的新准入不能成功；先于撤权获准、已进入本次发送的数据可能随后到达。数据库提交和网络发送不是原子操作。周期复核用于清理空闲订阅，而非允许继续发正文的宽限期。
- **个人状态**：最近空间按用户保存；布局、展开状态、草稿、画布视口和未知操作记录按用户与所属空间/资源隔离，标签页身份按实际用途区分。[路由和查询缓存](../frontend/src/app/WorkspaceRoute.tsx)不能在切换账号、刷新成员列表或恢复标签页时先展示未验证的旧正文。确认失权后卸载受影响的窗格、取消请求和订阅、丢弃旧结果、清除服务端正文/快照与签名 URL 的应用缓存，回到仍可访问的空间或空态。属于本人的未发送草稿、结果未知的请求键隔离封存，不转交其他成员、不自动补发；未重新获权不据此打开资源。网络错误不是永久撤权，不因此删除草稿。已授权用户存下的文件、截屏和离线副本不受远程擦除保证。

## 资源、Blob 和上传的持久化约束

**资源放置 ID 取自领域外键。** `workspace_resource.id` 是 `coalesce(session_id, canvas_id)` 的存储生成列和主键。写入只填 Session 或 Canvas 外键，保留两类外键及互斥约束。

**Blob 的可用性由引用数决定。** `storage_blob.ref_count` 非空且非负：正数表示可用，0 表示待删除。新 Blob 从第一份引用开始；按 `(sha256, size_bytes)` 去重的部分唯一索引和 `ON CONFLICT` 使用同一谓词 `WHERE ref_count > 0`。retain、签名、消费只接受正计数；release 原子递减，零计数不可复活。相同字节可以得到新 ID，不能覆盖旧 Blob 的媒体事实。保留持有边、提交后清扫、在途对象写入宽限及墓碑的 `next_attempt_at`、`retire_after`。引用计数对账只产出差异报告，不按报告自动删对象。见 [Blob 仓储](../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/storage/persistence/StorageBlobRepository.java)和[回收入口](../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/storage/service/StorageBlobManager.java)。

**上传只声明 MIME，真实格式仍由服务端判断。** 前端声明缩放后实际上传文件的 MIME，不用源文件扩展名。原始和存储尺寸四列全空或全非空；有尺寸时，必须是合法图片 MIME，四个尺寸为正，并满足像素预算。浏览器直传图片须声明完整尺寸；服务端 staging 可没有尺寸，不能由 `image/png` 补造。完成上传和去重复用时，[上传校验](../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/storage/service/StorageUploadImageMetadata.java)仍核对声明与服务端事实，保留字节探针、长度、SHA、旋转、动画及 HEIC/HEIF 校验。

保留支撑正确性的结构：`workspace_resource` 与 `session_blob_ref` 是放置和持有关系，不是计数副本；`root_thread_id` 用于执行树锁和批量读取，不换为热路径递归。Join、Stop 回执和 Execution Exit 分别回答交付、重复请求和物理退出；Invocation 的恢复现场与历史 Entry 的生命期不同。Canvas 的冻结计划、INPUT/OUTPUT pins、首次接受 revision 和 UNKNOWN 现场继续保留。插件普通配置、凭据和认证尝试分开；连接、节点与实时订阅的租约也各自独立。集群过期记录维护见[多节点生命周期设计](workspace-implementation.md#postgresql-控制记录的有界清理)，不是删表或级联删除业务历史。

## 回归验证

[结构探针](modules/schema.md#测试入口)验证空库基线，SQL 表归属门禁把 `workspace` 与 `workspace_*` 归给 `apps/workspace`。HTTP 回归区分零成员管理员、共享成员和非成员，覆盖管理面、Thread/Canvas、待办、定时任务和上传持有关系。Jetty 双节点测试在同一个隔离 PostgreSQL 上验证：B 移除成员后，A 的 WebSocket 停止发送该空间正文，仍获权的空间和成员不受影响。发送队列测试另外验证通知迟到时的最终授权；普通 Thread 摘要由前端测试验证不重拉整棵目录树。

真实 PostgreSQL 测试用行锁和同步点固定 Thread 接受、Canvas 写入、已领取的自动任务与撤权的先后，检查命令、持有边、run 和 Work 的结果。停用范围测试区分同一账号的不同空间与同一空间的不同账号，验证重新加入或启用不会启动旧任务。

本地用 PG 17 Testcontainers、stub 和内存对象存储。以下命令检查新库和排期；其他测试入口见[开发与测试](operations/development-and-testing.md)。

```bash
env JAVA_HOME="$JAVA_HOME_21" mvn -o -B -ntp -pl web -am test \
  -Dtest=FreshInstallSchemaContractTest,DurableWorkStoreIntegrationTest,WorkspaceSchedulesPostgresIntegrationTest,WorkspaceScheduleHttpIntegrationTest \
  -Dsurefire.failIfNoSpecifiedTests=false
```

Storage 测试分别核对并发去重、零引用不可复活、墓碑清理，以及直传/staging、字节探针和去重命中的校验。前端用 Vitest 验证成员刷新和重登时的缓存边界，用 Chromium 验证工作台与定时任务交互。跨组件用例以 [E2E 矩阵](../scripts/dev/verify/e2e/run-matrix.mjs)的 `--list` 输出为准。

## 空库切换与停止条件

交付**只支持新的唯一 V1**：不搬旧 Workspace、旧定时任务或执行历史，不做旧 DTO/URL/WS/浏览器状态迁移，不用启动时回填成员，不让新旧应用混跑。新库先按生产 profile 初始化管理员，再由管理员创建空间、分配用户。全局配置如需复用，走[配置导入预检](operations/development-and-testing.md#配置导入与导出)；YAML 不是历史备份，不含分配、会话、画布、Blob 引用和插件认证秘密。

实际切换需数据所有者另行批准。按[部署与恢复](operations/deployment.md#空库重建与恢复)确认维护窗口、停写并排空全部 Studio/Worker/Daemon，保存匹配版本的镜像、配置和数据库/S3 一致备份，隔离恢复验证后冻结旧环境。新环境不得因新库“零引用”清扫旧对象；不得修改旧 Flyway 校验和冒充迁移成功。唯一 Flyway owner 初始化独立空库，通过管理、授权、成员协作与拒绝路径验收后再开放流量。

旧会话、任务、画布、执行历史及附件保留在原库和匹配的对象备份中，不从新入口读取。若业务要求从新入口访问旧历史，应停止空库切换。

切换失败保持停写，按原镜像、原库和匹配对象快照成套恢复。新库已经接收的写入不会自动合并回旧库，重新开放前须由数据所有者确认其保留方式。
