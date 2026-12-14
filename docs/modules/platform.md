# Platform 模块

`platform-runtime` 组合领域端口与外部设施，为 Web 提供 Catalog、Interaction、Storage、
Environment、Settings 和 Harness 用例。它负责跨资源事务、实时配置解析和执行网关；
执行状态机见 [Harness Runtime](harness-runtime.md)。
[ChatSpace](chat-space.md)、[Canvas](canvas.md) 与 [IDE](ide.md) 是建立在平台之上的应用，平台从不依赖它们；
平台需要应用参与的地方由平台定义 SPI、应用实现（见[命令接受、产品归属与派发](#命令接受产品归属与派发)）。
构建期 Plugin 的纯 SPI、凭据与资源端口契约独立在 [Platform Plugin API](platform-plugin-api.md)。

[`PlatformAutoConfiguration`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/PlatformAutoConfiguration.java)
扫描领域服务、仓库与设施配置。生产组合根是 [Web](web.md)。
PostgreSQL 保存业务事实，内存 registry、执行句柄和通知承担可重建的运行状态。

Environment、Settings 与 Catalog 的实体仓库直接以 `JdbcClient` 承担 SQL、行映射与 CAS，
业务服务使用具体类。

[`EnvironmentConfiguration`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/environment/EnvironmentConfiguration.java)
由上述组件扫描装配，提供默认 UTC 时钟和节点身份；它不是独立的 Boot 自动配置入口。

## Studio 账号与浏览器会话

Studio 在数据库中维护内建账号（`studio_user`）和登录会话（`login_session`），不依赖外部身份提供方。生产空库通过 `KK_STUDIO_BOOTSTRAP_ADMIN_PASSWORD` 初始化首个管理员；可用 `KK_STUDIO_BOOTSTRAP_ADMIN_USERNAME` 定制用户名，缺省为 `kkstudio`。配置非法时拒绝初始化，已有启用管理员时不会改名或重置密码；已有用户但无启用管理员时拒绝启动。账号密码长度为 8–128 个字符，测试密码 `kkstudio` 不可用于首次管理员密码。配置方式见[首次安装](../operations/deployment.md#首次安装)。

`POST /api/auth/login` 登录后设置 Cookie（HTTPS 为 `__Host-studio_session`，HTTP 为 `studio_session`；当前 scheme 对应的 Cookie 重名时拒绝认证），有效期 30 天，属性为 `HttpOnly`、`SameSite=Strict`、`Path=/`，`Secure` 随请求是否为 HTTPS。会话凭证是随机 bearer token，数据库只保存其 SHA-256 摘要；服务端每次请求检查账号启用状态与会话有效期。登出删除当前会话并清除 Cookie；改密保留当前会话、撤销该账号其他会话，管理员重置密码或停用账号会撤销其全部会话。

`StudioAccountFilter` 保护 `/api` 与 `/ws/client`；`/ide` 由独立的 [IDE 网关](ide.md)校验浏览器会话。除登录接口及 Environment 安装/卸载脚本的 GET/HEAD 外均需有效会话；写 API 与 WebSocket 握手要求精确同源，API 响应禁止缓存。`/api/users`、`/api/platform` 中的管理操作要求 ADMIN；ChatSpace 管理权限按空间 OWNER 角色判定。账号停用时，该账号启用中的 ChatSpace 定时任务一并暂停。

[`PostgresqlPersistenceConfiguration`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/persistence/PostgresqlPersistenceConfiguration.java)
提供 PostgreSQL 异常翻译器，Boot 自动配置的 `JdbcTemplate`、`NamedParameterJdbcTemplate` 和
`JdbcClient` 共用它。Harness Store 事务核心与实时管道直接使用 `JdbcTemplate`，
其余普通 SQL 使用 `JdbcClient` 命名参数与显式 `RowMapper`；异常翻译固定唯一数据库产品
`PostgreSQL`，保留 Spring 的 SQLState 分类，不在故障期间取连接读取元数据。

链路追踪采用 Spring Boot 4 官方 Micrometer Tracing（OpenTelemetry 桥接与 W3C 上下文传播）。

## 点对点中转授权

Studio 通过 `GRANT_UPDATE` / `GRANT_ACK` 管理 Daemon 的连接与流授权。连接 grant 以对端静态公钥为主体，允许建立 Noise IK 会话；stream grant 进一步按 `file`、`exec` 或 `ide-data` 及其操作/视图引用限定权限。授权更新按序应用，每项租约自 Daemon 应用时起按单调时钟有效 10 分钟；撤销或到期关闭受影响的连接或流。浏览器文件操作通过 `/ws/client` 的 `file-grant` 申请，Studio 校验操作范围并安装对应 `file` stream grant，再返回目标 Environment、Daemon 实例、公钥及可选 P2P 网络配置。Relay 与 WebRTC P2P 使用同一组授权；承载与集群转发见 [Web](web.md#点对点中转)。

## NotificationBus

Common 定义通用发布与订阅契约，Platform Runtime 提供 `PostgresNotificationBus`。通知是尽力而为的跨节点提示，不承载业务事实；订阅方通过 resync 回调重读数据库事实。发布在当前事务中登记，提交后发送，回滚不发送。重复 resync 请求会合并；连接重建或检测到通知缺口时触发订阅方 resync，但无法保证识别所有静默丢失。

实现使用两条 LISTEN 连接：高频 `harness_realtime` 与 `harness_stream_catchup` 由专用连接承载，所有其它控制类 topic 共用另一条连接。Work dispatcher 的周期 poll 保持启用，通知只降低唤醒延迟。

系统设置、Work 和 Harness 通过总线发布。系统设置 CAS 成功时在同一写事务中发布控制 topic `system_settings_changed`，payload 为写后行版本的十进制字符串（例如 `42`）。陈旧 CAS 或回滚不投递。通知及重连对账均触发权威回读，不以 payload 替换快照；写入节点提交后立即回读，不等待通知回环。

## 按用例定位源码

| 目录 | 入口与职责 |
| --- | --- |
| [catalog](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/catalog) | Provider/Model/Agent 的名称寻址与 CAS；以 record、`JdbcClient` Repository（SQL、行锁与 CAS）和 Service（校验、引用保护与 DTO 投影）为主；`catalog/model` 另含模型配置的严格 codec、组配置与其能力派生、Variant 解析 |
| [harness/model](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/model) | Provider 解析、资源物化、Model admission 与流式网关 |
| [harness/dto](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/dto) | Harness HTTP 请求/响应 DTO：turn submission/receipt 定义公开用户输入；内部 command、target 与用户消息仍用 `type` discriminator 的 sealed union；固定取值使用最终枚举，实体创建/更新时间字段为 `createdAt` / `updatedAt`，事件时刻使用各自语义化名称 |
| [harness/http](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/http) | Harness HTTP 边界：`/api/harness` 下的 turns、Thread 控制、模型请求调试与历史 Provider 请求；turn submission 必须带 `Idempotency-Key` 并返回接受回执，HTTP 参数类型化 |
| [catalog/tool](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/catalog/tool) | `RuntimeToolCatalog` 提供运行时工具目录查询 |
| [harness/tool](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/tool) | 执行网关校验冻结绑定并终态化结果 |
| [harness/tool/permission](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/tool/permission) | Tool permission 的规则模型与有序求值、Bash 静态 surface 分析，以及部署范围 permission 快照的现读端口 `ToolSettingsProvider`；只产出策略候选 |
| [harness/admission](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/admission) | Model 与 Tool 网关共用的进程内并发槽位 `ConcurrencyAdmission`：无等待队列、幂等释放，不持久化、不跨进程协调 |
| [harness/thread/command](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/thread/command) | `DatabaseAgentTurnContextResolver` 解析与模型无关的 Agent 目录快照；`DatabaseTurnResolver` 在其上规划模型、压缩与预算，不反查 Thread 归属 |
| [harness/builtin/query](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/builtin/query) | Builtin 请求体预览与结构化模型请求调试，只读复用发送路径的规划和物化 |
| [harness/builtin/realtime](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/builtin/realtime) | Builtin 流式追帧：durable 快照 + active owner attempt fence，本地优先、跨节点单次严格 envelope |
| [harness/realtime](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/realtime) | 实时事件传输：PostgreSQL 通道与订阅注册、严格帧编解码、跨节点 payload 回拉与有界缓冲 |
| [harness/notification](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/notification) | 实现公开变更订阅：四个通知 channel 协议、Thread version 的权威 cursor、payload 解析与 resync |
| [notification](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/notification) | `NotificationBus` 的 PostgreSQL 运行时实现，以及与业务无关的订阅容器、通用版本推送与失效分发基座 |
| [harness/task](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/task) | Prompt 拼接与子 Agent 分支设置 |
| [harness/read](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/read) | Session 授权 Blob 文本、本地路径路由与文本窗口 |
| [agenttask](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/agenttask) | 子代理与独立任务的票据接受、结果观察与按 Thread 停止 |
| [orchestration](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/orchestration) | 通用执行编排：命令接受、空闲分支与复制、Session 深删除；产品资源授权由 ChatSpace 接入平台的准入与放置查询 |
| [interaction](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/interaction) | 人工输入/审批与只读环境等待的统一投影、人工提交 |
| [storage](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/storage) | Temp 上传回执、正式 Blob 上传与持有、S3、媒体探针与预览、耐久对象清理 |
| [environment](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/environment) | Environment CRUD、注册令牌、路由租约与宿主信息 |
| [cluster](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/cluster) | 跨节点基础设施：`cluster_node` 注册与心跳租约、owner 路由、内部 HMAC 认证与认证的节点 Mux；有界 [`NodeRpc`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/cluster/NodeRpc.java) 用于 IDE 命令与使用证明、Environment 运行态和宿主准备、实时 payload 回拉 |
| [pluginhost](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/pluginhost) | 插件宿主：PluginProperties、安全管理面、凭据存储/刷新与资源传输实现；纯 SPI 契约在 [Platform Plugin API](platform-plugin-api.md)，与宿主包名隔离 |
| [settings](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/settings) | 全局设置、严格 codec、编辑 schema、版本快照与运行时现读的全局代理装配 |
| [configsync](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/configsync) | `ConfigSyncService` 编排六类配置的 YAML 读写、依赖闭包与导入 |
| [harness/realtime](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/realtime) | 实时订阅、PG 通知与 oversize payload 缓冲/回拉；通过 `platform.cluster` 的节点 RPC 回拉 |
| [events](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/events) | 各模块共享的进程内订阅结果 `SourceSubscribed`：订阅瞬间的 ack 游标与释放句柄；注册、投递与失效分发容器在 `platform.notification`，本包不含领域事件语义、持久化或 LISTEN |
| [i18n](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/i18n) | 请求 locale 的用户可见消息解析 `MessageService`；资源包随本模块发布，中英文缺键回退固定 |

Harness HTTP DTO 的 wire 契约由
[`HarnessHttpDtoContractTest`](../../platform/runtime/src/test/java/fun/fengwk/kkstudio/platform/harness/dto/HarnessHttpDtoContractTest.java)
锁定：turn submission 的 Start/Append 字段与 receipt、内部 sealed union 的 discriminator 与 explicit null、固定枚举、最终字段名，以及请求未知字段的 fail-closed 行为。公开用户输入使用 `/threads/{threadId}/turns`，不再通过 command-batch endpoint；该 POST 要求 `Idempotency-Key`，成功返回 200 和 `{sessionId, threadId, commandSequence, turnId}`。
HTTP 上 Entry、命令与取消输入的 `payload`、工具调用的 `result` / `error` / `approval`、
交互的 `approval`、Debug 的 `inputSchema` / `configuration`，以及 Agent/`ExecutionSelection` 的
`settings` 均为 JSON 节点，结构由 Harness 的 canonical codec 定义；模型产生的
`argumentsJson` 与 Provider 的 `requestJson` 保持字符串原文。
64 位整数（非负）在请求和响应中使用规范十进制字符串，客户端输入错误由产生处抛出
`DomainException`，Web 统一映射为 problem 响应。

## Harness 持久化与调度

Platform 将 Runtime 的 Entry、命令、Invocation 与 Work 端口适配到 PostgreSQL。
多节点 App 是对等体，通过持久化状态、行锁、租约与 NOTIFY 协调，没有跨节点共享的进程内协调器。
[`store`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/store/) 实现持久化，
[`builtin/store`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/builtin/store/) 适配 Builtin 模型私表与目录冷却事务视图，
[`dispatch`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/dispatch/) 负责领取与派发，
[`realtime`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/realtime/) 提供实时事件传输。
表结构统一由 [`V1__schema.sql`](../../schema/src/main/resources/db/migration/V1__schema.sql) 管理。

### 变更订阅

[`HarnessChangeNotifications`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/notification/HarnessChangeNotifications.java)
实现 Harness 公开契约 `harness.api.HarnessChangeSubscriptions`：Thread version、Thread 快照、执行树与待处理交互四个源。
channel 名只在
[`HarnessNotificationChannel`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/notification/HarnessNotificationChannel.java)
定义一次，写事务按它投递，订阅源按同一常量监听；组合根只按
[`HarnessNotificationBinding`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/notification/HarnessNotificationBinding.java)
的 channel 与回调订阅到 `NotificationBus`，不需要知道 payload 协议；连接生命周期与重连由总线实现管理。
Thread version 的注册与分发复用 `platform.notification` 的
[`VersionNotificationHub`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/notification/VersionNotificationHub.java)：
订阅先注册 consumer，再经 `HarnessRuntime` 的 version 窄查询给出初始 cursor；畸形 payload 与重连退化为 resync，未知 Thread
失败且不留注册。执行树与交互共用
[`HarnessInvalidationSource`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/notification/HarnessInvalidationSource.java)：
Thread 快照按 Thread ID 定点失效，执行树与交互按真实执行根定点失效；空/畸形 payload 与重连全量 resync。提示始终有损，权威事实回读数据库。

`HarnessThreadService.getTree` 在只读 Repeatable Read 事务内校验可见性、读取公开执行树并批量读取每个节点的当前 Actor；单次投影为一致的节点 DTO，含 `headEntryId`、Thread `version`、`currentActorId` 与运行状态。该只读 Actor 查询是 `/tree` HTTP 与 events 树投影共用的数据来源，不改 Harness 执行语义。

`GET /api/harness/actor-threads` 从登录 Actor 的持久回合身份索引读取 `TURN_START` 和未取消的命令，按本人最后活动时间、同时间按 Thread ID 排序，取前 50 个 USER 执行根并复核可见性。在同一个只读快照内，从可见根的当前 Entry 锚点、队列和运行事实投影状态与当前 Actor，不读取完整历史。RUNNING/WAITING/EXIT_PENDING 归为 RUNNING；否则仅当登录 Actor 在该 Thread 自己的最近一次已结束回合为失败时显示 FAILED，其余显示 COMPLETED。分支继承的回合不计入结局。

`platform.notification` 的 `SubscriptionFanOut`、`VersionNotificationHub` 与 `NotificationInvalidationHub` 只提供与业务无关的注册和
分发语义；channel、payload 与事件类型由各生产方定义，Canvas 与 Environment 的失效源也组合它们，不经过 Harness 契约。

### 事务边界与锁序

[`PostgresqlHarnessStore`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/store/PostgresqlHarnessStore.java)
在每个回调外层开启 `READ_COMMITTED`、`PROPAGATION_REQUIRED`、名为 `harness-store` 的事务；
同一 Store 实例用 `ThreadLocal` 拒绝嵌套事务，加入调用方外层事务时由外层决定最终提交。
[`PostgresqlBuiltinHarnessStore`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/builtin/store/PostgresqlBuiltinHarnessStore.java)
通过 Driver storage factory 将 Builtin 私表视图装配到同一事务核心，私有 `BuiltinStore` 不继承 Harness 公共事务视图；异步 MODEL Work 经 Runtime 的 `DriverWorkCommits` 取得 claim-scoped 短事务提交能力。目录冷却由独立的 `ModelGroupCooldowns` 视图提供，不属于 Builtin 私表。Thread 深删除由 Driver 中立的 `DriverThreadDeletion`
两阶段端口协作：第一阶段按 Driver id 稳定排序锁定私有行并声明相应 Work，第二阶段在通用存储删除 Work
与 ToolInvocation 之后再删除私有行，不由通用存储解析模型状态。
[`PostgresqlHarnessTransaction`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/store/PostgresqlHarnessTransaction.java)
记录已达成的最高锁阶梯，显式拒绝逆序；句柄严格绑定创建它的线程。数据库异常记录为首个故障，
回调返回前由 `rethrowDatabaseFailure()` 强制重抛，避免污染连接继续提交。

```text
前置 advisory 围栏：task 准入（仅接受路径）-> tree（根 UUID 升序）
行锁阶梯：Session -> Thread -> Command -> Driver 私有行 -> Tool -> Work
```

advisory 围栏与六级行锁分别记录，账本随物理事务跨 Store 回调复用、挂起和恢复。Thread 按 UUID、Command 按 sequence、Tool siblings
按 assistantEntryId/callIndex、Work 按 type/UUID 排序；持有执行树锁时生命周期交付允许回写同树 Command。
树根取自不可变的 `root_thread_id`，整树读写在根上取得 `pg_advisory_xact_lock`，
多树按根 UUID 升序，`lockTree` 必须先于业务行锁。Join 交付与 Stop 只锁目标子树和直接父；
需要逐级祖先的接受和深度判定使用递归查询。整树读取锁定同根 Thread 并读取 Command，
不额外锁 Model/Tool，避免 Tool 到 Model 的逆序；独立的 Model checkpoint 不受树锁阻塞，
所以整树投影不是所有 checkpoint 的同一时刻快照。

`lockJoinAdmission` 使用独立双 int advisory key，在树锁和行锁之前串行化子任务接受；
父级及全局额度统计未被取代、未完成的 `NOTIFY_PARENT` Join。Join 接受占用额度、结算释放，
普通执行推进和无父 one-shot 不取全局准入锁。
命令写入、Entry 物化、手工压缩和会话创建取 Session `FOR KEY SHARE`，删除与重命名取 `FOR UPDATE`。
需要在 Thread 锁后插入 Entry 的事务先持 Session `KEY SHARE`，避免外键隐式取锁造成逆序。

### 持久事实与 EntryPath 读取

持久事实由 `harness_session`、`harness_entry`、`harness_thread`、
`harness_thread_command`、Builtin 的 `builtin_model_invocation`、`harness_tool_invocation`、
`harness_thread_join`、`harness_thread_stop_receipt`、`harness_execution_exit` 与共享
`durable_work` 保存。数据库约束形状和归属，语义由应用层维护，详细列与约束见 [Schema](schema.md)。
其中 Entry 父子必须同属 Session，每个 Session 至多一个 ROOT；命令以 Thread 与序号为主键、
幂等键在 Thread 内唯一，Model 按 Thread 与 Turn 唯一，Tool 按 Assistant Entry 与调用序号唯一。
Work 的租约 token 与 deadline 同空同非空，`target_type` 只校验大写格式，环境亲和性由各 Work 类型自己声明
（当前生产仅 TOOL 使用）；Thread 的执行根与父关系创建时固定，
只有执行根可设置 `yolo_enabled`。所有时间列使用毫秒精度，版本与业务 ID 由应用生成。
执行退出事实按具体执行代次登记，`UNCONFIRMED` 可推进为真实退出或显式 `ABANDONED`，
真实证据可替换放弃；本地 `DRIVER` / `TOOL` 的 `OWNER_EXITED` 只由重启恢复确认，`REMOTE` 只能取得远端 ACK，
事实保留到 Thread 深删除，不设 TTL。

`loadBySession` 与 `loadPageBySession` 按 `harness_entry.entry_seq`（存储追加序）升序读取；
写入先校验完整父链，因此父节点的追加序必小于子节点。分页以最后一条 Entry 的 id 为 keyset 游标，
由 `(session_id, entry_seq)` 索引覆盖；`loadPageBySession` 不改变线程快照与 EntryPath 的窄读语义。

`loadPath` 使用一次递归 CTE 从 head 回溯 ROOT，在事务局部缓存完整路径；
追加 ROOT 时缓存单节点路径；追加子节点时加载父路径、校验新路径并写入缓存。同事务内复用已缓存父路径可避免重复 CTE。
关闭句柄清空缓存，删除 Entry 或 Session 时按 Session 驱逐。冷查询的 `loadCurrent` 只回溯并返回分类所需锚点；
`isAncestor` 命中候选或 ROOT 即停；`loadSlice` 从 head 回溯至游标或 ROOT，
游标不在祖先链上时返回完整链。这些窄读可复用完整路径缓存，不将部分结果写回。

完整路径按 ROOT 到 head 排序；只追加写入、同 Session 父子外键与非 ROOT 父约束保证父链终止，
CTE 不另做环路检测。`findRoot` 优先使用缓存，未命中时经唯一 ROOT 索引点查并缓存。
`loadCurrent` 的冷查询仅返回 head 和分类锚点；控制 Entry 为 NOTIFICATION、SETTINGS、FORK、NATIVE_COMPACTION，
COMPACTION 是回合，其 settings 不参与真实模型，已关闭 Turn 引用必须位于当前祖先链。
`isAncestor` 包含 head 自身，未知候选或其他分支返回 false。`loadPathMetrics` 按 head 主键读取累计计数：
追加时在同一 INSERT 中以父节点的计数为基数，累加 INPUT/CONTINUATION 回合和 ASSISTANT 消息中的工具调用。
`loadSlice` 命中游标时不包含游标，游标即 head 返回空列表；其他分支、其他 Session 或未知游标
返回完整链并将 `baseEntryId` 置空。head 缺失时拒绝。无游标时按完整路径读取，
带游标的切片不回填完整路径缓存。

深删除先排序并锁定目标 Thread，重复 ID、未锁树或仍被引用的目标被拒绝；
依次锁 Command、Driver 私有行、Tool、Work，再按 Work、Command、Stop 回执、Tool、Driver 私有行、
执行退出事实、Thread 的顺序删除。Driver 私有行由 `DriverThreadDeletion` 锁定和删除，
调用方必须显式传入组合根的 Driver 生命周期（无私有行时显式 `NONE`），不提供省略该端口的删除重载；
Entry 叶子优先逐层删除，Session 单独删除。

### Work 的 claim / lease / wake

`durable_work` 以 `(target_type, target_id)` 为主键，含 `available_at`、`wake_version`、
`lease_token`、`lease_until` 和 `required_environment_id`。Harness 与 Canvas 共用 [`DurableWorkStore`](../../work/src/main/java/fun/fengwk/kkstudio/work/DurableWorkStore.java)
的 SQL，按 target type 过滤；变为可领取时在当前事务中经 `NotificationBus` 登记对应 target type 的通知，由总线在事务提交后发送。
`WorkStore.request` 要求已锁 owning Thread：插入时使用数据库时间和版本 1；冲突时取较早 available_at、
递增 wake_version 且保留租约。`WorkStore.reschedule` 使用数据库时间加非负整毫秒延迟，清空租约并保留
wake_version；认领后存在新 wake 时保留较早的 available_at。ChatSpace 定时规则不另存下一次到期列，
其待处理排期唯一保存在 `durable_work.available_at`。

环境亲和性绑定后冻结：插入冲突时先锁定已有行，再由
[`WorkState.request`](../../common/src/main/java/fun/fengwk/kkstudio/common/work/WorkState.java)
比较环境需求；新的非空环境 ID 与已冻结值不同即拒绝本次请求，null 表示不改变亲和性。
`WorkStore.claimNext` 与其他 Work 操作一样加入调用方已有的事务，以 `FOR UPDATE SKIP LOCKED`
选取单条候选，用数据库 `statement_timestamp()` 判断到期，按 `available_at, target_id` 排序并签发租约；
Dispatcher 为每次 claim 开一个独立短事务，因此 claim 与 heartbeat 是只锁单条 Work 行的调度事务，且 claim 必须是事务内首次 Work 加锁。

环境路由围栏嵌入 claim：没有 `required_environment_id` 时任一活跃 Dispatcher 可认领；
否则必须存在匹配环境、`owner_node_id` 为当前 Dispatcher `nodeInstanceId`、状态 `READY` 且
`lease_until > statement_timestamp()` 的 `environment_connection`。断开、未就绪、其他 owner 或
过期均不返回候选，数据库故障回滚事务。路由围栏决定哪台机器处理，行锁决定谁先领取，
token/deadline 决定谁仍拥有，三者互不替代。

`WorkStore.lockClaimed` 校验 token 与未过期租约；`WorkStore.renew` 以数据库时间延长且从不缩短租约。
`WorkStore.release` 在 token 围栏下清空租约，必要时将未来 available_at 拉回当前，并在事务中登记通知；
此通用行为不用于归还未开工的 SCHEDULE claim。SCHEDULE 归还只清空有效租约，保持 due 与 wake_version 不变并沿用已有通知，
到期时再次触发；token 失配或过期则不释放。规则改期时由任务事务替换 Work，claim、续租和接管不改变待处理排期。
`WorkStore.complete` 在同一事务中检查 token 与领取时 wake_version：无新 wake 则删除行，
有新 wake 则释放租约保留行；失去所有权则回滚业务写入。

### Dispatcher 生命周期

[`HarnessWorkDispatcher`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/dispatch/HarnessWorkDispatcher.java)
只做 claim、类型路由、有界 handoff、wake 合并、周期 poll 和 stop，不读取业务状态或解释 Processor 结果。
它传递节点身份，以 round-robin 轮转已注册的 `THREAD`、`TOOL` 与 Driver 注册的 Work 类型子集，
必须包含 `THREAD`；CAS 合并 wake 保证同一时刻只有一个 drain。`start()` 注册 fixed-delay poll
并立即唤醒，运行中重复调用无操作，stop 后不能重启。执行器由调用方管理，stop 取消 poll 并立即返回；
在途 claim 即使提交也会在 handoff 前归还。

调度骨架复用 [`BoundedWorkDispatcher`](../../work/src/main/java/fun/fengwk/kkstudio/work/BoundedWorkDispatcher.java)。
worker 必须使用 fail-fast 拒绝策略；容量拒绝时先校验有效 lease，再按 `executorRejectionDelay`
重排并结束当前 drain，防止忙循环。Processor 运行时异常只记录日志并保留租约等待到期恢复。
`HarnessWorkDispatcherConfig` 的统一 `leaseDuration`、poll 与拒绝延迟必须为正整毫秒，
`maxDispatchTasks` 只限制本机排队及运行中的 handoff，不限制异步 Model/Tool 执行并发。

### Realtime source / sink

durable snapshot 是恢复事实源；NOTIFY EVENT 尽力低延迟投递，REFERENCE 按 origin 回拉超限事件，
RESYNC 提示重读快照。[`RealtimeBus`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/realtime/RealtimeBus.java)
先本地投递，只在其它节点存在目标 Thread 的有效订阅时跨 PostgreSQL 发布。远端 envelope 带 origin，
接收方丢弃自身回环，远端事件不再次发布。REFERENCE 从可信节点租约解析 origin 并回拉完整事件；
回拉在独立虚拟线程执行，同 Thread 按到达顺序排队，不阻塞其他 Thread，队列达到 256 条时丢弃积压并触发 RESYNC。
发布或远端订阅查询失败向上传播，不静默降级为单机。
批量投递先完成本地整批，再按 Thread 筛选远端事件，保持每个 Thread 内相对顺序；
本地回调关闭 bus 后不再查询或发布。REFERENCE 回拉失败只记录标识与异常类别，不记录正文，
并对目标 Thread 发 RESYNC；关闭会中断回拉并释放 executor。

[`PostgresqlRealtimeEventSink`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/realtime/PostgresqlRealtimeEventSink.java)
通过 `harness_realtime` 发送 canonical envelope；UTF-8 超过 7900 字节时将完整事件保存到
[`RealtimePayloadBuffer`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/realtime/RealtimePayloadBuffer.java)
并发送紧凑 REFERENCE。内存 buffer 上限为单事件 2 MiB、总量 64 MiB、256 条、TTL 30 秒；
容量不足按写入顺序驱逐，超限或关闭触发 RESYNC，不截断。批量按最多 256 条及 256 KiB 分块，
以 SQL 保序发送并释放 JDBC Array。codec 严格检查字段、重复键、尾随内容与 JSON 形状，
自由 JSON 数值使用 `BigDecimal`；jsonb 可以规范化数字文本但不丢失数值。
REFERENCE 只包含 origin、Thread 和 payload 标识；不可用时以 `PAYLOAD_UNAVAILABLE` 提示重读。
单次数据库批处理按输入序发送各独立事件；JDBC Array 在成功与异常路径均释放。

[`PostgresqlRealtimeEventSource`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/realtime/PostgresqlRealtimeEventSource.java)
只接收 `RealtimeBus` 已解码的 envelope 或本地事件，并按 Thread 分发；畸变、未知 notification 由 `RealtimeBus` 请求重读，
重连仍触发全部订阅重读。全局生命周期锁、source 完成围栏与
subscriber 独立围栏保证关闭后不再回调，用户回调在全局锁外运行。Realtime LISTEN 使用独立连接；
跨节点订阅判断要求订阅和节点租约同时有效，并按 Thread 有界缓存一秒。通知丢失、乱序或重复
不改变最终事实，重读、周期 poll 与租约过期后重领提供恢复路径。
实时订阅过滤不同于流式追帧：追帧按其他活跃节点路由，因为执行 owner 不一定有浏览器订阅。

## Daemon 连接服务

`platform-daemon-server` 依赖 Common 与 Harness Environment 能力契约，拥有 wire 协议、连接会话与传输；产品持久化与 Web 入口分别由 `platform-runtime` 和 Web 适配。协议与会话细节见 [Harness Environment](harness-environment.md)。

| 包路径 | 职责与边界 |
| --- | --- |
| `fun.fengwk.kkstudio.platform.daemon` | wire 值与 codec、资源票据、远端 workdir 词法校验；不拥有连接、租约或执行状态 |
| `fun.fengwk.kkstudio.platform.daemon.protocol` | protobuf binary：`control.proto` 与能力协议生成类型、四字节成帧、领域映射与 `ControlProtocolValidator` 应用层语义校验；覆盖 SETTINGS、调用、恢复、上传、更新与 IDE 消息 |
| `fun.fengwk.kkstudio.platform.daemon.server` | 会话、调用、transfer、IDE 通道与围栏裁决；外部 I/O 通过 transport、lease、registration、ticket 端口接入，不引入产品 DTO 或框架 |
| `fun.fengwk.kkstudio.platform.daemon.ide` | IDE 请求/响应语义与受控 HTTP 转发的应用边界 |
| `fun.fengwk.kkstudio.platform.daemon.transport` | Mux Noise WebSocket 管理连接上的 `control`、`capabilities` 与 `ide-http` 流；HTTP 请求使用有界 Protobuf 参数头，响应包含状态、响应头与原始正文，以 FIN 结束 |

### 执行期 CLI 转发

Daemon 从当前 READY 会话的 `capabilities` 流发送 `EXECUTION_CALL`（40），Studio 以同一请求 UUID 返回 `EXECUTION_RESULT`（41），
内容为 JSON 对象或结构化错误码。请求携带执行 ID、回合 ID、冻结的会话 cwd、操作名和参数；源 Environment 取自认证会话，
不接受额外的 Actor 或 ChatSpace 身份。

`ExecutionLookup.find(UUID)` 从仍活跃的 Builtin `shell` 退出账本和 Tool Invocation 读取冻结回合身份，
在读快照内按会话放置与当前成员、Agent 和 Environment 使用资格复核 Actor。未知、已停止、已退出或失去资格的执行返回空。
`ExecutionOperations` 比对源 Environment、回合 ID 和冻结的会话 cwd 后按操作名分发。操作通过 `ExecutionOperations.Operation` Spring Bean 注册，
`env.list` 仅列出当前 Actor 自有或共享到当前空间的可用 Environment，在线状态由 READY 租约判定。
`session.history` 默认读取当前执行根 Thread，也可用 `--thread` 读取同一 Chat Space 中可见的用户 Thread；
结果按 Thread 历史路径每页 100 条返回，游标必须位于该路径上。`session.export [<session-id>]` 在开始时捕获指定可见 Session 的用户 Thread heads，
仅导出各 head 对应的可见 Markdown 历史，并通过 `HistoryTempMaterializer` 发布至当前执行环境的受管 Temp，返回宿主绝对路径。
宿主交接使用同一服务的 `publishHandoff(execution, cutEntryId)`，从已获准执行的 Session 切点生成 `history.md`；不寻址或恢复历史 Temp 附件。

`env.exec` 对不同的目标 Environment 复核同一资格，并按目标 READY 的操作系统验证绝对工作目录。Studio 在发起 Tool 的同一执行代次下登记目标 `REMOTE` 事实，再向目标 Daemon 安装以源公钥和 `operationId` 为键的 `exec` stream grant；grant 参数绑定执行 ID、回合 ID 与工作目录。命令、输入和输出走[点对点 exec 流](daemon.md#exec-流契约)，不经 Studio 控制消息转发。

`env.cp` 复核源和目标 Environment 资格，按各自 READY 主机的操作系统验证绝对路径。发起 Tool 的同一执行代次登记一条 `REMOTE` 事实；Studio 为远端端点安装以源公钥和 `operationId` 为键的 `file` stream grant，并将执行、回合与授权读/写路径绑定在 grant 参数中。本机端点直接访问，不需远端 stream grant。发布回执丢失时沿用同一 `operationId` 查询，不重新发布。

`env.exec` 切线后仍有执行资格的源只查询原 `operationId` 的结果，不重发启动。Studio 从目标 Daemon 的操作回执取得退出证据后确认账本事实；证据提交允许晚于执行结束。无退出证据的事实保持未确认，发起执行的物理退出结算仍需等待或显式放弃。

## Chat Space Fork

`POST /api/chat-spaces/{spaceId}/forks` 的 `spaceId` 是目标空间。请求以 `sourceSessionId`、`sourceThreadId` 和
`turnEndEntryId` 指定源切点，以 `title`、`environmentId` 和 `cwd` 指定新会话，携带 `Idempotency-Key`。
发起人必须能读取源会话、是目标空间成员且有权使用目标 Environment。Studio 在事务外检查宿主在线并探测绝对目录，
随后锁定两侧的成员资格与放置授权，通过 Harness 的新会话创建流程设置复制后的 head。投影、放置和正式附件 retain
在同一事务提交；不转移执行授权、YOLO 或 Temp 访问资格。响应包含 `sessionId`、`threadId` 和 `treeVersion`。

## 待处理交互

`GET /api/harness/interactions` 合并三类待处理事项：`INPUT`、`APPROVAL` 与只读
`ENVIRONMENT_WAIT`。前两类携带原始 ToolInvocation、Thread 与冻结 ToolCall，
提交始终回写原始调用；环境等待没有调用主键，判别联合只为它声明聚合字段，不提供确认、
允许或拒绝入口。前端按 `type` 判别，环境等待使用 `(rootThreadId, environmentId)` 去重；
根面板只渲染可操作的人工等待，不重复渲染第二张环境提醒卡，也不伪造可回写的调用。
问卷与拒答提交到 `/api/harness/threads/{threadId}/tool-invocations/{toolInvocationId}/input`，
请求体是 `ANSWER`/`DECLINE` 联合，目标线程与调用都在路径中。

环境等待不是新的持久状态：只有 READY 调用存在已到领取时间、没有有效执行租约的
环境亲和 TOOL Work，且所需环境没有有效 READY 连接租约时才进入查询。
沿永久父链找到真实执行根，再按根与冻结环境聚合，`waitingCount` 是组内调用数。
Harness 只读取调用和 Work 事实，在分页之前完成分组；平台环境服务用数据库时间判断
READY 租约并补齐名称，过滤在线环境后继续扫描候选，确保跨页不拆分同一分组。
分组用最早调用的 `(createdAt, id)` 排序，与人工等待做 keyset 归并；`total` 是
当前用户及根过滤条件下的完整可见待处理数，不是当前页长度。待办来源 `source.kind` 为 `CHAT_SPACE`，
指向待办所在的空间。Harness 批量解析候选执行根及其 Session，再由 ChatSpace 按去重后的 Session ID
批量查询放置空间和当前用户成员关系；只有当前用户是成员的已放置执行根进入待办。插件内部提示任务（`PLUGIN_TASK`）
不放置到任何空间，不进入待办；管理员角色不带来任何例外。
查询不加载成员名册，显示名称不参与权限判断。分页可扫描并过滤不可见候选，对外游标只取最后一条可见项，且仅在确认还有可见项时返回；`freshnessAt` 只反映可见等待的变化。工具快照还独立批量读取当前 Work 的
`requiredEnvironmentId`、`requiredEnvironmentName`、`waitingForEnvironment` 和
`environmentWaitFreshnessAt`，不从聚合卡片反推调用。名称沿 Work 冻结身份读取环境目录，
与 Thread 当前环境选择无关；时效边界只取该 READY 环境调用未来的有效 READY 连接租约、
Work 可领取时间和执行租约的最小值，不使用全局交互截止点。非 READY、server-side
或无未来边界时不定时。这四项是读取时 sidecar，不属于 Thread version 所保证的
durable 快照，到期后同 version 重新 GET 会自然变化，无额外持久写入。

`environment_changed` 的裸 Environment UUID 经 NotificationBus 使环境与交互查询失效；订阅入口由
[`EnvironmentChangeNotifications`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/environment/EnvironmentChangeNotifications.java)
定义。连接认领、READY（包括宿主信息）、断线、释放及运维事件等事实变更仍在写事务内发布；围栏失败不发布，
发布失败回滚对应状态写。心跳仅在既有 owner/token/有效期围栏下持久续租 `last_seen_at`
和 `lease_until`，纯续租不产生即时失效提示。心跳中若携带实质变化的运行态，或独立运行态消息
改变该状态，会先更新会话快照，再在有效 READY 租约的行锁下发布通知；重复、过期或仅
revision 不同但状态内容相同的快照不发布。发布失败或围栏失效使会话关闭，不静默忽略。

租约自然过期没有数据库写事件，因此交互页附带 `freshnessAt`：未来 READY 环境租约、
可领取时间或 Work 执行租约可能改变等待投影的最早时刻。前端在此时刻加 250ms 宽限后
安排一次交互查询失效；若回读发现租约已续期，则按新截止点重新安排。同一已消费截止点
不重新排任务，不新增浏览器定时器或通知通道。

## Catalog

[个人目录](catalog.md)中的 Provider、Model、Model Group 与 Agent 按所有者隔离；数据库用 UUID 保存同所有者引用。模型改名不改变引用 ID。HTTP 变更使用 `expectedVersion`；模型逻辑名允许包含斜杠，客户端按 `/` 分段编码路径。

GROUP 的成员顺序就是 Fill First 顺序，成员只能是 MODEL 且其 Variant 必须已在该 MODEL 声明；
禁止重复成员和嵌套组。`fallbackStatusCodes` 是必需但可为空的 HTTP 400–599 集合，元素去重；
`cooldownSeconds` 是必需的非负整数，0 表示仅本次逻辑调用继续下一成员、不写跨调用冷却。
冻结的组版本隔离成员列表与冷却状态，调用开始后的组更新不混入本次调用。GROUP 的公开
`config` 只是成员能力的只读派生摘要：上下文/输出取最小值（输出再受上下文约束），工具与推理
能力取与、输入模态取交集；它不包含组级 pricing、variants 或 defaultVariant。

Agent 与 Environment 遵循同一硬删除前提：必须先归档，再删除；活动资产的 DELETE 返回
`409 conflict`，Agent reason 为 `AGENT_NOT_ARCHIVED`，Environment reason 为
`ENVIRONMENT_NOT_ARCHIVED`。归档是唯一的撤权入口；硬删除不会代替归档。已归档资产仍有引用时，
删除返回 `409 in_use`，包括委派、排期、放置及其他由数据库外键保护的引用；清除引用后才可删除。
Agent 可按 UUID 与当前版本恢复，恢复不重建归档时撤销的共享或执行资格；Environment 无恢复操作。
Catalog 内互斥写入遵循 Agent → Provider → 单 MODEL（UUID 升序）→ GROUP → 成员/冷却从属行；
Catalog 不反向获取调用方产品行锁。Config Sync 以整批计划发现并按此顺序锁定既有 Agent、Provider 和 Model 依赖，再逐项写入模型和 Agent。

Agent 快照先确定本次实际生效的默认或覆盖选择及 Variant，再锁 Agent `FOR SHARE`，随后只锁
选中的 Model 或 Model Group 行；不因覆盖选择额外锁未使用的默认 Model。GROUP 快照锁组行，
通过一次有序读取读取成员配置，不逐成员加锁；GROUP 更新先按成员 Model UUID 稳定顺序锁成员，
再锁 GROUP 行。锁后校验 Agent 选择及实际选中项仍然有效，不静默改选。

Provider credential 通过创建请求的可空 `SecretUpdate`（只接受 `SET`）或 PUT 的必填
`SecretUpdate`（`KEEP`/`SET`/`CLEAR`）写入；目录响应只给 `{configured}` 安全投影。`promptCacheRetentions` 由 `providerType` 派生且只读。运行时类型取自
[`ProviderType`](../../harness/model/src/main/java/fun/fengwk/kkstudio/harness/model/provider/ProviderType.java)：
`openai`、`openai_responses`、`anthropic`、`google`，按精确 wire value 解析。`GET /api/platform/models/capabilities?providerName&modelId` 以 Provider 当前协议与端点、草稿 wire model ID 返回缓存选项、已知 TTL/写入倍率、默认档位及 `promptCacheState`（可配置、上游管理、由端点决定或不支持）；查询不要求先保存模型。模型创建、更新和配置导入均要求每个 variant 使用当前能力返回的可选档位；没有可选档位时，只接受能力返回的默认档位。切换 Provider 或模型后，编辑器保留草稿值，由用户明确选择有效档位；新变体使用当前默认档位。
Provider 改址时，PUT 拒绝使已保存模型的档位失效的地址；个人 Config Sync 不覆盖同名 Provider，已有 Provider 的地址须经 Catalog 编辑。新 Provider 与依赖它的新 Model 可在同一份 YAML 中导入，并按最终配置校验。
单模型写入先锁目标 Provider；配置导入在写模型前按名称依次锁定或创建涉及的 Provider，包括仅被单模型引用的目标。模型组写入只锁模型，不取 Provider 锁。
`GET /api/platform/providers/{name}/remote-models` 用已保存的 baseUrl 与 credential 读取 Provider 的
模型列表（[`ProviderModelDiscovery`](../../harness/model/src/main/java/fun/fengwk/kkstudio/harness/model/provider/impl/ProviderModelDiscovery.java)），
返回去重排序的模型 ID，只用于添加模型时预填，不写入 Catalog；请求不在数据库事务内，缺少 baseUrl 为校验错误，
上游不可达或非 2xx 返回 502 `upstream_failed`。上游返回非 2xx 时，`detail` 只报告上游 HTTP 状态码，
不读取或返回上游错误正文。
MODEL 配置保存 limit、abilities、variants、pricing 与 default variant。`midConversationSystemMessages` 和 `messageLevelEffort` 缺省为 false；设置表单保留已有值，目录不按名称猜测这些兼容开关。
`pricing` 为可空的完整定义：`null` 表示尚未配置价格，必须与显式全零费率区分；已配置时结构为
`{base, rules, changes}`。费率以 USD / 每百万 token 计，费率和无单位倍率均使用十进制字符串；普通费率缺省归一为 0，
`reasoning: null` 表示继承最终 output 价。基础费率与每个日期计划均有自己的 `base` 和 `rules`。
日期计划按 `from`（ISO 日期）选择当日及之后最近生效的价格定义，定义内规则继续匹配输入 token 数量、
时区时间段和 service tier。

`rules` 只有固定三种 type：`input_token_range` 覆盖费率、`time_multiplier` 与
`service_tier_multiplier` 缩放费率。同 type 规则的适用范围必须互斥；不同 type 的命中规则相乘，
费率倍率可用统一 `factor` 或逐项 `inputFactor` / `outputFactor` / `cacheReadFactor` /
`cacheWriteFactor` / `reasoningFactor`。输入 token 范围按 `[minInputTokens, maxInputTokensExclusive)`，
时间规则使用 IANA 时区和 ISO `weekdays`（1=周一至 7=周日，可省略表示每天）；数组顺序不作为优先级。
输入档的推理费率省略表示沿用基础定义，显式 `null` 表示跟随最终输出价。TTL 写价按正整数秒分别配置，每个已配置条目的费率必须是非空十进制字符串。
`POST /api/platform/models/pricing-preview` 接受草稿 `pricing`、`inputTokens`，以及可选 `requestedAt`（UTC 时间的 epoch 毫秒）和 `serviceTier`。同一计价器返回生效日期、命中规则和精确十进制费率，不写入配置；缺少所需事实或未定价时 `rates` 为 null。

models.dev v2 目录导入文本 token 价格；`web_search` 等独立费用及其倍率不计入，并显示提示。
文本价格覆盖或倍率规则遇到未知条件键（例如仅用于异步请求的 `batch`），即使该键藏在
`all`、`any` 或 `not` 中，也跳过整条规则。含 `region` 条件的倍率规则同样整条忽略，
因为本地不感知上游请求地区。导入会保留基础价、TTL 缓存价和其他有效规则，并提示估算费用可能与上游不同。
非法的文本费率、单位、倍率或已知条件格式，以及其余无法等价转换的文本规则，仍会使整份候选价格不可导入。
这类候选仍可填入其他模型信息，已有价格不会被零价覆盖。

Builtin Agent 写入时按所有者锁定并验证默认模型、可选 Variant 与子 Agent；引用 Model Group 时无组级 Variant。Local Agent 保存运行时和可选启动参数，不包含 Builtin 指令或委派。归档的 Agent 不再进入选择或共享投影。空间目录在同一只读快照内确定可用共享项，再按所有者和 Agent ID 成对批量读取投影，保留候选项顺序。本人可用 `POST /api/platform/agents/{agentId}/restore` 提交当前 `version` 恢复，返回更新后的 Agent；版本过期或名称冲突时拒绝，不恢复归档时删除的共享关系。本人目录的 `sharedSpaceCount` 只计入自己仍是成员的活跃空间，不返回空间身份。

## 命令接受、产品归属与派发

[`HarnessTurnSubmissionService`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/http/HarnessTurnSubmissionService.java)
在产品授权与放置锁之后调用 Runtime 接受 Start/Append turn，检查 `Idempotency-Key` 并返回稳定接受回执；回合输入不再经公开 command-batch endpoint。
[`HarnessCommandAcceptanceOrchestrator`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/orchestration/HarnessCommandAcceptanceOrchestrator.java)
ChatSpace 在同一物理事务内通过 `createSession` 记录放置、创建 Session、ROOT 与 Thread，并选择是否开启首轮；存在首轮时，附件回执消费、物化和引用转移也在该事务内完成。排期按目标通过同一开轮准入续写已有根、创建 Session 或创建独立分支；会话 Fork 则复制可见历史到独立 Session。深删除由 ChatSpace 先处理放置，再由 Harness 按锁序删除 Session 执行闭包并释放 Blob 引用。

ChatSpace 提供成员、共享和资源放置事实；平台的 ChatSpace 准入与 Harness 可见性查询据此校验访问。Harness 提供批量执行根与 Session 定位，不直接查询 ChatSpace 成员表。Thread 快照、执行树、压缩可用性、追帧、待办查询和请求预览检查根 Session 的 ChatSpace 放置及当前用户成员资格；回合接受在 ChatSpace 放置与成员授权锁内复核，不具备成员资格与目标不存在返回相同的 404。Environment 与 cwd 从放置关系解析并作为 turn placement 传入，不写入 `BranchSettings`。现有 Thread 的 Builtin 开轮先在短事务校验选择和授权，再在事务外调用 `agent.context`。成功后短事务重新校验授权、放置和配置快照，Harness 在执行根锁内复核 head 并接受冻结上下文；宿主不可用或超时则不接受。忙时追加和模型续作沿用已经冻结的身份。工作区 HTTP 负责空间内资源创建、重命名与删除；Harness HTTP 承接 Thread turns、快照、执行控制和 Session 附件访问，不提供 Session CRUD。

撤权选取由 `HarnessRevocationQuery` 从排队命令、开放 `TURN_START` 的冻结身份和待核实的执行退出账本中批量发现根；候选 SQL 不是最终授权判断，锁内仍按同一组类型化冻结依赖复核。授权来源中的空间、OWNED/SHARED 资产所有者与共享边、委派链和 placement 均来自执行身份快照，不从当前目录放置或插件当前配置推断。取消共享只命中准确共享边，成员撤销还包含该空间级联删除的共享边，资产归档、所有者停用与准确委派边按各自失效键匹配。REMOTE 的目标 Environment 是独立依赖：目标资格失效只 fencing 对应 REMOTE 操作，不因此停止仍有资格的源回合。

`env exec` 与 `env cp` 的 REMOTE 操作分别冻结发起环境、EXEC 目标，或 COPY 来源与目标；`receipt_environment_id` 表示提供回执的目标证据宿主，`receipt_instance_id` 固定其 Daemon 实例。`harness_execution_exit.environment_id` 对 env 操作也只表示该证据宿主。端点资格从冻结 Actor 与不可变资产 owner 推导：相等为 OWNED，不等为 SHARED；SHARED 的授权空间取冻结 `authorizationSource.spaceId`。撤权查询对复制来源/目标及其共享授权来源作完整依赖匹配，使用同一精确 REMOTE execution ID 集选根与写 `access_revoked_at`，不把单一 `environment_id` 同时当依赖和证据宿主；仅命中操作依赖不会停止仍获准的发起回合。Environment 归档关闭路由并删除共享，归档资产不能重新注册；证据宿主不可达时无法制造回执，退出仍待确认，可显式放弃等待而不能伪称退出。

插件提示任务是 `PLUGIN_TASK` 执行根，其接受身份绑定真实 Canvas 操作的 Actor、空间、实际选定的自有 Agent 及精确 `(nodeId, requestId)`。提示准入持有成员资格锁并复核绑定；撤权发现该任务后只把仍活跃且请求键精确匹配的依赖提升到对应 Canvas Run。所有命中的 Harness 根通过一次批量 `stopRevokedTurns` 在撤权事务中停止，Canvas 的批量 Run Stop 意图也在该事务内复核后写入；这不是外部任务退出证明，Canvas `UNKNOWN` 收敛语义由 Canvas Runtime 既有流程处理。

Runtime 在 Gateway 本地准入通过后，于自己的 lease 所有权短事务内持久 `READY -> RUNNING`，提交之后才执行 Provider / Tool 调用，不反查 owner 或产品事实，也不存在产品侧派发门禁。需要终止在途 Run 时由业务显式调用 Stop；工具权限、preflight / 审批 / YOLO 与 Gateway 容量准入仍在各自边界生效。

## Model 与 Tool 执行

`DatabaseAgentTurnContextResolver` 每个 live turn 只租用一次工具目录，解析 Agent、Environment、工具、
subagent 与 system instruction，形成与模型无关的 `AgentTurnContext`。`DatabaseTurnResolver` 只在这份快照上规划 Model、Variant、
模型组、压缩、缓存与输出预算；它不查询 Thread 的工作区归属，也不据此覆写 Environment 或注入工具；工具与身份上下文由 Agent 配置和执行请求明确提供。缺失引用返回规划失败，唯一例外是模型：branch 设置的 Model 已被删除或改名时，
本回合改用当前 Agent 的默认模型（variant 优先沿用原值，否则取 Agent 声明的 variant 或模型默认 variant），
并在 `TURN_START.fallbackModel` 记录实际型号供界面提示与计价；branch 设置本身不被改写，默认模型也不可用时拒绝本回合。
设置的 variant 已从模型中移除时，同一模型改用自身默认 variant。Agent 与 Environment 失效一律停止，不做回退。
`NONE`、`ROUTED` 与 `REQUIRED` 工具都进入模型工具面；未选 Environment 时 `REQUIRED` 以无环境 binding 声明，
调用返回确定性的 needs-Environment 未执行结果。subagent allowlist 非空时加入内部 `task`。
System prompt 按实际工具、Environment 与 subagent 生成，并保留稳定具名 sections。
每条 Thread 路径以 `SYSTEM` Entry 保存初始 prompt、模型可见 client-tool 定义与 vendor-hosted-tool baseline，后续 prompt 或工具定义变化作为 append-only delta 与使用该上下文的 `TURN_START` 同事务提交；无变化复用既有基线，分支继承其路径上的上下文。Claude capability 开启且 baseline 含 client tools 时，请求始终启用 deferred-tool lane，在 tools 末尾追加 encoder-only placeholder 并保持此前工具前缀可缓存；其中变化以有序 system messages 表达，其它协议按具名段落的当前值生成顶层指令，不追加已替换的历史正文。段落按名称自然排序，只有名称或正文变化才生成增量，JSONB 的键重排不触发更新。历史工具调用与结果始终按已存记录投影，不因当前 Environment 或 binding 变化而改写。
规划期冻结 variant 的缓存留存档位，执行期以该档位及本次 Session UUID 构造缓存控制；压缩回合从其冻结身份选择的模型继承 variant，后续配置更改不影响已冻结调用。
输出预算所需的请求输入 token 估算只经内核端口 [`spi.compaction.RequestTokenEstimator`](../../harness/runtime/src/main/java/fun/fengwk/kkstudio/harness/spi/compaction/RequestTokenEstimator.java) 注入；[`HarnessCompactionConfiguration`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/configuration/HarnessCompactionConfiguration.java)
作为组合根把端口绑定到内核 `runtime.compaction.TokenEstimator` 的正式实现，因此解析器不 import runtime 实现类型，也不需要 `HarnessRuntime` bean，platform 独立测试上下文与 web 组合根都不会出现装配环或缺失 bean。
资源输出外置与媒体后置的模型说明保存在本模块的
[`prompts/messages`](../../platform/runtime/src/main/resources/fun/fengwk/kkstudio/platform/prompts/messages/)；
文本预览作为原文插入，不执行模板语法。

Tool 网关先做资源解析与无等待 admission（纯本地：并发租约与目录租用；分支视图由执行上下文提供），返回
`Admitted(run)` / `Busy` / `Rejected`；Busy 与 Rejected 肯定未执行。并发槽位由本模块的
[`admission`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/admission/) 提供，Model 与 Tool 各自持有独立实例；
权限判定与配置现读由 [`tool/permission`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/tool/permission/) 提供，
内核只声明 `ToolGateway` 端口。Runtime 持久化 RUNNING 后在
独占的虚拟线程上阻塞执行 `run`，工具异常由网关分类为失败、取消或 UNKNOWN（远程发送不确定时绝不重放）。
Tool 网关按完整冻结定义、贡献归属和 requirements 复验目录；有效超时仅经 `Tool.resolveTimeout`
解析一次并原样传递。具体状态转换见 [Harness Runtime](harness-runtime.md)。

远端 Environment 工具每次实际 capability 调用都在发送前登记独立 UUID（不复用 ToolInvocation id），
`tryStart` 失败时零发送并收敛为取消；参数构造校验先于登记。只有 transport 明确保证未发送的
Busy / Unavailable 才确认未启动，send-uncertain、普通异常、中断与超时均保留未确认。远端
`onExitConfirmed` 直接确认该次执行，独立于可能已异常结束的结果 future；普通成功或失败终态不替代退出
ACK。远端结果的 call id 映射回原模型 call id。审批前 edit 预览不写 Thread Tool 执行账本。

媒体物化将模型模态、adapter 能力和权威 MIME 取交集。Blob 转换为 attempt-only Base64；
原始文件上限 100 MiB，请求累计 data URI 上限 160 MiB。图片按冻结的
`720P`、`1080P`、`ORIGINAL` 档位处理，方向取 EXIF，动画/多帧、超过 4000 万像素或
类型与字节不符直接失败。媒体模态在 TOOL 与 USER 位置都不支持时对全部模态显式失败；仅 USER 普通内容位置的非图片保留说明文本回退。
原生推理回放与协议请求上限见 [Harness Model](harness-model.md)。

统一 `read` 按 path 路由。`resource://files/<uuid>` 的受管 Blob 必须由执行上下文中的 Session 持有引用（见 [Resource URI 与 Session 持有](#resource-uri-与-session-持有)）；权威 MIME 为 `image/*`/`audio/*`/`video/*`/`application/pdf` 时走媒体路径：在读取任何内容前，用 `TURN_START` 冻结的消费者媒体能力与 MIME 及内联预算校验，不支持则明确失败；通过后返回指向同一已授权 Blob 的真实媒体（不是上传成功文本），由 Provider 物化进模型。读取预算覆盖 S3 握手和响应体。本地文件与受管 Blob 共用 [`TextReadWindow`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/read/TextReadWindow.java)：`offset` 与 `column_offset` 从 1 起，至多 2000 行、60000 个码点，受管 Blob 流扫描到 EOF 以给出准确的截断结论，但只保留窗口正文；非文本判定沿用 Daemon codec 的二进制规则：前 8000 字节内的 NUL 字节报二进制文件（`read supports text files, directories and supported media.`），8000 字节之后的 NUL 按文本返回；其余非法 UTF-8 按 Unicode 3.9/WHATWG 的最大子部分规则各自替换为一个 U+FFFD，不拒绝读取（受管资源不声明编码，按 UTF-8 解码）；UTF-8 BOM 照常剔除。Daemon 侧本地实现是 [`daemon/internal/coding/text.go`](../../daemon/internal/coding/text.go)，检测到窗口外仍有内容后停止扫描，因此窗口后的内容不会影响当前读取。本地路径交给 BoundEnvironment，URI 路径拒绝 workdir。

结构化 Debug 区分 `NEXT_REQUEST_PREVIEW` 与活动 `FROZEN_INVOCATION`，排除 credential
与 Base64 正文。公开的只读入口为 Thread 模型请求调试与历史 Provider 请求重建，
复用正式规划、物化与编码路径，不消费附件或调用 transport；
历史入口按该输出记录的显式时间重建普通模型输出；父 COMPACTION 输出按冻结 child Thread / join 的 `finalAnswerEntryId` 定位压缩子最后一次调用并重建其前缀，结果仍是历史重建、不等于原始发送字节。
预览与 Turn 规划读取的规划事实都来自 [`HarnessRuntime`](../../harness/runtime/src/main/java/fun/fengwk/kkstudio/harness/runtime/HarnessRuntime.java) 门面：
未落库命令 batch 的 candidate 路径、按结果 Entry 定位的压缩 turn 冻结元数据与请求输入 token 估算，
因此 platform 不复制规划算法，也不直接依赖 `runtime.*` 实现类。
入口、`kind` 与冲突契约见 [Web](web.md)。

ASSISTANT `MESSAGE` 与 COMPACTION 结果的 `assistantMetadata` 保存 `stopReason`、`usage`、可选 `decodeDurationMillis`、实际执行的 `model`、请求时刻 `requestedAt` 和 Provider 报告的 `responseServiceTier`，不保存金额。读取时，`UsageCostProjectionService` 将实际执行模型的所有者和资产 ID 与 `TURN_START` 冻结的单模型或模型组成员核对，再按这对 ID 读取当前 Catalog 价格。每次投影对同一身份至多查询一次，模型改名不影响计价，同名新资产不会接替原资产。

费用按请求时刻、上下文 token 和 service tier 匹配规则，用 `BigDecimal` 计算并输出精确十进制字符串 `amount`。Local 回合、缺少可核对身份的历史切片、模型已删除、价格或必要事实缺失时不返回金额，不以零代替未知；价格定义损坏则抛错。计费细节见 [Harness Model：用量与计价](harness-model.md#用量与计价)。

## Storage、Blob 与 Resource

[`HarnessResourceConfiguration`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/configuration/HarnessResourceConfiguration.java)
在 Harness 边界装配 Provider 与 Tool history 的资源物化器，消费全局 Storage 服务；
Storage 不 import Harness，存储设施与执行资源边界各自装配。

### 宿主 Temp 上传回执

[`TempUploadReceiptService`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/storage/service/TempUploadReceiptService.java)
只接受受信发布处理方登记，经验证的受管条目 UUID 同时是回执 ID。发布时，`TEMP` 行记录上传者、空间、已有会话 ID 或新建会话绑定摘要（二选一）、
Environment、cwd、实际文件元数据以及宿主给出的期限。回执行保留期间，同一条目重报相同发布事实返回同一 ID；事实不同时拒绝覆盖。

发送接受事务锁定有效回执，按 Actor 和实际发送目标复核绑定后一次性消费。新建会话的首轮在同一事务内为回执写入新会话 ID，并保留原创建摘要。只有消费它的会话能将有效回执保存为正式附件。消费返回由 Storage 推导的
cwd 相对路径 `.kk-studio/temp/{environmentId}/{managedEntryId}/{filename}` 及受管引用，不创建 Blob，也不访问 S3。
读取授权按绑定的空间和 Environment 检查 `ChatSpaceAccess.canUseEnv`，不沿用上传或发送时的授权。授权结果供宿主按条目 ID 申请读取租约；
宿主负责实际文件是否仍在，Studio 回执不是文件存活证明。

维护循环按 `expires_at` 分批删除到期 `TEMP` 行，无论是否消费；删除不改写已提交消息。`BLOB` 查询与清理只处理正式上传行，
仍使用原有的上传 TTL 和对象清理流程。

### 会话附件归档

[`TempAttachmentArchiveService`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/orchestration/TempAttachmentArchiveService.java)
在 Platform 编排层负责归档查询、保存和下载授权。首次归档先校验会话放置与已消费回执的 Environment、cwd 一致，再通过 `TempArchiveStager` 在事务外读取、验证并暂存宿主原件；Web 用 Daemon relay 实现该端口。
归档事务按 Environment 使用权、会话放置、回执的顺序加锁，锁定回执后重查 `(sessionId, receiptId)` 的归档索引。仅首次归档建立会话的 Blob 持有并写入索引，并发请求复用已有 Blob；两条路径都在事务内登记暂存上传清理，事务失败后另行清理暂存。已归档附件的重放与下载不依赖原回执或 Daemon 在线。

### 正式 Blob 上传与持有

`storage_blob.ref_count` 是 Blob 生命周期的唯一事实：正数表示可用，零表示待删除；不另存状态字段。
正引用的 Blob 按 `(sha256, size_bytes)` 去重，upload、Session 与 Canvas 的持有边共同贡献引用计数。
retain/release 加入调用方事务；最后一条引用释放后进入回收流程，后台清理 preview、original 和 Blob 行。
`storage/persistence` 的实体仓库直接持有 `JdbcClient`，SQL、行映射与条件 CAS 全部内联；
`storage/service` 是具体的生命周期服务，不存在单实现接口或 `service/impl` 层，只有两个窄缝是接口：
`StorageBlobPreviewService` 把预览生成交给媒体实现，`StorageLockConnections` 把上传操作锁的专用物理连接交给组合根提供。

HTTP 边界是 [`StorageController`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/storage/http/StorageController.java)，
挂在 `/api/platform/storage`：登录用户 `POST /uploads` 预约并记录当前用户 ID，`POST /uploads/{uploadId}/complete` 与 `DELETE /uploads/{uploadId}` 仅允许该上传者完成或取消；分别返回 201、200、204。`{uploadId}` 是类型化 UUID。上传响应是 `type` 判别的 PENDING/READY
联合：PENDING 携带 `presignedPut`，READY 携带 `blobId`；两者回显可空图片尺寸与响应时刻的 `expiresAt`（Instant），不重复回显图片格式。浏览器上传 URL 只提供 PUT 预约；Blob 取址通过持有该 Blob 的 Session 或 Canvas 接口完成，不提供通用 Blob ID 取址。服务端受信 staging 可创建 owner 为 null 的暂存上传；只有受信内部调用以 null owner 锁定/读取它，用户 API 始终使用登录用户 ID。
DTO 位于 [`platform/storage/dto`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/storage/dto/)。

普通上传使用 reserve → PUT → complete。没有可核验的当前持有时，预约必须返回 PENDING；全局摘要、大小和 Blob ID 只标识内容，不授予持有权。服务端在 complete 验证实际上传对象的大小和 SHA-256 后才建立该上传的持有；相同字节复用一份物理 Blob。

客户端可在预约中传 `reuseUploadId` 免传：来源须为登录用户自己持有的 READY 上传，未过期、未进入清理且关联的可用 Blob 与本次摘要和大小一致。验证在锁定来源行的事务内完成，并原子登记新 READY 上传及其独立引用，不消费来源。来源不可用或不匹配时仍返回 PENDING；Session 与 Canvas 的下载授权只沿各自引用边生效，不是上传复用凭证。无用户所有者的受信 staging 不走免传。

图片上传只声明一次实际上传文件的 MIME；`originalWidth` / `originalHeight` 与 `storedWidth` / `storedHeight` 分别表示原始图片及 PUT 字节的显示尺寸。浏览器解码原件读取方向校正后的尺寸，但上传与散列均使用原始文件，不在浏览器缩放；因此用户图片的两组尺寸相同。浏览器直传图片须提供四个尺寸，服务端 staging 可以没有尺寸，不能从 MIME 声明补造。complete 阶段由服务端探测实际字节，并核对声明与真实图片 MIME、显示尺寸一致后才写入或复用 `storage_blob`（不缩放用户已上传字节）；复用 Blob 时也核对其已验证媒体事实。PENDING/READY 不重复回显格式字段；非图片不发送图片尺寸。服务端 stage 使用独立路径，并可为其图片内容生成媒体事实。
Daemon 使用受控 staging 预约，不提供可信像素尺寸；完成时校验字节大小和 SHA-256，并由服务端探测 PNG/JPEG 的 MIME 和像素尺寸。Daemon 的直传签名只允许创建对象；签名到期时可在原预约剩余寿命内对同一对象键和校验条件换签。所有预签名 PUT（浏览器预约与 Daemon 签发/换签）在返回 URL 前将签名失效时刻持久化到 `storage_upload.presigned_put_expires_at`。
complete 与服务端 `stage` 在专用会话级 upload advisory lock 内冻结单次上传操作预算（覆盖 S3 写入硬超时 `kk-studio.storage.s3.write-timeout` 与媒体探测硬截止 `kk-studio.storage.media.operation-timeout`），在事务外完成 checksum HEAD、探测与 copy，再短事务绑定 Blob；
上传对象大小或 checksum 不匹配、checksum 不可用等存储校验失败以 `conflict` 返回，
稳定 `reason` 为 `STORAGE_VERIFICATION`（HTTP 409）。
绑定提交后，临时对象与未使用候选对象的删除是尽力而为：删除失败只记录日志，complete 仍返回 READY；
残留对象由上传过期清理按上传行记录的临时键与候选键回收。
服务端 `stage` 把上传内容有界 spool 到 `kk-studio.storage.media.temp-dir`（服务端上传暂存与媒体工具
共用同一部署临时目录），计算摘要后复用上传生命周期；成功与失败都在返回前尝试清理 spool，删除失败只记录日志。清理先取得同一操作锁、
登记耐久对象 key，再在事务外删除，避免与 complete/stage 的对象写入交错。

`storage_object_cleanup` 按对象键保存删除墓碑及最晚可退休时刻 `retire_after`。所有对象键由独立 UUID 生成且不复用，
每类写入路径均有明确硬截止：已签发预签名 PUT 的临时键取 `presigned_put_expires_at` 加 `object-cleanup-presigned-grace`；
服务端 `stage` 临时键、未使用候选键与零引用 Blob 原件取上传操作总预算加 `object-cleanup-server-write-grace`；
零引用 Blob 预览键取单次媒体处理预算加 `object-cleanup-server-write-grace`。同一键重复入队时保留更晚的 `retire_after`
并前移下次扫描时刻。后台按数据库时间领取到期批次并推进 `next_attempt_at`：删除失败保留墓碑并短退避重试；
删除成功且数据库时间仍在 `retire_after` 之前时保留墓碑，将下次扫描安排在不超过 `retire_after` 的时刻；
只有删除开始前的数据库时间已达到 `retire_after` 且随后的 S3 DELETE 成功，才按 `retire_after <= claimed_retire_after`
条件删除墓碑行，避免并发推迟截止时误删。最终清理依赖部署的对象存储约束，不提供存储侧写入围栏：
对象存储必须保证已验签或已接受的在途写入在对应截止后的余量内完成落盘或终止，且余量须覆盖时钟偏差。
`kk-studio.storage.maintenance.object-cleanup-presigned-grace` 默认 `30m`，从预签名 PUT 失效时刻起算；
`kk-studio.storage.maintenance.object-cleanup-server-write-grace` 默认 `5m`，从服务端写入预算截止时刻起算。
部署时按对象存储最晚落盘上界配置这两项；超出余量的写入可能在墓碑退休后留下孤儿对象。

[`storage/media`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/storage/media/) 在完成上传前探测实际字节。ffprobe 探针按 EXIF 方向换算 JPEG 宽高；动画 WebP 使用整图画布尺寸，当 ffprobe 无法提供尺寸时读取 VP8X 画布头。
HEIF/HEIC 由 PATH 中的 `kk-studio-heif-probe` 子进程调用 libheif 验证 MIME，并读取应用裁剪和方向后的主图显示尺寸，不解码像素。浏览器须能读取该图片的显示尺寸才能上传；不能生成预览时仍可使用原件。
探针失败时退回只有 MIME 的 HEAD 元数据，不可用于通过图片尺寸校验，非媒体内容的上传契约不受影响。预览由 ffmpeg 生成；ffprobe/ffmpeg 可执行文件与临时目录（含服务端上传暂存）由
`kk-studio.storage.media` 配置。用户原图及其显示尺寸保存在 durable Resource 中，Provider 读取时可按档位生成并使用独立模型视图；该处理不改写用户上传字节。图片前的英文标签包含 `resource://files/<uuid>`、原始尺寸和显示尺寸；仅当图像实际缩放时提示将坐标映射回原图。插件原图保持不变；首次需要缩放时按原图与档位生成独立 Blob，并在 `storage_image_model_view` 持久化原图、档位、模型视图 Blob 与尺寸。模型视图由该关联持有引用，原图最后一个引用释放时同事务删除关联并释放模型视图。被移到用户消息的工具图片以 `Tool call <toolCallId> image:` 标出来源。

普通图片的默认档位来自 `storageMedia.imageTier`，空库初始化为 `1080P`。新消息未指定档位时在接受阶段补齐；显式档位和已冻结的历史内容不被默认设置改写。单图仍可选择 `720P`、`1080P` 或 `ORIGINAL`，缩放不放大小图。

`storageMedia.maxImagesPerRequest` 默认 20。接受新用户消息时，图片数量取系统设置与所选模型端点已知协议上限的较小值；没有已知协议上限时，只使用系统设置。Composer 通过只读的 `GET /api/platform/settings/image-input` 仅读取有效预算，发送前提示已知的超额图片，不改写草稿。服务端在写入历史前保留预算内的图片、截去超出的图片，并附加用户和模型可见的说明。该限制只处理当前新消息，不删减历史中的图片；跨历史累计超限由压缩流程处理。Provider attempt 读取缓存权重总计 100 MiB、单项最多 8 MiB，只按容量淘汰，不按时间过期；持久模型视图不会因缓存淘汰而重算。

Tool 结果先经过无副作用 plan 与硬限校验，再外部化 Binary/Resource。
普通文本内联预算 50 KiB / 2000 行，可信内置 read 为 320 KiB / 2020 行。
结果暂存失败时尽力清理已准备的 upload；清理失败记录 upload ID 与异常类型，不覆盖结果，
未清理的 upload 仍由过期清理兜底。
history materializer 在 mandatory transaction 中锁 READY upload、复验权威媒体事实，
校验上传者身份并确认目标 Session 的授权后 retain Session 引用、删除 upload 持有边，整体回滚保留可回收上传。空间成员身份本身不能消费他人的 READY 上传。
Daemon 字节走对象存储直传，控制协议见 [Harness Environment](harness-environment.md)。

## Resource URI 与 Session 持有

全局资源以 `resource://files/<uuid>` 标识。URI 不含对象存储键、预签名地址或内部网络位置。

`read` 的 URI 由平台读取器处理，本地绝对路径交给所选 Environment；没有 Environment 时本地路径返回明确错误。`resource://files/<uuid>` 必须指向 `ref_count > 0` 的 Blob，且在消费前已由当前 Session 持有；任意 Blob ID 不会凭读取自动建立持有边。可信的 Session 创建/分叉、消息附件或工具结果物化，在各自授权事务内登记持有边。

`session_blob_ref(session_id, blob_id)` 以 `(session_id, blob_id)` 唯一记录每个 Session 对 Blob 的持有。一条持有边对应 Blob `ref_count` 的一次 retain：读取 `resource://files/<uuid>` 前要求当前 Session 已持有；用户消息只能使用当前用户持有的 READY 上传，工具结果登记须通过其获准来源；这些获准写入在接受/物化事务内登记引用。ChatSpace 成员可以读取已放置内容中由 Session 持有的 Blob，但不能仅凭成员身份或 Blob ID 建立持有；上传预约、完成、取消与 READY 上传消费仍只认上传者。图片和其他媒体结果仍保留原始 `resource://` URI；重复登记幂等，Session fork 为复制的资源各自登记持有；删除 Session 时在删除 Session 行前释放全部引用。`ref_count` 是唯一生命周期事实，最后一条持有边释放后进入异步回收。

Session 资源取址由 `/api/harness/sessions/{sessionId}/blobs/{blobId}/download-url` 与 `/preview-url` 的 POST 完成；两者先校验当前 principal 对 Session 的访问权（ChatSpace 内容须为该空间成员），再校验 `session_blob_ref` 持有边，任一不满足均按 404。Canvas 对应接口为 `/api/canvas/canvases/{canvasId}/blobs/{blobId}/download-url` 与 `/preview-url`，验证画布空间成员资格、画布归属及其持有的 Blob。接口返回现有格式的短期 S3 预签名 GET URL；不提供按 Blob ID 通用取址，已签发 URL 在有效期内仍可用。`GET /api/harness/sessions/{sessionId}/resources/{resourceId}` 为 Markdown 资源链接提供同源预览与下载流，同样校验 Session 授权、持有边及 Blob 正引用。资源 URI 被前端拦截，不能作为浏览器导航地址。

## Environment

Environment 归创建它的 User 所有，名称在该所有者内唯一；ADMIN 不具有额外访问权限。Environment 的
name 创建后不可变，UUID 用于路由；`environment_connection` 以 `environmentId + ownerNodeId + leaseToken`
围栏保存当前路由和租约。主动释放与零宽限期断线把
`lease_until` 截断到语句时刻的毫秒边界，重复操作立即被围栏拒绝，其他节点可立即接管。
READY 更新 `ready_metadata`：Daemon 上报的 `daemonVersion`（生产进程取自
[`version.go`](../../daemon/internal/config/version.go) 的 `DaemonVersion`）与 `HostInfo`（OS、架构、时区、进程用户、
HOME、临时目录），断线保留最后已接受的 metadata；`daemonVersion` 与 Environment 的 CAS 配置版本是两个不同事实。
连接状态与运维事件按 owner/lease fence 写回；事件窗口有界并去敏。

每张卡片的可编辑属性是 `note` 与 `daemonConfig`。绑定的 Studio origin 不属于 `daemonConfig`；Daemon 只连接该 origin；从新地址复制并运行安装命令即可重新绑定同一卡片。配置包括 Bash、LSP、代理、
`builtinAgentsMdPaths`、`mcpServers` 及 `localAgent.maxConcurrentSessions`（默认 4，允许范围 1–128）。`builtinAgentsMdPaths` 是宿主全局 [`AGENTS.md`](../../AGENTS.md) 路径列表；Studio 对缺省值使用 `["~/.agents/AGENTS.md"]`，空列表禁用全局规则。LSP 按 server ID 配置启用状态、命令、扩展名、项目根标记、首个匹配标记与环境变量。MCP server 可配置 `enabled`（默认 true）、`description`、`timeoutSeconds`、stdio 的 `cwd`、工具 include/exclude 名称列表，以及 stdio 命令或 HTTP(S) URL；只有启用的 server 会交给 Daemon。提示词展示启用 server 的 ID，并在有描述时附上描述。代理变更生效时，Daemon 会重连绑定的 origin。MCP 的环境变量和请求头通过
`mcpSecretPatch` 的 `SecretUpdate`（`KEEP` / `SET` / `CLEAR`）写入，秘密值不进入普通读取、导出或诊断。本人设置响应在每个 MCP server 的 `secretConfigured` 中按 `env.<name>` 或 `headers.<name>` 返回布尔状态；清除的键不保留，导出不带状态。
`environment.daemon_config` 是配置权威，`version` 既是 CAS 版本也是配置快照版本；
每次显式 `PUT` 推进版本并发出 `environment_changed`。`EnvironmentConfigSource` 只暴露
版本化配置快照的窄端口。owner 节点经 `control` 下发基座配置，经 `capabilities` 分别下发已启用的 MCP、LSP 和 Local Agent 配置。基座应用状态投影到 `GET /api/platform/environments/{id}/runtime` 的 `configuration`；能力配置问题随当前 READY 连接持久化，供任一节点构建所有者的 `EnvironmentDTO.configurationProblems`。卡片备注只在 Studio 展示与提示词中
使用，不由 Daemon 回报；运行快照允许 CONNECTING 的有效 owner 读取，执行与 IDE 路由仍严格使用 READY。

### 一次性绑定码与安装指引

Environment 所有者复制安装命令时，通过 `POST /api/platform/environments/{id}/bind-codes` 使用 `expectedVersion` 签发 30 分钟有效的一次性绑定码。数据库只保存 SHA-256 摘要和截止时间；每张卡片仅保留一个待兑换码，签发不推进配置版本。
`GET /api/platform/environments/{id}/install-script?os=...` 无需 Cookie，不读取卡片。对 HTTPS 或回环 HTTP 请求，返回按目标 OS 下载并执行当前 Studio 指定版本安装器的包装脚本，以卡片 UUID、发行版本和请求 origin 调用 `install`。绑定码由前端生成的命令经 `KK_STUDIO_BIND_CODE` 传递，不在脚本请求或响应中。非回环 HTTP 请求得到的脚本只提示通过 HTTPS 打开 Studio 后重新复制命令，并以失败退出。

`POST /api/daemon/bind` 在单一事务中校验并消费绑定码、写入新的注册令牌摘要；不使用 Cookie 认证，所有失败
均返回 `401 {"code":"BIND_CODE_INVALID"}`。新建但尚未绑定的 Environment 没有注册令牌摘要，其 Daemon 注册令牌（包括 NULL/空摘要情形）按永久无效凭据拒绝，不创建或占用路由。`POST /api/platform/environments/{id}/archive` 在事务中作废令牌与绑定码并
删除共享关联。提交后，连接管理方按失效提示回读归档状态并断开连接；IDE、Harness 可订阅 NotificationBus 的
`environment_archived`（payload 为裸 Environment UUID）回读授权。
普通环境变化仍使用 `environment_changed` 和裸 UUID payload。

账号由启用转为停用时，写账号、围栏其所有 Environment 的旧路由及产品撤权在同一事务内执行。Environment registry 把旧连接设为非 READY/立即过期并轮换 lease token，保留注册令牌摘要和 `route_generation`；事务内登记的 owner-disabled 通知提交后由各节点批量查出该 owner 的 Environment，并在 admission 锁下关闭仍属于旧 lease fence 的 pending/open 连接。通知迟到或重复时不得关闭新代次；未收到通知时租约围栏仍阻止旧连接恢复。

握手准入先检查绑定摘要：NULL 或不匹配的永久无效凭据是 `Rejected`，由服务端以 `GOAWAY(UNAUTHORIZED)` 拒绝；合法凭据遇到停用所有者或仍占用的路由则是 `RetryLater`，不写入新路由、不发准入 ACK，由 `GOAWAY(UNAVAILABLE)`（Mux code 11）表示暂时不可受理。Daemon 对该注册拒绝按有界退避重连，保留本地卡片及 token；所有者重新启用后同一绑定可在成功重连时恢复 READY。

`platform-runtime` 适配注册、租约、官方发布版本短期内存缓存（`OfficialDaemonReleaseProvider` 按目标平台归档缓存完整 tag Release 与 SHA-256 校验探测结果）和资源票据；会话代际、在途调用和重连裁决由
`platform-daemon-server` 拥有，细节见 [Harness Environment](harness-environment.md)。
同实例重连依赖 Gateway 在途记录和 Daemon 进程内 journal；新实例接管使旧调用进入
结果不确定，恢复保证止于这两个进程内记录的生命周期。

## 宿主准备与回合准入

宿主准备查询从 PostgreSQL 解析 READY owner，本机执行或通过节点 RPC 单跳查询。创建会话和首条消息、NEW_SESSION 定时运行需要的目录与回合证据属于同一 Daemon 实例。宿主 I/O 在任何事务作用域之外执行，等待 Daemon 或 owner 节点时不占用连接池连接：owner 的 Daemon 控制连接按序处理入站消息，排在回复前的心跳也要取连接，占住连接会让回复等到准备超时。最终短事务在产品资格复核后，无锁读取 READY 实例并与准备证据对照，不锁定 `environment_connection`。

最终读取到提交之间仍可换主：执行按当时的 READY 路由和权限准入。Builtin 冻结的规则是准备时快照，不会因宿主换代重读；工具实际在当前宿主执行，并校验当前租约、调用权限与宿主路径。Local START 校验当前绑定、计划和 cwd；压缩及指定原生 Agent 时，Daemon 还在启动前重新探测所需能力。普通 Local START 不做无条件版本重探测，运行时和工作目录最终由当前宿主按启动计划打开；准备结果不是启动成功证明。

## 跨节点内部认证

节点间流量由两层保护各自负责一件事：HMAC 认证说明是哪个节点在调用，TLS 保护报文本身。

内部请求使用共享秘密做 HMAC-SHA256 认证，以确认发送方持有集群共享秘密，并校验请求方法、路径（含查询字符串）与目标节点。
接收方只接受时间戳在允许偏差内（默认 30 秒）的请求，并拒绝已使用的 nonce，防止窗口内重放。

HMAC 不保护请求正文的完整性或机密性：正文不参与签名，HMAC 也不提供加密。因此多节点部署的节点间流量强制使用
经证书校验的 HTTPS：`kk-studio.cluster.internal-url` 一旦配置只接受 `https`，写成其它 scheme 时应用启动失败并指出
该配置项与要求；`cluster_node` 中登记的非 https origin 不产生跨节点路由。TLS 承担正文完整性与机密性以及服务器身份
（主机名与 SNI 校验），HMAC 继续承担节点身份与防重放，两者不能互相替代。未配置 `internal-url` 与 `secret` 的节点
保持单节点模式，不发起内部请求，也不需要证书配置。

节点 Mux 与 IDE、Relay 转发共用同一个直连客户端，不继承 JVM 默认代理或后端代理设置。
客户端使用 `kk-studio.cluster.ssl-bundle` 指定的 Spring Boot SSL bundle 的
SSLContext；留空时使用 JVM 默认信任库，指定的 bundle 名不存在时启动失败。节点 Mux 升级使用 HMAC 认证；IDE 数据面流式转发由网关独立处理，不经过 RPC。节点自身如何提供 https
（`server.ssl.bundle` 或外部 TLS 终结代理）、证书与信任材料如何配置，见
[部署与运行](../operations/deployment.md#多节点内部-tls)。

## 构建期 Plugin

选中的 Plugin JAR 由 [`web/pom.xml`](../../web/pom.xml) 的 runtime dependency 进入发行物，
通过 `AutoConfiguration.imports` 创建 bean。`PluginRegistry` 冻结唯一 pluginId；
`Plugin` 声明身份、配置 Schema 与认证协议，`configure` 产出持有资源的
`PluginInstance`：通过 `contributions(PluginTool.class)` 提供插件工具，按类型读取产品域贡献
（例如 `contributions(CanvasFunctionAdapter.class)`）；各类型都可以为空。
安装集合随发行物构建确定；`Plugin`、安装目录以及凭据与资源端口的纯契约见
[Platform Plugin API](platform-plugin-api.md)。

`PluginCatalogRuntime` 按 `(ownerUserId, pluginId)` 分别租用插件实例；每次新租用都读取该所有者当前持久配置版本，缺少配置行时以 Schema 默认值作为版本 1 惰性构建实例，不为其创建数据库行。实例只获得该用户、该插件的 scoped context。插件目录快照仅冻结每个插件的 `contributions(PluginTool.class)` 列表；插件工具名只要求在所属插件内唯一。宿主 Harness 工具目录单独租用，不随配置插件装配。产品目录视图由产品模块提供，在同一构建窗口中冻结。配置、贡献或产品目录校验失败时释放未发布实例；已租用的旧实例继续存活到租用释放。

节点实例缓存由 `kk-studio.plugins.cache.max-entries`（默认 128）限制，计数包含当前实例及仍被租用的退役实例；`kk-studio.plugins.cache.idle-timeout` 默认 `PT5M`。空闲实例按 LRU 先驱逐，空闲达到超时后由周期清理器回收。容量满且没有可驱逐的空闲实例时，新租用以 `PLUGIN_CACHE_BUSY` 失败，不强制关闭在途实例；配置版本变化会使旧实例退役，仍在途时待最后租用释放再关闭。

### Plugin 配置存储

`plugin_configuration` 按 `(owner_user_id, plugin_id)` 保存当前普通配置行（`version` + `values_json`）；未配置的已安装 Plugin 可以尚无此行。
普通值以受 64 KiB UTF-8 预算约束的严格 JSON 文本保存，数据库同时拒绝非对象与重复键；
HTTP 请求与响应以 `valuesJson` 字符串承载普通值。提交时以精确整数与十进制解析，补默认并校验后
保存和返回规范 JSON 文本：数值逐值保真，但不保证原始空白、scale 或指数 token 不变。
提交与归一化文本分别受 64 KiB UTF-8 预算约束；`defaults` 与 `valuesSchema` 是 JSON 节点。秘密不进入普通配置。
读取时为缺少配置行的 Plugin 采用 Schema 默认值（version 1），不立即创建行；配置保存或认证 prepare 时按需创建配置行。已有行保持不变；已卸载 Plugin 的残留行被忽略。配置版本按所有者与插件隔离；普通配置保存推进版本，成功写入或删除凭据也推进同一配置版本，使实例代次同时反映凭据变更。

[`PluginConfigurationService`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/pluginhost/service/PluginConfigurationService.java)
是普通配置与凭据的唯一写入口。保存以 expectedVersion 做 CAS：先按 Schema 归一普通值，
用候选配置与候选凭据 configure 一次目标插件（被拒绝即 400，不写入），再在同一事务内核验声明依赖的 Agent、
更新配置、写入或删除凭据行并发出 `plugin_changed` 提示，通知 payload 是所有者 UUID。提交后本节点凭据刷新 dispatcher 被唤醒；通知只是唤醒信号，刷新扫描按已安装且声明刷新器的插件寻找已有、到期凭据，不创建凭据行。凭据刷新及结果提交以所有者、插件、凭据 generation 与租约/版本为围栏，不覆盖已轮换或已删除后重建的凭据。回滚不触发通知。

[`PluginCatalogRuntime`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/pluginhost/catalog/PluginCatalogRuntime.java)
对每次租用，运行时读取该 owner/plugin 当前配置版本；若与现有实例不符则退役旧实例并按新版本构建。插件工具在租用期间同步调用，释放租用前实例不会被关闭；容量压力也不会强行关闭在途实例。`PluginToolService.list(actorUserId, pluginId)` 按声明顺序读取该插件的工具定义，未安装或未贡献工具时返回空列表；`execute(actorUserId, pluginId, toolName, request)` 只在该插件内查找，找不到时抛 `NoSuchElementException`，不跨插件搜索或自动重试。管理面工具名称由同一 owner 的已应用实例投影。
管理面投影以配置投影的 `version` 报告数据库中的 desired 版本，并单独报告本节点快照的 `appliedVersion`；
二者不一致时附带应用说明。`PUT` 配置在保存成功但本节点尚未应用时返回 202，已应用时返回 200，两者都带 no-store；
数据库提交提示不代表所有节点已经应用。

产品目录投影由持有该目录的应用提供：Canvas 在每次快照构建时把内置 adapter 与插件贡献合并校验成唯一目录并冻结，
再经自己的租用适配提供给执行路径，插件详情里的 `canvasFunctionNames` 也由同一冻结视图投影，因此管理面与执行使用同一份事实；
冻结绑定与定义变化的处理见 [Canvas](canvas.md#宿主适配)。

### 新增 Plugin

在 [`plugins`](../../plugins/pom.xml) 下创建独立模块，并在根
[`pom.xml`](../../pom.xml) 管理版本。实现安装定义与配置实例，Schema 是普通值和默认值的唯一来源；
用单一 Boot 自动配置入口注册定义，实例拥有自己的资源与生命周期。独立工具实现 `PluginTool`，并在
`contributions(PluginTool.class)` 中按声明顺序返回；宿主通过 `PluginToolService` 按调用者与 plugin ID 列出与执行，执行在快照租用期间同步调用，不自动重试。插件只能通过 scoped Context 读取该调用者的本插件凭据。共享 `OutboundDestinationPolicy` 对 Studio 发出的相关 HTTP 连接实施目的地授权：基于实际 DNS 结果校验全部地址，并将每次连接固定到同一次解析中获准的 IP。私网与特殊地址默认拒绝，管理员可用 `backendNetwork.allowedPrivateDestinations` 放行精确主机名或 CIDR。请求不自动跟随重定向；重定向目标只接受策略检查，不会被联系或获得原请求凭据。
产品域扩展按对应产品 SPI 实现，例如 Canvas Function adapter。最后在 Web 中选择 runtime 依赖，
验证 bean 装配、工具 Schema、去敏、失败/中断与资源预算。

Plugin 管理协议仅使用 `/api/me/plugins` 的列表/详情、配置写入、连接检查与认证操作。请求按登录主体的 user ID 读取或修改其本人配置；ADMIN 与 USER 对该路由遵循相同的本人作用域，不因管理员角色切换为跨用户管理。GET 与敏感响应显式 `Cache-Control: no-store`。
配置 Schema 与安全秘密投影由插件声明派生；每个秘密字段只投影 `{description, configured}`，绝不回读明文。
秘密更新仅支持 KEEP、SET、CLEAR。
无认证插件不提供登录操作；STATIC_KEY 通过配置接口更新密钥。
DEEP_LINK 的 prepare 请求为 `{region}`，返回 loginUrl 与单次 authAttemptId。prepare 在锁定配置行后
读取当前最新版本，持久化该版本、region、过期时刻及 authAttemptId 的摘要；同一用户的同名插件发起新 prepare 时才替换旧尝试。
complete 请求为 `{authAttemptId, callbackUrl}`：服务先在短事务中锁定配置行、核对版本与过期时间，
并将公开 handle 摘要原子替换为仅服务端持有的 claim 摘要；随后在事务外调用插件认证 handler。
handler 返回同 region 的有效凭据后，最终事务重新锁配置行，并要求 claim 摘要精确匹配、配置版本未变且尝试仍未过期，
才消费尝试并写入凭据。disconnect 同样先锁配置行，再删除认证尝试和凭据；未认领和已认领的尝试都失效，
凭据删除时同样推进配置版本；认证响应 no-store。新增交互需同步平台 DTO、前端和测试；管理 UI 见
[Plugin 设置](frontend.md#plugin-设置)。

### Plugin credential

`plugin_credential` 每个 `(owner_user_id, plugin_id)` 最多一行，载荷以明文 JSON 保存，数据库访问控制与备份加密是其保护边界；载荷不进入管理 API、日志、配置同步或模型上下文。写入替换凭据，以及保存配置但保留凭据时，都会切换 `generation`；普通后台刷新不切换代次。
插件实例携带绑定 `owner`、`plugin`、配置 `revision` 与凭据 `generation` 的凭据访问 scope。每次 `resolve()` 以一条查询读取该用户下对应插件的当前配置与凭据，核验配置 revision、generation 和认证 `contextFields`。没有匹配行时以 `NOT_CONNECTED` 拒绝，不回退到先前的快照。同一 generation 内，解析读取当前 version 与 status，因此后台刷新成功后能读取新凭据，刷新中、需重新认证、刷新结果未知或过期时则按对应原因拒绝。

凭据轮换、清除、断连或保存配置（即使保留凭据）提交后，旧 scope 的后续解析即失效；新租用按当前修订读取新状态。在途租用仍持有原实例直至释放，但不延长旧凭据的使用资格。

插件配置响应的 `credentialContextFields` 列出决定认证目标的普通字段。已有凭据时，更改这些字段须在保存请求中显式设置
`confirmCredentialReset: true`；即使同时录入部分新秘密，未重录的旧字段也会被丢弃，避免发往新目标。
静态密钥没有 region、过期或刷新时刻，不参与刷新扫描。
管理面状态只表达凭据在本地是否可用：静态认证在必需认证字段已录入时才是 `CONNECTED`，仅录入可选私有身份（或清除必需认证字段后仅留私有身份）显示 `NOT_CONNECTED`，刷新失败等故障如实上报。

刷新以短事务 claim lease（到期与租约有效性都以数据库时钟判定，且仅认领 `refresh_lease_token` 为空的候选行），每轮扫描前先将已过期的非空在途租约收敛为 `REFRESH_UNCERTAIN`；请求前核验 token、version 与有效截止时刻，
事务外只执行一次 renewal，再按所有者、插件、generation、token 与 version 完成。
只扫描已声明刷新器的插件，按最早 nextRefreshAt 安排，保存后唤醒，poll 是最慢兜底。
确定认证拒绝为 REAUTH_REQUIRED，确定未发或确定无效响应为 REFRESH_FAILED；
已发而无确定响应、过期在途 lease 为 REFRESH_UNCERTAIN（扫描间隙内租约刚过期的行在凭据读取与管理投影中同样按 `REFRESH_UNCERTAIN` 拒绝与展示），要求重新认证。
lease 只保证互斥，无法证明外部 exactly-once；不确定 renewal 保留停止自动重放的边界。
插件 HTTP 调用收到 401/403 时仅按本次快照的所有者、插件 ID、代号和版本 CAS 作废，保护并发轮换及删除后重建的凭据；网络失败不作废凭据。

### Plugin 资源端口

`PluginResourceGateway.resolveSessionResource` 使用执行上下文的 sessionId 直接校验 Session 引用，不查询 Harness 存储，
授权成功后签发短期 HTTPS 下载地址，缺上下文或引用直接失败。
`stageRemoteMedia` 对下载源只接纳 HTTPS，按共享 `OutboundDestinationPolicy` 校验实际 DNS 答案并将连接固定到同一次解析中已校验的地址；所有答案均须通过策略。源地址的私网及特殊地址默认拒绝，管理员可用 `backendNetwork.allowedPrivateDestinations` 按精确主机名或 CIDR 放行。HTTP 代理路径使用 CONNECT 固定到已校验 IP，并保留原 Host、TLS SNI 与证书校验。预签名 Storage 目标的 PUT 同样执行该目的地策略、DNS 全量校验与 IP 固定；因此部署也必须允许实际 Storage 上传目标。GET 与 PUT 都不自动跟随重定向；收到重定向时只对 Location 目标作策略检查，不连接该目标，也不转发凭据。有界流式落盘计算摘要并嗅探类型，校验媒体族后上传为 READY ResourceRef，失败删除临时文件并回收上传。
各内置插件的认证契约、配置 Schema、传输预算与恢复边界见 [Plugins](plugins.md)。

## 配置

### 配置同步

[`ConfigSyncController`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/configsync/http/ConfigSyncController.java)
挂在 `/api/me/config-sync`，始终以当前登录用户作为资产所有者：`GET` 返回 inventory，`POST /export`、
`POST /check-import`、`POST /import` 分别导出、只读预检查与确认导入；所有响应禁止缓存。
用户文档格式标记为 `kk-studio-user-config-v1`，顶层只接受 `providers`、`models`、`agents`、
`environments`、`plugins` 五类；系统设置由独立管理员入口处理。DTO 位于
[`platform/configsync/dto`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/configsync/dto/)。

Inventory 与预检查只返回引用和结果，不回传配置值。导出在单一只读数据库快照中沿依赖方向补齐选择，循环 Subagent 去重，不反向扩展；
只导出调用用户拥有的资产。文件按业务名称寻址，不含数据库 UUID、版本、运行态、Provider 凭据、注册令牌摘要、
MCP 环境变量或 headers，也不含插件秘密、凭据或受保护身份。LSP server 的 `env` 是普通配置值，随 Environment 的 `daemonConfig` 导出，不作为秘密剔除。Provider 等需要凭据的目标在预检查中列入
`credentialsRequired`，凭据须通过对应安全管理入口另行配置。

Provider、Model/Model Group、Agent、Environment 和已安装 Plugin 普通配置按可编辑字段导出。Agent 条目使用扁平
`driver` 形式：Builtin Agent 使用 `defaultModelName`、`variant`、`systemPrompt`、`tools`、`skills`、`subagents`；
local Agent 使用 `runtime`、`model`、`effort`、`nativeAgent`、`launchArgs`。Environment 条目包含 `name`、
可选 `note` 与普通 `daemonConfig`；它不迁移 Environment 身份或认证事实，MCP server 的 `env` 和 `headers` 会被剔除。
插件只含 `pluginId` 与普通值文本，不物化 schema 默认值，也不读取其他用户配置。

导入检查复用字段与 codec 校验，在只读计划快照上分类 `created`、`conflicts`、`skipped` 与
`credentialsRequired`，不写数据库。依赖沿 Provider→Model→Agent→Plugin 及 Agent→Subagent 方向求解；缺失或不支持的
依赖可形成跳过项，文件格式错误、缺必填、结构/类型/有效值错误则拒绝整份文件。条目未知字段可被列为跳过，已知字段仍按写入路径校验。
`daemonConfig` 在跳过判断前深度校验；缺失或携带旧安装形状、非法字段均硬拒绝，`note` 省略表示清空备注。

执行重新规划并按名称新增，不覆盖同名资产、不删除文件外配置。任何冲突都必须在导入请求中同时给出
`keepExisting: true` 与精确匹配本次全部冲突引用的 `confirmedConflicts`；已确认的冲突保留现有值，文件不写入这些资产。
有跳过项时还必须显式 `allowPartial: true`；此授权与冲突确认独立。Environment 同名冲突不改变现有卡片或其 UUID。
预检和应用共用 Local Agent 的 runtime 约束（支持的 runtime、`nativeAgent` 和 `launchArgs` 限制）。应用由交互式服务校验完整配置，写入失败整体回滚。插件凭据始终保留在本机安全存储中，导入不会创建、清除或恢复凭据。

系统设置由独立的管理员接口处理：`POST /api/platform/config-sync/system-settings/export` 与
`POST /api/platform/config-sync/system-settings/import`，文档格式为 `kk-studio-system-settings-v1`。
YAML 不携带 `backendNetwork`，包括出站 allowlist 和代理配置；导入保留目标实例现值，再通过现有设置服务校验和写入。

个人配置导入的 outbound preflight 对 Provider 目的地址执行校验；ComfyUI/OpenCLI 启用配置也在预检与应用时执行出站目的地校验。插件配置保存及运行时装配同样校验已启用的 ComfyUI/OpenCLI 目标，OpenCLI 连接检查也验证目标。不得通过 Config Sync 绕过出站策略。
产品操作、恢复范围与保密要求见[配置导入与导出](../operations/development-and-testing.md#配置导入与导出)。

### 在线设置与启动配置

[`SystemSettingsController`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/settings/http/SystemSettingsController.java)
挂在 `/api/platform/settings`，提供聚合 GET、编辑 schema 与 CAS PUT，直接返回资源；DTO 位于
[`platform/settings/dto`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/settings/dto/)，
时间字段为 `createdAt`/`updatedAt`（Instant），固定取值（如 `retryBackoffStrategy`）使用领域枚举。

在线设置由单行 `system_setting` 保存，包含 tool、aiRuntime、environment、backendNetwork、
storageMedia、mux、advanced 七个必需 section。strict codec 与 record 校验完整聚合，
`expectedVersion` CAS 后提交通知驱动权威回读，内存快照按 version 替换。设置保存后立即生效；
每个使用点从内存快照读取当前值，已经开始的调用继续使用启动时取得的值。`SystemSettingsSchemaProvider` 提供 UI 编辑 metadata。
`tool.maxOutputMib`（默认 16，范围 1–100）是所有工具单次调用输出大小上限，单位 MiB，按 1,048,576 字节换算。
aiRuntime 包含 `modelHttpRetryStatusCodes`（唯一可重试 HTTP 状态名单，默认 `[408,429,500,502,503,504]`，仅接受 400–599）、调用重试次数与退避、压缩保留量与 subagent 限额；Provider 可用同名字段覆盖该名单（null 继承、数组完全替代、空数组禁用 HTTP 重试）。
`storageMedia` 管理 Studio 上传有效期 `uploadExpiresSeconds`、S3 预签名有效期、请求图片档位与数量上限，以及 Canvas 媒体处理预算。Daemon Temp 独立采用固定策略：每张 Environment 2 GiB 配额、发布后保留 72 小时、每 30 分钟清理。Studio 按宿主发布的到期时间回收 Temp 回执。

mux 的 `stunUrls` 是必需数组，最多 16 个 `stun:` / `stuns:` URI，每个 URI 必须含主机名，端口可选；
完全相同的字符串只保留首次出现项并维持原顺序。空数组 `[]` 禁用公网 STUN；V1 默认使用 `stun:stun.cloudflare.com:3478`。
`mux_static_key` 是服务端秘密，不属于 HTTP 设置或 Config Sync 数据，不能通过这些边界读取或写入。

`backendNetwork` 统一提供 Backend 出站目的地策略与代理设置。`allowedPrivateDestinations` 是管理员维护的逗号分隔精确主机名或 CIDR allowlist：未列出的私网、loopback、link-local 与特殊地址默认拒绝；域名主机名项只授权该精确主机名解析出的私网地址，CIDR 按真实 DNS/IP 地址匹配。Provider/model、ComfyUI、OpenCLI、Mavis 及 Media staging 的目标使用同一策略；每次连接校验 DNS 返回的全部地址，并固定使用同一次解析中已通过检查的地址，避免重解析造成 DNS rebinding。Provider、ComfyUI、OpenCLI 与 Mavis API 仅接受可固定目标地址的直连路由。系统代理命中时请求会在发送前被拒绝；Provider 模型查询与回合失败会提示管理员把目标主机加入 `backendNetwork.noProxyHosts` 后重试，目的地校验仍然生效。这个配置冲突不自动重试，其公开诊断使用固定文案，不包含底层异常文本。Media staging 的 GET 与预签名 Storage PUT 可直连；配置 HTTP 代理且未命中绕过规则时，使用固定到已校验 IP 的 CONNECT 隧道。Storage 的私网目标也需要管理员放行。

`proxyUrl` 为无认证的 `http://host:port`，null 表示强制直连；`noProxyHosts` 为逗号分隔绕过规则，默认 `localhost,127.*,::1`，支持主机、域名后缀、IP、可选端口、`*` 与 IPv4/IPv6 CIDR（CIDR 只按目标 URL 中的数值 IP 逐位匹配，不为域名解析 DNS）。代理设置作用于允许使用该路由的 Backend HTTP 请求，不放宽目的地策略，也不回退宿主代理环境。Provider 和插件请求均不自动跟随重定向；插件检查响应中的重定向目标，但不建立连接或转发凭据。保存设置后新请求读取新策略，已开始的请求继续使用其当前策略与连接。Daemon 的代理只来自各自卡片的 `daemonConfig.proxyUrl`，Backend 设置不会下发给 Daemon；浏览器的网络策略独立。

部署级设置由各 `@ConfigurationProperties` 定义，进程启动时装配：

| 前缀 | 用途 |
| --- | --- |
| `kk-studio.harness.dispatcher` | claim/handoff 容量、lease、poll 与拒绝 |
| `kk-studio.harness.execution-admission` | model/tool 本机并发 |
| `kk-studio.harness.runtime` | worker 开关 |
| `kk-studio.storage.s3` | S3 端点/凭据/bucket、公网 endpoint 映射与单次写/控制请求硬超时 |
| `kk-studio.storage.maintenance` | 后台轮询、过期上传对象清理 lease 与对象墓碑重试/退休余量 |
| `kk-studio.storage.media` | ffprobe/ffmpeg 可执行文件、临时目录与单次媒体处理硬截止 |
| `kk-studio.plugins` | 凭据刷新节奏与 Plugin 资源端口预算 |
| `kk-studio.cluster` | 节点注册、节点间内部认证与内部流量 TLS 信任（`ssl-bundle`） |

节点证书与内部信任另外使用 Spring Boot 自身的 `server.ssl.bundle` 与 `spring.ssl.bundle.*`，它们不在上表范围内，
配置方式见[部署与运行](../operations/deployment.md#多节点内部-tls)。

应用模块各自拥有部署参数：`kk-studio.canvas.function.runtime`
属于 [Canvas](canvas.md#部署参数)。

以下网关与传输层协议参数由核心常量持有；对外 IDE 源的配置见[部署](../operations/deployment.md#studio-与-ide-origin)：
- Daemon 连接与控制面：`/ws/daemon` 使用 Noise IK 的 Mux WebSocket；`control` 承载管理消息，`capabilities` 承载能力协商与业务控制。优先级 1 的 `ide-http` 使用有界参数头转发 HTTP 状态、响应头和响应体；浏览器端到端 IDE 数据使用 `ide-data`。注册和活动连接由 Platform 会话与租约服务管理。
- 独立 IDE 源网关：路由与端点（`ROUTE_PREFIX = "/ide/"`、`BOOTSTRAP_ENDPOINT = "/__ide/bootstrap"`、`SESSION_ENDPOINT = "/__ide/session"`）、Cookie 与会话有效期（`SESSION_COOKIE_NAME = "kk_ide_session"`、`12h`）以及请求超时与头上限（`DEFAULT_REQUEST_TIMEOUT = 5m`、`DEFAULT_CONNECT_TIMEOUT = 10s`、`MAX_HEADER_BYTES = 64 KiB`），见 [`IdeGatewayConstants`](../../apps/ide/src/main/java/fun/fengwk/kkstudio/ide/gateway/IdeGatewayConstants.java) 与 [IDE](ide.md)。

默认值和完整字段以对应配置类及
[`SystemSettings`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/settings/SystemSettings.java)
为准；部署输入与 secret 管理见 [部署与运行](../operations/deployment.md)。

## 测试入口

[`platform/runtime/src/test`](../../platform/runtime/src/test/java/fun/fengwk/kkstudio/platform) 按上述子域组织：
依赖方向与表归属由 [`check.mjs`](../../scripts/dev/verify/repository/check.mjs) 统一检查，Catalog/Settings 检查 CAS 与 codec，
orchestration 检查 owner 事务与锁序，gateway 检查 admission、门控和终态，
storage 检查引用转移、对象清理与回滚，environment 检查路由围栏与同步。
Harness 的定向入口：

- [Store 测试](../../platform/runtime/src/test/java/fun/fengwk/kkstudio/platform/harness/store/) 使用真实 PostgreSQL 契约，
  包括 `PostgresqlHarnessSchemaTest`、事务与并发测试、`PostgresqlEntryPathCacheTest`、
  Entry 窄查询、深删除、Invocation 和 Work/通知测试；数据库由 Testcontainers 提供。
- [Dispatcher 测试](../../platform/runtime/src/test/java/fun/fengwk/kkstudio/platform/harness/dispatch/)
  覆盖生命周期、drain、handoff 与配置，包括拒绝和停止边界。
- [Realtime 测试](../../platform/runtime/src/test/java/fun/fengwk/kkstudio/platform/harness/realtime/)
  覆盖 codec、sink/source、缓冲、分块与资源释放、回拉保序、关闭围栏和 RESYNC。

中立 kernel fixture 来自 Runtime test-jar，Builtin 私有模型契约与 fixture 来自 Builtin test-jar；
`FakeAgentDriver` 的进程内私有状态不参与数据库事务。
真实设施测试基座、执行命令和覆盖率入口见 [开发与测试](../operations/development-and-testing.md)。

上级：[系统设计](../system-design.md)。相关文档：[Web](web.md)、
[Schema](schema.md)、[Harness Runtime](harness-runtime.md)、[Canvas](canvas.md)、[IDE](ide.md)。
