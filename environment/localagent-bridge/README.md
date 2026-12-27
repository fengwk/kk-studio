# LocalAgent bridge

bridge 使用 Node 24 和 OAR 0.157.0，在独立原生进程范围内打开会话。构建命令为 `npm ci && npm run build`，发行包入口为 `runtime/localagent/bridge.mjs`。pi 使用显式 `pi` 命令的 RPC 子进程模式，不使用嵌入式 SDK 会话。

## 输入与输出

stdin/stdout 每行一个 UTF-8 JSON 对象，stderr 仅用于诊断。每条命令的 `id` 必须是本次运行内唯一的 JavaScript 安全正整数。控制回执 `result{id,outcome}` 不占用流序号。JSON、ID 或首命令格式错误以 `invalid_command` 结束；重复 ID 不再派发，以 `duplicate_command_id` 结束。stdin 提前关闭时按 `aborted` 结束。

第一条命令是 `start` 或 `compact`，携带 `streamEpoch` 和 `plan`。plan 包含 `runtime`、绝对路径 `cwd`，以及 start 的 `input`。可选项为 `nativeSessionId`、`model`、`effort`、`launchArgs`、`nativeAgent`、`appendSystemPrompt`、`freshSessionPrefix`。

- 恢复必须返回请求的会话 ID。仅 `start` 指定了 `nativeSessionId` 且 `freshSessionPrefix` 为字符串时，恢复失败才尝试新建一次。新会话把非空前缀与输入用两个换行拼接。输入派发后不重发。会话未打开时首帧就是失败的 `ended`（`session_open_failed`）。
- 仅 Claude 接受 `nativeAgent`，指定后 `launchArgs` 不能再含 `--agent` 或 `--agent=…`。运行时明确拒绝的非空启动参数或追加系统提示会导致打开失败。Factory 和 Grok 恢复会话时沿用会话保存的提示，不重复传入追加提示。

控制命令为 `abort`、`steer{requestId,input}`、`stop_job{jobId}`、`answer{requestId,answer}`。等待期间通过 OAR `deliver` 投递追加输入；停止全部任务后才关闭会话。不支持的控制显式返回 `unsupported`；无法确认命令是否到达时返回 `unknown`，不自动重试。

除 `result` 外，所有帧含 `type`、`streamEpoch`、从 1 连续递增的 `seq`。

| 帧 | 字段 |
| --- | --- |
| `session` | 首帧；`nativeSessionId`、`capabilities{answer,steer,stopJob}` |
| `text` / `thinking` | `step`、`text`；每帧最多 16 KiB，100 ms 合并，边界前刷新 |
| `tool` | `step`、`callId`、`state`、`tool`、`action`、可选输入和结果；同调用后到字段覆盖先到字段 |
| `step` | `step`、`continues`，可选模型、思考强度、主 Agent 用量、原生费用、上下文和生成时间 |
| `job` | 完整 `job` 快照；任务可以跨步骤生存，每次运行仅发一个终态帧，终态后忽略更新；只有原生程序明确报告运行中状态才以 RUNNING 开始新一次运行 |
| `input` | `requestId`，追加输入从下一个步骤起生效；原生程序接收后未产生步骤时，在收敛宽限到期、结束前确认接收 |
| `waiting` / `resumed` | 等待中的存活任务数 `jobs` / 恢复执行 |
| `compaction` | `trigger`：原生程序给出的压缩原因，未给出时为 `native`；手动压缩而原生程序没有报告时为 `manual` |
| `question` | `requestId`、OAR 归一问卷 |
| `ended` | 唯一终止帧，`outcome{kind,code?,message?}` |

步骤证据按原生步骤结束、消息 ID 变化、上一批工具结束后出现新内容判断。只有确定是否续写时才发 `step`。一个步骤的文本、思考与工具帧必须先于该步骤的关闭帧；输入、等待、恢复、压缩与结束只在步骤间出现。单步骤内容上限 1 MiB，截断时在关闭帧标记 `truncated`，没有整次执行的累计内容预算或调用次数上限。

工具动作使用 OAR `classifyTool`；输入最多 32 KiB，输出文本最多 16 KiB，均保留首尾。工具名和压缩原因压成一行，分别最多 256、64 个 UTF-16 码元；任务标题和活动压成一行，最多 200 个码点；任务模型名最多 8 KiB，任务报告、任务错误和 `ended` 的错误说明最多 16 KiB，按字节保留首尾。图片仅记录数量，不转发二进制。超长调用 ID（超过 256 字节）使用 SHA256 摘要。执行句柄在序列化时脱敏。stdout 按 FIFO 等待 `drain`，只按 8 MiB 字节预算限制缓冲，不限制排队帧数；真正超限会停止执行而非丢帧。

## 后台任务与收敛

OAR `task_*` 事件是任务事实。pi 另外读取工具结果 `details.job`、`details.endedJobIds/outcomes`、`pi-base-job-result` 自定义消息的 `details.jobs[]`，以及 `setStatus` 的 `pi-base:jobs` 活动快照。不从正文推测任务事实。OAR `task_updated` 的终态先暂存，仍按存活处理；等待 `task_ended` 合并摘要后定稿，最多等待共享的 `graceMillis`（默认 5 秒）。停止任务或结束会话立即结清暂存，优先使用原生终态，而非推定取消、未知或超时。pi-base 的停止工具可能先返回 `endedJobIds`、再投递带报告的结果；这些 ID 同样暂存合并。首次定稿的 COMPLETED/FAILED/TIMED_OUT 产生一次待消费回执，CANCELLED 不产生。终态后只有明确报告运行中状态的 `task_started` 或 `task_updated`（`pending`/`running`/`paused`）才重开一次运行；重开终态任务时清空报告、错误、活动和计数并重设开始时间，活动快照不能重开终态任务。活动快照必须是 v1 JSON、最多 8 KiB；格式错误忽略并仅诊断一次。

任务身份与缓存上限如下，所有缓存只保存在本次桥接进程内存中：

| 项目 | 上限与淘汰规则 |
| --- | --- |
| 任务 ID | 非空字符串且最多 **256** 个 UTF-8 字节；不合法的 ID 直接忽略对应任务事件 |
| 前台/ambient 任务晋升元数据（`foreground`） | 最多保留最近写入的 **1024** 项，满额写入新项时淘汰最久未更新的项（刷新旧项只前移其顺序）；只保存类型、标题（≤200 码点）、调用 ID、模型名（≤8 KiB）与 `background`/`ambient` 标记，不保存输出、报告或错误正文；晋升后台或定稿时移出 |
| 近期终态缓存（`terminal`） | 最多保留最近定稿的 **1024** 项，超出后淘汰最久未写入终态的项；每项只保留 `kind`、`title`、`callId`、`model`、`status`（不含 `report`、`error`、`activity`、计数或 `startedAt`），完整终态快照只在发出终态 `job` 帧时携带报告和错误 |
| 身份总账（`active + foreground + terminal + expired`） | 合计最多 **65536** 个不同任务身份；被淘汰的 `foreground` 和 `terminal` ID 分别作为 `expired` 标记留在总账中，直到会话清理 |

- 已知或已被淘汰为 `terminal` 的终态 ID：非重启的迟到更新、pi 结果和活动快照一律忽略，不补发 `job` 帧或回执。会话支持 `stopTask` 时，对这类 ID 的 `stop_job` 先结清该 ID 的暂存预览，再直接返回 `accepted`，不重发原生停止请求；仍在 `active` 中且 `stoppable === false` 的任务仍返回 `unsupported`。
- 已淘汰为 `foreground` 的 ID 再次被任何任务事件引用，或已淘汰为 `terminal` 的 ID 收到显式重开事件（`task_started` 或非终态运行状态的 `task_updated`），都会抛出 `Job identity metadata expired`。身份总账已满 65536 时接纳从未见过的新 ID 抛出 `Job identity limit exceeded`；已有身份的更新和存活任务定稿不受此上限阻止。这两类抛错与迟到淘汰元数据错误都由观察回调捕获并按致命错误处理：发送 `kind: "failed"`、`code: "observer_failed"`、`message` 为对应错误文本的 `ended`，随后释放会话、结清并清空任务表，桥接进程以退出码 `1` 退出。
- 存活任务列表按任务身份首次出现的先后排序（终态后重开保留首次出现时的顺序）。停止全部任务（含两小时空闲超时）和会话结束时的剩余任务定稿都按该顺序逐项执行。会话结束的结清顺序固定为：停止原生事件观察并释放收敛定时器 → 立即结清所有暂存终态预览（合入暂存字段，不触发回执）→ 将仍存活任务按上述顺序定稿为 `CANCELLED`（结束原因为 `aborted`）或 `UNKNOWN`（其他结束原因，均不触发回执）→ 清空任务缓存与定时器 → 关闭当前步骤 → 发出 `ended`。

主步骤结束后，有存活任务则输出 `waiting` 并保持会话；没有任务但有未消费回执或尚未生效的追加输入时，共用一个最多 5 秒的宽限；否则结束。`deliver` 尚未返回时暂停宽限计时。宽限内恢复原生回合或出现新步骤则继续执行；到期先关闭当前步骤，对已经接收的追加输入输出 `input` 帧，再结束；结果未知的输入不补发 `input`（控制回执保持 `unknown`）。新模型步骤消费回执，取消任务不产生待消费回执。仅等待后台任务时启用两小时无原生事件上限：进入等待时启动，每个原生事件重置，恢复执行时取消，再次等待重新计时；超时先逐项输出剩余任务的终态，再结束会话。运行中的工具和未答问卷没有此上限，由用户停止。时限可通过 `serve` 的测试选项注入。

用量只计算主 Agent，未缓存输入不包含缓存读写。上下文来自 OAR `contextUsage`。pi 费用取消息的 `usage.cost`；Claude 费用只在能从累计费用分离主 Agent 时填写，不能区分的省略。生成耗时不包含工具执行时间。原生程序没有提供的指标省略，不补零。

## 权限与发现

`--probe <runtime>` 查询安装、版本和能力，不打开模型会话。`permissionMode` 根据 OAR 0.157.0 源码确定：Claude 默认 `bypass`；pi RPC 为 `prompts_denied`；其他运行时或显式权限参数为 `native`。

安装检查移除 `KK_IPC_ADDR` 和 `KK_EXECUTION_HANDLE`，只有打开原生会话才显式传入。未安装时报告 `installed:false`；可执行文件存在也要检查 `supported`。除 OAR 的版本要求外，pi、Antigravity 和 Qoder 排除预发布版；OpenCode 仅接受 1.x ≥ 1.18.30 或 2.x ≥ 2.0.27。探测时仅 Muse、Claude ≥ 2.1.274、Codex ≥ 0.107.0 在版本受支持时报告问卷能力。若 OAR 未声明支持追加输入，OpenCode 2.x ≥ 2.2.7 报告 `steer:handshake`，要以实际 `session` 帧为准。

pi 的 `extension_ui_request` 只有 UI 请求 ID，没有工具调用 ID；OAR 对 select/confirm/input/editor 自动回复 `cancelled:true`。pi-base 权限拦截返回 `block:true,reason`，拒绝原因进入工具结果正文，没有专用的结构化权限原因。因此 bridge 不通过标题、正文或时间邻近关系猜测对应工具，也不伪造 `cancelled`；工具失败仍按原生 `isError` / OAR 结果展示。

`--list-models <runtime> <cwd>` 使用绝对工作目录查询模型，给 OAR 8 秒时限，结果为 `OK`（含 `models`）、`UNAUTHENTICATED` 或 `UNSUPPORTED`。`--inventory <runtime> <cwd> <kind>` 查询原生目录。目录读取可能加载扩展或访问配置的服务，不能把它当作纯安装探测。

## 构建与验证

使用 Node 24 执行 `npm run build`、`npm test`、`npm audit`。构建保留实际打包依赖的 LICENSE/NOTICE，并单独生成携带的 Bottega CLI。测试在隔离 HOME 中使用脚本运行时、fake Claude 和真实 pi CLI 加离线 provider，不使用账户或付费接口。优先使用 PATH 上的 pi；没有安装时使用 lockfile 中 pi-coding-agent 的 CLI，不跳过场景。

真实运行时的手动核验入口为 `node manual-check.mjs <pi-base只读副本> <pi可执行文件> <Claude可执行文件>`。先在仓库外临时目录准备 pi-base 源码与依赖的只读副本，不能指向正在开发的源目录。脚本为每个场景创建并清理独立 HOME；pi 使用离线 provider，Claude 的 Messages API 只监听本机环回地址，并禁用遥测与更新。默认测试不运行该手动入口。
