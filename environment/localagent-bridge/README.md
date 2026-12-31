# LocalAgent bridge

Local Agent 无法启动时，先区分「宿主机找不到受支持的程序」和「程序存在但会话打不开」。Daemon 的 [Go 宿主](../internal/localagent/turn.go) 启动独立的 Node 24 进程，由 [Bridge](main.mjs) 通过原生运行时适配库 `@botiverse/oar`（OAR 0.159.1）打开会话。pi 走显式 `pi` 命令的 RPC 子进程模式，不使用嵌入式 SDK 会话。

从仓库根进入源码目录，在隔离的开发环境中构建并探测：

```sh
cd environment/localagent-bridge
npm ci
npm run build
node dist/bridge.mjs --probe pi
```

探测不打开模型会话。看 stdout 的单个 JSON：先确认 `installed`，再确认 `supported` 和能力；命令异常时查 stderr 和退出码 `1`。发行包运行的是 `runtime/localagent/bridge.mjs`，不是开发目录下的文件。[打包脚本](../../scripts/daemon/prepare-release.sh) 同时复制 `bottega.cjs`。

## 输入与输出

stdin/stdout 每行一个 UTF-8 JSON 对象，stderr 仅用于诊断。每条命令的 `id` 必须是本次运行内唯一的 JavaScript 安全正整数。控制回执 `result{id,outcome}` 不占用流序号。输入行不含结尾 LF 的部分达到 8 MiB 时，在解析前以 `input_too_large` 终止并非零退出。JSON、ID 或首命令格式错误以 `invalid_command` 结束；重复 ID 不再派发，以 `duplicate_command_id` 结束。stdin 提前关闭时按 `aborted` 结束。

第一条命令是 `start` 或 `compact`，携带非空 `streamEpoch` 和 `plan`。`plan` 包含 `runId`、`runtime`、绝对路径 `cwd`，以及 `start` 的 `input`。**`plan.runId` 是无前导零的正十进制字符串，最大 `9223372036854775807`**；不能像命令 `id` 一样传数字，否则还未打开会话就会收到 `invalid_command`。

可选项为 `nativeSessionId`、`model`、`effort`、`launchArgs`、`nativeAgent`、`appendSystemPrompt`、`freshSessionPrefix`、`approvals`。`approvals` 为真时由宿主审批工具，运行时不支持则打开失败。

- 恢复必须返回请求的会话 ID。仅 `start` 指定了 `nativeSessionId` 且 `freshSessionPrefix` 为字符串时，恢复失败才尝试新建一次。新会话把非空前缀与输入用两个换行拼接。输入派发后不重发。会话未打开时首帧就是失败的 `ended`（`session_open_failed`）。
- 仅 Claude 接受 `nativeAgent`，指定后 `launchArgs` 不能再含 `--agent` 或 `--agent=…`。运行时明确拒绝的非空启动参数或追加系统提示会导致打开失败。Factory 和 Grok 恢复会话时沿用会话保存的提示，不重复传入追加提示。

控制命令为 `abort`、`steer{requestId,input}`、`stop_job{jobId}`、`answer{requestId,answer}`、`approve{requestId,decision,reason}`（`decision` 为 `allow` 或 `deny`）。运行或等待期间，`steer` 都通过 OAR `deliver` 投递追加输入，使用独立的 `inputId` 关联原生回执；停止全部任务后才关闭会话。不支持的控制显式返回 `unsupported`；无法确认命令是否到达时返回 `unknown`，不自动重试。

### 如何读一次执行的输出

每帧用 `type` 标明类别。按 `id` 匹配命令回执，按 `streamEpoch` 和从 1 连续递增的 `seq` 检查事件顺序。两者不能混排计数。以下是一次打开成功且没有后台任务的 `start` 示例：

```mermaid
---
title: 会话回执
---
sequenceDiagram
  participant H as Go 宿主
  participant B as Bridge
  H->>B: start
  B-->>H: session
  B-->>H: result（命令回执）
  B-->>H: text
  B-->>H: step
  B-->>H: ended
```

`result` 只说明命令处理情况，不能据此判定执行成功。若首个事件是 `ended`，先看 `outcome.code`；已收到 `session` 后发生的操作异常可见 `operation_failed`。首命令无效时还没有可用的流代次。

| 帧 | 字段 |
| --- | --- |
| `session` | 首帧；`nativeSessionId`、`capabilities{answer,approve,steer,stopJob}` |
| `text` / `thinking` | `step`、`text`；每帧最多 16 KiB，100 ms 合并，边界前刷新 |
| `tool` | `step`、`callId`、`state`、`tool`、`action`、可选输入和结果；同调用后到字段覆盖先到字段 |
| `step` | `step`、`continues`，可选模型、思考强度、主 Agent 用量、原生费用、上下文和生成时间 |
| `job` | 完整 `job` 快照；任务可以跨步骤生存，每次运行仅发一个终态帧，终态后忽略更新；只有原生程序明确报告运行中状态才以 RUNNING 开始新一次运行 |
| `input` | `requestId`，追加输入从下一个步骤起生效；原生程序接收后未产生步骤时，在收敛宽限到期、结束前确认接收 |
| `waiting` / `resumed` | 等待中的存活任务数 `jobs` / 恢复执行 |
| `compaction` | `trigger`：原生程序给出的压缩原因，未给出时为 `native`；手动压缩而原生程序没有报告时为 `manual` |
| `question` | `requestId`、OAR 归一问卷 |
| `approval` | `requestId`、`tool`、`action`、`input`、`subagent`，可选 `callId`、`inputTruncated`、`reason`；`requestId` 在一次运行中不复用 |
| `approval_closed` | `requestId`、`outcome`（`allowed` / `denied` / `withdrawn`） |
| `subagent` | `subagentId`、`status`，可选 `parentId`、`callId`、`title`、`truncated`；首次有内容时发出，字段变化时重发 |
| `subagent_item` | `subagentId`、`index`、`kind`（`text` / `thinking` / `tool`）及对应的 `text` 或 `tool`；同一工具沿用同一 `index` |
| `ended` | 唯一终止帧，`outcome{kind,code?,message?}` |

步骤证据按原生步骤结束、消息 ID 变化、上一批工具结束后出现新内容判断。只有确定是否续写时才发 `step`。一个步骤的文本、思考与工具帧必须先于该步骤的关闭帧；输入、等待、恢复、压缩与结束只在步骤间出现。单步骤内容上限 1 MiB，截断时在关闭帧标记 `truncated`，没有整次执行的累计内容预算或调用次数上限。

工具动作使用 OAR `classifyTool`；输入最多 32 KiB，输出文本最多 16 KiB，均保留首尾。工具名和压缩原因压成一行，分别最多 256、64 个 UTF-16 码元；任务标题和活动压成一行，最多 200 个码点；任务模型名最多 8 KiB，任务报告、任务错误和 `ended` 的错误说明最多 16 KiB，按字节保留首尾。图片仅记录数量，不转发二进制。超长调用 ID（超过 256 字节）使用 SHA256 摘要。执行句柄在序列化时脱敏。stdout 按 FIFO 等待 `drain`，只按 8 MiB 字节预算限制缓冲，不限制排队帧数；真正超限会停止执行而非丢帧。

## 后台任务与收敛

### 哪些事件会改变任务状态

OAR `task_*` 事件是任务事实。pi 另外读取工具结果 `details.job`、`details.endedJobIds/outcomes`、`pi-base-job-result` 自定义消息的 `details.jobs[]`，以及 `setStatus` 的 `pi-base:jobs` 活动快照。不从正文推测任务事实。

OAR `task_updated` 的终态先暂存，仍按存活处理；等待 `task_ended` 合并摘要后定稿，最多等待共享的 `graceMillis`（默认 5 秒）。停止任务或结束会话立即结清暂存，优先使用原生终态，而非推定取消、未知或超时。pi-base 的停止工具可能先返回 `endedJobIds`、再投递带报告的结果；这些 ID 同样暂存合并。

首次定稿的 COMPLETED/FAILED/TIMED_OUT 产生一次待消费回执，CANCELLED 不产生。终态后只有明确报告运行中状态的 `task_started` 或 `task_updated`（`pending`/`running`/`paused`）才重开一次运行；重开终态任务时清空报告、错误、活动和计数并重设开始时间，活动快照不能重开终态任务。活动快照必须是 v1 JSON、最多 8 KiB；格式错误忽略并仅诊断一次。

任务缓存只保存在本次桥接进程内存中：前台/ambient 晋升元数据与近期终态缓存各最多 **1024** 项，全部存活、缓存与淘汰标记身份合计最多 **65536** 个。缓存字段、淘汰与重新接纳规则、`stop_job` 分支和会话结束的定稿顺序统一见[Environment 规格中的桥接任务身份与终态去重](../../docs/environment/spec.md#运行时与能力引擎限额)；停止全部任务（含两小时空闲超时）与剩余任务定稿都按存活任务顺序逐项执行。

### 主步骤结束后为什么还没收到 ended

- 有存活任务时输出 `waiting` 并保持会话。
- 没有任务但有未消费回执或尚未生效的追加输入时，共用最多 5 秒的宽限。`deliver` 尚未返回时清除宽限计时器，返回后再判断是否需要重新计时。
- 两者都没有且没有等待投递结果时，结束会话。

宽限内恢复原生回合或出现新步骤则继续执行；到期先关闭当前步骤，对已经接收的追加输入输出 `input` 帧，再结束；结果未知的输入不补发 `input`（控制回执保持 `unknown`）。新模型步骤消费回执，取消任务不产生待消费回执。

仅等待后台任务时启用两小时无原生事件上限：进入等待时启动，每个原生事件重置。有待审批请求时清除计时器；最后一项审批结束后若仍在等待，则从零开始计满两小时。恢复执行时取消，再次等待重新计时；超时先逐项输出剩余任务的终态，再结束会话。运行中的工具和未答问卷没有此上限，由用户停止。时限可通过 `serve` 的测试选项注入。

Codex 子会话没有任务事件时，以子会话自己的开始与结束事件判断是否仍在运行。主步骤结束后仍在运行的子会话显示为不可单独停止的 `SUBAGENT` 任务。子 Agent 过程帧仅供查看，不参与收敛判断；每个子 Agent 最多 1 MiB，每次运行最多 4 MiB、64 个子 Agent，达到上限后只更新状态并标记 `truncated`。

用量只计算主 Agent，未缓存输入不包含缓存读写。上下文来自 OAR `contextUsage`。pi 费用取消息的 `usage.cost`；Claude 费用只在能从累计费用分离主 Agent 时填写，不能区分的省略。生成耗时不包含工具执行时间。原生程序没有提供的指标省略，不补零。

## 权限与发现

`--probe <runtime>` 查询安装、版本和能力，不打开模型会话。`permissionMode` 根据 OAR 0.159.1 源码确定：依次判断：带显式权限参数为 `native`；运行时支持宿主审批为 `approval`；Claude 为 `bypass`；pi RPC 为 `prompts_denied`；其他为 `native`。

`permissionMode` 描述原生工具如何审批，不授予 `kk-cli` 业务权限。Go 宿主把会话变量（含 `KK_CLI`、`KK_CLI_SKILL`）放在首命令的 `sessionEnv`，与 `plan` 同级。[打开会话](runtime.mjs)时使用桥接进程的 `PATH`、`KK_IPC_ADDR` 和 `KK_EXECUTION_HANDLE`，不允许 `sessionEnv` 覆盖这三项。

安装检查移除 `KK_IPC_ADDR` 和 `KK_EXECUTION_HANDLE`，只有打开原生会话才显式传入。未安装时报告 `installed:false`；可执行文件存在也要检查 `supported`。除 OAR 的版本要求外，pi、Antigravity 和 Qoder 排除预发布版；OpenCode 仅接受 1.x ≥ 1.18.30 或 2.x ≥ 2.0.27。探测时仅 Muse、Claude ≥ 2.1.274、Codex ≥ 0.107.0 在版本受支持时报告问卷能力。若 OAR 未声明支持追加输入，OpenCode 2.x ≥ 2.2.7 报告 `steer:handshake`，要以实际 `session` 帧为准。

pi 的 `extension_ui_request` 只有 UI 请求 ID，没有工具调用 ID；OAR 对 select/confirm/input/editor 自动回复 `cancelled:true`。pi-base 权限拦截返回 `block:true,reason`，拒绝原因进入工具结果正文，没有专用的结构化权限原因。因此 bridge 不通过标题、正文或时间邻近关系猜测对应工具，也不伪造 `cancelled`；工具失败仍按原生 `isError` / OAR 结果展示。

`--list-models <runtime> <cwd>` 使用绝对工作目录查询模型，给 OAR 8 秒时限，结果为 `OK`（含 `models`）、`UNAUTHENTICATED` 或 `UNSUPPORTED`。`--inventory <runtime> <cwd> <kind>` 查询原生目录。`skills` 和 `mcpServers` 反映原生运行时的发现结果；要核对卡片上已安装的技能包或执行期可用的 MCP 服务，在有 `READ` 的回合中分别用 `kk-cli skill list` 和 `kk-cli mcp list`。目录读取可能加载扩展或访问配置的服务，不能把它当作纯安装探测。

## 构建与验证

完成开头的构建后，在同一目录用 Node 24 运行 `npm test` 和 `npm audit`。首命令被拒时对照[协议解析](protocol.mjs)与[协议测试](protocol.test.mjs)；等待或结束时序异常时对照[收敛逻辑](convergence.mjs)与[计时测试](convergence.test.mjs)；涉及 Go 侧收发时再核对[跨进程集成测试](../internal/localagent/integration_test.go)。

构建保留实际打包依赖的 LICENSE/NOTICE，并单独生成携带的 Bottega CLI。测试在隔离 HOME 中使用脚本运行时、fake Claude 和真实 pi CLI 加离线 provider，不使用账户或付费接口。优先使用 PATH 上的 pi；没有安装时使用 lockfile 中 pi-coding-agent 的 CLI，不跳过场景。

真实运行时的手动核验入口为 `node manual-check.mjs <pi-base只读副本> <pi可执行文件> <Claude可执行文件>`。先在仓库外临时目录准备 pi-base 源码与依赖的只读副本，不能指向正在开发的源目录。脚本为每个场景创建并清理独立 HOME；pi 使用离线 provider，Claude 的 Messages API 只监听本机环回地址，并禁用遥测与更新。默认测试不运行该手动入口。
