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

[`AppRouter`](../../frontend/src/app/router.tsx) 将 `/` 和 `/spaces/:spaceId` 交给 `ChatSpaceRoute`，将 `/settings/:section` 交给 `SettingsRoute`；未匹配的路径显示不可用状态。登录不改变地址；空间列表由 ChatSpace API 提供，首次读取时确保当前账号的个人默认空间存在。浏览器在用户明确选择新建时发送创建请求。

[`ChatSpaceRoute`](../../frontend/src/app/ChatSpaceRoute.tsx) 将账号菜单、Canvas、空间 IDE 与 [`ChatSpaceShell`](../../frontend/src/features/chat-space/ChatSpaceShell.tsx) 组合。工作台路径中的 `spaceId` 是 ChatSpace ID；布局、目录展开和侧栏宽度按账号和空间保存。空间菜单用于切换、新建及进入成员列表；OWNER 管理成员、空间名称和归档。归档前列出仍启用的定时任务；归档不暂停这些任务。直达链接中的空间不在当前账号的空间列表时，工作台转到该账号的默认空间；列表中缺少默认空间时转到 `/`。使用中的空间被归档或访问资格失效时，切换后还会提示原因。

目录与环境视图读取 [ChatSpace API](chat-space.md)。目录同级先列分组，再列会话和 Canvas，两段独立排序。展开会话可打开其任一公开分支；根目录与分组内均可新建目录和 Canvas，二者共用命名弹窗 [`TreeCreationDialog`](../../frontend/src/features/chat-space/TreeCreationDialog.tsx)：未收到创建回执时只能重试原请求或取消；新目录出现在目录中后被选中并滚入视野。目录项的重命名在行内完成。结构写入提交 `expectedTreeVersion`；版本冲突重新读取目录，操作由用户核对后重试。空间事件用于失效重读，不替代 HTTP 的成员、目录和共享事实。

侧栏「环境」页签分为「环境」和「Agent」两栏，都列出本人的可用资源和其他成员共享到当前空间的资源。`ownerId` 标明归属，`sharedInSpace` 表示是否已共享到本空间。只有自己的资源有共享或取消共享菜单。就绪环境可打开 VS Code 或查看已有 IDE 窗口；共享环境前需确认宿主账号权限。

也可在 Agent 设置中选择「管理共享」及目标空间。从空间进入时预选该空间。确认共享前，Builtin Agent 提示模型调用使用共享者的 Provider 凭据并计入其配额，成员无法查看系统提示词或模型设置；Local Agent 提示成员可在有权使用的环境中运行其配置。成员可取消自己共享的 Agent；共享或取消后，空间列表和个人 Agent 卡片的共享空间计数都会刷新。

[`ChatSpaceSidebar`](../../frontend/src/features/chat-space/ChatSpaceSidebar.tsx) 提供目录、状态、环境、计划任务四个页签。目录支持按名称搜索，匹配项保留上级路径；搜索框右侧的「＋」在根目录新建会话、目录或画布。状态与环境的各栏默认全部展开，可独立折叠。折叠栏只保留标题，展开栏平分剩余高度，内容较长时在栏内滚动。计划任务在页签中列出，创建和编辑在独立表单中完成。四个页签在各宽度下都保留图标。就绪环境只显示一行连接状态：空闲、连接中、P2P 或中继。文件路线显示在实际传输处，IDE 数据路线显示在 IDE 窗格。侧栏支持调整宽度和整体收起；`ChatSpaceShell` 保持目录和窗格的操作边界。全屏卸载侧栏控件但保留侧栏布局，退出全屏时恢复原样。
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
Provider 创建请求把 credential 放在可空 `SecretUpdate` 中，非空时只接受 `SET`；编辑请求的 credential 字段必填，`KEEP` / `CLEAR` 必须显式提交。
编辑已配置凭据的 Provider 时，表单提供清除已保存凭据的选项，选中后提交 `CLEAR`。
生成物不手改；漂移由 [`check.sh`](../../scripts/dev/verify/generated-contracts/check.sh)
拦截，`mvn verify` 只跑其中的 Java 产物测试，不执行这个 shell。更新走同目录
[`write.sh`](../../scripts/dev/verify/generated-contracts/write.sh)。

[`contracts`](../../frontend/src/shared/api/contracts) 保留前端细化、便捷类型和选择逻辑；
HTTP 的命令、上传与资源等联合类型消费生成契约，在使用点按 `type` 分支。
浏览器本地存储与应用事件 WebSocket 不经生成契约约束，仍保留结构校验。
service 按职责归属：ChatSpace、Thread、Environment、Extensions、Catalog、Settings 的接口客户端位于各自 feature；
`shared/api` 只保留 HTTP client、生成契约和 Harness/Agent/Session-file/Storage/Interaction 平台客户端。
[Canvas 接口客户端](../../frontend/src/features/canvas/canvas-api.ts) 由 Canvas feature 持有。
公开 HTTP 路由事实源是生成的 `ApiRoutes`，JSON 字段规则见 [Web 的 JSON 与错误边界](web.md#json错误与信任边界)。
Java long 游标保持字符串，版本比较使用长度与字典序，保留整数精度。

## Mux 承载

[`platform/mux`](../../frontend/src/platform/mux) 实现 [Mux 线协议](mux.md)的明文与 Noise profile。
`muxOverWebSocket` 接管已打开的二进制 WebSocket；任意有序字节承载也可直接对接 `MuxSession`。

应用事件管理器通过 `/ws/client` 的 `events` 流请求 `file-grant`，上传 intent 固定 Environment、cwd、空间、会话放置和 `operationId`；读取 intent 绑定空间、`operationId` 与回执 ID。Studio 在目标 Daemon 安装与浏览器公钥及操作范围绑定的 file stream grant 后返回目标信息。`daemonConnections` 以该目标建立或复用 Noise IK + Mux 会话：优先经 Studio relay，并在可用时协商 WebRTC P2P；握手使用空负载，权限由连接 grant 与 stream grant 校验。标签页 X25519 私钥只保存在内存；断线不会自动重放。

[`tempFile.ts`](../../frontend/src/platform/mux/tempFile.ts) 在授权的 `file` Mux stream 上传实际文件原字节、查询同一操作或按读取授权流式写入调用方提供的 sink。上传对 `File` 增量计算 SHA-256，分块等待 Mux 写入并报告进度，收到 Studio 登记回执才算成功。连接中断后沿用同一 `operationId` 查询结果；读取校验整体大小和摘要后才允许提交输出。拒绝状态通过 `TempFileError.status` 返回。
调用方等待 `session.ready`、用 `openStream` 开流；`onStream` 负责受理或拒绝入站流，业务载荷由调用方解释。
流支持异步迭代读取、写入、半关闭和重置。Noise 的认证由调用方验证，密码原语不依赖安全上下文。

## Snapshot、realtime 与恢复

Thread/Canvas 先读取 Snapshot，再订阅应用事件。浏览器通过同源 `/ws/client?build=<Studio 版本>` 建立明文 Mux，打开优先级 1、空参数的 `events` 流。若服务端以 `4000 STUDIO_VERSION_CHANGED` 关闭连接，浏览器停止重连并提示刷新。
流内每条 UTF-8 JSON 消息使用 u32 大端字节长度定界，可从多个 Mux `DATA` 块重组。事件流重置或承载断开后，浏览器重新建立会话并对账。
浏览器只有一个此类 WebSocket，连接与订阅由应用级 manager 按资源引用计数管理：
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

执行树的服务端 wire 契约以完整 actor-visible DTO 列表的 canonical JSON SHA-256（小写 64 位 hex）作为 `cursor`；节点包括 Thread status、`currentActorId`、`headEntryId` 与 Thread `version`。完整 `snapshot` 帧携带顶层 cursor，增量 `delta` 携带新 cursor 与 `{fromCursor,nodes,removedThreadIds}`。客户端可用 `afterTreeCursor` 请求基线补差；服务端仅在该 actor/root 的有界缓存仍有精确基线时补差，否则发 `resync`。完整树或 delta 超过单帧预算时发不含版本的 `snapshot-ref`，由客户端回读权威 HTTP 树；队列 backpressure 不等同快照回退。

Thread 窗格使用绑定的 `threadId` 订阅 `thread-tree`，由服务端解析执行根并发送初始树。共享 events 客户端在本地基线上合并增量，向窗格交付完整投影；断线续订传递最新合并的 `afterTreeCursor`。缺口用 `refresh` 控制帧取得新基线；收到 `snapshot-ref` 才通过 `GET /api/harness/threads/{threadId}/tree` 回读。合法的 WS 投影会取消并取代迟到的 HTTP 结果，不做定时轮询。窗格所用的会话环境 ID 与工作目录来自工作台的目录缓存，不单独加载目录。底栏按该 ID 读取空间环境列表（本人和共享到本空间的环境），以 `online` 显示就绪状态；离线或不再可访问的环境显示不可用。环境事件只触发空间列表回读。

ChatSpace 目录由 `{kind:'chat-space-tree',id:spaceId}` 提供，而非 `chat-space` 元数据失效提示。冷载通过 WS 完整树 snapshot 填充 Query cache，不自动 HTTP bootstrap；订阅/重连使用本地 `treeVersion` 作为 `afterTreeVersion`。后端若保有 actor/space 精确基线，返回聚合 delta `{fromCursor,groups,items,removedGroupIds,removedItemIds}`，前端只在 `fromCursor` 与本地 cursor 一致时应用；cursor 缺失或不连续时发起重新订阅，服务器无法补差时回 `resync`。`snapshot-ref` 触发一次权威 `/tree` HTTP 回读；完整 snapshot 能替换晚到的较旧结果。首棵树到达前，实时连接中断时提示连接状态；`snapshot-ref` 回读失败时可就地重试。正常目录操作与空闲时不做整树 HTTP 重取。`chat-space` 元数据事件仍单独失效读取空间元数据。

工作区侧栏的 Status 面板通过 `GET /api/harness/actor-threads` 读取当前 Actor 最近的执行根，依次展示「等待我处理」「运行中」「完成」「失败」四组；等待我处理同时列出授权交互并支持分页，打开 Thread 行导航至对应会话。Environment wait 不算人工待办。面板复用已登录的事件连接：首次打开读取状态，`actor-threads` 订阅确认、执行变化或重连时重读，`interactions` 推送更新待办。空间成员资格变化时两份列表都重新校验。无需手动刷新或定时轮询；读取失败时可重试。

Schedules 面板编辑 ONCE 或重复排期：DAILY、WEEKDAYS、WEEKLY、HOURLY 和五字段 CRON；本地日期时间按 IANA 时区解释，夏令时不存在的本地时刻跳过，重叠时刻取较早 instant。补跑窗口为 0–1440 分钟，缺省 10；超时/停机后只补最近一次且仅当它仍在窗口内，不追跑更早的所有触发。可编辑 NEW_SESSION（Environment/cwd/可选分组）、CONTINUE（当前 head）或 BRANCH 目标，并指定 Agent 与消息。排期列表显示下次执行，创建/编辑/开关/删除经 HTTP 持久化；手动运行用幂等键提交并刷新该排期的运行记录。

运行记录由 `GET /api/chat-spaces/{spaceId}/schedules/{id}/runs` 分页读取（`before` / `olderCursor`），记录计划时间、开始时间、时区、执行 Actor、`SUBMITTED` / `SKIPPED` / `NOT_SUBMITTED` 结果、原因及可选输出 Thread。记录提交/跳过事实，不代表模型执行完成；调度前后执行状态以相应 Thread 为准。

「我的空间」订阅 `{kind:'chat-spaces'}`，不带 ID；收到空间变更提示时重读当前账号的列表。确认撤权后卸载失权窗格、取消相关请求与订阅，并丢弃迟到结果、正文和签名 URL 缓存。切换账号或恢复标签页时不展示未经验证的旧正文；个人草稿与未知请求键隔离保留，不转交或自动重发。网络错误不等同撤权。

Harness 暴露的待处理交互由服务端按当前授权查询；WebSocket 的 `interactions` 资源用于提示客户端重新读取权威数据。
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

Snapshot 的 `unconfirmedExecutions` 列出该 Thread 尚未确认退出的执行摘要，含冻结回合与原 Actor（若有）。只有 `EXIT_PENDING` 才展示详情：
Local 的 TURN_END 与宿主退出确认分别显示；退出未确认时不发送或接受新的人工输入。`RUNNABLE` 时可停止 Local 回合；`STOPPED` 后，原 Actor 可在任意窗格或刷新后根据该执行的快照摘要看到“放弃等待”，不依赖本地 Stop 回执。
正常正在执行且带有 UNCONFIRMED 事实的 RUNNING Thread 不作为异常告警展示。
“放弃等待”按单个 executionId 与摘要的 `expectedVersion` 显式确认，不自动批量；确认文案必须说明它只停止
等待退出确认，不终止本地或远端执行，执行可能继续产生副作用，恢复也可能与其重叠。成功以服务端完整快照
刷新投影与执行树，命令可用性随快照更新；权限或版本冲突显示服务端原因并回读最新事实，让用户重新选择，
绝不自动重试或自动恢复执行。

### Thread Debug

从根 Thread 的 Composer 执行 `/debug`，在同一窗格切换到只读诊断。输入控制区暂停，不改工作区布局；
用“关闭 Debug”退出时恢复对话阅读位置和 Composer 焦点。主区域包含下一次请求预览、事件与详情：
宽 Pane 三列，窄 Pane 用页签切换。内部检查器和弹层先处理 Escape，未处理时退出 Debug。
诊断查询按模型、环境与用户隔离，迟到响应不能覆盖当前选择，也不写回历史或触发执行。
当前回合和历史模型输出可查看请求历史摘要，摘要仅向当时的配置所有者显示。历史输出的摘要在该输出的父节点截止，不显示 Provider 请求或私有指令。

## ChatSpace 与 Thread 提交控制

工作区客户端状态以 `(userId, spaceId)` 隔离。会话选择 ChatSpace 中当前可用的 Agent 与环境；已有 Thread 的执行设置由其历史与当前回合请求决定。
Thread 异步操作按 `(threadId, binding epoch)` 隔离；即使 A → B → A，旧绑定的迟到结果
也不能改写当前 UI 或清除新 pending 记录，原 Thread 的草稿持久化仍按自身身份处理。

Session 的完整 Entry 历史是一棵树，Thread 只是树上一条已命名的分支；窗格自身只保存
view 绑定（`PaneTarget`）与布局，不复制 Thread、draft 或执行状态。

历史 `TURN_END` 可在原会话新建执行分支；当前 head 为 `TURN_END` 时，`/branch` 按该 head 新建分支。分支选择 Agent 和首条任务，在另一窗格打开，不带走原草稿。

[已完成回合可分叉为新会话](../../frontend/src/features/thread/chat-space/ForkSessionDialog.tsx)。目标默认继承来源空间、Environment 和 cwd，也可选择其他空间及其中的在线 Environment，从该宿主补全工作目录。Fork 提交 `POST /api/chat-spaces/{spaceId}/forks`，路径中的 ID 是目标空间。跨空间成功后提供目标空间入口，不替换原窗格。两个创建表单都在结果未知时沿用原请求和 `Idempotency-Key`；明确被拒绝时保留表单以供修改。新 Actor 或 Fork 不继承 YOLO。

新建会话和[计划任务编辑器](../../frontend/src/features/chat-space/ScheduleEditor.tsx)共用 [PlacementField](../../frontend/src/features/chat-space/PlacementField.tsx)：Agent 先列个人未归档项，再按 ID 补入空间共享项；使用自己的 Agent 无需先共享。新建会话等待两份 Agent 列表都加载成功才选取默认项。Environment 只列就绪项。各自的列表成功返回且没有可用项时，字段下方才提供对应的设置入口；读取失败显示错误。工作目录由内嵌的 [HostDirectoryField](../../frontend/src/features/chat-space/HostDirectoryField.tsx) 补全：聚焦时列出所选 Environment 的宿主目录，可输入路径前缀，也可用方向键选择、Enter 补全；Tab 可接受已选项或已读完所有页的唯一匹配。结果来自宿主而非浏览器，切换环境会清除旧选择。计划任务的新会话目标和 Fork 复用同一字段；未更改的已有放置保持原值。
隐藏或窄屏位置有在途接受、队列或未发送附件时，
其控制层保持挂载但不可聚焦、不可响应快捷键，隐藏布局不解除 busy 门禁。缩小布局不改变同一页面内的草稿：
已就绪附件可直接发送，在途上传继续；若失败，可在恢复 pane 后从附件条重试。附件草稿只在当前页面有效，
刷新不恢复已就绪附件；纯文本草稿继续按原规则持久化。

已绑定 Environment 的会话将选取或拖入的附件原字节上传到宿主 Temp，不按模型图片档位缩放。附件条显示上传进度、失败与宿主离线，发送时只交回执。历史附件可按回执下载，过期或清理后不再可读；需要长期保留时，选择「保存到会话」，之后同一历史附件从会话下载，宿主离线也可用。

选择 Thread 或切换窗格会记录一次目标身份的输入焦点意图，等可编辑且 pane 仍 focused、
未被只读层或 Debug 覆盖时复用 Composer 聚焦并把光标放在既有文字末尾；选择其他 pane
会作废迟到意图，后台 Snapshot 更新不会再次抢焦点。
已计划但尚未执行的 Composer 聚焦也在 pane 失去工作台焦点时取消。
本地快照按 `(userId, spaceId)` 保存布局、各窗格的 `PaneTarget` 绑定、目录展开与侧栏宽度；
无效的布局快照回到默认布局。有效布局中的缺失或无效绑定呈现为空窗格；同一画布槽位重复绑定时，
仅保留布局顺序中的第一个绑定。刷新页面或在同一浏览器中复制标签页会恢复已绑定的 Thread 窗格。
`?thread=<threadId>` 打开当前空间目录中的公开分支；标题取分支标题，未命名时用会话标题。已失去访问权或删除的 Thread 显示不可用状态。

`PaneTarget` 有四种状态：`empty`（窗格没有打开资源）、`thread`（既有 Thread，携带 `threadId`）、
`canvas`（画布视图，携带 `canvasId` 与 `viewSlot`）与 `vscode`（受管环境 IDE 视图，携带 `environmentId` 与 `viewId`）。
空闲时，`/agent` 从已加载的个人与空间共享目录选择 Builtin 或 Local Agent（目录提供 runtime 时一并显示），只修改当前窗格的草稿，不发送请求；没有可用 Agent 时可打开个人 Agent 设置。忙时禁用 `/agent` 和已打开的选择器，输入区显示活动回合使用的 Agent。开轮发送 `expectedHeadEntryId`、`agentId` 和可选的模型覆盖；个人 Builtin Agent 可在发送前选择模型与变体。409 保留草稿并显示冲突原因，不把开轮自动改成忙时追加。活动回合追加只提交 `turnId` 和内容，不切换 Agent；Local 快照明确确认 `steer` 时，忙时输入提示“插入当前回合”；否则提示“将在下一回合发送”，由服务端持久排队。YOLO 仅用于 Builtin 活动回合。Environment 与 cwd 来自会话放置，不属于 `BranchSettings`。

Local 使用当前快照与实时增量显示文本和思考。历史消息只展示 `localHistory` 可见摘要：注入上下文标记、工具名称、输入和输出的记录状态、执行状态、退出码与变更文件数；超出可见列表的条目仅显示数量。当前回合确认 `answer` 能力后，待处理原生提问作为 `LOCAL_QUESTION` 呈现。待办投影的 `answerStatus` 为 `UNANSWERED`、`PENDING`、`UNKNOWN` 或 `REJECTED`：未答可回答或拒答，投递中和未知时只读，确定拒绝且问题仍有效时可用新 requestId 再答。回答 POST 的 HTTP 200 返回该请求的 `requestId`、`questionId`、`status`（`PENDING`、`UNKNOWN`、`ACCEPTED` 或 `REJECTED`）及可选受控 `resultCode`。HTTP 成功不等同于原生接受；接受后问题移出待办。结果未知时保留卡片，只允许等待对账或沿执行根 Stop，不显示重答/拒答动作。已冻结提交使用 requestId 幂等回放，不能把网络重试变成新的原生投递。LOCAL_QUESTION 的服务端定点失效事件促使会话和全局待办重读 REST 投影。Local 不显示按次工具审批或原生图片档位覆盖。子 Thread 的查看头部显示实际 Agent、
`modelName (variant)`、可复制的 Thread ID 与只读状态；返回时恢复前一层。

手动 `/compact` 只能在空闲执行根启动。Builtin 忙时禁用命令；Local 仅在空闲且快照含冻结的 `localRuntimeCapabilities.compact: true` 时显示并查询。Builtin 生成摘要，Local 压缩可继续的原生会话。两个 Driver 都以当前快照对应的 `GET /compaction-availability` 为准，共享 Agent 也由服务端判断。Local 可用性是只读建议：服务端从当前 head 路径选择最近普通 Local 回合的冻结 Agent 设置（含发送时 model/effort 覆盖），不以当前 Catalog 默认值替代，也不在 GET 探测宿主。可用时 `POST /compact` 只发送当前 `expectedHeadEntryId`；服务端重新探测并校验当前授权、Agent owner/version/driver、runtime 兼容性、同一历史前驱与 head，内核再执行 CAS。权限或 head 已变化、NativeSession 无法按冻结设置恢复时明确拒绝，不改发 `turnId` 或消息，也不静默新建会话。子 Thread 不提供此命令。

模型与变体组合统一使用括号格式，包括输入区底栏及其提示、设置变更记录、执行树和 Agent 卡片；
变体来自实际选择，不换算为 reasoningEffort；Local 对话的起始行、模型变更记录和执行树使用 `model (effort)`，未指定 `model` 时显示「Agent 默认值」，未指定 `effort` 时省略括号。模型引用和单独选择模型的选项都使用全局逻辑
`modelName`，不拼接 `providerName`；名称本身可以包含斜杠。GROUP 选择不带组级 Variant。

对话按持久 ROOT、SETTINGS 与普通 TURN_START 的设置快照计算 Agent 与模型变更；Environment 与 cwd 来自 ChatSpace 放置及冻结的回合 placement，不属于 `BranchSettings` 的比较字段。
回合间的 SETTINGS 成为最新 head 时立即展示变化；后续相同快照不重复展示。
无效设置快照明确提示并中断差值基准，Debug 仍保留一条已识别的 SETTINGS 事件及完整原始数据。

[`ThreadPaneRenderer`](../../frontend/src/features/thread/chat-space/ThreadPaneRenderer.tsx) 通过 `useThreadProjection` 读取投影：根 Thread 渲染 [`RootThreadControlArea`](../../frontend/src/features/thread/runtime/panes/RootThreadControlArea.tsx) 与根交互区，子代理查看层由 [`ChildThreadView`](../../frontend/src/features/thread/runtime/panes/ChildThreadView.tsx)（`ConnectedThreadView`）读取自己的投影。
`ThreadPane` 与控制 Hook 消费必填投影；已有 Thread 的输入通过 `POST /api/harness/threads/{threadId}/turns` 提交。Start 冻结 `expectedHeadEntryId`、`agentId`、可选 `modelOverride` 与内容；Append 冻结活动 `turnId` 与内容。每次接受使用 `Idempotency-Key`，200 回执包含 `sessionId`、`threadId`、`commandSequence` 与 `turnId`。

空闲时，`/agent` 只切换当前输入区的 Agent 草稿，不保存配置、不分支，也不开启回合。自有 Builtin Agent 可为下一条消息选择 Model/Variant 或 ModelGroup；自有 Local Agent 可分别输入 model 和 effort，留空的字段沿用 Agent 默认。切换 Agent 会清除未发送的覆盖，共享 Agent 不提供覆盖控件。覆盖只随下一次 Start 提交并与待重试请求一同冻结，不修改 Agent 配置，也不会随忙时 Append 发送。

`SessionCreationDialog` 只提交会话标题、Agent、Environment、工作目录和可选目录分组。结果未知时保留原请求体和幂等键；创建成功后打开返回的 Thread，首条消息和附件与后续消息一样通过 Composer 发送。

已有 Thread 在发送前将冻结的请求体、Idempotency-Key、目标草稿和本地输入草稿写入 `localStorage`；`pending-request-store` 按 `(userId, threadId)` 隔离记录，校验记录结构并回读确认写入，存储不可用或写入失败时不发送。成功回执后按请求身份清除记录；明确未接受时清除记录并把本次输入恢复到该 Thread 的草稿。结果未知时保留同一请求供精确重试；刷新发生在请求途中时，恢复过程将其标记为未知结果。清理与重试均核对 request identity，避免覆盖或删除其他 Pane 的记录；先读后写并非跨标签页原子操作。显式清理未决记录只删除匹配的本地记录，不撤销服务端可能已经接受的请求。`pending-stop-sidecar` 与 `thread-draft-store` 分别管理停止对账与离线草稿，Composer 编辑状态也纳入 `userId` 作用域。Start 冲突时读取最新 Snapshot，由用户确认后再发起新请求。

Stop 复用 stopRequestId 处理未知结果，并绑定发起时的 `turnId` 与 `expectedVersion`，覆盖当前 Thread 与完整后代。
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
子线程只读视图的环境跟随会话放置：顶部显示“环境：<名称> · 跟随主对话”，没有放置环境时显示“环境：未选择 · 跟随主对话”。执行根自身不显示该行。
子代理观察面板从已有 Snapshot 展示 QUEUED CUSTOM_MESSAGE 的“待处理补充要求”，
保留命令 sequence、稳定身份和真实正文；独立于人工输入队列，不提供编辑、删除或重排。
应用后随 Snapshot 更新移出待处理区，历史只展示持久 Entry，不复制待处理记录。
`task` 同步返回结果，工具卡片只读取规范 `task.result` details 中的 thread_id 生成子 Thread 导航：
持久 Entry 的 detailsJson 与 live invocation 的 result.details 使用同一投影。
`running` 进度回执只表示运行中且不重复正文；`completed`/`failed`/`cancelled` 终态在卡片正文展示
子任务报告或失败原文，失败时导航与错误原文同时保留。
续接参数中已有的 thread_id 原样保留；缺失或损坏 details 时完整展示正文，
不从自然语言或正文 JSON 推断链接。

根交互区与工作区共用 `InteractionCardBody` / `ApprovalCard`。非文件变更工具的审批显示一次完整 `argumentsJson`（`shell` 显式指定时包含 `workdir`），
默认权限原因本地化，额外原因完整展示；允许是唯一主动作，拒绝复用共享 Button 的 ghost + danger。
Status 的执行根和待办展示所属 Chat Space。执行根使用响应中的空间 ID 和名称，待办使用 `source.kind = CHAT_SPACE` 与来源 ID。
同空间直接打开执行根；跨空间先导航到所属空间，再从该空间的已授权目录打开执行根。标题、会话放置、可选共享 Agent、Temp 上传和归档均取自目标空间，
失去访问权限后旧入口无法打开 Thread。根面板内交互卡片只按需呈现 `subagent` 入口，不重复显示归属标签。
Status 复用账号已登录的应用事件连接。订阅 `actor-threads` 得到确认、收到变更或重连后，回读执行根的 HTTP 快照；空间成员资格改变时同时回读待办。事件不承载状态事实，无须手动刷新或轮询。
空间元数据查询共用空间缓存前缀，接到空间变更事件时统一回读（目录仍由独立的树事件同步）。已打开 Thread 的 `/agent` 与空间共享列表共用 Agent 查询；
环境报告 READY 但租约已失效时显示“不可用”。
审批与问卷的写回仍使用原始 Thread 与 invocation 身份，来源导航不改变它。审批与 Builtin 问卷遇到 409 时与成功提交一样
先回读最新事实（失效交互列表并请求 Thread 快照刷新）：事项已不在待处理列表就按已由其他端处理移出列表，
仍在待处理就解除锁定、改用新的决定或提交身份，等用户重新确认，不重放被拒的旧决定。Local 问题以服务端 `answerStatus` 为准：`UNKNOWN` 不解锁为可答，`REJECTED` 只有在权威投影仍是同一活动题时才允许新 requestId；迟到的 HTTP 响应不能覆盖较新的 Snapshot。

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
默认收起配额集中在 `disclosure-policy.ts`：`shell` 最后 10 行，
其他内容 0 行（包括 read 图片与 ask_user 问答）。write/edit 审查预览使用全部显示配额，
结束后前 10 行。行数按换行符计算，收起窗口再限制 1500 个 Unicode code point；
展开与审查全文不受该字符上限影响，自动折行不计入逻辑行数。截断提示使用英文。
失败原因保留独立错误块，收起最多 3 行，并与普通 preview 共用字符预算；
`shell` 失败原文已在输出中时不重复。错误色调不随展开状态变化。
用户手动展开/收起优先，partial 到 durable 的投影更新不重置选择。

IDE 目录复制与子代理 ID 复制使用固定尺寸的原地反馈：成功图标短暂变为勾号，
失败变为红色提示图标；不插入横幅或新增布局行，读屏反馈不占空间。

根面板自动查询执行树，在 Widget 区以单行节点展示非 IDLE 后代及其必要祖先；
RUNNING、EXIT_PENDING 与 WAITING 都计入活跃数，停止控制独立展示；非 IDLE 节点不展示 COMPLETED outcome。
不重复根节点，不绘制无活跃后代的空壳。根本地空闲仍继续查询，整树 Stop 仍然可用。
树行、Task 卡和系统回执使用 `ThreadInspectionButton` 在当前窗格打开只读子 Thread。根层保持挂载但隐藏，
保留草稿、上传和阅读位置；返回时弹出当前查看层，不动浏览器历史。内部执行没有公开的页面地址；
公开 Thread 通过 `/spaces/:spaceId?thread=…` 深链打开；服务端验证成员资格，明确不可访问的深链不以其他空间代替。执行树刷新失败保留最后有效快照并显示错误。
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
Thread 的待处理卡片读取服务端交互事实：`WAITING_INPUT` 的 Builtin 问卷呈现冻结问卷卡片（单选/多选/自定义输入项，支持提交回答或明确拒答），`WAITING_APPROVAL` 呈现冻结调用的审批卡片（允许或拒绝）；审批和 Builtin 问卷回答均由用户显式提交。Local 原生问题是单独的 `LOCAL_QUESTION`，其提交状态来自投影的 `answerStatus`，不是工具 `submissionId/result`：未答可提交；投递中与结果未知均只读；确定拒绝且问题仍有效才恢复回答；接受后移出待办。Local POST 回执按请求携带类型化状态及受控结果码，前端不从 HTTP 成功、空响应或错误文案推断已接受。单选题使用圆形单选控件，方向键在组内移动，空格或回车选定；多选题使用独立复选控件，已回答时只读展示所选答案。问卷参数无法解析时以告警横幅说明无法显示该问题，原始参数默认收起，拒答仍是 Builtin 问卷的可用退出路径。

### 思考、系统通知与压缩卡片

模型请求失败卡展示本地化失败类别和请求序号；未知类别显示通用标题和可用的错误码。重试状态、已生成的正文与思考内容分别展示。公开历史不包含供应商原始错误响应。

思考框无 Header、标题或内部分隔线，展开/收起按钮位于第一行末尾：收起时合并为一行，按可用宽度保留最新尾部，左侧显示省略标记；展开时由 MarkdownRenderer 渲染；空思考不留空框。
工具静态正文从顶部阅读，只有仍在执行的 `shell` 流式输出默认跟随底部；用户上滚后暂停，回到底部恢复。工具、思考与压缩卡片通过冒泡的阅读意图通知外层暂停跟随；恢复必须来自外层真实滚动回到底部阈值内。外层只对新增记录与显式流式正文更新调度一次布局后贴底，手动展开、样式切换和图片加载不触发外层强制贴底。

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

从目录菜单打开 [`TreeCreationDialog`](../../frontend/src/features/chat-space/TreeCreationDialog.tsx)，确认名称后在当前空间的目标目录创建画布。创建成功后直接打开或显示窗格选择层；取消选择不会删除已创建的画布。打开已有画布不做写入。同一 Canvas 可在多个窗格打开，共用文档快照；各视图有自己的选区、视口、草稿和待确认命令。打开请求只指定画布；绑定新视图时分配该画布最小的空闲槽位（0–7），不改变其它已打开的视图。刷新恢复布局中已绑定的槽位；关闭后再次使用同一槽位会恢复该槽位保留的本地数据。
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

上传共用流式 Worker SHA-256 → reserve → PENDING PUT 或 READY 去重 → complete → 命令消费。
局域网 HTTP 不需要 `crypto.subtle` 即可计算上传散列；客户端 UUID 通过 `createUuid` 生成，缺少 `randomUUID` 时使用 `getRandomValues`。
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

Catalog 与 Environment 管理页只读取当前用户的资产。工作区草稿没有可用 Agent 时，提供个人 Agent 设置入口。Provider 卡片只展示凭据是否配置；编辑不回填密钥，可显式替换或清除。删除受引用的资源时，确认框显示服务端的冲突说明。
新建 Model 时可从已保存的 Provider 拉取上游模型 ID 作为 Model ID 候选，Name 默认跟随 Model ID，
上游失败时就地展示状态与原因。
Agent 表单根据 Driver 展开不同选项。Builtin 配置系统提示词、默认模型及变体、工具、技能名与自己的子 Agent；Local 配置宿主运行时及其支持的选项。Local 启动参数按行编辑为数组，不经过 shell；pi 不接受启动参数，只有 Claude 支持原生 Agent。Agent 卡片显示已共享的可见空间数。活动 Agent 只提供归档；归档后可恢复或确认删除。恢复后可重新编辑和选择，但不会还原原来的共享关系。硬删除只作用于已归档且无引用的 Agent。
Model 目录在同一列表中区分 `MODEL` 与 `GROUP`，名称在本人范围内唯一；Group 表单按顺序维护
Fill First 成员，并编辑 `fallbackStatusCodes`（HTTP 400–599，可为空）与 `cooldownSeconds`
（非负，0 表示仅本次降级）。每个成员单独选择变体；单模型表单可调整变体顺序，并编辑 `modelId`、limit、abilities 与结构化
pricing；金额输入按十进制字符串提交，不引入 currency 或独立 unpriced 开关，`pricing: null` 表示未定价。
模型和 Agent 编辑器在同一个滚动区域内纵向排列区块；保存按整张表单提交，校验失败时滚动到首个内联错误并聚焦。
Provider、模型、模型组和 Agent 的新建或编辑弹窗在关闭时会确认是否放弃未保存的修改。
选择继续编辑会保留草稿；草稿与打开时一致或保存成功时，无需确认即可关闭。
Builtin Agent 的工具和子代理在对应区块展开多选；搜索和「已选」只筛选，不改变已选集合。宿主技能名每行填写一个，重复名称在字段旁提示。对话和工作流的 Agent 单选可搜索，
选中后只更新表单，保存时才提交。会话内切换 Agent 先校验模型和预设，失败保留已编辑内容。
已配置价格以基础费率、固定三类互斥规则和 ISO 日期调价计划组成；同组规则互斥、组间倍率相乘。
价格编辑器一次编辑一套方案，默认显示当前生效方案。规则收起时显示条件和覆盖摘要；服务端按整份草稿试算费率，不保存草稿。
新建 Model 的 models.dev 候选目录按当前搜索词分页读取。只有管理员可刷新目录；刷新后重取筛选后的第一页，
不把不带 query 的刷新首页混入列表，翻页游标只与产生它的搜索词配对，迟到响应按请求代际丢弃。
Agent、模型与提供商共用 [CatalogPage](../../frontend/src/features/catalog/CatalogPage.tsx) 页壳，各自的卡片和编辑器由同一个页面控制器驱动。页面控制器负责搜索、过滤与查询聚合；
资源列表非空时，新建操作放在页头；列表为空时，空状态提供同一个入口。资源控制器持有编辑器草稿、打开计划、校验、保存与删除确认；查询和写入分别由数据 Hook 承担。
全局弹窗从当前页面的上下文读取控制器，没有 Catalog 页面时不渲染资源弹窗。主列表首次读取失败时显示错误和重试入口；已取得列表后，网络故障、超时、限流或服务端暂时失败会保留上次的列表（包括空列表）并显示错误。读取被拒绝或资源不存在会使该列表的缓存失效。后续即使遇到临时故障，也要等读取重新成功才显示数量、卡片和创建操作。
Environment 列表卡片摘要显示连接状态、当前或上次 Daemon 版本以及一条运行或待处理状态。从未连接的卡片标为“尚未连接”，可直接打开安装弹窗。
活动 Environment 卡片提供安装或覆盖、管理、编辑与归档；已归档 Environment 只提供确认删除，且不可恢复。“管理”直接展示宿主、能力、配置与最近事件，并提供更新和卸载。硬删除要求 Environment 已归档且无引用；冲突说明显示在确认框中。
能力键是完整标识符，按整键换行。事件级别、类型和说明按当前语言显示，原始协议码留在 `title` 提示。
事件区在读取中显示加载状态，失败时可就地重试，仅在读取成功且无记录时显示空态。列表首载失败在内容区重试，
后台列表刷新失败时保留卡片，在工具栏提示并重试；单卡运行快照读取失败不会把缓存中的配置或进度当成当前结果。
创建和编辑环境复用同一表单。全局规则路径默认填入 `~/.agents/AGENTS.md`，最多 16 项，支持绝对路径和主目录相对路径。Daemon 按顺序读取文件，跳过不存在的文件；清空列表后仍读取 `<cwd>/AGENTS.md`。「本地 Agent 并发上限」限制该环境同时运行的 Local Agent 任务数（含子委派），默认 4，范围 1–128。达到上限时拒绝新启动的任务，空闲会话不占用名额。

表单还可编辑备注、Bash、代理、LSP 和 MCP 服务器。每个 LSP server 可独立启用或停用，并配置命令、扩展名、项目根标记、首个匹配标记与环境变量；MCP server 可启停并填写描述、超时、工具 include/exclude 及 stdio 工作目录。Studio 连接 origin 在安装绑定时写入本地卡片，不属于 `daemonConfig`。普通配置提交为 `daemonConfig`；MCP 凭据只通过 `mcpSecretPatch` 设置或清除。设置面板显示各秘密键的已配置状态，不回显值，也不把状态写回配置。修改或移除已有 MCP 服务器、清除凭据均需确认。已安装的 Daemon 热应用已保存的配置，保存并不代表已连接。
安装弹窗选择目标 OS，随卡片实时显示「正在等待连接」或「已连接」；已连接时提示重装会中断在途工具调用。点击「复制安装命令」使用当前卡片版本签发一次性绑定码，生成命令并尝试写入剪贴板；只读命令框支持重复制同一条命令，无需再次签发。命令通过 `KK_STUDIO_BIND_CODE` 把绑定码传给安装器；卸载命令只定位卡片与目标 OS。HTTPS 或回环 HTTP 页面使用当前 origin；非回环 HTTP 页面生成 `http://localhost:<port>` 命令（默认端口省略），仅供在 Studio 主机上运行。连接其他主机应通过 HTTPS 打开 Studio 后复制命令。

Environment 归档会关闭连接并作废旧注册凭据；归档后删除遇到引用冲突时，确认框显示服务端说明。
配置状态由服务端卡片版本与当前 owner 运行快照派生，展示“已应用 / 待应用 / 待连接 / 应用失败 / 未知”，
应用失败时附稳定的 `error.code` 与可空 `field`；配置状态与连接 READY 无关，READY 不代表最新配置已应用。
管理面按 Environment 读取当前运行快照 `{daemonVersion, update, configuration}`：没有本代 owner 快照时服务端返回
`unavailable` / `ENVIRONMENT_UNAVAILABLE`，前端展示“运行状态不可用”，不伪造空快照，也不据此判定已更新或未更新；
更新进度只在快照里出现，按已下载字节与可选总量展示，总量未知时只显示字节数。没有进度时，卡片可显示与当前
运行修订和 Daemon 版本对应的命令回执：“Daemon 版本已与 Studio 一致”或“更新请求已发送，待确认”。目标版本取自当前运行的 Studio。已发送不代表
Daemon 已接受或更新已开始，后续进度与版本仍以运行快照为准。

### IDE 工作区

侧栏「环境」与 IDE 工作区共用 `GET /api/chat-spaces/{spaceId}/environments`：显示本人的环境与共享到本空间的环境，均可在就绪时打开 VS Code。`status`、`ready`、`statusExpiresAt` 与个人环境摘要由同一服务端逻辑计算；工作区根据最早状态截止点安排一次回读，不用客户端时钟推算就绪状态。
侧栏打开与原生 New Window 共用同一窗格打开流程：每次新建放置始终分配独立 `viewId`（不复用既有视图或继承其目录），当前窗格为干净「新会话」时直接打开，否则通过窗格选择器选择目标窗格（不自动拆分，也不移动既有窗格）。
窗格未放置时不创建服务端视图。iframe 在收到来自当前窗口、精确匹配 IDE origin、view 与 epoch 的工作台就绪消息前保持隐藏；iframe `load` 只用于计时和会话探测，不撤掉遮罩。拆分、交换、关闭兄弟窗格、全屏与窄屏切换仅改变布局和可见性，不重载 iframe。
标签页隐藏、工作区成员资格复核或 IDE 绑定对账期间，遮住已有工作台并移出 iframe 的焦点，保留原 iframe 和文档。确认工作区失权，或 IDE 返回 `VIEW_GONE` / `VIEW_OWNED_BY_OTHER_SESSION` 时卸载 iframe。没有明确 IDE 原因的 404 按结果未知对账，不卸载 iframe；服务端确认新绑定并返回新入口时才切换文档。
关闭或替换工作台前使用原生保存 / 不保存 / 取消流程；仅在关闭结果未知或控制通道不可用时提示用户确认强制关闭。

`sessionStorage` 按账号保存当前标签页的 `browserSessionId` 及各视图的恢复记录，其中包括冻结的 `chatSpaceId`。切换空间不覆盖其他空间的记录；不保存入口 URL、引导票据或 cookie。共享窗格布局只引用视图，没有本标签页的恢复记录时不自动创建视图。

BroadcastChannel 只在新文档启动时提示复制标签页，不参与互斥；没有提示也能打开、恢复和关闭 IDE。非安全上下文不阻止前端发起绑定；窗格提示 Webview 功能需要安全上下文，工作台加载仍须通过 [独立 IDE 源网关](ide.md)校验。环境 READY、连接身份变化与 BFCache 返回都进入同一对账入口。收到明确的 RESUME 409 `VIEW_IN_USE` 时显示等待，按有上限的退避登记新意图并重试；用户也可在同一环境、目录和空间新开独立视图，不关闭旧窗口。结果未知仍走只读对账。连接内只允许一个在途绑定操作；旧响应必须核对 claim、连接、实例与 epoch。
视图绑定跟随事件通道的连接身份。前端通过 `ide-use` 登记操作，等待 ACK 并持久化对应 `intentRevision` 后，
用 `connected` 帧给出的连接身份发起一次 PUT。结果未知时沿用原操作对账；连接换代则用 `recover` 核对原 claim，
取得已确认绑定后才可 `resume`，不把缺失快照当成未创建的证据。详见 [IDE 开窗与使用证明](ide.md#开窗与使用证明)。
环境的窗口清单只读，按需刷新并区分本标签页与其他标签页的窗口，不接管其他标签页的绑定。本标签页的窗口按所在位置提供操作：已在当前窗格显示时不提供打开；在本页其他窗格时「定位到窗格」直接聚焦该窗格；本页没有对应窗格时「恢复」用原 `viewId` 接回，不新建视图。任何入口打开已在本页显示的 IDE 视图都只聚焦已有窗格。

入口必须是与 Studio 协议相同但不同源的绝对 URL：`{ideOrigin}/ide/{environmentId}/{viewId}/__ide/bootstrap?token=...`。前端校验视图路径和唯一 token 参数后嵌入 iframe，并在该 IDE origin 上携带凭据探测和续期会话。页面与资源走受管 HTTP；工作台通过 `MessagePort` 请求父页在浏览器与 Daemon 的端到端 Mux 连接上建立 `ide-data` 流。连接可以走 P2P 或中继，具体边界见 [IDE](ide.md)。

测试入口：[`frontend/src/features/environment/ide`](../../frontend/src/features/environment/ide) 的状态机、存储与
对账单测，[`ide-pane.pw.ts`](../../frontend/browser-tests/ide-pane.pw.ts) 的标签页可见性与绑定对账回归，[`frontend/src/features/thread/chat-space`](../../frontend/src/features/thread/chat-space) 的工作区接入与 [`frontend/src/features/chat-space`](../../frontend/src/features/chat-space) 的单测及 [`chat-space-panes.pw.ts`](../../frontend/browser-tests/chat-space-panes.pw.ts)、[`chat-space-collaboration.pw.ts`](../../frontend/browser-tests/chat-space-collaboration.pw.ts) 浏览器契约测试。真实浏览器 reload、旧 WS 重叠、复制 tab 与 BFCache 从
[开发与测试](../operations/development-and-testing.md#真实-ide-与-daemon-验收) 的真实 IDE 入口执行；只记录实际
运行结果，不预设固定用例数。

每个 VS Code 视图嵌入在对应工作区窗格（[`VsCodePaneRenderer`](../../frontend/src/features/environment/ide/VsCodePaneRenderer.tsx)），由窗格标题 `PaneHeader` 呈现 `VS Code · <环境名>`（目录存在时附加目录末段名称，截断并保留 `title` 全文）与关闭操作；文件和目录由 VS Code 原生界面打开。托管工作台的 Open Folder、New Window 和关闭此工作区分别对应视图目录切换、分配独立 `viewId` 并经统一窗格选择器打开、以及该窗格的正常关闭。应用只接受来自当前 iframe 窗口、精确匹配该绑定的 IDE origin、view 与 epoch 的固定动作。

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

[`SettingsRoute`](../../frontend/src/app/SettingsRoute.tsx) 为所有用户提供偏好与个人资源分类：Agent、模型、提供商、环境、插件。偏好页列出快捷键；还没有 Agent 时，引导用户配置提供商、模型和 Builtin Agent，或直接创建 Local Agent。管理员另有账号与系统设置分类；显示哪些分类不改变服务端授权规则。确认分类不可用时，设置页返回 `/settings/preferences`。
系统配置沿用 settings schema。在“网络穿透”中清空 STUN 地址列表并保存表示不使用公网 STUN；“后端网络”中用逗号分隔允许的精确内网主机名或 CIDR 网段，留空表示不额外放行内网目的地。
未编辑或改回编辑基线时，表单跟随最近读取的服务端设置。编辑后，完整聚合与首次编辑时所见版本一起提交（`expectedVersion`）。保存期间锁定字段和草稿；保存失败保留输入，字段错误显示在对应控件下方。后台回读不覆盖草稿，也不推进它的提交版本；重置丢弃草稿并显示最近读取的值。权限与 apply timing 按封闭类型渲染。

### 配置同步

普通用户和管理员都可以从个人设置的“同步”（`/settings/sync`）导入和导出本人资产。该页面不导入管理员系统设置。
导出支持按项选择并展示服务端自动包含的依赖；请求提交用户直接选择的引用，依赖闭包由服务端补齐。
YAML 使用 `kk-studio-user-config-v1` 标记，只允许 `providers`、`models`、`agents`、`environments`、`plugins`。
文件不含 Provider 凭据、Environment UUID/注册令牌摘要、MCP `env`/`headers`、插件秘密或受保护身份；需要凭据的目标会在导入预览中提示另行配置。
Agent 使用扁平 `driver` 条目：Builtin 的模型选择字段为 `defaultModelName` 与可选 `variant`，local Agent 使用 `runtime`、`model`、`effort`、`nativeAgent`、`launchArgs`；Environment 包含普通 `daemonConfig`，不迁移身份。

导入读取 YAML 后先检查，分开展示将新增、同名冲突、将跳过的配置及所需凭据；硬错误拒绝整份文件。
同名冲突不会覆盖。用户勾选保留现有配置后，提交时对检查列出的全部冲突引用作精确确认；有跳过项时还须明确选择“仅导入可用配置”，没有可用项则不提供执行按钮。
实际结果展示已导入项、跳过原因及待配置凭据，不渲染文件内容。成功后刷新个人资产目录，不重新加载管理员系统设置。
管理员系统设置使用独立的 system-settings YAML/API，不属于个人同步页。
完整范围与恢复操作见[配置导入与导出](../operations/development-and-testing.md#配置导入与导出)。

### Plugin 设置

`/settings/plugins` 挂载
[`PluginsTab`](../../frontend/src/features/extensions/PluginsTab.tsx)，调用唯一管理路由 `/api/me/plugins`。GET 与配置/认证响应禁止缓存；接口按当前登录用户隔离，ADMIN 与 USER 都只管理自己的配置。
卡片展示已安装 Plugin 的身份与版本、配置应用状态、能力、region、认证状态和刷新摘要；缺少配置行时读取 Schema 默认值，不因此创建持久配置。
配置弹窗按 Schema 生成表单，布尔字段使用开关，有默认值的字段显示生效值。遇到不支持的 Schema 或无法解析的配置时，弹窗提示错误并阻止保存。
静态凭据在配置弹窗中只写；Deep Link 认证选择区域、打开官方链接并粘贴回调地址，提交后清空输入并重新读取状态。回调地址不写浏览器存储。是否提供配置项或认证动作由相应插件的 Schema 和认证类型决定。
弹窗随 Plugin 身份重新挂载，关闭或换插件后迟到的认证与保存结果不写回新实例。
REFRESH_UNCERTAIN/REAUTH_REQUIRED 要求重新连接，Disconnect 二次确认。
保存时根据插件提供的认证目标字段与已配置凭据判断影响。更改目标会清除旧凭据，
弹窗列出未重新录入的凭据字段，不展示旧值或新值；用户必须勾选确认，切换目标后须重新确认。
没有认证方式的插件不显示认证动作。

## 视觉与交互语言

前端是日常工作的工作台。设计首先让当前任务、真实状态和下一步操作容易找到，再以紧凑、克制的布局承载信息。资源列表以智能 AI 卡片为共同基准；业务不同，不应产生另一套按钮、表单、颜色和弹层。

### 从任务选择页面结构

资源目录在页头放置标题、搜索和新建操作；Agent、模型和提供商列表为空时，由空状态提供新建入口。搜索框由共享 `SearchField` 负责样式，页头负责排列操作。环境搜索按名称或 ID 筛选卡片，不影响运行状态刷新或已打开的管理弹窗。环境卡片用本地化文字展示连接状态。工作区待处理交互保留独立侧栏入口与计数角标。列表不添加营销副标题或没有数据来源的预览图。卡片只呈现识别资源和作出下一步决定所需的信息，标识符与版本保留在诊断和并发协议，不占主视觉。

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
功能布局样式跟随各自 feature（如 `features/chat-space` 的侧栏与窗格、`features/thread` 的对话/调试、`features/settings`、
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
| 键盘焦点 | `--focus`（全局 1px 轮廓，使用 `--palette-moss-300`，强制颜色模式使用 `Highlight`）/ `--focus-offset`（默认 1px） |
| 成功/等待/危险/信息 | `--success` / `--warning` / `--danger` / `--info` 及 soft、border |

没有同义别名，也没有 `var(--x, fallback)`：缺失的 token 应补进 `:root`，而不是在使用处兜底。
`npm run lint:css`（[`check-css.mjs`](../../frontend/scripts/check-css.mjs)，由 `styles.tokens.test.ts` 随 vitest 执行）扫描 `src` 下的样式与非测试 TS/TSX，拒绝：未声明的自定义属性、fallback、组件中直接使用 `--palette-*`、palette 之外的 CSS 和 TypeScript 色值、CSS 命名色、偏离字号标尺的 `font-size` 与 `font` 简写，以及大于 10 且不是 `--z-*` 的 `z-index`。

### 颜色与卡片

资源卡共享 AI 区域的低对比表面、细边框、统一圆角、标题图标、元信息与底部动作；没有图像预览事实时显示类型图标和真实元信息，不展示伪缩略图。
同一卡片的元信息共用标签列，标签不拆词，值可截断或换行。提供商卡片的“基础 URL”与编辑表单同名。内容卡、设置、审批与回执共享表面和控件规范，但保留必要密度与状态。subagent 回执用轻量信息染色，不沿用黑底思考块。Canvas 节点和播放器保留图形、连接、媒体职责，不强套资源卡的底部动作结构。
绿色用于主动作、选中和真实成功，蓝色用于信息，橙色用于等待/提醒，红色用于危险/失败。状态同时使用文字或图标，不能只靠颜色。`READY`、完成和成功只能来自权威事实；已受理、等待与阶段报告不能伪装成目标验收。

### 控件、动作与反馈

普通页面复用 [`shared/ui`](../../frontend/src/shared/ui) 的 Button/IconButton、输入、Select、Switch、Checkbox、NumberInput、Tabs、Dialog、StateBlock、Toast 和复制控件；数据展示复用 Badge（状态语义）、Mono/Code（标识符与数据值）、KeyValue，区块容器复用 Panel 与 Toolbar。普通按钮不写原生 `<button>`；只有菜单项、选项、tab、下拉触发器和画布停靠按钮这类带专有交互的控件保留专门实现。共享组件负责外观与可访问性，feature 负责请求、业务校验、权限和文案。

Runtime 查看层、执行选择面板、命名与问卷的普通操作复用 Button，文本字段复用 TextInput/TextArea，纯图标动作复用 IconButton；局部样式只保留领域布局与必要密度。窗格标题呈现绑定的资源；Thread 内容区提供当前查看层的身份与返回动作。根 Thread 的 Debug 由 Composer 命令进入，子执行从执行树、回执或压缩卡打开。

一个操作区只有一个突出的主动作。编辑、查看和取消采用次级或无框动作；删除、拒绝等明确使用 danger 语义，不能因外观统一而取消确认、在途禁用或并发围栏。多动作卡使用非交互外壳和独立操作，不嵌套按钮，不让编辑/删除触发进入或新建。
加载、空态和错误分别说明真实情况。加载按范围选用同一套样式：占满视口的应用启动、进入空间、打开设置和等待重连使用 `PageLoading`，品牌标识外圈转动，并延迟淡入以免快速加载时闪烁；页面正文、侧栏面板、弹窗和会话记录使用 `LoadingIndicator`；行内加载使用 `LoadingSpinner`；按钮使用 `loading`；没有缓存的卡片列表使用骨架。懒加载弹窗在模块加载期间用 `DialogLoading` 在弹窗位置显示加载卡片，不移动焦点。`StateBlock` 只表示空态和错误。失败保留输入和明确重试；空态给出下一步，不把失败当空数据。成功提示短暂且不重复；需要决定或恢复的错误留在相关操作处。正常数据由单连接推送失效与权威回读更新，不要求用户手动刷新。
必填字段用 `FieldLabel required` 显示红色星号，控件本身保留必填语义。字段错误放在标签之外；有错误时控件用 `aria-invalid` 标记，并通过 `aria-describedby` 引用错误文案的 ID。失败状态块自己提供 `role="alert"`，调用方不重复声明。
Tabs 统一处理图标与文字间距；页签栏放不下时横向滚动，切换后把选中页签完整滚入视野。弹窗底栏统一处理动作间距。Markdown 行内代码与代码块使用带细边框的独立表面，长代码行在块内横向滚动。
菜单、弹窗的进入、折叠箭头的转动和加载动画只在未要求减少动态效果时播放。布局和焦点不等待动画结束。弹层沿用同一 portal、焦点陷阱与焦点归还路径。Escape 自内向外只关闭顶层可关闭界面，尊重输入法和在途门禁；关闭不是停止、提交或清除草稿。隐藏 pane 和调试背后的输入不能接收焦点或快捷键。

### 文案与维护

用户操作围绕对话、Thread、会话、画布、Agent 和环境，不暴露独立 branch 实体或内部绑定路径。主导航在桌面和移动端都只显示当前语言的标签。名称、配置标识和用户正文原样保留；系统文案和数量通过 i18n 生成，中英文的语义、单位和占位符一致，英文按需要区分单复数。不以裸 UUID 代替可读名称。大写小标题样式（`text-transform: uppercase`）只作用于拉丁语文案，中文下按 `:lang(zh)` 保留原拼写，大小写敏感的产品术语（如 Thread）不随语言变换。
按钮、标题和菜单只描述操作，不用括号重复英文名称或补充解释；会影响判断的说明使用统一的 `?` 帮助提示（键盘可展开、读屏可获取），链接标签与 aria 名称同样不写括号旁白。单位、范围、计数、快捷键和真实数据对（如 `名称 (状态)`、模型与变体）保留括号，其余解释性括号改为自然语句或帮助提示。
新建入口使用“新建对象 / New Object”，提交使用“创建 / Create”或“创建并进入 / Create and open”。其他按钮也描述操作结果，例如“保存工作流”“返回工作区”；错误说明当前阻塞与可采取的动作。诊断严格区分冻结调用输入与历史重建，不把重建内容称为实际 HTTP 原文。

## 共享 UI 与测试

三层 token（palette、语义、组件）在 [`styles.css`](../../frontend/src/styles.css) 的 `:root`，由 `npm run lint:css` 门禁（见上文[Token 分层与门禁](#token-分层与门禁)）；Canvas 样式由 feature 拥有。
[`shared/ui`](../../frontend/src/shared/ui) 只提供中性组件：controls（Button、IconButton、Checkbox、
Select、Switch、NumberInput、SearchField、TextInput、TextArea、TagInput、FieldLabel、Tabs）、cards（ResourceCard、
ResourceGrid、ResourceCardSkeleton）、overlays（Dialog、DialogLoading、ConfirmActionModal）、feedback（Toast、StateBlock、CreateCard、LoadingSpinner／LoadingIndicator、PageLoading）、
data（Badge、Mono/Code、KeyValue）、layout（PageHeading、Panel、Toolbar），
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
