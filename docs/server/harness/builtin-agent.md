# Builtin Agent Driver

当 Agent 由 Server 直接调用云端大模型并驱动内置工具循环时，由 [`harness-agent-builtin`](../../../server/harness/agent-builtin/pom.xml) 负责驱动（驱动标识 `id = "builtin"`，支持 `fork` 与空闲摘要压缩 `IDLE_SUMMARY`）。它同样是纯 Java 模块，不依赖 Spring、数据库或 HTTP，专注三件事：**冻结请求与重建上下文**、**流式节流与崩溃检查点**、**模型组重试降级与响应物化**。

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

- **准入瞬间冻结规格**：回合接受时即冻结上游协议类型、模型与变体、最大输出 token、系统提示词、工具与子代理绑定（带环境的工具必须指向同一 `Environment`）、图片输入档位以及可选的模型组策略，确保运行期间配置修改不污染在途请求。
- **跨边界裁剪与容错投影**：组装模型请求前先裁剪跨用户/跨 Agent/跨 Provider 边界的不可见内容。若历史中存在未配对的孤立工具调用，仅在内存中合成错误占位结果 `No result provided`，不篡改持久化历史。编辑 diff 也由历史详情纯内存派生。
- **压缩与前缀缓存复用**：命中已完成压缩时，用摘要替换切点之前的旧历史，仅原样回放保留段（Claude 保留段剔除过期思考签名）；Anthropic 压缩分支的首轮请求在逻辑模型、变体、请求时间与 TTL 桶完全一致且未过期时，尝试复用切点前最后一条助手消息的前缀缓存。

## 状态机、两段流式节流与模型组降级

- **6 态生命周期与先记账后发请求**：模型调用经历 `READY`、`RUNNING` 及 4 种终态（`SUCCEEDED` / `FAILED` / `CANCELLED` / `UNKNOWN`）。对外投影时，已有失败重试记录的 `READY` 显示为 `WAITING_RETRY`，`UNKNOWN` 显示为 `BLOCKED`。每次发起真实上游 HTTP 请求前，必须在短事务内先递增尝试次数并登记 `DRIVER` 退出账本，再进入事务外网络调用。
- **两段流式节流（兼顾实时体验与数据库压力）**：
  - **实时增量推送（可丢弃）**：每 **50 ms**、累计 **256** 条事件或 **64 KiB** UTF-8 文本触发一次内存推送，让前端低延迟展示打字效果；
  - **持久化检查点（防断线丢失）**：每 **1500 ms** 落库一次流式检查点（也支持按需立刻追帧），流式推送、检查点与终态提交共享单锁串行推进并校验任务租约，避免乱序写回。
- **重试退避与模型组自动降级**：
  - `CANCELLED` 直接终止，`CONTEXT_LIMIT` 触发自动压缩重试；
  - 命中配置的降级状态码（HTTP 400–599）、普通重试耗尽或不可重试错误时，自动按顺序切换模型组下一个冻结成员；
  - 可重试错误取响应 `Retry-After`（解析上限 1 小时）与退避策略中的较大延迟，并受重试策略 `maxDelay` 封顶；组冷却在进入 Harness 锁序前锁定目录成员，按 `(组名, 组版本, 成员, 变体)` 与模型调用失败或切换在**同一数据库物理事务**内提交，防止故障成员反复拖慢请求。

## 响应校验、工具批规划与验证入口

- **确定性工具批规划**：模型返回完成后先校验协议不变量，再生成待执行工具批——合法调用置 `READY`；参数不合规、调用未知工具或因长度截断直接生成对应失败态（`INVALID_TOOL_ARGUMENTS` / `UNKNOWN_TOOL` / `MODEL_OUTPUT_TRUNCATED`），明确反馈给下一轮模型推理。
- **原子落库与清理**：先追加失败尝试记录与终态历史节点，再删除调用运行行（无工具调用时立即删除，含工具调用时保留至整个工具批结算后删除）。
- **测试入口**：单元测试位于 [`server/harness/agent-builtin/src/test`](../../../server/harness/agent-builtin/src/test)，核心状态机、流式节流与模型组降级路径受模块 JaCoCo ≥ **90%** 行覆盖率门禁约束。

## 参考文档

- [Harness Model](model.md)：无状态多协议模型适配（OpenAI / Anthropic / Gemini）、SSE 守卫与按次计价
- [内置工具与异步委派](builtin-tools.md)：Builtin Agent 内置工具的权限、窗口分页、审批预览与失败输出格式

---

上级：[Harness](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
