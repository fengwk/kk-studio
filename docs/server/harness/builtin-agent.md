# Builtin Agent Driver

Builtin Agent 由 Server 调用模型。模型提出 `edit` 时，[Builtin 驱动](../../../server/harness/agent-builtin/pom.xml) 校验回复并准备工具批，Runtime 负责审批和执行。工具结果写入历史后，再发起下一次模型调用。向模型服务发送 HTTP 请求和解析流式响应由 [Harness Model](model.md) 负责。

驱动标识为 `builtin`，支持 Fork，并声明空闲压缩由摘要分支完成（`IDLE_SUMMARY`）。下图描述一次模型调用；它可以包含多次尝试。

```mermaid
---
title: ModelInvocation 状态流转
---
flowchart TD
  Ready["READY（待调用）"] --> Admit{"本机并发槽位准入"}
  Admit -- "满载退避" --> Ready
  Admit -- "获准" --> Run["RUNNING<br>SSE 流式 · 50ms 推送<br>1500ms 存检查点"]
  Run -- "可重试或切模型组成员" --> Ready
  Run -- "完成" --> Ok["SUCCEEDED<br>写历史与工具批"]
  Run -- "终止 / 取消 / 状态不明" --> Fail["FAILED / CANCELLED<br>UNKNOWN"]
```

## 请求冻结与历史上下文投影

源码位于 [`server/harness/agent-builtin/src/main/java/fun/fengwk/kkstudio/harness/builtin`](../../../server/harness/agent-builtin/src/main/java/fun/fengwk/kkstudio/harness/builtin)，通过 `MODEL` 后台任务（无环境亲和、锁 `rank = 1`）推进执行：

- **每次调用按当前 Agent 规划规格**：回合开始时准备宿主规则、技能与协作上下文一次，随排队的用户消息进入 `SYSTEM`；同轮的续写、通知输入和压缩后基线沿用最近的系统段落。技能清单独立于工具绑定，回合内调整工具权限不会移除技能段落。每次模型调用再从当前 Agent 读取模型与变体、最大输出 token、系统段落、工具与子 Agent 绑定（带环境的工具必须指向同一 `Environment`，工作目录来自回合身份且不进入 SYSTEM 工具定义）、图片输入档位以及可选的模型组策略，形成该次调用不可变的 `ModelRequestSpec`；系统指令由保存的 `systemSections` 按自然键顺序推导，不单独存储。模型组请求正文剥离私有 `SYSTEM` 历史，但宿主规则与技能仍按同一执行最近的 `SYSTEM` 段落解析，与单模型一致。运行期间修改 Agent 只影响下一次模型调用；同一调用的重试继续使用已持久化的请求规格。
- **跨边界裁剪与容错投影**：组装模型请求前先裁剪跨用户/跨 Agent/跨 Provider 边界的不可见内容。若历史中存在未配对的孤立工具调用，仅在内存中合成错误占位结果 `No result provided`，不篡改持久化历史。编辑 diff 也由历史详情纯内存派生。
- **压缩与前缀缓存复用**：命中已完成压缩时，用摘要替换切点之前的旧历史，仅原样回放保留段（Claude 保留段剔除过期思考签名）；当前模型放不下摘要请求时，压缩分支回退到当前路径最近一条助手回复记录且仍可用的同所有者模型。Anthropic 压缩分支的首轮请求在逻辑模型、变体、请求时间与 TTL 桶完全一致且未过期时，尝试复用切点前最后一条助手消息的前缀缓存。

## 状态机、两段流式节流与模型组降级

- **6 态生命周期与先记账后发请求**：模型调用经历 `READY`、`RUNNING` 及 4 种终态（`SUCCEEDED` / `FAILED` / `CANCELLED` / `UNKNOWN`）。对外投影时，已有失败重试记录的 `READY` 显示为 `WAITING_RETRY`，`UNKNOWN` 显示为 `BLOCKED`。每次发起真实上游 HTTP 请求前，必须在短事务内先递增尝试次数并登记 `DRIVER` 退出账本，再进入事务外网络调用。
- **两段流式节流（兼顾实时体验与数据库压力）**：
  - **实时增量推送（可丢弃）**：每 **50 ms**、累计 **256** 条事件或 **64 KiB** UTF-8 文本触发一次内存推送，让前端低延迟展示打字效果；
  - **持久化检查点（保存部分输出）**：每 **1500 ms** 落库一次流式检查点（也支持按需立刻追帧），流式推送、检查点与终态提交共享单锁串行推进并校验任务租约，避免乱序写回。
- **重试退避与模型组自动降级**：
  - `CANCELLED` 直接终止，`CONTEXT_LIMIT` 触发自动压缩重试；
  - 普通重试只排除三种否决：上游标记 `retryable:false`、`CONTEXT_LIMIT` 与 `CANCELLED`。带 HTTP 状态的其余失败只由当前生效的重试状态码名单决定（Provider 名单覆盖系统名单；系统默认 `[408,429,500,502,503,504]`，不含 401/402/403/413，这些状态在默认名单下直接失败）。无 HTTP 状态的失败只有 `TRANSIENT` 与 `INVALID_RESPONSE` 可进入普通重试预算。单模型与模型组成员共用同一判定；
  - 命中配置的降级状态码（HTTP 400–599）、普通重试耗尽或不可重试错误时，自动按顺序切换模型组下一个成员；
  - 可重试错误取响应 `Retry-After`（解析上限 1 小时）与退避策略中的较大延迟，并受重试策略 `maxDelay` 封顶；模型组在获取 Harness 锁前先锁定目录成员。按组、成员和变体记录冷却，另存适用的组版本。冷却与调用失败或切换在**同一数据库事务**内提交，防止后续请求反复命中故障成员。

### 调用中途失去租约

如果 Server 发出请求后失联，或停机时移交了仍在运行的调用，接手 `RUNNING` 任务的节点无法从检查点判断上游是否完成。旧尝试已计入预算；允许重试时记录失败和部分输出，退回 `READY`，延迟发起新尝试。旧文本和工具调用只用于审计，不拼入新回复。预算耗尽则以 `FAILED` 结束并唤醒分支。模型组只消耗当前成员的预算，不因租约过期切换成员或设置冷却。

## 响应校验、工具批规划与验证入口

- **确定性工具批规划**：模型返回完成后先校验协议不变量，再生成待执行工具批——合法调用置 `READY`；参数不合规、调用未知工具或因长度截断直接生成对应失败态（`INVALID_TOOL_ARGUMENTS` / `UNKNOWN_TOOL` / `MODEL_OUTPUT_TRUNCATED`），明确反馈给下一轮模型推理。
- **原子落库与清理**：先追加失败尝试记录与终态历史节点，再删除调用运行行（无工具调用时立即删除，含工具调用时保留至整个工具批结算后删除）。
- **测试入口**：单元测试位于 [`server/harness/agent-builtin/src/test`](../../../server/harness/agent-builtin/src/test)，核心状态机、流式节流与模型组降级路径受模块 JaCoCo ≥ **90%** 行覆盖率门禁约束。

## 参考文档

- [内置工具与异步委派](builtin-tools.md)：Builtin Agent 内置工具的权限、窗口分页、审批预览与失败输出格式

---

上级：[Harness](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
