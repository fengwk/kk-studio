# Harness Model

已经收到文字，为什么调用仍可能失败？[Harness Model](../../../server/harness/model/pom.xml) 按服务端发送事件（SSE）交付增量，但只有协议终态和用量都合法，才能通过 `onComplete` 交付完整结果。它不保存对话历史。

```mermaid
---
title: 模型调用
---
flowchart TD
  A["投影历史与工具"] --> B["编码请求并检查限额"]
  B --> C["发送请求并解析事件"]
  C --> D["交付增量并累积响应"]
  D --> E{"终态与用量合法？"}
  E -- 是 --> F["交付完整响应与回放块"]
  E -- 否 --> G["报告无效响应"]
```

内置 Agent 的 [ModelRequestMaterializer](../../../server/harness/agent-builtin/src/main/java/fun/fengwk/kkstudio/harness/builtin/model/ModelRequestMaterializer.java) 先选取可见历史，组装系统指令、消息、工具、预算和缓存控制，再由 `ModelProvider.stream` 发起调用。增量供实时展示，不能用已显示的文字代替最终响应。

## 模块分工与传输安全

[协议实现](../../../server/harness/model/src/main/java/fun/fengwk/kkstudio/harness/model)直接使用 JDK HTTP 客户端。OpenAI、Anthropic 和 Google Gemini 共用传输限额、错误分类和计价规则。模块依赖 Common、Jackson 3 与 SLF4J，不需要厂商 SDK。

- **传输安全与超时看门狗**：强制禁用 HTTP 自动重定向（防止 SSRF 绕过），由同一个定时任务监控默认总超时（**30 分钟**）与流式闲置超时（**120 秒**）。收到响应体及读取到数据时更新闲置计时，不延长总时限。
- **SSE 体积硬上限**：单行与单事件 ≤ **1 MiB**，成功响应流累计 ≤ **128 MiB**，错误响应体 ≤ **64 KiB**；传输错误归类为 `IO`、`OUTBOUND_PROXY_CONFLICT`（系统代理与直连出站策略冲突，请求未发出、不自动重试）、`TIMEOUT`、`INVALID_RESPONSE`、`HTTP_STATUS`、`CANCELLED`。
- **模型列表发现**：上游模型拉取为非 SSE 单页请求，响应上限 **4 MiB**，自动去重排序。凭据不能构成合法请求头时拒绝构造请求，只报告无效凭据头，不回显其值。
- **图片输入档位（`ImageInputTier`）**：定义三种图片缩放档位——`720P`（长宽拟合 `1280 × 720`）、`1080P`（`1920 × 1080`）与 `ORIGINAL`（保留原字节），供系统设置、存储派生视图与宿主能力统一复用。准备模型输入时，前两档只对显示尺寸超出目标框的图片缩小并重新编码。框内图片保留原字节，包括 EXIF 元数据。
- **厂商扩展选项与推理档位**：扩展选项限制 ≤ **64 KiB** 严格 JSON 对象（拒绝重复键与尾随内容，数字以 `BigDecimal` 原样保留）；`reasoningEffort` 去除首尾空白后不能为空，保留大小写且 ≤ **64** 字符，精确小写 `"off"` 表示显式关闭，`null` 使用协议默认。

## 两层请求体与媒体限额

输出 token 预算和请求体字节数分别检查。`ProviderRequest.outputTokens` 必须为正，来自冻结请求，不随剩余字节数调整。编码后的 UTF-8 请求体受统一上限约束；[厂商预设](../../../server/harness/model/src/main/java/fun/fengwk/kkstudio/harness/model/provider/RequestLimitsPresets.java)还要求协议与端点主机匹配，其他主机不套用官方预设。

| 层级 / 预设 | 匹配条件 | 硬上限 |
| --- | --- | --- |
| **统一请求体守卫** | 全部请求 | 请求体 ≤ **192 MiB**（超限返回 `INVALID_REQUEST`） |
| **`CLAUDE_DIRECT`** | `api.anthropic.com` | 请求体 ≤ `128,000,000 B`；单图 Base64 ≤ **10 MB**；≤ **100** 图 |
| **`OPENAI_OFFICIAL`** | `api.openai.com` | 图总载荷 ≤ **512 MB**、≤ **1500** 图；单文档 < **50 MB**、总文档 ≤ **50 MB** |
| **`GEMINI_INLINE`** | `generativelanguage.googleapis.com` | 请求体 ≤ `20,000,000 B` |

## 4 种流式协议对比与原生回放

[`ProviderType`](../../../server/harness/model/src/main/java/fun/fengwk/kkstudio/harness/model/provider/ProviderType.java) 声明全仓支持的 4 种协议：

| 协议 | 用户 / 工具支持媒体 | 输出预算字段 |
| --- | --- | --- |
| `OPENAI`（Chat） | 用户图片、音频、文档；工具无 | 官方 o1、o3、o4 系列和显式缓存型号用 `max_completion_tokens`，其余用 `max_tokens` |
| `OPENAI_RESPONSES` | 用户与工具均支持图片、文档 | `max_output_tokens`，小于 16 报 `INVALID_REQUEST`，不自动调高 |
| `ANTHROPIC` | 用户与工具均支持图片、文档 | `max_tokens` |
| `GOOGLE`（Gemini） | 用户图片、音频、文档、视频；工具内联 JPEG、PNG、WebP、PDF | `generationConfig.maxOutputTokens` |

OpenAI Chat 的音频输入只接受可解码且非空的 Base64 数据，不下载远程音频。裸串用块的媒体类型判定 WAV 或 MP3；内联 `data:` URI 用自身的媒体类型，允许媒体参数，方案和 `;base64` 标记不区分大小写。

### 工具声明与历史回放

Responses 将运行时函数工具编码为 `strict: true`。[严格 Schema 转换](../../../server/harness/model/src/main/java/fun/fengwk/kkstudio/harness/model/provider/impl/openai/responses/OpenAiResponsesStrictSchema.java)为对象设置 `additionalProperties: false`，把所有属性列入 `required`。原可选属性若不接受 `null`，用 `anyOf` 包裹原定义和空值分支。即使 `type` 已含 `null`，若 `enum` 排除了它，仍需包裹；必填枚举不因此放宽。转换只处理 Schema 位置，不改写枚举值和默认值。

Anthropic 固定 `anthropic-version: 2023-06-01`，按需启用 `inline-tools-2026-09-15` 与思考、输出控制特性。`__kk_deferred_placeholder__` 是编码器保留的延迟加载占位工具，不可调用。

Anthropic 的初始托管工具和历史中新增的托管工具都要有非空白 `name`，`type` 为 `web_search`、`web_fetch` 或 `code_execution` 加下划线和八位数字。定义的顶层不得设置 `cache_control`。历史中可以先移除再添加同名工具。

- **历史回放**：响应保留推理签名和厂商原生数据块。只有 `providerName`、协议 `providerType` 和实际发给上游的模型标识 `modelId` 都与原调用一致时，才可回放兼容的原生块；不匹配时使用通用消息内容。目录中的 Provider 和模型记录 ID 采用数字身份，与厂商的模型标识、响应 ID 和工具调用 ID 分开；后者不按数字 ID 解析。
- **顺序与裁剪**：按原位置替换历史工具调用，保留其与文本块的交错顺序。OpenAI Chat 流的工具 `type` 为标量，参数按片拼接；OpenAI Responses 优先显示非空 reasoning summary，否则使用 `reasoning_text`，不拼接两者。Anthropic 先按压缩边界裁剪有效历史，再从保留消息决定历史 effort 和内联工具变更所需的协议特性。[历史投影](../../../server/harness/agent-builtin/src/main/java/fun/fengwk/kkstudio/harness/builtin/model/ModelHistoryProjection.java)移除切点与压缩结果之间绑定旧前缀的思考块，跳过因此变空的助手消息；压缩后新产生的思考仍可回放。

### 提示缓存

[缓存能力](../../../server/harness/model/src/main/java/fun/fengwk/kkstudio/harness/model/provider/PromptCacheCapabilities.java)取决于协议、主机和模型标识。有可选档位时默认 `SHORT`；无选项时默认值为 `NONE`，不发送缓存意图。缓存有效期（TTL）未知不等于关闭缓存。

| 路由 | 可选档位及已知有效期 |
| --- | --- |
| OpenAI 官方显式缓存型号（GPT 5.6、6.1、6.2 系列） | `NONE`、`SHORT` 30 分钟；仅 Responses 另有 `LONG` 12 小时 |
| OpenAI 官方其他型号 | `SHORT`；仅[长缓存名单](../../../server/harness/model/src/main/java/fun/fengwk/kkstudio/harness/model/provider/OpenAiBackendCapabilities.java)另有 `LONG` 24 小时 |
| OpenAI 兼容端点 | Responses 仅 `SHORT`；Chat 无可控选项（`UNMANAGED`） |
| Anthropic 官方 | `NONE`、`SHORT` 5 分钟、`LONG` 1 小时 |
| Anthropic 兼容端点 | 除 MiniMax 稳定型号外可选 `NONE`、`SHORT` |
| 所有 Gemini；使用 Anthropic 协议的 MiniMax 稳定型号 | 无选项，由上游管理（`PROVIDER_MANAGED`） |

MiniMax 例外要求主机为 `api.minimaxi.com`、`api.minimax.io` 或 `api.minimax.cn`，型号为 `MiniMax-M2.5` 或 `MiniMax-M3.1-Flash`（忽略大小写）。

- OpenAI 短缓存使用会话键 `prompt_cache_key`，长缓存另发 `prompt_cache_options.ttl="12h"` 或 `prompt_cache_retention="24h"`。官方显式缓存型号的 `NONE` 发送 `prompt_cache_options.mode="explicit"`。
- Anthropic 常规标记最后一个实际工具、最后一个系统块和可缓存的对话尾块，不标记占位工具。有效分支前缀复用只标记指定块。长缓存标记带 `ttl="1h"`。

### 流何时结束

流正常读到末尾却未见终态、缺少必要用量或终态非法按 `INVALID_RESPONSE` 处理。`COMPLETE` 表示正常结束，`LENGTH` 表示截断，`FILTERED` 表示过滤，`CONTINUE` 要求继续生成。后面三种不是传输错误。

| 协议 | 终态条件 | 用量要求 |
| --- | --- | --- |
| Chat | `finish_reason` 为 `stop` / `tool_calls`、`length` 或 `content_filter`，还须收到 `[DONE]`。候选项结束后不能追加语义增量，仍可补用量 | 请求自动启用 `stream_options.include_usage`；须有 `prompt_tokens` 和 `completion_tokens` |
| Responses | `response.completed` 或 `response.incomplete`；后者仅 `content_filter` 映射过滤，其余映射截断。终态后拒绝已知语义事件，`[DONE]` 不能替代终态 | `usage` 快照须有 `input_tokens` 和 `output_tokens`，后一次快照整体替换前一次 |
| Anthropic | 从 `message_start` 到 `message_stop`，内容块须结束且有合法 `stop_reason`；`pause_turn` / `compaction` 映射继续 | 可分次取得 `input_tokens` 和 `output_tokens` |
| Gemini | 需要有效 `finishReason`；仅提示被阻止且无内容部件时可缺省并判过滤。终态后不能再发内容或结束原因 | 必须有 `usageMetadata`，其中 proto3 缺省标量按 0 解释 |

### Responses 的显示与回放

[流累加器](../../../server/harness/model/src/main/java/fun/fengwk/kkstudio/harness/model/provider/impl/openai/responses/OpenAiResponsesStreamAccumulator.java)遇到 `response.failed`、`response.error` 或 `error` 时走错误分类，不交付完成结果。处理完成、截断或过滤时，区分终态省略 `output` 与显式空数组：

1. 显式数组取代草稿，`[]` 清空正文、思考与工具。省略数组时保留流式结果；正文缓冲为空才按顺序从**全部**消息补齐正文和拒答，不重复追加已收到的文字。
2. 有可见推理时以最终内容替换草稿。若所有推理项都没有可见文本，且有推理项或终态省略 `output`，保留非空白流式思考。没有原生思考块时将它单独放在最前，不写回原生项。
3. `COMPLETE` 的函数调用须有调用标识、名称和表示 JSON 对象的参数字符串；缺失或畸形则失败。`LENGTH` 的截断调用只作诊断，`FILTERED` 不交付工具调用。只有正常或截断且无诊断时才尝试冻结原生回放。

空占位指 `reasoning` 项仅含 `type`、`id`、`status`、`summary` 范围内的字段，摘要没有非空白文本。**全部是占位**时不冻结原生块，下一轮按通用内容编码。**占位与消息等其他项混合**时保留原生顺序和空摘要；另存的流式思考不参与同协议原生回放。有额外原生字段的空摘要项不是占位，原生 JSON 小数保留精度。

### 响应持久化边界

四种协议共用[流事件桥](../../../server/harness/model/src/main/java/fun/fengwk/kkstudio/harness/model/provider/impl/ProviderStreamBridge.java)，在交付前把正文、思考、工具调用 ID/名称、诊断 ID/名称/消息以及 `requestId`、`serviceTier` 中的 U+0000 替换为 U+FFFD；工具调用 `argumentsJson`、诊断 `partialArguments` 与厂商不透明数据（含 `nativeFields`）保持原值用于回放。

响应落库前对编码后的响应 JSON 树统一检查；若仍含实际 U+0000（包括不透明数据或未完成的参数），校验按 `INVALID_RESPONSE` 拒绝并带出字段路径，不写库也不替换不透明数据。Provider 失败转换为调用错误时，错误消息中的 U+0000 替换为 U+FFFD。

## Provider 错误分类与脱敏边界

- **错误分类优先级**：四种协议共用一条规则——依次检查认证（含 401、403）、计费（含 402）、上下文超限与请求体超限（含 413）；其后 HTTP 429 与 5xx 一律归为临时失败（`TRANSIENT`），再看协议原生错误信号与 HTTP 状态回退。
- **严格脱敏交付**：调用失败时只向前端与上层返回本地固定分类文案、`httpStatus` 与结构化重试元信息（是否可重试、解析上限 1 小时的 `Retry-After`），**绝不泄漏上游原始响应体、内部错误码、`request-id` 或 `cf-ray`**。
- **响应头白名单**：日志与诊断收集仅保留 11 项响应头（`content-type`、`content-length`、`retry-after`、`x-request-id`、`request-id`、`cf-ray` 及 `x-ratelimit-` 前缀的 `limit`、`remaining`、`reset`、`reset-requests`、`reset-tokens`）。头名命中敏感词时整项值替换为 `[REDACTED]`，其他值去除回车、换行及首尾空白。

## 用量与计价

历史保存用量而非金额。[ModelUsage](../../../server/harness/model/src/main/java/fun/fengwk/kkstudio/harness/model/ModelUsage.java) 的计数均非负，未报告的 `providerTotalTokens` 和 `reasoningTokens` 为 `null`，不是零。

- 上下文输入总量 = 未缓存输入 `inputTokens` + 缓存读 + 缓存写。按 TTL 拆分的缓存写入以正秒数为键，非空时合计必须等于写入总量。
- `outputTokens` 已含推理，推理数不得大于输出总量。例如输出 100、推理 30，独立计价时普通输出只收 70。

[视图查询](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/thread/query/UsageCostProjectionService.java)调用 [ModelCost](../../../server/harness/model/src/main/java/fun/fengwk/kkstudio/harness/model/ModelCost.java)，按每百万 token 的美元费率用 `BigDecimal` 计算：

1. 按请求时间的 UTC 日期从 `changes` 选生效计划，未到变更日期用基础计划。`input_token_range` 按上下文输入总量匹配左闭右开区间，覆盖指定费率。
2. 再应用 `time_multiplier`（指定时区、左闭右开、不跨午夜）和 `service_tier_multiplier`。同组规则互斥，不同组可叠加。需要时间或服务档位却缺失时，费用为 `null`。
3. 缓存写入优先用对应 TTL 费率，否则用通用写费率；非零写入无适用费率则金额未知。推理数未知且独立推理与普通输出不同价、输出非零时也返回 `null`。同价或输出为零时仍可合并到输出费用。

## 回归入口

- [Responses 回放](../../../server/harness/model/src/test/java/fun/fengwk/kkstudio/harness/model/provider/impl/openai/responses/OpenAiResponsesLosslessItemReplayTest.java)、[流终态](../../../server/harness/model/src/test/java/fun/fengwk/kkstudio/harness/model/provider/impl/openai/responses/OpenAiResponsesStreamAccumulatorTest.java)、[请求编码](../../../server/harness/model/src/test/java/fun/fengwk/kkstudio/harness/model/provider/impl/openai/responses/OpenAiResponsesRequestEncoderTest.java)：分别核对混合占位、终态覆盖与多消息补齐、可选枚举和输出下限。
- [协议测试目录](../../../server/harness/model/src/test/java/fun/fengwk/kkstudio/harness/model/provider/impl)：各协议的 `PrecisionRegressionTest` 系列验证小数精度；`ProviderRequestLimitTest` 校验请求限额。
- [缓存能力](../../../server/harness/model/src/test/java/fun/fengwk/kkstudio/harness/model/provider/PromptCacheCapabilitiesTest.java)与[定价](../../../server/harness/model/src/test/java/fun/fengwk/kkstudio/harness/model/ModelPricingResolverTest.java)：分别核对可选档位和费率计算。

## 参考文档

- [Common](../common.md)：领域错误模型、严格 JSON 编解码与统一输入 Schema

---

上级：[Harness](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
