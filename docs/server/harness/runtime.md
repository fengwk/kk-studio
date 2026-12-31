# Harness Runtime

用户发出「把 README 的启动命令改对」后，可能先看到文件内容，再收到修改审批，最后才看到答复。[Harness Runtime](../../../server/harness/runtime/pom.xml) 把这次请求记在一条对话分支上。即使中途换了处理任务的 Server 节点，也能从历史和待办记录判断该等人、等工具，还是继续请求模型。

## 从输入到答复

会话（Session）保存一棵只追加的历史树，每个节点（Entry）通过 `parentEntryId` 指向父记录，只有 `ROOT` 没有父节点。对话分支（Thread）持有 `headEntryId`，从这个指针沿父链回到根，就能找到本分支的历史。追加记录只推进当前分支的指针。

**一次请求可以触发多个回合（Turn）。** 以下以内置驱动（Builtin）为例。每个普通模型回合以 `TURN_START` 开始，由输入（`INPUT`）或续写（`CONTINUATION`）触发一次模型调用。模型调用最终失败时记录失败并闭合，不执行工具。成功时处理这次响应发起的零到多个工具调用。每项工具都有结果后才正常闭合；工具失败也是结果，下一回合可以据此调整方案。模型调用内部的重试是尝试（Attempt），不等于拿到响应后再续写。

每个回合由各自的 `TURN_START` 节点 ID 标识。`TURN_END.turnStartEntryId` 必须指向本回合的开始节点。`continueModel=true` 表示本回合已经闭合，还需要开启下一回合。比如，没有插话或后台结果到达时，一次请求可以触发三个回合（省略系统配置等记录）：

| 回合 | 分支上依次追加的内容 | 后续动作 |
| --- | --- | --- |
| 读文件（`INPUT`） | `TURN_START`、用户消息、助手请求 `read`、文件内容、`TURN_END` | 结束节点的 `continueModel` 为真，安排续写 |
| 改命令（`CONTINUATION`） | `TURN_START`、助手请求 `edit`，批准并执行后追加工具结果和 `TURN_END` | 续写沿用本次执行身份，把修改结果交给模型 |
| 答复（`CONTINUATION`） | `TURN_START`、助手说明改了什么、`TURN_END` | 无需继续时结束本次执行 |

**历史回合和执行身份是两种不同的标识。** 接纳新执行时分配 `TurnIdentity.controlId`，续写沿用它，不能用它区分上表中的三个回合。执行身份冻结发起人、空间、Agent 引用（含所有者和驱动），以及可选的执行位置（环境、环境所有者和工作目录）。委派链从根 Agent 到父 Agent，非委派执行为空。模型、提示词、工具与子 Agent 在规划模型调用时读取，不冻结在执行身份里。

### 接口与历史中的标识

Session、Thread、Entry、工具调用记录和执行代次等业务 ID 在 Java 中为 `Long`、在 PostgreSQL 中为 `bigint`，在 JSON（含历史载荷）、HTTP 路径和工具参数边界使用规范正十进制字符串，不传 JSON 数字。命令幂等键、`stopRequestId`、`decisionId`、`submissionId` 和通知 ID 仍是 UUID；模型自己的工具调用 ID 与原生程序的会话、任务、请求 ID 是不透明字符串。平台从认证或活跃执行解析调用者，通过端口复核访问；内核不接收账号主体、CLI 票据或部署身份。

首次接纳时核对 `expectedHeadEntryId`，不在每个回合重复保存该指针。追加输入沿用当前控制目标。输入回执按命令序号区分追加请求；追加重放先按原请求指纹和提交者返回原回执，不读取当前模型或设置，同键不同内容或提交者返回 `IDEMPOTENCY_KEY_REUSED`。

消息、工具调用所在的助手回复和工具结果都用 `MESSAGE` 记录。审批期间，待决定的是工具调用，历史里还没有修改结果。每个节点保存从根累计的 `path_turn_count` 和 `path_tool_call_count`，读取路径计数时无需遍历整棵树。

### 不计入模型回合的边界

原生启动记录带有执行身份时，身份中的 Agent 必须与启动设置中的 Agent 相同。压缩和原生启动不是模型回合。它们各自成对记录，不增加回合计数，也不伪造用户消息或助手答复：

| 事件 | 开始 | 结束 | 说明 |
| --- | --- | --- | --- |
| 上下文压缩 | `COMPACTION_START` | `COMPACTION_END` | 摘要所需的模型调用只计入压缩子 Thread |
| 本地 Agent 启动 | `NATIVE_LAUNCH` | 首个 `TURN_START`，或 `NATIVE_TERMINAL` | 收到原生程序开始模型步骤的证据后才写 `TURN_START` |

`NATIVE_LAUNCH` 保存本次用户输入。随后出现 `TURN_START` 时，同一输入写成正式的用户消息，以后只读取该消息；没有进入回合就结束时，输入仍从启动节点读取。`NATIVE_TERMINAL` 保存结局、错误和尚未得到答复的追加输入。模型上下文、交接、附件和 Fork 共用这套读取规则，因此用户消息不会丢失或重复。

历史还会记录设置、通知和失败尝试等事件。没有打开的回合时，用单个 `STOP` 节点记录停止边界，不调用模型，也不增加回合计数。完整定义见[节点类型](../../../server/harness/runtime/src/main/java/fun/fengwk/kkstudio/harness/api/history/EntryType.java)、[启动原因](../../../server/harness/runtime/src/main/java/fun/fengwk/kkstudio/harness/api/entry/TurnStartReason.java)和[结束原因](../../../server/harness/runtime/src/main/java/fun/fengwk/kkstudio/harness/api/history/TurnEndReason.java)。

## 不可变历史树（Session 与 Entry）

同一 Session 的公开分支都是独立的 `USER` 执行根。`main` 只是首条分支的初始名称，改名和删除规则相同。Session 和分支的[名称规范化](../../../server/harness/runtime/src/main/java/fun/fengwk/kkstudio/harness/api/session/Names.java)先把连续 Unicode 空白折叠成单空格再去掉首尾空格，结果须为 1–256 个 Unicode 码点。`renameBranch` 要求非空白 `expectedName`，按执行树 → Session → Thread 加锁后逐字比较原名，不符报 `STALE_VERSION`。规范化的新名与当前值相同不写入，否则与同 Session 其他根重名报 `THREAD_NAME_CONFLICT`，成功则分支版本加一，不移动历史指针。

如果想保留原方案，再从读完文件的位置试另一种改法，公开分支操作要求切点是来源用户根分支当前路径上的 **`TURN_END`**。不能选中间的工具调用、另一条分支独有的记录或任意消息，否则返回 `INVALID_TURN_END`。创建分支并立即提交首个回合时，若以预期的当前指针为切点，指针已经变化则先报 `TURN_HEAD_CHANGED`。

- **Branch** 在同一 Session 新建独立的 Thread，初始指针指向切点。两条分支共享此前的 Entry，之后各自追加。共享历史不会接管原分支的续写任务。
- **Fork** 新建 Session 和根分支，只复制切点（当前路径上的已闭合 `TURN_END`）处的可共享有效上下文，分配新 ID 并重建父链与节点间引用。

Fork 遇到已完成的摘要压缩时，复制从最新完整摘要 `cutEntryId` 所属完整回合（含该回合）到 Fork 切点的有效后缀（跳过原生压缩区间），并沿保留压缩区间的 `cutEntryId` 逆序补齐引用的先前完整回合；已被摘要覆盖的中间对话不恢复，每个保留回合前紧邻的回合间通知与 `SETTINGS` 一并保留。

复制后，压缩 `cutEntryId` 必须对应某个已复制的前序 `TURN_END`，`TURN_END.turnStartEntryId` 与工具结果 `assistantEntryId` 等引用也必须落在复制集合内，否则整个 Fork 失败回滚。工具调用与结果可保留；执行中的任务、排队命令、父子等待关系、原生压缩区间、私有系统内容（如 `SYSTEM` 正文）和原执行身份不复制。

子任务继承父执行的发起人、所属空间、环境与工作目录，委派链在父链末尾追加父 Agent。续用已结束的子分支保留其私有历史，但和新建分支一样，按本次工具调用生成新的 `controlId`，以子分支当前指针接纳输入并冻结新身份。只有向仍在运行的任务追加消息才沿用原身份。

模型请求中的子 Agent 名单按环境过滤，接受与派发时再次核对当前 Agent 的最新环境绑定。

历史父链与执行父子关系用途不同。`task` 创建的子代理有自己的历史，父分支通过持久化的等待记录（Join）接收报告。停止父分支会影响执行后代，不会沿共享历史停止独立分支。

## 分支状态与命令邮箱

用户通过 `POST /api/harness/threads/{threadId}/turns` 向执行根分支提交非空 `contents`，请求头 `Idempotency-Key` 使用 UUID。Start 提供 `expectedHeadEntryId`、`agentId` 和可选 `modelOverride`；Append 只提交 `controlId` 和内容，不能附带 Start 字段。`modelOverride.type=BUILTIN` 要求 `modelId`（模型或模型组 ID），可选 `variant`；`type=LOCAL` 至少指定原生模型选择值 `model` 或推理强度 `effort` 之一。回执返回 `sessionId`、`threadId`、`commandSequence` 和 `controlId`，表示输入已接纳而非模型已完成。相同幂等键先查回执，未命中才在锁内判断能否接受：

- **开始（Start）**：预期历史指针不符返回 `TURN_HEAD_CHANGED`。根分支未空闲，或执行树中仍有未确认退出的执行，返回 `TURN_BUSY`。
- **追加（Append）**：只接受 `RUNNING` 或 `WAITING` 状态下当前发起人对同一 `controlId` 的追加，否则返回 `TURN_TARGET_INACTIVE`。

### 回执之后何时处理插话

分支的命令邮箱接收用户消息（`USER_MESSAGE`）、定制消息（`CUSTOM_MESSAGE`）和系统通知（`NOTIFICATION`）。用户回合、子 Thread 创建或续用、运行中子任务追加三个外部输入入口每次只写入一条输入；命令写入、下一序号推进、控制状态置为 `RUNNABLE` 和请求 `THREAD` Work 在同一事务内提交。停止、审批、问卷提交和切换免审批走专用控制接口，**无需排在当前工具之后**。

`THREAD` 是按分支串行推进的后台工作项（Work）。以可运行的 Builtin 分支为例，[ThreadProcessor](../../../server/harness/runtime/src/main/java/fun/fengwk/kkstudio/harness/runtime/processor/ThreadProcessor.java) 在回合边界如何选择下一步？

```mermaid
---
title: 回合选择
---
flowchart TD
  A{有输入需求吗} -->|有| B[输入回合]
  A -->|无| C{需要续写吗}
  C -->|是| D[续写回合]
  C -->|否| E[结束本次调度]
  B --> F[驱动生成回复]
  D --> F
  F --> G[处理工具批并闭合回合]
  G --> A
```

即使上轮要求续写，新插话或能唤醒模型的通知也优先进入 `INPUT`，无需等整次执行结束。`CONTINUATION` 自身不消费命令。输入回合使用 Start 携带的设置，未携带则沿用分支设置。结束本次调度不代表后台任务已完成。

排队与已取消的命令保留正文，停止回执据此退回未发送的输入。应用命令时，写入历史并在同一事务中清空命令正文。重试按原请求指纹和提交者判定；已应用的输入通过 `applied_entry_id` 找到对应的回合起点、原生启动或原生终止节点，从中读取原执行身份，不从当前分支头推断。

输入步骤按执行身份合并连续的排队消息与通知，遇到不同 `controlId` 时截止，剩余命令留待后续步骤。本次输入中有携带身份的用户消息时优先采用其身份，包括排在已应用旧通知之后的新输入；只有通知唤醒时，沿用本分支最近一次自有执行的身份，不以通知 ID 创建身份。

### 执行、等待与退出待确认

`RUNNABLE` / `STOPPED` 控制能否自动开工，后台工作包括未完成的子任务、尚未结束的后台 shell 和驱动的后台等待。待办包括续写、需要本分支结算的压缩和输入需求。对外状态另按下表从上到下取第一个匹配项：

| 条件 | 公开状态 |
| --- | --- |
| 自有步骤尚未关闭、驱动或工具活跃、结果待写入历史，或 Driver 存活运行未处于后台等待 | `RUNNING` |
| `STOPPED` 且仍有后台工作或未确认退出 | `EXIT_PENDING` |
| `STOPPED` 且仍需结算压缩 | `RUNNING` |
| `STOPPED` 的其余情况 | `IDLE` |
| 有后台工作且有待办 | `RUNNING` |
| 有后台工作但无待办 | `WAITING` |
| 有尚未确认退出的执行 | `EXIT_PENDING` |
| 有待办 | `RUNNING` |
| 其余情况 | `IDLE` |

所以等待人工审批时，工具仍属活跃流程，不能靠 `WAITING` 查找审批。仅当状态为 `IDLE` 且实际指针指向 `TURN_END` 时，才展示该响应的结果（`COMPLETED`、`FAILED`、`STOPPED` 或 `CANCELLED`）。

## 工具执行

以 Builtin 前台工具为例，为什么批准 `edit` 后仍可能没有写入？

```mermaid
---
title: 工具状态
---
flowchart TD
  Ready["待派发"] --> Gate{"派发检查"}
  Gate -- "拒绝" --> Term["调用结束"]
  Gate -- "需审批" --> WApp["等待审批"]
  Gate -- "问卷" --> WIn["等待作答"]
  Gate -- "放行" --> Run["执行中"]
  WApp -- "批准" --> Ready
  WApp -- "拒绝或取消" --> Term
  WIn -- "作答或取消" --> Term
  Run -- "允许重试" --> Ready
  Run -- "不再重试" --> Term
```

箭头表示一次工具调用的状态变化。待派发（`READY`）不代表已经获准执行。只有进入执行中（`RUNNING`）才开始执行工具；问卷可以直接由用户作答结束。终态区分成功（`SUCCEEDED`）、失败（`FAILED`）、取消（`CANCELLED`）和结果未知（`UNKNOWN`）。

同一条助手回复可以请求多个工具。同批调用可并行，但同一环境中按词法路径判定为同一文件的 `write` / `edit` 串行。工具批结算后，Runtime 将结果写入历史，再决定是否续写。

### 免审批与人工交互

免审批（YOLO）由执行根统一控制，子任务不能单独设置。空闲时修改与新回合准入共用根分支行锁，忙时返回 `TURN_BUSY`；执行中修改须匹配活动回合及发起人。相同值不更新版本。`yoloEnabledBy` 记录开启者，换人启动新回合时清除开关。

**免审批不仅跳过询问，也跳过工具权限规则预检。** Runtime 在锁内读取开关，不追溯已经派发或正在等待批准的调用，也不会自动回答问卷。以上规则及下列审批流程适用于 Builtin；本地 Agent 的审批由原生程序发起，启动时已开启 YOLO 则整次运行不询问，关闭开关从下一次运行起生效。

- **当前 Agent 复核**：实际执行前按当前 Agent 重新核对工具与子 Agent 是否仍被允许；工具或子 Agent 已移除、或 Agent 已删除时，该调用记为 `FAILED` 并把错误结果交回模型。读取权限状态遇到非确定性失败时只重排调用，不执行工具。`task` 执行阶段复核父 Agent 不解析默认模型；父 Agent 已不可用时按派发前拒绝交回模型。
- **审批**：需要审批的 `write` / `edit` 先只读生成差异，进入 `WAITING_APPROVAL` 并释放任务。批准只让该调用回到 `READY`；写入前还要核对文件是否变化。拒绝则记为 `FAILED` 并唤醒分支。子代理按执行根的免审批开关决定是否跳过工具预检。
- **问卷**：`ask_user` 冻结问题并进入 `WAITING_INPUT`。提交时按原问卷校验，结果和回执一起保存；相同提交者用同一提交 ID 重交同一答案不会产生第二份结果。作答不授予工具权限。

待办通过 `GET /api/harness/interactions` 读取，按创建时间及数字 ID 升序分页；`limit` 为 1–100（默认 50），后续请求用返回的 `nextCursor` 作为 `cursor`。可用 `rootThreadId` 限定执行根及后代。列表包含审批、问卷和环境等待，不是所有项都能提交。Builtin 审批使用所属线程的 `PUT /api/harness/threads/{threadId}/tool-invocations/{toolInvocationId}/approval`，提交 `controlId`、UUID `decisionId`、`decision`（`ALLOW` 或 `DENY`），可带 `reason`。Builtin 问卷在相同调用路径下 `POST .../input`，提交 `controlId`、UUID `submissionId` 和 `type`；`ANSWER` 另需与路径相同的 `questionId` 和按题目顺序排列的 `answers`，`DECLINE` 不带答案。Local 使用原生运行下的交互入口。

活跃宿主执行持有 `READ` 时可经 `kk-cli thread interaction list` 查可办理事项，持有 `COLLABORATE` 时可用 `kk-cli thread interaction` 下的 `approve`、`deny`、`answer`、`decline` 提交。Platform 使用来源执行的发起人复核来源资格及目标执行授权，再调用各自的审批或问卷机制。提交时指定目标根分支与 `--interaction <interactionId>`；重试同一操作时用 `--key` 保留原 UUID 和内容。回执不是原生交付完成的保证，重放不重新打开请求。Web 账号认证、CLI 来源校验和产品授权都在 Platform，不由内核按凭据或提示词推断。

## 后台任务与委派

`task` 是委派工具（Task），成功只表示已接纳。`Job` 是任务列表中的后台工作，并非每项都支持停止，`jobId` 标识这次工作；`thread_id` 标识可续用的子分支。不要拿调度队列里某次 Work 的结束当作 Job 完成。

| 调用或来源 | 登记与结果归属 |
| --- | --- |
| `task` 新建或续用空闲子分支 | 新 Job、新执行身份、新 Join；子分支收尾后向直接父分支报告 |
| `task` 向运行中的子分支追加 | 沿用 Job、身份和 Join；这条消息没有独立的完成报告 |
| `shell` 设置 `background: true` | 在调用分支登记 Job，不建子分支；最终命令结果另行通知 |
| Local 原生程序 | 驱动从存活运行投影任务；原生任务号不当作云端调用 ID |

### 任务列表与压缩

- **压缩中的任务身份**：云端压缩成功提交时，从尚未冻结结果的通知 Join 生成后台子任务清单并附在摘要后，保留 Job ID、标题、类型与 `thread_id`。没有任务则不追加；后续结果回执仍按正常规则交付。本地原生压缩不参与。
- **后台任务展示**：未冻结结果的 `NOTIFY_PARENT` Join 投影为 `SUBAGENT` 任务，停止中的子线程显示 `STOPPING` 且不可重复停止。压缩任务不出现在列表。批量读取当前 Job 源命令应用后的历史计数，不把此前续接执行计入；工具活动仅取正在执行的调用及其主要字符串参数，折叠空白并限制为 200 字符。`waitingJobs` 为步骤之间等待的直接后台任务数，非等待时为空。子任务不带模型覆盖，响应中的 Agent 名称与模型按子线程当前 Agent 的配置解析；Driver 原生任务的模型取本机程序上报值。本地子线程暂不读取原生工具活动。快照将这些子任务与后台 shell、Driver 原生任务合并，按开始时间、Job ID 排序。子线程步骤和工具边界只失效直接父线程的快照，不增加父线程版本；模型流式片段不向父线程发送提示。

- **后台 shell**：任务提供截止时间，不重复提供活动描述；已请求取消的任务显示 `STOPPING` 且不可重复停止。云端压缩提交时，同时保存尚未结束的 shell 清单，包括任务 ID、标题、`SHELL` 类型、命令首行和截止时间；压缩不终止任务，终态仍通过原有结果回执交付。

### 子任务如何唤醒父分支

父执行只剩后台任务时为 `WAITING`。向运行中子线程续接时，在执行树锁内追加携带其冻结身份的用户消息。生成期间的追加在下一步骤边界收取，等待中的子线程可直接调度输入步骤。

完成或失败回执通过 `JOB_RESULT` 驱动新的 INPUT 步骤，同一边界的回执合并处理。INPUT 步骤优先使用带身份用户消息的执行身份；只有通知时继承本线程最近一个自有执行节点的身份，没有历史身份时仍由既有归约流程处理。通知不参与用户消息的身份分组。主 Agent 在生成期间收到取消回执时不打断当前调用，等安全边界再写入历史，不为它开启回合。停止整个对话后，排队和迟到的回执只写入历史；新用户消息或定时输入才可恢复执行。工具参数、环境要求、预览和失败输出见[内置工具与异步委派](builtin-tools.md)。

### 委派重放与准入

同一任务调用重放先按 `invocation_id` 命中已有 Join 并返回原回执（不要求父执行仍活动）；未命中且为续用时，若目标子 Thread 上已有用 `invocationId` 派生幂等 UUID 的委派输入命令，则返回该命令之前最近的 Join 并标记追加。

全局 Join 准入锁和执行树锁防止并发请求重复登记或超额。续用目标必须是该父分支的 `SUBAGENT`。

- 追加运行中任务要求父子均未停止且子执行身份仍有效，不新建 Join。
- 新建任务要求父执行未停止且历史指针未变，依次检查单父未完成 Join 数、执行树深度和全局未完成子任务数。若续用已停止的子分支，必须先等它回到空闲。

### 等待提醒

Builtin 步骤闭合并进入 `WAITING` 时，Runtime 按该步骤记录等待起点并安排持久 `JOB_WAIT`。系统设置 `aiRuntime.jobWaitReminderMinutes` 默认为 **15 分钟**，`0` 禁用。每个等待步骤至多发送一次提醒；重复认领不重置起点。到期仍须匹配原步骤及 `controlId`、通过授权复核、仍处于 `WAITING` 且有正在运行的直接后台任务，否则不通知。提醒可开启新的输入步骤，供模型汇报进度，不停止任务，也不代替任务结果。此机制不调度 Local 原生步骤。

## 工具结果

单次工具终态 JSON ≤ **1 MiB**，增量输出 ≤ **256 KiB**，结果项 ≤ **64** 条，详情 ≤ **1 MiB**。

工具结果进入历史前统一终态化：文本、JSON、资源预览与名称、`detailsJson` 中的 U+0000 替换为 U+FFFD；外部化大文本使用替换后的内容和预览，使内联与外部化结果一致；无 NUL 的 JSON 保持原文本不重序列化。若替换导致 JSON 对象内的键重名，`ToolResultFinalizer` 在写入资源前返回 `INVALID_RESULT`，不覆盖原值。

工具失败与取消错误在构造模型可见错误时替换 U+0000；后台 shell 的结果在写入 `harness_shell_job.result` 前也经同一共享结果清洗入口处理，随后按回执进入历史。

## 停止与恢复

先确定要停的范围。停止分支会覆盖其执行后代；若只想取消一个子任务或后台命令，使用 `jobs/cancel`，不要停止整个父分支。

在 `edit` 等审批时停止，Runtime 可以取消待审批调用；如果修改已经发往宿主机，停止无法撤销已经发生的写入。`POST /api/harness/threads/{threadId}/stop` 要求当前 `controlId`、UUID `stopRequestId` 和非负 `expectedVersion`，接受后返回 202。Platform 按执行根复核授权，停止范围仍是指定分支及其执行后代。停止事务取消待处理输入、保存回执、将排队通知写进历史，并将目标子树置为 `STOPPED`。分支版本按行更新次数递增：写入停止边界后若另写一批通知，版本会再加一。回执指向停止边界，不一定指向最终历史头。回执重放先于版本比较，不会误停之后启动的工作；新请求遇版本冲突时应重新读取状态，不能拿旧控制 ID 停新执行。

本地运行处于 WAITING 时虽没有打开的历史步骤，停止仍先锁定其存活运行记录，再获取 Work 锁。驱动在停止事务内保存已生成内容、物化已送达未生效的追加并关闭步骤后，Runtime 仍将执行控制持久化为 STOPPED；迟到帧只推进运行游标和确认退出，不改写历史或步骤检查点。

`STOPPED` 结果只能由 `USER_STOP` 或 `ACCESS_REVOKED` 产生。停止请求 ID 和边界 Entry 的对应关系只保存在停止回执中。停止先锁执行树及目标涉及的 Session、Thread 和执行资源，最后再锁 Work；已有待提交的模型终态可能生成工具记录，需在 Work 锁之前物化。没有活跃回合时，Runtime 写入一条 `STOP`，不调用模型，也不增加回合计数。

本分支的未关闭回合已不可能继续被模型推进时：回合内已有助手结果（含 `NATIVE_COMPACTION`）且工具结果齐全，直接复用该结果补写 `STOPPED` 的 `TURN_END`；尚无结果时，`INPUT` 回合须已有输入（含回合间通知被该回合接纳或输入段内的通知），其它回合原因允许直接追加取消错误屏障，按 `STOPPED` 关闭。空 `INPUT` 回合或工具结果不全时，先在当前历史切点以 `CANCELLED` 收尾再写独立 `STOP` 边界。驱动已在停止事务中写出 `STOPPED` 的 `TURN_END` 时直接采用，不重复关闭。

### 物理退出账本

停止回执说明 Server 已处理停止请求。要判断能否继续，按执行位置核对[退出记录](../../../server/harness/runtime/src/main/java/fun/fengwk/kkstudio/harness/api/execution/ExecutionExitState.java)：

- Builtin 的模型调用（`DRIVER`）和工具执行（`TOOL`）在 Server 端记账。工具另有远端调用（`REMOTE`）时，[每次远端调用都要独立确认](../../../server/harness/agent-builtin/src/test/java/fun/fengwk/kkstudio/harness/builtin/runtime/processor/HarnessRuntimeStopExitContractTest.java)。后台 shell 单独记为 `JOB`。
- Local 的原生进程范围记为 `LOCAL_EXECUTION`。[中止回执和逻辑结束都不是进程退出证明](../../../server/harness/agent-local/src/test/java/fun/fengwk/kkstudio/harness/local/LocalTurnWorkerTest.java)，以它为父的 `REMOTE` 也要单独核对。

| 记录 | 确认范围 |
| --- | --- |
| `UNCONFIRMED` | 尚缺退出证据，阻塞分支回到空闲、停止后恢复和彻底删除 |
| `STUDIO_EXITED` / `OWNER_EXITED` | 本地执行已完成清理，或重启后确认原进程已无法继续执行；两者都不能证明远端已退出 |
| `REMOTE_ACKNOWLEDGED` / `NOT_STARTED` | 远端确认该次执行已退出，或已确定未启动 |
| `ABANDONED` | 用户在停止后显式放弃等待。解除对 Join 和恢复的阻塞，但仍禁止彻底删除；迟到的真实证据可替换这条记录 |

本地日志按 `1 / 2 / 4 / 8 / 16 / 30` 秒退避重放，身份或不变量冲突每 30 秒核对。远端按 `1 / 2 / 4 / 8 / 15` 秒退避探测，总预算为 `EXEC 86752 秒`、`COPY 2150 秒`。

### 删除公开分支与回收历史

删除以公开分支为单位，不单独删除 Session。[Studio](../../../server/studio/src/main/java/fun/fengwk/kkstudio/studio/BranchDeletion.java) 在 `READ_COMMITTED` 事务中要求空间 Owner，锁定归属并排除同 Session 仍在 `PREPARING` 的创建请求。[内核删除流程](../../../server/harness/runtime/src/main/java/fun/fengwk/kkstudio/harness/runtime/SessionDeletion.java)与业务清理同事务，任一步失败都回滚：

1. 锁执行树，按根 ID 找目标 `USER` 分支及内部后代，目标不属于指定 Session 或不是公开根则报 404。按 ID 升序锁涉及的 Session，重查树成员，再按 ID 升序锁目标 Thread，核对执行父子都在集合内。不沿历史父链扩展删除范围。
2. 每个 Thread 必须已收敛（`converged()`），且无已放弃退出、排队命令、未消费通知或未完成 Join，否则报 `409 EXECUTION_NOT_SETTLED`。锁内重算哪些 Session 的全部 Thread 都在删除集合中。目标仍有待处理工作区检查点时报 `WORKSPACE_CHECKPOINT_PENDING`；其他公开分支仍可达的共享检查点转给包含最深共享点且 ID 最小的存活公开分支。
3. 把锁内名称、目标 Thread 集合与待删 Session 集合交给业务回调。Web 确认的 `lastBranch` 不符报 `BRANCH_SCOPE_CHANGED`，`confirmation` 必须逐字匹配 `sessionName/branchName`。CLI 的 `thread.delete` 另需 `COLLABORATE` 和 `DELETE`，由发起人在 Web 确认，执行时按实际名称和范围消费一次性确认码。业务层检查操作占用、处理关联定时任务并登记 `MANAGED` 清理，不删除 `EXISTING` 目录。最后一条公开分支同时移除会话目录项。
4. 删除相关 Join，连同驱动私有状态深删目标 Thread。对存活 Session，[存储层](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/store/PostgresqlEntryStore.java)从全部剩余 head 沿父链保留可达 Entry，裁掉其余历史及失去身份锚点的历史授权记录。对清空的 Session 先释放引用，再删 Entry 和 Session。独立 Fork 的副本不受影响。

### 退出确认与停止后恢复

分支 Worker（`THREAD`）在逻辑步骤已关闭但 `LOCAL_EXECUTION` 或以它为父的 `REMOTE` 退出尚未确认时结束本次认领，等待真实退出证据唤醒；Driver 的 `liveExecution` 不包含已逻辑结束的运行，不能替代这一物理退出围栏。

本分支无未确认执行且直接子 Join 和压缩结算均已完成后，新的用户或定制消息可让停止的分支恢复为 `RUNNABLE`。通知或设置不会自动恢复它。

### 后台任务被重新认领时

[持久化任务队列](../work.md) 的租约决定谁能处理任务。租约过期不能证明外部操作没发生。以仍标为 `RUNNING` 的任务为例：

- **模型调用**：旧尝试占用原重试预算；预算允许时可发起新尝试，不能拼接旧的部分输出。预算耗尽则失败。
- **工具调用**：`task` 保留原调用并重新排为 `READY`。再次派发时先查已有 Join；若尚未登记，按准入结果追加或新建子任务。远端工具仅在该次尝试有唯一、环境匹配且带能力标识的远端记录，状态为 `UNCONFIRMED` 或 `REMOTE_ACKNOWLEDGED` 时尝试重新连接原执行（默认窗口 **10 分钟**）。除 `task` 外，失租且无重连依据时记 `UNKNOWN`，不重新执行。普通失败只有明确标为可重试、工具只读或幂等且策略允许时，才从 `RUNNING` 回到 `READY`。
- **Local 原生回合**：向 Daemon 核对原执行，区分尚未启动、仍在运行、逻辑结束和进程退出。启动已发但未获确认时不重复启动。

## 后台 shell 执行

后台 shell 的权威状态来自 `harness_shell_job`，不从 Work 行推断。READY 与 RUNNING 任务计入执行存活数及批量存活线程查询；任务存活期间，其 JOB 未确认退出记录不重复计入退出待确认，终态后仍未确认的退出记录照常阻止收敛。宿主命令授权从任务登记时的 TURN_START 读取冻结身份，不要求该步骤仍打开；任务结束、请求取消、退出已确认或撤权、所属线程或执行根停止后不返回身份。Job ID 同时用作 Daemon invocation ID 和 `JOB` 退出记录 ID。

模型以 `background: true` 调用 `shell` 时，权限规则、审批与免审批判断与前台相同；获准后在一个事务中登记任务、写入工具的即时成功结果并请求 THREAD Work，不经过工具执行。登记时统计 `READY` 和 `RUNNING` 任务。线程内持锁检查，最多 16 条；环境内已达 32 条时拒绝登记，但不同线程并发登记可短暂超过 32 条。同一事务内先写任务记录，JOB Work 排在 THREAD 与 TOOL 之后。

停止对话、停止子树或撤权时，对其中每个线程的存活任务按 ID 顺序锁定并请求取消：尚未启动的立即结束；运行中的保留到 Daemon 确认退出，期间线程为 `EXIT_PENDING`，提交后由持有该执行的节点立即发送取消，其他节点在心跳时读取取消意图。单独停止沿用同一取消入口，不影响其他任务与当前执行；任务行删除后重复停止仍按原 `job.started` 记录核验发起人并返回成功。状态与取消意图变化都会使线程快照失效。

任务终态与一条 `JOB_RESULT` 回执在同一事务写入所属线程：未请求取消的完成、失败、超时和结果未知唤醒模型。先记录取消请求的任务按取消来源和直接接收方判断，即使结果为 UNKNOWN 也保留取消原因，并明确未能确认停止。输出超过 16 KiB 时保留末尾。终结前先取执行树锁，再锁线程、任务与 Work。回执已投递且远端退出已确认后删除任务行，历史由回执保留。

### 启动与断线接管

处理器按 Thread → Tool（仍存在时）→ ShellJob → Work 顺序加锁。启动前及每次心跳均使用 owning Thread 的真实 Session 和根 Thread，复核 TURN_START 冻结身份和发起人当前访问资格；失效时登记 `ACCESS_REVOKED` 取消意图。READY 已取消或过期时不调用 Daemon，否则在同一事务内变为 RUNNING 并登记退出事实，提交后才发送 `process.exec`，超时使用登记时冻结的 deadline 剩余时间。

- 发送前 Busy 确定失败；发送前 Unavailable 确定未执行，允许回到 READY，保留原 deadline 和取消意图。
- 发送结果不确定或节点接管时只使用 `attach`，找不到原调用记 UNKNOWN，绝不重新启动。同一节点重新认领后，仅新租约能接替同一 Daemon 实例上已放弃交付的旧监听者；旧句柄不能移除新监听者。
- 重新挂接时环境不可用则保持 RUNNING 并重排；重新处理时若已超过 deadline 加 **1 分钟**宽限且仍联系不上，记 UNKNOWN。持有句柄时由心跳检查同一上界。
- 取消使用句柄的协作 `cancel`，每次心跳重新读取取消意图并可重复发送。真实终态前保持 RUNNING；已有取消意图时真实结果保存不变，任务状态记 CANCELLED。宽限结束仍缺真实终态则记 UNKNOWN，不伪造退出证明。
- 远端结果沿用工具结果 JSON，包括原始 `process.exec` details，编码后上限 **1 MiB**。退出确认独立调用公共确认器，不以任务结果或回执交付推断退出。任务仍存在且未持久化终态时不向 Daemon 确认退出，以便下一次认领能恢复远端结果。

### 过期清扫与关停

每个启用 `workers-enabled` 的节点每秒执行一次环境无关的清扫，按 deadline 顺序最多选择 32 项，条件为 deadline 加 1 分钟退出宽限、再加 1 分钟调度余量已过。每项独立事务按 Thread → ShellJob → Work 加锁，复核期限、状态与租约；有有效租约则跳过，否则 READY 记 TIMED_OUT、RUNNING 记 UNKNOWN 并删除 Work。READY 的取消无需等环境上线，在取消事务内直接记 CANCELLED；确定未发送而回退的 READY 同样适用。READY 的未确认 JOB 退出记录一并确认为 NOT_STARTED，RUNNING 的 UNKNOWN 不提供退出证据。

Processor、取消入口与清扫共用 `ShellJobs` 的静态方法完成调度、取消与终结。`ShellJobs.finish` 是唯一的终结入口，在同一事务内更新任务终态、删除 JOB Work、写入一条 `JOB_RESULT` 回执并推进或唤醒所属线程。任务行以 `delivery_command_sequence` 记录交付命令序号，未交付时为 `null`；回执投递且远端退出已确认后删除任务行。

关停移交停止心跳、释放 Work 领取并停止旧节点写结果，不调用会向远端发送取消的 `terminate`。Transport 仍可能持有旧 listener，迟到的退出确认仍可落账；任务结果由新节点挂接后写入。

真实 Go Daemon 验收默认包含在 Maven `test` 中，可定向运行 `env JAVA_HOME=$JAVA_HOME_21 mvn -f server/pom.xml -pl web -am test -Dtest=EnvironmentExecProcessIntegrationTest#durableShellJobsUseRealDaemonResultsCancellationReattachAndAdmission -Dsurefire.failIfNoSpecifiedTests=false`。测试复用隔离 PostgreSQL 与真实 CLI 启动方式，覆盖输出和退出码、非零退出、超时、取消子进程树、断线重连取回结果及 64 个真实并发调用占满后的失败；结束时取消探针并等待终态、关闭 Daemon。无需付费模型或额外开关。

## 上下文压缩

Builtin 摘要压缩让后续模型请求读取摘要和保留段，原历史仍可查。Local 的原生压缩由原生程序处理，`NATIVE_COMPACTION` 只记录这次操作，不充当 Builtin 摘要。

- **预算规划**：按当前模型的上下文容量 `C` 计算 `effectiveKeep = min(keepRecentTokens, C/2)`、`effectiveReserve = min(16_384, maxOutputTokens)`、`outputBudget = floor(0.8 * effectiveReserve)`。模型在两次调用之间缩小上下文窗口时，下一次调用先触发压缩：请求估算加上预留预算超过 `C` 时直接返回 `CompactionRequired`，不先计算截断后的输出预算。算出的摘要 `outputBudget` 只冻结在压缩子 Thread 的 `maxOutputTokens`（创建后不可变），压缩子请求与父回合摘要结算都读取该字段；父 Thread 的 `COMPACTION_START` 只保存模式、触发原因、切点、子 Thread 与 Join 标识，不重复保存预算。压缩分支优先使用当前模型；当前模型放不下摘要请求时，回退到当前路径最近一条助手回复记录、且仍存在并属于同一所有者的模型；两者都不可用时拒绝并说明当前模型上下文不足以压缩且无可用压缩模型。压缩分支继承切点 `SYSTEM`；压缩后的新基线从同一执行最近的 `SYSTEM` 段落重建，保留规则与技能。
- **压缩失败**：自动摘要计划被拒绝时，先写 `COMPACTION_START`、错误和失败的 `COMPACTION_END`；若因阈值触发，则在此边界结束这次计划，不反复解析同一输入。若因模型请求溢出触发，则保留该请求的失败事实。压缩不会以失败摘要覆盖原对话。
- **切点闭包**：摘要压缩切点固定为已闭合回合的 `TURN_END`。规划要求路径没有开放回合，按 `turnStartEntryId` 划分闭合回合；压缩区间不是回合。切点取「最近一次模型调用回合（`INPUT` / `CONTINUATION` 且含助手消息、模型尝试失败、助手错误或中止记录）之前」与「保留窗口边界」中的较前者，且不早于上一次压缩的 `COMPACTION_END`；无新增可压缩对话时返回空。已完成摘要的 `cutEntryId` 必须在当前路径上、是 `TURN_END` 且位于该次 `COMPACTION_START` 之前，否则按路径数据不一致报错。
- **空闲手动压缩**：按当前分支设置（含模型覆盖）解析当前 Agent 与上下文窗口；可用性查询与提交共用同一判定，不单独解析 Agent 默认模型。
- **手动压缩不可用原因**：`THREAD_STOPPED`、`THREAD_BUSY`、`OWNERSHIP_BARRIER`、`NO_RESOLVED_CONTEXT`、`EXECUTION_UNSUPPORTED`、`EXECUTION_REJECTED`、`NOTHING_TO_COMPACT`。

## 内核边界与模块分工

[运行时源码](../../../server/harness/runtime/src/main/java/fun/fengwk/kkstudio/harness) 以 `HarnessRuntime` 提供会话管理、命令、控制与查询，操作被拒时可查[冲突原因](../../../server/harness/runtime/src/main/java/fun/fengwk/kkstudio/harness/api/HarnessConflictReason.java)。`api` 定义快照和值对象，`tool` 放工具描述、参数归一化、工具执行 SPI 与进程内不可变 `HarnessCatalog`，`codec` 只依赖这些值类型做严格 JSON 编解码，`spi` 是 Runtime 对 Driver 与存储暴露的端口，内置工具实现属于 `tool.builtin`，由 `BuiltinToolCatalog` 生成进程内固定的 `HarnessCatalog`，读取方直接按工具名查找，`runtime` 不直接依赖内置工具实现。`runtime` 通过 `HarnessStore`、`WorkStore` 等接口使用平台存储与调度能力。`tool`、`tool.builtin` 和 `prompt` 不得导入 `runtime.*`。

[运行时测试](../../../server/harness/runtime/src/test/java/fun/fengwk/kkstudio/harness/runtime)与下表实现均以 `harness.runtime` 为包起点。

| 要核对的行为 | 实现 | 回归测试 |
| --- | --- | --- |
| 驱动路由与输入接纳 | `driver.DriverRegistry`、`TurnAdmission` | `DriverRegistryTest`、`HarnessRuntimeAcceptThreadTest` |
| 插话和等待状态 | `processor.ThreadProcessor`、`processor.TurnPlanBuilder`、`thread.ExecutionActivity` | `ExecutionActivityTest`、`HarnessRuntimeThreadSemanticsScenarioTest` |
| 续用子分支与任务展示 | `SubagentTasks`、`SubagentJobs`、`LiveJobs` | `SubagentTasksTest`、`SubagentJobsTest` |
| 停止范围和退出确认 | `StopControl`、`ShellJobDelivery` | `JobCancellationAdmissionTest`、`ShellJobCancelSemanticsTest`、`ExecutionExitResumeTest` |

### 活动身份与快照

本地 Driver 的未结束运行独占步骤规划：THREAD Work 检测到存活运行后完成本次 claim，不消费排队的消息或通知，不创建续写步骤；运行结束后仍按物理退出围栏等待 Daemon 确认。

`ExecutionActivity.read` 在同一事务中读取活动步骤、续写、输入、owner 压缩、未完成子 Join、存活 shell 任务、Driver 存活运行和退出记录，统一供快照、状态列表、执行树、输入控制、Join 终态冻结及删除准入使用。Join 冻结前重新读取本事务最新 ThreadState；嵌套子任务尚未完成时不冻结父 Join。通知可位于步骤输入段或两个步骤之间；输入需求只按命令及接纳水位判断，不因历史中出现通知再次唤醒，原生程序已消费的本地通知不构成新的 KK 输入。自有步骤尚未关闭时，即使 Driver 已清理私有状态，也保留活动身份以允许 Stop 收尾。此评估优先报告活动步骤；STOPPED 的未完成子任务或未确认退出为 `EXIT_PENDING`，否则保留维护压缩的 `RUNNING`；未停止且只剩后台任务时为 `WAITING`，先于残留退出记录。只有 `IDLE` 表示已收敛。定时输入按整棵执行树检查收敛，并要求每个 Thread 邮箱中没有排队命令（含不唤醒模型的回执通知）。身份从自有步骤、续写步骤、Driver 运行锚点、排队用户消息、最近关闭的自有步骤依次解析；STOPPED 或 IDLE 不返回身份，没有执行身份的内部线程允许为空。

Driver 可通过 `liveExecution` 返回运行 ID、启动节点锚点、等待标记及任务列表，身份只从历史锚点读取。本地 Driver 仅返回未停止线程上没有 `journal.stop` 标记的未结束运行。宿主内 kk-cli 的本地来源权限按此运行 ID 校验，身份从运行的启动节点解析，不要求该锚点等于当前打开步骤；跨步骤和后台等待不切换执行身份，停止或撤权后立即失效。其自身及以它为父的退出记录不阻塞该活动评估；快照与 `job_list` 通过 `LiveJobs` 合并 Driver 原生任务、子任务与后台 shell。

线程快照（单游标、多游标与当前状态回读）在只读 `REPEATABLE READ` 快照中无锁读取 Thread、排队命令、Entry 当前状态、Driver 状态、Tool 调用、Join 与退出事实，不等待并发写事务的行锁，允许返回并发提交前的完整旧态。多份快照共享同一事务时复用上述状态投影，只为不同游标裁剪 Entry（游标等于当前 `headEntryId` 时返回空切片，未知或非祖先游标回退完整历史）。`thread.version` 只表示 Thread 结构与控制状态版本，检查点推进时可能不变，不能当作完整快照的 ETag；费用与目录名称等在快照事务外计算。精确规则见[快照与回读规格](../platform/l3-harness-platform-spec.md#快照执行树与待办投影)。

停止、指定 `controlId` 的免审批切换以及工具审批、问卷提交，在进入授权加锁事务前先在只读 `REPEATABLE READ` 快照中无锁预读目标 Thread 的回合身份。预读先核对本 Thread 当前活动身份，未命中或 `controlId` 不等时再沿当前 head 路径查找本 Thread 发起的执行节点（回合、压缩、原生启动或终止）。因此只认本 Thread 发起且仍在当前分支路径上的回合，子 Thread、其他 Thread 或继承而来的回合不匹配。Thread 不存在返回 404，找不到匹配身份返回 409 `TURN_TARGET_INACTIVE`。预读只用于进入后续 `READ_COMMITTED` 锁事务复核授权并执行命令，不授予执行权限。

流式追帧准入使用窄读取：在事务中锁定目标 Thread 行并核对当前 head 后，仅当存在本 Thread 可路由 Driver 的开放回合才查询当前尝试的标识、次数与状态（`generationId`、`attempt`、`status`），不装配快照也不读取输出。Builtin 只查该开放回合、head 匹配且尚未写入结果的模型调用；Local 取未结束、未停止且含开放步骤的运行 ID，固定为 `attempt=1`、`RUNNING`。无开放回合或无匹配尝试时返回空；精确查询与状态映射见[流式追帧准入](../platform/l3-harness-platform-spec.md#流式追帧准入)。

`AgentDriver` 声明 Fork 支持情况，以及空闲压缩由摘要分支还是原生程序完成（`IDLE_SUMMARY` / `IDLE_NATIVE`）。驱动接收回合时可拒绝（`Rejected`）、处理压缩（`Compaction`）、要求先压缩再试（`CompactionRequired`），或接受并生成任务（`Accepted`）。驱动自行管理私有表的锁、停止、响应写入和两阶段删除，通用存储不引用驱动私有结构。驱动状态读取在快照中不加私有行锁，在已持有执行锁的变更路径中加锁读取；追帧只投影尝试标识、次数与状态。

## 停止单个云端任务

假设主 Agent 委派给甲，甲又委派给乙。用户取消乙的 Job，直接上级是甲，而不是主 Agent。[通知唤醒判定](../../../server/harness/runtime/src/main/java/fun/fengwk/kkstudio/harness/api/thread/ThreadKind.java) 看接收方类型和取消来源：

| 取消情形 | 谁继续调用模型 |
| --- | --- |
| 用户取消乙 | 甲可被唤醒；主 Agent 等甲自己的报告 |
| 用户取消甲 | 主 Agent 只记历史，不因取消回执开新回合 |
| 甲通过工具取消乙 | 甲从工具得到结果，取消回执不再唤醒它 |

同一规则适用于后台 shell。若已经登记取消意图但最终无法确认停止，`UNKNOWN` 保留取消原因，仍按该原因判断是否唤醒；没有取消意图的未知结果则可以唤醒模型。

`POST /api/harness/threads/{threadId}/jobs/cancel` 要求 `{controlId, source, jobId}`，成功返回 204。`jobId` 为非空白字符串，最多 256 个 UTF-8 字节，不含控制字符；放在请求体中以原样保留原生任务号中的点号、斜杠等字符。`source=KK` 时 `jobId` 为规范正十进制调用 ID，在本线程的 `NOTIFY_PARENT` Join 与后台 shell 中匹配；其他线程的任务或非通知 Join 返回 404。`source=NATIVE` 直接交给 Driver，不能用同形的 KK 任务替代。

仍在运行的子代理任务要求父执行的发起人与 `controlId` 均匹配；已冻结或子线程已停止时只核验 Join 源命令保存的发起人，不要求旧执行仍活动，也不比较 `controlId`。没有冻结来源身份、非发起人按不可访问资源拒绝。无操作重放不修改历史或版本。

后台 shell 先按任务的 `TURN_START` 核验发起人；若已终结或已请求取消，直接成功，否则还要核验所属分支当前执行的 `controlId` 和发起人。任务行已删除时，先查 `JOB_RESULT` 命令确认任务类型和 ID，再沿当前分支历史找原 `job.started` 核验发起人，不使用收到结果时的身份。

子代理取消事务先取执行树锁再读取与判断 Join，随后按 Session、Thread、执行资源与 Work 的既有停止锁序收敛子树。父线程只在锁集合内，不属于停止集合；兄弟任务不停止。事务提交后取消子树中的进程内执行。取消结果只交给直接上一级，不向祖先逐级转发。

## 停止原生后台任务

`source=NATIVE` 接受不超过 256 UTF-8 字节的原生任务 ID，不按数字或 UUID 解析。取得执行树锁后，停止交给当前 Driver 的存活运行。原生路径依次获取线程锁和运行锁，核验当前执行的发起人与 `controlId`。任务必须仍在检查点存活清单中；运行或任务不存在返回 404，session 未声明 `stopJob` 或任务不可停止返回 `JOB_STOP_UNSUPPORTED`。

运行日志（journal）的 `jobStops` 保存 `PENDING`、`SENT`、`UNKNOWN`。这里的 `UNKNOWN` 表示停止指令可能已发出，不是任务终态。接受请求只写 `PENDING` 并请求 LocalTurn Work；Worker 在租约围栏内提交 `UNKNOWN` 后才发送 `stop_job`，明确接受后改为 `SENT`。发送结果不确定或进程中断时不自动重发。请求 ID 从运行 ID、原生任务 ID 与明确拒绝后的尝试序号派生；拒绝会清除标记，允许用户重试且不重放旧的拒绝回执。

只要任务仍存活且有停止标记，投影为 `STOPPING`、不可再次停止。拒绝后恢复原生状态；任务终态、运行结束或整体停止时清理标记。停止请求不生成 CANCELLED 回执，只有原生终态帧写入最终结果。Daemon 校验运行与执行身份，将 `stop_job` 转发到 bridge，再返回控制回执；同一原生会话的其他任务与后续输入继续运行。原生程序自行决定是否继续调用模型，Bridge 的停止回执不能保证原生程序不再调用模型。

## 任务结果通知

通知只保存 `notificationId`、`kind`、`sourceThreadId` 和对应的结构化结果。排队与写入历史使用同一格式，不另存模型输入文本。

- `JOB_RESULT` 保存 `job`，包含任务 ID、类型、标题、状态及可选的工具调用 ID、子线程 ID、报告和错误。`COMPLETED` 的 `report` 是完整报告，其他状态下是部分结果。子任务报告与错误原文完整保存；后台 shell 输出超过 16 KiB 时保留尾部。
- 模型历史和 token 估算使用同一份 `<job_result>` 文本。生成时转义 XML，错误详情限制为 1000 个 Unicode 码点（含截断标记）。失败或取消且有子线程 ID 时提示如何续接。不拼接 Agent 名称或委派指令。
- `JOB_WAIT_REMINDER` 保存 `waitReminder`：`elapsedMinutes` 为本轮等待时长，`jobs` 列出当时运行中的直接任务（`id`、`kind`、`elapsedMinutes` 和可选 `title`）。

## 助手步骤元数据

云端助手响应必须报告 `usage`；本地响应带 `nativeStep` 时允许 `usage=null`，表示没有原生用量事实，不折算为零，也不参与缓存复用推断或上下文压力判断。`nativeStep` 保存 runtime，以及可空的模型、思考强度、上下文 token 数、窗口与原生费用；金额和币种同时存在或同时缺省，金额以十进制字符串编码。

费用读取按每条回复自身保存的 metadata 计价，不依赖回合起止上下文：带 `nativeStep` 的步骤直接投影 `nativeStep.costAmount/costCurrency`，标记 `estimated=true`，缺失时不返回费用；其余回复按记录的模型 ID 与当前目录价计算，标记 `estimated=false`。回合起点的 Driver 只用于区分 Local 缺失模型（不访问模型目录、不计价）与 Builtin 缺失实际模型（数据损坏，抛出异常）。

## 参考文档

- [Harness Model](model.md)：模型协议、流式响应限制和按次计价
- [Harness Environment](environment.md)：环境能力、参数校验和远端执行回执
- [Common](../common.md)：领域错误模型、严格 JSON 编解码与统一输入 Schema

---

上级：[Harness](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
