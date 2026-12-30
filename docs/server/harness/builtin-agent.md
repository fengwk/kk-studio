# Builtin Agent Driver

Builtin Agent 由 Server 调用模型。模型提出 `edit` 时，[Builtin 驱动](../../../server/harness/agent-builtin/pom.xml) 校验回复并准备工具批，Runtime 负责审批和执行。工具结果写入历史后，再发起下一次模型调用。向模型服务发送 HTTP 请求和解析流式响应由 [Harness Model](model.md) 负责。

驱动标识为 `builtin`，支持从历史切点复制新会话（Fork），空闲压缩由摘要分支完成（`IDLE_SUMMARY`）。要判断为什么一次调用发了多次请求，先区分准入重排和已计次的重试：

```mermaid
---
title: 调用计次
---
flowchart TD
  R[待调用] --> A{本机准入}
  A -->|满载或异常| R
  A -->|获得名额| P{准备媒体并复核}
  P -->|成功| B[登记尝试与退出记录]
  P -->|可重排的异常| R
  P -->|非法输入| D
  B --> C[事务外请求模型]
  C -->|重试或换成员| R
  C -->|终态| D[唤醒分支处理结果]
  A -->|明确拒绝| D
```

只有登记尝试才消耗次数。模型调用成功只说明拿到了响应，分支仍要检查停止原因，不能据此认定文件已经修改。

## 请求冻结与历史上下文投影

驱动通过 `MODEL` 后台任务（无环境亲和、锁 `rank = 1`）推进执行。用户在生成中修改 Agent，不会改写正在重试的请求。

### 哪些设置会随调用保存

- **一次回合**：Platform 准备宿主规则和工作目录 `.agents/skills` 下的项目技能，按当前 Agent 指令、最终工具声明、可用子代理及委派状态组装提示。[提示组装器](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/task/AgentPromptComposer.java)仅在最终声明中有绑定环境的内置 `shell`，且执行人对当前 Agent 至少有一条可用的公开命令时，提示 `kk-cli --help` 和 `$KK_CLI_SKILL`。有读取权限才提示 `kk-cli skill list`。非空项目技能独立写入 `4-skills`，不依赖 `shell`，不拼入环境技能包清单；环境段只含已知的操作系统、架构与工作目录，不注入空间、Session、Thread、环境 ID 或 MCP、插件清单。没有新宿主准备结果的续写或通知输入从可见历史沿用环境、技能和宿主规则，其余段落按当前配置组装。
- **一次模型调用**：按当前 Agent 和分支设置确定模型与变体、最大输出 token、系统段落、工具与子 Agent 绑定、图片输入档位和可选的模型组策略，保存为 `ModelRequestSpec`。有环境要求的工具必须指向同一执行环境（Environment）；工作目录来自回合身份，不进入 `SYSTEM` 工具定义。
- **共享 Agent**：模型按 Agent 所有者解析，发起人仍是实际运行者。执行身份只记录 Agent 引用，不把所有者的空间或 CLI 权限交给运行者。
- **同一调用内重试**：沿用已保存的规格。修改 Agent 影响下一次调用的规划，工具派发前仍要复核当前权限。系统指令由 `systemSections` 按键的自然顺序拼接。Builtin 从可见历史决定写 `SYSTEM` 基线、段落与工具增量，或无需写入；上次回复为 `CONTINUE` 时只记录段落变化，不改变工具集合。模型组请求不原样带入私有 `SYSTEM` 历史，当前宿主规则和技能仍按同一执行读取。

### 哪些历史能交给模型

- **跨边界裁剪与容错投影**：组装模型请求前按执行身份过滤私有历史，再由模型协议判断能否回放厂商原生数据。`NATIVE_LAUNCH` 即使没有产生 `TURN_START`，也划断 Builtin 的私有回放；此前对话只能按共享投影使用。若历史中存在未配对的孤立工具调用，仅在内存中合成错误占位结果 `No result provided`，不篡改持久化历史。编辑 diff 也由历史详情纯内存派生。
- **压缩与前缀缓存复用**：命中已完成压缩时，用摘要替换切点之前的旧历史，仅原样回放保留段（Claude 保留段剔除过期思考签名）；当前模型放不下摘要请求时，只能尝试当前路径最近一条带模型记录的助手消息所用的同所有者模型及变体。解析器复核授权、可用性和预算，驱动核对原选择、回退目标和历史记录；只有压缩子分支的自有回合可使用这项回退。Anthropic 压缩分支的首轮请求在逻辑模型、变体、请求时间与 TTL 桶完全一致且未过期时，尝试复用切点前最后一条助手消息的前缀缓存。

## 状态机、两段流式节流与模型组降级

网关按本机容量决定能否启动。满载时按 `Busy.retryAfter` 重新排队；准入抛出异常时按配置延迟重排。两者都不发请求、不消耗尝试次数。明确拒绝则从 `READY` 直接转为 `FAILED`，唤醒分支。

取得名额后，[执行器](../../../server/harness/agent-builtin/src/main/java/fun/fengwk/kkstudio/harness/builtin/processor/ModelExecutionLauncher.java)才调用 `prepare()` 准备媒体。满载或直接释放名额不会下载图片或写入缩放缓存。准备期间可以填充缓存，但不打开 Provider。准备失败释放名额，非法输入按 `INVALID_REQUEST` 拒绝，其他运行时异常按准入失败重排。准备结束还要复核授权和任务归属，成功登记 `RUNNING` 才计次。

- **调用状态**：模型调用经历 `READY`、`RUNNING` 及 4 种终态（`SUCCEEDED` / `FAILED` / `CANCELLED` / `UNKNOWN`）。对外投影时，已有失败重试记录的 `READY` 显示为 `WAITING_RETRY`，`UNKNOWN` 显示为 `BLOCKED`。每次发起真实上游 HTTP 请求前，必须在短事务内先递增尝试次数并登记 `DRIVER` 退出账本，再进入事务外网络调用。
- **两段流式节流（兼顾实时体验与数据库压力）**：
  - **实时增量推送（可丢弃）**：每 **50 ms**、累计 **256** 条事件或 **64 KiB** UTF-8 文本触发一次内存推送。单个事件超过字节阈值时独占一批，不拆分事件；
  - **持久化检查点（保存部分输出）**：每 **1500 ms** 落库一次流式检查点（也可按需请求，只有本机仍在执行且调用 ID 和尝试序号均匹配时才受理），流式推送、检查点与终态提交共享单锁串行推进并校验任务租约，避免乱序写回。

### 失败后重试还是换成员

- 网关明确返回结果未知（`UNKNOWN`）时直接终结，不重试也不切成员。正常写入历史时记助手错误，以 `TURN_FAILED` 关闭回合。不要与下文仍在 `RUNNING` 的租约移交混淆。
- `CANCELLED` 直接终止，`CONTEXT_LIMIT` 交给运行时判断能否自动压缩，不进入普通重试；
- 普通重试只排除三种否决：上游标记 `retryable:false`、`CONTEXT_LIMIT` 与 `CANCELLED`。带 HTTP 状态的其余失败只由当前生效的重试状态码名单决定（实时读取策略，按冻结的服务商身份取 Provider 名单覆盖系统名单；系统默认 `[408,429,500,502,503,504]`，不含 401/402/403/413，这些状态默认不走普通重试）。无 HTTP 状态的失败只有 `TRANSIENT` 与 `INVALID_RESPONSE` 可进入普通重试预算。单模型与模型组成员共用同一判定；
- 对确定的失败，除取消和上下文超限外，命中降级状态码（HTTP 400–599）时优先切换成员，不等普通重试耗尽。其余错误在重试耗尽或不可重试时切换。派发时从当前成员起顺序跳过冷却中的成员，若剩余成员都在冷却，直接报 `NO_AVAILABLE_MODEL`，不消耗普通重试预算；
- 可重试错误取响应 `Retry-After`（解析上限 1 小时）与退避策略中的较大延迟，并受重试策略 `maxDelay` 封顶；模型组在获取 Harness 锁前先锁定目录成员。按组、成员和变体记录冷却，另存适用的组版本。冷却与调用失败或切换在**同一数据库事务**内提交，防止后续请求反复命中故障成员。

### 调用中途失去租约

如果 Server 发出请求后失联，或停机时移交了仍在运行的调用，接手 `RUNNING` 任务的节点无法从检查点判断上游是否完成。旧尝试已计入预算；允许重试时记录失败和部分输出，退回 `READY`，延迟发起新尝试。旧文本和工具调用只用于审计，不拼入新回复。将失败尝试关联到历史记录时，模型和请求时刻（包括是否缺失）必须与该次尝试一致。预算耗尽则以 `FAILED` 结束并唤醒分支。模型组只消耗当前成员的预算，不因租约过期切换成员或设置冷却。

## 响应校验、工具批规划与验证入口

驱动先校验整条响应。工具调用 ID 重复、响应含 NUL 或 `FILTERED` 响应携带工具调用时，拒绝整条响应，不执行其中的工具。通过校验后再看模型停止原因：

| 停止原因 | 如何处理 |
| --- | --- |
| `COMPLETE` | 无工具则完成。有工具则逐项规划：合法调用置 `READY`，参数错误或未知工具分别返回 `INVALID_TOOL_ARGUMENTS`、`UNKNOWN_TOOL`。摘要压缩分支的调用一律返回 `COMPACTION_TOOL_DISABLED` |
| `LENGTH` | 无工具则以 `OUTPUT_TRUNCATED` 失败；有工具则全部返回 `MODEL_OUTPUT_TRUNCATED`，不执行可能不完整的指令 |
| `FILTERED` | 以 `CONTENT_FILTERED` 失败 |
| `CONTINUE` | 无工具调用或诊断，以 `continueModel=true` 闭合，安排续写 |

**原子落库与清理**：先追加失败尝试记录与终态历史节点，再删除调用运行行（无工具调用时立即删除，含工具调用时保留至整个工具批结算后删除）。

### 按阶段定位回归

[源码](../../../server/harness/agent-builtin/src/main/java/fun/fengwk/kkstudio/harness/builtin)和[测试](../../../server/harness/agent-builtin/src/test/java/fun/fengwk/kkstudio/harness/builtin)都从 `harness.builtin` 包进入。Maven `verify` 阶段按[模块配置](../../../server/harness/agent-builtin/pom.xml)列出的类逐一检查 JaCoCo 行覆盖率，每类须 ≥ **90%**。

| 问题 | 实现 | 定向测试 |
| --- | --- | --- |
| 提示或历史不符合预期 | `driver.BuiltinAgentDriver`、`driver.BuiltinSystemContext` | `driver.BuiltinAgentDriverContractTest`、`model.ModelRequestMaterializerTest` |
| 流式输出或重试不符合预期 | `processor.ModelExecutionLauncher`、`processor.ModelTerminalCommitter` | `processor` 包的 `ModelProcessorStreamTest`、`ModelProcessorTerminalTest`、`ModelProcessorGroupTest` |
| 收到回复却没有执行工具 | `processor.ModelResponsePlanner`、`processor.ModelOutcomeAppender` | 同包 `ModelResponsePlannerTest`、`ModelOutcomeAppenderTest` |

## 参考文档

- [内置工具与异步委派](builtin-tools.md)：Builtin Agent 内置工具的权限、窗口分页、审批预览与失败输出格式

---

上级：[Harness](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
