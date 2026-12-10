# Web 模块

[`WebApplication`](../../web/src/main/java/fun/fengwk/kkstudio/web/WebApplication.java)
是生产 Spring Boot 组合根：装配 Platform、Canvas/Harness runtime、
Contributor 和构建期 Plugin，提供 REST、静态 SPA、浏览器事件与 Daemon WebSocket。
Platform 与 Harness 的 Controller、DTO 和编排位于 `platform/runtime`，ChatSpace、Canvas 与 IDE 的
Controller 和 DTO 位于各自产品模块。Web 装配这些接口以及组合根自身的传输入口；领域规则、映射和事务由所属模块持有。
HTTP 边界统一配置 JSON、参数绑定与错误映射，Web 不直连业务表或业务 repository。

## 组合与生命周期

[`web/pom.xml`](../../web/pom.xml) 声明应用模块、Web transport、Flyway 和 runtime Plugin。
产品、Canvas、Harness 与 Builtin 模块由 web 直接声明；Common 经 Platform compile 依赖传递进入发行物。
Plugin JAR 通过自己的 AutoConfiguration.imports 创建 bean，
[`PluginCatalogConfiguration`](../../web/src/main/java/fun/fengwk/kkstudio/web/runtime/PluginCatalogConfiguration.java)
装配唯一的 `PluginCatalogRuntime`：它收集真正内置的 Contributor / Adapter，并按所有者与插件分别创建有界运行实例；配置缺省值来自插件 schema，不会创建全局用户配置。
HarnessCatalog 由平台聚合，Canvas 目录作为产品目录投影在同一次构建里冻结（[`PluginCanvasFunctionCatalog`](../../apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/infra/platform/PluginCanvasFunctionCatalog.java)）。
每个实例上下文只获得该用户、该插件的 scoped 依赖；目录构建失败会释放未发布的实例，已租用的旧实例则在最后一个租用结束后关闭。容器不暴露静态快照或目录 bean。
同一个冻结视图还注册为平台的 `PluginFunctionNamesProjection`，插件详情的 `canvasFunctionNames`
因此与执行使用同一份目录，平台不需要 import Canvas 类型。
实例缓存按 `(ownerUserId, pluginId)` 区分；默认最多 128 个存活实例，计数包含租用中的退役实例。空闲条目按 LRU 驱逐，超过默认 `PT5M` 空闲时限由 `PluginCatalogIdleReaper` 回收；两个值分别可由 `kk-studio.plugins.cache.max-entries` 与 `kk-studio.plugins.cache.idle-timeout` 调整。若缓存达到上限且没有空闲实例可驱逐，新租用返回 `PLUGIN_CACHE_BUSY`，不关闭在途实例。当前 reaper 周期为 1 分钟，只调用 `runtime.reapIdle()` 回收内存，不查询数据库；停止调度不会清空缓存。Schema 重置测试会显式清理运行时缓存。
`PluginConfigurationService` 通过共享 `NotificationBus` 发布 `plugin_changed`，payload 是 owner UUID；通知与重连只唤醒 `PluginCredentialRefreshDispatcher`，不刷新或回读插件目录。配置版本在每次新 acquire 时从持久配置读取。
存取见 [Plugin 配置存储](platform.md#plugin-配置存储)。
Canvas HTTP 目录查询在一次 `PluginCanvasFunctionCatalogSource` 租用内完成，输出定义与可用性来自同一快照；
Run 的完整定义只保存在执行状态中，普通 Run DTO 不回显它。
目录每项都携带 `version`（`definitionFingerprint` 字符串）；
`POST /api/canvas/canvases/{canvasId}/nodes/{nodeId}/function-run` 必带同形状 `expectedVersion`，
缺失或非法 fingerprint 一律 400，
该函数已移除或定义已变化一律 409，且不产生 Run、pin 或外部调用；cancel 只带 `requestId`。

[`HarnessRuntimeConfiguration`](../../web/src/main/java/fun/fengwk/kkstudio/web/runtime/HarnessRuntimeConfiguration.java)
是 Harness 组合根：把 datasource/transaction manager 接入 PostgresqlBuiltinHarnessStore，
装配唯一的 Builtin Driver、资源工具目录、PluginResourceGateway、HarnessRuntime、
Harness 变更订阅源（`HarnessChangeNotifications` 同时充当内部观察者的纯 wake 源）、请求诊断/预览，以及 Work dispatcher 和它的 drain/worker/poll 执行器与生命周期。
Processor、realtime 与 Environment 会话由它显式导入，不在核心类里再声明一遍。

[`HarnessProcessorConfiguration`](../../web/src/main/java/fun/fengwk/kkstudio/web/runtime/HarnessProcessorConfiguration.java)
装配重试与模型 HTTP 策略、lease/processor 配置、三个 Processor、
processor scheduler、heartbeat worker、model executor，以及退出确认 journal、confirmer 与 retry。
timer 只唤醒和分派，heartbeat worker 执行续租事务，model executor 执行 checkpoint 提交。

[`HarnessRealtimeConfiguration`](../../web/src/main/java/fun/fengwk/kkstudio/web/runtime/HarnessRealtimeConfiguration.java)
装配通知 codec、超限 payload 缓冲、本地优先 realtime 总线，以及流式追帧 codec 与应用服务。

[`HarnessEnvironmentConfiguration`](../../web/src/main/java/fun/fengwk/kkstudio/web/runtime/HarnessEnvironmentConfiguration.java)
装配远端退出对账专用虚拟线程 Executor 与 RemoteExitReconciler，并把 dispatcher 唤醒、远端退出事实对账与 IDE 租约心跳收进同一个会话监听器。
另一个 Daemon 实例接管时，连接服务关闭前一代会话，其隧道子流随之失败；旧代际 IDE 票据与 cookie 在下次使用时按 [`IdeGenerationState`](../../apps/ide/src/main/java/fun/fengwk/kkstudio/ide/view/IdeGenerationState.java) 的 `REPLACED` 拒绝，会话探测返回 409。
PluginResourceGateway 留在 Harness 组合内，因为它需要 Harness 会话或 store。各动作在监听器内通过 ObjectProvider 延迟解析并各自隔离运行时异常。

| 生命周期 owner | 启停职责 |
| --- | --- |
| `HarnessRuntimeLifecycle` | 节点优雅退出排空编排（Phase `Integer.MAX_VALUE`，早于 `ClusterNodeLifecycle`）：1) 停止 claim 与本地执行准入并标记排空；2) 按 `LocalExecutionLifecycle` 的物理句柄在 `drainTimeout` 内等待 body 与资源自然结束，不中断仍在运行的执行；3) 使用同一总 deadline 的剩余预算，先由 `EnvironmentDaemonServer.drain()` 停发 CANCEL、发送 GOAWAY 并释放环境租约，再由 `ToolProcessor.drain()` 移交可重挂的远端工具并释放 TOOL Work，不终止宿主执行；4) 收尾剩余本地 body，持久化已产生的退出证据，无法证明退出时保留日志目录锁到 JVM 退出。默认 `60s + 30s = 90s`，下层不得各自重开预算；线程池由同一 deadline 的 shutdown/await 收尾，不另做无界 close 等待；`workersEnabled=false` 时不启动 dispatcher |
| `canvasFunctionDispatcherLifecycle` | 启动 wake，周期 poll，stop 关闭 drain；独立于 Harness worker 开关 |
| `PostgresNotificationBus` | 控制类通知与 Harness realtime 各使用一条 LISTEN 连接；重连后对应订阅对账，关闭时中止连接并有界等待线程退出 |
| ApplicationEventHub、sender 与 heartbeat scheduler | 关闭订阅与发送围栏，释放连接和 timer |
| StorageMaintenance、PluginCredentialRefreshDispatcher | 各自持有调度器与在途任务的收尾责任 |
| `PluginCatalogRuntime` | 拥有宿主目录快照与有界用户插件实例缓存；关闭后禁止新租用，已租用实例在最后一次释放后回收 |
| `PluginCatalogIdleReaper` | 周期回收空闲的内存插件实例；停止只收敛调度器，不清空运行时缓存 |

Web 通过 `NotificationBus` 订阅 [`system_settings_changed`](platform.md#notificationbus)。收到提示或总线重连时，先回读系统设置快照，再同步本节点已启用的 Daemon Server；版本 payload 不作为配置事实。

## HTTP 入口

JSON Controller 的成功响应直接返回资源，status 与业务结果对齐；
health、资源下载和 WebSocket 使用各自传输形式。业务路由按所属命名空间组织，完整方法、参数与响应以
生成的 [`ApiRoutes`](../../frontend/src/shared/api/generated/contracts.ts) 为准；空间、成员与目录接口见 [ChatSpace 模块](chat-space.md)。

| family | 路径 | 用途 |
| --- | --- | --- |
| Health | `/actuator/health` | 健康探针 |
| Catalog | `/api/platform/{providers,models,model-catalog,tools,agents}` | Provider/MODEL/GROUP/Agent CRUD、工具候选、Provider 远端模型 ID（`providers/{name}/remote-models`）、新建模型的目录候选与手动刷新（`model-catalog`、`model-catalog/refresh`）；Provider credential 用 SecretUpdate 且只回 `configured`；Provider/Model/Agent 列表直接返回数组，Model 的 PUT/DELETE 为 `/models/{*name}`，名称可含斜杠；变更使用 expectedVersion |
| Plugin | `/api/me/plugins` | 登录用户本人范围内的安全投影、普通配置 PUT、auth/prepare、auth/complete、删除 auth；ADMIN 与 USER 使用相同 user scope；`{pluginId}/check-connection` 按 expected 版本执行一次显式只读连接检查 |
| ChatSpace | `/api/chat-spaces`、`/api/chat-spaces/{spaceId}/…` | 当前账号的空间列表与创建、成员、共享资产和目录操作；成员和目录行为见 [ChatSpace 模块](chat-space.md) |
| Harness turn | `POST /api/harness/threads/{threadId}/turns` | 既有 Thread 的 Start/Append 回合输入；必带 `Idempotency-Key`，返回 200 接受回执。Session 创建归属 ChatSpace 产品流程 |
| Thread | `/api/harness/threads/{threadId}` | Snapshot、执行树、compact、yolo、stop、tool approval；YOLO、Stop、approval 与 input 控制均携带目标 `turnId`；不提供 Session CRUD 或 Thread 改名 |
| Session resource | `/api/harness/sessions/{sessionId}/blobs/{blobId}/{download-url,preview-url}`、`/api/harness/sessions/{sessionId}/resources/{resourceId}` | 按 Session 归属和持有边提供预签名取址，以及 Markdown 资源链接的同源流式预览／下载 |
| Builtin | `/api/harness/builtin/...` | Model Request Debug、历史 Provider 请求重建与活动模型请求追帧 |
| Interaction | `/api/harness/interactions`、`/api/harness/threads/{threadId}/tool-invocations/{toolInvocationId}/input` | 等待分页（条目是 `INPUT`/`APPROVAL`/`ENVIRONMENT_WAIT` 判别联合，`total` 是同一过滤条件下真实可见的待处理计数）；来源 `source.kind` 为 `CHAT_SPACE`，链接指向 `/spaces/{spaceId}`；问卷回答/拒答提交 |

| Canvas | `/api/canvas/canvases/{canvasId}`、`/api/canvas/canvases/{canvasId}/blobs/{blobId}/{download-url,preview-url}` | 按已归属 ID 读取 Snapshot、commands、节点 Function Run；Canvas Blob 取址按归属与持有边授权；Canvas 创建和删除由 ChatSpace 空间入口控制 |
| Function catalog | `/api/canvas/functions` | 函数 schema、输出计划、可用性 |
| Storage | `/api/platform/storage/uploads` | 登录用户 reserve/complete/delete 自己的上传；不提供通用 Blob ID 下载或预览 URL |
| Settings | `/api/platform/settings` | 聚合 GET/CAS PUT、编辑 schema |
| User Config Sync | `GET /api/me/config-sync`、`POST /api/me/config-sync/{export,check-import,import}` | 当前登录用户自己的配置 inventory、选择导出、导入检查与确认导入；响应禁止缓存 |
| Admin system-settings sync | `POST /api/platform/config-sync/system-settings/{export,import}` | 管理员单独导出或导入系统设置；响应禁止缓存 |
| Environment | `/api/platform/environments`、`/{id}/runtime`、`/{id}/bind-codes`、`/{id}/install-script`、`/{id}/uninstall-script`、`/{id}/archive`、`/{id}/update-daemon`、`/{id}/events` | User 所有的环境卡片、整体替换（`note` + `daemonConfig`）、按 owner 授权的运行快照、安装命令使用 owner 签发的 30 分钟一次性绑定码；按卡片 UUID 和 OS 返回无需 Cookie 的安装/卸载包装脚本，响应不含凭据；归档由 owner 发起，绑定兑换由 `POST /api/daemon/bind` 处理 |
| Environment IDE | `GET /api/ide/environments/{id}/views`、`PUT /api/ide/environments/{id}/views/{viewId}`、`/ide/{environmentId}/{viewId}/` | 窗口清单、开窗与绑定；同源 bootstrap 和 HTTP/WebSocket 数据面；关闭、目录等动作见 [IDE 管理 API](ide.md#管理-api) |
| Environment Daemon | `/ws/daemon` | Daemon 准入裁决与 WebSocket 升级端点，承载控制与数据传输 |

Agent 的创建、完整 PUT 和读取使用 `execution: {driver, settings}`，且必须配置；
当前 `builtin` 的 settings 为 `{modelName, variant}`。
Driver、模型与 Variant 的校验和引用事务见 [Platform Catalog](platform.md#catalog)。



`POST /api/harness/sessions/{sessionId}/blobs/{blobId}/download-url` 与 `preview-url` 分别签发短期预签名 GET URL，空间内的附件要求当前成员资格、`session_blob_ref` 持有关系和 Blob 引用数为正；任一不满足返回 404。`GET /api/harness/sessions/{sessionId}/resources/{resourceId}?download=false` 为 Markdown 资源链接提供同源预览与下载流（`download=true` 强制作为附件下载）；它同样检查 Session 授权、持有边与 Blob 正引用，其他情况返回 404，响应使用 Blob 的媒体类型，不返回对象存储地址，并设置禁止缓存与内容嗅探的安全头。Canvas 的 POST 取址在 `/api/canvas/canvases/{canvasId}/blobs/{blobId}/download-url|preview-url`，按同样的成员、持有边和 Blob 可用性规则授权。已签发的 URL 不因成员撤销而提前失效。

Session 的 `GET /api/harness/sessions/{sessionId}/threads` 返回全部 Thread 摘要，包含执行根和子 Thread，不按名称去重。每项 `parentThreadId` 必须存在：根为 null，子为执行父 Thread 的 canonical UUID string；根与子同名时仍是独立摘要。

Session 的 `GET /api/harness/sessions/{sessionId}/entries?cursor&limit` 按存储追加顺序（创建顺序）返回一页 Entry，
同一 Session 内父节点必先于子节点出现；`cursor` 是上一页最后一条 Entry 的 canonical UUID，
`limit` 默认 100、最大 200，响应为 `{items, nextCursor}`，`nextCursor` 为 null 表示末页。导出可沿游标读取同一可见历史。Thread HTTP 和 WS 与此入口共用条目投影：私有 SYSTEM 或原生压缩审计只保留游标坐标，正文不返回；Local 消息的 `localHistory` 只呈现共享 Chat Space 上下文是否注入，以及原生工具的识别名称、输入和输出的记录状态、执行状态、退出码、文件变更计数。最多列出前 16 次操作，另保留总数；原始输入、输出、文件路径和调用 ID 不返回。CLI 历史读取相同的条目视图；Markdown 导出和 Fork 保留同一摘要。

Thread 的公开输入入口为 `POST /api/harness/threads/{threadId}/turns`，必带 `Idempotency-Key`，返回 200 和 `{sessionId, threadId, commandSequence, turnId}` 接受回执；重放返回同一接受事实，执行由 dispatcher 异步推进。Start 请求以 `expectedHeadEntryId`、`agentId` 和可选 `modelOverride` 为目标，Append 请求以活动 `turnId` 为目标；两种请求互斥，均携带有序 `contents`。仅 Agent 所有者可为 Start 提交覆盖：Builtin 使用 `{type: "BUILTIN", modelName, variant?}` 选择本人 Model/ModelGroup；Local 使用 `{type: "LOCAL", model?, effort?}`，至少提供一个非空字段，省略项沿用 Agent 默认。覆盖只影响当次回合；严格 HTTP mapper 拒绝未知类型和字段。绑定 Environment 的 Composer 发送 `{"type":"TEMP_ATTACHMENT","receiptId":"<UUID>"}`；接受事务复核已锁定的发送放置并一次性消费回执，保存 `temp_file`（回执 ID、文件名、宿主管理的相对路径）。精确重放不再次消费；模型默认只收到附件路径，不收到原字节。直接上传到 Storage 的 `ATTACHMENT` 则仍在接受事务内物化为 Session Resource。

历史 Temp 附件默认按回执读取。用户显式保存到会话时，`POST /api/chat-spaces/{spaceId}/sessions/{sessionId}/temp-attachments/{receiptId}/archive` 委托 [Platform 归档服务](platform.md#会话附件归档) 校验授权并提交归档；Web 的 `TempArchiveTransfer` 只实现 Daemon relay 读取和暂存端口。重复保存返回同一 `{blobId}`，不延长宿主 Temp 的寿命。相同路径的 `GET` 在已保存时返回 `{blobId}`，未保存时不提供 `blobId`。`GET /api/chat-spaces/{spaceId}/sessions/{sessionId}/blobs/{blobId}/download` 在 Platform 校验空间和会话持有后流式返回已归档文件，不依赖回执或 Daemon 在线。

新 Session 由 ChatSpace 产品流程调用 Runtime `createSession` 创建；首轮输入通过可选 `OpeningTurn` 与 Session、ROOT、Thread 及资源放置在同一事务内接受。空 Session 不生成首条命令。Runtime `acceptCommands` 仅用于内部既有 Thread 命令批次，受信系统任务通过独立 `spawn` 流程；这些内部批次不构成产品 HTTP 输入面。`CUSTOM_MESSAGE` 与 `NOTIFICATION` 也不在产品 HTTP 输入面。人工审批/问卷通过交互入口，actor 来自服务端认证主体；本地无认证模式使用固定 local-user。Thread 名称经 ChatSpace 空间资源接口修改；响应状态取 Runtime Snapshot 的分类结果。
完整执行语义见 [Harness Runtime](harness-runtime.md)。

Thread 控制面按认证、资源权限与请求格式收紧，不按 Thread 的产品归属拒绝。
`GET /api/harness/threads/{threadId}` 的 Snapshot 携带 `thread.executionControl`（`RUNNABLE` / `STOPPED`）、
派生的 `thread.status`（`RUNNING` / `EXIT_PENDING` / `WAITING` / `IDLE`，只描述该 Thread 自身，不递归子树）、每条 Entry 的读取时 `usageCost`，以及快照级 `stopReceipts`；
`unconfirmedExecutions` 列出该 Thread 尚未确认退出的执行摘要：`executionId`、`kind`、`registeredAt`、关联的 `turnId`、原 `actorId` 与放弃操作所需的 `expectedVersion`。回合与 Actor 来自退出账本关联的 `TURN_START` 冻结身份；无冻结身份时两者均为 null。`expectedVersion` 是目标 Thread 的当前版本（十进制字符串），不是授权。WS `snapshot` 使用同一摘要；登记、确认、放弃或撤权标记均可触发快照刷新，无需推进 Thread version。确认与放弃后，该代次从列表移除。
可选的 `afterEntryId`（canonical UUID，否则 400）请求增量历史：游标是当前 head 的祖先时，`baseEntryId` 等于游标，
`entries` 只含游标之后的 Entry（游标即 head 时为空）；游标未知、位于其它分支或 Session 时返回完整历史，`baseEntryId` 为 null。
无论完整还是增量，Thread、队列、当前输出、工具与退出事实都是同一事务的完整当前值，`usageCost` 只投影本次返回的 Entry；增量从某个回合内开始且不含新的 `TURN_START` 时，按该回合的冻结身份计价。
Snapshot 不携带手动压缩可用性：`GET /api/harness/threads/{threadId}/compaction-availability` 按需返回 `available` 与可空的
`disabledReason`，复用提交时的执行资格、状态和 Driver 规划判断。它只是提示；`POST /api/harness/threads/{threadId}/compact`
以 `expectedHeadEntryId` 校验空闲 head，或以 `turnId` 指定当前 Actor 的活跃执行（当前 Driver 均不支持活跃手动压缩）。未获准的请求不写历史。`THREAD_STOPPED` 表示执行退出或子任务仍未收敛；收敛后可进行 Builtin 摘要维护，不恢复父 Thread。
`POST /api/harness/threads/{threadId}/stop` 以当前 `turnId`、root `expectedVersion` + 稳定 `stopRequestId` 执行精确 CAS，
回执 `status` 为 `STOPPED` / `REPLAYED`、`thread` 是目标权威投影、`stoppedThreads` 是本次完整受影响集合的
逐 Thread 持久回执（`threadId`、`stopRequestId`、`stoppedTurnEndEntryId`、`cancelledCommandCount`、
仅含 `USER_MESSAGE` 的 `cancelledInputs`）。YOLO、approval 与 input 请求也绑定其目标 `turnId`；迟到或重放的旧回合控制不会作用到后续回合。
`POST /api/harness/threads/{threadId}/executions/{executionId}/abandon` 接受 `{"expectedVersion":"<bigint>"}`，显式放弃一个具体执行代次并返回最新 Snapshot；
只有该执行代次所属回合的原 Actor 且当前仍具冻结授权的使用资格才可操作；空间成员资格不足以代为放弃。子 Thread 同样按该执行的回合校验。首次放弃要求 `STOPPED` 与精确 version；授权复核也适用于重放，已放弃或已确认真实退出时允许重放旧 version。

### 请求诊断与预览

`GET /api/harness/threads/{threadId}/tree` 单次返回该 Thread 所属执行树的执行根与全部 `SUBAGENT` 后代，排除内部 `COMPACTION` 节点；执行根可以是 `USER` 或 `PLUGIN_TASK`。目标 Thread 本身为 `COMPACTION` 时返回 404。节点字段包括 `threadId`、`kind`、显式可空的 `parentThreadId`、`name`、`agentName`、`execution`（`driver` / `settings`）、`status`（`RUNNING` / `EXIT_PENDING` / `WAITING` / `IDLE`）、`executionControl`（`RUNNABLE` / `STOPPED`）、`turnCount`、`toolCallCount`、`updatedAt` 和显式可空的 `outcome`（非 IDLE 状态一律为 null，严禁在等待子任务或活跃时宣称 COMPLETED）。它不返回 Entry、Command 或 Tool 参数与结果。非法 UUID 为 400，缺失 Thread 为 404。节点顺序为 `createdAt` 再 UUID。

`POST /api/harness/builtin/threads/{threadId}/model-request-debug` 接收草稿 `{model, environmentName}`，仅为开放回合的冻结配置所有者返回 `historySummary`。
`GET /api/harness/builtin/sessions/{sessionId}/entries/{entryId}/provider-request` 为历史助手输出的冻结配置所有者返回其父链摘要。两者都先检查空间可见性，再按记录的配置所有者判断；不读取当前 Agent 目录推断所有权。
摘要仅包含可见消息的角色和内容数量，不含原文、私有指令、冻结请求或凭据；不发请求、不写历史。历史输出不支持预览时返回 409，配置不属于查看者时返回 403。

Canvas commands 返回 patch，Function start 返回 202；资源读模型按 `type` 分为 `TEXT`（内联文本）与 `BLOB`（blob 引用）。写入 BLOB 资源的请求字段是当前用户拥有的 READY `uploadId`，不是 `blobId`；服务端以该上传记录的权威文件事实登记 Canvas 持有边。
Canvas Function 的 UNKNOWN resolve 要求 resolution 与非空 verification。Evidence 接收 READY uploadId，在事务内转移引用并返回规范资源标识，展示名取权威上传行。

## 同源 IDE 网关

同源 IDE 网关在 Studio 同源下固定 `/ide/{environmentId}/{viewId}/` 路由：
按路径严格解析 canonical UUID 的 `environmentId` 与 `viewId`。跨节点控制命令经由
[`ClusterEnvironmentIdeInternalController`](../../apps/ide/src/main/java/fun/fengwk/kkstudio/ide/cluster/ClusterEnvironmentIdeInternalController.java)
完成 HMAC 认证和本机 owner 核对后，直接交给本地视图服务。

- **Bootstrap 与会话隔离**：一次性票据请求由 `__ide/bootstrap?token=...` 消费，并在响应中通过 `Set-Cookie` 下发
  `Path` 限定在 `/ide/{environmentId}/{viewId}/` 的 HttpOnly cookie；重定向严格保持在当前环境 route base 之下。
  Studio 与受管环境属于同一可信浏览器边界（非沙箱隔离），不需要独立 IDE 域名或主机模板。
- **会话探测与续期**：`GET __ide/session` 只读，`POST __ide/session` 要求精确同源并核验当前活动绑定证明；成功均返回 200、`{serverTime, expiresAt}`。401 表示登录或 cookie 不可用，409 表示绑定或证明不匹配，503 表示依赖暂不可用。详见 [IDE 浏览器会话](ide.md#浏览器会话与数据面)。
- **开发代理**：本地开发时 Vite 代理 `/ide` 配置 `changeOrigin: false, ws: true`，保留浏览器原始 Host 与 Origin 以对齐同源校验。

## JSON、错误与信任边界

JSON Controller 直接返回资源本身：读取、更新与动作 200，创建 201，异步受理 202，无内容 204 且无响应体。
下载、HTML 与字节流保留原始响应。

集群内部端点（`/internal/**`）与浏览器 API 使用相同的 problem+json 错误格式。内部认证失败固定为
401 `unauthorized`，不回显认证原因；请求体超限保留 413 `validation`。内部客户端使用有界响应读取和
[`ClusterInternalErrors`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/cluster/ClusterInternalErrors.java)
解析机器类别、原因和详情。

会话创建、Fork、Builtin 和 Local 回合准备可从任意节点进入。`POST /internal/platform/environments/{environmentId}/host-preparation/{daemonInstanceId}/{cwd|agent-context|local-runtime}` 只允许通过内部认证的调用；接收方确认本机仍是 READY owner 且请求匹配当前 Daemon 实例，绝不继续转发。`HOST_PREPARATION_UNAVAILABLE` 和 `HOST_PREPARATION_STALE` 是可重试的 409；`LOCAL_RUNTIME_UNSUPPORTED` 表示目标宿主明确不支持或未安装所选运行时，不准入回合。定时运行记录 `NOT_SUBMITTED` 和原因，不自动重做同一次运行。

[`StrictJacksonConfiguration`](../../web/src/main/java/fun/fengwk/kkstudio/web/StrictJacksonConfiguration.java)
定制 Boot4 装配的唯一 Jackson 3 `JsonMapper`（它与其父类型 `ObjectMapper` 是同一 bean）：
启用重复键检测、Long 字符串序列化和 DTO 声明顺序，默认省略 null。
全仓仅装配官方 Jackson 3 mapper，classpath 无 Jackson 2 databind；
自有代码只解析到该 Jackson 3 mapper；HTTP DTO 的严格字段规则直接由 Jackson 3 注解声明
（例如 `protocolOptionsJson` 与网络文本字段只接受 JSON 字符串 token）。`protocolOptionsJson` 的内容语法、64 KiB 上限与 canonical 化
由 harness-model 的 `ProviderProtocolOptions` 在平台解析配置时统一执行，HTTP mapper 只检查 wire 形状，不重复解析选项。
wire DTO 归属各领域模块：平台族在 `platform.runtime` 的 `<feature>.dto`（Harness DTO 在 `platform.harness.dto`），Canvas 与持久化 JSON 的领域 codec 复用
[`JsonCodecSupport`](../../common/src/main/java/fun/fengwk/kkstudio/common/json/JsonCodecSupport.java)
的节点读取、精确字段集合与“不回声上游字段集合”校验原语，各 codec 只声明字段集合和值类型。
required-nullable 响应字段由 DTO 显式 ALWAYS。[`HttpBoundaryConfiguration`](../../web/src/main/java/fun/fengwk/kkstudio/web/HttpBoundaryConfiguration.java)
从容器 mapper 派生仅供 HTTP 消息转换器使用的严格配置，并装配
[`StrictJsonHttpMessageConverter`](../../web/src/main/java/fun/fengwk/kkstudio/web/StrictJsonHttpMessageConverter.java)
替换默认 JSON 转换器：拒绝未知字段、标量强转、基本类型 null、重复键和尾随内容，不改变持久化、集群客户端和插件使用的 mapper。Long 在请求与响应中均为规范非负十进制字符串，
DTO 使用 `Long` / `long`，HTTP 边界统一解析并拒绝非法值。公开 JSON 请求体由
`StrictJsonHttpMessageConverter` 以单次有界流式读取完成解析、校验与转换：先检查请求头与有界输入流（上限 32 MiB，流式读取在达到上限加 1 字节时立即中止）直接解析为一棵 `JsonNode` 树，超限返回
413 `validation` 与固定提示 `request body is too large` 且不回显输入；随后在同一棵树上按字段、record 组件或顶层泛型参数的 `@Nullable`
类型注解递归检查必填性（覆盖 DTO、多态子类型、数组、集合与 Map），缺失或为 null 时报告完整属性路径；校验通过后直接由同一棵树转换为目标类型，仅作用于 JSON 请求反序列化，响应写出保持原有序列化行为。32 MiB 上限覆盖配置导入的常规 JSON 编码：
YAML 最多 8 × 1024² 个 UTF-16 单元，常规 UTF-8 JSON 编码后该字段约占至多 24 MiB，余量留给其它字段。
插件配置值、凭据和模型变体协议选项各有 64 KiB 的逐项上限；命令批消息正文没有单独的字节上限。
配置导出没有总大小上限，若超出导入的传输或 YAML 解析上限，可按选择项分批导出与导入。
集群内部 IDE 元数据与 browser-use 端点各自按既有 16 KiB 上限读取请求体，不经过该转换器。
创建请求中的 Provider credential 是可空 `SecretUpdate`，非空时只接受
`SET`；Provider 更新请求中的 credential 字段必填，`KEEP` / `CLEAR` 必须显式提交，读取投影只返回 `configured`。
UUID 路径和查询参数统一按 canonical 小写文本解析，非规范形式拒绝。领域 codec 另有严格语法校验。

领域失败由 [`DomainException`](../../common/src/main/java/fun/fengwk/kkstudio/common/error/DomainException.java)
表达，全局 [`ProblemAdvice`](../../web/src/main/java/fun/fengwk/kkstudio/web/advice/ProblemAdvice.java)
按错误类别、原因或框架状态生成 problem 响应。领域版本坐标和 Canvas 冲突详情放在 `errors` 中，内部
`resource` 不进入 wire。请求体含未知字段或标量类型/格式错误时，`detail` 指出字段路径与错误类别；
无法定位到字段或语法本身损坏时使用固定文案，任何情况都不回显输入。未预期异常不暴露内部消息。
locale 支持 en-US/zh-CN，其他回退英文。错误类别与成员见[系统设计的 HTTP 契约](../system-design.md#http-契约)。

用户认证、浏览器入口的 TLS 和 ingress 访问控制由部署边界提供。节点间内部流量不依赖该层：多节点部署强制使用经证书校验的 HTTPS，见 [Platform](platform.md#跨节点内部认证)。
个人 Config Sync 由 `/api/me/config-sync` 按当前登录用户授权，普通用户只操作自己的资产；不导出 Provider 凭据、Environment 身份或注册令牌摘要、MCP `env`/`headers`、插件秘密与受保护身份。管理员系统设置同步使用独立接口，导出省略 `backendNetwork`，导入保留目标实例出站设置。所有同步响应均为 `no-store`，请求体与 YAML 不记日志。
Daemon 准入请求同时携带卡片 UUID、进程 UUID 与协议版本，服务端先核对 UUID 与注册凭据所属卡片一致再取得租约；通用 Environment 响应只返回安全投影，不回显 token。
Plugin auth 请求 no-store，凭据只在数据库中保存，任何响应都不回显。
Storage/Canvas 签发有限期 URL，客户端使用受控存储入口。
Provider HTTP/SSE 错误只向持久记录与客户端交付本地固定分类文案及受限结构化字段；有界上游正文仍可用于分类，但原始正文、SSE 内容和上游 code/request-id/cf-ray 不交付。模型错误 schema 与 DTO 保持不变，历史记录不迁移；处理边界见 [Harness Model](harness-model.md#provider-错误分类与交付边界)。

## 通知与浏览器事件

[`ApplicationEventConfiguration`](../../web/src/main/java/fun/fengwk/kkstudio/web/events/ApplicationEventConfiguration.java)
共享一个 PostgreSQL LISTEN 连接，路由调度器唤醒（Harness Work / Canvas Function）、
Thread version、Canvas revision、Settings、执行树、交互、环境失效与 Plugin 目录变更；realtime 走独立的 LISTEN 连接。
建立/重连后通知每个 handler resync；单 handler 失败隔离，durable 恢复仍由回读与 poll/lease 完成。
通道、payload 与进程内 fan-out 归各自生产方所有：Harness 的 Thread version、执行树与交互失效由
[`HarnessChangeNotifications`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/notification/HarnessChangeNotifications.java)
给出 channel 与回调绑定；Canvas revision 属于 [Canvas](canvas.md#revision-通知) 的 `CanvasVersionNotifications`；
环境失效属于
[`EnvironmentChangeNotifications`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/environment/EnvironmentChangeNotifications.java)。
Web 只把生产方的 channel 登记到 LISTEN 连接，把通知与 resync 转交给生产方入口，再把事件转发给浏览器。

消费侧 [`ApplicationEventHub`](../../web/src/main/java/fun/fengwk/kkstudio/web/events/ApplicationEventHub.java)
只依赖公开的 Harness 契约 `harness.api.HarnessChangeSubscriptions` 与通用的
`VersionNotificationHub` / `NotificationInvalidationSource` 机制，不持有逐领域的失效中转类。`environment_changed`
payload 是 Environment ID，只驱动环境回读，并在同一 handler 内要求交互失效源全量 resync。

`POST /api/harness/builtin/threads/{threadId}/stream-catchup` 是浏览器追帧入口，body 为
`{invocationId: canonical UUID, attempt: 正整数}`。服务端先用目标 Thread 的 durable 快照确认
invocation 归属与 attempt，再让本地 active owner 立即提交 checkpoint，成功固定返回 202；
请求成功只表示已接受，不承诺仍有 owner 或已经落盘。终态、过期 attempt 与不匹配关联都是 202 no-op，
非法 UUID/请求形状为 400，Thread 不存在为 404。
没有本地 owner 时只有存在其它活跃集群节点才向专用 `harness_stream_catchup` channel 发布一次提示；
该 channel 与 `harness_realtime` 共用独立 realtime LISTEN 连接。接收节点只对本地 active owner 执行
attempt fence，不回广播、不回查 head；连接重连不重放追帧提示。数据库查询/发布失败直接向上传播为 5xx。

浏览器用 LoginSession Cookie 和精确同源校验升级 `/ws/client`，其二进制消息承载[明文 Mux](mux.md)。
服务端接受 `events` 和 `relay` 流，其他类型以 `UNSUPPORTED_STREAM_TYPE` 拒绝。浏览器以优先级 1、空参数打开 `events`。
流内每条消息由 u32 大端长度与等长的 UTF-8 JSON 正文组成，可跨多个 `DATA` 帧；正文采用严格字段集，长度不超过 `applicationEventMaxBytes`。
第一条消息是 `connected`，携带本次事件流的 `eventNodeId` 与 `connectionId`；每次重连都是新身份，
浏览器据此重新登记 IDE 使用证明。Mux 负责承载保活，事件流仍发送应用 `heartbeat` 以报告事件通道进度。
服务端在处理 `subscribe`、`refresh`、`ide-use` 前重新认证。登录失效时以 `4001 NOT_AUTHENTICATED` 关闭整个 WebSocket，释放订阅与 IDE 使用证明，同一承载上的 `relay` 等流也随之结束。复核异常时停止该事件流的投递，不影响其他连接。

事件连接准确注销时，Studio 按该连接实际获准过的 Environment 发布瞬时 `ide_connection_ended` 通知，身份仅包含 `(environmentId, eventNodeId, connectionId)`。当前持有该 Environment READY Daemon 路由的 owner 将 `RELEASE_CONNECTION` 排在该连接已接收的 `OPEN_VIEW` 之后处理；Daemon 原子标记绑定已释放、关闭其旧 epoch 的数据流与 bridge，但保留 view、工作区、code-server 与原租约。此时同用户、同 browserSession、同 `chatSpaceId` 的新连接可用旧 epoch RESUME 并生成新 epoch；其它仍活跃连接仍收到 `VIEW_IN_USE`。通知是瞬时传递，READY 路由不可用或通知漏失时不猜测连接结束，按原租约到期收敛。Mux 对端静默超时与 WebSocket close 共用该连接注销路径。
按 ID 订阅 `thread`、`canvas`、`thread-tree`、`chat-space` 或 `chat-space-tree`；`actor-threads`、`interactions`、`environments` 和 `chat-spaces` 不带 `id`。`subscribed.cursor` 按资源定义：Thread 与提示资源为 `"0"`，Canvas revision 与 ChatSpace `treeVersion` 为规范十进制字符串，执行树为 actor 可见完整 DTO 列表的规范 JSON SHA-256 小写 64 位十六进制。`chat-spaces` 绑定当前登录用户，不接受客户端 `userId`，空间变更提示不携带空间 ID、标题或成员名单。

`chat-space-tree` 的初次订阅发送完整 ChatSpace 树 DTO。重连可带 `afterTreeVersion`（规范十进制）；同一 actor/空间缓存中存在该版本且仍可连续比较时，服务端发送从该版本至当前 `treeVersion` 的合并 delta；未知、淘汰或倒退的基线发 `resync`。增量 `data` 精确为 `{fromCursor,groups,items,removedGroupIds,removedItemIds}`，顶层 `cursor` 是新 `treeVersion`。目录变化提示后，服务端先检查权威 tree version，仅变化时读取当前权威投影并计算增量；通知不作为可靠交付依据。缓存按 actor 与空间隔离、有界，空间成员资格每次读都复核。

执行树订阅以客户端当前的 `threadId` 为资源 ID，可指向根或可见子 Thread。服务端先校验该 Thread 的可见性，再按不可变执行根订阅通知并读取 Platform 公开执行树；回帧仍使用客户端提交的资源 ID。内部目标在 `subscribed` 之前被拒绝。客户端可带 `afterTreeCursor`（SHA-256 小写 64 位十六进制）恢复：当前游标相同则无需额外帧；精确基线仍在 actor/root 缓存中则发送合并 `delta`；缺失基线发 `resync`。完整 `snapshot` 的 `data` 为 `{nodes:[HarnessThreadTreeNodeDTO]}`，delta 的 `data` 精确为 `{fromCursor,nodes,removedThreadIds}`，两者的顶层 `cursor` 均为新树指纹。执行树节点含当前 Actor、head Entry 和 Thread version；变化由根范围失效提示触发后重新读取权威公开树，而非把 Thread.version 当树游标。执行树快照及 delta 缓存按 actor/root 隔离且有界。

客户端可发送严格控制帧 `{type:'refresh',resource:{kind:'thread-tree',id}}`，只允许当前连接已订阅的 Thread 与执行树，不创建订阅；Thread 树 refresh 只对发起请求的订阅发送当前完整 snapshot。类型不支持或未订阅时分别返回 `INVALID_REFRESH_RESOURCE` 或 `RESOURCE_NOT_SUBSCRIBED`；失权时移除订阅并返回资源级 `RESOURCE_NOT_FOUND`。完整树或 delta 超出单帧预算时发不含 version 的 `snapshot-ref`，客户端回读权威 HTTP 树；队列过载仍按 backpressure 结束流。初次投影/投递失败发送资源级 `TREE_SNAPSHOT_FAILED`，不自动重试；后续真实变化、重连或显式 refresh 才再次尝试。ChatSpace tree 使用同类 `snapshot-ref` 回读 `/tree`。

`actor-threads` 在执行树变更提交后提示回读个人状态；发送前复核执行根对当前登录账号的可见性，不向浏览器发送根 ID 或状态正文。`actor-threads`、`chat-space`、`chat-spaces` 与 `environments` 仅提供失效提示，`changed` 的 `data` 为空对象；列表提示不携带资源数据或 ID。空间目录数据由 `chat-space-tree` 流提供，Thread 与执行树仍由 Harness 资源提供。订阅先注册上游、读取树基线，sender 先排 `subscribed` ack 后 activate；激活前到达的事件缓冲于 ACK 之后，缓冲溢出折叠为 `resync`。

`chat_space_access` 通知与监听重连立即触发现有订阅的权威权限复核；通知不作为授权凭据。失权时移除对应订阅，作废尚未准入传输的响应与排队推送，并返回资源级 `RESOURCE_NOT_FOUND`。周期复核登录和订阅权限仅作兜底；复核在每条事件流各自的任务中运行，不阻塞共享心跳调度器或通知监听线程。
受保护帧交给传输前以主库当前登录与资源可见性最终准入；通知到达时尚未完成的准入须以新的权威读取为准。查询失败即停止受保护投递；先前已获准进入传输的数据不能收回。

Thread 的首个本地订阅同时向平台订阅服务登记 `(threadId, nodeInstanceId)` 租约，末个订阅释放或 Hub close
时注销；登记失败只影响跨节点投递，本机 realtime 上游照常建立，并向该 Thread 缓冲一次 resync。租约随节点
15 秒心跳续租、45 秒过期，每个 Thread 独立续租，单个 Thread 的外键失败不会阻断其它 Thread。首次续租失败
与恢复都会对对应 Thread 触发 resync；每次成功续租记录单调时钟，心跳提前返回或长停顿使相邻成功续租间隔达到
租约时长时也触发 resync。租约是否有效只由数据库现在时判定，单调时钟仅用于识别本机续租间断。节点退出先封闭
订阅服务生命周期边界，再删除本节点全部订阅，迟到的登记或续租不得复活租约。
只有其它节点存在该 Thread 的有效订阅（订阅租约与 `cluster_node` 租约均未过期）时，普通 realtime 才跨节点
发布；流式追帧请求仍按“其它活跃节点”广播。
Environment 的连接状态不做推送：Environment 的 `status` / `statusExpiresAt` 在读取时由
`min(leaseUntil, lastSeenAt + heartbeatTimeout)` 派生，浏览器只按 `environments` 失效提示回读。
快照本身超出 UTF-8 单帧预算时，用紧凑的资源帧替代：Thread 发
`{type:'snapshot-ref',resource:{kind:'thread',id},version:'7'}`，顶层 `version` 是实际 DTO 版本的规范十进制字符串；
执行树发 `{type:'snapshot-ref',resource:{kind:'thread-tree',id}}`，不含 version。成功入队或同一 Thread
订阅已提示相同版本都算逻辑交付，客户端据此回读权威 HTTP 数据。正常快照入队或退订清除去重状态。
单帧超限不暂停订阅、不关闭流；发送积压按下文的队列规则处理。

IDE 使用证明走同一条通道：客户端发送 `ide-use`，携带 `browserSessionId`、同一连接内单调递增的 `revision`
与 `views[]`；已绑定项带 `bindingEpoch`，待绑定项带 `create`、`resume` 或 `recover` 的冻结意图，不能用于续租。
recover 意图以 `originalClaimId`、`originalEventNodeId`、`originalConnectionId` 指向原操作；可选 `expectedDaemonInstanceId`
可单独提供并与查询结果的 Daemon 实例精确比较；`expectedBindingEpoch` 若提供则必须同时带实例，并与原 claim 的查询结果 epoch 精确比较。
`ide-use-accepted` 确认 revision，并为每条打开意图返回 `intentRevision`，供后续 PUT 校验。帧字段集精确，
多余或未知字段一律拒绝；同一 revision 的相同内容幂等，不同内容是连接级冲突错误，更高 revision 原子替换整份列表。
`revision` 只是同一连接内的 usage 序号，不是 Daemon 的视图快照 revision；一个连接被接受后 `browserSessionId` 固定。`ide-use` 不携带 `chatSpaceId`，空间只由经过认证的打开/恢复 HTTP 请求确定并作为 `OPEN_VIEW` 的可空范围写入 Daemon 视图。该身份与当前
`eventNodeId` / `connectionId` 只证明当前页面连接的使用意图，不是绕过认证的授权凭据。结果未知时同一物理连接重放原 claim 的相同 PUT 只走已有许可的 `REPLAY`，不会再次发 OPEN；连接换代后必须登记新的 recover 意图，recover 只读确认原连接的提交结果，再显式 resume。详见 [IDE 开窗与使用证明](ide.md#开窗与使用证明)。

每条 `events` 流使用独立 FIFO。`applicationEventQueueCapacity` 限制排队与在途消息总数，`applicationEventMaxBytes` 同时限制其 UTF-8 正文总量（不计长度前缀）。
等待 Mux 写入的单条消息受 `applicationEventSendTimeoutMillis` 限制；队列溢出或写入超时以 `BACKPRESSURE` 重置该流并清理订阅，不主动关闭承载。
浏览器随后重连并重新订阅、对账。若物理 WebSocket 自身无法写入，承载超时关闭，随之释放全部流。

Oversize realtime 事件不在通知里携带正文：owner 把完整 canonical event 放入短期有界内存，
`GET /internal/events/payloads/{payloadId}` 供其它节点按 `cluster_node` 有效租约与内部 HMAC 认证回拉。
端点只接受 canonical UUID，认证先于读取；payload 缺失、过期或被驱逐时返回 404。回拉总超时约 2 秒，
接收方校验 Thread 后本地投递一次，失败只触发 RESYNC，不影响 durable 执行。

## Daemon 端点

`/ws/daemon?environmentId=<UUID>` 通过普通 HTTP 请求携带只读路由提示；它不授权连接，且请求不携带认证 header。端点升级为 WebSocket 后，双方使用 Noise IK；Daemon 使用卡片中固定的 Studio 公钥作为远端静态密钥。认证身份只在加密后的 Mux `AUTH` 载荷中提交 `REGISTER(environmentId: UUID, daemonInstanceId: UUID, token)`，三个字段均由受保护的注册消息承载。Studio 校验环境、令牌与握手公钥后接受登记，并以 `AUTH_ACK` 返回本次注册生成的 `routeGeneration` UUID；拒绝登记则关闭连接。完成认证后，Daemon 先打开唯一的 `control` 流，READY 后可以申请点对点中转。

控制、IDE 与中转数据在此 Mux WebSocket 上承载。Mux 记录使用两字节长度前缀；控制流使用独立的四字节长度前缀定界 Protobuf 消息，IDE 数据使用优先级为 1、长度受限的 Protobuf 参数头，参数包含 `viewId`、binding epoch、method、path、headers、mode 和 body length。IDE `OPEN_ACK` 只确认流已打开，不是 HTTP 响应；应用随后发送真实状态码、响应头和 101 标志，再传输原始响应体或 WebSocket 字节并以 FIN 结束。预签名资源上传仍由 Daemon 直接 PUT，不经 Mux 数据流。归档 Environment 时关闭其活动连接。

### 点对点中转

浏览器在同一 `/ws/client` 的 `events` 流发送 `relay-ticket`，共同字段为 `requestId`、浏览器 Noise `publicKey`、`chatSpaceId` 与 `mode`。`upload` 模式需要 `environmentId`、`cwd`、稳定的 `operationId`，以及 `sessionId` 或 `createKey` 二选一；查询同一次上传时重用这些绑定重签票据。`createKey` 是新建会话请求将使用的 UUID `Idempotency-Key`。Studio 用已认证 Actor UUID、空间 UUID（各 16 字节、网络字节序）以及该键的规范 UUID 文本（UTF-8）按顺序计算 SHA-256，得到创建绑定摘要。`read` 模式只需要 `receiptId`，目标 Environment 由 Storage 回执确定。`relay-ticket-result` 按 `requestId` 关联，包含 `issued` 或失败 `status`（例如 `DENIED`、`OFFLINE`、`EXPIRED`、`UNAVAILABLE`）。

浏览器使用 `issued` 在原连接上打开优先级 1 的 `relay`，OPEN 为 `{ticketRef,targetEnvironmentId}`。目标 owner 复核空间/放置或读取回执，只把其解析出来的上传 cwd、操作 ID、操作键，或读取条目 ID 传给 Daemon。`target` 包含 Environment、实例、路由代次和公钥，`expiresAt` 是毫秒时间戳；密钥和引用使用无补位 Base64URL。源端仅在目标确认 OPEN 后收到 ACK。票据的 30 秒有效期限制新连接认证，不限制已受理流的上传时长。

Studio 不解码内层 Noise 记录；两个方向独立泵送，任一端结束即关闭双向中转。跨节点只使用一次内部 WebSocket 升级路径：`GET /internal/relay/{environmentId}/{generation}/{instanceId}/{publicKey}?metadata=<Base64URL>`。HMAC 绑定完整路径（含 query）、目标节点、时间戳和 nonce；接收节点只查本机已注册的 READY 连接，并按受认证的 metadata 重新检查 Temp 权限。目标 owner 将已受理的上传授权与中转载体绑定；Daemon 的报告通过其已认证 `control` 流到达该 owner，按票据引用、当前路由和操作 ID 对账并调用 S2 登记。只有明确的 `409 NOT_OWNER` 才允许刷新路由一次，且不接受变化后的代次。Studio 对活动中转设 15 秒复核期限，访问变更、归档和账号停用通知触发提前复核；复核失败时关闭两侧流。

底层准入与会话裁决由 [Platform Daemon 连接服务](platform.md#daemon-连接服务)负责，协议细节见 [Harness Environment](harness-environment.md)。

## 启动与静态分发

默认 profile 为 dev；prod datasource 全部来自部署变量，缺失直接启动失败。
连接池与 driver 超时约束数据库不可达时的等待。S3 配置和 bucket 可访问性在启动验证。
Flyway 加载 Schema 的 canonical baseline，各 profile 选择受控 seed，见 [Schema](schema.md)。

Web 的 distribution profile 在 prepare-package 执行 npm ci/Vite build，将产物写入 target
再复制到 classes/static，由 Boot repackage 嵌入 Fat JAR。
SPA fallback 仅适用于 GET、非 API/actuator/ws/ide/internal 且末段无扩展名的路径；真实 asset/Controller 优先，未映射的 `/internal/**` 保持 problem+json 404。

静态资源的缓存策略按命名空间区分：Vite 只把带内容 hash 的构建产物写入 `/assets/`，`public/` 下的固定文件（如
`favicon.svg`）复制到站点根目录，因此 [`SpaFallbackConfig`](../../web/src/main/java/fun/fengwk/kkstudio/web/SpaFallbackConfig.java)
把 `/assets/**` 单独注册为资源处理器并下发 `Cache-Control: max-age=31536000, public, immutable`，
缺失的 `/assets/**` 直接 404，不会回退为外壳，也不会被当作可缓存结果。
SPA 外壳（`/index.html`、`/` 与 fallback 响应）由 [`SpaShellNoCacheFilter`](../../web/src/main/java/fun/fengwk/kkstudio/web/SpaShellNoCacheFilter.java)
统一下发 `Cache-Control: no-cache`，每次回源验证，避免升级后浏览器继续加载引用已删除 hash 资源的旧外壳；
其它静态文件与缺失资源不添加缓存策略。外壳路径归类与 fallback 判定共用 `SpaFallbackResourceResolver` 的同一组规则。

部署参数、secret 与启动操作见 [部署与运行](../operations/deployment.md)，
跨模块配置归属见 [Platform 配置](platform.md#配置)。

## 测试入口

[`web/src/test`](../../web/src/test/java/fun/fengwk/kkstudio/web) 覆盖 Flyway、HTTP mapper/转换器/advice（含单次有界流式解析、请求体 32 MiB 上限与 413 映射）、
owner 事务、Snapshot、ack-before-event、通知重连与静态 SPA（含 `/assets/**` 长缓存、外壳 no-cache 与其它静态文件不设缓存）。
Harness 端点测试按端点族拆分，领域夹具集中在 `HarnessRuntimeTestFixtures`；
架构与依赖边界由 [`check.mjs`](../../scripts/dev/verify/repository/check.mjs) 统一检查，模块内不重复写架构测试。
Spring 集成基座使用真实 PostgreSQL。
[`IdeProductionChainAcceptanceTest`](../../web/src/test/java/fun/fengwk/kkstudio/web/environment/ide/IdeProductionChainAcceptanceTest.java) 以真实 Daemon 与 code-server 验证受管视图；
Frontend 的 Playwright 回归使用路由夹具，不替代真实 code-server 链路。执行命令和 E2E 分类见 [开发与测试](../operations/development-and-testing.md)。

上级：[系统设计](../system-design.md)。相关文档：[Platform](platform.md)、
[Canvas](canvas.md)、[IDE](ide.md)、[Frontend](frontend.md)。
