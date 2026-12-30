# kk-cli 命令参考

想查当前会话或调用工具，在 Agent 正在执行的回合里运行 `kk-cli`。想检查执行环境（Environment）卡片、启动守护进程（Daemon）或恢复草稿，在安装卡片的宿主机终端运行。普通终端即使能打开帮助，也没有回合的执行权限。

宿主机上用卡片自带的程序调用。下文用 `kk-cli` 代替完整路径：

- Linux / macOS：`~/.kk-studio/environments/<deploymentUUID>.<environmentId>/lib/kk-cli`
- Windows：`%USERPROFILE%\.kk-studio\environments\<deploymentUUID>.<environmentId>\lib\kk-cli.exe`

绑定卡片要用部署 UUID 和环境 ID 组成的完整选择器。回合内指定环境只写当前部署内的数字 ID。

## 命令树总览

```text
kk-cli [--json] GROUP COMMAND [SUBJECT] [OPTIONS]
├── Agent 执行期：space, user, group, session, trash, thread, workspace,
│                 schedule, env, resource, lsp, mcp
├── 宿主机运维：daemon (bind, start, check, ide-recovery), --version
└── 内部辅助：install-lock, __native-helper, __login-environment
```

**离线查用法**：无参数、`--help` 或 `-h` 显示总帮助。`kk-cli GROUP` 或 `kk-cli GROUP --help` 列组内用法，`kk-cli GROUP COMMAND --help` 查单条命令。帮助不需要执行句柄，即使加 `--json` 也输出文本。

```sh
kk-cli thread
kk-cli thread history --help
kk-cli daemon ide-recovery --help
```

**读命令格式**：表中省略 `kk-cli`，方括号表示可省略。以 `thread history [T] [--limit N] [--detail]` 为例：

- 位置主体紧跟命令，不能以 `-` 开头。这里 `T` 是对话分支 ID，省略则读当前公开根分支。
- 选项不可重复。`--limit 1` 与 `--limit=1` 等价；值以 `--` 开头时用等号形式，含空格的值用引号作为一个 Shell 参数传入。
- `--detail` 这样的开关不带值。`mcp` 的工具参数和 `env exec` 的远端参数另见各节。

## 一、Agent 执行期命令簇

先用只读命令定位当前协作空间、工作目录和分支，再决定是否操作其他目标：

```sh
kk-cli space show
kk-cli --json thread status
kk-cli thread history --limit 1 --detail
```

`space show` 给出当前位置，不是完整目录。`thread status` 给出分支 ID 和历史头；`history` 读最近可见消息。要找其他会话，用 `space list topics`，再把返回的分组或会话 ID 交给 `space list` 逐层展开。只找本人资产则用 `user list`。

### 调用身份与参数边界

在内置 Agent（Builtin）回合的 `shell` 或本地 Agent（Local Agent）执行内，Daemon 把 CLI 目录加入 `PATH`，注入本机进程间通信（IPC）地址 `KK_IPC_ADDR` 和执行句柄 `KK_EXECUTION_HANDLE`。

CLI 以仅驻留内存的短期句柄作为 Bearer 凭据调用回环 `POST /v1/call`，其中 `env exec` 走 `POST /v1/exec` 流。句柄绑定当前执行、控制目标、冻结的分支工作目录（`cwd`）及本机环境所有者标记。执行结束、取消、超时或撤销后失效，不跨 Daemon 重启。正在处理的本机请求也受执行上下文取消约束；取消不等于撤回服务端已接纳的操作。

- Studio 操作经当前 `READY` 连接的 `capabilities` 流发送 `EXECUTION_CALL`，不转发本机 Bearer。Studio 按来源环境、执行 ID、控制 ID、冻结目录重新查找执行，再按**实际执行用户**、有效空间、资源可见性及业务权限检查操作。Builtin `process.exec` / Local `local-agent` 并不是提升身份或访问其他空间的授权。
- 语言服务器协议（LSP）请求由 Daemon 本机处理；宿主模型上下文协议（MCP）调用在本机执行、受 Studio 授权约束，`user:` 工具在 Studio 执行。复制、远程执行和原件下载另查 `file` / `exec` 能力与授权。受管 Temp 产物位于 `<cwd>/.kk-studio/temp/<deploymentUUID>/<environmentId>/<tempId>/`；路径属于执行环境所在宿主，不是浏览器或 Studio 的本地路径。

常规 IPC `args` 为可选主体加成对的 `--name`、`value`；CLI 把通用选项按名称排序，开关传 `true`。Studio 转发的 `args` 最多 256 项，每项最多 4096 个 UTF-16 代码单元；必须是有效 UTF-8，控制字符通常拒绝，`--message` 值及 MCP 参数值可含 CR、LF、Tab。IPC 请求上限 1 MiB，`/v1/call` 响应上限 4 MiB，向 Studio 同时最多 64 个待完成调用。

业务 ID（空间、用户、Agent、环境、分支、会话、Entry、执行、控制、附件、Job、交互、排期等）使用完整规范正十进制（不带正号或前导零，上限 `9223372036854775807`）。`--expect-version` 是允许 `0` 的规范非负十进制。`--key` 则是规范小写带连字符 UUID，不是业务 ID；下表标为 `[--key K]` 的命令由 CLI 补生成，在线路上必传。确认令牌、原件引用中的令牌和部署 UUID 也不是业务 ID。

### 输出、错误与重放

全局 `--json` 只能放在命令组之前，不发往 Studio；不支持 `daemon`、`env exec` 或 `--version`。一般成功退出 `0`、结果输出到 stdout（默认紧凑文本，JSON 模式输出单行 JSON）；失败退出 `1`、诊断输出到 stderr。`env exec`、Daemon 注册拒绝及内部命令的退出码另见对应节。不要仅凭退出码判断异步业务已经完成；也要检查各命令的状态和业务字段。

脚本应分别读取标准输出（stdout）和标准错误（stderr）。普通对象默认按字段名排序，显示为 `字段=值`，字段间隔两个空格。用 `--json` 时，业务诊断为 `{code,outcome,message[,key]}`。先看 `outcome` 判断操作是否可能已经发生，再按 `code` 排查。

| `outcome` | 含义与下一步 |
| --- | --- |
| `NOT_STARTED` | 明确拒绝。参数错误 `INVALID_ARGUMENTS` 先查帮助和大小限制；`EXECUTION_REQUIRED` 回到活跃回合；`FORBIDDEN` 核对身份和目标可见性；`UNAVAILABLE` 检查能力或可用性。跨空间或不存在的资源也可能表现为无权访问。 |
| `FAILED` | 已知失败，不等于没执行。检查错误消息和目标当前状态。 |
| `UNKNOWN` | 缺少可靠回执，例如 `OUTCOME_UNKNOWN` 或没有明确语义的 `CONFLICT`。保留原始参数和返回的 `key`（如有），先查目录、目标状态、历史或回执，不自动补发。 |

Daemon 不会在断连重连后重放 Studio 调用。只有提供幂等键并有对应回执语义的命令才能按原作用域、原键、原参数核对或请求重放；**再次省略 `--key` 会生成新键，不是重试。**

相同键不得改目标、消息、版本前置条件或其他实际请求参数；旧回执不绕过当前权限。没有键的写入、确认操作、工具调用和跨环境操作不应在结果未知时直接重跑。创建请求若收到 `CREATION_IN_PROGRESS` / `CREATION_LEASE_LOST`，原结果尚不能确认；`CREATION_ABORTED` 表示原创建已终止。不为试探状态另发新键。

### 1.1 `space` — 查看当前协作空间目录

| 命令 | 作用域与结果 |
| --- | --- |
| `space show` | 查看当前空间、公开分支所在目录及 Agent、环境的定位窗口、当前工作区模式和路径。窗口带省略计数，不是完整列表。 |
| `space list [TARGET] [--from ID] [--limit N]` | 不带 `TARGET` 只列 `topics`、`agents`、`environments` 三个集合名，不接受分页。指定集合、分组或会话时列直接条目。`topics` 从目录顶部开始，会话下只列公开分支。环境列表含在线状态。 |
| `space info ID` | 按 `list` / `find` 返回的 ID 查看当前空间内可见资源详情；Agent、环境可包含所有者和共享信息，不返回凭据。 |
| `space find NAME [--in TARGET] [--from ID] [--limit N]` | 按名称做不区分大小写的子串匹配；不传 `--in` 时搜索本空间目录和可见资产，指定分组则搜索其子树。 |

`TARGET` 可用 `topics`、`agents`、`environments`，或同空间可见分组、会话的数字 ID。`root` 是写入时的父级标记，不是集合名。分页默认 20，范围 1–100；继续使用响应的 `nextFrom`，不要换搜索词或范围。锚点须仍匹配原查询，否则返回 `UNAVAILABLE`。页大小还受 64 KiB 上限约束，响应的 `budgetLimited` 表明按字节缩短。

### 1.2 `user` — 查看个人资产

| 命令 | 结果 |
| --- | --- |
| `user info` | 当前执行用户的账号信息。 |
| `user list [TARGET] [--from ID] [--limit N]` | 不带主体只列 `agents` 和 `environments` 两个集合名，不接受分页。指定集合时列本人所有的该类资产。 |
| `user inspect ID` | 查看本人所有的指定 Agent 或环境，不读取他人共享的资产。 |
| `user find NAME [--in TARGET] [--from ID] [--limit N]` | 按名称查找本人资产，缺省搜索两类；分页同 `space`。 |

在空间中发现可见的 Agent 或环境不保证可以用它提交回合、设置排期或跨机操作。个人资产查询也不允许跨部署或失去当前空间执行资格后继续调用。

### 1.3 `group`、`session` 与 `trash` — 管理会话目录

`PARENT` 为 `root` 或当前空间内普通分组 ID。能查看目录不代表能修改；写入按当前空间和目标业务规则复核。移动或排序须指定旧父级和新父级；`--before`、`--after` 二选一，参照必须仍在目标父级且为同类兄弟，均省略时追加到末尾。旧名称或父级改变时读回再决定（`DIRECTORY_CHANGED`）；参照改变为 `DIRECTORY_ANCHOR_CHANGED`。

| 命令 | 行为与前置条件 |
| --- | --- |
| `group create --name NAME [--parent PARENT]` | 在指定父级创建分组，默认 `root`。 |
| `group rename G --name NAME --expect-name OLD` | 原名称仍匹配才改名。 |
| `group move G --to PARENT --expect-parent OLD_PARENT [--before G2] [--after G2]` | 移动或重排，不准把分组移到自身或后代下（`GROUP_CYCLE`）。 |
| `group remove G` | 只删除空分组（否则 `GROUP_NOT_EMPTY`）。 |

**会话**：`S` 是会话 ID，`T` 是分支 ID。新建空会话选 `create`，保留一段历史另建会话选 `fork`，只要历史文件选 `export`。

| 命令 | 行为与前置条件 |
| --- | --- |
| `session create --title TITLE --agent A --environment E --workspace-mode MODE [--cwd PATH] [--parent PARENT] [--key K]` | 创建会话和 `main`，不发消息；默认父级 `root`。Agent 与目标环境须允许使用且匹配绑定环境。 |
| `session rename S --title TITLE --expect-title OLD` | 原标题仍匹配才改名。 |
| `session move S --to PARENT --expect-parent OLD_PARENT [--before S2] [--after S2]` | 移动或重排会话。 |
| `session remove S` | 移入回收站，不删除宿主文件；有活动执行、工作区操作、排期引用或不允许的关联会话删除范围时拒绝。 |
| `session fork T --at ENTRY --title TITLE --environment E --workspace-mode MODE [--cwd PATH] [--parent PARENT] [--key K]` | 从同空间可见公开分支 `T` 的历史切点派生新会话，不发送消息。切点须是源路径上的 `TURN_END`；需要托管历史版本时不以当前文件代替缺失的版本。 |
| `session export [S]` | 默认当前公开会话；可指定同空间可见会话。在同一只读快照中固定各用户分支的历史头。读取前检查执行仍有效，上传前及文件末尾再次核对执行与目标会话可见性，失权则中止发布。成功时将 `session-<sessionId>-history.md` 发布到来源执行冻结目录下的受管 Temp，返回 `{path}`（宿主绝对路径）。 |

`MODE` 为 `MANAGED` 或 `EXISTING`。`MANAGED` 禁传 `--cwd`，由服务安排托管目录；`EXISTING` 必须传符合目标宿主系统的已有绝对目录，不能把 CLI 机器上的相对路径带过去。`session create`、`session fork` 另要求来源执行满足 [委派准入](#18-跨会话派发与跟踪)，成功返回 `sessionId`、`threadId`、`threadName`（`main`）、`key`，不是派发回执。

**回收站**只对当前空间所有者（Owner）开放，包括预览和恢复。

| 命令 | 行为与前置条件 |
| --- | --- |
| `trash list [--from S] [--limit N]` | 按回收站位置分页，默认 20，范围 1–100；返回 `sessions`（`sessionId`、`title`、`position`），无独立游标字段，续页传末项 ID，该项必须仍在回收站。 |
| `trash restore S --to PARENT` | 从回收站恢复到指定位置，相关旧删除确认失效。 |
| `trash delete S [--confirmation TOKEN]` | 缺省只返回 `confirmationRequired:true` 和将受影响的 `sessions`、`threads`，**不签发令牌**。带令牌才请求永久删除。 |

永久删除必须由同一用户在 Web 回收站核对当前删除范围并取得该请求的确认令牌（`POST /api/chat-spaces/{spaceId}/trash/{id}/delete-confirmation`）；CLI 预览、Shell 批准、Agent 自行判断均不代替用户确认。令牌绑定用户、空间、目标及当前关联会话和分支范围；重做 Web 预览替换令牌，范围变化时须重新确认（`TRASH_CONFIRMATION_REQUIRED`）。有关联会话不在回收站、执行未结清或仍有排期引用时拒绝删除。确认提交后丢失回执，先查回收站，不重复删除。

### 1.4 `env` — 跨环境文件复制与远程执行

用 `space list environments` 发现当前空间内可用的环境 ID 和在线状态。两种操作都由 Studio 按实际执行用户核对源、目标权限和当前连接；路径使用对应宿主的绝对路径。Daemon 生成内部请求键、仅提交一次 start；只有新准入返回的授权可开对等数据流。连接可复用，新建时先走中继，条件允许时再升级到 P2P。结果丢失仅按原请求键或数字 `operationId` 查询（最多 20 秒，调用取消或查询失败可提前结束），不重发操作或重新开流。CLI 不提供用于复用该键的选项。

| 命令 | 行为与结果 |
| --- | --- |
| `env cp --from E1 --to E2 --src ABS_PATH --dst ABS_PATH` | 两个不同环境须就绪，可有一端是本机。只复制普通文件，源末段不能是符号链接。目标父目录须已存在且支持硬链接；暂存、校验长度和 SHA-256，再凭发布授权原子发布。复制最多 30 分钟。仅 `COMPLETE` 成功，JSON 为 `{operationId,status}`；`DESTINATION_EXISTS` 表示目标已存在且不覆盖，`SIZE_MISMATCH` / `DIGEST_MISMATCH` 表示校验失败，`NOT_STARTED` / `FAILED` / `UNKNOWN` 区分未开始、已知失败和未知。非 `COMPLETE` 向 stderr 诊断并退出 `1`。 |
| `env exec E --cwd ABS_PATH -- COMMAND [ARG ...]` | 目标必须是另一张已就绪且有权使用的卡片。`--` 后为完整非空 `argv`，不拼装成 Shell 命令；不转发 stdin，原样流式转发 stdout、stderr，不支持 `--json`。 |

`env exec` 的目录和参数不能含 NUL，`ExecOpen` 最多 8 KiB；源端每 2 秒发心跳，目标端租约 5 秒，执行最长 24 小时。收到退出码时按远端退出码退出：Windows 原样传递，其他平台大于 255 时诊断并退出 `1`。未启动、被终止但没有退出码或结果未知同样退出 `1`，可知时附数字 `operationId`；若准入回执丢失且未查到操作 ID，可能只带内部请求键。远端退出 `1` 本身不代表 CLI 拒绝请求。

### 1.5 `mcp` 与 `resource` — 工具和文件原件

| 命令 | 行为 |
| --- | --- |
| `mcp list [SERVER] [--all-parameters]` | 无主体列可用服务名称及说明（宿主服务和当前用户的 `user:` 服务）；传服务名才列其工具签名。`--all-parameters` 只可用一次且须指定服务，展开工具签名中默认折叠的可选参数（超过 2 个时折叠）。 |
| `mcp call SERVER --tool TOOL [--FIELD VALUE ...]` | 用列表中的完整服务名和精确工具名。普通服务名调用宿主 MCP，`user:` 前缀调用当前用户在 Studio 的个人工具。`SERVER --tool TOOL` 三项顺序固定。 |
| `mcp call SERVER --tool TOOL --args JSON` | 用一个 JSON 对象提供所有参数，可用 `--args -` 从 stdin 读取；不与键值参数混用。 |
| `resource download resource://files/UUID` | 必须传完整原件链接；Studio 校验当前执行和有效读取凭据，文件须仍为活跃存储对象。该 UUID 是可分享的读取凭据，不是会话或文件业务 ID；不要将链接写入公开日志。单个文件最多 2 GiB，读取限时 3 分钟，还受受管 Temp 配额限制。成功后原子发布到来源执行的 Temp。文本模式第一行是宿主绝对路径，第二行是媒体类型、两个空格、字节数和 ` bytes`。JSON 返回 `path`、`mediaType` 和整数 `sizeBytes`。 |

键值还接受 `--key=value`；字段名不可重复，保留名或不能作为选项的字段用 `--args`。可根据工具 Schema 推断明确的标量类型，有歧义或需要字面 `@` 开头的值时用显式 JSON。`--key @path` 读取本机普通文件。宿主工具读取有界 UTF-8 文本；个人工具依 Schema 读取文本或通过签名 PUT 上传文件并改用该操作的原件引用（最多 32 文件，总量不超过 2 GiB）。文本读取和 stdin JSON 各有 1 MiB 上限，还须满足 IPC / 转发参数的更小限制。

宿主工具在发现和实际调用前须通过 Studio 授权；已进入本机工具执行的请求在就绪连接断开后最多有 15 秒的授权宽限，断连期间不允许靠宽限跳过新调用的授权。短工具文本直接显示。内联媒体、二进制、超过 64 KiB 的文本和插件产物可写入受管 Temp 并返回宿主路径；写入失败不重新调用工具。工具参数、授权和执行错误在 stderr 输出；JSON 模式为 `{target,tool,issue}`，无法确定是否执行时另有 `outcome:"UNKNOWN"`。个人工具上传失败时不调用工具；已发出调用后若结果丢失，文件传输流程只能查同一操作状态，不能再次调用。

### 1.6 `lsp` — 定义、工作区符号与 Java 类

| 命令 | 参数与结果 |
| --- | --- |
| `lsp list` | 列本机语言服务器、来源、版本、文件扩展名、可用状态和不可用原因。服务 ID 为 `clangd`、`gopls`、`jdtls`、`pyright`、`rust-analyzer`、`typescript-language-server`；能列出不代表当前平台可安装。 |
| `lsp install SERVER` | 安装列表中可安装的 Daemon 固定版本，由当前环境使用者发起；已可用时不重复安装。缺少对应平台资产、运行时或下载条件时失败。 |
| `lsp uninstall SERVER` | 仅本机环境所有者可卸载受管安装；不删除宿主自行安装的语言服务器，仍在使用时拒绝。安装和卸载返回 `{info,changed}`。 |
| `lsp goto-definition PATH --line LINE [--character CHAR]` | 行、字符从 1 开始；默认字符 1，按 Unicode 码点计数并转换成语言服务器的位置编码。结果按行显示位置（可用时为 `路径或 URI:行:列`），无结果显示 `No results found`。 |
| `lsp workspace-symbols PATH --query QUERY [--limit N]` | 按文件定位工作区，搜索非空白查询。CLI 范围 1–100，默认 20；每行 `名称 (种类) - URI`，无结果显示 `No symbols found`。 |
| `lsp java-decompile PATH --target TARGET` | `PATH` 所在工作区须有 JDTLS。`TARGET` 是本机类文件路径、`jdt://` URI 或含该 URI 的查询结果行。含空格时传为一个参数。返回类文本。 |

这些命令只访问当前 Daemon 的语言服务，须启用 `lsp`，不能填写目标环境，也不走 Studio 执行 RPC。`PATH` 是现有文件；相对路径及类文件目标按调用 CLI 进程的工作目录转为绝对路径，不以浏览器、Server 或 `PATH` 的父目录解析。查询的 IPC 参数是绝对路径主体和成对选项，Daemon 复核后才转换为内部位置参数。查询时限 180 秒，也受上层 `shell` 或所属执行的更短时限约束；响应过大或没有可用语言服务时给诊断，不静默截断。

### 1.7 `workspace` — 核对分支文件版本

未指定 `T` 时使用当前公开根分支；指定 `T` 须为同空间可见的公开分支，同时有权使用其环境。历史位置使用该分支路径上的 `TURN_END` Entry ID，不是 Git 提交 ID 或执行控制 ID。

| 命令 | 行为 |
| --- | --- |
| `workspace inspect [T]` | 返回实际目录模式、目录和当前版本状态。 |
| `workspace checkpoint [T] --entry ENTRY` | 查已有文件版本或缺失原因，不拍摄快照。已有目录不产生托管版本。 |
| `workspace diff [T] --from ENTRY --to ENTRY` | 比较两个历史文件版本；切点无效、版本不可用或环境无法提供差异时拒绝，不用当前文件替代。 |
| `workspace rebuild T [--confirmation TOKEN]` | 空闲且基线已失效的托管会话才可重建，须当前空间 Owner、可用环境及明确用户确认。省略令牌返回预览；确认后以宿主**当前文件**重建基线，不是恢复历史版本。 |

重建预览返回 `confirmation`、`threadId`、`sessionId`、`environmentId`、`cwd`、`reason`、`threads`；向用户说明会影响的分支后取得明确确认，才提交预览的原令牌。该规范 UUID 有效期 5 分钟，绑定用户、空间、会话与目标分支、环境实例、工作目录、失效原因和各公开根历史头；重新预览替换旧令牌，变更、过期或已消耗时报 `WORKSPACE_CONFIRMATION_REQUIRED` 或当前状态冲突。Shell 批准不代替业务确认。若结果未知，先检查工作区状态和环境，不能用新令牌盲目再做一次。

### 1.8 跨会话派发与跟踪

`session create`、`session fork`、`thread branch`、`thread send`、`thread stop` 的来源必须是同空间的活跃公开根控制、委派深度为 0，且当前执行用户是来源 Agent 所有者并显式开启委派。`branch` / `send` 使用派发账本：每个来源控制最多接纳 8 条，同时占用最多 4 个目标控制，被委派控制不能再向外派发。`send` / `stop` 禁止以来源分支为目标；`branch` 可以从来源自己的历史分叉，实际派发到新分支。来源停止不会级联停止已接纳的公开工作。

| 命令 | 行为与结果 |
| --- | --- |
| `thread branch T --at ENTRY --name NAME --message MESSAGE [--key K]` | 在目标公开分支所在会话，按指定历史切点建新公开分支，用来源 Agent 发首条消息。切点须是源路径上的 `TURN_END`；需要托管历史版本时不以当前文件代替缺失的版本。 |
| `thread send T --message MESSAGE [--attachments IDS] [--key K] --head ENTRY --agent A [--model MODEL]` | 在其他公开分支以匹配的历史头开启工作。`--model` 为纯数字时选择 Builtin 模型 ID，否则为 Local 模型名；仍按目标设置验证。`IDS` 是逗号分隔的附件 ID，无空格，不绕过附件授权。 |
| `thread send T --message MESSAGE [--attachments IDS] [--key K] --control C` | 追加给指定的活动控制；不得同时传 `--head`、`--agent` 或 `--model`。 |
| `thread wait T --key K [--timeout SEC]` | 按键核对当前来源控制、实际用户、空间派发到 `T` 的命令。默认 10 秒，范围 0–15；`0` 只查一次。返回 `threadId`、`key`、`status`、`controlId`、`appliedEntryId`、`timedOut`。超时仍可返回 `QUEUED`；`APPLIED` 表示命令已应用，不是 Agent 回复。 |
| `thread stop T --control C [--key K]` | 对同空间另一公开分支的指定控制提交停止请求，目标控制须同一实际用户，且通过当前授权和状态校验，不要求来源亲自派发。回执含 `threadId`、`controlId`、`status`、`key`；`STOPPED` 已写停止边界，`REPLAYED` 表示同键精确重放，不保证进程已退出。 |

**怎样确认消息送达？** `branch` 和 `send` 返回 `sessionId`、`threadId`、`commandSequence`、`controlId`、`key`。按回执选择下一条命令：

```mermaid
---
title: 派发跟踪
---
flowchart TD
  A[收到派发回执] --> B[用目标分支和原键查询]
  B --> C{查询结果}
  C -->|仍在排队| D[稍后再查]
  C -->|已应用| E[查目标分支历史看回复]
  C -->|其他结果| F[核对状态或诊断]
```

例如回执的 `threadId` 是 `33`，原键保存在 Shell 变量 `key` 中，就用 `kk-cli --json thread wait 33 --key "$key" --timeout 0` 查一次。分叉后要用**新分支**，不要传原分支 ID 或命令序号。查到 `APPLIED` 后，可用 `kk-cli thread history 33` 查看是否已有回复。

派发重放按来源控制、用户、空间、源/目标和请求内容核对，键冲突返回 `IDEMPOTENCY_KEY_REUSED`；达到配额为 `DELEGATION_LIMIT_EXCEEDED` 或 `DELEGATION_CONCURRENCY_EXCEEDED`。`HEAD_CHANGED` 或 `TURN_TARGET_INACTIVE` 时先重读目标状态；换历史头或控制属于新请求。

### 1.9 `thread` — 历史、状态与控制

省略 `T` 的读取以当前执行树的公开根为目标；其他目标必须是同空间可见的公开分支，不接受内部子 Agent 分支。`thread status` 只向同一实际用户、同一空间披露活动控制、Agent 和等待细节。

| 命令 | 行为 |
| --- | --- |
| `thread status [T]` | 返回 `threadId`、`sessionId`、`name`、`status`（`RUNNING`、`WAITING`、`EXIT_PENDING` 或 `IDLE`）、`headEntryId`、`version`、`updatedAt`，以及有权查看时的 `activeControlId`、`agent`、`waiting`。 |
| `thread history [T] [--from ENTRY] [--around ENTRY] [--limit N] [--detail]` | 默认查最近可见消息，页内从旧到新。`--from` 向前翻页、`--around` 查锚点附近，两者互斥；锚点须在当前可见历史中。摘要最多 160 字符，`--detail` 常规最多 2048 字符，窗口大时可进一步缩短。 |
| `thread search QUERY [--in SCOPE] [--from ENTRY] [--limit N]` | 按消息文本搜索，查询最多 1024 UTF-8 字节。缺省当前公开分支；`SCOPE` 可为公开分支、会话、分组（含子树）ID 或 `topics`（本空间目录）。明确指定不可见目标时不回退到更广范围。 |
| `thread settings [T]` | 查看目标分支可用 Agent 和模型设置，用于选择送入下一回合的设置。 |
| `thread jobs [T]` | 查询可见作业及当前控制，供 `cancel-job` 使用。 |
| `thread interactions [T] [--cursor CURSOR]` | 列出可代办的待审批和待回答交互，每页最多 100 项。`hasMore` 为真时，把返回的 `nextCursor` 原样作为同一分支下次查询的 `--cursor`；末页不返回 `nextCursor`。每页都重新核对资格。 |

历史和搜索返回 `{items,nextFrom,omitted}`，默认 20，范围 1–100；续页使用 `nextFrom`，不是自行选页末（历史页显示顺序和翻页方向相反）。最多 32 KiB，`BYTE_LIMIT` 表示按响应体积截页；范围过大或历史扫描超限返回 `SCAN_LIMIT`，应缩小查询范围。搜索最多覆盖 128 个候选分支；目录范围还受分组和会话个数限制。

**修改分支或中止工作**：从 `status` 核对历史头、版本和活动控制，从 `jobs` 核对作业 ID。

| 命令 | 行为 |
| --- | --- |
| `thread merge --from T1 --to T2 --from-head H1 --to-head H2 --message MESSAGE [--key K]` | 同一托管会话的两个不同公开分支。按两侧历史头核对，可能启动模型工作；返回 `key` 和 `merge`，不等于合并工作已完成。 |
| `thread compact T --head ENTRY` | 对空闲分支按匹配的历史头请求压缩，须允许手动压缩，可能调用模型。 |
| `thread abandon T --execution X --expect-version V` | 对匹配的待确认退出执行停止等待；不代表执行进程已退出。 |
| `thread yolo T --enabled BOOL --expect-version V` | `BOOL` 是 `true` 或 `false`。按预期版本修改；CLI 不能开启 YOLO，开启须由用户从 Web 操作（`YOLO_ENABLE_REQUIRES_USER`）。YOLO 不授予额外权限。 |
| `thread cancel-job T --control C --job J` | 仅向匹配的目标控制和 Job 请求取消，不等于进程已退出。 |

**代办交互**：用 `thread interactions T` 找到交互 ID `I`，再按类型选择操作。

| 命令 | 行为 |
| --- | --- |
| `thread approve T --interaction I [--key K]` / `thread deny T --interaction I [--key K]` | 批准或拒绝适用的工具审批。 |
| `thread answer T --interaction I --answers JSON [--key K]` / `thread decline T --interaction I [--key K]` | 回答或拒答问卷。JSON 仅包含 `answers`：Builtin 用按问题顺序排列的字符串二维数组，Local 用以问题 ID 为键的对象，值按题目规则提供 `text`（字符串）或 `selected`（选择项数组）。 |

交互代办要求来源与目标属于同一个实际用户、同空间、不同 Agent 且不同控制，禁止自批、自答；不能凭看得到会话去处理其他用户的交互。重放仍核对目标、交互状态和请求键。结果中的决定或命令状态不等同于工具已经成功执行。线程操作被拒绝或回执未知时，CLI 将诊断写入 stderr 并退出 `1`。`UNKNOWN` 不代表操作未执行，核对原请求后再决定是否重试。

### 1.10 `schedule` — 当前空间排期

| 命令 | 行为 |
| --- | --- |
| `schedule list [--from ID] [--limit N]` | 按 ID 升序列当前空间排期，默认 20，范围 1–100，返回 `items` 和可选 `nextFrom`。 |
| `schedule info ID` | 查看排期设置和当前版本。 |
| `schedule create` | 以实际执行用户创建排期，默认 `--enabled true`。同键重放必须是同一创建请求。 |
| `schedule modify ID --expect-version V` | 至少修改一个字段；不传目标参数则保留目标。 |
| `schedule enable ID --expect-version V` / `schedule disable ID --expect-version V` / `schedule remove ID --expect-version V` | 按预期版本启用、停用或删除排期。版本冲突时读回设置，不用新版本盲试。 |

**创建与修改**：`create` 必传 `--title TITLE`、`--message MESSAGE`、`--agent A`、`--trigger JSON`、`--time-zone TZ` 和下表的一组目标参数。另可传 `--enabled true` 或 `--enabled false`，以及 `[--key K]`。`modify` 在 ID 和版本后只传上述创建必填项中需要修改的字段，改目标时整组替换；启停单独用 `enable` / `disable`。

| 目标参数（只选一组） | 约束 |
| --- | --- |
| `--target CONTINUE --thread T` | 在允许继续的公开分支执行，不传父级、环境和工作区参数。 |
| `--target BRANCH --thread T` | 从允许分叉的公开分支派生，同样不传父级、环境和工作区参数。 |
| `--target NEW_SESSION --environment E --workspace-mode MODE [--parent PARENT] [--cwd PATH]` | 禁止 `--thread`，父级默认 `root`；`MANAGED` 禁传目录，`EXISTING` 必传已有绝对目录。 |

排期继续使用创建者身份，不因稍后的空间共享或成员变化扩权；服务按目标、Agent 和环境资格复核。编辑和启用只限排期所有者；停用或删除也允许空间 Owner。标题去除首尾空白后至多 256 个 UTF-16 代码单元，不含控制字符，消息不得空白。重放已删除的排期创建键返回 `SCHEDULE_DELETED`，不会恢复旧排期。

`--time-zone` 是服务端可识别的区域时区（如 `Asia/Shanghai`）。`--trigger` 是 JSON 对象：

| `type` | `frequency` | 其他必填字段 |
| --- | --- | --- |
| `ONCE` | 不传 | `localDate`（如 `2030-01-31`）、`time`（`HH:mm`） |
| `REPEAT` | `HOURLY` | `minute`（0–59） |
| `REPEAT` | `DAILY` / `WEEKDAYS` | `time` |
| `REPEAT` | `WEEKLY` | `time`、`weekday`（如 `MONDAY`） |
| `REPEAT` | `CRON` | `cron`（不含秒的五字段表达式） |

例如每周一 09:00 的参数可写成 `--time-zone Asia/Shanghai --trigger '{"type":"REPEAT","frequency":"WEEKLY","weekday":"MONDAY","time":"09:00"}'`（按 POSIX Shell 引用）。

不要传与触发类型无关的字段。可选 `catchUpMinutes` 为 0–1440，缺省 10，`0` 不补跑早于当前分钟的触发。夏令时缺失的本地分钟跳过，重复分钟只取较早的时刻。有需要计算下一次触发但已无有效时刻时，请调整触发条件。

## 二、宿主机守护与运维命令簇

已经绑定的卡片先用 `daemon check` 离线检查，再用 `daemon start` 启动。检查成功只说明本地文件通过校验，不表示 Studio 已接受注册。若只需找回编辑器草稿，直接用 `daemon ide-recovery list`，不必先启动服务。

### 2.1 `daemon` — 卡片绑定、检查与常驻启动

| 命令 | 行为 |
| --- | --- |
| `daemon bind --studio ORIGIN --env DEPLOYMENT_UUID.ENVIRONMENT_ID [--card-root ABS_PATH]` | 从 stdin 读取一行一次性绑定码（最多 4 KiB，交互终端关闭回显）。只接受受信 HTTPS 或回环 HTTP，不跟随重定向，兑换超时 20 秒。校验返回的卡片归属并写入 `daemon.json` 和 `daemon.token`（POSIX 私有目录 `0700`，文件 `0600`）；成功显示 `Environment card bound.`。不能替换正在运行的卡片。 |
| `daemon start CARD [--card-root ABS_PATH] [--runtime-dir ABS_PATH]` | 以 `daemon.lock` 独占打开卡片，启动本机 IPC 和 Studio 注册。`--runtime-dir` 为程序发行目录，不是状态目录；默认取可执行文件所在目录。Studio 明确拒绝注册时输出停止说明并以 `0` 退出，先按诊断重绑或升级再启动，不让服务管理器无限重启。 |
| `daemon check CARD [--card-root ABS_PATH]` | 离线校验卡片元数据、凭据文件与基础配置缓存，不发网络请求、不修改卡片，成功无输出。 |
| `--version` | 输出 `kk-cli <version>`。 |

`CARD` 首选完整 `DEPLOYMENT_UUID.ENVIRONMENT_ID`；也接受能唯一定位的精确卡片名或单独数字环境 ID。跨部署重名或重号时须用完整选择器；`bind --env` 始终须用完整选择器。默认卡片根为 `~/.kk-studio/environments/`，`--card-root` 必须是绝对路径且不能是文件系统根，目录及直接父目录都须对当前用户私有。安装、更新、绑定和卸载使用同一根目录的 `install.lock`；官方安装器已持锁时用内部 `--install-lock-held`，仍须独立检查卡片的运行锁。

### 2.2 `ide-recovery` — 本地 IDE 草稿恢复

`--data-dir` 是绝对卡片数据目录，只在 `<data-dir>/ide/recovery/` 读取已持久化恢复记录，不加载卡片配置或凭据。异常文件（如符号链接、FIFO、超出 16 MiB）不作为可恢复记录读取。`HANDLE` 用列表中的 `viewId`，查看上一份记录用 `<viewId>.prior`。

| 命令 | 行为 |
| --- | --- |
| `daemon ide-recovery list --data-dir ABS_PATH` | 输出 `{"backups":[...]}`；每项含 `viewId`，上一份另有 `prior:true`；可读取元数据的普通文件有 `bytes`，有效记录有 `createdAt`、`complete`，有问题时用 `problem`。不显示正文或文档路径。 |
| `daemon ide-recovery export --data-dir ABS_PATH --draft HANDLE --output ABS_PATH` | Linux/macOS。校验记录后，以独占创建和 `0600` 写入恢复目录外的新绝对路径，保留源记录；成功显示 `Exported IDE recovery`。 |
| `daemon ide-recovery archive --data-dir ABS_PATH --draft HANDLE --output ABS_PATH` | Linux/macOS。Daemon 停机后取得同一 `daemon.lock`，先持久化目标文件和父目录，再删除源记录并同步恢复目录。忙时先停服务或等待归档结束；若提示输出已持久化但源删除或同步失败，保留并检查两边，不覆盖已有输出。 |

## 三、内部辅助命令簇

这些命令由入口单独分派，不出现在帮助中，不是 Agent 或宿主用户的交互接口。

| 命令 | 职责与退出码 |
| --- | --- |
| `install-lock hold ABS_DIR` | 官方安装器独占 `<ABS_DIR>/install.lock`，打印 `locked`，读至 stdin EOF 后释放。忙为 `75`，参数错误 `2`，读写或加解锁失败 `77`。 |
| `install-lock wait ABS_DIR SEC` | 等待 `<ABS_DIR>/daemon.lock` 释放，`SEC` 可为 0–3600 秒，超时 `76`，参数错误 `2`，I/O 失败 `77`。 |
| `__native-helper ABS_STATE_DIR` | 使用父进程建立的私有状态目录隔离和回收受管子进程树，并向 Daemon 提交进程退出证据。 |
| `__login-environment NONCE` | 在非交互登录 Bash 中采样环境，按 nonce 定界输出；采样端 stdout 最多 4 MiB、stderr 最多 1 MiB，过滤 `PWD`、`OLDPWD`、`SHLVL`、`_`、`KK_STUDIO_PROCESS_SCOPE`。 |

## 参考文档

- [Daemon IPC 规格](spec.md#授权调用与恢复)：本机 HTTP 接口、状态码和调用恢复。
- [Go 命令入口](../../environment/cmd/kk-cli/main.go)：参数分派、运行入口和输出规则。
- [本地命令与帮助](../../environment/cmd/kk-cli/cli_arguments.go)：宿主机和本地工具参数、帮助生成与默认值。
- [Studio 命令语法](../../environment/internal/executionipc/studio_operations.go)：Studio 命令的完整操作名和参数定义。
- [命令与离线帮助测试](../../environment/cmd/kk-cli/delegate_cli_test.go)：核对派发参数、回执和分层帮助。
- [诊断回归测试](../../environment/cmd/kk-cli/cli_failure_ipc_test.go)：检查编译后程序的失败输出与退出码。

---

上级：[Environment](README.md) · [系统设计](../system-design.md)
