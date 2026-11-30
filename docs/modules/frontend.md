# Frontend 模块

[`frontend`](../../frontend) 是 React/Vite/TypeScript 浏览器工作台。
REST Snapshot 提供权威业务事实，WebSocket 提供对账提示和短暂显示增量；
Pane 布局、未发送输入、上传进度与编辑草稿由浏览器保存。
开发代理和发布打包分别见 [`vite.config.ts`](../../frontend/vite.config.ts)、
[`package.json`](../../frontend/package.json) 与 [Web](web.md)。
页面密度、卡片、控件、状态与文案遵循下文[视觉与交互语言](#视觉与交互语言)。

## 组装与路由

[`main.tsx`](../../frontend/src/main.tsx) 在 StrictMode 下用 BrowserRouter 包裹
[`AppProviders`](../../frontend/src/app/providers.tsx)：
QueryClient → ApplicationContributions → Account。账号进入已登录状态后挂载 ApplicationEvent，由共享 manager 管理订阅。
查询默认关闭自动 retry 与窗口聚焦刷新。

[`AppRouter`](../../frontend/src/app/router.tsx) 声明 `/`、`/chat-spaces/:spaceId` 和 `/settings/:section`。登录不改变地址；`/` 进入本浏览器最近访问的活跃空间，或服务端返回的首个活跃空间，不隐式创建资源。

[`WorkspaceRoute`](../../frontend/src/app/WorkspaceRoute.tsx) 将账号菜单（`AccountMenu`）、[`ThreadPaneRenderer`](../../frontend/src/features/thread/workspace/ThreadPaneRenderer.tsx)、[`DraftPaneRenderer`](../../frontend/src/features/thread/workspace/DraftPaneRenderer.tsx)、Canvas（复用 `CanvasWorkbench`）与 [`VsCodePaneRenderer`](../../frontend/src/features/environment/ide/VsCodePaneRenderer.tsx)、IDE 异步关闭守卫（`IdePaneCloseContext` / `IdeWorkspaceProvider`）及 [`EnvironmentList`](../../frontend/src/features/environment/ide/EnvironmentList.tsx) 组装进 [`WorkspaceShell`](../../frontend/src/features/workspace/WorkspaceShell.tsx)。外壳只认识窗格契约（`PaneTarget` / `PaneRendererProps` / `PaneRenderers`）与通用 `PaneLayout`：目录、当前空间状态与定时任务（[`WorkspaceSchedules`](../../frontend/src/features/workspace/WorkspaceSchedules.tsx) 与 [`ScheduleEditorDialog`](../../frontend/src/features/workspace/ScheduleEditorDialog.tsx)）入口、跨空间 [`WorkspaceInbox`](../../frontend/src/features/workspace/WorkspaceInbox.tsx)、环境操作、窗格内替换/openBeside 和 `?thread=` / `?canvas=` 深链共用打开流程（空草稿直接打开，否则弹出目标选择层；替换或关闭含未发送输入的窗格先确认，IDE 视图先等待关闭守卫；已在别处打开的 Thread 或同环境同 viewId 的 VS Code 移到目标窗格并让原窗格回到新会话（侧栏与 New Window 每次分配独立 viewId），Canvas 可多窗格打开）。目录和目录菜单支持行内新建目录、行内改名与桌面原生 / 触屏长按拖拽移动；定时页签通过 `/api/chat-spaces/{spaceId}/schedules*` 管理空间定时任务（`enabled` 独立开关、预览校验、`expectedVersion` 乐观锁与 409 回读保留输入、立即运行只新增运行记录并展开最新记录、单任务内联执行记录游标栈分页及复用外壳打开对应 Thread 且不改目录状态）。窗格布局、目录展开和侧栏宽度以 `(userId, spaceId)` 为键保存在浏览器；窄屏抽屉仅在焦点位于外壳 DOM 内时消费 `Escape`，避免拦截已 portal 弹层的 `Escape`。`chat-space` WebSocket 的 `tree`、`threads`、`space` 与 `schedules` 只经 500ms 合并后失效回读，不直接写入缓存；`WorkspaceInbox` 分页读取无 `rootThreadId` 的 `GET /api/harness/interactions`（排除 `ENVIRONMENT_WAIT`，按 `rootThreadId` 去重并优先 `CHAT_SPACE`），通过全局 `interactions` `changed` 帧刷新，点击切入所属空间并打开对应 Thread。更多工作区设计见 [工作区设计](../workspace-design.md) 与 [工作区交互契约](../workspace-interactions.md)。
[`WorkspaceSidebar`](../../frontend/src/features/workspace/WorkspaceSidebar.tsx) 负责侧栏尺寸、折叠状态和页签；`WorkspaceShell` 保持目录和窗格的操作边界。全屏卸载侧栏控件但保留侧栏布局，退出全屏时恢复原样。
i18n 文案按同一划分放在 [`catalogs`](../../frontend/src/shared/i18n/catalogs)，key 按业务领域维护固定前缀。
[`application-contributions.ts`](../../frontend/src/app/application-contributions.ts) 在应用组合边界
把扩展一次性展开为只读的 dialogs、overlays 与按 id 索引的 toolRenderers；
重复 extension/contribution id 在组装时拒绝，运行时不动态注册、覆盖或订阅。
扩展是编译期受信任 React module，安装集合由应用组装确定。
tool renderer id 对应后端冻结 rendererKey，缺失时使用默认展示。

shared 提供通用协议与 UI，feature 拥有自己的 controller、query key、业务 mutation 和样式。
feature 之间只能依赖 [`eslint.config.js`](../../frontend/eslint.config.js) 允许清单中登记的入口；
新增跨 feature 依赖须先登记，否则 lint 失败。
Thread panel 消费 timeline presentation 类型，宿主负责 API、realtime 和控制器。

## API 与 wire 校验

[`client.ts`](../../frontend/src/shared/api/client.ts) 提供类型化 `request` 与 `url`，
统一注入 Accept-Language 并设置请求超时。成功响应直接读取资源，空体返回 undefined；
错误响应按 problem+json 解析，`ApiError` 保留 status、code、reason、detail 和 errors。
恢复逻辑按精确 reason 判断，未知 reason 使用安全提示。
用户可见错误文案分两条互不混用的路径：HTTP 失败（`ApiError`）只按 status/code 分类，
401/403、404、409、5xx 与传输层失败各有固定文案，字段校验失败用后端去敏 `detail` 匹配字段文案；
只有本地表单校验抛出的英文文本按文本翻译。错误标题文本不参与分类。

HTTP 路由与传输类型由领域控制器签名与生产 HTTP Jackson mapper 生成到
[`generated/contracts.ts`](../../frontend/src/shared/api/generated/contracts.ts)：
字段、可空性与枚举值跟随各领域模块的 Java DTO，Java long 在请求和响应中都是规范非负十进制字符串，
`Instant` 是 epoch 毫秒整数。Harness Entry payload 与 realtime 事件是 Harness codec 的 JSON，
其中的时间是毫秒精度 ISO-8601 文本，只在投影与解码处由
[`parseCodecInstantMillis`](../../frontend/src/shared/lib/date-format.ts) 转为毫秒，其他形态按无效数据处理；
时间线与视图模型中的时间统一是 epoch 毫秒数字。
Provider、MCP 与 Git 技能包的创建请求把密钥放在可空 `SecretUpdate` 中，
非空时只接受 `SET`；编辑请求的密钥字段必填，`KEEP` / `CLEAR` 必须显式提交。
编辑已配置凭据的 Provider 时，表单提供清除已保存凭据的选项，选中后提交 `CLEAR`。
生成物不手改；漂移由 [`check.sh`](../../scripts/dev/verify/generated-contracts/check.sh)
拦截，`mvn verify` 只跑其中的 Java 产物测试，不执行这个 shell。更新走同目录
[`write.sh`](../../scripts/dev/verify/generated-contracts/write.sh)。

[`contracts`](../../frontend/src/shared/api/contracts) 保留前端细化、便捷类型和选择逻辑；
HTTP 的命令、上传与资源等联合类型消费生成契约，在使用点按 `type` 分支。
浏览器本地存储与应用事件 WebSocket 不经生成契约约束，仍保留结构校验。
service 按职责归属：Workspace、Thread、Environment、Extensions、Catalog、Settings 的接口客户端位于各自 feature；
`shared/api` 只保留 HTTP client、生成契约和 Harness/Agent/Session-file/Storage/Interaction 平台客户端。
[Canvas 接口客户端](../../frontend/src/features/canvas/canvas-api.ts) 由 Canvas feature 持有。
公开 HTTP 路由事实源是生成的 `ApiRoutes`，JSON 字段规则见 [Web 的 JSON 与错误边界](web.md#json错误与信任边界)。
Java long 游标保持字符串，版本比较使用长度与字典序，保留整数精度。

## Snapshot、realtime 与恢复

Thread/Canvas 先读取 Snapshot，再订阅 `/ws/events`。
浏览器只有一个应用事件 WebSocket，连接与订阅由应用级 manager 按资源引用计数管理：
同一资源无论多少消费者只有一条 wire 订阅；共享订阅在当前物理连接完成 `subscribed` 确认后，后加入同一资源的监听者立即收到当前游标的首次 `onSubscribed` 回调（`thread-tree` 同时触发一次 `refresh` 拉取最新快照），重连后自动重发全部订阅，恢复在线或回到前台立即重试。
连接建立后服务端先发 `connected` 帧，manager 用它给出本次物理连接的 `eventNodeId` 与 `connectionId`；
每次重连都是新身份，需要绑定到连接的 IDE 视图必须按新身份重新登记，旧身份不续用。
断线按 250ms..10s 退避重连，退避序列在完成 `connected` 握手后重置：
接受连接却不发 `connected`（或立即关闭）的服务端会继续退避，不会以最小间隔无限重试。
浏览器 online 或页面重新可见时立即重连，并同时重置退避序列（用户侧恢复信号）。
资源只声明自身语义：thread 带 version 与 lossy realtime delta，canvas 带 revision，
interactions/environments 发 `changed` 提示，不携带 cursor。Thread 首载通过
`GET /api/harness/threads/{threadId}` 取得完整权威快照，以其 `headEntryId` 作为 WS 订阅的
`afterEntryId`。`subscribed.cursor` 固定为 `"0"`；后续 WS `snapshot` 从 Entry 游标接续完整历史，
同 version 的 checkpoint 仍参与对账。Canvas 则只在 revision 提示严格大于本地值时读取。
帧的资源、事件名与外层字段均合法但载荷损坏时，codec 丢弃载荷，只经资源 `onError` 报告
`INVALID_EVENT_PAYLOAD`，不影响同一 socket 上的其他资源和 IDE。无法路由的非法帧仍终止连接；
Thread 保留旧数据并显示同步错误，终止后可通过页面重新加载恢复实时更新。

Thread 订阅返回 `RESOURCE_NOT_FOUND` 时，面板标为已不存在，保留缓存历史供查看，关闭执行状态与操作入口；
保留该缓存期间不再读 Snapshot，也不随共享连接重连而重订阅该 Thread。`RESOURCE_NOT_SUBSCRIBED` 只补发
该 Thread 的 `subscribe`，仍使用缓存 head 续接；每条物理连接对该资源最多自动补发一次，此后由用户显式重试。
收到订阅确认才解除未订阅提示；其他资源、共享连接和快照缺口恢复均不受影响。

Thread Snapshot 只有一份 query 缓存，通过
[`thread-snapshot-cache.ts`](../../frontend/src/features/thread/runtime/state/thread-snapshot-cache.ts) 合并。
缓存始终是完整的 root-to-head 历史；只有末 Entry 确为当前 head 时才以它为 `afterEntryId` 请求增量。
响应到达时按当时的缓存合并：完整响应替换缓存，增量保留到 `baseEntryId` 的前缀再按 Entry id 幂等接上，
较旧 version 不覆盖较新缓存，空增量仍更新全部当前状态。增量的基线已不在缓存链上时显式再读一次完整历史，
增量永远不会被当作完整缓存写入。遇到链路缺口、`resync` 或坏载荷时，串行全量 GET 校验完整历史，
再按恢复后的 head 重订阅；GET 失败也会按缓存中的 head 恢复订阅，保留同步错误，等待有效数据或显式重试。
超出单帧预算时，`snapshot-ref` 的顶层 `version` 用于在同一物理连接内跨重订阅去重：已尝试或已覆盖的版本
不会立即再读，较新的溢出版本仍可触发恢复。物理重连后重新计算去重边界，因为同版本的临时状态也可能变化。

执行树通过 HTTP 确认真正的执行根，随后由 WS 推送完整 `snapshot`（`data.nodes`），重连也会推送。
`resync` 和手动刷新发送 `refresh` 控制帧，不新增订阅。仅收到不带 version 的 `snapshot-ref` 时才合并
并发提示、按原 query 回读权威树；较新的合法 WS 快照取消并取代迟到的 HTTP 结果。投影失败或坏载荷
保留旧树并显示刷新失败，继续接收后续推送。没有定时回读。

Workspace 目录按 `{kind:'chat-space',id}` 订阅。`tree` 事件携带递增后的 `treeVersion`，只在它严格高于缓存版本时触发完整目录 GET；重复或旧提示不导致重复读取。`threads` 事件携带 `{change:'threads',treeVersion,thread}`，其中 `thread` 是单个公开执行根的 `WorkspaceThreadDTO`。目录版本一致且目标已存在时，摘要是完整的一行而非操作序列，可跨 Thread 版本直接替换缓存中的旧行，保留其他分支。较旧 Thread 版本和重复摘要丢弃；子执行变化可能在同一根版本下更新状态或最近活动时间。迟到的 HTTP 响应不覆盖请求期间收到的较新补丁。没有目录基线、目录版本超前、目标不存在、载荷无效、收到 `resync` 或 WebSocket 重连时，全量读取目录恢复。

空间列表按无 ID 的 `{kind:'chat-spaces'}` 资源订阅。`changed` 事件的 `data` 固定为 `{change:'chat-spaces'}`，只表示当前登录用户的空间列表已变化；收到后读取权威空间列表，不从事件内容推断名称或 ID。

待处理交互列表订阅全局 `interactions`：[`WorkspaceInbox`](../../frontend/src/features/workspace/WorkspaceInbox.tsx) 在 `changed`、首次订阅与 `resync` 时失效重读 `GET /api/harness/interactions`（分页排空并排除 `ENVIRONMENT_WAIT`，按 `rootThreadId` 去重、优先归属 `CHAT_SPACE` 的条目）。
环境注册表与连接租约订阅 environments：changed、subscribed 与 resync 都回读权威列表；
连接失效是时间事实而非写入事实，客户端只按最早的 `statusExpiresAt` 排一次回读（越过截止点一个短容差），
不轮询、也不维护本地过期集合，租约续期或任何 changed 更新数据后自动重排。

有 READY 环境工具的 Thread（包括只读后代）复用 interactions 订阅，按 parent/YOLO 投影确定真实执行根：
本根 changed、subscribed 与 resync 使当前 Snapshot 失效，同 version 的等待事实也会更新；
普通 lossy delta 仍只更新 overlay，不逐帧 GET。工具的 `requiredEnvironmentId`、`requiredEnvironmentName`、
`waitingForEnvironment` 与 `environmentWaitFreshnessAt` 来自 Work 冻结路由和服务端时间投影，
不从 composer 选择或环境聚合数推断单调用。Snapshot 最早边界与 interactions 的 `freshnessAt`
由 [`useReadModelFreshnessRecheck`](../../frontend/src/shared/lib/useReadModelFreshnessRecheck.ts) 安排单次回读：
同 QueryClient、查询 scope、截止点共用消费记录；续租、换绑与卸载注销旧 timer，
重复返回已消费的旧边界不会热循环，不同 scope 互不抑制。

MODEL_DELTA 按连续 sequence 累积；gap 启动单飞 Snapshot recovery，使用有界退避。
TOOL_PARTIAL 按 thread/invocation/attempt 内 eventId 精确去重，process.output 按 offset。
增量先归约进 refs，再按 animation frame 合并发布。
Invocation 终态和 attempt failure 建立围栏，迟到信号丢弃；
durable 结果到达后退出 transient overlay。

[`thread-events.ts`](../../frontend/src/features/thread/runtime/thread-timeline/thread-events.ts) 将 Entry、活动
Invocation 与 attempt failure 投影为时间线记录。Thread 活动有四态：`RUNNING`、`EXIT_PENDING`、`WAITING` 与 `IDLE`。
RUNNING 表示本地流程未结束（包括审批、问卷、环境阻塞、终态物化与续作）；EXIT_PENDING 表示没有活跃流程，
但仍有已登记且未确认退出的执行代次阻塞收敛或待启动动作；WAITING 仅表示本地已让出执行并等待直接异步
system-reminder 结果；IDLE 表示本地义务及直接异步结果都已收敛。
`executionControl` 是正交的持久执行控制（`RUNNABLE` / `STOPPED`），停止不代表调用已物理退出。
工作条按真实 model/tool invocation 展示执行动画；EXIT_PENDING 显示“等待执行退出确认”，不转 loading 动画；
阻塞、单纯运行中及等待异步结果只显示静态事实。STOPPED 不遮盖尚在途的 model/tool，也不隐藏退出待确认详情。
委派进度按执行树逐 Thread 展示，不由父 Thread 递归投影；所有非 IDLE 状态都计入活跃，任何新增非空闲状态
都不得被误当空闲或已完成。

Snapshot 的 `unconfirmedExecutions` 列出该 Thread 尚未退出的具体执行。只有 `EXIT_PENDING` 才展示详情：
RUNNABLE 时提供“停止并处理”的既有 Stop 入口，不开放放弃确认；`STOPPED` 时才允许逐项“放弃等待”。
正常正在执行且带有 UNCONFIRMED 事实的 RUNNING Thread 不作为异常告警展示。
“放弃等待”按单个 executionId 与当前 `expectedVersion` 显式确认，不自动批量；确认文案必须说明它只停止
等待退出确认，不终止本地或远端执行，执行可能继续产生副作用，恢复也可能与其重叠。成功以服务端完整快照
刷新投影与执行树，命令可用性随快照更新；失败保留原事实并显示友好错误，409 只回读最新事实让用户重新选择，
绝不自动重试或自动恢复执行。该维护动作随投影在根和可查看的只读子代理 Thread 上都可用，其余写入口仍只属于根。

### Thread Debug

从根 Thread 的 Composer 执行 `/debug`，在同一窗格切换到只读诊断。输入控制区暂停，不改工作区布局；
用“关闭 Debug”退出时恢复对话阅读位置和 Composer 焦点。主区域包含下一次请求预览、事件与详情：
宽 Pane 三列，窄 Pane 用页签切换。内部检查器和弹层先处理 Escape，未处理时退出 Debug。
Tool、Skill、Subagent 和 Cache 检查器展示结构化事实。
诊断 POST 从已加载的 Thread 设置取得 model 与可空 environmentName，复用服务端只读规划；
模型、环境与调用身份共同隔离查询，迟到响应不能覆盖当前选择，也不写回历史或触发执行。
响应区分 NEXT_REQUEST_PREVIEW 与活动 FROZEN_INVOCATION，包含发送/过滤工具、稳定 Skill 路径
与冻结请求，排除 credential、认证 header 和 Base64 正文。Subagent 详情展示自己的能力声明与
配置 JSON，不递归展开下级；缓存 NONE 表示无显式缓存控制，不排除 Provider 自动缓存。

运行中的 Thread 另给 FROZEN_INVOCATION：只读取当时已存在的活动 Invocation 的冻结请求，不新建、
复制或延长任何持久事实。事件详情可按需重建某个历史模型输出的请求：
普通模型输出的请求前缀严格截断在该输出的 parent，压缩结果使用冻结的子执行重建；
展示的是用当前 catalog 与配置重建的结果，不是原始网络快照。

## Workspace 与 Thread 提交控制

工作区以 `(userId, space.id)` 挂载：Chat Space 在 [`SpaceDefaults`](../../frontend/src/features/workspace/SpaceDefaults.tsx) 中配置默认 Agent、Environment 与 YOLO 开关；新建空间继承当前空间默认值，新空白草稿窗格继承当前空间的默认设置，已有 Thread、分支与 fork 沿各自历史恢复设置，不受空间默认值改动影响。
Thread 异步操作按 `(threadId, binding epoch)` 隔离；即使 A → B → A，旧绑定的迟到结果
也不能改写当前 UI 或清除新 pending 记录，原 Thread 的草稿持久化仍按自身身份处理。

Session 的完整 Entry 历史是一棵树，Thread 只是树上一条已命名的分支；窗格自身只保存
view 绑定（`PaneTarget`）与布局，不复制 Thread、draft 或执行状态。

已关闭 `TURN_END` 回合 footer 提供“从此处分支”与“从此处新建会话”入口，
分别经 `EntryBranchContext` / `EntryForkContext` 打开 [`TurnCutDialog`](../../frontend/src/features/thread/workspace/TurnCutDialog.tsx)：
按后端规则规范化名称（`normalizeThreadName`）后提交 `POST /api/chat-spaces/{spaceId}/sessions/{id}/branches`
或 `POST /api/chat-spaces/{spaceId}/sessions/{id}/forks`，创建成功后直接在当前窗格替换为返回的 Thread；
409 `THREAD_NAME_EXISTS` 与校验错误留在弹窗中原地反馈。
隐藏或窄屏位置有在途接受、队列或未发送附件时，
其控制层保持挂载但不可聚焦、不可响应快捷键，隐藏布局不解除 busy 门禁。缩小布局不改变同一页面内的草稿：
已就绪附件可直接发送，在途上传继续；若失败，可在恢复 pane 后从附件条重试。附件草稿只在当前页面有效，
刷新不恢复已就绪附件；纯文本草稿继续按原规则持久化。

选择 Thread 或切换窗格会记录一次目标身份的输入焦点意图，等可编辑且 pane 仍 focused、
未被只读层或 Debug 覆盖时复用 Composer 聚焦并把光标放在既有文字末尾；选择其他 pane
会作废迟到意图，后台 Snapshot 更新不会再次抢焦点。
已计划但尚未执行的 Composer 聚焦也在 pane 失去 workspace 焦点时取消。
本地快照按 `(userId, spaceId)` 保存布局、各窗格的 `PaneTarget` 绑定、目录展开与侧栏宽度；
无效的布局快照回到默认单草稿状态。有效布局中的缺失或无效绑定显示为新会话草稿；
同一画布槽位重复绑定时，仅保留布局顺序中的第一个绑定。服务端已保存的对话与画布仍可从当前空间打开。

`PaneTarget` 有四种状态：`draft`（新会话草稿，携带 `draftId` 与可选 `folderId`）、
`thread`（既有 Thread，携带 `threadId`）、
`canvas`（画布视图，携带 `canvasId` 与 `viewSlot`）与 `vscode`（受管环境 IDE 视图，携带 `environmentId` 与 `viewId`）。
新会话草稿使用空间默认 Agent 与模型、变体、环境及 YOLO 配置；已有 Session 固定 Agent，
仅执行根 Thread 可调整模型、变体、环境与 YOLO，子任务 Thread 只读。
配置差异按 `SET_EXECUTION` → `SET_ENVIRONMENT`
前缀发送。忙碌 Thread 的选择立即作为 standalone SET-only 批提交并显示“待生效”，空闲或停止状态保留本地草稿随下一条输入提交；YOLO 走独立控制入口。
执行根仍有正在运行的子代理时，环境菜单提示切换对正在运行的子 Agent 同样生效；
提示只说明生效范围，不改变切换与提交路径。窗格标题由 `PaneHeader` 呈现。子 Thread 的查看头部显示实际 Agent、
`modelName (variant)`、可复制的 Thread ID 与只读状态；返回时恢复前一层。
模型与变体组合统一使用括号格式，包括输入区底栏及其提示、设置变更记录、执行树和 Agent 卡片；
变体来自实际选择，不换算为 reasoningEffort。模型引用和单独选择模型的选项都使用全局逻辑
`modelName`，不拼接 `providerName`；名称本身可以包含斜杠。GROUP 选择不带组级 Variant。

对话按持久 ROOT、SETTINGS 与普通 TURN_START 的设置快照计算 Agent、模型及环境变更。
回合间的 SETTINGS 成为最新 head 时立即展示变化；后续相同快照不重复展示。
无效快照明确提示并中断差值基准，Debug 仍保留一条已识别的 SETTINGS 事件及完整原始数据。

[`ThreadPaneRenderer`](../../frontend/src/features/thread/workspace/ThreadPaneRenderer.tsx) 通过 `useThreadProjection` 读取投影：根 Thread 渲染 [`RootThreadControlArea`](../../frontend/src/features/thread/runtime/panes/RootThreadControlArea.tsx) 与根交互区，子代理查看层由 [`ChildThreadView`](../../frontend/src/features/thread/runtime/panes/ChildThreadView.tsx)（`ConnectedThreadView`）读取自己的投影。
`ThreadPane` 与命令控制 Hook 只消费必填投影；命令批直接从该投影构建。

草稿窗格在首条发送前，把请求体和幂等键保存在当前标签页的 `sessionStorage`，键由用户、Chat Space 和 `draftId` 组成。写入失败则不发送；未知结果锁定编辑，在同一标签页刷新后仍可手动重试，不自动重发。明确返回校验失败时允许修正，幂等键明确被不同请求占用时保留输入并在用户再次发送时换新键；登录失效不改变未决状态。收到接受回执后只清除本次发送的记录与匹配的输入，并在当前窗格打开新 Thread。

已有 Thread 的命令批在发送前冻结幂等键、payload 与顺序；设置批次还冻结 cursor。
`pending-request-store`、`pending-stop-sidecar` 与 `thread-draft-store` 均按 `(userId, threadId)` 隔离未决请求、停止对账与离线草稿，Composer 编辑状态也纳入 `userId` 作用域。写入失败中止发送；未知结果保留相同请求供精确重试或显式放弃。
恢复与清理核对 request identity，避免常规路径覆盖其他 Pane 的记录；先读后写并非跨标签页原子操作。
放弃只清理本地记录，不撤销服务端可能已经接受的请求。
单条纯 USER_MESSAGE 不依赖 cursor，过期 cursor 不会被客户端重算或重试；设置批次仍以精确 cursor 提交，明确 409 保留草稿并交给既有控制面处理。

Stop 复用 stopRequestId 处理未知结果，覆盖当前 Thread 与完整后代。
`stoppedThreads` 保留逐 Thread 取消事实，根 Composer 与目标编辑区只恢复该根的
人工 `USER_MESSAGE`，子代理不建立人工草稿；
`CUSTOM_MESSAGE`、`NOTIFICATION` 与配置命令不恢复草稿。
IndexedDB 按库名惰性复用共享连接（收到 `versionchange` 立即关闭并清缓存，连接关闭、升级中止、`blocked` 或打开失败不保留缓存以便重开），并在同一事务保存草稿与已合并的回执身份；响应和 snapshot 共用幂等恢复通道。
恢复 generation 拒绝跨标签页的陈旧覆盖写，失败明确提示并支持手动重试。
NOTIFICATION 使用系统样式展示，不进入人类消息队列、上下键历史或草稿。
审批复用 decisionId，操作者由服务端解析；切换 ALLOW/DENY 生成新身份。
`ThreadPaneRenderer` 按执行身份分流：根 Thread 提供人工输入与控制，子代理只读取
Snapshot 与用量，展示实际身份，并在顶部提供返回动作；
身份未确认时不挂载控制 Hook。
根面板汇聚整棵执行树的审批和问卷，提交仍携带原始调用的 Thread 与 invocation 身份。
来自子线程的待办提供 `subagent` 按钮，通过 `ThreadInspectionButton` 在原窗格查看，不把 UUID 当作按钮文案。进入子代理后，标题区显示
Thread ID 前 8 位，悬停查看完整值，复制按钮复制完整 ID。
执行结果与任务回执始终交给直接派发的父 Agent，不走根订阅。
子线程只读视图在顶部显示“环境：<名称> · 跟随主对话”：环境名取该 Thread Snapshot 冻结的值，
即规划该回合时执行根已生效的环境；执行根此后切换环境不会改写既有快照，子线程下一回合才使用新环境。
执行根没有环境时显示“环境：未选择 · 跟随主对话”，执行根自身不显示该行。
子代理观察面板从已有 Snapshot 展示 QUEUED CUSTOM_MESSAGE 的“待处理补充要求”，
保留命令 sequence、稳定身份和真实正文；独立于人工输入队列，不提供编辑、删除或重排。
应用后随 Snapshot 更新移出待处理区，历史只展示持久 Entry，不复制待处理记录。
`task` 同步返回结果，工具卡片只读取规范 `task.result` details 中的 thread_id 生成子 Thread 导航：
持久 Entry 的 detailsJson 与 live invocation 的 result.details 使用同一投影。
`running` 进度回执只表示运行中且不重复正文；`completed`/`failed`/`cancelled` 终态在卡片正文展示
子任务报告或失败原文，失败时导航与错误原文同时保留。
续接参数中已有的 thread_id 原样保留；缺失或损坏 details 时完整展示正文，
不从自然语言或正文 JSON 推断链接。

根交互区与工作区共用 `InteractionCardBody` / `ApprovalCard`。非文件变更工具的审批显示一次完整 `argumentsJson`（含 bash 的 workdir），
默认权限原因本地化，额外原因完整展示；允许是唯一主动作，拒绝复用共享 Button 的 ghost + danger。
跨空间待办由 `WorkspaceInbox` 展示所属 `owner.title` 并跳转所属空间与执行根；根面板内交互卡片只按需呈现 `subagent` 入口，不重复显示归属标签。
审批与问卷的写回仍使用原始 Thread 与 invocation 身份，来源导航不改变它。两者遇到 409 时与成功提交一样
先回读最新事实（失效交互列表并请求 Thread 快照刷新）：事项已不在待处理列表就按已由其他端处理移出列表，
仍在待处理就解除锁定、改用新的决定或提交身份，等用户重新确认，不重放被拒的旧决定。

### 文件变更审查与工具卡片

Thread 工具卡片与 ApprovalCard 共享文件变更审查组件。等待审批时，若当前面板已显示同一调用的审批卡，
时间线工具卡只显示工具名、目标路径和等待审批状态；审批卡未加载或当前视图不显示审批卡（例如只读子 Agent）时，
时间线保留审查预览。Pending 收件箱由审批卡展示审查正文。

- **write 审查**：审批卡展示目标路径与完整待写正文，另可展开冻结 Diff；等待审批且没有审批卡时，时间线优先展示冻结 Diff，尚未生成时展示待写正文。参数中显式携带工作目录时一并展示，不补默认目录。时间线全文铺开、不创建内部滚动，审批卡片保留有界滚动；两者都严格保留缩进与空白。
- **edit 审查与真实 Diff**：`edit` 的参数是 `edits` 数组，每个条目一项独立精确替换。模型流式生成参数阶段逐条展示已到达的 `old_string` 与 `new_string`，
  多条时以 `Change i of n` 编号，`replace_all` 条目单独标注，全部明确标注为输入而非真实文件变更；
  参数流结束后进入准备状态（preparing spinner），等待后端预检生成 `approval.editReview`；
  就绪后立即整体替换为真实文件 diff（包含 canonical 绝对路径、多 hunk 真实行号与变更行），不再逐条重放输入。
  若缺失或无法解析有效 review，禁用“允许”按钮，保留“拒绝”。
- **展开与结果呈现**：write 与 edit 审查预览期间完整显示；结束后默认截取前 10 行。执行成功后，展开的补充正文呈现简洁的本地化提示
  （中文“写入成功”/“编辑成功”，英文“Write succeeded”/“Edit succeeded”），不在成功结果中重复回显文件正文或 diff；
  执行失败时不隐藏错误详情，也不在产生真实终态前虚假展示成功。
- **来源优先级与持久化结构**：优先从持久化的 `approval.editReview` 获取真实 diff（freeze approval 优先）；对于自动放行（无需审批）、YOLO 模式或页面刷新与 GC 后的结果恢复，edit 从持久化结果的 `details.editReview`、write 从 `details.writeReview` 读取真实变更；不从旧/新参数在前端伪造 diff。
- **有损解码提示**：审查 JSON 携带 `lossyDecode`（原文件以 `encoding` 解码时替换了 `invalidSequences` 处非法字节序列）时，审批卡片与工具卡片的 diff 上方按单复数显示本地化警示：write 说明仍含 U+FFFD 的位置保存后会写成 U+FFFD、原始字节无法恢复；edit 说明未修改的内容保留原始字节，只有替换内容中的 U+FFFD 会写入；字段缺失不显示，出现但非法时整个审查无效（禁用允许）。

工具调用、系统提醒、压缩摘要与 subagent 回执共用 `ThreadDisclosure` 只读容器：
header 放名称、关键参数及独立操作，preview 放首要内容，body 放补充内容。
工具卡展开后，详情区的高度上限为 `24em` 和 `42vh` 中的较小值；超出时在详情区内滚动，
到达边界后滚动交给外层对话。使用卡片标题栏右侧的 chevron 展开或收起。
默认收起配额集中在 `disclosure-policy.ts`：bash 最后 10 行，MCP 前 5 行，
其他内容 0 行（包括 read 图片与 ask_user 问答）。write/edit 审查预览使用全部显示配额，
结束后前 10 行。行数按换行符计算，收起窗口再限制 1500 个 Unicode code point；
展开与审查全文不受该字符上限影响，自动折行不计入逻辑行数。截断提示使用英文。
失败原因保留独立错误块，收起最多 3 行，并与普通 preview 共用字符预算；
bash 失败原文已在输出中时不重复。错误色调不随展开状态变化。
用户手动展开/收起优先，partial 到 durable 的投影更新不重置选择。

IDE 目录复制与子代理 ID 复制使用固定尺寸的原地反馈：成功图标短暂变为勾号，
失败变为红色提示图标；不插入横幅或新增布局行，读屏反馈不占空间。

根面板自动查询执行树，在 Widget 区以单行节点展示非 IDLE 后代及其必要祖先；
RUNNING、EXIT_PENDING 与 WAITING 都计入活跃数，停止控制独立展示；非 IDLE 节点不展示 COMPLETED outcome。
不重复根节点，不绘制无活跃后代的空壳。根本地空闲仍继续查询，整树 Stop 仍然可用。
树行、Task 卡和系统回执使用 `ThreadInspectionButton` 在当前窗格打开只读子 Thread。根层保持挂载但隐藏，
保留草稿、上传和阅读位置；返回时弹出当前查看层，不动浏览器历史。内部执行没有公开的页面地址；
公开 Thread 通过 Chat Space 深链打开。执行树刷新失败保留最后有效快照并显示错误。
输入编排由 `ThreadComposer` 持有，DOM、光标、IME 与 Pill 由 `ComposerEditor` 隔离。
工具卡片按各自 invocation 的结果判定终态：同批其他调用尚未物化 durable 结果时，
已完成调用仍显示其结果，等待审批的调用保持未决。结果配对使用
`assistantEntryId:callIndex`，相同 toolCallId 的历史结果不会占用当前调用。
终态结果优先于尚未结束时的 partial。工具名与参数属于同一 inline 文本流，保留换行、可选中复制，
长路径在剩余宽度自然折行，不横滚；状态与展开图标占不收缩的尾部。
工具状态直接保留 invocation 的 READY（排队或权威环境等待）、WAITING_APPROVAL、WAITING_INPUT、
RUNNING、SUCCEEDED、FAILED、CANCELLED 与 UNKNOWN。只有 RUNNING 标记 `aria-busy`；
没有 invocation 的模型调用草稿不表示已运行或成功。task 卡片将子 Thread 的冻结 Join 结果呈现为完成、失败或取消，并保留子 Thread 导航；仅 Join 的完成状态表达执行成功，不替用户验证报告内容。
Thread 处于等待审批时活动条显示“等待审批”；实际工具等待环境且没有其他执行中调用时显示真实环境等待，
不与工具行相矛盾，Footer 不重复解释等待原因。通用执行文案为中文“执行中”、英文“Working...”。
Thread 的待处理卡片读取 Invocation 事实：`WAITING_INPUT` 呈现冻结问卷卡片（单选/多选/自定义输入项，支持提交回答或明确拒答），`WAITING_APPROVAL` 呈现冻结调用的审批卡片（允许或拒绝）；审批和问卷回答均由用户显式提交。单选题使用圆形单选控件，方向键在组内移动，空格或回车选定；多选题使用独立复选控件，已回答时只读展示所选答案。问卷参数无法解析时以告警横幅说明无法显示该问题，原始参数默认收起，拒答仍是可用的退出路径。

### 思考、系统通知与压缩卡片

模型请求失败卡展示本地化失败类别和供应商错误摘要，HTTP 状态作为辅助信息。原始响应默认折叠，展开后可查看和复制全文；无法解析 JSON 时，摘要展示截断的原始文本。

思考框无 Header、标题或内部分隔线，展开/收起按钮位于第一行末尾：收起时合并为一行，按可用宽度保留最新尾部，左侧显示省略标记；展开时由 MarkdownRenderer 渲染；空思考不留空框。
工具静态正文从顶部阅读，只有仍在执行的 bash 流式输出默认跟随底部；用户上滚后暂停，回到底部恢复。工具、思考与压缩卡片通过冒泡的阅读意图通知外层暂停跟随；恢复必须来自外层真实滚动回到底部阈值内。外层只对新增记录与显式流式正文更新调度一次布局后贴底，手动展开、样式切换和图片加载不触发外层强制贴底。

`SUBAGENT_RESULT` 和 `TASK_BUDGET` 使用全宽淡色系统卡片，不留图标列缩进。子代理回执展示来源、Thread 链接和结果/错误/partial，信封分段且正文使用安全 Markdown。回执默认折叠，摘要顺序为 agent、真实状态图标、任务预览、执行链接、展开箭头。
压缩卡完整呈现压缩回合的生命周期，四态只来自持久事实：打开中的 `TURN_START(COMPACTION)` 为进行中；
主对话此时不叠加通用工作提示。已保存 `COMPACTION` 摘要且有匹配的 `TURN_END(COMPLETED)` 才显示已压缩，
不依赖 `continueModel`；`TURN_END(FAILED)` 显示回合内 `ASSISTANT_ERROR` 错误码映射出的一句原因；
`TURN_END(STOPPED)` 显示已停止。卡片位于原压缩回合位置（此前对话之后、后续对话之前）。
已压缩卡片默认折叠，展开后完整摘要复用 `SystemMessageCard` 外壳与 `SystemMessageBody` 安全 Markdown，不支持
的 XML 标签保留为普通文本，摘要只读取 `COMPACTION.payload.summaryText`。

带分支 Thread id 的卡片提供“查看执行”。执行视图复用子代理的只读对话外壳与助手输出，沿用 Thread 快照和实时流，
仅投影共享快照中切点之后的分支内容。对话不显示祖先历史、压缩指令或工具气泡；内部指令、用量和被停用工具的结果可按需展开诊断。
执行输出是候选摘要，是否已应用以主对话压缩卡为准。执行中可停止，执行视图没有 Composer。
最新一次成功压缩的切点之后，首条保留 Entry 之前有一条“以上内容已压缩为摘要”分隔线；失败或停止的压缩不移动保留段。
压缩分支只从压缩卡进入，执行树与 Thread 列表始终排除 `COMPACTION`。

## Canvas 编辑与上传

从目录菜单新建画布，确认名称后写入当前空间和目录，再选择打开窗格。取消选择窗格不会删除已创建的画布；打开已有画布不做写入。同一 Canvas 可在多个窗格打开，共用文档快照；各视图有自己的选区、视口、草稿和待确认命令。打开请求只指定画布；绑定新视图时分配该画布最小的空闲槽位（0–7），不改变其它已打开的视图。刷新恢复布局中已绑定的槽位；关闭后再次使用同一槽位会恢复该槽位保留的本地数据。
空画布提供与左侧“+”相同的添加入口，说明如何添加资源和运行 Function，添加首个节点后引导消失。

[`CanvasCommandQueue`](../../frontend/src/features/canvas/command-queue.ts) 串行提交冻结命令批，
冲突由每条命令的语义前置条件裁决。patch 连续且较新时应用，
空回执或 revision 缺口回读 Snapshot；语义 409 结算操作并保留草稿供人工恢复，
未收到确定结果、登录失效或收到 408/429 时保留原 key/body 并阻塞本视图队列；收到回执后回读或落盘确认失败也不清除原请求。冲突横幅为可恢复状态提供重试入口。
重命名和编辑已有文本节点时冻结对应名称／资源基线；恢复的文本草稿沿用其保存的基线。远端已改动时按冲突处理，只有用户明确选择按最新内容重试才更新基线。
单删与选区删除在触发时冻结资源、函数与分组成员基线。删除节点前先保存待提交的函数草稿；
由删除触发的保存也使用点击时的函数基线；只有从该基线连续确认的自有保存值可以推进删除的函数基线，远端变更仍由 CAS 裁决。
保存失败或画布切换时停止后续删除；删除期间不为目标节点接收新的函数草稿。

草稿、待确认命令与视口统一按 `userId` 与 `canvasId/slot` 区分用户和视图；草稿和待确认命令还按编辑会话隔离。服务端仍按账号校验画布归属。
IndexedDB 按库名复用共享连接；草稿 ACK 先按节点合并并在单个 `readwrite` 事务内每节点读写一次，物理完成后才删除持久 operation，草稿保存与 ACK 共用序列化链；
位置草稿移除时比对旧键集合与坐标，只移除仍匹配该位置的 `position` 字段而不触碰更新后的坐标或其他字段草稿；generation 防止旧响应清除新输入，卸载围栏保护底层存储。
“已保存”要求 command、draft 均无 pending 且无 storageError。
bfcache 恢复时复验 scope 所有权，活标签冲突触发安全 reload。

添加 Function 或打开已有 Function 的配置时，目录加载、读取失败与目录缺少函数分别反馈；读取失败可就地重试。
Function 配置使用扁平 args，资源引用为 `{type:'resource',nodeId,index}`。
复杂 prompt/references 使用完整 JSON 编辑模式；连线前 flush 目标 Function config。
同一节点的 Function Run 按 `(userId, canvasId, nodeId)` 在当前账号各窗格间共享未决请求，同一页面同时只执行一次该节点的运行控制动作。Run 提交前冻结 requestId 与请求：确定拒绝清理记录，登录失效、408/429、5xx 或网络断开保留原 attempt。UNKNOWN 展示人工核查入口，执行与 pin 契约见 [Canvas](canvas.md#function-run)。

上传共用 Worker SHA-256 → reserve → PENDING PUT 或 READY 去重 → complete → 命令消费。
每个 await 后校验 batch epoch；切换目标或卸载作废整批。已完成上传由服务端过期回收。
下载/渲染时签发短期 URL，客户端按返回的 URL 和安全 headers 访问。

## 用量与状态 Footer

Footer 的 token 与费用只取 Entry 的读取投影事实：费用只来自 `usageCost` 投影，绝不从 assistant
metadata 自行定价；durable 用量按当前 catalog 价格现算，不写回历史，模型已删除或无法解析时保留 null。
金额先用精确十进制求和，再统一四舍五入到最多 6 位小数并去掉尾随 0；精确值落在 (0, 0.000001)
时显示 `<$0.000001`，精确 0 才是 `$0`。上下文占用只使用最近一次模型调用的输入估计
（input + cacheRead + cacheWrite），绝不用分支累计量替代。
输出 `outputTokens` 已包含推理 token，测速仅用该输出量除以解码耗时；不额外累加推理。
缓存写入使用 `cacheWriteTokens` 总量，不叠加 TTL 分桶。
usage 必须报告四个非负安全整数：inputTokens、outputTokens、cacheReadTokens、cacheWriteTokens。
缺失或非法时不合成读数；reasoningTokens 和 providerTotalTokens 未报告时保留未知，聚合时也不补零。
assistantMetadata 缺失或为 null 的人工 ASSISTANT 消息不计用量；显式空对象、数组、非对象值或损坏 usage 时，
该回合及分支的完整计数、总费用传播为未知，不把后续已知项目伪装为完整总量。
安全整数累加溢出也保留未知；推理计数不得超过输出。合法 usage 仅缺推理计数时，
仍保留后端已提供的费用，不在前端重新定价。
摘要固定保留 `↑input · ↓output · RcacheRead · WcacheWrite · cost · cache N.NN% · X tok/s`
全部字段，R/W 为零时也不省略。未知计数、费用与缓存比例展示 `—`，没有测速样本时展示
`— tok/s`；真实 0 正常保留（如 `$0`、`0 tok/s`）。
缓存比例缺少计数或分母溢出时显示 `—`，只有已知输入总量为零时摘要显示 `0.00%`。
费用未计量时不假定币种；hover 仍明确区分未计量与真实零值，展示默认值不写入统计事实。
单行保留全部事实，桌面放不下时由 CSS 省略，小屏可横向滑动查看。Hover 给出环境、上下文与用量三组完整数字（含推理与缓存分项），
措辞统一为“未缓存输入 / 输出 / 推理 / 缓存命中率”等全称。组间使用 `∣` (U+2223)，统计项使用 `·` (U+00B7)，环境名无前缀。
累计口径覆盖全部 Entry，包括正常对话里不投影的压缩回合；它与对话内已关闭 TURN_END 的回合 footer 是两件事：回合 footer 在时间线展示本轮真实用量与“从此处分支”入口，无可用 usage 时显示“无用量”，只读子代理不显示分支入口。

## 功能入口

AI feature 维护 Catalog、Environment、MCP、Skill 等平台管理页面；工作区草稿（[`DraftPaneRenderer`](../../frontend/src/features/thread/workspace/DraftPaneRenderer.tsx)）在没有可用 Agent 时提示配置或跳转 `/settings/agents`（管理员）与空间默认设置。
新建 Model 时可从已保存的 Provider 拉取上游模型 ID 作为 Model ID 候选，Name 默认跟随 Model ID，
上游失败时就地展示状态与原因。
Agent 目录不区分所有权类型：每个 Agent 都可编辑与删除。表单选择 execution Driver，当前提供
Builtin 的模型与 Variant 配置，Agent 必须配置 execution。无法编辑的其他 Driver 保留原始
settings，不静默改写。
Model 目录在同一列表中区分 `MODEL` 与 `GROUP`，二者共用全局逻辑名称空间；Group 表单按顺序维护
Fill First 成员，并编辑 `fallbackStatusCodes`（HTTP 400–599，可为空）与 `cooldownSeconds`
（非负，0 表示仅本次降级）。单模型表单编辑 `modelId`、limit、abilities、variants 与结构化
pricing；金额输入按十进制字符串提交，不引入 currency 或独立 unpriced 开关，`pricing: null` 表示未定价。
模型和 Agent 的编辑器在宽屏提供区块导航，在窄屏提供单栏和区块跳转；保存按整张表单提交，错误就地定位。
Provider、模型、模型组、Agent 和 MCP 服务的新建或编辑弹窗在关闭时会确认是否放弃未保存的修改。
选择继续编辑会保留草稿；草稿与打开时一致或保存成功时，无需确认即可关闭。
Agent 的工具、技能和子代理在对应区块展开多选；搜索和「已选」只筛选，不改变已选集合。对话和工作流的 Agent 单选可搜索，
选中后只更新表单，保存时才提交。会话内切换 Agent 先校验模型和预设，失败保留已编辑内容。
已配置价格以基础费率、固定三类互斥规则和 ISO 日期调价计划组成；同组规则互斥、组间倍率相乘。
价格编辑器一次编辑一套方案，默认显示当前生效方案。规则收起时显示条件和覆盖摘要；服务端按整份草稿试算费率，不保存草稿。
新建 Model 的 models.dev 候选目录按当前搜索词分页读取：刷新后重取筛选后的第一页，
不把不带 query 的刷新首页混入列表，翻页游标只与产生它的搜索词配对，迟到响应按请求代际丢弃。
Catalog 三个目录页共享 `CatalogRuntime` 上下文：页面控制器负责搜索、过滤与查询聚合；
资源控制器持有编辑器草稿、打开计划、校验、保存与删除确认；查询和写入分别由数据 Hook 承担。
全局弹窗贡献只从上下文读取控制器，不复制状态。
MCP Card 只消费摘要投影，编辑时读取详情（URL 与 headers 的 `configured` 事实）并用 generation fence
保护迟到响应；headers 从不回读，界面只能保持、替换或清除已保存的映射。
Environment 列表卡片摘要显示连接状态、当前或上次 Daemon 版本以及一条运行或待处理状态。
卡片提供安装或覆盖、管理、编辑与删除。“管理”直接展示宿主、能力、配置与最近事件，并提供更新、卸载和轮换 Token。
能力键是完整标识符，按整键换行。事件级别、类型和说明按当前语言显示，原始协议码留在 `title` 提示。
事件区在读取中显示加载状态，失败时可就地重试，仅在读取成功且无记录时显示空态。列表首载失败在内容区重试，
后台列表刷新失败时保留卡片，在工具栏提示并重试；单卡运行快照读取失败不会把缓存中的配置或进度当成当前结果。
创建/编辑复用同一表单：名称仅创建时可改，备注、Studio 地址、Bash、LSP 与代理都属于卡片配置；保存整体提交
`{expectedVersion, note, daemonConfig}`，已安装的 Daemon 热应用，不要求重装。安装弹窗只选择目标 OS 并签发
一次性安装码，生成安装/卸载命令并复制到剪贴板；下载安装脚本时服务端轮换注册凭证，安装码随即失效；
卸载命令只按卡片与目标 OS 生成，不需要安装码或注册凭证。前端不读取长期注册凭据，保存只写配置、不代表已部署。
配置状态由服务端卡片版本与当前 owner 运行快照派生，展示“已应用 / 待应用 / 待连接 / 应用失败 / 未知”，
应用失败时附稳定的 `error.code` 与可空 `field`；配置状态与连接 READY 无关，READY 不代表最新配置已应用。
管理面按 Environment 读取当前运行快照 `{daemonVersion, update, configuration}`：没有本代 owner 快照时服务端返回
`unavailable` / `ENVIRONMENT_UNAVAILABLE`，前端展示“运行状态不可用”，不伪造空快照，也不据此判定已更新或未更新；
更新进度只在快照里出现，按已下载字节与可选总量展示，总量未知时只显示字节数。没有进度时，卡片可显示与当前
运行修订和 Daemon 版本对应的命令回执：“Daemon 已是最新版本”或“更新请求已发送，待确认”。已发送不代表
Daemon 已接受或更新已开始，后续进度与版本仍以运行快照为准。

### 技能包页面

`/settings/skill-packages` 由
[`SkillPackagesPage`](../../frontend/src/features/catalog/skills/SkillPackagesPage.tsx)
提供，页面只消费生成契约，不写手写 decoder。

列表卡片展示包版本、来源与技能数量；Git 渠道另显示最近一次检查的结论。卡片只保留一个主按钮：
观察到的分支 HEAD 与当前版本一致时是“检查更新”，
有更新时是“更新到 `<commit>`”，上传渠道则是“详情”。检查更新只刷新观察值，不改变当前版本；
发布以卡片展示的观察值为 `targetCommit`，并携带当前 `version` 做乐观锁。

新建弹窗在同一处选择 Git 仓库或上传压缩包。Git 渠道创建即发布当时解析出的分支 HEAD。
上传分两个阶段：先选择文件、填写包名与版本并“解析预览”，再在预览里确认后发布。校验阶段只呈现
不可量化的状态；直传阶段用 `XMLHttpRequest` 的上传事件展示真实进度；服务端规范化打包阶段同样只显示
阶段状态。预览展示服务端清单中的技能、按清单推导的文件树、被忽略的目录与变化摘要，摘要中的“仍被
Agent 引用的技能”只是提示，最终阻塞仍以服务端校验为准。发布使用暂存句柄与包的当前版本，新包不带
`expectedVersion`；取消预览会释放暂存归档。

详情弹窗展示概览、技能、服务端归档索引还原出的文件树与归档下载，
并承载编辑与删除。Git 渠道可以修改描述、分支与令牌，仓库地址只读；上传渠道只能修改描述，
带分支或令牌的请求由服务端拒绝。删除使用确认弹窗，包仍被 Agent 引用时展示后端 `detail`
并保留包本身。

失败时优先展示后端 `detail`，缺失时展示错误消息。
文案键集中在 `ai.skillPackages.*`，按钮与标题不使用括号补充说明。

### IDE 工作区

工作区侧栏通过 `GET /api/platform/environment-summaries` 列出当前用户可访问的环境；就绪环境可以打开 VS Code。
侧栏和管理设置页都根据服务端提供的最早租约截止点安排一次回读，显示状态仍以服务端响应为准。
侧栏打开与原生 New Window 共用同一窗格打开流程：每次新建放置始终分配独立 `viewId`（不复用既有视图或继承其目录），当前窗格为干净「新会话」时直接打开，否则通过窗格选择器选择目标窗格（不自动拆分，也不移动既有窗格）。
窗格未放置时不创建服务端视图。iframe 在未触发加载完成前隐藏在 `--surface` 载入遮罩之后；拆分、交换、关闭兄弟窗格、全屏与窄屏切换仅改变布局和可见性，不重载 iframe。
关闭或替换工作台前使用原生保存 / 不保存 / 取消流程；仅在关闭结果未知或控制通道不可用时提示用户确认强制关闭。

`sessionStorage` 按 `userId` 隔离保存当前浏览器标签页的 `browserSessionId` 和各 `viewId` 的恢复描述；发出 claim 前先保存其冻结参数。
不保存入口 URL、引导票据或 cookie。Web Locks 保证同源会话身份互斥；复制标签页时使用独立身份，回到 BFCache 时重新确认锁和视图绑定。
浏览器缺少锁能力时不尝试接管旧会话。

前端恢复状态统一为 waiting-ready / reconciling / binding / ready / detached / gone / error；READY、连接身份变化
与 BFCache 返回都进入同一对账入口。明确拒绝与结果未知分开，不添加轮询抢占、固定延时接管或任意重试。连接内
只允许一个在途绑定操作；旧响应必须经 claim、连接、实例与 epoch 复核，不触发目录切换、终端新建等副作用。
结果未知时先纯读 `/api/ide/environments/{id}/views/{viewId}`：已提交 claim 采用已确认结果；同 owner 但连接或
epoch 变化时用权威 epoch 重新绑定；尚无 view 只按原 viewId、owner 与目录恢复幂等 create；被更新绑定取代返回
`STALE_BINDING`；Daemon 已换代进入 `VIEW_GONE`，不用旧凭据自动复活。视图属于其它 browserSessionId 时
（`VIEW_OWNED_BY_OTHER_SESSION`）不抢占，用户可显式打开独立视图；恢复线索保留，不静默替换成随机新视图。

视图绑定跟随事件通道的连接身份：前端先用 `connected` 帧的 `eventNodeId` 与 `connectionId` 登记
IDE 使用列表，再以同一身份 claim 视图；服务端核对 environment、view、browserSession、claim 与 expected epoch
全部匹配才建立绑定。迟到的成功来自旧连接时，视图保留原 `viewId` 并按 resume 重新绑定到当前连接。
入口 URL 必须是同源 bootstrap 路径（`/ide/{environmentId}/{viewId}/__ide/bootstrap?token=...`），
前端逐项校验后用普通 iframe 嵌入；Studio 与受管环境属于同一可信浏览器边界，不要求独立域名。
本地开发环境由 Vite 的 `/ide` 代理通过 `changeOrigin: false, ws: true` 保留 Host 与 Origin
并透传 WebSocket。

测试入口：[`frontend/src/features/environment/ide`](../../frontend/src/features/environment/ide) 的状态机、存储与
对账单测，[`frontend/src/features/thread/workspace`](../../frontend/src/features/thread/workspace) 的工作区接入与 [`workspace`](../../frontend/src/features/workspace) 的单测及 [`workspace-shell.pw.ts`](../../frontend/browser-tests/workspace-shell.pw.ts)、[`workspace-schedules.pw.ts`](../../frontend/browser-tests/workspace-schedules.pw.ts) 浏览器契约测试。真实浏览器 reload、旧 WS 重叠、复制 tab 与 BFCache 从
[开发与测试](../operations/development-and-testing.md#真实-ide-与-daemon-验收) 的真实 IDE 入口执行；只记录实际
运行结果，不预设固定用例数。

每个 VS Code 视图嵌入在对应工作区窗格（[`VsCodePaneRenderer`](../../frontend/src/features/environment/ide/VsCodePaneRenderer.tsx)），由窗格标题 `PaneHeader` 呈现 `VS Code · <环境名>`（目录存在时附加目录末段名称，截断并保留 `title` 全文）与关闭操作；文件和目录由 VS Code 原生界面打开。托管工作台的 Open Folder、New Window 和关闭此工作区分别对应视图目录切换、分配独立 `viewId` 并经统一窗格选择器打开、以及该窗格的正常关闭。应用只接受来自当前嵌入 iframe、同源且匹配当前 view 与 epoch 的固定动作。

### 图表与结构图

闭合的 `kchart`、`mermaid`、`layers`、`blocks`、`swimlane` 代码块由
[`VizBlock`](../../frontend/src/shared/ui/markdown/VizBlock.tsx) 交给 [KChart](https://www.npmjs.com/package/@fengwk/kchart)
渲染为 SVG：首次遇到图时才按需加载，以容器宽度与 720px 的较小值做紧凑排版，按该排版宽度重绘和缓存；
SVG 裁到图形范围并与正文左对齐。`kchart` 是 JSON 数据图，图上方显示 `scene.heading` 与 `scene.subtitle`，
图下方显示来源与注释。
`mermaid`、`layers`、`blocks`、`swimlane` 作为结构图源码交给 KChart，标题由紧凑排版直接画在图中。
主题从浏览器已生效的语义 token 读取颜色、字体和圆角，适配为 KChart 的值；数据系列沿用 KChart Terminal 主题。图源里 `style`、`classDef` 的颜色按色相归入成功、警告、危险等状态色。
放不下的图保持原尺寸，在图框内横向滚动；无法成图时保留源码，并用纯文本显示首个错误的位置、原因和修复建议。
标签中的 HTML 只保留文字，`click` 回调不执行，网址链接与 Markdown 链接一样在新标签页打开。

应用根通过 `GET /api/auth/me` 判断登录状态，并在标签页生命周期内记录最近已登录的 `userId`。未登录时，登录页显示品牌及可编辑的默认用户名 `kkstudio`，不会读取部署时定制的管理员用户名。HTTP `NOT_AUTHENTICATED` 或事件连接关闭码 `4001` 触发原地重新登录；锁屏弹窗不显示品牌，预填当前账号的实际用户名。同一账号重新登录保留草稿，无论是会话过期后切换账号还是主动退出后登录其它账号，均触发整页重新加载以清空内存态。工作区通过 `useAccount` 读取账号，使用 `AccountMenu` 展示头像、修改密码和退出入口；有未发送内容时，退出前需要确认。

设置通过 `/settings/:section` 打开。所有用户都可在「偏好」查看快捷键；管理员另可管理 Harness 资源、用户、插件及系统配置。系统配置分组由 settings schema 驱动。
未编辑或改回编辑基线时，表单跟随最近读取的服务端设置。编辑后，完整聚合与首次编辑时所见版本一起提交（`expectedVersion`）。保存期间锁定字段和草稿；保存失败保留输入，字段错误显示在对应控件下方。后台回读不覆盖草稿，也不推进它的提交版本；重置丢弃草稿并显示最近读取的值。权限与 apply timing 按封闭类型渲染。

### 配置同步

“同步”分类提供导入和导出，不使用系统设置的保存/重置按钮。
导出默认全选，支持逐项选择并展示自动包含的依赖；请求只提交用户直接选择的条目，
最终依赖由服务端按当前配置补齐。下载固定为 `kk-studio-config.yaml`，始终包含所需凭据。
导入读取 YAML 后先检查，成功才打开确认弹窗，分开展示将新增、将覆盖及将跳过的配置。
硬错误用错误提示拒绝；部分可导入时由用户明确选择“仅导入可用配置”，没有可用项则不提供执行按钮。
预览另列出将清除本机凭据的插件，必须勾选确认才能导入；这与部分导入授权相互独立。
请求提交原文件、部分导入授权及用户确认的插件 ID。若服务端发现受影响的凭据已变化，须重新选择文件并检查新的预览。
实际结果展示已导入及跳过原因，不渲染文件内容。
成功后刷新配置目录；已有未保存设置草稿时保留原样，由用户明确重新加载。
“重新加载设置”成功读取权威聚合后丢弃旧草稿，后续编辑以新读取的值和版本为基线；读取失败时保留草稿。
完整范围与恢复操作见[配置导入与导出](../operations/development-and-testing.md#配置导入与导出)。

### Plugin 设置

`/settings/plugins` 挂载
[`PluginsTab`](../../frontend/src/features/extensions/PluginsTab.tsx)，调用 `/api/platform/plugins`。
卡片展示已安装 Plugin 的身份与版本、配置应用状态、能力、region、认证状态和刷新摘要。
认证 contract 当前为 DEEP_LINK：选 region、打开官方链接、粘贴 callback、提交后清空 password 输入、
重新读取安全状态。callback 不写浏览器 storage，同一请求保持单次提交。
弹窗随 Plugin 身份重新挂载，关闭或换插件后迟到的认证与保存结果不写回新实例。
REFRESH_UNCERTAIN/REAUTH_REQUIRED 要求重新连接，Disconnect 二次确认。
保存时根据插件提供的认证目标字段与已配置凭据判断影响。更改目标会清除旧凭据，
弹窗列出未重新录入的凭据字段，不展示旧值或新值；用户必须勾选确认，切换目标后须重新确认。
新增认证形态须同步静态组件、领域 DTO、生成契约、i18n 与测试；
后端 authKind:null 的管理形态需要先定义对应前端状态。

## 视觉与交互语言

前端是日常工作的工作台。设计首先让当前任务、真实状态和下一步操作容易找到，再以紧凑、克制的布局承载信息。资源列表以智能 AI 卡片为共同基准；业务不同，不应产生另一套按钮、表单、颜色和弹层。

### 从任务选择页面结构

资源列表采用“标题与搜索 → 新建卡和资源卡”。AI 列表把搜索放在子导航右侧；环境搜索按名称或 ID 筛选卡片，不影响运行状态刷新或已打开的管理弹窗。环境卡片用本地化文字展示连接状态。工作区待处理交互保留独立侧栏入口与计数角标。列表不添加营销副标题或没有数据来源的预览图。卡片只呈现识别资源和作出下一步决定所需的信息，标识符与版本保留在诊断和并发协议，不占主视觉。

设置分类在桌面左侧显示，窄屏则通过返回箭头旁的选择器切换。返回箭头回到进入设置前的位置，直接打开设置时回到 `/`。

工作区采用单层内部头部：“返回入口 → 当前对象 → 必要操作”。工作区、画布和对话不重复应用导航头。查看详情、调试或只读执行时，标题与操作反映当前可见对象，不借用隐藏对象的身份。加载失败仍须能返回入口。

编辑围绕用户能理解的字段和结果组织。普通用户无需编辑协议 JSON；阶段配置用阶段列表与字段表单表达。保存、取消、危险操作和错误恢复的位置稳定。背景更新不能改写输入或让未确认的草稿覆盖远端数据。

### 密度与层级

以 4px 为间距步进：同一控件内部 4–8px，关联字段/动作之间 8–12px，卡片和面板内边距 16px，页面区块之间 16–24px。避免在每页任意选择一套 padding，也不靠负 margin 或 transform 修齐标题。

- 正文沿用 13px、1.5 行高；辅助信息 12px，不能用大量灰色小字替代清晰结构。
- 卡片标题 15px、600 字重；页面标题 20–24px。每个区域只有一个主标题，不叠加空白标题栏。
- 普通控件高度 32px，紧凑控件 28px；图标动作点击区域至少 28px，图标通常 16px。紧凑不能牺牲焦点、点击与阅读。
- 卡片图标框沿用 AI 区域的 40px。资源卡不强制固定高度；同一栅格行自然拉齐，不用空白占位字段撑高。
- 资源栅格根据可用宽度自适应，间距 16px。窄窗口先减少列数，再让内容自然换行，不缩小文字或挤掉操作。
- 长标题可截断并提供完整名称；正文、工具参数、错误和任务报告可自然换行，展开后必须完整。
  选择列表与命令列表按可读名称匹配并完整保留可访问名称。
- 针对具体对象的弹窗标题写作“动作或对象：名称”（中文全角冒号，英文 `: `），由带名称占位符的文案键生成。
- 时间统一按本地时间以固定格式 `YYYY-MM-DD HH:mm` 显示（[`formatBackendDate`](../../frontend/src/shared/lib/date-format.ts)）；Environment 事件、Thread 调试详情这类诊断时间线使用同一格式并精确到秒，不随 locale 改变格式。

### Token 分层与门禁

样式 token 只有一个事实源：[`styles.css`](../../frontend/src/styles.css) 的 `:root`，分三层，组件只消费后两层。
功能布局样式跟随各自 feature（如 `features/workspace` 的侧栏与窗格、`features/thread` 的对话/调试、`features/settings`、
`features/thread/runtime/interactions` 的待办），`styles.css` 只保留 reset、通用控件与跨功能共享样式。

1. **Palette**（`--palette-*`）：原始色板，是唯一允许写色值的地方，位于 `@palette:start/end` 标记之间。
2. **语义层**：表面（`--bg` / `--surface` 系列 / `--stage-bg`）、文字（`--fg` / `--fg-muted`）、边框（`--border` / `--border-hover`）、强调与焦点（`--accent` 系列 / `--focus` / `--focus-offset`）、状态（`--success` / `--warning` / `--danger` / `--info`，各带 `-soft` 与 `-border`），以及半透明叠层（`--wash-1..3`、`--scrim`、`--surface-glass`）和阴影。承载文字列表的弹层（下拉、菜单、popover）使用不透明的 `--surface-overlay`，半透明的 `--surface-glass` 只用于叠在画布媒体上的资源序号、播放按钮与小地图遮罩。
3. **组件层**：由各组件自己的 CSS 定义局部尺寸，不侵入语义层。

标尺同样是 token：间距 `--space-1..6` 与 `--space-8`（4px 步进）、字号 `--font-size-xs/sm/md/lg/xl`（12 / 13 / 15 / 20 / 24px）、圆角 `--radius-*`、动效 `--duration-fast/base`、层级 `--z-raised/sticky/dropdown/modal/popover/toast`（局部堆叠只用 0–10 的整数）。字体 `--font` 与 `--mono`：标识符、id、版本号和数据值使用等宽，正文使用无衬线。

| 用途 | Token |
| --- | --- |
| 页面/图形舞台 | `--bg` / `--stage-bg` |
| 普通卡片/控件 | `--surface` |
| Hover/选中层 | `--surface-hover` / `--surface-active` |
| 弹层/抬升层 | `--surface-raised` / `--surface-overlay` |
| 正文/辅助文字 | `--fg` / `--fg-muted` |
| 边框/hover边框 | `--border` / `--border-hover` |
| 主动作/选择 | `--accent` / `--accent-soft` |
| 键盘焦点 | `--focus`（全局 1px 轮廓）/ `--focus-offset`（1px 偏移） |
| 成功/等待/危险/信息 | `--success` / `--warning` / `--danger` / `--info` 及 soft、border |

没有同义别名，也没有 `var(--x, fallback)`：缺失的 token 应补进 `:root`，而不是在使用处兜底。
`npm run lint:css`（[`check-css.mjs`](../../frontend/scripts/check-css.mjs)，由 `styles.tokens.test.ts` 随 vitest 执行）扫描 `src` 下的样式与非测试 TS/TSX，拒绝：未声明的自定义属性、fallback、组件中直接使用 `--palette-*`、palette 之外的 CSS 和 TypeScript 色值、CSS 命名色、偏离字号标尺的 `font-size` 与 `font` 简写，以及大于 10 且不是 `--z-*` 的 `z-index`。

### 颜色与卡片

资源卡共享 AI 区域的低对比表面、细边框、12px 圆角、标题图标、元信息与底部动作。新建卡使用同一尺寸语言的虚线边框；没有图像预览事实时显示类型图标和真实元信息，不展示伪缩略图。
同一卡片的元信息共用标签列，标签不拆词，值可截断或换行。提供商卡片的“基础 URL”与编辑表单同名。内容卡、设置、审批与回执共享表面和控件规范，但保留必要密度与状态。subagent 回执用轻量信息染色，不沿用黑底思考块。Canvas 节点和播放器保留图形、连接、媒体职责，不强套资源卡的底部动作结构。
绿色用于主动作、选中和真实成功，蓝色用于信息，橙色用于等待/提醒，红色用于危险/失败。状态同时使用文字或图标，不能只靠颜色。`READY`、完成和成功只能来自权威事实；已受理、等待与阶段报告不能伪装成目标验收。

### 控件、动作与反馈

普通页面复用 [`shared/ui`](../../frontend/src/shared/ui) 的 Button/IconButton、输入、Select、Switch、Checkbox、NumberInput、Tabs、Dialog、StateBlock、Toast 和复制控件；数据展示复用 Badge（状态语义）、Mono/Code（标识符与数据值）、KeyValue，区块容器复用 Panel 与 Toolbar。普通按钮不写原生 `<button>`；只有菜单项、选项、tab、下拉触发器和画布停靠按钮这类带专有交互的控件保留专门实现。共享组件负责外观与可访问性，feature 负责请求、业务校验、权限和文案。

Runtime 查看层、执行选择面板、命名与问卷的普通操作复用 Button，文本字段复用 TextInput/TextArea，纯图标动作复用 IconButton；局部样式只保留领域布局与必要密度。窗格标题呈现绑定的资源；Thread 内容区提供当前查看层的身份与返回动作。根 Thread 的 Debug 由 Composer 命令进入，子执行从执行树、回执或压缩卡打开。

一个操作区只有一个突出的主动作。编辑、查看和取消采用次级或无框动作；删除、拒绝等明确使用 danger 语义，不能因外观统一而取消确认、在途禁用或并发围栏。多动作卡使用非交互外壳和独立操作，不嵌套按钮，不让编辑/删除触发进入或新建。
加载、空态和错误分别说明真实情况。失败保留输入和明确重试；空态给出下一步，不把失败当空数据。成功提示短暂且不重复；需要决定或恢复的错误留在相关操作处。正常数据由单连接推送失效与权威回读更新，不要求用户手动刷新。
字段错误放在标签之外；有错误时控件用 `aria-invalid` 标记，并通过 `aria-describedby` 引用错误文案的 ID。失败状态块自己提供 `role="alert"`，调用方不重复声明。
Tabs 统一处理图标与文字间距；页签栏放不下时横向滚动，切换后把选中页签完整滚入视野。弹窗底栏统一处理动作间距。Markdown 行内代码与代码块使用带细边框的独立表面，长代码行在块内横向滚动。
弹层沿用同一 portal、焦点陷阱与焦点归还路径。Escape 自内向外只关闭顶层可关闭界面，尊重输入法和在途门禁；关闭不是停止、提交或清除草稿。隐藏 pane 和调试背后的输入不能接收焦点或快捷键。

### 文案与维护

用户操作围绕对话、Thread、会话、画布、Agent 和环境，不暴露独立 branch 实体或内部绑定路径。主导航在桌面和移动端都只显示当前语言的标签。名称、配置标识和用户正文原样保留；系统文案和数量通过 i18n 生成，中英文的语义、单位和占位符一致，英文按需要区分单复数。不以裸 UUID 代替可读名称。大写小标题样式（`text-transform: uppercase`）只作用于拉丁语文案，中文下按 `:lang(zh)` 保留原拼写，大小写敏感的产品术语（如 Thread）不随语言变换。
按钮、标题和菜单只描述操作，不用括号重复英文名称或补充解释；会影响判断的说明使用统一的 `?` 帮助提示（键盘可展开、读屏可获取），链接标签与 aria 名称同样不写括号旁白。单位、范围、计数、快捷键和真实数据对（如 `名称 (状态)`、模型与变体）保留括号，其余解释性括号改为自然语句或帮助提示。
新建入口使用“新建对象 / New Object”，提交使用“创建 / Create”或“创建并进入 / Create and open”。其他按钮也描述操作结果，例如“保存工作流”“返回工作区”；错误说明当前阻塞与可采取的动作。诊断严格区分冻结调用输入与历史重建，不把重建内容称为实际 HTTP 原文。

## 共享 UI 与测试

三层 token（palette、语义、组件）在 [`styles.css`](../../frontend/src/styles.css) 的 `:root`，由 `npm run lint:css` 门禁（见上文[Token 分层与门禁](#token-分层与门禁)）；Canvas 样式由 feature 拥有。
[`shared/ui`](../../frontend/src/shared/ui) 只提供中性组件：controls（Button、IconButton、Checkbox、
Select、Switch、NumberInput、SearchField、TextInput、TextArea、TagInput、FieldLabel、Tabs）、cards（ResourceCard、
ResourceGrid、ResourceCardSkeleton）、overlays（Dialog、ConfirmActionModal）、feedback（Toast、StateBlock、CreateCard）、
data（Badge、Mono/Code、KeyValue）、layout（Panel、Toolbar），
以及 markdown 与 media 内容组件；不引入外部 UI 组件库，
生产代码禁用原生 `<select>`，下拉统一走自研 listbox。
[`ResourceCardSkeleton`](../../frontend/src/shared/ui/cards/ResourceCardSkeleton.tsx) 只替代没有缓存的首次列表读取：
与真实列表共用 ResourceGrid 和卡片基础间距，按栅格实际列数画首行而不是固定张数，普通资源卡与环境摘要卡
各按真实头部、核心行与动作位留位，不锁固定卡片高度；一个容器只给一个读屏加载状态，骨架不可聚焦，
减少动态效果时保持静态。已有缓存的后台刷新保留卡片与可用创建入口，失败与空态由页面自身的反馈呈现。
[`Dialog`](../../frontend/src/shared/ui/overlays/Dialog.tsx) portal 到 body，提供焦点陷阱与关闭后
焦点归还、栈顶 Escape（含 IME 与 defaultPrevented 守卫）与遮罩点击关闭，pending 时禁止 Escape、
遮罩与关闭按钮。普通确认使用 `ConfirmActionModal`，复杂表单使用 `Dialog` 的
`modal-body` 与 `modal-footer`；Catalog 资源编辑与删除确认等弹窗通过
`modal-touch-target` 在窄屏提供 44px 操作触区、
安全区留白和正文滚动，弹窗内 Select 的 portal 选项也遵循相同触区。
[`NumberInput`](../../frontend/src/shared/ui/controls/NumberInput.tsx) 是整数输入
（字符串值、自绘步进），十进制参数保留原生 `step=any` 输入语义。Escape 优先级由
[`blocking-overlay`](../../frontend/src/shared/ui/blocking-overlay.ts) 统一，弹层与菜单优先于 pane 输入。
i18n 支持 zh-CN/en-US，浏览器偏好保存 locale，切换同步 document.lang。
ConflictPresenter 统一展示 409；modal/lightbox 优先消费快捷键。

Vitest/jsdom 测试与实现就近组织，Canvas 集成用例在 feature 的测试目录。
[`test-setup.ts`](../../frontend/src/test-setup.ts) 清理 localStorage、固定 locale、
提供浏览器几何与媒体 stub。测试覆盖 route/extension、生成契约直接消费、草稿恢复、
命令队列、Snapshot/realtime、上传、控制与可访问交互。
构建、lint、coverage 和 E2E 的命令与分类见 [开发与测试](../operations/development-and-testing.md)。

上级：[系统设计](../system-design.md)。相关文档：[Web](web.md)、
[Canvas](canvas.md)。
