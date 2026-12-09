# Canvas

Canvas 是建立在平台之上的图形编辑应用：用户在画布上摆放资源节点与 Function 节点，Function 节点显式运行一次插件提供的能力，把产出物化为新的资源。

| 模块 | 职责 | 依赖 |
| --- | --- | --- |
| [`apps/canvas/spi`](../../apps/canvas/spi/) | Canvas Function 能力 SPI：adapter、函数定义与参数 schema、冻结运行计划、执行上下文与严格 JSON 模型 | [Common](common.md)、Jackson 3 流式 API |
| [`apps/canvas/runtime`](../../apps/canvas/runtime/) | graph、typed command、领域模型、PostgreSQL 持久化、Function Run 运行时、目录冻结与投影、revision 通知纵向切片、HTTP 边界、DTO 映射与平台适配 | [Canvas SPI](#canvas-function-spi)、[Common](common.md)、[Platform Plugin API](platform-plugin-api.md)、[Platform](platform.md)、[Durable Work](work.md)、Spring JDBC、Spring Web |

平台从不依赖 Canvas：Canvas 经平台的公开服务使用全局 Blob 与插件快照。[Canvas DTO](../../apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/dto/) 和领域间的映射在 [`CanvasDtoMapper`](../../apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/infra/dto/CanvasDtoMapper.java)，由 [`CanvasPlatformAutoConfiguration`](../../apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/infra/platform/CanvasPlatformAutoConfiguration.java) 使用平台 Storage 显式装配；独立 Canvas 运行时不加载它。[Web](web.md) 是组合根，Canvas 自己的 [`CanvasHttpAutoConfiguration`](../../apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/http/CanvasHttpAutoConfiguration.java) 把控制器注册进宿主的 MVC。Canvas 与 ChatSpace 各自拥有领域数据，跨域数据约束与 ER 关系见 [Schema](schema.md)。

## Graph 聚合

```text
CanvasDocument                    identity、标题、revision 同步游标与时间
├── CanvasResourceNode[]          唯一节点形态：普通资源节点或 Function 节点
│   ├── CanvasResource[]          TEXT 内联或 Storage blob 引用（恰好一个非空）
│   ├── CanvasFunction?           {name, args}，args 中保留 {"type":"resource","nodeId":"...","index":0} 引用
│   └── CanvasFunctionRun?        节点当前/最后一次运行
├── CanvasGroup[]                 world 坐标，不嵌套
└── CanvasReference[]             由消费节点 args 投影出的引用连线，不单独持久化
```

[`CanvasDocument`](../../apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/CanvasDocument.java) 的 `revision` 从 0 起单调递增，只用于同步排序、补漏和确认接受位置，不是普通编辑的整图前置版本。Canvas 独立存在，不冗余存储会话或归属引用（见 [Schema](schema.md)）。

[`CanvasResourceNode`](../../apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/CanvasResourceNode.java) 构造期强制一致性：资源同属一个 Canvas 且 `ownerNodeId` 指向本节点，槽位 `resourceIndex` 从 0 连续递增，同一节点的资源全为文本或全为媒体；`run` 只能挂在 Function 节点上；普通资源节点至少持有一个 Resource，Function 节点首次成功前可以没有资源。[`CanvasResource`](../../apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/CanvasResource.java) 的 `blobId` 与 `textContent` 恰好一个非空；物化中的目标资源、被其他 Run pin 的输入资源或源节点已删除的历史资源可以暂时没有 owner，直到成功挂接或最后一个 pin 释放。

节点名称按 NFKC、去首尾空格和小写得到唯一键，要求画布内非空且唯一，显示名可保留大小写。引用使用 UUID，重命名保持绑定。分组是单层视觉组织。

TEXT 使用内联正文，媒体引用不可变 Blob；每条 Resource 恰好选择一种内容来源。节点资源数组保持内容分支一致：全为内联文本或全为媒体。编辑文字或替换媒体创建新 Resource，复制媒体时新建 Resource 并共享 Blob 字节。Resource 由节点挂接或 Function pin 保护，解除挂接且无 pin 后可回收。

### Function 配置与引用

Function 保存为 `{name, args}`，具体函数声明参数 Schema、输入限制和有界输出计划（1..8 个槽位）。例如裁剪函数：

```json
{
  "name": "image.crop",
  "args": {
    "source": {"type": "resource", "nodeId": "...", "index": 0},
    "x": 100,
    "y": 50,
    "width": 640,
    "height": 480
  }
}
```

`{"type":"resource","nodeId":"...","index":0}` 是核心资源引用值，可出现在 args 的任意嵌套位置。连线由配置投影，插件未安装时仍可识别引用。`index` 从零开始，指向源节点当前输出位置；运行接受时解析为实际 Resource 并冻结。

- 保存引用时校验同画布目标；尚无输出的位置可保存为显式失效引用，启动前要求完整解析并校验类型。
- 位置失效需用户修正；删除被引用节点需显式解除引用，可以放入同一原子编辑批。
- 配置大小、引用数和遍历深度均有上限。
- 上游输出更新后，由用户显式启动下游 Function。

引用连线是读取投影而不是自动执行 DAG：上游输出变化不会触发下游，真正触发执行的是显式的 Function run。[`CanvasReference`](../../apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/CanvasReference.java) 禁止自环。

## Typed Command 与并发语义

HTTP 的 BLOB 输入使用 READY 上传的 `uploadId`，而 Canvas 领域资源持久化的是解析后的 `blobId`。接受命令时按当前 `StudioPrincipal.userId` 锁定并校验上传归属，使用上传记录中的权威文件名与媒体事实登记画布持有引用；客户端提交 `blobId` 不能代替上传授权。由 Function 等受信服务端流程创建的 ownerless staging 上传通过内部可信调用消费，不开放给用户直接引用。

[`CanvasCommand`](../../apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/CanvasCommand.java) 是 sealed interface，每个原子命令只修改一个语义组，并携带该组在编辑起点的基线：

| 语义组 | 前置条件 |
| --- | --- |
| 名称 | 名称与标题基线 `expectedName` / `expectedTitle` |
| 资源数组 | 有序 Resource ID 列表 `expectedResourceIds`，槽位意图为 [`CanvasResourceInput`](../../apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/CanvasResourceInput.java) 的 `Keep` / `Text` / `Blob`，且无活跃或待核查的 Run |
| Function | 编辑起点的完整 [`CanvasFunction`](../../apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/CanvasFunction.java)，按 `CanvasJson` 严格语义比较，且无活跃或待核查的 Run |
| 删除节点 | 资源与 Function 基线，且无活跃或待核查的 Run、无未解除的引用 |
| 分组归属 | 旧分组 ID 或成员节点集合 |
| 几何布局 | `expectedTransform` 为空时按服务端接受顺序收敛；非空时是重连积压的布局基线，不一致即拒绝 |

`applyCommands` 的事务协议：

```text
锁 document（FOR UPDATE）
  -> 相同 idempotencyKey + 相同 requestHash：返回当时的接受回执（精确重放）
  -> 相同 idempotencyKey + 不同 requestHash：IDEMPOTENCY_CONFLICT
  -> CanvasCommandPlanner.plan(graph, commands)：纯领域规划
  -> 有冲突：返回 Conflicted(conflicts)，整批不写入
  -> 无冲突：执行 CanvasMutation，有变化时 revision + 1，写入 CommandDedup
  -> 返回 Accepted(patch)
```

[`CanvasConflict`](../../apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/CanvasConflict.java) 有 `TargetMissing`、`TargetPresent`、`StaleNode` / `StaleGroup`（携带当前权威投影）、`NodeRunning`（Run 为 `READY`、`RUNNING` 或 `UNKNOWN` 时禁止手工换输出、修改函数配置或删除节点）与 `NodeReferenced`（须在同批中解除引用）；`DeleteGroup` 对 `expectedMemberNodeIds` 与当前成员做对称差校验，仍在画布上的差异节点报告 `StaleNode`（`MEMBERSHIP`），已从画布删除的旧成员节点报告 `TargetMissing`（`NODE`）。冲突不写入任何数据，服务端不会用旧基线偷偷重试。[`CanvasPatch`](../../apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/CanvasPatch.java) 携带结果 revision 与节点、分组的 upsert/remove；精确重放只携带当时的 revision。

浏览器按三层状态展示：

```text
服务端已确认快照 + 待确认操作 + 编辑草稿 = 当前展示
```

草稿记录编辑基线与 generation。远端更新只推进确认层，ACK 只清除对应操作和 generation；dirty 输入、编辑器和选择保留。请求发送后冻结 ID、参数与前置条件，网络重试沿用原请求；解决冲突时创建新请求。去重记录与业务修改同事务提交，精确重试返回原接受回执。浏览器由 [`CanvasWorkbench`](../../frontend/src/features/canvas/CanvasWorkbench.tsx) 按当前窗格的 Canvas ID 和视图槽位挂载编辑器；同一画布的多个视图独立恢复草稿和待确认操作。窗格换绑后，旧视图的异步结果不能写入新编辑器。草稿、IndexedDB 存储与冲突恢复细节见 [Frontend](frontend.md)。

编辑器头部只呈现画布标题与保存状态：`revision` 属于同步协议与诊断信息，不作为头部版本号展示。空白画布显示不遮挡平移、框选与拖放的引导，说明可以添加资源与 Function 节点、并在选中 Function 节点后运行；引导自带与左侧 `+` 相同的添加入口，加入第一个节点后自动消失。缩略图同样随内容出现：零节点的画布不渲染缩略图，有节点后在舞台右下角提供可平移、可缩放的概览，选中 Function 节点时让位给运行面板；窗口不宽于 1180px 时不显示缩略图，把舞台留给内容。
自动取景（加入首个节点、适应画布、聚焦选中）左右对称留白，且至少让出左侧浮动的 `+`，窄屏下节点不被它压住。

## 持久化与读模型

持久化适配使用 `JdbcClient`：[`PostgresqlCanvasStore`](../../apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/infra/postgresql/PostgresqlCanvasStore.java) 聚合 document、node、group 与幂等记账的行操作，[`CanvasCommandService`](../../apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/infra/postgresql/CanvasCommandService.java) 执行上面的写协议，资源与 pin 由各自的 Repository 写入。`canvas_*` 的外键全部 RESTRICT，删除顺序由代码显式保证，不依赖 cascade。

工作区通过 Canvas PostgreSQL 适配包中的 [`CanvasDocuments`](../../apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/infra/postgresql/CanvasDocuments.java) 创建、改名、深删除画布及批量读取标题，不直接访问 Canvas 的 Store 或 Repository。文档修改加入工作区的目录写事务；画布归属由工作区维护。节点和分组写入仍走画布命令协议。

深删除先锁文档并核对 revision，再按节点 → Run → Work 的顺序加锁。版本不符返回 `409`，`code` 为 `version_conflict`；若有 `READY`、`RUNNING` 或 `UNKNOWN` Run，则返回冲突原因 `EXECUTION_NOT_SETTLED`，不删除任何行，也不重新提交任务。删除释放 pin、清理 Run 和 Work、删除资源边及节点（引用随节点参数删除），最后删除组、命令回执与文档。每条 Blob 资源边只释放一次引用，文件对象仍由 Storage 异步回收；任一步失败均回滚。

单独删除节点或资源时，无 pin 的资源行会被删除并释放其全局 Blob 引用；解除挂接后仍被 Run pin 的资源继续保留。

Canvas Blob 下载与预览使用 `POST /api/canvas/canvases/{canvasId}/blobs/{blobId}/download-url` 和 `preview-url`。每次签发都校验当前用户对 Canvas 的归属权限及该 Canvas 的 Blob 持有边；不提供通用 Blob ID 取址。`download-url` 省略查询参数 `downloadName` 时返回可内联打开的原件地址；下载操作传入资源名称，由 S3 响应 `Content-Disposition: attachment` 和 UTF-8 文件名，跨源下载也不会离开画布。文件名拒绝空值、超长和控制字符输入，路径分隔符替换为 `_`。`preview-url` 不受影响。

[`CanvasQueryService.findSnapshot`](../../apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/infra/postgresql/CanvasQueryService.java) 在单个只读 `REPEATABLE READ` 事务内读取并装配 document、runs、按 owner 分组的资源、node、group 与 references，保证 graph 与 Run 投影来自同一一致性快照。签发下载或预览 URL 时，[`CanvasResourceUrlService`](../../apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/infra/platform/CanvasResourceUrlService.java) 按 `(canvasId, blobId)` 检查持有边，无需加载画布快照。

## Revision 通知

Canvas 独占 `canvas_revision` 通知通道：通道常量、revision 事件源与进程内 Hub 都在
[`notification`](../../apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/notification/) 包。

- [`CanvasVersionNotifications`](../../apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/notification/CanvasVersionNotifications.java)
  是通道名（`CHANNEL = "canvas_revision"`）与 `canvasId:revision` payload 协议的唯一定义处：写侧
  [`PostgresqlCanvasChangeNotifier`](../../apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/infra/postgresql/PostgresqlCanvasChangeNotifier.java)
  在同一事务内用该常量 `pg_notify`，宿主的 LISTEN 注册也取同一常量，因此不存在第二处通道定义。
- 注册、cursor 与 fan-out 复用 `platform.notification` 的 `VersionNotificationHub`：本类只经
  [`CanvasQueryService.findDocument`](../../apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/infra/postgresql/CanvasQueryService.java) 读权威
  `revision` 并映射 revision 事件。`subscribe` 先注册 consumer 再读当前 revision 返回 ack cursor，返回的 cursor 之后的变化保证送达；
  畸形 payload 与 LISTEN 建连/重连退化为全量 resync；退订幂等，已关闭的订阅者不再收到投递。查询失败释放刚建立的注册并保留原始异常。
  本类不持有 LISTEN 连接，也不认识浏览器传输。
- 生产方入口由 [`CanvasInfraAutoConfiguration`](../../apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/infra/CanvasInfraAutoConfiguration.java)
  显式注册，`notification` 包不参与组件扫描。宿主只把 `CanvasVersionNotifications.CHANNEL` 登记到共享 LISTEN 连接，把通知与 resync
  交给该入口，再把 revision 事件转发给浏览器（见 [Web 的通知与浏览器事件](web.md#通知与浏览器事件)）。

## Canvas Function SPI

Function 的能力契约（adapter、函数定义、冻结运行计划、执行上下文与严格 JSON 模型）位于独立模块 [`apps/canvas/spi`](../../apps/canvas/spi/)，包名 `fun.fengwk.kkstudio.canvas.function`。它不依赖 Platform：插件与 Canvas 都直接依赖它，[Platform Plugin API](platform-plugin-api.md) 只按类型透传实例贡献。

`fun.fengwk.kkstudio.canvas.function.CanvasArguments` 读取字符串参数，仅在字段缺失时使用默认值，显式 null 或错误类型仍拒绝。

[`CanvasFunctionAdapter`](../../apps/canvas/spi/src/main/java/fun/fengwk/kkstudio/canvas/function/CanvasFunctionAdapter.java) 提供 `functions/enabled/unavailableReason/preflight/submit/execute/cancel`。[`CanvasFunctionDefinition`](../../apps/canvas/spi/src/main/java/fun/fengwk/kkstudio/canvas/function/CanvasFunctionDefinition.java) 声明小写 canonical token 形式的 `name`、`description`、[`CanvasFunctionArgsSchema`](../../apps/canvas/spi/src/main/java/fun/fengwk/kkstudio/canvas/function/CanvasFunctionArgsSchema.java)、输出计划与 [`CanvasFunctionReferencePolicy`](../../apps/canvas/spi/src/main/java/fun/fengwk/kkstudio/canvas/function/CanvasFunctionReferencePolicy.java)：

- 输出计划是 1..8 个 [`CanvasFunctionOutputSpec`](../../apps/canvas/spi/src/main/java/fun/fengwk/kkstudio/canvas/function/CanvasFunctionOutputSpec.java) 槽位，每个槽位声明 `kind`（`TEXT|IMAGE|VIDEO|AUDIO`，见 [`CanvasResourceKind`](../../apps/canvas/spi/src/main/java/fun/fengwk/kkstudio/canvas/function/CanvasResourceKind.java)）与可选显式资源名：`TEXT` 以内联文本发布，其余以 Blob 发布；显式名在函数内唯一，缺省名由节点名加类型后缀推导，因此同 kind 至多一个槽位可以省略名称（其余槽位必须显式命名），否则定义构造即拒绝、插件目录构建随之失败。显式名与某个节点上推导出的名称相同时，Run 启动以 400 校验错误拒绝。
- 参数 schema 是严格 JSON Schema 子集：根必须是 object，每层 object 都显式 `additionalProperties: false`；关键字支持 `type/description/properties/required/additionalProperties/enum/default/minimum/maximum/items/minItems/maxItems`，类型支持 `object|string|integer|number|boolean|array|resourceReference`；嵌套深度上限 8，array 必须声明 `items` 且 `maxItems <= 32`。
- 参数与 schema 都用 [`CanvasJson`](../../apps/canvas/spi/src/main/java/fun/fengwk/kkstudio/canvas/function/CanvasJson.java) 表示：严格解析（拒绝重复键、尾随内容与超限嵌套），对象保留插入顺序。`write()` 是持久化与 API 的唯一文本：压缩空白、保留该顺序、数值去尾零。JSON 语义相等的值 `equals` 相等，但键顺序不同时文本不一定相同。命令与目录指纹使用 `writeCanonical()`，递归按对象键字典序写出、保留数组顺序，因此对象键序不改变幂等身份。`MAX_LENGTH` 同时约束输入与写出文本。

Run 启动时冻结的事实写在 [`CanvasFunctionFrozenRun`](../../apps/canvas/spi/src/main/java/fun/fengwk/kkstudio/canvas/function/CanvasFunctionFrozenRun.java)：canvas/node 身份、保存完整函数定义的 [`CanvasFunctionBinding`](../../apps/canvas/spi/src/main/java/fun/fengwk/kkstudio/canvas/function/CanvasFunctionBinding.java)、args、引用 manifest、按槽位预分配的 [`CanvasFunctionFrozenOutput`](../../apps/canvas/spi/src/main/java/fun/fengwk/kkstudio/canvas/function/CanvasFunctionFrozenOutput.java)、[`CanvasFunctionSubmitState`](../../apps/canvas/spi/src/main/java/fun/fengwk/kkstudio/canvas/function/CanvasFunctionSubmitState.java)、stage 与 adapter state。[`CanvasFunctionFrozenReference`](../../apps/canvas/spi/src/main/java/fun/fengwk/kkstudio/canvas/function/CanvasFunctionFrozenReference.java) 保存启动瞬间的 source node、resource、blob 身份与权威媒体事实，图中的引用关系或源资源之后的变化不会改写它们。

Adapter 两阶段执行：`submit` 提交外部异步任务并返回初始状态；`execute` 查询并按计划顺序物化输出、返回 `run.outputResourceIds()`。[`CanvasFunctionExecutionContext`](../../apps/canvas/spi/src/main/java/fun/fengwk/kkstudio/canvas/function/CanvasFunctionExecutionContext.java) 只给最小能力：`checkpoint(stage, adapterState)`、`isRunning()`、只读冻结原件的 `openOriginal`，以及只接受计划内槽位的 `materializeOutput`（媒体 Blob）与 `materializeTextOutput`（内联文本）；槽位身份或类型与冻结计划不一致时立即拒绝。`openOriginal` 返回的 [`CanvasFunctionResourceStream`](../../apps/canvas/spi/src/main/java/fun/fengwk/kkstudio/canvas/function/CanvasFunctionResourceStream.java) 在打开时冻结读取预算（`blobReadBudgetMillis`），长度与冻结事实不一致即拒绝；adapter 读完前关闭时中止连接而不是排空剩余响应体。`checkpoint` 只用于需要跨进程恢复外部任务身份或已完成外部产物的 adapter（ComfyUI/H3、OpenCLI 付费任务与引用上传）；本地确定且可重复执行的内置 fake 与 Media 插件的 `image.crop` 不写 checkpoint，提交事实由 Runtime 的 `SUBMITTING`/`SUBMITTED` 两阶段状态表达。外部结果无法确认时抛 [`CanvasFunctionUnknownException`](../../apps/canvas/spi/src/main/java/fun/fengwk/kkstudio/canvas/function/CanvasFunctionUnknownException.java)，Run 转入人工决议而不是重试提交。adapter 看不到数据库、对象 key 或 pin 表。

### 目录冻结与插件投影

插件在 `PluginInstance.contributions(CanvasFunctionAdapter.class)` 交出自己冻结的 adapter 列表；Canvas 把内置 adapter 与全部插件贡献交给 [`CanvasFunctionCatalog.from(...)`](../../apps/canvas/spi/src/main/java/fun/fengwk/kkstudio/canvas/function/CanvasFunctionCatalog.java) 冻结成唯一目录：每个 adapter 的 `enabled()`、`unavailableReason()`、`functions()` 各读取一次；adapter 未声明函数、function name 重复即失败，集合按字典序排列；enabled adapter 不得声明 unavailable reason，disabled adapter 必须有非空原因。每次快照构建只做一次这次校验与读取，租用快照的执行路径只读已冻结目录，不重复读取 adapter 定义。每项目录暴露版本身份 `definitionFingerprint`：按固定字段顺序对完整定义（name、description、argsSchema、outputs、referencePolicy）取 64 字符小写 SHA-256 十六进制摘要；对象键与引用策略的集合按规范顺序处理，数组和输出槽位的顺序参与摘要。

[`PluginCanvasFunctionCatalog`](../../apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/infra/platform/PluginCanvasFunctionCatalog.java) 是这次冻结的完整视图：目录本身加上按 adapter 身份记录的插件归属。它由 Web 组合根作为产品目录投影注入 `PluginCatalogRuntime`，因此新快照构建期目录校验失败时整份候选被拒绝、候选实例全部关闭、旧快照继续服务；校验成功后视图随快照一起发布，并按快照租用引用计数存活，在途 Run 不会看到已关闭的 adapter。

管理面不需要解释 Canvas 类型：平台把「快照 + 已配置插件」交给注册为 `PluginFunctionNamesProjection` 的投影，Canvas 从已冻结视图按 adapter 归属返回函数名，因此插件详情里的 `canvasFunctionNames` 来自该用户已租用的目录视图。

`GET /api/canvas/functions` 与 Function Run 启动使用已认证用户的插件目录。接受事务先锁定账号、成员资格与 Canvas 放置，再把发起用户写入 `canvas_function_run.actor_user_id`，并在冻结计划中记录该放置的 `spaceId`、插件 ID、配置修订及普通配置指纹，不保存凭据。后台执行和恢复按持久化的 `(actor_user_id, plugin_id)` 租用插件；取消钩子使用同一绑定。内置函数也需要 Actor，仅不需要插件实例。

## Function Run

Canvas 负责 Run 的状态、调度、资源保护与人工决议；能力契约见上一节。

### 状态与资源保护

[`CanvasFunctionRun`](../../apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/CanvasFunctionRun.java) 只描述业务状态：`READY` / `RUNNING` 可被调度，`SUCCEEDED` / `CANCELLED` / `FAILED` / `UNKNOWN` 退出自动调度；`FAILED` 与 `UNKNOWN` 必须带 `error`，`SUCCEEDED` 不得带。`canvas_function_run` 以 `node_id` 为主键，每个 Function 节点只有一行当前/最后一次 Run；何时可领取、谁持有执行租约由共享的 [Durable Work](work.md) 中 `CANVAS_RUN` 行管理。

[`CanvasFunctionResourcePin`](../../apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/CanvasFunctionResourcePin.java) 保护 Run 用到的资源：`INPUT` 保护启动时冻结的引用资源，`OUTPUT` 在目标资源物化时写入；pin 按 `(canvasId, nodeId, requestId)` 整体释放，只保护无 owner 资源不被回收，绝不参与 `storage_blob.ref_count`。

### 启动

[`CanvasFunctionRunTransactions.start`](../../apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/infra/function/CanvasFunctionRunTransactions.java) 先锁定使用资格，再按 document → node → run 加锁：

```text
同 Actor、同 requestId（canonical lowercase UUID）：返回既有 Run（精确重放优先于版本与目录校验）
现有 Run 为 READY/RUNNING 或待核实的 UNKNOWN 且 requestId 不同：conflict
租用目录 -> 按名找函数（已移除即 conflict）-> 比较完整定义指纹与 expectedVersion
-> 严格解码 args -> 冻结引用 manifest（节点存在、index 在范围内且是 blob）与媒体事实
-> 按输出计划预分配 resource id（显式名与推导名在节点名上撞名即 400），构造 submitState=PENDING 的冻结计划 -> adapter.preflight
-> 释放上一个 Run 的 pin -> 写入 READY Run（同事务请求 Work）-> 写 INPUT pin -> revision + 1
```

客户端必须回传它从目录读到的定义指纹；函数被移除或同名函数换了定义只会得到 conflict，既不自动重试，也不退回当前同名定义。目录租用保持到事务 `afterCompletion`。冻结计划保存完整函数定义与本次 Run 的输入；源节点后续的资源变更不会影响已冻结的输入。

### 授权撤销

Run 的直接撤销依赖是接受时冻结的 Actor 与 `spaceId` 对应的成员资格，而不是当前目录放置或画布中配置的可选 Agent、Environment。平台对仍活跃的已接受插件提示任务另做精确关联：提示任务冻结 `(nodeId, requestId)`；只有该任务的授权依赖命中撤销事件时，才将其对应的同一请求 Run 纳入撤销。换过 request 的 Run、已完成提示的历史和没有已接受提示任务的 Run 不会因该关联命中。

Revocation 事务批量锁定候选 document、node 与 Run，复核当前仍为 READY/RUNNING/UNKNOWN 且 `requestId` 精确相等，并在写入提示任务派生的 Stop 意图前重新读取活跃提示依赖；随后与 Harness 根停止一起提交。尚未开始外部提交的 Run 可按既有撤销路径失败并释放资源；提交已开始或状态结果不明的 Run 保持既有 `UNKNOWN` 核查语义及所需 pin，不代表外部任务已确认退出，也不改变 UNKNOWN 的收敛规则。

### 领取、执行与终态

[`CanvasFunctionWorkStore.claimNext`](../../apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/infra/postgresql/CanvasFunctionWorkStore.java) 从 `durable_work` 以 `SKIP LOCKED` 领取一条到期 Work，再在单次启动的短事务中按 Run → Work 顺序锁行，确认同一 lease token 在数据库时间下仍有效，才把 Run 推进为 `RUNNING` 并递增 attempt；失权立即返回无任务，终态、`UNKNOWN` 或已删除的 Run 则清理 Work 后继续扫描。执行中的持有者写入都在 SQL 里要求同一 `request_id`、`status='RUNNING'`，且同一 lease token 在数据库时钟下仍持有租约；token 过期或被接管时写入影响 0 行，旧 worker 的回调只能变成 no-op 或静默退出。

[`CanvasFunctionRuntimeConfiguration`](../../apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/infra/function/CanvasFunctionRuntimeConfiguration.java) 直接装配 [`BoundedWorkDispatcher`](../../work/src/main/java/fun/fengwk/kkstudio/work/BoundedWorkDispatcher.java)，由周期 poll 驱动；`durable_work` 通道上的 `CANVAS_RUN` 提示只降低延迟，正确性来自 poll 与租约。没有第二层内存队列，本地容量满时把 Run 还回并推迟。

[`CanvasFunctionWorker.run`](../../apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/infra/function/CanvasFunctionWorker.java) 执行两阶段协议：

1. 从 state 解码冻结计划，不查询当前目录；
2. `submitState == SUBMITTING` 说明提交意图已持久化但进程崩溃，结果不明，转 `UNKNOWN` 并保留 pin 与目标资源，绝不重新提交；
3. 租用持久化 Actor 的原插件配置代次：尚未提交的 Run 还要求完整定义一致；已提交的 Run 若原实例配置不可用，转为 `UNKNOWN` 等待核查；先持久化 `SUBMITTING`，再调用 adapter `submit`，确认后持久化 `SUBMITTED`。在提交确认窗口内，适配器只有明确确认外部任务未创建才可抛出 `CanvasFunctionNotSubmittedException`，由 Runtime 按租约围栏写入 `FAILED`；其他业务异常收敛为 `UNKNOWN`，保留 pin 与目标资源，防止结果不明的调用退回自动重试；
4. 调用 `execute` 查询并物化预分配槽位，返回值必须恰好是冻结的目标 id，然后 `completeSuccess`。

heartbeat 按固定间隔复核 Actor 资格并续租；失权或续租失败即停止后续写入。尚未进入 `SUBMITTING` 或已完成 `SUBMITTED` 确认后，普通异常使 Run 进入 `FAILED`，`CanvasFunctionUnknownException` 使 Run 进入 `UNKNOWN`；终态写回遇到租约失权时作为 no-op 静默退出。外部计算（HTTP、轮询、媒体处理）永远在数据库事务之外。

- **成功**要求输出计划的每个槽位都已物化且与槽位一一对应：媒体槽位是同画布、无 owner、有 blob 且 MIME 与 kind 匹配的资源，`TEXT` 槽位只有文本；随后整组替换节点当前资源，Run 置为 `SUCCEEDED` 并释放 pin。绝不发布半成品数组。
- **失败与取消**先写终态，再释放 pin，最后丢弃无 owner 的计划输出；用户取消要求当前 Actor 仍可访问 Canvas，不需要租约。提交意图已落库但还未确认时，取消转为 `UNKNOWN`，不释放核查所需的 pin。
- **人工核查**要求填写核查说明。原 Actor 仍有 Canvas 访问资格时，仅原 Actor 可提交核查。原 Actor 被移出空间或账号停用时，所在空间仍有编辑资格的成员可标记 `FAILED` 或放弃本次运行（`CANCELLED`）。两种终态均释放该 Run 的 pin、清理未挂接的计划输出、保留节点已有资源，并解除该 Run 对节点修改、节点删除与画布删除的阻塞。核查入口不依赖核查者的函数目录。
- **查询原任务**（`RESUME`）仅供仍有资格且 Run 未被撤权停止的原 Actor 使用：保留 adapter checkpoint，以 `SUBMITTED` 返回 `READY`，只查询原任务、不重新提交。暂时无法确认时可再次进入 `UNKNOWN`。原 Actor 取消或核查为 `CANCELLED` 时可在事务提交后 best-effort 调用 adapter 的 `cancel`；其他成员放弃等待不调用原 Actor 的插件，也不代表外部任务已取消。[`CanvasFunctionService`](../../apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/infra/function/CanvasFunctionService.java) 在核查事务提交后记录 Run 标识、原 Actor、核查人和核查决定，不在审计日志写入核查说明。

同一槽位重复物化返回既有 Resource 行，不新增行、不重复 pin，因此部分物化后崩溃的 Run 恢复后只补齐缺失槽位。

### 撤权

Run 以 Actor 的账号状态和 Canvas 所在空间的成员资格准入，不依赖共享 Agent 或 Environment。成员移除与账号停用在撤权事务内停止受影响的 Run、删除 `CANVAS_RUN` Work 并推进 revision。未写入提交意图的 Run 明确失败；可能已经提交的 Run 保留 `UNKNOWN` 和 pin 供核查。重新授权也不能恢复已撤权的 Run；`UNKNOWN` 可以核查后标记失败或取消，不能恢复调度。

提交意图、检查点及最终交付在写入事务中锁定资格。调度器和 Worker 以持久化状态及租约为准；通知和重连复核只加速失效。租约失效不保证已经发出的外部请求物理取消。系统停止不冒充原 Actor，也不调用其插件取消钩子。

## 宿主适配

依赖平台能力的适配集中在 [`platform`](../../apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/infra/platform/) 包，由 [`CanvasPlatformAutoConfiguration`](../../apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/infra/platform/CanvasPlatformAutoConfiguration.java) 与 Canvas 运行时分开装配，因此 Canvas 模块测试可以只加载运行时本身：

- [`PluginCanvasFunctionCatalogSource`](../../apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/infra/platform/PluginCanvasFunctionCatalogSource.java) 是 Canvas Function 目录的唯一生产实现：每次租用当前插件快照，并读取其中已冻结的 [`PluginCanvasFunctionCatalog`](../../apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/infra/platform/PluginCanvasFunctionCatalog.java) 目录；租用期间 adapter 只随快照一起退役。它的嵌套 `Lease` 就是执行路径的资源约定：`catalog` 读取冻结目录，`require(binding)` 要求定义及插件配置绑定完全一致，`close` 幂等释放快照租用。Web 组合根以插件运行时构造它。
- 同一个冻结视图也服务管理面：Web 把 `PluginCanvasFunctionCatalog::functionNames` 注册为平台的 `PluginFunctionNamesProjection`，插件详情只从目录投影名称。
- [`PlatformCanvasFunctionBlobAccess`](../../apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/infra/platform/PlatformCanvasFunctionBlobAccess.java) 提供媒体事实、原件流与短期 URL。
- [`CanvasBlobResourceMaterializer`](../../apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/infra/platform/CanvasBlobResourceMaterializer.java) 物化输出：媒体写入全局 Blob，TEXT 内联在 Resource 行。媒体 `stage` 前后各一个短事务，按 document → run 加锁并复验当前 RUNNING owner 与数据库时钟下的租约；读流与对象存储暂存不持有数据库锁；后置事务插入无 owner Resource、写 OUTPUT pin 并转移上传引用。Worker 通过可选 provider 获取该具体组件，创建 Function 执行上下文时要求它存在。Resource 删除时经 [`CanvasBlobReleaser`](../../apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/infra/platform/CanvasBlobReleaser.java) 在同一事务释放 Blob 引用。媒体探针与预览属于平台存储（见 [Platform](platform.md#storageblob-与-resource)）。

媒体暂存后的竞争或事务失败会尽力释放未消费 upload；清理失败记录 upload ID 与异常类型，
不覆盖原结果，最终由上传过期清理兜底。

内置 adapter 只保留测试与 E2E 栈使用的 fake（[`FakeCanvasFunctionConfiguration`](../../apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/infra/function/fake/FakeCanvasFunctionConfiguration.java)，`KK_STUDIO_CANVAS_FUNCTION_FAKE_ENABLED=true` 才注册），它与插件贡献一样在快照构建期并入同一目录且不归属任何插件；`image.crop` 由 Media 插件提供，ComfyUI/H3 与 OpenCLI 函数由各自的构建期插件提供。

## HTTP 边界

[`canvas.http`](../../apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/http/) 是 Canvas 的 HTTP 适配层，由
[`CanvasHttpAutoConfiguration`](../../apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/http/CanvasHttpAutoConfiguration.java)
自动配置扫描并注册到宿主 MVC，因此宿主不需要知道具体控制器类型：

- [`CanvasController`](../../apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/http/CanvasController.java)：按 ID 读取画布快照与提交 typed command 批；接受时返回 patch，语义组前置条件过期返回 409 与受影响对象及服务端权威值。
- [`CanvasFunctionController`](../../apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/http/CanvasFunctionController.java)：`/api/canvas/functions` 目录与 `/api/canvas/canvases/{canvasId}/nodes/{nodeId}/function-run` 的启动、查询、取消与 UNKNOWN 决议。
- [`CanvasResourceController`](../../apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/http/CanvasResourceController.java)：资源下载与预览 URL 直读，从不返回 bucket 或对象 key。

控制器只声明路由与类型，直接返回资源：启动 Function run 202，其余 200；路径与查询参数使用 `UUID`，
Function run 的 `requestId` 在 runtime 入口统一校验为 canonical lowercase UUID。请求体的必填、未知字段、标量强转与其它
canonical UUID 由宿主的严格 HTTP mapper 统一校验，客户端输入错误在产生处抛
`DomainException`（见 [Web 的 JSON 与错误边界](web.md#json错误与信任边界)）。

读模型的固定取值是 wire 枚举：资源与 Function 输出的 `kind`（`IMAGE` / `VIDEO` / `AUDIO` / `TEXT`）、Function run 的
`status`、UNKNOWN 决议与画布冲突的 `target` / `group`。时间字段是 epoch 毫秒的 `Instant`（`createdAt`、`updatedAt`、
预签名 `expiresAt`）；`revision` 等 64 位整数（非负）在请求与响应中都是规范十进制字符串。Function 的
`args` 与 `argsSchema` 在 HTTP 上是 JSON 节点。资源按内容形态是 sealed 联合：`TEXT` 只带 `textContent`，
`BLOB` 只带 `blobId` 与服务端媒体事实。Canvas 的多形态 DTO（命令、资源槽位、快照资源、节点/分组 patch 与冲突载荷）统一用
`type` 判别；资源自身的 `kind` 是内容品类，不是判别属性。

## 部署参数

[`CanvasFunctionRuntimeProperties`](../../apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/infra/function/CanvasFunctionRuntimeProperties.java) 的前缀是 `kk-studio.canvas.function.runtime`：

```text
workerConcurrency       = 2        maxDispatchTasks        = 2
leaseDurationMillis     = 30000    heartbeatIntervalMillis = 10000
pollIntervalMillis      = 1000     rejectionDelayMillis    = 1000
blobReadBudgetMillis    = 300000
```

校验要求 `1 <= maxDispatchTasks <= workerConcurrency`、时间参数为正，且 heartbeat 间隔小于租约时长。adapter 的 `submit`/`execute` 在固定并发 worker 上同步执行，外部等待会占用 worker 槽位，续租由独立 heartbeat scheduler 维持。

`blobReadBudgetMillis` 是 adapter 打开冻结原件的读取总预算（S3 握手与响应体消费合计），默认 5 分钟，与平台受管资源下载的读取预算同量级；在 `openOriginal` 调用时冻结成一个绝对截止点；到点或读取线程被取消时中断阻塞中的读取并中止连接，以可区分的读取超时/取消失败结束，不排空剩余响应体。adapter 读完前放弃并关闭流时同样中止连接，因此停滞的读取不会永久占用 worker 槽位。

## 不变量

- `revision` 只在产生变化的命令批或 Run 状态前进时 +1；冲突或非法命令整批不写入。
- 所有写入按 document → node → run 加锁；跨 Run、节点、画布的操作在一个事务里完成，revision、pin、Resource 不出现部分提交。
- READY/RUNNING 与待核实的 UNKNOWN 不允许被第二个 requestId 覆盖；SUCCEEDED/CANCELLED/FAILED 可以被新 requestId 取代。
- 迟到回调只能收敛为 no-op；丢通知、listener 重连、进程重启都由 poll 加租约过期恢复。

## 从哪里改

- 领域与命令：[`CanvasCommandPlanner.java`](../../apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/CanvasCommandPlanner.java) 与同包的领域值。
- HTTP 边界：[`http`](../../apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/http/) 包只做适配，新增或修改端点先改领域服务，再同步控制器与其 standalone MockMvc 测试。
- SQL：先看 [`V1__schema.sql`](../../schema/src/main/resources/db/migration/V1__schema.sql) 的 canvas 段与 [Schema](schema.md) 的重建规则，再改 [`postgresql`](../../apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/infra/postgresql/) 下对应的 JdbcStore 与集成测试。
- Function 运行时：[`function`](../../apps/canvas/runtime/src/main/java/fun/fengwk/kkstudio/canvas/infra/function/) 目录下的 dispatcher、worker、transactions、codec 是一个整体，改所有权语义时同步检查 `CanvasFunctionRunJdbcStore` 的租约围栏与锁序。
- 新增能力：在插件模块实现 `CanvasFunctionAdapter`，由平台发布到插件快照。

测试入口：HTTP 边界由 [`CanvasControllerTest.java`](../../web/src/test/java/fun/fengwk/kkstudio/web/canvas/CanvasControllerTest.java)、[`CanvasFunctionControllerTest.java`](../../web/src/test/java/fun/fengwk/kkstudio/web/canvas/CanvasFunctionControllerTest.java)、[`CanvasResourceControllerTest.java`](../../web/src/test/java/fun/fengwk/kkstudio/web/canvas/CanvasResourceControllerTest.java) 在 standalone MockMvc 上覆盖，[`CanvasFunctionWireContractTest.java`](../../apps/canvas/runtime/src/test/java/fun/fengwk/kkstudio/canvas/http/CanvasFunctionWireContractTest.java) 锁定版本与请求体的 wire golden（前端测试共用同一份资源）；[`CanvasCommandPlannerTest.java`](../../apps/canvas/runtime/src/test/java/fun/fengwk/kkstudio/canvas/CanvasCommandPlannerTest.java) 与同包规划测试覆盖前置条件与冲突判定；[`CanvasFunctionStartTest.java`](../../apps/canvas/runtime/src/test/java/fun/fengwk/kkstudio/canvas/infra/function/CanvasFunctionStartTest.java)、[`CanvasFunctionSubmitRecoveryTest.java`](../../apps/canvas/runtime/src/test/java/fun/fengwk/kkstudio/canvas/infra/function/CanvasFunctionSubmitRecoveryTest.java)、[`CanvasFunctionTerminalWritebackTest.java`](../../apps/canvas/runtime/src/test/java/fun/fengwk/kkstudio/canvas/infra/function/CanvasFunctionTerminalWritebackTest.java) 与 [`CanvasFunctionOutputPublishingTest.java`](../../apps/canvas/runtime/src/test/java/fun/fengwk/kkstudio/canvas/infra/function/CanvasFunctionOutputPublishingTest.java) 在真实库上按不变量验证启动、两阶段提交与恢复、终态围栏和输出发布，共享夹具集中在 [`CanvasFunctionRuntimeTestSupport.java`](../../apps/canvas/runtime/src/test/java/fun/fengwk/kkstudio/canvas/infra/function/CanvasFunctionRuntimeTestSupport.java)；[`CanvasFunctionWorkStoreIntegrationTest.java`](../../apps/canvas/runtime/src/test/java/fun/fengwk/kkstudio/canvas/infra/postgresql/CanvasFunctionWorkStoreIntegrationTest.java) 验证多实例领取、租约恢复与围栏；[`CanvasBlobResourceMaterializerIntegrationTest.java`](../../apps/canvas/runtime/src/test/java/fun/fengwk/kkstudio/canvas/infra/platform/CanvasBlobResourceMaterializerIntegrationTest.java) 在平台测试宿主（`platform-runtime` test-jar）上验证输出物化与 Blob 引用转移。数据库测试需要 Docker（或本地 PostgreSQL），不可用即失败；revision 通知 Hub 的注册竞态、resync 与退订语义由 [`CanvasVersionNotificationsTest.java`](../../apps/canvas/runtime/src/test/java/fun/fengwk/kkstudio/canvas/notification/CanvasVersionNotificationsTest.java) 覆盖，通道上的真实 `pg_notify` 投递由 [`CanvasRevisionNotificationIntegrationTest.java`](../../apps/canvas/runtime/src/test/java/fun/fengwk/kkstudio/canvas/infra/postgresql/CanvasRevisionNotificationIntegrationTest.java) 覆盖。

---

上级：[系统设计](../system-design.md)。相关文档：[Platform Plugin API](platform-plugin-api.md)、[Platform](platform.md)、[Durable Work](work.md)、[Schema](schema.md)、[Web](web.md)。
