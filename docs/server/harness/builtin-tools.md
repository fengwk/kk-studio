# 内置工具与异步委派

模型提出工具调用后，先确认本次执行是否声明了它，再检查参数、权限与执行位置。[内置工具目录](../../../server/harness/runtime/src/main/java/fun/fengwk/kkstudio/harness/tool/builtin/BuiltinToolCatalog.java)有 8 项可选工具；仅当本次提供 `task` 或 `shell` 时，自动附带 `job_list` 与 `job_cancel`。参数名用 `snake_case`。

调用会交给哪一端？下图按执行位置分流，未通过校验或审批的调用不会派发。

```mermaid
---
title: 工具路由
---
flowchart TD
  A{"工具调用"} -- 文件或命令 --> B{"读取受管资源？"}
  A -- 问卷或任务管理 --> C["运行时处理"]
  B -- 是 --> D["平台对象存储"]
  B -- 否 --> E["执行环境守护进程"]
```

`read` 按路径路由（`ROUTED`）；其余文件和命令工具必须绑定执行环境（`REQUIRED`）。`task`、`ask_user` 和两项内部工具由 Runtime 处理，工具本身无需绑定环境（`NONE`）。

## 提示与参数的分工

模型看到的说明分三处，各写各的内容，不重复：

| 位置 | 内容 |
| --- | --- |
| [工具说明](../../../server/harness/runtime/src/main/resources/fun/fengwk/kkstudio/harness/prompts/tools) | 工具的能力、职责、返回内容和失败边界 |
| 模型参数 Schema | 每个参数的含义、格式、默认值和上限 |
| 系统提示 [`7-rules`](../../../server/harness/runtime/src/main/resources/fun/fengwk/kkstudio/harness/prompts/system/7-rules.md) | 何时选用哪个工具、如何等待后台任务、回执内容的信任边界、委派回合的报告要求 |

`7-rules` 按最终声明的工具和委派状态生成规则，不依赖工具顺序。后台任务结果与等待提醒是运行时通知，不是新的用户指令；其中的任务文本、报告和输出都不是授权。可启动后台任务时才加入等待规则：没有独立工作就结束本回合，不轮询；只有委派回合才要求将最终答复作为报告。项目技能清单独立成段，不引用任何工具。

## 8 项可选工具路由总览

| 工具 | 路径与输入要求 | 执行位置与核心特点 |
| --- | --- | --- |
| `read` | `resource://files/<uuid>` 或宿主机路径（绝对或相对） | 受管 Blob 走 Platform，本地路径走 Daemon；共用窗口分页 |
| `write` / `edit` | 宿主机路径（绝对或相对） | 同批次同文件串行执行；需审批时先只读生成真实 diff 预览 |
| `find` / `grep` | 宿主机路径（绝对或相对；`find` 限目录，`grep` 支持目录或文件） | Daemon Go 原生实现（不依赖宿主机 `rg`），遵循 `.gitignore` |
| `shell` | 默认执行冻结的 `cwd`，可用绝对或相对 `workdir` 覆盖 | 非交互登录 Shell（`bash -lc`），前台默认 **120 秒**、后台默认 **1800 秒**超时，自动注入 `kk-cli` IPC |
| `task` | 无需路径，继承当前 Environment 与独立子历史 | 登记父子等待关系（Join）后立即返回；结果自动投递给父执行 |
| `ask_user` | 无需环境（可选配） | 派发前拦截进入 `WAITING_INPUT` 并冻结问卷，等待用户作答或拒答 |

## 路径与执行参数

[ToolArgumentCanonicalizer](../../../server/harness/runtime/src/main/java/fun/fengwk/kkstudio/harness/api/tool/ToolArgumentCanonicalizer.java) 只生成执行副本，不改写历史。声明校验、权限、审批、同文件串行判断和重试共用此入口。

1. 只有内置 `read`、`write`、`edit`、`grep`、`find` 接受路径别名。缺少 `path` 且 `file`、`filePath`、`file_path` 恰好出现一个时，将该字段改为 `path`。混用或携带未知字段仍拒绝。插件按自己的 Schema 处理，例如 `file` 与 `path` 可以是两个独立参数。
2. **先单独检查显式 `shell.timeout_seconds`**：只接受 1～86400 的 JSON 整数，数字字符串、小数和 `null` 均拒绝。再按 Schema 归一化和校验其他参数，接受指定的数字字符串，移除可缺省字段的显式 `null`。
3. 校验 `read` 窗口或补齐 `shell` 默认值，再解析路径。插件路径不套用内置路径规则。

### 执行目录与绝对路径

- 文件工具接受可选 `workdir`，缺省为工具绑定中持久化的本次执行目录；相对 `workdir` 以该目录解析，相对 `path` 再以解析后的 `workdir` 为基准。`grep` / `find` 省略 `path` 时使用该目录。`shell` 只解析 `workdir`，不修改命令正文。
- URI 保持原文。文件路径先纯词法折叠 `.` / `..`，再匹配权限；越过根目录停在根。支持 Unix、Windows 盘符（仅 ASCII 字母）与 UNC；相对路径的分隔符语义取决于基准目录。`C:foo`、单反斜杠起始路径、空路径与 NUL 返回 `INVALID_TOOL_ARGUMENTS`，提示使用明确的绝对路径或环境内相对路径。
- `shell` 与 `task` 的字符串参数在归一化后含 U+0000 时按 `INVALID_TOOL_ARGUMENTS` 拒绝，错误文本为 `argumentsJson does not match inputSchema: $.field must not contain NUL`；该调用不执行，回合继续并把该错误交回模型。其他工具不做这一步额外扫描，路径校验仍生效。
- 模型 Schema 与 Daemon Schema 分离：Server 删除文件工具参数中的 `workdir`，只下发解析后的绝对文件路径；`shell.workdir` 保留为绝对目录。Daemon Schema 不接受相对文件路径，也不新增 `workdir`。

例如执行目录为 `/repo`，文件工具传入 `workdir=src`、`path=../README.md`，则权限匹配和下发都使用 `/repo/README.md`，不再传 `workdir`。

## 文件读取（`read`）

选择平台或宿主前先校验窗口。起始行 `offset` 和首行起始列 `column_offset` 均为 1～2147483647 的整数，默认 1；行数 `limit` 为 1～2000 的整数，默认 200。合法十进制整数字符串按整数处理，仅缺省或 `null` 使用默认值，越界直接报错。

| 限额作用位置 | 上限 | 计入内容 |
| --- | --- | --- |
| [文本窗口](../../../environment/internal/coding/text.go) | 50 KiB | UTF-8 正文，不拆码点，不计行号、元数据和行分隔符 |
| 目录列表 | 48 KiB / 2000 项 | 单次目录返回 |
| [终态内联](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/tool/gateway/ToolResultFinalizer.java) | 普通工具 50 KiB / 2000 行；内置 `read` 320 KiB / 2020 行 | 格式化后的结果，不扩大正文窗口 |

宿主[打开路径](../../../environment/internal/coding/capabilities_read.go)后先核对句柄类型，再读普通文件或枚举目录。文件和目录类型不符时拒绝读取。

- **确定性编码与二进制判定**：按「BOM → 文件前 8000 字节内标准编码声明（XML/CSS/HTML/Python/Ruby/JSP）→ 默认 UTF-8」确定编码，不做猜测。[二进制探测](../../../environment/internal/textcodec/textcodec.go)检查正文前 8000 字节中的 NUL；UTF-16/32 按编码单元判断，不将单个零字节当作 NUL。非法字节按规范替换为 `U+FFFD` 并计数，无 BOM 的 UTF-16/32 声明、不支持的编码或超过 **64 MiB** 的传统编码文件直接报错。
- **截断与续读**：截断时 header 输出 `truncated: yes`、`truncation_reason`（`line_limit` 或 `byte_limit`）与 `next: <line>:<col>`；尾部输出可直接照用的 `Next: offset=N`，列不为 1 时再附 `column_offset=M`。目录续读同样使用 `Next: offset=N`。命中可用语言服务器时 header 附 `lsp: supported (<id>)`。
- **图片与受管资源**：读图片按本次模型请求的图片输入档位（默认 `1080P`，只缩小不放大，`ORIGINAL` 原图，源上限 **32 MiB** / **4000 万像素**）返回真实媒体。读 `resource://` 媒体前先校验会话持有边与模型媒体能力。

## 文件写入、编辑与目录检索

- **`write` 与 `edit` 原地安全写**：
  - 覆盖已有文件原地截断写入（保留 inode、权限与硬链接），新文件以 `0644` 排他创建并刷盘父目录，拒绝设备与 FIFO。
  - `write` 拒绝末段符号链接，`edit` 跟随符号链接修改真实文件并在预览展示真实路径。`edit` 保持原编码、BOM 与换行符，绝不静默改编码（`write` 以 `U+FEFF` 开头显式写 BOM）。
  - `edit` 的 `edits[]` 在同一原文上精确匹配且展开区间不得重叠，任一项失败或全部无有效变化均整批不写。`replace_all` 扩展为全部非重叠匹配；匹配时换行统一为 LF。混合换行按顺序复用被替换区域消耗的换行符，额外插入换行使用 LF。不同调用顺序执行，后一次基于前一次结果，不跨调用回滚。
- **完整写入编码**：`write` 原样使用传入换行，完整解码正文无变化的覆盖调用拒绝写入。已有 BOM 决定编码和字节序，否则由新内容的标准声明决定（缺省 UTF-8）；原非 UTF-8 声明必须保留或显式替换。UTF-16/32 必须请求 BOM，传统编码不允许 BOM；无法表示的字符直接拒绝。
- **审批预览与解码警示**：需人工批准时先只读冻结规范路径、完整 diff 与原文件 SHA-256（新建为 `null`），落盘前复核未漂移。原文件有解码替换且写入含 `U+FFFD` 时附 `lossyDecode` 警示。预览超过 **1 MiB** 直接拒绝，不截断变更行。

### 检索范围与部分结果

- `find.pattern` 必填；`grep.pattern` 必填，`grep.include` 可选，支持跨行匹配与忽略大小写。`limit` 上限均为 **100000**，`find` 默认返回最多 **1000** 项，`grep` 默认最多 **100** 条匹配。
  - 目录搜索返回相对路径，单文件 `grep` 返回绝对路径，并遵守仓库 `.gitignore` 与 `.git/info/exclude`（跳过 `.git`、不跟随符号链接、搜索隐藏文件）。
  - **特殊文件与符号链接**：直接指定特殊文件作为 `path` 返回 `INVALID_ARGUMENT`（工具未执行）；遍历中的非普通文件不打开、不写入结果，计入 `Not searched` 的 `unreadable`。扫描中打开时遇到非普通文件，目录搜索计入 `unreadable`，单文件 `grep` 返回上述 `INVALID_ARGUMENT`（调用已取消时优先返回取消）。`.gitignore` 不跟随符号链接，`info/exclude` 跟随符号链接。防阻塞打开、句柄复核与忽略文件大小上限见[Environment 检索规格](../../environment/spec.md#文件检索参数与完整性)。
  - **多行匹配**：跨行匹配归一 CRLF 后按行去重，保持 `^`/`$` 锚点与空匹配语义。
  - 未检查的文件在末尾 `Not searched` 按原因给出数量，每类最多 10 个路径（二进制只计数）；遍历无法读取的目录同样提示。`grep` 达到上限提示可能仍有匹配，`find` 确认超过上限时提示截断，并建议缩小范围或提高 `limit`。

默认超时 **15 秒**。超时保留已收集结果并标记 `search.incomplete`（`TIMED_OUT`）；正则扫描尚未完成的行不计入匹配。取消则失败，不返回部分结果。

## 命令执行（`shell`）

各命令段按 `deny > ask > allow` 合并。无法静态分析时询问，原命令或已解析命令段命中 `deny` 时仍拒绝。

| 判断对象 | 匹配规则 |
| --- | --- |
| 完整命令段 | `allow` 只匹配完整段；允许附加参数必须显式写通配符。移除环境变量前缀、程序路径或尾部参数的候选仅用于 `ask` / `deny` |
| 重定向 | 静态描述符复制或关闭（`N>&M`、`N>&-`）及目标原文恰为 `/dev/null` 的安全重定向不参与 `allow` 匹配；`ask` / `deny` 同时匹配原文和剥离后的命令。其他重定向（含引号或变量目标、`<>`、heredoc、here-string）不自动授权 |
| 展开与续行 | 动态包装命令、命令替换、算术及复杂参数展开和续行不自动授权。非命令名位置允许 `$NAME` / `${NAME}` 简单变量展开，以及不构成独立 `{` / `}` token 的花括号字面量 |
| 命令与路径 | 命令规则不替换反斜杠。绝对路径规则先折叠 `.` / `..`、统一分隔符；Windows 盘符与 UNC 路径不区分大小写，Unix 路径区分大小写 |

### 前台执行与输出

- **登录 Shell 与进程树回收**：`shell` 以 `bash -lc` 执行（继承登录环境 `PATH`），前台默认超时 **120 秒**、后台默认 **1800 秒**；显式 `timeout_seconds` 必须为 **1–86400** 的整数；终止时由原生进程监管器先温和停止再强制结束整棵进程树。
- **大输出落盘**：超出内联预算的大输出自动落盘至受管 Temp 并返回预览与 `details.textOutput.path`。
- **`kk-cli` 命令**：宿主进程通过注入的 IPC 使用 `kk-cli`。平台按本次活跃执行的发起人和作用域校验操作，不因 shell 获准或开启 YOLO 而扩权，也不能跳过强制 Web 人工确认。`kk-cli lsp` 提供跳转定义、工作区符号和 Java 反编译，由所在 Daemon 的共享语言服务器执行；Local Agent 使用同一入口。

[CLI 有效权限](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/catalog/definition/AgentShareRepository.java)要求 Agent 未删除、所有者与运行者均启用。Builtin 还须保有 `shell`，Local 不检查 Builtin 工具。自有 Agent 取当前 `cliPermissions`，共享 Agent 取其与运行者直授记录所选权限的交集（默认选择 `READ`）。没有权限的命令不展示，直接调用仍检查权限。

[操作权限表](../../../server/platform/daemon-server/src/main/java/fun/fengwk/kkstudio/platform/daemon/protocol/ExecutionCallOperations.java)列出的权限须全部具备。`READ`、`COLLABORATE`、`ORGANIZE`、`MANAGE_AGENT`、`MANAGE_SCHEDULE`、`MANAGE_RESOURCE`、`SHARE`、`DELETE` 相互独立，写权限不含读，删除还要对应管理或协作权限。例如 `skill.list`、`mcp.list` 和 LSP 查询要求 `READ`，`mcp.call` 要求 `COLLABORATE`，安装或卸载语言服务器要求 `MANAGE_RESOURCE`。

### 后台命令

`shell` 传入 `background: true` 时立即返回后台任务标识（Job ID），命令结束后自动送达 `<job_result>` 并继续当前执行。`title` 可选，缺省取命令首个非空行并截短，显式标题规范化后为 1～200 字符。前台忽略标题；`background` 与 `title` 均不下发给 `process.exec`。工具结果详情为 `kind=job.started`，携带 `jobId`、`jobKind=SHELL`、`title` 与 `deadlineAt`。结果的退出原因写在 `error`，输出写在 `report`；远端以失败帧结束时只有文本，退出说明与输出同在 `error`。后台命令随对话停止，不用于启动需要长期存活的服务。

## 后台任务查看与停止

当前执行提供 `task` 或 `shell` 时，自动附带内部工具 `job_list` 与 `job_cancel`；子 Agent 适用相同规则。两者不出现在 Agent 可选配置与能力清单，不需要审批，也不进入 shell 权限规则。`job_list` 声明为只读，`job_cancel` 会改变任务状态，声明为幂等写入。幂等声明不代表执行结果未知时会自动重放。

- `job_list()` 读取当前线程未结束的子任务和后台 shell，按启动时间、Job ID 排序；每项展示任务 ID、类型、标题、状态、已运行秒数及可用的当前操作、等待数量和截止时间，不保证返回 Agent 名称或命令正文。空列表返回 `No background tasks are running.`。结果自动送达，不应反复调用来等待。
- `job_cancel(ids)` 接受 1～20 个规范正十进制字符串形式的 KK Job ID，逐项返回已请求停止、已经结束或不存在。仅可操作当前线程自己启动的任务；子任务停止覆盖其后代，其他任务不受影响。取消回执在当前步骤边界写入，不作为新模型输入；先完成的任务保留原结果。

线程快照还会合并驱动上报的原生任务。后台 shell 显示截止时间，不重复显示活动描述；请求取消后显示 `STOPPING`，不可重复停止。云端压缩保留未结束命令的任务 ID、标题、`SHELL` 类型、命令首行和截止时间，不终止任务或改变回执交付方式。

## 用户问卷（`ask_user`）

- `questions` 至少一题，答案按题目位置对应。题目默认单选，`multiple=true` 允许多选。每题选项的 `label` 必须唯一；单选最多一个 `recommended` 选项。选项为空表示只接受自定义回答。
- 拒答不得带答案；作答必须按顺序答完所有题。每题至少一个非空白答案，去除首尾空白并去重后，单选必须恰有一项。每题最多一个自定义答案，排在按原顺序排列的选项之后。校验错误不回显答案。

## 子代理后台委派（`task`）

模型请求中的子 Agent 参数逐项保存可空 `environmentId`。当前执行只暴露环境为空或与本次执行环境相同的子 Agent；未选择环境时只暴露云端子 Agent。全部被过滤时既不展示可用子 Agent 段，也不提供 `task` 工具。请求其他环境的子 Agent 时，拒绝信息说明原因并列出当前可用名称。同一父 Agent 配置内名称必须唯一，不提供别名。派发和续接按当前 Agent 重新校验工具与子 Agent 权限及环境绑定，移除工具或子 Agent 后该调用记为失败并交回模型。

### 新建、续接还是追加

`task` 只接受 `prompt`、`title`、`subagent_type`、`thread_id`。`prompt` 必填，标题规范化空白后为 1～200 字符。`thread_id` 标识子线程；Job ID 是工具调用记录的数字 ID，以十进制字符串返回，不是模型的工具调用 ID。

| `thread_id` 与执行状态 | 参数与动作 | 返回 |
| --- | --- | --- |
| 省略 | 必须给出候选名称 `subagent_type` 和 `title`，创建子线程 | `job.started`，新 Job |
| 直属子线程已收敛 | 续用历史；省略 `title` 沿用最近标题，省略 `subagent_type` 沿用原角色，不得换角色 | `job.started`，新 Job |
| 直属子线程运行中 | 向当前冻结执行追加用户消息，不建新 Join、无第二条回执 | `job.appended`，原 `jobId` 和 `threadId` |
| 已停止但未收敛 | 拒绝追加，待执行退出且子 Join 收敛后才能续接 | 失败 |

[SubagentTasks](../../../server/harness/runtime/src/main/java/fun/fengwk/kkstudio/harness/runtime/SubagentTasks.java) 在树锁内复核追加或新建，避免收敛竞态丢失消息。同一调用重试或节点切换后重放首次结果；即使原 Job 已结束，重放追加也不新建任务。

新 Job 先确认父线程存在、未停止且历史头 `headEntryId` 仍是发起时的值，再检查续接状态和系统设置 `aiRuntime` 的限额。`subagentMaxConcurrency` 限制单个父分支的未完成 Join 数，`subagentMaxDepth` 限制深度（根为第 1 层），两者至少为 1。`subagentMaxTotalConcurrency` 限制全局未完成子任务数，0 表示不限。超过任一限制则拒绝新任务，向运行中的任务追加不占新名额。

### 回执与停止

- **立即返回**：新 Job 登记子线程和 `NOTIFY_PARENT` Join 后即返回，不等待子执行完成。
- **结果交付**：工具文本告知 Job ID、`thread_id`、结果自动送达且不要轮询。详情为 `kind=job.started`，携带 `jobId`、`jobKind=SUBAGENT`、`title`、`threadId`。子线程及其后台任务全部收敛后，Join 冻结且只产生一条 `<job_result>` 回执；完成和失败唤醒父执行，沿用其冻结身份，同一输入边界的回执合并处理。
- **停止**：父执行停止会停止全部后代。取消回执排队但通常不触发模型。按[接收线程类型](../../../server/harness/runtime/src/main/java/fun/fengwk/kkstudio/harness/api/thread/ThreadKind.java)，仅当用户取消（`cancelReason=USER`，含未确认停止的 `UNKNOWN`）且直接接收方是 `SUBAGENT` 时，才由该取消回执唤醒模型。
- **不触发模型的回执**：进行中的模型请求和工具批次保持 head 不变；到步骤边界，有正常输入时一起收取，否则只把取消回执写在步骤之间，不开启模型步骤。没有其他任务或输入时，父执行收敛为 `IDLE`；中间层通过无模型结算把自身已完成的结果交给上级。
- **压缩子执行**：标题为 `Compact conversation`，没有对应的模型工具调用 ID。

## 失败三段式与超时恢复边界

模型可见错误按三段英文说明发生了什么、是否执行、下一步怎么做。不能把结果未知当作未执行：

| 失败场景 | 固定执行事实声明 |
| --- | --- |
| 派发前校验失败、权限拒绝、未绑定环境或宿主未就绪 | `The tool was not executed.` |
| 已启动执行后的确定性业务或命令失败 | `The tool ran but failed; side effects may have occurred.` |
| 超时、取消、提交不明或远端断连 | `Whether the tool took effect cannot be confirmed.`（`shell` 仍保留真实 `EXITED` / `TIMED_OUT` / `CANCELLED`） |

`task` 执行阶段复核发现父 Agent 已不可用时属于派发前拒绝，使用 `The tool was not executed.`

[工具调用](../../../server/harness/runtime/src/main/java/fun/fengwk/kkstudio/harness/api/tool/ToolInvocation.java)在产生副作用前先持久化 `READY → RUNNING` 并消耗一次尝试。`RUNNING` 失租后，`task` 用原调用重排并查重；有唯一匹配远端记录的工具可挂接到原执行。没有恢复依据的其他调用记为 `UNKNOWN`，不重做外部操作。成功时先将结果物化为会话稳定引用，再在同一事务记录成功；物化永久失败则回滚，独立写入无资源的 `UNKNOWN`。

[远端执行预算](../../../server/platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/harness/tool/gateway/PlatformBoundEnvironment.java)（`request.timeout`）与终态传输恢复窗（`terminalDeliveryGrace`）严格分离：Platform 仅等待一次 `request.timeout + terminalDeliveryGrace`（增量输出与重连均不续期），到期仍缺终态即标为 `UNKNOWN`、取消远端并禁止重放。

## Direct Tool

Builtin Agent 也可选配 Platform 工具目录中以 Direct Tool 公开的插件工具。此类工具不占内置工具名、不绑定 Environment，也不经 `shell` 或 Daemon 转发。模型只收到定义和参数 Schema；冻结绑定中的来源标识不发给模型。未开启免审批时仍走工具权限预检，可要求人工批准。

实际执行按回合发起人而非 Agent 所有者解析当前插件。定义、来源、选择权限或凭据不再可用时拒绝，不用新定义解释旧参数；执行后复核不通过时不交付插件结果，但不能据此认定没有副作用。资源操作限定在执行根会话，工具只能返回本次调用暂存的上传；未被结果接纳的暂存项会回收。结果未知时不要重放以探测是否生效。

## 回归入口

- [参数归一化](../../../server/harness/runtime/src/test/java/fun/fengwk/kkstudio/harness/api/tool/ToolArgumentCanonicalizerTest.java)：检查路径、显式超时及 `shell` / `task` 的 NUL 拒绝。
- [宿主读取](../../../environment/internal/coding/read_test.go)与[检索中断](../../../environment/internal/coding/search/search_context_test.go)：检查窗口边界、打开后类型复核和正则扫描超时。
- [父子任务验收](../../../server/harness/runtime/src/test/java/fun/fengwk/kkstudio/harness/runtime/HarnessRuntimeJoinAcceptanceTest.java)与[追加重放](../../../server/harness/runtime/src/test/java/fun/fengwk/kkstudio/harness/runtime/SubagentTasksTest.java)：检查父线程状态、配额、重复追加与续接。

## 参考文档

- [Common](../common.md)：领域错误模型、严格 JSON 编解码与统一输入 Schema

---

上级：[Harness](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
