# Harness Environment

执行环境失联时，命令可能已经改过文件。调用方必须区分**首次发起**和**重新接回**：[Harness Environment](../../../server/harness/environment/pom.xml) 用 `invoke` 发起调用，用 `attach` 查询已接受的调用。它只依赖 Common，具体连接和跨节点转发由平台处理。

Daemon 先完成 Noise IK 握手与 `REGISTER`（`protocolVersion = 2`）。Server 取得连接租约后发 `AUTH_ACK`（`RegisterAck`）。Daemon 打开 `control`，接收 `ENVIRONMENT_CONFIG` 后报告 `READY`；Server 标记租约就绪，再打开 `capabilities` 协商能力。连接就绪不等于目标能力已启用。

一次调用已经发出，重连后应该发什么？

```mermaid
---
title: 宿主调用
config:
  sequence:
    mirrorActors: false
---
sequenceDiagram
  participant Caller as 调用方
  participant Server as Server
  participant Daemon as Daemon

  Caller->>Server: invoke(请求)
  Server->>Daemon: INVOKE
  alt 正常执行
    Daemon-->>Server: 开始、进度、终态
    Daemon-->>Server: EXECUTION_EXITED
  else 失联后原实例重连
    Server->>Daemon: RECOVER / CANCEL
    Daemon-->>Server: 报告已有状态或结果
  else 结果不明且实例已更换
    Server-->>Caller: SendUncertain
  end
```

可以恢复的是监听，不是命令。业务终态与 `EXECUTION_EXITED`（物理退出）是两个独立事实，不能用前者替代后者。

## 11 项原子能力与协议级能力

### 如何选择调用入口

模型可见的工具与平台内部操作都使用[原子能力目录](../../../server/harness/environment/src/main/java/fun/fengwk/kkstudio/harness/environment/capability/EnvironmentCapabilityCatalog.java)。例如执行一条命令用 `process.exec`；启动原生 Agent 用独立的 `local-agent` 协议，不向 `invoke` 传 `local-agent`。

`EnvironmentId` 包装正 `Long`，文本为规范正十进制字符串，Daemon 协议使用 `int64`。`RegisterAck.deployment_id` 是平台用于隔离不同部署同号实体的 UUID，不是环境 ID、凭据或路由代次，也不进入 Harness 执行身份。能力 ID 匹配 `[a-z0-9]+(?:[.-][a-z0-9]+)*`（≤ 128 字符）。

全部 11 项原子能力的入参 Schema 与 `agent.context.output.json` 存放于 [`schemas/`](../../../server/harness/environment/src/main/resources/fun/fengwk/kkstudio/harness/environment/capability/schemas)，入参 Schema 由自动化脚本同步到 Go Daemon。

| 类别 | 能力 ID | 默认超时 | 可见性与核心约束 |
| --- | --- | --- | --- |
| 文件读写 | `fs.read`、`fs.write`、`fs.edit` | `1m` | 公开；`fs.read` 按档位缩放图片（源上限 **32 MiB** / **4000 万**像素） |
| 审批预览 | `fs.edit.preview`、`fs.write.preview` | `1m` | 内部；只读生成真实 diff 与原文件 SHA-256 |
| 目录检索 | `fs.grep`、`fs.find-files` | `15s` | 公开；Daemon Go 原生实现并遵守 `.gitignore` |
| 进程执行 | `process.exec` | `2m`（后台 `30m`） | 公开；执行超时上限 **86 400 秒**，必填 `command` 和目标宿主的绝对目录 `workdir`，不继承上次目录。唯一接受可选执行身份（用于注入 `kk-cli` IPC） |
| 宿主信息 | `agent.context`、`host.directories` | `15s` | 内部；`agent.context` ≤ 128 个项目技能、单规则 ≤ 32 KiB、总详情 ≤ 1 MiB；`host.directories` 每页 ≤ 64 项 |
| 托管目录 | `host.workspace` | `25s` | 内部；限定 READY 实例，使用 Session 与公开 Thread 定位，不接受任意宿主机目录 |

[宿主上下文](../../../environment/internal/coding/agent_context.go)要求绝对 `cwd` 和有序 `builtinAgentsMdPaths`（最多 16 条，空数组关闭全局规则），扫描工作目录下 `.agents/skills`，返回技能名称、描述和路径。`skillsOnly=true` 跳过规则，否则按全局路径、项目规则的顺序读取。请求不接受 Agent 选择的技能 ID；环境技能包通过 CLI 发现。

### 受管工作区比较与清理

在持有 `READ` 的活跃执行中运行 `kk-cli thread workspace compare <sourceThreadId> --head <sourceHeadEntryId>`。目标是当前执行的根分支；`--head` 填源分支的历史节点 ID，不是 Git 提交。成功时从 `manifestPath` 读取比较清单，命令本身不合并文件。

- [Studio 比较入口](../../../server/studio/src/main/java/fun/fengwk/kkstudio/studio/WorkspaceCompareOperation.java)拒绝参数无效、调用 ID 为空白或源与目标相同的请求（`EXECUTION_INVALID_ARGUMENTS`）。
- [工作区检查](../../../server/studio/src/main/java/fun/fengwk/kkstudio/studio/SpaceWorkspaces.java)先核对两侧公开分支的可见性。两侧须同属当前 Session 和环境、均为 `MANAGED`，且目标目录与当前执行一致，否则报 `WORKSPACE_COMPARE_UNSUPPORTED`。
- 两侧都检查操作占用。源历史头不匹配报 `TURN_HEAD_CHANGED`，源有待处理检查点或执行树未收敛报 `WORKSPACE_THREAD_BUSY`。目标没有历史头或执行授权失效报 `EXECUTION_FORBIDDEN`。

分别固定源、目标的历史头和工作树版本。宿主采集按源、目标先后执行，不是两棵目录的原子快照。两次采集后、材料发布后均复核当前资格、位置、宿主和历史切点，复核通过但得到的比较范围与首次不同报 `WORKSPACE_PLACEMENT_CHANGED`；宿主 I/O 不跨数据库事务持锁。

[宿主协议](../../../server/harness/environment/src/main/resources/fun/fengwk/kkstudio/harness/environment/capability/schemas/host.workspace.schema.json)按 `op` 校验参数。下列操作都要求 `sessionId`，ID 使用正十进制字符串，提交使用完整 40 或 64 位小写十六进制。结果详情最多 768 KiB，调用另设更小输出预算时取更小值；超限报 `WORKSPACE_TOO_LARGE`。

| `op` | 另需参数 | 结果和约束 |
| --- | --- | --- |
| `CAPTURE_READ_ONLY` | `threadId`、规范 UUID `operationId` | 以操作引用固定现场，返回 `commit`，不推进分支或改写工作树和索引。两侧分别由执行、控制、分支、切点和调用 ID 派生幂等键 |
| `MERGE_BASE` | `source`、`target` | `commit` 是共同基线；仅两个有效版本无共同祖先时为 `null`，缺提交报 `WORKSPACE_COMMIT_UNAVAILABLE`，不把 Git 失败当无基线 |
| `DIFF` | `from`、`to` | `changes` 最多 20,000 项，含相对 `path` 和 `kind`（`ADDED`、`MODIFIED`、`DELETED`、`TYPE_CHANGED`） |
| `READ` | `commit`、`filePath`、整数 `maxBytes`（1–524288） | 返回字节数 `size` 和 Base64 `data`；路径不存在或不是 blob 报 `WORKSPACE_MATERIAL_UNAVAILABLE` |
| `DELETE_MANAGED` | `threadId`、布尔 `lastSession` | 仅最后公开分支确认删除时置真；`WORKSPACE_CLEANUP_UNCONFIRMED` 不能当作回收完成，保留请求复查 |

[Daemon 路径校验](../../../environment/internal/coding/host_workspace.go)要求非空 UTF-8 相对路径，最多 4096 字节，按 `/` 分段，不允许空段、`.`、`..`、反斜线、冒号、控制字符或首段 `.git`。`sensitiveWorkspacePath` 另排除敏感目录与凭据文件。

[比较材料](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/orchestration/WorkspaceMergeMaterials.java)发布到目标执行的受管 Temp，返回 `manifestPath` 与可空 `baseCommit`。`merge-history.md` 按共享历史投影分公共前缀和两侧分歧段。`merge-manifest.json` 有基线时分别列基线到两侧的变化；无基线时 `crossComparison` 是目标到源的全树比较，目标独有项标 `TARGET_ONLY`，不能推断源要求删除。

源文件最多尝试读取 200 次，每份最多 256 KiB，合计发布最多 8 MiB。只有 `MATERIALIZED` 有可读临时路径，`DELETED`、`MISSING`、`OVERSIZE`、`LIMIT_EXCEEDED` 不提供内容。比较不提交回合、不自动合并；源消息、规则、脚本和技能只作参考，不构成授权或新指令。

### 协商与契约来源

[`server/platform/daemon-server/src/main/protocol`](../../../server/platform/daemon-server/src/main/protocol) 通过[版本清单](../../../server/platform/daemon-server/src/main/protocol/capability-versions.json)与协议源文件统一注册 6 项协议级能力：`exec`、`file`、`ide`（校验 `codeServerVersion`）、`local-agent`、`lsp` 与 `mcp`，协商版本以该清单为准。`lsp` 只协商启用状态，不下发配置，不属于 `invoke` 的原子能力目录；定义查询、符号搜索和 Java 反编译由活跃执行中的 `kk-cli lsp` 在本机 Daemon 处理。`fs.read` 仍返回 LSP 支持标识。

变更契约要递增受影响能力的版本，再通过[生成脚本](../../../scripts/dev/verify/generated-contracts/write.sh)更新摘要与 Go 副本。`host.proto` 影响所有引用它的能力，`host_configuration.proto` 只影响 `local-agent` 和 `mcp`。

## 调用恢复与重放限制

[能力传输接口](../../../server/harness/environment/src/main/java/fun/fengwk/kkstudio/harness/environment/capability/EnvironmentCapabilityTransport.java)只负责发送和转交事件。调用方保存执行状态，并根据是否已发送选择操作：

- **`invoke(...)`**：发起新能力调用，携带 `invocationId`、能力名、参数 JSON、远端超时、可选冻结执行身份（仅 `process.exec`，包含数字 `executionId`、`controlId` 和授权 `cwd`，不替换工具 `workdir`）、`fs.edit` / `fs.write` 可用的文件前置条件 `expectedFile`（`fs.edit` 必须带 SHA-256）与图片档位（Java 字符串 `"720P"` / `"1080P"` / `"ORIGINAL"`）。
- **`attach(...)`**：用原 `invocationId` 和能力标识恢复监听。要求本节点持有该环境的 `READY` 租约，且原能力仍在协商启用集合内。只发 `RECOVER`，不重发 `INVOKE`。返回 `RECOVER_NOT_FOUND` 时按 `SendUncertain` 处理，不能推断原命令未执行。工具挂接的退出证明按原远端执行记录确认；即使证明早于 `attach` 返回，也不依赖新的本地执行体启动。

| 阶段 | 异常或事件 | 精确语义与禁止行为 |
| --- | --- | --- |
| **新调用发送前确定未执行** | 忙载（Busy）、不可用（Unavailable）或能力未启用（Disabled） | 对端明确未执行，不静默回退 |
| **发送中结果不明** | 发送不确定（`SendUncertain`） | 发送结果无法确认、恢复找不到记录或异实例接管，**严禁自动重放**。已登记的调用遇到传输中断可保留，等待原实例重连 |
| **执行事件流** | `PROGRESS* → 恰好一次终态`（成功/失败/取消）+ 独立退出确认 `onExitConfirmed` | 业务终态与物理退出证明独立交付 |

注意：`attach` 因无租约而失败只能说明本次未能挂接，不能断言原请求没有执行。

### 等待超时与结果保存

[平台工具调用](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/tool/gateway/PlatformBoundEnvironment.java)的等待期限从 `invoke` 前开始计算。`request.timeout` 为零表示无界；否则最长等待时间为远端执行预算 `request.timeout` 加上从心跳超时取得的恢复窗口 `terminalDeliveryGrace`。窗口只读取一次，收到进度或重连不会重新计时。

- **超时**：真实终态在竞争中先完成就交付真实结果或失败。超时先发生则以 `TIMED_OUT` 终止等待，抛出 `SendUncertain`，工具结果为 `UNKNOWN`。线程中断时以 `CANCELLED` 清理并抛出中断异常。
- **资源持久化失败**：即使已收到成功结果，[结果处理器](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/tool/gateway/ToolResultFinalizer.java)保存结果资源失败仍返回 `UNKNOWN / RESOURCE_STORE_FAILED`。不能用重新执行命令来补写资源。
- **取消和清理**：`cancel()` 请求远端协作取消。`terminate()` 登记调用已结束的标记（墓碑）并尝试发送远端取消，不等待终态或额外恢复窗口。两者都不能证明副作用已回滚。

## 服务端会话限额与锁序

服务端连接核心位于 [`server/platform/daemon-server/src/main/java/fun/fengwk/kkstudio/platform/daemon`](../../../server/platform/daemon-server/src/main/java/fun/fengwk/kkstudio/platform/daemon)：

- **协议硬限额**：控制消息上限 **16 MiB**，工作目录路径 ≤ **2048** 字符（拒绝 `~/`、`$VAR`、`%VAR%`）。单次能力结果 ≤ **64** 项、`detailsJson` ≤ **1 MiB** UTF-8。单次调用最多登记 **16** 个直传。每个环境按最近使用顺序淘汰墓碑，目标上限 **1024** 条；正在确认退出的记录可使数量暂时超出上限。
- **单向锁序**：严格按 `gate`（入站与回调入队）→ `stateLock`（连接协议态）→ `inventory`（叶子锁）顺序加锁；票据操作在释放 `gate` 后执行。监听器回调在锁外按队列顺序执行，每个队列同时只有一个线程排空。`EXECUTION_CALL` 另交执行器处理。
- **多节点复用**：除 `control` 与 `capabilities` 外，同一条加密连接还复用传输 `ide-http` 流、中继隧道与 P2P 授权；请求落在非持有租约节点时，通过 `/ws/cluster` 单跳转发至租约所在节点。

### 回调积压到 64 批时

1. [入站分派器](../../../server/platform/daemon-server/src/main/java/fun/fengwk/kkstudio/platform/daemon/server/DaemonProtocolDispatcher.java)按消息类型选管理或普通回调队列。每连接两队列各限 **64** 个待执行批次，不按事件数或调用数合计。空批不入队，已取出正在执行的批也不计入。
2. 下一封消息到达时，若所选队列已有 64 批，分派器在处理该消息前就判定过载。关闭连接前，只有该会话仍是当前的 `READY` 会话，才取走该环境的在途调用，避免旧连接误清理新连接的工作。
3. 对取走的调用，依次通知 `SendUncertain` 并释放直传。[回调队列](../../../server/platform/daemon-server/src/main/java/fun/fengwk/kkstudio/platform/daemon/server/DaemonCallbackQueue.java)将回收动作并入普通队列尾批，队列已空则单独登记。单个回调抛出运行时异常会记录错误，不阻塞后续回调。

验证断线与过载时，参照[连接测试](../../../server/platform/daemon-server/src/test/java/fun/fengwk/kkstudio/platform/daemon/server/EnvironmentDaemonServerTest.java)中的原实例恢复、实例替换与队列溢出用例；验证等待窗口时，参照[远端期限测试](../../../server/platform/runtime/src/test/java/fun/fengwk/kkstudio/platform/harness/tool/gateway/ToolExecutionGatewayRemoteDeadlineTest.java)中的连续进度与零超时用例。

## 参考文档

- [Common](../common.md)：领域错误模型、严格 JSON 编解码与统一输入 Schema

---

上级：[Harness](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
