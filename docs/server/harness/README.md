# Harness

Harness 是 KK Studio 的持久化 Agent 执行内核，位于 [`server/harness`](../../../server/harness/pom.xml) 下的 5 个纯 Java 子模块。内核完全不含 SQL、Spring 或 HTTP 依赖，将对话历史、线程调度、工具执行、模型协议与环境能力抽象为可崩溃恢复的状态机与纯 SPI；持久化适配、任务分发与接口接入由上层平台负责。

```mermaid
---
title: Harness 模块分层
---
block-beta
  columns 1

  block:drivers["执行驱动层"]
    columns 2
    Builtin["agent-builtin"]:::info
    Local["agent-local"]:::info
  end

  RT["harness-runtime"]

  block:ports["外部协议契约"]
    columns 2
    Model["harness-model"]
    Env["harness-environment"]
  end

  Common["common"]:::ok

  drivers --> RT
  RT --> ports
  ports --> Common
```

## 逐层职责

Harness 内部严格按「执行驱动层 → 运行时内核层 → 外部协议契约层 → `common`」单向向下依赖：

### 执行驱动层

隔离第一方内置模型驱动与宿主机原生 Agent 驱动，向上提供统一的 `AgentDriver` 接口：

- **Builtin Agent**（[`server/harness/agent-builtin`](../../../server/harness/agent-builtin/pom.xml) · [设计](builtin-agent.md)）：第一方内置驱动（`id = "builtin"`），驱动模型流式调用、检查点落盘、模型组重试降级与响应物化。
- **Local Agent**（[`server/harness/agent-local`](../../../server/harness/agent-local/pom.xml) · [设计](local-agent.md)）：原生 CLI 驱动（`id = "local"`），经执行日志幂等对账托管 Environment 上的原生 Agent，支持忙时 Steer、问答与原生压缩。

### 运行时内核层

- **Harness Runtime**（[`server/harness/runtime`](../../../server/harness/runtime/pom.xml) · [设计](runtime.md)）：不可变 Entry 历史树、Thread 与 Tool 状态机、Work 抽象 SPI、退出证据账本、上下文压缩、父子线程 Join 委派与 `AgentDriver` SPI。
- **内置工具规格**（[规格](builtin-tools.md)）：定义 Builtin Agent 的 12 项内置工具（文件读写检索、命令与 LSP、子任务委派、问卷与压缩）的路径权限、预算与失败三段式输出格式。

### 外部协议接口层

- **Harness Model**（[`server/harness/model`](../../../server/harness/model/pom.xml) · [规格](model.md)）：无状态多协议模型适配（OpenAI / Anthropic / Gemini）、SSE 传输安全限制、块级回放与计价。
- **Harness Environment**（[`server/harness/environment`](../../../server/harness/environment/pom.xml) · [规格](environment.md)）：Environment 原子能力目录、JSON Schema 唯一来源、传输窄端口与会话限额。

## 核心架构原则

1. **纯内核与存储解耦**：内核仅通过 `HarnessStore`、`WorkStore` 与 `AgentDriver` SPI 推进状态转换，不耦合具体数据库实现，通用内核存储绝不引用具体 Driver 的私有结构。
2. **不可变历史树与分支原语**：所有对话记录按不可变树（`Session` / `Entry`）追加，天然支持多分支（`Branch`）与跨会话复制（`Fork`），不覆盖既有历史节点。
3. **退出账本与幂等恢复**：所有外部模型调用、远端工具与 Local 回合均以显式退出证据与代次标识防重放；节点崩溃或断线后从持久化状态准确恢复，结果不明时绝不隐式重试。
4. **双 Driver 统一语义**：Builtin Agent 与 Local Agent 共享同一套 `Session` / `Thread` / 命令邮箱 / 停止与压缩抽象，上层产品无需区分驱动差异。

---

上级：[Server](../README.md) · [系统设计](../../system-design.md)
