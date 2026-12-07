# Harness Agent Builtin

`harness-agent-builtin` 是第一方 Builtin Agent Driver。它实现 [Harness Runtime](harness-runtime.md) 的 `AgentDriver` 契约，拥有 Builtin 分支的模型生成状态、Turn 解析、请求物化与响应物化。自动压缩的阈值判定与切点规划在平台 Turn 解析和 Runtime；Builtin 的模型调用、流式 checkpoint、重试与模型组推进都在本模块完成。

模块内部生产依赖为 `kk-studio-common`、`kk-studio-harness-model` 与 `kk-studio-harness-runtime`，另依赖 SLF4J 和 Jackson；不依赖 Spring、JDBC、HTTP 或模型 SDK，也不依赖 Platform。依赖声明见 [`pom.xml`](../../harness/agent-builtin/pom.xml)，方向由仓库检查 [`check.mjs`](../../scripts/dev/verify/repository/check.mjs) 守护。

## Driver 边界

[`BuiltinAgentDriver`](../../harness/agent-builtin/src/main/java/fun/fengwk/kkstudio/harness/builtin/driver/BuiltinAgentDriver.java) 由组合根直接装配，使用分支 `BranchSettings.execution` 中的 `ExecutionSelection`（`driver = "builtin"`，settings 经 [`BuiltinExecution`](../../harness/agent-builtin/src/main/java/fun/fengwk/kkstudio/harness/builtin/driver/BuiltinExecution.java) 解析为 `ModelSelection`）选择模型。Driver 方法在 Runtime 已开启的事务内执行，不开启新事务、不执行外部 I/O；Provider I/O 由 MODEL Work 路径承担。

| 方法 | Builtin 行为 |
| --- | --- |
| `resolveTurn` | 调用 [`TurnResolver`](../../harness/agent-builtin/src/main/java/fun/fengwk/kkstudio/harness/builtin/port/TurnResolver.java)，把 Resolved 结果校验为冻结 `ModelRequestSpec`、上下文窗口、输出预算与能力；Accepted 由 Runtime 调用 `install` |
| `install` | 通过窄提交端口在同一事务创建 `READY` 的 [`ModelInvocation`](../../harness/agent-builtin/src/main/java/fun/fengwk/kkstudio/harness/builtin/port/store/ModelInvocation.java)，并返回 MODEL Work 请求供 Runtime 调度 |
| `lockState` | 按 open `TURN_START` 锁定当前 generation；terminal 但尚未物化时为 `RESPONSE_PENDING`，否则为 `ACTIVE` 或 `NONE`；`workTarget()` 声明以 `ModelInvocation` id 为键的 MODEL Work，Stop 据此锁定并删除 |
| `applyResponse` | 经 [`ModelOutcomeAppender`](../../harness/agent-builtin/src/main/java/fun/fengwk/kkstudio/harness/builtin/processor/ModelOutcomeAppender.java) 把终态物化为 Assistant / Error / Compaction / ToolBatch 历史 |
| `completeToolBatch` | 校验 generation 已附着到当前 Assistant head，并删除临时 ModelInvocation |
| `stop` | 把在途生成收敛为 `ASSISTANT_ERROR(CANCELLED)` 或携带已冻结流式内容的 `ASSISTANT_ABORTED` barrier，并取消 generation；返回的 `executionIds` 是该 generation 的 ModelInvocation id，Stop 事务提交后用于取消本地执行 |
| `works` / `cancelWork` | 注册以 `ModelInvocation` id 为键的 MODEL Work 处理器；Stop 提交后取消对应本地执行 |
| `lockThreadStateForDeletion` / `deleteLockedThreadState` | Thread 深删时先按 id 升序锁定 ModelInvocation 并返回 MODEL Work，待 Work 与 ToolInvocation 删除后再经 BuiltinStore 删除这些私有行 |

Builtin 的私有持久化端口是 [`BuiltinStore`](../../harness/agent-builtin/src/main/java/fun/fengwk/kkstudio/harness/builtin/port/store/BuiltinStore.java)，只含模型私表操作，不继承 Harness 公共事务视图。同步 Driver 回调经 Driver storage 取得该视图；异步 MODEL Work 经 Runtime 的 `DriverWorkCommits` 在 claim-scoped 短事务内取得受限提交能力。Entry/head、Work、Join、Stop 与执行退出仍由 Runtime 独占提交。所有视图都绑定当前物理事务，不自行开启事务。

## 模型生成状态

`ModelInvocation` 是一条 Thread 至多一行的当前生成事实，保存冻结请求、状态、`attempt`、流式 checkpoint、终态结果、失败 attempt 审计、可选的 Provider replay 与模型组进度。状态机为：

```text
READY   -> RUNNING（准入通过）/ FAILED（准入拒绝或请求物化失败）/ CANCELLED
RUNNING -> SUCCEEDED / FAILED / CANCELLED / UNKNOWN / READY（重试）
```

`attempt` 只在 `READY -> RUNNING` 上 +1，且该转换在请求发出之前持久化。失败 attempt 以 [`ModelAttemptFailure`](../../harness/agent-builtin/src/main/java/fun/fengwk/kkstudio/harness/builtin/port/store/ModelAttemptFailure.java) 追加审计，下一次 attempt 用同一冻结请求重新发起；`CONTEXT_LIMIT`、`CANCELLED`、认证/计费终态与上游明确 `retryable:false` 不会因 HTTP 状态白名单而重试。

[`ModelRequestSpec`](../../harness/agent-builtin/src/main/java/fun/fengwk/kkstudio/harness/builtin/port/store/ModelRequestSpec.java) 冻结一次调用不可变的请求契约：

```text
providerType / model / variant / outputTokens
systemInstruction / systemSections / toolBindings / subagentBindings
imageInputTier / groupExecution?
```

`imageInputTier` 是必填的冻结图片档位；重放时直接读取，缺失或非法的值会使解码失败。

完整历史、Provider tools、YOLO、凭证与端点都留在各自事实源里；`systemInstruction` 是这些 sections 按名称自然排序、以空行连接的当前值视图。SYSTEM 历史只保存模型可见工具定义；Environment、Contributor 等执行路由保留在冻结的 `ModelRequestSpec` / `ToolBinding` 中。[`ModelRequestMaterializer`](../../harness/agent-builtin/src/main/java/fun/fengwk/kkstudio/harness/builtin/model/ModelRequestMaterializer.java) 每次 attempt 从不可变 `EntryPath` 与冻结 Spec 纯内存重建供应商中立的 `ProviderRequest`。存在完成压缩时，以摘要 wrapper 替代切点前历史，并从切点原样回放保留段；Claude 保留段的 thinking 因签名绑定旧前缀而被移除。Anthropic 压缩分支的首个请求可尝试复用切点前最后一条 assistant 的输入前缀。只有该回复记录了相同逻辑模型与 variant、原请求的 `requestedAt`，且全部非零缓存写入都归入同一个已报告 TTL 桶时，才以 `requestedAt + TTL` 作为到期时间；时间顺序不可信或分支开始时已到期则不生成候选。候选指向该 assistant 之前的逻辑消息，由 [Harness Model](harness-model.md) 在编码时再次校验时效、当前端点能力和目标块。当前请求仍使用冻结的 `ModelVariant.promptCacheRetention` 档位和 Session UUID 缓存键。

请求先经 `VisibleHistory.forExecution`：跨 Actor、Agent 配置或 Provider 时，旧段只回放共享消息和工具结果，当前指令按冻结配置重建。跨身份不复用旧请求缓存前缀；Local 原生工具摘要以文本参与历史，不生成协议工具调用。

Invocation 冻结所选 Model 与 Variant；模型组按顺序冻结每个成员及其所选 Variant，成员切换时整体使用该成员快照。assistant 回复持久化本次请求实际声明的 effort（未声明或 `off` 时为空）；后续回放读取该历史事实，不根据当前模型 variants 反查。新 invocation 使用最新配置，重试与重启沿用冻结请求。

[`ProviderMessageProjector`](../../harness/agent-builtin/src/main/java/fun/fengwk/kkstudio/harness/builtin/request/ProviderMessageProjector.java) 把语义上下文投影为 `ProviderMessage`，投影只影响本次请求，从不改写 durable 历史：

- 对话历史投影为 `USER`、`ASSISTANT`、`TOOL`。支持中途 system message 的 Anthropic 模型由顶层 `systemInstruction` 承载最新 baseline，后续 SYSTEM 变更紧随下一条用户侧输入（`USER` 消息、`CUSTOM_MESSAGE`、`NOTIFICATION` 或 `FORK`）之后投影为 `SYSTEM` messages（`USER -> SYSTEM -> ASSISTANT`）；其它模型按段落名规约 baseline 与增量，只发送当前有效正文，不拼接历史替换说明。重复的段落值不累积，删除移除对应段落，新 baseline 重置上下文。
- 历史工具调用与结果始终按 durable Entry 投影；当前 `toolBindings`、Environment 或工具定义变化不会把它们降级为 USER 文本。
- 未配对的历史调用在本次请求中补 error 结果 `No result provided`，不写历史；assistant 保留时透传内部 effort 元数据，整个 assistant 被移除时元数据也随之移除。
- 编辑类结果的模型可见 diff 从持久化的 `details.editReview` 纯内存派生；投影、压缩预算估算与请求预览共用同一派生内容。

[`ModelRequestSpecJsonCodec`](../../harness/agent-builtin/src/main/java/fun/fengwk/kkstudio/harness/builtin/port/store/ModelRequestSpecJsonCodec.java) 是冻结 Spec 的严格确定性 JSON codec，拒绝重复键、尾随内容与未声明字段。

## MODEL Work 与流式执行

[`ModelProcessor`](../../harness/agent-builtin/src/main/java/fun/fengwk/kkstudio/harness/builtin/processor/ModelProcessor.java) 消费 Dispatcher 已 claim 的 MODEL Work；该类型由 `BuiltinAgentDriver.works()` 注册，Web 组合根只把 `DriverRegistry` 汇总的处理器交给 Dispatcher。进程内执行治理组合复用 Work SPI 的 [`ClaimedExecutionSupport`](../../harness/runtime/src/main/java/fun/fengwk/kkstudio/harness/spi/work/ClaimedExecutionSupport.java)：所有权校验、按 invocation 的准入与 execution 登记、派发前的租约 margin、本地取消 / 关闭与活跃执行查询都由骨架提供。异步 worker 的 prepare、启动、checkpoint 与终态提交通过 Runtime 的 `DriverWorkCommits` 在各自 claim-scoped 短事务内完成；围栏失败抛唯一的 [`ClaimLostSignal`](../../harness/runtime/src/main/java/fun/fengwk/kkstudio/harness/spi/work/ClaimLostSignal.java)。这些事务仅提供 worker 所需的 Thread、当前 claim 与私有存储操作，不暴露任意公共写入或执行树锁。`ModelExecutionLauncher` 先物化请求并调用 [`ModelGateway`](../../harness/agent-builtin/src/main/java/fun/fengwk/kkstudio/harness/builtin/port/ModelGateway.java) 的 `admit`：

- `Busy` 按 `retryAfter` 重排；
- `Rejected` 与请求物化失败的确定性问题转 `FAILED`，都不曾发出请求；
- `Admitted` 后先持久化 `READY -> RUNNING`，这一步同时是陈旧启动围栏。

随后 [`ModelExecution`](../../harness/agent-builtin/src/main/java/fun/fengwk/kkstudio/harness/builtin/processor/ModelExecution.java) 在独占虚拟线程上阻塞执行，结束后提交终态；Stop、租约丢失与关闭只需 interrupt。执行编排把增量接收、推送窗口与追帧节奏交给 [`ModelStreamPublisher`](../../harness/agent-builtin/src/main/java/fun/fengwk/kkstudio/harness/builtin/processor/ModelStreamPublisher.java)，累计 text/thinking 的 checkpoint 落库与 RUNNING + attempt + claim 围栏交给 [`ModelCheckpointCommitter`](../../harness/agent-builtin/src/main/java/fun/fengwk/kkstudio/harness/builtin/processor/ModelCheckpointCommitter.java)，成功 / 重试 / 失败 / UNKNOWN / 模型组终态的提交事务交给 [`ModelTerminalCommitter`](../../harness/agent-builtin/src/main/java/fun/fengwk/kkstudio/harness/builtin/processor/ModelTerminalCommitter.java)。三者共享同一把锁，checkpoint 与终态提交保持串行。旧租约过期的 RUNNING 按当前 attempt 计入 [`InvocationRetryPolicy`](../../harness/runtime/src/main/java/fun/fengwk/kkstudio/harness/api/retry/InvocationRetryPolicy.java)：允许重试则记一条失败 attempt 回到 `READY`，预算耗尽才终止，同一 attempt 绝不重放。

流式增量在内存合并，按 [`ModelStreamConfig`](../../harness/agent-builtin/src/main/java/fun/fengwk/kkstudio/harness/builtin/processor/ModelStreamConfig.java) 的窗口推送有损增量；累计文本按独立节奏落库为 checkpoint，提交成功后才发布 checkpoint 事件，集成方也可以请求当前 owner 立即追帧。默认值为 50ms 推送窗口、256 个事件、64 KiB 增量载荷与 1500ms checkpoint 间隔。旧 attempt、租约丢失或 Stop 竞态立即停止发布，绝不补写未提交批次。

Gateway 返回 `Unknown` 表示请求可能已发出，但结果无法确认。即使本地增量校验失败，也保留 Gateway 错误并提交 `UNKNOWN`，不重试、不切换模型组成员。Gateway 已确认成功或失败时，非法增量仍按 `INVALID_RESPONSE` 处理。

成功响应在落库前先经 [`ModelResponseValidator`](../../harness/agent-builtin/src/main/java/fun/fengwk/kkstudio/harness/builtin/processor/ModelResponseValidator.java) 校验 canonical 不变量，再由 [`ModelResponsePlanner`](../../harness/agent-builtin/src/main/java/fun/fengwk/kkstudio/harness/builtin/processor/ModelResponsePlanner.java) 规划 ToolBatch：COMPLETE 下的有效调用为 `READY`，schema 不合法为 `FAILED(INVALID_TOOL_ARGUMENTS)`，未知工具为 `FAILED(UNKNOWN_TOOL)`，LENGTH 截断为 `FAILED(MODEL_OUTPUT_TRUNCATED)`。每个工具调用的历史动作由 [`ToolHistoryActions`](../../harness/agent-builtin/src/main/java/fun/fengwk/kkstudio/harness/builtin/processor/ToolHistoryActions.java) 在持久化前经 Tool 历史渲染器冻结；任何缺失或失败都退化为不冻结，绝不阻断模型调用。

[`ModelOutcomeAppender`](../../harness/agent-builtin/src/main/java/fun/fengwk/kkstudio/harness/builtin/processor/ModelOutcomeAppender.java) 只把已提交的终态物化为不可变历史 Entry，并维护 ModelInvocation 的 attach-then-delete；它不推进 Thread head、不 request Work、不 complete claim，这些仍由 Runtime 掌握。失败 attempt 由 [`ModelAttemptFailureAppender`](../../harness/agent-builtin/src/main/java/fun/fengwk/kkstudio/harness/builtin/processor/ModelAttemptFailureAppender.java) 按顺序写成透明的 `MODEL_ATTEMPT_FAILURE` Entry，[`ModelAttemptMaterialization`](../../harness/agent-builtin/src/main/java/fun/fengwk/kkstudio/harness/builtin/port/store/ModelAttemptMaterialization.java) 在删除临时行前校验结果路径已精确物化每个失败 attempt。[`BuiltinHistoryPayloadMapper`](../../harness/agent-builtin/src/main/java/fun/fengwk/kkstudio/harness/builtin/history/BuiltinHistoryPayloadMapper.java) 把 Provider 响应投影为公共 Assistant payload，保留 stop reason、七维 usage、可选解码时长、实际模型、请求时刻与 service tier。

费用不是 durable 事实：读取时按当前目录定价用 [`ModelCost`](../../harness/model/src/main/java/fun/fengwk/kkstudio/harness/model/ModelCost.java) 精确现算（`BigDecimal`，总额等于 input、output、cacheRead、cacheWrite、reasoning 五个互斥计费类别之和）。[`ModelPricing`](../../harness/model/src/main/java/fun/fengwk/kkstudio/harness/model/ModelPricing.java) 由基础费率与按顺序应用的覆盖、倍率规则组成；协议映射由 [Harness Model](harness-model.md) 承担。

## 模型组

模型组在逻辑调用开始时把组名、组版本、有序成员执行快照、降级状态码与冷却秒数冻结进 [`ModelGroupExecution`](../../harness/agent-builtin/src/main/java/fun/fengwk/kkstudio/harness/builtin/port/store/ModelGroupExecution.java)。成员切换只使用冻结快照，绝不重新读取 Catalog 混入新配置。当前成员与成员内普通尝试次数由 [`ModelGroupProgress`](../../harness/agent-builtin/src/main/java/fun/fengwk/kkstudio/harness/builtin/port/store/ModelGroupProgress.java) 推进；全局 `ModelInvocation.attempt` 仍是所有真实上游 attempt 的审计序号。

[`ModelGroupFailureDecider`](../../harness/agent-builtin/src/main/java/fun/fengwk/kkstudio/harness/builtin/processor/ModelGroupFailureDecider.java) 是唯一失败决策点：`CANCELLED` 与 `CONTEXT_LIMIT` 保留专用终止/压缩语义；命中组配置的 `fallbackStatusCodes`、普通重试预算耗尽，或本次失败本身不可重试（未命中 Provider 的 HTTP 重试白名单）时推进到下一成员；只有可重试且预算仍允许时才重试当前成员。明确不可重试语义不会被相同成员的 HTTP 白名单覆盖；显式配置的模型组换成员仍遵循该组既有 fallback 契约。Retry-After 仅对已获准的重试生效，与策略退避取较大值，秒数上限为一小时，不改变 attempt 预算。失败 attempt 与终态 AssistantError 历史写入有限 `ModelFailureMetadata`；HTTP/SSE 上游正文只用于有界分类与重试判定，原始正文及上游 code/request-id/cf-ray 不写入错误历史。成员冷却属于平台模型目录，通过独立事务绑定端口 [`ModelGroupCooldowns`](../../harness/agent-builtin/src/main/java/fun/fengwk/kkstudio/harness/builtin/port/store/ModelGroupCooldowns.java) 提供，不进入 Builtin 私表或请求 Spec。冷却读取不获取目录锁；启用冷却的组失败在任何 Harness 锁之前取得组资产及成员边的写入资格，再由同一物理事务提交冷却、invocation 与 Work 更新。平台以数据库时间判断冷却，校验冻结组版本并仅延长截止时间。

## 自动压缩

压缩触发不在 Builtin Driver 内：平台 Turn 解析按请求输入预算返回 `CompactionRequired`，溢出失败由 Runtime 直接启动一次补偿压缩。Builtin 只负责压缩分支的普通模型调用与工具禁用；切点选择统一由 Runtime 的 [`CompactionPlanner`](../../harness/runtime/src/main/java/fun/fengwk/kkstudio/harness/runtime/compaction/CompactionPlanner.java) 与 [`CompactionConfig`](../../harness/runtime/src/main/java/fun/fengwk/kkstudio/harness/api/compaction/CompactionConfig.java) 完成。压缩回合的父子结构、子 Thread 创建与 `SETTLE_OWNER_TURN` 结算仍由 [Harness Runtime](harness-runtime.md#压缩) 掌握。

## 私有查询

[`BuiltinRequestQuery`](../../harness/agent-builtin/src/main/java/fun/fengwk/kkstudio/harness/builtin/query/BuiltinRequestQuery.java) 是 Builtin debug 专属查询：在同一 Runtime 事务内锁定 Thread，读取当前 open Turn 的冻结请求，返回 [`BuiltinRequestView`](../../harness/agent-builtin/src/main/java/fun/fengwk/kkstudio/harness/builtin/query/BuiltinRequestView.java)（generation id、attempt 与 `ModelRequestSpec`）。没有当前 generation 时返回 empty，公共 ThreadSnapshot 不携带私有 request spec。

## 包架构

本模块的全部生产包都在 `fun.fengwk.kkstudio.harness.builtin` 之下，与 Runtime 的包根严格分离；跨模块不存在同名 Java 包，由 [`check.mjs`](../../scripts/dev/verify/repository/check.mjs) 的 main 包唯一性守卫校验。

| 包名 | 职责与边界 |
| --- | --- |
| `fun.fengwk.kkstudio.harness.builtin.driver` | `BuiltinAgentDriver`：Turn 解析、generation 锁定、响应物化、ToolBatch 收尾与 Stop |
| `fun.fengwk.kkstudio.harness.builtin.history` | Builtin 响应到公共历史的投影 |
| `fun.fengwk.kkstudio.harness.builtin.model` | 从冻结请求与 EntryPath 重建 Provider 请求 |
| `fun.fengwk.kkstudio.harness.builtin.port` | `TurnResolver` 在调用方事务内同步解析，`ModelGateway` 负责模型请求准入与事务外 Provider I/O，独立的 `ModelGroupCooldowns` 提供目录冷却能力，`BuiltinWorkType` 声明 MODEL Work 类型与加锁 rank |
| `fun.fengwk.kkstudio.harness.builtin.processor` | MODEL Work 的 Processor / Execution、流式节奏、响应校验与规划、结果物化与模型组决策 |
| `fun.fengwk.kkstudio.harness.builtin.query` | 当前 open Turn 冻结请求的只读 debug 投影 |
| `fun.fengwk.kkstudio.harness.builtin.request` | Provider 消息投影与解析结果契约校验，都是纯函数 |
| `fun.fengwk.kkstudio.harness.builtin.port.store` | Builtin 模型私表端口及跨层契约：Invocation、状态、请求规格与 codec、失败审计、checkpoint、模型组快照与物化校验；目录冷却由独立的 `ModelGroupCooldowns` 提供，事务视图加入调用方事务，不开启新事务 |

本模块只依赖 Runtime 的公开 API：`ClaimLostSignal`、准入票据与执行骨架提供 Driver 所需的公共能力，其内部登记结构保持私有。包名分离使越界使用无法通过编译。Runtime 的 Contributor 与内置工具位于 `fun.fengwk.kkstudio.harness.contributor.builtin`，不在本模块。

## 源码与测试

- 本模块测试验证 Builtin 自身的行为：Driver、私有状态、模型状态与请求物化、流式与重试、模型组、自动压缩和响应物化；此外 `runtime/` 子树在真实 Runtime 内核上回归 Builtin 参与的执行链（claim、执行退出、锁序、Stop、历史写入）。测试入口都在 [`harness/agent-builtin/src/test`](../../harness/agent-builtin/src/test/java/fun/fengwk/kkstudio/harness/builtin/) 下，按包与生产代码对齐：
  - `driver/`、`history/`、`model/`、`port/`、`query/`、`request/`：Driver 契约与校验、payload 投影、私有模型状态与请求物化、端口语义、只读查询、消息投影与冻结请求校验；
  - `processor/`：`ModelProcessor` / `ModelExecution` / `ModelTerminalCommitter` 的准入、流式节奏、终态与结果物化；
  - `provider/`：携带真实历史投影与 `ModelInvocation` 载体的跨层 wire 测试；
  - `store/testing/`：Builtin Store（`BuiltinStore`，运行在 `HarnessStore` 之上）的契约测试 `InMemoryBuiltinHarnessStoreContractTest`，以及内存实现与模型网关 fake；
  - `invocation/codec/`：invocation 值 codec 的共享测试 fixture；
  - `runtime/`：Runtime 内核集成。`runtime/processor/` 覆盖 Thread/Tool Processor 与 Builtin MODEL 执行的交汇（claim、租约恢复、执行退出、锁序）；`runtime/store/testing/` 提供 Runtime `HarnessStore` 契约（`HarnessStoreInvocationContract`、`HarnessStoreDeletionContract`、`HarnessStoreWorkContract`）、其内存实现与中立 store fixture；`runtime/history/`、`runtime/invocation/`、`runtime/port/`、`runtime/thread/` 覆盖 payload 映射、值 JSON、工具网关与上下文分类。
- ModelProcessor 的行为测试按关注点拆为 `ModelProcessorAdmissionTest`、`ModelProcessorStreamTest`、`ModelProcessorTerminalTest`、`ModelProcessorLifecycleTest` 与 `ModelProcessorGroupTest`；共享 fixture、Seed 和 fake 集中在 `ModelProcessorTestSupport`，Store 记录与失败注入统一使用 `RecordingStore`。
- 测试通过 runtime test-jar 复用中立 kernel fixture（`InMemoryHarnessStore`、Store 契约基类、`FakeAgentDriver`）；本模块的 test-jar 仍导出 Builtin 私有模型契约/fixture，供 Platform 等消费者使用，但 Runtime 内核测试和共享 fixture 不回流到本模块。
- 模块 `verify` 的 native `jacoco:check` 只校验本模块的 critical 类，逐类 `LINE` 覆盖率不低于 90%，清单在 [`harness/agent-builtin/pom.xml`](../../harness/agent-builtin/pom.xml)。Runtime 的关键类清单与门槛以 [`harness/runtime/pom.xml`](../../harness/runtime/pom.xml) 为准，由 runtime 自己的 check 负责，不存在跨模块 Ant report。

---

上级：[系统设计](../system-design.md)。相关文档：[Harness Runtime](harness-runtime.md)、[Harness Model](harness-model.md)、[Platform](platform.md)。
