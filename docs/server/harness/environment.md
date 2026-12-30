# Harness Environment

执行环境失联时，命令可能已经改过文件。调用方必须区分**首次发起**和**重新接回**：[Harness Environment](../../../server/harness/environment/pom.xml) 用 `invoke` 发起调用，用 `attach` 查询已接受的调用。它只依赖 Common，具体连接和跨节点转发由平台处理。

```mermaid
---
title: 宿主调用
config:
  sequence:
    mirrorActors: false
---
sequenceDiagram
  participant Caller as Harness / Platform
  participant Server as DaemonServer
  participant Lease as 租约存储
  participant Daemon as Env Daemon

  Daemon->>Server: Noise IK + REGISTER(protocolVersion: 2)
  Server->>Lease: 申请连接租约
  Server-->>Daemon: AUTH_ACK(RegisterAck)
  Daemon->>Server: OPEN(control)
  Server->>Daemon: ENVIRONMENT_CONFIG
  Daemon->>Server: READY
  Server->>Lease: 标记 READY
  Server->>Daemon: OPEN(capabilities) + 能力协商

  Caller->>Server: invoke(请求)
  Server->>Daemon: INVOKE
  alt 正常执行
    Daemon-->>Server: STARTED → PROGRESS* → 终态
    Daemon-->>Server: EXECUTION_EXITED
  else 失联后原实例重连
    Server->>Daemon: RECOVER / CANCEL
    Daemon-->>Server: 报告已有状态或结果
  else 结果不明且实例已更换
    Server-->>Caller: SendUncertain（禁止重放）
  end
```

## 11 项原子能力与协议级能力

- **标识与 Schema 唯一源**：`EnvironmentId` 包装正 `Long`，文本为规范正十进制字符串，Daemon 协议使用 `int64`。`RegisterAck.deployment_id` 是平台用于隔离不同部署同号实体的 UUID，不是环境 ID、凭据或路由代次，也不进入 Harness 执行身份。能力 ID 匹配 `[a-z0-9]+(?:[.-][a-z0-9]+)*`（≤ 128 字符）。全部 11 项原子能力的入参 Schema 与 `agent.context.output.json` 存放于 [`schemas/`](../../../server/harness/environment/src/main/resources/fun/fengwk/kkstudio/harness/environment/capability/schemas)，入参 Schema 由自动化脚本同步到 Go Daemon。

| 类别 | 能力 ID | 默认超时 | 可见性与核心约束 |
| --- | --- | --- | --- |
| 文件读写 | `fs.read`、`fs.write`、`fs.edit` | `1m` | 公开；`fs.read` 按档位缩放图片（源上限 **32 MiB** / **4000 万**像素） |
| 审批预览 | `fs.edit.preview`、`fs.write.preview` | `1m` | 内部；只读生成真实 diff 与原文件 SHA-256 |
| 目录检索 | `fs.grep`、`fs.find-files` | `15s` | 公开；Daemon Go 原生实现并遵守 `.gitignore` |
| 进程执行 | `process.exec` | `2m`（后台 `30m`） | 公开；执行超时上限 **86 400 秒**，唯一接受 `workdir` 与可选执行身份（用于注入 `kk-cli` IPC） |
| 宿主信息 | `agent.context`、`host.directories` | `15s` | 内部；`agent.context` ≤ 128 个选中技能、另可读取 ≤ 128 个项目技能、单规则 ≤ 32 KiB、总详情 ≤ 1 MiB；`host.directories` 每页 ≤ 64 项 |
| 托管目录 | `host.workspace` | `25s` | 内部；限定 READY 实例，使用 Session 与公开 Thread 定位，不接受任意宿主机目录 |

- **协议级能力注册**：[`server/platform/daemon-server/src/main/protocol`](../../../server/platform/daemon-server/src/main/protocol) 通过 `capability-versions.json` 与 9 个 `.proto` 文件统一注册 6 项协议级能力：`exec`、`file`、`ide`（校验 `codeServerVersion`）、`local-agent`、`lsp` 与 `mcp`，协商版本以该清单为准。`lsp` 用于协商启用状态和下发配置，不属于 `invoke` 的原子能力目录；定义查询、符号搜索和 Java 反编译由活跃执行中的 `kk-cli lsp` 在本机 Daemon 处理。`fs.read` 仍返回 LSP 支持标识。

## 调用恢复与重放限制

[能力传输接口](../../../server/harness/environment/src/main/java/fun/fengwk/kkstudio/harness/environment/capability/EnvironmentCapabilityTransport.java)只负责发送和转交事件。调用方保存执行状态，并根据是否已发送选择操作：

- **`invoke(...)`**：发起新能力调用，携带 `invocationId`、能力名、参数 JSON、远端超时、可选冻结执行身份（仅 `process.exec`，包含数字 `executionId`、`controlId` 和授权 `cwd`，不替换工具 `workdir`）、`fs.edit` / `fs.write` 可用的文件前置条件 `expectedFile`（`fs.edit` 必须带 SHA-256）与图片档位（Java 字符串 `"720P"` / `"1080P"` / `"ORIGINAL"`）。
- **`attach(...)`**：用原 `invocationId` 和能力标识恢复监听。要求本节点持有该环境的 `READY` 租约，且原能力仍在协商启用集合内。只发 `RECOVER`，不重发 `INVOKE`。返回 `RECOVER_NOT_FOUND` 时按 `SendUncertain` 处理，不能推断原命令未执行。工具挂接的退出证明按原远端执行记录确认；即使证明早于 `attach` 返回，也不依赖新的本地执行体启动。

| 阶段 | 异常或事件 | 精确语义与禁止行为 |
| --- | --- | --- |
| **发送前确定未执行** | 忙载（Busy）、不可用（Unavailable）或能力未启用（Disabled） | 对端明确未执行，不静默回退 |
| **发送中结果不明** | 发送不确定（`SendUncertain`） | 发包中断线或异实例 Daemon 接管，**严禁自动重放** |
| **执行事件流** | `PROGRESS* → 恰好一次终态`（成功/失败/取消）+ 独立退出确认 `onExitConfirmed` | 业务终态与物理退出证明独立交付 |

**等待期限**从 `invoke` 前开始计算。`request.timeout` 为零表示无界；否则最长等待时间为远端执行预算 `request.timeout` 加上从心跳超时取得的恢复窗口 `terminalDeliveryGrace`。窗口只读取一次，收到进度或重连不会重新计时。

**取消和清理**：`cancel()` 请求远端协作取消。`terminate()` 登记调用已结束的标记（墓碑）并尝试发送远端取消，不等待终态或额外恢复窗口。两者都不能证明副作用已回滚。

## 服务端会话限额与锁序

服务端连接核心位于 [`server/platform/daemon-server/src/main/java/fun/fengwk/kkstudio/platform/daemon`](../../../server/platform/daemon-server/src/main/java/fun/fengwk/kkstudio/platform/daemon)：

- **协议硬限额**：控制消息上限 **16 MiB**，工作目录路径 ≤ **2048** 字符（拒绝 `~/`、`$VAR`、`%VAR%`）。单次能力结果 ≤ **64** 项、`detailsJson` ≤ **1 MiB** UTF-8。单次调用最多 **16** 次直传、墓碑上限 **1024** 条、回调队列上限 **64** 批（超限即关闭连接并将全部在途调用标记为 `SendUncertain`）。
- **单向锁序**：严格按 `gate`（入站与回调入队）→ `stateLock`（连接协议态）→ `inventory`（叶子锁）顺序加锁；票据签发与监听器回调一律在锁外通过互斥排空标记在调用线程内联执行（无额外后台线程），避免持锁回调死锁。
- **多节点复用**：除 `control` 与 `capabilities` 外，同一条加密连接还复用传输 `ide-http` 流、中继隧道与 P2P 授权；请求落在非持有租约节点时，通过 `/ws/cluster` 单跳转发至租约所在节点。

## 参考文档

- [Common](../common.md)：领域错误模型、严格 JSON 编解码与统一输入 Schema

---

上级：[Harness](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
