# 内置工具与异步委派

[Harness Runtime](../../../server/harness/runtime/pom.xml) 为 Builtin Agent 注册 10 项工具：8 项可在 Agent 中选配，内部工具 `job_list` 与 `job_cancel` 不计入可选配置，仅在当前执行提供 `task` 或 `shell` 时自动附带。工具参数使用 `snake_case`。

`read` 按路径路由（`ROUTED`）；其余文件和命令工具必须绑定执行环境（`REQUIRED`）。`task` 与 `ask_user` 由 Runtime 处理，工具本身无需绑定环境（`NONE`）。

```mermaid
---
title: 内置工具路由
---
block-beta
  columns 1

  ToolCall["Builtin Agent（8 项可选工具）"]:::info

  block:daemon["Environment Daemon"]
    columns 2
    HostFS["文件与检索<br>read / write / edit<br>find / grep"]
    HostShell["命令执行<br>shell（含 kk-cli）"]
  end

  Blob["Platform 对象存储<br>read resource://"]:::ok

  block:rt["Harness Runtime"]
    columns 2
    Task["子代理委派<br>task"]
    Ask["向用户提问<br>ask_user"]
  end

  ToolCall --> daemon
  ToolCall --> Blob
  ToolCall --> rt
```

## 提示与参数的分工

模型看到的说明分三处，各写各的内容，不重复：

| 位置 | 内容 |
| --- | --- |
| [工具说明](../../../server/harness/runtime/src/main/resources/fun/fengwk/kkstudio/harness/prompts/tools) | 工具的能力、职责、返回内容和失败边界 |
| 模型参数 Schema | 每个参数的含义、格式、默认值和上限 |
| 系统提示 [`7-rules`](../../../server/harness/runtime/src/main/resources/fun/fengwk/kkstudio/harness/prompts/system/7-rules.md) | 何时选用哪个工具、如何等待后台任务、回执内容的信任边界、委派回合的报告要求 |

`7-rules` 在每次规划时按最终声明的工具和本回合是否由其他 Agent 委派重新生成，只提到已声明的工具，与工具顺序无关，也不沿用历史段落。没有后台工具时不写等待规则，只有委派回合写明最终消息就是任务报告。技能清单独立成段，不引用任何工具。

## 8 项可选工具路由总览

| 工具 | 路径与输入要求 | 执行位置与核心特点 |
| --- | --- | --- |
| `read` | `resource://files/<uuid>` 或宿主机路径（绝对或相对） | 受管 Blob 走 Platform，本地路径走 Daemon；共用窗口分页 |
| `write` / `edit` | 宿主机路径（绝对或相对） | 同批次同文件串行执行；需审批时先只读生成真实 diff 预览 |
| `find` / `grep` | 宿主机路径（绝对或相对；`find` 限目录，`grep` 支持目录或文件） | Daemon Go 原生实现（不依赖宿主机 `rg`），遵循 `.gitignore` |
| `shell` | 默认执行冻结的 `cwd`，可用绝对或相对 `workdir` 覆盖 | 非交互登录 Shell（`bash -lc`），前台默认 **120 秒**、后台默认 **1800 秒**超时，自动注入 `kk-cli` IPC |
| `task` | 无需路径，继承当前 Environment 与独立子历史 | 登记持久 Join 后立即返回；结果自动投递给父执行 |
| `ask_user` | 无需环境（可选配） | 派发前拦截进入 `WAITING_INPUT` 并冻结问卷，等待用户作答或拒答 |

## 路径与执行参数

- 文件工具接受可选 `workdir`，缺省为工具绑定中持久化的本次执行目录；相对 `workdir` 以该目录解析，相对 `path` 再以解析后的 `workdir` 为基准。`grep` / `find` 省略 `path` 时使用该目录。`shell` 只解析 `workdir`，不修改命令正文。
- Server 在声明校验、权限、审批、同文件串行判断及重试中共用同一个参数归一化入口。路径先纯词法折叠 `.` / `..`，再匹配权限；越过根目录停在根。支持 Unix、Windows 盘符与 UNC；相对路径的分隔符语义取决于基准目录。`C:foo`、单反斜杠起始路径、空路径与 NUL 返回 `INVALID_TOOL_ARGUMENTS`，提示使用明确的绝对路径或环境内相对路径。
- `shell` 与 `task` 的字符串参数在归一化后含 U+0000 时按 `INVALID_TOOL_ARGUMENTS` 拒绝，错误文本为 `argumentsJson does not match inputSchema: $.field must not contain NUL`；该调用不执行，回合继续并把该错误交回模型。其他工具参数不改写，也不额外拒绝 NUL。
- URI 保持原文。
- 模型 Schema 与 Daemon Schema 分离：Server 删除文件工具参数中的 `workdir`，只下发解析后的绝对文件路径；`shell.workdir` 保留为绝对目录。Daemon Schema 不接受相对文件路径，也不新增 `workdir`。
- 执行前接受 Schema 指定的数字字符串与可缺省字段的显式 `null`；缺少 `path` 且 `file`、`filePath`、`file_path` 恰好出现一个时采用该字段。其他未知字段仍严格拒绝。归一化只产生执行副本，不改写模型调用历史；插件的路径字段不套用内置工具路径规则。

## 文件读取（`read`）

- **统一窗口分页**：从 `offset` 行、`column_offset` 列（均从 1 起）读取，默认 **200 行**，单次最多 **2000 行**且正文 ≤ **50 KiB** UTF-8 字节（不拆码点，不计行号、元数据和行分隔符；本地实现见 [`coding/text.go`](../../../environment/internal/coding/text.go)）。终态内联上限：普通工具 **50 KiB / 2000 行**，内置 `read` 放宽至 **320 KiB / 2020 行**，目录列表 **48 KiB / 2000 项**。
- **确定性编码与二进制判定**：按「BOM → 文件前 8000 字节内标准编码声明（XML/CSS/HTML/Python/Ruby/JSP）→ 默认 UTF-8」确定编码，不做猜测。前 8000 字节含 NUL 判为二进制。非法字节按规范替换为 `U+FFFD` 并计数，无 BOM 的 UTF-16/32 声明、不支持的编码或超过 **64 MiB** 的传统编码文件直接报错。
- **截断标记与图片档位**：截断时 header 输出 `truncated: yes`、`truncation_reason`（`line_limit` 或 `byte_limit`）与 `next: <line>:<col>`；尾部输出可直接照用的 `Next: offset=N`，列不为 1 时再附 `column_offset=M`。目录续读同样使用 `Next: offset=N`。命中可用语言服务器时 header 附 `lsp: supported (<id>)`。读图片按本次模型请求的图片输入档位（默认 `1080P`，只缩小不放大，`ORIGINAL` 原图，源上限 **32 MiB** / **4000 万像素**）返回真实媒体。读 `resource://` 媒体前先校验会话持有边与模型媒体能力。

## 文件写入、编辑与目录检索

- **`write` 与 `edit` 原地安全写**：
  - 覆盖已有文件原地截断写入（保留 inode、权限与硬链接），新文件以 `0644` 排他创建并刷盘父目录，拒绝设备与 FIFO。
  - `write` 拒绝末段符号链接，`edit` 跟随符号链接修改真实文件并在预览展示真实路径。`edit` 保持原编码、BOM 与换行符，绝不静默改编码（`write` 以 `U+FEFF` 开头显式写 BOM）。
  - `edit` 的 `edits[]` 在同一原文上精确匹配且展开区间不得重叠，任一项失败或全部无有效变化均整批不写。`replace_all` 扩展为全部非重叠匹配；匹配时换行统一为 LF。混合换行按顺序复用被替换区域消耗的换行符，额外插入换行使用 LF。不同调用顺序执行，后一次基于前一次结果，不跨调用回滚。
- **完整写入编码**：`write` 原样使用传入换行，完整解码正文无变化的覆盖调用拒绝写入。已有 BOM 决定编码和字节序，否则由新内容的标准声明决定（缺省 UTF-8）；原非 UTF-8 声明必须保留或显式替换。UTF-16/32 必须请求 BOM，传统编码不允许 BOM；无法表示的字符直接拒绝。
- **审批预览与解码警示**：需人工批准时先只读冻结规范路径、完整 diff 与原文件 SHA-256（新建为 `null`），落盘前复核未漂移。原文件有解码替换且写入含 `U+FFFD` 时附 `lossyDecode` 警示。预览超过 **1 MiB** 直接拒绝，不截断变更行。
- **`find` 与 `grep` 检索**：`find.pattern` 必填；`grep.pattern` 必填，`grep.include` 可选，支持跨行匹配与忽略大小写。`limit` 上限均为 **100000**，`find` 默认返回最多 **1000** 项，`grep` 默认最多 **100** 条匹配。
  - 目录搜索返回相对路径，单文件 `grep` 返回绝对路径，并遵守仓库 `.gitignore` 与 `.git/info/exclude`（跳过 `.git`、不跟随符号链接、搜索隐藏文件）。
  - **特殊文件拒绝与 FIFO 防阻塞**：搜索根经符号链接解析后必须是目录或普通文件；直接指定 FIFO、套接字、设备等特殊文件作为 `path` 返回 `INVALID_ARGUMENT`（`path is not a regular file`，工具未执行）。目录遍历中匹配 glob 且未忽略的非普通文件不打开、不写入 `find` 结果或 `grep` 匹配，计入末尾 `Not searched` 的 `unreadable` 数量和路径样本。`info/exclude`、`.git` 指针与 `commondir` 与 git 一样跟随符号链接（链接到 FIFO 也不阻塞），`.gitignore` 与 git 一样不跟随符号链接；四类均只读取普通文件并受大小上限约束。
  - 文件扫描在打开后先按句柄复核普通文件再读取；Unix 打开文件和目录使用 `O_NONBLOCK`（另带 `O_NOCTTY` 与 `O_NOFOLLOW`，目录另带 `O_DIRECTORY`），发现后被替换为 FIFO 也不会阻塞等待写端，也不会跟随调包后的符号链接。发现后打开时遇到非普通文件：目录搜索跳过并计入 `unreadable`，直接指定单文件的 `grep` 返回上述 `INVALID_ARGUMENT`；其他打开失败仍计入 `Not searched`。若调用上下文已取消则优先返回取消（`CANCELLED`），已获取的文件读租约在所有路径均释放。
  - **多行 `grep` 行边界与取消**：跨行匹配在单文件有界解码缓冲上按规范化后的文本（CRLF 先归一为 LF）一次枚举正则匹配，匹配数预算直接传给 RE2，不按后缀反复搜索，避免改变 `^`/`$` 锚点与空匹配语义。CR、LF、CRLF 均作为换行处理（CRLF 算一个换行），行游标单调前进并跳过已输出的行区间，行尾匹配的摘要偏移按 UTF-8 码点边界截取。除匹配枚举前后和每个匹配前外，单个匹配展开为多行输出的过程中也逐行检查取消：显式取消立即失败且不返回部分结果；超时（`DeadlineExceeded`）保留已收集结果并标记 `search.incomplete`（`TIMED_OUT`）。
  - 未检查的文件在末尾 `Not searched` 按原因给出数量，每类最多 10 个路径（二进制只计数）；遍历无法读取的目录同样提示。`grep` 达到上限提示可能仍有匹配，`find` 确认超过上限时提示截断，并建议缩小范围或提高 `limit`。默认超时 **15 秒**，超时保留已收集结果并标记 `search.incomplete`，取消不返回部分结果。

## 命令执行（`shell`）

- **权限匹配**：`allow` 只匹配完整命令段；允许附加参数必须显式写通配符。移除环境变量前缀、程序路径或尾部参数的候选仅用于匹配 `ask` / `deny`。各命令段按 `deny > ask > allow` 合并，无法静态分析时询问（原命令或已解析命令段命中 `deny` 时拒绝）。静态描述符复制（`N>&M`、`N>&-`）及目标原文恰为 `/dev/null` 的安全重定向不参与 allow 命令匹配；ask / deny 同时匹配原文和剥离后的命令。其他重定向（含引号或变量目标、`<>`、heredoc、here-string）、动态包装命令、命令替换、算术及复杂参数展开和续行不自动授权。非命令名位置允许 `$NAME` / `${NAME}` 简单变量展开，以及不构成独立 `{` / `}` token 的花括号字面量。命令规则不替换反斜杠。绝对路径规则先折叠 `.` / `..`、统一分隔符；Windows 盘符与 UNC 路径不区分大小写，Unix 路径区分大小写。

- **登录 Shell 与进程树回收**：`shell` 以 `bash -lc` 执行（继承登录环境 `PATH`），前台默认超时 **120 秒**、后台默认 **1800 秒**，上限均为 **24 小时**；终止时由原生进程监管器先温和停止再强制结束整棵进程树。
- **大输出落盘**：超出内联预算的大输出自动落盘至受管 Temp 并返回预览与 `details.textOutput.path`。
- **`kk-cli` 命令**：子进程可直接调用 `kk-cli` 查询协作空间、其他环境、MCP、插件和语言服务。`kk-cli lsp` 提供跳转定义、工作区符号和 Java 反编译，由所在 Daemon 的共享语言服务器执行；Local Agent 使用同一组命令。

### 后台命令

`shell` 传入 `background: true` 时立即返回 Job ID，命令结束后自动送达 `<job_result>` 并继续当前执行。`title` 可选，缺省取命令首个非空行。工具结果详情为 `kind=job.started`，携带 `jobId`、`jobKind=SHELL`、`title` 与 `deadlineAt`。结果的退出原因写在 `error`，输出写在 `report`；远端以失败帧结束时只有文本，退出说明与输出同在 `error`。后台命令随对话停止，不用于启动需要长期存活的服务。

## 后台任务查看与停止

当前执行提供 `task` 或 `shell` 时，自动附带内部工具 `job_list` 与 `job_cancel`；子 Agent 适用相同规则。两者不出现在 Agent 可选配置与能力清单，不需要审批，也不进入 shell 权限规则。

- `job_list()` 读取当前线程未结束的子任务和后台 shell，按启动时间、Job ID 排序；每项展示身份、类型、标题、状态、已运行时长、Agent 或命令、动作或等待数量、时限。空列表返回 `No background tasks are running.`。结果自动送达，不应反复调用来等待。
- `job_cancel(ids)` 接受 1～20 个 Job ID，逐项返回已请求停止、已经结束或不存在。仅可操作当前线程自己启动的任务；子任务停止覆盖其后代，其他任务不受影响。取消回执在当前步骤边界写入，不作为新模型输入；先完成的任务保留原结果。

线程快照还会合并驱动上报的原生任务。后台 shell 显示截止时间，不重复显示活动描述；请求取消后显示 `STOPPING`，不可重复停止。云端压缩保留未结束命令的任务 ID、标题、`SHELL` 类型、命令首行和截止时间，不终止任务或改变回执交付方式。

## 用户问卷（`ask_user`）

- `questions` 至少一题，答案按题目位置对应。题目默认单选，`multiple=true` 允许多选。每题选项的 `label` 必须唯一；单选最多一个 `recommended` 选项。选项为空表示只接受自定义回答。
- 拒答不得带答案；作答必须按顺序答完所有题。每题至少一个非空白答案，去除首尾空白并去重后，单选必须恰有一项。每题最多一个自定义答案，排在按原顺序排列的选项之后。校验错误不回显答案。

## 子代理后台委派（`task`）

模型请求中的子 Agent 参数逐项保存可空 `environmentId`。当前执行只暴露环境为空或与本次执行环境相同的子 Agent；未选择环境时只暴露云端子 Agent。全部被过滤时既不展示可用子 Agent 段，也不提供 `task` 工具。请求其他环境的子 Agent 时，拒绝信息说明原因并列出当前可用名称。同一父 Agent 配置内名称必须唯一，不提供别名。派发和续接按当前 Agent 重新校验工具与子 Agent 权限及环境绑定，移除工具或子 Agent 后该调用记为失败并交回模型。

新建任务按系统设置 `aiRuntime` 限制并发。`subagentMaxConcurrency` 限制单个父分支的未完成 Join 数，`subagentMaxDepth` 限制深度（根为第 1 层），两者至少为 1。`subagentMaxTotalConcurrency` 限制全局未完成子任务数，0 表示不限。超过任一限制则拒绝新任务，向运行中的任务追加不占新名额。

- **立即返回**：`task(title, subagent_type, prompt, max_turns?, thread_id?)` 登记子线程和 `NOTIFY_PARENT` Join 后，以普通成功工具结果返回。`title` 必填，规范化空白后为 1～200 字符；Join 同时记录模型工具调用 ID。Job ID 是该工具调用的持久 UUID。
- **结果交付**：工具文本告知 Job ID、`thread_id`、结果自动送达且不要轮询。详情为 `kind=job.started`，携带 `jobId`、`jobKind=SUBAGENT`、`title`、`threadId`。子线程及其后台任务全部收敛后，Join 冻结且只产生一条 `<job_result>` 回执；完成和失败唤醒父执行，沿用其冻结身份，同一输入边界的回执合并处理。
- **续接与防重**：传入 `thread_id` 沿用已完成子线程的历史，创建新 Job，不允许换 Agent。运行中的子任务在树锁内向当前冻结执行追加用户消息，返回 `kind=job.appended`、原 `jobId` 和 `threadId`，不新建 Join 或第二条回执。`max_turns` 不适用于追加，传入会被拒绝。续接只需 `thread_id` 和 `prompt`；省略 `title` 沿用最近 Job 标题，省略 `subagent_type` 沿用原角色，显式换角色被拒绝。停止但未收敛的子执行明确拒绝追加，待其收敛后才能建立新 Job。同一工具调用重试或节点切换后回放首次结果；追加命令即使在原 Job 已收敛后重放，也不会创建新 Job。追加与新 Job 的写入都在树锁内复核，避免收敛竞态丢失消息。
- **预算与停止**：`max_turns` 为阶段汇报软预算，首次达到预算时提醒，此后每增加 5 步再次提醒；提醒说明已用步骤与预算，并要求汇报已完成、未完成和阻塞，不强制终止。仅内置 Agent 使用 `aiRuntime.subagentMaxTurns` 指定的默认正整数预算；Local 原生运行无法中途注入提醒，显式传入 `max_turns` 会被拒绝，省略时 Join 不设置预算。父执行停止会停止全部后代。取消回执与其他回执一样排队，但不构成模型输入需求。进行中的模型请求和工具批次保持 head 不变；到步骤边界，有正常输入时一起收取，否则只把取消回执写在步骤之间，不开启模型步骤。没有其他任务或输入时，父执行收敛为 `IDLE`；中间层通过无模型结算把自身已完成的结果交给上级。
- **压缩子执行**：标题为 `Compact conversation`，没有对应的模型工具调用 ID。

## 失败三段式与超时恢复边界

模型可见错误统一按三段英文事实书写（发生了什么 · 执行事实 · 下一步），其中「执行事实」严格区分三种真相，绝不编造：

| 失败场景 | 固定执行事实声明 |
| --- | --- |
| 派发前校验失败、权限拒绝、未绑定环境或宿主未就绪 | `The tool was not executed.` |
| 已启动执行后的确定性业务或命令失败 | `The tool ran but failed; side effects may have occurred.` |
| 超时、取消、提交不明或远端断连 | `Whether the tool took effect cannot be confirmed.`（`shell` 仍保留真实 `EXITED` / `TIMED_OUT` / `CANCELLED`） |

`task` 执行阶段复核发现父 Agent 已不可用时属于派发前拒绝，使用 `The tool was not executed.`

远端执行预算（`request.timeout`）与终态传输恢复窗（`terminalDeliveryGrace`）严格分离：Platform 仅等待一次 `request.timeout + terminalDeliveryGrace`（增量输出与重连均不续期），到期仍缺终态即标为 `UNKNOWN`、取消远端并禁止重放。

## 参考文档

- [Common](../common.md)：领域错误模型、严格 JSON 编解码与统一输入 Schema

---

上级：[Harness](README.md) · [Server](../README.md) · [系统设计](../../system-design.md)
