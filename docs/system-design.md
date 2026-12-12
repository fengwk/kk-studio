# 系统设计

`kk-studio` 是自托管 AI 工作台，Studio 内建账号与角色负责浏览器登录；ChatSpace 提供成员协作、目录与资源放置。
浏览器是工作台前端，Studio 节点由 [`web`](../web/pom.xml) 装配的 Spring Boot 应用承担目录、持久执行与宿主集成。
Environment Daemon 在其运行主机上提供文件、命令与 LSP 能力，code-server 由 Daemon 托管。Daemon 对主机权限的访问边界由操作系统运行账号决定，不提供文件系统沙箱。

PostgreSQL 保存业务事实与执行权。Thread 与执行树使用 WebSocket 推送权威快照，HTTP 用于首载、历史和缺口恢复；
其它订阅可用事件提示浏览器回读权威 REST Snapshot。连接中断或通知丢失时按资源恢复，Worker 从持久 Work 接管中断的执行。

harness 只提供执行引擎与能力契约，平台实现持久化与宿主适配，产品是自带数据、接口与页面的纵向切片。上层只通过
开放接口或 SPI 使用下层能力，`web` 负责装配而不承载业务规则。

## 分层与模块职责

| 层 | 模块 | 职责 |
| --- | --- | --- |
| L5 组合根 | [`web`](../web/pom.xml) | 装配模块与插件；HTTP 边界、浏览器事件通道、Daemon 接入、错误映射、SPA 与链路追踪 |
| L4 产品 | [`apps/chat-space`](../apps/chat-space/pom.xml) | ChatSpace 成员、共享、目录、Session/Canvas 放置与定时任务；空间接口 |

| L4 产品 | [`apps/canvas/spi`](../apps/canvas/spi/pom.xml) | 画布函数 SPI，插件只依赖它 |
| L4 产品 | [`apps/canvas/runtime`](../apps/canvas/runtime/pom.xml) | 画布领域、typed command、持久化、Function Run、HTTP 接口、DTO 与版本通知 |
| L4 产品 | [`apps/ide`](../apps/ide/pom.xml) | IDE 视图与数据面、浏览器使用身份、跨节点路由、HTTP 接口与 DTO |
| 插件 | [`plugins`](../plugins/pom.xml) | 构建期插件：独立 PluginTool 与画布函数 |
| L3 平台 | [`platform/runtime`](../platform/runtime/pom.xml) | 目录、资源存储、环境、插件宿主、设置、配置同步、交互待办（含无产品页的独立 Agent 任务）、通知、会话归属 SPI、跨节点设施、平台与 Harness 的 HTTP 接口及 DTO，以及 harness 端口实现与引擎存储适配 |
| L3 平台 | [`platform/daemon-server`](../platform/daemon-server/pom.xml) | Daemon 控制协议与 Mux 接入、能力协商、授权 grant、relay/P2P 与端到端数据流、IDE 控制和更新协调；实现 harness 的能力调用端口 |
| L3 平台 | [`platform/plugin-api`](../platform/plugin-api/pom.xml) | 插件 SPI：身份、配置、凭据、资源、独立 PluginTool 与按类型返回的产品贡献 |
| L2 harness | [`harness/runtime`](../harness/runtime/pom.xml) | Agent 内核：公开的命令、查询与订阅，SPI 端口，工具与贡献契约，内置工具，提示词渲染，Thread 与 Tool 处理器，执行退出账本 |
| L2 harness | [`harness/agent-builtin`](../harness/agent-builtin/pom.xml) | 内置 Driver 的回合执行、请求冻结、流式与重试、模型组与自动压缩；只声明存储端口，不含 SQL |
| L2 harness | [`harness/agent-local`](../harness/agent-local/pom.xml) | Local Agent Driver 的冻结计划与回合协议驱动 |
| L2 harness | [`harness/environment`](../harness/environment/pom.xml) | `EnvironmentId`、能力目录与能力调用端口 |
| L2 harness | [`harness/model`](../harness/model/pom.xml) | 模型契约与四协议 Provider 实现 |
| L1 共享 | [`common`](../common/pom.xml) | 值契约：领域错误、严格 JSON、URI 编码、资源引用、结果内容、输入 Schema、Work 状态 |
| L1 共享 | [`mux`](../mux/pom.xml) | Java 端的 Mux 定界、加密、流生命周期与流控 |
| L1 共享 | [`work`](../work/pom.xml) | `durable_work` 的 claim、租约 SQL 与有界调度骨架 |
| L1 共享 | [`schema`](../schema/pom.xml) | 唯一的 [`V1__schema.sql`](../schema/src/main/resources/db/migration/V1__schema.sql)，按归属模块分段 |
| 宿主 | [`daemon`](../daemon/README.md) | Environment Daemon：文件、进程、LSP 与 IDE 服务；代理来自所属卡片；扩展宿主代码位于 `daemon/ide-extension/` |
| 前端 | [`frontend`](../frontend/package.json) | `app` → `platform`、`features` → `shared` 的浏览器工作台 |

依赖只能向下，模块依赖由 [`check.mjs`](../scripts/dev/verify/repository/check.mjs) 守护：

1. 产品依赖平台与 harness（`canvas-spi` 只依赖 `common`），平台依赖 harness；`harness/runtime` 只依赖 `common`、
   `harness/environment` 与 `harness/model`，`harness/agent-builtin` 依赖 `common`、runtime 与 model，`harness/agent-local` 依赖 `common` 与 runtime。平台从不依赖产品；除 `chat-space` 具名依赖 `canvas-runtime` 编排空间内画布生命周期外，产品之间互不依赖；harness
   不含 SQL、JDBC 或平台概念。
2. 上层使用 harness 只有两种方式：开放接口 `HarnessRuntime` 的命令、查询与变更订阅；harness 定义、上层实现的
   SPI（网关、`HarnessStore`、`AgentDriver`、`HarnessContributor`）。
3. 平台业务服务、产品与插件不直接 SQL 访问引擎状态表，不使用 `HarnessStore`，不写只供内部使用的命令，不向
   system prompt 注入内容。引擎状态表的 SQL 只属于平台的引擎存储适配包，并按内核与各 Driver 分包隔离。
4. 平台需要产品参与时由平台定义 SPI、产品实现（ChatSpace 准入与资源放置查询）；产品的扩展点由产品定义 SPI
   （画布函数）。插件宿主只管理插件生命周期并按类型转交产品贡献，不解读其内容；插件工具使用平台定义的独立 `PluginTool` 契约，不进入 Harness 工具目录。
5. 扩展点归消费它的一方：Harness 工具与 Contributor 契约在 harness，插件身份、配置、凭据与独立 `PluginTool` 在 `platform/plugin-api`，
   画布函数 SPI 在 Canvas。
6. 表与通知通道只由归属模块访问和定义；依赖 `work` 的模块可以只读 join `durable_work`。产品表只引用 harness
   的公开身份（Session、Thread）。
7. `web` 是唯一组合根，装配各层实现不算越层；SPA、错误映射、浏览器事件通道与 Daemon 接入只在这里。

方框是 Maven 模块（省略 `kk-studio-` 前缀），箭头指向被依赖的模块：

```text
                                         ┌─────┐
L5                                       │ web │
                                         └──┬──┘
        ┌────────────┬───────────┬──────────┴───┬────────────────────────────┐
        ▼            ▼           ▼              ▼                            ▼
    ┌───────────┐  ┌───────┐  ┌────────────────┐   ┌────────────────────────────────┐
L4  │ chat-space│  │  ide  │  │ canvas-runtime │   │ plugins: comfyui media opencli │
    └─────┬─────┘  └───┬───┘  └────┬───────┬───┘   │          minimax-mavis         │
          │            │            │       ▼       └────┬──────────┬────────────────┘
          └────────────┴────────────┤ ┌────────────┐     │          │
                                     │ │ canvas-spi │◀────┘          │
                                     ▼ └────────────┘                ▼
    ┌────────────────────────┐    ┌────────────────────┐          ┌─────────────────────┐
L3  │ platform-daemon-server │◀───│  platform-runtime  │─────────▶│ platform-plugin-api │
    └────────────┬───────────┘    └──────────┬─────────┘          └──────────┬──────────┘
                 │                    ┌──────┴───────────┐                   │
                 │                    ▼                  ▼                   │
                 │        ┌───────────────────────┐ ┌─────────────────────┐  │
                 │        │ harness-agent-builtin │ │ harness-agent-local │  │
                 │        └───────────┬───────────┘ └──────────┬──────────┘  │
                 │                    └──────┬─────────────────┘             │
                 │                           ▼                               │
                 │                  ┌─────────────────┐                      │
L2               │                  │ harness-runtime │◀─────────────────────┘
                 │                  └───┬─────────┬───┘
                 │                      │         │
                 ▼                      │         ▼
      ┌─────────────────────┐           │ ┌───────────────┐
      │ harness-environment │◀──────────┘ │ harness-model │
      └──────────┬──────────┘             └───────────────┘
                 ▼
            ┌────────┐    ┌──────┐    ┌────────┐    ┌─────┐
L1          │ common │◀───│ work │    │ schema │    │ mux │
            └────────┘    └──────┘    └────────┘    └──┬──┘
                 ▲                                    │
                 └────────────────────────────────────┘
```

图中只画不能由其他路径推出的主干依赖。没有画出的边：`chat-space` 具名依赖 `canvas-runtime`（编排空间内画布创建与删除）与 `work`；`platform-runtime` 与 `canvas-runtime` 依赖 `work`；`web`、`platform-runtime` 与 `platform-daemon-server` 依赖 `mux`；`harness-model`、`canvas-spi` 与多数模块直接依赖 `common`（含共享严格 JSON 原语）；`web` 以 runtime 范围依赖四个插件与 `schema`。插件中只有 `minimax-mavis` 不依赖 `canvas-spi`。测试只复用下层模块的测试夹具（test-jar）与 `schema`。

Maven 之外的连接：

```text
frontend ──REST 与 /ws/client 明文 Mux WebSocket──▶ web
daemon/kk-cli daemon start ──每台主机一条 Noise IK + Mux WSS，承载 control 与 IDE 流──▶ platform/daemon-server
daemon/kk-cli ──托管──▶ code-server（发行版包含受管 IDE 运行时）
```

构建期生成物各有唯一来源：`web` 测试源码中的契约生成器产出前端的
[`contracts.ts`](../frontend/src/shared/api/generated/contracts.ts)；
[`control.proto`](../platform/daemon-server/src/main/protocol/control.proto) 生成 `daemon/internal/protocol` 协议代码；
能力 Schema 的源是 `harness/environment` 的 Java classpath 资源；[`capabilities.mjs`](../scripts/dev/verify/generated-contracts/capabilities.mjs)
把它们同步到 `daemon/internal/capability/schemas`。脚本只比较去掉尾部空白并补上换行后的文本，
Java 一致性测试再按字节校验两份资源。

`check.mjs` 同时守护聚合 POM 的模块清单、插件只 import 插件 SPI 与产品 SPI、内核契约包不反向依赖 runtime
内部实现、Harness 公开包访问边界、按表名前缀的表归属、Java 包跨模块唯一，以及平台组合根与无 Redis /
LangChain4j 约束。各模块的契约与实现细节见[文档导航](README.md#按代码区域理解系统)。

## HTTP 契约

`/api` 后的业务域表达资源归属：`/api/platform` 是目录、环境、设置与存储等平台资源；
`/api/harness` 提供执行事实与控制，`/api/harness/builtin` 是内置 Driver 的接口；
`/api/chat-spaces` 提供个人空间列表、创建、成员、共享与目录操作；`/api/canvas` 提供画布快照、命令与 Function Run，画布创建和删除走 ChatSpace 接口；`/api/ide` 管理 IDE 视图。
浏览器 Mux 事件连接与 Daemon 连接分别使用 `/ws/client`、`/ws/daemon`；IDE 资源仍从 `/ide/{environmentId}/{viewId}/` 加载。IDE HTTP 请求由 Studio 经节点间 `ide-http` Mux 流转发到 Daemon owner；浏览器与 Daemon 的 IDE WebSocket 数据通过获授权的 `ide-data` 端到端 Mux 流传输。节点间接口使用 `/internal`。完整的公开路由及其请求、响应类型由生成的 [`ApiRoutes`](../frontend/src/shared/api/generated/contracts.ts) 定义。

LocalAgent 的可用模型按 Thread 查询：`GET /api/harness/threads/{threadId}/local-models?agentId=<uuid>` 返回 `HarnessLocalModelsDTO`，结果种类为 `OK`、`UNAUTHENTICATED` 或 `UNSUPPORTED`，并给出模型 ID、显示名、提供方、effort 选项、默认 effort、默认模型标志与不可用原因。查询由 Studio 路由到目标 Environment 的 Local Agent host，不将宿主 CLI 模型清单作为全局目录保存。

JSON 成功响应直接返回结果。常规读取和更新返回 200；平台目录创建用 201、无内容删除用 204。既有 Thread 的 Harness turn submission 返回 200 接受回执；新 Session 与可选首轮输入由 ChatSpace 创建流程原子接受。ChatSpace 创建与目录操作按各自契约返回资源及新 `treeVersion`。下载、HTML 与字节流按各自的传输格式返回。

- `Instant` 以 epoch 毫秒整数读写，领域时间字段统一命名为 `createdAt`、`updatedAt`、`occurredAt` 等。
  64 位整数字段在请求与响应中均为规范非负十进制字符串，DTO 使用 `Long` / `long`，由 HTTP 边界统一解析；
  非法值按请求校验错误处理。Provider 超时和上传 `sizeBytes` 也遵循此规则。
- 结构由运行时决定的自由格式 JSON 使用 JSON 节点；多形态 DTO 使用 `type` 区分各变体。
  Harness 的 `execution.settings`、Canvas 的 Function `args` / `argsSchema` 与 Canvas Function 的 `data`
  都是节点，必须保留原始文本的内容按对应字段契约传输。Harness Entry 的 `payload` 使用持久历史编码，
  `/ws/client` 的 `events` 流内 realtime 事件由 realtime codec 编码，二者的时间都是毫秒精度 ISO-8601 文本，不套用 DTO 的时间规则。
- 有界配置集合直接返回数组；无界集合通过 `cursor`、`limit` 读取，响应提供
  `{items, nextCursor}`，末页的 `nextCursor` 为 null。按资源语义返回的树形聚合直接使用数组。
- 需要乐观并发控制的资源响应 `version`，写入请求提供 `expectedVersion`；DELETE 放在查询参数中，
  其他写入放在请求体中。Canvas 的 `revision` 表示内容修订。
- 密钥更新使用 `SecretUpdate`：`{operation: "KEEP" | "SET" | "CLEAR", value?}`。更新 DTO 的密钥字段必填，
  保留需显式 `KEEP`；创建 DTO 的密钥字段可空，Provider credential
  提供时只接受 `SET`。插件的 `secretPatch` 是逐键补丁，缺省的键保持不变。
  读取投影只返回配置状态，不返回秘密值。

HTTP 解析拒绝未知字段、重复键、错误标量类型和尾随内容；必填性由 DTO 的可空声明确定。
客户端输入错误在产生处抛 `DomainException`，按语义归类为校验、未找到或冲突；
内部不变量破坏与未预期故障返回 500，不将所有参数异常统一当作客户端错误。
请求体无法读取时，`detail` 只报告可定位的字段路径与错误类别，不回显输入；无法定位到字段时使用固定文本。

错误使用 RFC 9457 `application/problem+json`。响应包含固定的 `type: "about:blank"`、按请求语言本地化的
`title`、HTTP `status` 和稳定 `code`；可选的 `detail` 是去敏的英文详情，`reason` 是模块内稳定的大写下划线原因，
`errors` 是结构化详情。版本冲突的 `errors` 含规范十进制字符串形式的 `expectedVersion` 和 `actualVersion`，
Canvas 命令冲突包含 `conflicts`。响应不包含内部 `resource`。

| code | HTTP 状态 | 含义 |
| --- | --- | --- |
| `validation` | 400 | 请求无效 |
| `not_found` | 404 | 资源不存在 |
| `version_conflict`、`conflict`、`duplicate`、`in_use`、`unavailable` | 409 | 版本、业务状态、唯一性、引用或依赖可用性冲突 |
| `upstream_failed` | 502 | 上游请求失败 |
| `unauthorized` | 401 | 登录或集群内部认证失败 |
| `forbidden` | 403 | 权限不足或来源校验失败 |
| `internal` | 500 | 未预期错误 |

`conflict` 带 `reason`，客户端据此区分 Harness、Canvas 与 IDE 的不同冲突；环境不可用使用
`ENVIRONMENT_UNAVAILABLE`。IDE 边界保留精确事实，至少包括 `DAEMON_NOT_READY`、`VIEW_GONE`、
`VIEW_OWNED_BY_OTHER_SESSION`、`STALE_BINDING`、`CLAIM_CONFLICT`、`IDE_CAPACITY_EXCEEDED`、
`IDE_OUTCOME_UNKNOWN` 与 `IDE_CLEANUP_FAILED`；用户取消关闭 IDE 使用 `validation` /
`IDE_CLOSE_CANCELLED`。409 本身不决定重试策略，reason 与确定的执行阶段才决定；网络断线或 5xx
只能表示结果可能未知，不能由文案升级为已失败或已成功。框架异常保持其 HTTP 状态，并按状态归入相应类别：400、405、406、
413、415、422 为 `validation`，401、403 为 `unauthorized`，404 为 `not_found`，409 为 `conflict`，
502、504 为 `upstream_failed`，503 为 `unavailable`，其余为 `internal`。
节点间调用使用 [Mux 上的类型化 RPC](modules/web.md#节点间转发)，公开 API 由调用方映射错误。

## Harness 引擎

### 公开面与存储端口

`harness/runtime` 的包按职责划分：`api` 是公开值与订阅契约，`spi` 是上层实现的窄端口，`codec`、`tool`、`contributor` 与 `prompt` 是上层可用的契约包，`runtime` 是内部实现。

| 包 | 内容 |
| --- | --- |
| `api` | 命令、会话、线程、历史、工具、执行、压缩、交互、Join、realtime、retry 等公开值；`HarnessChangeSubscriptions` 是变更订阅入口 |
| `spi` | `ToolGateway`、`RealtimeEventSink`、`RealtimePayloadFetcher`、`AcceptancePreflight`、`ToolResultHistoryMaterializer`、`ToolHistoryActionResolver`、`ResourceReadGateway` |
| `spi.store` | `HarnessStore` 与 `SessionStore`、`EntryStore`、`ThreadStore`、`CommandStore`、`ToolStore`、`WorkStore`、`JoinStore`、`StopReceiptStore`、`ExecutionExitStore` |
| `spi.driver` | `AgentDriver`、`DriverWork`、`DriverThreadDeletion`、`LockedDriverState` 与进程外 Driver 的公共构件 |
| `spi.work` | Work 值契约，以及 claim 后的 `ClaimedExecutionSupport`、租约与心跳 |
| `tool`、`contributor/api` | 工具描述、输入 Schema、调用与结果内容；`HarnessContributor`、`HarnessCatalog`、`Tool` |
| `contributor/builtin` | 内置工具与内置历史渲染 |
| `prompt` | `PromptRenderer`：JMustache 严格模板，编译后缓存 |
| `runtime` | `HarnessRuntime`、`DriverRegistry`、Thread 与 Tool 处理器、回合计划、压缩、Join 与执行退出账本 |

`spi.store` 只供引擎消费、平台的引擎存储适配包实现、`web` 装配；平台业务服务、产品与插件只使用其余公开面与
`contributor.api`、`tool`，不绕过引擎读写引擎状态。

`HarnessRuntime` 是同步命令与控制入口：`createSession` 以可选 `OpeningTurn` 创建新 Session 并原子接受首轮，`submitTurn` 接受既有 Thread 的 Start/Append；内部 `acceptCommands` 承担既有 Thread 有序命令批次，`spawn` 承担委派与系统任务。门面还提供停止与放弃执行、工具输入与审批、YOLO、重命名、手动压缩、Session/Thread 快照、执行树、历史与命令回执，列出待处理交互、环境等待候选与可执行环境，并读取 Join。工具终态结果由 `ToolOutcomeQuery` 查询。

删除会话是 `deleteSessions(sessionIds, deleteRelations, releaseRefs)`：调用方必须持有产品 owner 锁，两个回调
与删除加入同一物理事务，线程树、命令、调用、Join、执行退出与产品关系一起收敛。

变更订阅由平台实现、上层只看到订阅：`threadVersions()` 携带 durable version，`threadSnapshots()`、`executionTree()` 与
`interactions()` 只发失效提示，`HarnessChangeSubscription` 返回建立瞬间的 cursor 与释放句柄。Thread 快照失效按 Thread ID 定点提示，不推进 version。

### Driver 与 Work

内核拥有除 Driver 私有状态之外的全部公共事实：append-only Entry Tree、Thread 的 head 与命令 cursor、控制状态、
`ToolInvocation` 与审批、`durable_work` 邮箱与执行退出账本。Driver 拥有一次回合的生成解析、自己的私有持久化、
事务外的外部执行，以及把终态物化为公共 Entry。

- `AgentDriver` 声明 `id()`、`capabilities()` 与 `validateSettings()`，实现回合生命周期（`resolveTurn`、
  `readState`、`lockState`、`applyResponse`、`completeToolBatch`、`stop`），
  并通过 `works()` 交出 `DriverWork(type, handler)`，通过 `cancelWork()` 响应已提交的停止。
- Work 类型由定义方声明：内核只有 `WorkTargetType.THREAD` 与 `TOOL`；Driver 用
  `WorkTargetType.driver(value, rank)` 定义自己的类型；环境亲和性只有内核 `TOOL` 声明。`rank` 决定调度顺序与锁阶梯，Builtin 的
  `MODEL` 位于 THREAD 与 TOOL 之间。`DriverRegistry` 拒绝内核类型与重复类型，并把各 Driver 的处理器交给平台分发。
- 执行退出只有三种：`ExecutionExitKind.DRIVER`、`TOOL`、`REMOTE`；结果不明的外部执行收敛为未确认事实，不重放。
- 线程深删由两阶段 Driver 生命周期完成：`DriverRegistry` 按 Driver id 顺序调用
  `lockThreadStateForDeletion` 与 `deleteLockedThreadState`。通用 `PostgresqlThreadStore` 只负责内核锁序，以及命令、Tool、Work、
  Stop 回执、执行退出等内核行与 Thread 本身，从不引用具体 Driver 的私有表。
- 内置 Driver 是 `BuiltinAgentDriver`：`id()` 为 `builtin`，用 `MODEL` Work 在 Studio 进程内调用模型，
  `BuiltinStore` 是仅含模型私表操作的事务端口，不继承 Harness 公共事务视图；同步 Driver 回调取得该私有视图，异步 MODEL Work 经 Runtime 的 `DriverWorkCommits` 在 claim-scoped 短事务中提交。
  Entry/head、Work、Join、Stop 与执行退出仍由 Runtime 独占提交。模块不依赖 Spring、JDBC 或数据库；模型组成员冷却由独立的 `ModelGroupCooldowns` 端口提供并由平台模型目录持有，组失败先取得目录写入资格再进入 Harness 锁序，冷却与 invocation、Work 处置在同一物理事务中提交或回滚。
- Agent 的执行方式以 `execution = {driver, settings}` 保存在 Agent 定义中，Builtin 的 settings 为
  `{modelName, variant}`。模型改名或删除时，模型目录在同一事务内更新或拒绝引用了它的 Agent。
- 完整方法契约、锁序与新增 Driver 的步骤见 [Harness Runtime](modules/harness-runtime.md#agent-driver)，
  Builtin 的请求冻结与流式投影见 [Harness Agent Builtin](modules/harness-agent-builtin.md)。

## 平台

### 引擎存储适配

`platform.harness` 实现引擎端口并拥有引擎状态表的 SQL，DDL 在唯一的 V1 中按段归属，但这里不决定 Thread 的下一步动作：

| 包 | 职责 |
| --- | --- |
| `store` | `HarnessStore` 的 PostgreSQL 实现：事务核心、九个聚合视图、行映射与锁阶梯守护 |
| `dispatch` | 有界 Work 分发：claim 短事务、按 `rank` 轮转、合并唤醒、周期 poll 与停止生命周期 |
| `realtime` | 本地优先的 realtime 总线与 PostgreSQL 通知通道，跨节点只传输有损 overlay |
| `builtin`、`builtin/store` | Builtin 专属适配：模型预算、请求预览与调试、流式追帧及私表视图；目录冷却另由事务绑定的 `ModelGroupCooldowns` 适配 |
| `thread`、`task`、`model`、`tool`、`prompt`、`read` | 与 Driver 无关的回合上下文：Agent、环境、技能、工具目录、system prompt、`TurnResolver`、`ModelGateway`、`ToolGateway`，以及技能与平台资源内容的读取 |

事务与状态约束：

- 每个 store 回调在 `READ_COMMITTED` 的 `PROPAGATION_REQUIRED` 事务内执行，允许加入调用方已有的外层事务，
  禁止 `REQUIRES_NEW` 与嵌套事务，使 owner 锁与引擎写入保持同一物理事务。
- 事务核心独占一条连接与一个线程，以数据库时间判定 due、租约与冷却，缓存 `EntryPath`，并在提交前重抛首个数据库
  故障，避免脏状态被提交。
- 受控行锁遵守 `SESSION → THREAD → COMMAND → DRIVER → TOOL → WORK` 的顺序；同阶与批量锁用稳定排序获取。
- 聚合视图按表归属拆分：`harness_session`、`harness_entry`、`harness_thread`、`harness_thread_command`、
  `harness_tool_invocation`、`durable_work`、`harness_thread_join`、`harness_thread_stop_receipt`、
  `harness_execution_exit` 分别只由对应 store 访问；`WorkStore` 的 SQL 委托 [`work`](../work/pom.xml) 的
  `DurableWorkStore`，与业务事实共享同一事务。
- Builtin 的私有行只在 `builtin/store` 内出现：`PostgresqlBuiltinHarnessStore` 注册 Driver storage factory，
  `PostgresqlModelTransaction` 只访问 `builtin_model_invocation`（另读 `harness_tool_invocation`）；异步 MODEL Work
  通过 Runtime 的 `DriverWorkCommits` 使用 claim-scoped 窄提交视图。目录冷却由独立 `ModelGroupCooldowns` 适配，组失败在 Harness 锁前取得组资产与成员边的写入资格，再与 invocation / Work 处置同事务提交或回滚；通用代码通过 `PostgresqlDriverWorkStorage` 的 `workOwner` 与 `workTargetExists` 做围栏，不认识 Builtin 概念。
- `durable_work.target_type` 只校验大写格式，类型常量由各模块定义：内核 `THREAD`、`TOOL`，Builtin `MODEL`，
  Canvas `CANVAS_RUN`，ChatSpace `SCHEDULE`。环境亲和性由 Work 类型声明，只有当前节点持有目标 Environment 的 READY
  路由租约时该 Work 才可被 claim。

### 存储与附件

`storage_blob` 保存 SHA-256、大小、媒体类型和引用计数，对象实体在 S3。引用数为正时可用，归零后进入回收，不再复活。

- 上传是显式流程：reserve 取得预签名 PUT，complete 校验并探针临时对象后复制最终对象、去重插入 Blob 并绑定上传。
  写对象与绑定期间持有上传操作锁，S3 的 HEAD、复制与删除绝不发生在数据库事务或行锁内。
- 引用按行记录：Session 用 `session_blob_ref` 逐行 retain 与 release，工具与环境产生的临时资源引用在写入历史前
  物化为 Blob，物化失败则拒绝提交历史。
- 上传在被消费前仅限上传者操作。为产品附件签发短期下载 URL 时，服务端同时校验当前成员与实际持有关系；撤权后不再签发，已签发的 URL 受原有效期约束。浏览器与 Daemon 都不直接持有长期存储凭据。
- 回收先同事务登记带 `retire_after` 的耐久清理墓碑，再由后台在事务外幂等删除对象：截止前复扫清理迟到写入，截止后完成确认删除并按条件移除墓碑。
- 过期上传按数据库时钟的 TTL 判定，claim 后不再受 TTL 影响；清理中断由 token 围栏重试。

### 工作区资源归属

ChatSpace 拥有空间、成员与目录，Session 和 Canvas 通过 `chat_space_item` 放置到单一空间。平台按 ChatSpace 提供的成员与放置事实校验访问；Harness 解析实际执行根及 Session，不直接访问成员表。空间内的创建和放置由 ChatSpace 编排，Harness 与 Canvas runtime 继续承担各自执行与文档职责。Agent 删除由 Catalog 在其自身事务边界直接验证引用。

### Daemon 连接服务

Daemon 连接、Mux 和 WebSocket 路径上可能由虚拟线程执行的阻塞等待使用 `ReentrantLock` 与 `Condition`，不用 Java 内置监视器。JDK 21 上，虚拟线程在监视器内阻塞时会占住载体线程；全部载体线程被占满时，等待 JDBC 或 I/O 完成的虚拟线程无法恢复执行。

`platform/daemon-server` 是不依赖 Spring 的连接服务：

| 包 | 内容 |
| --- | --- |
| `platform.daemon` | 与 Daemon 共享的值对象：能力快照、运行时状态、更新命令、官方发行信息 |
| `protocol` | [`control.proto`](../platform/daemon-server/src/main/protocol/control.proto)、`ControlProtocolCodec` 与 `ControlProtocolValidator`：二进制编解码、领域映射、应用层语义校验、golden 夹具 |
| `server` | `EnvironmentDaemonServer`、会话准入与路由租约、grant 注册与续期、在途调用追踪、IDE 控制、更新协调 |
| `transport` | Noise IK + Mux WebSocket 会话、控制流与 IDE 数据流 |
| `ide` | IDE HTTP 请求与响应语义 |

`EnvironmentDaemonServer` 同时实现 `DaemonSessions` 与 harness 的
`EnvironmentCapabilityTransport`，由组合根装配进 harness；平台环境管理经它的开放接口与租约持久化端口工作。会话围栏与状态写回的细节见[环境注册与对账](#环境注册与对账)。

### 插件 SPI

插件是构建期 JAR，[`web`](../web/pom.xml) 的 runtime 依赖决定发行物包含哪些插件，Spring Boot
auto-configuration 注册安装定义。`Plugin` 声明身份、配置 Schema、认证形态与实例构建；`PluginInstance`
通过 `contributions(Class<T>)` 按类型提供能力：插件工具是独立 `PluginTool`，画布函数等产品贡献由对应产品模块定义，平台只按类型转交。插件工具由宿主按 plugin ID 列出和执行，不注册为 Harness Contributor，也不进入 Harness 模型工具目录。凭据经 `PluginCredentialAccess` 在上游失败时作废，资源经 `PluginResourceGateway`
读取，提示词资源经 `PluginPromptContent` 提供。插件与宿主同进程、拥有相同 JVM 权限，部署者须信任其代码。完整
契约见 [Platform Plugin API](modules/platform-plugin-api.md)。

## Resource URI 与 Session 持有

`resource://files/<uuid>` 指向全局 Blob，由平台的 `read` 读取；本地绝对路径交给绑定的 Environment。URI 只是定位标识，不含存储键或预签名地址，浏览器也不能把它当作导航地址。

URI 编码与解析、读取鉴权、Session 持有与释放见 [Common：Resource 引用与 URI 校验](modules/common.md#resource-引用与-uri-校验)与
[Platform：Resource URI 与 Session 持有](modules/platform.md#resource-uri-与-session-持有)。

## Agent Skills

Builtin Agent 的 `skills` 字段是技能名称字符串列表。Studio 校验名称格式和唯一性，不校验技能是否已安装，也不将这些名称注入提示词。宿主解析契约见[目标架构：BuiltinAgent](architecture-refactor.md#62-builtinagent)。

## 产品纵向切片

产品是完整的纵向切片：领域、持久化、HTTP 接口、DTO、实时通知与运行配置都在自己的模块里，页面在前端自己的功能
目录里。除 ChatSpace 编排空间内 Canvas 资源创建与删除外，产品之间不互相调用。

| 产品 | 模块 | 拥有 | 平台协作 |
| --- | --- | --- | --- |
| ChatSpace | [`apps/chat-space`](../apps/chat-space/pom.xml) | `chat_space`、`chat_space_member`、`chat_space_environment`、`chat_space_agent`、`chat_space_group`、`chat_space_item`、`chat_space_schedule`、`chat_space_schedule_run`；成员、共享、目录与空间接口 | 提供平台所需的准入与资源放置事实 |
| Canvas | [`apps/canvas/runtime`](../apps/canvas/runtime/pom.xml) | `canvas_*`；Canvas 文档快照、命令与 Function Run | 资源创建/删除经 ChatSpace 入口，访问按 ChatSpace 成员资格校验 |
| IDE | [`apps/ide`](../apps/ide/pom.xml) | 视图与数据面状态；IDE 控制器、过滤器与模块内 DTO | 无（读取平台环境与租约） |

**ChatSpace**：成员、共享、目录以及 Session/Canvas 放置由 ChatSpace 管理；Harness 的领域入口负责 Thread 执行快照与控制，以及 Session 附件访问。接口见 [ChatSpace 模块](modules/chat-space.md)。


**Canvas**：[`apps/canvas/spi`](../apps/canvas/spi/pom.xml) 只有画布函数 SPI（adapter、冻结运行计划、执行上下
文与严格 codec），只依赖 JDK、`common` 与 Jackson 流式 API，插件通过它贡献函数。Runtime 拥有节点模型、typed
command 与幂等键、资源 pin、`CANVAS_RUN` Work 与版本通知，并按类型从插件目录快照取出画布函数贡献。

**IDE**：`apps/ide` 拥有视图服务与 `IdeCommandTransport` 端口、唯一权威快照缓存、独立 IDE 源上的 HTTP 网关、浏览器会话与使用身份、跨节点路由，以及 IDE 的 HTTP 接口与 DTO；`web` 只保留组合装配与全局
错误映射。视图生命周期、64 个视图上限与 revision/绑定 epoch 见下文[IDE 服务](#ide-服务)与 [IDE](modules/ide.md)。

**插件**：构建期注册安装定义与配置 Schema，实例按类型交出独立插件工具与产品贡献；插件目录快照在启动时校验产品目录依赖
与名称并冻结，失败候选释放资源。

## 环境与 Daemon

### 环境注册与对账

环境身份由不可变 name 与内部 UUID 共同表达：name 创建后不变，UUID 用于连接、Work、安装目录与服务定位。Environment 记录卡片备注和 Studio 管理的主机设置；本地绑定信息确定 Daemon 连接的 Studio。安装命令绑定卡片并启动受管服务；更换 Studio 地址时，从新地址复制该卡片的安装命令并在原主机运行，由安装器重新绑定。卡片版本用于并发更新；修改后发布 `environment_changed`。
`environment_connection` 同时承载路由租约、连接状态、`ready_metadata`（Daemon 版本与宿主信息）与运维事件窗口；
`cluster_node` 记录节点身份与存活。READY、HEARTBEAT 与断开都以
`(environment_id, owner_node_id, lease_token)` 为围栏，心跳只续租，状态、宿主信息与运维事件真正变化时才发布
`environment_changed`。自然到期没有数据库写事件，由读取时按截止点判定。

连接状态与卡片设置的应用状态分别跟踪。READY 表示 Daemon 已连接并就绪；设置保存后由当前 owner 同步，Daemon 应用结果反馈到 Environment 运行状态。Environment 卡片设置的协议及配置方式见[连接与能力设计 §6.2](connection-refactor.md#62-路由调用与配置)。

跨节点由 `cluster_node` 注册、单跳内部认证与路由租约协调：节点滚动发布时先停止认领与本地执行准入，按物理句柄在
同一个总 deadline（默认 `60s + 30s`）内排空本机执行，向 Daemon 发送 GOAWAY 并释放路由租约、移交可 reattach 的
远端工具，最后反注册；无法证明退出时保留退出日志与目录锁到 JVM 退出。`/ws/client` 的事件跨节点载荷与 IDE 集群接口
走内部路径。内部路径强制使用经证书校验的 HTTPS，配置的 internal origin 不是 https 时启动失败，登记的非 https
origin 不产生路由；HMAC 只负责节点身份与防重放，正文完整性与机密性由 TLS 承担，见
[Platform](modules/platform.md#跨节点内部认证)。

### 控制面与主机能力

Studio 与每个 Environment Daemon 通过一条 WSS Noise IK + Mux 连接通信。注册完成后，`control` 负责连接管理：存活与运行状态、基础设置、授权 grant、更新及 P2P 信令；业务能力在独立 `capabilities` 流上协商，宿主工具调用、执行期 RPC、IDE 命令与 Local Agent 回合控制也走该流；Local Agent 回合事件和游标确认使用 `agent-turn`。IDE 的跨节点 HTTP 转发使用独立的 `ide-http` 流，不复用 `control` 或端到端 `ide-data`。控制消息使用 Protobuf Envelope 与四字节大端长度前缀。Studio 按当前连接代次和 Environment 路由租约处理调用；同一 Daemon 实例重连时恢复既有调用，不重发已发出的执行请求。

IDE 数据由浏览器通过获授权的端到端 Mux `ide-data` 流打开。浏览器与 Daemon、Daemon 与 Daemon 的连接先经 Studio relay 建立，随后可切换到 WebRTC P2P；两种承载都运行相同的 Noise IK + Mux 端到端连接。连接 grant 允许建立对端会话，按 `file`、`exec`、`ide-data` 与操作/视图引用签发的 stream grant 控制具体流，IDE grant 同时绑定 `bindingEpoch`。Studio 对 grant 续期或撤销，Daemon 以 ACK 确认更新已应用。预签名对象存储上传仍由 Daemon 直连；归档 Environment 时关闭活动连接。

能力目录由 Harness 定义，Studio 与 Daemon 各实现同一目录。Daemon 注册后通过 `capabilities` 流公布目录，Studio 按注册目录协商启用能力；Daemon 应用选择后回确认，只有完成协商的能力可操作。宿主工具调用由该流承载。能力带输入 Schema 与默认超时，内部能力与映射为模型工具的能力分开。能力或协议不匹配时相应能力不可用并返回稳定错误，不将未知能力静默视为可用。调用契约区分发送前确定未执行与可能已被接受的结果；后者禁止自动重放。成功启动后事件流为若干 progress 再到一个 terminal，迟到事件丢弃。能力配置机制见[连接与能力设计 §6.2](connection-refactor.md#62-路由调用与配置)，具体能力及其输入契约见 [Harness Environment](modules/harness-environment.md)。

大文本落在 Daemon 本地并回传有界 tail，Agent 分页读取；资源上传由平台分配预签名 PUT，Daemon 直连 S3 上传后提交，
重试只重放同一 transfer。

### IDE 服务

Daemon 托管受管 code-server。Studio API 创建和恢复视图、裁决用户与 ChatSpace 权限；浏览器 `/ws/client` 连接登记 `ide-use` 意图，IDE pane 取得绑定后使用当前 Environment/Daemon 实例的目标和 binding epoch 打开 `ide-data` Mux stream。浏览器的 IDE WebSocket 数据流不经 Studio HTTP 数据网关。IDE HTTP 请求（包括 IDE 页面资源请求）由 Studio 经 `ide-http` Mux 流转发到 Daemon owner；不使用 `ide-data` 承载 HTTP。每个 Daemon 进程最多 64 个视图；`browserSessionId` 标识 tab 恢复会话，`eventNodeId` / `connectionId` 证明当前连接的使用意图，`claimId` 用于绑定操作幂等。

- `OPEN_VIEW` 在同一入口内完成 view 资源与当前连接绑定：create 携带 `expectedBindingEpoch=0`，resume 携带最后确认的正 epoch，并核对预期 Daemon 实例；同一 claim 重放不分配新 epoch，resume 不创建资源或占新容量。旧 claim/epoch 返回 `STALE_BINDING`。
- Studio 仅对已验证的活动视图绑定向 Daemon 下发 `ide-data` stream grant；grant 包含视图引用与绑定 epoch。浏览器通过 `ide-use` 证明当前活动视图，Studio 根据已接受快照与权限变更续期或撤销 grant；授权撤销或租期到期会终止其保护的流。
- create、绑定、目录变更、关闭、进入 CLOSING 与到期删除推进 IDE revision。`OPEN_VIEW`、目录变更、关闭及列表回执携带完整 `{revision, views}`，快照按 `viewId` 排序，表示已提交状态。
- 正常关闭经 bridge 触发原生关闭，用户在 IDE 内选择保存、不保存或取消；等待期间数据面保持可用，取消则视图回到打开状态，只有全部关闭且清理完成才释放资源。
- 安全回收要求获得未保存文档的完整备份或明确的干净快照；无法证明安全时保留隔离的 CLOSING 视图与资源，不自动丢弃草稿。
- 工作区 IDE 窗格管理视图，VS Code 管文件和目录。Open Folder 由 bridge 走原生保存、放弃或取消，Daemon 以新宿主的目录确认结果。窄屏布局可由 bridge 收起侧栏与面板，不修改用户设置。

### 代理与在线更新

Environment 网络设置在 Studio 卡片中管理，独立于 Studio 系统网络设置；配置职责与协议细节见[连接与能力设计 §6.2](connection-refactor.md#62-路由调用与配置)。代理故障可由操作者在卡片设置中修正，恢复主机到 Studio 的网络连接后 Daemon 会重新接收设置。

- Bash、LSP、code-server 与 IDE 终端使用宿主进程环境。
- 在线更新由平台下发目标版本并使用官方安装器；安装器校验归档、替换程序与服务定义。更新失败会恢复到先前版本，成功以新版本 READY 为准。

## 一次请求的执行链

```text
产品（ChatSpace createSession + 可选 OpeningTurn / 已有 Thread turn submission） ──▶ HarnessRuntime
  ──▶ 短事务：Session / ROOT / Thread 与首轮输入原子提交，或 Start/Append 入队并登记 THREAD Work
  ──▶ Worker claim
  ──▶ ThreadProcessor 选择下一项 durable action
  ──▶ TurnResolver（平台）解析 Agent、环境、技能、工具与 system prompt
  ──▶ Driver（Builtin 为 ModelProcessor）──▶ ModelGateway ──▶ Provider
  ──▶ 工具调用 ──▶ ToolGateway ──▶ ResourceReadGateway（resource:// URI）或环境能力（本地绝对路径、shell、LSP）
  ──▶ 围栏写回 checkpoint 或终态 ──▶ Thread Snapshot 推送
```

- ChatSpace 新建阶段在空间边界校验归属，并调用 `createSession` 创建 Session、ROOT、Thread 与资源放置；有首条输入时以 `OpeningTurn` 同事务接受，不走内部命令批次。续写阶段校验 Thread 与目标，物化附件并冻结本回合设置，使用 Start/Append turn submission。Session 拥有 append-only Entry Tree，Thread 保存 head、命令 cursor、控制状态与单调 version，邮箱与 Work 在同一事务登记。
- system prompt 由平台在回合解析时组装：Agent 正文、当前环境、已配置技能的名称与描述及 task/subagent 说明按实际注入的工具与
  目录快照生成，模板由 `PromptRenderer` 以严格 section 渲染；未注入的内容不出现，日期等易变信息不进入固定文案。
- 流式输出在当前 execution 内有界聚合并推送有损 delta；checkpoint、重试与终态在短事务中复验 attempt 与 Work
  所有权，提交后才发布 realtime 事件。
- 审批与 `ask_user` 是持久等待：等待期间释放 Worker，人工决定按冻结调用、身份与提交约束接受后登记后续 Work。
- 模型用量随 assistant Entry 保存为 durable 事实；金额不是 durable 事实，读取时按当前价格用精确十进制现算，压缩
  输出按其冻结的执行模型计价，模型组按本次实际执行的成员计价。

## Composer 与 LocalAgent 控制

Thread Composer 仅在执行根空闲且操作者是该 Agent 的拥有者时允许修改执行选择。BuiltinAgent 使用模型目录中的模型与 variant；LocalAgent 使用宿主发现的模型与 effort。LocalAgent 模型列表按 Composer 打开模型选择器时查询，支持 `disabledReason` 的模型不可选；模型只有一个 effort 值时直接应用，多档位时先选模型再选择 effort。未选择覆盖值时沿用 Agent 默认配置或 CLI 默认值。接受 LocalAgent 回合时，所用模型与 effort 随冻结的回合设置保存在 `TurnStart` entry 历史中，不依赖之后读取 Agent 当前设置。

空闲时的 YOLO 开关仅属于执行根：只有根 Thread 可修改，且其 history 没有 open TurnStart、没有排队命令；若执行未停止，当前 head 也不能是引用该根未结束回合的继续状态。授权与提交回合相同，开启时记录该操作者。执行期间则由当前获准 Actor 修改；操作者变化会清除旧授权，Fork 创建的新执行根默认关闭。LocalAgent 沿用宿主 CLI 的权限行为，不提供 Studio 按次审批或 YOLO 控件。

Composer 的消息历史游标按已持久化的历史用户消息、已排队用户消息、当前草稿排列。浏览历史只临时替换编辑内容，不覆盖草稿槽；向上/下移动在历史与草稿间导航，真实编辑才更新草稿。历史消息与队列由 Thread 投影提供，Composer 仅维护当前导航游标。

## 执行权与恢复

全部后台调度共用单一 `durable_work` 邮箱：内核的 `THREAD` 与 `TOOL`、Builtin 的 `MODEL`、Canvas 的 `CANVAS_RUN` 与 ChatSpace 的 `SCHEDULE`。到期 Work 经 claim 获得随机 token 与数据库时钟截止点，heartbeat 只续租当前
owner，checkpoint、终态与 reschedule 再次复验执行权。绑定环境的 Work 还要求目标节点持有该 Environment 的 READY
路由租约。

节点内另有有界 admission：模型与工具在真正发出请求前获取名额，容量不足直接返回可重试结果。节点容量只用于限流，
恢复始终依据 PostgreSQL 中的 Work 与租约。

| 场景 | 恢复依据与处理 |
| --- | --- |
| 通知丢失或监听重建 | 固定轮询发现到期 Work，并全量 resync 订阅 |
| Worker 退出 | 租约到期后由合格节点重新 claim |
| 节点滚动发布 | 排空后释放路由租约，在途远端工具移交给其它节点 |
| 节点崩溃 | 租约到期重新认领；结果不确定的外部执行收敛为未确认事实，Thread 需显式放弃才离开运行态 |
| 旧回调晚到 | token、attempt、version 与 wake version 围栏使写回成为 no-op |
| 重复命令 | 幂等键与 cursor 返回已有结果或拒绝冲突 |
| 浏览器断线或快照超限 | 重订阅追上 live 快照；有缺口或收到快照回读提示时重新读取权威事实 |
| Daemon 连接中断 | 同实例重连按 journal 重放；在途远端工具由认领该 `TOOL` Work 的节点重新挂接，不重发 `INVOKE` |
| Blob 清理中断 | 持久 cleanup 状态与 token 支持后台继续 |

多节点共享 PostgreSQL 与 Blob Storage，路由、邮箱、Work 与通知经数据库协调。数据库不可达时停止依赖 ownership
的准入与写回；租约围栏只保护内部状态，外部执行结果必须由确定响应、查询或人工核实确认。实现见
[Platform](modules/platform.md) 与 [Durable Work](modules/work.md)。

## 浏览器读取与前端分层

### 快照与订阅

浏览器先加载 Snapshot，再建立订阅；服务端的订阅握手封住 cursor 读取窗口：

```text
subscribe -> 注册资源 -> 读取 durable cursor -> subscribed(cursor) -> events
```

- Thread 按 Entry 游标推送快照，辅以有损 realtime 增量；执行树按根 Thread 推送完整快照。Canvas 的 revision 与
  ChatSpace、Interactions、Environments 的变更事件提示浏览器回读。
- Thread 和执行树的单帧快照放不下时，服务端只对该资源发送回读提示。能定位资源的坏载荷也仅影响该资源；
  无法解析的连接级帧仍会终止连接。终态始终来自数据库事实，不从有损增量推断。
- 通知的生产方拥有 channel 与 payload 协议：Harness 的 thread version、执行树、交互，Canvas 的 revision，
  ChatSpace 的变更与环境变更。`VersionNotificationHub` 承担按 key 注册与以权威 version 作 ack cursor 的通用语义，
  `NotificationInvalidationHub` 只做定点失效；组合根持有 LISTEN 循环（durable 通知与 realtime 各一条）并按绑定投递与 resync。
- 通道与帧格式见 [Web](modules/web.md)，合并与恢复见 [Frontend](modules/frontend.md)。

### 前端分层

| 目录 | 职责 |
| --- | --- |
| `app` | 组合根：路由、providers、页面与弹窗贡献的组装 |
| `platform` | 应用外壳与扩展契约：`AppShell`、`WorkbenchShell`、贡献类型 |
| `features` | 业务特性：通用 `thread` 与 `canvas`、`catalog`、`chat-space`、`environment`、`extensions`、`settings` |
| `shared` | API 客户端与生成契约、事件通道客户端、冲突处理、国际文案、通用 UI |

- 页面、弹窗与工具渲染由应用贡献在组装时冻结：重复 id 直接报错，没有运行时注册、卸载或优先级。
- 生成契约 [`contracts.ts`](../frontend/src/shared/api/generated/contracts.ts) 由 web 测试源码的生成器产出，
  用 [`write.sh`](../scripts/dev/verify/generated-contracts/write.sh) 重新生成，漂移由 `TsContractArtifactTest`
  拦截。
- IDE 视图由工作区的 IDE pane 承载：窗格切换与布局变化保留同一 iframe；每次经侧栏或 New Window 打开都会分配独立 `viewId` 并经工作区窗格流程放置，既有多窗格与既有视图保持独立。
- `shared/app-events` 是唯一的事件通道客户端：严格 codec、重连退避、按资源同步的 hook；页面只消费资源信号。

## 数据模型

数据库只有一个 Flyway baseline，按归属模块分段：

| 段 | 内容 |
| --- | --- |
| 1 | 共享基础：全局 Blob（`storage_blob`）、上传（`storage_upload`）、图片档位模型视图（`storage_image_model_view`）与对象清理（`storage_object_cleanup`） |
| 2 | 平台内核存储：账号与登录会话（`studio_user`、`login_session`）、环境（`environment`、`environment_connection`、`cluster_node`）、单行 `system_setting`、Harness 执行协议（`harness_session`、`harness_entry`、`harness_thread`、`realtime_subscription`、`harness_thread_command`、`harness_tool_invocation`、`durable_work`、`harness_thread_join`、`harness_thread_stop_receipt`、`harness_execution_exit`）与 Session 引用（`session_blob_ref`） |
| 3 | 平台 Driver 存储：目录（`provider`、`model`、`agent`、`model_group_cooldown`）、插件（`plugin_configuration`、`plugin_credential`、`plugin_auth_attempt`）与 `builtin_model_invocation` |
| 4 | 产品表：Canvas（`canvas_*`）与 ChatSpace（`chat_space*`） |

- 表与 SQL 只由归属模块访问：产品表由产品模块维护，目录、设置、存储、环境与插件由平台维护，`harness_*` 由平台的
  内核存储适配包维护，`builtin_model_invocation` 由平台的 Builtin 适配包维护。
- 引擎表的领域语义由 harness 定义，DDL 与 SQL 实现归平台；新增 Driver 只在自己的适配分包内加表，不改通用存储。
- 产品表只引用 harness 的公开身份（Session、Thread），不复制引擎内部状态，也不 join 引擎内部表做查询。
- 约束表达真实不变量：Agent 定义的 `execution` 形状与 USER 类型必须有执行方式、`durable_work` 的租约成对与类型格式、Agent Skills 名称列表的格式。
- 关系、索引与约束细节见 [Schema](modules/schema.md)。

## 部署与安全条件

Studio 提供内建账号登录与 ADMIN/USER 授权；浏览器会话使用 `HttpOnly`、`SameSite=Strict` 的 `studio_session` Cookie，写 API 与事件 WebSocket 握手执行精确同源校验。管理员管理空间与成员，不因角色获得内容访问权；正文只向当前成员开放。移除成员暂停其在该空间的自动任务；账号停用撤销登录并暂停其所有空间的自动任务，成员分配不变。登录授权不替代部署边界的网络保护。默认本地栈监听 `127.0.0.1`；局域网或公网部署必须配置 TLS 与访问控制。多节点部署的节点间流量由应用强制 HTTPS 并校验证书，HMAC 用于节点身份与防重放。

每个 Environment Daemon 在指定主机上以其服务运行账号执行文件、进程、LSP 与受管 IDE 能力；宿主信息仅用于展示和运行协作，不形成沙箱。同一 Environment 的 Daemon 主机由使用它的 Studio 用户共享，不按 Studio 账号隔离主机文件或进程。Daemon 没有文件系统沙箱，能力所及由服务运行账号的主机权限决定。插件与 Contributor 在 Studio 进程内运行，属于可信代码。

- HTTP 边界严格校验 UUID、cursor、sealed union 与 JSON 形状，拒绝未知或重复字段及错误类型。
- 资源访问按业务持有关系授权；UUID、URI 与跳转地址只用于定位。Session 资源接口要求该 Session 持有资源引用；本地文件权限与隔离由所选 Environment 在执行入口落实。
- Provider、MCP、Daemon 与插件凭据经受控入口写入，普通 DTO、日志与 Debug 保持脱敏；它们以明文存入 PostgreSQL，
  保护依赖数据库访问控制与备份加密。技能仓库令牌不回显，也不下发给 Daemon。
- 注册令牌文件要求 owner-only 权限；路径操作要求显式绝对路径，只有进程执行要求显式绝对 `workdir`。
- 代理只支持无认证的 HTTP 代理，Backend 与各卡片分别使用自己的代理；在线更新只由官方安装器执行，Daemon 不自行替换制品。
- 生产变更需经过审批并准备可恢复备份；备份同时覆盖 PostgreSQL 与 S3 数据及部署密钥。

首次运行见[项目 README](../README.md)，参数与生产操作见[部署与运行](operations/deployment.md)，开发与质量入口见
[开发与测试](operations/development-and-testing.md)。漏洞报告见 [Security Policy](../SECURITY.md)。
