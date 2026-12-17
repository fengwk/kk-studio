# Harness Runtime

Agent 执行一轮对话可能横跨多次模型调用、几十次宿主机工具执行、人工审批等待、子代理委派甚至服务重启。[`harness-runtime`](../../../server/harness/runtime/pom.xml) 把这套复杂执行过程抽成一套**不依赖 Spring、SQL 或 HTTP 的纯 Java 状态机与 SPI 内核**，让上层平台只需接入存储、队列与网关就能获得可崩溃恢复的 Agent 运行能力。

```mermaid
---
title: ToolInvocation 状态流转
---
flowchart TD
  Ready["READY（待派发）"] --> Gate{"权限与前置检查"}
  Gate -- "前置拒绝" --> Term["SUCCEEDED / FAILED<br>CANCELLED / UNKNOWN"]
  Gate -- "需审批" --> WApp["WAITING_APPROVAL"]
  Gate -- "需问卷" --> WIn["WAITING_INPUT"]
  Gate -- "放行或免审批" --> Run["RUNNING（执行中）"]
  WApp -- "批准" --> Ready
  WApp -- "拒绝 / 取消" --> Term
  WIn -- "作答 / 取消" --> Term
  Run -- "task 子代理委派" --> WChild["WAITING_CHILD<br>释放 Worker"]
  Run -- "可重试失败" --> Ready
  WChild & Run --> Term
```

## 内核边界与模块分工

内核源码位于 [`server/harness/runtime/src/main/java/fun/fengwk/kkstudio/harness`](../../../server/harness/runtime/src/main/java/fun/fengwk/kkstudio/harness)，上层只能通过唯一门面 `HarnessRuntime` 发起会话管理、命令投递、停止、审批、压缩与查询，内部按 5 块职责隔离：

| 目录 | 解决什么问题 | 隔离约束 |
| --- | --- | --- |
| `api` | 定义对外只读值模型、枚举、快照与事件契约 | 零实现逻辑，供上层产品与平台直接消费 |
| `codec` | 负责历史节点与运行态载荷的严格 JSON 编解码 | 复用 Common 严格校验规则 |
| `spi` | 定义持久化存储、并发锁、Driver、本地执行生命周期与 Work 调度端口 | 由 Platform L3 实现，内核不感知数据库与网络 |
| `runtime` | 实现核心线程/工具状态机、命令处理、退出对账与上下文压缩 | 仅通过 `spi` 访问外部世界 |
| `tool` / `contributor` / `prompt` | 定义独立工具契约、内置 12 项工具注册与 Prompt 模板 | **严禁导入 `runtime.*`**，防止工具耦合调度内核 |

## 不可变历史树（Session 与 Entry）

每个 `Session` 维护一棵**只追加、不覆盖**的 `Entry` 历史树（通过 `parent_id` 连接），因此天然支持多分支并行（Branch）与任意历史节点复制（Fork）：

- **14 种历史节点类型（`EntryType`）**：`ROOT`、`SYSTEM`、`TURN_START`、`MESSAGE`、`MODEL_ATTEMPT_FAILURE`、`NATIVE_COMPACTION`、`CUSTOM_MESSAGE`、`ASSISTANT_ERROR`、`ASSISTANT_ABORTED`、`COMPACTION`、`TURN_END`、`NOTIFICATION`、`SETTINGS`、`FORK`。
- **回合起止锚点**：`TURN_START` 冻结本次执行的身份快照与 6 种启动原因（`INPUT`、`CONTINUATION`、`COMPACTION`、`COMPACTION_BRANCH_INPUT`、`COMPACTION_BRANCH_CONTINUATION`、`STOP`）；`TURN_END` 记录 4 种结果（`COMPLETED`、`FAILED`、`STOPPED`、`CANCELLED`）与 8 种原因（其中 `STOPPED` 仅允许 `USER_STOP` 或 `ACCESS_REVOKED` 且必带关闭请求 ID）。
- **路径 O(1) 计数**：每条节点固化从根到此处的累计回合数（`path_turn_count`）与工具调用数（`path_tool_call_count`），供预算与深度检查直接读取而无需每次遍历整棵树。

## 线程四态机与命令邮箱

线程把**控制开关**（`RUNNABLE` / `STOPPED`）、**内部运行阶段**（`liveState`）和**免审批标记**（`yoloEnabledBy`）正交拆分，避免状态爆炸。对外展示的 4 种公开状态严格按以下优先级判定：

1. **正在跑驱动或工具**（`DRIVER_ACTIVE` / `DRIVER_RESPONSE_PENDING` / `TOOL_ACTIVE` / `TOOL_TERMINAL_PENDING`）→ **`RUNNING`**
2. **存在未确认真实退出的外部执行**（`hasUnconfirmedExecution`）→ **`EXIT_PENDING`**（严格优先于续作与压缩，不受停止开关影响）
3. **存在待续作、未完成压缩或待结算子 Join** → **`RUNNING`**
4. **处于 `RUNNABLE` 且命令邮箱有排队的消息或通知命令（不含 `SET_EXECUTION`）或未消费通知** → **`RUNNING`**
5. **正在等待子代理异步返回**（`incompleteChildJoins > 0`）→ **`WAITING`**
6. **其余情况** → **`IDLE`**（仅 `IDLE` 且栈顶为 `TURN_END` 时暴露回合结果）

所有用户输入与控制动作先写入命令邮箱，再唤醒 `THREAD` 后台任务串行消费、检测冲突（21 种冲突原因）并推进状态。

## 执行驱动 SPI（`AgentDriver`）

内核不区分「Server 调云端模型」还是「宿主机跑原生 CLI Agent」，统一通过 `AgentDriver` SPI 接入 Builtin 与 Local 两种后端：

- **能力声明**：声明是否支持 `fork` 以及手动压缩模式（`UNSUPPORTED` / `IDLE_SUMMARY` / `IDLE_NATIVE`）。
- **回合裁决（4 分支）**：接纳回合时返回封闭结果——`Rejected`（拒绝）、`Compaction`（压缩回合）、`CompactionRequired`（上下文超限，需先自动压缩再重试）或 `Accepted`（产出待调度的驱动任务）。
- **私态隔离**：每种驱动通过钩子自行管理私有表读写锁、停止、响应落库与两阶段删除，通用内核绝不触碰驱动私有表。

## 工具执行

- **并行执行与同文件串行**：同一轮助手回复包含多个工具调用时默认并行执行，但同一环境、同一路径的 `write` / `edit` 自动按词法路径串行，避免并发写坏文件。
- **重挂窗口与载荷上限**：重挂窗口默认 **10 分钟**；单次工具终态 JSON ≤ **1 MiB**，增量输出 ≤ **256 KiB**，结果项 ≤ **64** 条，详情 ≤ **1 MiB**。

## 物理退出账本

统一追踪 4 类外部执行（`DRIVER` / `TOOL` / `LOCAL_TURN` / `REMOTE`）与 6 种退出状态，防止幽灵进程与误删：

- **`UNCONFIRMED`**：尚未拿到真实退出证据，阻塞线程回到 `IDLE` 且禁止深删会话。
- **真实退出证据**：`STUDIO_EXITED` / `OWNER_EXITED`（本地两阶段日志确认）、`REMOTE_ACKNOWLEDGED`（宿主机回执确认）、`NOT_STARTED`（明确从未启动）。
- **`ABANDONED`**：用户显式点击放弃等待，仅解除界面阻塞，**不等于物理已退出，仍禁止深删**；迟到的真实退出证据可将其升级。
- **探测退避与预算**：本机退出确认日志重放退避序列为 `{1, 2, 4, 8, 16, 30}` 秒（不变量/身份冲突按 30 秒低频核对）；跨环境操作证据的远端探测退避序列为 `{1, 2, 4, 8, 15}` 秒，总预算为 `EXEC 652 秒`、`COPY 2150 秒`。

## 上下文压缩

- **预算规划**：自动按 `effectiveKeep = min(keepRecentTokens, C/2)`、`effectiveReserve = min(16_384, maxOutputTokens)`、`summaryBudget = floor(0.8 * effectiveReserve)` 规划历史切点与摘要预算。
- **手动压缩阻断原因**：手动压缩不可用时返回 7 种明确原因：`THREAD_STOPPED`、`THREAD_BUSY`、`OWNERSHIP_BARRIER`、`NO_RESOLVED_CONTEXT`、`EXECUTION_UNSUPPORTED`、`EXECUTION_REJECTED`、`NOTHING_TO_COMPACT`。

## 12 项内置工具分类

内核注册了 12 项内置工具，按对 Environment 宿主机的依赖与可见性分为 4 组（详细参数、预算与失败契约见 [内置工具与异步委派](builtin-tools.md)）：

| 环境依赖 | 开放级别 | 工具列表 |
| --- | --- | --- |
| 按路径路由（`ROUTED`） | 可选配 | `read`（受管 `resource://` 读对象存储，绝对本地路径走宿主机 Daemon） |
| 必须绑定环境（`REQUIRED`） | 可选配 | `write`、`edit`、`grep`、`find`、`shell`、`lsp_goto_definition`、`lsp_workspace_symbols`、`lsp_java_decompile` |
| 无需环境（`NONE`） | 可选配 | `task`（非阻塞子线程 Join 委派）、`ask_user`（冻结问卷等待用户作答） |
| 无需环境（`NONE`） | 仅内部 | `compact`（工具批结束后排队上下文压缩，不开放手工选配） |

## 参考文档

- [Harness Model](model.md)：无状态多协议模型适配（OpenAI / Anthropic / Gemini）、SSE 守卫与按次计价
- [Harness Environment](environment.md)：Environment 原子能力目录、JSON Schema 唯一源与协议硬限额
- [内置工具与异步委派](builtin-tools.md)：Builtin Agent 内置工具的权限、窗口分页、审批预览与失败输出格式
- [Durable Work](../work.md)：统一持久化任务队列、数据库时钟租约认领与唤醒语义
- [Common](../common.md)：领域错误模型、严格 JSON 编解码与统一输入 Schema

---

上级：[Harness](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
