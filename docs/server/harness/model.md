# Harness Model

[Harness Model](../../../server/harness/model/pom.xml) 负责一次模型请求的编码、发送、流式解析和用量核对。它不保存对话历史。调用方即使已经看到部分文字，也要等完整响应和用量校验通过，才能把本次调用记为成功。

```mermaid
---
title: 模型调用
---
flowchart TD
  Enc["协议编码与限额检查"] --> HTTP["JDK HTTP SSE 传输<br>总超时 30m · 闲置 120s<br>禁止重定向"]
  HTTP --> SSE["增量 SSE 解析与事件桥接"]
  SSE --> Acc["流式累加与 Usage 完整性校验"]
  Acc -- "成功" --> Done["返回完整响应与原生回放块"]
  HTTP & Acc -- "失败" --> Err["错误分类与响应头脱敏"]
```

## 模块分工与传输安全

[协议实现](../../../server/harness/model/src/main/java/fun/fengwk/kkstudio/harness/model)直接使用 JDK HTTP 客户端，按服务端发送事件（SSE）读取增量。OpenAI、Anthropic 和 Google Gemini 的协议共用传输限额、错误分类和计价规则。模块依赖 Common、Jackson 3 与 SLF4J，不需要厂商 SDK。

- **传输安全与超时看门狗**：强制禁用 HTTP 自动重定向（防止 SSRF 绕过），由单一自重排看门狗监控总超时（**30 分钟**）与流式闲置超时（**120 秒**）。收到响应体及读取到数据时更新闲置计时，不延长总时限。
- **SSE 体积硬上限**：单行与单事件 ≤ **1 MiB**，成功响应流累计 ≤ **128 MiB**，错误响应体 ≤ **64 KiB**；传输错误归类为 `IO`、`OUTBOUND_PROXY_CONFLICT`（系统代理与直连出站策略冲突，请求未发出、不自动重试）、`TIMEOUT`、`INVALID_RESPONSE`、`HTTP_STATUS`、`CANCELLED`。
- **模型列表发现**：上游模型拉取为非 SSE 单页请求，响应上限 **4 MiB**，自动去重排序。凭据不能构成合法请求头时拒绝构造请求，只报告无效凭据头，不回显其值。
- **图片输入档位（`ImageInputTier`）**：定义三种图片缩放档位——`720P`（长宽拟合 `1280 × 720`）、`1080P`（`1920 × 1080`）与 `ORIGINAL`（保留原字节），供系统设置、存储派生视图与宿主能力统一复用。准备模型输入时，前两档只对显示尺寸超出目标框的图片缩小并重新编码。框内图片保留原字节，包括 EXIF 元数据。
- **厂商扩展选项与推理档位**：扩展选项限制 ≤ **64 KiB** 严格 JSON 对象（拒绝重复键与尾随内容，数字以 `BigDecimal` 原样保留）；`reasoningEffort` 保留大小写且 ≤ **64** 字符，精确小写 `"off"` 表示显式关闭，`null` 使用协议默认。

## 两层请求体与媒体限额

所有模型请求在发包前先过统一应用上限，再按官方端点追加厂商预设上限（自定义中转或代理跳过官方预设）：

| 层级 / 预设 | 匹配条件 | 硬上限 |
| --- | --- | --- |
| **统一请求体守卫** | 全部请求 | 请求体 ≤ **192 MiB**（超限返回 `INVALID_REQUEST`） |
| **`CLAUDE_DIRECT`** | `api.anthropic.com` | 请求体 ≤ `128,000,000 B`；单图 Base64 ≤ **10 MB**；≤ **100** 图 |
| **`OPENAI_OFFICIAL`** | `api.openai.com` | 图总载荷 ≤ **512 MB**、≤ **1500** 图；单文档 < **50 MB**、总文档 ≤ **50 MB** |
| **`GEMINI_INLINE`** | `generativelanguage.googleapis.com` | 请求体 ≤ `20,000,000 B` |

## 4 种流式协议对比与原生回放

[`ProviderType`](../../../server/harness/model/src/main/java/fun/fengwk/kkstudio/harness/model/provider/ProviderType.java) 声明全仓支持的 4 种协议：

| 协议 | 用户 / 工具支持媒体 | 提示缓存档位 | 协议专属约束 |
| --- | --- | --- | --- |
| `OPENAI` | 用户 `IMAGE`/`AUDIO`/`DOC`；工具无 | `NONE` / `SHORT` / `LONG` | 自动开启 `stream_options.include_usage = true` |
| `OPENAI_RESPONSES` | 用户与工具均 `IMAGE`/`DOC` | `NONE` / `SHORT` / `LONG` | 强制 `max_output_tokens >= 16`；工具参数归一化 `strict: true` |
| `ANTHROPIC` | 用户与工具均 `IMAGE`/`DOC` | `NONE` / `SHORT` / `LONG` | 固定 `anthropic-version: 2023-06-01`；按需启用 `inline-tools-2026-09-15`（占位工具 `__kk_deferred_placeholder__`）与思考/输出控制特性 |
| `GOOGLE` | 用户全四类；工具内联 `jpeg`/`png`/`webp`/`pdf` | 仅 `NONE`（隐式） | proto3 缺省标量按 `0` 解释；整份 `usageMetadata` 缺失判 `INVALID_RESPONSE` |

- **历史回放**：响应保留推理签名和厂商原生数据块。只有 Provider、协议和实际发给上游的模型标识都与原调用一致时，才可回放兼容的原生块；不匹配时使用通用消息内容。目录中的 Provider 和模型记录 ID 采用数字身份，与厂商的模型标识、响应 ID 和工具调用 ID 分开；后者不按数字 ID 解析。
- **顺序与裁剪**：按原位置替换历史工具调用，保留其与文本块的交错顺序。OpenAI Chat 流的工具 `type` 为标量，参数按片拼接；OpenAI Responses 优先显示非空 reasoning summary，否则使用 `reasoning_text`，不拼接两者。Anthropic 先按压缩边界裁剪有效历史，再从保留消息决定历史 effort 和内联工具变更所需的协议特性。
- **响应结束原因与用量**：所有厂商停机原因归一为 `COMPLETE`、`LENGTH`、`FILTERED`、`CONTINUE` 四值；完整 `ModelUsage` 是调用成功的硬前提，缺失即失败（`INVALID_RESPONSE`）。
- **只读输出与不透明数据**：四种协议共用流桥在交付前把正文、思考、工具调用 ID/名称、诊断 ID/名称/消息以及 `requestId`、`serviceTier` 中的 U+0000 替换为 U+FFFD；工具调用 `argumentsJson`、诊断 `partialArguments` 与厂商不透明数据（含 `nativeFields`）保持原值用于回放。响应落库前对编码后的响应 JSON 树统一检查；若仍含实际 U+0000（包括不透明数据或未完成的参数），校验按 `INVALID_RESPONSE` 拒绝并带出字段路径，不写库也不替换不透明数据。Provider 失败转换为调用错误时，错误消息中的 U+0000 替换为 U+FFFD。

## Provider 错误分类与脱敏边界

- **错误分类优先级**：四种协议共用一条规则——认证、计费、上下文超限与请求体超限等专用语义优先；其后 HTTP 429 与 5xx 一律归为临时失败（`TRANSIENT`），再看协议原生错误信号与 HTTP 状态回退。
- **严格脱敏交付**：调用失败时只向前端与上层返回本地固定分类文案、`httpStatus` 与结构化重试元信息（是否可重试、解析上限 1 小时的 `Retry-After`），**绝不泄漏上游原始响应体、内部错误码、`request-id` 或 `cf-ray`**。
- **响应头白名单**：日志与诊断收集仅保留 11 项响应头（`content-type`、`content-length`、`retry-after`、`x-request-id`、`request-id`、`cf-ray` 及 5 项 `x-ratelimit-*`），剔除换行并把敏感词替换为 `[REDACTED]`。

## 用量与计价

- **只存 token、按需现算**：历史记录只持久化原始 token 计数，不把金额写死在历史里；读取视图时按当前模型定价规则（基础费率 + 互斥调节规则 `input_token_range` / `time_multiplier` / `service_tier_multiplier` + 按 UTC 日期生效的历史调价 `changes`）实时算出精确 `BigDecimal` 费用。
- **缺数据不补零**：任意参与计算的费率或 token 字段缺失时返回 `null`，绝不静默显示 `$0`。

## 参考文档

- [Common](../common.md)：领域错误模型、严格 JSON 编解码与统一输入 Schema

---

上级：[Harness](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
