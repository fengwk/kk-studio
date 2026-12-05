# Platform 模块

`platform-runtime` 组合领域端口与外部设施，为 Web 提供 Catalog、Interaction、Storage、
Environment、Settings 和 Harness 用例。它负责跨资源事务、实时配置解析和执行网关；
执行状态机见 [Harness Runtime](harness-runtime.md)。
[Workspace](workspace.md)、[Canvas](canvas.md) 与 [IDE](ide.md) 是建立在平台之上的应用，平台从不依赖它们；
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

`POST /api/auth/login` 登录后设置 `studio_session` Cookie，有效期 30 天，属性为 `HttpOnly`、`SameSite=Strict`、`Path=/`，`Secure` 随请求是否为 HTTPS。会话凭证是随机 bearer token，数据库只保存其 SHA-256 摘要；服务端每次请求检查账号启用状态与会话有效期。登出删除当前会话并清除 Cookie；改密保留当前会话、撤销该账号其他会话，管理员重置密码或停用账号会撤销其全部会话。

`StudioAccountFilter` 保护 `/api`、`/ws/client` 与 `/ide`。除登录接口及 Environment 安装/卸载脚本的 GET/HEAD 外均需有效会话；写 API 与 WebSocket 握手要求精确同源，API 响应禁止缓存。`/api/users`、`/api/admin/workspaces` 及多数 `/api/platform` 操作要求 ADMIN；用户上传和只读 Agent、Model、Environment 摘要目录不要求管理员角色。管理员可管理所有空间元数据和成员分配，但管理权限不授予内容访问：工作台内容只对对应空间成员开放，管理员也须显式成为成员。账号停用时，该账号启用中的空间定时任务一并暂停。

[`PostgresqlPersistenceConfiguration`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/persistence/PostgresqlPersistenceConfiguration.java)
提供 PostgreSQL 异常翻译器，Boot 自动配置的 `JdbcTemplate`、`NamedParameterJdbcTemplate` 和
`JdbcClient` 共用它。Harness Store 事务核心与实时管道直接使用 `JdbcTemplate`，
其余普通 SQL 使用 `JdbcClient` 命名参数与显式 `RowMapper`；异常翻译固定唯一数据库产品
`PostgreSQL`，保留 Spring 的 SQLState 分类，不在故障期间取连接读取元数据。

链路追踪采用 Spring Boot 4 官方 Micrometer Tracing（OpenTelemetry 桥接与 W3C 上下文传播）。

## NotificationBus

Common 定义通用发布与订阅契约，Platform Runtime 提供 `PostgresNotificationBus`。通知是尽力而为的跨节点提示，不承载业务事实；订阅方通过 resync 回调重读数据库事实。发布在当前事务中登记，提交后发送，回滚不发送。重复 resync 请求会合并；连接重建或检测到通知缺口时触发订阅方 resync，但无法保证识别所有静默丢失。

实现使用两条 LISTEN 连接：高频 `harness_realtime` 与 `harness_stream_catchup` 由专用连接承载，所有其它控制类 topic 共用另一条连接。Work dispatcher 的周期 poll 保持启用，通知只降低唤醒延迟。

Work 和 Harness 通过总线发布；系统设置、Environment、Plugin 配置及 Workspace / Canvas 失效在各自写入事务中直接发布 PostgreSQL 通知，接收都走总线。

## 按用例定位源码

| 目录 | 入口与职责 |
| --- | --- |
| [catalog](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/catalog) | Provider/Model/Agent、Git Skill Package、MCP Server/Tool 的名称寻址与 CAS；每个实体一个包，以 record、`JdbcClient` Repository（SQL、行锁与 CAS）和 Service（校验、引用保护与 DTO 投影）为主；`catalog/model` 另含模型配置的严格 codec、组配置与其能力派生、Variant 解析 |
| [harness/model](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/model) | Provider 解析、资源物化、Model admission 与流式网关 |
| [harness/dto](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/dto) | Harness HTTP 请求/响应 DTO：command、target 与用户消息均为 `type` discriminator 的 sealed union；固定取值使用最终枚举，实体创建/更新时间字段为 `createdAt` / `updatedAt`，事件时刻使用各自语义化名称 |
| [harness/http](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/http) | Harness HTTP 边界：`/api/harness` 下的命令、Thread、模型请求调试与历史 Provider 请求；UUID/枚举参数类型化，命令接受返回 202 |
| [catalog/tool](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/catalog/tool) | `RuntimeToolCatalog` 聚合静态与 MCP 工具，提供工具目录查询 |
| [catalog/mcp/client](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/catalog/mcp/client) | MCP Streamable HTTP client：单一 deadline、调用级取消与结果映射 |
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
| [harness/read](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/read) | Skill URI、Session 授权 Blob 文本、本地路径路由与文本窗口 |
| [agenttask](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/agenttask) | 子代理与独立任务的票据接受、结果观察与按 Thread 停止 |
| [orchestration](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/orchestration) | 通用执行编排：命令接受、空闲分支与复制、Session 深删除；资源归属与授权由 Workspace 的 `ResourceOwnership` 和 Platform `ResourceAccess` 协作 |
| [interaction](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/interaction) | 人工输入/审批与只读环境等待的统一投影、人工提交 |
| [storage](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/storage) | 上传、Blob owner 引用、S3、媒体探针与预览、耐久对象清理 |
| [environment](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/environment) | Environment CRUD、注册令牌、路由租约与宿主信息 |
| [cluster](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/cluster) | 跨节点基础设施：`cluster_node` 注册与心跳租约、owner 路由、内部 HMAC 认证与共享 [`ClusterHttpTransport`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/cluster/ClusterHttpTransport.java)；短 HTTP 请求用于 IDE 元数据、Environment 运行态与实时 payload 回拉 |
| [pluginhost](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/pluginhost) | 插件宿主：PluginProperties、安全管理面、凭据存储/刷新与资源传输实现；纯 SPI 契约在 [Platform Plugin API](platform-plugin-api.md)，与宿主包名隔离 |
| [settings](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/settings) | 全局设置、严格 codec、编辑 schema、版本快照与运行时现读的全局代理装配 |
| [configsync](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/configsync) | `ConfigSyncService` 编排八类配置的 YAML 读写、依赖闭包与导入 |
| [harness/realtime](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/realtime) | 实时订阅、PG 通知与 oversize payload 缓冲/回拉；节点间 HTTP 传输由 `platform.cluster` 共用能力提供 |
| [events](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/events) | 各模块共享的进程内订阅结果 `SourceSubscribed`：订阅瞬间的 ack 游标与释放句柄；注册、投递与失效分发容器在 `platform.notification`，本包不含领域事件语义、持久化或 LISTEN |
| [i18n](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/i18n) | 请求 locale 的用户可见消息解析 `MessageService`；资源包随本模块发布，中英文缺键回退固定 |

Harness HTTP DTO 的 wire 契约由
[`HarnessHttpDtoContractTest`](../../platform/runtime/src/test/java/fun/fengwk/kkstudio/platform/harness/dto/HarnessHttpDtoContractTest.java)
锁定：sealed union 的 discriminator 与 explicit null、固定枚举、最终字段名，以及请求未知字段的 fail-closed 行为。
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
[`builtin/store`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/builtin/store/) 适配 Builtin 模型状态与行映射，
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
`platform.notification` 的 `SubscriptionFanOut`、`VersionNotificationHub` 与 `NotificationInvalidationHub` 只提供与业务无关的注册和
分发语义；channel、payload 与事件类型由各生产方定义，Canvas 与 Environment 的失效源也组合它们，不经过 Harness 契约。

### 事务边界与锁序

[`PostgresqlHarnessStore`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/store/PostgresqlHarnessStore.java)
在每个回调外层开启 `READ_COMMITTED`、`PROPAGATION_REQUIRED`、名为 `harness-store` 的事务；
同一 Store 实例用 `ThreadLocal` 拒绝嵌套事务，加入调用方外层事务时由外层决定最终提交。
[`PostgresqlBuiltinHarnessStore`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/builtin/store/PostgresqlBuiltinHarnessStore.java)
将 Builtin 私有事务视图装配到同一事务核心；Thread 深删除由 Driver 中立的 `DriverThreadDeletion`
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
同事务内基于缓存父路径派生新 Entry 可避免重复 CTE。关闭句柄清空缓存，
删除 Entry 或 Session 时按 Session 驱逐。冷查询的 `loadCurrent` 只回溯并返回分类所需锚点；
`isAncestor` 命中候选或 ROOT 即停；`loadPathMetrics` 在 SQL 聚合标量，
三者都不把部分结果写入完整路径缓存。`loadSlice` 从 head 回溯至游标或 ROOT，
游标不在祖先链上时返回完整链。完整路径已缓存时上述读取复用缓存。

完整路径按 ROOT 到 head 排序；只追加写入、同 Session 父子外键与非 ROOT 父约束保证父链终止，
CTE 不另做环路检测。`findRoot` 优先使用缓存，未命中时经唯一 ROOT 索引点查并缓存。
`loadCurrent` 的冷查询仅返回 head 和分类锚点；控制 Entry 为 NOTIFICATION、SETTINGS、FORK、NATIVE_COMPACTION，
COMPACTION 是回合，其 settings 不参与真实模型，已关闭 Turn 引用必须位于当前祖先链。
`isAncestor` 包含 head 自身，未知候选或其他分支返回 false；`loadPathMetrics` 只聚合
INPUT/CONTINUATION 轮次和 assistant tool call，排除 COMPACTION 与 STOP。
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
wake_version；认领后存在新 wake 时保留较早的 available_at。Workspace 定时规则不另存下一次到期列，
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
| `fun.fengwk.kkstudio.platform.daemon.protocol` | protobuf binary：单一 `control.proto` 生成类型、四字节成帧、领域映射与 `ControlProtocolValidator` 应用层语义校验；覆盖 SETTINGS（含资源预算）、调用、恢复、上传、更新、IDE 元数据与 426 `UpgradeRequired` 载荷 |
| `fun.fengwk.kkstudio.platform.daemon.server` | 会话、调用、transfer、IDE 通道与围栏裁决；外部 I/O 通过 transport、lease、registration、ticket 端口接入，不引入产品 DTO 或框架 |
| `fun.fengwk.kkstudio.platform.daemon.tunnel` | 本节点隧道、HTTP 交换与 WebSocket 隧道（RFC 8441 extended CONNECT）端口及值对象；不选择传输引擎。测试 fake 使用零缓冲 rendezvous 与 16KiB 分段，通过 daemon-server test-jar 复用 |
| `fun.fengwk.kkstudio.platform.daemon.transport` | 基于 Jetty 12 的传输实现：`WebSocketEndPoint`（单槽 demand 驱动 backpressure、flush 模式缓冲维护）、`DaemonHttp2ClientSession`（HTTP/2 会话生命周期、15s PING/30s ACK 超时、GOAWAY 状态与优雅终止）、`DaemonControlStream`（`POST /control` 封帧、256 帧/16 MiB 预算与 BUSY 背压、10s 超时）、`DaemonEnvironmentTunnel`（流式 HTTP 交换与 RFC 8441 扩展 CONNECT 双向字节管道） |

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
当前用户及根过滤条件下的完整可见待处理数，不是当前页长度。待办来源以 `source.kind` 区分：
成员空间任务为 `WORKSPACE`，系统插件任务为 `AGENT_TASK`。Harness 批量解析候选执行根及其 Session，
再由 Workspace 按去重后的 Session ID 批量查询放置空间和当前用户成员关系；未放置与已放置但非成员
保持可区分。只有持久事实证明目标属于系统创建时标记为 `PLUGIN_TASK` 的执行根，且根 Session 未放置到产品空间，
才允许管理员处理该插件任务；普通孤立 Session、已放置但非成员、归属缺失或查询失败均不构成例外。
查询不加载成员名册，显示名称不参与权限判断。分页可扫描并过滤不可见候选，对外游标只取最后一条可见项，且仅在确认还有可见项时返回；`freshnessAt` 只反映可见等待的变化。工具快照还独立批量读取当前 Work 的
`requiredEnvironmentId`、`requiredEnvironmentName`、`waitingForEnvironment` 和
`environmentWaitFreshnessAt`，不从聚合卡片反推调用。名称沿 Work 冻结身份读取环境目录，
与 Thread 当前环境选择无关；时效边界只取该 READY 环境调用未来的有效 READY 连接租约、
Work 可领取时间和执行租约的最小值，不使用全局交互截止点。非 READY、server-side
或无未来边界时不定时。这四项是读取时 sidecar，不属于 Thread version 所保证的
durable 快照，到期后同 version 重新 GET 会自然变化，无额外持久写入。

数据库 `environment_changed` 同时失效环境与交互查询；channel 与订阅入口由
[`EnvironmentChangeNotifications`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/environment/EnvironmentChangeNotifications.java)
定义，写侧在同一事务内投递。连接认领、READY（包括宿主信息）、断线、释放及运维事件等事实变更仍在写事务内发布；围栏失败不发布，
发布失败回滚对应状态写。心跳仅在既有 owner/token/有效期围栏下持久续租 `last_seen_at`
和 `lease_until`，纯续租不产生即时失效提示。心跳中若携带实质变化的运行态，或独立运行态消息
改变该状态，会先更新会话快照，再在有效 READY 租约的行锁下发布通知；重复、过期或仅
revision 不同但状态内容相同的快照不发布。发布失败或围栏失效使会话关闭，不静默忽略。

租约自然过期没有数据库写事件，因此交互页附带 `freshnessAt`：未来 READY 环境租约、
可领取时间或 Work 执行租约可能改变等待投影的最早时刻。前端在此时刻加 250ms 宽限后
安排一次交互查询失效；若回读发现租约已续期，则按新截止点重新安排。同一已消费截止点
不重新排任务，不新增浏览器定时器或通知通道。

## Catalog

Provider 与 Agent 以不可变 `name` 寻址。Provider 的 `name` 与 `providerType` 只在创建时设置，
更新请求不携带二者；换协议必须新建 Provider，再让模型改指向它。MODEL 与 MODEL GROUP 共用全局唯一的逻辑 `name`
命名空间，并以 `type`（`MODEL`/`GROUP`）判别：MODEL 另以 `providerName` 指向 Provider，用独立的 `modelId` 保存发往上游的 wire
模型标识；GROUP 只保存有序成员、`fallbackStatusCodes` 与 `cooldownSeconds`，不得携带
`providerName`、`modelId` 或单模型配置。两类资源都通过 `/api/platform/models` 创建和查询，
PUT/DELETE 使用 `/api/platform/models/{*name}`；列表直接返回数组。名称可以包含斜杠，客户端必须把逻辑名作为
路径 tail 按 `/` 分段编码，保留层级分隔。变更携带 `expectedVersion`。PUT 整体替换可编辑属性；MODEL 更新请求体的 `name` 支持改名，同一事务更新
引用，任何 CAS、类型变更或引用校验失败整体回滚。删除 MODEL 前校验 Agent 与 GROUP 入边，
删除 GROUP 前校验 Agent 入边；Builtin Agent 引用由应用在持有模型行锁的同一事务中校验和更新。

GROUP 的成员顺序就是 Fill First 顺序，成员只能是 MODEL 且其 Variant 必须已在该 MODEL 声明；
禁止重复成员和嵌套组。`fallbackStatusCodes` 是必需但可为空的 HTTP 400–599 集合，元素去重；
`cooldownSeconds` 是必需的非负整数，0 表示仅本次逻辑调用继续下一成员、不写跨调用冷却。
冻结的组版本隔离成员列表与冷却状态，调用开始后的组更新不混入本次调用。GROUP 的公开
`config` 只是成员能力的只读派生摘要：上下文/输出取最小值（输出再受上下文约束），工具与推理
能力取与、输入模态取交集；它不包含组级 pricing、variants 或 defaultVariant。
Agent 被其它 Agent 的 subagents、插件普通配置、Workspace 默认设置、Session 或定时任务引用时不能删除，返回 `409 RESOURCE_IN_USE`。前两类引用在 Catalog 删除事务内核验；Workspace、Session 与定时任务由数据库外键约束并发写入。

Provider credential 通过创建请求的可空 `SecretUpdate`（只接受 `SET`）或 PUT 的必填
`SecretUpdate`（`KEEP`/`SET`/`CLEAR`）写入，常规响应只给 `{configured}` 安全投影；配置同步导出显式包含原值。`promptCacheRetentions` 由 `providerType` 派生且只读。运行时类型取自
[`ProviderType`](../../harness/model/src/main/java/fun/fengwk/kkstudio/harness/model/provider/ProviderType.java)：
`openai`、`openai_responses`、`anthropic`、`google`，按精确 wire value 解析。`GET /api/platform/models/capabilities?providerName&modelId` 以 Provider 当前协议与端点、草稿 wire model ID 返回缓存选项、已知 TTL/写入倍率、默认档位及 `promptCacheState`（可配置、上游管理、由端点决定或不支持）；查询不要求先保存模型。模型创建、更新和配置导入均要求每个 variant 使用当前能力返回的可选档位；没有可选档位时，只接受能力返回的默认档位。切换 Provider 或模型后，编辑器保留草稿值，由用户明确选择有效档位；新变体使用当前默认档位。
Provider 改址时，PUT 拒绝使已保存模型的档位失效的地址；配置同步的检查与导入按最终配置校验，可在同一份 YAML 中更新端点并修正受影响的模型。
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

models.dev 目录导入只填入可无损转换的 token 价格与规则；`web_search` 等非 token 附加费用不计入并显示提示。
无法等价转换的 token 价格会使整份候选价格保持未定价，不以零价替代；非 token 附加费用只给出提示。
由于不感知上游请求地区，含 `region` 条件的倍率规则（包括嵌套组合）整条忽略，保留基础价、
TTL 缓存价和其他有效倍率，并提示统计费用可能低于实际账单。其他未知定价字段或条件、
非法价格与倍率仍拒绝整份候选价格；`region` 规则不支持。价格不支持的候选仍可填入其他模型信息，
并保留已有价格，不用零价覆盖。

Agent 定义以 `execution: {driver, settings}` 选择执行后端，格式与 Thread 的
`ExecutionSelection` 相同。写入和导入预检先根据实际注册的 Driver 校验 settings；
当前提供 `builtin`，其 settings 精确为 `{modelName, variant}`，`variant: null` 表示
使用单 MODEL 的默认 Variant，GROUP 不允许指定组级 Variant。Builtin 适配在写事务中
锁定并校验模型和显式 Variant；模型改名仅更新指向它的 Builtin Agent 并推进其版本，
模型或 Variant 被引用时阻止删除，不解释其他 Driver 的 settings。
Agent 的 `config` 另保存工具名、`SkillRef(packageName, name)` 和 subagents；工具候选和
Skill 引用在写入时校验。子 Agent 使用执行根当前 Environment。

Agent 没有系统持有的所有权类型：目录中的每个 Agent 都由用户创建、编辑与删除，`execution` 必须配置。

### Git Skill Package

每个 Package 保存不可变 `packageName`、当前 `packageVersion` 及其 Skill 列表。
Git 渠道另保存不可变 repository URL、可编辑的检查 branch、最近检查的 `headCommit` 与检查结果；
Git 渠道的 `packageVersion` 是发布的 commit SHA。
Package 名和 Skill 名均为 1–64 个小写字母或数字，以单个连字符分隔。
根目录 `<name>/SKILL.md` 的 frontmatter 名称必须与目录一致；description 去掉首尾空白后为
1–1024 个字符，允许换行；
路径和符号链接保持在仓库树内。正文和附属文件由 Git 保存。

创建发布当时 branch 的 exact HEAD；Check 只更新观察事实，不推进 CAS 版本。
描述与 branch/令牌都是可编辑事实：编辑命中 `expectedVersion` 后把 CAS 版本推进一次，同一请求同时改多项也只加一，
陈旧卡片统一得到 version conflict。发布要求
`targetCommit + expectedVersion`，target 必须等于最近检查的 `headCommit`，
校验全部 Skill 与 Agent 引用后原子替换当前版本和 Skill 列表。
检查失败保留已发布内容；详情返回检查时间、错误与 `updateAvailable`。

发布时使用临时 bare 仓库浅拉取目标 commit 并生成 Skill 归档，完成后立即清理临时仓库，
平台服务端不保留本地 Git 缓存。
系统提示按 Agent 技能配置顺序列出名称与描述；正文与附属文件不在规划期下发，`load_skill` 按需从归档取出，
归档内的单个文件也通过 `resource://skills/<package>/<version>/<skill>/<relativePath>` 由 `read` 读取
（见 [Resource URI 与 Session 持有](#resource-uri-与-session-持有)）。

### MCP server 与运行时工具目录

Server 以不可变 name 寻址。列表是有界配置集合，直接返回全部摘要（enabled、timeout、发现状态、
工具数与版本）；详情额外返回 URL，headers 只以 `{configured}` 事实出现，变量占位符在服务端解析前保持原样。
headers 作为整体秘密：创建时省略即无 header，只接受 `SET`；更新时字段必填，`KEEP` 保留、`SET` 整体替换、`CLEAR` 清空，`SET` 的值是 header 映射的 JSON 对象文本。整值环境变量占位符 `${VAR}` 仅允许引用 `KK_STUDIO_MCP_` 前缀的宿主机环境变量，非该前缀的占位符在 CRUD 保存、配置同步导入、工具发现与调用解析阶段均按校验错误拒绝。
列表在一次语句中读取全部 Server，工具数另以一次分组查询获取，未发现工具的 Server 计数为零。
`discovery_status` 只有 `UNVERIFIED` 与 `AVAILABLE`：创建/更新重置为 `UNVERIFIED`，成功发现置为 `AVAILABLE`；
主动发现遇到上游故障时返回 `502 upstream_failed`，保留既有状态与工具行；输入校验失败仍返回 `400`。
发现先在事务外完成 HTTP 握手、`tools/list` 与 schema 校验，再锁 server、校验版本、
原子替换该 server 的工具行；失败保留整批旧目录，Agent 引用保护仍生效。

[`RuntimeToolCatalogConfiguration`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/catalog/tool/RuntimeToolCatalogConfiguration.java)
发布动态 `McpToolCatalog`，Web 组合根把它与 `PluginCatalogRuntime` 组合为唯一的 `RuntimeToolCatalogSource`。
每次租用钉住插件运行时的当前快照，同时一次读取 MCP 的 planning 与 selectable 事实，冻结为不可变目录；后续查找不再读库。
重复模型可见工具名使查询失败关闭。MCP 可选面要求 server enabled 且 AVAILABLE；
查找面按已持久化工具行返回定义，调用前再复验 server 状态与归属。
远端 MCP 工具使用 `EnvironmentSupport.NONE`、`NON_IDEMPOTENT`，deadline 覆盖初始化和调用。

执行网关从当前租用取回 binding 冻结的工具，逐项校验完整定义、贡献身份与 requirements，
不会按当前同名工具替换旧执行语义。工具所属插件已停用或移除时，调用以确定性失败返回模型：
说明工具已不可用且未执行，建议不用它继续或询问用户；定义已变化时说明工具在规划后发生变化，
提示重新调用（下一轮使用当前定义）。MCP 工具同样按现读定义校验。
准入后，目录租用与并发租约只在终态决议提交之后、工具执行体返回（或抛出）之后释放；
取消表现为对执行线程的 interrupt，不会提前回收仍被访问的插件实例。取消先于执行体开始时不会调用工具。

### MCP client

[`catalog/mcp/client`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/catalog/mcp/client/) 用官方 MCP Java SDK 的同步 Streamable HTTP client
适配为平台自有的配置、工具定义与结果，供发现与执行共用，公共签名不出现 SDK 类型。
[`McpClientFactory`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/catalog/mcp/client/McpClientFactory.java) 是唯一构造入口：
固定 client protocol version，使用 JDK HttpClient 的 Streamable HTTP 传输，不启用调用结果 schema 缓存，不同 client 不共享远端会话；
初始化在独立线程完成，超时、构建失败或交接竞态都不会留下半开的连接。

时间预算只有一个：[`McpDeadline`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/catalog/mcp/client/McpDeadline.java)
保存绝对截止时刻，同一实例依次交给 factory 与 `listTools` / `callTool`，初始化花掉的时间从后续阶段扣除，没有无预算的形式。
[`McpCancellationToken`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/catalog/mcp/client/McpCancellationToken.java)
只结束本次调用的本地等待（取消该调用的 worker 并中断其线程），绝不关闭共享 client。每个 client 至多 64 个真实 worker，
交接不排队，池满或已关闭时立即抛 `McpException`，不挂起调用方。
调用级取消不表示远端工具已经停止；SDK 在途请求可继续等待服务端响应或请求超时，不以销毁共享 client 取消其他调用。

失败分两类：工具自身以错误结束映射为可读的 `McpToolCallResult.errorText`；只有连接或协议失败才抛
`McpException`、`McpTimeoutException` 或 `McpCancelledException`，上层据此决定保留还是重建 client。
[`McpResultExtractor`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/catalog/mcp/client/McpResultExtractor.java)
把官方 SDK 的 MCP content 映射为 Common 的内容单元，统一使用 Jackson 3；普通 content 优先，仅在 content 为空时把结构化结果写成可读 JSON，`_meta` 中的业务详情单独保留，
文本与二进制内容共享单次响应 64 MiB 累计预算，结构化内容另受单条 JSON 上限约束。传输报文预算容纳内容最坏六倍 JSON 转义和单条 JSON 大小的信封余量，JSON 字符串读取上限与报文预算对齐，不用 SDK 的默认限制缩小内容预算。
业务详情无法编码时回退为空对象并记录告警，只输出阶段与异常类型，不记录元数据内容。
入参要求严格 JSON object，重复键或尾随内容在本地拒绝，不交给服务端偶然实现；远端工具的 `inputSchema` 也必须是 JSON object，非法形状使发现失败，不归一化为无参数工具。
[`RemoteMcpConfig`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/catalog/mcp/client/RemoteMcpConfig.java)
的 `toString` 只输出 URL 长度与 header 数量，因为 URL 可能内嵌凭证。

## 命令接受、产品归属与派发

[`HarnessCommandAcceptanceOrchestrator`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/orchestration/HarnessCommandAcceptanceOrchestrator.java)
在同一物理事务内接受命令：`createSession` 供 Workspace 创建 Session 并接受首条命令，`acceptOnThread` 供既有 Thread 续写；附件物化与引用转移纳入接受事务。分支与复制由 Workspace 调用 Harness 的空闲分支入口。深删除由工作区先处理归属，再由 Harness 按锁序删除 Session 执行闭包并释放 Blob 引用。

Workspace 通过 [`ResourceOwnership`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/orchestration/ResourceOwnership.java) 提供按 Session/Canvas 批量查询放置与成员关系的窄端口，平台 [`ResourceAccess`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/orchestration/ResourceAccess.java) 统一校验资源访问。Harness 提供批量执行根与 Session 定位，不查询成员表；Workspace 承担空间放置及当前用户成员查询。工作区 HTTP 负责空间内资源创建、重命名与删除；Harness HTTP 承接 Thread 快照、执行控制和 Session 附件访问，不提供 Session CRUD。



Runtime 在 Gateway 本地准入通过后，于自己的 lease 所有权短事务内持久 `READY -> RUNNING`，提交之后才执行 Provider / Tool 调用，不反查 owner 或产品事实，也不存在产品侧派发门禁。需要终止在途 Run 时由业务显式调用 Stop；工具权限、preflight / 审批 / YOLO 与 Gateway 容量准入仍在各自边界生效。

## Model 与 Tool 执行

`DatabaseAgentTurnContextResolver` 每个 live turn 只租用一次工具目录，解析 Agent、Environment、工具、Skill、
subagent 与 system instruction，形成与模型无关的 `AgentTurnContext`。`DatabaseTurnResolver` 只在这份快照上规划 Model、Variant、
模型组、压缩、缓存与输出预算；它不查询 Thread 的工作区归属，也不据此覆写 Environment 或注入工具；工具与身份上下文由 Agent 配置和执行请求明确提供。缺失引用返回规划失败，唯一例外是模型：branch 设置的 Model 已被删除或改名时，
本回合改用当前 Agent 的默认模型（variant 优先沿用原值，否则取 Agent 声明的 variant 或模型默认 variant），
并在 `TURN_START.fallbackModel` 记录实际型号供界面提示与计价；branch 设置本身不被改写，默认模型也不可用时拒绝本回合。
设置的 variant 已从模型中移除时，同一模型改用自身默认 variant。Agent 与 Environment 失效一律停止，不做回退。
`NONE`、`ROUTED` 与 `REQUIRED` 工具都进入模型工具面；未选 Environment 时 `REQUIRED` 以无环境 binding 声明，
调用返回确定性的 needs-Environment 未执行结果。配置 Skill 时加入统一 `read` 与内部 `load_skill`，
subagent allowlist 非空时加入内部 `task`。System prompt 按实际工具、Environment、Skill 与
subagent 生成，并保留稳定具名 sections；技能按 Agent 配置顺序列出名称与描述，不依赖 Environment 的连接或安装状态。
每条 Thread 路径以 `SYSTEM` Entry 保存初始 prompt、模型可见 client-tool 定义与 vendor-hosted-tool baseline，后续 prompt 或工具定义变化作为 append-only delta 与使用该上下文的 `TURN_START` 同事务提交；无变化复用既有基线，分支继承其路径上的上下文。Claude capability 开启且 baseline 含 client tools 时，请求始终启用 deferred-tool lane，在 tools 末尾追加 encoder-only placeholder 并保持此前工具前缀可缓存；其中变化以有序 system messages 表达，其它协议按具名段落的当前值生成顶层指令，不追加已替换的历史正文。段落按名称自然排序，只有名称或正文变化才生成增量，JSONB 的键重排不触发更新。历史工具调用与结果始终按已存记录投影，不因当前 Environment 或 binding 变化而改写。
规划期冻结 variant 的缓存留存档位，执行期以该档位及本次 Session UUID 构造缓存控制；压缩使用 `aiRuntime.compactionModel` 选定模型的 variant，后续配置更改不影响已冻结调用。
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

统一 `read` 按 path 路由。`resource://files/<uuid>` 的受管 Blob 必须由执行上下文中的 Session 持有引用，`resource://skills/...` 读取当前版本归档（见 [Resource URI 与 Session 持有](#resource-uri-与-session-持有)）；权威 MIME 为 `image/*`/`audio/*`/`video/*`/`application/pdf` 时走媒体路径：在读取任何内容前，用 `TURN_START` 冻结的消费者媒体能力与 MIME 及内联预算校验，不支持则明确失败；通过后返回指向同一已授权 Blob 的真实媒体（不是上传成功文本），由 Provider 物化进模型。读取预算覆盖 S3 握手和响应体。本地文件与受管 Blob 共用 [`TextReadWindow`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/read/TextReadWindow.java)：`offset` 与 `column_offset` 从 1 起，至多 2000 行、60000 个码点，受管 Blob 流扫描到 EOF 以给出准确的截断结论，但只保留窗口正文；非文本判定沿用 Daemon codec 的二进制规则：前 8000 字节内的 NUL 字节报二进制文件（`read supports text files, directories and supported media.`），8000 字节之后的 NUL 按文本返回；其余非法 UTF-8 按 Unicode 3.9/WHATWG 的最大子部分规则各自替换为一个 U+FFFD，不拒绝读取（受管资源不声明编码，按 UTF-8 解码）；UTF-8 BOM 照常剔除。Daemon 侧本地实现是 [`daemon/internal/coding/text.go`](../../daemon/internal/coding/text.go)，检测到窗口外仍有内容后停止扫描，因此窗口后的内容不会影响当前读取。本地路径交给 BoundEnvironment，URI 路径拒绝 workdir。

结构化 Debug 区分 `NEXT_REQUEST_PREVIEW` 与活动 `FROZEN_INVOCATION`，排除 credential
与 Base64 正文。公开的只读入口为 Thread 模型请求调试与历史 Provider 请求重建，
复用正式规划、物化与编码路径，不消费附件或调用 transport；
历史入口按该输出记录的显式时间重建普通模型输出；父 COMPACTION 输出按冻结 child Thread / join 的 `finalAnswerEntryId` 定位压缩子最后一次调用并重建其前缀，结果仍是历史重建、不等于原始发送字节。
预览与 Turn 规划读取的规划事实都来自 [`HarnessRuntime`](../../harness/runtime/src/main/java/fun/fengwk/kkstudio/harness/runtime/HarnessRuntime.java) 门面：
未落库命令 batch 的 candidate 路径、按结果 Entry 定位的压缩 turn 冻结元数据与请求输入 token 估算，
因此 platform 不复制规划算法，也不直接依赖 `runtime.*` 实现类。
入口、`kind` 与冲突契约见 [Web](web.md)。

用量与费用只在读取时投影：durable 只保存 ASSISTANT `MESSAGE` 与 COMPACTION 结果的真实 `assistantMetadata`（`stopReason`、`usage`、可选 `decodeDurationMillis`，以及实际执行的 `model`、请求时刻 `requestedAt`、Provider 报告的 `responseServiceTier` 和历史 request-body 定价事实），绝不持久化金额。历史 request-body 定价事实仅由 codec 解码和保留，不参与当前计价。`UsageCostProjectionService` 按 metadata 中实际执行的模型读取当前 catalog 价格，以请求时刻、上下文 token 与 service tier 解析价格规则，用纯 `BigDecimal` 现算并输出精确十进制字符串 `amount`；未配置价格、缺少规则所需事实或无法确定费用时不伪装成 0；catalog 中已没有该单模型（已删除，或改名/删除后同名被模型组复用）则费用缺席，定义损坏则抛错。同一投影内每个出现过的模型至多查一次 catalog；计费细节见 [Harness Model：用量与计价](harness-model.md#用量与计价)。

## Storage、Blob 与 Resource

[`HarnessResourceConfiguration`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/configuration/HarnessResourceConfiguration.java)
在 Harness 边界装配 Provider 与 Tool history 的资源物化器，消费全局 Storage 服务；
Storage 不 import Harness，存储设施与执行资源边界各自装配。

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

图片上传只声明一次实际上传文件的 MIME；`originalWidth` / `originalHeight` 是客户端缩放前展示尺寸，`storedWidth` / `storedHeight` 是 PUT 字节的实际显示尺寸。浏览器直传图片须提供完整尺寸，服务端 staging 可以没有尺寸，不能从 MIME 声明补造。complete 阶段由服务端探测实际字节，并核对声明与真实图片 MIME、显示尺寸一致后才写入或复用 `storage_blob`（不缩放用户已上传字节）；复用 Blob 时也核对其已验证媒体事实。PENDING/READY 不重复回显格式字段；非图片不发送图片尺寸。服务端 stage 使用独立路径，并可为其图片内容生成媒体事实。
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
`kk-studio.storage.media` 配置。用户上传的已缩放图片将原始尺寸与存储尺寸保存在 durable Resource 中，Provider 读取时直接发送存储字节。图片前的英文标签包含 `resource://files/<uuid>`、原始尺寸和显示尺寸；仅当图像实际缩放时提示将坐标映射回原图。插件原图保持不变；首次需要缩放时按原图与档位生成独立 Blob，并在 `storage_image_model_view` 持久化原图、档位、模型视图 Blob 与尺寸。模型视图由该关联持有引用，原图最后一个引用释放时同事务删除关联并释放模型视图。被移到用户消息的工具图片以 `Tool call <toolCallId> image:` 标出来源。

普通图片的默认档位来自 `storageMedia.imageTier`，空库初始化为 `1080P`。新消息未指定档位时在接受阶段补齐；显式档位和已冻结的历史内容不被默认设置改写。单图仍可选择 `720P`、`1080P` 或 `ORIGINAL`，缩放不放大小图。

`storageMedia.maxImagesPerRequest` 默认 20。接受新用户消息时，图片数量取系统设置与所选模型端点已知协议上限的较小值；没有已知协议上限时，只使用系统设置。Composer 通过只读的 `GET /api/platform/settings/image-input` 读取同源档位和有效预算，发送前提示已知的超额图片，不改写草稿。服务端在写入历史前保留预算内的图片、截去超出的图片，并附加用户和模型可见的说明。该限制只处理当前新消息，不删减历史中的图片；跨历史累计超限由压缩流程处理。Provider attempt 读取缓存权重总计 100 MiB、单项最多 8 MiB，只按容量淘汰，不按时间过期；持久模型视图不会因缓存淘汰而重算。

Tool 结果先经过无副作用 plan 与硬限校验，再外部化 Binary/Resource。
普通文本内联预算 50 KiB / 2000 行，可信内置 read 为 320 KiB / 2020 行。
结果暂存失败时尽力清理已准备的 upload；清理失败记录 upload ID 与异常类型，不覆盖结果，
未清理的 upload 仍由过期清理兜底。
history materializer 在 mandatory transaction 中锁 READY upload、复验权威媒体事实，
校验上传者身份并确认目标 Session 的授权后 retain Session 引用、删除 upload 持有边，整体回滚保留可回收上传。空间成员身份本身不能消费他人的 READY 上传。
Daemon 字节走对象存储直传，控制协议见 [Harness Environment](harness-environment.md)。

## Resource URI 与 Session 持有

全局资源以 `resource://files/<uuid>` 标识；技能内容使用 `resource://skills/<package>/<version>/<skill>/<relativePath>`。路径段按 UTF-8 百分号编码，解析时也接受未编码的路径段。URI 不含对象存储键、预签名地址或内部网络位置。

`read` 的 URI 由平台读取器处理，本地绝对路径交给所选 Environment；没有 Environment 时本地路径返回明确错误。`resource://files/<uuid>` 必须指向 `ref_count > 0` 的 Blob，且在消费前已由当前 Session 持有；任意 Blob ID 不会凭读取自动建立持有边。可信的 Session 创建/分叉、消息附件或工具结果物化，在各自授权事务内登记持有边。技能 URI 先校验包的当前版本与技能存在，把归档 Blob 登记为当前 Session 的持有，再只下载归档索引中目标条目的压缩范围并解压，解压后的大小与 CRC32 必须与索引一致；文本沿用 `TextReadWindow` 的窗口契约，`.png` / `.jpg` / `.jpeg` / `.gif` / `.webp` 以二进制内容返回。

`session_blob_ref(session_id, blob_id)` 以 `(session_id, blob_id)` 唯一记录每个 Session 对 Blob 的持有。一条持有边对应 Blob `ref_count` 的一次 retain：读取 `resource://files/<uuid>` 前要求当前 Session 已持有；用户消息只能使用当前用户持有的 READY 上传，工具结果登记须通过其获准来源；这些获准写入在接受/物化事务内登记引用。空间成员可以读取已放置内容中由 Session 持有的 Blob，但不能仅凭成员身份或 Blob ID 建立持有；上传预约、完成、取消与 READY 上传消费仍只认上传者。图片和其他媒体结果仍保留原始 `resource://` URI；重复登记幂等，Session fork 为复制的资源各自登记持有；删除 Session 时在删除 Session 行前释放全部引用。`ref_count` 是唯一生命周期事实，最后一条持有边释放后进入异步回收。

Session 资源取址由 `/api/harness/sessions/{sessionId}/blobs/{blobId}/download-url` 与 `/preview-url` 的 POST 完成；两者先校验当前 principal 对 Session 的访问权（Workspace 内容须为该空间成员），再校验 `session_blob_ref` 持有边，任一不满足均按 404。Canvas 对应接口为 `/api/canvas/canvases/{canvasId}/blobs/{blobId}/download-url` 与 `/preview-url`，验证画布空间成员资格、画布归属及其持有的 Blob。接口返回现有格式的短期 S3 预签名 GET URL；不提供按 Blob ID 通用取址，已签发 URL 在有效期内仍可用。`GET /api/harness/sessions/{sessionId}/resources/{resourceId}` 为 Markdown 资源链接提供同源预览与下载流，同样校验 Session 授权、持有边及 Blob 正引用。资源 URI 被前端拦截，不能作为浏览器导航地址。

## Environment

Environment 的 name 创建后不可变，UUID 用于路由；`environment_connection` 以
`environmentId + ownerNodeId + leaseToken` 围栏保存当前路由和租约。主动释放与零宽限期断线把
`lease_until` 截断到语句时刻的毫秒边界，重复操作立即被围栏拒绝，其他节点可立即接管。
READY 更新 `ready_metadata`：Daemon 上报的 `daemonVersion`（生产进程取自
[`version.go`](../../daemon/internal/config/version.go) 的 `DaemonVersion`）与 `HostInfo`（OS、架构、时区、进程用户、
HOME、临时目录），断线保留最后已接受的 metadata；`daemonVersion` 与 Environment 的 CAS 配置版本是两个不同事实。
连接状态与运维事件按 owner/lease fence 写回；事件窗口有界并去敏。

每张卡片的可编辑属性是 `note` 与 `daemonConfig`（`studioUrl` 必填，`bashExecutable`、`lsp`、`proxyUrl`
可空）。`environment` 行的 `daemon_config` 是唯一配置权威，`version` 既是 CAS 版本也是完整配置快照版本；
每次显式 `PUT` 推进版本并发出 `environment_changed`。`EnvironmentConfigSource` 只暴露
`{version, config}` 窄端口，owner 节点据此向 Daemon 下发完整快照并把配置应用状态投影到
`GET /api/platform/environments/{id}/runtime` 的 `configuration`。卡片备注只在 Studio 展示与提示词中
使用，不由 Daemon 回报；运行快照允许 CONNECTING 的有效 owner 读取，执行与 IDE 路由仍严格使用 READY。

### 安装 Code 与授权兑换

`environment.install_code_hash` / `install_code_expires_at` 承载一次性安装授权：随机、高熵、五分钟有效、
一次性兑换，两列同时有值或同时为空。签发和兑换在锁定同一 Environment 行的事务中执行：

1. 签发校验预期版本，覆盖原 code，不修改 `daemon_config`，也不递增 CAS 版本。
2. 兑换校验摘要与数据库时间下的有效期；不匹配、到期或目标 OS 非法不产生安装授权。
3. 成功兑换原子清空 code，生成新注册 token、更新其摘要并递增配置版本；安装脚本携带卡片 UUID、兑换后版本、完整配置、新 token 与目标 OS。
4. 修改 `daemon_config` 或轮换 token 的路径（包括导入）在同一事务中清空 code；只修改 note 不清空。

明文 token/code 不落库、不写日志，脚本响应使用 no-store。兑换响应丢失后 code 已被消费，用户重新签发。

`platform-runtime` 适配注册、租约、官方发布版本短期内存缓存（`OfficialDaemonReleaseProvider` 按目标平台归档缓存完整 tag Release 与 SHA-256 校验探测结果）和资源票据；会话代际、在途调用和重连裁决由
`platform-daemon-server` 拥有，细节见 [Harness Environment](harness-environment.md)。
同实例重连依赖 Gateway 在途记录和 Daemon 进程内 journal；新实例接管使旧调用进入
结果不确定，恢复保证止于这两个进程内记录的生命周期。

## 跨节点内部认证

节点间流量由两层保护各自负责一件事：HMAC 认证说明是哪个节点在调用，TLS 保护报文本身。

内部请求使用共享秘密做 HMAC-SHA256 认证，以确认发送方持有集群共享秘密，并校验请求方法、路径（含查询字符串）与目标节点。
接收方只接受时间戳在允许偏差内（默认 30 秒）的请求，并拒绝已使用的 nonce，防止窗口内重放。

HMAC 不保护请求正文的完整性或机密性：正文不参与签名，HMAC 也不提供加密。因此多节点部署的节点间流量强制使用
经证书校验的 HTTPS：`kk-studio.cluster.internal-url` 一旦配置只接受 `https`，写成其它 scheme 时应用启动失败并指出
该配置项与要求；`cluster_node` 中登记的非 https origin 不产生跨节点路由。TLS 承担正文完整性与机密性以及服务器身份
（主机名与 SNI 校验），HMAC 继续承担节点身份与防重放，两者不能互相替代。未配置 `internal-url` 与 `secret` 的节点
保持单节点模式，不发起内部请求，也不需要证书配置。

节点间 HTTP 客户端与 IDE WebSocket 转发共用 `kk-studio.cluster.ssl-bundle` 指定的 Spring Boot SSL bundle 的
SSLContext；留空时使用 JVM 默认信任库，指定的 bundle 名不存在时启动失败。短请求由 `ClusterHttpTransport` 统一执行受信目标请求；IDE 数据面流式转发仍由网关直接使用 `ClusterInternalAuthentication`，不经该短请求 transport 或元数据客户端。节点自身如何提供 https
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

`PluginCatalogSnapshot` 逐个配置实例，分别冻结每个插件的 `contributions(PluginTool.class)` 列表与宿主 Harness 目录；
插件工具名只要求在所属插件内唯一，不并入 Harness 目录。宿主 Harness 目录只由宿主注册的 Harness Contributor 构建，
插件工具与 Builtin 工具保持独立，不互相注入。平台自身不认识任何产品目录，产品目录视图由产品模块提供的 `Function<PluginCatalogSnapshot, ?>`
在同一个构建窗口里冻结一次，平台只按视图类型保存与读取。任一配置、贡献或产品目录校验失败时
先释放全部已建实例，再以只携带阶段与 pluginId 的错误失败，候选快照因此不会发布。Web 从同一快照提供宿主 Harness 与产品目录。

### Plugin 配置存储

每个已安装 Plugin 在 `plugin_configuration` 中有一行当前普通配置（`version` + `values_json`）。
普通值以受 64 KiB UTF-8 预算约束的严格 JSON 文本保存，数据库同时拒绝非对象与重复键；
HTTP 请求与响应以 `valuesJson` 字符串承载普通值。提交时以精确整数与十进制解析，补默认并校验后
保存和返回规范 JSON 文本：数值逐值保真，但不保证原始空白、scale 或指数 token 不变。
提交与归一化文本分别受 64 KiB UTF-8 预算约束；`defaults` 与 `valuesSchema` 是 JSON 节点。秘密不进入普通配置。
启动时为新安装的 Plugin 写入 Schema 默认值（version 1），已有行保持不变；已卸载 Plugin 的残留行被忽略。

[`PluginConfigurationService`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/pluginhost/service/PluginConfigurationService.java)
是普通配置与凭据的唯一写入口。保存以 expectedVersion 做 CAS：先按 Schema 归一普通值，
用候选配置与候选凭据 configure 一次目标插件（被拒绝即 400，不写入），再在同一事务内核验声明依赖的 Agent、
更新配置、写入或删除凭据行并发出 `plugin_changed` 提示。提交后唤醒本节点目录刷新，
凭据被改写时额外唤醒凭据刷新调度器；回滚不触发任何唤醒。

[`PluginCatalogRuntime`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/pluginhost/catalog/PluginCatalogRuntime.java)
持有本节点当前快照。刷新回读全部配置，配置版本有变化时构建新快照并原子替换；构建失败保留旧快照，
并暴露固定的 `applicationError`。快照按引用计数退役：被替换的快照在最后一个租用释放后才关闭，
因此在途调用继续使用自己租到的实例完成。`PluginToolService.list(pluginId)` 在一次快照租用内按声明顺序读取该插件的工具定义，未安装或未贡献工具时返回空列表；`execute(pluginId, toolName, request)` 只在该插件内查找并同步执行，找不到时抛 `NoSuchElementException`。租用覆盖整个调用，因此替换快照不会提前关闭正在执行的实例；服务不跨插件搜索或自动重试。管理面 `pluginToolNames` 从同一应用快照投影该插件的工具名称。Web 合并通知、重连提示与每 5 秒的回读。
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
`contributions(PluginTool.class)` 中按声明顺序返回；宿主通过 `PluginToolService` 按 plugin ID 列出与执行，执行在快照租用期间同步调用，不自动重试。网络访问与凭据读取在调用期执行，插件只能通过 scoped Context 读取本插件凭据。
产品域扩展按对应产品 SPI 实现，例如 Canvas Function adapter。最后在 Web 中选择 runtime 依赖，
验证 bean 装配、工具 Schema、去敏、失败/中断与资源预算。

管理协议为 `/api/platform/plugins` 的列表/详情、配置写入、连接检查与认证操作。
配置 Schema 与安全秘密投影由插件声明派生；每个秘密字段只投影 `{description, configured}`，绝不回读明文。
秘密更新仅支持 KEEP、SET、CLEAR。
无认证插件不提供登录操作；STATIC_KEY 通过配置接口更新密钥。
DEEP_LINK 的 prepare 请求为 `{region}`，返回 loginUrl 与单次 authAttemptId。prepare 在锁定配置行后
读取当前最新版本，持久化该版本、region、过期时刻及 authAttemptId 的摘要；同一插件的新 prepare 会替换旧尝试。
complete 请求为 `{authAttemptId, callbackUrl}`：服务先在短事务中锁定配置行、核对版本与过期时间，
并将公开 handle 摘要原子替换为仅服务端持有的 claim 摘要；随后在事务外调用插件认证 handler。
handler 返回同 region 的有效凭据后，最终事务重新锁配置行，并要求 claim 摘要精确匹配、配置版本未变且尝试仍未过期，
才消费尝试并写入凭据。disconnect 同样先锁配置行，再删除认证尝试和凭据；未认领和已认领的尝试都失效，
但普通配置版本不变。认证响应 no-store。新增交互需同步平台 DTO、前端和测试；管理 UI 见
[Plugin 设置](frontend.md#plugin-设置)。

### Plugin credential

`plugin_credential` 每个已认证 Plugin 一行，载荷以明文 JSON 保存，数据库访问控制与备份加密是其保护边界；
载荷绝不进入 API 响应、日志、配置同步或模型上下文。每行创建时分配独立的 `generation`；替换已有行时推进版本。
Plugin 只通过作用域 `PluginCredentialAccess` 读取本插件凭据：每次调用现读当前行，同一认证上下文内的轮换或撤销立即生效。
声明 `contextFields` 的插件在同一条 SQL 中读取配置与凭据，逐字段比较实例的认证上下文；不匹配时在出网前拒绝读取，
不受无关配置修订影响。刷新在途、需要重新认证、刷新结果未知或已过期时以对应原因拒绝。
插件配置响应的 `credentialContextFields` 列出决定认证目标的普通字段。已有凭据时，更改这些字段须在保存请求中显式设置
`confirmCredentialReset: true`；即使同时录入部分新秘密，未重录的旧字段也会被丢弃，避免发往新目标。
静态密钥没有 region、过期或刷新时刻，不参与刷新扫描。
管理面状态只表达凭据在本地是否可用：静态认证在必需认证字段已录入时才是 `CONNECTED`，仅录入可选私有身份（或清除必需认证字段后仅留私有身份）显示 `NOT_CONNECTED`，刷新失败等故障如实上报。

刷新以短事务 claim lease（到期与租约有效性都以数据库时钟判定，且仅认领 `refresh_lease_token` 为空的候选行），每轮扫描前先将已过期的非空在途租约收敛为 `REFRESH_UNCERTAIN`；请求前核验 token、version 与有效截止时刻，
事务外只执行一次 renewal，再按 token、version finalize。
只扫描已声明刷新器的插件，按最早 nextRefreshAt 安排，保存后唤醒，poll 是最慢兜底。
确定认证拒绝为 REAUTH_REQUIRED，确定未发或确定无效响应为 REFRESH_FAILED；
已发而无确定响应、过期在途 lease 为 REFRESH_UNCERTAIN（扫描间隙内租约刚过期的行在凭据读取与管理投影中同样按 `REFRESH_UNCERTAIN` 拒绝与展示），要求重新认证。
lease 只保证互斥，无法证明外部 exactly-once；不确定 renewal 保留停止自动重放的边界。
插件 HTTP 调用收到 401/403 时仅按本次快照的插件 ID、代号和版本 CAS 作废，保护并发轮换及删除后重建的凭据；网络失败不作废凭据。

### Plugin 资源端口

`PluginResourceGateway.resolveSessionResource` 使用执行上下文的 sessionId 直接校验 Session 引用，不查询 Harness 存储，
授权成功后签发短期 HTTPS 下载地址，缺上下文或引用直接失败。
`stageRemoteMedia` 只接纳 HTTPS 公网地址，检查所有 DNS 结果并钉扎连接地址，
保持原 Host/SNI/证书校验；拒绝重定向和自动重试。有界流式落盘计算摘要并嗅探类型，
校验媒体族后上传为 READY ResourceRef，失败删除临时文件并回收上传。
各内置插件的认证契约、配置 Schema、传输预算与恢复边界见 [Plugins](plugins.md)。

## 配置

### 配置同步

[`ConfigSyncController`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/configsync/http/ConfigSyncController.java)
挂在 `/api/platform/config-sync`：`GET` 返回清单，`POST /export`、`POST /check-import`、`POST /import` 承担选择导出、
只读预检查与确认执行；`/api/**` 响应统一设置 `Cache-Control: no-store`。DTO 位于
[`platform/configsync/dto`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/configsync/dto/)，
跳过项的 `kind` 是配置集合枚举（未知顶层类别为 null，原始类别名保留在 `name`）。

`ConfigSyncService` 提供条目清单、选择导出、导入检查与 YAML 导入。清单和检查结果不含配置值；
导出在单一只读数据库快照中沿依赖边补齐选择，循环 Subagent 去重，不做反向扩展。
YAML 使用业务名称寻址，只保存可编辑字段，显式包含 Provider 凭据、Environment 注册令牌的摘要与完整卡片配置、Skill Package 私有仓库访问令牌以及 MCP headers。
Skill Package 私有仓库访问令牌与 Provider 凭据采用同一策略：导出保留原值，导入按文件值覆盖或清空；清单、检查结果和普通 API 响应都不回显。
运行态、数据库身份、版本和时间戳不进入文件。

导入检查复用写入路径的字段与 codec 校验，在一次计划快照上分类新增、覆盖和跳过，不写数据库。
计划快照在单个只读 REPEATABLE READ 短事务内读取；MCP 发现与 Git 准备都在数据库事务之外执行。
未知或不支持内容、依赖不满足和外部准备失败可明确跳过：条目的未知字段按条目级跳过并报告
（例如 Agent 条目顶层的 `model` / `variant`），已知字段仍先按写入路径校验，未知字段不能绕过硬错误；必填缺失、结构/类型/有效值错误、
Environment 令牌摘要冲突、Skill 仓库身份变化和移除仍被引用的 Skill/MCP 工具整份拒绝。
Environment 条目的 `daemonConfig` 在未知字段跳过判断之前就用同一 codec 深度校验，已知非法设置不会被
条目级跳过。卡片配置只来自 `daemonConfig`：条目缺少它，或携带 `installConfig` / `operatingSystem`，
都整份拒绝；条目省略 `note` 表示清空备注。
Agent 使用 `execution: {driver, settings}` 往返，不接受顶层 `model` / `variant`。
Builtin Agent 的依赖边与显式 Variant 按导入后将生效的 Model 配置检查，文件内同名 Model
优先；未知 Variant 整份拒绝。其他 Driver 的 settings 不被解释为模型引用。
MCP 发现由计划阶段执行；Git Skill 在导入执行时解析分支当前 HEAD 并构建归档。

执行重新生成计划，按名称新增或更新，不删除文件外配置；有跳过项而未显式 `allowPartial=true`
时拒绝写入。Environment 的注册令牌摘要、备注与 `daemonConfig` 在同一次 CAS 更新中生效，同名更新保留其 UUID 身份。
预览不冻结状态，执行时同名配置以文件为准，不维护跨步骤检查状态。
导入复用现有校验、引用保护和 CAS；循环 Agent 用同事务两阶段写入。
配置导入具备全文件事务原子性（包含 Git 技能包）：Git 远端网络拉取与归档准备在写事务前执行，发布在同一数据库事务内完成；写入失败时整体回滚。准备阶段生成的暂存归档尽力清理，未清理的暂存对象由存储过期机制回收。
插件是第八类：条目只含 `pluginId` 与普通值文本，秘密与配置版本都不进入文件。
导出只覆盖已安装插件，并按插件在代码里声明的所需 Agent 补齐插件→Agent 闭包，缺失 Agent 时拒绝导出；
导入时未安装的 id 按条目级跳过，已安装插件按本插件的
configurationSchema 归一化普通值，非法值整份拒绝。普通值可随文件往返，秘密与受保护身份不进入文件，
导入后仍需在 Plugin Secret API 或登录流程录入。
插件写入复用唯一写入口：计划期的各插件版本作为导入事务内的 CAS 坐标，
秘密补丁恒为 KEEP，因此导入既不创建也不恢复任何凭据。预览的 `pluginCredentialResets` 只列出已有本机凭据、
且导入会改变认证目标的插件 ID，不含凭据值。确认清除后将这些 ID 传入 `confirmedPluginCredentialResets`。
执行时在配置 CAS 所在事务内重检；若仍有未经授权的凭据清除，返回 `PLUGIN_CREDENTIAL_RESET_CONFIRMATION` 并整体回滚。
该授权与 `allowPartial` 独立。
系统设置按当前完整六节契约直接校验，不合并局部字段；文件里的未知设置字段
被移除并作为跳过项列出，不做别名或双读，其余六节按 `allowPartial` 语义导入；以执行准备时版本 CAS，
提交后沿现有通知刷新快照。
产品操作、恢复范围与保密要求见[配置导入与导出](../operations/development-and-testing.md#配置导入与导出)。

### 在线设置与启动配置

[`SystemSettingsController`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/settings/http/SystemSettingsController.java)
挂在 `/api/platform/settings`，提供聚合 GET、编辑 schema 与 CAS PUT，直接返回资源；DTO 位于
[`platform/settings/dto`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/settings/dto/)，
时间字段为 `createdAt`/`updatedAt`（Instant），固定取值（如 `retryBackoffStrategy`）使用领域枚举。

在线设置由单行 `system_setting` 保存，包含 tool、aiRuntime、environment、backendNetwork、
storageMedia、advanced 六个 section。strict codec 与 record 校验完整聚合，
`expectedVersion` CAS 后提交通知驱动权威回读，内存快照按 version 替换。设置保存后立即生效；
每个使用点从内存快照读取当前值，已经开始的调用继续使用启动时取得的值。`SystemSettingsSchemaProvider` 提供 UI 编辑 metadata。
`tool.maxOutputMib`（默认 16，范围 1–100）是所有工具单次调用输出大小上限，单位 MiB，按 1,048,576 字节换算。
aiRuntime 包含 `modelHttpRetryStatusCodes`（唯一可重试 HTTP 状态名单，默认 `[408,429,500,502,503,504]`，仅接受 400–599）、调用重试次数与退避、压缩保留量与 subagent 限额；Provider 可用同名字段覆盖该名单（null 继承、数组完全替代、空数组禁用 HTTP 重试），压缩执行使用 `compactionModel`，null 表示使用对话当前模型。
storageMedia 持有临时资源保留期与扫描间隔（默认 3 天 / 30 分钟，热更经心跳通道作用于尚未回收的 Daemon workspace）、上传有效期与下载签名默认值。

backendNetwork 只作用于 Backend 自身的 HTTP 请求：`proxyUrl` 为无认证的 `http://host:port`，
null 表示强制直连；`noProxyHosts` 为逗号分隔绕过规则，默认 `localhost,127.*,::1`，
支持主机、域名后缀、IP、可选端口、`*` 与 IPv4/IPv6 CIDR（CIDR 只按目标 URL 中的数值 IP
逐位匹配，不为域名解析 DNS）。
代理选择在每次请求时现读内存快照：保存后新发起的 HTTP 请求立即使用新路由，正在执行的请求
由其自身连接与响应流继续完成，不受影响；模型、Git、MCP、集成、媒体与 S3 统一使用该策略，
无模块覆盖，也不回退宿主代理环境。媒体 CONNECT 仍固定到已校验的公网 IP，Host/SNI 与证书
校验保留原域名。Daemon 的代理只来自各自卡片的 `daemonConfig.proxyUrl`，Backend 设置不会下发给
Daemon；浏览器的网络策略独立。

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

网关与传输层参数由核心常量持有，不设外部配置前缀：
- Daemon 连接与控制面：入站二进制帧上限 1 MiB（[`EnvironmentDaemonAdmissionController`](../../web/src/main/java/fun/fengwk/kkstudio/web/daemon/EnvironmentDaemonAdmissionController.java)）；HTTP/2 流与 session 初始窗口（1 MiB / 4 MiB）及控制流超时（[`DaemonHttp2ClientSession`](../../platform/daemon-server/src/main/java/fun/fengwk/kkstudio/platform/daemon/transport/DaemonHttp2ClientSession.java)）；出站帧队列与背压（256 帧 / 16 MiB / 10s 写入超时，[`DaemonControlStream`](../../platform/daemon-server/src/main/java/fun/fengwk/kkstudio/platform/daemon/transport/DaemonControlStream.java)）。
- 同源 IDE 网关：路由与端点（`ROUTE_PREFIX = "/ide/"`、`BOOTSTRAP_ENDPOINT = "/__ide/bootstrap"`、`SESSION_ENDPOINT = "/__ide/session"`）、Cookie 与会话有效期（`SESSION_COOKIE_NAME = "kk_ide_session"`、`12h`）以及请求超时与头上限（`DEFAULT_REQUEST_TIMEOUT = 5m`、`DEFAULT_CONNECT_TIMEOUT = 10s`、`MAX_HEADER_BYTES = 64 KiB`），见 [`IdeGatewayConstants`](../../apps/ide/src/main/java/fun/fengwk/kkstudio/ide/gateway/IdeGatewayConstants.java) 与 [IDE](ide.md)。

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
