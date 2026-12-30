# Local Agent Driver

Local Agent 把回合交给执行环境（Environment）上的原生程序，如 Claude Code 或 Codex。程序自己调用模型和工具，Daemon 托管进程。[Local 驱动](../../../server/harness/agent-local/pom.xml) 将原生事件写入 Server 的对话记录，支持 Fork，并声明空闲压缩由原生程序完成（`id = "local"`，`IDLE_NATIVE`）。

例如，原生程序改完 README 后连接中断，Server 可能还没收到结果。恢复连接时先查原执行的日志，从上次保存的位置继续读，不能因为没看到回复就再发一次启动请求。

```mermaid
---
title: 断线对账
---
flowchart TD
  A["认领后台工作"] --> B["挂接原运行"]
  B --> C{"已有启动意图？"}
  C -- 有 --> D["核对回执与事件"]
  C -- 无 --> E{"确认未启动<br>且仍有资格？"}
  E -- 是 --> F["先记意图再启动"]
  E -- 否 --> G["不发启动请求"]
```

[LocalTurnWorker](../../../server/harness/agent-local/src/main/java/fun/fengwk/kkstudio/harness/local/LocalTurnWorker.java) 每次认领都从挂接开始。即使在写下意图后、发包前崩溃，也按可能已经发出处理。

## 支持的原生 Runtime 与架构边界

整体协作覆盖纯协议驱动（[`server/harness/agent-local`](../../../server/harness/agent-local/pom.xml)）、Platform 持久化对账、Protobuf 协议（[`local_agent.proto`](../../../server/platform/daemon-server/src/main/protocol/local_agent.proto)）与 Daemon Bridge（[`environment/localagent-bridge`](../../../environment/localagent-bridge/README.md)）：

- **环境绑定**：Agent 必须指定环境，执行目标必须与绑定一致。可选类型见 [Bridge 接入目录](../../../environment/localagent-bridge/runtime-ids.json)。主机实际安装、版本、工作目录和握手决定本次可用能力；不跨环境替换同名程序。
- **配置与并发边界**：`nativeAgent` 仅允许用于 `claude`，`launchArgs` 禁止用于 `pi`、`dsh` 和 `bottega`。回合准备结果（运行时设置、版本、能力和平台说明）保存在 `local_thread_binding` 的 `preparation` 列；同一行的其他列记录最近可复用的原生会话及其历史位置。首轮运行中即可展示准入能力，会话握手后按实际能力提供插话与问答。
- **启动限制**：Server 先检查各输入值、`freshSessionPrefix` 与 `appendSystemPrompt` 合计是否超过 **256 KiB**（UTF-8）。Daemon 对整个启动计划按 Protobuf 编码大小执行 **256 KiB** 上限，因此预检通过的请求仍可能因附加字段超限被拒绝。每台宿主并发会话数默认 **4**（允许范围 `1–128`），只计入尚未终止的存活运行。
- **任务调度**：使用 `LOCAL_EXECUTION` 后台任务（必须满足环境亲和、锁 `rank = 30`），单次认领最多消费 **128** 条事件。Worker 在持有租约期间定期续租，停机前移交已认领任务，并在发出外部控制请求前复核租约资格。

本地平台提示包含 `kk-cli` 用法、不信任其他分支内容及任务回执的规则，以及已知的操作系统、架构和工作目录。提示不列 Session、Thread、空间或环境身份，也不枚举 MCP 或插件。需要实时信息时用 `kk-cli` 查询，Platform 按原生运行锚定的活跃执行和发起人授权，提示本身不授予权限。

Local 保留原生运行时自己的技能发现，不向系统提示追加项目技能或环境技能包清单。[回合准备](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/task/TurnPreparation.java)对已绑定环境的 Local 执行按当前身份和 Agent 权限组装 `platformPrompt`，不依赖 Builtin 工具声明。至少一条公开命令可用才提示通过 `kk-cli --help` 查看命令、`$KK_CLI_SKILL` 查内置指南。有读取权限才提示 `kk-cli skill list`；没有可用命令仍保留环境和安全提醒。Kimi 必须支持 KAP，Antigravity 由原生握手决定。断线重连不能重新投递输入。

选择模型时，`GET /api/harness/threads/{threadId}/local-models?agentId=…` 在授权后向当前工作目录所在的 READY Daemon 查询；返回 `OK`、`UNAUTHENTICATED` 或 `UNSUPPORTED`。列表给出原生模型选择值和运行时提供的推理档位，可带禁用原因。宿主未就绪时不能查询；原生程序未登录时应在该宿主授权，不从云端模型目录替换。

## 至多一次 `START` 与断线对账机制

回合 Driver 使用 `Attach`、`Start`、`Abort`、`Answer`、`Approve`、`Steer`、`StopJob`；原生压缩在 Daemon 协议中使用 `compact` 动作，协议另有探测、模型列表与清单查询。回合对账区分 `UNKNOWN`、`NOT_STARTED`、`ACCEPTED`、`RUNNING`、`LOGICAL_END` 和 `EXITED`：

1. **先 `ATTACH` 对账、至多一次 `START`**：Worker 连上目标 Environment 后先向 Daemon 发 `ATTACH` 查现场。只有在从未发过启动请求、当前授权有效、实例与路由代次匹配且现场无任何历史或退出事实时，才先落盘启动意图再发送至多一次 `START`。若曾发过但未收到确认，则在原路由上发 `ATTACH(seal=true)`，要求阻止迟到的启动请求并核对未启动证据（`DEFINITIVE_REJECTION` / `SEALED` / `PRE_PROCESS_FAILURE`），绝不盲目重发。
2. **逻辑结束 ≠ 进程已退出**：模型回复完毕进入 `LOGICAL_END` 后，只有收到 Daemon 的正向进程退出回执才确认 `LOCAL_EXECUTION` 物理退出；用户点停止时驱动在可证明尚未物理启动时同事务清理记录，否则**保留并同事务唤醒 `LOCAL_EXECUTION` 任务**（清除退避等待）持续对账，直到拿到真实退出证明。
3. **固定轮询与退避窗口**：本次有进展，或同代次健康运行、历史完整且没有控制结果待确认时，**500 ms** 后复查；否则按 `1 / 2 / 4 / 8 / 16 / 30 秒` 退避。

### 日志还能从哪里接回

Daemon 的启动窗口是 **5 分钟**，数据库与宿主机时钟差应 ≤ **10 秒**。每台宿主最多保留 **128** 条运行记录，保留窗口 **24 小时**。这不是同时运行的会话数。每条记录的元数据上限 **4 MiB**；常规控制请求共用 **32** 个名额，整次中止（Abort）另留一个，审批决定不计入。

- **积压**：[事件日志](../../../environment/internal/localagent/turn_events.go)只保留 **1 MiB** 事件体。非终态事件将挤掉未确认内容时，正常运行的 Daemon 最多等 **2 秒**，只有确认游标（ACK）推进才重置等待额度。之后可以裁剪未确认事件，不能承诺保留窗口内一定能读全。
- **缺口**：代次不符或历史不完整时不拼接事件。已有终态或退出证据却没有可重放尾段时，尚未结束、未停止且非 `PLAN_CONFLICT` 的运行以 `HISTORY_GAP` 收尾；退出仍需单独确认。
- **持久化失败**：[Daemon 日志](../../../environment/internal/localagent/journal.go)依次追加事件、发布元数据、删除过期段。保存失败会影响整个 Local 服务，直到 Daemon 重启：运行控制返回 `JOURNAL_UNAVAILABLE`，事件读取与 ACK 也停止。探测、模型与清单查询走独立分支。此错误不是未启动证明。

### 只停一个后台任务

原生后台任务（Job）与整次运行分开控制。页面按操作权限显示停止能力；会话须支持 `stopJob`，目标还须声明 `stoppable`，否则驱动拒绝并返回 `JOB_STOP_UNSUPPORTED`。

1. 驱动为目标登记 `PENDING` 并唤醒 Worker，页面显示停止中，不结束其他任务。
2. [控制日志](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/local/PostgresqlLocalTurnJournal.java)在宿主调用前先提交 `UNKNOWN`。失联不重发；明确拒绝或不支持则移除标记，接受只记 `SENT`，不代替任务终态。

仅剩原生后台任务时，[Bridge](../../../environment/localagent-bridge/convergence.mjs) 进入等待。没有待审批请求且连续 **2 小时**没有原生事件，Bridge 尝试以 `TIMED_OUT` 停止这些任务。停止成功时运行以 `completed / idle_timeout` 结束，停止失败则以 `failed / stop_failed` 结束。恢复生成会取消等待计时。

## 流式投影、历史交接与原生交互

### 恢复运行还是复用会话

一次执行的 `TurnIdentity.controlId` 保持不变，每次启动原生进程另行分配运行 ID（`local_execution.id`）。运行记录通过 `thread_id` 与 `launch_entry_id` 定位，不以执行身份作主键。后台任务、Daemon 控制、日志、流式 `generationId` 和 `LOCAL_EXECUTION` 退出记录都使用运行 ID；执行授权登记与 RelayGrants 使用冻结身份中的 `controlId`。通用退出记录的 `turn_start_entry_id` 引用原生启动或压缩的历史锚点，由锚点解析发起人及执行身份。`runId` 和 `controlId` 在 HTTP 与 JSON 中是正十进制字符串，在 Local Daemon 协议对应字段为 `int64`；`nativeSessionId`、原生调用标识和 Daemon 控制 `request_id` 仍是不透明字符串。

运行结束或停止后，Server 在确认进程已退出或从未启动时，一并删除 `local_execution` 和对应的 `LOCAL_EXECUTION` 工作。用户放弃等待不算确认退出。删除后再提交该次运行的问卷答案，返回 `409 LOCAL_QUESTION_NOT_ACTIVE`。空闲时续接和压缩读取 `local_thread_binding`，不依赖执行记录。

**恢复同一次运行**核对运行 ID、执行代次和连续的事件序号。挂接使用原启动时冻结的执行、控制与环境所有者身份；这只用于核实原运行，不能借此获得新的启动资格。原生工具结果按运行 journal 内的事件序号、`streamEpoch` 和原生调用 ID 关联持久化的数字结果 ID。结果、映射、检查点和游标同事务提交，提交后才 ACK；ACK 丢失可在重连后补发。新启动和插话投递按发起人的当前权限复核，撤权触发停止；仍须核对在途事件和退出。

**复用原生会话**比较本次启动节点（`NATIVE_LAUNCH`）之前的历史切点（忽略尾部控制条目）与成功退出后保存的绑定 head。因此同一分支的后续运行可以复用原生会话，另开分支不会直接沿用原分支的原生会话。

### 忙时插话

追加消息按命令序号投递。Steer 只是运行期间的投递方式，回执不等于消息已进入历史。

- **已送达**：保留回执，不再投递这条消息。原生 `input` 帧确认使用后，才把用户消息关联到实际处理它的回合。
- **明确未送达**：消息留在队首，后面的短消息也不能越过它。下一次可接纳输入时按原顺序处理。
- **送达结果未知**：只查询原请求的回执和事件，不重发，也不投递后续消息。原生运行结束时仍无法确认，就保留原消息并标明 `LOCAL_INPUT_UNCERTAIN`；持续返回 `DELIVERY_PENDING` 不阻止处理终止事件。

### 停止与异常收尾

停止与撤权通过步骤投影器收尾，保留已生成文本和工具结果，未完成工具标记取消，存活任务写取消通知。等待期间没有打开步骤也会停止本地运行；物理退出确认前仍保留退出围栏。原生压缩被显式停止时，驱动在压缩区间内补取消错误（已写入原生压缩结果则不重复写），以 `STOPPED` 的 `COMPACTION_END` 收尾，Runtime 直接采用该边界。原生进程未经停止请求自行中止时（如 Daemon 关闭 bridge）同样保留已生成内容，步骤以 `CANCELLED` 结束。检查点在同一事务中随 journal 保存；账号资格查询读取检查点内的 `waiting` 识别等待中的本地运行，检查点内的 `ended` 由 `terminal_status` 派生而不重复保存。

原生帧逐条校验。批尾写检查点时只合并同一步内本批连续的同类非空文本片段，不跨工具、控制帧、缺口或恢复边界，不改变事件和游标。运行中的步骤从检查点生成文本、思考和原生工具快照，保持源顺序；步骤之间不报告 generation。后台任务等待状态及任务清单来自 Driver 的存活执行，THREAD Work 不会为其规划额外步骤。

本地子执行的最终报告取最后完成步骤的助手文本，允许该助手消息之后紧跟原生工具结果；不会把工具结果当作报告。

帧格式错误、字段超出历史可保存的范围，或确认了未在等待的插话，都是协议错误：在当前事务中写 `LOCAL_PROTOCOL_ERROR` 并设置原生中止标记，后续事件只推进游标，进程退出仍由 Daemon 确认。帧内字符串值与自由数据中的 NUL 转为 U+FFFD，协议标识字段（`streamEpoch`、`callId`、`requestId`、`nativeSessionId`、`jobId` 等）含 NUL 按协议错误拒绝；准备结果中来自环境的平台说明与探测版本里的 NUL 同样替换为 U+FFFD。

### 历史写入与交互条件

[事件写入器](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/local/LocalTurnEventWriter.java)提交失败时，Worker 不 ACK 新游标，后续仍从已提交位置挂接，不重新执行工具。批次按事件 JSON 的 UTF-8 字节累计，已有一条后再加下一条会超过 **1 MiB** 就留到下批。

| 能力 | 设计机制与硬上限 |
| --- | --- |
| **步骤事件与事务** | Bridge 帧经纯投影器转为步骤动作；其帧格式与 Daemon `local-agent` 能力协商分开。每批最多 128 条事件，在一个事务中写历史、检查点和游标，提交后 ACK 最后游标。启动写 NATIVE_LAUNCH，不写 TURN_START；新建原生会话时先写基线 SYSTEM。收到首个模型步骤后，主模型每次响应分别写 TURN_START、助手消息、顺序工具结果和 TURN_END；任务回执写 JOB_RESULT，不创建命令或请求 Work |
| **原生会话复用与历史交接** | 仅在上次成功且确认退出、且以下信息（分支、会话、用户、Agent、环境、工作目录、准备结果与配置指纹、历史指针）完全一致时才复用 `nativeSessionId`（停止回合时清空绑定）。配置变化后不续接旧会话；历史头节点或配置变化后不能压缩旧会话。新建原生会话时自动摘取最近 ≤ **6** 条文本（每条 ≤ **600** 字符；任务通知按模型可见文本计入，`history.md` 同样包含）包裹 `<handoff_context>`，并生成受管 Temp `history.md`（缺失直接拒绝启动） |
| **忙时插话（Steer）** | 需能力探测与会话握手双确认，单条文本 ≤ **16 KiB**。Daemon 在投递前明确拒绝时（如附加附件路径后超过 **16 KiB**），插话保留在队列中，作为下一轮输入。投递结果未知时不自动重发 |
| **原生问答与手动 `/compact`** | 待处理问卷同时携带执行 ID `controlId` 与运行 ID `runId`；前者标识活动执行，后者用于定位问卷提交及回执。空闲原生 `/compact` 仅在可复用同一 `nativeSessionId` 时开放，不建子线程，成功后写入 `NATIVE_COMPACTION` 并推进绑定 head |

## 问卷提交与工具审批

### 问卷：区分题号、问卷和提交

[帧解码](../../../server/harness/agent-local/src/main/java/fun/fengwk/kkstudio/harness/local/LocalStepProtocol.java)要求同一问卷内 `questions[].id` 唯一，连 NUL 替换成 U+FFFD 后才重名也算协议错误。即便已保存的问卷含重复题号，[提交服务](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/local/LocalInteractionService.java)也拒绝 `answered`，不能让两个答案合并成一项；`declined` 不读取题号。

`POST /api/harness/threads/{threadId}/local-turns/{runId}/question` 接收 UUID `requestId`、原生 `questionId` 和 `answer`。`answer` 为 `{"kind":"answered","answers":{…}}` 或仅含 `{"kind":"declined"}`。作答至少包含一项已知非秘密题目，按题目标识索引，值可含字符串 `text` 或字符串数组 `selected`。答案规范化 JSON ≤ **16 KiB**。每次运行最多 **32** 个作答请求，超过次数返回 `409 LOCAL_ANSWER_REQUEST_LIMIT`。这是 Server 计数，并不保证 Daemon 的共享控制额度仍有空位。

运行记录仍在时，相同请求 ID、问卷和答案返回原回执；同键不同内容或已有未被拒绝的提交返回 `409 LOCAL_QUESTION_ALREADY_ANSWERED`。回执 `PENDING` 或 `UNKNOWN` 不等于送达，`ACCEPTED` 表示已接受；`REJECTED` 要看 `resultCode`，问卷关闭或授权检查未通过也能在投递前拒绝。已尝试投递的答案只查回执，不再次作答。新提交遇问卷已结束时重新读取待办，不把旧答案发给新问卷。

### 审批：允许或拒绝一次工具调用

运行环境支持由 KK Studio 审批时，原生程序执行需要批准的工具前会先请求用户决定。哪些工具需要批准由原生程序按自身规则判断，例如 Codex 沙箱内允许的命令不会询问。

- **何时启用**：运行时声明支持，且 `launchArgs` 没有自带 Claude 权限参数（`--permission-mode`、`--permission-prompts`、`--settings` 及跳过权限的参数）。启动时若已开启免审批（YOLO），本次运行不启用审批；压缩不执行工具，也不启用。
- **运行中切换 YOLO**：启用审批的运行中打开 YOLO，之后到达的请求自动允许，已经展示的请求仍等用户决定。启动时已开启 YOLO 的运行不会因关闭开关而恢复审批，从下一次运行起生效。
- **提交决定**：`PUT /api/harness/threads/{threadId}/local-turns/{runId}/approvals/{approvalId}`，只有本次执行的发起人可以提交。必填 UUID `decisionId` 和 `decision`（`ALLOW` 或 `DENY`）。可选 `reason` 仅在拒绝且非空白时使用，最多 **1024** 个 UTF-16 代码单元，不能包含 NUL。审批仍存在时，同一 `decisionId` 加相同允许或拒绝选择为无操作重放（不比较也不更新理由）；已提交后换键或改变决定返回 `409 LOCAL_APPROVAL_ALREADY_DECIDED`，请求已关闭返回 `409 LOCAL_APPROVAL_NOT_ACTIVE`。
- **送达**：待处理请求与决定保存在 `local_execution.journal.approvals`，原生程序报告关闭后删除。与插话不同，回执丢失时 Worker 可以用新的控制请求 ID 再发同一决定，目标仍是原 `approvalId`。每次认领最多发送 **16** 个决定。CLI 交互使用服务端分配的 `interactionId` 绑定待办，不用原生审批 ID 作为平台标识。原生程序明确拒绝该决定时，卡片重新开放并显示错误。

子 Agent 发起的请求使用同一流程，卡片标明来源。等待审批期间不计算后台任务的空闲超时。

## 查看子 Agent 的执行过程

原生子 Agent 由 Claude Code、Codex 等程序自行调度。KK Studio 只保存它们的文字、思考和工具调用供查看，不为其创建 Thread。这些内容不进入模型上下文、压缩或历史交接，也不参与判断对话是否结束。

- **入口**：启动子 Agent 的工具卡片（同步）或后台任务卡片（异步）。原生程序没有发出过程内容时不显示入口。
- **读取**：`GET /api/harness/threads/{threadId}/local-subagents` 列出子 Agent；`GET …/local-subagents/content` 按 `runId`、`subagentId` 和 `afterRevision` 增量读取。可见范围与所属对话一致。
- **保存**：`local_subagent` 与 `local_subagent_item` 在执行记录清理后仍保留，随 Thread 删除。运行结束时仍未报告状态的子 Agent 记为 `UNKNOWN`。

[Bridge 的展示限额](../../../environment/localagent-bridge/subagents.mjs)不限制原生程序实际调度的数量：

| 触发条件 | 页面能看到什么 |
| --- | --- |
| 每个子 Agent 内容超过 **1 MiB** 或本次运行合计超过 **4 MiB** | 停收该子 Agent 的内容，标明不完整，仍更新状态。第一次就超出字节预算也会占用一个展示名额 |
| 已公布 **64** 个子 Agent | 新子 Agent 不再公布，第 65 个没有详情入口，也不会单独显示截断提示 |
| Daemon 积压事件体加新 `subagent_item` 正文超过 **512 KiB** | 正常可解析的条目改发 `subagent_dropped`，Server 将对应记录标为不完整 |

Codex 的主 Agent 可能先于子 Agent 结束。Bridge 根据子会话自己的开始与结束事件继续等待，并把仍在运行的子 Agent 显示为后台任务。Codex 不支持单独停止这类任务，只能停止整个对话；子 Agent 完成后，Codex 不会自动让主 Agent 继续。

使用第三方模型时，不要在 Codex 配置中开启 `multi_agent_v2`。该模式把子 Agent 的任务放在加密内容字段中，模型服务若不支持该字段，子 Agent 就收不到任务。

## 平台说明与消息结构

[Local 驱动](../../../server/harness/agent-local/src/main/java/fun/fengwk/kkstudio/harness/local/LocalAgentDriver.java)对规范化准备结果和本次覆盖设置计算配置指纹，平台说明参与计算。新建原生会话时在 `NATIVE_LAUNCH` 前写仅含 `platform` 的 `SYSTEM` 基线，复用和压缩运行不写；用户消息保留原文。CodeBuddy 和 Devin 通过带 `system-reminder` 标签的 `freshSessionPrefix` 接收说明，压缩时不发前缀；其余运行时用 `appendSystemPrompt`。历史交接追加在初始前缀之后。

本地步骤与云端共用消息结构：工具调用写入助手消息的 ToolCall 内容，结果写入独立 TOOL 消息，不保存旁路摘要。共享历史保留执行工具细节；SYSTEM 正文仍由段落所有者规则控制，普通历史只显示段落名称与字节数。

## 原生启动参数与追加提示词

`launchArgs` 是传给原生程序的参数数组，不经过 shell 展开。保存配置成功不代表原生会话一定能启动，检查分三个阶段：

1. **保存 Agent**：Platform 的 `AgentConfigValidator` 校验运行时选项。只有 Claude 支持 `nativeAgent`；pi、dsh、bottega 禁止非空 `launchArgs`；绑定的环境必须由 Agent 所有者持有。
2. **接纳执行**：Server 通过 `DriverRegistry.validate` 调用驱动的 `validateSettings`，检查本次执行设置。
3. **启动会话**：[Bridge](../../../environment/localagent-bridge/runtime.mjs) 按实际安装版本检查能力。设置了 `nativeAgent` 时，Bridge 拒绝用户同时传入 `--agent` 或 `--agent=…`，并在参数末尾追加所选角色。OAR 0.159.1 在启动时拒绝与其管理的参数冲突的选项。

下表列出平台追加文本的传递方式和相关限制。提示词参数的拒绝规则也适用于 `--参数名=值`。

| 运行时 | 平台追加文本通道 | 用户参数位置与提示词限制 |
| --- | --- | --- |
| Claude | 私有文件 `--append-system-prompt-file` | 用户参数在提示词参数之后；拒绝 `--system-prompt`、`--system-prompt-file`、`--append-system-prompt`、`--append-system-prompt-file` |
| Qwen | `--append-system-prompt` | 用户参数在其后；拒绝 `--system-prompt`、`--append-system-prompt` 及其 camelCase 形式 |
| Qoder | 私有文件 `--append-system-prompt-file` | 用户参数在其后；拒绝与 Claude 相同的四项提示词参数及其 camelCase 形式 |
| Codex | `thread/start`、`thread/resume` 的 `developerInstructions`；读取有效配置中的 `developer_instructions` 后与平台文本拼接 | 参数在 `app-server` 的默认配置参数之后、`--listen` 之前；`config/read` 缺少有效配置或已有指令不是文本时拒绝追加 |
| OpenCode | 私有 instructions 文件，追加到 `OPENCODE_CONFIG_CONTENT.instructions` | 用户参数在 `acp` 之后；已有 `instructions` 必须为数组，原条目保留。2.x 需至少 2.0.30 才支持追加 |
| Antigravity | ACP 会话元数据 `antigravity.systemPrompt.append` | 用户参数在 ACP 启动参数之后；原生握手未声明追加能力时明确拒绝 |
| Kimi | KAP 创建及恢复请求的 `append_system_prompt` | 用户参数在 `web --json --host … --port …` 之后；2.7.3 起或符合要求的 Botiverse 版本先探测 KAP。回退到 ACP 时拒绝追加请求 |
| Factory | `droid.initialize_session` 的 `systemPrompt.append`（`preset=droid`） | 用户参数在 `exec` 协议参数之后；`droid.load_session` 不接受提示词，恢复时 Bridge 省略追加选项，沿用原提示词 |
| Grok | ACP initialize 元数据 `rules` | 用户参数位于 `stdio` 前；恢复时不能单独追加，Bridge 省略追加选项，沿用已保存的文本 |
| Muse | MSP 会话 `config.developerPrompt` | 用户参数追加到 serve 启动参数；fork 不接受提示词变更时明确拒绝 |
| CodeBuddy | 新会话输入前缀 | 用户参数在 ACP 参数之后；拒绝与 Claude 相同的四项提示词参数及其 camelCase 形式 |
| Devin | 新会话输入前缀 | 用户参数在 ACP 参数之后；不支持 `appendSystemPrompt` |
| pi | `--append-system-prompt` 指向私有提示词文件 | 不接受用户启动参数 |
| dsh | 当前 Agent 作用域内的 `oar:system-prompt` 段落 | 不接受用户启动参数 |
| bottega | 会话的 `instructions` 字段 | 不接受用户启动参数 |

## 回归入口

- 修改控制重放时，对照 [Worker 测试](../../../server/harness/agent-local/src/test/java/fun/fengwk/kkstudio/harness/local/LocalTurnWorkerTest.java)中的丢 ACK、失租与代次变化，以及[单任务停止测试](../../../server/platform/runtime/src/test/java/fun/fengwk/kkstudio/platform/harness/local/LocalJobStopPostgresqlTest.java)中的不确定回执。
- 修改展示或问卷时，用[子 Agent 边界测试](../../../environment/localagent-bridge/subagents.test.mjs)区分字节预算和名额，用[作答测试](../../../server/platform/runtime/src/test/java/fun/fengwk/kkstudio/platform/harness/local/LocalInteractionServiceTest.java)区分重复题号和不同题目选择同一答案。

## 参考文档

- [Harness Environment](environment.md)：Environment 原子能力目录、JSON Schema 唯一源与协议硬限额
- [连接与能力架构](../../connection-and-capabilities.md)：跨角色长连接拓扑、先中继后 P2P 切换、PDP/PEP 授权与能力协商

---

上级：[Harness](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
