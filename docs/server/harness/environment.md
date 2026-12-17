# Harness Environment

Agent 在远端宿主机读写文件、跑命令或查代码跳转时，Harness 内核不需要关心底层网络是 WebSocket、Noise 加密还是多节点转发。[`harness-environment`](../../../server/harness/environment/pom.xml) 定义了宿主机能力的纯 Java 契约、13 项原子能力 JSON Schema（全仓唯一源）以及仅含 `invoke` / `attach` 两个方法的极窄传输端口，仅依赖 [Common](../common.md)。

```mermaid
---
title: Daemon 建连与能力调用时序
---
sequenceDiagram
  participant Caller as Harness / Platform
  participant Server as DaemonServer
  participant Lease as 租约存储
  participant Daemon as Env Daemon

  Daemon->>Server: Noise IK + REGISTER(v7)
  Server->>Lease: 申请连接租约
  Server-->>Daemon: AUTH_ACK
  Daemon->>Server: OPEN(control)
  Server->>Daemon: ENVIRONMENT_CONFIG
  Daemon->>Server: READY
  Server->>Lease: 标记 READY
  Server->>Daemon: OPEN(capabilities) + 能力协商

  Caller->>Server: invoke(请求)
  Server->>Daemon: INVOKE
  Daemon-->>Server: STARTED → PROGRESS* → 终态
  Daemon-->>Server: EXECUTION_EXITED

  alt 同实例重连
    Server->>Daemon: RECOVER / CANCEL
    Daemon-->>Server: 重放状态或终态 + EXIT
  else 异实例接管
    Server-->>Caller: SendUncertain（严禁重放）
  end
```

## 13 项原子能力与协议级能力

- **标识与 Schema 唯一源**：`EnvironmentId` 为规范小写 UUID；能力 ID 匹配 `[a-z0-9]+(?:[.-][a-z0-9]+)*`（≤ 128 字符）。全部 13 项原子能力的入参 Schema 与 `agent.context.output.json` 存放于 [`schemas/`](../../../server/harness/environment/src/main/resources/fun/fengwk/kkstudio/harness/environment/capability/schemas)，由自动化脚本同步到 Go Daemon。

| 类别 | 能力 ID | 默认超时 | 可见性与核心约束 |
| --- | --- | --- | --- |
| 文件读写 | `fs.read`、`fs.write`、`fs.edit` | `1m` | 公开；`fs.read` 按档位缩放图片（源上限 **32 MiB** / **4000 万**像素） |
| 审批预览 | `fs.edit.preview`、`fs.write.preview` | `1m` | 内部；只读生成真实 diff 与原文件 SHA-256 |
| 目录检索 | `fs.grep`、`fs.find-files` | `15s` | 公开；Daemon Go 原生实现并遵守 `.gitignore` |
| 进程执行 | `process.exec` | `5m` | 公开；唯一接受 `workdir` 与可选执行身份（用于注入 `kk-cli` IPC） |
| 语言服务 | `lsp.goto-definition`、`lsp.workspace-symbols`、`lsp.java-decompile` | `3m` | 公开；由 Daemon 共享 LSP 池执行 |
| 宿主信息 | `agent.context`（v2）、`host.directories` | `15s` | 内部；`agent.context` ≤ 128 技能、单规则 ≤ 32 KiB、总详情 ≤ 1 MiB；`host.directories` 每页 ≤ 64 项 |

- **协议级能力注册**：[`server/platform/daemon-server/src/main/protocol`](../../../server/platform/daemon-server/src/main/protocol) 通过 `capability-versions.json` 与 9 个 `.proto` 文件统一注册 6 项协议级能力：`exec`（v1）、`file`（v1）、`ide`（v1，校验 `codeServerVersion`）、`local-agent`（v2）、`lsp`（v3）与 `mcp`（v3）。

## 传输窄端口与不确定异常语义

传输端口向 Harness Runtime 仅暴露两个入口，把“新发起”与“断线对账”严格隔开：

- **`invoke(...)`**：发起新能力调用，携带 `invocationId`、能力名、参数 JSON、远端超时、可选执行身份（仅 `process.exec`）与图片档位（Java 字符串 `"720P"` / `"1080P"` / `"ORIGINAL"`）。
- **`attach(...)`**：在恢复窗内仅发 `RECOVER` 对账、**绝不重发 `INVOKE`**，且核对目标能力仍在当前协商启用集合内。

| 阶段 | 异常或事件 | 精确语义与禁止行为 |
| --- | --- | --- |
| **发送前确定未执行** | 忙载（Busy）、不可用（Unavailable）或能力未启用（Disabled） | 对端明确未执行，不静默回退 |
| **发送中结果不明** | 发送不确定（`SendUncertain`） | 发包中断线或异实例 Daemon 接管，**严禁自动重放** |
| **执行事件流** | `PROGRESS* → 恰好一次终态`（成功/失败/取消）+ 独立退出确认 `onExitConfirmed` | 业务终态与物理退出证明独立交付 |

**超时合成上界**：单次等待上界等于 `远端执行预算 request.timeout`（`0` 表示无界）加上调用时冻结的 `终态传输恢复窗 terminalDeliveryGrace`（取自心跳超时）；协作取消调用 `cancel()`，强制清理调用 `terminate()` 登记墓碑并发出尽力远端取消。

## 服务端会话限额与锁序

服务端连接核心位于 [`server/platform/daemon-server/src/main/java/fun/fengwk/kkstudio/platform/daemon`](../../../server/platform/daemon-server/src/main/java/fun/fengwk/kkstudio/platform/daemon)：

- **协议硬限额**：控制消息上限 **16 MiB**，工作目录路径 ≤ **2048** 字符（拒绝 `~/`、`$VAR`、`%VAR%`）。单次能力结果 ≤ **64** 项、`detailsJson` ≤ **1 MiB** UTF-8。单次调用最多 **16** 次直传、墓碑上限 **1024** 条、回调队列上限 **64** 批（超限即关闭连接并将全部在途调用标记为 `SendUncertain`）。
- **单向锁序**：严格按 `gate`（入站与回调入队）→ `stateLock`（连接协议态）→ `inventory`（叶子锁）顺序加锁；票据签发与监听器回调一律在锁外通过互斥排空标记在调用线程内联执行（无额外后台线程），避免持锁回调死锁。
- **多节点复用**：除 `control` 与 `capabilities` 外，同一条加密连接还复用传输 `ide-http` 流、中继隧道与 P2P 授权；请求落在非持有租约节点时，通过 `/ws/cluster` 单跳转发至租约所在节点。

## 参考文档

- [Common](../common.md)：领域错误模型、严格 JSON 编解码与统一输入 Schema

---

上级：[Harness](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
