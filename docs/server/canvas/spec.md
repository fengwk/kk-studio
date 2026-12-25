# Canvas 规格契约

画布有三种不同的并发检查。**编辑节点**按命令核对要修改的字段；**删除整张画布**核对文档版本 `revision`；**启动函数**用 `expectedVersion` 核对函数定义的指纹。函数运行的请求 ID 与命令批的幂等键也分开管理。

## 命令与冲突枚举

命令批在同一事务中处理。校验空间可写并锁定画布后，用幂等键和请求指纹判断是否重放；同键不同请求返回 409。新请求中有命令冲突时，整批都不生效。

- **11 种画布命令**（协议字段 `type`）：
  - **节点命令（7）**：`CREATE_NODE`、`RENAME_NODE`、`SET_NODE_RESOURCES`（输入变体 `Keep` / `Text` / `Blob`）、`SET_NODE_FUNCTION`、`SET_NODE_GROUP`、`DELETE_NODE`、`UPDATE_NODE_TRANSFORM`（`expectedTransform` 为空按服务端顺序覆盖，非空作重连基线）。
  - **分组命令（4）**：`CREATE_GROUP`、`RENAME_GROUP`、`UPDATE_GROUP_TRANSFORM`、`DELETE_GROUP`（以对称差校验 `expectedMemberNodeIds`）。
- **6 种规划冲突**（409 `CANVAS_COMMAND_CONFLICT`）：
  - `TargetMissing(NODE|GROUP)`、`TargetPresent(NODE|GROUP)`、`StaleNode(NAME|RESOURCES|FUNCTION|MEMBERSHIP|LAYOUT)`、`StaleGroup`、`NodeRunning`（Run 处于 `READY` / `RUNNING` / `UNKNOWN` 时禁止改资源、改函数或删节点）、`NodeReferenced`。

## 资源引用、删除和版本通知

- **节点命名规范**：画布内按 NFKC + 去首尾空格 + 小写唯一（保留展示大小写）。
- **引用语法**：`{"type":"resource","nodeId":"<uuid>","index":0}`。
- **深删锁序与错误**：先锁文档核对 `revision`（不符返回 **409 `version_conflict`**），再按 `document → node → run → work → blob` 顺序加锁；`blob` 一次锁定画布资源引用的全部 Blob。存在未结算运行（`READY` / `RUNNING` / `UNKNOWN`）返回 **409 `EXECUTION_NOT_SETTLED`**，全部 `canvas_*` 外键为 `ON DELETE RESTRICT`。
- **Revision 通知通道**：独占 PostgreSQL 通道 `CHANNEL = "canvas_revision"`，载荷格式 `canvasId:revision`。

## 运行授权与撤权

- **撤权顺序**：源事务提交后，Canvas 撤权处理以 `@Order(30)` 入本机队列，于专用线程的短事务中执行。同一事件的 Canvas 处理先于 Harness（`@Order(40)`），此时从活动执行根取出的 Prompt 任务线程 ID 仍可匹配所选空间内的活动运行；源事务不等待处理结果。
- **账号授权代次**：首次启动或替换已结束的运行（Run）时，在持有账号及画布放置授权锁的启动事务中读取 `coalesce(pg_sequence_last_value('studio_authorization_epoch'), 0)`，不调用 `nextval`。同一 `requestId` 重放和后续状态迁移保留原值。
- **账号停用复核**：监听器先共享锁定事件账号，再按 `document → node → run` 加锁并核对当前请求。直接与 Prompt 衍生目标都只有在该账号仍停用，或账号最新停用代次严格大于 Run 的 `actor_authorization_epoch` 时才停止。Worker 在执行和写回时复核发起账号，不依赖通知到达。

## Function SPI 与目录限额

- **Args Schema 约束**：根类型必须为 `object` 且 `additionalProperties: false`，支持 7 种类型（含 `resourceReference`），嵌套深度 ≤ **8**，数组 `maxItems` ≤ **32**。
- **输出槽位约束**：每项 Function 声明 **1..8** 个输出槽位（`TEXT` / `IMAGE` / `VIDEO` / `AUDIO`），同类型至多 1 个匿名槽位。
- **规范化指纹**：每个函数定义按键名字典序递归规范化 JSON，再计算 SHA-256，得到 64 个小写十六进制字符的 `definitionFingerprint`；启动 Run 时核对 `expectedVersion` 等于该指纹。
- **测试 Fake 开关**：设置 `KK_STUDIO_CANVAS_FUNCTION_FAKE_ENABLED=true` 时注册内置测试函数 `fake-image` 与 `fake-report`。
- **人工核查审计**：`resolve` 运行日志仅审计元信息、不打印操作人填写的说明文本；`FAILED` 与 `CANCELLED` 决议的校验后说明写入 `canvas_function_run.error`，`RESUME` 清空 `error`。

## HTTP 路由与运行参数

| 路由（前缀 `/api/canvas`） | 方法与语义 |
| --- | --- |
| `/canvases/{canvasId}` | `GET` 一致性快照（200） |
| `/canvases/{canvasId}/commands` | `POST` 提交原子命令批（200 `CanvasPatchDTO` / 409 冲突或幂等冲突） |
| `/functions` | `GET` 当前用户可见函数目录（200） |
| `/canvases/{canvasId}/nodes/{nodeId}/function-run` | `POST` 启动运行（202）；`GET` 查询当前或最后一次运行（200） |
| `/canvases/{canvasId}/nodes/{nodeId}/function-run/cancel` | `POST` 请求取消在途运行（200） |
| `/canvases/{canvasId}/nodes/{nodeId}/function-run/resolve` | `POST` 人工核查 `UNKNOWN` 运行（`RESUME` / `FAILED` / `CANCELLED`，200） |
| `/canvases/{canvasId}/blobs/{blobId}/download-url` | `POST` 校验资源归属和画布持有关系后签发带校验 `downloadName` 的短期下载 URL（200） |
| `/canvases/{canvasId}/blobs/{blobId}/preview-url` | `POST` 校验资源归属和画布持有关系后签发只读预览 URL（200） |

**默认运行参数**（配置前缀 `kk-studio.canvas.function.runtime`）：

| 参数 | 默认值 | 说明 |
| --- | --- | --- |
| `workerConcurrency` | `2` | 并发执行线程数 |
| `maxDispatchTasks` | `2` | 单轮最大分发数 |
| `leaseDurationMillis` | `30000` | 任务租约时长（毫秒） |
| `heartbeatIntervalMillis` | `10000` | 租约续期心跳间隔（毫秒） |
| `pollIntervalMillis` | `1000` | 队列轮询间隔（毫秒） |
| `rejectionDelayMillis` | `1000` | 满载退避延迟（毫秒） |
| `blobReadBudgetMillis` | `300000` | 输入资源流读取预算（毫秒） |

## 持久化表字段结构（7 表）

Canvas 独占 PostgreSQL 中的 **7 张业务表**（定义在 [`V1__schema.sql`](../../../server/schema/src/main/resources/db/migration/V1__schema.sql)，列清单受 `check.mjs` 自动核对）。

### `canvas_document`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `id` | `uuid` | PK，`NOT NULL` | Canvas 全局唯一 UUID（服务端生成） |
| `title` | `varchar(256)` | `NOT NULL` | 画布标题（非空白，最多 256 字符） |
| `version` | `bigint` | `NOT NULL`，默认 `0` | graph 同步位置：发生实际变更的命令批或 Function Run 状态前进时恰好 +1；无变化的命令批不推进 |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 创建时间（毫秒精度） |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 最后更新时间（毫秒精度），应用侧维护 |

### `canvas_group`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `id` | `uuid` | PK，`NOT NULL` | Group 全局唯一 UUID（客户端生成） |
| `canvas_id` | `uuid` | `NOT NULL`，FK `canvas_document` | 所属 Canvas（RESTRICT） |
| `title` | `varchar(256)` | `NOT NULL` | 规范化标题（非空白，<= 256 字符） |
| `x` | `double precision` | `NOT NULL` | world 坐标 x（有限数） |
| `y` | `double precision` | `NOT NULL` | world 坐标 y（有限数） |
| `width` | `double precision` | `NOT NULL` | 正宽度（有限数） |
| `height` | `double precision` | `NOT NULL` | 正高度（有限数） |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 创建时间（毫秒精度） |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 最后更新时间（毫秒精度），应用侧维护 |

### `canvas_node`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `id` | `uuid` | PK，`NOT NULL` | Node 全局唯一 UUID（客户端生成） |
| `canvas_id` | `uuid` | `NOT NULL`，FK `canvas_document` | 所属 Canvas（RESTRICT） |
| `name` | `varchar(256)` | `NOT NULL` | 展示名（非空白且无环绕空白；控制字符由应用校验） |
| `name_key` | `text` | 生成列（NFKC 小写去空白） | 唯一性键：lower(btrim(normalize(name, NFKC))) |
| `x` | `double precision` | `NOT NULL` | world 坐标 x（有限数） |
| `y` | `double precision` | `NOT NULL` | world 坐标 y（有限数） |
| `width` | `double precision` | `NOT NULL` | 正宽度（有限数） |
| `height` | `double precision` | `NOT NULL` | 正高度（有限数） |
| `group_id` | `uuid` | 可空，复合 FK 同画布分组 | 所属 Group（可空，必须与节点同 Canvas） |
| `function` | `jsonb` | 可空，受 `ck_canvas_node_function` 约束 | Function 配置 {name,args}（可空；严格插件 schema 与资源引用由应用校验） |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 创建时间（毫秒精度） |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 最后更新时间（毫秒精度），应用侧维护 |

### `canvas_resource`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `id` | `uuid` | PK，`NOT NULL` | Resource 全局唯一 UUID（服务端生成） |
| `canvas_id` | `uuid` | `NOT NULL`，FK `canvas_document` | 所属 Canvas（RESTRICT） |
| `owner_node_id` | `uuid` | 可空，复合 FK 同画布节点 | 所属节点；与 resource_index 同存同缺，无 owner 的资源只可由 Function pin 保活 |
| `resource_index` | `integer` | 可空 | 节点内从 0 递增的资源序号；与 owner_node_id 同存同缺 |
| `name` | `varchar(512)` | `NOT NULL` | 资源显示名（非空白，<= 512 字符） |
| `blob_id` | `uuid` | 可空，FK `storage_blob` | 全局 Storage blob 引用（TEXT 资源为 null；RESTRICT，引用计数由全局存储管理） |
| `text_content` | `text` | 可空 | TEXT 资源的内联内容（blob 资源为 null），与 blob_id 恰好互斥 |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 创建时间（毫秒精度） |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 最后更新时间（毫秒精度），应用侧维护 |

### `canvas_function_run`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `node_id` | `uuid` | PK，FK `canvas_node` | Function 节点（一个节点同时至多一个 Run 行） |
| `request_id` | `uuid` | `NOT NULL` | 无外键：客户端生成的 Run 请求 UUID，无独立请求表，作为幂等键 |
| `space_id` | `uuid` | `NOT NULL` | 无外键：空间由应用存储，启动时经空间 SPI 校验并冻结授权空间 |
| `actor_user_id` | `uuid` | `NOT NULL`，FK `studio_user` | 运行发起账号 |
| `actor_authorization_epoch` | `bigint` | `NOT NULL`，默认 `0`，非负 | 启动时冻结的账号授权代次；相同请求重放时保持原值 |
| `status` | `varchar(16)` | `NOT NULL` | 生命周期：READY / RUNNING / SUCCEEDED / FAILED / CANCELLED / UNKNOWN |
| `attempt` | `integer` | `NOT NULL`，默认 `0` | 成功 claim 次数；首次 claim 从 0 增加为 1 |
| `state` | `jsonb` | `NOT NULL` | typed/versioned 冻结计划与 checkpoint（JSON object） |
| `error` | `text` | 可空 | 公开错误信息；失败原因形状由应用维护 |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 当前 request 创建时间（毫秒精度） |
| `updated_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 最后更新时间（毫秒精度） |

### `canvas_function_resource_pin`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `canvas_id` | `uuid` | 复合 PK | 所属 Canvas |
| `node_id` | `uuid` | 复合 PK | Function 节点 |
| `request_id` | `uuid` | 复合 PK | Run 请求 UUID |
| `role` | `varchar(16)` | 复合 PK | pin 角色：INPUT / OUTPUT |
| `resource_id` | `uuid` | 复合 PK，FK `canvas_resource` | 被 pin 的资源（必须已存在） |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 创建时间（毫秒精度） |

### `canvas_command_dedup`

| 字段 | 类型 | 约束与默认 | 说明 |
| --- | --- | --- | --- |
| `canvas_id` | `uuid` | 复合 PK，FK `canvas_document` | 所属 Canvas（RESTRICT） |
| `idempotency_key` | `uuid` | 复合 PK | 客户端整批命令的幂等 UUID |
| `request_hash` | `char(64)` | `NOT NULL` | 整批命令的 SHA-256（64 位小写十六进制） |
| `accepted_version` | `bigint` | `NOT NULL` | 首次接受时的 version 位置（非负）；重放不改变它 |
| `created_at` | `timestamptz(3)` | `NOT NULL`，默认当前时间 | 创建时间（毫秒精度） |

持久化 `state.plan` 不存储可由行上下文恢复的 `canvasId`、`spaceId`、`nodeId`、`requestId`；读取时从节点关系及运行列恢复。插件配置快照使用存储私有键 `pluginConfigVersion` 和 `pluginConfigHash`，插件 SPI 的 Java 访问器与 HTTP／实时协议保持不变。

## 测试入口

- 领域规划与契约金标准、PostgreSQL 集成测试位于 [`server/apps/canvas/runtime/src/test`](../../../server/apps/canvas/runtime/src/test/java/fun/fengwk/kkstudio/canvas)；
- HTTP MockMvc 控制器测试位于 [`server/web/src/test/java/fun/fengwk/kkstudio/web/canvas`](../../../server/web/src/test/java/fun/fengwk/kkstudio/web/canvas)。

## 参考文档

- [Schema](../schema.md)：PostgreSQL 17 唯一初始化基线、全库写权归属总账与全局建表约定
- [Common](../common.md)：领域错误模型、严格 JSON 编解码与统一输入 Schema

---

上级：[图模型与命令机制](graph-and-commands.md) · [函数运行时与调度](function-runtime.md) · [Canvas](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
